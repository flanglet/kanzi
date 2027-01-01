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
 * <p>
 * Simple byte oriented LZ77 implementation.
 * </p>
 */
public final class LZCodec implements ByteTransform {
  private final ByteTransform delegate;

  /**
   * <p>
   * Creates a new {@link LZCodec} instance. The default implementation uses LZXCodec.
   * </p>
   *
   * @see LZXCodec
   */
  public LZCodec() {
    this.delegate = new LZXCodec();
  }


  /**
   * <p>
   * Creates a new {@link LZCodec} instance with the given context.
   * </p>
   *
   * @param ctx A map of parameters to configure the LZ codec.
   * @see LZXCodec
   */
  public LZCodec(Map<String, Object> ctx) {
    // Encode the word indexes as varints with a token or with a mask
    final short lzType = (short) ctx.getOrDefault("lz", TransformFactory.LZ_TYPE);
    if (lzType == TransformFactory.LZP_TYPE)
      this.delegate = new LZPCodec(ctx);
    else if (lzType == TransformFactory.LZPX_TYPE)
      this.delegate = new LZPXCodec(ctx);
    else if (lzType == TransformFactory.LZF_TYPE)
      this.delegate = new LZFCodec();
    else
      this.delegate = new LZXCodec(ctx);
  }

  @Override
  /**
   * <p>
   * Returns the maximum length of the encoded data for a given source length.
   * </p>
   *
   * @param srcLength The length of the source data.
   * @return The maximum length of the encoded data.
   */
  public int getMaxEncodedLength(int srcLength) {
    return this.delegate.getMaxEncodedLength(srcLength);
  }

  @Override
  /**
   * <p>
   * Encodes the provided data in the source slice and puts the result in the destination slice.
   * </p>
   *
   * @param src The source slice of bytes.
   * @param dst The destination slice of bytes.
   * @return {@code true} if the encoding was successful, {@code false} otherwise.
   */
  public boolean forward(SliceByteArray src, SliceByteArray dst) {
    if (src.length == 0)
      return true;

    if ((src.index < 0) || (dst.index < 0) || (src.length < 0)
        || ((long) src.index + src.length > src.array.length)
        || (dst.index > dst.array.length))
      return false;

    if (src.array == dst.array)
      return false;

    return this.delegate.forward(src, dst);
  }

  @Override
  /**
   * <p>
   * Decodes the provided data in the source slice and puts the result in the destination slice.
   * </p>
   *
   * @param src The source slice of bytes.
   * @param dst The destination slice of bytes.
   * @return {@code true} if the decoding was successful, {@code false} otherwise.
   */
  public boolean inverse(SliceByteArray src, SliceByteArray dst) {
    if (src.length == 0)
      return true;

    if ((src.index < 0) || (dst.index < 0) || (src.length < 0)
        || ((long) src.index + src.length > src.array.length)
        || (dst.index > dst.array.length))
      return false;

    if (src.array == dst.array)
      return false;

    return this.delegate.inverse(src, dst);
  }

  /**
   * <p>
   * Checks if two 4-byte sequences are different.
   * </p>
   *
   * @param array The byte array containing the sequences.
   * @param srcIdx The starting index of the first sequence.
   * @param dstIdx The starting index of the second sequence.
   * @return {@code true} if the sequences are different, {@code false} otherwise.
   */
  private static boolean differentInts(byte[] array, int srcIdx, int dstIdx) {
    return ((array[srcIdx] != array[dstIdx]) || (array[srcIdx + 1] != array[dstIdx + 1])
        || (array[srcIdx + 2] != array[dstIdx + 2]) || (array[srcIdx + 3] != array[dstIdx + 3]));
  }

  /**
   * <p>
   * Implementation of a byte oriented LZ77 codec.
   * </p>
   */
  static final class LZXCodec implements ByteTransform {
    private static final int HASH_SEED = 0x1E35A7BD;
    private static final int HASH_LOG1 = 16;
    private static final int HASH_RSHIFT1 = 64 - HASH_LOG1;
    private static final int HASH_LSHIFT1 = 24;
    private static final int HASH_LOG2 = 19;
    private static final int HASH_RSHIFT2 = 64 - HASH_LOG2;
    private static final int HASH_LSHIFT2 = 24;
    private static final int MAX_DISTANCE1 = (1 << 16) - 2;
    private static final int MAX_DISTANCE2 = (1 << 24) - 2;
    private static final int MIN_MATCH4 = 4;
    private static final int MIN_MATCH6 = 6;
    private static final int MIN_MATCH9 = 9;
    private static final int MAX_MATCH = 65535 + 254 + MIN_MATCH4;
    private static final int MIN_BLOCK_LENGTH = 24;
    private static final int READ_LENGTH_GUARD = 4;
    private static final int[] DIST_BIAS = {0, 1, 257, 65793};

    private int[] hashes;
    private byte[] mBuf;
    private byte[] mLenBuf;
    private byte[] tkBuf;
    private byte[] litLenBuf;
    private final boolean extra;
    private final Map<String, Object> ctx;
    private int bsVersion;

    /**
     * <p>
     * Creates a new {@link LZXCodec} instance.
     * </p>
     */
    public LZXCodec() {
      this.hashes = new int[0];
      this.mBuf = new byte[0];
      this.mLenBuf = new byte[0];
      this.tkBuf = new byte[0];
      this.litLenBuf = new byte[0];
      this.extra = false;
      this.ctx = null;
      this.bsVersion = 8;
    }

    /**
     * <p>
     * Creates a new {@link LZXCodec} instance with the given context.
     * </p>
     *
     * @param ctx A map of parameters to configure the LZX codec.
     */
    public LZXCodec(Map<String, Object> ctx) {
      this.hashes = new int[0];
      this.mBuf = new byte[0];
      this.mLenBuf = new byte[0];
      this.tkBuf = new byte[0];
      this.litLenBuf = new byte[0];
      this.extra = (ctx == null) ? false
          : (short) ctx.getOrDefault("lz", TransformFactory.LZ_TYPE) == TransformFactory.LZX_TYPE;
      this.ctx = ctx;
      this.bsVersion = (ctx == null) ? 8 : (int) ctx.getOrDefault("bsVersion", 8);
    }

    /**
     * <p>
     * Emits a length value into the block.
     * </p>
     *
     * @param block The byte array to write the length to.
     * @param idx The starting index in the block.
     * @param length The length to emit.
     * @return The next available index in the block after emitting the length.
     */
    private static int emitLength(byte[] block, int idx, int length) {
      if (length < 254) {
        block[idx] = (byte) length;
        return idx + 1;
      }

      if (length < 65536 + 254) {
        length -= 254;
        block[idx] = (byte) 254;
        block[idx + 1] = (byte) (length >> 8);
        block[idx + 2] = (byte) (length);
        return idx + 3;
      }

      length -= 255;
      block[idx] = (byte) 255;
      block[idx + 1] = (byte) (length >> 16);
      block[idx + 2] = (byte) (length >> 8);
      block[idx + 3] = (byte) (length);
      return idx + 4;
    }

    /**
     * <p>
     * Reads a length value from the slice.
     * </p>
     *
     * @param sba The slice byte array to read the length from.
     * @return The read length.
     */
    private static int readLength(SliceByteArray sba) {
      int res = sba.array[sba.index++] & 0xFF;

      if (res < 254)
        return res;

      if (res == 254) {
        res += ((sba.array[sba.index++] & 0xFF) << 8);
        res += (sba.array[sba.index++] & 0xFF);
        return res;
      }

      res += ((sba.array[sba.index] & 0xFF) << 16);
      res += ((sba.array[sba.index + 1] & 0xFF) << 8);
      res += (sba.array[sba.index + 2] & 0xFF);
      sba.index += 3;
      return res;
    }

    /**
     * <p>
     * Finds the length of the longest match between two sequences.
     * </p>
     *
     * @param src The source byte array.
     * @param srcIdx The starting index of the first sequence.
     * @param ref The starting index of the second sequence.
     * @param maxMatch The maximum length to check for a match.
     * @return The length of the longest match.
     */
    private static int findMatch(byte[] src, final int srcIdx, final int ref, final int maxMatch) {
      int bestLen = 0;

      while (bestLen + 8 <= maxMatch) {
        final long diff = Memory.LittleEndian.readLong64(src, srcIdx + bestLen)
            ^ Memory.LittleEndian.readLong64(src, ref + bestLen);

        if (diff != 0) {
          bestLen += (Long.numberOfTrailingZeros(diff) >> 3);
          break;
        }

        bestLen += 8;
      }

      return bestLen;
    }

