package com.example.audio

import java.text.Normalizer
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.round

/**
 * Pure-Kotlin port of TGrid `smartSplit.ts` acoustic prior & unitization engine.
 *
 * Analyzes Hanzi, Pinyin, Kana, Hangul, delimited text, and IPA transcriptions
 * (including implicit affricates `tʂ`/`tɕ`/`ts`/`dʒ`, tie-bars, aspiration/length modifiers,
 * tone letters/digits, and onset-rime / atomic phone decomposition) to produce
 * `durationWeights` and `acousticClasses` priors for `SegNetV2` alignment.
 */
object SmartSplitPriors {

    private data class IpaAtom(
        val text: String,
        val base: String,
        val kind: AtomKind,
        val sonority: Int,
        val acousticClass: String,
        val hasAspiration: Boolean,
        val isLong: Boolean,
        val isHalfLong: Boolean,
        val isStressed: Boolean,
        val weight: Double
    )

    private enum class AtomKind {
        CONSONANT, VOWEL, GLIDE, OTHER
    }

    private data class Candidate(
        val id: String,
        val granularity: String, // "syllable", "phone", "onset-rime", "word", "delimiter"
        val units: List<String>,
        val durationWeights: List<Double>,
        val acousticClasses: List<String>,
        val confidence: Double
    )

    private data class UnwrapResult(
        val body: String,
        val strippedWrapper: Boolean,
        val strippedPhoneticBracket: Boolean
    )

    private val HANZI_RE = Regex("\\p{IsHan}")
    private val HANGUL_SYLLABLE_RE = Regex("[\\uAC00-\\uD7A3]")
    private val HANGUL_ANY_RE = Regex("\\p{IsHangul}")
    private val KANA_RE = Regex("[\\u3040-\\u309F\\u30A0-\\u30FF\\u30FC]")
    private val SMALL_YOON_KANA_RE = Regex("^[ゃゅょぁぃぅぇぉゎャュョァィゥェォヮヵヶ]$")
    private val CJK_SCRIPT_RE = Regex("[\\p{IsHan}\\p{IsHangul}\\u3040-\\u309F\\u30A0-\\u30FF]")

    private val PUNCT_UNIT_RE = Regex("^\\p{P}+$")
    private val SENTENCE_END_PUNCT_RE = Regex("[。！？!?…]")
    private val SENTENCE_EDGE_PUNCT_RE = Regex(
        "^[.,!?;:，。！？；：、…“”‘’\"'（）()《》【】「」『』]+|[.,!?;:，。！？；：、…“”‘’\"'（）()《》【】「」『』]+$"
    )

    private val CHAO_TONE_CHAR_RE = Regex("[˥˦˧˨˩]")
    private val NUMERIC_TONE_SEQ_RE = Regex("^[0-5]{1,3}(?:[-/][0-5]{1,3})?$")
    private val PURE_TONE_TEXT_RE = Regex(
        "^(?:[˥˦˧˨˩]+(?:[-/][˥˦˧˨˩]+)?|[0-5]{1,3}(?:[-/][0-5]{1,3})?)$"
    )
    private val TRAILING_CHAO_TONE_RE = Regex("([˥˦˧˨˩]+(?:[-/][˥˦˧˨˩]+)?)$")
    private val TRAILING_NUMERIC_TONE_RE = Regex("([0-5]{1,3}(?:[-/][0-5]{1,3})?)$")

    private val COMBINING_TONE_MARK_RE = Regex("[\\u0300\\u0301\\u0302\\u0304\\u030B\\u030C\\u030F\\u1DC4-\\u1DC9]")
    private val COMBINING_MARK_RE = Regex("^\\p{M}$")
    private val COMBINING_MARKS_RE = Regex("\\p{M}+")
    private val SYLLABIC_MARK_RE = Regex("[\\u0329\\u030D]")
    private val VOICELESS_DIACRITIC_RE = Regex("[\\u0325\\u030A]")

    private val IPA_DISTINCTIVE_RE = Regex(
        "[ʰʱʷʲˠˤˀːˑʼˈˌɑɒæɐəɚɛɜɝɪɨɯɵøœɔʊʉʌɤɿʅʮʯʈɖɟɡɢʔɸβθðʃʒʂʐɕʑçʝɣχʁħʕɦɬɮɱɳɲŋɴɾɽɹɻɭʎʟɥɰʋ\\u0361\\u035C˥˦˧˨˩]"
    )

    private val TONE_SANDHI_NUM_SLASH_RE = Regex("([^\\s/\\d][0-5]{1,3})/([0-5]{1,3})(?=$|[^\\d/])")
    private val TONE_SANDHI_CHAO_SLASH_RE = Regex("([^\\s/˥˦˧˨˩][˥˦˧˨˩]+)/([˥˦˧˨˩]+)(?=$|[^˥˦˧˨˩/])")
    private val TONE_SANDHI_NUM_HYPHEN_RE = Regex("([0-5]{1,3})-([0-5]{1,3})(?=$|[^\\d-])")
    private val TONE_SANDHI_CHAO_HYPHEN_RE = Regex("([˥˦˧˨˩]+)-([˥˦˧˨˩]+)(?=$|[^˥˦˧˨˩-])")
    private val PHONETIC_SIMPLE_TOKEN_RE = Regex("^[a-z0-5'ː:]+$")
    private val WHITESPACE_RE = Regex("\\s")
    private val WHITESPACE_SPLIT_RE = Regex("\\s+")
    private val WRAPPED_SLASH_TOKEN_RE = Regex("^/[^/\\s]+/$")
    private val SLASH_DELIMITER_RE = Regex("[/／]+")
    private val HYPHEN_DELIMITER_RE = Regex("[-–—]+")
    private val CJK_CLAUSE_PUNCT_RE = Regex("[，,；;。！？!?]+")
    private val TONE_ANCHOR_RE = Regex("[˥˦˧˨˩]+(?:[-/][˥˦˧˨˩]+)?|[0-5]{1,3}(?:[-/][0-5]{1,3})?")

    private val STRONG_DELIMITER_RULES = listOf(
        "delimiter-pipe" to Regex("[|｜‖]+"),
        "delimiter-double-colon" to Regex("::+"),
        "delimiter-double-slash" to Regex("//+"),
        "delimiter-tab" to Regex("\\t+"),
        "delimiter-newline" to Regex("\\r?\\n+")
    )

    private val ENUM_DELIMITER_RULES = listOf(
        Triple("delimiter-enum-comma", Regex("、+"), false),
        Triple("delimiter-semicolon", Regex("[;；]+"), true),
        Triple("delimiter-comma", Regex("[,，]+"), true)
    )

    private val VOICELESS_JAMO = setOf("ㄱ", "ㄲ", "ㄷ", "ㄸ", "ㅂ", "ㅃ", "ㅅ", "ㅆ", "ㅈ", "ㅉ", "ㅊ", "ㅋ", "ㅌ", "ㅍ", "ㅎ")
    private val NASAL_LIQUID_JAMO = setOf("ㄴ", "ㄹ", "ㅁ", "ㅇ")

    private val ERHUA_NON_FUSING_PREFIXES = setOf("女", "童", "婴", "嬰", "幼", "孤", "胎", "宠", "寵", "健", "少")
    private val ERHUA_NON_FUSING_FOLLOWERS = setOf("童", "子", "女", "科", "歌", "媳", "孙", "孫", "戏", "戲", "医", "醫", "茶")

    private val STRESS_MARKS = setOf("ˈ", "ˌ")
    private val PRE_NASAL_SUPERSCRIPTS = setOf("ᵐ", "ⁿ", "ᵑ", "ᶮ", "ᶯ")
    private val IPA_POST_MODIFIERS = setOf(
        "ʰ", "ʱ", "ʷ", "ʲ", "ˠ", "ˤ", "ˀ", "ⁿ", "ˡ", "˞", "ʼ", "ː", "ˑ",
        "ʳ", "ʴ", "ʵ", "ʶ", "ʸ", "ˢ", "ˣ", "ᵐ", "ᵑ", "ᶿ", "ᶹ", "ˁ", "ᶣ", "ᶢ", "ᶭ", "ᶠ", "ᵈ", "ᵗ", "ᶮ", "ᶯ"
    )

    private val IMPLICIT_AFFRICATES = setOf(
        "ts", "dz", "tʂ", "dʐ", "ʈʂ", "ɖʐ", "tɕ", "dʑ", "tʃ", "dʒ",
        "pf", "bv", "tɬ", "dɮ", "cç", "ɟʝ"
    )

    private val IPA_VOWELS = setOf(
        "a", "e", "i", "o", "u", "y",
        "ɪ", "ʏ", "ʊ", "ø", "ɘ", "ɵ", "ɤ", "ə", "ɛ", "œ", "ɜ", "ɞ",
        "ʌ", "ɔ", "æ", "ɐ", "ɶ", "ɑ", "ɒ", "ɨ", "ʉ", "ɯ",
        "ɚ", "ɝ", "ɿ", "ʅ", "ʮ", "ʯ"
    )

    private val SHORT_HIGH_CENTRAL_VOWELS = setOf(
        "ə", "ɨ", "ʉ", "ɪ", "ʏ", "ʊ", "ɘ", "ɵ", "ɿ", "ʅ", "ʮ", "ʯ"
    )

    private val VOICELESS_STOPS = setOf("p", "t", "ʈ", "c", "k", "q", "ʡ", "ʔ")
    private val VOICED_STOPS = setOf("b", "d", "ɖ", "ɟ", "g", "ɡ", "ɢ", "ɓ", "ɗ", "ᶑ", "ʄ", "ɠ", "ʛ")
    private val VOICELESS_FRICATIVES = setOf("ɸ", "f", "θ", "s", "ʃ", "ʂ", "ç", "x", "χ", "ħ", "h", "ɬ", "ɕ", "ɧ")
    private val VOICED_FRICATIVES = setOf("β", "v", "ð", "z", "ʒ", "ʐ", "ʝ", "ɣ", "ʁ", "ʕ", "ɦ", "ɮ", "ʑ")
    private val NASALS = setOf("m", "ɱ", "n", "ɳ", "ɲ", "ŋ", "ɴ")
    private val LIQUIDS = setOf("l", "ɭ", "ʎ", "ʟ", "r", "ɾ", "ɽ", "ʀ", "ʙ", "ɺ", "ɹ", "ɻ")
    private val GLIDES = setOf("j", "w", "ɥ", "ɰ", "ʋ")

