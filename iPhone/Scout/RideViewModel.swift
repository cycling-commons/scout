// SPDX-License-Identifier: MIT
import Foundation
import UIKit

enum Screen: Equatable, Sendable {
    case intro
    case recovery
    case ride
    case settings
    case help
    case pairRadar
    case ridePhotos
    case rides
    case sendToCc
    case surfaceEndPicker
}

struct RecoveryPrompt: Equatable, Sendable {
    var elapsedLabel: String
    var sampleCount: Int64
    var fitFileName: String
}

struct PhotoDraft: Equatable, Sendable {
    var path: String
    var capturedAtMs: Int64
    var lat: Double?
    var lon: Double?
    var accuracyM: Double?
    var bearingDeg: Double?
    var standalone: Bool
    var fromCamera: Bool = true
    var usingPhoneLocation: Bool = false
}

enum SendSourceKind: Equatable, Sendable {
    case ride(fitURL: URL)
    case standalonePhotos(photos: [RidePhoto])
    case singlePhoto(photo: RidePhoto, parentRideFitURL: URL?)
}

struct SendSessionState: Equatable, Sendable {
    var title: String
    var source: SendSourceKind
    var sentKey: String
    var extracted: ExtractedRideDrafts
    var loading: Bool = false
    var sending: Bool = false
    var progress: CcBatchProgress? = nil
    var result: CcBatchResult? = nil
    var existingSent: SentInboxRecord? = nil
    var editingStretchId: String? = nil

    var readyDraftsCount: Int { extracted.allDraftsToSend().count }
    var tagCount: Int {
        extracted.allDraftsToSend().filter {
            if case .pointTag = $0 { return true }
            return false
        }.count
    }
    var stretchCount: Int {
        extracted.allDraftsToSend().filter {
            if case .surfaceStretch = $0 { return true }
            return false
        }.count
    }
    var photoCount: Int {
        extracted.allDraftsToSend().reduce(0) { $0 + $1.photos.count }
    }
    var unresolvedStretchCount: Int {
        extracted.openStretches.filter { !$0.isResolved }.count
    }
}

@MainActor
final class RideViewModel: ObservableObject {
    @Published private(set) var ui: RideUiModel

    private let controller = ScoutController()
    private let vehicles = VehicleCounter()
    private let location = LocationSampler()
    private let bearing = BearingSampler()
    private let radar = RadarCoordinator()
    private let appPrefs = AppPrefs()
    private let instance = InstanceConfigLoader.load()
    private let ccDiscovery = CcDiscoveryClient()
    private let ccAuth: CcAuthManager
    private let ccUpload: CcUploadClient
    private let ccSent = CcSentStore()

    private var fitSession: RideFitSession?
    private var pendingRecovery: RideRecoveryStore.PendingRecovery?
    private var helpReturnScreen: Screen = .settings
    private var sendReturnScreen: Screen = .rides
    private var viewingRideFitURL: URL?
    private var pendingPhotoFix: LocationFix?
    private var pendingPhotoBearingDeg: Double?

    private var uiVisible = false
    private var lastSampleAt: Int64 = 0
    private var sampleCount: Int64 = 0
    private var rideStartedAtMs: Int64 = 0
    private var elapsedBeforePauseMs: Int64 = 0
    private var tickTask: Task<Void, Never>?
    private var wakeContinuations: [CheckedContinuation<Void, Never>] = []
    private var voiceOverObserver: NSObjectProtocol?

    private static let sampleIntervalMs: Int64 = 1_000
    private static let animationIntervalMs: Int64 = 250
    private static let kphPerMps: Float = 3.6
    private static let feetPerMetre: Float = 3.28084

    init() {
        let tokenStore = KeychainCcTokenStore()
        ccAuth = CcAuthManager(discovery: ccDiscovery, tokenStore: tokenStore)
        ccUpload = CcUploadClient(discovery: ccDiscovery, auth: ccAuth)

        pendingRecovery = RideRecoveryStore.load()
        let recoveryPrompt = pendingRecovery.map {
            RecoveryPrompt(
                elapsedLabel: Self.formatElapsedMs($0.session.elapsedMs),
                sampleCount: $0.session.sampleCount,
                fitFileName: $0.fileURL.lastPathComponent
            )
        }
        let screen: Screen
        if recoveryPrompt != nil {
            screen = .recovery
        } else if !appPrefs.introSeen {
            screen = .intro
        } else {
            screen = .ride
        }
        let sent = ccSent.loadAll()
        let rides = RideFiles.list()
        let standalone = Self.countStandaloneStatus(sent: sent)
        ui = RideUiModel(
            screen: screen,
            recovery: recoveryPrompt,
            savePhotosToGallery: appPrefs.savePhotosToGallery,
            rides: rides,
            standalonePhotoCount: standalone.total,
            unsentStandalonePhotoCount: standalone.unsent,
            sentStandalonePhotoCount: standalone.sent,
            hasUnsentToShare: Self.computeHasUnsentToShare(
                rides: rides,
                unsentStandaloneCount: standalone.unsent,
                lastFitPath: nil,
                sent: sent
            ),
            atlasName: instance?.instanceName,
            atlasReviewUrl: instance?.reviewUrl,
            atlasInboxUrl: instance?.inboxUrl,
            sentRecords: sent
        )
        radar.onStatusChanged = { [weak self] in
            Task { @MainActor in self?.wake() }
        }
        syncVoiceOverTimeouts()
        refreshPermissions()
        Task { [weak self] in
            guard let self else { return }
            self.ui.ccAccount = await self.ccAuth.currentAccount()
        }
        tickTask = Task { [weak self] in
            while !Task.isCancelled {
                guard let self else { return }
                await self.tickLoop()
            }
        }
        voiceOverObserver = NotificationCenter.default.addObserver(
            forName: UIAccessibility.voiceOverStatusDidChangeNotification,
            object: nil,
            queue: .main
        ) { [weak self] _ in
            Task { @MainActor in self?.syncVoiceOverTimeouts() }
        }
    }

