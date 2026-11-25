package com.fasha.threefingershot.screenlens

import java.text.NumberFormat
import java.util.Locale
import kotlin.math.roundToLong

sealed class SmartEntity {
    abstract val copyValue: String

    data class Phone(
        val displayNumber: String,
        val dialNumber: String,
        val whatsAppDigits: String,
        val isEgypt: Boolean,
        val countryCode: String = if (isEgypt) "20" else "",
        val countryBadge: String = if (isEgypt) "مصر +20" else "دولي",
        val nationalDigits: String = "",
        val needsCountryPick: Boolean = false
    ) : SmartEntity() {
        override val copyValue: String = dialNumber
    }

    data class Currency(
        val originalText: String,
        val amount: Double,
        val currencyCode: String,
        val egpAmount: Double,
        val formattedEgp: String
    ) : SmartEntity() {
        override val copyValue: String = formattedEgp
    }

    data class Url(
        val displayUrl: String,
        val openUrl: String
    ) : SmartEntity() {
        override val copyValue: String = openUrl
    }

    data class Email(
        val address: String
    ) : SmartEntity() {
        override val copyValue: String = address
    }

    data class SmartCode(
        val label: String,
        val value: String
    ) : SmartEntity() {
        override val copyValue: String = value
    }
}

/**
 * Pure-Kotlin high-precision entity extractor with Worldwide Context-Aware Country Code Resolution:
 * - Automatically detects the country from page context (country names, cities, currencies, or explicit +code in English & Arabic)
 * - Converts local phone numbers WITHOUT country codes (e.g. Kuwait 55123456 -> +965 5512 3456,
 *   Saudi 0551234567 -> +966 55 123 4567, UAE 0501234567 -> +971 50 123 4567, Qatar, Bahrain, Oman,
 *   Jordan, Iraq, Lebanon, Egypt, UK, USA, Turkey, Europe...) into complete dial & direct WhatsApp numbers!
 * - Also extracts currencies -> EGP, deduplicated wrapped URLs, emails, IBAN, InstaPay IPA, and OTP/promo codes.
 */
object SmartEntityExtractor {

    val DEFAULT_RATES_TO_EGP: Map<String, Double> = mapOf(
        "USD" to 49.50,
        "EUR" to 53.50,
        "GBP" to 63.00,
        "SAR" to 13.20,
        "AED" to 13.48,
        "KWD" to 161.00,
        "QAR" to 13.60,
        "BHD" to 131.00,
        "OMR" to 128.50,
        "JOD" to 69.80
    )

    data class CountryChoice(
        val dialCode: String,
        val nameAr: String,
        val nameEn: String
    )

    private data class CountryPhoneProfile(
        val dialCode: String,
        val nameAr: String,
        val ccTlds: List<String>,
        val nationalLengths: Set<Int>,
        val validNationalPrefixes: List<String>,
        val hasTrunkZero: Boolean,
        val enKeywords: List<String>,
        val arKeywords: List<String>
    )

