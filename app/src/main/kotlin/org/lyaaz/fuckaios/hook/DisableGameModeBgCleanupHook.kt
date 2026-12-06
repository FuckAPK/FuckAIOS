package org.lyaaz.fuckaios.hook

import android.content.ContentValues
import android.os.Message
import io.github.libxposed.api.XposedInterface
import org.lyaaz.fuckaios.config.Feature
import java.lang.reflect.Method

class DisableGameModeBgCleanupHook : SystemServerHook {

    override val name: String = "GameModeBgCleanup"

    override fun hook(context: SystemServerHookContext) {
        val cleanupPolicyClass = Class.forName(
            "com.android.server.am.ManualBgCleanupPolicy",
            false,
            context.classLoader,
        )

        val startFromGameModeMethod = cleanupPolicyClass.getDeclaredMethod(
            "startBgAppsCleanupFromGameMode",
            List::class.java,
            Boolean::class.javaPrimitiveType,
        )

        context.hookMethod(
            executable = startFromGameModeMethod,
            localId = "am_manual_bg_cleanup_from_game_mode",
            hooker = XposedInterface.Hooker { chain ->
                if (!context.isFeatureEnabled(Feature.GAME_MODE_AUTO_CLEANUP)) {
                    return@Hooker chain.proceed()
                }
                val isThreeMin = (chain.getArg(1) as? Boolean) ?: false
                if (!isThreeMin) {
                    // Allow explicit user-triggered Game Assist clean tile (bgc_gamemode);
                    // launch-time auto-clean is intercepted directly in cn.nubia.gameassist.
                    return@Hooker chain.proceed()
                }
                context.logI("blocked 3-minute automatic game mode background cleanup (reason=bgc_gamethree)")
                ContentValues()
            },
        )

        runCatching {
            val mindSyncBinderClass = Class.forName(
                "com.android.server.am.MindSyncService\$1",
                false,
                context.classLoader,
            )
            deoptimizeQuietly(context, mindSyncBinderClass, "startBgAppCleanupFromGameMode", List::class.java)
        }.onFailure { tr ->
            context.logW("unable to deoptimize MindSyncService\$1.startBgAppCleanupFromGameMode", tr)
        }

        runCatching {
            val baseHandlerClass = Class.forName(
                "com.android.server.am.MindSyncService\$BaseHandler",
                false,
                context.classLoader,
            )
            deoptimizeQuietly(context, baseHandlerClass, "handleMessage", Message::class.java)
        }.onFailure { tr ->
            context.logW("unable to deoptimize MindSyncService\$BaseHandler.handleMessage", tr)
        }

        context.logI("hooked ManualBgCleanupPolicy.startBgAppsCleanupFromGameMode successfully")
    }

    private fun deoptimizeQuietly(
        context: SystemServerHookContext,
        clazz: Class<*>,
        methodName: String,
        vararg paramTypes: Class<*>,
    ) {
        runCatching {
            val method: Method = clazz.getDeclaredMethod(methodName, *paramTypes)
            val ok = context.module.deoptimize(method)
            if (!ok) {
                context.logW("deoptimize returned false for ${clazz.simpleName}.$methodName")
            }
        }.onFailure { tr ->
            context.logW("failed to deoptimize ${clazz.simpleName}.$methodName", tr)
        }
    }
}
