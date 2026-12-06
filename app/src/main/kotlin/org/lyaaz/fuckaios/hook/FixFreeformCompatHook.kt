package org.lyaaz.fuckaios.hook

import android.content.ComponentName
import android.content.Context
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Rect
import io.github.libxposed.api.XposedInterface
import org.lyaaz.fuckaios.config.Feature
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.roundToInt

class FixFreeformCompatHook : SystemServerHook {

    override val name: String = "FreeformCompat"

    private val seenWhitelistPackages = ConcurrentHashMap.newKeySet<String>()
    private val originalForceSupportCache = ConcurrentHashMap<String, Boolean>()
    private val loggedNativeAspectEvents = ConcurrentHashMap.newKeySet<String>()
    private val inNativeAspectContext = ThreadLocal<Boolean>()

    private var isForceSupportMethod: Method? = null
    private var isForceSupportOriginInvoker: XposedInterface.Invoker<*, Method>? = null
    private var activityRecordInfoField: Field? = null
    private var activityInfoResizeModeField: Field? = null
    private var taskAtmServiceField: Field? = null
    private var atmContextField: Field? = null
    private var taskTopRunningMethod: Method? = null
    private var taskTopNonFinishingMethod: Method? = null
    private var taskSetCurWrGlobalScaleMethod: Method? = null
    private var taskGetBoundsMethod: Method? = null
    private var activityGetRootTaskMethod: Method? = null
    private var modifierGetCaptionHeightMethod: Method? = null
    private var modifierIsHangActivityMethod: Method? = null
    private var modifierGetWrGlobalScaleTaskMethod: Method? = null
    private var modifierGetDefaultWrGlobalScaleBoolMethod: Method? = null
    private var modifierGetDefaultHangScaleMethod: Method? = null
    private var tdaIsRequestLandscapeActivityMethod: Method? = null

    override fun hook(context: SystemServerHookContext) {
        val cl = context.classLoader
        val windowReplyUtilsClass = Class.forName("android.app.WindowReplyUtils", false, cl)
        val tdaMifavorClass = Class.forName("com.android.server.wm.TaskDisplayAreaMifavor", false, cl)
        val taskMifavorClass = Class.forName("com.android.server.wm.TaskMifavor", false, cl)
        val modifierClass = Class.forName("com.android.server.wm.TaskLaunchParamsModifierMifavor", false, cl)
        val taskClass = Class.forName("com.android.server.wm.Task", false, cl)
        val activityRecordClass = Class.forName("com.android.server.wm.ActivityRecord", false, cl)
        val atmClass = Class.forName("com.android.server.wm.ActivityTaskManagerService", false, cl)
        val displayContentClass = Class.forName("com.android.server.wm.DisplayContent", false, cl)
        val wmsClass = Class.forName("com.android.server.wm.WindowManagerService", false, cl)

        cacheReflection(
            context = context,
            windowReplyUtilsClass = windowReplyUtilsClass,
            tdaMifavorClass = tdaMifavorClass,
            modifierClass = modifierClass,
            taskClass = taskClass,
            activityRecordClass = activityRecordClass,
            atmClass = atmClass,
        )

        hookForceSupportWhitelist(context, windowReplyUtilsClass)
        hookNativeAspectParams(
            context = context,
            modifierClass = modifierClass,
            taskClass = taskClass,
            taskMifavorClass = taskMifavorClass,
            tdaMifavorClass = tdaMifavorClass,
            activityRecordClass = activityRecordClass,
            displayContentClass = displayContentClass,
            wmsClass = wmsClass,
        )
        deoptimizeCallers(
            context = context,
            tdaMifavorClass = tdaMifavorClass,
            taskMifavorClass = taskMifavorClass,
            taskClass = taskClass,
            activityRecordClass = activityRecordClass,
            modifierClass = modifierClass,
            displayContentClass = displayContentClass,
            wmsClass = wmsClass,
        )
        context.logI("hooked WindowReply whitelist and native-aspect compat pipeline successfully")
    }

    private fun cacheReflection(
        context: SystemServerHookContext,
        windowReplyUtilsClass: Class<*>,
        tdaMifavorClass: Class<*>,
        modifierClass: Class<*>,
        taskClass: Class<*>,
        activityRecordClass: Class<*>,
        atmClass: Class<*>,
    ) {
        val forceSupportMethod = windowReplyUtilsClass.getDeclaredMethod(
            "isForceSupportWhiteListForWR",
            String::class.java,
        )
        isForceSupportMethod = forceSupportMethod
        isForceSupportOriginInvoker = context.module
            .getInvoker(forceSupportMethod)
            .setType(XposedInterface.Invoker.Type.ORIGIN)
        activityRecordInfoField = activityRecordClass.getField("info")
        activityInfoResizeModeField = ActivityInfo::class.java.getDeclaredField("resizeMode").apply {
            isAccessible = true
        }
        taskAtmServiceField = taskClass.getField("mAtmService")
        atmContextField = atmClass.getField("mContext")
        taskTopRunningMethod = taskClass.getDeclaredMethod("topRunningActivityLocked")
        taskTopNonFinishingMethod = runCatching {
            taskClass.getMethod("getTopNonFinishingActivity")
        }.getOrNull()
        taskSetCurWrGlobalScaleMethod = taskClass.getDeclaredMethod(
            "setCurWrGlobalScale",
            Float::class.javaPrimitiveType,
        )
        taskGetBoundsMethod = taskClass.getMethod("getBounds")
        activityGetRootTaskMethod = activityRecordClass.getMethod("getRootTask")
        modifierGetCaptionHeightMethod = modifierClass.getDeclaredMethod("getCaptionHeightWR")
        modifierIsHangActivityMethod = modifierClass.getDeclaredMethod(
            "isWindowReplyStateHang",
            Context::class.java,
            activityRecordClass,
        )
        modifierGetWrGlobalScaleTaskMethod = modifierClass.getDeclaredMethod(
            "getWrGlobalScale",
            Context::class.java,
            taskClass,
        )
        modifierGetDefaultWrGlobalScaleBoolMethod = modifierClass.getDeclaredMethod(
            "getDefaultWrGlobalScale",
            Context::class.java,
            Boolean::class.javaPrimitiveType,
        )
        modifierGetDefaultHangScaleMethod = runCatching {
            modifierClass.getDeclaredMethod(
                "getDefaultWrGlobalScaleForHang",
                Context::class.java,
            )
        }.getOrNull()
        tdaIsRequestLandscapeActivityMethod = tdaMifavorClass.getDeclaredMethod(
            "isRequestLandscapeActivity",
            activityRecordClass,
        )
    }

