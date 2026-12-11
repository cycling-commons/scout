// SPDX-License-Identifier: MIT
import SwiftUI
import UIKit

struct RidePhotosScreen: View {
    var rideName: String
    var rideFileName: String?
    var isStandalone: Bool
    var photos: [RidePhoto]
    var atlasName: String?
    var sentRecords: [String: SentInboxRecord]
    var onBack: () -> Void
    var onEditMeta: (String, String, String) -> Void
    var onDeletePhoto: (String) -> Void
    var onDeleteAllSentStandalonePhotos: () -> Void
    var onSendPhotoToAtlas: (RidePhoto) -> Void
    var onExportPhoto: (RidePhoto) -> Void
    var onSendRideToAtlas: () -> Void
    var onExportRide: () -> Void
    var onOpenLink: (String) -> Void

    @State private var editingPhoto: RidePhoto?
    @State private var editTitle = ""
    @State private var editNote = ""
    @State private var sharingPhoto: RidePhoto?
    @State private var sharingRide = false
    @State private var confirmDeleteAllSent = false
    @Environment(\.scoutColors) private var colors

    private func sentRecordFor(_ photo: RidePhoto) -> SentInboxRecord? {
        if isStandalone { return sentRecords[CcSentStore.photoKey(photo.id)] }
        if let rideFileName {
            return sentRecords[CcSentStore.ridePhotoKey(rideFileName, photo.id)]
                ?? sentRecords[CcSentStore.rideKey(rideFileName)]
        }
        return sentRecords[CcSentStore.photoKey(photo.id)]
    }

