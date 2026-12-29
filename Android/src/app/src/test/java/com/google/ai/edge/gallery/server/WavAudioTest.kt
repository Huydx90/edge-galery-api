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

import com.google.ai.edge.gallery.server.TestWav.withBytes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class WavAudioTest {
  @get:Rule val folder = TemporaryFolder()

  private val samples = ByteArray(3200) { it.toByte() }

  private fun parse(bytes: ByteArray): WavPcmInfo =
    WavAudio.parse(folder.newFile().withBytes(bytes))

  private fun assertRejected(bytes: ByteArray, messagePart: String) {
    val e = assertThrows(InvalidWavException::class.java) { parse(bytes) }
    assertTrue("${e.message}", e.message!!.contains(messagePart))
  }

  @Test
  fun canonicalHeader() {
    val info = parse(TestWav.riff(TestWav.fmt(), TestWav.chunk("data", samples)))
    assertEquals(WavPcmInfo(dataOffset = 44, dataSize = 3200), info)
    assertEquals(0.1, info.durationSeconds, 1e-9)
  }

  @Test
  fun skipsOtherChunksIncludingOddSizedOnes() {
    val wav =
      TestWav.riff(
        TestWav.chunk("JUNK", ByteArray(5)),
        TestWav.fmt(),
        TestWav.chunk("LIST", ByteArray(7)),
        TestWav.chunk("data", samples),
        TestWav.chunk("LIST", ByteArray(20)),
      )
    val info = parse(wav)
    assertEquals(3200L, info.dataSize)
    assertEquals(0.toByte(), wav[info.dataOffset.toInt()])
    assertEquals(1.toByte(), wav[info.dataOffset.toInt() + 1])
  }

  @Test
  fun acceptsExtensiblePcmOnly() {
    val pcmGuid = byteArrayOf(1, 0, 0, 0, 0, 0, 16, 0, -128, 0, 0, -86, 0, 56, -101, 113)
    val floatGuid = pcmGuid.copyOf().also { it[0] = 3 }
    fun wav(guid: ByteArray) =
      TestWav.riff(
        TestWav.fmt(formatTag = 0xFFFE, extension = byteArrayOf(22, 0, 16, 0, 4, 0, 0, 0) + guid),
        TestWav.chunk("data", samples),
      )
    assertEquals(3200L, parse(wav(pcmGuid)).dataSize)
    assertRejected(wav(floatGuid), "PCM is required")
  }

  @Test
  fun acceptsStreamedSizePlaceholder() {
    val wav = TestWav.riff(TestWav.fmt(), TestWav.chunk("data", samples, declaredSize = -1))
    assertEquals(3200L, parse(wav).dataSize)
  }

  @Test
  fun rejectsUnsupportedFormats() {
    fun wav(fmt: ByteArray) = TestWav.riff(fmt, TestWav.chunk("data", samples))
    assertRejected(wav(TestWav.fmt(sampleRate = 44_100)), "sample rate 44100")
    assertRejected(wav(TestWav.fmt(channels = 2)), "channel count 2")
    assertRejected(wav(TestWav.fmt(bits = 24)), "bit depth 24")
    assertRejected(wav(TestWav.fmt(formatTag = 3, bits = 32)), "PCM is required")
  }

  @Test
  fun rejectsBrokenFiles() {
    assertRejected(ByteArray(0), "not a RIFF/WAVE")
    assertRejected("ID3 this is an mp3 file".toByteArray(), "not a RIFF/WAVE")
    assertRejected(samples, "not a RIFF/WAVE")
    assertRejected(TestWav.riff(TestWav.fmt()), "no audio data")
    assertRejected(TestWav.riff(TestWav.chunk("data", samples)), "no format header")
    assertRejected(TestWav.riff(TestWav.fmt(), TestWav.chunk("data", ByteArray(0))), "no audio data")
    assertRejected(
      TestWav.riff(TestWav.fmt(), TestWav.chunk("data", samples)).copyOf(2000),
      "truncated",
    )
    assertRejected(TestWav.riff(TestWav.fmt()).copyOf(30), "truncated")
  }
}
