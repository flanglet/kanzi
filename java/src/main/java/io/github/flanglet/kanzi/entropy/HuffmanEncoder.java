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
import io.github.flanglet.kanzi.OutputBitStream;
import io.github.flanglet.kanzi.BitStreamException;
import io.github.flanglet.kanzi.EntropyEncoder;
import io.github.flanglet.kanzi.Error;
import io.github.flanglet.kanzi.Global;
import io.github.flanglet.kanzi.Memory.BigEndian;

/**
 * <p>
 * Implementation of a static Huffman encoder. This class encodes symbols into a bitstream using
 * Huffman codes, which are variable-length codes optimized for symbol frequencies.
 * </p>
 *
 * <p>
 * The encoder uses an in-place generation of canonical codes rather than a traditional Huffman
 * tree, which can be more memory-efficient. It supports chunk-based encoding, where frequency
 * statistics are recomputed for each chunk of data.
 * </p>
 */
public class HuffmanEncoder implements EntropyEncoder {
  private final OutputBitStream bitstream;
  private final int[] alphabet;
  private final int[] codes;
  private final int chunkSize;
  private final int order;
  private byte[] buffer;
  private int[][] freqsOrder1;
  private short[] codesOrder1;

  /**
   * Creates a new {@code HuffmanEncoder} with the specified output bitstream and a default chunk
   * size.
   *
   * @param bitstream The {@link OutputBitStream} to write compressed data to.
   * @throws BitStreamException if an error occurs during bitstream operations.
   */
  public HuffmanEncoder(OutputBitStream bitstream) throws BitStreamException {
    this(bitstream, 0, HuffmanCommon.MAX_CHUNK_SIZE);
  }

  // The chunk size indicates how many bytes are encoded (per block) before
  // resetting the frequency stats.
  /**
   * Creates a new {@code HuffmanEncoder} with the specified output bitstream and chunk size.
   *
   * @param bitstream The {@link OutputBitStream} to write compressed data to.
   * @param chunkSize The size of data chunks to process.
   * @throws BitStreamException if an error occurs during bitstream operations.
   * @throws IllegalArgumentException if {@code chunkSize} is out of range.
   */
  public HuffmanEncoder(OutputBitStream bitstream, int chunkSize) throws BitStreamException {
    this(bitstream, 0, chunkSize);
  }

  /**
   * Creates a Huffman encoder with the specified order and base chunk size. Order 1 scales the
   * chunk size by 32, giving a default chunk size of 512 KiB.
   *
   * @param bitstream The {@link OutputBitStream} to write compressed data to.
   * @param order The model order, either 0 or 1.
   * @param chunkSize The base size of data chunks to process.
   * @throws BitStreamException if an error occurs during bitstream operations.
   * @throws IllegalArgumentException if {@code order} or {@code chunkSize} is out of range.
   */
  public HuffmanEncoder(OutputBitStream bitstream, int order, int chunkSize)
      throws BitStreamException {
    if (bitstream == null)
      throw new NullPointerException("Huffman codec: Invalid null bitstream parameter");

    if (chunkSize < HuffmanCommon.MIN_CHUNK_SIZE)
      throw new IllegalArgumentException(
          "Huffman codec: The chunk size must be at least " + HuffmanCommon.MIN_CHUNK_SIZE);

    if (chunkSize > HuffmanCommon.MAX_CHUNK_SIZE)
      throw new IllegalArgumentException(
          "Huffman codec: The chunk size must be at most " + HuffmanCommon.MAX_CHUNK_SIZE);

    if ((order != 0) && (order != 1))
      throw new IllegalArgumentException("Huffman codec: The order must be 0 or 1");

    this.bitstream = bitstream;
    this.buffer = new byte[0];
    this.codes = new int[256];
    this.alphabet = new int[256];
    this.order = order;
    this.chunkSize = chunkSize << (5 * order);

    // Default frequencies, sizes and codes
    for (int i = 0; i < 256; i++)
      this.codes[i] = i;
  }

