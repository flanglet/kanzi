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

import java.util.Arrays;
import java.util.Map;
import io.github.flanglet.kanzi.ByteTransform;
import io.github.flanglet.kanzi.Global;
import io.github.flanglet.kanzi.Magic;
import io.github.flanglet.kanzi.Memory;
import io.github.flanglet.kanzi.SliceByteArray;

/**
 * Fixed Step Delta codec. Decorrelates values separated by a constant distance (step) and encodes
 * residuals.
 */
public class FSDCodec implements ByteTransform {
  private static final int MIN_LENGTH = 1024;
  private static final int SHUFFLE_MIN_LENGTH = 65536;
  private static final byte SHUFFLE_CODING = (byte) 6; // bucketed (2) | raw lanes, no residual (4)
  private static final byte ESCAPE_TOKEN = (byte) 255;
  private static final byte DELTA_CODING = (byte) 0;
  private static final byte XOR_CODING = (byte) 1;
  private static final int[] DISTANCES = {0, 1, 2, 3, 4, 8, 16};

  private static final long SWAR_MASK_01 = 0x0101010101010101L;
  private static final long SWAR_MASK_7F = 0x7F7F7F7F7F7F7F7FL;
  private static final long SWAR_MASK_80 = 0x8080808080808080L;

  private static byte zigzagByte(byte cur, byte prev) {
    int residual = (cur - prev) & 0xFF;
    return (byte) ((residual << 1) ^ -(residual >>> 7));
  }

  private static long zigzagSwar64(long a, long b) {
    long residual = ((a | SWAR_MASK_80) - (b & SWAR_MASK_7F)) ^ ((a ^ ~b) & SWAR_MASK_80);
    long msb = residual & SWAR_MASK_80;
    long sign = msb | (msb - (msb >>> 7));
    return ((residual & SWAR_MASK_7F) << 1) ^ sign;
  }

  private static long unzigzagSwar64(long v) {
    long lsb = v & SWAR_MASK_01;
    long m = lsb << 7;
    return ((v >>> 1) & SWAR_MASK_7F) ^ (m | (m - lsb));
  }

  private static long addBytesSwar64(long a, long b) {
    return ((a & SWAR_MASK_7F) + (b & SWAR_MASK_7F)) ^ ((a ^ b) & SWAR_MASK_80);
  }