    private fun hookForceSupportWhitelist(
        context: SystemServerHookContext,
        windowReplyUtilsClass: Class<*>,
    ) {
        val method = isForceSupportMethod ?: windowReplyUtilsClass.getDeclaredMethod(
            "isForceSupportWhiteListForWR",
            String::class.java,
        )
        context.hookMethod(
            executable = method,
            localId = "wm_window_reply_force_support_whitelist",
            hooker = XposedInterface.Hooker { chain ->
                if (!context.isFeatureEnabled(Feature.FREEFORM_COMPAT)) {
                    return@Hooker chain.proceed()
                }
                val packageName = chain.getArg(0) as? String
                if (packageName.isNullOrBlank() || packageName in EXCLUDED_PACKAGES) {
                    return@Hooker chain.proceed()
                }
                if (seenWhitelistPackages.add(packageName)) {
                    val original = (chain.proceed() as? Boolean) ?: false
                    originalForceSupportCache[packageName] = original
                    if (!original) {
                        context.logI("granted WindowReply forceSupport whitelist for $packageName")
                    }
                }
                true
            },
        )
    }

    private fun hookNativeAspectParams(
        context: SystemServerHookContext,
        modifierClass: Class<*>,
        taskClass: Class<*>,
        taskMifavorClass: Class<*>,
        tdaMifavorClass: Class<*>,
        activityRecordClass: Class<*>,
        displayContentClass: Class<*>,
        wmsClass: Class<*>,
    ) {
        // 1. Fullscreen -> freeform toggle (normal & hang)
        val setFreeformWrMethod = taskClass.getDeclaredMethod(
            "setFreeformWindowingMode_WindowReply",
            Rect::class.java,
        )
        context.hookMethod(
            executable = setFreeformWrMethod,
            localId = "wm_task_set_freeform_wr_bounds",
            hooker = XposedInterface.Hooker { chain ->
                if (!context.isFeatureEnabled(Feature.FREEFORM_COMPAT)) {
                    return@Hooker chain.proceed()
                }
                val task = chain.thisObject
                val rect = chain.getArg(0) as? Rect
                if (task == null || rect == null || rect.isEmpty) {
                    return@Hooker chain.proceed()
                }
                val topActivity = getTopActivity(task)
                val ctx = getTaskContext(task)
                if (ctx != null && isForceUnlockedUnresizeable(topActivity)) {
                    runCatching {
                        val isHang = isActivityInHangState(ctx, topActivity)
                        val isTaskLandscape = rect.width() > rect.height()
                        val origScale = if (isHang) {
                            getDefaultHangScale(ctx)
                        } else {
                            getWrGlobalScaleForTask(ctx, task)
                        }
                        val (newRect, newScale) = computeNativeBoundsAndScale(
                            context = ctx,
                            isTaskLandscape = isTaskLandscape,
                            origBounds = rect,
                            origScale = origScale,
                            isHang = isHang,
                            useScaledCaption = context.isFeatureEnabled(Feature.FREEFORM_CAPTION),
                        )
                        rect.set(newRect)
                        if (!isHang) {
                            taskSetCurWrGlobalScaleMethod?.invoke(task, newScale)
                        }
                        logNativeAspectOnce(context, topActivity, rect, newScale, if (isHang) "toggle-hang" else "toggle")
                    }.onFailure { tr ->
                        context.logW("failed to adjust bounds in setFreeformWindowingMode_WindowReply", tr)
                    }
                }
                chain.proceed()
            },
        )

        // 2. Direct freeform launch (normal & hang)
        val getDefaultWindowParamArMethod = modifierClass.getDeclaredMethod(
            "getDefaultWindowParam",
            Context::class.java,
            activityRecordClass,
        )
        context.hookMethod(
            executable = getDefaultWindowParamArMethod,
            localId = "wm_wr_default_param_ar",
            hooker = XposedInterface.Hooker { chain ->
                if (!context.isFeatureEnabled(Feature.FREEFORM_COMPAT)) {
                    return@Hooker chain.proceed()
                }
                val activityRecord = chain.getArg(1)
                if (!isForceUnlockedUnresizeable(activityRecord)) {
                    return@Hooker chain.proceed()
                }
                withNativeAspectContext { chain.proceed() }
            },
        )

        val getDefaultWindowParamHangArMethod = runCatching {
            modifierClass.getDeclaredMethod(
                "getDefaultWindowParamForHang",
                Context::class.java,
                activityRecordClass,
                displayContentClass,
            )
        }.getOrNull()
        if (getDefaultWindowParamHangArMethod != null) {
            context.hookMethod(
                executable = getDefaultWindowParamHangArMethod,
                localId = "wm_wr_default_param_hang_ar",
                hooker = XposedInterface.Hooker { chain ->
                    if (!context.isFeatureEnabled(Feature.FREEFORM_COMPAT)) {
                        return@Hooker chain.proceed()
                    }
                    val activityRecord = chain.getArg(1)
                    if (!isForceUnlockedUnresizeable(activityRecord)) {
                        return@Hooker chain.proceed()
                    }
                    withNativeAspectContext { chain.proceed() }
                },
            )
        }

        val getDefaultWrGlobalScaleArMethod = modifierClass.getDeclaredMethod(
            "getDefaultWrGlobalScale",
            Context::class.java,
            activityRecordClass,
        )
        context.hookMethod(
            executable = getDefaultWrGlobalScaleArMethod,
            localId = "wm_wr_default_scale_ar",
            hooker = XposedInterface.Hooker { chain ->
                if (!context.isFeatureEnabled(Feature.FREEFORM_COMPAT)) {
                    return@Hooker chain.proceed()
                }
                val activityRecord = chain.getArg(1)
                if (!isForceUnlockedUnresizeable(activityRecord)) {
                    return@Hooker chain.proceed()
                }
                withNativeAspectContext { chain.proceed() }
            },
        )

        // 3. Display rotation while freeform is visible (normal & hang)
        val resizeForWrMethod = taskMifavorClass.getDeclaredMethod(
            "resizeForWR",
            taskClass,
            displayContentClass,
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
            Context::class.java,
            Rect::class.java,
            Boolean::class.javaPrimitiveType,
            Boolean::class.javaPrimitiveType,
        )
        context.hookMethod(
            executable = resizeForWrMethod,
            localId = "wm_wr_resize_for_rotation",
            hooker = XposedInterface.Hooker { chain ->
                if (!context.isFeatureEnabled(Feature.FREEFORM_COMPAT)) {
                    return@Hooker chain.proceed()
                }
                val task = chain.getArg(0)
                val topActivity = getTopActivity(task)
                if (!isForceUnlockedUnresizeable(topActivity)) {
                    return@Hooker chain.proceed()
                }
                val result = withNativeAspectContext { chain.proceed() }
                val newBounds = runCatching { taskGetBoundsMethod?.invoke(task) as? Rect }.getOrNull()
                val ctx = chain.getArg(5) as? Context
                if (newBounds != null && ctx != null) {
                    val scale = getWrGlobalScaleForTask(ctx, task!!)
                    logNativeAspectOnce(context, topActivity, newBounds, scale, "rotation")
                }
                result
            },
        )

        // 4. Enter/exit hang, orientation switch, and icon restore while in freeform
        val performHangMethod = runCatching {
            modifierClass.getDeclaredMethod(
                "performHangForWr",
                displayContentClass,
                Rect::class.java,
                activityRecordClass,
                wmsClass,
                Int::class.javaPrimitiveType,
                Boolean::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
            )
        }.getOrNull()
        if (performHangMethod != null) {
            context.hookMethod(
                executable = performHangMethod,
                localId = "wm_wr_enter_hang",
                hooker = XposedInterface.Hooker { chain ->
                    if (!context.isFeatureEnabled(Feature.FREEFORM_COMPAT)) {
                        return@Hooker chain.proceed()
                    }
                    val activityRecord = chain.getArg(2)
                    if (!isForceUnlockedUnresizeable(activityRecord)) {
                        return@Hooker chain.proceed()
                    }
                    withNativeAspectContext { chain.proceed() }
                },
            )
        }

        val performHangInDragMethod = runCatching {
            modifierClass.getDeclaredMethod(
                "performHangWhenInHangStateForWr",
                displayContentClass,
                Rect::class.java,
                activityRecordClass,
                wmsClass,
                Int::class.javaPrimitiveType,
            )
        }.getOrNull()
        if (performHangInDragMethod != null) {
            context.hookMethod(
                executable = performHangInDragMethod,
                localId = "wm_wr_enter_hang_in_drag",
                hooker = XposedInterface.Hooker { chain ->
                    if (!context.isFeatureEnabled(Feature.FREEFORM_COMPAT)) {
                        return@Hooker chain.proceed()
                    }
                    val activityRecord = chain.getArg(2)
                    if (!isForceUnlockedUnresizeable(activityRecord)) {
                        return@Hooker chain.proceed()
                    }
                    withNativeAspectContext { chain.proceed() }
                },
            )
        }

        val performExitHangMethod = runCatching {
            modifierClass.getDeclaredMethod(
                "performExitHangForWr",
                Context::class.java,
                activityRecordClass,
                wmsClass,
                Int::class.javaPrimitiveType,
            )
        }.getOrNull()
        if (performExitHangMethod != null) {
            context.hookMethod(
                executable = performExitHangMethod,
                localId = "wm_wr_exit_hang",
                hooker = XposedInterface.Hooker { chain ->
                    if (!context.isFeatureEnabled(Feature.FREEFORM_COMPAT)) {
                        return@Hooker chain.proceed()
                    }
                    val activityRecord = chain.getArg(1)
                    if (!isForceUnlockedUnresizeable(activityRecord)) {
                        return@Hooker chain.proceed()
                    }
                    withNativeAspectContext { chain.proceed() }
                },
            )
        }

        val setRequestedOrientationWrMethod = runCatching {
            tdaMifavorClass.getDeclaredMethod(
                "setRequestedOrientationForWr",
                activityRecordClass,
                Int::class.javaPrimitiveType,
            )
        }.getOrNull()
        if (setRequestedOrientationWrMethod != null) {
            context.hookMethod(
                executable = setRequestedOrientationWrMethod,
                localId = "wm_wr_requested_orientation",
                hooker = XposedInterface.Hooker { chain ->
                    if (!context.isFeatureEnabled(Feature.FREEFORM_COMPAT)) {
                        return@Hooker chain.proceed()
                    }
                    val activityRecord = chain.getArg(0)
                    if (!isForceUnlockedUnresizeable(activityRecord)) {
                        return@Hooker chain.proceed()
                    }
                    withNativeAspectContext { chain.proceed() }
                },
            )
        }

        val restoreBeforeIconMethod = runCatching {
            taskClass.getDeclaredMethod("restoreScaleAndBoundBeforeIcon", Rect::class.java)
        }.getOrNull()
        if (restoreBeforeIconMethod != null) {
            context.hookMethod(
                executable = restoreBeforeIconMethod,
                localId = "wm_wr_restore_before_icon",
                hooker = XposedInterface.Hooker { chain ->
                    if (!context.isFeatureEnabled(Feature.FREEFORM_COMPAT)) {
                        return@Hooker chain.proceed()
                    }
                    val topActivity = getTopActivity(chain.thisObject)
                    if (!isForceUnlockedUnresizeable(topActivity)) {
                        return@Hooker chain.proceed()
                    }
                    withNativeAspectContext { chain.proceed() }
                },
            )
        }

        // 5. Leaf scale & bounds calculators (normal + hang, landscape + portrait)
        val getDefaultScaleBoolMethod = modifierGetDefaultWrGlobalScaleBoolMethod
            ?: modifierClass.getDeclaredMethod(
                "getDefaultWrGlobalScale",
                Context::class.java,
                Boolean::class.javaPrimitiveType,
            )
        context.hookMethod(
            executable = getDefaultScaleBoolMethod,
            localId = "wm_wr_default_scale_bool",
            hooker = XposedInterface.Hooker { chain ->
                val original = (chain.proceed() as? Float) ?: return@Hooker 1.0f
                if (!context.isFeatureEnabled(Feature.FREEFORM_COMPAT) || inNativeAspectContext.get() != true) {
                    return@Hooker original
                }
                val ctx = chain.getArg(0) as? Context ?: return@Hooker original
                val isLand = (chain.getArg(1) as? Boolean) ?: false
                computeNativeScale(
                    context = ctx,
                    isTaskLandscape = isLand,
                    origScale = original,
                    useScaledCaption = context.isFeatureEnabled(Feature.FREEFORM_CAPTION),
                )
            },
        )

        hookLeafParamRect(
            context = context,
            method = modifierClass.getDeclaredMethod(
                "getDefaultWindowParamForLandscape",
                Context::class.java,
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
            ),
            localId = "wm_wr_default_param_land",
            slotArgIndex = 1,
            isTaskLandscape = true,
            isHang = false,
        )
        hookLeafParamRect(
            context = context,
            method = modifierClass.getDeclaredMethod(
                "getDefaultWindowParamForPorirait",
                Context::class.java,
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
            ),
            localId = "wm_wr_default_param_port",
            slotArgIndex = 1,
            isTaskLandscape = false,
            isHang = false,
        )
        hookLeafParamRect(
            context = context,
            method = modifierClass.getDeclaredMethod(
                "getDefaultWindowParamForLandscapeForHang",
                Context::class.java,
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
            ),
            localId = "wm_wr_default_param_land_hang_3",
            slotArgIndex = 2,
            isTaskLandscape = true,
            isHang = true,
        )
        hookLeafParamRect(
            context = context,
            method = modifierClass.getDeclaredMethod(
                "getDefaultWindowParamForLandscapeForHang",
                Context::class.java,
                Int::class.javaPrimitiveType,
                displayContentClass,
                Int::class.javaPrimitiveType,
            ),
            localId = "wm_wr_default_param_land_hang_4",
            slotArgIndex = 3,
            isTaskLandscape = true,
            isHang = true,
        )
        hookLeafParamRect(
            context = context,
            method = modifierClass.getDeclaredMethod(
                "getDefaultWindowParamForPoriraitForHang",
                Context::class.java,
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
            ),
            localId = "wm_wr_default_param_port_hang_3",
            slotArgIndex = 2,
            isTaskLandscape = false,
            isHang = true,
        )
        hookLeafParamRect(
            context = context,
            method = modifierClass.getDeclaredMethod(
                "getDefaultWindowParamForPoriraitForHang",
                Context::class.java,
                Int::class.javaPrimitiveType,
                displayContentClass,
                Int::class.javaPrimitiveType,
            ),
            localId = "wm_wr_default_param_port_hang_4",
            slotArgIndex = 3,
            isTaskLandscape = false,
            isHang = true,
        )

        // 6. Drag-resize min/max scale limits for force-unlocked unresizeable apps
        val geMaxScaleArMethod = modifierClass.getDeclaredMethod(
            "geMaxScaleWr",
            Context::class.java,
            activityRecordClass,
        )
        context.hookMethod(
            executable = geMaxScaleArMethod,
            localId = "wm_wr_max_scale_ar",
            hooker = XposedInterface.Hooker { chain ->
                val originalMax = (chain.proceed() as? Float) ?: return@Hooker 0.9f
                if (!context.isFeatureEnabled(Feature.FREEFORM_COMPAT)) {
                    return@Hooker originalMax
                }
                val ctx = chain.getArg(0) as? Context ?: return@Hooker originalMax
                val activityRecord = chain.getArg(1) ?: return@Hooker originalMax
                if (!isForceUnlockedUnresizeable(activityRecord) || isActivityInHangState(ctx, activityRecord)) {
                    return@Hooker originalMax
                }
                val isLand = isActivityLandscapeInWr(activityRecord)
                computeAdjustedMaxScale(
                    context = ctx,
                    isTaskLandscape = isLand,
                    origMaxScale = originalMax,
                    useScaledCaption = context.isFeatureEnabled(Feature.FREEFORM_CAPTION),
                )
            },
        )

        val geMinScaleArMethod = modifierClass.getDeclaredMethod(
            "geMinScaleWr",
            Context::class.java,
            activityRecordClass,
        )
        context.hookMethod(
            executable = geMinScaleArMethod,
            localId = "wm_wr_min_scale_ar",
            hooker = XposedInterface.Hooker { chain ->
                val originalMin = (chain.proceed() as? Float) ?: return@Hooker 0.3f
                if (!context.isFeatureEnabled(Feature.FREEFORM_COMPAT)) {
                    return@Hooker originalMin
                }
                val ctx = chain.getArg(0) as? Context ?: return@Hooker originalMin
                val activityRecord = chain.getArg(1) ?: return@Hooker originalMin
                if (!isForceUnlockedUnresizeable(activityRecord) || isActivityInHangState(ctx, activityRecord)) {
                    return@Hooker originalMin
                }
                val isLand = isActivityLandscapeInWr(activityRecord)
                computeAdjustedMinScale(
                    context = ctx,
                    isTaskLandscape = isLand,
                    origMinScale = originalMin,
                    useScaledCaption = context.isFeatureEnabled(Feature.FREEFORM_CAPTION),
                )
            },
        )
    }

