package org.lyaaz.fuckaios.hook

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.os.Binder
import android.os.Handler
import android.os.Looper
import io.github.libxposed.api.XposedInterface
import org.lyaaz.fuckaios.config.Feature
import org.lyaaz.fuckaios.config.ModuleConfig
import java.lang.reflect.Field
import java.lang.reflect.Method

/**
 * Prevents ZTE's `GoogleOptimizer` from probing `https://www.google.com` from `system_server`
 * (UID 1000) and applying `zte_fw_gms` iptables `DROP` rules to GMS and Play Store, aggressive
 * GMS background freezing (`gms_need_optimize`), and 10-second GMS wakelock auto-release when
 * `UNLOCK_CN_GMS` is enabled.
 */
class DisableGmsOptimizerHook : SystemServerHook {

    override val name: String = "GmsOptimizer"

    @Volatile
    private var optimizerClass: Class<*>? = null

    @Volatile
    private var optimizerInstance: Any? = null

    @Volatile
    private var sReachableField: Field? = null

    @Volatile
    private var mHandlerField: Field? = null

    @Volatile
    private var mReachableCheckerField: Field? = null

    @Volatile
    private var asyncTaskCancelMethod: Method? = null

    @Volatile
    private var optimizeMethod: Method? = null

    @Volatile
    private var updateCheckStrategyMethod: Method? = null

    @Volatile
    private var attachedConfig: ModuleConfig? = null

    @Volatile
    private var attachedListener: ((Feature, Boolean) -> Unit)? = null

    @SuppressLint("BlockedPrivateApi", "PrivateApi")
    override fun hook(context: SystemServerHookContext) {
        cleanup()

        val cl = context.classLoader
        val optClass = Class.forName(GOOGLE_OPTIMIZER_CLASS, false, cl)
        optimizerClass = optClass
        sReachableField = optClass.getDeclaredField("sReachable").apply { isAccessible = true }
        mHandlerField = optClass.getDeclaredField("mHandler").apply { isAccessible = true }
        mReachableCheckerField = optClass.getDeclaredField("mReachableChecker").apply { isAccessible = true }
        asyncTaskCancelMethod = runCatching {
            Class.forName(ASYNC_TASK_CLASS, false, cl)
                .getMethod("cancel", Boolean::class.javaPrimitiveType)
        }.getOrNull()
        optimizeMethod = optClass.getDeclaredMethod("optimize", Int::class.javaPrimitiveType).apply {
            isAccessible = true
        }
        val updateMethod = optClass.getDeclaredMethod("updateCheckStrategy").apply {
            isAccessible = true
        }
        updateCheckStrategyMethod = updateMethod

        val ctor = optClass.getDeclaredConstructor(Context::class.java)
        val getGmsAllowStatusMethod = optClass.getDeclaredMethod("getGmsAllowStatus")
        val handleOptimizerMsgMethod = optClass.getDeclaredMethod(
            "handleOptimizerMsg",
            Boolean::class.javaPrimitiveType,
        )

        context.hookMethod(
            executable = ctor,
            localId = "gms_opt_ctor",
            hooker = XposedInterface.Hooker { chain ->
                val result = chain.proceed()
                val optimizer = chain.thisObject
                if (optimizer != null) {
                    optimizerInstance = optimizer
                    if (context.isFeatureEnabled(Feature.UNLOCK_CN_GMS)) {
                        runCatching { sReachableField?.setBoolean(null, true) }
                    }
                }
                result
            },
        )

        context.hookMethod(
            executable = getGmsAllowStatusMethod,
            localId = "gms_opt_get_allow_status",
            hooker = XposedInterface.Hooker { chain ->
                chain.thisObject?.let { optimizerInstance = it }
                if (context.isFeatureEnabled(Feature.UNLOCK_CN_GMS)) {
                    return@Hooker true
                }
                chain.proceed()
            },
        )

        context.hookMethod(
            executable = updateMethod,
            localId = "gms_opt_update_check_strategy",
            hooker = XposedInterface.Hooker { chain ->
                val optimizer = chain.thisObject
                if (optimizer != null) {
                    optimizerInstance = optimizer
                    if (context.isFeatureEnabled(Feature.UNLOCK_CN_GMS)) {
                        clearOptimizerRestrictions(context, optimizer, "updateCheckStrategy")
                        return@Hooker null
                    }
                }
                chain.proceed()
            },
        )

        context.hookMethod(
            executable = handleOptimizerMsgMethod,
            localId = "gms_opt_handle_msg",
            hooker = XposedInterface.Hooker { chain ->
                val optimizer = chain.thisObject
                if (optimizer != null) {
                    optimizerInstance = optimizer
                    if (context.isFeatureEnabled(Feature.UNLOCK_CN_GMS)) {
                        clearOptimizerRestrictions(context, optimizer, "handleOptimizerMsg")
                        return@Hooker null
                    }
                }
                chain.proceed()
            },
        )

        deoptimizeCallers(context, optClass)

        val existing = resolveExistingOptimizer(cl)
        if (existing != null) {
            optimizerInstance = existing
            if (context.isFeatureEnabled(Feature.UNLOCK_CN_GMS)) {
                scheduleStrategySync(context, if (context.isHotReload) "hot_reload" else "attach")
            }
        }

        val listener: (Feature, Boolean) -> Unit = { feature, enabled ->
            if (feature == Feature.UNLOCK_CN_GMS) {
                scheduleStrategySync(context, "pref_changed(enabled=$enabled)")
            }
        }
        context.config.addChangeListener(listener)
        attachedConfig = context.config
        attachedListener = listener

        context.logI("hooked GoogleOptimizer successfully")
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
    }

