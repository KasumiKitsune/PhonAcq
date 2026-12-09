package com.example.ui.theme

import androidx.compose.material3.Typography
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.text.Paragraph
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontSynthesis
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.font.createFontFamilyResolver
import androidx.compose.ui.text.platform.Font
import androidx.compose.ui.text.platform.FontLoadResult
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import org.jetbrains.skia.paragraph.TypefaceFontProviderWithFallback
import java.util.Collections
import java.util.WeakHashMap

/**
 * Four-layer bundled studio typography & dialect-phonetics font chain for PhonAcq Desktop (Windows & macOS):
 *
 * Layer 1 — `Sarasa UI SC` (更纱黑体 UI 大陆规范版, Unhinted v1.0.43, Regular 400 + SemiBold 600):
 *   Replaces Windows' GDI-hinted Microsoft YaHei with clean, unhinted Mainland China SC glyphs,
 *   proportional compact UI punctuation, and crisp 11–14sp small-text legibility in Skia.
 *
 * Layer 2 — `PhonAcq IPA Sans` (`DejaVu Sans` Regular 400 + Bold 700):
 *   Full international phonetic alphabet, Sinological extensions (`ɿ`, `ʅ`, `ʮ`, `ʯ`, `ȶ`, `ȡ`, `ȵ`, `ᴇ`),
 *   Chao five-level tone letters (`˥`, `˦`, `˧`, `˨`, `˩`), dotted circle (`◌`), and GPOS combining marks
 *   (`◌̃`, `◌̥`, `◌̱`, `p̚`, `t͡ɕ`), preventing missing IPA symbols (`ɕ`, `ʅ`, `ᴇ`) from falling through to OS fonts.
 *
 * Layer 3 — `Plangothic P1` (遍黑体 P1 Regular, 65,440 glyphs, ~19.6 MB — prewarmed asynchronously on IO):
 *   Complete sans-serif coverage of CJK Unified Ideographs Extension B, C, D, and E (`U+20000..U+2CEAF`),
 *   preventing Windows from substituting mismatched serif `SimSun-ExtB` on Cantonese/Min/Hakka/Wu dialect words.
 *
 * Layer 4 — `Plangothic P2` (遍黑体 P2 Regular, 42,152 glyphs, ~11.8 MB — prewarmed asynchronously on IO):
 *   Complete sans-serif coverage of CJK Unified Ideographs Extension F, G, H, and I (`U+2CEB0..U+323AF`, `U+2EBF0..U+2EE5F`).
 */
object DesktopTypographyChain {

    const val UNIFIED_SARASA_ALIAS = "PhonAcqSarasaUI"
    const val UNIFIED_IPA_ALIAS = "PhonAcqIpaSans"
    const val UNIFIED_PLANGOTHIC_P1_ALIAS = "PhonAcqPlangothicP1"
    const val UNIFIED_PLANGOTHIC_P2_ALIAS = "PhonAcqPlangothicP2"

    private fun sarasaFontList(): List<Font> = listOf(
        Font(resource = "fonts/SarasaUiSC-Regular.ttf", weight = FontWeight.Light),
        Font(resource = "fonts/SarasaUiSC-Regular.ttf", weight = FontWeight.Normal),
        Font(resource = "fonts/SarasaUiSC-Regular.ttf", weight = FontWeight.Medium),
        Font(resource = "fonts/SarasaUiSC-SemiBold.ttf", weight = FontWeight.SemiBold),
        Font(resource = "fonts/SarasaUiSC-SemiBold.ttf", weight = FontWeight.Bold),
        Font(resource = "fonts/SarasaUiSC-SemiBold.ttf", weight = FontWeight.ExtraBold)
    )

    private fun ipaFontList(): List<Font> = listOf(
        Font(resource = "fonts/phonacq_ipa_sans.ttf", weight = FontWeight.Light),
        Font(resource = "fonts/phonacq_ipa_sans.ttf", weight = FontWeight.Normal),
        Font(resource = "fonts/phonacq_ipa_sans.ttf", weight = FontWeight.Medium),
        Font(resource = "fonts/phonacq_ipa_sans_bold.ttf", weight = FontWeight.SemiBold),
        Font(resource = "fonts/phonacq_ipa_sans_bold.ttf", weight = FontWeight.Bold),
        Font(resource = "fonts/phonacq_ipa_sans_bold.ttf", weight = FontWeight.ExtraBold)
    )

