package org.cyclingcommons.scout

import android.app.Application
import android.content.Intent
import android.net.Uri
import android.view.accessibility.AccessibilityManager
import androidx.core.content.FileProvider
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import org.cyclingcommons.scout.a11y.isTalkBackActive
import org.cyclingcommons.scout.cc.CcAccountState
import org.cyclingcommons.scout.cc.CcAuthException
import org.cyclingcommons.scout.cc.CcAuthManager
import org.cyclingcommons.scout.cc.CcBatchProgress
import org.cyclingcommons.scout.cc.CcBatchResult
import org.cyclingcommons.scout.cc.CcDiscoveryClient
import org.cyclingcommons.scout.cc.CcSentStore
import org.cyclingcommons.scout.cc.CcUploadClient
import org.cyclingcommons.scout.cc.ExtractedRideDrafts
import org.cyclingcommons.scout.cc.KeystoreCcTokenStore
import org.cyclingcommons.scout.cc.OpenSurfaceStretch
import org.cyclingcommons.scout.cc.RideDraftExtractor
import org.cyclingcommons.scout.cc.SentInboxRecord
import org.cyclingcommons.scout.domain.ScoutController
import org.cyclingcommons.scout.domain.ScoutUiState
import org.cyclingcommons.scout.domain.Timings
import org.cyclingcommons.scout.domain.TimerState
import org.cyclingcommons.scout.domain.VehicleCounter
import org.cyclingcommons.scout.recording.RideFile
import org.cyclingcommons.scout.recording.RideFiles
import org.cyclingcommons.scout.recording.RideFitSession
import org.cyclingcommons.scout.recording.RideForegroundService
import org.cyclingcommons.scout.recording.RideImagePrep
import org.cyclingcommons.scout.recording.RidePhoto
import org.cyclingcommons.scout.recording.RidePhotoStore
import org.cyclingcommons.scout.recording.RideRecoveryStore
import org.cyclingcommons.scout.recording.RideShare
import org.cyclingcommons.scout.recording.RideShareTarget
import org.cyclingcommons.scout.instance.InstanceConfigLoader
import org.cyclingcommons.scout.R
import org.cyclingcommons.scout.sensors.BearingSampler
import org.cyclingcommons.scout.sensors.LocationFix
import org.cyclingcommons.scout.sensors.LocationSampler
import org.cyclingcommons.scout.sensors.radar.RadarCoordinator
import org.cyclingcommons.scout.sensors.radar.RadarDeviceRow
import org.cyclingcommons.scout.sensors.radar.RadarStatus
import org.cyclingcommons.scout.sensors.radar.RadarTransport
import org.cyclingcommons.scout.ui.theme.ThemeMode
import java.io.File
import kotlin.math.roundToInt

enum class Screen {
    INTRO,
    RECOVERY,
    RIDE,
    SETTINGS,
    HELP,
    PAIR_RADAR,
    RIDE_PHOTOS,
    RIDES,
    SEND_TO_CC,
    SURFACE_END_PICKER,
}

enum class SendSourceKind { RIDE, STANDALONE_PHOTOS, SINGLE_PHOTO }

data class SendSessionState(
    val sourceKind: SendSourceKind,
    val sourceLabel: String,
    val sentKey: String,
    val fitFile: File? = null,
    val singlePhoto: RidePhoto? = null,
    val loading: Boolean = true,
    val loadError: String? = null,
    val extracted: ExtractedRideDrafts? = null,
    val sending: Boolean = false,
    val progress: CcBatchProgress? = null,
    val result: CcBatchResult? = null,
    val returnScreen: Screen = Screen.RIDES,
) {
    val allowManualExport: Boolean get() = sourceKind == SendSourceKind.RIDE
}

data class RecoveryPrompt(
    val elapsedLabel: String,
    val sampleCount: Long,
    val fitFileName: String,
)

data class PhotoDraft(
    val path: String,
    val capturedAtMs: Long,
    val lat: Double?,
    val lon: Double?,
    val accuracyM: Double?,
    val bearingDeg: Double?,
    val attachedToRide: Boolean,
    val fromCamera: Boolean = true,
    val usingPhoneLocation: Boolean = false,
)

data class RideUiModel(
    val screen: Screen = Screen.RIDE,
    val scout: ScoutUiState = ScoutUiState(),
    val elapsedSec: Long = 0L,
    val sampleCount: Long = 0L,
    val pendingTags: Int = 0,
    val hasLocationPermission: Boolean = false,
    /** Formatted last fix, or null while GPS has nothing yet. */
    val fixLabel: String? = null,
    val lastFitPath: String? = null,
    val radar: RadarStatus = RadarStatus(),
    val imperial: Boolean = false,
    val keepScreenOn: Boolean = false,
    val savePhotosToGallery: Boolean = true,
    val themeMode: ThemeMode = ThemeMode.SYSTEM,
    val rides: List<RideFile> = emptyList(),
    /** Transient rider hint (e.g. tapped a tile before recording). */
    val userMessage: String? = null,
    val recovery: RecoveryPrompt? = null,
    val showPhotoChooser: Boolean = false,
    /** Compressed JPEG + captured location/bearing waiting for title & note. */
    val photoDraft: PhotoDraft? = null,
    val viewingPhotos: List<RidePhoto> = emptyList(),
    val viewingRideName: String? = null,
    val viewingRideFileName: String? = null,
    val viewingStandalonePhotos: Boolean = false,
    /** Photos saved on the in-progress ride FIT. */
    val ridePhotoCount: Int = 0,
    /** Total photos saved outside any ride recording. */
    val standalonePhotoCount: Int = 0,
    /** Standalone photos not yet sent to the Scout inbox. */
    val unsentStandalonePhotoCount: Int = 0,
    /** Standalone photos already sent to the Scout inbox (kept locally until deleted). */
    val sentStandalonePhotoCount: Int = 0,
    /** True when at least one unsent ride or unsent standalone photo is waiting to share. */
    val hasUnsentToShare: Boolean = false,
    val atlasName: String? = null,
    val atlasReviewUrl: String? = null,
    val ccAccount: CcAccountState = CcAccountState(),
    val sentRecords: Map<String, SentInboxRecord> = emptyMap(),
    val sendSession: SendSessionState? = null,
    val editingOpenStretch: OpenSurfaceStretch? = null,
)

/**
 * Ride façade for the UI (TECHNICAL §4). Holds no radio logic of its own: the tagging
 * rules live in [ScoutController], the radar link in [RadarCoordinator], the file in
 * [RideFitSession].
 *
 * The tick loop is demand-driven — it samples at ~1 Hz while RUNNING, drops to 250 ms
 * only while a picker or lit tile is on screen, and suspends outright when the app is
 * idle so a backgrounded Scout costs nothing (SPEC §12.1).
 */
class RideViewModel(app: Application) : AndroidViewModel(app) {
    private val controller = ScoutController()
    private val vehicles = VehicleCounter()
    private val location = LocationSampler(app)
    private val bearingSampler = BearingSampler(app)
    private val radar = RadarCoordinator(app)
    private val appPrefs = AppPrefs(app)
    private val feedback = RideFeedback(app)
    private val recoveryStore = RideRecoveryStore(app)
    private val instance = InstanceConfigLoader.load(app)
    private val httpClient = OkHttpClient.Builder().build()
    private val scoutClientHeader = buildScoutClientHeader(app)
    private val ccDiscovery = CcDiscoveryClient(
        http = httpClient,
        cacheFile = File(app.cacheDir, "cc_discovery.json"),
    )
    private val ccAuth = CcAuthManager(
        http = httpClient,
        discovery = ccDiscovery,
        tokenStore = KeystoreCcTokenStore(app),
        scoutClientHeader = scoutClientHeader,
    )
    private val ccUpload = CcUploadClient(
        http = httpClient,
        discovery = ccDiscovery,
        auth = ccAuth,
        scoutClientHeader = scoutClientHeader,
    )
    private val ccSentStore = CcSentStore(app)

