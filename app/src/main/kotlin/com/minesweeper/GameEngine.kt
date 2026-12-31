package com.minesweeper

import androidx.compose.runtime.*
import kotlinx.coroutines.*

data class Settings(
    val showImpossible: Boolean = false,
    val keepScreenOn: Boolean = false,
    val showTime: Boolean = true,
    val alertImpossibleState: Boolean = false,
) {
    val runSolver get() = showImpossible || alertImpossibleState
}

// ── Difficulty ────────────────────────────────────────────────────────────────

data class Difficulty(
    val rows: Int,
    val cols: Int,
    val mines: Int,
    val label: String,
    /** -1 = no safety, 0 = only clicked cell, 1 = 3×3 area */
    val safeRadius: Int,
    val chordEnabled: Boolean,
    /** null = count up; non-null = count down, lose at 0 */
    val countdownSeconds: Int?,
    /** null = no fog; non-null = cells re-hide after this many seconds */
    val fogSeconds: Int?,
    /** true for user-defined games built via [custom] */
    val isCustom: Boolean = false,
) {
    /** Most mines this grid can hold, given its first-tap safe area. */
    val maxMines: Int get() = maxMines(rows, cols, safeRadius)

    companion object {
        /**
         * The mine ceiling for a grid. Mines are drawn from the cells outside the
         * first-tap safe area, so a count above this cannot be placed: the board
         * silently ends up with fewer mines than asked for, and anything that
         * trusts the requested number instead of the board disagrees with it.
         *
         * The safe area is at its largest for a tap far enough from every edge
         * that none of it is clipped, so that is the case this has to survive.
         */
        fun maxMines(rows: Int, cols: Int, safeRadius: Int): Int {
            val span = 2 * safeRadius + 1
            val safe = if (safeRadius < 0) 0 else minOf(span, rows) * minOf(span, cols)
            return (rows * cols - safe).coerceAtLeast(1)
        }

        val EASY = Difficulty(
            9, 9, 10, "Easy",
            safeRadius = 1, chordEnabled = true, countdownSeconds = null, fogSeconds = null)
        val MEDIUM = Difficulty(
            12, 12, 30, "Medium",
            safeRadius = 0, chordEnabled = true, countdownSeconds = 300, fogSeconds = null)
        val HARD = Difficulty(
            // safeRadius 0 protects only the tapped cell (issue #27): the
            // first tap can no longer be a mine, but nothing opens around it.
            14, 14, 50, "Hard",
            safeRadius = 0, chordEnabled = false, countdownSeconds = 180, fogSeconds = 6)

        /** Built-in presets, shown as fixed tabs in the difficulty bar. */
        val presets = listOf(EASY, MEDIUM, HARD)

        /**
         * Build a user-defined game (issue #5). Grid is [size]×[size]; mines
         * clamped to what the grid can hold once the safe area is carved out.
         * Chord stays on and there is no countdown: custom is about layout,
         * not time pressure.
         */
        fun custom(
            size: Int,
            mines: Int,
            fog: Boolean,
            safeStart: Boolean,
        ): Difficulty {
            val safeRadius = if (safeStart) 1 else -1
            return Difficulty(
                rows             = size,
                cols             = size,
                mines            = mines.coerceIn(1, maxMines(size, size, safeRadius)),
                label            = "Custom",
                safeRadius       = safeRadius,
                chordEnabled     = true,
                countdownSeconds = null,
                fogSeconds       = if (fog) 6 else null,
                isCustom         = true,
            )
        }
    }
}

// ── Cell ──────────────────────────────────────────────────────────────────────

enum class GameStatus { IDLE, PLAYING, WON, LOST }

data class Cell(
    val row:           Int,
    val col:           Int,
    val isMine:        Boolean = false,
    val isRevealed:    Boolean = false,
    val isFlagged:     Boolean = false,
    /**
     * A blue, temporary flag: the player's working hypothesis while solving a
     * pattern. Only meaningful on a flagged cell; otherwise it is a flag like
     * any other (protects the cell, counts for the mine counter and chording).
     */
    val isTentative:   Boolean = false,
    val neighborMines: Int     = 0,
    val isExploded:    Boolean = false,
    /** Fog of war: cell is revealed logically but visually hidden again */
    val isFogged:      Boolean = false,
)

sealed class IsStuckResult {
    object Initial : IsStuckResult()
    /** [hidden] cells to check in this run, [hiddenLeftToCheck] of them not checked yet. */
    data class Loading(val hiddenLeftToCheck: Int, val hidden: Int) : IsStuckResult()
    data class Finished(val stuck: Boolean) : IsStuckResult()
    object Timeout : IsStuckResult()
}

