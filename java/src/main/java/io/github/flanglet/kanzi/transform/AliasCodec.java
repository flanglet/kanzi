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
 * The AliasCodec class implements a byte transform that aims to compress data by substituting
 * frequently occurring patterns with shorter representations. It supports both forward and inverse
 * transformations.
 * <p>
 * It can be configured to operate in a mode optimized for DNA sequences.
 */
public class AliasCodec implements ByteTransform {
  private static final int MIN_BLOCK_SIZE = 1024;
  private final Map<String, Object> ctx;
  private final boolean onlyDNA;

  /**
   * Default constructor. Creates an AliasCodec instance with no specific context and not restricted
   * to DNA data.
   */
  public AliasCodec() {
    this.ctx = null;
    this.onlyDNA = false;
  }

  /**
   * Constructor with DNA restriction flag. Creates an AliasCodec instance with no specific context
   * and optionally restricted to DNA data.
   *
   * @param onlyDNA if true, restricts the transform to operate on DNA sequences only
   */
  public AliasCodec(boolean onlyDNA) {
    this.ctx = null;
    this.onlyDNA = onlyDNA;
  }

  /**
   * Constructor with context. Creates an AliasCodec instance with a specific context.
   *
   * @param ctx the context containing configuration parameters
   */
  public AliasCodec(Map<String, Object> ctx) {
    this.ctx = ctx;
    this.onlyDNA = (Boolean) this.ctx.getOrDefault("packOnlyDNA", false);
  }

