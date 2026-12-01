package com.mtcproxy.app

import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

enum class ProxyProtocol(val label: String) {
    AUTO("Auto (Max Speed)"),
    SOCKS5("SOCKS5 (Direct C)"),
    HTTP("HTTP (Native C)"),
    CF_WSS("CF TLS 443 (Mobile DPI Bypass)")
}

data class ProxyServer(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val host: String,
    val port: Int,
    val username: String = "",
    val password: String = "",
    val protocol: ProxyProtocol = ProxyProtocol.AUTO,
    val latencyMs: Int = -1
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("name", name)
        put("host", host)
        put("port", port)
        put("username", username)
        put("password", password)
        put("protocol", protocol.name)
        put("latencyMs", latencyMs)
    }

    companion object {
        fun fromJson(obj: JSONObject): ProxyServer = ProxyServer(
            id = obj.optString("id", UUID.randomUUID().toString()),
            name = obj.optString("name", ""),
            host = obj.optString("host", ""),
            port = obj.optInt("port", 0),
            username = obj.optString("username", ""),
            password = obj.optString("password", ""),
            protocol = runCatching {
                ProxyProtocol.valueOf(obj.optString("protocol", ProxyProtocol.AUTO.name))
            }.getOrDefault(ProxyProtocol.AUTO),
            latencyMs = obj.optInt("latencyMs", -1)
        )

        fun listToJson(list: List<ProxyServer>): String {
            val arr = JSONArray()
            list.forEach { arr.put(it.toJson()) }
            return arr.toString()
        }

        fun listFromJson(raw: String?): MutableList<ProxyServer> {
            if (raw.isNullOrBlank()) return mutableListOf()
            return runCatching {
                val arr = JSONArray(raw)
                MutableList(arr.length()) { i -> fromJson(arr.getJSONObject(i)) }
            }.getOrDefault(mutableListOf())
        }
    }
}
