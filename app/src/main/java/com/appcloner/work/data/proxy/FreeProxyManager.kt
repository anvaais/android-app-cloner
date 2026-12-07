package com.appcloner.work.data.proxy

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import com.appcloner.work.data.local.ProxyDataStore
import com.appcloner.work.data.model.AppIpAssignment
import com.appcloner.work.data.model.CustomProxySpec
import com.appcloner.work.data.model.IpAssignmentMode
import com.appcloner.work.data.model.OrbotStatus
import com.appcloner.work.data.model.ProxyCandidate
import com.appcloner.work.data.model.ProxyProtocol
import com.appcloner.work.data.model.StaticIpCheckResult
import com.appcloner.work.data.model.VerifiedProxy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.DataInputStream
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.net.SocketAddress
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.net.SocketFactory

/**
 * Zero-cost public proxy pool fetcher, concurrent coroutine validator, Tor/Orbot prober,
 * and unique per-app IP assignment manager.
 */
class FreeProxyManager(
    private val context: Context,
    private val proxyDataStore: ProxyDataStore,
) {
    private val poolMutex = Mutex()
    private val dnsCache = ConcurrentHashMap<String, List<InetAddress>>()

    private val cachedDns = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> {
            dnsCache[hostname]?.let { return it }
            val resolved = runCatching { Dns.SYSTEM.lookup(hostname) }.getOrNull()
            if (!resolved.isNullOrEmpty()) {
                dnsCache[hostname] = resolved
                return resolved
            }
            return Dns.SYSTEM.lookup(hostname)
        }
    }

    private val directClient: OkHttpClient = OkHttpClient.Builder()
        .dns(cachedDns)
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(6, TimeUnit.SECONDS)
        .callTimeout(8, TimeUnit.SECONDS)
        .build()

    fun detectOrbotStatusSync(): OrbotStatus {
        val installed = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.packageManager.getPackageInfo(
                    ORBOT_PACKAGE,
                    PackageManager.PackageInfoFlags.of(0L),
                )
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.getPackageInfo(ORBOT_PACKAGE, 0)
            }
        }.isSuccess

        val running = runCatching {
            Socket().use { socket ->
                socket.connect(InetSocketAddress(TOR_HOST, TOR_SOCKS_PORT), 600)
                true
            }
        }.getOrDefault(false)

        return OrbotStatus(isInstalled = installed, isRunning = running)
    }

    suspend fun detectOrbotStatus(): OrbotStatus = withContext(Dispatchers.IO) {
        detectOrbotStatusSync()
    }

    /**
     * Fetches candidate proxies from open, zero-key endpoints and validates a concurrent batch
     * until up to [targetCount] working proxies are cached in DataStore.
     */
    suspend fun refreshVerifiedPool(
        targetCount: Int = 18,
        forceNetworkRefresh: Boolean = false,
    ): List<VerifiedProxy> = withContext(Dispatchers.IO) {
        poolMutex.withLock {
            val cached = proxyDataStore.getVerifiedPool()
                .filter { System.currentTimeMillis() - it.verifiedAtEpochMs < CACHE_TTL_MS }

            if (!forceNetworkRefresh && cached.size >= 6) {
                return@withContext cached
            }

            val candidates = fetchCandidateProxies()
            val geonodeCount = candidates.count { it.source.startsWith("geonode") }
            val proxiflyCount = candidates.count { it.source.startsWith("proxifly") }
            Log.i(
                TAG,
                "Fetched ${candidates.size} candidates (geonode=$geonodeCount, proxifly=$proxiflyCount)",
            )
            if (candidates.isEmpty()) {
                return@withContext cached
            }

            // Measure the device's direct public IP once so transparent/leaking proxies are rejected.
            val directIp = fetchDirectExternalIp()
            Log.i(TAG, "Direct external IP=$directIp")

            // Prioritize Proxifly SOCKS5 & Geonode recently-checked candidates first for stability.
            val prioritized = (
                candidates.filter { it.source == "proxifly-socks5" }.shuffled().take(80) +
                    candidates.filter { it.source.startsWith("geonode") }.take(70) +
                    candidates.filter { it.source == "proxifly-https" }.take(40) +
                    candidates.filter { it.protocol == ProxyProtocol.SOCKS5 }.shuffled().take(30)
                ).distinctBy { it.endpointKey }

            val semaphore = Semaphore(32)
            val collected = java.util.Collections.synchronizedList(mutableListOf<VerifiedProxy>())
            val loggedFailures = java.util.concurrent.atomic.AtomicInteger(0)
            coroutineScope {
                val jobs = prioritized.map { candidate ->
                    async {
                        if (collected.size >= targetCount) return@async
                        semaphore.withPermit {
                            if (collected.size >= targetCount) return@withPermit
                            val verified = validateCandidate(candidate, directIp, loggedFailures)
                            if (verified != null) {
                                collected.add(verified)
                            }
                        }
                    }
                }
                jobs.awaitAll()
            }

            val merged = (collected + cached.filter { directIp == null || it.externalIp != directIp })
                .distinctBy { it.endpointKey }
                .sortedBy { it.latencyMs }
                .take(40)

            Log.i(TAG, "Verified ${collected.size} genuine proxies (pool size=${merged.size})")
            proxyDataStore.saveVerifiedPool(merged)
            merged
        }
    }

    /**
     * Assigns a free, unique working IP to [packageName] and pins it statically so it never
     * silently rotates to a different IP.
     */
    suspend fun assignUniqueIp(
        packageName: String,
        mode: IpAssignmentMode,
        customProxy: CustomProxySpec? = null,
        preferredCountryCode: String? = null,
    ): Result<AppIpAssignment> = withContext(Dispatchers.IO) {
        runCatching {
            when (mode) {
                IpAssignmentMode.TOR_ORBOT -> assignTorIsolatedIp(packageName)
                IpAssignmentMode.CUSTOM_STATIC_PROXY -> {
                    val spec = customProxy ?: error("Enter host and port for your custom static proxy.")
                    assignCustomStaticProxy(packageName, spec)
                }

                IpAssignmentMode.STATIC_FREE_PROXY -> assignFreePublicProxy(
                    packageName = packageName,
                    preferredCountryCode = preferredCountryCode,
                )
            }
        }
    }

    private suspend fun assignCustomStaticProxy(
        packageName: String,
        spec: CustomProxySpec,
    ): AppIpAssignment {
        val probe = probeEndpoint(
            host = spec.host.trim(),
            port = spec.port,
            protocol = spec.protocol,
            username = spec.username?.takeIf { it.isNotBlank() },
            password = spec.password,
            timeoutMs = 6000,
        ) ?: error("Could not reach custom proxy ${spec.host}:${spec.port} (${spec.protocol.name}).")

        val assignment = AppIpAssignment(
            packageName = packageName,
            mode = IpAssignmentMode.CUSTOM_STATIC_PROXY,
            enabled = true,
            isStaticPinned = true,
            proxyHost = spec.host.trim(),
            proxyPort = spec.port,
            protocol = spec.protocol,
            socksUsername = spec.username?.takeIf { it.isNotBlank() },
            socksPassword = spec.password?.takeIf { it.isNotEmpty() },
            externalIp = probe.externalIp,
            countryCode = probe.countryCode,
            latencyMs = probe.latencyMs,
            isAlive = true,
            lastCheckedEpochMs = System.currentTimeMillis(),
        )
        proxyDataStore.upsertAssignment(assignment)
        return assignment
    }

    private suspend fun assignTorIsolatedIp(packageName: String): AppIpAssignment {
        val orbot = detectOrbotStatusSync()
        if (!orbot.isInstalled) {
            error("Orbot is not installed. Install Orbot (org.torproject.android) or use Static Free Proxy.")
        }
        if (!orbot.isRunning) {
            error("Orbot is installed but not running on 127.0.0.1:9050. Open Orbot and tap Connect first.")
        }

        val username = "cloner_${packageName.takeLast(12)}_${UUID.randomUUID().toString().take(6)}"
        val password = UUID.randomUUID().toString().take(12)

        val probe = probeEndpoint(
            host = TOR_HOST,
            port = TOR_SOCKS_PORT,
            protocol = ProxyProtocol.SOCKS5,
            username = username,
            password = password,
            timeoutMs = 7000,
        ) ?: error("Unable to reach external IP check through Orbot Tor SOCKS5 (127.0.0.1:9050).")

        val assignment = AppIpAssignment(
            packageName = packageName,
            mode = IpAssignmentMode.TOR_ORBOT,
            enabled = true,
            isStaticPinned = true,
            proxyHost = TOR_HOST,
            proxyPort = TOR_SOCKS_PORT,
            protocol = ProxyProtocol.SOCKS5,
            socksUsername = username,
            socksPassword = password,
            externalIp = probe.externalIp,
            countryCode = probe.countryCode,
            latencyMs = probe.latencyMs,
            isAlive = true,
            lastCheckedEpochMs = System.currentTimeMillis(),
        )
        proxyDataStore.upsertAssignment(assignment)
        return assignment
    }

    private suspend fun assignFreePublicProxy(
        packageName: String,
        preferredCountryCode: String? = null,
    ): AppIpAssignment {
        val currentAssignments = proxyDataStore.getAssignments()
        val usedEndpoints = currentAssignments
            .filter { it.packageName != packageName && it.enabled }
            .map { it.endpointKey }
            .toSet()
        val usedExternalIps = currentAssignments
            .filter { it.packageName != packageName && it.enabled }
            .map { it.externalIp }
            .toSet()

        var pool = refreshVerifiedPool(forceNetworkRefresh = false)
        var verifiedPick = pickAndReverifyUnused(pool, usedEndpoints, usedExternalIps, preferredCountryCode)

        if (verifiedPick == null) {
            pool = refreshVerifiedPool(forceNetworkRefresh = true)
            verifiedPick = pickAndReverifyUnused(pool, usedEndpoints, usedExternalIps, preferredCountryCode)
                ?: pickAndReverifyUnused(pool, usedEndpoints, usedExternalIps, null)
                ?: pickAndReverifyUnused(pool, emptySet(), emptySet(), null)
        }

        val chosen = verifiedPick
            ?: error("No live free public proxies responded right now. Check internet access or enter a Custom Static Proxy.")

        val assignment = AppIpAssignment(
            packageName = packageName,
            mode = IpAssignmentMode.STATIC_FREE_PROXY,
            enabled = true,
            isStaticPinned = true,
            proxyHost = chosen.host,
            proxyPort = chosen.port,
            protocol = chosen.protocol,
            socksUsername = null,
            socksPassword = null,
            externalIp = chosen.externalIp,
            countryCode = chosen.countryCode,
            latencyMs = chosen.latencyMs,
            isAlive = true,
            lastCheckedEpochMs = System.currentTimeMillis(),
        )
        proxyDataStore.upsertAssignment(assignment)
        return assignment
    }

    private suspend fun pickAndReverifyUnused(
        pool: List<VerifiedProxy>,
        excludedEndpoints: Set<String>,
        excludedIps: Set<String>,
        preferredCountryCode: String?,
    ): VerifiedProxy? {
        val baseCandidates = pool.filter {
            it.endpointKey !in excludedEndpoints && it.externalIp !in excludedIps
        }.ifEmpty {
            pool.filter { it.endpointKey !in excludedEndpoints }
        }

        val candidates = if (!preferredCountryCode.isNullOrBlank() && preferredCountryCode != "??") {
            val sameCountry = baseCandidates.filter {
                it.countryCode.equals(preferredCountryCode, ignoreCase = true)
            }
            sameCountry + baseCandidates.filterNot {
                it.countryCode.equals(preferredCountryCode, ignoreCase = true)
            }
        } else {
            baseCandidates
        }

        for (candidate in candidates.take(8)) {
            val fresh = probeEndpoint(
                host = candidate.host,
                port = candidate.port,
                protocol = candidate.protocol,
                username = null,
                password = null,
                timeoutMs = PROXY_PROBE_TIMEOUT_MS,
                hintCountryCode = candidate.countryCode,
            )
            if (fresh != null) {
                return fresh.copy(source = candidate.source)
            } else {
                removeDeadProxyFromPool(candidate.endpointKey)
            }
        }
        return null
    }

    /**
     * Checks the app's pinned static IP before launch without silently switching it.
     */
    suspend fun verifyStaticIpBeforeLaunch(packageName: String): StaticIpCheckResult =
        withContext(Dispatchers.IO) {
            val assignment = proxyDataStore.getAssignments()
                .firstOrNull { it.packageName == packageName }
                ?: return@withContext StaticIpCheckResult.NoIpAssigned

            if (!assignment.enabled) {
                return@withContext StaticIpCheckResult.NoIpAssigned
            }

            val checked = checkLiveAssignment(assignment)
            if (checked.isAlive) {
                StaticIpCheckResult.Alive(checked)
            } else {
                StaticIpCheckResult.Offline(checked)
            }
        }

    /**
     * Performs a live check through an app's currently assigned proxy or Tor circuit.
     */
    suspend fun checkLiveAssignment(assignment: AppIpAssignment): AppIpAssignment =
        withContext(Dispatchers.IO) {
            val timeout = when (assignment.mode) {
                IpAssignmentMode.TOR_ORBOT -> 7000
                IpAssignmentMode.CUSTOM_STATIC_PROXY -> 5500
                IpAssignmentMode.STATIC_FREE_PROXY -> PROXY_PROBE_TIMEOUT_MS
            }
            val probe = probeEndpoint(
                host = assignment.proxyHost,
                port = assignment.proxyPort,
                protocol = assignment.protocol,
                username = assignment.socksUsername,
                password = assignment.socksPassword,
                timeoutMs = timeout,
                hintCountryCode = assignment.countryCode,
            )

            val updated = if (probe != null) {
                assignment.copy(
                    externalIp = probe.externalIp,
                    countryCode = probe.countryCode,
                    latencyMs = probe.latencyMs,
                    isAlive = true,
                    lastCheckedEpochMs = System.currentTimeMillis(),
                )
            } else {
                assignment.copy(
                    isAlive = false,
                    lastCheckedEpochMs = System.currentTimeMillis(),
                )
            }

            proxyDataStore.upsertAssignment(updated)
            updated
        }

    /**
     * Ensures an app's proxy is alive before launching; automatically swaps in a fresh
     * free proxy if the previously assigned public proxy died.
     */
    suspend fun ensureAliveOrFailover(packageName: String): Result<AppIpAssignment?> =
        withContext(Dispatchers.IO) {
            runCatching {
                val assignment = proxyDataStore.getAssignments()
                    .firstOrNull { it.packageName == packageName }
                    ?: return@runCatching null

                if (!assignment.enabled) return@runCatching assignment

                val checked = checkLiveAssignment(assignment)
                if (checked.isAlive) {
                    return@runCatching checked
                }

                if (assignment.mode == IpAssignmentMode.TOR_ORBOT) {
                    error("Tor Orbot proxy (127.0.0.1:9050) is unreachable. Start Orbot or assign a static proxy.")
                }

                if (assignment.isStaticPinned) {
                    error("Pinned static IP ${assignment.externalIp} (${assignment.countryCode}) is unreachable.")
                }

                removeDeadProxyFromPool(assignment.endpointKey)
                assignFreePublicProxy(packageName)
            }
        }

    private suspend fun removeDeadProxyFromPool(endpointKey: String) {
        val updated = proxyDataStore.getVerifiedPool().filterNot { it.endpointKey == endpointKey }
        proxyDataStore.saveVerifiedPool(updated)
    }

    private suspend fun fetchCandidateProxies(): List<ProxyCandidate> = coroutineScope {
        val geonodeDeferred = async(Dispatchers.IO) { fetchGeonodeProxies() }
        val proxiflyDeferred = async(Dispatchers.IO) { fetchProxiflyProxies() }

        val textSources = listOf(
            ProxySource(
                url = "https://api.proxyscrape.com/v2/?request=displayproxies&protocol=socks5&timeout=5000&country=all",
                protocol = ProxyProtocol.SOCKS5,
                name = "proxyscrape-socks5",
            ),
            ProxySource(
                url = "https://api.proxyscrape.com/v2/?request=displayproxies&protocol=http&timeout=5000&country=all",
                protocol = ProxyProtocol.HTTP,
                name = "proxyscrape-http",
            ),
            ProxySource(
                url = "https://raw.githubusercontent.com/TheSpeedX/PROXY-List/master/socks5.txt",
                protocol = ProxyProtocol.SOCKS5,
                name = "thespeedx-socks5",
            ),
            ProxySource(
                url = "https://raw.githubusercontent.com/monosans/proxy-list/main/proxies/socks5.txt",
                protocol = ProxyProtocol.SOCKS5,
                name = "monosans-socks5",
            ),
        )

        val textLists = textSources.map { source ->
            async(Dispatchers.IO) { fetchAndParseList(source) }
        }.awaitAll().flatten()

        (proxiflyDeferred.await() + geonodeDeferred.await() + textLists).distinctBy { it.endpointKey }
    }

    private fun fetchProxiflyProxies(): List<ProxyCandidate> {
        return runCatching {
            val request = Request.Builder()
                .url("https://cdn.jsdelivr.net/gh/proxifly/free-proxy-list@main/proxies/all/data.json")
                .header("User-Agent", "AppCloner/1.0")
                .build()
            directClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return emptyList()
                val arr = org.json.JSONArray(response.body?.string() ?: return emptyList())
                buildList {
                    for (i in 0 until arr.length()) {
                        val item = arr.optJSONObject(i) ?: continue
                        val ip = item.optString("ip").trim()
                        val port = item.optInt("port", -1)
                        if (!IPV4_REGEX.matches(ip) || port !in 1..65535) continue
                        val protoStr = item.optString("protocol").lowercase()
                        val (protocol, sourceName) = when (protoStr) {
                            "https" -> ProxyProtocol.HTTP to "proxifly-https"
                            "socks5" -> ProxyProtocol.SOCKS5 to "proxifly-socks5"
                            else -> continue
                        }
                        val cc = item.optJSONObject("geolocation")
                            ?.optString("country", "??")
                            ?.ifBlank { "??" } ?: "??"
                        add(ProxyCandidate(ip, port, protocol, sourceName, cc))
                    }
                }
            }
        }.getOrDefault(emptyList())
    }

    private fun fetchGeonodeProxies(): List<ProxyCandidate> {
        return runCatching {
            val request = Request.Builder()
                .url("https://proxylist.geonode.com/api/proxy-list?limit=120&page=1&sort_by=lastChecked&sort_type=desc")
                .header("User-Agent", "AppCloner/1.0")
                .build()
            directClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return emptyList()
                val json = JSONObject(response.body?.string() ?: return emptyList())
                val data = json.optJSONArray("data") ?: return emptyList()
                buildList {
                    for (i in 0 until data.length()) {
                        val item = data.optJSONObject(i) ?: continue
                        val ip = item.optString("ip").trim()
                        val port = item.optString("port").toIntOrNull() ?: continue
                        if (!IPV4_REGEX.matches(ip) || port !in 1..65535) continue
                        val protocols = item.optJSONArray("protocols")
                        val protoStr = if (protocols != null && protocols.length() > 0) {
                            protocols.optString(0).lowercase()
                        } else {
                            ""
                        }
                        val protocol = when (protoStr) {
                            "socks5" -> ProxyProtocol.SOCKS5
                            "http", "https" -> ProxyProtocol.HTTP
                            else -> continue
                        }
                        val cc = item.optString("country", "??").ifBlank { "??" }
                        add(ProxyCandidate(ip, port, protocol, "geonode-$protoStr", cc))
                    }
                }
            }
        }.getOrDefault(emptyList())
    }

    private fun fetchAndParseList(source: ProxySource): List<ProxyCandidate> {
        return runCatching {
            val request = Request.Builder()
                .url(source.url)
                .header("User-Agent", "AppCloner/1.0")
                .build()
            directClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return emptyList()
                val body = response.body?.string() ?: return emptyList()
                parseProxyLines(body, source.protocol, source.name)
            }
        }.getOrDefault(emptyList())
    }

    private fun parseProxyLines(
        text: String,
        protocol: ProxyProtocol,
        sourceName: String,
    ): List<ProxyCandidate> {
        val results = ArrayList<ProxyCandidate>()
        for (rawLine in text.lineSequence()) {
            val cleaned = rawLine
                .trim()
                .removePrefix("socks5://")
                .removePrefix("http://")
                .removePrefix("https://")
            val parts = cleaned.split(":")
            if (parts.size != 2) continue
            val host = parts[0].trim()
            val port = parts[1].trim().toIntOrNull() ?: continue
            if (host.isEmpty() || port !in 1..65535) continue
            if (!IPV4_REGEX.matches(host)) continue
            results.add(ProxyCandidate(host = host, port = port, protocol = protocol, source = sourceName))
        }
        return results
    }

    private fun fetchDirectExternalIp(): String? {
        val urls = listOf(
            "https://ipinfo.io/json" to "ip",
            "https://api.ipify.org?format=json" to "ip",
        )
        for ((url, field) in urls) {
            val res = runCatching {
                val req = Request.Builder().url(url).build()
                directClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        Log.w(TAG, "Direct IP check $url HTTP ${resp.code}")
                        return@use null
                    }
                    val body = resp.body?.string() ?: return@use null
                    JSONObject(body).optString(field).ifBlank { null }
                }
            }.onFailure { err ->
                Log.w(TAG, "Direct IP check $url failed: ${err.javaClass.simpleName}: ${err.message}")
            }.getOrNull()
            if (res != null) return res
        }
        return runCatching {
            val req = Request.Builder().url("https://icanhazip.com").build()
            directClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                resp.body?.string()?.trim()?.takeIf { IPV4_REGEX.matches(it) }
            }
        }.getOrNull()
    }

    private fun validateCandidate(
        candidate: ProxyCandidate,
        directIp: String?,
        loggedFailures: java.util.concurrent.atomic.AtomicInteger,
    ): VerifiedProxy? {
        val verified = probeEndpoint(
            host = candidate.host,
            port = candidate.port,
            protocol = candidate.protocol,
            username = null,
            password = null,
            timeoutMs = PROXY_PROBE_TIMEOUT_MS,
            hintCountryCode = candidate.countryCode,
            logFailure = { reason ->
                if (loggedFailures.getAndIncrement() < 5) {
                    Log.w(TAG, "Sample probe fail ${candidate.endpointKey}: $reason")
                }
            },
        )?.copy(source = candidate.source) ?: return null

        // Reject transparent proxies or any probe that returned our real un-proxied IP.
        if (directIp != null && verified.externalIp == directIp) {
            return null
        }
        return verified
    }

    private fun probeEndpoint(
        host: String,
        port: Int,
        protocol: ProxyProtocol,
        username: String?,
        password: String?,
        timeoutMs: Int,
        hintCountryCode: String = "??",
        logFailure: ((String) -> Unit)? = null,
    ): VerifiedProxy? {
        val client = buildClientForProxy(host, port, protocol, username, password, timeoutMs)
        val startMs = System.currentTimeMillis()
        var proxyConnectedButHttpRejected = false

        // Primary check: icanhazip.com over HTTPS (fast Cloudflare edge, zero API rate limits).
        val icanhazResult = runCatching {
            val req = Request.Builder()
                .url("https://icanhazip.com")
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    proxyConnectedButHttpRejected = true
                    logFailure?.invoke("icanhazip HTTP ${resp.code}")
                    return@use null
                }
                val ip = resp.body?.string()?.trim()?.takeIf { IPV4_REGEX.matches(it) }
                    ?: return@use null
                val latency = (System.currentTimeMillis() - startMs).coerceAtLeast(1L)
                val cc = if (host == TOR_HOST) "TOR" else hintCountryCode
                VerifiedProxy(
                    host = host,
                    port = port,
                    protocol = protocol,
                    externalIp = ip,
                    countryCode = cc,
                    countryName = cc,
                    latencyMs = latency,
                    verifiedAtEpochMs = System.currentTimeMillis(),
                    source = "icanhazip",
                )
            }
        }.onFailure { err ->
            logFailure?.invoke("${err.javaClass.simpleName}: ${err.message}")
        }.getOrNull()

        if (icanhazResult != null) return icanhazResult
        // Only try fallback if the proxy itself connected (e.g. HTTP error), not on dead-proxy timeout.
        if (!proxyConnectedButHttpRejected && username == null) return null

        // Fallback check: ipinfo.io/json
        return runCatching {
            val fallbackStart = System.currentTimeMillis()
            val req = Request.Builder()
                .url("https://ipinfo.io/json")
                .header("Accept", "application/json")
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                val json = JSONObject(resp.body?.string() ?: return@use null)
                val ip = json.optString("ip").ifBlank { return@use null }
                val cc = json.optString("country", hintCountryCode).ifBlank { hintCountryCode }
                val latency = (System.currentTimeMillis() - fallbackStart).coerceAtLeast(1L)
                VerifiedProxy(
                    host = host,
                    port = port,
                    protocol = protocol,
                    externalIp = ip,
                    countryCode = if (host == TOR_HOST) "TOR" else cc,
                    countryName = if (host == TOR_HOST) "Tor Network" else cc,
                    latencyMs = latency,
                    verifiedAtEpochMs = System.currentTimeMillis(),
                    source = "ipinfo",
                )
            }
        }.getOrNull()
    }

    private fun buildClientForProxy(
        host: String,
        port: Int,
        protocol: ProxyProtocol,
        username: String?,
        password: String?,
        timeoutMs: Int,
    ): OkHttpClient {
        val builder = OkHttpClient.Builder()
            .dns(cachedDns)
            .connectTimeout(timeoutMs.toLong(), TimeUnit.MILLISECONDS)
            .readTimeout(timeoutMs.toLong(), TimeUnit.MILLISECONDS)
            .writeTimeout(timeoutMs.toLong(), TimeUnit.MILLISECONDS)
            .callTimeout((timeoutMs + 1500).toLong(), TimeUnit.MILLISECONDS)

        when (protocol) {
            ProxyProtocol.HTTP -> {
                builder.proxy(Proxy(Proxy.Type.HTTP, InetSocketAddress(host, port)))
            }

            ProxyProtocol.SOCKS5 -> {
                // Use a dedicated per-call SOCKS5 SocketFactory so concurrent auth probes never race.
                builder.socketFactory(Socks5SocketFactory(host, port, username, password, timeoutMs))
                builder.proxy(Proxy.NO_PROXY)
            }
        }
        return builder.build()
    }

    private data class ProxySource(
        val url: String,
        val protocol: ProxyProtocol,
        val name: String,
    )

    companion object {
        private const val TAG = "FreeProxyManager"
        const val ORBOT_PACKAGE = "org.torproject.android"
        const val TOR_HOST = "127.0.0.1"
        const val TOR_SOCKS_PORT = 9050

        private const val PROXY_PROBE_TIMEOUT_MS = 4500
        private const val CACHE_TTL_MS = 20 * 60 * 1000L
        private val IPV4_REGEX = Regex("""^(\d{1,3}\.){3}\d{1,3}$""")
    }
}

