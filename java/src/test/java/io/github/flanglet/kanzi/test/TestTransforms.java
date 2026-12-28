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

package io.github.flanglet.kanzi.test;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.Random;
import io.github.flanglet.kanzi.ByteTransform;
import io.github.flanglet.kanzi.SliceByteArray;
import io.github.flanglet.kanzi.transform.BWT;
import io.github.flanglet.kanzi.transform.BWTS;
import io.github.flanglet.kanzi.transform.FSDCodec;
import io.github.flanglet.kanzi.transform.LZCodec;
import io.github.flanglet.kanzi.transform.RLT;
import io.github.flanglet.kanzi.transform.ROLZCodec;
import io.github.flanglet.kanzi.transform.SBRT;
import io.github.flanglet.kanzi.transform.Sequence;
import io.github.flanglet.kanzi.transform.SRT;
import io.github.flanglet.kanzi.transform.TextCodec;
import io.github.flanglet.kanzi.transform.TransformFactory;
import io.github.flanglet.kanzi.transform.ZRLT;
import io.github.flanglet.kanzi.transform.FRZRLT;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;


public class TestTransforms {
  private final static Random RANDOM = new Random(Long.MAX_VALUE);
  private final static int MAX_DEBUG_VALUES = 128;


  private static void printValues(byte[] values, int length) {
    final int count = Math.min(length, MAX_DEBUG_VALUES);
    final StringBuilder builder = new StringBuilder(count * 4 + 48);

    for (int i = 0; i < count; i++)
      builder.append(values[i] & 255).append(' ');

    if (length > count)
      builder.append("... (").append(length).append(" values total)");

    System.out.print(builder);
  }

  public static void main(String[] args) {
    if (args.length == 0) {
      args = new String[] {"-TYPE=ALL"};
    }

    String type = args[0].toUpperCase();

    if (type.startsWith("-TYPE=")) {
      type = type.substring(6);
      System.out.println("Transform: " + type);

      if (type.equals("ALL")) {
        System.out.println("\n\nTestLZ");


        testSpeed("LZ");
        System.out.println("\n\nTestLZX");


        testSpeed("LZX");
        System.out.println("\n\nTestLZP");


        // testSpeed("LZP"); skip (returns false if not good enough compression)
        System.out.println("\n\nTestROLZ");


        testSpeed("ROLZ");
        System.out.println("\n\nTestROLZX");


        testSpeed("ROLZX");
        System.out.println("\n\nTestZRLT");


        testSpeed("ZRLT");
        System.out.println("\n\nTestRLT");


        testSpeed("RLT");
        System.out.println("\n\nTestSRT");


        testSpeed("SRT");
        System.out.println("\n\nTestRANK");


        testSpeed("RANK");
        System.out.println("\n\nTestMTFT");


        testSpeed("MTFT");
        System.out.println("\n\nTestFSD");

        // testSpeed("FSD"); no good data
      } else {
        System.out.println("Test" + type);


        testSpeed(type);
      }
    }
  }

  private static ByteTransform getTransform(String name) {
    switch (name) {
      case "LZ":
        Map<String, Object> ctx0 = new HashMap<>();
        ctx0.put("bsVersion", 8);
        return new LZCodec(ctx0);

      case "LZX":
        Map<String, Object> ctx1 = new HashMap<>();
        ctx1.put("lz", TransformFactory.LZX_TYPE);
        ctx1.put("bsVersion", 8);
        return new LZCodec(ctx1);

      case "LZF":
        Map<String, Object> ctx3 = new HashMap<>();
        ctx3.put("lz", TransformFactory.LZF_TYPE);
        return new LZCodec(ctx3);

      case "LZP":
        Map<String, Object> ctx2 = new HashMap<>();
        ctx2.put("lz", TransformFactory.LZP_TYPE);
        return new LZCodec(ctx2);

      case "LZPX":
        Map<String, Object> ctx4 = new HashMap<>();
        ctx4.put("lz", TransformFactory.LZPX_TYPE);
        return new LZCodec(ctx4);

      case "FRZRLT":
        return new FRZRLT();

      case "ZRLT":
        return new ZRLT();

      case "RLT":
        return new RLT();

      case "SRT":
        return new SRT();

      case "MM":
        return new FSDCodec();

      case "ROLZ":
        return new ROLZCodec(false);

      case "ROLZX":
        return new ROLZCodec(true);

      case "RANK":
        return new SBRT(SBRT.MODE_RANK);

      case "MTFT":
        return new SBRT(SBRT.MODE_MTF);

      default:
        System.out.println("No such byte transform: " + name);
        return null;
    }
  }

