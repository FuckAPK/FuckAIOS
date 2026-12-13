package org.lyaaz.fuckaios.hook

import android.annotation.SuppressLint
import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.PorterDuff
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Region
import android.graphics.drawable.Drawable
import android.os.Binder
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Process
import android.view.Choreographer
import android.view.MotionEvent
import android.view.Surface
import android.view.SurfaceControl
import android.view.ViewConfiguration
import android.view.WindowManager
import androidx.core.graphics.withScale
import io.github.libxposed.api.XposedInterface
import org.lyaaz.fuckaios.config.Feature
import java.lang.ref.WeakReference
import java.lang.reflect.Constructor
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * Pure system_server managed caption & border layer for force-unlocked unresizeable WindowReply apps:
 *
 * 1. Suppresses delivery of the `_WindowReply` intent identifier to the target app process so
 *    DecorView never inflates DecorCaptionViewWr and never detaches/re-attaches mContentRoot
 *    (preventing GLSurfaceView EGLContext destruction and AndroidAutoLayout caption corruption).
 * 2. Reserves the top caption strip in WindowState.setFrames for normal freeform mode so the app
 *    renders at its exact native fullscreen content dimensions directly below the caption bar.
 * 3. Attaches three child SurfaceControls onto Task.mSurfaceControl:
 *    - a zero-buffer container layer backed by a real InputChannel + draining receiver (so touches
 *      on the caption bar / hang window are absorbed and cleanly transferable to TaskPositioner),
 *    - a BLAST caption layer rendering the native Nubia top bar (hidden in hang mode), and
 *    - a quarter-res BLAST border layer rendering the full-window hang border and drag/resize/close
 *      highlight borders.
 * 4. Dispatches maximize, minimize-to-icon, close, drag-to-move, and hang-mode drag / single-tap /
 *    double-tap directly from TaskTapPointerEventListener, with InputManagerService.transferTouchGesture
 *    fallback from the overlay InputChannel to TaskPositioner.
 */
class ManageFreeformCaptionHook : SystemServerHook {

    override val name: String = "FreeformServerCaption"

    private val overlays = ConcurrentHashMap<Int, CaptionOverlay>()
    private val loggedTasks = ConcurrentHashMap.newKeySet<String>()
    private val originalForceSupportCache = ConcurrentHashMap<String, Boolean>()

    // Reflection handles
    private var isForceSupportOriginInvoker: XposedInterface.Invoker<*, Method>? = null
    private var activityRecordInfoField: Field? = null
    private var activityInfoResizeModeField: Field? = null
    private var activityRecordGetRootTaskMethod: Method? = null
    private var taskIdField: Field? = null
    private var taskSurfaceControlField: Field? = null
    private var taskAtmServiceField: Field? = null
    private var atmContextField: Field? = null
    private var atmWindowManagerField: Field? = null
    private var taskTopRunningMethod: Method? = null
    private var taskTopNonFinishingMethod: Method? = null
    private var taskTopVisibleAppMainWindowMethod: Method? = null
    private var taskInFreeformMethod: Method? = null
    private var taskIsWrMethod: Method? = null
    private var taskIsHideWrMethod: Method? = null
    private var taskGetBoundsMethod: Method? = null
    private var taskGetDimBoundsMethod: Method? = null
    private var taskGetDisplayIdMethod: Method? = null
    private var taskGetDisplayContentMethod: Method? = null
    private var taskGetRootTaskMethod: Method? = null
    private var taskGetTaskDescriptionMethod: Method? = null
    private var taskToggleToIconMethod: Method? = null
    private var taskTouchAnimationMethod: Method? = null
    private var taskMakeSurfaceMethod: Method? = null
    private var taskIsNormalToHangAnimMethod: Method? = null
    private var taskIsFullscreenAnimMethod: Method? = null
    private var taskGetSyncTransactionMethod: Method? = null
    private var taskGetPendingTransactionMethod: Method? = null
    private var taskDescGetStatusBarColorMethod: Method? = null
    private var taskDescGetBackgroundColorMethod: Method? = null
    private var atmSetFocusedTaskMethod: Method? = null
    private var dcCurrentFocusField: Field? = null

    private var modifierGetCaptionHeightMethod: Method? = null
    private var modifierIsHangTaskMethod: Method? = null
    private var modifierGetWrGlobalScaleTaskMethod: Method? = null
    private var modifierConvertFrameToSurfaceMethod: Method? = null
    private var modifierPerformExitHangMethod: Method? = null
    private var modifierMinBtnStartField: Field? = null
    private var modifierMinBtnEndField: Field? = null
    private var modifierCornerRadiusField: Field? = null
    private var modifierLayoutPixField: Field? = null
    private var captionUsePixField: Field? = null
    private var mfvSysResourceClass: Class<*>? = null

    private var windowStateTaskMethod: Method? = null
    private var windowStateClientField: Field? = null
    private var windowStateAttrsField: Field? = null
    private var windowStateIsChildField: Field? = null

    private var clientFramesDisplayField: Field? = null
    private var clientFramesParentField: Field? = null
    private var clientFramesFrameField: Field? = null

    private var launchActivityItemClass: Class<*>? = null
    private var launchItemInfoField: Field? = null
    private var launchItemIntentField: Field? = null

    private var tapListenerServiceField: Field? = null
    private var tapListenerDisplayContentField: Field? = null
    private var tapListenerToggleFullscreenMethod: Method? = null
    private var tapListenerMoveToBackMethod: Method? = null
    private var wmsGlobalLockField: Field? = null
    private var wmsAtmServiceField: Field? = null
    private var wmsHandlerField: Field? = null
    private var wmsAnimationHandlerField: Field? = null
    private var wmsAnimatorField: Field? = null
    private var animatorGetChoreographerMethod: Method? = null
    private var wmsInputManagerField: Field? = null
    private var wmsPositioningControllerField: Field? = null
    private var imsCreateInputChannelMethod: Method? = null
    private var imsRemoveInputChannelMethod: Method? = null
    private var inputChannelGetTokenMethod: Method? = null
    private var inputChannelDisposeMethod: Method? = null
    private var simpleReceiverCtor: Constructor<*>? = null
    private var simpleReceiverListenerClass: Class<*>? = null
    private var simpleReceiverDisposeMethod: Method? = null
    private var posCtrlStartMovingTaskMethod: Method? = null
    private var dcGetVisibleWrTasksMethod: Method? = null

    private var blastQueueCtor: Constructor<*>? = null
    private var blastQueueUpdateMethod: Method? = null
    private var blastQueueCreateSurfaceMethod: Method? = null
    private var blastQueueDestroyMethod: Method? = null

    private var scBuilderSetParentMethod: Method? = null
    private var scBuilderSetContainerLayerMethod: Method? = null
    private var scBuilderSetBlastLayerMethod: Method? = null
    private var scBuilderSetFormatMethod: Method? = null
    private var scBuilderSetNameMethod: Method? = null
    private var scBuilderSetCallsiteMethod: Method? = null
    private var scBuilderBuildMethod: Method? = null
    private var scTxSetInputWindowInfoMethod: Method? = null
    private var scTxSetCropRectMethod: Method? = null
    private var scTxSetMatrixMethod: Method? = null

    private var inputAppHandleCtor: Constructor<*>? = null
    private var inputWindowHandleCtor: Constructor<*>? = null
    private var iwhTokenField: Field? = null
    private var iwhDispatchingTimeoutField: Field? = null
    private var iwhReplaceTouchableWithCropField: Field? = null
    private var iwhNameField: Field? = null
    private var iwhLayoutParamsTypeField: Field? = null
    private var iwhOwnerPidField: Field? = null
    private var iwhOwnerUidField: Field? = null
    private var iwhInputConfigField: Field? = null
    private var iwhScaleFactorField: Field? = null

    // Native androidzte drawable IDs resolved once from android.mifavor.MFVSysResource
    private var resMaxLight: Int = 0
    private var resMinLight: Int = 0
    private var resCloseLight: Int = 0
    private var resMaxDark: Int = 0
    private var resMinDark: Int = 0
    private var resCloseDark: Int = 0
    private var resRegionLight: Int = 0
    private var resRegionLightFocused: Int = 0
    private var resRegionDark: Int = 0
    private var resRegionDarkFocused: Int = 0

    // Pointer tracking state (serialized on display pointer event thread)
    private enum class TouchZone {
        NONE,
        BUTTON_MAXIMIZE,
        BUTTON_MINIMIZE,
        BUTTON_CLOSE,
        CAPTION_DRAG,
        HANG_WINDOW,
    }

    private enum class BorderHighlight {
        NONE,
        NORMAL,
        HANG,
        DRAG,
        HANG_CLOSE,
    }

    private var activeTaskRef: WeakReference<Any>? = null
    @Volatile
    private var activeTaskId: Int = -1
    private var activeZone: TouchZone = TouchZone.NONE
    private var downX: Float = 0f
    private var downY: Float = 0f
    private var downRawX: Float = 0f
    private var downRawY: Float = 0f
    private var dragStarted: Boolean = false
    @Volatile
    private var lastDraggingTaskId: Int = -1
    private var lastHangTapTimeMs: Long = 0L
    private var lastHangTapTaskId: Int = -1
    private var hangDoubleTapArmed: Boolean = false
    @Volatile
    private var pendingSingleTapExit: Runnable? = null
    @Volatile
    private var lastWmsHandler: Handler? = null

    override fun hook(context: SystemServerHookContext) {
        val cl = context.classLoader
        val windowReplyUtilsClass = Class.forName("android.app.WindowReplyUtils", false, cl)
        val tdaMifavorClass = Class.forName("com.android.server.wm.TaskDisplayAreaMifavor", false, cl)
        val modifierClass = Class.forName("com.android.server.wm.TaskLaunchParamsModifierMifavor", false, cl)
        val positionerMifavorClass = Class.forName("com.android.server.wm.TaskPositionerMifavor", false, cl)
        val taskClass = Class.forName("com.android.server.wm.Task", false, cl)
        val windowContainerClass = Class.forName("com.android.server.wm.WindowContainer", false, cl)
        val activityRecordClass = Class.forName("com.android.server.wm.ActivityRecord", false, cl)
        val atmClass = Class.forName("com.android.server.wm.ActivityTaskManagerService", false, cl)
        val wmsClass = Class.forName("com.android.server.wm.WindowManagerService", false, cl)
        val imsClass = Class.forName("com.android.server.input.InputManagerService", false, cl)
        val posCtrlClass = Class.forName("com.android.server.wm.TaskPositioningController", false, cl)
        val displayContentClass = Class.forName("com.android.server.wm.DisplayContent", false, cl)
        val displayPolicyClass = Class.forName("com.android.server.wm.DisplayPolicy", false, cl)
        val windowStateClass = Class.forName("com.android.server.wm.WindowState", false, cl)
        val clientFramesClass = Class.forName("android.window.ClientWindowFrames", false, cl)
        val lifecycleMgrClass = Class.forName("com.android.server.wm.ClientLifecycleManager", false, cl)
        val appThreadClass = Class.forName("android.app.IApplicationThread", false, cl)
        val txItemClass = Class.forName("android.app.servertransaction.ClientTransactionItem", false, cl)
        val tapListenerClass = Class.forName("com.android.server.wm.TaskTapPointerEventListener", false, cl)
        val iWindowClass = Class.forName("android.view.IWindow", false, cl)

        cacheReflection(
            context = context,
            cl = cl,
            windowReplyUtilsClass = windowReplyUtilsClass,
            modifierClass = modifierClass,
            taskClass = taskClass,
            windowContainerClass = windowContainerClass,
            activityRecordClass = activityRecordClass,
            atmClass = atmClass,
            wmsClass = wmsClass,
            imsClass = imsClass,
            posCtrlClass = posCtrlClass,
            displayContentClass = displayContentClass,
            windowStateClass = windowStateClass,
            clientFramesClass = clientFramesClass,
            tapListenerClass = tapListenerClass,
            iWindowClass = iWindowClass,
        )

        hookSuppressClientWrFlag(
            context = context,
            tdaMifavorClass = tdaMifavorClass,
            activityRecordClass = activityRecordClass,
            lifecycleMgrClass = lifecycleMgrClass,
            appThreadClass = appThreadClass,
            txItemClass = txItemClass,
        )
        hookWindowFrameInset(
            context = context,
            windowStateClass = windowStateClass,
            clientFramesClass = clientFramesClass,
            displayPolicyClass = displayPolicyClass,
        )
        hookTaskOverlayLifecycle(
            context = context,
            taskClass = taskClass,
            tdaMifavorClass = tdaMifavorClass,
            modifierClass = modifierClass,
            positionerMifavorClass = positionerMifavorClass,
            activityRecordClass = activityRecordClass,
            displayContentClass = displayContentClass,
        )
        hookCaptionPointerEvents(
            context = context,
            tapListenerClass = tapListenerClass,
            displayContentClass = displayContentClass,
            imsClass = imsClass,
        )

        context.logI("hooked system_server managed freeform caption pipeline successfully")
    }

