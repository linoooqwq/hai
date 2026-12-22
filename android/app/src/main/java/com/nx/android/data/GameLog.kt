package com.nx.android.data

import java.io.File
import java.io.RandomAccessFile

/**
 * The game's runtime log: the host writes its whole stderr into `log.txt` in the game's data pack
 * (front_player.c's host_start_common), and the run before it into `log.prev.txt` — the host renames the log
 * at every start, so a crash's backtrace is in the one before the last. The app's own runtime rebuild for
 * that pack goes into `rebuild.log`. The app shares those as a bundle: the device's facts, the game's facts
 * and the logs.
 */
object GameLog {

    /** the host's log in the data pack: the last run */
    const val FILE = "log.txt"

    /** the run before that (the host renames the log at every start) */
    const val PREV_FILE = "log.prev.txt"

    /** the app's own log of the runtime rebuild it did for this pack (the newest attempt) */
    const val REBUILD_FILE = "rebuild.log"

    /** the log of the last run in that pack, or null when the game has never run */
    fun inPack(pack: File): File? = File(pack, FILE).takeIf { it.isFile }

    /** the log of the run before the last one: a crash's backtrace is in here */
    fun previousInPack(pack: File): File? = File(pack, PREV_FILE).takeIf { it.isFile }

    /** the log of the last runtime rebuild, or null when this pack never needed one */
    fun rebuildInPack(pack: File): File? = File(pack, REBUILD_FILE).takeIf { it.isFile }

    /** the name the shared bundle carries: the game's own name, safe in a file name */
    fun shareName(game: String): String = "${SaveBackup.sanitize(game).ifEmpty { "game" }}-log.zip"

    /** The game's own facts for the bundle (the game, its identity, the version it was built at) */
    fun facts(game: String, titleId: String, version: String, status: String): String =
        "game: $game\ntitle id: $titleId\nversion: $version\nprofile status: $status\n"

    /**
     * The logs in that pack: the last run, the run before it, and the runtime rebuild the app did for it.
     *
     * The rebuild belongs to the game, not to the app: a game that failed to start after a rebuild has no
     * host log at all, and that rebuild is the only thing that says why.
     */
    fun logs(pack: File): List<Pair<String, File>> = listOfNotNull(
        inPack(pack)?.let { FILE to it },
        previousInPack(pack)?.let { PREV_FILE to it },
        rebuildInPack(pack)?.let { REBUILD_FILE to it },
    )

    /**
     * The tail of a log: its last [maxLines] lines, read from the end of the file (at most
     * [TAIL_READ_BYTES] are read, so a multi-megabyte log is never loaded whole). A line is kept
     * at [MAX_LINE_CHARS] characters at most, so one huge line cannot eat the whole text. Null
     * when the file is missing or unreadable.
     */
    fun tail(file: File?, maxLines: Int): List<String>? {
        if (file == null || maxLines <= 0) return null
        return runCatching<List<String>?> {
            if (!file.isFile) return@runCatching null
            val size = file.length()
            if (size <= 0L) return@runCatching emptyList()
            val want = minOf(size, TAIL_READ_BYTES.toLong()).toInt()
            val start = size - want
            val buffer = ByteArray(want)
            RandomAccessFile(file, "r").use { raf ->
                raf.seek(start)
                raf.readFully(buffer)
            }
            var text = String(buffer, Charsets.UTF_8)
            // a chunk that did not start at the file's beginning cut the first line in half
            if (start > 0L) {
                val firstBreak = text.indexOf('\n')
                if (firstBreak >= 0) text = text.substring(firstBreak + 1)
            }
            val lines = text.split('\n').map { it.trimEnd('\r').take(MAX_LINE_CHARS) }
            val whole = if (lines.isNotEmpty() && lines.last().isEmpty()) lines.dropLast(1) else lines
            whole.takeLast(maxLines)
        }.getOrNull()
    }

    /** One line of a tail, as most it is kept: a log line is a few hundred characters at most */
    private const val MAX_LINE_CHARS = 8 * 1024

    /** How much of a log's end is read at most */
    private const val TAIL_READ_BYTES = 512 * 1024

    /**
     * The bundle in dest: the device, the game and the logs of that pack.
     * Null when the pack has no log at all: there is nothing to share.
     *
     * @param device the device's and the app's own facts as text
     * @param game the game's own name (the bundle's file name carries it)
     * @param facts the game's own facts as text
     */
    fun bundle(device: String, game: String, facts: String, pack: File, dest: File): File? =
        LogBundle.gameBundle(device, facts, logs(pack), dest, shareName(game))
}
