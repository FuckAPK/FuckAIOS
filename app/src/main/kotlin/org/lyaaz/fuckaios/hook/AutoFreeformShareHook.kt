package org.lyaaz.fuckaios.hook

import android.annotation.SuppressLint
import android.app.ActivityManager
import android.app.ActivityOptions
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Rect
import android.os.SystemClock
import android.view.Display
import android.view.SurfaceControl
import android.view.WindowInsets
import android.view.WindowManager
import io.github.libxposed.api.XposedInterface
import org.lyaaz.fuckaios.config.Feature
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.concurrent.ConcurrentHashMap
import java.util.function.Predicate

/**
 * Automatically launches share target activities (`ACTION_SEND` / `ACTION_SEND_MULTIPLE`)
 * in Nubia's native WindowReply (freeform) mode when sharing over a non-launcher app
 * (or restricted to immersive fullscreen apps when `AUTO_FREEFORM_SHARE_IMMERSIVE_ONLY` is enabled).
 *
 * Also:
 * 1. Attaches a solid `ColorLayer` backdrop at `layer = -1` inside each share-promoted freeform
 *    `Task.mSurfaceControl`, matching the caption bar's background color so translucent share
 *    overlays/loading sheets render as a cohesive rounded card instead of leaving a transparent
 *    gap beneath the title bar.
 * 2. Preserves the share window's exact bounds and scale when a share task hands off to another
 *    task of the same package (or performs a short-lived cross-package trampoline handoff),
 *    preventing Nubia's +40dp multi-window cascade offset.
 */
class AutoFreeformShareHook : SystemServerHook {

    override val name: String = "AutoFreeformShare"

    private data class ShareTaskRecord(
        val packageName: String,
        val createdAtMs: Long,
    )

    private data class InheritedGeometry(
        val bounds: Rect,
        val scale: Float,
        val isCrossPackageTrampoline: Boolean,
    )

    private class ShareBackdrop(
        val parentSurface: SurfaceControl,
        val surfaceControl: SurfaceControl,
    ) {
        var lastWidth: Int = -1
        var lastHeight: Int = -1
        var lastColor: Int = 0
        var visible: Boolean = false

        fun destroy(tx: SurfaceControl.Transaction?) {
            runCatching {
                if (surfaceControl.isValid) {
                    if (tx != null) {
                        tx.reparent(surfaceControl, null)
                    } else {
                        SurfaceControl.Transaction().use { immediate ->
                            immediate.reparent(surfaceControl, null)
                            immediate.apply()
                        }
                    }
                }
            }
            runCatching { surfaceControl.release() }
        }
    }

    private val shareFreeformTasks = ConcurrentHashMap<Int, ShareTaskRecord>()
    private val shareBackdrops = ConcurrentHashMap<Int, ShareBackdrop>()
    private val inheritedGeometry = ThreadLocal<InheritedGeometry?>()

    private var mfvWindowReplyEnabled: Boolean = true

    private var starterServiceField: Field? = null
    private var starterRootWindowContainerField: Field? = null
    private var atmContextField: Field? = null
    private var atmIsReachWrMaxSizeMethod: Method? = null
    private var rwcGetDefaultTdaMethod: Method? = null
    private var tdaForAllActivitiesMethod: Method? = null

    private var arIntentField: Field? = null
    private var arPackageNameField: Field? = null
    private var arShortComponentNameField: Field? = null
    private var arFinishingField: Field? = null
    private var arGetRootTaskMethod: Method? = null
    private var arGetWindowingModeMethod: Method? = null
    private var arIsHomeOrRecentsMethod: Method? = null
    private var arIsStandardMethod: Method? = null
    private var arIsResolverOrDelegateMethod: Method? = null
    private var arIsResolverOrChildMethod: Method? = null
    private var arOccludesParentMethod: Method? = null
    private var arFindMainWindowMethod: Method? = null

    private var wsIsRequestedVisibleMethod: Method? = null
    private var wsAttrsField: Field? = null

    private var taskIdField: Field? = null
    private var taskAtmServiceField: Field? = null
    private var taskSurfaceControlField: Field? = null
    private var taskGetRootTaskMethod: Method? = null
    private var taskGetWindowingModeMethod: Method? = null
    private var taskGetBoundsMethod: Method? = null
    private var taskGetTaskDescriptionMethod: Method? = null
    private var taskTopVisibleAppMainWindowMethod: Method? = null
    private var taskMakeSurfaceMethod: Method? = null
    private var taskGetSyncTransactionMethod: Method? = null
    private var taskGetPendingTransactionMethod: Method? = null

    private var taskDescGetStatusBarColorMethod: Method? = null
    private var taskDescGetBackgroundColorMethod: Method? = null

    private var scBuilderSetParentMethod: Method? = null
    private var scBuilderSetNameMethod: Method? = null
    private var scBuilderSetColorLayerMethod: Method? = null
    private var scBuilderSetCallsiteMethod: Method? = null
    private var scBuilderBuildMethod: Method? = null
    private var scTxSetColorMethod: Method? = null
    private var scTxSetCropRectMethod: Method? = null

    private var tdaMifavorIsWrIntentMethod: Method? = null
    private var tdaMifavorIsSupportWrMethod: Method? = null
    private var tdaMifavorAddWrIntentIdMethod: Method? = null
    private var tdaMifavorAddWrStartModeMethod: Method? = null
    private var tdaMifavorIsRequestLandscapeMethod: Method? = null

    private var modifierGetWrGlobalScaleTaskMethod: Method? = null

    private var optionsGetLaunchWindowingModeMethod: Method? = null
    private var optionsSetLaunchWindowingModeMethod: Method? = null