  @ParameterizedTest
  @CsvSource({"RANK", "MTFT", "SRT", "LZ", "LZX", "LZF", "LZP", "ROLZ", "ROLZX", "FRZRLT", "ZRLT", "MM", "RLT"})
  void testCorrectness(String name) {
    byte[] input;
    byte[] output;
    byte[] reverse;

    // Test behavior
    System.out.println("Correctness test for " + name);
    int range = 256;

    for (int ii = 0; ii <= 50; ii++) {
      System.out.println("\nTest " + ii);
      int[] arr;

      if (ii == 0) {
        arr = new int[] {0, 1, 2, 2, 2, 2, 7, 9, 9, 16, 16, 16, 1, 3, 3, 3, 3, 3, 3, 3, 3, 3, 3, 3,
            3, 3, 3, 3, 3, 3, 3, 3};
      } else if (ii < 10) {
        arr = new int[80000];

        for (int i = 0; i < arr.length; i++)
          arr[i] = (byte) ii;
      } else if (ii == 10) {
        arr = new int[80000];
        arr[0] = (byte) 1;

        for (int i = 1; i < arr.length; i++)
          arr[i] = (byte) 8;
      } else if (ii == 11) {
        arr = new int[80000];
        arr[0] = 1;

        for (int i = 1; i < arr.length; i++)
          arr[i] = 8;
      } else if (ii == 12) {
        arr = new int[] {0, 0, 1, 1, 2, 2, 3, 3};
      } else if (ii == 13) {
        arr = new int[512];

        for (int i = 0; i < 256; i++) {
          arr[2 * i] = i;
          arr[2 * i + 1] = i;
        }

        arr[1] = 255;
      } else if (ii < 16) {
        // Lots of zeros
        arr = new int[1 << (ii + 6)];

        for (int i = 0; i < arr.length; i++) {
          int val = RANDOM.nextInt(100);

          if (val >= 33)
            val = 0;

          arr[i] = val;
        }
      } else if (ii == 16) {
        // Totally RANDOM
        arr = new int[512];

        for (int j = 20; j < arr.length; j++)
          arr[j] = RANDOM.nextInt(range);
      } else {
        arr = new int[1024];
        int idx = 20;

        while (idx < arr.length) {
          int len = RANDOM.nextInt(120); // above LZP min match threshold

          if (len % 3 == 0)
            len = 1;

          int val = RANDOM.nextInt(range);
          int end = (idx + len) < arr.length ? idx + len : arr.length;

          for (int j = idx; j < end; j++)
            arr[j] = val;

          idx += len;
        }
      }

      int size = arr.length;
      ByteTransform f = getTransform(name);
      input = new byte[size];
      output = new byte[f.getMaxEncodedLength(size)];
      reverse = new byte[size + (name.equals("LZ") || name.equals("LZX") ? 16 : 0)];
      SliceByteArray sa1 = new SliceByteArray(input, 0);
      SliceByteArray sa2 = new SliceByteArray(output, 0);
      SliceByteArray sa3 = new SliceByteArray(reverse, 0);
      Arrays.fill(output, (byte) 0xAA);

      for (int i = 0; i < arr.length; i++) {
        input[i] = (byte) (arr[i] & 255);
      }

      System.out.println("\nOriginal: ");

      if (ii == 1) {
        System.out.print("1 8 (" + (arr.length - 1) + " times)");
      } else {
        printValues(input, input.length);
      }

      if (f.forward(sa1, sa2) == false) {
        System.out.println("\nNo compression (ratio > 1.0), skip reverse");
        continue;
      }

      if (sa1.index != input.length) {
        System.out.println("\nNo compression (ratio > 1.0), skip reverse");
        continue;
      }

      System.out.println("\nCoded: ");
      // java.util.Arrays.fill(input, (byte) 0);

      printValues(output, sa2.index);

      f = getTransform(name);
      sa2.length = sa2.index;
      sa1.index = 0;
      sa2.index = 0;
      sa3.index = 0;

      Assertions.assertTrue(f.inverse(sa2, sa3));

      System.out.println();
      System.out.println("Decoded: ");
      int idx = -1;

      for (int i = 0; i < input.length; i++) {
        if (input[i] != reverse[i]) {
          idx = i;
          break;
        }
      }

      if (idx == -1) {
        if (ii == 1) {
          System.out.println("1 8 (" + (arr.length - 1) + " times)");
        } else {
          printValues(reverse, reverse.length);
          System.out.println();
        }

        System.out.println("Identical");
      } else {
        System.out
            .println("Different (index " + idx + ": " + input[idx] + " - " + reverse[idx] + ")");
        System.out.println("");

        for (int i = 0; i < idx; i++)
          System.out.println(i + ": " + sa1.array[i] + " " + sa3.array[i]);

        System.out.println(idx + ": " + sa1.array[idx] + "* " + sa3.array[idx] + "*");
      }

      Assertions.assertEquals(-1, idx); // , "Different (index " + idx + ": " + input[idx] + " - " +
                                        // reverse[idx] + ")");

      System.out.println();
    }
  }

  @Test
  void testLZFThreeByteDistance() {
    final int distance = 300000;
    final int tailLength = 18;
    final int size = distance + 6 + tailLength;
    final byte[] expected = new byte[size];

    for (int i = 0; i < distance; i++)
      expected[i] = (byte) (i * 37 + i / 7);

    System.arraycopy(expected, 0, expected, distance, 6);

    for (int i = 0; i < tailLength; i++)
      expected[distance + 6 + i] = (byte) (0x80 + i);

    final byte[] encoded = new byte[5 + 1 + 4 + distance + 1 + 3 + 1 + tailLength];
    encoded[0] = (byte) size;
    encoded[1] = (byte) (size >>> 8);
    encoded[2] = (byte) (size >>> 16);
    encoded[3] = (byte) (size >>> 24);
    encoded[4] = (byte) (((6 - 2) << 1) | 1);
    int idx = 5;
    encoded[idx++] = (byte) 0x2F;
    encoded[idx++] = (byte) 255;
    final int extra = distance - 48 - 255;
    encoded[idx++] = (byte) (extra >>> 16);
    encoded[idx++] = (byte) (extra >>> 8);
    encoded[idx++] = (byte) extra;
    System.arraycopy(expected, 0, encoded, idx, distance);
    idx += distance;
    final int value = distance - 8;
    encoded[idx++] = (byte) (0xC0 | ((value & 3) << 4));
    final int payload = value >>> 2;
    encoded[idx++] = (byte) payload;
    encoded[idx++] = (byte) (payload >>> 8);
    encoded[idx++] = (byte) (payload >>> 16);
    encoded[idx++] = (byte) (tailLength - 1);

    for (int i = 0; i < tailLength; i++)
      encoded[idx++] = expected[distance + 6 + i];

    Assertions.assertEquals(encoded.length, idx);
    final TransformFactory factory = new TransformFactory();
    final long type = factory.getType("LZF");
    Assertions.assertEquals("LZF", factory.getName(type));
    final ByteTransform codec = factory.newFunction(new HashMap<>(), type);
    final SliceByteArray input = new SliceByteArray(encoded, encoded.length, 0);
    final byte[] decoded = new byte[size];
    final SliceByteArray output = new SliceByteArray(decoded, 0);
    Assertions.assertTrue(codec.inverse(input, output));
    Assertions.assertEquals(encoded.length, input.index);
    Assertions.assertEquals(size, output.index);
    Assertions.assertArrayEquals(expected, decoded);
  }