    override fun onUnload() {
        val pending = pendingSingleTapExit
        pendingSingleTapExit = null
        if (pending != null) {
            runCatching { lastWmsHandler?.removeCallbacks(pending) }
        }
        lastWmsHandler = null
        resetActivePointer()
        lastDraggingTaskId = -1
        originalForceSupportCache.clear()

        val snapshot = ArrayList(overlays.values)
        overlays.clear()
        if (snapshot.isEmpty()) {
            return
        }
        runCatching {
            SurfaceControl.Transaction().use { tx ->
                for (overlay in snapshot) {
                    overlay.destroy(tx)
                }
                tx.apply()
            }
        }.onFailure {
            for (overlay in snapshot) {
                runCatching { overlay.destroy(null) }
            }
        }
    }

    @SuppressLint("BlockedPrivateApi")
    private fun cacheReflection(
        context: SystemServerHookContext,
        cl: ClassLoader,
        windowReplyUtilsClass: Class<*>,
        modifierClass: Class<*>,
        taskClass: Class<*>,
        windowContainerClass: Class<*>,
        activityRecordClass: Class<*>,
        atmClass: Class<*>,
        wmsClass: Class<*>,
        imsClass: Class<*>,
        posCtrlClass: Class<*>,
        displayContentClass: Class<*>,
        windowStateClass: Class<*>,
        clientFramesClass: Class<*>,
        tapListenerClass: Class<*>,
        iWindowClass: Class<*>,
    ) {
        val isForceSupportMethod = windowReplyUtilsClass.getDeclaredMethod(
            "isForceSupportWhiteListForWR",
            String::class.java,
        )
        isForceSupportOriginInvoker = context.module
            .getInvoker(isForceSupportMethod)
            .setType(XposedInterface.Invoker.Type.ORIGIN)

        activityRecordInfoField = activityRecordClass.getField("info")
        activityInfoResizeModeField = ActivityInfo::class.java.getDeclaredField("resizeMode").apply {
            isAccessible = true
        }
        activityRecordGetRootTaskMethod = activityRecordClass.getMethod("getRootTask")

        taskIdField = taskClass.getField("mTaskId")
        taskSurfaceControlField = windowContainerClass.getDeclaredField("mSurfaceControl").apply {
            isAccessible = true
        }
        taskAtmServiceField = taskClass.getField("mAtmService")
        atmContextField = atmClass.getField("mContext")
        atmWindowManagerField = atmClass.getField("mWindowManager")
        taskTopRunningMethod = taskClass.getDeclaredMethod("topRunningActivityLocked")
        taskTopNonFinishingMethod = runCatching {
            taskClass.getMethod("getTopNonFinishingActivity")
        }.getOrNull()
        taskTopVisibleAppMainWindowMethod = taskClass.getMethod("getTopVisibleAppMainWindow")
        taskInFreeformMethod = taskClass.getMethod("inFreeformWindowingMode")
        taskIsWrMethod = taskClass.getDeclaredMethod("isWindowReplyTaskWr")
        taskIsHideWrMethod = runCatching {
            taskClass.getDeclaredMethod("isTaskHideWr")
        }.getOrNull()
        taskGetBoundsMethod = taskClass.getMethod("getBounds")
        taskGetDimBoundsMethod = taskClass.getMethod("getDimBounds", Rect::class.java)
        taskGetDisplayIdMethod = taskClass.getMethod("getDisplayId")
        taskGetDisplayContentMethod = runCatching {
            windowContainerClass.getMethod("getDisplayContent")
        }.getOrNull()
        taskGetRootTaskMethod = taskClass.getMethod("getRootTask")
        taskGetTaskDescriptionMethod = runCatching {
            taskClass.getMethod("getTaskDescription")
        }.getOrNull()
        taskToggleToIconMethod = taskClass.getDeclaredMethod("toggleFreeformToIconForWR")
        taskTouchAnimationMethod = runCatching {
            taskClass.getDeclaredMethod("touchTaskAnimation", Boolean::class.javaPrimitiveType)
        }.getOrNull()
        taskMakeSurfaceMethod = windowContainerClass.getDeclaredMethod("makeSurface").apply {
            isAccessible = true
        }
        taskIsNormalToHangAnimMethod = runCatching {
            taskClass.getDeclaredMethod("isAnimationNormalToHangWrStateRunning")
        }.getOrNull()
        taskIsFullscreenAnimMethod = runCatching {
            taskClass.getDeclaredMethod("isAnimationFreeformWrToFullscreenStateRunning")
        }.getOrNull()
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
        atmSetFocusedTaskMethod = runCatching {
            atmClass.getMethod("setFocusedTask", Int::class.javaPrimitiveType)
        }.getOrNull()
        dcCurrentFocusField = runCatching {
            displayContentClass.getField("mCurrentFocus")
        }.getOrNull()

        modifierGetCaptionHeightMethod = modifierClass.getDeclaredMethod("getCaptionHeightWR")
        modifierIsHangTaskMethod = modifierClass.getDeclaredMethod(
            "isWindowReplyStateHang",
            Context::class.java,
            taskClass,
        )
        modifierGetWrGlobalScaleTaskMethod = modifierClass.getDeclaredMethod(
            "getWrGlobalScale",
            Context::class.java,
            taskClass,
        )
        modifierConvertFrameToSurfaceMethod = modifierClass.getDeclaredMethod(
            "convertRectFromFrameToSurface",
            Context::class.java,
            Rect::class.java,
            Float::class.javaPrimitiveType,
        )
        modifierPerformExitHangMethod = runCatching {
            modifierClass.getDeclaredMethod(
                "performExitHangForWr",
                Context::class.java,
                activityRecordClass,
                wmsClass,
            )
        }.getOrNull()
        modifierMinBtnStartField = runCatching {
            modifierClass.getDeclaredField("USED_CAPTION_MIN_BUTTON_START_PIX").apply { isAccessible = true }
        }.getOrNull()
        modifierMinBtnEndField = runCatching {
            modifierClass.getDeclaredField("USED_CAPTION_MIN_BUTTON_END_PIX").apply { isAccessible = true }
        }.getOrNull()
        modifierCornerRadiusField = runCatching {
            modifierClass.getDeclaredField("USED_CAPTION_CORNER_RADIUS_PIX").apply { isAccessible = true }
        }.getOrNull()
        modifierLayoutPixField = runCatching {
            modifierClass.getDeclaredField("USED_CAPTION_LAYOUT_PIX").apply { isAccessible = true }
        }.getOrNull()
        captionUsePixField = runCatching {
            windowReplyUtilsClass.getField("CAPTION_USE_PIX_WR")
        }.getOrNull()

        windowStateTaskMethod = windowStateClass.getMethod("getTask")
        windowStateClientField = windowStateClass.getDeclaredField("mClient").apply { isAccessible = true }
        windowStateAttrsField = windowStateClass.getDeclaredField("mAttrs").apply { isAccessible = true }
        windowStateIsChildField = windowStateClass.getDeclaredField("mIsChildWindow").apply { isAccessible = true }

        clientFramesDisplayField = clientFramesClass.getField("displayFrame")
        clientFramesParentField = clientFramesClass.getField("parentFrame")
        clientFramesFrameField = clientFramesClass.getField("frame")

        launchActivityItemClass = runCatching {
            Class.forName("android.app.servertransaction.LaunchActivityItem", false, cl)
        }.getOrNull()
        launchItemInfoField = launchActivityItemClass?.let { cls ->
            runCatching { cls.getDeclaredField("mInfo").apply { isAccessible = true } }.getOrNull()
        }
        launchItemIntentField = launchActivityItemClass?.let { cls ->
            runCatching { cls.getDeclaredField("mIntent").apply { isAccessible = true } }.getOrNull()
        }

        tapListenerServiceField = tapListenerClass.getDeclaredField("mService").apply { isAccessible = true }
        tapListenerDisplayContentField = tapListenerClass.getDeclaredField("mDisplayContent").apply {
            isAccessible = true
        }
        tapListenerToggleFullscreenMethod = tapListenerClass.getDeclaredMethod(
            "toggleSwitchFromFreeformWrtoFullScreenForTap",
            taskClass,
        ).apply { isAccessible = true }
        tapListenerMoveToBackMethod = tapListenerClass.getDeclaredMethod(
            "moveTaskToBackForTap",
            taskClass,
        ).apply { isAccessible = true }

        wmsGlobalLockField = wmsClass.getField("mGlobalLock")
        wmsAtmServiceField = wmsClass.getField("mAtmService")
        wmsHandlerField = wmsClass.getField("mH")
        wmsAnimationHandlerField = wmsClass.getField("mAnimationHandler")
        wmsAnimatorField = wmsClass.getField("mAnimator")
        val animatorClass = Class.forName("com.android.server.wm.WindowAnimator", false, cl)
        animatorGetChoreographerMethod = animatorClass.getDeclaredMethod("getChoreographer").apply {
            isAccessible = true
        }
        wmsInputManagerField = wmsClass.getField("mInputManager")
        wmsPositioningControllerField = wmsClass.getField("mTaskPositioningController")

        imsCreateInputChannelMethod = imsClass.getDeclaredMethod("createInputChannel", String::class.java)
        imsRemoveInputChannelMethod = imsClass.getDeclaredMethod("removeInputChannel", IBinder::class.java)

        val inputChannelClass = Class.forName("android.view.InputChannel", false, cl)
        inputChannelGetTokenMethod = inputChannelClass.getMethod("getToken")
        inputChannelDisposeMethod = inputChannelClass.getMethod("dispose")

        val simpleReceiverClass = Class.forName(
            "android.view.BatchedInputEventReceiver\$SimpleBatchedInputEventReceiver",
            false,
            cl,
        )
        val listenerInterface = Class.forName(
            "android.view.BatchedInputEventReceiver\$SimpleBatchedInputEventReceiver\$InputEventListener",
            false,
            cl,
        )
        simpleReceiverListenerClass = listenerInterface
        simpleReceiverCtor = simpleReceiverClass.getDeclaredConstructor(
            inputChannelClass,
            Looper::class.java,
            Choreographer::class.java,
            listenerInterface,
        )
        simpleReceiverDisposeMethod = simpleReceiverClass.getMethod("dispose")

        posCtrlStartMovingTaskMethod = posCtrlClass.getDeclaredMethod(
            "startMovingTask",
            iWindowClass,
            Float::class.javaPrimitiveType,
            Float::class.javaPrimitiveType,
        ).apply { isAccessible = true }
        dcGetVisibleWrTasksMethod = displayContentClass.getDeclaredMethod(
            "getFreeformRootTasksVisibleListWrForMulti",
        ).apply { isAccessible = true }

        val blastClass = Class.forName("android.graphics.BLASTBufferQueue", false, cl)
        blastQueueCtor = blastClass.getDeclaredConstructor(
            String::class.java,
            Boolean::class.javaPrimitiveType,
        )
        blastQueueUpdateMethod = blastClass.getDeclaredMethod(
            "update",
            SurfaceControl::class.java,
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
        )
        blastQueueCreateSurfaceMethod = blastClass.getDeclaredMethod("createSurface")
        blastQueueDestroyMethod = blastClass.getDeclaredMethod("destroy")

        val scBuilderClass = SurfaceControl.Builder::class.java
        scBuilderSetParentMethod = scBuilderClass.getMethod("setParent", SurfaceControl::class.java)
        scBuilderSetContainerLayerMethod = scBuilderClass.getMethod("setContainerLayer")
        scBuilderSetBlastLayerMethod = scBuilderClass.getMethod("setBLASTLayer")
        scBuilderSetFormatMethod = scBuilderClass.getMethod("setFormat", Int::class.javaPrimitiveType)
        scBuilderSetNameMethod = scBuilderClass.getMethod("setName", String::class.java)
        scBuilderSetCallsiteMethod = scBuilderClass.getMethod("setCallsite", String::class.java)
        scBuilderBuildMethod = scBuilderClass.getMethod("build")

        val iwhClass = Class.forName("android.view.InputWindowHandle", false, cl)
        val iahClass = Class.forName("android.view.InputApplicationHandle", false, cl)
        scTxSetInputWindowInfoMethod = SurfaceControl.Transaction::class.java.getMethod(
            "setInputWindowInfo",
            SurfaceControl::class.java,
            iwhClass,
        )
        scTxSetCropRectMethod = SurfaceControl.Transaction::class.java.getMethod(
            "setCrop",
            SurfaceControl::class.java,
            Rect::class.java,
        )
        scTxSetMatrixMethod = SurfaceControl.Transaction::class.java.getMethod(
            "setMatrix",
            SurfaceControl::class.java,
            Float::class.javaPrimitiveType,
            Float::class.javaPrimitiveType,
            Float::class.javaPrimitiveType,
            Float::class.javaPrimitiveType,
        )
        inputAppHandleCtor = iahClass.getDeclaredConstructor(
            IBinder::class.java,
            String::class.java,
            Long::class.javaPrimitiveType,
        )
        inputWindowHandleCtor = iwhClass.getDeclaredConstructor(iahClass, Int::class.javaPrimitiveType)
        iwhTokenField = iwhClass.getField("token")
        iwhDispatchingTimeoutField = iwhClass.getField("dispatchingTimeoutMillis")
        iwhReplaceTouchableWithCropField = iwhClass.getField("replaceTouchableRegionWithCrop")
        iwhNameField = iwhClass.getField("name")
        iwhLayoutParamsTypeField = iwhClass.getField("layoutParamsType")
        iwhOwnerPidField = iwhClass.getField("ownerPid")
        iwhOwnerUidField = iwhClass.getField("ownerUid")
        iwhInputConfigField = iwhClass.getField("inputConfig")
        iwhScaleFactorField = runCatching { iwhClass.getField("scaleFactor") }.getOrNull()

        runCatching {
            val resClass = Class.forName("android.mifavor.MFVSysResource", false, cl)
            mfvSysResourceClass = resClass
            resMaxLight = resClass.getField("drawable_decor_maximize_button_wr").getInt(null)
            resMinLight = resClass.getField("drawable_decor_minimize_button_wr").getInt(null)
            resCloseLight = resClass.getField("drawable_decor_close_button_wr").getInt(null)
            resMaxDark = resClass.getField("drawable_decor_maximize_button_dark_wr").getInt(null)
            resMinDark = resClass.getField("drawable_decor_minimize_button_dark_wr").getInt(null)
            resCloseDark = resClass.getField("drawable_decor_close_button_dark_wr").getInt(null)
            resRegionLight = runCatching {
                resClass.getField("drawable_decor_caption_title_wr_region").getInt(null)
            }.getOrDefault(0)
            resRegionLightFocused = runCatching {
                resClass.getField("drawable_decor_caption_title_wr_region_focused").getInt(null)
            }.getOrDefault(0)
            resRegionDark = runCatching {
                resClass.getField("drawable_decor_caption_title_wr_region_dark").getInt(null)
            }.getOrDefault(0)
            resRegionDarkFocused = runCatching {
                resClass.getField("drawable_decor_caption_title_wr_region_dark_focused").getInt(null)
            }.getOrDefault(0)
        }.onFailure { tr ->
            context.logW("unable to resolve MFVSysResource drawables; using vector canvas fallback", tr)
        }
    }

