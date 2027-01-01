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

import java.util.Map;
import io.github.flanglet.kanzi.ByteTransform;
import io.github.flanglet.kanzi.Global;
import io.github.flanglet.kanzi.Magic;
import io.github.flanglet.kanzi.Memory.BigEndian;
import io.github.flanglet.kanzi.Memory.LittleEndian;
import io.github.flanglet.kanzi.SliceByteArray;


/**
 * EXECodec is a codec for processing executable files. It identifies and processes x86 and ARM64
 * instructions to transform relative addresses into absolute addresses and vice versa. This helps
 * in compressing the executable files more efficiently.
 */
public class EXECodec implements ByteTransform {
  private static final byte X86_MASK_JUMP = (byte) 0xFE;
  private static final byte X86_INSTRUCTION_JUMP = (byte) 0xE8;
  private static final byte X86_INSTRUCTION_JCC = (byte) 0x80;
  private static final byte X86_TWO_BYTE_PREFIX = (byte) 0x0F;
  private static final byte X86_MASK_JCC = (byte) 0xF0;
  private static final byte X86_ESCAPE = (byte) 0x9B;
  private static final byte NOT_EXE = (byte) 0x80;
  private static final byte X86 = (byte) 0x40;
  private static final byte ARM64 = (byte) 0x20;
  private static final byte MASK_DT = (byte) 0x0F;
  private static final int X86_ADDR_MASK = (1 << 24) - 1;
  private static final int MASK_ADDRESS = 0xF0F0F0F0;
  private static final int ARM_B_ADDR_MASK = (1 << 26) - 1;
  private static final int ARM_B_OPCODE_MASK = 0xFFFFFFFF ^ ARM_B_ADDR_MASK;
  private static final int ARM_B_ADDR_SGN_MASK = 1 << 25;
  private static final int ARM_OPCODE_B = 0x14000000; // 6 bit opcode
  private static final int ARM_OPCODE_BL = 0x94000000; // 6 bit opcode
  private static final int ARM_CB_REG_BITS = 5; // lowest bits for register
  private static final int ARM_CB_ADDR_MASK = 0x00FFFFE0;
  private static final int ARM_CB_ADDR_SGN_MASK = 1 << 18;
  private static final int ARM_CB_OPCODE_MASK = 0x7F000000;
  private static final int ARM_OPCODE_CBZ = 0x34000000; // 8 bit opcode
  private static final int ARM_OPCODE_CBNZ = 0x35000000; // 8 bit opcode
  private static final int WIN_PE = 0x00004550;
  private static final int WIN_X86_ARCH = 0x014C;
  private static final int WIN_AMD64_ARCH = 0x8664;
  private static final int WIN_ARM64_ARCH = 0xAA64;
  private static final int ELF_X86_ARCH = 0x03;
  private static final int ELF_AMD64_ARCH = 0x3E;
  private static final int ELF_ARM64_ARCH = 0xB7;
  private static final int MAC_AMD64_ARCH = 0x1000007;
  private static final int MAC_ARM64_ARCH = 0x100000C;
  private static final int MAC_MH_EXECUTE = 0x02;
  private static final int MAC_LC_SEGMENT = 0x01;
  private static final int MAC_LC_SEGMENT64 = 0x19;
  private static final int MIN_BLOCK_SIZE = 4096;
  private static final int MAX_BLOCK_SIZE = (1 << (26 + 2)) - 1; // max offset << 2

  private Map<String, Object> ctx;
  private int codeStart;
  private int codeEnd;
  private int arch;
  private final boolean isBsVersion2;

  /**
   * Default constructor.
   */
  public EXECodec() {
    this.isBsVersion2 = false;
  }

  /**
   * Constructor with a context map.
   *
   * @param ctx the context map
   */
  public EXECodec(Map<String, Object> ctx) {
    this.ctx = ctx;
    int bsVersion = 4;

    if (this.ctx != null)
      bsVersion = (Integer) ctx.getOrDefault("bsVersion", 4);

    this.isBsVersion2 = bsVersion < 3;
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

    if ((input.length < MIN_BLOCK_SIZE) || (input.length > MAX_BLOCK_SIZE))
      return false;

    if (input.array == output.array)
      return false;

    final int count = input.length;

    if (output.length - output.index < getMaxEncodedLength(count))
      return false;

    if (this.ctx != null) {
      Global.DataType dt =
          (Global.DataType) this.ctx.getOrDefault("dataType", Global.DataType.UNDEFINED);

      if ((dt != Global.DataType.UNDEFINED) && (dt != Global.DataType.EXE)
          && (dt != Global.DataType.BIN))
        return false;
    }

    this.codeStart = input.index;
    this.codeEnd = input.index + count;
    byte mode = detectType(input.array, input.index, count);

    if ((mode & NOT_EXE) != 0)
      return false;

    mode &= ~MASK_DT;
    boolean res;

    if (mode == X86)
      res = this.forwardX86(input, output);
    else if (mode == ARM64)
      res = this.forwardARM(input, output);
    else
      return false;

    if ((res == true) && (this.ctx != null))
      this.ctx.put("dataType", Global.DataType.EXE);

    return res;
  }

