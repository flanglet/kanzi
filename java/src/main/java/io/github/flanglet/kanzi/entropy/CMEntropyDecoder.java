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

import java.util.Map;
import io.github.flanglet.kanzi.BitStreamException;
import io.github.flanglet.kanzi.EntropyDecoder;
import io.github.flanglet.kanzi.InputBitStream;
import io.github.flanglet.kanzi.Memory;
import io.github.flanglet.kanzi.SliceByteArray;

/**
 * Context mixing probability model and binary range decoder supporting legacy (<= v7) and v8
 * formats.
 */
public final class CMEntropyDecoder implements EntropyDecoder {
  private static final long TOP = 0x00FFFFFFFFFFFFFFL;
  private static final long MASK_0_56 = 0x00FFFFFFFFFFFFFFL;
  private static final long MASK_0_32 = 0x00000000FFFFFFFFL;
  private static final long MIN_RANGE = 0x0000000001000000L;
  private static final int MAX_BLOCK_SIZE = 1 << 30;
  private static final int MAX_CHUNK_SIZE = 1 << 26;

  private final CMEntropyModel model;
  private long low;
  private long high;
  private long current;
  private final InputBitStream bitstream;
  private final SliceByteArray sba;

  public CMEntropyDecoder(InputBitStream bitstream) {
    this(bitstream, null);
  }

  public CMEntropyDecoder(InputBitStream bitstream, Map<String, Object> ctx) {
    if (bitstream == null)
      throw new NullPointerException("CM codec: Invalid null bitstream parameter");

    this.model = new CMEntropyModel(ctx, false);
    this.low = 0L;
    this.high = TOP;
    this.current = 0L;
    this.bitstream = bitstream;
    this.sba = new SliceByteArray(new byte[0], 0);
  }

  private void ensureCapacity(int required) {
    if (required <= this.sba.length)
      return;

    final int grownSize = this.sba.length + Math.max(this.sba.length >> 2, 1 << 20);
    final int newSize = Math.max(required, Math.max(grownSize, 1024));
    final byte[] buf = new byte[newSize];

    if ((this.sba.array != null) && (this.sba.index > 0))
      System.arraycopy(this.sba.array, 0, buf, 0, this.sba.index);

    this.sba.array = buf;
    this.sba.length = newSize;
  }

  private void readPayload(int szBytes) {
    if (szBytes <= this.sba.length) {
      if (szBytes != 0)
        this.bitstream.readBits(this.sba.array, 0, 8 * szBytes);
    } else {
      // Read incrementally so a bogus szBytes in a truncated stream cannot
      // trigger a huge upfront allocation before hitting EOF.
      int offset = 0;

      while (offset < szBytes) {
        final int step = Math.max(this.sba.length, 65536);
        final int toRead = Math.min(szBytes - offset, step);

        if (offset + toRead > this.sba.length) {
          this.sba.index = offset;
          this.ensureCapacity(offset + toRead);
        }

        this.bitstream.readBits(this.sba.array, offset, 8 * toRead);
        offset += toRead;
      }
    }
  }

  @Override
  public int decode(byte[] block, int blkptr, int count) {
    if ((block == null) || (blkptr < 0) || (count < 0) || (blkptr + count > block.length)
        || (count >= MAX_BLOCK_SIZE))
      return -1;

    if (count == 0)
      return 0;

    return (this.model.bsVersion >= 8) ? this.decodeV8(block, blkptr, count)
        : this.decodeV7(block, blkptr, count);
  }

