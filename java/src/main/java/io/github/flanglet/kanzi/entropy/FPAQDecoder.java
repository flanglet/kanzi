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
import io.github.flanglet.kanzi.EntropyDecoder;
import io.github.flanglet.kanzi.InputBitStream;
import io.github.flanglet.kanzi.Memory;
import io.github.flanglet.kanzi.SliceByteArray;

/**
 * <p>
 * Implementation of an FPAQ decoder. This class is derived from fpaq0r by Matt Mahoney and
 * Alexander Ratushnyak, and is a simple (and fast) adaptive entropy bit coder.
 * </p>
 *
 * <p>
 * It uses a range coding approach where the current range is updated based on the predicted
 * probability of the next bit. The prediction is based on a context formed by previous bits.
 * </p>
 *
 * <p>
 * The decoding process involves reading bits from an {@link InputBitStream}, updating the range,
 * and normalizing the range by reading more bits when the range becomes too small.
 * </p>
 *
 * @see <a href="http://mattmahoney.net/dc/#fpaq0">fpaq0 by Matt Mahoney</a>
 */
public class FPAQDecoder implements EntropyDecoder {
  /**
   * The top value for the range, used in range coding. This value defines the maximum possible
   * range.
   */
  private static final long TOP = 0x00FFFFFFFFFFFFFFL;
  /**
   * A mask used to check if the most significant bits of the low and (low + range) values are the
   * same, indicating that bits can be shifted out.
   */
  private static final long MASK_24_56 = 0x00FFFFFFFF000000L;
  /**
   * A mask used to keep the lower 56 bits of a long.
   */
  private static final long MASK_0_56 = 0x00FFFFFFFFFFFFFFL;
  /**
   * A mask used to keep the lower 32 bits of a long.
   */
  private static final long MASK_0_32 = 0x00000000FFFFFFFFL;
  /**
   * The default chunk size for processing data.
   */
  private static final int DEFAULT_CHUNK_SIZE = 4 * 1024 * 1024;
  /**
   * The maximum allowed block size.
   */
  private static final int MAX_BLOCK_SIZE = 1 << 30;
  /**
   * The scaling factor for probabilities.
   */
  private static final int PSCALE = 65536;

  /**
   * The lower bound of the current range.
   */
  private long low;
  /**
   * The upper bound of the current range.
   */
  private long high;
  /**
   * The current value read from the bitstream, representing a point within the range.
   */
  private long current;
  /**
   * The input bitstream from which compressed data is read.
   */
  private final InputBitStream bitstream;
  /**
   * A {@link SliceByteArray} used as a buffer for reading data from the bitstream.
   */
  private SliceByteArray sba;
  private int bufLimit;
  /**
   * A 2D array storing probability models for different contexts. `probs[i][j]` represents the
   * probability of the next bit being 1 in context `j` for a specific context level `i`.
   */
  private final int[][] probs; // probability of bit=1
  /**
   * A pointer to the current probability array being used, based on the context.
   */
  private int[] p; // pointer to current prob
  /**
   * The current context, formed by previous bits.
   */
  private int ctx; // previous bits
  /**
   * Flag indicating if the bitstream version is 3 or older.
   */
  private final boolean isBsVersion3;

  private static final long MIN_RANGE = 0x0000000001000000L;
  private final Lane[] lanes;

  private static final class Lane {
    final int[][] probs = new int[4][256];

    Lane() {
      for (int[] table : this.probs)
        Arrays.fill(table, PSCALE >> 1);
    }
  }

  private static long readLaneSeed(byte[] buf, int offset) {
    return ((Memory.BigEndian.readInt32(buf, offset) & MASK_0_32) << 24)
        | ((buf[offset + 4] & 0xFFL) << 16)
        | ((buf[offset + 5] & 0xFFL) << 8)
        | (buf[offset + 6] & 0xFFL);
  }