  /**
   * Performs the forward transformation on the input data.
   *
   * @param input the input data to be transformed
   * @param output the buffer to store the transformed data
   * @return true if the transformation was successful, false otherwise
   */
  @Override
  public boolean forward(SliceByteArray input, SliceByteArray output) {
    if (input.length == 0)
      return true;

    if ((input.index < 0) || (output.index < 0) || (input.length < 0)
        || ((long) input.index + input.length > input.array.length)
        || (output.index > output.array.length))
      return false;

    if (input.length < MIN_BLOCK_SIZE)
      return false;

    if (input.array == output.array)
      return false;

    final int count = input.length;

    if (output.length - output.index < getMaxEncodedLength(count))
      return false;

    Global.DataType dt = Global.DataType.UNDEFINED;

    if (this.ctx != null) {
      dt = (Global.DataType) this.ctx.getOrDefault("dataType", Global.DataType.UNDEFINED);

      if ((dt == Global.DataType.MULTIMEDIA) || (dt == Global.DataType.UTF8))
        return false;

      // Preserve the column streams produced by REC for the following LZ stage.
      if ((dt == Global.DataType.EXE) || (dt == Global.DataType.BIN)
          || (dt == Global.DataType.RECORD))
        return false;

      if ((this.onlyDNA == true) && (dt != Global.DataType.UNDEFINED)
          && (dt != Global.DataType.DNA))
        return false;
    }

    int srcIdx = input.index;
    int dstIdx = output.index;
    final byte[] src = input.array;
    final byte[] dst = output.array;

    // Accumulate the histogram in 64 KiB chunks. PACK needs at least 16 unused
    // symbols, so once 241 distinct bytes appear, no suffix can make PACK viable.
    final int chunkSize = 1 << 16;
    final int[] freqs0 = new int[256];
    final char[] scratch = (count > chunkSize) ? new char[256 * 16] : null;
    int pos = srcIdx;

    while (srcIdx + count - pos > chunkSize) {
      Global.accumulateHistogramOrder0(src, pos, pos + chunkSize, freqs0, scratch);
      pos += chunkSize;
      int distinct = 0;

      for (int freq : freqs0)
        distinct += (freq != 0) ? 1 : 0;

      if (distinct > 240)
        return false;
    }

    Global.accumulateHistogramOrder0(src, pos, srcIdx + count, freqs0, scratch);
    int n0 = 0;
    int[] absent = new int[256];
    int[] present = new int[256];
    int nPres = 0;

    for (int i = 0; i < 256; i++) {
      if (freqs0[i] == 0)
        absent[n0++] = i;
      else
        present[nPres++] = i;
    }

    if (n0 < 16)
      return false;

    if (dt == Global.DataType.UNDEFINED) {
      dt = Global.detectSimpleType(count, freqs0);

      if ((this.ctx != null) && (dt != Global.DataType.UNDEFINED))
        this.ctx.put("dataType", dt);

      if ((dt != Global.DataType.DNA) && (this.onlyDNA == true))
        return false;
    }

    if (n0 >= 240) {
      // Small alphabet => pack bits
      dst[dstIdx++] = (byte) n0;

      if (n0 == 255) {
        // One symbol
        dst[dstIdx++] = src[srcIdx];
        Memory.LittleEndian.writeInt32(dst, dstIdx, count);
        dstIdx += 4;
        srcIdx += count;
      } else {
        int[] map8 = new int[256];

        for (int i = 0, j = 0; i < 256; i++) {
          if (freqs0[i] != 0) {
            dst[dstIdx++] = (byte) i;
            map8[i] = j;
            j++;
          }
        }

        if (n0 >= 252) {
          // 4 symbols or less
          final int srcEnd = input.index + count;
          dst[dstIdx++] = (byte) (count & 3);

          if ((count & 3) > 2)
            dst[dstIdx++] = src[srcIdx++];

          if ((count & 3) > 1)
            dst[dstIdx++] = src[srcIdx++];

          if ((count & 3) > 0)
            dst[dstIdx++] = src[srcIdx++];

          final int end16 = srcEnd - 15;

          while (srcIdx < end16) {
            final int b0 = (map8[src[srcIdx + 0] & 0xFF] << 6) | (map8[src[srcIdx + 1] & 0xFF] << 4)
                | (map8[src[srcIdx + 2] & 0xFF] << 2) | map8[src[srcIdx + 3] & 0xFF];
            final int b1 = (map8[src[srcIdx + 4] & 0xFF] << 6) | (map8[src[srcIdx + 5] & 0xFF] << 4)
                | (map8[src[srcIdx + 6] & 0xFF] << 2) | map8[src[srcIdx + 7] & 0xFF];
            final int b2 = (map8[src[srcIdx + 8] & 0xFF] << 6) | (map8[src[srcIdx + 9] & 0xFF] << 4)
                | (map8[src[srcIdx + 10] & 0xFF] << 2) | map8[src[srcIdx + 11] & 0xFF];
            final int b3 = (map8[src[srcIdx + 12] & 0xFF] << 6) | (map8[src[srcIdx + 13] & 0xFF] << 4)
                | (map8[src[srcIdx + 14] & 0xFF] << 2) | map8[src[srcIdx + 15] & 0xFF];
            Memory.LittleEndian.writeInt32(dst, dstIdx, b0 | (b1 << 8) | (b2 << 16) | (b3 << 24));
            srcIdx += 16;
            dstIdx += 4;
          }

          while (srcIdx < srcEnd) {
            dst[dstIdx++] =
                (byte) ((map8[src[srcIdx + 0] & 0xFF] << 6) | (map8[src[srcIdx + 1] & 0xFF] << 4)
                    | (map8[src[srcIdx + 2] & 0xFF] << 2) | map8[src[srcIdx + 3] & 0xFF]);
            srcIdx += 4;
          }
        } else {
          // 16 symbols or less
          final int srcEnd = input.index + count;
          dst[dstIdx++] = (byte) (count & 1);

          if ((count & 1) != 0)
            dst[dstIdx++] = src[srcIdx++];

          final int end8 = srcEnd - 7;

          while (srcIdx < end8) {
            final int b0 = (map8[src[srcIdx + 0] & 0xFF] << 4) | map8[src[srcIdx + 1] & 0xFF];
            final int b1 = (map8[src[srcIdx + 2] & 0xFF] << 4) | map8[src[srcIdx + 3] & 0xFF];
            final int b2 = (map8[src[srcIdx + 4] & 0xFF] << 4) | map8[src[srcIdx + 5] & 0xFF];
            final int b3 = (map8[src[srcIdx + 6] & 0xFF] << 4) | map8[src[srcIdx + 7] & 0xFF];
            Memory.LittleEndian.writeInt32(dst, dstIdx, b0 | (b1 << 8) | (b2 << 16) | (b3 << 24));
            srcIdx += 8;
            dstIdx += 4;
          }

          while (srcIdx < srcEnd) {
            dst[dstIdx++] = (byte) ((map8[src[srcIdx] & 0xFF] << 4) | map8[src[srcIdx + 1] & 0xFF]);
            srcIdx += 2;
          }
        }
      }
    } else {
      // Digram encoding: fixed primitive min-heap packing ((long) freq << 16) | val
      final long[] heap = new long[n0];
      int heapSize = 0;
      long minKey = 1L << 16;

      {
        int[][] freqs1 = new int[256][256];
        Global.computeHistogramOrder1(src, srcIdx, srcIdx + count, freqs1, false);

        // Scan present symbol pairs to retain the top n0 most frequent digrams
        for (int hiIdx = 0; hiIdx < nPres; hiIdx++) {
          final int hi = present[hiIdx];
          final int[] row = freqs1[hi];
          final int base = hi << 8;

          for (int loIdx = 0; loIdx < nPres; loIdx++) {
            final int lo = present[loIdx];
            final int f = row[lo];

            if (f == 0)
              continue;

            final long key = ((long) f << 16) | (base | lo);

            if (heapSize < n0) {
              heapSize = heapPush(heap, heapSize, key);
              if (heapSize == n0)
                minKey = heap[0];
            } else if (key > minKey) {
              heapReplaceRoot(heap, n0, key);
              minKey = heap[0];
            }
          }
        }

        if (freqs0[0] == 0) {
          final int lo = src[srcIdx] & 0xFF;
          final int f = freqs1[0][lo];

          if (f != 0) {
            final long key = ((long) f << 16) | lo;

            if (heapSize < n0) {
              heapSize = heapPush(heap, heapSize, key);
              if (heapSize == n0)
                minKey = heap[0];
            } else if (key > minKey) {
              heapReplaceRoot(heap, n0, key);
              minKey = heap[0];
            }
          }
        }
      }

      if (heapSize < n0) {
        // Fewer distinct 2-byte symbols than 1-byte symbols
        n0 = heapSize;

        if (n0 < 16)
          return false;
      }

      int savings = 0;

      for (int i = 0; i < n0; i++)
        savings += (int) (heap[i] >>> 16);

      // Worth it?
      if (savings < count / 20)
        return false;

      // Sort ascending and read from end so the most frequent digrams get the first aliases
      Arrays.sort(heap, 0, n0);

      // Build branchless symbol -> alias lookup (upper byte holds src advance: 1 or 2)
      short[] map16 = new short[65536];
      short[] row0 = new short[256];

      for (int j = 0; j < 256; j++)
        row0[j] = (short) (0x100 | j);

      for (int j = 0; j < nPres; j++)
        System.arraycopy(row0, 0, map16, present[j] << 8, 256);

      dst[output.index] = (byte) n0;
      dst[output.index + 1] = (byte) 0;
      dstIdx += 2;

      // Header: emit map data
      for (int i = 0; i < n0; i++) {
        final int idx = (int) (heap[n0 - 1 - i] & 0xFFFF);
        final int hi = idx >>> 8;
        final int lo = idx & 0xFF;
        map16[(lo << 8) | hi] = (short) (0x200 | absent[i]);
        dst[dstIdx] = (byte) hi;
        dst[dstIdx + 1] = (byte) lo;
        dst[dstIdx + 2] = (byte) absent[i];
        dstIdx += 3;
      }

      final int encodedLen = (count >= 4096)
          ? encodeDigram8(src, srcIdx, dst, dstIdx, output.index + 1, count, map16)
          : -1;

      if (encodedLen >= 0) {
        dstIdx = encodedLen;
        srcIdx += count;
      } else {
        final int srcEnd = input.index + count - 1;

        while (srcIdx < srcEnd) {
          final int alias = map16[Memory.LittleEndian.readInt16(src, srcIdx)];
          dst[dstIdx++] = (byte) alias;
          srcIdx += (alias >>> 8);
        }

        if (srcIdx != srcEnd + 1) {
          dst[output.index + 1] = (byte) 1;
          dst[dstIdx++] = src[srcIdx++];
        }
      }
    }

    boolean res = (dstIdx - output.index) < count;
    input.index = srcIdx;
    output.index = dstIdx;
    return res;
  }