    @Override
    /**
     * <p>
     * Encodes the provided data in the source slice and puts the result in the destination slice.
     * </p>
     *
     * @param input The source slice of bytes.
     * @param output The destination slice of bytes.
     * @return {@code true} if the encoding was successful, {@code false} otherwise.
     */
    public boolean forward(SliceByteArray input, SliceByteArray output) {
      // Forward LZ processing:
      // 1. Allocate/reset the hash table and staging buffers.
      // 2. Reserve the last 18 input bytes as a safe literal tail.
      // 3. At each position:
      //    - hash the current position;
      //    - test the repeat distances and hash candidates;
      //    - optionally test matches at srcIdx + 1 and srcIdx + 2;
      //    - extend the selected match backwards to reduce the literal run.
      // 4. Emit the literal length, repeat or explicit distance, match length,
      //    and literals.
      // 5. Insert sampled positions covered by the match into the hash table.
      // 6. Append the final literals and concatenate the staging buffers.
      if (input.length == 0)
        return true;

      if ((input.index < 0) || (output.index < 0) || (input.length < 0)
          || ((long) input.index + input.length > input.array.length)
          || (output.index > output.array.length))
        return false;

      final int count = input.length;

      if (output.length - output.index < this.getMaxEncodedLength(count))
        return false;

      // If too small, skip
      if (count < MIN_BLOCK_LENGTH)
        return false;

      if (this.hashes.length == 0) {
        this.hashes = (this.extra == true) ? new int[1 << HASH_LOG2] : new int[1 << HASH_LOG1];
      } else {
        java.util.Arrays.fill(this.hashes, 0);
      }

      final int minBufSize = Math.max(count / 4, 256);

      if (this.mBuf.length < minBufSize)
        this.mBuf = new byte[minBufSize];

      if (this.mLenBuf.length < minBufSize)
        this.mLenBuf = new byte[minBufSize];

      if (this.tkBuf.length < minBufSize)
        this.tkBuf = new byte[minBufSize];

      if (this.litLenBuf.length < minBufSize)
        this.litLenBuf = new byte[minBufSize];

      final boolean splitLitLen = (this.bsVersion >= 8);
      final int srcIdx0 = input.index;
      final int dstIdx0 = output.index;
      final byte[] src = input.array;
      final byte[] dst = output.array;
      final int srcEnd = srcIdx0 + count - 16 - 2;
      final int maxDist = ((count - 16 - 2) < 4 * MAX_DISTANCE1) ? MAX_DISTANCE1 : MAX_DISTANCE2;
      final int hdrIdx = splitLitLen ? 17 : 13;
      dst[dstIdx0 + hdrIdx - 1] = (maxDist == MAX_DISTANCE1) ? (byte) 0 : (byte) 1;
      int mm = MIN_MATCH4;

      if (this.ctx != null) {
        Global.DataType dt =
            (Global.DataType) this.ctx.getOrDefault("dataType", Global.DataType.UNDEFINED);

        if (dt == Global.DataType.DNA) {
          mm = MIN_MATCH6;
        } else if (dt == Global.DataType.SMALL_ALPHABET) {
          return false;
        }
      }

      // dst[hdrIdx - 1] = 0000MMMD (4 bits + 3 bits minMatch + 1 bit max distance)
      dst[dstIdx0 + hdrIdx - 1] |= (byte) (((mm - 2) & 0x07) << 1); // minMatch in [2..9]
      final int minMatch = mm;
      int srcIdx = srcIdx0;
      int anchor = srcIdx0;
      int dstIdx = dstIdx0 + hdrIdx;
      int mIdx = 0;
      int mLenIdx = 0;
      int litLenIdx = 0;
      int tkIdx = 0;
      int[] repd = new int[] {count, count};
      int repIdx = 0;
      int srcInc = 0;

      while (srcIdx < srcEnd) {
        int bestLen = 0;
        final long word0 = Memory.LittleEndian.readLong64(src, srcIdx);
        final long word1 = word0 >>> 8;
        final long word2 = word1 >>> 8;
        final int srcIdx1 = srcIdx + 1;
        final int minRef = Math.max(srcIdx - maxDist, srcIdx0);
        final int h0 = hash(word0);
        final int ref0 = this.hashes[h0];
        this.hashes[h0] = srcIdx;
        int ref = srcIdx1 - repd[repIdx];

        // Check repd first
        if ((ref > minRef) && (differentInts(src, srcIdx1, ref) == false)) {
          bestLen = findMatch(src, srcIdx1, ref, Math.min(srcEnd - srcIdx1, MAX_MATCH));
        } else {
          ref = srcIdx1 - repd[repIdx ^ 1];

          if ((ref > minRef) && (differentInts(src, srcIdx1, ref) == false))
            bestLen = findMatch(src, srcIdx1, ref, Math.min(srcEnd - srcIdx1, MAX_MATCH));
        }

        if (bestLen < minMatch) {
          // Check match at position in hash table
          ref = ref0;

          if ((ref > minRef) && (differentInts(src, srcIdx, ref) == false))
            bestLen = findMatch(src, srcIdx, ref, Math.min(srcEnd - srcIdx, MAX_MATCH));

          // No good match ?
          if (bestLen < minMatch) {
            srcIdx = srcIdx1 + (srcInc >> 6);
            srcInc++;
            repIdx = 0;
            continue;
          }

          if ((srcIdx - ref != repd[0]) && (srcIdx - ref != repd[1])) {
            // Check if better match at next position
            final int h1 = hash(word1);
            final int ref1 = this.hashes[h1];
            this.hashes[h1] = srcIdx1;

            if ((ref1 > minRef + 1)
                && (differentInts(src, srcIdx1 + bestLen - 3, ref1 + bestLen - 3) == false)) {
              final int maxMatch = Math.min(srcEnd - srcIdx1, MAX_MATCH);
              final int bestLen1 = findMatch(src, srcIdx1, ref1, maxMatch);

              // Select best match
              if (bestLen1 >= bestLen) {
                ref = ref1;
                bestLen = bestLen1;
                srcIdx = srcIdx1;
              }
            }

            if (this.extra) {
              final int srcIdx2 = srcIdx1 + 1;
              final int h2 = hash(word2);
              final int ref2 = this.hashes[h2];
              this.hashes[h2] = srcIdx2;

              if ((ref2 > minRef + 2)
                  && (differentInts(src, srcIdx2 + bestLen - 3, ref2 + bestLen - 3) == false)) {
                final int maxMatch = Math.min(srcEnd - srcIdx2, MAX_MATCH);
                final int bestLen2 = findMatch(src, srcIdx2, ref2, maxMatch);

                if (bestLen2 >= bestLen) {
                  ref = ref2;
                  bestLen = bestLen2;
                  srcIdx = srcIdx2;
                }
              }
            }
          }

          // Extend backwards: gate on 1 byte first since most matches cannot extend.
          if ((srcIdx > anchor) && (ref > srcIdx0) && (src[srcIdx - 1] == src[ref - 1])) {
            int maxBack = Math.min(srcIdx - anchor, ref - srcIdx0);
            int back = 1;

            while (back + 8 <= maxBack) {
              final long diff = Memory.BigEndian.readLong64(src, srcIdx - back - 8)
                  ^ Memory.BigEndian.readLong64(src, ref - back - 8);

              if (diff != 0) {
                back += Long.numberOfTrailingZeros(diff) >> 3;
                maxBack = back;
                break;
              }

              back += 8;
            }

            while ((back < maxBack) && (src[srcIdx - back - 1] == src[ref - back - 1]))
              back++;

            bestLen += back;
            ref -= back;
            srcIdx -= back;
          }

          if (bestLen > MAX_MATCH) {
            ref += (bestLen - MAX_MATCH);
            srcIdx += (bestLen - MAX_MATCH);
            bestLen = MAX_MATCH;
          }
        } else {
          if ((bestLen >= MAX_MATCH) || (src[srcIdx] != src[ref - 1])) {
            srcIdx++;
            this.hashes[hash(word1)] = srcIdx;
          } else {
            bestLen++;
            ref--;
          }
        }

        // Emit match
        srcInc = 0;

        // Token: 3 bits litLen + 2 bits flag + 3 bits mLen (LLLFFMMM)
        // or 3 bits litLen + 3 bits flag + 2 bits mLen (LLLFFFMM)
        // LLL : <= 7 --> LLL == literal length (if 7, remainder encoded outside of
        // token)
        // MMM : <= 7 --> MMM == match length (if 7, remainder encoded outside of token)
        // MM : <= 3 --> MM == match length (if 3, remainder encoded outside of token)
        // FF = 01 --> 1 byte dist
        // FF = 10 --> 2 byte dist
        // FF = 11 --> 3 byte dist
        // FFF = 000 --> dist == repd0
        // FFF = 001 --> dist == repd1
        final int dist = srcIdx - ref;
        int token, mLenTh;

        if (dist == repd[0]) {
          token = 0x00;
          mLenTh = 3;
        } else if (dist == repd[1]) {
          token = 0x04;
          mLenTh = 3;
        } else {
          // Emit distance (since not repeat)
          //   1-byte distance: dist - 1
          //   2-byte distance: dist - 257
          //   3-byte distance: dist - 65793
          final int encodedDist = dist - 1;

          if (encodedDist < 256) {
            this.mBuf[mIdx++] = (byte) encodedDist;
            token = 0x08;
          } else if (encodedDist < 65792) {
            final int value = (encodedDist - 256) << 16;
            Memory.BigEndian.writeInt32(this.mBuf, mIdx, value);
            mIdx += 2;
            token = 0x10;
          } else {
            final int value = (encodedDist - 65792) << 8;
            Memory.BigEndian.writeInt32(this.mBuf, mIdx, value);
            mIdx += 3;
            token = 0x18;
          }
          mLenTh = 7;
        }

        // Emit match length
        final int mLen = bestLen - minMatch;

        if (mLen >= mLenTh) {
          token += mLenTh;
          mLenIdx = emitLength(this.mLenBuf, mLenIdx, mLen - mLenTh);
        } else {
          token += mLen;
        }

        repd[1] = repd[0];
        repd[0] = dist;
        repIdx = 1;
        final int litLen = srcIdx - anchor;

        // Emit token
        // Literals to process ?
        if (litLen == 0) {
          this.tkBuf[tkIdx++] = (byte) token;
        } else {
          // Emit literal length
          if (litLen >= 7) {
            if (litLen >= (1 << 24))
              return false;

            this.tkBuf[tkIdx++] = (byte) ((7 << 5) | token);

            if (splitLitLen)
              litLenIdx = emitLength(this.litLenBuf, litLenIdx, litLen - 7);
            else
              dstIdx = emitLength(dst, dstIdx, litLen - 7);
          } else {
            this.tkBuf[tkIdx++] = (byte) ((litLen << 5) | token);
          }

          // Emit literals
          emitLiterals(src, anchor, dst, dstIdx, litLen);
          dstIdx += litLen;
        }

        if (mIdx >= this.mBuf.length - 8) {
          // Expand match buffer
          byte[] buf = new byte[(this.mBuf.length * 3) / 2];
          System.arraycopy(this.mBuf, 0, buf, 0, this.mBuf.length);
          this.mBuf = buf;
        }

        // Fill this.hashes and update positions. The current position was already
        // inserted above; sample four positions out of every eight (offsets
        // 1, 3, 5, and 7) to reduce hash-table work
        // while retaining coverage.
        anchor = srcIdx + bestLen;
        int hashIdx = srcIdx + 1;

        while (hashIdx + 6 < anchor) {
          this.hashes[hash(src, hashIdx)] = hashIdx;
          this.hashes[hash(src, hashIdx + 2)] = hashIdx + 2;
          this.hashes[hash(src, hashIdx + 4)] = hashIdx + 4;
          this.hashes[hash(src, hashIdx + 6)] = hashIdx + 6;
          hashIdx += 8;
        }

        this.hashes[hash(src, anchor - 4)] = anchor - 4;
        this.hashes[hash(src, anchor - 3)] = anchor - 3;
        this.hashes[hash(src, anchor - 2)] = anchor - 2;
        this.hashes[hash(src, anchor - 1)] = anchor - 1;
        srcIdx = anchor;
      }

      // Emit last literals
      final int litLen = (srcIdx0 + count) - anchor;

      if ((dstIdx - dstIdx0) + litLen + tkIdx + mIdx + mLenIdx + litLenIdx
          + ((litLen >= 7) ? 4 : 0) >= count)
        return false;

      if (litLen >= 7) {
        this.tkBuf[tkIdx++] = (byte) (7 << 5);

        if (splitLitLen)
          litLenIdx = emitLength(this.litLenBuf, litLenIdx, litLen - 7);
        else
          dstIdx = emitLength(dst, dstIdx, litLen - 7);
      } else {
        this.tkBuf[tkIdx++] = (byte) (litLen << 5);
      }

      System.arraycopy(src, anchor, dst, dstIdx, litLen);
      dstIdx += litLen;
      final int relDstIdx = dstIdx - dstIdx0;

      if (relDstIdx + tkIdx + mIdx + mLenIdx + litLenIdx >= count)
        return false;

      // Emit buffers: literals + tokens + matches (+ mLen + litLen in bsVersion >= 8)
      Memory.LittleEndian.writeInt32(dst, dstIdx0, relDstIdx);
      Memory.LittleEndian.writeInt32(dst, dstIdx0 + 4, tkIdx);
      Memory.LittleEndian.writeInt32(dst, dstIdx0 + 8, mIdx);

      if (splitLitLen)
        Memory.LittleEndian.writeInt32(dst, dstIdx0 + 12, mLenIdx);

      System.arraycopy(this.tkBuf, 0, dst, dstIdx, tkIdx);
      dstIdx += tkIdx;
      System.arraycopy(this.mBuf, 0, dst, dstIdx, mIdx);
      dstIdx += mIdx;
      System.arraycopy(this.mLenBuf, 0, dst, dstIdx, mLenIdx);
      dstIdx += mLenIdx;

      if (splitLitLen) {
        System.arraycopy(this.litLenBuf, 0, dst, dstIdx, litLenIdx);
        dstIdx += litLenIdx;
      }

      input.index += count;
      output.index = dstIdx;
      return (dstIdx - dstIdx0) <= count - (count / 100);
    }

