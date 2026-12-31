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

import java.util.Map;
import java.util.Locale;
import io.github.flanglet.kanzi.ByteTransform;
import io.github.flanglet.kanzi.Global;
import io.github.flanglet.kanzi.Memory;
import io.github.flanglet.kanzi.SliceByteArray;

/**
 * Implementation of an escaped RLE Run length encoding: RUN_LEN_ENCODE1 = 224 =&gt; RUN_LEN_ENCODE2
 * = 31*224 = 6944 4 &lt;= runLen &lt; 224+4 -&gt; 1 byte 228 &lt;= runLen &lt; 6944+228 -&gt; 2
 * bytes 7172 &lt;= runLen &lt; 65535+7172 -&gt; 3 bytes
 */
public class RLT implements ByteTransform {
  private static final int RUN_LEN_ENCODE1 = 224; // used to encode run length
  private static final int RUN_LEN_ENCODE2 = (255 - RUN_LEN_ENCODE1) << 8; // used to encode run
                                                                           // length
  private static final int RUN_THRESHOLD = 3;
  private static final int MAX_RUN = 0xFFFF + RUN_LEN_ENCODE2 + RUN_THRESHOLD - 1;
  private static final int MAX_RUN8 = MAX_RUN - 8;

  private final int[] freqs;
  private final Map<String, Object> ctx;

  /**
   * Default constructor.
   */
  public RLT() {
    this.freqs = new int[256];
    this.ctx = null;
  }

  /**
   * Constructor with a context map.
   *
   * @param ctx the context map
   */
  public RLT(Map<String, Object> ctx) {
    this.freqs = new int[256];
    this.ctx = ctx;
  }

