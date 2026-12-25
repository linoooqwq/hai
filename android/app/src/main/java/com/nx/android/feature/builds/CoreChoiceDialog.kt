package com.nx.android.feature.builds

import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogProperties
import com.nx.android.R
import com.nx.android.data.AppVersion
import com.nx.android.data.Configs

/**
 * 构建核心选择弹框：内置 main、全局 edge（configs/edge 存在时，带「全局」徽标）、本游戏配置三组单选，
 * 漂移的给一句提示。重建运行库（gamedetail）与构建页的构建包卡共用这一个弹框。
 *
 * 纯选择列表：导入与删除都在 设置 → 构建包 的管理页，这里只读不写。
 * 选中值通过 [onConfirm] 交回："" = main，否则是 configs/ 下的文件夹名（"edge" = 全局配置）。
 *
 * [configs] 为 null 是还在读（gamedetail 的组装是 suspend）：只画进度，确认键灰着。
 * [initial] 是打开时选中的值（null 同样按还在读处理）；[recordedMissing] 非空时画一行
 * 「记录的那份已删除」的警示（gamedetail 的包记录语义，构建页用不到）。
 */
@Composable
fun CoreChoiceDialog(
    configs: List<Configs.Entry>?,
    edge: Configs.Entry?,
    drifted: Set<String>,
    initial: String?,
    recordedMissing: String = "",
    onConfirm: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val appVersion = remember { AppVersion.of(context) }
    var selected by remember(initial) { mutableStateOf(initial) }

    AlertDialog(
        onDismissRequest = onDismiss,
        // 弹窗占满宽度（平台默认宽度上限 560dp 会把 fillMaxWidth 钳回去，必须关掉它宽度才生效），
        // 列表长了就地滚
        modifier = Modifier.fillMaxWidth(0.92f),
        properties = DialogProperties(usePlatformDefaultWidth = false),
        title = { Text(stringResource(R.string.build_core_title)) },
        text = {
            if (configs == null || selected == null) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                }
            } else {
                Column(Modifier.heightIn(max = 300.dp).verticalScroll(rememberScrollState())) {
                    // main：不用任何配置，纯主代码（排障的对照组）
                    CoreRow(
                        title = stringResource(R.string.build_core_main),
                        detail = stringResource(R.string.build_core_main_desc),
                        selected = selected == "",
                        onClick = { selected = "" },
                    )
                    if (recordedMissing.isNotEmpty()) {
                        Text(
                            stringResource(R.string.build_core_deleted) + ": " + recordedMissing,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                            fontSize = 11.sp,
                        )
                    }
                    // 全局 edge：所有游戏共用的那一份配置（configs/edge 存在才列）；描述用静态文案，
                    // 不读 manifest——旧 APK seed 的 manifest 里还是上一版描述
                    edge?.let { e ->
                        CoreRow(
                            title = e.title,
                            detail = stringResource(R.string.build_core_edge_desc),
                            global = true,
                            drift = e.name in drifted,
                            porter = e.porter,
                            base = e.base.takeUnless { Configs.fitsApp(it, appVersion) } ?: "",
                            selected = selected == e.name,
                            onClick = { selected = e.name },
                        )
                    }
                    // 本游戏组：只列这局自己的配置（别家游戏的去 设置 → 构建包 管理页看）
                    for (entry in configs) {
                        CoreRow(
                            title = entry.title,
                            detail = entry.description,
                            drift = entry.name in drifted,
                            porter = entry.porter,
                            base = entry.base.takeUnless { Configs.fitsApp(it, appVersion) } ?: "",
                            selected = selected == entry.name,
                            onClick = { selected = entry.name },
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = selected != null && configs != null,
                onClick = { onConfirm(selected.orEmpty()) },
            ) { Text(stringResource(R.string.common_ok)) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.common_cancel)) }
        },
    )
}

/** 一行一个核心：单选圈 + 标题（单行省略，全局配置带「全局」徽标）+ 一行小字（徽标与描述，同样单行省略） */
@Composable
private fun CoreRow(
    title: String,
    detail: String = "",
    global: Boolean = false,   // 全局配置（configs/edge）：标题旁挂「全局」徽标
    drift: Boolean = false,
    porter: Boolean = false,
    base: String = "",   // 与本机版本不符的适配版本（一致的传 ""，不吵）
    selected: Boolean,
    onClick: () -> Unit,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.fillMaxWidth().clickable { onClick() },
    ) {
        RadioButton(selected = selected, onClick = onClick)
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(title, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium,
                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false))
                if (global) {
                    Text(
                        stringResource(R.string.build_core_global),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                        fontSize = 10.sp,
                        maxLines = 1,
                        modifier = Modifier
                            .padding(start = 6.dp)
                            .border(1.dp, MaterialTheme.colorScheme.primary, RoundedCornerShape(4.dp))
                            .padding(horizontal = 4.dp, vertical = 1.dp),
                    )
                }
            }
            val sub = when {
                drift -> stringResource(R.string.build_core_drift)
                porter -> stringResource(R.string.build_core_porter)
                base.isNotEmpty() -> stringResource(R.string.build_core_base_version, base)
                else -> detail
            }
            if (sub.isNotEmpty()) {
                Text(
                    sub,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (drift) MaterialTheme.colorScheme.error
                            else MaterialTheme.colorScheme.onSurfaceVariant,
                    fontSize = 11.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}