    @Override
    /**
     * <p>
     * Decodes the provided data in the source slice and puts the result in the destination slice.
     * </p>
     *
     * @param input The source slice of bytes.
     * @param output The destination slice of bytes.
     * @return {@code true} if the decoding was successful, {@code false} otherwise.
     */
    public boolean inverse(SliceByteArray input, SliceByteArray output) {
      if (input.length == 0)
        return true;

      if (input.length < 13)
        return false;

      if ((input.index < 0) || (output.index < 0) || (input.length < 0)
          || ((long) input.index + input.length > input.array.length)
          || (output.index > output.array.length))
        return false;

      // The versioned decoders rely on the caller-provided trailing input
      // padding for readLength() lookahead and direct distance reads.
      if (this.bsVersion < 6)
        return inverseV5(input, output); // old encoding bitstream version < 6

      if (this.bsVersion < 7)
        return inverseV6(input, output);

      if (this.bsVersion < 8)
        return inverseV7(input, output);

      return inverseV8(input, output);
    }

    /**
     * <p>
     * Decodes the provided data in the source slice and puts the result in the destination slice
     * (version 8).
     * </p>
     *
     * @param input The source slice of bytes.
     * @param output The destination slice of bytes.
     * @return {@code true} if the decoding was successful, {@code false} otherwise.
     */
    public boolean inverseV8(SliceByteArray input, SliceByteArray output) {
      if (input.length == 0)
        return true;

      if ((input.index < 0) || (output.index < 0) || (input.length < 0)
          || ((long) input.index + input.length > input.array.length)
          || (output.index > output.array.length))
        return false;

      if (input.length < 17)
        return false;

      if ((input.array.length - input.index < READ_LENGTH_GUARD)
          || (input.length > input.array.length - input.index - READ_LENGTH_GUARD))
        return false;

      final int count = input.length;
      final int srcIdx0 = input.index;
      final int dstIdx0 = output.index;
      final byte[] src = input.array;
      final byte[] dst = output.array;
      final int dstEnd = dst.length - 16;
      final int tkOffset = Memory.LittleEndian.readInt32(src, srcIdx0);
      final int tkLen = Memory.LittleEndian.readInt32(src, srcIdx0 + 4);
      final int mLenB = Memory.LittleEndian.readInt32(src, srcIdx0 + 8);

      if ((tkOffset < 17) || (tkOffset > count) || (tkLen < 0) || (tkLen > count - tkOffset)
          || (mLenB < 0) || (mLenB > count - tkOffset - tkLen))
        return false;

      final int rem = count - tkOffset - tkLen - mLenB;
      final int mLenLen = Memory.LittleEndian.readInt32(src, srcIdx0 + 12);

      if ((mLenLen < 0) || (mLenLen > rem))
        return false;

      int tkIdx = srcIdx0 + tkOffset;
      int mIdx = tkIdx + tkLen;
      int mLenIdx = mIdx + mLenB;
      int litLenIdx = mLenIdx + mLenLen;
      final int tokenEnd = mIdx;
      final int matchEnd = mLenIdx;
      final int mLenEnd = litLenIdx;
      final int srcEnd = tkIdx - 13;
      final int litEnd = tkIdx;
      final int maxDist = ((src[srcIdx0 + 16] & 1) == 0) ? MAX_DISTANCE1 : MAX_DISTANCE2;
      final int minMatch = ((src[srcIdx0 + 16] >> 1) & 0x07) + 2;
      int srcIdx = srcIdx0 + 17;
      int dstIdx = dstIdx0;
      int repd0 = count;
      int repd1 = count;
      SliceByteArray sba1 = new SliceByteArray(src, litLenIdx);
      SliceByteArray sba2 = new SliceByteArray(src, mLenIdx);

      while (true) {
        if (tkIdx >= tokenEnd) {
          input.index = srcIdx;
          output.index = dstIdx;
          return false;
        }

        final int token = src[tkIdx++] & 0xFF;

        // Get match length and distance
        int mLen, dist;
        final int f = token & 0x18;

        if (f == 0) {
          // Repetition distance, read mLen fully outside of token
          mLen = token & 0x03;

          if (mLen == 3) {
            if (mLenIdx >= mLenEnd)
              return false;

            sba2.index = mLenIdx;
            mLen += minMatch + readLength(sba2);
            mLenIdx = sba2.index;

            if (mLenIdx > mLenEnd)
              return false;
          } else {
            mLen += minMatch;
          }

          dist = ((token & 0x04) == 0) ? repd0 : repd1;
        } else {
          // Read mLen remainder (if any) outside of token
          mLen = token & 0x07;

          if (mLen == 7) {
            if (mLenIdx >= mLenEnd)
              return false;

            sba2.index = mLenIdx;
            mLen += minMatch + readLength(sba2);
            mLenIdx = sba2.index;

            if (mLenIdx > mLenEnd)
              return false;
          } else {
            mLen += minMatch;
          }

          final int width = (token >> 3) & 3;

          if (width > matchEnd - mIdx)
            return false;

          final int value = Memory.BigEndian.readInt32(src, mIdx);
          dist = (value >>> (32 - (token & 0x18))) + DIST_BIAS[width];
          mIdx += width;
        }

        if (token >= 32) {
          // Get literal length
          final int litLen;

          if (token >= 0xE0) {
            if (litLenIdx >= srcIdx0 + count) {
              input.index = srcIdx;
              output.index = dstIdx;
              return false;
            }

            sba1.index = litLenIdx;
            litLen = 7 + readLength(sba1);
            litLenIdx = sba1.index;

            if (litLenIdx > srcIdx0 + count)
              return false;
          } else {
            litLen = token >> 5;
          }

          if ((litLen > dstEnd - dstIdx) || (litLen > litEnd - srcIdx)) {
            input.index = srcIdx;
            output.index = dstIdx;
            return false;
          }

          // Emit literals
          if (srcIdx + litLen >= srcEnd) {
            System.arraycopy(src, srcIdx, dst, dstIdx, litLen);
          } else {
            emitLiterals(src, srcIdx, dst, dstIdx, litLen);
          }

          srcIdx += litLen;
          dstIdx += litLen;

          if (srcIdx >= srcEnd)
            break;
        }

        repd1 = repd0;
        repd0 = dist;
        final int mEnd = dstIdx + mLen;
        int ref = dstIdx - dist;

        // Sanity check
        if ((ref < dstIdx0) || (dist > maxDist) || (mEnd > dstEnd)) {
          input.index = srcIdx;
          output.index = dstIdx;
          return false;
        }

        // Copy match
        if (dist >= 16) {
          do {
            // The stream decoder supplies trailing padding for this 16-byte copy,
            // which may write up to 15 bytes past mEnd.
            System.arraycopy(dst, ref, dst, dstIdx, 16);
            ref += 16;
            dstIdx += 16;
          } while (dstIdx < mEnd);
        } else if (dist == 1) {
          Arrays.fill(dst, dstIdx, mEnd, dst[ref]);
        } else {
          for (int i = 0; i < mLen; i++)
            dst[dstIdx + i] = dst[ref + i];
        }

        dstIdx = mEnd;
      }

      output.index = dstIdx;
      input.index = srcIdx0 + count;
      return (srcIdx == litEnd) && (tkIdx == tokenEnd) && (mIdx == matchEnd)
          && (mLenIdx == mLenEnd) && (litLenIdx == srcIdx0 + count);
    }

    /**
     * <p>
     * Decodes the provided data in the source slice and puts the result in the destination slice
     * (version 6).
     * </p>
     *
     * @param input The source slice of bytes.
     * @param output The destination slice of bytes.
     * @return {@code true} if the decoding was successful, {@code false} otherwise.
     */
    public boolean inverseV6(SliceByteArray input, SliceByteArray output) {
      if (input.length == 0)
      return true;

    if ((input.index < 0) || (output.index < 0) || (input.length < 0)
        || ((long) input.index + input.length > input.array.length)
        || (output.index > output.array.length))
      return false;

      if (input.length <= 13)
        return false;

      if ((input.array.length - input.index < READ_LENGTH_GUARD)
          || (input.length > input.array.length - input.index - READ_LENGTH_GUARD))
        return false;

      final int count = input.length;
      final int srcIdx0 = input.index;
      final int dstIdx0 = output.index;
      final byte[] src = input.array;
      final byte[] dst = output.array;
      final int dstEnd = dst.length - 16;
      final int tkLen = Memory.LittleEndian.readInt32(src, srcIdx0);
      final int mIdxLen = Memory.LittleEndian.readInt32(src, srcIdx0 + 4);
      final int mLenLen = Memory.LittleEndian.readInt32(src, srcIdx0 + 8);

      if ((tkLen < 0) || (mIdxLen < 0) || (mLenLen < 0))
        return false;

      if ((tkLen <= 13) || (tkLen > count) || (mIdxLen > count - tkLen) || (mLenLen > count - tkLen - mIdxLen))
        return false;

      int tkIdx = srcIdx0 + tkLen;
      int mIdx = tkIdx + mIdxLen;
      int mLenIdx = mIdx + mLenLen;
      final int tokenEnd = mIdx;
      final int matchEnd = mLenIdx;
      final int srcEnd = tkIdx - 13;
      final int litEnd = tkIdx;
      final int maxDist = ((src[srcIdx0 + 12] & 1) == 0) ? MAX_DISTANCE1 : MAX_DISTANCE2;
      final int minMatch = ((src[srcIdx0 + 12] >> 1) & 0x07) + 2;
      int srcIdx = srcIdx0 + 13;
      int dstIdx = dstIdx0;
      int repd0 = count;
      int repd1 = count;
      SliceByteArray sba1 = new SliceByteArray(src, srcIdx);
      SliceByteArray sba2 = new SliceByteArray(src, mLenIdx);

      while (true) {
        if (tkIdx >= tokenEnd) {
          input.index = srcIdx;
          output.index = dstIdx;
          return false;
        }

        final int token = src[tkIdx++] & 0xFF;

        if (token >= 32) {
          // Get literal length
          sba1.index = srcIdx;
          final int litLen = (token >= 0xE0) ? 7 + readLength(sba1) : token >> 5;
          srcIdx = sba1.index;

          if ((litLen > dstEnd - dstIdx) || (litLen > litEnd - srcIdx)) {
            input.index = srcIdx;
            output.index = dstIdx;
            return false;
          }

          // Emit literals
          if (srcIdx + litLen >= srcEnd) {
            System.arraycopy(src, srcIdx, dst, dstIdx, litLen);
          } else {
            emitLiterals(src, srcIdx, dst, dstIdx, litLen);
          }

          srcIdx += litLen;
          dstIdx += litLen;

          if (srcIdx >= srcEnd)
            break;
        }

        // Get match length and distance
        int mLen, dist;
        final int f = token & 0x18;

        if (f == 0) {
          // Repetition distance, read mLen fully outside of token
          mLen = token & 0x03;

          if (mLen == 3) {
            if (mLenIdx >= srcIdx0 + count)
              return false;

            sba2.index = mLenIdx;
            mLen += minMatch + readLength(sba2);
            mLenIdx = sba2.index;
          } else {
            mLen += minMatch;
          }

          dist = ((token & 0x04) == 0) ? repd0 : repd1;
        } else {
          // Read mLen remainder (if any) outside of token
          mLen = token & 0x07;

          if (mLen == 7) {
            if (mLenIdx >= srcIdx0 + count)
              return false;

            sba2.index = mLenIdx;
            mLen += minMatch + readLength(sba2);
            mLenIdx = sba2.index;
          } else {
            mLen += minMatch;
          }

          if (mIdx >= srcIdx0 + count)
            return false;

          dist = src[mIdx++] & 0xFF;

          if (f == 0x18) {
            dist = (dist << 8) | (src[mIdx++] & 0xFF);
            dist = (dist << 8) | (src[mIdx++] & 0xFF);
          } else if (f == 0x10) {
            dist = (dist << 8) | (src[mIdx++] & 0xFF);
          }
        }

        repd1 = repd0;
        repd0 = dist;
        final int mEnd = dstIdx + mLen;
        int ref = dstIdx - dist;

        // Sanity check
        if ((dist == 0) || (ref < dstIdx0) || (dist > maxDist) || (mEnd > dstEnd)) {
          input.index = srcIdx;
          output.index = dstIdx;
          return false;
        }

        // Copy match
        if (dist >= 16) {
          do {
            // The stream decoder supplies trailing padding for this 16-byte copy,
            // which may write up to 15 bytes past mEnd.
            System.arraycopy(dst, ref, dst, dstIdx, 16);
            ref += 16;
            dstIdx += 16;
          } while (dstIdx < mEnd);
        } else {
          for (int i = 0; i < mLen; i++)
            dst[dstIdx + i] = dst[ref + i];
        }

        dstIdx = mEnd;
      }

      output.index = dstIdx;
      input.index = srcIdx0 + count;
      return (srcIdx == srcEnd + 13) && (tkIdx == tokenEnd) &&
          (mIdx == matchEnd) && (mLenIdx == srcIdx0 + count);
    }

