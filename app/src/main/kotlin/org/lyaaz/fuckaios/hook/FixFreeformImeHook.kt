package org.lyaaz.fuckaios.hook

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Insets
import android.graphics.Point
import android.graphics.Rect
import android.view.SurfaceControl
import android.view.WindowInsets
import io.github.libxposed.api.XposedInterface
import org.lyaaz.fuckaios.config.Feature
import java.lang.reflect.Field
import java.lang.reflect.Method

/**
 * Fixes the IME covering a WindowReply (freeform) window that is opened directly into an input state.
 *
 * Nubia only lifts WR windows from `WindowState.setFrames()`, which runs before
 * `InsetsStateController.onPostLayout()` marks the IME source visible, and retries only once after a
 * hard-coded 30ms. When the keyboard becomes visible later (typical for a freshly opened freeform
 * window), nothing triggers the lift again. This hook:
 *
 * 1. Re-runs the native `adjustWindowShowWhenIMEshow` from `DisplayContent.adjustForImeIfNeeded()`,
 *    which WMS calls whenever the IME source visibility/frame or focus changes.
 * 2. After a transition finishes, re-syncs the surface position of WR tasks lifted during the open
 *    animation, because the transition's finish transaction resets them to the pre-lift position.
 * 3. Keeps the original pre-IME bounds when a lifted window is lifted again (e.g. IME height change),
 *    so hiding the keyboard restores the real original position.
 */
class FixFreeformImeHook : SystemServerHook {

    override val name: String = "FreeformIme"

    private var dcInputMethodWindowField: Field? = null
    private var dcAtmServiceField: Field? = null
    private var dcGetImeTargetMethod: Method? = null
    private var dcGetInsetsStateControllerMethod: Method? = null
    private var iscGetRawInsetsStateMethod: Method? = null
    private var insetsStatePeekSourceMethod: Method? = null
    private var insetsStateGetDisplayFrameMethod: Method? = null
    private var insetsStateCalculateInsetsMethod: Method? = null
    private var insetsSourceIsVisibleMethod: Method? = null
    private var imeSourceId: Int = 0
    private var controlTargetGetWindowMethod: Method? = null
    private var atmContextField: Field? = null

    private var wsGetTaskMethod: Method? = null
    private var wsIsVisibleNowMethod: Method? = null
    private var wsIsDragResizingMethod: Method? = null
    private var wsActivityRecordField: Field? = null
    private var arFindMainWindowMethod: Method? = null

    private var taskGetRootTaskMethod: Method? = null
    private var taskInFreeformMethod: Method? = null
    private var taskGetImeShowInfoMethod: Method? = null
    private var taskIsTouchAnimStartedMethod: Method? = null
    private var taskUpdateSurfaceMatrixMethod: Method? = null
    private var imeShowInfoHasChangeField: Field? = null
    private var wcSurfaceControlField: Field? = null
    private var wcLastSurfacePositionField: Field? = null
    private var wcGetRelativePositionMethod: Method? = null
    private var wcGetSyncTransactionMethod: Method? = null
    private var wcScheduleAnimationMethod: Method? = null

    private var taskMifavorIsWrTaskMethod: Method? = null
    private var modifierIsHangTaskMethod: Method? = null
    private var modifierAdjustForImeMethod: Method? = null

    private var transitionTargetsField: Field? = null
    private var changeInfoContainerField: Field? = null

    private var taskClass: Class<*>? = null