    private val COUNTRY_PROFILES: List<CountryPhoneProfile> = listOf(
        CountryPhoneProfile(
            dialCode = "965", nameAr = "الكويت", ccTlds = listOf("kw"),
            nationalLengths = setOf(8),
            validNationalPrefixes = listOf("2", "5", "6", "9"),
            hasTrunkZero = false,
            enKeywords = listOf("kuwait", "kuwaiti", "kuwait city", "q8", "salmiya", "hawalli", "hawally", "farwaniya", "ahmadi", "jahra", "fahaheel", "mangaf", "mahboula", "shuwaikh", "jabriya", "mishref", "khaitan", "fintas", "kwd", "kd"),
            arKeywords = listOf("الكويت", "كويت", "كويتي", "كويتية", "السالمية", "حولي", "الفروانية", "الأحمدي", "الاحمدي", "الجهراء", "الفحيحيل", "المنقف", "الشويخ", "الجابرية", "مشرف", "خيطان", "الفنطاس", "المهبولة", "صباح السالم", "دينار كويتي", "د.ك")
        ),
        CountryPhoneProfile(
            dialCode = "966", nameAr = "السعودية", ccTlds = listOf("sa"),
            nationalLengths = setOf(9),
            validNationalPrefixes = listOf("5", "11", "12", "13", "14", "16", "17"),
            hasTrunkZero = true,
            enKeywords = listOf("saudi", "ksa", "riyadh", "jeddah", "dammam", "khobar", "makkah", "mecca", "madinah", "medina", "abha", "tabuk", "taif", "jubail", "qassim", "yanbu", "sar"),
            arKeywords = listOf("السعودية", "سعودي", "سعودية", "الرياض", "جدة", "الدمام", "الخبر", "مكة", "المدينة", "الطائف", "أبها", "تبوك", "القصيم", "الجبيل", "ريال سعودي", "ر.س")
        ),
        CountryPhoneProfile(
            dialCode = "971", nameAr = "الإمارات", ccTlds = listOf("ae"),
            nationalLengths = setOf(9, 8),
            validNationalPrefixes = listOf("50", "52", "54", "55", "56", "58", "2", "3", "4", "6", "7", "9"),
            hasTrunkZero = true,
            enKeywords = listOf("uae", "emirates", "dubai", "abu dhabi", "abudhabi", "sharjah", "ajman", "fujairah", "ras al khaimah", "al ain", "aed"),
            arKeywords = listOf("الإمارات", "الامارات", "إماراتي", "اماراتي", "دبي", "أبوظبي", "ابوظبي", "الشارقة", "عجمان", "الفجيرة", "رأس الخيمة", "العين", "درهم إماراتي", "د.إ")
        ),
        CountryPhoneProfile(
            dialCode = "974", nameAr = "قطر", ccTlds = listOf("qa"),
            nationalLengths = setOf(8),
            validNationalPrefixes = listOf("3", "4", "5", "6", "7"),
            hasTrunkZero = false,
            enKeywords = listOf("qatar", "doha", "lusail", "wakrah", "al khor", "al rayyan", "qar"),
            arKeywords = listOf("قطر", "قطري", "الدوحة", "لوسيل", "الوكرة", "الخور", "الريان", "ريال قطري", "ر.ق")
        ),
        CountryPhoneProfile(
            dialCode = "973", nameAr = "البحرين", ccTlds = listOf("bh"),
            nationalLengths = setOf(8),
            validNationalPrefixes = listOf("1", "3", "6"),
            hasTrunkZero = false,
            enKeywords = listOf("bahrain", "manama", "muharraq", "riffa", "bhd"),
            arKeywords = listOf("البحرين", "بحريني", "المنامة", "المحرق", "الرفاع", "دينار بحريني", "د.ب")
        ),
        CountryPhoneProfile(
            dialCode = "968", nameAr = "عُمان", ccTlds = listOf("om"),
            nationalLengths = setOf(8),
            validNationalPrefixes = listOf("2", "7", "9"),
            hasTrunkZero = false,
            enKeywords = listOf("oman", "muscat", "salalah", "sohar", "nizwa", "omr"),
            arKeywords = listOf("عُمان", "سلطنة عمان", "عماني", "مسقط", "صلالة", "صحار", "نزوى", "ريال عماني", "ر.ع")
        ),
        CountryPhoneProfile(
            dialCode = "962", nameAr = "الأردن", ccTlds = listOf("jo"),
            nationalLengths = setOf(9, 8),
            validNationalPrefixes = listOf("77", "78", "79", "6", "2", "3", "5"),
            hasTrunkZero = true,
            enKeywords = listOf("jordan", "amman", "irbid", "zarqa", "aqaba", "jod"),
            arKeywords = listOf("الأردن", "الاردن", "أردني", "اردني", "عمّان", "إربد", "اربد", "الزرقاء", "العقبة", "دينار أردني")
        ),
        CountryPhoneProfile(
            dialCode = "20", nameAr = "مصر", ccTlds = listOf("eg"),
            nationalLengths = setOf(10, 9, 8),
            validNationalPrefixes = listOf("10", "11", "12", "15", "2", "3", "4", "5", "6", "8", "9"),
            hasTrunkZero = true,
            enKeywords = listOf("egypt", "cairo", "giza", "alexandria", "mansoura", "tanta", "maadi", "nasr city", "new cairo", "6th of october", "sharm", "hurghada", "egp"),
            arKeywords = listOf("مصر", "مصري", "القاهرة", "الجيزة", "الإسكندرية", "الاسكندرية", "المنصورة", "طنطا", "المعادي", "مدينة نصر", "التجمع", "أكتوبر", "جنيه", "ج.م")
        ),
        CountryPhoneProfile(
            dialCode = "964", nameAr = "العراق", ccTlds = listOf("iq"),
            nationalLengths = setOf(10),
            validNationalPrefixes = listOf("75", "77", "78", "79"),
            hasTrunkZero = true,
            enKeywords = listOf("iraq", "baghdad", "basra", "erbil", "mosul", "najaf", "karbala", "iqd"),
            arKeywords = listOf("العراق", "عراقي", "بغداد", "البصرة", "أربيل", "اربيل", "الموصل", "النجف", "كربلاء")
        ),
        CountryPhoneProfile(
            dialCode = "961", nameAr = "لبنان", ccTlds = listOf("lb"),
            nationalLengths = setOf(7, 8),
            validNationalPrefixes = listOf("3", "70", "71", "76", "78", "79", "81", "1", "4", "5", "6", "7", "8", "9"),
            hasTrunkZero = true,
            enKeywords = listOf("lebanon", "beirut", "tripoli", "sidon", "byblos", "lbp"),
            arKeywords = listOf("لبنان", "لبناني", "بيروت", "صيدا", "جبيل")
        ),
        CountryPhoneProfile(
            dialCode = "212", nameAr = "المغرب", ccTlds = listOf("ma"),
            nationalLengths = setOf(9),
            validNationalPrefixes = listOf("5", "6", "7"),
            hasTrunkZero = true,
            enKeywords = listOf("morocco", "casablanca", "rabat", "marrakesh", "marrakech", "tangier", "fes", "agadir"),
            arKeywords = listOf("المغرب", "مغربي", "الدار البيضاء", "الرباط", "مراكش", "طنجة", "أغادير", "فاس")
        ),
        CountryPhoneProfile(
            dialCode = "213", nameAr = "الجزائر", ccTlds = listOf("dz"),
            nationalLengths = setOf(9),
            validNationalPrefixes = listOf("5", "6", "7"),
            hasTrunkZero = true,
            enKeywords = listOf("algeria", "algiers", "oran", "constantine", "dzd"),
            arKeywords = listOf("الجزائر", "جزائري", "وهران", "قسنطينة")
        ),
        CountryPhoneProfile(
            dialCode = "216", nameAr = "تونس", ccTlds = listOf("tn"),
            nationalLengths = setOf(8),
            validNationalPrefixes = listOf("2", "4", "5", "7", "9"),
            hasTrunkZero = false,
            enKeywords = listOf("tunisia", "tunis", "sfax", "sousse", "tnd"),
            arKeywords = listOf("تونس", "تونسي", "صفاقس", "سوسة")
        ),
        CountryPhoneProfile(
            dialCode = "218", nameAr = "ليبيا", ccTlds = listOf("ly"),
            nationalLengths = setOf(9),
            validNationalPrefixes = listOf("91", "92", "94", "95"),
            hasTrunkZero = true,
            enKeywords = listOf("libya", "benghazi", "misrata", "lyd"),
            arKeywords = listOf("ليبيا", "ليبي", "بنغازي", "مصراتة")
        ),
        CountryPhoneProfile(
            dialCode = "249", nameAr = "السودان", ccTlds = listOf("sd"),
            nationalLengths = setOf(9),
            validNationalPrefixes = listOf("9", "1"),
            hasTrunkZero = true,
            enKeywords = listOf("sudan", "khartoum", "omdurman", "sdg"),
            arKeywords = listOf("السودان", "سوداني", "الخرطوم", "أم درمان")
        ),
        CountryPhoneProfile(
            dialCode = "967", nameAr = "اليمن", ccTlds = listOf("ye"),
            nationalLengths = setOf(9),
            validNationalPrefixes = listOf("70", "71", "73", "77", "78"),
            hasTrunkZero = true,
            enKeywords = listOf("yemen", "sanaa", "aden", "taiz"),
            arKeywords = listOf("اليمن", "يمني", "صنعاء", "عدن", "تعز")
        ),
        CountryPhoneProfile(
            dialCode = "970", nameAr = "فلسطين", ccTlds = listOf("ps"),
            nationalLengths = setOf(9),
            validNationalPrefixes = listOf("56", "59"),
            hasTrunkZero = true,
            enKeywords = listOf("palestine", "gaza", "ramallah", "nablus", "hebron"),
            arKeywords = listOf("فلسطين", "فلسطيني", "غزة", "رام الله", "نابلس", "الخليل")
        ),
        CountryPhoneProfile(
            dialCode = "963", nameAr = "سوريا", ccTlds = listOf("sy"),
            nationalLengths = setOf(9),
            validNationalPrefixes = listOf("9"),
            hasTrunkZero = true,
            enKeywords = listOf("syria", "damascus", "aleppo", "homs", "latakia"),
            arKeywords = listOf("سوريا", "سوري", "دمشق", "حلب", "حمص", "اللاذقية")
        ),
        CountryPhoneProfile(
            dialCode = "90", nameAr = "تركيا", ccTlds = listOf("tr"),
            nationalLengths = setOf(10),
            validNationalPrefixes = listOf("5", "2", "3", "4"),
            hasTrunkZero = true,
            enKeywords = listOf("turkey", "turkiye", "türkiye", "istanbul", "ankara", "izmir", "antalya", "bursa"),
            arKeywords = listOf("تركيا", "تركي", "اسطنبول", "إسطنبول", "أنقرة", "انقرة", "أنطاليا", "إزمير")
        ),
        CountryPhoneProfile(
            dialCode = "44", nameAr = "بريطانيا", ccTlds = listOf("uk"),
            nationalLengths = setOf(10),
            validNationalPrefixes = listOf("7", "1", "2"),
            hasTrunkZero = true,
            enKeywords = listOf("united kingdom", "england", "london", "manchester", "birmingham", "liverpool", "scotland", "gbp"),
            arKeywords = listOf("بريطانيا", "بريطاني", "إنجلترا", "لندن", "مانشستر")
        ),
        CountryPhoneProfile(
            dialCode = "1", nameAr = "أمريكا", ccTlds = listOf("us", "ca"),
            nationalLengths = setOf(10),
            validNationalPrefixes = listOf("2", "3", "4", "5", "6", "7", "8", "9"),
            hasTrunkZero = false,
            enKeywords = listOf("usa", "united states", "america", "new york", "california", "texas", "florida", "chicago", "los angeles", "canada", "toronto", "vancouver"),
            arKeywords = listOf("أمريكا", "امريكا", "الولايات المتحدة", "نيويورك", "كاليفورنيا", "كندا", "تورونتو")
        ),
        CountryPhoneProfile(
            dialCode = "49", nameAr = "ألمانيا", ccTlds = listOf("de"),
            nationalLengths = setOf(10, 11),
            validNationalPrefixes = listOf("15", "16", "17", "30", "40", "69", "89"),
            hasTrunkZero = true,
            enKeywords = listOf("germany", "berlin", "munich", "frankfurt", "hamburg", "cologne"),
            arKeywords = listOf("ألمانيا", "المانيا", "ألماني", "برلين", "ميونخ", "فرانكفورت")
        ),
        CountryPhoneProfile(
            dialCode = "33", nameAr = "فرنسا", ccTlds = listOf("fr"),
            nationalLengths = setOf(9),
            validNationalPrefixes = listOf("6", "7", "1", "2", "3", "4", "5"),
            hasTrunkZero = true,
            enKeywords = listOf("france", "paris", "lyon", "marseille"),
            arKeywords = listOf("فرنسا", "فرنسي", "باريس", "ليون", "مارسيليا")
        ),
        CountryPhoneProfile(
            dialCode = "39", nameAr = "إيطاليا", ccTlds = listOf("it"),
            nationalLengths = setOf(9, 10),
            validNationalPrefixes = listOf("3"),
            hasTrunkZero = false,
            enKeywords = listOf("italy", "rome", "milan", "naples", "florence", "venice"),
            arKeywords = listOf("إيطاليا", "ايطاليا", "روما", "ميلانو")
        ),
        CountryPhoneProfile(
            dialCode = "34", nameAr = "إسبانيا", ccTlds = listOf("es"),
            nationalLengths = setOf(9),
            validNationalPrefixes = listOf("6", "7", "9"),
            hasTrunkZero = false,
            enKeywords = listOf("spain", "madrid", "barcelona", "valencia", "seville"),
            arKeywords = listOf("إسبانيا", "اسبانيا", "مدريد", "برشلونة")
        ),
        CountryPhoneProfile(
            dialCode = "91", nameAr = "الهند", ccTlds = listOf("in"),
            nationalLengths = setOf(10),
            validNationalPrefixes = listOf("6", "7", "8", "9"),
            hasTrunkZero = true,
            enKeywords = listOf("india", "mumbai", "delhi", "bangalore", "hyderabad", "chennai", "inr"),
            arKeywords = listOf("الهند", "هندي", "مومباي", "نيودلهي")
        ),
        CountryPhoneProfile(
            dialCode = "92", nameAr = "باكستان", ccTlds = listOf("pk"),
            nationalLengths = setOf(10),
            validNationalPrefixes = listOf("3"),
            hasTrunkZero = true,
            enKeywords = listOf("pakistan", "karachi", "lahore", "islamabad", "pkr"),
            arKeywords = listOf("باكستان", "كراتشي", "لاهور", "إسلام آباد")
        ),
        CountryPhoneProfile(
            dialCode = "61", nameAr = "أستراليا", ccTlds = listOf("au"),
            nationalLengths = setOf(9),
            validNationalPrefixes = listOf("4", "2", "3", "7", "8"),
            hasTrunkZero = true,
            enKeywords = listOf("australia", "sydney", "melbourne", "brisbane", "perth", "aud"),
            arKeywords = listOf("أستراليا", "استراليا", "سيدني", "ملبورن")
        ),
        CountryPhoneProfile(
            dialCode = "355", nameAr = "ألبانيا", ccTlds = listOf("al"),
            nationalLengths = setOf(9, 8),
            validNationalPrefixes = listOf("66", "67", "68", "69", "4"),
            hasTrunkZero = true,
            enKeywords = listOf("albania", "tirana", "durres", "vlore", "shkoder", "albanian"),
            arKeywords = listOf("ألبانيا", "البانيا", "تيرانا")
        ),
        CountryPhoneProfile(
            dialCode = "31", nameAr = "هولندا", ccTlds = listOf("nl"),
            nationalLengths = setOf(9),
            validNationalPrefixes = listOf("6", "1", "2", "3", "4", "5", "7"),
            hasTrunkZero = true,
            enKeywords = listOf("netherlands", "holland", "amsterdam", "rotterdam", "utrecht", "eindhoven", "hague", "dutch"),
            arKeywords = listOf("هولندا", "أمستردام", "امستردام", "روتردام")
        ),
        CountryPhoneProfile(
            dialCode = "32", nameAr = "بلجيكا", ccTlds = listOf("be"),
            nationalLengths = setOf(9, 8),
            validNationalPrefixes = listOf("4", "2", "3", "9"),
            hasTrunkZero = true,
            enKeywords = listOf("belgium", "brussels", "antwerp", "ghent", "bruges", "belgian"),
            arKeywords = listOf("بلجيكا", "بروكسل", "أنتويرب")
        ),
        CountryPhoneProfile(
            dialCode = "41", nameAr = "سويسرا", ccTlds = listOf("ch"),
            nationalLengths = setOf(9),
            validNationalPrefixes = listOf("7", "2", "3", "4", "5", "6"),
            hasTrunkZero = true,
            enKeywords = listOf("switzerland", "swiss", "zurich", "geneva", "basel", "bern", "lausanne", "chf"),
            arKeywords = listOf("سويسرا", "زيورخ", "جنيف", "بازل")
        ),
        CountryPhoneProfile(
            dialCode = "43", nameAr = "النمسا", ccTlds = listOf("at"),
            nationalLengths = setOf(10, 11, 9),
            validNationalPrefixes = listOf("6", "1"),
            hasTrunkZero = true,
            enKeywords = listOf("austria", "vienna", "salzburg", "graz", "innsbruck", "austrian"),
            arKeywords = listOf("النمسا", "فيينا", "سالزبورغ")
        ),
        CountryPhoneProfile(
            dialCode = "46", nameAr = "السويد", ccTlds = listOf("se"),
            nationalLengths = setOf(9, 8),
            validNationalPrefixes = listOf("7", "8", "3", "4"),
            hasTrunkZero = true,
            enKeywords = listOf("sweden", "stockholm", "gothenburg", "malmo", "swedish", "sek"),
            arKeywords = listOf("السويد", "ستوكهولم", "مالمو")
        ),
        CountryPhoneProfile(
            dialCode = "47", nameAr = "النرويج", ccTlds = listOf("no"),
            nationalLengths = setOf(8),
            validNationalPrefixes = listOf("4", "9", "2", "3", "5", "6", "7"),
            hasTrunkZero = false,
            enKeywords = listOf("norway", "oslo", "bergen", "trondheim", "norwegian", "nok"),
            arKeywords = listOf("النرويج", "أوسلو", "اوسلو")
        ),
        CountryPhoneProfile(
            dialCode = "45", nameAr = "الدنمارك", ccTlds = listOf("dk"),
            nationalLengths = setOf(8),
            validNationalPrefixes = listOf("2", "3", "4", "5", "6", "7", "8", "9"),
            hasTrunkZero = false,
            enKeywords = listOf("denmark", "copenhagen", "aarhus", "danish", "dkk"),
            arKeywords = listOf("الدنمارك", "كوبنهاغن")
        ),
        CountryPhoneProfile(
            dialCode = "358", nameAr = "فنلندا", ccTlds = listOf("fi"),
            nationalLengths = setOf(9, 10),
            validNationalPrefixes = listOf("4", "5"),
            hasTrunkZero = true,
            enKeywords = listOf("finland", "helsinki", "tampere", "espoo", "finnish"),
            arKeywords = listOf("فنلندا", "هلسنكي")
        ),
        CountryPhoneProfile(
            dialCode = "351", nameAr = "البرتغال", ccTlds = listOf("pt"),
            nationalLengths = setOf(9),
            validNationalPrefixes = listOf("9", "2"),
            hasTrunkZero = false,
            enKeywords = listOf("portugal", "lisbon", "porto", "faro", "portuguese"),
            arKeywords = listOf("البرتغال", "لشبونة", "بورتو")
        ),
        CountryPhoneProfile(
            dialCode = "30", nameAr = "اليونان", ccTlds = listOf("gr"),
            nationalLengths = setOf(10),
            validNationalPrefixes = listOf("69", "2"),
            hasTrunkZero = false,
            enKeywords = listOf("greece", "athens", "thessaloniki", "greek", "crete"),
            arKeywords = listOf("اليونان", "أثينا", "اثينا")
        ),
        CountryPhoneProfile(
            dialCode = "48", nameAr = "بولندا", ccTlds = listOf("pl"),
            nationalLengths = setOf(9),
            validNationalPrefixes = listOf("5", "6", "7", "8", "4"),
            hasTrunkZero = false,
            enKeywords = listOf("poland", "warsaw", "krakow", "gdansk", "wroclaw", "polish", "pln"),
            arKeywords = listOf("بولندا", "وارسو", "كراكوف")
        ),
        CountryPhoneProfile(
            dialCode = "353", nameAr = "أيرلندا", ccTlds = listOf("ie"),
            nationalLengths = setOf(9),
            validNationalPrefixes = listOf("8", "1", "2"),
            hasTrunkZero = true,
            enKeywords = listOf("ireland", "dublin", "galway", "irish"),
            arKeywords = listOf("أيرلندا", "ايرلندا", "دبلن")
        ),
        CountryPhoneProfile(
            dialCode = "420", nameAr = "التشيك", ccTlds = listOf("cz"),
            nationalLengths = setOf(9),
            validNationalPrefixes = listOf("6", "7", "2"),
            hasTrunkZero = false,
            enKeywords = listOf("czech", "czechia", "prague", "brno", "czk"),
            arKeywords = listOf("التشيك", "براغ")
        ),
        CountryPhoneProfile(
            dialCode = "40", nameAr = "رومانيا", ccTlds = listOf("ro"),
            nationalLengths = setOf(9),
            validNationalPrefixes = listOf("7", "2", "3"),
            hasTrunkZero = true,
            enKeywords = listOf("romania", "bucharest", "cluj", "timisoara", "romanian"),
            arKeywords = listOf("رومانيا", "بوخارست")
        ),
        CountryPhoneProfile(
            dialCode = "36", nameAr = "المجر", ccTlds = listOf("hu"),
            nationalLengths = setOf(9),
            validNationalPrefixes = listOf("20", "30", "31", "50", "70", "1"),
            hasTrunkZero = true,
            enKeywords = listOf("hungary", "budapest", "hungarian", "huf"),
            arKeywords = listOf("المجر", "هنغاريا", "بودابست")
        ),
        CountryPhoneProfile(
            dialCode = "359", nameAr = "بلغاريا", ccTlds = listOf("bg"),
            nationalLengths = setOf(9, 8),
            validNationalPrefixes = listOf("87", "88", "89", "98", "2"),
            hasTrunkZero = true,
            enKeywords = listOf("bulgaria", "sofia", "varna", "plovdiv", "bulgarian"),
            arKeywords = listOf("بلغاريا", "صوفيا")
        ),
        CountryPhoneProfile(
            dialCode = "385", nameAr = "كرواتيا", ccTlds = listOf("hr"),
            nationalLengths = setOf(9, 8),
            validNationalPrefixes = listOf("9", "1"),
            hasTrunkZero = true,
            enKeywords = listOf("croatia", "zagreb", "dubrovnik", "croatian"),
            arKeywords = listOf("كرواتيا", "زغرب")
        ),
        CountryPhoneProfile(
            dialCode = "381", nameAr = "صربيا", ccTlds = listOf("rs"),
            nationalLengths = setOf(9, 8),
            validNationalPrefixes = listOf("6", "11"),
            hasTrunkZero = true,
            enKeywords = listOf("serbia", "belgrade", "novi sad", "serbian"),
            arKeywords = listOf("صربيا", "بلغراد")
        ),
        CountryPhoneProfile(
            dialCode = "387", nameAr = "البوسنة", ccTlds = listOf("ba"),
            nationalLengths = setOf(8),
            validNationalPrefixes = listOf("6", "3"),
            hasTrunkZero = true,
            enKeywords = listOf("bosnia", "herzegovina", "sarajevo", "mostar"),
            arKeywords = listOf("البوسنة", "سراييفو")
        ),
        CountryPhoneProfile(
            dialCode = "421", nameAr = "سلوفاكيا", ccTlds = listOf("sk"),
            nationalLengths = setOf(9),
            validNationalPrefixes = listOf("9", "2"),
            hasTrunkZero = true,
            enKeywords = listOf("slovakia", "bratislava", "slovak"),
            arKeywords = listOf("سلوفاكيا", "براتيسلافا")
        ),
        CountryPhoneProfile(
            dialCode = "386", nameAr = "سلوفينيا", ccTlds = listOf("si"),
            nationalLengths = setOf(8),
            validNationalPrefixes = listOf("3", "4", "5", "6", "7"),
            hasTrunkZero = true,
            enKeywords = listOf("slovenia", "ljubljana", "slovenian"),
            arKeywords = listOf("سلوفينيا", "ليوبليانا")
        ),
        CountryPhoneProfile(
            dialCode = "380", nameAr = "أوكرانيا", ccTlds = listOf("ua"),
            nationalLengths = setOf(9),
            validNationalPrefixes = listOf("50", "63", "66", "67", "68", "73", "91", "93", "95", "96", "97", "98", "99"),
            hasTrunkZero = true,
            enKeywords = listOf("ukraine", "kyiv", "kiev", "lviv", "odessa", "ukrainian"),
            arKeywords = listOf("أوكرانيا", "اوكرانيا", "كييف")
        ),
        CountryPhoneProfile(
            dialCode = "357", nameAr = "قبرص", ccTlds = listOf("cy"),
            nationalLengths = setOf(8),
            validNationalPrefixes = listOf("9", "2"),
            hasTrunkZero = false,
            enKeywords = listOf("cyprus", "nicosia", "limassol", "larnaca", "paphos"),
            arKeywords = listOf("قبرص", "نيقوسيا", "ليماسول")
        ),
        CountryPhoneProfile(
            dialCode = "356", nameAr = "مالطا", ccTlds = listOf("mt"),
            nationalLengths = setOf(8),
            validNationalPrefixes = listOf("7", "9", "2"),
            hasTrunkZero = false,
            enKeywords = listOf("malta", "valletta", "sliema"),
            arKeywords = listOf("مالطا")
        ),
        CountryPhoneProfile(
            dialCode = "383", nameAr = "كوسوفو", ccTlds = listOf("xk"),
            nationalLengths = setOf(8),
            validNationalPrefixes = listOf("4"),
            hasTrunkZero = true,
            enKeywords = listOf("kosovo", "pristina", "prishtina"),
            arKeywords = listOf("كوسوفو", "بريشتينا")
        ),
        CountryPhoneProfile(
            dialCode = "7", nameAr = "روسيا", ccTlds = listOf("ru"),
            nationalLengths = setOf(10),
            validNationalPrefixes = listOf("9", "4", "8"),
            hasTrunkZero = true,
            enKeywords = listOf("russia", "moscow", "petersburg", "russian", "ruble"),
            arKeywords = listOf("روسيا", "موسكو")
        ),
        CountryPhoneProfile(
            dialCode = "352", nameAr = "لوكسمبورغ", ccTlds = listOf("lu"),
            nationalLengths = setOf(9),
            validNationalPrefixes = listOf("6"),
            hasTrunkZero = false,
            enKeywords = listOf("luxembourg"),
            arKeywords = listOf("لوكسمبورغ")
        )
    )