  private boolean forwardX86(SliceByteArray input, SliceByteArray output) {
    final byte[] src = input.array;
    final byte[] dst = output.array;
    dst[output.index] = X86;
    int srcIdx = input.index + this.codeStart;
    int dstIdx = output.index + 9;
    final int dstEnd = output.length - 5;
    boolean boundaryReached = false;
    int matches = 0;

    if ((codeStart < input.index) || (codeStart > output.length) || (dstIdx + codeStart > output.length))
       return false;

    if ((this.codeEnd < codeStart) || (this.codeEnd > output.length))
       return false;

    if (this.codeStart > input.index) {
      System.arraycopy(src, input.index, dst, dstIdx, this.codeStart - input.index);
      dstIdx += (this.codeStart - input.index);
    }

    // Estimate distinct offsets and targets with the same 16-bit hash.
    // Relocated copies of code can share offsets but have different targets.
    final int hash = 0x9E3779B1;
    final int[] relative = new int[1 << 11];
    final int[] absolute = new int[1 << 11];

    while ((srcIdx < this.codeEnd) && (dstIdx < dstEnd)) {
      if ((this.codeEnd - srcIdx >= 8) && (dstEnd - dstIdx >= 8) && !exeHasSpecial(LittleEndian.readLong64(src, srcIdx))) {
        System.arraycopy(src, srcIdx, dst, dstIdx, 8);
        srcIdx += 8;
        dstIdx += 8;
        continue;
      }
      if (src[srcIdx] == X86_TWO_BYTE_PREFIX) {
        if (srcIdx + 1 >= codeEnd) {
           boundaryReached = true;
           break;
        }

        if ((src[srcIdx + 1] & X86_MASK_JCC) == X86_INSTRUCTION_JCC) {
          if (srcIdx + 5 >= codeEnd) {
            boundaryReached = true;
            break;
          }
        }

        dst[dstIdx++] = src[srcIdx++];

        if ((src[srcIdx] & X86_MASK_JCC) != X86_INSTRUCTION_JCC) {
          // Not a relative jump
          if (src[srcIdx] == X86_ESCAPE)
            dst[dstIdx++] = X86_ESCAPE;

          dst[dstIdx++] = src[srcIdx++];
          continue;
        }

        if (srcIdx + 4 >= codeEnd) {
          boundaryReached = true;
          break;
        }
      } else if ((src[srcIdx] & X86_MASK_JUMP) != X86_INSTRUCTION_JUMP) {
        // Not a relative call
        if (src[srcIdx] == X86_ESCAPE)
          dst[dstIdx++] = X86_ESCAPE;

        dst[dstIdx++] = src[srcIdx++];
        continue;
      } else if (srcIdx + 4 >= codeEnd) {
        boundaryReached = true;
        break;
      }

      // Current instruction is a jump/call.
      final int sgn = src[srcIdx + 4] & 0xFF;
      final int offset = LittleEndian.readInt32(src, srcIdx + 1);

      // False positive?
      if (((sgn != 0) && (sgn != 0xFF)) || (offset == 0xFF000000)) {
        dst[dstIdx++] = X86_ESCAPE;
        dst[dstIdx++] = src[srcIdx++];
        continue;
      }

      // Absolute target address = srcIdx + 5 + offset. Let us ignore the +5
      final int addr = srcIdx + ((sgn == 0) ? offset : -(-offset & X86_ADDR_MASK));
      final int h1 = (offset * hash) >>> 16;
      final int h2 = (addr * hash) >>> 16;
      relative[h1 >>> 5] |= 1 << (h1 & 31);
      absolute[h2 >>> 5] |= 1 << (h2 & 31);
      dst[dstIdx++] = src[srcIdx++];
      BigEndian.writeInt32(dst, dstIdx, addr ^ MASK_ADDRESS);
      srcIdx += 4;
      dstIdx += 4;
      matches++;
    }

    final int count = input.length;

    if ((matches < 16) || ((srcIdx < this.codeEnd) && (boundaryReached == false)))
      return false;

    if (dstIdx + (count - srcIdx) > dstEnd)
      return false;

    LittleEndian.writeInt32(dst, 1, this.codeStart - input.index);
    LittleEndian.writeInt32(dst, 5, dstIdx - input.index);
    final int end = input.length + input.index;
    System.arraycopy(src, srcIdx, dst, dstIdx, end - srcIdx);
    dstIdx += (end - srcIdx);

    // Cap expansion due to false positives
    if (dstIdx > count + (count / 50))
      return false;

    // Reject conversions that make addresses less repetitive. Ignore small
    // occupancy differences, especially when both bitmaps are nearly full.
    int relativeCount = 0;
    int absoluteCount = 0;

    for (int i = 0; i < relative.length; i++) {
      relativeCount += Integer.bitCount(relative[i]);
      absoluteCount += Integer.bitCount(absolute[i]);
    }

    if (absoluteCount > relativeCount + 256)
      return false;

    input.index = end;
    output.index = dstIdx;
    return true;
  }