    /**
     * <p>
     * Decodes the provided data in the source slice and puts the result in the destination slice
     * (version 7).
     * </p>
     *
     * @param input The source slice of bytes.
     * @param output The destination slice of bytes.
     * @return {@code true} if the decoding was successful, {@code false} otherwise.
     */
    public boolean inverseV7(SliceByteArray input, SliceByteArray output) {
      if (input.length == 0)
        return true;

      if ((input.index < 0) || (output.index < 0) || (input.length < 0)
          || ((long) input.index + input.length > input.array.length)
          || (output.index > output.array.length))
        return false;

      if (input.length <= 13)
        return false;

      if ((input.array.length - input.index < READ_LENGTH_GUARD)
          || (input.length > input.array.length - input.index - READ_LENGTH_GUARD))
        return false;

      final int count = input.length;
      final int srcIdx0 = input.index;
      final int dstIdx0 = output.index;
      final byte[] src = input.array;
      final byte[] dst = output.array;
      final int dstEnd = dst.length - 16;
      final int tkLen = Memory.LittleEndian.readInt32(src, srcIdx0);
      final int mIdxLen = Memory.LittleEndian.readInt32(src, srcIdx0 + 4);
      final int mLenLen = Memory.LittleEndian.readInt32(src, srcIdx0 + 8);

      if ((tkLen < 0) || (mIdxLen < 0) || (mLenLen < 0))
        return false;

      if ((tkLen <= 13) || (tkLen > count) || (mIdxLen > count - tkLen)
          || (mLenLen > count - tkLen - mIdxLen))
        return false;

      int tkIdx = srcIdx0 + tkLen;
      int mIdx = tkIdx + mIdxLen;
      int mLenIdx = mIdx + mLenLen;
      final int tokenEnd = mIdx;
      final int matchEnd = mLenIdx;
      final int srcEnd = tkIdx - 13;
      final int litEnd = tkIdx;
      final int maxDist = ((src[srcIdx0 + 12] & 1) == 0) ? MAX_DISTANCE1 : MAX_DISTANCE2;
      final int minMatch = ((src[srcIdx0 + 12] >> 1) & 0x07) + 2;
      int srcIdx = srcIdx0 + 13;
      int dstIdx = dstIdx0;
      int repd0 = count;
      int repd1 = count;
      SliceByteArray sba1 = new SliceByteArray(src, srcIdx);
      SliceByteArray sba2 = new SliceByteArray(src, mLenIdx);

      while (true) {
        if (tkIdx >= tokenEnd) {
          input.index = srcIdx;
          output.index = dstIdx;
          return false;
        }

        final int token = src[tkIdx++] & 0xFF;

        if (token >= 32) {
          // Get literal length
          sba1.index = srcIdx;
          final int litLen = (token >= 0xE0) ? 7 + readLength(sba1) : token >> 5;
          srcIdx = sba1.index;

          if ((litLen > dstEnd - dstIdx) || (litLen > litEnd - srcIdx)) {
            input.index = srcIdx;
            output.index = dstIdx;
            return false;
          }

          // Emit literals
          if (srcIdx + litLen >= srcEnd) {
            System.arraycopy(src, srcIdx, dst, dstIdx, litLen);
          } else {
            emitLiterals(src, srcIdx, dst, dstIdx, litLen);
          }

          srcIdx += litLen;
          dstIdx += litLen;

          if (srcIdx >= srcEnd)
            break;
        }

        // Get match length and distance
        int mLen, dist;
        final int f = token & 0x18;

        if (f == 0) {
          // Repetition distance, read mLen fully outside of token
          mLen = token & 0x03;

          if (mLen == 3) {
            if (mLenIdx >= srcIdx0 + count)
              return false;

            sba2.index = mLenIdx;
            mLen += minMatch + readLength(sba2);
            mLenIdx = sba2.index;
          } else {
            mLen += minMatch;
          }

          dist = ((token & 0x04) == 0) ? repd0 : repd1;
        } else {
          // Read mLen remainder (if any) outside of token
          mLen = token & 0x07;

          if (mLen == 7) {
            if (mLenIdx >= srcIdx0 + count)
              return false;

            sba2.index = mLenIdx;
            mLen += minMatch + readLength(sba2);
            mLenIdx = sba2.index;
          } else {
            mLen += minMatch;
          }

          // The distance is stored as dist - 1, dist - 257, or dist - 65793
          // depending on the number of bytes indicated by the token.
          if (mIdx >= srcIdx0 + count)
            return false;

          final int width = (token >> 3) & 3;
          final int value = Memory.BigEndian.readInt32(src, mIdx);
          dist = (value >>> (32 - (token & 0x18))) + DIST_BIAS[width];
          mIdx += width;
        }

        repd1 = repd0;
        repd0 = dist;
        final int mEnd = dstIdx + mLen;
        int ref = dstIdx - dist;

        // Sanity check
        if ((ref < dstIdx0) || (dist > maxDist) || (mEnd > dstEnd)) {
          input.index = srcIdx;
          output.index = dstIdx;
          return false;
        }

        // Copy match
        if (dist >= 16) {
          do {
            // The stream decoder supplies trailing padding for this 16-byte copy,
            // which may write up to 15 bytes past mEnd.
            System.arraycopy(dst, ref, dst, dstIdx, 16);
            ref += 16;
            dstIdx += 16;
          } while (dstIdx < mEnd);
        } else {
          for (int i = 0; i < mLen; i++)
            dst[dstIdx + i] = dst[ref + i];
        }

        dstIdx = mEnd;
      }

      output.index = dstIdx;
      input.index = srcIdx0 + count;
      return (srcIdx == srcEnd + 13) && (tkIdx == tokenEnd) &&
          (mIdx == matchEnd) && (mLenIdx == srcIdx0 + count);
    }

    /**
     * <p>
     * Decodes the provided data in the source slice and puts the result in the destination slice
     * (version 5).
     * </p>
     *
     * @param input The source slice of bytes.
     * @param output The destination slice of bytes.
     * @return {@code true} if the decoding was successful, {@code false} otherwise.
     */
    public boolean inverseV5(SliceByteArray input, SliceByteArray output) {
      if (input.length == 0)
      return true;

    if ((input.index < 0) || (output.index < 0) || (input.length < 0)
        || ((long) input.index + input.length > input.array.length)
        || (output.index > output.array.length))
      return false;

      if (input.length <= 13)
        return false;

      if ((input.array.length - input.index < READ_LENGTH_GUARD)
          || (input.length > input.array.length - input.index - READ_LENGTH_GUARD))
        return false;

      final int count = input.length;
      final int srcIdx0 = input.index;
      final int dstIdx0 = output.index;
      final byte[] src = input.array;
      final byte[] dst = output.array;
      final int dstEnd = dst.length;
      final int tkLen = Memory.LittleEndian.readInt32(src, srcIdx0);
      final int mIdxLen = Memory.LittleEndian.readInt32(src, srcIdx0 + 4);
      final int mLenLen = Memory.LittleEndian.readInt32(src, srcIdx0 + 8);

      if ((tkLen < 0) || (mIdxLen < 0) || (mLenLen < 0))
        return false;

      if ((tkLen <= 13) || (tkLen > count) || (mIdxLen > count - tkLen) || (mLenLen > count - tkLen - mIdxLen))
        return false;

      int tkIdx = srcIdx0 + tkLen;
      int mIdx = tkIdx + mIdxLen;
      int mLenIdx = mIdx + mLenLen;
      final int tokenEnd = mIdx;
      final int matchEnd = mLenIdx;
      final int srcEnd = tkIdx - 13;
      final int litEnd = tkIdx;
      final int mFlag = src[srcIdx0 + 12] & 1;
      final int maxDist = (mFlag == 0) ? MAX_DISTANCE1 : MAX_DISTANCE2;
      final int mmIdx = (src[srcIdx0 + 12] >> 1) & 0x03;
      final int[] MIN_MATCHES = {MIN_MATCH4, MIN_MATCH9, MIN_MATCH6, MIN_MATCH6};
      final int minMatch = MIN_MATCHES[mmIdx];
      int srcIdx = srcIdx0 + 13;
      int dstIdx = dstIdx0;
      int repd0 = 0;
      int repd1 = 0;
      SliceByteArray sba1 = new SliceByteArray(src, srcIdx);
      SliceByteArray sba2 = new SliceByteArray(src, mLenIdx);

      while (true) {
        if (tkIdx >= tokenEnd) {
          input.index = srcIdx;
          output.index = dstIdx;
          return false;
        }

        final int token = src[tkIdx++] & 0xFF;

        if (token >= 32) {
          // Get literal length
          sba1.index = srcIdx;
          final int litLen = (token >= 0xE0) ? 7 + readLength(sba1) : token >> 5;
          srcIdx = sba1.index;

          if ((litLen > dstEnd - dstIdx) || (litLen > litEnd - srcIdx)) {
            input.index = srcIdx;
            output.index = dstIdx;
            return false;
          }

          // Emit literals
          if (dstIdx + litLen >= dstEnd) {
            System.arraycopy(src, srcIdx, dst, dstIdx, litLen);
          } else {
            emitLiterals(src, srcIdx, dst, dstIdx, litLen);
          }

          srcIdx += litLen;
          dstIdx += litLen;

          if (srcIdx >= srcEnd)
            break;
        }

        // Get match length and distance
        int mLen = token & 0x0F;
        int dist;

        if (mLen == 15) {
          // Repetition distance, read mLen fully outside of token
          if (mLenIdx >= srcIdx0 + count)
            return false;

          sba2.index = mLenIdx;
          mLen = minMatch + readLength(sba2);
          mLenIdx = sba2.index;
          dist = ((token & 0x10) == 0) ? repd0 : repd1;
        } else {
          if (mLen == 14) {
            // Read mLen remainder (if any) outside of token
            if (mLenIdx >= srcIdx0 + count)
              return false;

            sba2.index = mLenIdx;
            mLen = 14 + readLength(sba2);
            mLenIdx = sba2.index;
          }

          mLen += minMatch;
          if (mIdx >= srcIdx0 + count)
            return false;

          dist = src[mIdx++] & 0xFF;

          if (mFlag != 0)
            dist = (dist << 8) | (src[mIdx++] & 0xFF);

          if ((token & 0x10) != 0)
            dist = (dist << 8) | (src[mIdx++] & 0xFF);
        }

        repd1 = repd0;
        repd0 = dist;
        final int mEnd = dstIdx + mLen;
        int ref = dstIdx - dist;

        // Sanity check
        if ((dist == 0) || (ref < dstIdx0) || (dist > maxDist) || (mEnd > dstEnd)) {
          input.index = srcIdx;
          output.index = dstIdx;
          return false;
        }

        // Copy match
        if (dist >= 16) {
          do {
            // The stream decoder supplies trailing padding for this 16-byte copy,
            // which may write up to 15 bytes past mEnd.
            System.arraycopy(dst, ref, dst, dstIdx, 16);
            ref += 16;
            dstIdx += 16;
          } while (dstIdx < mEnd);
        } else {
          for (int i = 0; i < mLen; i++)
            dst[dstIdx + i] = dst[ref + i];
        }

        dstIdx = mEnd;
      }

      output.index = dstIdx;
      input.index = srcIdx0 + count;
      return (srcIdx == srcEnd + 13) && (tkIdx == tokenEnd) &&
          (mIdx == matchEnd) && (mLenIdx == srcIdx0 + count);
    }

