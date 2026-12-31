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

import io.github.flanglet.kanzi.Global;
import io.github.flanglet.kanzi.Memory;
import java.util.Arrays;
import java.util.Map;

/**
 * <p>
 * Implementation of a TPAQ predictor. This predictor is a complex adaptive probability model used
 * in data compression, initially based on Tangelo 2.4 (by Jan Ondrus) and PAQ8 (by Matt Mahoney).
 * </p>
 *
 * <p>
 * It uses a combination of context modeling, neural networks, and a state table to predict the
 * probability of the next bit being 1. The predictor adapts its internal states and weights based
 * on observed bits to improve future predictions.
 * </p>
 *
 * @see <a href= "http://encode.su/threads/1738-TANGELO-new-compressor-(derived-from-PAQ8-FP8)">
 *      TANGELO - new compressor (derived from PAQ8/FP8)</a>
 */
final class TPAQModel {
  private static final int MAX_LENGTH = 88;
  private static final int MAX_CHUNK_SIZE = 1 << 26;
  private static final int BUFFER_SIZE = 64 * 1024 * 1024;
  private static final int HASH_SIZE = 16 * 1024 * 1024;
  private static final int MASK_80808080 = 0x80808080;
  private static final int MASK_F0F0F000 = 0xF0F0F000;
  private static final int MASK_4F4FFFFF = 0x4F4FFFFF;
  private static final int MASK_FFFF0000 = 0xFFFF0000;
  private static final int HASH_SEED = 0x7FEB352D;
  private static final int HASH_TAG = 0x9E3779B1;
  private static final int TPAQX_LOGICAL_SHIFT_VERSION = 7;

  ///////////////////////// state table ////////////////////////
  // States represent a bit history within some context.
  // State 0 is the starting state (no bits seen).
  // States 1-30 represent all possible sequences of 1-4 bits.
  // States 31-252 represent a pair of counts, (n0,n1), the number
  // of 0 and 1 bits respectively. If n0+n1 < 16 then there are
  // two states for each pair, depending on if a 0 or 1 was the last
  // bit seen.
  // If n0 and n1 are too large, then there is no state to represent this
  // pair, so another state with about the same ratio of n0/n1 is substituted.
  // Also, when a bit is observed and the count of the opposite bit is large,
  // then part of this count is discarded to favor newer data over old.
  private static final byte[][] STATE_TRANSITIONS = {
      // Bit 0
      {1, 3, -113, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16, 17, 18, 19, 20, 21, 22, 23, 24, 25,
          26, 27, 28, 29, 30, 31, 32, 33, 34, 35, 36, 37, 38, 39, 40, 41, 42, 43, 44, 45, 46, 47,
          48, 49, 50, 51, 52, 47, 54, 55, 56, 57, 58, 59, 60, 61, 62, 63, 64, 65, 66, 67, 68, 69, 6,
          71, 71, 71, 61, 75, 56, 77, 78, 77, 80, 81, 82, 83, 84, 85, 86, 87, 88, 77, 90, 91, 92,
          80, 94, 95, 96, 97, 98, 99, 90, 101, 94, 103, 101, 102, 104, 107, 104, 105, 108, 111, 112,
          113, 114, 115, 116, 92, 118, 94, 103, 119, 122, 123, 94, 113, 126, 113, -128, -127, 114,
          -125, -124, 112, -122, 111, -122, 110, -122, -122, -128, -128, -114, -113, 115, 113, -114,
          -128, -108, -107, 79, -108, -114, -108, -106, -101, -107, -99, -107, -97, -107, -125, 101,
          98, 115, 114, 91, 79, 58, 1, -86, -127, -128, 110, -82, -128, -80, -127, -82, -77, -82,
          -80, -115, -99, -77, -71, -99, -69, -68, -88, -105, -65, -64, -68, -69, -84, -81, -86,
          -104, -71, -86, -80, -86, -53, -108, -71, -53, -71, -64, -47, -68, -45, -64, -43, -42,
          -68, -40, -88, 84, 54, 54, -35, 54, 55, 85, 69, 63, 56, 86, 58, -26, -25, 57, -27, 56,
          -32, 54, 54, 66, 58, 54, 61, 57, -34, 78, 85, 82, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0},
      // Bit 1
      {2, -93, -87, -93, -91, 89, -11, -39, -11, -11, -23, -12, -29, 74, -35, -35, -38, -30, -13,
          -38, -18, -14, 74, -18, -15, -16, -17, -32, -31, -35, -24, 72, -32, -28, -33, -31, -18,
          73, -89, 76, -19, -22, -25, 72, 31, 63, -31, -19, -20, -21, 53, -22, 53, -22, -27, -37,
          -27, -23, -24, -28, -30, 72, 74, -34, 75, -36, -89, 57, -38, 70, -88, 72, 73, 74, -39, 76,
          -89, 79, 79, -90, -94, -94, -94, -94, -91, 89, 89, -91, 89, -94, 93, 93, 93, -95, 100, 93,
          93, 93, 93, 93, -95, 102, 120, 104, 105, 106, 108, 106, 109, 110, -96, -122, 108, 108,
          126, 117, 117, 121, 119, 120, 107, 124, 117, 117, 125, 127, 124, -117, -126, 124, -123,
          109, 110, -121, 110, -120, -119, -118, 127, -116, -115, -111, -112, 124, 125, -110, -109,
          -105, 125, -106, 127, -104, -103, -102, -100, -117, -98, -117, -100, -117, -126, 117, -93,
          -92, -115, -93, -109, 2, 2, -57, -85, -84, -83, -79, -81, -85, -85, -78, -76, -84, -75,
          -74, -73, -72, -70, -78, -67, -75, -75, -66, -63, -74, -74, -62, -61, -60, -59, -58, -87,
          -56, -55, -54, -52, -76, -51, -50, -49, -48, -46, -62, -44, -72, -41, -63, -72, -48, -63,
          -93, -37, -88, 94, -39, -33, -32, -31, 76, -29, -39, -27, -37, 79, 86, -91, -39, -42, -31,
          -40, -40, -22, 75, -42, -19, 74, 74, -93, -39, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0}};

