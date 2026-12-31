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

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.util.Map;
import io.github.flanglet.kanzi.ByteTransform;
import io.github.flanglet.kanzi.Global;
import io.github.flanglet.kanzi.InputBitStream;
import io.github.flanglet.kanzi.Memory;
import io.github.flanglet.kanzi.OutputBitStream;
import io.github.flanglet.kanzi.SliceByteArray;
import io.github.flanglet.kanzi.bitstream.DefaultInputBitStream;
import io.github.flanglet.kanzi.bitstream.DefaultOutputBitStream;
import io.github.flanglet.kanzi.entropy.ANSRangeDecoder;
import io.github.flanglet.kanzi.entropy.ANSRangeEncoder;


/**
 * <p>
 * Implementation of a Reduced Offset Lempel Ziv transform.
 * </p>
 * <p>
 * More information about ROLZ at <a href=
 * "http://ezcodesample.com/rolz/rolz_article.html">http://ezcodesample.com/rolz/rolz_article.html</a>
 * </p>
 */
public class ROLZCodec implements ByteTransform {
  /**
   * The size of the hash table.
   */
  private static final int HASH_SIZE = 65536;

  /**
   * The size of the chunk to process at a time. This is used to limit memory usage and improve
   * cache locality.
   */
  private static final int CHUNK_SIZE = 16 * 1024 * 1024;
  private static final int MATCH_FLAG = 0;
  private static final int LITERAL_FLAG = 1;
  private static final int LITERAL_CTX = 0;
  private static final int MATCH_CTX = 1;
  private static final int HASH = 200002979;
  private static final int HASH_MASK = ~(CHUNK_SIZE - 1);

  /**
   * The maximum block size supported by the codec (1 GB).
   */
  private static final int MAX_BLOCK_SIZE = 1 << 30; // 1 GB

  /**
   * The minimum block size required for the codec to operate efficiently.
   */
  private static final int MIN_BLOCK_SIZE = 64;


  // Pick the ANS order for literals from estimated costs (entropy + frequency tables).
  // Order 1 wins on most data but loses when contexts carry little information, because
  // it pays for up to 256 frequency tables.
  private static int selectLiteralOrder(byte[] block, int length) {
    // Too few literals: order 1 tables would cost more than they save
    if (length < (1 << 17))
      return 0;

    // Sample every other chunk, sparser beyond 4 MiB of literals (~2 MiB sampled
    // per estimate), so the cost per block is bounded.
    final int stride = Math.max(2, (length >> 21) + 1);
    // Approximate cost of one non-zero frequency in encoded ANS tables (bits),
    // calibrated against ANSRangeEncoder output.
    final long TABLE_ENTRY_BITS0 = 7;
    final long TABLE_ENTRY_BITS1 = 10;
    // Order 0 uses 16 KiB ANS chunks: estimate per chunk to capture local adaptivity.
    final int CHUNK0 = 1 << 14;
    final int[] histo0 = new int[256];
    long bits0 = 0;
    long sampled = 0;

    for (int i = 0; i < length; i += stride * CHUNK0) {
      final int len = Math.min(CHUNK0, length - i);
      Global.computeHistogramOrder0(block, i, i + len, histo0, false);
      long nz = 0;

      for (int j = 0; j < 256; j++)
        nz += (histo0[j] != 0) ? 1 : 0;

      // computeFirstOrderEntropy1024 returns 1/128 bit units per byte
      bits0 += (((long) Global.computeFirstOrderEntropy1024(len, histo0) * len) >> 7)
          + nz * TABLE_ENTRY_BITS0;
      sampled += len;
    }

    bits0 = bits0 * length / sampled;

    // Order 1 uses (16 KiB << 8) ANS chunks. Undersampling lowers the order 1 estimate
    // (fewer contexts seen), which only biases the choice towards order 1, the
    // historical default.
    final int SEG1 = 1 << 16;
    final long chunks1 = ((long) length + (1 << 22) - 1) >> 22;
    final int[][] histo1 = new int[256][256];
    int sampled1 = 0;

    for (int i = 0; i < length; i += stride * SEG1) {
      final int len = Math.min(SEG1, length - i);
      Global.computeHistogramOrder1(block, i, i + len, histo1, false);
      sampled1 += len;
    }

    long nz1 = 0;

    for (int prev = 0; prev < 256; prev++) {
      final int[] row = histo1[prev];

      for (int cur = 0; cur < 256; cur++)
        nz1 += (row[cur] != 0) ? 1 : 0;
    }

    final long bits1 = (((long) Global.computeOrder1Entropy1024(sampled1, histo1) * length) >> 7)
        + chunks1 * nz1 * TABLE_ENTRY_BITS1;

    // The static estimates are only accurate to a couple of percent: keep order 1
    // (the historical default) unless order 0 is clearly cheaper.
    return (bits0 * 40 < bits1 * 39) ? 0 : 1;
  }


  /**
   * The delegate codec that performs the actual encoding/decoding.
   */
  private final ByteTransform delegate;


  /**
   * Creates a new {@link ROLZCodec} instance. The default implementation uses ROLZCodec1 (ANS
   * based).
   */
  public ROLZCodec() {
    this.delegate = new ROLZCodec1(); // defaults to ANS
  }


  /**
   * Creates a new {@link ROLZCodec} instance with the specified extra flag.
   *
   * @param extra If {@code true}, uses ROLZCodec2 (CM based), otherwise uses ROLZCodec1 (ANS
   *        based).
   */
  public ROLZCodec(boolean extra) {
    this.delegate = (extra == true) ? new ROLZCodec2() : new ROLZCodec1();
  }


  /**
   * Creates a new {@link ROLZCodec} instance with the given context. The choice between ROLZCodec1
   * and ROLZCodec2 is based on the "transform" key in the context.
   *
   * @param ctx A map of parameters to configure the ROLZ codec.
   */
  public ROLZCodec(Map<String, Object> ctx) {
    String transform = "NONE";

    if (ctx != null)
      transform = (String) ctx.getOrDefault("transform", "NONE");

    this.delegate = (transform.contains("ROLZX")) ? new ROLZCodec2(ctx) : new ROLZCodec1(ctx);
  }


  /**
   * Computes a key for hashing based on the first two bytes at the given index.
   *
   * @param buf The byte array.
   * @param idx The starting index.
   * @return The computed key.
   */
  private static int getKey1(final byte[] buf, final int idx) {
    return Memory.LittleEndian.readInt16(buf, idx) & 0xFFFF;
  }


  /**
   * Computes a key for hashing based on a 64-bit value at the given index.
   *
   * @param buf The byte array.
   * @param idx The starting index.
   * @return The computed key.
   */
  private static int getKey2(final byte[] buf, final int idx) {
    return (int) ((Memory.LittleEndian.readLong64(buf, idx) * HASH) >> 40) & 0xFFFF;
  }


  /**
   * Computes a hash value for the given byte array at the specified index.
   *
   * @param buf The byte array.
   * @param idx The starting index.
   * @return The computed hash value.
   */
  private static int hash(final byte[] buf, final int idx) {
    return ((Memory.LittleEndian.readInt32(buf, idx) << 8) * HASH) & HASH_MASK;
  }


  /**
   * Emits a copy of bytes from a reference position to the destination. This method handles
   * overlapping copies efficiently.
   *
   * @param dst The destination byte array.
   * @param dstIdx The starting index in the destination array.
   * @param ref The starting index of the reference in the destination array.
   * @param matchLen The length of the match to copy.
   * @return The next available index in the destination array after the copy.
   */
  private static int emitCopy(byte[] dst, int dstIdx, int ref, int matchLen) {
    final int dist = dstIdx - ref;

    if ((matchLen >= 16) && (dist >= matchLen)) {
      System.arraycopy(dst, ref, dst, dstIdx, matchLen);
      return dstIdx + matchLen;
    }

    if (dist == 1) {
      java.util.Arrays.fill(dst, dstIdx, dstIdx + matchLen, dst[ref]);
      return dstIdx + matchLen;
    }

    while (matchLen >= 4) {
      dst[dstIdx] = dst[ref];
      dst[dstIdx + 1] = dst[ref + 1];
      dst[dstIdx + 2] = dst[ref + 2];
      dst[dstIdx + 3] = dst[ref + 3];
      dstIdx += 4;
      ref += 4;
      matchLen -= 4;
    }

    while (matchLen != 0) {
      dst[dstIdx++] = dst[ref++];
      matchLen--;
    }

    return dstIdx;
  }



