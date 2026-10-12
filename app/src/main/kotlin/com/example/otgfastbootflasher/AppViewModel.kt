package com.example.otgfastbootflasher

import android.app.Application
import android.net.Uri
import android.os.SystemClock
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.otgfastbootflasher.core.adb.AdbClient
import com.example.otgfastbootflasher.core.adb.AdbConnectResult
import com.example.otgfastbootflasher.core.adb.AdbRebootResult
import com.example.otgfastbootflasher.core.device.DeviceMode
import com.example.otgfastbootflasher.core.device.DeviceProfile
import com.example.otgfastbootflasher.core.device.DeviceSnapshot
import com.example.otgfastbootflasher.core.device.ProfileFormatException
import com.example.otgfastbootflasher.core.fastboot.CancelSignal
import com.example.otgfastbootflasher.core.fastboot.FastbootClient
import com.example.otgfastbootflasher.core.fastboot.FastbootIdentityReader
import com.example.otgfastbootflasher.core.firmware.BoundedIo
import com.example.otgfastbootflasher.core.firmware.ChecksumReference
import com.example.otgfastbootflasher.core.firmware.ChecksumState
import com.example.otgfastbootflasher.core.firmware.FirmwarePackage
import com.example.otgfastbootflasher.core.logging.OperationLog
import com.example.otgfastbootflasher.core.logging.Redactor
import com.example.otgfastbootflasher.core.operations.ConnectionSession
import com.example.otgfastbootflasher.core.operations.EngineListener
import com.example.otgfastbootflasher.core.operations.OperationEngine
import com.example.otgfastbootflasher.core.operations.OperationPlan
import com.example.otgfastbootflasher.core.operations.OperationReport
import com.example.otgfastbootflasher.core.operations.OperationStep
import com.example.otgfastbootflasher.core.operations.RebootTarget
import com.example.otgfastbootflasher.core.safety.Approvals
import com.example.otgfastbootflasher.core.safety.IdentityVerdict
import com.example.otgfastbootflasher.core.safety.IdentityVerifier
import com.example.otgfastbootflasher.core.safety.LiveState
import com.example.otgfastbootflasher.core.safety.SafetyConfig
import com.example.otgfastbootflasher.core.safety.SafetyContext
import com.example.otgfastbootflasher.core.safety.SafetyDecision
import com.example.otgfastbootflasher.core.safety.SafetyPolicy
import com.example.otgfastbootflasher.core.safety.VerifiedIdentity
import com.example.otgfastbootflasher.core.usb.InterfaceKind
import com.example.otgfastbootflasher.data.AdbKeyStore
import com.example.otgfastbootflasher.data.HistoryEntry
import com.example.otgfastbootflasher.data.HistoryStore
import com.example.otgfastbootflasher.data.ProfileStore
import com.example.otgfastbootflasher.firmware.FirmwareImporter
import com.example.otgfastbootflasher.firmware.ImportException
import com.example.otgfastbootflasher.usb.OpenResult
import com.example.otgfastbootflasher.usb.UsbCandidate
import com.example.otgfastbootflasher.usb.UsbController
import com.example.otgfastbootflasher.usb.UsbScan
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

enum class LinkKind { NONE, FASTBOOT, ADB }
enum class PlanKind { FLASH, ERASE, UNLOCK, SLOT, REBOOT }

class FlashRow(val imageName: String, val size: Long, initialPartition: String) {
    /** Nothing is selected by default: packages are never flashed blindly. */
    var include by mutableStateOf(false)
    var partition by mutableStateOf(initialPartition)
}

/** The user's manual confirmation of the target product and partitions, captured at the moment they ticked the box. */
data class ManualConfirm(val product: String, val partitions: Set<String>)

class PreflightLine(val step: String, val decision: SafetyDecision)

class AppViewModel(private val app: Application) : AndroidViewModel(app) {

    // ------------------------------------------------------------------ collaborators
    private val usb = UsbController(app)
    private val importer = FirmwareImporter(app)
    private val profileStore = ProfileStore(app)
    private val historyStore = HistoryStore(app)
    private val adbKeys = AdbKeyStore(app)
    private val prefs = app.getSharedPreferences("settings", 0)

