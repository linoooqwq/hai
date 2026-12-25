package com.nx.android.game

import android.annotation.SuppressLint
import android.app.Activity
import android.app.GameManager
import android.content.Intent
import android.content.res.Configuration
import android.hardware.input.InputManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.lifecycle.setViewTreeViewModelStoreOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import com.nx.android.NxApp
import com.nx.android.R
import com.nx.android.appstate.PageFacts
import com.nx.android.appstate.PageState
import com.nx.android.appstate.PageStateStore
import com.nx.android.agent.runtime.GamespecExporter
import com.nx.android.agent.runtime.openGamespecIssue
import com.nx.android.agent.ui.AgentConversationState
import com.nx.android.agent.ui.AgentDrawerHost
import com.nx.android.agent.ui.AgentEdgeBadge
import com.nx.android.core.storage.AppPaths
import com.nx.android.core.ui.ProvideAppLocale
import com.nx.android.core.ui.theme.NxPalette
import com.nx.android.core.ui.theme.NxTheme
import com.nx.android.data.AppLocale
import com.nx.android.data.AppLog
import com.nx.android.data.CheatRepo
import com.nx.android.data.Configs
import com.nx.android.data.FrameGenKnobs
import com.nx.android.data.FrameGenSettings
import com.nx.android.data.FpsTargetSettings
import com.nx.android.data.GameLog
import com.nx.android.data.Gamespec
import com.nx.android.data.LosslessDll
import com.nx.android.data.ModStore
import com.nx.android.data.MotionKnobs
import com.nx.android.data.MotionSettings
import com.nx.android.data.PrefsStore
import com.nx.android.data.RatePin
import com.nx.android.data.RateSettings
import com.nx.android.data.RuntimeCompiler
import com.nx.android.data.RuntimeStorage
import com.nx.android.data.RuntimeLibraries
import com.nx.android.data.drivers.Drivers
import com.nx.android.data.hasGyroscope
import com.nx.android.data.library.LibraryFileScanner
import com.nx.android.data.playback.PackEnvStore
import com.nx.android.domain.PortablePack
import com.nx.android.domain.RuntimeBuildMarker
import com.nx.android.game.GameActivity.Companion.prepareScope
import com.nx.android.game.hud.HudField
import com.nx.android.game.hud.HudOverlay
import com.nx.android.game.input.PadEditor
import com.nx.android.game.input.PadStyle
import com.nx.android.game.input.PadView
import com.nx.android.game.overlay.GameDrawer
import com.nx.android.game.overlay.TextPrompt
import com.nx.android.game.overlay.audioOutputDevices
import com.nx.android.input.GamepadScan
import com.nx.android.input.PadAssignment
import com.nx.android.input.PadAxes
import com.nx.android.agent.ui.AgentDrawerHost as AgentDrawerHostAlias
import dagger.hilt.android.AndroidEntryPoint
import java.io.File
import java.lang.ref.WeakReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject
import org.json.JSONObject

/**
 * 音量键归 Android：游戏的音频走媒体音量组（AAUDIO_USAGE_GAME），系统拿不到这些键就永远调不了音量
 * （音量条不出现，游戏的声音也一点不变）。其余按键照旧交给游戏。
 */
internal fun forwardsKeyToGame(keyCode: Int): Boolean =
    keyCode != KeyEvent.KEYCODE_VOLUME_UP &&
        keyCode != KeyEvent.KEYCODE_VOLUME_DOWN &&
        keyCode != KeyEvent.KEYCODE_VOLUME_MUTE

/** 游戏页的准备阶段（Loading 页的状态）：进程级的，页面重建时新实例读到的是同一份 */
internal enum class PreparePhase { IDLE, RUNNING, READY, FAILED }

/**
 * One game in this process (":play"): the launch lands here first as a Loading page, and a prepare of
 * the process's own ([prepareScope], outliving any activity instance) brings the host in — the fingerprint
 * is checked against the pack, a stale runtime is rebuilt by a porter subprocess right here, and the host
 * is copied into the app's private folder. Only when that is done does the page load the host
 * ([System.load]), put the SurfaceView in (its surfaceCreated must not fire before the host is in) and
 * start it ([Native.start]).
 *
 * 游戏内的一切界面都归 App 画（虚拟手柄、七页签抽屉、计数器、布局编辑器、存档选择器）；
 * 宿主核心只管跑游戏，菜单键（Back / 手柄菜单键）发通知回来，App 再把抽屉打开（[onHostNotice]）。
 * App 在游戏画面上还画助手（左缘的徽标、右缘滑出的抽屉，游戏照常跑）。宿主菜单的「声音输出」回调游戏页的
 * [openAudioMenu]，弹 App 自己的选设备对话框。宿主结束进程就是游戏结束（一个进程一个进程一把钥匙——
 * 一个进程一个游戏），[endProcess] 是主动版。起来了的宿主不能在同进程再起一次，重建出来的活动只把
 * 新窗口交给跑着的游戏（[hostRunning]）。
 */
@AndroidEntryPoint
class GameActivity : ComponentActivity(), SurfaceHolder.Callback {