    @SuppressLint("BlockedPrivateApi")
    override fun hook(context: SystemServerHookContext) {
        val cl = context.classLoader
        val activityStarterClass = Class.forName("com.android.server.wm.ActivityStarter", false, cl)
        val activityRecordClass = Class.forName("com.android.server.wm.ActivityRecord", false, cl)
        val windowStateClass = Class.forName("com.android.server.wm.WindowState", false, cl)
        val windowContainerClass = Class.forName("com.android.server.wm.WindowContainer", false, cl)
        val taskClass = Class.forName("com.android.server.wm.Task", false, cl)
        val atmClass = Class.forName("com.android.server.wm.ActivityTaskManagerService", false, cl)
        val atmMifavorClass = Class.forName("com.android.server.wm.ActivityTaskManagerServiceMifavor", false, cl)
        val rwcClass = Class.forName("com.android.server.wm.RootWindowContainer", false, cl)
        val tdaClass = Class.forName("com.android.server.wm.TaskDisplayArea", false, cl)
        val tdaMifavorClass = Class.forName("com.android.server.wm.TaskDisplayAreaMifavor", false, cl)
        val modifierClass = Class.forName("com.android.server.wm.TaskLaunchParamsModifierMifavor", false, cl)

        cacheReflection(
            cl = cl,
            activityStarterClass = activityStarterClass,
            activityRecordClass = activityRecordClass,
            windowStateClass = windowStateClass,
            windowContainerClass = windowContainerClass,
            taskClass = taskClass,
            atmClass = atmClass,
            rwcClass = rwcClass,
            tdaClass = tdaClass,
            tdaMifavorClass = tdaMifavorClass,
            modifierClass = modifierClass,
        )

        val startActivityMethod = activityStarterClass.declaredMethods.firstOrNull { method ->
            method.name == "startActivityUncheckedZTE" &&
                method.parameterCount >= ARG_IN_TASK + 1 &&
                method.parameterTypes[ARG_ACTIVITY_RECORD] == activityRecordClass &&
                method.parameterTypes[ARG_SOURCE_RECORD] == activityRecordClass &&
                method.parameterTypes[ARG_OPTIONS] == ActivityOptions::class.java &&
                method.parameterTypes[ARG_IN_TASK] == taskClass
        } ?: throw NoSuchMethodException("ActivityStarter.startActivityUncheckedZTE not found")

        context.hookMethod(
            executable = startActivityMethod,
            localId = "wm_starter_auto_freeform_share",
            hooker = XposedInterface.Hooker { chain ->
                if (!context.isFeatureEnabled(Feature.AUTO_FREEFORM_SHARE) || !mfvWindowReplyEnabled) {
                    return@Hooker chain.proceed()
                }
                val targetRecord = chain.getArg(ARG_ACTIVITY_RECORD)
                val targetPackage = targetRecord?.let { arPackageNameField?.get(it) as? String }

                val handoffGeometry = runCatching {
                    resolveShareHandoff(context, chain)
                }.onFailure { tr ->
                    context.logW("failed evaluating share handoff", tr)
                }.getOrNull()

                if (handoffGeometry != null) {
                    val previous = inheritedGeometry.get()
                    inheritedGeometry.set(handoffGeometry)
                    val result = try {
                        chain.proceed()
                    } finally {
                        if (previous == null) {
                            inheritedGeometry.remove()
                        } else {
                            inheritedGeometry.set(previous)
                        }
                    }
                    if (handoffGeometry.isCrossPackageTrampoline &&
                        targetRecord != null &&
                        !targetPackage.isNullOrBlank()
                    ) {
                        runCatching {
                            recordShareTaskIfFreeform(context, targetRecord, targetPackage)
                        }.onFailure { tr ->
                            context.logW("failed recording cross-package share handoff task", tr)
                        }
                    }
                    return@Hooker result
                }

                val modifiedOptions = runCatching {
                    maybePromoteShareToFreeform(context, chain)
                }.onFailure { tr ->
                    context.logW("failed evaluating auto-freeform share launch", tr)
                }.getOrNull()

                if (modifiedOptions != null) {
                    val originalArgs = chain.args
                    val newArgs = Array<Any?>(originalArgs.size) { index ->
                        if (index == ARG_OPTIONS) modifiedOptions else originalArgs[index]
                    }
                    val result = chain.proceed(newArgs)
                    if (targetRecord != null && !targetPackage.isNullOrBlank()) {
                        runCatching {
                            recordShareTaskIfFreeform(context, targetRecord, targetPackage)
                        }.onFailure { tr ->
                            context.logW("failed recording share freeform task", tr)
                        }
                    }
                    return@Hooker result
                }
                chain.proceed()
            },
        )

        hookInheritedBoundsAndScale(context, modifierClass, activityRecordClass)
        hookShareBackdropLifecycle(context, taskClass)
        deoptimizeCallers(context, activityStarterClass, atmMifavorClass)
        context.logI("hooked ActivityStarter.startActivityUncheckedZTE for auto-freeform share")
    }

    override fun onUnload() {
        shareFreeformTasks.clear()
        val entries = shareBackdrops.values.toList()
        shareBackdrops.clear()
        if (entries.isNotEmpty()) {
            runCatching {
                SurfaceControl.Transaction().use { tx ->
                    for (entry in entries) {
                        entry.destroy(tx)
                    }
                    tx.apply()
                }
            }.onFailure {
                for (entry in entries) {
                    entry.destroy(null)
                }
            }
        }
        inheritedGeometry.remove()
    }

