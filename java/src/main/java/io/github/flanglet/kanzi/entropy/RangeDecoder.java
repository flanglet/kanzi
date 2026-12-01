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
import io.github.flanglet.kanzi.BitStreamException;
import io.github.flanglet.kanzi.Global;
import io.github.flanglet.kanzi.InputBitStream;
import io.github.flanglet.kanzi.EntropyDecoder;

/**
 * <p>
 * Implementation of a range decoder based on the algorithm described by G.N.N. Martin in his
 * seminal article in 1979, and optimized for speed. This implementation is derived from Dmitry
 * Subbotin's Order 0 range coder.
 * </p>
 *
 * <p>
 * A range decoder reads a compressed stream of data and reconstructs the original symbols based on
 * their probabilities. It maintains a current range and a code value, narrowing the range with each
 * decoded symbol and normalizing it by reading more bits from the bitstream when necessary.
 * </p>
 *
 * <p>
 * This class is not thread-safe.
 * </p>
 *
 * @see RangeEncoder
 * @see EntropyDecoder
 */
public final class RangeDecoder implements EntropyDecoder {
  /**
   * The top value for the range, used in range coding. This value defines the maximum possible
   * range.
   */
  private static final long TOP_RANGE = 0x0FFFFFFFFFFFFFFFL;
  /**
   * The bottom value for the range, used in range coding. When the range falls below this value,
   * normalization occurs.
   */
  private static final long BOTTOM_RANGE = 0x000000000000FFFFL;
  /**
   * A mask used to check if the most significant bits of the low and (low + range) values are the
   * same, indicating that bits can be shifted out.
   */
  private static final long RANGE_MASK = 0x0FFFFFFF00000000L;
  /**
   * The default chunk size for processing data. This value determines how many bytes are processed
   * before frequency statistics are reset.
   */
  private static final int DEFAULT_CHUNK_SIZE = 1 << 15; // 32 KB by default
  /**
   * The maximum allowed chunk size.
   */
  private static final int MAX_CHUNK_SIZE = 1 << 30;
  /**
   * The alphabet of symbols, mapping internal indices to actual byte values.
   */
  private final int[] alphabet;
  /**
   * The frequencies of symbols in the current chunk.
   */
  private final int[] freqs;
  private long[] f2s; // packed symbol, frequency and cumulative frequency
  /**
   * The input bitstream from which compressed data is read.
   */
  private final InputBitStream bitstream;
  /**
   * The chunk size for processing data.
   */
  private final int chunkSize;
  /**
   * The current shift value, derived from the log range, used in range calculations.
   */
  private int shift;

  /**
   * Creates a new {@code RangeDecoder} with the specified input bitstream and a default chunk size.
   *
   * @param bitstream The {@link InputBitStream} to read compressed data from.
   * @throws NullPointerException if {@code bitstream} is {@code null}.
   */
  public RangeDecoder(InputBitStream bitstream) {
    this(bitstream, DEFAULT_CHUNK_SIZE);
  }

  /**
   * Creates a new {@code RangeDecoder} with the specified input bitstream and chunk size. The chunk
   * size indicates how many bytes are decoded (per block) before resetting the frequency
   * statistics.
   *
   * @param bitstream The {@link InputBitStream} to read compressed data from.
   * @param chunkSize The size of data chunks to process. Must be at least 1024 and at most
   *        {@link #MAX_CHUNK_SIZE}.
   * @throws NullPointerException if {@code bitstream} is {@code null}.
   * @throws IllegalArgumentException if {@code chunkSize} is out of range.
   */
  public RangeDecoder(InputBitStream bitstream, int chunkSize) {
    if (bitstream == null)
      throw new NullPointerException("Range codec: Invalid null bitstream parameter");

    if (chunkSize < 1024)
      throw new IllegalArgumentException("Range codec: The chunk size must be at least 1024");

    if (chunkSize > MAX_CHUNK_SIZE)
      throw new IllegalArgumentException(
          "Range codec: The chunk size must be at most " + MAX_CHUNK_SIZE);

    this.bitstream = bitstream;
    this.chunkSize = chunkSize;
    this.freqs = new int[256];
    this.alphabet = new int[256];
    this.f2s = new long[0];
  }

