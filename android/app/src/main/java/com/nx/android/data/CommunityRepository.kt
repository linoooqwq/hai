package com.nx.android.data

import com.nx.android.core.storage.AppPaths
import com.nx.android.domain.CommunityPackages
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The community page's data side: the list with its cache, the download with its proxy fallback,
 * and the import of a downloaded package.
 *
 * The list is cached on disk with a fetch stamp: inside the TTL the page reads the cache, past it
 * the page fetches again, and when the network is away the last fetched list still serves (marked
 * stale). The download tries the direct URL first and the site's proxy mirrors after it; the
 * transfer itself is the profiles package's downloader (a cut-short transfer is retried once, a
 * cancelled one stops at the next chunk).
 *
 * A downloaded package lands whole as a build config in configs/ (profile + engine overlay):
 * the same content already here is a Same, an existing community config for the game is a
 * Conflict the page asks about first, and only a fresh game lands as a new folder. Depends on
 * the app worker's data/Configs.kt and AppPaths.configs (see the composition note in the patch).
 */
@Singleton
class CommunityRepository @Inject constructor(paths: AppPaths) {

    private val cacheDir = File(paths.files, "community")
    private val configsDir = paths.configs
    private val workDir = File(paths.tmp, "community")

    /** The list as the page shows it: fresh from the site, or the cache when the network is away (stale) */
    data class Index(val games: List<CommunityPackages.Game>, val stale: Boolean)

    /** What importing a downloaded package did */
    sealed interface Imported {
        /** It landed as a new config folder */
        data class Parked(val folder: String, val title: String) : Imported

        /** The same content is already here under another folder; nothing moved */
        data class Same(val folder: String) : Imported

        /** The community slot for this game is taken; the page asks before replacing it */
        data class Conflict(val folder: String) : Imported

        /** A red line refused the package (reason: the machine code from CommunityPackages) */
        data class Rejected(val reason: String) : Imported
    }

    private val indexFile get() = File(cacheDir, "games.json")
    private val stampFile get() = File(cacheDir, "games.json.fetched")

    /**
     * The list: the cache while it is fresh, the site past it. A fetch that fails (no network, a
     * broken answer) falls back to the cache however old it is - browsing the last list beats no list.
     */
    fun readIndex(refresh: Boolean): Result<Index> {
        val cached = readCache()
        if (!refresh && cached != null && CommunityPackages.isFresh(cached.first, System.currentTimeMillis())) {
            return Result.success(Index(cached.second, stale = false))
        }
        val text = httpText(CommunityPackages.INDEX_URL)
        val games = text?.let { CommunityPackages.parseIndex(it) }
        if (games != null) {
            writeCache(text!!)
            return Result.success(Index(games, stale = false))
        }
        return cached?.let { Result.success(Index(it.second, stale = true)) }
            ?: Result.failure(IOException("the list could not be fetched"))
    }

    /**
     * Download a game's package into the work folder over the picked route: the auto route tries
     * the direct URL first and the proxy mirrors after it; a picked route tries its one URL only -
     * a failure there is the answer (the player picks another route themselves). A cancelled
     * download stops the chain at once; the last failure is the answer.
     */
    fun download(
        game: CommunityPackages.Game,
        route: CommunityPackages.Route,
        onProgress: (Float) -> Unit,
        cancelled: () -> Boolean,
    ): Result<File> {
        val dest = File(workDir, "${game.tid}.zip")
        var last: Result<File>? = null
        for (url in route.urls) {
            if (cancelled()) break
            val result = ProfilesDownloader.download(url, dest, onProgress, cancelled)
            if (result.isSuccess) return result
            last = result
        }
        return last ?: Result.failure(IOException("cancelled"))
    }

    /**
     * Check the downloaded package and land it in configs/. With replace = false an existing
     * community config for the game is a Conflict (the page asks the player first); with true the
     * old folder goes and the new one lands. The package and the staging folder are swept either way.
     */
    fun import(tid: String, replace: Boolean): Imported {
        val zip = File(workDir, "$tid.zip")
        val staging = File(workDir, "staging-$tid")
        try {
            return when (val check = CommunityPackages.inspect(zip, staging)) {
                is CommunityPackages.Check.Rejected -> Imported.Rejected(check.reason)
                is CommunityPackages.Check.Ok -> {
                    val manifest = check.manifest
                    // The same content is already here: nothing moves (the same semantics as config_unpack's same)
                    val digest = CommunityPackages.digestOf(manifest.files)
                    Configs.list(configsDir, manifest.game).firstOrNull { it.digest == digest }
                        ?.let { return Imported.Same(it.name) }
                    val target = CommunityPackages.folderFor(configsDir, manifest.game)
                    if (target.exists()) {
                        if (!replace) return Imported.Conflict(target.name)
                        if (!target.deleteRecursively()) return Imported.Rejected("replace_failed")
                    }
                    val folder = CommunityPackages.land(staging, manifest, configsDir)
                    Imported.Parked(folder.name, manifest.title)
                }
            }
        } finally {
            staging.deleteRecursively()
            zip.delete()
        }
    }

    /** The games that already have their community config here (the cards say so) */
    fun installedTids(): Set<String> =
        Configs.listAll(configsDir)
            .filter { it.name.substringAfterLast("--") == CommunityPackages.LABEL }
            .map { it.game }
            .toSet()

    private fun readCache(): Pair<Long, List<CommunityPackages.Game>>? {
        val text = runCatching { if (indexFile.isFile) indexFile.readText() else null }.getOrNull() ?: return null
        val games = CommunityPackages.parseIndex(text) ?: return null
        val fetchedAt = runCatching { stampFile.readText().trim().toLong() }.getOrDefault(0L)
        return fetchedAt to games
    }

    private fun writeCache(text: String) {
        runCatching {
            cacheDir.mkdirs()
            indexFile.writeText(text)
            stampFile.writeText(System.currentTimeMillis().toString())
        }
    }

    /** A small page over plain HttpURLConnection (the same shape as the profiles downloader's) */
    private fun httpText(url: String): String? = try {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15000
            readTimeout = 30000
            setRequestProperty("User-Agent", "nx2android")
        }
        try {
            if (conn.responseCode != HttpURLConnection.HTTP_OK) null
            else conn.inputStream.bufferedReader().use { it.readText() }
        } finally {
            conn.disconnect()
        }
    } catch (e: IOException) {
        null
    }
}