  private static final int[] STATE_MAP = {-31, -400, 406, -547, -642, -743, -827, -901, -901, -974,
      -945, -955, -1060, -1031, -1044, -956, -994, -1035, -1147, -1069, -1111, -1145, -1096, -1084,
      -1171, -1199, -1062, -1498, -1199, -1199, -1328, -1405, -1275, -1248, -1167, -1448, -1441,
      -1199, -1357, -1160, -1437, -1428, -1238, -1343, -1526, -1331, -1443, -2047, -2047, -2044,
      -2047, -2047, -2047, -232, -414, -573, -517, -768, -627, -666, -644, -740, -721, -829, -770,
      -963, -863, -1099, -811, -830, -277, -1036, -286, -218, -42, -411, 141, -1014, -1028, -226,
      -469, -540, -573, -581, -594, -610, -628, -711, -670, -144, -408, -485, -464, -173, -221,
      -310, -335, -375, -324, -413, -99, -179, -105, -150, -63, -9, 56, 83, 119, 144, 198, 118, -42,
      -96, -188, -285, -376, 107, -138, 38, -82, 186, -114, -190, 200, 327, 65, 406, 108, -95, 308,
      171, -18, 343, 135, 398, 415, 464, 514, 494, 508, 519, 92, -123, 343, 575, 585, 516, -7, -156,
      209, 574, 613, 621, 670, 107, 989, 210, 961, 246, 254, -12, -108, 97, 281, -143, 41, 173,
      -209, 583, -55, 250, 354, 558, 43, 274, 14, 488, 545, 84, 528, 519, 587, 634, 663, 95, 700,
      94, -184, 730, 742, 162, -10, 708, 692, 773, 707, 855, 811, 703, 790, 871, 806, 9, 867, 840,
      990, 1023, 1409, 194, 1397, 183, 1462, 178, -23, 1403, 247, 172, 1, -32, -170, 72, -508, -46,
      -365, -26, -146, 101, -18, -163, -422, -461, -146, -69, -78, -319, -334, -232, -99, 0, 47,
      -74, 0, -452, 14, -57, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1,};

  private static final int[] MATCH_PRED = {0, 64, 128, 192, 256, 320, 384, 448, 512, 576, 640, 704,
      768, 832, 896, 960, 1024, 1038, 1053, 1067, 1082, 1096, 1111, 1125, 1139, 1154, 1168, 1183,
      1197, 1211, 1226, 1240, 1255, 1269, 1284, 1298, 1312, 1327, 1341, 1356, 1370, 1385, 1399,
      1413, 1428, 1442, 1457, 1471, 1486, 1500, 1514, 1529, 1543, 1558, 1572, 1586, 1601, 1615,
      1630, 1644, 1659, 1673, 1687, 1702, 1716, 1731, 1745, 1760, 1774, 1788, 1803, 1817, 1832,
      1846, 1861, 1875, 1889, 1904, 1918, 1933, 1947, 1961, 1976, 1990, 2005, 2019, 2034, 2047,};

  // Shared by TPAQEncoder and TPAQDecoder so chunk boundaries cannot diverge.
  static int chunkLength(int count) {
    final int length = Math.max(count, 64);

    if (length >= MAX_CHUNK_SIZE)
      return (length / 8 < MAX_CHUNK_SIZE) ? count >> 3 : count >> 4;

    return length;
  }

  static int hash(int x, int y) {
    final int h = x * HASH_SEED ^ y * HASH_SEED;
    return (h >> 1) ^ (h >> 9) ^ (x >> 2) ^ (y >> 3) ^ HASH_SEED;
  }

  static int hashLogical(int x, int y) {
    final int h = x * HASH_SEED ^ y * HASH_SEED;
    return (h >> 1) ^ (h >> 9) ^ (x >>> 2) ^ (y >>> 3) ^ HASH_SEED;
  }

  private static final long FIELD_SEP_MASK = (1L << '\t') | (1L << ' ') | (1L << ',') | (1L << ';');

  private int pr; // next predicted value (0-4095)
  private int c0; // bitwise context: last 0-7 bits with a leading 1 (1-255)
  private int c4; // last 4 whole bytes, last is in low 8 bits
  private int c8; // last 8 to 4 whole bytes, last is in low 8 bits
  private int bpos; // number of bits in c0 (0-7)
  private int pos;
  private int lineStart;
  private int stride;
  private int repeat;
  private int recordEnd;
  private int fieldIdx;
  private int fieldStart;
  private int fieldOff;
  private int fieldHits;
  private final int[] fieldPos = new int[32];   // start position in buffer on the previous line
  private final int[] fieldLen = new int[32];   // byte length on the previous line
  private final int[] fieldScore = new int[32]; // vertical alignment confidence (0..255)
  private int period;
  private int column;
  private int binCount;
  private int matchLen;
  private int matchPos;
  private int matchVal;
  private int hash;
  private final int minBypassLength;
  private final int minBypassProbability;
  private int expectedByte;
  private int pairIndex;
  private int confidenceIndex;
  private boolean watchMatch;
  private boolean attempted;
  private final byte[] byteStates;
  private final byte[] confidenceStates;
  private final int[] byteProbs;
  private final int[] confidenceProbs;
  private final int bsVersion;
  private final int statesMask;
  private final int mixersMask;
  private final int hashMask;
  private final int bufferMask;
  private final LogisticAdaptiveProbMap sse0;
  private final LogisticAdaptiveProbMap sse1;
  private final Mixer[] mixers;
  private Mixer mixer; // current mixer
  private final boolean useDeadband; // Version 8+ model behavior; version 7 keeps legacy updates and contexts.
  private final byte[] buffer;
  private final int[] hashes; // hash table(context, buffer position)
  private final byte[] bigStatesMap; // hash table(context, prediction)
  private final byte[] smallStatesMap0; // hash table(context, prediction)
  private final byte[] smallStatesMap1; // hash table(context, prediction)
  private int cp0; // context pointers
  private int cp1;
  private int cp2;
  private int cp3;
  private int cp4;
  private int cp5;
  private int cp6;
  private int ctx0; // contexts
  private int ctx1;
  private int ctx2;
  private int ctx3;
  private int ctx4;
  private int ctx5;
  private int ctx6;
  private final boolean extra;
  private final boolean useLogicalShift;
  private final boolean useHashTag;
  private final int hashTagMask;
  private boolean pendingPrediction;
  private boolean pendingCp6;
  private int pendingCp6Bit;
  private int contextMatchLen;
  private int pendingSseBit;
  private int mp0, mp1, mp2, mp3, mp4, mp5, mp6, mp7;
  private int mpr;
  private int mlogit;

