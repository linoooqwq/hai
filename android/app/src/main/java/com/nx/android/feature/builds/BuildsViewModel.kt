package com.nx.android.feature.builds

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.compose.runtime.snapshotFlow
import com.nx.android.appstate.LibraryState
import com.nx.android.appstate.PortState
import com.nx.android.appstate.EnvCheckState
import com.nx.android.core.storage.AppPaths
import com.nx.android.data.ProfilesPack
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import com.nx.android.domain.porting.PortPhase
import com.nx.android.domain.BuildOptions
import com.nx.android.domain.GameConfig
import com.nx.android.domain.GameInfo
import com.nx.android.domain.GameInspector
import com.nx.android.data.PrefsStore
import com.nx.android.data.porting.BuildSessionRepository
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import javax.inject.Inject
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

data class BuildsUiState(
    val target: String? = null,
    val phase: PortPhase = PortPhase.IDLE,
    val progress: Float = 0f,
    val gameFile: String = "",
    val startedAt: Long = 0L,
    val stageOf: Int = 0,
    val stages: Int = 0,
    val stageName: String = "",
    val stageStep: String = "",
    val log: List<String> = emptyList(),
    val history: List<PortState.Record> = emptyList(),
    val running: Boolean = false,
)

/** What the page has to say out loud by itself. */
enum class BuildsNotice {
    /** The game has no profile for Android: the experimental port is ticked and the player is told why. */
    EXPERIMENTAL_AUTO,
}