    private val DIAL_CODE_TO_EN_NAME: Map<String, String> = mapOf(
        "965" to "Kuwait",
        "966" to "Saudi",
        "971" to "UAE",
        "974" to "Qatar",
        "973" to "Bahrain",
        "968" to "Oman",
        "962" to "Jordan",
        "20" to "Egypt",
        "964" to "Iraq",
        "961" to "Lebanon",
        "212" to "Morocco",
        "213" to "Algeria",
        "216" to "Tunisia",
        "218" to "Libya",
        "249" to "Sudan",
        "967" to "Yemen",
        "970" to "Palestine",
        "963" to "Syria",
        "90" to "Turkey",
        "44" to "UK",
        "1" to "USA",
        "49" to "Germany",
        "33" to "France",
        "39" to "Italy",
        "34" to "Spain",
        "91" to "India",
        "92" to "Pakistan",
        "61" to "Australia",
        "355" to "Albania",
        "31" to "Netherlands",
        "32" to "Belgium",
        "41" to "Switzerland",
        "43" to "Austria",
        "46" to "Sweden",
        "47" to "Norway",
        "45" to "Denmark",
        "358" to "Finland",
        "351" to "Portugal",
        "30" to "Greece",
        "48" to "Poland",
        "353" to "Ireland",
        "420" to "Czechia",
        "40" to "Romania",
        "36" to "Hungary",
        "359" to "Bulgaria",
        "385" to "Croatia",
        "381" to "Serbia",
        "387" to "Bosnia",
        "421" to "Slovakia",
        "386" to "Slovenia",
        "380" to "Ukraine",
        "357" to "Cyprus",
        "356" to "Malta",
        "383" to "Kosovo",
        "7" to "Russia",
        "352" to "Luxembourg"
    )

