package com.minesweeper

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.io.RandomAccessFile

// ── Records ───────────────────────────────────────────────────────────────────

@Serializable
enum class GameResult {
    @SerialName("won")       WON,
    @SerialName("lost")      LOST,
    /** A new game was started while this one was still being played. */
    @SerialName("abandoned") ABANDONED,
}

/**
 * One game, as written to the statistics file. Cells are `[row, col]` pairs.
 * Timestamps are ISO-8601 UTC; the game starts at the first tap, when the
 * mines are placed.
 */
@Serializable
data class GameRecord(
    val result:         GameResult,
    val difficulty:     String,
    val custom:         Boolean,
    val startedAt:      String,
    val endedAt:        String,
    val elapsedSeconds: Int,
    val rows:           Int,
    val cols:           Int,
    val mineCount:      Int,
    /** The mine counter at the end: mines minus flags placed. */
    val minesLeft:      Int,
    val mines:          List<List<Int>>,
    /** Mines without a flag on them, the exploded one not included. */
    val unfoundMines:   List<List<Int>>,
    /** Flags on cells that hold no mine. */
    val misplacedFlags: List<List<Int>>,
    /** The mine the player tapped, if the game was lost that way. */
    val explodedMine:   List<Int>?,
    /**
     * Flags still blue (temporary) at the end. They count as flags in the lists
     * above too. Defaults to empty so files written before blue flags decode.
     */
    val blueFlags:      List<List<Int>> = emptyList(),
)

// ── Storage ───────────────────────────────────────────────────────────────────

/**
 * Every recorded game, one compact JSON object per line (JSON Lines). Adding a
 * game appends its line and exporting copies the file through, so the history
 * is never held in memory. Plain JVM code: it only needs a [File], so the
 * tests run it on a temporary folder.
 */
class GameLog(private val file: File) {

    private val mutex = Mutex()

    suspend fun append(record: GameRecord) = mutex.withLock {
        withContext(Dispatchers.IO) {
            // A line cut short by a crash mid-write has no newline: start ours
            // on a fresh line, or it would be glued onto the broken one.
            val needsNewline = file.exists() && file.length() > 0 &&
                RandomAccessFile(file, "r").use { it.seek(it.length() - 1); it.read() != '\n'.code }
            FileOutputStream(file, true).bufferedWriter().use { w ->
                if (needsNewline) w.write("\n")
                w.write(json.encodeToString(GameRecord.serializer(), record))
                w.write("\n")
            }
        }
    }

    /** Copies the log to [out] line by line and returns the number of games in it. */
    suspend fun exportTo(out: OutputStream): Int = mutex.withLock {
        withContext(Dispatchers.IO) {
            var count = 0
            if (file.exists()) {
                val writer = out.bufferedWriter()
                file.useLines { lines ->
                    lines.filter { it.isNotBlank() }.forEach { line ->
                        writer.write(line)
                        writer.write("\n")
                        count++
                    }
                }
                writer.flush()
            }
            count
        }
    }

    companion object {
        private val json = Json { encodeDefaults = true }
    }
}