    val studioUiFontFamily: FontFamily by lazy {
        runCatching { FontFamily(sarasaFontList()) }
            .onFailure { warn("Failed to build studioUiFontFamily", it) }
            .getOrDefault(FontFamily.Default)
    }

    val phoneticIpaFontFamily: FontFamily by lazy {
        runCatching { FontFamily(ipaFontList()) }
            .onFailure { warn("Failed to build phoneticIpaFontFamily", it) }
            .getOrDefault(FontFamily.Default)
    }

    val plangothicP1FontFamily: FontFamily by lazy {
        runCatching {
            FontFamily(
                Font(resource = "fonts/PlangothicP1-Regular.ttf", weight = FontWeight.Normal)
            )
        }.onFailure { warn("Failed to build plangothicP1FontFamily", it) }
            .getOrDefault(FontFamily.Default)
    }

    val plangothicP2FontFamily: FontFamily by lazy {
        runCatching {
            FontFamily(
                Font(resource = "fonts/PlangothicP2-Regular.ttf", weight = FontWeight.Normal)
            )
        }.onFailure { warn("Failed to build plangothicP2FontFamily", it) }
            .getOrDefault(FontFamily.Default)
    }

    private val fullCompositeUiFontFamily: FontFamily by lazy {
        runCatching {
            FontFamily(
                sarasaFontList() + ipaFontList() + listOf(
                    Font(resource = "fonts/PlangothicP1-Regular.ttf", weight = FontWeight.Normal),
                    Font(resource = "fonts/PlangothicP2-Regular.ttf", weight = FontWeight.Normal)
                )
            )
        }.onFailure { warn("Failed to build fullCompositeUiFontFamily", it) }
            .getOrDefault(studioUiFontFamily)
    }

    private val fullCompositePhoneticFontFamily: FontFamily by lazy {
        runCatching {
            FontFamily(
                ipaFontList() + sarasaFontList() + listOf(
                    Font(resource = "fonts/PlangothicP1-Regular.ttf", weight = FontWeight.Normal),
                    Font(resource = "fonts/PlangothicP2-Regular.ttf", weight = FontWeight.Normal)
                )
            )
        }.onFailure { warn("Failed to build fullCompositePhoneticFontFamily", it) }
            .getOrDefault(phoneticIpaFontFamily)
    }

    private val _extensionsLoadedFlow = MutableStateFlow(false)
    val extensionsLoadedFlow: StateFlow<Boolean> = _extensionsLoadedFlow.asStateFlow()

    var extensionsLoaded: Boolean by mutableStateOf(false)
        private set

    var typography: Typography by mutableStateOf(buildPhonAcqTypography(studioUiFontFamily))
        private set

    var activePhoneticFontFamily: FontFamily by mutableStateOf(phoneticIpaFontFamily)
        private set

    private val chainLock = Any()
    private val configuredCoreResolvers = Collections.synchronizedMap(WeakHashMap<FontFamily.Resolver, Boolean>())
    private val configuredFullResolvers = Collections.synchronizedMap(WeakHashMap<FontFamily.Resolver, Boolean>())

    private val weightsToBind = listOf(
        FontWeight.Light,
        FontWeight.Normal,
        FontWeight.Medium,
        FontWeight.SemiBold,
        FontWeight.Bold,
        FontWeight.ExtraBold
    )