    val QUICK_COUNTRY_CHOICES: List<CountryChoice> = COUNTRY_PROFILES.map {
        CountryChoice(
            dialCode = it.dialCode,
            nameAr = it.nameAr,
            nameEn = DIAL_CODE_TO_EN_NAME[it.dialCode] ?: "+${it.dialCode}"
        )
    }

    fun englishCountryBadge(phone: SmartEntity.Phone): String {
        if (phone.countryCode.isEmpty()) return if (phone.needsCountryPick) "Country" else "Intl"
        val en = DIAL_CODE_TO_EN_NAME[phone.countryCode]
        return if (en != null) "$en +${phone.countryCode}" else "+${phone.countryCode}"
    }

    /** Re-applies any chosen country code to a phone's national digits (for 1-tap country switching on UI). */
    fun applyCountryCode(phone: SmartEntity.Phone, dialCode: String): SmartEntity.Phone {
        val profile = PROFILE_BY_CODE[dialCode] ?: return phone
        val baseNational = phone.nationalDigits.ifEmpty {
            val raw = phone.whatsAppDigits.filter { it.isDigit() }
            if (phone.countryCode.isNotEmpty() && raw.startsWith(phone.countryCode)) {
                raw.substring(phone.countryCode.length)
            } else {
                raw.trimStart('0')
            }
        }
        val cleaned = if (profile.hasTrunkZero && baseNational.startsWith("0")) {
            baseNational.substring(1)
        } else {
            baseNational
        }
        if (cleaned.isEmpty()) return phone
        return buildInternationalPhone(profile, cleaned, "${profile.dialCode}$cleaned")
    }

    // Pre-sorted longest dialCode first so "965" matches before "96" or "9"
    private val PROFILES_BY_CODE_DESC = COUNTRY_PROFILES.sortedByDescending { it.dialCode.length }
    private val PROFILE_BY_CODE = COUNTRY_PROFILES.associateBy { it.dialCode }

    private data class CompiledCountryMatcher(
        val profile: CountryPhoneProfile,
        val ccTldMatchers: List<Pair<String, Regex>>,
        val enKeywordMatchers: List<Triple<String, Regex, Int>>
    )

    // Short ccTLDs that collide with common English words when OCR drops a space after a period (e.g. "End.In", "Done.It", "Yes.No", "Look.At")
    private val AMBIGUOUS_CCTLD_CODES = setOf("in", "it", "no", "at", "be", "us", "al", "es", "fi", "si", "ma", "om", "de")

    private val EXPLICIT_INTL_CONTEXT_REGEX = Regex("""(?:\+|(?<!\d)00)\s*(\d{1,3})[\s\-()]?\d{5,}""")
    private val WHITESPACE_REGEX = Regex("""\s+""")

