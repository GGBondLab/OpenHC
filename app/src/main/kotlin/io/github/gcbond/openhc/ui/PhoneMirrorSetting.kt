package io.github.gcbond.openhc.ui

import android.content.ActivityNotFoundException
import android.content.Intent
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import io.github.gcbond.openhc.R
import io.github.gcbond.openhc.core.dmsdp.IndependentLayout
import io.github.gcbond.openhc.core.session.DesktopMode
import io.github.gcbond.openhc.settings.AppSettings
import io.github.gcbond.openhc.startup.BootStart

@Composable
internal fun PhoneMirrorSetting(settings: AppSettings) {
    val context = LocalContext.current
    var mode by remember(settings) { mutableStateOf(settings.desktopMode) }
    var granted by remember(context) { mutableStateOf(BootStart.canDrawOverlays(context)) }
    var denied by rememberSaveable { mutableStateOf(false) }

    fun save(value: DesktopMode) {
        settings.desktopMode = value
        mode = value
        denied = false
    }

    // 其他设置项也可能打开悬浮窗权限页。从那里回来只刷新提示，不替用户开启镜像。
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        granted = BootStart.canDrawOverlays(context)
    }
    // 系统设置页的返回码不代表授权结果。
    val permissions = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        granted = BootStart.canDrawOverlays(context)
        if (granted) save(DesktopMode.MIRROR) else denied = true
    }
    fun enable() {
        granted = BootStart.canDrawOverlays(context)
        if (granted) {
            save(DesktopMode.MIRROR)
            return
        }
        val pages = listOf(
            BootStart.overlaySettingsIntent(context),
            Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION),
            BootStart.appDetailsIntent(context),
        )
        val opened = pages.any { page ->
            try {
                permissions.launch(page)
                true
            } catch (e: ActivityNotFoundException) {
                false
            } catch (e: SecurityException) {
                false
            }
        }
        if (!opened) {
            denied = true
            Toast.makeText(context, R.string.settings_boot_no_settings_page, Toast.LENGTH_LONG).show()
        }
    }

    val modes = listOf(DesktopMode.CLASSIC, DesktopMode.FUSION, DesktopMode.MIRROR)
    CardChoiceRow(
        title = stringResource(R.string.settings_projection_title),
        description = stringResource(R.string.settings_projection_hint),
        options = listOf(
            CardOption(stringResource(R.string.settings_hicar_desktop), stringResource(R.string.settings_hicar_desktop_text)),
            CardOption(stringResource(R.string.settings_fusion_desktop), stringResource(R.string.settings_fusion_desktop_text)),
            CardOption(stringResource(R.string.settings_phone_mirror), stringResource(R.string.settings_phone_mirror_text)),
        ),
        selected = modes.indexOf(mode).coerceAtLeast(0),
        detail = { index ->
            if (modes[index] == DesktopMode.MIRROR) {
                {
                    MirrorGuide()
                    ExpandIndependentSetting(settings)
                    IndependentLayoutSetting(settings)
                }
            } else null
        },
    ) { index ->
        when (modes[index]) {
            DesktopMode.MIRROR -> enable()
            else -> save(modes[index])
        }
    }
    if (!granted && (mode == DesktopMode.MIRROR || denied)) {
        GroupRow {
            RowNote(stringResource(R.string.settings_phone_mirror_missing), onClick = ::enable)
        }
    }
}

@Composable
private fun ExpandIndependentSetting(settings: AppSettings) {
    var expand by remember(settings) { mutableStateOf(settings.expandIndependent) }
    SwitchRow(
        title = stringResource(R.string.settings_expand_independent),
        summary = stringResource(R.string.settings_expand_independent_summary),
        checked = expand,
    ) {
        settings.expandIndependent = it
        expand = it
    }
}

@Composable
private fun IndependentLayoutSetting(settings: AppSettings) {
    var layout by remember(settings) { mutableStateOf(settings.independentLayout) }
    val options = IndependentLayout.entries
    ChoiceRow(
        title = stringResource(R.string.settings_independent_layout),
        summary = stringResource(R.string.settings_independent_layout_summary),
        options = options.map {
            stringResource(
                when (it) {
                    IndependentLayout.LARGE -> R.string.settings_independent_layout_large
                    IndependentLayout.STANDARD -> R.string.settings_independent_layout_standard
                    IndependentLayout.COMPACT -> R.string.settings_independent_layout_compact
                },
            )
        },
        selected = options.indexOf(layout),
    ) { index ->
        layout = options[index]
        settings.independentLayout = layout
    }
}
