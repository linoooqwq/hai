package com.nx.android.feature.community

import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import com.nx.android.R
import com.nx.android.core.ui.LocalAppLocale
import com.nx.android.core.ui.components.Hint
import com.nx.android.core.ui.theme.GlassPanel
import com.nx.android.core.ui.theme.NxPalette
import com.nx.android.domain.CommunityPackages
import java.io.File

/**
 * The community page: the config packages the publish site lists, one card per game - search them,
 * download one, and its profile is imported through the existing profiles import.
 *
 * The page draws no cover of its own: it is a tab's content (the top bar stays above it), so its
 * dialogs are the only overlays. The list is a LazyColumn with the title ID as the key; the cards
 * are stable values, so a download's progress recomposes its own card only.
 *
 * A card says what its package holds: a profile imports as-is; a pack that also carries an engine
 * patch imports the profile only (the patch has no home in this fork); a pack that holds no profile
 * at all cannot be downloaded here.
 */
@Composable
fun CommunityRoute(
    viewModel: CommunityViewModel = hiltViewModel(),
    onGoBuilds: () -> Unit = {},
    onImportProfiles: (File) -> Unit = {},
) {
    val context = LocalContext.current
    // 一次性的话（包被红线拒了 / 下载失败 / 包里没有档案）：说完就清
    LaunchedEffect(viewModel.noticeSeq) {
        val word = when (val n = viewModel.notice) {
            is CommunityViewModel.Notice.Rejected ->
                context.getString(R.string.community_import_rejected, n.reason)
            is CommunityViewModel.Notice.DownloadFailed ->
                context.getString(R.string.community_download_failed, n.reason)
            CommunityViewModel.Notice.NotAProfile ->
                context.getString(R.string.community_not_a_profile)
            null -> null
        }
        if (word != null) {
            Toast.makeText(context, word, Toast.LENGTH_LONG).show()
            viewModel.clearNotice()
        }
    }
    // 转好的档案包：交给已有的档案导入（它自己报导入的结果），一次性的
    LaunchedEffect(viewModel.importSeq) {
        val file = viewModel.importFile ?: return@LaunchedEffect
        onImportProfiles(file)
        viewModel.clearImportFile()
    }
    CommunityScreen(viewModel, onGoBuilds)
}