    var body: some View {
        let unsentPhotos = photos.filter { sentRecordFor($0) == nil }
        let sentPhotos = photos.filter { sentRecordFor($0) != nil }
        let rideAlreadySent = !isStandalone
            && rideFileName.map { sentRecords[CcSentStore.rideKey($0)] != nil } ?? false
        let pageTitle = isStandalone ? L10n.settingsStandalonePhotosTitle : L10n.settingsRidePhotosTitle
        let subtitle = isStandalone ? L10n.settingsStandaloneSubtitle : rideName

        ScoutPage(title: pageTitle, titleColor: colors.brand, onBack: onBack) {
            ScrollView {
                VStack(alignment: .leading, spacing: ScoutSpacing.lg) {
                    if !subtitle.isEmpty {
                        Text(subtitle)
                            .font(ScoutType.body)
                            .foregroundStyle(colors.textSecondary)
                    }
                    if photos.isEmpty {
                        Text(L10n.settingsRidePhotosEmpty)
                            .font(ScoutType.body)
                            .foregroundStyle(colors.textSecondary)
                    } else {
                        if !unsentPhotos.isEmpty {
                            ScoutSection(title: L10n.ridesSectionToSend, titleColor: colors.brand) {
                                VStack(alignment: .leading, spacing: ScoutSpacing.md) {
                                    ForEach(Array(unsentPhotos.enumerated()), id: \.element.id) { idx, photo in
                                        if idx > 0 {
                                            Divider().overlay(colors.outline)
                                        }
                                        PhotoRowCard(
                                            photo: photo,
                                            onShare: isStandalone ? {
                                                if atlasName != nil {
                                                    sharingPhoto = photo
                                                } else {
                                                    onExportPhoto(photo)
                                                }
                                            } : nil,
                                            onEdit: {
                                                editTitle = photo.title
                                                editNote = photo.note
                                                editingPhoto = photo
                                            },
                                            onDelete: { onDeletePhoto(photo.id) }
                                        )
                                    }
                                }
                            }
                        }

                        if !sentPhotos.isEmpty {
                            ScoutSection(title: L10n.ridesSectionSent, titleColor: colors.recording) {
                                VStack(alignment: .leading, spacing: ScoutSpacing.md) {
                                    ForEach(Array(sentPhotos.enumerated()), id: \.element.id) { idx, photo in
                                        if idx > 0 {
                                            Divider().overlay(colors.outline)
                                        }
                                        PhotoRowCard(
                                            photo: photo,
                                            onShare: nil,
                                            onEdit: nil,
                                            onDelete: { onDeletePhoto(photo.id) }
                                        )
                                    }
                                    if isStandalone {
                                        Divider().overlay(colors.outline)
                                        ScoutButton(label: L10n.ridesDeleteAllSent) {
                                            confirmDeleteAllSent = true
                                        }
                                    }
                                }
                            }
                        }
                    }
                    if !isStandalone && !rideAlreadySent {
                        ScoutButton(label: L10n.shareRideTitle, primary: true) {
                            if atlasName != nil {
                                sharingRide = true
                            } else {
                                onExportRide()
                            }
                        }
                    }
                }
                .padding(.horizontal, ScoutSpacing.lg)
                .padding(.bottom, ScoutSpacing.xxl)
            }
        }
        .sheet(item: $editingPhoto) { photo in
            EditPhotoMetaSheet(
                title: $editTitle,
                note: $editNote,
                onSave: {
                    onEditMeta(photo.id, editTitle, editNote)
                    editingPhoto = nil
                },
                onCancel: { editingPhoto = nil }
            )
        }
        .alert(L10n.sharePhotosTitle, isPresented: Binding(
            get: { sharingPhoto != nil },
            set: { if !$0 { sharingPhoto = nil } }
        )) {
            if let photo = sharingPhoto, let name = atlasName {
                Button(String(format: L10n.shareDirectAtlas, name)) {
                    sharingPhoto = nil
                    onSendPhotoToAtlas(photo)
                }
                Button(L10n.shareOtherApps) {
                    let chosen = photo
                    sharingPhoto = nil
                    onExportPhoto(chosen)
                }
            }
            Button(L10n.rideActionCancel, role: .cancel) { sharingPhoto = nil }
        } message: {
            if let name = atlasName {
                Text(String(format: L10n.sharePhotosHint, name))
            }
        }
        .alert(L10n.shareRideTitle, isPresented: $sharingRide) {
            if let name = atlasName {
                Button(String(format: L10n.shareDirectAtlas, name)) {
                    sharingRide = false
                    onSendRideToAtlas()
                }
                Button(L10n.shareOtherApps) {
                    sharingRide = false
                    onExportRide()
                }
            }
            Button(L10n.rideActionCancel, role: .cancel) { sharingRide = false }
        } message: {
            if let name = atlasName {
                Text(String(format: L10n.shareRideHint, name))
            }
        }
        .alert(L10n.ridesDeleteAllSentConfirmTitle, isPresented: $confirmDeleteAllSent) {
            Button(L10n.rideActionCancel, role: .cancel) {}
            Button(L10n.settingsDelete, role: .destructive) {
                onDeleteAllSentStandalonePhotos()
            }
        } message: {
            Text(L10n.ridesDeleteAllSentConfirmMessage)
        }
    }
}

private struct PhotoRowCard: View {
    var photo: RidePhoto
    var onShare: (() -> Void)?
    var onEdit: (() -> Void)?
    var onDelete: () -> Void
    @Environment(\.scoutColors) private var colors

    private var metaLine: String {
        switch (photo.lat, photo.lon, photo.bearingDeg) {
        case (let lat?, let lon?, let deg?):
            return String(format: L10n.settingsRidePhotoGpsBearing, lat, lon, BearingSampler.format(deg))
        case (let lat?, let lon?, nil):
            return String(format: L10n.settingsRidePhotoGps, lat, lon)
        case (_, _, let deg?):
            return String(format: L10n.settingsRidePhotoBearingOnly, BearingSampler.format(deg))
        default:
            return L10n.settingsRidePhotoNoGps
        }
    }