  private boolean forwardARM(SliceByteArray input, SliceByteArray output) {
    final byte[] src = input.array;
    final byte[] dst = output.array;
    dst[output.index] = ARM64;
    int srcIdx = input.index + this.codeStart;
    int dstIdx = output.index + 9;
    final int dstEnd = output.length - 8;
    int matches = 0;

    if (this.codeStart > input.index) {
      System.arraycopy(src, input.index, dst, dstIdx, this.codeStart - input.index);
      dstIdx += (this.codeStart - input.index);
    }

    while ((srcIdx + 4 <= this.codeEnd) && (dstIdx < dstEnd)) {
      final int instr = LittleEndian.readInt32(src, srcIdx);
      final int opcode1 = instr & ARM_B_OPCODE_MASK;
      // final int opcode2 = instr & ARM_CB_OPCODE_MASK;
      boolean isBL = (opcode1 == ARM_OPCODE_B) || (opcode1 == ARM_OPCODE_BL); // unconditional jump
      boolean isCB = false; // disable for now ... isCB = (opcode2 == ARM_OPCODE_CBZ) || (opcode2 ==
                            // ARM_OPCODE_CBNZ); // conditional jump

      if (!isBL && !isCB) {
        // Not a relative jump
        dst[dstIdx] = src[srcIdx];
        dst[dstIdx + 1] = src[srcIdx + 1];
        dst[dstIdx + 2] = src[srcIdx + 2];
        dst[dstIdx + 3] = src[srcIdx + 3];
        srcIdx += 4;
        dstIdx += 4;
        continue;
      }

      int addr, val;

      if (isBL) {
        // opcode(6) + sgn(1) + offset(25)
        // Absolute target address = srcIdx +/- (offset*4)
        final int offset = instr & ARM_B_ADDR_MASK;
        final int sgn = instr & ARM_B_ADDR_SGN_MASK;
        addr = srcIdx + 4 * ((sgn == 0) ? offset : ARM_B_OPCODE_MASK | offset);

        if (addr < 0)
          addr = 0;

        val = opcode1 | (addr >> 2);
      } else { // isCB == true
        // opcode(8) + sgn(1) + offset(18) + register(5)
        // Absolute target address = srcIdx +/- (offset*4)
        final int offset = (instr & ARM_CB_ADDR_MASK) >> ARM_CB_REG_BITS;
        final int sgn = instr & ARM_CB_ADDR_SGN_MASK;
        addr = srcIdx + 4 * ((sgn == 0) ? offset : 0xFFFC0000 | offset);

        if (addr < 0)
          addr = 0;

        val = (instr & ~ARM_CB_ADDR_MASK) | ((addr >> 2) << ARM_CB_REG_BITS);
      }

      if (addr == 0) {
        LittleEndian.writeInt32(dst, dstIdx, val); // 0 address as escape
        dst[dstIdx + 4] = src[srcIdx];
        dst[dstIdx + 5] = src[srcIdx + 1];
        dst[dstIdx + 6] = src[srcIdx + 2];
        dst[dstIdx + 7] = src[srcIdx + 3];
        srcIdx += 4;
        dstIdx += 8;
        continue;
      }

      LittleEndian.writeInt32(dst, dstIdx, val);
      srcIdx += 4;
      dstIdx += 4;
      matches++;
    }

    final int count = input.length;

    if ((matches < 16) || ((srcIdx + 4 <= this.codeEnd) && (dstIdx >= dstEnd)))
      return false;

    if (dstIdx + (count - srcIdx) > dstEnd)
      return false;

    LittleEndian.writeInt32(dst, 1, this.codeStart - input.index);
    LittleEndian.writeInt32(dst, 5, dstIdx - input.index);
    final int end = input.length + input.index;
    System.arraycopy(src, srcIdx, dst, dstIdx, end - srcIdx);
    dstIdx += (end - srcIdx);

    // Cap expansion due to false positives
    if (dstIdx > count + (count / 50))
      return false;

    input.index = end;
    output.index = dstIdx;
    return true;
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

    // Old format
    if (this.isBsVersion2)
      return inverseV2(input, output);

    if (input.length < 9)
      return false;

    byte mode = input.array[input.index];

    if (mode == X86)
      return inverseX86(input, output);

    if (mode == ARM64)
      return inverseARM(input, output);

    return false;
  }