    /** ALL USB traffic runs on this one thread, so commands can never interleave. */
    private val io: CoroutineDispatcher = Executors.newSingleThreadExecutor { r -> Thread(r, "usb-io") }.asCoroutineDispatcher()

    val log = OperationLog(redactor = { Redactor(listOfNotNull(snapshot?.serial)) })
    val consoleLines = mutableStateListOf<String>()

    // ------------------------------------------------------------------ connection state
    var linkKind by mutableStateOf(LinkKind.NONE); private set
    var linkLabel by mutableStateOf(""); private set
    /** True while a USB permission request or connection handshake is in progress. */
    var connecting by mutableStateOf(false); private set
    var usbScan by mutableStateOf(UsbScan(emptyList(), emptyList())); private set
    var statusMessage by mutableStateOf<String?>(null); private set
    var errorMessage by mutableStateOf<String?>(null)
    var snapshot by mutableStateOf<DeviceSnapshot?>(null); private set
    var adbProps by mutableStateOf<Map<String, String>>(emptyMap()); private set
    var adbState by mutableStateOf<String?>(null); private set

    private var opened: OpenResult.Opened? = null
    private var fastboot: FastbootClient? = null
    private var reader: FastbootIdentityReader? = null
    private var adb: AdbClient? = null
    private val sessionCounter = AtomicLong(0)
    @Volatile private var sessionId = 0L
    @Volatile private var verified: VerifiedIdentity? = null

    private val session = object : ConnectionSession {
        override val sessionId: Long get() = this@AppViewModel.sessionId
        override val isConnected: Boolean get() = opened?.transport?.isConnected == true
    }

    // ------------------------------------------------------------------ profiles and identity
    var profiles by mutableStateOf<List<DeviceProfile>>(emptyList()); private set
    var profileErrors by mutableStateOf<List<String>>(emptyList()); private set
    var importedProfileIds by mutableStateOf<Set<String>>(emptySet()); private set
    var selectedProfileId by mutableStateOf<String?>(null)
    var verdict by mutableStateOf<IdentityVerdict?>(null); private set

    val selectedProfile: DeviceProfile? get() = profiles.firstOrNull { it.id == selectedProfileId }

    // ------------------------------------------------------------------ firmware
    var firmware by mutableStateOf<FirmwarePackage?>(null); private set
    var firmwareBusy by mutableStateOf<String?>(null); private set
    var firmwareProgress by mutableStateOf<Pair<Long, Long>?>(null); private set
    var firmwareError by mutableStateOf<String?>(null); private set
    var checksumInput by mutableStateOf("")

    val checksumInputInvalid: Boolean get() = checksumInput.isNotBlank() && ChecksumReference.parse(checksumInput) == null

    /** Compared only when the user supplied a reference and the package has a hash that reference can describe. */
    val checksumState: ChecksumState
        get() {
            val ref = ChecksumReference.parse(checksumInput) ?: return ChecksumState.NOT_PROVIDED
            val hash = firmware?.packageSha256 ?: return ChecksumState.NOT_PROVIDED
            return ref.compare(hash)
        }

    // ------------------------------------------------------------------ settings
    var requireChecksum by mutableStateOf(prefs.getBoolean("requireChecksum", true)); private set
    var revealSerial by mutableStateOf(false)

    fun updateRequireChecksum(value: Boolean) {
        requireChecksum = value
        prefs.edit().putBoolean("requireChecksum", value).apply()
    }

    // ------------------------------------------------------------------ plan draft and confirmations
    var planKind by mutableStateOf(PlanKind.FLASH)
    val flashRows = mutableStateListOf<FlashRow>()
    var rebootAfterFlash by mutableStateOf(false)
    var erasePartition by mutableStateOf("")
    var slotInput by mutableStateOf("")
    var rebootTarget by mutableStateOf(RebootTarget.NORMAL)

    var manualConfirm by mutableStateOf<ManualConfirm?>(null); private set
    var eraseConfirm by mutableStateOf<Set<String>>(emptySet()); private set
    var backupConfirmed by mutableStateOf(false); private set
    var unlockConfirmProduct by mutableStateOf<String?>(null); private set
    var preflight by mutableStateOf<List<PreflightLine>?>(null); private set

