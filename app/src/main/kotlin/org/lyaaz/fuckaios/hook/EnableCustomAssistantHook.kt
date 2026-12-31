package org.lyaaz.fuckaios.hook

import android.annotation.SuppressLint
import android.app.SearchManager
import android.content.ComponentName
import android.content.ContentResolver
import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Binder
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.os.UserHandle
import android.provider.Settings
import io.github.libxposed.api.XposedInterface
import org.lyaaz.fuckaios.config.Feature
import org.lyaaz.fuckaios.config.ModuleConfig
import java.lang.reflect.Field
import java.lang.reflect.Method

/**
 * Enables switching to any user-selected digital assistant (`android.app.role.ASSISTANT`) on CN
 * AIOS by:
 * 1. Keeping user-installed `VoiceInteractionService` and `RecognitionService` active across
 *    `VoiceInteractionManagerService` initialization and reboots.
 * 2. Routing long-press power button (when enabled for voice assistant) through standard
 *    `LONG_PRESS_POWER_ASSISTANT` (`launchAssistAction`) instead of ZTE's hardcoded AI assistant
 *    broadcast.
 * 3. Routing physical side-key / AI-key voice assistant triggers (`SlideKeysCtrl`, `GameKeysCtrl`)
 *    through the standard system assistant, doing nothing when assistant is set to None.
 */
class EnableCustomAssistantHook : SystemServerHook {

    override val name: String = "CustomAssistant"

    @Volatile
    private var attachedConfig: ModuleConfig? = null

    @Volatile
    private var attachedListener: ((Feature, Boolean) -> Unit)? = null

    @Volatile
    private var voiceStubClass: Class<*>? = null

    @Volatile
    private var voiceServiceOuterField: Field? = null

    @Volatile
    private var voiceContextField: Field? = null

    @Volatile
    private var voiceRoleObserverField: Field? = null

    @Volatile
    private var voiceCurUserField: Field? = null

    @Volatile
    private var voiceGetCurInteractorMethod: Method? = null

    @Volatile
    private var voiceSetCurInteractorMethod: Method? = null

    @Volatile
    private var voiceGetCurRecognizerMethod: Method? = null

    @Volatile
    private var voiceInitRecognizerMethod: Method? = null

    @Volatile
    private var voiceSwitchImplMethod: Method? = null

    @Volatile
    private var voiceHideCurrentSessionMethod: Method? = null

    @Volatile
    private var roleObserverOnChangedMethod: Method? = null

