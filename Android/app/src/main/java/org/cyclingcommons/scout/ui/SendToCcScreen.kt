package org.cyclingcommons.scout.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import org.cyclingcommons.scout.R
import org.cyclingcommons.scout.SendSessionState
import org.cyclingcommons.scout.cc.CcAccountState
import org.cyclingcommons.scout.cc.CcUploadOutcome
import org.cyclingcommons.scout.cc.OpenSurfaceStretch
import org.cyclingcommons.scout.cc.RideDraftExtractor
import org.cyclingcommons.scout.cc.ScoutDraftItem
import org.cyclingcommons.scout.ui.components.ScoutButton
import org.cyclingcommons.scout.ui.components.ScoutPage
import org.cyclingcommons.scout.ui.components.ScoutSection
import org.cyclingcommons.scout.ui.theme.ScoutColors
import org.cyclingcommons.scout.ui.theme.ScoutDimens
import org.cyclingcommons.scout.ui.theme.ScoutSpacing

@Composable
fun SendToCcScreen(
    atlasName: String,
    account: CcAccountState,
    isRecording: Boolean,
    session: SendSessionState,
    onSignIn: () -> Unit,
    onOpenSurfaceEndPicker: (OpenSurfaceStretch) -> Unit,
    onSend: () -> Unit,
    onOpenLink: (String) -> Unit,
    onExportManual: () -> Unit,
    onBack: () -> Unit,
) {
    ScoutPage(
        title = stringResource(R.string.cc_send_title, atlasName),
        onBack = onBack,
        titleColor = ScoutColors.Brand,
    ) {
        Column(
            modifier = Modifier
                .verticalScroll(rememberScrollState())
                .padding(
                    start = ScoutSpacing.lg,
                    end = ScoutSpacing.lg,
                    bottom = ScoutSpacing.xxl,
                ),
            verticalArrangement = Arrangement.spacedBy(ScoutSpacing.lg),
        ) {
            Text(
                text = session.sourceLabel,
                style = MaterialTheme.typography.bodyMedium,
                color = ScoutColors.TextSecondary,
            )

            // Account card
            val showingAuthError = session.result?.error is CcUploadOutcome.AuthRequired
            ScoutSection(
                title = stringResource(R.string.cc_account_title),
                titleColor = ScoutColors.Brand,
            ) {
                if (account.signedIn) {
                    val label = account.displayName?.let {
                        stringResource(R.string.cc_signed_in_as, it)
                    } ?: stringResource(R.string.cc_signed_in_generic, atlasName)
                    Text(
                        text = label,
                        style = MaterialTheme.typography.bodyLarge,
                        color = ScoutColors.TextPrimary,
                    )
                } else {
                    Text(
                        text = stringResource(
                            if (showingAuthError) R.string.cc_not_signed_in else R.string.cc_sign_in_prompt,
                            atlasName,
                        ),
                        style = MaterialTheme.typography.bodyMedium,
                        color = ScoutColors.TextSecondary,
                    )
                    if (!showingAuthError) {
                        ScoutButton(
                            label = stringResource(R.string.cc_sign_in_action, atlasName),
                            onClick = onSignIn,
                            primary = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }

            if (session.loading) {
                LinearProgressIndicator(
                    modifier = Modifier.fillMaxWidth(),
                    color = ScoutColors.Brand,
                )
                Text(
                    text = stringResource(R.string.cc_preparing),
                    style = MaterialTheme.typography.bodyMedium,
                    color = ScoutColors.TextSecondary,
                )
            } else if (session.loadError != null) {
                Text(
                    text = session.loadError,
                    style = MaterialTheme.typography.bodyLarge,
                    color = ScoutColors.Warning,
                )
            } else {
                val extracted = session.extracted
                if (extracted != null) {
                    val draftsToSend = extracted.allDraftsToSend()
                    val tagCount = draftsToSend.count { it !is ScoutDraftItem.PhotoOnly }
                    val photoCount = draftsToSend.sumOf { it.photos.size }

                    // Send list summary
                    ScoutSection(
                        title = stringResource(R.string.cc_send_summary_title),
                        titleColor = ScoutColors.Brand,
                    ) {
                        val headline = when {
                            tagCount > 0 && photoCount > 0 -> stringResource(
                                R.string.cc_send_summary_tags_and_photos,
                                pluralStringResource(R.plurals.cc_tag_count, tagCount, tagCount),
                                pluralStringResource(R.plurals.cc_photo_count, photoCount, photoCount),
                            )
                            tagCount > 0 -> stringResource(
                                R.string.cc_send_summary_only,
                                pluralStringResource(R.plurals.cc_tag_count, tagCount, tagCount),
                            )
                            photoCount > 0 -> stringResource(
                                R.string.cc_send_summary_only,
                                pluralStringResource(R.plurals.cc_photo_count, photoCount, photoCount),
                            )
                            else -> stringResource(R.string.cc_send_summary_empty)
                        }
                        Text(
                            text = headline,
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = ScoutColors.TextPrimary,
                        )
                        Text(
                            text = stringResource(R.string.cc_send_privacy_note),
                            style = MaterialTheme.typography.bodySmall,
                            color = ScoutColors.TextSecondary,
                        )

                        if (draftsToSend.isNotEmpty()) {
                            HorizontalDivider(color = ScoutColors.Outline)
                            Column(verticalArrangement = Arrangement.spacedBy(ScoutSpacing.xs)) {
                                draftsToSend.forEach { item ->
                                    DraftPreviewRow(item)
                                }
                            }
                        }
                    }

                    // Open surface stretches needing "Set the end"
                    if (extracted.openStretches.isNotEmpty()) {
                        ScoutSection(
                            title = stringResource(R.string.cc_open_stretch_title),
                            subtitle = stringResource(R.string.cc_open_stretch_hint),
                            titleColor = ScoutColors.Brand,
                        ) {
                            extracted.openStretches.forEach { stretch ->
                                OpenStretchRow(
                                    stretch = stretch,
                                    onPickEnd = { onOpenSurfaceEndPicker(stretch) },
                                )
                            }
                        }
                    }

                    // Photos skipped due to missing GPS
                    if (extracted.photosMissingLocation.isNotEmpty()) {
                        val count = extracted.photosMissingLocation.size
                        Text(
                            text = pluralStringResource(R.plurals.cc_photos_missing_gps, count, count),
                            style = MaterialTheme.typography.bodySmall,
                            color = ScoutColors.Warning,
                        )
                    }

                    // Progress / result / error
                    val progress = session.progress
                    val result = session.result
                    if (session.sending && progress != null) {
                        Column(verticalArrangement = Arrangement.spacedBy(ScoutSpacing.sm)) {
                            val fraction = if (progress.total > 0) {
                                progress.completed.toFloat() / progress.total.toFloat()
                            } else {
                                0f
                            }
                            LinearProgressIndicator(
                                progress = { fraction },
                                modifier = Modifier.fillMaxWidth(),
                                color = ScoutColors.Brand,
                            )
                            Text(
                                text = progress.phase,
                                style = MaterialTheme.typography.bodyMedium,
                                color = ScoutColors.TextSecondary,
                            )
                        }
                    } else if (result != null && result.error == null) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(ScoutColors.Surface, RoundedCornerShape(ScoutDimens.cardCorner))
                                .padding(ScoutSpacing.md),
                            verticalArrangement = Arrangement.spacedBy(ScoutSpacing.sm),
                        ) {
                            Text(
                                text = stringResource(
                                    R.string.cc_send_success,
                                    pluralStringResource(R.plurals.cc_draft_count, result.draftsSent, result.draftsSent),
                                ),
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = ScoutColors.TextPrimary,
                            )
                            Text(
                                text = stringResource(R.string.cc_send_success_hint),
                                style = MaterialTheme.typography.bodySmall,
                                color = ScoutColors.TextSecondary,
                            )
                            result.firstWebUrl?.let { url ->
                                ScoutButton(
                                    label = stringResource(R.string.cc_open_inbox),
                                    onClick = { onOpenLink(url) },
                                    primary = true,
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            }
                        }
                    } else {
                        result?.error?.let { err ->
                            ErrorBanner(
                                atlasName = atlasName,
                                error = err,
                                onSignIn = onSignIn,
                                onOpenLink = onOpenLink,
                            )
                        }

                        if (isRecording) {
                            Text(
                                text = stringResource(R.string.cc_stop_recording_before_send),
                                style = MaterialTheme.typography.bodySmall,
                                color = ScoutColors.Warning,
                            )
                        }

                        val canSend = account.signedIn && !isRecording && draftsToSend.isNotEmpty()
                        if (canSend) {
                            ScoutButton(
                                label = stringResource(R.string.cc_send_action),
                                onClick = onSend,
                                primary = true,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    }
                }
            }

            if (session.allowManualExport) {
                HorizontalDivider(color = ScoutColors.Outline)
                ScoutButton(
                    label = stringResource(R.string.cc_export_manual_fallback),
                    onClick = onExportManual,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}

@Composable
private fun DraftPreviewRow(item: ScoutDraftItem) {
    val label = when (item) {
        is ScoutDraftItem.PointTag -> {
            val base = item.tag.replaceFirstChar { it.uppercase() }
            if (!item.note.isNullOrBlank()) "$base · ${item.note}" else base
        }
        is ScoutDraftItem.SurfaceStretch -> {
            val name = RideDraftExtractor.surfaceLabelFor(item.detail)
            val km = RideDraftExtractor.polylineDistanceMeters(item.line) / 1000.0
            val dist = if (km >= 1.0) "%.2f km".format(km) else "${(km * 1000).toInt()} m"
            "Surface: $name ($dist)"
        }
        is ScoutDraftItem.PhotoOnly -> {
            item.title?.ifBlank { null }
                ?: item.description?.ifBlank { null }
                ?: stringResource(R.string.cc_photo_only_item)
        }
    }
    val photoSuffix = if (item.photos.isNotEmpty()) {
        " · ${pluralStringResource(R.plurals.cc_photo_count, item.photos.size, item.photos.size)}"
    } else {
        ""
    }
    Text(
        text = "• $label$photoSuffix",
        style = MaterialTheme.typography.bodySmall,
        color = ScoutColors.TextPrimary,
    )
}

@Composable
private fun OpenStretchRow(
    stretch: OpenSurfaceStretch,
    onPickEnd: () -> Unit,
) {
    val name = RideDraftExtractor.surfaceLabelFor(stretch.detail)
    val statusText = if (stretch.isResolved) {
        val chosenLine = stretch.candidateLine.subList(0, stretch.chosenEndIndex!! + 1)
        val distM = RideDraftExtractor.polylineDistanceMeters(chosenLine)
        val distStr = if (distM >= 1000.0) "%.2f km".format(distM / 1000.0) else "${distM.toInt()} m"
        stringResource(R.string.cc_open_stretch_resolved, distStr)
    } else {
        stringResource(R.string.cc_open_stretch_unresolved)
    }
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(ScoutSpacing.md),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = name,
                style = MaterialTheme.typography.bodyLarge,
                color = ScoutColors.TextPrimary,
            )
            Text(
                text = statusText,
                style = MaterialTheme.typography.bodySmall,
                color = if (stretch.isResolved) ScoutColors.Brand else ScoutColors.Warning,
            )
        }
        ScoutButton(
            label = stringResource(
                if (stretch.isResolved) R.string.cc_change_end else R.string.cc_set_end,
            ),
            onClick = onPickEnd,
            primary = !stretch.isResolved,
        )
    }
}

@Composable
private fun ErrorBanner(
    atlasName: String,
    error: CcUploadOutcome<Nothing>,
    onSignIn: () -> Unit,
    onOpenLink: (String) -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(ScoutColors.Surface, RoundedCornerShape(ScoutDimens.cardCorner))
            .padding(ScoutSpacing.md),
        verticalArrangement = Arrangement.spacedBy(ScoutSpacing.sm),
    ) {
        when (error) {
            is CcUploadOutcome.AuthRequired -> {
                Text(
                    text = error.message,
                    style = MaterialTheme.typography.bodyMedium,
                    color = ScoutColors.Warning,
                )
                ScoutButton(
                    label = stringResource(R.string.cc_sign_in_action, atlasName),
                    onClick = onSignIn,
                    primary = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            is CcUploadOutcome.ActionRequired -> {
                val isPhotoConsent = error.errorCode == "photo_consent_required"
                if (isPhotoConsent) {
                    Text(
                        text = stringResource(R.string.cc_photo_consent_title),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = ScoutColors.TextPrimary,
                    )
                }
                Text(
                    text = error.message,
                    style = MaterialTheme.typography.bodyMedium,
                    color = ScoutColors.Warning,
                )
                if (isPhotoConsent) {
                    Text(
                        text = stringResource(R.string.cc_photo_consent_guidance, atlasName),
                        style = MaterialTheme.typography.bodySmall,
                        color = ScoutColors.TextSecondary,
                    )
                }
                error.actionUrl?.let { url ->
                    ScoutButton(
                        label = if (isPhotoConsent) {
                            stringResource(R.string.cc_photo_consent_action, atlasName)
                        } else {
                            stringResource(R.string.cc_open_website_action)
                        },
                        onClick = { onOpenLink(url) },
                        primary = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
            is CcUploadOutcome.Failed -> {
                Text(
                    text = error.message,
                    style = MaterialTheme.typography.bodyMedium,
                    color = ScoutColors.Warning,
                )
            }
            is CcUploadOutcome.Success -> Unit
        }
    }
}