  TPAQModel(Map<String, Object> ctx, boolean extra) {
    this.extra = extra;
    this.minBypassLength = (ctx == null) ? 6 : (Integer) ctx.getOrDefault("tpaqBypassMinLength", 6);
    this.minBypassProbability =
        (ctx == null) ? 4000 : (Integer) ctx.getOrDefault("tpaqBypassMinProbability", 4000);
    int statesSize = 1 << 28;
    int mixersSize = 1 << 12;
    int hashSize = HASH_SIZE;
    final int extraMem = (this.extra == true) ? 1 : 0;
    int bufferSize = BUFFER_SIZE;
    int ver = 8;
    int blockSizeForTag = 0;

    if (ctx != null) {
      // Java and Go bitstreams generated in version 6 drifted from the C++ bitstreams.
      // Version 7 reconciles the implementations; version 8 adds deadband/byte-bypass/v8 contexts.
      ver = (Integer) ctx.getOrDefault("bsVersion", 8);

      // Block size requested by the user
      // The user can request a big block size to force more states
      final int rbsz = Math.max((Integer) ctx.getOrDefault("blockSize", 32768), 64);

      if (rbsz >= 64 * 1024 * 1024)
        statesSize = 1 << 28;
      else if (rbsz >= 16 * 1024 * 1024)
        statesSize = 1 << 27;
      else if (rbsz >= 4 * 1024 * 1024)
        statesSize = 1 << 26;
      else
        statesSize = (rbsz >= 1024 * 1024) ? 1 << 24 : 1 << 22;

      // Actual size of the current block
      // Too many mixers hurts compression for small blocks.
      // Too few mixers hurts compression for big blocks.
      final int absz = Math.max((Integer) ctx.getOrDefault("size", rbsz), 64);
      blockSizeForTag = absz;

      if (absz >= 32 * 1024 * 1024)
        mixersSize = 1 << 16;
      else if (absz >= 16 * 1024 * 1024)
        mixersSize = 1 << 15;
      else if (absz >= 8 * 1024 * 1024)
        mixersSize = 1 << 14;
      else if (absz >= 4 * 1024 * 1024)
        mixersSize = 1 << 13;
      else
        mixersSize = (absz >= 1024 * 1024) ? 1 << 11 : 1 << 8;

      bufferSize = Math.min(BUFFER_SIZE, rbsz);
      final int mxsz = absz < (1 << 26) ? absz * 16 : 1 << 30;
      hashSize = Math.min(HASH_SIZE, mxsz);
    }

    if (ver > 6) {
      // The ring buffer and hash table use bit masks for indexing.
      // Normalize their sizes to powers of two before creating the masks.
      bufferSize = 1 << Global.log2(bufferSize);
      hashSize = 1 << Global.log2(hashSize);
    }

    this.bsVersion = ver;
    this.useDeadband = (ctx == null) || (this.bsVersion >= 8);
    this.useLogicalShift = (ctx == null) || (this.bsVersion >= TPAQX_LOGICAL_SHIFT_VERSION);
    mixersSize <<= (((this.bsVersion >= 8) ? 3 : 2) * extraMem);
    statesSize <<= (2 * extraMem);
    hashSize <<= (2 * extraMem);

    // Cap hash size
    if ((this.bsVersion > 5) && (hashSize > 1024 * 1024 * 1024))
      hashSize = 1024 * 1024 * 1024;

    // Pack a 6-bit verification tag in bits 31..26 of hashes[] when the block fits
    // without wrapping over the initial zero padding.
    // v8 checks full c4 (findMatch requires len >= 4); v7 checks bytes [-3, -2] (c4 & 0x00FFFF00).
    final int tagPad = this.useDeadband ? 3 : 2;
    this.hashTagMask = this.useDeadband ? 0xFFFFFFFF : 0x00FFFF00;
    this.useHashTag = (this.bsVersion >= 7) && (blockSizeForTag > 0) && (bufferSize > tagPad)
        && (blockSizeForTag <= bufferSize - tagPad);

    this.pr = 2048;
    this.c0 = 1;
    this.bpos = 8;
    this.mpr = 2048;
    this.mixers = new Mixer[mixersSize];

    for (int i = 0; i < this.mixers.length; i++)
      this.mixers[i] = new Mixer();

    this.mixer = this.mixers[0];
    this.bigStatesMap = new byte[statesSize];
    this.smallStatesMap0 = new byte[1 << 16];
    this.smallStatesMap1 = new byte[1 << 24];
    this.hashes = new int[hashSize];
    this.buffer = new byte[bufferSize];
    this.byteStates = new byte[65536];
    this.confidenceStates = new byte[1 << 18];
    this.byteProbs = new int[256];
    this.confidenceProbs = new int[256];
    Arrays.fill(this.byteProbs, 1 << 29);
    Arrays.fill(this.confidenceProbs, 1 << 29);
    this.statesMask = this.bigStatesMap.length - 1;
    this.mixersMask = (this.mixers.length - 1) & ~1;
    this.hashMask = this.hashes.length - 1;
    this.bufferMask = this.buffer.length - 1;
    this.sse0 = (this.extra == true) ? new LogisticAdaptiveProbMap(256, 6)
        : new LogisticAdaptiveProbMap(256, 7);
    this.sse1 = (this.extra == true)
        ? new LogisticAdaptiveProbMap((this.bsVersion >= 8) ? 262144 : 65536, 7)
        : null;
  }