    private fun hookSuppressClientWrFlag(
        context: SystemServerHookContext,
        tdaMifavorClass: Class<*>,
        activityRecordClass: Class<*>,
        lifecycleMgrClass: Class<*>,
        appThreadClass: Class<*>,
        txItemClass: Class<*>,
    ) {
        val scheduleLockedMethod = tdaMifavorClass.getDeclaredMethod(
            "scheduleActivityWindowReplyStateChangeLocked",
            activityRecordClass,
            Boolean::class.javaPrimitiveType,
        )
        context.hookMethod(
            executable = scheduleLockedMethod,
            localId = "wm_wr_suppress_client_state_change",
            hooker = XposedInterface.Hooker { chain ->
                if (!isEnabled(context)) {
                    return@Hooker chain.proceed()
                }
                val isEnteringWr = (chain.getArg(1) as? Boolean) ?: false
                if (!isEnteringWr) {
                    return@Hooker chain.proceed()
                }
                val activityRecord = chain.getArg(0)
                if (isManagedActivity(context, activityRecord)) {
                    logOnce(context, activityRecord, "suppressed client _WindowReply state push")
                    return@Hooker false
                }
                chain.proceed()
            },
        )

        deoptimizeQuietly(
            context,
            tdaMifavorClass,
            "scheduleActivityWindowReplyStateChange",
            activityRecordClass,
            Boolean::class.javaPrimitiveType!!,
        )
        deoptimizeQuietly(
            context,
            tdaMifavorClass,
            "addWRIntentId_WindowReply",
            activityRecordClass,
        )

        val itemArrayClass = java.lang.reflect.Array.newInstance(txItemClass, 0).javaClass
        val scheduleItemsMethod = lifecycleMgrClass.getDeclaredMethod(
            "scheduleTransactionItems",
            appThreadClass,
            Boolean::class.javaPrimitiveType,
            itemArrayClass,
        )
        context.hookMethod(
            executable = scheduleItemsMethod,
            localId = "wm_wr_strip_launch_item_intent",
            hooker = XposedInterface.Hooker { chain ->
                if (isEnabled(context)) {
                    val items = chain.getArg(2) as? Array<*>
                    val launchClass = launchActivityItemClass
                    if (items != null && launchClass != null) {
                        for (item in items) {
                            if (item != null && launchClass.isInstance(item)) {
                                stripLaunchItemWrIdentifierIfManaged(context, item)
                            }
                        }
                    }
                }
                chain.proceed()
            },
        )
    }

    private fun stripLaunchItemWrIdentifierIfManaged(
        context: SystemServerHookContext,
        launchItem: Any,
    ) {
        runCatching {
            val intent = launchItemIntentField?.get(launchItem) as? Intent ?: return
            val id = intent.identifier ?: return
            if (!id.endsWith(WR_SUFFIX)) return
            val info = launchItemInfoField?.get(launchItem) as? ActivityInfo ?: return
            if (!isManagedActivityInfo(context, info)) return
            intent.identifier = id.removeSuffix(WR_SUFFIX).ifEmpty { null }
            if (loggedTasks.add("launch:${info.packageName}")) {
                context.logI("stripped client LaunchActivityItem _WindowReply identifier for ${info.packageName}")
            }
        }
    }

    private fun hookWindowFrameInset(
        context: SystemServerHookContext,
        windowStateClass: Class<*>,
        clientFramesClass: Class<*>,
        displayPolicyClass: Class<*>,
    ) {
        val setFramesMethod = windowStateClass.getDeclaredMethod(
            "setFrames",
            clientFramesClass,
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
        )
        context.hookMethod(
            executable = setFramesMethod,
            localId = "wm_ws_reserve_server_caption_inset",
            hooker = XposedInterface.Hooker { chain ->
                if (isEnabled(context)) {
                    val ws = chain.thisObject
                    val frames = chain.getArg(0)
                    if (ws != null && frames != null) {
                        adjustWindowFramesForCaption(context, ws, frames)
                    }
                }
                chain.proceed()
            },
        )

        runCatching {
            val displayFramesClass = Class.forName(
                "com.android.server.wm.DisplayFrames",
                false,
                context.classLoader,
            )
            deoptimizeQuietly(
                context,
                displayPolicyClass,
                "layoutWindowLw",
                windowStateClass,
                windowStateClass,
                displayFramesClass,
            )
        }
    }

    private fun adjustWindowFramesForCaption(
        context: SystemServerHookContext,
        windowState: Any,
        clientFrames: Any,
    ) {
        runCatching {
            val isChild = (windowStateIsChildField?.getBoolean(windowState)) ?: false
            if (isChild) return
            val attrs = windowStateAttrsField?.get(windowState) as? WindowManager.LayoutParams ?: return
            if (attrs.type < WindowManager.LayoutParams.FIRST_APPLICATION_WINDOW ||
                attrs.type > WindowManager.LayoutParams.LAST_APPLICATION_WINDOW
            ) {
                return
            }
            val task = windowStateTaskMethod?.invoke(windowState) ?: return
            val rootTask = taskGetRootTaskMethod?.invoke(task) ?: task
            if (!isTaskActiveManagedWr(context, rootTask)) return
            val taskId = taskIdField?.getInt(rootTask) ?: -1
            if (isTaskFullscreenAnimRunning(rootTask) || overlays[taskId]?.fullscreenAnimActive == true) {
                return
            }

            // Reserve the top caption strip in BOTH normal and hang modes so the app window
            // always stays at exact fullscreen aspect ratio (no top/bottom black bars in hang mode;
            // in hang mode the empty top strip is cropped off via Task.mSurfaceControl).
            val taskBounds = taskGetBoundsMethod?.invoke(rootTask) as? Rect ?: return
            val ctx = getTaskContext(rootTask)
            val captionH = if (ctx != null) {
                getEffectiveCaptionHeightPx(context, ctx, rootTask, taskBounds)
            } else {
                getCaptionHeightPx()
            }
            if (taskBounds.isEmpty || taskBounds.height() <= captionH) return
            val contentTop = taskBounds.top + captionH

            val displayFrame = clientFramesDisplayField?.get(clientFrames) as? Rect
            val parentFrame = clientFramesParentField?.get(clientFrames) as? Rect
            val frame = clientFramesFrameField?.get(clientFrames) as? Rect

            if (displayFrame != null && displayFrame.top < contentTop) {
                displayFrame.top = contentTop
                if (displayFrame.bottom < displayFrame.top) {
                    displayFrame.bottom = taskBounds.bottom
                }
            }
            if (parentFrame != null && parentFrame.top < contentTop) {
                parentFrame.top = contentTop
                if (parentFrame.bottom < parentFrame.top) {
                    parentFrame.bottom = taskBounds.bottom
                }
            }
            if (frame != null && frame.top < contentTop) {
                frame.top = contentTop
                if (frame.bottom < frame.top) {
                    frame.bottom = taskBounds.bottom
                }
            }
        }
    }

    private fun hookTaskOverlayLifecycle(
        context: SystemServerHookContext,
        taskClass: Class<*>,
        tdaMifavorClass: Class<*>,
        modifierClass: Class<*>,
        positionerMifavorClass: Class<*>,
        activityRecordClass: Class<*>,
        displayContentClass: Class<*>,
    ) {
        val updateMatrixMethod = taskClass.getDeclaredMethod(
            "updateSurfaceMatrixWR",
            SurfaceControl.Transaction::class.java,
        )
        context.hookMethod(
            executable = updateMatrixMethod,
            localId = "wm_task_sync_server_caption_overlay",
            hooker = XposedInterface.Hooker { chain ->
                val result = chain.proceed()
                val task = chain.thisObject ?: return@Hooker result
                val tx = chain.getArg(0) as? SurfaceControl.Transaction ?: return@Hooker result
                runCatching {
                    syncTaskOverlay(context, task, tx, forceHang = null)
                }.onFailure { tr ->
                    context.logW("failed to sync server caption overlay", tr)
                }
                result
            },
        )

        // Instant Normal <-> Hang overlay switch when freeform mode state changes
        val setModeStateMethod = taskClass.getDeclaredMethod(
            "setFreeformModeStateWR",
            Int::class.javaPrimitiveType,
        )
        context.hookMethod(
            executable = setModeStateMethod,
            localId = "wm_task_sync_freeform_mode_state",
            hooker = XposedInterface.Hooker { chain ->
                val result = chain.proceed()
                val task = chain.thisObject ?: return@Hooker result
                val state = (chain.getArg(0) as? Int) ?: 0
                runCatching {
                    syncTaskOverlayImmediate(context, task, forceHang = (state == 1))
                }.onFailure { tr ->
                    context.logW("failed to sync overlay on setFreeformModeStateWR($state)", tr)
                }
                result
            },
        )

        // Hide top caption immediately at frame 0 of normal -> hang shrink animation
        val startAnimNormalToHangMethod = runCatching {
            taskClass.getDeclaredMethod(
                "startAnimationNormalToHangWrState",
                Rect::class.java,
                Rect::class.java,
                Float::class.javaPrimitiveType,
                Float::class.javaPrimitiveType,
            )
        }.getOrNull()
        if (startAnimNormalToHangMethod != null) {
            context.hookMethod(
                executable = startAnimNormalToHangMethod,
                localId = "wm_task_anim_normal_to_hang_overlay",
                hooker = XposedInterface.Hooker { chain ->
                    val task = chain.thisObject
                    if (task != null) {
                        runCatching {
                            syncTaskOverlayImmediate(context, task, forceHang = true)
                        }
                    }
                    chain.proceed()
                },
            )
        }

        // Drag / resize / hang-close highlight border hooks
        val dragForegroundMethod = positionerMifavorClass.getDeclaredMethod(
            "activityWindowReplyDragForegroundStateChangeLocked",
            activityRecordClass,
            Boolean::class.javaPrimitiveType,
        )
        context.hookMethod(
            executable = dragForegroundMethod,
            localId = "wm_pos_drag_highlight_border",
            hooker = XposedInterface.Hooker { chain ->
                if (isEnabled(context)) {
                    val ar = chain.getArg(0)
                    val active = (chain.getArg(1) as? Boolean) ?: false
                    if (isManagedActivity(context, ar)) {
                        updateHighlightForActivity(context, ar, isHangClose = false, active = active)
                        return@Hooker true
                    }
                }
                chain.proceed()
            },
        )

        val hangCloseForegroundMethod = positionerMifavorClass.getDeclaredMethod(
            "activityWindowReplyHangCloseForegroundStateChangeLocked",
            activityRecordClass,
            Boolean::class.javaPrimitiveType,
        )
        context.hookMethod(
            executable = hangCloseForegroundMethod,
            localId = "wm_pos_hang_close_highlight_border",
            hooker = XposedInterface.Hooker { chain ->
                if (isEnabled(context)) {
                    val ar = chain.getArg(0)
                    val active = (chain.getArg(1) as? Boolean) ?: false
                    if (isManagedActivity(context, ar)) {
                        updateHighlightForActivity(context, ar, isHangClose = true, active = active)
                        return@Hooker true
                    }
                }
                chain.proceed()
            },
        )

        // Hide top caption & borders immediately during freeform -> fullscreen zoom animation
        val fullscreenAnimStateMethod = runCatching {
            tdaMifavorClass.getDeclaredMethod(
                "updateActivityFreeformWrToFullscreenAnimationStateChangedLocked",
                activityRecordClass,
                Boolean::class.javaPrimitiveType,
            )
        }.getOrNull()
        if (fullscreenAnimStateMethod != null) {
            context.hookMethod(
                executable = fullscreenAnimStateMethod,
                localId = "wm_tda_fullscreen_anim_overlay_state",
                hooker = XposedInterface.Hooker { chain ->
                    if (isEnabled(context)) {
                        val ar = chain.getArg(0)
                        val isDoing = (chain.getArg(1) as? Boolean) ?: false
                        if (isManagedActivity(context, ar)) {
                            updateFullscreenAnimForActivity(context, ar, isDoing)
                            return@Hooker true
                        }
                    }
                    chain.proceed()
                },
            )
            deoptimizeQuietly(
                context,
                tdaMifavorClass,
                "updateActivityFreeformWrToFullscreenAnimationStateChanged",
                activityRecordClass,
                Boolean::class.javaPrimitiveType!!,
            )
        }

        // Sync caption drag-handle focused/unfocused style immediately on focus changes
        val updateFocusedWindowMethod = runCatching {
            displayContentClass.getDeclaredMethod(
                "updateFocusedWindowLocked",
                Int::class.javaPrimitiveType,
                Boolean::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
            )
        }.getOrNull()
        if (updateFocusedWindowMethod != null) {
            context.hookMethod(
                executable = updateFocusedWindowMethod,
                localId = "wm_dc_sync_caption_focus_state",
                hooker = XposedInterface.Hooker { chain ->
                    val changed = (chain.proceed() as? Boolean) ?: false
                    if (changed && isEnabled(context) && overlays.isNotEmpty()) {
                        val dc = chain.thisObject
                        if (dc != null) {
                            runCatching { syncOverlaysFocusState(context, dc) }
                        }
                    }
                    changed
                },
            )
        }

        val removeImmediatelyMethod = taskClass.getDeclaredMethod(
            "removeImmediately",
            String::class.java,
        )
        context.hookMethod(
            executable = removeImmediatelyMethod,
            localId = "wm_task_release_server_caption_overlay",
            hooker = XposedInterface.Hooker { chain ->
                val task = chain.thisObject
                if (task != null) {
                    val taskId = runCatching { taskIdField?.getInt(task) }.getOrNull()
                    if (taskId != null) {
                        removeOverlayImmediate(taskId)
                    }
                }
                chain.proceed()
            },
        )

        deoptimizeQuietly(context, taskClass, "updateSurfaceMatrixWR")
        deoptimizeQuietly(context, taskClass, "removeImmediately")
        deoptimizeQuietly(
            context,
            taskClass,
            "doAnimationNormalToHangWrState",
            Rect::class.java,
            Rect::class.java,
            Float::class.javaPrimitiveType!!,
            Float::class.javaPrimitiveType!!,
            Float::class.javaPrimitiveType!!,
        )
        deoptimizeQuietly(
            context,
            taskClass,
            "doAnimationHangToNormalWrState",
            Rect::class.java,
            Rect::class.java,
            Float::class.javaPrimitiveType!!,
            Float::class.javaPrimitiveType!!,
            Float::class.javaPrimitiveType!!,
        )
        deoptimizeQuietly(
            context,
            modifierClass,
            "setWindowReplyStateToHangMultiForUpdateTaskAll",
            Context::class.java,
            taskClass,
        )
        deoptimizeQuietly(
            context,
            modifierClass,
            "setWrGlobalScaleMultiForUpdateTaskAll",
            Context::class.java,
            Float::class.javaPrimitiveType!!,
            taskClass,
        )
        deoptimizeQuietly(
            context,
            positionerMifavorClass,
            "activityWindowReplyDragForegroundStateChange",
            activityRecordClass,
            Boolean::class.javaPrimitiveType!!,
        )
        deoptimizeQuietly(
            context,
            positionerMifavorClass,
            "activityWindowReplyHangCloseForegroundStateChange",
            activityRecordClass,
            Boolean::class.javaPrimitiveType!!,
        )
    }

