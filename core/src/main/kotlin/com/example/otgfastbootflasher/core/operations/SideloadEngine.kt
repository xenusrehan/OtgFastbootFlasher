package com.example.otgfastbootflasher.core.operations

import com.example.otgfastbootflasher.core.adb.AdbProtocolException
import com.example.otgfastbootflasher.core.adb.AdbSideloadCancelledException
import com.example.otgfastbootflasher.core.adb.AdbSideloadClient
import com.example.otgfastbootflasher.core.adb.AdbSideloadResult
import com.example.otgfastbootflasher.core.adb.FileSideloadBlockSource
import com.example.otgfastbootflasher.core.adb.RecoveryIdentityReader
import com.example.otgfastbootflasher.core.adb.RecoverySnapshot
import com.example.otgfastbootflasher.core.adb.SideloadActivityListener
import com.example.otgfastbootflasher.core.adb.SideloadBlockSource
import com.example.otgfastbootflasher.core.device.TransitionContinuityEvidence
import com.example.otgfastbootflasher.core.fastboot.CancelSignal
import com.example.otgfastbootflasher.core.firmware.Sha256
import com.example.otgfastbootflasher.core.logging.OperationLog
import com.example.otgfastbootflasher.core.safety.SafetyDecision
import com.example.otgfastbootflasher.core.safety.SideloadLiveState
import com.example.otgfastbootflasher.core.safety.SideloadSafetyContext
import com.example.otgfastbootflasher.core.safety.SideloadSafetyPolicy
import com.example.otgfastbootflasher.core.safety.Violation
import com.example.otgfastbootflasher.core.safety.ViolationCode
import com.example.otgfastbootflasher.core.transport.TransportDisconnectedException
import com.example.otgfastbootflasher.core.transport.TransportException
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean

data class SideloadReport(
    val planId: String,
    val planHash: String,
    val status: OverallStatus,
    val message: String,
    val bytesSent: Long,
    val blocksSent: Int,
    val recoveryMessages: List<String>,
    val violations: List<Violation>,
    val startedAtMs: Long,
    val finishedAtMs: Long,
    val requiresReconnect: Boolean,
)

interface SideloadListener {
    fun onPhase(phase: String) {}
    fun onProgress(bytesDone: Long, bytesTotal: Long, blocksSent: Int, totalBlocks: Long) {}
    fun onCancellableChanged(cancellable: Boolean) {}
    fun onRecoveryMessage(message: String) {}
}

/**
 * Executes a [com.example.otgfastbootflasher.core.safety.SideloadPlan] over ADB sideload.
 *
 * Immediately before opening the sideload session, this engine:
 *  1. re-reads the connected device's recovery state and identity via [RecoveryIdentityReader],
 *  2. evaluates [SideloadSafetyPolicy] against the live reading, package type, target device, and compatibility evidence,
 *  3. re-reads and re-hashes the ROM ZIP file on disk to verify it has not changed or become corrupt since selection,
 * and only then invokes [AdbSideloadClient.sideloadUnchecked].
 *
 * This is the ONLY caller of [AdbSideloadClient.sideloadUnchecked] in the codebase.
 */