  private int decodeV7(byte[] block, int blkptr, int count) {
    int startChunk = blkptr;
    final int end = blkptr + count;
    int length = Math.max(count, 64);

    if (length >= MAX_CHUNK_SIZE)
      length = (length / 8 < MAX_CHUNK_SIZE) ? count >> 3 : count >> 4;

    this.ensureCapacity(length + (length >> 3));

    final char[][] counter1 = this.model.counter1;
    final int[][] counter2 = this.model.legacyCounter2;

    while (startChunk < end) {
      final int chunkSize = Math.min(length, end - startChunk);
      final int szBytes = EntropyUtils.readVarInt(this.bitstream);
      final long maxEncodedSize =
          Math.min(((long) chunkSize) << 5, (long) Integer.MAX_VALUE >> 3);

      if ((szBytes < 0) || ((long) szBytes > maxEncodedSize))
        return -1;

      this.current = this.bitstream.readBits(56);
      this.readPayload(szBytes);
      this.sba.index = 0;
      final int endChunk = startChunk + chunkSize;

      int c1 = this.model.c1;
      int c2 = this.model.c2;
      int runMask = this.model.runMask;
      long low = this.low;
      long high = this.high;
      long current = this.current;
      final byte[] inBuf = this.sba.array;
      int inIdx = 0;

      for (int i = startChunk; i < endChunk; i++) {
        int ctx = 1;

        for (int b = 0; b < 8; b++) {
          final char[] pc1 = counter1[ctx];
          final int a = pc1[256];
          final int bVal = pc1[c1];
          final int p = (13 * (a + bVal) + 6 * pc1[c2]) >> 5;
          final int[] pc2 = counter2[ctx | runMask];
          final int idx = p >>> 12;
          final int c20 = pc2[idx];
          final int c21 = pc2[idx + 1];
          final int pred = (p + p + 3 * (c20 + c21) + 64) >>> 7;

          final long split = ((((high - low) >>> 4) * pred) >>> 8) + low;

          if (split >= current) {
            high = split;
            final int offset = CMEntropyModel.PSCALE - 16;
            pc1[256] = (char) (a - ((a - offset) >> CMEntropyModel.FAST_RATE));
            pc1[c1] = (char) (bVal - ((bVal - offset) >> CMEntropyModel.MEDIUM_RATE));
            pc2[idx] = c20 - ((c20 - offset) >> CMEntropyModel.SLOW_RATE);
            pc2[idx + 1] = c21 - ((c21 - offset) >> CMEntropyModel.SLOW_RATE);
            ctx = (ctx << 1) | 1;
          } else {
            low = split + 1;
            pc1[256] = (char) (a - (a >> CMEntropyModel.FAST_RATE));
            pc1[c1] = (char) (bVal - (bVal >> CMEntropyModel.MEDIUM_RATE));
            pc2[idx] = c20 - (c20 >> CMEntropyModel.SLOW_RATE);
            pc2[idx + 1] = c21 - (c21 >> CMEntropyModel.SLOW_RATE);
            ctx <<= 1;
          }

          if (((low ^ high) >>> 24) == 0) {
            if (inIdx + 4 > szBytes)
              throw new BitStreamException("Invalid bitstream: binary entropy payload underrun",
                  BitStreamException.INVALID_STREAM);

            low = (low << 32) & MASK_0_56;
            high = ((high << 32) | MASK_0_32) & MASK_0_56;
            final long val = Memory.BigEndian.readInt32(inBuf, inIdx) & MASK_0_32;
            current = ((current << 32) | val) & MASK_0_56;
            inIdx += 4;
          }
        }

        final int value = ctx & 0xFF;
        c2 = c1;
        c1 = value;
        runMask = (c1 == c2) ? 0x100 : 0;
        block[i] = (byte) value;
      }

      this.low = low;
      this.high = high;
      this.current = current;
      this.model.c1 = c1;
      this.model.c2 = c2;
      this.model.runMask = runMask;

      if (inIdx != szBytes)
        return -1;

      startChunk = endChunk;
    }

    return count;
  }

