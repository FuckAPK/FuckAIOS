package org.lyaaz.fuckaios.hook

import android.net.TrafficStats
import io.github.libxposed.api.XposedInterface
import org.lyaaz.fuckaios.config.Feature
import java.lang.reflect.Method
import java.net.NetworkInterface
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

class FixVpnNetworkSpeedHook : PackageHook {

    override val name: String = "VpnNetSpeed"

    override val targetPackage: String = "com.android.systemui"

    override val targetProcess: String = "com.android.systemui"

    // Monotonic set of seen virtual VPN interface names so disconnecting a VPN
    // never drops its frozen eBPF cumulative counter and causes a 1-tick speed spike.
    private val trackedVirtualIfaces: MutableSet<String> = ConcurrentHashMap.newKeySet<String>().apply {
        addAll(DEFAULT_VIRTUAL_IFACES)
    }

    private val firstSubtractionLogged = AtomicBoolean(false)

    override fun hook(context: PackageHookContext) {
        val speedControllerClass = resolveSpeedControllerClass(context)
        val getTotalBytesMethod = speedControllerClass.getDeclaredMethod("getTotalBytes")

        val getRxBytesMethod = TrafficStats::class.java.getMethod("getRxBytes", String::class.java)
        val getTxBytesMethod = TrafficStats::class.java.getMethod("getTxBytes", String::class.java)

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
                    getRxBytesMethod = getRxBytesMethod,
                    getTxBytesMethod = getTxBytesMethod,
                )
                val adjusted = (baseTotal - subtracted).coerceAtLeast(0L)
                if (subtracted > 0L && firstSubtractionLogged.compareAndSet(false, true)) {
                    context.logI(
                        "active VPN subtraction verified: base=$baseTotal, virtual=$subtracted, " +
                            "adjusted=$adjusted, tracked=${trackedVirtualIfaces.sorted()}",
                    )
                }
                adjusted
            },
        )

        deoptimizeQuietly(context, speedControllerClass, "updateNetSpeed")
        deoptimizeQuietly(context, speedControllerClass, "updateSpeedLevel")

        context.logI("hooked SpeedControllerImpl.getTotalBytes successfully")
    }

    private fun computeVirtualIfaceBytes(
        context: PackageHookContext,
        getRxBytesMethod: Method,
        getTxBytesMethod: Method,
    ): Long {
        discoverLiveVirtualIfaces(context)
        var virtualTotal = 0L
        for (iface in trackedVirtualIfaces) {
            val rx = readIfaceBytes(getRxBytesMethod, iface)
            val tx = readIfaceBytes(getTxBytesMethod, iface)
            if (rx > 0L) virtualTotal += rx
            if (tx > 0L) virtualTotal += tx
        }
        return virtualTotal
    }

    private fun discoverLiveVirtualIfaces(context: PackageHookContext) {
        runCatching {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return
            while (interfaces.hasMoreElements()) {
                val ifaceName = interfaces.nextElement().name ?: continue
                if (isVirtualVpnInterface(ifaceName) && trackedVirtualIfaces.add(ifaceName)) {
                    context.logI("discovered virtual VPN interface: $ifaceName")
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
        val DEFAULT_VIRTUAL_IFACES = listOf("tun0", "tun1", "wg0", "wg1", "ppp0")
    }
}
