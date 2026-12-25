package com.nx.android.data

import com.nx.android.domain.PortablePack
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

/**
 * 构建配置（configs/ 下的一个文件夹）在 App 侧的读法：列出、读包记录、漂移检查、删除。
 * 全是纯文件读取（清单是 JSON，摘要就是 sha256），不起 guest 进程——构建页与重建弹窗都要随点随开。
 *
 * 文件夹形态（见 device-build-configs）：configs/<title ID>--<标签>/，里面 manifest.json
 * （标题、描述、逐文件 sha256、overlay 路径的基线摘要）、profile/、overlay/。
 */
object Configs {

    /** 配置档案的发布站（游戏列表、单配置下载）；构建页与管理页都链到它 */
    const val PACKAGES_URL = "https://zfitness.github.io/nx2a-config-packages/"

    /** 发布站给 SPA 与社区页共用的索引（一个 title ID 一条，含下载直连） */
    const val PACKAGES_INDEX_URL = "${PACKAGES_URL}games.json"

    /** 配置仓库（玩家提交自己修好的构建包的地方） */
    const val PACKAGES_REPO_URL = "https://github.com/zFitness/nx2a-config-packages"

    /** 全局配置的文件夹名：configs/ 下死绑这一个名字，所有游戏共用；它没有 <tid>-- 前缀 */
    const val EDGE = "edge"

    /** 一个构建配置：文件夹名是身份，标题与描述是给人看的 */
    data class Entry(
        val name: String,        // 文件夹名（<tid>--<标签>）
        val title: String,       // 清单的标题（导入的默认是导入时间）
        val description: String, // 清单的描述（可为空）
        val digest: String,      // 内容指纹（逐文件摘要算出）
        val porter: Boolean,     // 改了移植器本身（overlay 里有 porter/ 文件）：构建会跑配置里的 porter
        val base: String,        // 适配的 app 版本（清单的 base_code_version，如 0.4.1@99c66f25；"" = 没标）
        val game: String,        // 清单的 game（title ID）
        val gameName: String,    // 游戏名（name_zh 优先，其次 name_en；老清单没有就是 ""）
    )

    /** 数据包的 built_from：这包是从哪份配置（或 main）构建的 */
    data class BuiltFrom(val kind: String, val folder: String, val title: String)

    private const val MANIFEST = "manifest.json"
    private val SCHEMAS = setOf("nx2a.config.v1", "nx2a.config.v2")

    /** 某个游戏的全部配置，新的在前（文件夹名以时间戳结尾，倒序即最新） */
    fun list(configsDir: File, titleId: String): List<Entry> {
        val prefix = "$titleId--"
        return (configsDir.listFiles() ?: emptyArray())
            .filter { it.isDirectory && it.name.startsWith(prefix) }
            .sortedByDescending { it.name }
            .mapNotNull { entry(it) }
    }

    /** 全部游戏的全部配置（设置的管理页用）：按游戏名、再按新的在前 */
    fun listAll(configsDir: File): List<Entry> =
        (configsDir.listFiles() ?: emptyArray())
            .filter { it.isDirectory && it.name.contains("--") }
            .mapNotNull { entry(it) }
            .sortedWith(compareBy<Entry> { it.gameName.ifEmpty { it.game } }.thenByDescending { it.name })

    /**
     * 全局配置（configs/edge）：存在且清单合法时返回它的条目，否则 null（没有文件夹、清单坏了、
     * schema 不认识都算没有）。它不进 list/listAll 的任何一组，选择弹窗与管理页单独把它列出来；
     * 条目名字段是清单自己的（game/gameName 多半为空），「全局」徽标由界面层给。
     */
    fun edgeConfig(configsDir: File): Entry? = entry(File(configsDir, EDGE))

    /** seedEdge 的结果：调用方据其记账或忽略（不可删除的 edge 不需要 prefs 记账） */
    sealed interface SeedOutcome {
        /** 什么都没写：包里没有 edge 配置、包内清单坏了（不把坏配置拷出去）、或落盘失败 */
        data object None : SeedOutcome

        /** 设备上已是这一版：没动（一次清单读的廉价路径） */
        data object Kept : SeedOutcome

