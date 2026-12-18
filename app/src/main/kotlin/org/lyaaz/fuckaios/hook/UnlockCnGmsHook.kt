package org.lyaaz.fuckaios.hook

import android.content.pm.FeatureInfo
import android.os.Binder
import android.os.Handler
import android.os.Looper
import io.github.libxposed.api.XposedInterface
import org.lyaaz.fuckaios.config.Feature
import org.lyaaz.fuckaios.config.ModuleConfig
import java.lang.reflect.Constructor
import java.lang.reflect.Method

/**
 * Unlocks mainland China GMS restrictions (Quick Share / Nearby Share, Fast Pair, Location Sharing,
 * etc.) by hiding `cn.google.services` and `com.google.android.feature.services_updater` from
 * PackageManagerService.
 *
 * When toggled at runtime, invalidates the cross-process `hasSystemFeature` cache and restarts
 * `com.google.android.gms` so GMS re-evaluates `DeviceProperties.isLatchsky` and updates its
 * component states without requiring a reboot.
 */
class UnlockCnGmsHook : SystemServerHook {

    override val name: String = "UnlockCnGms"

    @Volatile
    private var attachedConfig: ModuleConfig? = null

    @Volatile
    private var attachedListener: ((Feature, Boolean) -> Unit)? = null

    @Volatile
    private var pendingRefreshHandler: Handler? = null

    @Volatile
    private var pendingRefreshRunnable: Runnable? = null

    override fun hook(context: SystemServerHookContext) {
        cleanup()

        val pmsClass = Class.forName(PMS_CLASS, false, context.classLoader)
        val hasSystemFeatureMethod = pmsClass.getDeclaredMethod(
            "hasSystemFeature",
            String::class.java,
            Int::class.javaPrimitiveType,
        )

        context.hookMethod(
            executable = hasSystemFeatureMethod,
            localId = "pms_has_system_feature",
            hooker = XposedInterface.Hooker { chain ->
                if (context.isFeatureEnabled(Feature.UNLOCK_CN_GMS)) {
                    val featureName = chain.args.getOrNull(0) as? String
                    if (featureName != null && featureName in HIDDEN_CN_GMS_FEATURES) {
                        return@Hooker false
                    }
                }
                chain.proceed()
            },
        )

        deoptimizeQuietly(
            context,
            IPACKAGE_MANAGER_BASE_CLASS,
            "hasSystemFeature",
            String::class.java,
            Int::class.javaPrimitiveType!!,
        )
        deoptimizeQuietly(
            context,
            PACKAGE_MANAGER_NATIVE_CLASS,
            "hasSystemFeature",
            String::class.java,
            Int::class.javaPrimitiveType!!,
        )

        val ipmImplClass = Class.forName(IPM_IMPL_CLASS, false, context.classLoader)
        val getSystemAvailableFeaturesMethod = ipmImplClass.getDeclaredMethod("getSystemAvailableFeatures")
        val parceledListSliceClass = Class.forName(PARCELED_LIST_SLICE_CLASS, false, context.classLoader)
        val getListMethod = parceledListSliceClass.getMethod("getList")
        val sliceCtor: Constructor<*> = parceledListSliceClass.getConstructor(List::class.java)

        context.hookMethod(
            executable = getSystemAvailableFeaturesMethod,
            localId = "pms_get_system_available_features",
            hooker = XposedInterface.Hooker { chain ->
                val result = chain.proceed() ?: return@Hooker null
                if (!context.isFeatureEnabled(Feature.UNLOCK_CN_GMS)) {
                    return@Hooker result
                }
                val rawList = runCatching { getListMethod.invoke(result) as? List<*> }.getOrNull()
                    ?: return@Hooker result
                var removed = false
                val filtered = ArrayList<Any?>(rawList.size)
                for (item in rawList) {
                    val featureName = (item as? FeatureInfo)?.name
                    if (featureName != null && featureName in HIDDEN_CN_GMS_FEATURES) {
                        removed = true
                    } else {
                        filtered.add(item)
                    }
                }
                if (!removed) {
                    return@Hooker result
                }
                runCatching { sliceCtor.newInstance(filtered) }.getOrElse { tr ->
                    context.logW("failed to construct filtered ParceledListSlice", tr)
                    result
                }
            },
        )

        if (context.isHotReload) {
            invalidateHasSystemFeatureCache(context, "hot_reload")
        }

        val listener: (Feature, Boolean) -> Unit = { feature, enabled ->
            if (feature == Feature.UNLOCK_CN_GMS) {
                scheduleRuntimeRefresh(context, enabled)
            }
        }
        context.config.addChangeListener(listener)
        attachedConfig = context.config
        attachedListener = listener

        context.logI("hooked PackageManagerService system feature queries successfully")
    }

    override fun onUnload() {
        cleanup()
    }