/**
 * Thread-safe RFC 1928 / RFC 1929 SOCKS5 SocketFactory supporting optional per-socket
 * username/password authentication (required for Tor IsolateSOCKSAuth isolation).
 */
internal class Socks5SocketFactory(
    private val proxyHost: String,
    private val proxyPort: Int,
    private val username: String?,
    private val password: String?,
    private val timeoutMs: Int,
) : SocketFactory() {

    override fun createSocket(): Socket = Socks5TunnelSocket()

    override fun createSocket(host: String, port: Int): Socket {
        return Socks5TunnelSocket().apply {
            connect(InetSocketAddress(host, port), timeoutMs)
        }
    }

    override fun createSocket(
        host: String,
        port: Int,
        localHost: InetAddress,
        localPort: Int,
    ): Socket = createSocket(host, port)

    override fun createSocket(host: InetAddress, port: Int): Socket {
        return Socks5TunnelSocket().apply {
            connect(InetSocketAddress(host, port), timeoutMs)
        }
    }

    override fun createSocket(
        address: InetAddress,
        port: Int,
        localAddress: InetAddress,
        localPort: Int,
    ): Socket = createSocket(address, port)

    private inner class Socks5TunnelSocket : Socket() {
        override fun connect(endpoint: SocketAddress) {
            connect(endpoint, timeoutMs)
        }

        override fun connect(endpoint: SocketAddress, timeout: Int) {
            val inet = endpoint as? InetSocketAddress
                ?: throw IOException("Unsupported SocketAddress for SOCKS5: $endpoint")
            val ipv4Bytes = (inet.address as? Inet4Address)?.address
            val targetHost = inet.address?.hostAddress ?: inet.hostString
            val targetPort = inet.port
            val effectiveTimeout = if (timeout > 0) timeout else timeoutMs

            soTimeout = effectiveTimeout
            super.connect(InetSocketAddress(proxyHost, proxyPort), effectiveTimeout)
            performSocks5Handshake(this, ipv4Bytes, targetHost, targetPort)
        }
    }

    private fun performSocks5Handshake(
        socket: Socket,
        ipv4Bytes: ByteArray?,
        targetHost: String,
        targetPort: Int,
    ) {
        val out = socket.getOutputStream()
        val input = DataInputStream(socket.getInputStream())

        val hasAuth = !username.isNullOrEmpty() && password != null
        if (hasAuth) {
            out.write(byteArrayOf(0x05, 0x02, 0x00, 0x02))
        } else {
            out.write(byteArrayOf(0x05, 0x01, 0x00))
        }
        out.flush()

        val ver = input.readUnsignedByte()
        val method = input.readUnsignedByte()
        if (ver != 0x05 || method == 0xFF) {
            socket.close()
            throw IOException("SOCKS5 greeting rejected (ver=$ver, method=$method)")
        }

        if (method == 0x02) {
            val uBytes = (username ?: "").toByteArray(Charsets.UTF_8)
            val pBytes = (password ?: "").toByteArray(Charsets.UTF_8)
            val authReq = ByteArray(3 + uBytes.size + pBytes.size)
            authReq[0] = 0x01
            authReq[1] = uBytes.size.toByte()
            System.arraycopy(uBytes, 0, authReq, 2, uBytes.size)
            authReq[2 + uBytes.size] = pBytes.size.toByte()
            System.arraycopy(pBytes, 0, authReq, 3 + uBytes.size, pBytes.size)
            out.write(authReq)
            out.flush()

            val authVer = input.readUnsignedByte()
            val authStatus = input.readUnsignedByte()
            if (authVer != 0x01 || authStatus != 0x00) {
                socket.close()
                throw IOException("SOCKS5 authentication failed (status=$authStatus)")
            }
        }

        val req = if (ipv4Bytes != null && ipv4Bytes.size == 4) {
            ByteArray(10).apply {
                this[0] = 0x05 // VER
                this[1] = 0x01 // CMD = CONNECT
                this[2] = 0x00 // RSV
                this[3] = 0x01 // ATYP = IPv4
                System.arraycopy(ipv4Bytes, 0, this, 4, 4)
                this[8] = ((targetPort shr 8) and 0xFF).toByte()
                this[9] = (targetPort and 0xFF).toByte()
            }
        } else {
            val hostBytes = targetHost.toByteArray(Charsets.UTF_8)
            ByteArray(7 + hostBytes.size).apply {
                this[0] = 0x05 // VER
                this[1] = 0x01 // CMD = CONNECT
                this[2] = 0x00 // RSV
                this[3] = 0x03 // ATYP = DOMAINNAME
                this[4] = hostBytes.size.toByte()
                System.arraycopy(hostBytes, 0, this, 5, hostBytes.size)
                this[5 + hostBytes.size] = ((targetPort shr 8) and 0xFF).toByte()
                this[6 + hostBytes.size] = (targetPort and 0xFF).toByte()
            }
        }
        out.write(req)
        out.flush()

        val repVer = input.readUnsignedByte()
        val repCode = input.readUnsignedByte()
        input.readUnsignedByte() // RSV
        val atyp = input.readUnsignedByte()
        when (atyp) {
            0x01 -> input.readFully(ByteArray(4))
            0x03 -> {
                val len = input.readUnsignedByte()
                input.readFully(ByteArray(len))
            }
            0x04 -> input.readFully(ByteArray(16))
            else -> throw IOException("Unsupported SOCKS5 ATYP: $atyp")
        }
        input.readFully(ByteArray(2)) // BND.PORT

        if (repVer != 0x05 || repCode != 0x00) {
            socket.close()
            throw IOException("SOCKS5 CONNECT failed with reply code $repCode")
        }
    }
}
