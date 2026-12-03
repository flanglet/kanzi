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
import io.github.flanglet.kanzi.BitStreamException;
import io.github.flanglet.kanzi.EntropyDecoder;
import io.github.flanglet.kanzi.InputBitStream;
import io.github.flanglet.kanzi.Memory;

/**
 * <p>
 * Implementation of a Huffman decoder. This class decodes symbols from a bitstream using Huffman
 * codes, which are variable-length codes optimized for symbol frequencies.
 * </p>
 *
 * <p>
 * The decoder uses a lookup table to efficiently map incoming bits to symbols. It supports
 * different bitstream versions and handles chunk-based decoding.
 * </p>
 *
 * <p>
 * This class is not thread-safe.
 * </p>
 */
public class HuffmanDecoder implements EntropyDecoder {
  /**
   * A mask used to extract the relevant bits for table lookup in bitstream version 4.
   */
  private static final int TABLE_MASK_V4 = (1 << HuffmanCommon.MAX_SYMBOL_SIZE_V4) - 1;

  private static final int LOOKUP_SHIFT = 64 - HuffmanCommon.MAX_SYMBOL_SIZE_V4;
  private static final int FRAGMENT_GUARD_BYTES = 8;

  private final InputBitStream bitstream;
  private final int[] codes;
  private final int[] alphabet;
  private final short[] sizes;
  private final short[] table; // decoding table: code -> size, symbol
  private byte[] buffer;
  private final int chunkSize;
  private final int order;
  private short[] tablesOrder1;
  private final int maxSymbolSize;
  private final int bsVersion;

  /**
   * Creates a new {@code HuffmanDecoder}.
   *
   * @param bitstream The {@link InputBitStream} to read compressed data from.
   * @param ctx A map containing additional context information for decompression.
   * @throws BitStreamException if an error occurs during bitstream operations.
   */
  public HuffmanDecoder(InputBitStream bitstream, Map<String, Object> ctx)
      throws BitStreamException {
    this(bitstream, 0, HuffmanCommon.MAX_CHUNK_SIZE, ctx);
  }

  /**
   * Creates a new {@code HuffmanDecoder} with the specified chunk size.
   *
   * @param bitstream The {@link InputBitStream} to read compressed data from.
   * @param chunkSize The size of data chunks to process.
   * @param ctx A map containing additional context information for decompression.
   * @throws BitStreamException if an error occurs during bitstream operations.
   * @throws IllegalArgumentException if {@code chunkSize} is out of range.
   */
  public HuffmanDecoder(InputBitStream bitstream, int chunkSize, Map<String, Object> ctx)
      throws BitStreamException {
    this(bitstream, 0, chunkSize, ctx);
  }

  /**
   * Creates a Huffman decoder with the specified order and base chunk size. Order 1 scales the
   * chunk size by 32, giving a default chunk size of 512 KiB.
   *
   * @param bitstream The {@link InputBitStream} to read compressed data from.
   * @param order The model order, either 0 or 1.
   * @param chunkSize The base size of data chunks to process.
   * @param ctx A map containing additional context information for decompression.
   * @throws BitStreamException if an error occurs during bitstream operations.
   * @throws IllegalArgumentException if {@code order} or {@code chunkSize} is out of range.
   */
  public HuffmanDecoder(InputBitStream bitstream, int order, int chunkSize,
      Map<String, Object> ctx) throws BitStreamException {
    if (bitstream == null)
      throw new NullPointerException("Huffman codec: Invalid null bitstream parameter");

    if (chunkSize < HuffmanCommon.MIN_CHUNK_SIZE)
      throw new IllegalArgumentException("Huffman codec: The chunk size must be at least 1024");

    if (chunkSize > HuffmanCommon.MAX_CHUNK_SIZE)
      throw new IllegalArgumentException(
          "Huffman codec: The chunk size must be at most " + HuffmanCommon.MAX_CHUNK_SIZE);

    if ((order != 0) && (order != 1))
      throw new IllegalArgumentException("Huffman codec: The order must be 0 or 1");

    this.bsVersion = (ctx == null) ? 6 : (Integer) ctx.getOrDefault("bsVersion", 6);
    this.bitstream = bitstream;
    this.sizes = new short[256];
    this.alphabet = new int[256];
    this.codes = new int[256];
    this.buffer = new byte[0];
    this.order = order;
    this.chunkSize = chunkSize << (5 * order);
    this.maxSymbolSize = HuffmanCommon.MAX_SYMBOL_SIZE_V4;
    this.table = new short[1 << this.maxSymbolSize];

    // Default lengths & canonical codes
    for (int i = 0; i < 256; i++) {
      this.sizes[i] = 8;
      this.codes[i] = i;
    }
  }

