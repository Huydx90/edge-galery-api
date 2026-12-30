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

import java.net.HttpURLConnection
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Tests `POST /v1/audio/speech` over real sockets with a fake gateway. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class AudioSpeechRoutesTest {
  private class NoOpLogger : LocalApiLogger {
    override fun add(message: String) {}

    override fun recordInference(startedAtMs: Long, firstTokenAtMs: Long, generatedTokens: Int) {}

    override fun recordContextUsage(
      promptTokens: Int,
      reservedOutputTokens: Int,
      contextLimitTokens: Int,
    ) {}
  }

  private class FakeGateway : AudioSpeechGateway {
    val requests = CopyOnWriteArrayList<SpeechRequest>()
    val started = Semaphore(0)
    val cancelled = Semaphore(0)
    @Volatile var onSynthesize: suspend () -> Unit = {}

    override suspend fun listModels() =
      listOf(SpeechModel("kokoro", isDefault = true), SpeechModel("pocket", isDefault = false))

    override suspend fun synthesize(request: SpeechRequest): ByteArray {
      requests.add(request)
      started.release()
      try {
        onSynthesize()
      } catch (e: CancellationException) {
        cancelled.release()
        throw e
      }
      return PCM
    }
  }

  private class Response(val status: Int, val bytes: ByteArray, val headers: Map<String, String>) {
    val json: JsonObject
      get() = Json.parseToJsonElement(bytes.toString(Charsets.UTF_8)).jsonObject

    val errorCode: String?
      get() = json["error"]?.jsonObject?.get("code")?.jsonPrimitive?.content
  }

  private val gateway = FakeGateway()
  private lateinit var server: io.ktor.server.engine.EmbeddedServer<*, *>
  private val port = ServerSocket(0).use { it.localPort }

  @Before
  fun setUp() {
    server =
      io.ktor.server.engine.embeddedServer(io.ktor.server.cio.CIO, port = port, host = "127.0.0.1") {
        localApiModule(
          activeModelProvider =
            object : ActiveModelProvider {
              override fun activeModelName(): String? = null
            },
          inferenceGateway =
            object : InferenceGateway {
              override suspend fun complete(
                request: OpenAiChatRequest,
                onDelta: ((InferenceDelta) -> Unit)?,
              ): OpenAiChatResponse = error("unused")
            },
          logger = NoOpLogger(),
          audioSpeechGateway = gateway,
        )
      }
    server.start(wait = false)
  }

  @After
  fun tearDown() {
    server.stop(0, 1000)
  }

  private fun send(method: String, path: String, body: String? = null): Response {
    val connection = URL("http://127.0.0.1:$port$path").openConnection() as HttpURLConnection
    connection.requestMethod = method
    connection.readTimeout = 20_000
    if (body != null) {
      connection.doOutput = true
      connection.setRequestProperty("Content-Type", "application/json")
      connection.outputStream.use { it.write(body.toByteArray()) }
    }
    val status = connection.responseCode
    val stream = if (status >= 400) connection.errorStream else connection.inputStream
    return Response(
      status,
      stream?.use { it.readBytes() } ?: ByteArray(0),
      connection.headerFields.filterKeys { it != null }.mapValues { it.value.first() },
    )
  }

  private fun speak(body: String, path: String = "/v1/audio/speech") = send("POST", path, body)

  private fun assertError(response: Response, status: Int, code: String, param: String? = null) {
    assertEquals(code, response.errorCode)
    assertEquals(status, response.status)
    assertEquals(
      param,
      response.json["error"]!!.jsonObject["param"]?.jsonPrimitive?.content,
    )
    assertEquals("*", response.headers["Access-Control-Allow-Origin"])
  }

  @Test
  fun returnsWav() {
    for (path in listOf("/v1/audio/speech", "/audio/speech")) {
      val response =
        speak("""{"model":"kokoro","input":"Hello.","voice":"af_heart","instructions":"x"}""", path)
      assertEquals(200, response.status)
      assertEquals("audio/wav", response.headers["Content-Type"])
      assertEquals("*", response.headers["Access-Control-Allow-Origin"])
      assertArrayEquals(wavHeader(PCM.size) + PCM, response.bytes)
    }
    assertEquals(SpeechRequest("Hello.", "kokoro", "af_heart"), gateway.requests.first())
  }

  @Test
  fun wavHeader_isValid() {
    val header = wavHeader(PCM.size)
    assertEquals(44, header.size)
    val b = java.nio.ByteBuffer.wrap(header).order(java.nio.ByteOrder.LITTLE_ENDIAN)
    assertEquals("RIFF", String(header, 0, 4))
    assertEquals(36 + PCM.size, b.getInt(4))
    assertEquals("WAVEfmt ", String(header, 8, 8))
    assertEquals(16, b.getInt(16))
    assertEquals(listOf(1, 1), listOf(b.getShort(20).toInt(), b.getShort(22).toInt()))
    assertEquals(listOf(24_000, 48_000), listOf(b.getInt(24), b.getInt(28)))
    assertEquals(listOf(2, 16), listOf(b.getShort(32).toInt(), b.getShort(34).toInt()))
    assertEquals("data", String(header, 36, 4))
    assertEquals(PCM.size, b.getInt(40))
  }

  @Test
  fun returnsRawPcm_andUsesDefaults() {
    val response = speak("""{"input":" Hi ","model":"","voice":null,"response_format":"pcm"}""")
    assertEquals("audio/pcm", response.headers["Content-Type"])
    assertArrayEquals(PCM, response.bytes)
    assertEquals(SpeechRequest(" Hi "), gateway.requests.single())
  }

  @Test
  fun speed_changesTheDurationButNotThePitch() {
    for (speed in listOf(0.5f, 0.75f, 1.5f, 2f)) {
      val pcm =
        speak("""{"input":"Hi","response_format":"pcm","speed":$speed}""").bytes
      assertEquals(PCM.size / speed, pcm.size.toFloat(), PCM.size * 0.03f)
      assertEquals("speed $speed", TONE_HZ, frequencyOf(pcm), 5.0)
    }
  }

  @Test
  fun rejectsInvalidRequests() {
    assertError(speak("{"), 400, "invalid_request")
    assertError(speak("{}"), 400, "invalid_request")
    assertError(speak("""{"input":" "}"""), 400, "invalid_input", "input")
    val long = "a".repeat(MAX_SPEECH_INPUT_CHARS)
    assertEquals(200, speak("""{"input":"$long"}""").status)
    assertError(speak("""{"input":"${long}a"}"""), 400, "input_too_long", "input")
    assertError(
      speak("""{"input":"Hi","response_format":"mp3"}"""),
      400,
      "unsupported_response_format",
      "response_format",
    )
    for (speed in listOf("0.2", "4.1", "0")) {
      assertError(speak("""{"input":"Hi","speed":$speed}"""), 400, "invalid_speed", "speed")
    }
    assertError(
      speak("""{"input":"Hi","stream_format":"sse"}"""),
      400,
      "invalid_request",
      "stream_format",
    )
    assertEquals(1, gateway.requests.size)
  }

  @Test
  fun reportsGatewayErrors() {
    gateway.onSynthesize = { throw AudioApiException(503, "tts_interrupted", "x", null, 5) }
    val response = speak("""{"input":"Hi"}""")
    assertError(response, 503, "tts_interrupted")
    assertEquals("5", response.headers["Retry-After"])
    gateway.onSynthesize = { error("boom") }
    assertError(speak("""{"input":"Hi"}"""), 500, "speech_error")
  }

  @Test
  fun limitsPendingRequests() {
    val release = CompletableDeferred<Unit>()
    gateway.onSynthesize = { release.await() }
    val statuses = CopyOnWriteArrayList<Int>()
    val threads =
      List(MAX_PENDING_SPEECH_REQUESTS) {
        thread { statuses.add(speak("""{"input":"Hi"}""").status) }
      }
    assertTrue(gateway.started.tryAcquire(MAX_PENDING_SPEECH_REQUESTS, 10, TimeUnit.SECONDS))
    val rejected = speak("""{"input":"Hi"}""")
    assertError(rejected, 503, "tts_busy")
    assertEquals("10", rejected.headers["Retry-After"])
    release.complete(Unit)
    threads.forEach { it.join() }
    assertEquals(List(MAX_PENDING_SPEECH_REQUESTS) { 200 }, statuses.toList())
    assertEquals(200, speak("""{"input":"Hi"}""").status)
  }

  @Test
  fun disconnect_cancelsTheRequest() {
    gateway.onSynthesize = { CompletableDeferred<Unit>().await() }
    val body = """{"input":"Hi"}"""
    Socket("127.0.0.1", port).use {
      it.getOutputStream()
        .write(
          ("POST /v1/audio/speech HTTP/1.1\r\nHost: x\r\nContent-Type: application/json\r\n" +
              "Content-Length: ${body.length}\r\n\r\n$body")
            .toByteArray()
        )
      assertTrue(gateway.started.tryAcquire(10, TimeUnit.SECONDS))
    }
    assertTrue(gateway.cancelled.tryAcquire(10, TimeUnit.SECONDS))
  }

  @Test
  fun answersPreflight_andListsModels() {
    for (path in listOf("/v1/audio/speech", "/audio/speech")) {
      val preflight = send("OPTIONS", path)
      assertEquals(204, preflight.status)
      assertEquals("*", preflight.headers["Access-Control-Allow-Origin"])
    }
    val models = send("GET", "/v1/models").json["data"]!!.jsonArray.map { it.jsonObject }
    assertEquals(listOf("kokoro", "pocket"), models.map { it["id"]!!.jsonPrimitive.content })
    assertEquals(listOf("tts", "tts"), models.map { it["type"]!!.jsonPrimitive.content })
    assertEquals("true", models[0]["default"]!!.jsonPrimitive.content)
    assertNull(models[1]["default"])
  }

  private fun frequencyOf(pcm: ByteArray): Double {
    val samples = pcm.size / 2
    var crossings = 0
    var previous = 0
    for (i in 0 until samples) {
      val sample = (pcm[2 * i + 1].toInt() shl 8) or (pcm[2 * i].toInt() and 0xFF)
      if (abs(sample) < 100) continue
      if (previous < 0 && sample > 0) crossings++
      previous = sample
    }
    return crossings * SPEECH_SAMPLE_RATE_HZ / samples.toDouble()
  }

  private companion object {
    const val TONE_HZ = 200.0

    /** Two seconds of a tone. */
    val PCM =
      ByteArray(2 * 2 * SPEECH_SAMPLE_RATE_HZ).also {
        for (i in 0 until it.size / 2) {
          val sample = (10_000 * sin(2 * PI * TONE_HZ * i / SPEECH_SAMPLE_RATE_HZ)).toInt()
          it[2 * i] = sample.toByte()
          it[2 * i + 1] = (sample shr 8).toByte()
        }
      }
  }
}