    private fun updateFullscreenAnimForActivity(
        context: SystemServerHookContext,
        activityRecord: Any?,
        isDoing: Boolean,
    ) {
        runCatching {
            val rootTask = activityRecordGetRootTaskMethod?.invoke(activityRecord) ?: return
            val taskId = taskIdField?.getInt(rootTask) ?: return
            val overlay = overlays[taskId] ?: return
            overlay.fullscreenAnimActive = isDoing
            syncTaskOverlayImmediate(context, rootTask, forceHang = null)
        }
    }

    private fun syncOverlaysFocusState(
        context: SystemServerHookContext,
        displayContent: Any,
    ) {
        val visibleTasks = dcGetVisibleWrTasksMethod?.invoke(displayContent) as? List<*> ?: return
        for (rawTask in visibleTasks) {
            val rootTask = rawTask ?: continue
            val taskId = taskIdField?.getInt(rootTask) ?: continue
            val overlay = overlays[taskId] ?: continue
            val focused = isTaskFocused(rootTask)
            if (overlay.lastCaptionFocused != focused) {
                syncTaskOverlayImmediate(context, rootTask, forceHang = null)
            }
        }
    }

    private fun updateHighlightForActivity(
        context: SystemServerHookContext,
        activityRecord: Any?,
        isHangClose: Boolean,
        active: Boolean,
    ) {
        runCatching {
            val rootTask = activityRecordGetRootTaskMethod?.invoke(activityRecord) ?: return
            val taskId = taskIdField?.getInt(rootTask) ?: return
            val overlay = overlays[taskId] ?: return
            if (isHangClose) {
                overlay.hangCloseActive = active
            } else {
                overlay.dragHighlightActive = active
            }
            syncTaskOverlayImmediate(context, rootTask, forceHang = null)
        }
    }

    private fun syncTaskOverlayImmediate(
        context: SystemServerHookContext,
        task: Any,
        forceHang: Boolean?,
    ) {
        val rootTask = taskGetRootTaskMethod?.invoke(task) ?: task
        SurfaceControl.Transaction().use { immediateTx ->
            val transactions = ArrayList<SurfaceControl.Transaction>(3)
            transactions.add(immediateTx)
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
            syncTaskOverlayMulti(context, rootTask, transactions, forceHang)
            immediateTx.apply()
        }
    }

    private fun syncTaskOverlay(
        context: SystemServerHookContext,
        task: Any,
        tx: SurfaceControl.Transaction,
        forceHang: Boolean?,
    ) {
        val rootTask = taskGetRootTaskMethod?.invoke(task) ?: task
        syncTaskOverlayMulti(context, rootTask, listOf(tx), forceHang)
    }