    private fun hookLeafParamRect(
        context: SystemServerHookContext,
        method: Method,
        localId: String,
        slotArgIndex: Int,
        isTaskLandscape: Boolean,
        isHang: Boolean,
    ) {
        context.hookMethod(
            executable = method,
            localId = localId,
            hooker = XposedInterface.Hooker { chain ->
                val result = chain.proceed() as? Rect ?: return@Hooker Rect()
                val slotIndex = (chain.getArg(slotArgIndex) as? Int) ?: 0
                if (!context.isFeatureEnabled(Feature.FREEFORM_COMPAT) ||
                    slotIndex == 0 ||
                    inNativeAspectContext.get() != true ||
                    result.isEmpty
                ) {
                    return@Hooker result
                }
                val ctx = chain.getArg(0) as? Context ?: return@Hooker result
                val usedScale = if (isHang) {
                    getDefaultHangScale(ctx)
                } else {
                    getDefaultScaleDirect(ctx, isTaskLandscape)
                }
                computeNativeBoundsFromScaledRect(
                    context = ctx,
                    isTaskLandscape = isTaskLandscape,
                    origBounds = result,
                    usedScale = usedScale,
                    isHang = isHang,
                    useScaledCaption = context.isFeatureEnabled(Feature.FREEFORM_CAPTION),
                )
            },
        )
    }

