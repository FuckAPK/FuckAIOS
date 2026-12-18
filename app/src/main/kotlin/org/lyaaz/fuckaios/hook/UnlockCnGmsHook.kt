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
 * When toggled at runtime, invalidates the cross-process `hasSystemFeature` cache, restarts
 * `com.google.android.gms` and `com.android.vending`, and clears their caches so GMS and Play Store
 * immediately re-evaluate CN restrictions and refresh server-side update checks without requiring
 * a reboot.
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
            forceStopPackages(context, enabled)
            clearPackageCaches(context, enabled)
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

    private fun forceStopPackages(context: SystemServerHookContext, enabled: Boolean) {
        val token = Binder.clearCallingIdentity()
        try {
            val smClass = Class.forName(SERVICE_MANAGER_CLASS, false, context.classLoader)
            val amBinder = smClass.getMethod("getService", String::class.java).invoke(null, "activity")
            if (amBinder == null) {
                context.logW("activity service unavailable; skipping package restarts")
                return
            }
            val forceStopMethod = amBinder.javaClass.getMethod(
                "forceStopPackage",
                String::class.java,
                Int::class.javaPrimitiveType,
            )
            for (pkg in REFRESH_PACKAGES) {
                runCatching {
                    forceStopMethod.invoke(amBinder, pkg, USER_ALL)
                    context.logI("restarted $pkg for runtime refresh (enabled=$enabled)")
                }.onFailure { tr ->
                    context.logW("failed to restart $pkg", tr)
                }
            }
        } catch (tr: Throwable) {
            context.logW("failed to resolve ActivityManager.forceStopPackage", tr)
        } finally {
            Binder.restoreCallingIdentity(token)
        }
    }

    private fun clearPackageCaches(context: SystemServerHookContext, enabled: Boolean) {
        val token = Binder.clearCallingIdentity()
        try {
            val smClass = Class.forName(SERVICE_MANAGER_CLASS, false, context.classLoader)
            val pmBinder = smClass.getMethod("getService", String::class.java).invoke(null, "package")
            if (pmBinder == null) {
                context.logW("package service unavailable; skipping cache clears")
                return
            }
            val observerClass = Class.forName(IPACKAGE_DATA_OBSERVER_CLASS, false, context.classLoader)
            val deleteCacheMethod = pmBinder.javaClass.getMethod(
                "deleteApplicationCacheFilesAsUser",
                String::class.java,
                Int::class.javaPrimitiveType,
                observerClass,
            )
            val userIds = resolveUserIds(context.classLoader)
            for (pkg in REFRESH_PACKAGES) {
                val clearedUsers = ArrayList<Int>(userIds.size)
                for (userId in userIds) {
                    runCatching {
                        deleteCacheMethod.invoke(pmBinder, pkg, userId, null)
                        clearedUsers.add(userId)
                    }.onFailure { tr ->
                        context.logW("failed to clear cache for $pkg (userId=$userId)", tr)
                    }
                }
                if (clearedUsers.isNotEmpty()) {
                    context.logI(
                        "scheduled cache clear for $pkg " +
                            "(users=${clearedUsers.joinToString(",")}, enabled=$enabled)",
                    )
                }
            }
        } catch (tr: Throwable) {
            context.logW("failed to resolve PackageManager.deleteApplicationCacheFilesAsUser", tr)
        } finally {
            Binder.restoreCallingIdentity(token)
        }
    }

    private fun resolveUserIds(classLoader: ClassLoader): IntArray {
        val ids = runCatching {
            val localServicesClass = Class.forName(LOCAL_SERVICES_CLASS, false, classLoader)
            val umiClass = Class.forName(USER_MANAGER_INTERNAL_CLASS, false, classLoader)
            val umi = localServicesClass.getMethod("getService", Class::class.java).invoke(null, umiClass)
                ?: return@runCatching null
            (umiClass.getMethod("getUserIds").invoke(umi) as? IntArray)?.filter { it >= 0 }?.toIntArray()
        }.getOrNull()
        return if (ids != null && ids.isNotEmpty()) ids else intArrayOf(USER_SYSTEM)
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
        const val LOCAL_SERVICES_CLASS = "com.android.server.LocalServices"
        const val USER_MANAGER_INTERNAL_CLASS = "com.android.server.pm.UserManagerInternal"
        const val IPACKAGE_DATA_OBSERVER_CLASS = "android.content.pm.IPackageDataObserver"
        const val BACKGROUND_THREAD_CLASS = "com.android.internal.os.BackgroundThread"

        const val GMS_PACKAGE = "com.google.android.gms"
        const val VENDING_PACKAGE = "com.android.vending"
        const val USER_ALL = -1
        const val USER_SYSTEM = 0
        const val TOGGLE_DEBOUNCE_MS = 250L

        val REFRESH_PACKAGES: List<String> = listOf(
            GMS_PACKAGE,
            VENDING_PACKAGE,
        )

        val HIDDEN_CN_GMS_FEATURES: Set<String> = setOf(
            "cn.google.services",
            "com.google.android.feature.services_updater",
        )
    }
}
