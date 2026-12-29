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

import com.google.ai.edge.gallery.services.asr.AsrTranscriptSegment
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Tests the transcription endpoint over real sockets, with a fake speech engine. */
class AudioTranscriptionRoutesTest {
  @get:Rule val folder = TemporaryFolder()

  private class NoOpLogger : LocalApiLogger {
    override fun add(message: String) {}

    override fun recordInference(startedAtMs: Long, firstTokenAtMs: Long, generatedTokens: Int) {}

    override fun recordContextUsage(
      promptTokens: Int,
      reservedOutputTokens: Int,
      contextLimitTokens: Int,
    ) {}
  }

  private class FakeGateway(override val uploadDirectory: File) : AudioTranscriptionGateway {
    val requests = CopyOnWriteArrayList<TranscriptionRequest>()
    val pcmSizes = CopyOnWriteArrayList<Long>()
    val started = Semaphore(0)
    val cancelled = AtomicInteger()
    @Volatile var onTranscribe: suspend () -> Unit = {}

    override suspend fun listModels() = listOf(TranscriptionModel("parakeet", isDefault = true))

    override suspend fun transcribe(request: TranscriptionRequest): Transcription {
      requests.add(request)
      pcmSizes.add(request.pcmFile.length() - request.pcmOffset)
      started.release()
      try {
        onTranscribe()
      } catch (e: CancellationException) {
        cancelled.incrementAndGet()
        throw e
      }
      return Transcription("Xin chào.", listOf(AsrTranscriptSegment("Xin chào.", 160, 2400)))
    }
  }

  private class Response(val status: Int, val body: String, val headers: Map<String, String>) {
    val json: JsonObject
      get() = Json.parseToJsonElement(body).jsonObject

    val errorCode: String?
      get() = json["error"]?.jsonObject?.get("code")?.jsonPrimitive?.content
  }

  private lateinit var gateway: FakeGateway
  private lateinit var server: io.ktor.server.engine.EmbeddedServer<*, *>
  private val port = ServerSocket(0).use { it.localPort }
  private val validWav = TestWav.ofSeconds(180)

  @Before
  fun setUp() {
    gateway = FakeGateway(folder.newFolder("uploads"))
    File(gateway.uploadDirectory, "stale.wav").writeText("left by a killed process")
    server =
      io.ktor.server.engine.embeddedServer(io.ktor.server.cio.CIO, port = port, host = "127.0.0.1") {
        localApiModule(
          activeModelProvider =
            object : ActiveModelProvider {
              override fun activeModelName() = "gemma"
            },
          inferenceGateway =
            object : InferenceGateway {
              override suspend fun complete(
                request: OpenAiChatRequest,
                onDelta: ((InferenceDelta) -> Unit)?,
              ) =
                OpenAiChatResponse(
                  id = "c",
                  created = 0,
                  model = "gemma",
                  choices = listOf(OpenAiChoice(message = OpenAiAssistantMessage(content = "hi"))),
                )
            },
          logger = NoOpLogger(),
          audioTranscriptionGateway = gateway,
        )
      }
    server.start(wait = false)
  }

  @After
  fun tearDown() {
    server.stop(0, 1000)
  }

  private fun multipart(fields: List<Pair<String, String>>, file: ByteArray?): ByteArray {
    val out = ByteArrayOutputStream()
    // The file goes first, as with curl, with a misleading type that must not be trusted.
    if (file != null) {
      out.write(
        ("--B\r\nContent-Disposition: form-data; name=\"file\"; filename=\"a.wav\"\r\n" +
            "Content-Type: audio/wav\r\n\r\n")
          .toByteArray()
      )
      out.write(file)
      out.write("\r\n".toByteArray())
    }
    for ((name, value) in fields) {
      out.write(
        "--B\r\nContent-Disposition: form-data; name=\"$name\"\r\n\r\n$value\r\n".toByteArray()
      )
    }
    out.write("--B--\r\n".toByteArray())
    return out.toByteArray()
  }

  private fun send(
    method: String,
    path: String,
    contentType: String? = null,
    body: ByteArray? = null,
    chunked: Boolean = false,
  ): Response {
    val connection = URL("http://127.0.0.1:$port$path").openConnection() as HttpURLConnection
    connection.requestMethod = method
    connection.readTimeout = 20_000
    if (body != null) {
      connection.doOutput = true
      if (chunked) connection.setChunkedStreamingMode(8192)
      else connection.setFixedLengthStreamingMode(body.size)
      connection.setRequestProperty("Content-Type", contentType)
      connection.outputStream.use { it.write(body) }
    }
    val status = connection.responseCode
    val stream = if (status >= 400) connection.errorStream else connection.inputStream
    return Response(
      status,
      stream?.use { it.readBytes().toString(Charsets.UTF_8) }.orEmpty(),
      connection.headerFields.filterKeys { it != null }.mapValues { it.value.first() },
    )
  }

