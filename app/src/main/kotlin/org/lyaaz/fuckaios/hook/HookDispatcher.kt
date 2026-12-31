package org.lyaaz.fuckaios.hook

import android.util.Log
import io.github.libxposed.api.XposedInterface
import org.lyaaz.fuckaios.config.ModuleConfig
import java.lang.reflect.Executable
import java.util.concurrent.ConcurrentHashMap

object HookDispatcher {

    private val recordedHandles = ConcurrentHashMap<Pair<String, Executable>, XposedInterface.HookHandle>()

    private val systemServerHooks: List<SystemServerHook> = listOf(
        DisableStrongAuthTimeoutHook(),
        DisablePackageInstallerHijackHook(),
        DisableGameModeBgCleanupHook(),
        UnlockSuperResolutionHook(),
        FixFreeformCompatHook(),
        ManageFreeformCaptionHook(),
        FixFreeformImeHook(),
        AutoFreeformShareHook(),
        SyncDoubleAppResolverHook(),
        UnlockCnGmsHook(),
        DisableGmsOptimizerHook(),
        EnableCustomAssistantHook(),
    )

    private val packageHooks: List<PackageHook> = listOf(
        FixVpnNetworkSpeedHook(),
        DisableGameLaunchAutoCleanHook(),
        RestoreClipboardOverlayHook(),
        FixFreeformCaptionHook(),
        FixFreeformShareTransitionHook(),
        KeepHighPowerAlertOnUpdateHook(),
        UnlockDoubleAppHook(),
        EnableCustomAssistantUiHook(),
    )

    fun findRecordedHandle(fullId: String, executable: Executable): XposedInterface.HookHandle? {
        return recordedHandles[fullId to executable]
    }

    fun recordHandle(fullId: String, executable: Executable, handle: XposedInterface.HookHandle) {
        recordedHandles[fullId to executable] = handle
    }

    fun dispatchSystemServer(
        module: XposedInterface,
        processName: String,
        classLoader: ClassLoader,
        config: ModuleConfig,
        hotReloadRegistry: HotReloadHookRegistry? = null,
    ) {
        val mode = if (hotReloadRegistry != null) "hot-reload" else "cold-start"
        ModuleLog.log(
            module,
            Log.INFO,
            "[Dispatcher] system_server dispatch ($mode, process=$processName, hooks=${systemServerHooks.size})",
        )
        for (hook in systemServerHooks) {
            runCatching {
                val context = SystemServerHookContext(
                    module = module,
                    processName = processName,
                    classLoader = classLoader,
                    config = config,
                    featureName = hook.name,
                    hotReloadRegistry = hotReloadRegistry,
                )
                hook.hook(context)
            }.onFailure { tr ->
                ModuleLog.log(
                    module,
                    Log.ERROR,
                    "[${hook.name}] isolated failure during system_server hook registration ($mode)",
                    tr,
                )
            }
        }
    }

    fun dispatchPackageReady(
        module: XposedInterface,
        processName: String,
        snapshot: LoadedPackageSnapshot,
        config: ModuleConfig,
        hotReloadRegistry: HotReloadHookRegistry? = null,
    ) {
        val mode = if (hotReloadRegistry != null) "hot-reload" else "cold-start"
        val matchedHooks = packageHooks.filter { hook ->
            hook.matches(snapshot.packageName, processName, snapshot.isFirstPackage)
        }
        ModuleLog.log(
            module,
            Log.INFO,
            "[Dispatcher] package dispatch ($mode, pkg=${snapshot.packageName}, process=$processName, " +
                "first=${snapshot.isFirstPackage}, matched=${matchedHooks.size})",
        )
        for (hook in matchedHooks) {
            runCatching {
                val context = PackageHookContext(
                    module = module,
                    processName = processName,
                    packageName = snapshot.packageName,
                    classLoader = snapshot.classLoader,
                    applicationInfo = snapshot.applicationInfo,
                    isFirstPackage = snapshot.isFirstPackage,
                    config = config,
                    featureName = hook.name,
                    hotReloadRegistry = hotReloadRegistry,
                )
                hook.hook(context)
            }.onFailure { tr ->
                ModuleLog.log(
                    module,
                    Log.ERROR,
                    "[${hook.name}] isolated failure during package hook registration " +
                        "($mode, pkg=${snapshot.packageName}, process=$processName)",
                    tr,
                )
            }
        }
    }

    fun onUnload(module: XposedInterface) {
        recordedHandles.clear()
        for (hook in systemServerHooks) {
            runCatching { hook.onUnload() }.onFailure { tr ->
                ModuleLog.log(module, Log.WARN, "[${hook.name}] error during onUnload", tr)
            }
        }
        for (hook in packageHooks) {
            runCatching { hook.onUnload() }.onFailure { tr ->
                ModuleLog.log(module, Log.WARN, "[${hook.name}] error during onUnload", tr)
            }
        }
    }
}
