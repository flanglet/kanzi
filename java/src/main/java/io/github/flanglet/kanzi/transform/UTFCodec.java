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
import io.github.flanglet.kanzi.ArrayComparator;
import io.github.flanglet.kanzi.ByteTransform;
import io.github.flanglet.kanzi.Global;
import io.github.flanglet.kanzi.SliceByteArray;
import io.github.flanglet.kanzi.Memory.LittleEndian;
import io.github.flanglet.kanzi.util.sort.QuickSort;


// A simple one-pass UTF8 codec that replaces code points with indexes
public class UTFCodec implements ByteTransform {
  private static final int[] SIZES = {1, 1, 1, 1, 1, 1, 1, 1, 0, 0, 0, 0, 2, 2, 3, 4};

  private static final int[] LEN_SEQ = {1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1,
      1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1,
      1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1,
      1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1,
      1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
      0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
      0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2,
      2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 3, 3, 3, 3, 3, 3, 3, 3, 3, 3, 3, 3, 3,
      3, 3, 3, 4, 4, 4, 4, 4, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,};

  private static final int MIN_BLOCK_SIZE = 1024;

  private static final byte[] UTF_MIN_B1 = { (byte) 0xA0, (byte) 0x80, (byte) 0x80,
      (byte) 0x80, (byte) 0x80, (byte) 0x80, (byte) 0x80, (byte) 0x80,
      (byte) 0x80, (byte) 0x80, (byte) 0x80, (byte) 0x80, (byte) 0x80,
      (byte) 0x80, (byte) 0x80, (byte) 0x80, (byte) 0x90, (byte) 0x80,
      (byte) 0x80, (byte) 0x80, (byte) 0x80, (byte) 0xFF, (byte) 0xFF,
      (byte) 0xFF, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF,
      (byte) 0xFF, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF };
  private static final byte[] UTF_SPAN_B1 = { 0x1F, 0x3F, 0x3F, 0x3F, 0x3F, 0x3F,
      0x3F, 0x3F, 0x3F, 0x3F, 0x3F, 0x3F, 0x3F, 0x1F, 0x3F, 0x3F, 0x2F,
      0x3F, 0x3F, 0x3F, 0x0F, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0 };
  private static final long HIGH_BIT_MASK = 0x8080808080808080L;

  private final Map<String, Object> ctx;
  private final boolean isBsVersion3;
  private int[] aliasMap;
  private int[] tokens;


  public UTFCodec() {
    this.ctx = null;
    this.isBsVersion3 = false;
  }


  public UTFCodec(Map<String, Object> ctx) {
    this.ctx = ctx;
    int bsVersion = 6;

    if (ctx != null)
      bsVersion = (Integer) ctx.getOrDefault("bsVersion", 6);

    this.isBsVersion3 = bsVersion < 4;
  }


