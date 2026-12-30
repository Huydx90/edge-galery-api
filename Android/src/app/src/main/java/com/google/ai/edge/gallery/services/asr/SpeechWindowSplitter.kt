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

/** A stretch of a recording, starting [startSample] samples into it. */
internal class SpeechWindow(val startSample: Long, val samples: FloatArray) {
  /** [samples] with silence on both sides, so that no word touches the edge of the engine's window. */
  fun padded(): FloatArray =
    FloatArray(samples.size + 2 * PADDING_SAMPLES).also { samples.copyInto(it, PADDING_SAMPLES) }

  companion object {
    /** 0.3 s. */
    const val PADDING_SAMPLES = 4_800
  }
}

/**
 * Splits a 16 kHz recording into consecutive windows that each fit into one model window (5 s,
 * including padding), cutting where the recording is quietest.
 *
 * Given a longer stream, `AudioTranscriber` cuts it every 3 s wherever that falls, and can lose the
 * word at the cut. Transcribing each of these windows as a stream of its own avoids those cuts.
 */
internal class SpeechWindowSplitter {
  private var pending = FloatArray(0)
  private var pendingStart = 0L

  /** Adds [samples] and returns the windows that are complete. */
  fun add(samples: FloatArray): List<SpeechWindow> {
    pending += samples
    val windows = mutableListOf<SpeechWindow>()
    while (pending.size > MAX_WINDOW_SAMPLES) windows.add(take(quietestCut()))
    return windows
  }

  /** Returns the rest of the recording, or `null` if there is none. */
  fun finish(): SpeechWindow? = if (pending.isEmpty()) null else take(pending.size)

  private fun take(count: Int): SpeechWindow {
    val window = SpeechWindow(pendingStart, pending.copyOf(count))
    pending = pending.copyOfRange(count, pending.size)
    pendingStart += count
    return window
  }

  /** The center of the quietest 0.2 s; the last one if several are equally quiet. */
  private fun quietestCut(): Int {
    val energies =
      DoubleArray(MAX_WINDOW_SAMPLES / FRAME_SAMPLES) { frame ->
        var sum = 0.0
        for (i in frame * FRAME_SAMPLES until (frame + 1) * FRAME_SAMPLES) {
          sum += pending[i].toDouble() * pending[i]
        }
        sum
      }
    val first = MIN_WINDOW_SAMPLES / FRAME_SAMPLES
    val last = energies.size - QUIET_FRAMES / 2
    var best = last
    var bestEnergy = Double.MAX_VALUE
    for (cut in last downTo first) {
      var energy = 0.0
      for (frame in cut - QUIET_FRAMES / 2 until cut + QUIET_FRAMES / 2) energy += energies[frame]
      if (energy < bestEnergy) {
        bestEnergy = energy
        best = cut
      }
    }
    return best * FRAME_SAMPLES
  }

  companion object {
    /** 4.4 s, which leaves room for the padding. */
    const val MAX_WINDOW_SAMPLES = 70_400

    /** 1.5 s. */
    const val MIN_WINDOW_SAMPLES = 24_000

    /** 10 ms. */
    private const val FRAME_SAMPLES = 160
    private const val QUIET_FRAMES = 20
  }
}