  /**
   * <p>
   * Returns the maximum length of the encoded data for a given source length.
   * </p>
   *
   * @param srcLength The length of the source data.
   * @return The maximum length of the encoded data.
   */
  @Override
  public int getMaxEncodedLength(int srcLength) {
    return this.delegate.getMaxEncodedLength(srcLength);
  }


  /**
   * <p>
   * Encodes the provided data in the source slice and puts the result in the destination slice.
   * </p>
   *
   * @param src The source slice of bytes.
   * @param dst The destination slice of bytes.
   * @return {@code true} if the encoding was successful, {@code false} otherwise.
   */
  @Override
  public boolean forward(SliceByteArray src, SliceByteArray dst) {
    if (src.length == 0)
      return true;

    if ((src.index < 0) || (dst.index < 0) || (src.length < 0)
        || ((long) src.index + src.length > src.array.length)
        || (dst.index > dst.array.length))
      return false;

    if (src.length < MIN_BLOCK_SIZE)
      return false;

    if (src.array == dst.array)
      return false;

    if (src.length > MAX_BLOCK_SIZE)
      return false;

    return this.delegate.forward(src, dst);
  }


  /**
   * <p>
   * Decodes the provided data in the source slice and puts the result in the destination slice.
   * </p>
   *
   * @param src The source slice of bytes.
   * @param dst The destination slice of bytes.
   * @return {@code true} if the decoding was successful, {@code false} otherwise.
   */
  @Override
  public boolean inverse(SliceByteArray src, SliceByteArray dst) {
    if (src.length == 0)
      return true;

    if ((src.index < 0) || (dst.index < 0) || (src.length < 0)
        || ((long) src.index + src.length > src.array.length)
        || (dst.index > dst.array.length))
      return false;

    if (src.array == dst.array)
      return false;

    if (src.length > MAX_BLOCK_SIZE)
      return false;

    return this.delegate.inverse(src, dst);
  }


  /**
   * <p>
   * Implementation of a ROLZ codec using ANS for encoding/decoding literals and matches.
   * </p>
   */
  // Use ANS to encode/decode literals and matches
  static class ROLZCodec1 implements ByteTransform {
    private static final int MIN_MATCH3 = 3;
    private static final int MIN_MATCH4 = 4;
    private static final int MIN_MATCH7 = 7;
    private static final int MAX_MATCH = MIN_MATCH3 + 65535;

    private static final class CopyingByteArrayOutputStream extends ByteArrayOutputStream {
      CopyingByteArrayOutputStream(int size) {
        super(size);
      }

      int copyTo(byte[] dst, int offset) {
        final int length = this.count;
        System.arraycopy(this.buf, 0, dst, offset, length);
        return length;
      }
    }

    /**
     * The logarithm base 2 of the number of position checks.
     */
    private static final int LOG_POS_CHECKS = 5;

    /**
     * The logarithm base 2 of the number of position checks.
     */
    private int logPosChecks;

    /**
     * A mask used for modulo operations with `posChecks`.
     */
    private int maskChecks;

    /**
     * The number of position checks.
     */
    private int posChecks;

    /**
     * Counters for each hash key, used to track the number of times a key has been seen.
     */
    private final int[] counters;

    /**
     * Stores the positions of previous matches for each hash key.
     */
    private int[] matches;

    /**
     * The minimum match length.
     */
    private int minMatch;

    /**
     * The context map for codec configuration.
     */
    private final Map<String, Object> ctx;


    /**
     * Creates a new {@link ROLZCodec1} instance with default parameters.
     */
    public ROLZCodec1() {
      this(LOG_POS_CHECKS, null);
    }


    /**
     * Creates a new {@link ROLZCodec1} instance with the specified logarithm of position checks.
     * 
     * @param logPosChecks The logarithm base 2 of the number of position checks.
     */
    public ROLZCodec1(int logPosChecks) {
      this(logPosChecks, null);
    }


    /**
     * Creates a new {@link ROLZCodec1} instance with the given context.
     * 
     * @param ctx A map of parameters to configure the ROLZ codec.
     */
    public ROLZCodec1(Map<String, Object> ctx) {
      this(LOG_POS_CHECKS, ctx);
    }


    protected ROLZCodec1(int logPosChecks, Map<String, Object> ctx) {
      if ((logPosChecks < 2) || (logPosChecks > 8))
        throw new IllegalArgumentException(
            "ROLZ codec: Invalid logPosChecks parameter " + "(must be in [2..8])");

      this.logPosChecks = logPosChecks;
      this.posChecks = 1 << logPosChecks;
      this.maskChecks = this.posChecks - 1;
      this.counters = new int[1 << 16];
      this.matches = new int[0];
      this.ctx = ctx;
    }

    /**
     * Finds the best match for the current position in the source buffer.
     *
     * @param sba The source slice byte array.
     * @param pos The current position in the source buffer.
     * @param hash32 The 32-bit hash of the current position.
     * @param counter The current counter for the hash key.
     * @param base The base index in the matches array for the current hash key.
     * @return An integer containing the best match index (upper 16 bits) and length (lower 16
     *         bits), or -1 if no match is found.
     */

    // return position index (LOG_POS_CHECKS bits) + length (16 bits) or -1
    private int findMatch(final SliceByteArray sba, final int pos, int hash32, int counter,
        int base) {
      final byte[] buf = sba.array;
      int bestLen = 0;
      int bestIdx = -1;
      final int maxMatch = Math.min(MAX_MATCH, sba.length - pos) - 8;

      // Check all recorded positions
      for (int i = counter; i > counter - this.posChecks; i--) {
        int ref = this.matches[base + (i & this.maskChecks)];

        // Hash check may save a memory access ...
        if ((ref & HASH_MASK) != hash32)
          continue;

        ref = (ref & ~HASH_MASK) + sba.index;

        if (buf[ref + bestLen] != buf[pos + bestLen])
          continue;

        int n = 0;

        while (n < maxMatch) {
          final long diff = Memory.LittleEndian.readLong64(buf, ref + n)
              ^ Memory.LittleEndian.readLong64(buf, pos + n);

          if (diff != 0) {
            n += (Long.numberOfTrailingZeros(diff) >> 3);
            break;
          }

          n += 8;
        }

        if (n > bestLen) {
          bestIdx = counter - i;
          bestLen = n;
        }
      }

      return (bestLen < this.minMatch) ? -1 : (bestIdx << 16) | (bestLen - this.minMatch);
    }