    private int hash(long value) {
      if (this.extra == true)
        return (int) (((value << HASH_LSHIFT2) * HASH_SEED) >>> HASH_RSHIFT2);

      return (int) (((value << HASH_LSHIFT1) * HASH_SEED) >>> HASH_RSHIFT1);
    }

    private int hash(byte[] block, int idx) {
      return hash(Memory.LittleEndian.readLong64(block, idx));
    }

    /**
     * <p>
     * Copies 8 bytes from source to destination.
     * </p>
     *
     * @param src The source byte array.
     * @param srcIdx The starting index in the source array.
     * @param dst The destination byte array.
     * @param dstIdx The starting index in the destination array.
     */
    private static void arrayChunkCopy(byte[] src, int srcIdx, byte[] dst, int dstIdx) {
      dst[dstIdx] = src[srcIdx];
      dst[dstIdx + 1] = src[srcIdx + 1];
      dst[dstIdx + 2] = src[srcIdx + 2];
      dst[dstIdx + 3] = src[srcIdx + 3];
      dst[dstIdx + 4] = src[srcIdx + 4];
      dst[dstIdx + 5] = src[srcIdx + 5];
      dst[dstIdx + 6] = src[srcIdx + 6];
      dst[dstIdx + 7] = src[srcIdx + 7];
    }

    /**
     * <p>
     * Emits literals from source to destination.
     * </p>
     *
     * @param src The source byte array.
     * @param srcIdx The starting index in the source array.
     * @param dst The destination byte array.
     * @param dstIdx The starting index in the destination array.
     * @param len The number of literals to emit.
     */
    private static void emitLiterals(byte[] src, int srcIdx, byte[] dst, int dstIdx, int len) {
      System.arraycopy(src, srcIdx, dst, dstIdx, len);
    }

    @Override
    /**
     * <p>
     * Returns the maximum length of the encoded data for a given source length.
     * </p>
     *
     * @param srcLen The length of the source data.
    * @return The maximum length of the encoded data.
    */
    public int getMaxEncodedLength(int srcLen) {
      // Keep the same four-byte tail as the other LZ implementations.
      return ((srcLen <= 1024) ? srcLen + 16 : srcLen + (srcLen / 64)) + READ_LENGTH_GUARD;
    }
  }

  /**
   * <p>
   * Implementation of a byte oriented LZF codec. This format is intended to be used without an
   * entropy stage.
   * </p>
   */
  static final class LZFCodec implements ByteTransform {
    private static final int HASH_LOG = 18;
    private static final int SHORT_HASH_LOG = 15;
    private static final int MIN_MATCH = 4;
    private static final int MIN_DISTANCE = 8;
    private static final int MAX_DISTANCE = (1 << 26) - 2;
    private static final int MAX_MATCH = 65793;
    private static final int TAIL = 18;
    private static final int MIN_BLOCK_LENGTH = 6 + TAIL;
    // With 8 tag bits in 32-bit hashes[], storing (pos + 1) fits up to 2^24 - 1.
    // Since anchor <= count - TAIL (count - 18), blocks up to 16 MiB never overflow.
    private static final int MAX_TAGGED_BLOCK = 1 << 24;
    private static final int POS_MASK = 0x00FFFFFF;
    private static final int TAG_MASK = 0xFF000000;

    private int[] hashes;
    private int[] shortHashes;

    LZFCodec() {
      this.hashes = new int[0];
      this.shortHashes = new int[0];
    }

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

      if ((count < MIN_BLOCK_LENGTH) || (output.length - output.index < getMaxEncodedLength(count)))
        return false;

      int hashLog = HASH_LOG;
      int shortLog = SHORT_HASH_LOG;

      if (count <= 2048) {
        hashLog = 12;
        shortLog = 11;
      } else if (count <= 16384) {
        hashLog = 15;
        shortLog = 13;
      } else if (count <= 131072) {
        hashLog = 17;
        shortLog = 14;
      }

      final int hashSize = 1 << hashLog;

      if (this.hashes.length < hashSize)
        this.hashes = new int[hashSize];

      final int shortSize = 1 << shortLog;

      if (this.shortHashes.length < shortSize)
        this.shortHashes = new int[shortSize];

      final int encoded = (count <= MAX_TAGGED_BLOCK)
          ? forwardLoop(this.hashes, this.shortHashes, input.array, input.index, output.array,
              output.index, count, hashLog, shortLog, true)
          : forwardLoop(this.hashes, this.shortHashes, input.array, input.index, output.array,
              output.index, count, HASH_LOG, SHORT_HASH_LOG, false);

      if (encoded == 0)
        return false;

      input.index += count;
      output.index += encoded;
      return true;
    }