  void updateBit(int bit) {
    this.c0 += (this.c0 + bit);
    this.bpos--;
    this.computePrediction(true, bit);
  }

  void updateLastBit(int bit) {
    final boolean updateState = this.mixer.update(bit, this.useDeadband, this.mpr,
        this.mp0, this.mp1, this.mp2, this.mp3, this.mp4, this.mp5, this.mp6, this.mp7);
    this.c0 += (this.c0 + bit);
    this.bpos--;
    this.advanceByte(this.c0 & 255);

    if (updateState == true) {
      final byte[] table = STATE_TRANSITIONS[bit];
      final byte[] bst = this.bigStatesMap;
      final byte[] sst0 = this.smallStatesMap0;
      final byte[] sst1 = this.smallStatesMap1;
      sst0[this.cp0] = table[sst0[this.cp0] & 0xFF];
      sst1[this.cp1] = table[sst1[this.cp1] & 0xFF];
      bst[this.cp2] = table[bst[this.cp2] & 0xFF];
      bst[this.cp3] = table[bst[this.cp3] & 0xFF];
      bst[this.cp4] = table[bst[this.cp4] & 0xFF];
      bst[this.cp5] = table[bst[this.cp5] & 0xFF];
    }

    // Retain the legacy ordering if cp6 aliases a state read for the next byte.
    this.pendingCp6 = this.extra && updateState;
    this.pendingCp6Bit = bit;
    this.pendingSseBit = bit;
    this.pendingPrediction = true;
  }

  void preparePrediction() {
    // If the code reaches bit prediction after a bypass candidate, its match flag was
    // rejected. Drop that match before predicting the byte's first bit.
    if (this.attempted) {
      this.attempted = false;
      this.matchLen = 0;
      this.contextMatchLen = 0;
    }

    if (this.pendingPrediction)
      this.prepareBytePrediction();
  }

  private void computePrediction(boolean update, int bit) {
    // Get initial predictions
    // It has been observed that accessing memory via [ctx ^ c] is significantly faster
    // on SandyBridge/Windows and slower on SkyLake/Linux except when [ctx & 255 == 0]
    // (with c < 256). Hence, use XOR for ctx5 which is the only context that fulfills
    // the condition.
    final int c = this.c0;
    final int mask = this.statesMask;
    final byte[] bst = this.bigStatesMap;
    final byte[] sst0 = this.smallStatesMap0;
    final byte[] sst1 = this.smallStatesMap1;
    final byte[] table = STATE_TRANSITIONS[bit];
    final boolean updateState = update && this.mixer.update(bit, this.useDeadband, this.mpr,
        this.mp0, this.mp1, this.mp2, this.mp3, this.mp4, this.mp5, this.mp6, this.mp7);

    if (updateState == true) {
      sst0[this.cp0] = table[sst0[this.cp0] & 0xFF];
      sst1[this.cp1] = table[sst1[this.cp1] & 0xFF];
      bst[this.cp2] = table[bst[this.cp2] & 0xFF];
      bst[this.cp3] = table[bst[this.cp3] & 0xFF];
      bst[this.cp4] = table[bst[this.cp4] & 0xFF];
      bst[this.cp5] = table[bst[this.cp5] & 0xFF];
    }

    this.cp0 = this.ctx0 + c;
    final int p0 = STATE_MAP[sst0[this.cp0] & 0xFF];
    this.cp1 = this.ctx1 + c;
    final int p1 = STATE_MAP[sst1[this.cp1] & 0xFF];
    this.cp2 = (this.ctx2 + c) & mask;
    final int p2 = STATE_MAP[bst[this.cp2] & 0xFF];
    this.cp3 = (this.ctx3 + c) & mask;
    final int p3 = STATE_MAP[bst[this.cp3] & 0xFF];
    this.cp4 = (this.ctx4 + c) & mask;
    final int p4 = STATE_MAP[bst[this.cp4] & 0xFF];
    this.cp5 = (this.ctx5 ^ c) & mask;
    final int p5 = STATE_MAP[bst[this.cp5] & 0xFF];

    final int p7 = (this.matchLen == 0) ? 0 : this.getMatchContextPred();
    int p;

    if (this.extra == false) {
      // Mix predictions using NN
      this.mp0 = p0;
      this.mp1 = p1;
      this.mp2 = p2;
      this.mp3 = p3;
      this.mp4 = p4;
      this.mp5 = p5;
      this.mp6 = p7;
      this.mp7 = p7;
      this.mlogit = this.mixer.getLogit(p0, p1, p2, p3, p4, p5, p7, p7);
      p = Global.squash(this.mlogit);
      this.mpr = p;

      // SSE (Secondary Symbol Estimation): v8+ runs unconditionally for TPAQ,
      // while v7 keeps the legacy binCount < (pos >> 3) gate.
      if (this.useDeadband || (this.binCount < (this.pos >> 3))) {
        final int pSse = this.useDeadband
            ? this.sse0.getLogit(bit, this.mlogit, c)
            : this.sse0.get(bit, p, c);
        p = (3 * pSse + p) >> 2;
      }
    } else {
      // One more prediction
      if (update && updateState) {
        bst[this.cp6] = table[bst[this.cp6] & 0xFF];
      } else if (!update && this.pendingCp6) {
        bst[this.cp6] = STATE_TRANSITIONS[this.pendingCp6Bit][bst[this.cp6] & 0xFF];
        this.pendingCp6 = false;
      }

      this.cp6 = (this.ctx6 + c) & mask;
      final int p6 = STATE_MAP[bst[this.cp6] & 0xFF];

      // Mix predictions using NN
      this.mp0 = p0;
      this.mp1 = p1;
      this.mp2 = p2;
      this.mp3 = p3;
      this.mp4 = p4;
      this.mp5 = p5;
      this.mp6 = p6;
      this.mp7 = p7;
      this.mlogit = this.mixer.getLogit(p0, p1, p2, p3, p4, p5, p6, p7);
      p = Global.squash(this.mlogit);
      this.mpr = p;

      // SSE (Secondary Symbol Estimation)
      final int sse1Ctx = (this.bsVersion >= 8)
          ? ((this.ctx0 + c) + (((this.c4 & 0xFF) == ((this.c4 >>> 8) & 0xFF)) ? 65536 : 0)
              + ((this.matchLen > 0) ? 131072 : 0))
          : (this.ctx0 + c);

      if (this.binCount < (this.pos >> 3)) {
        p = this.useDeadband
            ? this.sse1.getLogit(bit, this.mlogit, sse1Ctx)
            : this.sse1.get(bit, p, sse1Ctx);
      } else if ((this.bsVersion >= 8) || (this.binCount >= (this.pos >> 2))) {
        final int pSse = this.useDeadband
            ? this.sse0.getLogit(bit, this.mlogit, c)
            : this.sse0.get(bit, p, c);
        p = (3 * pSse + p) >> 2;
        p = (3 * this.sse1.get(bit, p, sse1Ctx) + p) >> 2;
      } else {
        final int pSse = this.useDeadband
            ? this.sse1.getLogit(bit, this.mlogit, sse1Ctx)
            : this.sse1.get(bit, p, sse1Ctx);
        p = (3 * pSse + p) >> 2;
      }
    }

    this.pr = p + ((p - 2048) >>> 31);
  }