    @SuppressLint("BlockedPrivateApi")
    private fun cacheReflection(
        cl: ClassLoader,
        activityStarterClass: Class<*>,
        activityRecordClass: Class<*>,
        windowStateClass: Class<*>,
        windowContainerClass: Class<*>,
        taskClass: Class<*>,
        atmClass: Class<*>,
        rwcClass: Class<*>,
        tdaClass: Class<*>,
        tdaMifavorClass: Class<*>,
        modifierClass: Class<*>,
    ) {
        mfvWindowReplyEnabled = runCatching {
            val mfvUtilsClass = Class.forName("android.mifavor.MFVUtils", false, cl)
            mfvUtilsClass.getField("MFV_FEATURE_WINDOWREPLY").getBoolean(null)
        }.getOrDefault(true)

        starterServiceField = activityStarterClass.getDeclaredField("mService").apply { isAccessible = true }
        starterRootWindowContainerField = activityStarterClass.getDeclaredField("mRootWindowContainer").apply {
            isAccessible = true
        }
        atmContextField = atmClass.getField("mContext")
        atmIsReachWrMaxSizeMethod = atmClass.getMethod("isReachWrMaxSizeForMulti")
        rwcGetDefaultTdaMethod = rwcClass.getMethod("getDefaultTaskDisplayArea")
        tdaForAllActivitiesMethod = tdaClass.getMethod("forAllActivities", Predicate::class.java)

        arIntentField = activityRecordClass.getField("intent")
        arPackageNameField = activityRecordClass.getField("packageName")
        arShortComponentNameField = activityRecordClass.getField("shortComponentName")
        arFinishingField = activityRecordClass.getField("finishing")
        arGetRootTaskMethod = activityRecordClass.getMethod("getRootTask")
        arGetWindowingModeMethod = activityRecordClass.getMethod("getWindowingMode")
        arIsHomeOrRecentsMethod = activityRecordClass.getMethod("isActivityTypeHomeOrRecents")
        arIsStandardMethod = activityRecordClass.getMethod("isActivityTypeStandard")
        arIsResolverOrDelegateMethod = activityRecordClass.getMethod("isResolverOrDelegateActivity")
        arIsResolverOrChildMethod = activityRecordClass.getMethod("isResolverOrChildActivity")
        arOccludesParentMethod = activityRecordClass.getMethod("occludesParent")
        arFindMainWindowMethod = activityRecordClass.getMethod("findMainWindow")

        wsIsRequestedVisibleMethod = windowStateClass.getMethod(
            "isRequestedVisible",
            Int::class.javaPrimitiveType,
        )
        wsAttrsField = runCatching { windowStateClass.getField("mAttrs") }.getOrNull()

        taskIdField = taskClass.getField("mTaskId")
        taskAtmServiceField = taskClass.getField("mAtmService")
        taskSurfaceControlField = windowContainerClass.getDeclaredField("mSurfaceControl").apply {
            isAccessible = true
        }
        taskGetRootTaskMethod = taskClass.getMethod("getRootTask")
        taskGetWindowingModeMethod = taskClass.getMethod("getWindowingMode")
        taskGetBoundsMethod = taskClass.getMethod("getBounds")
        taskGetTaskDescriptionMethod = runCatching { taskClass.getMethod("getTaskDescription") }.getOrNull()
        taskTopVisibleAppMainWindowMethod = runCatching {
            taskClass.getMethod("getTopVisibleAppMainWindow")
        }.getOrNull()
        taskMakeSurfaceMethod = windowContainerClass.getDeclaredMethod("makeSurface").apply {
            isAccessible = true
        }
        taskGetSyncTransactionMethod = runCatching {
            windowContainerClass.getMethod("getSyncTransaction")
        }.getOrNull()
        taskGetPendingTransactionMethod = runCatching {
            windowContainerClass.getMethod("getPendingTransaction")
        }.getOrNull()

        taskDescGetStatusBarColorMethod = runCatching {
            ActivityManager.TaskDescription::class.java.getMethod("getStatusBarColor")
        }.getOrNull()
        taskDescGetBackgroundColorMethod = runCatching {
            ActivityManager.TaskDescription::class.java.getMethod("getBackgroundColor")
        }.getOrNull()

        val scBuilderClass = SurfaceControl.Builder::class.java
        scBuilderSetParentMethod = scBuilderClass.getMethod("setParent", SurfaceControl::class.java)
        scBuilderSetNameMethod = scBuilderClass.getMethod("setName", String::class.java)
        scBuilderSetColorLayerMethod = scBuilderClass.getMethod("setColorLayer")
        scBuilderSetCallsiteMethod = scBuilderClass.getMethod("setCallsite", String::class.java)
        scBuilderBuildMethod = scBuilderClass.getMethod("build")
        scTxSetColorMethod = SurfaceControl.Transaction::class.java.getMethod(
            "setColor",
            SurfaceControl::class.java,
            FloatArray::class.java,
        )
        scTxSetCropRectMethod = SurfaceControl.Transaction::class.java.getMethod(
            "setCrop",
            SurfaceControl::class.java,
            Rect::class.java,
        )

        tdaMifavorIsWrIntentMethod = tdaMifavorClass.getDeclaredMethod(
            "isWRIntent_WindowReply",
            activityRecordClass,
        )
        tdaMifavorIsSupportWrMethod = tdaMifavorClass.getDeclaredMethod(
            "isSupportWindowReply",
            activityRecordClass,
            Context::class.java,
        )
        tdaMifavorAddWrIntentIdMethod = tdaMifavorClass.getDeclaredMethod(
            "addWRIntentId_WindowReply_ActivityRecord",
            activityRecordClass,
        )
        tdaMifavorAddWrStartModeMethod = tdaMifavorClass.getDeclaredMethod(
            "addWRStartMode_WindowReply_ActivityRecord",
            activityRecordClass,
            Int::class.javaPrimitiveType,
        )
        tdaMifavorIsRequestLandscapeMethod = tdaMifavorClass.getDeclaredMethod(
            "isRequestLandscapeActivity",
            activityRecordClass,
        )

        modifierGetWrGlobalScaleTaskMethod = modifierClass.getDeclaredMethod(
            "getWrGlobalScale",
            Context::class.java,
            taskClass,
        )

        optionsGetLaunchWindowingModeMethod = ActivityOptions::class.java.getMethod("getLaunchWindowingMode")
        optionsSetLaunchWindowingModeMethod = ActivityOptions::class.java.getMethod(
            "setLaunchWindowingMode",
            Int::class.javaPrimitiveType,
        )
    }