    var body: some View {
        VStack(alignment: .leading, spacing: ScoutSpacing.sm) {
            HStack(alignment: .top, spacing: ScoutSpacing.md) {
                if let img = UIImage(contentsOfFile: photo.fileURL.path) {
                    Image(uiImage: img)
                        .resizable()
                        .scaledToFill()
                        .frame(width: ScoutDimens.photoThumb, height: ScoutDimens.photoThumb)
                        .clipped()
                        .clipShape(RoundedRectangle(cornerRadius: ScoutDimens.tileCorner))
                }
                VStack(alignment: .leading, spacing: ScoutSpacing.xs) {
                    if !photo.title.isEmpty {
                        Text(photo.title)
                            .font(ScoutType.label)
                            .foregroundStyle(colors.textPrimary)
                    }
                    if !photo.note.isEmpty {
                        Text(photo.note)
                            .font(ScoutType.body)
                            .foregroundStyle(colors.textPrimary)
                    }
                    if photo.title.isEmpty && photo.note.isEmpty {
                        Text(L10n.settingsRidePhotoNoCaption)
                            .font(ScoutType.body)
                            .foregroundStyle(colors.textSecondary)
                    }
                    Text(DateFormatter.localizedString(
                        from: Date(timeIntervalSince1970: TimeInterval(photo.capturedAtMs) / 1000),
                        dateStyle: .medium,
                        timeStyle: .short
                    ))
                    .font(ScoutType.bodySmall)
                    .foregroundStyle(colors.textSecondary)
                    Text(metaLine)
                        .font(ScoutType.bodySmall)
                        .foregroundStyle(photo.lat != nil ? colors.textSecondary : colors.warning)
                }
                .frame(maxWidth: .infinity, alignment: .leading)
            }

            HStack(spacing: ScoutSpacing.lg) {
                if let onShare {
                    Button(L10n.settingsShare, action: onShare)
                        .font(ScoutType.label)
                        .foregroundStyle(colors.brand)
                }
                if let onEdit {
                    Button(L10n.settingsEdit, action: onEdit)
                        .font(ScoutType.label)
                        .foregroundStyle(colors.textPrimary)
                }
                Spacer()
                Button(L10n.settingsDelete, action: onDelete)
                    .font(ScoutType.label)
                    .foregroundStyle(colors.brand)
            }
        }
    }
}

private struct EditPhotoMetaSheet: View {
    @Binding var title: String
    @Binding var note: String
    var onSave: () -> Void
    var onCancel: () -> Void
    @Environment(\.scoutColors) private var colors

    var body: some View {
        NavigationStack {
            VStack(alignment: .leading, spacing: ScoutSpacing.md) {
                VStack(alignment: .leading, spacing: ScoutSpacing.xs) {
                    Text(L10n.ridePhotoTitleLabel)
                        .font(ScoutType.overline)
                        .foregroundStyle(colors.textSecondary)
                    TextField(L10n.ridePhotoTitleHint, text: $title)
                        .onChange(of: title) { _, v in
                            if v.count > RidePhotoStore.titleMax {
                                title = String(v.prefix(RidePhotoStore.titleMax))
                            }
                        }
                        .padding(ScoutSpacing.md)
                        .overlay(
                            RoundedRectangle(cornerRadius: 10)
                                .stroke(colors.outlineStrong, lineWidth: 1)
                        )
                }

                VStack(alignment: .leading, spacing: ScoutSpacing.xs) {
                    Text(L10n.ridePhotoNoteLabel)
                        .font(ScoutType.overline)
                        .foregroundStyle(colors.textSecondary)
                    TextField(L10n.ridePhotoNoteHint, text: $note, axis: .vertical)
                        .lineLimit(2...4)
                        .onChange(of: note) { _, v in
                            if v.count > RidePhotoStore.noteMax {
                                note = String(v.prefix(RidePhotoStore.noteMax))
                            }
                        }
                        .padding(ScoutSpacing.md)
                        .overlay(
                            RoundedRectangle(cornerRadius: 10)
                                .stroke(colors.outlineStrong, lineWidth: 1)
                        )
                }
                Spacer()
            }
            .padding()
            .background(colors.screen)
            .navigationTitle(L10n.ridePhotoEditTitle)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(L10n.rideActionCancel, action: onCancel)
                }
                ToolbarItem(placement: .confirmationAction) {
                    Button(L10n.ridePhotoSave, action: onSave)
                }
            }
        }
    }
}