  @Override
  public boolean forward(SliceByteArray input, SliceByteArray output) {
    if (input.length == 0)
      return true;

    if ((input.index < 0) || (output.index < 0) || (input.length < 0)
        || ((long) input.index + input.length > input.array.length)
        || (output.index > output.length) || (output.length > output.array.length))
      return false;

    final int count = input.length;
    if (count < MIN_BLOCK_SIZE)
      return false;

    if (input.array == output.array)
      return false;

    if (output.length - output.index < this.getMaxEncodedLength(count))
      return false;

    final byte[] src = input.array;
    final byte[] dst = output.array;
    final int srcBase = input.index;
    final int dstBase = output.index;
    final int srcLimit = srcBase + count;
    boolean mustValidate = true;

    if (this.ctx != null) {
      Global.DataType dt = (Global.DataType) this.ctx.getOrDefault("dataType", Global.DataType.UNDEFINED);
      if ((dt != Global.DataType.UNDEFINED) && (dt != Global.DataType.UTF8))
        return false;
      mustValidate = dt != Global.DataType.UTF8;
    }

    int start = 0;
    if (((src[srcBase] & 0xFF) == 0xEF) && ((src[srcBase + 1] & 0xFF) == 0xBB)
        && ((src[srcBase + 2] & 0xFF) == 0xBF)) {
      start = 3;
    } else {
      while ((start < 3) && ((src[srcBase + start] & 0xC0) == 0x80))
        start++;
    }

    final int srcEnd = srcLimit - 4;
    if (mustValidate && (countHighBitBytes(src, srcBase + start, srcEnd)
        < ((count - start - 4) / 8)))
      return false;

    if (this.aliasMap == null)
      this.aliasMap = new int[1 << 22];
    if ((this.tokens == null) || (this.tokens.length < count))
      this.tokens = new int[count];

    final int[] map = this.aliasMap;
    final int[] tokenBuffer = this.tokens;
    final int[] mbKeys = new int[32767];
    int keyCount = 0;
    final int[] asciiFreq = new int[128];

    try {
      int tokenCount = 0;
      int contBytes = 0;
      int i = srcBase + start;

      // Validate sequences, count frequencies, and record packed tokens.
      while (i < srcEnd) {
        int b0 = src[i] & 0xFF;
        if (b0 < 0x80) {
          if ((i + 8 <= srcEnd) && ((LittleEndian.readLong64(src, i) & HIGH_BIT_MASK) == 0)) {
            for (int k = 0; k < 8; k++) {
              int c = src[i + k] & 0xFF;
              asciiFreq[c]++;
              tokenBuffer[tokenCount++] = c;
            }
            i += 8;
            continue;
          }
          asciiFreq[b0]++;
          tokenBuffer[tokenCount++] = b0;
          i++;
          continue;
        }

        int val;
        int size;
        if (b0 < 0xE0) {
          int b1 = src[i + 1] & 0xFF;
          if ((b0 < 0xC2) || ((b1 & 0xC0) != 0x80))
            return false;
          val = (1 << 19) | (b0 << 8) | b1;
          size = 2;
          contBytes++;
        } else if (b0 < 0xF0) {
          int b1 = src[i + 1] & 0xFF;
          int b2 = src[i + 2] & 0xFF;
          int slot = b0 & 0x1F;
          int minB1 = UTF_MIN_B1[slot] & 0xFF;
          int spanB1 = UTF_SPAN_B1[slot] & 0xFF;
          if ((b1 < minB1) || (b1 - minB1 > spanB1) || ((b2 & 0xC0) != 0x80))
            return false;
          val = (2 << 19) | ((b0 & 0x0F) << 12) | ((b1 & 0x3F) << 6) | (b2 & 0x3F);
          size = 3;
          contBytes += 2;
        } else {
          if (b0 > 0xF4)
            return false;
          int b1 = src[i + 1] & 0xFF;
          int b2 = src[i + 2] & 0xFF;
          int b3 = src[i + 3] & 0xFF;
          int slot = b0 & 0x1F;
          int minB1 = UTF_MIN_B1[slot] & 0xFF;
          int spanB1 = UTF_SPAN_B1[slot] & 0xFF;
          if ((b1 < minB1) || (b1 - minB1 > spanB1) || ((b2 & 0xC0) != 0x80)
              || ((b3 & 0xC0) != 0x80))
            return false;
          val = (4 << 19) | ((b0 & 0x07) << 18) | ((b1 & 0x3F) << 12)
              | ((b2 & 0x3F) << 6) | (b3 & 0x3F);
          size = 4;
          contBytes += 3;
        }

        if (map[val] == 0) {
          if (keyCount >= mbKeys.length)
            return false;
          mbKeys[keyCount++] = val;
        }
        map[val]++;
        tokenBuffer[tokenCount++] = val;
        i += size;
      }

      if (mustValidate && (contBytes < ((count - start - 4) / 8)))
        return false;

      int asciiCount = 0;
      for (int freq : asciiFreq) {
        if (freq != 0)
          asciiCount++;
      }
      final int n = asciiCount + keyCount;
      final int maxTarget = count - (count / 10);
      if ((n == 0) || (n >= 32768))
        return false;

      if (this.ctx != null)
        this.ctx.put("dataType", Global.DataType.UTF8);

      if ((3 * n + 6) >= maxTarget)
        return false;

      final long[] items = new long[n];
      int itemCount = 0;
      for (int c = 0; c < 128; c++) {
        int freq = asciiFreq[c];
        if (freq != 0)
          items[itemCount++] = ((long) freq << 24) | c;
      }
      for (int k = 0; k < keyCount; k++) {
        int val = mbKeys[k];
        items[itemCount++] = ((long) map[val] << 24) | (val & 0xFFFFFFL);
      }
      Arrays.sort(items);

      int dstPos = 2;
      dst[dstBase + dstPos++] = (byte) (n >>> 8);
      dst[dstBase + dstPos++] = (byte) n;
      int estimate = dstPos + (3 * n) + start + 1;
      for (int rank = 0; rank < n; rank++) {
        long item = items[n - 1 - rank];
        int freq = (int) (item >>> 24);
        int sym = (int) (item & 0xFFFFFFL);
        estimate += (rank < 128) ? freq : 2 * freq;
        map[sym] = (rank < 128) ? rank
            : (0x10080 | ((rank << 1) & 0xFF00) | (rank & 0x7F));
        dst[dstBase + dstPos] = (byte) (sym >>> 16);
        dst[dstBase + dstPos + 1] = (byte) (sym >>> 8);
        dst[dstBase + dstPos + 2] = (byte) sym;
        dstPos += 3;
      }
      if (estimate >= maxTarget)
        return false;

      System.arraycopy(src, srcBase, dst, dstBase + dstPos, start);
      dstPos += start;
      for (int k = 0; k < tokenCount; k++) {
        int alias = map[tokenBuffer[k]];
        dst[dstBase + dstPos++] = (byte) alias;
        if ((alias >>> 16) != 0)
          dst[dstBase + dstPos++] = (byte) (alias >>> 8);
      }

      int srcIdx = i;
      dst[dstBase] = (byte) start;
      dst[dstBase + 1] = (byte) (srcIdx - srcEnd);
      while (srcIdx < srcLimit)
        dst[dstBase + dstPos++] = src[srcIdx++];

      input.index = srcIdx;
      output.index = dstBase + dstPos;
      return dstPos < maxTarget;
    } finally {
      Arrays.fill(map, 0, 128, 0);
      for (int k = 0; k < keyCount; k++)
        map[mbKeys[k]] = 0;
    }
  }


