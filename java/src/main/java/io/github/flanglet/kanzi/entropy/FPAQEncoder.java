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
import io.github.flanglet.kanzi.EntropyEncoder;
import io.github.flanglet.kanzi.Memory;
import io.github.flanglet.kanzi.OutputBitStream;

/**
 * <p>
 * Implementation of an FPAQ encoder. This class is derived from fpaq0r by Matt Mahoney and
 * Alexander Ratushnyak, and is a simple (and fast) adaptive entropy bit coder.
 * </p>
 *
 * <p>
 * It uses a range coding approach where the current range is updated based on the predicted
 * probability of the next bit. The prediction is based on a context formed by previous bits.
 * </p>
 *
 * <p>
 * The encoding process involves updating the range and normalizing it by writing bits to an
 * {@link OutputBitStream} when the range becomes too small.
 * </p>
 *
 * @see <a href="http://mattmahoney.net/dc/#fpaq0">fpaq0 by Matt Mahoney</a>
 */
public class FPAQEncoder implements EntropyEncoder {
  private static final long TOP = 0x00FFFFFFFFFFFFFFL;
  private static final long MIN_RANGE = 0x0000000001000000L;
  private static final int DEFAULT_CHUNK_SIZE = 4 * 1024 * 1024;
  private static final int PSCALE = 65536;
  private final OutputBitStream bitstream;
  private final Lane[] lanes = new Lane[4];

  private static final class Lane {
    final int[][] probs = new int[4][256];
    byte[] buf = new byte[0];

    Lane() {
      for (int[] table : this.probs)
        Arrays.fill(table, PSCALE >> 1);
    }

    void ensureSize(int size) {
      if (this.buf.length < size + 16)
        this.buf = new byte[size + (size >> 3) + 16];
    }

    int flushCache(int carry, int cache, int pending, int idx) {
      final int needed = idx + (pending << 2) + 16;

      if (needed > this.buf.length)
        this.buf = Arrays.copyOf(this.buf, Math.max(needed, this.buf.length + (this.buf.length >> 2)));

      int word = cache;

      while (pending > 0) {
        Memory.BigEndian.writeInt32(this.buf, idx, word + carry);
        idx += 4;
        word = -1;
        pending--;
      }

      return idx;
    }

    int finish(long low, int cache, int pending, int idx) {
      idx = flushCache((int) (low >>> 56), cache, pending, idx);
      Memory.BigEndian.writeInt32(this.buf, idx, (int) (low >>> 24));
      idx += 4;
      this.buf[idx++] = (byte) (low >>> 16);
      this.buf[idx++] = (byte) (low >>> 8);
      this.buf[idx++] = (byte) low;
      return idx - 4; // Omit the initial dummy cache word.
    }
  }

  public FPAQEncoder(OutputBitStream bitstream) {
    this(bitstream, null);
  }

  // Like the C++ and Go encoders, always emit v8 regardless of the context.
  public FPAQEncoder(OutputBitStream bitstream, Map<String, Object> ctx) {
    if (bitstream == null)
      throw new NullPointerException("FPAQ codec: Invalid null bitstream parameter");

    this.bitstream = bitstream;

    for (int k = 0; k < 4; k++)
      this.lanes[k] = new Lane();
  }