  @Test
  void testFSDBucketedRoundTrip() {
    final int dist = 4;
    final int bucketLength = 1 << 15;
    final int size = 2 * dist * bucketLength;
    byte[] data = new byte[size];

    for (int lane = 0; lane < dist; lane++) {
      int value = lane * 37 + 17;

      for (int sample = 0; sample < size / dist; sample++) {
        data[sample * dist + lane] = (byte) value;

        if ((sample * 17 + lane * 13) % 5 == 0)
          value++;
      }
    }

    Map<String, Object> ctx = new HashMap<>();
    ctx.put("bsVersion", 7);
    FSDCodec codec = new FSDCodec(ctx);
    byte[] encoded = new byte[codec.getMaxEncodedLength(size)];
    SliceByteArray input = new SliceByteArray(data, 0);
    SliceByteArray output = new SliceByteArray(encoded, 0);

    Assertions.assertTrue(codec.forward(input, output));
    Assertions.assertEquals(size, input.index);
    Assertions.assertEquals(size + 2, output.index);
    Assertions.assertEquals(dist, encoded[1] & 0xFF);
    Assertions.assertNotEquals(0, encoded[0] & 2);

    int outputIndex = 2 + dist;
    final int tileLength = dist * bucketLength;

    for (int tileStart = 0; tileStart < size; tileStart += tileLength) {
      final int tileEnd = Math.min(tileStart + tileLength, size);

      for (int lane = 0; lane < dist; lane++) {
        int firstPos = tileStart + lane;

        if (tileStart == 0)
          firstPos += dist;

        for (int pos = firstPos; pos < tileEnd; pos += dist) {
          final int expected;

          if ((encoded[0] & 1) == 0) {
            final int residual = ((data[pos] & 0xFF) - (data[pos - dist] & 0xFF)) & 0xFF;
            expected = ((residual & 0x80) != 0) ? ((256 - residual) << 1) - 1 : residual << 1;
          } else {
            expected = (data[pos] ^ data[pos - dist]) & 0xFF;
          }

          Assertions.assertEquals(expected, encoded[outputIndex++] & 0xFF,
              "bucketed FSD output order mismatch");
        }
      }
    }

    Assertions.assertEquals(output.index, outputIndex);
    byte[] decoded = new byte[size];
    SliceByteArray encodedInput = new SliceByteArray(encoded, output.index, 0);
    SliceByteArray decodedOutput = new SliceByteArray(decoded, 0);

    Assertions.assertTrue(codec.inverse(encodedInput, decodedOutput));
    Assertions.assertEquals(output.index, encodedInput.index);
    Assertions.assertEquals(size, decodedOutput.index);
    Assertions.assertArrayEquals(data, decoded);
  }

  @Test
  void testFSDLegacyInverse() {
    byte[] encoded = new byte[] {0, 2, 10, 20, 2, 3, 0, 2};
    byte[] expected = new byte[] {10, 20, 11, 18, 11, 19};
    byte[] decoded = new byte[expected.length];
    Map<String, Object> ctx = new HashMap<>();
    ctx.put("bsVersion", 6);
    FSDCodec codec = new FSDCodec(ctx);
    SliceByteArray input = new SliceByteArray(encoded, encoded.length, 0);
    SliceByteArray output = new SliceByteArray(decoded, 0);

    Assertions.assertTrue(codec.inverse(input, output));
    Assertions.assertEquals(encoded.length, input.index);
    Assertions.assertEquals(expected.length, output.index);
    Assertions.assertArrayEquals(expected, decoded);
  }

  @Test
  void testTransformCapacityValidation() {
    byte[] src = new byte[] {1, 2, 3};
    byte[] dst = new byte[] {(byte) 0x7E, (byte) 0x7E, (byte) 0x7E};

    {
      BWT tf = new BWT();
      SliceByteArray input = new SliceByteArray(src, 2, 1);
      SliceByteArray output = new SliceByteArray(dst, 3, 0);
      Assertions.assertFalse(tf.forward(input, output), "BWT should reject oversized input count");
    }

    {
      BWT tf = new BWT();
      SliceByteArray input = new SliceByteArray(src, 2, 1);
      SliceByteArray output = new SliceByteArray(dst, 3, 0);
      Assertions.assertFalse(tf.inverse(input, output), "BWT inverse should reject oversized input count");
    }

    {
      BWTS tf = new BWTS();
      SliceByteArray input = new SliceByteArray(src, 1, 0);
      SliceByteArray output = new SliceByteArray(dst, 1, 1);
      Assertions.assertFalse(tf.forward(input, output), "BWTS should reject oversized output count");
    }

    {
      BWTS tf = new BWTS();
      SliceByteArray input = new SliceByteArray(src, 1, 0);
      SliceByteArray output = new SliceByteArray(dst, 1, 1);
      Assertions.assertFalse(tf.inverse(input, output), "BWTS inverse should reject oversized output count");
    }

    {
      SBRT tf = new SBRT(SBRT.MODE_RANK);
      SliceByteArray input = new SliceByteArray(src, 2, 1);
      SliceByteArray output = new SliceByteArray(dst, 3, 0);
      Assertions.assertFalse(tf.forward(input, output), "SBRT should reject oversized input count");
    }

    {
      SBRT tf = new SBRT(SBRT.MODE_RANK);
      SliceByteArray input = new SliceByteArray(src, 2, 1);
      SliceByteArray output = new SliceByteArray(dst, 3, 0);
      Assertions.assertFalse(tf.inverse(input, output), "SBRT inverse should reject oversized input count");
    }
  }

  @Test
  void testSRTMalformedFrequencyTable() {
    final int headerSize = 257;
    final int dataSize = 1024;
    byte[] encoded = new byte[headerSize + dataSize];
    encoded[0] = (byte) 0xFF; // frequency[0] = 1023
    encoded[1] = 0x07;
    encoded[2] = 2; // frequency[1] = 2
    encoded[headerSize + 1] = 1;
    encoded[headerSize + dataSize - 1] = 1;

    byte[] decoded = new byte[dataSize];
    Arrays.fill(decoded, (byte) 0x7E);
    byte[] expected = new byte[dataSize];
    Arrays.fill(expected, (byte) 0x7E);
    SliceByteArray input = new SliceByteArray(encoded, encoded.length, 0);
    SliceByteArray output = new SliceByteArray(decoded, 0);

    Assertions.assertFalse(new SRT().inverse(input, output));
    Assertions.assertEquals(0, input.index);
    Assertions.assertEquals(0, output.index);
    Assertions.assertArrayEquals(expected, decoded);
  }