    private val VOICELESS_AFFRICATES = setOf("ts", "tʂ", "ʈʂ", "tɕ", "tʃ", "pf", "tɬ", "cç")
    private val VOICED_AFFRICATES = setOf("dz", "dʐ", "ɖʐ", "dʑ", "dʒ", "bv", "dɮ", "ɟʝ")

    private val STOP_LIKE_FOR_EJECTIVE = setOf(
        "p", "t", "ʈ", "c", "k", "q", "ts", "tʂ", "ʈʂ", "tɕ", "tʃ", "tɬ", "cç"
    )

    private val CJK_LIGHT_CLITICS = setOf(
        "的", "了", "着", "过", "吗", "呢", "吧", "啊", "呀", "嘛", "个", "子", "儿", "兒", "嘅", "咗", "啦", "咩", "啲"
    )

    private val HANZI_ORDINAL_PREFIX = setOf(
        "第", "共", "约", "近", "达", "超", "满", "剩", "差", "前", "后",
        "增", "减", "加", "乘", "除", "正", "负", "每", "按", "分", "拆", "选", "含", "有"
    )

    private val HANZI_MEASURE_AFTER_NUM = setOf(
        "声", "调", "组", "次", "个", "段", "层", "遍", "名", "位", "种", "类",
        "级", "号", "章", "节", "页", "行", "列", "秒", "分", "时", "天", "日",
        "月", "年", "岁", "米", "克", "元", "块", "人", "条", "句", "字", "词", "音"
    )

    private val HANGUL_L = arrayOf(
        "ㄱ", "ㄲ", "ㄴ", "ㄷ", "ㄸ", "ㄹ", "ㅁ", "ㅂ", "ㅃ",
        "ㅅ", "ㅆ", "ㅇ", "ㅈ", "ㅉ", "ㅊ", "ㅋ", "ㅌ", "ㅍ", "ㅎ"
    )
    private val HANGUL_V = arrayOf(
        "ㅏ", "ㅐ", "ㅑ", "ㅒ", "ㅓ", "ㅔ", "ㅕ", "ㅖ", "ㅗ", "ㅘ",
        "ㅙ", "ㅚ", "ㅛ", "ㅜ", "ㅝ", "ㅞ", "ㅟ", "ㅠ", "ㅡ", "ㅢ", "ㅣ"
    )
    private val HANGUL_T = arrayOf(
        "", "ㄱ", "ㄲ", "ㄳ", "ㄴ", "ㄵ", "ㄶ", "ㄷ", "ㄹ", "ㄺ", "ㄻ", "ㄼ", "ㄽ", "ㄾ",
        "ㄿ", "ㅀ", "ㅁ", "ㅂ", "ㅄ", "ㅅ", "ㅆ", "ㅇ", "ㅈ", "ㅊ", "ㅋ", "ㅌ", "ㅍ", "ㅎ"
    )

    private val PINYIN_SYLLABLES = setOf(
        "a", "o", "e", "ai", "ei", "ao", "ou", "an", "en", "ang", "eng", "er",
        "yi", "ya", "ye", "yao", "you", "yan", "yin", "yang", "ying", "yong",
        "wu", "wa", "wo", "wai", "wei", "wan", "wen", "wang", "weng",
        "yu", "yue", "yuan", "yun", "yo", "lo", "hm", "hng", "ng", "m", "n",
        "ba", "bo", "bai", "bei", "bao", "ban", "ben", "bang", "beng",
        "bi", "bie", "biao", "bian", "bin", "bing", "bu",
        "pa", "po", "pai", "pei", "pao", "pou", "pan", "pen", "pang", "peng",
        "pi", "pie", "piao", "pian", "pin", "ping", "pu",
        "ma", "mo", "me", "mai", "mei", "mao", "mou", "man", "men", "mang", "meng",
        "mi", "mie", "miao", "miu", "mian", "min", "ming", "mu",
        "fa", "fo", "fei", "fou", "fan", "fen", "fang", "feng", "fu", "fiao",
        "da", "de", "dai", "dei", "dao", "dou", "dan", "den", "dang", "deng", "dong",
        "di", "dia", "die", "diao", "diu", "dian", "ding",
        "du", "duo", "dui", "duan", "dun",
        "ta", "te", "tai", "tei", "tao", "tou", "tan", "tang", "teng", "tong",
        "ti", "tie", "tiao", "tian", "ting",
        "tu", "tuo", "tui", "tuan", "tun",
        "na", "ne", "nai", "nei", "nao", "nou", "nan", "nen", "nang", "neng", "nong",
        "ni", "nie", "niao", "niu", "nian", "nin", "niang", "ning",
        "nu", "nuo", "nuan", "nun", "nv", "nve",
        "la", "le", "lai", "lei", "lao", "lou", "lan", "lang", "leng", "long",
        "li", "lia", "lie", "liao", "liu", "lian", "lin", "liang", "ling",
        "lu", "luo", "luan", "lun", "lv", "lve",
        "ga", "ge", "gai", "gei", "gao", "gou", "gan", "gen", "gang", "geng", "gong",
        "gu", "gua", "guo", "guai", "gui", "guan", "gun", "guang",
        "ka", "ke", "kai", "kei", "kao", "kou", "kan", "ken", "kang", "keng", "kong",
        "ku", "kua", "kuo", "kuai", "kui", "kuan", "kun", "kuang",
        "ha", "he", "hai", "hei", "hao", "hou", "han", "hen", "hang", "heng", "hong",
        "hu", "hua", "huo", "huai", "hui", "huan", "hun", "huang",
        "ji", "jia", "jie", "jiao", "jiu", "jian", "jin", "jiang", "jing", "jiong",
        "ju", "jue", "juan", "jun",
        "qi", "qia", "qie", "qiao", "qiu", "qian", "qin", "qiang", "qing", "qiong",
        "qu", "que", "quan", "qun",
        "xi", "xia", "xie", "xiao", "xiu", "xian", "xin", "xiang", "xing", "xiong",
        "xu", "xue", "xuan", "xun",
        "zha", "zhe", "zhi", "zhai", "zhei", "zhao", "zhou", "zhan", "zhen", "zhang", "zheng", "zhong",
        "zhu", "zhua", "zhuo", "zhuai", "zhui", "zhuan", "zhun", "zhuang",
        "cha", "che", "chi", "chai", "chao", "chou", "chan", "chen", "chang", "cheng", "chong",
        "chu", "chua", "chuo", "chuai", "chui", "chuan", "chun", "chuang",
        "sha", "she", "shi", "shai", "shei", "shao", "shou", "shan", "shen", "shang", "sheng",
        "shu", "shua", "shuo", "shuai", "shui", "shuan", "shun", "shuang",
        "re", "ri", "rao", "rou", "ran", "ren", "rang", "reng", "rong",
        "ru", "rua", "ruo", "rui", "ruan", "run",
        "za", "ze", "zi", "zai", "zei", "zao", "zou", "zan", "zen", "zang", "zeng", "zong",
        "zu", "zuo", "zui", "zuan", "zun",
        "ca", "ce", "ci", "cai", "cao", "cou", "can", "cen", "cang", "ceng", "cong",
        "cu", "cuo", "cui", "cuan", "cun",
        "sa", "se", "si", "sai", "sei", "sao", "sou", "san", "sen", "sang", "seng", "song",
        "su", "suo", "sui", "suan", "sun"
    )

    private val PINYIN_TONE_CHAR_MAP = mapOf(
        'ā' to 'a', 'á' to 'a', 'ǎ' to 'a', 'à' to 'a',
        'ē' to 'e', 'é' to 'e', 'ě' to 'e', 'è' to 'e', 'ê' to 'e',
        'ī' to 'i', 'í' to 'i', 'ǐ' to 'i', 'ì' to 'i',
        'ō' to 'o', 'ó' to 'o', 'ǒ' to 'o', 'ò' to 'o',
        'ū' to 'u', 'ú' to 'u', 'ǔ' to 'u', 'ù' to 'u',
        'ǖ' to 'v', 'ǘ' to 'v', 'ǚ' to 'v', 'ǜ' to 'v', 'ü' to 'v',
        'ń' to 'n', 'ň' to 'n', 'ǹ' to 'n', 'ḿ' to 'm',
        'Ā' to 'a', 'Á' to 'a', 'Ǎ' to 'a', 'À' to 'a',
        'Ē' to 'e', 'É' to 'e', 'Ě' to 'e', 'È' to 'e', 'Ê' to 'e',
        'Ī' to 'i', 'Í' to 'i', 'Ǐ' to 'i', 'Ì' to 'i',
        'Ō' to 'o', 'Ó' to 'o', 'Ǒ' to 'o', 'Ò' to 'o',
        'Ū' to 'u', 'Ú' to 'u', 'Ǔ' to 'u', 'Ù' to 'u',
        'Ǖ' to 'v', 'Ǘ' to 'v', 'Ǚ' to 'v', 'Ǜ' to 'v', 'Ü' to 'v'
    )

    private val ASYMMETRIC_WRAPPERS = listOf(
        Triple("[", "]", true),
        Triple("⟨", "⟩", true),
        Triple("(", ")", false),
        Triple("（", "）", false),
        Triple("“", "”", false),
        Triple("‘", "’", false),
        Triple("「", "」", false),
        Triple("『", "』", false),
        Triple("【", "】", false),
        Triple("《", "》", false)
    )

    private const val SANDHI_PLACEHOLDER = "\uE001"

