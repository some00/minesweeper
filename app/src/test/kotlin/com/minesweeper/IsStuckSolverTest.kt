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
        val solver = IsStuckSolver(2, 2)
        val deducible = arrayOf(
            arrayOf(1, 1),
            arrayOf(H, 1),
        )
        assertFalse(solver.isStuck(deducible, 1) {}.getOrThrow())
        val stuck = arrayOf(
            arrayOf(1, 1),
            arrayOf(H, H),
        )
        assertTrue(solver.isStuck(stuck, 1) {}.getOrThrow())
    }

    companion object {
        private const val H = IsStuckSolver.HIDDEN
    }
}