    /**
     * Synchronously installs ONLY the lightweight core UI & IPA fonts (`Sarasa UI SC` + `IPA Sans`)
     * for an instant, non-blocking first frame. Call [prewarmExtensions] on `Dispatchers.IO`
     * afterwards to load the 31 MB `Plangothic P1/P2` CJK Extension fonts and upgrade the UI.
     */
    fun installCoreSync(resolver: FontFamily.Resolver) {
        if (configuredCoreResolvers[resolver] == true) return
        synchronized(chainLock) {
            if (configuredCoreResolvers[resolver] == true) return

            val sarasaResultsByWeight = weightsToBind.associateWith { w ->
                resolveLoadResult(resolver, studioUiFontFamily, w)
            }
            val ipaResultsByWeight = weightsToBind.associateWith { w ->
                resolveLoadResult(resolver, phoneticIpaFontFamily, w)
            }

            registerUnifiedAliasesInFontProvider(
                resolver = resolver,
                sarasaRegular = sarasaResultsByWeight[FontWeight.Normal]?.typeface,
                sarasaSemiBold = sarasaResultsByWeight[FontWeight.SemiBold]?.typeface,
                ipaRegular = ipaResultsByWeight[FontWeight.Normal]?.typeface,
                ipaBold = ipaResultsByWeight[FontWeight.Bold]?.typeface,
                plangothicP1 = null,
                plangothicP2 = null
            )

            patchChainAliasesForFamilies(
                sarasaResultsByWeight = sarasaResultsByWeight,
                ipaResultsByWeight = ipaResultsByWeight,
                p1Aliases = emptyList(),
                p2Aliases = emptyList()
            )

            configuredCoreResolvers[resolver] = true
        }
    }

    /**
     * Prewarms the 31 MB `Plangothic P1` & `Plangothic P2` CJK Extension fonts off the UI thread on
     * `Dispatchers.IO`, registers them into Skia's `TypefaceFontProviderWithFallback`, patches the
     * composite fallback aliases, and reactively upgrades [typography] and [activePhoneticFontFamily]
     * so all visible Compose text seamlessly gains Ext-B..I coverage.
     */
    suspend fun prewarmExtensions(resolver: FontFamily.Resolver) {
        if (configuredFullResolvers[resolver] == true && extensionsLoaded) return

        val (p1Result, p2Result) = withContext(Dispatchers.IO) {
            installCoreSync(resolver)
            val p1 = resolveLoadResult(resolver, plangothicP1FontFamily, FontWeight.Normal)
            val p2 = resolveLoadResult(resolver, plangothicP2FontFamily, FontWeight.Normal)
            p1 to p2
        }

        withContext(Dispatchers.IO) {
            bindFullChainLocked(resolver, p1Result, p2Result)
        }

        // Back on caller's coroutine context (UI/main): publish upgraded Typography & Phonetic FontFamily
        if (!extensionsLoaded) {
            typography = buildPhonAcqTypography(fullCompositeUiFontFamily)
            activePhoneticFontFamily = fullCompositePhoneticFontFamily
            extensionsLoaded = true
            _extensionsLoadedFlow.value = true
        }
    }

    /**
     * Deterministically binds the complete 4-layer font fallback chain synchronously into [resolver]
     * (used by headless CLI verification [DesktopTypographyVerificationRunner]).
     */
    fun installInto(resolver: FontFamily.Resolver) {
        installCoreSync(resolver)
        val p1Result = resolveLoadResult(resolver, plangothicP1FontFamily, FontWeight.Normal)
        val p2Result = resolveLoadResult(resolver, plangothicP2FontFamily, FontWeight.Normal)
        bindFullChainLocked(resolver, p1Result, p2Result)
        if (!extensionsLoaded) {
            typography = buildPhonAcqTypography(fullCompositeUiFontFamily)
            activePhoneticFontFamily = fullCompositePhoneticFontFamily
            extensionsLoaded = true
            _extensionsLoadedFlow.value = true
        }
    }