  @Test
  void testROLZXTruncatedStream() {
    byte[] encoded = new byte[] {
        0x00, 0x00, 0x02, 0x00, 0x00, 0x00, 0x7F,
        (byte) 0xB1, 0x47, 0x07, (byte) 0x91, 0x2F, (byte) 0xBF};
    byte[] decoded = new byte[512];
    Arrays.fill(decoded, (byte) 0x7E);
    Map<String, Object> ctx = new HashMap<>();
    ctx.put("transform", "ROLZX");
    ROLZCodec codec = new ROLZCodec(ctx);
    SliceByteArray input = new SliceByteArray(encoded, encoded.length, 0);
    SliceByteArray output = new SliceByteArray(decoded, 0);

    Assertions.assertFalse(codec.inverse(input, output));
  }

  @Test
  void testROLZIncompressibleRejectsCleanly() {
    byte[] raw = new byte[700];
    int s = 0x12345678;

    for (int i = 0; i < raw.length; i++) {
      s = s * 1664525 + 1013904223;
      raw[i] = (byte) (s >>> 24);
    }

    for (String name : new String[] {"ROLZ", "ROLZX"}) {
      for (int len = 648; len <= 660; len++) {
        Map<String, Object> ctx = new HashMap<>();
        ctx.put("transform", name);
        ROLZCodec codec = new ROLZCodec(ctx);
        byte[] dstBuf = new byte[codec.getMaxEncodedLength(len) + 256];
        SliceByteArray in = new SliceByteArray(raw, len, 0);
        // Oversized backing array with exact output.length, matching Sequence.forward().
        SliceByteArray out = new SliceByteArray(dstBuf, len, 0);
        Assertions.assertFalse(codec.forward(in, out), name + " should fail when data does not compress at length " + len);
      }
    }
  }

  @Test
  void testTextCodecTruncatedSequences() {
    final byte[][] encoded = new byte[][] {
        {0x00, 0x0F},
        {0x10, 0x0F}
    };

    for (byte[] stream : encoded) {
      byte[] decoded = new byte[16];
      TextCodec codec = new TextCodec();
      SliceByteArray input = new SliceByteArray(stream, stream.length, 0);
      SliceByteArray output = new SliceByteArray(decoded, 0);
      Assertions.assertFalse(codec.inverse(input, output));
    }
  }

  @Test
  void testSequenceFinalOverflowDoesNotAdvanceIndices() {
    final ByteTransform shrink = new ByteTransform() {
      @Override
      public boolean forward(SliceByteArray input, SliceByteArray output) {
        final int half = input.length / 2;
        System.arraycopy(input.array, input.index, output.array, output.index, half);
        input.index += input.length;
        output.index += half;
        return true;
      }

      @Override
      public boolean inverse(SliceByteArray input, SliceByteArray output) {
        return false;
      }

      @Override
      public int getMaxEncodedLength(int srcLen) {
        return srcLen;
      }
    };
    final ByteTransform expandSmall = new ByteTransform() {
      @Override
      public boolean forward(SliceByteArray input, SliceByteArray output) {
        input.index += input.length;
        output.index += 32;
        return true;
      }

      @Override
      public boolean inverse(SliceByteArray input, SliceByteArray output) {
        return false;
      }

      @Override
      public int getMaxEncodedLength(int srcLen) {
        return (srcLen < 16) ? 64 : srcLen;
      }
    };

    Sequence seq = new Sequence(new ByteTransform[] {shrink, expandSmall});
    SliceByteArray input = new SliceByteArray(new byte[16], 16, 0);
    SliceByteArray output = new SliceByteArray(new byte[16], 16, 0);
    Assertions.assertFalse(seq.forward(input, output));
    Assertions.assertEquals(0, input.index);
    Assertions.assertEquals(0, output.index);
    Assertions.assertEquals((byte) 0xFF, seq.getSkipFlags());
  }