    @SuppressLint("BlockedPrivateApi", "PrivateApi")
    override fun hook(context: SystemServerHookContext) {
        cleanup()

        val cl = context.classLoader
        hookVoiceInteraction(context, cl)
        hookPhoneWindowManager(context, cl)
        hookSideKeys(context, cl)

        if (context.isFeatureEnabled(Feature.ENABLE_CUSTOM_ASSISTANT)) {
            scheduleVoiceInteractionSync(
                context,
                if (context.isHotReload) "hot_reload" else "attach",
            )
        }

        val listener: (Feature, Boolean) -> Unit = { feature, enabled ->
            if (feature == Feature.ENABLE_CUSTOM_ASSISTANT && enabled) {
                scheduleVoiceInteractionSync(context, "pref_changed(enabled=true)")
            }
        }
        context.config.addChangeListener(listener)
        attachedConfig = context.config
        attachedListener = listener

        context.logI("registered custom digital assistant hooks in system_server")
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

    @SuppressLint("BlockedPrivateApi", "PrivateApi")
    private fun hookVoiceInteraction(context: SystemServerHookContext, cl: ClassLoader) {
        val serviceClass = Class.forName(VOICE_SERVICE_CLASS, false, cl)
        val stubClass = Class.forName(VOICE_STUB_CLASS, false, cl)
        val roleObserverClass = Class.forName(VOICE_ROLE_OBSERVER_CLASS, false, cl)
        val recognitionInfoClass = Class.forName(RECOGNITION_SERVICE_INFO_CLASS, false, cl)

        voiceStubClass = stubClass
        val outerField = stubClass.getDeclaredField("this$0").apply { isAccessible = true }
        val ctxField = serviceClass.getDeclaredField("mContext").apply { isAccessible = true }
        val roleObserverField = stubClass.getDeclaredField("mRoleObserver").apply { isAccessible = true }
        val curUserField = stubClass.getDeclaredField("mCurUser").apply { isAccessible = true }

        val getCurInteractor = stubClass.getDeclaredMethod(
            "getCurInteractor",
            Int::class.javaPrimitiveType,
        ).apply { isAccessible = true }
        val setCurInteractor = stubClass.getDeclaredMethod(
            "setCurInteractor",
            ComponentName::class.java,
            Int::class.javaPrimitiveType,
        ).apply { isAccessible = true }
        val getCurRecognizer = stubClass.getDeclaredMethod(
            "getCurRecognizer",
            Int::class.javaPrimitiveType,
        ).apply { isAccessible = true }
        val initRecognizer = stubClass.getDeclaredMethod(
            "initRecognizer",
            Int::class.javaPrimitiveType,
        ).apply { isAccessible = true }
        val switchImpl = stubClass.getDeclaredMethod(
            "switchImplementationIfNeeded",
            Boolean::class.javaPrimitiveType,
        ).apply { isAccessible = true }
        val hideCurrentSession = stubClass.getDeclaredMethod("hideCurrentSession").apply {
            isAccessible = true
        }
        val onRoleHoldersChanged = roleObserverClass.getDeclaredMethod(
            "onRoleHoldersChanged",
            String::class.java,
            UserHandle::class.java,
        ).apply { isAccessible = true }

        voiceServiceOuterField = outerField
        voiceContextField = ctxField
        voiceRoleObserverField = roleObserverField
        voiceCurUserField = curUserField
        voiceGetCurInteractorMethod = getCurInteractor
        voiceSetCurInteractorMethod = setCurInteractor
        voiceGetCurRecognizerMethod = getCurRecognizer
        voiceInitRecognizerMethod = initRecognizer
        voiceSwitchImplMethod = switchImpl
        voiceHideCurrentSessionMethod = hideCurrentSession
        roleObserverOnChangedMethod = onRoleHoldersChanged

        val getAvailableServices = recognitionInfoClass.getDeclaredMethod(
            "getAvailableServices",
            Context::class.java,
            Int::class.javaPrimitiveType,
        ).apply { isAccessible = true }
        val isSelectableAsDefault = recognitionInfoClass.getDeclaredMethod("isSelectableAsDefault")
            .apply { isAccessible = true }
        val getServiceInfo = recognitionInfoClass.getDeclaredMethod("getServiceInfo")
            .apply { isAccessible = true }

        val findAvailRecognizerMethod = stubClass.getDeclaredMethod(
            "findAvailRecognizer",
            String::class.java,
            Int::class.javaPrimitiveType,
        )
        context.hookMethod(
            executable = findAvailRecognizerMethod,
            localId = "vims_find_avail_recognizer",
            hooker = XposedInterface.Hooker { chain ->
                val result = chain.proceed() as? ComponentName
                if (result != null || !context.isFeatureEnabled(Feature.ENABLE_CUSTOM_ASSISTANT)) {
                    return@Hooker result
                }
                val stub = chain.thisObject ?: return@Hooker null
                val userId = chain.args[1] as Int
                val serviceContext = resolveVoiceContext(stub) ?: return@Hooker null
                findUserInstalledRecognizer(
                    serviceContext = serviceContext,
                    userId = userId,
                    getAvailableServices = getAvailableServices,
                    isSelectableAsDefault = isSelectableAsDefault,
                    getServiceInfo = getServiceInfo,
                )
            },
        )

        val initForUserNoTracingMethod = stubClass.getDeclaredMethod(
            "initForUserNoTracing",
            Int::class.javaPrimitiveType,
        )
        context.hookMethod(
            executable = initForUserNoTracingMethod,
            localId = "vims_init_for_user_no_tracing",
            hooker = XposedInterface.Hooker { chain ->
                if (!context.isFeatureEnabled(Feature.ENABLE_CUSTOM_ASSISTANT)) {
                    return@Hooker chain.proceed()
                }
                val stub = chain.thisObject ?: return@Hooker chain.proceed()
                val userId = chain.args[0] as Int
                val previousInteractor = runCatching {
                    getCurInteractor.invoke(stub, userId) as? ComponentName
                }.getOrNull()

                val result = chain.proceed()

                val currentInteractor = runCatching {
                    getCurInteractor.invoke(stub, userId) as? ComponentName
                }.getOrNull()
                if (currentInteractor == null) {
                    val synced = syncAssistantFromRole(context, stub, userId, "initForUserNoTracing")
                    val afterSync = runCatching {
                        getCurInteractor.invoke(stub, userId) as? ComponentName
                    }.getOrNull()
                    if (!synced && afterSync == null && previousInteractor != null) {
                        val serviceContext = resolveVoiceContext(stub)
                        if (serviceContext != null && isServiceInstalled(serviceContext, previousInteractor)) {
                            runCatching {
                                setCurInteractor.invoke(stub, previousInteractor, userId)
                                context.logI(
                                    "preserved non-system voice_interaction_service=$previousInteractor " +
                                        "(userId=$userId)",
                                )
                            }.onFailure { tr ->
                                context.logW("failed to preserve voice_interaction_service", tr)
                            }
                        }
                    }
                }
                result
            },
        )

        deoptimizeQuietly(context, stubClass, "initRecognizer", Int::class.javaPrimitiveType!!)
        deoptimizeQuietly(context, stubClass, "initForUser", Int::class.javaPrimitiveType!!)
    }

    @SuppressLint("BlockedPrivateApi", "PrivateApi")
    private fun hookPhoneWindowManager(context: SystemServerHookContext, cl: ClassLoader) {
        val pwmClass = Class.forName(PHONE_WINDOW_MANAGER_CLASS, false, cl)
        val ztePowerToVoiceField = pwmClass.getDeclaredField("ZTE_POWER_TO_VOICEASSIST")
            .apply { isAccessible = true }
        val voiceAssistStatusField = pwmClass.getDeclaredField("mVoiceAssistStatus")
            .apply { isAccessible = true }
        val isDeviceProvisionedMethod = pwmClass.getDeclaredMethod("isDeviceProvisioned")
            .apply { isAccessible = true }
        val isInKidszoneMethod = pwmClass.getDeclaredMethod("isInKidszoneLauncher")
            .apply { isAccessible = true }
        val isInPrivateZoneMethod = pwmClass.getDeclaredMethod("isInPrivateZoneLauncher")
            .apply { isAccessible = true }

        val getResolvedBehaviorMethod = pwmClass.getDeclaredMethod("getResolvedLongPressOnPowerBehavior")
        context.hookMethod(
            executable = getResolvedBehaviorMethod,
            localId = "pwm_get_resolved_long_press_power_behavior",
            hooker = XposedInterface.Hooker { chain ->
                val result = chain.proceed() as? Int ?: return@Hooker null
                if (result != LONG_PRESS_POWER_GO_TO_VOICE_ASSIST ||
                    !context.isFeatureEnabled(Feature.ENABLE_CUSTOM_ASSISTANT)
                ) {
                    return@Hooker result
                }
                val ztePowerToVoice = runCatching { ztePowerToVoiceField.getInt(null) }.getOrDefault(0)
                val voiceStatus = runCatching { voiceAssistStatusField.getInt(null) }.getOrDefault(0)
                if (ztePowerToVoice != 1 || voiceStatus != 1) {
                    return@Hooker result
                }
                val pwm = chain.thisObject ?: return@Hooker result
                val provisioned = runCatching {
                    isDeviceProvisionedMethod.invoke(pwm) as? Boolean
                }.getOrDefault(true) ?: true
                if (!provisioned) {
                    return@Hooker LONG_PRESS_POWER_GLOBAL_ACTIONS
                }
                val blockedByZone = runCatching {
                    (isInKidszoneMethod.invoke(pwm) as? Boolean == true) ||
                        (isInPrivateZoneMethod.invoke(pwm) as? Boolean == true)
                }.getOrDefault(false)
                if (blockedByZone) {
                    return@Hooker LONG_PRESS_POWER_NOTHING
                }
                LONG_PRESS_POWER_ASSISTANT
            },
        )

        deoptimizeQuietly(context, pwmClass, "powerLongPress", Long::class.javaPrimitiveType!!)
        deoptimizeQuietly(context, "$PHONE_WINDOW_MANAGER_CLASS\$PowerKeyRule", cl, "getLongPressTimeoutMs")
    }

    @SuppressLint("BlockedPrivateApi", "PrivateApi")
    private fun hookSideKeys(context: SystemServerHookContext, cl: ClassLoader) {
        val slideClass = Class.forName(SLIDE_KEYS_CTRL_CLASS, false, cl)
        val slideContextField = slideClass.getDeclaredField("mContext").apply { isAccessible = true }
        val slidePowerField = slideClass.getDeclaredField("mPowerManager").apply { isAccessible = true }
        val slideUserIdField = slideClass.getDeclaredField("mCurrentUserId").apply { isAccessible = true }

        val launchAiAsrModeMethod = slideClass.getDeclaredMethod(
            "launchAiAsrMode",
            Boolean::class.javaPrimitiveType,
            Boolean::class.javaPrimitiveType,
        )
        context.hookMethod(
            executable = launchAiAsrModeMethod,
            localId = "slide_key_launch_ai_asr_mode",
            hooker = XposedInterface.Hooker { chain ->
                if (!context.isFeatureEnabled(Feature.ENABLE_CUSTOM_ASSISTANT)) {
                    return@Hooker chain.proceed()
                }
                val ctrl = chain.thisObject ?: return@Hooker chain.proceed()
                val slideOpen = chain.args[0] as Boolean
                val isScreenOn = chain.args[1] as Boolean
                if (slideOpen) {
                    val ctrlContext = slideContextField.get(ctrl) as? Context ?: return@Hooker null
                    val userId = slideUserIdField.getInt(ctrl)
                    if (!hasConfiguredAssistant(ctrlContext, userId)) {
                        context.logI("slide key opened with assistant set to None; ignoring")
                        return@Hooker null
                    }
                    if (!isScreenOn) {
                        val pm = slidePowerField.get(ctrl) as? PowerManager
                        wakeUpQuietly(pm, "slideKey")
                    }
                    launchSystemAssistant(context, ctrlContext, cl)
                } else {
                    hideCurrentVoiceSession(context, cl)
                }
                null
            },
        )

        deoptimizeQuietly(
            context,
            slideClass,
            "notifyCameraSlideKeySwitchChanged",
            Long::class.javaPrimitiveType!!,
            Boolean::class.javaPrimitiveType!!,
            Boolean::class.javaPrimitiveType!!,
        )

        val gameKeysClass = Class.forName(GAME_KEYS_CTRL_CLASS, false, cl)
        val gameContextField = gameKeysClass.getDeclaredField("mContext").apply { isAccessible = true }
        val gamePowerField = gameKeysClass.getDeclaredField("mPowerManager").apply { isAccessible = true }
        val gameUserIdField = gameKeysClass.getDeclaredField("mCurrentUserId").apply { isAccessible = true }

        val launchZteVoiceBallMethod = gameKeysClass.getDeclaredMethod(
            "launchZteVoiceBall",
            String::class.java,
        )
        context.hookMethod(
            executable = launchZteVoiceBallMethod,
            localId = "game_key_launch_zte_voice_ball",
            hooker = XposedInterface.Hooker { chain ->
                if (!context.isFeatureEnabled(Feature.ENABLE_CUSTOM_ASSISTANT)) {
                    return@Hooker chain.proceed()
                }
                val ctrl = chain.thisObject ?: return@Hooker chain.proceed()
                val ctrlContext = gameContextField.get(ctrl) as? Context ?: return@Hooker null
                val userId = gameUserIdField.getInt(ctrl)
                if (!hasConfiguredAssistant(ctrlContext, userId)) {
                    context.logI("AI key pressed with assistant set to None; ignoring")
                    return@Hooker null
                }
                val pm = gamePowerField.get(ctrl) as? PowerManager
                wakeUpQuietly(pm, "AiKey")
                launchSystemAssistant(context, ctrlContext, cl)
                null
            },
        )

        deoptimizeQuietly(
            context,
            gameKeysClass,
            "launchZteAi",
            String::class.java,
            String::class.java,
            Int::class.javaPrimitiveType!!,
        )
    }

    private fun scheduleVoiceInteractionSync(context: SystemServerHookContext, reason: String) {
        val handler = resolveBackgroundHandler(context.classLoader)
        handler.post {
            val stub = resolveVoiceInteractionStub(context.classLoader)
            if (stub == null) {
                context.logW("voiceinteraction service unavailable; skipping sync ($reason)")
                return@post
            }
            val token = Binder.clearCallingIdentity()
            try {
                val userId = runCatching { voiceCurUserField?.getInt(stub) }.getOrNull() ?: USER_SYSTEM
                val curRecognizer = runCatching {
                    voiceGetCurRecognizerMethod?.invoke(stub, userId) as? ComponentName
                }.getOrNull()
                if (curRecognizer == null) {
                    runCatching { voiceInitRecognizerMethod?.invoke(stub, userId) }
                        .onFailure { tr -> context.logW("failed to init recognizer ($reason)", tr) }
                }

                val curInteractor = runCatching {
                    voiceGetCurInteractorMethod?.invoke(stub, userId) as? ComponentName
                }.getOrNull()
                if (curInteractor == null) {
                    syncAssistantFromRole(context, stub, userId, reason)
                }
                runCatching { voiceSwitchImplMethod?.invoke(stub, false) }
                    .onFailure { tr -> context.logW("failed to switch voice implementation ($reason)", tr) }
                val activeInteractor = runCatching {
                    voiceGetCurInteractorMethod?.invoke(stub, userId) as? ComponentName
                }.getOrNull()
                context.logI(
                    "synced voice interaction state ($reason, userId=$userId, interactor=$activeInteractor)",
                )
            } finally {
                Binder.restoreCallingIdentity(token)
            }
        }
    }

    private fun syncAssistantFromRole(
        context: SystemServerHookContext,
        stub: Any,
        userId: Int,
        reason: String,
    ): Boolean {
        val observer = runCatching { voiceRoleObserverField?.get(stub) }.getOrNull() ?: return false
        val method = roleObserverOnChangedMethod ?: return false
        val token = Binder.clearCallingIdentity()
        return try {
            val userHandle = UserHandle::class.java.getMethod("of", Int::class.javaPrimitiveType)
                .invoke(null, userId) as UserHandle
            method.invoke(observer, ROLE_ASSISTANT, userHandle)
            true
        } catch (tr: Throwable) {
            context.logW("failed to sync assistant role ($reason, userId=$userId)", tr)
            false
        } finally {
            Binder.restoreCallingIdentity(token)
        }
    }

    private fun resolveVoiceInteractionStub(classLoader: ClassLoader): Any? {
        val stubClass = voiceStubClass ?: return null
        return runCatching {
            val smClass = Class.forName(SERVICE_MANAGER_CLASS, false, classLoader)
            val service = smClass.getMethod("getService", String::class.java)
                .invoke(null, VOICE_INTERACTION_SERVICE)
            if (stubClass.isInstance(service)) service else null
        }.getOrNull()
    }

    private fun resolveVoiceContext(stub: Any): Context? {
        return runCatching {
            val outer = voiceServiceOuterField?.get(stub) ?: return@runCatching null
            voiceContextField?.get(outer) as? Context
        }.getOrNull()
    }

    private fun findUserInstalledRecognizer(
        serviceContext: Context,
        userId: Int,
        getAvailableServices: Method,
        isSelectableAsDefault: Method,
        getServiceInfo: Method,
    ): ComponentName? {
        val raw = runCatching {
            getAvailableServices.invoke(null, serviceContext, userId) as? List<*>
        }.getOrNull() ?: return null
        if (raw.isEmpty()) {
            return null
        }
        val preferred = raw.firstOrNull { item ->
            item != null && runCatching { isSelectableAsDefault.invoke(item) as? Boolean }.getOrDefault(false) == true
        } ?: raw.firstOrNull()
        val si = preferred?.let {
            runCatching { getServiceInfo.invoke(it) as? ServiceInfo }.getOrNull()
        } ?: return null
        return ComponentName(si.packageName, si.name)
    }

    private fun isServiceInstalled(context: Context, component: ComponentName): Boolean {
        return runCatching {
            @Suppress("DEPRECATION")
            context.packageManager.getServiceInfo(component, MATCH_DIRECT_BOOT_ALL)
            true
        }.getOrDefault(false)
    }

    private fun hasConfiguredAssistant(context: Context, userId: Int): Boolean {
        val token = Binder.clearCallingIdentity()
        return try {
            val method = Settings.Secure::class.java.getMethod(
                "getStringForUser",
                ContentResolver::class.java,
                String::class.java,
                Int::class.javaPrimitiveType,
            )
            val value = method.invoke(null, context.contentResolver, SETTING_ASSISTANT, userId) as? String
            value != null && value.isNotBlank()
        } catch (_: Throwable) {
            false
        } finally {
            Binder.restoreCallingIdentity(token)
        }
    }

    private fun wakeUpQuietly(powerManager: PowerManager?, reason: String) {
        if (powerManager == null) return
        val token = Binder.clearCallingIdentity()
        try {
            PowerManager::class.java.getMethod(
                "wakeUp",
                Long::class.javaPrimitiveType,
                String::class.java,
            ).invoke(powerManager, SystemClock.uptimeMillis(), reason)
        } catch (_: Throwable) {
            // Best effort wake-up before launching assistant.
        } finally {
            Binder.restoreCallingIdentity(token)
        }
    }

    private fun launchSystemAssistant(
        hookContext: SystemServerHookContext,
        context: Context,
        classLoader: ClassLoader,
    ) {
        val token = Binder.clearCallingIdentity()
        try {
            val bundle = Bundle().apply {
                putLong(EXTRA_ASSIST_TIME, SystemClock.uptimeMillis())
                putInt(EXTRA_INVOCATION_TYPE, INVOCATION_TYPE_POWER_BUTTON_LONG_PRESS)
            }
            val searchManager = context.getSystemService(SearchManager::class.java)
            if (searchManager != null) {
                SearchManager::class.java.getMethod("launchAssist", Bundle::class.java)
                    .invoke(searchManager, bundle)
                return
            }
            val localServicesClass = Class.forName(LOCAL_SERVICES_CLASS, false, classLoader)
            val statusBarInternalClass = Class.forName(STATUS_BAR_MANAGER_INTERNAL_CLASS, false, classLoader)
            val statusBarInternal = localServicesClass.getMethod("getService", Class::class.java)
                .invoke(null, statusBarInternalClass)
            statusBarInternal?.javaClass?.getMethod("startAssist", Bundle::class.java)
                ?.invoke(statusBarInternal, bundle)
        } catch (tr: Throwable) {
            hookContext.logW("failed to launch system digital assistant from side key", tr)
        } finally {
            Binder.restoreCallingIdentity(token)
        }
    }

    private fun hideCurrentVoiceSession(
        hookContext: SystemServerHookContext,
        classLoader: ClassLoader,
    ) {
        val stub = resolveVoiceInteractionStub(classLoader) ?: return
        val method = voiceHideCurrentSessionMethod ?: return
        val token = Binder.clearCallingIdentity()
        try {
            method.invoke(stub)
        } catch (tr: Throwable) {
            hookContext.logW("failed to hide current voice interaction session", tr)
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
        const val VOICE_SERVICE_CLASS = "com.android.server.voiceinteraction.VoiceInteractionManagerService"
        const val VOICE_STUB_CLASS = "$VOICE_SERVICE_CLASS\$VoiceInteractionManagerServiceStub"
        const val VOICE_ROLE_OBSERVER_CLASS = "$VOICE_STUB_CLASS\$RoleObserver"
        const val RECOGNITION_SERVICE_INFO_CLASS = "com.android.server.voiceinteraction.RecognitionServiceInfo"

        const val PHONE_WINDOW_MANAGER_CLASS = "com.android.server.policy.PhoneWindowManager"
        const val SLIDE_KEYS_CTRL_CLASS = "com.android.server.redmagic.SlideKeysCtrl"
        const val GAME_KEYS_CTRL_CLASS = "com.android.server.redmagic.GameKeysCtrl"

        const val SERVICE_MANAGER_CLASS = "android.os.ServiceManager"
        const val LOCAL_SERVICES_CLASS = "com.android.server.LocalServices"
        const val STATUS_BAR_MANAGER_INTERNAL_CLASS = "com.android.server.statusbar.StatusBarManagerInternal"
        const val BACKGROUND_THREAD_CLASS = "com.android.internal.os.BackgroundThread"

        const val VOICE_INTERACTION_SERVICE = "voiceinteraction"
        const val ROLE_ASSISTANT = "android.app.role.ASSISTANT"
        const val SETTING_ASSISTANT = "assistant"

        const val LONG_PRESS_POWER_NOTHING = 0
        const val LONG_PRESS_POWER_GLOBAL_ACTIONS = 1
        const val LONG_PRESS_POWER_GO_TO_VOICE_ASSIST = 4
        const val LONG_PRESS_POWER_ASSISTANT = 5

        const val EXTRA_ASSIST_TIME = "android.intent.extra.TIME"
        const val EXTRA_INVOCATION_TYPE = "invocation_type"
        const val INVOCATION_TYPE_POWER_BUTTON_LONG_PRESS = 6
        const val MATCH_DIRECT_BOOT_ALL = 0x000C0000

        const val USER_SYSTEM = 0
    }
}
