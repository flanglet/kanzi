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

package io.github.flanglet.kanzi.io;

import java.io.ByteArrayInputStream;
import io.github.flanglet.kanzi.transform.TransformFactory;
import io.github.flanglet.kanzi.Error;
import io.github.flanglet.kanzi.Event;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import io.github.flanglet.kanzi.BitStreamException;
import io.github.flanglet.kanzi.EntropyDecoder;
import io.github.flanglet.kanzi.Global;
import io.github.flanglet.kanzi.SliceByteArray;
import io.github.flanglet.kanzi.InputBitStream;
import io.github.flanglet.kanzi.bitstream.DefaultInputBitStream;
import io.github.flanglet.kanzi.entropy.EntropyCodecFactory;
import io.github.flanglet.kanzi.transform.Sequence;
import io.github.flanglet.kanzi.util.hash.XXHash32;
import io.github.flanglet.kanzi.util.hash.XXHash64;
import io.github.flanglet.kanzi.Listener;

/**
 * Implementation of a {@link java.io.InputStream} that decompresses a stream compressed using the
 * {@link CompressedOutputStream}. This class reads and decompresses data using a custom compression
 * algorithm. It supports parallel processing, block-based reading, and uses listeners for status
 * updates.
 *
 * The decompression is done in blocks and uses a custom input bitstream that allows efficient
 * bit-level reading.
 *
 * <p>
 * Internal block decompression may use multiple concurrent tasks, but instances of this class are
 * not thread-safe. Calls to the public stream and listener methods require external synchronization
 * when made from multiple threads. The compression format is identified by a unique bitstream type
 * ("KANZ") and supports multiple versions and transformations.
 * </p>
 *
 * @see CompressedOutputStream
 * @see InputStream
 */
public class CompressedInputStream extends InputStream {
  /**
   * The unique identifier for the compressed bitstream format ("KANZ").
   */
  private static final int BITSTREAM_TYPE = 0x4B414E5A; // "KANZ"

  /**
   * The version of the bitstream format used for decompression.
   */
  private static final int BITSTREAM_FORMAT_VERSION = 8;

  /**
   * Default buffer size used for reading compressed data.
   */
  private static final int DEFAULT_BUFFER_SIZE = 256 * 1024;

  /**
   * Extra buffer size allocated for processing data.
   */
  private static final int EXTRA_BUFFER_SIZE = 512;

  /**
   * Mask used to identify copy blocks in the decompression process.
   */
  private static final int COPY_BLOCK_MASK = 0x80;

  /**
   * Mask used to identify transforms applied during compression.
   */
  private static final int TRANSFORMS_MASK = 0x10;

  /**
   * Minimum block size for a decompression block.
   */
  private static final int MIN_BITSTREAM_BLOCK_SIZE = 1024;

  /**
   * Maximum block size for a decompression block.
   */
  private static final int MAX_BITSTREAM_BLOCK_SIZE = 1024 * 1024 * 1024;

  /**
   * Version introducing transformed copy blocks.
   */
  private static final int TRANSFORMED_COPY_VERSION = 7;

  /**
   * An empty byte array.
   */
  private static final byte[] EMPTY_BYTE_ARRAY = new byte[0];

  /**
   * Identifier for tasks that should be cancelled.
   */
  private static final int CANCEL_TASKS_ID = -1;

  /**
   * Maximum concurrency level for decompression tasks.
   */
  private static final int MAX_CONCURRENCY = 64;

  private static int mix32_v6(int checksum, int hash, int value) {
    return checksum ^ (hash * ~value);
  }

  private static int mix32_v7(int checksum, int hash, int value) {
    checksum ^= hash * ~value;
    checksum = Integer.rotateLeft(checksum, 13);
    return checksum * 5 + 0x52DCE729;
  }

  /**
   * Maximum block ID used during the decompression process.
   */
  private static final int MAX_BLOCK_ID = Integer.MAX_VALUE;

  // Instance variables

  /**
   * Size of the current block being processed.
   */
  private int blockSize;

  /**
   * Index of the current read buffer.
   */
  private int bufferId;

  /**
   * Maximum index of read buffers.
   */
  private int maxBufferId;

  /**
   * Number of input blocks to process.
   */
  private int nbInputBlocks;

  /**
   * Number of decompression jobs currently being processed.
   */
  private int jobs;

  /**
   * Threshold value for buffer allocation.
   */
  private int bufferThreshold;

  /**
   * Number of available (decoded, but not consumed) bytes.
   */
  private long available;

  /**
   * XXHash32 hasher used for checksum computation (32-bit).
   */
  private XXHash32 hasher32;

  /**
   * XXHash64 hasher used for checksum computation (64-bit).
   */
  private XXHash64 hasher64;

  /**
   * Buffers used for input and output per block.
   */
  private final SliceByteArray[] buffers;

  /**
   * Entropy type used for decompression.
   */
  private int entropyType;

  /**
   * Transformation type applied to the compressed data.
   */
  private long transformType;

  /**
   * The total size of the decompressed output.
   */
  private long outputSize;

  /**
   * The input bitstream that is used to read the compressed data.
   */
  private final InputBitStream ibs;

  /**
   * Indicates whether the stream has been initialized.
   */
  private final AtomicBoolean initialized;

  /**
   * Indicates whether the stream has been closed.
   */
  private final AtomicBoolean closed;

  /**
   * The current block ID during decompression.
   */
  private final AtomicInteger blockId;

  /**
   * Executor service used to manage parallel decompression tasks.
   */
  private final ExecutorService pool;

  /**
   * Listeners registered to receive updates during decompression.
   */
  private final List<Listener> listeners;

  /**
   * Context map containing additional configuration options for the decompression.
   */
  private final Map<String, Object> ctx;

  /**
   * Flag indicating whether the stream operates in a headless (non-GUI) mode.
   */
  private final boolean headless;

  /**
   * Creates a new {@link CompressedInputStream} from the specified input stream and context map.
   * Uses the default buffer size for reading data.
   *
   * @param is The input stream to read compressed data from.
   * @param ctx A map containing additional context information for decompression.
   */
  public CompressedInputStream(InputStream is, Map<String, Object> ctx) {
    this(new DefaultInputBitStream(is, DEFAULT_BUFFER_SIZE), ctx);
  }