    /**
     * <p>
     * Encodes the provided data in the source slice and puts the result in the destination slice.
     * </p>
     *
     * @param input The source slice of bytes.
     * @param output The destination slice of bytes.
     * @return {@code true} if the encoding was successful, {@code false} otherwise.
     */
    @Override
    public boolean forward(SliceByteArray input, SliceByteArray output) {
      if ((input.index < 0) || (output.index < 0) || (input.length < 0)
          || ((long) input.index + input.length > input.array.length)
          || (output.index > output.array.length))
        return false;

      final int count = input.length;
      final int outputLimit = Math.min(output.length, output.array.length);

      if (outputLimit - output.index < this.getMaxEncodedLength(count))
        return false;

      final byte[] src = input.array;
      final byte[] dst = output.array;
      final int savedOutputIndex = output.index;
      final int srcEnd = input.index + count - 4;
      Memory.BigEndian.writeInt32(dst, output.index, count);
      int sizeChunk = Math.min(count, CHUNK_SIZE);
      int startChunk = input.index;
      final SliceByteArray litBuf =
          new SliceByteArray(new byte[this.getMaxEncodedLength(sizeChunk)], 0);
      final SliceByteArray lenBuf = new SliceByteArray(new byte[sizeChunk / 5], 0);
      // With minMatch >= 3, a chunk can hold up to sizeChunk/3 matches plus 1 trailing token.
      final SliceByteArray mIdxBuf = new SliceByteArray(new byte[sizeChunk / 3], 0);
      final SliceByteArray tkBuf = new SliceByteArray(new byte[(sizeChunk / 3) + 1], 0);
      CopyingByteArrayOutputStream baos =
          new CopyingByteArrayOutputStream(this.getMaxEncodedLength(sizeChunk));

      for (int i = 0; i < this.counters.length; i++)
        this.counters[i] = 0;

      int litOrder = 0;
      byte flags = 0;
      this.minMatch = MIN_MATCH3;
      int delta = 2;

      if (this.ctx != null) {
        Global.DataType dt =
            (Global.DataType) this.ctx.getOrDefault("dataType", Global.DataType.UNDEFINED);

        if (dt == Global.DataType.UNDEFINED) {
          int[] freqs0 = new int[256];
          Global.computeHistogramOrder0(src, 0, count, freqs0, false);
          dt = Global.detectSimpleType(count, freqs0);

          if (dt != Global.DataType.UNDEFINED)
            this.ctx.put("dataType", dt);
        }

        switch (dt) {
          case EXE:
            delta = 3;
            flags |= 8;
            break;

          case MULTIMEDIA:
            delta = 8;
            this.minMatch = MIN_MATCH4;
            flags |= 2;
            break;

          case DNA:
          case PLANAR:
            delta = 8;
            this.minMatch = MIN_MATCH7;
            flags |= 4;
            break;

          default:
            break;
        }
      }

      final int mm = this.minMatch;
      final int dt = delta;
      flags |= (this.logPosChecks << 4);
      dst[output.index + 4] = flags;
      int dstIdx = output.index + 5;

      if (this.matches.length == 0)
        this.matches = new int[HASH_SIZE << this.logPosChecks];

      // Main loop
      while (startChunk < srcEnd) {
        litBuf.index = 0;
        lenBuf.index = 0;
        mIdxBuf.index = 0;
        tkBuf.index = 0;

        for (int i = 0; i < this.matches.length; i++)
          this.matches[i] = 0;

        final int endChunk = Math.min(startChunk + sizeChunk, srcEnd);
        sizeChunk = endChunk - startChunk;
        int srcIdx = startChunk;
        final SliceByteArray sba = new SliceByteArray(src, endChunk, startChunk);
        final int n = Math.min(srcEnd - startChunk, 8);

        for (int j = 0; j < n; j++)
          litBuf.array[litBuf.index++] = src[srcIdx++];

        int firstLitIdx = srcIdx;
        int srcInc = 0;

        // Next chunk
        while (srcIdx < endChunk) {
          int key = (mm == MIN_MATCH3) ? getKey1(src, srcIdx - dt) : getKey2(src, srcIdx - dt);
          int base = key << this.logPosChecks;
          int hash32 = hash(sba.array, srcIdx);
          int counter = this.counters[key];
          int match = findMatch(sba, srcIdx, hash32, counter, base);

          // Register current position
          this.counters[key] = (this.counters[key] + 1) & this.maskChecks;
          this.matches[base + this.counters[key]] = hash32 | (srcIdx - sba.index);

          if (match == -1) {
            srcIdx++;
            srcIdx += (srcInc >> 6);
            srcInc++;
            continue;
          }

          {
            // Check if there is a better match at next position
            key =
                (mm == MIN_MATCH3) ? getKey1(src, srcIdx + 1 - dt) : getKey2(src, srcIdx + 1 - dt);
            base = key << this.logPosChecks;
            hash32 = hash(sba.array, srcIdx + 1);
            counter = this.counters[key];
            final int match2 = findMatch(sba, srcIdx + 1, hash32, counter, base);

            if ((match2 >= 0) && ((match2 & 0xFFFF) > (match & 0xFFFF))) {
              // Better match at next position
              match = match2;
              srcIdx++;

              // Register current position
              this.counters[key] = (this.counters[key] + 1) & this.maskChecks;
              this.matches[base + this.counters[key]] = hash32 | (srcIdx - sba.index);
            }
          }

          // token LLLLLMMM -> L lit length, M match length
          final int litLen = srcIdx - firstLitIdx;
          final int token = (litLen < 31) ? (litLen << 3) : 0xF8;
          final int mLen = match & 0xFFFF;

          if (mLen >= 7) {
            tkBuf.array[tkBuf.index++] = (byte) (token | 0x07);
            emitLength(lenBuf, mLen - 7);
          } else {
            tkBuf.array[tkBuf.index++] = (byte) (token | mLen);
          }

          // Emit literals
          if (litLen >= 16) {
            if (litLen >= 31)
              emitLength(lenBuf, litLen - 31);

            System.arraycopy(src, firstLitIdx, litBuf.array, litBuf.index, litLen);
          } else {
            for (int i = 0; i < litLen; i++)
              litBuf.array[litBuf.index + i] = src[firstLitIdx + i];
          }

          litBuf.index += litLen;

          // Emit match index
          mIdxBuf.array[mIdxBuf.index++] = (byte) (match >>> 16);
          srcIdx += (mLen + mm);
          firstLitIdx = srcIdx;
          srcInc = 0;
        }

        // Emit last chunk literals
        srcIdx = endChunk;
        final int litLen = srcIdx - firstLitIdx;

        if (tkBuf.index != 0) {
          // At least one match to emit
          final int token = (litLen >= 31) ? 0xF8 : (litLen << 3);
          tkBuf.array[tkBuf.index++] = (byte) token;
        }

        if (litLen >= 31)
          emitLength(lenBuf, litLen - 31);

        for (int i = 0; i < litLen; i++)
          litBuf.array[litBuf.index + i] = src[firstLitIdx + i];

        litBuf.index += litLen;

        // Choose from the first chunk's literals and reuse the order for all chunks.
        if (startChunk == input.index) {
          litOrder = selectLiteralOrder(litBuf.array, litBuf.index);
          dst[output.index + 4] = (byte) (flags | litOrder);
        }

        // Scope to deallocate resources early
        {
          // Encode literal, length and match index buffers
          baos.reset();
          OutputBitStream obs = new DefaultOutputBitStream(baos, 65536);
          obs.writeBits(litBuf.index, 32);
          obs.writeBits(tkBuf.index, 32);
          obs.writeBits(lenBuf.index, 32);
          obs.writeBits(mIdxBuf.index, 32);

          ANSRangeEncoder litEnc = new ANSRangeEncoder(obs, litOrder);
          litEnc.encode(litBuf.array, 0, litBuf.index);
          litEnc.dispose();
          ANSRangeEncoder mEnc = new ANSRangeEncoder(obs, 0, 32768);
          mEnc.encode(tkBuf.array, 0, tkBuf.index);
          mEnc.encode(lenBuf.array, 0, lenBuf.index);
          mEnc.encode(mIdxBuf.array, 0, mIdxBuf.index);
          mEnc.dispose();
          obs.close();
        }

        // Copy bitstream array to output
        final int bufLength = baos.size();

        if (dstIdx + bufLength > outputLimit) {
          output.index = dstIdx;
          input.index = startChunk;
          return false;
        }

        dstIdx += baos.copyTo(dst, dstIdx);
        startChunk = endChunk;
      }

      if (dstIdx + 4 > outputLimit) {
        output.index = dstIdx;
        input.index = startChunk;
        return false;
      }

      // Emit last literals
      dst[dstIdx++] = src[srcEnd];
      dst[dstIdx++] = src[srcEnd + 1];
      dst[dstIdx++] = src[srcEnd + 2];
      dst[dstIdx++] = src[srcEnd + 3];
      input.index = srcEnd + 4;
      output.index = dstIdx;
      return (input.index == srcEnd + 4) && ((dstIdx - savedOutputIndex) < count);
    }


