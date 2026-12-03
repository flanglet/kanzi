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
import io.github.flanglet.kanzi.BitStreamException;
import io.github.flanglet.kanzi.EntropyDecoder;
import io.github.flanglet.kanzi.InputBitStream;
import io.github.flanglet.kanzi.Memory;

/**
 * Implementation of an Asymmetric Numeral System decoder.
 * <p>
 * See "Asymmetric Numeral System" by Jarek Duda at http://arxiv.org/abs/0902.0271 Some code has
 * been ported from https://github.com/rygorous/ryg_rans For an alternate C implementation example,
 * see https://github.com/Cyan4973/FiniteStateEntropy
 */
public class ANSRangeDecoder implements EntropyDecoder {
  private static final int ANS_TOP = 1 << 15; // max possible for ANS_TOP=1<23
  private static final int DEFAULT_ANS0_CHUNK_SIZE = 16384;
  private static final int DEFAULT_LOG_RANGE = 12;
  private static final int MIN_CHUNK_SIZE = 1024;
  private static final int MAX_CHUNK_SIZE = 1 << 27; // 8*MAX_CHUNK_SIZE must not overflow
  private static final int ANS_DECODE_CHECK_INTERVAL = 128;
  private static final int ANS_PACKED_MIN_CHUNK_SIZE = 1 << 20;
  private static final int ANS_PAYLOAD_GUARD = 2 * ANS_DECODE_CHECK_INTERVAL + 2;

  private final InputBitStream bitstream;
  private final int[][] freqs;
  private final byte[][] f2s; // mapping frequency -> symbol
  private final Symbol[][] symbols;
  private final boolean[] emptyContexts;
  private int[] packed;
  private boolean[] packedEmptyContexts;
  private boolean usePackedOrder1;
  private byte[] buffer;
  private final int chunkSize;
  private final int order;
  private int logRange;
  private int bsVersion;

  /**
   * Creates a new ANSRangeDecoder with a default order of 0 and default chunk size.
   *
   * @param bs The InputBitStream to read compressed data from.
   */
  public ANSRangeDecoder(InputBitStream bs) {
    this(bs, 0, DEFAULT_ANS0_CHUNK_SIZE);
  }

  /**
   * Creates a new ANSRangeDecoder with the specified order and default chunk size.
   *
   * @param bs The InputBitStream to read compressed data from.
   * @param order The order of the ANS model (0 or 1).
   */
  public ANSRangeDecoder(InputBitStream bs, int order) {
    this(bs, order, DEFAULT_ANS0_CHUNK_SIZE);
  }

  /**
   * Creates a new ANSRangeDecoder with the specified order and chunk size.
   *
   * @param bs The InputBitStream to read compressed data from.
   * @param order The order of the ANS model (0 or 1).
   * @param chunkSize The size of data chunks to process.
   */
  // The chunk size indicates how many bytes are encoded (per block) before
  // resetting the frequency stats.
  public ANSRangeDecoder(InputBitStream bs, int order, int chunkSize) {
    if (bs == null)
      throw new NullPointerException("ANS Codec: Invalid null bitstream parameter");

    if ((order != 0) && (order != 1))
      throw new IllegalArgumentException("ANS Codec: The order must be 0 or 1");

    if (chunkSize < MIN_CHUNK_SIZE)
      throw new IllegalArgumentException(
          "ANS Codec: The chunk size must be at least " + MIN_CHUNK_SIZE);

    if (chunkSize > MAX_CHUNK_SIZE)
      throw new IllegalArgumentException(
          "ANS Codec: The chunk size must be at most " + MAX_CHUNK_SIZE);

    this.bitstream = bs;
    this.chunkSize = (int) Math.min(((long) chunkSize) << (8 * order), MAX_CHUNK_SIZE);
    this.order = order;
    final int dim = 255 * order + 1;
    this.freqs = new int[dim][256];
    this.f2s = new byte[dim][256];
    this.symbols = new Symbol[dim][256];
    this.emptyContexts = new boolean[dim];
    this.buffer = new byte[0];
    this.logRange = DEFAULT_LOG_RANGE;
    this.bsVersion = 4; // old encoding

    for (int i = 0; i < dim; i++) {
      this.freqs[i] = new int[256];
      this.f2s[i] = new byte[0];
      this.symbols[i] = new Symbol[256];
    }
  }