  // Single-pass multi-lane bucketed delta decode for dist == 8 (avoids 7 redundant strided passes over dst).
  private static int inverseBucketedDelta8(byte[] src, byte[] dst, int dstStart, int dataLength, int srcIdx) {
    final int tileLength = 8 * (1 << 15);
    final long m1 = 0x00FF00FF00FF00FFL;
    final long m2 = 0x0000FFFF0000FFFFL;
    final long m3 = 0x00000000FFFFFFFFL;
    final int[] ins = new int[8];

    for (int tileStart = 0; tileStart < dataLength; tileStart += tileLength) {
      final int tileEnd = tileStart + Math.min(tileLength, dataLength - tileStart);
      final int firstStart = tileStart + ((tileStart == 0) ? 8 : 0);

      for (int lane = 0; lane < 8; lane++) {
        ins[lane] = srcIdx;
        final int fp = firstStart + lane;
        if (fp < tileEnd)
          srcIdx += (tileEnd - 1 - fp) / 8 + 1;
      }

      int pos = firstStart;
      int oi = 0;

      if (pos < tileEnd) {
        long prev = Memory.LittleEndian.readLong64(dst, dstStart + pos - 8);

        for (; pos + 64 <= tileEnd; pos += 64, oi += 8) {
          long r0 = Memory.LittleEndian.readLong64(src, ins[0] + oi);
          long r1 = Memory.LittleEndian.readLong64(src, ins[1] + oi);
          long r2 = Memory.LittleEndian.readLong64(src, ins[2] + oi);
          long r3 = Memory.LittleEndian.readLong64(src, ins[3] + oi);
          long r4 = Memory.LittleEndian.readLong64(src, ins[4] + oi);
          long r5 = Memory.LittleEndian.readLong64(src, ins[5] + oi);
          long r6 = Memory.LittleEndian.readLong64(src, ins[6] + oi);
          long r7 = Memory.LittleEndian.readLong64(src, ins[7] + oi);
          // 8x8 byte transpose in 64-bit rows.
          long t;
          t = ((r0 >>> 8) ^ r1) & m1; r0 ^= t << 8; r1 ^= t;
          t = ((r2 >>> 8) ^ r3) & m1; r2 ^= t << 8; r3 ^= t;
          t = ((r4 >>> 8) ^ r5) & m1; r4 ^= t << 8; r5 ^= t;
          t = ((r6 >>> 8) ^ r7) & m1; r6 ^= t << 8; r7 ^= t;
          t = ((r0 >>> 16) ^ r2) & m2; r0 ^= t << 16; r2 ^= t;
          t = ((r1 >>> 16) ^ r3) & m2; r1 ^= t << 16; r3 ^= t;
          t = ((r4 >>> 16) ^ r6) & m2; r4 ^= t << 16; r6 ^= t;
          t = ((r5 >>> 16) ^ r7) & m2; r5 ^= t << 16; r7 ^= t;
          t = ((r0 >>> 32) ^ r4) & m3; r0 ^= t << 32; r4 ^= t;
          t = ((r1 >>> 32) ^ r5) & m3; r1 ^= t << 32; r5 ^= t;
          t = ((r2 >>> 32) ^ r6) & m3; r2 ^= t << 32; r6 ^= t;
          t = ((r3 >>> 32) ^ r7) & m3; r3 ^= t << 32; r7 ^= t;
          prev = addBytesSwar64(prev, unzigzagSwar64(r0)); Memory.LittleEndian.writeLong64(dst, dstStart + pos +  0, prev);
          prev = addBytesSwar64(prev, unzigzagSwar64(r1)); Memory.LittleEndian.writeLong64(dst, dstStart + pos +  8, prev);
          prev = addBytesSwar64(prev, unzigzagSwar64(r2)); Memory.LittleEndian.writeLong64(dst, dstStart + pos + 16, prev);
          prev = addBytesSwar64(prev, unzigzagSwar64(r3)); Memory.LittleEndian.writeLong64(dst, dstStart + pos + 24, prev);
          prev = addBytesSwar64(prev, unzigzagSwar64(r4)); Memory.LittleEndian.writeLong64(dst, dstStart + pos + 32, prev);
          prev = addBytesSwar64(prev, unzigzagSwar64(r5)); Memory.LittleEndian.writeLong64(dst, dstStart + pos + 40, prev);
          prev = addBytesSwar64(prev, unzigzagSwar64(r6)); Memory.LittleEndian.writeLong64(dst, dstStart + pos + 48, prev);
          prev = addBytesSwar64(prev, unzigzagSwar64(r7)); Memory.LittleEndian.writeLong64(dst, dstStart + pos + 56, prev);
        }

        for (; pos + 8 <= tileEnd; pos += 8, oi++) {
          final long v = (src[ins[0] + oi] & 0xFFL)       | ((src[ins[1] + oi] & 0xFFL) << 8)  |
                         ((src[ins[2] + oi] & 0xFFL) << 16) | ((src[ins[3] + oi] & 0xFFL) << 24) |
                         ((src[ins[4] + oi] & 0xFFL) << 32) | ((src[ins[5] + oi] & 0xFFL) << 40) |
                         ((src[ins[6] + oi] & 0xFFL) << 48) | ((src[ins[7] + oi] & 0xFFL) << 56);
          prev = addBytesSwar64(prev, unzigzagSwar64(v));
          Memory.LittleEndian.writeLong64(dst, dstStart + pos, prev);
        }
      }

      for (int lane = 0; pos < tileEnd; pos++, lane++) {
        final int v = src[ins[lane] + oi] & 0xFF;
        dst[dstStart + pos] = (byte) ((dst[dstStart + pos - 8] & 0xFF) + ((v >>> 1) ^ -(v & 1)));
      }
    }

    return srcIdx;
  }

