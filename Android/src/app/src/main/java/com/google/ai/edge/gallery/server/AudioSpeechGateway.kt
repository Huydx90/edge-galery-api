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
import com.google.ai.edge.gallery.data.Model
import com.google.ai.edge.gallery.di.IoDispatcher
import com.google.ai.edge.gallery.services.tts.TtsConfig
import com.google.ai.edge.gallery.services.tts.TtsModelRegistry
import com.google.ai.edge.gallery.services.tts.TtsOutput
import com.google.ai.edge.gallery.services.tts.TtsService
import com.google.ai.edge.gallery.services.tts.TtsServiceError
import com.google.ai.edge.gallery.services.tts.TtsServiceProvider
import com.google.ai.edge.gallery.services.tts.TtsSettingsRepository
import com.google.ai.edge.gallery.services.tts.TtsTextNormalizer
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.ByteArrayOutputStream
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** An installed TTS model. [isDefault] marks the one used when a request names no model. */
data class SpeechModel(val id: String, val isDefault: Boolean)

/** Text to speak. `null` for [modelId] or [voice] selects the default. */
data class SpeechRequest(val text: String, val modelId: String? = null, val voice: String? = null)

/** Text-to-speech backend of the Local API. */
interface AudioSpeechGateway {
  /** Returns the TTS models that are installed on the device. */
  suspend fun listModels(): List<SpeechModel>

  /**
   * Speaks [request], waiting for earlier requests to finish.
   *
   * @return 16-bit little-endian mono PCM at [SPEECH_SAMPLE_RATE_HZ].
   * @throws AudioApiException if the request cannot be served.
   */
  suspend fun synthesize(request: SpeechRequest): ByteArray
}

/** Sample rate of [TtsOutput.AudioStream]. */
const val SPEECH_SAMPLE_RATE_HZ = 24_000

/**
 * [AudioSpeechGateway] on top of the app's own engine for downloaded TTS models such as Kokoro,
 * which stays loaded between requests and is shared with read-aloud in the app.
 */