  @Test
  void testTextCodecSelfDescribing() {
    byte[] sample = ("the be and of in to with it that for you he have on said say at "
        + "but we by had they as would who or can may do this was is much any from not she what.\n")
        .repeat(24).getBytes(StandardCharsets.UTF_8);

    for (int encType = 1; encType <= 2; encType++) {
      Map<String, Object> encCtx = new HashMap<>();
      encCtx.put("textcodec", encType);
      encCtx.put("bsVersion", 7);
      encCtx.put("blockSize", sample.length);
      TextCodec encoder = new TextCodec(encCtx);
      byte[] encoded = new byte[encoder.getMaxEncodedLength(sample.length)];
      SliceByteArray input = new SliceByteArray(sample, 0);
      SliceByteArray output = new SliceByteArray(encoded, 0);
      Assertions.assertTrue(encoder.forward(input, output), "encode failed for codec " + encType);
      Assertions.assertEquals(sample.length, input.index, "unexpected read length for codec " + encType);
      Assertions.assertTrue(output.index > 0, "empty output for codec " + encType);
      Assertions.assertEquals(encType, ((encoded[0] & 0x10) != 0) ? 2 : 1, "invalid selector for codec " + encType);

      Map<String, Object> decCtx = new HashMap<>();
      decCtx.put("textcodec", 3 - encType);
      decCtx.put("bsVersion", 7);
      TextCodec decoder = new TextCodec(decCtx);
      byte[] decoded = new byte[sample.length];
      SliceByteArray encodedInput = new SliceByteArray(encoded, output.index, 0);
      SliceByteArray reverse = new SliceByteArray(decoded, 0);
      Assertions.assertTrue(decoder.inverse(encodedInput, reverse), "decode failed for codec " + encType);
      Assertions.assertEquals(sample.length, reverse.index, "unexpected decoded length for codec " + encType);
      Assertions.assertArrayEquals(sample, decoded, "round-trip mismatch for codec " + encType);
    }

    // Verify TextCodec2 v8 expanded 2-byte index range (0xC0..0xEF, indices 8255..12350)
    // vs v7 (where 0xE0..0xEF is rejected and indices >= 8255 use 3 bytes).
    {
      StringBuilder sb = new StringBuilder(1024 * 256);

      // Repeat enough times for both versions to clear the 6.25% reduction threshold.
      for (int pass = 0; pass < 2; pass++) {
        for (int w = 0; w < 18000; w++) {
          int n = w;
          for (int k = 0; k < 5; k++) {
            sb.append((char) ('a' + (n % 26)));
            n /= 26;
          }
          sb.append(((w & 7) == 7) ? '.' : ',');
          sb.append(((w & 15) == 15) ? '\n' : ' ');
        }
      }

      byte[] src = sb.toString().getBytes(StandardCharsets.ISO_8859_1);
      final int len = src.length;

      Map<String, Object> ctx7 = new HashMap<>();
      ctx7.put("textcodec", 2);
      ctx7.put("bsVersion", 7);
      ctx7.put("blockSize", 4 * 1024 * 1024);

      Map<String, Object> ctx8 = new HashMap<>();
      ctx8.put("textcodec", 2);
      ctx8.put("bsVersion", 8);
      ctx8.put("blockSize", 4 * 1024 * 1024);

      TextCodec enc7 = new TextCodec(ctx7);
      TextCodec enc8 = new TextCodec(ctx8);
      byte[] out7 = new byte[len];
      byte[] out8 = new byte[len];
      SliceByteArray in7 = new SliceByteArray(src, len, 0);
      SliceByteArray dst7 = new SliceByteArray(out7, len, 0);
      SliceByteArray in8 = new SliceByteArray(src, len, 0);
      SliceByteArray dst8 = new SliceByteArray(out8, len, 0);

      Assertions.assertTrue(enc7.forward(in7, dst7));
      Assertions.assertTrue(enc8.forward(in8, dst8));
      Assertions.assertTrue(dst8.index < dst7.index, "TextCodec2 v8 did not use 2-byte 0xE0..0xEF range");

      byte[] dec7 = new byte[len];
      byte[] dec8 = new byte[len];
      SliceByteArray e7 = new SliceByteArray(out7, dst7.index, 0);
      SliceByteArray r7 = new SliceByteArray(dec7, len, 0);
      SliceByteArray e8 = new SliceByteArray(out8, dst8.index, 0);
      SliceByteArray r8 = new SliceByteArray(dec8, len, 0);

      Assertions.assertTrue(enc7.inverse(e7, r7));
      Assertions.assertEquals(len, r7.index);
      Assertions.assertArrayEquals(src, dec7);

      Assertions.assertTrue(enc8.inverse(e8, r8));
      Assertions.assertEquals(len, r8.index);
      Assertions.assertArrayEquals(src, dec8);

      SliceByteArray e8As7 = new SliceByteArray(out8, dst8.index, 0);
      SliceByteArray r8As7 = new SliceByteArray(dec7, len, 0);
      Assertions.assertFalse(enc7.inverse(e8As7, r8As7), "TextCodec2 v7 decoder should reject 0xE0..0xEF word index byte");
    }

    // Verify TextCodec1 v7 and v8 round-trips across 1-byte, 2-byte, and 3-byte
    // word indices (both exact-case and flipped-case) and all 6 literal escape bytes.
    {
      StringBuilder sb = new StringBuilder(1024 * 256);
      final char[] escChars = {0x0E, 0x0F, 0x1C, 0x1D, 0x1E, 0x1F};

      // Repeat 6-letter words so the encoded output clears TextCodec1's 6.25% reduction threshold.
      for (int pass = 0; pass < 3; pass++) {
        for (int w = 0; w < 22000; w++) {
          int n = w;
          for (int k = 0; k < 6; k++) {
            char c = (char) ('a' + (n % 26));
            if ((k == 0) && ((pass & 1) != 0) && ((w & 1) != 0))
              c = (char) (c - ('a' - 'A'));
            sb.append(c);
            n /= 26;
          }
          sb.append(((w & 31) == 0) ? escChars[(w >> 5) % 6] : ',');
          sb.append(((w & 15) == 15) ? '\n' : ' ');
        }
      }

      byte[] src = sb.toString().getBytes(StandardCharsets.ISO_8859_1);
      final int len = src.length;

      for (int ver = 7; ver <= 8; ver++) {
        Map<String, Object> ctx = new HashMap<>();
        ctx.put("textcodec", 1);
        ctx.put("bsVersion", ver);
        ctx.put("blockSize", 4 * 1024 * 1024);

        TextCodec codec = new TextCodec(ctx);
        byte[] out = new byte[codec.getMaxEncodedLength(len)];
        SliceByteArray in = new SliceByteArray(src, len, 0);
        SliceByteArray dst = new SliceByteArray(out, out.length, 0);

        Assertions.assertTrue(codec.forward(in, dst), "TextCodec1 v" + ver + " large-vocabulary forward failed");

        byte[] dec = new byte[len];
        SliceByteArray enc = new SliceByteArray(out, dst.index, 0);
        SliceByteArray rev = new SliceByteArray(dec, len, 0);

        Assertions.assertTrue(codec.inverse(enc, rev), "TextCodec1 v" + ver + " large-vocabulary inverse failed");
        Assertions.assertEquals(len, rev.index);
        Assertions.assertArrayEquals(src, dec);
      }

      // A single pass of unique words has < 6.25% reduction and must be rejected cleanly.
      final int onePassLen = len / 3;

      for (int encType = 1; encType <= 2; encType++) {
        Map<String, Object> ctx = new HashMap<>();
        ctx.put("textcodec", encType);
        ctx.put("bsVersion", 8);
        ctx.put("blockSize", onePassLen);
        TextCodec codec = new TextCodec(ctx);
        byte[] out = new byte[codec.getMaxEncodedLength(onePassLen)];
        SliceByteArray in = new SliceByteArray(src, onePassLen, 0);
        SliceByteArray dst = new SliceByteArray(out, out.length, 0);

        Assertions.assertFalse(codec.forward(in, dst),
            "TextCodec" + encType + " should reject block with < 6.25% reduction");
        Assertions.assertEquals(0, in.index);
        Assertions.assertEquals(0, dst.index);
        Assertions.assertFalse(ctx.containsKey("dataType"));
      }
    }
  }

