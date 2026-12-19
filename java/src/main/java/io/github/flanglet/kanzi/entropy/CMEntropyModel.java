/*
 * Kanzi is a modern, modular, portable, and efficient lossless data compressor.
 *
 * Copyright (C) 2026 Frederic Langlet
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 *
 * You may obtain a copy of the License at
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package io.github.flanglet.kanzi.entropy;

import java.util.Arrays;
import java.util.Map;

/**
 * Context mixing probability model shared by {@link CMEntropyEncoder} and {@link CMEntropyDecoder}.
 */
final class CMEntropyModel {
  static final int FAST_RATE = 2;
  static final int MEDIUM_RATE = 4;
  static final int SLOW_RATE = 6;
  static final int PSCALE = 65536;

  int c1;
  int c2;
  int runMask;
  final int bsVersion;
  final int[][] counter1;
  final int[][] counter2;

  CMEntropyModel(Map<String, Object> ctx, boolean forceV8) {
    final int ver =
        forceV8 ? 8 : ((ctx == null) ? 8 : (Integer) ctx.getOrDefault("bsVersion", 8));
    this.bsVersion = ver;
    final int offset = (ver >= 8) ? 2048 : 0;
    final int last = (ver >= 7) ? 65535 : 65536;
    final int sseCount = (ver >= 8) ? 1024 : 512;

    this.counter1 = new int[256][257];
    this.counter2 = new int[sseCount][17];

    for (int i = 0; i < 256; i++)
      Arrays.fill(this.counter1[i], PSCALE >> 1);

    for (int i = 0; i < sseCount; i++) {
      for (int j = 0; j < 16; j++)
        this.counter2[i][j] = (j << 12) + offset;

      this.counter2[i][16] = last;
    }
  }
}
