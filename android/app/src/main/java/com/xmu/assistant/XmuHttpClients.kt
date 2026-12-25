package com.xmu.assistant

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import java.net.Inet4Address
import java.net.InetAddress
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.Dns
import okhttp3.OkHttpClient

internal class Ipv4FirstDns(
    private val delegate: Dns = Dns.SYSTEM,
    private val ipv4OnlyWhenAvailable: Boolean = false,
) : Dns {
    override fun lookup(hostname: String): List<InetAddress> {
        val addresses = delegate.lookup(hostname)
        val normalized = hostname.trimEnd('.').lowercase(Locale.US)
        if (normalized != XMU_DOMAIN && !normalized.endsWith(".$XMU_DOMAIN")) return addresses
        val ipv4 = addresses.filterIsInstance<Inet4Address>()
        if (ipv4OnlyWhenAvailable && ipv4.isNotEmpty()) return ipv4
        return ipv4 + addresses.filterNot { it is Inet4Address }
    }

    private companion object {
        const val XMU_DOMAIN = "xmu.edu.cn"
    }
}

internal class CachingDns(
    private val delegate: Dns,
    private val ttlMillis: Long = 90_000L,
    private val nowMillis: () -> Long = System::currentTimeMillis,
) : Dns {
    private data class CachedEntry(
        val addresses: List<InetAddress>,
        val resolvedAtMillis: Long,
    )

    private val cache = ConcurrentHashMap<String, CachedEntry>()

    override fun lookup(hostname: String): List<InetAddress> {
        val key = hostname.trimEnd('.').lowercase(Locale.US)
        val now = nowMillis()
        val existing = cache[key]
        if (existing != null && now - existing.resolvedAtMillis in 0 until ttlMillis && existing.addresses.isNotEmpty()) {
            return existing.addresses
        }
        val resolved = delegate.lookup(hostname)
        if (resolved.isNotEmpty()) {
            cache[key] = CachedEntry(resolved, nowMillis())
        }
        return resolved
    }

    fun invalidate(hostname: String) {
        cache.remove(hostname.trimEnd('.').lowercase(Locale.US))
    }

    fun clear() {
        cache.clear()
    }
}

internal object XmuHttpClients {
    internal val dns = CachingDns(Ipv4FirstDns(ipv4OnlyWhenAvailable = true))
    internal val connectionPool = ConnectionPool(12, 5, TimeUnit.MINUTES)

    private val base = OkHttpClient.Builder()
        // The emulator currently has no usable IPv6 route to XMU. Keep IPv6
        // as a fallback for IPv6-only XMU records, but never let a broken AAAA
        // record win when a usable A record is available.
        .dns(dns)
        .connectionPool(connectionPool)
        .eventListenerFactory(NetworkTimingEventListenerFactory(BuildConfig.NETWORK_METRICS))
        .build()

    // A8 口径声明：connect 8s vs PC 端 requests (6, 15) 的 6s——移动网络 RTT 抖动
    // 更大，略宽以减少弱网误超时；read 两侧一致 15s。有意差异，统一前需真机弱网回归。
    val login: OkHttpClient = base.newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        // callTimeout 兜底整次调用（含重定向链）：无它时成绩 follow 上限 16 跳 ×
        // 各 23s 可把一次请求拖到数分钟，弱网下占死调用方协程。
        .callTimeout(30, TimeUnit.SECONDS)
        .build()

    val query: OkHttpClient = base.newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .callTimeout(30, TimeUnit.SECONDS)
        .build()

    /** Engine.IO keeps the upgraded connection open; HTTP redirect following stays disabled. */
    val webSocket: OkHttpClient = base.newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(0, TimeUnit.MILLISECONDS)
        .build()

    // 下载客户端关闭自动重定向：签名地址的同源 302 可能跳第三方 CDN，
    // OkHttp 跨主机跟随会保留手动附加的 Cookie 头（外泄会话凭据）。
    // 重定向由 FileDownloadTransport 手动逐跳跟随：同源保留 Cookie，跨主机剥离。
    // 使用独立 Dispatcher 隔离批量下载与前台查询，防止下载排队阻塞前台请求。
    val download: OkHttpClient = base.newBuilder()
        .dispatcher(
            Dispatcher().apply {
                maxRequests = 16
                maxRequestsPerHost = 6
            },
        )
        .followRedirects(false)
        .followSslRedirects(false)
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        // 大文件下载放宽整调上限：防止慢速滴流永久挂住 BoundedParallel.invokeAll。
        .callTimeout(10, TimeUnit.MINUTES)
        .build()

    val notification: OkHttpClient = base.newBuilder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .callTimeout(25, TimeUnit.SECONDS)
        .retryOnConnectionFailure(false)
        .build()

    val rank: OkHttpClient = query.newBuilder()
        .retryOnConnectionFailure(false)
        .build()

    fun onNetworkChanged() {
        dns.clear()
        connectionPool.evictAll()
    }

    fun prewarmXmuDns() {
        listOf("lnt.xmu.edu.cn", "jw.xmu.edu.cn").forEach { host ->
            runCatching { dns.lookup(host) }
        }
    }
}

internal object XmuNetworkObserver {
    private val registered = AtomicBoolean(false)
    private val networkGeneration = AtomicLong(0L)
    private val listeners = CopyOnWriteArrayList<() -> Unit>()
    @Volatile
    private var lastHandle: Long? = null

    fun register(context: Context) {
        if (!registered.compareAndSet(false, true)) return
        runCatching {
            val cm = context.applicationContext.getSystemService(ConnectivityManager::class.java)
                ?: return@runCatching
            cm.registerDefaultNetworkCallback(
                object : ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: Network) {
                        val handle = network.networkHandle
                        val previous = lastHandle
                        if (previous != null && previous != handle) {
                            XmuHttpClients.onNetworkChanged()
                        }
                        lastHandle = handle
                        networkGeneration.incrementAndGet()
                        listeners.forEach { listener -> runCatching { listener() } }
                    }

                    override fun onLost(network: Network) {
                        if (lastHandle == network.networkHandle) {
                            XmuHttpClients.onNetworkChanged()
                            lastHandle = null
                        }
                    }
                },
            )
        }
    }

    fun addNetworkAvailableListener(listener: () -> Unit): () -> Unit {
        listeners.add(listener)
        return { listeners.remove(listener) }
    }

    fun currentGeneration(): Long = networkGeneration.get()
}