  private static int heapPush(long[] heap, int size, long key) {
    int i = size;
    while (i > 0) {
      int p = (i - 1) >>> 1;
      if (heap[p] <= key)
        break;
      heap[i] = heap[p];
      i = p;
    }
    heap[i] = key;
    return size + 1;
  }

  private static void heapReplaceRoot(long[] heap, int size, long key) {
    int i = 0;
    final int half = size >>> 1;
    while (i < half) {
      int child = (i << 1) + 1;
      int right = child + 1;
      if ((right < size) && (heap[right] < heap[child]))
        child = right;
      if (key <= heap[child])
        break;
      heap[i] = heap[child];
      i = child;
    }
    heap[i] = key;
  }

  // Encode src in 8 parallel streams so the CPU is not bottlenecked by a single
  // serial dependency chain. Since digrams advance by 1 or 2 bytes, chunk k - 1
  // stops at m or m + 1; stepping from both offsets until they meet at conv[k]
  // gives a safe starting point (or -1 if not met in 64 steps).
  private static int encodeDigram8(byte[] src, int srcStart, byte[] dst, int dstStart,
      int adjustIdx, int count, short[] map16) {
    final int srcEnd = count - 1;
    final int step = srcEnd >>> 3;
    int[] end = new int[8];
    int[] conv = new int[8];

    // Chunk k - 1 stops at or just past split, so chunk k can safely start
    // wherever parses from split and split + 1 first meet.
    for (int k = 1; k < 8; k++) {
      final int split = k * step;
      end[k - 1] = split;
      int pos0 = split;
      int pos1 = split + 1;

      for (int steps = 64; (pos0 != pos1) && (steps > 0) && (pos0 < srcEnd) && (pos1 < srcEnd); steps--) {
        if (pos0 < pos1)
          pos0 += (map16[Memory.LittleEndian.readInt16(src, srcStart + pos0)] >>> 8);
        else
          pos1 += (map16[Memory.LittleEndian.readInt16(src, srcStart + pos1)] >>> 8);
      }

      if ((pos0 != pos1) || (pos0 >= srcEnd))
        return -1;

      conv[k] = pos0;
    }

    end[7] = srcEnd;

    int s0 = srcStart;
    int s1 = srcStart + conv[1];
    int s2 = srcStart + conv[2];
    int s3 = srcStart + conv[3];
    int s4 = srcStart + conv[4];
    int s5 = srcStart + conv[5];
    int s6 = srcStart + conv[6];
    int s7 = srcStart + conv[7];

    int d0 = dstStart;
    int d1 = dstStart + conv[1];
    int d2 = dstStart + conv[2];
    int d3 = dstStart + conv[3];
    int d4 = dstStart + conv[4];
    int d5 = dstStart + conv[5];
    int d6 = dstStart + conv[6];
    int d7 = dstStart + conv[7];

    final int e0 = srcStart + end[0];
    final int e1 = srcStart + end[1];
    final int e2 = srcStart + end[2];
    final int e3 = srcStart + end[3];
    final int e4 = srcStart + end[4];
    final int e5 = srcStart + end[5];
    final int e6 = srcStart + end[6];
    final int e7 = srcStart + end[7];

    // Run all 8 streams in parallel while every chunk still has input
    while ((s0 < e0) && (s1 < e1) && (s2 < e2) && (s3 < e3)
        && (s4 < e4) && (s5 < e5) && (s6 < e6) && (s7 < e7)) {
      int a = map16[Memory.LittleEndian.readInt16(src, s0)]; dst[d0++] = (byte) a; s0 += (a >>> 8);
      a = map16[Memory.LittleEndian.readInt16(src, s1)]; dst[d1++] = (byte) a; s1 += (a >>> 8);
      a = map16[Memory.LittleEndian.readInt16(src, s2)]; dst[d2++] = (byte) a; s2 += (a >>> 8);
      a = map16[Memory.LittleEndian.readInt16(src, s3)]; dst[d3++] = (byte) a; s3 += (a >>> 8);
      a = map16[Memory.LittleEndian.readInt16(src, s4)]; dst[d4++] = (byte) a; s4 += (a >>> 8);
      a = map16[Memory.LittleEndian.readInt16(src, s5)]; dst[d5++] = (byte) a; s5 += (a >>> 8);
      a = map16[Memory.LittleEndian.readInt16(src, s6)]; dst[d6++] = (byte) a; s6 += (a >>> 8);
      a = map16[Memory.LittleEndian.readInt16(src, s7)]; dst[d7++] = (byte) a; s7 += (a >>> 8);
    }

    int[] s = new int[] {s0, s1, s2, s3, s4, s5, s6, s7};
    int[] d = new int[] {d0, d1, d2, d3, d4, d5, d6, d7};

    // Drain leftover tails and stitch chunks together
    for (int k = 0; k < 8; k++) {
      int sk = s[k];
      int dk = d[k];
      final int ek = srcStart + end[k];

      while (sk < ek) {
        final int a = map16[Memory.LittleEndian.readInt16(src, sk)];
        dst[dk++] = (byte) a;
        sk += (a >>> 8);
      }

      s[k] = sk;
      d[k] = dk;
    }

    int curDst = d[0];

    for (int k = 1; k < 8; k++) {
      int pos = s[k - 1];
      final int cEnd = srcStart + conv[k];

      while (pos < cEnd) {
        final int a = map16[Memory.LittleEndian.readInt16(src, pos)];
        dst[curDst++] = (byte) a;
        pos += (a >>> 8);
      }

      final int ds = dstStart + conv[k];
      final int len = d[k] - ds;
      System.arraycopy(dst, ds, dst, curDst, len);
      curDst += len;
    }

    if (s[7] != srcStart + count) {
      dst[adjustIdx] = (byte) 1;
      dst[curDst++] = src[s[7]];
    }

    return curDst;
  }