    private fun hookInheritedBoundsAndScale(
        context: SystemServerHookContext,
        modifierClass: Class<*>,
        activityRecordClass: Class<*>,
    ) {
        val getDefaultParamMethod = modifierClass.getDeclaredMethod(
            "getDefaultWindowParam",
            Context::class.java,
            activityRecordClass,
        )
        context.hookMethod(
            executable = getDefaultParamMethod,
            localId = "wm_wr_share_handoff_default_param",
            priority = XposedInterface.PRIORITY_HIGHEST,
            hooker = XposedInterface.Hooker { chain ->
                val inherited = inheritedGeometry.get()
                if (inherited != null && context.isFeatureEnabled(Feature.AUTO_FREEFORM_SHARE)) {
                    return@Hooker Rect(inherited.bounds)
                }
                chain.proceed()
            },
        )

        val getDefaultScaleMethod = modifierClass.getDeclaredMethod(
            "getDefaultWrGlobalScale",
            Context::class.java,
            activityRecordClass,
        )
        context.hookMethod(
            executable = getDefaultScaleMethod,
            localId = "wm_wr_share_handoff_default_scale",
            priority = XposedInterface.PRIORITY_HIGHEST,
            hooker = XposedInterface.Hooker { chain ->
                val inherited = inheritedGeometry.get()
                if (inherited != null &&
                    inherited.scale > 0f &&
                    context.isFeatureEnabled(Feature.AUTO_FREEFORM_SHARE)
                ) {
                    return@Hooker inherited.scale
                }
                chain.proceed()
            },
        )
    }

    private fun hookShareBackdropLifecycle(
        context: SystemServerHookContext,
        taskClass: Class<*>,
    ) {
        val updateMatrixMethod = runCatching {
            taskClass.getDeclaredMethod(
                "updateSurfaceMatrixWR",
                SurfaceControl.Transaction::class.java,
            )
        }.getOrNull()
        if (updateMatrixMethod != null) {
            context.hookMethod(
                executable = updateMatrixMethod,
                localId = "wm_task_share_backdrop_sync",
                hooker = XposedInterface.Hooker { chain ->
                    val result = chain.proceed()
                    val task = chain.thisObject ?: return@Hooker result
                    val tx = chain.getArg(0) as? SurfaceControl.Transaction ?: return@Hooker result
                    runCatching {
                        syncShareBackdrop(context, task, listOf(tx))
                    }.onFailure { tr ->
                        context.logW("failed syncing share freeform backdrop", tr)
                    }
                    result
                },
            )
        }

        val setTaskDescMethod = runCatching {
            taskClass.getDeclaredMethod(
                "setTaskDescription",
                ActivityManager.TaskDescription::class.java,
            )
        }.getOrNull()
        if (setTaskDescMethod != null) {
            context.hookMethod(
                executable = setTaskDescMethod,
                localId = "wm_task_share_backdrop_task_desc",
                hooker = XposedInterface.Hooker { chain ->
                    val result = chain.proceed()
                    val task = chain.thisObject ?: return@Hooker result
                    runCatching {
                        val rootTask = taskGetRootTaskMethod?.invoke(task) ?: task
                        val taskId = taskIdField?.getInt(rootTask) ?: return@runCatching
                        if (shareBackdrops.containsKey(taskId) || shareFreeformTasks.containsKey(taskId)) {
                            syncShareBackdropImmediate(context, rootTask)
                        }
                    }.onFailure { tr ->
                        context.logW("failed refreshing share backdrop on TaskDescription update", tr)
                    }
                    result
                },
            )
        }

        val removeImmediatelyMethod = runCatching {
            taskClass.getDeclaredMethod("removeImmediately")
        }.getOrNull() ?: return

        context.hookMethod(
            executable = removeImmediatelyMethod,
            localId = "wm_task_share_cleanup",
            hooker = XposedInterface.Hooker { chain ->
                val task = chain.thisObject
                if (task != null) {
                    val taskId = runCatching { taskIdField?.getInt(task) }.getOrNull()
                    if (taskId != null) {
                        shareFreeformTasks.remove(taskId)
                        removeShareBackdrop(taskId, tx = null)
                    }
                }
                chain.proceed()
            },
        )
    }

    private fun syncShareBackdropImmediate(
        context: SystemServerHookContext,
        task: Any,
    ) {
        val rootTask = taskGetRootTaskMethod?.invoke(task) ?: task
        SurfaceControl.Transaction().use { immediateTx ->
            val transactions = ArrayList<SurfaceControl.Transaction>(3)
            val syncTx = runCatching {
                taskGetSyncTransactionMethod?.invoke(rootTask) as? SurfaceControl.Transaction
            }.getOrNull()
            if (syncTx != null) {
                transactions.add(syncTx)
            }
            val pendingTx = runCatching {
                taskGetPendingTransactionMethod?.invoke(rootTask) as? SurfaceControl.Transaction
            }.getOrNull()
            if (pendingTx != null && pendingTx !== syncTx) {
                transactions.add(pendingTx)
            }
            transactions.add(immediateTx)
            syncShareBackdrop(context, rootTask, transactions)
            immediateTx.apply()
        }
    }

