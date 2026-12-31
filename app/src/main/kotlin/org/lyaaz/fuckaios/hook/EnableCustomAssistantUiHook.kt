package org.lyaaz.fuckaios.hook

import android.content.ComponentName
import android.content.Context
import android.os.Bundle
import io.github.libxposed.api.XposedInterface
import org.lyaaz.fuckaios.config.Feature
import java.lang.reflect.Method
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Restores AOSP digital assistant dispatch in `com.android.systemui` by bypassing ZTE's domestic
 * `AssistManagerAdapt` hijacks (`handleStartAssist` and `getAssistInfoForUser`).
 */
class EnableCustomAssistantUiHook : PackageHook {

    override val name: String = "CustomAssistantUi"

    override val targetPackage: String = "com.android.systemui"

    override val targetProcess: String = "com.android.systemui"

    private val firstStartBypassLogged = AtomicBoolean(false)

    override fun hook(context: PackageHookContext) {
        val adaptClass = resolveClass(context, ASSIST_MANAGER_ADAPT_CLASS)
        val assistManagerClass = resolveClass(context, ASSIST_MANAGER_CLASS)

        val handleStartAssistMethod = adaptClass.getDeclaredMethod(
            "handleStartAssist",
            Bundle::class.java,
            Context::class.java,
        )
        context.hookMethod(
            executable = handleStartAssistMethod,
            localId = "sysui_assist_adapt_handle_start",
            hooker = XposedInterface.Hooker { chain ->
                if (!context.isFeatureEnabled(Feature.ENABLE_CUSTOM_ASSISTANT)) {
                    return@Hooker chain.proceed()
                }
                if (firstStartBypassLogged.compareAndSet(false, true)) {
                    context.logI("bypassed domestic AssistManagerAdapt.handleStartAssist()")
                }
                false
            },
        )

        val getAssistInfoForUserMethod = adaptClass.getDeclaredMethod(
            "getAssistInfoForUser",
            ComponentName::class.java,
        )
        context.hookMethod(
            executable = getAssistInfoForUserMethod,
            localId = "sysui_assist_adapt_get_info",
            hooker = XposedInterface.Hooker { chain ->
                if (!context.isFeatureEnabled(Feature.ENABLE_CUSTOM_ASSISTANT)) {
                    return@Hooker chain.proceed()
                }
                chain.args.getOrNull(0)
            },
        )

        deoptimizeQuietly(context, assistManagerClass, "startAssist", Bundle::class.java)
        deoptimizeQuietly(
            context,
            assistManagerClass,
            "getAssistInfoForUser",
            Int::class.javaPrimitiveType!!,
        )

        context.logI("hooked AssistManagerAdapt successfully")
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

    private fun deoptimizeQuietly(
        context: PackageHookContext,
        clazz: Class<*>,
        methodName: String,
        vararg paramTypes: Class<*>,
    ) {
        runCatching {
            val method: Method = clazz.getDeclaredMethod(methodName, *paramTypes)
            if (!context.module.deoptimize(method)) {
                context.logW("deoptimize returned false for ${clazz.simpleName}.$methodName")
            }
        }.onFailure { tr ->
            context.logW("failed to deoptimize ${clazz.simpleName}.$methodName", tr)
        }
    }

    private companion object {
        const val ASSIST_MANAGER_ADAPT_CLASS = "com.zte.adapt.mifavor.navbar.AssistManagerAdapt"
        const val ASSIST_MANAGER_CLASS = "com.android.systemui.assist.AssistManager"
    }
}
