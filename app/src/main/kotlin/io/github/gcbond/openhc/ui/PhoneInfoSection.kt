package io.github.gcbond.openhc.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import io.github.gcbond.openhc.R
import io.github.gcbond.openhc.info.PhoneInfoFeed
import io.github.gcbond.openhc.settings.AppSettings

@Composable
internal fun PhoneInfoSection(settings: AppSettings) {
    var media by remember(settings) { mutableStateOf(settings.shareMedia) }
    var navigation by remember(settings) { mutableStateOf(settings.shareNavigation) }
    val info = PhoneInfoFeed.current
    SettingsGroup(stringResource(R.string.phone_info)) {
        val song = info?.media
        val route = info?.navigation
        val playing = when (song?.status) {
            3 -> stringResource(R.string.phone_info_playing)
            2 -> stringResource(R.string.phone_info_paused)
            else -> null
        }
        val time = listOfNotNull(song?.position, song?.duration).joinToString(" / ") {
            "${it / 60}:${(it % 60).toString().padStart(2, '0')}"
        }.takeIf { song?.position != null }
        SwitchRow(
            title = stringResource(R.string.phone_info_media),
            summary = stringResource(R.string.phone_info_media_desc),
            checked = media,
            noteWarn = false,
            note = if (!media) null else listOfNotNull(song?.title, song?.artist, song?.album, playing, time)
                .joinToString(" · ").ifEmpty { stringResource(infoHint(info?.mediaAllowed)) },
        ) {
            settings.shareMedia = it
            media = it
        }
        SwitchRow(
            title = stringResource(R.string.phone_info_nav),
            summary = stringResource(R.string.phone_info_nav_desc),
            checked = navigation,
            noteWarn = false,
            note = if (!navigation) null else listOfNotNull(
                route?.distance?.let { stringResource(R.string.phone_info_meters, it) },
                route?.road,
                route?.currentRoad?.let { stringResource(R.string.phone_info_current, it) },
                route?.remainingMeters?.let { stringResource(R.string.phone_info_route, it) },
                route?.remainingMinutes?.let { stringResource(R.string.phone_info_minutes, it) },
            ).joinToString(" · ").ifEmpty { stringResource(infoHint(info?.navigationAllowed)) },
        ) {
            settings.shareNavigation = it
            navigation = it
        }
        GroupRow { DetailNote(stringResource(R.string.phone_info_privacy)) }
    }
}

private fun infoHint(granted: Boolean?) = when (granted) {
    true -> R.string.phone_info_idle
    false -> R.string.phone_info_denied
    null -> R.string.phone_info_pending
}
