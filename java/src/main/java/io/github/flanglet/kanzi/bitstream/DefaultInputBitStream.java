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

package io.github.flanglet.kanzi.bitstream;

import java.io.IOException;
import java.io.InputStream;
import io.github.flanglet.kanzi.Memory;
import io.github.flanglet.kanzi.BitStreamException;
import io.github.flanglet.kanzi.InputBitStream;


/**
 * A default implementation of the {@link InputBitStream} interface that reads bits from an input
 * stream. This class buffers input data for efficient bit-level reading and handles various edge
 * cases, including end-of-stream conditions.
 * <p>
 * The input stream is read into a byte buffer, from which bits are extracted as needed. The buffer
 * size must be a multiple of 8 and at least 1024 bytes.
 * </p>
 */
public final class DefaultInputBitStream implements InputBitStream {
  private final InputStream is;
  private final byte[] buffer;
  private int position; // Index of the current byte (consumed if bitIndex == -1)
  private int availBits; // Bits not consumed in current
  private long read; // Total bits read so far
  private boolean closed; // Indicates if the stream is closed
  private int maxPosition; // Maximum valid position in the buffer
  private long current; // Current value of bits being read

  /**
   * Constructs a DefaultInputBitStream with the specified input stream and buffer size.
   *
   * @param is the InputStream to read bits from
   * @param bufferSize the size of the buffer (must be at least 1024 and a multiple of 8)
   * @throws NullPointerException if the provided InputStream is null
   * @throws IllegalArgumentException if the buffer size is invalid
   */
  public DefaultInputBitStream(InputStream is, int bufferSize) {
    if (is == null)
      throw new NullPointerException("Invalid null input stream parameter");

    if (bufferSize < 1024)
      throw new IllegalArgumentException("Invalid buffer size (must be at least 1024)");

    if (bufferSize > 1 << 28)
      throw new IllegalArgumentException("Invalid buffer size (must be at most 268435456)");

    if ((bufferSize & 7) != 0)
      throw new IllegalArgumentException("Invalid buffer size (must be a multiple of 8)");

    this.is = is;
    this.buffer = new byte[bufferSize];
    this.availBits = 0;
    this.maxPosition = -1;
  }

  /**
   * Reads a single bit from the input stream.
   *
   * @return 1 or 0
   * @throws BitStreamException if the stream is closed or an error occurs
   */
  @Override
  public int readBit() throws BitStreamException {
    if (this.availBits == 0)
      this.pullCurrent(); // Triggers an exception if stream is closed

    this.availBits--;
    return (int) (this.current >> this.availBits) & 1;
  }

  /**
   * Reads a specified number of bits from the input stream.
   *
   * @param count the number of bits to read (must be in the range [1..64])
   * @return the value of the read bits as a long
   * @throws BitStreamException if the stream is closed or an error occurs
   */
  @Override
  public long readBits(int count) throws BitStreamException {
    if (((count - 1) & -64) != 0)
      throw new IllegalArgumentException("Invalid bit count: " + count + " (must be in [1..64])");

    if (count <= this.availBits) {
      // Enough spots available in 'current'
      this.availBits -= count;
      return (this.current >>> this.availBits) & (-1L >>> -count);
    }

    // Not enough spots available in 'current'
    count -= this.availBits;
    final long res = this.current & ((1L << this.availBits) - 1);
    this.pullCurrent();
    return (res << count) | this.readBits(count);
  }