    /**
     * Analyze [text] into acoustic segmentation units, relative duration weights, and acoustic classes.
     *
     * @param text Source transcription (Hanzi, Pinyin, IPA, delimited text, etc.).
     * @param expectedCount Optional target segment count; when specified (> 0), returned lists are
     *   strictly aligned to `expectedCount`.
     * @param preferredGranularity Optional hint (`"syllable"`, `"phone"`, or `"onset-rime"`).
     */
    fun analyze(
        text: String,
        expectedCount: Int? = null,
        preferredGranularity: String? = null
    ): TextSplitPriorPlan {
        val prefNorm = normalizePreferredGranularity(preferredGranularity)
        val trimmed = text.trim()

        if (trimmed.isEmpty()) {
            val gran = if (prefNorm == "phone") "phone" else "syllable"
            val count = expectedCount?.coerceAtLeast(1) ?: 0
            return buildFallbackPlan(count, gran)
        }

        val unwrapped = unwrapOuterPairs(trimmed)
        val body = unwrapped.body.ifEmpty { trimmed }

        val candidates = collectAllCandidates(trimmed, unwrapped, prefNorm)

        // Single atomic unit fallback when text is non-empty but yields no multi-unit split
        val singleFallbackGran = if (prefNorm == "phone") "phone" else "syllable"
        val singleProfile = estimateProfile(listOf(body), singleFallbackGran)
        val singleCandidate = Candidate(
            id = "single",
            granularity = singleFallbackGran,
            units = listOf(body),
            durationWeights = singleProfile.first,
            acousticClasses = singleProfile.second,
            confidence = 0.5
        )

        val allCands = if (candidates.isEmpty()) listOf(singleCandidate) else candidates

        if (expectedCount != null && expectedCount > 0) {
            if (expectedCount == 1) {
                val gran = toPublicGranularity(prefNorm ?: singleFallbackGran)
                val prof = estimateProfile(listOf(body), gran)
                return TextSplitPriorPlan(
                    units = listOf(body),
                    durationWeights = prof.first,
                    acousticClasses = prof.second,
                    granularity = gran
                )
            }

            // 1. Exact count match, preferring requested granularity
            val exactMatches = allCands.filter { it.units.size == expectedCount }
            val bestExact = selectPreferredCandidate(exactMatches, prefNorm)
            if (bestExact != null) {
                return toPublicPlan(bestExact, prefNorm)
            }

            // 2. Otherwise pick best base candidate (preferring >= expectedCount when possible)
            val base = selectBestForResizing(allCands, expectedCount, prefNorm)
            return resizePlanToExpectedCount(base, expectedCount, prefNorm)
        }

        val best = selectPreferredCandidate(allCands, prefNorm) ?: singleCandidate
        return toPublicPlan(best, prefNorm)
    }

    /**
     * Public helper: tokenize an IPA/phonetic string into atomic phone strings,
     * preserving affricates (`tʂ`, `tɕ`, `t͡s`), diacritics, and post-modifiers (`ʰ`, `ː`, `ʷ`, ...).
     */
    fun tokenizeIpaPhones(text: String): List<String> {
        val unwrapped = unwrapOuterPairs(text.trim()).body
        if (unwrapped.isEmpty()) return emptyList()
        val (core, tone) = splitTrailingTone(unwrapped)
        val atoms = tokenizeIpaAtoms(core)
        if (atoms.isEmpty()) return listOf(unwrapped)
        val parts = atoms.map { it.text }.toMutableList()
        if (tone.isNotEmpty()) {
            parts[parts.lastIndex] = parts.last() + tone
        }
        return parts
    }

    /**
     * Public helper: estimate `(durationWeights, acousticClasses)` for an already-segmented list of units.
     */
    fun estimateAcousticProfile(
        units: List<String>,
        granularity: String = "syllable"
    ): Pair<List<Double>, List<String>> = estimateProfile(units, granularity)

    private fun normalizePreferredGranularity(raw: String?): String? {
        val k = raw?.trim()?.lowercase(Locale.ROOT) ?: return null
        return when (k) {
            "phone", "phoneme", "phones" -> "phone"
            "onset-rime", "onset_rime", "onsetrime" -> "onset-rime"
            "syllable", "syllables", "char", "chars", "word" -> "syllable"
            else -> null
        }
    }

    private fun toPublicGranularity(gran: String): String {
        return when (gran) {
            "phone", "onset-rime" -> "phone"
            else -> "syllable"
        }
    }

    private fun toPublicPlan(cand: Candidate, prefNorm: String?): TextSplitPriorPlan {
        val gran = when (prefNorm) {
            "phone", "onset-rime" -> "phone"
            "syllable" -> "syllable"
            else -> toPublicGranularity(cand.granularity)
        }
        return TextSplitPriorPlan(
            units = cand.units,
            durationWeights = cand.durationWeights,
            acousticClasses = cand.acousticClasses,
            granularity = gran
        )
    }

    private fun selectPreferredCandidate(cands: List<Candidate>, prefNorm: String?): Candidate? {
        if (cands.isEmpty()) return null
        if (prefNorm == null) return cands.first()

        val exactGran = when (prefNorm) {
            "phone" -> cands.firstOrNull { it.granularity == "phone" }
                ?: cands.firstOrNull { it.granularity == "onset-rime" }
            "onset-rime" -> cands.firstOrNull { it.granularity == "onset-rime" }
                ?: cands.firstOrNull { it.granularity == "phone" }
            "syllable" -> cands.firstOrNull {
                it.granularity == "syllable" || it.granularity == "word" || it.granularity == "delimiter"
            }
            else -> null
        }
        return exactGran ?: cands.first()
    }

    private fun selectBestForResizing(
        cands: List<Candidate>,
        expectedCount: Int,
        prefNorm: String?
    ): Candidate {
        val preferred = selectPreferredCandidate(cands, prefNorm) ?: cands.first()
        if (preferred.units.size >= expectedCount) return preferred
        val larger = cands
            .filter { it.units.size >= expectedCount }
            .minByOrNull { it.units.size - expectedCount }
        return larger ?: cands.maxByOrNull { it.units.size } ?: preferred
    }

    private fun resizePlanToExpectedCount(
        base: Candidate,
        expectedCount: Int,
        prefNorm: String?
    ): TextSplitPriorPlan {
        val publicGran = toPublicGranularity(prefNorm ?: base.granularity)
        if (base.units.isEmpty()) {
            return buildFallbackPlan(expectedCount, publicGran)
        }
        if (base.units.size == expectedCount) {
            return toPublicPlan(base, prefNorm)
        }

        if (base.units.size > expectedCount) {
            // Merge adjacent units proportionally into expectedCount buckets
            val n = base.units.size
            val outUnits = ArrayList<String>(expectedCount)
            val outWeights = ArrayList<Double>(expectedCount)
            val outClasses = ArrayList<String>(expectedCount)
            for (b in 0 until expectedCount) {
                val start = (b * n) / expectedCount
                val end = (((b + 1) * n) / expectedCount).coerceAtLeast(start + 1).coerceAtMost(n)
                val joined = base.units.subList(start, end).joinToString("")
                var wSum = 0.0
                for (i in start until end) {
                    wSum += base.durationWeights[i].takeIf { it.isFinite() && it > 0.0 } ?: 1.0
                }
                val cls = if (publicGran == "syllable") {
                    "syllable"
                } else {
                    base.acousticClasses[start]
                }
                outUnits.add(joined)
                outWeights.add(round3(max(0.25, wSum)))
                outClasses.add(cls)
            }
            return TextSplitPriorPlan(
                units = outUnits,
                durationWeights = outWeights,
                acousticClasses = outClasses,
                granularity = publicGran
            )
        }

        // base.units.size < expectedCount: split heaviest units until reaching expectedCount
        val units = base.units.toMutableList()
        val weights = base.durationWeights.toMutableList()
        val classes = base.acousticClasses.toMutableList()

        while (units.size < expectedCount) {
            // Pick index with largest duration weight (preferring splittable multi-atom items)
            var bestIdx = 0
            var bestScore = -1.0
            for (i in units.indices) {
                val w = weights[i]
                if (w > bestScore) {
                    bestScore = w
                    bestIdx = i
                }
            }
            val origUnit = units[bestIdx]
            val origW = max(0.4, weights[bestIdx])
            val origCls = classes[bestIdx]

            // Try phone split of this unit first if it has >= 2 atoms
            val subPhones = tokenizeIpaPhones(origUnit)
            if (subPhones.size >= 2) {
                val mid = subPhones.size / 2
                val left = subPhones.subList(0, mid).joinToString("")
                val right = subPhones.subList(mid, subPhones.size).joinToString("")
                val prof = estimateProfile(listOf(left, right), publicGran)
                units[bestIdx] = left
                weights[bestIdx] = prof.first[0]
                classes[bestIdx] = prof.second[0]
                units.add(bestIdx + 1, right)
                weights.add(bestIdx + 1, prof.first[1])
                classes.add(bestIdx + 1, prof.second[1])
            } else {
                val halfW = round3(max(0.25, origW * 0.5))
                units[bestIdx] = origUnit
                weights[bestIdx] = halfW
                classes[bestIdx] = origCls
                units.add(bestIdx + 1, origUnit)
                weights.add(bestIdx + 1, halfW)
                classes.add(bestIdx + 1, origCls)
            }
        }

        return TextSplitPriorPlan(
            units = units,
            durationWeights = weights,
            acousticClasses = classes,
            granularity = publicGran
        )
    }

    private fun buildFallbackPlan(count: Int, granularity: String): TextSplitPriorPlan {
        if (count <= 0) {
            return TextSplitPriorPlan(emptyList(), emptyList(), emptyList(), granularity)
        }
        val units = (1..count).map { "u$it" }
        val defaultClass = if (granularity == "phone") "other" else "syllable"
        val weights = (0 until count).map { i ->
            if (granularity == "syllable" && count >= 3 && i == count - 1) 1.16 else 1.0
        }
        val classes = List(count) { defaultClass }
        return TextSplitPriorPlan(units, weights, classes, granularity)
    }

    // -------------------------------------------------------------------------
    // Candidate Collection Pipeline (Stages 1..4)
    // -------------------------------------------------------------------------

    private fun collectAllCandidates(
        trimmed: String,
        unwrapped: UnwrapResult,
        prefNorm: String?
    ): List<Candidate> {
        val raw = ArrayList<Candidate>()

        val stage1 = tryStage1Delimiters(unwrapped, prefNorm)
        if (!stage1.isNullOrEmpty()) {
            raw.addAll(stage1)
        }

        val stage2 = tryStage2Cjk(trimmed, unwrapped)
        if (!stage2.isNullOrEmpty()) {
            raw.addAll(stage2)
        }

        if (stage1.isNullOrEmpty() && stage2 == null) {
            val stage3 = tryStage3ToneAndPinyin(unwrapped.body, prefNorm)
            if (!stage3.isNullOrEmpty()) {
                raw.addAll(stage3)
            }
            val stage4 = tryStage4Ipa(unwrapped.body, prefNorm)
            if (stage4.isNotEmpty()) {
                raw.addAll(stage4)
            }
        }

        // Deduplicate by (granularity, joined units)
        val seen = HashSet<String>()
        val unique = ArrayList<Candidate>(raw.size)
        for (c in raw) {
            if (c.units.size < 2) continue
            val key = "${c.granularity}\u0001${c.units.joinToString("\u0000")}"
            if (seen.add(key)) {
                unique.add(c)
            }
        }
        return unique
    }