    private fun syncTaskOverlayMulti(
        context: SystemServerHookContext,
        rootTask: Any,
        transactions: List<SurfaceControl.Transaction>,
        forceHang: Boolean?,
    ) {
        val taskId = taskIdField?.getInt(rootTask) ?: return
        val taskSurface = taskSurfaceControlField?.get(rootTask) as? SurfaceControl

        if (!isEnabled(context) || taskSurface == null || !isTaskActiveManagedWr(context, rootTask)) {
            if (overlays.containsKey(taskId)) {
                removeOverlay(taskId, transactions.firstOrNull())
            }
            return
        }

        val ctx = getTaskContext(rootTask) ?: return
        val wms = getTaskWindowManager(rootTask) ?: return
        val bounds = taskGetBoundsMethod?.invoke(rootTask) as? Rect ?: return
        val width = bounds.width()
        val height = bounds.height()
        if (width <= 0 || height <= 0) {
            removeOverlay(taskId, transactions.firstOrNull())
            return
        }

        val isHang = forceHang ?: (isTaskInHangState(ctx, rootTask) || isTaskNormalToHangAnimRunning(rootTask))
        val isFullscreenAnim = isTaskFullscreenAnimRunning(rootTask)
        val captionH = getEffectiveCaptionHeightPx(context, ctx, rootTask, bounds).coerceAtMost(height)
        val displayId = (taskGetDisplayIdMethod?.invoke(rootTask) as? Int) ?: 0
        val isDarkMode = (ctx.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        val isFocused = isTaskFocused(rootTask)
        val captionBgColor = resolveCaptionBackgroundColor(rootTask, isDarkMode)

        val existing = overlays[taskId]
        val overlay = if (existing != null && existing.parentSurface === taskSurface && existing.isValid()) {
            existing
        } else {
            existing?.destroy(transactions.firstOrNull())
            createOverlay(rootTask, taskId, taskSurface, wms)?.also { created ->
                overlays[taskId] = created
            } ?: return
        }

        overlay.sync(
            ctx = ctx,
            transactions = transactions,
            width = width,
            height = height,
            captionHeight = captionH,
            displayId = displayId,
            isDarkMode = isDarkMode,
            isFocused = isFocused,
            captionBgColor = captionBgColor,
            isHang = isHang,
            isFullscreenAnim = isFullscreenAnim || overlay.fullscreenAnimActive,
        )
    }

    private fun createOverlay(
        task: Any,
        taskId: Int,
        parentSurface: SurfaceControl,
        wms: Any,
    ): CaptionOverlay? {
        val ims = wmsInputManagerField?.get(wms) ?: return null
        val animHandler = wmsAnimationHandlerField?.get(wms) as? Handler ?: return null
        val animator = wmsAnimatorField?.get(wms) ?: return null
        val choreographer = animatorGetChoreographerMethod?.invoke(animator) as? Choreographer ?: return null

        val rollback = ArrayList<() -> Unit>(10)
        fun abort(): CaptionOverlay? {
            for (i in rollback.lastIndex downTo 0) {
                runCatching { rollback[i].invoke() }
            }
            return null
        }

        try {
            // 1. Real InputChannel + draining receiver so InputDispatcher tracks touch gestures
            //    and TaskPositioningController can transferTouchGesture() to TaskPositioner!
            val inputChannel = imsCreateInputChannelMethod?.invoke(ims, "FuckAIOS-WrInput#$taskId") ?: return null
            val inputToken = inputChannelGetTokenMethod?.invoke(inputChannel) as? IBinder ?: run {
                runCatching { inputChannelDisposeMethod?.invoke(inputChannel) }
                return null
            }
            val listenerProxy = simpleReceiverListenerClass?.let { iface ->
                Proxy.newProxyInstance(iface.classLoader, arrayOf(iface)) { _, method, _ ->
                    if (method.name == "onInputEvent") true else null
                }
            }
            val inputReceiver = if (listenerProxy != null) {
                runCatching {
                    simpleReceiverCtor?.newInstance(inputChannel, animHandler.looper, choreographer, listenerProxy)
                }.getOrNull()
            } else {
                null
            }
            if (inputReceiver == null) {
                runCatching { imsRemoveInputChannelMethod?.invoke(ims, inputToken) }
                runCatching { inputChannelDisposeMethod?.invoke(inputChannel) }
                return null
            }
            rollback.add { disposeInputChannel(ims, animHandler, inputChannel, inputToken, inputReceiver) }

            // 2. Container layer for touch absorption (zero buffer, exact crop hit area)
            val inputBuilder = taskMakeSurfaceMethod?.invoke(task) ?: return abort()
            scBuilderSetParentMethod?.invoke(inputBuilder, parentSurface)
            scBuilderSetNameMethod?.invoke(inputBuilder, "FuckAIOS-WrInput#$taskId")
            scBuilderSetContainerLayerMethod?.invoke(inputBuilder)
            scBuilderSetCallsiteMethod?.invoke(inputBuilder, "FuckAIOS.ServerCaptionInput")
            val inputSc = scBuilderBuildMethod?.invoke(inputBuilder) as? SurfaceControl ?: return abort()
            rollback.add { inputSc.release() }

            // 3. BLAST layer for the top caption bar (normal mode only)
            val captionBuilder = taskMakeSurfaceMethod?.invoke(task) ?: return abort()
            scBuilderSetParentMethod?.invoke(captionBuilder, parentSurface)
            scBuilderSetNameMethod?.invoke(captionBuilder, "FuckAIOS-WrCaption#$taskId")
            scBuilderSetBlastLayerMethod?.invoke(captionBuilder)
            scBuilderSetFormatMethod?.invoke(captionBuilder, PixelFormat.TRANSLUCENT)
            scBuilderSetCallsiteMethod?.invoke(captionBuilder, "FuckAIOS.ServerCaptionVisual")
            val captionSc = scBuilderBuildMethod?.invoke(captionBuilder) as? SurfaceControl ?: return abort()
            rollback.add { captionSc.release() }

            val captionBbq = blastQueueCtor?.newInstance("FuckAIOS-WrCaption#$taskId", true) ?: return abort()
            rollback.add { blastQueueDestroyMethod?.invoke(captionBbq) }
            blastQueueUpdateMethod?.invoke(captionBbq, captionSc, 1, 1, PixelFormat.RGBA_8888)
            val captionSurface = blastQueueCreateSurfaceMethod?.invoke(captionBbq) as? Surface ?: return abort()
            rollback.add { captionSurface.release() }

            // 4. Container host + half-res BLAST layer for full-window borders (hang & drag/resize/close).
            //    Scaling is applied on borderContainerSc so BLASTBufferQueue's destinationFrame on borderSc
            //    can never overwrite our matrix back to identity!
            val borderHostBuilder = taskMakeSurfaceMethod?.invoke(task) ?: return abort()
            scBuilderSetParentMethod?.invoke(borderHostBuilder, parentSurface)
            scBuilderSetNameMethod?.invoke(borderHostBuilder, "FuckAIOS-WrBorderHost#$taskId")
            scBuilderSetContainerLayerMethod?.invoke(borderHostBuilder)
            scBuilderSetCallsiteMethod?.invoke(borderHostBuilder, "FuckAIOS.ServerBorderHost")
            val borderContainerSc = scBuilderBuildMethod?.invoke(borderHostBuilder) as? SurfaceControl
                ?: return abort()
            rollback.add { borderContainerSc.release() }

            val borderBuilder = taskMakeSurfaceMethod?.invoke(task) ?: return abort()
            scBuilderSetParentMethod?.invoke(borderBuilder, borderContainerSc)
            scBuilderSetNameMethod?.invoke(borderBuilder, "FuckAIOS-WrBorder#$taskId")
            scBuilderSetBlastLayerMethod?.invoke(borderBuilder)
            scBuilderSetFormatMethod?.invoke(borderBuilder, PixelFormat.TRANSLUCENT)
            scBuilderSetCallsiteMethod?.invoke(borderBuilder, "FuckAIOS.ServerBorderVisual")
            val borderSc = scBuilderBuildMethod?.invoke(borderBuilder) as? SurfaceControl ?: return abort()
            rollback.add { borderSc.release() }

            val borderBbq = blastQueueCtor?.newInstance("FuckAIOS-WrBorder#$taskId", true) ?: return abort()
            rollback.add { blastQueueDestroyMethod?.invoke(borderBbq) }
            blastQueueUpdateMethod?.invoke(borderBbq, borderSc, 1, 1, PixelFormat.RGBA_8888)
            val borderSurface = blastQueueCreateSurfaceMethod?.invoke(borderBbq) as? Surface ?: return abort()

            return CaptionOverlay(
                taskId = taskId,
                parentSurface = parentSurface,
                ims = ims,
                animHandler = animHandler,
                inputChannel = inputChannel,
                inputToken = inputToken,
                inputReceiver = inputReceiver,
                inputSurfaceControl = inputSc,
                captionSurfaceControl = captionSc,
                captionBlastQueue = captionBbq,
                captionSurface = captionSurface,
                borderContainerSurfaceControl = borderContainerSc,
                borderSurfaceControl = borderSc,
                borderBlastQueue = borderBbq,
                borderSurface = borderSurface,
            )
        } catch (_: Throwable) {
            return abort()
        }
    }

    private fun disposeInputChannel(
        ims: Any,
        animHandler: Handler,
        inputChannel: Any,
        inputToken: IBinder,
        inputReceiver: Any,
    ) {
        // Unregister from InputManagerService BEFORE closing receiver fd to avoid broken-channel noise.
        runCatching { imsRemoveInputChannelMethod?.invoke(ims, inputToken) }
        val disposeReceiver = Runnable {
            runCatching { simpleReceiverDisposeMethod?.invoke(inputReceiver) }
            runCatching { inputChannelDisposeMethod?.invoke(inputChannel) }
        }
        // SimpleBatchedInputEventReceiver.dispose touches its Choreographer/Looper state and
        // must run on its owning Looper thread to avoid racing with in-flight input consumption.
        if (Looper.myLooper() === animHandler.looper) {
            disposeReceiver.run()
        } else if (!runCatching { animHandler.post(disposeReceiver) }.getOrDefault(false)) {
            disposeReceiver.run()
        }
    }

    private fun removeOverlay(taskId: Int, tx: SurfaceControl.Transaction?) {
        val overlay = overlays.remove(taskId) ?: return
        overlay.destroy(tx)
    }

    private fun removeOverlayImmediate(taskId: Int) {
        val overlay = overlays.remove(taskId) ?: return
        runCatching {
            SurfaceControl.Transaction().use { tx ->
                overlay.destroy(tx)
                tx.apply()
            }
        }.onFailure {
            runCatching { overlay.destroy(null) }
        }
    }

    private fun hookCaptionPointerEvents(
        context: SystemServerHookContext,
        tapListenerClass: Class<*>,
        displayContentClass: Class<*>,
        imsClass: Class<*>,
    ) {
        val setTouchExcludeMethod = tapListenerClass.getDeclaredMethod(
            "setTouchExcludeRegion",
            Region::class.java,
        )
        context.hookMethod(
            executable = setTouchExcludeMethod,
            localId = "wm_tap_listener_exclude_caption_region",
            hooker = XposedInterface.Hooker { chain ->
                if (isEnabled(context)) {
                    val listener = chain.thisObject
                    val region = chain.getArg(0) as? Region
                    if (listener != null && region != null) {
                        carveManagedTaskTouchRegions(context, listener, region)
                    }
                }
                chain.proceed()
            },
        )

        val onPointerEventMethod = tapListenerClass.getDeclaredMethod(
            "onPointerEvent",
            MotionEvent::class.java,
        )
        context.hookMethod(
            executable = onPointerEventMethod,
            localId = "wm_tap_listener_pointer_events",
            hooker = XposedInterface.Hooker { chain ->
                if (!isEnabled(context)) {
                    return@Hooker chain.proceed()
                }
                val listener = chain.thisObject
                val event = chain.getArg(0) as? MotionEvent
                if (listener == null || event == null) {
                    return@Hooker chain.proceed()
                }

                val handled = handleManagedPointerEvent(context, listener, event)
                if (handled) {
                    return@Hooker null
                }
                chain.proceed()
            },
        )

        // Allow TaskPositioningController to transfer touch gestures owned by our overlay InputChannel
        val transferTouchMethod = imsClass.getDeclaredMethod(
            "transferTouchGesture",
            IBinder::class.java,
            IBinder::class.java,
            Boolean::class.javaPrimitiveType,
        )
        context.hookMethod(
            executable = transferTouchMethod,
            localId = "ims_transfer_touch_from_caption_overlay",
            hooker = XposedInterface.Hooker { chain ->
                val ok = (chain.proceed() as? Boolean) ?: false
                if (ok || !isEnabled(context) || overlays.isEmpty()) {
                    return@Hooker ok
                }
                val isDragDrop = (chain.getArg(2) as? Boolean) ?: false
                if (isDragDrop) {
                    return@Hooker false
                }
                val preferredId = lastDraggingTaskId.takeIf { it != -1 } ?: activeTaskId
                if (preferredId == -1) {
                    return@Hooker false
                }
                val fromToken = chain.getArg(0) as? IBinder
                val toToken = chain.getArg(1) as? IBinder ?: return@Hooker false

                val preferred = overlays[preferredId]
                if (preferred != null && preferred.inputToken != fromToken) {
                    val retry = (chain.proceed(arrayOf(preferred.inputToken, toToken, false)) as? Boolean) ?: false
                    if (retry) {
                        return@Hooker true
                    }
                }
                false
            },
        )

        deoptimizeQuietly(context, displayContentClass, "updateTouchExcludeRegion")
    }

    private fun carveManagedTaskTouchRegions(
        context: SystemServerHookContext,
        listener: Any,
        region: Region,
    ) {
        runCatching {
            val dc = tapListenerDisplayContentField?.get(listener) ?: return
            val wms = tapListenerServiceField?.get(listener) ?: return
            val atm = wmsAtmServiceField?.get(wms) ?: return
            val ctx = atmContextField?.get(atm) as? Context ?: return

            val visibleTasks = dcGetVisibleWrTasksMethod?.invoke(dc) as? List<*> ?: return
            for (rawTask in visibleTasks) {
                val rootTask = rawTask ?: continue
                if (!isTaskActiveManagedWr(context, rootTask) || isTaskHiddenWr(rootTask)) continue
                val taskId = (taskIdField?.getInt(rootTask)) ?: -1
                if (isTaskFullscreenAnimRunning(rootTask) || overlays[taskId]?.fullscreenAnimActive == true) continue
                val surfRect = getTaskOnScreenRect(ctx, rootTask) ?: continue
                val taskBounds = taskGetBoundsMethod?.invoke(rootTask) as? Rect
                val scale = getWrGlobalScaleForTask(ctx, rootTask)
                val effectiveCaptionH = getEffectiveCaptionHeightPx(context, ctx, rootTask, taskBounds)
                val scaledCaptionH = (effectiveCaptionH * scale).roundToInt().coerceAtLeast(1)
                if (isTaskInHangState(ctx, rootTask)) {
                    region.op(surfRect, Region.Op.DIFFERENCE)
                } else {
                    val captionStrip = Rect(
                        surfRect.left,
                        surfRect.top,
                        surfRect.right,
                        (surfRect.top + scaledCaptionH).coerceAtMost(surfRect.bottom),
                    )
                    region.op(captionStrip, Region.Op.DIFFERENCE)
                }
            }
        }
    }

    private fun handleManagedPointerEvent(
        context: SystemServerHookContext,
        listener: Any,
        event: MotionEvent,
    ): Boolean {
        val action = event.actionMasked
        val x = event.x
        val y = event.y

        return when (action) {
            MotionEvent.ACTION_DOWN -> {
                resetActivePointer()
                val hit = hitTestManagedTask(context, listener, x, y) ?: return false
                activeTaskRef = WeakReference(hit.task)
                activeTaskId = hit.taskId
                activeZone = hit.zone
                downX = x
                downY = y
                downRawX = event.rawX
                downRawY = event.rawY
                dragStarted = false
                if (hit.zone == TouchZone.CAPTION_DRAG) {
                    if (!isTaskFocused(hit.task)) {
                        focusManagedTaskAsync(listener, hit.taskId)
                    }
                    dispatchTouchTaskAnimation(listener, hit.task, start = true)
                } else if (hit.zone == TouchZone.HANG_WINDOW) {
                    cancelPendingHangSingleTap(listener)
                    val now = System.currentTimeMillis()
                    hangDoubleTapArmed = (hit.taskId == lastHangTapTaskId) && (now - lastHangTapTimeMs <= DOUBLE_TAP_MS)
                    if (!isTaskFocused(hit.task)) {
                        focusManagedTaskAsync(listener, hit.taskId)
                    }
                }
                true
            }

            MotionEvent.ACTION_MOVE -> {
                val task = activeTaskRef?.get() ?: return false
                val zone = activeZone
                if (zone == TouchZone.NONE) return false
                if (!dragStarted) {
                    val slop = getTouchSlop(listener)
                    if (hypot((x - downX).toDouble(), (y - downY).toDouble()) >= slop) {
                        when (zone) {
                            TouchZone.CAPTION_DRAG,
                            TouchZone.HANG_WINDOW,
                            -> {
                                dragStarted = true
                                lastDraggingTaskId = activeTaskId
                                if (zone == TouchZone.HANG_WINDOW) {
                                    hangDoubleTapArmed = false
                                    lastHangTapTimeMs = 0L
                                    lastHangTapTaskId = -1
                                    cancelPendingHangSingleTap(listener)
                                }
                                startFreeformDrag(context, listener, task, event.rawX, event.rawY)
                            }

                            TouchZone.BUTTON_MAXIMIZE,
                            TouchZone.BUTTON_MINIMIZE,
                            TouchZone.BUTTON_CLOSE,
                            -> {
                                resetActivePointer()
                                return false
                            }

                            TouchZone.NONE -> Unit
                        }
                    }
                }
                true
            }

            MotionEvent.ACTION_UP -> {
                val task = activeTaskRef?.get()
                val taskId = activeTaskId
                val zone = activeZone
                val wasDragging = dragStarted
                val isDoubleTapArmed = hangDoubleTapArmed
                resetActivePointer()
                if (!wasDragging) {
                    lastDraggingTaskId = -1
                }
                if (task == null || zone == TouchZone.NONE) return false

                if (zone == TouchZone.CAPTION_DRAG) {
                    dispatchTouchTaskAnimation(listener, task, start = false)
                }
                if (!wasDragging) {
                    when (zone) {
                        TouchZone.BUTTON_MAXIMIZE -> {
                            runCatching { tapListenerToggleFullscreenMethod?.invoke(listener, task) }
                                .onFailure { context.logW("maximize tap failed", it) }
                        }

                        TouchZone.BUTTON_MINIMIZE -> {
                            runCatching { taskToggleToIconMethod?.invoke(task) }
                                .onFailure { context.logW("minimize-to-icon tap failed", it) }
                        }

                        TouchZone.BUTTON_CLOSE -> {
                            runCatching { tapListenerMoveToBackMethod?.invoke(listener, task) }
                                .onFailure { context.logW("close tap failed", it) }
                        }

                        TouchZone.HANG_WINDOW -> {
                            dispatchHangTap(context, listener, task, taskId, isDoubleTapArmed)
                        }

                        TouchZone.CAPTION_DRAG, TouchZone.NONE -> Unit
                    }
                }
                true
            }

            MotionEvent.ACTION_CANCEL -> {
                val task = activeTaskRef?.get()
                val zone = activeZone
                val wasDragging = dragStarted
                val hadActive = zone != TouchZone.NONE
                resetActivePointer()
                if (!wasDragging) {
                    lastDraggingTaskId = -1
                }
                if (task != null && zone == TouchZone.CAPTION_DRAG) {
                    dispatchTouchTaskAnimation(listener, task, start = false)
                }
                hadActive
            }

            else -> false
        }
    }

    private fun resetActivePointer() {
        activeTaskRef = null
        activeTaskId = -1
        activeZone = TouchZone.NONE
        dragStarted = false
        hangDoubleTapArmed = false
    }

    private fun focusManagedTaskAsync(listener: Any, taskId: Int) {
        if (taskId == -1) return
        val setFocused = atmSetFocusedTaskMethod ?: return
        runCatching {
            val wms = tapListenerServiceField?.get(listener) ?: return
            val atm = wmsAtmServiceField?.get(wms) ?: return
            val handler = wmsHandlerField?.get(wms) as? Handler ?: return
            val lock = wmsGlobalLockField?.get(wms) ?: return
            handler.post {
                val ident = Binder.clearCallingIdentity()
                try {
                    synchronized(lock) {
                        setFocused.invoke(atm, taskId)
                    }
                } catch (_: Throwable) {
                } finally {
                    Binder.restoreCallingIdentity(ident)
                }
            }
        }
    }

    private fun cancelPendingHangSingleTap(listener: Any) {
        val pending = pendingSingleTapExit ?: return
        pendingSingleTapExit = null
        runCatching {
            val wms = tapListenerServiceField?.get(listener) ?: return
            val handler = wmsHandlerField?.get(wms) as? Handler ?: return
            handler.removeCallbacks(pending)
        }
    }

    private fun dispatchTouchTaskAnimation(listener: Any, task: Any, start: Boolean) {
        val method = taskTouchAnimationMethod ?: return
        runCatching {
            val wms = tapListenerServiceField?.get(listener) ?: return
            val animHandler = wmsAnimationHandlerField?.get(wms) as? Handler ?: return
            val lock = wmsGlobalLockField?.get(wms) ?: return
            animHandler.post {
                runCatching {
                    synchronized(lock) {
                        method.invoke(task, start)
                    }
                }
            }
        }
    }

    private data class ManagedHit(
        val task: Any,
        val taskId: Int,
        val zone: TouchZone,
    )

    private fun hitTestManagedTask(
        context: SystemServerHookContext,
        listener: Any,
        x: Float,
        y: Float,
    ): ManagedHit? {
        return runCatching {
            val dc = tapListenerDisplayContentField?.get(listener) ?: return null
            val wms = tapListenerServiceField?.get(listener) ?: return null
            val lock = wmsGlobalLockField?.get(wms) ?: return null
            val atm = wmsAtmServiceField?.get(wms) ?: return null
            val ctx = atmContextField?.get(atm) as? Context ?: return null

            synchronized(lock) {
                val visibleTasks = dcGetVisibleWrTasksMethod?.invoke(dc) as? List<*> ?: return null
                for (i in visibleTasks.size - 1 downTo 0) {
                    val rootTask = visibleTasks[i] ?: continue
                    if (!isTaskActiveManagedWr(context, rootTask) || isTaskHiddenWr(rootTask)) continue
                    val taskId = (taskIdField?.getInt(rootTask)) ?: -1
                    if (isTaskFullscreenAnimRunning(rootTask) || overlays[taskId]?.fullscreenAnimActive == true) {
                        continue
                    }
                    val surfRect = getTaskOnScreenRect(ctx, rootTask) ?: continue
                    if (!surfRect.contains(x.toInt(), y.toInt())) continue

                    val scale = getWrGlobalScaleForTask(ctx, rootTask)
                    val taskBounds = taskGetBoundsMethod?.invoke(rootTask) as? Rect
                    val baseCaptionH = getCaptionHeightPx().coerceAtLeast(1)
                    val captionH = getEffectiveCaptionHeightPx(context, ctx, rootTask, taskBounds)
                    val captionScale = captionH.toFloat() / baseCaptionH.toFloat()
                    val captionBottom = surfRect.top + captionH * scale
                    if (isTaskInHangState(ctx, rootTask)) {
                        return ManagedHit(rootTask, taskId, TouchZone.HANG_WINDOW)
                    }
                    if (y > captionBottom) {
                        return null
                    }
                    val leftMaxEnd = surfRect.left + captionH * scale
                    val rightCloseStart = surfRect.right - captionH * scale
                    val minStart = surfRect.left + getMinButtonStartPx() * captionScale * scale
                    val minEnd = surfRect.left + getMinButtonEndPx() * captionScale * scale
                    val zone = when {
                        x <= leftMaxEnd -> TouchZone.BUTTON_MAXIMIZE
                        minStart > 0f && minEnd > 0f && x in minStart..minEnd -> TouchZone.BUTTON_MINIMIZE
                        x >= rightCloseStart -> TouchZone.BUTTON_CLOSE
                        else -> TouchZone.CAPTION_DRAG
                    }
                    return ManagedHit(rootTask, taskId, zone)
                }
            }
            null
        }.getOrNull()
    }

    private fun startFreeformDrag(
        context: SystemServerHookContext,
        listener: Any,
        task: Any,
        rawX: Float,
        rawY: Float,
    ) {
        val draggingId = lastDraggingTaskId
        runCatching {
            val wms = tapListenerServiceField?.get(listener) ?: return
            val handler = wmsHandlerField?.get(wms) as? Handler ?: return
            val posCtrl = wmsPositioningControllerField?.get(wms) ?: return
            val lock = wmsGlobalLockField?.get(wms) ?: return

            handler.post {
                try {
                    runCatching {
                        val client = synchronized(lock) {
                            val win = taskTopVisibleAppMainWindowMethod?.invoke(task) ?: return@synchronized null
                            windowStateClientField?.get(win)
                        } ?: return@runCatching
                        posCtrlStartMovingTaskMethod?.invoke(posCtrl, client, rawX, rawY)
                    }.onFailure { tr ->
                        context.logW("failed to start freeform drag", tr)
                    }
                } finally {
                    if (lastDraggingTaskId == draggingId) {
                        lastDraggingTaskId = -1
                    }
                }
            }
        }
    }

    private fun dispatchHangTap(
        context: SystemServerHookContext,
        listener: Any,
        task: Any,
        taskId: Int,
        isDoubleTap: Boolean,
    ) {
        runCatching {
            val wms = tapListenerServiceField?.get(listener) ?: return
            val atm = wmsAtmServiceField?.get(wms) ?: return
            val ctx = atmContextField?.get(atm) as? Context ?: return
            val handler = wmsHandlerField?.get(wms) as? Handler ?: return
            val lock = wmsGlobalLockField?.get(wms) ?: return
            if (taskId == -1) return
            lastWmsHandler = handler

            cancelPendingHangSingleTap(listener)
            if (isDoubleTap) {
                lastHangTapTimeMs = 0L
                lastHangTapTaskId = -1
                tapListenerToggleFullscreenMethod?.invoke(listener, task)
            } else {
                lastHangTapTimeMs = System.currentTimeMillis()
                lastHangTapTaskId = taskId
                val exitRunnable = Runnable {
                    pendingSingleTapExit = null
                    runCatching {
                        synchronized(lock) {
                            if (!isTaskActiveManagedWr(context, task) || !isTaskInHangState(ctx, task)) {
                                return@synchronized
                            }
                            val topActivity = getTopActivity(task) ?: return@synchronized
                            modifierPerformExitHangMethod?.invoke(null, ctx, topActivity, wms)
                        }
                    }.onFailure { tr ->
                        context.logW("failed to exit hang state on tap", tr)
                    }
                }
                pendingSingleTapExit = exitRunnable
                handler.postDelayed(exitRunnable, DOUBLE_TAP_MS)
            }
        }
    }

    private fun getTaskOnScreenRect(ctx: Context, task: Any): Rect? {
        val dimBounds = Rect()
        taskGetDimBoundsMethod?.invoke(task, dimBounds)
        if (dimBounds.isEmpty) return null
        val scale = getWrGlobalScaleForTask(ctx, task)
        val surfRect = modifierConvertFrameToSurfaceMethod?.invoke(null, ctx, dimBounds, scale) as? Rect
            ?: return null
        return if (surfRect.isEmpty) null else surfRect
    }

    private fun getTouchSlop(listener: Any): Double {
        return runCatching {
            val wms = tapListenerServiceField?.get(listener) ?: return DEFAULT_TOUCH_SLOP
            val atm = wmsAtmServiceField?.get(wms) ?: return DEFAULT_TOUCH_SLOP
            val ctx = atmContextField?.get(atm) as? Context ?: return DEFAULT_TOUCH_SLOP
            ViewConfiguration.get(ctx).scaledTouchSlop.toDouble().coerceAtLeast(DEFAULT_TOUCH_SLOP)
        }.getOrDefault(DEFAULT_TOUCH_SLOP)
    }

    private fun isEnabled(context: SystemServerHookContext): Boolean {
        return context.isFeatureEnabled(Feature.FREEFORM_CAPTION)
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

    private fun isGeckoBrowserActivity(info: ActivityInfo): Boolean {
        val pkg = info.packageName
        if (!pkg.isNullOrBlank()) {
            if (pkg in GECKO_BROWSER_PACKAGES) return true
            for (prefix in GECKO_BROWSER_PACKAGE_PREFIXES) {
                if (pkg.startsWith(prefix)) return true
            }
        }
        val className = info.name
        if (!className.isNullOrBlank()) {
            for (prefix in GECKO_ACTIVITY_CLASS_PREFIXES) {
                if (className.startsWith(prefix)) return true
            }
        }
        val targetActivity = info.targetActivity
        if (!targetActivity.isNullOrBlank()) {
            for (prefix in GECKO_ACTIVITY_CLASS_PREFIXES) {
                if (targetActivity.startsWith(prefix)) return true
            }
        }
        return false
    }

    private fun isManagedActivityInfo(
        context: SystemServerHookContext,
        info: ActivityInfo?,
    ): Boolean {
        if (info == null) return false
        val pkg = info.packageName
        if (pkg.isNullOrBlank() || pkg in EXCLUDED_PACKAGES) return false
        // Gecko/Firefox-family browsers use a cross-process SurfaceView compositor that disconnects
        // and turns transparent when Nubia's DecorView.updateDecorCaptionStatus reparents mContentRoot.
        if (isGeckoBrowserActivity(info)) return true
        if (!context.isFeatureEnabled(Feature.FREEFORM_COMPAT)) return false
        val resizeMode = runCatching { activityInfoResizeModeField?.getInt(info) }
            .getOrNull() ?: return false
        if (resizeMode != RESIZE_MODE_UNRESIZEABLE) return false
        return !isOriginalForceSupport(pkg)
    }

    private fun isManagedActivity(
        context: SystemServerHookContext,
        activityRecord: Any?,
    ): Boolean {
        if (activityRecord == null) return false
        val info = runCatching { activityRecordInfoField?.get(activityRecord) as? ActivityInfo }
            .getOrNull() ?: return false
        return isManagedActivityInfo(context, info)
    }

    private fun isTaskActiveManagedWr(
        context: SystemServerHookContext,
        task: Any?,
    ): Boolean {
        if (task == null) return false
        val inFreeform = runCatching {
            (taskInFreeformMethod?.invoke(task) as? Boolean) ?: false
        }.getOrDefault(false)
        if (!inFreeform) return false
        val isWr = runCatching {
            (taskIsWrMethod?.invoke(task) as? Boolean) ?: false
        }.getOrDefault(false)
        if (!isWr) return false
        return isManagedActivity(context, getTopActivity(task))
    }

    private fun isTaskHiddenWr(task: Any): Boolean {
        return runCatching {
            (taskIsHideWrMethod?.invoke(task) as? Boolean) ?: false
        }.getOrDefault(false)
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

    private fun getTaskWindowManager(task: Any?): Any? {
        if (task == null) return null
        val atm = runCatching { taskAtmServiceField?.get(task) }.getOrNull() ?: return null
        return runCatching { atmWindowManagerField?.get(atm) }.getOrNull()
    }

    private fun isTaskInHangState(ctx: Context, task: Any): Boolean {
        return runCatching {
            (modifierIsHangTaskMethod?.invoke(null, ctx, task) as? Boolean) ?: false
        }.getOrDefault(false)
    }

    private fun isTaskNormalToHangAnimRunning(task: Any): Boolean {
        return runCatching {
            (taskIsNormalToHangAnimMethod?.invoke(task) as? Boolean) ?: false
        }.getOrDefault(false)
    }

    private fun isTaskFullscreenAnimRunning(task: Any): Boolean {
        return runCatching {
            (taskIsFullscreenAnimMethod?.invoke(task) as? Boolean) ?: false
        }.getOrDefault(false)
    }

    private fun isTaskFocused(task: Any): Boolean {
        return runCatching {
            val rootTask = taskGetRootTaskMethod?.invoke(task) ?: task
            val dc = taskGetDisplayContentMethod?.invoke(rootTask) ?: return false
            val currentFocus = dcCurrentFocusField?.get(dc) ?: return false
            val focusTask = windowStateTaskMethod?.invoke(currentFocus) ?: return false
            val focusRootTask = taskGetRootTaskMethod?.invoke(focusTask) ?: focusTask
            focusRootTask === rootTask
        }.getOrDefault(false)
    }

    private fun resolveCaptionBackgroundColor(rootTask: Any, isDarkMode: Boolean): Int {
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
            val attrs = windowStateAttrsField?.get(win) as? WindowManager.LayoutParams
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

        return if (isDarkMode) 0xFF1E1F22.toInt() else Color.WHITE
    }

    private fun isLightColor(color: Int): Boolean {
        val hsv = FloatArray(3)
        Color.colorToHSV(color, hsv)
        return hsv[2] >= 0.5f
    }

    private fun getWrGlobalScaleForTask(ctx: Context, task: Any): Float {
        return runCatching {
            (modifierGetWrGlobalScaleTaskMethod?.invoke(null, ctx, task) as? Float) ?: 0.5f
        }.getOrDefault(0.5f)
    }

    private fun getCaptionHeightPx(): Int {
        return runCatching {
            (modifierGetCaptionHeightMethod?.invoke(null) as? Int) ?: DEFAULT_CAPTION_HEIGHT_PX
        }.getOrDefault(DEFAULT_CAPTION_HEIGHT_PX)
    }

    private fun isForceUnlockedUnresizeableTask(
        context: SystemServerHookContext,
        rootTask: Any,
    ): Boolean {
        if (!context.isFeatureEnabled(Feature.FREEFORM_COMPAT)) return false
        val topActivity = getTopActivity(rootTask) ?: return false
        val info = runCatching { activityRecordInfoField?.get(topActivity) as? ActivityInfo }
            .getOrNull() ?: return false
        val pkg = info.packageName
        if (pkg.isNullOrBlank() || pkg in EXCLUDED_PACKAGES) return false
        val resizeMode = runCatching { activityInfoResizeModeField?.getInt(info) }
            .getOrNull() ?: return false
        if (resizeMode != RESIZE_MODE_UNRESIZEABLE) return false
        return !isOriginalForceSupport(pkg)
    }

    private fun getEffectiveCaptionHeightPx(
        context: SystemServerHookContext,
        ctx: Context,
        rootTask: Any,
        bounds: Rect?,
    ): Int {
        val baseCaptionH = getCaptionHeightPx()
        if (bounds == null || bounds.isEmpty || bounds.width() <= bounds.height()) {
            return baseCaptionH
        }
        if (!isForceUnlockedUnresizeableTask(context, rootTask)) {
            return baseCaptionH
        }
        val dm = ctx.resources.displayMetrics
        val shortSide = minOf(dm.widthPixels, dm.heightPixels).coerceAtLeast(1)
        val defaultW = (shortSide / ZTE_LAND_RATIO).toInt().coerceAtLeast(1)
        if (bounds.width() <= defaultW) {
            return baseCaptionH
        }
        val fullRatio = bounds.width().toFloat() / defaultW.toFloat()
        val captionScale = (1.0f + (fullRatio - 1.0f) * CAPTION_SCALE_WEIGHT)
            .coerceIn(1.0f, MAX_CAPTION_SCALE_FACTOR)
        return (baseCaptionH * captionScale).roundToInt()
    }

    private fun getMinButtonStartPx(): Float {
        return runCatching {
            modifierMinBtnStartField?.getFloat(null) ?: DEFAULT_MIN_BTN_START_PX
        }.getOrDefault(DEFAULT_MIN_BTN_START_PX)
    }

    private fun getMinButtonEndPx(): Float {
        return runCatching {
            modifierMinBtnEndField?.getFloat(null) ?: DEFAULT_MIN_BTN_END_PX
        }.getOrDefault(DEFAULT_MIN_BTN_END_PX)
    }

    private fun getCornerRadiusPx(): Float {
        return runCatching {
            modifierCornerRadiusField?.getFloat(null) ?: DEFAULT_CORNER_RADIUS_PX
        }.getOrDefault(DEFAULT_CORNER_RADIUS_PX)
    }

    private fun logOnce(context: SystemServerHookContext, activityRecord: Any?, detail: String) {
        val pkg = runCatching {
            (activityRecordInfoField?.get(activityRecord) as? ActivityInfo)?.packageName
        }.getOrNull() ?: return
        if (loggedTasks.add("$pkg:$detail")) {
            context.logI("$detail for $pkg")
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

    private fun createTransferableInputWindowHandle(
        name: String,
        displayId: Int,
        channelToken: IBinder,
    ): Any? {
        return runCatching {
            val appHandle = inputAppHandleCtor?.newInstance(Binder(), name, INPUT_DISPATCH_TIMEOUT_MS)
            val handle = inputWindowHandleCtor?.newInstance(appHandle, displayId) ?: return null
            iwhTokenField?.set(handle, channelToken)
            iwhDispatchingTimeoutField?.setLong(handle, INPUT_DISPATCH_TIMEOUT_MS)
            iwhReplaceTouchableWithCropField?.setBoolean(handle, true)
            iwhNameField?.set(handle, name)
            iwhLayoutParamsTypeField?.setInt(handle, INPUT_WINDOW_TYPE)
            iwhOwnerPidField?.setInt(handle, Process.myPid())
            iwhOwnerUidField?.setInt(handle, Process.myUid())
            // NOT_FOCUSABLE (4) ONLY — real InputChannel token allows transferTouchGesture to TaskPositioner
            iwhInputConfigField?.setInt(handle, INPUT_CONFIG_NOT_FOCUSABLE)
            iwhScaleFactorField?.setFloat(handle, 1.0f)
            handle
        }.getOrNull()
    }

    private inner class CaptionOverlay(
        val taskId: Int,
        val parentSurface: SurfaceControl,
        val ims: Any,
        val animHandler: Handler,
        val inputChannel: Any,
        val inputToken: IBinder,
        val inputReceiver: Any,
        val inputSurfaceControl: SurfaceControl,
        val captionSurfaceControl: SurfaceControl,
        val captionBlastQueue: Any,
        val captionSurface: Surface,
        val borderContainerSurfaceControl: SurfaceControl,
        val borderSurfaceControl: SurfaceControl,
        val borderBlastQueue: Any,
        val borderSurface: Surface,
    ) {
        @Volatile
        var dragHighlightActive: Boolean = false

        @Volatile
        var hangCloseActive: Boolean = false

        @Volatile
        var fullscreenAnimActive: Boolean = false

        @Volatile
        var lastCaptionFocused: Boolean? = null

        private var lastCaptionW: Int = -1
        private var lastCaptionH: Int = -1
        private var lastCaptionBgColor: Int? = null
        private var lastCaptionShowControls: Boolean? = null

        private var lastBorderBufW: Int = -1
        private var lastBorderBufH: Int = -1
        private var lastBorderHighlight: BorderHighlight = BorderHighlight.NONE
        private var lastBorderDark: Boolean? = null

        private var lastInputDisplayId: Int = -1
        private var lastInputHangMode: Boolean? = null
        private var cachedInputHandle: Any? = null

        private var lastAppliedVisible: Boolean = false
        private var lastAppliedW: Int = -1
        private var lastAppliedCaptionH: Int = -1
        private var lastAppliedShowBorder: Boolean = false
        private var lastAppliedBorderSx: Float = -1f
        private var lastAppliedBorderSy: Float = -1f
        private var lastAppliedInputH: Int = -1
        private var lastAppliedInputHandle: Any? = null

        @Volatile
        private var destroyed: Boolean = false

        fun isValid(): Boolean =
            !destroyed &&
                inputSurfaceControl.isValid &&
                captionSurfaceControl.isValid &&
                borderContainerSurfaceControl.isValid &&
                borderSurfaceControl.isValid &&
                captionSurface.isValid &&
                borderSurface.isValid

        @Synchronized
        fun sync(
            ctx: Context,
            transactions: List<SurfaceControl.Transaction>,
            width: Int,
            height: Int,
            captionHeight: Int,
            displayId: Int,
            isDarkMode: Boolean,
            isFocused: Boolean,
            captionBgColor: Int,
            isHang: Boolean,
            isFullscreenAnim: Boolean,
        ) {
            if (!isValid() || transactions.isEmpty()) return

            // 0. Hide caption, border, and input blocker immediately during freeform -> fullscreen zoom animation
            if (isFullscreenAnim) {
                if (lastAppliedVisible || transactions.size > 1) {
                    for (tx in transactions) {
                        tx.setVisibility(captionSurfaceControl, false)
                        tx.setVisibility(borderContainerSurfaceControl, false)
                        tx.setVisibility(borderSurfaceControl, false)
                        tx.setVisibility(inputSurfaceControl, false)
                    }
                    lastAppliedVisible = false
                }
                return
            }

            // 1. Top caption bar layer (native DecorCaptionViewWr keeps the caption bar visible in hang mode
            //    and only hides its buttons + drag handle)
            val showControls = !isHang
            val focusChanged = showControls && lastCaptionFocused != isFocused
            val needCaptionRedraw = lastCaptionW != width ||
                lastCaptionH != captionHeight ||
                lastCaptionBgColor != captionBgColor ||
                focusChanged ||
                lastCaptionShowControls != showControls
            if (needCaptionRedraw) {
                blastQueueUpdateMethod?.invoke(
                    captionBlastQueue,
                    captionSurfaceControl,
                    width,
                    captionHeight,
                    PixelFormat.RGBA_8888,
                )
                drawCaptionBar(ctx, captionSurface, width, captionHeight, captionBgColor, isFocused, showControls)
                lastCaptionW = width
                lastCaptionH = captionHeight
                lastCaptionBgColor = captionBgColor
                lastCaptionFocused = isFocused
                lastCaptionShowControls = showControls
            } else if (!showControls && lastCaptionFocused != isFocused) {
                lastCaptionFocused = isFocused
            }

            // 2. Full-window rounded border layer (normal / hang / drag-resize / hang-close highlight)
            val borderFullH = height.coerceAtLeast(1)

            val borderHighlight = when {
                hangCloseActive -> BorderHighlight.HANG_CLOSE
                dragHighlightActive -> BorderHighlight.DRAG
                isHang -> BorderHighlight.HANG
                else -> BorderHighlight.NORMAL
            }
            val showBorder = borderHighlight != BorderHighlight.NONE
            var borderSx = 1f
            var borderSy = 1f
            if (showBorder) {
                val bufW = (width / 2).coerceAtLeast(128)
                val bufH = (borderFullH / 2).coerceAtLeast(128)
                val needBorderRedraw = lastBorderBufW != bufW ||
                    lastBorderBufH != bufH ||
                    lastBorderHighlight != borderHighlight ||
                    lastBorderDark != isDarkMode
                if (needBorderRedraw) {
                    blastQueueUpdateMethod?.invoke(
                        borderBlastQueue,
                        borderSurfaceControl,
                        bufW,
                        bufH,
                        PixelFormat.RGBA_8888,
                    )
                    drawWindowBorder(
                        ctx = ctx,
                        surface = borderSurface,
                        bufW = bufW,
                        bufH = bufH,
                        fullWidth = width,
                        fullHeight = borderFullH,
                        highlight = borderHighlight,
                        isDarkMode = isDarkMode,
                        cornerRadius = getCornerRadiusPx() / 2f,
                    )
                    lastBorderBufW = bufW
                    lastBorderBufH = bufH
                    lastBorderHighlight = borderHighlight
                    lastBorderDark = isDarkMode
                }
                borderSx = width.toFloat() / bufW.toFloat()
                borderSy = borderFullH.toFloat() / bufH.toFloat()
            }

            // 3. Input container layer (real InputChannel for touch absorption & transferTouchGesture)
            val inputH = if (isHang) borderFullH else captionHeight
            if (cachedInputHandle == null || lastInputDisplayId != displayId || lastInputHangMode != isHang) {
                val tag = if (isHang) "FuckAIOS-WrHang#$taskId" else "FuckAIOS-WrCaption#$taskId"
                cachedInputHandle = createTransferableInputWindowHandle(tag, displayId, inputToken)
                lastInputDisplayId = displayId
                lastInputHangMode = isHang
            }
            val inputHandle = cachedInputHandle

            // Skip redundant SurfaceControl/InputWindowInfo transaction mutations on steady-state
            // drag/animation frames (single updateSurfaceMatrixWR transaction) when nothing changed.
            val txStateDirty = transactions.size > 1 ||
                !lastAppliedVisible ||
                lastAppliedW != width ||
                lastAppliedCaptionH != captionHeight ||
                lastAppliedShowBorder != showBorder ||
                lastAppliedBorderSx != borderSx ||
                lastAppliedBorderSy != borderSy ||
                lastAppliedInputH != inputH ||
                lastAppliedInputHandle !== inputHandle
            if (!txStateDirty) {
                return
            }

            val captionCrop = Rect(0, 0, width, captionHeight)
            val inputCrop = Rect(0, 0, width, inputH)

            // Apply consistent SurfaceControl state across every target transaction (immediate + WM sync/pending)
            // so deferred WM transactions can never clobber an immediate state transition 7ms later!
            for (tx in transactions) {
                tx.setLayer(captionSurfaceControl, Int.MAX_VALUE - 1)
                tx.setPosition(captionSurfaceControl, 0f, 0f)
                scTxSetCropRectMethod?.invoke(tx, captionSurfaceControl, captionCrop)
                tx.setVisibility(captionSurfaceControl, true)

                if (!showBorder) {
                    tx.setVisibility(borderContainerSurfaceControl, false)
                    tx.setVisibility(borderSurfaceControl, false)
                } else {
                    tx.setLayer(borderContainerSurfaceControl, Int.MAX_VALUE)
                    tx.setPosition(borderContainerSurfaceControl, 0f, 0f)
                    scTxSetMatrixMethod?.invoke(tx, borderContainerSurfaceControl, borderSx, 0f, 0f, borderSy)
                    tx.setVisibility(borderContainerSurfaceControl, true)
                    tx.setPosition(borderSurfaceControl, 0f, 0f)
                    tx.setVisibility(borderSurfaceControl, true)
                }

                tx.setLayer(inputSurfaceControl, Int.MAX_VALUE - 2)
                tx.setPosition(inputSurfaceControl, 0f, 0f)
                scTxSetCropRectMethod?.invoke(tx, inputSurfaceControl, inputCrop)
                if (inputHandle != null) {
                    scTxSetInputWindowInfoMethod?.invoke(tx, inputSurfaceControl, inputHandle)
                }
                tx.setVisibility(inputSurfaceControl, true)
            }

            lastAppliedVisible = true
            lastAppliedW = width
            lastAppliedCaptionH = captionHeight
            lastAppliedShowBorder = showBorder
            lastAppliedBorderSx = borderSx
            lastAppliedBorderSy = borderSy
            lastAppliedInputH = inputH
            lastAppliedInputHandle = inputHandle
        }

        @Synchronized
        fun destroy(tx: SurfaceControl.Transaction?) {
            if (destroyed) return
            destroyed = true
            if (tx != null) {
                if (borderSurfaceControl.isValid) {
                    runCatching { tx.reparent(borderSurfaceControl, null) }
                }
                if (borderContainerSurfaceControl.isValid) {
                    runCatching { tx.reparent(borderContainerSurfaceControl, null) }
                }
                if (captionSurfaceControl.isValid) {
                    runCatching { tx.reparent(captionSurfaceControl, null) }
                }
                if (inputSurfaceControl.isValid) {
                    runCatching { tx.reparent(inputSurfaceControl, null) }
                }
            }
            runCatching { borderSurface.release() }
            runCatching { blastQueueDestroyMethod?.invoke(borderBlastQueue) }
            runCatching { borderSurfaceControl.release() }
            runCatching { borderContainerSurfaceControl.release() }
            runCatching { captionSurface.release() }
            runCatching { blastQueueDestroyMethod?.invoke(captionBlastQueue) }
            runCatching { captionSurfaceControl.release() }
            runCatching { inputSurfaceControl.release() }
            disposeInputChannel(ims, animHandler, inputChannel, inputToken, inputReceiver)
        }
    }

    private fun resolveNativeBorderDrawableId(highlight: BorderHighlight, isDarkMode: Boolean): Int {
        val resClass = mfvSysResourceClass ?: return 0
        val usePix = runCatching { captionUsePixField?.getBoolean(null) }.getOrNull() ?: true
        val prefix = when (highlight) {
            BorderHighlight.DRAG -> "drawable_decor_caption_foreground_drag_"
            BorderHighlight.HANG_CLOSE -> "drawable_decor_caption_foreground_hang_close_"
            BorderHighlight.HANG -> if (isDarkMode) {
                "drawable_decor_caption_foreground_hang_dark_"
            } else {
                "drawable_decor_caption_foreground_hang_"
            }
            BorderHighlight.NORMAL -> if (isDarkMode) {
                "drawable_decor_caption_foreground_dark_"
            } else {
                "drawable_decor_caption_foreground_"
            }
            BorderHighlight.NONE -> return 0
        }
        val suffix = if (!usePix) {
            "wr"
        } else {
            val layoutPix = runCatching { modifierLayoutPixField?.getInt(null) }.getOrNull() ?: 3
            when (layoutPix) {
                6 -> "pix_wr_pad_1600_contrast_1080"
                5 -> "pix_wr_pad_1600"
                4 -> "pix_wr_1600"
                3 -> "pix_wr_1116"
                2 -> "pix_wr_1080"
                1 -> "pix_wr_720"
                0 -> "pix_wr_480"
                else -> "pix_wr_1080"
            }
        }
        return runCatching { resClass.getField(prefix + suffix).getInt(null) }.getOrDefault(0)
    }

    private fun drawWindowBorder(
        ctx: Context,
        surface: Surface,
        bufW: Int,
        bufH: Int,
        fullWidth: Int,
        fullHeight: Int,
        highlight: BorderHighlight,
        isDarkMode: Boolean,
        cornerRadius: Float,
    ) {
        val canvas = runCatching { surface.lockCanvas(null) }.getOrNull() ?: return
        try {
            canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
            val nativeDrawable = loadDrawableQuietly(ctx, resolveNativeBorderDrawableId(highlight, isDarkMode))
            if (nativeDrawable != null) {
                canvas.withScale(bufW.toFloat() / fullWidth.toFloat(), bufH.toFloat() / fullHeight.toFloat()) {
                    nativeDrawable.setBounds(0, 0, fullWidth, fullHeight)
                    nativeDrawable.draw(this)
                }
                return
            }

            // Slim canvas fallback matching native Nubia border stroke proportions
            val (strokeColor, strokePx) = when (highlight) {
                BorderHighlight.NORMAL -> (if (isDarkMode) 0x33FFFFFF else 0x26000000) to 2f
                BorderHighlight.HANG -> 0xE6FFFFFF.toInt() to 12f
                BorderHighlight.DRAG -> 0xFF3385FF.toInt() to 6f
                BorderHighlight.HANG_CLOSE -> 0xFFFF5252.toInt() to 8f
                BorderHighlight.NONE -> return
            }
            val half = strokePx / 2f
            val rect = RectF(half, half, bufW - half, bufH - half)
            val radius = (cornerRadius - half).coerceAtLeast(8f)
            val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = strokeColor
                style = Paint.Style.STROKE
                strokeWidth = strokePx
            }
            canvas.drawRoundRect(rect, radius, radius, borderPaint)
        } finally {
            runCatching { surface.unlockCanvasAndPost(canvas) }
        }
    }

    private fun drawCaptionBar(
        ctx: Context,
        surface: Surface,
        width: Int,
        captionH: Int,
        bgColor: Int,
        isFocused: Boolean,
        showControls: Boolean,
    ) {
        val canvas = runCatching { surface.lockCanvas(null) }.getOrNull() ?: return
        try {
            canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)

            val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = bgColor }
            canvas.drawRect(0f, 0f, width.toFloat(), captionH.toFloat(), bgPaint)
            if (!showControls) {
                return
            }

            val useDarkIcons = isLightColor(bgColor)
            val fgColor = if (useDarkIcons) 0xD91A1C1E.toInt() else 0xE6FFFFFF.toInt()
            val pillColor = when {
                useDarkIcons && isFocused -> 0x991A1C1E.toInt()
                useDarkIcons -> 0x4D1A1C1E.toInt()
                isFocused -> 0xB3FFFFFF.toInt()
                else -> 0x59FFFFFF.toInt()
            }

            // Native layout_decor_caption_wr_1116 proportions (captionH=124 -> icon=81, sideMargin=22, pill=155x12)
            val iconSize = (captionH * 81f / 124f).roundToInt().coerceIn(36, captionH - 16)
            val iconTop = (captionH - iconSize) / 2
            val sideMargin = (captionH * 22f / 124f).roundToInt().coerceAtLeast(8)
            val maxLeft = sideMargin

            val baseCaptionH = getCaptionHeightPx().coerceAtLeast(1)
            val captionScale = captionH.toFloat() / baseCaptionH.toFloat()
            val minCenter = (((getMinButtonStartPx() + getMinButtonEndPx()) / 2f) * captionScale)
                .takeIf { it > 0f }
                ?: (captionH * 1.95f)
            val minLeft = (minCenter - iconSize / 2f).roundToInt()

            val closeLeft = (width - sideMargin - iconSize).coerceAtMost(width - iconSize - 8)

            val maxDrawable = loadDrawableQuietly(ctx, if (useDarkIcons) resMaxDark else resMaxLight)
            val minDrawable = loadDrawableQuietly(ctx, if (useDarkIcons) resMinDark else resMinLight)
            val closeDrawable = loadDrawableQuietly(ctx, if (useDarkIcons) resCloseDark else resCloseLight)
            val regionResId = when {
                useDarkIcons && isFocused -> resRegionDarkFocused.takeIf { it != 0 } ?: resRegionDark
                useDarkIcons -> resRegionDark
                isFocused -> resRegionLightFocused.takeIf { it != 0 } ?: resRegionLight
                else -> resRegionLight
            }
            val regionDrawable = loadDrawableQuietly(ctx, regionResId)

            if (maxDrawable != null) {
                maxDrawable.setBounds(maxLeft, iconTop, maxLeft + iconSize, iconTop + iconSize)
                maxDrawable.draw(canvas)
            } else {
                drawMaximizeIcon(canvas, maxLeft, iconTop, iconSize, fgColor)
            }

            if (minDrawable != null) {
                minDrawable.setBounds(minLeft, iconTop, minLeft + iconSize, iconTop + iconSize)
                minDrawable.draw(canvas)
            } else {
                drawMinimizeIcon(canvas, minLeft, iconTop, iconSize, fgColor)
            }

            if (closeDrawable != null) {
                closeDrawable.setBounds(closeLeft, iconTop, closeLeft + iconSize, iconTop + iconSize)
                closeDrawable.draw(canvas)
            } else {
                drawCloseIcon(canvas, closeLeft, iconTop, iconSize, fgColor)
            }

            val pillW = (captionH * 155f / 124f).roundToInt().coerceAtMost((width * 0.25f).roundToInt())
            val pillH = (captionH * 12f / 124f).roundToInt().coerceAtLeast(8)
            val pillLeft = (width - pillW) / 2
            val pillTop = (captionH - pillH) / 2
            if (regionDrawable != null) {
                regionDrawable.setBounds(pillLeft, pillTop, pillLeft + pillW, pillTop + pillH)
                regionDrawable.draw(canvas)
            } else {
                val pillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = pillColor }
                canvas.drawRoundRect(
                    RectF(pillLeft.toFloat(), pillTop.toFloat(), (pillLeft + pillW).toFloat(), (pillTop + pillH).toFloat()),
                    pillH / 2f,
                    pillH / 2f,
                    pillPaint,
                )
            }
        } finally {
            runCatching { surface.unlockCanvasAndPost(canvas) }
        }
    }

    // Runs inside system_server on API 34+; use framework Context.getDrawable directly instead of AppCompat.
    @SuppressLint("UseCompatLoadingForDrawables")
    private fun loadDrawableQuietly(ctx: Context, resId: Int): Drawable? {
        if (resId == 0) return null
        return runCatching { ctx.getDrawable(resId)?.mutate() }.getOrNull()
    }

    private fun drawMaximizeIcon(canvas: Canvas, left: Int, top: Int, size: Int, color: Int) {
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color
            style = Paint.Style.STROKE
            strokeWidth = (size * 0.08f).coerceAtLeast(4f)
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        val pad = size * 0.24f
        val x0 = left + pad
        val y0 = top + pad
        val x1 = left + size - pad
        val y1 = top + size - pad
        val arm = size * 0.22f
        canvas.drawLine(x1 - arm, y0, x1, y0, paint)
        canvas.drawLine(x1, y0, x1, y0 + arm, paint)
        canvas.drawLine(x0, y1 - arm, x0, y1, paint)
        canvas.drawLine(x0, y1, x0 + arm, y1, paint)
    }

    private fun drawMinimizeIcon(canvas: Canvas, left: Int, top: Int, size: Int, color: Int) {
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color
            style = Paint.Style.STROKE
            strokeWidth = (size * 0.08f).coerceAtLeast(4f)
            strokeCap = Paint.Cap.ROUND
        }
        val pad = size * 0.24f
        val cy = top + size / 2f
        canvas.drawLine(left + pad, cy, left + size - pad, cy, paint)
    }