    private fun clearOptimizerRestrictions(
        context: SystemServerHookContext,
        optimizer: Any,
        reason: String,
    ) {
        synchronized(optimizer) {
            val handler = runCatching { mHandlerField?.get(optimizer) as? Handler }.getOrNull()
            handler?.removeMessages(MSG_CHECK_REACHABLE)

            val checker = runCatching { mReachableCheckerField?.get(optimizer) }.getOrNull()
            if (checker != null) {
                runCatching { asyncTaskCancelMethod?.invoke(checker, true) }
            }

            runCatching { sReachableField?.setBoolean(null, true) }

            val token = Binder.clearCallingIdentity()
            try {
                optimizeMethod?.invoke(optimizer, OPTIMIZE_CLR)
            } catch (tr: Throwable) {
                context.logW("failed to clear GoogleOptimizer restrictions ($reason)", tr)
            } finally {
                Binder.restoreCallingIdentity(token)
            }
        }
    }

    private fun scheduleStrategySync(context: SystemServerHookContext, reason: String) {
        val optimizer = optimizerInstance ?: resolveExistingOptimizer(context.classLoader)?.also {
            optimizerInstance = it
        }
        if (optimizer == null) {
            context.logW("GoogleOptimizer instance unavailable; skipping sync ($reason)")
            return
        }
        val handler = runCatching { mHandlerField?.get(optimizer) as? Handler }.getOrNull()
            ?: resolveBackgroundHandler(context.classLoader)
        handler.post {
            val token = Binder.clearCallingIdentity()
            try {
                updateCheckStrategyMethod?.invoke(optimizer)
                context.logI(
                    "synced GoogleOptimizer state ($reason, enabled=${context.isFeatureEnabled(Feature.UNLOCK_CN_GMS)})",
                )
            } catch (tr: Throwable) {
                context.logW("failed to sync GoogleOptimizer state ($reason)", tr)
            } finally {
                Binder.restoreCallingIdentity(token)
            }
        }
    }

    private fun resolveExistingOptimizer(classLoader: ClassLoader): Any? {
        val optClass = optimizerClass ?: return null
        return runCatching {
            val localServicesClass = Class.forName(LOCAL_SERVICES_CLASS, false, classLoader)
            val internalClass = Class.forName(POWER_TRACKER_INTERNAL_CLASS, false, classLoader)
            val localService = localServicesClass.getMethod("getService", Class::class.java)
                .invoke(null, internalClass)
                ?: return@runCatching null
            val serviceClass = Class.forName(POWER_TRACKER_SERVICE_CLASS, false, classLoader)
            val outerField = localService.javaClass.declaredFields.firstOrNull { field ->
                field.type == serviceClass
            }?.apply { isAccessible = true } ?: return@runCatching null
            val powerTrackerService = outerField.get(localService) ?: return@runCatching null
            val optimizerField = serviceClass.getDeclaredField("mOptimizer").apply { isAccessible = true }
            val instance = optimizerField.get(powerTrackerService)
            if (optClass.isInstance(instance)) instance else null
        }.getOrNull()
    }