    private var fitSession: RideFitSession? = null
    private var pendingRecovery: RideRecoveryStore.PendingRecovery? = null

    private val _ui = MutableStateFlow(buildInitialUi(app))
    val ui: StateFlow<RideUiModel> = _ui.asStateFlow()

    /** Signals the tick loop to run again; conflated because one wake is enough. */
    private val wakeSignal = Channel<Unit>(Channel.CONFLATED)

    private var uiVisible = false
    private var lastSampleAt = 0L
    private var sampleCount = 0L
    private var rideStartedAtMs = 0L
    private var elapsedBeforePauseMs = 0L
    private var cameraCaptureFile: File? = null
    private var pendingPhotoFix: LocationFix? = null
    private var pendingPhotoBearingDeg: Double? = null
    private var viewingRideFile: File? = null

    private val accessibilityManager =
        app.getSystemService(AccessibilityManager::class.java)
    private val accessibilityListener =
        AccessibilityManager.AccessibilityStateChangeListener { syncTalkBackTimeouts() }
    private val touchExplorationListener =
        AccessibilityManager.TouchExplorationStateChangeListener { syncTalkBackTimeouts() }

    init {
        radar.onStatusChanged = ::wake
        accessibilityManager?.addAccessibilityStateChangeListener(accessibilityListener)
        accessibilityManager?.addTouchExplorationStateChangeListener(touchExplorationListener)
        syncTalkBackTimeouts()
        viewModelScope.launch {
            while (isActive) {
                val now = System.currentTimeMillis()
                tick(now)
                val delayMs = nextTickDelayMs(now)
                if (delayMs == null) {
                    wakeSignal.receive()
                } else {
                    withTimeoutOrNull(delayMs) { wakeSignal.receive() }
                }
            }
        }
        viewModelScope.launch {
            ccAuth.account.collect { account ->
                _ui.update { it.copy(ccAccount = account) }
            }
        }
        refreshPermissions()
    }

    private fun tick(nowMs: Long) {
        if (controller.onTick(nowMs)) {
            // Picker commit / timeout — same confirm/undo feedback as a tap.
            controller.takeFeedback()?.let { feedback.confirm(it.undone) }
        }
        if (controller.timer == TimerState.RUNNING && nowMs - lastSampleAt >= SAMPLE_INTERVAL_MS) {
            lastSampleAt = nowMs
            writeSample(nowMs)
            radar.onTick(nowMs)
        }
        publish(nowMs)
    }

    /** Null = nothing pending; park the loop until something wakes it. */
    private fun nextTickDelayMs(nowMs: Long): Long? {
        val animating = uiVisible && controller.needsTick(nowMs)
        if (controller.timer != TimerState.RUNNING) {
            return if (animating) ANIMATION_INTERVAL_MS else null
        }
        if (animating) return ANIMATION_INTERVAL_MS
        return (SAMPLE_INTERVAL_MS - (nowMs - lastSampleAt)).coerceIn(1L, SAMPLE_INTERVAL_MS)
    }

    private fun wake() {
        wakeSignal.trySend(Unit)
    }

    private fun syncTalkBackTimeouts(nowMs: Long = System.currentTimeMillis()) {
        val scale = if (getApplication<Application>().isTalkBackActive()) {
            Timings.TALKBACK_TIMEOUT_SCALE
        } else {
            1
        }
        controller.setTimeoutScale(scale, nowMs)
    }

    /** Driven by the activity lifecycle: while hidden, only recording keeps ticking. */
    fun setUiVisible(visible: Boolean) {
        uiVisible = visible
        if (visible) wake()
    }

    fun refreshPermissions() {
        syncTalkBackTimeouts()
        radar.refreshCapabilities()
        _ui.update {
            it.copy(
                hasLocationPermission = location.hasPermission(),
                radar = radar.status.value,
                imperial = appPrefs.imperial,
                keepScreenOn = appPrefs.keepScreenOn,
                savePhotosToGallery = appPrefs.savePhotosToGallery,
                themeMode = appPrefs.themeMode,
            )
        }
    }

    fun dismissIntro() {
        appPrefs.introSeen = true
        show(Screen.RIDE)
    }

    fun replayIntro() {
        appPrefs.introSeen = false
        show(Screen.INTRO)
    }

    fun openSettings() {
        show(Screen.SETTINGS)
        refreshPermissions()
    }

    fun closeSettings() = show(Screen.RIDE)

    fun openRides() {
        loadRides()
        show(Screen.RIDES)
    }

    fun closeRides() = show(Screen.RIDE)

    fun openHelp(returnTo: Screen = Screen.SETTINGS) {
        helpReturnScreen = returnTo
        show(Screen.HELP)
    }

    fun closeHelp() = show(helpReturnScreen)

    private var helpReturnScreen = Screen.SETTINGS

    fun openPairRadar() {
        radar.openPairing()
        show(Screen.PAIR_RADAR)
    }

    fun closePairRadar() {
        radar.closePairing(rideIdle = controller.timer == TimerState.IDLE)
        show(Screen.SETTINGS)
        loadRides()
    }

    fun setImperial(value: Boolean) {
        appPrefs.imperial = value
        _ui.update { it.copy(imperial = value, scout = it.scout.copy(imperial = value)) }
    }

    fun setKeepScreenOn(value: Boolean) {
        appPrefs.keepScreenOn = value
        _ui.update { it.copy(keepScreenOn = value) }
    }

    fun setSavePhotosToGallery(value: Boolean) {
        appPrefs.savePhotosToGallery = value
        _ui.update { it.copy(savePhotosToGallery = value) }
    }

    fun setThemeMode(value: ThemeMode) {
        appPrefs.themeMode = value
        _ui.update { it.copy(themeMode = value) }
    }

    fun setTransport(transport: RadarTransport) = radar.setTransport(transport)

    fun startRadarScan() = radar.startScan()

    fun stopRadarScan() = radar.stopScan()

    fun startAntSearch() = radar.startAntSearch()

    fun selectRadar(row: RadarDeviceRow) = radar.select(row)

    fun forgetRadar() = radar.forget()

    /** Tap on the dead radar strip — same as Garmin `openRadar()`. */
    fun retryRadar() {
        if (controller.timer != TimerState.RUNNING) return
        radar.searchFromTap()
        feedback.confirm(undone = false)
        publish()
        wake()
    }

    fun startRide() {
        controller.start()
        vehicles.resetRide()
        lastSampleAt = 0L
        sampleCount = 0L
        rideStartedAtMs = System.currentTimeMillis()
        elapsedBeforePauseMs = 0L
        fitSession = RideFitSession(getApplication(), viewModelScope)
        if (location.hasPermission()) location.start()
        radar.onRideStart()
        RideForegroundService.sync(getApplication(), TimerState.RUNNING)
        persistRideState()
        publish()
        wake()
    }

