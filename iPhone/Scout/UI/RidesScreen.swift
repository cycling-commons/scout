// SPDX-License-Identifier: MIT
import SwiftUI

struct RidesScreen: View {
    @ObservedObject var model: RideViewModel
    var onOpenLink: (String) -> Void
    var onSharePacked: (PackedRide, RideShareTarget) -> Void

    @State private var sharingRide: RideFile?
    @State private var sharingStandalone = false
    @State private var confirmDeleteAllSent = false
    @Environment(\.scoutColors) private var colors

    var body: some View {
        let ui = model.ui
        let unsentRides = ui.rides.filter { ui.sentRecords[CcSentStore.rideKey($0.fileURL.lastPathComponent)] == nil }
        let sentRides = ui.rides.filter { ui.sentRecords[CcSentStore.rideKey($0.fileURL.lastPathComponent)] != nil }
        let hasToSend = ui.unsentStandalonePhotoCount > 0 || !unsentRides.isEmpty
        let hasSent = ui.sentStandalonePhotoCount > 0 || !sentRides.isEmpty

        ScoutPage(title: L10n.settingsRides, titleColor: colors.brand, onBack: model.closeRides) {
            ScrollView {
                VStack(alignment: .leading, spacing: ScoutSpacing.lg) {
                    Text(L10n.settingsRidesHint)
                        .font(ScoutType.body)
                        .foregroundStyle(colors.textSecondary)

                    if !hasToSend && !hasSent {
                        Text(L10n.settingsRidesEmpty)
                            .font(ScoutType.body)
                            .foregroundStyle(colors.textSecondary)
                    } else {
                        if hasToSend {
                            ScoutSection(title: L10n.ridesSectionToSend, titleColor: colors.brand) {
                                VStack(alignment: .leading, spacing: 0) {
                                    if ui.unsentStandalonePhotoCount > 0 {
                                        StandalonePhotosRow(
                                            count: ui.unsentStandalonePhotoCount,
                                            onOpen: model.openStandalonePhotos,
                                            onShare: {
                                                if ui.atlasName != nil {
                                                    sharingStandalone = true
                                                } else {
                                                    Task {
                                                        if let packed = await model.shareStandalonePhotos(.file) {
                                                            onSharePacked(packed, .file)
                                                        }
                                                    }
                                                }
                                            }
                                        )
                                        if !unsentRides.isEmpty {
                                            Divider().overlay(colors.outline)
                                        }
                                    }
                                    ForEach(Array(unsentRides.enumerated()), id: \.element.id) { index, ride in
                                        if index > 0 {
                                            Divider().overlay(colors.outline)
                                        }
                                        RideRow(
                                            ride: ride,
                                            onShare: {
                                                if ui.atlasName != nil {
                                                    sharingRide = ride
                                                } else {
                                                    Task {
                                                        if let packed = await model.shareRide(ride, target: .file) {
                                                            onSharePacked(packed, .file)
                                                        }
                                                    }
                                                }
                                            },
                                            onDelete: { model.deleteRide(ride) },
                                            onOpenPhotos: { model.openRidePhotos(ride) }
                                        )
                                    }
                                }
                            }
                        }

                        if hasSent {
                            ScoutSection(title: L10n.ridesSectionSent, titleColor: colors.recording) {
                                VStack(alignment: .leading, spacing: 0) {
                                    if ui.sentStandalonePhotoCount > 0 {
                                        SentStandalonePhotosRow(
                                            count: ui.sentStandalonePhotoCount,
                                            onOpen: model.openStandalonePhotos,
                                            onDeleteAll: { confirmDeleteAllSent = true }
                                        )
                                        if !sentRides.isEmpty {
                                            Divider().overlay(colors.outline)
                                        }
                                    }
                                    ForEach(Array(sentRides.enumerated()), id: \.element.id) { index, ride in
                                        if index > 0 {
                                            Divider().overlay(colors.outline)
                                        }
                                        RideRow(
                                            ride: ride,
                                            onShare: nil,
                                            onDelete: { model.deleteRide(ride) },
                                            onOpenPhotos: { model.openRidePhotos(ride) }
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
                .padding(.horizontal, ScoutSpacing.lg)
                .padding(.bottom, ScoutSpacing.xxl)
            }
        }
        .alert(L10n.shareRideTitle, isPresented: Binding(
            get: { sharingRide != nil },
            set: { if !$0 { sharingRide = nil } }
        )) {
            if let ride = sharingRide, let name = ui.atlasName {
                Button(String(format: L10n.shareDirectAtlas, name)) {
                    sharingRide = nil
                    model.openSendRideToCc(ride, returnTo: .rides)
                }
                Button(L10n.shareOtherApps) {
                    let chosen = ride
                    sharingRide = nil
                    Task {
                        if let packed = await model.shareRide(chosen, target: .file) {
                            onSharePacked(packed, .file)
                        }
                    }
                }
            }
            Button(L10n.rideActionCancel, role: .cancel) { sharingRide = nil }
        } message: {
            if let name = ui.atlasName {
                Text(String(format: L10n.shareRideHint, name))
            }
        }
        .alert(L10n.sharePhotosTitle, isPresented: $sharingStandalone) {
            if let name = ui.atlasName {
                Button(String(format: L10n.shareDirectAtlas, name)) {
                    sharingStandalone = false
                    model.openSendStandalonePhotosToCc(returnTo: .rides)
                }
                Button(L10n.shareOtherApps) {
                    sharingStandalone = false
                    Task {
                        if let packed = await model.shareStandalonePhotos(.file) {
                            onSharePacked(packed, .file)
                        }
                    }
                }
            }
            Button(L10n.rideActionCancel, role: .cancel) { sharingStandalone = false }
        } message: {
            if let name = ui.atlasName {
                Text(String(format: L10n.sharePhotosHint, name))
            }
        }
        .alert(L10n.ridesDeleteAllSentConfirmTitle, isPresented: $confirmDeleteAllSent) {
            Button(L10n.rideActionCancel, role: .cancel) {}
            Button(L10n.settingsDelete, role: .destructive) {
                model.deleteAllSentStandalonePhotos()
            }
        } message: {
            Text(L10n.ridesDeleteAllSentConfirmMessage)
        }
    }
}

private struct StandalonePhotosRow: View {
    var count: Int
    var onOpen: () -> Void
    var onShare: () -> Void
    @Environment(\.scoutColors) private var colors

    var body: some View {
        HStack(spacing: ScoutSpacing.md) {
            HStack(spacing: ScoutSpacing.md) {
                Image(systemName: "camera.fill")
                    .foregroundStyle(colors.brand)
                VStack(alignment: .leading, spacing: 2) {
                    Text(L10n.settingsStandaloneTitle)
                        .font(ScoutType.label)
                        .foregroundStyle(colors.textPrimary)
                        .lineLimit(1)
                    Text(L10n.settingsStandaloneSubtitle)
                        .font(ScoutType.bodySmall)
                        .foregroundStyle(colors.textSecondary)
                        .lineLimit(1)
                    Text(L10n.ridePhotoCount(count))
                        .font(ScoutType.bodySmall)
                        .foregroundStyle(colors.brand)
                        .lineLimit(1)
                }
            }
            .frame(maxWidth: .infinity, alignment: .leading)
            .contentShape(Rectangle())
            .onTapGesture(perform: onOpen)

            Button(action: onShare) {
                Image(systemName: "square.and.arrow.up")
                    .foregroundStyle(colors.brand)
                    .frame(width: 36, height: 36)
            }
            .accessibilityLabel(L10n.settingsShare)
        }
        .padding(.vertical, ScoutSpacing.sm)
    }
}

private struct SentStandalonePhotosRow: View {
    var count: Int
    var onOpen: () -> Void
    var onDeleteAll: () -> Void
    @Environment(\.scoutColors) private var colors

    var body: some View {
        HStack(spacing: ScoutSpacing.md) {
            HStack(spacing: ScoutSpacing.md) {
                Image(systemName: "checkmark.circle.fill")
                    .foregroundStyle(colors.recording)
                VStack(alignment: .leading, spacing: 2) {
                    Text(L10n.ridesSentPhotosTitle)
                        .font(ScoutType.label)
                        .foregroundStyle(colors.textPrimary)
                        .lineLimit(1)
                    Text(L10n.ridesSentPhotosSubtitle)
                        .font(ScoutType.bodySmall)
                        .foregroundStyle(colors.textSecondary)
                        .lineLimit(1)
                    Text(L10n.ridePhotoCount(count))
                        .font(ScoutType.bodySmall)
                        .foregroundStyle(colors.recording)
                        .lineLimit(1)
                }
            }
            .frame(maxWidth: .infinity, alignment: .leading)
            .contentShape(Rectangle())
            .onTapGesture(perform: onOpen)

            Button(action: onDeleteAll) {
                Image(systemName: "trash")
                    .foregroundStyle(colors.brand)
                    .frame(width: 36, height: 36)
            }
            .accessibilityLabel(L10n.ridesDeleteAllSent)
        }
        .padding(.vertical, ScoutSpacing.sm)
    }
}

private struct RideRow: View {
    var ride: RideFile
    var onShare: (() -> Void)?
    var onDelete: () -> Void
    var onOpenPhotos: () -> Void
    @Environment(\.scoutColors) private var colors

    var body: some View {
        HStack {
            VStack(alignment: .leading, spacing: 2) {
                Text(ride.name)
                    .font(ScoutType.body)
                    .foregroundStyle(colors.textPrimary)
                    .lineLimit(1)
                Text(String(format: L10n.settingsRideMeta, formattedDate(ride.modifiedMs), String(format: "%.1f KB", Double(ride.sizeBytes) / 1024)))
                    .font(ScoutType.bodySmall)
                    .foregroundStyle(colors.textSecondary)
                if ride.photoCount > 0 {
                    Text(L10n.ridePhotoCount(ride.photoCount))
                        .font(ScoutType.bodySmall)
                        .foregroundStyle(colors.brand)
                }
            }
            .frame(maxWidth: .infinity, alignment: .leading)
            .contentShape(Rectangle())
            .onTapGesture { if ride.photoCount > 0 { onOpenPhotos() } }
            if let onShare {
                Button(action: onShare) {
                    Image(systemName: "square.and.arrow.up")
                        .foregroundStyle(colors.textSecondary)
                        .frame(width: 36, height: 36)
                }
                .accessibilityLabel(L10n.settingsShare)
            }
            Button(action: onDelete) {
                Image(systemName: "trash")
                    .foregroundStyle(colors.brand)
                    .frame(width: 36, height: 36)
            }
            .accessibilityLabel(L10n.settingsDelete)
        }
        .padding(.vertical, ScoutSpacing.sm)
    }

    private func formattedDate(_ ms: Int64) -> String {
        let date = Date(timeIntervalSince1970: TimeInterval(ms) / 1000)
        return DateFormatter.localizedString(from: date, dateStyle: .medium, timeStyle: .short)
    }
}