    private inline fun <T> withNativeAspectContext(block: () -> T): T {
        val prev = inNativeAspectContext.get() == true
        if (prev) {
            return block()
        }
        inNativeAspectContext.set(true)
        return try {
            block()
        } finally {
            inNativeAspectContext.remove()
        }
    }

    private fun isOriginalForceSupport(packageName: String): Boolean {
        originalForceSupportCache[packageName]?.let { return it }
        val invoker = isForceSupportOriginInvoker ?: return false
        val result = runCatching {
            (invoker.invoke(null, packageName) as? Boolean) ?: false
        }.getOrDefault(false)
        originalForceSupportCache[packageName] = result
        return result
    }

    private fun isForceUnlockedUnresizeable(activityRecord: Any?): Boolean {
        if (activityRecord == null) return false
        val info = runCatching { activityRecordInfoField?.get(activityRecord) as? ActivityInfo }
            .getOrNull() ?: return false
        val resizeMode = runCatching { activityInfoResizeModeField?.getInt(info) }
            .getOrNull() ?: return false
        if (resizeMode != RESIZE_MODE_UNRESIZEABLE) {
            return false
        }
        val packageName = info.packageName
        if (packageName.isNullOrBlank() || packageName in EXCLUDED_PACKAGES) {
            return false
        }
        return !isOriginalForceSupport(packageName)
    }