    // -------------------------------------------------------------------------
    // IPA Atomic Tokenizer & Acoustic Classifier
    // -------------------------------------------------------------------------

    private fun toCodePointStrings(s: String): List<String> {
        val out = ArrayList<String>(s.length)
        var i = 0
        while (i < s.length) {
            val cp = s.codePointAt(i)
            val charCount = Character.charCount(cp)
            out.add(s.substring(i, i + charCount))
            i += charCount
        }
        return out
    }

    private fun stripCombiningToBase(s: String): String {
        val nfd = Normalizer.normalize(s, Normalizer.Form.NFD)
        return nfd.replace(COMBINING_MARKS_RE, "").lowercase(Locale.ROOT)
    }

    private fun isStopBase(ch: String): Boolean {
        val b = stripCombiningToBase(ch)
        return b in VOICELESS_STOPS || b in VOICED_STOPS
    }

    private data class BaseClassification(
        val kind: AtomKind,
        val sonority: Int,
        val acousticClass: String,
        val weight: Double
    )

    private fun classifySingleBase(
        rawSegment: String,
        base: String,
        hasAspiration: Boolean,
        isLong: Boolean,
        isHalfLong: Boolean
    ): BaseClassification {
        val nfd = Normalizer.normalize(rawSegment, Normalizer.Form.NFD)
        val isNasalized = nfd.contains('\u0303')
        val isUnreleased = rawSegment.contains('\u031A') || rawSegment.contains('̚')
        val isExtraShort = rawSegment.contains('˘') || nfd.contains('\u0306')

        if (SYLLABIC_MARK_RE.containsMatchIn(rawSegment) && base !in IPA_VOWELS) {
            val w = when {
                isLong -> 1.8
                isHalfLong -> 1.5
                isExtraShort -> 0.95
                else -> 1.30
            }
            return BaseClassification(AtomKind.VOWEL, 6, "vowel", w)
        }

        if (base in IPA_VOWELS) {
            var w = when {
                isLong -> 1.98
                isHalfLong -> 1.68
                base in SHORT_HIGH_CENTRAL_VOWELS -> 1.20
                else -> 1.42
            }
            if (isNasalized) w *= 1.12
            if (isExtraShort) w *= 0.78
            return BaseClassification(AtomKind.VOWEL, 6, "vowel", round3(w))
        }

        if (base in VOICELESS_AFFRICATES) {
            val w = if (hasAspiration) 1.05 else 0.85
            return BaseClassification(AtomKind.CONSONANT, 1, "voiceless-obs", w)
        }

        if (base in VOICED_AFFRICATES) {
            return BaseClassification(AtomKind.CONSONANT, 1, "voiced-obs", 0.85)
        }

        if (rawSegment.contains('\u0361') || rawSegment.contains('\u035C')) {
            val first = toCodePointStrings(base).firstOrNull().orEmpty()
            val isVoiceless = first in VOICELESS_STOPS ||
                first in VOICELESS_FRICATIVES ||
                VOICELESS_DIACRITIC_RE.containsMatchIn(rawSegment) ||
                hasAspiration
            return BaseClassification(
                AtomKind.CONSONANT,
                1,
                if (isVoiceless) "voiceless-obs" else "voiced-obs",
                if (hasAspiration) 1.05 else 0.85
            )
        }

        if (base in VOICELESS_STOPS) {
            val wStop = when {
                hasAspiration -> 1.02
                isUnreleased || base == "ʔ" -> 0.50
                else -> 0.65
            }
            return BaseClassification(AtomKind.CONSONANT, 1, "voiceless-obs", wStop)
        }

        if (base in VOICED_STOPS) {
            val devoiced = VOICELESS_DIACRITIC_RE.containsMatchIn(rawSegment) || hasAspiration
            return BaseClassification(
                AtomKind.CONSONANT,
                1,
                if (devoiced) "voiceless-obs" else "voiced-obs",
                0.75
            )
        }

        if (base in VOICELESS_FRICATIVES) {
            return BaseClassification(AtomKind.CONSONANT, 2, "voiceless-obs", 1.0)
        }

        if (base in VOICED_FRICATIVES) {
            val devoiced = VOICELESS_DIACRITIC_RE.containsMatchIn(rawSegment)
            return BaseClassification(
                AtomKind.CONSONANT,
                2,
                if (devoiced) "voiceless-obs" else "voiced-obs",
                0.85
            )
        }

        if (base in NASALS) {
            return BaseClassification(AtomKind.CONSONANT, 3, "nasal-liquid", if (isLong) 1.3 else 0.95)
        }

        if (base in LIQUIDS) {
            return BaseClassification(AtomKind.CONSONANT, 4, "nasal-liquid", if (isLong) 1.25 else 0.9)
        }

        if (base in GLIDES) {
            return BaseClassification(AtomKind.GLIDE, 5, "nasal-liquid", 0.85)
        }

        return BaseClassification(AtomKind.OTHER, 0, "other", 0.8)
    }

    private data class RawAtom(
        var prefix: String,
        var core: String,
        var base: String,
        var suffix: String
    )

    private fun tokenizeIpaAtoms(text: String): List<IpaAtom> {
        if (text.isEmpty()) return emptyList()
        val cps = toCodePointStrings(text)

        // Step 1: Attach combining marks to previous unit
        val units = ArrayList<String>(cps.size)
        for (ch in cps) {
            if (ch == "\u0361" || ch == "\u035C") {
                if (units.isNotEmpty()) {
                    units[units.lastIndex] = units.last() + ch
                } else {
                    units.add(ch)
                }
                continue
            }
            if (COMBINING_MARK_RE.matches(ch) && units.isNotEmpty()) {
                units[units.lastIndex] = units.last() + ch
            } else {
                units.add(ch)
            }
        }

        // Step 2: Bridge explicit tie-bars
        val bridged = ArrayList<String>(units.size)
        var idx = 0
        while (idx < units.size) {
            var u = units[idx]
            while ((u.endsWith("\u0361") || u.endsWith("\u035C")) && idx + 1 < units.size) {
                idx++
                u += units[idx]
            }
            bridged.add(u)
            idx++
        }

        // Step 3: Build atoms
        val rawAtoms = ArrayList<RawAtom>(bridged.size)
        var pendingPrefix = ""
        var i = 0
        while (i < bridged.size) {
            val u = bridged[i]
            val next = if (i + 1 < bridged.size) bridged[i + 1] else ""

            if (u in STRESS_MARKS) {
                pendingPrefix += u
                i++
                continue
            }

            if (u in PRE_NASAL_SUPERSCRIPTS &&
                next.isNotEmpty() &&
                isStopBase(next) &&
                (rawAtoms.isEmpty() || pendingPrefix.isNotEmpty() || rawAtoms.last().base in IPA_VOWELS)
            ) {
                pendingPrefix += u
                i++
                continue
            }

            if (u == "ʰ" &&
                (rawAtoms.isEmpty() || pendingPrefix.isNotEmpty()) &&
                next.isNotEmpty() &&
                isStopBase(next)
            ) {
                pendingPrefix += u
                i++
                continue
            }

            if ((u in IPA_POST_MODIFIERS || u == "̚" || u == "˘" || CHAO_TONE_CHAR_RE.containsMatchIn(u)) &&
                rawAtoms.isNotEmpty() &&
                pendingPrefix.isEmpty()
            ) {
                rawAtoms.last().suffix += u
                while (i + 1 < bridged.size && (
                        CHAO_TONE_CHAR_RE.containsMatchIn(bridged[i + 1]) ||
                            ((bridged[i + 1] == "/" || bridged[i + 1] == "-") &&
                                i + 2 < bridged.size &&
                                CHAO_TONE_CHAR_RE.containsMatchIn(bridged[i + 2]))
                        )
                ) {
                    i++
                    rawAtoms.last().suffix += bridged[i]
                }
                i++
                continue
            }

            if (u == ":" &&
                rawAtoms.isNotEmpty() &&
                pendingPrefix.isEmpty() &&
                rawAtoms.last().base in IPA_VOWELS
            ) {
                rawAtoms.last().suffix += u
                i++
                continue
            }

            if (u == "'" &&
                rawAtoms.isNotEmpty() &&
                pendingPrefix.isEmpty() &&
                rawAtoms.last().base in STOP_LIKE_FOR_EJECTIVE
            ) {
                rawAtoms.last().suffix += u
                i++
                continue
            }

            val curBase = stripCombiningToBase(u)
            val nextBase = if (next.isNotEmpty()) stripCombiningToBase(next) else ""
            if (next.isNotEmpty() &&
                !u.contains('\u0361') &&
                !u.contains('\u035C') &&
                (curBase + nextBase) in IMPLICIT_AFFRICATES
            ) {
                rawAtoms.add(
                    RawAtom(
                        prefix = pendingPrefix,
                        core = u + next,
                        base = curBase + nextBase,
                        suffix = ""
                    )
                )
                pendingPrefix = ""
                i += 2
                continue
            }

            rawAtoms.add(
                RawAtom(
                    prefix = pendingPrefix,
                    core = u,
                    base = curBase,
                    suffix = ""
                )
            )
            pendingPrefix = ""
            i++
        }

        if (pendingPrefix.isNotEmpty()) {
            if (rawAtoms.isNotEmpty()) {
                rawAtoms.last().suffix += pendingPrefix
            } else {
                rawAtoms.add(RawAtom("", pendingPrefix, "", ""))
            }
        }

        return rawAtoms.map { a ->
            val fullText = a.prefix + a.core + a.suffix
            val hasAspiration = a.suffix.contains('ʰ') || a.suffix.contains('ʱ') || a.suffix.contains('\'')
            val isLong = a.suffix.contains('ː') || a.suffix.contains(':')
            val isHalfLong = a.suffix.contains('ˑ')
            val isStressed = a.prefix.contains('ˈ') || a.prefix.contains('ˌ')
            val cls = classifySingleBase(a.core + a.suffix, a.base, hasAspiration, isLong, isHalfLong)
            IpaAtom(
                text = fullText,
                base = a.base,
                kind = cls.kind,
                sonority = cls.sonority,
                acousticClass = cls.acousticClass,
                hasAspiration = hasAspiration,
                isLong = isLong,
                isHalfLong = isHalfLong,
                isStressed = isStressed,
                weight = cls.weight
            )
        }
    }

