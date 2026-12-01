package com.fasha.threefingershot.screenlens

import android.content.Context
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * Offline-first EGP exchange rate provider with lazy 12-hour background refresh.
 * Always returns instantaneously from cache/defaults so currency conversion never blocks UI.
 */
object CurrencyRateProvider {

    private const val PREFS = "fasha_smart_lens_rates"
    private const val KEY_UPDATED_AT = "updated_at_ms"
    private const val TTL_MS = 12L * 60L * 60L * 1000L

    private val client by lazy {
        OkHttpClient.Builder()
            .connectTimeout(3, TimeUnit.SECONDS)
            .readTimeout(4, TimeUnit.SECONDS)
            .callTimeout(5, TimeUnit.SECONDS)
            .build()
    }

    @Volatile
    private var memoryRates: Map<String, Double>? = null

    fun getRates(context: Context): Map<String, Double> {
        memoryRates?.let { return it }
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val merged = SmartEntityExtractor.DEFAULT_RATES_TO_EGP.toMutableMap()
        for (code in merged.keys.toList()) {
            val saved = prefs.getFloat("rate_$code", -1f)
            if (saved > 0.5f) {
                merged[code] = saved.toDouble()
            }
        }
        memoryRates = merged
        return merged
    }

    /** Refreshes exchange rates quietly in IO dispatcher at most once every 12 hours. */
    fun refreshIfStale(context: Context) {
        val appCtx = context.applicationContext
        val prefs = appCtx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val last = prefs.getLong(KEY_UPDATED_AT, 0L)
        if (System.currentTimeMillis() - last < TTL_MS) return

        try {
            val req = Request.Builder()
                .url("https://open.er-api.com/v6/latest/EGP")
                .header("User-Agent", "Mozilla/5.0")
                .get()
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return
                val body = resp.body?.string() ?: return
                val root = JSONObject(body)
                val rates = root.optJSONObject("rates") ?: return
                val editor = prefs.edit()
                val updated = SmartEntityExtractor.DEFAULT_RATES_TO_EGP.toMutableMap()
                for (code in updated.keys.toList()) {
                    val egpPerUnit = rates.optDouble(code, -1.0)
                    if (egpPerUnit > 0.0001) {
                        val toEgp = 1.0 / egpPerUnit
                        if (toEgp in 1.0..500.0) {
                            updated[code] = toEgp
                            editor.putFloat("rate_$code", toEgp.toFloat())
                        }
                    }
                }
                editor.putLong(KEY_UPDATED_AT, System.currentTimeMillis()).apply()
                memoryRates = updated
            }
        } catch (_: Throwable) {
            // Silent fallback to cached/default rates when offline
        }
    }
}