        /** 新的一份已落盘（首 seed 或覆盖旧版）：digest 是落盘清单的指纹 */
        data class Seeded(val digest: String) : SeedOutcome
    }

    /**
     * 首启/升级 seed：APK 自带的 edge 配置（assets 里的 configs/edge）落到设备。edge 是发版物，归发版管、
     * 不可删除：包内清单的指纹（[Entry.digest]，逐文件摘要）与设备上那份不同就整份覆盖，升级无需询问；
     * 相同则不动。设备上的清单坏了视作没有（半成品清掉重 seed）；包内清单读不出来时不 seed（不把坏配置
     * 拷出去）。静默、幂等。
     *
     * @param assetFiles assets configs/edge 下的全部文件（相对路径，含 manifest.json）
     * @param read 按相对路径读资产内容；读不到返回 null
     */
    fun seedEdge(configsDir: File, assetFiles: List<String>, read: (String) -> ByteArray?): SeedOutcome {
        val manifest = assetFiles.firstOrNull { it == MANIFEST }?.let(read) ?: return SeedOutcome.None
        val man = runCatching { JSONObject(String(manifest, Charsets.UTF_8)) }.getOrNull() ?: return SeedOutcome.None
        if (man.optString("schema") !in SCHEMAS) return SeedOutcome.None
        val shipped = digestOf(man)
        // 同版跳过：设备上有效配置就是这一版
        if (edgeConfig(configsDir)?.digest == shipped) return SeedOutcome.Kept
        val target = File(configsDir, EDGE)
        // 走到这说明要落新的一份：旧版本、坏清单留下的半成品都整份清掉再拷
        if (target.exists() && !target.deleteRecursively()) return SeedOutcome.None
        for (rel in assetFiles) {
            if (rel.isEmpty() || rel.startsWith('/') || rel.split('/').any { it == ".." }) continue
            val bytes = read(rel) ?: continue
            val f = File(target, rel)
            f.parentFile?.mkdirs()
            f.writeBytes(bytes)
        }
        if (edgeConfig(configsDir) == null) return SeedOutcome.None
        return SeedOutcome.Seeded(shipped)
    }

    private fun entry(folder: File): Entry? {
        val man = readManifest(folder) ?: return null
        val files = man.optJSONObject("files")
        return Entry(
            name = folder.name,
            title = man.optString("title", folder.name),
            description = man.optString("description", ""),
            digest = digestOf(man),
            porter = files?.keys()?.asSequence()?.any { it.startsWith("overlay/porter/") } == true,
            base = man.optString("base_code_version", ""),
            game = man.optString("game", ""),
            gameName = man.optString("name_zh").ifEmpty { man.optString("name_en") },
        )
    }

    /** 数据包记录的那一份：没有记录（旧包）或记的是 main，都返回 kind = 对应值 */
    fun builtFrom(pack: File): BuiltFrom = runCatching {
        val man = JSONObject(File(pack, PortablePack.MANIFEST).readText())
        val built = man.optJSONObject("built_from") ?: return@runCatching BuiltFrom("", "", "")
        BuiltFrom(
            kind = built.optString("kind", ""),
            folder = built.optString("folder", ""),
            title = built.optString("title", ""),
        )
    }.getOrDefault(BuiltFrom("", "", ""))

    /**
     * 构建核心选择面的三组数据：本游戏配置、全局 edge（不存在或清单坏了为 null）、漂移集合
     * （本游戏配置与 edge 都查）。重建运行库的弹窗与构建页的构建包卡共用这一组装。
     */
    data class CoreChoices(
        val configs: List<Entry>,
        val edge: Entry?,
        val drifted: Set<String>,
    )

    /** 三组数据的组装（纯文件读取，调用方放 IO 线程）；titleId 为空时 configs 为空、edge 照读 */
    fun coreChoices(configsDir: File, toolDir: File, titleId: String): CoreChoices {
        val configs = list(configsDir, titleId)
        val edge = edgeConfig(configsDir)
        val drifted = (configs + listOfNotNull(edge))
            .filter { drift(File(configsDir, it.name), toolDir).isNotEmpty() }
            .mapTo(HashSet()) { it.name }
        return CoreChoices(configs, edge, drifted)
    }