    private fun bindFullChainLocked(
        resolver: FontFamily.Resolver,
        p1Result: FontLoadResult?,
        p2Result: FontLoadResult?
    ) {
        synchronized(chainLock) {
            if (configuredFullResolvers[resolver] == true) return

            val p1Aliases = p1Result?.aliases.orEmpty()
            val p2Aliases = p2Result?.aliases.orEmpty()

            val sarasaResultsByWeight = weightsToBind.associateWith { w ->
                resolveLoadResult(resolver, studioUiFontFamily, w)
            }
            val ipaResultsByWeight = weightsToBind.associateWith { w ->
                resolveLoadResult(resolver, phoneticIpaFontFamily, w)
            }
            val fullUiResultsByWeight = weightsToBind.associateWith { w ->
                resolveLoadResult(resolver, fullCompositeUiFontFamily, w)
            }
            val fullIpaResultsByWeight = weightsToBind.associateWith { w ->
                resolveLoadResult(resolver, fullCompositePhoneticFontFamily, w)
            }

            registerUnifiedAliasesInFontProvider(
                resolver = resolver,
                sarasaRegular = sarasaResultsByWeight[FontWeight.Normal]?.typeface,
                sarasaSemiBold = sarasaResultsByWeight[FontWeight.SemiBold]?.typeface,
                ipaRegular = ipaResultsByWeight[FontWeight.Normal]?.typeface,
                ipaBold = ipaResultsByWeight[FontWeight.Bold]?.typeface,
                plangothicP1 = p1Result?.typeface,
                plangothicP2 = p2Result?.typeface
            )

            patchChainAliasesForFamilies(
                sarasaResultsByWeight = sarasaResultsByWeight,
                ipaResultsByWeight = ipaResultsByWeight,
                p1Aliases = p1Aliases,
                p2Aliases = p2Aliases
            )
            patchChainAliasesForFamilies(
                sarasaResultsByWeight = fullUiResultsByWeight,
                ipaResultsByWeight = fullIpaResultsByWeight,
                p1Aliases = p1Aliases,
                p2Aliases = p2Aliases,
                fallbackSarasaAliases = sarasaResultsByWeight,
                fallbackIpaAliases = ipaResultsByWeight
            )

            configuredFullResolvers[resolver] = true
        }
    }

    private fun patchChainAliasesForFamilies(
        sarasaResultsByWeight: Map<FontWeight, FontLoadResult?>,
        ipaResultsByWeight: Map<FontWeight, FontLoadResult?>,
        p1Aliases: List<String>,
        p2Aliases: List<String>,
        fallbackSarasaAliases: Map<FontWeight, FontLoadResult?> = sarasaResultsByWeight,
        fallbackIpaAliases: Map<FontWeight, FontLoadResult?> = ipaResultsByWeight
    ) {
        for (weight in weightsToBind) {
            val sarasaRes = sarasaResultsByWeight[weight]
            val ipaRes = ipaResultsByWeight[weight]
            val baseSarasaAliases = fallbackSarasaAliases[weight]?.aliases.orEmpty()
            val baseIpaAliases = fallbackIpaAliases[weight]?.aliases.orEmpty()

            if (sarasaRes != null) {
                val mergedUiAliases = buildList {
                    addAll(sarasaRes.aliases)
                    addAll(baseSarasaAliases)
                    addAll(baseIpaAliases)
                    addAll(p1Aliases)
                    addAll(p2Aliases)
                }.distinct()
                setFontLoadResultAliases(sarasaRes, mergedUiAliases)
            }
            if (ipaRes != null) {
                val mergedIpaAliases = buildList {
                    addAll(ipaRes.aliases)
                    addAll(baseIpaAliases)
                    addAll(baseSarasaAliases)
                    addAll(p1Aliases)
                    addAll(p2Aliases)
                }.distinct()
                setFontLoadResultAliases(ipaRes, mergedIpaAliases)
            }
        }
    }

    private fun resolveLoadResult(
        resolver: FontFamily.Resolver,
        family: FontFamily,
        weight: FontWeight
    ): FontLoadResult? {
        return runCatching {
            resolver.resolve(
                fontFamily = family,
                fontWeight = weight,
                fontStyle = FontStyle.Normal,
                fontSynthesis = FontSynthesis.None
            ).value as? FontLoadResult
        }.onFailure {
            warn("Failed to resolve font weight=${weight.weight}", it)
        }.getOrNull()
    }

    private fun setFontLoadResultAliases(target: FontLoadResult, newAliases: List<String>) {
        if (newAliases.isEmpty() || target.aliases == newAliases) return
        runCatching {
            val field = FontLoadResult::class.java.getDeclaredField("aliases")
            field.isAccessible = true
            field.set(target, newAliases)
        }.onFailure {
            warn("Failed to update FontLoadResult.aliases (JDK module/reflection constraint)", it)
        }
    }

