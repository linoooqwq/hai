package com.nx.android.feature.community

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.nx.android.data.CommunityRepository
import com.nx.android.domain.CommunityPackages
import dagger.hilt.android.lifecycle.HiltViewModel
import java.io.File
import javax.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The community page: browse the config packages the publish site lists, search them, download one
 * and import its profile.
 *
 * The list comes from the repository (cache first, the site past the TTL, the cache again when the
 * network is away). Downloads run one per game in the background; the page stays on the list while
 * they run. A downloaded package's profile subtree is rezipped as a profiles package and handed to
 * the existing profiles import (the screen calls it); the engine overlays a package may carry have
 * no home in this fork and are left out, and a package that holds no profile at all is refused
 * before anything is downloaded.
 */
@HiltViewModel
class CommunityViewModel @Inject constructor(
    private val repo: CommunityRepository,
    private val prefs: com.nx.android.data.PrefsStore,
) : ViewModel() {

    /** A one-shot word for the screen (a toast), with the counter that lets the same word come twice */
    sealed interface Notice {
        data class Rejected(val reason: String) : Notice
        data class DownloadFailed(val reason: String) : Notice
        data object NotAProfile : Notice
    }

    var games by mutableStateOf<List<CommunityPackages.Game>>(emptyList())
        private set

    /** The first load is on (nothing to show yet) */
    var loading by mutableStateOf(true)
        private set

    /** A refresh the player asked for is on */
    var refreshing by mutableStateOf(false)
        private set

    /** What is shown is the cache because the fetch failed (the offline case) */
    var stale by mutableStateOf(false)
        private set

    /** There is nothing to show at all: no list, no cache */
    var failed by mutableStateOf(false)
        private set

    var query by mutableStateOf("")

    /** The search's answer: name (both languages) or title ID */
    val shown: List<CommunityPackages.Game>
        get() {
            val q = query.trim().lowercase()
            if (q.isEmpty()) return games
            return games.filter {
                it.tid.lowercase().contains(q) ||
                    it.nameEn.lowercase().contains(q) ||
                    it.nameZh.lowercase().contains(q)
            }
        }

    /** The downloads on their way: title ID -> progress (0 to 1) */
    var downloads by mutableStateOf<Map<String, Float>>(emptyMap())
        private set
    private val cancelFlags = mutableMapOf<String, Boolean>()

    /** The games whose profile is already in the player's own layer */
    var installed by mutableStateOf<Set<String>>(emptySet())
        private set

    /** The game whose download waits on the route picker (the dialog is open); null = no dialog */
    var pendingDownload by mutableStateOf<CommunityPackages.Game?>(null)
        private set

    /** A converted profiles package, handed to the existing import path by the screen (one shot) */
    var importFile by mutableStateOf<File?>(null)
        private set
    var importSeq by mutableIntStateOf(0)
        private set

    /** The route the picker pre-selects: the one that last succeeded ("" = never downloaded) */
    val savedRouteId: String get() = prefs.str(com.nx.android.data.PrefsStore.COMMUNITY_ROUTE)

    var notice by mutableStateOf<Notice?>(null)
        private set
    var noticeSeq by mutableIntStateOf(0)
        private set

    init {
        refresh(force = false)
        viewModelScope.launch {
            installed = withContext(Dispatchers.IO) { repo.installedTids() }
        }
    }

    fun refresh(force: Boolean) {
        if (refreshing) return
        refreshing = true
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) { repo.readIndex(refresh = force) }
            refreshing = false
            loading = false
            result
                .onSuccess {
                    games = it.games
                    stale = it.stale
                    failed = false
                    installed = withContext(Dispatchers.IO) { repo.installedTids() }
                }
                .onFailure { failed = true }
        }
    }

    /**
     * A card's download button: an engine-only pack holds no profile, so it is refused here
     * (nothing is downloaded); anything else opens the route picker first.
     */
    fun requestDownload(game: CommunityPackages.Game) {
        if (downloads.containsKey(game.tid)) return
        if (game.kind == CommunityPackages.Kind.ENGINE_ONLY) {
            notice = Notice.NotAProfile
            noticeSeq++
            return
        }
        pendingDownload = game
    }

    /** The picker was dismissed: nothing downloads */
    fun cancelPendingDownload() {
        pendingDownload = null
    }

    /** A route was picked: the download starts on it. Success remembers the route for the next picker */
    fun startDownload(game: CommunityPackages.Game, route: CommunityPackages.Route) {
        pendingDownload = null
        if (downloads.containsKey(game.tid)) return
        cancelFlags[game.tid] = false
        downloads = downloads + (game.tid to 0f)
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                repo.download(
                    game,
                    route,
                    // 进度按 1% 节流：传输按块回报，每个块都进状态会让整列白重组
                    onProgress = { p ->
                        val old = downloads[game.tid] ?: 0f
                        if (p >= 1f || p - old >= 0.01f) downloads = downloads + (game.tid to p)
                    },
                    cancelled = { cancelFlags[game.tid] == true },
                )
            }
            downloads = downloads - game.tid
            cancelFlags.remove(game.tid)
            result
                .onSuccess {
                    prefs.put(com.nx.android.data.PrefsStore.COMMUNITY_ROUTE, route.id)
                    convert(game.tid)
                }
                .onFailure {
                    if (it.message != "cancelled") {
                        notice = Notice.DownloadFailed(it.message.orEmpty())
                        noticeSeq++
                    }
                }
        }
    }

    /** The player called a download off: it stops at the next chunk */
    fun cancel(tid: String) {
        cancelFlags[tid] = true
    }

    fun clearNotice() {
        notice = null
    }

    /** The screen took the converted package: clear the one-shot handoff */
    fun clearImportFile() {
        importFile = null
    }

    private fun convert(tid: String) {
        viewModelScope.launch {
            when (val outcome = withContext(Dispatchers.IO) { repo.importAsProfile(tid) }) {
                is CommunityRepository.Converted.Ready -> {
                    importFile = outcome.file
                    importSeq++
                    // The import itself runs on the existing path (its own toast says how it went):
                    // the card flips at once, and the layer is re-read shortly after to say true.
                    installed = installed + tid
                    viewModelScope.launch {
                        delay(8000)
                        installed = withContext(Dispatchers.IO) { repo.installedTids() }
                    }
                }
                is CommunityRepository.Converted.Rejected -> {
                    notice = Notice.Rejected(outcome.reason)
                    noticeSeq++
                }
            }
        }
    }
}
