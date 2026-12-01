package com.selfuse.jarviswatch.agent

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import okhttp3.Dns
import okhttp3.OkHttpClient
import java.io.Closeable
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class VertexNetSession(
    val client: OkHttpClient,
    val usingBluetooth: Boolean,
    val transportLabel: String,
    private val onClose: () -> Unit,
) : Closeable {
    override fun close() {
        runCatching { onClose() }
    }
}

/**
 * Forces Vertex AI / OAuth2 / Cloud TTS traffic onto the paired phone's
 * TRANSPORT_BLUETOOTH companion network (inheriting the phone's default VPN/proxy)
 * even while Watch Wi-Fi remains connected to Home LAN.
 */
object VertexNetworkRouter {
    private val baseHttp: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(35, TimeUnit.SECONDS)
        .writeTimeout(20, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    @Volatile
    private var cachedBtKey: String = ""

    @Volatile
    private var cachedBtClient: OkHttpClient? = null

    fun isBluetoothNetworkAvailable(ctx: Context): Boolean {
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
        return findExistingBluetoothNetwork(cm) != null
    }

    fun acquireSession(
        ctx: Context,
        connectSec: Long = 6L,
        readSec: Long = 45L,
        writeSec: Long = 45L,
    ): VertexNetSession {
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        if (cm == null) {
            return VertexNetSession(
                client = baseHttp.newBuilder()
                    .connectTimeout(connectSec, TimeUnit.SECONDS)
                    .readTimeout(readSec, TimeUnit.SECONDS)
                    .writeTimeout(writeSec, TimeUnit.SECONDS)
                    .build(),
                usingBluetooth = false,
                transportLabel = "手表直连",
                onClose = {},
            )
        }

        var registeredCallback: ConnectivityManager.NetworkCallback? = null
        var btNet: Network? = findExistingBluetoothNetwork(cm)

        if (btNet == null) {
            val netRef = AtomicReference<Network?>(null)
            val latch = CountDownLatch(1)
            val cb = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    netRef.compareAndSet(null, network)
                    latch.countDown()
                }

                override fun onUnavailable() {
                    latch.countDown()
                }
            }
            val req = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_BLUETOOTH)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build()
            val requested = runCatching {
                cm.requestNetwork(req, cb, 2200)
                true
            }.getOrDefault(false)

            if (requested) {
                registeredCallback = cb
                runCatching { latch.await(2300L, TimeUnit.MILLISECONDS) }
                btNet = netRef.get()
            }
        }

        val cleanup: () -> Unit = {
            registeredCallback?.let { cb ->
                runCatching { cm.unregisterNetworkCallback(cb) }
            }
        }

        if (btNet != null) {
            return runCatching {
                buildBluetoothSession(cm, btNet, connectSec, readSec, writeSec, cleanup)
            }.getOrElse {
                cleanup()
                buildDirectSession(connectSec, readSec, writeSec)
            }
        }

        cleanup()
        return buildDirectSession(connectSec, readSec, writeSec)
    }

    private fun buildDirectSession(connectSec: Long, readSec: Long, writeSec: Long): VertexNetSession {
        val client = baseHttp.newBuilder()
            .connectTimeout(connectSec, TimeUnit.SECONDS)
            .readTimeout(readSec, TimeUnit.SECONDS)
            .writeTimeout(writeSec, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
        return VertexNetSession(
            client = client,
            usingBluetooth = false,
            transportLabel = "手表直连",
            onClose = {},
        )
    }

    private fun buildBluetoothSession(
        cm: ConnectivityManager,
        btNet: Network,
        connectSec: Long,
        readSec: Long,
        writeSec: Long,
        cleanup: () -> Unit,
    ): VertexNetSession {
        val hp = runCatching { cm.getLinkProperties(btNet)?.httpProxy }.getOrNull()
        val hpHost = hp?.host?.trim().orEmpty()
        val hpPort = hp?.port ?: 0
        val btKey = "${btNet.networkHandle}|$hpHost:$hpPort"
        val label = if (hp != null && hpHost.isNotBlank() && hpPort > 0) {
            "蓝牙代理($hpHost:$hpPort)"
        } else {
            "手机蓝牙代理"
        }

        val sharedBase = synchronized(this) {
            if (cachedBtKey == btKey && cachedBtClient != null) {
                cachedBtClient!!
            } else {
                val builder = baseHttp.newBuilder()
                    .retryOnConnectionFailure(true)
                val netDns = object : Dns {
                    override fun lookup(hostname: String) =
                        runCatching { btNet.getAllByName(hostname).toList() }
                            .getOrElse { Dns.SYSTEM.lookup(hostname) }
                }
                if (hp != null && hpHost.isNotBlank() && hpPort > 0) {
                    builder.proxy(Proxy(Proxy.Type.HTTP, InetSocketAddress(hpHost, hpPort)))
                    val isLoopback = hpHost == "127.0.0.1" || hpHost.equals("localhost", ignoreCase = true) || hpHost == "::1"
                    if (!isLoopback) {
                        builder.socketFactory(btNet.socketFactory)
                        builder.dns(netDns)
                    }
                } else {
                    builder.socketFactory(btNet.socketFactory)
                    builder.dns(netDns)
                    builder.proxy(Proxy.NO_PROXY)
                }
                val created = builder.build()
                cachedBtKey = btKey
                cachedBtClient = created
                created
            }
        }

        val sessionClient = sharedBase.newBuilder()
            .connectTimeout(connectSec, TimeUnit.SECONDS)
            .readTimeout(readSec, TimeUnit.SECONDS)
            .writeTimeout(writeSec, TimeUnit.SECONDS)
            .build()

        return VertexNetSession(
            client = sessionClient,
            usingBluetooth = true,
            transportLabel = label,
            onClose = cleanup,
        )
    }

    @Suppress("DEPRECATION")
    private fun findExistingBluetoothNetwork(cm: ConnectivityManager): Network? {
        var candidate: Network? = null
        for (net in cm.allNetworks) {
            val caps = runCatching { cm.getNetworkCapabilities(net) }.getOrNull() ?: continue
            if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_BLUETOOTH)) continue
            if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) continue
            if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) {
                return net
            }
            if (candidate == null) {
                candidate = net
            }
        }
        return candidate
    }
}
