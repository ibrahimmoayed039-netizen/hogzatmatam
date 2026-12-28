package com.example.queue

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkAddress
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.Socket

/**
 * يلتقط شبكة الواي فاي المحلية ولو بلا إنترنت، ويربط بها المقابس المحلية فقط.
 * لا نستعمل bindProcessToNetwork: باقي التطبيق (وواتساب) يبقى على الشبكة الافتراضية.
 */
object LocalWifi {
    private const val TIMEOUT_MS = 30_000
    private const val RETRY_MS = 5_000L
    private val main = Handler(Looper.getMainLooper())
    private var manager: ConnectivityManager? = null
    private var callback: ConnectivityManager.NetworkCallback? = null // يُعدّل على الخيط الرئيسي فقط

    @Volatile var network: Network? = null
        private set
    @Volatile private var addresses: List<LinkAddress> = emptyList()

    /** استدعاؤها أكثر من مرة لا يضر؛ الطلب يبقى ما دامت عملية التطبيق حية. */
    fun start(context: Context) {
        val app = context.applicationContext
        main.post {
            if (manager == null) manager = app.getSystemService(ConnectivityManager::class.java)
            register()
        }
    }

    private fun register() {
        val cm = manager ?: return
        if (callback != null) return
        // بلا NET_CAPABILITY_INTERNET عمداً
        val request = NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build()
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(n: Network) {
                if (n != network) addresses = emptyList()
                network = n
            }
            override fun onLinkPropertiesChanged(n: Network, lp: LinkProperties) {
                network = n
                addresses = lp.linkAddresses.filter { it.address is Inet4Address }
            }
            // الطلب يبقى مسجلاً، وسيصل onAvailable عند عودة الواي فاي
            override fun onLost(n: Network) {
                if (n == network) { network = null; addresses = emptyList() }
            }
            // يأتي بعد المهلة، والنظام يلغي الطلب تلقائياً، فنعيد تسجيله
            override fun onUnavailable() {
                main.post { callback = null }
                main.postDelayed({ register() }, RETRY_MS)
            }
        }
        runCatching {
            // المهلة (ومعها onUnavailable) متاحة من أندرويد 8
            if (Build.VERSION.SDK_INT >= 26) cm.requestNetwork(request, cb, TIMEOUT_MS)
            else cm.requestNetwork(request, cb)
        }.onSuccess { callback = cb }.onFailure {
            Log.w("LocalWifi", "requestNetwork failed", it)
            main.postDelayed({ register() }, RETRY_MS)
        }
    }

    /** مقبس غير متصل: مربوط بالواي فاي إن كان العنوان ضمن شبكته، وإلا عادي (مثل وضع نقطة الاتصال). */
    fun socket(ip: String): Socket {
        val net = network
        return if (net != null && onWifi(ip)) net.socketFactory.createSocket() else Socket()
    }

    private fun onWifi(ip: String): Boolean {
        val target = runCatching { InetAddress.getByName(ip).address }.getOrNull() ?: return false
        return addresses.any { link ->
            val own = link.address.address
            own.size == target.size && (0 until link.prefixLength).all { i ->
                ((own[i / 8].toInt() xor target[i / 8].toInt()) shr (7 - i % 8)) and 1 == 0
            }
        }
    }

    /** عناوين الجهاز المحلية، الواي فاي أولاً، بدون واجهات بيانات الشريحة. */
    fun localIps(): List<String> {
        val others = runCatching {
            NetworkInterface.getNetworkInterfaces().toList()
                .filterNot { it.name.startsWith("rmnet") || it.name.startsWith("ccmni") }
                .flatMap { it.inetAddresses.toList() }
        }.getOrDefault(emptyList())
        return (addresses.map { it.address } + others)
            .filter { it is Inet4Address && it.isSiteLocalAddress }
            .mapNotNull { it.hostAddress }.distinct()
    }
}
