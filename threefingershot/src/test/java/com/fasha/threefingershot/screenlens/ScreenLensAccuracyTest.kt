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
    fun ocrRepairPreservesSpanishLlWordsAndBulletFilterKeepsZeroComments() {
        val engine = ScreenOcrEngine()
        // Valid Spanish words starting with "ll" must NEVER be corrupted to "M..."
        assertEquals("lluvia y llegar temprano", engine.repairStylizedFontOcrGlyphs("lluvia y llegar temprano"))
        // Known stylized-font M->ll OCR misreads still repair cleanly
        assertEquals("Manage and Monitor", engine.repairStylizedFontOcrGlyphs("llanage and llonitor"))

        // "0", "o", "O" must NOT be treated as bullet symbols (e.g. "0 comments")
        assertFalse(engine.isStandaloneBulletElement("0", "comments"))
        assertFalse(engine.isStandaloneBulletElement("o", "clock"))
        assertFalse(engine.isStandaloneBulletElement("O", "Reilly"))
        // Real bullet symbols are still recognized
        assertTrue(engine.isStandaloneBulletElement("•", "Item"))
        assertTrue(engine.isStandaloneBulletElement("▪", "Item"))
        assertTrue(engine.isStandaloneBulletElement("✓", "Done"))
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

        // 8. Stylized font "mg app" -> "my app" and "Copg" -> "Copy" while keeping "500 mg tablet" untouched
        assertEquals("my app", engine.repairStylizedFontOcrGlyphs("mg app"))
        assertEquals("Copy", engine.repairStylizedFontOcrGlyphs("Copg"))
        assertEquals("500 mg tablet", engine.repairStylizedFontOcrGlyphs("500 mg tablet"))
    }
}