  /**
   * Performs the forward transform, encoding the input data.
   *
   * @param input the input byte array
   * @param output the output byte array
   * @return true if the transform was successful, false otherwise
   */
  @Override
  public boolean forward(SliceByteArray input, SliceByteArray output) {
    if (input.length == 0)
      return true;

    if ((input.index < 0) || (output.index < 0) || (input.length < 0)
        || ((long) input.index + input.length > input.array.length)
        || (output.index > output.array.length))
      return false;

    if (input.length < 16)
      return false;

    if (input.array == output.array)
      return false;

    final int count = input.length;

    if (output.length - output.index < getMaxEncodedLength(count))
      return false;

    final byte[] src = input.array;
    final byte[] dst = output.array;
    Global.DataType dt = Global.DataType.UNDEFINED;
    boolean isTPAQ = false;

    if (this.ctx != null) {
      dt = (Global.DataType) this.ctx.getOrDefault("dataType", Global.DataType.UNDEFINED);

      if ((dt == Global.DataType.DNA) || (dt == Global.DataType.BASE64)
          || (dt == Global.DataType.UTF8))
        return false;

      final String entropyType = ((String) this.ctx.getOrDefault("entropy", ""));
      isTPAQ = entropyType.equalsIgnoreCase("TPAQ") || entropyType.equalsIgnoreCase("TPAQX");
    }

    int srcIdx = input.index;
    int dstIdx = output.index;
    final int srcEnd = srcIdx + count;
    final int srcEnd8 = srcEnd - 8;
    final int dstEnd = output.length;

    for (int i = 0; i < 256; i++)
      this.freqs[i] = 0;

    Global.computeHistogramOrder0(src, srcIdx, srcEnd, this.freqs, false);

    if (dt == Global.DataType.UNDEFINED) {
      dt = Global.detectSimpleType(count, this.freqs);

      if ((this.ctx != null) && (dt != Global.DataType.UNDEFINED))
        this.ctx.put("dataType", dt);

      if ((dt == Global.DataType.DNA) || (dt == Global.DataType.BASE64)
          || (dt == Global.DataType.UTF8))
        return false;
    }

    int minRun = 4;

    if (isTPAQ == true) {
      int binBytes = 0;
      int maxFreq = 0;

      for (int i = 0; i < 256; i++) {
        if (this.freqs[i] > maxFreq)
          maxFreq = this.freqs[i];

        if (i >= 128)
          binBytes += this.freqs[i];
      }

      // Keep 4-byte runs as literals for TPAQ on text/structured data (binBytes < 12.5%)
      // and on heavily skewed blocks (maxFreq >= 50%); encode them on binaries.
      if ((binBytes < (count >>> 3)) || (maxFreq >= (count >>> 1)))
        minRun = 5;
    }

    int minIdx = 0;

    if (this.freqs[minIdx] > 0) {
      for (int i = 1; i < 256; i++) {
        if (this.freqs[i] < this.freqs[minIdx]) {
          minIdx = i;

          if (this.freqs[i] == 0)
            break;
        }
      }
    }

    final byte escape = (byte) minIdx;
    final boolean hasEscape = this.freqs[minIdx] > 0;
    boolean res = true;
    dst[dstIdx++] = escape;
    dst[dstIdx++] = (byte) minRun;

    final long MASK_01_6 = (0x00000101L << 32) | 0x01010101L;
    final long MASK_80_6 = (0x00008080L << 32) | 0x80808080L;
    final long MASK_01_8 = (0x01010101L << 32) | 0x01010101L;
    final long escMask = MASK_01_6 * (escape & 0xFFL);
    final long runMask = (minRun == 5) ? 0xFFFFFFFFL : 0x00FFFFFFL;

    // Main loop: load 8 bytes at a time and test whether the leading minRun bytes
    // are identical ((d1 & runMask) == 0). If not, copy 6 literal bytes at once
    // whenever the 6 leading positions contain no 3-byte repeat and no escape byte.
    if (hasEscape == false) {
      while (srcIdx < srcEnd8) {
        final long x = Memory.LittleEndian.readLong64(src, srcIdx);
        final long d1 = x ^ (x >>> 8);

        if ((d1 & runMask) != 0) {
          final long d2 = d1 | (d1 >>> 8);
          final long z = ((d2 - MASK_01_6) & ~d2) & MASK_80_6;

          if ((z == 0) && (dstIdx + 8 <= dstEnd)) {
            Memory.LittleEndian.writeLong64(dst, dstIdx, x);
            srcIdx += 6;
            dstIdx += 6;
            continue;
          }

          if (dstIdx >= dstEnd) {
            res = false;
            break;
          }

          dst[dstIdx++] = (byte) (x & 0xFF);
          srcIdx++;
          continue;
        }

        final byte cur = (byte) (x & 0xFF);
        final long v64 = MASK_01_8 * (cur & 0xFFL);
        final long diff0 = x ^ v64;
        int run;

        if (diff0 != 0) {
          run = Long.numberOfTrailingZeros(diff0) >>> 3;
          srcIdx += run;
        } else {
          run = 8;
          srcIdx += 8;

          while ((run < MAX_RUN8) && (srcIdx <= srcEnd8)) {
            final long diff = Memory.LittleEndian.readLong64(src, srcIdx) ^ v64;

            if (diff == 0) {
              srcIdx += 8;
              run += 8;
            } else {
              final int n = Long.numberOfTrailingZeros(diff) >>> 3;
              srcIdx += n;
              run += n;
              break;
            }
          }

          while ((run < MAX_RUN) && (srcIdx < srcEnd) && (src[srcIdx] == cur)) {
            srcIdx++;
            run++;
          }
        }

        if (dstIdx + 6 >= dstEnd) {
          res = false;
          break;
        }

        dstIdx = emitRunLength(dst, dstIdx, run, escape, cur);
      }
    } else {
      while (srcIdx < srcEnd8) {
        final long x = Memory.LittleEndian.readLong64(src, srcIdx);
        final long d1 = x ^ (x >>> 8);

        if ((d1 & runMask) != 0) {
          final long d2 = d1 | (d1 >>> 8);
          final long e = x ^ escMask;
          final long z = (((d2 - MASK_01_6) & ~d2) | ((e - MASK_01_6) & ~e)) & MASK_80_6;

          if ((z == 0) && (dstIdx + 8 <= dstEnd)) {
            Memory.LittleEndian.writeLong64(dst, dstIdx, x);
            srcIdx += 6;
            dstIdx += 6;
            continue;
          }

          final byte cur = (byte) (x & 0xFF);

          if (cur != escape) {
            if (dstIdx >= dstEnd) {
              res = false;
              break;
            }

            dst[dstIdx++] = cur;
            srcIdx++;
          } else {
            if (dstIdx + 2 >= dstEnd) {
              res = false;
              break;
            }

            dst[dstIdx++] = escape;
            dst[dstIdx++] = (byte) 0;
            srcIdx++;
          }

          continue;
        }

        final byte cur = (byte) (x & 0xFF);
        final long v64 = MASK_01_8 * (cur & 0xFFL);
        final long diff0 = x ^ v64;
        int run;

        if (diff0 != 0) {
          run = Long.numberOfTrailingZeros(diff0) >>> 3;
          srcIdx += run;
        } else {
          run = 8;
          srcIdx += 8;

          while ((run < MAX_RUN8) && (srcIdx <= srcEnd8)) {
            final long diff = Memory.LittleEndian.readLong64(src, srcIdx) ^ v64;

            if (diff == 0) {
              srcIdx += 8;
              run += 8;
            } else {
              final int n = Long.numberOfTrailingZeros(diff) >>> 3;
              srcIdx += n;
              run += n;
              break;
            }
          }

          while ((run < MAX_RUN) && (srcIdx < srcEnd) && (src[srcIdx] == cur)) {
            srcIdx++;
            run++;
          }
        }

        if (dstIdx + 6 >= dstEnd) {
          res = false;
          break;
        }

        dstIdx = emitRunLength(dst, dstIdx, run, escape, cur);
      }
    }

    if (res == true) {
      // Emit the last few bytes
      while (srcIdx < srcEnd) {
        final byte cur = src[srcIdx++];
        int run = 1;

        while ((srcIdx < srcEnd) && (src[srcIdx] == cur)) {
          srcIdx++;
          run++;
        }

        if (run >= minRun) {
          if (dstIdx + 6 >= dstEnd) {
            res = false;
            break;
          }

          dstIdx = emitRunLength(dst, dstIdx, run, escape, cur);
        } else if (cur != escape) {
          if (dstIdx + run >= dstEnd) {
            res = false;
            break;
          }

          while (run-- > 0)
            dst[dstIdx++] = cur;
        } else {
          if (dstIdx + (2 * run) >= dstEnd) {
            res = false;
            break;
          }

          while (run-- > 0) {
            dst[dstIdx++] = escape;
            dst[dstIdx++] = (byte) 0;
          }
        }
      }

      res &= (srcIdx == srcEnd);
    }


    final int consumed = srcIdx - input.index;
    // Require a stronger reduction (>= 3.1%) when every byte value is present so
    // literal escape pairs do not hurt downstream compression on binary/multimedia blocks.
    final int shift = hasEscape ? 5 : 10;
    final int maxDst = (consumed >= 1024) ? consumed - (consumed >> shift) : consumed;
    res &= (dstIdx - output.index < maxDst);
    input.index = srcIdx;
    output.index = dstIdx;
    return res;
  }