  private static void sampleHistograms(byte[] src, int start, int count10, int count5, int[][] histo, int[][] lanes) {
    for (int s = 0; s < 3; s++) {
      int relBase = s * (2 * count5);
      int base = start + relBase;
      int i = count10;
      int phase = (relBase + i) & 7;
      int p16 = Memory.LittleEndian.readInt32(src, base + i - 16);
      int p12 = Memory.LittleEndian.readInt32(src, base + i - 12);
      int p8 = Memory.LittleEndian.readInt32(src, base + i - 8);
      int p4 = Memory.LittleEndian.readInt32(src, base + i - 4);
      for (; i + 4 <= count5; i += 4) {
        int cur = Memory.LittleEndian.readInt32(src, base + i);
        lanes[(phase + 0) & 7][(cur >>> 0) & 0xFF]++;
        lanes[(phase + 1) & 7][(cur >>> 8) & 0xFF]++;
        lanes[(phase + 2) & 7][(cur >>> 16) & 0xFF]++;
        lanes[(phase + 3) & 7][(cur >>> 24) & 0xFF]++;
        phase ^= 4;
        int x1 = cur ^ ((cur << 8) | (p4 >>> 24));
        histo[1][(x1 >>> 0) & 0xFF]++;
        histo[1][(x1 >>> 8) & 0xFF]++;
        histo[1][(x1 >>> 16) & 0xFF]++;
        histo[1][(x1 >>> 24) & 0xFF]++;
        int x2 = cur ^ ((cur << 16) | (p4 >>> 16));
        histo[2][(x2 >>> 0) & 0xFF]++;
        histo[2][(x2 >>> 8) & 0xFF]++;
        histo[2][(x2 >>> 16) & 0xFF]++;
        histo[2][(x2 >>> 24) & 0xFF]++;
        int x3 = cur ^ ((cur << 24) | (p4 >>> 8));
        histo[3][(x3 >>> 0) & 0xFF]++;
        histo[3][(x3 >>> 8) & 0xFF]++;
        histo[3][(x3 >>> 16) & 0xFF]++;
        histo[3][(x3 >>> 24) & 0xFF]++;
        int x4 = cur ^ p4;
        histo[4][(x4 >>> 0) & 0xFF]++;
        histo[4][(x4 >>> 8) & 0xFF]++;
        histo[4][(x4 >>> 16) & 0xFF]++;
        histo[4][(x4 >>> 24) & 0xFF]++;
        int x5 = cur ^ p8;
        histo[5][(x5 >>> 0) & 0xFF]++;
        histo[5][(x5 >>> 8) & 0xFF]++;
        histo[5][(x5 >>> 16) & 0xFF]++;
        histo[5][(x5 >>> 24) & 0xFF]++;
        int x6 = cur ^ p16;
        histo[6][(x6 >>> 0) & 0xFF]++;
        histo[6][(x6 >>> 8) & 0xFF]++;
        histo[6][(x6 >>> 16) & 0xFF]++;
        histo[6][(x6 >>> 24) & 0xFF]++;
        p16 = p12; p12 = p8; p8 = p4; p4 = cur;
      }
      for (; i < count5; i++) {
        lanes[(relBase + i) & 7][(src[base+i]) & 0xFF]++;
        histo[1][(src[base+i] ^ src[base+i-1]) & 0xFF]++;
        histo[2][(src[base+i] ^ src[base+i-2]) & 0xFF]++;
        histo[3][(src[base+i] ^ src[base+i-3]) & 0xFF]++;
        histo[4][(src[base+i] ^ src[base+i-4]) & 0xFF]++;
        histo[5][(src[base+i] ^ src[base+i-8]) & 0xFF]++;
        histo[6][(src[base+i] ^ src[base+i-16]) & 0xFF]++;
      }
    }

    for (int b = 0; b < 256; b++)
      histo[0][b] = lanes[0][b] + lanes[1][b] + lanes[2][b] + lanes[3][b]
          + lanes[4][b] + lanes[5][b] + lanes[6][b] + lanes[7][b];
  }

  // Return the best byte-lane shuffle stride (2, 4, or 8), or 0 if shuffling is not worthwhile.
  private static int findShuffleDistance(int[][] lanes, int total, int ent0) {
    int best = ent0;
    int dist = 0;
    int[] merged = new int[256];

    for (int d = 2; d <= 8; d <<= 1) {
      long ent = 0;

      for (int lane = 0; lane < d; lane++) {
        Arrays.fill(merged, 0);
        int n = 0;

        for (int k = lane; k < 8; k += d) {
          final int[] row = lanes[k];

          for (int b = 0; b < 256; b++) {
            merged[b] += row[b];
            n += row[b];
          }
        }

        ent += (long) Global.computeFirstOrderEntropy1024(n, merged) * n;
      }

      final int ed = (int) (ent / total);

      // Require a clear margin for finer splits to avoid overfitting smaller lane samples.
      if ((dist == 0) || (ed * 32 < best * 31)) {
        best = ed;
        dist = d;
      }
    }

    if ((ent0 - best) * 16 < ent0)
      return 0;

    return dist;
  }

  // Fallback shuffle-only mode for uncorrelated lane-structured data when delta coding does not win.
  // Lag-1 byte equality (eq1) guards against LZ-friendly data whose matches shuffling would break.
  private boolean tryForwardShuffle(byte[] src, byte[] dst, int count, int eq1,
      int[][] lanes, int total, int ent0, SliceByteArray input, SliceByteArray output) {
    if ((count < SHUFFLE_MIN_LENGTH) || (eq1 * 64 >= total))
      return false;

    final int shuffleDist = findShuffleDistance(lanes, total, ent0);

    if (shuffleDist == 0)
      return false;

    int dstIdx = output.index;
    dst[dstIdx] = SHUFFLE_CODING;
    dst[dstIdx + 1] = (byte) shuffleDist;
    System.arraycopy(src, input.index, dst, dstIdx + 2, shuffleDist);
    dstIdx = forwardBucketed(src, input.index, dst, dstIdx + 2 + shuffleDist, count, shuffleDist, false);

    if (this.ctx != null)
      this.ctx.put("dataType", Global.DataType.PLANAR);

    input.index += count;
    output.index = dstIdx;
    return true;
  }