    private fun cleanup() {
        val config = attachedConfig
        val listener = attachedListener
        attachedConfig = null
        attachedListener = null
        if (config != null && listener != null) {
            config.removeChangeListener(listener)
        }
        val handler = pendingRefreshHandler
        val refreshRunnable = pendingRefreshRunnable
        pendingRefreshHandler = null
        pendingRefreshRunnable = null
        if (handler != null && refreshRunnable != null) {
            handler.removeCallbacks(refreshRunnable)
        }
    }

    private fun scheduleRuntimeRefresh(context: SystemServerHookContext, enabled: Boolean) {
        val handler = resolveBackgroundHandler(context.classLoader)
        pendingRefreshRunnable?.let { handler.removeCallbacks(it) }

        val runnable = Runnable {
            invalidateHasSystemFeatureCache(context, "pref_changed(enabled=$enabled)")
            restartGmsPackage(context, enabled)
        }
        pendingRefreshHandler = handler
        pendingRefreshRunnable = runnable
        handler.postDelayed(runnable, TOGGLE_DEBOUNCE_MS)
    }

    private fun invalidateHasSystemFeatureCache(context: SystemServerHookContext, reason: String) {
        val token = Binder.clearCallingIdentity()
        try {
            val apmClass = Class.forName(APPLICATION_PM_CLASS, false, context.classLoader)
            val invalidateMethod = apmClass.getMethod("invalidateHasSystemFeatureCache")
            invalidateMethod.invoke(null)
            context.logI("invalidated hasSystemFeature cache ($reason)")
        } catch (tr: Throwable) {
            context.logW("failed to invalidate hasSystemFeature cache ($reason)", tr)
        } finally {
            Binder.restoreCallingIdentity(token)
        }
    }

    private fun restartGmsPackage(context: SystemServerHookContext, enabled: Boolean) {
        val token = Binder.clearCallingIdentity()
        try {
            val smClass = Class.forName(SERVICE_MANAGER_CLASS, false, context.classLoader)
            val amBinder = smClass.getMethod("getService", String::class.java).invoke(null, "activity")
            if (amBinder == null) {
                context.logW("activity service unavailable; skipping GMS restart")
                return
            }
            val forceStopMethod = amBinder.javaClass.getMethod(
                "forceStopPackage",
                String::class.java,
                Int::class.javaPrimitiveType,
            )
            forceStopMethod.invoke(amBinder, GMS_PACKAGE, USER_ALL)
            context.logI("restarted $GMS_PACKAGE for runtime refresh (enabled=$enabled)")
        } catch (tr: Throwable) {
            context.logW("failed to restart $GMS_PACKAGE", tr)
        } finally {
            Binder.restoreCallingIdentity(token)
        }
    }

    private fun resolveBackgroundHandler(classLoader: ClassLoader): Handler {
        return runCatching {
            val bgThreadClass = Class.forName(BACKGROUND_THREAD_CLASS, false, classLoader)
            bgThreadClass.getMethod("getHandler").invoke(null) as Handler
        }.getOrElse {
            Handler(Looper.getMainLooper())
        }
    }

    private fun deoptimizeQuietly(
        context: SystemServerHookContext,
        className: String,
        methodName: String,
        vararg paramTypes: Class<*>,
    ) {
        runCatching {
            val clazz = Class.forName(className, false, context.classLoader)
            val method: Method = clazz.getDeclaredMethod(methodName, *paramTypes)
            val ok = context.module.deoptimize(method)
            if (!ok) {
                context.logW("deoptimize returned false for ${clazz.simpleName}.$methodName")
            }
        }.onFailure { tr ->
            context.logW("failed to deoptimize $className.$methodName", tr)
        }
    }

    private companion object {
        const val PMS_CLASS = "com.android.server.pm.PackageManagerService"
        const val IPM_IMPL_CLASS = "com.android.server.pm.PackageManagerService\$IPackageManagerImpl"
        const val IPACKAGE_MANAGER_BASE_CLASS = "com.android.server.pm.IPackageManagerBase"
        const val PACKAGE_MANAGER_NATIVE_CLASS = "com.android.server.pm.PackageManagerNative"
        const val PARCELED_LIST_SLICE_CLASS = "android.content.pm.ParceledListSlice"
        const val APPLICATION_PM_CLASS = "android.app.ApplicationPackageManager"
        const val SERVICE_MANAGER_CLASS = "android.os.ServiceManager"
        const val BACKGROUND_THREAD_CLASS = "com.android.internal.os.BackgroundThread"

        const val GMS_PACKAGE = "com.google.android.gms"
        const val USER_ALL = -1
        const val TOGGLE_DEBOUNCE_MS = 250L

        val HIDDEN_CN_GMS_FEATURES: Set<String> = setOf(
            "cn.google.services",
            "com.google.android.feature.services_updater",
        )
    }
}
