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
import io.github.flanglet.kanzi.EntropyEncoder;
import io.github.flanglet.kanzi.Memory;
import io.github.flanglet.kanzi.OutputBitStream;
import io.github.flanglet.kanzi.SliceByteArray;

/**
 * Context mixing probability model and carry-propagating binary range coder in one specialized
 * encoder.
 */
public final class CMEntropyEncoder implements EntropyEncoder {
  private static final long TOP = 0x00FFFFFFFFFFFFFFL;
  private static final long MASK_0_24 = 0x0000000000FFFFFFL;
  private static final long MIN_RANGE = 0x0000000001000000L;
  private static final int MAX_BLOCK_SIZE = 1 << 30;
  private static final int MAX_CHUNK_SIZE = 1 << 26;

  private final CMEntropyModel model;
  private final OutputBitStream bitstream;
  private boolean disposed;
  private final SliceByteArray sba;

  public CMEntropyEncoder(OutputBitStream bitstream) {
    this(bitstream, null);
  }

  public CMEntropyEncoder(OutputBitStream bitstream, Map<String, Object> ctx) {
    if (bitstream == null)
      throw new NullPointerException("CM codec: Invalid null bitstream parameter");

    this.model = new CMEntropyModel(ctx, true);
    this.bitstream = bitstream;
    this.disposed = false;
    this.sba = new SliceByteArray(new byte[0], 0);
  }

  private void ensureCapacity(int required) {
    if (required <= this.sba.length)
      return;

    final int grownSize = this.sba.length + Math.max(this.sba.length >> 2, 1 << 10);
    final int newSize = Math.max(required, Math.max(grownSize, 1024));
    final byte[] buf = new byte[newSize];

    if ((this.sba.array != null) && (this.sba.index > 0))
      System.arraycopy(this.sba.array, 0, buf, 0, this.sba.index);

    this.sba.array = buf;
    this.sba.length = newSize;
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

    final char[][] counter1 = this.model.counter1;
    final char[][] counter2 = this.model.counter2;

    while (startChunk < end) {
      final int chunkSize = Math.min(length, end - startChunk);
      final int endChunk = startChunk + chunkSize;
      this.sba.index = 0;

      int c1 = this.model.c1;
      int c2 = this.model.c2;
      int runMask = this.model.runMask;
      long low = 0L;
      long range = TOP;
      int cache = 0;
      int csz = 1;
      byte[] out = this.sba.array;
      int outIdx = 0;
      int outCap = this.sba.length;

      for (int i = startChunk; i < endChunk; i++) {
        final int v = block[i] & 0xFF;
        final int c1WithSentinel = 0x100 | c1;

        for (int bp = 7; bp >= 0; bp--) {
          final int ctx = (v + 256) >>> (bp + 1);
          final char[] pc1 = counter1[ctx];
          final int a = pc1[256];
          final int b = pc1[c1];
          final int p = (13 * (a + b) + 6 * pc1[c2]) >> 5;
          // Track whether the bits of the current byte seen so far still match the previous
          // byte c1, and if so, whether c1's next bit is 0 or 1. This lets SSE predict byte
          // repeats directly and stop predicting a repeat as soon as any bit differs from c1:
          // - shifted: shifts (0x100 | c1) right to the current bit position so (shifted >>> 1)
          //   matches ctx when all prior bits equal c1, and (shifted & 1) is c1's current bit.
          // - c1Match: selects the SSE bank (0 = already differed from c1, 0x200 = matches c1
          //   so far and c1's bit is 0, 0x400 = matches c1 so far and c1's bit is 1).
          final int shifted = c1WithSentinel >>> bp;
          final int c1Match = ((shifted >>> 1) == ctx) ? (0x200 << (shifted & 1)) : 0;
          final char[] pc2 = counter2[ctx | runMask | c1Match];
          final int idx = p >>> 12;
          final int c20 = pc2[idx];
          final int c21 = pc2[idx + 1];
          final int pred = (p + p + 3 * (c20 + c21) + 64) >>> 7;

          final long bound = (range >>> 12) * pred;
          final int bit = (v >>> bp) & 1;

          if (bit == 0) {
            low += bound;
            range -= bound;
            pc1[256] = (char) (a - (a >> CMEntropyModel.FAST_RATE));
            pc1[c1] = (char) (b - (b >> CMEntropyModel.MEDIUM_RATE));
            pc2[idx] = (char) (c20 - (c20 >> CMEntropyModel.SLOW_RATE));
            pc2[idx + 1] = (char) (c21 - (c21 >> CMEntropyModel.SLOW_RATE));
          } else {
            range = bound;
            final int offset = CMEntropyModel.PSCALE - 16;
            pc1[256] = (char) (a - ((a - offset) >> CMEntropyModel.FAST_RATE));
            pc1[c1] = (char) (b - ((b - offset) >> CMEntropyModel.MEDIUM_RATE));
            pc2[idx] = (char) (c20 - ((c20 - offset) >> CMEntropyModel.SLOW_RATE));
            pc2[idx + 1] = (char) (c21 - ((c21 - offset) >> CMEntropyModel.SLOW_RATE));
          }

          if (range < MIN_RANGE) {
            final int carry = (int) (low >>> 56);
            final int top32 = (int) (low >>> 24);

            if ((top32 != -1) || (carry != 0)) {
              if (outCap - outIdx < ((csz << 2) + 16)) {
                this.sba.index = outIdx;
                this.ensureCapacity(outIdx + (csz << 2) + 16);
                out = this.sba.array;
                outCap = this.sba.length;
              }

              int temp = cache;

              do {
                Memory.BigEndian.writeInt32(out, outIdx, temp + carry);
                outIdx += 4;
                temp = -1;
              } while (--csz != 0);

              cache = top32;
            }

            csz++;
            low = (low & MASK_0_24) << 32;
            range <<= 32;
          }
        }

        c2 = c1;
        c1 = v;
        runMask = (c1 == c2) ? 0x100 : 0;
      }

      if (outCap - outIdx < ((csz << 2) + 16)) {
        this.sba.index = outIdx;
        this.ensureCapacity(outIdx + (csz << 2) + 16);
        out = this.sba.array;
      }

      final int carry = (int) (low >>> 56);
      final int top32 = (int) (low >>> 24);
      int temp = cache;

      do {
        Memory.BigEndian.writeInt32(out, outIdx, temp + carry);
        outIdx += 4;
        temp = -1;
      } while (--csz != 0);

      Memory.BigEndian.writeInt32(out, outIdx, top32);
      outIdx += 4;
      out[outIdx++] = (byte) (low >>> 16);
      out[outIdx++] = (byte) (low >>> 8);
      out[outIdx++] = (byte) low;

      // The initial dummy cache word at offset 0 is always 0 and omitted.
      final int payloadLen = outIdx - 4;
      this.model.c1 = c1;
      this.model.c2 = c2;
      this.model.runMask = runMask;

      EntropyUtils.writeVarInt(this.bitstream, payloadLen);
      this.bitstream.writeBits(out, 4, 8 * payloadLen);
      startChunk = endChunk;
    }

    return count;
  }

  @Override
  public OutputBitStream getBitStream() {
    return this.bitstream;
  }

  @Override
  public void dispose() {
    if (this.disposed == true)
      return;

    this.disposed = true;
  }
}
