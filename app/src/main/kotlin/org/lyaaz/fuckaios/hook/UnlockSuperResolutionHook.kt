package org.lyaaz.fuckaios.hook

import android.os.Binder
import io.github.libxposed.api.XposedInterface
import org.lyaaz.fuckaios.config.Feature
import org.lyaaz.fuckaios.config.ModuleConfig
import java.lang.reflect.Method

/**
 * Unlocks Qualcomm GPP / GFRC+ ("Super Resolution") for all games in Game Space by syncing
 * `vendor.gpp.allgame.enable` in system_server (which holds SELinux write permission for
 * `vendor_sys_gpp_prop`) and guarding MindSyncService's `getGfrcCapByPkg` query.
 */
class UnlockSuperResolutionHook : SystemServerHook {

    override val name: String = "UnlockSuperResolution"

    @Volatile
    private var attachedConfig: ModuleConfig? = null

    @Volatile
    private var attachedListener: ((Feature, Boolean) -> Unit)? = null

    override fun hook(context: SystemServerHookContext) {
        unregisterListener()

        val sysPropsClass = Class.forName(SYSTEM_PROPERTIES_CLASS, false, context.classLoader)
        val getPropMethod = sysPropsClass.getDeclaredMethod(
            "get",
            String::class.java,
            String::class.java,
        )
        val setPropMethod = sysPropsClass.getDeclaredMethod(
            "set",
            String::class.java,
            String::class.java,
        )

        val gfrcSupported = readProperty(getPropMethod, PROPERTY_GFRC_FEATURE, "false")
            .equals("true", ignoreCase = true)
        if (!gfrcSupported) {
            context.logI("ZTE_FEATURE_GFRC is not enabled on this device; skipping")
            return
        }

        val initialReason = if (context.isHotReload) "hot_reload" else "init"
        syncAllGameProperty(
            context = context,
            getPropMethod = getPropMethod,
            setPropMethod = setPropMethod,
            enabled = context.isFeatureEnabled(Feature.UNLOCK_SUPER_RESOLUTION),
            reason = initialReason,
        )

        val listener: (Feature, Boolean) -> Unit = { feature, enabled ->
            if (feature == Feature.UNLOCK_SUPER_RESOLUTION) {
                syncAllGameProperty(
                    context = context,
                    getPropMethod = getPropMethod,
                    setPropMethod = setPropMethod,
                    enabled = enabled,
                    reason = "pref_changed",
                )
            }
        }
        context.config.addChangeListener(listener)
        attachedConfig = context.config
        attachedListener = listener

        val mindSyncBinderClass = Class.forName(MIND_SYNC_BINDER_CLASS, false, context.classLoader)
        val getGfrcCapByPkgMethod = mindSyncBinderClass.getDeclaredMethod(
            "getGfrcCapByPkg",
            String::class.java,
        )
        context.hookMethod(
            executable = getGfrcCapByPkgMethod,
            localId = "am_mindsync_get_gfrc_cap_by_pkg",
            hooker = XposedInterface.Hooker { chain ->
                syncAllGameProperty(
                    context = context,
                    getPropMethod = getPropMethod,
                    setPropMethod = setPropMethod,
                    enabled = context.isFeatureEnabled(Feature.UNLOCK_SUPER_RESOLUTION),
                    reason = "getGfrcCapByPkg",
                )
                chain.proceed()
            },
        )

        context.logI("hooked $MIND_SYNC_BINDER_CLASS.getGfrcCapByPkg successfully")
    }

    override fun onUnload() {
        unregisterListener()
    }

    private fun unregisterListener() {
        val config = attachedConfig
        val listener = attachedListener
        attachedConfig = null
        attachedListener = null
        if (config != null && listener != null) {
            config.removeChangeListener(listener)
        }
    }

    private fun syncAllGameProperty(
        context: SystemServerHookContext,
        getPropMethod: Method,
        setPropMethod: Method,
        enabled: Boolean,
        reason: String,
    ) {
        val token = Binder.clearCallingIdentity()
        try {
            val current = readProperty(getPropMethod, PROPERTY_ALLGAME_ENABLE, "")
            val desired = if (enabled) "1" else "0"
            if (enabled && current == "1") {
                return
            }
            if (!enabled && current != "1") {
                return
            }
            setPropMethod.invoke(null, PROPERTY_ALLGAME_ENABLE, desired)
            context.logI("set $PROPERTY_ALLGAME_ENABLE=$desired ($reason)")
        } catch (tr: Throwable) {
            context.logW("failed to sync $PROPERTY_ALLGAME_ENABLE ($reason)", tr)
        } finally {
            Binder.restoreCallingIdentity(token)
        }
    }

    private fun readProperty(getPropMethod: Method, key: String, defaultValue: String): String {
        return runCatching {
            (getPropMethod.invoke(null, key, defaultValue) as? String) ?: defaultValue
        }.getOrDefault(defaultValue)
    }

    private companion object {
        const val SYSTEM_PROPERTIES_CLASS = "android.os.SystemProperties"
        const val MIND_SYNC_BINDER_CLASS = "com.android.server.am.MindSyncService\$1"
        const val PROPERTY_GFRC_FEATURE = "ro.vendor.feature.zte_feature_gfrc"
        const val PROPERTY_ALLGAME_ENABLE = "vendor.gpp.allgame.enable"
    }
}
