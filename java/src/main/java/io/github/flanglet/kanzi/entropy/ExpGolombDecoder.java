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

import io.github.flanglet.kanzi.EntropyDecoder;
import io.github.flanglet.kanzi.InputBitStream;

// Exponential Golomb Coder
public final class ExpGolombDecoder implements EntropyDecoder {
  private final boolean signed;
  private final InputBitStream bitstream;

  public ExpGolombDecoder(InputBitStream bitstream, boolean signed) {
    if (bitstream == null)
      throw new NullPointerException("ExpGolomb codec: Invalid null bitstream parameter");

    this.signed = signed;
    this.bitstream = bitstream;
  }

  public boolean isSigned() {
    return this.signed;
  }

  public byte decodeByte() {
    if (this.bitstream.readBit() == 1)
      return 0;

    int log2 = 1;

    while (this.bitstream.readBit() == 0)
      log2++;

    final int maxLog2 = this.signed ? 7 : 8;
    log2 = Math.min(log2, maxLog2);

    if (this.signed == true) {
      // Decode signed: read value + sign
      long res = this.bitstream.readBits(log2 + 1);
      final long sgn = res & 1;
      res = (res >>> 1) + (1 << log2) - 1;
      return (byte) ((res - sgn) ^ -sgn); // res or -res
    }

    // Decode unsigned
    return (byte) ((1 << log2) - 1 + this.bitstream.readBits(log2));
  }

  @Override
  public InputBitStream getBitStream() {
    return this.bitstream;
  }

  @Override
  /**
   * Decodes a block of data by reading it directly from the bitstream.
   * <p>
   * This method reads {@code count} bytes from the bitstream into the provided {@code block} array.
   * </p>
   *
   * @param block The byte array to decode into.
   * @param blkptr The starting position in the block.
   * @param count The number of bytes to decode.
   * @return The number of bytes decoded, or -1 if an error occurs (e.g., invalid parameters).
   */
  public int decode(byte[] block, int blkptr, int count) {
    if ((block == null) || (blkptr + count > block.length) || (blkptr < 0) || (count < 0))
      return -1;

    final int end = blkptr + count;
    long bitBuf = 0;
    int avail = 0;
    int i = blkptr;

    if (this.signed == true) {
      while (i < end) {
        if (avail < 16) {
          if (end - i < avail + 32)
            break;

          bitBuf |= this.bitstream.readBits(32) << (32 - avail);
          avail += 32;
        }

        if (bitBuf < 0) {
          block[i++] = 0;
          bitBuf <<= 1;
          avail--;
        } else {
          if ((bitBuf >>> 56) == 0)
            break;

          final int lz = Long.numberOfLeadingZeros(bitBuf);
          final int total = 2 * lz + 2;
          final int res = (int) (bitBuf >>> (64 - total)) & ((1 << (lz + 1)) - 1);
          final int value = (res >>> 1) + ((1 << lz) - 1);
          final int sgn = res & 1;
          block[i++] = (byte) ((value ^ -sgn) + sgn);
          bitBuf <<= total;
          avail -= total;
        }
      }
    } else {
      while (i < end) {
        if (avail < 17) {
          if (end - i < avail + 32)
            break;

          bitBuf |= this.bitstream.readBits(32) << (32 - avail);
          avail += 32;
        }

        if (bitBuf < 0) {
          block[i++] = 0;
          bitBuf <<= 1;
          avail--;
        } else {
          if ((bitBuf >>> 55) == 0)
            break;

          final int lz = Long.numberOfLeadingZeros(bitBuf);
          final int total = 2 * lz + 1;
          final int suffix = (int) (bitBuf >>> (64 - total)) & ((1 << lz) - 1);
          block[i++] = (byte) (((1 << lz) - 1) + suffix);
          bitBuf <<= total;
          avail -= total;
        }
      }
    }

    // Drain any buffered bits before falling back to decodeByte()
    final int maxLog2 = this.signed ? 7 : 8;
    final int sgnBit = this.signed ? 1 : 0;

    while ((i < end) && (avail > 0)) {
      final int bit = (int) (bitBuf >>> 63);
      bitBuf <<= 1;
      avail--;

      if (bit != 0) {
        block[i++] = 0;
        continue;
      }

      int log2 = 1;

      while (true) {
        final int b;

        if (avail > 0) {
          b = (int) (bitBuf >>> 63);
          bitBuf <<= 1;
          avail--;
        } else {
          b = this.bitstream.readBit();
        }

        if (b != 0)
          break;

        log2++;
      }

      log2 = Math.min(log2, maxLog2);
      final int base = (1 << log2) - 1;
      final int n = log2 + sgnBit;
      final int res;

      if (avail >= n) {
        res = (int) (bitBuf >>> (64 - n));
        bitBuf <<= n;
        avail -= n;
      } else if (avail > 0) {
        final int rem = n - avail;
        res = ((int) (bitBuf >>> (64 - avail)) << rem) | (int) this.bitstream.readBits(rem);
        bitBuf = 0;
        avail = 0;
      } else {
        res = (int) this.bitstream.readBits(n);
      }

      if (this.signed == true) {
        final int value = (res >>> 1) + base;
        final int sgn = res & 1;
        block[i++] = (byte) ((value ^ -sgn) + sgn);
      } else {
        block[i++] = (byte) (base + res);
      }
    }

    for (; i < end; i++)
      block[i] = this.decodeByte();

    return count;
  }

  @Override
  public void dispose() {}
}