  private int decodeV8(byte[] block, int blkptr, int count) {
    final Lane a = this.lanes[0], b = this.lanes[1], c = this.lanes[2], d = this.lanes[3];
    final int end = blkptr + count;

    // V8 stores four independently range-coded quarter-lanes per chunk. Their
    // probability tables persist across chunks, while lane ranges restart.
    while (blkptr < end) {
      final int n = Math.min(DEFAULT_CHUNK_SIZE, end - blkptr);
      final int total = EntropyUtils.readVarInt(this.bitstream);

      if (total < 28 || total > 2 * n + 28)
        return 0;

      // Reserve a seven-byte seed for every remaining lane.
      final int sz0 = EntropyUtils.readVarInt(this.bitstream);

      if (sz0 < 7 || sz0 > total - 21)
        return 0;

      final int sz1 = EntropyUtils.readVarInt(this.bitstream);

      if (sz1 < 7 || sz1 > total - sz0 - 14)
        return 0;

      final int sz2 = EntropyUtils.readVarInt(this.bitstream);

      if (sz2 < 7 || sz2 > total - sz0 - sz1 - 7)
        return 0;

      final int sz3 = total - sz0 - sz1 - sz2;

      // Pad 32 zero guard bytes past the payload so per-byte underrun checks
      // cannot read out of bounds within a single byte (8 bits) of reads.
      final int required = total + 32;

      if (this.sba.array.length < required) {
        final int grown = this.sba.array.length + Math.max(this.sba.array.length >>> 2, 1024);
        this.sba.array = new byte[Math.max(required, grown)];
      }

      final byte[] buf = this.sba.array;
      this.bitstream.readBits(buf, 0, total << 3);
      Arrays.fill(buf, total, required, (byte) 0);

      final int end0 = sz0;
      final int end1 = end0 + sz1;
      final int end2 = end1 + sz2;
      final int end3 = end2 + sz3;
      int idx0 = 7, idx1 = end0 + 7, idx2 = end1 + 7, idx3 = end2 + 7;
      long code0 = readLaneSeed(buf, 0);
      long code1 = readLaneSeed(buf, end0);
      long code2 = readLaneSeed(buf, end1);
      long code3 = readLaneSeed(buf, end2);
      long rng0 = TOP, rng1 = TOP, rng2 = TOP, rng3 = TOP;
      int[] p0 = a.probs[0], p1 = b.probs[0], p2 = c.probs[0], p3 = d.probs[0];
      final int q = n >>> 2;
      final int start1 = blkptr + q;
      final int start2 = start1 + q;
      final int start3 = start2 + q;

      for (int i = 0; i < q; i++) {
        int ctx0 = 1, ctx1 = 1, ctx2 = 1, ctx3 = 1;

        for (int j = 0; j < 8; j++) {
          final int rate = 5 + (j >>> 2);
          final int mask = PSCALE - (1 << rate);

          final int pr0 = p0[ctx0];
          final long bd0 = (rng0 >>> 16) * pr0;
          final int b0 = (Long.compareUnsigned(code0, bd0) < 0) ? 1 : 0;
          if (b0 == 0) { rng0 -= bd0; code0 -= bd0; } else { rng0 = bd0; }
          p0[ctx0] = pr0 - ((pr0 - (mask & -b0)) >> rate);
          ctx0 = (ctx0 << 1) | b0;
          if (rng0 < MIN_RANGE) {
            rng0 <<= 32;
            code0 = (code0 << 32) | (Memory.BigEndian.readInt32(buf, idx0) & MASK_0_32);
            idx0 += 4;
          }

          final int pr1 = p1[ctx1];
          final long bd1 = (rng1 >>> 16) * pr1;
          final int b1 = (Long.compareUnsigned(code1, bd1) < 0) ? 1 : 0;
          if (b1 == 0) { rng1 -= bd1; code1 -= bd1; } else { rng1 = bd1; }
          p1[ctx1] = pr1 - ((pr1 - (mask & -b1)) >> rate);
          ctx1 = (ctx1 << 1) | b1;
          if (rng1 < MIN_RANGE) {
            rng1 <<= 32;
            code1 = (code1 << 32) | (Memory.BigEndian.readInt32(buf, idx1) & MASK_0_32);
            idx1 += 4;
          }

          final int pr2 = p2[ctx2];
          final long bd2 = (rng2 >>> 16) * pr2;
          final int b2 = (Long.compareUnsigned(code2, bd2) < 0) ? 1 : 0;
          if (b2 == 0) { rng2 -= bd2; code2 -= bd2; } else { rng2 = bd2; }
          p2[ctx2] = pr2 - ((pr2 - (mask & -b2)) >> rate);
          ctx2 = (ctx2 << 1) | b2;
          if (rng2 < MIN_RANGE) {
            rng2 <<= 32;
            code2 = (code2 << 32) | (Memory.BigEndian.readInt32(buf, idx2) & MASK_0_32);
            idx2 += 4;
          }

          final int pr3 = p3[ctx3];
          final long bd3 = (rng3 >>> 16) * pr3;
          final int b3 = (Long.compareUnsigned(code3, bd3) < 0) ? 1 : 0;
          if (b3 == 0) { rng3 -= bd3; code3 -= bd3; } else { rng3 = bd3; }
          p3[ctx3] = pr3 - ((pr3 - (mask & -b3)) >> rate);
          ctx3 = (ctx3 << 1) | b3;
          if (rng3 < MIN_RANGE) {
            rng3 <<= 32;
            code3 = (code3 << 32) | (Memory.BigEndian.readInt32(buf, idx3) & MASK_0_32);
            idx3 += 4;
          }
        }

        if ((idx0 > end0) || (idx1 > end1) || (idx2 > end2) || (idx3 > end3))
          return 0;

        final int bv0 = ctx0 & 255;
        final int bv1 = ctx1 & 255;
        final int bv2 = ctx2 & 255;
        final int bv3 = ctx3 & 255;
        block[blkptr + i] = (byte) bv0;
        block[start1 + i] = (byte) bv1;
        block[start2 + i] = (byte) bv2;
        block[start3 + i] = (byte) bv3;
        p0 = a.probs[bv0 >>> 6];
        p1 = b.probs[bv1 >>> 6];
        p2 = c.probs[bv2 >>> 6];
        p3 = d.probs[bv3 >>> 6];
      }

      // Decode up to three trailing bytes in lane 3.
      for (int i = blkptr + (q << 2); i < blkptr + n; i++) {
        int ctx3 = 1;

        for (int j = 0; j < 8; j++) {
          final int rate = 5 + (j >>> 2);
          final int mask = PSCALE - (1 << rate);
          final int pr3 = p3[ctx3];
          final long bd3 = (rng3 >>> 16) * pr3;
          final int b3 = (Long.compareUnsigned(code3, bd3) < 0) ? 1 : 0;
          if (b3 == 0) { rng3 -= bd3; code3 -= bd3; } else { rng3 = bd3; }
          p3[ctx3] = pr3 - ((pr3 - (mask & -b3)) >> rate);
          ctx3 = (ctx3 << 1) | b3;
          if (rng3 < MIN_RANGE) {
            rng3 <<= 32;
            code3 = (code3 << 32) | (Memory.BigEndian.readInt32(buf, idx3) & MASK_0_32);
            idx3 += 4;
          }
        }

        if (idx3 > end3)
          return 0;

        final int bv3 = ctx3 & 255;
        block[i] = (byte) bv3;
        p3 = d.probs[bv3 >>> 6];
      }

      if ((idx0 != end0) || (idx1 != end1) || (idx2 != end2) || (idx3 != end3))
        return 0;

      blkptr += n;
    }

    return count;
  }

