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

import java.util.Arrays;
import java.util.Map;
import io.github.flanglet.kanzi.ByteTransform;
import io.github.flanglet.kanzi.Global;
import io.github.flanglet.kanzi.Memory;
import io.github.flanglet.kanzi.SliceByteArray;

/**
 * Sorted Rank Transform is typically used after a BWT to reduce the variance of the data prior to
 * entropy coding.
 */
public class SRT implements ByteTransform {
  private static final int MAX_HEADER_SIZE = 5 * 256;
  private static final long[] FWD_KEEP_MASK = {
      0xFFFFFFFFFFFFFFFFL, 0xFFFFFFFFFFFF0000L, 0xFFFFFFFFFF000000L, 0xFFFFFFFF00000000L,
      0xFFFFFF0000000000L, 0xFFFF000000000000L, 0xFF00000000000000L, 0x0000000000000000L
  };
  private static final long[] FWD_SHIFT_MASK = {
      0x0000000000000000L, 0x000000000000FF00L, 0x0000000000FFFF00L, 0x00000000FFFFFF00L,
      0x000000FFFFFFFF00L, 0x0000FFFFFFFFFF00L, 0x00FFFFFFFFFFFF00L, 0xFFFFFFFFFFFFFF00L
  };
  private static final long[] KEEP_MASK = {
      0xFFFFFFFFFFFFFF00L, 0xFFFFFFFFFFFF0000L, 0xFFFFFFFFFF000000L, 0xFFFFFFFF00000000L,
      0xFFFFFF0000000000L, 0xFFFF000000000000L, 0xFF00000000000000L, 0x0000000000000000L
  };
  private static final long[] SHIFT_MASK = {
      0x0000000000000000L, 0x00000000000000FFL, 0x000000000000FFFFL, 0x0000000000FFFFFFL,
      0x00000000FFFFFFFFL, 0x000000FFFFFFFFFFL, 0x0000FFFFFFFFFFFFL, 0x00FFFFFFFFFFFFFFL
  };

  private final int[] freqs;
  private final byte[] symbols;
  private final int[] r2s;
  private final int[] s2r;
  private final int[] buckets;
  private final int[] bucketEnds;

  /**
   * Default constructor.
   */
  public SRT() {
    this.freqs = new int[256];
    this.symbols = new byte[256];
    this.r2s = new int[256];
    this.s2r = new int[256];
    this.buckets = new int[256];
    this.bucketEnds = new int[256];
  }