    private fun getTopActivity(task: Any?): Any? {
        if (task == null) return null
        val topRunning = runCatching { taskTopRunningMethod?.invoke(task) }.getOrNull()
        if (topRunning != null) return topRunning
        return runCatching { taskTopNonFinishingMethod?.invoke(task) }.getOrNull()
    }

    private fun getTaskContext(task: Any?): Context? {
        if (task == null) return null
        val atm = runCatching { taskAtmServiceField?.get(task) }.getOrNull() ?: return null
        return runCatching { atmContextField?.get(atm) as? Context }.getOrNull()
    }

    private fun getCaptionHeightPx(): Int {
        return runCatching {
            (modifierGetCaptionHeightMethod?.invoke(null) as? Int) ?: DEFAULT_CAPTION_HEIGHT_PX
        }.getOrDefault(DEFAULT_CAPTION_HEIGHT_PX)
    }

    private fun isActivityInHangState(context: Context, activityRecord: Any?): Boolean {
        if (activityRecord == null) return false
        return runCatching {
            (modifierIsHangActivityMethod?.invoke(null, context, activityRecord) as? Boolean) ?: false
        }.getOrDefault(false)
    }

    private fun getWrGlobalScaleForTask(context: Context, task: Any): Float {
        return runCatching {
            (modifierGetWrGlobalScaleTaskMethod?.invoke(null, context, task) as? Float) ?: 0.5f
        }.getOrDefault(0.5f)
    }

    private fun getDefaultScaleDirect(context: Context, isLand: Boolean): Float {
        return runCatching {
            (modifierGetDefaultWrGlobalScaleBoolMethod?.invoke(null, context, isLand) as? Float) ?: 0.5f
        }.getOrDefault(0.5f)
    }

