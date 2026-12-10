// SPDX-License-Identifier: MIT
import SwiftUI

struct SendToCcScreen: View {
    var send: SendSessionState
    var account: CcAccountState
    var authBusy: Bool
    var atlasName: String
    var onBack: () -> Void
    var onSignIn: () -> Void
    var onSetEnd: (String) -> Void
    var onSend: () -> Void
    var onExportManual: () -> Void
    var onOpenLink: (String) -> Void

    @Environment(\.scoutColors) private var colors

    private var showingAuthError: Bool {
        if case .authRequired = send.result?.error { return true }
        return false
    }

    var body: some View {
        ScoutPage(
            title: String(format: L10n.sendTitle, atlasName),
            titleColor: colors.brand,
            onBack: onBack
        ) {
            ScrollView {
                VStack(alignment: .leading, spacing: ScoutSpacing.lg) {
                    accountSection
                    summarySection
                    if !send.extracted.openStretches.isEmpty {
                        openStretchesSection
                    }
                    if send.sending, let progress = send.progress {
                        progressSection(progress)
                    }
                    if let result = send.result {
                        resultSection(result)
                    }
                    actionsSection
                }
                .padding(.horizontal, ScoutSpacing.lg)
                .padding(.bottom, ScoutSpacing.xxl)
            }
        }
    }

    private var accountSection: some View {
        ScoutSection(title: L10n.settingsAccount, titleColor: colors.brand) {
            if account.signedIn {
                let status = account.displayName.map {
                    String(format: L10n.settingsAccountSignedIn, $0)
                } ?? L10n.settingsAccountSignedInUnknown
                Text(status)
                    .font(ScoutType.body)
                    .foregroundStyle(colors.textPrimary)
            } else {
                Text(L10n.settingsAccountSignedOut)
                    .font(ScoutType.body)
                    .foregroundStyle(colors.textSecondary)
                if !showingAuthError {
                    ScoutButton(
                        label: authBusy
                            ? L10n.settingsAccountSigningIn
                            : String(format: L10n.settingsAccountSignIn, atlasName),
                        primary: true,
                        enabled: !authBusy,
                        action: onSignIn
                    )
                }
            }
        }
    }

    private var summarySection: some View {
        ScoutCard {
            VStack(alignment: .leading, spacing: ScoutSpacing.sm) {
                Text(send.title)
                    .font(ScoutType.display)
                    .foregroundStyle(colors.textPrimary)
                if send.loading {
                    ProgressView()
                        .tint(colors.brand)
                } else {
                    Text(L10n.sendSummaryCounts(
                        tags: send.tagCount,
                        stretches: send.stretchCount,
                        photos: send.photoCount
                    ))
                    .font(ScoutType.body)
                    .foregroundStyle(colors.textPrimary)
                }
                Text(L10n.sendPrivacyNote)
                    .font(ScoutType.bodySmall)
                    .foregroundStyle(colors.textSecondary)
                if let existing = send.existingSent {
                    HStack {
                        Text(L10n.sendAlreadySentNote)
                            .font(ScoutType.bodySmall)
                            .foregroundStyle(colors.recording)
                        Spacer()
                        Button(L10n.sendActionOpenInbox) {
                            onOpenLink(existing.webUrl)
                        }
                        .font(ScoutType.bodySmall)
                        .foregroundStyle(colors.brand)
                    }
                }
                if !send.extracted.photosMissingLocation.isEmpty {
                    Text(String(format: L10n.sendMissingGpsWarning, send.extracted.photosMissingLocation.count))
                        .font(ScoutType.bodySmall)
                        .foregroundStyle(colors.warning)
                }
            }
        }
    }

