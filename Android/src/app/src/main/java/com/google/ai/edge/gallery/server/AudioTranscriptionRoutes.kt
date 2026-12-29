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

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.cio.CIOMultipartDataBase
import io.ktor.http.content.MultiPartData
import io.ktor.http.content.PartData
import io.ktor.server.application.ApplicationCall
import io.ktor.server.http.HttpRequestCloseHandlerKey
import io.ktor.server.request.contentLength
import io.ktor.server.request.contentType
import io.ktor.server.request.httpVersion
import io.ktor.server.request.receiveChannel
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.InternalAPI
import io.ktor.utils.io.discard
import io.ktor.utils.io.readAvailable
import java.io.File
import java.io.RandomAccessFile
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable

/** Largest accepted audio file. */
const val MAX_AUDIO_BYTES = 25L * 1024 * 1024

/** Shortest accepted recording. */
const val MIN_AUDIO_DURATION_SECONDS = 180

/** Requests that may be uploading, queued, or running at once; bounds the disk space used. */
internal const val MAX_PENDING_TRANSCRIPTIONS = 4

/** Allowance for the multipart framing and text fields around the file. */
private const val MAX_FORM_OVERHEAD_BYTES = 256L * 1024
private const val MAX_FORM_PARTS = 32
private const val COPY_BUFFER_BYTES = 64 * 1024
private const val QUEUE_FULL_RETRY_AFTER_SECONDS = 10

private val LANGUAGE_REGEX = Regex("[A-Za-z]{2}")
private val TIMESTAMP_GRANULARITIES = setOf("word", "segment")

/** `json` response of `POST /v1/audio/transcriptions`. */
@Serializable data class TranscriptionResponse(val text: String)

/**
 * `verbose_json` response of `POST /v1/audio/transcriptions`.
 *
 * Holds only what the engine reports. It provides neither word timestamps, confidence, nor the
 * detected language, so `words`, `language`, and the like are left out rather than made up.
 */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class VerboseTranscriptionResponse(
  @EncodeDefault val task: String = "transcribe",
  /** Length of the uploaded audio in seconds. */
  val duration: Double,
  val text: String,
  val segments: List<TranscriptionSegment>,
)

/** A segment finalized by the engine; [start] and [end] are in seconds. */
@Serializable
data class TranscriptionSegment(
  val id: Int,
  val start: Double,
  val end: Double,
  val text: String,
)

private enum class TranscriptionFormat {
  JSON,
  VERBOSE_JSON,
  TEXT,
}