  /**
   * Creates a new ANSRangeDecoder with the specified context and order.
   *
   * @param bs The InputBitStream to read compressed data from.
   * @param ctx A map containing context information for the decoder.
   * @param order The order of the ANS model (0 or 1).
   */
  public ANSRangeDecoder(InputBitStream bs, Map<String, Object> ctx, int order) {
    if (bs == null)
      throw new NullPointerException("ANS Codec: Invalid null bitstream parameter");

    if ((order != 0) && (order != 1))
      throw new IllegalArgumentException("ANS Codec: The order must be 0 or 1");

    this.bitstream = bs;
    this.bsVersion = (ctx == null) ? 4 : (Integer) ctx.getOrDefault("bsVersion", 4);

    // Value for chunk size prior to bitstream version 4
    final int ckSize = (this.bsVersion < 4) ? 32768 : DEFAULT_ANS0_CHUNK_SIZE;
    this.chunkSize = (int) Math.min(((long) ckSize) << (8 * order), MAX_CHUNK_SIZE);
    this.order = order;
    final int dim = 255 * order + 1;
    this.freqs = new int[dim][256];
    this.f2s = new byte[dim][256];
    this.symbols = new Symbol[dim][256];
    this.emptyContexts = new boolean[dim];
    this.buffer = new byte[0];
    this.logRange = DEFAULT_LOG_RANGE;

    for (int i = 0; i < dim; i++) {
      this.freqs[i] = new int[256];
      this.f2s[i] = new byte[0];
      this.symbols[i] = new Symbol[256];
    }
  }

  /**
   * Creates a new ANSRangeDecoder with the specified context, order, and chunk size.
   *
   * @param bs The InputBitStream to read compressed data from.
   * @param ctx A map containing context information for the decoder.
   * @param order The order of the ANS model (0 or 1).
   * @param chunkSize The size of data chunks to process.
   */
  public ANSRangeDecoder(InputBitStream bs, Map<String, Object> ctx, int order, int chunkSize) {
    if (bs == null)
      throw new NullPointerException("ANS Codec: Invalid null bitstream parameter");

    if ((order != 0) && (order != 1))
      throw new IllegalArgumentException("ANS Codec: The order must be 0 or 1");

    this.bsVersion = (ctx == null) ? 4 : (Integer) ctx.getOrDefault("bsVersion", 4);
    this.bitstream = bs;
    this.chunkSize = (int) Math.min(((long) chunkSize) << (8 * order), MAX_CHUNK_SIZE);
    this.order = order;
    final int dim = 255 * order + 1;
    this.freqs = new int[dim][256];
    this.f2s = new byte[dim][256];
    this.symbols = new Symbol[dim][256];
    this.emptyContexts = new boolean[dim];
    this.buffer = new byte[0];
    this.logRange = DEFAULT_LOG_RANGE;

    for (int i = 0; i < dim; i++) {
      this.freqs[i] = new int[256];
      this.f2s[i] = new byte[0];
      this.symbols[i] = new Symbol[256];
    }
  }

  /**
   * Decodes a block of data.
   *
   * @param block The byte array to decode into.
   * @param blkptr The starting position in the block.
   * @param count The number of bytes to decode.
   * @return The number of bytes decoded.
   */
  @Override
  public int decode(byte[] block, int blkptr, int count) {
    if ((block == null) || (blkptr + count > block.length) || (blkptr < 0) || (count < 0))
      return -1;

    if (count <= 32) {
      this.bitstream.readBits(block, blkptr, 8 * count);
      return count;
    }

    final int end = blkptr + count;
    int sizeChunk = this.chunkSize;
    int startChunk = blkptr;
    final int endk = 255 * this.order + 1;

    for (int k = 0; k < endk; k++) {
      Symbol[] syms = this.symbols[k];

      for (int i = 0; i < 256; i++)
        syms[i] = new Symbol();
    }

    Arrays.fill(this.emptyContexts, false);
    final int[] alphabet = new int[256];

    while (startChunk < end) {
      final int endChunk = Math.min(startChunk + sizeChunk, end);
      this.usePackedOrder1 = (this.order == 1) && (endChunk - startChunk >= ANS_PACKED_MIN_CHUNK_SIZE);
      final int alphabetSize = this.decodeHeader(this.freqs, alphabet);

      if (alphabetSize == 0)
        return startChunk - blkptr;

      if ((this.order == 0) && (alphabetSize == 1)) {
        // Shortcut for chunks with only one symbol
        for (int i = startChunk; i < endChunk; i++)
          block[i] = (byte) alphabet[0];
      } else {
        if (this.bsVersion == 1) {
          this.decodeChunkV1(block, startChunk, endChunk);
        } else {
          if (this.decodeChunkV2(block, startChunk, endChunk) == false)
            return -1;
        }
      }

      startChunk = endChunk;
    }

    return count;
  }

