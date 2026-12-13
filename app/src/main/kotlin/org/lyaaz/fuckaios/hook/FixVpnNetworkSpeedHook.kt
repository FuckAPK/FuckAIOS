package org.lyaaz.fuckaios.hook

import android.annotation.SuppressLint
import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.TrafficStats
import android.os.SystemClock
import io.github.libxposed.api.XposedInterface
import org.lyaaz.fuckaios.config.Feature
import java.lang.reflect.Method
import java.net.NetworkInterface
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

class FixVpnNetworkSpeedHook : PackageHook {

    override val name: String = "VpnNetSpeed"

    override val targetPackage: String = "com.android.systemui"

    override val targetProcess: String = "com.android.systemui"

    // Live VPN interfaces currently up (from NetworkCallback and periodic fallback scan).
    private val liveVirtualIfaces: MutableSet<String> = ConcurrentHashMap.newKeySet()

    // Interfaces discovered via ConnectivityManager TRANSPORT_VPN callbacks (network -> ifaceName).
    private val callbackNetworkIfaces = ConcurrentHashMap<Network, String>()

    // Frozen cumulative totals for previously active VPN interfaces that have since disconnected,
    // so disconnecting a VPN never drops its eBPF counter and causes a 1-tick speed spike without
    // requiring ongoing per-second TrafficStats IPCs for dead interfaces.
    private val frozenVirtualIfaceBytes = ConcurrentHashMap<String, Long>()

    // Last observed cumulative rx+tx for live interfaces so we can freeze immediately on disconnect.
    private val lastLiveIfaceBytes = ConcurrentHashMap<String, Long>()

    private val lastFallbackScanMs = AtomicLong(0L)
    private val firstSubtractionLogged = AtomicBoolean(false)
    private val callbackRegistrationAttempted = AtomicBoolean(false)

    @Volatile
    private var registeredConnectivityManager: ConnectivityManager? = null

    @Volatile
    private var registeredCallback: ConnectivityManager.NetworkCallback? = null

    @Volatile
    private var getRxBytesMethod: Method? = null

    @Volatile
    private var getTxBytesMethod: Method? = null

    override fun hook(context: PackageHookContext) {
        val speedControllerClass = resolveSpeedControllerClass(context)
        val getTotalBytesMethod = speedControllerClass.getDeclaredMethod("getTotalBytes")

        val rxMethod = TrafficStats::class.java.getMethod("getRxBytes", String::class.java)
        val txMethod = TrafficStats::class.java.getMethod("getTxBytes", String::class.java)
        getRxBytesMethod = rxMethod
        getTxBytesMethod = txMethod

        ensureVpnNetworkCallbackRegistered(context)
        refreshVirtualIfacesFallback(context, force = true)

        context.hookMethod(
            executable = getTotalBytesMethod,
            localId = "systemui_speed_get_total_bytes",
            hooker = XposedInterface.Hooker { chain ->
                val baseTotal = (chain.proceed() as? Long) ?: 0L
                if (!context.isFeatureEnabled(Feature.VPN_NETWORK_SPEED)) {
                    return@Hooker baseTotal
                }
                if (baseTotal <= 0L) {
                    return@Hooker 0L
                }
                val subtracted = computeVirtualIfaceBytes(
                    context = context,
                    getRxBytesMethod = rxMethod,
                    getTxBytesMethod = txMethod,
                )
                val adjusted = (baseTotal - subtracted).coerceAtLeast(0L)
                if (subtracted > 0L && firstSubtractionLogged.compareAndSet(false, true)) {
                    context.logI(
                        "active VPN subtraction verified: base=$baseTotal, virtual=$subtracted, " +
                            "adjusted=$adjusted, live=${liveVirtualIfaces.sorted()}, " +
                            "frozen=${frozenVirtualIfaceBytes.keys.sorted()}",
                    )
                }
                adjusted
            },
        )

        deoptimizeQuietly(context, speedControllerClass, "updateNetSpeed")
        deoptimizeQuietly(context, speedControllerClass, "updateSpeedLevel")

        context.logI("hooked SpeedControllerImpl.getTotalBytes successfully")
    }

