package org.lyaaz.fuckaios.hook

import android.annotation.SuppressLint
import android.os.IBinder
import android.os.SystemClock
import android.view.SurfaceControl
import io.github.libxposed.api.XposedInterface
import org.lyaaz.fuckaios.config.Feature
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.concurrent.ConcurrentHashMap

/**
 * Prevents share trampoline handoffs (e.g. QQ's `JumpActivity` -> `QPublicTransFragmentActivity`
 * with `overridePendingTransition(0, 0)`) and closing translucent share sheets
 * (`ChooserActivityZTE`) from prematurely aborting an in-flight WindowReply freeform open
 * animation in SystemUI's `DefaultTransitionHandler`.
 */
class FixFreeformShareTransitionHook : PackageHook {

    override val name: String = "FreeformShareTransition"
    override val targetPackage: String = "com.android.systemui"
    override val targetProcess: String = "com.android.systemui"

    private val wrTaskOpenTokens = ConcurrentHashMap<IBinder, Long>()

    private var handlerAnimationsField: Field? = null
    private var getIsWrFromChangeMethod: Method? = null
    private var getWrStateFromChangeMethod: Method? = null
    private var infoGetChangesMethod: Method? = null
    private var changeGetModeMethod: Method? = null
    private var changeGetFlagsMethod: Method? = null
    private var changeGetAnimOptionsMethod: Method? = null
    private var animOptGetTypeMethod: Method? = null
    private var animOptGetEnterResIdMethod: Method? = null
    private var animOptGetExitResIdMethod: Method? = null
    private var finishCallbackOnFinishedMethod: Method? = null

    @SuppressLint("BlockedPrivateApi")
    override fun hook(context: PackageHookContext) {
        val cl = context.classLoader
        val handlerClass = Class.forName(
            "com.android.wm.shell.transition.DefaultTransitionHandler",
            false,
            cl,
        )
        val transitionInfoClass = Class.forName("android.window.TransitionInfo", false, cl)
        val changeClass = Class.forName("android.window.TransitionInfo\$Change", false, cl)
        val animOptionsClass = Class.forName("android.window.TransitionInfo\$AnimationOptions", false, cl)
        val finishCallbackClass = Class.forName(
            "com.android.wm.shell.transition.Transitions\$TransitionFinishCallback",
            false,
            cl,
        )
        val wctClass = Class.forName("android.window.WindowContainerTransaction", false, cl)

        handlerAnimationsField = handlerClass.getDeclaredField("mAnimations").apply { isAccessible = true }
        getIsWrFromChangeMethod = handlerClass.getDeclaredMethod("getIsWindowContainerWrFromChange", changeClass)
        getWrStateFromChangeMethod = handlerClass.getDeclaredMethod("getWindowContainerWrStateFromChange", changeClass)
        infoGetChangesMethod = transitionInfoClass.getMethod("getChanges")
        changeGetModeMethod = changeClass.getMethod("getMode")
        changeGetFlagsMethod = changeClass.getMethod("getFlags")
        changeGetAnimOptionsMethod = changeClass.getMethod("getAnimationOptions")
        animOptGetTypeMethod = animOptionsClass.getMethod("getType")
        animOptGetEnterResIdMethod = animOptionsClass.getMethod("getEnterResId")
        animOptGetExitResIdMethod = animOptionsClass.getMethod("getExitResId")
        finishCallbackOnFinishedMethod = finishCallbackClass.getMethod("onTransitionFinished", wctClass)

        val startAnimationMethod = handlerClass.getDeclaredMethod(
            "startAnimation",
            IBinder::class.java,
            transitionInfoClass,
            SurfaceControl.Transaction::class.java,
            SurfaceControl.Transaction::class.java,
            finishCallbackClass,
        )
        val mergeAnimationMethod = handlerClass.getDeclaredMethod(
            "mergeAnimation",
            IBinder::class.java,
            transitionInfoClass,
            SurfaceControl.Transaction::class.java,
            SurfaceControl.Transaction::class.java,
            IBinder::class.java,
            finishCallbackClass,
        )

        context.hookMethod(
            executable = startAnimationMethod,
            localId = "sysui_default_transition_track_wr_open",
            hooker = XposedInterface.Hooker { chain ->
                if (context.isFeatureEnabled(Feature.AUTO_FREEFORM_SHARE)) {
                    runCatching {
                        val token = chain.getArg(0) as? IBinder
                        val info = chain.getArg(1)
                        if (token != null && info != null && isWrTaskOpenTransition(info)) {
                            val now = SystemClock.uptimeMillis()
                            if (wrTaskOpenTokens.size >= MAX_TRACKED_TOKENS) {
                                wrTaskOpenTokens.entries.removeIf { now - it.value > TOKEN_TTL_MS }
                            }
                            wrTaskOpenTokens[token] = now
                        }
                    }.onFailure { tr ->
                        context.logW("failed tracking WR task open transition", tr)
                    }
                }
                chain.proceed()
            },
        )

        context.hookMethod(
            executable = mergeAnimationMethod,
            localId = "sysui_default_transition_smooth_wr_merge",
            hooker = XposedInterface.Hooker { chain ->
                if (!context.isFeatureEnabled(Feature.AUTO_FREEFORM_SHARE)) {
                    return@Hooker chain.proceed()
                }
                val handled = runCatching {
                    maybeSmoothMergeIntoWrOpen(context, chain)
                }.onFailure { tr ->
                    context.logW("failed evaluating WR open transition merge", tr)
                }.getOrDefault(false)
                if (handled) {
                    return@Hooker null
                }
                chain.proceed()
            },
        )

        context.logI("hooked DefaultTransitionHandler for smooth freeform share transitions")
    }

