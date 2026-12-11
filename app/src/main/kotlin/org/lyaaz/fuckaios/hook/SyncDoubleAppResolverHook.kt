package org.lyaaz.fuckaios.hook

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.database.ContentObserver
import android.net.Uri
import android.os.Binder
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import io.github.libxposed.api.XposedInterface
import org.lyaaz.fuckaios.config.Feature
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Keeps ActivityStarterMifavor.mDoubleAppPackageNames in sync with Settings.Global
 * "doubleapp_package_name" so newly unlocked/installed apps immediately trigger
 * DoubleAppResolverActivity without waiting for a reboot.
 */
class SyncDoubleAppResolverHook : SystemServerHook {

    override val name: String = "SyncDoubleAppResolver"

    private val observerScheduled = AtomicBoolean(false)
    private val needsInitialRefresh = AtomicBoolean(true)

    @Volatile
    private var registeredResolver: ContentResolver? = null

    @Volatile
    private var registeredObserver: ContentObserver? = null

    override fun hook(context: SystemServerHookContext) {
        observerScheduled.set(false)
        needsInitialRefresh.set(true)

        val starterMifavorClass = Class.forName(
            ACTIVITY_STARTER_MIFAVOR_CLASS,
            false,
            context.classLoader,
        )
        val atmsClass = Class.forName(ATMS_CLASS, false, context.classLoader)
        val supervisorClass = Class.forName(SUPERVISOR_CLASS, false, context.classLoader)
        val appThreadClass = Class.forName(APP_THREAD_CLASS, false, context.classLoader)

        val resolveActivityDoubleAppMethod = starterMifavorClass.getDeclaredMethod(
            "resolveActivity_DoubleApp",
            atmsClass,
            supervisorClass,
            Intent::class.java,
            String::class.java,
            Int::class.javaPrimitiveType,
            appThreadClass,
        )
        val getDoubleAppInfoMethod = starterMifavorClass.getDeclaredMethod(
            "getDoubleAppInfo",
            atmsClass,
        ).apply { isAccessible = true }
        val atmsContextField = atmsClass.getDeclaredField("mContext").apply { isAccessible = true }

        context.hookMethod(
            executable = resolveActivityDoubleAppMethod,
            localId = "wm_resolve_activity_double_app",
            hooker = XposedInterface.Hooker { chain ->
                if (context.isFeatureEnabled(Feature.UNLOCK_DOUBLE_APP)) {
                    val atms = chain.args.getOrNull(0)
                    if (atms != null) {
                        if (needsInitialRefresh.compareAndSet(true, false)) {
                            refreshDoubleAppInfo(context, getDoubleAppInfoMethod, atms, "initial")
                        }
                        if (observerScheduled.compareAndSet(false, true)) {
                            scheduleObserverRegistration(
                                context = context,
                                atms = atms,
                                atmsContextField = atmsContextField,
                                getDoubleAppInfoMethod = getDoubleAppInfoMethod,
                            )
                        }
                    }
                }
                chain.proceed()
            },
        )

        context.logI("hooked $ACTIVITY_STARTER_MIFAVOR_CLASS.resolveActivity_DoubleApp successfully")
    }

    override fun onUnload() {
        val resolver = registeredResolver
        val observer = registeredObserver
        registeredResolver = null
        registeredObserver = null
        observerScheduled.set(false)
        needsInitialRefresh.set(true)
        if (resolver != null && observer != null) {
            val token = Binder.clearCallingIdentity()
            try {
                runCatching { resolver.unregisterContentObserver(observer) }
            } finally {
                Binder.restoreCallingIdentity(token)
            }
        }
    }

    private fun scheduleObserverRegistration(
        context: SystemServerHookContext,
        atms: Any,
        atmsContextField: Field,
        getDoubleAppInfoMethod: Method,
    ) {
        val handler = resolveBackgroundHandler(context.classLoader)
        handler.post {
            val token = Binder.clearCallingIdentity()
            try {
                val sysContext = atmsContextField.get(atms) as? Context ?: return@post
                val resolver = sysContext.contentResolver
                val observer = object : ContentObserver(handler) {
                    override fun onChange(selfChange: Boolean, uri: Uri?) {
                        refreshDoubleAppInfo(context, getDoubleAppInfoMethod, atms, "settings_changed")
                    }
                }
                val uri = Settings.Global.getUriFor(DOUBLEAPP_PACKAGE_NAME_KEY)
                resolver.registerContentObserver(uri, false, observer)
                registeredResolver = resolver
                registeredObserver = observer
                context.logI("registered ContentObserver for Settings.Global.$DOUBLEAPP_PACKAGE_NAME_KEY")
                refreshDoubleAppInfo(context, getDoubleAppInfoMethod, atms, "observer_registered")
            } catch (tr: Throwable) {
                observerScheduled.set(false)
                context.logW("failed to register ContentObserver for $DOUBLEAPP_PACKAGE_NAME_KEY", tr)
            } finally {
                Binder.restoreCallingIdentity(token)
            }
        }
    }

    private fun refreshDoubleAppInfo(
        context: SystemServerHookContext,
        getDoubleAppInfoMethod: Method,
        atms: Any,
        reason: String,
    ) {
        val token = Binder.clearCallingIdentity()
        try {
            getDoubleAppInfoMethod.invoke(null, atms)
            context.logI("refreshed ActivityStarterMifavor.mDoubleAppPackageNames ($reason)")
        } catch (tr: Throwable) {
            context.logW("failed to refresh ActivityStarterMifavor.mDoubleAppPackageNames ($reason)", tr)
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

    private companion object {
        const val ACTIVITY_STARTER_MIFAVOR_CLASS = "com.android.server.wm.ActivityStarterMifavor"
        const val ATMS_CLASS = "com.android.server.wm.ActivityTaskManagerService"
        const val SUPERVISOR_CLASS = "com.android.server.wm.ActivityTaskSupervisor"
        const val APP_THREAD_CLASS = "android.app.IApplicationThread"
        const val BACKGROUND_THREAD_CLASS = "com.android.internal.os.BackgroundThread"
        const val DOUBLEAPP_PACKAGE_NAME_KEY = "doubleapp_package_name"
    }
}
