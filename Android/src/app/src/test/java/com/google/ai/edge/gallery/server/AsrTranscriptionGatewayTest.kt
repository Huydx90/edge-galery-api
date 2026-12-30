/*
 * Copyright 2026 Google LLC
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.google.ai.edge.gallery.server

import android.app.Application
import android.content.Context
import android.os.ParcelFileDescriptor
import com.google.ai.edge.gallery.data.Accelerator
import com.google.ai.edge.gallery.data.AsrProfile
import com.google.ai.edge.gallery.data.BackendSpec
import com.google.ai.edge.gallery.data.DataStoreRepository
import com.google.ai.edge.gallery.data.Model
import com.google.ai.edge.gallery.data.ModelDownloadInfo
import com.google.ai.edge.gallery.data.ModelType
import com.google.ai.edge.gallery.data.RuntimeType
import com.google.ai.edge.gallery.proto.AsrSettingsProto
import com.google.ai.edge.gallery.services.asr.AsrEngineType
import com.google.ai.edge.gallery.services.asr.AsrModelRegistry
import com.google.ai.edge.gallery.services.asr.AsrPreparationConfig
import com.google.ai.edge.gallery.services.asr.AsrRecordingOptions
import com.google.ai.edge.gallery.services.asr.AsrService
import com.google.ai.edge.gallery.services.asr.AsrServiceProvider
import com.google.ai.edge.gallery.services.asr.AsrSettingsRepository
import com.google.ai.edge.gallery.services.asr.AudioTranscribing
import com.google.ai.edge.gallery.services.asr.SpeechProcessorAsrService
import com.google.mediapipe.tasks.audio.audiotranscriber.AudioTranscriberResult
import java.io.File
import java.lang.reflect.Proxy
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Tests [AsrTranscriptionGateway] on the real ASR service with a fake native transcriber. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AsrTranscriptionGatewayTest {
  @get:Rule val folder = TemporaryFolder()

  /**
   * Finalizes one segment per stream: `<samples>:<first sample>`, so that a transcript shows how
   * much audio, and starting where, reached the engine.
   */
  private class FakeTranscriber(private val chunkDelayMs: () -> Long) : AudioTranscribing {
    val audio = mutableListOf<Float>()
    @Volatile var isClosed = false
    val usesAfterClose = AtomicInteger()

    override fun transcribe(
      audioSamples: FloatArray,
      endOfStream: Boolean,
    ): AudioTranscriberResult {
      if (isClosed) usesAfterClose.incrementAndGet()
      Thread.sleep(chunkDelayMs())
      audio.addAll(audioSamples.asList())
      return result("partial", isFinal = false)
    }

    override fun finishStream(): AudioTranscriberResult {
      if (isClosed) usesAfterClose.incrementAndGet()
      // The test audio has no zeros, so these are the padding.
      val start = audio.indexOfFirst { it != 0f }
      if (start < 0) return result("", isFinal = true)
      val samples = audio.indexOfLast { it != 0f } + 1 - start
      return result("$samples:${(audio[start] * 32768).toInt()}", isFinal = true)
    }

    override fun prewarm() {
      audio.clear()
    }

    override fun close() {
      isClosed = true
    }

    private fun result(text: String, isFinal: Boolean): AudioTranscriberResult {
      val endMs = audio.size / 16L
      return AudioTranscriberResult.create(
        listOf(AudioTranscriberResult.Segment.create(text, isFinal, 0L, endMs)),
        endMs,
      )
    }
  }

  private val context: Context = RuntimeEnvironment.getApplication()
  private val transcribers = CopyOnWriteArrayList<FakeTranscriber>()
  @Volatile private var chunkDelayMs = 0L
  private lateinit var service: SpeechProcessorAsrService
  private lateinit var settings: AsrSettingsRepository
  private lateinit var gateway: AsrTranscriptionGateway
  private lateinit var parakeet: Model
  private lateinit var other: Model

  @Before
  fun setUp() {
    parakeet = asrModel("Parakeet TDT 0.6B ASR", "litert-community/parakeet-tdt-0.6b-v3", "p.litertlm")
    other = asrModel("Other ASR", "org/other", "o.litertlm")
    AsrModelRegistry.registerAllowlistModels(listOf(parakeet, other))
    val dataStore =
      Proxy.newProxyInstance(
        javaClass.classLoader,
        arrayOf(DataStoreRepository::class.java),
      ) { _, method, _ ->
        when (method.name) {
          "readAsrSettings" -> AsrSettingsProto.getDefaultInstance()
          "saveAsrSettings" -> Unit
          else -> error("Unexpected call: ${method.name}")
        }
      } as DataStoreRepository
    settings = AsrSettingsRepository(dataStore, Dispatchers.IO)
    settings.setSelectedModel(parakeet)
    service =
      SpeechProcessorAsrService(
        context = context,
        transcriberFactory = { _, _ ->
          FakeTranscriber { chunkDelayMs }.also { transcribers.add(it) }
        },
        selectedModelId = { settings.selectedModelId.value },
      )
    val engines: Map<AsrEngineType, AsrService> =
      mapOf(AsrEngineType.SYSTEM_DEFAULT to service, AsrEngineType.SPEECH_PROCESSOR to service)
    gateway =
      AsrTranscriptionGateway(
        context,
        AsrServiceProvider(engines, settings),
        settings,
        ModelCatalogState(),
        Dispatchers.IO,
      )
  }

  @After
  fun tearDown() {
    service.release()
    AsrModelRegistry.registerAllowlistModels(emptyList())
    assertEquals("closed transcriber used", 0, transcribers.sumOf { it.usesAfterClose.get() })
  }

  private fun asrModel(name: String, id: String, fileName: String): Model {
    val file = folder.newFile(fileName).apply { writeText("model") }
    return Model(
      name = name,
      modelId = id,
      downloadInfo = ModelDownloadInfo(localModelFilePathOverride = file.absolutePath),
      backendSpec =
        BackendSpec(
          runtimeType = RuntimeType.LITERT_LM,
          accelerators = listOf(Accelerator.GPU, Accelerator.CPU),
        ),
      asrProfile = AsrProfile(languages = listOf("en-US", "de-DE")),
      declaredModelType = ModelType.ASR,
    )
  }

  private fun modelFile(model: Model) = File(model.downloadInfo.localModelFilePathOverride)

  /** A request for [samples] samples of value 7 behind a [offset] byte header of other values. */
  private fun request(
    samples: Int = 16_000,
    offset: Int = 44,
    model: String? = null,
    language: String? = null,
  ): TranscriptionRequest {
    val bytes = ByteArray(offset + samples * 2) { if (it < offset) 99 else if (it % 2 == 0) 7 else 0 }
    val file = folder.newFile().apply { writeBytes(bytes) }
    return TranscriptionRequest(file, offset.toLong(), model, language)
  }

  private suspend fun expectError(status: Int, code: String, block: suspend () -> Unit) {
    try {
      block()
    } catch (e: TranscriptionException) {
      assertEquals(code, e.code)
      assertEquals(status, e.httpStatus)
      return
    }
    fail("Expected $code")
  }

  private fun test(block: suspend CoroutineScope.() -> Unit) = runBlocking {
    withTimeout(20_000, block)
  }

  @Test
  fun transcribesAllSamplesAfterTheHeader_andReportsEngineTimestamps() = test {
    val result = gateway.transcribe(request(samples = 16_100))
    assertEquals("16100:7", result.text)
    assertEquals(listOf("16100:7"), result.segments.map { it.text })
    assertEquals(1006L, result.segments.single().endMs)
  }

  @Test
  fun reusesTheLoadedEngine_forBackToBackAndConcurrentRequests() = test {
    repeat(20) { assertEquals("16000:7", gateway.transcribe(request()).text) }
    val results = (1..4).map { n -> async(Dispatchers.IO) { gateway.transcribe(request(n * 1600)) } }
    results.forEachIndexed { i, r -> assertEquals("${(i + 1) * 1600}:7", r.await().text) }
    assertEquals(1, transcribers.size)
  }

  @Test
  fun listsInstalledModelsWithRegistryIds() = test {
    assertEquals(
      listOf(
        TranscriptionModel("Parakeet TDT 0.6B ASR", isDefault = true),
        TranscriptionModel("Other ASR", isDefault = false),
      ),
      gateway.listModels(),
    )
    modelFile(other).delete()
    assertEquals(listOf("Parakeet TDT 0.6B ASR"), gateway.listModels().map { it.id })
  }

  @Test
  fun resolvesModels() = test {
    for (id in listOf("Parakeet TDT 0.6B ASR", "litert-community/parakeet-tdt-0.6b-v3")) {
      assertEquals("16000:7", gateway.transcribe(request(model = id)).text)
    }
    assertEquals(1, transcribers.size)
    expectError(404, "model_not_found") { gateway.transcribe(request(model = "whisper-1")) }
    expectError(404, "model_not_found") { gateway.transcribe(request(model = "mlkit_asr_basic")) }
    modelFile(other).delete()
    expectError(503, "asr_model_not_downloaded") {
      gateway.transcribe(request(model = "Other ASR"))
    }
    settings.setSelectedEngineType(AsrEngineType.SYSTEM_DEFAULT)
    expectError(503, "no_default_asr_model") { gateway.transcribe(request()) }
    assertEquals("16000:7", gateway.transcribe(request(model = parakeet.name)).text)
  }

  @Test
  fun acceptsOnlyLanguagesOfTheModel() = test {
    assertEquals("16000:7", gateway.transcribe(request(language = "de")).text)
    expectError(400, "unsupported_language") { gateway.transcribe(request(language = "vi")) }
  }

  @Test
  fun cancelledRequest_leavesTheEngineUsableForTheNextOne() = test {
    chunkDelayMs = 20
    repeat(5) {
      val job = launch(Dispatchers.IO) { gateway.transcribe(request(160_000)) }
      delay(100)
      job.cancelAndJoin()
    }
    chunkDelayMs = 0
    assertEquals("16000:7", gateway.transcribe(request()).text)
    assertEquals(1, transcribers.size)
  }

  @Test
  fun liveDictation_isNotPreemptedByARequest() = test {
    gateway.transcribe(request())
    chunkDelayMs = 20
    val audio = request(samples = 80_000, offset = 0).pcmFile
    var transcript = ""
    val dictation =
      launch(Dispatchers.IO) {
        val source = { ParcelFileDescriptor.open(audio, ParcelFileDescriptor.MODE_READ_ONLY) }
        service.startRecording(AsrRecordingOptions(externalAudioSource = source)).collect {
          transcript = it
        }
      }
    while (!service.hasRunningSession) delay(10)
    expectError(503, "asr_busy") { gateway.transcribe(request()) }
    expectError(503, "asr_busy") { gateway.transcribe(request(model = "Other ASR")) }
    assertTrue(dictation.isActive)
    dictation.join()
    assertEquals("80000:7", transcript)
  }

  @Test
  fun interruptedRequest_failsInsteadOfReturningAPartialTranscript() = test {
    chunkDelayMs = 20
    val interruptions: List<suspend () -> Unit> =
      listOf(
        { service.release() },
        { service.prepare(AsrPreparationConfig(modelId = other.name)) },
        { service.startRecording(AsrRecordingOptions(externalAudioSource = { null })).collect {} },
      )
    for ((index, interrupt) in interruptions.withIndex()) {
      val outcome =
        async(Dispatchers.IO) { runCatching { gateway.transcribe(request(160_000)) } }
      while (!service.hasRunningSession) delay(10)
      delay(150)
      runCatching { withTimeout(3_000) { interrupt() } }
      val error = outcome.await().exceptionOrNull() as? TranscriptionException
      assertEquals("interruption $index", "asr_interrupted", error?.code)
    }
    chunkDelayMs = 0
    assertEquals("16000:7", gateway.transcribe(request()).text)
  }

  @Test
  fun dictationControls_doNotTouchARunningRequest() = test {
    chunkDelayMs = 5
    val outcome = async(Dispatchers.IO) { gateway.transcribe(request(32_000)) }
    while (!service.hasRunningSession) delay(5)
    service.stopRecording()
    service.cancelRecording()
    assertEquals("32000:7", outcome.await().text)
  }

  @Test
  fun longRecording_isTranscribedInConsecutiveWindows() = test {
    // Equally loud everywhere, so every window has the maximum length.
    val cut = 70_400 - 1_600
    val result = gateway.transcribe(request(samples = 2 * cut + 32_000))
    assertEquals("$cut:7 $cut:7 32000:7", result.text)
    assertEquals(
      listOf(0L to 4_300L, 4_300L to 8_600L, 8_600L to 10_600L),
      result.segments.map { it.startMs to it.endMs },
    )
  }
}