    /**
     * Emits a length value into the length buffer using a variable-length encoding.
     *
     * @param lenBuf The slice byte array to write the length to.
     * @param length The length to emit.
     */
    private static void emitLength(SliceByteArray lenBuf, int length) {
      if (length >= 1 << 7) {
        if (length >= 1 << 14) {
          if (length >= 1 << 21)
            lenBuf.array[lenBuf.index++] = (byte) (0x80 | (length >> 21));

          lenBuf.array[lenBuf.index++] = (byte) (0x80 | (length >> 14));
        }

        lenBuf.array[lenBuf.index++] = (byte) (0x80 | (length >> 7));
      }

      lenBuf.array[lenBuf.index++] = (byte) (length & 0x7F);
    }


    /**
     * <p>
     * Decodes the provided data in the source slice and puts the result in the destination slice.
     * </p>
     *
     * @param input The source slice of bytes.
     * @param output The destination slice of bytes.
     * @return {@code true} if the decoding was successful, {@code false} otherwise.
     */
    @Override
    public boolean inverse(SliceByteArray input, SliceByteArray output) {
      if ((input.index < 0) || (output.index < 0) || (input.length < 0)
          || ((long) input.index + input.length > input.array.length)
          || (output.index > output.array.length))
        return false;

      final int count = input.length;
      final byte[] src = input.array;
      final byte[] dst = output.array;
      final int srcEnd = input.index + count;
      final int szBlock = Memory.BigEndian.readInt32(src, input.index) - 4;

      if ((szBlock <= 0) || (szBlock > output.length))
        return false;

      final int dstEnd = output.index + szBlock;
      int sizeChunk = Math.min(szBlock, CHUNK_SIZE);
      int startChunk = output.index;
      final SliceByteArray litBuf = new SliceByteArray(new byte[sizeChunk], 0);
      // Pad so readLength() can safely read up to 4 bytes past the logical end
      // once the first byte has been validated.
      final SliceByteArray lenBuf = new SliceByteArray(new byte[(sizeChunk / 5) + 4], 0);
      // With minMatch >= 3, a chunk can hold up to sizeChunk/3 matches plus 1 trailing token.
      final SliceByteArray mIdxBuf = new SliceByteArray(new byte[sizeChunk / 3], 0);
      final SliceByteArray tkBuf = new SliceByteArray(new byte[(sizeChunk / 3) + 1], 0);

      for (int i = 0; i < this.counters.length; i++)
        this.counters[i] = 0;

      final byte flags = src[input.index + 4];
      final int litOrder = flags & 0x01;
      this.minMatch = MIN_MATCH3;
      int delta = 2;

      this.logPosChecks = (flags & 0xFF) >> 4;

      if ((this.logPosChecks < 2) || (this.logPosChecks > 8))
        return false;

      if (this.matches.length < (HASH_SIZE << this.logPosChecks))
        this.matches = new int[HASH_SIZE << this.logPosChecks];

      this.posChecks = 1 << this.logPosChecks;
      this.maskChecks = this.posChecks - 1;

      final int bsVersion =
          (this.ctx == null) ? 6 : (Integer) this.ctx.getOrDefault("bsVersion", 6);

      if (bsVersion >= 4) {
        switch (flags & 0x0E) {
          case 2:
            this.minMatch = MIN_MATCH4;
            delta = 8;
            break;

          case 4:
            this.minMatch = MIN_MATCH7;
            delta = 8;
            break;

          case 8:
            delta = 3;
            break;

          default:
            break;
        }
      } else if (bsVersion >= 3) {
        if ((flags & 0x06) == 0x02)
          this.minMatch = MIN_MATCH4;
        else if ((flags & 0x06) == 0x04)
          this.minMatch = MIN_MATCH7;
      }

      final int mm = this.minMatch;
      final int dt = delta;
      int srcIdx = input.index + 5;

      // Main loop
      while (startChunk < dstEnd) {
        litBuf.index = 0;
        lenBuf.index = 0;
        mIdxBuf.index = 0;
        tkBuf.index = 0;

        final int endChunk = Math.min(startChunk + sizeChunk, dstEnd);
        sizeChunk = endChunk - startChunk;
        final int firstLitLen = Math.min(sizeChunk, 8);
        int dstIdx = output.index;
        boolean onlyLiterals = false;
        int litLenDecoded = 0;
        int tkLen = 0;
        int mLenLen = 0;
        int mIdxLen = 0;

        // Scope to deallocate resources early
        {
          // Decode literal, match length and match index buffers
          ByteArrayInputStream bais = new ByteArrayInputStream(src, srcIdx, srcEnd - srcIdx);
          InputBitStream ibs = new DefaultInputBitStream(bais, 65536);
          int litLen = (int) ibs.readBits(32);
          tkLen = (int) ibs.readBits(32);
          mLenLen = (int) ibs.readBits(32);
          mIdxLen = (int) ibs.readBits(32);

          if ((litLen < 0) || (tkLen < 0) || (mLenLen < 0) || (mIdxLen < 0)) {
            input.index = srcIdx;
            output.index = dstIdx;
            return false;
          }

          if ((litLen > litBuf.length) || (tkLen > tkBuf.length) || (mLenLen > lenBuf.length - 4)
              || (mIdxLen > mIdxBuf.length)) {
            input.index = srcIdx;
            output.index = dstIdx;
            return false;
          }

          if ((litLen < firstLitLen) || (litLen > sizeChunk) || ((tkLen == 0) && (mIdxLen != 0))
              || ((tkLen > 0) && (mIdxLen + 1 != tkLen))) {
            input.index = srcIdx;
            output.index = dstIdx;
            return false;
          }

          litLenDecoded = litLen;

          ANSRangeDecoder litDec = new ANSRangeDecoder(ibs, this.ctx, litOrder);
          litDec.decode(litBuf.array, 0, litLen);
          litDec.dispose();
          ANSRangeDecoder mDec = new ANSRangeDecoder(ibs, this.ctx, 0, 32768);
          mDec.decode(tkBuf.array, 0, tkLen);
          mDec.decode(lenBuf.array, 0, mLenLen);
          mDec.decode(mIdxBuf.array, 0, mIdxLen);
          mDec.dispose();

          onlyLiterals = tkLen == 0;
          srcIdx += (int) ((ibs.read() + 7) >>> 3);
          ibs.close();
        }

        if (onlyLiterals == true) {
          // Shortcut when no match
          if (litLenDecoded != sizeChunk) {
            input.index = srcIdx;
            output.index = dstIdx;
            return false;
          }

          System.arraycopy(litBuf.array, 0, output.array, output.index, sizeChunk);
          startChunk = endChunk;
          output.index += sizeChunk;
          continue;
        }

        for (int i = 0; i < this.matches.length; i++)
          this.matches[i] = 0;

        final int n = (bsVersion < 3) ? 2 : firstLitLen;

        for (int j = 0; j < n; j++)
          dst[dstIdx++] = litBuf.array[litBuf.index++];

        final boolean fastKey2 = (mm == MIN_MATCH3) && (dt == 2);
        int nextKey = (dstIdx < endChunk)
            ? ((mm == MIN_MATCH3) ? getKey1(dst, dstIdx - dt) : getKey2(dst, dstIdx - dt))
            : 0;

        // Next chunk
        while (dstIdx < endChunk) {
          // token LLLLLMMM -> L lit length, M match length
          final int token = tkBuf.array[tkBuf.index++] & 0xFF;
          int matchLen = token & 0x07;

          if (matchLen == 7) {
            if (lenBuf.index >= mLenLen) {
              output.index = dstIdx;
              input.index = srcIdx;
              return false;
            }

            matchLen = readLength(lenBuf) + 7;
          }

          final int litLen;

          if (token < 0xF8) {
            litLen = token >> 3;
          } else {
            if (lenBuf.index >= mLenLen) {
              output.index = dstIdx;
              input.index = srcIdx;
              return false;
            }

            litLen = readLength(lenBuf) + 31;
          }

          if (litLen > 0) {
            if (litLen > endChunk - dstIdx) {
              output.index = dstIdx;
              input.index = srcIdx;
              return false;
            }

            final int n0 = dstIdx - output.index;
            final byte[] litArr = litBuf.array;
            final int litIdx = litBuf.index;

            if (fastKey2 == true) {
              // Register j == 0 using nextKey and read subsequent keys from litArr
              // to avoid store-to-load forwarding stalls against dst.
              this.counters[nextKey] = (this.counters[nextKey] + 1) & this.maskChecks;
              this.matches[(nextKey << this.logPosChecks) + this.counters[nextKey]] = n0;

              if (litLen == 1) {
                final byte b0 = litArr[litIdx];
                dst[dstIdx] = b0;
                nextKey = (nextKey >>> 8) | ((b0 & 0xFF) << 8);
              } else {
                System.arraycopy(litArr, litIdx, dst, dstIdx, litLen);

                final int key1 = (nextKey >>> 8) | ((litArr[litIdx] & 0xFF) << 8);
                this.counters[key1] = (this.counters[key1] + 1) & this.maskChecks;
                this.matches[(key1 << this.logPosChecks) + this.counters[key1]] = n0 + 1;

                final int limit = Math.min(litLen, 64);

                for (int j = 2; j < limit; j++) {
                  final int key = getKey1(litArr, litIdx + j - 2);
                  this.counters[key] = (this.counters[key] + 1) & this.maskChecks;
                  this.matches[(key << this.logPosChecks) + this.counters[key]] = n0 + j;
                }

                for (int j = 64, srcInc = 64; j < litLen; j++) {
                  final int key = getKey1(litArr, litIdx + j - 2);
                  this.counters[key] = (this.counters[key] + 1) & this.maskChecks;
                  this.matches[(key << this.logPosChecks) + this.counters[key]] = n0 + j;
                  j += (srcInc >> 6);
                  srcInc++;
                }

                nextKey = getKey1(litArr, litIdx + litLen - 2);
              }
            } else {
              int srcInc = 0;
              System.arraycopy(litArr, litIdx, dst, dstIdx, litLen);

              for (int j = 0; j < litLen; j++) {
                final int key = (mm == MIN_MATCH3) ? getKey1(dst, dstIdx + j - dt)
                    : getKey2(dst, dstIdx + j - dt);
                this.counters[key] = (this.counters[key] + 1) & this.maskChecks;
                this.matches[(key << this.logPosChecks) + this.counters[key]] = n0 + j;
                j += (srcInc >> 6);
                srcInc++;
              }
            }

            litBuf.index += litLen;
            dstIdx += litLen;

            if (dstIdx >= endChunk) {
              // Last chunk literals not followed by match
              if (dstIdx == endChunk)
                break;

              output.index = dstIdx;
              input.index = srcIdx;
              return false;
            }

            if (fastKey2 == false)
              nextKey = (mm == MIN_MATCH3) ? getKey1(dst, dstIdx - dt) : getKey2(dst, dstIdx - dt);
          }

          // Sanity check
          if (matchLen > endChunk - dstIdx - mm) {
            output.index = dstIdx;
            input.index = srcIdx;
            return false;
          }

          final int key = nextKey;
          final int base = key << this.logPosChecks;
          final int matchIdx = mIdxBuf.array[mIdxBuf.index++] & 0xFF;
          final int ref = output.index
              + this.matches[base + ((this.counters[key] - matchIdx) & this.maskChecks)];
          final int savedIdx = dstIdx;
          final int copyLen = matchLen + this.minMatch;
          final int dist = dstIdx - ref;

          if ((dist >= copyLen) && (copyLen >= dt)) {
            nextKey = (mm == MIN_MATCH3) ? getKey1(dst, ref + copyLen - dt)
                : getKey2(dst, ref + copyLen - dt);
          } else if ((fastKey2 == true) && (dist == 1)) {
            final int b = dst[ref] & 0xFF;
            nextKey = b | (b << 8);
          } else {
            nextKey = -1;
          }

          dstIdx = emitCopy(dst, dstIdx, ref, copyLen);
          this.counters[key] = (this.counters[key] + 1) & this.maskChecks;
          this.matches[base + this.counters[key]] = savedIdx - output.index;

          if ((nextKey < 0) && (dstIdx < endChunk))
            nextKey = (mm == MIN_MATCH3) ? getKey1(dst, dstIdx - dt) : getKey2(dst, dstIdx - dt);
        }

        if ((tkBuf.index != tkLen) || (mIdxBuf.index != mIdxLen) || (litBuf.index != litLenDecoded)
            || (lenBuf.index != mLenLen)) {
          output.index = dstIdx;
          input.index = srcIdx;
          return false;
        }

        startChunk = endChunk;
        output.index = dstIdx;
      }

      // A valid ROLZ block must leave exactly 4 raw tail bytes.
      if ((output.index + 4 > output.length) || (srcEnd - srcIdx != 4)) {
        input.index = srcIdx;
        return false;
      }

      // Emit last literals
      dst[output.index++] = src[srcIdx++];
      dst[output.index++] = src[srcIdx++];
      dst[output.index++] = src[srcIdx++];
      dst[output.index++] = src[srcIdx++];

      input.index = srcIdx;
      return input.index == srcEnd;
    }


