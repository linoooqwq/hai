package com.nx.android.feature.gamedetail

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import com.nx.android.appstate.ExportState
import com.nx.android.core.storage.AppPaths
import com.nx.android.data.Configs
import com.nx.android.data.FpsTargetSettings
import com.nx.android.data.saves.SaveIo
import com.nx.android.domain.ApkMetaStore
import com.nx.android.domain.GameApkExportService
import com.nx.android.domain.saves.SaveRepository
import com.nx.android.domain.playback.EnvSwitchChoice
import com.nx.android.domain.playback.RunOptionsRepository
import com.nx.android.domain.playback.RunOptionsSnapshot
import javax.inject.Inject
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext

/** Only the small, restorable identity of the open detail panel belongs in its ViewModel. */
data class GameDetailUiState(
    val titleId: String? = null,
    val runOptions: RunOptionsSnapshot? = null,
    val runOptionsFailure: Throwable? = null,
    /** 帧率限制（数据包 settings.txt 的 fps_target=）：0 游戏自己的，60/30。始终显示该行 */
    val fpsTarget: Int = 0,
    /** 这局用的构建包（包记录的 built_from 文件夹名；"" = main 或旧包）：非空时管理下拉给「导出构建包」 */
    val builtCoreFolder: String = "",
)

@HiltViewModel
class GameDetailViewModel @Inject constructor(
    private val savedStateHandle: SavedStateHandle,
    val saveRepository: SaveRepository,
    val saveIo: SaveIo,
    private val runOptionsRepository: RunOptionsRepository,
    /** The export of a finished port as a game of its own (an APK the player installs). */
    val exportService: GameApkExportService,
    /** 那口导出状态：活儿在前台 ExportService 里跑，界面从这口看进度与结果 */
    val exportState: ExportState,
    /** 导出身份（包名/作者/邮箱/描述）按 titleId 存着，弹框打开自动预填 */
    val apkMetaStore: ApkMetaStore,
    // Hilt 总会提供真的 AppPaths；可空 + 默认只是为了 JVM 测试能直接构造（它们不碰构建核心）
    private val paths: AppPaths? = null,
) : ViewModel() {
    private val mutableUiState = MutableStateFlow(
        GameDetailUiState(savedStateHandle[KEY_TITLE_ID]),
    )
    val uiState: StateFlow<GameDetailUiState> = mutableUiState
    private var activePack: File? = null
    private var runOptionsJob: Job? = null

    fun open(titleId: String, pack: File?) {
        val changed = mutableUiState.value.titleId != titleId
        savedStateHandle[KEY_TITLE_ID] = titleId
        activePack = pack
        if (changed) mutableUiState.value = GameDetailUiState(titleId)
        if (pack != null) {
            runOptionsJob?.cancel()
            runOptionsJob = viewModelScope.launch {
                val target = FpsTargetSettings.read(pack)   // 几百字节的 settings.txt，直接在调用处读（ViewModel 测试的可控调度器不覆盖真实 IO 线程）
                val core = Configs.builtFrom(pack)
                    .let { if (it.kind == "config") it.folder else "" }   // 同一个小 JSON，一并读出
                if (mutableUiState.value.titleId == titleId) mutableUiState.value =
                    mutableUiState.value.copy(fpsTarget = target, builtCoreFolder = core)
                runCatching { runOptionsRepository.read(pack) }.fold(
                    onSuccess = { snapshot ->
                        if (mutableUiState.value.titleId == titleId) mutableUiState.value =
                            mutableUiState.value.copy(runOptions = snapshot, runOptionsFailure = null)
                    },
                    onFailure = { failure ->
                        if (failure is CancellationException) throw failure
                        if (mutableUiState.value.titleId == titleId) mutableUiState.value =
                            mutableUiState.value.copy(runOptionsFailure = failure)
                    },
                )
            }
        }
    }

    private val replay: EnvSwitchChoice get() = mutableUiState.value.runOptions?.replay ?: EnvSwitchChoice.FOLLOW
    private val menuButton: EnvSwitchChoice get() = mutableUiState.value.runOptions?.menuButton ?: EnvSwitchChoice.FOLLOW
    private val movieFast: EnvSwitchChoice get() = mutableUiState.value.runOptions?.movieFast ?: EnvSwitchChoice.FOLLOW
    private val externalDisplay: Boolean get() = mutableUiState.value.runOptions?.externalDisplay ?: false

    fun selectLanguage(language: String?) = updateRunOptions(language, mutableUiState.value.runOptions?.driver, replay, menuButton, movieFast, externalDisplay)

    fun selectDriver(driver: String?) = updateRunOptions(mutableUiState.value.runOptions?.language, driver, replay, menuButton, movieFast, externalDisplay)

    fun selectReplay(value: EnvSwitchChoice) = updateRunOptions(mutableUiState.value.runOptions?.language, mutableUiState.value.runOptions?.driver, value, menuButton, movieFast, externalDisplay)

    fun selectMenuButton(value: EnvSwitchChoice) = updateRunOptions(mutableUiState.value.runOptions?.language, mutableUiState.value.runOptions?.driver, replay, value, movieFast, externalDisplay)

    fun selectMovieFast(value: EnvSwitchChoice) = updateRunOptions(mutableUiState.value.runOptions?.language, mutableUiState.value.runOptions?.driver, replay, menuButton, value, externalDisplay)

    fun selectExternalDisplay(value: Boolean) = updateRunOptions(mutableUiState.value.runOptions?.language, mutableUiState.value.runOptions?.driver, replay, menuButton, movieFast, value)

    /** 帧率限制：写数据包 settings.txt 的 fps_target=，下次启动游戏生效（宿主只在启动时读一次） */
    fun selectFpsTarget(target: Int) {
        val pack = activePack ?: return
        val titleId = mutableUiState.value.titleId ?: return
        viewModelScope.launch {
            FpsTargetSettings.write(pack, target)   // 几百字节的 settings.txt，直接在调用处写（同上）
            if (mutableUiState.value.titleId == titleId) mutableUiState.value =
                mutableUiState.value.copy(fpsTarget = target)
        }
    }

    private fun updateRunOptions(language: String?, driver: String?, replay: EnvSwitchChoice,
                                  menuButton: EnvSwitchChoice, movieFast: EnvSwitchChoice, externalDisplay: Boolean) {
        val pack = activePack ?: return
        val titleId = mutableUiState.value.titleId ?: return
        runOptionsJob?.cancel()
        runOptionsJob = viewModelScope.launch {
            runCatching { runOptionsRepository.update(pack, language, driver, replay, menuButton, movieFast, externalDisplay) }.fold(
                onSuccess = { snapshot ->
                    if (mutableUiState.value.titleId == titleId) mutableUiState.value =
                        mutableUiState.value.copy(runOptions = snapshot, runOptionsFailure = null)
                },
                onFailure = { failure ->
                    if (failure is CancellationException) throw failure
                    if (mutableUiState.value.titleId == titleId) mutableUiState.value =
                        mutableUiState.value.copy(runOptionsFailure = failure)
                },
            )
        }
    }

    /** 「重建运行库」弹窗的数据：main、全局 edge、本游戏的配置三组；包记录的是哪份（被删了要说）、各有没有漂移 */
    data class BuildCoreChoice(
        val configs: List<Configs.Entry>,   // 本游戏自己的配置（别家游戏的不进这个弹窗）
        val edge: Configs.Entry?,           // 全局配置（configs/edge），不存在或清单坏了为 null
        val recorded: String,          // 包记录的构建核心（"" = main 或旧包无记录）
        val recordedMissing: Boolean,  // 记录的那份已被删除（edge 被删同样算）
        val drifted: Set<String>,      // 漂移的构建核心（文件夹名）
    )

    suspend fun buildCoreChoice(pack: File, titleId: String): BuildCoreChoice = withContext(Dispatchers.IO) {
        val p = paths ?: return@withContext BuildCoreChoice(emptyList(), null, "", false, emptySet())
        buildCoreChoice(p.configs, p.tool, pack, titleId)
    }

    // 构建核心的导入与删除在 设置 → 构建核心 的管理页（BuildCoresViewModel）；这里只读列表

    fun close(titleId: String) {
        if (mutableUiState.value.titleId != titleId) return
        runOptionsJob?.cancel()
        runOptionsJob = null
        activePack = null
        savedStateHandle[KEY_TITLE_ID] = null
        mutableUiState.value = GameDetailUiState()
    }

    private companion object {
        const val KEY_TITLE_ID = "gameDetailTitleId"
    }
}

/**
 * 弹窗数据的纯文件装配（JVM 可测）：只列本游戏 <tid>-- 前缀的配置，全局 edge 单独一组；
 * 包记录缺失的判定把 edge 算进去（记录是 edge 而 edge 文件夹没了，同样标缺失回落 main）。
 */
internal fun buildCoreChoice(
    configsDir: java.io.File,
    toolDir: java.io.File,
    pack: java.io.File,
    titleId: String,
): GameDetailViewModel.BuildCoreChoice {
    // 三组组装与构建页的构建包卡共用（Configs.coreChoices）；这里只再加包记录的判定
    val choices = Configs.coreChoices(configsDir, toolDir, titleId)
    val built = Configs.builtFrom(pack)
    val recorded = if (built.kind == "config") built.folder else ""
    return GameDetailViewModel.BuildCoreChoice(
        choices.configs, choices.edge, recorded,
        recorded.isNotEmpty() && !Configs.coreKnown(recorded, choices.configs, choices.edge),
        choices.drifted,
    )
}
