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
import io.github.flanglet.kanzi.ByteTransform;
import io.github.flanglet.kanzi.SliceByteArray;



/**
 * Bijective version of the Burrows-Wheeler Transform. The main advantage over the regular BWT is
 * that there is no need for a primary index (hence the bijectivity). Single-threaded forward is
 * slightly slower than BWT; inverse is significantly slower because it follows a single LF cycle
 * without primary indexes. Forward transform based on the code at https://code.google.com/p/mk-bwts/
 * by Neal Burns and DivSufSort (port of libDivSufSort by Yuta Mori).
 */
public class BWTS implements ByteTransform {
  private static final int MAX_BLOCK_SIZE = 1024 * 1024 * 1024; // 1 GB
  private static final int MAX_PACKED_INWORD = 1 << 23; // 8 MiB
  private static final int MAX_PACKED_BITSET = 1 << 24; // 16 MiB

  private int[] buffer1;
  private int[] buffer2;
  private long[] visited;
  private final int[] buckets;
  private DivSufSort saAlgo;

  /**
   * Default constructor.
   */
  public BWTS() {
    this.buffer1 = new int[0];
    this.buffer2 = new int[0];
    this.visited = new long[0];
    this.buckets = new int[256];
  }

  /**
   * Constructor with a context map.
   *
   * @param ctx the context map
   */
  public BWTS(Map<String, Object> ctx) {
    this.buffer1 = new int[0];
    this.buffer2 = new int[0];
    this.visited = new long[0];
    this.buckets = new int[256];
  }

  /**
   * Performs the forward transform, encoding the input data.
   *
   * @param src the source byte array
   * @param dst the destination byte array
   * @return true if the transform was successful, false otherwise
   */
  @Override
  public boolean forward(SliceByteArray src, SliceByteArray dst) {
    if (src.length == 0)
      return true;

    if ((src.index < 0) || (dst.index < 0) || (src.length < 0) || (dst.length <= 0)
        || (src.index > src.length) || (dst.index > dst.length)
        || (src.index + src.length > src.array.length)
        || (dst.index + dst.length > dst.array.length))
      return false;

    if (src.array == dst.array)
      return false;

    final int count = src.length;

    if ((count > src.length - src.index) || (count > dst.length - dst.index))
      return false;

    if (count > maxBlockSize())
      return false;

    if (dst.index + count > dst.array.length)
      return false;

    final byte[] input = src.array;
    final byte[] output = dst.array;
    final int srcIdx = src.index;
    final int dstIdx = dst.index;

    if (count < 2) {
      output[dst.index++] = input[src.index++];
      return true;
    }

    if (this.saAlgo == null)
      this.saAlgo = new DivSufSort();

    // Lazy dynamic memory allocations
    if (this.buffer1.length < count)
      this.buffer1 = new int[count];

    if (this.buffer2.length < count)
      this.buffer2 = new int[count];

    // Aliasing
    final int[] sa = this.buffer1;
    final int[] isa = this.buffer2;

    this.saAlgo.computeSuffixArray(input, sa, srcIdx, count);

    for (int i = 0; i < count; i++)
      isa[sa[i]] = i;

    int min = isa[0];
    int idxMin = 0;

    for (int i = 1; ((i < count) && (min > 0)); i++) {
      if (isa[i] >= min)
        continue;

      int refRank = moveLyndonWordHead(sa, isa, input, count, srcIdx, idxMin, i - idxMin, min);

      for (int j = i - 1; j > idxMin; j--) {
        // iterate through the new lyndon word from end to start
        int testRank = isa[j];
        int startRank = testRank;

        while (testRank < count - 1) {
          int nextRankStart = sa[testRank + 1];

          if ((j > nextRankStart) || (input[srcIdx + j] != input[srcIdx + nextRankStart])
              || (nextRankStart + 1 >= count) || (refRank < isa[nextRankStart + 1]))
            break;

          sa[testRank] = nextRankStart;
          isa[nextRankStart] = testRank;
          testRank++;
        }

        sa[testRank] = j;
        isa[j] = testRank;
        refRank = testRank;

        if (startRank == testRank)
          break;
      }

      min = isa[i];
      idxMin = i;
    }

    min = count;
    final int srcIdx2 = srcIdx - 1;

    for (int i = 0; i < count; i++) {
      if (isa[i] >= min) {
        output[dstIdx + isa[i]] = input[srcIdx2 + i];
        continue;
      }

      if (min < count)
        output[dstIdx + min] = input[srcIdx2 + i];

      min = isa[i];
    }

    output[dstIdx] = input[srcIdx2 + count];
    src.index += count;
    dst.index += count;
    return true;
  }