    // -------------------------------------------------------------------------
    // Outer Wrapper Unwrapping & Trailing Tone
    // -------------------------------------------------------------------------

    private fun isBalancedWrapped(text: String, open: String, close: String): Boolean {
        if (text.length < 2 || !text.startsWith(open) || !text.endsWith(close)) return false
        if (open == close) {
            return !text.substring(open.length, text.length - close.length).contains(open)
        }
        var depth = 0
        for (i in text.indices) {
            val ch = text[i].toString()
            if (ch == open) depth++
            else if (ch == close) depth--
            if (depth == 0 && i < text.length - 1) return false
            if (depth < 0) return false
        }
        return depth == 0
    }

    private fun unwrapOuterPairs(trimmed: String): UnwrapResult {
        var cur = trimmed
        var strippedWrapper = false
        var strippedPhoneticBracket = false

        for (guard in 0 until 4) {
            var changed = false
            if (isBalancedWrapped(cur, "/", "/")) {
                cur = cur.substring(1, cur.length - 1).trim()
                strippedWrapper = true
                strippedPhoneticBracket = true
                changed = true
            } else if (isBalancedWrapped(cur, "\"", "\"")) {
                cur = cur.substring(1, cur.length - 1).trim()
                strippedWrapper = true
                changed = true
            } else {
                for ((open, close, isPhon) in ASYMMETRIC_WRAPPERS) {
                    if (isBalancedWrapped(cur, open, close)) {
                        cur = cur.substring(open.length, cur.length - close.length).trim()
                        strippedWrapper = true
                        if (isPhon) strippedPhoneticBracket = true
                        changed = true
                        break
                    }
                }
            }
            if (!changed || cur.isEmpty()) break
        }

        return UnwrapResult(cur, strippedWrapper, strippedPhoneticBracket)
    }

    private fun splitTrailingTone(text: String): Pair<String, String> {
        val chaoMatch = TRAILING_CHAO_TONE_RE.find(text)
        if (chaoMatch != null && chaoMatch.range.first > 0) {
            return text.substring(0, chaoMatch.range.first) to chaoMatch.groupValues[1]
        }
        val numMatch = TRAILING_NUMERIC_TONE_RE.find(text)
        if (numMatch != null && numMatch.range.first > 0) {
            val core = text.substring(0, numMatch.range.first)
            if (!(core.length == 1 && core[0] in 'A'..'Z')) {
                return core to numMatch.groupValues[1]
            }
        }
        return text to ""
    }

    // -------------------------------------------------------------------------
    // Weight & Acoustic Class Estimation
    // -------------------------------------------------------------------------

    private fun estimateSegmentWeightAndClass(text: String, granularity: String): Pair<Double, String> {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return 1.0 to "other"

        if (PURE_TONE_TEXT_RE.matches(trimmed)) return 0.65 to "other"
        if (PUNCT_UNIT_RE.matches(trimmed)) return 0.35 to "other"

        if (CJK_SCRIPT_RE.containsMatchIn(trimmed)) {
            val cleaned = trimmed.replace(SENTENCE_EDGE_PUNCT_RE, "")
            val (core, _) = splitTrailingTone(cleaned)
            val chars = toCodePointStrings(core)
            if (chars.size <= 1) {
                val hasExplicitTone = core.length < cleaned.length
                val wCjk = if (!hasExplicitTone && chars.size == 1 && chars[0] in CJK_LIGHT_CLITICS) {
                    0.72
                } else {
                    1.04
                }
                return wCjk to "syllable"
            }
            return max(1.0, chars.size.toDouble()) to "syllable"
        }

        if (trimmed.length == 1 && trimmed[0] in '\u3131'..'\u314E') {
            val w = if (trimmed in VOICELESS_JAMO) 0.85 else 0.95
            val cls = when {
                trimmed in VOICELESS_JAMO -> "voiceless-obs"
                trimmed in NASAL_LIQUID_JAMO -> "nasal-liquid"
                else -> "voiced-obs"
            }
            return w to cls
        }
        if (trimmed.length == 1 && trimmed[0] in '\u314F'..'\u3163') {
            return 1.4 to "vowel"
        }

        val body = unwrapOuterPairs(trimmed).body
        val (core, _) = splitTrailingTone(body)
        val atoms = tokenizeIpaAtoms(core)
        if (atoms.isEmpty()) {
            return max(0.8, min(2.5, trimmed.length * 0.45)) to "other"
        }

        val totalWeight = atoms.sumOf { it.weight }
        if (granularity == "phone" || atoms.size == 1) {
            return round2(max(0.4, totalWeight)) to atoms[0].acousticClass
        }

        if (granularity == "onset-rime") {
            val first = atoms[0]
            val hasVowel = atoms.any { it.kind == AtomKind.VOWEL }
            val cls = when {
                first.kind == AtomKind.VOWEL -> "vowel"
                hasVowel && first.kind == AtomKind.GLIDE -> "vowel"
                else -> first.acousticClass
            }
            return round2(max(0.5, totalWeight)) to cls
        }

        return round2(max(0.6, totalWeight)) to "syllable"
    }

    private fun estimateProfile(
        texts: List<String>,
        granularity: String
    ): Pair<List<Double>, List<String>> {
        val weights = ArrayList<Double>(texts.size)
        val classes = ArrayList<String>(texts.size)
        for (i in texts.indices) {
            val (baseW, cls) = estimateSegmentWeightAndClass(texts[i], granularity)
            var w = baseW
            if (granularity == "syllable" && texts.size >= 3 && i == texts.lastIndex) {
                w = round3(w * 1.16)
            } else if (granularity == "phone" &&
                texts.size >= 4 &&
                i == texts.lastIndex &&
                (cls == "vowel" || cls == "voiceless-obs" || cls == "nasal-liquid")
            ) {
                w = round3(w * 1.18)
            }
            weights.add(w)
            classes.add(cls)
        }
        return weights to classes
    }

    private fun makeCandidate(
        id: String,
        granularity: String,
        units: List<String>,
        confidence: Double,
        weightsOverride: List<Double>? = null,
        classesOverride: List<String>? = null
    ): Candidate? {
        if (units.size < 2) return null
        val (weights, classes) = if (
            weightsOverride != null &&
            classesOverride != null &&
            weightsOverride.size == units.size &&
            classesOverride.size == units.size
        ) {
            weightsOverride to classesOverride
        } else {
            estimateProfile(units, granularity)
        }
        return Candidate(id, granularity, units, weights, classes, confidence)
    }

    // -------------------------------------------------------------------------
    // Stage 1: Delimiters
    // -------------------------------------------------------------------------

    private fun maskToneSandhiSlash(text: String): String {
        return text
            .replace(TONE_SANDHI_NUM_SLASH_RE, "$1$SANDHI_PLACEHOLDER$2")
            .replace(TONE_SANDHI_CHAO_SLASH_RE, "$1$SANDHI_PLACEHOLDER$2")
    }

    private fun maskToneSandhiHyphen(text: String): String {
        return text
            .replace(TONE_SANDHI_NUM_HYPHEN_RE, "$1$SANDHI_PLACEHOLDER$2")
            .replace(TONE_SANDHI_CHAO_HYPHEN_RE, "$1$SANDHI_PLACEHOLDER$2")
    }

    private fun isPhoneticTokenList(tokens: List<String>): Boolean {
        if (tokens.isEmpty()) return false
        var phoneticCount = 0
        for (t in tokens) {
            if (CJK_SCRIPT_RE.containsMatchIn(t)) return false
            val body = unwrapOuterPairs(t).body
            if (body.isEmpty()) continue
            if (IPA_DISTINCTIVE_RE.containsMatchIn(body)) phoneticCount++
        }
        if (phoneticCount > 0) return true
        return tokens.all { t ->
            val body = unwrapOuterPairs(t).body
            PHONETIC_SIMPLE_TOKEN_RE.matches(body) && body.length <= 6
        }
    }

    private fun splitTokensIntoPhones(tokens: List<String>): List<String> {
        val out = ArrayList<String>()
        for (tok in tokens) {
            val body = unwrapOuterPairs(tok).body
            val (core, tone) = splitTrailingTone(body)
            val atoms = tokenizeIpaAtoms(core)
            if (atoms.isEmpty()) {
                if (body.isNotEmpty()) out.add(body)
                continue
            }
            val parts = atoms.map { it.text }.toMutableList()
            if (tone.isNotEmpty()) parts[parts.lastIndex] = parts.last() + tone
            out.addAll(parts)
        }
        return out
    }

    private fun isSingleCjkChar(text: String): Boolean {
        val body = unwrapOuterPairs(text.trim()).body
        if (body.isEmpty() || WHITESPACE_RE.containsMatchIn(body)) return false
        val cleaned = body.replace(SENTENCE_EDGE_PUNCT_RE, "")
        if (cleaned.isEmpty()) return false
        val (core, _) = splitTrailingTone(cleaned)
        val chars = toCodePointStrings(core)
        if (chars.size == 1 && CJK_SCRIPT_RE.containsMatchIn(chars[0])) return true
        if (chars.size == 2 && KANA_RE.containsMatchIn(chars[0]) && SMALL_YOON_KANA_RE.matches(chars[1])) return true
        return false
    }