    fun pauseRide() {
        controller.pause()
        elapsedBeforePauseMs += System.currentTimeMillis() - rideStartedAtMs
        location.stop()
        bearingSampler.stop()
        radar.onRideStop()
        fitSession?.flush()
        RideForegroundService.sync(getApplication(), TimerState.PAUSED)
        persistRideState()
        publish()
    }

    fun resumeRide() {
        controller.resume()
        rideStartedAtMs = System.currentTimeMillis()
        if (location.hasPermission()) location.start()
        radar.onRideStart()
        RideForegroundService.sync(getApplication(), TimerState.RUNNING)
        persistRideState()
        publish()
        wake()
    }

    fun stopRide() {
        controller.stop()
        vehicles.resetRide()
        location.stop()
        bearingSampler.stop()
        radar.onRideStop()
        elapsedBeforePauseMs = 0L
        sampleCount = 0L
        recoveryStore.clear()
        val session = fitSession
        val outFile = session?.outFile
        session?.finish { saved ->
            if (saved == null && outFile != null) {
                RidePhotoStore.deleteCompanion(outFile)
            }
            _ui.update { it.copy(lastFitPath = saved?.absolutePath) }
            loadRides()
        }
        fitSession = null
        RideForegroundService.sync(getApplication(), TimerState.IDLE)
        _ui.update { it.copy(fixLabel = null, recovery = null) }
        publish()
    }

    fun resumeRecoveredRide() {
        val pending = pendingRecovery ?: return
        val session = pending.session
        pendingRecovery = null
        controller.restoreSession(session)
        vehicles.restore(session.carCount, session.lastCarSpeedKph)
        sampleCount = session.sampleCount
        lastSampleAt = 0L
        elapsedBeforePauseMs = session.elapsedMs
        rideStartedAtMs = System.currentTimeMillis()
        fitSession = RideFitSession(
            getApplication(),
            viewModelScope,
            existingFile = pending.file,
            existingRecordCount = session.sampleCount.toInt(),
        )
        when (session.timer) {
            TimerState.RUNNING -> {
                if (location.hasPermission()) location.start()
                radar.onRideStart()
                RideForegroundService.sync(getApplication(), TimerState.RUNNING)
            }
            TimerState.PAUSED -> {
                RideForegroundService.sync(getApplication(), TimerState.PAUSED)
            }
            TimerState.IDLE -> Unit
        }
        persistRideState()
        _ui.update { it.copy(screen = Screen.RIDE, recovery = null) }
        publish()
        wake()
    }

    fun discardRecovery() {
        val pending = pendingRecovery
        pendingRecovery = null
        recoveryStore.clear()
        viewModelScope.launch {
            pending?.file?.let { file ->
                withContext(Dispatchers.IO) { RideFiles.deleteFitAndPhotos(file) }
            }
            _ui.update { it.copy(screen = initialScreenAfterRecovery(), recovery = null) }
        }
    }

    fun onTileTap(index: Int) {
        if (controller.timer != TimerState.RUNNING) {
            val res = when (controller.timer) {
                TimerState.PAUSED -> R.string.ride_resume_to_tag
                else -> R.string.ride_start_to_tag
            }
            showUserMessage(getApplication<Application>().getString(res))
            return
        }
        val now = System.currentTimeMillis()
        controller.onTileTap(index, now)
        controller.takeFeedback()?.let { feedback.confirm(it.undone) }
        persistRideState()
        publish(now)
        wake()
    }

    fun clearUserMessage() {
        _ui.update { it.copy(userMessage = null) }
    }

    private fun showUserMessage(message: String) {
        _ui.update { it.copy(userMessage = message) }
    }

    fun endOpenSurface() {
        if (controller.timer != TimerState.RUNNING) {
            val res = when (controller.timer) {
                TimerState.PAUSED -> R.string.ride_resume_to_tag
                else -> R.string.ride_start_to_tag
            }
            showUserMessage(getApplication<Application>().getString(res))
            return
        }
        val now = System.currentTimeMillis()
        controller.endOpenSurface(now)
        controller.takeFeedback()?.let { feedback.confirm(it.undone) }
        persistRideState()
        publish(now)
        wake()
    }

    fun openPhotoChooser() {
        bearingSampler.start()
        pendingPhotoFix = location.latest
        pendingPhotoBearingDeg = bearingSampler.currentBearingDeg(pendingPhotoFix)
        if (controller.timer != TimerState.RUNNING) {
            location.requestSingleFix { fix ->
                if (fix != null) {
                    pendingPhotoFix = fix
                    val b = bearingSampler.currentBearingDeg(fix)
                    if (b != null) pendingPhotoBearingDeg = b
                    _ui.update { u ->
                        val d = u.photoDraft
                        if (d != null && d.fromCamera && (d.lat == null || d.lon == null)) {
                            u.copy(
                                photoDraft = d.copy(
                                    lat = fix.latitude,
                                    lon = fix.longitude,
                                    accuracyM = fix.accuracyM?.toDouble(),
                                ),
                            )
                        } else {
                            u
                        }
                    }
                }
            }
        }
        _ui.update { it.copy(showPhotoChooser = true) }
    }

    fun dismissPhotoChooser() {
        stopPhotoSensors()
        _ui.update { it.copy(showPhotoChooser = false) }
    }

    fun onCameraPermissionDenied() {
        stopPhotoSensors()
        _ui.update { it.copy(showPhotoChooser = false) }
        showUserMessage(getApplication<Application>().getString(R.string.ride_photo_camera_denied))
    }

    fun cameraCaptureUri(): Uri {
        val fix = location.latest ?: pendingPhotoFix
        pendingPhotoFix = fix
        pendingPhotoBearingDeg = bearingSampler.currentBearingDeg(fix) ?: pendingPhotoBearingDeg
        val app = getApplication<Application>()
        val file = File(app.cacheDir, "camera/capture.jpg")
        file.parentFile?.mkdirs()
        if (file.exists()) file.delete()
        file.createNewFile()
        cameraCaptureFile = file
        return FileProvider.getUriForFile(app, "${app.packageName}.fileprovider", file)
    }

    fun onCameraCaptured(success: Boolean) {
        val file = cameraCaptureFile
        cameraCaptureFile = null
        val snapshot = capturePhotoSnapshot()
        bearingSampler.stop()
        if (!success || file == null || !file.isFile || file.length() == 0L) {
            stopPhotoSensors()
            file?.delete()
            _ui.update { it.copy(showPhotoChooser = false) }
            return
        }
        if (snapshot.fix != null) location.cancelSingleFix()
        ingestDraftFile(file, snapshot)
    }

    fun onPhotoPicked(uri: Uri?) {
        val snapshot = capturePhotoSnapshot()
        bearingSampler.stop()
        _ui.update { it.copy(showPhotoChooser = false) }
        if (uri == null) {
            stopPhotoSensors()
            return
        }
        if (snapshot.fix != null) location.cancelSingleFix()
        ingestDraft(uri, snapshot)
    }

    fun discardPhotoDraft() {
        stopPhotoSensors()
        _ui.value.photoDraft?.path?.let { File(it).delete() }
        _ui.update { it.copy(photoDraft = null, showPhotoChooser = false) }
    }