  /**
   * Constructor with a context map.
   *
   * @param ctx the context map
   */
  public SRT(Map<String, Object> ctx) {
    this.freqs = new int[256];
    this.symbols = new byte[256];
    this.r2s = new int[256];
    this.s2r = new int[256];
    this.buckets = new int[256];
    this.bucketEnds = new int[256];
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

    if (input.array == output.array)
      return false;

    final int count = input.length;

    final int available = Math.min(output.length, output.array.length) - output.index;

    if (available < (long) count + MAX_HEADER_SIZE)
      return false;

    final byte[] src = input.array;
    final int srcEnd = input.index + count;
    final int[] _freqs = this.freqs;
    final int[] _r2s = this.r2s;
    final int[] _s2r = this.s2r;

    Arrays.fill(_freqs, 0);
    Global.computeHistogramOrder0(src, input.index, srcEnd, _freqs, false);

    // Recover the initial move-to-front order with a bounded scan.
    int distinct = 0;
    for (int freq : _freqs) {
      if (freq != 0)
        distinct++;
    }
    Arrays.fill(_s2r, -1);
    for (int i = input.index, rank = 0; rank < distinct; i++) {
      final int c = src[i] & 0xFF;
      if (_s2r[c] < 0) {
        _r2s[rank] = c;
        _s2r[c] = rank++;
      }
    }

    // init arrays
    final byte[] _symbols = this.symbols;
    final int[] _buckets = this.buckets;
    int nbSymbols = preprocess(_freqs, _symbols);

    for (int i = 0, bucketPos = 0; i < nbSymbols; i++) {
      final int c = _symbols[i] & 0xFF;
      _buckets[c] = bucketPos;
      bucketPos += _freqs[c];
    }

    final int headerSize = encodeHeader(_freqs, output.array, output.index);
    output.index = headerSize;
    final int dstIdx = output.index;
    final byte[] dst = output.array;

    // Keep r2s[0..7] in a register; s2r is only maintained for ranks >= 8.
    long r07 = (_r2s[0] & 0xFFL) | ((_r2s[1] & 0xFFL) << 8) | ((_r2s[2] & 0xFFL) << 16)
        | ((_r2s[3] & 0xFFL) << 24) | ((_r2s[4] & 0xFFL) << 32) | ((_r2s[5] & 0xFFL) << 40)
        | ((_r2s[6] & 0xFFL) << 48) | ((_r2s[7] & 0xFFL) << 56);

    // encoding
    for (int i = input.index; i < srcEnd;) {
      final int c = src[i] & 0xFF;
      int p = _buckets[c];

      if (c == (int) (r07 & 0xFFL)) {
        dst[dstIdx + p] = 0;
        p++;
      } else {
        final long x = r07 ^ ((long) c * 0x0101010101010101L);
        final long m = (x - 0x0101010101010101L) & ~x & 0x8080808080808080L;

        if (m != 0) {
          final int r = Long.numberOfTrailingZeros(m) >>> 3;
          dst[dstIdx + p] = (byte) r;
          p++;
          r07 = (r07 & FWD_KEEP_MASK[r]) | ((r07 << 8) & FWD_SHIFT_MASK[r]) | (long) c;
        } else {
          final int r = _s2r[c] & 0xFF;
          dst[dstIdx + p] = (byte) r;
          p++;
          final int evicted = (int) (r07 >>> 56);
          r07 = (r07 << 8) | (long) c;

          for (int k = r; k > 8; k--) {
            final int t = _r2s[k - 1];
            _r2s[k] = t;
            _s2r[t] = k;
          }

          _r2s[8] = evicted;
          _s2r[evicted] = 8;
        }
      }

      i++;

      if (i < srcEnd && src[i] == (byte) c) {
        final int end = runEnd(src, i + 1, srcEnd, (byte) c);
        final int run = end - i;
        Arrays.fill(dst, dstIdx + p, dstIdx + p + run, (byte) 0);
        p += run;
        i = end;
      }

      _buckets[c] = p;
    }

    input.index += count;
    output.index += count;
    return true;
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

    final int[] _freqs = this.freqs;
    final int headerSize = decodeHeader(input.array, input.index, input.index + input.length, _freqs);
    final int count = input.length - (headerSize - input.index);

    if (headerSize < 0 || count < 0)
      return false;

    // Empty input is represented by a zero-length transform block, not a header-only block.
    if (count == 0)
      return false;

    long totalFreq = 0;

    for (int i = 0; i < 256; i++) {
      if (_freqs[i] < 0)
        return false;

      totalFreq += _freqs[i];
    }

    if (totalFreq != count)
      return false;

    input.index = headerSize;

    if (count > output.length - output.index)
      return false;

    final byte[] src = input.array;
    final int srcIdx = input.index;
    final byte[] _symbols = this.symbols;

    // init arrays
    int nbSymbols = preprocess(_freqs, _symbols);

    final int[] _buckets = this.buckets;
    final int[] _bucketEnds = this.bucketEnds;
    final int[] _r2s = this.r2s;
    final boolean[] seen = new boolean[nbSymbols];

    for (int i = 0, bucketPos = 0; i < nbSymbols; i++) {
      final int c = _symbols[i] & 0xFF;

      if (bucketPos >= count)
        return false;

      final int rank = src[srcIdx + bucketPos] & 0xFF;

      if ((rank >= nbSymbols) || (seen[rank] == true))
        return false;

      seen[rank] = true;
      _r2s[rank] = c;
      _buckets[c] = bucketPos + 1;
      bucketPos += _freqs[c];
      _bucketEnds[c] = bucketPos;
    }

    long r07 = (_r2s[0] & 0xFFL) | ((_r2s[1] & 0xFFL) << 8) | ((_r2s[2] & 0xFFL) << 16)
        | ((_r2s[3] & 0xFFL) << 24) | ((_r2s[4] & 0xFFL) << 32) | ((_r2s[5] & 0xFFL) << 40)
        | ((_r2s[6] & 0xFFL) << 48) | ((_r2s[7] & 0xFFL) << 56);
    int c = (int) (r07 & 0xFFL);
    final byte[] dst = output.array;
    final int dstIdx = output.index;

    // Decode consecutive zero ranks as a run of the current symbol.
    for (int i = 0; i < count;) {
      int pos = _buckets[c];
      final int end = _bucketEnds[c];

      if (pos < end && src[srcIdx + pos] == 0) {
        final int next = runEnd(src, srcIdx + pos + 1, srcIdx + end, (byte) 0) - srcIdx;
        final int run = next - pos;
        if (run >= count - i)
          return false;

        Arrays.fill(dst, dstIdx + i, dstIdx + i + run, (byte) c);
        i += run;
        _buckets[c] = next;
        pos = next;
      }

      dst[dstIdx + i++] = (byte) c;
      if (pos < end) {
        final int r = src[srcIdx + pos] & 0xFF;

        if (r >= nbSymbols)
          return false;

        _buckets[c]++;
        if (r < 8) {
          r07 = (r07 & KEEP_MASK[r]) | ((r07 >>> 8) & SHIFT_MASK[r]) | (((long) c) << (r << 3));
        } else {
          r07 = (r07 >>> 8) | ((_r2s[8] & 0xFFL) << 56);
          if (r > 8)
            System.arraycopy(_r2s, 9, _r2s, 8, r - 8);
          _r2s[r] = c;
        }
        c = (int) (r07 & 0xFFL);
      } else if (nbSymbols > 1) {
        nbSymbols--;
        r07 = (r07 >>> 8) | ((_r2s[8] & 0xFFL) << 56);
        if (nbSymbols > 8)
          System.arraycopy(_r2s, 9, _r2s, 8, nbSymbols - 8);
        c = (int) (r07 & 0xFFL);
      }
    }

    input.index += count;
    output.index += count;
    return true;
  }

