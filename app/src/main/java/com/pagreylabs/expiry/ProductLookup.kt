package com.pagreylabs.expiry

import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale

/**
 * Global barcode lookup.
 *
 * Expiry first checks its local catalog, then queries Open Food Facts' universal
 * Product Opener endpoint with product_type=all. The endpoint can resolve food,
 * beauty, pet-food and other product records across the Open* Facts instances.
 *
 * Barcode input is normalized conservatively so common GTIN representations from
 * different markets can be resolved without changing the user's original code.
 */
object ProductLookup {
    data class Result(
        val found: Boolean,
        val name: String = "",
        val category: String = "",
        val imageUrl: String = ""
    )

    private val worker = java.util.concurrent.Executors.newSingleThreadExecutor()

    fun lookup(barcode: String, callback: (Result?) -> Unit): java.util.concurrent.Future<*> =
        worker.submit {
            val result = runCatching {
                val candidates = lookupKeys(barcode)
                candidates.firstNotNullOfOrNull(::lookupLocal)
                    ?: candidates.filter(::validGtin).firstNotNullOfOrNull { code ->
                        if (Thread.currentThread().isInterrupted) null
                        else lookupRemote(code)?.takeIf { it.found }
                    } ?: Result(found = false)
            }.getOrNull()
            if (!Thread.currentThread().isInterrupted) callback(result)
        }

    private fun validGtin(code: String): Boolean =
        code.length in listOf(8, 12, 13, 14) && code.all { it in '0'..'9' } &&
            code.reversed().mapIndexed { i, c -> (c - '0') * if (i % 2 == 0) 1 else 3 }.sum() % 10 == 0

    internal fun barcodeCandidates(barcode: String): List<String> {
        val raw = barcode.trim()
        if (raw.isBlank()) return emptyList()

        val result = linkedSetOf<String>()
        fun add(value: String) {
            val clean = value.trim()
            if (clean.isNotBlank()) result += clean
        }

        add(raw)

        val compact = raw.replace(Regex("\\s+"), "")
        if (compact != raw) add(compact)

        Regex("01\\D*(\\d{14})").findAll(raw)
            .map { it.groupValues[1] }
            .forEach(::add)

        val numeric = compact.filter(Char::isDigit)
        if (numeric.length == compact.length) {
            when (numeric.length) {
                11 -> add("0$numeric")
                12 -> add("0$numeric")
                13 -> if (numeric.startsWith("0")) add(numeric.substring(1))
                14 -> {
                    add(numeric.substring(1))
                    add(numeric.substring(1, 13))
                }
            }
        }

        return result.toList()
    }

    private fun lookupKeys(barcode: String): List<String> {
        val raw = barcode.trim()
        if (raw.isEmpty()) return emptyList()
        val compact = raw.replace(Regex("\\s+"), "")
        val result = linkedSetOf(raw, compact)
        val gs1 = Regex("^(?:\\]C1|\\]d2|\\]Q3)?(?:\\(01\\)|01)([0-9]{14})").find(compact)
        val code = gs1?.groupValues?.get(1) ?: compact
        if (gs1 != null) result.add(code)
        if (code.length == 11 && validGtin("0$code")) result.add("0$code")
        if (validGtin(code) && code.length >= 12) {
            val padded = code.padStart(14, '0')
            for (size in 12..14) {
                if (padded.dropLast(size).all { it == '0' }) result.add(padded.takeLast(size))
            }
        }
        return result.toList()
    }

    private fun lookupLocal(barcode: String): Result? {
        if (barcode.isBlank()) return null
        val product = ExpiryRepository(ExpiryApplication.appContext).findProductByBarcode(barcode) ?: return null
        return Result(found = true, name = product.name, category = product.category, imageUrl = product.imageUrl)
    }

    private fun lookupRemote(barcode: String): Result? {
        val query = "?product_type=all&" + localizationQuery() +
            "&fields=code,product_name,abbreviated_product_name,generic_name,categories,categories_tags,image_front_url,image_url"

        val v3 = requestProduct("https://world.openfoodfacts.org/api/v3/product/" + barcode + query, barcode)
        return v3 ?: requestProduct("https://world.openfoodfacts.org/api/v2/product/" + barcode + query, barcode)
    }

    /** v3/v2 share the same result parsing; HttpURLConnection follows redirects. */
    private fun requestProduct(urlText: String, barcode: String): Result? {
        val url = URL(urlText)
        val connection = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 3500
            readTimeout = 3500
            instanceFollowRedirects = true
            setRequestProperty("Accept", "application/json")
            setRequestProperty(
                "User-Agent",
                "Expiry/1.0 (https://github.com/Baltas80/Expiry; contact via GitHub)"
            )
        }
        return try {
            if (connection.responseCode !in 200..299) return null
            val root = JSONObject(connection.inputStream.bufferedReader().use { it.readText() })
            if (root.optInt("status", 0) != 1) return null
            productResult(root.optJSONObject("product"), barcode)
        } finally {
            connection.disconnect()
        }
    }

    private fun productResult(product: JSONObject?, barcode: String): Result {
        if (product == null) return Result(found = false)

        val name = normalizeProductName(
            firstNonBlank(
                product.optString("product_name"),
                product.optString("abbreviated_product_name"),
                product.optString("generic_name")
            )
        )
        val category = firstCategory(
            product.optString("categories"),
            product.optString("categories_tags")
        )
        val imageUrl = firstNonBlank(
            product.optString("image_front_url"),
            product.optString("image_url")
        )

        val result = Result(
            found = name.isNotBlank() || category.isNotBlank(),
            name = name,
            category = category,
            imageUrl = imageUrl
        )
        if (result.found) {
            ExpiryRepository(ExpiryApplication.appContext).rememberProduct(barcode, result.name, result.category, result.imageUrl)
        }
        return result
    }

    private fun firstCategory(vararg values: String): String =
        values.asSequence()
            .flatMap { raw -> raw.split(',').asSequence().map { it.trim() } }
            .firstOrNull { it.isNotBlank() }
            .orEmpty()

    private fun localizationQuery(): String {
        val locale = Locale.getDefault()
        val language = locale.language.takeIf { it.length == 2 }.orEmpty()
        val country = locale.country.takeIf { it.length == 2 }.orEmpty()
        val tagsLanguage = language.ifBlank { "en" }
        return buildList {
            if (language.isNotBlank()) add("lc=" + language)
            if (country.isNotBlank()) add("cc=" + country)
            add("tags_lc=" + tagsLanguage)
        }.joinToString("&")
    }

    private fun normalizeProductName(value: String): String {
        if (value.isBlank()) return value
        if (!value.contains("leche", ignoreCase = true)) return value
        return value.replace(Regex("\\busted\\b", RegexOption.IGNORE_CASE), "UHT")
    }

    private fun firstNonBlank(vararg values: String): String =
        values.firstOrNull { it.isNotBlank() }?.trim().orEmpty()
}
