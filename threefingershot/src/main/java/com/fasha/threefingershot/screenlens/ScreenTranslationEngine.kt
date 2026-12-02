package com.fasha.threefingershot.screenlens

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.ConnectionPool
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONArray
import java.io.IOException
import java.util.Collections
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

enum class TranslationEngineMode {
    ONLINE,
    OFFLINE,
    CACHED
}

data class BatchTranslationResult(
    val translations: Map<Int, String>,
    val mode: TranslationEngineMode
)

/**
 * Rocket-fast Hybrid Online + Offline Translation Engine:
 * - Parallel DNS/TLS preconnect while screenshot + OCR are running (0ms connect latency!)
 * - Single HTTP/2 POST batch for ALL blocks on screen using non-numeric delimiter (§§§) that
 *   Google Translate never converts to Arabic numerals (1 round-trip ≈ 150-240ms instead of 15 calls!)
 * - Preserves bullet points & list prefixes cleanly outside translation
 * - Instant 0ms LRU cache (especially blazing fast while scrolling long posts!)
 * - Automatic ML Kit On-Device Offline fallback (EN -> AR) when offline.
 */
class ScreenTranslationEngine(private val context: Context) {

    private val appContext = context.applicationContext
    private val translatorMutex = Mutex()
    private var offlineTranslator: Translator? = null
    @Volatile private var offlineModelReady = false
    @Volatile private var isClosed = false
    @Volatile private var lastNetworkFailureMs = 0L

