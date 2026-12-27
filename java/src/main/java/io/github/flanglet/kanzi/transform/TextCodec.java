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

import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Arrays;
import io.github.flanglet.kanzi.ByteTransform;
import io.github.flanglet.kanzi.Global;
import io.github.flanglet.kanzi.Magic;
import io.github.flanglet.kanzi.Memory;
import io.github.flanglet.kanzi.SliceByteArray;


// Simple one-pass text codec. Uses a default (small) static dictionary
// or potentially larger custom one. Generates a dynamic dictionary.
public final class TextCodec implements ByteTransform {
  private static final int THRESHOLD1 = 128;
  private static final int THRESHOLD2 = THRESHOLD1 * THRESHOLD1;
  private static final int THRESHOLD3 = 64;
  private static final int THRESHOLD4 = THRESHOLD3 * 128;
  private static final int V7_INDEX_THRESHOLD2 = 63;
  private static final int V7_INDEX_THRESHOLD3 = 8255;
  private static final int V8_INDEX_THRESHOLD3 = 14399;
  private static final int MAX_DICT_SIZE = 1 << 19;
  private static final int MAX_WORD_LENGTH = 31;
  private static final int MIN_BLOCK_SIZE = 1024;
  private static final int MAX_BLOCK_SIZE = 1 << 30; // 1 GB
  private static final int LOG_HASHES_SIZE = 13; // 32 KB
  public static final byte LF = 0x0A;
  public static final byte CR = 0x0D;
  public static final byte ESCAPE_TOKEN1 = 0x0F; // dictionary word preceded by space symbol
  public static final byte ESCAPE_TOKEN2 = 0x0E; // toggle upper/lower case of first word char
  private static final byte ESCAPE_2B_TOKEN1 = 0x1F;
  private static final byte ESCAPE_2B_TOKEN2 = 0x1E;
  private static final byte ESCAPE_3B_TOKEN1 = 0x1D;
  private static final byte ESCAPE_3B_TOKEN2 = 0x1C;
  private static final byte[] ESCAPES = {
      ESCAPE_TOKEN2, ESCAPE_TOKEN1, ESCAPE_3B_TOKEN2, ESCAPE_3B_TOKEN1, ESCAPE_2B_TOKEN2, ESCAPE_2B_TOKEN1
  };
  private static final int HASH1 = 0x7FEB352D;
  private static final int HASH2 = 0x846CA68B;
  private static final byte MASK_FLIP_CASE = (byte) 0x80;
  private static final int MASK_NOT_TEXT = 0x80;
  private static final int MASK_CRLF = 0x40;
  private static final int MASK_ELIDE_LIT_SPACE = 0x20;
  private static final int MASK_TEXT_CODEC = 0x10;
  private static final int MASK_DT = 0x0F;
  private static final int MASK_LENGTH = 0x0007FFFF; // 19 bits

  private static final boolean[] DELIMITER_CHARS = initDelimiterChars();

  private static boolean[] initDelimiterChars() {
    boolean[] res = new boolean[256];

    for (int i = 0; i < 256; i++) {
      if ((i >= ' ') && (i <= '/')) // [ !"#$%&'()*+,-./]
        res[i] = true;
      else if ((i >= ':') && (i <= '?')) // [:;<=>?]
        res[i] = true;
      else {
        switch (i) {
          case '\n':
          case '\t':
          case '\r':
          case '_':
          case '|':
          case '{':
          case '}':
          case '[':
          case ']':
            res[i] = true;
            break;
          default:
            res[i] = false;
        }
      }
    }

    return res;
  }

  // Default dictionary
  // 1024 of the most common English words with at least 2 chars.
  private static final byte[] DICT_EN_1024 =
      ("TheBeAndOfInToWithItThatForYouHeHaveOnSaidSayAtButWeByHadTheyAsW"
          + "ouldWhoOrCanMayDoThisWasIsMuchAnyFromNotSheWhatTheirWhichGetGive"
          + "HasAreHimHerComeMyOurWereWillSomeBecauseThereThroughTellWhenWork"
          + "ThemYetUpOwnOutIntoJustCouldOverOldThinkDayWayThanLikeOtherHowTh"
          + "enItsPeopleTwoMoreTheseBeenNowWantFirstNewUseSeeTimeManManyThing"
          + "MakeHereWellOnlyHisVeryAfterWithoutAnotherNoAllBelieveBeforeOffT"
          + "houghSoAgainstWhileLastTooDownTodaySameBackTakeEachDifferentWher"
          + "eBetweenThoseEvenSeenUnderAboutOneAlsoFactMustActuallyPreventExp"
          + "ectContainConcernIfSchoolYearGoingCannotDueEverTowardGirlFirmGla"
          + "ssGasKeepWorldStillWentShouldSpendStageDoctorMightJobGoContinueE"
          + "veryoneNeverAnswerFewMeanDifferenceTendNeedLeaveTryNiceHoldSomet"
          + "hingAskWarmLipCoverIssueHappenTurnLookSureDiscoverFightMadDirect"
          + "ionAgreeSomeoneFailRespectNoticeChoiceBeginThreeSystemLevelFeelM"
          + "eetCompanyBoxShowPlayLiveLetterEggNumberOpenProblemFatHandMeasur"
          + "eQuestionCallRememberCertainPutNextChairStartRunRaiseGoalReallyH"
          + "omeTeaCandidateMoneyBusinessYoungGoodCourtFindKnowKindHelpNightC"
          + "hildLotYourUsEyeYesWordBitVanMonthHalfLowMillionHighOrganization"
          + "RedGreenBlueWhiteBlackYourselfEightBothLittleHouseLetDespiteProv"
          + "ideServiceHimselfFriendDescribeFatherDevelopmentAwayKillTripHour"
          + "GameOftenPlantPlaceEndAmongSinceStandDesignParticularSuddenlyMem"
          + "berPayLawBookSilenceAlmostIncludeAgainEitherToolFourOnceLeastExp"
          + "lainIdentifyUntilSiteMinuteCoupleWeekMatterBringDetailInformatio"
          + "nNothingAnythingEverythingAgoLeadSometimesUnderstandWhetherNatur"
          + "eTogetherFollowParentStopIndeedDifficultPublicAlreadySpeakMainta"
          + "inRemainHearAllowMediaOfficeBenefitDoorHugPersonLaterDuringWarHi"
          + "storyArgueWithinSetArticleStationMorningWalkEventWinChooseBehavi"
          + "orShootFireFoodTitleAroundAirTeacherGapSubjectEnoughProveAcrossA"
          + "lthoughHeadFootSecondBoyMainLieAbleCivilTableLoveProcessOfferStu"
          + "dentConsiderAppearStudyBuyNearlyHumanEvidenceTextMethodIncluding"
          + "SendRealizeSenseBuildControlAudienceSeveralCutCollegeInterestSuc"
          + "cessSpecialRiskExperienceBehindBetterResultTreatFiveRelationship"
          + "AnimalImproveHairStayTopReducePerhapsLateWriterPickElseSignifica"
          + "ntChanceHotelGeneralRockRequireAlongFitThemselvesReportCondition"
          + "ReachTruthEffortDecideRateEducationForceGardenDrugLeaderVoiceQui"
          + "teWholeSeemMindFinallySirReturnFreeStoryRespondPushAccordingBrot"
          + "herLearnSonHopeDevelopFeelingReadCarryDiseaseRoadVariousBallCase"
          + "OperationCloseVisitReceiveBuildingValueResearchFullModelJoinSeas"
          + "onKnownDirectorPositionPlayerSportErrorRecordRowDataPaperTheoryS"
          + "paceEveryFormSupportActionOfficialWhoseIdeaHappyHeartBestTeamPro"
          + "jectHitBaseRepresentTownPullBusMapDryMomCatDadRoomSmileFieldImpa"
          + "ctFundLargeDogHugePrepareEnvironmentalProduceHerselfTeachOilSuch"
          + "SituationTieCostIndustrySkinStreetImageItselfPhonePriceWearMostS"
          + "unSoonClearPracticePieceWaitRecentImportantProductLeftWallSeries"
          + "NewsShareMovieKidNorSimplyWifeOntoCatchMyselfFineComputerSongAtt"
          + "entionDrawFilmRepublicanSecurityScoreTestStockPositiveCauseCentu"
          + "ryWindowMemoryExistListenStraightCultureBillionFormerDecisionEne"
          + "rgyMoveSummerWonderRelateAvailableLineLikelyOutsideShotShortCoun"
          + "tryRoleAreaSingleRuleDaughterMarketIndicatePresentLandCampaignMa"
          + "terialPopulationEconomyMedicalHospitalChurchGroundThousandAuthor"
          + "ityInsteadRecentlyFutureWrongInvolveLifeHeightIncreaseRightBankC"
          + "ulturalCertainlyWestExecutiveBoardSeekLongOfficerStatementRestBa"
          + "yDealWorkerResourceThrowForwardPolicyScienceEyesBedItemWeaponFil"
          + "lPlanMilitaryGunHotHeatAddressColdFocusForeignTreatmentBloodUpon"
          + "CourseThirdWatchAffectEarlyStoreThusSoundEverywhereBabyAdministr"
          + "ationMouthPageEnterProbablyPointSeatNaturalRaceFarChallengePassA"
          + "pplyMailUsuallyMixToughClearlyGrowFactorStateLocalGuyEastSaveSou"
          + "thSceneMotherCareerQuicklyCentralFaceIceAboveBeyondPictureNetwor"
          + "kManagementIndividualWomanSizeSpeedBusySeriousOccurAddReadySignC"
          + "ollectionListApproachChargeQualityPressureVoteNotePartRealWebCur"
          + "rentDetermineTrueSadWhateverBreakWorryCupParticularlyAmountAbili"
          + "tyEatRecognizeSitCharacterSomebodyLossDegreeEffectAttackStaffMid"
          + "dleTelevisionWhyLegalCapitalTradeElectionEverybodyDropMajorViewS"
          + "tandardBillEmployeeDiscussionOpportunityAnalysisTenSuggestLawyer"
          + "HusbandSectionBecomeSkillSisterStyleCrimeProgramCompareCapMissBa"
          + "dSortTrainingEasyNearRegionStrategyPurposePerformTechnologyEcono"
          + "micBudgetExampleCheckEnvironmentDoneDarkTermRatherLaughGuessCarL"
          + "owerHangPastSocialForgetHundredRemoveManagerEnjoyExactlyDieFinal"
          + "MaybeHealthFloorChangeAmericanPoorFunEstablishTrialSpringDinnerB"
          + "igThankProtectAvoidImagineTonightStarArmFinishMusicOwnerCryArtPr"
          + "ivateOthersSimplePopularReflectEspeciallySmallLightMessageStepKe"
          + "yPeaceProgressMadeSideGreatFixInterviewManageNationalFishLoseCam"
          + "eraDiscussEqualWeightPerformanceSevenWaterProductionPersonalCell"
          + "PowerEveningColorInsideBarUnitLessAdultWideRangeMentionDeepEdgeS"
          + "trongHardTroubleNecessarySafeCommonFearFamilySeaDreamConferenceR"
          + "eplyPropertyMeetingAlwaysStuffAgencyDeathGrowthSellSoldierActHea"
          + "vyWetBagMarriageDeadSingRiseDecadeWhomFigurePoliceBodyMachineCat"
          + "egoryAheadFrontCareOrderRealityPartnerYardBeatViolenceTotalDefen"
          + "seWriteConsumerCenterGroupThoughtModernTaskCoachReasonAgeFingerS"
          + "pecificConnectionWishResponsePrettyMovementCardLogNumberSumTreeE"
          + "ntireCitizenThroughoutPetSimilarVictimNewspaperThreatClassShakeS"
          + "ourceAccountPainFallRichPossibleAcceptSolidTravelTalkSaidCreateN"
          + "onePlentyPeriodDefineNormalRevealDrinkAuthorServeNameMomentAgent"
          + "DocumentActivityAnywayAfraidTypeActiveTrainInterestingRadioDange"
          + "rGenerationLeafCopyMatchClaimAnyoneSoftwarePartyDeviceCodeLangua"
          + "geLinkHoweverConfirmCommentCityAnywhereSomewhereDebateDriveHighe"
          + "rBeautifulOnlineFanPriorityTraditionalSixUnited").getBytes(StandardCharsets.UTF_8);

