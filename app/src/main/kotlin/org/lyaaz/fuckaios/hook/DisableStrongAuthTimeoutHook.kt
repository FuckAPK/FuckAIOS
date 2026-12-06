package org.lyaaz.fuckaios.hook

import android.os.Message
import io.github.libxposed.api.XposedInterface
import org.lyaaz.fuckaios.config.Feature
import java.lang.reflect.Method

class DisableStrongAuthTimeoutHook : SystemServerHook {

    override val name: String = "StrongAuthTimeout"

    override fun hook(context: SystemServerHookContext) {
        runCatching {
            hookAospStrongAuth(context)
        }.onFailure { tr ->
            context.logE("failed to hook AOSP LockSettingsStrongAuth", tr)
        }

        runCatching {
            hookZteBiometricFallback(context)
        }.onFailure { tr ->
            context.logE("failed to hook ZTE BiometricFallbackController", tr)
        }
    }

    private fun hookAospStrongAuth(context: SystemServerHookContext) {
        val strongAuthClass = Class.forName(
            "com.android.server.locksettings.LockSettingsStrongAuth",
            false,
            context.classLoader,
        )

        val alarmManagerField = runCatching {
            strongAuthClass.getDeclaredField("mAlarmManager").apply { isAccessible = true }
        }.getOrNull()
        val listenersMapField = runCatching {
            strongAuthClass.getDeclaredField("mStrongAuthTimeoutAlarmListenerForUser").apply { isAccessible = true }
        }.getOrNull()

        val rescheduleMethod = strongAuthClass.getDeclaredMethod(
            "rescheduleStrongAuthTimeoutAlarm",
            Long::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
        )
        context.hookMethod(
            executable = rescheduleMethod,
            localId = "aosp_reschedule_strong_auth_timeout",
            hooker = XposedInterface.Hooker { chain ->
                if (!context.isFeatureEnabled(Feature.STRONG_AUTH_TIMEOUT)) {
                    return@Hooker chain.proceed()
                }
                val userId = chain.getArg(1) as Int
                runCatching {
                    val instance = chain.thisObject
                    val alarmManager = alarmManagerField?.get(instance) as? android.app.AlarmManager
                    val map = listenersMapField?.get(instance) as? MutableMap<*, *>
                    val existing = map?.remove(userId) as? android.app.AlarmManager.OnAlarmListener
                    if (alarmManager != null && existing != null) {
                        alarmManager.cancel(existing)
                        context.logI("cancelled pre-existing 72h strong auth alarm for userId=$userId")
                    }
                }
                context.logI("suppressed 72h strong auth timeout alarm for userId=$userId")
                null
            },
        )
        deoptimizeQuietly(
            context,
            strongAuthClass,
            "handleScheduleStrongAuthTimeout",
            Int::class.javaPrimitiveType!!,
        )
        deoptimizeQuietly(
            context,
            strongAuthClass,
            "handleRefreshStrongAuthTimeout",
            Int::class.javaPrimitiveType!!,
        )

        val nonStrongTimeoutMethod = strongAuthClass.getDeclaredMethod(
            "handleScheduleNonStrongBiometricTimeout",
            Int::class.javaPrimitiveType,
        )
        context.hookMethod(
            executable = nonStrongTimeoutMethod,
            localId = "aosp_non_strong_biometric_timeout",
            hooker = XposedInterface.Hooker { chain ->
                if (!context.isFeatureEnabled(Feature.STRONG_AUTH_TIMEOUT)) {
                    return@Hooker chain.proceed()
                }
                val userId = chain.getArg(0)
                context.logI("suppressed non-strong biometric 24h timeout alarm for userId=$userId")
                null
            },
        )

        val nonStrongIdleTimeoutMethod = strongAuthClass.getDeclaredMethod(
            "handleScheduleNonStrongBiometricIdleTimeout",
            Int::class.javaPrimitiveType,
        )
        context.hookMethod(
            executable = nonStrongIdleTimeoutMethod,
            localId = "aosp_non_strong_biometric_idle_timeout",
            hooker = XposedInterface.Hooker { chain ->
                if (!context.isFeatureEnabled(Feature.STRONG_AUTH_TIMEOUT)) {
                    return@Hooker chain.proceed()
                }
                val userId = chain.getArg(0)
                context.logI("suppressed non-strong biometric 4h idle timeout alarm for userId=$userId")
                null
            },
        )

        runCatching {
            val handlerClass = Class.forName(
                "com.android.server.locksettings.LockSettingsStrongAuth\$1",
                false,
                context.classLoader,
            )
            deoptimizeQuietly(context, handlerClass, "handleMessage", Message::class.java)
        }.onFailure { tr ->
            context.logW("unable to deoptimize LockSettingsStrongAuth\$1.handleMessage", tr)
        }

        // Safety net for any alarms scheduled before hot reload.
        hookAlarmOnAlarmNoOp(
            context = context,
            className = "com.android.server.locksettings.LockSettingsStrongAuth\$StrongAuthTimeoutAlarmListener",
            localId = "aosp_strong_auth_alarm_onAlarm",
            label = "StrongAuthTimeoutAlarmListener.onAlarm",
        )
        hookAlarmOnAlarmNoOp(
            context = context,
            className = "com.android.server.locksettings.LockSettingsStrongAuth\$NonStrongBiometricTimeoutAlarmListener",
            localId = "aosp_non_strong_alarm_onAlarm",
            label = "NonStrongBiometricTimeoutAlarmListener.onAlarm",
        )
        hookAlarmOnAlarmNoOp(
            context = context,
            className = "com.android.server.locksettings.LockSettingsStrongAuth\$NonStrongBiometricIdleTimeoutAlarmListener",
            localId = "aosp_non_strong_idle_alarm_onAlarm",
            label = "NonStrongBiometricIdleTimeoutAlarmListener.onAlarm",
        )

        context.logI("hooked AOSP LockSettingsStrongAuth successfully")
    }

