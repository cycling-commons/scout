package org.cyclingcommons.scout.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import coil.compose.AsyncImage
import org.cyclingcommons.scout.R
import org.cyclingcommons.scout.cc.CcSentStore
import org.cyclingcommons.scout.cc.SentInboxRecord
import org.cyclingcommons.scout.recording.RidePhoto
import org.cyclingcommons.scout.recording.RidePhotoStore
import org.cyclingcommons.scout.recording.RideShareTarget
import org.cyclingcommons.scout.sensors.BearingSampler
import org.cyclingcommons.scout.ui.components.ScoutButton
import org.cyclingcommons.scout.ui.components.ScoutPage
import org.cyclingcommons.scout.ui.components.ScoutSection
import org.cyclingcommons.scout.ui.theme.ScoutColors
import org.cyclingcommons.scout.ui.theme.ScoutDimens
import org.cyclingcommons.scout.ui.theme.ScoutSpacing
import java.text.DateFormat
import java.util.Date

@Composable
fun RidePhotosScreen(
    rideName: String,
    rideFileName: String?,
    isStandalone: Boolean,
    photos: List<RidePhoto>,
    sentRecords: Map<String, SentInboxRecord>,
    atlasName: String?,
    atlasReviewUrl: String?,
    onSharePhoto: (RidePhoto, RideShareTarget) -> Unit,
    onShareRide: (RideShareTarget) -> Unit,
    onDeleteAllSentStandalonePhotos: () -> Unit,
    onOpenLink: (String) -> Unit,
    onEditPhoto: (photoId: String, title: String, note: String) -> Unit,
    onDeletePhoto: (photoId: String) -> Unit,
    onBack: () -> Unit,
) {
    var editing by remember { mutableStateOf<RidePhoto?>(null) }
    var sharing by remember { mutableStateOf<RidePhoto?>(null) }
    var sharingRide by remember { mutableStateOf(false) }
    var confirmDeleteAllSent by remember { mutableStateOf(false) }

    fun sentRecordFor(photo: RidePhoto): SentInboxRecord? {
        if (isStandalone) return sentRecords[CcSentStore.photoKey(photo.id)]
        if (rideFileName != null) {
            return sentRecords[CcSentStore.ridePhotoKey(rideFileName, photo.id)]
                ?: sentRecords[CcSentStore.rideKey(rideFileName)]
        }
        return sentRecords[CcSentStore.photoKey(photo.id)]
    }

    val unsentPhotos = photos.filter { sentRecordFor(it) == null }
    val sentPhotos = photos.filter { sentRecordFor(it) != null }

    val pageTitle = stringResource(
        if (isStandalone) {
            R.string.settings_standalone_photos_title
        } else {
            R.string.settings_ride_photos_title
        },
    )
    ScoutPage(
        title = pageTitle,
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
            val subtitle = if (isStandalone) {
                stringResource(R.string.settings_standalone_photos_subtitle)
            } else {
                rideName
            }
            if (subtitle.isNotBlank()) {
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodyMedium,
                    color = ScoutColors.TextSecondary,
                )
            }
            if (photos.isEmpty()) {
                Text(
                    text = stringResource(R.string.settings_ride_photos_empty),
                    style = MaterialTheme.typography.bodyLarge,
                    color = ScoutColors.TextSecondary,
                )
            } else {
                if (unsentPhotos.isNotEmpty()) {
                    ScoutSection(
                        title = stringResource(R.string.rides_section_to_send),
                        titleColor = ScoutColors.Brand,
                    ) {
                        Column(verticalArrangement = Arrangement.spacedBy(ScoutSpacing.md)) {
                            unsentPhotos.forEachIndexed { idx, photo ->
                                if (idx > 0) HorizontalDivider(color = ScoutColors.Outline)
                                PhotoRow(
                                    photo = photo,
                                    sentRecord = null,
                                    onShare = if (isStandalone) {
                                        {
                                            if (atlasReviewUrl != null && atlasName != null) {
                                                sharing = photo
                                            } else {
                                                onSharePhoto(photo, RideShareTarget.FILE)
                                            }
                                        }
                                    } else {
                                        null
                                    },
                                    onOpenSent = onOpenLink,
                                    onEdit = { editing = photo },
                                    onDelete = { onDeletePhoto(photo.id) },
                                )
                            }
                        }
                    }
                }

                if (sentPhotos.isNotEmpty()) {
                    ScoutSection(
                        title = stringResource(R.string.rides_section_sent),
                        titleColor = ScoutColors.Recording,
                    ) {
                        Column(verticalArrangement = Arrangement.spacedBy(ScoutSpacing.md)) {
                            sentPhotos.forEachIndexed { idx, photo ->
                                if (idx > 0) HorizontalDivider(color = ScoutColors.Outline)
                                PhotoRow(
                                    photo = photo,
                                    sentRecord = sentRecordFor(photo),
                                    onShare = null,
                                    onOpenSent = onOpenLink,
                                    onEdit = null,
                                    onDelete = { onDeletePhoto(photo.id) },
                                )
                            }
                            if (isStandalone) {
                                HorizontalDivider(color = ScoutColors.Outline)
                                ScoutButton(
                                    label = stringResource(R.string.rides_delete_all_sent),
                                    onClick = { confirmDeleteAllSent = true },
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            }
                        }
                    }
                }
            }
            val rideAlreadySent = !isStandalone && rideFileName != null &&
                sentRecords.containsKey(CcSentStore.rideKey(rideFileName))
            if (!isStandalone && !rideAlreadySent) {
                ScoutButton(
                    label = stringResource(R.string.share_ride_title),
                    onClick = {
                        if (atlasReviewUrl != null && atlasName != null) {
                            sharingRide = true
                        } else {
                            onShareRide(RideShareTarget.FILE)
                        }
                    },
                    primary = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
    editing?.let { photo ->
        EditPhotoDetailsDialog(
            photo = photo,
            onSave = { title, note ->
                editing = null
                onEditPhoto(photo.id, title, note)
            },
            onDismiss = { editing = null },
        )
    }
    val photoToShare = sharing
    if (photoToShare != null && atlasName != null) {
        ShareRideDialog(
            atlasName = atlasName,
            onAtlas = {
                sharing = null
                onSharePhoto(photoToShare, RideShareTarget.ATLAS)
            },
            onFile = {
                sharing = null
                onSharePhoto(photoToShare, RideShareTarget.FILE)
            },
            onDismiss = { sharing = null },
        )
    }
    if (sharingRide && atlasName != null) {
        ShareRideDialog(
            atlasName = atlasName,
            onAtlas = {
                sharingRide = false
                onShareRide(RideShareTarget.ATLAS)
            },
            onFile = {
                sharingRide = false
                onShareRide(RideShareTarget.FILE)
            },
            onDismiss = { sharingRide = false },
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
private fun PhotoRow(
    photo: RidePhoto,
    sentRecord: SentInboxRecord?,
    onShare: (() -> Unit)?,
    onOpenSent: (String) -> Unit,
    onEdit: (() -> Unit)?,
    onDelete: () -> Unit,
) {
    val whenLabel = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT)
        .format(Date(photo.capturedAtMs))
    val bearingLabel = photo.bearingDeg?.let(BearingSampler::format)
    val place = when {
        photo.lat != null && photo.lon != null && bearingLabel != null ->
            stringResource(R.string.settings_ride_photo_gps_bearing, photo.lat, photo.lon, bearingLabel)
        photo.lat != null && photo.lon != null ->
            stringResource(R.string.settings_ride_photo_gps, photo.lat, photo.lon)
        bearingLabel != null ->
            stringResource(R.string.settings_ride_photo_bearing, bearingLabel)
        else ->
            stringResource(R.string.settings_ride_photo_no_gps)
    }
    val headingText = photo.title.ifBlank {
        photo.note.ifBlank { stringResource(R.string.settings_ride_photo_no_caption) }
    }
    val showSeparateNote = photo.title.isNotBlank() && photo.note.isNotBlank()

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(ScoutSpacing.md),
        verticalAlignment = Alignment.Top,
    ) {
        AsyncImage(
            model = photo.file,
            contentDescription = photo.title.ifBlank {
                photo.note.ifBlank { stringResource(R.string.ride_photo_preview) }
            },
            contentScale = ContentScale.Crop,
            modifier = Modifier
                .size(ScoutDimens.photoThumb)
                .clip(RoundedCornerShape(ScoutDimens.tileCorner)),
        )
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(ScoutSpacing.xs),
        ) {
            Text(
                text = headingText,
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = if (photo.title.isNotBlank()) FontWeight.SemiBold else FontWeight.Normal,
                color = ScoutColors.TextPrimary,
            )
            if (showSeparateNote) {
                Text(
                    text = photo.note,
                    style = MaterialTheme.typography.bodyMedium,
                    color = ScoutColors.TextPrimary,
                )
            }
            Text(
                text = whenLabel,
                style = MaterialTheme.typography.bodySmall,
                color = ScoutColors.TextSecondary,
            )
            Text(
                text = place,
                style = MaterialTheme.typography.bodySmall,
                color = ScoutColors.TextSecondary,
            )
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (onShare != null) {
                IconButton(onClick = onShare) {
                    Icon(
                        imageVector = Icons.Filled.Share,
                        contentDescription = stringResource(R.string.settings_share),
                        tint = ScoutColors.TextSecondary,
                    )
                }
            }
            if (onEdit != null) {
                IconButton(onClick = onEdit) {
                    Icon(
                        imageVector = Icons.Filled.Edit,
                        contentDescription = stringResource(R.string.settings_ride_photo_edit),
                        tint = ScoutColors.TextSecondary,
                    )
                }
            }
            IconButton(onClick = onDelete) {
                Icon(
                    imageVector = Icons.Filled.Delete,
                    contentDescription = stringResource(R.string.settings_ride_photo_delete),
                    tint = ScoutColors.Brand,
                )
            }
        }
    }
}

@Composable
private fun EditPhotoDetailsDialog(
    photo: RidePhoto,
    onSave: (title: String, note: String) -> Unit,
    onDismiss: () -> Unit,
) {
    var title by remember(photo.id) { mutableStateOf(photo.title) }
    var note by remember(photo.id) { mutableStateOf(photo.note) }
    val fieldColors = OutlinedTextFieldDefaults.colors(
        focusedTextColor = ScoutColors.TextPrimary,
        unfocusedTextColor = ScoutColors.TextPrimary,
        focusedBorderColor = ScoutColors.Brand,
        unfocusedBorderColor = ScoutColors.OutlineStrong,
        focusedLabelColor = ScoutColors.Brand,
        unfocusedLabelColor = ScoutColors.TextSecondary,
        cursorColor = ScoutColors.Brand,
    )
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                text = stringResource(R.string.settings_ride_photo_edit),
                color = ScoutColors.TextPrimary,
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(ScoutSpacing.sm)) {
                OutlinedTextField(
                    value = title,
                    onValueChange = { title = it.take(RidePhotoStore.TITLE_MAX) },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text(stringResource(R.string.ride_photo_title_hint)) },
                    keyboardOptions = KeyboardOptions(
                        capitalization = KeyboardCapitalization.Sentences,
                    ),
                    singleLine = true,
                    colors = fieldColors,
                )
                OutlinedTextField(
                    value = note,
                    onValueChange = { note = it.take(RidePhotoStore.NOTE_MAX) },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text(stringResource(R.string.ride_photo_note_hint)) },
                    keyboardOptions = KeyboardOptions(
                        capitalization = KeyboardCapitalization.Sentences,
                    ),
                    maxLines = 3,
                    colors = fieldColors,
                )
            }
        },
        confirmButton = {
            TextButton(onClick = { onSave(title, note) }) {
                Text(
                    text = stringResource(R.string.ride_photo_save),
                    color = ScoutColors.Brand,
                )
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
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