    /**
     * Reads a length value from the length buffer using a variable-length decoding.
     *
     * @param lenBuf The slice byte array to read the length from.
     * @return The read length.
     */
    private static int readLength(SliceByteArray lenBuf) {
      int next = lenBuf.array[lenBuf.index++];
      int length = next & 0x7F;

      if ((next & 0x80) != 0) {
        next = lenBuf.array[lenBuf.index++];
        length = (length << 7) | (next & 0x7F);

        if ((next & 0x80) != 0) {
          next = lenBuf.array[lenBuf.index++];
          length = (length << 7) | (next & 0x7F);

          if ((next & 0x80) != 0) {
            next = lenBuf.array[lenBuf.index++];
            length = (length << 7) | (next & 0x7F);
          }
        }
      }

      return length;
    }


    /**
     * <p>
     * Returns the maximum length of the encoded data for a given source length.
     * </p>
     *
     * @param srcLen The length of the source data.
     * @return The maximum length of the encoded data.
     */
    @Override
    public int getMaxEncodedLength(int srcLen) {
      return (srcLen <= 512) ? srcLen + 64 : srcLen;
    }
  }


  /**
   * <p>
   * Implementation of a ROLZ codec using CM (Context Model) for encoding/decoding literals and
   * matches.
   * </p>
   * <p>
   * Code loosely based on 'balz' by Ilya Muravyov.
   * </p>
   */
  static class ROLZCodec2 implements ByteTransform {
    private static final int MIN_MATCH3 = 3;
    private static final int MIN_MATCH7 = 7;
    private static final int MAX_MATCH = MIN_MATCH3 + 255;

    /**
     * The logarithm base 2 of the number of position checks.
     */
    private static final int LOG_POS_CHECKS = 5;

    /**
     * The logarithm base 2 of the number of position checks.
     */
    private final int logPosChecks;

    /**
     * A mask used for modulo operations with `posChecks`.
     */
    private final int maskChecks;

    /**
     * The number of position checks.
     */
    private final int posChecks;

    /**
     * Stores the positions of previous matches for each hash key.
     */
    private final int[] matches;

    /**
     * Counters for each hash key, used to track the number of times a key has been seen.
     */
    private final int[] counters;

    /**
     * The context map for codec configuration.
     */
    private final Map<String, Object> ctx;