    /** 选中的构建核心还在不在：main（""）总在，edge 与本游戏配置按列表（弹窗与回落判定同一口径） */
    fun coreKnown(name: String, configs: List<Entry>, edge: Entry?): Boolean =
        name.isEmpty() || name == edge?.name || configs.any { it.name == name }


    /**
     * 漂移：配置 overlay 覆盖的共享文件，自它记录 exact 基线以来被 APK 更新动过——这份配置可能不再适合新代码。
     * exact 基线：树文件消失或摘要变了算漂移；absent（overlay 新增文件）只在树凭空长出同路径文件时算
     * （新增开始遮挡真实树文件）；unknown（老包没有 orig，见 unknownBases）永远不算。
     * 纯档案表（没有 overlay）的配置永远不会漂移。v1 清单的纯摘要字符串按 exact 读（空串 = absent）。
     */
    fun drift(configFolder: File, toolDir: File): List<String> {
        val man = readManifest(configFolder) ?: return emptyList()
        val refs = man.optJSONObject("base_refs") ?: return emptyList()
        return refs.keys().asSequence().filter { path ->
            val (state, digest) = baseRef(refs, path)
            val target = File(toolDir, path)
            when (state) {
                "exact" -> !target.isFile || sha256(target) != digest
                // overlay 新增的文件（树里本来没有，合法）：树后来凭空长出同路径文件才算漂移——
                // 新增文件开始遮挡一个真实的树文件；树仍没有它就一直不算
                "absent" -> target.isFile
                else -> false
            }
        }.toList()
    }

    /** 没有基线可比的 overlay 路径（老包没带 orig）：只进信息区，永远不进漂移告警 */
    fun unknownBases(configFolder: File): List<String> {
        val man = readManifest(configFolder) ?: return emptyList()
        val refs = man.optJSONObject("base_refs") ?: return emptyList()
        return refs.keys().asSequence().filter { baseRef(refs, it).first == "unknown" }.toList()
    }

    /** base_refs 的一项读成 (state, digest)：v2 是对象，v1 是纯摘要字符串（非空 = exact，空 = absent） */
    private fun baseRef(refs: JSONObject, path: String): Pair<String, String> {
        val v = refs.opt(path)
        return when (v) {
            is JSONObject -> v.optString("state", "unknown") to v.optString("digest", "")
            is String -> if (v.isEmpty()) "absent" to "" else "exact" to v
            else -> "unknown" to ""
        }
    }

    /** 删除一个配置文件夹（只动它自己，别的游戏、别的配置与主代码树都不受影响） */
    fun delete(configFolder: File): Boolean = configFolder.deleteRecursively()

    /**
     * 配置的适配版本与本机 app 版本是否一致（没标 base 或拿不到 app 版本时不妄断，按一致算——
     * 提示只给确知不一致的）。base 形如 0.4.1@99c66f25，app 的 versionName 形如 0.4.1-alpha03。
     */
    fun fitsApp(base: String, appVersion: String): Boolean {
        val want = base.substringBefore('@').trim()
        if (want.isEmpty() || appVersion.isBlank()) return true
        return appVersion.substringBefore('-').trim() == want
    }

    private fun readManifest(folder: File): JSONObject? = runCatching {
        val man = JSONObject(File(folder, MANIFEST).readText())
        if (man.optString("schema") in SCHEMAS) man else null
    }.getOrNull()

    /** 清单的逐文件摘要算出配置指纹（与 porter 的 config_store.digest_of 同一算法） */
    private fun digestOf(man: JSONObject): String {
        val files = man.optJSONObject("files") ?: return ""
        val h = MessageDigest.getInstance("SHA-256")
        for (path in files.keys().asSequence().sorted()) {
            h.update(path.toByteArray(Charsets.UTF_8)); h.update(0.toByte())
            h.update(files.optString(path).toByteArray(Charsets.UTF_8)); h.update(0.toByte())
        }
        return h.digest().hex()
    }

    private fun sha256(file: File): String {
        val h = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(1 shl 20)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                h.update(buf, 0, n)
            }
        }
        return h.digest().hex()
    }

    private fun ByteArray.hex(): String = joinToString("") { "%02x".format(it.toInt() and 0xff) }
}