class SideloadEngine(
    private val sideloadClient: AdbSideloadClient,
    private val reader: RecoveryIdentityReader,
    private val session: ConnectionSession,
    private val policy: SideloadSafetyPolicy = SideloadSafetyPolicy.standard(),
    private val log: OperationLog? = null,
    private val clock: () -> Long = System::currentTimeMillis,
    private val blockSourceFactory: ((com.example.otgfastbootflasher.core.firmware.RecoveryPackage) -> SideloadBlockSource)? = null,
) {
    private val running = AtomicBoolean(false)

    @Volatile
    var state: OperationState = OperationState.IDLE
        private set

    private fun transition(to: OperationState) {
        check(OperationStateMachine.canTransition(state, to)) { "Illegal state change $state -> $to" }
        state = to
    }

    fun reset() {
        if (state != OperationState.RUNNING) state = OperationState.IDLE
    }

    fun execute(
        ctx: SideloadSafetyContext,
        cancel: CancelSignal,
        usbSerial: String? = null,
        transitionEvidence: TransitionContinuityEvidence? = null,
        listener: SideloadListener = object : SideloadListener {},
    ): SideloadReport {
        check(running.compareAndSet(false, true)) { "Another sideload operation is already running" }
        try {
            if (state != OperationState.IDLE) state = OperationState.IDLE
            transition(OperationState.RUNNING)
            val started = clock()
            val plan = ctx.plan
            log?.add("Sideload plan ${plan.id.take(8)} started: '${plan.packageLabel}', hash ${plan.hash.take(12)}")

            if (cancel.isCancelled()) {
                return finish(
                    plan = plan,
                    status = OverallStatus.CANCELLED,
                    message = "Cancelled before sideload started; nothing was sent",
                    bytesSent = 0L,
                    blocksSent = 0,
                    recoveryMessages = emptyList(),
                    violations = emptyList(),
                    startedAtMs = started,
                    requiresReconnect = false,
                )
            }

            listener.onCancellableChanged(true)
            listener.onPhase("Re-checking recovery state and device identity")

            // 1. Fresh recovery state reading.
            val liveSnap: RecoverySnapshot? = try {
                if (session.isConnected) {
                    reader.read(
                        sessionId = session.sessionId,
                        usbSerial = usbSerial,
                        transitionEvidence = transitionEvidence ?: ctx.verified?.snapshot?.transitionEvidence,
                        queryShellProperties = false,
                    )
                } else {
                    null
                }
            } catch (_: Exception) {
                null
            }

            // 2. Safety policy evaluation.
            val decision = policy.evaluate(ctx, SideloadLiveState(liveSnap, session.sessionId, session.isConnected))
            if (decision is SafetyDecision.Refused) {
                log?.add("REFUSED sideload of '${plan.packageLabel}': ${decision.summary()}")
                return finish(
                    plan = plan,
                    status = OverallStatus.BLOCKED,
                    message = "Refused by sideload safety policy: ${decision.summary()}",
                    bytesSent = 0L,
                    blocksSent = 0,
                    recoveryMessages = emptyList(),
                    violations = decision.violations,
                    startedAtMs = started,
                    requiresReconnect = false,
                )
            }

            val pkg = ctx.pkg ?: return finish(
                plan = plan,
                status = OverallStatus.BLOCKED,
                message = "Refused: no recovery package loaded",
                bytesSent = 0L,
                blocksSent = 0,
                recoveryMessages = emptyList(),
                violations = listOf(Violation(ViolationCode.PACKAGE_MISSING, "No recovery package loaded")),
                startedAtMs = started,
                requiresReconnect = false,
            )

            // 3. Re-read and re-hash the ROM ZIP file right before streaming it to recovery.
            listener.onPhase("Verifying SHA-256 of ${pkg.label}")
            val (actualHash, actualSize) = try {
                pkg.file.inputStream().use { input ->
                    Sha256.digest(input) { done -> listener.onProgress(done, plan.zipSize, 0, 0) }
                }
            } catch (e: IOException) {
                val v = Violation(ViolationCode.IMAGE_CORRUPT, "ROM ZIP cannot be read: ${e.message}")
                return finish(
                    plan = plan,
                    status = OverallStatus.BLOCKED,
                    message = "Refused: ROM ZIP cannot be read: ${e.message}",
                    bytesSent = 0L,
                    blocksSent = 0,
                    recoveryMessages = emptyList(),
                    violations = listOf(v),
                    startedAtMs = started,
                    requiresReconnect = false,
                )
            }

            if (!actualHash.equals(plan.zipSha256, ignoreCase = true) || actualSize != plan.zipSize) {
                val v = Violation(ViolationCode.IMAGE_CHANGED, "ROM ZIP content or size changed since it was inspected")
                return finish(
                    plan = plan,
                    status = OverallStatus.BLOCKED,
                    message = "Refused: the ROM ZIP changed on disk since it was verified",
                    bytesSent = 0L,
                    blocksSent = 0,
                    recoveryMessages = emptyList(),
                    violations = listOf(v),
                    startedAtMs = started,
                    requiresReconnect = false,
                )
            }

            if (cancel.isCancelled()) {
                return finish(
                    plan = plan,
                    status = OverallStatus.CANCELLED,
                    message = "Cancelled before opening sideload stream; nothing was sent",
                    bytesSent = 0L,
                    blocksSent = 0,
                    recoveryMessages = emptyList(),
                    violations = emptyList(),
                    startedAtMs = started,
                    requiresReconnect = false,
                )
            }

            // 4. Stream the package via AdbSideloadClient.
            val recoveryMessages = ArrayList<String>()
            var pointOfNoReturn = false
            var lastBytesSent = 0L
            var lastBlocksSent = 0
            val sideloadListener = object : SideloadActivityListener {
                override fun onPhase(phase: String) = listener.onPhase(phase)
                override fun onTransfer(bytesSent: Long, uniqueBytesSent: Long, totalBytes: Long, blockIndex: Long, totalBlocks: Long) {
                    lastBytesSent = bytesSent
                    lastBlocksSent++
                    listener.onProgress(uniqueBytesSent, totalBytes, lastBlocksSent, totalBlocks)
                }
                override fun onRecoveryMessage(message: String) {
                    recoveryMessages += message
                    listener.onRecoveryMessage(message)
                }
                override fun onPointOfNoReturn() {
                    pointOfNoReturn = true
                    listener.onCancellableChanged(false)
                }
            }

            listener.onPhase("Streaming ${pkg.label} over ADB sideload")
            val source = try {
                blockSourceFactory?.invoke(pkg) ?: FileSideloadBlockSource(pkg.file)
            } catch (e: IOException) {
                val v = Violation(ViolationCode.IMAGE_CORRUPT, "Cannot open ROM ZIP for block reading: ${e.message}")
                return finish(
                    plan = plan,
                    status = OverallStatus.BLOCKED,
                    message = "Refused: cannot open ROM ZIP: ${e.message}",
                    bytesSent = 0L,
                    blocksSent = 0,
                    recoveryMessages = emptyList(),
                    violations = listOf(v),
                    startedAtMs = started,
                    requiresReconnect = false,
                )
            }

            return try {
                source.use { blockSource ->
                    when (val res = sideloadClient.sideloadUnchecked(blockSource, cancel, sideloadListener)) {
                        is AdbSideloadResult.Succeeded -> finish(
                            plan = plan,
                            status = OverallStatus.SUCCEEDED,
                            message = "Recovery completed sideload installation (DONEDONE) after ${res.bytesSent} bytes (${res.blocksSent} block(s)). Reconnect and verify the device after rebooting.",
                            bytesSent = res.bytesSent,
                            blocksSent = res.blocksSent,
                            recoveryMessages = res.recoveryMessages,
                            violations = emptyList(),
                            startedAtMs = started,
                            requiresReconnect = true,
                        )
                        is AdbSideloadResult.Failed -> finish(
                            plan = plan,
                            status = OverallStatus.FAILED,
                            message = "Sideload failed: ${res.reason}",
                            bytesSent = res.bytesSent,
                            blocksSent = res.blocksSent,
                            recoveryMessages = res.recoveryMessages,
                            violations = emptyList(),
                            startedAtMs = started,
                            requiresReconnect = res.bytesSent > 0L,
                        )
                    }
                }
            } catch (e: AdbSideloadCancelledException) {
                finish(
                    plan = plan,
                    status = OverallStatus.CANCELLED,
                    message = e.message ?: "Sideload cancelled",
                    bytesSent = lastBytesSent,
                    blocksSent = lastBlocksSent,
                    recoveryMessages = recoveryMessages,
                    violations = emptyList(),
                    startedAtMs = started,
                    requiresReconnect = true,
                )
            } catch (e: TransportException) {
                val disconnected = e is TransportDisconnectedException
                val what = if (disconnected) "Device disconnected" else "USB communication error"
                val status = if (pointOfNoReturn || lastBytesSent > 0L) OverallStatus.UNCONFIRMED else OverallStatus.FAILED
                val detail = if (status == OverallStatus.UNCONFIRMED) {
                    "$what during sideload (${e.message}). Recovery may still be applying or aborting the package; check the phone screen and reconnect."
                } else {
                    "$what before any sideload data was transferred (${e.message})."
                }
                finish(
                    plan = plan,
                    status = status,
                    message = detail,
                    bytesSent = lastBytesSent,
                    blocksSent = lastBlocksSent,
                    recoveryMessages = recoveryMessages,
                    violations = emptyList(),
                    startedAtMs = started,
                    requiresReconnect = true,
                )
            } catch (e: AdbProtocolException) {
                val status = if (pointOfNoReturn) OverallStatus.UNCONFIRMED else OverallStatus.FAILED
                finish(
                    plan = plan,
                    status = status,
                    message = "ADB sideload protocol error: ${e.message}",
                    bytesSent = lastBytesSent,
                    blocksSent = lastBlocksSent,
                    recoveryMessages = recoveryMessages,
                    violations = emptyList(),
                    startedAtMs = started,
                    requiresReconnect = true,
                )
            } catch (e: IOException) {
                finish(
                    plan = plan,
                    status = OverallStatus.FAILED,
                    message = "ROM ZIP read error during sideload: ${e.message}",
                    bytesSent = lastBytesSent,
                    blocksSent = lastBlocksSent,
                    recoveryMessages = recoveryMessages,
                    violations = emptyList(),
                    startedAtMs = started,
                    requiresReconnect = lastBytesSent > 0L,
                )
            }
        } finally {
            if (state == OperationState.RUNNING) state = OperationState.FAILED
            running.set(false)
        }
    }

    private fun finish(
        plan: com.example.otgfastbootflasher.core.safety.SideloadPlan,
        status: OverallStatus,
        message: String,
        bytesSent: Long,
        blocksSent: Int,
        recoveryMessages: List<String>,
        violations: List<Violation>,
        startedAtMs: Long,
        requiresReconnect: Boolean,
    ): SideloadReport {
        val report = SideloadReport(
            planId = plan.id,
            planHash = plan.hash,
            status = status,
            message = message,
            bytesSent = bytesSent,
            blocksSent = blocksSent,
            recoveryMessages = recoveryMessages,
            violations = violations,
            startedAtMs = startedAtMs,
            finishedAtMs = clock(),
            requiresReconnect = requiresReconnect,
        )
        transition(OperationStateMachine.terminalFor(status))
        log?.add("Sideload plan ${plan.id.take(8)} finished: $status - $message")
        return report
    }
}