    /**
     * Explicit rider opt-in to stamp the phone's current GPS position onto a picked photo
     * that has no EXIF GPS of its own.
     */
    fun useCurrentLocationForPhotoDraft() {
        val current = _ui.value.photoDraft ?: return
        val fix = location.latest ?: pendingPhotoFix
        if (fix != null) {
            _ui.update { u ->
                val d = u.photoDraft ?: return@update u
                if (d.path != current.path) return@update u
                u.copy(
                    photoDraft = d.copy(
                        lat = fix.latitude,
                        lon = fix.longitude,
                        accuracyM = fix.accuracyM?.toDouble(),
                        usingPhoneLocation = true,
                    ),
                )
            }
            return
        }
        val app = getApplication<Application>()
        if (!location.hasPermission()) {
            showUserMessage(app.getString(R.string.ride_photo_no_phone_fix))
            return
        }
        location.requestSingleFix { fresh ->
            if (fresh != null) {
                pendingPhotoFix = fresh
                _ui.update { u ->
                    val d = u.photoDraft ?: return@update u
                    if (d.path != current.path) return@update u
                    u.copy(
                        photoDraft = d.copy(
                            lat = fresh.latitude,
                            lon = fresh.longitude,
                            accuracyM = fresh.accuracyM?.toDouble(),
                            usingPhoneLocation = true,
                        ),
                    )
                }
            } else {
                showUserMessage(app.getString(R.string.ride_photo_no_phone_fix))
            }
        }
    }

    fun savePhoto(title: String, note: String) {
        val draft = _ui.value.photoDraft ?: return
        stopPhotoSensors()
        val session = if (draft.attachedToRide) fitSession else null
        val app = getApplication<Application>()
        viewModelScope.launch {
            val saved = withContext(Dispatchers.IO) {
                runCatching {
                    val draftFile = File(draft.path)
                    if (draft.fromCamera && draft.lat != null && draft.lon != null) {
                        RideImagePrep.embedMissingExif(
                            jpegFile = draftFile,
                            capturedAtMs = draft.capturedAtMs,
                            lat = draft.lat,
                            lon = draft.lon,
                            bearingDeg = draft.bearingDeg,
                        )
                    }
                    val jpeg = draftFile.readBytes()
                    if (draft.fromCamera && appPrefs.savePhotosToGallery) {
                        RideImagePrep.saveJpegToGallery(app, jpeg, draft.capturedAtMs)
                    }
                    if (session != null) {
                        RidePhotoStore.addPreparedJpeg(
                            fitFile = session.outFile,
                            jpegBytes = jpeg,
                            capturedAtMs = draft.capturedAtMs,
                            lat = draft.lat,
                            lon = draft.lon,
                            accuracyM = draft.accuracyM,
                            bearingDeg = draft.bearingDeg,
                            title = title,
                            note = note,
                        )
                    } else {
                        RidePhotoStore.addStandaloneJpeg(
                            context = app,
                            jpegBytes = jpeg,
                            capturedAtMs = draft.capturedAtMs,
                            lat = draft.lat,
                            lon = draft.lon,
                            accuracyM = draft.accuracyM,
                            bearingDeg = draft.bearingDeg,
                            title = title,
                            note = note,
                        )
                    }
                }.getOrNull()
            }
            File(draft.path).delete()
            val sent = withContext(Dispatchers.IO) { ccSentStore.loadAll() }
            val (totalStandalone, unsentStandalone, sentStandalone) = withContext(Dispatchers.IO) {
                countStandaloneStatus(app, sent)
            }
            val rideCount = session?.outFile?.let { RidePhotoStore.count(it) } ?: _ui.value.ridePhotoCount
            _ui.update {
                it.copy(
                    photoDraft = null,
                    ridePhotoCount = rideCount,
                    standalonePhotoCount = totalStandalone,
                    unsentStandalonePhotoCount = unsentStandalone,
                    sentStandalonePhotoCount = sentStandalone,
                    sentRecords = sent,
                    hasUnsentToShare = computeHasUnsentToShare(it.rides, unsentStandalone, it.lastFitPath, sent),
                )
            }
            if (saved == null) {
                showUserMessage(app.getString(R.string.ride_photo_failed))
            } else {
                showUserMessage(app.getString(R.string.ride_photo_saved))
            }
        }
    }

    fun openRidePhotos(ride: RideFile) {
        viewingRideFile = ride.file
        _ui.update {
            it.copy(
                screen = Screen.RIDE_PHOTOS,
                viewingPhotos = RidePhotoStore.list(ride.file),
                viewingRideName = ride.name,
                viewingRideFileName = ride.file.name,
                viewingStandalonePhotos = false,
            )
        }
    }

    fun openStandalonePhotos() {
        viewingRideFile = null
        val app = getApplication<Application>()
        _ui.update {
            it.copy(
                screen = Screen.RIDE_PHOTOS,
                viewingPhotos = RidePhotoStore.listStandalone(app),
                viewingRideName = null,
                viewingRideFileName = null,
                viewingStandalonePhotos = true,
            )
        }
    }

    fun updateViewingPhotoMeta(photoId: String, title: String, note: String) {
        val standalone = _ui.value.viewingStandalonePhotos
        val rideFile = viewingRideFile
        val app = getApplication<Application>()
        viewModelScope.launch {
            val updatedList = withContext(Dispatchers.IO) {
                if (standalone) {
                    RidePhotoStore.updateStandaloneMeta(app, photoId, title, note)
                    RidePhotoStore.listStandalone(app)
                } else if (rideFile != null) {
                    RidePhotoStore.updatePhotoMeta(rideFile, photoId, title, note)
                    RidePhotoStore.list(rideFile)
                } else {
                    emptyList()
                }
            }
            _ui.update { it.copy(viewingPhotos = updatedList) }
        }
    }

    fun deleteViewingPhoto(photoId: String) {
        val standalone = _ui.value.viewingStandalonePhotos
        val rideFile = viewingRideFile
        val app = getApplication<Application>()
        viewModelScope.launch {
            val updatedList = withContext(Dispatchers.IO) {
                if (standalone) {
                    ccSentStore.remove(CcSentStore.photoKey(photoId))
                    RidePhotoStore.deleteStandalonePhoto(app, photoId)
                    RidePhotoStore.listStandalone(app)
                } else if (rideFile != null) {
                    ccSentStore.remove(CcSentStore.ridePhotoKey(rideFile.name, photoId))
                    RidePhotoStore.deletePhoto(rideFile, photoId)
                    RidePhotoStore.list(rideFile)
                } else {
                    emptyList()
                }
            }
            val sent = withContext(Dispatchers.IO) { ccSentStore.loadAll() }
            val (totalStandalone, unsentStandalone, sentStandalone) = withContext(Dispatchers.IO) {
                countStandaloneStatus(app, sent)
            }
            _ui.update {
                it.copy(
                    viewingPhotos = updatedList,
                    standalonePhotoCount = totalStandalone,
                    unsentStandalonePhotoCount = unsentStandalone,
                    sentStandalonePhotoCount = sentStandalone,
                    sentRecords = sent,
                    hasUnsentToShare = computeHasUnsentToShare(it.rides, unsentStandalone, it.lastFitPath, sent),
                )
            }
            loadRides()
        }
    }

