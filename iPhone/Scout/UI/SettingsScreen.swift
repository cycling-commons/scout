// SPDX-License-Identifier: MIT
import SwiftUI

struct SettingsScreen: View {
    @ObservedObject var model: RideViewModel
    var onOpenLink: (String) -> Void
    @Environment(\.scoutColors) private var colors

    private var legalLinks: [HelpLink] {
        let fromAsset = HelpContent.loadLegalSections().first?.links ?? []
        if !fromAsset.isEmpty { return fromAsset }
        return [
            HelpLink(label: L10n.introLegalPrivacy, url: L10n.introLegalPrivacyUrl),
            HelpLink(label: L10n.introLegalTerms, url: L10n.introLegalTermsUrl),
        ]
    }

    var body: some View {
        let ui = model.ui
        ScoutPage(title: L10n.settingsTitle, titleColor: colors.brand, onBack: model.closeSettings) {
            ScrollView {
                VStack(alignment: .leading, spacing: ScoutSpacing.xl) {
                    if let atlasName = ui.atlasName {
                        ScoutSection(
                            title: L10n.settingsAccount,
                            subtitle: L10n.settingsAccountHint,
                            titleColor: colors.brand
                        ) {
                            if ui.ccAccount.signedIn {
                                let status = ui.ccAccount.displayName.map {
                                    String(format: L10n.settingsAccountSignedIn, $0)
                                } ?? L10n.settingsAccountSignedInUnknown
                                Text(status)
                                    .font(ScoutType.body)
                                    .foregroundStyle(colors.textPrimary)
                                ScoutButton(
                                    label: L10n.settingsAccountSignOut,
                                    enabled: !ui.ccAuthBusy,
                                    action: model.signOutCc
                                )
                            } else {
                                Text(L10n.settingsAccountSignedOut)
                                    .font(ScoutType.body)
                                    .foregroundStyle(colors.textSecondary)
                                ScoutButton(
                                    label: ui.ccAuthBusy
                                        ? L10n.settingsAccountSigningIn
                                        : String(format: L10n.settingsAccountSignIn, atlasName),
                                    primary: true,
                                    enabled: !ui.ccAuthBusy,
                                    action: model.signInCc
                                )
                            }
                        }
                    }

                    ScoutSection(title: L10n.settingsDisplay, titleColor: colors.brand) {
                        Text(L10n.settingsAppearance)
                            .font(ScoutType.body)
                            .foregroundStyle(colors.textPrimary)
                        HStack(spacing: ScoutSpacing.sm) {
                            ForEach(ThemeMode.allCases) { mode in
                                ChoiceChip(
                                    label: L10n.themeLabel(mode),
                                    selected: mode == ui.themeMode
                                ) { model.setThemeMode(mode) }
                            }
                        }
                        Text(L10n.settingsAppearanceHint)
                            .font(ScoutType.body)
                            .foregroundStyle(colors.textSecondary)
                        Divider().overlay(colors.outline)
                        Text(L10n.settingsUnits)
                            .font(ScoutType.body)
                            .foregroundStyle(colors.textPrimary)
                        HStack(spacing: ScoutSpacing.sm) {
                            ChoiceChip(label: L10n.settingsUnitsMetric, selected: !ui.imperial) {
                                model.setImperial(false)
                            }
                            ChoiceChip(label: L10n.settingsUnitsImperial, selected: ui.imperial) {
                                model.setImperial(true)
                            }
                        }
                        Divider().overlay(colors.outline)
                        ScoutToggleRow(
                            label: L10n.settingsKeepScreenOn,
                            hint: L10n.settingsKeepScreenOnHint,
                            checked: Binding(
                                get: { ui.keepScreenOn },
                                set: model.setKeepScreenOn
                            )
                        )
                        Divider().overlay(colors.outline)
                        ScoutToggleRow(
                            label: L10n.settingsSavePhotosToGallery,
                            hint: L10n.settingsSavePhotosToGalleryHint,
                            checked: Binding(
                                get: { ui.savePhotosToGallery },
                                set: model.setSavePhotosToGallery
                            )
                        )
                    }

                    ScoutSection(
                        title: L10n.settingsRadar,
                        subtitle: L10n.settingsRadarHint,
                        titleColor: colors.brand
                    ) {
                        Text(
                            String(
                                format: L10n.settingsRadarPreferred,
                                ui.radar.savedName ?? ui.radar.savedAddress ?? L10n.radarNone,
                                ui.radar.transport.label
                            )
                        )
                        .font(ScoutType.body)
                        .foregroundStyle(colors.textPrimary)
                        ScoutButton(label: L10n.settingsRadarPair, action: model.openPairRadar)
                    }

                    ScoutSection(title: L10n.settingsAbout, titleColor: colors.brand) {
                        ScoutButton(label: L10n.settingsHelp) { model.openHelp() }
                        ScoutButton(label: L10n.settingsShowIntro, action: model.replayIntro)
                        if !legalLinks.isEmpty {
                            Divider().overlay(colors.outline)
                            ForEach(legalLinks, id: \.url) { link in
                                Button(link.label) { onOpenLink(link.url) }
                                    .font(ScoutType.body)
                                    .foregroundStyle(colors.brand)
                                    .underline()
                            }
                        }
                    }

                    Text(String(format: L10n.settingsVersion, Bundle.main.infoDictionary?["CFBundleShortVersionString"] as? String ?? "?"))
                        .font(ScoutType.bodySmall)
                        .foregroundStyle(colors.textSecondary)
                        .padding(.leading, ScoutSpacing.xs)
                }
                .padding(.horizontal, ScoutSpacing.lg)
                .padding(.bottom, ScoutSpacing.xxl)
            }
        }
    }
}
