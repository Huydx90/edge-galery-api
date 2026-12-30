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

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SpeechWindowSplitterTest {
  private fun split(recording: FloatArray, chunk: Int = 1600): List<SpeechWindow> {
    val splitter = SpeechWindowSplitter()
    val windows =
      recording.indices.step(chunk).flatMap {
        splitter.add(recording.copyOfRange(it, minOf(it + chunk, recording.size)))
      }
    return windows + listOfNotNull(splitter.finish())
  }

  @Test
  fun keepsAShortRecordingWhole() {
    val recording = FloatArray(SpeechWindowSplitter.MAX_WINDOW_SAMPLES) { 0.1f }
    assertArrayEquals(recording, split(recording).single().samples, 0f)
    assertNull(SpeechWindowSplitter().finish())
  }

  @Test
  fun cutsInThePause() {
    val pause = 40_000 until 44_800
    val recording = FloatArray(100_000) { if (it in pause) 0.001f else if (it % 2 == 0) 0.3f else -0.3f }
    val windows = split(recording)
    assertEquals(2, windows.size)
    assertTrue(windows[1].startSample in pause)
  }

  @Test
  fun losesNoSamples_whateverTheChunkSize() {
    val random = java.util.Random(1)
    val recording = FloatArray(500_123) { random.nextFloat() - 0.5f }
    for (chunk in listOf(1600, 777, 200_000)) {
      val windows = split(recording, chunk)
      assertArrayEquals(
        recording,
        windows.flatMap { it.samples.asList() }.toFloatArray(),
        0f,
      )
      var start = 0L
      for (window in windows) {
        assertEquals(start, window.startSample)
        start += window.samples.size
      }
      assertTrue(windows.dropLast(1).all { it.samples.size >= SpeechWindowSplitter.MIN_WINDOW_SAMPLES })
      assertTrue(windows.all { it.samples.size <= SpeechWindowSplitter.MAX_WINDOW_SAMPLES })
    }
  }

  @Test
  fun paddingAddsSilenceOnBothSides() {
    val padded = SpeechWindow(0, floatArrayOf(1f, 2f)).padded()
    assertEquals(2 * SpeechWindow.PADDING_SAMPLES + 2, padded.size)
    assertEquals(1f, padded[SpeechWindow.PADDING_SAMPLES], 0f)
    assertEquals(3f, padded.sum(), 0f)
  }
}