    private fun tryStage1Delimiters(unwrapped: UnwrapResult, prefNorm: String?): List<Candidate>? {
        val body = unwrapped.body
        for ((id, re) in STRONG_DELIMITER_RULES) {
            if (re.containsMatchIn(body)) {
                val parts = body.split(re).map { it.trim() }.filter { it.isNotEmpty() }
                if (parts.size >= 2) {
                    val out = ArrayList<Candidate>()
                    val gran = if (isPhoneticTokenList(parts) && parts.all { tokenizeIpaPhones(it).size <= 1 }) {
                        "phone"
                    } else {
                        "syllable"
                    }
                    makeCandidate(id, gran, parts, 0.98)?.let { out.add(it) }
                    if (isPhoneticTokenList(parts)) {
                        val phones = splitTokensIntoPhones(parts)
                        if (phones.size > parts.size) {
                            makeCandidate("phone-from-delim", "phone", phones, 0.72)?.let { out.add(it) }
                        }
                    }
                    return out
                }
            }
        }

        val wsPartsRaw = body.split(WHITESPACE_SPLIT_RE).filter { it.isNotEmpty() }
        val allWrappedSlash = wsPartsRaw.size >= 2 && wsPartsRaw.all { WRAPPED_SLASH_TOKEN_RE.matches(it) }

        if (!allWrappedSlash && SLASH_DELIMITER_RE.containsMatchIn(body)) {
            val masked = maskToneSandhiSlash(body)
            if (SLASH_DELIMITER_RE.containsMatchIn(masked)) {
                val parts = masked.split(SLASH_DELIMITER_RE)
                    .map { it.replace(SANDHI_PLACEHOLDER, "/").trim() }
                    .filter { it.isNotEmpty() }
                if (parts.size >= 2) {
                    val out = ArrayList<Candidate>()
                    makeCandidate("delimiter-slash", "syllable", parts, 0.95)?.let { out.add(it) }
                    if (isPhoneticTokenList(parts)) {
                        val phones = splitTokensIntoPhones(parts)
                        if (phones.size > parts.size) {
                            makeCandidate("phone-from-slash", "phone", phones, 0.74)?.let { out.add(it) }
                        }
                    }
                    return out
                }
            }
        }

        if (wsPartsRaw.size >= 2) {
            val isPhonetic = isPhoneticTokenList(wsPartsRaw)
            val hasCjk = wsPartsRaw.any { CJK_SCRIPT_RE.containsMatchIn(it) }
            val wsTokens = if (!allWrappedSlash && !isPhonetic) {
                val stripped = wsPartsRaw.map { it.replace(SENTENCE_EDGE_PUNCT_RE, "").trim() }.filter { it.isNotEmpty() }
                if (stripped.size >= 2) stripped else wsPartsRaw
            } else {
                wsPartsRaw
            }

            val prePhones = if (isPhonetic) splitTokensIntoPhones(wsPartsRaw) else emptyList()
            val allAtomicPhones = isPhonetic && prePhones.size == wsTokens.size && wsPartsRaw.all { tok ->
                val b = unwrapOuterPairs(tok).body
                val (c, _) = splitTrailingTone(b)
                tokenizeIpaAtoms(c).size <= 1
            }
            val allSingleCjk = hasCjk && wsTokens.all { isSingleCjkChar(it) }
            val wsGran = when {
                isPhonetic -> if (allAtomicPhones || prefNorm == "phone") "phone" else "syllable"
                allSingleCjk -> "syllable"
                hasCjk -> "delimiter"
                else -> "word"
            }

            val wsCand = makeCandidate("delimiter-space", wsGran, wsTokens, 0.93)
            val alts = ArrayList<Candidate>()

            if (isPhonetic) {
                val phones = splitTokensIntoPhones(wsPartsRaw)
                if (phones.size > wsTokens.size) {
                    makeCandidate("phone-penetrate", "phone", phones, if (prefNorm == "phone") 0.95 else 0.78)
                        ?.let { alts.add(it) }
                }
                val onsetRimes = splitSyllablesIntoOnsetRime(wsTokens)
                if (onsetRimes != null) {
                    makeCandidate("onset-rime-space", "onset-rime", onsetRimes, 0.76)?.let { alts.add(it) }
                }
            }

            if (hasCjk) {
                val cjkChars = tokenizeCjkUnits(body)
                if (cjkChars.size > wsTokens.size) {
                    makeCandidate("cjk-char-alt", "syllable", cjkChars, 0.76)?.let { alts.add(it) }
                }
            }

            val out = ArrayList<Candidate>()
            if (prefNorm == "phone") {
                alts.firstOrNull { it.granularity == "phone" }?.let { out.add(it) }
            }
            if (wsCand != null) out.add(wsCand)
            for (a in alts) {
                if (a !in out) out.add(a)
            }
            return out.ifEmpty { null }
        }

        // Enumeration delimiters
        for ((id, re, strictShort) in ENUM_DELIMITER_RULES) {
            if (!re.containsMatchIn(body)) continue
            val parts = body.split(re).map { it.trim() }.filter { it.isNotEmpty() }
            if (parts.size < 2) continue
            if (strictShort) {
                if (SENTENCE_END_PUNCT_RE.containsMatchIn(body)) continue
                val lengths = parts.map { toCodePointStrings(it).size }
                val maxLen = lengths.maxOrNull() ?: 0
                val minLen = lengths.minOrNull() ?: 1
                val hasCjkPart = parts.any { CJK_SCRIPT_RE.containsMatchIn(it) }
                val maxAllowed = if (hasCjkPart) 4 else 12
                if (maxLen > maxAllowed) continue
                if (maxLen.toDouble() / max(1, minLen).toDouble() > 3.0) continue
                if (!hasCjkPart && parts.any { WHITESPACE_RE.containsMatchIn(it) }) continue
            }
            makeCandidate(id, "syllable", parts, if (strictShort) 0.88 else 0.94)?.let {
                return listOf(it)
            }
        }

        // Symmetric hyphen (protecting tone sandhi hyphens)
        if (HYPHEN_DELIMITER_RE.containsMatchIn(body)) {
            val masked = maskToneSandhiHyphen(body)
            if (HYPHEN_DELIMITER_RE.containsMatchIn(masked)) {
                val parts = masked.split(HYPHEN_DELIMITER_RE)
                    .map { it.replace(SANDHI_PLACEHOLDER, "-").trim() }
                    .filter { it.isNotEmpty() }
                if (parts.size >= 2) {
                    val gran = if (isPhoneticTokenList(parts) && parts.all { tokenizeIpaPhones(it).size <= 1 }) {
                        "phone"
                    } else {
                        "syllable"
                    }
                    val out = ArrayList<Candidate>()
                    makeCandidate("delimiter-hyphen", gran, parts, 0.90)?.let { out.add(it) }
                    if (isPhoneticTokenList(parts)) {
                        val phones = splitTokensIntoPhones(parts)
                        if (phones.size > parts.size) {
                            makeCandidate("phone-from-hyphen", "phone", phones, 0.72)?.let { out.add(it) }
                        }
                    }
                    return out
                }
            }
        }

        return null
    }

    // -------------------------------------------------------------------------
    // Stage 2: CJK (Hanzi, Kana Mora, Hangul)
    // -------------------------------------------------------------------------

    private fun tokenizeJapaneseMora(text: String): List<String> {
        val chars = toCodePointStrings(text)
        val raw = ArrayList<String>(chars.size)
        for (ch in chars) {
            if (ch.isBlank()) continue
            if (SMALL_YOON_KANA_RE.matches(ch) &&
                raw.isNotEmpty() &&
                KANA_RE.containsMatchIn(raw.last()) &&
                !PUNCT_UNIT_RE.matches(raw.last())
            ) {
                raw[raw.lastIndex] = raw.last() + ch
            } else {
                raw.add(ch)
            }
        }
        return raw.filter { !PUNCT_UNIT_RE.matches(it) }
    }

    private fun isToneSuffixAt(
        chars: List<String>,
        digitStart: Int,
        digitEnd: Int,
        prevUnit: String
    ): Boolean {
        if (prevUnit.isEmpty() || !HANZI_RE.containsMatchIn(prevUnit)) return false
        val digitStr = chars.subList(digitStart, digitEnd).joinToString("")
        if (!NUMERIC_TONE_SEQ_RE.matches(digitStr)) return false

        val prevHanzi = toCodePointStrings(prevUnit).firstOrNull().orEmpty()
        val nextChar = if (digitEnd < chars.size) chars[digitEnd] else ""
        if (prevHanzi in HANZI_ORDINAL_PREFIX) return false
        if (digitStr.length == 1 && nextChar.isNotEmpty() && nextChar in HANZI_MEASURE_AFTER_NUM) return false
        return true
    }

    private fun tokenizeCjkUnits(text: String): List<String> {
        val chars = toCodePointStrings(text)
        val units = ArrayList<String>(chars.size)
        var i = 0
        while (i < chars.size) {
            val ch = chars[i]
            if (ch.isBlank()) {
                i++
                continue
            }
            if (PUNCT_UNIT_RE.matches(ch)) {
                units.add(ch)
                i++
                continue
            }
            if (CHAO_TONE_CHAR_RE.containsMatchIn(ch)) {
                var j = i
                while (j < chars.size && (
                        CHAO_TONE_CHAR_RE.containsMatchIn(chars[j]) ||
                            ((chars[j] == "/" || chars[j] == "-") &&
                                j + 1 < chars.size &&
                                CHAO_TONE_CHAR_RE.containsMatchIn(chars[j + 1]))
                        )
                ) {
                    j++
                }
                val toneStr = chars.subList(i, j).joinToString("")
                if (units.isNotEmpty() && !PUNCT_UNIT_RE.matches(units.last())) {
                    units[units.lastIndex] = units.last() + toneStr
                } else {
                    units.add(toneStr)
                }
                i = j
                continue
            }
            if (HANZI_RE.containsMatchIn(ch) || HANGUL_SYLLABLE_RE.containsMatchIn(ch)) {
                units.add(ch)
                i++
                continue
            }
            if (KANA_RE.containsMatchIn(ch)) {
                if (SMALL_YOON_KANA_RE.matches(ch) && units.isNotEmpty() && KANA_RE.containsMatchIn(units.last())) {
                    units[units.lastIndex] = units.last() + ch
                } else {
                    units.add(ch)
                }
                i++
                continue
            }
            if (isAsciiDigit(ch)) {
                var j = i
                while (j < chars.size && (
                        isAsciiDigit(chars[j]) ||
                            ((chars[j] == "/" || chars[j] == "-" || chars[j] == ".") &&
                                j + 1 < chars.size &&
                                isAsciiDigit(chars[j + 1]))
                        )
                ) {
                    j++
                }
                val numStr = chars.subList(i, j).joinToString("")
                if (units.isNotEmpty() && isToneSuffixAt(chars, i, j, units.last())) {
                    units[units.lastIndex] = units.last() + numStr
                } else {
                    units.add(numStr)
                }
                i = j
                continue
            }
            if (isAsciiLetter(ch)) {
                var j = i
                while (j < chars.size && isAsciiWordChar(chars[j])) {
                    j++
                }
                units.add(chars.subList(i, j).joinToString(""))
                i = j
                continue
            }
            units.add(ch)
            i++
        }
        return units.filter { !PUNCT_UNIT_RE.matches(it) }
    }