  /**
   * Reads the code lengths from the bitstream and generates the Huffman codes for decoding.
   *
   * @return The number of symbols in the alphabet, or 0 if the alphabet is empty.
   * @throws BitStreamException if the bitstream contains invalid data, such as incorrect Huffman
   *         symbol or code size.
   */
  public int readLengths() throws BitStreamException {
    final int count = EntropyUtils.decodeAlphabet(this.bitstream, this.alphabet);

    if (count == 0)
      return 0;

    ExpGolombDecoder egdec = new ExpGolombDecoder(this.bitstream, true);
    int curSize = 2;

    // Decode lengths
    for (int i = 0; i < count; i++) {
      final int s = this.alphabet[i];

      if ((s & 0xFF) != s) {
        throw new BitStreamException("Invalid bitstream: incorrect Huffman symbol " + s,
            BitStreamException.INVALID_STREAM);
      }

      this.codes[s] = 0;
      curSize += egdec.decodeByte();

      if ((curSize <= 0) || (curSize > this.maxSymbolSize)) {
        throw new BitStreamException(
            "Invalid bitstream: incorrect size " + curSize + " for Huffman symbol " + s,
            BitStreamException.INVALID_STREAM);
      }

      this.sizes[s] = (short) curSize;
    }

    // Create canonical codes
    if (HuffmanCommon.generateCanonicalCodes(this.sizes, this.codes, this.alphabet, count,
        this.maxSymbolSize) < 0) {
      throw new BitStreamException("Could not generate Huffman codes: max code length ("
          + this.maxSymbolSize + " bits) exceeded", BitStreamException.INVALID_STREAM);
    }

    egdec.dispose();
    return count;
  }

  /**
   * Builds the decoding tables used for efficient symbol lookup. The table maps prefixes of Huffman
   * codes to their corresponding symbol and code length.
   *
   * @param count The number of symbols in the alphabet.
   */
  private void buildDecodingTables(int count) {
    int prevEnd = 0;

    for (int i = 0; i < count; i++) {
      final int s = this.alphabet[i];
      final int len = this.sizes[s];
      final int width = 1 << (this.maxSymbolSize - len);
      final int begin = this.codes[s] * width;
      final int end = begin + width;

      if ((begin < prevEnd) || (end > this.table.length)) {
        throw new BitStreamException("Invalid bitstream: incorrect Huffman code",
            BitStreamException.INVALID_STREAM);
      }

      // Unused prefixes must consume a nonzero number of bits.
      if (begin > prevEnd)
        Arrays.fill(this.table, prevEnd, begin, (short) 7);

      Arrays.fill(this.table, begin, end, (short) ((len << 8) | s));
      prevEnd = end;
    }

    if (prevEnd < this.table.length)
      Arrays.fill(this.table, prevEnd, this.table.length, (short) 7);
  }