    private fun registerUnifiedAliasesInFontProvider(
        resolver: FontFamily.Resolver,
        sarasaRegular: org.jetbrains.skia.Typeface?,
        sarasaSemiBold: org.jetbrains.skia.Typeface?,
        ipaRegular: org.jetbrains.skia.Typeface?,
        ipaBold: org.jetbrains.skia.Typeface?,
        plangothicP1: org.jetbrains.skia.Typeface?,
        plangothicP2: org.jetbrains.skia.Typeface?
    ) {
        runCatching {
            val loaderMethod = resolver.javaClass.methods.firstOrNull {
                it.name.startsWith("getPlatformFontLoader") && it.parameterCount == 0
            } ?: run {
                warn("Could not locate getPlatformFontLoader on ${resolver.javaClass.name}")
                return
            }
            val loader = loaderMethod.invoke(resolver) ?: return
            val fontCacheField = loader.javaClass.getDeclaredField("fontCache").apply { isAccessible = true }
            val fontCache = fontCacheField.get(loader) ?: return
            val providerField = fontCache.javaClass.getDeclaredField("fontProvider").apply { isAccessible = true }
            val provider = providerField.get(fontCache) as? TypefaceFontProviderWithFallback ?: return
            @Suppress("UNCHECKED_CAST")
            val registeredSet = runCatching {
                fontCache.javaClass.getDeclaredField("registered").apply { isAccessible = true }.get(fontCache) as? MutableSet<String>
            }.onFailure {
                warn("Could not inspect FontCache.registered set", it)
            }.getOrNull()

            fun reg(tf: org.jetbrains.skia.Typeface?, alias: String, dedupKey: String) {
                if (tf == null) return
                if (registeredSet != null && !registeredSet.add(dedupKey)) return
                provider.registerTypeface(tf, alias)
            }

            reg(sarasaRegular, UNIFIED_SARASA_ALIAS, "$UNIFIED_SARASA_ALIAS|400")
            reg(sarasaSemiBold, UNIFIED_SARASA_ALIAS, "$UNIFIED_SARASA_ALIAS|600")
            reg(ipaRegular, UNIFIED_IPA_ALIAS, "$UNIFIED_IPA_ALIAS|400")
            reg(ipaBold, UNIFIED_IPA_ALIAS, "$UNIFIED_IPA_ALIAS|700")
            reg(plangothicP1, UNIFIED_PLANGOTHIC_P1_ALIAS, "$UNIFIED_PLANGOTHIC_P1_ALIAS|400")
            reg(plangothicP2, UNIFIED_PLANGOTHIC_P2_ALIAS, "$UNIFIED_PLANGOTHIC_P2_ALIAS|400")
        }.onFailure {
            warn("Failed to register unified font aliases into Skia TypefaceFontProviderWithFallback", it)
        }
    }

    private fun warn(message: String, throwable: Throwable? = null) {
        val detail = throwable?.let { " (${it.javaClass.simpleName}: ${it.message})" }.orEmpty()
        System.err.println("[DesktopTypographyChain] $message$detail")
    }
}

/**
 * Headless build-time verification runner invoked via Gradle (`verifyDesktopTypography`)
 * to prove Skia Paragraph resolution across Sarasa UI SC, IPA/Sinological extensions, and CJK Ext-B..I.
 */