    @SuppressLint("BlockedPrivateApi", "PrivateApi")
    override fun hook(context: SystemServerHookContext) {
        val cl = context.classLoader
        val displayContentClass = Class.forName("com.android.server.wm.DisplayContent", false, cl)
        val iscClass = Class.forName("com.android.server.wm.InsetsStateController", false, cl)
        val controlTargetClass = Class.forName("com.android.server.wm.InsetsControlTarget", false, cl)
        val atmClass = Class.forName("com.android.server.wm.ActivityTaskManagerService", false, cl)
        val windowStateClass = Class.forName("com.android.server.wm.WindowState", false, cl)
        val windowContainerClass = Class.forName("com.android.server.wm.WindowContainer", false, cl)
        val activityRecordClass = Class.forName("com.android.server.wm.ActivityRecord", false, cl)
        val taskClass = Class.forName("com.android.server.wm.Task", false, cl).also { this.taskClass = it }
        val taskMifavorClass = Class.forName("com.android.server.wm.TaskMifavor", false, cl)
        val modifierClass = Class.forName("com.android.server.wm.TaskLaunchParamsModifierMifavor", false, cl)
        val imeShowInfoClass = Class.forName("com.android.server.wm.BeforeFreeformWrTaskInfoForImeShow", false, cl)
        val transitionClass = Class.forName("com.android.server.wm.Transition", false, cl)
        val changeInfoClass = Class.forName("com.android.server.wm.Transition\$ChangeInfo", false, cl)
        val actionChainClass = Class.forName("com.android.server.wm.ActionChain", false, cl)
        val insetsStateClass = Class.forName("android.view.InsetsState", false, cl)
        val insetsSourceClass = Class.forName("android.view.InsetsSource", false, cl)

        dcInputMethodWindowField = displayContentClass.getField("mInputMethodWindow")
        dcAtmServiceField = displayContentClass.getField("mAtmService")
        dcGetImeTargetMethod = displayContentClass.getMethod("getImeTarget", Int::class.javaPrimitiveType)
        dcGetInsetsStateControllerMethod = displayContentClass.getMethod("getInsetsStateController")
        iscGetRawInsetsStateMethod = iscClass.getMethod("getRawInsetsState")
        insetsStatePeekSourceMethod = insetsStateClass.getMethod("peekSource", Int::class.javaPrimitiveType)
        insetsStateGetDisplayFrameMethod = insetsStateClass.getMethod("getDisplayFrame")
        insetsStateCalculateInsetsMethod = insetsStateClass.getMethod(
            "calculateInsets",
            Rect::class.java,
            Int::class.javaPrimitiveType,
            Boolean::class.javaPrimitiveType,
        )
        insetsSourceIsVisibleMethod = insetsSourceClass.getMethod("isVisible")
        imeSourceId = insetsSourceClass.getField("ID_IME").getInt(null)
        controlTargetGetWindowMethod = controlTargetClass.getMethod("getWindow")
        atmContextField = atmClass.getField("mContext")

        wsGetTaskMethod = windowStateClass.getMethod("getTask")
        wsIsVisibleNowMethod = windowStateClass.getMethod("isVisibleNow")
        wsIsDragResizingMethod = windowStateClass.getMethod("isDragResizing")
        wsActivityRecordField = windowStateClass.getField("mActivityRecord")
        arFindMainWindowMethod = activityRecordClass.getMethod("findMainWindow")

        taskGetRootTaskMethod = taskClass.getMethod("getRootTask")
        taskInFreeformMethod = taskClass.getMethod("inFreeformWindowingMode")
        taskGetImeShowInfoMethod = taskClass.getMethod("getBeforeFreeformWrTaskInfoForImeShow")
        taskIsTouchAnimStartedMethod = runCatching {
            taskClass.getMethod("isTouchTaskAnimationStarted")
        }.getOrNull()
        taskUpdateSurfaceMatrixMethod = taskClass.getMethod(
            "updateSurfaceMatrixWR",
            SurfaceControl.Transaction::class.java,
        )
        imeShowInfoHasChangeField = imeShowInfoClass.getField("mHasChangeWhenImeShow")
        wcSurfaceControlField = windowContainerClass.getDeclaredField("mSurfaceControl").apply { isAccessible = true }
        wcLastSurfacePositionField = windowContainerClass.getDeclaredField("mLastSurfacePosition").apply {
            isAccessible = true
        }
        wcGetRelativePositionMethod = windowContainerClass.getMethod("getRelativePosition", Point::class.java)
        wcGetSyncTransactionMethod = windowContainerClass.getMethod("getSyncTransaction")
        wcScheduleAnimationMethod = windowContainerClass.getMethod("scheduleAnimation")

        taskMifavorIsWrTaskMethod = taskMifavorClass.getDeclaredMethod("isWRTask_WindowReply", taskClass)
        modifierIsHangTaskMethod = modifierClass.getDeclaredMethod(
            "isWindowReplyStateHang",
            Context::class.java,
            taskClass,
        )
        modifierAdjustForImeMethod = modifierClass.getDeclaredMethod(
            "adjustWindowShowWhenIMEshow",
            Context::class.java,
            windowStateClass,
            Rect::class.java,
        )

        transitionTargetsField = transitionClass.getField("mTargets")
        changeInfoContainerField = changeInfoClass.getDeclaredField("mContainer").apply { isAccessible = true }

        hookAdjustForIme(context, displayContentClass)
        hookPreserveOriginalBounds(context, modifierClass, taskClass)
        hookTransitionFinish(context, transitionClass, actionChainClass)
        deoptimizeCallers(context, displayContentClass, windowStateClass, modifierClass)
        context.logI("hooked freeform IME avoidance pipeline successfully")
    }