  @Test
  void testLZPVersionedWireFormat() {
    byte[] input = new byte[4096];
    // Five literals, a distance-one match with extended length, then three literals.
    byte[] legacy = new byte[25];
    legacy[5] = (byte) 0xFC;
    Arrays.fill(legacy, 6, 21, (byte) 0xFE);
    legacy[21] = (byte) 214;

    for (int version : new int[] {7, 8}) {
      Map<String, Object> ctx = new HashMap<>();
      ctx.put("lz", TransformFactory.LZP_TYPE);
      ctx.put("bsVersion", version);
      ByteTransform codec = new LZCodec(ctx);
      int headerSize = (version == 8) ? 1 : 0;
      byte[] expected = new byte[legacy.length + headerSize];

      if (headerSize != 0)
        expected[0] = 62;

      System.arraycopy(legacy, 0, expected, headerSize, legacy.length);
      byte[] fixture = new byte[expected.length + 3];
      System.arraycopy(expected, 0, fixture, 3, expected.length);

      if (version == 8) {
        SliceByteArray encoded = new SliceByteArray(new byte[codec.getMaxEncodedLength(input.length) + 3], 3);
        Assertions.assertTrue(codec.forward(new SliceByteArray(input, 0), encoded), "v" + version);
        Assertions.assertArrayEquals(expected, Arrays.copyOfRange(encoded.array, 3, encoded.index), "v" + version);
      }

      SliceByteArray decoded = new SliceByteArray(new byte[input.length + 5], 5);
      Assertions.assertTrue(codec.inverse(new SliceByteArray(fixture, expected.length, 3), decoded),
          "v" + version);
      Assertions.assertEquals(input.length + 5, decoded.index, "v" + version);
      Assertions.assertArrayEquals(input, Arrays.copyOfRange(decoded.array, 5, decoded.index), "v" + version);

      for (int cut : new int[] {headerSize + 3, headerSize + 6, headerSize + 7}) {
        Assertions.assertFalse(codec.inverse(new SliceByteArray(fixture, cut, 3),
            new SliceByteArray(decoded.array, 5)), "v" + version + ", cut=" + cut);
      }
    }

    Map<String, Object> ctx = new HashMap<>();
    ctx.put("lz", TransformFactory.LZP_TYPE);
    ByteTransform codec = new LZCodec(ctx);
    byte[] stream = {(byte) 0x80, 0, 0, 0, 0, 0, (byte) 0xFC, 6};
    SliceByteArray decoded = new SliceByteArray(new byte[13], 0);
    Assertions.assertTrue(codec.inverse(new SliceByteArray(stream, 0), decoded));
    Assertions.assertEquals(13, decoded.index);
    Assertions.assertArrayEquals(new byte[13], decoded.array);
  }

