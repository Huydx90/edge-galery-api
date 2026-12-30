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

package com.google.ai.edge.gallery.services.asr

import android.os.ParcelFileDescriptor
import com.google.ai.edge.gallery.data.Accelerator

/**
 * Configuration for preparing an [AsrService] instance.
 *
 * @property languageCode BCP-47 language tag (for example `"en-US"`, `"es-ES"`, `"ja-JP"`).
 * @property backend The requested hardware execution target for engines that support backend
 *   selection (e.g. LiteRT models). Null for system-managed engines like ML Kit and System Speech.
 * @property modelId Optional canonical [AsrModelIdentifier] or allowlist model name / ID specifying
 *   which model file to load (for example when multiple `.litertlm` ASR models are registered).
 */
data class AsrPreparationConfig(
  val languageCode: String = AsrDefaults.LANGUAGE_CODE,
  val backend: Accelerator? = null,
  val modelId: String? = null,
) {
  companion object {
    val DEFAULT: AsrPreparationConfig = AsrPreparationConfig()
  }
}

/** A finalized part of a transcript, timed in milliseconds from the start of the session. */
data class AsrTranscriptSegment(val text: String, val startMs: Long, val endMs: Long)

/**
 * Options for a single ASR recording session.
 *
 * @property showInterimResults Whether partial recognition hypotheses should be emitted during this
 *   recording session.
 * @property externalAudioSource Optional factory returning a readable [ParcelFileDescriptor] that
 *   streams raw 16 kHz 16-bit mono PCM audio into the recognizer instead of opening the device
 *   microphone. Honored by [MlKitAsrService], [SpeechProcessorAsrService], and
 *   [SystemSpeechAsrService] (API 33+).
 * @property exclusiveSession Whether this is an unattended transcription of a complete recording
 *   (for example a Local API request) rather than live dictation. Honored by
 *   [SpeechProcessorAsrService]. Such a session never preempts a running one (the flow fails with
 *   [AsrServiceError.RecognizerBusy]), is not affected by [AsrService.stopRecording] and
 *   [AsrService.cancelRecording] (cancel the flow's collector instead), and fails with
 *   [AsrServiceError.SessionInterrupted], instead of completing with a partial transcript, when it
 *   is preempted by live dictation or the engine is released. The recording is transcribed in windows
 *   cut at quiet points (see [SpeechWindowSplitter]), and there are no interim results. Requires
 *   [externalAudioSource].
 * @property onFinalSegment Receives each finalized segment with the timestamps the engine reported
 *   for it. Honored by [SpeechProcessorAsrService], which calls it on a background thread.
 */
data class AsrRecordingOptions(
  val showInterimResults: Boolean = AsrDefaults.SHOW_INTERIM_RESULTS,
  val externalAudioSource: (() -> ParcelFileDescriptor?)? = null,
  val exclusiveSession: Boolean = false,
  val onFinalSegment: ((AsrTranscriptSegment) -> Unit)? = null,
) {
  companion object {
    val DEFAULT: AsrRecordingOptions = AsrRecordingOptions()
  }
}
