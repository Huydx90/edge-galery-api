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

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.SonicAudioProcessor
import androidx.media3.common.util.UnstableApi
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receive
import io.ktor.server.response.header
import io.ktor.server.response.respondBytes
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** Longest accepted text, as in the OpenAI API. */
const val MAX_SPEECH_INPUT_CHARS = 4096

/** Requests that may be queued or running at once. */
internal const val MAX_PENDING_SPEECH_REQUESTS = 4

private const val QUEUE_FULL_RETRY_AFTER_SECONDS = 10
private const val WAV_HEADER_BYTES = 44
private const val BYTES_PER_SAMPLE = 2
private val SPEED_RANGE = 0.25f..4f

/** Body of `POST /v1/audio/speech`. */
@Serializable
data class SpeechRequestBody(
  val input: String,
  val model: String? = null,
  val voice: String? = null,
  @SerialName("response_format") val responseFormat: String? = null,
  val speed: Float = 1f,
  @SerialName("stream_format") val streamFormat: String? = null,
)

/** Handles `POST /v1/audio/speech`. */
internal class AudioSpeechHandler(
  private val gateway: AudioSpeechGateway,
  private val logger: LocalApiLogger,
) {
  private val pendingRequests = AtomicInteger(0)

  suspend fun handle(call: ApplicationCall) {
    logger.add("POST audio/speech from ${call.request.local.remoteHost}")
    call.response.header(HttpHeaders.AccessControlExposeHeaders, HttpHeaders.RetryAfter)
    try {
      cancelOnDisconnect(call)
      val body = receiveBody(call)
      val pending = pendingRequests.incrementAndGet()
      try {
        if (pending > MAX_PENDING_SPEECH_REQUESTS) {
          throw AudioApiException(
            httpStatus = 503,
            code = "tts_busy",
            message = "Too many speech requests are waiting.",
            retryAfterSeconds = QUEUE_FULL_RETRY_AFTER_SECONDS,
          )
        }
        process(call, body)
      } finally {
        pendingRequests.decrementAndGet()
      }
    } catch (e: CancellationException) {
      throw e
    } catch (e: AudioApiException) {
      logger.add("Speech failed: ${e.code}")
      respondAudioApiError(call, e)
    } catch (e: Exception) {
      logger.add("Speech failed: ${e.javaClass.simpleName}")
      respondAudioApiError(
        call,
        AudioApiException(500, "speech_error", e.message ?: "Speech synthesis failed."),
      )
    }
  }

  private suspend fun receiveBody(call: ApplicationCall): SpeechRequestBody {
    val body =
      try {
        call.receive<SpeechRequestBody>()
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        throw badRequest("invalid_request", e.message ?: "The request body must be JSON.")
      }
    if (body.input.isBlank()) throw badRequest("invalid_input", "'input' is empty.", "input")
    if (body.input.length > MAX_SPEECH_INPUT_CHARS) {
      throw badRequest(
        "input_too_long",
        "'input' has ${body.input.length} characters; at most $MAX_SPEECH_INPUT_CHARS are allowed.",
        "input",
      )
    }
    if (body.responseFormat !in setOf(null, "wav", "pcm")) {
      throw badRequest(
        "unsupported_response_format",
        "'response_format' must be 'wav' or 'pcm'.",
        "response_format",
      )
    }
    if (body.speed !in SPEED_RANGE) {
      throw badRequest(
        "invalid_speed",
        "'speed' must be between ${SPEED_RANGE.start} and ${SPEED_RANGE.endInclusive}.",
        "speed",
      )
    }
    if (body.streamFormat !in setOf(null, "audio")) {
      throw badRequest("invalid_request", "'stream_format' must be 'audio'.", "stream_format")
    }
    return body
  }

  private suspend fun process(call: ApplicationCall, body: SpeechRequestBody) {
    val startedAtMs = System.currentTimeMillis()
    val spoken =
      gateway.synthesize(
        SpeechRequest(
          text = body.input,
          modelId = body.model?.trim()?.ifEmpty { null },
          voice = body.voice?.trim()?.ifEmpty { null },
        )
      )
    val pcm = withContext(Dispatchers.Default) { changeSpeed(spoken, body.speed) }
    logger.add(
      "Spoke ${body.input.length} characters as ${pcm.size / BYTES_PER_SAMPLE * 10L /
        SPEECH_SAMPLE_RATE_HZ / 10.0} s of audio in ${System.currentTimeMillis() - startedAtMs} ms"
    )
    if (body.responseFormat == "pcm") {
      call.respondBytes(pcm, ContentType("audio", "pcm"))
    } else {
      call.respondBytes(wavHeader(pcm.size) + pcm, ContentType("audio", "wav"))
    }
  }
}

/** Header of a WAV file with [dataSize] bytes of 16-bit mono PCM at [SPEECH_SAMPLE_RATE_HZ]. */
internal fun wavHeader(dataSize: Int): ByteArray =
  ByteBuffer.allocate(WAV_HEADER_BYTES)
    .order(ByteOrder.LITTLE_ENDIAN)
    .put("RIFF".toByteArray())
    .putInt(WAV_HEADER_BYTES - 8 + dataSize)
    .put("WAVEfmt ".toByteArray())
    .putInt(16)
    .putShort(1) // PCM
    .putShort(1) // Mono
    .putInt(SPEECH_SAMPLE_RATE_HZ)
    .putInt(SPEECH_SAMPLE_RATE_HZ * BYTES_PER_SAMPLE)
    .putShort(BYTES_PER_SAMPLE.toShort())
    .putShort((8 * BYTES_PER_SAMPLE).toShort())
    .put("data".toByteArray())
    .putInt(dataSize)
    .array()

/** Changes the tempo of [pcm] but not its pitch. The engine itself has one fixed speed. */
@OptIn(UnstableApi::class)
internal fun changeSpeed(pcm: ByteArray, speed: Float): ByteArray {
  val sonic = SonicAudioProcessor()
  sonic.setSpeed(speed)
  sonic.configure(AudioProcessor.AudioFormat(SPEECH_SAMPLE_RATE_HZ, 1, C.ENCODING_PCM_16BIT))
  if (!sonic.isActive) return pcm
  sonic.flush(AudioProcessor.StreamMetadata.DEFAULT)
  sonic.queueInput(ByteBuffer.wrap(pcm).order(ByteOrder.nativeOrder()))
  sonic.queueEndOfStream()
  val output = ByteArrayOutputStream((pcm.size / speed).toInt())
  while (!sonic.isEnded) {
    val buffer = sonic.output
    val chunk = ByteArray(buffer.remaining())
    buffer.get(chunk)
    output.write(chunk)
  }
  return output.toByteArray()
}
