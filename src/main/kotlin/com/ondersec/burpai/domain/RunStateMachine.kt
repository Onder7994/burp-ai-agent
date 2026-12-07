package com.ondersec.burpai.domain

/**
 * IDLE → STARTING → RUNNING ↔ WAITING_PERMISSION → COMPLETED / FAILED / CANCELLING → CANCELLED.
 * Terminal states may only go back to STARTING for the next run.
 */
class RunStateMachine(initial: RunState = RunState.IDLE) {
    @Volatile
    var state: RunState = initial
        private set

    @Synchronized
    fun canMove(to: RunState): Boolean = to in allowed.getValue(state)

    /** Returns false (and keeps the state) for an illegal transition, e.g. late events after cancellation. */
    @Synchronized
    fun moveTo(to: RunState): Boolean {
        if (!canMove(to)) return false
        state = to
        return true
    }

    val active: Boolean get() = state in setOf(RunState.STARTING, RunState.RUNNING, RunState.WAITING_PERMISSION, RunState.CANCELLING)

    companion object {
        private val terminalNext = setOf(RunState.STARTING)
        val allowed: Map<RunState, Set<RunState>> = mapOf(
            RunState.IDLE to setOf(RunState.STARTING),
            RunState.STARTING to setOf(RunState.RUNNING, RunState.FAILED, RunState.CANCELLING),
            RunState.RUNNING to setOf(RunState.WAITING_PERMISSION, RunState.COMPLETED, RunState.FAILED, RunState.CANCELLING),
            RunState.WAITING_PERMISSION to setOf(RunState.RUNNING, RunState.FAILED, RunState.CANCELLING),
            RunState.CANCELLING to setOf(RunState.CANCELLED, RunState.FAILED),
            RunState.COMPLETED to terminalNext,
            RunState.FAILED to terminalNext,
            RunState.CANCELLED to terminalNext,
        )
    }
}