  /**
   * Performs the inverse transformation on the input data.
   *
   * @param input the transformed data to be reverted
   * @param output the buffer to store the original data
   * @return true if the transformation was successful, false otherwise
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
    int n = src[srcIdx++] & 0xFF;

    if (n < 16)
      return false;

    if (n >= 240) {
      n = 256 - n;

      if (n == 1) {
        // One symbol
        byte val = src[srcIdx++];
        final int oSize = Memory.LittleEndian.readInt32(src, srcIdx);

        if (dstIdx + oSize > output.length)
          return false;

        for (int i = 0; i < oSize; i++)
          dst[dstIdx + i] = val;

        srcIdx += count;
        dstIdx += oSize;
      } else {
        byte[] idx2symb = new byte[16];

        // Rebuild map alias -> symbol
        for (int i = 0; i < n; i++)
          idx2symb[i] = src[srcIdx++];

        final int adjust = src[srcIdx++] & 0xFF;

        if (adjust >= 4)
          return false;

        if (n <= 4) {
          // 4 symbols or less
          int[] decodeMap = new int[256];

          for (int i = 0; i < 256; i++) {
            int val;
            val = (idx2symb[(i >> 0) & 0x03] & 0xFF);
            val <<= 8;
            val |= (idx2symb[(i >> 2) & 0x03] & 0xFF);
            val <<= 8;
            val |= (idx2symb[(i >> 4) & 0x03] & 0xFF);
            val <<= 8;
            val |= (idx2symb[(i >> 6) & 0x03] & 0xFF);
            decodeMap[i] = val;
          }

          if (adjust > 0)
            dst[dstIdx++] = src[srcIdx++];

          if (adjust > 1)
            dst[dstIdx++] = src[srcIdx++];

          if (adjust > 2)
            dst[dstIdx++] = src[srcIdx++];

          final int srcEnd2 = input.index + count - 1;

          while (srcIdx < srcEnd2) {
            final long q = (decodeMap[src[srcIdx] & 0xFF] & 0xFFFFFFFFL)
                | ((decodeMap[src[srcIdx + 1] & 0xFF] & 0xFFFFFFFFL) << 32);
            Memory.LittleEndian.writeLong64(dst, dstIdx, q);
            srcIdx += 2;
            dstIdx += 8;
          }

          if (srcIdx < input.index + count) {
            Memory.LittleEndian.writeInt32(dst, dstIdx, decodeMap[src[srcIdx++] & 0xFF]);
            dstIdx += 4;
          }
        } else {
          // 16 symbols or less
          int[] decodeMap = new int[256];

          for (int i = 0; i < 256; i++) {
            int val = (idx2symb[i & 0x0F] & 0xFF);
            val <<= 8;
            val |= (idx2symb[i >> 4] & 0xFF);
            decodeMap[i] = val;
          }

          if (adjust != 0)
            dst[dstIdx++] = src[srcIdx++];

          final int srcEnd4 = input.index + count - 3;

          while (srcIdx < srcEnd4) {
            final long q = (decodeMap[src[srcIdx] & 0xFF] & 0xFFFFL)
                | ((decodeMap[src[srcIdx + 1] & 0xFF] & 0xFFFFL) << 16)
                | ((decodeMap[src[srcIdx + 2] & 0xFF] & 0xFFFFL) << 32)
                | ((decodeMap[src[srcIdx + 3] & 0xFF] & 0xFFFFL) << 48);
            Memory.LittleEndian.writeLong64(dst, dstIdx, q);
            srcIdx += 4;
            dstIdx += 8;
          }

          while (srcIdx < input.index + count) {
            final int val = decodeMap[src[srcIdx++] & 0xFF];
            Memory.LittleEndian.writeInt16(dst, dstIdx, val);
            dstIdx += 2;
          }
        }
      }
    } else {
      // Rebuild map alias -> symbol
      final int adjust = src[srcIdx++] & 0xFF;
      final int srcEnd = input.index + count - adjust;
      int[] map16 = new int[256];

      for (int i = 0; i < 256; i++)
        map16[i] = 0x10000 | i;

      for (int i = 0; i < n; i++) {
        map16[src[srcIdx + 2] & 0xFF] =
            0x20000 | (src[srcIdx] & 0xFF) | ((src[srcIdx + 1] & 0xFF) << 8);
        srcIdx += 3;
      }

      final int nbAliases = srcEnd - srcIdx;
      final int dstAvail = output.length - dstIdx;

      if (nbAliases <= (dstAvail >> 1)) {
        // Safe to prefix-sum and write 16 bits unconditionally for each 8-symbol batch
        final int srcEnd8 = srcEnd - 7;

        while (srcIdx < srcEnd8) {
          final int v0 = map16[src[srcIdx] & 0xFF];
          final int v1 = map16[src[srcIdx + 1] & 0xFF];
          final int v2 = map16[src[srcIdx + 2] & 0xFF];
          final int v3 = map16[src[srcIdx + 3] & 0xFF];
          final int v4 = map16[src[srcIdx + 4] & 0xFF];
          final int v5 = map16[src[srcIdx + 5] & 0xFF];
          final int v6 = map16[src[srcIdx + 6] & 0xFF];
          final int v7 = map16[src[srcIdx + 7] & 0xFF];
          final int o1 = v0 >>> 16;
          final int o2 = o1 + (v1 >>> 16);
          final int o3 = o2 + (v2 >>> 16);
          final int o4 = o3 + (v3 >>> 16);
          final int o5 = o4 + (v4 >>> 16);
          final int o6 = o5 + (v5 >>> 16);
          final int o7 = o6 + (v6 >>> 16);
          Memory.LittleEndian.writeInt16(dst, dstIdx, v0);
          Memory.LittleEndian.writeInt16(dst, dstIdx + o1, v1);
          Memory.LittleEndian.writeInt16(dst, dstIdx + o2, v2);
          Memory.LittleEndian.writeInt16(dst, dstIdx + o3, v3);
          Memory.LittleEndian.writeInt16(dst, dstIdx + o4, v4);
          Memory.LittleEndian.writeInt16(dst, dstIdx + o5, v5);
          Memory.LittleEndian.writeInt16(dst, dstIdx + o6, v6);
          Memory.LittleEndian.writeInt16(dst, dstIdx + o7, v7);
          dstIdx += o7 + (v7 >>> 16);
          srcIdx += 8;
        }

        while (srcIdx < srcEnd) {
          final int val = map16[src[srcIdx++] & 0xFF];
          Memory.LittleEndian.writeInt16(dst, dstIdx, val);
          dstIdx += (val >>> 16);
        }
      } else {
        while ((srcIdx < srcEnd) && (dstIdx + 1 < output.length)) {
          final int val = map16[src[srcIdx++] & 0xFF];
          dst[dstIdx] = (byte) val;
          dst[dstIdx + 1] = (byte) (val >>> 8);
          dstIdx += (val >>> 16);
        }

        while (srcIdx < srcEnd) {
          final int val = map16[src[srcIdx++] & 0xFF];
          final int inc = val >>> 16;

          if (dstIdx + inc > output.length)
            return false;

          dst[dstIdx + inc - 1] = (byte) (val >>> 8);
          dst[dstIdx] = (byte) val;
          dstIdx += inc;
        }
      }

      if (adjust != 0) {
        if (dstIdx >= output.length)
          return false;

        dst[dstIdx++] = src[srcIdx++];
      }
    }

    output.index = dstIdx;
    input.index = srcIdx;
    return true;
  }

  /**
   * Returns the maximum length of the encoded data.
   *
   * @param srcLen the length of the source data
   * @return the maximum length of the encoded data
   */
  @Override
  public int getMaxEncodedLength(int srcLen) {
    return srcLen + 1024;
  }