  // Sum how much each byte differs from the byte `k` positions earlier (wrapping around 256)
  // over the 1 KiB window ending at `end`.
  private int deltaSum(int end, int k) {
    int sum = 0;

    for (int i = end - 1024; i < end; i++) {
      final int d = ((this.buffer[i & this.bufferMask] & 0xFF)
          - (this.buffer[(i - k) & this.bufferMask] & 0xFF)) & 0xFF;
      sum += (d <= 128) ? d : (256 - d);
    }

    return sum;
  }

  // Compare the candidate stride with its neighbor to reject runs and padding.
  private boolean checkPeriod(int end, int period) {
    // For 3- and 4-byte audio/image samples, check that over this 1 KiB window
    // the average byte change at `period` is < 48/byte, < 60% of both neighbors,
    // and at least 1.5/byte (3 * 512 = 1536) smaller than both neighbors.
    if ((period == 3) || (period == 4)) {
      final int dk = this.deltaSum(end, period);
      final int adj = Math.min(this.deltaSum(end, period - 1), this.deltaSum(end, period + 1));
      return (dk < 48 * 1024) && (dk * 5 < adj * 3) && (adj - dk > 3 * 512);
    }

    int hits = 0;
    int adjacent = 0;

    for (int i = end - 1024; i < end; i++) {
      final byte b = this.buffer[i & this.bufferMask];

      if (b == this.buffer[(i - period) & this.bufferMask])
        hits++;

      if (b == this.buffer[(i - period - 1) & this.bufferMask])
        adjacent++;
    }

    return (hits > 128) && (hits > 4 * adjacent);
  }

  // Detect a repeating binary record stride (2..128 bytes) by scanning the
  // last 1 KiB ending at `end`, then confirming on earlier windows.
  private int detectPeriod(int end) {
    int binWin = 0;
    int nonText = 0;

    for (int i = end - 1024; i < end; i++) {
      final int b = this.buffer[i & this.bufferMask] & 0xFF;

      if (b >= 0x80) {
        binWin++;
        nonText++;
      } else if ((b < 32) && (b != '\t') && (b != '\n') && (b != '\r')) {
        nonText++;
      }
    }

    // First check for 3-byte (RGB) or 4-byte (16-bit stereo audio / RGBA) sample spacing.
    if (nonText >= 256) {
      int bestK = 0;
      int bestDk = 1 << 30;
      final int prevEnd = (end <= 32768) ? (end - 8192) : (end - 32768);

      for (int k = 3; k <= 4; k++) {
        if (this.checkPeriod(end, k) && this.checkPeriod(prevEnd, k)) {
          final int dk = this.deltaSum(end, k);

          // Skip 4-byte spacing if 2-byte spacing is already closer
          // (avoids mistaking 2-byte data for 4-byte data).
          if ((k == 4) && (dk * 5 >= this.deltaSum(end, 2) * 3))
            continue;

          if (dk < bestDk) {
            bestDk = dk;
            bestK = k;
          }
        }
      }

      if (bestK != 0)
        return bestK;
    }

    // Require >= 25% high-bit bytes for general binary record detection.
    if (binWin < 256)
      return 0;

    int best = 0;
    int candidate = 0;
    int total = 0;

    for (int k = 1; k <= 128; k++) {
      int hits = 0;

      for (int i = end - 1024; i < end; i++) {
        if (this.buffer[i & this.bufferMask] == this.buffer[(i - k) & this.bufferMask])
          hits++;
      }

      total += hits;

      // Prefer the shorter period when a multiple scores within 5%.
      if (hits > best + best / 20) {
        best = hits;
        candidate = k;
      }
    }

    // Require > 12.5% matches and a strong peak above mean (4x at 16 KiB, 8x at 128 KiB).
    final int mult = (end <= 32768) ? 32 : 16;

    if ((candidate < 2) || (best <= 128) || (best * mult <= total))
      return 0;

    if (end <= 32768)
      return (this.checkPeriod(end - 8192, candidate) && this.checkPeriod(end, candidate))
          ? candidate : 0;

    return (this.checkPeriod(end - 32768, candidate)
        && this.checkPeriod(end - 16384, candidate)
        && this.checkPeriod(end, candidate)) ? candidate : 0;
  }