    private val COMPILED_COUNTRY_MATCHERS: List<CompiledCountryMatcher> by lazy {
        COUNTRY_PROFILES.map { profile ->
            val tldMatchers = profile.ccTlds.map { tld ->
                val esc = Regex.escape(tld)
                val re = if (tld in AMBIGUOUS_CCTLD_CODES) {
                    // Require an explicit domain/URL/email boundary so "Done.It" or "End.In" never false-matches
                    Regex("""(?:(?:\bhttps?://|\bwww\.|@)[a-z0-9.-]+|\b[a-z0-9-]+\.(?:com|co|org|net|gov|edu|ac))\.$esc(?![a-z0-9-])|\b[a-z0-9-]{2,}\.$esc/""")
                } else {
                    Regex("""(?<=[a-z0-9-]{2})\.$esc(?![a-z0-9-])""")
                }
                ".$tld" to re
            }
            val enMatchers = profile.enKeywords.map { kw ->
                val weight = if (kw.length <= 3) 3 else 4
                Triple(kw.lowercase(Locale.ROOT), Regex("""(?<![a-z0-9])${Regex.escape(kw)}(?![a-z0-9])"""), weight)
            }
            CompiledCountryMatcher(profile, tldMatchers, enMatchers)
        }
    }

    private val INSTAPAY_REGEX = Regex("""\b([A-Za-z0-9._-]{2,40}@instapay)\b""", RegexOption.IGNORE_CASE)
    private val EMAIL_REGEX = Regex("""\b([A-Za-z0-9._%+-]{1,64}@[A-Za-z0-9.-]+\.[A-Za-z]{2,12})\b""")
    private val URL_SCHEME_REGEX = Regex("""\b(https?://[^\s<>"{}|\\^`\[\]]+)""", RegexOption.IGNORE_CASE)
    private val URL_WWW_REGEX = Regex("""\b(www\.[A-Za-z0-9.-]+\.[A-Za-z]{2,12}(?:/[^\s<>"{}|\\^`\[\]]*)?)""", RegexOption.IGNORE_CASE)
    private val URL_BARE_DOMAIN_REGEX = Regex(
        """(?<![@\w/.])([A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?\.(?:com|net|org|io|ai|app|dev|me|co|gov|edu|eg|sa|ae|kw|qa|bh|om|jo|uk)(?:/[^\s<>"{}|\\^`\[\]]*)?)(?![@\w])""",
        RegexOption.IGNORE_CASE
    )

    private val IBAN_REGEX = Regex("""\b(EG\d{2}(?:\s?\d{4}){6}\s?\d)\b|\b([A-Z]{2}\d{2}(?:\s?[A-Z0-9]{4}){3,6}(?:\s?[A-Z0-9]{1,4})?)\b""")
    private val LABELED_CODE_REGEX = Regex(
        """(?:promo(?:\s+code)?|coupon(?:\s+code)?|voucher|discount\s+code|code|otp|verification\s+code|كود(?:\s+الخصم)?|كوبون|رمز\s+التحقق)\s*[:#\-–—]?\s*([A-Z0-9][A-Z0-9\-_]{3,19})\b""",
        RegexOption.IGNORE_CASE
    )

    private val CURRENCY_PREFIX_REGEX = Regex(
        """(?<![A-Za-z0-9])(US\$|USD|\$|€|EUR|£|GBP|SAR|AED|KWD|KD|QAR|BHD|OMR|JOD)\s*([0-9]{1,3}(?:,[0-9]{3})*(?:\.[0-9]{1,2})?|[0-9]+(?:\.[0-9]{1,2})?)(?![0-9])""",
        RegexOption.IGNORE_CASE
    )
    private val CURRENCY_SUFFIX_REGEX = Regex(
        """\b([0-9]{1,3}(?:,[0-9]{3})*(?:\.[0-9]{1,2})?|[0-9]+(?:\.[0-9]{1,2})?)\s*((?:USD|EUR|GBP|SAR|AED|KWD|KD|QAR|BHD|OMR|JOD)\b|(?:\$|€|£)(?=\s|[,.;:!?)\]/]|$)|(?:دولار|يورو|ريال(?:\s+(?:سعودي|قطري|عماني))?|درهم(?:\s+إماراتي)?|دينار(?:\s+(?:كويتي|بحريني|أردني))?|د\.ك)(?=\s|[,.;:!?)\]/،؟]|$))""",
        RegexOption.IGNORE_CASE
    )

    // Captures 8..15 digit phone candidates (supports 8-digit GCC/Kuwait/Qatar/Oman/Bahrain numbers too!)
    private val PHONE_CANDIDATE_REGEX = Regex(
        """(?<![\dA-Za-z._/])(\+?\s*(?:\(\s*\d{1,4}\s*\)|\d{1,4})(?:[\s.\-–—()]{0,3}\d){5,14})(?![\dA-Za-z._/])"""
    )

    private val PHONE_CONTEXT_LABEL_REGEX = Regex(
        """(?:whatsapp|whats\s*app|wa|call|tel|phone|mobile|mob|contact|hotline|واتس(?:اب)?|اتصال|للتواصل|تواصل|تليفون|تلفون|موبايل|جوال|هاتف|رقم)\s*[:#\-–—]?\s*$""",
        RegexOption.IGNORE_CASE
    )

    private val DATE_LIKE_REGEX = Regex("""^\d{4}[-/.]\d{1,2}[-/.]\d{1,2}$|^\d{1,2}[-/.]\d{1,2}[-/.]\d{2,4}$""")
    private val IP_OR_VERSION_REGEX = Regex("""^\d{1,3}\.\d{1,3}\.\d{1,3}(?:\.\d{1,3})?$""")
    private val ALL_SAME_DIGIT_REGEX = Regex("""^(\d)\1+$""")
    private val COMPACT_DATE_8_REGEX = Regex("""^(?:19|20)\d{2}(?:0[1-9]|1[0-2])(?:0[1-9]|[12]\d|3[01])$""")

    fun normalizeDigits(input: String): String {
        if (input.isEmpty()) return input
        var needsNormalize = false
        for (i in input.indices) {
            val c = input[i]
            if (c in '\u0660'..'\u0669' ||
                c in '\u06F0'..'\u06F9' ||
                c == '\u00A0' ||
                c == '\u200B' ||
                c == '\u200E' ||
                c == '\u200F' ||
                c == '\uFEFF' ||
                c in '\u202A'..'\u202E' ||
                c in '\u2066'..'\u2069'
            ) {
                needsNormalize = true
                break
            }
        }
        if (!needsNormalize) return input
        val sb = StringBuilder(input.length)
        for (i in input.indices) {
            val c = input[i]
            when (c) {
                in '\u0660'..'\u0669' -> sb.append(('0'.code + (c.code - '\u0660'.code)).toChar())
                in '\u06F0'..'\u06F9' -> sb.append(('0'.code + (c.code - '\u06F0'.code)).toChar())
                '\u00A0' -> sb.append(' ')
                '\u200B', '\u200E', '\u200F', '\uFEFF' -> Unit
                in '\u202A'..'\u202E', in '\u2066'..'\u2069' -> Unit
                else -> sb.append(c)
            }
        }
        return sb.toString()
    }