  /**
   * Decodes a chunk of data using version 1 of the ANS decoding algorithm.
   *
   * @param block The byte array to decode into.
   * @param start The starting position in the block.
   * @param end The ending position in the block.
   */
  protected void decodeChunkV1(byte[] block, final int start, final int end) {
    // Read chunk size
    final int sz = EntropyUtils.readVarInt(this.bitstream) & (MAX_CHUNK_SIZE - 1);

    // Read initial ANS state
    int st0 = (int) this.bitstream.readBits(32);
    int st1 = (this.order == 0) ? (int) this.bitstream.readBits(32) : 0;

    if (sz != 0) {
      // Add some padding
      if (this.buffer.length < sz)
        this.buffer = new byte[sz + (sz >> 3)];

      this.bitstream.readBits(this.buffer, 0, 8 * sz);
    }

    int n = 0;
    final int mask = (1 << this.logRange) - 1;

    if (this.order == 0) {
      final byte[] freq2sym = this.f2s[0];
      final Symbol[] symb = this.symbols[0];
      final int end2 = (end & -2) - 1;

      for (int i = start; i < end2; i += 2) {
        final byte cur1 = freq2sym[st1 & mask];
        block[i] = cur1;
        final byte cur0 = freq2sym[st0 & mask];
        block[i + 1] = cur0;
        final Symbol sym1 = symb[cur1 & 0xFF];
        final Symbol sym0 = symb[cur0 & 0xFF];

        // Compute next ANS state
        // D(x) = (s, q_s (x/M) + mod(x,M) - b_s) where s is such b_s <= x mod M <
        // b_{s+1}
        st1 = sym1.freq * (st1 >>> this.logRange) + (st1 & mask) - sym1.cumFreq;
        st0 = sym0.freq * (st0 >>> this.logRange) + (st0 & mask) - sym0.cumFreq;

        // Normalize
        while (st1 < ANS_TOP) {
          st1 = (st1 << 8) | (this.buffer[n] & 0xFF);
          st1 = (st1 << 8) | (this.buffer[n + 1] & 0xFF);
          n += 2;
        }

        while (st0 < ANS_TOP) {
          st0 = (st0 << 8) | (this.buffer[n] & 0xFF);
          st0 = (st0 << 8) | (this.buffer[n + 1] & 0xFF);
          n += 2;
        }
      }

      if ((end & 1) != 0)
        block[end - 1] = this.buffer[sz - 1];
    } else {
      int prv = 0;

      for (int i = start; i < end; i++) {
        final int cur = this.f2s[prv][st0 & mask] & 0xFF;
        block[i] = (byte) cur;
        final Symbol sym = this.symbols[prv][cur];

        // Compute next ANS state
        // D(x) = (s, q_s (x/M) + mod(x,M) - b_s) where s is such b_s <= x mod M <
        // b_{s+1}
        st0 = sym.freq * (st0 >>> this.logRange) + (st0 & mask) - sym.cumFreq;

        // Normalize
        while (st0 < ANS_TOP) {
          st0 = (st0 << 8) | (this.buffer[n] & 0xFF);
          st0 = (st0 << 8) | (this.buffer[n + 1] & 0xFF);
          n += 2;
        }

        prv = cur;
      }
    }
  }

  /**
   * Decodes a symbol from the ANS state and normalizes the state.
   *
   * @param idx An array containing the current index in the buffer.
   * @param st The current ANS state.
   * @param sym The symbol to decode.
   * @param mask The mask for the log range.
   * @return The new ANS state after decoding and normalization.
   */
  private int decodeSymbol(int[] idx, int st, Symbol sym, final int mask) {
    // Compute next ANS state
    // D(x) = (s, q_s (x/M) + mod(x,M) - b_s) where s is such b_s <= x mod M <
    // b_{s+1}
    st = sym.freq * (st >>> this.logRange) + (st & mask) - sym.cumFreq;

    // Normalize
    if (st < ANS_TOP) {
      st = (st << 8) | (this.buffer[idx[0]] & 0xFF);
      st = (st << 8) | (this.buffer[idx[0] + 1] & 0xFF);
      idx[0] += 2;
    }

    return st;
  }

