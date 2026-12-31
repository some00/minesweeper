package com.minesweeper

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import java.io.File
import java.io.OutputStream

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

/** The whole file. [version] is there so the format can change later. */
@Serializable
data class GameLogFile(
    val version: Int = 1,
    val games:   List<GameRecord> = emptyList(),
)

// ── Storage ───────────────────────────────────────────────────────────────────

/**
 * Every recorded game, kept in one JSON file. Plain JVM code: it only needs a
 * [File], so the tests run it on a temporary folder.
 */
class GameLog(private val file: File) {

    private val mutex = Mutex()

    suspend fun append(record: GameRecord) = mutex.withLock {
        withContext(Dispatchers.IO) {
            val log = read()
            write(log.copy(games = log.games + record))
        }
    }

    /** Writes the whole log to [out] and returns the number of games in it. */
    suspend fun exportTo(out: OutputStream): Int = mutex.withLock {
        withContext(Dispatchers.IO) {
            val log = read()
            out.write(json.encodeToString(GameLogFile.serializer(), log).toByteArray())
            out.flush()
            log.games.size
        }
    }

    private fun read(): GameLogFile {
        if (!file.exists()) return GameLogFile()
        return try {
            json.decodeFromString(GameLogFile.serializer(), file.readText())
        } catch (e: SerializationException) {
            moveAside()
        } catch (e: IllegalArgumentException) {
            moveAside()
        }
    }

    /**
     * A file that won't decode is kept under another name rather than
     * overwritten, so a bug or a bad write can't silently wipe the history.
     */
    private fun moveAside(): GameLogFile {
        val aside = File(file.parentFile, "${file.nameWithoutExtension}.corrupt-${System.currentTimeMillis()}.json")
        file.renameTo(aside)
        return GameLogFile()
    }

    /** Write to a temporary file, then rename: a crash mid-write leaves the old file whole. */
    private fun write(log: GameLogFile) {
        val tmp = File(file.parentFile, "${file.name}.tmp")
        tmp.writeText(json.encodeToString(GameLogFile.serializer(), log))
        if (!tmp.renameTo(file)) {
            tmp.copyTo(file, overwrite = true)
            tmp.delete()
        }
    }

    companion object {
        private val json = Json {
            prettyPrint       = true
            encodeDefaults    = true
            ignoreUnknownKeys = true
        }
    }
}
