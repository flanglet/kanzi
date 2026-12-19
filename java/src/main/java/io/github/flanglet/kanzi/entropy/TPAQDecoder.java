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

import io.github.flanglet.kanzi.BitStreamException;
import io.github.flanglet.kanzi.EntropyDecoder;
import io.github.flanglet.kanzi.InputBitStream;
import io.github.flanglet.kanzi.Memory;
import io.github.flanglet.kanzi.SliceByteArray;
import java.util.Map;

/**
 * TPAQ model and binary range coder in one specialized entropy decoder.
 */
public final class TPAQDecoder implements EntropyDecoder {
  private static final long TOP = 0x00FFFFFFFFFFFFFFL;
  private static final long MASK_0_56 = 0x00FFFFFFFFFFFFFFL;
  private static final long MASK_0_32 = 0x00000000FFFFFFFFL;
  private static final int MAX_BLOCK_SIZE = 1 << 30;
  private static final int MAX_CHUNK_SIZE = 1 << 26;

  private final TPAQModel model;
  private long low;
  private long high;
  private long current;
  private final InputBitStream bitstream;
  private final boolean byteBypass;
  private final SliceByteArray sba;
  private int payloadEnd;

  public TPAQDecoder(InputBitStream bitstream, Map<String, Object> ctx) {
    this(bitstream, ctx, (ctx != null) && "TPAQX".equals(ctx.getOrDefault("entropy", "NONE")));
  }

  TPAQDecoder(InputBitStream bitstream, Map<String, Object> ctx, boolean extra) {
    if (bitstream == null)
      throw new NullPointerException("TPAQ codec: Invalid null bitstream parameter");

    this.model = new TPAQModel(ctx, extra);
    this.low = 0L;
    this.high = TOP;
    this.current = 0L;
    this.bitstream = bitstream;
    this.sba = new SliceByteArray(new byte[0], 0);
    this.payloadEnd = 0;

    // The decoder gets the mode from the payload, not from a context option; v7 has no bit.
    if ((ctx == null) || (((Integer) ctx.getOrDefault("bsVersion", 8)) >= 8))
      this.byteBypass = this.bitstream.readBits(1) != 0;
    else
      this.byteBypass = false;
  }

  @Override
  public int decode(byte[] block, int blkptr, int count) {
    if ((block == null) || (blkptr < 0) || (count < 0) || (blkptr + count > block.length)
        || (count >= MAX_BLOCK_SIZE))
      return -1;

    if (count == 0)
      return 0;

    int startChunk = blkptr;
    final int end = blkptr + count;
    int length = Math.max(count, 64);

    if (length >= MAX_CHUNK_SIZE)
      length = (length / 8 < MAX_CHUNK_SIZE) ? count >> 3 : count >> 4;

    this.ensureCapacity(length + (length >> 3));

    while (startChunk < end) {
      final int chunkSize = Math.min(length, end - startChunk);
      final int szBytes = EntropyUtils.readVarInt(this.bitstream);
      final long maxEncodedSize = Math.min(((long) chunkSize) << 5, (long) Integer.MAX_VALUE >> 3);

      if ((szBytes < 0) || ((long) szBytes > maxEncodedSize))
        return 0;

      this.payloadEnd = szBytes;
      this.current = this.bitstream.readBits(56);

      if (szBytes <= this.sba.array.length) {
        if (szBytes != 0)
          this.bitstream.readBits(this.sba.array, 0, 8 * szBytes);
      } else {
        // Read incrementally so a bogus szBytes in a truncated stream cannot
        // trigger a huge upfront allocation before hitting EOF.
        int offset = 0;

        while (offset < szBytes) {
          final int step = Math.max(this.sba.array.length, 65536);
          final int toRead = Math.min(szBytes - offset, step);

          if (offset + toRead > this.sba.array.length) {
            this.sba.index = offset;
            this.ensureCapacity(offset + toRead);
          }

          this.bitstream.readBits(this.sba.array, offset, 8 * toRead);
          offset += toRead;
        }
      }

      this.sba.index = 0;
      final int endChunk = startChunk + chunkSize;

      for (int i = startChunk; i < endChunk; i++)
        block[i] = this.decodeByte();

      if (this.sba.index != this.payloadEnd)
        return 0;

      startChunk = endChunk;
    }

    return count;
  }