  private static int forwardBucketed(byte[] src, int start, byte[] dst, int dstIdx, int count, int dist, boolean delta) {
    int tileLength = dist * (1 << 15);
    int[] outs = new int[8];
    int[] idxs = new int[8];
    for (int tileStart = 0; tileStart < count; tileStart += tileLength) {
      int tileEnd = tileStart + Math.min(tileLength, count-tileStart);
      int firstStart = tileStart + ((tileStart == 0) ? dist : 0);
      int cur = dstIdx;
      for (int lane=0; lane<dist; lane++) {
        outs[lane] = cur;
        int fp = firstStart+lane;
        if (fp<tileEnd) cur += (tileEnd-1-fp)/dist+1;
      }
      dstIdx = cur;
      int pos = firstStart;
      int outIdx = 0;
      if (dist == 2) {
        for (; pos+8<=tileEnd; pos+=8, outIdx+=4) {
          long a0 = Memory.LittleEndian.readLong64(src,start+pos+0);
          long z0 = delta ? zigzagSwar64(a0, Memory.LittleEndian.readLong64(src,start+pos+-2)) : a0;
          Memory.LittleEndian.writeInt32(dst,outs[0]+outIdx, ((int) ((z0 >>> 0) & 0xFF) << 0) | ((int) ((z0 >>> 16) & 0xFF) << 8) | ((int) ((z0 >>> 32) & 0xFF) << 16) | ((int) ((z0 >>> 48) & 0xFF) << 24));
          Memory.LittleEndian.writeInt32(dst,outs[1]+outIdx, ((int) ((z0 >>> 8) & 0xFF) << 0) | ((int) ((z0 >>> 24) & 0xFF) << 8) | ((int) ((z0 >>> 40) & 0xFF) << 16) | ((int) ((z0 >>> 56) & 0xFF) << 24));
        }
      } else if (dist == 4) {
        for (; pos+16<=tileEnd; pos+=16, outIdx+=4) {
          long a0 = Memory.LittleEndian.readLong64(src,start+pos+0);
          long a1 = Memory.LittleEndian.readLong64(src,start+pos+8);
          long z0 = delta ? zigzagSwar64(a0, Memory.LittleEndian.readLong64(src,start+pos+-4)) : a0;
          long z1 = delta ? zigzagSwar64(a1, Memory.LittleEndian.readLong64(src,start+pos+4)) : a1;
          Memory.LittleEndian.writeInt32(dst,outs[0]+outIdx, ((int) ((z0 >>> 0) & 0xFF) << 0) | ((int) ((z0 >>> 32) & 0xFF) << 8) | ((int) ((z1 >>> 0) & 0xFF) << 16) | ((int) ((z1 >>> 32) & 0xFF) << 24));
          Memory.LittleEndian.writeInt32(dst,outs[1]+outIdx, ((int) ((z0 >>> 8) & 0xFF) << 0) | ((int) ((z0 >>> 40) & 0xFF) << 8) | ((int) ((z1 >>> 8) & 0xFF) << 16) | ((int) ((z1 >>> 40) & 0xFF) << 24));
          Memory.LittleEndian.writeInt32(dst,outs[2]+outIdx, ((int) ((z0 >>> 16) & 0xFF) << 0) | ((int) ((z0 >>> 48) & 0xFF) << 8) | ((int) ((z1 >>> 16) & 0xFF) << 16) | ((int) ((z1 >>> 48) & 0xFF) << 24));
          Memory.LittleEndian.writeInt32(dst,outs[3]+outIdx, ((int) ((z0 >>> 24) & 0xFF) << 0) | ((int) ((z0 >>> 56) & 0xFF) << 8) | ((int) ((z1 >>> 24) & 0xFF) << 16) | ((int) ((z1 >>> 56) & 0xFF) << 24));
        }
      } else if (dist == 8) {
        for (; pos+8<=tileEnd; pos+=8, outIdx+=1) {
          long a0 = Memory.LittleEndian.readLong64(src,start+pos+0);
          long z0 = delta ? zigzagSwar64(a0, Memory.LittleEndian.readLong64(src,start+pos+-8)) : a0;
          dst[outs[0]+outIdx] = (byte) (z0 >>> 0);
          dst[outs[1]+outIdx] = (byte) (z0 >>> 8);
          dst[outs[2]+outIdx] = (byte) (z0 >>> 16);
          dst[outs[3]+outIdx] = (byte) (z0 >>> 24);
          dst[outs[4]+outIdx] = (byte) (z0 >>> 32);
          dst[outs[5]+outIdx] = (byte) (z0 >>> 40);
          dst[outs[6]+outIdx] = (byte) (z0 >>> 48);
          dst[outs[7]+outIdx] = (byte) (z0 >>> 56);
        }
      }
      Arrays.fill(idxs, outIdx);
      for (;pos<tileEnd;pos++) {
        int lane=(pos-firstStart)&(dist-1);
        dst[outs[lane]+idxs[lane]++] = delta ? zigzagByte(src[start+pos],src[start+pos-dist]) : src[start+pos];
      }
    }
    return dstIdx;
  }

  private static int inverseLegacy(byte[] src, byte[] dst, int srcIdx, int srcEnd,
      int dstIdx, int dstEnd, int dist, byte mode) {
    if (mode == DELTA_CODING) {
      while (srcIdx < srcEnd && dstIdx < dstEnd) {
        if (src[srcIdx] == ESCAPE_TOKEN) {
          if (++srcIdx == srcEnd) return -1;
          dst[dstIdx] = (byte) (src[srcIdx++] ^ dst[dstIdx-dist]);
        } else {
          int value=src[srcIdx++] & 0xFF;
          dst[dstIdx]=(byte) (dst[dstIdx-dist]+((value >>> 1)^-(value&1)));
        }
        dstIdx++;
      }
      return srcIdx == srcEnd ? dstIdx : -1;
    }
    return inverseXor(src,dst,srcIdx,srcEnd,dstIdx,dstEnd,dist);
  }