    private fun hookAdjustForIme(context: SystemServerHookContext, displayContentClass: Class<*>) {
        val method = displayContentClass.getDeclaredMethod("adjustForImeIfNeeded")
        context.hookMethod(
            executable = method,
            localId = "wm_dc_adjust_freeform_for_ime",
            hooker = XposedInterface.Hooker { chain ->
                val result = chain.proceed()
                if (isEnabled(context)) {
                    val dc = chain.thisObject
                    if (dc != null) {
                        runCatching {
                            maybeLiftFreeformForIme(context, dc)
                        }.onFailure { tr ->
                            context.logW("failed to lift freeform window for IME", tr)
                        }
                    }
                }
                result
            },
        )
    }

    private fun hookPreserveOriginalBounds(
        context: SystemServerHookContext,
        modifierClass: Class<*>,
        taskClass: Class<*>,
    ) {
        val method = modifierClass.getDeclaredMethod(
            "saveBeforeImeShowStateChangeMulti",
            Context::class.java,
            taskClass,
        )
        context.hookMethod(
            executable = method,
            localId = "wm_wr_keep_original_ime_bounds",
            hooker = XposedInterface.Hooker { chain ->
                if (isEnabled(context)) {
                    val task = chain.getArg(1)
                    val rootTask = task?.let { runCatching { taskGetRootTaskMethod?.invoke(it) }.getOrNull() }
                    if (rootTask != null && hasChangedForIme(rootTask)) {
                        return@Hooker null
                    }
                }
                chain.proceed()
            },
        )
    }

    private fun hookTransitionFinish(
        context: SystemServerHookContext,
        transitionClass: Class<*>,
        actionChainClass: Class<*>,
    ) {
        val method = transitionClass.getDeclaredMethod("finishTransition", actionChainClass)
        context.hookMethod(
            executable = method,
            localId = "wm_transition_resync_lifted_freeform",
            hooker = XposedInterface.Hooker { chain ->
                // Snapshot targets before proceed; finishTransition may clear transition state.
                val targets = if (isEnabled(context)) {
                    runCatching { collectLiftedWrTargets(chain.thisObject) }.getOrNull()
                } else {
                    null
                }
                val result = chain.proceed()
                if (!targets.isNullOrEmpty()) {
                    for (task in targets) {
                        runCatching {
                            resyncSurfacePosition(task)
                        }.onFailure { tr ->
                            context.logW("failed to re-sync lifted freeform surface after transition", tr)
                        }
                    }
                }
                result
            },
        )
    }

    private fun maybeLiftFreeformForIme(context: SystemServerHookContext, dc: Any) {
        val imeWindow = dcInputMethodWindowField?.get(dc) ?: return
        if ((wsIsVisibleNowMethod?.invoke(imeWindow) as? Boolean) != true) return

        val controller = dcGetInsetsStateControllerMethod?.invoke(dc) ?: return
        val rawState = iscGetRawInsetsStateMethod?.invoke(controller) ?: return
        val imeSource = insetsStatePeekSourceMethod?.invoke(rawState, imeSourceId) ?: return
        if ((insetsSourceIsVisibleMethod?.invoke(imeSource) as? Boolean) != true) return

        val imeTarget = dcGetImeTargetMethod?.invoke(dc, IME_TARGET_LAYERING) ?: return
        val targetWindow = controlTargetGetWindowMethod?.invoke(imeTarget) ?: return
        val task = wsGetTaskMethod?.invoke(targetWindow) ?: return
        val rootTask = taskGetRootTaskMethod?.invoke(task) ?: task
        if (!isActiveWrTask(dc, rootTask)) return
        if ((taskIsTouchAnimStartedMethod?.invoke(rootTask) as? Boolean) == true) return

        val activityRecord = wsActivityRecordField?.get(targetWindow) ?: return
        val mainWindow = arFindMainWindowMethod?.invoke(activityRecord) ?: targetWindow
        if ((wsIsDragResizingMethod?.invoke(mainWindow) as? Boolean) == true) return

        val displayFrame = insetsStateGetDisplayFrameMethod?.invoke(rawState) as? Rect ?: return
        val visibleFrame = Rect(displayFrame)
        val types = WindowInsets.Type.systemBars() or WindowInsets.Type.ime() or WindowInsets.Type.displayCutout()
        val insets = insetsStateCalculateInsetsMethod?.invoke(rawState, visibleFrame, types, false) as? Insets
            ?: return
        visibleFrame.inset(insets)
        if (visibleFrame.isEmpty) return

        val atm = dcAtmServiceField?.get(dc) ?: return
        val atmContext = atmContextField?.get(atm) as? Context ?: return
        val lifted = (modifierAdjustForImeMethod?.invoke(null, atmContext, mainWindow, visibleFrame) as? Boolean)
            ?: false
        if (lifted) {
            context.logI("lifted freeform window above IME: $mainWindow visibleFrame=$visibleFrame")
        }
    }

