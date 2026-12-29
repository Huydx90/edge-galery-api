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

import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Builds WAV files, valid by default, for transcription tests. */
internal object TestWav {
  fun chunk(id: String, body: ByteArray, declaredSize: Int = body.size): ByteArray =
    ByteBuffer.allocate(8 + body.size + body.size % 2)
      .order(ByteOrder.LITTLE_ENDIAN)
      .put(id.toByteArray(Charsets.ISO_8859_1))
      .putInt(declaredSize)
      .put(body)
      .array()

  fun fmt(
    formatTag: Int = 1,
    channels: Int = 1,
    sampleRate: Int = 16_000,
    bits: Int = 16,
    extension: ByteArray = ByteArray(0),
  ): ByteArray {
    val blockAlign = channels * bits / 8
    return chunk(
      "fmt ",
      ByteBuffer.allocate(16 + extension.size)
        .order(ByteOrder.LITTLE_ENDIAN)
        .putShort(formatTag.toShort())
        .putShort(channels.toShort())
        .putInt(sampleRate)
        .putInt(sampleRate * blockAlign)
        .putShort(blockAlign.toShort())
        .putShort(bits.toShort())
        .put(extension)
        .array(),
    )
  }

  fun riff(vararg chunks: ByteArray): ByteArray {
    val body = ByteArrayOutputStream()
    body.write("WAVE".toByteArray())
    chunks.forEach { body.write(it) }
    return chunk("RIFF", body.toByteArray())
  }

  fun ofSeconds(seconds: Int, fmt: ByteArray = fmt()): ByteArray =
    riff(fmt, chunk("data", ByteArray(seconds * WavAudio.BYTES_PER_SECOND)))

  fun File.withBytes(bytes: ByteArray): File = apply { writeBytes(bytes) }
}