  private int decodeSymbol11(int[] idx, int st, Symbol sym) {
    st = sym.freq * (st >>> 11) + (st & 2047) - sym.cumFreq;

    if (st < ANS_TOP) {
      final int pos = idx[0];
      st = (st << 16) | ((this.buffer[pos] & 0xFF) << 8) | (this.buffer[pos + 1] & 0xFF);
      idx[0] = pos + 2;
    }

    return st;
  }

  private int decodeSymbolUnbranched(int[] idx, int st, Symbol sym, final int mask) {
    // Compute next ANS state
    // D(x) = (s, q_s (x/M) + mod(x,M) - b_s) where s is such b_s <= x mod M < b_{s+1}
    st = sym.freq * (st >>> this.logRange) + (st & mask) - sym.cumFreq;

    // Speculatively read two guarded bytes and select them only when needed.
    final int x = (st < ANS_TOP) ? -1 : 0;
    final int val = ((this.buffer[idx[0]] & 0xFF) << 8) | (this.buffer[idx[0] + 1] & 0xFF);
    st = (st << (x & 16)) | (x & val);
    idx[0] -= x + x;
    return st;
  }

  // Decode with the order-0 table entry: symbol[8], frequency[12], and offset[12].
  private int decodeSymbolPacked(int[] idx, int st, int entry) {
    final int freq = (entry >>> 12) & 4095;
    final int offset = entry & 4095;
    st = freq * (st >>> 12) + offset;
    final int x = (st < ANS_TOP) ? -1 : 0;
    final int val = ((this.buffer[idx[0]] & 0xFF) << 8) | (this.buffer[idx[0] + 1] & 0xFF);
    st = (st << (x & 16)) | (x & val);
    idx[0] -= x + x;
    return st;
  }

