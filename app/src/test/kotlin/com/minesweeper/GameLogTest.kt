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

    private fun decode(text: String) = Json.decodeFromString(GameLogFile.serializer(), text)

    @Test
    fun `appended games are kept in order`() = runTest {
        val file = File(tmp.root, "game_stats.json")
        val log = GameLog(file)
        log.append(record(GameResult.WON, "Easy"))
        log.append(record(GameResult.LOST, "Hard"))

        val stored = decode(file.readText())
        assertEquals(1, stored.version)
        assertEquals(listOf("Easy", "Hard"), stored.games.map { it.difficulty })
        assertEquals(listOf(GameResult.WON, GameResult.LOST), stored.games.map { it.result })
        assertTrue(file.readText().contains("\"result\": \"won\""))
    }

    @Test
    fun `export writes the stored log and counts its games`() = runTest {
        val file = File(tmp.root, "game_stats.json")
        val log = GameLog(file)
        log.append(record(GameResult.ABANDONED, "Medium"))

        val out = ByteArrayOutputStream()
        assertEquals(1, log.exportTo(out))
        assertEquals(decode(file.readText()), decode(out.toString()))
    }

    @Test
    fun `export with no file yet writes an empty log`() = runTest {
        val out = ByteArrayOutputStream()
        assertEquals(0, GameLog(File(tmp.root, "game_stats.json")).exportTo(out))
        assertTrue(decode(out.toString()).games.isEmpty())
    }

    @Test
    fun `a corrupt file is moved aside, not overwritten`() = runTest {
        val file = File(tmp.root, "game_stats.json")
        file.writeText("{ not json")
        GameLog(file).append(record(GameResult.WON, "Easy"))

        assertEquals(1, decode(file.readText()).games.size)
        val aside = tmp.root.listFiles()!!.single { it.name.startsWith("game_stats.corrupt-") }
        assertEquals("{ not json", aside.readText())
    }
}