  // For structured files/records, score the finished field against the same
  // field on the previous line, save its span for the next line, and reset counters.
  private void advanceField(boolean endOfLine) {
    if (this.fieldIdx < 32) {
      final int idx = this.fieldIdx;
      final boolean aligned = (this.fieldOff > 0) && (this.fieldLen[idx] > 0)
          && (this.fieldHits * 2 >= this.fieldOff);
      this.fieldScore[idx] = aligned ? Math.min(255, this.fieldScore[idx] + 16)
          : Math.max(0, this.fieldScore[idx] - 24);
      this.fieldPos[idx] = this.fieldStart;
      this.fieldLen[idx] = Math.min(this.fieldOff, 65535);
    }

    if (endOfLine) {
      for (int i = this.fieldIdx + 1; i < 32; i++) {
        this.fieldLen[i] = 0;
        this.fieldScore[i] = Math.max(0, this.fieldScore[i] - 24);
      }

      this.fieldIdx = 0;
    } else {
      this.fieldIdx++;
    }

    this.fieldStart = this.pos;
    this.fieldOff = 0;
    this.fieldHits = 0;
  }

  private void advanceByte(int value) {
    this.contextMatchLen = this.matchLen;
    this.buffer[this.pos & this.bufferMask] = (byte) value;
    this.pos++;

    // Track active binary period (recheck every 64 KiB) or probe at 16 KiB and 128 KiB.
    if (this.period != 0) {
      if (++this.column == this.period)
        this.column = 0;

      if (((this.pos & 0xFFFF) == 0) && !this.checkPeriod(this.pos, this.period))
        this.period = this.column = 0;
    } else if (((this.pos == 16384) || (this.pos == 131072)) && (this.bsVersion >= 8)
        && (this.bufferMask >= this.pos - 1)) {
      this.period = this.detectPeriod(this.pos);
    }

    // Track fixed-width lines and variable-length delimited fields in structured text records.
    if (this.bsVersion >= 8) {
      if (value == '\n') {
        final int len = this.pos - this.lineStart;
        this.repeat = (len == this.stride) ? this.repeat + 1 : 0;
        this.stride = len;
        this.lineStart = this.pos;
        this.recordEnd = ((this.repeat >= 2) && (len >= 8) && (len <= 1024)) ? this.pos + len : 0;

        if ((this.period == 0) && (this.binCount < (this.pos >> 2)))
          this.advanceField(true);
      } else if ((this.period == 0) && (this.binCount < (this.pos >> 2))) {
        // Common structured record separators: space, tab, comma, semicolon, pipe.
        final boolean isSep = (((value & ~63) == 0) && (((FIELD_SEP_MASK >>> value) & 1L) != 0))
            || (value == '|');

        if (isSep) {
          if ((value != ' ') || ((this.c4 & 0xFF) != ' '))
            this.advanceField(false);
          else
            this.fieldStart = this.pos;
        } else if (value != '\r') {
          // Count bytes matching the previous line at the same (field, offset).
          if (this.fieldIdx < 32) {
            final int fPos = this.fieldPos[this.fieldIdx];
            final int fLen = this.fieldLen[this.fieldIdx];

            if ((this.fieldOff < fLen)
                && (Integer.compareUnsigned(this.pos - fPos, this.bufferMask) <= 0)) {
              final int ab = this.buffer[(fPos + this.fieldOff) & this.bufferMask] & 0xFF;
              final boolean digBoth = (value >= '0') && (value <= '9') && (ab >= '0') && (ab <= '9');

              if ((value == ab) || digBoth)
                this.fieldHits++;
            }
          }

          this.fieldOff++;
        }
      }
    }

    this.c8 = (this.c8 << 8) | (this.c4 >>> 24);
    this.c4 = (this.c4 << 8) | (value & 0xFF);
    this.hash = (((this.hash * HASH_SEED) << 4) + this.c4) & this.hashMask;
    this.c0 = 1;
    this.bpos = 8;
    this.binCount += ((this.c4 >> 7) & 1);

    this.findMatch();

    // matchVal is only consumed when matchLen > 0; avoid reading buffer on misses.
    if (this.matchLen > 0)
      this.matchVal = (this.buffer[this.matchPos & this.bufferMask] & 0xFF) | 0x100;

    // Keep track of current position (with optional 6-bit tag in bits 31..26)
    this.hashes[this.hash] = this.useHashTag
        ? ((((this.c4 & this.hashTagMask) * HASH_TAG) & 0xFC000000) | this.pos)
        : this.pos;
  }

  void skipByte(int value) {
    // The byte flag is coded outside the bit predictor. Complete the one
    // deferred state transition from the preceding byte, then advance the
    // byte contexts without running eight bit-level updates.
    if (this.pendingCp6) {
      this.bigStatesMap[this.cp6] =
          STATE_TRANSITIONS[this.pendingCp6Bit][this.bigStatesMap[this.cp6] & 0xFF];
      this.pendingCp6 = false;
    }

    this.advanceByte(value);
    this.pendingPrediction = true;
  }

  int getByteBypassProbability() {
    this.attempted = false;
    this.watchMatch = (this.matchLen >= this.minBypassLength) && (this.matchLen > 0);

    // A negative result makes the caller use the regular eight-bit path.
    if (this.watchMatch == false)
      return -1;

    this.expectedByte = this.matchVal & 255;
    this.pairIndex = ((this.c4 & 255) << 8) | this.expectedByte;
    this.confidenceIndex = this.hash & ((1 << 18) - 1);
    final int p1 = this.byteProbs[this.byteStates[this.pairIndex] & 0xFF] >>> 18;
    final int p2 = this.confidenceProbs[this.confidenceStates[this.confidenceIndex] & 0xFF] >>> 18;
    final int p = (p1 + 7 * p2 + 4) >> 3;

    if (p <= this.minBypassProbability)
      return -1;

    this.attempted = true;
    return p < 4095 ? p : 4095;
  }

  int getExpectedByte() {
    return this.expectedByte;
  }

