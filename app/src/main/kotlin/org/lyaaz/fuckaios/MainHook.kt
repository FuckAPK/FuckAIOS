package org.lyaaz.fuckaios

import android.content.pm.ApplicationInfo
import android.util.Log
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface.HotReloadedParam
import io.github.libxposed.api.XposedModuleInterface.HotReloadingParam
import io.github.libxposed.api.XposedModuleInterface.ModuleLoadedParam
import io.github.libxposed.api.XposedModuleInterface.PackageReadyParam
import io.github.libxposed.api.XposedModuleInterface.SystemServerStartingParam
import org.lyaaz.fuckaios.config.ModuleConfig
import org.lyaaz.fuckaios.hook.HookDispatcher
import org.lyaaz.fuckaios.hook.HotReloadHookRegistry
import org.lyaaz.fuckaios.hook.LoadedPackageSnapshot
import org.lyaaz.fuckaios.hook.ModuleLog
import java.util.concurrent.ConcurrentHashMap

class MainHook : XposedModule() {

    @Volatile
    private var processName: String = ""

    @Volatile
    private var isSystemServer: Boolean = false

    @Volatile
    private var systemServerClassLoader: ClassLoader? = null

    private val loadedPackages = ConcurrentHashMap<String, LoadedPackageSnapshot>()
    private val moduleConfig = ModuleConfig()

    override fun onModuleLoaded(param: ModuleLoadedParam) {
        processName = param.processName
        isSystemServer = param.isSystemServer
        val hotReloadCapable = apiVersion >= XposedInterface.API_102
        ModuleLog.log(
            this,
            Log.INFO,
            "[MainHook] loaded v${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}) " +
                "process=$processName isSystemServer=$isSystemServer " +
                "framework=$frameworkName $frameworkVersion (api=$apiVersion, hotReload=$hotReloadCapable)",
        )
        moduleConfig.attach(this)
    }

    override fun onSystemServerStarting(param: SystemServerStartingParam) {
        if (!isSystemServer) {
            ModuleLog.log(
                this,
                Log.WARN,
                "[MainHook] ignoring onSystemServerStarting outside system_server (process=$processName)",
            )
            return
        }
        systemServerClassLoader = param.classLoader
        HookDispatcher.dispatchSystemServer(
            module = this,
            processName = processName,
            classLoader = param.classLoader,
            config = moduleConfig,
        )
    }

    override fun onPackageReady(param: PackageReadyParam) {
        val snapshot = LoadedPackageSnapshot(
            packageName = param.packageName,
            classLoader = param.classLoader,
            applicationInfo = param.applicationInfo,
            isFirstPackage = param.isFirstPackage,
        )
        loadedPackages.compute(param.packageName) { _, existing ->
            when {
                existing == null -> snapshot
                existing.isFirstPackage && !snapshot.isFirstPackage -> existing
                hasNonEmptyDexPath(existing.classLoader) && !hasNonEmptyDexPath(snapshot.classLoader) -> existing
                else -> snapshot
            }
        }
        HookDispatcher.dispatchPackageReady(
            module = this,
            processName = processName,
            snapshot = loadedPackages[param.packageName] ?: snapshot,
            config = moduleConfig,
        )
    }

    override fun onHotReloading(param: HotReloadingParam): Boolean {
        if (apiVersion < XposedInterface.API_102) {
            ModuleLog.log(
                this,
                Log.WARN,
                "[MainHook] rejecting hot reload on unsupported api=$apiVersion",
            )
            return false
        }
        HookDispatcher.onUnload(this)
        moduleConfig.detach()
        param.setSavedInstanceState(buildCrossClassLoaderState())
        ModuleLog.log(
            this,
            Log.INFO,
            "[MainHook] preparing hot reload (process=$processName, isSystemServer=$isSystemServer, " +
                "hasSystemClassLoader=${systemServerClassLoader != null}, packages=${loadedPackages.size})",
        )
        return true
    }