  /**
   * Creates a new {@link CompressedInputStream} from the specified custom input bitstream and
   * context map.
   *
   * @param ibs The input bitstream to read compressed data from.
   * @param ctx A map containing additional context information for decompression.
   */
  public CompressedInputStream(InputBitStream ibs, Map<String, Object> ctx) {
    if (ibs == null)
      throw new NullPointerException("Invalid null input bitstream parameter");

    if (ctx == null)
      throw new NullPointerException("Invalid null context parameter");

    final int tasks = (Integer) ctx.getOrDefault("jobs", 1);

    if ((tasks <= 0) || (tasks > MAX_CONCURRENCY))
      throw new IllegalArgumentException(
          "The number of jobs must be in [1.." + MAX_CONCURRENCY + "]");

    ExecutorService threadPool = (ExecutorService) ctx.get("pool");

    if ((tasks > 1) && (threadPool == null))
      throw new IllegalArgumentException(
          "The thread pool cannot be null when the number of jobs is " + tasks);

    this.ibs = ibs;
    this.jobs = tasks;
    this.pool = threadPool;
    this.buffers = new SliceByteArray[2 * this.jobs];
    this.closed = new AtomicBoolean(false);
    this.initialized = new AtomicBoolean(false);

    for (int i = 0; i < this.buffers.length; i++)
      this.buffers[i] = new SliceByteArray(EMPTY_BYTE_ARRAY, 0);

    this.blockId = new AtomicInteger(0);
    this.listeners = new ArrayList<>(10);
    this.ctx = ctx;
    this.blockSize = 0;
    this.outputSize = -1;
    this.nbInputBlocks = 0;
    this.bufferThreshold = 0;
    this.entropyType = EntropyCodecFactory.NONE_TYPE;
    this.transformType = TransformFactory.NONE_TYPE;
    this.headless = (Boolean) ctx.getOrDefault("headerless", false);

    if (this.headless == true) {
      // Validation of required values
      int bsVersion = (Integer) ctx.getOrDefault("bsVersion", BITSTREAM_FORMAT_VERSION);

      if (bsVersion != BITSTREAM_FORMAT_VERSION)
        throw new IllegalArgumentException("Invalid or missing bitstream version, "
            + "cannot read this version of the stream: " + bsVersion);

      this.ctx.put("bsVersion", BITSTREAM_FORMAT_VERSION);
      String entropy = (String) ctx.getOrDefault("entropy", "");
      this.entropyType = EntropyCodecFactory.getType(entropy); // throws on error

      String transform = (String) ctx.getOrDefault("transform", "");
      this.transformType = new TransformFactory().getType(transform); // throws on error

      this.blockSize = (Integer) ctx.getOrDefault("blockSize", 0);

      if ((this.blockSize < MIN_BITSTREAM_BLOCK_SIZE)
          || (this.blockSize > MAX_BITSTREAM_BLOCK_SIZE))
        throw new IllegalArgumentException("Invalid or missing block size: " + this.blockSize);

      this.bufferThreshold = this.blockSize;
      int checksum = (Integer) ctx.getOrDefault("checksum", 0);

      if (checksum == 32) {
        this.hasher32 = new XXHash32(BITSTREAM_TYPE);
        this.hasher64 = null;
      } else if (checksum == 64) {
        this.hasher32 = null;
        this.hasher64 = new XXHash64(BITSTREAM_TYPE);
      } else {
        this.hasher32 = null;
        this.hasher64 = null;
      }

      long oSize = (Long) ctx.getOrDefault("outputSize", 0L);

      if (oSize != 0) {
        this.outputSize = ((oSize < 0) || (oSize >= (1L << 48))) ? 0 : oSize;
        long nbBlocks = (this.outputSize + this.blockSize - 1) / this.blockSize;
        this.nbInputBlocks = (int) Math.min(nbBlocks, MAX_CONCURRENCY - 1);
      }
    }
  }