  /**
   * Decodes a block of data.
   * <p>
   * This method reads compressed data from the internal bitstream and decodes it into the provided
   * byte array. It handles different bitstream versions.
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

    if (this.order == 1)
      return decodeOrder1(block, blkptr, count);

    if (this.bsVersion < 6)
      return decodeV5(block, blkptr, count);

    return decodeV6(block, blkptr, count);
  }

  /**
   * Decodes a block of data using the Huffman V5 algorithm.
   * <p>
   * This method processes data in chunks, reading code lengths, rebuilding codes, and then decoding
   * the compressed data.
   * </p>
   *
   * @param block The byte array to decode into.
   * @param blkptr The starting position in the block.
   * @param count The number of bytes to decode.
   * @return The number of bytes decoded, or -1 if an error occurs.
   */
  private int decodeV5(byte[] block, int blkptr, int count) {
    int startChunk = blkptr;
    final int end = blkptr + count;

    while (startChunk < end) {
      final int endChunk = Math.min(startChunk + this.chunkSize, end);

      // For each chunk, read code lengths, rebuild codes, rebuild decoding table
      final int alphabetSize = this.readLengths();

      if (alphabetSize <= 0)
        return startChunk - blkptr;

      if (alphabetSize == 1) {
        // Shortcut for chunks with only one symbol
        for (int i = startChunk; i < endChunk; i++)
          block[i] = (byte) this.alphabet[0];

        startChunk = endChunk;
        continue;
      }

      this.buildDecodingTables(alphabetSize);

      // Read number of streams. Only 1 stream supported for now
      if (this.bitstream.readBits(2) != 0) {
        throw new BitStreamException(
            "Invalid bitstream: number streams not supported in this version",
            BitStreamException.INVALID_STREAM);
      }

      // Read chunk size
      final int szBits = EntropyUtils.readVarInt(this.bitstream);

      // A non-empty chunk with multiple symbols cannot have an empty
      // encoded payload. Reject malformed input instead of reporting a
      // successful decode while leaving the destination untouched.
      if (szBits <= 0)
        return -1;

      // Read compressed data from the bitstream
      if (szBits != 0) {
        final int sz = (szBits + 7) >>> 3;
        final int minLenBuf = Math.max(sz + (sz >> 3), 1024);

        if (this.buffer.length < minLenBuf)
          this.buffer = new byte[minLenBuf];

        this.bitstream.readBits(this.buffer, 0, szBits);
        long state = 0; // holds bits read from bitstream
        int bits = 0; // number of available bits in state
        int idx = 0;
        int n = startChunk;

        while (idx < sz - 8) {
          final int shift = (56 - bits) & -8;
          state = (state << shift)
              | (Memory.BigEndian.readLong64(this.buffer, idx) >>> (63 - shift) >>> 1); // handle
                                                                                        // shift
                                                                                        // = 0
          int bs = bits + shift - HuffmanCommon.MAX_SYMBOL_SIZE_V4;
          idx += (shift >>> 3);
          final int idx0 = (int) ((state >> bs) & TABLE_MASK_V4);
          final int val0 = this.table[idx0];
          bs -= (val0 >>> 8);
          final int idx1 = (int) ((state >> bs) & TABLE_MASK_V4);
          final int val1 = this.table[idx1];
          bs -= (val1 >>> 8);
          final int idx2 = (int) ((state >> bs) & TABLE_MASK_V4);
          final int val2 = this.table[idx2];
          bs -= (val2 >>> 8);
          final int idx3 = (int) ((state >> bs) & TABLE_MASK_V4);
          final int val3 = this.table[idx3];
          bs -= (val3 >>> 8);
          block[n + 0] = (byte) val0;
          block[n + 1] = (byte) val1;
          block[n + 2] = (byte) val2;
          block[n + 3] = (byte) val3;
          n += 4;
          bits = bs + HuffmanCommon.MAX_SYMBOL_SIZE_V4;
        }

        while (n < endChunk) {
          while ((bits < HuffmanCommon.MAX_SYMBOL_SIZE_V4) && (idx < sz)) {
            state = (state << 8) | (this.buffer[idx] & 0xFF);
            idx++;

            // 'bits' may overshoot when idx == sz due to padding state bits
            // It is necessary to compute proper table indexes
            // and has no consequences (except bits != 0 at the end of chunk)
            bits += 8;
          }

          short val;
          int iidx;

          if (bits >= HuffmanCommon.MAX_SYMBOL_SIZE_V4)
            iidx = (int) ((state >> (bits - HuffmanCommon.MAX_SYMBOL_SIZE_V4)) & TABLE_MASK_V4);
          else
            iidx = (int) ((state << (HuffmanCommon.MAX_SYMBOL_SIZE_V4 - bits)) & TABLE_MASK_V4);

          val = this.table[iidx];
          bits -= (val >>> 8);
          block[n++] = (byte) val;
        }

        if (((idx << 3) - bits) != szBits)
          return -1;
      }

      startChunk = endChunk;
    }

    return count;
  }