  @Override
  public boolean inverse(SliceByteArray input, SliceByteArray output) {
    if (input.length == 0)
      return true;

    if ((input.index < 0) || (output.index < 0) || (input.length < 0)
        || ((long) input.index + input.length > input.array.length)
        || (output.index > output.length) || (output.length > output.array.length))
      return false;
    if (input.length < 4)
      return false;
    if (input.array == output.array)
      return false;

    final int count = input.length;
    final byte[] src = input.array;
    final byte[] dst = output.array;
    final int srcBase = input.index;
    final int srcLimit = srcBase + count;
    final int dstBase = output.index;
    final int dstCap = output.length - dstBase;
    final int start = src[srcBase] & 0x03;
    final int adjust = src[srcBase + 1] & 0x03;
    final int n = ((src[srcBase + 2] & 0xFF) << 8) | (src[srcBase + 3] & 0xFF);

    if ((n == 0) || (n >= 32768) || (3 * n > count - 4))
      return false;

    final UTFSymbol[] m = new UTFSymbol[32768];
    int srcIdx = srcBase + 4;
    int maxLen = 1;
    for (int i = 0; i < n; i++) {
      UTFSymbol symbol = new UTFSymbol();
      m[i] = symbol;
      int packed = ((src[srcIdx] & 0xFF) << 16) | ((src[srcIdx + 1] & 0xFF) << 8)
          | (src[srcIdx + 2] & 0xFF);
      int size = this.isBsVersion3 ? unpackV0(packed, symbol) : unpackV1(packed, symbol);
      if (size == 0)
        return false;
      symbol.length = size;
      maxLen = Math.max(maxLen, size);
      srcIdx += 3;
    }

    final int srcEnd = srcLimit - 4 + adjust;
    if (dstCap < 4)
      return false;
    if ((srcEnd > srcLimit) || (srcIdx + start > srcEnd) || (start > dstCap))
      return false;

    int dstPos = 0;
    System.arraycopy(src, srcIdx, dst, dstBase + dstPos, start);
    srcIdx += start;
    dstPos += start;

    if (n <= 128) {
      while ((srcIdx < srcEnd) && (dstCap - dstPos >= 4)) {
        int safeSteps = Math.min(srcEnd - srcIdx, (dstCap - dstPos - 4) / maxLen);
        if (safeSteps < 4)
          break;
        int batchEnd = srcIdx + (safeSteps & ~3);
        while (srcIdx < batchEnd) {
          int a0 = src[srcIdx] & 0xFF;
          int a1 = src[srcIdx + 1] & 0xFF;
          int a2 = src[srcIdx + 2] & 0xFF;
          int a3 = src[srcIdx + 3] & 0xFF;
          srcIdx += 4;
          if (Math.max(Math.max(a0, a1), Math.max(a2, a3)) >= n)
            return false;
          UTFSymbol s0 = m[a0];
          UTFSymbol s1 = m[a1];
          UTFSymbol s2 = m[a2];
          UTFSymbol s3 = m[a3];
          writeSymbol(dst, dstBase + dstPos, s0.value, 4);
          dstPos += s0.length;
          writeSymbol(dst, dstBase + dstPos, s1.value, 4);
          dstPos += s1.length;
          writeSymbol(dst, dstBase + dstPos, s2.value, 4);
          dstPos += s2.length;
          writeSymbol(dst, dstBase + dstPos, s3.value, 4);
          dstPos += s3.length;
        }
      }
      while (srcIdx < srcEnd) {
        int alias = src[srcIdx++] & 0xFF;
        if (alias >= n)
          return false;
        UTFSymbol symbol = m[alias];
        int length = symbol.length;
        if (dstPos + 4 <= dstCap)
          writeSymbol(dst, dstBase + dstPos, symbol.value, 4);
        else if (dstPos + length <= dstCap)
          writeSymbol(dst, dstBase + dstPos, symbol.value, length);
        else
          return false;
        dstPos += length;
      }
    } else {
      final int pairStride = 2 * maxLen;
      while ((srcEnd - srcIdx >= 4) && (dstCap - dstPos >= 4)) {
        int safePairs = Math.min((srcEnd - srcIdx) >>> 2,
            (dstCap - dstPos - 4) / pairStride);
        if (safePairs == 0)
          break;
        for (int p = 0; p < safePairs; p++) {
          int w4 = LittleEndian.readInt32(src, srcIdx);
          if ((p + 1 < safePairs) && ((w4 & 0x80808080) == 0)) {
            UTFSymbol s0 = m[src[srcIdx] & 0xFF];
            UTFSymbol s1 = m[src[srcIdx + 1] & 0xFF];
            UTFSymbol s2 = m[src[srcIdx + 2] & 0xFF];
            UTFSymbol s3 = m[src[srcIdx + 3] & 0xFF];
            srcIdx += 4;
            writeSymbol(dst, dstBase + dstPos, s0.value, 4);
            dstPos += s0.length;
            writeSymbol(dst, dstBase + dstPos, s1.value, 4);
            dstPos += s1.length;
            writeSymbol(dst, dstBase + dstPos, s2.value, 4);
            dstPos += s2.length;
            writeSymbol(dst, dstBase + dstPos, s3.value, 4);
            dstPos += s3.length;
            p++;
            continue;
          }
          for (int k = 0; k < 2; k++) {
            int alias = src[srcIdx++] & 0xFF;
            if (alias >= 128) {
              if (srcIdx >= srcEnd)
                return false;
              alias = ((src[srcIdx++] & 0xFF) << 7) | (alias & 0x7F);
            }
            if (alias >= n)
              return false;
            UTFSymbol symbol = m[alias];
            writeSymbol(dst, dstBase + dstPos, symbol.value, 4);
            dstPos += symbol.length;
          }
        }
      }
      while (srcIdx < srcEnd) {
        int alias = src[srcIdx++] & 0xFF;
        if (alias >= 128) {
          if (srcIdx >= srcEnd)
            return false;
          alias = ((src[srcIdx++] & 0xFF) << 7) | (alias & 0x7F);
        }
        if (alias >= n)
          return false;
        UTFSymbol s0 = m[alias];
        int len0 = s0.length;
        if (srcIdx >= srcEnd) {
          if (dstPos + 4 <= dstCap)
            writeSymbol(dst, dstBase + dstPos, s0.value, 4);
          else if (dstPos + len0 <= dstCap)
            writeSymbol(dst, dstBase + dstPos, s0.value, len0);
          else
            return false;
          dstPos += len0;
          break;
        }
        alias = src[srcIdx++] & 0xFF;
        if (alias >= 128) {
          if (srcIdx >= srcEnd)
            return false;
          alias = ((src[srcIdx++] & 0xFF) << 7) | (alias & 0x7F);
        }
        if (alias >= n)
          return false;
        UTFSymbol s1 = m[alias];
        int len1 = s1.length;
        if (dstCap - dstPos >= len0 + len1 + 4) {
          writeSymbol(dst, dstBase + dstPos, s0.value, 4);
          dstPos += len0;
          writeSymbol(dst, dstBase + dstPos, s1.value, 4);
          dstPos += len1;
        } else {
          if (dstCap - dstPos < len0 + len1)
            return false;
          writeSymbol(dst, dstBase + dstPos, s0.value, len0);
          dstPos += len0;
          writeSymbol(dst, dstBase + dstPos, s1.value, len1);
          dstPos += len1;
        }
      }
    }

    if (srcIdx != srcEnd)
      return false;
    int tail = 4 - adjust;
    if ((srcIdx + tail > srcLimit) || (dstPos + tail > dstCap))
      return false;
    System.arraycopy(src, srcIdx, dst, dstBase + dstPos, tail);
    srcIdx += tail;
    dstPos += tail;
    input.index = srcIdx;
    output.index = dstBase + dstPos;
    return srcIdx == srcLimit;
  }