  private static final DictEntry[] STATIC_DICTIONARY = new DictEntry[1024];
  private static final int STATIC_DICT_WORDS =
      createDictionary(DICT_EN_1024, STATIC_DICTIONARY, 1024, 0);

  private ByteTransform delegate;
  private Map<String, Object> ctx;
  private int encodingType;
  private int bsVersion;


  public TextCodec() {
    this.ctx = null;
    this.encodingType = 0;
    this.bsVersion = 8;
    this.setEncodingType(1);
  }


  public TextCodec(Map<String, Object> ctx) {
    this.ctx = ctx;
    this.encodingType = 0;
    this.bsVersion = (ctx == null) ? 8 : (int) ctx.getOrDefault("bsVersion", 8);
    this.setEncodingType((ctx == null) ? 1 : (int) ctx.getOrDefault("textcodec", 1));
  }

  private void setEncodingType(int encodingType) {
    if ((this.delegate != null) && (this.encodingType == encodingType))
      return;

    this.encodingType = encodingType;
    this.delegate = (encodingType == 1) ?
        ((this.ctx == null) ? new TextCodec1() : new TextCodec1(this.ctx)) :
        ((this.ctx == null) ? new TextCodec2() : new TextCodec2(this.ctx));
  }


  // Create dictionary from array of words
  private static int createDictionary(byte[] words, DictEntry[] dict, int maxWords, int startWord) {
    int anchor = 0;
    int h = HASH1;
    int nbWords = startWord;

    for (int i = 0; ((i < words.length) && (nbWords < maxWords)); i++) {
      if (isText(words[i]) == false)
        continue;

      if (isUpperCase(words[i])) {
        if (i > anchor) {
          dict[nbWords] = new DictEntry(words, anchor, h, nbWords, i - anchor);
          nbWords++;
          anchor = i;
          h = HASH1;
        }

        words[i] ^= 0x20;
      }

      h = h * HASH1 ^ words[i] * HASH2;
    }

    if (nbWords < maxWords) {
      dict[nbWords] = new DictEntry(words, anchor, h, nbWords, words.length - anchor);
      nbWords++;
    }

    return nbWords;
  }


  private static boolean isText(byte val) {
    return isLowerCase((byte) (val | 0x20));
  }


  private static boolean isLowerCase(byte val) {
    return (val >= 'a') && (val <= 'z');
  }


  private static boolean isUpperCase(byte val) {
    return (val >= 'A') && (val <= 'Z');
  }


  public static boolean isDelimiter(byte val) {
    return DELIMITER_CHARS[val & 0xFF];
  }


  // Analyze the block and return an 8-bit status (see MASK flags constants)
  // The goal is to detect test data amenable to pre-processing.
  public static int computeStats(byte[] block, final int start, final int end, int[] freqs0,
      boolean strict) {
    // This is going to fail if the block is not the first of the file.
    // But this is a cheap test, good enough for fast mode.
    if ((strict == false) && (Magic.getType(block, start) != Magic.NO_MAGIC))
      return TextCodec.MASK_NOT_TEXT;

    final int count = end - start;
    Global.computeHistogramOrder0(block, start, end, freqs0, false);

    // Reject simple alphabets before the text heuristic. Ignore line
    // whitespace so wrapped DNA, Base64, and numeric data are detected too.
    final int[] freqsSimple = freqs0.clone();
    final int nbWhitespace = freqsSimple[' '] + freqsSimple['\t']
        + freqsSimple['\n'] + freqsSimple['\r'];
    final int simpleCount = count - nbWhitespace;
    freqsSimple[' '] = 0;
    freqsSimple['\t'] = 0;
    freqsSimple['\n'] = 0;
    freqsSimple['\r'] = 0;
    final Global.DataType simpleType = Global.detectSimpleType(simpleCount, freqsSimple);

    if (simpleType != Global.DataType.UNDEFINED)
      return MASK_NOT_TEXT | simpleType.ordinal();

    int nbTextChars = freqs0[CR] + freqs0[LF];
    int nbASCII = 0;

    for (int i = 0; i < 128; i++) {
      if (isText((byte) i) == true)
        nbTextChars += freqs0[i];

      nbASCII += freqs0[i];
    }

    // Not text (crude thresholds)
    final int nbBinChars = count - nbASCII;
    boolean notText = nbBinChars > (count >> 2);

    if (notText == false) {
      notText = nbTextChars < (count / 4);

      if (strict == true) {
        notText |= ((freqs0[0] >= (count / 100)) || ((nbASCII / 95) < (count / 100)));
      } else {
        notText |= (freqs0[32] < (count / 50));
      }
    }

    if (notText == true) {
      final Global.DataType dt = Global.detectSimpleType(count, freqs0);
      if (dt != Global.DataType.UNDEFINED)
        return MASK_NOT_TEXT | dt.ordinal();
      int sum = freqs0[0xC0] + freqs0[0xC1];
      for (int i = 0xF5; i <= 0xFF; i++)
        sum += freqs0[i];
      int sum2 = 0;
      for (int i = 0x80; i <= 0xBF; i++)
        sum2 += freqs0[i];
      if ((sum != 0) || (sum2 < count / 8))
        return MASK_NOT_TEXT;
      final int[][] freqs = new int[256][256];
      int prv = 0;
      for (int i = start; i < end; i++) {
        final int cur = block[i] & 0xFF;
        freqs[prv][cur]++;
        prv = cur;
      }
      return detectType(freqs0, freqs, count);
    }

    int res = 0;

    if ((freqs0[CR] != 0) && (freqs0[CR] == freqs0[LF])
        && (block[start] != LF) && (block[end - 1] != CR)) {
      boolean isCrlf = true;
      for (int i = start; i < end - 1; i++) {
        if (block[i] != CR)
          continue;
        if (block[i + 1] != LF) {
          isCrlf = false;
          break;
        }
        i++;
      }
      if (isCrlf)
        res |= MASK_CRLF;
    }

    return res;
  }