    private static int forwardLoop(int[] hashes, int[] shortHashes, byte[] src, int srcIdx0,
        byte[] dst, int dstIdx0, int count, int hashLog, int shortLog, boolean useTag) {
      final int hashSize = 1 << hashLog;
      final int shortSize = 1 << shortLog;
      final int hashShift = 64 - hashLog;
      final int tagShift = 32 - hashLog;
      final int shortShift = 64 - shortLog;
      final int shortTagShift = 32 - shortLog;

      java.util.Arrays.fill(hashes, 0, hashSize, useTag ? 0 : -1);
      java.util.Arrays.fill(shortHashes, 0, shortSize, useTag ? 0 : -1);

      final int srcEnd = count - TAIL;
      final int maxDistance = (srcEnd < 4 * 262144) ? 262151 : MAX_DISTANCE;
      int pos = 0;
      int anchor = 0;
      int encoded = 5;
      int repeat = 0;
      int repStreak = 0;
      int misses = 0;

      while (pos < srcEnd - 6) {
        int ref = -1;
        int length = 0;
        final int startPos = pos;
        final long currentWord = Memory.LittleEndian.readLong64(src, srcIdx0 + pos);
        final int h;
        final int candidate;
        final boolean tagOk0;
        final int store0;

        if (useTag) {
          final long prod0 = hashProduct(currentWord);
          h = (int) (prod0 >>> hashShift);
          final int tag0 = (int) (prod0 >>> tagShift) & TAG_MASK;
          final int entry0 = hashes[h];
          tagOk0 = ((entry0 & TAG_MASK) == tag0);
          // Empty slot is 0, so (0 & POS_MASK) - 1 yields -1 without a branch.
          candidate = (entry0 & POS_MASK) - 1;
          store0 = tag0 | (pos + 1);
        } else {
          h = (int) (hashProduct(currentWord) >>> hashShift);
          candidate = hashes[h];
          tagOk0 = true;
          store0 = pos;
        }

        final int pos1 = startPos + 1;
        final long nextWord = currentWord >>> 8;
        boolean isRepeat = false;
        boolean matchAtPos1 = false;
        // Use the pos+1 bound for both searches to avoid recomputing it.
        final int remaining = srcEnd - startPos;
        final int maxMatch = Math.min(remaining - 1, MAX_MATCH);

        // Try the repeat distance at the current and next positions before hash lookups.
        if ((repeat >= MIN_DISTANCE) && (repeat <= startPos)
            && equal4(src, srcIdx0 + startPos, srcIdx0 + startPos - repeat)) {
          if (pos - candidate >= MIN_DISTANCE)
            hashes[h] = store0;

          ref = startPos - repeat;
          isRepeat = true;
        } else if ((repeat >= MIN_DISTANCE) && (repeat <= pos1)
            && equal4(src, srcIdx0 + pos1, srcIdx0 + pos1 - repeat)) {
          if (pos - candidate >= MIN_DISTANCE)
            hashes[h] = store0;

          pos = pos1;
          ref = pos1 - repeat;
          isRepeat = true;
          matchAtPos1 = true;
        } else {
          final int candidateDistance = pos - candidate;
          final boolean prefixMatch = tagOk0 && (candidate >= 0) && (candidateDistance <= maxDistance)
              && equals6(currentWord, src, srcIdx0 + candidate);

          if (!prefixMatch) {
            // Keep a matching candidate while it is too close to encode; later
            // positions may use it once its distance reaches MIN_DISTANCE.
            hashes[h] = store0;
          } else if (candidateDistance >= MIN_DISTANCE) {
            hashes[h] = store0;
            ref = candidate;
            length = findMatch(src, srcIdx0 + pos, srcIdx0 + ref, maxMatch, 6);
          }

          // Fall back to the smaller 4-byte hash table when the 6-byte table misses.
          if (ref < 0) {
            final int hs;
            final int candS;
            final boolean tagOkS;
            final int storeS;

            if (useTag) {
              final long prodS = hash4Product(currentWord);
              hs = (int) (prodS >>> shortShift);
              final int tagS = (int) (prodS >>> shortTagShift) & TAG_MASK;
              final int entryS = shortHashes[hs];
              tagOkS = ((entryS & TAG_MASK) == tagS);
              candS = (entryS & POS_MASK) - 1;
              storeS = tagS | (pos + 1);
            } else {
              hs = (int) (hash4Product(currentWord) >>> shortShift);
              candS = shortHashes[hs];
              tagOkS = true;
              storeS = pos;
            }

            final int distS = pos - candS;
            final boolean hitS = tagOkS && (candS >= 0) && (distS <= maxDistance)
                && equal4(src, srcIdx0 + pos, srcIdx0 + candS);

            if (!hitS) {
              shortHashes[hs] = storeS;
            } else if (distS >= MIN_DISTANCE) {
              shortHashes[hs] = storeS;

              // A 3-byte distance token takes 4 bytes, so require at least 5 matching bytes.
              if ((distS < 262152) || (src[srcIdx0 + pos + 4] == src[srcIdx0 + candS + 4]))
                ref = candS;
            }
          }

          if (ref < 0) {
            pos = pos + 1 + (misses >> 5);
            misses++;
            continue;
          }
        }

        if (length == 0)
          length = findMatch(src, srcIdx0 + pos, srcIdx0 + ref, maxMatch, MIN_MATCH);

        // If startPos also has a valid hash candidate, prefer it when it yields a longer match.
        if (matchAtPos1) {
          final int candidateDistance = startPos - candidate;

          if (tagOk0 && (candidate >= 0) && (candidateDistance >= MIN_DISTANCE)
              && (candidateDistance <= maxDistance)
              && equal4(src, srcIdx0 + startPos + length - 3, srcIdx0 + candidate + length - 3)
              && equals6(currentWord, src, srcIdx0 + candidate)) {
            final int length0 = findMatch(src, srcIdx0 + startPos, srcIdx0 + candidate, maxMatch, 6);

            if (length0 > length + 1) {
              pos = startPos;
              ref = candidate;
              length = length0;
              isRepeat = false;
              matchAtPos1 = false;
            }
          }
        }

        // Probe the next position (6-byte table first, then 4-byte table) and prefer
        // a competing match that justifies any extra distance or literal-header bytes.
        if (length < remaining) {
          final int h1;
          final int candidate1;
          final boolean tagOk1;
          final int store1;

          if (useTag) {
            final long prod1 = hashProduct(nextWord);
            h1 = (int) (prod1 >>> hashShift);
            final int tag1 = (int) (prod1 >>> tagShift) & TAG_MASK;
            final int entry1 = hashes[h1];
            tagOk1 = ((entry1 & TAG_MASK) == tag1);
            candidate1 = (entry1 & POS_MASK) - 1;
            store1 = tag1 | (pos1 + 1);
          } else {
            h1 = (int) (hashProduct(nextWord) >>> hashShift);
            candidate1 = hashes[h1];
            tagOk1 = true;
            store1 = pos1;
          }

          final int candidateDistance1 = pos1 - candidate1;

          // Hash entries always refer to previously scanned positions.
          final boolean prefixMatch1 = tagOk1 && (candidate1 >= 0) && (candidateDistance1 <= maxDistance)
              && equals6(nextWord, src, srcIdx0 + candidate1);
          int bestC1 = -1;

          if (candidateDistance1 >= MIN_DISTANCE) {
            hashes[h1] = store1;

            // Test the last four bytes before extending a competing match.
            if (prefixMatch1 && equal4(src, srcIdx0 + pos1 + length - 3,
                srcIdx0 + candidate1 + length - 3))
              bestC1 = candidate1;
          } else if (!prefixMatch1) {
            // Keep a matching candidate while it is too close to encode;
            // later positions may use it once its distance reaches MIN_DISTANCE.
            hashes[h1] = store1;
          }

          if (bestC1 < 0) {
            final int hs1;
            final int candS1;
            final boolean tagOkS1;
            final int storeS1;

            if (useTag) {
              final long prodS1 = hash4Product(nextWord);
              hs1 = (int) (prodS1 >>> shortShift);
              final int tagS1 = (int) (prodS1 >>> shortTagShift) & TAG_MASK;
              final int entryS1 = shortHashes[hs1];
              tagOkS1 = ((entryS1 & TAG_MASK) == tagS1);
              candS1 = (entryS1 & POS_MASK) - 1;
              storeS1 = tagS1 | (pos1 + 1);
            } else {
              hs1 = (int) (hash4Product(nextWord) >>> shortShift);
              candS1 = shortHashes[hs1];
              tagOkS1 = true;
              storeS1 = pos1;
            }

            final int distS1 = pos1 - candS1;
            final boolean hitS1 = tagOkS1 && (candS1 >= 0) && (distS1 <= maxDistance)
                && equal4(src, srcIdx0 + pos1, srcIdx0 + candS1);

            if (distS1 >= MIN_DISTANCE) {
              shortHashes[hs1] = storeS1;

              if (hitS1 && equal4(src, srcIdx0 + pos1 + length - 3,
                  srcIdx0 + candS1 + length - 3))
                bestC1 = candS1;
            } else if (!hitS1) {
              shortHashes[hs1] = storeS1;
            }
          }

          if (bestC1 >= 0) {
            final int length1 = findMatch(src, srcIdx0 + pos1, srcIdx0 + bestC1, maxMatch, MIN_MATCH);
            boolean take1 = (length1 > length + 3);

            if (!take1) {
              final int v0 = (pos - ref) - MIN_DISTANCE;
              final int w0 = isRepeat ? 0 : ((v0 < 1024) ? 1 : ((v0 < 262144) ? 2 : 3));
              final int d1 = pos1 - bestC1;
              final int v1 = d1 - MIN_DISTANCE;
              final int w1 = (d1 == repeat) ? 0
                  : ((v1 < 1024) ? 1 : ((v1 < 262144) ? 2 : 3));
              final int penalty = ((w1 > w0) ? w1 - w0 : 0)
                  + (((pos == anchor) && !matchAtPos1) ? 1 : 0);
              take1 = (length1 > length + penalty);
            }

            if (take1) {
              pos = pos1;
              ref = bestC1;
              length = length1;
            }
          }
        }

        while ((pos > anchor) && (ref > 0) && (src[srcIdx0 + pos - 1] == src[srcIdx0 + ref - 1])
            && (length < MAX_MATCH)) {
          pos--;
          ref--;
          length++;
        }

        final int literals = pos - anchor;

        // Token bits    Meaning
        // 000LLLLL      For tokens 0x00..0x1E, literal count = LLLLL + 1 (1..31 bytes).
        //               Token 0x1F is followed by an encoded length N for 32 + N literals.
        // 0010MMMM      Repeat-distance match.
        // 0011MMMM      1 literal byte followed immediately by a repeat-distance match.
        // FFDDMMMM      Explicit-distance match (FF=01,10,11); FF selects
        //               1-3 distance bytes and DD holds the low two bits of (distance - 8).
        // For either match type, MMMM=0..14 means length 4..18; MMMM=15
        // adds an extension for (length - 19).
        final int lenExtra = length - MIN_MATCH;
        final int lenNibble = (lenExtra < 15) ? lenExtra : 15;
        final int distance = pos - ref;

        if ((literals == 1) && (distance == repeat)) {
          // Fused 1-literal + repeat match token 0011MMMM.
          dst[dstIdx0 + encoded++] = (byte) (0x30 | lenNibble);
          dst[dstIdx0 + encoded++] = src[srcIdx0 + anchor];
          repStreak++;
        } else {
          if (literals > 0) {
            if (literals < 32) {
              dst[dstIdx0 + encoded++] = (byte) (literals - 1);
            } else {
              if (literals >= (1 << 24))
                return 0;

              dst[dstIdx0 + encoded++] = (byte) 0x1F;
              encoded += writeLength(dst, dstIdx0 + encoded, literals - 32);
            }

            System.arraycopy(src, srcIdx0 + anchor, dst, dstIdx0 + encoded, literals);
            encoded += literals;
          }

          if (distance == repeat) {
            // Repeat match token 0010MMMM: reuse the last match distance.
            // The fixed prefix is a type marker, not encoded distance bits.
            dst[dstIdx0 + encoded++] = (byte) (0x20 | lenNibble);
            repStreak++;
          } else {
            // Pack (distance - 8): low two bits in DD, remaining bits in
            // 1/2/3 little-endian bytes. One byte covers distances 8..1031;
            // two cover 1032..262151; larger distances use three bytes.
            final int value = distance - MIN_DISTANCE;
            final int width = (value < 1024) ? 1 : ((value < 262144) ? 2 : 3);
            final int encodedDistance = value >>> 2;
            dst[dstIdx0 + encoded++] = (byte) ((width << 6) | ((value & 3) << 4) | lenNibble);
            dst[dstIdx0 + encoded++] = (byte) encodedDistance;

            if (width > 1)
              dst[dstIdx0 + encoded++] = (byte) (encodedDistance >>> 8);

            if (width > 2)
              dst[dstIdx0 + encoded++] = (byte) (encodedDistance >>> 16);

            repeat = distance;
            repStreak = 0;
          }
        }

        if (lenNibble == 15)
          encoded += writeLength(dst, dstIdx0 + encoded, lenExtra - 15);

        anchor = pos + length;

        if (repStreak <= 2) {
          final long startWord = Memory.LittleEndian.readLong64(src, srcIdx0 + pos + 2);
          storeHash(hashes, startWord, hashShift, tagShift, pos + 2, useTag, false);
          storeHash(shortHashes, startWord, shortShift, shortTagShift, pos + 2, useTag, true);

          if (length >= 6) {
            storeHash(hashes, startWord >>> 8, hashShift, tagShift, pos + 3, useTag, false);
            storeHash(hashes, startWord >>> 16, hashShift, tagShift, pos + 4, useTag, false);
          }

          if (length > 24) {
            final int step = 6 + (length >> 4);

            for (int p = pos + 6; p < anchor - 4; p += step) {
              final long w = Memory.LittleEndian.readLong64(src, srcIdx0 + p);
              storeHash(hashes, w, hashShift, tagShift, p, useTag, false);
              storeHash(shortHashes, w, shortShift, shortTagShift, p, useTag, true);
            }
          }

          final long tailWord = Memory.LittleEndian.readLong64(src, srcIdx0 + anchor - 4);
          storeHash(hashes, tailWord, hashShift, tagShift, anchor - 4, useTag, false);
          storeHash(hashes, tailWord >>> 8, hashShift, tagShift, anchor - 3, useTag, false);
          storeHash(hashes, tailWord >>> 16, hashShift, tagShift, anchor - 2, useTag, false);
          final long w1 = Memory.LittleEndian.readLong64(src, srcIdx0 + anchor - 1);
          storeHash(hashes, w1, hashShift, tagShift, anchor - 1, useTag, false);
          storeHash(shortHashes, tailWord >>> 16, shortShift, shortTagShift, anchor - 2, useTag, true);
          storeHash(shortHashes, w1, shortShift, shortTagShift, anchor - 1, useTag, true);
        } else if (length > 24) {
          final int step = 6 + (length >> 4);

          for (int p = pos + 2; p < anchor; p += step)
            storeHash(hashes, Memory.LittleEndian.readLong64(src, srcIdx0 + p), hashShift, tagShift,
                p, useTag, false);
        }

        pos = anchor;
        misses = 0;
      }

      final int literals = count - anchor;

      if (literals < 32) {
        dst[dstIdx0 + encoded++] = (byte) (literals - 1);
      } else {
        if (literals >= (1 << 24))
          return 0;

        dst[dstIdx0 + encoded++] = (byte) 0x1F;
        encoded += writeLength(dst, dstIdx0 + encoded, literals - 32);
      }

      System.arraycopy(src, srcIdx0 + anchor, dst, dstIdx0 + encoded, literals);
      encoded += literals;

      if (encoded > count - count / 100)
        return 0;

      Memory.LittleEndian.writeInt32(dst, dstIdx0, count);
      dst[dstIdx0 + 4] = (byte) (0x20 | ((MIN_MATCH - 2) << 1) | ((maxDistance == MAX_DISTANCE) ? 1 : 0));
      return encoded;
    }

