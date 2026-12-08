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

package io.github.flanglet.kanzi.transform;

import io.github.flanglet.kanzi.ByteTransform;
import io.github.flanglet.kanzi.Memory;
import io.github.flanglet.kanzi.SliceByteArray;
import java.util.Arrays;
import java.util.Map;

/** Fuses Move-Quarter rank promotion with base-2 zero-run encoding. */
public final class FRZRLT implements ByteTransform {
  public FRZRLT() {}
  public FRZRLT(Map<String, Object> ctx) {}

  @Override
  public int getMaxEncodedLength(int srcLength) {
    return srcLength;
  }

  private static boolean validSlices(SliceByteArray input, SliceByteArray output) {
    return input != null && output != null && input.array != null && output.array != null
        && input.length >= 0 && input.index >= 0 && output.index >= 0
        && (long) input.index + input.length <= input.array.length && output.length >= output.index
        && output.length <= output.array.length && input.array != output.array;
  }

  @Override
  public boolean forward(SliceByteArray input, SliceByteArray output) {
    if (input != null && input.length == 0)
      return true;
    if (!validSlices(input, output) || output.length - output.index < input.length)
      return false;
    final byte[] src = input.array;
    final byte[] dst = output.array;
    final int srcEnd = input.index + input.length;
    final int dstEnd = output.index + input.length;
    int srcIdx = input.index;
    int dstIdx = output.index;
    final int[] r2s = new int[256];
    final int[] s2r = new int[256];
    for (int i = 0; i < 256; i++) {
      r2s[i] = i;
      s2r[i] = i;
    }
    boolean success = true;
    while (srcIdx < srcEnd) {
      final int c0 = r2s[0];
      if ((src[srcIdx] & 255) == c0) {
        int runLength = 1;
        if (srcIdx + 1 < srcEnd && (src[srcIdx + 1] & 255) == c0) {
          runLength = 2;
          final long repeated = (long) c0 * 0x0101010101010101L;
          while (srcEnd - srcIdx - runLength >= 8) {
            final long word = Memory.LittleEndian.readLong64(src, srcIdx + runLength) ^ repeated;
            if (word != 0) {
              runLength += Long.numberOfTrailingZeros(word) >>> 3;
              break;
            }
            runLength += 8;
          }
          while (srcIdx + runLength < srcEnd && (src[srcIdx + runLength] & 255) == c0) runLength++;
        }
        srcIdx += runLength;
        if (runLength <= 2) {
          if (dstIdx >= dstEnd) {
            success = false;
            break;
          }
          dst[dstIdx++] = (byte) (runLength - 1);
          continue;
        }
        final long run = (long) runLength + 1;
        int log = 63 - Long.numberOfLeadingZeros(run);
        if (log > dstEnd - dstIdx) {
          success = false;
          break;
        }
        while (log >= 4) {
          final int word = ((int) ((run >>> (log - 1)) & 1) << 24)
              | ((int) ((run >>> (log - 2)) & 1) << 16) | ((int) ((run >>> (log - 3)) & 1) << 8)
              | (int) ((run >>> (log - 4)) & 1);
          Memory.BigEndian.writeInt32(dst, dstIdx, word);
          dstIdx += 4;
          log -= 4;
        }
        while (log > 0) {
          log--;
          dst[dstIdx++] = (byte) ((run >>> log) & 1);
        }
        continue;
      }
      final int c = src[srcIdx] & 255;
      final int rank = s2r[c];
      final int needed = rank >= 254 ? 2 : 1;
      if (needed > dstEnd - dstIdx) {
        success = false;
        break;
      }
      if (rank >= 254) {
        dst[dstIdx++] = (byte) 255;
        dst[dstIdx++] = (byte) (rank - 254);
      } else {
        dst[dstIdx++] = (byte) (rank + 1);
      }
      srcIdx++;
      final int pos = rank >>> 2;
      for (int k = rank; k > pos; k--) {
        final int previous = r2s[k - 1];
        r2s[k] = previous;
        s2r[previous] = k;
      }
      r2s[pos] = c;
      s2r[c] = pos;
    }
    input.index = srcIdx;
    output.index = dstIdx;
    return success && srcIdx == srcEnd;
  }

