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
import com.google.ai.edge.gallery.data.Accelerator
import com.google.ai.edge.gallery.data.BackendSpec
import com.google.ai.edge.gallery.data.DataStoreRepository
import com.google.ai.edge.gallery.data.Model
import com.google.ai.edge.gallery.data.ModelDownloadInfo
import com.google.ai.edge.gallery.data.ModelType
import com.google.ai.edge.gallery.data.RuntimeType
import com.google.ai.edge.gallery.data.TtsProfile
import com.google.ai.edge.gallery.proto.TtsSettingsProto
import com.google.ai.edge.gallery.services.tts.MediaPipeSynthesizer
import com.google.ai.edge.gallery.services.tts.MediaPipeTtsEngine
import com.google.ai.edge.gallery.services.tts.TtsConfig
import com.google.ai.edge.gallery.services.tts.TtsEngineType
import com.google.ai.edge.gallery.services.tts.TtsModelIdentifier
import com.google.ai.edge.gallery.services.tts.TtsModelRegistry
import com.google.ai.edge.gallery.services.tts.TtsServiceProvider
import com.google.ai.edge.gallery.services.tts.TtsServiceStatus
import com.google.ai.edge.gallery.services.tts.TtsSettingsRepository
import com.google.mediapipe.tasks.audio.texttospeech.SynthesisOptions
import dagger.Lazy
import java.io.File
import java.lang.reflect.Proxy
import java.util.Optional
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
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

