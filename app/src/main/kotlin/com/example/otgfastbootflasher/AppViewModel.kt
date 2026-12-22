package com.example.otgfastbootflasher

import android.app.Application
import android.net.Uri
import android.os.SystemClock
import android.provider.OpenableColumns
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.otgfastbootflasher.core.adb.AdbClient
import com.example.otgfastbootflasher.core.adb.AdbConnectResult
import com.example.otgfastbootflasher.core.adb.AdbConnectionState
import com.example.otgfastbootflasher.core.adb.AdbPackageOpResult
import com.example.otgfastbootflasher.core.adb.AdbRebootResult
import com.example.otgfastbootflasher.core.adb.InstalledAppEntry
import com.example.otgfastbootflasher.core.adb.ParsedAdbCommand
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
import com.example.otgfastbootflasher.core.fastboot.FastbootActivityListener
import com.example.otgfastbootflasher.core.fastboot.FastbootCancelledException
import com.example.otgfastbootflasher.core.fastboot.FastbootClient
import com.example.otgfastbootflasher.core.fastboot.FastbootResult
import com.example.otgfastbootflasher.core.fastboot.FastbootCommandParser
import com.example.otgfastbootflasher.core.fastboot.ParsedFastbootCommand
import com.example.otgfastbootflasher.core.fastboot.TerminalFlashGate
import com.example.otgfastbootflasher.core.operations.OplusLockCheck
import com.example.otgfastbootflasher.core.operations.OplusScanResult
import com.example.otgfastbootflasher.core.operations.PortRomPlanBundle
import com.example.otgfastbootflasher.core.operations.PortRomPlanner
import com.example.otgfastbootflasher.core.fastboot.FastbootIdentityReader
import com.example.otgfastbootflasher.core.fastboot.LinkTestListener
import com.example.otgfastbootflasher.core.fastboot.LinkTestResult
import com.example.otgfastbootflasher.core.firmware.AndroidSparse
import com.example.otgfastbootflasher.core.firmware.VbmetaPatcher
import com.example.otgfastbootflasher.core.firmware.BoundedIo
import com.example.otgfastbootflasher.core.firmware.ChecksumReference
import com.example.otgfastbootflasher.core.firmware.ChecksumState
import com.example.otgfastbootflasher.core.firmware.FirmwareImage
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
import com.example.otgfastbootflasher.core.operations.ResumePoint
import com.example.otgfastbootflasher.core.operations.OverallStatus
import com.example.otgfastbootflasher.core.operations.SideloadEngine
import com.example.otgfastbootflasher.core.operations.SideloadListener
import com.example.otgfastbootflasher.core.operations.SideloadReport
import com.example.otgfastbootflasher.core.operations.SuperSpace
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
import com.example.otgfastbootflasher.data.UpdateCleanupReceiver
import com.example.otgfastbootflasher.data.UpdateDownloadCancelledException
import com.example.otgfastbootflasher.data.UpdateRepository
import com.example.otgfastbootflasher.core.update.CurrentBuild
import com.example.otgfastbootflasher.core.update.Sha256Check
import com.example.otgfastbootflasher.core.update.UpdateChecker
import com.example.otgfastbootflasher.core.update.UpdateStatus
import com.example.otgfastbootflasher.firmware.AssetImageSource
import com.example.otgfastbootflasher.firmware.FirmwareImporter
import com.example.otgfastbootflasher.firmware.ImportException
import com.example.otgfastbootflasher.firmware.UriImageSource
import com.example.otgfastbootflasher.usb.OpenResult
import com.example.otgfastbootflasher.usb.UsbCandidate
import com.example.otgfastbootflasher.usb.UsbController
import com.example.otgfastbootflasher.usb.UsbScan
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

enum class LinkKind { NONE, FASTBOOT, ADB }

sealed class UpdateDownloadState {
    data object Idle : UpdateDownloadState()
    data class Downloading(val downloadedBytes: Long, val totalBytes: Long) : UpdateDownloadState()
    /** [verified] is true only when the file's SHA-256 was checked against a hash published in the release notes. */
    data class ReadyToInstall(val file: File, val fileName: String, val build: Int, val verified: Boolean) : UpdateDownloadState()
    data class Failed(val message: String) : UpdateDownloadState()
}
enum class PlanKind { FLASH, RESTORE, PORT_ROM, ERASE, WIPE, UNLOCK, SLOT, REBOOT }

/**
 * A plan that stopped at a step which can safely be repeated. Everything needed to continue it is kept here so a resume
 * runs exactly the plan the user confirmed (never a rebuilt one) with exactly the confirmations they gave for it.
 */
class PausedRun(
    val plan: OperationPlan,
    val pkg: FirmwarePackage?,
    val checksum: ChecksumState,
    val approvals: Approvals,
    val kind: PlanKind,
    val title: String,
    val resume: ResumePoint,
)

class FlashRow(val imageName: String, val size: Long, initialPartition: String) {
    /** Nothing is selected by default: packages are never flashed blindly. */
    var include by mutableStateOf(false)
    var partition by mutableStateOf(initialPartition)
    var disableVerity by mutableStateOf(false)
    var disableVerification by mutableStateOf(false)
}

/** The user's manual confirmation of the target product and partitions, captured at the moment they ticked the box. */
data class ManualConfirm(val product: String, val partitions: Set<String>)

class PreflightLine(val step: String, val decision: SafetyDecision)

