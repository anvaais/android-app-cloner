package com.appcloner.work.data.model

import org.json.JSONArray
import org.json.JSONObject

enum class ProxyProtocol {
    SOCKS5,
    HTTP,
}

enum class IpAssignmentMode {
    STATIC_FREE_PROXY,
    CUSTOM_STATIC_PROXY,
    TOR_ORBOT,
}

data class ProxyCandidate(
    val host: String,
    val port: Int,
    val protocol: ProxyProtocol,
    val source: String,
    val countryCode: String = "??",
) {
    val endpointKey: String
        get() = "${protocol.name}:$host:$port"
}

data class VerifiedProxy(
    val host: String,
    val port: Int,
    val protocol: ProxyProtocol,
    val externalIp: String,
    val countryCode: String,
    val countryName: String,
    val latencyMs: Long,
    val verifiedAtEpochMs: Long,
    val source: String,
) {
    val endpointKey: String
        get() = "${protocol.name}:$host:$port"

    fun toJson(): JSONObject = JSONObject().apply {
        put("host", host)
        put("port", port)
        put("protocol", protocol.name)
        put("externalIp", externalIp)
        put("countryCode", countryCode)
        put("countryName", countryName)
        put("latencyMs", latencyMs)
        put("verifiedAtEpochMs", verifiedAtEpochMs)
        put("source", source)
    }

    companion object {
        fun fromJson(obj: JSONObject): VerifiedProxy {
            return VerifiedProxy(
                host = obj.getString("host"),
                port = obj.getInt("port"),
                protocol = ProxyProtocol.valueOf(obj.optString("protocol", ProxyProtocol.SOCKS5.name)),
                externalIp = obj.getString("externalIp"),
                countryCode = obj.optString("countryCode", "??"),
                countryName = obj.optString("countryName", "Unknown"),
                latencyMs = obj.optLong("latencyMs", 0L),
                verifiedAtEpochMs = obj.optLong("verifiedAtEpochMs", 0L),
                source = obj.optString("source", "public"),
            )
        }

        fun listToJsonString(list: List<VerifiedProxy>): String {
            val arr = JSONArray()
            list.forEach { arr.put(it.toJson()) }
            return arr.toString()
        }

        fun listFromJsonString(raw: String?): List<VerifiedProxy> {
            if (raw.isNullOrBlank()) return emptyList()
            return runCatching {
                val arr = JSONArray(raw)
                buildList(arr.length()) {
                    for (i in 0 until arr.length()) {
                        add(fromJson(arr.getJSONObject(i)))
                    }
                }
            }.getOrDefault(emptyList())
        }
    }
}

data class AppIpAssignment(
    val packageName: String,
    val mode: IpAssignmentMode,
    val enabled: Boolean,
    val isStaticPinned: Boolean = true,
    val proxyHost: String,
    val proxyPort: Int,
    val protocol: ProxyProtocol,
    val socksUsername: String? = null,
    val socksPassword: String? = null,
    val externalIp: String,
    val countryCode: String,
    val latencyMs: Long,
    val isAlive: Boolean,
    val lastCheckedEpochMs: Long,
) {
    val endpointKey: String
        get() = "${protocol.name}:$proxyHost:$proxyPort"

    fun toJson(): JSONObject = JSONObject().apply {
        put("packageName", packageName)
        put("mode", mode.name)
        put("enabled", enabled)
        put("isStaticPinned", isStaticPinned)
        put("proxyHost", proxyHost)
        put("proxyPort", proxyPort)
        put("protocol", protocol.name)
        put("socksUsername", socksUsername ?: JSONObject.NULL)
        put("socksPassword", socksPassword ?: JSONObject.NULL)
        put("externalIp", externalIp)
        put("countryCode", countryCode)
        put("latencyMs", latencyMs)
        put("isAlive", isAlive)
        put("lastCheckedEpochMs", lastCheckedEpochMs)
    }

    companion object {
        fun fromJson(obj: JSONObject): AppIpAssignment {
            val rawMode = obj.optString("mode", IpAssignmentMode.STATIC_FREE_PROXY.name)
            val mappedMode = when (rawMode) {
                "FREE_PUBLIC_PROXY" -> IpAssignmentMode.STATIC_FREE_PROXY
                else -> runCatching { IpAssignmentMode.valueOf(rawMode) }
                    .getOrDefault(IpAssignmentMode.STATIC_FREE_PROXY)
            }
            return AppIpAssignment(
                packageName = obj.getString("packageName"),
                mode = mappedMode,
                enabled = obj.optBoolean("enabled", true),
                isStaticPinned = obj.optBoolean("isStaticPinned", true),
                proxyHost = obj.getString("proxyHost"),
                proxyPort = obj.getInt("proxyPort"),
                protocol = ProxyProtocol.valueOf(obj.optString("protocol", ProxyProtocol.SOCKS5.name)),
                socksUsername = if (obj.isNull("socksUsername")) null else obj.optString("socksUsername"),
                socksPassword = if (obj.isNull("socksPassword")) null else obj.optString("socksPassword"),
                externalIp = obj.getString("externalIp"),
                countryCode = obj.optString("countryCode", "??"),
                latencyMs = obj.optLong("latencyMs", 0L),
                isAlive = obj.optBoolean("isAlive", true),
                lastCheckedEpochMs = obj.optLong("lastCheckedEpochMs", 0L),
            )
        }

        fun listToJsonString(list: List<AppIpAssignment>): String {
            val arr = JSONArray()
            list.forEach { arr.put(it.toJson()) }
            return arr.toString()
        }

        fun listFromJsonString(raw: String?): List<AppIpAssignment> {
            if (raw.isNullOrBlank()) return emptyList()
            return runCatching {
                val arr = JSONArray(raw)
                buildList(arr.length()) {
                    for (i in 0 until arr.length()) {
                        add(fromJson(arr.getJSONObject(i)))
                    }
                }
            }.getOrDefault(emptyList())
        }
    }
}

data class CustomProxySpec(
    val host: String,
    val port: Int,
    val protocol: ProxyProtocol,
    val username: String? = null,
    val password: String? = null,
)

sealed interface StaticIpCheckResult {
    data object NoIpAssigned : StaticIpCheckResult
    data class Alive(val assignment: AppIpAssignment) : StaticIpCheckResult
    data class Offline(val assignment: AppIpAssignment) : StaticIpCheckResult
}

data class OrbotStatus(
    val isInstalled: Boolean,
    val isRunning: Boolean,
)

data class VpnRuntimeStatus(
    val isConnected: Boolean = false,
    val protectedAppCount: Int = 0,
    val lastError: String? = null,
)
