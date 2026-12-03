package com.example.otgfastbootflasher.core.operations

import com.example.otgfastbootflasher.core.device.DeviceMode
import com.example.otgfastbootflasher.core.safety.Violation

enum class StepStatus {
    /** The device acknowledged the command and the post-operation checks passed. */
    SUCCEEDED,
    /** The device reported failure, or the command could not be completed (before anything was written). */
    FAILED,
    /** The safety policy refused the step; nothing was sent. */
    BLOCKED,
    CANCELLED,
    /** Possibly done, possibly not: e.g. the connection dropped after the command was sent. Never counted as success. */
    UNCONFIRMED,
    /** Not attempted because an earlier step did not succeed. */
    SKIPPED,
}

data class StepOutcome(
    val step: OperationStep,
    val status: StepStatus,
    val message: String,
    val deviceMessages: List<String> = emptyList(),
    val violations: List<Violation> = emptyList(),
    /**
     * True when running this same step again is safe and can fix the problem: the step is a flash, erase or logical
     * partition operation (all repeatable) and it stopped because of a communication problem, a device failure or a
     * cancel, not because the safety policy refused it.
     */
    val retryable: Boolean = false,
)

/**
 * Where a stopped plan can be picked up again: at step [nextIndex] of the plan with hash [planHash], re-running that step
 * from its beginning (steps before it are not repeated). It never relaxes any check: the resumed run re-verifies the
 * phone and asks the safety policy about every remaining step exactly like a fresh run.
 */
data class ResumePoint(
    val planHash: String,
    val nextIndex: Int,
    /** Outcomes of steps 0 until [nextIndex]; every one of them SUCCEEDED. */
    val priorOutcomes: List<StepOutcome>,
    val failedSessionId: Long,
    /** True when the phone may be mid-transfer: the cable must be re-plugged (a new USB session) before resuming. */
    val requiresNewSession: Boolean,
    /** Serial and mode of the phone the run was started on; a resumed run refuses a different phone or mode. */
    val serial: String?,
    val mode: DeviceMode,
    val reason: String,
)

enum class OverallStatus { SUCCEEDED, FAILED, BLOCKED, CANCELLED, UNCONFIRMED }

data class OperationReport(
    val planId: String,
    val planHash: String,
    val outcomes: List<StepOutcome>,
    val startedAtMs: Long,
    val finishedAtMs: Long,
    /** True when the device was left mid-transfer or disconnected: reconnect and verify again before anything else. */
    val requiresReconnect: Boolean,
    /** Non-null when the run stopped at a step that can safely be repeated; see [ResumePoint]. */
    val resume: ResumePoint? = null,
) {
    /** SUCCEEDED only if every single step succeeded. Anything else is reported as the first non-success. */
    val overall: OverallStatus
        get() {
            val bad = outcomes.firstOrNull { it.status != StepStatus.SUCCEEDED }
            return when (bad?.status) {
                null -> if (outcomes.isEmpty()) OverallStatus.FAILED else OverallStatus.SUCCEEDED
                StepStatus.BLOCKED -> OverallStatus.BLOCKED
                StepStatus.CANCELLED -> OverallStatus.CANCELLED
                StepStatus.UNCONFIRMED -> OverallStatus.UNCONFIRMED
                else -> OverallStatus.FAILED
            }
        }
}

enum class OperationState { IDLE, RUNNING, SUCCEEDED, FAILED, BLOCKED, CANCELLED, UNCONFIRMED }

/** Legal transitions: IDLE -> RUNNING -> (any terminal state) -> IDLE. Nothing else. */
object OperationStateMachine {
    fun canTransition(from: OperationState, to: OperationState): Boolean = when (from) {
        OperationState.IDLE -> to == OperationState.RUNNING
        OperationState.RUNNING -> to != OperationState.IDLE && to != OperationState.RUNNING
        else -> to == OperationState.IDLE
    }

    fun terminalFor(overall: OverallStatus): OperationState = when (overall) {
        OverallStatus.SUCCEEDED -> OperationState.SUCCEEDED
        OverallStatus.FAILED -> OperationState.FAILED
        OverallStatus.BLOCKED -> OperationState.BLOCKED
        OverallStatus.CANCELLED -> OperationState.CANCELLED
        OverallStatus.UNCONFIRMED -> OperationState.UNCONFIRMED
    }
}
