package com.nx.android.feature.gamedetail

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import com.nx.android.feature.builds.CoreChoiceDialog
import java.io.File

/**
 * 「重建运行库」前的构建核心选择：内置 main、全局 edge（configs/edge 存在时）、本游戏的配置三组，
 * 默认选中包记录的那一份（被删了标出来并回落 main），漂移的给一句提示。
 *
 * 弹框本体与构建页的构建包卡共用（feature/builds/CoreChoiceDialog.kt）；这里只做这页的组装：
 * 三组数据与包记录从 viewModel 读（suspend），读出来之前弹框是进度态。
 *
 * 选中值通过 [onConfirm] 交回："" = main，否则是 configs/ 下的文件夹名（"edge" = 全局配置）。
 */
@Composable
fun BuildCoreDialog(
    viewModel: GameDetailViewModel,
    pack: File,
    titleId: String,
    onConfirm: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var choice by remember { mutableStateOf<GameDetailViewModel.BuildCoreChoice?>(null) }
    LaunchedEffect(Unit) { choice = viewModel.buildCoreChoice(pack, titleId) }

    val c = choice
    CoreChoiceDialog(
        configs = c?.configs,
        edge = c?.edge,
        drifted = c?.drifted ?: emptySet(),
        initial = c?.let { if (it.recorded.isNotEmpty() && !it.recordedMissing) it.recorded else "" },
        recordedMissing = if (c?.recordedMissing == true) c.recorded else "",
        onConfirm = onConfirm,
        onDismiss = onDismiss,
    )
}
