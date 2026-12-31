package org.lyaaz.fuckaios.config

import android.content.SharedPreferences
import android.util.Log
import io.github.libxposed.api.XposedInterface
import org.lyaaz.fuckaios.hook.ModuleLog
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

object FeaturePrefs {
    const val PREFS_NAME = "fuckaios_prefs"
}

enum class Feature(
    val prefKey: String,
    val defaultEnabled: Boolean = true,
) {
    STRONG_AUTH_TIMEOUT("disable_strong_auth_timeout"),
    PACKAGE_INSTALLER_HIJACK("disable_package_installer_hijack"),
    VPN_NETWORK_SPEED("fix_vpn_network_speed"),
    CLIPBOARD_OVERLAY("restore_clipboard_overlay"),
    GAME_MODE_AUTO_CLEANUP("disable_game_mode_auto_cleanup"),
    UNLOCK_SUPER_RESOLUTION("unlock_super_resolution"),
    FREEFORM_COMPAT("fix_freeform_compat"),
    FREEFORM_CAPTION("fix_freeform_caption"),
    AUTO_FREEFORM_SHARE("auto_freeform_share"),
    AUTO_FREEFORM_SHARE_IMMERSIVE_ONLY("auto_freeform_share_immersive_only", defaultEnabled = false),
    KEEP_HIGH_POWER_ALERT_ON_UPDATE("keep_high_power_alert_on_update"),
    UNLOCK_DOUBLE_APP("unlock_double_app"),
    UNLOCK_CN_GMS("unlock_cn_gms"),
    ENABLE_CUSTOM_ASSISTANT("enable_custom_assistant"),
    ;

    companion object {
        private val byKey: Map<String, Feature> = entries.associateBy { it.prefKey }

        fun fromKey(key: String): Feature? = byKey[key]
    }
}

class ModuleConfig {

    private val enabledFlags: Array<AtomicBoolean> = Array(Feature.entries.size) { index ->
        AtomicBoolean(Feature.entries[index].defaultEnabled)
    }
    private val changeListeners = CopyOnWriteArrayList<(Feature, Boolean) -> Unit>()

    @Volatile
    private var attachedPrefs: SharedPreferences? = null

    @Volatile
    private var attachedListener: SharedPreferences.OnSharedPreferenceChangeListener? = null

    fun isEnabled(feature: Feature): Boolean = enabledFlags[feature.ordinal].get()

    fun addChangeListener(listener: (Feature, Boolean) -> Unit) {
        changeListeners.addIfAbsent(listener)
    }

    fun removeChangeListener(listener: (Feature, Boolean) -> Unit) {
        changeListeners.remove(listener)
    }

    fun attach(module: XposedInterface) {
        detach()
        val prefs = runCatching {
            module.getRemotePreferences(FeaturePrefs.PREFS_NAME)
        }.onFailure { tr ->
            ModuleLog.log(
                module,
                Log.WARN,
                "[Config] remote preferences unavailable; using default feature states",
                tr,
            )
        }.getOrNull() ?: return

        refreshAll(prefs)

        val listener = SharedPreferences.OnSharedPreferenceChangeListener { sp, key ->
            runCatching {
                if (key == null) {
                    val changed = refreshAll(sp)
                    ModuleLog.log(
                        module,
                        Log.INFO,
                        "[Config] remote preferences cleared; reloaded defaults (${formatSummary()})",
                    )
                    for ((feature, value) in changed) {
                        notifyListeners(module, feature, value)
                    }
                } else {
                    val feature = Feature.fromKey(key) ?: return@OnSharedPreferenceChangeListener
                    val value = sp.getBoolean(feature.prefKey, feature.defaultEnabled)
                    val previous = enabledFlags[feature.ordinal].getAndSet(value)
                    ModuleLog.log(
                        module,
                        Log.INFO,
                        "[Config] updated ${feature.prefKey}=$value",
                    )
                    if (previous != value) {
                        notifyListeners(module, feature, value)
                    }
                }
            }.onFailure { tr ->
                ModuleLog.log(module, Log.WARN, "[Config] failed to handle preference change for key=$key", tr)
            }
        }

        runCatching {
            prefs.registerOnSharedPreferenceChangeListener(listener)
            attachedPrefs = prefs
            attachedListener = listener
            ModuleLog.log(
                module,
                Log.INFO,
                "[Config] attached remote preferences (${formatSummary()})",
            )
        }.onFailure { tr ->
            ModuleLog.log(module, Log.WARN, "[Config] failed to register preference change listener", tr)
        }
    }

    fun detach() {
        val prefs = attachedPrefs
        val listener = attachedListener
        attachedPrefs = null
        attachedListener = null
        if (prefs != null && listener != null) {
            runCatching { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
        }
    }

    private fun refreshAll(prefs: SharedPreferences): List<Pair<Feature, Boolean>> {
        val changed = ArrayList<Pair<Feature, Boolean>>()
        for (feature in Feature.entries) {
            val value = runCatching {
                prefs.getBoolean(feature.prefKey, feature.defaultEnabled)
            }.getOrDefault(feature.defaultEnabled)
            val previous = enabledFlags[feature.ordinal].getAndSet(value)
            if (previous != value) {
                changed.add(feature to value)
            }
        }
        return changed
    }

    private fun notifyListeners(module: XposedInterface, feature: Feature, enabled: Boolean) {
        for (listener in changeListeners) {
            runCatching {
                listener(feature, enabled)
            }.onFailure { tr ->
                ModuleLog.log(
                    module,
                    Log.WARN,
                    "[Config] change listener failed for ${feature.prefKey}=$enabled",
                    tr,
                )
            }
        }
    }

    private fun formatSummary(): String = Feature.entries.joinToString(", ") { feature ->
        "${feature.prefKey}=${enabledFlags[feature.ordinal].get()}"
    }
}