    // ------------------------------------------------------------------ run state
    var running by mutableStateOf(false); private set
    var runTitle by mutableStateOf(""); private set
    var phase by mutableStateOf(""); private set
    var progress by mutableStateOf<Pair<Long, Long>?>(null); private set
    var cancellable by mutableStateOf(false); private set
    var lastReport by mutableStateOf<OperationReport?>(null); private set
    var needReconnect by mutableStateOf(false); private set
    val history = mutableStateListOf<HistoryEntry>()
    private val cancelFlag = AtomicBoolean(false)
    private var lastProgressMs = 0L

    init {
        log.addListener { line -> postUi { consoleLines.add(line.text); while (consoleLines.size > MAX_CONSOLE_LINES) consoleLines.removeAt(0) } }
        usb.onChanged = { refreshUsb() }
        usb.onDetached = { name -> handleDetached(name) }
        usb.start()
        refreshUsb()
        reloadProfiles()
        viewModelScope.launch(Dispatchers.IO) {
            val saved = historyStore.load()
            importer.clearTemporaryFiles()
            postUi { history.addAll(0, saved) }
        }
    }

    override fun onCleared() {
        usb.stop()
        try { opened?.transport?.close() } catch (_: Exception) { }
        (io as? java.io.Closeable)?.close()
        importer.clearTemporaryFiles()
    }

    private fun postUi(block: () -> Unit) {
        viewModelScope.launch(Dispatchers.Main.immediate) { block() }
    }

    // ================================================================== USB

    fun refreshUsb() {
        usbScan = usb.scan()
    }

    fun connect(candidate: UsbCandidate) {
        if (running) { errorMessage = "An operation is running; wait for it to finish."; return }
        if (connecting) { errorMessage = "A USB connection request is already in progress."; return }
        connecting = true
        viewModelScope.launch {
            try {
                errorMessage = null
                statusMessage = "Waiting for Android's USB permission prompt..."
                val granted = try {
                    usb.ensurePermission(candidate.device)
                } catch (e: Exception) {
                    errorMessage = "Could not request USB permission: ${e.message ?: e.javaClass.simpleName}"
                    return@launch
                }
                if (!granted) {
                    errorMessage = "USB permission was denied. Unplug and reconnect the phone, then allow access."
                    return@launch
                }
                if (candidate.kind == InterfaceKind.ADB) statusMessage = "Look at the phone: approve the USB debugging prompt if it appears."
                else statusMessage = "Opening the device..."
                val problem = try {
                    withContext(io) { openLink(candidate) }
                } catch (e: Exception) {
                    // Anything unexpected (key storage, security exception, ...): release whatever was half-opened.
                    try { withContext(io) { closeLink("Open failed") } } catch (_: Exception) { }
                    "Could not open the device: ${e.message ?: e.javaClass.simpleName}"
                }
                if (problem != null) errorMessage = problem
            } finally {
                statusMessage = null
                connecting = false
            }
        }
    }

    fun disconnect() {
        if (running) { errorMessage = "An operation is running; it cannot be interrupted safely from here."; return }
        viewModelScope.launch(io) { closeLink("Disconnected by user") }
    }

    private fun handleDetached(name: String) {
        val current = opened ?: return
        if (current.candidate.device.deviceName != name) return
        // Queued behind any running operation on the single USB thread; the operation itself will see the disconnect.
        viewModelScope.launch(io) { closeLink("The USB device was unplugged or rebooted") }
    }

