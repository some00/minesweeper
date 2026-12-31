package com.minesweeper

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The engine, on the JVM, with no device.
 *
 * The reveal cascade runs on the scope the engine is handed, and so does the
 * one-second game timer. The timer never finishes, so the engine gets a scope
 * of its own driven by the test scheduler: time can be advanced deliberately,
 * and `runTest` is not left waiting for a loop that runs forever.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class GameEngineTest {

    /**
     * Runs [block] on a fresh engine and always cancels its scope afterwards.
     * Cancelling in `finally` matters: if an assertion throws first, the timer
     * is left running and `runTest` hangs draining it instead of failing.
     */
    private inline fun TestScope.withEngine(
        noinline clock: () -> Long = System::currentTimeMillis,
        block: (GameEngine) -> Unit,
    ) {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = CoroutineScope(dispatcher)
        try {
            block(GameEngine(scope, solverDispatcher = dispatcher, clock = clock))
        } finally {
            scope.cancel()
        }
    }

    private fun GameEngine.minesOnBoard() = cells.count { it.isMine }

    // ── The ceiling ───────────────────────────────────────────────────────────

    @Test
    fun `the ceiling leaves room for the safe area`() {
        // A safe tap carves out 3x3, so a 5x5 grid holds 25 - 9 = 16.
        assertEquals(16, Difficulty.maxMines(5, 5, 1))
        // No safe tap, so every cell but one is available.
        assertEquals(25, Difficulty.maxMines(5, 5, -1))
        // Radius 0 protects only the tapped cell.
        assertEquals(24, Difficulty.maxMines(5, 5, 0))
        // A grid smaller than the safe area clips it rather than going negative.
        assertEquals(1, Difficulty.maxMines(2, 2, 1))
    }

    @Test
    fun `every preset asks for a number of mines that fits`() {
        for (d in Difficulty.presets) {
            assertTrue("${d.label} asks for ${d.mines}, at most ${d.maxMines} fit",
                       d.mines <= d.maxMines)
        }
    }

    @Test
    fun `custom clamps the mine count to what the grid can hold`() {
        // The slider used to top out at rows*cols-1, which ignored the safe area:
        // 24 was offered, 16 could be placed, and the win condition believed 24.
        assertEquals(16, Difficulty.custom(5, 24, fog = false, safeStart = true).mines)
        // Without a safe tap the whole grid is available again.
        assertEquals(24, Difficulty.custom(5, 24, fog = false, safeStart = false).mines)
        // A count that already fits is left alone.
        assertEquals(10, Difficulty.custom(9, 10, fog = false, safeStart = true).mines)
    }

    // ── Placement ─────────────────────────────────────────────────────────────

    @Test
    fun `the board carries exactly the number of mines it asked for`() = runTest {
        val configs = Difficulty.presets +
            Difficulty.custom(5, 16, fog = false, safeStart = true) +
            Difficulty.custom(5, 25, fog = false, safeStart = false) +
            Difficulty.custom(20, 399, fog = false, safeStart = true)

        for (d in configs) {
            withEngine { g ->
                g.newGame(d, false)
                // Mines are placed synchronously inside reveal, before the cascade
                // is launched, so the count is readable straight away.
                g.reveal(d.rows / 2, d.cols / 2)
                assertEquals("${d.label} ${d.rows}x${d.cols}", d.mines, g.minesOnBoard())
            }
        }
    }

    @Test
    fun `a safe first tap is never a mine`() = runTest {
        repeat(50) {
            withEngine { g ->
                g.newGame(Difficulty.custom(5, 16, fog = false, safeStart = true), false)
                g.reveal(2, 2)
                assertTrue("the first tap landed on a mine", !g.cell(2, 2).isMine)
                assertNotEquals(GameStatus.LOST, g.status)
            }
        }
    }

    @Test
    fun `Hard's first tap is never a mine, wherever it lands`() = runTest {
        // safeRadius 0 protects only the tapped cell (issue #27), so unlike
        // the radius-1 test above this has to vary where that tap lands,
        // including the corners, to catch an off-by-one in the safe set.
        val taps = listOf(0 to 0, 0 to 13, 13 to 0, 13 to 13, 7 to 7, 3 to 11)
        repeat(20) {
            for ((row, col) in taps) {
                withEngine { g ->
                    g.newGame(Difficulty.HARD, false)
                    g.reveal(row, col)
                    assertTrue("tap at ($row,$col) landed on a mine", !g.cell(row, col).isMine)
                    assertNotEquals(GameStatus.LOST, g.status)
                }
            }
        }
    }

    // ── Winning and losing ────────────────────────────────────────────────────

    @Test
    fun `a full board is won only once every safe cell is revealed`() = runTest {
        // 5x5 at the ceiling with a safe tap in the middle is fully determined:
        // the 3x3 around (2,2) is the only mine-free region, so the cascade has
        // exactly nine cells to reveal and stops at the ring of mines.
        withEngine { g ->
            g.newGame(Difficulty.custom(5, 16, fog = false, safeStart = true), false)
            g.reveal(2, 2)

            testScheduler.runCurrent()
            assertEquals(1, g.cells.count { it.isRevealed })
            // The old win condition read 25 - 24 = 1 here and declared victory on
            // the first revealed cell.
            assertEquals(GameStatus.PLAYING, g.status)

            testScheduler.advanceTimeBy(500)
            testScheduler.runCurrent()
            assertEquals(9, g.cells.count { it.isRevealed && !it.isMine })
            assertEquals(GameStatus.WON, g.status)
        }
    }

    @Test
    fun `the win condition reads the board, not the requested mine count`() = runTest {
        // custom() cannot produce this any more, but the constructor is public and
        // a preset typo would look exactly like it: 24 asked for, 16 placeable.
        // Reading difficulty.mines here made safe = 1 and won on the first cell.
        val overloaded = Difficulty(
            rows = 5, cols = 5, mines = 24, label = "Overloaded",
            safeRadius = 1, chordEnabled = true,
            countdownSeconds = null, fogSeconds = null)

        withEngine { g ->
            g.newGame(overloaded, false)
            g.reveal(2, 2)
            assertEquals(16, g.minesOnBoard())

            testScheduler.runCurrent()
            assertEquals(GameStatus.PLAYING, g.status)

            testScheduler.advanceTimeBy(500)
            testScheduler.runCurrent()
            assertEquals(9, g.cells.count { it.isRevealed && !it.isMine })
            assertEquals(GameStatus.WON, g.status)
        }
    }

    @Test
    fun `revealing a mine loses immediately`() = runTest {
        withEngine { g ->
            g.newGame(Difficulty.custom(5, 16, fog = false, safeStart = true), false)
            g.reveal(2, 2)
            val mine = g.cells.first { it.isMine }

            g.reveal(mine.row, mine.col)
            assertEquals(GameStatus.LOST, g.status)
            assertTrue(g.cell(mine.row, mine.col).isExploded)
        }
    }

    @Test
    fun `after a loss every mine is shown at an even pace`() = runTest {
        withEngine { g ->
            g.newGame(Difficulty.HARD, false)
            g.reveal(0, 0)
            val mine = g.cells.first { it.isMine }
            g.reveal(mine.row, mine.col)

            // 250 ms of pause, then 40 ms per mine. A delay that grows with the
            // index instead kept the last mine of a Hard board hidden for 47 s.
            testScheduler.advanceTimeBy(250L + 40L * Difficulty.HARD.mines)
            testScheduler.runCurrent()
            assertEquals(Difficulty.HARD.mines, g.cells.count { it.isMine && it.isRevealed })
        }
    }

    @Test
    fun `a flagged cell cannot be revealed and moves the counter`() = runTest {
        withEngine { g ->
            g.newGame(Difficulty.EASY, false)
            assertEquals(Difficulty.EASY.mines, g.minesLeft)

            g.toggleFlag(0, 0)
            assertEquals(Difficulty.EASY.mines - 1, g.minesLeft)
            g.reveal(0, 0)
            assertEquals(GameStatus.IDLE, g.status)

            g.toggleFlag(0, 0)
            assertEquals(Difficulty.EASY.mines, g.minesLeft)
        }
    }

    // ── Stuck solver ──────────────────────────────────────────────────────────

    @Test
    fun `the solver waits for the whole cascade before reading the board`() = runTest {
        // Mines are random, so play a few games and check the ones the first
        // tap doesn't win outright (a win never starts the solver).
        var checked = 0
        repeat(20) {
            withEngine { g ->
                g.newGame(Difficulty.EASY, runSolver = true)
                g.reveal(Difficulty.EASY.rows / 2, Difficulty.EASY.cols / 2)

                // First wave only. If the cascade has more waves to go, the
                // solver must not have started on this partial board.
                testScheduler.runCurrent()
                val revealedEarly = g.cells.count { it.isRevealed }
                val resultEarly = g.isStuckResult

                // 45 ms between waves, and a cascade has at most one wave per
                // cell: wait that long so even the longest one has finished.
                testScheduler.advanceTimeBy(45L * Difficulty.EASY.rows * Difficulty.EASY.cols)
                testScheduler.runCurrent()
                if (g.status == GameStatus.PLAYING) {
                    if (g.cells.count { it.isRevealed } > revealedEarly)
                        assertEquals(IsStuckResult.Initial, resultEarly)
                    assertTrue("got ${g.isStuckResult}", g.isStuckResult is IsStuckResult.Finished)
                    checked++
                }
            }
        }
        assertTrue("no game survived its first tap", checked > 0)
    }

    // ── Stuck claim ───────────────────────────────────────────────────────────

    private fun board(rows: Int, cols: Int, mines: Int) = Difficulty(
        rows = rows, cols = cols, mines = mines, label = "Test",
        safeRadius = 0, chordEnabled = true,
        countdownSeconds = null, fogSeconds = null)

    /** 2x2 with one mine, tapped at (0,0): the tap shows 1 and touches all
     *  three hidden cells, which are interchangeable, so it is always stuck. */
    private val stuckBoard = board(2, 2, 1)

    @Test
    fun `a right stuck claim reveals a safe cell`() = runTest {
        withEngine { g ->
            g.newGame(stuckBoard, runSolver = true)
            g.reveal(0, 0)
            testScheduler.runCurrent()
            assertEquals(IsStuckResult.Finished(true), g.isStuckResult)

            g.claimStuck()
            testScheduler.runCurrent()
            assertEquals(GameStatus.PLAYING, g.status)
            assertEquals(2, g.cells.count { it.isRevealed && !it.isMine })
            assertTrue(g.cells.none { it.isMine && it.isRevealed })
        }
    }

    @Test
    fun `a claim made before the solver answers waits for it`() = runTest {
        // Both with the solver on, and off (the claim starts it).
        for (runSolver in listOf(true, false)) {
            withEngine { g ->
                g.newGame(stuckBoard, runSolver)
                g.reveal(0, 0)
                // The cascade has not even run yet.
                g.claimStuck()
                assertTrue(g.stuckClaimPending)

                testScheduler.runCurrent()
                assertTrue(!g.stuckClaimPending)
                assertEquals(GameStatus.PLAYING, g.status)
                assertEquals(2, g.cells.count { it.isRevealed && !it.isMine })
            }
        }
    }

    @Test
    fun `a wrong stuck claim loses without exploding a cell`() = runTest {
        // 1x3 with one mine, tapped at (0,0). Mine at (0,2): the cascade wins
        // outright, try again. Mine at (0,1): (0,0) shows 1 and touches only
        // (0,1), so (0,2) is provably safe and the board is not stuck.
        var checked = 0
        repeat(30) {
            withEngine { g ->
                g.newGame(board(1, 3, 1), runSolver = true)
                g.reveal(0, 0)
                testScheduler.advanceTimeBy(500)
                testScheduler.runCurrent()
                if (g.status != GameStatus.PLAYING) return@withEngine
                assertEquals(IsStuckResult.Finished(false), g.isStuckResult)

                g.claimStuck()
                assertEquals(GameStatus.LOST, g.status)
                assertTrue(g.cells.none { it.isExploded })
                testScheduler.advanceTimeBy(500)
                testScheduler.runCurrent()
                assertTrue(g.cells.filter { it.isMine }.all { it.isRevealed })
                checked++
            }
        }
        assertTrue("every game was won by its first tap", checked > 0)
    }

    @Test
    fun `a stuck claim does nothing before the first tap or after a loss`() = runTest {
        withEngine { g ->
            g.newGame(stuckBoard, runSolver = true)
            g.claimStuck()
            assertTrue(!g.stuckClaimPending)
            assertEquals(GameStatus.IDLE, g.status)

            g.reveal(0, 0)
            testScheduler.runCurrent()
            val mine = g.cells.first { it.isMine }
            g.reveal(mine.row, mine.col)
            assertEquals(GameStatus.LOST, g.status)
            val revealed = g.cells.count { it.isRevealed }
            g.claimStuck()
            assertTrue(!g.stuckClaimPending)
            assertEquals(revealed, g.cells.count { it.isRevealed })
        }
    }

    @Test
    fun `a reveal marks the stuck result stale until the solver answers again`() = runTest {
        withEngine { g ->
            g.newGame(stuckBoard, runSolver = true)
            g.reveal(0, 0)
            testScheduler.runCurrent()
            assertEquals(IsStuckResult.Finished(true), g.isStuckResult)
            assertTrue(g.stuckResultCurrent)

            val safe = g.cells.first { !it.isMine && !it.isRevealed }
            g.reveal(safe.row, safe.col)
            // The old answer is still shown, but no longer for this board.
            assertEquals(IsStuckResult.Finished(true), g.isStuckResult)
            assertTrue(!g.stuckResultCurrent)

            testScheduler.runCurrent()
            assertTrue(g.stuckResultCurrent)
        }
    }

    // ── Game records ──────────────────────────────────────────────────────────

    /** 5x5 with a safe 3x3 in the middle: a tap on (2,2) wins, the ring is all mines. */
    private val ringBoard = Difficulty.custom(5, 16, fog = false, safeStart = true)

    @Test
    fun `a won game is recorded with its board and times`() = runTest {
        var now = 1_000L
        val records = mutableListOf<GameRecord>()
        withEngine(clock = { now }) { g ->
            g.onGameRecorded = { records += it }
            g.newGame(ringBoard, false)
            g.reveal(2, 2)
            now = 5_000L
            testScheduler.advanceTimeBy(500)
            testScheduler.runCurrent()
            assertEquals(GameStatus.WON, g.status)
        }
        val r = records.single()
        assertEquals(GameResult.WON, r.result)
        assertEquals("1970-01-01T00:00:01Z", r.startedAt)
        assertEquals("1970-01-01T00:00:05Z", r.endedAt)
        assertEquals(5, r.rows)
        assertEquals(5, r.cols)
        assertEquals(16, r.mineCount)
        assertEquals(16, r.mines.size)
        assertTrue(r.mines.none { (row, col) -> row in 1..3 && col in 1..3 })
        assertEquals(0, r.minesLeft)
        assertTrue(r.unfoundMines.isEmpty())
        assertTrue(r.misplacedFlags.isEmpty())
        assertEquals(null, r.explodedMine)
    }

    @Test
    fun `a lost game records unfound mines, misplaced flags and the exploded mine`() = runTest {
        val records = mutableListOf<GameRecord>()
        withEngine { g ->
            g.onGameRecorded = { records += it }
            g.newGame(ringBoard, false)
            g.reveal(2, 2)
            testScheduler.runCurrent()      // first wave only: (1,1) is still hidden
            g.toggleFlag(1, 1)              // a safe cell
            g.toggleFlag(0, 0)              // a mine
            g.reveal(0, 1)                  // a mine
            assertEquals(GameStatus.LOST, g.status)
        }
        val r = records.single()
        assertEquals(GameResult.LOST, r.result)
        assertEquals(listOf(listOf(1, 1)), r.misplacedFlags)
        assertEquals(listOf(0, 1), r.explodedMine)
        assertEquals(14, r.minesLeft)
        // 16 mines, one flagged and one exploded
        assertEquals(14, r.unfoundMines.size)
        assertTrue(listOf(0, 0) !in r.unfoundMines)
        assertTrue(listOf(0, 1) !in r.unfoundMines)
    }

    @Test
    fun `a new game mid-game records the old one as abandoned, an idle one not at all`() = runTest {
        val records = mutableListOf<GameRecord>()
        withEngine { g ->
            g.onGameRecorded = { records += it }
            g.newGame(Difficulty.EASY, false)
            g.newGame(Difficulty.EASY, false)   // never tapped: nothing to record
            assertTrue(records.isEmpty())

            g.reveal(4, 4)
            testScheduler.runCurrent()
            if (g.status == GameStatus.PLAYING) {
                g.newGame(Difficulty.EASY, false)
                assertEquals(GameResult.ABANDONED, records.single().result)
                assertEquals(Difficulty.EASY.mines, records.single().mines.size)
            }
        }
    }

    // ── Blue (temporary) flags ────────────────────────────────────────────────

    @Test
    fun `a flag switches between red and blue and stays a flag`() = runTest {
        withEngine { g ->
            g.newGame(ringBoard, false)
            g.reveal(2, 2)
            testScheduler.runCurrent()          // first wave only

            g.toggleFlag(0, 0)
            assertTrue(!g.cell(0, 0).isTentative)   // a new flag is red
            g.toggleFlagColor(0, 0)
            assertTrue(g.cell(0, 0).isTentative)
            // Still a flag: counted, and it still protects the cell.
            assertTrue(g.cell(0, 0).isFlagged)
            assertEquals(15, g.minesLeft)
            g.reveal(0, 0)
            assertEquals(GameStatus.PLAYING, g.status)
            assertTrue(!g.cell(0, 0).isRevealed)

            g.toggleFlagColor(0, 0)
            assertTrue(!g.cell(0, 0).isTentative)   // and back to red
        }
    }

    @Test
    fun `only a flag can turn blue, and a removed flag comes back red`() = runTest {
        withEngine { g ->
            g.newGame(ringBoard, false)
            g.reveal(2, 2)
            testScheduler.runCurrent()

            g.toggleFlagColor(0, 1)             // no flag there
            assertTrue(!g.cell(0, 1).isTentative)

            g.toggleFlag(0, 0)
            g.toggleFlagColor(0, 0)
            g.toggleFlag(0, 0)                  // removed while blue
            assertTrue(!g.cell(0, 0).isFlagged)
            assertTrue(!g.cell(0, 0).isTentative)
            g.toggleFlag(0, 0)
            assertTrue(!g.cell(0, 0).isTentative)
        }
    }

    @Test
    fun `blue flags are recorded, and a win turns them red`() = runTest {
        val records = mutableListOf<GameRecord>()
        withEngine { g ->
            g.onGameRecorded = { records += it }
            g.newGame(ringBoard, false)
            g.reveal(2, 2)
            testScheduler.runCurrent()
            g.toggleFlag(0, 0)
            g.toggleFlagColor(0, 0)
            testScheduler.advanceTimeBy(500)    // the cascade finishes: won
            testScheduler.runCurrent()
            assertEquals(GameStatus.WON, g.status)
            assertTrue(g.cells.none { it.isTentative })
        }
        assertTrue(records.single().blueFlags.isEmpty())

        records.clear()
        withEngine { g ->
            g.onGameRecorded = { records += it }
            g.newGame(ringBoard, false)
            g.reveal(2, 2)
            testScheduler.runCurrent()
            g.toggleFlag(0, 0)
            g.toggleFlagColor(0, 0)
            g.reveal(0, 1)                      // a mine: lost
            assertEquals(GameStatus.LOST, g.status)
        }
        val lost = records.single()
        assertEquals(listOf(listOf(0, 0)), lost.blueFlags)
        assertTrue(listOf(0, 0) !in lost.unfoundMines)  // a blue flag on a mine still finds it
    }
}