    deinit {
        tickTask?.cancel()
        if let voiceOverObserver {
            NotificationCenter.default.removeObserver(voiceOverObserver)
        }
        location.stop()
        bearing.stop()
        radar.onRideStop()
    }

    private func tickLoop() async {
        let now = nowMs()
        tick(now)
        if let delay = nextTickDelayMs(now) {
            try? await Task.sleep(nanoseconds: UInt64(delay) * 1_000_000)
        } else {
            await withCheckedContinuation { (cont: CheckedContinuation<Void, Never>) in
                wakeContinuations.append(cont)
            }
        }
    }

    private func tick(_ nowMs: Int64) {
        if controller.onTick(nowMs: nowMs) {
            if let f = controller.takeFeedback() {
                RideFeedback.confirm(undone: f.undone)
            }
        }
        if controller.timer == .running, nowMs - lastSampleAt >= Self.sampleIntervalMs {
            lastSampleAt = nowMs
            writeSample(nowMs)
            radar.onTick(nowMs: nowMs)
        }
        publish(nowMs)
    }

    private func nextTickDelayMs(_ nowMs: Int64) -> Int64? {
        let animating = uiVisible && controller.needsTick(nowMs: nowMs)
        if controller.timer != .running {
            return animating ? Self.animationIntervalMs : nil
        }
        if animating { return Self.animationIntervalMs }
        return max(1, min(Self.sampleIntervalMs - (nowMs - lastSampleAt), Self.sampleIntervalMs))
    }

    private func wake() {
        let waiting = wakeContinuations
        wakeContinuations.removeAll()
        waiting.forEach { $0.resume() }
    }

    private func syncVoiceOverTimeouts(_ nowMs: Int64 = RideViewModel.nowMsStatic()) {
        let scale = UIAccessibility.isVoiceOverRunning ? Timings.talkBackTimeoutScale : 1
        controller.setTimeoutScale(scale, nowMs: nowMs)
    }

    func setUiVisible(_ visible: Bool) {
        uiVisible = visible
        if visible { wake() }
    }

    func refreshPermissions() {
        syncVoiceOverTimeouts()
        radar.refreshCapabilities()
        ui.hasLocationPermission = location.hasPermission
        ui.radar = radar.status
        ui.imperial = appPrefs.imperial
        ui.keepScreenOn = appPrefs.keepScreenOn
        ui.savePhotosToGallery = appPrefs.savePhotosToGallery
        ui.themeMode = appPrefs.themeMode
        let sent = ccSent.loadAll()
        let standalone = Self.countStandaloneStatus(sent: sent)
        ui.standalonePhotoCount = standalone.total
        ui.unsentStandalonePhotoCount = standalone.unsent
        ui.sentStandalonePhotoCount = standalone.sent
        ui.sentRecords = sent
        ui.hasUnsentToShare = Self.computeHasUnsentToShare(
            rides: ui.rides,
            unsentStandaloneCount: standalone.unsent,
            lastFitPath: ui.lastFitPath,
            sent: sent
        )
    }

    func requestLocationPermission() {
        location.requestPermission()
    }

    func dismissIntro() {
        appPrefs.introSeen = true
        show(.ride)
    }

    func replayIntro() {
        appPrefs.introSeen = false
        show(.intro)
    }

    func openSettings() {
        show(.settings)
        refreshPermissions()
        Task { [weak self] in
            guard let self else { return }
            self.ui.ccAccount = await self.ccAuth.currentAccount()
        }
    }

    func closeSettings() { show(.ride) }

    func openRides() {
        loadRides()
        show(.rides)
    }

    func closeRides() { show(.ride) }

    func openHelp(returnTo: Screen = .settings) {
        helpReturnScreen = returnTo
        show(.help)
    }

    func closeHelp() { show(helpReturnScreen) }

    func openPairRadar() {
        radar.openPairing()
        show(.pairRadar)
    }

    func closePairRadar() {
        radar.closePairing(rideIdle: controller.timer == .idle)
        show(.settings)
        loadRides()
    }

    func setImperial(_ value: Bool) {
        appPrefs.imperial = value
        ui.imperial = value
        ui.scout.imperial = value
    }

    func setKeepScreenOn(_ value: Bool) {
        appPrefs.keepScreenOn = value
        ui.keepScreenOn = value
    }

    func setSavePhotosToGallery(_ value: Bool) {
        appPrefs.savePhotosToGallery = value
        ui.savePhotosToGallery = value
    }

    func setThemeMode(_ value: ThemeMode) {
        appPrefs.themeMode = value
        ui.themeMode = value
    }

    func setTransport(_ transport: RadarTransport) { radar.setTransport(transport) }
    func startRadarScan() { radar.startScan() }
    func stopRadarScan() { radar.stopScan() }
    func selectRadar(_ row: RadarDeviceRow) { radar.select(row) }
    func forgetRadar() { radar.forget() }

    func retryRadar() {
        if controller.timer != .running { return }
        radar.searchFromTap()
        RideFeedback.confirm(undone: false)
        publish()
        wake()
    }

    func startRide() {
        controller.start()
        vehicles.resetRide()
        lastSampleAt = 0
        sampleCount = 0
        rideStartedAtMs = nowMs()
        elapsedBeforePauseMs = 0
        fitSession = RideFitSession()
        if location.hasPermission { location.start() }
        radar.onRideStart()
        persistRideState()
        publish()
        wake()
    }