    private fun drawCloseIcon(canvas: Canvas, left: Int, top: Int, size: Int, color: Int) {
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color
            style = Paint.Style.STROKE
            strokeWidth = (size * 0.08f).coerceAtLeast(4f)
            strokeCap = Paint.Cap.ROUND
        }
        val pad = size * 0.26f
        canvas.drawLine(left + pad, top + pad, left + size - pad, top + size - pad, paint)
        canvas.drawLine(left + size - pad, top + pad, left + pad, top + size - pad, paint)
    }

    private companion object {
        const val RESIZE_MODE_UNRESIZEABLE = 0
        const val WR_SUFFIX = "_WindowReply"
        const val DEFAULT_CAPTION_HEIGHT_PX = 124
        const val ZTE_LAND_RATIO = 0.59f
        const val CAPTION_SCALE_WEIGHT = 0.5f
        const val MAX_CAPTION_SCALE_FACTOR = 1.5f
        const val DEFAULT_MIN_BTN_START_PX = 201.5f
        const val DEFAULT_MIN_BTN_END_PX = 282.1f
        const val DEFAULT_CORNER_RADIUS_PX = 40.0f
        const val INPUT_WINDOW_TYPE = 2022
        const val INPUT_CONFIG_NOT_FOCUSABLE = 4
        const val INPUT_DISPATCH_TIMEOUT_MS = 5000L
        const val DOUBLE_TAP_MS = 300L
        const val DEFAULT_TOUCH_SLOP = 24.0

        val GECKO_ACTIVITY_CLASS_PREFIXES = arrayOf(
            "org.mozilla.fenix.",
            "org.mozilla.focus.",
            "org.mozilla.gecko.",
            "org.mozilla.geckoview.",
            "org.mozilla.reference.browser.",
        )

        val GECKO_BROWSER_PACKAGE_PREFIXES = arrayOf(
            "org.mozilla.",
            "net.waterfox.",
            "org.ironfoxoss.",
            "org.torproject.torbrowser",
        )

        val GECKO_BROWSER_PACKAGES = setOf(
            "us.spotco.fennec_dos",
            "io.github.forkmaintainers.iceraven",
            "org.gnu.icecat",
            "app.zen_browser.android",
        )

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