    /** Runs on the USB thread. Returns an error message, or null on success. */
    private fun openLink(c: UsbCandidate): String? {
        closeLink("Switching connection")
        val result = usb.open(c)
        if (result is OpenResult.Failed) return result.reason
        val ok = result as OpenResult.Opened
        val sid = sessionCounter.incrementAndGet()
        sessionId = sid
        opened = ok
        log.add("Connected: ${c.label} (connection #$sid)")
        when (c.kind) {
            InterfaceKind.FASTBOOT -> {
                val client = FastbootClient(ok.transport)
                fastboot = client
                reader = FastbootIdentityReader(client)
                postUi { linkKind = LinkKind.FASTBOOT; linkLabel = c.label; verdict = null }
                refreshSnapshotBlocking()
            }
            InterfaceKind.ADB -> {
                val key = adbKeys.loadOrCreate()
                val client = AdbClient(ok.transport, key)
                when (val r = client.connect()) {
                    is AdbConnectResult.Connected -> {
                        adb = client
                        val props = r.properties.toMutableMap()
                        try { props.putAll(client.readDiagnosticProperties()) } catch (e: Exception) { log.add("ADB property query failed: ${e.message}") }
                        postUi { linkKind = LinkKind.ADB; linkLabel = c.label; adbProps = props; adbState = "Connected and authorised"; snapshot = null; verdict = null }
                    }
                    is AdbConnectResult.Unauthorized -> {
                        closeLink("ADB not authorised")
                        return r.reason
                    }
                    is AdbConnectResult.Failed -> {
                        closeLink("ADB connection failed")
                        return r.reason
                    }
                }
            }
        }
        return null
    }

    /** Runs on the USB thread. */
    private fun closeLink(reason: String) {
        val had = opened != null
        try { opened?.transport?.close() } catch (_: Exception) { }
        opened = null; fastboot = null; reader = null; adb = null
        verified = null
        if (had) log.add(reason)
        postUi {
            linkKind = LinkKind.NONE; linkLabel = ""; snapshot = null; verdict = null; adbProps = emptyMap(); adbState = null
            preflight = null
            refreshUsb()
        }
    }

    // ================================================================== read-only Fastboot / ADB

    fun refreshInfo() {
        viewModelScope.launch(io) { refreshSnapshotBlocking() }
    }

    private fun refreshSnapshotBlocking() {
        val r = reader ?: return
        try {
            val snap = r.read(sessionId, includeAllVars = true)
            postUi { snapshot = snap }
            log.add("Read device info: mode=${snap.mode}, product=${snap.product ?: "(none)"}, consistent=${snap.consistent}")
        } catch (e: Exception) {
            log.add("Could not read device info: ${e.message}")
            postUi { errorMessage = "Could not read device info: ${e.message}" }
        }
    }

    fun adbReboot(target: RebootTarget) {
        val client = adb ?: return
        viewModelScope.launch(io) {
            val text = try {
                when (val r = client.reboot(target)) {
                    AdbRebootResult.Accepted -> "The phone accepted the reboot request."
                    AdbRebootResult.Unconfirmed -> "The phone disconnected before confirming; it probably rebooted."
                    is AdbRebootResult.Failed -> "Reboot failed: ${r.reason}"
                }
            } catch (e: Exception) {
                "Reboot failed: ${e.message ?: e.javaClass.simpleName}"
            }
            log.add("ADB reboot (${target.name.lowercase()}): $text")
            postUi { adbState = text }
        }
    }

    // ================================================================== identity verification

    fun verifyIdentity() {
        val profile = selectedProfile
        viewModelScope.launch(io) {
            val r = reader ?: return@launch
            try {
                val snap = r.read(sessionId, includeAllVars = true)
                val v = IdentityVerifier.verify(snap, profile)
                verified = (v as? IdentityVerdict.Verified)?.identity
                postUi { snapshot = snap; verdict = v }
                log.add("Identity check against '${profile?.id ?: "(no profile)"}': ${if (v is IdentityVerdict.Verified) "VERIFIED" else "NOT verified"}")
            } catch (e: Exception) {
                log.add("Identity check failed: ${e.message}")
                postUi { errorMessage = "Identity check failed: ${e.message}" }
            }
        }
    }

    // ================================================================== firmware

    fun importImage(uri: Uri) = importFirmware { cb -> importer.loadImage(uri, cb) }
    fun importZip(uri: Uri) = importFirmware { cb -> importer.loadZip(uri, cb) }
    fun importFolder(uri: Uri) = importFirmware { cb -> importer.loadDirectory(uri, cb) }