  // Keep range and context state local across the bit updates in a chunk.
  private static final class RangeState {
    long low;
    long high;
    long current;
    int index;
    int ctx;

    RangeState(long low, long high, long current) {
      this.low = low;
      this.high = high;
      this.current = current;
      this.index = 0;
      this.ctx = 1;
    }
  }

  /**
   * Creates a new {@code FPAQDecoder}.
   *
   * @param bitstream The {@link InputBitStream} to read compressed data from.
   * @param ctx A map containing additional context information for decompression.
   * @throws NullPointerException if {@code bitstream} is {@code null}.
   */
  public FPAQDecoder(InputBitStream bitstream, Map<String, Object> ctx) {
    if (bitstream == null)
      throw new NullPointerException("FPAQ codec: Invalid null bitstream parameter");

    // Defer stream reading. We are creating the object, we should not do any I/O
    this.low = 0L;
    this.high = TOP;
    this.bitstream = bitstream;
    this.sba = new SliceByteArray(new byte[0], 0);
    this.ctx = 1;
    final int bsVersion = ctx == null ? 8 : (Integer) ctx.getOrDefault("bsVersion", 8);

    if (bsVersion >= 8) {
      this.lanes = new Lane[4];

      for (int k = 0; k < 4; k++)
        this.lanes[k] = new Lane();

      this.probs = null;
    } else {
      this.lanes = null;
      this.probs = new int[4][256];
      this.p = this.probs[0];

      for (int[] table : this.probs)
        Arrays.fill(table, PSCALE >> 1);
    }

    this.isBsVersion3 = bsVersion < 4;
  }