@Singleton
class TtsSpeechGateway
@Inject
constructor(
  @ApplicationContext private val context: Context,
  private val ttsSettingsRepository: TtsSettingsRepository,
  private val catalogState: ModelCatalogState,
  @IoDispatcher private val ioDispatcher: CoroutineDispatcher,
) : AudioSpeechGateway {
  /** Keeps one request from replacing the model of another between loading it and speaking. */
  private val engineMutex = Mutex()

  override suspend fun listModels(): List<SpeechModel> {
    ensureModelsRegistered()
    return withContext(ioDispatcher) {
      val installed = installedModels()
      val default = defaultModel(installed)
      installed.map { SpeechModel(id = it.name, isDefault = it === default) }
    }
  }

  override suspend fun synthesize(request: SpeechRequest): ByteArray {
    ensureModelsRegistered()
    val model = withContext(ioDispatcher) { resolveModel(request.modelId) }
    val provider = ttsSettingsRepository.serviceProviderOrNull() ?: throw engineUnavailable()
    val sentences =
      TtsTextNormalizer.segmentTextIntoChunks(request.text).map { it.cleanSpokenText }
    return engineMutex.withLock {
      // The engine cancels the job that called it when the app stops or releases it. That must only
      // fail this request, not cancel the HTTP call, which would leave the client without a response.
      supervisorScope {
        val speech = async(ioDispatcher) { speak(provider, model, request.voice, sentences) }
        try {
          speech.await()
        } catch (e: CancellationException) {
          currentCoroutineContext().ensureActive()
          throw interrupted(e)
        }
      }
    }
  }

  private suspend fun speak(
    provider: TtsServiceProvider,
    model: Model,
    requestedVoice: String?,
    sentences: List<String>,
  ): ByteArray {
    val engineModelId = engineModelId(model)
    val service = provider.serviceOrNull(engineModelId) ?: throw engineUnavailable()
    // The voices are certain only once the model is loaded.
    if (!service.isModelLoaded(engineModelId)) {
      prepare(service, model, TtsConfig(modelId = engineModelId, voiceId = requestedVoice))
    }
    val metadata = service.availableModels.firstOrNull { it.modelId == engineModelId }
    val voice = resolveVoice(model, metadata?.availableVoices.orEmpty(), requestedVoice)
    val config =
      TtsConfig(
        modelId = engineModelId,
        languageCode = metadata?.voiceLocales?.get(voice),
        voiceId = voice,
      )

    val pcm = ByteArrayOutputStream()
    for (sentence in sentences) {
      // Returns at once unless the app released the engine or loaded another model since.
      prepare(service, model, config)
      val output = service.synthesize(sentence, config)
      if (output !is TtsOutput.AudioStream) throw engineUnavailable()
      try {
        output.flow.collect { pcm.write(it) }
      } catch (e: TtsServiceError.EngineUnavailable) {
        throw interrupted(e)
      }
    }
    if (pcm.size() == 0) {
      throw badRequest("invalid_input", "'input' contains nothing that can be spoken.", "input")
    }
    return pcm.toByteArray()
  }

  private suspend fun prepare(service: TtsService, model: Model, config: TtsConfig) {
    try {
      service.prepare(config)
    } catch (e: TtsServiceError.ModelNotFound) {
      throw modelNotDownloaded(model.name)
    } catch (e: TtsServiceError) {
      throw engineUnavailable(e)
    }
  }

  private fun resolveVoice(model: Model, voices: List<String>, requested: String?): String? {
    if (requested == null) {
      return model.ttsProfile?.defaultVoiceId?.takeIf { it in voices } ?: voices.firstOrNull()
    }
    if (requested !in voices) {
      throw badRequest(
        "voice_not_found",
        "'${model.name}' has no voice '$requested'. Voices: ${voices.joinToString(", ")}.",
        "voice",
      )
    }
    return requested
  }

  /** The allowlist that declares the TTS models is loaded by the UI, possibly after the server. */
  private suspend fun ensureModelsRegistered() {
    if (TtsModelRegistry.registeredAllowlistModels.isEmpty() && catalogState.tasks.value.isEmpty()) {
      catalogState.onEnsureAllowlistLoaded?.invoke()
    }
  }

  private fun engineModelId(model: Model): String =
    model.ttsProfile?.engineModelId?.ifEmpty { null } ?: model.name

  private fun isInstalled(model: Model): Boolean {
    val path = model.getPath(context)
    return path.isNotEmpty() && File(path).let { it.isFile && it.length() > 0L }
  }

  private fun installedModels(): List<Model> =
    TtsModelRegistry.registeredAllowlistModels.filter { isInstalled(it) }

  /** The model selected for speech in the app if it is one of [installed], or else the first. */
  private fun defaultModel(installed: List<Model>): Model? {
    val selected = TtsModelRegistry.model(ttsSettingsRepository.selectedTtsModelID.value)
    return installed.firstOrNull { it === selected } ?: installed.firstOrNull()
  }

  private fun resolveModel(requestedId: String?): Model {
    if (requestedId == null) {
      return defaultModel(installedModels())
        ?: throw AudioApiException(
          httpStatus = 503,
          code = "tts_model_not_downloaded",
          message = "No TTS model is downloaded on the device.",
        )
    }
    val model =
      TtsModelRegistry.model(requestedId)
        ?: throw AudioApiException(
          httpStatus = 404,
          code = "model_not_found",
          message = "TTS model '$requestedId' does not exist. See GET /v1/models.",
          param = "model",
        )
    if (!isInstalled(model)) throw modelNotDownloaded(model.name)
    return model
  }

  private fun modelNotDownloaded(name: String) =
    AudioApiException(
      httpStatus = 503,
      code = "tts_model_not_downloaded",
      message = "The TTS model '$name' is not downloaded on the device.",
      param = "model",
    )

  private fun engineUnavailable(cause: Throwable? = null) =
    AudioApiException(
      httpStatus = 503,
      code = "tts_unavailable",
      message = cause?.message ?: "The speech engine is not available.",
      cause = cause,
    )

  private fun interrupted(cause: Throwable) =
    AudioApiException(
      httpStatus = 503,
      code = "tts_interrupted",
      message = "The request was interrupted because the app needed the speech engine.",
      retryAfterSeconds = INTERRUPTED_RETRY_AFTER_SECONDS,
      cause = cause,
    )

  private companion object {
    const val INTERRUPTED_RETRY_AFTER_SECONDS = 5
  }
}