  @Test
  void testLZPX() {
    final int[] sizes = new int[] {128, 1024, 65535, 65536, 65537, 131073};

    for (int lzpxType = 1; lzpxType <= 2; lzpxType++) {
      Map<String, Object> ctx = new HashMap<>();
      ctx.put("lz", TransformFactory.LZPX_TYPE);
      ctx.put("lzpxType", lzpxType);
      LZCodec codec = new LZCodec(ctx);
      int seed = 1;

      for (int mode = 0; mode < 4; mode++) {
        for (int size : sizes) {
          byte[] src = new byte[size + 7];
          byte[] enc = new byte[size + 9];
          byte[] dec = new byte[size + 6];
          Arrays.fill(dec, (byte) 0xA5);

          for (int i = 0; i < size; i++) {
            seed = seed * 1664525 + 1013904223;
            src[i + 7] = (byte) ((mode == 0) ? 7
                : (mode == 1) ? i % 13 : (mode == 2) ? (seed >>> 24) : ((seed >>> 24) & 3));
          }

          SliceByteArray input = new SliceByteArray(src, size, 7);
          SliceByteArray output = new SliceByteArray(enc, size + 9, 9);

          if (!codec.forward(input, output)) {
            Assertions.assertEquals(7, input.index);
            Assertions.assertEquals(9, output.index);
            Assertions.assertFalse((mode < 2) && (size >= 1024));
            continue;
          }

          final int length = output.index - 9;
          SliceByteArray encoded = new SliceByteArray(enc, length, 9);
          SliceByteArray decoded = new SliceByteArray(dec, size + 5, 5);

          Assertions.assertTrue(codec.inverse(encoded, decoded));
          Assertions.assertEquals(output.index, encoded.index);
          Assertions.assertEquals(size + 5, decoded.index);
          Assertions.assertArrayEquals(
              Arrays.copyOfRange(src, 7, 7 + size), Arrays.copyOfRange(dec, 5, 5 + size));
          Assertions.assertEquals((byte) 0xA5, dec[4]);
          Assertions.assertEquals((byte) 0xA5, dec[size + 5]);

          encoded.index = 9;
          encoded.length = length - 1;
          decoded.index = 5;
          Assertions.assertFalse(codec.inverse(encoded, decoded));
          Assertions.assertEquals(9, encoded.index);
          Assertions.assertEquals(5, decoded.index);

          encoded.length = length;
          decoded.length--;
          Assertions.assertFalse(codec.inverse(encoded, decoded));
        }
      }
    }

    LZCodec codec = (LZCodec) getTransform("LZPX");

    // A non-default minimum length: five literals followed by a length-4
    // overlapping match. Absent byte 0 is EOB and absent byte 1 is length 4.
    byte[] encoded = new byte[40];
    encoded[0] = 2;
    encoded[13] = 2; // Literal 'a' (97)
    for (int i = 33; i < 38; i++)
      encoded[i] = 'a';
    encoded[38] = 1;
    byte[] decoded = new byte[9];
    SliceByteArray input = new SliceByteArray(encoded, 40, 0);
    SliceByteArray output = new SliceByteArray(decoded, 9, 0);
    Assertions.assertTrue(codec.inverse(input, output));
    Assertions.assertEquals(9, output.index);
    for (int i = 0; i < 9; i++)
      Assertions.assertEquals((byte) 'a', decoded[i]);

    // A match cannot precede the four bytes needed to seed its hash context.
    byte[] earlyMatch = new byte[37];
    earlyMatch[33] = 1;
    byte[] earlyMatchOutput = new byte[8];
    SliceByteArray badInput = new SliceByteArray(earlyMatch, 37, 0);
    SliceByteArray badOutput = new SliceByteArray(earlyMatchOutput, 8, 0);
    Assertions.assertFalse(codec.inverse(badInput, badOutput));
    Assertions.assertEquals(0, badInput.index);
    Assertions.assertEquals(0, badOutput.index);

    // Fewer than 4 absent codes leaves no room for EOB, short match, and both extended prefixes.
    byte[] tooFewCodes = new byte[40];
    Arrays.fill(tooFewCodes, (byte) 0xFF);
    tooFewCodes[0] = 0;
    tooFewCodes[1] = (byte) 0xF8; // absent codes: 0, 1, 2 only (nbCodes = 3)
    for (int i = 33; i < 37; i++)
      tooFewCodes[i] = 'a';
    tooFewCodes[37] = 0;
    byte[] fewCodesOut = new byte[8];
    SliceByteArray fewCodesIn = new SliceByteArray(tooFewCodes, 38, 0);
    SliceByteArray fewCodesOutArr = new SliceByteArray(fewCodesOut, 8, 0);
    Assertions.assertFalse(codec.inverse(fewCodesIn, fewCodesOutArr));
    Assertions.assertEquals(0, fewCodesIn.index);
    Assertions.assertEquals(0, fewCodesOutArr.index);

    // Truncated extended-1, truncated LEB128 extended-2, and overlong LEB128 must fail cleanly.
    byte[] truncExt = new byte[48];
    truncExt[13] = 2; // 'a' (97) literal; maxShort = 253, code 254 = ext1, code 255 = ext2
    for (int i = 33; i < 37; i++)
      truncExt[i] = 'a';
    truncExt[37] = (byte) 254; // extended-1 token with missing offset byte
    byte[] truncExtOut = new byte[32];
    SliceByteArray truncExt1In = new SliceByteArray(truncExt, 38, 0);
    SliceByteArray truncExtOutArr = new SliceByteArray(truncExtOut, 32, 0);
    Assertions.assertFalse(codec.inverse(truncExt1In, truncExtOutArr));
    Assertions.assertEquals(0, truncExt1In.index);
    Assertions.assertEquals(0, truncExtOutArr.index);

    truncExt[37] = (byte) 255;
    truncExt[38] = (byte) 0x80; // extended-2 LEB128 with continuation bit at EOF
    SliceByteArray truncExt2In = new SliceByteArray(truncExt, 39, 0);
    Assertions.assertFalse(codec.inverse(truncExt2In, truncExtOutArr));
    Assertions.assertEquals(0, truncExt2In.index);
    Assertions.assertEquals(0, truncExtOutArr.index);

    truncExt[39] = (byte) 0x80;
    truncExt[40] = (byte) 0x80;
    truncExt[41] = (byte) 0x80;
    truncExt[42] = (byte) 0x80; // 5th LEB128 byte exceeds max shift (21)
    truncExt[43] = 0;
    SliceByteArray overlongIn = new SliceByteArray(truncExt, 44, 0);
    Assertions.assertFalse(codec.inverse(overlongIn, truncExtOutArr));
    Assertions.assertEquals(0, overlongIn.index);
    Assertions.assertEquals(0, truncExtOutArr.index);
  }