  /**
   * Updates the frequencies of symbols and rebuilds the Huffman codes based on the new frequencies.
   *
   * @param freqs An array containing the frequencies of symbols.
   * @return The number of symbols in the alphabet.
   * @throws BitStreamException if an error occurs during bitstream operations or if code generation
   *         fails.
   */
  private int updateFrequencies(int[] freqs) throws BitStreamException {
    if ((freqs == null) || (freqs.length != 256))
      return -1;

    int count = 0;
    short[] sizes = new short[256];

    for (int i = 0; i < 256; i++) {
      this.codes[i] = 0;

      if (freqs[i] > 0)
        this.alphabet[count++] = i;
    }

    EntropyUtils.encodeAlphabet(this.bitstream, this.alphabet, count);

    if (count == 0)
      return 0;

    if (count == 1) {
      this.codes[this.alphabet[0]] = 1 << 24;
      sizes[this.alphabet[0]] = 1;
    } else {
      int[] ranks = new int[256];

      for (int i = 0; i < count; i++)
        ranks[i] = (freqs[this.alphabet[i]] << 8) | this.alphabet[i];

      int maxCodeLen = this.computeCodeLengths(sizes, ranks, count);

      if (maxCodeLen == 0)
        throw new BitStreamException("Could not generate Huffman codes: invalid code length 0",
            Error.ERR_PROCESS_BLOCK);

      if (maxCodeLen > HuffmanCommon.MAX_SYMBOL_SIZE_V4) {
        maxCodeLen = limitCodeLengths(freqs, sizes, ranks, count);
      }

      if (maxCodeLen > HuffmanCommon.MAX_SYMBOL_SIZE_V4) {
        // Unlikely branch when no codes could be found that fit within
        // MAX_SYMBOL_SIZE_V4 width
        int n = 0;

        for (int i = 0; i < count; i++) {
          this.codes[alphabet[i]] = n;
          sizes[alphabet[i]] = 8;
          n++;
        }
      } else {
        System.arraycopy(this.alphabet, 0, ranks, 0, count);
        HuffmanCommon.generateCanonicalCodes(sizes, this.codes, ranks, count,
            HuffmanCommon.MAX_SYMBOL_SIZE_V4);
      }
    }

    // Transmit code lengths only, frequencies and codes do not matter
    ExpGolombEncoder egenc = new ExpGolombEncoder(this.bitstream, true);
    short prevSize = 2;

    // Pack size and code (size <= MAX_SYMBOL_SIZE bits)
    // Unary encode the length differences
    for (int i = 0; i < count; i++) {
      final int s = this.alphabet[i];
      final short currSize = sizes[s];
      this.codes[s] |= (currSize << 24);
      egenc.encodeByte((byte) (currSize - prevSize));
      prevSize = currSize;
    }

    egenc.dispose();
    return count;
  }

  private static int limitCodeLengths(int[] freqs, short[] sizes, int[] ranks, int count) {
    final int maxLen = HuffmanCommon.MAX_SYMBOL_SIZE_V4;
    int kraftSum = 0;

    // Clamp lengths and sum Kraft weights in units of 2^-maxLen.
    for (int i = 0; i < count; i++) {
      final int s = ranks[i];
      sizes[s] = (short) Math.min(sizes[s], maxLen);
      kraftSum += 1 << (maxLen - sizes[s]);
    }

    int debt = kraftSum - (1 << maxLen);

    if (debt <= 0)
      return maxLen;

    // Repay the excess by lengthening the lowest-cost eligible symbol.
    while (debt > 0) {
      int bestSymbol = -1;
      int bestStep = 0;
      long bestCost = Long.MAX_VALUE;

      for (int i = 0; i < count; i++) {
        final int s = ranks[i];
        final int idx = maxLen - 1 - sizes[s];

        if (idx < 0)
          continue;

        final int step = 1 << idx;

        if (step > debt)
          break;

        final long cost = ((long) freqs[s] << (maxLen - 1)) >>> idx;

        if (cost < bestCost) {
          bestCost = cost;
          bestSymbol = s;
          bestStep = step;
        }
      }

      if (bestSymbol < 0) {
        for (int i = 0; i < count; i++) {
          final int s = ranks[i];

          if (sizes[s] < maxLen) {
            bestSymbol = s;
            bestStep = 1 << (maxLen - 1 - sizes[s]);
            break;
          }
        }
      }

      sizes[bestSymbol]++;
      debt -= bestStep;
    }

    // Use any remaining capacity to shorten the highest-frequency eligible symbol.
    int spare = -debt;

    while (spare > 0) {
      int bestSymbol = -1;
      int bestStep = 0;

      for (int i = count - 1; i >= 0; i--) {
        final int s = ranks[i];

        if (sizes[s] <= 1)
          continue;

        final int step = 1 << (maxLen - sizes[s]);

        if (step <= spare) {
          bestSymbol = s;
          bestStep = step;
          break;
        }
      }

      if (bestSymbol < 0)
        break;

      sizes[bestSymbol]--;
      spare -= bestStep;
    }

    return maxLen;
  }