    override fun onUnload() {
        val cm = registeredConnectivityManager
        val cb = registeredCallback
        registeredConnectivityManager = null
        registeredCallback = null
        if (cm != null && cb != null) {
            runCatching { cm.unregisterNetworkCallback(cb) }
        }
        callbackNetworkIfaces.clear()
    }

    // Runs inside com.android.systemui, which already holds ACCESS_NETWORK_STATE.
    @SuppressLint("MissingPermission")
    private fun ensureVpnNetworkCallbackRegistered(context: PackageHookContext) {
        if (registeredCallback != null || callbackRegistrationAttempted.get()) {
            return
        }
        val app = runCatching {
            Class.forName("android.app.ActivityThread")
                .getMethod("currentApplication")
                .invoke(null) as? Context
        }.getOrNull() ?: return
        if (!callbackRegistrationAttempted.compareAndSet(false, true)) {
            return
        }
        runCatching {
            val cm = app.getSystemService(ConnectivityManager::class.java) ?: return
            val request = NetworkRequest.Builder()
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                .addTransportType(NetworkCapabilities.TRANSPORT_VPN)
                .build()
            val callback = object : ConnectivityManager.NetworkCallback() {
                override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
                    val ifaceName = linkProperties.interfaceName ?: return
                    val prev = callbackNetworkIfaces.put(network, ifaceName)
                    if (prev != null && prev != ifaceName) {
                        markIfaceDisconnectedIfUnused(prev)
                    }
                    markIfaceLive(context, ifaceName)
                }

                override fun onLost(network: Network) {
                    val ifaceName = callbackNetworkIfaces.remove(network) ?: return
                    markIfaceDisconnectedIfUnused(ifaceName)
                }
            }
            cm.registerNetworkCallback(request, callback)
            registeredConnectivityManager = cm
            registeredCallback = callback
        }.onFailure { tr ->
            context.logW("unable to register VPN NetworkCallback; relying on throttled interface scan", tr)
        }
    }

    private fun markIfaceLive(context: PackageHookContext, ifaceName: String) {
        frozenVirtualIfaceBytes.remove(ifaceName)
        if (liveVirtualIfaces.add(ifaceName)) {
            context.logI("discovered live virtual VPN interface: $ifaceName")
        }
    }

    private fun markIfaceDisconnectedIfUnused(ifaceName: String) {
        if (ifaceName in callbackNetworkIfaces.values) return
        if (liveVirtualIfaces.remove(ifaceName)) {
            val rxMethod = getRxBytesMethod
            val txMethod = getTxBytesMethod
            val finalTotal = if (rxMethod != null && txMethod != null) {
                readIfaceBytes(rxMethod, ifaceName) + readIfaceBytes(txMethod, ifaceName)
            } else {
                0L
            }
            val last = lastLiveIfaceBytes.remove(ifaceName) ?: 0L
            val frozen = maxOf(finalTotal, last)
            if (frozen > 0L) {
                frozenVirtualIfaceBytes[ifaceName] = frozen
            }
        }
    }

    private fun computeVirtualIfaceBytes(
        context: PackageHookContext,
        getRxBytesMethod: Method,
        getTxBytesMethod: Method,
    ): Long {
        ensureVpnNetworkCallbackRegistered(context)
        // Throttled fallback scan still catches kernel/root VPN interfaces (e.g. raw wg0)
        // that may not register with ConnectivityManager as TRANSPORT_VPN.
        refreshVirtualIfacesFallback(context, force = false)

        if (liveVirtualIfaces.isEmpty() && frozenVirtualIfaceBytes.isEmpty()) {
            return 0L
        }

        var virtualTotal = 0L
        for (iface in liveVirtualIfaces) {
            val rx = readIfaceBytes(getRxBytesMethod, iface)
            val tx = readIfaceBytes(getTxBytesMethod, iface)
            val total = rx + tx
            if (total > 0L) {
                lastLiveIfaceBytes[iface] = total
                virtualTotal += total
            }
        }
        for ((iface, frozen) in frozenVirtualIfaceBytes) {
            if (iface !in liveVirtualIfaces && frozen > 0L) {
                virtualTotal += frozen
            }
        }
        return virtualTotal
    }

    private fun refreshVirtualIfacesFallback(context: PackageHookContext, force: Boolean) {
        val now = SystemClock.uptimeMillis()
        val prev = lastFallbackScanMs.get()
        if (!force && now - prev < FALLBACK_SCAN_INTERVAL_MS) {
            return
        }
        if (!lastFallbackScanMs.compareAndSet(prev, now)) {
            return
        }
        runCatching {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return
            val seenNow = HashSet<String>()
            while (interfaces.hasMoreElements()) {
                val ifaceName = interfaces.nextElement().name ?: continue
                if (isVirtualVpnInterface(ifaceName)) {
                    seenNow.add(ifaceName)
                    markIfaceLive(context, ifaceName)
                }
            }
            // Freeze any fallback-discovered interface that has since disappeared.
            val callbackIfaces = callbackNetworkIfaces.values
            for (iface in liveVirtualIfaces) {
                if (iface !in seenNow && iface !in callbackIfaces) {
                    markIfaceDisconnectedIfUnused(iface)
                }
            }
        }
    }

    private fun readIfaceBytes(method: Method, iface: String): Long {
        return runCatching {
            val value = (method.invoke(null, iface) as? Long) ?: 0L
            if (value > 0L) value else 0L
        }.getOrDefault(0L)
    }

    private fun isVirtualVpnInterface(name: String): Boolean {
        if (name == "tunl0") {
            return false
        }
        return name.startsWith("tun") ||
            name.startsWith("tap") ||
            name.startsWith("wg") ||
            name.startsWith("ppp") ||
            name.startsWith("utun") ||
            name.startsWith("ipsec") ||
            name.startsWith("tailscale")
    }

    private fun deoptimizeQuietly(
        context: PackageHookContext,
        clazz: Class<*>,
        methodName: String,
    ) {
        runCatching {
            val method = clazz.getDeclaredMethod(methodName)
            val ok = context.module.deoptimize(method)
            if (!ok) {
                context.logW("deoptimize returned false for ${clazz.simpleName}.$methodName")
            }
        }.onFailure { tr ->
            context.logW("failed to deoptimize ${clazz.simpleName}.$methodName", tr)
        }
    }

    private fun resolveSpeedControllerClass(context: PackageHookContext): Class<*> {
        val candidates = ArrayList<Pair<String, ClassLoader>>()
        candidates.add("param.classLoader" to context.classLoader)
        runCatching {
            val activityThreadClass = Class.forName("android.app.ActivityThread")
            val app = activityThreadClass.getMethod("currentApplication").invoke(null)
            val appCl = app?.javaClass?.classLoader
            if (appCl != null && appCl !== context.classLoader) {
                candidates.add("currentApplication.classLoader" to appCl)
            }
        }
        var lastError: Throwable? = null
        for ((label, cl) in candidates) {
            try {
                val clazz = Class.forName(SPEED_CONTROLLER_CLASS, false, cl)
                context.logI("resolved $SPEED_CONTROLLER_CLASS via $label ($cl)")
                return clazz
            } catch (t: Throwable) {
                context.logW("class lookup failed via $label ($cl): ${t.javaClass.simpleName}: ${t.message}")
                lastError = t
            }
        }
        throw lastError ?: ClassNotFoundException(SPEED_CONTROLLER_CLASS)
    }

    private companion object {
        const val SPEED_CONTROLLER_CLASS = "com.zte.feature.speed.SpeedControllerImpl"
        const val FALLBACK_SCAN_INTERVAL_MS = 10_000L
    }
}