  /**
   * Reads and processes the header of the compressed bitstream, initializing necessary internal
   * states.
   *
   * @throws IOException If an I/O error occurs during header reading.
   */
  protected void readHeader() throws IOException {
    if ((this.headless == true) || (this.initialized.getAndSet(true) == true))
      return;

    // Read stream type
    final int type = (int) this.ibs.readBits(32);

    // Sanity check
    if (type != BITSTREAM_TYPE)
      throw new KanziIOException("Invalid stream type", Error.ERR_INVALID_FILE);

    // Read stream version
    final int bsVersion = (int) this.ibs.readBits(4);

    // Sanity check
    if (bsVersion > BITSTREAM_FORMAT_VERSION)
      throw new KanziIOException(
          "Invalid bitstream, cannot read this version of the stream: " + bsVersion,
          Error.ERR_STREAM_VERSION);

    this.ctx.put("bsVersion", bsVersion);
    int chkSize = 0;

    // Read block checksum
    if (bsVersion >= 6) {
      chkSize = (int) this.ibs.readBits(2);

      if (chkSize == 1)
        this.hasher32 = new XXHash32(BITSTREAM_TYPE);
      else if (chkSize == 2)
        this.hasher64 = new XXHash64(BITSTREAM_TYPE);
      else if (chkSize == 3)
        throw new KanziIOException("Invalid bitstream, incorrect block checksum size: " + chkSize,
            Error.ERR_INVALID_FILE);
    } else {
      if (this.ibs.readBit() == 1)
        this.hasher32 = new XXHash32(BITSTREAM_TYPE);
    }

    // Read entropy codec
    try {
      this.entropyType = (int) this.ibs.readBits(5);
      this.ctx.put("entropy", EntropyCodecFactory.getName(this.entropyType));
    } catch (IllegalArgumentException e) {
      throw new KanziIOException(
          "Invalid bitstream, unknown entropy codec type: " + this.entropyType,
          Error.ERR_INVALID_CODEC);
    }

    try {
      // Read transforms: 8*6 bits
      this.transformType = this.ibs.readBits(48);
      this.ctx.put("transform", new TransformFactory().getName(this.transformType));
    } catch (IllegalArgumentException e) {
      throw new KanziIOException("Invalid bitstream, unknown transform type: " + this.transformType,
          Error.ERR_INVALID_CODEC);
    }

    // Read block size
    this.blockSize = (int) this.ibs.readBits(28) << 4;

    if ((this.blockSize < MIN_BITSTREAM_BLOCK_SIZE) || (this.blockSize > MAX_BITSTREAM_BLOCK_SIZE))
      throw new KanziIOException("Invalid bitstream, incorrect block size: " + this.blockSize,
          Error.ERR_BLOCK_SIZE);

    this.ctx.put("blockSize", this.blockSize);
    this.bufferThreshold = this.blockSize;
    int szMask = 0;

    if (bsVersion >= 5) {
      // Read original size
      // 0 -> not provided, <2^16 -> 1, <2^32 -> 2, <2^48 -> 3
      szMask = (int) this.ibs.readBits(2);

      if (szMask != 0) {
        this.outputSize = this.ibs.readBits(16 * szMask);
        this.ctx.put("outputSize", this.outputSize);
        final long nbBlocks = (this.outputSize + this.blockSize - 1) / this.blockSize;
        this.nbInputBlocks = (int) Math.min(nbBlocks, MAX_CONCURRENCY - 1);
      }

      // Read and verify checksum
      int crcSize = 16;
      int seed = bsVersion;

      if (bsVersion >= 6) {
        // Padding
        this.ibs.readBits(15);
        crcSize = 24;
        seed = 0x01030507 * bsVersion;
      }

      final int cksum1 = (int) this.ibs.readBits(crcSize);
      final int HASH = 0x1E35A7BD;
      int cksum2 = HASH * seed;
      final boolean isV7 = (bsVersion >= 7);

      if (bsVersion >= 6)
        cksum2 = isV7 ? mix32_v7(cksum2, HASH, chkSize) : mix32_v6(cksum2, HASH, chkSize);

      cksum2 = isV7 ? mix32_v7(cksum2, HASH, this.entropyType)
          : mix32_v6(cksum2, HASH, this.entropyType);
      cksum2 = isV7 ? mix32_v7(cksum2, HASH, (int) (this.transformType >>> 32))
          : mix32_v6(cksum2, HASH, (int) (this.transformType >>> 32));
      cksum2 = isV7 ? mix32_v7(cksum2, HASH, (int) this.transformType)
          : mix32_v6(cksum2, HASH, (int) this.transformType);
      cksum2 =
          isV7 ? mix32_v7(cksum2, HASH, this.blockSize) : mix32_v6(cksum2, HASH, this.blockSize);

      if (szMask > 0) {
        cksum2 = isV7 ? mix32_v7(cksum2, HASH, (int) (this.outputSize >>> 32))
            : mix32_v6(cksum2, HASH, (int) (this.outputSize >>> 32));
        cksum2 = isV7 ? mix32_v7(cksum2, HASH, (int) this.outputSize)
            : mix32_v6(cksum2, HASH, (int) this.outputSize);
      }

      cksum2 = (cksum2 >>> 23) ^ (cksum2 >>> 3);

      if (cksum1 != (cksum2 & ((1 << crcSize) - 1)))
        throw new KanziIOException("Invalid bitstream, checksum mismatch", Error.ERR_CRC_CHECK);
    } else if (bsVersion >= 3) {
      final int nbBlocks = (int) this.ibs.readBits(6);
      this.nbInputBlocks = (nbBlocks == 0) ? 65536 : nbBlocks;

      // Read and verify checksum from bitstream version 3
      final int cksum1 = (int) this.ibs.readBits(4);
      final int HASH = 0x1E35A7BD;
      int cksum2 = HASH * bsVersion;
      cksum2 ^= (HASH * this.entropyType);
      cksum2 ^= (HASH * (int) (this.transformType >>> 32));
      cksum2 ^= (HASH * (int) this.transformType);
      cksum2 ^= (HASH * this.blockSize);
      cksum2 ^= (HASH * this.nbInputBlocks);
      cksum2 = (cksum2 >>> 23) ^ (cksum2 >>> 3);

      if (cksum1 != (cksum2 & 0x0F))
        throw new KanziIOException("Invalid bitstream, corrupted header", Error.ERR_CRC_CHECK);
    } else {
      // Header prior to version 3
      this.nbInputBlocks = (int) this.ibs.readBits(6);
      this.ibs.readBits(4); // reserved
    }

    if (this.listeners.isEmpty() == false) {
      Event.HeaderInfo headerInfo =
          new Event.HeaderInfo((String) this.ctx.getOrDefault("inputName", "unknown"), bsVersion,
              (chkSize == 1) ? 32 : (chkSize == 2) ? 64 : 0, this.blockSize,
              EntropyCodecFactory.getName(this.entropyType),
              new TransformFactory().getName(this.transformType), this.outputSize,
              (long) this.ctx.getOrDefault("fileSize", -1L));

      // Protect against future concurrent modification of the block listeners list
      Listener[] blockListeners = this.listeners.toArray(new Listener[this.listeners.size()]);
      Event evt = new Event(Event.Type.AFTER_HEADER_DECODING, 0, headerInfo, System.nanoTime());
      notifyListeners(blockListeners, evt);
    }
  }

  /**
   * Adds a listener to be notified of decompression progress and events.
   *
   * @param bl The listener to add.
   * @return {@code true} if the listener was added successfully, {@code false} otherwise.
   */
  public boolean addListener(Listener bl) {
    return (bl != null) ? this.listeners.add(bl) : false;
  }

  /**
   * Removes a listener that was previously added.
   *
   * @param bl The listener to remove.
   * @return {@code true} if the listener was removed successfully, {@code false} otherwise.
   */
  public boolean removeListener(Listener bl) {
    return (bl != null) ? this.listeners.remove(bl) : false;
  }

  /**
   * Reads the next byte of data from the input stream. The value byte is returned as an
   * <code>int</code> in the range <code>0</code> to <code>255</code>. If no byte is available
   * because the end of the stream has been reached, the value <code>-1</code> is returned. This
   * method blocks until input data is available, the end of the stream is detected, or an exception
   * is thrown.
   *
   * @return the next byte of data, or <code>-1</code> if the end of the stream is reached.
   * @exception IOException if an I/O error occurs.
   */
  @Override
  public int read() throws IOException {
    try {
      if (this.available == 0) {
        if (this.closed.get() == true)
          throw new KanziIOException("Stream closed", Error.ERR_READ_FILE);

        this.available = this.processBlock();

        if (this.available == 0) // Reached end of stream
          return -1;
      }

      int res = this.buffers[this.bufferId].array[this.buffers[this.bufferId].index++] & 0xFF;
      this.available--;

      // Is current read buffer empty ?
      if ((this.bufferId < this.maxBufferId)
          && (this.buffers[this.bufferId].index >= this.bufferThreshold))
        this.bufferId++;

      return res;
    } catch (KanziIOException e) {
      throw e;
    } catch (BitStreamException e) {
      throw new KanziIOException(e.getMessage(), e, Error.ERR_READ_FILE);
    } catch (Exception e) {
      throw new KanziIOException(e.getMessage(), e, Error.ERR_UNKNOWN);
    }
  }