  private static int runEnd(byte[] src, int pos, int end, byte value) {
    final long word = (value & 0xFFL) * 0x0101010101010101L;
    while (end - pos >= 8) {
      final long diff = Memory.LittleEndian.readLong64(src, pos) ^ word;
      if (diff != 0)
        return pos + (Long.numberOfTrailingZeros(diff) >>> 3);

      pos += 8;
    }

    while (pos < end && src[pos] == value)
      pos++;

    return pos;
  }

  /**
   * Preprocesses the input frequencies and symbols.
   *
   * @param freqs the frequencies array
   * @param symbols the symbols array
   * @return the number of symbols
   */
  private static int preprocess(int[] freqs, byte[] symbols) {
    int nbSymbols = 0;

    for (int i = 0; i < 256; i++) {
      if (freqs[i] > 0) {
        symbols[nbSymbols] = (byte) i;
        nbSymbols++;
      }
    }

    int h = 4;

    while (h < nbSymbols)
      h = h * 3 + 1;

    while (true) {
      h /= 3;

      for (int i = h; i < nbSymbols; i++) {
        final int t = symbols[i] & 0xFF;
        int b = i - h;

        while ((b >= 0) && ((freqs[symbols[b] & 0xFF] < freqs[t])
            || ((freqs[t] == freqs[symbols[b] & 0xFF]) && (t < (symbols[b] & 0xFF))))) {
          symbols[b + h] = symbols[b];
          b -= h;
        }

        symbols[b + h] = (byte) t;
      }

      if (h == 1)
        break;
    }

    return nbSymbols;
  }

  /**
   * Encodes the header.
   *
   * @param freqs the frequencies array
   * @param dst the destination byte array
   * @param dstIdx the current index in the destination array
   * @return the updated index in the destination array
   */
  private static int encodeHeader(int[] freqs, byte[] dst, int dstIdx) {
    for (int i = 0; i < 256; i++) {
      int f = freqs[i];

      while (f >= 128) {
        dst[dstIdx++] = (byte) (0x80 | f);
        f >>>= 7;
      }

      dst[dstIdx++] = (byte) f;
    }

    return dstIdx;
  }

  /**
   * Decodes the header.
   *
   * @param src the source byte array
   * @param srcIdx the current index in the source array
   * @param end the exclusive end of the input slice
   * @param freqs the frequencies array
   * @return the updated index in the source array
   */
  private static int decodeHeader(byte[] src, int srcIdx, int end, int[] freqs) {
    for (int i = 0; i < 256; i++) {
      int res = 0;

      for (int shift = 0; ; shift += 7) {
        if (srcIdx >= end || shift > 28)
          return -1;

        final int val = src[srcIdx++] & 0xFF;
        if (shift == 28 && val > (Integer.MAX_VALUE >>> 28))
          return -1;

        res |= (val & 0x7F) << shift;
        if (val < 128)
          break;
      }

      freqs[i] = res;
    }

    return srcIdx;
  }

  /**
   * Returns the maximum encoded length, which includes some extra buffer for incompressible data.
   *
   * @param srcLen the source length
   * @return the maximum encoded length
   */
  @Override
  public int getMaxEncodedLength(int srcLen) {
    return (int) Math.min(Integer.MAX_VALUE, (long) srcLen + MAX_HEADER_SIZE);
  }
}