    private fun decomposeSingleHangul(ch: String): List<String>? {
        if (ch.length != 1) return null
        val code = ch[0].code
        if (code < 0xAC00 || code > 0xD7A3) return null
        val offset = code - 0xAC00
        val l = offset / 588
        val v = (offset % 588) / 28
        val t = offset % 28
        val out = mutableListOf(HANGUL_L[l], HANGUL_V[v])
        if (t > 0) out.add(HANGUL_T[t])
        return out
    }

    private fun isAsciiDigit(s: String): Boolean = s.length == 1 && s[0] in '0'..'9'

    private fun isAsciiLetter(s: String): Boolean =
        s.length == 1 && (s[0] in 'A'..'Z' || s[0] in 'a'..'z')

    private fun isAsciiWordChar(s: String): Boolean =
        s.length == 1 && (s[0] in 'A'..'Z' || s[0] in 'a'..'z' || s[0] in '0'..'9' || s[0] == '_' || s[0] == '\'')

    internal fun mergeErhua(units: List<String>): List<String>? {
        val out = ArrayList<String>(units.size)
        var merged = false
        for (idx in units.indices) {
            val cur = units[idx]
            val curBase = splitTrailingTone(cur).first
            val isErhuaChar = curBase == "儿" || curBase == "兒"
            if (isErhuaChar && out.isNotEmpty()) {
                val prev = out.last()
                val prevBase = splitTrailingTone(prev).first
                val nextBase = if (idx + 1 < units.size) splitTrailingTone(units[idx + 1]).first else ""
                val canFuse = HANZI_RE.containsMatchIn(prevBase) &&
                    prevBase != "儿" &&
                    prevBase != "兒" &&
                    prevBase !in ERHUA_NON_FUSING_PREFIXES &&
                    nextBase !in ERHUA_NON_FUSING_FOLLOWERS
                if (canFuse) {
                    out[out.lastIndex] = prev + cur
                    merged = true
                    continue
                }
            }
            out.add(cur)
        }
        return if (merged && out.isNotEmpty()) out else null
    }

    private fun tryStage2Cjk(trimmed: String, unwrapped: UnwrapResult): List<Candidate>? {
        val body = unwrapped.body
        if (!CJK_SCRIPT_RE.containsMatchIn(body)) return null

        val workingText = body
        val hasHanzi = HANZI_RE.containsMatchIn(workingText)
        val hasHangul = HANGUL_ANY_RE.containsMatchIn(workingText)
        val hasKana = KANA_RE.containsMatchIn(workingText)

        if (hasKana && !hasHanzi && !hasHangul) {
            val morae = tokenizeJapaneseMora(workingText)
            return if (morae.size >= 2) {
                listOfNotNull(makeCandidate("kana-mora", "syllable", morae, 0.93))
            } else {
                emptyList()
            }
        }

        if (hasHangul && !hasHanzi && !hasKana) {
            val syls = tokenizeCjkUnits(workingText)
            if (syls.size >= 2) {
                return listOfNotNull(makeCandidate("hangul-syllable", "syllable", syls, 0.94))
            }
            if (syls.size == 1 && toCodePointStrings(syls[0]).size == 1) {
                val jamo = decomposeSingleHangul(syls[0])
                if (jamo != null && jamo.size >= 2) {
                    return listOfNotNull(makeCandidate("hangul-jamo", "phone", jamo, 0.90))
                }
            }
            return emptyList()
        }

        val units = tokenizeCjkUnits(workingText)
        if (units.size < 2) return emptyList()

        val results = ArrayList<Candidate>()
        makeCandidate("cjk-char", "syllable", units, 0.94)?.let { results.add(it) }

        mergeErhua(units)?.let { erhua ->
            makeCandidate("cjk-erhua", "syllable", erhua, 0.72)?.let { results.add(it) }
        }

        if (CJK_CLAUSE_PUNCT_RE.containsMatchIn(trimmed)) {
            val clauses = body.split(CJK_CLAUSE_PUNCT_RE)
                .map { it.trim() }
                .filter { it.isNotEmpty() }
            if (clauses.size in 2 until units.size) {
                makeCandidate("cjk-clause", "delimiter", clauses, 0.78)?.let { results.add(it) }
            }
        }

        return results
    }

    // -------------------------------------------------------------------------
    // Stage 3: Tone-Anchored Strings & Continuous Mandarin Pinyin
    // -------------------------------------------------------------------------

    private fun splitByToneAnchors(text: String): List<String>? {
        val matches = TONE_ANCHOR_RE.findAll(text).toList()
        if (matches.isEmpty()) return null

        val hasTrailingAfterSingle = matches.size == 1 &&
            matches[0].range.first > 0 &&
            matches[0].range.last + 1 < text.length &&
            tokenizeIpaAtoms(text.substring(matches[0].range.last + 1)).any { it.kind == AtomKind.VOWEL }

        if (matches.size < 2 && !hasTrailingAfterSingle) return null

        val segments = ArrayList<String>()
        var cursor = 0
        for (m in matches) {
            if (m.range.first <= cursor) return null
            segments.add(text.substring(cursor, m.range.last + 1))
            cursor = m.range.last + 1
        }
        if (cursor < text.length) {
            val tail = text.substring(cursor)
            if (tail.isNotBlank()) segments.add(tail)
        }
        return if (segments.size >= 2) segments else null
    }

    private fun splitSyllablesIntoOnsetRime(syllables: List<String>): List<String>? {
        val out = ArrayList<String>(syllables.size * 2)
        var anySplit = false
        for (syl in syllables) {
            val (core, tone) = splitTrailingTone(syl)
            val atoms = tokenizeIpaAtoms(core)
            val firstVowel = atoms.indexOfFirst { it.kind == AtomKind.VOWEL }
            if (firstVowel > 0) {
                var splitIdx = firstVowel
                if (splitIdx >= 2 && atoms[splitIdx - 1].kind == AtomKind.GLIDE && tone.isNotEmpty()) {
                    splitIdx--
                }
                val onset = atoms.subList(0, splitIdx).joinToString("") { it.text }
                val rime = atoms.subList(splitIdx, atoms.size).joinToString("") { it.text } + tone
                out.add(onset)
                out.add(rime)
                anySplit = true
            } else {
                out.add(syl)
            }
        }
        return if (anySplit && out.size > syllables.size) out else null
    }

    private fun normalizePinyinText(text: String): Pair<String, Boolean>? {
        if (IPA_DISTINCTIVE_RE.containsMatchIn(text) || text.any { it in '0'..'9' }) return null
        val sb = StringBuilder(text.length)
        var hasToneMark = false
        for (ch in text) {
            val mapped = PINYIN_TONE_CHAR_MAP[ch]
            if (mapped != null) {
                sb.append(mapped)
                hasToneMark = true
            } else if (ch in 'a'..'z' || ch in 'A'..'Z') {
                sb.append(ch.lowercaseChar())
            } else {
                return null
            }
        }
        return sb.toString() to hasToneMark
    }

    private fun segmentSinglePinyinChunk(original: String, norm: String): List<String>? {
        val n = norm.length
        if (n == 0) return null
        val inf = 1_000_000_000
        val dp = IntArray(n + 1) { inf }
        val nextIdx = IntArray(n + 1) { -1 }
        dp[n] = 0

        for (i in n - 1 downTo 0) {
            val maxLen = min(6, n - i)
            for (len in 1..maxLen) {
                val sub = norm.substring(i, i + len)
                if (sub !in PINYIN_SYLLABLES) continue
                val candCost = 1 + dp[i + len]
                if (candCost < dp[i]) {
                    dp[i] = candCost
                    nextIdx[i] = i + len
                } else if (candCost == dp[i] && nextIdx[i] != -1) {
                    val curNextChar = norm.getOrNull(nextIdx[i]) ?: '\u0000'
                    val newNextChar = norm.getOrNull(i + len) ?: '\u0000'
                    val curIsVowelStart = curNextChar == 'a' || curNextChar == 'e' || curNextChar == 'o'
                    val newIsVowelStart = newNextChar == 'a' || newNextChar == 'e' || newNextChar == 'o'
                    if (curIsVowelStart && !newIsVowelStart) {
                        nextIdx[i] = i + len
                    }
                }
            }
        }

        if (dp[0] >= inf) return null

        val origChars = toCodePointStrings(original)
        val out = ArrayList<String>()
        var pos = 0
        while (pos < n) {
            val end = nextIdx[pos]
            if (end <= pos) return null
            out.add(origChars.subList(pos, end).joinToString(""))
            pos = end
        }
        return out
    }

    private fun segmentContinuousPinyin(text: String): Pair<List<String>, Boolean>? {
        if (text.length < 2) return null
        if (text.contains('\'')) {
            val chunks = text.split('\'')
            if (chunks.any { it.isEmpty() }) return null
            val allSyls = ArrayList<String>()
            var anyTone = false
            for (chunk in chunks) {
                val (norm, hasTone) = normalizePinyinText(chunk) ?: return null
                if (hasTone) anyTone = true
                val segs = segmentSinglePinyinChunk(chunk, norm) ?: return null
                allSyls.addAll(segs)
            }
            return if (allSyls.size >= 2) allSyls to anyTone else null
        }
        val (norm, hasTone) = normalizePinyinText(text) ?: return null
        val segs = segmentSinglePinyinChunk(text, norm) ?: return null
        return if (segs.size >= 2) segs to hasTone else null
    }