@Composable
private fun CommunityScreen(viewModel: CommunityViewModel, onGoBuilds: () -> Unit) {
    val locale = LocalAppLocale.current
    val zh = locale.resources().configuration.locales[0]?.language == "zh"

    Column(
        Modifier.fillMaxSize().padding(horizontal = 16.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        OutlinedTextField(
            value = viewModel.query,
            onValueChange = { viewModel.query = it },
            modifier = Modifier.fillMaxWidth(),
            placeholder = { Text(stringResource(R.string.community_search_hint)) },
            leadingIcon = { Icon(Icons.Filled.Search, null, Modifier.size(18.dp)) },
            singleLine = true,
        )
        // 状态行：拉取中 / 离线回退 / 彻底失败，平常是数量与刷新
        when {
            viewModel.loading -> Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp)
                Hint(stringResource(R.string.community_loading))
            }
            viewModel.failed -> Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Hint(stringResource(R.string.community_load_failed), Modifier.weight(1f))
                if (viewModel.refreshing) {
                    CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp)
                } else {
                    TextButton(onClick = { viewModel.refresh(force = true) }) {
                        Text(stringResource(R.string.community_retry))
                    }
                }
            }
            else -> Row(verticalAlignment = Alignment.CenterVertically) {
                if (viewModel.stale) {
                    Hint(stringResource(R.string.community_offline), Modifier.weight(1f))
                } else {
                    Hint(
                        stringResource(R.string.community_count, viewModel.shown.size),
                        Modifier.weight(1f),
                    )
                }
                if (viewModel.refreshing) {
                    CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp)
                } else {
                    IconButton(onClick = { viewModel.refresh(force = true) }, modifier = Modifier.size(32.dp)) {
                        Icon(
                            Icons.Filled.Refresh,
                            stringResource(R.string.community_refresh),
                            Modifier.size(16.dp),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
        if (!viewModel.loading && !viewModel.failed && viewModel.shown.isEmpty()) {
            Hint(stringResource(R.string.community_no_match))
        }
        LazyColumn(
            verticalArrangement = Arrangement.spacedBy(10.dp),
            modifier = Modifier.fillMaxSize(),
        ) {
            items(viewModel.shown, key = { it.tid }) { game ->
                GameCard(
                    game = game,
                    zh = zh,
                    progress = viewModel.downloads[game.tid],
                    installed = game.tid in viewModel.installed,
                    onDownload = { viewModel.requestDownload(game) },
                    onCancel = { viewModel.cancel(game.tid) },
                    onGoBuilds = onGoBuilds,
                )
            }
        }
    }

    // 下载线路:点下载先选线(默认勾上次成功的那条),点某条即开始;取消 = 不下载
    viewModel.pendingDownload?.let { game ->
        val routes = remember(game.tid) { CommunityPackages.routes(game.download) }
        val savedId = viewModel.savedRouteId
        AlertDialog(
            onDismissRequest = { viewModel.cancelPendingDownload() },
            title = { Text(stringResource(R.string.community_route_title)) },
            text = {
                Column {
                    for (route in routes) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { viewModel.startDownload(game, route) },
                        ) {
                            RadioButton(
                                selected = route.id == savedId,
                                onClick = { viewModel.startDownload(game, route) },
                            )
                            Column(Modifier.weight(1f)) {
                                Text(
                                    routeLabel(route),
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.Medium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    routeCaption(route),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    fontSize = 11.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }
            },
            confirmButton = {},
            dismissButton = {
                TextButton(onClick = { viewModel.cancelPendingDownload() }) {
                    Text(stringResource(R.string.common_cancel))
                }
            },
        )
    }
}

/** 线路名:自动与直连走文案,代理线用发布站清单里的名字 */
@Composable
private fun routeLabel(route: CommunityPackages.Route): String = when (route.id) {
    CommunityPackages.AUTO_ROUTE_ID -> stringResource(R.string.community_route_auto)
    CommunityPackages.DIRECT_ROUTE_ID -> stringResource(R.string.community_route_direct)
    else -> route.id
}

/** 线路副行:自动是行为说明,具体线路是它的 host */
@Composable
private fun routeCaption(route: CommunityPackages.Route): String =
    if (route.auto) stringResource(R.string.community_route_auto_hint) else route.host

@Composable
private fun GameCard(
    game: CommunityPackages.Game,
    zh: Boolean,
    progress: Float?,
    installed: Boolean,
    onDownload: () -> Unit,
    onCancel: () -> Unit,
    onGoBuilds: () -> Unit,
) {
    GlassPanel(modifier = Modifier.fillMaxWidth(), contentPadding = 14.dp) {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    game.name(zh),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                StatusBadge(game.status)
            }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    game.tid,
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    fontSize = 11.sp,
                )
                val source = if (game.source.kind == "pr" && game.source.label.isNotEmpty()) {
                    game.source.label
                } else {
                    stringResource(R.string.community_source_user)
                }
                Text(
                    source,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    fontSize = 11.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (game.description.isNotEmpty()) {
                Text(
                    game.description,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    fontSize = 12.sp,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            // 包里有什么:档案能导,引擎补丁没有家,两个都有只导档案
            Row(verticalAlignment = Alignment.CenterVertically) {
                KindBadge(game.kind)
                if (game.version.isNotEmpty()) {
                    Spacer(Modifier.width(8.dp))
                    Text(
                        stringResource(R.string.community_base, game.version.substringBefore('@')),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        fontSize = 11.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            if (game.kind == CommunityPackages.Kind.PROFILE_AND_ENGINE) {
                Text(
                    stringResource(R.string.community_kind_mixed_note),
                    style = MaterialTheme.typography.bodySmall,
                    color = NxPalette.Building,
                    fontSize = 11.sp,
                )
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                when {
                    progress != null -> {
                        LinearProgressIndicator(
                            progress = { progress },
                            modifier = Modifier.weight(1f).height(4.dp),
                            color = NxPalette.Building,
                        )
                        TextButton(onClick = onCancel) { Text(stringResource(R.string.common_cancel)) }
                    }
                    installed -> {
                        Icon(
                            Icons.Filled.CheckCircle,
                            null,
                            Modifier.size(14.dp),
                            tint = NxPalette.Ready,
                        )
                        Spacer(Modifier.width(4.dp))
                        Text(
                            stringResource(R.string.community_imported),
                            style = MaterialTheme.typography.bodySmall,
                            color = NxPalette.Ready,
                            fontSize = 12.sp,
                        )
                        Spacer(Modifier.width(8.dp))
                        TextButton(onClick = onGoBuilds) {
                            Text(stringResource(R.string.community_go_builds), fontSize = 12.sp)
                        }
                        TextButton(onClick = onDownload) {
                            Text(stringResource(R.string.community_redownload), fontSize = 12.sp)
                        }
                    }
                    game.kind == CommunityPackages.Kind.ENGINE_ONLY -> {
                        // 只有引擎补丁:没有能导的东西,下载按钮不出现
                    }
                    else -> TextButton(onClick = onDownload) {
                        Text(stringResource(R.string.community_download), fontSize = 13.sp)
                    }
                }
                Spacer(Modifier.weight(1f))
            }
        }
    }
}

/** 验证状态徽标：实机验证 / 编译通过 / 待验证 */
@Composable
private fun StatusBadge(status: String) {
    val (text, color) = when (status) {
        CommunityPackages.STATUS_VERIFIED ->
            stringResource(R.string.community_status_verified) to NxPalette.Ready
        CommunityPackages.STATUS_COMPILE_VERIFIED ->
            stringResource(R.string.community_status_compile_verified) to NxPalette.Building
        else ->
            stringResource(R.string.community_status_pending) to NxPalette.Unbuilt
    }
    Text(text, style = MaterialTheme.typography.bodySmall, color = color, fontSize = 11.sp)
}

/** 包的种类徽标：档案 / 档案 + 引擎补丁 / 仅引擎补丁 */
@Composable
private fun KindBadge(kind: CommunityPackages.Kind) {
    val (text, color) = when (kind) {
        CommunityPackages.Kind.PROFILE_ONLY ->
            stringResource(R.string.community_kind_profile) to NxPalette.Ready
        CommunityPackages.Kind.PROFILE_AND_ENGINE ->
            stringResource(R.string.community_kind_mixed) to NxPalette.Building
        CommunityPackages.Kind.ENGINE_ONLY ->
            stringResource(R.string.community_kind_engine) to NxPalette.Unbuilt
    }
    Text(text, style = MaterialTheme.typography.bodySmall, color = color, fontSize = 11.sp)
}