  /**
   * Decodes a block of data using the Huffman V6 algorithm.
   * <p>
   * This method processes data in chunks, reading code lengths, rebuilding codes, and then decoding
   * the compressed data using a parallel approach for larger chunks.
   * </p>
   *
   * @param block The byte array to decode into.
   * @param blkptr The starting position in the block.
   * @param count The number of bytes to decode.
   * @return The number of bytes decoded, or -1 if an error occurs.
   */
  private int decodeV6(byte[] block, int blkptr, int count) {
    int startChunk = blkptr;
    final int end = blkptr + count;

    while (startChunk < end) {
      final int sizeChunk = Math.min(this.chunkSize, end - startChunk);
      final int endChunk = startChunk + sizeChunk;

      if (sizeChunk < 32) {
        // Special case for small chunks
        this.bitstream.readBits(block, startChunk, 8 * sizeChunk);
      } else {
        // For each chunk, read code lengths, rebuild codes, rebuild decoding table
        final int alphabetSize = this.readLengths();

        if (alphabetSize <= 0)
          return startChunk - blkptr;

        if (alphabetSize == 1) {
          // Shortcut for chunks with only one symbol
          for (int i = startChunk; i < endChunk; i++)
            block[i] = (byte) this.alphabet[0];
        } else {
          this.buildDecodingTables(alphabetSize);

          if (decodeChunk(block, startChunk, endChunk - startChunk) == false)
            return startChunk - blkptr;
        }
      }

      startChunk = endChunk;
    }

    return count;
  }

