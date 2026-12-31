package com.pagreylabs.expiry

import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

internal object ProductSources {
    private val openFacts = listOf(
        "world.openfoodfacts.org", "world.openbeautyfacts.org",
        "world.openpetfoodfacts.org", "world.openproductsfacts.org"
    )
    private val worker = Executors.newFixedThreadPool(6)

    fun lookup(raw: String): ProductLookup.Result? {
        val keys = Gs1Barcode.keys(raw)
        if (keys.isEmpty()) return null
        val cn = Gs1Barcode.parse(raw)?.nationalCode ?: keys.firstOrNull {
            it.length == 13 && it.startsWith("847000")
        }?.substring(6, 12)
        val tasks = mutableListOf<Callable<ProductLookup.Result?>>()
        if (cn != null) {
            tasks += Callable { medicine("https://cima.aemps.es/cima/rest/presentacion/$cn", cn, keys, false) }
            tasks += Callable { medicine("https://cimavet.aemps.es/cimavet/rest/presentacion/$cn", cn, keys, true) }
        }
        // The universal endpoint routes to all four Open Facts catalogues.
        tasks += Callable {
            keys.asSequence().mapNotNull { code ->
                facts(openFacts.first(), code, true)
            }.firstOrNull()
        }
        val first = worker.invokeAll(tasks, 7, TimeUnit.SECONDS).mapNotNull { runCatching { it.get() }.getOrNull() }
        first.firstOrNull()?.let { return it }
        // Separate endpoints are a fallback for projects without a universal match.
        val preferred = keys.first()
        return worker.invokeAll(openFacts.drop(1).map { host ->
            Callable { facts(host, preferred, false) }
        }, 5, TimeUnit.SECONDS).firstNotNullOfOrNull { runCatching { it.get() }.getOrNull() }
    }

    private fun facts(host: String, code: String, all: Boolean): ProductLookup.Result? {
        val locale = Locale.getDefault()
        val language = locale.language.takeIf { it.matches(Regex("[a-z]{2}")) } ?: "en"
        val country = locale.country.takeIf { it.matches(Regex("[A-Z]{2}")) } ?: "ES"
        val query = "?lc=$language&cc=$country&fields=code,product_name,abbreviated_product_name,generic_name,categories,categories_tags,image_front_url,image_url,product_type" +
            if (all) "&product_type=all" else ""
        val root = request("https://$host/api/v2/product/$code$query") ?: return null
        if (root.optInt("status", 0) != 1) return null
        val product = root.optJSONObject("product") ?: return null
        val returned = product.optString("code")
        if (returned.isNotBlank() && Gs1Barcode.identity(returned) != Gs1Barcode.identity(code)) return null
        val name = first(product, "product_name", "abbreviated_product_name", "generic_name")
        if (name.isBlank()) return null
        return ProductLookup.Result(true, name,
            first(product, "categories", "categories_tags").substringBefore(',').trim(),
            first(product, "image_front_url", "image_url"),
            source = product.optString("product_type").ifBlank { host })
    }

    private fun medicine(url: String, cn: String, keys: List<String>, veterinary: Boolean): ProductLookup.Result? {
        val root = request(url) ?: return null
        val name = first(root, "nombre", "name")
        if (name.isBlank() || root.optString("cn").take(6) != cn) return null
        val gtin = root.optString("gtin")
        if (gtin.isNotBlank() && Gs1Barcode.identity(gtin) !in keys.map(Gs1Barcode::identity)) return null
        // Do not infer veterinary identity from a potentially overlapping national code.
        if (veterinary && gtin.isBlank()) return null
        val es = Locale.getDefault().language == "es"
        return ProductLookup.Result(true, name,
            if (veterinary) (if (es) "Medicamento veterinario" else "Veterinary medicine")
            else (if (es) "Medicamento" else "Medicine"),
            source = if (veterinary) "AEMPS CIMAVet" else "AEMPS CIMA")
    }

    private fun request(url: String): JSONObject? = runCatching {
        val connection = URL(url).openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = 3500
            connection.readTimeout = 3500
            connection.setRequestProperty("Accept", "application/json")
            connection.setRequestProperty("User-Agent", "Expiry/1.0.8 (https://github.com/Baltas80/Expiry)")
            if (connection.responseCode in 200..299) {
                JSONObject(connection.inputStream.bufferedReader().use { it.readText() })
            } else null
        } finally { connection.disconnect() }
    }.getOrNull()

    private fun first(product: JSONObject, vararg fields: String): String =
        fields.asSequence().map { product.optString(it).trim() }.firstOrNull { it.isNotBlank() }.orEmpty()
}