  /**
   * The Alias class represents a mapping between a symbol and its frequency. It is used to
   * facilitate the aliasing process in the transformation.
   */
  static class Alias implements Comparable<Alias> {
    public final int val;
    public final int freq;

    /**
     * Constructs an Alias instance with the specified value and frequency.
     *
     * @param val the value of the symbol
     * @param freq the frequency of the symbol
     */
    public Alias(int val, int freq) {
      this.val = val;
      this.freq = freq;
    }

    /**
     * Compares this Alias object with another for order.
     *
     * @param other the other Alias object to be compared
     * @return a negative integer, zero, or a positive integer as this object is less than, equal
     *         to, or greater than the specified object
     */
    @Override
    public int compareTo(Alias other) {
      if (other == this)
        return 0;

      if (other == null)
        return 1;

      final int r = other.freq - this.freq;

      if (r != 0)
        return r;

      return Integer.compare(other.val, this.val);
    }

    /**
     * Indicates whether some other object is "equal to" this one.
     *
     * @param other the reference object with which to compare
     * @return true if this object is the same as the obj argument; false otherwise
     */
    @Override
    public boolean equals(Object other) {
      if (other == this)
        return true;

      if (other == null)
        return false;

      if (!(other instanceof Alias))
        return false;

      Alias alias = (Alias) other;
      return (this.freq == alias.freq) && (this.val == alias.val);
    }

    /**
     * Returns a hash code value for the object.
     *
     * @return a hash code value for this object
     */
    @Override
    public int hashCode() {
      int hash = 7;
      hash = 19 * hash + this.val;
      hash = 19 * hash + this.freq;
      return hash;
    }
  }
}