  private boolean inverseX86(SliceByteArray input, SliceByteArray output) {
    final byte[] src = input.array;
    final byte[] dst = output.array;
    final int end = input.length + input.index;
    int srcIdx = input.index + 9;
    int dstIdx = output.index;
    this.codeStart = input.index + LittleEndian.readInt32(src, input.index + 1);
    this.codeEnd = input.index + LittleEndian.readInt32(src, input.index + 5);

    if ((this.codeStart < input.index) || (this.codeEnd < srcIdx) || (this.codeEnd > end)
        || (this.codeStart > this.codeEnd - 9) || (this.codeStart - input.index > output.length - dstIdx))
      return false;

    if (this.codeStart > input.index) {
      System.arraycopy(src, input.index + 9, dst, dstIdx, this.codeStart - input.index);
      srcIdx += (this.codeStart - input.index);
      dstIdx += (this.codeStart - input.index);
    }

    while (srcIdx < this.codeEnd) {
      if ((this.codeEnd - srcIdx >= 8) && (output.length - dstIdx >= 8) && !exeHasSpecial(LittleEndian.readLong64(src, srcIdx))) {
        System.arraycopy(src, srcIdx, dst, dstIdx, 8);
        srcIdx += 8;
        dstIdx += 8;
        continue;
      }
      if (src[srcIdx] == X86_TWO_BYTE_PREFIX) {
        if (srcIdx + 1 >= this.codeEnd) {
          // Accept legacy streams where a trailing 0x0F was emitted in
          // the code section and the remaining bytes were copied as tail.
          if (dstIdx >= output.length)
            return false;

          dst[dstIdx++] = src[srcIdx++];
          break;
        }

        if (dstIdx >= output.length)
          return false;

        dst[dstIdx++] = src[srcIdx++];

        if ((src[srcIdx] & X86_MASK_JCC) != X86_INSTRUCTION_JCC) {
          // Not a relative jump
          if (src[srcIdx] == X86_ESCAPE) {
            srcIdx++;

            if (srcIdx >= this.codeEnd)
              return false;
          }

          if (dstIdx >= output.length)
            return false;

          dst[dstIdx++] = src[srcIdx++];
          continue;
        }
      } else if ((src[srcIdx] & X86_MASK_JUMP) != X86_INSTRUCTION_JUMP) {
        // Not a relative call
        if (src[srcIdx] == X86_ESCAPE) {
          srcIdx++;

          if (srcIdx >= this.codeEnd)
            return false;
        }

        if (dstIdx >= output.length)
          return false;

        dst[dstIdx++] = src[srcIdx++];
        continue;
      }

      if (srcIdx + 4 >= this.codeEnd)
        return false;

      if (dstIdx + 5 > output.length)
        return false;

      // Current instruction is a jump/call. Decode absolute address
      final int addr = BigEndian.readInt32(src, srcIdx + 1) ^ MASK_ADDRESS;
      final long offset = (long) addr - dstIdx;
      final int encodedOffset = (offset >= 0) ? (int) offset : -(int) ((-offset) & X86_ADDR_MASK);
      dst[dstIdx++] = src[srcIdx++];
      LittleEndian.writeInt32(dst, dstIdx, encodedOffset);
      srcIdx += 4;
      dstIdx += 4;
    }

    if (dstIdx + (end - srcIdx) > output.length)
      return false;

    System.arraycopy(src, srcIdx, dst, dstIdx, end - srcIdx);
    dstIdx += (end - srcIdx);
    input.index = end;
    output.index = dstIdx;
    return true;
  }

  // Decompress bitstream format < 3
  private boolean inverseV2(SliceByteArray input, SliceByteArray output) {
    if (input.length == 0)
      return true;

    if (input.array == output.array)
      return false;

    final int count = input.length;

    if (input.index + count > input.array.length)
      return false;

    if (output.index + count > output.length)
      return false;

    // Aliasing
    final byte[] src = input.array;
    final byte[] dst = output.array;
    int srcIdx = input.index;
    int dstIdx = output.index;
    final int srcEnd = input.index + count;
    final int end = srcEnd - 8;

    while (srcIdx < end) {
      dst[dstIdx++] = src[srcIdx++];

      // Relative jump?
      if ((src[srcIdx - 1] & X86_MASK_JUMP) != X86_INSTRUCTION_JUMP)
        continue;

      if ((src[srcIdx] & 0xFF) == 0xF5) {
        // Not an encoded address. Skip escape symbol
        srcIdx++;
        continue;
      }

      final int sgn = src[srcIdx] - 1;

      // Invalid sign of jump address difference => false positive?
      if ((sgn != 0) && (sgn != -1))
        continue;

      int addr = (0xFF & (MASK_ADDRESS ^ src[srcIdx + 3]))
          | ((0xFF & (MASK_ADDRESS ^ src[srcIdx + 2])) << 8)
          | ((0xFF & (MASK_ADDRESS ^ src[srcIdx + 1])) << 16) | ((0xFF & sgn) << 24);

      addr -= dstIdx;
      dst[dstIdx] = (byte) addr;
      dst[dstIdx + 1] = (byte) (addr >> 8);
      dst[dstIdx + 2] = (byte) (addr >> 16);
      dst[dstIdx + 3] = (byte) sgn;
      srcIdx += 4;
      dstIdx += 4;
    }

    while (srcIdx < srcEnd)
      dst[dstIdx++] = src[srcIdx++];

    input.index = srcIdx;
    output.index = dstIdx;
    return true;
  }