  /**
   * Decodes a chunk of data using a parallel approach.
   * <p>
   * This method is optimized for larger chunks (count >= 32) and processes four parallel streams of
   * compressed data.
   * </p>
   *
   * @param block The byte array to decode into.
   * @param blkptr The starting position in the block.
   * @param count The number of bytes to decode in this chunk.
   * @return {@code true} if the chunk was decoded successfully, {@code false} otherwise.
   */
  public boolean decodeChunk(byte[] block, int blkptr, int count) {
    // Read fragment sizes
    final int szBits0 = EntropyUtils.readVarInt(this.bitstream);
    final int szBits1 = EntropyUtils.readVarInt(this.bitstream);
    final int szBits2 = EntropyUtils.readVarInt(this.bitstream);
    final int szBits3 = EntropyUtils.readVarInt(this.bitstream);

    final int szFrag = count >>> 2;
    final int maxBits = szFrag * HuffmanCommon.MAX_SYMBOL_SIZE_V4;

    if ((szBits0 < szFrag) || (szBits1 < szFrag) || (szBits2 < szFrag) || (szBits3 < szFrag)
        || (szBits0 > maxBits) || (szBits1 > maxBits) || (szBits2 > maxBits) || (szBits3 > maxBits))
      return false;

    final int stride = ((maxBits + 7) >>> 3) + FRAGMENT_GUARD_BYTES;

    if (this.buffer.length < 4 * stride)
      this.buffer = new byte[4 * stride];

    final int base0 = 0;
    final int base1 = stride;
    final int base2 = 2 * stride;
    final int base3 = 3 * stride;
    this.readFragment(base0, szBits0);
    this.readFragment(base1, szBits1);
    this.readFragment(base2, szBits2);
    this.readFragment(base3, szBits3);

    final byte[] buffer = this.buffer;
    final short[] table = this.table;
    final int dst0 = blkptr;
    final int dst1 = blkptr + szFrag;
    final int dst2 = blkptr + 2 * szFrag;
    final int dst3 = blkptr + 3 * szFrag;
    int bitPos0 = 0, bitPos1 = 0, bitPos2 = 0, bitPos3 = 0;
    int n = 0;

    // Load an MSB-aligned window per fragment. At least 57 bits fit in each window.
    while (n <= szFrag - 4) {
      long state0 = Memory.BigEndian.readLong64(buffer, base0 + (bitPos0 >>> 3))
          << (bitPos0 & 7);
      long state1 = Memory.BigEndian.readLong64(buffer, base1 + (bitPos1 >>> 3))
          << (bitPos1 & 7);
      long state2 = Memory.BigEndian.readLong64(buffer, base2 + (bitPos2 >>> 3))
          << (bitPos2 & 7);
      long state3 = Memory.BigEndian.readLong64(buffer, base3 + (bitPos3 >>> 3))
          << (bitPos3 & 7);

      final int v00 = table[(int) (state0 >>> LOOKUP_SHIFT)];
      final int v10 = table[(int) (state1 >>> LOOKUP_SHIFT)];
      final int v20 = table[(int) (state2 >>> LOOKUP_SHIFT)];
      final int v30 = table[(int) (state3 >>> LOOKUP_SHIFT)];
      state0 <<= v00 >>> 8;
      state1 <<= v10 >>> 8;
      state2 <<= v20 >>> 8;
      state3 <<= v30 >>> 8;

      final int v01 = table[(int) (state0 >>> LOOKUP_SHIFT)];
      final int v11 = table[(int) (state1 >>> LOOKUP_SHIFT)];
      final int v21 = table[(int) (state2 >>> LOOKUP_SHIFT)];
      final int v31 = table[(int) (state3 >>> LOOKUP_SHIFT)];
      state0 <<= v01 >>> 8;
      state1 <<= v11 >>> 8;
      state2 <<= v21 >>> 8;
      state3 <<= v31 >>> 8;

      final int v02 = table[(int) (state0 >>> LOOKUP_SHIFT)];
      final int v12 = table[(int) (state1 >>> LOOKUP_SHIFT)];
      final int v22 = table[(int) (state2 >>> LOOKUP_SHIFT)];
      final int v32 = table[(int) (state3 >>> LOOKUP_SHIFT)];
      state0 <<= v02 >>> 8;
      state1 <<= v12 >>> 8;
      state2 <<= v22 >>> 8;
      state3 <<= v32 >>> 8;

      final int v03 = table[(int) (state0 >>> LOOKUP_SHIFT)];
      final int v13 = table[(int) (state1 >>> LOOKUP_SHIFT)];
      final int v23 = table[(int) (state2 >>> LOOKUP_SHIFT)];
      final int v33 = table[(int) (state3 >>> LOOKUP_SHIFT)];

      Memory.LittleEndian.writeInt32(block, dst0 + n, (v00 & 0xFF)
          | ((v01 & 0xFF) << 8) | ((v02 & 0xFF) << 16) | (v03 << 24));
      bitPos0 += (v00 >>> 8) + (v01 >>> 8) + (v02 >>> 8) + (v03 >>> 8);
      Memory.LittleEndian.writeInt32(block, dst1 + n, (v10 & 0xFF)
          | ((v11 & 0xFF) << 8) | ((v12 & 0xFF) << 16) | (v13 << 24));
      bitPos1 += (v10 >>> 8) + (v11 >>> 8) + (v12 >>> 8) + (v13 >>> 8);
      Memory.LittleEndian.writeInt32(block, dst2 + n, (v20 & 0xFF)
          | ((v21 & 0xFF) << 8) | ((v22 & 0xFF) << 16) | (v23 << 24));
      bitPos2 += (v20 >>> 8) + (v21 >>> 8) + (v22 >>> 8) + (v23 >>> 8);
      Memory.LittleEndian.writeInt32(block, dst3 + n, (v30 & 0xFF)
          | ((v31 & 0xFF) << 8) | ((v32 & 0xFF) << 16) | (v33 << 24));
      bitPos3 += (v30 >>> 8) + (v31 >>> 8) + (v32 >>> 8) + (v33 >>> 8);
      n += 4;
    }

    if (n < szFrag) {
      long state0 = Memory.BigEndian.readLong64(buffer, base0 + (bitPos0 >>> 3))
          << (bitPos0 & 7);
      long state1 = Memory.BigEndian.readLong64(buffer, base1 + (bitPos1 >>> 3))
          << (bitPos1 & 7);
      long state2 = Memory.BigEndian.readLong64(buffer, base2 + (bitPos2 >>> 3))
          << (bitPos2 & 7);
      long state3 = Memory.BigEndian.readLong64(buffer, base3 + (bitPos3 >>> 3))
          << (bitPos3 & 7);

      while (n < szFrag) {
        final int v0 = table[(int) (state0 >>> LOOKUP_SHIFT)];
        final int len0 = v0 >>> 8;
        final int v1 = table[(int) (state1 >>> LOOKUP_SHIFT)];
        final int len1 = v1 >>> 8;
        final int v2 = table[(int) (state2 >>> LOOKUP_SHIFT)];
        final int len2 = v2 >>> 8;
        final int v3 = table[(int) (state3 >>> LOOKUP_SHIFT)];
        final int len3 = v3 >>> 8;

        state0 <<= len0;
        bitPos0 += len0;
        block[dst0 + n] = (byte) v0;
        state1 <<= len1;
        bitPos1 += len1;
        block[dst1 + n] = (byte) v1;
        state2 <<= len2;
        bitPos2 += len2;
        block[dst2 + n] = (byte) v2;
        state3 <<= len3;
        bitPos3 += len3;
        block[dst3 + n] = (byte) v3;
        n++;
      }
    }

    // Process any remaining bytes at the end of the whole chunk
    final int count4 = 4 * szFrag;

    for (int i = count4; i < count; i++)
      block[blkptr + i] = (byte) this.bitstream.readBits(8);

    return (bitPos0 == szBits0) && (bitPos1 == szBits1)
        && (bitPos2 == szBits2) && (bitPos3 == szBits3);
  }

