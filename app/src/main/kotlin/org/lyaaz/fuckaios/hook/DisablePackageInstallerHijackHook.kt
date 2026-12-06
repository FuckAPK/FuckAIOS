package org.lyaaz.fuckaios.hook

import android.content.Intent
import io.github.libxposed.api.XposedInterface
import org.lyaaz.fuckaios.config.Feature
import java.lang.reflect.Method

class DisablePackageInstallerHijackHook : SystemServerHook {

    override val name: String = "PkgInstallerHijack"

    private val bypassApkHijack = ThreadLocal<Boolean>()

    override fun hook(context: SystemServerHookContext) {
        val helperClass = Class.forName(
            "com.android.server.pm.ResolveIntentHelper",
            false,
            context.classLoader,
        )
        val computerClass = Class.forName(
            "com.android.server.pm.Computer",
            false,
            context.classLoader,
        )

        val chooseBestActivityMethod = helperClass.getDeclaredMethod(
            "chooseBestActivity",
            computerClass,
            Intent::class.java,
            String::class.java,
            Long::class.javaPrimitiveType,
            Long::class.javaPrimitiveType,
            List::class.java,
            Int::class.javaPrimitiveType,
            Boolean::class.javaPrimitiveType,
        )
        val isCtsTestingMethod = helperClass.getDeclaredMethod("isCtsTesting")

        context.hookMethod(
            executable = chooseBestActivityMethod,
            localId = "pm_resolve_choose_best_activity",
            hooker = XposedInterface.Hooker { chain ->
                if (!context.isFeatureEnabled(Feature.PACKAGE_INSTALLER_HIJACK)) {
                    return@Hooker chain.proceed()
                }
                val resolvedType = chain.getArg(2) as? String
                if (APK_MIME_TYPE != resolvedType) {
                    return@Hooker chain.proceed()
                }
                val previous = bypassApkHijack.get() ?: false
                bypassApkHijack.set(true)
                try {
                    chain.proceed()
                } finally {
                    if (previous) {
                        bypassApkHijack.set(true)
                    } else {
                        bypassApkHijack.remove()
                    }
                }
            },
        )

        context.hookMethod(
            executable = isCtsTestingMethod,
            localId = "pm_resolve_is_cts_testing",
            hooker = XposedInterface.Hooker { chain ->
                if (context.isFeatureEnabled(Feature.PACKAGE_INSTALLER_HIJACK) && bypassApkHijack.get() == true) {
                    context.logI("bypassed ZTE forced com.android.packageinstaller hijack")
                    return@Hooker true
                }
                chain.proceed()
            },
        )

        deoptimizeQuietly(context, chooseBestActivityMethod)
        runCatching {
            val resolveIntentInternalMethod = helperClass.getDeclaredMethod(
                "resolveIntentInternal",
                computerClass,
                Intent::class.java,
                String::class.java,
                Long::class.javaPrimitiveType,
                Long::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                Boolean::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
            )
            deoptimizeQuietly(context, resolveIntentInternalMethod)
        }.onFailure { tr ->
            context.logW("unable to deoptimize ResolveIntentHelper.resolveIntentInternal", tr)
        }

        context.logI("hooked ResolveIntentHelper successfully")
    }

    private fun deoptimizeQuietly(context: SystemServerHookContext, method: Method) {
        runCatching {
            val ok = context.module.deoptimize(method)
            if (!ok) {
                context.logW("deoptimize returned false for ${method.declaringClass.simpleName}.${method.name}")
            }
        }.onFailure { tr ->
            context.logW("failed to deoptimize ${method.declaringClass.simpleName}.${method.name}", tr)
        }
    }

    private companion object {
        const val APK_MIME_TYPE = "application/vnd.android.package-archive"
    }
}