  private boolean inverseARM(SliceByteArray input, SliceByteArray output) {
    final byte[] src = input.array;
    final byte[] dst = output.array;
    final int end = input.length + input.index;
    int srcIdx = input.index + 9;
    int dstIdx = output.index;
    this.codeStart = input.index + LittleEndian.readInt32(src, input.index + 1);
    this.codeEnd = input.index + LittleEndian.readInt32(src, input.index + 5);

    if ((this.codeStart < input.index) || (this.codeEnd < srcIdx) || (this.codeEnd > end)
        || (this.codeStart > this.codeEnd - 9) || (this.codeStart - input.index > output.length - dstIdx))
      return false;

    if (this.codeStart > input.index) {
      System.arraycopy(src, input.index + 9, dst, dstIdx, this.codeStart - input.index);
      dstIdx += (this.codeStart - input.index);
      srcIdx += (this.codeStart - input.index);
    }

    while (srcIdx < this.codeEnd) {
      if (srcIdx + 4 > this.codeEnd)
        return false;

      if (dstIdx + 4 > output.length)
        return false;

      final int instr = LittleEndian.readInt32(src, srcIdx);
      final int opcode1 = instr & ARM_B_OPCODE_MASK;
      // final int opcode2 = instr & ARM_CB_OPCODE_MASK;
      boolean isBL = (opcode1 == ARM_OPCODE_B) || (opcode1 == ARM_OPCODE_BL); // unconditional jump
      boolean isCB = false; // disable for now ... isCB = (opcode2 == ARM_OPCODE_CBZ) || (opcode2 ==
                            // ARM_OPCODE_CBNZ); // conditional jump

      if (!isBL && !isCB) {
        // Not a relative jump
        dst[dstIdx] = src[srcIdx];
        dst[dstIdx + 1] = src[srcIdx + 1];
        dst[dstIdx + 2] = src[srcIdx + 2];
        dst[dstIdx + 3] = src[srcIdx + 3];
        srcIdx += 4;
        dstIdx += 4;
        continue;
      }

      // Decode absolute address
      int val, addr;

      if (isBL) {
        addr = (instr & ARM_B_ADDR_MASK) << 2;
        final int offset = (addr - dstIdx) >> 2;
        val = opcode1 | (offset & ARM_B_ADDR_MASK);
      } else {
        addr = ((instr & ARM_CB_ADDR_MASK) >> ARM_CB_REG_BITS) << 2;
        final int offset = (addr - dstIdx) >> 2;
        val = (instr & ~ARM_CB_ADDR_MASK) | (offset << ARM_CB_REG_BITS);
      }

      if (addr == 0) {
        if (srcIdx + 8 > this.codeEnd)
          return false;

        dst[dstIdx] = src[srcIdx + 4];
        dst[dstIdx + 1] = src[srcIdx + 5];
        dst[dstIdx + 2] = src[srcIdx + 6];
        dst[dstIdx + 3] = src[srcIdx + 7];
        srcIdx += 8;
        dstIdx += 4;
        continue;
      }

      LittleEndian.writeInt32(dst, dstIdx, val);
      srcIdx += 4;
      dstIdx += 4;
    }

    if (dstIdx + (end - srcIdx) > output.length)
      return false;

    System.arraycopy(src, srcIdx, dst, dstIdx, end - srcIdx);
    dstIdx += (end - srcIdx);
    input.index = end;
    output.index = dstIdx;
    return true;
  }

  /**
   * Returns the maximum encoded length, which includes some extra buffer for incompressible data.
   *
   * @param srcLen the source length
   * @return the maximum encoded length
   */
  @Override
  public int getMaxEncodedLength(int srcLen) {
    // Allocate some extra buffer for incompressible data.
    return (srcLen <= 256) ? srcLen + 32 : srcLen + srcLen / 8;
  }

  private static boolean exeHasSpecial(long word) {
    final long ones = 0x0101010101010101L;
    final long high = 0x8080808080808080L;
    final long a = word ^ 0x0F0F0F0F0F0F0F0FL;
    final long b = word ^ 0x9B9B9B9B9B9B9B9BL;
    final long c = (word & 0xFEFEFEFEFEFEFEFEL) ^ 0xE8E8E8E8E8E8E8E8L;
    return (((a - ones) & ~a & high) | ((b - ones) & ~b & high) | ((c - ones) & ~c & high)) != 0;
  }

  private static boolean containsByte(byte[] src, int start, int end, byte value) {
    for (int i = start; i < end; i++) {
      if (src[i] == value)
        return true;
    }

    return false;
  }