  private void ensureCapacity(int required) {
    if (required <= this.sba.array.length)
      return;

    final int grownSize = this.sba.array.length + Math.max(this.sba.array.length >> 2, 1 << 20);
    final int newSize = Math.max(required, Math.max(grownSize, 1024));
    final byte[] buf = new byte[newSize];

    if (this.sba.index > 0)
      System.arraycopy(this.sba.array, 0, buf, 0, this.sba.index);

    this.sba.array = buf;
  }

  private void read() {
    if (this.sba.index + 4 > this.payloadEnd)
      throw new BitStreamException("Invalid bitstream: binary entropy payload underrun",
          BitStreamException.INVALID_STREAM);

    this.low = (this.low << 32) & MASK_0_56;
    this.high = ((this.high << 32) | MASK_0_32) & MASK_0_56;
    final long val = Memory.BigEndian.readInt32(this.sba.array, this.sba.index) & 0xFFFFFFFFL;
    this.current = ((this.current << 32) | val) & MASK_0_56;
    this.sba.index += 4;
  }

  private int decodeFirstBit() {
    this.model.preparePrediction();
    return this.decodeBit();
  }

  private int decodeBit() {
    final long split =
        ((((this.high - this.low) >>> 4) * this.model.prediction()) >>> 8) + this.low;
    int bit;

    if (split >= this.current) {
      bit = 1;
      this.high = split;
    } else {
      bit = 0;
      this.low = split + 1;
    }

    this.model.updateBit(bit);

    if (((this.low ^ this.high) >>> 24) == 0)
      this.read();

    return bit;
  }

  private int decodeLastBit() {
    final long split =
        ((((this.high - this.low) >>> 4) * this.model.prediction()) >>> 8) + this.low;
    int bit;

    if (split >= this.current) {
      bit = 1;
      this.high = split;
    } else {
      bit = 0;
      this.low = split + 1;
    }

    this.model.updateLastBit(bit);

    if (((this.low ^ this.high) >>> 24) == 0)
      this.read();

    return bit;
  }

  private int decodeBypassBit(int pred) {
    final long split = ((((this.high - this.low) >>> 4) * pred) >>> 8) + this.low;
    final int bit = (split >= this.current) ? 1 : 0;

    if (bit != 0)
      this.high = split;
    else
      this.low = split + 1;

    if (((this.low ^ this.high) >>> 24) == 0)
      this.read();

    return bit;
  }

  private byte decodeByte() {
    // A confident match uses one match-success decision instead of eight bit decisions.
    if (this.byteBypass) {
      final int p = this.model.getByteBypassProbability();

      if (p >= 0) {
        if (this.decodeBypassBit(p) != 0) {
          final int value = this.model.getExpectedByte();
          // Update match statistics and advance byte contexts without bit-level updates.
          this.model.updateByteBypass(value);
          this.model.skipByte(value);
          return (byte) value;
        }
      }
    }

    // No confident match, or a rejected one: decode the byte through the regular bit model.
    int value = this.decodeFirstBit() << 7;
    value |= this.decodeBit() << 6;
    value |= this.decodeBit() << 5;
    value |= this.decodeBit() << 4;
    value |= this.decodeBit() << 3;
    value |= this.decodeBit() << 2;
    value |= this.decodeBit() << 1;
    value |= this.decodeLastBit();

    // Train match confidence on the decoded byte so later bypass decisions are calibrated.
    if (this.byteBypass)
      this.model.updateByteBypass(value);

    return (byte) value;
  }

  @Override
  public InputBitStream getBitStream() {
    return this.bitstream;
  }

  @Override
  public void dispose() {}
}
