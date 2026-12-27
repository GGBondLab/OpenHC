package io.github.gcbond.openhc.ui

import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.gcbond.openhc.R
import io.github.gcbond.openhc.fusion.FusionAppItem
import io.github.gcbond.openhc.fusion.FusionPresentation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 最小融合桌面：应用图标网格、点图标发 529（由控制器处理）、刷新 528 列表、回首页。
 * 532 前后台揭层/收回由会话控制器切换本页与底层投屏画面；系统返回在这一层回首页。
 */
@Composable
internal fun FusionScreen(
    state: FusionPresentation,
    onLaunchApp: (String) -> Unit,
    onRefresh: () -> Unit,
    onBackHome: () -> Unit,
) {
    BoxWithConstraints(
        Modifier
            .fillMaxSize()
            .background(Palette.Background)
            .systemBarsPadding(),
    ) {
        val compact = maxHeight < Dimens.CompactHeight
        val side = if (maxWidth >= Dimens.WIDE_PAGE_MIN) Dimens.PageSide else Dimens.PageSideNarrow
        CompositionLocalProvider(LocalCompact provides compact) {
            Column(
                Modifier
                    .fillMaxSize()
                    .padding(horizontal = side),
            ) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(top = if (compact) 10.dp else 18.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    TopBarButton(stringResource(R.string.fusion_home), onBackHome, glyph = Glyphs.Home)
                    Spacer(Modifier.weight(1f))
                    TopBarButton(stringResource(R.string.fusion_refresh), onRefresh, glyph = Glyphs.Refresh)
                }
                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(top = if (compact) 12.dp else 18.dp),
                    verticalAlignment = Alignment.Bottom,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(stringResource(R.string.fusion_title), style = UiType.title(compact), color = Palette.Text)
                    Text(
                        if (state.listLoaded) {
                            stringResource(R.string.fusion_count, state.apps.size)
                        } else {
                            stringResource(R.string.fusion_loading)
                        },
                        style = UiType.footer(compact),
                        color = Palette.Muted,
                        modifier = Modifier.padding(bottom = if (compact) 2.dp else 4.dp),
                    )
                }
                Box(
                    Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .padding(top = if (compact) 10.dp else 16.dp),
                ) {
                    if (state.apps.isEmpty()) {
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            CardBox(Modifier.fillMaxWidth().widthIn(max = 560.dp)) {
                                Text(
                                    stringResource(if (state.listLoaded) R.string.fusion_empty else R.string.fusion_loading),
                                    style = UiType.cardText(compact),
                                    color = Palette.Text2,
                                )
                                if (!state.listLoaded && state.socketStatus.isNotBlank()) {
                                    Spacer(Modifier.height(10.dp))
                                    Text(state.socketStatus, style = UiType.hint, color = Palette.Muted)
                                }
                                Spacer(Modifier.height(16.dp))
                                PillButton(stringResource(R.string.fusion_refresh), onRefresh)
                            }
                        }
                    } else {
                        LazyVerticalGrid(
                            columns = GridCells.Adaptive(minSize = 104.dp),
                            modifier = Modifier.fillMaxSize(),
                            contentPadding = PaddingValues(bottom = if (compact) 12.dp else 20.dp),
                            horizontalArrangement = Arrangement.spacedBy(if (compact) 10.dp else 16.dp),
                            verticalArrangement = Arrangement.spacedBy(if (compact) 12.dp else 18.dp),
                        ) {
                            items(state.apps, key = { it.packageName }) { app ->
                                FusionAppTile(app, compact) { onLaunchApp(app.packageName) }
                            }
                        }
                    }
                    state.launchNotice?.let { notice ->
                        val pill = RoundedCornerShape(percent = 50)
                        Box(
                            Modifier
                                .align(Alignment.BottomCenter)
                                .padding(bottom = 14.dp)
                                .clip(pill)
                                .background(Palette.Raised)
                                .border(1.dp, Palette.CardBorder, pill)
                                .padding(horizontal = 18.dp, vertical = 8.dp),
                        ) {
                            Text(notice, style = UiType.hint, color = Palette.Text)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun FusionAppTile(
    app: FusionAppItem,
    compact: Boolean,
    onClick: () -> Unit,
) {
    val iconPx = with(LocalDensity.current) { FUSION_ICON_DP.dp.roundToPx() }
    val bitmap by produceState<ImageBitmap?>(initialValue = null, app.packageName, app.iconPngBytes) {
        val bytes = app.iconPngBytes
        value = if (bytes == null) {
            null
        } else {
            withContext(Dispatchers.Default) {
                runCatching {
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap()
                }.getOrNull()
            }
        }
    }
    val tileShape = RoundedCornerShape(18.dp)
    val iconShape = RoundedCornerShape(16.dp)
    Column(
        Modifier
            .fillMaxWidth()
            .clip(tileShape)
            .clickable(onClick = onClick)
            .padding(horizontal = 4.dp, vertical = if (compact) 6.dp else 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(if (compact) 6.dp else 8.dp),
    ) {
        Box(
            Modifier
                .size(FUSION_ICON_DP.dp)
                .clip(iconShape)
                .background(tileColorFor(app.packageName)),
            contentAlignment = Alignment.Center,
        ) {
            val image = bitmap
            if (image != null) {
                Image(
                    bitmap = image,
                    contentDescription = app.name,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize().clip(iconShape),
                )
            } else {
                Text(
                    text = app.name.firstOrNull()?.uppercase() ?: "A",
                    color = Color.White,
                    fontSize = (iconPx / 2.6f / densityScale()).coerceIn(18f, 38f).sp,
                    fontWeight = FontWeight.Bold,
                )
            }
        }
        Text(
            text = app.name,
            style = UiType.rowSummary(compact),
            color = Palette.Text,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

@Composable
private fun densityScale(): Float = LocalDensity.current.density

private val FUSION_ICON_DP = 64

private val TILE_PALETTE = listOf(
    Color(0xFF2563EB),
    Color(0xFF059669),
    Color(0xFFD97706),
    Color(0xFF7C3AED),
    Color(0xFFDB2777),
    Color(0xFF0891B2),
)

private fun tileColorFor(pkg: String): Color {
    val index = (pkg.hashCode() and Int.MAX_VALUE) % TILE_PALETTE.size
    return TILE_PALETTE[index]
}
