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
 * and the conversion of a downloaded package into a profiles package.
 *
 * The list is cached on disk with a fetch stamp: inside the TTL the page reads the cache, past it
 * the page fetches again, and when the network is away the last fetched list still serves (marked
 * stale). The download tries the direct URL first and the site's proxy mirrors after it; the
 * transfer itself is the profiles package's downloader (a cut-short transfer is retried once, a
 * cancelled one stops at the next chunk).
 *
 * A downloaded package is not landed as a config (this fork has no configs): its profile subtree
 * is rezipped as a profiles package and handed to the existing profiles import. A package that
 * holds no profile is refused before anything is downloaded (the page shows that on the card).
 */
@Singleton
class CommunityRepository @Inject constructor(paths: AppPaths) {

    private val cacheDir = File(paths.files, "community")
    private val workDir = File(paths.tmp, "community")
    private val profilesDir = File(paths.nxHome, "profiles")

    /** The list as the page shows it: fresh from the site, or the cache when the network is away (stale) */
    data class Index(val games: List<CommunityPackages.Game>, val stale: Boolean)

    /** What converting a downloaded package into a profiles package did */
    sealed interface Converted {
        /** The converted profiles package, ready for the existing import path */
        data class Ready(val file: File, val title: String, val engineSkipped: Boolean) : Converted

        /** A red line refused the package (reason: the machine code from CommunityPackages) */
        data class Rejected(val reason: String) : Converted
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
     * Check the downloaded package and rezip its profile subtree as a profiles package, ready for
     * the existing import path. The staging folder is swept either way; the downloaded package is
     * swept too (the converted one is what the import reads).
     */
    fun importAsProfile(tid: String): Converted {
        val zip = File(workDir, "$tid.zip")
        val staging = File(workDir, "staging-$tid")
        val out = File(workDir, "$tid-profile.zip")
        try {
            return when (val check = CommunityPackages.inspect(zip, staging)) {
                is CommunityPackages.Check.Rejected -> Converted.Rejected(check.reason)
                is CommunityPackages.Check.Ok -> {
                    val manifest = check.manifest
                    val converted = CommunityPackages.profileZip(staging, manifest, out)
                        ?: return Converted.Rejected("no_profile")
                    Converted.Ready(
                        file = converted,
                        title = manifest.title,
                        engineSkipped = manifest.files.keys.any { it.startsWith("overlay/") },
                    )
                }
            }
        } finally {
            staging.deleteRecursively()
            zip.delete()
        }
    }

    /** The games whose profile is already in the player's own layer (the cards say so) */
    fun installedTids(): Set<String> =
        runCatching {
            profilesDir.listFiles()
                ?.filter { it.isDirectory }
                ?.map { it.name.uppercase() }
                ?.filter { it.matches(Regex("^[0-9A-F]{16}$")) }
                ?.toSet()
                .orEmpty()
        }.getOrDefault(emptySet())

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
