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

import android.content.Context
import android.os.ParcelFileDescriptor
import com.google.ai.edge.gallery.di.IoDispatcher
import com.google.ai.edge.gallery.services.asr.AsrEngineType
import com.google.ai.edge.gallery.services.asr.AsrModelMetadata
import com.google.ai.edge.gallery.services.asr.AsrModelRegistry
import com.google.ai.edge.gallery.services.asr.AsrRecordingOptions
import com.google.ai.edge.gallery.services.asr.AsrServiceError
import com.google.ai.edge.gallery.services.asr.AsrServiceProvider
import com.google.ai.edge.gallery.services.asr.AsrSessionSettings
import com.google.ai.edge.gallery.services.asr.AsrSettingsRepository
import com.google.ai.edge.gallery.services.asr.AsrTranscriptSegment
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.FileInputStream
import java.util.Locale
import java.util.concurrent.ConcurrentLinkedQueue
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** An ASR model that can serve transcription requests. */
data class TranscriptionModel(val id: String, val isDefault: Boolean)

/**
 * A validated transcription request.
 *
 * @property pcmFile File whose bytes from [pcmOffset] to its end are 16 kHz mono 16-bit PCM.
 * @property modelId Requested model, or `null` for the default speech input model.
 * @property language ISO-639-1 code of the spoken language, or `null` if unspecified.
 */
data class TranscriptionRequest(
  val pcmFile: File,
  val pcmOffset: Long,
  val modelId: String? = null,
  val language: String? = null,
)

/**
 * A complete transcript.
 *
 * @property segments The segments the engine finalized, with the timestamps it reported for them.
 */
data class Transcription(
  val text: String,
  val segments: List<AsrTranscriptSegment> = emptyList(),
)

/** A failed transcription request, carrying the HTTP response it maps to. */
class TranscriptionException(
  val httpStatus: Int,
  val code: String,
  override val message: String,
  val param: String? = null,
  val retryAfterSeconds: Int? = null,
  cause: Throwable? = null,
) : Exception(message, cause)

/** Speech-to-text backend of the Local API. */
interface AudioTranscriptionGateway {
  /** Private directory for uploads that are being transcribed. */
  val uploadDirectory: File

  /** Returns the ASR models that are installed on the device. */
  suspend fun listModels(): List<TranscriptionModel>

  /**
   * Transcribes [request], waiting for earlier requests to finish.
   *
   * @throws TranscriptionException if the request cannot be served.
   */
  suspend fun transcribe(request: TranscriptionRequest): Transcription
}

/**
 * [AudioTranscriptionGateway] on top of the app's own speech input engine
 * ([AsrEngineType.SPEECH_PROCESSOR]), which stays loaded between requests and is shared with live
 * dictation. It is separate from the chat model, which is never touched here.
 */