  private static int detectType(int[] freqs0, int[][] freqs, int count) {
    Global.DataType dt = Global.detectSimpleType(count, freqs0);

    if (dt != Global.DataType.UNDEFINED)
      return MASK_NOT_TEXT | dt.ordinal();

    // Valid UTF-8 sequences
    // See Unicode 16 Standard - UTF-8 Table 3.7
    // U+0000..U+007F 00..7F
    // U+0080..U+07FF C2..DF 80..BF
    // U+0800..U+0FFF E0 A0..BF 80..BF
    // U+1000..U+CFFF E1..EC 80..BF 80..BF
    // U+D000..U+D7FF ED 80..9F 80..BF 80..BF
    // U+E000..U+FFFF EE..EF 80..BF 80..BF
    // U+10000..U+3FFFF F0 90..BF 80..BF 80..BF
    // U+40000..U+FFFFF F1..F3 80..BF 80..BF 80..BF
    // U+100000..U+10FFFF F4 80..8F 80..BF 80..BF

    // Check rules for 1 byte
    int sum = freqs0[0xC0] + freqs0[0xC1];

    for (int i = 0xF5; i <= 0xFF; i++)
      sum += freqs0[i];

    if (sum != 0)
      return MASK_NOT_TEXT;

    int sum1 = 0;
    int sum2 = 0;

    // Check rules for first 2 bytes
    for (int i = 0; i < 256; i++) {
      // Exclude < 0xE0A0 || > 0xE0BF
      if ((i < 0xA0) || (i > 0xBF))
        sum1 += freqs[0xE0][i];

      // Exclude < 0xED80 || > 0xEDE9F
      if ((i < 0x80) || (i > 0x9F))
        sum1 += freqs[0xED][i];

      // Exclude < 0xF090 || > 0xF0BF
      if ((i < 0x90) || (i > 0xBF))
        sum1 += freqs[0xF0][i];

      // Exclude < 0xF480 || > 0xF48F
      if ((i < 0x80) || (i > 0x8F))
        sum1 += freqs[0xF4][i];

      if ((i < 0x80) || (i > 0xBF)) {
        // Exclude < 0x??80 || > 0x??BF with ?? in [C2..DF]
        for (int j = 0xC2; j <= 0xDF; j++)
          sum1 += freqs[j][i];

        // Exclude < 0x??80 || > 0x??BF with ?? in [E1..EC]
        for (int j = 0xE1; j <= 0xEC; j++)
          sum1 += freqs[j][i];

        // Exclude < 0x??80 || > 0x??BF with ?? in [F1..F3]
        sum1 += freqs[0xF1][i];
        sum1 += freqs[0xF2][i];
        sum1 += freqs[0xF3][i];
        // Exclude < 0xEE80 || > 0xEEBF
        sum1 += freqs[0xEE][i];
        // Exclude < 0xEF80 || > 0xEFBF
        sum1 += freqs[0xEF][i];
      } else {
        // Count non-primary bytes
        sum2 += freqs0[i];
      }

      if (sum1 != 0)
        return MASK_NOT_TEXT;
    }

    // Ad-hoc threshold
    return sum2 >= (count / 8) ? MASK_NOT_TEXT | Global.DataType.UTF8.ordinal() : MASK_NOT_TEXT;
  }


  private static boolean sameWords(byte[] buf1, final int idx1, byte[] buf2, final int idx2,
      int length) {
    while (length > 0) {
      length--;

      if (buf1[idx1 + length] != buf2[idx2 + length])
        return false;
    }

    return true;
  }


  @Override
  public int getMaxEncodedLength(int srcLength) {
    return this.delegate.getMaxEncodedLength(srcLength);
  }


  @Override
  public boolean forward(SliceByteArray src, SliceByteArray dst) {
    if (src.length == 0)
      return true;

    if ((src.index < 0) || (dst.index < 0) || (src.length < 0)
        || ((long) src.index + src.length > src.array.length)
        || (dst.index > dst.array.length))
      return false;

    if ((src.length < MIN_BLOCK_SIZE) || (src.length > MAX_BLOCK_SIZE))
      return false;

    if (src.array == dst.array)
      return false;

    if (dst.length - dst.index < this.getMaxEncodedLength(src.length))
      return false;

    final int dstIdx = dst.index;
    final boolean res = this.delegate.forward(src, dst);

    if ((res == true) && (this.bsVersion >= 7)) {
      if (this.encodingType == 1)
        dst.array[dstIdx] &= ~MASK_TEXT_CODEC;
      else
        dst.array[dstIdx] |= MASK_TEXT_CODEC;
    }

    return res;
  }


  @Override
  public boolean inverse(SliceByteArray src, SliceByteArray dst) {
    if (src.length == 0)
      return true;

    if ((src.index < 0) || (dst.index < 0) || (src.length < 0)
        || ((long) src.index + src.length > src.array.length)
        || (dst.index > dst.array.length))
      return false;

    if (src.length > MAX_BLOCK_SIZE) // ! no min check
      return false;

    if (src.length < 2)
      return false;

    if (src.array == dst.array)
      return false;

    // Since bsVersion 7, the transform header stores which TextCodec variant
    // produced the bitstream, so switch delegate before decoding payload bytes.
    if (this.bsVersion >= 7) {
      final int encodingType = ((src.array[src.index] & MASK_TEXT_CODEC) == 0) ? 1 : 2;
      this.setEncodingType(encodingType);
    }

    return this.delegate.inverse(src, dst);
  }



  // Encode word indexes using a token
  static class TextCodec1 implements ByteTransform {
    private DictEntry[] dictMap;
    private DictEntry[] dictList;
    private final int staticDictSize;
    private final int logHashSize;
    private final int hashMask;
    private final int bsVersion;
    private boolean isCRLF; // EOL = CR+LF ?
    private int dictSize;
    private Map<String, Object> ctx;


    public TextCodec1() {
      this.logHashSize = LOG_HASHES_SIZE;
      this.dictSize = 1 << 13;
      this.dictMap = new DictEntry[0];
      this.dictList = new DictEntry[0];
      this.hashMask = (1 << this.logHashSize) - 1;
      this.bsVersion = 8;
      this.staticDictSize = STATIC_DICT_WORDS + 2;
    }


    public TextCodec1(Map<String, Object> ctx) {
      int log = LOG_HASHES_SIZE;
      int version = 8;

      if (ctx != null) {
        // Actual block size
        final int blockSize = (Integer) ctx.getOrDefault("blockSize", 0);

        if (blockSize >= 8)
          log = Math.max(Math.min(Global.log2(blockSize / 8), 26), LOG_HASHES_SIZE);

        final String entropyType = String.valueOf(ctx.getOrDefault("entropy", ""));
        final boolean extraPerf = "TPAQX".equalsIgnoreCase(entropyType);
        log += (extraPerf == true) ? 1 : 0;
        version = (Integer) ctx.getOrDefault("bsVersion", 8);
      }

      this.logHashSize = log;
      this.dictSize = 1 << 13;
      this.dictMap = new DictEntry[0];
      this.dictList = new DictEntry[0];
      this.hashMask = (1 << this.logHashSize) - 1;
      this.bsVersion = version;
      this.staticDictSize = STATIC_DICT_WORDS + ((version >= 8) ? 6 : 2);
      this.ctx = ctx;
    }