  boolean updateByteBypass(int value) {
    if (this.watchMatch == false) {
      this.attempted = false;
      return false;
    }

    final boolean matched = value == this.expectedByte;
    final int s1 = this.byteStates[this.pairIndex] & 0xFF;
    final int s2 = this.confidenceStates[this.confidenceIndex] & 0xFF;
    final int y = matched ? 1 : 0;
    this.byteProbs[s1] += ((y << 30) - this.byteProbs[s1]) >> 10;
    this.confidenceProbs[s2] += ((y << 30) - this.confidenceProbs[s2]) >> 10;
    this.byteStates[this.pairIndex] = STATE_TRANSITIONS[y][s1];
    this.confidenceStates[this.confidenceIndex] = STATE_TRANSITIONS[y][s2];
    final boolean bypass = this.attempted && matched;
    this.attempted = false;
    return bypass;
  }

  private void setBinaryContext6() {
    this.ctx6 = (this.useLogicalShift == true)
        ? hashLogical(this.c4 & MASK_FFFF0000, this.c8 >>> 16)
        : hash(this.c4 & MASK_FFFF0000, this.c8 >> 16);
  }

  private void prepareBytePrediction() {
    this.pendingPrediction = false;
    this.ctx2 = createContext(2, this.c4 & 0x00FFFFFF);
    this.ctx3 = createContext(3, this.c4);

    // For periodic binary data, mix by column and use the preceding record.
    if (this.period != 0) {
      final int col = this.column;
      final int above = this.buffer[(this.pos - this.period) & this.bufferMask] & 0xFF;
      this.ctx1 = ((col << 8) | (this.c4 & 0xFF)) << 8;
      this.ctx4 = createContext(4, (col << 8) | above);
      this.ctx5 = createContext(5, (col << 16) | (this.c4 & 0xFFFF));

      // For 3- and 4-byte audio/image samples, predict the next byte by continuing
      // the trend of the last two samples in the same channel, and pick a mixer
      // by channel, brightness/level band, and match state.
      if ((this.period == 3) || (this.period == 4)) {
        final int prev2 = this.buffer[(this.pos - (this.period << 1)) & this.bufferMask] & 0xFF;
        final int pred = (2 * above - prev2) & 0xFF;
        this.ctx0 = pred << 8;
        this.mixer = this.mixers[((((col << 3) | (above >> 5)) << 1) & this.mixersMask)
            + ((this.contextMatchLen != 0) ? 1 : 0)];
      } else {
        this.ctx0 = col << 8;
        this.mixer = this.mixers[(col << 1) & this.mixersMask];
      }

      if (this.extra == true)
        this.setBinaryContext6();

      this.computePrediction(false, this.pendingSseBit);
      return;
    }

    // Select Neural Net
    this.mixer = this.mixers[(this.c4 & this.mixersMask) + ((this.contextMatchLen != 0) ? 1 : 0)];

    // Add contexts to NN
    this.ctx0 = (this.c4 & 0xFF) << 8;
    this.ctx1 = (this.c4 & 0xFFFF) << 8;

    if (this.binCount < (this.pos >> 2)) {
      // Mostly text or mixed
      this.ctx4 = (!this.extra && this.useDeadband && (this.contextMatchLen == 0))
          ? createContext(4, this.c4 & 0xF0F0F0FF)
          : createContext(this.ctx1, this.c4 ^ (this.c8 & 0xFFFF));
      this.ctx5 = (this.c8 & MASK_F0F0F000)
          | ((this.useLogicalShift == true) ? (this.c4 & MASK_F0F0F000) >>> 4
                                              : (this.c4 & MASK_F0F0F000) >> 4);

      if (this.extra == true) {
        final int h1 =
            ((this.c4 & MASK_80808080) == 0) ? this.c4 & MASK_4F4FFFFF : this.c4 & MASK_80808080;
        final int h2 =
            ((this.c8 & MASK_80808080) == 0) ? this.c8 & MASK_4F4FFFFF : this.c8 & MASK_80808080;
        this.ctx6 = (this.useLogicalShift == true)
            ? hashLogical(h1 << 2, h2 >>> 2) : hash(h1 << 2, h2 >> 2);
      }
    } else {
      // Mostly binary
      this.ctx4 = createContext(HASH_SEED + this.contextMatchLen, this.c4 ^ (this.c4 & 0x000FFFFF));
      this.ctx5 = this.ctx0 | (this.c8 << 16);

      if (this.extra == true)
        this.setBinaryContext6();
    }

    // In fixed-width records, the byte above often predicts the next byte.
    // Require three equal-length lines before using a column-specific
    // context and mixer to avoid accidental matches in ordinary text.
    if ((this.extra || (this.binCount < (this.pos >> 2))) && (Integer.compareUnsigned(this.pos, this.recordEnd) < 0)) {
      final int col = this.pos - this.lineStart;
      final int above = this.buffer[(this.pos - this.stride) & this.bufferMask] & 0xFF;
      if (this.extra && (this.bsVersion >= 8))
        this.ctx4 = createContext(HASH_SEED + this.contextMatchLen, this.c4 ^ (this.c4 & 0x000FFFFF));
      this.ctx5 = createContext(5, col * 0x9E3779B1 ^ (above << 16) ^ (this.c4 & 0xFFFF));
      final int idx = ((col * 257 + (this.c4 & 0xFF)) << 1) & this.mixersMask;
      this.mixer = this.mixers[idx + ((this.contextMatchLen != 0) ? 1 : 0)];
    }
    // In variable-length structured files/records (logs, CSVs), align
    // high-confidence fields with the previous line's same field.
    else if ((this.bsVersion >= 8) && (this.binCount < (this.pos >> 2)) && (this.fieldIdx < 32)) {
      final int fPos = this.fieldPos[this.fieldIdx];
      final int fLen = this.fieldLen[this.fieldIdx];

      // Activate once vertical alignment confidence reaches 64 (~4 aligned lines),
      // up through the previous field's trailing separator, while still in the ring buffer.
      if ((this.fieldScore[this.fieldIdx] >= 64) && (this.fieldOff <= fLen)
          && (Integer.compareUnsigned(this.pos - fPos, this.bufferMask) <= 0)) {
        // Fetch the byte at the same (field, offset) on the previous line and pack
        // (fieldIdx, clamped offset) into a 10-bit position ID to index ctx5 and the mixer.
        final int above = this.buffer[(fPos + this.fieldOff) & this.bufferMask] & 0xFF;
        final int fid = (this.fieldIdx << 5) | Math.min(this.fieldOff, 31);
        this.ctx5 = createContext(5, (fid * 0x9E3779B1) ^ (above << 16) ^ (this.c4 & 0xFFFF));
        final int idx = ((fid * 257 + (this.c4 & 0xFF)) << 1) & this.mixersMask;
        this.mixer = this.mixers[idx + ((this.contextMatchLen != 0) ? 1 : 0)];
      }
    }

    this.computePrediction(false, this.pendingSseBit);
  }