    private fun resolveBackgroundHandler(classLoader: ClassLoader): Handler {
        return runCatching {
            val bgThreadClass = Class.forName(BACKGROUND_THREAD_CLASS, false, classLoader)
            bgThreadClass.getMethod("getHandler").invoke(null) as Handler
        }.getOrElse {
            Handler(Looper.getMainLooper())
        }
    }

    private fun deoptimizeCallers(context: SystemServerHookContext, optClass: Class<*>) {
        val cl = context.classLoader
        deoptimizeQuietly(
            context,
            POWER_TRACKER_LOCAL_SERVICE_CLASS,
            cl,
            "isGmsAllowed",
        )
        deoptimizeQuietly(
            context,
            OPTIMIZER_RECEIVER_CLASS,
            cl,
            "onReceive",
            Context::class.java,
            Intent::class.java,
        )
        deoptimizeQuietly(
            context,
            optClass,
            "setUserOpt",
            Int::class.javaPrimitiveType!!,
        )
        deoptimizeQuietly(
            context,
            OPTIMIZER_SETTINGS_OBSERVER_CLASS,
            cl,
            "onChange",
            Boolean::class.javaPrimitiveType!!,
        )
        deoptimizeQuietly(
            context,
            REACHABLE_CHECK_CLASS,
            cl,
            "onPostExecute",
            Boolean::class.javaObjectType,
        )
    }

    private fun deoptimizeQuietly(
        context: SystemServerHookContext,
        className: String,
        classLoader: ClassLoader,
        methodName: String,
        vararg paramTypes: Class<*>,
    ) {
        runCatching {
            val clazz = Class.forName(className, false, classLoader)
            deoptimizeQuietly(context, clazz, methodName, *paramTypes)
        }.onFailure { tr ->
            context.logW("failed to resolve $className for deoptimize", tr)
        }
    }

    private fun deoptimizeQuietly(
        context: SystemServerHookContext,
        clazz: Class<*>,
        methodName: String,
        vararg paramTypes: Class<*>,
    ) {
        runCatching {
            val method = clazz.getDeclaredMethod(methodName, *paramTypes)
            if (!context.module.deoptimize(method)) {
                context.logW("deoptimize returned false for ${clazz.simpleName}.$methodName")
            }
        }.onFailure { tr ->
            context.logW("failed to deoptimize ${clazz.simpleName}.$methodName", tr)
        }
    }

    private companion object {
        const val GOOGLE_OPTIMIZER_CLASS = "com.android.server.am.GoogleOptimizer"
        const val OPTIMIZER_RECEIVER_CLASS = "com.android.server.am.GoogleOptimizer\$OptimizerReceiver"
        const val OPTIMIZER_SETTINGS_OBSERVER_CLASS = "com.android.server.am.GoogleOptimizer\$1"
        const val REACHABLE_CHECK_CLASS = "com.android.server.am.GoogleOptimizer\$ReachableCheck"
        const val POWER_TRACKER_SERVICE_CLASS = "com.android.server.am.ZtePowerTrackerService"
        const val POWER_TRACKER_LOCAL_SERVICE_CLASS = "com.android.server.am.ZtePowerTrackerService\$LocalService"
        const val POWER_TRACKER_INTERNAL_CLASS = "com.android.server.am.ZtePowerTrackerManagerInternal"
        const val LOCAL_SERVICES_CLASS = "com.android.server.LocalServices"
        const val BACKGROUND_THREAD_CLASS = "com.android.internal.os.BackgroundThread"
        const val ASYNC_TASK_CLASS = "android.os.AsyncTask"

        const val MSG_CHECK_REACHABLE = 1
        const val OPTIMIZE_CLR = 1
    }
}