    override fun onHotReloaded(param: HotReloadedParam) {
        processName = param.processName
        isSystemServer = param.isSystemServer
        if (apiVersion < XposedInterface.API_102) {
            ModuleLog.log(
                this,
                Log.WARN,
                "[MainHook] ignoring onHotReloaded on unsupported api=$apiVersion",
            )
            return
        }

        restoreCrossClassLoaderState(param.savedInstanceState)
        moduleConfig.attach(this)
        val oldHandles = param.oldHookHandles
        ModuleLog.log(
            this,
            Log.INFO,
            "[MainHook] hot reloaded v${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}) " +
                "process=$processName isSystemServer=$isSystemServer " +
                "framework=$frameworkName $frameworkVersion (api=$apiVersion) " +
                "oldHandles=${oldHandles.size} packages=${loadedPackages.size}",
        )

        val registry = HotReloadHookRegistry(oldHandles, apiVersion)
        val sysClassLoader = systemServerClassLoader
        if (isSystemServer && sysClassLoader != null) {
            HookDispatcher.dispatchSystemServer(
                module = this,
                processName = processName,
                classLoader = sysClassLoader,
                config = moduleConfig,
                hotReloadRegistry = registry,
            )
        }
        for (snapshot in loadedPackages.values) {
            HookDispatcher.dispatchPackageReady(
                module = this,
                processName = processName,
                snapshot = snapshot,
                config = moduleConfig,
                hotReloadRegistry = registry,
            )
        }
        registry.unhookRemaining(this)
    }

    /**
     * Store only boot/framework classes so the next generation's ClassLoader can safely read them.
     */
    private fun buildCrossClassLoaderState(): HashMap<String, Any?> {
        val packages = ArrayList<HashMap<String, Any?>>(loadedPackages.size)
        for (snapshot in loadedPackages.values) {
            val entry = HashMap<String, Any?>(4)
            entry[KEY_PACKAGE_NAME] = snapshot.packageName
            entry[KEY_CLASS_LOADER] = snapshot.classLoader
            entry[KEY_APPLICATION_INFO] = snapshot.applicationInfo
            entry[KEY_IS_FIRST_PACKAGE] = snapshot.isFirstPackage
            packages.add(entry)
        }
        val state = HashMap<String, Any?>(2)
        state[KEY_SYSTEM_SERVER_CLASS_LOADER] = systemServerClassLoader
        state[KEY_PACKAGES] = packages
        return state
    }

    private fun restoreCrossClassLoaderState(rawState: Any?) {
        val state = rawState as? Map<*, *> ?: return
        systemServerClassLoader = state[KEY_SYSTEM_SERVER_CLASS_LOADER] as? ClassLoader
        val rawPackages = state[KEY_PACKAGES] as? List<*> ?: return
        for (item in rawPackages) {
            val entry = item as? Map<*, *> ?: continue
            val pkgName = entry[KEY_PACKAGE_NAME] as? String ?: continue
            val cl = entry[KEY_CLASS_LOADER] as? ClassLoader ?: continue
            val appInfo = entry[KEY_APPLICATION_INFO] as? ApplicationInfo ?: continue
            val isFirst = entry[KEY_IS_FIRST_PACKAGE] as? Boolean ?: false
            loadedPackages[pkgName] = LoadedPackageSnapshot(
                packageName = pkgName,
                classLoader = cl,
                applicationInfo = appInfo,
                isFirstPackage = isFirst,
            )
        }
    }

    private fun hasNonEmptyDexPath(classLoader: ClassLoader): Boolean {
        val desc = classLoader.toString()
        return !desc.contains("DexPathList[[]")
    }

    private companion object {
        const val KEY_SYSTEM_SERVER_CLASS_LOADER = "systemServerClassLoader"
        const val KEY_PACKAGES = "packages"
        const val KEY_PACKAGE_NAME = "packageName"
        const val KEY_CLASS_LOADER = "classLoader"
        const val KEY_APPLICATION_INFO = "applicationInfo"
        const val KEY_IS_FIRST_PACKAGE = "isFirstPackage"
    }
}