    private void reset(int count) {
      // Select an appropriate initial dictionary size
      final int log = (count < 1024) ? 13 : Math.max(Math.min(Global.log2(count / 128), 18), 13);
      final int nbEscapes = (this.bsVersion >= 8) ? 6 : 2;
      this.dictSize = Math.max(STATIC_DICT_WORDS + nbEscapes, 1 << log);

      // Allocate lazily (only if text input detected)
      if (this.dictMap.length < (1 << this.logHashSize)) {
        this.dictMap = new DictEntry[1 << this.logHashSize];
      } else {
        Arrays.fill(this.dictMap, null);
      }

      if (this.dictList.length < this.dictSize) {
        this.dictList = new DictEntry[this.dictSize];
        System.arraycopy(STATIC_DICTIONARY, 0, this.dictList, 0,
            Math.min(STATIC_DICTIONARY.length, this.dictSize));

        // Add special entries at end of static dictionary
        for (int i = 0; i < nbEscapes; i++) {
          this.dictList[STATIC_DICT_WORDS + i] =
              new DictEntry(new byte[] {ESCAPES[i]}, 0, 0, STATIC_DICT_WORDS + i, 1);
        }
      }

      for (int i = 0; i < this.staticDictSize; i++) {
        DictEntry e = this.dictList[i];
        this.dictMap[e.hash & this.hashMask] = e;
      }

      // Clear dynamic entry references so only populated slots are unmapped on reuse.
      for (int i = this.staticDictSize; i < this.dictSize; i++) {
        if (this.dictList[i] == null)
          this.dictList[i] = new DictEntry(null, -1, 0, 0, 0);
        else
          this.dictList[i].buf = null;
      }
    }


    @Override
    public boolean forward(SliceByteArray input, SliceByteArray output) {
      if ((input.index < 0) || (output.index < 0) || (input.length < 0)
          || ((long) input.index + input.length > input.array.length)
          || (output.index > output.array.length))
        return false;

      final int count = input.length;

      if (output.length - output.index < this.getMaxEncodedLength(count))
        return false;

      final byte[] src = input.array;
      final byte[] dst = output.array;
      int srcIdx = input.index;
      int dstIdx = output.index;
      final int srcEnd = input.index + count;

      if (this.ctx != null) {
        Global.DataType dt =
            (Global.DataType) this.ctx.getOrDefault("dataType", Global.DataType.UNDEFINED);

        // Filter out most types. Still check binaries which may contain significant parts of text
        if ((dt != Global.DataType.UNDEFINED) && (dt != Global.DataType.TEXT)
            && (dt != Global.DataType.BIN))
          return false;
      }

      int[] freqs0 = new int[256];
      final int mode = computeStats(src, srcIdx, srcEnd, freqs0, true);

      // Not text ?
      if ((mode & MASK_NOT_TEXT) != 0) {
        if (this.ctx != null) {
          final int t = mode & MASK_DT;

          for (Global.DataType dt : Global.DataType.values()) {
            if (dt.ordinal() == t) {
              this.ctx.put("dataType", dt);
              break;
            }
          }
        }

        return false;
      }

      this.reset(count);
      final int dstEnd = output.index + this.getMaxEncodedLength(count);
      final int dstEnd4 = dstEnd - 4;
      int emitAnchor = input.index; // never less than input.index
      int words = this.staticDictSize;

      // DOS encoded end of line (CR+LF) ?
      this.isCRLF = (mode & MASK_CRLF) != 0;
      dst[dstIdx++] = (byte) mode;
      boolean res = true;

      while ((srcIdx < srcEnd) && (src[srcIdx] == ' ')) {
        dst[dstIdx++] = ' ';
        srcIdx++;
        emitAnchor++;
      }

      int delimAnchor = isText(src[srcIdx]) ? srcIdx - 1 : srcIdx; // previous delimiter

      while (srcIdx < srcEnd) {
        final byte cur = src[srcIdx];

        if (isText(cur)) {
          srcIdx++;
          continue;
        }

        if ((srcIdx > delimAnchor + 2) && isDelimiter(cur)) // At least 2 letters
        {
          final int length = srcIdx - delimAnchor - 1;

          if (length <= MAX_WORD_LENGTH) {
            // Compute hashes
            // h1 -> hash of word chars
            // h2 -> hash of word chars with first char case flipped
            final byte val = src[delimAnchor + 1];
            int h1 = HASH1 * HASH1 ^ val * HASH2;
            int h2 = HASH1 * HASH1 ^ (val ^ 0x20) * HASH2;

            for (int i = delimAnchor + 2; i < srcIdx; i++) {
              final int h = src[i] * HASH2;
              h1 = h1 * HASH1 ^ h;
              h2 = h2 * HASH1 ^ h;
            }

            // Check word in dictionary
            DictEntry e = null;
            DictEntry e1 = this.dictMap[h1 & this.hashMask];

            if ((e1 != null) && (e1.hash == h1) && ((e1.data >>> 24) == length)) {
              e = e1;
            } else {
              DictEntry e2 = this.dictMap[h2 & this.hashMask];

              if ((e2 != null) && (e2.hash == h2) && ((e2.data >>> 24) == length))
                e = e2;
            }

            // Check for hash collisions
            if (e != null) {
              if (sameWords(src, delimAnchor + 2, e.buf, e.pos + 1, length - 1) == false)
                e = null;
            }

            if (e == null) {
              // Word not found in the dictionary or hash collision.
              // Replace entry if not in static dictionary
              if (((length > 3) || ((length == 3) && (words < THRESHOLD2))) && (e1 == null)) {
                e = this.dictList[words];

                // Unmap only a populated slot.
                if (e.buf != null)
                  this.dictMap[e.hash & this.hashMask] = null;
                e.buf = src;
                e.pos = delimAnchor + 1;
                e.hash = h1;
                e.data = (length << 24) | words;

                this.dictMap[h1 & this.hashMask] = e;
                words++;

                // Dictionary full ? Expand or reset index to end of static dictionary
                if (words >= this.dictSize) {
                  if (this.expandDictionary() == false)
                    words = this.staticDictSize;
                }
              }
            } else {
              // Word found in the dictionary
              // Skip space if only delimiter between 2 word references
              if ((emitAnchor != delimAnchor) || (src[delimAnchor] != ' ')) {
                dstIdx = this.emitSymbols(src, emitAnchor, dst, dstIdx, delimAnchor + 1, dstEnd);
              }

              if (dstIdx >= dstEnd4) {
                res = false;
                break;
              }

              dstIdx = this.emitWordIndex(dst, dstIdx, e.data & MASK_LENGTH, (e == e1) ? 1 : 0);
              emitAnchor = delimAnchor + 1 + (e.data >>> 24);
            }
          }
        }

        // Reset delimiter position
        delimAnchor = srcIdx;
        srcIdx++;
      }

      if (res == true) {
        // Emit last symbols
        final int dIdx = this.emitSymbols(src, emitAnchor, dst, dstIdx, srcEnd, dstEnd);

        if (dIdx > dstEnd)
          res = false;
        else
          dstIdx = dIdx;

        res &= (srcIdx == srcEnd);
      }

      // Require at least 6.25% reduction so marginal transforms do not hurt downstream stages.
      res &= ((dstIdx - output.index) < count - (count >> 4));

      if (res == true) {
        if (this.ctx != null)
          this.ctx.put("dataType", Global.DataType.TEXT);

        output.index = dstIdx;
        input.index = srcIdx;
      }

      return res;
    }


    private boolean expandDictionary() {
      if (this.dictSize >= MAX_DICT_SIZE)
        return false;

      final int newDictSize = this.dictSize << 1;

      if (this.dictList.length < newDictSize) {
        DictEntry[] newDict = new DictEntry[newDictSize];
        System.arraycopy(this.dictList, 0, newDict, 0, this.dictSize);
        this.dictList = newDict;
      }

      for (int i = this.dictSize; i < newDictSize; i++)
        this.dictList[i] = new DictEntry(null, -1, 0, 0, 0);

      // Rebuild map in the same order after dictionary growth.
      for (int i = 0; i < this.dictSize; i++) {
        DictEntry e = this.dictList[i];
        this.dictMap[e.hash & this.hashMask] = e;
      }

      this.dictSize = newDictSize;
      return true;
    }