    override fun onUnload() {
        wrTaskOpenTokens.clear()
    }

    private fun maybeSmoothMergeIntoWrOpen(
        context: PackageHookContext,
        chain: XposedInterface.Chain,
    ): Boolean {
        val handler = chain.thisObject ?: return false
        val info = chain.getArg(1) ?: return false
        val startT = chain.getArg(2) as? SurfaceControl.Transaction ?: return false
        val finishT = chain.getArg(3) as? SurfaceControl.Transaction
        val mergeTarget = chain.getArg(4) as? IBinder ?: return false
        val finishCallback = chain.getArg(5) ?: return false

        val openStartedAt = wrTaskOpenTokens[mergeTarget] ?: return false
        val now = SystemClock.uptimeMillis()
        if (now - openStartedAt > TOKEN_TTL_MS) {
            wrTaskOpenTokens.remove(mergeTarget)
            return false
        }

        val activeAnimations = handlerAnimationsField?.get(handler) as? Map<*, *> ?: return false
        if (!activeAnimations.containsKey(mergeTarget)) {
            wrTaskOpenTokens.remove(mergeTarget)
            return false
        }

        val reason = when {
            isZeroAnimIntraWrActivitySwitch(info) -> "wr_trampoline_switch"
            isTranslucentNonWrClose(info) -> "translucent_chooser_close"
            else -> return false
        }

        // Merge finishT into startT atomically before applying so:
        // 1. Intra-WR trampoline switches reparent the incoming Activity directly back into the
        //    0.7x-scaled WR Task in the same frame instead of flashing at 1.0x on the unscaled
        //    transition root leash until the parent open animation ends.
        // 2. Closing translucent share choosers hide immediately instead of lingering behind
        //    the freeform window until the open animation finishes.
        if (finishT != null) {
            startT.merge(finishT)
        }
        startT.apply()
        finishCallbackOnFinishedMethod?.invoke(finishCallback, null)
        context.logI("merged $reason into ongoing WR task open animation without aborting")
        return true
    }

    private fun isWrTaskOpenTransition(info: Any): Boolean {
        val changes = getChanges(info)
        if (changes.isEmpty()) return false
        for (change in changes) {
            if (change == null) continue
            if (isWrChange(change) && getWrState(change) == WR_STATE_TASK) {
                val mode = getMode(change)
                if (mode == TRANSIT_OPEN || mode == TRANSIT_TO_FRONT) {
                    return true
                }
            }
        }
        return false
    }

    private fun isZeroAnimIntraWrActivitySwitch(info: Any): Boolean {
        val changes = getChanges(info)
        if (changes.isEmpty()) return false
        for (change in changes) {
            if (change == null) return false
            if (!isWrChange(change) || getWrState(change) != WR_STATE_ACTIVITY) {
                return false
            }
            val animOptions = changeGetAnimOptionsMethod?.invoke(change)
            if (animOptions != null) {
                val type = (animOptGetTypeMethod?.invoke(animOptions) as? Int) ?: ANIM_NONE
                val enterRes = (animOptGetEnterResIdMethod?.invoke(animOptions) as? Int) ?: 0
                val exitRes = (animOptGetExitResIdMethod?.invoke(animOptions) as? Int) ?: 0
                val isZeroCustom = type == ANIM_CUSTOM && enterRes == 0 && exitRes == 0
                if (type != ANIM_NONE && !isZeroCustom) {
                    return false
                }
            }
        }
        return true
    }

    private fun isTranslucentNonWrClose(info: Any): Boolean {
        val changes = getChanges(info)
        if (changes.size != 1) return false
        val change = changes[0] ?: return false
        if (isWrChange(change)) return false
        val flags = getFlags(change)
        if ((flags and FLAG_TRANSLUCENT) == 0) return false
        val mode = getMode(change)
        return mode == TRANSIT_CLOSE || mode == TRANSIT_TO_BACK
    }

    private fun getChanges(info: Any): List<*> {
        return (infoGetChangesMethod?.invoke(info) as? List<*>) ?: emptyList<Any>()
    }

    private fun isWrChange(change: Any): Boolean {
        return (getIsWrFromChangeMethod?.invoke(null, change) as? Boolean) ?: false
    }

    private fun getWrState(change: Any): Int {
        return (getWrStateFromChangeMethod?.invoke(null, change) as? Int) ?: 0
    }

    private fun getMode(change: Any): Int {
        return (changeGetModeMethod?.invoke(change) as? Int) ?: 0
    }

    private fun getFlags(change: Any): Int {
        return (changeGetFlagsMethod?.invoke(change) as? Int) ?: 0
    }

    private companion object {
        const val TRANSIT_OPEN = 1
        const val TRANSIT_CLOSE = 2
        const val TRANSIT_TO_FRONT = 3
        const val TRANSIT_TO_BACK = 4

        const val FLAG_TRANSLUCENT = 4

        const val WR_STATE_TASK = 1
        const val WR_STATE_ACTIVITY = 3

        const val ANIM_NONE = 0
        const val ANIM_CUSTOM = 1

        const val MAX_TRACKED_TOKENS = 8
        const val TOKEN_TTL_MS = 2000L
    }
}