    private fun syncShareBackdrop(
        context: SystemServerHookContext,
        task: Any,
        transactions: List<SurfaceControl.Transaction>,
    ) {
        val rootTask = taskGetRootTaskMethod?.invoke(task) ?: task
        val taskId = taskIdField?.getInt(rootTask) ?: return
        val hasTrackedShareTask = shareFreeformTasks.containsKey(taskId)
        val hasExistingBackdrop = shareBackdrops.containsKey(taskId)
        if (!hasTrackedShareTask && !hasExistingBackdrop) {
            return
        }

        val mode = (taskGetWindowingModeMethod?.invoke(rootTask) as? Int) ?: WINDOWING_MODE_UNDEFINED
        val taskSurface = taskSurfaceControlField?.get(rootTask) as? SurfaceControl
        if (!context.isFeatureEnabled(Feature.AUTO_FREEFORM_SHARE) ||
            !hasTrackedShareTask ||
            mode != WINDOWING_MODE_FREEFORM ||
            taskSurface == null ||
            !taskSurface.isValid
        ) {
            if (mode != WINDOWING_MODE_FREEFORM) {
                shareFreeformTasks.remove(taskId)
            }
            if (hasExistingBackdrop) {
                removeShareBackdrop(taskId, transactions.firstOrNull())
            }
            return
        }

        val bounds = taskGetBoundsMethod?.invoke(rootTask) as? Rect ?: return
        val width = bounds.width()
        val height = bounds.height()
        if (width <= 0 || height <= 0) {
            if (hasExistingBackdrop) {
                removeShareBackdrop(taskId, transactions.firstOrNull())
            }
            return
        }

        val atmService = taskAtmServiceField?.get(rootTask) ?: return
        val atmContext = atmContextField?.get(atmService) as? Context ?: return
        val isDarkMode = (atmContext.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        val backdropColor = resolveBackdropColor(rootTask, isDarkMode)

        val existing = shareBackdrops[taskId]
        val backdrop = if (existing != null &&
            existing.parentSurface === taskSurface &&
            existing.surfaceControl.isValid
        ) {
            existing
        } else {
            existing?.destroy(transactions.firstOrNull())
            createShareBackdrop(rootTask, taskId, taskSurface)?.also { created ->
                shareBackdrops[taskId] = created
            } ?: return
        }

        val cropRect = Rect(0, 0, width, height)
        val colorComponents = floatArrayOf(
            Color.red(backdropColor) / 255f,
            Color.green(backdropColor) / 255f,
            Color.blue(backdropColor) / 255f,
        )
        for (tx in transactions) {
            tx.setLayer(backdrop.surfaceControl, SHARE_BACKDROP_LAYER)
            tx.setPosition(backdrop.surfaceControl, 0f, 0f)
            scTxSetCropRectMethod?.invoke(tx, backdrop.surfaceControl, cropRect)
            scTxSetColorMethod?.invoke(tx, backdrop.surfaceControl, colorComponents)
            tx.setAlpha(backdrop.surfaceControl, 1.0f)
            tx.setVisibility(backdrop.surfaceControl, true)
        }
        val changed = !backdrop.visible ||
            backdrop.lastWidth != width ||
            backdrop.lastHeight != height ||
            backdrop.lastColor != backdropColor
        backdrop.visible = true
        backdrop.lastWidth = width
        backdrop.lastHeight = height
        backdrop.lastColor = backdropColor
        if (changed) {
            context.logI(
                "synced share freeform backdrop: task#$taskId ${width}x$height " +
                    "color=#${Integer.toHexString(backdropColor)}",
            )
        }
    }

    private fun createShareBackdrop(
        rootTask: Any,
        taskId: Int,
        parentSurface: SurfaceControl,
    ): ShareBackdrop? {
        return runCatching {
            val builder = taskMakeSurfaceMethod?.invoke(rootTask) ?: return null
            scBuilderSetParentMethod?.invoke(builder, parentSurface)
            scBuilderSetNameMethod?.invoke(builder, "FuckAIOS-ShareBg#$taskId")
            scBuilderSetColorLayerMethod?.invoke(builder)
            scBuilderSetCallsiteMethod?.invoke(builder, "FuckAIOS.ShareBackdrop")
            val sc = scBuilderBuildMethod?.invoke(builder) as? SurfaceControl ?: return null
            ShareBackdrop(parentSurface = parentSurface, surfaceControl = sc)
        }.getOrNull()
    }

    private fun removeShareBackdrop(taskId: Int, tx: SurfaceControl.Transaction?) {
        val backdrop = shareBackdrops.remove(taskId) ?: return
        backdrop.destroy(tx)
    }

    /**
     * Resolves the backdrop color using the exact same priority order as
     * `ManageFreeformCaptionHook.resolveCaptionBackgroundColor` so the solid backdrop
     * matches the caption bar seamlessly in both light and dark modes.
     */
    private fun resolveBackdropColor(rootTask: Any, isDarkMode: Boolean): Int {
        val taskDesc = runCatching {
            taskGetTaskDescriptionMethod?.invoke(rootTask) as? ActivityManager.TaskDescription
        }.getOrNull()
        if (taskDesc != null) {
            val statusBarColor = runCatching {
                (taskDescGetStatusBarColorMethod?.invoke(taskDesc) as? Int) ?: 0
            }.getOrDefault(0)
            if (Color.alpha(statusBarColor) >= 128) {
                return Color.rgb(
                    Color.red(statusBarColor),
                    Color.green(statusBarColor),
                    Color.blue(statusBarColor),
                )
            }
        }

        val isFullscreenWindow = runCatching {
            val win = taskTopVisibleAppMainWindowMethod?.invoke(rootTask) ?: return@runCatching false
            val attrs = wsAttrsField?.get(win) as? WindowManager.LayoutParams
                ?: return@runCatching false
            @Suppress("DEPRECATION")
            (attrs.flags and WindowManager.LayoutParams.FLAG_FULLSCREEN) != 0
        }.getOrDefault(false)
        if (isFullscreenWindow) {
            return Color.BLACK
        }

        if (taskDesc != null) {
            val bgColor = runCatching {
                (taskDescGetBackgroundColorMethod?.invoke(taskDesc) as? Int) ?: 0
            }.getOrDefault(0)
            if (Color.alpha(bgColor) >= 128) {
                return Color.rgb(
                    Color.red(bgColor),
                    Color.green(bgColor),
                    Color.blue(bgColor),
                )
            }
        }

        return if (isDarkMode) DEFAULT_DARK_BACKDROP_COLOR else Color.WHITE
    }

    private fun resolveShareHandoff(
        context: SystemServerHookContext,
        chain: XposedInterface.Chain,
    ): InheritedGeometry? {
        if (shareFreeformTasks.isEmpty()) return null
        val starter = chain.thisObject ?: return null
        val targetRecord = chain.getArg(ARG_ACTIVITY_RECORD) ?: return null
        val sourceRecord = chain.getArg(ARG_SOURCE_RECORD) ?: return null

        val sourceRootTask = arGetRootTaskMethod?.invoke(sourceRecord) ?: return null
        val sourceTaskId = taskIdField?.getInt(sourceRootTask) ?: return null
        val record = shareFreeformTasks[sourceTaskId] ?: return null
        val now = SystemClock.uptimeMillis()
        if (now - record.createdAtMs > SHARE_TASK_TTL_MS) {
            shareFreeformTasks.remove(sourceTaskId)
            removeShareBackdrop(sourceTaskId, tx = null)
            return null
        }

        val sourceMode = (taskGetWindowingModeMethod?.invoke(sourceRootTask) as? Int) ?: WINDOWING_MODE_UNDEFINED
        if (sourceMode != WINDOWING_MODE_FREEFORM) {
            shareFreeformTasks.remove(sourceTaskId)
            removeShareBackdrop(sourceTaskId, tx = null)
            return null
        }

        val targetPackage = arPackageNameField?.get(targetRecord) as? String ?: return null
        val sourcePackage = arPackageNameField?.get(sourceRecord) as? String ?: return null
        if (sourcePackage != record.packageName) {
            return null
        }
        val isSamePackage = targetPackage == sourcePackage
        val isCrossPackageTrampoline = !isSamePackage &&
            (now - record.createdAtMs <= CROSS_PACKAGE_HANDOFF_WINDOW_MS) &&
            (!occludesParent(sourceRecord) || ((arFinishingField?.get(sourceRecord) as? Boolean) == true))
        if (!isSamePackage && !isCrossPackageTrampoline) {
            return null
        }

        val sourceBounds = (taskGetBoundsMethod?.invoke(sourceRootTask) as? Rect)?.takeIf { !it.isEmpty }
            ?: return null

        val sourceIsLandscape = sourceBounds.width() > sourceBounds.height()
        val targetIsLandscape = (tdaMifavorIsRequestLandscapeMethod?.invoke(null, targetRecord) as? Boolean) ?: false
        if (sourceIsLandscape != targetIsLandscape) {
            return null
        }

        val atmService = starterServiceField?.get(starter) ?: return null
        val atmContext = atmContextField?.get(atmService) as? Context ?: return null
        val sourceScale = (modifierGetWrGlobalScaleTaskMethod?.invoke(null, atmContext, sourceRootTask) as? Float)
            ?: 0f

        val targetComponent = (arShortComponentNameField?.get(targetRecord) as? String) ?: targetPackage
        val kind = if (isCrossPackageTrampoline) "cross-package trampoline" else "same-package"
        context.logI(
            "preserving share freeform geometry for $kind handoff: " +
                "task#$sourceTaskId -> $targetComponent bounds=$sourceBounds scale=$sourceScale",
        )
        return InheritedGeometry(
            bounds = Rect(sourceBounds),
            scale = sourceScale,
            isCrossPackageTrampoline = isCrossPackageTrampoline,
        )
    }

    private fun recordShareTaskIfFreeform(
        context: SystemServerHookContext,
        targetRecord: Any,
        packageName: String,
    ) {
        val rootTask = arGetRootTaskMethod?.invoke(targetRecord) ?: return
        val mode = (taskGetWindowingModeMethod?.invoke(rootTask) as? Int) ?: WINDOWING_MODE_UNDEFINED
        if (mode != WINDOWING_MODE_FREEFORM) return
        val taskId = taskIdField?.getInt(rootTask) ?: return
        val now = SystemClock.uptimeMillis()
        if (shareFreeformTasks.size >= MAX_TRACKED_SHARE_TASKS) {
            val expiredIds = shareFreeformTasks.entries
                .filter { now - it.value.createdAtMs > SHARE_TASK_TTL_MS }
                .map { it.key }
            for (expiredId in expiredIds) {
                shareFreeformTasks.remove(expiredId)
                removeShareBackdrop(expiredId, tx = null)
            }
        }
        shareFreeformTasks[taskId] = ShareTaskRecord(packageName = packageName, createdAtMs = now)
        runCatching {
            syncShareBackdropImmediate(context, rootTask)
        }.onFailure { tr ->
            context.logW("failed attaching initial share freeform backdrop", tr)
        }
    }

    private fun maybePromoteShareToFreeform(
        context: SystemServerHookContext,
        chain: XposedInterface.Chain,
    ): ActivityOptions? {
        val starter = chain.thisObject ?: return null
        val targetRecord = chain.getArg(ARG_ACTIVITY_RECORD) ?: return null
        val intent = arIntentField?.get(targetRecord) as? Intent ?: return null

        val action = intent.action
        if (action != Intent.ACTION_SEND && action != Intent.ACTION_SEND_MULTIPLE) {
            return null
        }

        val targetPackage = arPackageNameField?.get(targetRecord) as? String
        if (targetPackage.isNullOrBlank() || targetPackage in EXCLUDED_TARGET_PACKAGES) {
            return null
        }
        if (isHomeOrRecents(targetRecord) || isResolverActivity(targetRecord)) {
            return null
        }

        // Already a WindowReply launch or explicitly placed into an existing task.
        if (isWrIntent(targetRecord)) {
            return null
        }
        if (chain.getArg(ARG_IN_TASK) != null) {
            return null
        }

        val sourceRecord = chain.getArg(ARG_SOURCE_RECORD)
        if (sourceRecord != null) {
            // Native WindowReply inheritance already handles launches from freeform windows.
            if (isWrIntent(sourceRecord) || getActivityWindowingMode(sourceRecord) == WINDOWING_MODE_FREEFORM) {
                return null
            }
            val sourcePackage = arPackageNameField?.get(sourceRecord) as? String
            if (sourcePackage == targetPackage) {
                return null
            }
        }

        val existingOptions = chain.getArg(ARG_OPTIONS) as? ActivityOptions
        if (existingOptions != null) {
            val requestedMode = (optionsGetLaunchWindowingModeMethod?.invoke(existingOptions) as? Int) ?: 0
            if (requestedMode != WINDOWING_MODE_UNDEFINED) {
                return null
            }
            val requestedDisplayId = existingOptions.launchDisplayId
            if (requestedDisplayId != Display.INVALID_DISPLAY && requestedDisplayId != Display.DEFAULT_DISPLAY) {
                return null
            }
            if (existingOptions.launchBounds != null) {
                return null
            }
        }

        val atmService = starterServiceField?.get(starter) ?: return null
        val atmContext = atmContextField?.get(atmService) as? Context ?: return null

        val keyguardManager = atmContext.getSystemService(KeyguardManager::class.java)
        if (keyguardManager != null && keyguardManager.isKeyguardLocked) {
            return null
        }

        val reachedMaxWr = (atmIsReachWrMaxSizeMethod?.invoke(atmService) as? Boolean) ?: false
        if (reachedMaxWr) {
            return null
        }

        // Pre-check support so unsupported targets (e.g. Quick Share, Bluetooth) skip silently without a toast.
        val supportsWr = (tdaMifavorIsSupportWrMethod?.invoke(null, targetRecord, atmContext) as? Boolean) ?: false
        if (!supportsWr) {
            return null
        }

        val rwc = starterRootWindowContainerField?.get(starter) ?: return null
        val defaultTda = rwcGetDefaultTdaMethod?.invoke(rwc) ?: return null
        val underlying = findUnderlyingFullscreenActivity(defaultTda, targetRecord) ?: return null

        val underlyingPackage = arPackageNameField?.get(underlying) as? String
        if (underlyingPackage.isNullOrBlank() || underlyingPackage == targetPackage) {
            return null
        }

        val immersiveOnly = context.isFeatureEnabled(Feature.AUTO_FREEFORM_SHARE_IMMERSIVE_ONLY)
        val mainWindow = arFindMainWindowMethod?.invoke(underlying)
        val hidesStatusBar = mainWindow != null &&
            !isWindowRequestedVisible(mainWindow, WindowInsets.Type.statusBars())
        val hidesNavBar = mainWindow != null &&
            !isWindowRequestedVisible(mainWindow, WindowInsets.Type.navigationBars())
        if (immersiveOnly && !hidesStatusBar && !hidesNavBar) {
            return null
        }

        if ((intent.flags and Intent.FLAG_ACTIVITY_NEW_TASK) == 0) {
            // Isolate into a separate task so toggleWindowingModeTargetTask_WindowReply never shrinks
            // the underlying app's task. ACTION_SEND / ACTION_SEND_MULTIPLE are one-way shares, so
            // letting ActivityStarter cancel any forwarded Chooser resultTo is safe and necessary
            // when ChooserActivity runs inside the caller's task.
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }

        tdaMifavorAddWrIntentIdMethod?.invoke(null, targetRecord)
        tdaMifavorAddWrStartModeMethod?.invoke(null, targetRecord, WINDOW_REPLY_START_NORMAL)

        val launchOptions = existingOptions ?: ActivityOptions.makeBasic()
        optionsSetLaunchWindowingModeMethod?.invoke(launchOptions, WINDOWING_MODE_FREEFORM)

        val targetComponent = (arShortComponentNameField?.get(targetRecord) as? String) ?: targetPackage
        context.logI(
            "auto-freeform share: action=$action target=$targetComponent over=$underlyingPackage " +
                "(immersiveOnly=$immersiveOnly, hidesStatus=$hidesStatusBar, hidesNav=$hidesNavBar)",
        )
        return launchOptions
    }

    private fun findUnderlyingFullscreenActivity(defaultTda: Any, launchingRecord: Any): Any? {
        var found: Any? = null
        val predicate = Predicate<Any> { activity ->
            if (activity === launchingRecord) {
                return@Predicate false
            }
            val finishing = (arFinishingField?.get(activity) as? Boolean) ?: false
            if (finishing) {
                return@Predicate false
            }
            val rootTask = arGetRootTaskMethod?.invoke(activity) ?: return@Predicate false
            val rootMode = (taskGetWindowingModeMethod?.invoke(rootTask) as? Int) ?: WINDOWING_MODE_UNDEFINED
            if (rootMode == WINDOWING_MODE_FREEFORM || rootMode == WINDOWING_MODE_PINNED) {
                // Skip floating/PiP layers to inspect the base windowing layer underneath.
                return@Predicate false
            }
            if (rootMode != WINDOWING_MODE_FULLSCREEN) {
                // Top non-floating layer is split-screen or another multi-window mode, not fullscreen.
                found = null
                return@Predicate true
            }
            if (isHomeOrRecents(activity) || !isStandardActivity(activity)) {
                // Reached Launcher/Recents/Assistant/Dream — do not scan past Home into background tasks.
                found = null
                return@Predicate true
            }
            if (isShareIntermediateActivity(activity) || !occludesParent(activity)) {
                // Skip translucent sheets, chooser/resolver, screenshot overlay/editor, and share forwarders.
                return@Predicate false
            }
            found = activity
            true
        }
        tdaForAllActivitiesMethod?.invoke(defaultTda, predicate)
        return found
    }

    private fun isShareIntermediateActivity(activityRecord: Any): Boolean {
        if (isResolverActivity(activityRecord)) {
            return true
        }
        val pkg = arPackageNameField?.get(activityRecord) as? String ?: return false
        return pkg in SHARE_INTERMEDIATE_PACKAGES
    }

    private fun isWrIntent(activityRecord: Any): Boolean {
        return (tdaMifavorIsWrIntentMethod?.invoke(null, activityRecord) as? Boolean) ?: false
    }

    private fun getActivityWindowingMode(activityRecord: Any): Int {
        return (arGetWindowingModeMethod?.invoke(activityRecord) as? Int) ?: WINDOWING_MODE_UNDEFINED
    }

    private fun isHomeOrRecents(activityRecord: Any): Boolean {
        return (arIsHomeOrRecentsMethod?.invoke(activityRecord) as? Boolean) ?: false
    }

    private fun isStandardActivity(activityRecord: Any): Boolean {
        return (arIsStandardMethod?.invoke(activityRecord) as? Boolean) ?: false
    }

    private fun isResolverActivity(activityRecord: Any): Boolean {
        val delegate = (arIsResolverOrDelegateMethod?.invoke(activityRecord) as? Boolean) ?: false
        if (delegate) return true
        return (arIsResolverOrChildMethod?.invoke(activityRecord) as? Boolean) ?: false
    }

    private fun occludesParent(activityRecord: Any): Boolean {
        return (arOccludesParentMethod?.invoke(activityRecord) as? Boolean) ?: true
    }

    private fun isWindowRequestedVisible(windowState: Any, insetType: Int): Boolean {
        return (wsIsRequestedVisibleMethod?.invoke(windowState, insetType) as? Boolean) ?: true
    }

    private fun deoptimizeCallers(
        context: SystemServerHookContext,
        activityStarterClass: Class<*>,
        atmMifavorClass: Class<*>,
    ) {
        runCatching {
            val requestClass = Class.forName(
                "com.android.server.wm.ActivityStarter\$Request",
                false,
                context.classLoader,
            )
            deoptimizeQuietly(context, activityStarterClass, "executeRequest", requestClass)
            activityStarterClass.declaredMethods
                .firstOrNull { it.name == "startActivityInner" }
                ?.let { method ->
                    if (!context.module.deoptimize(method)) {
                        context.logW("deoptimize returned false for ActivityStarter.startActivityInner")
                    }
                }
            atmMifavorClass.declaredMethods
                .firstOrNull { it.name == "toggleWindowingModeTargetRootTask_WindowReply" }
                ?.let { method ->
                    if (!context.module.deoptimize(method)) {
                        context.logW("deoptimize returned false for toggleWindowingModeTargetRootTask_WindowReply")
                    }
                }
        }.onFailure { tr ->
            context.logW("failed to deoptimize auto-freeform share callers", tr)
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
        const val ARG_ACTIVITY_RECORD = 0
        const val ARG_SOURCE_RECORD = 1
        const val ARG_OPTIONS = 5
        const val ARG_IN_TASK = 6

        const val WINDOWING_MODE_UNDEFINED = 0
        const val WINDOWING_MODE_FULLSCREEN = 1
        const val WINDOWING_MODE_PINNED = 2
        const val WINDOWING_MODE_FREEFORM = 5

        const val WINDOW_REPLY_START_NORMAL = 0

        const val SHARE_BACKDROP_LAYER = -1
        const val DEFAULT_DARK_BACKDROP_COLOR = 0xFF1E1F22.toInt()

        const val MAX_TRACKED_SHARE_TASKS = 16
        const val SHARE_TASK_TTL_MS = 10 * 60 * 1000L
        const val CROSS_PACKAGE_HANDOFF_WINDOW_MS = 3000L

        val SHARE_INTERMEDIATE_PACKAGES = setOf(
            "android",
            "com.android.intentresolver",
            "com.zte.cn.doubleapp",
            "com.android.ztescreenshot",
            "org.lyaaz.fuckshare",
            "org.lyaaz.fuckshare.ext",
        )

        val EXCLUDED_TARGET_PACKAGES = SHARE_INTERMEDIATE_PACKAGES + setOf(
            "com.android.systemui",
            "com.zte.mifavor.launcher",
            "com.android.launcher3",
        )
    }
}