  /**
   * Encodes a block of data using the 4-lane v8 FPAQ format.
   *
   * @param block The byte array containing the data to encode.
   * @param blkptr The starting position in the block.
   * @param count The number of bytes to encode.
   * @return The number of bytes encoded, or -1 if parameters are invalid.
   */
  @Override
  public int encode(byte[] block, int blkptr, int count) {
    if (block == null || blkptr < 0 || count < 0 || count >= (1 << 30)
        || blkptr > block.length - count)
      return -1;

    final Lane a = this.lanes[0], b = this.lanes[1], c = this.lanes[2], d = this.lanes[3];
    final int end = blkptr + count;

    // Only the probability tables carry over to the next chunk; lane ranges restart.
    while (blkptr < end) {
      final int n = Math.min(DEFAULT_CHUNK_SIZE, end - blkptr);
      final int q = n >>> 2;

      for (Lane lane : this.lanes)
        lane.ensureSize(q + 3);

      long low0 = 0, rng0 = TOP, low1 = 0, rng1 = TOP;
      long low2 = 0, rng2 = TOP, low3 = 0, rng3 = TOP;
      int cache0 = 0, cache1 = 0, cache2 = 0, cache3 = 0;
      int pending0 = 1, pending1 = 1, pending2 = 1, pending3 = 1;
      int idx0 = 0, idx1 = 0, idx2 = 0, idx3 = 0;
      int[] p0 = a.probs[0], p1 = b.probs[0], p2 = c.probs[0], p3 = d.probs[0];
      final int start1 = blkptr + q;
      final int start2 = start1 + q;
      final int start3 = start2 + q;

      for (int i = 0; i < q; i++) {
        final int v0 = block[blkptr + i] & 255;
        final int v1 = block[start1 + i] & 255;
        final int v2 = block[start2 + i] & 255;
        final int v3 = block[start3 + i] & 255;
        final int bits0 = v0 + 256;
        final int bits1 = v1 + 256;
        final int bits2 = v2 + 256;
        final int bits3 = v3 + 256;

        for (int j = 0; j < 8; j++) {
          final int shift = 7 - j;
          final int cShift = shift + 1;
          final int rate = 5 + (j >>> 2);
          final int mask = PSCALE - (1 << rate);

          final int b0 = (v0 >>> shift) & 1;
          final int ci0 = bits0 >>> cShift;
          final int pr0 = p0[ci0];
          final long bd0 = (rng0 >>> 16) * pr0;
          if (b0 == 0) { low0 += bd0; rng0 -= bd0; } else { rng0 = bd0; }
          p0[ci0] = pr0 - ((pr0 - (mask & -b0)) >> rate);
          if (rng0 < MIN_RANGE) {
            final int carry = (int) (low0 >>> 56);
            final int top = (int) (low0 >>> 24);
            if (top != -1 || carry != 0) {
              idx0 = a.flushCache(carry, cache0, pending0, idx0);
              cache0 = top;
              pending0 = 0;
            }
            pending0++;
            low0 = (low0 & 0xFFFFFFL) << 32;
            rng0 <<= 32;
          }

          final int b1 = (v1 >>> shift) & 1;
          final int ci1 = bits1 >>> cShift;
          final int pr1 = p1[ci1];
          final long bd1 = (rng1 >>> 16) * pr1;
          if (b1 == 0) { low1 += bd1; rng1 -= bd1; } else { rng1 = bd1; }
          p1[ci1] = pr1 - ((pr1 - (mask & -b1)) >> rate);
          if (rng1 < MIN_RANGE) {
            final int carry = (int) (low1 >>> 56);
            final int top = (int) (low1 >>> 24);
            if (top != -1 || carry != 0) {
              idx1 = b.flushCache(carry, cache1, pending1, idx1);
              cache1 = top;
              pending1 = 0;
            }
            pending1++;
            low1 = (low1 & 0xFFFFFFL) << 32;
            rng1 <<= 32;
          }

          final int b2 = (v2 >>> shift) & 1;
          final int ci2 = bits2 >>> cShift;
          final int pr2 = p2[ci2];
          final long bd2 = (rng2 >>> 16) * pr2;
          if (b2 == 0) { low2 += bd2; rng2 -= bd2; } else { rng2 = bd2; }
          p2[ci2] = pr2 - ((pr2 - (mask & -b2)) >> rate);
          if (rng2 < MIN_RANGE) {
            final int carry = (int) (low2 >>> 56);
            final int top = (int) (low2 >>> 24);
            if (top != -1 || carry != 0) {
              idx2 = c.flushCache(carry, cache2, pending2, idx2);
              cache2 = top;
              pending2 = 0;
            }
            pending2++;
            low2 = (low2 & 0xFFFFFFL) << 32;
            rng2 <<= 32;
          }

          final int b3 = (v3 >>> shift) & 1;
          final int ci3 = bits3 >>> cShift;
          final int pr3 = p3[ci3];
          final long bd3 = (rng3 >>> 16) * pr3;
          if (b3 == 0) { low3 += bd3; rng3 -= bd3; } else { rng3 = bd3; }
          p3[ci3] = pr3 - ((pr3 - (mask & -b3)) >> rate);
          if (rng3 < MIN_RANGE) {
            final int carry = (int) (low3 >>> 56);
            final int top = (int) (low3 >>> 24);
            if (top != -1 || carry != 0) {
              idx3 = d.flushCache(carry, cache3, pending3, idx3);
              cache3 = top;
              pending3 = 0;
            }
            pending3++;
            low3 = (low3 & 0xFFFFFFL) << 32;
            rng3 <<= 32;
          }
        }

        p0 = a.probs[v0 >>> 6];
        p1 = b.probs[v1 >>> 6];
        p2 = c.probs[v2 >>> 6];
        p3 = d.probs[v3 >>> 6];
      }

      // The fourth lane also contains the final zero to three bytes.
      for (int i = blkptr + (q << 2); i < blkptr + n; i++) {
        final int v = block[i] & 255;
        final int bits = v + 256;

        for (int j = 0; j < 8; j++) {
          final int shift = 7 - j;
          final int rate = 5 + (j >>> 2);
          final int mask = PSCALE - (1 << rate);
          final int bit = (v >>> shift) & 1;
          final int ci = bits >>> (shift + 1);
          final int pr = p3[ci];
          final long bd = (rng3 >>> 16) * pr;
          if (bit == 0) { low3 += bd; rng3 -= bd; } else { rng3 = bd; }
          p3[ci] = pr - ((pr - (mask & -bit)) >> rate);
          if (rng3 < MIN_RANGE) {
            final int carry = (int) (low3 >>> 56);
            final int top = (int) (low3 >>> 24);
            if (top != -1 || carry != 0) {
              idx3 = d.flushCache(carry, cache3, pending3, idx3);
              cache3 = top;
              pending3 = 0;
            }
            pending3++;
            low3 = (low3 & 0xFFFFFFL) << 32;
            rng3 <<= 32;
          }
        }

        p3 = d.probs[v >>> 6];
      }

      final int sz0 = a.finish(low0, cache0, pending0, idx0);
      final int sz1 = b.finish(low1, cache1, pending1, idx1);
      final int sz2 = c.finish(low2, cache2, pending2, idx2);
      final int sz3 = d.finish(low3, cache3, pending3, idx3);
      final int total = sz0 + sz1 + sz2 + sz3;
      EntropyUtils.writeVarInt(this.bitstream, total);
      EntropyUtils.writeVarInt(this.bitstream, sz0);
      EntropyUtils.writeVarInt(this.bitstream, sz1);
      EntropyUtils.writeVarInt(this.bitstream, sz2);
      this.bitstream.writeBits(a.buf, 4, sz0 << 3);
      this.bitstream.writeBits(b.buf, 4, sz1 << 3);
      this.bitstream.writeBits(c.buf, 4, sz2 << 3);
      this.bitstream.writeBits(d.buf, 4, sz3 << 3);
      blkptr += n;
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
   * Disposes of any resources used by the encoder. Each chunk already includes all four final range
   * states, so no trailing flush is needed.
   */
  @Override
  public void dispose() {
    // Each chunk already includes all four final range states.
  }
}