  private int decodeV8(byte[] block, int blkptr, int count) {
    int startChunk = blkptr;
    final int end = blkptr + count;
    int length = Math.max(count, 64);

    if (length >= MAX_CHUNK_SIZE)
      length = (length / 8 < MAX_CHUNK_SIZE) ? count >> 3 : count >> 4;

    this.ensureCapacity(length + (length >> 3));

    final char[][] counter1 = this.model.counter1;
    final char[][] counter2 = this.model.counter2;

    while (startChunk < end) {
      final int chunkSize = Math.min(length, end - startChunk);
      final int szBytes = EntropyUtils.readVarInt(this.bitstream);
      final long maxEncodedSize =
          Math.min(((long) chunkSize) << 5, (long) Integer.MAX_VALUE >> 3);

      if ((szBytes < 7) || ((long) szBytes > maxEncodedSize))
        return -1;

      this.readPayload(szBytes);
      this.sba.index = 0;
      final int endChunk = startChunk + chunkSize;

      int c1 = this.model.c1;
      int c2 = this.model.c2;
      int runMask = this.model.runMask;
      long range = TOP;
      final byte[] inBuf = this.sba.array;
      int inIdx = 7;
      long code = ((Memory.BigEndian.readInt32(inBuf, 0) & MASK_0_32) << 24)
          | ((inBuf[4] & 0xFFL) << 16) | ((inBuf[5] & 0xFFL) << 8) | (inBuf[6] & 0xFFL);

      for (int i = startChunk; i < endChunk; i++) {
        final int c1WithSentinel = 0x100 | c1;
        int ctx = 1;

        for (int bp = 7; bp >= 0; bp--) {
          final char[] pc1 = counter1[ctx];
          final int a = pc1[256];
          final int bVal = pc1[c1];
          final int p = (13 * (a + bVal) + 6 * pc1[c2]) >> 5;
          final int shifted = c1WithSentinel >>> bp;
          final int c1Match = ((shifted >>> 1) == ctx) ? (0x200 << (shifted & 1)) : 0;
          final char[] pc2 = counter2[ctx | runMask | c1Match];
          final int idx = p >>> 12;
          final int c20 = pc2[idx];
          final int c21 = pc2[idx + 1];
          final int pred = (p + p + 3 * (c20 + c21) + 64) >>> 7;

          final long bound = (range >>> 12) * pred;

          if (code < bound) {
            range = bound;
            final int offset = CMEntropyModel.PSCALE - 16;
            pc1[256] = (char) (a - ((a - offset) >> CMEntropyModel.FAST_RATE));
            pc1[c1] = (char) (bVal - ((bVal - offset) >> CMEntropyModel.MEDIUM_RATE));
            pc2[idx] = (char) (c20 - ((c20 - offset) >> CMEntropyModel.SLOW_RATE));
            pc2[idx + 1] = (char) (c21 - ((c21 - offset) >> CMEntropyModel.SLOW_RATE));
            ctx = (ctx << 1) | 1;

            if (range < MIN_RANGE) {
              if (inIdx + 4 > szBytes)
                throw new BitStreamException("Invalid bitstream: binary entropy payload underrun",
                    BitStreamException.INVALID_STREAM);

              range <<= 32;
              code = (code << 32) | (Memory.BigEndian.readInt32(inBuf, inIdx) & MASK_0_32);
              inIdx += 4;
            }
          } else {
            code -= bound;
            range -= bound;
            pc1[256] = (char) (a - (a >> CMEntropyModel.FAST_RATE));
            pc1[c1] = (char) (bVal - (bVal >> CMEntropyModel.MEDIUM_RATE));
            pc2[idx] = (char) (c20 - (c20 >> CMEntropyModel.SLOW_RATE));
            pc2[idx + 1] = (char) (c21 - (c21 >> CMEntropyModel.SLOW_RATE));
            ctx <<= 1;

            if (range < MIN_RANGE) {
              if (inIdx + 4 > szBytes)
                throw new BitStreamException("Invalid bitstream: binary entropy payload underrun",
                    BitStreamException.INVALID_STREAM);

              range <<= 32;
              code = (code << 32) | (Memory.BigEndian.readInt32(inBuf, inIdx) & MASK_0_32);
              inIdx += 4;
            }
          }
        }

        final int value = ctx & 0xFF;
        c2 = c1;
        c1 = value;
        runMask = (c1 == c2) ? 0x100 : 0;
        block[i] = (byte) value;
      }

      this.model.c1 = c1;
      this.model.c2 = c2;
      this.model.runMask = runMask;

      if (inIdx != szBytes)
        return -1;

      startChunk = endChunk;
    }

    return count;
  }

  @Override
  public InputBitStream getBitStream() {
    return this.bitstream;
  }

  @Override
  public void dispose() {}
}