    func pauseRide() {
        controller.pause()
        elapsedBeforePauseMs += nowMs() - rideStartedAtMs
        location.stop()
        radar.onRideStop()
        fitSession?.flush()
        persistRideState()
        publish()
    }

    func resumeRide() {
        controller.resume()
        rideStartedAtMs = nowMs()
        if location.hasPermission { location.start() }
        radar.onRideStart()
        persistRideState()
        publish()
        wake()
    }

    func stopRide() {
        controller.stop()
        vehicles.resetRide()
        location.stop()
        radar.onRideStop()
        elapsedBeforePauseMs = 0
        sampleCount = 0
        RideRecoveryStore.clear()
        let session = fitSession
        let outFile = session?.outFile
        session?.finish { [weak self] saved in
            if saved == nil, let outFile {
                RidePhotoStore.deleteCompanion(outFile)
            }
            self?.ui.lastFitPath = saved?.path
            self?.loadRides()
        }
        fitSession = nil
        ui.fixLabel = nil
        ui.recovery = nil
        publish()
    }

    func resumeRecoveredRide() {
        guard let pending = pendingRecovery else { return }
        pendingRecovery = nil
        let session = pending.session
        controller.restoreSession(session)
        vehicles.restore(carCount: session.carCount, lastCarSpeedKph: session.lastCarSpeedKph)
        sampleCount = session.sampleCount
        lastSampleAt = 0
        elapsedBeforePauseMs = session.elapsedMs
        rideStartedAtMs = nowMs()
        fitSession = RideFitSession(
            existingFile: pending.fileURL,
            existingRecordCount: Int(session.sampleCount)
        )
        switch session.timer {
        case .running:
            if location.hasPermission { location.start() }
            radar.onRideStart()
        case .paused, .idle:
            break
        }
        persistRideState()
        ui.screen = .ride
        ui.recovery = nil
        publish()
        wake()
    }

    func discardRecovery() {
        let pending = pendingRecovery
        pendingRecovery = nil
        RideRecoveryStore.clear()
        if let file = pending?.fileURL {
            _ = RideFiles.deleteFitAndPhotos(file)
        }
        ui.screen = appPrefs.introSeen ? .ride : .intro
        ui.recovery = nil
    }

    func onTileTap(_ index: Int) {
        if controller.timer != .running {
            ui.userMessage = controller.timer == .paused
                ? L10n.rideResumeToTag
                : L10n.rideStartToTag
            return
        }
        let now = nowMs()
        controller.onTileTap(index: index, nowMs: now)
        if let f = controller.takeFeedback() {
            RideFeedback.confirm(undone: f.undone)
        }
        persistRideState()
        publish(now)
        wake()
    }

    func clearUserMessage() { ui.userMessage = nil }

    func endOpenSurface() {
        if controller.timer != .running {
            ui.userMessage = controller.timer == .paused
                ? L10n.rideResumeToTag
                : L10n.rideStartToTag
            return
        }
        let now = nowMs()
        controller.endOpenSurface(nowMs: now)
        if let f = controller.takeFeedback() {
            RideFeedback.confirm(undone: f.undone)
        }
        persistRideState()
        publish(now)
        wake()
    }

    // MARK: - Photos (in-ride and standalone)

    /// Opens the Take / Choose photo chooser in any timer state (idle, running, or paused).
    func openPhotoChooser() {
        bearing.start()
        pendingPhotoFix = location.latest
        pendingPhotoBearingDeg = nil
        if controller.timer != .running && location.hasPermission {
            location.requestSingleFix { [weak self] fix in
                Task { @MainActor in
                    guard let self, let fix else { return }
                    self.pendingPhotoFix = fix
                    // If a camera photo details sheet is already open without GPS, fill it in live.
                    if var draft = self.ui.photoDraft, draft.fromCamera, draft.lat == nil || draft.lon == nil {
                        draft.lat = fix.latitude
                        draft.lon = fix.longitude
                        draft.accuracyM = fix.accuracyM.map(Double.init)
                        if draft.bearingDeg == nil {
                            draft.bearingDeg = self.bearing.currentBearingDeg(fix: fix)
                        }
                        self.ui.photoDraft = draft
                    }
                }
            }
        }
        ui.showPhotoChooser = true
    }

    func dismissPhotoChooser() {
        ui.showPhotoChooser = false
        if ui.photoDraft == nil {
            stopStandalonePhotoSensors()
        }
    }

    func onCameraPermissionDenied() {
        ui.showPhotoChooser = false
        stopStandalonePhotoSensors()
        ui.userMessage = L10n.ridePhotoCameraDenied
    }

    /// Captures compass bearing + GPS snapshot right as the user launches the camera.
    func snapshotSensorsBeforeCamera() {
        let fix = location.latest ?? pendingPhotoFix
        pendingPhotoFix = fix
        pendingPhotoBearingDeg = bearing.currentBearingDeg(fix: fix)
    }