    fun deleteAllSentStandalonePhotos() {
        val app = getApplication<Application>()
        viewModelScope.launch {
            val remaining = withContext(Dispatchers.IO) {
                val sent = ccSentStore.loadAll()
                val all = RidePhotoStore.listStandalone(app)
                for (photo in all) {
                    val key = CcSentStore.photoKey(photo.id)
                    if (sent.containsKey(key)) {
                        RidePhotoStore.deleteStandalonePhoto(app, photo.id)
                        ccSentStore.remove(key)
                    }
                }
                RidePhotoStore.listStandalone(app)
            }
            val sent = withContext(Dispatchers.IO) { ccSentStore.loadAll() }
            val (totalStandalone, unsentStandalone, sentStandalone) = withContext(Dispatchers.IO) {
                countStandaloneStatus(app, sent)
            }
            _ui.update { u ->
                u.copy(
                    viewingPhotos = if (u.viewingStandalonePhotos) remaining else u.viewingPhotos,
                    standalonePhotoCount = totalStandalone,
                    unsentStandalonePhotoCount = unsentStandalone,
                    sentStandalonePhotoCount = sentStandalone,
                    sentRecords = sent,
                    hasUnsentToShare = computeHasUnsentToShare(u.rides, unsentStandalone, u.lastFitPath, sent),
                )
            }
            loadRides()
        }
    }

    fun closeRidePhotos() {
        viewingRideFile = null
        _ui.update {
            it.copy(
                screen = Screen.RIDES,
                viewingPhotos = emptyList(),
                viewingRideName = null,
                viewingRideFileName = null,
                viewingStandalonePhotos = false,
            )
        }
        loadRides()
    }

    fun shareLastFit(target: RideShareTarget, onReady: (Intent?) -> Unit) {
        val fitFile = _ui.value.lastFitPath?.let { File(it) } ?: run {
            onReady(null)
            return
        }
        if (target == RideShareTarget.ATLAS) {
            openSendRideToCc(fitFile, returnScreen = Screen.RIDE)
            onReady(null)
        } else {
            shareRideFile(fitFile, target, onReady)
        }
    }

    fun shareRide(ride: RideFile, target: RideShareTarget, onReady: (Intent?) -> Unit) {
        if (target == RideShareTarget.ATLAS) {
            openSendRideToCc(ride.file, returnScreen = Screen.RIDES)
            onReady(null)
        } else {
            shareRideFile(ride.file, target, onReady)
        }
    }

    fun shareViewingRide(target: RideShareTarget, onReady: (Intent?) -> Unit) {
        val fit = viewingRideFile ?: run {
            onReady(null)
            return
        }
        if (target == RideShareTarget.ATLAS) {
            openSendRideToCc(fit, returnScreen = Screen.RIDE_PHOTOS)
            onReady(null)
        } else {
            shareRideFile(fit, target, onReady)
        }
    }

    fun shareStandalonePhotos(target: RideShareTarget, onReady: (Intent?) -> Unit) {
        if (target == RideShareTarget.ATLAS) {
            openSendStandalonePhotosToCc(returnScreen = Screen.RIDES)
            onReady(null)
            return
        }
        viewModelScope.launch {
            val app = getApplication<Application>()
            val intent = withContext(Dispatchers.IO) {
                runCatching {
                    val packed = RideShare.packedStandalonePhotos(app) ?: error("no photos")
                    buildPackedShareIntent(packed, target)
                }.getOrNull()
            }
            if (intent == null) {
                showUserMessage(app.getString(R.string.ride_share_failed))
            }
            onReady(intent)
        }
    }

    fun sharePhoto(photo: RidePhoto, target: RideShareTarget, onReady: (Intent?) -> Unit) {
        if (target == RideShareTarget.ATLAS) {
            openSendSinglePhotoToCc(photo, returnScreen = Screen.RIDE_PHOTOS)
            onReady(null)
            return
        }
        viewModelScope.launch {
            val app = getApplication<Application>()
            val intent = withContext(Dispatchers.IO) {
                runCatching {
                    val packed = RideShare.packedSinglePhoto(app, photo)
                    buildPackedShareIntent(packed, target)
                }.getOrNull()
            }
            if (intent == null) {
                showUserMessage(app.getString(R.string.ride_share_failed))
            }
            onReady(intent)
        }
    }

    // --- Cycling Commons OAuth + direct draft upload ---

    fun beginCcSignIn(onAuthUrl: (String) -> Unit) {
        val inst = instance ?: return
        val app = getApplication<Application>()
        val redirectUri = "${app.packageName}://oauth/callback"
        viewModelScope.launch {
            val url = withContext(Dispatchers.IO) {
                runCatching { ccAuth.beginSignIn(inst, redirectUri) }.getOrNull()
            }
            if (url != null) {
                onAuthUrl(url)
            } else {
                showUserMessage(app.getString(R.string.ride_share_failed))
            }
        }
    }

    fun handleOAuthCallback(uri: Uri) {
        val inst = instance ?: return
        val app = getApplication<Application>()
        val code = uri.getQueryParameter("code")
        val state = uri.getQueryParameter("state")
        val error = uri.getQueryParameter("error")
        val errorDesc = uri.getQueryParameter("error_description")
        viewModelScope.launch {
            val res = withContext(Dispatchers.IO) {
                runCatching { ccAuth.completeSignIn(inst, code, state, error, errorDesc) }
            }
            res.onSuccess { account ->
                val who = account.displayName?.let { app.getString(R.string.cc_signed_in_as, it) }
                    ?: app.getString(R.string.cc_signed_in_generic, inst.instanceName)
                showUserMessage(who)
                // Clear any previous AuthRequired error on an open Send screen so the rider can send right away.
                _ui.update { u ->
                    val s = u.sendSession
                    if (s != null && s.result?.error is org.cyclingcommons.scout.cc.CcUploadOutcome.AuthRequired) {
                        u.copy(sendSession = s.copy(result = null))
                    } else {
                        u
                    }
                }
            }.onFailure { err ->
                showUserMessage(err.message ?: app.getString(R.string.ride_share_failed))
            }
        }
    }

    fun signOutCc() {
        val inst = instance ?: return
        val app = getApplication<Application>()
        viewModelScope.launch {
            val revoked = withContext(Dispatchers.IO) { ccAuth.signOut(inst) }
            showUserMessage(
                app.getString(
                    if (revoked) R.string.cc_signed_out_message else R.string.cc_signed_out_revoke_warning,
                ),
            )
        }
    }

    fun openSendRideToCc(fitFile: File, returnScreen: Screen = Screen.RIDES) {
        val label = RideFiles.displayName(fitFile)
        val initial = SendSessionState(
            sourceKind = SendSourceKind.RIDE,
            sourceLabel = label,
            sentKey = CcSentStore.rideKey(fitFile.name),
            fitFile = fitFile,
            loading = true,
            returnScreen = returnScreen,
        )
        _ui.update { it.copy(screen = Screen.SEND_TO_CC, sendSession = initial, editingOpenStretch = null) }
        viewModelScope.launch {
            val extracted = withContext(Dispatchers.IO) {
                runCatching {
                    val server = instance?.let { runCatching { ccDiscovery.resolve(it) }.getOrNull() }
                    RideDraftExtractor.extractFromRide(
                        fitFile = fitFile,
                        maxSegmentPoints = server?.maxSegmentPoints ?: 3000,
                        maxPhotosPerDraft = server?.maxPhotosPerDraft ?: 6,
                    )
                }
            }
            _ui.update { u ->
                val cur = u.sendSession ?: return@update u
                extracted.fold(
                    onSuccess = { u.copy(sendSession = cur.copy(loading = false, extracted = it)) },
                    onFailure = {
                        u.copy(
                            sendSession = cur.copy(
                                loading = false,
                                loadError = it.message ?: "Could not read ride file.",
                            ),
                        )
                    },
                )
            }
        }
    }