  /**
   * Reads some number of bytes from the input stream and stores them into the buffer array
   * <code>array</code>. The number of bytes actually read is returned as an integer. This method
   * blocks until input data is available, end of file is detected, or an exception is thrown.
   *
   * <p>
   * If the length of <code>array</code> is zero, then no bytes are read and <code>0</code> is
   * returned; otherwise, there is an attempt to read at least one byte. If no byte is available
   * because the stream is at the end of the file, the value <code>-1</code> is returned; otherwise,
   * at least one byte is read and stored into <code>array</code>.
   *
   * <p>
   * The first byte read is stored into element <code>array[0]</code>, the next one into
   * <code>array[1]</code>, and so on. The number of bytes read is, at most, equal to the length of
   * <code>array</code>. Let <i>k</i> be the number of bytes actually read; these bytes will be
   * stored in elements <code>array[0]</code> through <code>array[</code><i>k</i><code>-1]</code>,
   * leaving elements <code>array[</code><i>k</i><code>]</code> through
   * <code>array[array.length-1]</code> unaffected.
   *
   * <p>
   * The <code>read(array)</code> method for class <code>InputStream</code> has the same effect as:
   * 
   * <pre>
   * <code> read(b, 0, array.length) </code>
   * </pre>
   *
   * @param data the buffer into which the data is read.
   * @return the total number of bytes read into the buffer, or <code>-1</code> if there is no more
   *         data because the end of the stream has been reached.
   * @exception IOException If the first byte cannot be read for any reason other than the end of
   *            the file, if the input stream has been closed, or if some other I/O error occurs.
   * @exception NullPointerException if <code>array</code> is <code>null</code>.
   * @see java.io.InputStream#read(byte[], int, int)
   */
  @Override
  public int read(byte[] data, int off, int len) throws IOException {
    if ((off < 0) || (len < 0) || (len + off > data.length))
      throw new IndexOutOfBoundsException();

    if (len == 0)
      return 0;

    int remaining = len;

    try {
      while (remaining > 0) {
        // Limit to number of available bytes in buffer
        final int lenChunk = (int) Math.min((long) remaining, Math.min(this.available,
            (long) (this.bufferThreshold - this.buffers[this.bufferId].index)));

        if (lenChunk > 0) {
          // Process a chunk of in-buffer data. No access to bitstream required
          System.arraycopy(this.buffers[this.bufferId].array, this.buffers[this.bufferId].index,
              data, off, lenChunk);
          this.buffers[this.bufferId].index += lenChunk;
          off += lenChunk;
          this.available -= lenChunk;
          remaining -= lenChunk;

          if ((this.bufferId < this.maxBufferId)
              && (this.buffers[this.bufferId].index >= this.bufferThreshold)) {
            if (this.bufferId + 1 >= this.jobs)
              break;

            this.bufferId++;
          }

          if (remaining == 0)
            break;
        }

        // Buffer empty, time to decode
        // Similar logic as in read() except EOF logic
        if (this.available == 0) {
          if (this.closed.get() == true)
            throw new KanziIOException("Stream closed", Error.ERR_READ_FILE);

          this.available = this.processBlock();

          if (this.available == 0)
            break;
        }

        int c2 = this.buffers[this.bufferId].array[this.buffers[this.bufferId].index++] & 0xFF;
        this.available--;

        // Is current read buffer empty ?
        if ((this.bufferId < this.maxBufferId)
            && (this.buffers[this.bufferId].index >= this.bufferThreshold))
          this.bufferId++;

        data[off++] = (byte) c2;
        remaining--;
      }

      return (remaining == len) ? -1 : len - remaining;
    } catch (KanziIOException e) {
      throw e;
    } catch (BitStreamException e) {
      throw new KanziIOException(e.getMessage(), e, Error.ERR_READ_FILE);
    } catch (Exception e) {
      throw new KanziIOException(e.getMessage(), e, Error.ERR_UNKNOWN);
    }
  }

  private boolean isFullBlockExpected(Status status) {
    if ((this.outputSize <= 0) || (status.skipped) || (status.blockId <= 0))
      return false;

    final int to = (int) this.ctx.getOrDefault("to", MAX_BLOCK_ID);

    if (status.blockId >= to)
      return false;

    return status.blockId <= this.outputSize / this.blockSize;
  }

  /**
   * Processes a single block of compressed data, decompressing it into the buffer.
   * 
   * @return The number of bytes successfully processed and decompressed from the block.
   * @throws IOException If an I/O error occurs during block processing.
   */
  private long processBlock() throws IOException {
    if (this.blockId.get() == CANCEL_TASKS_ID)
      return 0;

    this.readHeader();

    try {
      // Cap per-block decode buffer sizing to outputSize when known and smaller than
      // blockSize to avoid over-allocating on small streams.
      final int effBlockSize =
          ((this.outputSize > 0) && (this.outputSize < this.blockSize)) ? (int) this.outputSize
              : this.blockSize;

      // Add a padding area to manage any block with header or temporarily expanded
      final int blkSize =
          Math.max(effBlockSize + EXTRA_BUFFER_SIZE, effBlockSize + (effBlockSize >> 4));

      // Protect against future concurrent modification of the list of block listeners
      Listener[] blockListeners = this.listeners.toArray(new Listener[this.listeners.size()]);
      long decoded = 0;

      while (true) {
        final int firstBlockId = this.blockId.get();

        if (firstBlockId == CANCEL_TASKS_ID)
          break;

        List<Callable<Status>> tasks = new ArrayList<>(this.jobs);
        int nbTasks = this.jobs;
        int[] jobsPerTask;

        // Assign optimal number of tasks and jobs per task (if the number of blocks is
        // known)
        if (nbTasks > 1) {
          // Limit the number of jobs if there are fewer blocks that this.nbInputBlocks
          // It allows more jobs per task and reduces memory usage.
          if (this.nbInputBlocks > 0)
            nbTasks = Math.min(this.nbInputBlocks, nbTasks);

          jobsPerTask = Global.computeJobsPerTask(new int[nbTasks], this.jobs, nbTasks);
        } else {
          jobsPerTask = new int[] {this.jobs};
        }

        // Create as many tasks as empty buffers to decode
        for (int taskId = 0; taskId < nbTasks; taskId++) {
          Map<String, Object> map = new HashMap<>(this.ctx);
          map.put("jobs", jobsPerTask[taskId]);
          this.buffers[taskId].index = 0;
          this.buffers[this.jobs + taskId].index = 0;
          Callable<Status> task =
              new DecodingTask(this.buffers[taskId], this.buffers[this.jobs + taskId], blkSize,
                  this.transformType, this.entropyType, firstBlockId + taskId + 1, this.ibs,
                  this.hasher32, this.hasher64, this.blockId, blockListeners, map);
          tasks.add(task);
        }

        List<Status> results = new ArrayList<>(tasks.size());
        int skipped = 0;
        this.maxBufferId = nbTasks - 1;

        if (nbTasks == 1) {
          // Synchronous call
          Status status = tasks.get(0).call();
          results.add(status);

          if (status.skipped == true)
            skipped++;

          decoded += status.decoded;

          if (status.error != 0)
            throw new KanziIOException(status.msg, status.error);

          if (status.decoded > this.blockSize
              || (this.isFullBlockExpected(status) && status.decoded != this.blockSize)) {
            String msg = "Block " + status.blockId + " incorrectly decompressed";
            throw new KanziIOException(msg, Error.ERR_PROCESS_BLOCK);
          }
        } else {
          // Invoke the tasks concurrently and wait for the results
          for (Future<Status> result : this.pool.invokeAll(tasks)) {
            Status status = result.get();
            results.add(status);

            if (status.skipped == true)
              skipped++;

            decoded += status.decoded;

            if (status.error != 0)
              throw new KanziIOException(status.msg, status.error);

            if (status.decoded > this.blockSize
                || (this.isFullBlockExpected(status) && status.decoded != this.blockSize)) {
              String msg = "Block " + status.blockId + " incorrectly decompressed";
              throw new KanziIOException(msg, Error.ERR_PROCESS_BLOCK);
            }
          }
        }

        int n = 0;

        for (Status res : results) {
          if (res.skipped == false) {
            System.arraycopy(res.data, 0, this.buffers[n].array, 0, res.decoded);
            this.buffers[n].index = 0;
            n++;
          }

          if (blockListeners.length > 0) {
            Event.HashType hashType = Event.HashType.NO_HASH;

            if (this.hasher32 != null)
              hashType = Event.HashType.SIZE_32;
            else if (this.hasher64 != null)
              hashType = Event.HashType.SIZE_64;

            // Notify after transform ... in block order !
            Event evt = new Event(Event.Type.AFTER_TRANSFORM, res.blockId, res.decoded,
                res.checksum, hashType, res.completionTime);

            notifyListeners(blockListeners, evt);
          }
        }

        // Unless all blocks were skipped, exit the loop (usual case)
        if (skipped != results.size())
          break;
      }

      this.bufferId = 0;
      return decoded;
    } catch (KanziIOException e) {
      throw e;
    } catch (Exception e) {
      if (e instanceof InterruptedException)
        Thread.currentThread().interrupt();

      int errorCode = (e instanceof BitStreamException) ? ((BitStreamException) e).getErrorCode()
          : Error.ERR_UNKNOWN;
      throw new KanziIOException(e.getMessage(), e, errorCode);
    }
  }