object DesktopTypographyVerificationRunner {
    @JvmStatic
    fun main(args: Array<String>) {
        val resolver = createFontFamilyResolver()
        DesktopTypographyChain.installInto(resolver)

        // 1. Verify weight differentiation on Sarasa UI SC (Regular 400 vs SemiBold 600)
        val normalRes = resolver.resolve(
            fontFamily = DesktopTypographyChain.studioUiFontFamily,
            fontWeight = FontWeight.Normal
        ).value as FontLoadResult
        val mediumRes = resolver.resolve(
            fontFamily = DesktopTypographyChain.studioUiFontFamily,
            fontWeight = FontWeight.Medium
        ).value as FontLoadResult
        val boldRes = resolver.resolve(
            fontFamily = DesktopTypographyChain.studioUiFontFamily,
            fontWeight = FontWeight.Bold
        ).value as FontLoadResult

        val normalWeight = normalRes.typeface?.fontStyle?.weight ?: -1
        val mediumWeight = mediumRes.typeface?.fontStyle?.weight ?: -1
        val semiBoldRes = resolver.resolve(
            fontFamily = DesktopTypographyChain.studioUiFontFamily,
            fontWeight = FontWeight.SemiBold
        ).value as FontLoadResult
        val semiBoldWeight = semiBoldRes.typeface?.fontStyle?.weight ?: -1
        val boldWeight = boldRes.typeface?.fontStyle?.weight ?: -1
        check(normalWeight == 400 && mediumWeight == 400) {
            "Expected Sarasa Normal/Medium typeface weight 400, got normal=$normalWeight, medium=$mediumWeight"
        }
        check(semiBoldWeight == 600 && boldWeight == 600) {
            "Expected Sarasa SemiBold/Bold typeface weight 600, got semiBold=$semiBoldWeight, bold=$boldWeight"
        }
        check(normalRes.aliases.size >= 4) {
            "Expected 4-layer alias chain on studioUiFontFamily, got ${normalRes.aliases}"
        }

        // 2. Verify every target dialect & phonetic test string lays out in Skia with ZERO .notdef glyphs
        // through DesktopTheme's composite Typography & Phonetic FontFamilies.
        val samples = listOf(
            "UI+Dialect+IPA(Normal)" to Pair(
                DesktopTypographyChain.typography.bodyMedium,
                "田野方言字表：普通话、粤语𠮶啲𡃁仔𥄫、闽南𪜶、吴语𠲎、客家𫝛𫠜、Ext-E𬮦、Ext-F𬺰、biáng𰣻、Ext-H𱍐、Ext-I𮯰 [tɕʰɿ˥˩ tʂʅ˧˥ ᴇ p̚ ◌̃ ◌̥ ◌̱]"
            ),
            "UI+Dialect+IPA(Bold)" to Pair(
                DesktopTypographyChain.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                "粗体标题字重校验：更纱黑体 SemiBold 600 · 五度标调 ˥ ˦ ˧ ˨ ˩ · 舌尖元音 ɿ ʅ ʮ ʯ · 方言僻字 𠮶𪜶𫝛𰣻𮯰"
            ),
            "PhoneticChip(IPA-First)" to Pair(
                TextStyle(
                    fontFamily = DesktopTypographyChain.activePhoneticFontFamily,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 14.sp
                ),
                "tɕʰ ȶ ȡ ȵ ɿ ʅ ʮ ʯ ᴇ ◌̃ ◌̥ ◌̱ p̚ t̚ k̚ ˥ ˦ ˧ ˨ ˩ 鼻化音 𠮶 𰣻"
            ),
            "CompositeTypography(CanvasMeasurer)" to Pair(
                DesktopTypographyChain.typography.bodySmall.copy(fontSize = 12.sp, fontWeight = FontWeight.Medium),
                "F1/F2 元音图 Canvas 主题字体：i y ɿ ʅ ʮ ʯ ᴇ u ɤ · 𠮶 𪜶 𫝛 𰣻 𮯰"
            ),
            "CompositeTypography(TextGrid)" to Pair(
                DesktopTypographyChain.typography.bodySmall.copy(fontSize = 12.sp),
                "intervals [1]: xmin = 0.000, text = \"𠮶 [kɔ˧˥] ʅ ◌̃ 𰣻\""
            )
        )

        val density = Density(1f, 1f)
        for ((label, spec) in samples) {
            val (style, text) = spec
            val composeParagraph = Paragraph(
                text = text,
                style = style,
                constraints = Constraints(maxWidth = 2400),
                density = density,
                fontFamilyResolver = resolver
            )
            val skiaParaField = composeParagraph.javaClass.getDeclaredField("paragraphIntrinsics").apply {
                isAccessible = true
            }
            val intrinsics = skiaParaField.get(composeParagraph)
            val paraField = composeParagraph.javaClass.declaredFields.firstOrNull {
                it.type.name == "org.jetbrains.skia.paragraph.Paragraph"
            }?.apply { isAccessible = true }
            val skiaPara = paraField?.get(composeParagraph) as? org.jetbrains.skia.paragraph.Paragraph
                ?: error("Could not inspect underlying Skia Paragraph on ${composeParagraph.javaClass.name} (intrinsics=$intrinsics)")

            val unresolved = skiaPara.unresolvedGlyphsCount
            check(unresolved == 0) {
                "[$label] Skia Paragraph had $unresolved unresolved (.notdef) glyph(s) for text: $text"
            }
            check(composeParagraph.width > 50f && composeParagraph.height > 8f) {
                "[$label] Unexpected zero/tiny paragraph dimensions: ${composeParagraph.width}x${composeParagraph.height}"
            }
        }

        // 3. Directly verify glyph IDs != 0 in each specific bundled typeface for its target Unicode block
        val sarasaTf = normalRes.typeface ?: error("Missing Sarasa Regular Typeface")
        val ipaTf = (resolver.resolve(DesktopTypographyChain.phoneticIpaFontFamily, FontWeight.Normal).value as FontLoadResult).typeface
            ?: error("Missing IPA Sans Typeface")
        val p1Tf = (resolver.resolve(DesktopTypographyChain.plangothicP1FontFamily, FontWeight.Normal).value as FontLoadResult).typeface
            ?: error("Missing Plangothic P1 Typeface")
        val p2Tf = (resolver.resolve(DesktopTypographyChain.plangothicP2FontFamily, FontWeight.Normal).value as FontLoadResult).typeface
            ?: error("Missing Plangothic P2 Typeface")

        for (cp in intArrayOf('普'.code, '通'.code, '话'.code, 0x3400 /* Ext-A 㐀 */)) {
            check(sarasaTf.getUTF32Glyph(cp).toInt() != 0) { "Sarasa missing CJK BMP/Ext-A U+${cp.toString(16)}" }
        }
        for (cp in intArrayOf(0x0255 /* ɕ */, 0x027F /* ɿ */, 0x0285 /* ʅ */, 0x02AE /* ʮ */, 0x1D07 /* ᴇ */, 0x02E5 /* ˥ */, 0x25CC /* ◌ */, 0x0303, 0x0325, 0x0331, 0x031A)) {
            check(ipaTf.getUTF32Glyph(cp).toInt() != 0) { "IPA Sans missing phonetic U+${cp.toString(16)}" }
        }
        for (cp in intArrayOf(
            0x20BB6 /* 𠮶 Ext-B */,
            0x20C8E /* 𠲎 Ext-B */,
            0x2A736 /* 𪜶 Ext-C */,
            0x2B75B /* 𫝛 Ext-D */,
            0x2CBA6 /* 𬮦 Ext-E */,
            0x2CEB0 /* 𬺰 Ext-F */,
            0x2EBF0 /* 𮯰 Ext-I */
        )) {
            check(p1Tf.getUTF32Glyph(cp).toInt() != 0) { "Plangothic P1 (Plane 2) missing Ext-B..F/I U+${cp.toString(16)}" }
        }
        for (cp in intArrayOf(
            0x308FB /* 𰣻 Ext-G (biáng) */,
            0x31350 /* 𱍐 Ext-H */
        )) {
            check(p2Tf.getUTF32Glyph(cp).toInt() != 0) { "Plangothic P2 (Plane 3) missing Ext-G..H U+${cp.toString(16)}" }
        }

        println(
            "[TYPOGRAPHY-VERIFIED] Sarasa UI SC (${sarasaTf.familyName}, weights=$normalWeight/$mediumWeight, glyphs=${sarasaTf.glyphsCount}) + " +
                "IPA Sans (${ipaTf.familyName}, glyphs=${ipaTf.glyphsCount}) + " +
                "Plangothic P1 (${p1Tf.familyName}, Plane 2 Ext-B..F/I, glyphs=${p1Tf.glyphsCount}) + " +
                "Plangothic P2 (${p2Tf.familyName}, Plane 3 Ext-G..H, glyphs=${p2Tf.glyphsCount}) -> 0 unresolved glyphs across all 5 Skia Paragraph suites!"
        )
    }
}
