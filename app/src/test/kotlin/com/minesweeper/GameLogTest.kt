package com.minesweeper

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File

class GameLogTest {

    @get:Rule val tmp = TemporaryFolder()

    private fun record(result: GameResult, difficulty: String) = GameRecord(
        result = result, difficulty = difficulty, custom = false,
        startedAt = "2026-12-29T10:00:00Z", endedAt = "2026-12-29T10:01:00Z",
        elapsedSeconds = 60, rows = 2, cols = 2, mineCount = 1, minesLeft = 1,
        mines = listOf(listOf(0, 1)), unfoundMines = listOf(listOf(0, 1)),
        misplacedFlags = emptyList(), explodedMine = null,
    )

    /** Every line of a JSON Lines text, decoded. */
    private fun decodeLines(text: String) = text.lines()
        .filter { it.isNotBlank() }
        .map { Json.decodeFromString(GameRecord.serializer(), it) }

    private fun logFile() = File(tmp.root, "game_stats.jsonl")

    @Test
    fun `each game is appended as one line, in order`() = runTest {
        val file = logFile()
        val log = GameLog(file)
        log.append(record(GameResult.WON, "Easy"))
        log.append(record(GameResult.LOST, "Hard"))

        val lines = file.readLines().filter { it.isNotBlank() }
        assertEquals(2, lines.size)
        assertTrue(lines.all { it.startsWith("{") && it.endsWith("}") })
        val games = decodeLines(file.readText())
        assertEquals(listOf("Easy", "Hard"), games.map { it.difficulty })
        assertEquals(listOf(GameResult.WON, GameResult.LOST), games.map { it.result })
        assertTrue(lines[0].contains("\"result\":\"won\""))
    }

    @Test
    fun `export copies the stored lines and counts the games`() = runTest {
        val file = logFile()
        val log = GameLog(file)
        log.append(record(GameResult.ABANDONED, "Medium"))
        log.append(record(GameResult.WON, "Easy"))

        val out = ByteArrayOutputStream()
        assertEquals(2, log.exportTo(out))
        assertEquals(file.readText(), out.toString())
    }

    @Test
    fun `export with no file yet writes nothing`() = runTest {
        val out = ByteArrayOutputStream()
        assertEquals(0, GameLog(logFile()).exportTo(out))
        assertEquals("", out.toString())
    }

    @Test
    fun `a line cut short by a crash doesn't swallow the next game`() = runTest {
        val file = logFile()
        val log = GameLog(file)
        log.append(record(GameResult.WON, "Easy"))
        file.appendText("{\"result\":\"lo")          // a write that never finished
        log.append(record(GameResult.LOST, "Hard"))

        val lines = file.readLines()
        assertEquals(3, lines.filter { it.isNotBlank() }.size)
        // The good lines on either side still decode on their own.
        assertEquals("Easy", Json.decodeFromString(GameRecord.serializer(), lines[0]).difficulty)
        assertEquals("Hard", Json.decodeFromString(GameRecord.serializer(), lines[2]).difficulty)
    }
}