  /**
   * Closes this input stream and releases any system resources associated with the stream.
   *
   * @exception IOException if an I/O error occurs.
   */
  @Override
  public void close() throws IOException {
    if (this.closed.getAndSet(true) == true)
      return;

    try {
      this.ibs.close();
    } catch (BitStreamException e) {
      throw new KanziIOException(e.getMessage(), e, e.getErrorCode());
    }

    // Release resources, force error on any subsequent write attempt
    this.available = 0;
    this.bufferThreshold = 0;

    for (int i = 0; i < this.buffers.length; i++)
      this.buffers[i] = new SliceByteArray(EMPTY_BYTE_ARRAY, 0);
  }

  /**
   * Returns the total number of bytes read so far from the compressed stream. The method calculates
   * the total number of bytes based on the number of bits read by the input bitstream, converting
   * it to bytes.
   * 
   * @return The total number of bytes read so far.
   */
  public long getRead() {
    return (this.ibs.read() + 7) >> 3; // Round up to the nearest byte
  }

  /**
   * Notifies all listeners of a given event. Each listener's {@link Listener#processEvent(Event)}
   * method is called with the provided event. Any exceptions thrown by the listeners are caught and
   * ignored to prevent failure of the notification process.
   * 
   * @param listeners An array of listeners to notify.
   * @param evt The event to pass to each listener.
   */
  static void notifyListeners(Listener[] listeners, Event evt) {
    for (Listener bl : listeners) {
      try {
        bl.processEvent(evt);
      } catch (Exception e) {
        // Ignore exceptions in block listeners
      }
    }
  }

  /**
   * A task that decodes a single block of compressed data. This class allows parallel processing of
   * multiple blocks. Each task handles the transformation and entropy decoding of a block
   * independently. The task is executed asynchronously using an {@link ExecutorService}.
   * 
   * <p>
   * The task is constructed with the necessary buffers, configuration, and context for processing
   * the block. The actual decoding logic is executed by the {@link #call()} method.
   * </p>
   * 
   * @see SliceByteArray
   * @see InputBitStream
   * @see XXHash32
   * @see XXHash64
   * @see Status
   */
  static class DecodingTask implements Callable<Status> {

    /**
     * The input buffer containing the compressed data for the block.
     */
    private final SliceByteArray data;

    /**
     * The output buffer where the decompressed data will be written.
     */
    private final SliceByteArray buffer;

    /**
     * The size of the block being decoded.
     */
    private final int blockSize;

    /**
     * The transformation type applied to the block.
     */
    private final long transformType;

    /**
     * The entropy type used for decoding the block.
     */
    private final int entropyType;

    /**
     * The ID of the block being decoded.
     */
    private final int blockId;

    /**
     * The input bitstream used to read data for decoding.
     */
    private final InputBitStream ibs;

    /**
     * A 32-bit hash function used for verifying the integrity of the decoded data.
     */
    private final XXHash32 hasher32;

    /**
     * A 64-bit hash function used for verifying the integrity of the decoded data.
     */
    private final XXHash64 hasher64;

    /**
     * An atomic integer used to track the block ID that has been processed.
     */
    private final AtomicInteger processedBlockId;

    /**
     * An array of listeners that will be notified during the decoding process.
     */
    private final Listener[] listeners;

    /**
     * A map containing the context information for the decoding task.
     */
    private final Map<String, Object> ctx;

    /**
     * Constructs a new {@link DecodingTask} for decoding a block of compressed data.
     * 
     * @param iBuffer The input buffer containing the compressed data.
     * @param oBuffer The output buffer where the decompressed data will be written.
     * @param blockSize The size of the block being decoded.
     * @param transformType The transformation type applied to the block.
     * @param entropyType The entropy type used for decoding the block.
     * @param blockId The ID of the block being decoded.
     * @param ibs The input bitstream used to read data for decoding.
     * @param hasher32 The 32-bit hash function used for integrity checks.
     * @param hasher64 The 64-bit hash function used for integrity checks.
     * @param processedBlockId Atomic integer for tracking the processed block ID.
     * @param listeners Array of listeners to notify during the decoding process.
     * @param ctx A map containing the context information for decoding.
     */
    DecodingTask(SliceByteArray iBuffer, SliceByteArray oBuffer, int blockSize, long transformType,
        int entropyType, int blockId, InputBitStream ibs, XXHash32 hasher32, XXHash64 hasher64,
        AtomicInteger processedBlockId, Listener[] listeners, Map<String, Object> ctx) {
      this.data = iBuffer;
      this.buffer = oBuffer;
      this.blockSize = blockSize;
      this.transformType = transformType;
      this.entropyType = entropyType;
      this.blockId = blockId;
      this.ibs = ibs;
      this.hasher32 = hasher32;
      this.hasher64 = hasher64;
      this.processedBlockId = processedBlockId;
      this.listeners = listeners;
      this.ctx = ctx;
    }