  // Sort by increasing frequency, preserving the initial symbol order for ties.
  private static void sortRanks(int[] ranks, int count) {
    if (count < 24) {
      for (int i = 1; i < count; i++) {
        final int rank = ranks[i];
        int j = i;

        while ((j > 0) && (ranks[j - 1] > rank)) {
          ranks[j] = ranks[j - 1];
          j--;
        }

        ranks[j] = rank;
      }

      return;
    }

    final int[] low = new int[256];
    final int[] mid = new int[256];
    final int[] tmp = new int[count];
    int maxFreqBits = 0;

    for (int i = 0; i < count; i++) {
      final int freq = ranks[i] >>> 8;
      maxFreqBits |= freq;
      low[freq & 0xFF]++;
      mid[(freq >>> 8) & 0xFF]++;
    }

    int lowOffset = 0;
    int midOffset = 0;

    for (int i = 0; i < 256; i++) {
      final int n0 = low[i];
      final int n1 = mid[i];
      low[i] = lowOffset;
      mid[i] = midOffset;
      lowOffset += n0;
      midOffset += n1;
    }

    for (int i = 0; i < count; i++) {
      final int rank = ranks[i];
      tmp[low[(rank >>> 8) & 0xFF]++] = rank;
    }

    if (maxFreqBits < 256) {
      System.arraycopy(tmp, 0, ranks, 0, count);
      return;
    }

    for (int rank : tmp)
      ranks[mid[(rank >>> 16) & 0xFF]++] = rank;

    if (maxFreqBits < 65536)
      return;

    final int[] high = new int[16];

    for (int i = 0; i < count; i++)
      high[ranks[i] >>> 24]++;

    int offset = 0;

    for (int i = 0; i < high.length; i++) {
      final int n = high[i];
      high[i] = offset;
      offset += n;
    }

    for (int i = 0; i < count; i++) {
      final int rank = ranks[i];
      tmp[high[rank >>> 24]++] = rank;
    }

    System.arraycopy(tmp, 0, ranks, 0, count);
  }

  /**
   * Computes the code lengths for the Huffman codes based on symbol frequencies.
   *
   * @param sizes The array to store the computed code lengths.
   * @param ranks The array of symbols sorted by frequency (will be modified).
   * @param count The number of symbols in the alphabet.
   * @return The maximum code length, or 0 if an error occurs (e.g., zero frequency).
   * @see #computeInPlaceSizesPhase1(int[], int)
   * @see #computeInPlaceSizesPhase2(int[], int)
   */
  private int computeCodeLengths(short[] sizes, int[] ranks, int count) {
    sortRanks(ranks, count);

    if ((ranks[0] >>> 8) == 0)
      return 0;

    final int[] freqs = new int[count];

    for (int i = 0; i < count; i++) {
      freqs[i] = ranks[i] >>> 8;
      ranks[i] &= 0xFF;
    }

    // See [In-Place Calculation of Minimum-Redundancy Codes]
    // by Alistair Moffat & Jyrki Katajainen
    computeInPlaceSizesPhase1(freqs, count);
    final int maxCodeLen = computeInPlaceSizesPhase2(freqs, count);

    for (int i = 0; i < count; i++)
      sizes[ranks[i]] = (short) freqs[i];

    return maxCodeLen;
  }