    private val cache: MutableMap<String, String> = Collections.synchronizedMap(
        object : LinkedHashMap<String, String>(192, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?): Boolean = size > 450
        }
    )

    /** Warms up TCP + TLS + HTTP/2 socket in parallel with screenshot + OCR so translation starts at 0ms connect! */
    fun preconnectAsync() {
        if (!isNetworkConnected()) return
        try {
            val req = Request.Builder()
                .url("https://translate.googleapis.com/generate_204")
                .head()
                .build()
            sharedHttpClient.newCall(req).enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) = Unit
                override fun onResponse(call: Call, response: Response) {
                    try { response.close() } catch (_: Throwable) {}
                }
            })
        } catch (_: Throwable) {}
    }

    /**
     * Downloads the EN->AR offline model ONCE (tracked in SharedPreferences) and immediately closes
     * the temporary native Translator so ZERO MB of offline native RAM is held while online!
     */
    suspend fun warmOfflineModelInBackground() = withContext(Dispatchers.IO) {
        if (isClosed || offlineModelReady || !isNetworkConnected()) return@withContext
        val prefs = appContext.getSharedPreferences("fasha_smart_lens_prefs", Context.MODE_PRIVATE)
        if (prefs.getBoolean("offline_en_ar_ready", false)) {
            offlineModelReady = true
            return@withContext
        }
        val tempTranslator = try {
            Translation.getClient(
                TranslatorOptions.Builder()
                    .setSourceLanguage(TranslateLanguage.ENGLISH)
                    .setTargetLanguage(TranslateLanguage.ARABIC)
                    .build()
            )
        } catch (_: Throwable) {
            return@withContext
        }
        try {
            // Require Wi-Fi for silent background pre-warming so mobile data is NEVER burned unexpectedly!
            val conditions = DownloadConditions.Builder().requireWifi().build()
            val ok = withTimeoutOrNull(25_000L) {
                suspendCancellableCoroutine<Boolean> { cont ->
                    tempTranslator.downloadModelIfNeeded(conditions)
                        .addOnSuccessListener { if (cont.isActive) cont.resume(true) }
                        .addOnFailureListener { if (cont.isActive) cont.resume(false) }
                        .addOnCanceledListener { if (cont.isActive) cont.resume(false) }
                }
            } == true
            if (ok) {
                offlineModelReady = true
                prefs.edit().putBoolean("offline_en_ar_ready", true).apply()
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
        } finally {
            try { tempTranslator.close() } catch (_: Throwable) {}
        }
    }

    suspend fun translateBlocksToArabic(blocks: List<OcrTextBlock>): BatchTranslationResult {
        if (blocks.isEmpty()) {
            return BatchTranslationResult(emptyMap(), TranslationEngineMode.CACHED)
        }

        val resolved = LinkedHashMap<Int, String>(blocks.size)
        val pending = mutableListOf<OcrTextBlock>()

        for (b in blocks) {
            val core = b.translatableCore
            val cached = cache[core]
            if (cached != null && isValidTranslation(core, cached)) {
                resolved[b.id] = attachAffixes(b.leadingPrefix, restoreTrailingPunctuation(core, cached), b.trailingSuffix)
            } else {
                pending.add(b)
            }
        }

        if (pending.isEmpty()) {
            return BatchTranslationResult(resolved, TranslationEngineMode.CACHED)
        }

        val networkAllowed = isNetworkConnected() &&
            (System.currentTimeMillis() - lastNetworkFailureMs > NETWORK_COOLDOWN_MS)

        // Tier 1: Single-Round-Trip HTTP/2 POST Batch Online Translation
        if (networkAllowed) {
            val onlineMap = translateBatchOnline(pending)
            if (onlineMap.isNotEmpty()) {
                for (b in pending) {
                    val tr = onlineMap[b.id]
                    if (!tr.isNullOrBlank()) {
                        resolved[b.id] = attachAffixes(b.leadingPrefix, restoreTrailingPunctuation(b.translatableCore, tr), b.trailingSuffix)
                    }
                }
                var stillMissing = pending.filter { !resolved.containsKey(it.id) }
                if (stillMissing.isNotEmpty()) {
                    // Explicitly retry any blocks dropped by batch delimiter splitting via direct single POSTs ("en" + "auto")
                    val directRetry = retryMissingBlocksIndividuallyOnline(stillMissing)
                    for (b in stillMissing) {
                        val tr = directRetry[b.id]
                        if (!tr.isNullOrBlank()) {
                            resolved[b.id] = attachAffixes(b.leadingPrefix, restoreTrailingPunctuation(b.translatableCore, tr), b.trailingSuffix)
                        }
                    }
                    stillMissing = pending.filter { !resolved.containsKey(it.id) }
                }
                if (stillMissing.isEmpty()) {
                    return BatchTranslationResult(resolved, TranslationEngineMode.ONLINE)
                }
                val offlineFill = translateBlocksOffline(stillMissing)
                for (b in stillMissing) {
                    val tr = offlineFill[b.id]
                    if (!tr.isNullOrBlank()) {
                        resolved[b.id] = attachAffixes(b.leadingPrefix, restoreTrailingPunctuation(b.translatableCore, tr), b.trailingSuffix)
                    }
                }
                return BatchTranslationResult(resolved, TranslationEngineMode.ONLINE)
            } else if (!isNetworkConnected()) {
                lastNetworkFailureMs = System.currentTimeMillis()
            }
        }

        // Tier 2: Offline On-Device ML Kit Translator (EN -> AR)
        val offlineMap = translateBlocksOffline(pending)
        for (b in pending) {
            val tr = offlineMap[b.id]
            if (!tr.isNullOrBlank()) {
                resolved[b.id] = attachAffixes(b.leadingPrefix, restoreTrailingPunctuation(b.translatableCore, tr), b.trailingSuffix)
            }
        }
        return BatchTranslationResult(resolved, TranslationEngineMode.OFFLINE)
    }

    private fun attachAffixes(prefix: String, translated: String, suffix: String = ""): String {
        val polished = polishArabicTranslation(translated)
        val withPrefix = if (prefix.isEmpty()) {
            polished
        } else {
            val clean = polished.trimStart()
            // Avoid doubling if translation already begins with a bullet
            if (prefix.trim() == "•" && (clean.startsWith("•") || clean.startsWith("-"))) {
                clean
            } else {
                "$prefix$clean"
            }
        }
        val cleanSuffix = suffix.trim()
        if (cleanSuffix.isEmpty() || withPrefix.endsWith(cleanSuffix)) return withPrefix
        return "$withPrefix $cleanSuffix"
    }

    internal fun polishArabicTranslation(raw: String): String = Companion.polishArabicTranslation(raw)

    internal fun detectOptimalSourceLang(blocks: List<OcrTextBlock>): String =
        Companion.detectOptimalSourceLang(blocks.map { it.translatableCore })

    internal fun isValidTranslation(original: String, translated: String): Boolean =
        Companion.isValidTranslation(original, translated)

    private suspend fun translateBatchOnline(blocks: List<OcrTextBlock>): Map<Int, String> = withContext(Dispatchers.IO) {
        val result = LinkedHashMap<Int, String>(blocks.size)
        // POST body supports up to ~3800 chars cleanly -> almost every phone screen fits in ONE single request!
        val chunks = mutableListOf<MutableList<OcrTextBlock>>()
        var current = mutableListOf<OcrTextBlock>()
        var currentLen = 0
        for (b in blocks) {
            val addLen = b.translatableCore.length + 8
            if (current.isNotEmpty() && currentLen + addLen > 3600) {
                chunks.add(current)
                current = mutableListOf()
                currentLen = 0
            }
            current.add(b)
            currentLen += addLen
        }
        if (current.isNotEmpty()) chunks.add(current)

        coroutineScope {
            val jobs = chunks.map { chunk ->
                val chunkLang = detectOptimalSourceLang(chunk)
                async { translateChunkOnline(chunk, chunkLang) }
            }
            for (chunkMap in jobs.awaitAll()) {
                result.putAll(chunkMap)
            }
        }
        result
    }

    internal fun normalizeBeforeTranslate(raw: String): String = Companion.normalizeBeforeTranslate(raw)

    private suspend fun retryMissingBlocksIndividuallyOnline(missing: List<OcrTextBlock>): Map<Int, String> =
        withContext(Dispatchers.IO) {
            val out = LinkedHashMap<Int, String>(missing.size)
            val sem = Semaphore(6)
            coroutineScope {
                missing.map { b ->
                    async {
                        sem.withPermit {
                            val lang = detectOptimalSourceLang(listOf(b))
                            val tr = translateSingleBlockOnline(b, lang)
                            if (!tr.isNullOrBlank() && isValidTranslation(b.translatableCore, tr)) b to tr else null
                        }
                    }
                }.awaitAll().forEach { pair ->
                    if (pair != null) {
                        cache[pair.first.translatableCore] = pair.second
                        out[pair.first.id] = pair.second
                    }
                }
            }
            out
        }

    private suspend fun requestValidatedOnline(raw: String, normalized: String, sourceLang: String): String? {
        val gtx = requestGoogleTranslatePost(normalized, sourceLang)
        if (!gtx.isNullOrBlank() && isValidTranslation(raw, gtx) && !hasPartialUntranslatedEnglish(raw, gtx)) {
            return gtx
        }
        val c5 = requestClients5Post(normalized, sourceLang)
        if (!c5.isNullOrBlank() && isValidTranslation(raw, c5) && !hasPartialUntranslatedEnglish(raw, c5)) {
            return c5
        }
        return when {
            !gtx.isNullOrBlank() && isValidTranslation(raw, gtx) -> gtx
            !c5.isNullOrBlank() && isValidTranslation(raw, c5) -> c5
            else -> null
        }
    }

    private suspend fun translateSingleBlockOnline(b: OcrTextBlock, sourceLang: String): String? {
        val raw = b.translatableCore
        // If mixed Arabic + Latin appeared in the same block (e.g. repaired via Accessibility hint),
        // translate ONLY non-Arabic segments so existing Arabic words stay 100% untouched!
        if (containsArabicScript(raw)) {
            return translateMixedArabicLatinOnline(raw, sourceLang)
        }
        val normalized = normalizeBeforeTranslate(raw)
        val first = requestValidatedOnline(raw, normalized, sourceLang)
        if (!first.isNullOrBlank() && !hasPartialUntranslatedEnglish(raw, first)) {
            return first
        }
        val altLang = if (sourceLang == "en") "auto" else "en"
        val altRetry = requestValidatedOnline(raw, normalized, altLang)
        if (!altRetry.isNullOrBlank()) {
            if (!hasPartialUntranslatedEnglish(raw, altRetry)) return altRetry
            if (first.isNullOrBlank() ||
                countUntranslatedEnglishWords(raw, altRetry) < countUntranslatedEnglishWords(raw, first)
            ) {
                return altRetry
            }
        }
        return first
    }

    private suspend fun translateMixedArabicLatinOnline(raw: String, sourceLang: String): String? {
        val segments = splitMixedArabicAndLatinRuns(raw)
        if (segments.none { !it.second && it.first.any { c -> c.isLetter() } }) return raw
        val altLang = if (sourceLang == "en") "auto" else "en"
        val out = StringBuilder(raw.length + 16)
        for ((part, isArabicRun) in segments) {
            if (isArabicRun || part.none { it in 'A'..'Z' || it in 'a'..'z' }) {
                out.append(part)
            } else {
                val leadWs = part.takeWhile { it.isWhitespace() }
                val trailWs = part.takeLastWhile { it.isWhitespace() }
                val core = part.trim()
                if (core.isEmpty()) {
                    out.append(part)
                } else {
                    val norm = normalizeBeforeTranslate(core)
                    val tr = requestValidatedOnline(core, norm, sourceLang)
                        ?: requestValidatedOnline(core, norm, altLang)
                        ?: core
                    out.append(leadWs).append(restoreTrailingPunctuation(core, tr)).append(trailWs)
                }
            }
        }
        return out.toString().trim().takeIf { it.isNotEmpty() }
    }

    private suspend fun translateChunkOnline(
        chunk: List<OcrTextBlock>,
        sourceLang: String,
        splitDepth: Int = 0
    ): Map<Int, String> {
        if (chunk.size == 1) {
            val b = chunk[0]
            val tr = translateSingleBlockOnline(b, sourceLang)
            return if (!tr.isNullOrBlank()) {
                cache[b.translatableCore] = tr
                mapOf(b.id to tr)
            } else {
                emptyMap()
            }
        }

        val canBatch = chunk.none { it.translatableCore.contains('§') || containsArabicScript(it.translatableCore) }
        if (canBatch) {
            // Double-newline around non-numeric delimiter (§§§) stops Google's sentence tokenizer from merging adjacent UI labels!
            val joined = chunk.joinToString("\n\n$BATCH_MARKER\n\n") {
                normalizeBeforeTranslate(it.translatableCore.replace('\n', ' '))
            }
            val translatedJoined = requestGoogleTranslateOnline(joined, sourceLang)
            if (!translatedJoined.isNullOrBlank()) {
                val parts = translatedJoined.split(BATCH_SPLIT_REGEX).map { it.replace("§", "").trim() }
                if (parts.size == chunk.size && parts.all { it.isNotEmpty() }) {
                    val map = LinkedHashMap<Int, String>(chunk.size)
                    val retryNeeded = mutableListOf<OcrTextBlock>()
                    for (i in chunk.indices) {
                        val b = chunk[i]
                        val tr = parts[i]
                        if (isValidTranslation(b.translatableCore, tr) && !hasPartialUntranslatedEnglish(b.translatableCore, tr)) {
                            cache[b.translatableCore] = tr
                            map[b.id] = tr
                        } else {
                            retryNeeded.add(b)
                        }
                    }
                    if (retryNeeded.isNotEmpty()) {
                        coroutineScope {
                            retryNeeded.map { b ->
                                async {
                                    val alt = if (sourceLang == "en") "auto" else "en"
                                    val tr = translateSingleBlockOnline(b, alt)
                                    if (!tr.isNullOrBlank() && isValidTranslation(b.translatableCore, tr)) b to tr else null
                                }
                            }.awaitAll().forEach { pair ->
                                if (pair != null) {
                                    cache[pair.first.translatableCore] = pair.second
                                    map[pair.first.id] = pair.second
                                }
                            }
                        }
                    }
                    if (map.isNotEmpty()) return map
                } else if (chunk.size >= 4 && splitDepth < 2) {
                    // O(log N) parallel binary split on warm HTTP/2 socket (~160ms instead of 18 individual calls!)
                    val mid = chunk.size / 2
                    val left = chunk.subList(0, mid)
                    val right = chunk.subList(mid, chunk.size)
                    val merged = LinkedHashMap<Int, String>(chunk.size)
                    coroutineScope {
                        val lJob = async { translateChunkOnline(left, sourceLang, splitDepth + 1) }
                        val rJob = async { translateChunkOnline(right, sourceLang, splitDepth + 1) }
                        merged.putAll(lJob.await())
                        merged.putAll(rJob.await())
                    }
                    if (merged.isNotEmpty()) return merged
                }
            }
        }

        // Fast HTTP/2 multiplexed fallback (concurrency = 8 on the warm socket)
        val fallbackMap = LinkedHashMap<Int, String>(chunk.size)
        val sem = Semaphore(8)
        coroutineScope {
            val pairs = chunk.map { b ->
                async {
                    sem.withPermit {
                        val tr = translateSingleBlockOnline(b, sourceLang)
                        if (!tr.isNullOrBlank()) b to tr else null
                    }
                }
            }.awaitAll()
            for (pair in pairs) {
                if (pair != null) {
                    cache[pair.first.translatableCore] = pair.second
                    fallbackMap[pair.first.id] = pair.second
                }
            }
        }
        return fallbackMap
    }

    private suspend fun requestGoogleTranslateOnline(text: String, sourceLang: String = "auto"): String? {
        return requestGoogleTranslatePost(text, sourceLang)
            ?: requestClients5Post(text, sourceLang)
    }

    private suspend fun requestClients5Post(text: String, sourceLang: String = "auto"): String? {
        return try {
            val formBody = FormBody.Builder()
                .add("q", text)
                .build()
            val req = Request.Builder()
                .url("https://clients5.google.com/translate_a/t?client=dict-chrome-ex&sl=$sourceLang&tl=ar")
                .header("User-Agent", "Mozilla/5.0 (Linux; Android 15) AppleWebKit/537.36")
                .post(formBody)
                .build()
            val body = executeCancellable(req) ?: return null
            val arr = JSONArray(body)
            val sb = StringBuilder()
            val len = arr.length()
            for (i in 0 until len) {
                val item = arr.opt(i)
                if (item is JSONArray) {
                    val piece = item.optString(0, "")
                    if (piece.isNotEmpty() && piece != "null") {
                        if (sb.isNotEmpty()) sb.append(' ')
                        sb.append(piece)
                    }
                } else if (item is String) {
                    val isTrailingLang = (len == 2 && i == 1 && item.length in 2..5 && item.all { it in 'a'..'z' || it == '-' })
                    if (!isTrailingLang && item.isNotBlank() && item != "null") {
                        if (sb.isNotEmpty()) sb.append(' ')
                        sb.append(item)
                    }
                }
            }
            sb.toString().trim().takeIf { it.isNotEmpty() }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            null
        }
    }

    private suspend fun requestGoogleTranslatePost(text: String, sourceLang: String = "auto"): String? {
        return try {
            val formBody = FormBody.Builder()
                .add("q", text)
                .build()
            val req = Request.Builder()
                .url("https://translate.googleapis.com/translate_a/single?client=gtx&sl=$sourceLang&tl=ar&dt=t")
                .header("User-Agent", "Mozilla/5.0 (Linux; Android 15)")
                .post(formBody)
                .build()
            val body = executeCancellable(req) ?: return null
            val outer = JSONArray(body)
            val segments = outer.optJSONArray(0) ?: return null
            val sb = StringBuilder()
            for (i in 0 until segments.length()) {
                val seg = segments.optJSONArray(i) ?: continue
                val piece = seg.optString(0, "")
                if (piece.isNotEmpty() && piece != "null") {
                    sb.append(piece)
                }
            }
            sb.toString().trim().takeIf { it.isNotEmpty() }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            null
        }
    }

    private suspend fun translateBlocksOffline(blocks: List<OcrTextBlock>): Map<Int, String> = withContext(Dispatchers.IO) {
        if (isClosed || !ensureOfflineTranslatorReady()) return@withContext emptyMap()
        val out = LinkedHashMap<Int, String>(blocks.size)
        for (b in blocks) {
            if (isClosed) break
            val tr = translateOneOffline(normalizeBeforeTranslate(b.translatableCore))
            if (!tr.isNullOrBlank() && isValidTranslation(b.translatableCore, tr)) {
                cache[b.translatableCore] = tr
                out[b.id] = tr
            }
        }
        out
    }

    private suspend fun ensureOfflineTranslatorReady(): Boolean {
        if (isClosed) return false
        return translatorMutex.withLock {
            if (isClosed) {
                closeOfflineTranslatorLocked()
                return@withLock false
            }
            if (offlineModelReady && offlineTranslator != null) return@withLock true
            try {
                val translator = offlineTranslator ?: Translation.getClient(
                    TranslatorOptions.Builder()
                        .setSourceLanguage(TranslateLanguage.ENGLISH)
                        .setTargetLanguage(TranslateLanguage.ARABIC)
                        .build()
                ).also { offlineTranslator = it }
                // Active user-initiated fallback: allow cellular or Wi-Fi so mobile-data users are never stranded
                val conditions = DownloadConditions.Builder().build()
                val timeoutMs = if (isNetworkConnected()) 10_000L else 2_200L
                val ok = withTimeoutOrNull(timeoutMs) {
                    suspendCancellableCoroutine<Boolean> { cont ->
                        translator.downloadModelIfNeeded(conditions)
                            .addOnSuccessListener { if (cont.isActive) cont.resume(true) }
                            .addOnFailureListener { if (cont.isActive) cont.resume(false) }
                            .addOnCanceledListener { if (cont.isActive) cont.resume(false) }
                    }
                } == true
                if (isClosed) {
                    closeOfflineTranslatorLocked()
                    return@withLock false
                }
                offlineModelReady = ok
                if (ok) {
                    appContext.getSharedPreferences("fasha_smart_lens_prefs", Context.MODE_PRIVATE)
                        .edit().putBoolean("offline_en_ar_ready", true).apply()
                }
                ok
            } catch (ce: CancellationException) {
                if (isClosed) closeOfflineTranslatorLocked()
                throw ce
            } catch (_: Throwable) {
                if (isClosed) closeOfflineTranslatorLocked()
                offlineModelReady = false
                false
            }
        }
    }

    private suspend fun translateOneOffline(text: String): String? {
        if (isClosed) return null
        return translatorMutex.withLock {
            if (isClosed) {
                closeOfflineTranslatorLocked()
                return@withLock null
            }
            val translator = offlineTranslator ?: return@withLock null
            try {
                suspendCancellableCoroutine<String?> { cont ->
                    translator.translate(text)
                        .addOnSuccessListener { translated ->
                            if (cont.isActive) cont.resume(translated?.trim())
                        }
                        .addOnFailureListener {
                            if (cont.isActive) cont.resume(null)
                        }
                        .addOnCanceledListener {
                            if (cont.isActive) cont.resume(null)
                        }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                null
            } finally {
                if (isClosed) closeOfflineTranslatorLocked()
            }
        }
    }

    private suspend fun executeCancellable(request: Request): String? =
        suspendCancellableCoroutine { cont ->
            val call = sharedHttpClient.newCall(request)
            cont.invokeOnCancellation {
                try { call.cancel() } catch (_: Exception) {}
            }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (cont.isActive) cont.resumeWithException(e)
                }

                override fun onResponse(call: Call, response: Response) {
                    try {
                        response.use { r ->
                            if (!r.isSuccessful) {
                                if (cont.isActive) cont.resume(null)
                            } else {
                                val text = r.body?.string()
                                if (cont.isActive) cont.resume(text)
                            }
                        }
                    } catch (t: Throwable) {
                        if (cont.isActive) cont.resumeWithException(t)
                    }
                }
            })
        }

    private fun isNetworkConnected(): Boolean {
        return try {
            val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return true
            val net = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(net) ?: return false
            // Do NOT require NET_CAPABILITY_VALIDATED (often false on VPNs, AdGuard, dual-SIM, and XOS!)
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        } catch (_: Throwable) {
            true
        }
    }

    private fun closeOfflineTranslatorLocked() {
        try { offlineTranslator?.close() } catch (_: Throwable) {}
        offlineTranslator = null
        offlineModelReady = false
    }

    fun close() {
        isClosed = true
        if (translatorMutex.tryLock()) {
            try {
                closeOfflineTranslatorLocked()
            } finally {
                translatorMutex.unlock()
            }
        } else {
            offlineModelReady = false
        }
        try { sharedHttpClient.connectionPool.evictAll() } catch (_: Throwable) {}
    }

    companion object {
        private const val NETWORK_COOLDOWN_MS = 8_000L
        private const val BATCH_MARKER = "§§§"
        private val BATCH_SPLIT_REGEX = Regex("""\s*§\s*§\s*§\s*""")
        private val SHORT_MIN_AGO_REGEX = Regex("""\b(\d+)\s*m\s+ago\b""", RegexOption.IGNORE_CASE)
        private val SHORT_HOUR_AGO_REGEX = Regex("""\b(\d+)\s*h\s+ago\b""", RegexOption.IGNORE_CASE)
        private val SHORT_DAY_AGO_REGEX = Regex("""\b(\d+)\s*d\s+ago\b""", RegexOption.IGNORE_CASE)
        private val SHORT_WEEK_AGO_REGEX = Regex("""\b(\d+)\s*w\s+ago\b""", RegexOption.IGNORE_CASE)
        private val SHORT_SEC_AGO_REGEX = Regex("""\b(\d+)\s*s\s+ago\b""", RegexOption.IGNORE_CASE)
        private val SEEN_SHORT_MIN_REGEX = Regex("""\bSeen\s+(\d+)\s*m\b""", RegexOption.IGNORE_CASE)

        /** Cleans minor machine-translation punctuation artifacts while preserving all arrows, colons, brackets, and marks. */
        internal fun polishArabicTranslation(raw: String): String {
            return raw.trim()
                .replace(" ,", "،")
                .replace(" ?", "؟")
                .replace(" ;", "؛")
                .replace(" :", ":")
                .replace(" .", ".")
                .replace(" !", "!")
                .replace("( ", "(")
                .replace(" )", ")")
                .replace(Regex("\\s{2,}"), " ")
        }

        internal fun containsArabicScript(text: String): Boolean {
            for (ch in text) {
                if (ch in '\u0600'..'\u06FF' || ch in '\u0750'..'\u077F') return true
            }
            return false
        }

        internal fun splitMixedArabicAndLatinRuns(input: String): List<Pair<String, Boolean>> {
            val runs = ArrayList<Pair<String, Boolean>>(4)
            var i = 0
            while (i < input.length) {
                val isArStart = input[i] in '\u0600'..'\u06FF' || input[i] in '\u0750'..'\u077F'
                if (isArStart) {
                    val start = i
                    i++
                    while (i < input.length) {
                        val c = input[i]
                        if (c in '\u0600'..'\u06FF' || c in '\u0750'..'\u077F') {
                            i++
                        } else if (c.isWhitespace() || c in setOf('،', '؛', '؟')) {
                            // Keep spaces/Arabic punctuation inside the Arabic run if followed by more Arabic
                            var look = i + 1
                            while (look < input.length && input[look].isWhitespace()) look++
                            if (look < input.length && (input[look] in '\u0600'..'\u06FF' || input[look] in '\u0750'..'\u077F')) {
                                i++
                            } else {
                                break
                            }
                        } else {
                            break
                        }
                    }
                    runs.add(input.substring(start, i) to true)
                } else {
                    val start = i
                    i++
                    while (i < input.length && input[i] !in '\u0600'..'\u06FF' && input[i] !in '\u0750'..'\u077F') {
                        i++
                    }
                    runs.add(input.substring(start, i) to false)
                }
            }
            return runs
        }

        /**
         * Preserves matching outer brackets/quotes AND all meaningful trailing punctuation
         * (`...`/`…`, `?!`, `!!`, `:`, `?`/`؟`, `!`, `;`/`؛`, `,`/`،`, `.`) faithfully if MT dropped them.
         */
        internal fun restoreTrailingPunctuation(original: String, translated: String): String {
            val orig = original.trim()
            var tr = translated.trim()
            if (orig.isEmpty() || tr.isEmpty()) return tr

            // 1. Preserve matching outer wrappers if MT dropped them: (...), [...], "...", “...”, «...»
            val wrapperPairs = listOf(
                '(' to ')',
                '[' to ']',
                '"' to '"',
                '\u201C' to '\u201D',
                '«' to '»'
            )
            for ((openCh, closeCh) in wrapperPairs) {
                if (orig.length >= 3 && orig.first() == openCh && orig.last() == closeCh) {
                    val hasWrapper = tr.first() == openCh && tr.last() == closeCh
                    if (!hasWrapper) {
                        val stripped = tr.trimStart(openCh, '"', '\u201C', '«').trimEnd(closeCh, '"', '\u201D', '»').trim()
                        if (stripped.isNotEmpty()) {
                            return "$openCh$stripped$closeCh"
                        }
                    }
                    return tr
                }
            }

            // 2. Preserve trailing punctuation faithfully
            val lastOrig = orig.last()
            val lastTr = tr.last()
            val origLower = orig.lowercase()
            val endsWithAbbrev = origLower.endsWith("mr.") || origLower.endsWith("mrs.") ||
                origLower.endsWith("ms.") || origLower.endsWith("dr.") || origLower.endsWith("st.") ||
                origLower.endsWith("vs.") || origLower.endsWith("etc.") || origLower.endsWith("e.g.") ||
                origLower.endsWith("i.e.")
            return when {
                (orig.endsWith("...") || orig.endsWith("…")) && !tr.endsWith("...") && !tr.endsWith("…") -> "$tr…"
                (orig.endsWith("?!") || orig.endsWith("!?")) && !tr.endsWith("؟!") && !tr.endsWith("?!") && !tr.endsWith("!?") ->
                    "${tr.trimEnd('؟', '?', '!') }؟!"
                orig.endsWith("!!") && !tr.endsWith("!!") -> "${tr.trimEnd('!')}!!"
                lastOrig == ':' && lastTr != ':' -> "$tr:"
                lastOrig == '?' && lastTr != '؟' && lastTr != '?' -> "$tr؟"
                lastOrig == '!' && lastTr != '!' -> "$tr!"
                lastOrig == ';' && lastTr != '؛' && lastTr != ';' -> "$tr؛"
                lastOrig == ',' && lastTr != '،' && lastTr != ',' -> "$tr،"
                lastOrig == '.' && !orig.endsWith("...") && !endsWithAbbrev &&
                    lastTr !in setOf('.', '؟', '!', '…', ':', '؛', '،') -> "$tr."
                else -> tr
            }
        }

        /**
         * Uses explicit `sl=en` ONLY when the chunk is pure ASCII English (0 accented/foreign letters),
         * otherwise uses `sl=auto` so French/German/Spanish/Turkish/CJK/Russian screens translate accurately!
         */
        internal fun detectOptimalSourceLang(texts: List<String>): String {
            var asciiLatin = 0
            var accentedOrOther = 0
            for (text in texts) {
                for (ch in text) {
                    when {
                        ch in 'A'..'Z' || ch in 'a'..'z' -> asciiLatin++
                        ch.isLetter() -> accentedOrOther++
                    }
                }
            }
            return if (asciiLatin >= 2 && accentedOrOther == 0) "en" else "auto"
        }

        private val PRESERVED_LATIN_BRANDS = setOf(
            "whatsapp", "youtube", "facebook", "instagram", "tiktok", "snapchat", "telegram",
            "iphone", "ipad", "ipod", "ios", "macos", "android", "google", "chrome", "gmail",
            "wi-fi", "wifi", "bluetooth", "instapay", "vodafone", "etisalat", "orange", "uber",
            "indriver", "amazon", "noon", "netflix", "spotify", "visa", "mastercard", "paypal",
            "samsung", "infinix", "xiaomi", "apple", "oppo", "realme", "paymob", "fawry",
            "valu", "fasha", "github", "gitlab", "chatgpt", "openai", "gemini", "claude",
            "smartcaller", "esim", "volte", "adguard", "linkedin", "onedrive"
        )
        private val LATIN_WORD_TOKEN_REGEX = Regex("""\b[A-Za-z][A-Za-z0-9\-']{2,}\b""")

        private val PRESERVED_ACRONYMS = setOf(
            "USB", "PDF", "SMS", "MMS", "OTP", "VPN", "GPS", "NFC", "SIM", "PUK",
            "CPU", "GPU", "RAM", "ROM", "APK", "URL", "URI", "API", "SDK", "HTML",
            "HTTP", "HTTPS", "SSL", "TLS", "DNS", "IP", "MAC", "SOS", "ATM", "QR",
            "LED", "LCD", "OLED", "AMOLED", "HD", "FHD", "UHD", "4K", "8K",
            "3G", "4G", "5G", "LTE", "KB", "MB", "GB", "TB", "MS", "FPS",
            "HZ", "MHZ", "GHZ", "MAH", "VOLTE", "WIFI", "ESIM", "FAQ", "ID",
            "AI", "UI", "UX", "VIP", "CV", "CEO", "PIN"
        )

        private fun isAllowedPreservedLatinToken(token: String): Boolean {
            val core = token.trim('.', ',', '!', '?', ':', ';', '\'', '"', '(', ')', '[', ']', '{', '}', '/', '&', '%', '+', '-', ' ')
            if (core.isEmpty()) return true
            val lower = core.lowercase()
            if (lower in PRESERVED_LATIN_BRANDS) return true
            val upper = core.uppercase()
            if (upper in PRESERVED_ACRONYMS) return true
            val letters = core.filter { it in 'A'..'Z' || it in 'a'..'z' }
            // Mixed uppercase+digit technical codes like X6840B, HDR10, USB3 (must include >=1 digit so all-caps English words like "OK"/"SAVE" always translate!)
            if (letters.length in 1..5 && core.any { it.isDigit() } && core.all { it in 'A'..'Z' || it in '0'..'9' }) return true
            // Internal camelCase proper nouns/brands (e.g. "WhatsApp", "iPhone", "eSIM", "YouTube", "PayPal")
            if (!core.contains(' ') && letters.length >= 4) {
                val hasInternalCap = core.drop(1).any { it in 'A'..'Z' } && core.any { it in 'a'..'z' }
                if (hasInternalCap) return true
            }
            return false
        }

        internal fun hasPartialUntranslatedEnglish(original: String, translated: String): Boolean =
            countUntranslatedEnglishWords(original, translated) > 0

        internal fun countUntranslatedEnglishWords(original: String, translated: String): Int {
            val trMatches = LATIN_WORD_TOKEN_REGEX.findAll(translated).map { it.value }.toList()
            if (trMatches.isEmpty()) return 0
            val origLowerSet = LATIN_WORD_TOKEN_REGEX.findAll(original).map { it.value.lowercase() }.toHashSet()
            var untranslatedCount = 0
            for (tok in trMatches) {
                if (tok.length >= 4 && !isAllowedPreservedLatinToken(tok) && tok.lowercase() in origLowerSet) {
                    untranslatedCount++
                }
            }
            return untranslatedCount
        }

        internal fun isValidTranslation(original: String, translated: String): Boolean {
            val tr = translated.trim()
            if (tr.isEmpty()) return false
            val hasArabic = tr.any { it in '\u0600'..'\u06FF' || it in '\u0750'..'\u077F' }
            if (hasArabic) return true

            val orig = original.trim()
            if (orig.none { it.isLetter() }) return true
            if (isAllowedPreservedLatinToken(orig)) return true

            // No Arabic script at all in target=ar translation of translatable non-brand text
            // (e.g. "Settings" -> "Settings", "Home" -> "Home", "Save" -> "Save") is invalid!
            val trHasLatin = tr.any { it in 'A'..'Z' || it in 'a'..'z' || it.isLetter() }
            if (trHasLatin) return false
            return !tr.equals(orig, ignoreCase = true)
        }

        internal fun normalizeBeforeTranslate(raw: String): String {
            var s = raw.trim()
            s = SHORT_MIN_AGO_REGEX.replace(s, "$1 minutes ago")
            s = SHORT_HOUR_AGO_REGEX.replace(s, "$1 hours ago")
            s = SHORT_DAY_AGO_REGEX.replace(s, "$1 days ago")
            s = SHORT_WEEK_AGO_REGEX.replace(s, "$1 weeks ago")
            s = SHORT_SEC_AGO_REGEX.replace(s, "$1 seconds ago")
            s = SEEN_SHORT_MIN_REGEX.replace(s, "Seen $1 minutes")
            return s
        }

        // Singleton HTTP/2 client with persistent connection pool for instant repeat & scroll translations
        private val sharedHttpClient: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectionPool(ConnectionPool(4, 3, TimeUnit.MINUTES))
                .connectTimeout(2500, TimeUnit.MILLISECONDS)
                .readTimeout(3000, TimeUnit.MILLISECONDS)
                .callTimeout(3500, TimeUnit.MILLISECONDS)
                .build()
        }
    }
}