    /**
     * The entry point of the decoding task. This method is invoked by the executor service and is
     * responsible for decoding the block. The task processes the input data in the buffer and
     * applies the necessary transformations and entropy decoding.
     *
     * <p>
     * The actual decoding logic is not implemented in this class. The {@link #call()} method should
     * be extended or modified to implement the block decoding functionality.
     * </p>
     *
     * @return The status of the decoding task after execution.
     * @throws Exception If an error occurs during the execution of the task.
     */
    @Override
    public Status call() throws Exception {
      return this.decodeBlock(this.data, this.buffer, this.transformType, this.entropyType,
          this.blockId);
    }

    private static final class ParsedBlockHeader {
      final byte[] bytes;
      final byte skipFlags;
      final int preTransformLength;
      final boolean transformedCopy;
      final boolean rawCopy;

      ParsedBlockHeader(byte[] bytes, byte skipFlags, int preTransformLength,
          boolean transformedCopy, boolean rawCopy) {
        this.bytes = bytes;
        this.skipFlags = skipFlags;
        this.preTransformLength = preTransformLength;
        this.transformedCopy = transformedCopy;
        this.rawCopy = rawCopy;
      }
    }

    private ParsedBlockHeader readBlockHeader(InputBitStream is, int bsVersion,
        long encodedBlockLength, long blockTransformType) throws KanziIOException {
      if (encodedBlockLength < 8)
        throw new KanziIOException("Invalid block size", Error.ERR_BLOCK_SIZE);

      final byte mode = (byte) is.readBits(8);
      byte skipFlags = 0;
      boolean hasSkipFlags = false;
      boolean transformedCopy = false;
      final boolean copyBlock = (mode & COPY_BLOCK_MASK) != 0;

      if (copyBlock == true) {
        if ((bsVersion >= TRANSFORMED_COPY_VERSION) && ((mode & TRANSFORMS_MASK) != 0)) {
          transformedCopy = true;
          final int nbFunctions =
              new TransformFactory().newFunction(this.ctx, blockTransformType).getNbFunctions();

          if (nbFunctions > 4)
            hasSkipFlags = true;
          else
            skipFlags = (byte) ((mode << 4) | 0x0F);
        }
      } else if ((mode & TRANSFORMS_MASK) != 0) {
        hasSkipFlags = true;
      } else {
        skipFlags = (byte) ((mode << 4) | 0x0F);
      }

      final int dataSize = 1 + ((mode >> 5) & 0x03);
      final int headerSize = 1 + (hasSkipFlags ? 1 : 0) + dataSize + ((bsVersion >= 7) ? 1 : 0);

      if (encodedBlockLength < (headerSize << 3))
        throw new KanziIOException("Invalid block size", Error.ERR_BLOCK_SIZE);

      final byte[] bytes = new byte[headerSize];
      bytes[0] = mode;
      int idx = 1;

      if (hasSkipFlags == true) {
        skipFlags = (byte) is.readBits(8);
        bytes[idx++] = skipFlags;
      }

      int preTransformLength = 0;

      for (int i = 0; i < dataSize; i++) {
        final int value = (int) is.readBits(8);
        bytes[idx++] = (byte) value;
        preTransformLength = (preTransformLength << 8) | value;
      }

      if (bsVersion >= 7) {
        final int headerChecksum = (int) is.readBits(8) & 0xFF;
        bytes[idx] = (byte) headerChecksum;
        final int HASH = 0x1E35A7BD;
        int cksum = HASH * 0x01030507;
        cksum = mix32_v7(cksum, HASH, mode & 0xFF);
        cksum = mix32_v7(cksum, HASH, skipFlags & 0xFF);
        cksum = mix32_v7(cksum, HASH, preTransformLength);
        cksum = mix32_v7(cksum, HASH, (int) (encodedBlockLength >>> 32));
        cksum = mix32_v7(cksum, HASH, (int) encodedBlockLength);
        cksum = (cksum >>> 23) ^ (cksum >>> 3);

        if (headerChecksum != (cksum & 0xFF))
          throw new KanziIOException("Invalid bitstream, block header checksum mismatch",
              Error.ERR_CRC_CHECK);
      }

      return new ParsedBlockHeader(bytes, skipFlags, preTransformLength, transformedCopy,
          copyBlock && !transformedCopy);
    }

