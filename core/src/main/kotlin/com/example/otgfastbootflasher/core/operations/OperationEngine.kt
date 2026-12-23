package com.example.otgfastbootflasher.core.operations

import com.example.otgfastbootflasher.core.device.DeviceMode
import com.example.otgfastbootflasher.core.device.DeviceSnapshot
import com.example.otgfastbootflasher.core.fastboot.CancelSignal
import com.example.otgfastbootflasher.core.fastboot.FastbootActivityListener
import com.example.otgfastbootflasher.core.fastboot.FastbootCancelledException
import com.example.otgfastbootflasher.core.fastboot.FastbootClient
import com.example.otgfastbootflasher.core.fastboot.FastbootIdentityReader
import com.example.otgfastbootflasher.core.fastboot.FastbootProtocolException
import com.example.otgfastbootflasher.core.fastboot.FastbootResult
import com.example.otgfastbootflasher.core.firmware.AndroidSparse
import com.example.otgfastbootflasher.core.firmware.PayloadPartitionImageSource
import com.example.otgfastbootflasher.core.firmware.Sha256
import com.example.otgfastbootflasher.core.firmware.VbmetaFormatException
import com.example.otgfastbootflasher.core.firmware.VbmetaPatcher
import com.example.otgfastbootflasher.core.firmware.SparseFormatException
import com.example.otgfastbootflasher.core.logging.OperationLog
import com.example.otgfastbootflasher.core.safety.LiveState
import com.example.otgfastbootflasher.core.safety.SafetyContext
import com.example.otgfastbootflasher.core.safety.SafetyDecision
import com.example.otgfastbootflasher.core.safety.SafetyPolicy
import com.example.otgfastbootflasher.core.safety.Violation
import com.example.otgfastbootflasher.core.safety.ViolationCode
import com.example.otgfastbootflasher.core.transport.TransportDisconnectedException
import com.example.otgfastbootflasher.core.transport.TransportException
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean

/** The current USB connection. [sessionId] changes every time the device is (re)connected. */
interface ConnectionSession {
    val sessionId: Long
    val isConnected: Boolean
}

/** Live events for the UI. Called on the engine's thread; implementations must hop to the UI thread themselves. */
interface EngineListener {
    fun onStepStarted(index: Int, step: OperationStep) {}
    fun onPhase(index: Int, phase: String) {}
    /** Actual bytes moved over USB (or read for verification). Never simulated. */
    fun onProgress(index: Int, bytesDone: Long, bytesTotal: Long) {}
    /** False once cancelling is no longer safe (the destructive command has been sent). */
    fun onCancellableChanged(index: Int, cancellable: Boolean) {}
    fun onDeviceMessage(index: Int, message: String) {}
    fun onStepFinished(index: Int, outcome: StepOutcome) {}
}

data class EngineConfig(
    val rebootDisconnectWaitMs: Long = 4_000,
    val pollMs: Long = 100,
    val sleep: (Long) -> Unit = { Thread.sleep(it) },
    val clock: () -> Long = System::currentTimeMillis,
    /**
     * In userspace FastbootD, images are sent in sparse pieces of at most this size (like `fastboot -S`) when the profile
     * allows chunked downloads, even if the phone would accept more per download. FastbootD runs inside the recovery
     * image with little memory, and a single download of the full limit (256 MiB on the Nord 4) can stall it.
     */
    val fastbootdPieceLimitBytes: Long = 64L * 1024 * 1024,
)

/**
 * Executes an [OperationPlan] one step at a time. Before EVERY destructive step it
 *  1. re-reads the device's identity from the device,
 *  2. asks [SafetyPolicy] for a decision, and
 *  3. for flashes, re-reads and re-hashes the image,
 * and only then sends the command. The first step that is not a verified success stops the sequence.
 *
 * This is the only code in the project able to reach the destructive methods of [FastbootClient].
 */