    /**
     * The minimum match length.
     */
    private int minMatch;


    /**
     * Creates a new {@link ROLZCodec2} instance with default parameters.
     */
    public ROLZCodec2() {
      this(LOG_POS_CHECKS, null);
    }


    /**
     * Creates a new {@link ROLZCodec2} instance with the specified logarithm of position checks.
     * 
     * @param logPosChecks The logarithm base 2 of the number of position checks.
     */
    public ROLZCodec2(int logPosChecks) {
      this(logPosChecks, null);
    }


    /**
     * Creates a new {@link ROLZCodec2} instance with the given context.
     * 
     * @param ctx A map of parameters to configure the ROLZ codec.
     */
    public ROLZCodec2(Map<String, Object> ctx) {
      this(LOG_POS_CHECKS, ctx);
    }


    protected ROLZCodec2(int logPosChecks, Map<String, Object> ctx) {
      if ((logPosChecks < 2) || (logPosChecks > 8))
        throw new IllegalArgumentException(
            "ROLZX codec: Invalid logPosChecks parameter " + "(must be in [2..8])");

      this.logPosChecks = logPosChecks;
      this.posChecks = 1 << logPosChecks;
      this.maskChecks = this.posChecks - 1;
      this.counters = new int[1 << 16];
      this.matches = new int[HASH_SIZE << this.logPosChecks];
      this.ctx = ctx;
    }

    /**
     * Finds the best match for the current position in the source buffer.
     *
     * @param sba The source slice byte array.
     * @param pos The current position in the source buffer.
     * @param key The hash key for the current position.
     * @return An integer containing the best match index (upper 16 bits) and length (lower 16
     *         bits), or -1 if no match is found.
     */

    // return position index (LOG_POS_CHECKS bits) + length (16 bits) or -1
    private int findMatch(final SliceByteArray sba, final int pos, final int key) {
      final byte[] buf = sba.array;
      final int base = key << this.logPosChecks;
      final int hash32 = hash(buf, pos);
      final int counter = this.counters[key];
      int bestLen = 0;
      int bestIdx = -1;
      final int maxMatch = Math.min(MAX_MATCH, sba.length - pos) - 8;

      // Check all recorded positions
      for (int i = counter; i > counter - this.posChecks; i--) {
        int ref = this.matches[base + (i & this.maskChecks)];

        // Hash check may save a memory access ...
        if ((ref & HASH_MASK) != hash32)
          continue;

        ref = (ref & ~HASH_MASK) + sba.index;

        if (buf[ref + bestLen] != buf[pos + bestLen])
          continue;

        int n = 0;

        while (n < maxMatch) {
          final long diff = Memory.LittleEndian.readLong64(buf, ref + n)
              ^ Memory.LittleEndian.readLong64(buf, pos + n);

          if (diff != 0) {
            n += (Long.numberOfTrailingZeros(diff) >> 3);
            break;
          }

          n += 8;
        }

        if (n > bestLen) {
          bestIdx = counter - i;
          bestLen = n;

          if (bestLen == maxMatch)
            break;
        }
      }

      // Register current position
      this.counters[key] = (this.counters[key] + 1) & this.maskChecks;
      this.matches[base + this.counters[key]] = hash32 | (pos - sba.index);
      return (bestLen < this.minMatch) ? -1 : (bestIdx << 16) | (bestLen - this.minMatch);
    }


    /**
     * <p>
     * Encodes the provided data in the source slice and puts the result in the destination slice.
     * </p>
     *
     * @param input The source slice of bytes.
     * @param output The destination slice of bytes.
     * @return {@code true} if the encoding was successful, {@code false} otherwise.
     */
    @Override
    public boolean forward(SliceByteArray input, SliceByteArray output) {
      if ((input.index < 0) || (output.index < 0) || (input.length < 0)
          || ((long) input.index + input.length > input.array.length)
          || (output.index > output.array.length))
        return false;

      final int count = input.length;
      final int outputLimit = Math.min(output.length, output.array.length);

      if (outputLimit - output.index < this.getMaxEncodedLength(count))
        return false;

      final byte[] src = input.array;
      final byte[] dst = output.array;
      final int savedOutputIndex = output.index;
      final int srcEnd = input.index + count - 4;
      Memory.BigEndian.writeInt32(dst, output.index, count);
      int sizeChunk = Math.min(count, CHUNK_SIZE);
      int startChunk = input.index;
      this.minMatch = MIN_MATCH3;
      int delta = 2;
      byte flags = 0;

      if (this.ctx != null) {
        Global.DataType dt =
            (Global.DataType) this.ctx.getOrDefault("dataType", Global.DataType.UNDEFINED);

        if (dt == Global.DataType.UNDEFINED) {
          int[] freqs0 = new int[256];
          Global.computeHistogramOrder0(src, 0, count, freqs0, false);
          dt = Global.detectSimpleType(count, freqs0);

          if (dt != Global.DataType.UNDEFINED)
            this.ctx.put("dataType", dt);
        }

        if (dt == Global.DataType.EXE) {
          delta = 3;
          flags |= 8;
        } else if ((dt == Global.DataType.DNA) || (dt == Global.DataType.PLANAR)) {
          delta = 8;
          this.minMatch = MIN_MATCH7;
          flags |= 4;
        }
      }

      final int mm = this.minMatch;
      final int dt = delta;
      dst[output.index + 4] = flags;
      SliceByteArray sba1 = new SliceByteArray(dst, output.index + 5);
      ROLZEncoder re = new ROLZEncoder(9, this.logPosChecks, sba1);
      int srcIdx = input.index;

      for (int i = 0; i < this.counters.length; i++)
        this.counters[i] = 0;

      // Main loop
      while (startChunk < srcEnd) {
        for (int i = 0; i < this.matches.length; i++)
          this.matches[i] = 0;

        final int endChunk = Math.min(startChunk + sizeChunk, srcEnd);
        re.reset();
        final SliceByteArray sba2 = new SliceByteArray(src, endChunk, startChunk);
        srcIdx = startChunk;

        // First literals
        final int n = Math.min(srcEnd - startChunk, 8);
        re.setContext(LITERAL_CTX, (byte) 0);

        for (int j = 0; j < n; j++) {
          re.encode9Bits((LITERAL_FLAG << 8) | (src[srcIdx] & 0xFF));
          srcIdx++;
        }

        // Next chunk
        while (srcIdx < endChunk) {
          re.setContext(LITERAL_CTX, src[srcIdx - 1]);
          final int match = (mm == MIN_MATCH3) ? findMatch(sba2, srcIdx, getKey1(src, srcIdx - dt))
              : findMatch(sba2, srcIdx, getKey2(src, srcIdx - dt));

          if (match < 0) {
            // Emit one literal
            re.encode9Bits((LITERAL_FLAG << 8) | (src[srcIdx] & 0xFF));
            srcIdx++;
            continue;
          }

          // Emit one match length and index
          final int matchLen = match & 0xFFFF;
          re.encode9Bits((MATCH_FLAG << 8) | matchLen);
          re.setContext(MATCH_CTX, src[srcIdx - 1]);
          final int matchIdx = match >>> 16;
          re.encodeBits(matchIdx, this.logPosChecks);
          srcIdx += (matchLen + this.minMatch);
        }

        startChunk = endChunk;
      }

      // Emit last literals
      for (int i = 0; i < 4; i++, srcIdx++) {
        re.setContext(LITERAL_CTX, src[srcIdx - 1]);
        re.encode9Bits((LITERAL_FLAG << 8) | (src[srcIdx] & 0xFF));
      }

      re.dispose();
      input.index = srcIdx;
      output.index = sba1.index;
      return (input.index == srcEnd + 4) && ((sba1.index - savedOutputIndex) < count);
    }


