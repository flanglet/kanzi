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

import io.github.flanglet.kanzi.EntropyEncoder;
import io.github.flanglet.kanzi.Memory;
import io.github.flanglet.kanzi.OutputBitStream;
import io.github.flanglet.kanzi.SliceByteArray;
import java.util.Map;

/**
 * TPAQ model and binary range coder in one specialized entropy encoder.
 */
public final class TPAQEncoder implements EntropyEncoder {
  private static final long TOP = 0x00FFFFFFFFFFFFFFL;
  private static final long MASK_0_24 = 0x0000000000FFFFFFL;
  private static final long MASK_0_32 = 0x00000000FFFFFFFFL;
  private static final int MAX_BLOCK_SIZE = 1 << 30;
  private static final int MAX_CHUNK_SIZE = 1 << 26;

  private final TPAQModel model;
  private long low;
  private long high;
  private final OutputBitStream bitstream;
  private boolean disposed;
  private final boolean byteBypass;
  private final SliceByteArray sba;

  public TPAQEncoder(OutputBitStream bitstream, Map<String, Object> ctx) {
    this(bitstream, ctx, (ctx != null) && "TPAQX".equals(ctx.getOrDefault("entropy", "NONE")),
        false);
  }

  TPAQEncoder(OutputBitStream bitstream, Map<String, Object> ctx, boolean extra,
      boolean defaultByteBypass) {
    if (bitstream == null)
      throw new NullPointerException("TPAQ codec: Invalid null bitstream parameter");

    this.model = new TPAQModel(ctx, extra);
    this.low = 0L;
    this.high = TOP;
    this.bitstream = bitstream;
    this.disposed = false;
    final int bypassDefault = defaultByteBypass ? 1 : 0;
    this.byteBypass = (ctx == null) ? defaultByteBypass
        : (((Integer) ctx.getOrDefault("tpaqByteBypass", bypassDefault)) != 0);
    this.sba = new SliceByteArray(new byte[0], 0);
    // Encoders now emit v8, so always store the selected mode in the entropy payload.
    this.bitstream.writeBits(this.byteBypass ? 1L : 0L, 1);
  }

  @Override
  public int encode(byte[] block, int blkptr, int count) {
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

    final int extra = Math.max(length >> 3, Math.min(length, 1 << 16));
    final long bufSize = (long) length + (long) extra;
    this.ensureCapacity((int) Math.min(bufSize, Integer.MAX_VALUE));

    while (startChunk < end) {
      final int chunkSize = Math.min(length, end - startChunk);
      final int endChunk = startChunk + chunkSize;
      this.sba.index = 0;

      for (int i = startChunk; i < endChunk; i++)
        this.encodeByte(block[i]);

      EntropyUtils.writeVarInt(this.bitstream, this.sba.index);
      this.bitstream.writeBits(this.sba.array, 0, 8 * this.sba.index);
      startChunk = endChunk;

      if (startChunk < end)
        this.bitstream.writeBits(this.low | MASK_0_24, 56);
    }

    return count;
  }

  private void ensureCapacity(int required) {
    if (required <= this.sba.array.length)
      return;

    final int grownSize = this.sba.array.length + Math.max(this.sba.array.length >> 2, 1 << 10);
    final int newSize = Math.max(required, Math.max(grownSize, 1024));
    final byte[] buf = new byte[newSize];

    if (this.sba.index > 0)
      System.arraycopy(this.sba.array, 0, buf, 0, this.sba.index);

    this.sba.array = buf;
  }

  private void flush() {
    if (this.sba.array.length - this.sba.index < 4)
      this.ensureCapacity(this.sba.index + 4);

    Memory.BigEndian.writeInt32(this.sba.array, this.sba.index, (int) (this.high >>> 24));
    this.sba.index += 4;
    this.low <<= 32;
    this.high = (this.high << 32) | MASK_0_32;
  }

  private void encodeFirstBit(int bit) {
    this.model.preparePrediction();
    this.encodeBit(bit);
  }

  private void encodeBit(int bit) {
    final int value = (bit != 0) ? 1 : 0;
    final long mid =
        this.low + ((((this.high - this.low) >>> 4) * this.model.prediction()) >>> 8);

    if (value != 0)
      this.high = mid;
    else
      this.low = mid + 1;

    this.model.updateBit(value);

    if (((this.low ^ this.high) >>> 24) == 0)
      this.flush();
  }

  private void encodeLastBit(int bit) {
    final int value = (bit != 0) ? 1 : 0;
    final long mid =
        this.low + ((((this.high - this.low) >>> 4) * this.model.prediction()) >>> 8);

    if (value != 0)
      this.high = mid;
    else
      this.low = mid + 1;

    this.model.updateLastBit(value);

    if (((this.low ^ this.high) >>> 24) == 0)
      this.flush();
  }

  private void encodeBypassBit(int bit, int pred) {
    final long mid = this.low + ((((this.high - this.low) >>> 4) * pred) >>> 8);

    if (bit != 0)
      this.high = mid;
    else
      this.low = mid + 1;

    if (((this.low ^ this.high) >>> 24) == 0)
      this.flush();
  }

  private void encodeByte(byte value) {
    final int val = value & 0xFF;

    // A confident match uses one match-success decision instead of eight bit decisions.
    if (this.byteBypass) {
      final int p = this.model.getByteBypassProbability();

      if (p >= 0) {
        final boolean matched = val == this.model.getExpectedByte();
        this.encodeBypassBit(matched ? 1 : 0, p);

        if (matched) {
          // Update match statistics and advance byte contexts without bit-level updates.
          this.model.updateByteBypass(val);
          this.model.skipByte(val);
          return;
        }
      }
    }

    // No confident match, or a rejected one: code the byte through the regular bit model.
    this.encodeFirstBit(val & 0x80);
    this.encodeBit(val & 0x40);
    this.encodeBit(val & 0x20);
    this.encodeBit(val & 0x10);
    this.encodeBit(val & 0x08);
    this.encodeBit(val & 0x04);
    this.encodeBit(val & 0x02);
    this.encodeLastBit(val & 0x01);

    // Train match confidence on the actual byte so later bypass decisions are calibrated.
    if (this.byteBypass)
      this.model.updateByteBypass(val);
  }

  @Override
  public OutputBitStream getBitStream() {
    return this.bitstream;
  }

  @Override
  public void dispose() {
    if (this.disposed)
      return;

    this.disposed = true;
    this.bitstream.writeBits(this.low | MASK_0_24, 56);
  }
}