  /**
   * First phase of the in-place calculation of minimum-redundancy codes. This method computes the
   * sums of frequencies for internal nodes.
   *
   * @param data An array containing frequencies (will be modified).
   * @param n The number of symbols.
   */
  static void computeInPlaceSizesPhase1(int[] data, int n) {
    for (int s = 0, r = 0, t = 0; t < n - 1; t++) {
      int sum = 0;

      for (int i = 0; i < 2; i++) {
        if ((s >= n) || ((r < t) && (data[r] < data[s]))) {
          sum += data[r];
          data[r] = t;
          r++;
          continue;
        }

        sum += data[s];

        if (s > t)
          data[s] = 0;

        s++;
      }

      data[t] = sum;
    }
  }

  /**
   * Second phase of the in-place calculation of minimum-redundancy codes. This method assigns code
   * lengths to symbols based on the results of phase 1.
   *
   * @param data An array containing intermediate results from phase 1 (will be modified).
   * @param n The number of symbols (must be at least 2).
   * @return The maximum code length generated.
   */
  static int computeInPlaceSizesPhase2(int[] data, int n) {
    if (n < 2)
      return 0;

    int levelTop = n - 2; // root
    int depth = 1;
    int i = n;
    int totalNodesAtLevel = 2;

    while (i > 0) {
      int k = levelTop;

      while ((k > 0) && (data[k - 1] >= levelTop))
        k--;

      final int internalNodesAtLevel = levelTop - k;
      final int leavesAtLevel = totalNodesAtLevel - internalNodesAtLevel;

      for (int j = 0; j < leavesAtLevel; j++)
        data[--i] = depth;

      totalNodesAtLevel = internalNodesAtLevel << 1;
      levelTop = k;
      depth++;
    }

    return depth - 1;
  }

  // Dynamically compute the frequencies for every chunk of data in the block
  @Override
  public int encode(byte[] block, int blkptr, int count) {
    if ((block == null) || (blkptr + count > block.length) || (blkptr < 0) || (count < 0))
      return -1;

    if (count == 0)
      return 0;

    if (this.order == 1)
      return encodeOrder1(block, blkptr, count);

    final int end = blkptr + count;
    int startChunk = blkptr;
    int minLenBuf = Math.max(Math.min(this.chunkSize + (this.chunkSize >> 3), 2 * count), 65536);

    if (this.buffer.length < minLenBuf)
      this.buffer = new byte[minLenBuf];

    int[] freqs = new int[256];

    while (startChunk < end) {
      // Update frequencies and rebuild Huffman codes
      final int sizeChunk = Math.min(this.chunkSize, end - startChunk);

      if (sizeChunk < 32) {
        // Special case for small chunks
        this.bitstream.writeBits(block, startChunk, 8 * sizeChunk);
      } else {
        final int endChunk = startChunk + sizeChunk;
        Global.computeHistogramOrder0(block, startChunk, endChunk, freqs, false);

        // Skip chunk if only one symbol
        if (updateFrequencies(freqs) > 1)
          encodeChunk(block, startChunk, sizeChunk);
      }

      startChunk += sizeChunk;
    }

    return count;
  }