    private int emitSymbols(byte[] src, final int srcIdx, byte[] dst, int dstIdx, final int srcEnd,
        final int dstEnd) {
      for (int i = srcIdx; i < srcEnd; i++) {
        if (dstIdx >= dstEnd)
          return dstEnd + 1;

        final byte cur = src[i];

        switch (cur) {
          case ESCAPE_TOKEN1:
          case ESCAPE_TOKEN2:
            if (dstIdx + 3 >= dstEnd)
              return dstEnd + 1;

            // Emit special word
            final int idx = (cur == ESCAPE_TOKEN1) ? STATIC_DICT_WORDS + 1 : STATIC_DICT_WORDS;
            dstIdx = this.emitWordIndex(dst, dstIdx, idx, 1);
            break;

          case ESCAPE_3B_TOKEN2:
          case ESCAPE_3B_TOKEN1:
          case ESCAPE_2B_TOKEN2:
          case ESCAPE_2B_TOKEN1:
            if (this.bsVersion >= 8) {
              if (dstIdx + 3 >= dstEnd)
                return dstEnd + 1;

              final int idx2 = STATIC_DICT_WORDS + 2 + (cur & 0xFF) - (ESCAPE_3B_TOKEN2 & 0xFF);
              dstIdx = this.emitWordIndex(dst, dstIdx, idx2, 1);
            } else {
              dst[dstIdx++] = cur;
            }

            break;

          case CR:
            if (this.isCRLF == false)
              dst[dstIdx++] = cur;

            break;

          default:
            dst[dstIdx++] = cur;
        }
      }

      return dstIdx;
    }


    private int emitWordIndex(byte[] dst, int dstIdx, int val, int mask) {
      if (this.bsVersion >= 8) {
        if (val < THRESHOLD1) {
          dst[dstIdx] = (byte) (ESCAPE_TOKEN2 | mask);
          dst[dstIdx + 1] = (byte) val;
          return dstIdx + 2;
        }

        if (val < THRESHOLD2) {
          dst[dstIdx] = (byte) (ESCAPE_2B_TOKEN2 | mask);
          dst[dstIdx + 1] = (byte) (val >> 7);
          dst[dstIdx + 2] = (byte) (0x80 | (val & 0x7F));
          return dstIdx + 3;
        }

        dst[dstIdx] = (byte) (ESCAPE_3B_TOKEN2 | mask);
        dst[dstIdx + 1] = (byte) (val >> 14);
        dst[dstIdx + 2] = (byte) ((val >> 7) & 0x7F);
        dst[dstIdx + 3] = (byte) (0x80 | (val & 0x7F));
        return dstIdx + 4;
      }

      dst[dstIdx++] = (byte) (ESCAPE_TOKEN2 | mask);

      // Emit word index (varint 5 bits + 7 bits + 7 bits)
      if (val >= THRESHOLD1) {
        if (val >= THRESHOLD2)
          dst[dstIdx++] = (byte) (0xE0 | (val >> 14));

        dst[dstIdx] = (byte) (0x80 | (val >> 7));
        dst[dstIdx + 1] = (byte) (0x7F & val);
        return dstIdx + 2;
      }

      dst[dstIdx] = (byte) val;
      return dstIdx + 1;
    }


    @Override
    public boolean inverse(SliceByteArray input, SliceByteArray output) {
      if ((input.index < 0) || (output.index < 0) || (input.length < 2)
          || ((long) input.index + input.length > input.array.length)
          || (output.index > output.array.length))
        return false;

      this.reset(output.length - output.index);
      final int count = input.length;
      final byte[] src = input.array;
      final byte[] dst = output.array;
      int srcIdx = input.index;
      int dstIdx = output.index;
      final boolean _isCRLF = (src[srcIdx++] & MASK_CRLF) != 0;
      this.isCRLF = _isCRLF;
      final int srcEnd = input.index + count;
      final int dstEnd = dst.length;
      int delimAnchor = isText(src[srcIdx]) ? srcIdx - 1 : srcIdx; // previous delimiter
      int words = this.staticDictSize;
      int maxWords = this.staticDictSize;
      boolean wordRun = false;
      boolean res = true;

      while ((srcIdx < srcEnd) && (dstIdx < dstEnd)) {
        byte cur = src[srcIdx];

        if (isText(cur)) {
          // Copy contiguous literal runs in a tight inner loop.
          dst[dstIdx++] = cur;
          srcIdx++;

          while ((srcIdx < srcEnd) && (dstIdx < dstEnd) && isText(src[srcIdx]))
            dst[dstIdx++] = src[srcIdx++];

          continue;
        }

        if ((srcIdx > delimAnchor + 3) && isDelimiter(cur)) {
          final int length = srcIdx - delimAnchor - 1; // length > 2

          // Only hash and probe when the word is eligible for insertion into an empty slot.
          if ((length <= MAX_WORD_LENGTH) && ((length > 3) || (words < THRESHOLD2))) {
            int h1 = HASH1;

            for (int i = delimAnchor + 1; i < srcIdx; i++)
              h1 = h1 * HASH1 ^ src[i] * HASH2;

            if (this.dictMap[h1 & this.hashMask] == null) {
              final DictEntry e = this.dictList[words];

              // Unmap a populated slot; v7 and earlier also cleared bucket 0 on first use.
              if (e.buf != null)
                this.dictMap[e.hash & this.hashMask] = null;
              else if (this.bsVersion < 8)
                this.dictMap[0] = null;

              e.buf = src;
              e.pos = delimAnchor + 1;
              e.hash = h1;
              e.data = (length << 24) | words;

              this.dictMap[h1 & this.hashMask] = e;
              words++;
              maxWords = Math.max(maxWords, words);

              // Dictionary full ? Expand or reset index to end of static dictionary
              if (words >= this.dictSize) {
                if (this.expandDictionary() == false)
                  words = this.staticDictSize;
              }
            }
          }
        }

        srcIdx++;

        if ((cur == ESCAPE_TOKEN1) || (cur == ESCAPE_TOKEN2)
            || ((this.bsVersion >= 8) && (cur >= ESCAPE_3B_TOKEN2) && (cur <= ESCAPE_2B_TOKEN1))) {
          // Word in dictionary
          if (srcIdx >= srcEnd) {
            res = false;
            break;
          }

          int idx = src[srcIdx++] & 0xFF;

          if (this.bsVersion >= 8) {
            if (cur <= ESCAPE_TOKEN1) {
              if (idx >= 128) {
                res = false;
                break;
              }
            } else if (cur >= ESCAPE_2B_TOKEN2) {
              if (srcIdx >= srcEnd) {
                res = false;
                break;
              }

              final int idx2 = src[srcIdx++] & 0xFF;

              if (((idx & 0x80) != 0) || ((idx2 & 0x80) == 0)) {
                res = false;
                break;
              }

              idx = (idx << 7) | (idx2 & 0x7F);

              if ((idx < THRESHOLD1) || (idx >= maxWords)) {
                res = false;
                break;
              }
            } else {
              if (srcEnd - srcIdx < 2) {
                res = false;
                break;
              }

              final int idx2 = src[srcIdx++] & 0xFF;
              final int idx3 = src[srcIdx++] & 0xFF;

              if (((idx & 0xE0) != 0) || ((idx2 & 0x80) != 0) || ((idx3 & 0x80) == 0)) {
                res = false;
                break;
              }

              idx = (idx << 14) | (idx2 << 7) | (idx3 & 0x7F);

              if ((idx < THRESHOLD2) || (idx >= maxWords)) {
                res = false;
                break;
              }
            }
          } else if (idx >= 128) {
            idx &= 0x7F;

            if (srcIdx >= srcEnd) {
              res = false;
              break;
            }

            int idx2 = src[srcIdx++];

            if ((idx2 & 0x80) != 0) {
              idx = ((idx & 0x1F) << 7) | (idx2 & 0x7F);

              if (srcIdx >= srcEnd) {
                res = false;
                break;
              }

              idx2 = src[srcIdx++] & 0x7F;
            }

            idx = (idx << 7) | idx2;

            if (idx >= maxWords) {
              res = false;
              break;
            }
          }

          final DictEntry e = this.dictList[idx];
          final int length = (e.data >>> 24) & 0xFF;
          final byte[] buf = e.buf;
          final int pos = e.pos;

          if (length > 1) {
            // Add space if only delimiter between 2 words (not an escaped delimiter)
            if (wordRun == true)
              dst[dstIdx++] = ' ';

            // Regular word entry
            wordRun = true;
            delimAnchor = srcIdx;

            // Fast inline 8/16-byte copy when both source and destination have headroom.
            if ((pos >= 0) && (pos + 16 <= buf.length) && (dstIdx + 16 < dstEnd) && (length <= 16)) {
              Memory.BigEndian.writeLong64(dst, dstIdx, Memory.BigEndian.readLong64(buf, pos));

              if (length > 8)
                Memory.BigEndian.writeLong64(dst, dstIdx + 8, Memory.BigEndian.readLong64(buf, pos + 8));
            } else {
              if ((pos < 0) || (dstIdx + length >= dstEnd)) {
                res = false;
                break;
              }

              System.arraycopy(buf, pos, dst, dstIdx, length);
            }

            // Flip case of first character ?
            if ((cur & 1) == 0)
              dst[dstIdx] ^= 0x20;

            dstIdx += length;
          } else {
            if ((length == 0) || (pos < 0) || (dstIdx + 1 >= dstEnd)) {
              res = false;
              break;
            }

            // Escape entry (1 byte)
            wordRun = false;
            delimAnchor = srcIdx - 1;
            dst[dstIdx++] = ((cur & 1) != 0) ? buf[pos] : (byte) (buf[pos] ^ 0x20);
          }
        } else {
          wordRun = false;
          delimAnchor = srcIdx - 1;

          if ((_isCRLF == true) && (cur == LF)) {
            dst[dstIdx++] = CR;

            if (dstIdx >= dstEnd) {
              res = false;
              break;
            }
          }

          dst[dstIdx++] = cur;
        }
      }

      res &= (srcIdx == srcEnd);

      if (res == true) {
        output.index = dstIdx;
        input.index = srcIdx;
      }

      return res;
    }