  /**
   * Reads a specified number of bits from the input stream into a byte array.
   *
   * @param bits the array to store the read bits
   * @param start the starting index in the array
   * @param count the number of bits to read
   * @return the number of bits successfully read
   * @throws BitStreamException if the stream is closed or an error occurs
   */
  @Override
  public int readBits(byte[] bits, int start, int count) throws BitStreamException {
    if (this.isClosed() == true)
      throw new BitStreamException("Stream closed", BitStreamException.STREAM_CLOSED);

    if ((count < 0) || ((count >> 3) > bits.length - start))
      throw new IllegalArgumentException("Invalid bit count: " + count + " (must be in [1.."
          + (((long) (bits.length - start)) << 3) + "])");

    if (count == 0)
      return 0;

    int remaining = count;

    // Byte aligned cursor ?
    if ((this.availBits & 7) == 0) {
      // Drain any whole bytes already cached in this.current
      while ((this.availBits > 0) && (remaining >= 8)) {
        this.availBits -= 8;
        bits[start++] = (byte) (this.current >>> this.availBits);
        remaining -= 8;
      }

      if (remaining >= 8) {
        int availBytes = this.maxPosition + 1 - this.position;
        int remBytes = remaining >> 3;

        // First drain any bytes still sitting in the internal buffer
        if (availBytes > 0) {
          final int copyBytes = Math.min(remBytes, availBytes);
          System.arraycopy(this.buffer, this.position, bits, start, copyBytes);
          this.position += copyBytes;
          start += copyBytes;
          remBytes -= copyBytes;
          remaining -= (copyBytes << 3);
        }

        // For large aligned reads, bypass the internal buffer and read directly
        // into the destination array to avoid an extra copy.
        if (remBytes >= this.buffer.length) {
          this.read += (((long) this.maxPosition + 1) << 3);
          this.position = 0;
          this.maxPosition = -1;

          while (remBytes >= this.buffer.length) {
            int size;

            try {
              size = this.is.read(bits, start, remBytes);
            } catch (IOException e) {
              throw new BitStreamException(e.getMessage(), BitStreamException.END_OF_STREAM);
            }

            if (size <= 0) {
              throw new BitStreamException("No more data to read in the bitstream",
                  BitStreamException.END_OF_STREAM);
            }

            this.read += (((long) size) << 3);
            start += size;
            remBytes -= size;
            remaining -= (size << 3);
          }
        }

        // Refill the internal buffer for any remaining whole bytes
        while (remBytes > 0) {
          final int got = this.readFromInputStream(this.buffer.length);
          final int copyBytes = Math.min(remBytes, got);
          System.arraycopy(this.buffer, this.position, bits, start, copyBytes);
          this.position += copyBytes;
          start += copyBytes;
          remBytes -= copyBytes;
          remaining -= (copyBytes << 3);
        }
      }
    } else if (remaining >= 64) {
      // Not byte aligned: drain whole bytes from this.current so availBits is in [1..7].
      // Each output byte then combines the low 'shr' bits of the previous input byte
      // with the high 'shl = 8 - shr' bits of the next input byte.
      while (this.availBits >= 8) {
        this.availBits -= 8;
        bits[start++] = (byte) (this.current >>> this.availBits);
        remaining -= 8;
      }

      final int shr = this.availBits;
      final int shl = 8 - shr;
      int remBytes = remaining >> 3;

      while (remBytes > 0) {
        if (this.position > this.maxPosition)
          this.readFromInputStream(this.buffer.length);

        final int availBytes = this.maxPosition + 1 - this.position;
        final int n = Math.min(remBytes, availBytes);
        final byte[] src = this.buffer;
        int srcPos = this.position;

        // First byte stitches the leftover bits in this.current with src[srcPos]
        bits[start] = (byte) (((this.current & 0xFFL) << shl) | ((src[srcPos] & 0xFF) >>> shr));

        int k = 1;

        // Process 8 bytes at a time: shifting a big-endian 64-bit word left by 'shl'
        // aligns bytes 0..6 directly, leaving only the low 'shl' bits of byte 7 to OR in.
        for (; k + 8 <= n; k += 8) {
          final long prev = Memory.BigEndian.readLong64(src, srcPos + k - 1);
          final long out = (prev << shl) | ((src[srcPos + k + 7] & 0xFFL) >>> shr);
          Memory.BigEndian.writeLong64(bits, start + k, out);
        }

        // Scalar tail for the remaining < 8 bytes in this buffer chunk
        for (; k < n; k++)
          bits[start + k] =
              (byte) (((src[srcPos + k - 1] & 0xFF) << shl) | ((src[srcPos + k] & 0xFF) >>> shr));

        // Carry the unconsumed low 'shr' bits of the last read byte in this.current
        this.current = src[srcPos + n - 1] & 0xFFL;
        this.position += n;
        start += n;
        remBytes -= n;
        remaining -= (n << 3);
      }
    }

    // Last bytes
    while (remaining >= 8) {
      bits[start] = (byte) this.readBits(8);
      start++;
      remaining -= 8;
    }

    if (remaining > 0)
      bits[start] = (byte) (this.readBits(remaining) << (8 - remaining));

    return count;
  }