  // count is at least 32
  private void encodeChunk(byte[] block, int blkptr, int count) {
    int[] nbBits = new int[] {0, 0, 0, 0};
    final int szFrag = count / 4;
    final int szFrag4 = szFrag & ~3;
    final int szBuf = this.buffer.length / 4;

    // Encode chunk
    for (int j = 0; j < 4; j++) {
      final int[] c = this.codes;
      int idx = j * szBuf;
      int bits = 0; // accumulated bits
      long state = 0;
      final int start = blkptr + j * szFrag;
      final int end4 = start + szFrag4;

      // Encode fragments sequentially
      for (int i = start; i < end4; i += 4) {
        int code;
        code = c[block[i] & 0xFF];
        final int codeLen0 = code >>> 24;
        state = (state << codeLen0) | (code & 0xFFFFFF);
        code = c[block[i + 1] & 0xFF];
        final int codeLen1 = code >>> 24;
        state = (state << codeLen1) | (code & 0xFFFFFF);
        code = c[block[i + 2] & 0xFF];
        final int codeLen2 = code >>> 24;
        state = (state << codeLen2) | (code & 0xFFFFFF);
        code = c[block[i + 3] & 0xFF];
        final int codeLen3 = code >>> 24;
        state = (state << codeLen3) | (code & 0xFFFFFF);
        bits += (codeLen0 + codeLen1 + codeLen2 + codeLen3);
        BigEndian.writeLong64(this.buffer, idx, state << (64 - bits)); // bits cannot be 0
        idx += (bits >> 3);
        bits &= 7;
      }

      final int end = start + szFrag;

      // Fragment last bytes
      for (int i = end4; i < end; i++) {
        final int code = c[block[i] & 0xFF];
        final int codeLen = code >>> 24;
        state = (state << codeLen) | (code & 0xFFFFFF);
        bits += codeLen;
      }

      nbBits[j] = ((idx - j * szBuf) * 8) + bits;

      while (bits >= 8) {
        bits -= 8;
        this.buffer[idx++] = (byte) (state >> bits);
      }

      if (bits > 0)
        this.buffer[idx++] = (byte) (state << (8 - bits));
    }

    // Write chunk size in bits
    EntropyUtils.writeVarInt(this.bitstream, nbBits[0]);
    EntropyUtils.writeVarInt(this.bitstream, nbBits[1]);
    EntropyUtils.writeVarInt(this.bitstream, nbBits[2]);
    EntropyUtils.writeVarInt(this.bitstream, nbBits[3]);

    // Write compressed data to bitstream
    this.bitstream.writeBits(this.buffer, 0 * szBuf, nbBits[0]);
    this.bitstream.writeBits(this.buffer, 1 * szBuf, nbBits[1]);
    this.bitstream.writeBits(this.buffer, 2 * szBuf, nbBits[2]);
    this.bitstream.writeBits(this.buffer, 3 * szBuf, nbBits[3]);

    // Chunk last bytes
    final int count4 = 4 * szFrag;

    for (int i = count4; i < count; i++)
      this.bitstream.writeBits(block[blkptr + i], 8);
  }