  /**
   * Emits the run length.
   *
   * @param dst the destination byte array
   * @param dstIdx the current index in the destination array
   * @param run the run length to emit
   * @param escape the escape symbol
   * @param val the repeated byte
   * @return the updated index in the destination array
   */
  private static int emitRunLength(byte[] dst, int dstIdx, int run, byte escape, byte val) {
    dst[dstIdx++] = val;

    if (val == escape)
      dst[dstIdx++] = 0;

    dst[dstIdx++] = escape;
    run -= RUN_THRESHOLD;

    if (run >= RUN_LEN_ENCODE1) {
      if (run < RUN_LEN_ENCODE2) {
        run -= RUN_LEN_ENCODE1;
        dst[dstIdx++] = (byte) (RUN_LEN_ENCODE1 + (run >> 8));
      } else {
        run -= RUN_LEN_ENCODE2;
        dst[dstIdx++] = (byte) 0xFF;
        dst[dstIdx++] = (byte) (run >> 8);
      }
    }

    dst[dstIdx] = (byte) run;
    return dstIdx + 1;
  }

  /**
   * Performs the inverse transform, decoding the input data.
   *
   * @param input the input byte array
   * @param output the output byte array
   * @return true if the transform was successful, false otherwise
   */
  @Override
  public boolean inverse(SliceByteArray input, SliceByteArray output) {
    if (input.length == 0)
      return true;

    if ((input.index < 0) || (output.index < 0) || (input.length < 0)
        || ((long) input.index + input.length > input.array.length)
        || (output.index > output.array.length))
      return false;

    if (input.array == output.array)
      return false;

    final int count = input.length;
    int srcIdx = input.index;
    int dstIdx = output.index;
    final byte[] src = input.array;
    final byte[] dst = output.array;
    final int srcEnd = srcIdx + count;
    final int dstEnd = output.length;
    boolean res = true;
    byte escape = src[srcIdx++];

    // Older streams have no minimum field and allow runs of four.
    final int bsVersion = (this.ctx == null) ? 8 : (Integer) this.ctx.getOrDefault("bsVersion", 8);
    int minRun = 4;

    if (bsVersion >= 8) {
      if (srcIdx >= srcEnd)
        return false;

      minRun = src[srcIdx++] & 0xFF;

      if ((minRun != 4) && (minRun != 5))
        return false;
    }

    if (srcIdx >= srcEnd)
      return false;

    if (src[srcIdx] == escape) {
      srcIdx++;

      if (srcIdx >= srcEnd)
        return false;

      // The data cannot start with a run but may start with an escape literal
      if (src[srcIdx] != 0)
        return false;

      if (dstIdx >= dstEnd)
        return false;

      dst[dstIdx++] = escape;
      srcIdx++;
    }

    // Main loop
    while (srcIdx < srcEnd) {
      if (src[srcIdx] != escape) {
        // Literal
        if (dstIdx >= dstEnd) {
          res = false;
          break;
        }

        dst[dstIdx++] = src[srcIdx++];
        continue;
      }

      srcIdx++;

      if (srcIdx >= srcEnd) {
        res = false;
        break;
      }

      int run = src[srcIdx++] & 0xFF;

      if (run == 0) {
        // Just an escape literal, not a run
        if (dstIdx >= dstEnd) {
          res = false;
          break;
        }

        dst[dstIdx++] = escape;
        continue;
      }

      // Decode run length
      if (run == 0xFF) {
        if (srcIdx >= srcEnd - 1) {
          res = false;
          break;
        }

        run = ((src[srcIdx] & 0xFF) << 8) | (src[srcIdx + 1] & 0xFF);
        srcIdx += 2;
        run += RUN_LEN_ENCODE2;
      } else if (run >= RUN_LEN_ENCODE1) {
        if (srcIdx >= srcEnd) {
          res = false;
          break;
        }

        run = ((run - RUN_LEN_ENCODE1) << 8) | (src[srcIdx++] & 0xFF);
        run += RUN_LEN_ENCODE1;
      }

      run += (RUN_THRESHOLD - 1);

      if ((run < minRun - 1) || (run > dstEnd - dstIdx) || (run > MAX_RUN)) {
        res = false;
        break;
      }

      if (dstIdx == output.index) {
        res = false;
        break;
      }

      final byte val = dst[dstIdx - 1];

      // Emit 'run' times the previous byte
      while (run >= 4) {
        dst[dstIdx] = val;
        dst[dstIdx + 1] = val;
        dst[dstIdx + 2] = val;
        dst[dstIdx + 3] = val;
        dstIdx += 4;
        run -= 4;
      }

      while (run-- > 0)
        dst[dstIdx++] = val;
    }

    res &= (srcIdx == srcEnd);
    input.index = srcIdx;
    output.index = dstIdx;
    return res;
  }

  /**
   * Returns the maximum encoded length, which includes some extra buffer for incompressible data.
   *
   * @param srcLen the source length
   * @return the maximum encoded length
   */
  @Override
  public int getMaxEncodedLength(int srcLen) {
    return (srcLen <= 512) ? srcLen + 32 : srcLen;
  }
}