  /**
   * Decodes a block of data.
   * <p>
   * This method reads compressed data from the internal bitstream and decodes it into the provided
   * byte array.
   * </p>
   *
   * @param block The byte array to decode into.
   * @param blkptr The starting position in the block.
   * @param count The number of bytes to decode.
   * @return The number of bytes decoded, or -1 if an error occurs (e.g., invalid parameters).
   */
  @Override
  public int decode(byte[] block, int blkptr, int count) {
    if ((block == null) || (blkptr > block.length - count) || (blkptr < 0) || (count < 0)
        || (count >= MAX_BLOCK_SIZE))
      return -1;

    if (count == 0)
      return 0;

    if (this.lanes != null)
      return decodeV8(block, blkptr, count);

    int startChunk = blkptr;
    final int end = blkptr + count;

    // Read bit array from bitstream and decode chunk
    while (startChunk < end) {
      final int chunkSize = Math.min(DEFAULT_CHUNK_SIZE, end - startChunk);
      final int szBytes = EntropyUtils.readVarInt(this.bitstream);

      // A payload belongs to one chunk, not to the whole block. Besides
      // preventing excessive allocations, this keeps the bit count below
      // the range where 8*szBytes could overflow.
      if ((szBytes < 0) || ((long) szBytes > ((long) chunkSize << 1)))
        return 0;

      if (this.sba.array.length < szBytes)
        this.sba.array = new byte[szBytes];

      this.current = this.bitstream.readBits(56);

      // read() checks bufLimit before accessing the buffer, so no padding or
      // clearing beyond the payload is necessary.
      if (szBytes != 0)
        this.bitstream.readBits(this.sba.array, 0, 8 * szBytes);

      this.bufLimit = szBytes;
      this.sba.index = 0;
      final int endChunk = startChunk + chunkSize;
      this.p = this.probs[0];

      if (this.isBsVersion3 == true) {
        for (int i = startChunk; i < endChunk; i++) {
          this.ctx = 1;
          this.decodeBitV1(this.p[this.ctx] >>> 4);
          this.decodeBitV1(this.p[this.ctx] >>> 4);
          this.decodeBitV1(this.p[this.ctx] >>> 4);
          this.decodeBitV1(this.p[this.ctx] >>> 4);
          this.decodeBitV1(this.p[this.ctx] >>> 4);
          this.decodeBitV1(this.p[this.ctx] >>> 4);
          this.decodeBitV1(this.p[this.ctx] >>> 4);
          this.decodeBitV1(this.p[this.ctx] >>> 4);
          block[i] = (byte) this.ctx;

          if (this.sba.index > szBytes)
            return 0;

          this.p = this.probs[(this.ctx & 0xFF) >>> 6];
        }
      } else {
        final RangeState state = new RangeState(this.low, this.high, this.current);
        int[] p = this.probs[0];

        for (int i = startChunk; i < endChunk; i++) {
          state.ctx = 1;
          decodeBitV2(p, state, this.sba.array, szBytes);
          decodeBitV2(p, state, this.sba.array, szBytes);
          decodeBitV2(p, state, this.sba.array, szBytes);
          decodeBitV2(p, state, this.sba.array, szBytes);
          decodeBitV2(p, state, this.sba.array, szBytes);
          decodeBitV2(p, state, this.sba.array, szBytes);
          decodeBitV2(p, state, this.sba.array, szBytes);
          decodeBitV2(p, state, this.sba.array, szBytes);
          block[i] = (byte) state.ctx;

          if (state.index > szBytes) {
            this.low = state.low;
            this.high = state.high;
            this.current = state.current;
            this.sba.index = state.index;
            this.ctx = state.ctx;
            this.p = p;
            return 0;
          }

          p = this.probs[(state.ctx & 0xFF) >>> 6];
        }

        this.low = state.low;
        this.high = state.high;
        this.current = state.current;
        this.sba.index = state.index;
        this.ctx = state.ctx;
        this.p = p;
      }

      if (this.sba.index != szBytes)
        return 0;

      startChunk = endChunk;
    }

    return count;
  }