class OperationEngine(
    private val client: FastbootClient,
    private val reader: FastbootIdentityReader,
    private val session: ConnectionSession,
    private val policy: SafetyPolicy = SafetyPolicy.standard(),
    private val log: OperationLog? = null,
    private val config: EngineConfig = EngineConfig(),
) {
    private val running = AtomicBoolean(false)

    @Volatile
    var state: OperationState = OperationState.IDLE
        private set

    private fun transition(to: OperationState) {
        check(OperationStateMachine.canTransition(state, to)) { "Illegal state change $state -> $to" }
        state = to
    }

    /** Returns the engine to IDLE after the UI has shown the result of a finished run. */
    fun reset() {
        if (state != OperationState.RUNNING) state = OperationState.IDLE
    }

    /** Index of the step being re-run by a resumed run (-1 otherwise). Lets a repeated create step recognise its own earlier success. */
    private var resumingIndex = -1

    /**
     * Runs [ctx]'s plan. With [resume] (from an earlier report's [OperationReport.resume]) the run continues at the step
     * that stopped the earlier run instead of starting over; the same plan hash, phone and mode are required.
     */
    fun execute(ctx: SafetyContext, cancel: CancelSignal, listener: EngineListener = object : EngineListener {}, resume: ResumePoint? = null): OperationReport {
        check(running.compareAndSet(false, true)) { "Another operation is already running" }
        try {
            if (state != OperationState.IDLE) state = OperationState.IDLE // a new run implicitly acknowledges the old result
            transition(OperationState.RUNNING)
            val plan = ctx.plan
            val started = config.clock()
            val outcomes = ArrayList<StepOutcome>()
            var requiresReconnect = false
            log?.add("Plan ${plan.id.take(8)} started: ${plan.steps.size} step(s), hash ${plan.hash.take(12)}")
            plan.describe().forEach { log?.add("  $it") }
            ctx.verified?.snapshot?.let { s ->
                log?.add(
                    "Device before the run: mode=${s.mode}, product=${s.product ?: "?"}, active slot=${s.currentSlot ?: "?"}, " +
                        "bootloader unlocked=${s.unlocked ?: "?"}, max download=${s.maxDownloadSize?.let { "$it bytes" } ?: "?"}, profile=${ctx.profile?.id ?: "(none)"}",
                )
            }

            if (!plan.isExecutable) {
                val msg = "The plan is invalid and was not run: ${plan.problems.joinToString("; ")}"
                log?.add(msg)
                val v = Violation(ViolationCode.INVALID_PLAN, msg)
                plan.steps.forEachIndexed { i, s ->
                    val o = StepOutcome(s, if (i == 0) StepStatus.BLOCKED else StepStatus.SKIPPED, if (i == 0) msg else "Not attempted", violations = if (i == 0) listOf(v) else emptyList())
                    outcomes += o
                }
                if (outcomes.isEmpty()) outcomes += StepOutcome(OperationStep.Reboot(RebootTarget.NORMAL), StepStatus.BLOCKED, msg, violations = listOf(v))
                return finish(plan, outcomes, started, requiresReconnect)
            }

            val startIndex = resume?.nextIndex ?: 0
            if (resume != null) {
                val problem = checkResume(resume, ctx)
                if (problem != null) {
                    log?.add("Resume refused: ${problem.first}")
                    val v = Violation(ViolationCode.INVALID_PLAN, problem.first)
                    // Only keep the finished-steps record when it was valid (the refusal is about the phone or connection).
                    // A record that does not fit this plan is dropped, so the report always shows a BLOCKED step and can
                    // never read as a success.
                    val blockAt = if (problem.second) startIndex else 0
                    if (problem.second) outcomes += resume.priorOutcomes
                    plan.steps.forEachIndexed { i, s ->
                        if (i < outcomes.size) return@forEachIndexed
                        outcomes += StepOutcome(s, if (i == blockAt) StepStatus.BLOCKED else StepStatus.SKIPPED, if (i == blockAt) problem.first else "Not attempted", violations = if (i == blockAt) listOf(v) else emptyList())
                    }
                    return finish(plan, outcomes, started, requiresReconnect, if (problem.second) resume else null)
                }
                log?.add("Resuming plan ${plan.id.take(8)} at step ${startIndex + 1} of ${plan.steps.size} (${startIndex} step(s) already done)")
                outcomes += resume.priorOutcomes
                resumingIndex = startIndex
            } else {
                resumingIndex = -1
            }

            var stop = false
            plan.steps.forEachIndexed { index, step ->
                if (index < startIndex) return@forEachIndexed
                if (stop) {
                    outcomes += StepOutcome(step, StepStatus.SKIPPED, "Not attempted because an earlier step did not succeed")
                    listener.onStepFinished(index, outcomes.last())
                    return@forEachIndexed
                }
                if (cancel.isCancelled()) {
                    outcomes += markRetryable(step, StepOutcome(step, StepStatus.CANCELLED, "Cancelled before this step started; nothing was sent"))
                    listener.onStepFinished(index, outcomes.last())
                    stop = true
                    return@forEachIndexed
                }
                listener.onStepStarted(index, step)
                listener.onCancellableChanged(index, true)
                val stepStartedAt = config.clock()
                var outcome = try {
                    runStep(index, step, ctx, cancel, listener)
                } catch (e: FastbootCancelledException) {
                    requiresReconnect = true
                    StepOutcome(step, StepStatus.CANCELLED, e.message ?: "Cancelled")
                }
                if (outcome.status == StepStatus.UNCONFIRMED || outcome.message.contains("disconnect", ignoreCase = true)) requiresReconnect = true
                outcome = markRetryable(step, outcome)
                // After a reboot the phone is a new device on the bus: whatever was verified before no longer holds.
                if (step is OperationStep.Reboot && outcome.status == StepStatus.SUCCEEDED) requiresReconnect = true
                outcomes += outcome
                listener.onStepFinished(index, outcome)
                log?.add("Step ${index + 1} (${step.canonical().substringBefore('|')}): ${outcome.status} - ${outcome.message} [${config.clock() - stepStartedAt} ms]")
                if (outcome.deviceMessages.isNotEmpty()) log?.add("  Device said: ${outcome.deviceMessages.joinToString(" | ")}")
                if (outcome.status != StepStatus.SUCCEEDED) stop = true
            }
            return finish(plan, outcomes, started, requiresReconnect, resumePointFor(plan, outcomes, ctx))
        } finally {
            if (state == OperationState.RUNNING) state = OperationState.FAILED // unexpected exception: never leave RUNNING
            running.set(false)
        }
    }

    private fun finish(plan: OperationPlan, outcomes: List<StepOutcome>, started: Long, requiresReconnect: Boolean, resume: ResumePoint? = null): OperationReport {
        val report = OperationReport(plan.id, plan.hash, outcomes, started, config.clock(), requiresReconnect, resume)
        transition(OperationStateMachine.terminalFor(report.overall))
        log?.add("Plan ${plan.id.take(8)} finished: ${report.overall}")
        return report
    }

    // ------------------------------------------------------------------ pause / resume

    /** Flash, erase and logical-partition steps can be repeated safely; unlock, slot changes and reboots cannot. */
    private val OperationStep.supportsRetry: Boolean
        get() = when (this) {
            is OperationStep.Flash, is OperationStep.DeleteLogicalPartition, is OperationStep.CreateLogicalPartition,
            is OperationStep.ResizeLogicalPartition, is OperationStep.Erase -> true
            OperationStep.Unlock, is OperationStep.SetActiveSlot, is OperationStep.Reboot -> false
        }

    private fun markRetryable(step: OperationStep, outcome: StepOutcome): StepOutcome {
        val stopped = outcome.status == StepStatus.FAILED || outcome.status == StepStatus.UNCONFIRMED || outcome.status == StepStatus.CANCELLED
        return if (stopped && step.supportsRetry) outcome.copy(retryable = true) else outcome
    }

    /** The first step that did not succeed, if it can be repeated, as a [ResumePoint]. */
    private fun resumePointFor(plan: OperationPlan, outcomes: List<StepOutcome>, ctx: SafetyContext): ResumePoint? {
        val idx = outcomes.indexOfFirst { it.status != StepStatus.SUCCEEDED }
        if (idx < 0 || idx >= plan.steps.size) return null
        val o = outcomes[idx]
        if (!o.retryable) return null
        val snap = ctx.verified?.snapshot ?: return null
        // A reply of FAIL from a phone that is still talking properly leaves the link clean; anything else may leave the phone mid-transfer.
        val clean = (o.status == StepStatus.FAILED && o.message.startsWith("Device reported failure")) ||
            (o.status == StepStatus.CANCELLED && !o.message.contains("reconnect", ignoreCase = true))
        return ResumePoint(
            planHash = plan.hash,
            nextIndex = idx,
            priorOutcomes = outcomes.take(idx),
            failedSessionId = session.sessionId,
            requiresNewSession = !clean,
            serial = snap.serial,
            mode = snap.mode,
            reason = o.message,
        )
    }

    /** Returns (reason, stillResumable) when [resume] may not be used right now, or null when it may. */
    private fun checkResume(resume: ResumePoint, ctx: SafetyContext): Pair<String, Boolean>? {
        val plan = ctx.plan
        if (resume.planHash != plan.hash) return "This stopped run belongs to a different plan; start the plan again from the beginning" to false
        if (resume.nextIndex !in plan.steps.indices) return "The stopped run's position is not part of this plan" to false
        if (resume.priorOutcomes.size != resume.nextIndex || resume.priorOutcomes.any { it.status != StepStatus.SUCCEEDED }) {
            return "The record of the steps already done is inconsistent; start the plan again from the beginning" to false
        }
        if (resume.priorOutcomes.indices.any { resume.priorOutcomes[it].step.canonical() != plan.steps[it].canonical() }) {
            return "The steps already done do not match this plan; start the plan again from the beginning" to false
        }
        val snap = ctx.verified?.snapshot
            ?: return "The phone must be verified again before resuming" to true
        if (resume.requiresNewSession && session.sessionId == resume.failedSessionId) {
            return "The connection broke mid-transfer. Unplug and re-plug the cable (try another cable or port), let the phone reconnect, verify it, then resume" to true
        }
        if (resume.serial != null && snap.serial != null && resume.serial != snap.serial) {
            return "This is a different phone than the one the stopped run was started on; resuming is refused" to true
        }
        if (snap.mode != resume.mode) {
            return "The phone is in ${snap.mode} but the stopped step needs ${resume.mode}; put it back in that mode first" to true
        }
        return null
    }

    // ------------------------------------------------------------------ one step

    private fun runStep(index: Int, step: OperationStep, ctx: SafetyContext, cancel: CancelSignal, listener: EngineListener): StepOutcome {
        if (!session.isConnected) {
            return StepOutcome(step, StepStatus.FAILED, "Device disconnected before this step; sequence stopped")
        }
        if (step is OperationStep.Reboot) return runReboot(index, step, listener)

        // 1. Fresh identity read, immediately before the step.
        listener.onPhase(index, "Re-checking device identity")
        val live: DeviceSnapshot? = readIdentityOrNull()
        // 2. Policy decision.
        val decision = policy.evaluate(step, ctx, LiveState(live, session.sessionId, session.isConnected))
        if (decision is SafetyDecision.Refused) {
            log?.add("REFUSED ${step.canonical().substringBefore('|')}: ${decision.summary()}")
            return StepOutcome(step, StepStatus.BLOCKED, "Refused by safety policy: ${decision.summary()}", violations = decision.violations)
        }
        val verified = ctx.verified ?: return StepOutcome(step, StepStatus.BLOCKED, "Refused: identity not verified")

        val deviceMessages = ArrayList<String>()
        var pointOfNoReturn = false
        val fbListener = object : FastbootActivityListener {
            override fun onInfo(message: String) { deviceMessages += message; listener.onDeviceMessage(index, message) }
            override fun onTransfer(bytesDone: Long, bytesTotal: Long) = listener.onProgress(index, bytesDone, bytesTotal)
            override fun onPointOfNoReturn() { pointOfNoReturn = true; listener.onCancellableChanged(index, false) }
        }
        try {
            val result: FastbootResult = when (step) {
                is OperationStep.Flash -> {
                    val image = ctx.pkg?.image(step.imageName)
                        ?: return StepOutcome(step, StepStatus.BLOCKED, "Refused: image not in package")
                    try {
                        // 3. Re-read and re-hash the image right before sending it (for payload.bin sources, this stages only this partition).
                        listener.onPhase(index, "Verifying image ${image.name}")
                        val (hash, bytes) = try {
                            image.source.open().use { Sha256.digest(it) { d -> listener.onProgress(index, d, step.imageSize) } }
                        } catch (e: IOException) {
                            return StepOutcome(step, StepStatus.BLOCKED, "Refused: image cannot be read: ${e.message}",
                                violations = listOf(Violation(ViolationCode.IMAGE_CORRUPT, "Image cannot be read: ${e.message}")))
                        }
                        if (hash != step.imageSha256 || bytes != step.imageSize) {
                            return StepOutcome(step, StepStatus.BLOCKED, "Refused: the image changed since it was verified",
                                violations = listOf(Violation(ViolationCode.IMAGE_CHANGED, "Image content differs from the confirmed plan")))
                        }
                        if (cancel.isCancelled()) return StepOutcome(step, StepStatus.CANCELLED, "Cancelled before sending; nothing was written")
                        val effectiveSource = if (step.disableVerity || step.disableVerification) {
                            val flagsText = VbmetaPatcher.formatFlags(step.disableVerity, step.disableVerification)
                            listener.onPhase(index, "Patching AVB0 header ($flagsText) for '${step.partition}'")
                            log?.add("Patching AVB0 header in memory ($flagsText) for '${step.partition}'")
                            try {
                                VbmetaPatcher.patchSource(step.partition, image.source, step.disableVerity, step.disableVerification)
                            } catch (e: VbmetaFormatException) {
                                return StepOutcome(
                                    step,
                                    StepStatus.BLOCKED,
                                    "Refused: ${e.message}",
                                    violations = listOf(Violation(ViolationCode.IMAGE_CORRUPT, e.message ?: "Invalid vbmeta image")),
                                )
                            }
                        } else {
                            image.source
                        }
                        val maxDownload = live?.maxDownloadSize ?: verified.snapshot.maxDownloadSize
                        val mode = live?.mode ?: verified.snapshot.mode
                        val capped = maxDownload != null && mode == DeviceMode.FASTBOOTD && ctx.profile?.allowChunkedDownload == true &&
                            config.fastbootdPieceLimitBytes in 4096..maxDownload
                        val pieceLimit = if (capped) config.fastbootdPieceLimitBytes else maxDownload
                        if (maxDownload != null && pieceLimit != null && step.imageSize > pieceLimit) {
                            // The policy has already checked that the profile allows pieces. Plan them BEFORE anything is sent.
                            listener.onPhase(index, "Planning how to send ${image.name} in pieces")
                            val plan = try {
                                AndroidSparse.plan(effectiveSource, pieceLimit)
                            } catch (e: SparseFormatException) {
                                if (capped && step.imageSize <= maxDownload) null // cannot be split, but it fits in one download: send it whole
                                else return StepOutcome(step, StepStatus.BLOCKED, "Refused: this image cannot be split safely: ${e.message}",
                                    violations = listOf(Violation(ViolationCode.IMAGE_TOO_LARGE, "Image cannot be split into pieces: ${e.message}")))
                            } catch (e: IOException) {
                                return StepOutcome(step, StepStatus.BLOCKED, "Refused: image cannot be read: ${e.message}",
                                    violations = listOf(Violation(ViolationCode.IMAGE_CORRUPT, "Image cannot be read: ${e.message}")))
                            }
                            if (cancel.isCancelled()) return StepOutcome(step, StepStatus.CANCELLED, "Cancelled before sending; nothing was written")
                            if (plan == null) {
                                listener.onPhase(index, "Sending image to partition '${step.partition}'")
                                effectiveSource.open().use { client.flashUnchecked(step.partition, effectiveSource.size, it, cancel, fbListener) }
                            } else {
                                listener.onPhase(index, "Sending ${image.name} to partition '${step.partition}' in ${plan.pieces.size} pieces")
                                log?.add("Chunked flash of '${step.partition}': ${plan.pieces.size} pieces of at most $pieceLimit bytes, ${plan.totalBytes} bytes in total" + (if (capped) " (FastbootD piece cap)" else ""))
                                effectiveSource.open().use { client.flashSparseUnchecked(step.partition, plan, it, cancel, fbListener) }
                            }
                        } else {
                            listener.onPhase(index, "Sending image to partition '${step.partition}'")
                            effectiveSource.open().use { client.flashUnchecked(step.partition, effectiveSource.size, it, cancel, fbListener) }
                        }
                    } finally {
                        (image.source as? PayloadPartitionImageSource)?.evictStaged()
                    }
                }
                is OperationStep.DeleteLogicalPartition -> {
                    listener.onPhase(index, "Deleting logical partition '${step.partition}'")
                    client.deleteLogicalPartitionUnchecked(step.partition, fbListener)
                }
                is OperationStep.CreateLogicalPartition -> {
                    if (index == resumingIndex) {
                        // This step was already sent before the run stopped. If the phone now shows it at the exact size, it worked.
                        val existing = try { SuperSpace.parseSize(client.getVar("partition-size:${step.partition}")) } catch (_: FastbootProtocolException) { null }
                        if (existing == step.sizeBytes) {
                            return StepOutcome(step, StepStatus.SUCCEEDED, "Logical partition already exists at the exact size (the step had finished before the run stopped)")
                        }
                    }
                    listener.onPhase(index, "Creating logical partition '${step.partition}' (${step.sizeBytes} bytes)")
                    client.createLogicalPartitionUnchecked(step.partition, step.sizeBytes, fbListener)
                }
                is OperationStep.ResizeLogicalPartition -> {
                    listener.onPhase(index, "Resizing logical partition '${step.partition}' (${step.sizeBytes} bytes)")
                    client.resizeLogicalPartitionUnchecked(step.partition, step.sizeBytes, fbListener)
                }
                is OperationStep.Erase -> {
                    listener.onPhase(index, "Erasing '${step.partition}'")
                    client.eraseUnchecked(step.partition, fbListener)
                }
                OperationStep.Unlock -> {
                    listener.onPhase(index, "Requesting bootloader unlock (confirm on the phone yourself)")
                    client.unlockUnchecked(fbListener)
                }
                is OperationStep.SetActiveSlot -> {
                    listener.onPhase(index, "Setting active slot '${step.slot}'")
                    client.setActiveSlotUnchecked(step.slot, fbListener)
                }
                is OperationStep.Reboot -> error("handled above")
            }
            return when (result) {
                is FastbootResult.Failed ->
                    StepOutcome(step, StepStatus.FAILED, "Device reported failure: ${result.message}", result.infos + deviceMessages)
                is FastbootResult.Okay -> postCheck(index, step, verified.snapshot, result, listener)
            }
        } catch (e: FastbootCancelledException) {
            throw e
        } catch (e: TransportException) {
            return interrupted(step, pointOfNoReturn, e is TransportDisconnectedException, e.message, deviceMessages)
        } catch (e: FastbootProtocolException) {
            return interrupted(step, pointOfNoReturn, false, "Unexpected response from the device: ${e.message}", deviceMessages)
        } catch (e: IOException) {
            return interrupted(step, pointOfNoReturn, false, "Image read error: ${e.message}", deviceMessages)
        }
    }

    private fun interrupted(step: OperationStep, pastPoint: Boolean, disconnected: Boolean, detail: String?, infos: List<String>): StepOutcome {
        val what = if (disconnected) "Device disconnected" else "Communication error"
        return if (pastPoint) {
            StepOutcome(step, StepStatus.UNCONFIRMED, "$what after the command was sent ($detail). The result is unknown - reconnect and check the device before doing anything else.", infos)
        } else {
            StepOutcome(step, StepStatus.FAILED, "$what before the command was sent ($detail). No change should have been made; the sequence was stopped.", infos)
        }
    }

    /** After an OKAY: verify the device is still the same one and, where possible, that the intended state is visible. */
    private fun postCheck(index: Int, step: OperationStep, verified: DeviceSnapshot, ok: FastbootResult.Okay, listener: EngineListener): StepOutcome {
        listener.onPhase(index, "Checking the device after the operation")
        val after = readIdentityOrNull()
        val infos = ok.infos
        if (after == null) {
            val extra = if (step == OperationStep.Unlock) " (unlocking normally wipes and reboots the phone)" else ""
            return StepOutcome(step, StepStatus.UNCONFIRMED, "The device acknowledged the command but could not be re-checked afterwards$extra. Check the phone and reconnect.", infos)
        }
        if (!after.identityMatches(verified)) {
            return StepOutcome(step, StepStatus.UNCONFIRMED, "The device acknowledged the command but now reports a different identity (product '${after.product}'); stopping.", infos)
        }
        return when (step) {
            OperationStep.Unlock ->
                if (after.unlocked == true) StepOutcome(step, StepStatus.SUCCEEDED, "Bootloader reports unlocked", infos)
                else StepOutcome(step, StepStatus.UNCONFIRMED, "The device acknowledged the command but does not report an unlocked bootloader", infos)
            is OperationStep.SetActiveSlot ->
                if (after.currentSlot == step.slot) StepOutcome(step, StepStatus.SUCCEEDED, "Active slot is now '${step.slot}'", infos)
                else StepOutcome(step, StepStatus.UNCONFIRMED, "The device acknowledged the command but reports slot '${after.currentSlot}'", infos)
            is OperationStep.Flash ->
                StepOutcome(step, StepStatus.SUCCEEDED, "Device acknowledged the flash (OKAY) and is still the verified device. Fastboot cannot read the partition back, so the written data itself was not re-checked.", infos)
            is OperationStep.DeleteLogicalPartition ->
                StepOutcome(step, StepStatus.SUCCEEDED, "Device acknowledged logical partition delete (${ok.message.ifBlank { "OKAY" }}) and is still the verified device", infos)
            is OperationStep.CreateLogicalPartition ->
                StepOutcome(step, StepStatus.SUCCEEDED, "Device acknowledged logical partition create (OKAY) and is still the verified device", infos)
            is OperationStep.ResizeLogicalPartition ->
                StepOutcome(step, StepStatus.SUCCEEDED, "Device acknowledged logical partition resize (OKAY) and is still the verified device", infos)
            is OperationStep.Erase ->
                StepOutcome(step, StepStatus.SUCCEEDED, "Device acknowledged the erase (OKAY) and is still the verified device", infos)
            is OperationStep.Reboot -> StepOutcome(step, StepStatus.SUCCEEDED, "OK", infos)
        }
    }

    private fun runReboot(index: Int, step: OperationStep.Reboot, listener: EngineListener): StepOutcome {
        listener.onPhase(index, "Sending reboot")
        val result = try {
            when (step.target) {
                RebootTarget.NORMAL -> client.reboot()
                RebootTarget.BOOTLOADER -> client.rebootBootloader()
                RebootTarget.FASTBOOTD -> client.rebootFastbootd()
                RebootTarget.RECOVERY, RebootTarget.SIDELOAD -> client.rebootRecovery()
            }
        } catch (e: TransportDisconnectedException) {
            return StepOutcome(step, StepStatus.UNCONFIRMED, "The device disconnected before acknowledging the reboot; it probably rebooted but this was not confirmed")
        } catch (e: TransportException) {
            return StepOutcome(step, StepStatus.FAILED, "Reboot failed: ${e.message}")
        } catch (e: FastbootProtocolException) {
            return StepOutcome(step, StepStatus.FAILED, "Unexpected response to reboot: ${e.message}")
        }
        if (result is FastbootResult.Failed) {
            return StepOutcome(step, StepStatus.FAILED, "Device refused the reboot: ${result.message}", result.infos)
        }
        // Post-check: a rebooting device leaves the bus. Wait for that instead of assuming it.
        var waited = 0L
        while (session.isConnected && waited < config.rebootDisconnectWaitMs) {
            config.sleep(config.pollMs)
            waited += config.pollMs
        }
        return if (session.isConnected) {
            StepOutcome(step, StepStatus.UNCONFIRMED, "The device acknowledged the reboot but is still connected after ${config.rebootDisconnectWaitMs} ms", result.infos)
        } else {
            StepOutcome(step, StepStatus.SUCCEEDED, "Device acknowledged the reboot and left the USB bus; it must be reconnected and verified again", result.infos)
        }
    }

    private fun readIdentityOrNull(): DeviceSnapshot? = try {
        reader.read(session.sessionId)
    } catch (_: TransportException) {
        null
    } catch (_: FastbootProtocolException) {
        null
    }
}
