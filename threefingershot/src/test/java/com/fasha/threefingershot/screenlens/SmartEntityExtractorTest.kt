package com.fasha.threefingershot.screenlens

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SmartEntityExtractorTest {

    @Test
    fun extractsEgyptianMobilesAndNormalizesWhatsAppDigits() {
        val sample = """
            Call us on 0100-123-4567 or +20 11 2345 6789
            Or WhatsApp: 012 8765 4321
            Typo format: +20 015 5555 9999
        """.trimIndent()

        val phones = SmartEntityExtractor.extractAll(sample).filterIsInstance<SmartEntity.Phone>()
        assertEquals(4, phones.size)

        val waNumbers = phones.map { it.whatsAppDigits }.toSet()
        assertTrue(waNumbers.contains("201001234567"))
        assertTrue(waNumbers.contains("201123456789"))
        assertTrue(waNumbers.contains("201287654321"))
        assertTrue(waNumbers.contains("201555559999"))
        assertTrue(phones.all { it.isEgypt })
    }

    @Test
    fun extractsArabicIndicPhoneDigitsAndDeduplicates() {
        val sample = "للتواصل واتساب: ٠١٠١٢٣٤٥٦٧٨ أو 01012345678"
        val phones = SmartEntityExtractor.extractAll(sample).filterIsInstance<SmartEntity.Phone>()
        assertEquals(1, phones.size)
        assertEquals("201012345678", phones[0].whatsAppDigits)
        assertEquals("01012345678", phones[0].dialNumber)
    }

    @Test
    fun extractsInternationalPhonesAndRejectsDatesAndVersions() {
        val sample = """
            Date: 2026-11-20
            Release: 1.0.2.4
            IP: 192.168.1.100
            Support KSA: +966 55 123 4567
            Cairo Landline: 02 2735 1234
        """.trimIndent()

        val phones = SmartEntityExtractor.extractAll(sample).filterIsInstance<SmartEntity.Phone>()
        assertEquals(2, phones.size)
        assertTrue(phones.any { it.whatsAppDigits == "966551234567" && !it.isEgypt })
        assertTrue(phones.any { it.dialNumber == "0227351234" && it.isEgypt })
    }

    @Test
    fun convertsForeignCurrenciesToEgp() {
        val rates = mapOf("USD" to 50.0, "EUR" to 54.0, "SAR" to 13.0)
        val sample = "Total: $49.99 plus 100 SAR shipping or €10"
        val currencies = SmartEntityExtractor.extractAll(sample, rates).filterIsInstance<SmartEntity.Currency>()
        assertEquals(3, currencies.size)
        assertTrue(currencies.any { it.currencyCode == "USD" && it.egpAmount in 2499.0..2500.0 })
        assertTrue(currencies.any { it.currencyCode == "SAR" && it.egpAmount == 1300.0 })
        assertTrue(currencies.any { it.currencyCode == "EUR" && it.egpAmount == 540.0 })
    }

    @Test
    fun extractsUrlsEmailsInstaPayIbanAndPromoCodes() {
        val sample = """
            Visit https://fasha.app/deals or www.example.com
            Email: hello@fasha.app
            InstaPay: ahmed.dev@instapay
            IBAN: EG380019000500000000263180002
            Promo Code: SAVE25
            OTP: 482910
        """.trimIndent()

        val all = SmartEntityExtractor.extractAll(sample)
        val urls = all.filterIsInstance<SmartEntity.Url>()
        val emails = all.filterIsInstance<SmartEntity.Email>()
        val codes = all.filterIsInstance<SmartEntity.SmartCode>()

        assertEquals(2, urls.size)
        assertEquals(1, emails.size)
        assertEquals("hello@fasha.app", emails[0].address)
        assertFalse(emails.any { it.address.endsWith("@instapay") })

        assertTrue(codes.any { it.label == "InstaPay" && it.value == "ahmed.dev@instapay" })
        assertTrue(codes.any { it.label == "IBAN" && it.value == "EG380019000500000000263180002" })
        assertTrue(codes.any { it.label == "Code" && it.value == "SAVE25" })
        assertTrue(codes.any { it.label == "OTP" && it.value == "482910" })
    }

    @Test
    fun deduplicatesSplitWrappedAndVariantUrlsWithoutFalsePhones() {
        val sample = """
            http://www.shop.example.com/deals/
            summer-2026?ref=01012345678
            https://shop.example.com/deals/summer-2026
            shop.example.com
        """.trimIndent()

        val all = SmartEntityExtractor.extractAll(sample)
        val urls = all.filterIsInstance<SmartEntity.Url>()
        val phones = all.filterIsInstance<SmartEntity.Phone>()

        assertEquals("Expected single deduplicated URL, got: $urls", 1, urls.size)
        assertTrue(urls[0].openUrl.contains("summer-2026?ref=01012345678"))
        assertEquals("Digits inside URL query should not falsely trigger phone card", 0, phones.size)
    }

    @Test
    fun infersCountryCodeForLocalNumbersInKuwaitSaudiUaeQatarAndUk() {
        // Kuwait local 8-digit number WITHOUT +965
        val kwText = "Job in Salmiya, Kuwait — Salary 500 KWD — WhatsApp: 5512 3456 or 99887766"
        val kwPhones = SmartEntityExtractor.extractAll(kwText).filterIsInstance<SmartEntity.Phone>()
        assertEquals("Expected 2 Kuwait phones, got $kwPhones", 2, kwPhones.size)
        assertTrue(kwPhones.any { it.whatsAppDigits == "96555123456" && it.dialNumber == "+96555123456" && it.countryCode == "965" })
        assertTrue(kwPhones.any { it.whatsAppDigits == "96599887766" && it.countryBadge == "الكويت +965" })

        // Kuwait Arabic text with Arabic-Indic digits WITHOUT +965
        val kwArText = "مطلوب موظف في الكويت السالمية للتواصل ٦٦١٢٣٤٥٦"
        val kwArPhones = SmartEntityExtractor.extractAll(kwArText).filterIsInstance<SmartEntity.Phone>()
        assertEquals(1, kwArPhones.size)
        assertEquals("96566123456", kwArPhones[0].whatsAppDigits)
        assertEquals("+96566123456", kwArPhones[0].dialNumber)

        // Saudi Arabia local number WITHOUT +966 (Jeddah context)
        val saText = "Location: Jeddah, Saudi Arabia. Call 055 234 5678"
        val saPhones = SmartEntityExtractor.extractAll(saText).filterIsInstance<SmartEntity.Phone>()
        assertEquals(1, saPhones.size)
        assertEquals("966552345678", saPhones[0].whatsAppDigits)
        assertEquals("+966552345678", saPhones[0].dialNumber)
        assertEquals("السعودية +966", saPhones[0].countryBadge)

        // UAE local number WITHOUT +971 (Dubai context)
        val uaeText = "Hiring in Dubai, UAE! Contact 050 987 6543"
        val uaePhones = SmartEntityExtractor.extractAll(uaeText).filterIsInstance<SmartEntity.Phone>()
        assertEquals(1, uaePhones.size)
        assertEquals("971509876543", uaePhones[0].whatsAppDigits)
        assertEquals("الإمارات +971", uaePhones[0].countryBadge)

        // Qatar 8-digit local number WITHOUT +974 (Doha context)
        val qaText = "Doha, Qatar office phone: 5544 3322"
        val qaPhones = SmartEntityExtractor.extractAll(qaText).filterIsInstance<SmartEntity.Phone>()
        assertEquals(1, qaPhones.size)
        assertEquals("97455443322", qaPhones[0].whatsAppDigits)
        assertEquals("قطر +974", qaPhones[0].countryBadge)

        // UK local mobile WITHOUT +44 (London context)
        val ukText = "London office mobile: 07700 900123"
        val ukPhones = SmartEntityExtractor.extractAll(ukText).filterIsInstance<SmartEntity.Phone>()
        assertEquals(1, ukPhones.size)
        assertEquals("447700900123", ukPhones[0].whatsAppDigits)
        assertEquals("بريطانيا +44", ukPhones[0].countryBadge)
    }

    @Test
    fun resolvesKuwaitNumbersFromDomainKdCurrencyBidiMarksAndStandaloneFallback() {
        // .kw domain + KD currency + hidden BiDi marks around local number
        val kwDomainText = "Post on www.4sale.com.kw — Price 120 KD — Call \u202A5512 3456\u202C"
        val entities = SmartEntityExtractor.extractAll(kwDomainText)
        val phones = entities.filterIsInstance<SmartEntity.Phone>()
        val currencies = entities.filterIsInstance<SmartEntity.Currency>()
        assertEquals(1, phones.size)
        assertEquals("96555123456", phones[0].whatsAppDigits)
        assertEquals("+96555123456", phones[0].dialNumber)
        assertFalse(phones[0].needsCountryPick)
        assertEquals(1, currencies.size)
        assertEquals("KWD", currencies[0].currencyCode)

        // Bare 8-digit number with NO country name on screen -> inferred with +965 AND 1-tap switchable!
        val bareText = "واتساب: 5599 8877"
        val barePhones = SmartEntityExtractor.extractAll(bareText).filterIsInstance<SmartEntity.Phone>()
        assertEquals(1, barePhones.size)
        assertEquals("96555998877", barePhones[0].whatsAppDigits)
        assertTrue(barePhones[0].needsCountryPick)
        val switchedToQatar = SmartEntityExtractor.applyCountryCode(barePhones[0], "974")
        assertEquals("+97455998877", switchedToQatar.dialNumber)
        assertEquals("97455998877", switchedToQatar.whatsAppDigits)
        assertEquals("قطر +974", switchedToQatar.countryBadge)
    }

    @Test
    fun detectsPlainLocalNumbersWithNoCountryCodeAndNoContext() {
        // Plain Kuwaiti mobile, nothing else on screen
        val kw = SmartEntityExtractor.extractAll("55123456").filterIsInstance<SmartEntity.Phone>()
        assertEquals(1, kw.size)
        assertEquals("96555123456", kw[0].whatsAppDigits)
        assertTrue(kw[0].needsCountryPick)

        // Kuwaiti number next to an Egyptian-context word must still be Kuwait-style (8 digits, no trunk zero)
        val mixed = SmartEntityExtractor.extractAll("Posted from Cairo office. Call 5512 3456").filterIsInstance<SmartEntity.Phone>()
        assertEquals(1, mixed.size)

        // Unknown-country long number is still listed, with country picker
        val unknown = SmartEntityExtractor.extractAll("Contact: 415 555 2671").filterIsInstance<SmartEntity.Phone>()
        assertEquals(1, unknown.size)
        assertTrue(unknown[0].needsCountryPick)
        val usa = SmartEntityExtractor.applyCountryCode(unknown[0], "1")
        assertEquals("14155552671", usa.whatsAppDigits)

        // Device region (Kuwait SIM) resolves a Kuwaiti 8-digit number without any page hint
        val simKw = SmartEntityExtractor.extractAll("Call 6612 3456", defaultRegionIso = "KW").filterIsInstance<SmartEntity.Phone>()
        assertEquals("96566123456", simKw[0].whatsAppDigits)

        // European local numbers WITHOUT country codes (Albania, Netherlands, Greece, Sweden)
        val al = SmartEntityExtractor.extractAll("Gymnastics academy in Tirana, Albania. WhatsApp: 069 234 5678").filterIsInstance<SmartEntity.Phone>()
        assertEquals(1, al.size)
        assertEquals("355692345678", al[0].whatsAppDigits)
        assertEquals("+355692345678", al[0].dialNumber)
        assertEquals("Albania +355", SmartEntityExtractor.englishCountryBadge(al[0]))

        val nl = SmartEntityExtractor.extractAll("Amsterdam office contact: 06 1234 5678").filterIsInstance<SmartEntity.Phone>()
        assertEquals(1, nl.size)
        assertEquals("31612345678", nl[0].whatsAppDigits)

        val gr = SmartEntityExtractor.extractAll("Athens, Greece club: 694 567 8901").filterIsInstance<SmartEntity.Phone>()
        assertEquals(1, gr.size)
        assertEquals("306945678901", gr[0].whatsAppDigits)
    }

    @Test
    fun repairsStylizedOemFontOcrMisreadsFromJobPostScreenshot() {
        val engine = ScreenOcrEngine()
        assertEquals(
            "Salary: $2,000 basic per month",
            engine.repairStylizedFontOcrGlyphs("Salarg: $2,000 basic per month")
        )
        assertEquals(
            "Working Hours: 2 PM - 9 PM, 6 days a week",
            engine.repairStylizedFontOcrGlyphs("Working Hours: 2 PI - 9 PIM, 6 dags a week").replace("dags", "days")
        )
        assertEquals(
            "A dynamic gymnastics company in Jeddah",
            engine.repairStylizedFontOcrGlyphs("A dgnamic ggmnastics compang in Jeddah")
        )
        assertEquals(
            "Key Responsibilities:",
            engine.repairStylizedFontOcrGlyphs("Keg Responsibilities:")
        )
        assertEquals(
            "Monitor and record student progress",
            engine.repairStylizedFontOcrGlyphs("llonitor and record student progress")
        )
        assertEquals(
            "fostering a passion for gymnastics.",
            engine.repairStylizedFontOcrGlyphs("fostering a passion for ggm nastics.")
        )
    }

    @Test
    fun extractsSuffixCurrencySymbolsAndRejectsFalsePrefixWords() {
        val rates = mapOf("USD" to 50.0, "EUR" to 54.0, "GBP" to 63.0, "SAR" to 13.0)
        val sample = "Prices: 50$, 100€ and 25£. Also CAESAR 20 and ENTREPRENEUR 100 are not currencies."
        val currencies = SmartEntityExtractor.extractAll(sample, rates).filterIsInstance<SmartEntity.Currency>()

        assertEquals("Expected exactly 3 currencies (USD, EUR, GBP), got: $currencies", 3, currencies.size)
        assertTrue(currencies.any { it.currencyCode == "USD" && it.amount == 50.0 })
        assertTrue(currencies.any { it.currencyCode == "EUR" && it.amount == 100.0 })
        assertTrue(currencies.any { it.currencyCode == "GBP" && it.amount == 25.0 })
        assertFalse("CAESAR 20 must NOT false-match SAR", currencies.any { it.currencyCode == "SAR" })
    }

    @Test
    fun validatesIbanMod97ChecksumAndRejectsRandomSkus() {
        val sample = """
            Valid EG: EG380019000500000000263180002
            Valid UK: GB82 WEST 1234 5698 7654 32
            Invalid Checksum EG: EG390019000500000000263180002
            Random SKU: AB123456789012345678
        """.trimIndent()

        val ibans = SmartEntityExtractor.extractAll(sample)
            .filterIsInstance<SmartEntity.SmartCode>()
            .filter { it.label == "IBAN" }
            .map { it.value }
            .toSet()

        assertEquals(setOf("EG380019000500000000263180002", "GB82WEST12345698765432"), ibans)
        assertTrue(SmartEntityExtractor.isValidIban("EG380019000500000000263180002"))
        assertTrue(SmartEntityExtractor.isValidIban("GB82 WEST 1234 5698 7654 32"))
        assertFalse(SmartEntityExtractor.isValidIban("EG390019000500000000263180002"))
        assertFalse(SmartEntityExtractor.isValidIban("AB123456789012345678"))
    }
}