    fun openSendStandalonePhotosToCc(returnScreen: Screen = Screen.RIDES) {
        val app = getApplication<Application>()
        val initial = SendSessionState(
            sourceKind = SendSourceKind.STANDALONE_PHOTOS,
            sourceLabel = app.getString(R.string.settings_standalone_photos_title),
            sentKey = "standalone_photos",
            loading = true,
            returnScreen = returnScreen,
        )
        _ui.update { it.copy(screen = Screen.SEND_TO_CC, sendSession = initial, editingOpenStretch = null) }
        viewModelScope.launch {
            val extracted = withContext(Dispatchers.IO) {
                val sent = ccSentStore.loadAll()
                val unsent = RidePhotoStore.listStandalone(app)
                    .filter { !sent.containsKey(CcSentStore.photoKey(it.id)) }
                RideDraftExtractor.extractStandalonePhotos(unsent)
            }
            _ui.update { u ->
                val cur = u.sendSession ?: return@update u
                u.copy(sendSession = cur.copy(loading = false, extracted = extracted))
            }
        }
    }

    fun openSendSinglePhotoToCc(photo: RidePhoto, returnScreen: Screen = Screen.RIDE_PHOTOS) {
        val app = getApplication<Application>()
        val label = photo.title.ifBlank { photo.note.ifBlank { app.getString(R.string.cc_photo_only_item) } }
        val extracted = RideDraftExtractor.extractStandalonePhotos(listOf(photo))
        val rideFile = if (_ui.value.viewingStandalonePhotos) null else viewingRideFile
        val sentKey = if (rideFile != null) {
            CcSentStore.ridePhotoKey(rideFile.name, photo.id)
        } else {
            CcSentStore.photoKey(photo.id)
        }
        val session = SendSessionState(
            sourceKind = SendSourceKind.SINGLE_PHOTO,
            sourceLabel = label,
            sentKey = sentKey,
            fitFile = rideFile,
            singlePhoto = photo,
            loading = false,
            extracted = extracted,
            returnScreen = returnScreen,
        )
        _ui.update { it.copy(screen = Screen.SEND_TO_CC, sendSession = session, editingOpenStretch = null) }
    }

    fun openSurfaceEndPicker(stretch: OpenSurfaceStretch) {
        _ui.update { it.copy(screen = Screen.SURFACE_END_PICKER, editingOpenStretch = stretch) }
    }

    fun setSurfaceStretchEnd(stretchId: String, endIndex: Int?) {
        _ui.update { u ->
            val session = u.sendSession ?: return@update u
            val extracted = session.extracted ?: return@update u
            val updatedStretches = extracted.openStretches.map { s ->
                if (s.localId == stretchId) s.copy(chosenEndIndex = endIndex) else s
            }
            u.copy(
                screen = Screen.SEND_TO_CC,
                editingOpenStretch = null,
                sendSession = session.copy(
                    extracted = extracted.copy(openStretches = updatedStretches),
                ),
            )
        }
    }

    fun closeSurfaceEndPicker() {
        _ui.update { it.copy(screen = Screen.SEND_TO_CC, editingOpenStretch = null) }
    }

    fun sendCurrentSessionToCc() {
        val inst = instance ?: return
        val session = _ui.value.sendSession ?: return
        val extracted = session.extracted ?: return
        if (controller.timer == TimerState.RUNNING || session.sending) return

        viewModelScope.launch {
            val server = withContext(Dispatchers.IO) {
                runCatching { ccDiscovery.resolve(inst) }.getOrNull()
            }
            val drafts = extracted.allDraftsToSend(server?.maxSegmentPoints ?: 3000)
            if (drafts.isEmpty()) return@launch

            _ui.update { u ->
                u.copy(
                    sendSession = u.sendSession?.copy(
                        sending = true,
                        result = null,
                        progress = CcBatchProgress("Starting upload…", 0, drafts.size),
                    ),
                )
            }
            val result = withContext(Dispatchers.IO) {
                ccUpload.sendDrafts(inst, drafts) { progress ->
                    _ui.update { u ->
                        u.copy(sendSession = u.sendSession?.copy(progress = progress))
                    }
                }
            }
            if (result.error == null && result.draftsSent > 0) {
                val webUrl = result.firstWebUrl ?: inst.inboxUrl
                val now = System.currentTimeMillis()
                val app = getApplication<Application>()
                withContext(Dispatchers.IO) {
                    if (session.sourceKind != SendSourceKind.STANDALONE_PHOTOS) {
                        ccSentStore.record(
                            session.sentKey,
                            SentInboxRecord(
                                sentAtMs = now,
                                draftsSent = result.draftsSent,
                                photosSent = result.photosSent,
                                webUrl = webUrl,
                            ),
                        )
                    }
                    for (d in drafts) {
                        for (p in d.photos) {
                            val key = when (session.sourceKind) {
                                SendSourceKind.RIDE -> session.fitFile?.let { CcSentStore.ridePhotoKey(it.name, p.id) }
                                    ?: CcSentStore.photoKey(p.id)
                                SendSourceKind.SINGLE_PHOTO -> session.sentKey
                                SendSourceKind.STANDALONE_PHOTOS -> CcSentStore.photoKey(p.id)
                            }
                            ccSentStore.record(key, SentInboxRecord(now, 1, 1, webUrl))
                        }
                    }
                }
                val sent = withContext(Dispatchers.IO) { ccSentStore.loadAll() }
                val (totalStandalone, unsentStandalone, sentStandalone) = withContext(Dispatchers.IO) {
                    countStandaloneStatus(app, sent)
                }
                _ui.update { u ->
                    u.copy(
                        sentRecords = sent,
                        standalonePhotoCount = totalStandalone,
                        unsentStandalonePhotoCount = unsentStandalone,
                        sentStandalonePhotoCount = sentStandalone,
                        hasUnsentToShare = computeHasUnsentToShare(u.rides, unsentStandalone, u.lastFitPath, sent),
                        sendSession = u.sendSession?.copy(sending = false, result = result),
                    )
                }
            } else {
                _ui.update { u ->
                    u.copy(sendSession = u.sendSession?.copy(sending = false, result = result))
                }
            }
        }
    }

    fun exportManualFromSendSession(onReady: (Intent?) -> Unit) {
        val fit = _ui.value.sendSession?.fitFile
        if (fit != null) {
            shareRideFile(fit, RideShareTarget.ATLAS, onReady)
        } else {
            onReady(null)
        }
    }

    fun closeSendToCc() {
        val back = _ui.value.sendSession?.returnScreen ?: Screen.RIDES
        _ui.update {
            it.copy(
                screen = back,
                sendSession = null,
                editingOpenStretch = null,
            )
        }
        loadRides()
    }

