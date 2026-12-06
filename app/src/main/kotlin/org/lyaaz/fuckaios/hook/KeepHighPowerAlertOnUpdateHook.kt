package org.lyaaz.fuckaios.hook

import android.content.Context
import android.content.Intent
import io.github.libxposed.api.XposedInterface
import org.lyaaz.fuckaios.config.Feature

class KeepHighPowerAlertOnUpdateHook : PackageHook {

    override val name: String = "KeepHighPowerAlertOnUpdate"

    override val targetPackage: String = "com.zte.powersavemode"

    override fun matches(packageName: String, processName: String, isFirstPackage: Boolean): Boolean {
        return isFirstPackage && packageName == targetPackage
    }

    override fun hook(context: PackageHookContext) {
        val receiverClass = resolveClass(context, RECEIVER_CLASS)
        val onReceiveMethod = receiverClass.getDeclaredMethod(
            "onReceive",
            Context::class.java,
            Intent::class.java,
        )

        context.hookMethod(
            executable = onReceiveMethod,
            localId = "powersavemode_package_changed_on_receive",
            hooker = XposedInterface.Hooker { chain ->
                if (!context.isFeatureEnabled(Feature.KEEP_HIGH_POWER_ALERT_ON_UPDATE)) {
                    return@Hooker chain.proceed()
                }
                val shouldSkip = runCatching {
                    val intent = chain.args.getOrNull(1) as? Intent ?: return@runCatching false
                    if (intent.action != Intent.ACTION_PACKAGE_REMOVED) {
                        return@runCatching false
                    }
                    if (!intent.getBooleanExtra(Intent.EXTRA_REPLACING, false)) {
                        return@runCatching false
                    }
                    val pkg = intent.data?.schemeSpecificPart ?: "<unknown>"
                    context.logI(
                        "skipped PACKAGE_REMOVED forwarding during package update " +
                            "(pkg=$pkg, process=${context.processName})",
                    )
                    true
                }.onFailure { tr ->
                    context.logW("failed to inspect PackageChangedReceiver intent; falling back to original", tr)
                }.getOrDefault(false)

                if (shouldSkip) {
                    return@Hooker null
                }
                chain.proceed()
            },
        )

        context.logI(
            "hooked $RECEIVER_CLASS.onReceive successfully (process=${context.processName})",
        )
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

    private companion object {
        const val RECEIVER_CLASS = "com.zte.powersavemode.service.BackgroundService\$PackageChangedReceiver"
    }
}