    /**
     * <p>
     * Decodes the provided data in the source slice and puts the result in the destination slice.
     * </p>
     *
     * @param input The source slice of bytes.
     * @param output The destination slice of bytes.
     * @return {@code true} if the decoding was successful, {@code false} otherwise.
     */
    @Override
    public boolean inverse(SliceByteArray input, SliceByteArray output) {
      if ((input.index < 0) || (output.index < 0) || (input.length < 0)
          || ((long) input.index + input.length > input.array.length)
          || (output.index > output.array.length))
        return false;

      final int count = input.length;

      if (count < 5)
        return false;

      final byte[] src = input.array;
      final byte[] dst = output.array;
      final int srcEnd = input.index + count;
      final int szBlock = Memory.BigEndian.readInt32(src, input.index);

      if ((szBlock <= 0) || (szBlock > output.length - output.index))
        return false;

      final int dstEnd = output.index + szBlock;
      int sizeChunk = Math.min(szBlock, CHUNK_SIZE);
      int startChunk = output.index;
      this.minMatch = MIN_MATCH3;
      int delta = 2;
      int srcIdx = input.index + 4;
      final byte flags = src[srcIdx++];
      final int bsVersion =
          (this.ctx == null) ? 6 : (Integer) this.ctx.getOrDefault("bsVersion", 6);

      if (bsVersion >= 4) {
        if ((flags & 0x0E) == 8) {
          delta = 3;
        } else if ((flags & 0x0E) == 4) {
          delta = 8;
          this.minMatch = MIN_MATCH7;
        }
      } else if ((bsVersion >= 3) && (flags == 1)) {
        this.minMatch = MIN_MATCH7;
      }

      final int mm = this.minMatch;
      final int dt = delta;
      SliceByteArray sba = new SliceByteArray(src, srcIdx);
      ROLZDecoder rd = new ROLZDecoder(9, this.logPosChecks, sba, srcEnd);

      for (int i = 0; i < this.counters.length; i++)
        this.counters[i] = 0;

      boolean firstChunk = true;

      // Main loop
      while (startChunk < dstEnd) {
        for (int i = 0; i < this.matches.length; i++)
          this.matches[i] = 0;

        final int endChunk = (startChunk + sizeChunk < dstEnd) ? startChunk + sizeChunk : dstEnd;
        int dstIdx = output.index;

        if (firstChunk == false)
          rd.reset();

        // First literals
        final int n = (bsVersion < 3) ? 2 : Math.min(dstEnd - startChunk, 8);
        rd.setContext(LITERAL_CTX, (byte) 0);

        for (int j = 0; j < n; j++) {
          int val1 = rd.decode9Bits();

          if (rd.isValid() == false) {
            output.index = dstIdx;
            return false;
          }

          // Sanity check
          if ((val1 >>> 8) == MATCH_FLAG) {
            output.index = dstIdx;
            return false;
          }

          dst[dstIdx++] = (byte) val1;
        }

        // Next chunk
        while (dstIdx < endChunk) {
          final int savedIdx = dstIdx;
          final int key =
              (mm == MIN_MATCH3) ? getKey1(dst, dstIdx - dt) : getKey2(dst, dstIdx - dt);
          final int base = key << this.logPosChecks;
          rd.setContext(LITERAL_CTX, dst[dstIdx - 1]);
          final int val = rd.decode9Bits();

          if (rd.isValid() == false) {
            output.index = dstIdx;
            return false;
          }

          if ((val >>> 8) == LITERAL_FLAG) {
            // Read one literal
            dst[dstIdx++] = (byte) val;
          } else {
            // Read one match length and index
            final int matchLen = val & 0xFF;
            final int copyLen = matchLen + mm;

            // Sanity check against the remaining space in the current
            // chunk. The match length is stored without the minimum match
            // size, which is data type dependent.
            if (copyLen > endChunk - dstIdx) {
              output.index = dstIdx;
              return false;
            }

            rd.setContext(MATCH_CTX, dst[dstIdx - 1]);
            final int matchIdx = rd.decodeBits(this.logPosChecks);

            if (rd.isValid() == false) {
              output.index = dstIdx;
              return false;
            }

            final int ref = output.index
                + this.matches[base + ((this.counters[key] - matchIdx) & this.maskChecks)];
            dstIdx = emitCopy(dst, dstIdx, ref, copyLen);
          }

          // Update map
          this.counters[key] = (this.counters[key] + 1) & this.maskChecks;
          this.matches[base + this.counters[key]] = savedIdx - output.index;
        }

        startChunk = endChunk;
        output.index = dstIdx;
        firstChunk = false;
      }

      rd.dispose();
      input.index = sba.index;
      return input.index == srcEnd;
    }


    /**
     * <p>
     * Returns the maximum length of the encoded data for a given source length.
     * </p>
     *
     * @param srcLen The length of the source data.
     * @return The maximum length of the encoded data.
     */
    @Override
    public int getMaxEncodedLength(int srcLen) {
      // Since we do not check the dst index for each byte (for speed purpose)
      // allocate some extra buffer for incompressible data.
      return (srcLen <= 16384) ? srcLen + 1024 : srcLen + (srcLen / 32);
    }
  }



  /**
   * <p>
   * Encoder for ROLZ using arithmetic coding principles.
   * </p>
   */
  static class ROLZEncoder {
    /**
     * The maximum value for the 'high' bound of the range.
     */
    private static final long TOP = 0x00FFFFFFFFFFFFFFL;

    /**
     * A mask for the lower 32 bits.
     */
    private static final long MASK_0_32 = 0x00000000FFFFFFFFL;

    /**
     * The scaling factor for probabilities.
     */
    private static final int PSCALE = 0xFFFF;


    /**
     * The slice byte array to write encoded data to.
     */
    private final SliceByteArray sba;
    private long low;
    private long high;
    private final int[][] probs;
    private final int[] logSizes;
    private int c1;
    private int ctx;
    private int pIdx;

    /**
     * Creates a new {@link ROLZEncoder} instance.
     *
     * @param litLogSize The logarithm base 2 of the context size for literals.
     * @param mLogSize The logarithm base 2 of the context size for matches.
     * @param sba The slice byte array to write encoded data to.
     */
    public ROLZEncoder(int litLogSize, int mLogSize, SliceByteArray sba) {
      if (sba == null) {
        throw new IllegalArgumentException("Invalid null slice byte array");
      }

      this.low = 0L;
      this.high = TOP;
      this.sba = sba;
      this.pIdx = LITERAL_FLAG;
      this.c1 = 1;
      this.probs = new int[2][];
      this.probs[MATCH_CTX] = new int[256 << mLogSize];
      this.probs[LITERAL_CTX] = new int[256 << litLogSize];
      this.logSizes = new int[2];
      this.logSizes[MATCH_CTX] = mLogSize;
      this.logSizes[LITERAL_CTX] = litLogSize;
      this.reset();
    }

    /**
     * Resets the probabilities to their initial values.
     */
    private void reset() {
      final int mLogSize = this.logSizes[MATCH_CTX];

      for (int i = 0; i < (256 << mLogSize); i++)
        this.probs[MATCH_CTX][i] = PSCALE >> 1;

      final int litLogSize = this.logSizes[LITERAL_CTX];

      for (int i = 0; i < (256 << litLogSize); i++)
        this.probs[LITERAL_CTX][i] = PSCALE >> 1;
    }

    /**
     * Sets the context for probability updates.
     *
     * @param n The index of the probability table to use (LITERAL_CTX or MATCH_CTX).
     * @param ctx The context value.
     */
    public void setContext(int n, byte ctx) {
      this.pIdx = n;
      this.ctx = (ctx & 0xFF) << this.logSizes[this.pIdx];
    }

    /**
     * Encodes a sequence of bits.
     *
     * @param val The integer containing the bits to encode.
     * @param n The number of bits to encode (from LSB to MSB).
     */
    public final void encodeBits(int val, int n) {
      this.c1 = 1;

      do {
        if (n < 0) {
          throw new IllegalArgumentException("Invalid number of bits to encode: " + n);
        }
        n--;
        this.encodeBit(val & (1 << n));
      } while (n != 0);
    }