  /**
   * Moves the head of a Lyndon word.
   *
   * @param sa the suffix array
   * @param isa the inverse suffix array
   * @param data the data array
   * @param count the count
   * @param srcIdx the source index
   * @param start the start index
   * @param size the size
   * @param rank the rank
   * @return the new rank
   */
  private static int moveLyndonWordHead(int[] sa, int[] isa, byte[] data, int count, int srcIdx,
      int start, int size, int rank) {
    final int end = start + size;
    final int startIdx = srcIdx + start;

    while (rank + 1 < count) {
      final int nextStart0 = sa[rank + 1];

      if (nextStart0 <= end)
        break;

      int nextStart = nextStart0;
      int k = 0;

      while ((k < size) && (nextStart < count)
          && (data[startIdx + k] == data[srcIdx + nextStart])) {
        k++;
        nextStart++;
      }

      if ((k == size) && ((nextStart >= count) || (rank < isa[nextStart])))
        break;

      if ((k < size) && (nextStart < count)
          && ((data[startIdx + k] & 0xFF) < (data[srcIdx + nextStart] & 0xFF)))
        break;

      sa[rank] = nextStart0;
      isa[nextStart0] = rank;
      rank++;
    }

    sa[rank] = start;
    isa[start] = rank;
    return rank;
  }

  /**
   * Performs the inverse transform, decoding the input data.
   *
   * @param src the source byte array
   * @param dst the destination byte array
   * @return true if the transform was successful, false otherwise
   */
  @Override
  public boolean inverse(SliceByteArray src, SliceByteArray dst) {
    if (src.length == 0)
      return true;

    if ((src.index < 0) || (dst.index < 0) || (src.length < 0) || (dst.length <= 0)
        || (src.index > src.length) || (dst.index > dst.length)
        || (src.index + src.length > src.array.length)
        || (dst.index + dst.length > dst.array.length))
      return false;

    if (src.array == dst.array)
      return false;

    final int count = src.length;

    if ((count > src.length - src.index) || (count > dst.length - dst.index))
      return false;

    if (count > maxBlockSize())
      return false;

    if (dst.index + count > dst.array.length)
      return false;

    if (count < 2) {
      dst.array[dst.index++] = src.array[src.index++];
      return true;
    }

    final byte[] input = src.array;
    final byte[] output = dst.array;
    final int srcIdx = src.index;
    final int dstIdx = dst.index;

    // Lazy dynamic memory allocation
    if (this.buffer1.length < count)
      this.buffer1 = new int[count];

    // Aliasing
    final int[] buckets_ = this.buckets;
    final int[] lf = this.buffer1;

    // Initialize histogram
    for (int i = 0; i < 256; i++)
      buckets_[i] = 0;

    for (int i = 0; i < count; i++)
      buckets_[input[srcIdx + i] & 0xFF]++;

    // Histogram
    for (int i = 0, sum = 0; i < 256; i++) {
      sum += buckets_[i];
      buckets_[i] = sum - buckets_[i];
    }

    if (count <= MAX_PACKED_INWORD) {
      // <= 8 MiB: pack (next << 8) | src[p] with bit 31 as visited flag
      // to avoid a second random read (src[p]) per byte.
      for (int i = 0; i < count; i++) {
        final int b = input[srcIdx + i] & 0xFF;
        lf[i] = (buckets_[b]++ << 8) | b;
      }

      for (int i = 0, j = dstIdx + count - 1; j >= dstIdx; i++) {
        if (lf[i] < 0)
          continue;

        int p = i;

        do {
          final int v = lf[p];
          lf[p] = v | 0x80000000;
          output[j--] = (byte) v;
          p = v >>> 8;
        } while (lf[p] >= 0);
      }
    } else if (count <= MAX_PACKED_BITSET) {
      // <= 16 MiB: pack (next << 8) | src[p] and keep visited flags in a
      // compact bitset so the 32-64 MiB table stays read-only during chase.
      final int nWords = (count + 63) >>> 6;

      if (this.visited.length < nWords)
        this.visited = new long[nWords];

      final long[] vis = this.visited;
      java.util.Arrays.fill(vis, 0, nWords, 0L);

      for (int i = 0; i < count; i++) {
        final int b = input[srcIdx + i] & 0xFF;
        lf[i] = (buckets_[b]++ << 8) | b;
      }

      for (int i = 0, j = dstIdx + count - 1; j >= dstIdx; i++) {
        if (((vis[i >>> 6] >>> (i & 63)) & 1L) != 0L)
          continue;

        int p = i;

        do {
          vis[p >>> 6] |= (1L << (p & 63));
          final int v = lf[p];
          output[j--] = (byte) v;
          p = v >>> 8;
        } while (((vis[p >>> 6] >>> (p & 63)) & 1L) == 0L);
      }
    } else {
      // > 16 MiB: fall back to unpacked LF indices with -1 as visited marker.
      for (int i = 0; i < count; i++)
        lf[i] = buckets_[input[srcIdx + i] & 0xFF]++;

      for (int i = 0, j = dstIdx + count - 1; j >= dstIdx; i++) {
        if (lf[i] < 0)
          continue;

        int p = i;

        do {
          output[j] = input[srcIdx + p];
          j--;
          final int t = lf[p];
          lf[p] = -1;
          p = t;
        } while (lf[p] >= 0);
      }
    }

    src.index += count;
    dst.index += count;
    return true;
  }

  /**
   * Returns the maximum block size for the BWTS.
   *
   * @return the maximum block size
   */
  public static int maxBlockSize() {
    return MAX_BLOCK_SIZE;
  }

  /**
   * Returns the maximum size required for the encoding output buffer.
   *
   * @param srcLength the source length
   * @return the maximum encoded length
   */
  @Override
  public int getMaxEncodedLength(int srcLength) {
    return srcLength;
  }
}