@HiltViewModel
class BuildsViewModel @Inject constructor(
    val library: LibraryState,
    val port: PortState,
    private val sessions: BuildSessionRepository,
    inspector: GameInspector,
    private val prefs: PrefsStore,
    private val envCheck: EnvCheckState,
    @ApplicationContext app: Context,
    private val paths: AppPaths,
) : ViewModel() {
    /** The game profiles the player imported (the app does not carry them) */
    val profilesCount: Int get() = envCheck.profilesCount

    /** The imported profiles that are ported to Android (the rest are upstream's iOS ones) */
    val profilesPorted: Int get() = envCheck.profilesPorted

    /** The game profiles package of this build against the player's own layer */
    private val pack = ProfilesPack.of(app, File(paths.nxHome, "profiles"))

    /**
     * 这一版的档案包里有这个游戏，玩家那一份里没有：玩家的档案包比游戏旧，移植器找不到它的档案。
     * 只是一句提示（识别卡片下面），不拦着构建。
     */
    var packStale by mutableStateOf(false)
        private set

    /** Reads the imported profiles again: a package may have been imported since the page was last on screen */
    fun refreshProfiles() = envCheck.refreshProfiles()
    var selectedBuildId by mutableStateOf("")
        private set
    var preparedConfig by mutableStateOf<GameConfig?>(null)
        private set
    var preparedConfigWasMissing by mutableStateOf(false)
        private set
    var preparing by mutableStateOf(false)
        private set

    /** What the selected game file holds (the porter's own reading of it) */
    val gameInfo = GameInfoReader(inspector, viewModelScope)

    /** 轻量重读的门：记住上一次 inspect 用的构建核心（setTarget 与选择器重跑共用，同一核心不重复读） */
    private val coreGate = CoreReadGate()

    /** 构建核心选择器的数据：目标游戏的全部配置（识别出 title ID 后读取），以及各有没有漂移 */
    var buildCores by mutableStateOf<List<com.nx.android.data.Configs.Entry>>(emptyList())
        private set

    /** 全局配置（configs/edge）：存在时进选择弹框的「全局」组（与游戏无关，title ID 未识别也照读） */
    var buildCoreEdge by mutableStateOf<com.nx.android.data.Configs.Entry?>(null)
        private set
    var coreDrift by mutableStateOf<Set<String>>(emptySet())
        private set

    /** A message for the screen: the counter gives every notice its own, so the same one can come twice. */
    var noticeSeq by mutableStateOf(0)
        private set
    var notice by mutableStateOf<BuildsNotice?>(null)
        private set

    // Eagerly：这一页不在眼前时也跟着一份状态（切回来时第一帧就是选中的那个游戏，不是空的那一页）
    val uiState: StateFlow<BuildsUiState> = snapshotFlow {
        BuildsUiState(
            target = library.buildsTarget?.absolutePath,
            phase = port.phase,
            progress = port.progress,
            gameFile = port.gameFile,
            startedAt = port.startedAt,
            stageOf = port.stageOf,
            stages = port.stages,
            stageName = port.stageName,
            stageStep = port.stageStep,
            log = port.log,
            history = port.history,
            running = port.running,
        )
    }.stateIn(viewModelScope, SharingStarted.Eagerly, BuildsUiState())

    init {
        // 每读完一次游戏信息就照着它做一次决定（读到的答案属于当前选中的那个文件）
        viewModelScope.launch {
            snapshotFlow { gameInfo.reads }.collect {
                applyProfile(gameInfo.info)
                loadBuildCores(gameInfo.info?.titleId.orEmpty())
            }
        }
        // 档案包的时效（与上面那条并列，不动它）：换了游戏、或者玩家导入过档案包之后重算
        viewModelScope.launch {
            snapshotFlow { Pair(gameInfo.reads, envCheck.profilesRead) }.collect { checkPack() }
        }
    }

    /** 这一版的档案包里有、玩家那一份里没有 */
    private fun checkPack() {
        packStale = pack.stale(gameInfo.info?.titleId.orEmpty())
    }

    /** 读这局有哪些构建包（纯文件读取，IO 线程）：本游戏配置 + 全局 edge + 漂移（edge 也查） */
    private fun loadBuildCores(titleId: String) {
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            // 三组组装与重建运行库的弹窗共用（Configs.coreChoices）：空 title ID 时 configs 为空、edge 照读
            val choices = com.nx.android.data.Configs.coreChoices(paths.configs, paths.tool, titleId)
            buildCores = choices.configs
            buildCoreEdge = choices.edge
            coreDrift = choices.drifted
        }
    }

    fun setTarget(file: File?, config: GameConfig? = null, savedConfigMissing: Boolean = false) {
        selectedBuildId = ""
        preparedConfig = config
        preparedConfigWasMissing = savedConfigMissing
        preparing = file != null
        library.buildsTarget = file
        if (file == null) {
            coreGate.reset()
            gameInfo.clear()
        } else {
            // 新文件必读：按当前选定的构建核心读（生效树口径，与选择器重跑同一个门）
            coreGate.reset()
            val core = (config ?: library.configOf(file)).buildCore
            if (coreGate.due(core)) gameInfo.read(file, prefs.keys, core)
        }
    }

    /**
     * 切换构建包后的轻量重读：所选配置自带 profile/<tid>/ 时生效树里就有了这局的档案，
     * 「尚未适配」的判定要按新树重算（它驱动实验勾选与构建参数，不是展示层）。
     * 与 setTarget 的首轮共用一个门：同一核心不重复读，不循环。
     */
    fun reinspectForConfig(file: File, config: String) {
        if (coreGate.due(config)) gameInfo.read(file, prefs.keys, config)
    }

    fun buildStarted() { preparing = false }

    fun openBuild(id: String) { selectedBuildId = id }
    fun closeBuild() { selectedBuildId = "" }
    fun logTail(id: String): List<String> = if (id == port.buildId) port.log else sessions.tail(id)
    fun fullLog(id: String): String = runCatching {
        val file = sessions.logFile(id) ?: return ""
        file.readText(Charsets.UTF_8)
    }.getOrDefault("")

    fun clearLog() = port.clearLog()

    /** The screen has said the notice out loud. */
    fun clearNotice() { notice = null }

    /**
     * The game the porter has no profile for: the port can only run as an experimental one, so the option is
     * ticked for the player and the reason is given. The choice is written to the game's own options, so the
     * library's panel and the next build say the same.
     */
    private fun applyProfile(info: GameInfo?) {
        if (info == null) return
        val file = library.buildsTarget ?: return
        val config = preparedConfig ?: library.configOf(file)
        val updated = BuildOptions.withExperimental(config, info) ?: return
        library.setConfig(file, updated)
        preparedConfig = updated
        notice = BuildsNotice.EXPERIMENTAL_AUTO
        noticeSeq++
    }
}

/**
 * The gate of the light re-read: the build core the last inspect ran with. A read is due only when
 * the core changed - the first read after setTarget and the picker's re-reads share the gate, so a
 * core never gets read twice in a row (and a re-read never loops: the read itself changes no core).
 */
internal class CoreReadGate {
    private var last: String? = null

    /** Due when the core differs from the last read's (a reset gate is always due); remembers it. */
    fun due(config: String): Boolean = (last != config).also { if (it) last = config }

    /** A new target file: the next read is due whatever the core is. */
    fun reset() {
        last = null
    }
}