  // Encode four independent fragments, each with a previous-byte Huffman model.
  private int encodeOrder1(byte[] block, int blkptr, int count) {
    if (this.freqsOrder1 == null) {
      this.freqsOrder1 = new int[256][256];
      this.codesOrder1 = new short[256 * 256];
    }

    int startChunk = blkptr;
    final int end = blkptr + count;

    while (startChunk < end) {
      final int sizeChunk = Math.min(this.chunkSize, end - startChunk);

      if (sizeChunk < 32) {
        this.bitstream.writeBits(block, startChunk, 8 * sizeChunk);
        startChunk += sizeChunk;
        continue;
      }

      for (int i = 0; i < 256; i++)
        Arrays.fill(this.freqsOrder1[i], 0);

      final int fragSize = sizeChunk >>> 2;

      for (int j = 0; j < 4; j++) {
        final int start = startChunk + j * fragSize;
        Global.computeHistogramOrder1(block, start, start + fragSize, this.freqsOrder1, false);
      }

      for (int ctx = 0; ctx < 256; ctx++) {
        final int[] freqs = this.freqsOrder1[ctx];
        boolean hasSymbol = false;

        for (int f : freqs) {
          if (f != 0) {
            hasSymbol = true;
            break;
          }
        }

        if (!hasSymbol) {
          EntropyUtils.encodeAlphabet(this.bitstream, this.alphabet, 0);
          continue;
        }

        this.updateFrequencies(freqs);
        final int base = ctx << 8;

        for (int sym = 0; sym < 256; sym++) {
          final int code = this.codes[sym];
          this.codesOrder1[base | sym] = (short) (((code >>> 24) << 12) | (code & 0xFFF));
        }
      }

      // Give each fragment room for twelve bits per symbol and 64-bit stores.
      final int stride = ((fragSize * 12 + 7) >>> 3) + 8;
      final int minBufSize = 4 * stride;

      if (this.buffer.length < minBufSize)
        this.buffer = new byte[minBufSize];

      final int[] nbBits = new int[4];
      final long[] states = new long[4];
      final int[] pendingBits = new int[4];
      final int[] prevs = new int[4];
      final int[] positions = {0, stride, 2 * stride, 3 * stride};
      final int fragSize4 = fragSize & -4;

      for (int i = 0; i < fragSize4; i += 4) {
        for (int j = 0; j < 4; j++) {
          final int base = startChunk + j * fragSize + i;
          final int s0 = block[base] & 0xFF;
          final int s1 = block[base + 1] & 0xFF;
          final int s2 = block[base + 2] & 0xFF;
          final int s3 = block[base + 3] & 0xFF;
          final int c0 = this.codesOrder1[(prevs[j] << 8) | s0] & 0xFFFF;
          final int c1 = this.codesOrder1[(s0 << 8) | s1] & 0xFFFF;
          final int c2 = this.codesOrder1[(s1 << 8) | s2] & 0xFFFF;
          final int c3 = this.codesOrder1[(s2 << 8) | s3] & 0xFFFF;
          final int l0 = c0 >>> 12;
          final int l1 = c1 >>> 12;
          final int l2 = c2 >>> 12;
          final int l3 = c3 >>> 12;
          final int pack01 = ((c0 & 0xFFF) << l1) | (c1 & 0xFFF);
          final int pack23 = ((c2 & 0xFFF) << l3) | (c3 & 0xFFF);
          long state = (states[j] << (l0 + l1)) | pack01;
          state = (state << (l2 + l3)) | pack23;
          final int bits = pendingBits[j] + l0 + l1 + l2 + l3;
          BigEndian.writeLong64(this.buffer, positions[j], state << (64 - bits));
          positions[j] += bits >>> 3;
          pendingBits[j] = bits & 7;
          states[j] = state;
          prevs[j] = s3;
        }
      }

      for (int j = 0; j < 4; j++) {
        final int fragStart = startChunk + j * fragSize;
        int prev = prevs[j];
        int pos = positions[j];
        int bits = pendingBits[j];
        long state = states[j];

        for (int i = fragStart + fragSize4, limit = fragStart + fragSize; i < limit; i++) {
          final int val = block[i] & 0xFF;
          final int code = this.codesOrder1[(prev << 8) | val] & 0xFFFF;
          final int len = code >>> 12;
          state = (state << len) | (code & 0xFFF);
          bits += len;
          prev = val;
        }

        nbBits[j] = ((pos - j * stride) << 3) + bits;

        while (bits >= 8) {
          bits -= 8;
          this.buffer[pos++] = (byte) (state >>> bits);
        }

        if (bits > 0)
          this.buffer[pos] = (byte) (state << (8 - bits));
      }

      for (int j = 0; j < 4; j++)
        EntropyUtils.writeVarInt(this.bitstream, nbBits[j]);

      for (int j = 0; j < 4; j++)
        this.bitstream.writeBits(this.buffer, j * stride, nbBits[j]);

      final int count4 = 4 * fragSize;

      for (int i = count4; i < sizeChunk; i++)
        this.bitstream.writeBits(block[startChunk + i], 8);

      startChunk += sizeChunk;
    }

    return count;
  }

  /**
   * Returns the {@link OutputBitStream} used by this encoder.
   *
   * @return The {@link OutputBitStream}.
   */
  @Override
  public OutputBitStream getBitStream() {
    return this.bitstream;
  }

  /**
   * Disposes of any resources used by the encoder. This method currently does nothing as there are
   * no specific resources to release.
   */
  @Override
  public void dispose() {}
}