    private var openStretchesSection: some View {
        ScoutSection(
            title: L10n.sendOpenStretchesHeading,
            subtitle: L10n.sendOpenStretchesHint,
            titleColor: colors.warning
        ) {
            ForEach(send.extracted.openStretches) { stretch in
                HStack(spacing: ScoutSpacing.md) {
                    VStack(alignment: .leading, spacing: 2) {
                        let surfaceName = RideDraftExtractor.surfaceLabelFor(stretch.detail)
                        if let endIdx = stretch.chosenEndIndex, endIdx >= 1, endIdx < stretch.candidateLine.count {
                            let km = RideDraftExtractor.polylineDistanceMeters(Array(stretch.candidateLine[0...endIdx])) / 1000.0
                            Text(String(format: L10n.sendOpenStretchResolved, surfaceName, km))
                                .font(ScoutType.body)
                                .foregroundStyle(colors.recording)
                        } else {
                            Text(String(format: L10n.sendOpenStretchUnresolved, surfaceName))
                                .font(ScoutType.body)
                                .foregroundStyle(colors.warning)
                        }
                    }
                    Spacer()
                    Button(stretch.isResolved ? L10n.sendActionChangeEnd : L10n.sendActionSetEnd) {
                        onSetEnd(stretch.localId)
                    }
                    .font(ScoutType.label)
                    .foregroundStyle(colors.brand)
                }
            }
        }
    }

    private func progressSection(_ progress: CcBatchProgress) -> some View {
        ScoutCard {
            VStack(alignment: .leading, spacing: ScoutSpacing.sm) {
                Text(progress.phase)
                    .font(ScoutType.body)
                    .foregroundStyle(colors.textPrimary)
                ProgressView(
                    value: Double(progress.completed),
                    total: Double(max(progress.total, 1))
                )
                .tint(colors.brand)
            }
        }
    }

    @ViewBuilder
    private func resultSection(_ result: CcBatchResult) -> some View {
        if let err = result.error {
            ScoutCard {
                VStack(alignment: .leading, spacing: ScoutSpacing.md) {
                    switch err {
                    case .authRequired(let message):
                        Text(message)
                            .font(ScoutType.body)
                            .foregroundStyle(colors.warning)
                        ScoutButton(
                            label: authBusy ? L10n.settingsAccountSigningIn : L10n.sendActionSignInAgain,
                            primary: true,
                            enabled: !authBusy,
                            action: onSignIn
                        )

                    case .actionRequired(let errorCode, let message, let actionUrl):
                        if errorCode == "photo_consent_required" {
                            Text(L10n.sendPhotoConsentHeading)
                                .font(ScoutType.display)
                                .foregroundStyle(colors.warning)
                            Text(String(format: L10n.sendPhotoConsentHint, atlasName))
                                .font(ScoutType.body)
                                .foregroundStyle(colors.textPrimary)
                        } else {
                            Text(L10n.sendTermsHeading)
                                .font(ScoutType.display)
                                .foregroundStyle(colors.warning)
                            Text(message)
                                .font(ScoutType.body)
                                .foregroundStyle(colors.textPrimary)
                        }
                        if let actionUrl {
                            ScoutButton(label: L10n.sendActionOpenConsent, primary: true) {
                                onOpenLink(actionUrl)
                            }
                        }
                        ScoutButton(label: L10n.sendActionRetry, action: onSend)

                    case .failed(_, _, let message, let retryable):
                        Text(message)
                            .font(ScoutType.body)
                            .foregroundStyle(colors.warning)
                        if retryable {
                            ScoutButton(label: L10n.sendActionRetry, primary: true, action: onSend)
                        }
                    }
                }
            }
        } else {
            ScoutCard {
                VStack(alignment: .leading, spacing: ScoutSpacing.md) {
                    Text(String(format: L10n.sendDoneSummary, result.draftsSent, result.photosSent))
                        .font(ScoutType.body)
                        .foregroundStyle(colors.recording)
                    if let url = result.firstWebUrl {
                        ScoutButton(label: L10n.sendActionOpenInbox, primary: true) {
                            onOpenLink(url)
                        }
                    }
                }
            }
        }
    }

    private var actionsSection: some View {
        VStack(spacing: ScoutSpacing.sm) {
            let canSend = account.signedIn && !send.loading && !send.sending && send.readyDraftsCount > 0
            ScoutButton(
                label: send.sending ? L10n.sendActionSending : L10n.sendActionSend,
                primary: true,
                enabled: canSend,
                action: onSend
            )
            ScoutButton(
                label: L10n.sendActionExport,
                enabled: !send.sending,
                action: onExportManual
            )
        }
    }
}
