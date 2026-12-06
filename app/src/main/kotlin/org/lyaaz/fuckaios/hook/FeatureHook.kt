package org.lyaaz.fuckaios.hook

import android.content.pm.ApplicationInfo
import android.util.Log
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedInterface.ExceptionMode
import io.github.libxposed.api.XposedInterface.HookHandle
import io.github.libxposed.api.XposedInterface.Hooker
import org.lyaaz.fuckaios.config.Feature
import org.lyaaz.fuckaios.config.ModuleConfig
import java.lang.reflect.Executable

const val LOG_TAG = "FuckAIOS"

object ModuleLog {
    fun log(
        module: XposedInterface,
        priority: Int,
        message: String,
        tr: Throwable? = null,
    ) {
        if (tr != null) {
            runCatching { module.log(priority, LOG_TAG, message, tr) }
        } else {
            runCatching { module.log(priority, LOG_TAG, message) }
        }
    }
}

interface SystemServerHook {
    val name: String
    fun hook(context: SystemServerHookContext)
    fun onUnload() {}
}

interface PackageHook {
    val name: String
    val targetPackage: String?
        get() = null
    val targetProcess: String?
        get() = null

    fun matches(packageName: String, processName: String, isFirstPackage: Boolean): Boolean {
        val packageMatched = targetPackage == null || targetPackage == packageName
        val processMatched = targetProcess == null || targetProcess == processName
        return packageMatched && processMatched
    }

    fun hook(context: PackageHookContext)
    fun onUnload() {}
}

data class LoadedPackageSnapshot(
    val packageName: String,
    val classLoader: ClassLoader,
    val applicationInfo: ApplicationInfo,
    val isFirstPackage: Boolean,
)

class HotReloadHookRegistry(
    oldHandles: List<HookHandle>,
    private val apiVersion: Int,
) {
    private val remainingById = LinkedHashMap<String, HookHandle>()
    private val remainingUnkeyed = ArrayList<HookHandle>()

    init {
        if (apiVersion >= XposedInterface.API_102) {
            for (handle in oldHandles) {
                val id = runCatching { handle.id }.getOrNull()
                if (!id.isNullOrEmpty() && !remainingById.containsKey(id)) {
                    remainingById[id] = handle
                } else {
                    remainingUnkeyed.add(handle)
                }
            }
        } else {
            remainingUnkeyed.addAll(oldHandles)
        }
    }

    fun findMatchingHandle(fullId: String, executable: Executable): HookHandle? {
        if (apiVersion < XposedInterface.API_102) {
            return null
        }
        val existing = remainingById[fullId] ?: return null
        return if (existing.executable == executable) existing else null
    }

    fun consumeHandle(fullId: String) {
        remainingById.remove(fullId)
    }

    fun unhookRemaining(module: XposedInterface) {
        val stale = ArrayList<HookHandle>(remainingById.size + remainingUnkeyed.size)
        stale.addAll(remainingById.values)
        stale.addAll(remainingUnkeyed)
        remainingById.clear()
        remainingUnkeyed.clear()
        if (stale.isEmpty()) {
            return
        }
        var unhookedCount = 0
        for (handle in stale) {
            runCatching {
                handle.unhook()
                unhookedCount++
            }.onFailure { tr ->
                ModuleLog.log(
                    module,
                    Log.WARN,
                    "[HotReload] failed to unhook stale handle ${handle.executable}",
                    tr,
                )
            }
        }
        ModuleLog.log(
            module,
            Log.INFO,
            "[HotReload] unhooked $unhookedCount/${stale.size} stale handle(s)",
        )
    }
}

sealed class BaseHookContext(
    val module: XposedInterface,
    val processName: String,
    val classLoader: ClassLoader,
    val config: ModuleConfig,
    protected val featureName: String,
    private val hotReloadRegistry: HotReloadHookRegistry?,
) {
    val isHotReload: Boolean
        get() = hotReloadRegistry != null

    fun isFeatureEnabled(feature: Feature): Boolean = config.isEnabled(feature)

    fun hookMethod(
        executable: Executable,
        localId: String,
        priority: Int = XposedInterface.PRIORITY_DEFAULT,
        exceptionMode: ExceptionMode = ExceptionMode.PROTECTIVE,
        hooker: Hooker,
    ): HookHandle {
        val fullId = "$featureName:$localId"
        val supportsApi102 = module.apiVersion >= XposedInterface.API_102
        if (supportsApi102 && hotReloadRegistry != null) {
            val oldHandle = hotReloadRegistry.findMatchingHandle(fullId, executable)
            if (oldHandle != null) {
                val replaced = oldHandle.replaceHook(hooker)
                hotReloadRegistry.consumeHandle(fullId)
                HookDispatcher.recordHandle(fullId, executable, replaced)
                logI("hot-replaced hook [$fullId] on ${executable.declaringClass.simpleName}.${executable.name}")
                return replaced
            }
        } else {
            val existing = HookDispatcher.findRecordedHandle(fullId, executable)
            if (existing != null) {
                return existing
            }
        }

        val builder = module.hook(executable)
            .setPriority(priority)
            .setExceptionMode(exceptionMode)
        if (supportsApi102) {
            builder.setId(fullId)
        }
        return builder.intercept(hooker).also { handle ->
            HookDispatcher.recordHandle(fullId, executable, handle)
        }
    }

    fun logI(message: String) {
        ModuleLog.log(module, Log.INFO, "[$featureName] $message")
    }

    fun logW(message: String, tr: Throwable? = null) {
        ModuleLog.log(module, Log.WARN, "[$featureName] $message", tr)
    }

    fun logE(message: String, tr: Throwable? = null) {
        ModuleLog.log(module, Log.ERROR, "[$featureName] $message", tr)
    }
}

class SystemServerHookContext(
    module: XposedInterface,
    processName: String,
    classLoader: ClassLoader,
    config: ModuleConfig,
    featureName: String,
    hotReloadRegistry: HotReloadHookRegistry? = null,
) : BaseHookContext(module, processName, classLoader, config, featureName, hotReloadRegistry)

class PackageHookContext(
    module: XposedInterface,
    processName: String,
    val packageName: String,
    classLoader: ClassLoader,
    val applicationInfo: ApplicationInfo,
    val isFirstPackage: Boolean,
    config: ModuleConfig,
    featureName: String,
    hotReloadRegistry: HotReloadHookRegistry? = null,
) : BaseHookContext(module, processName, classLoader, config, featureName, hotReloadRegistry)
