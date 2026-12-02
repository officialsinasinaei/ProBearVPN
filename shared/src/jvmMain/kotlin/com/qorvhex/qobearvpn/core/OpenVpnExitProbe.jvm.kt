package com.qorvhex.qobearvpn.core

import com.qorvhex.qobearvpn.data.ConnectionLogStore
import com.qorvhex.qobearvpn.platform.PlatformContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.HttpURLConnection
import java.net.URL

actual object OpenVpnExitProbe {
    private val ENDPOINTS = listOf(
        "https://ipinfo.io/json" to Pair("ip", "country"),
        "https://ifconfig.co/json" to Pair("ip", "country_iso"),
        "https://api.ipify.org?format=json" to Pair("ip", ""),
    )

    actual fun probe(context: PlatformContext, timeoutMs: Int): Pair<String, String?>? {
        for ((rawUrl, fields) in ENDPOINTS) {
            var conn: HttpURLConnection? = null
            try {
                conn = (URL(rawUrl).openConnection() as HttpURLConnection).apply {
                    connectTimeout = timeoutMs
                    readTimeout = timeoutMs
                    useCaches = false
                    setRequestProperty("Accept", "application/json")
                    setRequestProperty("User-Agent", "QobearVPN/1.0")
                }
                val code = conn.responseCode
                if (code !in 200..299) {
                    ConnectionLogStore.append("ExitProbe", "$rawUrl returned HTTP $code")
                    continue
                }
                val body = conn.inputStream.bufferedReader().use { it.readText() }
                val json = Json.parseToJsonElement(body).jsonObject
                val ip = json[fields.first]?.takeIf { it !is JsonNull }?.jsonPrimitive?.contentOrNull
                    ?.takeIf { it.isNotBlank() } ?: continue
                val cc = if (fields.second.isNotEmpty()) {
                    json[fields.second]?.takeIf { it !is JsonNull }?.jsonPrimitive?.contentOrNull
                        ?.takeIf { it.length == 2 }
                } else {
                    null
                }
                return ip to cc
            } catch (e: Exception) {
                ConnectionLogStore.append("ExitProbe", "$rawUrl failed: ${e.message}")
            } finally {
                conn?.disconnect()
            }
        }
        return null
    }
}