@Singleton
class AsrTranscriptionGateway
@Inject
constructor(
  @ApplicationContext private val context: Context,
  private val asrServiceProvider: AsrServiceProvider,
  private val asrSettingsRepository: AsrSettingsRepository,
  private val catalogState: ModelCatalogState,
  @IoDispatcher private val ioDispatcher: CoroutineDispatcher,
) : AudioTranscriptionGateway {
  /** The engine runs one session at a time, so requests queue here. */
  private val engineMutex = Mutex()

  override val uploadDirectory: File
    get() = File(context.cacheDir, UPLOAD_DIRECTORY_NAME)

  override suspend fun listModels(): List<TranscriptionModel> {
    ensureModelsRegistered()
    return withContext(ioDispatcher) {
      val defaultId = defaultModel()?.modelId
      installedModels().map { TranscriptionModel(id = it.modelId, isDefault = it.modelId == defaultId) }
    }
  }

  override suspend fun transcribe(request: TranscriptionRequest): Transcription {
    ensureModelsRegistered()
    val model = withContext(ioDispatcher) { resolveModel(request.modelId) }
    checkLanguage(request.language, model)
    return engineMutex.withLock {
      try {
        runSession(request, model)
      } catch (e: CancellationException) {
        // Distinguishes a cancelled request from an engine that was torn down underneath it.
        currentCoroutineContext().ensureActive()
        throw AsrServiceError.SessionInterrupted(e).toTranscriptionException()
      } catch (e: AsrServiceError) {
        throw e.toTranscriptionException()
      }
    }
  }

  private suspend fun runSession(
    request: TranscriptionRequest,
    model: AsrModelMetadata,
  ): Transcription {
    // Checked before preparing, because switching models would close the engine of a live dictation.
    if (
      asrServiceProvider
        .instantiatedServiceOrNull(AsrEngineType.SPEECH_PROCESSOR)
        ?.hasRunningSession == true
    ) {
      throw AsrServiceError.RecognizerBusy()
    }
    val settings =
      AsrSessionSettings(
        modelId = model.modelId,
        languageCode = asrSettingsRepository.selectedLanguageCode.value,
      )
    // Returns at once when the engine already holds this model.
    val service =
      asrServiceProvider.prepareServiceOrNull(
        AsrEngineType.SPEECH_PROCESSOR,
        settings.preparationConfig(),
      ) ?: throw AsrServiceError.HardwareNotSupported()

    var transcript = ""
    val segments = ConcurrentLinkedQueue<AsrTranscriptSegment>()
    service
      .startRecording(
        AsrRecordingOptions(
          showInterimResults = false,
          externalAudioSource = { openPcm(request) },
          exclusiveSession = true,
          onFinalSegment = { segments.add(it) },
        )
      )
      .flowOn(ioDispatcher)
      .collect { transcript = it } // Each emission is the whole transcript so far.
    return Transcription(text = transcript.trim(), segments = segments.toList())
  }

  private fun openPcm(request: TranscriptionRequest): ParcelFileDescriptor {
    val pfd = ParcelFileDescriptor.open(request.pcmFile, ParcelFileDescriptor.MODE_READ_ONLY)
    // Moves the offset shared with pfd. The stream does not own the descriptor, so it stays open.
    val unused = FileInputStream(pfd.fileDescriptor).channel.position(request.pcmOffset)
    return pfd
  }

  /** The allowlist that declares the ASR models is loaded by the UI, possibly after the server. */
  private suspend fun ensureModelsRegistered() {
    if (AsrModelRegistry.registeredAllowlistModels.isEmpty() && catalogState.tasks.value.isEmpty()) {
      catalogState.onEnsureAllowlistLoaded?.invoke()
    }
  }

  private fun installedModels(): List<AsrModelMetadata> {
    val downloaded = AsrModelRegistry.registeredAllowlistModels.mapNotNull {
      AsrModelRegistry.speechProcessorModel(context, it.name.ifEmpty { it.modelId })
    }
    return downloaded.ifEmpty { listOfNotNull(AsrModelRegistry.speechProcessorModel(context)) }
  }

  /** The installed model selected as "Default to this model for speech input", if any. */
  private fun defaultModel(): AsrModelMetadata? {
    val selectedId = asrSettingsRepository.selectedModelId.value
    if (AsrModelRegistry.resolveEngineType(selectedId) != AsrEngineType.SPEECH_PROCESSOR) return null
    return AsrModelRegistry.speechProcessorModel(context, selectedId)
  }

  private fun resolveModel(requestedId: String?): AsrModelMetadata {
    if (requestedId == null) {
      return defaultModel()
        ?: throw TranscriptionException(
          httpStatus = 503,
          code = "no_default_asr_model",
          message =
            "No downloaded ASR model is selected as the default for speech input. Select one in " +
              "the app, or pass 'model' with an ASR model id from GET /v1/models.",
        )
    }
    if (AsrModelRegistry.resolveEngineType(requestedId) != AsrEngineType.SPEECH_PROCESSOR) {
      throw TranscriptionException(
        httpStatus = 404,
        code = "model_not_found",
        message = "ASR model '$requestedId' does not exist. See GET /v1/models.",
        param = "model",
      )
    }
    return AsrModelRegistry.speechProcessorModel(context, requestedId)
      ?: throw AsrServiceError.ModelNotDownloaded().toTranscriptionException()
  }

  /**
   * Rejects languages that [model] was not trained on. A supported language is only validated: the
   * engine takes no language option and detects the spoken language itself.
   */
  private fun checkLanguage(language: String?, model: AsrModelMetadata) {
    if (language == null) return
    val supported = model.supportedLanguages.map { isoLanguage(it) }.distinct()
    if (language.lowercase(Locale.ROOT) !in supported) {
      throw TranscriptionException(
        httpStatus = 400,
        code = "unsupported_language",
        message =
          "Language '$language' is not supported by '${model.modelId}'. Supported ISO-639-1 " +
            "codes: ${supported.sorted().joinToString(", ")}.",
        param = "language",
      )
    }
  }

  /** Returns the ISO-639-1 code of a BCP-47 tag from [AsrModelRegistry]. */
  private fun isoLanguage(tag: String): String =
    when (val language = tag.substringBefore('-').lowercase(Locale.ROOT)) {
      "cmn" -> "zh"
      else -> language
    }

  private companion object {
    const val UPLOAD_DIRECTORY_NAME = "local_api_audio"
  }
}

private const val BUSY_RETRY_AFTER_SECONDS = 5

private fun AsrServiceError.toTranscriptionException(): TranscriptionException =
  when (this) {
    is AsrServiceError.RecognizerBusy ->
      unavailable("asr_busy", "The speech engine is in use by the app.", BUSY_RETRY_AFTER_SECONDS)
    is AsrServiceError.SessionInterrupted ->
      unavailable(
        "asr_interrupted",
        "The transcription was interrupted because the app needed the speech engine.",
        BUSY_RETRY_AFTER_SECONDS,
      )
    is AsrServiceError.ModelNotDownloaded ->
      unavailable("asr_model_not_downloaded", "The ASR model is not downloaded on the device.")
    is AsrServiceError.ModelInitializationFailed,
    is AsrServiceError.HardwareNotSupported -> unavailable("asr_unavailable", message)
    else ->
      TranscriptionException(
        httpStatus = 500,
        code = "transcription_error",
        message = message,
        cause = this,
      )
  }

private fun AsrServiceError.unavailable(
  code: String,
  message: String,
  retryAfterSeconds: Int? = null,
) =
  TranscriptionException(
    httpStatus = 503,
    code = code,
    message = message,
    retryAfterSeconds = retryAfterSeconds,
    cause = this,
  )