    private fun getDefaultHangScale(context: Context): Float {
        return runCatching {
            (modifierGetDefaultHangScaleMethod?.invoke(null, context) as? Float) ?: DEFAULT_HANG_SCALE
        }.getOrDefault(DEFAULT_HANG_SCALE)
    }

    private fun isActivityLandscapeInWr(activityRecord: Any): Boolean {
        val rootTask = runCatching { activityGetRootTaskMethod?.invoke(activityRecord) }.getOrNull()
        val bounds = runCatching {
            if (rootTask != null) taskGetBoundsMethod?.invoke(rootTask) as? Rect else null
        }.getOrNull()
        if (bounds != null && !bounds.isEmpty) {
            return bounds.width() > bounds.height()
        }
        return runCatching {
            (tdaIsRequestLandscapeActivityMethod?.invoke(null, activityRecord) as? Boolean) ?: false
        }.getOrDefault(false)
    }

    private fun computeNativeDimensions(
        context: Context,
        isTaskLandscape: Boolean,
        useScaledCaption: Boolean,
    ): NativeDimensions {
        val dm = context.resources.displayMetrics
        val screenW = dm.widthPixels.coerceAtLeast(1)
        val screenH = dm.heightPixels.coerceAtLeast(1)
        val shortSide = minOf(screenW, screenH)
        val longSide = maxOf(screenW, screenH)
        val baseCaptionH = getCaptionHeightPx()
        return if (isTaskLandscape) {
            val defaultW = (shortSide / ZTE_LAND_RATIO).toInt().coerceAtLeast(1)
            val targetW = longSide
            val captionH = if (useScaledCaption && targetW > defaultW) {
                val fullRatio = targetW.toFloat() / defaultW.toFloat()
                val captionScale = (1.0f + (fullRatio - 1.0f) * CAPTION_SCALE_WEIGHT)
                    .coerceIn(1.0f, MAX_CAPTION_SCALE_FACTOR)
                (baseCaptionH * captionScale).roundToInt()
            } else {
                baseCaptionH
            }
            val targetH = shortSide + captionH
            NativeDimensions(
                screenW = screenW,
                screenH = screenH,
                defaultPrimary = defaultW,
                targetW = targetW,
                targetH = targetH,
                targetPrimary = targetW,
            )
        } else {
            val defaultH = ((shortSide / ZTE_PORT_RATIO).toInt() + baseCaptionH).coerceAtLeast(1)
            val targetW = shortSide
            val targetH = longSide + baseCaptionH
            NativeDimensions(
                screenW = screenW,
                screenH = screenH,
                defaultPrimary = defaultH,
                targetW = targetW,
                targetH = targetH,
                targetPrimary = targetH,
            )
        }
    }

    private fun computeNativeScale(
        context: Context,
        isTaskLandscape: Boolean,
        origScale: Float,
        useScaledCaption: Boolean,
    ): Float {
        val dims = computeNativeDimensions(context, isTaskLandscape, useScaledCaption)
        val ratio = dims.defaultPrimary.toFloat() / dims.targetPrimary.toFloat()
        val maxFitW = (dims.screenW * MAX_DEFAULT_WIDTH_FRACTION) / dims.targetW.toFloat()
        val maxFitH = (dims.screenH * MAX_DEFAULT_HEIGHT_FRACTION) / dims.targetH.toFloat()
        return minOf(origScale * ratio, maxFitW, maxFitH).coerceAtLeast(MIN_WR_SCALE)
    }

    private fun computeAdjustedMaxScale(
        context: Context,
        isTaskLandscape: Boolean,
        origMaxScale: Float,
        useScaledCaption: Boolean,
    ): Float {
        val dims = computeNativeDimensions(context, isTaskLandscape, useScaledCaption)
        val maxFitW = (dims.screenW * MAX_RESIZE_WIDTH_FRACTION) / dims.targetW.toFloat()
        val maxFitH = (dims.screenH * MAX_RESIZE_HEIGHT_FRACTION) / dims.targetH.toFloat()
        return minOf(origMaxScale, maxFitW, maxFitH).coerceAtLeast(MIN_WR_SCALE)
    }

    private fun computeAdjustedMinScale(
        context: Context,
        isTaskLandscape: Boolean,
        origMinScale: Float,
        useScaledCaption: Boolean,
    ): Float {
        val dims = computeNativeDimensions(context, isTaskLandscape, useScaledCaption)
        val ratio = dims.defaultPrimary.toFloat() / dims.targetPrimary.toFloat()
        return (origMinScale * ratio).coerceAtLeast(MIN_WR_SCALE)
    }

    private fun computeNativeBoundsAndScale(
        context: Context,
        isTaskLandscape: Boolean,
        origBounds: Rect,
        origScale: Float,
        isHang: Boolean,
        useScaledCaption: Boolean,
    ): Pair<Rect, Float> {
        val dims = computeNativeDimensions(context, isTaskLandscape, useScaledCaption)
        val newScale = if (isHang) origScale else computeNativeScale(context, isTaskLandscape, origScale, useScaledCaption)
        val origVisualW = origBounds.width() * origScale
        val origVisualH = origBounds.height() * origScale
        val newVisualW = dims.targetW * newScale
        val newVisualH = dims.targetH * newScale
        val maxLeft = (dims.screenW - newVisualW).roundToInt().coerceAtLeast(0)
        val maxTop = (dims.screenH - newVisualH).roundToInt().coerceAtLeast(0)
        val newLeft = if (isHang) {
            val origRightEdge = origBounds.left + origVisualW
            val rightSpace = dims.screenW - origRightEdge
            if (origBounds.left > rightSpace) {
                val rightMargin = rightSpace.roundToInt().coerceAtLeast(0)
                (dims.screenW - rightMargin - newVisualW).roundToInt().coerceIn(0, maxLeft)
            } else {
                origBounds.left.coerceIn(0, maxLeft)
            }
        } else {
            val centerX = origBounds.left + origVisualW / 2f
            (centerX - newVisualW / 2f).roundToInt().coerceIn(0, maxLeft)
        }
        val newTop = if (isHang) {
            origBounds.top.coerceIn(0, maxTop)
        } else {
            val centerY = origBounds.top + origVisualH / 2f
            (centerY - newVisualH / 2f).roundToInt().coerceIn(0, maxTop)
        }
        return Rect(newLeft, newTop, newLeft + dims.targetW, newTop + dims.targetH) to newScale
    }