  @Test
  void testRLTHeader() {
    // Code 1 always means four bytes and is invalid for a minimum of five.
    for (int version = 7; version <= 9; version++) {
      Map<String, Object> ctx = new HashMap<>();
      ctx.put("bsVersion", version);
      RLT codec = new RLT(ctx);

      for (int n = 3; n <= 6; n++) {
        byte[] encoded = new byte[] {0, (byte) n, 65, 0, 1};
        byte[] decoded = new byte[8];
        final int start = (version < 8) ? 1 : 0;
        encoded[start] = 0;
        SliceByteArray input = new SliceByteArray(encoded, 5 - start, start);
        SliceByteArray output = new SliceByteArray(decoded, 8, 0);
        final boolean valid = (version < 8) || (n == 4);

        Assertions.assertEquals(valid, codec.inverse(input, output));

        if (valid) {
          Assertions.assertEquals(4, output.index);
          Assertions.assertArrayEquals("AAAA".getBytes(StandardCharsets.US_ASCII),
              Arrays.copyOf(decoded, 4));
        }
      }
    }

    // Exercise four-byte runs in both the main loop and the tail.
    String[] names = new String[] {"", "NONE", "HUFFMAN", "tpaq", "TPAQX"};

    for (int i = 0; i < names.length; i++) {
      Map<String, Object> config = new HashMap<>();
      config.put("entropy", names[i]);
      RLT encoder = new RLT(config);
      RLT standalone = new RLT();
      RLT codec = (i == 0) ? standalone : encoder;
      byte[] data = new byte[32];
      byte[] buf = new byte[64];
      byte[] result = new byte[32];
      Arrays.fill(data, (byte) 0xFE);
      Arrays.fill(data, 4, 28, (byte) 0xFD);
      SliceByteArray in = new SliceByteArray(data, 32, 0);
      SliceByteArray out = new SliceByteArray(buf, 64, 0);
      final int minimum = (i < 3) ? 4 : 5;

      Assertions.assertTrue(codec.forward(in, out));
      Assertions.assertEquals((byte) minimum, buf[1]);
      Assertions.assertEquals((minimum == 4) ? 11 : 13, out.index);

      SliceByteArray encoded = new SliceByteArray(buf, out.index, 0);
      SliceByteArray decoded = new SliceByteArray(result, 32, 0);
      Assertions.assertTrue(standalone.inverse(encoded, decoded));
      Assertions.assertEquals(32, decoded.index);
      Assertions.assertArrayEquals(data, result);
    }

    // Non-skewed binary blocks (binBytes >= 12.5%, maxFreq < 50%) should select minRun = 4 even for TPAQ.
    {
      Map<String, Object> binCfg = new HashMap<>();
      binCfg.put("entropy", "TPAQ");
      RLT binEncoder = new RLT(binCfg);
      RLT standalone = new RLT();
      byte[] binData = new byte[32];
      byte[] binBuf = new byte[64];
      byte[] binOut = new byte[32];

      for (int k = 0; k < 8; k++)
        Arrays.fill(binData, 4 * k, 4 * k + 4, (byte) (0x80 + k));

      SliceByteArray in = new SliceByteArray(binData, 32, 0);
      SliceByteArray out = new SliceByteArray(binBuf, 64, 0);
      Assertions.assertTrue(binEncoder.forward(in, out));
      Assertions.assertEquals((byte) 4, binBuf[1]);
      Assertions.assertEquals(26, out.index);

      SliceByteArray encoded = new SliceByteArray(binBuf, out.index, 0);
      SliceByteArray decoded = new SliceByteArray(binOut, 32, 0);
      Assertions.assertTrue(standalone.inverse(encoded, decoded));
      Assertions.assertEquals(32, decoded.index);
      Assertions.assertArrayEquals(binData, binOut);
    }

    // Even a legacy context must emit the current format.
    Map<String, Object> ctx = new HashMap<>();
    ctx.put("bsVersion", 7);
    ctx.put("entropy", "TPAQX");
    RLT codec = new RLT(ctx);
    byte[] src = new byte[32];
    byte[] dst = new byte[64];
    Arrays.fill(src, (byte) 0xFE);
    SliceByteArray input = new SliceByteArray(src, 32, 0);
    SliceByteArray output = new SliceByteArray(dst, 64, 0);

    Assertions.assertTrue(codec.forward(input, output));
    Assertions.assertEquals(5, output.index);
    Assertions.assertEquals((byte) 5, dst[1]);
    Assertions.assertEquals((byte) 29, dst[4]);

    RLT current = new RLT();
    dst[4] = 2;
    SliceByteArray encoded = new SliceByteArray(dst, 5, 0);
    SliceByteArray restored = new SliceByteArray(src, 32, 0);
    Assertions.assertTrue(current.inverse(encoded, restored));
    Assertions.assertEquals(5, restored.index);

    for (int size = 1; size <= 2; size++) {
      SliceByteArray truncated = new SliceByteArray(dst, size, 0);
      SliceByteArray decoded = new SliceByteArray(src, 32, 0);
      Assertions.assertFalse(current.inverse(truncated, decoded));
    }
  }


  public static void testSpeed(String name) {
    // Test speed
    byte[] input;
    byte[] output;
    byte[] reverse;
    Random rnd = new Random();
    final int iter = 2000;
    final int size = 50000;
    System.out.println("\n\nSpeed test for " + name);
    System.out.println("Iterations: " + iter);
    System.out.println();
    int range = name.equals("ZRLT") ? 5 : 256;

    for (int jj = 0; jj < 3; jj++) {
      ByteTransform f = getTransform(name);
      input = new byte[size];
      output = new byte[f.getMaxEncodedLength(size)];
      reverse = new byte[size + (name.equals("LZ") || name.equals("LZX") ? 16 : 0)];
      SliceByteArray sa1 = new SliceByteArray(input, 0);
      SliceByteArray sa2 = new SliceByteArray(output, 0);
      SliceByteArray sa3 = new SliceByteArray(reverse, 0);

      // Generate RANDOM data with runs
      // Leave zeros at the beginning for ZRLT to succeed
      int n = iter / 20;

      while (n < input.length) {
        byte val = (byte) rnd.nextInt(range);
        input[n++] = val;
        int run = rnd.nextInt(256);
        run -= 220;

        while ((--run > 0) && (n < input.length))
          input[n++] = val;
      }

      long before, after;
      long delta1 = 0;
      long delta2 = 0;

      for (int ii = 0; ii < iter; ii++) {
        f = getTransform(name);
        sa1.index = 0;
        sa2.index = 0;
        before = System.nanoTime();

        if (f.forward(sa1, sa2) == false) {
          System.out.println("Encoding error");
          continue;
        }

        after = System.nanoTime();
        delta1 += (after - before);
      }

      for (int ii = 0; ii < iter; ii++) {
        f = getTransform(name);
        sa2.length = sa2.index;
        sa3.index = 0;
        sa2.index = 0;
        before = System.nanoTime();

        if (f.inverse(sa2, sa3) == false) {
          System.out.println("Decoding error");
          System.exit(1);
        }

        after = System.nanoTime();
        delta2 += (after - before);
      }

      int idx = -1;

      // Sanity check
      for (int i = 0; i < sa1.index; i++) {
        if (sa1.array[i] != sa3.array[i]) {
          idx = i;
          break;
        }
      }

      if (idx >= 0) {
        System.out.println(
            "Failure at index " + idx + " (" + sa1.array[idx] + "<->" + sa3.array[idx] + ")");
        for (int i = 0; i < idx; i++)
          System.out.println(i + " " + sa1.array[i] + " " + sa3.array[i]);

        System.out.println(idx + " " + sa1.array[idx] + "* " + sa3.array[idx] + "*");
      }

      final long prod = (long) iter * (long) size;
      System.out.println(name + " encoding [ms]: " + delta1 / 1000000);
      System.out.println("Throughput [MiB/s]: " + prod * 1000000L / delta1 * 1000L / (1024 * 1024));
      System.out.println(name + " decoding [ms]: " + delta2 / 1000000);
      System.out.println("Throughput [MiB/s]: " + prod * 1000000L / delta2 * 1000L / (1024 * 1024));
    }
  }
}
