package org.cyclingcommons.scout.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.PhotoCamera
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import org.cyclingcommons.scout.R
import org.cyclingcommons.scout.cc.CcSentStore
import org.cyclingcommons.scout.cc.SentInboxRecord
import org.cyclingcommons.scout.recording.RideFile
import org.cyclingcommons.scout.recording.RideShareTarget
import org.cyclingcommons.scout.ui.components.ScoutPage
import org.cyclingcommons.scout.ui.components.ScoutSection
import org.cyclingcommons.scout.ui.theme.ScoutColors
import org.cyclingcommons.scout.ui.theme.ScoutSpacing
import java.text.DateFormat
import java.util.Date

@Composable
fun RidesScreen(
    rides: List<RideFile>,
    unsentStandalonePhotoCount: Int,
    sentStandalonePhotoCount: Int,
    sentRecords: Map<String, SentInboxRecord>,
    atlasName: String?,
    atlasReviewUrl: String?,
    onShareRide: (RideFile, RideShareTarget) -> Unit,
    onShareStandalonePhotos: (RideShareTarget) -> Unit,
    onDeleteAllSentStandalonePhotos: () -> Unit,
    onOpenLink: (String) -> Unit,
    onDeleteRide: (RideFile) -> Unit,
    onOpenRidePhotos: (RideFile) -> Unit,
    onOpenStandalonePhotos: () -> Unit,
    onBack: () -> Unit,
) {
    var sharing by remember { mutableStateOf<RideFile?>(null) }
    var sharingStandalone by remember { mutableStateOf(false) }
    var confirmDeleteAllSent by remember { mutableStateOf(false) }

    val unsentRides = rides.filter { !sentRecords.containsKey(CcSentStore.rideKey(it.file.name)) }
    val sentRides = rides.filter { sentRecords.containsKey(CcSentStore.rideKey(it.file.name)) }
    val hasToSend = unsentStandalonePhotoCount > 0 || unsentRides.isNotEmpty()
    val hasSent = sentStandalonePhotoCount > 0 || sentRides.isNotEmpty()

    ScoutPage(
        title = stringResource(R.string.settings_rides),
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
                text = stringResource(R.string.settings_rides_hint),
                style = MaterialTheme.typography.bodyMedium,
                color = ScoutColors.TextSecondary,
            )

            if (!hasToSend && !hasSent) {
                Text(
                    text = stringResource(R.string.settings_rides_empty),
                    style = MaterialTheme.typography.bodyLarge,
                    color = ScoutColors.TextSecondary,
                )
            } else {
                if (hasToSend) {
                    ScoutSection(
                        title = stringResource(R.string.rides_section_to_send),
                        titleColor = ScoutColors.Brand,
                    ) {
                        Column {
                            if (unsentStandalonePhotoCount > 0) {
                                StandalonePhotosRow(
                                    photoCount = unsentStandalonePhotoCount,
                                    onClick = onOpenStandalonePhotos,
                                    onShare = {
                                        if (atlasReviewUrl != null && atlasName != null) {
                                            sharingStandalone = true
                                        } else {
                                            onShareStandalonePhotos(RideShareTarget.FILE)
                                        }
                                    },
                                )
                                if (unsentRides.isNotEmpty()) {
                                    HorizontalDivider(color = ScoutColors.Outline)
                                }
                            }
                            unsentRides.forEachIndexed { index, ride ->
                                if (index > 0) HorizontalDivider(color = ScoutColors.Outline)
                                RideRow(
                                    ride = ride,
                                    sentRecord = null,
                                    onShare = {
                                        if (atlasReviewUrl != null && atlasName != null) {
                                            sharing = ride
                                        } else {
                                            onShareRide(ride, RideShareTarget.FILE)
                                        }
                                    },
                                    onOpenSent = { url -> onOpenLink(url) },
                                    onDelete = { onDeleteRide(ride) },
                                    onOpenPhotos = { onOpenRidePhotos(ride) },
                                )
                            }
                        }
                    }
                }

                if (hasSent) {
                    ScoutSection(
                        title = stringResource(R.string.rides_section_sent),
                        titleColor = ScoutColors.Recording,
                    ) {
                        Column {
                            if (sentStandalonePhotoCount > 0) {
                                SentStandalonePhotosRow(
                                    photoCount = sentStandalonePhotoCount,
                                    onClick = onOpenStandalonePhotos,
                                    onDeleteAll = { confirmDeleteAllSent = true },
                                )
                                if (sentRides.isNotEmpty()) {
                                    HorizontalDivider(color = ScoutColors.Outline)
                                }
                            }
                            sentRides.forEachIndexed { index, ride ->
                                if (index > 0) HorizontalDivider(color = ScoutColors.Outline)
                                RideRow(
                                    ride = ride,
                                    sentRecord = sentRecords[CcSentStore.rideKey(ride.file.name)],
                                    onShare = {
                                        if (atlasReviewUrl != null && atlasName != null) {
                                            sharing = ride
                                        } else {
                                            onShareRide(ride, RideShareTarget.FILE)
                                        }
                                    },
                                    onOpenSent = { url -> onOpenLink(url) },
                                    onDelete = { onDeleteRide(ride) },
                                    onOpenPhotos = { onOpenRidePhotos(ride) },
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    val rideToShare = sharing
    if (rideToShare != null && atlasName != null) {
        ShareRideDialog(
            atlasName = atlasName,
            onAtlas = {
                sharing = null
                onShareRide(rideToShare, RideShareTarget.ATLAS)
            },
            onFile = {
                sharing = null
                onShareRide(rideToShare, RideShareTarget.FILE)
            },
            onDismiss = { sharing = null },
        )
    }
    if (sharingStandalone && atlasName != null) {
        ShareRideDialog(
            atlasName = atlasName,
            onAtlas = {
                sharingStandalone = false
                onShareStandalonePhotos(RideShareTarget.ATLAS)
            },
            onFile = {
                sharingStandalone = false
                onShareStandalonePhotos(RideShareTarget.FILE)
            },
            onDismiss = { sharingStandalone = false },
        )
    }
    if (confirmDeleteAllSent) {
        AlertDialog(
            onDismissRequest = { confirmDeleteAllSent = false },
            title = {
                Text(
                    text = stringResource(R.string.rides_delete_all_sent_confirm_title),
                    color = ScoutColors.TextPrimary,
                )
            },
            text = {
                Text(
                    text = stringResource(R.string.rides_delete_all_sent_confirm_message),
                    color = ScoutColors.TextSecondary,
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmDeleteAllSent = false
                        onDeleteAllSentStandalonePhotos()
                    },
                ) {
                    Text(
                        text = stringResource(R.string.settings_delete),
                        color = ScoutColors.Brand,
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmDeleteAllSent = false }) {
                    Text(
                        text = stringResource(R.string.ride_action_cancel),
                        color = ScoutColors.TextPrimary,
                    )
                }
            },
            containerColor = ScoutColors.Surface,
            titleContentColor = ScoutColors.TextPrimary,
            textContentColor = ScoutColors.TextSecondary,
        )
    }
}

@Composable
private fun RideRow(
    ride: RideFile,
    sentRecord: SentInboxRecord?,
    onShare: () -> Unit,
    onOpenSent: (String) -> Unit,
    onDelete: () -> Unit,
    onOpenPhotos: () -> Unit,
) {
    val meta = stringResource(
        R.string.settings_ride_meta,
        DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT)
            .format(Date(ride.modifiedMs)),
        formatRideSize(ride.sizeBytes),
    )
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = ScoutSpacing.sm),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(
            modifier = Modifier
                .weight(1f)
                .then(
                    if (ride.photoCount > 0) {
                        Modifier.clickable(onClick = onOpenPhotos)
                    } else {
                        Modifier
                    },
                ),
        ) {
            Text(
                text = ride.name,
                style = MaterialTheme.typography.bodyLarge,
                color = ScoutColors.TextPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = meta,
                style = MaterialTheme.typography.bodySmall,
                color = ScoutColors.TextSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (ride.photoCount > 0) {
                Text(
                    text = pluralStringResource(
                        R.plurals.settings_ride_photo_count,
                        ride.photoCount,
                        ride.photoCount,
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = ScoutColors.Brand,
                    maxLines = 1,
                )
            }
            if (sentRecord != null && sentRecord.webUrl.isNotBlank()) {
                Text(
                    text = stringResource(R.string.cc_sent_badge),
                    style = MaterialTheme.typography.bodySmall,
                    color = ScoutColors.Recording,
                    maxLines = 1,
                    modifier = Modifier.clickable { onOpenSent(sentRecord.webUrl) },
                )
            }
        }
        IconButton(onClick = onShare) {
            Icon(
                imageVector = Icons.Filled.Share,
                contentDescription = stringResource(R.string.settings_share),
                tint = ScoutColors.TextSecondary,
            )
        }
        IconButton(onClick = onDelete) {
            Icon(
                imageVector = Icons.Filled.Delete,
                contentDescription = stringResource(R.string.settings_delete),
                tint = ScoutColors.Brand,
            )
        }
    }
}

@Composable
private fun StandalonePhotosRow(
    photoCount: Int,
    onClick: () -> Unit,
    onShare: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = ScoutSpacing.sm),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(ScoutSpacing.md),
    ) {
        Row(
            modifier = Modifier
                .weight(1f)
                .clickable(onClick = onClick),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(ScoutSpacing.md),
        ) {
            Icon(
                imageVector = Icons.Filled.PhotoCamera,
                contentDescription = null,
                tint = ScoutColors.Brand,
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = stringResource(R.string.settings_standalone_photos_title),
                    style = MaterialTheme.typography.bodyLarge,
                    color = ScoutColors.TextPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = stringResource(R.string.settings_standalone_photos_subtitle),
                    style = MaterialTheme.typography.bodySmall,
                    color = ScoutColors.TextSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = pluralStringResource(
                        R.plurals.settings_ride_photo_count,
                        photoCount,
                        photoCount,
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = ScoutColors.Brand,
                    maxLines = 1,
                )
            }
        }
        IconButton(onClick = onShare) {
            Icon(
                imageVector = Icons.Filled.Share,
                contentDescription = stringResource(R.string.settings_share),
                tint = ScoutColors.Brand,
            )
        }
    }
}

@Composable
private fun SentStandalonePhotosRow(
    photoCount: Int,
    onClick: () -> Unit,
    onDeleteAll: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = ScoutSpacing.sm),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(ScoutSpacing.md),
    ) {
        Row(
            modifier = Modifier
                .weight(1f)
                .clickable(onClick = onClick),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(ScoutSpacing.md),
        ) {
            Icon(
                imageVector = Icons.Filled.CheckCircle,
                contentDescription = null,
                tint = ScoutColors.Recording,
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = stringResource(R.string.rides_sent_photos_title),
                    style = MaterialTheme.typography.bodyLarge,
                    color = ScoutColors.TextPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = stringResource(R.string.rides_sent_photos_subtitle),
                    style = MaterialTheme.typography.bodySmall,
                    color = ScoutColors.TextSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = pluralStringResource(
                        R.plurals.settings_ride_photo_count,
                        photoCount,
                        photoCount,
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = ScoutColors.Recording,
                    maxLines = 1,
                )
            }
        }
        IconButton(onClick = onDeleteAll) {
            Icon(
                imageVector = Icons.Filled.Delete,
                contentDescription = stringResource(R.string.rides_delete_all_sent),
                tint = ScoutColors.Brand,
            )
        }
    }
}

private fun formatRideSize(bytes: Long): String = "%.1f KB".format(bytes / 1024.0)