  private void findMatch() {
    // Update ongoing sequence match or detect match in the buffer (LZ like)
    if (this.matchLen > 0) {
      if (this.matchLen < MAX_LENGTH)
        this.matchLen++;

      this.matchPos++;
      return;
    }

    // Retrieve match position
    final int entry = this.hashes[this.hash];

    if (entry == 0)
      return;

    if (this.useHashTag == true) {
      if (((entry ^ ((this.c4 & this.hashTagMask) * HASH_TAG)) & 0xFC000000) != 0)
        return;

      this.matchPos = entry & 0x03FFFFFF;
    } else {
      this.matchPos = entry;
    }

    // Detect match
    if ((this.matchPos != 0)
        && (Integer.compareUnsigned(this.pos - this.matchPos, this.bufferMask) <= 0)) {
      final int start = this.useDeadband ? 1 : 2;
      final int maxR = MAX_LENGTH + start - 1;
      int r = start;

      // Compare 8 bytes at once when both logical ranges are physically
      // contiguous. Wrapping ranges use the scalar path below.
      while (r + 7 <= maxR) {
        final int p0 = (this.pos - r - 7) & this.bufferMask;
        final int p1 = (this.matchPos - r - 7) & this.bufferMask;

        if ((p0 > this.bufferMask - 7) || (p1 > this.bufferMask - 7))
          break;

        // Read as big endian so the newest byte (pos - r) is in the low bits,
        // allowing numberOfTrailingZeros() to count backward matching bytes directly.
        final long diff = Memory.BigEndian.readLong64(this.buffer, p0)
            ^ Memory.BigEndian.readLong64(this.buffer, p1);

        if (diff != 0L) {
          final int len = (r - start) + (Long.numberOfTrailingZeros(diff) >>> 3);
          this.matchLen = this.useDeadband ? ((len >= 4) ? len - 1 : 0) : (len & ~1);
          return;
        }

        r += 8;
      }

      while (r <= maxR) {
        if (this.buffer[(this.pos - r) & this.bufferMask]
            != this.buffer[(this.matchPos - r) & this.bufferMask])
          break;

        r++;
      }

      final int len = r - start;
      this.matchLen = this.useDeadband ? ((len >= 4) ? len - 1 : 0) : (len & ~1);
    }
  }

  /**
   * Returns a prediction from the match model.
   *
   * @return The prediction from the match model, in the range [-2047, 2048].
   */
  private int getMatchContextPred() {
    if (this.c0 == (this.matchVal >>> this.bpos)) {
      return (((this.matchVal >> (this.bpos - 1)) & 1) != 0)
          ? MATCH_PRED[this.matchLen - 1]
          : -MATCH_PRED[this.matchLen - 1];
    }

    this.matchLen = 0;
    return 0;
  }

  /**
   * Creates a context value by combining a context ID and an existing context.
   *
   * @param ctxId The ID of the context.
   * @param cx The existing context value.
   * @return A new context value.
   */
  private static int createContext(int ctxId, int cx) {
    cx = cx * 987654323 + ctxId;
    cx = (cx << 16) | (cx >>> 16);
    return cx * 123456791 + ctxId;
  }

  int prediction() {
    return this.pr;
  }

  /**
   * A neural network-based mixer that combines predictions from multiple models.
   * Per-bit scratch inputs/outputs live on {@code TPAQModel} to keep each mixer compact.
   */
  static class Mixer {
    private static final int BEGIN_LEARN_RATE = 60 << 7;
    static final int END_LEARN_RATE = 11 << 7;

    private int skew;
    private int w0, w1, w2, w3, w4, w5, w6, w7;
    private int learnRate;

    Mixer() {
      this.w0 = this.w1 = this.w2 = this.w3 = 32768;
      this.w4 = this.w5 = this.w6 = this.w7 = 32768;
      this.learnRate = BEGIN_LEARN_RATE;
    }

    // Adjust weights to minimize coding cost of last prediction
    boolean update(int bit, boolean useDeadband, int pr,
        int p0, int p1, int p2, int p3, int p4, int p5, int p6, int p7) {
      final int error = (bit << 12) - pr;

      if ((useDeadband == true) && (error >= -64) && (error <= 64))
        return false;

      final int err = (error * this.learnRate) >> 10;

      if (err == 0)
        return true;

      // Quickly decaying learn rate
      this.learnRate -= ((END_LEARN_RATE - this.learnRate) >>> 31);
      this.skew += err;

      // Train Neural Network: update weights
      this.w0 += ((p0 * err) >> 12);
      this.w1 += ((p1 * err) >> 12);
      this.w2 += ((p2 * err) >> 12);
      this.w3 += ((p3 * err) >> 12);
      this.w4 += ((p4 * err) >> 12);
      this.w5 += ((p5 * err) >> 12);
      this.w6 += ((p6 * err) >> 12);
      this.w7 += ((p7 * err) >> 12);
      return true;
    }

    int getLogit(int p0, int p1, int p2, int p3, int p4, int p5, int p6, int p7) {
      // Neural Network dot product (sum weights*inputs)
      return (this.w0 * p0 + this.w1 * p1 + this.w2 * p2 + this.w3 * p3
          + this.w4 * p4 + this.w5 * p5 + this.w6 * p6 + this.w7 * p7
          + this.skew + 65536) >> 17;
    }
  }

}