    private fun importFirmware(block: (progress: (String, Long, Long) -> Unit) -> FirmwarePackage) {
        if (running) { errorMessage = "An operation is running."; return }
        viewModelScope.launch {
            firmwareError = null
            firmwareBusy = "Reading..."
            firmwareProgress = null
            // A new import replaces the current package (the old temporary copy may be deleted), so drop it first
            // rather than leaving a package whose file is gone.
            firmware = null
            flashRows.clear()
            clearConfirmations()
            try {
                val pkg = withContext(Dispatchers.IO) {
                    block { what, done, total ->
                        val now = SystemClock.elapsedRealtime()
                        if (now - lastProgressMs >= 100 || done == total) {
                            lastProgressMs = now
                            postUi { firmwareBusy = what; firmwareProgress = done to total }
                        }
                    }
                }
                firmware = pkg
                resetPlanDraft(pkg)
                log.add("Loaded firmware '${pkg.label}': ${pkg.images.size} image(s), ${pkg.problems.count { it.blocking }} blocking problem(s)")
            } catch (e: ImportException) {
                firmwareError = e.message
            } catch (e: Exception) {
                firmwareError = "Could not read the selection: ${e.message}"
            } finally {
                firmwareBusy = null
                firmwareProgress = null
            }
        }
    }

    fun clearFirmware() {
        firmware = null
        flashRows.clear()
        clearConfirmations()
        importer.clearTemporaryFiles()
    }

    fun temporaryBytes(): Long = importer.temporaryBytes()
    fun clearTemporaryFiles() = importer.clearTemporaryFiles()

    // ================================================================== plan

    private fun resetPlanDraft(pkg: FirmwarePackage) {
        flashRows.clear()
        pkg.images.forEach { flashRows.add(FlashRow(it.name, it.size, it.suggestedPartition.orEmpty())) }
        clearConfirmations()
    }

    private fun clearConfirmations() {
        manualConfirm = null; eraseConfirm = emptySet(); backupConfirmed = false; unlockConfirmProduct = null; preflight = null
    }

    fun selectPlanKind(kind: PlanKind) {
        planKind = kind
        clearConfirmations()
    }

    /** Builds the plan from the current draft. The plan may be invalid; [OperationPlan.problems] says why. */
    fun currentPlan(): OperationPlan {
        val pkg = firmware
        val steps: List<OperationStep> = when (planKind) {
            PlanKind.FLASH -> {
                val flashes = flashRows.filter { it.include }.map { r ->
                    val img = pkg?.image(r.imageName)
                    OperationStep.Flash(r.partition.trim(), r.imageName, img?.size ?: 0L, img?.sha256.orEmpty())
                }
                if (rebootAfterFlash && flashes.isNotEmpty()) flashes + OperationStep.Reboot(RebootTarget.NORMAL) else flashes
            }
            PlanKind.ERASE -> if (erasePartition.isBlank()) emptyList() else listOf(OperationStep.Erase(erasePartition.trim()))
            PlanKind.UNLOCK -> listOf(OperationStep.Unlock)
            PlanKind.SLOT -> if (slotInput.isBlank()) emptyList() else listOf(OperationStep.SetActiveSlot(slotInput.trim()))
            PlanKind.REBOOT -> listOf(OperationStep.Reboot(rebootTarget))
        }
        return OperationPlan.create(steps, selectedProfileId, if (planKind == PlanKind.FLASH) pkg?.label else null)
    }

    private fun flashPartitions(plan: OperationPlan): Set<String> = plan.steps.filterIsInstance<OperationStep.Flash>().map { it.partition }.toSet()

    fun setManualConfirm(on: Boolean, plan: OperationPlan) {
        val product = snapshot?.product
        manualConfirm = if (on && product != null) ManualConfirm(product, flashPartitions(plan)) else null
    }

    fun manualConfirmActive(plan: OperationPlan): Boolean {
        val m = manualConfirm ?: return false
        return m.product == snapshot?.product && m.partitions == flashPartitions(plan)
    }

    fun setEraseConfirm(on: Boolean, plan: OperationPlan) {
        eraseConfirm = if (on) plan.steps.filterIsInstance<OperationStep.Erase>().map { it.partition }.toSet() else emptySet()
    }

    fun eraseConfirmActive(plan: OperationPlan): Boolean {
        val parts = plan.steps.filterIsInstance<OperationStep.Erase>().map { it.partition }.toSet()
        return parts.isNotEmpty() && eraseConfirm == parts
    }

