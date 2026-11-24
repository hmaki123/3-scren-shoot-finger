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
}
