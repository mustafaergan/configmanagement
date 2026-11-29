package com.optona.configmanagement.core

import com.google.gson.JsonParser
import java.io.File
import java.io.IOException
import java.net.ConnectException
import java.net.HttpURLConnection
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.URI
import java.net.UnknownHostException
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLException
import javax.net.ssl.TrustManagerFactory

/** A vault error that is shown to the user. Messages never contain the URL (or the token inside it). */
class PamException(message: String) : Exception(message)

/** If the vault product changes, only the implementation of this interface changes. */
fun interface SecretProvider {
    fun fetch(): Map<String, String>
}

data class PamSettings(
    /** Full address, including the token. Never split into parts. */
    val url: String,
    /** Response field holding the key->value map. If empty, the root object is used. */
    val dataField: String = "",
    val connectTimeoutMs: Int = 5000,
    val readTimeoutMs: Int = 15000,
    /** JKS / PKCS12 store or a PEM (.pem/.crt/.cer) certificate file. */
    val truststore: String? = null,
    val truststorePassword: String? = null,
)

class PamHttpProvider(private val s: PamSettings) : SecretProvider {
    val requestCount = AtomicInteger()

    override fun fetch(): Map<String, String> {
        if (s.url.isBlank()) throw PamException("PAM URL is not set.")
        val conn = try {
            URI(s.url.trim()).toURL().openConnection() as HttpURLConnection
        } catch (e: Exception) {
            throw PamException("PAM URL is invalid.")
        }
        try {
            if (conn is HttpsURLConnection && !s.truststore.isNullOrBlank()) {
                conn.sslSocketFactory = sslContext().socketFactory
            }
            conn.requestMethod = "GET"
            conn.connectTimeout = s.connectTimeoutMs
            conn.readTimeout = s.readTimeoutMs
            conn.setRequestProperty("Content-Type", "application/json")
            conn.setRequestProperty("Accept", "application/json")
            requestCount.incrementAndGet()
            val code = conn.responseCode
            when {
                code == 401 || code == 403 -> throw PamException("Token is invalid or has no access to this vault.")
                code == 404 -> throw PamException("Vault address not found.")
                code !in 200..299 -> throw PamException("The PAM server returned HTTP $code.")
            }
            val body = conn.inputStream.use { it.readBytes().toString(Charsets.UTF_8) }
            return PamJson.extract(body, s.dataField)
        } catch (e: PamException) {
            throw e
        } catch (e: SSLException) {
            throw PamException("Certificate could not be verified. Set a truststore in the settings.")
        } catch (e: IOException) {
            when (e) {
                is SocketTimeoutException, is ConnectException, is UnknownHostException, is NoRouteToHostException ->
                    throw PamException(
                        "Cannot reach the PAM server (${(s.connectTimeoutMs + s.readTimeoutMs) / 1000} s limit). " +
                            "Check network / firewall access."
                    )
                else -> throw PamException("PAM request failed (${e.javaClass.simpleName}).")
            }
        } finally {
            conn.disconnect()
        }
    }

    private fun sslContext(): SSLContext {
        val f = File(s.truststore!!.trim())
        if (!f.isFile) throw PamException("Truststore file not found: ${f.path}")
        try {
            val ks = if (f.extension.lowercase() in setOf("pem", "crt", "cer")) {
                KeyStore.getInstance(KeyStore.getDefaultType()).apply {
                    load(null, null)
                    f.inputStream().use { ins ->
                        CertificateFactory.getInstance("X.509").generateCertificates(ins)
                            .forEachIndexed { i, c -> setCertificateEntry("cert$i", c) }
                    }
                }
            } else {
                KeyStore.getInstance(f, s.truststorePassword?.takeIf { it.isNotEmpty() }?.toCharArray())
            }
            val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
            tmf.init(ks)
            return SSLContext.getInstance("TLS").apply { init(null, tmf.trustManagers, null) }
        } catch (e: Exception) {
            throw PamException("Could not read the truststore (${e.javaClass.simpleName}). Check the file format and the password.")
        }
    }
}

/**
 * Values entered by hand instead of fetched from the vault: a JSON object of key -> value.
 * A full vault response may be pasted as well: if [dataField] is present it is used, otherwise the root object.
 */
class ManualJsonProvider(private val json: String, private val dataField: String = "") : SecretProvider {
    override fun fetch(): Map<String, String> {
        val text = json.removePrefix("﻿")
        if (text.isBlank()) throw PamException("Manual values are empty.")
        return PamJson.extract(text, dataField, what = "The manual input", fieldOptional = true)
    }
}

object PamJson {
    fun extract(
        body: String, dataField: String, what: String = "The response", fieldOptional: Boolean = false,
    ): Map<String, String> {
        val root = try {
            JsonParser.parseString(body)
        } catch (e: Exception) {
            throw PamException("$what is not valid JSON.")
        }
        if (root == null || !root.isJsonObject) throw PamException("$what is not a JSON object.")
        val obj = root.asJsonObject
        val field = dataField.trim()
        val el = if (field.isEmpty()) null else obj.get(field)
        val data = when {
            field.isEmpty() -> obj
            el != null && el.isJsonObject -> el.asJsonObject
            fieldOptional -> obj
            else -> throw PamException("$what has no '$field' field. Fields received: ${obj.keySet().toList()}")
        }
        val map = LinkedHashMap<String, String>()
        for ((k, v) in data.entrySet()) if (v.isJsonPrimitive) map[k] = v.asString
        return map
    }
}

/** In-memory cache with a TTL. NOT reset when the branch changes: secrets belong to the environment. */
class SecretCache(private val clock: () -> Long = System::currentTimeMillis) {
    private class Entry(val at: Long, val data: Map<String, String>)

    private val map = ConcurrentHashMap<String, Entry>()

    fun get(key: String, ttlMinutes: Int, refresh: Boolean, loader: () -> Map<String, String>): Map<String, String> {
        val now = clock()
        if (!refresh && ttlMinutes > 0) {
            map[key]?.let { if (now - it.at < ttlMinutes * 60_000L) return it.data }
        }
        val data = loader()
        map[key] = Entry(now, data)
        return data
    }

    fun clear() = map.clear()
}