  private fun transcribe(
    vararg fields: Pair<String, String>,
    file: ByteArray? = validWav,
    path: String = "/v1/audio/transcriptions",
    chunked: Boolean = false,
  ): Response =
    send(
      "POST",
      path,
      "multipart/form-data; boundary=B",
      multipart(fields.toList(), file),
      chunked,
    )

  private fun assertUploadsDeleted() {
    val deadline = System.currentTimeMillis() + 5_000
    while (gateway.uploadDirectory.list()!!.isNotEmpty()) {
      assertTrue("uploads left behind", System.currentTimeMillis() < deadline)
      Thread.sleep(20)
    }
  }

  private fun assertError(response: Response, status: Int, code: String) {
    assertEquals(response.body, code, response.errorCode)
    assertEquals(status, response.status)
    assertNotNull(response.json["error"]!!.jsonObject["message"])
    assertEquals("*", response.headers["Access-Control-Allow-Origin"])
    assertUploadsDeleted()
  }

  @Test
  fun responseFormats() {
    val default = transcribe()
    assertEquals(200, default.status)
    assertEquals("""{"text":"Xin chào."}""", default.body)
    assertEquals("*", default.headers["Access-Control-Allow-Origin"])
    assertEquals(default.body, transcribe("response_format" to "json").body)

    val text = transcribe("response_format" to "text")
    assertEquals("Xin chào.", text.body)
    assertTrue(text.headers["Content-Type"]!!.startsWith("text/plain"))

    val verbose =
      transcribe("response_format" to "verbose_json", "timestamp_granularities[]" to "word")
    assertEquals(
      """{"task":"transcribe","duration":180.0,"text":"Xin chào.",""" +
        """"segments":[{"id":0,"start":0.16,"end":2.4,"text":"Xin chào."}]}""",
      verbose.body,
    )
    assertError(transcribe("response_format" to "srt"), 400, "unsupported_response_format")
  }

  @Test
  fun acceptsShortRecordings() {
    assertEquals(200, transcribe(file = TestWav.ofSeconds(1)).status)
  }

  @Test
  fun passesTheRequestOn_withoutTrailingChunks() {
    val wav =
      TestWav.riff(
        TestWav.fmt(),
        TestWav.chunk("data", ByteArray(180 * 32_000)),
        TestWav.chunk("LIST", ByteArray(100)),
      )
    assertEquals(200, transcribe("model" to "parakeet", "language" to "en", file = wav).status)
    val request = gateway.requests.single()
    assertEquals("parakeet", request.modelId)
    assertEquals("en", request.language)
    assertEquals(180L * 32_000, gateway.pcmSizes.single())

    assertEquals(200, transcribe(path = "/audio/transcriptions", chunked = true).status)
    assertEquals(null, gateway.requests.last().modelId)
    assertUploadsDeleted()
  }

  @Test
  fun rejectsInvalidRequests() {
    assertError(transcribe(file = null), 400, "invalid_request")
    assertError(transcribe("file" to "not a file", file = null), 400, "invalid_request")
    assertError(transcribe("language" to "english"), 400, "invalid_language")
    assertError(transcribe("timestamp_granularities[]" to "char"), 400, "invalid_request")
    assertError(transcribe(file = "mp3?".toByteArray()), 400, "invalid_audio")
    val stereo = TestWav.ofSeconds(180, TestWav.fmt(sampleRate = 8_000))
    assertError(transcribe(file = stereo), 400, "invalid_audio")
    val path = "/v1/audio/transcriptions"
    assertError(send("POST", path, "application/json", "{}".toByteArray()), 400, "invalid_request")
    val cutOff = multipart(emptyList(), validWav).copyOf(5000)
    assertError(send("POST", path, "multipart/form-data; boundary=B", cutOff), 400, "invalid_audio")
    val noForm = "no multipart here".toByteArray()
    assertError(send("POST", path, "multipart/form-data; boundary=B", noForm), 400, "invalid_request")
    assertError(send("POST", path, "multipart/form-data", noForm), 400, "invalid_request")
    val badHeaders = "--B\r\nbroken\r\n\r\nx".toByteArray()
    assertError(
      send("POST", path, "multipart/form-data; boundary=B", badHeaders),
      400,
      "invalid_request",
    )
    assertTrue(gateway.requests.isEmpty())
  }

  @Test
  fun rejectsOversizedFiles_withAndWithoutContentLength() {
    val limit = ByteArray(MAX_AUDIO_BYTES.toInt())
    val wav = TestWav.riff(TestWav.fmt(), TestWav.chunk("data", ByteArray(limit.size - 44)))
    wav.copyInto(limit)
    assertEquals(200, transcribe(file = limit).status)
    assertError(transcribe(file = limit + ByteArray(1)), 413, "file_too_large")
    val large = limit + ByteArray(5_000_000)
    assertError(transcribe(file = large), 413, "file_too_large")
    assertError(transcribe(file = large, chunked = true), 413, "file_too_large")
    val huge = limit + ByteArray(35_000_000)
    assertError(transcribe(file = huge, chunked = true), 413, "file_too_large")
  }