    private fun computeNativeBoundsFromScaledRect(
        context: Context,
        isTaskLandscape: Boolean,
        origBounds: Rect,
        usedScale: Float,
        isHang: Boolean,
        useScaledCaption: Boolean,
    ): Rect {
        val dims = computeNativeDimensions(context, isTaskLandscape, useScaledCaption)
        val origVisualW = origBounds.width() * usedScale
        val origVisualH = origBounds.height() * usedScale
        val newVisualW = dims.targetW * usedScale
        val newVisualH = dims.targetH * usedScale
        val maxLeft = (dims.screenW - newVisualW).roundToInt().coerceAtLeast(0)
        val maxTop = (dims.screenH - newVisualH).roundToInt().coerceAtLeast(0)
        val newLeft = if (isHang) {
            val origRightEdge = origBounds.left + origVisualW
            val rightSpace = dims.screenW - origRightEdge
            if (origBounds.left > rightSpace) {
                val rightMargin = rightSpace.roundToInt().coerceAtLeast(0)
                (dims.screenW - rightMargin - newVisualW).roundToInt().coerceIn(0, maxLeft)
            } else {
                origBounds.left.coerceIn(0, maxLeft)
            }
        } else {
            val centerX = origBounds.left + origVisualW / 2f
            (centerX - newVisualW / 2f).roundToInt().coerceIn(0, maxLeft)
        }
        val newTop = if (isHang) {
            origBounds.top.coerceIn(0, maxTop)
        } else {
            val centerY = origBounds.top + origVisualH / 2f
            (centerY - newVisualH / 2f).roundToInt().coerceIn(0, maxTop)
        }
        return Rect(newLeft, newTop, newLeft + dims.targetW, newTop + dims.targetH)
    }

    private fun logNativeAspectOnce(
        context: SystemServerHookContext,
        activityRecord: Any?,
        rect: Rect,
        scale: Float,
        source: String,
    ) {
        val pkg = runCatching {
            (activityRecordInfoField?.get(activityRecord) as? ActivityInfo)?.packageName
        }.getOrNull() ?: return
        if (loggedNativeAspectEvents.add("$pkg:$source:${rect.width()}x${rect.height()}")) {
            context.logI(
                "applied native fullscreen aspect ($source) for $pkg: " +
                    "bounds=${rect.width()}x${rect.height()} at (${rect.left},${rect.top}) scale=$scale",
            )
        }
    }