  private static int inverseXor(byte[] src, byte[] dst, int srcIdx, int srcEnd,
      int dstIdx, int dstEnd, int dist) {
    if (dist == 16 || dist == 8) {
      while (srcIdx+dist<=srcEnd && dstIdx+dist<=dstEnd) {
        for (int k=0;k<dist;k+=8) {
          long v=Memory.LittleEndian.readLong64(src,srcIdx+k)
              ^ Memory.LittleEndian.readLong64(dst,dstIdx+k-dist);
          Memory.LittleEndian.writeLong64(dst,dstIdx+k,v);
        }
        srcIdx+=dist;
        dstIdx+=dist;
      }
    }
    while (srcIdx<srcEnd && dstIdx<dstEnd) {
      dst[dstIdx]=(byte) (src[srcIdx++] ^ dst[dstIdx-dist]);
      dstIdx++;
    }
    return srcIdx == srcEnd ? dstIdx : -1;
  }

  private Map<String, Object> ctx;
  private int bsVersion;

  /**
   * Default constructor.
   */
  public FSDCodec() {
    this.bsVersion = 8;
  }

  /**
   * Constructor with a context map.
   *
   * @param ctx the context map
   */
  public FSDCodec(Map<String, Object> ctx) {
    this.ctx = ctx;
    this.bsVersion = (ctx == null) ? 8 : (int) ctx.getOrDefault("bsVersion", 8);
  }