    fun deleteRide(ride: RideFile) {
        val path = ride.file.absolutePath
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                for (p in RidePhotoStore.list(ride.file)) {
                    ccSentStore.remove(CcSentStore.ridePhotoKey(ride.file.name, p.id))
                }
                ccSentStore.remove(CcSentStore.rideKey(ride.file.name))
                RideFiles.delete(ride)
            }
            _ui.update {
                it.copy(lastFitPath = it.lastFitPath?.takeIf { p -> p != path })
            }
            loadRides()
        }
    }

    private fun show(screen: Screen) {
        _ui.update { it.copy(screen = screen) }
    }

    private fun loadRides() {
        viewModelScope.launch {
            val app = getApplication<Application>()
            val loaded = withContext(Dispatchers.IO) {
                val rides = RideFiles.list(app)
                val sent = ccSentStore.loadAll()
                val counts = countStandaloneStatus(app, sent)
                Triple(rides, counts, sent)
            }
            val rides = loaded.first
            val (totalStandalone, unsentStandalone, sentStandalone) = loaded.second
            val sent = loaded.third
            _ui.update {
                it.copy(
                    rides = rides,
                    standalonePhotoCount = totalStandalone,
                    unsentStandalonePhotoCount = unsentStandalone,
                    sentStandalonePhotoCount = sentStandalone,
                    sentRecords = sent,
                    hasUnsentToShare = computeHasUnsentToShare(rides, unsentStandalone, it.lastFitPath, sent),
                )
            }
        }
    }

    private fun countStandaloneStatus(
        app: Application,
        sent: Map<String, SentInboxRecord>,
    ): Triple<Int, Int, Int> {
        val all = RidePhotoStore.listStandalone(app)
        val sentCount = all.count { sent.containsKey(CcSentStore.photoKey(it.id)) }
        return Triple(all.size, all.size - sentCount, sentCount)
    }

    private fun computeHasUnsentToShare(
        rides: List<RideFile>,
        unsentStandaloneCount: Int,
        lastFitPath: String?,
        sent: Map<String, SentInboxRecord>,
    ): Boolean {
        if (unsentStandaloneCount > 0) return true
        if (rides.any { !sent.containsKey(CcSentStore.rideKey(it.file.name)) }) return true
        if (lastFitPath != null) {
            val lastFileName = File(lastFitPath).name
            if (!sent.containsKey(CcSentStore.rideKey(lastFileName))) return true
        }
        return false
    }

    private fun writeSample(nowMs: Long) {
        val tag = controller.drainTag()
        val fix = location.latest
        val observation = radar.observation()
        val channels = observation.fitChannels()
        val riderKph = fix?.speedMps?.let { (it * KPH_PER_MPS).toInt() } ?: 0
        vehicles.onSample(
            tracking = observation.tracking,
            occupiedCount = observation.occupiedCount(),
            nearestClosingKph = observation.nearestClosingKph(),
            nearestRangeM = observation.nearestRangeM(),
            riderKph = riderKph,
        )
        fitSession?.appendSample(
            nowMs = nowMs,
            fix = fix,
            poiType = tag?.type ?: 0,
            poiDetail = tag?.detail ?: 0,
            radarCount = channels[0],
            radarNear = channels[1],
            radarSpeed = channels[2],
        )
        sampleCount++
        persistRideState(nowMs)
    }

    private fun persistRideState(nowMs: Long = System.currentTimeMillis()) {
        val timer = controller.timer
        if (timer == TimerState.IDLE) return
        val session = fitSession ?: return
        recoveryStore.save(
            fitPath = session.outFile.absolutePath,
            session = controller.sessionSnapshot(
                elapsedMs = currentElapsedMs(nowMs),
                sampleCount = sampleCount,
                carCount = vehicles.carCount,
                lastCarSpeedKph = vehicles.lastCarSpeedKph,
            ),
        )
    }

    private fun currentElapsedMs(nowMs: Long): Long =
        when (controller.timer) {
            TimerState.IDLE -> 0L
            TimerState.PAUSED -> elapsedBeforePauseMs
            TimerState.RUNNING -> elapsedBeforePauseMs + (nowMs - rideStartedAtMs)
        }

    private fun buildInitialUi(app: Application): RideUiModel {
        pendingRecovery = recoveryStore.load()
        val recoveryPrompt = pendingRecovery?.let { pending ->
            RecoveryPrompt(
                elapsedLabel = formatElapsed(pending.session.elapsedMs),
                sampleCount = pending.session.sampleCount,
                fitFileName = pending.file.name,
            )
        }
        val screen = when {
            recoveryPrompt != null -> Screen.RECOVERY
            !appPrefs.introSeen -> Screen.INTRO
            else -> Screen.RIDE
        }
        val sent = ccSentStore.loadAll()
        val rides = RideFiles.list(app)
        val (totalStandalone, unsentStandalone, sentStandalone) = countStandaloneStatus(app, sent)
        return RideUiModel(
            screen = screen,
            recovery = recoveryPrompt,
            savePhotosToGallery = appPrefs.savePhotosToGallery,
            rides = rides,
            standalonePhotoCount = totalStandalone,
            unsentStandalonePhotoCount = unsentStandalone,
            sentStandalonePhotoCount = sentStandalone,
            hasUnsentToShare = computeHasUnsentToShare(rides, unsentStandalone, null, sent),
            atlasName = instance?.instanceName,
            atlasReviewUrl = instance?.reviewUrl,
            ccAccount = ccAuth.account.value,
            sentRecords = sent,
        )
    }

    private fun initialScreenAfterRecovery(): Screen =
        if (appPrefs.introSeen) Screen.RIDE else Screen.INTRO

    private fun formatElapsed(elapsedMs: Long): String {
        val totalSec = (elapsedMs / 1000L).coerceAtLeast(0L)
        val minutes = totalSec / 60L
        val seconds = totalSec % 60L
        return "%d:%02d".format(minutes, seconds)
    }

    private fun publish(nowMs: Long = System.currentTimeMillis()) {
        val timer = controller.timer
        val elapsedMs = when (timer) {
            TimerState.IDLE -> 0L
            TimerState.PAUSED -> elapsedBeforePauseMs
            TimerState.RUNNING -> elapsedBeforePauseMs + (nowMs - rideStartedAtMs)
        }
        _ui.update {
            it.copy(
                scout = withRadar(controller.snapshot(nowMs)),
                elapsedSec = elapsedMs / 1000L,
                sampleCount = sampleCount,
                pendingTags = controller.queueSize(),
                fixLabel = if (timer == TimerState.IDLE) it.fixLabel else fixLabel(),
                radar = radar.status.value,
                ridePhotoCount = fitSession?.outFile?.let { RidePhotoStore.count(it) } ?: 0,
            )
        }
    }

    private fun withRadar(base: ScoutUiState): ScoutUiState = base.copy(
        radarLive = radar.status.value.tracking,
        carCount = vehicles.carCount,
        lastCarSpeedKph = vehicles.lastCarSpeedKph,
        imperial = appPrefs.imperial,
    )

    /**
     * A rider cannot do anything with raw coordinates at 30 km/h; what they need to know
     * is whether the tag they just dropped will land in the right place.
     */
    private fun fixLabel(): String? {
        val fix = location.latest ?: return null
        val app = getApplication<Application>()
        val accuracy = fix.accuracyM ?: return app.getString(R.string.ride_gps_ready)
        return if (appPrefs.imperial) {
            app.getString(R.string.ride_gps_accuracy_ft, (accuracy * FEET_PER_METRE).roundToInt())
        } else {
            app.getString(R.string.ride_gps_accuracy_m, accuracy.roundToInt())
        }
    }

    private data class PhotoCaptureSnapshot(
        val capturedAtMs: Long,
        val fix: LocationFix?,
        val bearingDeg: Double?,
        val attachedToRide: Boolean,
    )

    private fun capturePhotoSnapshot(): PhotoCaptureSnapshot {
        val fix = location.latest ?: pendingPhotoFix
        val bearing = bearingSampler.currentBearingDeg(fix) ?: pendingPhotoBearingDeg
        return PhotoCaptureSnapshot(
            capturedAtMs = System.currentTimeMillis(),
            fix = fix,
            bearingDeg = bearing,
            attachedToRide = fitSession != null,
        )
    }

    private fun stopPhotoSensors() {
        bearingSampler.stop()
        location.cancelSingleFix()
        pendingPhotoFix = null
        pendingPhotoBearingDeg = null
    }

    private fun ingestDraft(uri: Uri, snapshot: PhotoCaptureSnapshot) {
        viewModelScope.launch {
            val app = getApplication<Application>()
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val tmp = File(app.cacheDir, "camera/pick_${System.nanoTime()}.tmp")
                    try {
                        RideImagePrep.copyUriToFile(app, uri, tmp)
                        val exif = RideImagePrep.readExifMeta(tmp)
                        val capturedAtMs = exif.capturedAtMs ?: snapshot.capturedAtMs
                        // Never silently substitute the phone's current GPS/compass for a gallery photo.
                        val effectiveSnapshot = PhotoCaptureSnapshot(
                            capturedAtMs = capturedAtMs,
                            fix = if (exif.lat != null && exif.lon != null) {
                                LocationFix(
                                    latitude = exif.lat,
                                    longitude = exif.lon,
                                    speedMps = null,
                                    accuracyM = null,
                                    timeMs = capturedAtMs,
                                )
                            } else {
                                null
                            },
                            bearingDeg = exif.bearingDeg,
                            attachedToRide = snapshot.attachedToRide,
                        )
                        val path = writeDraft(RideImagePrep.prepareJpegForStorage(tmp))
                        path to effectiveSnapshot
                    } finally {
                        tmp.delete()
                    }
                }.onFailure { err ->
                    android.util.Log.w("ScoutPhoto", "Failed to ingest picked photo: $uri", err)
                }.getOrNull()
            }
            finishIngest(result?.first, result?.second ?: snapshot.copy(fix = null, bearingDeg = null), fromCamera = false)
        }
    }

    private fun ingestDraftFile(file: File, snapshot: PhotoCaptureSnapshot) {
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    try {
                        val exif = RideImagePrep.readExifMeta(file)
                        val capturedAtMs = exif.capturedAtMs ?: snapshot.capturedAtMs
                        val lat = exif.lat ?: snapshot.fix?.latitude
                        val lon = exif.lon ?: snapshot.fix?.longitude
                        val acc = if (exif.lat != null) null else snapshot.fix?.accuracyM
                        val bearing = exif.bearingDeg ?: snapshot.bearingDeg
                        RideImagePrep.embedMissingExif(
                            jpegFile = file,
                            capturedAtMs = capturedAtMs,
                            lat = lat,
                            lon = lon,
                            bearingDeg = bearing,
                        )
                        val effectiveSnapshot = PhotoCaptureSnapshot(
                            capturedAtMs = capturedAtMs,
                            fix = if (lat != null && lon != null) {
                                LocationFix(
                                    latitude = lat,
                                    longitude = lon,
                                    speedMps = snapshot.fix?.speedMps,
                                    accuracyM = acc,
                                    timeMs = capturedAtMs,
                                )
                            } else {
                                null
                            },
                            bearingDeg = bearing,
                            attachedToRide = snapshot.attachedToRide,
                        )
                        val path = writeDraft(RideImagePrep.prepareJpegForStorage(file))
                        path to effectiveSnapshot
                    } finally {
                        file.delete()
                    }
                }.onFailure { err ->
                    android.util.Log.w("ScoutPhoto", "Failed to ingest camera photo", err)
                }.getOrNull()
            }
            finishIngest(result?.first, result?.second ?: snapshot, fromCamera = true)
        }
    }

    private fun writeDraft(jpeg: ByteArray): String {
        val dir = File(getApplication<Application>().cacheDir, "camera").apply { mkdirs() }
        dir.listFiles { f -> f.isFile && f.name.startsWith("draft_") && f.name.endsWith(".jpg") }
            ?.forEach { it.delete() }
        val draft = File(dir, "draft_${System.currentTimeMillis()}.jpg")
        draft.writeBytes(jpeg)
        return draft.absolutePath
    }

    private fun finishIngest(draftPath: String?, snapshot: PhotoCaptureSnapshot, fromCamera: Boolean) {
        if (draftPath == null) {
            _ui.update { it.copy(showPhotoChooser = false, photoDraft = null) }
            showUserMessage(getApplication<Application>().getString(R.string.ride_photo_failed))
        } else {
            val draft = PhotoDraft(
                path = draftPath,
                capturedAtMs = snapshot.capturedAtMs,
                lat = snapshot.fix?.latitude,
                lon = snapshot.fix?.longitude,
                accuracyM = snapshot.fix?.accuracyM?.toDouble(),
                bearingDeg = snapshot.bearingDeg,
                attachedToRide = snapshot.attachedToRide,
                fromCamera = fromCamera,
                usingPhoneLocation = false,
            )
            _ui.update { it.copy(showPhotoChooser = false, photoDraft = draft) }
        }
    }

    private fun shareRideFile(fitFile: File?, target: RideShareTarget, onReady: (Intent?) -> Unit) {
        if (fitFile == null || !fitFile.isFile) {
            onReady(null)
            return
        }
        viewModelScope.launch {
            val app = getApplication<Application>()
            val intent = withContext(Dispatchers.IO) {
                runCatching { buildShareIntent(fitFile, target) }.getOrNull()
            }
            if (intent == null) {
                showUserMessage(app.getString(R.string.ride_share_failed))
            }
            onReady(intent)
        }
    }

    private fun buildShareIntent(fitFile: File, target: RideShareTarget): Intent {
        val app = getApplication<Application>()
        return buildPackedShareIntent(RideShare.packed(app, fitFile), target)
    }

    private fun buildPackedShareIntent(
        packed: org.cyclingcommons.scout.recording.PackedRide,
        target: RideShareTarget,
    ): Intent {
        val app = getApplication<Application>()
        if (target == RideShareTarget.ATLAS) {
            val url = instance?.reviewUrl ?: error("no atlas")
            RideShare.copyToDownloads(app, packed)
            return Intent(Intent.ACTION_VIEW, Uri.parse(url))
        }
        val uri = FileProvider.getUriForFile(app, "${app.packageName}.fileprovider", packed.file)
        return Intent(Intent.ACTION_SEND).apply {
            type = packed.mime
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            putExtra(Intent.EXTRA_SUBJECT, packed.file.name)
            putExtra(Intent.EXTRA_TITLE, packed.file.name)
        }
    }

    override fun onCleared() {
        accessibilityManager?.removeAccessibilityStateChangeListener(accessibilityListener)
        accessibilityManager?.removeTouchExplorationStateChangeListener(touchExplorationListener)
        location.stop()
        bearingSampler.stop()
        radar.onRideStop()
        feedback.release()
        super.onCleared()
    }

    private companion object {
        const val SAMPLE_INTERVAL_MS = 1_000L
        const val ANIMATION_INTERVAL_MS = 250L
        const val KPH_PER_MPS = 3.6f
        const val FEET_PER_METRE = 3.28084f

        fun buildScoutClientHeader(app: Application): String {
            val version = runCatching {
                app.packageManager.getPackageInfo(app.packageName, 0).versionName
            }.getOrNull()?.ifBlank { null } ?: "0.0.0"
            return "android/$version"
        }
    }
}