    private fun deoptimizeCallers(
        context: SystemServerHookContext,
        tdaMifavorClass: Class<*>,
        taskMifavorClass: Class<*>,
        taskClass: Class<*>,
        activityRecordClass: Class<*>,
        modifierClass: Class<*>,
        displayContentClass: Class<*>,
        wmsClass: Class<*>,
    ) {
        runCatching {
            deoptimizeQuietly(
                context,
                tdaMifavorClass,
                "isSupportWindowReplyStateForTask",
                taskClass,
                Context::class.java,
            )
            deoptimizeQuietly(
                context,
                tdaMifavorClass,
                "isSupportWindowReplyState",
                activityRecordClass,
                Context::class.java,
            )
            deoptimizeQuietly(
                context,
                tdaMifavorClass,
                "checkTaskSupportForCompWr",
                Context::class.java,
                ComponentName::class.java,
            )
            deoptimizeQuietly(
                context,
                activityRecordClass,
                "isResizeable",
                Boolean::class.javaPrimitiveType!!,
            )
            deoptimizeQuietly(
                context,
                taskClass,
                "isResizeable",
                Boolean::class.javaPrimitiveType!!,
                Boolean::class.javaPrimitiveType!!,
            )
            deoptimizeQuietly(
                context,
                taskClass,
                "onConfigurationChanged",
                Configuration::class.java,
            )
            deoptimizeQuietly(
                context,
                taskMifavorClass,
                "resizeForWR",
                taskClass,
                displayContentClass,
                Int::class.javaPrimitiveType!!,
                Int::class.javaPrimitiveType!!,
                Int::class.javaPrimitiveType!!,
                Context::class.java,
                Rect::class.java,
                Boolean::class.javaPrimitiveType!!,
                Boolean::class.javaPrimitiveType!!,
            )
            deoptimizeQuietly(
                context,
                modifierClass,
                "performHangForWr",
                displayContentClass,
                Rect::class.java,
                activityRecordClass,
                wmsClass,
            )
            deoptimizeQuietly(
                context,
                modifierClass,
                "performHangForWr",
                displayContentClass,
                Rect::class.java,
                activityRecordClass,
                wmsClass,
                Int::class.javaPrimitiveType!!,
                Boolean::class.javaPrimitiveType!!,
            )
            deoptimizeQuietly(
                context,
                taskClass,
                "changeToHangInDragAnim",
                activityRecordClass,
            )
            deoptimizeQuietly(
                context,
                modifierClass,
                "performExitHangForWr",
                Context::class.java,
                activityRecordClass,
                wmsClass,
                Int::class.javaPrimitiveType!!,
            )
            deoptimizeQuietly(
                context,
                modifierClass,
                "getDefaultWindowParam",
                Context::class.java,
                Boolean::class.javaPrimitiveType!!,
            )
            deoptimizeQuietly(
                context,
                modifierClass,
                "getDefaultWindowParam",
                Context::class.java,
                Boolean::class.javaPrimitiveType!!,
                Int::class.javaPrimitiveType!!,
            )
            deoptimizeQuietly(
                context,
                modifierClass,
                "getDefaultWindowParamForLandscape",
                Context::class.java,
            )
            deoptimizeQuietly(
                context,
                modifierClass,
                "getDefaultWindowParamForLandscape",
                Context::class.java,
                Int::class.javaPrimitiveType!!,
            )
            deoptimizeQuietly(
                context,
                modifierClass,
                "getDefaultWindowParamForPorirait",
                Context::class.java,
            )
            deoptimizeQuietly(
                context,
                modifierClass,
                "getDefaultWindowParamForPorirait",
                Context::class.java,
                Int::class.javaPrimitiveType!!,
            )
            deoptimizeQuietly(
                context,
                modifierClass,
                "getDefaultWindowParamForLandscapeForTargetWindowReplyDefaultMulti",
                Context::class.java,
                Int::class.javaPrimitiveType!!,
            )
            deoptimizeQuietly(
                context,
                modifierClass,
                "getDefaultWindowParamForPoriraitForTargetWindowReplyDefaultMulti",
                Context::class.java,
                Int::class.javaPrimitiveType!!,
            )
            deoptimizeQuietly(
                context,
                modifierClass,
                "getDefaultWindowParamForHang",
                Context::class.java,
                Boolean::class.javaPrimitiveType!!,
            )
            deoptimizeQuietly(
                context,
                modifierClass,
                "getDefaultWindowParamForHang",
                Context::class.java,
                Boolean::class.javaPrimitiveType!!,
                Int::class.javaPrimitiveType!!,
            )
            deoptimizeQuietly(
                context,
                modifierClass,
                "getDefaultWindowParamForHang",
                Context::class.java,
                Boolean::class.javaPrimitiveType!!,
                Int::class.javaPrimitiveType!!,
                displayContentClass,
                Int::class.javaPrimitiveType!!,
            )
            deoptimizeQuietly(
                context,
                modifierClass,
                "getDefaultWindowParamForLandscapeForHang",
                Context::class.java,
                Int::class.javaPrimitiveType!!,
            )
            deoptimizeQuietly(
                context,
                modifierClass,
                "getDefaultWindowParamForLandscapeForHang",
                Context::class.java,
                Int::class.javaPrimitiveType!!,
                displayContentClass,
            )
            deoptimizeQuietly(
                context,
                modifierClass,
                "getDefaultWindowParamForPoriraitForHang",
                Context::class.java,
                Int::class.javaPrimitiveType!!,
            )
            deoptimizeQuietly(
                context,
                modifierClass,
                "getDefaultWindowParamForPoriraitForHang",
                Context::class.java,
                Int::class.javaPrimitiveType!!,
                displayContentClass,
            )
            deoptimizeQuietly(
                context,
                modifierClass,
                "getDefaultWindowParamForLandspaceForHangForTargetWindowReplyDefaultMulti",
                Context::class.java,
                Int::class.javaPrimitiveType!!,
            )
            deoptimizeQuietly(
                context,
                modifierClass,
                "getDefaultWindowParamForLandspaceForHangForTargetWindowReplyDefaultMulti",
                Context::class.java,
                Int::class.javaPrimitiveType!!,
                displayContentClass,
            )
            deoptimizeQuietly(
                context,
                modifierClass,
                "getDefaultWindowParamForPoriraitForHangForTargetWindowReplyDefaultMulti",
                Context::class.java,
                Int::class.javaPrimitiveType!!,
            )
            deoptimizeQuietly(
                context,
                modifierClass,
                "getDefaultWindowParamForPoriraitForHangForTargetWindowReplyDefaultMulti",
                Context::class.java,
                Int::class.javaPrimitiveType!!,
                displayContentClass,
            )
        }.onFailure { tr ->
            context.logW("failed while deoptimizing WindowReply callers", tr)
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

    private data class NativeDimensions(
        val screenW: Int,
        val screenH: Int,
        val defaultPrimary: Int,
        val targetW: Int,
        val targetH: Int,
        val targetPrimary: Int,
    )

    private companion object {
        const val RESIZE_MODE_UNRESIZEABLE = 0
        const val DEFAULT_CAPTION_HEIGHT_PX = 124
        const val DEFAULT_HANG_SCALE = 0.25f
        const val ZTE_LAND_RATIO = 0.59f
        const val ZTE_PORT_RATIO = 0.69f
        const val CAPTION_SCALE_WEIGHT = 0.5f
        const val MAX_CAPTION_SCALE_FACTOR = 1.5f
        const val MIN_WR_SCALE = 0.22f
        const val MAX_DEFAULT_WIDTH_FRACTION = 0.92f
        const val MAX_DEFAULT_HEIGHT_FRACTION = 0.85f
        const val MAX_RESIZE_WIDTH_FRACTION = 0.95f
        const val MAX_RESIZE_HEIGHT_FRACTION = 0.88f

        val EXCLUDED_PACKAGES = setOf(
            "android",
            "com.android.systemui",
            "com.zte.mifavor.launcher",
            "com.android.launcher3",
            "com.zte.floatassist",
            "com.zte.mfvkeyguard",
            "com.android.inputmethod.latin",
            "com.google.android.inputmethod.latin",
            "com.sohu.inputmethod.sogou",
            "com.baidu.input",
            "com.iflytek.inputmethod",
            "com.tencent.wetype",
        )
    }
}