  /**
   * Reads a specified number of bytes from the underlying input stream into the buffer. This method
   * is responsible for handling stream closure and ensuring that data is available for subsequent
   * bit reads.
   *
   * @param count the number of bytes to read from the input stream
   * @return the number of bytes actually read, or -1 if the end of the stream is reached
   * @throws BitStreamException if the stream is closed or no more data can be read
   */
  private int readFromInputStream(int count) throws BitStreamException {
    if (this.isClosed()) {
      throw new BitStreamException("Stream closed", BitStreamException.STREAM_CLOSED);
    }

    if (count == 0) {
      return 0; // No bytes to read
    }

    int size = -1;

    try {
      size = this.is.read(this.buffer, 0, count);

      if (size <= 0) {
        throw new BitStreamException("No more data to read in the bitstream",
            BitStreamException.END_OF_STREAM);
      }

      return size;
    } catch (IOException e) {
      throw new BitStreamException(e.getMessage(), BitStreamException.END_OF_STREAM);
    } finally {
      this.position = 0;
      this.read += (((long) this.maxPosition + 1) << 3); // Update read bits count
      this.maxPosition = (size <= 0) ? -1 : size - 1; // Adjust max position based on read size
    }
  }


  /**
   * Pulls 64 bits of current value from buffer.
   */
  private void pullCurrent() {
    if (this.position > this.maxPosition)
      this.readFromInputStream(this.buffer.length);

    if (this.position + 7 > this.maxPosition) {
      // End of stream: overshoot max position => adjust bit index
      int shift = (this.maxPosition - this.position) << 3;
      this.availBits = shift + 8;
      long val = 0;

      while (this.position <= this.maxPosition) {
        val |= (((long) (this.buffer[this.position++] & 0xFF)) << shift);
        shift -= 8;
      }

      this.current = val;
    } else {
      // Regular processing, buffer length is multiple of 8
      this.current = Memory.BigEndian.readLong64(this.buffer, this.position);
      this.availBits = 64;
      this.position += 8;
    }
  }

  /**
   * Closes the input stream and releases any resources associated with it.
   */
  @Override
  public void close() {
    if (this.isClosed() == true)
      return;

    this.closed = true;

    // Reset fields to force a readFromInputStream() and trigger an exception
    // on readBit() or readBits()
    this.read -= this.availBits;
    this.availBits = 0;
    this.maxPosition = -1;
  }

  /**
   * Returns the total number of bits read so far from the input stream.
   *
   * @return the total bits read
   */
  @Override
  public long read() {
    return this.read + (this.position << 3) - this.availBits;
  }

  /**
   * Checks if there are more bits to read from the input stream.
   *
   * @return true if there are more bits to read, false otherwise
   */
  @Override
  public boolean hasMoreToRead() {
    if (this.isClosed() == true)
      return false;

    if ((this.position < this.maxPosition) || (this.availBits > 0))
      return true;

    try {
      this.readFromInputStream(this.buffer.length);
    } catch (BitStreamException e) {
      return false;
    }

    return true;
  }

  /**
   * Checks if the input stream is closed.
   *
   * @return true if the stream is closed, false otherwise
   */
  public boolean isClosed() {
    return this.closed;
  }
}