    // Decode mode + transformed entropy coded data
    // mode | 0b10000000 => copy block
    // | 0b0yy00000 => size(size(block))-1
    // | 0b000y0000 => 1 if more than 4 transforms
    // case 4 transforms or less
    // | 0b0000yyyy => transform sequence skip flags (1 means skip)
    // case more than 4 transforms
    // | 0b00000000
    // then 0byyyyyyyy => transform sequence skip flags (1 means skip)
    private Status decodeBlock(SliceByteArray data, SliceByteArray buffer, long blockTransformType,
        int blockEntropyType, int currentBlockId) {
      // Lock free synchronization
      while (true) {
        final int taskId = this.processedBlockId.get();

        if (taskId == CANCEL_TASKS_ID)
          return new Status(data, currentBlockId, 0, 0, 0, "Canceled");

        if (taskId == currentBlockId - 1)
          break;

        // Wait for the concurrent task processing the previous block to complete
        // entropy encoding. Entropy encoding must happen sequentially (and
        // in the correct block order) in the bitstream.
        // Backoff improves performance in heavy contention scenarios
        Thread.onSpinWait(); // Use Thread.yield() with JDK 8 and below
      }

      // Read shared bitstream sequentially (each task is gated by _processedBlockId)
      final long blockOffset = this.ibs.read();
      final int lr = (int) this.ibs.readBits(5) + 3;
      long read = this.ibs.readBits(lr);
      final int bsVersion = (Integer) this.ctx.getOrDefault("bsVersion", BITSTREAM_FORMAT_VERSION);

      if (read == 0) {
        this.processedBlockId.set(CANCEL_TASKS_ID);
        return new Status(data, currentBlockId, 0, 0, 0, "Success");
      }

      final long encodedBlockBytes = (read + 7) >> 3;
      final long encodedBlockLength = read;
      ParsedBlockHeader blockHeader = null;
      final int maxTransformedCopyLength = Math.max(this.blockSize + this.blockSize / 2, 2048);
      final int maxEntropyTransformLength =
          Math.min(maxTransformedCopyLength, MAX_BITSTREAM_BLOCK_SIZE);

      if (bsVersion >= 7) {
        try {
          blockHeader =
              this.readBlockHeader(this.ibs, bsVersion, encodedBlockLength, blockTransformType);
        } catch (KanziIOException e) {
          this.processedBlockId.set(CANCEL_TASKS_ID);
          return new Status(data, currentBlockId, 0, 0, e.getErrorCode(), e.getMessage());
        }

        final int maxAllowedTransformLength = blockHeader.transformedCopy
            ? maxTransformedCopyLength : maxEntropyTransformLength;

        if ((blockHeader.preTransformLength < 0)
            || (blockHeader.preTransformLength > maxAllowedTransformLength)) {
          this.processedBlockId.set(CANCEL_TASKS_ID);
          return new Status(data, currentBlockId, 0, 0, Error.ERR_READ_FILE,
              "Invalid compressed block length: " + blockHeader.preTransformLength);
        }

        final int checksumSize = (this.hasher64 != null) ? 8 : ((this.hasher32 != null) ? 4 : 0);
        final long maxEncodedBlockBytes =
            (long) blockHeader.preTransformLength + blockHeader.bytes.length + checksumSize;

        if (encodedBlockBytes > maxEncodedBlockBytes) {
          this.processedBlockId.set(CANCEL_TASKS_ID);
          return new Status(data, currentBlockId, 0, 0, Error.ERR_BLOCK_SIZE, "Invalid block size");
        }

        read -= blockHeader.bytes.length << 3;
      } else {
        final long maxLegacyBlockBytes =
            Math.min(Math.max((long) maxTransformedCopyLength + 64, DEFAULT_BUFFER_SIZE),
                Integer.MAX_VALUE);

        if (encodedBlockBytes > maxLegacyBlockBytes) {
          this.processedBlockId.set(CANCEL_TASKS_ID);
          return new Status(data, currentBlockId, 0, 0, Error.ERR_BLOCK_SIZE, "Invalid block size");
        }
      }

      final int r = (int) encodedBlockBytes;
      final byte[] blockHeaderBytes = (blockHeader == null) ? EMPTY_BYTE_ARRAY : blockHeader.bytes;
      final int blockHeaderSize = blockHeaderBytes.length;

      final int reqSize = Math.max(this.blockSize, r);

      if (data.array.length < reqSize) {
        data.array = new byte[reqSize];
        data.length = reqSize;
      }

      System.arraycopy(blockHeaderBytes, 0, data.array, 0, blockHeaderSize);

      for (int n = blockHeaderSize; read > 0;) {
        final int chkSize = (read < (1L << 30)) ? (int) read : 1 << 30;
        this.ibs.readBits(data.array, n, chkSize);
        n += ((chkSize + 7) >> 3);
        read -= chkSize;
      }

      // After completion of the bitstream reading, advance the block id
      // without overwriting CANCEL_TASKS_ID.
      this.processedBlockId.compareAndSet(currentBlockId - 1, currentBlockId);

      // Check if the block must be skipped
      final int from = (int) this.ctx.getOrDefault("from", 0);
      final int to = (int) this.ctx.getOrDefault("to", MAX_BLOCK_ID);

      if (this.blockId < from)
        return new Status(data, currentBlockId, 0, 0, 0, "Skipped", true);
      else if (this.blockId >= to)
        return new Status(data, currentBlockId, 0, 0, 0, null);

      ByteArrayInputStream bais = new ByteArrayInputStream(data.array, 0, r);
      final int ibsBufSize = Math.min(16384, Math.max(1024, (r + 7) & ~7));
      DefaultInputBitStream is = new DefaultInputBitStream(bais, ibsBufSize);
      long checksum1 = 0;
      EntropyDecoder ed = null;

      try {
        if (blockHeader == null) {
          try {
            blockHeader =
                this.readBlockHeader(is, bsVersion, encodedBlockLength, blockTransformType);
          } catch (KanziIOException e) {
            this.processedBlockId.set(CANCEL_TASKS_ID);
            return new Status(data, currentBlockId, 0, checksum1, e.getErrorCode(), e.getMessage());
          }
        } else {
          // The version 7 header was parsed and verified before allocating the payload buffer.
          is.readBits(blockHeader.bytes.length << 3);
        }

        final byte skipFlags = blockHeader.skipFlags;
        final boolean transformedCopy = blockHeader.transformedCopy;
        final int preTransformLength = blockHeader.preTransformLength;

        if (blockHeader.rawCopy == true) {
          blockTransformType = TransformFactory.NONE_TYPE;
          blockEntropyType = EntropyCodecFactory.NONE_TYPE;
        } else if (transformedCopy == true) {
          blockEntropyType = EntropyCodecFactory.NONE_TYPE;
        }

        if (preTransformLength == 0) {
          // Last block is empty, return success and cancel pending tasks
          this.processedBlockId.set(CANCEL_TASKS_ID);
          return new Status(data, currentBlockId, 0, checksum1, 0, null);
        }

        final int maxAllowedTransformLength = transformedCopy
            ? maxTransformedCopyLength : maxEntropyTransformLength;

        if ((preTransformLength < 0) || (preTransformLength > maxAllowedTransformLength)) {
          // Error => cancel concurrent decoding tasks
          this.processedBlockId.set(CANCEL_TASKS_ID);
          return new Status(data, currentBlockId, 0, checksum1, Error.ERR_READ_FILE,
              "Invalid compressed block length: " + preTransformLength);
        }

        final int checksumSize = (this.hasher64 != null) ? 8 : ((this.hasher32 != null) ? 4 : 0);
        final long minEncodedBlockBits = ((long) blockHeader.bytes.length + checksumSize
            + (transformedCopy ? preTransformLength : 0)) << 3;

        if (encodedBlockLength < minEncodedBlockBits) {
          this.processedBlockId.set(CANCEL_TASKS_ID);
          return new Status(data, currentBlockId, 0, checksum1, Error.ERR_BLOCK_SIZE,
              "Invalid block size");
        }

        Event.HashType hashType = Event.HashType.NO_HASH;

        // Extract checksum from bit stream (if any)
        if (this.hasher32 != null) {
          checksum1 = is.readBits(32) & 0x00000000FFFFFFFFL;
          hashType = Event.HashType.SIZE_32;
        } else if (this.hasher64 != null) {
          checksum1 = is.readBits(64);
          hashType = Event.HashType.SIZE_64;
        }

        if (this.listeners.length > 0) {
          int v = (Integer) this.ctx.getOrDefault("verbosity", 0);

          if (v >= 5) {
            String bsf =
                String.format("%8s", Integer.toBinaryString(skipFlags & 0xFF)).replace(" ", "0");
            String msg =
                String.format("{ \"type\":\"%s\", \"id\": %d, \"offset\":%d, \"skipFlags\":%s }",
                    "BLOCK_INFO", currentBlockId, blockOffset, bsf);
            Event evt1 = new Event(Event.Type.BLOCK_INFO, currentBlockId, msg);
            notifyListeners(this.listeners, evt1);
          }

          // Notify before entropy
          Event evt2 = new Event(Event.Type.BEFORE_ENTROPY, currentBlockId, r, checksum1, hashType);
          notifyListeners(this.listeners, evt2);
        }

        final int bufferSize = Math.max(this.blockSize, preTransformLength + EXTRA_BUFFER_SIZE);

        if (buffer.length < bufferSize) {
          buffer.length = bufferSize;

          if (buffer.array.length < buffer.length)
            buffer.array = new byte[buffer.length];
        }

        final int savedIdx = data.index;
        this.ctx.put("size", preTransformLength);

        if (transformedCopy == true) {
          int remaining = preTransformLength;

          for (int dstIdx = 0; remaining > 0;) {
            final int chunk = Math.min(remaining, 1 << 23);
            final int bits = chunk << 3;

            if (is.readBits(buffer.array, dstIdx, bits) != bits) {
              this.processedBlockId.set(CANCEL_TASKS_ID);
              return new Status(data, currentBlockId, 0, checksum1, Error.ERR_PROCESS_BLOCK,
                  "Transformed copy block read failed");
            }

            dstIdx += chunk;
            remaining -= chunk;
          }
        } else {
          // Each block is decoded separately
          // Rebuild the entropy decoder to reset block statistics
          ed = EntropyCodecFactory.newDecoder(is, this.ctx, blockEntropyType);

          // Block entropy decode
          if (ed.decode(buffer.array, 0, preTransformLength) != preTransformLength) {
            // Error => cancel concurrent decoding tasks
            this.processedBlockId.set(CANCEL_TASKS_ID);
            return new Status(data, currentBlockId, 0, checksum1, Error.ERR_PROCESS_BLOCK,
                "Entropy decoding failed");
          }

          if (is.read() > encodedBlockLength) {
            this.processedBlockId.set(CANCEL_TASKS_ID);
            return new Status(data, currentBlockId, 0, checksum1, Error.ERR_PROCESS_BLOCK,
                "Entropy decoding failed");
          }

          ed.dispose();
          ed = null;
        }

        is.close();

        if (this.listeners.length > 0) {
          // Notify after entropy (block size set to size in bitstream)
          Event evt1 = new Event(Event.Type.AFTER_ENTROPY, currentBlockId, preTransformLength,
              checksum1, hashType);

          notifyListeners(this.listeners, evt1);

          // Notify before transform (block size after entropy decoding)
          Event evt2 = new Event(Event.Type.BEFORE_TRANSFORM, currentBlockId, preTransformLength,
              checksum1, hashType);

          notifyListeners(this.listeners, evt2);
        }

        Sequence transform = new TransformFactory().newFunction(this.ctx, blockTransformType);
        transform.setSkipFlags(skipFlags);
        buffer.index = 0;

        // Inverse transform
        buffer.length = preTransformLength;

        if (transform.inverse(buffer, data) == false)
          return new Status(data, currentBlockId, 0, checksum1, Error.ERR_PROCESS_BLOCK,
              "Transform inverse failed");

        final int decoded = data.index - savedIdx;

        // Verify checksum
        if (this.hasher32 != null) {
          final int checksum2 = this.hasher32.hash(data.array, savedIdx, decoded);

          if (checksum2 != (int) checksum1)
            return new Status(data, currentBlockId, decoded, checksum1, Error.ERR_CRC_CHECK,
                "Corrupted bitstream: expected checksum " + Integer.toHexString((int) checksum1)
                    + ", found " + Integer.toHexString(checksum2));
        } else if ((this.hasher64 != null) && (bsVersion >= 7)) {
          // Version 6 Java 64-bit checksums are incompatible with other
          // implementations due to a bug. This discrepancy is fixed in
          // version 7. The checksum has already been consumed above, so skip
          // only its validation for legacy streams.
          final long checksum2 = this.hasher64.hash(data.array, savedIdx, decoded);

          if (checksum2 != checksum1)
            return new Status(data, currentBlockId, decoded, checksum1, Error.ERR_CRC_CHECK,
                "Corrupted bitstream: expected checksum " + Long.toHexString(checksum1) + ", found "
                    + Long.toHexString(checksum2));
        }

        return new Status(data, currentBlockId, decoded, checksum1, 0, null);
      } catch (Exception e) {
        this.processedBlockId.set(CANCEL_TASKS_ID);
        return new Status(data, currentBlockId, 0, checksum1, Error.ERR_PROCESS_BLOCK,
            "Error in block " + currentBlockId + ": " + e.getMessage());
      } finally {
        // Make sure to unfreeze next block without overwriting CANCEL_TASKS_ID
        this.processedBlockId.compareAndSet(this.blockId - 1, this.blockId);

        if (ed != null)
          ed.dispose();
      }
    }
  }