/** Tests [TtsSpeechGateway] on the real TTS engine with a fake native synthesizer. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class TtsSpeechGatewayTest {
  @get:Rule val folder = TemporaryFolder()

  /** Speaks each character as ten samples, in two chunks. */
  private inner class FakeSynthesizer(val path: String) : MediaPipeSynthesizer {
    val spoken = CopyOnWriteArrayList<Pair<String, String?>>()
    @Volatile var isClosed = false

    override fun listVoiceIds() =
      if ("kokoro" in path) listOf("bf_emma", "af_heart", "zh-t2s") else listOf("alba", "lola")

    override fun synthesizeStream(text: String, options: SynthesisOptions): Flow<FloatArray> = flow {
      check(!isClosed)
      if (text !in WARM_UPS) spoken.add(text to options.voiceId)
      repeat(2) {
        Thread.sleep(chunkDelayMs)
        emit(FloatArray(text.length * 5) { 0.5f })
      }
    }

    override fun cancel() {}

    override fun close() {
      isClosed = true
    }
  }

  private val context: Context = RuntimeEnvironment.getApplication()
  private val synthesizers = CopyOnWriteArrayList<FakeSynthesizer>()
  @Volatile private var chunkDelayMs = 0L
  private lateinit var engine: MediaPipeTtsEngine
  private lateinit var settings: TtsSettingsRepository
  private lateinit var gateway: TtsSpeechGateway
  private lateinit var kokoro: Model
  private lateinit var pocket: Model

  private val spoken
    get() = synthesizers.flatMap { it.spoken }

  @Before
  fun setUp() {
    kokoro =
      ttsModel("Kokoro 82M (TTS)", "litert-community/Kokoro-82M", KOKORO, "kokoro.litertlm", "af_heart")
    pocket = ttsModel("PocketTTS 100M (TTS)", "org/pocket", POCKET, "pocket.litertlm", null)
    TtsModelRegistry.registerAllowlistModels(listOf(pocket, kokoro))
    engine =
      MediaPipeTtsEngine(
        context,
        MediaPipeTtsEngine.createSingleThreadDispatcher(),
        MediaPipeTtsEngine.MODEL_SPECS,
      ) { path, _ ->
        FakeSynthesizer(path).also { synthesizers.add(it) }
      }
    val dataStore =
      Proxy.newProxyInstance(
        javaClass.classLoader,
        arrayOf(DataStoreRepository::class.java),
      ) { _, method, _ ->
        when (method.name) {
          "readTtsSettings" ->
            TtsSettingsProto.newBuilder().setSelectedEngineId(KOKORO).build()
          else -> Unit
        }
      } as DataStoreRepository
    val provider =
      TtsServiceProvider(
        mapOf(TtsEngineType.ANDROID_NATIVE to engine, TtsEngineType.MEDIAPIPE to engine)
      )
    settings = TtsSettingsRepository(dataStore, Optional.of(Lazy { provider }), Dispatchers.IO)
    gateway = TtsSpeechGateway(context, settings, ModelCatalogState(), Dispatchers.IO)
  }

  @After
  fun tearDown() {
    TtsModelRegistry.registerAllowlistModels(emptyList())
    runBlocking { engine.release() }
  }

  private fun ttsModel(
    name: String,
    id: String,
    engineId: String,
    fileName: String,
    voice: String?,
  ): Model {
    val file = folder.newFile(fileName).apply { writeText("model") }
    return Model(
      name = name,
      modelId = id,
      downloadInfo = ModelDownloadInfo(localModelFilePathOverride = file.absolutePath),
      backendSpec =
        BackendSpec(runtimeType = RuntimeType.LITERT_LM, accelerators = listOf(Accelerator.CPU)),
      ttsProfile = TtsProfile(engineModelId = engineId, defaultVoiceId = voice),
      declaredModelType = ModelType.TTS,
    )
  }

  private suspend fun expectError(status: Int, code: String, block: suspend () -> Unit) {
    try {
      block()
    } catch (e: AudioApiException) {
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
  fun speaksEverySentence_withTheDefaultModelAndVoice() = test {
    val pcm = gateway.synthesize(SpeechRequest("Hello there. How are **you**?\nBye"))
    assertEquals(
      listOf("Hello there." to "af_heart", "How are you?" to "af_heart", "Bye" to "af_heart"),
      spoken,
    )
    assertEquals((12 + 12 + 3) * 10 * 2, pcm.size)
  }

  @Test
  fun reusesTheLoadedModel_andServesConcurrentRequestsInTurn() = test {
    val results =
      (1..4).map { n ->
        async(Dispatchers.IO) { gateway.synthesize(SpeechRequest("a".repeat(n))).size }
      }
    results.forEachIndexed { i, size -> assertEquals((i + 1) * 20, size.await()) }
    gateway.synthesize(SpeechRequest("Hi", voice = "bf_emma"))
    assertEquals(1, synthesizers.size)
    assertEquals("Hi" to "bf_emma", spoken.last())
  }

  @Test
  fun listsAndResolvesModels() = test {
    assertEquals(
      listOf(
        SpeechModel("PocketTTS 100M (TTS)", isDefault = false),
        SpeechModel("Kokoro 82M (TTS)", isDefault = true),
      ),
      gateway.listModels(),
    )
    for (id in listOf(kokoro.name, kokoro.modelId, KOKORO)) {
      gateway.synthesize(SpeechRequest("Hi", modelId = id))
    }
    assertEquals(1, synthesizers.size)
    gateway.synthesize(SpeechRequest("Hi", modelId = pocket.name))
    assertEquals("alba", spoken.last().second)
    assertTrue(synthesizers[0].isClosed)

    expectError(404, "model_not_found") { gateway.synthesize(SpeechRequest("Hi", "tts-1")) }
    File(kokoro.downloadInfo.localModelFilePathOverride).delete()
    assertEquals(listOf(SpeechModel(pocket.name, isDefault = true)), gateway.listModels())
    expectError(503, "tts_model_not_downloaded") {
      gateway.synthesize(SpeechRequest("Hi", kokoro.name))
    }
    File(pocket.downloadInfo.localModelFilePathOverride).delete()
    expectError(503, "tts_model_not_downloaded") { gateway.synthesize(SpeechRequest("Hi")) }
  }

  @Test
  fun rejectsUnknownVoices_andTextWithoutWords() = test {
    expectError(400, "voice_not_found") {
      gateway.synthesize(SpeechRequest("Hi", voice = "alloy"))
    }
    expectError(400, "invalid_input") { gateway.synthesize(SpeechRequest("😊")) }
    assertTrue(spoken.isEmpty())
  }

  @Test
  fun engineReleasedOrSwitchedBetweenRequests_isLoadedAgain() = test {
    gateway.synthesize(SpeechRequest("Hi"))
    engine.release()
    gateway.synthesize(SpeechRequest("Hi"))
    engine.prepare(TtsConfig(modelId = POCKET))
    gateway.synthesize(SpeechRequest("Hi"))
    assertEquals(List(3) { "Hi" to "af_heart" }, spoken)
  }

  @Test
  fun interruptedRequest_failsAndLeavesTheEngineUsable() = test {
    val text = "One. Two. Three. Four. Five. Six. Seven. Eight. Nine. Ten."
    for (interrupt in listOf<suspend () -> Unit>({ engine.stop() }, { engine.release() })) {
      chunkDelayMs = 50
      val outcome =
        async(Dispatchers.IO) { runCatching { gateway.synthesize(SpeechRequest(text)) } }
      while (engine.status.value !is TtsServiceStatus.Synthesizing) delay(5)
      interrupt()
      val error = outcome.await().exceptionOrNull()
      assertEquals("tts_interrupted", (error as? AudioApiException)?.code)
      chunkDelayMs = 0
      assertEquals(40, gateway.synthesize(SpeechRequest("Hi")).size)
    }
  }

  @Test
  fun cancelledRequest_stopsAndLeavesTheEngineUsable() = test {
    gateway.synthesize(SpeechRequest("Hi"))
    chunkDelayMs = 50
    val job =
      launch(Dispatchers.IO) { gateway.synthesize(SpeechRequest("One. Two. Three. Four. Five.")) }
    while (engine.status.value !is TtsServiceStatus.Synthesizing) delay(5)
    job.cancelAndJoin()
    assertTrue(spoken.size < 6)
    chunkDelayMs = 0
    assertEquals(40, gateway.synthesize(SpeechRequest("Hi")).size)
    assertEquals(1, synthesizers.size)
  }

  private companion object {
    const val KOKORO = TtsModelIdentifier.MEDIAPIPE_KOKORO_82M
    const val POCKET = TtsModelIdentifier.MEDIAPIPE_POCKET_TTS_100M
    val WARM_UPS = setOf("Hi.", "")
  }
}
