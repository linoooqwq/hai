package com.nx.android.domain

import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/**
 * The community config packages: the list the publish site serves (games.json) and the packages it
 * links to.
 *
 * Pure file/JSON work, no Android: the JVM tests drive it. The network side lives in
 * data/CommunityRepository.kt. The red lines here mirror the repository gate
 * (phone_tools/gamespec_pack.py refuse_reason + phone_tools/config_unpack.py read_package): a
 * package that would not pass the gate does not land on the phone either. Extraction goes through
 * java.util.zip, which never creates symbolic links (a symlink entry lands as a plain file holding
 * the link text), and every entry's canonical path is checked against the staging folder, so nothing
 * a package carries can land outside it.
 *
 * This fork imports a community package's profile subtree as a regular game profile (see
 * profileZip): the engine overlays a package may carry have no home here, so they are left out.
 */
object CommunityPackages {

    /** The publish site's index: the list of community packages, a plain JSON array */
    const val INDEX_URL = "https://zfitness.github.io/nx2a-config-packages/games.json"

    /** How long a fetched list counts as fresh; past it the page fetches again (the cache still serves offline) */
    const val TTL_MS: Long = 6L * 60 * 60 * 1000

    /** The decompressed size cap: configs are text and small tables (the repository gate's own cap) */
    const val MAX_PACKAGE_BYTES: Long = 200L shl 20

    /** The manifest schema the site publishes; anything else is not a config package (the gate migrates v1, the app does not) */
    const val SCHEMA = "nx2a.config.v2"

    /** The URL-prefix proxies the site offers for a download, with their names (its Akams entry is a paste-the-link page, not a prefix) */
    val PROXIES = listOf(
        "GH-Proxy" to "https://ghproxy.com/",
        "GH-Proxy 2" to "https://ghproxy.net/",
        "LLKK" to "https://gh.llkk.cc/",
        "GitMirror" to "https://hub.gitmirror.com/",
    )

    /** The proxies' prefixes alone (the download chain's fallback order) */
    val PROXY_PREFIXES = PROXIES.map { it.second }

    const val STATUS_VERIFIED = "verified"
    const val STATUS_COMPILE_VERIFIED = "compile-verified"
    const val STATUS_PENDING = "pending"

    /** What a community package holds for this app: a profile, an engine patch, or both */
    enum class Kind { PROFILE_ONLY, PROFILE_AND_ENGINE, ENGINE_ONLY }

    /** Where a config came from, as the site's index carries it (kind "pr" links, kind "user" does not) */
    data class Source(val kind: String, val label: String, val url: String)

    /** One row of the index: one game, one config */
    data class Game(
        val tid: String,
        val nameEn: String,
        val nameZh: String,
        val description: String,
        val source: Source,
        /** The app version the config was adapted against (base_code_version, e.g. 0.4.1@99c66f25) */
        val version: String,
        /** verified / compile-verified / pending; an unknown word reads as pending */
        val status: String,
        val profile: Int,
        val overlay: Int,
        /** The direct download URL (the release asset); the proxies are tried after it */
        val download: String,
        val issue: String,
    ) {
        /** The name to show: the player's language first, the other one as the fallback */
        fun name(zh: Boolean): String =
            (if (zh) nameZh.ifEmpty { nameEn } else nameEn.ifEmpty { nameZh }).ifEmpty { tid }

        /** What this package holds for this app: only a profile imports, an engine patch has no home here */
        val kind: Kind get() = when {
            profile > 0 && overlay == 0 -> Kind.PROFILE_ONLY
            profile > 0 -> Kind.PROFILE_AND_ENGINE
            else -> Kind.ENGINE_ONLY
        }
    }

    /**
     * The index the publish site serves (a JSON array). A record without a title ID is no record;
     * every other field has a harmless default. Null when the text is not the index at all.
     */
    fun parseIndex(text: String): List<Game>? {
        val array = try {
            org.json.JSONArray(text)
        } catch (e: Exception) {
            return null
        }
        val out = ArrayList<Game>(array.length())
        for (i in 0 until array.length()) {
            val o = array.optJSONObject(i) ?: continue
            val tid = o.optString("tid").uppercase()
            if (!TID.matches(tid)) continue
            val src = o.optJSONObject("source")
            val status = o.optString("status")
            out += Game(
                tid = tid,
                nameEn = o.optString("name_en"),
                nameZh = o.optString("name_zh"),
                description = o.optString("description"),
                source = Source(src?.optString("kind", "") ?: "", src?.optString("label", "") ?: "", src?.optString("url", "") ?: ""),
                version = o.optString("version"),
                status = if (status == STATUS_VERIFIED || status == STATUS_COMPILE_VERIFIED) status else STATUS_PENDING,
                profile = o.optInt("profile", 0),
                overlay = o.optInt("overlay", 0),
                download = o.optString("download"),
                issue = o.optString("issue"),
            )
        }
        return out
    }

    /** A fetched list is fresh inside the TTL (a fetchedAt in the future is clock skew, still fresh) */
    fun isFresh(fetchedAt: Long, now: Long): Boolean = fetchedAt > 0 && now - fetchedAt < TTL_MS