    fun extractAll(
        rawText: String,
        ratesToEgp: Map<String, Double> = DEFAULT_RATES_TO_EGP,
        defaultRegionIso: String? = null
    ): List<SmartEntity> {
        if (rawText.isBlank()) return emptyList()
        val defaultProfile = profileForIso(defaultRegionIso)
        val text = unwrapSplitUrls(normalizeDigits(rawText))

        val phones = mutableListOf<SmartEntity.Phone>()
        val currencies = mutableListOf<SmartEntity.Currency>()
        val codes = mutableListOf<SmartEntity.SmartCode>()
        val emails = mutableListOf<SmartEntity.Email>()
        val urls = mutableListOf<SmartEntity.Url>()

        val seenPhones = HashSet<String>()
        val seenCurrencies = HashSet<String>()
        val seenEmails = HashSet<String>()
        val seenCodes = HashSet<String>()

        // 1. InstaPay IPA & Emails first so email domains are never misclassified as website URLs
        val workingForUrlsAndPhones = StringBuilder(text)
        fun maskRange(range: IntRange) {
            for (idx in range.first..range.last.coerceAtMost(workingForUrlsAndPhones.length - 1)) {
                workingForUrlsAndPhones[idx] = ' '
            }
        }

        for (m in INSTAPAY_REGEX.findAll(text)) {
            val ipa = m.groupValues[1].trim()
            if (seenCodes.add("ipa:${ipa.lowercase(Locale.ROOT)}")) {
                codes.add(SmartEntity.SmartCode(label = "InstaPay", value = ipa))
            }
            maskRange(m.range)
        }

        for (m in EMAIL_REGEX.findAll(workingForUrlsAndPhones.toString())) {
            val email = m.groupValues[1].trim()
            if (email.endsWith("@instapay", ignoreCase = true)) continue
            if (seenEmails.add(email.lowercase(Locale.ROOT))) {
                emails.add(SmartEntity.Email(email))
            }
            maskRange(m.range)
        }

        // 2. URLs with span-masking + canonical deduplication + prefix-fragment merging
        val urlCandidates = mutableListOf<Pair<String, SmartEntity.Url>>()

        fun collectUrl(raw: String) {
            val cleaned = raw.trimEnd('.', ',', ';', ')', ']', '!', '?', ':', '»', '"', '\'')
            if (cleaned.length < 4 || cleaned.contains("@")) return
            val lower = cleaned.lowercase(Locale.ROOT)
            val openUrl = if (lower.startsWith("http://") || lower.startsWith("https://")) {
                cleaned
            } else {
                "https://$cleaned"
            }
            val canonical = canonicalUrlKey(openUrl)
            if (canonical.length < 4 || seenEmails.any { it.endsWith("@$canonical") }) return
            val display = cleaned
                .removePrefix("https://")
                .removePrefix("http://")
                .removePrefix("HTTPS://")
                .removePrefix("HTTP://")
                .removeSuffix("/")
            urlCandidates.add(canonical to SmartEntity.Url(displayUrl = display, openUrl = openUrl))
        }

        for (m in URL_SCHEME_REGEX.findAll(workingForUrlsAndPhones.toString())) {
            collectUrl(m.groupValues[1])
            maskRange(m.range)
        }
        for (m in URL_WWW_REGEX.findAll(workingForUrlsAndPhones.toString())) {
            collectUrl(m.groupValues[1])
            maskRange(m.range)
        }
        for (m in URL_BARE_DOMAIN_REGEX.findAll(workingForUrlsAndPhones.toString())) {
            collectUrl(m.groupValues[1])
            maskRange(m.range)
        }

        val acceptedCanonical = mutableListOf<String>()
        for ((canonical, entity) in urlCandidates.sortedByDescending { it.first.length }) {
            val isDuplicateOrFragment = acceptedCanonical.any { existing ->
                existing == canonical ||
                    existing.startsWith("$canonical/") ||
                    existing.startsWith("$canonical?") ||
                    (canonical.length >= 12 && existing.startsWith(canonical))
            }
            if (!isDuplicateOrFragment) {
                acceptedCanonical.add(canonical)
                urls.add(entity)
            }
        }

        // 3. Mask IBANs before scanning phones so 25-digit IBANs never produce phone sub-matches
        val textWithoutUrls = workingForUrlsAndPhones.toString()
        val textForPhones = StringBuilder(textWithoutUrls)
        for (m in IBAN_REGEX.findAll(textWithoutUrls)) {
            val compact = m.value.replace(WHITESPACE_REGEX, "").uppercase(Locale.ROOT)
            if (isValidIban(compact)) {
                if (seenCodes.add("iban:$compact")) {
                    codes.add(SmartEntity.SmartCode(label = "IBAN", value = compact))
                }
                for (idx in m.range.first..m.range.last.coerceAtMost(textForPhones.length - 1)) {
                    textForPhones[idx] = ' '
                }
            }
        }

        // 4. Worldwide Context-Aware Phone Extraction — run country context scan LAZILY only when phone candidates exist!
        val phoneScanText = textForPhones.toString()
        var detectedCountriesCache: List<CountryPhoneProfile>? = null
        for (m in PHONE_CANDIDATE_REGEX.findAll(phoneScanText)) {
            val rawCandidate = m.groupValues[1].trim()
            val prefixWindowStart = (m.range.first - 28).coerceAtLeast(0)
            val prefixWindow = phoneScanText.substring(prefixWindowStart, m.range.first)
            val hasPhoneLabelBefore = PHONE_CONTEXT_LABEL_REGEX.containsMatchIn(prefixWindow)
            val detectedCountries = detectedCountriesCache ?: detectPageCountryContext(text).also {
                detectedCountriesCache = it
            }

            val phone = parsePhoneCandidate(rawCandidate, detectedCountries, hasPhoneLabelBefore, defaultProfile) ?: continue
            if (seenPhones.add(phone.whatsAppDigits)) {
                phones.add(phone)
            }
        }

        // 5. Currencies -> EGP
        fun addCurrency(codeRaw: String, amountStr: String, original: String) {
            val code = mapCurrencyCode(codeRaw) ?: return
            val amount = amountStr.replace(",", "").toDoubleOrNull() ?: return
            if (amount <= 0.0 || amount > 100_000_000.0) return
            val rate = ratesToEgp[code] ?: DEFAULT_RATES_TO_EGP[code] ?: return
            val egp = amount * rate
            val key = "$code:${(amount * 100).roundToLong()}"
            if (seenCurrencies.add(key)) {
                currencies.add(
                    SmartEntity.Currency(
                        originalText = original.trim(),
                        amount = amount,
                        currencyCode = code,
                        egpAmount = egp,
                        formattedEgp = formatEgpAmount(egp)
                    )
                )
            }
        }

        for (m in CURRENCY_PREFIX_REGEX.findAll(textWithoutUrls)) {
            addCurrency(m.groupValues[1], m.groupValues[2], m.value)
        }
        for (m in CURRENCY_SUFFIX_REGEX.findAll(textWithoutUrls)) {
            addCurrency(m.groupValues[2], m.groupValues[1], m.value)
        }

        // 6. Labeled Promo / OTP Codes
        for (m in LABELED_CODE_REGEX.findAll(textWithoutUrls)) {
            val value = m.groupValues[1].trim()
            if (value.length in 4..20 && value.any { it.isDigit() || it.isUpperCase() }) {
                val lowerMatch = m.value.lowercase(Locale.ROOT)
                val label = when {
                    lowerMatch.contains("otp") || lowerMatch.contains("verification") || lowerMatch.contains("تحقق") -> "OTP"
                    else -> "Code"
                }
                if (seenCodes.add("code:${value.uppercase(Locale.ROOT)}")) {
                    codes.add(SmartEntity.SmartCode(label = label, value = value))
                }
            }
        }

        val results = ArrayList<SmartEntity>(phones.size + currencies.size + codes.size + emails.size + urls.size)
        results.addAll(phones)
        results.addAll(currencies)
        results.addAll(codes)
        results.addAll(emails)
        results.addAll(urls)
        return results
    }

    /**
     * Validates an IBAN using the ISO 13616 mod-97-10 checksum (rearrange first 4 chars to end,
     * expand A..Z -> 10..35, remainder modulo 97 must equal 1) so random 15-34 char SKUs never false-match.
     */
    internal fun isValidIban(raw: String): Boolean {
        val compact = raw.replace(WHITESPACE_REGEX, "").uppercase(Locale.ROOT)
        if (compact.length !in 15..34) return false
        if (compact[0] !in 'A'..'Z' || compact[1] !in 'A'..'Z') return false
        if (compact[2] !in '0'..'9' || compact[3] !in '0'..'9') return false
        var rem = 0
        for (offset in compact.indices) {
            val idx = (offset + 4) % compact.length
            val ch = compact[idx]
            when (ch) {
                in '0'..'9' -> rem = (rem * 10 + (ch - '0')) % 97
                in 'A'..'Z' -> {
                    val value = (ch - 'A') + 10
                    rem = (rem * 100 + value) % 97
                }
                else -> return false
            }
        }
        return rem == 1
    }

    /**
     * Scans the entire page (both English & Arabic) for country names, major cities, currencies,
     * and any explicit international +code to rank the most likely country for local phone numbers.
     */
    private fun detectPageCountryContext(text: String): List<CountryPhoneProfile> {
        val lower = text.lowercase(Locale.ROOT)
        val scores = HashMap<String, Int>()

        // Signal 1: Explicit +XXX or 00XXX phone numbers already present on the page
        for (m in EXPLICIT_INTL_CONTEXT_REGEX.findAll(text)) {
            val digitsAfterPlus = m.value.filter { it.isDigit() }.let {
                if (m.value.trimStart().startsWith("00")) it.substring(2) else it
            }
            val matched = PROFILES_BY_CODE_DESC.firstOrNull { digitsAfterPlus.startsWith(it.dialCode) }
            if (matched != null) {
                scores[matched.dialCode] = (scores[matched.dialCode] ?: 0) + 5
            }
        }

        // Signal 2: Precompiled Country / City / Currency keywords + ccTLD domains (.kw, .sa, .ae, .qa, .uk, etc.)
        // Pre-filter with cheap literal String.contains() before running word-boundary regexes (~10-20x faster).
        for (matcher in COMPILED_COUNTRY_MATCHERS) {
            val profile = matcher.profile
            var score = 0
            for ((dotTld, exactTldRe) in matcher.ccTldMatchers) {
                if (lower.contains(dotTld) && exactTldRe.containsMatchIn(lower)) {
                    score += 5
                }
            }
            for ((kwLower, re, weight) in matcher.enKeywordMatchers) {
                if (lower.contains(kwLower) && re.containsMatchIn(lower)) {
                    score += weight
                }
            }
            for (kw in profile.arKeywords) {
                if (text.contains(kw)) {
                    score += 4
                }
            }
            if (score > 0) {
                scores[profile.dialCode] = (scores[profile.dialCode] ?: 0) + score
            }
        }

        return scores.entries
            .sortedByDescending { it.value }
            .mapNotNull { PROFILE_BY_CODE[it.key] }
    }

