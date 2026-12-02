package com.fasha.threefingershot.screenlens

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreenLensAccuracyTest {

    @Test
    fun ocrRepairProtectsBergSurnamesAndRealWordsWhileFixingTrueOcrErrors() {
        val engine = ScreenOcrEngine()
        // Real surnames & English words must NEVER be mangled by y->g rules
        assertEquals("Mark Zuckerberg and Steven Spielberg", engine.repairStylizedFontOcrGlyphs("Mark Zuckerberg and Steven Spielberg"))
        assertEquals("A stag wagging its tail", engine.repairStylizedFontOcrGlyphs("A stag wagging its tail"))
        assertEquals("Goldberg in Salzburg", engine.repairStylizedFontOcrGlyphs("Goldberg in Salzburg"))

        // True stylized-font OCR misreads still get repaired accurately
        assertEquals("Salary: $2,000 monthly", engine.repairStylizedFontOcrGlyphs("Salarg: $2,000 monthlg"))
        assertEquals("Monitor ability and safety", engine.repairStylizedFontOcrGlyphs("llonitor abilitg and safetg"))
    }

    @Test
    fun ocrTranslatableFilterRejectsArabicAsLatinGibberishAndKeepsRealWords() {
        val engine = ScreenOcrEngine()
        // Latin OCR garbage when misreading Arabic script in images
        for (noise in listOf("jtsl", "lsl", "oJl", "aJl", "wl", "sl", "kjl")) {
            assertFalse("Expected OCR gibberish '$noise' rejected", engine.isTranslatableText(noise))
        }
        // Legitimate English labels, words, and abbreviations still pass
        for (valid in listOf("Settings", "Hello world", "Open", "SMS", "VPN", "PDF", "iOS", "iPad", "By", "Gym", "Try")) {
            assertTrue("Expected valid text '$valid' kept", engine.isTranslatableText(valid))
        }
        // Already Arabic text is skipped
        assertFalse(engine.isTranslatableText("مرحباً بك في التطبيق"))
    }

    @Test
    fun translationEngineDetectsPureEnglishVsAccentedForeignLanguages() {
        assertEquals(
            "en",
            ScreenTranslationEngine.detectOptimalSourceLang(listOf("Settings", "Privacy and Security"))
        )
        assertEquals(
            "auto",
            ScreenTranslationEngine.detectOptimalSourceLang(listOf("Paramètres", "Sécurité et confidentialité"))
        )
        assertEquals(
            "auto",
            ScreenTranslationEngine.detectOptimalSourceLang(listOf("Welcome to München", "Settings"))
        )
        assertEquals(
            "auto",
            ScreenTranslationEngine.detectOptimalSourceLang(listOf("Hola España", "Configuración"))
        )
    }

    @Test
    fun translationEngineNormalizesTimestampsPolishesArabicAndRejectsUntranslatedSentences() {
        assertEquals("Seen 30 minutes ago", ScreenTranslationEngine.normalizeBeforeTranslate("Seen 30m ago"))
        assertEquals("2 hours ago", ScreenTranslationEngine.normalizeBeforeTranslate("2h ago"))
        assertEquals("مرحباً، كيف حالك؟", ScreenTranslationEngine.polishArabicTranslation("مرحباً , كيف حالك ?"))

        // Untranslated full Latin sentence must be rejected so it triggers sl=auto retry and never poisons cache
        assertFalse(
            ScreenTranslationEngine.isValidTranslation(
                "Bonjour comment allez vous aujourd hui",
                "Bonjour comment allez vous aujourd hui"
            )
        )
        assertTrue(
            ScreenTranslationEngine.isValidTranslation(
                "Hello how are you today",
                "مرحباً كيف حالك اليوم"
            )
        )
        // Short proper nouns/acronyms may legitimately stay short
        assertTrue(ScreenTranslationEngine.isValidTranslation("WhatsApp", "WhatsApp"))
    }

    @Test
    fun clearEnglishPhraseDetector_protectsEnglishInsideMixedCardsWhileRejectingArabicNoise() {
        val engine = ScreenOcrEngine()
        assertTrue(engine.hasMultipleClearEnglishWords("Limited Time Offer - Free Shipping"))
        assertTrue(engine.hasMultipleClearEnglishWords("Key Responsibilities: Manage daily operations"))
        assertFalse(engine.hasMultipleClearEnglishWords("jtsl oJl"))
        assertFalse(engine.hasMultipleClearEnglishWords("OK"))
    }

    @Test
    fun opticalFontCalibrationPunctuationPreservationAndMixedArabicProtectionWork() {
        val engine = ScreenOcrEngine()

        // 1. 720x1576 @ 280dpi (1.75x) & FHD exact font calibration:
        //    14sp text = 24.5px -> ML Kit box ~29px, actual pixel ink height ~21.8px (with descenders) or ~17.4px (caps only)
        val exactFromDescenderInk = engine.estimateOpticalFontSizePx(
            rawLineHeightPx = 29f,
            sampleText = "Display Settings",
            measuredInkHeightPx = 21.8f
        )
        val exactFromCapsInk = engine.estimateOpticalFontSizePx(
            rawLineHeightPx = 28f,
            sampleText = "SETTINGS",
            measuredInkHeightPx = 17.4f
        )
        val fallbackBoxOnly = engine.estimateOpticalFontSizePx(
            rawLineHeightPx = 29f,
            sampleText = "Display Settings"
        )
        assertTrue("Expected ~24.5px (14sp) on 720p, never inflated >27px: $exactFromDescenderInk", exactFromDescenderInk in 23.0f..26.0f)
        assertTrue("Expected ~24.5px (14sp) for caps-only on 720p: $exactFromCapsInk", exactFromCapsInk in 23.0f..26.0f)
        assertTrue("Expected ~24.4px from raw ML Kit box without inflation: $fallbackBoxOnly", fallbackBoxOnly in 23.0f..26.0f)

        // 2. Trailing punctuation preservation (`:`, `?`, `!`, `...`)
        assertEquals("الإعدادات:", ScreenTranslationEngine.restoreTrailingPunctuation("Settings:", "الإعدادات"))
        assertEquals("هل تريد الحفظ؟", ScreenTranslationEngine.restoreTrailingPunctuation("Save changes?", "هل تريد الحفظ"))
        assertEquals("نجاح!", ScreenTranslationEngine.restoreTrailingPunctuation("Success!", "نجاح"))
        assertEquals("جاري التحميل…", ScreenTranslationEngine.restoreTrailingPunctuation("Loading...", "جاري التحميل"))

        // 3. Mixed Arabic + Latin Accessibility node protects existing Arabic on the same line
        //    while still allowing isolated pure-English paragraph inside a tall bilingual post card
        assertTrue(
            engine.shouldSkipArabicOrMixedHint(
                blockArea = 20_000L,
                hintArea = 22_000L,
                interArea = 19_000L,
                hintText = "تحميل Windows 11 Pro مجانا",
                hasClearEnglishPhrase = true
            )
        )
        assertFalse(
            engine.shouldSkipArabicOrMixedHint(
                blockArea = 20_000L,
                hintArea = 90_000L,
                interArea = 20_000L,
                hintText = "بوست عربي\nLimited Time Offer - Free Shipping",
                hasClearEnglishPhrase = true
            )
        )

        // 4. Arabic-as-Latin OCR gibberish detector splits ALL calligraphy hallucinations (even vowel-bearing!)
        //    off mixed lines while keeping 100% of real English words & camelCase brands
        for (arHallucination in listOf(
            "jtsl", "oJl", "aJl", "oJall", "aJall", "uall", "sall", "alall",
            "Jlasil", "Lils", "cill", "dlJl", "Jli", "alll", "loli"
        )) {
            assertTrue("Expected Arabic hallucination '$arHallucination' flagged", engine.isLikelyArabicAsLatinOcrNoiseToken(arHallucination))
        }
        for (realWord in listOf(
            "Settings", "PDF", "Call", "All", "Will", "Skill", "Full", "Scroll",
            "Online", "File", "Time", "Offer", "Special", "YouTube", "WhatsApp", "iPhone", "PayPal", "InstaPay"
        )) {
            assertFalse("Expected real word '$realWord' NOT flagged", engine.isLikelyArabicAsLatinOcrNoiseToken(realWord))
        }

        // Full Arabic sentence misread as vowel-containing Latin tokens must NEVER be considered translatable English
        assertFalse(engine.isTranslatableText("bais lia Jlasil alall Lils oJall"))
        assertFalse(engine.hasMultipleClearEnglishWords("bais lia Jlasil alall Lils oJall"))

        // 5. Accessibility repair strips adjacent Arabic words so existing Arabic is NEVER duplicated into English blocks
        assertEquals("John Smith", engine.stripArabicTokensForLatinRepair("من: John Smith"))
        assertEquals("Limited Offer", engine.stripArabicTokensForLatinRepair("السعر النهائي: Limited Offer اليوم"))

        // 6. Mixed-Hint Ground-Truth Validator: rejects ANY ML Kit hallucination (even real English words like "call"/"oil"/"to"!)
        //    over Arabic words when they do NOT appear in the overlapping Accessibility node's genuine Latin words!
        val allowedInMixedNode = setOf("english", "grammar")
        assertTrue(engine.isOcrTokenGroundedInMixedHint("English", allowedInMixedNode))
        assertTrue(engine.isOcrTokenGroundedInMixedHint("Grammar:", allowedInMixedNode))
        assertFalse(engine.isOcrTokenGroundedInMixedHint("jao", allowedInMixedNode))
        assertFalse(engine.isOcrTokenGroundedInMixedHint("call", allowedInMixedNode))
        assertFalse(engine.isOcrTokenGroundedInMixedHint("oil", allowedInMixedNode))
        assertFalse(engine.isOcrTokenGroundedInMixedHint("äbjb", allowedInMixedNode))

        // Accented Latin hallucinations at low OCR confidence (from Arabic dots ت/ة/ق/ش) are flagged immediately
        assertTrue(engine.isLikelyArabicAsLatinOcrNoiseToken("äbjb", 0.55f))
        assertTrue(engine.isLikelyArabicAsLatinOcrNoiseToken("öJä", 0.62f))

        // 7. Mixed Arabic + Latin run splitter preserves exact Arabic spans untouched
        val runs = ScreenTranslationEngine.splitMixedArabicAndLatinRuns("سعر الموبايل iPhone 15 ممتاز")
        assertTrue(runs.any { it.second && it.first.contains("سعر الموبايل") })
        assertTrue(runs.any { !it.second && it.first.contains("iPhone") })
        assertTrue(runs.any { it.second && it.first.contains("ممتاز") })
    }

    @Test
    fun shortEnglishUiWordsNeverEchoUntranslatedAndFontTiersStayUniform() {
        val engine = ScreenOcrEngine()

        // Short English UI buttons/labels must be rejected when echoed back untranslated,
        // while proper brands and short acronyms remain allowed
        for (untranslated in listOf("Settings", "Home", "More", "Save", "Cancel", "Back", "Open", "OK", "SAVE", "NEXT")) {
            assertFalse(
                "Expected unchanged English '$untranslated' to be rejected by isValidTranslation",
                ScreenTranslationEngine.isValidTranslation(untranslated, untranslated)
            )
        }
        for (translatable in listOf("Settings", "Home", "More", "Save", "Cancel", "Back", "Open", "OK")) {
            assertTrue("Expected '$translatable' considered translatable", engine.isTranslatableText(translatable))
        }
        assertTrue(ScreenTranslationEngine.isValidTranslation("WhatsApp", "WhatsApp"))
        assertTrue(ScreenTranslationEngine.isValidTranslation("InstaPay", "InstaPay"))
        assertTrue(ScreenTranslationEngine.isValidTranslation("USB", "USB"))
        assertTrue(ScreenTranslationEngine.hasPartialUntranslatedEnglish("Privacy Settings", "Privacy إعدادات"))
        assertFalse(ScreenTranslationEngine.hasPartialUntranslatedEnglish("WhatsApp Settings", "إعدادات WhatsApp"))

        // Short pure-ASCII English lists must detect "en" directly rather than "auto"
        assertEquals("en", ScreenTranslationEngine.detectOptimalSourceLang(listOf("Home", "Save")))

        // Compound/PascalCase English tokens must NOT be misclassified as Arabic OCR noise,
        // while real Arabic hallucinations keep getting blocked
        for (compoundWord in listOf("SmartCaller", "QuickStep", "Firewall", "Treadmill", "Football", "Waterfall")) {
            assertFalse("Expected valid English '$compoundWord' kept", engine.isLikelyArabicAsLatinOcrNoiseToken(compoundWord))
        }
        for (noise in listOf("oJl", "aJl", "oJall", "Jlasil", "Lils", "dlJl", "alll", "loli")) {
            assertTrue("Expected hallucination '$noise' rejected", engine.isLikelyArabicAsLatinOcrNoiseToken(noise))
        }

        // Same typography tier (e.g. body rows varying in ascenders/descenders) snaps cleanly to one size
        // while distinct headings and captions keep their hierarchy
        val clustered = engine.clusterFontSizeTiers(listOf(23.5f, 25.0f, 36.0f, 24.1f, 16.5f))
        assertEquals(clustered[0], clustered[1], 0.01f)
        assertEquals(clustered[1], clustered[3], 0.01f)
        assertTrue("Heading must stay larger than body tier", clustered[2] > clustered[0] + 6f)
        assertTrue("Caption must stay smaller than body tier", clustered[4] < clustered[0] - 4f)

        // Stylized-font WhatsApp edge cases (punctuation-glued words, low-conf everyday English words, timestamps)
        assertFalse("general.But must NOT be classified as Arabic noise", engine.isLikelyArabicAsLatinOcrNoiseToken("general.But", 0.50f))
        assertFalse("Many at low stylized-font confidence must NOT be rejected", engine.isLikelyArabicAsLatinOcrNoiseToken("Many", 0.45f))
        assertFalse("is at low stylized-font confidence must NOT be rejected", engine.isLikelyArabicAsLatinOcrNoiseToken("is", 0.45f))
        assertFalse("myself, at low stylized-font confidence must NOT be rejected", engine.isLikelyArabicAsLatinOcrNoiseToken("myself,", 0.45f))
        assertEquals(
            "in general. But keep in mind, gymnastics is very, very strong and many things",
            engine.repairStylizedFontOcrGlyphs("in general.But keep in mind, ggmnastics is very, verg strong and mang things")
        )
        assertEquals(
            "there is no way I mean, gymnastics",
            engine.repairStylizedFontOcrGlyphs("there is no wagl mean, ggmnastics")
        )
        assertFalse("Chat timestamp 8:39 PM must stay protected, never translated", engine.isTranslatableText("8:39 PM"))
        assertFalse("Chat timestamp 3:00 PM must stay protected, never translated", engine.isTranslatableText("3:00 PM"))
        assertFalse("Unit 250 MB must stay protected", engine.isTranslatableText("250 MB"))

        // Descenderless / x-height-only lines ("success.", "an international Taekwondo coach and") must normalize
        // close to full ascender+descender lines so paragraphs never shatter or shrink to micro-text
        val fullLineNorm = engine.normalizedLineBoxHeightPx(36, "I came here from Iran myself, and I am")
        val noDescLineNorm = engine.normalizedLineBoxHeightPx(27, "an international Taekwondo coach and")
        val xHeightLineNorm = engine.normalizedLineBoxHeightPx(22, "success.")
        assertTrue(
            "No-descender line should stay within 28% of full line ($noDescLineNorm vs $fullLineNorm)",
            kotlin.math.abs(noDescLineNorm - fullLineNorm) <= kotlin.math.min(noDescLineNorm, fullLineNorm) * 0.28f
        )
        assertTrue(
            "X-height-only line 'success.' should stay within 28% of full line ($xHeightLineNorm vs $fullLineNorm)",
            kotlin.math.abs(xHeightLineNorm - fullLineNorm) <= kotlin.math.min(xHeightLineNorm, fullLineNorm) * 0.28f
        )
    }
}