    func ingestPhotoData(_ data: Data, fromCamera: Bool) {
        let liveFix = location.latest ?? pendingPhotoFix
        let liveBearing = pendingPhotoBearingDeg ?? bearing.currentBearingDeg(fix: liveFix)
        let standalone = fitSession == nil || controller.timer == .idle
        let fallbackCapturedAtMs = nowMs()

        Task {
            let result: (url: URL, exif: PhotoExifMeta, lat: Double?, lon: Double?, acc: Double?, bearing: Double?, capturedAtMs: Int64)? = await Task.detached {
                let exif = RideImagePrep.readExifMeta(data)
                let capturedAtMs = exif.capturedAtMs ?? fallbackCapturedAtMs
                let finalLat: Double?
                let finalLon: Double?
                let finalAcc: Double?
                let finalBearing: Double?

                if fromCamera {
                    finalLat = exif.lat ?? liveFix?.latitude
                    finalLon = exif.lon ?? liveFix?.longitude
                    finalAcc = (exif.lat != nil) ? nil : liveFix?.accuracyM.map(Double.init)
                    finalBearing = exif.bearingDeg ?? liveBearing
                } else {
                    // Never silently substitute the phone's current GPS or compass for a picked gallery photo.
                    finalLat = exif.lat
                    finalLon = exif.lon
                    finalAcc = nil
                    finalBearing = exif.bearingDeg
                }

                guard var jpeg = try? RideImagePrep.prepareJpegForStorage(data) else { return nil }
                if fromCamera {
                    jpeg = RideImagePrep.embedMissingExif(
                        into: jpeg,
                        capturedAtMs: capturedAtMs,
                        lat: finalLat,
                        lon: finalLon,
                        bearingDeg: finalBearing
                    )
                }
                let draftURL = FileManager.default.temporaryDirectory
                    .appendingPathComponent("camera", isDirectory: true)
                    .appendingPathComponent("draft_\(UUID().uuidString).jpg")
                try? FileManager.default.createDirectory(at: draftURL.deletingLastPathComponent(), withIntermediateDirectories: true)
                guard (try? jpeg.write(to: draftURL)) != nil else { return nil }
                return (draftURL, exif, finalLat, finalLon, finalAcc, finalBearing, capturedAtMs)
            }.value

            guard let (draftURL, _, lat, lon, acc, bearingDeg, capturedAtMs) = result else {
                ui.showPhotoChooser = false
                ui.photoDraft = nil
                stopStandalonePhotoSensors()
                ui.userMessage = L10n.ridePhotoFailed
                return
            }

            if !fromCamera || (lat != nil && lon != nil) {
                bearing.stop()
                if fromCamera { location.cancelSingleFix() }
            } else {
                bearing.stop()
            }

            ui.showPhotoChooser = false
            ui.photoDraft = PhotoDraft(
                path: draftURL.path,
                capturedAtMs: capturedAtMs,
                lat: lat,
                lon: lon,
                accuracyM: acc,
                bearingDeg: bearingDeg,
                standalone: standalone,
                fromCamera: fromCamera,
                usingPhoneLocation: false
            )
        }
    }

    /// Explicit rider opt-in to stamp the phone's current GPS position onto a picked photo
    /// that has no EXIF GPS of its own.
    func useCurrentLocationForPhotoDraft() {
        guard let current = ui.photoDraft else { return }
        if let fix = location.latest ?? pendingPhotoFix {
            var updated = current
            updated.lat = fix.latitude
            updated.lon = fix.longitude
            updated.accuracyM = fix.accuracyM.map(Double.init)
            updated.usingPhoneLocation = true
            ui.photoDraft = updated
            return
        }
        guard location.hasPermission else {
            ui.userMessage = L10n.ridePhotoNoPhoneFix
            return
        }
        let targetPath = current.path
        location.requestSingleFix { [weak self] fresh in
            Task { @MainActor in
                guard let self else { return }
                if let fresh, var draft = self.ui.photoDraft, draft.path == targetPath {
                    self.pendingPhotoFix = fresh
                    draft.lat = fresh.latitude
                    draft.lon = fresh.longitude
                    draft.accuracyM = fresh.accuracyM.map(Double.init)
                    draft.usingPhoneLocation = true
                    self.ui.photoDraft = draft
                } else if fresh == nil {
                    self.ui.userMessage = L10n.ridePhotoNoPhoneFix
                }
            }
        }
    }

    func discardPhotoDraft() {
        if let path = ui.photoDraft?.path {
            try? FileManager.default.removeItem(atPath: path)
        }
        ui.photoDraft = nil
        ui.showPhotoChooser = false
        stopStandalonePhotoSensors()
    }

    func savePhoto(title: String, note: String) {
        guard let draft = ui.photoDraft else { return }
        stopStandalonePhotoSensors()
        let session = fitSession
        let attachToRide = !draft.standalone && session != nil && controller.timer != .idle

        Task {
            let saved: RidePhoto?
            do {
                var jpeg = try Data(contentsOf: URL(fileURLWithPath: draft.path))
                if draft.fromCamera, draft.lat != nil, draft.lon != nil {
                    jpeg = RideImagePrep.embedMissingExif(
                        into: jpeg,
                        capturedAtMs: draft.capturedAtMs,
                        lat: draft.lat,
                        lon: draft.lon,
                        bearingDeg: draft.bearingDeg
                    )
                }
                if draft.fromCamera && appPrefs.savePhotosToGallery {
                    await RideImagePrep.saveJpegToGallery(jpeg)
                }
                if attachToRide, let session {
                    saved = try RidePhotoStore.addPreparedJpeg(
                        fitFile: session.outFile,
                        jpegBytes: jpeg,
                        capturedAtMs: draft.capturedAtMs,
                        lat: draft.lat,
                        lon: draft.lon,
                        accuracyM: draft.accuracyM,
                        bearingDeg: draft.bearingDeg,
                        title: title,
                        note: note
                    )
                } else {
                    saved = try RidePhotoStore.addStandaloneJpeg(
                        jpegBytes: jpeg,
                        capturedAtMs: draft.capturedAtMs,
                        lat: draft.lat,
                        lon: draft.lon,
                        accuracyM: draft.accuracyM,
                        bearingDeg: draft.bearingDeg,
                        title: title,
                        note: note
                    )
                }
            } catch {
                saved = nil
            }
            try? FileManager.default.removeItem(atPath: draft.path)
            ui.photoDraft = nil
            if attachToRide, let session {
                ui.ridePhotoCount = RidePhotoStore.count(session.outFile)
            }
            refreshSentAndStandaloneCounts()
            if saved == nil {
                ui.userMessage = L10n.ridePhotoFailed
            } else {
                ui.userMessage = attachToRide ? L10n.ridePhotoSaved : L10n.ridePhotoSavedStandalone
            }
        }
    }