  /**
   * Performs the forward transform, encoding the input data.
   *
   * @param input the input byte array
   * @param output the output byte array
   * @return true if the transform was successful, false otherwise
   */
  @Override
  public boolean forward(SliceByteArray input, SliceByteArray output) {
    if (input.length == 0)
      return true;

    if ((input.index < 0) || (output.index < 0) || (input.length < 0)
        || ((long) input.index + input.length > input.array.length)
        || (output.index > output.array.length))
      return false;

    if (input.array == output.array)
      return false;

    final int count = input.length;

    if (output.length - output.index < this.getMaxEncodedLength(count))
      return false;

    // If too small, skip
    if (count < MIN_LENGTH)
      return false;

    Global.DataType dt = Global.DataType.UNDEFINED;

    if (this.ctx != null) {
      dt = (Global.DataType) this.ctx.getOrDefault("dataType", Global.DataType.UNDEFINED);

      if ((dt != Global.DataType.UNDEFINED) && (dt != Global.DataType.MULTIMEDIA)
          && (dt != Global.DataType.BIN) && (dt != Global.DataType.NUMERIC))
        return false;
    }

    final int magic = Magic.getType(input.array, input.index);

    // Skip already compressed or non-multimedia known formats
    if (Magic.isCompressed(magic) == true)
      return false;

    if ((magic != Magic.NO_MAGIC) && (Magic.isMultimedia(magic) == false))
      return false;

    final byte[] src = input.array;
    final byte[] dst = output.array;
    final int count10 = count / 10;
    final int count5 = 2 * count10; // count5=count/5 does not guarantee count5=2*count10 !
    final int[][] histo = new int[7][256];
    final int[][] lanes = new int[8][256];
    sampleHistograms(src, input.index, count10, count5, histo, lanes);

    // Find if entropy is lower post transform
    int[] ent = new int[7];
    int minIdx = 0;

    for (int i = 0; i < ent.length; i++) {
      ent[i] = Global.computeFirstOrderEntropy1024(3 * count10, histo[i]);

      if (ent[i] < ent[minIdx])
        minIdx = i;
    }

    final int eq1 = histo[1][0];

    // If not better, try shuffle-only fallback before exiting
    if (ent[minIdx] >= ent[0]) {
      if (this.tryForwardShuffle(src, dst, count, eq1, lanes, 3 * count10, ent[0], input, output) == true)
        return true;

      if ((this.ctx != null) && (dt == Global.DataType.UNDEFINED))
        this.ctx.put("dataType", Global.detectSimpleType(3 * count10, histo[0]));

      return false;
    }

    final int dist = DISTANCES[minIdx];
    final byte coding = DELTA_CODING;
    // Keep triplet-correlated data interleaved since phase bucketing can
    // disrupt downstream matches for this layout.
    final boolean bucketed = (dist > 1) && (dist != 3) && (dist != 16);
    final byte mode = (byte) (coding | (bucketed ? 2 : 0));
    int srcIdx = input.index;
    int dstIdx = output.index;
    final int srcEnd = srcIdx + count;
    dst[dstIdx] = mode;
    dst[dstIdx + 1] = (byte) dist;
    dstIdx += 2;

    System.arraycopy(src, srcIdx, dst, dstIdx, dist);
    srcIdx += dist;
    dstIdx += dist;
    if (bucketed) {
      dstIdx = forwardBucketed(src,input.index,dst,dstIdx,count,dist,true);
      srcIdx = srcEnd;
    } else {
      while (srcIdx+8<=srcEnd) {
        long z=zigzagSwar64(Memory.LittleEndian.readLong64(src,srcIdx),Memory.LittleEndian.readLong64(src,srcIdx-dist));
        Memory.LittleEndian.writeLong64(dst,dstIdx,z);
        srcIdx+=8;
        dstIdx+=8;
      }
      while (srcIdx<srcEnd) {
        dst[dstIdx++]=zigzagByte(src[srcIdx],src[srcIdx-dist]);
        srcIdx++;
      }
    }

    Arrays.fill(histo[1], 0);
    Arrays.fill(histo[2], 0);
    int sampleCount = 0;

    if (bucketed) {
      // Bucketed output groups each phase into contiguous 32 KiB lanes per tile, so two
      // raw windows in dst can skip or overweight lanes when count10 < tileLength.
      final int bucketLength = 1 << 15;
      final int tileLength = dist * bucketLength;
      final int fullTiles = count / tileLength;
      final int[] tiles = new int[2];
      int nTiles = 1;

      if (fullTiles >= 2) {
        // Sample two distant full tiles (at ~25% and ~75%) to capture variation across the block.
        tiles[0] = fullTiles / 4;
        tiles[1] = (3 * fullTiles) / 4;
        nTiles = 2;
      } else {
        // Small block (< 2 full tiles): fall back to tile 0 (may be partial).
        tiles[0] = 0;
      }

      // Cap total sampled bytes at count5 (20%), split evenly across chosen tiles and lanes.
      final int perTileBudget = count5 / nTiles;

      for (int t = 0; t < nTiles; t++) {
        final int tileStart = tiles[t] * tileLength;
        final int tileEnd = tileStart + Math.min(tileLength, count - tileStart);
        // Tile 0 skips the first dist bytes copied verbatim right after the 2-byte header.
        final int firstStart = tileStart + ((tileStart == 0) ? dist : 0);
        // Use the shortest lane length in this tile so every lane contributes the exact same count.
        final int minLaneLen = (tileEnd - firstStart) / dist;
        final int win = Math.min(minLaneLen, perTileBudget / dist);

        if (win <= 0)
          continue;

        // Output offset of tileStart in dst is output.index + 2 + firstStart.
        int cur = output.index + 2 + firstStart;

        for (int lane = 0; lane < dist; lane++) {
          int oi = 0;

          for (; oi + 4 <= win; oi += 4) {
            final int v = Memory.LittleEndian.readInt32(dst, cur + oi);
            histo[1][(v >>> 0) & 0xFF]++;
            histo[2][(v >>> 8) & 0xFF]++;
            histo[1][(v >>> 16) & 0xFF]++;
            histo[2][(v >>> 24) & 0xFF]++;
          }

          for (; oi < win; oi++)
            histo[1][dst[cur + oi] & 0xFF]++;

          // Advance cur by this lane's exact length (may be 1 byte longer than minLaneLen in a partial tile).
          final int fp = firstStart + lane;
          if (fp < tileEnd)
            cur += (tileEnd - 1 - fp) / dist + 1;
          sampleCount += win;
        }
      }
    } else {
      // Interleaved output mixes all lanes uniformly, so two contiguous count10 windows are unbiased.
      int start1 = output.index + count5;
      int start2 = output.index + 3 * count5;
      int oi = 0;
      for (; oi + 4 <= count10; oi += 4) {
        int v1 = Memory.LittleEndian.readInt32(dst, start1 + oi);
        int v2 = Memory.LittleEndian.readInt32(dst, start2 + oi);
        histo[1][(v1 >>> 0) & 0xFF]++;
        histo[2][(v1 >>> 8) & 0xFF]++;
        histo[1][(v1 >>> 16) & 0xFF]++;
        histo[2][(v1 >>> 24) & 0xFF]++;
        histo[1][(v2 >>> 0) & 0xFF]++;
        histo[2][(v2 >>> 8) & 0xFF]++;
        histo[1][(v2 >>> 16) & 0xFF]++;
        histo[2][(v2 >>> 24) & 0xFF]++;
      }
      for (; oi < count10; oi++) {
        histo[1][dst[start1 + oi] & 0xFF]++;
        histo[2][dst[start2 + oi] & 0xFF]++;
      }
      sampleCount = count5;
    }

    for (int b = 0; b < 256; b++)
      histo[1][b] += histo[2][b];

    final int entropy = Global.computeFirstOrderEntropy1024(sampleCount, histo[1]);

    if (entropy * 100 >= ent[0] * 99) {
      if (this.tryForwardShuffle(src, dst, count, eq1, lanes, 3 * count10, ent[0], input, output) == true)
        return true;

      if ((this.ctx != null) && (dt == Global.DataType.UNDEFINED))
        this.ctx.put("dataType", Global.detectSimpleType(3 * count10, histo[0]));

      return false;
    }

    if (this.ctx != null)
      this.ctx.put("dataType", Global.DataType.MULTIMEDIA);

    input.index = srcIdx;
    output.index = dstIdx;
    return true; // Allowed to expand
  }