/** Handles `POST /v1/audio/transcriptions`. */
internal class AudioTranscriptionHandler(
  private val gateway: AudioTranscriptionGateway,
  private val logger: LocalApiLogger,
) {
  private val pendingRequests = AtomicInteger(0)
  private val isUploadDirectoryPurged = AtomicBoolean(false)

  suspend fun handle(call: ApplicationCall) {
    logger.add("POST audio/transcriptions from ${call.request.local.remoteHost}")
    call.response.header(HttpHeaders.AccessControlExposeHeaders, HttpHeaders.RetryAfter)
    try {
      cancelOnDisconnect(call)
      val pending = pendingRequests.incrementAndGet()
      try {
        if (pending > MAX_PENDING_TRANSCRIPTIONS) {
          throw TranscriptionException(
            httpStatus = 503,
            code = "asr_busy",
            message = "Too many transcription requests are waiting.",
            retryAfterSeconds = QUEUE_FULL_RETRY_AFTER_SECONDS,
          )
        }
        process(call)
      } finally {
        pendingRequests.decrementAndGet()
      }
    } catch (e: CancellationException) {
      throw e
    } catch (e: TranscriptionException) {
      logger.add("Transcription failed: ${e.code}")
      respondError(call, e)
    } catch (e: Exception) {
      logger.add("Transcription failed: ${e.javaClass.simpleName}")
      respondError(
        call,
        TranscriptionException(500, "transcription_error", e.message ?: "Transcription failed."),
      )
    }
  }

  private suspend fun process(call: ApplicationCall) {
    val upload = createUploadFile()
    try {
      val form = receiveForm(call, upload)
      val wav =
        withContext(Dispatchers.IO) {
          val info =
            try {
              WavAudio.parse(upload)
            } catch (e: InvalidWavException) {
              throw badRequest("invalid_audio", "Invalid audio file. ${e.message}", "file")
            }
          // Drops any chunks after the samples, so that they are not read as audio.
          RandomAccessFile(upload, "rw").use { it.setLength(info.dataOffset + info.dataSize) }
          info
        }
      if (wav.durationSeconds < MIN_AUDIO_DURATION_SECONDS) {
        throw badRequest(
          "audio_too_short",
          "Audio is ${formatSeconds(wav.durationSeconds)} s long; at least " +
            "$MIN_AUDIO_DURATION_SECONDS s is required.",
          "file",
        )
      }

      val startedAtMs = System.currentTimeMillis()
      val result =
        gateway.transcribe(
          TranscriptionRequest(
            pcmFile = upload,
            pcmOffset = wav.dataOffset,
            modelId = form.model,
            language = form.language,
          )
        )
      logger.add(
        "Transcribed ${formatSeconds(wav.durationSeconds)} s of audio in " +
          "${System.currentTimeMillis() - startedAtMs} ms"
      )
      when (form.format) {
        TranscriptionFormat.JSON -> call.respond(HttpStatusCode.OK, TranscriptionResponse(result.text))
        TranscriptionFormat.VERBOSE_JSON ->
          call.respond(
            HttpStatusCode.OK,
            VerboseTranscriptionResponse(
              duration = wav.durationSeconds,
              text = result.text,
              segments =
                result.segments.mapIndexed { index, segment ->
                  TranscriptionSegment(
                    id = index,
                    start = segment.startMs / 1000.0,
                    end = segment.endMs / 1000.0,
                    text = segment.text,
                  )
                },
            ),
          )
        TranscriptionFormat.TEXT -> call.respondText(result.text, ContentType.Text.Plain)
      }
    } finally {
      withContext(NonCancellable + Dispatchers.IO) { upload.delete() }
    }
  }

  private class Form(val model: String?, val language: String?, val format: TranscriptionFormat)

  /** Reads the form, writing its `file` part to [upload]. */
  private suspend fun receiveForm(call: ApplicationCall, upload: File): Form {
    if (!call.request.contentType().match(ContentType.MultiPart.FormData)) {
      throw badRequest("invalid_request", "The request body must be multipart/form-data.")
    }
    val maxBodyBytes = MAX_AUDIO_BYTES + MAX_FORM_OVERHEAD_BYTES
    if ((call.request.contentLength() ?: 0L) > maxBodyBytes) throw fileTooLarge()

    // Ktor's own receiveMultipart() runs the parser as a child of the call, so that a malformed form
    // cancels the call and the client gets no response. This parser fails on its own.
    val parserJob = SupervisorJob(currentCoroutineContext()[Job])
    try {
      return readForm(
        @OptIn(InternalAPI::class)
        CIOMultipartDataBase(
          coroutineContext = currentCoroutineContext() + parserJob + Dispatchers.Unconfined,
          channel = call.receiveChannel(),
          contentType = call.request.headers[HttpHeaders.ContentType].orEmpty(),
          contentLength = call.request.contentLength(),
          formFieldLimit = 2 * MAX_AUDIO_BYTES,
        ),
        upload,
      )
    } catch (e: CancellationException) {
      currentCoroutineContext().ensureActive()
      throw malformedForm()
    } catch (e: TranscriptionException) {
      throw e
    } catch (e: Exception) {
      throw malformedForm()
    } finally {
      parserJob.cancel()
    }
  }

  /**
   * Reads all parts before reporting the first error, because a client that is still sending would
   * see its connection reset instead of the response.
   */
  private suspend fun readForm(multipart: MultiPartData, upload: File): Form {
    var error: TranscriptionException? = null
    var hasFile = false
    var model: String? = null
    var language: String? = null
    var format = TranscriptionFormat.JSON
    var partCount = 0
    while (true) {
      val part =
        try {
          multipart.readPart() ?: break
        } catch (e: CancellationException) {
          throw e
        } catch (e: Exception) {
          throw error ?: e
        }
      try {
        if (++partCount > MAX_FORM_PARTS) {
          throw badRequest("invalid_request", "The form has too many fields.")
        }
        when (part) {
          is PartData.FileItem ->
            if (part.name != "file" || error != null) {
              part.provider().discard()
            } else if (hasFile) {
              part.provider().discard()
              throw badRequest("invalid_request", "Only one file is allowed.", "file")
            } else {
              hasFile = true
              saveFile(part.provider(), upload)
            }
          is PartData.FormItem -> {
            val value = part.value.trim()
            when (part.name) {
              "model" -> model = value.ifEmpty { null }
              "language" -> language = parseLanguage(value)
              "response_format" -> format = parseFormat(value)
              "timestamp_granularities[]",
              "timestamp_granularities" -> checkTimestampGranularity(value)
            }
          }
          else -> {}
        }
      } catch (e: TranscriptionException) {
        if (partCount > MAX_FORM_PARTS) throw e
        error = error ?: e
      } finally {
        part.dispose()
      }
    }
    error?.let { throw it }
    if (!hasFile) throw badRequest("invalid_request", "The 'file' field is required.", "file")
    return Form(model = model, language = language, format = format)
  }

  private suspend fun saveFile(source: ByteReadChannel, target: File) =
    withContext(Dispatchers.IO) {
      var total = 0L
      try {
        target.outputStream().use { output ->
          val buffer = ByteArray(COPY_BUFFER_BYTES)
          while (true) {
            val count = source.readAvailable(buffer, 0, buffer.size)
            if (count < 0) break
            total += count
            // The rest of a file that is too large is read but not stored; see readForm().
            if (total <= MAX_AUDIO_BYTES) output.write(buffer, 0, count)
          }
        }
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        // The parser gives up on files far beyond the limit.
        if (total <= MAX_AUDIO_BYTES) throw e
      }
      if (total > MAX_AUDIO_BYTES) throw fileTooLarge()
    }

  private suspend fun createUploadFile(): File =
    withContext(Dispatchers.IO) {
      val directory = gateway.uploadDirectory
      // Uploads normally never outlive their request; this covers a killed process.
      if (isUploadDirectoryPurged.compareAndSet(false, true)) {
        directory.listFiles()?.forEach { it.delete() }
      }
      directory.mkdirs()
      File.createTempFile("upload", ".wav", directory)
    }

  private suspend fun respondError(call: ApplicationCall, error: TranscriptionException) {
    drainBody(call)
    error.retryAfterSeconds?.let { call.response.header(HttpHeaders.RetryAfter, it.toString()) }
    call.respond(
      HttpStatusCode.fromValue(error.httpStatus),
      OpenAiErrorBody(
        error =
          OpenAiError(
            message = error.message,
            type = if (error.httpStatus >= 500) "server_error" else "invalid_request_error",
            param = error.param,
            code = error.code,
          )
      ),
    )
  }

  /**
   * Reads what is left of a rejected upload, within limits: a client that is still sending would
   * otherwise see its connection reset instead of the error. A client that sent
   * `Expect: 100-continue` holds back the body until it has seen the response.
   */
  private suspend fun drainBody(call: ApplicationCall) {
    if (call.request.headers[HttpHeaders.Expect] != null) return
    try {
      call.request.receiveChannel().discard(4 * MAX_AUDIO_BYTES)
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      // The body was already consumed or is broken; the response can still be sent.
    }
  }
}

