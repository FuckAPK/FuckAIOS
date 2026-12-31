package org.lyaaz.fuckaios

import android.content.SharedPreferences
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.content.edit
import io.github.libxposed.service.XposedService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.lyaaz.fuckaios.config.Feature
import org.lyaaz.fuckaios.config.FeaturePrefs
import org.lyaaz.fuckaios.config.XposedServiceHolder
import org.lyaaz.ui.PreferenceCategory
import org.lyaaz.ui.SettingsList
import org.lyaaz.ui.SettingsLoading
import org.lyaaz.ui.SettingsMessage
import org.lyaaz.ui.SettingsScaffold
import org.lyaaz.ui.SwitchPreferenceItem
import org.lyaaz.ui.theme.AppTheme

class SettingsActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        XposedServiceHolder.init()
        enableEdgeToEdge()
        setContent {
            AppTheme {
                SettingsScreen()
            }
        }
    }
}

private sealed interface PrefsLoadState {
    data object Loading : PrefsLoadState
    data class Ready(val prefs: SharedPreferences) : PrefsLoadState
    data class Error(val detail: String?) : PrefsLoadState
}

@Composable
private fun SettingsScreen() {
    val service by XposedServiceHolder.service.collectAsState()
    var connectionTimedOut by remember { mutableStateOf(false) }

    LaunchedEffect(service) {
        if (service == null) {
            connectionTimedOut = false
            delay(SERVICE_CONNECT_TIMEOUT_MS)
            connectionTimedOut = true
        } else {
            connectionTimedOut = false
        }
    }

    SettingsScaffold(title = stringResource(R.string.app_name)) {
        val activeService = service
        if (activeService == null) {
            SettingsList {
                item {
                    if (connectionTimedOut) {
                        SettingsMessage(
                            title = stringResource(R.string.status_inactive_title),
                            description = stringResource(R.string.status_inactive_desc),
                        )
                    } else {
                        SettingsLoading(message = stringResource(R.string.status_connecting))
                    }
                }
            }
        } else {
            ConnectedSettingsContent(service = activeService)
        }
    }
}

@Composable
private fun ConnectedSettingsContent(service: XposedService) {
    var loadState by remember(service) { mutableStateOf<PrefsLoadState>(PrefsLoadState.Loading) }

    LaunchedEffect(service) {
        loadState = PrefsLoadState.Loading
        loadState = withContext(Dispatchers.IO) {
            runCatching {
                service.getRemotePreferences(FeaturePrefs.PREFS_NAME)
            }.fold(
                onSuccess = { PrefsLoadState.Ready(it) },
                onFailure = { PrefsLoadState.Error(it.localizedMessage ?: it.javaClass.simpleName) },
            )
        }
    }

    when (val state = loadState) {
        PrefsLoadState.Loading -> {
            SettingsList {
                item {
                    SettingsLoading(message = stringResource(R.string.status_loading_prefs))
                }
            }
        }

        is PrefsLoadState.Error -> {
            SettingsList {
                item {
                    SettingsMessage(
                        title = stringResource(R.string.status_prefs_error_title),
                        description = stringResource(
                            R.string.status_prefs_error_desc,
                            state.detail.orEmpty(),
                        ),
                    )
                }
            }
        }

        is PrefsLoadState.Ready -> {
            FeaturePreferencesList(
                service = service,
                prefs = state.prefs,
            )
        }
    }
}