    private fun parsePhoneCandidate(
        raw: String,
        detectedCountries: List<CountryPhoneProfile>,
        hasPhoneLabelBefore: Boolean,
        defaultProfile: CountryPhoneProfile?
    ): SmartEntity.Phone? {
        val trimmed = raw.trim()
        if (DATE_LIKE_REGEX.matches(trimmed) || IP_OR_VERSION_REGEX.matches(trimmed)) return null
        if (trimmed.count { it == '.' } >= 2) return null

        val hasPlus = trimmed.startsWith("+")
        val digitsOnly = trimmed.filter { it.isDigit() }
        if (digitsOnly.length < 7 || digitsOnly.length > 15) return null
        if (ALL_SAME_DIGIT_REGEX.matches(digitsOnly)) return null
        if (!hasPlus && digitsOnly.length == 8 && COMPACT_DATE_8_REGEX.matches(digitsOnly)) return null

        // ── Tier 1: Explicit International (+XXX... or 00XXX...) ──
        if (hasPlus || digitsOnly.startsWith("00")) {
            val intlRaw = if (hasPlus) digitsOnly else digitsOnly.substring(2)
            if (intlRaw.length in 9..15 && intlRaw[0] in '1'..'9') {
                val profile = PROFILES_BY_CODE_DESC.firstOrNull { intlRaw.startsWith(it.dialCode) }
                if (profile != null) {
                    var national = intlRaw.substring(profile.dialCode.length)
                    // Fix common typo where users keep trunk 0 after +code (e.g. +20 010... or +966 055...)
                    if (profile.hasTrunkZero && national.startsWith("0") && (national.length - 1) in profile.nationalLengths) {
                        national = national.substring(1)
                    }
                    val fullDigits = "${profile.dialCode}$national"
                    return buildInternationalPhone(profile, national, fullDigits)
                }
                return SmartEntity.Phone(
                    displayNumber = "+$intlRaw",
                    dialNumber = "+$intlRaw",
                    whatsAppDigits = intlRaw,
                    isEgypt = intlRaw.startsWith("20"),
                    countryCode = "",
                    countryBadge = "دولي",
                    nationalDigits = intlRaw
                )
            }
        }

        // ── Tier 2: Unambiguous Egyptian Mobile (010 / 011 / 012 / 015 -> 11 digits) ──
        if (digitsOnly.length == 11 && isEgyptianMobileLocal(digitsOnly)) {
            val national = digitsOnly.substring(1)
            val wa = "20$national"
            val display = "${digitsOnly.substring(0, 3)} ${digitsOnly.substring(3, 7)} ${digitsOnly.substring(7)}"
            return SmartEntity.Phone(
                displayNumber = display,
                dialNumber = digitsOnly,
                whatsAppDigits = wa,
                isEgypt = true,
                countryCode = "20",
                countryBadge = "مصر +20",
                nationalDigits = national
            )
        }

        // ── Tier 3: Country code present WITHOUT '+' (e.g. "965 5512 3456" or "966 55 123 4567" or "201012345678") ──
        for (profile in PROFILES_BY_CODE_DESC) {
            if (digitsOnly.startsWith(profile.dialCode)) {
                val rest = digitsOnly.substring(profile.dialCode.length)
                val normalized = if (profile.hasTrunkZero && rest.startsWith("0") && (rest.length - 1) in profile.nationalLengths) {
                    rest.substring(1)
                } else {
                    rest
                }
                if (normalized.length in profile.nationalLengths && matchesProfilePrefix(profile, normalized)) {
                    // Require either 3-digit dial code (965/966/971/974...), explicit Egyptian 2010..., or country context
                    val strongCode = profile.dialCode.length == 3 ||
                        (profile.dialCode == "20" && isEgyptianMobileLocal("0$normalized")) ||
                        detectedCountries.any { it.dialCode == profile.dialCode }
                    if (strongCode) {
                        return buildInternationalPhone(profile, normalized, "${profile.dialCode}$normalized")
                    }
                }
            }
        }

        // ── Tier 4: Context-Aware Local Number WITHOUT Country Code! (e.g. Kuwait 55123456 -> +965 5512 3456!) ──
        // Plain 8-digit numbers (no leading 0) are Gulf-style -> never force them into trunk-zero countries (Egypt/UK...)
        val orderedCountries = if (digitsOnly.length == 8 && !digitsOnly.startsWith("0")) {
            detectedCountries.filter { !it.hasTrunkZero }
        } else {
            detectedCountries
        }
        for (country in orderedCountries) {
            val national = extractNationalForProfile(digitsOnly, country)
            if (national != null) {
                // Keep Egyptian local format (02 / 03..09) directly dialable locally while WhatsApp gets +20
                if (country.dialCode == "20" && digitsOnly.startsWith("0") && isEgyptianLandlineLocal(digitsOnly)) {
                    return SmartEntity.Phone(
                        displayNumber = digitsOnly,
                        dialNumber = digitsOnly,
                        whatsAppDigits = "20$national",
                        isEgypt = true,
                        countryCode = "20",
                        countryBadge = "مصر +20",
                        nationalDigits = national
                    )
                }
                return buildInternationalPhone(country, national, "${country.dialCode}$national")
            }
        }

        // ── Tier 5: Context-Free High-Confidence National Formats (when no country word appeared on screen) ──
        // 5a. Egyptian Landline (02 + 8 digits = 10 digits, or 03..09 + 7 digits = 9 digits)
        if (isEgyptianLandlineLocal(digitsOnly)) {
            val national = digitsOnly.substring(1)
            return SmartEntity.Phone(
                displayNumber = digitsOnly,
                dialNumber = digitsOnly,
                whatsAppDigits = "20$national",
                isEgypt = true,
                countryCode = "20",
                countryBadge = "مصر +20",
                nationalDigits = national
            )
        }

        // 5b. Unambiguous KSA / UAE 05x mobile (10 digits starting with 05)
        if (digitsOnly.length == 10 && digitsOnly.startsWith("05")) {
            val sub = digitsOnly.substring(1, 3)
            val inferredCode = when (sub) {
                "52", "58" -> "971" // UAE exclusive prefixes
                "53", "57", "59" -> "966" // KSA exclusive prefixes
                else -> "966" // Default 050/054/055/056 -> KSA when no UAE context
            }
            val profile = PROFILE_BY_CODE[inferredCode]!!
            val national = digitsOnly.substring(1)
            return buildInternationalPhone(profile, national, "$inferredCode$national")
        }

        // 5c. Unambiguous Jordan mobile (077/078/079 -> 10 digits)
        if (digitsOnly.length == 10 && (digitsOnly.startsWith("077") || digitsOnly.startsWith("078") || digitsOnly.startsWith("079"))) {
            val profile = PROFILE_BY_CODE["962"]!!
            val national = digitsOnly.substring(1)
            return buildInternationalPhone(profile, national, "962$national")
        }

        // 5d. Unambiguous Iraq mobile (075/077/078/079 -> 11 digits)
        if (digitsOnly.length == 11 && (digitsOnly.startsWith("075") || digitsOnly.startsWith("077") || digitsOnly.startsWith("078") || digitsOnly.startsWith("079"))) {
            val profile = PROFILE_BY_CODE["964"]!!
            val national = digitsOnly.substring(1)
            return buildInternationalPhone(profile, national, "964$national")
        }

        // 5e. Unambiguous UK mobile (07[1-9]... -> 11 digits)
        if (digitsOnly.length == 11 && digitsOnly.startsWith("07") && digitsOnly[2] in '1'..'9') {
            val profile = PROFILE_BY_CODE["44"]!!
            val national = digitsOnly.substring(1)
            return buildInternationalPhone(profile, national, "44$national")
        }

        // 5f. Unambiguous Turkey mobile (05[0-5]... -> 11 digits)
        if (digitsOnly.length == 11 && digitsOnly.startsWith("05") && digitsOnly[2] in '0'..'5') {
            val profile = PROFILE_BY_CODE["90"]!!
            val national = digitsOnly.substring(1)
            return buildInternationalPhone(profile, national, "90$national")
        }

        // 5g. Formatted US/Canada number e.g. (555) 234-5678 or 555-234-5678
        if (digitsOnly.length == 10 && digitsOnly[0] in '2'..'9' && (trimmed.contains('-') || trimmed.contains('('))) {
            val profile = PROFILE_BY_CODE["1"]!!
            return buildInternationalPhone(profile, digitsOnly, "1$digitsOnly")
        }

        // ── Tier 6: ANY phone-like number on screen, even with NO country code and NO country hint ──
        val hasPhoneSeparator = trimmed.contains(' ') || trimmed.contains('-') || trimmed.contains('–') ||
            trimmed.contains('(') || trimmed.contains('.')
        val looksLikeStandalonePhone = hasPhoneLabelBefore || hasPhoneSeparator || digitsOnly.startsWith("0")

        // 6a. 8-digit Gulf number (Kuwait 5/6/9xxxxxxx, Qatar 3/5/6/7, Oman 7/9, Bahrain 3/6...) -> Kuwait first, user can switch
        if (digitsOnly.length == 8 && !digitsOnly.startsWith("0")) {
            val first = digitsOnly[0]
            val accepted = if (looksLikeStandalonePhone) first in "23456 79".replace(" ", "") else first in "569"
            if (accepted) {
                val candidates = listOfNotNull(
                    defaultProfile?.takeIf { !it.hasTrunkZero && 8 in it.nationalLengths },
                    PROFILE_BY_CODE["965"], PROFILE_BY_CODE["974"], PROFILE_BY_CODE["968"], PROFILE_BY_CODE["973"]
                )
                val profile = candidates.firstOrNull { matchesProfilePrefix(it, digitsOnly) } ?: candidates.last()
                return buildInternationalPhone(profile, digitsOnly, "${profile.dialCode}$digitsOnly")
                    .copy(needsCountryPick = true)
            }
        }

        // 6b. Longer local numbers: use the phone's own country (SIM / locale) if the number really fits its format
        if (digitsOnly.length in 9..13 && looksLikeStandalonePhone) {
            if (defaultProfile != null) {
                val national = extractNationalForProfile(digitsOnly, defaultProfile)
                if (national != null) {
                    return buildInternationalPhone(defaultProfile, national, "${defaultProfile.dialCode}$national")
                        .copy(needsCountryPick = true)
                }
            }
            // 6c. Unknown country: still show the number, with a 1-tap country picker (WhatsApp/Call after choosing)
            val pretty = if (digitsOnly.length >= 10) {
                "${digitsOnly.substring(0, 3)} ${digitsOnly.substring(3, 6)} ${digitsOnly.substring(6)}"
            } else {
                digitsOnly
            }
            return SmartEntity.Phone(
                displayNumber = pretty,
                dialNumber = digitsOnly,
                whatsAppDigits = digitsOnly,
                isEgypt = false,
                countryCode = "",
                countryBadge = "اختر الدولة",
                nationalDigits = digitsOnly,
                needsCountryPick = true
            )
        }

        return null
    }

