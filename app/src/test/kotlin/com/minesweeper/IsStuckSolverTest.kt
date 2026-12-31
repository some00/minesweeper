package com.minesweeper

import junit.framework.TestCase.assertFalse
import junit.framework.TestCase.assertTrue
import org.junit.Test

class IsStuckSolverTest {
    @Test
    fun `stuck state`() {
        // 50/50: either hidden cell can be the mine
        val solver = IsStuckSolver(2, 2)
        val board = arrayOf(
            arrayOf(1, 1),
            arrayOf(H, H),
        )
        val result = solver.isStuck(board, 1) {}
        assertTrue(result.isSuccess)
        assertTrue(result.getOrThrow())
    }

    @Test
    fun `deducible state is not stuck`() {
        // top-left 1 touches only (1,1), so (1,1) must be the mine
        val solver = IsStuckSolver(3, 3)
        val board = arrayOf(
            arrayOf(1, 1, 1),
            arrayOf(1, H, H),
            arrayOf(1, H, H),
        )
        val result = solver.isStuck(board, 1) {}
        assertTrue(result.isSuccess)
        assertFalse(result.getOrThrow())
    }

    @Test
    fun `solver can be reused across calls`() {
        val solver = IsStuckSolver(3, 3)
        // (1,1) must be the mine, so the other three hidden cells are safe
        val deducible = arrayOf(
            arrayOf(1, 1, 1),
            arrayOf(1, H, H),
            arrayOf(1, H, H),
        )
        assertFalse(solver.isStuck(deducible, 1) {}.getOrThrow())
        // nothing revealed: any cell can be the mine
        val stuck = Array(3) { Array(3) { H } }
        assertTrue(solver.isStuck(stuck, 1) {}.getOrThrow())
    }

    @Test
    fun `a board where only mines can be deduced is stuck`() {
        // 1x4, two mines. (0,0) shows 1 and touches only (0,1): a provable
        // mine, but nothing tells (0,2) and (0,3) apart for the other one.
        val board = arrayOf(arrayOf(1, H, H, H))
        val result = IsStuckSolver(1, 4).isStuck(board, 2) {}
        assertTrue(result.isSuccess)
        assertTrue(result.getOrThrow())
    }

    @Test
    fun `a 50-50 next to flagged mines is stuck`() {
        // A real Easy game (exported 2026-12-30). Nine mines are flagged, so
        // they are still HIDDEN to the solver; everything else is revealed
        // except the 50/50 at (7,8)/(8,8). The flags are deducible mines, which
        // gives the player no move, so this must count as stuck.
        val mines = setOf(0 to 8, 1 to 8, 2 to 3, 4 to 3, 5 to 0, 6 to 7, 6 to 8, 7 to 1, 7 to 4, 7 to 8)
        val hidden = mines + (8 to 8)
        val board = Array(9) { r ->
            Array(9) { c ->
                if (r to c in hidden) H
                else (r - 1..r + 1).sumOf { y -> (c - 1..c + 1).count { x -> y to x in mines } }
            }
        }
        val result = IsStuckSolver(9, 9).isStuck(board, mines.size) {}
        assertTrue(result.isSuccess)
        assertTrue(result.getOrThrow())
    }

    companion object {
        private const val H = IsStuckSolver.HIDDEN
    }
}