    private func stopStandalonePhotoSensors() {
        bearing.stop()
        location.cancelSingleFix()
        pendingPhotoFix = nil
        pendingPhotoBearingDeg = nil
    }

    // MARK: - Rides & Photos browser

    func openRidePhotos(_ ride: RideFile) {
        viewingRideFitURL = ride.fileURL
        ui.viewingStandalonePhotos = false
        ui.viewingRideName = ride.name
        ui.viewingRideFileName = ride.fileURL.lastPathComponent
        ui.viewingPhotos = RidePhotoStore.list(ride.fileURL)
        ui.sentRecords = ccSent.loadAll()
        ui.screen = .ridePhotos
    }

    func openStandalonePhotos() {
        viewingRideFitURL = nil
        ui.viewingStandalonePhotos = true
        ui.viewingRideName = L10n.settingsStandalonePhotosTitle
        ui.viewingRideFileName = nil
        ui.viewingPhotos = RidePhotoStore.listStandalone()
        ui.sentRecords = ccSent.loadAll()
        ui.screen = .ridePhotos
    }

    func closeRidePhotos() {
        viewingRideFitURL = nil
        ui.viewingStandalonePhotos = false
        ui.viewingPhotos = []
        ui.viewingRideName = nil
        ui.viewingRideFileName = nil
        ui.screen = .rides
        loadRides()
    }

    func updateViewingPhotoMeta(photoId: String, title: String, note: String) {
        let updated: RidePhoto?
        if ui.viewingStandalonePhotos {
            updated = RidePhotoStore.updateStandaloneMeta(photoId: photoId, title: title, note: note)
            ui.viewingPhotos = RidePhotoStore.listStandalone()
        } else if let fit = viewingRideFitURL {
            updated = RidePhotoStore.updatePhotoMeta(fitFile: fit, photoId: photoId, title: title, note: note)
            ui.viewingPhotos = RidePhotoStore.list(fit)
        } else {
            updated = nil
        }
        if updated != nil {
            ui.userMessage = L10n.ridePhotoUpdated
        }
    }

    func deleteViewingPhoto(photoId: String) {
        let deleted: Bool
        if ui.viewingStandalonePhotos {
            deleted = RidePhotoStore.deleteStandalonePhoto(photoId: photoId)
            if deleted {
                ccSent.remove(CcSentStore.photoKey(photoId))
            }
            ui.viewingPhotos = RidePhotoStore.listStandalone()
        } else if let fit = viewingRideFitURL {
            deleted = RidePhotoStore.deletePhoto(fitFile: fit, photoId: photoId)
            if deleted {
                ccSent.remove(CcSentStore.ridePhotoKey(fit.lastPathComponent, photoId))
            }
            ui.viewingPhotos = RidePhotoStore.list(fit)
        } else {
            deleted = false
        }
        if deleted {
            refreshSentAndStandaloneCounts()
            loadRides()
            ui.userMessage = L10n.ridePhotoDeleted
        }
    }

    func deleteAllSentStandalonePhotos() {
        let sent = ccSent.loadAll()
        let all = RidePhotoStore.listStandalone()
        for photo in all {
            let key = CcSentStore.photoKey(photo.id)
            if sent[key] != nil {
                _ = RidePhotoStore.deleteStandalonePhoto(photoId: photo.id)
                ccSent.remove(key)
            }
        }
        if ui.viewingStandalonePhotos {
            ui.viewingPhotos = RidePhotoStore.listStandalone()
        }
        refreshSentAndStandaloneCounts()
        loadRides()
    }

    func shareLastFit(_ target: RideShareTarget) async -> PackedRide? {
        guard let path = ui.lastFitPath else { return nil }
        return await shareRideFile(URL(fileURLWithPath: path), target: target)
    }

    func shareRide(_ ride: RideFile, target: RideShareTarget) async -> PackedRide? {
        await shareRideFile(ride.fileURL, target: target)
    }

    func openSendViewingRideToCc() {
        guard let fit = viewingRideFitURL else { return }
        openSendRideToCc(RideFiles.toRideFile(fit), returnTo: .ridePhotos)
    }

    func shareViewingRide(_ target: RideShareTarget) async -> PackedRide? {
        guard let fit = viewingRideFitURL else { return nil }
        return await shareRideFile(fit, target: target)
    }

    func shareStandalonePhotos(_ target: RideShareTarget) async -> PackedRide? {
        do {
            let sent = ccSent.loadAll()
            let packed = try await Task.detached {
                let unsent = RidePhotoStore.listStandalone()
                    .filter { sent[CcSentStore.photoKey($0.id)] == nil }
                return try RideShare.packedStandalonePhotos(photos: unsent)
            }.value
            guard let packed else {
                ui.userMessage = L10n.photoShareFailed
                return nil
            }
            if target == .atlas {
                _ = RideShare.copyToDocuments(packed)
            }
            return packed
        } catch {
            ui.userMessage = L10n.photoShareFailed
            return nil
        }
    }