  /**
   * Represents the status of a decoding task. The status includes information about the decoded
   * block, including the block ID, the number of decoded bytes, the checksum, any errors that
   * occurred, a message, and the completion time.
   *
   * <p>
   * The status is used to track the progress and outcome of the decoding process.
   * </p>
   */
  static class Status {
    final int blockId;
    final int decoded;
    final byte[] data;
    final boolean skipped;
    final int error; // 0 = OK
    final String msg;
    final long checksum;
    final long completionTime;

    /**
     * Constructs a new {@link Status} object with the specified values.
     *
     * @param data The decompressed data.
     * @param blockId The block ID of the decoded block.
     * @param decoded The number of bytes decoded.
     * @param checksum The checksum of the decoded data.
     * @param error The error code (0 = OK).
     * @param msg The message describing the status.
     */
    Status(SliceByteArray data, int blockId, int decoded, long checksum, int error, String msg) {
      this(data, blockId, decoded, checksum, error, msg, false);
    }

    /**
     * Constructs a new {@link Status} object with the specified values, including an optional
     * "skipped" flag indicating whether the block was skipped.
     *
     * @param data The decompressed data.
     * @param blockId The block ID of the decoded block.
     * @param decoded The number of bytes decoded.
     * @param checksum The checksum of the decoded data.
     * @param error The error code (0 = OK).
     * @param msg The message describing the status.
     * @param skipped Whether the block was skipped during decoding.
     */
    Status(SliceByteArray data, int blockId, int decoded, long checksum, int error, String msg,
        boolean skipped) {
      this.data = data.array;
      this.blockId = blockId;
      this.decoded = decoded;
      this.checksum = checksum;
      this.error = error;
      this.msg = msg;
      this.completionTime = System.nanoTime();
      this.skipped = skipped;
    }
  }
}