    private fun profileForIso(iso: String?): CountryPhoneProfile? {
        var code = iso?.trim()?.lowercase(Locale.ROOT) ?: return null
        if (code.isEmpty()) return null
        if (code == "gb") code = "uk"
        return COUNTRY_PROFILES.firstOrNull { code in it.ccTlds }
    }

    private fun extractNationalForProfile(digitsOnly: String, profile: CountryPhoneProfile): String? {
        // Case A: Exact national length without trunk zero (e.g. Kuwait 55123456 = 8 digits, Saudi 551234567 = 9 digits)
        if (digitsOnly.length in profile.nationalLengths && matchesProfilePrefix(profile, digitsOnly)) {
            return digitsOnly
        }
        // Case B: Local length WITH leading trunk zero (e.g. Saudi 0551234567 = 10 digits -> 551234567)
        if (profile.hasTrunkZero && digitsOnly.startsWith("0")) {
            val stripped = digitsOnly.substring(1)
            if (stripped.length in profile.nationalLengths && matchesProfilePrefix(profile, stripped)) {
                return stripped
            }
        }
        return null
    }

    private fun matchesProfilePrefix(profile: CountryPhoneProfile, national: String): Boolean {
        return profile.validNationalPrefixes.any { national.startsWith(it) }
    }

    private fun buildInternationalPhone(
        profile: CountryPhoneProfile,
        national: String,
        fullDigits: String
    ): SmartEntity.Phone {
        val groupedNational = when (national.length) {
            8 -> "${national.substring(0, 4)} ${national.substring(4)}"
            9 -> "${national.substring(0, 2)} ${national.substring(2, 5)} ${national.substring(5)}"
            10 -> "${national.substring(0, 3)} ${national.substring(3, 6)} ${national.substring(6)}"
            else -> national
        }
        val display = "+${profile.dialCode} $groupedNational"
        val isEg = profile.dialCode == "20"
        return SmartEntity.Phone(
            displayNumber = display,
            dialNumber = "+$fullDigits",
            whatsAppDigits = fullDigits,
            isEgypt = isEg,
            countryCode = profile.dialCode,
            countryBadge = "${profile.nameAr} +${profile.dialCode}",
            nationalDigits = national
        )
    }

    private fun canonicalUrlKey(url: String): String {
        return url.lowercase(Locale.ROOT)
            .removePrefix("https://")
            .removePrefix("http://")
            .removePrefix("www.")
            .removePrefix("m.")
            .removeSuffix("/")
    }

    private fun unwrapSplitUrls(input: String): String {
        val lines = input.split('\n')
        if (lines.size <= 1) return input
        val sb = StringBuilder(input.length)
        var i = 0
        while (i < lines.size) {
            var cur = lines[i].trimEnd('\r')
            while (i + 1 < lines.size) {
                val next = lines[i + 1].trim()
                val curTrim = cur.trimEnd()
                val endsInUrl = curTrim.contains("http://", true) ||
                    curTrim.contains("https://", true) ||
                    curTrim.contains("www.", true)
                val lastToken = curTrim.substringAfterLast(' ')
                val lastTokenIsUrl = lastToken.startsWith("http://", true) ||
                    lastToken.startsWith("https://", true) ||
                    lastToken.startsWith("www.", true)
                val nextLooksLikeUrlContinuation = next.isNotEmpty() &&
                    !next.contains(' ') &&
                    !next.startsWith("http://", true) &&
                    !next.startsWith("https://", true) &&
                    !next.startsWith("www.", true) &&
                    next.all { it.isLetterOrDigit() || it in "/-_?=&%.#~+:" } &&
                    (lastToken.endsWith("/") || lastToken.endsWith("-") || lastToken.endsWith("_") ||
                        lastToken.endsWith("?") || lastToken.endsWith("=") || lastToken.endsWith("&") ||
                        next.startsWith("/") || next.startsWith("?") || next.startsWith("&"))
                if (endsInUrl && lastTokenIsUrl && nextLooksLikeUrlContinuation) {
                    cur = curTrim + next
                    i++
                } else {
                    break
                }
            }
            if (sb.isNotEmpty()) sb.append('\n')
            sb.append(cur)
            i++
        }
        return sb.toString()
    }

    private fun isEgyptianMobileLocal(d: String): Boolean {
        return d.length == 11 && (
            d.startsWith("010") ||
                d.startsWith("011") ||
                d.startsWith("012") ||
                d.startsWith("015")
            )
    }

    private fun isEgyptianLandlineLocal(d: String): Boolean {
        if (d.length == 10 && d.startsWith("02")) return true
        if (d.length == 9 && d[0] == '0' && d[1] in '3'..'9') return true
        return false
    }

    private fun mapCurrencyCode(raw: String): String? {
        val clean = raw.trim().uppercase(Locale.ROOT)
        return when {
            clean == "$" || clean == "US$" || clean == "USD" || raw.contains("دولار") -> "USD"
            clean == "€" || clean == "EUR" || raw.contains("يورو") -> "EUR"
            clean == "£" || clean == "GBP" -> "GBP"
            clean == "SAR" || raw.contains("ريال سعودي") || (raw.contains("ريال") && !raw.contains("قطري") && !raw.contains("عماني")) -> "SAR"
            clean == "QAR" || raw.contains("ريال قطري") -> "QAR"
            clean == "OMR" || raw.contains("ريال عماني") -> "OMR"
            clean == "AED" || raw.contains("درهم") -> "AED"
            clean == "KWD" || clean == "KD" || clean == "د.ك" || raw.contains("دينار كويتي") || (raw.contains("دينار") && !raw.contains("بحريني") && !raw.contains("أردني")) -> "KWD"
            clean == "BHD" || raw.contains("دينار بحريني") -> "BHD"
            clean == "JOD" || raw.contains("دينار أردني") -> "JOD"
            else -> null
        }
    }

    private fun formatEgpAmount(egp: Double): String {
        val nf = NumberFormat.getNumberInstance(Locale.US)
        nf.maximumFractionDigits = if (egp >= 100.0) 0 else 1
        return "${nf.format(egp)} ج.م"
    }
}