    private fun collectLiftedWrTargets(transition: Any?): List<Any>? {
        if (transition == null) return null
        val targets = transitionTargetsField?.get(transition) as? List<*> ?: return null
        var result: ArrayList<Any>? = null
        for (changeInfo in targets) {
            val container = changeInfo?.let { changeInfoContainerField?.get(it) } ?: continue
            if (taskClass?.isInstance(container) != true) continue
            val rootTask = taskGetRootTaskMethod?.invoke(container) ?: container
            if (rootTask !== container) continue
            if (!isWrFreeformTask(rootTask) || !hasChangedForIme(rootTask)) continue
            if (result == null) result = ArrayList(2)
            result.add(rootTask)
        }
        return result
    }

    private fun resyncSurfacePosition(rootTask: Any) {
        if (!isWrFreeformTask(rootTask)) return
        val surface = wcSurfaceControlField?.get(rootTask) as? SurfaceControl ?: return
        if (!surface.isValid) return
        val tx = wcGetSyncTransactionMethod?.invoke(rootTask) as? SurfaceControl.Transaction ?: return
        val position = Point()
        wcGetRelativePositionMethod?.invoke(rootTask, position)
        tx.setPosition(surface, position.x.toFloat(), position.y.toFloat())
        (wcLastSurfacePositionField?.get(rootTask) as? Point)?.set(position.x, position.y)
        taskUpdateSurfaceMatrixMethod?.invoke(rootTask, tx)
        wcScheduleAnimationMethod?.invoke(rootTask)
    }

    private fun isActiveWrTask(dc: Any, rootTask: Any): Boolean {
        if (!isWrFreeformTask(rootTask)) return false
        val atm = dcAtmServiceField?.get(dc) ?: return false
        val atmContext = atmContextField?.get(atm) as? Context ?: return false
        val isHang = (modifierIsHangTaskMethod?.invoke(null, atmContext, rootTask) as? Boolean) ?: false
        return !isHang
    }

    private fun isWrFreeformTask(rootTask: Any): Boolean {
        if ((taskInFreeformMethod?.invoke(rootTask) as? Boolean) != true) return false
        return (taskMifavorIsWrTaskMethod?.invoke(null, rootTask) as? Boolean) == true
    }

    private fun hasChangedForIme(rootTask: Any): Boolean {
        val info = runCatching { taskGetImeShowInfoMethod?.invoke(rootTask) }.getOrNull() ?: return false
        return runCatching { imeShowInfoHasChangeField?.getBoolean(info) }.getOrNull() == true
    }

    private fun isEnabled(context: SystemServerHookContext): Boolean {
        return context.isFeatureEnabled(Feature.FREEFORM_CAPTION)
    }

    private fun deoptimizeCallers(
        context: SystemServerHookContext,
        displayContentClass: Class<*>,
        windowStateClass: Class<*>,
        modifierClass: Class<*>,
    ) {
        val cl = context.classLoader
        // adjustForImeIfNeeded is tiny and likely inlined into its callers.
        deoptimizeQuietly(
            context,
            displayContentClass,
            "updateFocusedWindowLocked",
            Int::class.javaPrimitiveType!!,
            Boolean::class.javaPrimitiveType!!,
            Int::class.javaPrimitiveType!!,
        )
        runCatching {
            val handlerClass = Class.forName("com.android.server.wm.WindowManagerService\$H", false, cl)
            deoptimizeQuietly(context, handlerClass, "handleMessage", android.os.Message::class.java)
        }
        runCatching {
            val animatorClass = Class.forName("com.android.server.wm.WindowStateAnimator", false, cl)
            deoptimizeQuietly(
                context,
                animatorClass,
                "applyAnimationLocked",
                Int::class.javaPrimitiveType!!,
                Boolean::class.javaPrimitiveType!!,
            )
        }
        // saveBeforeImeShowStateChangeMulti is called from adjustWindowShowWhenIMEshow.
        deoptimizeQuietly(
            context,
            modifierClass,
            "adjustWindowShowWhenIMEshow",
            Context::class.java,
            windowStateClass,
            Rect::class.java,
        )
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
        const val IME_TARGET_LAYERING = 0
    }
}
