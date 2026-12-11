// SPDX-License-Identifier: MIT
import SwiftUI
import UIKit

@main
struct ScoutApp: App {
    @StateObject private var model = RideViewModel()
    @Environment(\.scenePhase) private var scenePhase
    @Environment(\.colorScheme) private var colorScheme
    @State private var shareItems: [Any]?

    var body: some Scene {
        WindowGroup {
            RootView(model: model, onOpenLink: openLink, onSharePacked: sharePacked)
                .scoutTheme(dark: model.ui.themeMode.isDark(systemDark: colorScheme == .dark))
                .statusBarHidden(false)
                .onAppear {
                    UIApplication.shared.isIdleTimerDisabled =
                        model.ui.keepScreenOn && model.ui.scout.timer == .running
                }
                .onChange(of: model.ui.keepScreenOn) { _, _ in syncIdleTimer() }
                .onChange(of: model.ui.scout.timer) { _, _ in syncIdleTimer() }
                .sheet(isPresented: Binding(
                    get: { shareItems != nil },
                    set: { if !$0 { shareItems = nil } }
                )) {
                    if let items = shareItems {
                        ActivityView(items: items)
                    }
                }
        }
        .onChange(of: scenePhase) { _, phase in
            model.setUiVisible(phase == .active)
            if phase == .active { model.refreshPermissions() }
        }
    }

    private func syncIdleTimer() {
        UIApplication.shared.isIdleTimerDisabled =
            model.ui.keepScreenOn && model.ui.scout.timer == .running
    }

    private func openLink(_ url: String) {
        guard let u = URL(string: url) else { return }
        UIApplication.shared.open(u)
    }

    private func sharePacked(_ packed: PackedRide, target: RideShareTarget) {
        if target == .atlas, let url = model.ui.atlasReviewUrl, let u = URL(string: url) {
            UIApplication.shared.open(u)
            return
        }
        shareItems = [packed.fileURL]
    }
}

private struct RootView: View {
    @ObservedObject var model: RideViewModel
    var onOpenLink: (String) -> Void
    var onSharePacked: (PackedRide, RideShareTarget) -> Void
    @Environment(\.scoutColors) private var colors

    var body: some View {
        Group {
            switch model.ui.screen {
            case .intro:
                IntroScreen(
                    onContinue: {
                        model.dismissIntro()
                        model.requestLocationPermission()
                    },
                    onOpenLink: onOpenLink
                )
            case .recovery:
                if let prompt = model.ui.recovery {
                    RecoveryScreen(
                        prompt: prompt,
                        onResume: {
                            model.requestLocationPermission()
                            model.resumeRecoveredRide()
                        },
                        onDiscard: model.discardRecovery
                    )
                }
            case .pairRadar:
                PairRadarScreen(model: model)
            case .settings:
                SettingsScreen(model: model, onOpenLink: onOpenLink)
            case .rides:
                RidesScreen(model: model, onOpenLink: onOpenLink, onSharePacked: onSharePacked)
            case .ridePhotos:
                RidePhotosScreen(
                    rideName: model.ui.viewingRideName ?? "",
                    rideFileName: model.ui.viewingRideFileName,
                    isStandalone: model.ui.viewingStandalonePhotos,
                    photos: model.ui.viewingPhotos,
                    atlasName: model.ui.atlasName,
                    sentRecords: model.ui.sentRecords,
                    onBack: model.closeRidePhotos,
                    onEditMeta: { photoId, title, note in
                        model.updateViewingPhotoMeta(photoId: photoId, title: title, note: note)
                    },
                    onDeletePhoto: { photoId in
                        model.deleteViewingPhoto(photoId: photoId)
                    },
                    onDeleteAllSentStandalonePhotos: model.deleteAllSentStandalonePhotos,
                    onSendPhotoToAtlas: { photo in
                        model.openSendSinglePhotoToCc(photo, returnTo: .ridePhotos)
                    },
                    onExportPhoto: { photo in
                        Task {
                            if let packed = await model.sharePhoto(photo, target: .file) {
                                onSharePacked(packed, .file)
                            }
                        }
                    },
                    onSendRideToAtlas: model.openSendViewingRideToCc,
                    onExportRide: {
                        Task {
                            if let packed = await model.shareViewingRide(.file) {
                                onSharePacked(packed, .file)
                            }
                        }
                    },
                    onOpenLink: onOpenLink
                )
            case .sendToCc:
                if let send = model.ui.sendSession {
                    SendToCcScreen(
                        send: send,
                        account: model.ui.ccAccount,
                        authBusy: model.ui.ccAuthBusy,
                        atlasName: model.ui.atlasName ?? "Atlas",
                        onBack: model.closeSendToCc,
                        onSignIn: model.signInCc,
                        onSetEnd: { stretchId in model.openSurfaceEndPicker(stretchId: stretchId) },
                        onSend: model.sendCurrentSessionToCc,
                        onExportManual: {
                            Task {
                                if let packed = await model.exportManualFromSendSession() {
                                    onSharePacked(packed, .file)
                                }
                            }
                        },
                        onOpenLink: onOpenLink
                    )
                }
            case .surfaceEndPicker:
                if let send = model.ui.sendSession,
                   let stretchId = send.editingStretchId,
                   let stretch = send.extracted.openStretches.first(where: { $0.localId == stretchId }) {
                    SurfaceEndPickerScreen(
                        stretch: stretch,
                        onConfirm: { idx in model.setSurfaceStretchEnd(stretchId: stretch.localId, endIndex: idx) },
                        onLeaveOpen: { model.setSurfaceStretchEnd(stretchId: stretch.localId, endIndex: nil) },
                        onBack: model.closeSurfaceEndPicker
                    )
                }
            case .help:
                HelpScreen(onBack: model.closeHelp, onOpenLink: onOpenLink)
            case .ride:
                ScoutRideScreen(model: model, onOpenLink: onOpenLink, onSharePacked: onSharePacked)
            }
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .background(colors.screen.ignoresSafeArea())
        .preferredColorScheme(nil)
    }
}

private struct ActivityView: UIViewControllerRepresentable {
    var items: [Any]

    func makeUIViewController(context: Context) -> UIActivityViewController {
        UIActivityViewController(activityItems: items, applicationActivities: nil)
    }

    func updateUIViewController(_ uiViewController: UIActivityViewController, context: Context) {}
}