    fun confirmBackup(on: Boolean) { backupConfirmed = on }
    fun setUnlockDeviceConfirm(on: Boolean) { unlockConfirmProduct = if (on) snapshot?.product else null }
    fun unlockDeviceConfirmActive(): Boolean = unlockConfirmProduct != null && unlockConfirmProduct == snapshot?.product

    private fun approvals(planHash: String?): Approvals = Approvals(
        confirmedPlanHash = planHash,
        eraseConfirmedPartitions = eraseConfirm,
        unlockBackupConfirmed = backupConfirmed,
        unlockConfirmedForProduct = unlockConfirmProduct,
        manualTargetProduct = manualConfirm?.product,
        manualPartitions = manualConfirm?.partitions ?: emptySet(),
    )

    private fun policy() = SafetyPolicy.standard(SafetyConfig(requireTrustedChecksum = requireChecksum))

    /** Dry run: asks the safety policy about every destructive step using a fresh device reading. Sends nothing destructive. */
    fun runPreflight(plan: OperationPlan) {
        val profile = selectedProfile
        val pkg = firmware
        val v = verified
        val checksum = checksumState
        val approvals = approvals(plan.hash) // the final "Run" confirmation supplies the plan approval
        viewModelScope.launch(io) {
            val r = reader
            val snap = try { r?.read(sessionId) } catch (e: Exception) { null }
            val ctx = SafetyContext(plan, profile, v, pkg, checksum, approvals)
            val live = LiveState(snap, sessionId, session.isConnected)
            val pol = policy()
            val lines = plan.steps.filter { it.isDestructive }.map { PreflightLine(it.canonical().substringBefore('|') + " " + it.canonical().substringAfter('|', ""), pol.evaluate(it, ctx, live)) }
            postUi { preflight = lines.ifEmpty { listOf(PreflightLine("(no destructive steps)", SafetyDecision.Allowed)) } }
        }
    }

    // ================================================================== execution

    fun cancel() {
        if (cancellable) cancelFlag.set(true)
    }

    /** The user pressed the final confirmation for [plan]. The engine still re-verifies everything before each step. */
    fun runPlan(plan: OperationPlan) {
        if (running) return
        val fb = fastboot
        val rd = reader
        if (fb == null || rd == null) { errorMessage = "No Fastboot device is connected."; return }
        val profile = selectedProfile
        val pkg = firmware
        val v = verified
        val checksum = checksumState
        val approvals = approvals(plan.hash)
        val title = describePlanTitle(plan)
        running = true
        needReconnect = false
        lastReport = null
        cancelFlag.set(false)
        runTitle = title
        phase = "Starting"
        progress = null
        cancellable = true
        errorMessage = null
        viewModelScope.launch(io) {
            val engine = OperationEngine(fb, rd, session, policy(), log)
            val ctx = SafetyContext(plan, profile, v, pkg, checksum, approvals)
            var report: OperationReport? = null
            var failure: String? = null
            try {
                report = engine.execute(ctx, CancelSignal { cancelFlag.get() }, listener)
            } catch (e: Exception) {
                failure = e.message ?: e.toString()
                log.add("Operation aborted by an unexpected error: $failure")
            }
            val redactor = Redactor(listOfNotNull(snapshot?.serial))
            val entry = HistoryEntry(
                System.currentTimeMillis(), title, report?.overall?.name ?: "ERROR",
                plan.describe().map { redactor.redact(it) } +
                    (report?.outcomes?.map { redactor.redact("${it.step.canonical().substringBefore('|')}: ${it.status} - ${it.message}") } ?: listOf("Error: $failure")),
            )
            verified = null // every new plan needs a fresh verification
            postUi {
                lastReport = report
                needReconnect = report?.requiresReconnect == true
                verdict = null
                running = false
                cancellable = false
                phase = ""
                progress = null
                if (failure != null) errorMessage = "The operation stopped with an error: $failure"
                history.add(entry)
                val toSave = history.toList()
                viewModelScope.launch(Dispatchers.IO) { historyStore.save(toSave) }
                confirmationsAfterRun()
            }
        }
    }