    @Override
    public int getMaxEncodedLength(int srcLength) {
      // Limit to 1 x srcLength and let the caller deal with
      // a failure when the output is too small
      return srcLength;
    }
  }


  // Encode word indexes using a mask (0x80)
  static class TextCodec2 implements ByteTransform {
    private DictEntry[] dictMap;
    private DictEntry[] dictList;
    private final int staticDictSize;
    private final int logHashSize;
    private final int hashMask;
    private final int bsVersion;
    private boolean isCRLF; // EOL = CR+LF ?
    private int dictSize;
    private Map<String, Object> ctx;


    public TextCodec2() {
      this.logHashSize = LOG_HASHES_SIZE;
      this.dictSize = 1 << 13;
      this.dictMap = new DictEntry[0];
      this.dictList = new DictEntry[0];
      this.hashMask = (1 << this.logHashSize) - 1;
      this.staticDictSize = STATIC_DICT_WORDS;
      this.bsVersion = 8;
    }


    public TextCodec2(Map<String, Object> ctx) {
      int log = LOG_HASHES_SIZE;
      int version = 8;

      if (ctx != null) {
        // Actual block size
        final int blockSize = (Integer) ctx.getOrDefault("blockSize", 0);

        if (blockSize >= 32)
          log = Math.max(Math.min(Global.log2(blockSize / 32), 24), LOG_HASHES_SIZE);

        final String entropyType = String.valueOf(ctx.getOrDefault("entropy", ""));
        final boolean extraPerf = "TPAQX".equalsIgnoreCase(entropyType);
        log += (extraPerf == true) ? 1 : 0;
        version = (Integer) ctx.getOrDefault("bsVersion", 8);
      }

      this.logHashSize = log;
      this.dictSize = 1 << 13;
      this.dictMap = new DictEntry[0];
      this.dictList = new DictEntry[0];
      this.hashMask = (1 << this.logHashSize) - 1;
      this.staticDictSize = STATIC_DICT_WORDS;
      this.ctx = ctx;
      this.bsVersion = version;
    }


    private void reset(int count) {
      // Select an appropriate initial dictionary size
      final int log = (count < 1024) ? 13 : Math.max(Math.min(Global.log2(count / 128), 18), 13);
      this.dictSize = 1 << log;

      // Allocate lazily (only if text input detected)
      if (this.dictMap.length < (1 << this.logHashSize)) {
        this.dictMap = new DictEntry[1 << this.logHashSize];
      } else {
        Arrays.fill(this.dictMap, null);
      }

      if (this.dictList.length < this.dictSize) {
        this.dictList = new DictEntry[this.dictSize];
        System.arraycopy(STATIC_DICTIONARY, 0, this.dictList, 0,
            Math.min(STATIC_DICTIONARY.length, this.dictSize));
      }

      // Update map
      for (int i = 0; i < this.staticDictSize; i++) {
        DictEntry e = this.dictList[i];
        this.dictMap[e.hash & this.hashMask] = e;
      }

      // Clear dynamic entry references so only populated slots are unmapped on reuse.
      for (int i = this.staticDictSize; i < this.dictSize; i++) {
        if (this.dictList[i] == null)
          this.dictList[i] = new DictEntry(null, -1, 0, 0, 0);
        else
          this.dictList[i].buf = null;
      }
    }


    @Override
    public boolean forward(SliceByteArray input, SliceByteArray output) {
      if ((input.index < 0) || (output.index < 0) || (input.length < 0)
          || ((long) input.index + input.length > input.array.length)
          || (output.index > output.array.length))
        return false;

      final int count = input.length;

      if (output.length - output.index < this.getMaxEncodedLength(count))
        return false;

      final byte[] src = input.array;
      final byte[] dst = output.array;

      if (this.ctx != null) {
        Global.DataType dt =
            (Global.DataType) this.ctx.getOrDefault("dataType", Global.DataType.UNDEFINED);

        // Filter out most types. Still check binaries which may contain significant parts of text
        if ((dt != Global.DataType.UNDEFINED) && (dt != Global.DataType.TEXT)
            && (dt != Global.DataType.BIN))
          return false;
      }

      int srcIdx = input.index;
      int dstIdx = output.index;
      final int srcEnd = input.index + count;
      int[] freqs0 = new int[256];
      final int mode = computeStats(src, srcIdx, srcEnd, freqs0, false);

      // Not text ?
      if ((mode & MASK_NOT_TEXT) != 0) {
        if (this.ctx != null) {
          final int t = mode & MASK_DT;

          for (Global.DataType dt : Global.DataType.values()) {
            if (dt.ordinal() == t) {
              this.ctx.put("dataType", dt);
              break;
            }
          }
        }

        return false;
      }

      this.reset(count);
      final int dstEnd = output.index + this.getMaxEncodedLength(count);
      final int dstEnd3 = dstEnd - 3;
      final int threshold3 = this.bsVersion >= 8 ? V8_INDEX_THRESHOLD3 : V7_INDEX_THRESHOLD3;
      boolean elideLitSpace = this.bsVersion >= 8;
      if (elideLitSpace && (this.ctx != null)) {
        final Object trObj = this.ctx.get("transform");
        if ((trObj instanceof String) && ((String) trObj).toUpperCase().contains("BWT"))
          elideLitSpace = false;
      }
      int emitAnchor = input.index; // never less than input.index
      int words = this.staticDictSize;
      boolean prevWasWord = false;

      // DOS encoded end of line (CR+LF) ?
      this.isCRLF = (mode & MASK_CRLF) != 0;
      dst[dstIdx++] = (byte) (elideLitSpace ? (mode | MASK_ELIDE_LIT_SPACE) : mode);
      boolean res = true;

      while ((srcIdx < srcEnd) && (src[srcIdx] == ' ')) {
        dst[dstIdx++] = ' ';
        srcIdx++;
        emitAnchor++;
      }

      int delimAnchor = isText(src[srcIdx]) ? srcIdx - 1 : srcIdx; // previous delimiter

      while (srcIdx < srcEnd) {
        final byte cur = src[srcIdx];

        if (isText(cur)) {
          srcIdx++;
          continue;
        }

        if ((srcIdx > delimAnchor + 2) && isDelimiter(cur)) // At least 2 letters
        {
          final int length = srcIdx - delimAnchor - 1;

          if (length <= MAX_WORD_LENGTH) {
            // Compute hashes
            // h1 -> hash of word chars
            // h2 -> hash of word chars with first char case flipped
            final byte val = src[delimAnchor + 1];
            int h1 = HASH1 * HASH1 ^ val * HASH2;
            int h2 = HASH1 * HASH1 ^ (val ^ 0x20) * HASH2;

            for (int i = delimAnchor + 2; i < srcIdx; i++) {
              final int h = src[i] * HASH2;
              h1 = h1 * HASH1 ^ h;
              h2 = h2 * HASH1 ^ h;
            }

            // Check word in dictionary
            DictEntry e = null;
            DictEntry e1 = this.dictMap[h1 & this.hashMask];

            if ((e1 != null) && (e1.hash == h1) && ((e1.data >>> 24) == length)) {
              e = e1;
            } else {
              DictEntry e2 = this.dictMap[h2 & this.hashMask];

              if ((e2 != null) && (e2.hash == h2) && ((e2.data >>> 24) == length))
                e = e2;
            }

            // Check for hash collisions
            if (e != null) {
              if (sameWords(src, delimAnchor + 2, e.buf, e.pos + 1, length - 1) == false)
                e = null;
            }

            if (e == null) {
              // Word not found in the dictionary or hash collision.
              // Replace entry if not in static dictionary
              if (((length > 3) || ((length == 3) && (words < THRESHOLD2))) && (e1 == null)) {
                e = this.dictList[words];

                // Unmap only a populated slot.
                if (e.buf != null)
                  this.dictMap[e.hash & this.hashMask] = null;
                e.buf = src;
                e.pos = delimAnchor + 1;
                e.hash = h1;
                e.data = (length << 24) | words;

                this.dictMap[h1 & this.hashMask] = e;
                words++;

                // Dictionary full ? Expand or reset index to end of static dictionary
                if (words >= this.dictSize) {
                  if (this.expandDictionary() == false)
                    words = this.staticDictSize;
                }
              }
            } else {
              // Word found in the dictionary
              // Skip space for dict+SP+dict, and (when elideLitSpace) dict+SP+lit and lit+SP+dict
              int emitStart = emitAnchor;
              int emitEnd = delimAnchor + 1;

              if (elideLitSpace) {
                if ((prevWasWord == true) && (emitStart < delimAnchor) && (src[emitStart] == ' ') && isText(src[emitStart + 1]))
                  emitStart++;

                if ((emitStart < delimAnchor) && (src[delimAnchor] == ' ') && isText(src[delimAnchor - 1]))
                  emitEnd = delimAnchor;
              }

              if ((emitStart == delimAnchor) && (src[delimAnchor] == ' '))
                emitEnd = delimAnchor;

              if (emitStart < emitEnd) {
                dstIdx = this.emitSymbols(src, emitStart, dst, dstIdx, emitEnd, dstEnd);
              }

              if (dstIdx >= dstEnd3) {
                res = false;
                break;
              }

              // Case flip is encoded as 0x80
              dst[dstIdx] = MASK_FLIP_CASE;
              dstIdx += (e == e1 ? 0 : 1);
              dstIdx = emitWordIndex(dst, dstIdx, e.data & MASK_LENGTH, threshold3);
              emitAnchor = delimAnchor + 1 + (e.data >>> 24);
              prevWasWord = true;
            }
          }
        }

        // Reset delimiter position
        delimAnchor = srcIdx;
        srcIdx++;
      }

      // Emit last symbols
      if (res == true) {
        int emitStart = emitAnchor;
        if (elideLitSpace && (prevWasWord == true) && (emitStart + 1 < srcEnd) && (src[emitStart] == ' ') && isText(src[emitStart + 1]))
          emitStart++;
        final int dIdx = this.emitSymbols(src, emitStart, dst, dstIdx, srcEnd, dstEnd);

        if (dIdx > dstEnd)
          res = false;
        else
          dstIdx = dIdx;

        res &= (srcIdx == srcEnd);
      }

      // Require at least 6.25% reduction so marginal transforms do not hurt downstream stages.
      res &= ((dstIdx - output.index) < count - (count >> 4));

      if (res == true) {
        if (this.ctx != null)
          this.ctx.put("dataType", Global.DataType.TEXT);

        output.index = dstIdx;
        input.index = srcIdx;
      }

      return res;
    }