  /**
   * Decodes a chunk of data using version 2 of the ANS decoding algorithm.
   *
   * @param block The byte array to decode into.
   * @param start The starting position in the block.
   * @param end The ending position in the block.
   * @return true if successful
   */
  protected boolean decodeChunkV2(byte[] block, final int start, final int end) {
    // Read chunk size
    final int sz = EntropyUtils.readVarInt(this.bitstream);

    if ((sz < 0) || (sz >= MAX_CHUNK_SIZE))
      return false;

    // Read initial ANS states
    int st0 = (int) this.bitstream.readBits(32);
    int st1 = (int) this.bitstream.readBits(32);
    int st2 = (int) this.bitstream.readBits(32);
    int st3 = (int) this.bitstream.readBits(32);

    if (start == end)
      return true;

    final int size = Math.min(this.chunkSize, end - start);
    final int extra = Math.max(size >> 3, Math.min(size, 1 << 16));
    final int minBufSize = size + extra + ANS_PAYLOAD_GUARD;

    if (this.buffer.length < minBufSize)
      this.buffer = new byte[minBufSize];

    if (sz > this.buffer.length - ANS_PAYLOAD_GUARD)
      return false;

    // Keep a small, zeroed guard after the declared payload. The hot symbol
    // loop validates payload consumption only at batched boundaries.
    this.bitstream.readBits(this.buffer, 0, 8 * sz);
    Arrays.fill(this.buffer, sz, sz + ANS_PAYLOAD_GUARD, (byte) 0);

    int n = 0;
    final int mask = (1 << this.logRange) - 1;
    final int end4 = start + ((end - start) & -4);
    final int[] idx = new int[] {n};

    if (this.order == 0) {
      if (this.logRange == 12) {
        final int[] packed = this.packed;

        for (int batch = start; batch < end4; batch += ANS_DECODE_CHECK_INTERVAL) {
          final int endBatch = Math.min(batch + ANS_DECODE_CHECK_INTERVAL, end4);

          for (int i = batch; i < endBatch; i += 4) {
            final int entry3 = packed[st3 & mask];
            block[i] = (byte) (entry3 >>> 24);
            st3 = decodeSymbolPacked(idx, st3, entry3);
            final int entry2 = packed[st2 & mask];
            block[i + 1] = (byte) (entry2 >>> 24);
            st2 = decodeSymbolPacked(idx, st2, entry2);
            final int entry1 = packed[st1 & mask];
            block[i + 2] = (byte) (entry1 >>> 24);
            st1 = decodeSymbolPacked(idx, st1, entry1);
            final int entry0 = packed[st0 & mask];
            block[i + 3] = (byte) (entry0 >>> 24);
            st0 = decodeSymbolPacked(idx, st0, entry0);
          }

          if (idx[0] > sz)
            return false;
        }
      } else {
        final byte[] freq2sym = this.f2s[0];
        final Symbol[] symb = this.symbols[0];

        for (int batch = start; batch < end4; batch += ANS_DECODE_CHECK_INTERVAL) {
          final int endBatch = Math.min(batch + ANS_DECODE_CHECK_INTERVAL, end4);

          for (int i = batch; i < endBatch; i += 4) {
            final int cur3 = freq2sym[st3 & mask] & 0xFF;
            block[i] = (byte) cur3;
            st3 = decodeSymbolUnbranched(idx, st3, symb[cur3], mask);
            final int cur2 = freq2sym[st2 & mask] & 0xFF;
            block[i + 1] = (byte) cur2;
            st2 = decodeSymbolUnbranched(idx, st2, symb[cur2], mask);
            final int cur1 = freq2sym[st1 & mask] & 0xFF;
            block[i + 2] = (byte) cur1;
            st1 = decodeSymbolUnbranched(idx, st1, symb[cur1], mask);
            final int cur0 = freq2sym[st0 & mask] & 0xFF;
            block[i + 3] = (byte) cur0;
            st0 = decodeSymbolUnbranched(idx, st0, symb[cur0], mask);
          }

          if (idx[0] > sz)
            return false;
        }
      }
    } else {
      final int quarter = (end4 - start) >> 2;
      int i0 = start;
      int i1 = start + 1 * quarter;
      int i2 = start + 2 * quarter;
      int i3 = start + 3 * quarter;
      int prv0 = 0, prv1 = 0, prv2 = 0, prv3 = 0;

      for (int batch = 0; batch < quarter; batch += ANS_DECODE_CHECK_INTERVAL >> 2) {
        final int endBatch = Math.min(batch + (ANS_DECODE_CHECK_INTERVAL >> 2), quarter);

        if ((this.logRange == 11) && this.usePackedOrder1) {
          final int[] packed = this.packed;
          final byte[] buffer = this.buffer;
          int pos = idx[0];

          for (; i0 < start + endBatch; i0++, i1++, i2++, i3++) {
            final int e3 = packed[(prv3 << 11) + (st3 & 2047)];
            final int e2 = packed[(prv2 << 11) + (st2 & 2047)];
            final int e1 = packed[(prv1 << 11) + (st1 & 2047)];
            final int e0 = packed[(prv0 << 11) + (st0 & 2047)];
            st3 = (e3 >>> 19) * (st3 >>> 11) + (e3 & 2047);
            st2 = (e2 >>> 19) * (st2 >>> 11) + (e2 & 2047);
            st1 = (e1 >>> 19) * (st1 >>> 11) + (e1 & 2047);
            st0 = (e0 >>> 19) * (st0 >>> 11) + (e0 & 2047);

            if (st3 < ANS_TOP) {
              st3 = (st3 << 16) | Memory.BigEndian.readInt16(buffer, pos);
              pos += 2;
            }

            if (st2 < ANS_TOP) {
              st2 = (st2 << 16) | Memory.BigEndian.readInt16(buffer, pos);
              pos += 2;
            }

            if (st1 < ANS_TOP) {
              st1 = (st1 << 16) | Memory.BigEndian.readInt16(buffer, pos);
              pos += 2;
            }

            if (st0 < ANS_TOP) {
              st0 = (st0 << 16) | Memory.BigEndian.readInt16(buffer, pos);
              pos += 2;
            }

            prv3 = (e3 >>> 11) & 0xFF;
            block[i3] = (byte) prv3;
            prv2 = (e2 >>> 11) & 0xFF;
            block[i2] = (byte) prv2;
            prv1 = (e1 >>> 11) & 0xFF;
            block[i1] = (byte) prv1;
            prv0 = (e0 >>> 11) & 0xFF;
            block[i0] = (byte) prv0;
          }

          idx[0] = pos;
        } else if (this.logRange == 11) {
          for (; i0 < start + endBatch; i0++, i1++, i2++, i3++) {
            final int cur3 = this.f2s[prv3][st3 & 2047] & 0xFF;
            block[i3] = (byte) cur3;
            st3 = decodeSymbol11(idx, st3, this.symbols[prv3][cur3]);
            final int cur2 = this.f2s[prv2][st2 & 2047] & 0xFF;
            block[i2] = (byte) cur2;
            st2 = decodeSymbol11(idx, st2, this.symbols[prv2][cur2]);
            final int cur1 = this.f2s[prv1][st1 & 2047] & 0xFF;
            block[i1] = (byte) cur1;
            st1 = decodeSymbol11(idx, st1, this.symbols[prv1][cur1]);
            final int cur0 = this.f2s[prv0][st0 & 2047] & 0xFF;
            block[i0] = (byte) cur0;
            st0 = decodeSymbol11(idx, st0, this.symbols[prv0][cur0]);
            prv3 = cur3;
            prv2 = cur2;
            prv1 = cur1;
            prv0 = cur0;
          }
        } else {
          for (; i0 < start + endBatch; i0++, i1++, i2++, i3++) {
            final int cur3 = this.f2s[prv3][st3 & mask] & 0xFF;
            block[i3] = (byte) cur3;
            st3 = decodeSymbol(idx, st3, this.symbols[prv3][cur3], mask);
            final int cur2 = this.f2s[prv2][st2 & mask] & 0xFF;
            block[i2] = (byte) cur2;
            st2 = decodeSymbol(idx, st2, this.symbols[prv2][cur2], mask);
            final int cur1 = this.f2s[prv1][st1 & mask] & 0xFF;
            block[i1] = (byte) cur1;
            st1 = decodeSymbol(idx, st1, this.symbols[prv1][cur1], mask);
            final int cur0 = this.f2s[prv0][st0 & mask] & 0xFF;
            block[i0] = (byte) cur0;
            st0 = decodeSymbol(idx, st0, this.symbols[prv0][cur0], mask);
            prv3 = cur3;
            prv2 = cur2;
            prv1 = cur1;
            prv0 = cur0;
          }
        }

        if (idx[0] > sz)
          return false;
      }
    }

    final int tail = end - end4;

    if (sz - idx[0] < tail)
      return false;

    n = idx[0];

    for (int i = end4; i < end; i++)
      block[i] = this.buffer[n++];

    return n == sz;
  }