    private fun tryStage3ToneAndPinyin(body: String, prefNorm: String?): List<Candidate>? {
        val toneSegments = splitByToneAnchors(body)
        if (toneSegments != null) {
            val anchorCand = makeCandidate("tone-anchor", "syllable", toneSegments, 0.94)
            val phones = splitTokensIntoPhones(toneSegments)
            val phoneCand = if (phones.size > toneSegments.size) {
                makeCandidate("phone-from-tone-anchor", "phone", phones, if (prefNorm == "phone") 0.92 else 0.75)
            } else null
            val onsetRimes = splitSyllablesIntoOnsetRime(toneSegments)
            val onsetRimeCand = onsetRimes?.let {
                makeCandidate("onset-rime-from-tone-anchor", "onset-rime", it, if (prefNorm == "onset-rime") 0.91 else 0.72)
            }

            return when (prefNorm) {
                "phone" -> listOfNotNull(phoneCand, anchorCand, onsetRimeCand)
                "onset-rime" -> listOfNotNull(onsetRimeCand, anchorCand, phoneCand)
                else -> listOfNotNull(anchorCand, phoneCand, onsetRimeCand)
            }
        }

        val py = segmentContinuousPinyin(body)
        if (py != null) {
            val (syls, hasTone) = py
            val pyCand = makeCandidate("pinyin-syllable", "syllable", syls, if (hasTone) 0.92 else 0.84)
            val phones = splitTokensIntoPhones(syls)
            val phoneCand = if (phones.size > syls.size) {
                makeCandidate("phone-from-pinyin", "phone", phones, 0.65)
            } else null
            val onsetRimes = splitSyllablesIntoOnsetRime(syls)
            val onsetRimeCand = onsetRimes?.let {
                makeCandidate("onset-rime-from-pinyin", "onset-rime", it, 0.70)
            }
            return when (prefNorm) {
                "phone" -> listOfNotNull(phoneCand, onsetRimeCand, pyCand)
                "onset-rime" -> listOfNotNull(onsetRimeCand, phoneCand, pyCand)
                else -> listOfNotNull(pyCand, phoneCand, onsetRimeCand)
            }
        }

        return null
    }

    // -------------------------------------------------------------------------
    // Stage 4: IPA Syllabification, Onset-Rime & Atomic Phones
    // -------------------------------------------------------------------------

    private data class VowelPeak(val start: Int, val end: Int)

    private fun findVowelPeaks(atoms: List<IpaAtom>): List<VowelPeak> {
        val peaks = ArrayList<VowelPeak>()
        var i = 0
        while (i < atoms.size) {
            if (atoms[i].kind == AtomKind.VOWEL) {
                val start = i
                while (i + 1 < atoms.size && atoms[i + 1].kind == AtomKind.VOWEL && !atoms[i + 1].isStressed) {
                    i++
                }
                peaks.add(VowelPeak(start, i))
            }
            i++
        }
        return peaks
    }

    private fun canFormOnsetCluster(prev: IpaAtom, next: IpaAtom): Boolean {
        if (prev.sonority <= 2 && next.sonority >= 4) return true
        if ((prev.base == "s" || prev.base == "ʃ") && next.sonority == 1 && next.acousticClass == "voiceless-obs") {
            return true
        }
        return false
    }

    private fun syllabifyIpaAtoms(atoms: List<IpaAtom>, peaks: List<VowelPeak>): List<String> {
        if (peaks.size < 2) return listOf(atoms.joinToString("") { it.text })

        val splitIndices = ArrayList<Int>(peaks.size - 1)
        for (p in 0 until peaks.size - 1) {
            val leftEnd = peaks[p].end
            val rightStart = peaks[p + 1].start
            val consCount = rightStart - leftEnd - 1

            if (consCount <= 0) {
                splitIndices.add(rightStart)
                continue
            }

            var stressSplit = -1
            for (k in leftEnd + 1 until rightStart) {
                if (atoms[k].isStressed) {
                    stressSplit = k
                    break
                }
            }
            if (stressSplit != -1) {
                splitIndices.add(stressSplit)
                continue
            }

            if (consCount == 1) {
                splitIndices.add(leftEnd + 1)
                continue
            }

            var onsetStart = rightStart - 1
            while (onsetStart > leftEnd + 1 && canFormOnsetCluster(atoms[onsetStart - 1], atoms[onsetStart])) {
                onsetStart--
            }
            splitIndices.add(onsetStart)
        }

        val syllables = ArrayList<String>(peaks.size)
        var prevIdx = 0
        for (idx in splitIndices) {
            val s = atoms.subList(prevIdx, idx).joinToString("") { it.text }
            if (s.isNotEmpty()) syllables.add(s)
            prevIdx = idx
        }
        val tail = atoms.subList(prevIdx, atoms.size).joinToString("") { it.text }
        if (tail.isNotEmpty()) syllables.add(tail)
        return syllables
    }

    private fun tryStage4Ipa(body: String, prefNorm: String?): List<Candidate> {
        if (body.contains('.') && !body.startsWith('.') && !body.endsWith('.')) {
            val dotParts = body.split('.').filter { it.isNotEmpty() }
            if (dotParts.size >= 2) {
                val sylCand = makeCandidate("ipa-dot-syllable", "syllable", dotParts, 0.94)
                val phones = splitTokensIntoPhones(dotParts)
                val phoneCand = if (phones.size > dotParts.size) {
                    makeCandidate("ipa-dot-phone", "phone", phones, if (prefNorm == "phone") 0.93 else 0.76)
                } else null
                return if (prefNorm == "phone") {
                    listOfNotNull(phoneCand, sylCand)
                } else {
                    listOfNotNull(sylCand, phoneCand)
                }
            }
        }

        val (core, tone) = splitTrailingTone(body)
        if (core.isEmpty()) return emptyList()
        val atoms = tokenizeIpaAtoms(core)
        if (atoms.isEmpty()) return emptyList()

        val hasTone = tone.isNotEmpty() ||
            COMBINING_TONE_MARK_RE.containsMatchIn(Normalizer.normalize(core, Normalizer.Form.NFD)) ||
            CHAO_TONE_CHAR_RE.containsMatchIn(core)

        val phoneTexts = atoms.map { it.text }.toMutableList()
        if (tone.isNotEmpty()) {
            phoneTexts[phoneTexts.lastIndex] = phoneTexts.last() + tone
        }
        val phoneWeights = atoms.map { it.weight }
        val phoneClasses = atoms.map { it.acousticClass }
        val peaks = findVowelPeaks(atoms)

        // 4A. Polysyllabic IPA
        if (peaks.size >= 2) {
            val sylTexts = syllabifyIpaAtoms(atoms, peaks).toMutableList()
            if (tone.isNotEmpty() && sylTexts.isNotEmpty()) {
                sylTexts[sylTexts.lastIndex] = sylTexts.last() + tone
            }
            val sylCand = makeCandidate("ipa-syllable", "syllable", sylTexts, if (prefNorm == "phone") 0.78 else 0.89)
            val phoneCand = makeCandidate(
                id = "ipa-phone",
                granularity = "phone",
                units = phoneTexts,
                confidence = if (prefNorm == "phone") 0.93 else 0.78,
                weightsOverride = phoneWeights,
                classesOverride = phoneClasses
            )
            return if (prefNorm == "phone") {
                listOfNotNull(phoneCand, sylCand)
            } else {
                listOfNotNull(sylCand, phoneCand)
            }
        }

        // 4B. Monosyllabic IPA
        if (peaks.size == 1) {
            val firstVowelIdx = peaks[0].start
            var onsetSplitIdx = firstVowelIdx
            if (onsetSplitIdx >= 2 &&
                atoms[onsetSplitIdx - 1].kind == AtomKind.GLIDE &&
                (hasTone || prefNorm == "onset-rime")
            ) {
                onsetSplitIdx--
            }
            val onsetAtoms = atoms.subList(0, onsetSplitIdx)
            val rimeAtoms = atoms.subList(onsetSplitIdx, atoms.size)
            val hasOnset = onsetAtoms.isNotEmpty() && rimeAtoms.isNotEmpty()

            if (!hasOnset) {
                val phoneCand = makeCandidate(
                    id = "ipa-phone",
                    granularity = "phone",
                    units = phoneTexts,
                    confidence = 0.88,
                    weightsOverride = phoneWeights,
                    classesOverride = phoneClasses
                )
                return listOfNotNull(phoneCand)
            }

            val onsetText = onsetAtoms.joinToString("") { it.text }
            val rimeWithToneText = rimeAtoms.joinToString("") { it.text } + tone
            val onsetWeight = round3(onsetAtoms.sumOf { it.weight })
            val rimeWeight = round3(rimeAtoms.sumOf { it.weight })
            val onsetClass = onsetAtoms[0].acousticClass
            val rimeClass = "vowel"

            val onsetRimeCand = makeCandidate(
                id = "ipa-onset-rime",
                granularity = "onset-rime",
                units = listOf(onsetText, rimeWithToneText),
                confidence = if (prefNorm == "onset-rime" || hasTone) 0.92 else 0.78,
                weightsOverride = listOf(onsetWeight, rimeWeight),
                classesOverride = listOf(onsetClass, rimeClass)
            )
            val phoneCand = makeCandidate(
                id = "ipa-phone",
                granularity = "phone",
                units = phoneTexts,
                confidence = if (prefNorm == "phone" || !hasTone) 0.92 else 0.80,
                weightsOverride = phoneWeights,
                classesOverride = phoneClasses
            )

            return when {
                prefNorm == "phone" -> listOfNotNull(phoneCand, onsetRimeCand)
                prefNorm == "onset-rime" -> listOfNotNull(onsetRimeCand, phoneCand)
                hasTone -> listOfNotNull(onsetRimeCand, phoneCand)
                else -> listOfNotNull(phoneCand, onsetRimeCand)
            }
        }

        // 4C. Consonant cluster
        if (atoms.size >= 2) {
            return listOfNotNull(
                makeCandidate(
                    id = "ipa-cluster-phone",
                    granularity = "phone",
                    units = phoneTexts,
                    confidence = 0.85,
                    weightsOverride = phoneWeights,
                    classesOverride = phoneClasses
                )
            )
        }

        return emptyList()
    }

    private fun round2(v: Double): Double = round(v * 100.0) / 100.0
    private fun round3(v: Double): Double = round(v * 1000.0) / 1000.0
}