    private boolean expandDictionary() {
      if (this.dictSize >= MAX_DICT_SIZE)
        return false;

      final int newDictSize = this.dictSize << 1;

      if (this.dictList.length < newDictSize) {
        DictEntry[] newDict = new DictEntry[newDictSize];
        System.arraycopy(this.dictList, 0, newDict, 0, this.dictSize);
        this.dictList = newDict;
      }

      for (int i = this.dictSize; i < newDictSize; i++)
        this.dictList[i] = new DictEntry(null, -1, 0, 0, 0);

      // Rebuild map in the same order after dictionary growth.
      for (int i = 0; i < this.dictSize; i++) {
        DictEntry e = this.dictList[i];
        this.dictMap[e.hash & this.hashMask] = e;
      }

      this.dictSize = newDictSize;
      return true;
    }


    private int emitSymbols(byte[] src, final int srcIdx, byte[] dst, int dstIdx, final int srcEnd,
        final int dstEnd) {
      if (srcEnd - srcIdx < ((dstEnd - dstIdx) >> 1)) {
        for (int i = srcIdx; i < srcEnd; i++) {
          final byte cur = src[i];

          switch (cur) {
            case ESCAPE_TOKEN1:
              dst[dstIdx++] = ESCAPE_TOKEN1;
              dst[dstIdx++] = ESCAPE_TOKEN1;
              break;

            case CR:
              if (this.isCRLF == false)
                dst[dstIdx++] = cur;

              break;

            default:
              dst[dstIdx] = ESCAPE_TOKEN1;
              dstIdx += (cur >>> 31);
              dst[dstIdx++] = cur;
          }
        }
      } else {
        for (int i = srcIdx; i < srcEnd; i++) {
          final byte cur = src[i];

          switch (cur) {
            case ESCAPE_TOKEN1:
              if (dstIdx >= dstEnd - 1)
                return dstEnd + 1;

              dst[dstIdx++] = ESCAPE_TOKEN1;
              dst[dstIdx++] = ESCAPE_TOKEN1;
              break;

            case CR:
              if (this.isCRLF == false) {
                if (dstIdx >= dstEnd)
                  return dstEnd + 1;

                dst[dstIdx++] = cur;
              }

              break;

            default:
              if ((cur & 0x80) != 0) {
                if (dstIdx >= dstEnd)
                  return dstEnd + 1;

                dst[dstIdx++] = ESCAPE_TOKEN1;
              }

              if (dstIdx >= dstEnd)
                return dstEnd + 1;

              dst[dstIdx++] = cur;
          }
        }
      }

      return dstIdx;
    }


    private static int emitWordIndex(byte[] dst, int dstIdx, int wIdx, int threshold3) {
      // 0x80 is reserved to first symbol case flip
      if (wIdx < V7_INDEX_THRESHOLD2) {
        dst[dstIdx] = (byte) (0x81 + wIdx);
        return dstIdx + 1;
      }

      if (wIdx < threshold3) {
        // Encode the rank relative to the one-byte range.
        wIdx -= V7_INDEX_THRESHOLD2;
        dst[dstIdx] = (byte) (0xC0 | (wIdx >> 8));
        dst[dstIdx + 1] = (byte) wIdx;
        return dstIdx + 2;
      }

      // Encode the rank relative to the one- and two-byte ranges.
      wIdx -= threshold3;
      final int prefix3 = threshold3 == V8_INDEX_THRESHOLD3 ? 0xF8 : 0xF0;
      dst[dstIdx] = (byte) (prefix3 | (wIdx >> 16));
      dst[dstIdx + 1] = (byte) (wIdx >> 8);
      dst[dstIdx + 2] = (byte) wIdx;
      return dstIdx + 3;
    }