    func sharePhoto(_ photo: RidePhoto, target: RideShareTarget) async -> PackedRide? {
        do {
            let packed = try await Task.detached {
                try RideShare.packedSinglePhoto(photo)
            }.value
            if target == .atlas {
                _ = RideShare.copyToDocuments(packed)
            }
            return packed
        } catch {
            ui.userMessage = L10n.photoShareFailed
            return nil
        }
    }

    func deleteRide(_ ride: RideFile) {
        let path = ride.fileURL.path
        let fitName = ride.fileURL.lastPathComponent
        for p in RidePhotoStore.list(ride.fileURL) {
            ccSent.remove(CcSentStore.ridePhotoKey(fitName, p.id))
        }
        ccSent.remove(CcSentStore.rideKey(fitName))
        _ = RideFiles.delete(ride)
        if ui.lastFitPath == path { ui.lastFitPath = nil }
        loadRides()
    }

    // MARK: - Cycling Commons Account & Direct Upload

    func signInCc() {
        guard let instance else { return }
        guard !ui.ccAuthBusy else { return }
        ui.ccAuthBusy = true
        Task { [weak self] in
            guard let self else { return }
            do {
                let account = try await self.ccAuth.signInWithWebSession(instance: instance)
                self.ui.ccAccount = account
                self.ui.ccAuthBusy = false
                self.ui.userMessage = String(format: L10n.settingsAccountSignedInMsg, instance.instanceName)
                // If we were blocked by an auth error in SendToCc, clear that stale error.
                if var send = self.ui.sendSession, case .authRequired = send.result?.error {
                    send.result = nil
                    self.ui.sendSession = send
                }
            } catch {
                self.ui.ccAuthBusy = false
                self.ui.userMessage = error.localizedDescription
            }
        }
    }

    func signOutCc() {
        guard let instance else { return }
        guard !ui.ccAuthBusy else { return }
        ui.ccAuthBusy = true
        Task { [weak self] in
            guard let self else { return }
            _ = await self.ccAuth.signOut(instance: instance)
            self.ui.ccAccount = CcAccountState(signedIn: false)
            self.ui.ccAuthBusy = false
            self.ui.userMessage = L10n.settingsAccountSignedOutMsg
        }
    }

    func openSendRideToCc(_ ride: RideFile, returnTo: Screen = .rides) {
        sendReturnScreen = returnTo
        let sentKey = CcSentStore.rideKey(ride.fileURL.lastPathComponent)
        let existing = ccSent.get(sentKey)
        ui.sendSession = SendSessionState(
            title: ride.name,
            source: .ride(fitURL: ride.fileURL),
            sentKey: sentKey,
            extracted: ExtractedRideDrafts(readyDrafts: [], openStretches: [], photosMissingLocation: []),
            loading: true,
            existingSent: existing
        )
        ui.screen = .sendToCc

        Task { [weak self] in
            guard let self else { return }
            let fitURL = ride.fileURL
            let extracted = await Task.detached {
                (try? RideDraftExtractor.extractFromRide(fitFile: fitURL))
                    ?? ExtractedRideDrafts(readyDrafts: [], openStretches: [], photosMissingLocation: [])
            }.value
            if var current = self.ui.sendSession, current.sentKey == sentKey {
                current.extracted = extracted
                current.loading = false
                self.ui.sendSession = current
            }
            self.ui.ccAccount = await self.ccAuth.currentAccount()
        }
    }

    func openSendStandalonePhotosToCc(returnTo: Screen = .rides) {
        let sent = ccSent.loadAll()
        let photos = RidePhotoStore.listStandalone()
            .filter { sent[CcSentStore.photoKey($0.id)] == nil }
        sendReturnScreen = returnTo
        let sentKey = "standalone_photos"
        let extracted = RideDraftExtractor.extractStandalonePhotos(photos)
        ui.sendSession = SendSessionState(
            title: L10n.settingsStandalonePhotosTitle,
            source: .standalonePhotos(photos: photos),
            sentKey: sentKey,
            extracted: extracted,
            loading: false,
            existingSent: nil
        )
        ui.screen = .sendToCc
        Task { [weak self] in
            guard let self else { return }
            self.ui.ccAccount = await self.ccAuth.currentAccount()
        }
    }

    func openSendSinglePhotoToCc(_ photo: RidePhoto, returnTo: Screen = .ridePhotos) {
        sendReturnScreen = returnTo
        let fitURL = ui.viewingStandalonePhotos ? nil : viewingRideFitURL
        let sentKey = fitURL.map { CcSentStore.ridePhotoKey($0.lastPathComponent, photo.id) }
            ?? CcSentStore.photoKey(photo.id)
        let existing = ccSent.get(sentKey)
        let extracted = RideDraftExtractor.extractStandalonePhotos([photo])
        let displayTitle = photo.title.isEmpty ? photo.fileName : photo.title
        ui.sendSession = SendSessionState(
            title: displayTitle,
            source: .singlePhoto(photo: photo, parentRideFitURL: fitURL),
            sentKey: sentKey,
            extracted: extracted,
            loading: false,
            existingSent: existing
        )
        ui.screen = .sendToCc
        Task { [weak self] in
            guard let self else { return }
            self.ui.ccAccount = await self.ccAuth.currentAccount()
        }
    }

    func openSurfaceEndPicker(stretchId: String) {
        guard var send = ui.sendSession else { return }
        send.editingStretchId = stretchId
        ui.sendSession = send
        ui.screen = .surfaceEndPicker
    }

    func setSurfaceStretchEnd(stretchId: String, endIndex: Int?) {
        guard var send = ui.sendSession else { return }
        send.extracted.openStretches = send.extracted.openStretches.map { stretch in
            guard stretch.localId == stretchId else { return stretch }
            var copy = stretch
            copy.chosenEndIndex = endIndex
            return copy
        }
        send.editingStretchId = nil
        ui.sendSession = send
        ui.screen = .sendToCc
    }