  private static final long[] KEEP_MASK = new long[] {
      0xFFFFFFFFFFFFFFFFL, 0xFFFFFFFFFFFF0000L,
      0xFFFFFFFFFF000000L, 0xFFFFFFFF00000000L,
      0xFFFFFF00000000FFL, 0xFFFF0000000000FFL,
      0xFF000000000000FFL, 0x00000000000000FFL
  };
  private static final long[] SHIFT_MASK = new long[] {
      0x0000000000000000L, 0x000000000000FF00L,
      0x0000000000FFFF00L, 0x00000000FFFFFF00L,
      0x000000FFFFFF0000L, 0x0000FFFFFFFF0000L,
      0x00FFFFFFFFFF0000L, 0xFFFFFFFFFFFF0000L
  };

  @Override
  public boolean inverse(SliceByteArray input, SliceByteArray output) {
    if (input != null && input.length == 0)
      return true;
    if (!validSlices(input, output))
      return false;
    final byte[] src = input.array;
    final byte[] dst = output.array;
    final int srcEnd = input.index + input.length;
    final int dstEnd = output.length;
    int srcIdx = input.index;
    int dstIdx = output.index;
    final byte[] r2s = new byte[256];
    for (int i = 0; i < 256; i++) r2s[i] = (byte) i;
    long r07 = 0x0706050403020100L;
    while (srcIdx < srcEnd) {
      int val = src[srcIdx] & 255;
      if (val <= 1) {
        final byte c0 = (byte) r07;
        if (srcIdx + 1 < srcEnd && (src[srcIdx + 1] & 255) > 1) {
          final int runLength = 1 + val;
          if (runLength > dstEnd - dstIdx)
            return false;
          dst[dstIdx++] = c0;
          if (val != 0)
            dst[dstIdx++] = c0;
          val = src[++srcIdx] & 255;
        } else {
          long run = 1;
          final long limit = (long) (dstEnd - dstIdx) + 1;
          do {
            if (run > (limit - val) / 2)
              return false;
            run = run * 2 + val;
            srcIdx++;
            if (srcIdx == srcEnd)
              break;
            val = src[srcIdx] & 255;
          } while (val <= 1);
          final int runLength = (int) (run - 1);
          if (runLength <= 16 && dstIdx + 16 <= dstEnd) {
            final long c8 = (c0 & 0xFFL) * 0x0101010101010101L;
            Memory.LittleEndian.writeLong64(dst, dstIdx, c8);
            if (runLength > 8)
              Memory.LittleEndian.writeLong64(dst, dstIdx + 8, c8);
          } else {
            Arrays.fill(dst, dstIdx, dstIdx + runLength, c0);
          }
          dstIdx += runLength;
          if (srcIdx == srcEnd)
            break;
        }
      }
      if (dstIdx >= dstEnd)
        return false;
      final int rank;
      if (val == 255) {
        srcIdx++;
        if (srcIdx == srcEnd || (src[srcIdx] & 255) > 1)
          return false;
        rank = 254 + (src[srcIdx++] & 255);
      } else {
        rank = val - 1;
        srcIdx++;
      }
      if (rank < 8) {
        final long c = (r07 >>> (rank << 3)) & 0xFFL;
        dst[dstIdx++] = (byte) c;
        r07 = (r07 & KEEP_MASK[rank]) | ((r07 << 8) & SHIFT_MASK[rank]) | (c << ((rank & 4) << 1));
      } else {
        final byte c = r2s[rank];
        dst[dstIdx++] = c;
        final int pos = rank >>> 2;
        if (pos < 8) {
          Memory.LittleEndian.writeLong64(r2s, 0, r07);
          System.arraycopy(r2s, pos, r2s, pos + 1, rank - pos);
          r2s[pos] = c;
          r07 = Memory.LittleEndian.readLong64(r2s, 0);
        } else {
          System.arraycopy(r2s, pos, r2s, pos + 1, rank - pos);
          r2s[pos] = c;
        }
      }
    }
    input.index = srcIdx;
    output.index = dstIdx;
    return srcIdx == srcEnd;
  }
}