  @Override
  public int getMaxEncodedLength(int srcLength) {
    return (srcLength > Integer.MAX_VALUE - 8192) ? Integer.MAX_VALUE : srcLength + 8192;
  }


  private static long countHighBitBytes(byte[] src, int start, int end) {
    long count = 0;
    int i = start;
    while (i + 8 <= end) {
      count += Long.bitCount(LittleEndian.readLong64(src, i) & HIGH_BIT_MASK);
      i += 8;
    }
    while (i < end) {
      if ((src[i] & 0x80) != 0)
        count++;
      i++;
    }
    return count;
  }


  private static void writeSymbol(byte[] dst, int offset, int value, int length) {
    for (int i = 0; i < length; i++)
      dst[offset + i] = (byte) (value >>> (i << 3));
  }


  // A quick partial validation
  // A more complete validation is done during processing for the remaining cases
  // (rules for 3 and 4 byte sequences)
  private static boolean validate(byte[] block, int start, int count) {
    int[] freqs0 = new int[256];
    final int[][] freqs1 = new int[256][256];

    for (int i = 0; i < 256; i++)
      freqs1[i] = new int[256];

    int prv = 0;
    final int end = start + count;
    final int end4 = start + (count & -4);

    // Unroll loop
    for (int i = start; i < end4; i += 4) {
      final int cur0 = block[i] & 0xFF;
      final int cur1 = block[i + 1] & 0xFF;
      final int cur2 = block[i + 2] & 0xFF;
      final int cur3 = block[i + 3] & 0xFF;
      freqs0[cur0]++;
      freqs0[cur1]++;
      freqs0[cur2]++;
      freqs0[cur3]++;
      freqs1[prv][cur0]++;
      freqs1[cur0][cur1]++;
      freqs1[cur1][cur2]++;
      freqs1[cur2][cur3]++;
      prv = cur3;

      if ((i & 0x0FFF) == start) {
        // Early check rules for 1 byte
        int sum = freqs0[0xC0] + freqs0[0xC1];

        for (int j = 0xF5; j <= 0xFF; j++)
          sum += freqs0[j];

        if (sum != 0)
          return false;
      }
    }

    if (end4 != end) {
      for (int i = end4; i < end; i++) {
        final int cur = block[i] & 0xFF;
        freqs0[cur]++;
        freqs1[prv][cur]++;
        prv = cur;
      }

      // Check rules for 1 byte
      int sum = freqs0[0xC0] + freqs0[0xC1];

      for (int i = 0xF5; i <= 0xFF; i++)
        sum += freqs0[i];

      if (sum != 0)
        return false;
    }

    // Valid UTF-8 sequences
    // See Unicode 16 Standard - UTF-8 Table 3.7
    // U+0000..U+007F 00..7F
    // U+0080..U+07FF C2..DF 80..BF
    // U+0800..U+0FFF E0 A0..BF 80..BF
    // U+1000..U+CFFF E1..EC 80..BF 80..BF
    // U+D000..U+D7FF ED 80..9F 80..BF 80..BF
    // U+E000..U+FFFF EE..EF 80..BF 80..BF
    // U+10000..U+3FFFF F0 90..BF 80..BF 80..BF
    // U+40000..U+FFFFF F1..F3 80..BF 80..BF 80..BF
    // U+100000..U+10FFFF F4 80..8F 80..BF 80..BF
    int sum1 = 0;
    int sum2 = 0;

    // Check rules for first 2 bytes
    for (int i = 0; i < 256; i++) {
      // Exclude < 0xE0A0 || > 0xE0BF
      if ((i < 0xA0) || (i > 0xBF))
        sum1 += freqs1[0xE0][i];

      // Exclude < 0xED80 || > 0xEDE9F
      if ((i < 0x80) || (i > 0x9F))
        sum1 += freqs1[0xED][i];

      // Exclude < 0xF090 || > 0xF0BF
      if ((i < 0x90) || (i > 0xBF))
        sum1 += freqs1[0xF0][i];

      // Exclude < 0xF480 || > 0xF48F
      if ((i < 0x80) || (i > 0x8F))
        sum1 += freqs1[0xF4][i];

      if ((i < 0x80) || (i > 0xBF)) {
        // Exclude < 0x??80 || > 0x??BF with ?? in [C2..DF]
        for (int j = 0xC2; j <= 0xDF; j++)
          sum1 += freqs1[j][i];

        // Exclude < 0x??80 || > 0x??BF with ?? in [E1..EC]
        for (int j = 0xE1; j <= 0xEC; j++)
          sum1 += freqs1[j][i];

        // Exclude < 0x??80 || > 0x??BF with ?? in [F1..F3]
        sum1 += freqs1[0xF1][i];
        sum1 += freqs1[0xF2][i];
        sum1 += freqs1[0xF3][i];
        // Exclude < 0xEE80 || > 0xEEBF
        sum1 += freqs1[0xEE][i];
        // Exclude < 0xEF80 || > 0xEFBF
        sum1 += freqs1[0xEF][i];
      } else {
        // Count non-primary bytes
        sum2 += freqs0[i];
      }

      if (sum1 != 0)
        return false;
    }

    return sum2 >= (count / 8);
  }


