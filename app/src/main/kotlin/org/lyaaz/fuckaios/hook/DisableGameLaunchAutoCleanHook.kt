package org.lyaaz.fuckaios.hook

import android.content.Context
import android.os.Handler
import io.github.libxposed.api.XposedInterface
import org.lyaaz.fuckaios.config.Feature
import java.lang.reflect.Method

class DisableGameLaunchAutoCleanHook : PackageHook {

    override val name: String = "GameLaunchAutoClean"

    override val targetPackage: String = "cn.nubia.gameassist"

    override val targetProcess: String = "cn.nubia.gameassist"

    private val inLaunchTips = ThreadLocal<Boolean>()

    override fun hook(context: PackageHookContext) {
        val launchTipsClass = resolveClass(
            context,
            "cn.nubia.gameassist.tips.GameAssistLaunchTips",
        )
        val cleanControllerClass = resolveClass(
            context,
            "cn.nubia.gameassist.dessert.policy.clean.CleanAnimationController",
        )

        val showTipsMethod = launchTipsClass.getDeclaredMethod("showTips")
        val startCleanMethod = cleanControllerClass.getDeclaredMethod("startClean")

        context.hookMethod(
            executable = showTipsMethod,
            localId = "gameassist_launch_tips_show_tips",
            hooker = XposedInterface.Hooker { chain ->
                if (!context.isFeatureEnabled(Feature.GAME_MODE_AUTO_CLEANUP)) {
                    return@Hooker chain.proceed()
                }
                val previous = inLaunchTips.get() ?: false
                inLaunchTips.set(true)
                try {
                    chain.proceed()
                } finally {
                    if (previous) {
                        inLaunchTips.set(true)
                    } else {
                        inLaunchTips.remove()
                    }
                }
            },
        )

        context.hookMethod(
            executable = startCleanMethod,
            localId = "gameassist_clean_controller_start_clean",
            hooker = XposedInterface.Hooker { chain ->
                if (!context.isFeatureEnabled(Feature.GAME_MODE_AUTO_CLEANUP)) {
                    return@Hooker chain.proceed()
                }
                if (inLaunchTips.get() == true) {
                    context.logI("blocked automatic background cleanup on game launch (GameAssistLaunchTips.showTips)")
                    return@Hooker null
                }
                context.logI("allowing manual background cleanup in GameAssist")
                chain.proceed()
            },
        )

        deoptimizeQuietly(context, showTipsMethod)
        runCatching {
            val createAndShowTipsMethod = launchTipsClass.getDeclaredMethod(
                "createAndShowTips",
                Context::class.java,
                Handler::class.java,
                Handler::class.java,
                String::class.java,
                String::class.java,
                List::class.java,
                Runnable::class.java,
                String::class.java,
            )
            deoptimizeQuietly(context, createAndShowTipsMethod)
        }.onFailure { tr ->
            context.logW("unable to deoptimize GameAssistLaunchTips.createAndShowTips", tr)
        }

        context.logI("hooked GameAssist launch auto-clean successfully")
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

    private fun deoptimizeQuietly(context: PackageHookContext, method: Method) {
        runCatching {
            val ok = context.module.deoptimize(method)
            if (!ok) {
                context.logW("deoptimize returned false for ${method.declaringClass.simpleName}.${method.name}")
            }
        }.onFailure { tr ->
            context.logW("failed to deoptimize ${method.declaringClass.simpleName}.${method.name}", tr)
        }
    }
}