    /**
     * Encodes a 9-bit value.
     *
     * @param val The 9-bit value to encode.
     */
    public final void encode9Bits(int val) {
      this.c1 = 1;
      this.encodeBit(val & 0x100);
      this.encodeBit(val & 0x80);
      this.encodeBit(val & 0x40);
      this.encodeBit(val & 0x20);
      this.encodeBit(val & 0x10);
      this.encodeBit(val & 0x08);
      this.encodeBit(val & 0x04);
      this.encodeBit(val & 0x02);
      this.encodeBit(val & 0x01);
    }

    /**
     * Encodes a single bit.
     *
     * @param bit The bit to encode (0 or 1).
     */
    public void encodeBit(int bit) {
      // Calculate interval split
      final long split = (((this.high - this.low) >>> 4)
          * (this.probs[this.pIdx][this.ctx + this.c1] >>> 4)) >>> 8;

      // Update fields with new interval bounds
      if (bit == 0) {
        this.low += (split + 1);
        this.probs[this.pIdx][this.ctx + this.c1] -=
            (this.probs[this.pIdx][this.ctx + this.c1] >> 5);
        this.c1 += this.c1;
      } else {
        this.high = this.low + split;
        this.probs[this.pIdx][this.ctx + this.c1] -=
            (((this.probs[this.pIdx][this.ctx + this.c1] - 0xFFFF) >> 5) + 1);
        this.c1 += (this.c1 + 1);
      }

      // Write unchanged first 32 bits to bitstream
      while (((this.low ^ this.high) >>> 24) == 0) {
        Memory.BigEndian.writeInt32(this.sba.array, this.sba.index, (int) (this.high >>> 32));
        this.sba.index += 4;
        this.low <<= 32;
        this.high = (this.high << 32) | MASK_0_32;
      }
    }

    /**
     * Flushes the remaining bits in the range encoder to the output stream.
     */
    public void dispose() {
      for (int i = 0; i < 8; i++) {
        this.sba.array[this.sba.index + i] = (byte) (this.low >> 56);
        this.low <<= 8;
      }

      this.sba.index += 8;
    }
  }


  /**
   * <p>
   * Decoder for ROLZ using arithmetic coding principles.
   * </p>
   */
  static class ROLZDecoder {
    /**
     * The maximum value for the 'high' bound of the range.
     */
    private static final long TOP = 0x00FFFFFFFFFFFFFFL;

    /**
     * A mask for the lower 56 bits.
     */
    private static final long MASK_0_56 = 0x00FFFFFFFFFFFFFFL;

    /**
     * A mask for the lower 32 bits.
     */
    private static final long MASK_0_32 = 0x00000000FFFFFFFFL;

    /**
     * The scaling factor for probabilities.
     */
    private static final int PSCALE = 0xFFFF;

    private final SliceByteArray sba;
    private final int end;
    private boolean valid;
    private long low;
    private long high;
    private long current;
    private final int[][] probs;
    private final int[] logSizes;
    private int c1;
    private int ctx;
    private int pIdx;

    /**
     * Creates a new {@link ROLZDecoder} instance.
     *
     * @param litLogSize The logarithm base 2 of the context size for literals.
     * @param mLogSize The logarithm base 2 of the context size for matches.
     * @param sba The slice byte array to read encoded data from.
     * @param end The exclusive end index of the encoded data.
     */
    public ROLZDecoder(int litLogSize, int mLogSize, SliceByteArray sba, int end) {
      if (sba == null) {
        throw new IllegalArgumentException("Invalid null slice byte array");
      }

      this.low = 0L;
      this.high = TOP;
      this.sba = sba;
      this.end = end;
      this.current = 0;
      this.valid = (this.sba.index >= 0) && (this.sba.index <= this.end)
          && (this.end - this.sba.index >= 8);

      if (this.valid) {
        for (int i = 0; i < 8; i++)
          this.current = (this.current << 8) | (this.sba.array[this.sba.index + i] & 0xFFL);

        this.sba.index += 8;
      }
      this.pIdx = LITERAL_CTX;
      this.c1 = 1;
      this.probs = new int[2][];
      this.probs[MATCH_CTX] = new int[256 << mLogSize];
      this.probs[LITERAL_CTX] = new int[256 << litLogSize];
      this.logSizes = new int[2];
      this.logSizes[MATCH_CTX] = mLogSize;
      this.logSizes[LITERAL_CTX] = litLogSize;
      this.reset();
    }

    /**
     * Resets the probabilities to their initial values.
     */
    private void reset() {
      final int mLogSize = this.logSizes[MATCH_CTX];

      for (int i = 0; i < (256 << mLogSize); i++)
        this.probs[MATCH_CTX][i] = PSCALE >> 1;

      final int litLogSize = this.logSizes[LITERAL_CTX];

      for (int i = 0; i < (256 << litLogSize); i++)
        this.probs[LITERAL_CTX][i] = PSCALE >> 1;
    }

    /**
     * Sets the context for probability updates.
     *
     * @param n The index of the probability table to use (LITERAL_CTX or MATCH_CTX).
     * @param ctx The context value.
     */
    public void setContext(int n, byte ctx) {
      this.pIdx = n;
      this.ctx = (ctx & 0xFF) << this.logSizes[this.pIdx];
    }

    /**
     * Decodes a sequence of bits.
     *
     * @param n The number of bits to decode.
     * @return The decoded integer value.
     */
    public int decodeBits(int n) {
      this.c1 = 1;
      final int mask = (1 << n) - 1;

      do {
        if (n < 0) {
          throw new IllegalArgumentException("Invalid number of bits to decode: " + n);
        }
        decodeBit();
        n--;
      } while (n != 0);

      return this.c1 & mask;
    }

    /**
     * Decodes a 9-bit value.
     *
     * @return The decoded 9-bit value.
     */
    public int decode9Bits() {
      this.c1 = 1;
      this.decodeBit();
      this.decodeBit();
      this.decodeBit();
      this.decodeBit();
      this.decodeBit();
      this.decodeBit();
      this.decodeBit();
      this.decodeBit();
      this.decodeBit();
      return this.c1 & 0x1FF;
    }

    /**
     * Decodes a single bit.
     *
     * @return The decoded bit (0 or 1).
     */
    public int decodeBit() {
      if (this.valid == false)
        return 0;

      // Calculate interval split
      final long mid = this.low + ((((this.high - this.low) >>> 4)
          * (this.probs[this.pIdx][this.ctx + this.c1] >>> 4)) >>> 8);
      int bit;

      // Update bounds and predictor
      if (mid >= this.current) {
        bit = 1;
        this.high = mid;
        this.probs[this.pIdx][this.ctx + this.c1] -=
            (((this.probs[this.pIdx][this.ctx + this.c1] - 0xFFFF) >> 5) + 1);
        this.c1 += (this.c1 + 1);
      } else {
        bit = 0;
        this.low = mid + 1;
        this.probs[this.pIdx][this.ctx + this.c1] -=
            (this.probs[this.pIdx][this.ctx + this.c1] >> 5);
        this.c1 += this.c1;
      }

      // Read 32 bits from bitstream
      while (((this.low ^ this.high) >>> 24) == 0) {
        if ((this.sba.index < 0) || (this.sba.index > this.end)
            || (this.end - this.sba.index < 4)) {
          this.valid = false;
          return bit;
        }

        this.low = (this.low << 32) & MASK_0_56;
        this.high = ((this.high << 32) | MASK_0_32) & MASK_0_56;
        final long val = Memory.BigEndian.readInt32(this.sba.array, this.sba.index) & MASK_0_32;
        this.current = ((this.current << 32) | val) & MASK_0_56;
        this.sba.index += 4;
      }

      return bit;
    }

    public boolean isValid() {
      return this.valid;
    }

    /**
     * Disposes of the decoder resources (currently does nothing).
     */
    public void dispose() {}
  }

}