  public static int pack(byte[] in, int idx, int[] out) {
    int s = SIZES[(in[idx] >>> 4) & 0x0F];

    switch (s) {
      case 1:
        out[0] = in[idx] & 0xFF;
        break;

      case 2:
        out[0] = (1 << 19) | ((in[idx + 0] & 0xFF) << 8) | (in[idx + 1] & 0xFF);
        break;

      case 3:
        out[0] = (2 << 19) | ((in[idx + 0] & 0x0F) << 12) | ((in[idx + 1] & 0x3F) << 6)
            | (in[idx + 2] & 0x3F);
        break;

      case 4:
        out[0] = (4 << 19) | ((in[idx + 0] & 0x07) << 18) | ((in[idx + 1] & 0x3F) << 12)
            | ((in[idx + 2] & 0x3F) << 6) | (in[idx + 3] & 0x3F);
        break;

      default:
        out[0] = 0;
        s = 0; // signal invalid value
        break;
    }

    return s;
  }


  // Set the value in the UTFSymbol in little endian order to optimize the copy in the main loop
  public static int unpackV0(int in, UTFSymbol out) {
    int s = (in >>> 21) + 1;

    switch (s) {
      case 1:
        out.value = in;
        break;

      case 2:
        out.value = ((in & 0xFF) << 8) | ((in >> 8) & 0xFF);
        break;

      case 3:
        out.value = (((in >> 12) & 0x0F) | 0xE0) | ((((in >> 6) & 0x3F) | 0x80) << 8)
            | (((in & 0x3F) | 0x80) << 16);
        break;

      case 4:
        out.value = (((in >> 18) & 0x07) | 0xF0) | ((((in >> 12) & 0x3F) | 0x80) << 8)
            | ((((in >> 6) & 0x3F) | 0x80) << 16) | (((in & 0x3F) | 0x80) << 24);
        break;

      default:
        s = 0; // signal invalid value
        break;
    }

    return s;
  }