  private void readFragment(int base, int bits) {
    this.bitstream.readBits(this.buffer, base, bits);
    final int end = base + ((bits + 7) >>> 3);
    Arrays.fill(this.buffer, end, end + FRAGMENT_GUARD_BYTES, (byte) 0);
  }

  // Decode four independent fragments, each with a previous-byte Huffman model.
  private int decodeOrder1(byte[] block, int blkptr, int count) {
    if (this.tablesOrder1 == null)
      this.tablesOrder1 = new short[256 * (1 << 12)];

    final short[] tables = this.tablesOrder1;
    int startChunk = blkptr;
    final int end = blkptr + count;

    while (startChunk < end) {
      final int sizeChunk = Math.min(this.chunkSize, end - startChunk);

      if (sizeChunk < 32) {
        this.bitstream.readBits(block, startChunk, 8 * sizeChunk);
        startChunk += sizeChunk;
        continue;
      }

      for (int ctx = 0; ctx < 256; ctx++) {
        final int alphabetSize = this.readLengths();
        final int base = ctx << 12;

        if (alphabetSize == 0) {
          if (this.tablesOrder1[base] != 0)
            Arrays.fill(this.tablesOrder1, base, base + (1 << 12), (short) 0);

          continue;
        }

        int prevEnd = base;

        for (int i = 0; i < alphabetSize; i++) {
          final int sym = this.alphabet[i];
          final int len = this.sizes[sym];
          final int width = 1 << (12 - len);
          final int begin = base + this.codes[sym] * width;
          final int limit = begin + width;

          if ((begin < prevEnd) || (limit > base + (1 << 12)))
            return -1;

          if (begin > prevEnd)
            Arrays.fill(this.tablesOrder1, prevEnd, begin, (short) 0);

          Arrays.fill(this.tablesOrder1, begin, limit, (short) ((sym << 8) | len));
          prevEnd = limit;
        }

        if (prevEnd < base + (1 << 12))
          Arrays.fill(this.tablesOrder1, prevEnd, base + (1 << 12), (short) 0);
      }

      final int fragSize = sizeChunk >>> 2;
      final int[] nbBits = new int[4];

      for (int j = 0; j < 4; j++) {
        final int bits = EntropyUtils.readVarInt(this.bitstream);

        if ((bits < fragSize) || (bits > fragSize * 12))
          return -1;

        nbBits[j] = bits;
      }

      final int stride = ((fragSize * 12 + 7) >>> 3) + FRAGMENT_GUARD_BYTES;

      if (this.buffer.length < 4 * stride)
        this.buffer = new byte[4 * stride];

      final int base0 = 0;
      final int base1 = stride;
      final int base2 = 2 * stride;
      final int base3 = 3 * stride;
      this.readFragment(base0, nbBits[0]);
      this.readFragment(base1, nbBits[1]);
      this.readFragment(base2, nbBits[2]);
      this.readFragment(base3, nbBits[3]);

      final byte[] buffer = this.buffer;
      final int dst0 = startChunk;
      final int dst1 = startChunk + fragSize;
      final int dst2 = startChunk + 2 * fragSize;
      final int dst3 = startChunk + 3 * fragSize;
      int bitPos0 = 0, bitPos1 = 0, bitPos2 = 0, bitPos3 = 0;
      int prev0 = 0, prev1 = 0, prev2 = 0, prev3 = 0;
      int invalid = 0;
      int n = 0;

      // Load an MSB-aligned window per fragment. At least 57 bits fit in each window.
      while (n <= fragSize - 4) {
        long state0 = Memory.BigEndian.readLong64(buffer, base0 + (bitPos0 >>> 3))
            << (bitPos0 & 7);
        long state1 = Memory.BigEndian.readLong64(buffer, base1 + (bitPos1 >>> 3))
            << (bitPos1 & 7);
        long state2 = Memory.BigEndian.readLong64(buffer, base2 + (bitPos2 >>> 3))
            << (bitPos2 & 7);
        long state3 = Memory.BigEndian.readLong64(buffer, base3 + (bitPos3 >>> 3))
            << (bitPos3 & 7);

        final int v00 = tables[(prev0 << 12) | (int) (state0 >>> LOOKUP_SHIFT)] & 0xFFFF;
        final int v10 = tables[(prev1 << 12) | (int) (state1 >>> LOOKUP_SHIFT)] & 0xFFFF;
        final int v20 = tables[(prev2 << 12) | (int) (state2 >>> LOOKUP_SHIFT)] & 0xFFFF;
        final int v30 = tables[(prev3 << 12) | (int) (state3 >>> LOOKUP_SHIFT)] & 0xFFFF;
        final int len00 = v00 & 0xFF;
        final int len10 = v10 & 0xFF;
        final int len20 = v20 & 0xFF;
        final int len30 = v30 & 0xFF;
        invalid |= (len00 - 1) | (len10 - 1) | (len20 - 1) | (len30 - 1);
        state0 <<= len00;
        state1 <<= len10;
        state2 <<= len20;
        state3 <<= len30;
        prev0 = v00 >>> 8;
        block[dst0 + n + 0] = (byte) prev0;
        prev1 = v10 >>> 8;
        block[dst1 + n + 0] = (byte) prev1;
        prev2 = v20 >>> 8;
        block[dst2 + n + 0] = (byte) prev2;
        prev3 = v30 >>> 8;
        block[dst3 + n + 0] = (byte) prev3;

        final int v01 = tables[(prev0 << 12) | (int) (state0 >>> LOOKUP_SHIFT)] & 0xFFFF;
        final int v11 = tables[(prev1 << 12) | (int) (state1 >>> LOOKUP_SHIFT)] & 0xFFFF;
        final int v21 = tables[(prev2 << 12) | (int) (state2 >>> LOOKUP_SHIFT)] & 0xFFFF;
        final int v31 = tables[(prev3 << 12) | (int) (state3 >>> LOOKUP_SHIFT)] & 0xFFFF;
        final int len01 = v01 & 0xFF;
        final int len11 = v11 & 0xFF;
        final int len21 = v21 & 0xFF;
        final int len31 = v31 & 0xFF;
        invalid |= (len01 - 1) | (len11 - 1) | (len21 - 1) | (len31 - 1);
        state0 <<= len01;
        state1 <<= len11;
        state2 <<= len21;
        state3 <<= len31;
        prev0 = v01 >>> 8;
        block[dst0 + n + 1] = (byte) prev0;
        prev1 = v11 >>> 8;
        block[dst1 + n + 1] = (byte) prev1;
        prev2 = v21 >>> 8;
        block[dst2 + n + 1] = (byte) prev2;
        prev3 = v31 >>> 8;
        block[dst3 + n + 1] = (byte) prev3;

        final int v02 = tables[(prev0 << 12) | (int) (state0 >>> LOOKUP_SHIFT)] & 0xFFFF;
        final int v12 = tables[(prev1 << 12) | (int) (state1 >>> LOOKUP_SHIFT)] & 0xFFFF;
        final int v22 = tables[(prev2 << 12) | (int) (state2 >>> LOOKUP_SHIFT)] & 0xFFFF;
        final int v32 = tables[(prev3 << 12) | (int) (state3 >>> LOOKUP_SHIFT)] & 0xFFFF;
        final int len02 = v02 & 0xFF;
        final int len12 = v12 & 0xFF;
        final int len22 = v22 & 0xFF;
        final int len32 = v32 & 0xFF;
        invalid |= (len02 - 1) | (len12 - 1) | (len22 - 1) | (len32 - 1);
        state0 <<= len02;
        state1 <<= len12;
        state2 <<= len22;
        state3 <<= len32;
        prev0 = v02 >>> 8;
        block[dst0 + n + 2] = (byte) prev0;
        prev1 = v12 >>> 8;
        block[dst1 + n + 2] = (byte) prev1;
        prev2 = v22 >>> 8;
        block[dst2 + n + 2] = (byte) prev2;
        prev3 = v32 >>> 8;
        block[dst3 + n + 2] = (byte) prev3;

        final int v03 = tables[(prev0 << 12) | (int) (state0 >>> LOOKUP_SHIFT)] & 0xFFFF;
        final int v13 = tables[(prev1 << 12) | (int) (state1 >>> LOOKUP_SHIFT)] & 0xFFFF;
        final int v23 = tables[(prev2 << 12) | (int) (state2 >>> LOOKUP_SHIFT)] & 0xFFFF;
        final int v33 = tables[(prev3 << 12) | (int) (state3 >>> LOOKUP_SHIFT)] & 0xFFFF;
        final int len03 = v03 & 0xFF;
        final int len13 = v13 & 0xFF;
        final int len23 = v23 & 0xFF;
        final int len33 = v33 & 0xFF;
        invalid |= (len03 - 1) | (len13 - 1) | (len23 - 1) | (len33 - 1);
        prev0 = v03 >>> 8;
        block[dst0 + n + 3] = (byte) prev0;
        prev1 = v13 >>> 8;
        block[dst1 + n + 3] = (byte) prev1;
        prev2 = v23 >>> 8;
        block[dst2 + n + 3] = (byte) prev2;
        prev3 = v33 >>> 8;
        block[dst3 + n + 3] = (byte) prev3;

        bitPos0 += len00 + len01 + len02 + len03;
        bitPos1 += len10 + len11 + len12 + len13;
        bitPos2 += len20 + len21 + len22 + len23;
        bitPos3 += len30 + len31 + len32 + len33;
        n += 4;
      }

      if (invalid < 0)
        return -1;

      if (n < fragSize) {
        long state0 = Memory.BigEndian.readLong64(buffer, base0 + (bitPos0 >>> 3))
            << (bitPos0 & 7);
        long state1 = Memory.BigEndian.readLong64(buffer, base1 + (bitPos1 >>> 3))
            << (bitPos1 & 7);
        long state2 = Memory.BigEndian.readLong64(buffer, base2 + (bitPos2 >>> 3))
            << (bitPos2 & 7);
        long state3 = Memory.BigEndian.readLong64(buffer, base3 + (bitPos3 >>> 3))
            << (bitPos3 & 7);

        while (n < fragSize) {
          final int v0 = tables[(prev0 << 12) | (int) (state0 >>> LOOKUP_SHIFT)] & 0xFFFF;
          final int len0 = v0 & 0xFF;
          final int v1 = tables[(prev1 << 12) | (int) (state1 >>> LOOKUP_SHIFT)] & 0xFFFF;
          final int len1 = v1 & 0xFF;
          final int v2 = tables[(prev2 << 12) | (int) (state2 >>> LOOKUP_SHIFT)] & 0xFFFF;
          final int len2 = v2 & 0xFF;
          final int v3 = tables[(prev3 << 12) | (int) (state3 >>> LOOKUP_SHIFT)] & 0xFFFF;
          final int len3 = v3 & 0xFF;

          if ((len0 == 0) || (len1 == 0) || (len2 == 0) || (len3 == 0))
            return -1;

          state0 <<= len0;
          bitPos0 += len0;
          prev0 = v0 >>> 8;
          block[dst0 + n] = (byte) prev0;
          state1 <<= len1;
          bitPos1 += len1;
          prev1 = v1 >>> 8;
          block[dst1 + n] = (byte) prev1;
          state2 <<= len2;
          bitPos2 += len2;
          prev2 = v2 >>> 8;
          block[dst2 + n] = (byte) prev2;
          state3 <<= len3;
          bitPos3 += len3;
          prev3 = v3 >>> 8;
          block[dst3 + n] = (byte) prev3;
          n++;
        }
      }

      if ((bitPos0 != nbBits[0]) || (bitPos1 != nbBits[1])
          || (bitPos2 != nbBits[2]) || (bitPos3 != nbBits[3]))
        return -1;

      this.bitstream.readBits(block, startChunk + 4 * fragSize,
          8 * (sizeChunk - (4 * fragSize)));
      startChunk += sizeChunk;
    }

    return count;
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