  /**
   * Detects the type of executable (x86 or ARM64) based on the provided byte array.
   *
   * @param src the source byte array
   * @param start the start index in the byte array
   * @param count the number of bytes to check
   * @return a byte indicating the type of executable
   */
  private byte detectType(byte[] src, int start, int count) {
    // Let us check the first bytes ... but this may not be the first block
    // Best effort
    final int magic = Magic.getType(src, start);
    this.arch = 0;
    final int blockSize = start + count;

    if (this.parseHeader(src, start, count, magic)) {
      if ((this.codeStart < start) || (this.codeStart > blockSize) || (this.codeEnd < this.codeStart)
          || (this.codeEnd > blockSize))
        return (byte) (NOT_EXE | Global.DataType.UNDEFINED.ordinal());

      if ((this.arch == ELF_X86_ARCH) || (this.arch == ELF_AMD64_ARCH))
        return X86;

      if ((this.arch == WIN_X86_ARCH) || (this.arch == WIN_AMD64_ARCH))
        return X86;

      if (this.arch == MAC_AMD64_ARCH)
        return X86;

      if ((this.arch == ELF_ARM64_ARCH) || (this.arch == WIN_ARM64_ARCH))
        return ARM64;

      if (this.arch == MAC_ARM64_ARCH)
        return ARM64;
    }

    if ((this.codeStart < start) || (this.codeStart > blockSize) || (this.codeEnd < this.codeStart)
        || (this.codeEnd > blockSize))
      return (byte) (NOT_EXE | Global.DataType.UNDEFINED.ordinal());

    if (count <= 0)
      return (byte) (NOT_EXE | Global.DataType.UNDEFINED.ordinal());

    int jumpsX86 = 0;
    int jumpsARM64 = 0;
    int[] histo = new int[256];
    final int end = start + count;

    // The opcode scan skips bytes after an x86 0x0F prefix. Without that prefix,
    // a plain histogram preserves the data type passed to subsequent transforms.
    // If either 0x00 or 0xFF is absent, its minimum frequency cannot be met.
    if ((count >= 16384) && !containsByte(src, start, end, X86_TWO_BYTE_PREFIX)
        && (!containsByte(src, start, end, (byte) 0) || !containsByte(src, start, end, (byte) 0xFF))) {
      Global.computeHistogramOrder0(src, start, end, histo, false);
      return (byte) (NOT_EXE | Global.detectSimpleType(count, histo).ordinal());
    }

    for (int i = start; i < end; i++) {
      if (((i & 3) == 0) && (end - i >= 8) && !exeHasSpecial(LittleEndian.readLong64(src, i))) {
        for (int j = 0; j < 8; j++)
          histo[src[i + j] & 0xFF]++;
        for (int j = 0; j < 8; j += 4) {
          final int instr = LittleEndian.readInt32(src, i + j);
          final int opcode = instr & ARM_B_OPCODE_MASK;
          final int cbOpcode = instr & ARM_CB_OPCODE_MASK;
          if ((opcode == ARM_OPCODE_B) || (opcode == ARM_OPCODE_BL)
              || (cbOpcode == ARM_OPCODE_CBZ) || (cbOpcode == ARM_OPCODE_CBNZ))
            jumpsARM64++;
        }
        i += 7;
        continue;
      }
      histo[src[i] & 0xFF]++;

      // X86
      if ((i + 4 < end) && ((src[i] & X86_MASK_JUMP) == X86_INSTRUCTION_JUMP)) {
        /* `src[i + 4] == 0xFF` is equal to `(byte)(-1) == 255` which is always false!`
        * `& 0xFF` promotes the byte to an unsigned value in 0..255
        * */
        int b = src[i + 4] & 0xFF;

        if (b == 0 || b == 0xFF) {
          // Count relative jumps (CALL = E8/ JUMP = E9 .. .. .. 00/FF)
          jumpsX86++;
        }
      } else if ((src[i] == X86_TWO_BYTE_PREFIX) && (i + 1 < end)) {
        int j = i + 1;

        if (((src[j] == 0x38) || (src[j] == 0x3A)) && (j + 1 < end))
          j++;

        // Count relative conditional jumps (0x0F 0x8?)
        // Only count those with 16/32 offsets
        if ((src[j] & X86_MASK_JCC) == X86_INSTRUCTION_JCC) {
          jumpsX86++;
          i = j;
        } else {
          i = j;
        }
      }

      // ARM
      if (((i & 3) != 0) || (i + 4 > end))
        continue;

      final int instr = LittleEndian.readInt32(src, i);
      final int opcode1 = instr & ARM_B_OPCODE_MASK;
      final int opcode2 = instr & ARM_CB_OPCODE_MASK;

      if ((opcode1 == ARM_OPCODE_B) || (opcode1 == ARM_OPCODE_BL) || (opcode2 == ARM_OPCODE_CBZ)
          || (opcode2 == ARM_OPCODE_CBNZ))
        jumpsARM64++;
    }

    Global.DataType dt = Global.detectSimpleType(count, histo);

    if (dt != Global.DataType.BIN)
      return (byte) (NOT_EXE | dt.ordinal());

    // Filter out (some/many) multimedia files
    int smallVals = 0;

    for (int i = 0; i < 16; i++)
      smallVals += histo[i];

    if ((histo[0] < (count / 10)) || (smallVals > (count / 2)) || (histo[255] < (count / 100)))
      return (byte) (NOT_EXE | dt.ordinal());

    // Ad-hoc thresholds
    if (jumpsX86 >= (count / 200))
      return X86;

    if (jumpsARM64 >= (count / 200))
      return ARM64;

    // Number of jump instructions too small => either not an exe or not worth the change, skip.
    return (byte) (NOT_EXE | dt.ordinal());
  }

  /**
   * Sets the absolute code range from a relative range in the current block.
   *
   * @param start the start index of the current block
   * @param count the number of bytes in the current block
   * @param rangeStart the relative start of the code range
   * @param rangeLength the length of the code range
   * @param updateStart whether to update the code start unconditionally
   * @return true if the range is valid, false otherwise
   */
  private boolean setCodeRange(int start, int count, long rangeStart, long rangeLength, boolean updateStart) {
    if ((start < 0) || (count < 0) || (rangeStart < 0) || (rangeLength < 0)
        || (rangeStart > count) || (rangeLength > (long) count - rangeStart))
      return false;

    final long absoluteStart = (long) start + rangeStart;
    final long absoluteEnd = absoluteStart + rangeLength;

    if ((absoluteEnd < absoluteStart) || (absoluteEnd > Integer.MAX_VALUE))
      return false;

    if (updateStart || (this.codeStart == 0))
      this.codeStart = (int) absoluteStart;

    this.codeEnd = (int) absoluteEnd;
    return true;
  }