    private fun hookZteBiometricFallback(context: SystemServerHookContext) {
        val bfcClass = Class.forName(
            "com.android.server.locksettings.biometricfallback.BiometricFallbackController",
            false,
            context.classLoader,
        )
        val timeoutTypeClass = Class.forName(
            "com.android.server.locksettings.biometricfallback.BiometricFallbackController\$TimeoutType",
            false,
            context.classLoader,
        )
        val observerClass = Class.forName(
            "com.android.server.locksettings.biometricfallback.BiometricFallbackController\$BiometricObserver",
            false,
            context.classLoader,
        )

        val getFallbackTimeMethod = observerClass.getDeclaredMethod(
            "getFallbackTime",
            timeoutTypeClass,
            Int::class.javaPrimitiveType,
        )
        context.hookMethod(
            executable = getFallbackTimeMethod,
            localId = "zte_bfc_get_fallback_time",
            hooker = XposedInterface.Hooker { chain ->
                if (!context.isFeatureEnabled(Feature.STRONG_AUTH_TIMEOUT)) {
                    return@Hooker chain.proceed()
                }
                val timeoutType = chain.getArg(0)
                val userId = chain.getArg(1)
                context.logI("suppressed ZTE BiometricFallback timeout ($timeoutType) for userId=$userId")
                0L
            },
        )

        val handleAlarmTimeoutMethod = bfcClass.getDeclaredMethod(
            "handleAlarmTimeout",
            Int::class.javaPrimitiveType,
            timeoutTypeClass,
        )
        context.hookMethod(
            executable = handleAlarmTimeoutMethod,
            localId = "zte_bfc_handle_alarm_timeout",
            hooker = XposedInterface.Hooker { chain ->
                if (!context.isFeatureEnabled(Feature.STRONG_AUTH_TIMEOUT)) {
                    return@Hooker chain.proceed()
                }
                val userId = chain.getArg(0)
                val timeoutType = chain.getArg(1)
                context.logI("suppressed ZTE BiometricFallbackController.handleAlarmTimeout ($timeoutType, userId=$userId)")
                null
            },
        )

        deoptimizeQuietly(context, bfcClass, "handleStrongAuthUnlocked", Int::class.javaPrimitiveType!!)
        deoptimizeQuietly(context, bfcClass, "handleConfifChanged", Int::class.javaPrimitiveType!!, timeoutTypeClass)
        deoptimizeQuietly(context, bfcClass, "handleFingerprintAuthed", Int::class.javaPrimitiveType!!)

        runCatching {
            val handlerClass = Class.forName(
                "com.android.server.locksettings.biometricfallback.BiometricFallbackController\$1",
                false,
                context.classLoader,
            )
            deoptimizeQuietly(context, handlerClass, "handleMessage", Message::class.java)
        }.onFailure { tr ->
            context.logW("unable to deoptimize BiometricFallbackController\$1.handleMessage", tr)
        }

        context.logI("hooked ZTE BiometricFallbackController successfully")
    }

    private fun hookAlarmOnAlarmNoOp(
        context: SystemServerHookContext,
        className: String,
        localId: String,
        label: String,
    ) {
        runCatching {
            val listenerClass = Class.forName(className, false, context.classLoader)
            val onAlarmMethod = listenerClass.getDeclaredMethod("onAlarm")
            context.hookMethod(
                executable = onAlarmMethod,
                localId = localId,
                hooker = XposedInterface.Hooker { chain ->
                    if (!context.isFeatureEnabled(Feature.STRONG_AUTH_TIMEOUT)) {
                        return@Hooker chain.proceed()
                    }
                    context.logI("suppressed firing of pre-existing alarm: $label")
                    null
                },
            )
        }.onFailure { tr ->
            context.logW("unable to hook $label", tr)
        }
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
