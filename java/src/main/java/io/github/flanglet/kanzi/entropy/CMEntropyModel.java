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
  final char[][] counter1;
  final char[][] counter2;
  final int[][] legacyCounter2;

  CMEntropyModel(Map<String, Object> ctx, boolean forceV8) {
    final int ver =
        forceV8 ? 8 : ((ctx == null) ? 8 : (Integer) ctx.getOrDefault("bsVersion", 8));
    this.bsVersion = ver;
    this.counter1 = new char[256][257];

    for (int i = 0; i < 256; i++)
      Arrays.fill(this.counter1[i], (char) (PSCALE >> 1));

    if (ver >= 8) {
      this.counter2 = new char[1536][17];
      this.legacyCounter2 = null;

      for (int i = 0; i < 1536; i++) {
        for (int j = 0; j < 16; j++)
          this.counter2[i][j] = (char) ((j << 12) + 2048);

        this.counter2[i][16] = (char) 65535;
      }
    } else {
      final int last = (ver >= 7) ? 65535 : 65536;
      this.counter2 = null;
      this.legacyCounter2 = new int[512][17];

      for (int i = 0; i < 512; i++) {
        for (int j = 0; j < 16; j++)
          this.legacyCounter2[i][j] = j << 12;

        this.legacyCounter2[i][16] = last;
      }
    }
  }
}