@Composable
private fun FeaturePreferencesList(
    service: XposedService,
    prefs: SharedPreferences,
) {
    var featureStates by remember(prefs) {
        mutableStateOf(readAllFeatureStates(prefs))
    }

    DisposableEffect(prefs) {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { sp, _ ->
            featureStates = readAllFeatureStates(sp)
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose {
            runCatching { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
        }
    }

    fun onToggle(feature: Feature, enabled: Boolean) {
        featureStates = featureStates + (feature to enabled)
        prefs.edit { putBoolean(feature.prefKey, enabled) }
    }

    val frameworkInfo = remember(service) {
        runCatching {
            "${service.frameworkName} ${service.frameworkVersion} (API ${service.apiVersion})"
        }.getOrDefault("Xposed")
    }

    SettingsList {
        item(key = "category_system") {
            PreferenceCategory(title = stringResource(R.string.category_system)) {
                SwitchPreferenceItem(
                    title = stringResource(R.string.pref_strong_auth_title),
                    summary = stringResource(R.string.pref_strong_auth_summary),
                    checked = featureStates[Feature.STRONG_AUTH_TIMEOUT] ?: true,
                    onCheckedChange = { onToggle(Feature.STRONG_AUTH_TIMEOUT, it) },
                )
                SwitchPreferenceItem(
                    title = stringResource(R.string.pref_installer_hijack_title),
                    summary = stringResource(R.string.pref_installer_hijack_summary),
                    checked = featureStates[Feature.PACKAGE_INSTALLER_HIJACK] ?: true,
                    onCheckedChange = { onToggle(Feature.PACKAGE_INSTALLER_HIJACK, it) },
                )
                SwitchPreferenceItem(
                    title = stringResource(R.string.pref_keep_high_power_alert_title),
                    summary = stringResource(R.string.pref_keep_high_power_alert_summary),
                    checked = featureStates[Feature.KEEP_HIGH_POWER_ALERT_ON_UPDATE] ?: true,
                    onCheckedChange = { onToggle(Feature.KEEP_HIGH_POWER_ALERT_ON_UPDATE, it) },
                )
                SwitchPreferenceItem(
                    title = stringResource(R.string.pref_unlock_double_app_title),
                    summary = stringResource(R.string.pref_unlock_double_app_summary),
                    checked = featureStates[Feature.UNLOCK_DOUBLE_APP] ?: true,
                    onCheckedChange = { onToggle(Feature.UNLOCK_DOUBLE_APP, it) },
                )
                SwitchPreferenceItem(
                    title = stringResource(R.string.pref_unlock_cn_gms_title),
                    summary = stringResource(R.string.pref_unlock_cn_gms_summary),
                    checked = featureStates[Feature.UNLOCK_CN_GMS] ?: true,
                    onCheckedChange = { onToggle(Feature.UNLOCK_CN_GMS, it) },
                )
                SwitchPreferenceItem(
                    title = stringResource(R.string.pref_custom_assistant_title),
                    summary = stringResource(R.string.pref_custom_assistant_summary),
                    checked = featureStates[Feature.ENABLE_CUSTOM_ASSISTANT] ?: true,
                    onCheckedChange = { onToggle(Feature.ENABLE_CUSTOM_ASSISTANT, it) },
                )
            }
        }

        item(key = "category_systemui") {
            PreferenceCategory(title = stringResource(R.string.category_systemui)) {
                SwitchPreferenceItem(
                    title = stringResource(R.string.pref_vpn_speed_title),
                    summary = stringResource(R.string.pref_vpn_speed_summary),
                    checked = featureStates[Feature.VPN_NETWORK_SPEED] ?: true,
                    onCheckedChange = { onToggle(Feature.VPN_NETWORK_SPEED, it) },
                )
                SwitchPreferenceItem(
                    title = stringResource(R.string.pref_clipboard_overlay_title),
                    summary = stringResource(R.string.pref_clipboard_overlay_summary),
                    checked = featureStates[Feature.CLIPBOARD_OVERLAY] ?: true,
                    onCheckedChange = { onToggle(Feature.CLIPBOARD_OVERLAY, it) },
                )
            }
        }

        item(key = "category_game") {
            PreferenceCategory(title = stringResource(R.string.category_game)) {
                SwitchPreferenceItem(
                    title = stringResource(R.string.pref_game_cleanup_title),
                    summary = stringResource(R.string.pref_game_cleanup_summary),
                    checked = featureStates[Feature.GAME_MODE_AUTO_CLEANUP] ?: true,
                    onCheckedChange = { onToggle(Feature.GAME_MODE_AUTO_CLEANUP, it) },
                )
                SwitchPreferenceItem(
                    title = stringResource(R.string.pref_unlock_super_resolution_title),
                    summary = stringResource(R.string.pref_unlock_super_resolution_summary),
                    checked = featureStates[Feature.UNLOCK_SUPER_RESOLUTION] ?: true,
                    onCheckedChange = { onToggle(Feature.UNLOCK_SUPER_RESOLUTION, it) },
                )
            }
        }

        item(key = "category_freeform") {
            PreferenceCategory(title = stringResource(R.string.category_freeform)) {
                SwitchPreferenceItem(
                    title = stringResource(R.string.pref_freeform_compat_title),
                    summary = stringResource(R.string.pref_freeform_compat_summary),
                    checked = featureStates[Feature.FREEFORM_COMPAT] ?: true,
                    onCheckedChange = { onToggle(Feature.FREEFORM_COMPAT, it) },
                )
                SwitchPreferenceItem(
                    title = stringResource(R.string.pref_freeform_caption_title),
                    summary = stringResource(R.string.pref_freeform_caption_summary),
                    checked = featureStates[Feature.FREEFORM_CAPTION] ?: true,
                    onCheckedChange = { onToggle(Feature.FREEFORM_CAPTION, it) },
                )
                val autoFreeformShareEnabled = featureStates[Feature.AUTO_FREEFORM_SHARE] ?: true
                SwitchPreferenceItem(
                    title = stringResource(R.string.pref_auto_freeform_share_title),
                    summary = stringResource(R.string.pref_auto_freeform_share_summary),
                    checked = autoFreeformShareEnabled,
                    onCheckedChange = { onToggle(Feature.AUTO_FREEFORM_SHARE, it) },
                )
                SwitchPreferenceItem(
                    title = stringResource(R.string.pref_auto_freeform_share_immersive_only_title),
                    summary = stringResource(R.string.pref_auto_freeform_share_immersive_only_summary),
                    checked = featureStates[Feature.AUTO_FREEFORM_SHARE_IMMERSIVE_ONLY] ?: false,
                    enabled = autoFreeformShareEnabled,
                    onCheckedChange = { onToggle(Feature.AUTO_FREEFORM_SHARE_IMMERSIVE_ONLY, it) },
                )
            }
        }

        item(key = "footer") {
            Text(
                text = stringResource(
                    R.string.settings_footer,
                    BuildConfig.VERSION_NAME,
                    frameworkInfo,
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 12.dp),
            )
        }
    }
}

private fun readAllFeatureStates(prefs: SharedPreferences): Map<Feature, Boolean> {
    return Feature.entries.associateWith { feature ->
        runCatching {
            prefs.getBoolean(feature.prefKey, feature.defaultEnabled)
        }.getOrDefault(feature.defaultEnabled)
    }
}

private const val SERVICE_CONNECT_TIMEOUT_MS = 1500L