    /** The URLs a download is tried at: the direct one first, the proxy mirrors after it */
    fun downloadUrls(direct: String): List<String> = listOf(direct) + PROXY_PREFIXES.map { it + direct }

    // ---- the download routes (the picker before a download starts) ----

    const val AUTO_ROUTE_ID = "auto"
    const val DIRECT_ROUTE_ID = "direct"

    /**
     * One download route. [urls] is what the transfer tries in order: the auto route carries the
     * whole fallback chain (direct first, the proxies after it), a picked route carries its one
     * URL - a failure there is the answer (the player picks another route themselves).
     */
    data class Route(val id: String, val host: String, val urls: List<String>) {
        val auto: Boolean get() = id == AUTO_ROUTE_ID
    }

    /** The picker's routes: auto first, then the direct link, then every proxy line */
    fun routes(direct: String): List<Route> =
        listOf(Route(AUTO_ROUTE_ID, "", downloadUrls(direct))) +
            Route(DIRECT_ROUTE_ID, hostOf(direct), listOf(direct)) +
            PROXIES.map { (name, prefix) -> Route(name, hostOf(prefix), listOf(prefix + direct)) }

    /** The route the picker pre-selects: the one that last succeeded, or auto when it is unknown */
    fun defaultRoute(routes: List<Route>, savedId: String): Route =
        routes.firstOrNull { it.id == savedId } ?: routes.first { it.id == AUTO_ROUTE_ID }

    /** A URL's host, for the route's caption ("https://ghproxy.com/" -> "ghproxy.com") */
    private fun hostOf(url: String): String =
        url.removePrefix("https://").removePrefix("http://").substringBefore('/')

    // ---- the package itself ----

    /** A package's manifest (nx2a.config.v2), the fields the app reads */
    data class Manifest(
        val game: String,
        val title: String,
        val description: String,
        val nameEn: String,
        val nameZh: String,
        val base: String,
        val verification: String,
        val provenanceKind: String,
        val provenanceDetail: String,
        /** rel path -> the manifest's sha256 for it, as written */
        val files: Map<String, String>,
    )

    /** What checking a package ended in: it is sound (and where its content sits), or the red line it hit */
    sealed interface Check {
        data class Ok(val manifest: Manifest) : Check

        /** reason: a machine code, optionally "code:path" (the page shows its own words for the code) */
        data class Rejected(val reason: String) : Check
    }

    private val TID = Regex("^[0-9A-Fa-f]{16}$")
    private val FORBIDDEN_NAMES = listOf("prod.keys", ".keys")
    private val FORBIDDEN_SUFFIXES = listOf(".nsp", ".nsz", ".xci", ".xcz", ".nca", ".nso")