/**
 * Cancels [call] when the client disconnects, so that an abandoned upload does not keep the engine
 * busy.
 *
 * This is what Ktor's `HttpRequestLifecycle` plugin does, except that CIO also reports a connection
 * as closed as soon as it has read the last request on it. A request sent with
 * `Connection: close` would then always be cancelled, so those run to completion instead.
 */
@OptIn(InternalAPI::class)
private fun cancelOnDisconnect(call: ApplicationCall) {
  val connection = call.request.headers[HttpHeaders.Connection]?.lowercase(Locale.ROOT).orEmpty()
  if (call.request.httpVersion != "HTTP/1.1" || "close" in connection || "upgrade" in connection) return
  call.attributes.put(HttpRequestCloseHandlerKey) {
    call.coroutineContext.cancel(CancellationException("The client disconnected."))
  }
}

private fun parseLanguage(value: String): String? {
  if (value.isEmpty()) return null
  if (!LANGUAGE_REGEX.matches(value)) {
    throw badRequest(
      "invalid_language",
      "'language' must be an ISO-639-1 code such as 'en'.",
      "language",
    )
  }
  return value
}

private fun parseFormat(value: String): TranscriptionFormat =
  when (value) {
    "",
    "json" -> TranscriptionFormat.JSON
    "verbose_json" -> TranscriptionFormat.VERBOSE_JSON
    "text" -> TranscriptionFormat.TEXT
    else ->
      throw badRequest(
        "unsupported_response_format",
        "'response_format' must be 'json', 'verbose_json', or 'text'.",
        "response_format",
      )
  }

/**
 * Segment timestamps are always part of `verbose_json`. `word` is accepted, but the engine reports
 * no word timestamps, so the response then has no `words`.
 */
private fun checkTimestampGranularity(value: String) {
  if (value !in TIMESTAMP_GRANULARITIES) {
    throw badRequest(
      "invalid_request",
      "'timestamp_granularities[]' must be 'segment' or 'word'.",
      "timestamp_granularities",
    )
  }
}

private fun badRequest(code: String, message: String, param: String? = null) =
  TranscriptionException(httpStatus = 400, code = code, message = message, param = param)

private fun malformedForm() =
  badRequest("invalid_request", "The multipart form is malformed or incomplete.")

private fun fileTooLarge() =
  TranscriptionException(
    httpStatus = 413,
    code = "file_too_large",
    message = "The audio file exceeds the ${MAX_AUDIO_BYTES / (1024 * 1024)} MB limit.",
    param = "file",
  )

private fun formatSeconds(seconds: Double): String = String.format(Locale.ROOT, "%.1f", seconds)