    func closeSurfaceEndPicker() {
        if var send = ui.sendSession {
            send.editingStretchId = nil
            ui.sendSession = send
        }
        ui.screen = .sendToCc
    }

    func sendCurrentSessionToCc() {
        guard let instance, var send = ui.sendSession, !send.sending else { return }
        let drafts = send.extracted.allDraftsToSend()
        guard !drafts.isEmpty else {
            ui.userMessage = L10n.sendNothingToSend
            return
        }
        send.sending = true
        send.result = nil
        send.progress = CcBatchProgress(phase: L10n.sendActionSending, completed: 0, total: drafts.count)
        ui.sendSession = send

        Task { [weak self] in
            guard let self else { return }
            let result = await self.ccUpload.sendDrafts(instance: instance, drafts: drafts) { progress in
                Task { @MainActor [weak self] in
                    guard let self, var s = self.ui.sendSession else { return }
                    s.progress = progress
                    self.ui.sendSession = s
                }
            }
            self.ui.ccAccount = await self.ccAuth.currentAccount()
            guard var s = self.ui.sendSession else { return }
            s.sending = false
            s.result = result
            if result.error == nil && result.draftsSent > 0 {
                let now = self.nowMs()
                let webUrl = result.firstWebUrl ?? instance.inboxUrl
                let record = SentInboxRecord(
                    sentAtMs: now,
                    draftsSent: result.draftsSent,
                    photosSent: result.photosSent,
                    webUrl: webUrl
                )
                let photoRecord = SentInboxRecord(
                    sentAtMs: now,
                    draftsSent: 1,
                    photosSent: 1,
                    webUrl: webUrl
                )
                switch s.source {
                case .ride(let fitURL):
                    self.ccSent.record(s.sentKey, entry: record)
                    for d in drafts {
                        for p in d.photos {
                            self.ccSent.record(CcSentStore.ridePhotoKey(fitURL.lastPathComponent, p.id), entry: photoRecord)
                        }
                    }
                case .standalonePhotos:
                    for d in drafts {
                        for p in d.photos {
                            self.ccSent.record(CcSentStore.photoKey(p.id), entry: photoRecord)
                        }
                    }
                case .singlePhoto:
                    self.ccSent.record(s.sentKey, entry: record)
                }
                s.existingSent = record
                self.refreshSentAndStandaloneCounts()
            }
            self.ui.sendSession = s
        }
    }

    func exportManualFromSendSession() async -> PackedRide? {
        guard let send = ui.sendSession else { return nil }
        switch send.source {
        case .ride(let fitURL):
            return await shareRideFile(fitURL, target: .file)
        case .standalonePhotos:
            return await shareStandalonePhotos(.file)
        case .singlePhoto(let photo, _):
            return await sharePhoto(photo, target: .file)
        }
    }

    func closeSendToCc() {
        ui.sendSession = nil
        ui.screen = sendReturnScreen
        if sendReturnScreen == .rides {
            loadRides()
        } else if sendReturnScreen == .ridePhotos {
            if ui.viewingStandalonePhotos {
                ui.viewingPhotos = RidePhotoStore.listStandalone()
            } else if let fit = viewingRideFitURL {
                ui.viewingPhotos = RidePhotoStore.list(fit)
            }
            ui.sentRecords = ccSent.loadAll()
        }
    }

    // MARK: - Internal helpers

    private func show(_ screen: Screen) { ui.screen = screen }

    private func loadRides() {
        Task {
            let rides = await Task.detached { RideFiles.list() }.value
            let sent = ccSent.loadAll()
            let standalone = Self.countStandaloneStatus(sent: sent)
            ui.rides = rides
            ui.standalonePhotoCount = standalone.total
            ui.unsentStandalonePhotoCount = standalone.unsent
            ui.sentStandalonePhotoCount = standalone.sent
            ui.sentRecords = sent
            ui.hasUnsentToShare = Self.computeHasUnsentToShare(
                rides: rides,
                unsentStandaloneCount: standalone.unsent,
                lastFitPath: ui.lastFitPath,
                sent: sent
            )
        }
    }

    private func refreshSentAndStandaloneCounts() {
        let sent = ccSent.loadAll()
        let standalone = Self.countStandaloneStatus(sent: sent)
        ui.sentRecords = sent
        ui.standalonePhotoCount = standalone.total
        ui.unsentStandalonePhotoCount = standalone.unsent
        ui.sentStandalonePhotoCount = standalone.sent
        ui.hasUnsentToShare = Self.computeHasUnsentToShare(
            rides: ui.rides,
            unsentStandaloneCount: standalone.unsent,
            lastFitPath: ui.lastFitPath,
            sent: sent
        )
    }

    private static func countStandaloneStatus(
        sent: [String: SentInboxRecord]
    ) -> (total: Int, unsent: Int, sent: Int) {
        let all = RidePhotoStore.listStandalone()
        let sentCount = all.filter { sent[CcSentStore.photoKey($0.id)] != nil }.count
        return (all.count, all.count - sentCount, sentCount)
    }

    private static func computeHasUnsentToShare(
        rides: [RideFile],
        unsentStandaloneCount: Int,
        lastFitPath: String?,
        sent: [String: SentInboxRecord]
    ) -> Bool {
        if unsentStandaloneCount > 0 { return true }
        if rides.contains(where: { sent[CcSentStore.rideKey($0.fileURL.lastPathComponent)] == nil }) {
            return true
        }
        if let lastFitPath {
            let name = URL(fileURLWithPath: lastFitPath).lastPathComponent
            if sent[CcSentStore.rideKey(name)] == nil { return true }
        }
        return false
    }

