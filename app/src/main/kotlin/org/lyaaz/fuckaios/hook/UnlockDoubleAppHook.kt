package org.lyaaz.fuckaios.hook

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.provider.Settings
import io.github.libxposed.api.XposedInterface
import org.lyaaz.fuckaios.config.Feature
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.concurrent.atomic.AtomicBoolean

class UnlockDoubleAppHook : PackageHook {

    override val name: String = "UnlockDoubleApp"

    override val targetPackage: String = TARGET_PACKAGE

    private val inGetSupportApps = ThreadLocal<Boolean>()
    private val syncedCustomList = AtomicBoolean(false)

    override fun matches(packageName: String, processName: String, isFirstPackage: Boolean): Boolean {
        return isFirstPackage && packageName == targetPackage
    }

    override fun hook(context: PackageHookContext) {
        val updateUtilsClass = resolveClass(context, UPDATE_UTILS_CLASS)
        val contextField = updateUtilsClass.getDeclaredField("mContext").apply { isAccessible = true }
        val pmField = updateUtilsClass.getDeclaredField("mPm").apply { isAccessible = true }
        val supportSystemWhiteListMethod = runCatching {
            updateUtilsClass.getDeclaredMethod("getSupportSystemAppWhiteList").apply { isAccessible = true }
        }.getOrNull()

        val getSupportAppsMethod = updateUtilsClass.getDeclaredMethod("getSupportApps")
        val getSupportAppsLocalMethod = updateUtilsClass.getDeclaredMethod("getSupportAppsLocal")

        context.hookMethod(
            executable = getSupportAppsMethod,
            localId = "doubleapp_get_support_apps",
            hooker = XposedInterface.Hooker { chain ->
                val instance = chain.thisObject
                if (!context.isFeatureEnabled(Feature.UNLOCK_DOUBLE_APP)) {
                    val original = chain.proceed()
                    if (syncedCustomList.compareAndSet(true, false)) {
                        syncGlobalSettingQuietly(context, instance, contextField, original)
                    }
                    return@Hooker original
                }

                val previous = inGetSupportApps.get() ?: false
                inGetSupportApps.set(true)
                val baseResult = try {
                    chain.proceed()
                } finally {
                    if (previous) {
                        inGetSupportApps.set(true)
                    } else {
                        inGetSupportApps.remove()
                    }
                }

                val unlocked = runCatching {
                    buildUnlockedSupportApps(
                        instance = instance,
                        contextField = contextField,
                        pmField = pmField,
                        supportSystemWhiteListMethod = supportSystemWhiteListMethod,
                        baseResult = baseResult,
                    )
                }.onFailure { tr ->
                    context.logW("failed to build unlocked support apps in getSupportApps; falling back", tr)
                }.getOrNull() ?: return@Hooker baseResult

                syncGlobalSettingQuietly(context, instance, contextField, unlocked)
                syncedCustomList.set(true)
                unlocked
            },
        )

        context.hookMethod(
            executable = getSupportAppsLocalMethod,
            localId = "doubleapp_get_support_apps_local",
            hooker = XposedInterface.Hooker { chain ->
                if (!context.isFeatureEnabled(Feature.UNLOCK_DOUBLE_APP) || inGetSupportApps.get() == true) {
                    return@Hooker chain.proceed()
                }
                val instance = chain.thisObject
                val baseResult = chain.proceed()
                val unlocked = runCatching {
                    buildUnlockedSupportApps(
                        instance = instance,
                        contextField = contextField,
                        pmField = pmField,
                        supportSystemWhiteListMethod = supportSystemWhiteListMethod,
                        baseResult = baseResult,
                    )
                }.onFailure { tr ->
                    context.logW("failed to build unlocked support apps in getSupportAppsLocal; falling back", tr)
                }.getOrNull() ?: return@Hooker baseResult

                syncGlobalSettingQuietly(context, instance, contextField, unlocked)
                syncedCustomList.set(true)
                unlocked
            },
        )

        runCatching {
            val utilsClass = resolveClass(context, UTILS_CLASS)
            val showLimitedAppsMethod = utilsClass.getDeclaredMethod("showLimitedApps", Context::class.java)
            context.hookMethod(
                executable = showLimitedAppsMethod,
                localId = "doubleapp_show_limited_apps",
                hooker = XposedInterface.Hooker { chain ->
                    if (context.isFeatureEnabled(Feature.UNLOCK_DOUBLE_APP)) {
                        return@Hooker false
                    }
                    chain.proceed()
                },
            )
        }.onFailure { tr ->
            context.logW("unable to hook $UTILS_CLASS.showLimitedApps", tr)
        }

        context.logI("hooked $UPDATE_UTILS_CLASS successfully (process=${context.processName})")
    }

