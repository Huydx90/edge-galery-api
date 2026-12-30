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

import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.http.HttpRequestCloseHandlerKey
import io.ktor.server.request.httpVersion
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.utils.io.InternalAPI
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancel

/** A failed `/v1/audio` request, carrying the HTTP response it maps to. */
class AudioApiException(
  val httpStatus: Int,
  val code: String,
  override val message: String,
  val param: String? = null,
  val retryAfterSeconds: Int? = null,
  cause: Throwable? = null,
) : Exception(message, cause)

internal fun badRequest(code: String, message: String, param: String? = null) =
  AudioApiException(httpStatus = 400, code = code, message = message, param = param)

internal suspend fun respondAudioApiError(call: ApplicationCall, error: AudioApiException) {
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
 * Cancels [call] when the client disconnects, so that an abandoned upload does not keep the engine
 * busy.
 *
 * This is what Ktor's `HttpRequestLifecycle` plugin does, except that CIO also reports a connection
 * as closed as soon as it has read the last request on it. A request sent with
 * `Connection: close` would then always be cancelled, so those run to completion instead.
 */
@OptIn(InternalAPI::class)
internal fun cancelOnDisconnect(call: ApplicationCall) {
  val connection = call.request.headers[HttpHeaders.Connection]?.lowercase(Locale.ROOT).orEmpty()
  if (call.request.httpVersion != "HTTP/1.1" || "close" in connection || "upgrade" in connection) return
  call.attributes.put(HttpRequestCloseHandlerKey) {
    call.coroutineContext.cancel(CancellationException("The client disconnected."))
  }
}