  /**
   * Performs the inverse transform, decoding the input data.
   *
   * @param input the input byte array
   * @param output the output byte array
   * @return true if the transform was successful, false otherwise
   */
  @Override
  public boolean inverse(SliceByteArray input, SliceByteArray output) {
    if (input.length == 0)
      return true;

    if ((input.index < 0) || (output.index < 0) || (input.length < 0)
        || ((long) input.index + input.length > input.array.length)
        || (output.index > output.array.length))
      return false;

    if (input.array == output.array)
      return false;

    final int count = input.length;

    if (count < 4)
      return false;

    final byte[] src = input.array;
    final byte[] dst = output.array;
    final int srcStart = input.index;
    final int srcEnd = srcStart + count;
    final int dstStart = output.index;
    final int dstEnd = output.length;

    // Retrieve mode & step value
    final byte mode = src[srcStart];
    final int modeValue = mode & 0xFF;
    final byte coding = (byte) (modeValue & 1);
    final boolean bucketed = ((modeValue & 2) != 0);
    final int dist = src[srcStart + 1] & 0xFF;

    // Sanity check
    if ((dist < 1) || ((dist > 4) && (dist != 8) && (dist != 16)))
      return false;

    if ((this.bsVersion >= 7) ? ((modeValue & ((this.bsVersion >= 8) ? ~7 : ~3)) != 0) : (modeValue > 1))
      return false;

    final boolean shuffled = (modeValue & 4) != 0;

    if ((shuffled == true) && ((mode != SHUFFLE_CODING) || ((dist != 2) && (dist != 4) && (dist != 8))))
      return false;

    final int dataLength = count - 2;

    if ((count < dist + 2) || (dstEnd - dstStart < dist)
        || ((this.bsVersion >= 7) && (dstEnd - dstStart < dataLength)))
      return false;

    int srcIdx = srcStart + 2;
    int dstIdx = dstStart;

    // Copy first bytes
    for (int i = 0; i < dist; i++)
      dst[dstIdx++] = src[srcIdx++];

    if (this.bsVersion < 7) {
      dstIdx=inverseLegacy(src,dst,srcIdx,srcEnd,dstIdx,dstEnd,dist,mode);
      if (dstIdx<0) return false;
      srcIdx=srcEnd;
    } else if (bucketed) {
      int tileLength=dist*(1<<15);
      if (shuffled == true) {
        for (int tileStart=0;tileStart<dataLength;tileStart+=tileLength) {
          int tileEnd=tileStart+Math.min(tileLength,dataLength-tileStart);
          for (int lane=0;lane<dist;lane++) {
            int firstPos=tileStart+lane+((tileStart==0)?dist:0);
            for (int pos=firstPos;pos<tileEnd;pos+=dist)
              dst[dstStart+pos]=src[srcIdx++];
          }
        }
      } else if (coding == DELTA_CODING) {
        if (dist == 8) {
          srcIdx = inverseBucketedDelta8(src, dst, dstStart, dataLength, srcIdx);
        } else {
          for (int tileStart=0;tileStart<dataLength;tileStart+=tileLength) {
            int tileEnd=tileStart+Math.min(tileLength,dataLength-tileStart);
            for (int lane=0;lane<dist;lane++) {
              int pos=tileStart+lane+((tileStart==0)?dist:0);
              if (pos>=tileEnd) continue;
              int acc=dst[dstStart+pos-dist]&0xFF;
              for (;pos+3*dist<tileEnd;pos+=4*dist) {
                int v0=src[srcIdx+0]&0xFF;
                int v1=src[srcIdx+1]&0xFF;
                int v2=src[srcIdx+2]&0xFF;
                int v3=src[srcIdx+3]&0xFF;
                acc=(acc+((v0 >>> 1)^-(v0&1)))&0xFF;
                dst[dstStart+pos+0*dist]=(byte) acc;
                acc=(acc+((v1 >>> 1)^-(v1&1)))&0xFF;
                dst[dstStart+pos+1*dist]=(byte) acc;
                acc=(acc+((v2 >>> 1)^-(v2&1)))&0xFF;
                dst[dstStart+pos+2*dist]=(byte) acc;
                acc=(acc+((v3 >>> 1)^-(v3&1)))&0xFF;
                dst[dstStart+pos+3*dist]=(byte) acc;
                srcIdx+=4;
              }
              for (;pos<tileEnd;pos+=dist) {
                int v=src[srcIdx++]&0xFF;
                acc=(acc+((v >>> 1)^-(v&1)))&0xFF;
                dst[dstStart+pos]=(byte) acc;
              }
            }
          }
        }
      } else {
        for (int tileStart=0;tileStart<dataLength;tileStart+=tileLength) {
          int tileEnd=tileStart+Math.min(tileLength,dataLength-tileStart);
          for (int lane=0;lane<dist;lane++) {
            int firstPos=tileStart+lane+((tileStart==0)?dist:0);
            for (int pos=firstPos;pos<tileEnd;pos+=dist)
              dst[dstStart+pos]=(byte) (src[srcIdx++]^dst[dstStart+pos-dist]);
          }
        }
      }
      dstIdx=dstStart+dataLength;
    } else if (coding == DELTA_CODING) {
      if (dist==16) {
        long prev0=Memory.LittleEndian.readLong64(dst,dstStart+0);
        long prev1=Memory.LittleEndian.readLong64(dst,dstStart+8);
        while (srcIdx+16<=srcEnd) {
          prev0=addBytesSwar64(prev0,unzigzagSwar64(Memory.LittleEndian.readLong64(src,srcIdx+0)));
          Memory.LittleEndian.writeLong64(dst,dstIdx+0,prev0);
          prev1=addBytesSwar64(prev1,unzigzagSwar64(Memory.LittleEndian.readLong64(src,srcIdx+8)));
          Memory.LittleEndian.writeLong64(dst,dstIdx+8,prev1);
          srcIdx+=16; dstIdx+=16;
        }
      } else if (dist==8) {
        long prev0=Memory.LittleEndian.readLong64(dst,dstStart+0);
        while (srcIdx+8<=srcEnd) {
          prev0=addBytesSwar64(prev0,unzigzagSwar64(Memory.LittleEndian.readLong64(src,srcIdx+0)));
          Memory.LittleEndian.writeLong64(dst,dstIdx+0,prev0);
          srcIdx+=8; dstIdx+=8;
        }
      } else if (dist==3) {
        int a0=dst[dstStart+0]&0xFF;
        int a1=dst[dstStart+1]&0xFF;
        int a2=dst[dstStart+2]&0xFF;
        while (srcIdx+6<=srcEnd) {
          int v0=src[srcIdx+0]&0xFF;
          int v1=src[srcIdx+1]&0xFF;
          int v2=src[srcIdx+2]&0xFF;
          int v3=src[srcIdx+3]&0xFF;
          int v4=src[srcIdx+4]&0xFF;
          int v5=src[srcIdx+5]&0xFF;
          a0=(a0+((v0 >>> 1)^-(v0&1)))&0xFF; dst[dstIdx+0]=(byte) a0;
          a1=(a1+((v1 >>> 1)^-(v1&1)))&0xFF; dst[dstIdx+1]=(byte) a1;
          a2=(a2+((v2 >>> 1)^-(v2&1)))&0xFF; dst[dstIdx+2]=(byte) a2;
          a0=(a0+((v3 >>> 1)^-(v3&1)))&0xFF; dst[dstIdx+3]=(byte) a0;
          a1=(a1+((v4 >>> 1)^-(v4&1)))&0xFF; dst[dstIdx+4]=(byte) a1;
          a2=(a2+((v5 >>> 1)^-(v5&1)))&0xFF; dst[dstIdx+5]=(byte) a2;
          srcIdx+=6;dstIdx+=6;
        }
      } else if (dist==1) {
        int a0=dst[dstStart+0]&0xFF;
        while (srcIdx+4<=srcEnd) {
          int v0=src[srcIdx+0]&0xFF;
          int v1=src[srcIdx+1]&0xFF;
          int v2=src[srcIdx+2]&0xFF;
          int v3=src[srcIdx+3]&0xFF;
          a0=(a0+((v0 >>> 1)^-(v0&1)))&0xFF; dst[dstIdx+0]=(byte) a0;
          a0=(a0+((v1 >>> 1)^-(v1&1)))&0xFF; dst[dstIdx+1]=(byte) a0;
          a0=(a0+((v2 >>> 1)^-(v2&1)))&0xFF; dst[dstIdx+2]=(byte) a0;
          a0=(a0+((v3 >>> 1)^-(v3&1)))&0xFF; dst[dstIdx+3]=(byte) a0;
          srcIdx+=4;dstIdx+=4;
        }
      }
      while (srcIdx<srcEnd) {
        int v=src[srcIdx++]&0xFF;
        dst[dstIdx]=(byte) (dst[dstIdx-dist]+((v >>> 1)^-(v&1)));
        dstIdx++;
      }
    } else {
      dstIdx=inverseXor(src,dst,srcIdx,srcEnd,dstIdx,dstEnd,dist);
      if (dstIdx<0) return false;
      srcIdx=srcEnd;
    }

    if (srcIdx != srcEnd)
      return false;

    input.index = srcIdx;
    output.index = dstIdx;
    return true;
  }

  /**
   * Returns the maximum encoded length, which includes some extra buffer for incompressible data.
   *
   * @param srcLength the source length
   * @return the maximum encoded length
   */
  @Override
  public int getMaxEncodedLength(int srcLength) {
    return srcLength + Math.max(64, (srcLength >> 4)); // limit expansion
  }
}
