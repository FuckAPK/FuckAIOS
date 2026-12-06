package org.lyaaz.fuckaios.hook

import io.github.libxposed.api.XposedInterface
import org.lyaaz.fuckaios.config.Feature
import java.lang.reflect.Method
import java.util.concurrent.atomic.AtomicBoolean

class RestoreClipboardOverlayHook : PackageHook {

    override val name: String = "ClipboardOverlay"

    override val targetPackage: String = "com.android.systemui"

    override val targetProcess: String = "com.android.systemui"

    private val firstBypassLogged = AtomicBoolean(false)

    override fun hook(context: PackageHookContext) {
        val listenerClass = resolveClass(
            context,
            "com.android.systemui.clipboardoverlay.ClipboardListener",
        )

        val forceSuppressMethod = listenerClass.getDeclaredMethod("forceSuppressOverlay")

        context.hookMethod(
            executable = forceSuppressMethod,
            localId = "systemui_clipboard_force_suppress",
            hooker = XposedInterface.Hooker { chain ->
                if (!context.isFeatureEnabled(Feature.CLIPBOARD_OVERLAY)) {
                    return@Hooker chain.proceed()
                }
                if (firstBypassLogged.compareAndSet(false, true)) {
                    context.logI("bypassed domestic ClipboardListener.forceSuppressOverlay() suppression")
                }
                false
            },
        )

        runCatching {
            val onPrimaryClipChangedMethod: Method = listenerClass.getDeclaredMethod("onPrimaryClipChanged")
            val ok = context.module.deoptimize(onPrimaryClipChangedMethod)
            if (!ok) {
                context.logW("deoptimize returned false for ClipboardListener.onPrimaryClipChanged")
            }
        }.onFailure { tr ->
            context.logW("failed to deoptimize ClipboardListener.onPrimaryClipChanged", tr)
        }

        context.logI("hooked ClipboardListener.forceSuppressOverlay successfully")
    }

    private fun resolveClass(context: PackageHookContext, className: String): Class<*> {
        try {
            return Class.forName(className, false, context.classLoader)
        } catch (firstError: Throwable) {
            val appCl = runCatching {
                val atClass = Class.forName("android.app.ActivityThread")
                atClass.getMethod("currentApplication").invoke(null)?.javaClass?.classLoader
            }.getOrNull()
            if (appCl != null && appCl !== context.classLoader) {
                return Class.forName(className, false, appCl)
            }
            throw firstError
        }
    }
}
