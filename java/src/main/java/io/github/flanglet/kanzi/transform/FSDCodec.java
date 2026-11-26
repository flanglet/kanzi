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

  private static void sampleHistograms(byte[] src, int start, int count10, int count5, int[][] histo) {
    for (int s = 0; s < 3; s++) {
      int base = start + s * (2 * count5);
      int i = count10;
      int p16 = Memory.LittleEndian.readInt32(src, base + i - 16);
      int p12 = Memory.LittleEndian.readInt32(src, base + i - 12);
      int p8 = Memory.LittleEndian.readInt32(src, base + i - 8);
      int p4 = Memory.LittleEndian.readInt32(src, base + i - 4);
      for (; i + 4 <= count5; i += 4) {
        int cur = Memory.LittleEndian.readInt32(src, base + i);
        int x0 = cur;
        histo[0][(x0 >>> 0) & 0xFF]++;
        histo[0][(x0 >>> 8) & 0xFF]++;
        histo[0][(x0 >>> 16) & 0xFF]++;
        histo[0][(x0 >>> 24) & 0xFF]++;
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
        histo[0][(src[base+i]) & 0xFF]++;
        histo[1][(src[base+i] ^ src[base+i-1]) & 0xFF]++;
        histo[2][(src[base+i] ^ src[base+i-2]) & 0xFF]++;
        histo[3][(src[base+i] ^ src[base+i-3]) & 0xFF]++;
        histo[4][(src[base+i] ^ src[base+i-4]) & 0xFF]++;
        histo[5][(src[base+i] ^ src[base+i-8]) & 0xFF]++;
        histo[6][(src[base+i] ^ src[base+i-16]) & 0xFF]++;
      }
    }
  }

  private static int forwardBucketed(byte[] src, int start, byte[] dst, int dstIdx, int count, int dist) {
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
          long z0 = zigzagSwar64(Memory.LittleEndian.readLong64(src,start+pos+0), Memory.LittleEndian.readLong64(src,start+pos+-2));
          Memory.LittleEndian.writeInt32(dst,outs[0]+outIdx, ((int) ((z0 >>> 0) & 0xFF) << 0) | ((int) ((z0 >>> 16) & 0xFF) << 8) | ((int) ((z0 >>> 32) & 0xFF) << 16) | ((int) ((z0 >>> 48) & 0xFF) << 24));
          Memory.LittleEndian.writeInt32(dst,outs[1]+outIdx, ((int) ((z0 >>> 8) & 0xFF) << 0) | ((int) ((z0 >>> 24) & 0xFF) << 8) | ((int) ((z0 >>> 40) & 0xFF) << 16) | ((int) ((z0 >>> 56) & 0xFF) << 24));
        }
      } else if (dist == 4) {
        for (; pos+16<=tileEnd; pos+=16, outIdx+=4) {
          long z0 = zigzagSwar64(Memory.LittleEndian.readLong64(src,start+pos+0), Memory.LittleEndian.readLong64(src,start+pos+-4));
          long z1 = zigzagSwar64(Memory.LittleEndian.readLong64(src,start+pos+8), Memory.LittleEndian.readLong64(src,start+pos+4));
          Memory.LittleEndian.writeInt32(dst,outs[0]+outIdx, ((int) ((z0 >>> 0) & 0xFF) << 0) | ((int) ((z0 >>> 32) & 0xFF) << 8) | ((int) ((z1 >>> 0) & 0xFF) << 16) | ((int) ((z1 >>> 32) & 0xFF) << 24));
          Memory.LittleEndian.writeInt32(dst,outs[1]+outIdx, ((int) ((z0 >>> 8) & 0xFF) << 0) | ((int) ((z0 >>> 40) & 0xFF) << 8) | ((int) ((z1 >>> 8) & 0xFF) << 16) | ((int) ((z1 >>> 40) & 0xFF) << 24));
          Memory.LittleEndian.writeInt32(dst,outs[2]+outIdx, ((int) ((z0 >>> 16) & 0xFF) << 0) | ((int) ((z0 >>> 48) & 0xFF) << 8) | ((int) ((z1 >>> 16) & 0xFF) << 16) | ((int) ((z1 >>> 48) & 0xFF) << 24));
          Memory.LittleEndian.writeInt32(dst,outs[3]+outIdx, ((int) ((z0 >>> 24) & 0xFF) << 0) | ((int) ((z0 >>> 56) & 0xFF) << 8) | ((int) ((z1 >>> 24) & 0xFF) << 16) | ((int) ((z1 >>> 56) & 0xFF) << 24));
        }
      } else if (dist == 8) {
        for (; pos+8<=tileEnd; pos+=8, outIdx+=1) {
          long z0 = zigzagSwar64(Memory.LittleEndian.readLong64(src,start+pos+0), Memory.LittleEndian.readLong64(src,start+pos+-8));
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
        dst[outs[lane]+idxs[lane]++] = zigzagByte(src[start+pos],src[start+pos-dist]);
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
    this.bsVersion = 7;
  }

  /**
   * Constructor with a context map.
   *
   * @param ctx the context map
   */
  public FSDCodec(Map<String, Object> ctx) {
    this.ctx = ctx;
    this.bsVersion = (ctx == null) ? 7 : (int) ctx.getOrDefault("bsVersion", 7);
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

    if (this.ctx != null) {
      Global.DataType dt =
          (Global.DataType) this.ctx.getOrDefault("dataType", Global.DataType.UNDEFINED);

      if ((dt != Global.DataType.UNDEFINED) && (dt != Global.DataType.MULTIMEDIA)
          && (dt != Global.DataType.BIN))
        return false;
    }

    final int magic = Magic.getType(input.array, input.index);

    // Skip detection except for a few candidate types
    switch (magic) {
      case Magic.BMP_MAGIC:
      case Magic.RIFF_MAGIC:
      case Magic.PBM_MAGIC:
      case Magic.PGM_MAGIC:
      case Magic.PPM_MAGIC:
      case Magic.NO_MAGIC:
        break;
      default:
        return false;
    }

    final byte[] src = input.array;
    final byte[] dst = output.array;
    final int count10 = count / 10;
    final int count5 = 2 * count10; // count5=count/5 does not guarantee count5=2*count10 !
    final int[][] histo = new int[7][256];
    sampleHistograms(src, input.index, count10, count5, histo);

    // Find if entropy is lower post transform
    int[] ent = new int[7];
    int minIdx = 0;

    for (int i = 0; i < ent.length; i++) {
      ent[i] = Global.computeFirstOrderEntropy1024(3 * count10, histo[i]);

      if (ent[i] < ent[minIdx])
        minIdx = i;
    }

    // If not better, quick exit
    if (ent[minIdx] >= ent[0]) {
      if (this.ctx != null)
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
      dstIdx = forwardBucketed(src,input.index,dst,dstIdx,count,dist);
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
    int start1=output.index+count5;
    int start2=output.index+3*count5;
    int oi=0;
    for (;oi+4<=count10;oi+=4) {
      int v1=Memory.LittleEndian.readInt32(dst,start1+oi);
      int v2=Memory.LittleEndian.readInt32(dst,start2+oi);
      histo[1][(v1 >>> 0) & 0xFF]++;
      histo[2][(v1 >>> 8) & 0xFF]++;
      histo[1][(v1 >>> 16) & 0xFF]++;
      histo[2][(v1 >>> 24) & 0xFF]++;
      histo[1][(v2 >>> 0) & 0xFF]++;
      histo[2][(v2 >>> 8) & 0xFF]++;
      histo[1][(v2 >>> 16) & 0xFF]++;
      histo[2][(v2 >>> 24) & 0xFF]++;
    }
    for (;oi<count10;oi++) {
      histo[1][dst[start1+oi]&0xFF]++;
      histo[2][dst[start2+oi]&0xFF]++;
    }
    for (int b=0;b<256;b++) histo[1][b]+=histo[2][b];

    final int entropy = Global.computeFirstOrderEntropy1024(count5, histo[1]);

    if (entropy * 100 >= ent[0] * 99) {
      if (this.ctx != null)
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

    if ((this.bsVersion >= 7) ? ((modeValue & ~3) != 0) : (modeValue > 1))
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
      if (coding == DELTA_CODING) {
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