  /**
   * Decodes the header of the ANS compressed stream, including the log range, alphabet, and
   * frequencies.
   *
   * @param frequencies A 2D array to store the decoded frequencies for each context and symbol.
   * @param alphabet An array to store the decoded alphabet.
   * @return The total size of the alphabet across all contexts.
   * @throws BitStreamException If an invalid bitstream is encountered (e.g., incorrect range,
   *         frequency, or alphabet size).
   */
  protected int decodeHeader(int[][] frequencies, int[] alphabet) {
    final int logRange = (int) (8 + this.bitstream.readBits(3));

    if ((this.order == 1) && (logRange != this.logRange))
      Arrays.fill(this.emptyContexts, false);

    this.logRange = logRange;

    if ((this.logRange < 8) || (this.logRange > 15))
      throw new BitStreamException(
          "Invalid bitstream: range = " + this.logRange + " (must be in [8..15])",
          BitStreamException.INVALID_STREAM);

    int res = 0;
    final int dim = 255 * this.order + 1;
    final int scale = 1 << this.logRange;
    final boolean packed = (this.bsVersion != 1) && (((this.order == 0) && (this.logRange == 12))
        || (this.usePackedOrder1 && (this.logRange == 11)));

    if (packed && (this.packed == null)) {
      this.packed = new int[dim * scale];

      if (this.order == 1)
        this.packedEmptyContexts = new boolean[dim];
    }

    for (int k = 0; k < dim; k++) {
      int alphabetSize = EntropyUtils.decodeAlphabet(this.bitstream, alphabet);

      if (alphabetSize == 0) {
        if ((this.order == 1) && (k == 0))
          throw new BitStreamException("Invalid bitstream: missing ANS1 context 0",
              BitStreamException.INVALID_STREAM);

        // Empty ANS1 alphabets implicitly model the singleton {0}.
        if (packed && (this.order == 1)) {
          if (!this.packedEmptyContexts[k]) {
            final int base = k * scale;
            final int entry = (scale - 1) << 19;

            for (int j = 0; j < scale; j++)
              this.packed[base + j] = entry + j;

            this.packedEmptyContexts[k] = true;
          }
        } else if ((this.order == 1) && !this.emptyContexts[k]) {
          if (this.f2s[k].length < scale)
            this.f2s[k] = new byte[scale];

          Arrays.fill(this.f2s[k], 0, scale, (byte) 0);
          this.symbols[k][0].reset(0, scale, this.logRange);
          this.emptyContexts[k] = true;
        }

        continue;
      }

      int llr = 3;

      while (1 << llr <= this.logRange)
        llr++;

      final int[] f = frequencies[k];

      if ((packed == false) && (this.f2s[k].length < scale))
        this.f2s[k] = new byte[scale];

      final int chkSize = (alphabetSize >= 64) ? 8 : 6;
      int sum = 0;

      // Decode all frequencies (but the first one) by chunks
      for (int i = 1; i < alphabetSize; i += chkSize) {
        // Read frequencies size for current chunk
        final int logMax = (int) this.bitstream.readBits(llr);

        if (1 << logMax > scale) {
          throw new BitStreamException(
              "Invalid bitstream: incorrect frequency size " + logMax + " in ANS range decoder",
              BitStreamException.INVALID_STREAM);
        }

        final int endj = (i + chkSize < alphabetSize) ? i + chkSize : alphabetSize;

        // Read frequencies
        for (int j = i; j < endj; j++) {
          final int freq = (logMax == 0) ? 1 : (int) (1 + this.bitstream.readBits(logMax));

          if ((freq <= 0) || (freq >= scale)) {
            throw new BitStreamException("Invalid bitstream: incorrect frequency " + freq
                + " for symbol '" + alphabet[j] + "' in ANS range decoder",
                BitStreamException.INVALID_STREAM);
          }

          f[alphabet[j]] = freq;
          sum += freq;
        }
      }

      // Infer first frequency
      if (scale <= sum) {
        throw new BitStreamException("Invalid bitstream: ANS frequency sum " + sum
            + " must be less than scale " + scale + " in context " + k,
            BitStreamException.INVALID_STREAM);
      }

      f[alphabet[0]] = scale - sum;
      sum = 0;
      final Symbol[] symb = this.symbols[k];
      final byte[] freq2sym = this.f2s[k];

      // Only frequencies just read from this header are needed.
      for (int i = 0; i < alphabetSize; i++) {
        final int symbol = alphabet[i];
        final int freqSym = f[symbol];

        if (packed) {
          final int freq = Math.min(freqSym, scale - 1);
          // ANS0 packs symbol, frequency, offset. ANS1 packs frequency, symbol, offset.
          final int entry = (this.order == 0) ? (symbol << 24) | (freq << 12)
              : (freq << 19) | (symbol << 11);
          final int base = k * scale + sum;

          for (int j = 0; j < freqSym; j++)
            this.packed[base + j] = entry + j;
        } else {
          Arrays.fill(freq2sym, sum, sum + freqSym, (byte) symbol);
          symb[symbol].reset(sum, freqSym, this.logRange);
        }

        sum += freqSym;
      }

      if (packed && (this.order == 1))
        this.packedEmptyContexts[k] = false;
      else if (!packed)
        this.emptyContexts[k] = false;

      res += alphabetSize;
    }

    return res;
  }

  /**
   * Returns the InputBitStream used by this decoder.
   *
   * @return The InputBitStream.
   */
  @Override
  public InputBitStream getBitStream() {
    return this.bitstream;
  }

  /**
   * Disposes of any resources used by the decoder.
   */
  @Override
  public void dispose() {}

  /**
   * Represents a symbol with its cumulative frequency and frequency.
   */
  static class Symbol {
    int cumFreq;
    int freq;

    /**
     * Resets the symbol's cumulative frequency and frequency.
     *
     * @param cumFreq The cumulative frequency.
     * @param freq The frequency.
     * @param logRange The log range.
     */
    public void reset(int cumFreq, int freq, int logRange) {
      this.cumFreq = cumFreq;
      this.freq = (freq >= 1 << logRange) ? (1 << logRange) - 1 : freq; // Mirror encoder
    }
  }
}