    @Override
    public boolean inverse(SliceByteArray input, SliceByteArray output) {
      if (input.length == 0)
        return true;

      if ((input.index < 0) || (output.index < 0) || (input.length < 0)
          || ((long) input.index + input.length > input.array.length)
          || (output.index > output.array.length))
        return false;

      if ((input.array == output.array) || (input.length < 6))
        return false;

      final int count = input.length;
      final int srcIdx0 = input.index;
      final int dstIdx0 = output.index;
      final byte[] src = input.array;
      final byte[] dst = output.array;
      final int size = Memory.LittleEndian.readInt32(src, srcIdx0);

      if ((size < MIN_BLOCK_LENGTH) || (size > output.length - dstIdx0))
        return false;

      final int flags = src[srcIdx0 + 4] & 0xFF;

      if ((flags & 0xC0) != 0)
        return false;

      final boolean fusedRep1 = (flags & 0x20) != 0;
      final int matchBase = fusedRep1 ? 0x20 : 0x30;
      final int extLitTok = fusedRep1 ? 0x1F : 0x2F;
      final int extLitBase = fusedRep1 ? 32 : 48;
      final int minMatch = ((flags >>> 1) & 15) + 2;
      final int maxDistance = ((flags & 1) != 0) ? MAX_DISTANCE : 262151;
      final int end = srcIdx0 + count;
      final int oend = dstIdx0 + size;
      final int oLimit = oend - TAIL;
      final int oSafe64 = (size >= 64) ? oend - 64 : dstIdx0;
      final SliceByteArray cursor = new SliceByteArray(src, srcIdx0 + 5);
      int ip = cursor.index;
      int op = dstIdx0;
      int repeat = 0;
      int token = src[ip++] & 0xFF;

      while (true) {
        // Standalone literal tokens: 0..extLitBase-2 encode lengths 1..extLitBase-1;
        // extLitTok extends from extLitBase.
        // Repeat: 0010MMMM / 0011MMMM (with 1 fused literal when fusedRep1 is set).
        // Explicit distance: FFDDMMMM (FF = 1..3).
        if (token < matchBase) {
          int literals = token + 1;

          if ((token < 16) && (oend - op >= 16 + TAIL) && (end - ip >= 16 + TAIL)) {
            System.arraycopy(src, ip, dst, op, 16);
            op += literals;
            ip += literals;
            // A literal run is normally followed immediately by a match token; skip loop re-dispatch.
            token = src[ip++] & 0xFF;

            if (token < matchBase)
              continue;
          } else {
            if (token == extLitTok) {
              cursor.index = ip;
              final int extra = readLength(cursor, end);

              if (extra < 0)
                return false;

              ip = cursor.index;
              literals = extLitBase + extra;
            }

            if (literals == end - ip) {
              if ((literals < TAIL) || (literals != oend - op))
                return false;

              System.arraycopy(src, ip, dst, op, literals);
              input.index += count;
              output.index += size;
              return true;
            }

            if ((literals > end - ip - TAIL) || (literals > oLimit - op))
              return false;

            System.arraycopy(src, ip, dst, op, literals);
            ip += literals;
            op += literals;

            if (ip >= end)
              return false;

            token = src[ip++] & 0xFF;

            if (token < matchBase)
              continue;
          }
        }

        int distance = repeat;
        final int width = token >>> 6;

        if (width != 0) {
          if (width > end - ip)
            return false;

          int value = src[ip++] & 0xFF;

          if (width > 1)
            value |= (src[ip++] & 0xFF) << 8;

          if (width > 2)
            value |= (src[ip++] & 0xFF) << 16;

          distance = ((value << 2) | ((token >>> 4) & 3)) + MIN_DISTANCE;
        } else if (fusedRep1 && ((token & 0x10) != 0)) {
          // 0x30..0x3F: 1 literal byte followed immediately by a repeat match.
          if ((ip >= end) || (op >= oLimit))
            return false;

          dst[op++] = src[ip++];
        }

        int length = token & 15;

        if ((distance < MIN_DISTANCE) || (distance > maxDistance) || (distance > op - dstIdx0))
          return false;

        if (length == 15) {
          cursor.index = ip;
          final int extra = readLength(cursor, end);

          if (extra < 0)
            return false;

          ip = cursor.index;
          length += extra;
        }

        length += minMatch;

        if (length > oLimit - op)
          return false;

        int ref = op - distance;
        repeat = distance;

        // For matches up to 20 bytes, a fixed 20-byte copy is safe
        // because length >= 2 and length <= oend - op - 18 imply op + 20 <= oend.
        if (length <= 20) {
          if (distance >= 16) {
            System.arraycopy(dst, ref, dst, op, 16);
            System.arraycopy(dst, ref + 16, dst, op + 16, 4);
          } else {
            System.arraycopy(dst, ref, dst, op, 8);
            System.arraycopy(dst, ref + 8, dst, op + 8, 8);
            System.arraycopy(dst, ref + 16, dst, op + 16, 4);
          }

          op += length;
        } else {
          final int mEnd = op + length;

          if (distance >= 16) {
            if (mEnd <= oSafe64) {
              do {
                System.arraycopy(dst, ref, dst, op, 16);
                System.arraycopy(dst, ref + 16, dst, op + 16, 16);
                System.arraycopy(dst, ref + 32, dst, op + 32, 16);
                System.arraycopy(dst, ref + 48, dst, op + 48, 16);
                op += 64;
                ref += 64;
              } while (op < mEnd);
            } else {
              do {
                System.arraycopy(dst, ref, dst, op, 16);
                op += 16;
                ref += 16;
              } while (op < mEnd);
            }
          } else {
            do {
              System.arraycopy(dst, ref, dst, op, 8);
              op += 8;
              ref += 8;
            } while (op < mEnd);
          }

          op = mEnd;
        }

        if (ip >= end)
          break;

        token = src[ip++] & 0xFF;
      }

      return false;
    }

    private static long hashProduct(long value) {
      return (value << 16) * 0xCF1BBCDCB7A56463L;
    }

    private static long hash4Product(long value) {
      return (value << 32) * 0xCF1BBCDCB7A56463L;
    }

    private static void storeHash(int[] hashes, long value, int hashShift, int tagShift, int pos,
        boolean useTag, boolean isShort) {
      final long prod = isShort ? hash4Product(value) : hashProduct(value);

      if (useTag) {
        final int tag = (int) (prod >>> tagShift) & TAG_MASK;
        hashes[(int) (prod >>> hashShift)] = tag | (pos + 1);
      } else {
        hashes[(int) (prod >>> hashShift)] = pos;
      }
    }

    private static boolean equals6(long value, byte[] src, int idx) {
      return ((value ^ Memory.LittleEndian.readLong64(src, idx)) & 0x0000FFFFFFFFFFFFL) == 0;
    }

    private static boolean equal4(byte[] src, int idx1, int idx2) {
      return Memory.LittleEndian.readInt32(src, idx1) == Memory.LittleEndian.readInt32(src, idx2);
    }

    private static int findMatch(byte[] src, int pos, int ref, int limit, int startLen) {
      int length = startLen;

      while (length + 8 <= limit) {
        final long diff = Memory.LittleEndian.readLong64(src, pos + length)
            ^ Memory.LittleEndian.readLong64(src, ref + length);

        if (diff != 0)
          return length + (Long.numberOfTrailingZeros(diff) >>> 3);

        length += 8;
      }

      while ((length < limit) && (src[pos + length] == src[ref + length]))
        length++;

      return length;
    }

    private static int writeLength(byte[] dst, int idx, int length) {
      if (length < 254) {
        dst[idx] = (byte) length;
        return 1;
      }

      if (length < 65790) {
        final int value = length - 254;
        dst[idx] = (byte) 254;
        dst[idx + 1] = (byte) (value >>> 8);
        dst[idx + 2] = (byte) value;
        return 3;
      }

      final int value = length - 255;
      dst[idx] = (byte) 255;
      dst[idx + 1] = (byte) (value >>> 16);
      dst[idx + 2] = (byte) (value >>> 8);
      dst[idx + 3] = (byte) value;
      return 4;
    }

    private static int readLength(SliceByteArray input, int end) {
      int idx = input.index;

      if (idx >= end)
        return -1;

      int length = input.array[idx++] & 0xFF;

      if (length < 254) {
        input.index = idx;
        return length;
      }

      if (length == 254) {
        if (end - idx < 2)
          return -1;

        length += ((input.array[idx++] & 0xFF) << 8);
        length += input.array[idx++] & 0xFF;
      } else {
        if (end - idx < 3)
          return -1;

        length += ((input.array[idx++] & 0xFF) << 16);
        length += ((input.array[idx++] & 0xFF) << 8);
        length += input.array[idx++] & 0xFF;
      }

      input.index = idx;
      return length;
    }