data class TerminalImageFile(
    val uri: Uri,
    val name: String,
    val sizeBytes: Long,
    val sparseRawBytes: Long?,
) {
    val isSparse: Boolean get() = sparseRawBytes != null
    val effectiveRawBytes: Long get() = sparseRawBytes ?: sizeBytes
}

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
    /** True while a "Read device info" is running, so the button can show it instead of looking dead. */
    var infoReading by mutableStateOf(false); private set
    /** When the last successful device-info read finished (epoch ms), shown next to the button. */
    var infoReadAtMs by mutableStateOf<Long?>(null); private set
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

    fun updateCableTestBeforeRestore(value: Boolean) {
        cableTestBeforeRestore = value
        prefs.edit().putBoolean("cableTestBeforeRestore", value).apply()
    }

    fun updateRequireDeclaredSideloadDevice(value: Boolean) {
        requireDeclaredSideloadDevice = value
        prefs.edit().putBoolean("requireDeclaredSideloadDevice", value).apply()
    }

    // ------------------------------------------------------------------ app updates (GitHub release, see docs/UPDATES.md)
    private val updateRepository = UpdateRepository()
    private val updateDownloadCancel = AtomicBoolean(false)
    var autoCheckUpdates by mutableStateOf(prefs.getBoolean("autoCheckUpdates", true)); private set

    /** Material You: take the app colours from the wallpaper on Android 12 and newer. Does nothing on older Android. */
    var useDynamicColor by mutableStateOf(prefs.getBoolean("useDynamicColor", true)); private set

    fun updateUseDynamicColor(value: Boolean) {
        useDynamicColor = value
        prefs.edit().putBoolean("useDynamicColor", value).apply()
    }
    var updateStatus by mutableStateOf<UpdateStatus?>(null); private set
    var updateChecking by mutableStateOf(false); private set
    var updateMessage by mutableStateOf<String?>(null); private set
    var updateDownloadState by mutableStateOf<UpdateDownloadState>(UpdateDownloadState.Idle); private set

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
                val ctx = getApplication<Application>()
                if (status is UpdateStatus.UpToDate) {
                    UpdateCleanupReceiver.cleanupCachedUpdates(ctx)
                }
                val existingReady = if (status is UpdateStatus.Available) {
                    val safeName = status.asset.name.substringAfterLast('/').ifBlank { "update.apk" }
                    val candidate = File(UpdateCleanupReceiver.updatesDir(ctx), safeName)
                    if (candidate.isFile && candidate.length() > 0L) {
                        // A file left in the cache is hashed again; it is never trusted just because it has the right name.
                        val check = try {
                            Sha256Check.check(candidate, status.sha256)
                        } catch (_: java.io.IOException) {
                            Sha256Check.Result.MISMATCH // unreadable: discard it rather than offer it
                        }
                        when (check) {
                            Sha256Check.Result.VERIFIED -> UpdateDownloadState.ReadyToInstall(candidate, safeName, status.build, verified = true)
                            Sha256Check.Result.NO_HASH_PUBLISHED -> UpdateDownloadState.ReadyToInstall(candidate, safeName, status.build, verified = false)
                            Sha256Check.Result.MISMATCH -> { candidate.delete(); null }
                        }
                    } else null
                } else null
                postUi {
                    updateStatus = status
                    updateChecking = false
                    if (updateDownloadState !is UpdateDownloadState.Downloading) {
                        updateDownloadState = existingReady ?: UpdateDownloadState.Idle
                    }
                }
            } catch (e: Exception) {
                postUi {
                    updateChecking = false
                    if (manual) updateMessage = "Could not check for updates: ${e.message}"
                }
            }
        }
    }

    /** Downloads the release APK inside the app, checks its SHA-256 when the release publishes one, and prepares it for installation. */
    fun downloadUpdate(available: UpdateStatus.Available) {
        val repo = BuildConfig.UPDATE_REPO
        if (!UpdateChecker.isValidRepo(repo)) return
        if (updateDownloadState is UpdateDownloadState.Downloading) return
        updateDownloadCancel.set(false)
        updateMessage = null
        updateDownloadState = UpdateDownloadState.Downloading(0L, available.asset.size)
        viewModelScope.launch(Dispatchers.IO) {
            val ctx = getApplication<Application>()
            val dir = UpdateCleanupReceiver.updatesDir(ctx)
            UpdateCleanupReceiver.cleanupCachedUpdates(ctx)
            val safeName = available.asset.name.substringAfterLast('/').ifBlank { "update.apk" }
            val dest = File(dir, safeName)
            try {
                val downloaded = updateRepository.downloadApk(
                    url = available.asset.url,
                    repo = repo,
                    destFile = dest,
                    expectedSha256 = available.sha256,
                    cancelled = { updateDownloadCancel.get() },
                    onProgress = { done, total ->
                        postUi {
                            if (updateDownloadState is UpdateDownloadState.Downloading) {
                                updateDownloadState = UpdateDownloadState.Downloading(done, total)
                            }
                        }
                    },
                )
                postUi {
                    // downloadApk throws on a mismatch, so a non-blank published hash means it was checked.
                    updateDownloadState = UpdateDownloadState.ReadyToInstall(downloaded, safeName, available.build, verified = !available.sha256.isNullOrBlank())
                }
            } catch (_: UpdateDownloadCancelledException) {
                postUi { updateDownloadState = UpdateDownloadState.Idle }
            } catch (e: Exception) {
                postUi { updateDownloadState = UpdateDownloadState.Failed(e.message ?: "Download failed.") }
            }
        }
    }

    fun cancelUpdateDownload() {
        updateDownloadCancel.set(true)
    }

    // ------------------------------------------------------------------ plan draft and confirmations
    var planKind by mutableStateOf(PlanKind.FLASH)
    val flashRows = mutableStateListOf<FlashRow>()
    var rebootAfterFlash by mutableStateOf(false)
    var restorePhase by mutableStateOf(RestorePhase.BOOTLOADER_PHYSICAL)
    /** Off by default: after the last stage the app stays connected and asks what to do next (see the finish card). */
    var restoreRebootAfterPhase2 by mutableStateOf(false)
    var includeBundledOplusImages by mutableStateOf(false); private set
    var portUseRootInitBoot by mutableStateOf(false)
    var portRebootAfter by mutableStateOf(false)
    var portSuperOnly by mutableStateOf(false)
    var portDisableAvbOnVbmeta by mutableStateOf(false)
    private val bundledOplusImages: List<FirmwareImage> by lazy { importer.loadBundledOplusImages() }
    var restorePhase2RebootTarget by mutableStateOf(RebootTarget.RECOVERY)
    var erasePartition by mutableStateOf("")
    var slotInput by mutableStateOf("")
    var rebootTarget by mutableStateOf(RebootTarget.NORMAL)
    /** What the "Delete all data" plan does when it finishes: null = stay connected. */
    var wipeRebootTarget by mutableStateOf<RebootTarget?>(null)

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
    /** Set when a plan stopped at a repeatable step; null otherwise. See [resumePausedRun]. */
    var pausedRun by mutableStateOf<PausedRun?>(null); private set
    /** After a successful stock restore or data wipe that left the phone connected: show "what next?". */
    var finishFor by mutableStateOf<PlanKind?>(null); private set

    // ------------------------------------------------------------------ expert fastboot terminal
    var commandWindowEnabled by mutableStateOf(false)
    var commandRunning by mutableStateOf(false); private set
    val commandOutput = mutableStateListOf<String>()
    val commandHistory = mutableStateListOf<String>()
    var terminalImage by mutableStateOf<TerminalImageFile?>(null); private set
    var commandTransferProgress by mutableStateOf<Pair<Long, Long>?>(null); private set
    var commandCancellable by mutableStateOf(false); private set
    /** Latest FastbootD scan for missing/placeholder OPLUS factory partitions, tied to that phone's serial. */
    var lastOplusScan by mutableStateOf<OplusScanResult?>(null); private set
    private val terminalCancelFlag = AtomicBoolean(false)

    // ------------------------------------------------------------------ adb universal debloater
    var debloatApps by mutableStateOf<List<InstalledAppEntry>>(emptyList()); private set
    var debloatLoading by mutableStateOf(false); private set
    var debloatBusyPkg by mutableStateOf<String?>(null); private set
    val debloatLog = mutableStateListOf<String>()
    var cableTestResult by mutableStateOf<LinkTestResult?>(null); private set
    var cableTestAtMs by mutableStateOf<Long?>(null); private set
    @Volatile private var cableTestPassedSession = -1L
    var cableTestBeforeRestore by mutableStateOf(prefs.getBoolean("cableTestBeforeRestore", true)); private set
    /** Number of the current USB connection; changes every time the phone is (re)connected. */
    var connectionNumber by mutableStateOf(0L); private set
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
            val ctx = getApplication<Application>()
            val lastInstalled = prefs.getString("lastInstalledVersion", null)
            if (lastInstalled != BuildConfig.VERSION_NAME) {
                UpdateCleanupReceiver.cleanupCachedUpdates(ctx)
                prefs.edit().putString("lastInstalledVersion", BuildConfig.VERSION_NAME).apply()
            } else {
                UpdateCleanupReceiver.cleanupPartialUpdates(ctx)
            }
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
        postUi { connectionNumber = sid }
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
            includeBundledOplusImages = false
            recoverySnapshot = null
            recoveryVerdict = null
            adbProps = emptyMap()
            adbState = null
            adbConnectionState = AdbConnectionState.UNKNOWN
            transitionStatus = tStatus
            preflight = null
            sideloadPreflight = null
            finishFor = null
            refreshUsb()
        }
    }

    // ================================================================== read-only Fastboot / ADB / Recovery

    fun refreshInfo() {
        if (infoReading) return
        infoReading = true
        viewModelScope.launch(io) {
            try {
                refreshSnapshotBlocking(notifyTransition = false)
            } finally {
                postUi { infoReading = false }
            }
        }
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
                updateMissingOplusCache(snap)
                verdict = v
                infoReadAtMs = System.currentTimeMillis()
                transitionStatus = tStatus
                autoSelectActiveSlotForFlashRows(snap.currentSlot, autoProfile)
                if (snap.mode == DeviceMode.FASTBOOTD && planKind == PlanKind.RESTORE) {
                    restorePhase = RestorePhase.FASTBOOTD_LOGICAL
                }
                // Coming back in the bootloader right after Phase 2: the next stage is the radio firmware, if there is any.
                if (snap.mode == DeviceMode.FASTBOOT_BOOTLOADER && planKind == PlanKind.RESTORE &&
                    restorePhase == RestorePhase.FASTBOOTD_LOGICAL && currentRestoreBundle()?.firmwareItems?.isNotEmpty() == true
                ) {
                    restorePhase = RestorePhase.BOOTLOADER_FIRMWARE
                }
            }
            log.add("Read device info: mode=${snap.mode}, product=${snap.product ?: "(none)"}, profile=${autoProfile?.id ?: "(none)"}, verified=${v is IdentityVerdict.Verified}, variables=${snap.rawVars.size}")
            snap.varAllNote?.let { log.add("getvar:all gave no variables: $it") }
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
        finishFor = null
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

    fun loadDebloatApps() {
        if (running || debloatLoading || debloatBusyPkg != null) return
        val client = adb
        if (client == null || linkKind != LinkKind.ADB || adbConnectionState != AdbConnectionState.DEVICE) {
            errorMessage = "Connect a booted Android phone with USB Debugging enabled first."
            return
        }
        debloatLoading = true
        viewModelScope.launch(io) {
            try {
                val list = client.listInstalledApps()
                log.add("Debloater loaded ${list.size} packages via ADB")
                postUi {
                    debloatApps = list
                    debloatLog.add(0, "Loaded ${list.size} packages from device.")
                }
            } catch (e: Exception) {
                log.add("Debloater list failed: ${e.message}")
                postUi { errorMessage = "Could not list packages: ${e.message}" }
            } finally {
                postUi { debloatLoading = false }
            }
        }
    }

    fun debloatUninstall(entry: InstalledAppEntry) = runDebloatAction(entry, "Uninstall (User 0)") { it.uninstallPackageForUser0(entry.packageName) }
    fun debloatDisable(entry: InstalledAppEntry) = runDebloatAction(entry, "Disable") { it.disablePackageForUser0(entry.packageName) }
    fun debloatRestore(entry: InstalledAppEntry) = runDebloatAction(entry, "Restore") { it.restorePackageForUser0(entry.packageName) }

    private fun runDebloatAction(entry: InstalledAppEntry, verb: String, action: (AdbClient) -> AdbPackageOpResult) {
        if (running || debloatLoading || debloatBusyPkg != null) return
        val client = adb
        if (client == null || linkKind != LinkKind.ADB || adbConnectionState != AdbConnectionState.DEVICE) {
            errorMessage = "Connect a booted Android phone with USB Debugging enabled first."
            return
        }
        debloatBusyPkg = entry.packageName
        viewModelScope.launch(io) {
            try {
                val res = action(client)
                val line = when (res) {
                    is AdbPackageOpResult.Succeeded -> "$verb ${entry.appName} (${entry.packageName}): OK (${res.output})"
                    is AdbPackageOpResult.Failed -> "$verb ${entry.appName} (${entry.packageName}): FAILED (${res.reason})"
                }
                log.add("Debloater: $line")
                val refreshed = try { client.listInstalledApps() } catch (_: Exception) { null }
                postUi {
                    debloatLog.add(0, line)
                    if (debloatLog.size > 50) debloatLog.removeAt(debloatLog.lastIndex)
                    if (refreshed != null) debloatApps = refreshed
                }
            } finally {
                postUi { debloatBusyPkg = null }
            }
        }
    }

    fun clearCommandOutput() {
        commandOutput.clear()
    }

    fun clearTerminalImage() {
        terminalImage = null
    }

    fun cancelTerminalFlash() {
        if (commandRunning && commandCancellable) {
            terminalCancelFlag.set(true)
            commandOutput += "[cancel requested — stopping transfer...]"
        }
    }

    fun selectTerminalImage(uri: Uri, onReady: ((TerminalImageFile) -> Unit)? = null) {
        viewModelScope.launch(io) {
            try {
                val resolver = app.contentResolver
                var name = uri.lastPathSegment?.substringAfterLast('/') ?: "image.img"
                var size = -1L
                resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
                    if (c.moveToFirst()) {
                        val ni = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        val si = c.getColumnIndex(OpenableColumns.SIZE)
                        if (ni >= 0 && !c.isNull(ni)) name = c.getString(ni)
                        if (si >= 0 && !c.isNull(si)) size = c.getLong(si)
                    }
                }
                if (size <= 0L) {
                    size = try {
                        resolver.openAssetFileDescriptor(uri, "r")?.use { it.length } ?: -1L
                    } catch (_: Exception) { -1L }
                }
                if (size <= 0L) {
                    postUi { errorMessage = "Selected image '$name' reports no readable size or is empty." }
                    return@launch
                }
                val sparseRaw = try {
                    resolver.openInputStream(uri)?.use { AndroidSparse.sparseRawSize(it) }
                } catch (_: Exception) { null }
                val img = TerminalImageFile(uri = uri, name = name, sizeBytes = size, sparseRawBytes = sparseRaw)
                postUi {
                    terminalImage = img
                    val kindDesc = if (img.sparseRawBytes != null) {
                        "SPARSE (${img.sizeBytes} bytes on disk -> ${img.sparseRawBytes} bytes raw)"
                    } else {
                        "RAW (${img.sizeBytes} bytes)"
                    }
                    commandOutput += "[image] Selected ${img.name} · $kindDesc"
                    onReady?.invoke(img)
                }
            } catch (e: Exception) {
                postUi { errorMessage = "Could not inspect selected image: ${e.message ?: e.javaClass.simpleName}" }
            }
        }
    }

    fun updateMissingOplusCache(snap: DeviceSnapshot?, profile: DeviceProfile? = selectedProfile) {
        if (snap != null && snap.mode == DeviceMode.FASTBOOTD && snap.rawVars.isNotEmpty()) {
            lastOplusScan = OplusScanResult(
                serial = snap.serial,
                missing = RestorePlanner.findMissingOplusPartitions(snap.rawVars, snap.currentSlot, profile),
                bundledStubInstalled = OplusLockCheck.detectBundledStub(snap.rawVars, snap.currentSlot),
            )
        }
    }

    fun runFastbootTerminalFlash(
        parsed: ParsedFastbootCommand,
        image: TerminalImageFile,
        overrideConfirmed: Boolean = false,
    ) {
        if (running || commandRunning) return
        val part = parsed.flashPartition ?: return
        val fb = fastboot
        if (fb == null || linkKind != LinkKind.FASTBOOT) {
            errorMessage = "Connect a phone in Fastboot or FastbootD mode first."
            return
        }
        when (val gate = FastbootCommandParser.evaluateTerminalFlash(part, selectedProfile, snapshot)) {
            is TerminalFlashGate.Refused -> {
                errorMessage = gate.reason
                return
            }
            is TerminalFlashGate.RequiresOverride -> {
                if (!overrideConfirmed) {
                    errorMessage = gate.reason
                    return
                }
            }
            TerminalFlashGate.AllowedByProfile -> Unit
        }
        terminalCancelFlag.set(false)
        commandRunning = true
        commandCancellable = true
        commandTransferProgress = 0L to image.sizeBytes
        val avbFlags = VbmetaPatcher.formatFlags(parsed.disableVerity, parsed.disableVerification)
        val flagPrefix = if (avbFlags.isEmpty()) "" else "$avbFlags "
        val cmdLine = "fastboot ${flagPrefix}flash $part ${image.name}"
        if (commandHistory.firstOrNull() != cmdLine) {
            commandHistory.add(0, cmdLine)
            if (commandHistory.size > 20) commandHistory.removeAt(commandHistory.lastIndex)
        }
        val flagNote = if (avbFlags.isEmpty()) "" else " · $avbFlags"
        commandOutput += "$ $cmdLine   [wire: flash:$part · ${image.sizeBytes} bytes$flagNote]"
        log.add("Terminal flash: $part <- ${image.name} (${image.sizeBytes} bytes$flagNote)")
        viewModelScope.launch(io) {
            val started = SystemClock.elapsedRealtime()
            var lastUiProgressMs = 0L
            try {
                val maxDl = snapshot?.maxDownloadSize
                    ?: try { SuperSpace.parseSize(fb.getVar("max-download-size")) } catch (_: Exception) { null }
                val isFastbootd = snapshot?.mode == DeviceMode.FASTBOOTD ||
                    try { fb.getVar("is-userspace").equals("yes", ignoreCase = true) } catch (_: Exception) { false }
                val source = UriImageSource(app.contentResolver, image.uri, image.name, image.sizeBytes)
                val res = fb.runFlashImage(
                    partition = part,
                    source = source,
                    maxDownloadBytes = maxDl,
                    fastbootdMode = isFastbootd,
                    disableVerity = parsed.disableVerity,
                    disableVerification = parsed.disableVerification,
                    cancel = CancelSignal { terminalCancelFlag.get() },
                    listener = object : FastbootActivityListener {
                        override fun onInfo(message: String) = postUi { commandOutput += "  (bootloader) $message" }
                        override fun onTransfer(bytesDone: Long, bytesTotal: Long) {
                            val now = SystemClock.elapsedRealtime()
                            if (bytesDone >= bytesTotal || now - lastUiProgressMs >= 150L) {
                                lastUiProgressMs = now
                                postUi { commandTransferProgress = bytesDone to bytesTotal }
                            }
                        }
                        override fun onPointOfNoReturn() = postUi { commandCancellable = false }
                    },
                )
                val elapsed = (SystemClock.elapsedRealtime() - started).coerceAtLeast(0L)
                when (res) {
                    is FastbootResult.Okay -> {
                        val suffix = if (res.message.isBlank()) "" else " (${res.message})"
                        log.add("Terminal flash OKAY$suffix [$elapsed ms]")
                        postUi { commandOutput += "OKAY$suffix [$elapsed ms]" }
                    }
                    is FastbootResult.Failed -> {
                        log.add("Terminal flash FAILED: ${res.message} [$elapsed ms]")
                        postUi { commandOutput += "FAILED: ${res.message.ifBlank { "(no message)" }} [$elapsed ms]" }
                    }
                }
            } catch (e: FastbootCancelledException) {
                val elapsed = (SystemClock.elapsedRealtime() - started).coerceAtLeast(0L)
                log.add("Terminal flash cancelled: ${e.message} [$elapsed ms]")
                postUi {
                    commandOutput += "CANCELLED: ${e.message ?: "Stopped before flash"} — reconnect USB before running more commands [$elapsed ms]"
                    needReconnect = true
                }
            } catch (e: Exception) {
                val elapsed = (SystemClock.elapsedRealtime() - started).coerceAtLeast(0L)
                log.add("Terminal flash error: ${e.message} [$elapsed ms]")
                postUi { commandOutput += "ERROR: ${e.message ?: e.javaClass.simpleName} [$elapsed ms]" }
            } finally {
                postUi {
                    commandCancellable = false
                    commandTransferProgress = null
                    commandRunning = false
                }
            }
        }
    }

    fun runFastbootTerminalCommand(parsed: ParsedFastbootCommand) {
        if (running || commandRunning) return
        val fb = fastboot
        if (fb == null || linkKind != LinkKind.FASTBOOT) {
            errorMessage = "Connect a phone in Fastboot or FastbootD mode first."
            return
        }
        commandRunning = true
        if (commandHistory.firstOrNull() != parsed.displayCommand) {
            commandHistory.add(0, parsed.displayCommand)
            if (commandHistory.size > 20) commandHistory.removeAt(commandHistory.lastIndex)
        }
        commandOutput += "$ ${parsed.displayCommand}   [wire: ${parsed.wireCommand}]"
        log.add("Terminal command: ${parsed.wireCommand}")
        viewModelScope.launch(io) {
            val started = SystemClock.elapsedRealtime()
            try {
                val res = fb.runCommand(
                    parsed.wireCommand,
                    listener = object : FastbootActivityListener {
                        override fun onInfo(message: String) = postUi { commandOutput += "  (bootloader) $message" }
                    },
                )
                val elapsed = (SystemClock.elapsedRealtime() - started).coerceAtLeast(0L)
                when (res) {
                    is FastbootResult.Okay -> {
                        val suffix = if (res.message.isBlank()) "" else " (${res.message})"
                        log.add("Terminal OKAY$suffix [$elapsed ms]")
                        postUi {
                            commandOutput += "OKAY$suffix [$elapsed ms]"
                            if (parsed.expectsDisconnect) {
                                needReconnect = true
                                snapshot = null
                                verified = null
                                verdict = null
                            }
                        }
                    }
                    is FastbootResult.Failed -> {
                        log.add("Terminal FAILED: ${res.message} [$elapsed ms]")
                        postUi { commandOutput += "FAILED: ${res.message.ifBlank { "(no message)" }} [$elapsed ms]" }
                    }
                }
            } catch (e: Exception) {
                val elapsed = (SystemClock.elapsedRealtime() - started).coerceAtLeast(0L)
                log.add("Terminal error: ${e.message} [$elapsed ms]")
                postUi {
                    commandOutput += "ERROR: ${e.message ?: e.javaClass.simpleName} [$elapsed ms]"
                    if (parsed.expectsDisconnect) needReconnect = true
                }
            } finally {
                postUi { commandRunning = false }
            }
        }
    }

    fun runAdbTerminalCommand(parsed: ParsedAdbCommand) {
        if (running || commandRunning) return
        val client = adb
        if (client == null || linkKind != LinkKind.ADB) {
            errorMessage = "Connect a phone in ADB mode (USB Debugging enabled) first."
            return
        }
        commandRunning = true
        if (commandHistory.firstOrNull() != parsed.displayCommand) {
            commandHistory.add(0, parsed.displayCommand)
            if (commandHistory.size > 20) commandHistory.removeAt(commandHistory.lastIndex)
        }
        commandOutput += "$ ${parsed.displayCommand}"
        log.add("ADB terminal: ${parsed.service}")
        viewModelScope.launch(io) {
            val started = SystemClock.elapsedRealtime()
            try {
                val out = client.runTerminalService(parsed.service).trimEnd()
                val elapsed = (SystemClock.elapsedRealtime() - started).coerceAtLeast(0L)
                val lines = if (out.isEmpty()) emptyList() else out.lines().takeLast(200)
                log.add("ADB terminal done (${lines.size} line(s)) [$elapsed ms]")
                postUi {
                    lines.forEach { commandOutput += it }
                    commandOutput += "[done in $elapsed ms]"
                    if (parsed.expectsDisconnect) needReconnect = true
                }
            } catch (e: Exception) {
                val elapsed = (SystemClock.elapsedRealtime() - started).coerceAtLeast(0L)
                log.add("ADB terminal error: ${e.message} [$elapsed ms]")
                postUi {
                    commandOutput += if (parsed.expectsDisconnect) {
                        "Device disconnected as expected after reboot [$elapsed ms]"
                    } else {
                        "ERROR: ${e.message ?: e.javaClass.simpleName} [$elapsed ms]"
                    }
                    if (parsed.expectsDisconnect) needReconnect = true
                }
            } finally {
                postUi { commandRunning = false }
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
                    updateMissingOplusCache(snap)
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
            includeBundledOplusImages = false
            pausedRun = null // its images came from the old package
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
        includeBundledOplusImages = false
        pausedRun = null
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
        if (PortRomPlanner.isPortRomPackage(pkg)) {
            planKind = PlanKind.PORT_ROM
            portUseRootInitBoot = false
            portRebootAfter = false
            portSuperOnly = false
            portDisableAvbOnVbmeta = false
        } else if (pkg.logicalPartitions.isNotEmpty() || pkg.images.size > 4) {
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

    fun clearConfirmations() {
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

    fun toggleBundledOplusImages(on: Boolean) {
        includeBundledOplusImages = on
        clearConfirmations()
    }

    private fun effectiveFirmware(): FirmwarePackage? {
        val base = firmware ?: return null
        if (planKind != PlanKind.RESTORE || !includeBundledOplusImages) return base
        // Only inject partitions that are actually missing or <= 4096 B on the connected phone
        // so a genuine my_company or my_preload already present in 'super' is never overwritten.
        val missingTargets = RestorePlanner.findMissingOplusPartitions(
            deviceVars = snapshot?.rawVars.orEmpty(),
            currentSlot = snapshot?.currentSlot,
            profile = selectedProfile,
        )
        if (missingTargets.isEmpty()) return base
        val missingBases = missingTargets.map { it.lowercase().removeSuffix("_a").removeSuffix("_b") }.toSet()
        return base.withExtraLogicalImages(bundledOplusImages, onlyBases = missingBases)
    }

    fun currentPortRomBundle(): PortRomPlanBundle? {
        val pkg = firmware ?: return null
        return PortRomPlanner.build(
            pkg = pkg,
            profile = selectedProfile,
            currentSlot = snapshot?.currentSlot,
            useRootedInitBoot = portUseRootInitBoot,
            rebootAfter = portRebootAfter,
            superOnly = portSuperOnly,
            disableAvbOnVbmeta = portDisableAvbOnVbmeta,
        )
    }

    fun currentRestoreBundle(): RestorePlanBundle? {
        val pkg = effectiveFirmware() ?: return null
        return RestorePlanner.build(
            pkg = pkg,
            profile = selectedProfile,
            currentSlot = snapshot?.currentSlot,
            rebootAfterPhase2 = restoreRebootAfterPhase2,
            phase2RebootTarget = restorePhase2RebootTarget,
            deviceVars = snapshot?.rawVars.orEmpty(),
        )
    }

    /** Builds the plan from the current draft. The plan may be invalid; [OperationPlan.problems] says why. */
    fun currentPlan(): OperationPlan {
        val pkg = effectiveFirmware()
        val steps: List<OperationStep> = when (planKind) {
            PlanKind.FLASH -> {
                val flashes = flashRows.filter { it.include }.map { r ->
                    val img = pkg?.image(r.imageName)
                    val targetPart = r.partition.trim()
                    val isVbmeta = VbmetaPatcher.isVbmetaPartition(targetPart)
                    OperationStep.Flash(
                        partition = targetPart,
                        imageName = r.imageName,
                        imageSize = img?.size ?: 0L,
                        imageSha256 = img?.sha256.orEmpty(),
                        disableVerity = isVbmeta && r.disableVerity,
                        disableVerification = isVbmeta && r.disableVerification,
                    )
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
                        RestorePhase.BOOTLOADER_FIRMWARE -> bundle.phase3Plan.steps
                    }
                }
            }
            PlanKind.PORT_ROM -> {
                val bundle = currentPortRomBundle()
                if (bundle == null || bundle.blockingProblems.isNotEmpty()) emptyList() else bundle.plan.steps
            }
            PlanKind.ERASE -> if (erasePartition.isBlank()) emptyList() else listOf(OperationStep.Erase(erasePartition.trim()))
            PlanKind.WIPE -> RestorePlanner.buildDataWipe(selectedProfile, wipeRebootTarget).steps
            PlanKind.UNLOCK -> listOf(OperationStep.Unlock)
            PlanKind.SLOT -> if (slotInput.isBlank()) emptyList() else listOf(OperationStep.SetActiveSlot(slotInput.trim()))
            PlanKind.REBOOT -> listOf(OperationStep.Reboot(rebootTarget))
        }
        val pkgLabel = if (planKind == PlanKind.FLASH || planKind == PlanKind.RESTORE || planKind == PlanKind.PORT_ROM) pkg?.label else null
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
        dataWipeBackupConfirmed = backupConfirmed,
        manualTargetProduct = manualConfirm?.product,
        manualPartitions = manualConfirm?.partitions ?: emptySet(),
    )

    private fun policy() = SafetyPolicy.standard(SafetyConfig(requireTrustedChecksum = requireChecksum))

    /** Dry run: asks the safety policy about every destructive step using a fresh device reading. Sends nothing destructive. */
    fun runPreflight(plan: OperationPlan) {
        val pkg = effectiveFirmware()
        val checksum = checksumState
        viewModelScope.launch(io) {
            val r = reader
            val snap = try { r?.read(sessionId) } catch (e: Exception) { null }
            val profile = resolveAndSelectProfileFor(snap?.product)
            val v = if (snap != null) {
                val verd = IdentityVerifier.verify(snap, profile)
                verified = (verd as? IdentityVerdict.Verified)?.identity
                postUi { snapshot = snap; verdict = verd; updateMissingOplusCache(snap) }
                verified
            } else {
                verified
            }
            val pkgLabel = if (planKind == PlanKind.FLASH || planKind == PlanKind.RESTORE || planKind == PlanKind.PORT_ROM) pkg?.label else null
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
    fun runPlan(plan: OperationPlan) = startRun(plan, null)

    /** Continues the paused plan at the step that stopped it. Uses the stored plan and confirmations, never a rebuilt plan. */
    fun resumePausedRun() {
        val p = pausedRun ?: return
        startRun(p.plan, p)
    }

    fun discardPausedRun() {
        pausedRun = null
        log.add("Paused run discarded by the user")
    }

    private fun beginRunState(title: String, firstPhase: String) {
        running = true
        needReconnect = false
        lastReport = null
        lastSideloadReport = null
        cancelFlag.set(false)
        runTitle = title
        phase = firstPhase
        progress = null
        cancellable = true
        errorMessage = null
        finishFor = null
    }

    private fun startRun(planIn: OperationPlan, paused: PausedRun?) {
        if (running) return
        val fb = fastboot
        val rd = reader
        if (fb == null || rd == null) { errorMessage = "No Fastboot device is connected."; return }
        val resuming = paused != null
        val pkg = if (paused != null) paused.pkg else effectiveFirmware()
        val checksum = paused?.checksum ?: checksumState
        val kind = paused?.kind ?: planKind
        val baseTitle = paused?.title ?: describePlanTitle(planIn, kind)
        val title = if (resuming) "Resumed: $baseTitle" else baseTitle
        val snapBefore = snapshot
        val mySession = sessionId
        // True when this run writes the built-in my_preload stub; remembered so the lock dialog can warn even if no
        // FastbootD scan is taken afterwards. Set after the run whether or not it succeeded (a failed run may have written it).
        val writesBundledStub = kind == PlanKind.RESTORE &&
            pkg?.images?.any { it.name == "my_preload.img" && it.source is AssetImageSource } == true
        beginRunState(title, "Starting")
        viewModelScope.launch(io) {
          try {
            val freshSnap = try { rd.read(sessionId) } catch (_: Exception) { snapBefore }
            val profile = resolveAndSelectProfileFor(freshSnap?.product)
            val v = if (freshSnap != null) {
                (IdentityVerifier.verify(freshSnap, profile) as? IdentityVerdict.Verified)?.identity
            } else {
                verified
            }
            val pkgLabel = if (kind == PlanKind.FLASH || kind == PlanKind.RESTORE || kind == PlanKind.PORT_ROM) pkg?.label else null
            // A resume runs the stored plan itself, never a rebuilt one.
            val effectivePlan = paused?.plan ?: OperationPlan.create(planIn.steps, profile?.id, pkgLabel)
            val approvals = paused?.approvals ?: approvals(effectivePlan.hash)

            // Cable test before the first flash of a stock restore (and after re-plugging for a resume).
            val wantsCableTest = cableTestBeforeRestore && kind == PlanKind.RESTORE &&
                effectivePlan.steps.any { it is OperationStep.Flash } && cableTestPassedSession != mySession
            if (wantsCableTest) {
                postUi { phase = "Cable test (nothing is written to the phone)" }
                val t = try { cableTestBlocking(fb, mySession) } catch (e: Exception) {
                    log.add("Cable test aborted by an unexpected error: ${e.message}")
                    null
                }
                if (t == null || !t.passed) {
                    val why = when {
                        t == null -> "The cable test could not be completed."
                        t.cancelled -> "The cable test was cancelled."
                        else -> "The cable test FAILED: ${t.failure ?: "unknown problem"}. Nothing was flashed."
                    }
                    if (t?.needsReconnect == true) verified = null
                    postUi {
                        running = false; cancellable = false; phase = ""; progress = null
                        errorMessage = "$why Try another cable or USB port (a short, good-quality cable, directly into the tablet), reconnect, and start again."
                        if (t?.needsReconnect == true) { needReconnect = true; verdict = null }
                    }
                    return@launch
                }
            }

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
                report = engine.execute(ctx, CancelSignal { cancelFlag.get() }, listener, paused?.resume)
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
            val newPaused = report?.resume?.let { PausedRun(effectivePlan, pkg, checksum, approvals, kind, baseTitle, it) }
            val succeeded = report?.overall == OverallStatus.SUCCEEDED
            postUi {
                if (writesBundledStub) {
                    lastOplusScan = OplusScanResult(
                        serial = freshSnap?.serial ?: snapBefore?.serial,
                        missing = emptyList(),
                        bundledStubInstalled = true,
                    )
                }
                lastReport = report
                needReconnect = needsReconn
                if (needsReconn) verdict = null
                running = false
                cancellable = false
                phase = ""
                progress = null
                // A resume that crashed before reporting keeps its earlier pause; nothing new was sent.
                pausedRun = newPaused ?: (if (report == null) paused else null)
                finishFor = if (succeeded && !needsReconn && (kind == PlanKind.RESTORE || kind == PlanKind.PORT_ROM || kind == PlanKind.WIPE)) kind else null
                if (newPaused != null) log.add("Paused at step ${newPaused.resume.nextIndex + 1} of ${effectivePlan.steps.size}: ${newPaused.resume.reason}")
                if (failure != null) errorMessage = "The operation stopped with an error: $failure"
                history.add(entry)
                val toSave = history.toList()
                viewModelScope.launch(Dispatchers.IO) { historyStore.save(toSave) }
                confirmationsAfterRun()
            }
          } catch (e: Exception) {
            // Anything unexpected before or around the engine: never leave the screen stuck on 'running'.
            log.add("Run aborted by an unexpected error: ${e.message ?: e}")
            postUi {
                running = false; cancellable = false; phase = ""; progress = null
                errorMessage = "The operation stopped with an unexpected error: ${e.message ?: e}. Check the phone, reconnect it and verify it again before doing anything else."
                needReconnect = true
            }
          }
        }
    }

    private fun confirmationsAfterRun() {
        manualConfirm = null; eraseConfirm = emptySet(); backupConfirmed = false; unlockConfirmProduct = null; preflight = null
    }

    // ------------------------------------------------------------------ cable test

    /**
     * Runs on the USB thread. Sends test data to the phone's download buffer and checks that every transfer completes.
     * Nothing is written to storage. It finds a cable or port that drops or stalls under load; it cannot prove the data
     * arrived intact (Fastboot has no checksum for downloads).
     */
    private fun cableTestBlocking(fb: FastbootClient, mySession: Long): LinkTestResult {
        val maxDl = snapshot?.maxDownloadSize ?: CABLE_TEST_ROUND_BYTES
        val round = minOf(CABLE_TEST_ROUND_BYTES, maxDl).coerceAtLeast(4096L)
        log.add("Cable test: sending ${CABLE_TEST_TOTAL_BYTES / (1L shl 20)} MiB of test data in pieces of ${round / (1L shl 20)} MiB (nothing is written to the phone)")
        val result = fb.linkTest(
            totalBytes = CABLE_TEST_TOTAL_BYTES,
            roundBytes = round,
            cancel = CancelSignal { cancelFlag.get() },
            listener = LinkTestListener { done, total ->
                val now = SystemClock.elapsedRealtime()
                if (now - lastProgressMs >= 100 || done == total) {
                    lastProgressMs = now
                    postUi { progress = done to total }
                }
            },
        )
        if (result.passed) cableTestPassedSession = mySession
        val speed = result.averageMbPerSecond
        log.add(
            when {
                result.passed -> "Cable test PASSED: ${formatMbPerSecond(speed)} on average, slowest piece ${formatMbPerSecond(result.slowestMbPerSecond)}"
                result.cancelled -> "Cable test cancelled"
                else -> "Cable test FAILED: ${result.failure}"
            },
        )
        postUi { cableTestResult = result; cableTestAtMs = System.currentTimeMillis() }
        return result
    }

    private fun formatMbPerSecond(v: Double?): String = if (v == null) "n/a" else "%.1f MB/s".format(v)

    /** The standalone "Test cable now" button. */
    fun runCableTest() {
        if (running) return
        val fb = fastboot
        if (fb == null) { errorMessage = "No Fastboot device is connected."; return }
        val mySession = sessionId
        beginRunState("Cable test", "Cable test (nothing is written to the phone)")
        viewModelScope.launch(io) {
            var result: LinkTestResult? = null
            try {
                result = cableTestBlocking(fb, mySession)
            } catch (e: Exception) {
                log.add("Cable test aborted by an unexpected error: ${e.message}")
                postUi { errorMessage = "The cable test stopped with an error: ${e.message}" }
            }
            if (result?.needsReconnect == true) verified = null
            postUi {
                running = false; cancellable = false; phase = ""; progress = null
                if (result?.needsReconnect == true) { needReconnect = true; verdict = null }
            }
        }
    }

    // ------------------------------------------------------------------ "what next?" after a finished restore or wipe

    /** Switches the plan screen to the optional "Delete all data" plan; the confirmations start empty. */
    fun startDataWipeFlow() {
        finishFor = null
        wipeRebootTarget = null
        selectPlanKind(PlanKind.WIPE)
    }

    fun dismissFinishCard() { finishFor = null }

    private fun describePlanTitle(plan: OperationPlan, kind: PlanKind): String {
        val flashes = plan.steps.filterIsInstance<OperationStep.Flash>()
        return when {
            kind == PlanKind.PORT_ROM -> "Port ROM flash (${flashes.size} image(s))"
            plan.steps.any { it is OperationStep.Erase && PartitionClasses.isUserData(it.partition) } -> "Delete all data (userdata + metadata)"
            plan.steps.any { it is OperationStep.DeleteLogicalPartition || it is OperationStep.CreateLogicalPartition } ->
                "Stock Restore Phase 2 (FastbootD: ${flashes.size} logical partition(s))"
            kind == PlanKind.RESTORE && flashes.isNotEmpty() && flashes.all { PartitionClasses.isFirmware(it.partition) } ->
                "Stock Restore Phase 3 (Bootloader: ${flashes.size} radio firmware image(s))"
            kind == PlanKind.RESTORE && flashes.isNotEmpty() ->
                "Stock Restore Phase 1 (Bootloader: ${flashes.size} boot/AVB image(s))"
            flashes.isNotEmpty() -> "Flash ${flashes.size} image(s)"
            plan.steps.any { it is OperationStep.Erase } -> "Erase partition"
            plan.steps.any { it is OperationStep.Unlock } -> "Unlock bootloader"
            plan.steps.any { it is OperationStep.SetActiveSlot } -> "Change active slot"
            else -> "Reboot"
        }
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
        /** Cable test: 256 MiB in pieces of at most 32 MiB (about 10-20 s over USB 2.0). */
        const val CABLE_TEST_TOTAL_BYTES = 256L * 1024 * 1024
        const val CABLE_TEST_ROUND_BYTES = 32L * 1024 * 1024
        /** How long after an acknowledged ADB reboot request the phone may stay connected before the log warns. */
        const val REBOOT_WATCHDOG_MS = 8_000L
    }
}