  /**
   * Decodes a single bit based on a given prediction using the V1 algorithm.
   * <p>
   * The range is split according to the prediction, and the bit is determined by the current value.
   * The probability model for the current context is then updated based on the decoded bit.
   * </p>
   *
   * @param pred The prediction value (probability) for the bit, typically in the range [0, PSCALE].
   * @return The decoded bit (0 or 1).
   */
  private int decodeBitV1(int pred) {
    // Calculate interval split
    // Written in a way to maximize accuracy of multiplication/division
    final long split = ((((this.high - this.low) >>> 4) * pred) >>> 8) + this.low;
    int bit;

    // Update probabilities
    if (split >= this.current) {
      bit = 1;
      this.high = split;
      this.p[this.ctx] -= ((this.p[this.ctx] - PSCALE + 64) >> 6);
      this.ctx = (this.ctx << 1) + 1;
    } else {
      bit = 0;
      this.low = -~split;
      this.p[this.ctx] -= (this.p[this.ctx] >> 6);
      this.ctx = this.ctx << 1;
    }

    // Read 32 bits from bitstream
    while (((this.low ^ this.high) & MASK_24_56) == 0)
      this.read();

    return bit;
  }

  /** Decodes one bit using the local state for the current chunk. */
  private static void decodeBitV2(int[] p, RangeState state, byte[] buffer, int limit) {
    // Calculate interval split
    // Written in a way to maximize accuracy of multiplication/division
    final int ctx = state.ctx;
    final long split = ((((state.high - state.low) >>> 8) * p[ctx]) >>> 8) + state.low;

    // Update probabilities
    if (split >= state.current) {
      state.high = split;
      p[ctx] -= ((p[ctx] - PSCALE + 64) >> 6);
      state.ctx = (ctx << 1) + 1;
    } else {
      state.low = -~split;
      p[ctx] -= (p[ctx] >> 6);
      state.ctx = ctx << 1;
    }

    // Renormalize the local range state after each bit.
    if (((state.low ^ state.high) & MASK_24_56) == 0) {
      state.low = (state.low << 32) & MASK_0_56;
      state.high = ((state.high << 32) | MASK_0_32) & MASK_0_56;
      state.current = (state.current << 32) & MASK_0_56;

      if (state.index + 4 > limit) {
        state.index = limit + 1;
      } else {
        final long val = Memory.BigEndian.readInt32(buffer, state.index) & 0xFFFFFFFFL;
        state.current = (state.current | val) & MASK_0_56;
        state.index += 4;
      }
    }
  }

  /**
   * Reads 32 bits from the internal buffer and updates the range.
   * <p>
   * This method is called when the range becomes too small and needs to be normalized.
   * </p>
   */
  protected void read() {
    this.low = (this.low << 32) & MASK_0_56;
    this.high = ((this.high << 32) | MASK_0_32) & MASK_0_56;

    if (this.sba.index + 4 > this.bufLimit) {
      this.current = (this.current << 32) & MASK_0_56;
      this.sba.index = this.bufLimit + 1;
      return;
    }

    final long val = Memory.BigEndian.readInt32(this.sba.array, this.sba.index) & 0xFFFFFFFFL;
    this.current = ((this.current << 32) | val) & MASK_0_56;
    this.sba.index += 4;
  }

  /**
   * Returns the {@link InputBitStream} used by this decoder.
   *
   * @return The {@link InputBitStream}.
   */
  @Override
  public InputBitStream getBitStream() {
    return this.bitstream;
  }

  /**
   * Disposes of any resources used by the decoder. This method currently does nothing as there are
   * no specific resources to release.
   */
  @Override
  public void dispose() {}
}
