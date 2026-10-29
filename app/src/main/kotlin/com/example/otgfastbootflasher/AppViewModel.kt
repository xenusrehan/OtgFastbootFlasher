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
import com.example.otgfastbootflasher.core.adb.AdbConnectionState
import com.example.otgfastbootflasher.core.adb.AdbRebootResult
import com.example.otgfastbootflasher.core.adb.AdbSideloadClient
import com.example.otgfastbootflasher.core.adb.RecoveryIdentityReader
import com.example.otgfastbootflasher.core.adb.RecoverySnapshot
import com.example.otgfastbootflasher.core.device.DeviceMode
import com.example.otgfastbootflasher.core.device.DeviceProfile
import com.example.otgfastbootflasher.core.device.DeviceSnapshot
import com.example.otgfastbootflasher.core.device.DeviceTransitionCoordinator
import com.example.otgfastbootflasher.core.device.PartitionClasses
import com.example.otgfastbootflasher.core.device.ProfileFormatException
import com.example.otgfastbootflasher.core.device.ProfileMatcher
import com.example.otgfastbootflasher.core.device.TransitionPhase
import com.example.otgfastbootflasher.core.device.TransitionStatus
import com.example.otgfastbootflasher.core.fastboot.CancelSignal
import com.example.otgfastbootflasher.core.fastboot.FastbootClient
import com.example.otgfastbootflasher.core.fastboot.FastbootIdentityReader
import com.example.otgfastbootflasher.core.firmware.BoundedIo
import com.example.otgfastbootflasher.core.firmware.ChecksumReference
import com.example.otgfastbootflasher.core.firmware.ChecksumState
import com.example.otgfastbootflasher.core.firmware.FirmwarePackage
import com.example.otgfastbootflasher.core.firmware.RecoveryPackage
import com.example.otgfastbootflasher.core.logging.OperationLog
import com.example.otgfastbootflasher.core.logging.Redactor
import com.example.otgfastbootflasher.core.operations.ConnectionSession
import com.example.otgfastbootflasher.core.operations.EngineListener
import com.example.otgfastbootflasher.core.operations.OperationEngine
import com.example.otgfastbootflasher.core.operations.OperationPlan
import com.example.otgfastbootflasher.core.operations.OperationReport
import com.example.otgfastbootflasher.core.operations.OperationStep
import com.example.otgfastbootflasher.core.operations.RebootTarget
import com.example.otgfastbootflasher.core.operations.RestorePhase
import com.example.otgfastbootflasher.core.operations.RestorePlanBundle
import com.example.otgfastbootflasher.core.operations.RestorePlanner
import com.example.otgfastbootflasher.core.operations.SideloadEngine
import com.example.otgfastbootflasher.core.operations.SideloadListener
import com.example.otgfastbootflasher.core.operations.SideloadReport
import com.example.otgfastbootflasher.core.safety.Approvals
import com.example.otgfastbootflasher.core.safety.IdentityVerdict
import com.example.otgfastbootflasher.core.safety.IdentityVerifier
import com.example.otgfastbootflasher.core.safety.LiveState
import com.example.otgfastbootflasher.core.safety.RecoveryIdentityVerdict
import com.example.otgfastbootflasher.core.safety.SafetyConfig
import com.example.otgfastbootflasher.core.safety.SafetyContext
import com.example.otgfastbootflasher.core.safety.SafetyDecision
import com.example.otgfastbootflasher.core.safety.SafetyPolicy
import com.example.otgfastbootflasher.core.safety.SideloadApprovals
import com.example.otgfastbootflasher.core.safety.SideloadLiveState
import com.example.otgfastbootflasher.core.safety.SideloadPlan
import com.example.otgfastbootflasher.core.safety.SideloadSafetyConfig
import com.example.otgfastbootflasher.core.safety.SideloadSafetyContext
import com.example.otgfastbootflasher.core.safety.SideloadSafetyPolicy
import com.example.otgfastbootflasher.core.safety.VerifiedIdentity
import com.example.otgfastbootflasher.core.safety.VerifiedRecoveryIdentity
import com.example.otgfastbootflasher.core.usb.InterfaceKind
import com.example.otgfastbootflasher.data.AdbKeyStore
import com.example.otgfastbootflasher.data.HistoryEntry
import com.example.otgfastbootflasher.data.HistoryStore
import com.example.otgfastbootflasher.data.ProfileStore
import com.example.otgfastbootflasher.data.UpdateRepository
import com.example.otgfastbootflasher.core.update.CurrentBuild
import com.example.otgfastbootflasher.core.update.UpdateChecker
import com.example.otgfastbootflasher.core.update.UpdateStatus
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
enum class PlanKind { FLASH, RESTORE, ERASE, UNLOCK, SLOT, REBOOT }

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
    private val transitionCoordinator = DeviceTransitionCoordinator()

    /** ALL USB traffic runs on this one thread, so commands can never interleave. */
    private val io: CoroutineDispatcher = Executors.newSingleThreadExecutor { r -> Thread(r, "usb-io") }.asCoroutineDispatcher()

    val log = OperationLog(redactor = { Redactor(listOfNotNull(snapshot?.serial, recoverySnapshot?.serial)) })
    val consoleLines = mutableStateListOf<String>()

    // ------------------------------------------------------------------ connection state
    var linkKind by mutableStateOf(LinkKind.NONE); private set
    var linkLabel by mutableStateOf(""); private set
    var usbScan by mutableStateOf(UsbScan(emptyList(), emptyList())); private set
    var statusMessage by mutableStateOf<String?>(null); private set
    var errorMessage by mutableStateOf<String?>(null)
    var snapshot by mutableStateOf<DeviceSnapshot?>(null); private set
    var adbProps by mutableStateOf<Map<String, String>>(emptyMap()); private set
    var adbState by mutableStateOf<String?>(null); private set
    var adbConnectionState by mutableStateOf(AdbConnectionState.UNKNOWN); private set
    var recoverySnapshot by mutableStateOf<RecoverySnapshot?>(null); private set
    var transitionStatus by mutableStateOf<TransitionStatus>(transitionCoordinator.status); private set

    private var opened: OpenResult.Opened? = null
    private var fastboot: FastbootClient? = null
    private var reader: FastbootIdentityReader? = null
    private var adb: AdbClient? = null
    private var recoveryReader: RecoveryIdentityReader? = null
    private var sideloadClient: AdbSideloadClient? = null
    private val sessionCounter = AtomicLong(0)
    @Volatile private var sessionId = 0L
    @Volatile private var verified: VerifiedIdentity? = null
    @Volatile private var verifiedRecovery: VerifiedRecoveryIdentity? = null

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
    var recoveryVerdict by mutableStateOf<RecoveryIdentityVerdict?>(null); private set

    val selectedProfile: DeviceProfile? get() = profiles.firstOrNull { it.id == selectedProfileId }

    // ------------------------------------------------------------------ firmware (Fastboot)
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

    // ------------------------------------------------------------------ recovery ROM ZIP (ADB Sideload)
    var recoveryPackage by mutableStateOf<RecoveryPackage?>(null); private set
    var recoveryBusy by mutableStateOf<String?>(null); private set
    var recoveryProgress by mutableStateOf<Pair<Long, Long>?>(null); private set
    var recoveryError by mutableStateOf<String?>(null); private set
    var sideloadChecksumInput by mutableStateOf("")

    val sideloadChecksumInputInvalid: Boolean
        get() = sideloadChecksumInput.isNotBlank() && ChecksumReference.parse(sideloadChecksumInput) == null

    val sideloadChecksumState: ChecksumState
        get() {
            val ref = ChecksumReference.parse(sideloadChecksumInput) ?: return ChecksumState.NOT_PROVIDED
            val hash = recoveryPackage?.sha256 ?: return ChecksumState.NOT_PROVIDED
            return ref.compare(hash)
        }

    var sideloadConfirmedTarget by mutableStateOf<String?>(null); private set
    var sideloadManualPackageConfirm by mutableStateOf(false); private set
    var sideloadPreflight by mutableStateOf<SafetyDecision?>(null); private set
    var lastSideloadReport by mutableStateOf<SideloadReport?>(null); private set

    // ------------------------------------------------------------------ settings
    var requireChecksum by mutableStateOf(prefs.getBoolean("requireChecksum", true)); private set
    var requireDeclaredSideloadDevice by mutableStateOf(prefs.getBoolean("requireDeclaredSideloadDevice", true)); private set
    var revealSerial by mutableStateOf(false)

    fun updateRequireChecksum(value: Boolean) {
        requireChecksum = value
        prefs.edit().putBoolean("requireChecksum", value).apply()
    }

    fun updateRequireDeclaredSideloadDevice(value: Boolean) {
        requireDeclaredSideloadDevice = value
        prefs.edit().putBoolean("requireDeclaredSideloadDevice", value).apply()
    }

    // ------------------------------------------------------------------ app updates (GitHub release, see docs/UPDATES.md)
    private val updateRepository = UpdateRepository()
    var autoCheckUpdates by mutableStateOf(prefs.getBoolean("autoCheckUpdates", true)); private set
    var updateStatus by mutableStateOf<UpdateStatus?>(null); private set
    var updateChecking by mutableStateOf(false); private set
    var updateMessage by mutableStateOf<String?>(null); private set

    /** False for local builds: the repository name is injected only by GitHub Actions. */
    val updatesConfigured: Boolean get() = UpdateChecker.isValidRepo(BuildConfig.UPDATE_REPO)

    fun updateAutoCheck(value: Boolean) {
        autoCheckUpdates = value
        prefs.edit().putBoolean("autoCheckUpdates", value).apply()
    }

    /** One HTTPS request to GitHub, off the USB thread so it can never delay a flash. Silent on failure unless [manual]. */
    fun checkForUpdates(manual: Boolean) {
        val repo = BuildConfig.UPDATE_REPO
        if (!UpdateChecker.isValidRepo(repo) || updateChecking) return
        updateChecking = true
        updateMessage = null
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val release = updateRepository.fetchLatest(repo)
                val status = UpdateChecker.evaluate(CurrentBuild.parse(BuildConfig.VERSION_NAME), release, BuildConfig.DEBUG, repo)
                postUi { updateStatus = status; updateChecking = false }
            } catch (e: Exception) {
                postUi {
                    updateChecking = false
                    if (manual) updateMessage = "Could not check for updates: ${e.message}"
                }
            }
        }
    }

    // ------------------------------------------------------------------ plan draft and confirmations
    var planKind by mutableStateOf(PlanKind.FLASH)
    val flashRows = mutableStateListOf<FlashRow>()
    var rebootAfterFlash by mutableStateOf(false)
    var restorePhase by mutableStateOf(RestorePhase.BOOTLOADER_PHYSICAL)
    var restoreRebootAfterPhase2 by mutableStateOf(true)
    var restorePhase2RebootTarget by mutableStateOf(RebootTarget.RECOVERY)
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
        if (autoCheckUpdates) checkForUpdates(manual = false)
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

    /**
     * Picks the loaded profile that matches the connected phone, so nothing has to be selected or imported for a
     * supported phone. Matching is exact (see [ProfileMatcher]) and only SELECTS: the identity verifier and the safety
     * policy still decide what is allowed. When nothing matches, the current selection is returned unchanged and the
     * verifier reports the mismatch; no profile is ever invented for an unknown phone.
     */
    private fun resolveAndSelectProfileFor(product: String?, recovery: Boolean = false): DeviceProfile? {
        val matches = if (recovery) ProfileMatcher.forRecoveryDevice(profiles, product) else ProfileMatcher.forFastbootProduct(profiles, product)
        val chosen = ProfileMatcher.choose(matches, selectedProfileId)
        if (chosen != null && chosen.id != selectedProfileId) postUi { selectedProfileId = chosen.id }
        return chosen ?: selectedProfile
    }

    // ================================================================== USB

    fun refreshUsb() {
        usbScan = usb.scan()
    }

    fun connect(candidate: UsbCandidate) {
        if (running) { errorMessage = "An operation is running; wait for it to finish."; return }
        viewModelScope.launch {
            errorMessage = null
            statusMessage = "Waiting for Android's USB permission prompt..."
            val granted = usb.ensurePermission(candidate.device)
            if (!granted) {
                statusMessage = null
                errorMessage = "USB permission was denied. Unplug and reconnect the phone, then allow access."
                return@launch
            }
            if (candidate.kind == InterfaceKind.ADB) statusMessage = "Connecting over ADB / Recovery (approve on the phone if prompted)..."
            else statusMessage = "Opening the device..."
            val problem = try {
                withContext(io) { openLink(candidate) }
            } catch (e: Exception) {
                // Anything unexpected (key storage, security exception, ...): release whatever was half-opened.
                try { withContext(io) { closeLink("Open failed") } } catch (_: Exception) { }
                "Could not open the device: ${e.message ?: e.javaClass.simpleName}"
            }
            statusMessage = null
            if (problem != null) errorMessage = problem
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
        viewModelScope.launch(io) {
            // A reboot that this app asked for makes the phone leave the USB bus; say so instead of implying a fault.
            // Wording stays neutral: a cable pulled before the reboot step also lands here, and the per-step results
            // in the log say whether the steps themselves succeeded.
            val rebootPending = transitionCoordinator.status.phase == TransitionPhase.AWAITING_DISCONNECT
            closeLink(
                if (rebootPending) "The USB device disconnected. A reboot was requested, so this is expected if the phone is restarting"
                else "The USB device was unplugged or rebooted",
            )
        }
    }

    /** Runs on the USB thread. Returns an error message, or null on success. */
    private fun openLink(c: UsbCandidate): String? {
        closeLink("Switching connection", notifyTransitionDisconnect = false)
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
                postUi {
                    linkKind = LinkKind.FASTBOOT
                    linkLabel = c.label
                    verdict = null
                    recoveryVerdict = null
                }
                refreshSnapshotBlocking(notifyTransition = true)
            }
            InterfaceKind.ADB -> {
                val key = adbKeys.loadOrCreate()
                val client = AdbClient(ok.transport, key)
                when (val r = client.connect()) {
                    is AdbConnectResult.Connected -> {
                        adb = client
                        val recReader = RecoveryIdentityReader(client)
                        recoveryReader = recReader
                        sideloadClient = AdbSideloadClient(client)
                        val props = r.properties.toMutableMap()
                        if (r.state == AdbConnectionState.DEVICE || r.state == AdbConnectionState.RECOVERY) {
                            try {
                                props.putAll(client.readDiagnosticProperties())
                            } catch (e: Exception) {
                                log.add("ADB property query failed: ${e.message}")
                            }
                        }
                        val fallbackContinuity = transitionCoordinator.status.continuityEvidence
                        val recSnap = try {
                            recReader.read(
                                sessionId = sid,
                                transitionEvidence = fallbackContinuity,
                                queryShellProperties = r.state == AdbConnectionState.RECOVERY || r.state == AdbConnectionState.DEVICE,
                            )
                        } catch (e: Exception) {
                            log.add("Recovery state read failed: ${e.message}")
                            null
                        }
                        var tStatus = if (recSnap != null) {
                            transitionCoordinator.onRecoveryConnected(sid, recSnap)
                        } else {
                            transitionCoordinator.status
                        }
                        var autoVerdict: RecoveryIdentityVerdict? = null
                        if (recSnap != null) {
                            val autoProfile = resolveAndSelectProfileFor(recSnap.effectiveTargetDevice, recovery = true)
                            val v = IdentityVerifier.verifyRecovery(recSnap, autoProfile)
                            verifiedRecovery = (v as? RecoveryIdentityVerdict.Verified)?.identity
                            autoVerdict = v
                            if (v is RecoveryIdentityVerdict.Verified) {
                                tStatus = transitionCoordinator.onVerified(sid, DeviceMode.SIDELOAD)
                                log.add("Automatically identified and verified recovery device '${v.identity.targetDevice}' using profile '${autoProfile?.id}'")
                            }
                        }
                        val stateLabel = when (r.state) {
                            AdbConnectionState.SIDELOAD -> "Connected in Recovery ADB Sideload mode"
                            AdbConnectionState.RECOVERY -> "Connected in Recovery ADB mode"
                            AdbConnectionState.RESCUE -> "Connected in Rescue ADB mode"
                            AdbConnectionState.DEVICE -> "Connected and authorised (Android OS)"
                            AdbConnectionState.UNKNOWN -> "Connected (state unknown)"
                        }
                        log.add("ADB state: ${r.state.name.lowercase()}, target=${recSnap?.effectiveTargetDevice ?: "(none)"}")
                        postUi {
                            linkKind = LinkKind.ADB
                            linkLabel = c.label
                            adbProps = props
                            adbState = stateLabel
                            adbConnectionState = r.state
                            recoverySnapshot = recSnap
                            recoveryVerdict = autoVerdict
                            transitionStatus = tStatus
                            snapshot = null
                            verdict = null
                        }
                    }
                    is AdbConnectResult.Unauthorized -> {
                        closeLink("ADB not authorised", notifyTransitionDisconnect = false)
                        return r.reason
                    }
                    is AdbConnectResult.Failed -> {
                        closeLink("ADB connection failed: ${r.reason}", notifyTransitionDisconnect = false)
                        return r.reason
                    }
                }
            }
        }
        return null
    }

    /** Runs on the USB thread. */
    private fun closeLink(reason: String, notifyTransitionDisconnect: Boolean = true) {
        val had = opened != null
        val oldSession = sessionId
        try { opened?.transport?.close() } catch (_: Exception) { }
        opened = null; fastboot = null; reader = null; adb = null; recoveryReader = null; sideloadClient = null
        verified = null
        verifiedRecovery = null
        val tStatus = if (had && notifyTransitionDisconnect) {
            transitionCoordinator.onDisconnected(oldSession)
        } else {
            transitionCoordinator.status
        }
        if (had) log.add(reason)
        postUi {
            linkKind = LinkKind.NONE
            linkLabel = ""
            snapshot = null
            verdict = null
            recoverySnapshot = null
            recoveryVerdict = null
            adbProps = emptyMap()
            adbState = null
            adbConnectionState = AdbConnectionState.UNKNOWN
            transitionStatus = tStatus
            preflight = null
            sideloadPreflight = null
            refreshUsb()
        }
    }

    // ================================================================== read-only Fastboot / ADB / Recovery

    fun refreshInfo() {
        viewModelScope.launch(io) { refreshSnapshotBlocking(notifyTransition = false) }
    }

    fun refreshRecoveryInfo() {
        viewModelScope.launch(io) {
            val recReader = recoveryReader ?: return@launch
            try {
                val snap = recReader.read(
                    sessionId = sessionId,
                    transitionEvidence = transitionCoordinator.status.continuityEvidence,
                    queryShellProperties = adbConnectionState == AdbConnectionState.RECOVERY || adbConnectionState == AdbConnectionState.DEVICE,
                )
                val autoProfile = resolveAndSelectProfileFor(snap.effectiveTargetDevice, recovery = true)
                val v = IdentityVerifier.verifyRecovery(snap, autoProfile)
                verifiedRecovery = (v as? RecoveryIdentityVerdict.Verified)?.identity
                val tStatus = if (v is RecoveryIdentityVerdict.Verified) {
                    transitionCoordinator.onVerified(sessionId, DeviceMode.SIDELOAD)
                } else {
                    transitionCoordinator.status
                }
                postUi {
                    recoverySnapshot = snap
                    recoveryVerdict = v
                    transitionStatus = tStatus
                }
                log.add("Read recovery state: state=${snap.state.name.lowercase()}, target=${snap.effectiveTargetDevice ?: "(none)"}, verified=${v is RecoveryIdentityVerdict.Verified}")
            } catch (e: Exception) {
                log.add("Could not read recovery state: ${e.message}")
                postUi { errorMessage = "Could not read recovery state: ${e.message}" }
            }
        }
    }

    private fun refreshSnapshotBlocking(notifyTransition: Boolean = false) {
        val r = reader ?: return
        try {
            val snap = r.read(sessionId, includeAllVars = true)
            var tStatus = if (notifyTransition) {
                transitionCoordinator.onFastbootConnected(sessionId, snap)
            } else {
                transitionCoordinator.status
            }
            val autoProfile = resolveAndSelectProfileFor(snap.product)
            val v = IdentityVerifier.verify(snap, autoProfile)
            verified = (v as? IdentityVerdict.Verified)?.identity
            if (v is IdentityVerdict.Verified) {
                tStatus = transitionCoordinator.onVerified(sessionId, snap.mode)
            }
            postUi {
                snapshot = snap
                verdict = v
                transitionStatus = tStatus
                autoSelectActiveSlotForFlashRows(snap.currentSlot, autoProfile)
                if (snap.mode == DeviceMode.FASTBOOTD && planKind == PlanKind.RESTORE) {
                    restorePhase = RestorePhase.FASTBOOTD_LOGICAL
                }
            }
            log.add("Read device info: mode=${snap.mode}, product=${snap.product ?: "(none)"}, profile=${autoProfile?.id ?: "(none)"}, verified=${v is IdentityVerdict.Verified}")
        } catch (e: Exception) {
            log.add("Could not read device info: ${e.message}")
            postUi { errorMessage = "Could not read device info: ${e.message}" }
        }
    }

    fun prepareRecoveryTransition() {
        val snap = snapshot ?: return
        val v = verified
        val tStatus = transitionCoordinator.prepareForRecoveryTransition(snap, v)
        transitionStatus = tStatus
        log.add("Prepared transition from ${snap.mode} (session #${snap.sessionId}) to Recovery / ADB Sideload")
    }

    fun resetTransitionTracking() {
        transitionCoordinator.reset()
        transitionStatus = transitionCoordinator.status
    }

    fun adbReboot(target: RebootTarget) {
        val client = adb ?: return
        viewModelScope.launch(io) {
            val fromMode = when (adbConnectionState) {
                AdbConnectionState.SIDELOAD -> DeviceMode.SIDELOAD
                AdbConnectionState.RECOVERY, AdbConnectionState.RESCUE -> DeviceMode.RECOVERY
                AdbConnectionState.DEVICE -> DeviceMode.ADB
                AdbConnectionState.UNKNOWN -> DeviceMode.UNKNOWN
            }
            val tStatus = transitionCoordinator.beginTransition(
                fromMode = fromMode,
                target = target,
                currentSessionId = sessionId,
                verifiedIdentity = verified,
                fallbackSerial = recoverySnapshot?.serial,
            )
            postUi { transitionStatus = tStatus }
            val text = try {
                when (val r = client.reboot(target)) {
                    AdbRebootResult.Accepted -> "The phone acknowledged the reboot (${target.name.lowercase()}) request. It should disconnect from USB shortly; that is expected."
                    AdbRebootResult.Unconfirmed -> "The reboot (${target.name.lowercase()}) request was sent. The phone did not send a confirmation before disconnecting, which usually just means it is already restarting."
                    is AdbRebootResult.Failed -> "Reboot failed: ${r.reason}"
                }
            } catch (e: Exception) {
                "Reboot failed: ${e.message ?: e.javaClass.simpleName}"
            }
            log.add("ADB reboot (${target.name.lowercase()}): $text")
            postUi { adbState = text }
            // An acknowledgement only means the request was received. Some recoveries keep running (for example while
            // the sideload screen is open) and act on it later, so check that the phone really left the bus.
            kotlinx.coroutines.delay(REBOOT_WATCHDOG_MS)
            if (adb === client && client.isConnected) {
                log.add(
                    if (fromMode == DeviceMode.SIDELOAD) {
                        "The phone is still connected ${REBOOT_WATCHDOG_MS / 1000} s after the reboot (${target.name.lowercase()}) request. In sideload mode recovery can hold the request until you tap Cancel on the phone's screen; it should then restart."
                    } else {
                        "The phone is still connected ${REBOOT_WATCHDOG_MS / 1000} s after the reboot (${target.name.lowercase()}) request, so it has not restarted yet."
                    },
                )
            }
        }
    }

    fun fastbootRebootTo(target: RebootTarget) {
        if (running) return
        val fb = fastboot ?: return
        val snap = snapshot
        viewModelScope.launch(io) {
            val tStatus = transitionCoordinator.beginTransition(
                fromMode = snap?.mode ?: DeviceMode.FASTBOOT_BOOTLOADER,
                target = target,
                currentSessionId = sessionId,
                verifiedIdentity = verified,
                fallbackSerial = snap?.serial,
            )
            postUi { transitionStatus = tStatus }
            try {
                val res = when (target) {
                    RebootTarget.NORMAL -> fb.reboot()
                    RebootTarget.BOOTLOADER -> fb.rebootBootloader()
                    RebootTarget.FASTBOOTD -> fb.rebootFastbootd()
                    RebootTarget.RECOVERY, RebootTarget.SIDELOAD -> fb.rebootRecovery()
                }
                log.add("Fastboot reboot (${target.name.lowercase()}): $res")
            } catch (e: Exception) {
                log.add("Fastboot reboot (${target.name.lowercase()}): ${e.message}")
            }
        }
    }

    // ================================================================== identity verification

    fun verifyIdentity() {
        viewModelScope.launch(io) {
            val r = reader ?: return@launch
            try {
                val snap = r.read(sessionId, includeAllVars = true)
                val profile = selectedProfile?.takeIf { snap.product in it.fastbootProducts }
                    ?: resolveAndSelectProfileFor(snap.product)
                val v = IdentityVerifier.verify(snap, profile)
                verified = (v as? IdentityVerdict.Verified)?.identity
                val tStatus = if (v is IdentityVerdict.Verified) {
                    transitionCoordinator.onVerified(sessionId, snap.mode)
                } else {
                    transitionCoordinator.status
                }
                postUi {
                    snapshot = snap
                    verdict = v
                    transitionStatus = tStatus
                    autoSelectActiveSlotForFlashRows(snap.currentSlot, profile)
                }
                log.add("Identity check against '${profile?.id ?: "(no profile)"}': ${if (v is IdentityVerdict.Verified) "VERIFIED" else "NOT verified"}")
            } catch (e: Exception) {
                log.add("Identity check failed: ${e.message}")
                postUi { errorMessage = "Identity check failed: ${e.message}" }
            }
        }
    }

    fun verifyRecoveryIdentity() {
        viewModelScope.launch(io) {
            val recReader = recoveryReader ?: return@launch
            try {
                val snap = recReader.read(
                    sessionId = sessionId,
                    transitionEvidence = transitionCoordinator.status.continuityEvidence,
                    queryShellProperties = adbConnectionState == AdbConnectionState.RECOVERY || adbConnectionState == AdbConnectionState.DEVICE,
                )
                val profile = selectedProfile?.takeIf { snap.effectiveTargetDevice in it.acceptedSideloadDevices }
                    ?: resolveAndSelectProfileFor(snap.effectiveTargetDevice, recovery = true)
                val v = IdentityVerifier.verifyRecovery(snap, profile)
                verifiedRecovery = (v as? RecoveryIdentityVerdict.Verified)?.identity
                val tStatus = if (v is RecoveryIdentityVerdict.Verified) {
                    transitionCoordinator.onVerified(sessionId, DeviceMode.SIDELOAD)
                } else {
                    transitionCoordinator.status
                }
                postUi {
                    recoverySnapshot = snap
                    recoveryVerdict = v
                    transitionStatus = tStatus
                }
                val verdictText = when (v) {
                    is RecoveryIdentityVerdict.Verified -> "VERIFIED (${v.identity.targetDevice})"
                    is RecoveryIdentityVerdict.NotVerified -> "NOT verified" + v.violations.joinToString("") { " - ${it.message}" }
                }
                log.add("Recovery identity check against '${profile?.id ?: "(no profile)"}': $verdictText")
            } catch (e: Exception) {
                log.add("Recovery identity check failed: ${e.message}")
                postUi { errorMessage = "Recovery identity check failed: ${e.message}" }
            }
        }
    }

    // ================================================================== firmware (Fastboot)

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

    // ================================================================== recovery ROM ZIP (Sideload)

    fun importRecoveryZip(uri: Uri) {
        if (running) { errorMessage = "An operation is running."; return }
        viewModelScope.launch {
            recoveryError = null
            recoveryBusy = "Inspecting ROM ZIP..."
            recoveryProgress = null
            recoveryPackage = null
            clearSideloadConfirmations()
            try {
                val pkg = withContext(Dispatchers.IO) {
                    importer.loadRecoveryZip(uri) { what, done, total ->
                        val now = SystemClock.elapsedRealtime()
                        if (now - lastProgressMs >= 100 || done == total) {
                            lastProgressMs = now
                            postUi { recoveryBusy = what; recoveryProgress = done to total }
                        }
                    }
                }
                recoveryPackage = pkg
                log.add(
                    "Loaded recovery ROM ZIP '${pkg.label}': format=${pkg.format}, sha256=${pkg.sha256?.take(12) ?: "none"}, " +
                        "declaredDevices=${pkg.compatibility.declaredDevices.joinToString(",")}, blockingProblems=${pkg.problems.count { it.blocking }}",
                )
            } catch (e: ImportException) {
                recoveryError = e.message
            } catch (e: Exception) {
                recoveryError = "Could not read the ROM ZIP: ${e.message}"
            } finally {
                recoveryBusy = null
                recoveryProgress = null
            }
        }
    }

    fun clearRecoveryFirmware() {
        recoveryPackage = null
        clearSideloadConfirmations()
        importer.clearRecoveryFiles()
    }

    private fun clearSideloadConfirmations() {
        sideloadConfirmedTarget = null
        sideloadManualPackageConfirm = false
        sideloadPreflight = null
    }

    fun currentSideloadPlan(): SideloadPlan? {
        val pkg = recoveryPackage ?: return null
        return SideloadPlan.fromPackage(pkg, selectedProfileId)
    }

    fun setSideloadTargetConfirm(on: Boolean) {
        val target = recoverySnapshot?.effectiveTargetDevice
        sideloadConfirmedTarget = if (on && target != null) target else null
    }

    fun sideloadTargetConfirmActive(): Boolean {
        val target = recoverySnapshot?.effectiveTargetDevice ?: return false
        return sideloadConfirmedTarget == target
    }

    fun confirmSideloadManualPackage(on: Boolean) {
        sideloadManualPackageConfirm = on
    }

    private fun sideloadPolicy(): SideloadSafetyPolicy =
        SideloadSafetyPolicy.standard(
            SideloadSafetyConfig(
                requireTrustedChecksum = requireChecksum,
                requireDeclaredPackageDevice = requireDeclaredSideloadDevice,
            ),
        )

    private fun sideloadApprovals(planHash: String?): SideloadApprovals = SideloadApprovals(
        confirmedPlanHash = planHash,
        confirmedTargetDevice = sideloadConfirmedTarget,
        manualPackageTargetConfirmed = sideloadManualPackageConfirm,
    )

    fun runSideloadPreflight() {
        val pkg = recoveryPackage ?: return
        val checksum = sideloadChecksumState
        viewModelScope.launch(io) {
            val recReader = recoveryReader
            val liveSnap = try {
                recReader?.read(
                    sessionId = sessionId,
                    transitionEvidence = transitionCoordinator.status.continuityEvidence,
                    queryShellProperties = false,
                )
            } catch (_: Exception) {
                null
            }
            val profile = resolveAndSelectProfileFor(liveSnap?.effectiveTargetDevice, recovery = true)
            val v = if (liveSnap != null) {
                val verd = IdentityVerifier.verifyRecovery(liveSnap, profile)
                verifiedRecovery = (verd as? RecoveryIdentityVerdict.Verified)?.identity
                postUi { recoverySnapshot = liveSnap; recoveryVerdict = verd }
                verifiedRecovery
            } else {
                verifiedRecovery
            }
            val plan = SideloadPlan.fromPackage(pkg, profile?.id)
            val approvals = sideloadApprovals(plan.hash)
            val ctx = SideloadSafetyContext(plan, profile, v, pkg, checksum, approvals)
            val live = SideloadLiveState(liveSnap, sessionId, session.isConnected)
            val decision = sideloadPolicy().evaluate(ctx, live)
            postUi { sideloadPreflight = decision }
        }
    }

    fun runSideload() {
        if (running) return
        val sc = sideloadClient
        val recReader = recoveryReader
        if (sc == null || recReader == null || linkKind != LinkKind.ADB) {
            errorMessage = "No device in Recovery / ADB Sideload mode is connected."
            return
        }
        val pkg = recoveryPackage ?: run {
            errorMessage = "Select a recovery-flashable ROM ZIP first."
            return
        }
        val checksum = sideloadChecksumState
        val title = "ADB Sideload '${pkg.label}'"

        running = true
        needReconnect = false
        lastReport = null
        lastSideloadReport = null
        cancelFlag.set(false)
        runTitle = title
        phase = "Starting ADB sideload"
        progress = null
        cancellable = true
        errorMessage = null

        viewModelScope.launch(io) {
            val continuity = transitionCoordinator.status.continuityEvidence
            val liveSnap = try {
                recReader.read(sessionId = sessionId, transitionEvidence = continuity, queryShellProperties = false)
            } catch (_: Exception) {
                recoverySnapshot
            }
            val profile = resolveAndSelectProfileFor(liveSnap?.effectiveTargetDevice, recovery = true)
            val v = if (liveSnap != null) {
                (IdentityVerifier.verifyRecovery(liveSnap, profile) as? RecoveryIdentityVerdict.Verified)?.identity
            } else {
                verifiedRecovery
            }
            val plan = SideloadPlan.fromPackage(pkg, profile?.id)
            val approvals = sideloadApprovals(plan.hash)
            val engine = SideloadEngine(sc, recReader, session, sideloadPolicy(), log)
            val ctx = SideloadSafetyContext(plan, profile, v, pkg, checksum, approvals)
            var report: SideloadReport? = null
            var failure: String? = null
            try {
                report = engine.execute(
                    ctx = ctx,
                    cancel = CancelSignal { cancelFlag.get() },
                    transitionEvidence = continuity,
                    listener = sideloadEngineListener,
                )
            } catch (e: Exception) {
                failure = e.message ?: e.toString()
                log.add("Sideload aborted by an unexpected error: $failure")
            }
            val redactor = Redactor(listOfNotNull(snapshot?.serial, recoverySnapshot?.serial))
            val entry = HistoryEntry(
                System.currentTimeMillis(),
                title,
                report?.status?.name ?: "ERROR",
                plan.describe().map { redactor.redact(it) } +
                    listOfNotNull(report?.let { redactor.redact("${it.status}: ${it.message}") }, failure?.let { "Error: $it" }),
            )
            verifiedRecovery = null // require fresh verification after sideload
            postUi {
                lastSideloadReport = report
                needReconnect = report?.requiresReconnect == true
                recoveryVerdict = null
                running = false
                cancellable = false
                phase = ""
                progress = null
                if (failure != null) errorMessage = "The sideload stopped with an error: $failure"
                history.add(entry)
                val toSave = history.toList()
                viewModelScope.launch(Dispatchers.IO) { historyStore.save(toSave) }
                clearSideloadConfirmations()
            }
        }
    }

    private val sideloadEngineListener = object : SideloadListener {
        override fun onPhase(phase: String) = postUi { this@AppViewModel.phase = phase }
        override fun onProgress(bytesDone: Long, bytesTotal: Long, blocksSent: Int, totalBlocks: Long) {
            val now = SystemClock.elapsedRealtime()
            if (now - lastProgressMs >= 100 || bytesDone == bytesTotal) {
                lastProgressMs = now
                postUi { progress = bytesDone to bytesTotal }
            }
        }
        override fun onCancellableChanged(cancellable: Boolean) = postUi { this@AppViewModel.cancellable = cancellable }
        override fun onRecoveryMessage(message: String) { log.add("recovery: $message") }
    }

    fun temporaryBytes(): Long = importer.temporaryBytes()
    fun clearTemporaryFiles() = importer.clearTemporaryFiles()

    // ================================================================== plan (Fastboot)

    private fun resetPlanDraft(pkg: FirmwarePackage) {
        flashRows.clear()
        val activeSlot = PartitionClasses.normalizeSlot(snapshot?.currentSlot)
        val profile = selectedProfile
        pkg.images.forEach { img ->
            val baseSuggested = img.suggestedPartition.orEmpty()
            val resolved = if (activeSlot != null && baseSuggested.isNotEmpty()) {
                val candidate = PartitionClasses.withSlot(baseSuggested, activeSlot)
                if (profile == null || candidate in profile.flashAllowlist) candidate else baseSuggested
            } else {
                baseSuggested
            }
            flashRows.add(FlashRow(img.name, img.size, resolved))
        }
        if (pkg.logicalPartitions.isNotEmpty() || pkg.images.size > 4) {
            planKind = PlanKind.RESTORE
            restorePhase = if (snapshot?.mode == DeviceMode.FASTBOOTD) RestorePhase.FASTBOOTD_LOGICAL else RestorePhase.BOOTLOADER_PHYSICAL
        }
        clearConfirmations()
    }

    /** Automatically updates slotted partition names in [flashRows] to match the connected phone's active slot (`a` or `b`). */
    private fun autoSelectActiveSlotForFlashRows(rawSlot: String?, profile: DeviceProfile?) {
        val slot = PartitionClasses.normalizeSlot(rawSlot) ?: return
        var changed = false
        flashRows.forEach { row ->
            val current = row.partition.trim().ifEmpty { row.imageName.removeSuffix(".img").removeSuffix(".IMG") }
            if (current.isNotEmpty()) {
                val candidate = PartitionClasses.withSlot(current, slot)
                if ((profile == null || candidate in profile.flashAllowlist) && row.partition != candidate) {
                    row.partition = candidate
                    changed = true
                }
            }
        }
        if (changed) clearConfirmations()
    }

    fun applyActiveSlotToFlashRows() {
        autoSelectActiveSlotForFlashRows(snapshot?.currentSlot, selectedProfile)
    }

    private fun clearConfirmations() {
        manualConfirm = null; eraseConfirm = emptySet(); backupConfirmed = false; unlockConfirmProduct = null; preflight = null
    }

    fun selectPlanKind(kind: PlanKind) {
        planKind = kind
        clearConfirmations()
    }

    fun selectRestorePhase(phase: RestorePhase) {
        restorePhase = phase
        clearConfirmations()
    }

    fun currentRestoreBundle(): RestorePlanBundle? {
        val pkg = firmware ?: return null
        return RestorePlanner.build(
            pkg = pkg,
            profile = selectedProfile,
            currentSlot = snapshot?.currentSlot,
            rebootAfterPhase2 = restoreRebootAfterPhase2,
            phase2RebootTarget = restorePhase2RebootTarget,
        )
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
            PlanKind.RESTORE -> {
                val bundle = currentRestoreBundle()
                if (bundle == null || bundle.blockingProblems.isNotEmpty()) {
                    emptyList()
                } else {
                    when (restorePhase) {
                        RestorePhase.BOOTLOADER_PHYSICAL -> bundle.phase1Plan.steps
                        RestorePhase.FASTBOOTD_LOGICAL -> bundle.phase2Plan.steps
                    }
                }
            }
            PlanKind.ERASE -> if (erasePartition.isBlank()) emptyList() else listOf(OperationStep.Erase(erasePartition.trim()))
            PlanKind.UNLOCK -> listOf(OperationStep.Unlock)
            PlanKind.SLOT -> if (slotInput.isBlank()) emptyList() else listOf(OperationStep.SetActiveSlot(slotInput.trim()))
            PlanKind.REBOOT -> listOf(OperationStep.Reboot(rebootTarget))
        }
        val pkgLabel = if (planKind == PlanKind.FLASH || planKind == PlanKind.RESTORE) pkg?.label else null
        return OperationPlan.create(steps, selectedProfileId, pkgLabel)
    }

    private fun flashPartitions(plan: OperationPlan): Set<String> = plan.touchedFlashPartitions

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
        val pkg = firmware
        val checksum = checksumState
        viewModelScope.launch(io) {
            val r = reader
            val snap = try { r?.read(sessionId) } catch (e: Exception) { null }
            val profile = resolveAndSelectProfileFor(snap?.product)
            val v = if (snap != null) {
                val verd = IdentityVerifier.verify(snap, profile)
                verified = (verd as? IdentityVerdict.Verified)?.identity
                postUi { snapshot = snap; verdict = verd }
                verified
            } else {
                verified
            }
            val pkgLabel = if (planKind == PlanKind.FLASH || planKind == PlanKind.RESTORE) pkg?.label else null
            val effectivePlan = OperationPlan.create(plan.steps, profile?.id, pkgLabel)
            val approvals = approvals(effectivePlan.hash)
            val ctx = SafetyContext(effectivePlan, profile, v, pkg, checksum, approvals)
            val live = LiveState(snap, sessionId, session.isConnected)
            val pol = policy()
            val lines = effectivePlan.steps.filter { it.isDestructive }.map { PreflightLine(it.canonical().substringBefore('|') + " " + it.canonical().substringAfter('|', ""), pol.evaluate(it, ctx, live)) }
            postUi { preflight = lines.ifEmpty { listOf(PreflightLine("(no destructive steps)", SafetyDecision.Allowed)) } }
        }
    }

    // ================================================================== execution (Fastboot)

    fun cancel() {
        if (cancellable) cancelFlag.set(true)
    }

    /** The user pressed the final confirmation for [plan]. The engine still re-verifies everything before each step. */
    fun runPlan(plan: OperationPlan) {
        if (running) return
        val fb = fastboot
        val rd = reader
        if (fb == null || rd == null) { errorMessage = "No Fastboot device is connected."; return }
        val pkg = firmware
        val checksum = checksumState
        val title = describePlanTitle(plan)
        val snapBefore = snapshot
        running = true
        needReconnect = false
        lastReport = null
        lastSideloadReport = null
        cancelFlag.set(false)
        runTitle = title
        phase = "Starting"
        progress = null
        cancellable = true
        errorMessage = null
        viewModelScope.launch(io) {
            val freshSnap = try { rd.read(sessionId) } catch (_: Exception) { snapBefore }
            val profile = resolveAndSelectProfileFor(freshSnap?.product)
            val v = if (freshSnap != null) {
                (IdentityVerifier.verify(freshSnap, profile) as? IdentityVerdict.Verified)?.identity
            } else {
                verified
            }
            val pkgLabel = if (planKind == PlanKind.FLASH || planKind == PlanKind.RESTORE) pkg?.label else null
            val effectivePlan = OperationPlan.create(plan.steps, profile?.id, pkgLabel)
            val approvals = approvals(effectivePlan.hash)
            effectivePlan.steps.filterIsInstance<OperationStep.Reboot>().lastOrNull()?.let { rb ->
                val tStatus = transitionCoordinator.beginTransition(
                    fromMode = freshSnap?.mode ?: DeviceMode.FASTBOOT_BOOTLOADER,
                    target = rb.target,
                    currentSessionId = sessionId,
                    verifiedIdentity = v,
                    fallbackSerial = freshSnap?.serial,
                )
                postUi { transitionStatus = tStatus }
            }
            val engine = OperationEngine(fb, rd, session, policy(), log)
            val ctx = SafetyContext(effectivePlan, profile, v, pkg, checksum, approvals)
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
                effectivePlan.describe().map { redactor.redact(it) } +
                    (report?.outcomes?.map { redactor.redact("${it.step.canonical().substringBefore('|')}: ${it.status} - ${it.message}") } ?: listOf("Error: $failure")),
            )
            val needsReconn = report?.requiresReconnect == true
            if (needsReconn) {
                verified = null
            } else {
                // Re-verify automatically if still connected on the same session.
                try {
                    val afterSnap = rd.read(sessionId)
                    verified = (IdentityVerifier.verify(afterSnap, profile) as? IdentityVerdict.Verified)?.identity
                } catch (_: Exception) {
                    verified = null
                }
            }
            postUi {
                lastReport = report
                needReconnect = needsReconn
                if (needsReconn) verdict = null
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
        plan.steps.any { it is OperationStep.DeleteLogicalPartition || it is OperationStep.CreateLogicalPartition } ->
            "Stock Restore Phase 2 (FastbootD: ${plan.steps.count { it is OperationStep.Flash }} logical partition(s))"
        planKind == PlanKind.RESTORE && plan.steps.any { it is OperationStep.Flash } ->
            "Stock Restore Phase 1 (Bootloader: ${plan.steps.count { it is OperationStep.Flash }} boot/AVB image(s))"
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
            LinkKind.ADB -> when (adbConnectionState) {
                AdbConnectionState.SIDELOAD -> "Recovery (ADB sideload)"
                AdbConnectionState.RECOVERY -> "Recovery (ADB)"
                AdbConnectionState.RESCUE -> "Recovery (Rescue ADB)"
                AdbConnectionState.DEVICE -> "ADB (Android OS)"
                AdbConnectionState.UNKNOWN -> "ADB"
            }
            LinkKind.FASTBOOT -> when (snapshot?.mode) {
                DeviceMode.FASTBOOT_BOOTLOADER -> "Fastboot (bootloader)"
                DeviceMode.FASTBOOTD -> "FastbootD (userspace)"
                else -> "Fastboot (sub-mode unknown)"
            }
            LinkKind.NONE -> "Not connected"
        }

    private companion object {
        const val MAX_CONSOLE_LINES = 1000
        /** How long after an acknowledged ADB reboot request the phone may stay connected before the log warns. */
        const val REBOOT_WATCHDOG_MS = 8_000L
    }
}
