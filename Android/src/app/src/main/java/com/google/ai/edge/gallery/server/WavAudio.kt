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

import java.io.EOFException
import java.io.File
import java.io.RandomAccessFile

/** Location of the PCM samples inside a validated WAV file. */
internal data class WavPcmInfo(val dataOffset: Long, val dataSize: Long) {
  val durationSeconds: Double
    get() = dataSize.toDouble() / WavAudio.BYTES_PER_SECOND
}

/** Thrown when a file is not a WAV file in the one format the ASR engine accepts. */
internal class InvalidWavException(message: String) : Exception(message)

/** Reads the header of uploaded WAV files. */
internal object WavAudio {
  const val SAMPLE_RATE_HZ = 16_000
  const val CHANNELS = 1
  const val BITS_PER_SAMPLE = 16
  const val BYTES_PER_SECOND = SAMPLE_RATE_HZ * CHANNELS * BITS_PER_SAMPLE / 8

  private const val BYTES_PER_FRAME = CHANNELS * BITS_PER_SAMPLE / 8
  private const val FORMAT_PCM = 0x0001
  private const val FORMAT_EXTENSIBLE = 0xFFFE
  private const val MIN_FMT_SIZE = 16
  private const val EXTENSIBLE_FMT_SIZE = 40
  private const val SUBFORMAT_OFFSET = 24
  private const val CHUNK_HEADER_SIZE = 8L
  private const val UNKNOWN_SIZE = 0xFFFFFFFFL

  /** `KSDATAFORMAT_SUBTYPE_PCM` as stored in a `WAVE_FORMAT_EXTENSIBLE` header. */
  private val PCM_SUBFORMAT =
    byteArrayOf(1, 0, 0, 0, 0, 0, 0x10, 0, 0x80.toByte(), 0, 0, 0xAA.toByte(), 0, 0x38, 0x9B.toByte(), 0x71)

  /**
   * Locates the PCM samples of [file] by walking its RIFF chunks.
   *
   * @throws InvalidWavException if [file] is not a complete 16 kHz, mono, 16-bit PCM WAV file.
   */
  fun parse(file: File): WavPcmInfo =
    try {
      RandomAccessFile(file, "r").use { parse(it) }
    } catch (e: EOFException) {
      throw InvalidWavException("The WAV file is truncated.")
    }

  private fun parse(input: RandomAccessFile): WavPcmInfo {
    val length = input.length()
    if (length < 12 || input.readId() != "RIFF") {
      throw InvalidWavException("The file is not a RIFF/WAVE audio file.")
    }
    input.skipBytes(4) // RIFF size: unreliable for streamed files and not needed.
    if (input.readId() != "WAVE") {
      throw InvalidWavException("The file is not a RIFF/WAVE audio file.")
    }

    var hasFormat = false
    var position = input.filePointer
    while (position + CHUNK_HEADER_SIZE <= length) {
      input.seek(position)
      val id = input.readId()
      val size = input.readUInt32()
      val bodyOffset = position + CHUNK_HEADER_SIZE
      when (id) {
        "fmt " -> {
          checkFormat(input, size)
          hasFormat = true
        }
        "data" -> {
          if (!hasFormat) throw InvalidWavException("The WAV file has no format header.")
          return locateSamples(bodyOffset, size, available = length - bodyOffset)
        }
      }
      position = bodyOffset + size + (size and 1L) // Chunks are padded to an even size.
    }
    throw InvalidWavException(
      if (hasFormat) "The WAV file contains no audio data." else "The WAV file has no format header."
    )
  }

  private fun checkFormat(input: RandomAccessFile, size: Long) {
    if (size < MIN_FMT_SIZE) throw InvalidWavException("The WAV format header is malformed.")
    val fmt = ByteArray(minOf(size, EXTENSIBLE_FMT_SIZE.toLong()).toInt())
    input.readFully(fmt)
    val formatTag = fmt.uint16(0)
    val isPcm =
      when (formatTag) {
        FORMAT_PCM -> true
        FORMAT_EXTENSIBLE ->
          fmt.size == EXTENSIBLE_FMT_SIZE &&
            fmt.copyOfRange(SUBFORMAT_OFFSET, EXTENSIBLE_FMT_SIZE).contentEquals(PCM_SUBFORMAT)
        else -> false
      }
    if (!isPcm) {
      throw InvalidWavException("Unsupported WAV encoding (format tag $formatTag): PCM is required.")
    }
    val channels = fmt.uint16(2)
    val sampleRate = fmt.uint16(4).toLong() or (fmt.uint16(6).toLong() shl 16)
    val blockAlign = fmt.uint16(12)
    val bitsPerSample = fmt.uint16(14)
    if (sampleRate != SAMPLE_RATE_HZ.toLong()) {
      throw InvalidWavException("Unsupported sample rate $sampleRate Hz: $SAMPLE_RATE_HZ Hz is required.")
    }
    if (channels != CHANNELS) {
      throw InvalidWavException("Unsupported channel count $channels: mono audio is required.")
    }
    if (bitsPerSample != BITS_PER_SAMPLE) {
      throw InvalidWavException("Unsupported bit depth $bitsPerSample: 16-bit PCM is required.")
    }
    if (blockAlign != BYTES_PER_FRAME) throw InvalidWavException("The WAV format header is malformed.")
  }

  private fun locateSamples(offset: Long, declaredSize: Long, available: Long): WavPcmInfo {
    // Encoders that write to a pipe cannot go back to fill in the size, and leave a placeholder.
    val isStreamed = declaredSize == UNKNOWN_SIZE || (declaredSize == 0L && available > 0L)
    if (!isStreamed && declaredSize > available) {
      throw InvalidWavException("The WAV file is truncated.")
    }
    val size = (if (isStreamed) available else declaredSize).let { it - it % BYTES_PER_FRAME }
    if (size == 0L) throw InvalidWavException("The WAV file contains no audio data.")
    return WavPcmInfo(dataOffset = offset, dataSize = size)
  }

  private fun RandomAccessFile.readId(): String =
    ByteArray(4).also { readFully(it) }.toString(Charsets.ISO_8859_1)

  private fun RandomAccessFile.readUInt32(): Long =
    Integer.reverseBytes(readInt()).toLong() and 0xFFFFFFFFL

  private fun ByteArray.uint16(offset: Int): Int =
    (this[offset].toInt() and 0xFF) or ((this[offset + 1].toInt() and 0xFF) shl 8)
}