    companion object {
        const val EXTRA_PACK = "pack"          // the data pack folder (the port's output, shared storage)
        const val EXTRA_TITLE_ID = "title_id"  // keeps the saves, the temp and the log apart per game
        const val EXTRA_NAME = "name"
        const val EXTRA_REBUILD = "rebuild"    // the runtime is rebuilt first, whatever it looks like now
        const val EXTRA_CONFIG = "config"      // which build core the rebuild compiles with (a configs/ folder; absent = the pack's own record)

        /** a start already happened in this process: a recreated activity takes the running game's window over */
        @Volatile var hostRunning = false

        /** the prepare runs on the process's own scope: an activity recreation does not kill it, and does not re-run it */
        private val prepareScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        private var prepareJob: Job? = null

        // ---- the prepare's states, process-level: the Loading page of whichever instance is current reads these ----
        internal var preparePhase by mutableStateOf(PreparePhase.IDLE); private set
        internal var prepareStep by mutableStateOf("")       // what the prepare is doing right now (the porter's line)
        internal var prepareReason by mutableStateOf("")     // the failure's own reason (why the rebuild stopped)
        @Volatile private var preparedHostPath = ""          // where the prepared host landed (READY)
        @Volatile private var startClaimed = false           // exactly one instance turns a READY prepare into a game
        private var currentInstance = WeakReference<GameActivity?>(null)

        /** the game again (back from the app): the running page comes to the front, no new one is made */
        fun resume(activity: Activity) {
            activity.startActivity(
                Intent(activity, GameActivity::class.java).setFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))
        }
    }

    @Inject lateinit var compiler: RuntimeCompiler
    @Inject lateinit var runtimeStorage: RuntimeStorage
    /** 攻关档案的导出：打包器在环境里跑 */
    @Inject lateinit var exporter: GamespecExporter
    /** 玩家的 nx2android 文件夹：攻关档案（gamespec/）落在里面 */
    @Inject lateinit var paths: AppPaths
    /** 助手的会话：整个 App 一份——首页的抽屉与这里的抽屉看的都是它 */
    @Inject lateinit var agentConversation: AgentConversationState
    /** 页面状态快照：助手想知道玩家此刻在哪一局，就读它 */
    @Inject lateinit var pageState: PageStateStore

    /** 界面语言：toast 与助手的词从这里取 */
    private val locale: AppLocale get() = (application as NxApp).locale

    private var packPath: String? = null
    private var packTitleId: String? = null
    private var packName: String = ""
    /** 这次进来是要重建运行库的（游戏闪退后玩家点的「重新构建」）：目录里那份对不上也不将就，重编一次 */
    private var forceRebuild = false
    private var configChoice = ""   // 这次重建点名要用的构建核心（"" = 沿用包记录）

    /** 玩家在处理哪一局：助手据此知道这局是哪一局、运行参数是什么 */
    private fun gamePageState(): PageState {
        val facts = mutableMapOf<String, String>()
        // 运行参数：包里的 env.txt 写着它们（语言与 Vulkan 驱动）
        packPath?.let { pack ->
            val (lang, driver) = PackEnvStore.current(File(pack))
            if (!lang.isNullOrBlank()) facts[PageFacts.LANGUAGE] = lang
            if (!driver.isNullOrBlank()) facts[PageFacts.DRIVER] = driver
        }
        return PageState(
            page = "game",
            titleId = packTitleId.orEmpty(),
            name = packName,
            facts = facts,
        )
    }

    /** the game UI (surface, assistant) is in the view tree: the native calls and the input paths are live */
    private var gameUiReady = false

    // 助手在游戏画面上的入口（左缘的那条把手）：玩家可以在设置里把它收走
    private var agentBadge by mutableStateOf(true)
    /** 助手的侧抽屉开着吗（游戏里从左边缘那枚徽标进来） */
    private var agentDrawerOpen by mutableStateOf(false)
    /** 抽屉第一次打开之后就一直留在组合里；之前不组合它（游戏启动时不必付这份开销） */
    private var agentEverOpened by mutableStateOf(false)
    /** 宿主菜单的「声音输出」弹出的 App 对话框（列系统给的设备，选了经 JNI 送回宿主） */
    private var audioMenuOpen by mutableStateOf(false)

    // ---- 七页签抽屉（玩家前端）：游戏内的暂停菜单，App 画，宿主只发通知 ----
    /** 抽屉开着吗（从左缘滑出；☰ 键、Back 键、手柄菜单键都走 [onHostNotice] 开关它） */
    private var drawerOpen by mutableStateOf(false)
    /** 游戏停了吗（抽屉里点的「暂停」；停了画面盖一层半透明黑，点它继续） */
    private var paused by mutableStateOf(false)
    /** 虚拟手柄（A 路恢复的 PadView）：游戏画面上的触屏按键，☰ 键挂在它上面 */
    private lateinit var padView: PadView
    /** 布局编辑器开着吗（从抽屉的「操作」页签进来；开着时游戏暂停、触摸只归编辑器） */
    private var editorOpen by mutableStateOf(false)
    /** 宿主请玩家输一段字时弹出的系统输入法（[onHostNotice] 收到 3 才弹） */
    private var textReq by mutableStateOf<TextReq?>(null)
    /** 宿主 textRequest 的解析结果：标题、已有的字、最多几个字 */
    private data class TextReq(val title: String, val initial: String, val max: Int)
    /** 帧生成（抽屉「帧生成」页签的存取） */
    private lateinit var fgSettings: FrameGenSettings
    /** 帧率档位（抽屉「性能」页签的存取） */
    private lateinit var rateSettings: RateSettings
    /** 体感（抽屉「操作」页签的存取） */
    private lateinit var motionSettings: MotionSettings
    /** 金手指的状态（抽屉「金手」页签读它；下载/开关走 [CheatRepo]） */
    private var cheatStatus by mutableStateOf(CheatStatus())
    /** 计数器（抽屉「HUD」页签的存取）：开/关、设备行、字段、华氏度 */
    private val prefs: PrefsStore get() = PrefsStore(this)
    private var hudStats by mutableStateOf(false)
    private var hudDevice by mutableStateOf(false)
    private var hudFields by mutableStateOf(HudField.DEFAULT)
    private var hudFahrenheit by mutableStateOf(false)
    /** 手柄（在用的物理手柄的设备号：插着且发过输入的才算——只插上不算） */
    private val ctrlDevices = mutableSetOf<Int>()
    private var ctrlListener: InputManager.InputDeviceListener? = null
    private var ctrlCount = 0
    /** 扫描码直通（[Native.keyScan]）本机支不支持：不支持就退回普通按键 */
    private var scanSupported = true

    private val inputManager: InputManager get() = getSystemService(InputManager::class.java)

    private fun isGamepad(deviceId: Int): Boolean {
        val d = inputManager.getInputDevice(deviceId) ?: return false
        if (d.isVirtual) return false   // 虚拟设备（小米常驻的 uinput-xiaomi 之类）：它说是手柄，却从不发输入
        val s = d.sources
        return (s and InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD ||
               (s and InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK
    }

    private fun immersive() {
        window.decorView   // the decor must exist: the insets controller hangs off it (a plain Activity has none until it is asked for)
        if (Build.VERSION.SDK_INT >= 30) window.insetsController?.let {
            it.hide(WindowInsets.Type.systemBars())
            it.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        } else @Suppress("DEPRECATION") window.decorView.systemUiVisibility =
            (View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION)
    }

    /**
     * 横屏时窗口铺满整块屏幕：默认的挖孔策略下，系统把整个窗口避开刘海/挖孔，窗口窄一条。
     * 游戏画面是在这个窗口里居中的，于是整幅画面被推到右边，左边多出一条黑带（挖孔正好在那条带上）。
     * 允许画进挖孔区之后，窗口就是整块屏幕，画面居中到整块屏上，左右黑边等宽，挖孔落在黑边里。
     */
    private fun drawOverCutout() {
        if (Build.VERSION.SDK_INT < 28) return   // 挖孔从 Android 9 起才有；更早的设备本来就不避让
        val lp = window.attributes
        lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        window.attributes = lp
        WindowCompat.setDecorFitsSystemWindows(window, false)   // 内容铺满整块屏幕，inset 自己处理
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 游戏进程自己的日志（App 的日志只在主进程里开过，这里也开一份：游戏出问题时看得到）
        AppLog.init(this)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        currentInstance = WeakReference(this)
        packPath = intent.getStringExtra(EXTRA_PACK)
        packTitleId = intent.getStringExtra(EXTRA_TITLE_ID)?.ifEmpty { null }
        packName = intent.getStringExtra(EXTRA_NAME) ?: ""
        forceRebuild = intent.getBooleanExtra(EXTRA_REBUILD, false)
        configChoice = intent.getStringExtra(EXTRA_CONFIG).orEmpty()
        immersive()
        drawOverCutout()
        if (hostRunning) { installGameUi(); setupExternalDisplay(); return }   // a recreation (the system rebuilt the activity): the running game takes the new window in surfaceCreated
        // 没带包的一条（resume 的自愈）：这个进程里没有正在跑的游戏，也没有准备在进行——
        // 它是「从不杀」模型下的清道夫，把幽灵进程收掉。
        if (packPath.isNullOrEmpty()) {
            toast(locale.str(R.string.game_no_game_to_run)); endProcess(); return
        }
        // 上一份准备已经就绪（页面在准备期被重建、又或上一个实例没了）：这份实例直接接手开跑
        if (preparePhase == PreparePhase.READY && !startClaimed && preparedHostPath.isNotEmpty()) {
            startClaimed = true
            startGame(preparedHostPath)
            return
        }
        // 出生即 Loading：Back 被接管，SurfaceView 一概不进视图树——
        // surfaceCreated 若早于 System.load 会抛 UnsatisfiedLinkError。准备在进程级的协程里做，
        // 页面重建时不重跑（新实例只接管 Loading 界面）。
        showLoading()
        startPrepare()
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_LONG).show()

    // ---- 出生即 Loading：准备期的唯一画面（进行中 / 失败，成功后整个被游戏 UI 换掉）----

    private fun showLoading() {
        gameUiReady = false
        val loading = ComposeView(this)
        loading.setViewTreeLifecycleOwner(this)
        loading.setViewTreeViewModelStoreOwner(this)
        loading.setViewTreeSavedStateRegistryOwner(this)
        loading.setContent { NxTheme { ProvideAppLocale(locale) { LoadingPage() } } }
        setContentView(loading)
    }

    @Composable
    private fun LoadingPage() {
        val name = packName
        androidx.compose.foundation.layout.Box(Modifier.fillMaxSize().background(Color.Black), contentAlignment = Alignment.Center) {
            Column(
                Modifier.padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                if (name.isNotBlank()) {
                    Text(name, color = Color.White,
                         style = MaterialTheme.typography.titleLarge,
                         maxLines = 1)
                    Spacer(Modifier.height(18.dp))
                }
                when (preparePhase) {
                    PreparePhase.RUNNING -> {
                        CircularProgressIndicator(color = NxPalette.Cream)
                        Spacer(Modifier.height(14.dp))
                        Text(stringResource(R.string.runtime_rebuilding), color = Color.White.copy(alpha = 0.75f),
                             style = MaterialTheme.typography.bodyMedium)
                        // 进度来自同进程读 porter 子进程的 stdout：它说到哪儿了，这里就写到哪儿
                        if (prepareStep.isNotBlank()) Text(prepareStep, color = Color.White.copy(alpha = 0.5f),
                             style = MaterialTheme.typography.bodySmall, maxLines = 2)
                        Spacer(Modifier.height(10.dp))
                        Text(stringResource(R.string.runtime_rebuild_hint), color = Color.White.copy(alpha = 0.5f),
                             style = MaterialTheme.typography.bodySmall,
                             textAlign = TextAlign.Center)
                    }
                    PreparePhase.FAILED -> {
                        Text(prepareReason.ifBlank { stringResource(R.string.runtime_update_failed) },
                             color = Color.White, style = MaterialTheme.typography.bodyMedium,
                             textAlign = TextAlign.Center)
                        Spacer(Modifier.height(22.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            Button(onClick = { startPrepare() }) {   // 重试：重新判断一次并再准备
                                Text(stringResource(R.string.runtime_retry))
                            }
                            Button(onClick = { endProcess() }) {
                                Text(stringResource(R.string.drawer_exit))
                            }
                        }
                    }
                    PreparePhase.READY, PreparePhase.IDLE -> {}
                }
            }
        }
    }

    // ---- 准备：指纹检查 →（对不上就地重建）→ 拷进私有目录；全程在进程级协程里 ----

    private fun startPrepare() {
        if (prepareJob?.isActive == true) return   // 页面重建：协程还在，新实例只接管 Loading 界面
        val pack = packPath ?: return
        startClaimed = false
        preparePhase = PreparePhase.RUNNING
        prepareStep = ""
        prepareReason = ""
        prepareJob = prepareScope.launch {
            val outcome = prepareRuntime(File(pack))
            withContext(Dispatchers.Main) {
                if (outcome.ok) {
                    // 成功：Loading 收起。由「当下活着的那份实例」开跑（重建期间的新实例接手）
                    preparedHostPath = outcome.hostPath
                    val driver = currentInstance.get()
                    if (driver != null && !startClaimed) {
                        startClaimed = true
                        driver.startGame(outcome.hostPath)
                    } else preparePhase = PreparePhase.READY   // 没有活着的实例：下一次 onCreate 接手
                } else {
                    preparePhase = PreparePhase.FAILED
                    prepareReason = outcome.reason
                    // 起不来也是这局的事：记进那局的档案
                    Gamespec.appendEvent(
                        paths.nxHome,
                        packTitleId.orEmpty(),
                        Gamespec.LAUNCH_FAILED,
                        outcome.reason,
                    )
                }
            }
        }
    }

    private data class PrepareOutcome(val ok: Boolean = false, val hostPath: String = "", val reason: String = "")

    private suspend fun prepareRuntime(pack: File): PrepareOutcome {
        val ported = LibraryFileScanner.portFromPack(pack)
            ?: return PrepareOutcome(reason = locale.str(R.string.main_cannot_run_not_a_pack, pack.name))
        val dir = runtimeStorage.dir(ported.titleId)
        // forceRebuild：玩家点名要重建（闪退后的「重新构建」）——目录里那份对不上也不将就，一律重编。
        // 旧格式的包（清单带 host，运行库在包里）：包里那份若还是旧前端的 libdmplay.so，不晋升——
        // 就地重建（重建写的是新名字 libdmhost.so 与新标记，旧文件随之作废）。
        if (ported.hostDeclared) {
            if (ported.runnable && !forceRebuild && ported.host.name == "libdmhost.so") {
                if (runtimeStorage.complete(dir) && runtimeStorage.matches(ported, runtimeStorage.readMarker(dir))) {
                    return PrepareOutcome(ok = true, hostPath = runtimeStorage.hostOf(dir).absolutePath)
                }
                try {
                    prepareStep = locale.str(R.string.runtime_promoting)
                    withContext(Dispatchers.IO) {
                        RuntimeLibraries.copyForLaunch(ported, dir)
                    }
                    // 拷完由 App 写入构建标记（标记最后落盘：它在就说明运行库完整，下次启动直接加载）。
                    runtimeStorage.writeMarker(dir, RuntimeBuildMarker(profileH = ported.profileH))
                } catch (e: Exception) {
                    return PrepareOutcome(reason = e.message.orEmpty().ifBlank { e.javaClass.simpleName })
                }
                if (!runtimeStorage.complete(dir)) {
                    return PrepareOutcome(reason = locale.str(R.string.main_cannot_run_no_host, pack.name))
                }
                return PrepareOutcome(ok = true, hostPath = runtimeStorage.hostOf(dir).absolutePath)
            }
            rebuild(pack)?.let { return it }
        } else {
            // 新格式：运行库是统一目录里的正本，标记在就零拷贝加载——App 更新不动它（不按版本重建）；
            // 只有标记没了或文件不完整（无法加载）才就地重建，重建把运行库写回目录，启动判断只读目录侧。
            if (!forceRebuild && runtimeStorage.complete(dir) && runtimeStorage.matches(ported, runtimeStorage.readMarker(dir))) {
                return PrepareOutcome(ok = true, hostPath = runtimeStorage.hostOf(dir).absolutePath)
            }
            rebuild(pack)?.let { return it }
        }
        // 重建之后（或目录里已就位的那份）：清单与标记都核对过了，这里只认目录
        val fresh = LibraryFileScanner.portFromPack(pack) ?: ported
        val freshMarker = runtimeStorage.readMarker(ported.titleId)
        if (!runtimeStorage.complete(dir) || !runtimeStorage.matches(fresh, freshMarker)) {
            return PrepareOutcome(reason = locale.str(R.string.game_needs_report))
        }
        runtimeStorage.pruneLegacyHost(dir)   // 改名前的旧前端库（libdmplay.so）：新库就位后才扔（重建失败时它还能跑）
        return PrepareOutcome(ok = true, hostPath = runtimeStorage.hostOf(dir).absolutePath)
    }

    /**
     * 就地重建（porter 子进程，stdout 读进来就是 Loading 的进度）；成功返回 null，失败返回原因。
     *
     * 这一步的输出写进游戏自己的文件夹（rebuild.log，每次重建覆盖）：重建只发生在启动这一刻，
     * 它属于这个游戏，游戏详情页的日志包会把它一起带走。
     */
    private suspend fun rebuild(pack: File): PrepareOutcome? {
        // 自动重建（没点名配置）沿用包记录：记录的配置已被删除时不能跟着启动失败——
        // 显式回落 main，并在这一局的档案里留一句（为什么这局用了 main）
        var effectiveConfig = configChoice
        if (effectiveConfig.isBlank()) {
            val built = Configs.builtFrom(pack)
            if (built.kind == "config" && built.folder.isNotEmpty() &&
                !File(paths.configs, built.folder).isDirectory
            ) {
                effectiveConfig = "main"
                Gamespec.appendEvent(
                    paths.nxHome,
                    packTitleId.orEmpty(),
                    Gamespec.REBUILD,
                    "recorded build core is gone, falling back to main: ${built.folder}",
                    config = "main",
                )
            }
        }
        val writer = try {
            val log = File(pack, GameLog.REBUILD_FILE)
            log.writeText("")
            log.writer()
        } catch (e: Exception) {
            null
        }
        val result = compiler.rebuild(pack.absolutePath, config = effectiveConfig) { line ->
            prepareStep = line
            try {
                writer?.write(line + "\n")
                writer?.flush()
            } catch (e: Exception) {
            }
        }
        try { writer?.close() } catch (e: Exception) {}
        // 重建是这局的事：记进那局的档案（玩家问「刚才为什么重编了一遍」时查得到）
        Gamespec.appendEvent(
            paths.nxHome,
            packTitleId.orEmpty(),
            Gamespec.REBUILD,
            if (result.success) "runtime rebuild done" else "runtime rebuild failed: ${result.reason}",
            config = packPath?.let { PortablePack.configOf(File(it)) }.orEmpty(),
        )
        if (!result.success) return PrepareOutcome(reason = result.reason)
        return null
    }

    // ---- 开跑：加载宿主 → 游戏进视图树 → Native.start（全部在主线程上，SurfaceView 最后进）----

    private fun startGame(host: String) {
        preparePhase = PreparePhase.IDLE
        try {
            System.load(host)
        } catch (t: Throwable) {
            preparePhase = PreparePhase.FAILED
            prepareReason = locale.str(R.string.game_cannot_load_host, t.message)
            showLoading()
            Gamespec.appendEvent(
                paths.nxHome,
                packTitleId.orEmpty(),
                Gamespec.LAUNCH_FAILED,
                prepareReason,
            )
            return
        }
        installGameUi()
        val pack = packPath ?: return endProcess()
        val titleId = packTitleId
        // 七页签抽屉的存取（每个游戏各记一份）：帧生成、帧率档位、体感；计数器的行在下面另读。
        fgSettings = FrameGenSettings(PrefsStore(this), titleId.orEmpty())
        rateSettings = RateSettings(PrefsStore(this), titleId.orEmpty())
        motionSettings = MotionSettings(PrefsStore(this), titleId.orEmpty())
        loadHudPrefs()
        // 旧前端（C 菜单）留下的 settings.txt：第一次用新前端启动，把里面的值搬进 App 的偏好
        // （帧率档位、体感、帧生成；帧率目标与 GPU 提频没有偏好存处，启动时每次都从 settings.txt 现读——见下面 env）。
        // 搬之前先把 settings.txt 备份成 settings.txt.bak-menu7（只备一次，不覆盖已有的备份）。
        migrateLegacySettings(File(pack))
        // 手柄的插拔监听：:play 进程自己的，首页那个只在主进程。
        GamepadScan.start(this)
        // 模组：玩家在这个游戏上选中的 RomFS 模组，经 DM_ROMFS_OVERLAY 交给宿主（启动 env 行先进、
        // 包 env.txt 的行后读且赢——jni_android.c 的顺序如此——所以包自带 overlay 的包明确不套）。
        // 只认 RomFS 文件替换：改选后重启游戏才生效，这些都写进 AppLog 留证据。
        val overlay = titleId?.takeIf { it.isNotBlank() }?.let { tid ->
            ModStore(PrefsStore(this), tid, paths.mods).launchOverlay(File(pack, "env.txt"))
        }
        when {
            overlay == null || overlay.reason == "off" -> {}
            overlay.ok -> AppLog.line("[mod] overlay ${overlay.romfs?.absolutePath}")
            overlay.reason == "conflict" -> AppLog.line("[RED] [mod] the pack already sets DM_ROMFS_OVERLAY; the selected mod is not applied")
            else -> AppLog.line("[RED] [mod] the selected mod is gone; not applied")
        }
        // 金手指的开关位：宿主起来之前先清掉（宿主还没起来，清的是文件里的位；不清它，
        // 上一局的开关会带进这一局——宿主读文件时以为是玩家这次点的）。
        clearCheatToggles()
        // 玩家在详情页预设的运行参数，经环境行进宿主：帧率档位（DM_FPS_PIN，0/未设 = 跟随游戏）、
        // 体感的两行（开不开、保留甩动方向）、帧生成的几行（开不开、倍数、目标、平滑度）、
        // 帧率目标（DM_FPS_TARGET，settings.txt 的 fps_target 现读）、GPU 提频（DM_GPU_TURBO，
        // settings.txt 的 gpu_turbo 现读）、金手指的目录（DM_CHEATS，总开关开着才给）。
        // 这些是启动时读的默认值——游戏内改的是即时值（抽屉的开关直接调宿主），下次启动再按这里来。
        val rate = rateSettings.load()
        val motion = motionSettings.load(hasGyroscope(this))
        val fg = fgSettings.load()
        val fpsTarget = FpsTargetSettings.read(File(pack))
        val gpuTurbo = readSettingsInt(File(pack), "gpu_turbo", 0)
        val env = (rate?.takeIf { it.fps != 0 }?.let { arrayOf("DM_FPS_PIN=${it.fps}") } ?: emptyArray()) +
            motion.envLines() +
            fg.envLines(LosslessDll.ensure(this)?.absolutePath) +
            (if (fpsTarget != 0) arrayOf("DM_FPS_TARGET=$fpsTarget") else emptyArray()) +
            (if (gpuTurbo != 0) arrayOf("DM_GPU_TURBO=1") else emptyArray()) +
            (cheatEnvLine(titleId)?.let { arrayOf(it) } ?: emptyArray()) +
            (overlay?.romfs?.let { arrayOf("DM_ROMFS_OVERLAY=${it.absolutePath}") } ?: emptyArray())
        if (!Native.start(pack, filesDir.path, titleId, resources.displayMetrics.densityDpi, env, this)) {
            endProcess()   // the save import asked to end: it happens at the next start
            return
        }
        hostRunning = true
        // 手柄的显隐与透明度先推给宿主（PadView 自己的值，启动时读的包设置），再推映射表；
        // 帧率档位启动后再推一次——包的 env.txt 里若也有 DM_FPS_PIN，包的那行赢过启动 env，
        // 玩家在抽屉里选的档位必须赢回来（上游前端就是启动后才推 perfPinSet）。
        runCatching { if (::padView.isInitialized) Native.padPrefs(padView.shown, padView.opacity) }
        pushPadMapping()
        if (rate != null && rate.fps != 0) runCatching { Native.perfPinSet(rate.fps) }
        // 金手指：状态读回来（抽屉「金手」页签显示），构建号对不上就等宿主建完再读。
        refreshCheatStatus()
        awaitCheatBuild()
        // 手柄插拔：插上新的就推一份映射表（宿主那边才认得它），拔了就把数推回去。
        watchControllers()
        // the default driver: a game whose driver was never picked runs on the app's built-in one (the row goes
        // into the pack's env.txt, which the host reads). A driver the player picked is left alone.
        applyDefaultDriver(File(pack))
        // 外接屏：宿主能接第二个窗口吗（老包没有那个能力位，这个模式对它没有意义）
        setupExternalDisplay()
    }

    /** 游戏的视图树：SurfaceView + 助手层（准备完成才建——见类注释） */
    private fun installGameUi() {
        val frame = FrameLayout(this)
        val surface = SurfaceView(this)
        surface.holder.addCallback(this)
        frame.addView(surface, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        // 外接屏接管时盖住手机上的那块画面（宿主不再往它画，留在那里的是旧的一帧）
        screenBlank = View(this).apply { setBackgroundColor(android.graphics.Color.BLACK); visibility = View.GONE }
        frame.addView(screenBlank, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        // 虚拟手柄（七页签菜单的「操作」页签管它的显隐与透明度）：画面上的触屏按键，☰ 键挂在它上面
        padView = PadView(this, PrefsStore(this), packPath?.let { File(it) }, packTitleId)
        padView.onMenuTapped = { runOnUiThread { if (drawerOpen) drawerOpen = false else openDrawer() } }
        frame.addView(padView, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        // the assistant's layer: a ComposeView over the game's surface (the badge and the drawers; the game
        // keeps running under it — the assistant watches a running game, so nothing here holds the clock)
        val compose = ComposeView(this)
        compose.setViewTreeLifecycleOwner(this)
        compose.setViewTreeViewModelStoreOwner(this)
        compose.setViewTreeSavedStateRegistryOwner(this)
        compose.setContent { NxTheme { ProvideAppLocale(locale) { DrawerRoot() } } }
        frame.addView(compose, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        setContentView(frame)
        immersive()
        gameUiReady = true
    }

    // ---- 外接屏：游戏到大屏上，手机当手柄 ----

    private var externalDisplay: ExternalDisplay? = null
    private var externalOn by mutableStateOf(false)          // 玩家开了这个模式吗
    private var externalSupported by mutableStateOf(false)   // 这个包的运行库能接第二个窗口吗
    private lateinit var screenBlank: View                  // 外接屏接管时盖住手机上的旧画面

    /**
     * 外接屏：这个游戏的包开了这个模式（包的 env.txt 里 NX2A_EXTERNAL_DISPLAY=1）且运行库有这个能力
     * （frontCaps 探测，旧运行库没有该符号——runCatching 探到 0 就当作不支持）才开。外接屏对象一直建着，
     * 游戏内的即时开关在抽屉的「玩家」页签里（只在运行库支持时出现），点一下就走
     * setExternal；详情页的每游戏开关（启动时读）是另一条活的路。
     * Presentation 属于这个 Activity，页面被系统重建时这里会再走一遍，新实例把外接屏接回来。
     */
    private fun setupExternalDisplay() {
        if (externalDisplay != null || packPath.isNullOrEmpty()) return
        externalSupported = runCatching { Native.frontCaps() }.getOrDefault(0) and Native.FRONT_CAPS_EXTERNAL != 0
        externalDisplay = ExternalDisplay(this, object : ExternalDisplay.Listener {
            override fun surfaceChanged(surface: Surface, width: Int, height: Int) {
                runCatching { Native.externalSurface(surface) }   // 游戏画到那块屏上
                setScreenBlank(true)                            // 手机上的旧画面盖住
            }
            override fun surfaceLost() {
                runCatching { Native.externalSurface(null) }      // 屏没了：游戏回到手机
                setScreenBlank(false)
            }
        })
        // 每游戏单独设：包的 env.txt 里 NX2A_EXTERNAL_DISPLAY=1 才开，行缺失 = 关；
        // 外接屏对象一直建着：抽屉里的开关随时能即时开/关（setExternal），不只靠启动时这一读。
        externalOn = PackEnvStore.externalDisplay(File(packPath!!))
        if (externalOn && externalSupported) startExternal()
    }

    /** 开始找外接屏：找到了就把它的画面交给宿主（游戏就到大屏上去了，手机剩下手柄） */
    private fun startExternal() {
        externalDisplay?.start()
    }

    /** 不找外接屏了：宿主把游戏放回手机自己的画面 */
    private fun stopExternal() {
        externalDisplay?.stop()
    }

    /** 外接屏现在接上了吗（问系统，实时：插上拔下都要看得见） */
    private fun externalScreenAttached(): Boolean = externalDisplay?.available() == true

    /**
     * 外接屏接管了游戏：手机上那块画面是旧的（宿主不再往它画），盖住它——
     * 手机上只剩手柄，玩家不会以为游戏还在手机上。
     */
    private fun setScreenBlank(on: Boolean) {
        if (::screenBlank.isInitialized) screenBlank.visibility = if (on) View.VISIBLE else View.GONE
    }

    /** 抽屉的开关：外接屏模式（即时生效：插上屏就切过去，拔掉就切回来）。开关按游戏记：写进包的 env.txt
     * （NX2A_EXTERNAL_DISPLAY=1），下次启动照旧；全局偏好不再写也不再读。 */
    private fun setExternal(on: Boolean) {
        externalOn = on
        packPath?.let { path ->
            val pack = File(path)
            val (lang, drv) = PackEnvStore.current(pack)
            lifecycleScope.launch(Dispatchers.IO) {
                PackEnvStore.set(pack, lang, drv, PackEnvStore.mtReplay(pack),
                    PackEnvStore.menuButton(pack), PackEnvStore.movieFast(pack), on)
            }
        }
        if (on) startExternal() else stopExternal()
    }

    /**
     * 画面上的层（从下到上）：暂停遮罩、计数器、助手的徽标、七页签抽屉（左缘滑出）、
     * 助手的抽屉（右缘滑出）、布局编辑器、系统输入法、声音输出对话框。
     * 抽屉与助手抽屉各占一边，不抢位置；抽屉开着时助手的徽标藏起来（☰ 键与徽标都在左缘）。
     */
    @Composable
    private fun DrawerRoot() {
        val pads by GamepadScan.devices.collectAsState()
        Box(Modifier.fillMaxSize()) {
            // 暂停遮罩：游戏停了（抽屉里点的「暂停」），画面盖一层半透明黑，点它继续
            if (paused) {
                Box(
                    Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.55f))
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                        ) { paused = false; Native.lifecycle(1) },
                ) {
                    Text(
                        locale.str(R.string.drawer_paused_overlay), color = Color.White,
                        modifier = Modifier.align(Alignment.Center),
                    )
                }
            }
            // 计数器：帧率、温度、那几行数字（抽屉「HUD」页签管它开不开、显哪几行）
            HudOverlay(
                enabled = hudStats,
                deviceLine = hudDevice,
                fields = hudFields,
                fahrenheit = hudFahrenheit,
                engineLabel = { null },
                chargingText = "",
                packPath = packPath,
            )
            // 助手的徽标：左边缘垂直居中的一条小把手，点它就滑出助手抽屉（抽屉仍从右缘滑出）。
            // 玩家可以在设置里收走它（那条把手是画面上的东西，游戏画面该是游戏的）。
            // 抽屉开着时藏起来：☰ 键与徽标都在左缘，叠在一起没法点。
            if (agentBadge && !agentDrawerOpen && !drawerOpen) {
                AgentEdgeBadge(
                    onClick = { openAgentDrawer() },
                    modifier = Modifier.align(Alignment.CenterStart),
                )
            }
            // 七页签抽屉：游戏的暂停菜单（性能 / HUD / 帧生成 / 操作 / 音频 / 玩家 / 金手），从左缘滑出；
            // 游戏照常跑着（抽屉里「暂停」才停）。切换页签是抽屉自己的事，这里只把开关与存取接过去。
            GameDrawer(
                paused = paused,
                open = drawerOpen,
                onOpenChange = { drawerOpen = it },
                settings = if (::fgSettings.isInitialized) fgSettings else null,
                onRatePin = { saveRatePin(it) },
                motion = { motionState() },
                motionHasGyro = hasGyroscope(this@GameActivity),
                onMotion = { on, raw -> saveMotion(on, raw) },
                padShown = { if (::padView.isInitialized) padView.shown else false },
                onPadShown = { if (::padView.isInitialized) padView.shown = it },
                padOpacity = { if (::padView.isInitialized) padView.opacity else 100 },
                onPadOpacity = { if (::padView.isInitialized) padView.opacity = it },
                padStyle = { if (::padView.isInitialized) padView.style else PadStyle.DEFAULT },
                onPadStyle = { if (::padView.isInitialized) padView.style = it },
                hudStats = { hudStats },
                onHudStats = { saveHudStats(it) },
                hudDevice = { hudDevice },
                onHudDevice = { saveHudDevice(it) },
                hudFields = { hudFields },
                onHudFields = { saveHudFields(it) },
                hudFahrenheit = { hudFahrenheit },
                onHudFahrenheit = { saveHudFahrenheit(it) },
                pads = { pads },
                players = { loadPlayers() },
                onPlayers = { savePlayers(it) },
                onLayoutEditor = { openEditor() },
                onResetPadLayout = { resetPadLayout() },
                externalSupported = { externalSupported },
                externalOn = { externalOn },
                externalAvailable = { externalScreenAttached() },
                onExternal = { setExternal(it) },
                cheatsMaster = { cheatsMaster() },
                onCheatsMaster = { setCheatsMaster(it) },
                onCheatToggle = { index, on -> setCheat(index, on) },
                cheatStatus = { cheatStatus },
                onCheatsDownload = { downloadCheats() },
                onPauseGame = { paused = true; Native.lifecycle(0) },
                onResumeGame = { paused = false; Native.lifecycle(1) },
                onExit = { endProcess() },
            )
            // 助手的侧抽屉：从右边滑出来的那张（与首页同一套），开着的时候游戏照常跑着
            // 第一次打开之前不组合它：徽标点开之后它才进组合，然后就一直留着
            LaunchedEffect(agentDrawerOpen) { if (agentDrawerOpen) agentEverOpened = true }
            if (agentEverOpened) {
                AgentDrawerHost(
                    open = agentDrawerOpen,
                    conversation = agentConversation,
                    chips = listOf(
                        R.string.agent_chip_game_crash,
                        R.string.agent_chip_game_fps,
                        R.string.agent_chip_game_build,
                    ),
                    haze = null,   // 游戏画面是 SurfaceView，磨砂糊不到它：走玻璃的兜底底色
                    onCollapse = { closeAgentDrawer() },
                    onExpand = {},
                    onOpenSettings = {},
                    onExportGamespec = { packTitleId?.let { exportGamespec(it) } },
                )
            }
            // 布局编辑器：从抽屉的「操作」页签进来，挪虚拟手柄的按键（游戏暂停着，触摸只归编辑器）
            if (editorOpen) {
                PadEditor(
                    controls = { if (::padView.isInitialized) padView.controls() else emptyList() },
                    onDrag = { i, x, y -> movePadControl(i, x, y) },
                    onDrop = { i, x, y -> dropPadControl(i, x, y) },
                    onSizePreview = { i, size -> previewPadSize(i, size) },
                    onSizeCommit = { i, size -> commitPadSize(i, size) },
                    onSizeCancel = { i -> cancelPadSize(i) },
                    onLongPress = { i -> togglePadControl(i) },
                    onShow = { i -> showPadControl(i) },
                    onDone = { closeEditor() },
                )
            }
            // 系统输入法：宿主请玩家输一段字（联机房间名之类），输完经 JNI 送回宿主
            textReq?.let { req ->
                TextPrompt(
                    title = req.title,
                    initial = req.initial,
                    max = req.max,
                    onOk = { submitText(true, it) },
                    onCancel = { submitText(false, "") },
                )
            }
            // 宿主菜单的「声音输出」叫出来的对话框：列系统给的设备，选了经 JNI 送回宿主（立刻切换）
            if (audioMenuOpen) {
                val devices = remember { audioOutputDevices(this@GameActivity) }
                val current = remember { runCatching { Native.audioGet() }.getOrDefault(0) }
                AlertDialog(
                    onDismissRequest = { audioMenuOpen = false },
                    confirmButton = {},
                    dismissButton = {},
                    title = { Text(stringResource(R.string.drawer_audio_output), style = MaterialTheme.typography.titleMedium) },
                    text = {
                        Column {
                            ListItem(
                                headlineContent = { Text(stringResource(R.string.drawer_audio_follow)) },
                                modifier = Modifier.fillMaxWidth(),
                                trailingContent = { if (current == 0) Text("✓", color = NxPalette.Cream) },
                            )
                            devices.forEach { d ->
                                ListItem(
                                    headlineContent = { Text(d.productName ?: locale.str(audioKindName(d))) },
                                    modifier = Modifier.fillMaxWidth(),
                                    trailingContent = { if (current == d.id) Text("✓", color = NxPalette.Cream) },
                                )
                            }
                        }
                    },
                )
            }
        }
    }

    /** 设备种类的词（上游 AudioChoices 的分法）：扬声器 / 有线 / 蓝牙；外接的给系统给的名字 */
    private fun audioKindName(d: com.nx.android.game.overlay.AudioOutput): Int = when (d.kind) {
        com.nx.android.game.overlay.AudioOutputKind.SPEAKER -> R.string.drawer_audio_speaker
        com.nx.android.game.overlay.AudioOutputKind.WIRED -> R.string.drawer_audio_wired
        com.nx.android.game.overlay.AudioOutputKind.BLUETOOTH -> R.string.drawer_audio_bluetooth
        com.nx.android.game.overlay.AudioOutputKind.EXTERNAL -> R.string.drawer_audio_output
    }

    /** 宿主菜单的「声音输出」：宿主经 JNI 找到游戏页的这个方法（上游前端的约定），App 弹自己的选设备对话框 */
    fun openAudioMenu() {
        runOnUiThread { audioMenuOpen = true }
    }

    /** The default driver: the app's built-in one (the driver it ships), written into the pack when the player
     * never picked a driver for this game. The row is written once — a driver the player picked (the device's own
     * one included) stays what it is. */
    private fun applyDefaultDriver(pack: File) {
        val builtIn = Drivers.list(this).firstOrNull { it.shipped } ?: return
        PackEnvStore.ensureDriverDefault(pack, builtIn.library.absolutePath)
    }

    /**
     * 导出这局的攻关档案：在环境里跑打包器，把 zip 放进下载目录，再把玩家送到提 issue 的页面。
     *
     * 玩家拿去提 issue 用的是这个包（表单里自己附上）。档案本身不动——导出是快照，导出完了还能继续往里记。
     */
    private fun exportGamespec(titleId: String) {
        lifecycleScope.launch {
            val result = exporter.export(this@GameActivity, titleId)
            result.onSuccess { target ->
                toast(locale.str(R.string.agent_gamespec_exported, target.name))
                openGamespecIssue(this@GameActivity)
            }.onFailure {
                toast(locale.str(R.string.agent_gamespec_export_failed, it.message.orEmpty()))
            }
        }
    }

    /** The phone's language changed (configChanges holds it): the app's words are read again */
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        locale.configurationChanged()
    }

    override fun onPause() { super.onPause(); if (gameUiReady) Native.lifecycle(0) }
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) immersive()
        if (gameUiReady) Native.lifecycle(if (hasFocus) 2 else 3)
    }

    override fun onDestroy() {
        // 这一局没了：助手看到的页面状态回到主界面那一页
        pageState.setGame(null)
        ctrlListener?.let { runCatching { inputManager.unregisterInputDeviceListener(it) } }
        ctrlListener = null
        externalDisplay?.stop()   // 外接屏：把它收起来，宿主那边也放回手机
        super.onDestroy()
    }

    // ---- the surface: the window passes over owned, and dropping it destroys the swapchain before it returns ----
    override fun surfaceCreated(h: SurfaceHolder) { Native.setSurface(h.surface); if (::padView.isInitialized) padView.fetchLayout() }
    override fun surfaceChanged(h: SurfaceHolder, format: Int, width: Int, height: Int) { Native.setSurface(h.surface); if (::padView.isInitialized) padView.fetchLayout() }
    override fun surfaceDestroyed(h: SurfaceHolder) = Native.setSurface(null)

    // ---- input: touches go through the pad (its router sorts the controls, the menu tap and the game's touch);
    //      keys go to the core as raw data (it sorts the gamepad, its menu and the game's touch) ----
    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (!gameUiReady) return true   // Loading 期：还没有手柄，触摸就地吃掉
        if (editorOpen) return true   // 编辑器开着：触摸归编辑器
        padView.onTouch(e)
        return true
    }

    override fun onGenericMotionEvent(e: MotionEvent): Boolean {
        if (!gameUiReady) return super.onGenericMotionEvent(e)   // Loading 期：宿主还没载入，别碰它
        noteController(e.source, e.deviceId)   // 手柄动了：它算「在用」（玩家 1 被占时虚拟手柄让位）
        Native.motion(e.source, e.deviceId, e.action, IntArray(0), FloatArray(0), FloatArray(0), PadAxes.read(e))
        return true
    }

    /**
     * everything is forwarded to the core as raw data (it sorts the gamepad, its menu and the game's touch)
     * — except the volume keys, which belong to Android. Back is the host menu's key: this page never
     * swallows it and never exits the game on it — it goes to the host, and the host answers with
     * DM_NOTICE_MENU, which [onHostNotice] turns into the drawer opening or closing (the drawer is App-side,
     * the host cannot open it). The one place Back stops here is the layout editor (the host cannot see it).
     * The assistant's drawer takes Back and the typing keys while it is open.
     */
    @SuppressLint("RestrictedApi")
    override fun dispatchKeyEvent(e: KeyEvent): Boolean {
        if (!gameUiReady) {   // Loading 期：Back 接管（不可返回），其余按键也没有去处（宿主还没载入）
            return forwardsKeyToGame(e.keyCode)
        }
        if (!forwardsKeyToGame(e.keyCode)) return false   // 音量键：系统的事，游戏与宿主都不沾
        // 助手抽屉开着的时候，键是输入框的事：中文输入法的删除键走的是按键事件这条路，
        // 被这里转走就删不掉了（英文输入法走 deleteSurroundingText，所以它没事）。
        // 键也不进游戏——玩家在打字，不是在玩。
        if (agentDrawerOpen) {
            if (e.keyCode == KeyEvent.KEYCODE_BACK && e.action == KeyEvent.ACTION_DOWN) {
                closeAgentDrawer()
            }
            return super.dispatchKeyEvent(e)   // 交给焦点所在的输入框
        }
        // 游戏的文本输入框开着的时候，编辑键（删除、光标）也归输入框——
        // 中文输入法的删除键走按键事件这条路，转给宿主就删不掉了。
        // Back 照旧给宿主：那个提示框是它提的，它自己管。
        if (textReq != null && e.keyCode != KeyEvent.KEYCODE_BACK) {
            return super.dispatchKeyEvent(e)
        }
        // 布局编辑器开着的时候：Back 是收工（改动早就存好了）——宿主看不见编辑器，这里是唯一 Back 停下的地方
        if (editorOpen && e.keyCode == KeyEvent.KEYCODE_BACK && e.action == KeyEvent.ACTION_DOWN) {
            closeEditor()
            return true
        }
        if (e.keyCode == KeyEvent.KEYCODE_BACK) {
            // Back 放行给宿主：宿主自己的面板先退（文本输入/存档选择），没有面板就发 DM_NOTICE_MENU
            // 回来，onHostNotice 再开关抽屉。App 这里不吞 Back、不退游戏。
            if (e.action == KeyEvent.ACTION_DOWN || e.action == KeyEvent.ACTION_UP) {
                Native.key(e.deviceId, e.source, e.keyCode, e.action, e.metaState, e.repeatCount)
            }
            return true
        }
        if (e.action == KeyEvent.ACTION_DOWN || e.action == KeyEvent.ACTION_UP) {
            noteController(e.source, e.deviceId)   // 手柄按了键：它算「在用」（玩家 1 被占时虚拟手柄让位）
            // 宿主带扫描码（新的运行时）就用带扫描码的那个入口；老运行时只有旧的那个。
            // 扫描码是位置（出厂字典按它判），丢了它整套面键就会按 Android 的名字走 —— 所以
            // 这里以「真的发不出去」为准，不靠上面那个标志：标志掉了也照样先试带扫描码的那个。
            if (scanSupported) {
                try {
                    Native.keyScan(e.deviceId, e.source, e.keyCode, e.scanCode, e.action, e.metaState, e.repeatCount)
                } catch (t: Throwable) {
                    scanSupported = false   // 老运行时：没有那个入口
                    Native.key(e.deviceId, e.source, e.keyCode, e.action, e.metaState, e.repeatCount)
                }
            } else {
                Native.key(e.deviceId, e.source, e.keyCode, e.action, e.metaState, e.repeatCount)
            }
        }
        return true
    }

    // ---- lifecycle: the same dance as the NativeActivity's callbacks ----
    override fun onResume() {
        super.onResume()
        // 助手看得见的页面状态：游戏页在前台时它说了算（这一局是哪一局、跑的是什么参数）
        pageState.setGame(gamePageState())
        if (!gameUiReady) return   // Loading 期：宿主还没就位
        Native.lifecycle(1)
        pushGameMode()
        if (::padView.isInitialized) padView.fetchLayout()
        // 玩家可能刚在首页改过手柄的指派：重读一遍，再推给宿主
        pushPadMapping()
    }

    /**
     * Android 的游戏模式：系统给的档位（性能 / 标准）推给宿主，宿主据此换节奏策略
     * （性能档里游戏自己的周期说话）。每次 resume 都问一遍 —— 玩家在游戏页时可以在系统里改模式
     * （上游的 #294：游戏在后台时模式可能变）。
     */
    private fun pushGameMode() {
        val mode = GameMode.forward(systemGameMode(), packGraphics())
        runCatching { Native.perfGameMode(mode) }
    }

    /** 系统现在给的档位（2 = 性能，1 = 标准，-1 = 不支持；没有那个服务就是 0） */
    private fun systemGameMode(): Int {
        if (Build.VERSION.SDK_INT < 31) return 0   // GameManager is Android 12 and later
        val gm = getSystemService(GameManager::class.java) ?: return 0
        return runCatching { gm.gameMode }.getOrDefault(0)
    }

    /** 这个游戏的图形接口（包的清单里的 graphics）：宿主自己画的那些才归宿主的节奏策略管 */
    private fun packGraphics(): String {
        val pack = packPath ?: return ""
        return runCatching {
            LibraryFileScanner.portFromPack(File(pack))?.graphics ?: ""
        }.getOrDefault("")
    }

    /** 助手的抽屉打开：游戏照常跑着——助手要看着它抓帧、翻日志，停了就什么都看不到 */
    private fun openAgentDrawer() {
        agentDrawerOpen = true
        drawerOpen = false        // 设置抽屉让位：两个抽屉不叠在一起
    }

    /** 助手抽屉收起：游戏本来就在跑，这里只是把抽屉收走 */
    private fun closeAgentDrawer() {
        agentDrawerOpen = false
    }

    /**
     * 这一页没了，进程也走：宿主在一个进程里只能跑一次（见类注释）。
     * 游戏没起来也一样要把进程带走——只结束页面不结束进程，会留下一个「有进程没游戏」的幽灵，
     * 库页会以为游戏还在跑（点「运行」就会去回到一个已经不在的页面）。
     */
    private fun endProcess() {
        finish()
        Handler(Looper.getMainLooper()).postDelayed({ Process.killProcess(Process.myPid()) }, 300)
    }

    /**
     * 宿主菜单的「退出游戏」（libdmhost 从 :play 的输入线程经 JNI 调来）：主动结束这一局，
     * 与本页自己的按钮同一条路——finish，随后进程带走（一个进程一个游戏）。
     */
    fun exitGame() = endProcess()

    // ---- 七页签抽屉的接线（玩家前端）：抽屉文件是 A 路的，这里只把开关与存取接过去 ----

    /** 抽屉打开：这时宿主该知道自己的 build 编号了（金手指页要拿它去库里挑文件） */
    private fun openDrawer() {
        // 两个抽屉不叠在一起：助手抽屉让位（游戏继续跑）
        if (agentDrawerOpen) closeAgentDrawer()
        AppLog.line("cheats: the drawer opened")
        drawerOpen = true
        refreshCheatStatus()
    }

    /**
     * 宿主的上行通知（front_player.c 的 dm_app_notice）：宿主不知道抽屉，它只说发生了什么。
     * 1 = 玩家点了 ☰（轻点不是拖动）→ 抽屉开关；2 = 宿主打开了自己的面板（文本输入/布局编辑器/存档选择）
     * → 抽屉收起，面板画在游戏画面上，不被抽屉盖住；3 = 游戏要文字 → App 用系统输入法问玩家。
     * 通知可能来自宿主的任何线程（触摸那条在主线程，文本输入那条在游戏的线程上），状态只在主线程上改。
     * 方法名与签名是约定的（public fun onHostNotice(what: Int)）：宿主经 JNI 找它，找不着通知就丢了。
     */
    fun onHostNotice(what: Int) {
        runOnUiThread {
            when (what) {
                1 -> if (drawerOpen) drawerOpen = false else openDrawer()
                2 -> drawerOpen = false
                3 -> textReq = readTextRequest()
            }
        }
    }

    /** 游戏要问的内容（宿主那边挂着，等着 App 的回答）：JSON 里 title/text/max 三个键 */
    private fun readTextRequest(): TextReq? = runCatching {
        val o = JSONObject(Native.textRequest())
        TextReq(o.optString("title"), o.optString("text"), o.optInt("max", 0))
    }.getOrNull()

    /** 玩家的回答：文字交回宿主，游戏的线程继续 */
    private fun submitText(ok: Boolean, text: String) {
        textReq = null
        runCatching { Native.textResult(ok, text) }
    }

    // ---- 布局编辑器（App 自己的面板）：游戏等着，触摸归编辑器 ----

    private fun openEditor() {
        drawerOpen = false
        editorOpen = true
        padView.openEditor()
        runCatching { Native.hold(true) }   // 游戏先等着（时钟不走，声音静下来）
    }

    /** 关闭编辑器：改动已经存好了（拖动松手就存，大小对话框确定才存），这里只是收尾 */
    private fun closeEditor() {
        editorOpen = false
        padView.closeEditor()
        runCatching { Native.hold(false) }
    }

    /** 恢复默认布局：控件回到布局自己放的地方与大小（存进数据包的 settings.txt） */
    private fun resetPadLayout() {
        padView.resetControls()
    }

    /** 编辑器里拖一个控件：下标、新的中心（窗口高度为单位） */
    private fun movePadControl(i: Int, x: Float, y: Float) { if (::padView.isInitialized) padView.moveControl(i, x, y) }

    /** 编辑器里松手：存盘 */
    private fun dropPadControl(i: Int, x: Float, y: Float) { if (::padView.isInitialized) padView.dropControl(i, x, y) }

    /** 大小对话框：拖着滑杆时的预览 */
    private fun previewPadSize(i: Int, size: Float) { if (::padView.isInitialized) padView.previewSize(i, size) }

    /** 大小对话框：确定，存盘 */
    private fun commitPadSize(i: Int, size: Float) { if (::padView.isInitialized) padView.commitSize(i, size) }

    /** 大小对话框：取消，恢复 */
    private fun cancelPadSize(i: Int) { if (::padView.isInitialized) padView.cancelPreview(i) }

    /** 长按一个控件：把它藏起来 */
    private fun togglePadControl(i: Int) { if (::padView.isInitialized) padView.hideControl(i) }

    /** 点一下半透明的幽灵：把它找回来 */
    private fun showPadControl(i: Int) { if (::padView.isInitialized) padView.showControl(i) }

    // ---- 性能 HUD 的开关与字段（App 的偏好，唯一真值）----

    /** 计数器的四行偏好（启动时从 App 的偏好里读回来；没有就按默认：只开字段 FPS+温度） */
    private fun loadHudPrefs() {
        hudStats = prefs.bool(PrefsStore.HUD_STATS, false)
        hudDevice = prefs.bool(PrefsStore.HUD_DEVICE, false)
        hudFields = HudField.of(prefs.str(PrefsStore.HUD_FIELDS, "").split(",").filter { it.isNotBlank() })
            .ifEmpty { HudField.DEFAULT }
        hudFahrenheit = prefs.bool(PrefsStore.HUD_TEMP_F, false)
    }

    private fun saveHudStats(on: Boolean) { hudStats = on; prefs.put(PrefsStore.HUD_STATS, on) }
    private fun saveHudDevice(on: Boolean) { hudDevice = on; prefs.put(PrefsStore.HUD_DEVICE, on) }
    private fun saveHudFields(fields: Set<HudField>) {
        hudFields = fields
        prefs.put(PrefsStore.HUD_FIELDS, HudField.keys(fields))
    }
    private fun saveHudFahrenheit(on: Boolean) { hudFahrenheit = on; prefs.put(PrefsStore.HUD_TEMP_F, on) }

    /**
     * 帧率档位：App 的偏好是唯一真值（按游戏记着），宿主那边只是运行时的副本——
     * 钉住一档（60/40/30）或放它自由自适应（0），即时生效（perf_android.c 的 fps_pin 每 30 帧重读一次）。
     */
    private fun saveRatePin(pin: RatePin) {
        rateSettings.save(pin)
        runCatching { Native.perfPinSet(pin.fps) }
    }

    /** 宿主现在的体感开关（位 1 = 体感开着，位 2 = 保留甩动方向）：宿主是唯一真源 */
    private fun motionState(): Int =
        runCatching { Native.motionGet() }.getOrDefault(0)

    /** 抽屉的操作页：体感瞄准的两个开关（即时下发，顺手记下，下一次启动还是这个） */
    private fun saveMotion(on: Boolean, raw: Boolean) {
        motionSettings.save(MotionKnobs(on, raw))
        runCatching { Native.motionSet(on, raw) }
    }

    // ---- 金手指（CheatRepo 是 A 路的文件；总开关的存取本来在 CheatSettings.kt 里，那文件不在本次三路内，
    //      这里按它原来的方案内联：偏好键 "cheats.<title ID 小写>.on"，启动行 DM_CHEATS=<目录>）----

    /**
     * 金手指的目录（App 自己的 cheats/，下载来的文件在那里）：目录不在（还没下载过）就是没有，
     * 宿主什么也不加载。
     */
    private fun cheatsDir(): String? {
        val tid = packTitleId ?: return null
        val dir = CheatRepo.dir(filesDir, tid)
        return if (dir.isDirectory) dir.absolutePath else null
    }

    /** 金手指的总开关：默认关（玩家自己打开才生效），按游戏记着（下次启动照旧） */
    private fun cheatsMaster(): Boolean {
        val tid = packTitleId ?: return false
        return prefs.bool("cheats.${tid.lowercase()}.on")
    }

    /**
     * 金手指的总开关：开着就让宿主加载这个 build 的金手指文件（运行时就能开关每一条），
     * 关着就让宿主什么都不加载、不执行。
     */
    private fun setCheatsMaster(on: Boolean) {
        val tid = packTitleId ?: return
        prefs.put("cheats.${tid.lowercase()}.on", on)
        val dir = cheatsDir()
        if (on && dir != null) runCatching { Native.cheatsOpen(dir) } else runCatching { Native.cheatsClose() }
    }

    /** 开关一条金手指：宿主那边改状态并记下来（它自己知道这个 build 的编号与条目名） */
    private fun setCheat(index: Int, on: Boolean) {
        AppLog.line("cheats: cheat $index -> ${if (on) "on" else "off"}")
        runCatching { Native.cheatsSet(index, on) }
    }

    /**
     * 这个游戏的金手指文件在不在手机上（下载过没有）：宿主那边按 build 编号找文件，
     * 所以这里也按它的编号找。
     */
    private fun cheatFile(): File? {
        val tid = packTitleId ?: return null
        val build = cheatBuild() ?: return null
        return CheatRepo.file(CheatRepo.dir(filesDir, tid), build)
    }

    /**
     * 这个 build 的编号（金手指文件按它命名）：宿主知道自己这个 build（它加载完模块就有了），
     * 宿主还没加载完时先看数据包里的重写器表（同一份 BUILD_ID，不用等）。
     */
    private fun cheatBuild(): String? {
        val fromHost = runCatching { Native.cheatsBuild() }.getOrNull()?.takeIf { it.length >= 16 }
        return fromHost ?: packBuildId()
    }

    /**
     * 数据包里重写器记的 main 的 build ID（fixups 表的头一行，和宿主读到的是同一个值）：
     * 宿主还没加载完模块时，App 靠它知道这个游戏的版本。
     */
    private fun packBuildId(): String? {
        val pack = packPath ?: return null
        return CheatRepo.buildIdOf(File(pack))
    }

    /**
     * 清掉这个 build 的单条金手指开关（它们记在下载来的文件旁边，宿主启动时读）：
     * 单条开关不跨游戏次数——每次进游戏都从关开始。
     *
     * 在准备阶段做（宿主还没起，那时的编号从数据包的表里读）。
     */
    private fun clearCheatToggles() {
        val tid = packTitleId ?: return
        val build = packBuildId() ?: return
        val dir = CheatRepo.dir(filesDir, tid)
        if (!dir.isDirectory) return
        if (CheatRepo.clearToggles(dir, build)) {
            AppLog.line("cheats: this session starts with all cheats off ($build)")
        }
    }

    /**
     * 宿主在自己的线程里加载模块：它过一会儿才知道自己这个 build 的编号（金手指文件按它命名）。
     * 数据包里的表已经能回答了（不必等），这一轮只是等宿主自己知道，好让两边的值对齐。
     */
    private fun awaitCheatBuild() {
        lifecycleScope.launch {
            for (i in 0 until 60) {
                refreshCheatStatus()
                if (runCatching { Native.cheatsBuild() }.getOrNull()?.length?.let { it >= 16 } == true) return@launch
                // 老宿主没有金手指这个入口（调用即抛）：不用再等了
                if (runCatching { Native.cheatsList() }.isFailure) return@launch
                delay(500)
            }
        }
    }

    /** 金手指的状态（抽屉「金手」页签显示）：文件在不在、谁贡献的、能不能下载 */
    private fun refreshCheatStatus() {
        var downloaded = false
        var credit = ""
        val file = cheatFile()
        if (file != null) {
            downloaded = file.isFile
            val note = CheatRepo.creditFile(file.parentFile, file.name.removeSuffix(".txt"))
            if (note.isFile) credit = runCatching { note.readText() }.getOrDefault("").trim()
        }
        // 能不能下载：得有这个游戏的 title ID（库的地址用它）与它这个 build 的编号（挑哪一节用它）
        val canDownload = packTitleId != null && cheatBuild() != null
        cheatStatus = cheatStatus.copy(downloaded = downloaded, credit = credit, canDownload = canDownload)
    }

    /**
     * 从社区库下载这个 build 的金手指（要联网）：文件下到 App 自己的目录里，
     * 下好了让宿主把新文件加载起来（总开关开着才跑）。
     */
    private fun downloadCheats() {
        val tid = packTitleId ?: return
        val build = cheatBuild()
        if (build == null) { cheatStatus = cheatStatus.copy(download = CheatDownload.NO_BUILD); return }
        if (cheatStatus.download == CheatDownload.DOWNLOADING) return
        cheatStatus = cheatStatus.copy(download = CheatDownload.DOWNLOADING)
        AppLog.line("cheats: fetching the library's file of $build for $tid")
        lifecycleScope.launch {
            val dir = CheatRepo.dir(filesDir, tid)
            val result = withContext(Dispatchers.IO) { CheatRepo.download(tid, build, dir) }
            result.fold(
                onSuccess = {
                    val credit = runCatching { CheatRepo.creditFile(dir, build).readText() }.getOrDefault("")
                    AppLog.line("cheats: $build downloaded (${it.length()} bytes) from $credit")
                },
                onFailure = { AppLog.line("[RED] cheats: the download failed: ${it.message}") },
            )
            if (result.isSuccess && cheatsMaster()) {
                runCatching { Native.cheatsOpen(dir.absolutePath) }
            }
            refreshCheatStatus()
            val state = if (result.isSuccess) CheatDownload.DONE
            else when (result.exceptionOrNull()) {
                is CheatRepo.NoSuchBuild -> CheatDownload.NO_BUILD
                is CheatRepo.NothingUsable -> CheatDownload.NO_USABLE
                else -> CheatDownload.FAILED
            }
            cheatStatus = cheatStatus.copy(download = state)
        }
    }

    /**
     * 启动时给宿主的那一行：金手指的目录（App 自己的 cheats/，下载来的文件在那里），总开关开着才有这一行。
     * 目录为空（还没下载过）时没有这一行，宿主什么也不加载。
     */
    private fun cheatEnvLine(titleId: String?): String? {
        if (titleId == null || !cheatsMaster()) return null
        val dir = cheatsDir() ?: return null
        return "DM_CHEATS=$dir"
    }

    // ---- 谁玩谁（PadPlayers.kt 不在本次三路内，这里按它原来的方案内联：文件 files/players/<title ID 小写>.json，
    //      老的 SharedPreferences 份照读照写；手柄中心回来后这里换成 PadPlayers，调用处不用改）----

    /** 读这个游戏的指派（文件没有就读老的那份，读出来搬进文件；都没有就是全空：玩家 1 自动） */
    private fun loadPlayers(): PadAssignment {
        val tid = packTitleId ?: return PadAssignment()
        readPlayersFile(tid)?.let { return it }
        // 老的一份（在 SharedPreferences 里）：读出来搬进文件
        legacyPlayers(tid)?.let { legacy ->
            savePlayers(legacy)
            return legacy
        }
        return PadAssignment()
    }

    /** 写下这个游戏的指派（文件与老的那份都写） */
    private fun savePlayers(a: PadAssignment) {
        val tid = packTitleId ?: return
        writePlayersFile(tid, a)
        // 老的那份也跟着写（降级回去时它还在）
        val legacy = getSharedPreferences(PrefsStore.NAME, MODE_PRIVATE)
        for (i in 1..4) legacy.edit().putString("players.${tid.lowercase()}.$i", a.padOf(i - 1)).apply()
    }

    /** 指派的那个文件本身：{"schemaVersion":1,"players":{"1":"<指纹>","2":"","3":"","4":""}}，读不出来就是没有指派 */
    private fun playersFile(tid: String): File =
        File(File(filesDir, "players"), "${tid.lowercase()}.json")

    private fun readPlayersFile(tid: String): PadAssignment? = runCatching {
        val slots = JSONObject(playersFile(tid).readText()).optJSONObject("players") ?: return@runCatching null
        PadAssignment(
            p1 = slots.optString("1", ""),
            p2 = slots.optString("2", ""),
            p3 = slots.optString("3", ""),
            p4 = slots.optString("4", ""),
        )
    }.getOrNull()

    /** 写下这个游戏的指派（先写临时文件再改名，免得写到一半进程没了） */
    private fun writePlayersFile(tid: String, a: PadAssignment) {
        val slots = JSONObject()
        slots.put("1", a.p1); slots.put("2", a.p2); slots.put("3", a.p3); slots.put("4", a.p4)
        val json = JSONObject()
        json.put("schemaVersion", 1)
        json.put("players", slots)
        runCatching {
            val file = playersFile(tid)
            file.parentFile?.mkdirs()
            val tmp = File(file.parentFile, file.name + ".new")
            tmp.writeText(json.toString())
            if (!tmp.renameTo(file)) { file.writeText(json.toString()); tmp.delete() }
        }
    }

    /** 老的那一份（SharedPreferences）：只在文件还没有的时候用 */
    private fun legacyPlayers(tid: String): PadAssignment? {
        val prefs = getSharedPreferences(PrefsStore.NAME, MODE_PRIVATE)
        val base = "players.${tid.lowercase()}"
        val values = (1..4).map { prefs.getString("$base.$it", "") ?: "" }
        if (values.all { it.isEmpty() }) return null
        return PadAssignment(values[0], values[1], values[2], values[3])
    }

    // ---- 手柄（插拔监听与映射表；手柄中心的档案/校准不在本次三路内，映射表先取默认值）----

    private fun watchControllers() {
        val l = object : InputManager.InputDeviceListener {
            override fun onInputDeviceAdded(id: Int) { pushControllers(); pushPadMapping() }   // 接上了不算在用：它得先发输入
            override fun onInputDeviceRemoved(id: Int) { if (ctrlDevices.remove(id)) pushControllers(); pushPadMapping() }
            override fun onInputDeviceChanged(id: Int) { pushControllers() }
        }
        ctrlListener = l
        runCatching { inputManager.registerInputDeviceListener(l, Handler(Looper.getMainLooper())) }
    }

    private fun pushControllers() {
        val n = ctrlDevices.size
        if (n == ctrlCount) return
        ctrlCount = n
        runCatching { Native.padDevices(n) }   // 宿主还没载入时跳过
        updatePadVisibility()
    }

    /** 一只手柄发了输入：记下来（在用的才算），数变了就推给宿主 */
    private fun noteController(source: Int, deviceId: Int) {
        if ((source and (InputDevice.SOURCE_GAMEPAD or InputDevice.SOURCE_JOYSTICK)) == 0) return
        if (!isGamepad(deviceId)) return
        if (ctrlDevices.add(deviceId)) pushControllers()
    }

    /**
     * 虚拟手柄让不让位：玩家 1 被物理手柄占了才让。
     *
     * 玩家 1 永远是手机（抽屉的「谁玩谁」那一页这么写），虚拟按键是玩家 1 的手柄；物理手柄
     * 指派给玩家 2 之后它就空出来了，两个人一起玩（双人成行那样）才凑得齐。在用的手柄按
     * PadAssignment.playerOf 查：自动模式下没被指派走的手柄都算玩家 1。
     */
    private fun updatePadVisibility() {
        if (!::padView.isInitialized) return
        val assignment = loadPlayers()
        val infos = GamepadScan.devices.value
        val inUse = ctrlDevices.mapNotNull { id -> infos.firstOrNull { it.id == id }?.profileKey }
        padView.setPlayer1Taken(assignment.player1Taken(inUse))
    }

    /**
     * 每只手柄的档案推给宿主（映射表，行式文本，宿主那边读它）。
     * 最小版：手柄中心（档案/校准/印字）不在本次三路内，这里的表只带玩家指派与设备的固有属性
     * （zTrig/rxStick），其余取默认值（死区 0.12、扳机 0.5、没有印字）。手柄中心回来后这里换成它的表。
     * 格式与上游的 PadSpec.build 一致（v1 头行，每只手柄一行），宿主按那个格式读。
     */
    private fun pushPadMapping(): Boolean {
        val devices = GamepadScan.devices.value
        val assignment = loadPlayers()
        val out = StringBuilder("v1\n")
        for (info in devices) {
            out.append("dev ").append(info.id)
                .append(" labels=0 coded=0")
                .append(" player=").append(assignment.playerOf(info.profileKey))
                .append(" dz=0.12 tr=0.5")
            if (info.roles.zTrig) out.append(" ztrig=1")
            if (info.roles.rxStick) out.append(" rxstick=1")
            out.append('\n')
        }
        return runCatching { Native.padMapping(out.toString()) }.isSuccess
    }

    // ---- 旧前端的设置迁移（第一次用新前端启动）：包里的 settings.txt → App 的偏好 ----

    /**
     * 旧前端（C 菜单）留下的 settings.txt：第一次用新前端启动，把里面的值搬进 App 的偏好。
     * 只搬一次（偏好里的 "menu7.migrated.<title ID 小写>" 记着）；搬之前先备份 settings.txt。
     * 搬得动的只有有偏好存处的三样（帧率档位、体感、帧生成）；帧率目标与 GPU 提频没有偏好存处，
     * 启动时每次都从 settings.txt 现读（startGame 的 env），不搬；透明度与覆盖层是 PadView 自己读的，
     * 也不搬；其余的行（rumble/sr/stretch/sharpness/docked 与 C 菜单自己的显示项）仍由 front_player.c
     * 的 settings_load 读，或随 C 菜单退役，不搬。
     */
    private fun migrateLegacySettings(pack: File) {
        val tid = packTitleId ?: return
        val doneKey = "menu7.migrated.${tid.lowercase()}"
        if (prefs.bool(doneKey)) return
        val settings = File(pack, "settings.txt")
        if (settings.isFile) {
            // 备份：只备一次，不覆盖已有的备份（玩家手改过备份就别动它）
            val backup = File(pack, "settings.txt.bak-menu7")
            if (!backup.exists()) runCatching { settings.copyTo(backup) }
            // 帧率档位（0/30/40/60）：只在玩家从没在 App 里选过时搬（App 里的选择赢）
            val fpsPin = readSettingsInt(settings, "fps_pin", -1)
            if (fpsPin >= 0 && rateSettings.load() == null && RatePin.valid(fpsPin)) {
                rateSettings.save(RatePin(fpsPin))
            }
            // 体感（开/关；settings.txt 里从来没有「保留甩动方向」那一位，搬过来就是关）
            val motion = readSettingsInt(settings, "motion", -1)
            if (motion >= 0) {
                motionSettings.save(MotionKnobs(motion != 0, false))
            }
            // 帧生成（开/关、目标帧率）：倍数与平滑度 settings.txt 里从来没有，留着现在的默认值
            // （目标 90 是 C 菜单的老值，App 里没有这一档，搬过来就是 0 = 跟随游戏）
            val framegen = readSettingsInt(settings, "framegen", -1)
            val framegenTarget = readSettingsInt(settings, "framegen_target", -1)
            if (framegen >= 0 || framegenTarget >= 0) {
                val current = fgSettings.load()
                val target = if (framegenTarget > 0 && framegenTarget != 90) framegenTarget else 0
                fgSettings.save(FrameGenKnobs(
                    on = if (framegen >= 0) framegen != 0 else current.on,
                    mult = current.mult,
                    target = target,
                    flow = current.flow,
                ))
            }
        }
        prefs.put(doneKey, true)
    }

    /** settings.txt 里的一行 key=value（整型；没有或不是数就是 def） */
    private fun readSettingsInt(settings: File, key: String, def: Int): Int {
        if (!settings.isFile) return def
        return runCatching {
            settings.readLines().firstNotNullOfOrNull { line ->
                val row = line.trim()
                if (row.startsWith("$key=")) row.substringAfter('=').trim().toIntOrNull() else null
            } ?: def
        }.getOrDefault(def)
    }
}