  /**
   * Decodes the header of a data chunk, which includes the alphabet, frequencies, and log range.
   * This information is used to set up the decoding tables for the current chunk.
   *
   * @param frequencies An array to store the decoded frequencies of symbols.
   * @return The size of the alphabet (number of unique symbols) in the chunk.
   * @throws BitStreamException if the bitstream contains invalid data, such as incorrect range coding
   *         symbol, frequency size, or frequency value, or if the bitstream is corrupted.
   */
  protected int decodeHeader(int[] frequencies) {
    int alphabetSize = EntropyUtils.decodeAlphabet(this.bitstream, this.alphabet);

    if (alphabetSize == 0)
      return 0;

    final int logRange = (int) (8 + this.bitstream.readBits(3));

    if ((logRange < 8) || (logRange > 15))
      throw new BitStreamException(
          "Invalid bitstream: range = " + logRange + " (must be in [8..15])",
          BitStreamException.INVALID_STREAM);

    final int scale = 1 << logRange;
    this.shift = logRange;
    int sum = 0;
    final int chkSize = (alphabetSize >= 64) ? 8 : 6;
    final int llr = Global.log2(logRange) + 1;

    // Decode all frequencies (but the first one) by chunks of size 'inc'
    for (int i = 1; i < alphabetSize; i += chkSize) {
      final int logMax = (int) this.bitstream.readBits(llr);

      if (1 << logMax > scale) {
        throw new BitStreamException(
            "Invalid bitstream: incorrect frequency size " + logMax + " in range decoder",
            BitStreamException.INVALID_STREAM);
      }

      final int endj = (i + chkSize < alphabetSize) ? i + chkSize : alphabetSize;

      // Read frequencies
      for (int j = i; j < endj; j++) {
        int freq = (logMax == 0) ? 1 : (int) (1 + this.bitstream.readBits(logMax));

        if ((freq <= 0) || (freq >= scale)) {
          throw new BitStreamException("Invalid bitstream: incorrect frequency " + freq
              + " for symbol '" + this.alphabet[j] + "' in range decoder",
              BitStreamException.INVALID_STREAM);
        }

        frequencies[this.alphabet[j]] = freq;
        sum += freq;
      }
    }

    // Infer first frequency
    if (sum >= scale) {
      throw new BitStreamException(
          "Invalid bitstream: incorrect frequency sum " + sum + " in range decoder",
          BitStreamException.INVALID_STREAM);
    }

    frequencies[this.alphabet[0]] = scale - sum;

    if (this.f2s.length < scale)
      this.f2s = new long[scale];

    // Only symbols in the current alphabet have fresh frequencies.
    int cumFreq = 0;

    for (int i = 0; i < alphabetSize; i++) {
      final int symbol = this.alphabet[i];
      final int freq = frequencies[symbol];
      final long entry = ((long) symbol << 32) | ((long) freq << 16) | cumFreq;
      Arrays.fill(this.f2s, cumFreq, cumFreq + freq, entry);
      cumFreq += freq;
    }

    return alphabetSize;
  }

  /**
   * Decodes a block of data.
   * <p>
   * This method reads compressed data from the internal bitstream and decodes it into the provided
   * byte array. It processes data in chunks, resetting frequency statistics for each chunk.
   * </p>
   *
   * @param block The byte array to decode into.
   * @param blkptr The starting position in the block.
   * @param count The number of bytes to decode.
   * @return The number of bytes decoded, or -1 if an error occurs (e.g., invalid parameters).
   */
  @Override
  public int decode(byte[] block, int blkptr, int count) {
    if ((block == null) || (blkptr + count > block.length) || (blkptr < 0) || (count < 0))
      return -1;

    if (count == 0)
      return 0;

    final int end = blkptr + count;
    final int sz = this.chunkSize;
    int startChunk = blkptr;

    while (startChunk < end) {
      final int endChunk = (startChunk + sz < end) ? startChunk + sz : end;
      final int alphabetSize = this.decodeHeader(this.freqs);

      if (alphabetSize == 0)
        return startChunk - blkptr;

      if (alphabetSize == 1) {
        // Shortcut for chunks with only one symbol
        for (int i = startChunk; i < endChunk; i++)
          block[i] = (byte) this.alphabet[0];

        startChunk = endChunk;
        continue;
      }

      this.decodeChunk(block, startChunk, endChunk);

      startChunk = endChunk;
    }

    return count;
  }

  private void decodeChunk(byte[] block, int start, int end) {
    long range = TOP_RANGE;
    long low = 0;
    final InputBitStream bs = this.bitstream;
    long code = bs.readBits(60);
    final int shift = this.shift;
    final int scale = 1 << shift;
    final long[] table = this.f2s;

    for (int i = start; i < end; i++) {
      range >>>= shift;

      if (range == 0) {
        throw new BitStreamException("Invalid bitstream: incorrect range in range decoder",
            BitStreamException.INVALID_STREAM);
      }

      final long cum = Long.divideUnsigned(code - low, range);

      if (Long.compareUnsigned(cum, scale) >= 0) {
        throw new BitStreamException(
            "Invalid bitstream: incorrect cumulative frequency in range decoder",
            BitStreamException.INVALID_STREAM);
      }

      final long entry = table[(int) cum];
      low += (entry & 0xFFFF) * range;
      range *= (entry >>> 16) & 0xFFFF;
      block[i] = (byte) (entry >>> 32);

      while (true) {
        if (((low ^ (low + range)) & RANGE_MASK) != 0) {
          if (range > BOTTOM_RANGE)
            break;

          range = -low & BOTTOM_RANGE;
        }

        code = (code << 28) | bs.readBits(28);
        range <<= 28;
        low <<= 28;
      }
    }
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