    private func writeSample(_ nowMs: Int64) {
        let tag = controller.drainTag()
        let fix = location.latest
        let observation = radar.observation()
        let channels = observation.fitChannels()
        let riderKph = fix?.speedMps.map { Int($0 * Self.kphPerMps) } ?? 0
        vehicles.onSample(
            tracking: observation.tracking,
            occupiedCount: observation.occupiedCount(),
            nearestClosingKph: observation.nearestClosingKph(),
            nearestRangeM: observation.nearestRangeM(),
            riderKph: riderKph
        )
        fitSession?.appendSample(
            nowMs: nowMs,
            fix: fix,
            poiType: tag?.type ?? 0,
            poiDetail: tag?.detail ?? 0,
            radarCount: channels[0],
            radarNear: channels[1],
            radarSpeed: channels[2]
        )
        sampleCount += 1
        persistRideState(nowMs)
    }

    private func persistRideState(_ nowMs: Int64? = nil) {
        let now = nowMs ?? self.nowMs()
        if controller.timer == .idle { return }
        guard let session = fitSession else { return }
        RideRecoveryStore.save(
            fitPath: session.outFile.path,
            session: controller.sessionSnapshot(
                elapsedMs: currentElapsedMs(now),
                sampleCount: sampleCount,
                carCount: vehicles.carCount,
                lastCarSpeedKph: vehicles.lastCarSpeedKph
            )
        )
    }

    private func currentElapsedMs(_ nowMs: Int64) -> Int64 {
        switch controller.timer {
        case .idle: 0
        case .paused: elapsedBeforePauseMs
        case .running: elapsedBeforePauseMs + (nowMs - rideStartedAtMs)
        }
    }

    private func publish(_ nowMs: Int64? = nil) {
        let now = nowMs ?? self.nowMs()
        let timer = controller.timer
        let elapsedMs = currentElapsedMs(now)
        ui.scout = withRadar(controller.snapshot(nowMs: now))
        ui.elapsedSec = elapsedMs / 1000
        ui.sampleCount = sampleCount
        ui.pendingTags = controller.queueSize()
        if timer != .idle { ui.fixLabel = fixLabel() }
        ui.radar = radar.status
        ui.ridePhotoCount = fitSession.map { RidePhotoStore.count($0.outFile) } ?? 0
    }

    private func withRadar(_ base: ScoutUiState) -> ScoutUiState {
        var copy = base
        copy.radarLive = radar.status.tracking
        copy.carCount = vehicles.carCount
        copy.lastCarSpeedKph = vehicles.lastCarSpeedKph
        copy.imperial = appPrefs.imperial
        return copy
    }

    private func fixLabel() -> String? {
        guard let fix = location.latest else { return nil }
        guard let accuracy = fix.accuracyM else { return L10n.rideGpsReady }
        if appPrefs.imperial {
            return String(format: L10n.rideGpsAccuracyFt, Int((accuracy * Self.feetPerMetre).rounded()))
        }
        return String(format: L10n.rideGpsAccuracyM, Int(accuracy.rounded()))
    }

    private func shareRideFile(_ fitFile: URL, target: RideShareTarget) async -> PackedRide? {
        guard FileManager.default.fileExists(atPath: fitFile.path) else { return nil }
        do {
            let packed = try await Task.detached {
                try RideShare.packed(fitFile)
            }.value
            if target == .atlas {
                _ = RideShare.copyToDocuments(packed)
            }
            return packed
        } catch {
            ui.userMessage = L10n.rideShareFailed
            return nil
        }
    }

    private func nowMs() -> Int64 { Self.nowMsStatic() }

    private static func nowMsStatic() -> Int64 {
        Int64(Date().timeIntervalSince1970 * 1000)
    }

    private static func formatElapsedMs(_ elapsedMs: Int64) -> String {
        let totalSec = max(elapsedMs / 1000, 0)
        return String(format: "%d:%02d", totalSec / 60, totalSec % 60)
    }
}

struct RideUiModel: Equatable {
    var screen: Screen = .ride
    var scout: ScoutUiState = ScoutUiState()
    var elapsedSec: Int64 = 0
    var sampleCount: Int64 = 0
    var pendingTags: Int = 0
    var hasLocationPermission: Bool = false
    var fixLabel: String? = nil
    var lastFitPath: String? = nil
    var radar: RadarStatus = RadarStatus()
    var imperial: Bool = false
    var keepScreenOn: Bool = false
    var savePhotosToGallery: Bool = true
    var themeMode: ThemeMode = .system
    var rides: [RideFile] = []
    var userMessage: String? = nil
    var recovery: RecoveryPrompt? = nil
    var showPhotoChooser: Bool = false
    var photoDraft: PhotoDraft? = nil
    var viewingPhotos: [RidePhoto] = []
    var viewingRideName: String? = nil
    var viewingRideFileName: String? = nil
    var viewingStandalonePhotos: Bool = false
    var ridePhotoCount: Int = 0
    var standalonePhotoCount: Int = 0
    var unsentStandalonePhotoCount: Int = 0
    var sentStandalonePhotoCount: Int = 0
    var hasUnsentToShare: Bool = false
    var atlasName: String? = nil
    var atlasReviewUrl: String? = nil
    var atlasInboxUrl: String? = nil
    var ccAccount: CcAccountState = CcAccountState()
    var ccAuthBusy: Bool = false
    var sendSession: SendSessionState? = nil
    var sentRecords: [String: SentInboxRecord] = [:]
}