  private boolean parseHeader(byte[] src, int start, int count, int magic) {
    if (magic == Magic.WIN_MAGIC) {
      if (count >= 64) {
        this.arch = LittleEndian.readInt32(src, start + 18);
        final int posPE = LittleEndian.readInt32(src, start + 60);

        if ((posPE > 0) && (posPE <= count - 48)
            && (LittleEndian.readInt32(src, start + posPE) == WIN_PE)) {
          final int numSections = LittleEndian.readInt16(src, start + posPE + 6) & 0xFFFF;
          final int optionalHeaderSize = LittleEndian.readInt16(src, start + posPE + 20) & 0xFFFF;
          final long sectionTable = (long) posPE + 24 + optionalHeaderSize;

          if ((numSections <= 0) || (optionalHeaderSize < 24) || (sectionTable > count)
              || ((long) numSections > ((long) count - sectionTable) / 40))
            return false;

          final long baseCodeRVA = Integer.toUnsignedLong(
              LittleEndian.readInt32(src, start + posPE + 44));
          final long sizeOfCode = Integer.toUnsignedLong(
              LittleEndian.readInt32(src, start + posPE + 28));
          boolean foundCodeSection = false;

          // Map BaseOfCode (an RVA) to the corresponding bytes on disk.
          for (int i = 0; i < numSections; i++) {
            final int section = (int) (sectionTable + (long) i * 40);
            final long virtualSize = Integer.toUnsignedLong(
                LittleEndian.readInt32(src, start + section + 8));
            final long virtualAddress = Integer.toUnsignedLong(
                LittleEndian.readInt32(src, start + section + 12));
            final long rawSize = Integer.toUnsignedLong(
                LittleEndian.readInt32(src, start + section + 16));
            final long rawOffset = Integer.toUnsignedLong(
                LittleEndian.readInt32(src, start + section + 20));
            final long characteristics = Integer.toUnsignedLong(
                LittleEndian.readInt32(src, start + section + 36));
            final long virtualEnd = virtualAddress + Math.max(virtualSize, rawSize);

            if (((characteristics & 0x20000000L) == 0) || (baseCodeRVA < virtualAddress)
                || (baseCodeRVA >= virtualEnd))
              continue;

            final long delta = baseCodeRVA - virtualAddress;

            if (delta >= rawSize)
              continue;

            final long fileOffset = rawOffset + delta;

            if (fileOffset >= count)
              continue;

            long codeLength = rawSize - delta;

            if ((sizeOfCode != 0) && (sizeOfCode < codeLength))
              codeLength = sizeOfCode;

            final long remaining = (long) count - fileOffset;

            if (remaining < codeLength)
              codeLength = remaining;

            if (codeLength < 64)
              continue;

            if (!setCodeRange(start, count, fileOffset, codeLength, true))
              return false;

            foundCodeSection = true;
            break;
          }

          if (!foundCodeSection)
            return false;

          this.arch = LittleEndian.readInt16(src, start + posPE + 4) & 0xFFFF;
        }

        return true;
      }
    } else if (magic == Magic.ELF_MAGIC) {
      boolean isLittleEndian = src[start + 5] == 1;

      if (count >= 64) {
        this.codeStart = 0;

        if (isLittleEndian) {
          if (src[start + 4] == 2) {
            // 64 bits
            int nbEntries = LittleEndian.readInt16(src, start + 0x3C);
            int szEntry = LittleEndian.readInt16(src, start + 0x3A);
            long posSection = LittleEndian.readLong64(src, start + 0x28);

            if ((szEntry <= 0) || (posSection < 0) || (posSection > (long) count - 0x28))
              return false;

            for (int i = 0; i < nbEntries; i++) {
              long startEntry = (long) start + posSection + (long) i * szEntry;

              if ((startEntry < start) || (startEntry > (long) start + count - 0x28))
                return false;

              int entry = (int) startEntry;
              int typeSection = LittleEndian.readInt32(src, entry + 4);
              long offSection = LittleEndian.readLong64(src, entry + 0x18);
              long lenSection = LittleEndian.readLong64(src, entry + 0x20);

              if ((typeSection == 1) && ((LittleEndian.readLong64(src, entry + 8) & 4) != 0) && (lenSection >= 64)) {
                if (!setCodeRange(start, count, offSection, lenSection, false))
                  return false;
              }
            }
          } else {
            // 32 bits
            int nbEntries = LittleEndian.readInt16(src, start + 0x30);
            int szEntry = LittleEndian.readInt16(src, start + 0x2E);
            long posSection = LittleEndian.readInt32(src, start + 0x20);

            if ((szEntry <= 0) || (posSection < 0) || (posSection > (long) count - 0x18))
              return false;

            for (int i = 0; i < nbEntries; i++) {
              long startEntry = (long) start + posSection + (long) i * szEntry;

              if ((startEntry < start) || (startEntry > (long) start + count - 0x18))
                return false;

              int entry = (int) startEntry;
              int typeSection = LittleEndian.readInt32(src, entry + 4);
              long offSection = LittleEndian.readInt32(src, entry + 0x10);
              long lenSection = LittleEndian.readInt32(src, entry + 0x14);

              if ((typeSection == 1) && ((LittleEndian.readInt32(src, entry + 8) & 4) != 0) && (lenSection >= 64)) {
                if (!setCodeRange(start, count, offSection, lenSection, false))
                  return false;
              }
            }
          }
        } else {
          if (src[start + 4] == 2) {
            // 64 bits
            int nbEntries = BigEndian.readInt16(src, start + 0x3C);
            int szEntry = BigEndian.readInt16(src, start + 0x3A);
            long posSection = BigEndian.readLong64(src, start + 0x28);

            if ((szEntry <= 0) || (posSection < 0) || (posSection > (long) count - 0x28))
              return false;

            for (int i = 0; i < nbEntries; i++) {
              long startEntry = (long) start + posSection + (long) i * szEntry;

              if ((startEntry < start) || (startEntry > (long) start + count - 0x28))
                return false;

              int entry = (int) startEntry;
              int typeSection = BigEndian.readInt32(src, entry + 4);
              long offSection = BigEndian.readLong64(src, entry + 0x18);
              long lenSection = BigEndian.readLong64(src, entry + 0x20);

              if ((typeSection == 1) && ((BigEndian.readLong64(src, entry + 8) & 4) != 0) && (lenSection >= 64)) {
                if (!setCodeRange(start, count, offSection, lenSection, false))
                  return false;
              }
            }
          } else {
            // 32 bits
            int nbEntries = BigEndian.readInt16(src, start + 0x30);
            int szEntry = BigEndian.readInt16(src, start + 0x2E);
            long posSection = BigEndian.readInt32(src, start + 0x20);

            if ((szEntry <= 0) || (posSection < 0) || (posSection > (long) count - 0x18))
              return false;

            for (int i = 0; i < nbEntries; i++) {
              long startEntry = (long) start + posSection + (long) i * szEntry;

              if ((startEntry < start) || (startEntry > (long) start + count - 0x18))
                return false;

              int entry = (int) startEntry;
              int typeSection = BigEndian.readInt32(src, entry + 4);
              long offSection = BigEndian.readInt32(src, entry + 0x10);
              long lenSection = BigEndian.readInt32(src, entry + 0x14);

              if ((typeSection == 1) && ((BigEndian.readInt32(src, entry + 8) & 4) != 0) && (lenSection >= 64)) {
                if (!setCodeRange(start, count, offSection, lenSection, false))
                  return false;
              }
            }
          }
        }

        this.arch = LittleEndian.readInt16(src, start + 18);
        this.codeStart = Math.min(this.codeStart, start + count);
        this.codeEnd = Math.min(this.codeEnd, start + count);
        return true;
      }
    } else if ((magic == Magic.MAC_MAGIC32) || (magic == Magic.MAC_CIGAM32)
        || (magic == Magic.MAC_MAGIC64) || (magic == Magic.MAC_CIGAM64)) {
      boolean is64Bits = (magic == Magic.MAC_MAGIC64) || (magic == Magic.MAC_CIGAM64);
      this.codeStart = 0;

      if (count >= 64) {
        int mode = LittleEndian.readInt32(src, start + 12);

        if (mode != MAC_MH_EXECUTE)
          return false;

        this.arch = LittleEndian.readInt32(src, start + 4);
        int nbCmds = LittleEndian.readInt32(src, start + 0x10);
        int pos = (is64Bits) ? 0x20 : 0x1C;
        int cmd = 0;

        while (cmd < nbCmds) {
          if (pos > count - 8)
            return false;

          int ldCmd = LittleEndian.readInt32(src, start + pos);
          int szCmd = LittleEndian.readInt32(src, start + pos + 4);
          int szSegHdr = (is64Bits) ? 0x48 : 0x38;

          if ((szCmd < 8) || (szCmd > count - pos))
            return false;

          if ((ldCmd == MAC_LC_SEGMENT) || (ldCmd == MAC_LC_SEGMENT64)) {
            if ((pos > count - 14) || (pos > count - szSegHdr))
              return false;

            long nameSegment = BigEndian.readLong64(src, start + pos + 8) >>> 16;

            if (nameSegment == 0x5F5F54455854L) {
              int posSection = pos + szSegHdr;
              int minSectionSize = (is64Bits) ? 0x38 : 0x30;

              if (posSection > count - minSectionSize)
                return false;

              long nameSection = BigEndian.readLong64(src, start + posSection) >>> 16;

              if (nameSection == 0x5F5F74657874L) {
                // Text section in TEXT segment
                if (is64Bits) {
                  if (!setCodeRange(start, count,
                      LittleEndian.readLong64(src, start + posSection + 0x30),
                      LittleEndian.readInt32(src, start + posSection + 0x28), true))
                    return false;

                  break;
                } else {
                  if (!setCodeRange(start, count,
                      LittleEndian.readInt32(src, start + posSection + 0x2C),
                      LittleEndian.readInt32(src, start + posSection + 0x28), true))
                    return false;

                  break;
                }
              }
            }
          }

          cmd++;
          pos += szCmd;
        }

        this.codeStart = Math.min(this.codeStart, start + count);
        this.codeEnd = Math.min(this.codeEnd, start + count);
        return true;
      }
    }

    return false;
  }

}