    private fun confirmationsAfterRun() {
        manualConfirm = null; eraseConfirm = emptySet(); backupConfirmed = false; unlockConfirmProduct = null; preflight = null
    }

    private fun describePlanTitle(plan: OperationPlan): String = when {
        plan.steps.any { it is OperationStep.Flash } -> "Flash ${plan.steps.count { it is OperationStep.Flash }} image(s)"
        plan.steps.any { it is OperationStep.Erase } -> "Erase partition"
        plan.steps.any { it is OperationStep.Unlock } -> "Unlock bootloader"
        plan.steps.any { it is OperationStep.SetActiveSlot } -> "Change active slot"
        else -> "Reboot"
    }

    private val listener = object : EngineListener {
        override fun onStepStarted(index: Int, step: OperationStep) = postUi { phase = "Step ${index + 1}: ${step.canonical().substringBefore('|')}"; progress = null }
        override fun onPhase(index: Int, phase: String) = postUi { this@AppViewModel.phase = phase }
        override fun onProgress(index: Int, bytesDone: Long, bytesTotal: Long) {
            val now = SystemClock.elapsedRealtime()
            if (now - lastProgressMs >= 100 || bytesDone == bytesTotal) {
                lastProgressMs = now
                postUi { progress = bytesDone to bytesTotal }
            }
        }
        override fun onCancellableChanged(index: Int, cancellable: Boolean) = postUi { this@AppViewModel.cancellable = cancellable }
        override fun onDeviceMessage(index: Int, message: String) { log.add("device: $message") }
    }

    // ================================================================== profiles, history, export

    fun reloadProfiles() {
        val r = profileStore.load()
        profiles = r.profiles
        profileErrors = r.errors
        importedProfileIds = r.profiles.map { it.id }.filter { profileStore.isImported(it) }.toSet()
        if (selectedProfileId == null || r.profiles.none { it.id == selectedProfileId }) selectedProfileId = r.profiles.firstOrNull()?.id
    }

    fun importProfile(uri: Uri) {
        viewModelScope.launch {
            try {
                val text = withContext(Dispatchers.IO) {
                    val ins = app.contentResolver.openInputStream(uri) ?: throw ProfileFormatException("Cannot open the file")
                    ins.use { String(BoundedIo.readAtMost(it, 64 * 1024 + 1), Charsets.UTF_8) }
                }
                val p = profileStore.import(text)
                reloadProfiles()
                statusMessage = "Imported profile '${p.id}' (${if (p.isVerified) "marked verified - check its evidence yourself" else "unverified"})."
            } catch (e: ProfileFormatException) {
                errorMessage = "Profile rejected: ${e.message}"
            } catch (e: Exception) {
                errorMessage = "Could not import the profile: ${e.message}"
            }
        }
    }

    fun removeImportedProfile(id: String) {
        profileStore.removeImported(id)
        reloadProfiles()
    }

    fun isImportedProfile(id: String) = id in importedProfileIds

    fun clearHistory() {
        history.clear()
        historyStore.clear()
    }

    fun clearConsole() {
        log.clear()
        consoleLines.clear()
    }

    /** Redacted text of the current log, for an explicit "Save as file" action by the user. */
    fun exportText(): String = buildString {
        append("OTG Fastboot Flasher log (redacted)\n")
        log.snapshot().forEach { append(it.timeMs).append("  ").append(it.text).append('\n') }
    }

    fun displaySerial(serial: String?): String = when {
        serial == null -> "(not reported)"
        revealSerial -> serial
        else -> Redactor.mask(serial)
    }

    val currentMode: String
        get() = when (linkKind) {
            LinkKind.ADB -> "ADB"
            LinkKind.FASTBOOT -> when (snapshot?.mode) {
                DeviceMode.FASTBOOT_BOOTLOADER -> "Fastboot (bootloader)"
                DeviceMode.FASTBOOTD -> "FastbootD (userspace)"
                else -> "Fastboot (sub-mode unknown)"
            }
            LinkKind.NONE -> "Not connected"
        }

    private companion object { const val MAX_CONSOLE_LINES = 1000 }
}
