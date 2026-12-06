package org.lyaaz.fuckaios.hook

import android.annotation.SuppressLint
import android.content.Context
import android.view.LayoutInflater
import io.github.libxposed.api.XposedInterface
import org.lyaaz.fuckaios.config.Feature
import java.lang.reflect.Method
import java.util.concurrent.atomic.AtomicBoolean

class FixFreeformCaptionHook : PackageHook {

    override val name: String = "FreeformCaption"

    private val inInflateCaption = ThreadLocal.withInitial { false }
    private val loggedOnce = AtomicBoolean(false)

    override fun matches(
        packageName: String,
        processName: String,
        isFirstPackage: Boolean,
    ): Boolean {
        return isFirstPackage && packageName !in EXCLUDED_PACKAGES
    }

    @SuppressLint("BlockedPrivateApi")
    override fun hook(context: PackageHookContext) {
        val decorViewClass = Class.forName(
            "com.android.internal.policy.DecorView",
            false,
            context.classLoader,
        )
        val inflateCaptionMethod = decorViewClass.getDeclaredMethod(
            "inflateDecorCaptionView",
            LayoutInflater::class.java,
        )
        val inflateCaptionWrMethod = runCatching {
            decorViewClass.getDeclaredMethod(
                "inflateDecorCaptionViewWr",
                LayoutInflater::class.java,
            )
        }.getOrNull()
        val layoutInflaterFromMethod = LayoutInflater::class.java.getDeclaredMethod(
            "from",
            Context::class.java,
        )

        val scopeGuard = XposedInterface.Hooker { chain ->
            if (!context.isFeatureEnabled(Feature.FREEFORM_CAPTION)) {
                return@Hooker chain.proceed()
            }
            val alreadyIn = inInflateCaption.get() == true
            if (alreadyIn) {
                return@Hooker chain.proceed()
            }
            inInflateCaption.set(true)
            try {
                chain.proceed()
            } finally {
                inInflateCaption.set(false)
            }
        }

        context.hookMethod(
            executable = inflateCaptionMethod,
            localId = "decor_inflate_caption",
            hooker = scopeGuard,
        )
        if (inflateCaptionWrMethod != null) {
            context.hookMethod(
                executable = inflateCaptionWrMethod,
                localId = "decor_inflate_caption_wr",
                hooker = scopeGuard,
            )
        }

        context.hookMethod(
            executable = layoutInflaterFromMethod,
            localId = "layout_inflater_from_clean_caption",
            hooker = XposedInterface.Hooker { chain ->
                if (!context.isFeatureEnabled(Feature.FREEFORM_CAPTION) || inInflateCaption.get() != true) {
                    return@Hooker chain.proceed()
                }
                val targetContext = chain.getArg(0) as? Context ?: return@Hooker chain.proceed()
                val appContext = runCatching { targetContext.applicationContext }.getOrNull()
                    ?: return@Hooker chain.proceed()
                if (appContext === targetContext) {
                    return@Hooker chain.proceed()
                }

                inInflateCaption.set(false)
                val cleanInflater = try {
                    runCatching {
                        LayoutInflater.from(appContext).cloneInContext(targetContext)
                    }.onFailure { tr ->
                        context.logW("failed to create clean LayoutInflater for DecorCaptionViewWr", tr)
                    }.getOrNull()
                } finally {
                    inInflateCaption.set(true)
                }

                if (cleanInflater != null) {
                    if (loggedOnce.compareAndSet(false, true)) {
                        context.logI(
                            "bypassed Activity LayoutInflater factory for DecorCaptionViewWr in ${context.packageName}",
                        )
                    }
                    return@Hooker cleanInflater
                }
                chain.proceed()
            },
        )

        deoptimizeQuietly(context, decorViewClass, "createDecorCaptionView", LayoutInflater::class.java)
        deoptimizeQuietly(context, inflateCaptionMethod)
        if (inflateCaptionWrMethod != null) {
            deoptimizeQuietly(context, inflateCaptionWrMethod)
        }

        context.logI("hooked DecorView caption inflation for ${context.packageName}")
    }

    private fun deoptimizeQuietly(
        context: PackageHookContext,
        clazz: Class<*>,
        methodName: String,
        vararg paramTypes: Class<*>,
    ) {
        runCatching {
            val method = clazz.getDeclaredMethod(methodName, *paramTypes)
            deoptimizeQuietly(context, method)
        }.onFailure { tr ->
            context.logW("failed to locate ${clazz.simpleName}.$methodName for deoptimize", tr)
        }
    }

    private fun deoptimizeQuietly(context: PackageHookContext, method: Method) {
        runCatching {
            if (!context.module.deoptimize(method)) {
                context.logW("deoptimize returned false for ${method.declaringClass.simpleName}.${method.name}")
            }
        }.onFailure { tr ->
            context.logW("failed to deoptimize ${method.declaringClass.simpleName}.${method.name}", tr)
        }
    }

    private companion object {
        val EXCLUDED_PACKAGES = setOf(
            "android",
            "com.android.systemui",
            "cn.nubia.gameassist",
        )
    }
}