    @Override
    public boolean inverse(SliceByteArray input, SliceByteArray output) {
      if ((input.index < 0) || (output.index < 0) || (input.length < 2)
          || ((long) input.index + input.length > input.array.length)
          || (output.index > output.array.length))
        return false;

      this.reset(output.length - output.index);
      final int count = input.length;
      final byte[] src = input.array;
      final byte[] dst = output.array;
      int srcIdx = input.index;
      int dstIdx = output.index;
      final byte mode = src[srcIdx++];
      final boolean _isCRLF = (mode & MASK_CRLF) != 0;
      this.isCRLF = _isCRLF;
      final boolean elideLitSpace = (this.bsVersion >= 8) && ((mode & MASK_ELIDE_LIT_SPACE) != 0);
      final int srcEnd = input.index + count;
      final int dstEnd = dst.length;
      int delimAnchor = isText(src[srcIdx]) ? srcIdx - 1 : srcIdx; // previous delimiter
      int words = this.staticDictSize;
      int maxWords = this.staticDictSize;
      boolean wordRun = false;
      boolean prevWasLit = false;
      boolean res = true;
      final boolean oldEncoding = this.bsVersion < 6;
      final boolean rankedEncoding = this.bsVersion >= 7;
      final int twoByteMask = this.bsVersion >= 8 ? 0x3F : 0x1F;
      final int threshold3 = this.bsVersion >= 8 ? V8_INDEX_THRESHOLD3 : V7_INDEX_THRESHOLD3;

      while ((srcIdx < srcEnd) && (dstIdx < dstEnd)) {
        byte cur = src[srcIdx];

        if (isText(cur)) {
          if (elideLitSpace && (wordRun == true)) {
            dst[dstIdx++] = ' ';
            wordRun = false;

            if (dstIdx >= dstEnd) {
              res = false;
              break;
            }
          }

          if (elideLitSpace) {
            delimAnchor = srcIdx - 1;
            prevWasLit = true;
          }

          // Copy contiguous literal runs in a tight inner loop.
          dst[dstIdx++] = cur;
          srcIdx++;

          while ((srcIdx < srcEnd) && (dstIdx < dstEnd) && isText(src[srcIdx]))
            dst[dstIdx++] = src[srcIdx++];

          continue;
        }

        if ((srcIdx > delimAnchor + 3) && (isDelimiter(cur) || (elideLitSpace && prevWasLit && ((cur & 0x80) != 0)))) {
          final int length = srcIdx - delimAnchor - 1; // length > 2

          // Only hash and probe when the word is eligible for insertion into an empty slot.
          if ((length <= MAX_WORD_LENGTH) && ((length > 3) || (words < THRESHOLD2))) {
            int h1 = HASH1;

            for (int i = delimAnchor + 1; i < srcIdx; i++)
              h1 = h1 * HASH1 ^ src[i] * HASH2;

            if (this.dictMap[h1 & this.hashMask] == null) {
              final DictEntry e = this.dictList[words];

              // Unmap a populated slot; v7 and earlier also cleared bucket 0 on first use.
              if (e.buf != null)
                this.dictMap[e.hash & this.hashMask] = null;
              else if (this.bsVersion < 8)
                this.dictMap[0] = null;

              e.buf = src;
              e.pos = delimAnchor + 1;
              e.hash = h1;
              e.data = (length << 24) | words;

              this.dictMap[h1 & this.hashMask] = e;
              words++;
              maxWords = Math.max(maxWords, words);

              // Dictionary full ? Expand or reset index to end of static dictionary
              if (words >= this.dictSize) {
                if (this.expandDictionary() == false)
                  words = this.staticDictSize;
              }
            }
          }
        }

        srcIdx++;
        byte flipMask = 0;

        if ((cur & 0x80) != 0) {
          if (elideLitSpace && prevWasLit)
            wordRun = true;

          prevWasLit = false;
          int idx;

          // Word in dictionary
          if (oldEncoding == true) {
            // Read word index (varint 5 bits + 7 bits + 7 bits)
            flipMask = (byte) (cur & 0x20);
            idx = cur & 0x1F;

            if ((cur & 0x40) != 0) {
              if (srcIdx >= srcEnd) {
                res = false;
                break;
              }

              int idx2 = src[srcIdx++];

              if ((idx2 & 0x80) != 0) {
                if (srcIdx >= srcEnd) {
                  res = false;
                  break;
                }

                idx = (idx << 7) | (idx2 & 0x7F);
                if (srcIdx >= srcEnd) {
                  res = false;
                  break;
                }

                idx2 = src[srcIdx++] & 0x7F;
              }

              idx = (idx << 7) | idx2;

              // Sanity check
              if (idx >= maxWords) {
                res = false;
                break;
              }
            }
          } else {
            if (cur == MASK_FLIP_CASE) {
              // Flip first char case
              flipMask = 0x20;

              if (srcIdx >= srcEnd) {
                res = false;
                break;
              }

              cur = src[srcIdx++];
            }

            // Read word index
            // 10xxxxxx => 1 byte (0x81..0xBF)
            // 11xxxxxx => 2 bytes (0xC0..0xDF in v7, 0xC0..0xF7 in v8)
            // 1111xxxx => 3 bytes (0xF0..0xFF in v7, 0xF8..0xFF in v8)
            idx = cur & 0x7F;
            final boolean oneByte = idx < 64;

            if (idx >= 64) {
              final boolean threeBytes = this.bsVersion >= 8 ? idx >= 120 : idx >= 112;

              if (threeBytes) {
                if (srcEnd - srcIdx < 2) {
                  res = false;
                  break;
                }

                final int threeByteMask = this.bsVersion >= 8 ? 0x07 : 0x0F;
                idx = ((idx & threeByteMask) << 16) | ((src[srcIdx] & 0xFF) << 8) | (src[srcIdx + 1] & 0xFF);
                srcIdx += 2;
              } else {
                if (srcIdx >= srcEnd) {
                  res = false;
                  break;
                }

                if ((this.bsVersion < 8) && (idx >= 96)) {
                  res = false;
                  break;
                }

                idx = ((idx & twoByteMask) << 8) | (src[srcIdx] & 0xFF);
                srcIdx++;
              }

              if (rankedEncoding) {
                // Add the rank of the shorter forms. This prevents
                // zero or negative dictionary indexes for malformed
                // multi-byte encodings such as C0 00 or F0 00 00.
                idx += threeBytes ? threshold3 : V7_INDEX_THRESHOLD2;

                if (idx >= maxWords) {
                  res = false;
                  break;
                }
              } else if (idx > maxWords) {
                res = false;
                break;
              }
            }

            if (rankedEncoding) {
              if (idx == 0) {
                res = false;
                break;
              }

              if (oneByte)
                idx--;
            } else {
              if (idx == 0) {
                res = false;
                break;
              }

              // Adjust the original V6 one-based index.
              idx--;
            }
          }

          final DictEntry e = this.dictList[idx];
          final int length = (e.data >>> 24) & 0xFF;
          final byte[] buf = e.buf;
          final int pos = e.pos;

          if (length > 1) {
            // Add space if only delimiter between 2 words (not an escaped delimiter)
            if (wordRun == true)
              dst[dstIdx++] = ' ';

            // Regular word entry
            wordRun = true;
            delimAnchor = srcIdx;

            // Fast inline 8/16-byte copy when both source and destination have headroom.
            if ((pos >= 0) && (pos + 16 <= buf.length) && (dstIdx + 16 < dstEnd) && (length <= 16)) {
              Memory.BigEndian.writeLong64(dst, dstIdx, Memory.BigEndian.readLong64(buf, pos));

              if (length > 8)
                Memory.BigEndian.writeLong64(dst, dstIdx + 8, Memory.BigEndian.readLong64(buf, pos + 8));
            } else {
              if ((pos < 0) || (dstIdx + length >= dstEnd)) {
                res = false;
                break;
              }

              System.arraycopy(buf, pos, dst, dstIdx, length);
            }

            // Flip case of first character
            dst[dstIdx] ^= flipMask;
            dstIdx += length;
          } else {
            if ((length == 0) || (pos < 0) || (dstIdx + 1 >= dstEnd)) {
              res = false;
              break;
            }

            // Escape entry (1 byte)
            wordRun = false;
            delimAnchor = srcIdx - 1;
            dst[dstIdx++] = (byte) (buf[pos] ^ flipMask);
          }
        } else {
          if (cur == ESCAPE_TOKEN1) {
            if (srcIdx >= srcEnd) {
              res = false;
              break;
            }

            dst[dstIdx++] = src[srcIdx++];
          } else {
            if ((_isCRLF == true) && (cur == LF)) {
              dst[dstIdx++] = CR;

              if (dstIdx >= dstEnd) {
                res = false;
                break;
              }
            }

            dst[dstIdx++] = cur;
          }

          wordRun = false;
          prevWasLit = false;
          delimAnchor = srcIdx - 1;
        }
      }

      res &= (srcIdx == srcEnd);

      if (res == true) {
        output.index = dstIdx;
        input.index = srcIdx;
      }

      return res;
    }


    @Override
    public int getMaxEncodedLength(int srcLength) {
      // Limit to 1 x srcLength and let the caller deal with
      // a failure when the output is too small
      return srcLength;
    }
  }


  public static class DictEntry {
    int hash; // full word hash
    int pos; // position in text
    int data; // packed word length (8 MSB) + index in dictionary (24 LSB)
    byte[] buf; // text data


    DictEntry(byte[] buf, int pos, int hash, int idx, int length) {
      this.buf = buf;
      this.pos = pos;
      this.hash = hash;
      this.data = (length << 24) | idx;
    }

    @Override
    public String toString() {
      final int length = this.data >>> 24;
      StringBuilder sb = new StringBuilder(length);

      for (int i = 0; i < length; i++)
        sb.append((char) this.buf[this.pos + i]);

      return sb.toString();
    }
  }
}