// ── Engine ────────────────────────────────────────────────────────────────────

class GameEngine(
    private val scope: CoroutineScope,
    /** Where the SAT solver runs: it blocks, so keep it off the main thread. */
    private val solverDispatcher: CoroutineDispatcher = Dispatchers.Default,
    /** Wall-clock milliseconds, for fog expiry and the statistics timestamps. */
    private val clock: () -> Long = System::currentTimeMillis,
) {

    var difficulty     by mutableStateOf(Difficulty.EASY)
        private set
    var status         by mutableStateOf(GameStatus.IDLE)
        private set
    var minesLeft      by mutableStateOf(Difficulty.EASY.mines)
        private set
    var elapsedSeconds by mutableStateOf(0)
        private set
    var cells          by mutableStateOf(buildGrid(Difficulty.EASY))
        private set
    var isStuckSolver  by mutableStateOf(IsStuckSolver(cols = difficulty.cols,
                                                              rows = difficulty.rows))
        private set
    var isStuckResult by mutableStateOf<IsStuckResult>(IsStuckResult.Initial)
        private set
    /** The player pressed Stuck and the solver's answer for this board is not in yet. */
    var stuckClaimPending by mutableStateOf(false)
        private set
    /**
     * Whether [isStuckResult] is a final answer for the board as it is now. A
     * reveal makes it stale at once, but the new solver run only starts once
     * the cascade is done, so the old result stays on screen until then.
     */
    var stuckResultCurrent by mutableStateOf(false)
        private set

    /**
     * Fires exactly once per finished game, right where status flips to WON
     * or LOST, so the caller doesn't have to guess from recomposition whether
     * a game already got recorded (stats, issue: stats).
     */
    var onGameOver: (() -> Unit)? = null

    /**
     * Fires once per game worth keeping: won, lost, or abandoned by starting a
     * new one mid-game. A game still IDLE has no board and isn't recorded.
     */
    var onGameRecorded: ((GameRecord) -> Unit)? = null

    /** [clock] time of the first tap, when the mines went down. */
    private var startedAt: Long? = null

    /** Per-cell fog expiry timestamps, parallel to cells list. Not exposed to UI. */
    private var fogExpiry = LongArray(Difficulty.EASY.rows * Difficulty.EASY.cols) { Long.MAX_VALUE }

    private var generation = 0
    private var timerJob: Job? = null
    private var fogJob:   Job? = null
    private var solverJob: Job? = null
    private var runSolver: Boolean = false
    /** Reveal cascades still putting cells on the board. */
    private var cascadesRunning = 0

    // ── Public API ────────────────────────────────────────────────────────────

    fun newGame(diff: Difficulty = difficulty, runSolver: Boolean) {
        if (status == GameStatus.PLAYING) record(GameResult.ABANDONED)
        timerJob?.cancel()
        fogJob?.cancel()
        solverJob?.cancel()
        generation++
        difficulty     = diff
        status         = GameStatus.IDLE
        cells          = buildGrid(diff)
        minesLeft      = diff.mines
        elapsedSeconds = 0
        isStuckSolver  = IsStuckSolver(cols = diff.cols, rows = diff.rows)
        isStuckResult  = IsStuckResult.Initial
        stuckResultCurrent = false
        stuckClaimPending  = false
        cascadesRunning    = 0
        startedAt          = null
        this.runSolver = runSolver
    }

    /** Apply a settings change to the game in progress. */
    fun setRunSolver(enabled: Boolean) {
        runSolver = enabled
        if (enabled) {
            if (status == GameStatus.PLAYING && !stuckResultCurrent && cascadesRunning == 0)
                startSolverJob()
        } else if (!stuckClaimPending) {
            solverJob?.cancel()
            isStuckResult      = IsStuckResult.Initial
            stuckResultCurrent = false
        }
    }

    /**
     * The player says no cell can be deduced. Right (or the solver timed out:
     * benefit of the doubt) → a random safe cell is revealed. Wrong → lost.
     * If the solver has no answer for this board yet, the claim waits for it.
     */
    fun claimStuck() {
        if (status != GameStatus.PLAYING || stuckClaimPending) return
        if (stuckResultCurrent) {
            resolveStuckClaim(isStuckResult)
            return
        }
        stuckClaimPending = true
        // A running cascade starts the solver when it ends; otherwise start it
        // here, unless it is already running (runSolver on).
        if (cascadesRunning == 0 && solverJob?.isActive != true) startSolverJob()
    }

    private fun resolveStuckClaim(result: IsStuckResult) {
        stuckClaimPending = false
        val stuck = result is IsStuckResult.Timeout ||
            (result is IsStuckResult.Finished && result.stuck)
        if (!stuck) {
            lose(explodedAt = null)
            return
        }
        val safe = cells.filter { !it.isMine && !it.isRevealed && !it.isFlagged }
            .ifEmpty { cells.filter { !it.isMine && !it.isRevealed } }
            .randomOrNull() ?: return
        if (safe.isFlagged) {
            updateCell(safe.row, safe.col) { it.copy(isFlagged = false, isTentative = false) }
            minesLeft += 1
        }
        revealCell(safe.row, safe.col)
    }

    fun reveal(row: Int, col: Int) {
        // The player played on, so a pending claim was about a board that is gone.
        stuckClaimPending = false
        revealCell(row, col)
    }

    private fun revealCell(row: Int, col: Int) {
        if (status == GameStatus.WON || status == GameStatus.LOST) return
        val c = cell(row, col)
        if (c.isRevealed || c.isFlagged) return

        if (status == GameStatus.IDLE) {
            placeMines(row, col)
            startedAt = clock()
            status = GameStatus.PLAYING
            startTimer()
            startFogJob()
        }

        if (cell(row, col).isMine) {
            lose(explodedAt = row to col)
            return
        }

        val gen = generation
        stuckResultCurrent = false
        cascadesRunning++
        scope.launch {
            bfsReveal(row, col, gen)
            if (generation != gen) return@launch
            cascadesRunning--
            // Only once the whole flood fill is on the board, so the solver sees
            // its final state. A chord runs several reveals; each restarts the
            // solver, so the last one to finish gets the complete board.
            if (status == GameStatus.PLAYING) startSolverJob()
        }
    }

    private fun startSolverJob() {
        solverJob?.cancel()
        // A pending claim needs an answer even with the setting off.
        if (runSolver || stuckClaimPending) {
            solverJob = scope.launch {
                // Flagged cells are passed as HIDDEN, so the solver needs the total
                // mine count, not minesLeft (which subtracts flags). Counted off the
                // board for the same reason checkWin does.
                val mines = cells.count { it.isMine }
                // onHiddenSolved fires once per hidden cell
                val hidden = cells.count { !it.isRevealed }
                var left = hidden
                isStuckResult = IsStuckResult.Loading(left, hidden)
                val board = (0..<difficulty.rows).map { r ->
                    (0..<difficulty.cols).map { c ->
                        val cell = cell(r, c)
                        if (!cell.isRevealed) IsStuckSolver.HIDDEN else cell.neighborMines
                    }.toTypedArray()
                }.toTypedArray()
                val solver = isStuckSolver
                val job = this
                val result = withContext(solverDispatcher) {
                    solver.isStuck(board, mines, onHiddenSolved = {
                        // A newer board superseded this one: stop solving. The
                        // CancellationException propagates out of isStuck.
                        ensureActive()
                        val n = (--left).coerceAtLeast(0)
                        // Hop back to the engine's thread for the state write.
                        // A child of this job, so cancelling drops stale updates.
                        // It may run after the final result is set (always, when
                        // the dispatchers are the same), so it must not replace it.
                        job.launch {
                            if (isStuckResult is IsStuckResult.Loading)
                                isStuckResult = IsStuckResult.Loading(n, hidden)
                        }
                    })
                }
                isStuckResult = result.fold(
                    onSuccess = { IsStuckResult.Finished(it) },
                    onFailure = { IsStuckResult.Timeout },
                )
                stuckResultCurrent = true
                if (stuckClaimPending) resolveStuckClaim(isStuckResult)
            }
        }
    }

    fun toggleFlag(row: Int, col: Int) {
        if (status == GameStatus.WON || status == GameStatus.LOST) return
        val c = cell(row, col)
        if (c.isRevealed) return
        val wasFlagged = c.isFlagged
        // A new flag is always red; removing one drops its colour with it.
        updateCell(row, col) { it.copy(isFlagged = !it.isFlagged, isTentative = false) }
        minesLeft += if (wasFlagged) 1 else -1
    }

    /** Switch a flag between red and blue (temporary). Does nothing to an unflagged cell. */
    fun toggleFlagColor(row: Int, col: Int) {
        if (status == GameStatus.WON || status == GameStatus.LOST) return
        val c = cell(row, col)
        if (c.isRevealed || !c.isFlagged) return
        updateCell(row, col) { it.copy(isTentative = !it.isTentative) }
    }

    fun chord(row: Int, col: Int) {
        if (!difficulty.chordEnabled) return
        val c = cell(row, col)
        if (!c.isRevealed || c.neighborMines == 0) return
        val flagCount = neighbors(row, col).count { (r, cl) -> cell(r, cl).isFlagged }
        if (flagCount == c.neighborMines) {
            neighbors(row, col).forEach { (r, cl) ->
                val nc = cell(r, cl)
                if (!nc.isRevealed && !nc.isFlagged) reveal(r, cl)
            }
        }
    }

    val displaySeconds: Int
        get() = if (difficulty.countdownSeconds != null)
            (difficulty.countdownSeconds!! - elapsedSeconds).coerceAtLeast(0)
        else
            elapsedSeconds.coerceAtMost(5999)

    val formattedTime: String
        get() = "%02d:%02d".format(displaySeconds / 60, displaySeconds % 60)

    val isTimeLow: Boolean
        get() = difficulty.countdownSeconds != null &&
                displaySeconds in 0..30 &&
                status == GameStatus.PLAYING

    // ── Internals ─────────────────────────────────────────────────────────────

    fun idx(row: Int, col: Int) = row * difficulty.cols + col
    fun cell(row: Int, col: Int) = cells[idx(row, col)]

    private fun buildGrid(d: Difficulty): List<Cell> {
        fogExpiry = LongArray(d.rows * d.cols) { Long.MAX_VALUE }
        return List(d.rows * d.cols) { i -> Cell(i / d.cols, i % d.cols) }
    }

    private fun updateCell(row: Int, col: Int, fn: (Cell) -> Cell) {
        cells = cells.toMutableList().also { it[idx(row, col)] = fn(it[idx(row, col)]) }
    }

    private fun placeMines(safeRow: Int, safeCol: Int) {
        val safe = buildSet<Pair<Int, Int>> {
            val r = difficulty.safeRadius
            if (r >= 0) {
                for (dr in -r..r) for (dc in -r..r) {
                    val nr = safeRow + dr; val nc = safeCol + dc
                    if (nr in 0 until difficulty.rows && nc in 0 until difficulty.cols) add(nr to nc)
                }
            }
            // safeRadius < 0 → empty safe set (first click can be a mine)
        }
        val minePos = (0 until difficulty.rows).flatMap { r ->
            (0 until difficulty.cols).map { c -> r to c }
        }.filter { it !in safe }.shuffled().take(difficulty.mines).toSet()

        val withMines = cells.map { c -> c.copy(isMine = (c.row to c.col) in minePos) }
        cells = withMines.map { c ->
            c.copy(neighborMines = neighbors(c.row, c.col).count { (r, cl) -> withMines[idx(r, cl)].isMine })
        }
    }

    /** [explodedAt] is the mine the player tapped; null for a wrong Stuck claim. */
    private fun lose(explodedAt: Pair<Int, Int>?) {
        explodedAt?.let { (row, col) ->
            updateCell(row, col) { it.copy(isRevealed = true, isExploded = true) }
        }
        // Lose immediately, the mine cascade below is presentation only. Keeping
        // status PLAYING for the length of the animation let the player keep
        // tapping (and even win) mid-explosion (issue #6).
        status = GameStatus.LOST
        timerJob?.cancel()
        fogJob?.cancel()
        onGameOver?.invoke()
        record(GameResult.LOST, explodedAt)
        val gen = generation
        scope.launch {
            delay(250)
            if (generation != gen) return@launch
            val hiddenMines = cells.filter { it.isMine && !it.isExploded }
            for (mc in hiddenMines) {
                delay(40)
                if (generation != gen) return@launch
                updateCell(mc.row, mc.col) { it.copy(isRevealed = true) }
            }
        }
    }

    private suspend fun bfsReveal(startRow: Int, startCol: Int, gen: Int) {
        val visited = mutableSetOf<Pair<Int, Int>>()
        var wave = listOf(startRow to startCol)

        while (wave.isNotEmpty()) {
            if (generation != gen) return
            // A wave already in flight when the game ended must not keep
            // revealing cells (or trip checkWin) after the fact (issue #6).
            if (status != GameStatus.PLAYING) return

            val toReveal  = mutableSetOf<Pair<Int, Int>>()
            val nextWave  = mutableListOf<Pair<Int, Int>>()
            val fogOffset = difficulty.fogSeconds?.let { it * 1000L } ?: Long.MAX_VALUE

            for ((r, c) in wave) {
                if (r to c in visited) continue
                visited += r to c
                val curr = cell(r, c)
                if (curr.isFlagged || curr.isRevealed || curr.isMine) continue
                toReveal += r to c
                if (curr.neighborMines == 0) {
                    neighbors(r, c).filter { it !in visited }.forEach { nextWave += it }
                }
            }

            if (toReveal.isNotEmpty()) {
                // Set fog expiry timestamps for this wave
                val now = clock()
                toReveal.forEach { (r, c) ->
                    fogExpiry[idx(r, c)] = if (fogOffset == Long.MAX_VALUE) Long.MAX_VALUE else now + fogOffset
                }
                cells = cells.map { c ->
                    if ((c.row to c.col) in toReveal) c.copy(isRevealed = true) else c
                }
                if (checkWin()) return
            }

            wave = nextWave
            if (wave.isNotEmpty()) delay(45)
        }
    }

    private fun record(result: GameResult, explodedAt: Pair<Int, Int>? = null) {
        val listener = onGameRecorded ?: return
        val end   = clock()
        val start = startedAt ?: end
        fun List<Cell>.coords() = map { listOf(it.row, it.col) }
        listener(GameRecord(
            result         = result,
            difficulty     = difficulty.label,
            custom         = difficulty.isCustom,
            startedAt      = java.time.Instant.ofEpochMilli(start).toString(),
            endedAt        = java.time.Instant.ofEpochMilli(end).toString(),
            elapsedSeconds = elapsedSeconds,
            rows           = difficulty.rows,
            cols           = difficulty.cols,
            mineCount      = cells.count { it.isMine },
            minesLeft      = minesLeft,
            mines          = cells.filter { it.isMine }.coords(),
            unfoundMines   = cells.filter { it.isMine && !it.isFlagged && !it.isExploded }.coords(),
            misplacedFlags = cells.filter { it.isFlagged && !it.isMine }.coords(),
            blueFlags      = cells.filter { it.isFlagged && it.isTentative }.coords(),
            explodedMine   = explodedAt?.let { (r, c) -> listOf(r, c) },
        ))
    }

    private fun checkWin(): Boolean {
        if (status != GameStatus.PLAYING) return false
        // Counted off the board, not off difficulty.mines. The two agree now that
        // custom() clamps to what fits, but the board is the one that decides
        // whether a cell holds a mine, so it is the one the win condition reads.
        val safe = cells.count { !it.isMine }
        if (cells.count { it.isRevealed && !it.isMine } == safe) {
            status = GameStatus.WON
            timerJob?.cancel()
            fogJob?.cancel()
            minesLeft = 0
            // A win settles every hypothesis: all mines end up as plain red flags.
            cells = cells.map { if (it.isMine) it.copy(isFlagged = true, isTentative = false) else it }
            onGameOver?.invoke()
            record(GameResult.WON)
            return true
        }
        return false
    }

    private fun startTimer() {
        timerJob?.cancel()
        timerJob = scope.launch {
            while (true) {
                delay(1000)
                elapsedSeconds++
                val cd = difficulty.countdownSeconds
                if (cd != null && elapsedSeconds >= cd) {
                    // Time's up, reveal all mines and lose
                    cells = cells.map { if (it.isMine) it.copy(isRevealed = true) else it }
                    status = GameStatus.LOST
                    fogJob?.cancel()
                    onGameOver?.invoke()
                    record(GameResult.LOST)
                    break
                }
            }
        }
    }

    private fun startFogJob() {
        fogJob?.cancel()
        if (difficulty.fogSeconds == null) return
        val gen = generation
        fogJob = scope.launch {
            while (generation == gen && status == GameStatus.PLAYING) {
                delay(250)
                if (generation != gen) return@launch
                val now = clock()
                var changed = false
                val newCells = cells.map { c ->
                    if (!c.isFogged && !c.isFlagged && c.isRevealed && fogExpiry[idx(c.row, c.col)] <= now) {
                        changed = true
                        c.copy(isFogged = true)
                    } else c
                }
                if (changed) cells = newCells
            }
        }
    }

    fun neighbors(row: Int, col: Int): List<Pair<Int, Int>> = buildList {
        for (dr in -1..1) for (dc in -1..1) {
            if (dr == 0 && dc == 0) continue
            val r = row + dr; val c = col + dc
            if (r in 0 until difficulty.rows && c in 0 until difficulty.cols) add(r to c)
        }
    }
}