    /**
     * Unpack a package into [staging] and check it against the red lines: the path rules, the
     * forbidden content, the schema, the per-file digests. On Ok the staging folder holds the
     * package's files for profileZip; on Rejected it may hold half of it (the caller sweeps it).
     */
    fun inspect(zip: File, staging: File, maxBytes: Long = MAX_PACKAGE_BYTES): Check {
        staging.deleteRecursively()
        staging.mkdirs()
        val archive = try {
            ZipFile(zip)
        } catch (e: Exception) {
            return Check.Rejected("not_a_zip")
        }
        archive.use { zf ->
            val entries = zf.entries().asSequence().filter { !it.isDirectory }.toList()
            var declared = 0L
            for (entry in entries) {
                refusePath(entry.name)?.let { return Check.Rejected(it) }
                declared += entry.size.coerceAtLeast(0)
                if (declared > maxBytes) return Check.Rejected("too_big")   // a bomb is refused before it lands
            }
            val root = staging.canonicalPath + File.separator
            var written = 0L
            for (entry in entries) {
                val out = File(staging, entry.name)
                if (!out.canonicalPath.startsWith(root)) return Check.Rejected("path_escape:${entry.name}")
                out.parentFile?.mkdirs()
                val head = java.io.ByteArrayOutputStream()
                zf.getInputStream(entry).use { input ->
                    out.outputStream().use { output ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            val read = input.read(buffer)
                            if (read < 0) break
                            written += read
                            if (written > maxBytes) return Check.Rejected("too_big")   // a size the directory lied about
                            if (head.size() < 0x204) head.write(buffer, 0, minOf(read, 0x204 - head.size()))
                            output.write(buffer, 0, read)
                        }
                    }
                }
                // 游戏文件按内容拒：不管它有没有列进清单（listed 的后面还要过摘要，同一口径）
                if (isGameFileContent(head.toByteArray())) return Check.Rejected("game_file:${entry.name}")
            }
        }
        val manifestFile = File(staging, "manifest.json")
        if (!manifestFile.isFile) return Check.Rejected("no_manifest")
        val man = try {
            JSONObject(manifestFile.readText())
        } catch (e: Exception) {
            return Check.Rejected("bad_manifest")
        }
        if (man.optString("schema") != SCHEMA) return Check.Rejected("bad_schema")
        val game = man.optString("game", "").uppercase()
        if (!TID.matches(game)) return Check.Rejected("bad_tid")
        val files = man.optJSONObject("files") ?: return Check.Rejected("empty_files")
        if (files.length() == 0) return Check.Rejected("empty_files")
        val digests = LinkedHashMap<String, String>()
        for (key in files.keys().asSequence()) {
            if (!key.startsWith("profile/") && !key.startsWith("overlay/")) return Check.Rejected("bad_file_key:$key")
            refusePath(key)?.let { return Check.Rejected(it) }
            if (key.startsWith("overlay/")) {
                // overlay carries engine/porter files only (the stage's tools/ and toolchain/ are symlinks)
                val target = key.substringAfter('/')
                if (!target.startsWith("nxnative/") && !target.startsWith("porter/")) {
                    return Check.Rejected("bad_overlay_target:$key")
                }
            }
            val file = File(staging, key)
            if (!file.isFile) return Check.Rejected("missing_file:$key")
            val want = files.optString(key)
            if (!sha256(file).equals(want, ignoreCase = true)) return Check.Rejected("digest_mismatch:$key")
            digests[key] = want
        }
        val prov = man.optJSONObject("provenance")
        return Check.Ok(
            Manifest(
                game = game,
                title = man.optString("title", game),
                description = man.optString("description", ""),
                nameEn = man.optString("name_en", ""),
                nameZh = man.optString("name_zh", ""),
                base = man.optString("base_code_version", ""),
                verification = man.optString("verification", STATUS_PENDING),
                provenanceKind = prov?.optString("kind", "") ?: "",
                provenanceDetail = prov?.optString("detail", "") ?: "",
                files = digests,
            )
        )
    }

    /**
     * Rezip a checked package's profile subtree as a profiles package: the profile/<TID>/ files
     * land as <TID>/ at the zip root, which is what the porter's import_zip reads (the manifest
     * and spec stay out - they are not game profiles). The engine overlays stay out too: they have
     * no home in this fork. Null when the package carries no usable profile (no game.tsv for its
     * game). The file is written through a .part file and only put in place when whole.
     */
    fun profileZip(staging: File, manifest: Manifest, out: File): File? {
        val tid = manifest.game
        val profileKeys = manifest.files.keys
            .filter { it.startsWith("profile/$tid/") }
            .sorted()
        if (profileKeys.isEmpty()) return null
        if (!File(staging, "profile/$tid/game.tsv").isFile) return null
        out.parentFile?.mkdirs()
        val tmp = File(out.path + ".part")
        try {
            ZipOutputStream(tmp.outputStream().buffered()).use { zos ->
                for (key in profileKeys) {
                    val src = File(staging, key)
                    if (!src.isFile) return null
                    zos.putNextEntry(ZipEntry(key.removePrefix("profile/")))
                    src.inputStream().use { it.copyTo(zos) }
                    zos.closeEntry()
                }
            }
        } catch (e: IOException) {
            tmp.delete()
            return null
        }
        if (out.exists() && !out.delete()) {
            tmp.delete()
            return null
        }
        if (!tmp.renameTo(out)) {
            tmp.delete()
            return null
        }
        return out
    }

    /** The red-line reason a path may not ride in a package, or null when it may (the gate's refuse_reason) */
    private fun refusePath(path: String): String? {
        if (path.isBlank()) return "path_escape:$path"
        if (path.startsWith("/") || (path.length > 1 && path[1] == ':')) return "path_escape:$path"
        if (path.split('/').any { it == ".." }) return "path_escape:$path"
        val name = path.substringAfterLast('/').lowercase()
        for (bad in FORBIDDEN_NAMES) if (name.contains(bad)) return "forbidden_name:$path"
        for (bad in FORBIDDEN_SUFFIXES) if (name.endsWith(bad)) return "game_file:$path"
        return null
    }

    /** The content magics of the game-file formats (a config carries text; these never belong in one) */
    private fun isGameFileContent(head: ByteArray): Boolean {
        fun at(offset: Int, vararg bytes: Int): Boolean =
            head.size >= offset + bytes.size &&
                bytes.withIndex().all { (i, b) -> head[offset + i].toInt() and 0xff == b }
        return at(0, 0x50, 0x46, 0x53, 0x30) ||       // PFS0 (NSP)
            at(0, 0x4E, 0x53, 0x4F, 0x30) ||          // NSO0 (NSO)
            at(0, 0x28, 0xB5, 0x2F, 0xFD) ||          // a zstd frame (NSZ/XCZ)
            at(0x100, 0x48, 0x45, 0x41, 0x44) ||      // HEAD at 0x100 (XCI)
            at(0x200, 0x4E, 0x43, 0x41, 0x33)         // NCA3 at 0x200 (NCA)
    }

    /** The file's sha256, streamed */
    private fun sha256(file: File): String {
        val h = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                h.update(buffer, 0, read)
            }
        }
        return h.digest().hex()
    }

    private fun ByteArray.hex(): String = joinToString("") { "%02x".format(it.toInt() and 0xff) }
}