  @Test
  fun gatewayErrors() {
    gateway.onTranscribe = {
      throw TranscriptionException(503, "asr_busy", "Busy.", retryAfterSeconds = 5)
    }
    val busy = transcribe()
    assertError(busy, 503, "asr_busy")
    assertEquals("5", busy.headers["Retry-After"])
    gateway.onTranscribe = { throw TranscriptionException(404, "model_not_found", "No.") }
    assertError(transcribe("model" to "x"), 404, "model_not_found")
    gateway.onTranscribe = { error("boom") }
    assertError(transcribe(), 500, "transcription_error")
  }

  @Test
  fun chatAndOtherRoutesWork_whileTranscribing_andTheQueueIsBounded() {
    gateway.onTranscribe = { delay(3_000) }
    val pool = Executors.newFixedThreadPool(MAX_PENDING_TRANSCRIPTIONS)
    val running = (1..MAX_PENDING_TRANSCRIPTIONS).map { pool.submit<Response> { transcribe() } }
    assertTrue(gateway.started.tryAcquire(MAX_PENDING_TRANSCRIPTIONS, 10, TimeUnit.SECONDS))
    val rejected = send(
      "POST",
      "/v1/audio/transcriptions",
      "multipart/form-data; boundary=B",
      multipart(emptyList(), validWav),
    )
    assertEquals("asr_busy", rejected.errorCode)
    assertEquals("10", rejected.headers["Retry-After"])
    val chat = """{"model":"gemma","messages":[{"role":"user","content":"hi"}]}"""
    assertEquals(
      200,
      send("POST", "/v1/chat/completions", "application/json", chat.toByteArray()).status,
    )
    assertFalse(running.any { it.isDone })
    running.forEach { assertEquals(200, it.get().status) }
    pool.shutdown()
    assertUploadsDeleted()
  }

  private fun openRequest(connectionHeader: String): Socket {
    val body = multipart(emptyList(), validWav)
    val socket = Socket("127.0.0.1", port)
    socket.soTimeout = 20_000
    socket.getOutputStream().run {
      write(
        ("POST /v1/audio/transcriptions HTTP/1.1\r\nHost: x\r\n$connectionHeader" +
            "Content-Type: multipart/form-data; boundary=B\r\nContent-Length: ${body.size}\r\n\r\n")
          .toByteArray()
      )
      write(body)
      flush()
    }
    return socket
  }

  @Test
  fun clientDisconnect_cancelsTheTranscription_andDeletesTheUpload() {
    gateway.onTranscribe = { delay(60_000) }
    val socket = openRequest(connectionHeader = "")
    assertTrue(gateway.started.tryAcquire(10, TimeUnit.SECONDS))
    assertEquals(1, gateway.uploadDirectory.list()!!.size)
    socket.close()
    assertUploadsDeleted()
    assertEquals(1, gateway.cancelled.get())
  }

  @Test
  fun disconnectDuringUpload_deletesTheUpload() {
    val body = multipart(emptyList(), validWav)
    Socket("127.0.0.1", port).use { socket ->
      socket.getOutputStream().write(
        ("POST /v1/audio/transcriptions HTTP/1.1\r\nHost: x\r\n" +
            "Content-Type: multipart/form-data; boundary=B\r\nContent-Length: ${body.size}\r\n\r\n")
          .toByteArray() + body.copyOf(3_000_000)
      )
      val deadline = System.currentTimeMillis() + 5_000
      while (gateway.uploadDirectory.listFiles()!!.none { it.length() > 100_000 }) {
        assertTrue(System.currentTimeMillis() < deadline)
        Thread.sleep(10)
      }
    }
    assertUploadsDeleted()
    assertTrue(gateway.requests.isEmpty())
  }

  @Test
  fun connectionCloseHeader_doesNotCancelTheTranscription() {
    gateway.onTranscribe = { delay(500) }
    val response =
      openRequest(connectionHeader = "Connection: close\r\n").use {
        it.getInputStream().readBytes().toString(Charsets.UTF_8)
      }
    assertTrue(response, response.startsWith("HTTP/1.1 200"))
    assertTrue(response, response.contains("Xin chào."))
  }

  @Test
  fun preflightAndModels() {
    for (path in listOf("/v1/audio/transcriptions", "/audio/transcriptions")) {
      val preflight = send("OPTIONS", path)
      assertEquals(204, preflight.status)
      assertEquals("*", preflight.headers["Access-Control-Allow-Origin"])
      assertTrue(preflight.headers["Access-Control-Allow-Methods"]!!.contains("POST"))
    }
    assertEquals(
      """{"object":"list","data":[""" +
        """{"id":"gemma","object":"model","created":0,"owned_by":"local","type":"chat"},""" +
        """{"id":"parakeet","object":"model","created":0,"owned_by":"local","type":"asr",""" +
        """"default":true}]}""",
      send("GET", "/v1/models").body,
    )
  }
}