  // Set the value in the UTFSymbol in little endian order to optimize the copy in the main loop
  public static int unpackV1(int in, UTFSymbol out) {
    int s;

    switch (in >>> 19) {
      case 0:
        out.value = in;
        s = 1;
        break;

      case 1:
        out.value = ((in & 0xFF) << 8) | ((in >> 8) & 0xFF);
        s = 2;
        break;

      case 2:
        out.value = (((in >> 12) & 0x0F) | 0xE0) | ((((in >> 6) & 0x3F) | 0x80) << 8)
            | (((in & 0x3F) | 0x80) << 16);
        s = 3;
        break;

      case 4:
      case 5:
      case 6:
      case 7:
        out.value = (((in >> 18) & 0x07) | 0xF0) | ((((in >> 12) & 0x3F) | 0x80) << 8)
            | ((((in >> 6) & 0x3F) | 0x80) << 16) | (((in & 0x3F) | 0x80) << 24);

        s = 4;
        break;

      default:
        s = 0; // signal invalid value
        break;
    }

    return s;
  }


  static class UTFSymbol {
    int value;
    int length;
  }


  static class SymbolData {
    int sym;
    int freq;
  }


  static class SymbolComparator implements ArrayComparator {
    private final SymbolData[] data;


    public SymbolComparator(SymbolData[] data) {
      this.data = data;
    }

    @Override
    public int compare(int lidx, int ridx) {
      final int res = this.data[lidx].freq - this.data[ridx].freq;

      return (res != 0) ? res : this.data[lidx].sym - this.data[ridx].sym;
    }
  }
}