    @Override
    public int getMaxEncodedLength(int srcLen) {
      return (srcLen <= 1024) ? srcLen + 32 : srcLen + (srcLen / 64) + 32;
    }
  }

  /**
   * <p>
   * Implementation of a byte oriented LZP codec.
   * </p>
   */

  static final class LZPCodec implements ByteTransform {
    private static final int HASH_SEED = 0x7FEB352D;
    private static final int HASH_LOG = 16;
    private static final int HASH_SHIFT = 32 - HASH_LOG;
    private static final int MIN_MATCH96 = 96;
    private static final int MIN_MATCH64 = 64;
    private static final int MIN_BLOCK_LENGTH = 128;
    private static final int MATCH_FLAG = 0xFC;

    private int[] hashes;
    private final int bsVersion;

    /**
     * <p>
     * Creates a new {@link LZPCodec} instance.
     * </p>
     */
    public LZPCodec() {
      this(null);
    }

    public LZPCodec(Map<String, Object> ctx)
    /**
     * <p>
     * Creates a new {@link LZPCodec} instance with the given context.
     * </p>
     *
     * @param ctx A map of parameters to configure the LZP codec.
     */
    {
      this.hashes = new int[0];
      this.bsVersion = (ctx == null) ? 8 : (Integer) ctx.getOrDefault("bsVersion", 8);
    }

    @Override
    /**
     * <p>
     * Encodes the provided data in the source slice and puts the result in the destination slice.
     * </p>
     *
     * @param input The source slice of bytes.
     * @param output The destination slice of bytes.
     * @return {@code true} if the encoding was successful, {@code false} otherwise.
     */
    public boolean forward(SliceByteArray input, SliceByteArray output) {
      if (input.length == 0)
        return true;

      if ((input.index < 0) || (output.index < 0) || (input.length < 0)
          || ((long) input.index + input.length > input.array.length)
          || (output.index > Math.min(output.length, output.array.length)))
        return false;

      final int count = input.length;

      if (Math.min(output.length, output.array.length) - output.index < this.getMaxEncodedLength(count))
        return false;

      // If too small, skip
      if (count < MIN_BLOCK_LENGTH)
        return false;

      if (this.hashes.length == 0) {
        this.hashes = new int[1 << HASH_LOG];
      } else {
        for (int i = 0; i < (1 << HASH_LOG); i++)
          this.hashes[i] = 0;
      }

      final int srcIdx0 = input.index;
      final int dstIdx0 = output.index;
      final byte[] src = input.array;
      final byte[] dst = output.array;
      final int srcEnd = srcIdx0 + count;
      final int dstEnd = dstIdx0 + count - (count >> 6);
      int srcIdx = srcIdx0;
      int dstIdx = dstIdx0;

      final int minMatch = MIN_MATCH64;

      dst[dstIdx++] = (byte) ((minMatch - 2) & 0x7F);

      System.arraycopy(src, srcIdx, dst, dstIdx, 4);
      int ctx = Memory.LittleEndian.readInt32(src, srcIdx);
      srcIdx += 4;
      dstIdx += 4;

      while ((srcIdx < srcEnd - minMatch) && (dstIdx < dstEnd)) {
        final int h = (HASH_SEED * ctx) >>> HASH_SHIFT;
        final int ref = this.hashes[h];
        this.hashes[h] = srcIdx;
        int bestLen = 0;

        // Check the last word of the minimum match before the remaining bytes.
        final int prefix = minMatch - 8;

        if ((ref != 0)
            && (Memory.LittleEndian.readLong64(src, ref + prefix)
                == Memory.LittleEndian.readLong64(src, srcIdx + prefix))
            && Arrays.equals(src, srcIdx, srcIdx + prefix, src, ref, ref + prefix)) {
          bestLen = minMatch
              + findMatch(src, srcIdx + minMatch, ref + minMatch, srcEnd - srcIdx - minMatch);
        }

        // No good match ?
        if (bestLen < minMatch) {
          final int val = src[srcIdx] & 0xFF;
          ctx = (ctx << 8) | val;
          dst[dstIdx++] = src[srcIdx++];

          if ((ref != 0) && (val == MATCH_FLAG)) {
            if (dstIdx >= dstEnd)
              return false;

            dst[dstIdx++] = (byte) 0xFF;
          }

          continue;
        }

        srcIdx += bestLen;
        ctx = Memory.LittleEndian.readInt32(src, srcIdx - 4);
        dst[dstIdx++] = (byte) MATCH_FLAG;
        bestLen -= minMatch;

        // Emit match length
        final int extensions = bestLen / 254;

        if (extensions >= dstEnd - dstIdx)
          return false;

        Arrays.fill(dst, dstIdx, dstIdx + extensions, (byte) 0xFE);
        dstIdx += extensions;
        dst[dstIdx++] = (byte) (bestLen % 254);
      }

      while ((srcIdx < srcEnd) && (dstIdx < dstEnd)) {
        final int h = (HASH_SEED * ctx) >>> HASH_SHIFT;
        final int ref = this.hashes[h];
        this.hashes[h] = srcIdx;
        final int val = src[srcIdx] & 0xFF;
        ctx = (ctx << 8) | val;
        dst[dstIdx++] = src[srcIdx++];

        if ((ref != 0) && (val == MATCH_FLAG)) {
          if (dstIdx >= dstEnd)
            return false;

          dst[dstIdx++] = (byte) 0xFF;
        }
      }

      input.index = srcIdx;
      output.index = dstIdx;
      return (srcIdx == srcIdx0 + count) && (dstIdx < dstEnd);
    }

    @Override
    /**
     * <p>
     * Decodes the provided data in the source slice and puts the result in the destination slice.
     * </p>
     *
     * @param input The source slice of bytes.
     * @param output The destination slice of bytes.
     * @return {@code true} if the decoding was successful, {@code false} otherwise.
     */
    public boolean inverse(SliceByteArray input, SliceByteArray output) {
      if (input.length == 0)
        return true;

      if ((input.index < 0) || (output.index < 0) || (input.length < 0)
          || ((long) input.index + input.length > input.array.length)
          || (output.index > Math.min(output.length, output.array.length)))
        return false;

      final int count = input.length;
      final byte[] src = input.array;
      final byte[] dst = output.array;
      final int srcEnd = input.index + count;
      final int dstEnd = Math.min(output.length, dst.length);
      final int headerSize = (this.bsVersion >= 8) ? 1 : 0;
      int srcIdx = input.index;
      int dstIdx = output.index;

      if ((count < headerSize + 4) || (dstEnd - dstIdx < count))
        return false;

      final int minMatch = (headerSize != 0) ? (src[srcIdx++] & 0x7F) + 2
          : (this.bsVersion < 4) ? MIN_MATCH96 : MIN_MATCH64;

      if (this.hashes.length == 0) {
        this.hashes = new int[1 << HASH_LOG];
      } else {
        for (int i = 0; i < (1 << HASH_LOG); i++)
          this.hashes[i] = 0;
      }

      System.arraycopy(src, srcIdx, dst, dstIdx, 4);
      int ctx = Memory.LittleEndian.readInt32(dst, dstIdx);
      srcIdx += 4;
      dstIdx += 4;

      final int[] hTable = this.hashes;

      while (srcIdx < srcEnd) {
        // Fast path: process 8 ordinary literals at a time when no byte is MATCH_FLAG.
        while ((srcIdx + 8 <= srcEnd) && (dstIdx + 8 <= dstEnd)) {
          final long w = Memory.LittleEndian.readLong64(src, srcIdx);
          final long x = w ^ 0xFCFCFCFCFCFCFCFCL;

          if (((x - 0x0101010101010101L) & ~x & 0x8080808080808080L) != 0)
            break;

          Memory.LittleEndian.writeLong64(dst, dstIdx, w);
          hTable[(HASH_SEED * ctx) >>> HASH_SHIFT] = dstIdx;
          ctx = (ctx << 8) | (int) (w & 0xFFL);
          hTable[(HASH_SEED * ctx) >>> HASH_SHIFT] = dstIdx + 1;
          ctx = (ctx << 8) | (int) ((w >>> 8) & 0xFFL);
          hTable[(HASH_SEED * ctx) >>> HASH_SHIFT] = dstIdx + 2;
          ctx = (ctx << 8) | (int) ((w >>> 16) & 0xFFL);
          hTable[(HASH_SEED * ctx) >>> HASH_SHIFT] = dstIdx + 3;
          ctx = (ctx << 8) | (int) ((w >>> 24) & 0xFFL);
          hTable[(HASH_SEED * ctx) >>> HASH_SHIFT] = dstIdx + 4;
          ctx = (ctx << 8) | (int) ((w >>> 32) & 0xFFL);
          hTable[(HASH_SEED * ctx) >>> HASH_SHIFT] = dstIdx + 5;
          ctx = (ctx << 8) | (int) ((w >>> 40) & 0xFFL);
          hTable[(HASH_SEED * ctx) >>> HASH_SHIFT] = dstIdx + 6;
          ctx = (ctx << 8) | (int) ((w >>> 48) & 0xFFL);
          hTable[(HASH_SEED * ctx) >>> HASH_SHIFT] = dstIdx + 7;
          ctx = (ctx << 8) | (int) (w >>> 56);
          srcIdx += 8;
          dstIdx += 8;
        }

        if (srcIdx >= srcEnd)
          break;

        final int h = (HASH_SEED * ctx) >>> HASH_SHIFT;
        final int ref = hTable[h];
        hTable[h] = dstIdx;

        if ((ref == 0) || (src[srcIdx] != (byte) MATCH_FLAG)) {
          if (dstIdx >= dstEnd)
            return false;

          dst[dstIdx] = src[srcIdx];
          ctx = (ctx << 8) | (dst[dstIdx] & 0xFF);
          srcIdx++;
          dstIdx++;
          continue;
        }

        srcIdx++;

        if (srcIdx >= srcEnd)
          return false;

        if (src[srcIdx] == (byte) 0xFF) {
          if (dstIdx >= dstEnd)
            return false;

          dst[dstIdx] = (byte) MATCH_FLAG;
          ctx = (ctx << 8) | MATCH_FLAG;
          srcIdx++;
          dstIdx++;
          continue;
        }

        long mLen = minMatch;

        if (src[srcIdx] == (byte) 0xFE) {
          while ((srcIdx < srcEnd) && (src[srcIdx] == (byte) 0xFE)) {
            srcIdx++;
            mLen += 254;
          }

          if (srcIdx >= srcEnd)
            return false;
        }

        mLen += (src[srcIdx++] & 0xFF);

        if (mLen > dstEnd - dstIdx)
          return false;

        final int matchLen = (int) mLen;

        if (matchLen <= dstIdx - ref) {
          System.arraycopy(dst, ref, dst, dstIdx, matchLen);
        } else if (dstIdx - ref == 1) {
          Arrays.fill(dst, dstIdx, dstIdx + matchLen, dst[ref]);
        } else {
          for (int i = 0; i < matchLen; i++)
            dst[dstIdx + i] = dst[ref + i];
        }

        dstIdx += matchLen;
        ctx = Memory.LittleEndian.readInt32(dst, dstIdx - 4);
      }

      input.index = srcIdx;
      output.index = dstIdx;
      return srcIdx == srcEnd;
    }

    /**
     * <p>
     * Finds the length of the longest match between two sequences.
     * </p>
     *
     * @param src The source byte array.
     * @param srcIdx The starting index of the first sequence.
     * @param ref The starting index of the second sequence.
     * @param maxMatch The maximum length to check for a match.
     * @return The length of the longest match.
     */
    private static int findMatch(byte[] src, final int srcIdx, final int ref, final int maxMatch) {
      int bestLen = 0;

      while (bestLen + 8 <= maxMatch) {
        final long diff = Memory.LittleEndian.readLong64(src, srcIdx + bestLen)
            ^ Memory.LittleEndian.readLong64(src, ref + bestLen);

        if (diff != 0) {
          bestLen += (Long.numberOfTrailingZeros(diff) >> 3);
          break;
        }

        bestLen += 8;
      }

      return bestLen;
    }

    @Override
    /**
     * <p>
     * Returns the maximum length of the encoded data for a given source length.
     * </p>
     *
     * @param srcLen The length of the source data.
     * @return The maximum length of the encoded data.
     */
    public int getMaxEncodedLength(int srcLen) {
      return (srcLen <= 1024) ? srcLen + 16 : srcLen + (srcLen / 64);
    }
  }
}
