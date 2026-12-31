package com.pagreylabs.expiry

import android.content.Context
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.Future

object ProductLookup {
    data class Result(
        val found: Boolean,
        val name: String = "",
        val category: String = "",
        val imageUrl: String = "",
        val source: String = ""
    )

    private const val CACHE = "expiry_remote_catalog"
    private const val FRESH_MS = 30L * 24 * 60 * 60 * 1000
    private const val RETRY_MS = 60L * 60 * 1000
    private const val MAX_CACHE = 5000
    private val worker = Executors.newSingleThreadExecutor()

    internal fun barcodeCandidates(barcode: String): List<String> =
        if (barcode.isBlank()) emptyList()
        else (listOf(barcode.trim()) + Gs1Barcode.keys(barcode)).distinct()

    fun lookup(barcode: String, callback: (Result?) -> Unit): Future<*> =
        worker.submit {
            var delivered: Result? = null
            val result = runCatching { resolve(barcode) { cached ->
                if (!Thread.currentThread().isInterrupted) { delivered = cached; callback(cached) }
            } }.getOrNull()
            if (!Thread.currentThread().isInterrupted && (result != delivered || delivered == null)) callback(result ?: delivered)
        }

    private fun resolve(raw: String, onCached: (Result) -> Unit): Result {
        val ctx = ExpiryApplication.appContext
        val repository = ExpiryRepository(ctx)
        val keys = Gs1Barcode.keys(raw)
        val local = (listOf(Gs1Barcode.identity(raw)) + keys + raw.trim()).distinct()
            .firstNotNullOfOrNull { key -> repository.findProductByBarcode(key) }
            ?.let { Result(true, it.name, it.category, it.imageUrl, "local") }
        if (keys.isEmpty()) return local ?: Result(false)

        val prefs = ctx.getSharedPreferences(CACHE, Context.MODE_PRIVATE)
        val key = Gs1Barcode.identity(raw)
        val cached = runCatching { JSONObject(prefs.getString(key, "{}") ?: "{}") }.getOrDefault(JSONObject())
        val previous = cached.optString("name").takeIf { it.isNotBlank() }?.let {
            Result(true, it, cached.optString("category"), cached.optString("image"), cached.optString("source"))
        }
        // Keep manual edits even when an external catalogue changes.
        val manual = local?.takeIf {
            previous == null || it.name != previous.name || it.category != previous.category || it.imageUrl != previous.imageUrl
        }
        val fallback = manual ?: previous ?: local
        val now = System.currentTimeMillis()
        if (now - cached.optLong("updated", 0) in 0 until FRESH_MS ||
            now - cached.optLong("attempt", 0) in 0 until RETRY_MS) return fallback ?: Result(false)

        fallback?.let(onCached)
        if (Thread.currentThread().isInterrupted) return fallback ?: Result(false)
        val remote = ProductSources.lookup(raw)
        if (Thread.currentThread().isInterrupted) return fallback ?: Result(false)
        if (remote != null && remote.found) {
            cached.put("name", remote.name).put("category", remote.category)
                .put("image", remote.imageUrl).put("source", remote.source).put("updated", now)
        }
        cached.put("attempt", now)
        val editor = prefs.edit().putString(key, cached.toString())
        if (!prefs.contains(key) && prefs.all.size >= MAX_CACHE) {
            prefs.all.entries.minByOrNull {
                runCatching { JSONObject(it.value as String).optLong("attempt", 0) }.getOrDefault(0)
            }?.let { editor.remove(it.key) }
        }
        editor.apply()
        return manual ?: remote ?: fallback ?: Result(false)
    }

    fun clearCache(context: Context) {
        context.getSharedPreferences(CACHE, Context.MODE_PRIVATE).edit().clear().apply()
    }
}
