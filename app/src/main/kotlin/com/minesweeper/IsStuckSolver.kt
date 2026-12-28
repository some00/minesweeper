package com.minesweeper

import androidx.compose.runtime.MutableState
import org.sat4j.core.VecInt
import org.sat4j.minisat.SolverFactory
import org.sat4j.specs.ContradictionException
import org.sat4j.specs.ISolver
import org.sat4j.specs.TimeoutException
import kotlin.time.Duration.Companion.seconds

class IsStuckSolver(
    private val rows: Int,
    private val cols: Int,
){
    private fun newSolver() = SolverFactory.newDefault().apply {
        newVar(rows * cols)
        timeout = 5.seconds.inWholeSeconds.toInt()
    }

    /**
     * Returns true when no hidden cell can be deduced: every hidden cell is a
     * mine in some valid layout and safe in another.
     */
    fun isStuck(board: Array<Array<Int>>, mines: Int, onHiddenSolved: () -> Unit): Result<Boolean> {
        require(board.size == rows && board.isNotEmpty() && board[0].size == cols)
        // fresh solver per call, so constraints from earlier board states don't pile up
        val solver = newSolver()
        val hidden = mutableListOf<Int>()
        try {
            // collect hidden cells and calculate adjacent hidden cells
            for (r in 0..<rows) {
                for (c in 0..<cols) {
                    if (board[r][c] == HIDDEN) {
                        hidden.add(variable(r, c, cols))
                        continue
                    }
                    val around = VecInt()
                    for (y in (r - 1).coerceAtLeast(0)..(r + 1).coerceAtMost(rows - 1)) {
                        for (x in (c - 1).coerceAtLeast(0)..(c + 1).coerceAtMost(cols - 1)) {
                            if (board[y][x] == HIDDEN)
                                around.push(variable(y, x, cols))
                        }
                    }
                    if (!around.isEmpty)
                        solver.addExactly(around, board[r][c])
                }
            }

            // all hidden cells must contain exactly `mines` mines
            val all = VecInt()
            hidden.forEach { all.push(it) }
            solver.addExactly(all, mines)
        } catch (ex: ContradictionException) {
            // the board numbers / mine count admit no valid layout
            return Result.failure(ex)
        }

        // check all hidden mines
        val seenMine = Array(rows * cols + 1) { false }
        val seenSafe = Array(rows * cols + 1) { false }
        hidden.forEach { cell ->
            // skip if some earlier layout already had this cell as a mine
            if (!seenMine[cell]) {
                // no layout with a mine here -> the cell is provably safe
                tryLayout(solver, cell, seenMine, seenSafe)
                    .onSuccess { if (!it) return Result.success(false) }
                    .onFailure { return Result.failure(it) }
            }
            // skip if some earlier layout already had this cell as safe
            if (!seenSafe[cell]) {
                // no layout with this cell safe -> the cell is provably a mine
                tryLayout(solver, -cell, seenMine, seenSafe)
                    .onSuccess { if (!it) return Result.success(false) }
                    .onFailure { return Result.failure(it) }
            }
            onHiddenSolved()
        }

        return Result.success(true)
    }

    private fun tryLayout(solver: ISolver, literal: Int, seenMine: Array<Boolean>, seenSafe: Array<Boolean>): Result<Boolean> {
        try {
            val model = solver.findModel(VecInt(intArrayOf(literal)))
                ?: return Result.success(false)
            model.forEach { lit ->
                if (lit > 0)
                    seenMine[lit] = true
                else
                    seenSafe[-lit] = true
            }
            return Result.success(true)
        } catch (ex: TimeoutException) {
            return Result.failure(ex)
        }
    }

    private fun variable(r: Int, c: Int, cols: Int) = r * cols + c + 1

    companion object {
        const val HIDDEN = -1
    }
}