    // Runs inside com.zte.doubleapp (system app with package visibility), not the module's own process.
    @SuppressLint("QueryPermissionsNeeded")
    private fun buildUnlockedSupportApps(
        instance: Any?,
        contextField: Field,
        pmField: Field,
        supportSystemWhiteListMethod: Method?,
        baseResult: Any?,
    ): ArrayList<String> {
        val merged = LinkedHashSet<String>()

        if (baseResult is Collection<*>) {
            for (item in baseResult) {
                val pkg = item as? String
                if (!pkg.isNullOrEmpty() && pkg != TARGET_PACKAGE) {
                    merged.add(pkg)
                }
            }
        }

        if (instance != null && supportSystemWhiteListMethod != null) {
            runCatching {
                val sysWhiteList = supportSystemWhiteListMethod.invoke(instance) as? Collection<*>
                if (sysWhiteList != null) {
                    for (item in sysWhiteList) {
                        val pkg = item as? String
                        if (!pkg.isNullOrEmpty() && pkg != TARGET_PACKAGE) {
                            merged.add(pkg)
                        }
                    }
                }
            }
        }

        val pm = resolvePackageManager(instance, contextField, pmField)
        if (pm != null) {
            val launcherIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            val resolved = pm.queryIntentActivities(launcherIntent, 0)
            for (ri in resolved) {
                val appInfo = ri.activityInfo?.applicationInfo ?: continue
                val pkg = appInfo.packageName ?: continue
                if (pkg == TARGET_PACKAGE) continue
                // Exclude system apps because UnInstallSystemAppsWorker removes non-whitelisted
                // FLAG_SYSTEM packages from user 999 on every reboot.
                if ((appInfo.flags and ApplicationInfo.FLAG_SYSTEM) == 0) {
                    merged.add(pkg)
                }
            }
        }

        return ArrayList(merged)
    }

    private fun resolvePackageManager(
        instance: Any?,
        contextField: Field,
        pmField: Field,
    ): PackageManager? {
        if (instance == null) return null
        val pm = runCatching { pmField.get(instance) as? PackageManager }.getOrNull()
        if (pm != null) return pm
        val ctx = runCatching { contextField.get(instance) as? Context }.getOrNull()
        return ctx?.packageManager
    }

    private fun syncGlobalSettingQuietly(
        context: PackageHookContext,
        instance: Any?,
        contextField: Field,
        packages: Any?,
    ) {
        if (instance == null || packages !is Collection<*>) return
        val appContext = runCatching { contextField.get(instance) as? Context }.getOrNull() ?: return
        val serialized = packages.toString()
        runCatching {
            val resolver = appContext.contentResolver
            val current = Settings.Global.getString(resolver, DOUBLEAPP_PACKAGE_NAME_KEY)
            if (current != serialized) {
                Settings.Global.putString(resolver, DOUBLEAPP_PACKAGE_NAME_KEY, serialized)
                context.logI("synced Settings.Global.$DOUBLEAPP_PACKAGE_NAME_KEY (count=${packages.size})")
            }
        }.onFailure { tr ->
            context.logW("failed to sync Settings.Global.$DOUBLEAPP_PACKAGE_NAME_KEY", tr)
        }
    }

    private fun resolveClass(context: PackageHookContext, className: String): Class<*> {
        try {
            return Class.forName(className, false, context.classLoader)
        } catch (firstError: Throwable) {
            val appCl = runCatching {
                val atClass = Class.forName("android.app.ActivityThread")
                atClass.getMethod("currentApplication").invoke(null)?.javaClass?.classLoader
            }.getOrNull()
            if (appCl != null && appCl !== context.classLoader) {
                return Class.forName(className, false, appCl)
            }
            throw firstError
        }
    }

    private companion object {
        const val TARGET_PACKAGE = "com.zte.cn.doubleapp"
        const val UPDATE_UTILS_CLASS = "com.zte.cn.doubleapp.common.UpdateUtils"
        const val UTILS_CLASS = "com.zte.cn.doubleapp.common.Utils"
        const val DOUBLEAPP_PACKAGE_NAME_KEY = "doubleapp_package_name"
    }
}
