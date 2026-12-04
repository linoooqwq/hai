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
import javax.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The community page: browse the config packages the publish site lists, search them, download one
 * and land it in configs/.
 *
 * The list comes from the repository (cache first, the site past the TTL, the cache again when the
 * network is away). Downloads run one per game in the background; the page stays on the list while
 * they run. Landing a package is the repository's job - the red lines live next to the package
 * reading (domain/CommunityPackages.kt), this class only turns outcomes into what the page shows.
 */
@HiltViewModel
class CommunityViewModel @Inject constructor(
    private val repo: CommunityRepository,
    private val prefs: com.nx.android.data.PrefsStore,
) : ViewModel() {

    /** A one-shot word for the screen (a toast), with the counter that lets the same word come twice */
    sealed interface Notice {
        data class Imported(val folder: String) : Notice
        data object Same : Notice
        data class Rejected(val reason: String) : Notice
        data class DownloadFailed(val reason: String) : Notice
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

    /** The games whose community config is already here */
    var installed by mutableStateOf<Set<String>>(emptySet())
        private set

    /** A downloaded package waits on the player's word: the community slot for this game is taken */
    var conflict by mutableStateOf<String?>(null)
        private set

    /** The game whose download waits on the route picker (the dialog is open); null = no dialog */
    var pendingDownload by mutableStateOf<CommunityPackages.Game?>(null)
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

    /** A card's download button: the route picker opens first (a download starts from a picked route) */
    fun requestDownload(game: CommunityPackages.Game) {
        if (downloads.containsKey(game.tid)) return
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
                    land(game.tid, replace = false)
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

    /** The conflict dialog's answer: replace the community config that is here, or keep it */
    fun resolveConflict(replace: Boolean) {
        val tid = conflict ?: return
        conflict = null
        if (replace) land(tid, replace = true)
    }

    fun clearNotice() {
        notice = null
    }

    private fun land(tid: String, replace: Boolean) {
        viewModelScope.launch {
            val outcome = withContext(Dispatchers.IO) { repo.import(tid, replace) }
            when (outcome) {
                is CommunityRepository.Imported.Parked -> {
                    installed = installed + tid
                    notice = Notice.Imported(outcome.folder)
                    noticeSeq++
                }
                is CommunityRepository.Imported.Same -> {
                    installed = installed + tid
                    notice = Notice.Same
                    noticeSeq++
                }
                is CommunityRepository.Imported.Conflict -> conflict = tid
                is CommunityRepository.Imported.Rejected -> {
                    notice = Notice.Rejected(outcome.reason)
                    noticeSeq++
                }
            }
        }
    }
}
