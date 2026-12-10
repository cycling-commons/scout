package org.cyclingcommons.scout.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import org.cyclingcommons.scout.R
import org.cyclingcommons.scout.cc.LatLon
import org.cyclingcommons.scout.cc.OpenSurfaceStretch
import org.cyclingcommons.scout.cc.RideDraftExtractor
import org.cyclingcommons.scout.ui.components.ScoutButton
import org.cyclingcommons.scout.ui.components.ScoutPage
import org.cyclingcommons.scout.ui.theme.ScoutColors
import org.cyclingcommons.scout.ui.theme.ScoutDimens
import org.cyclingcommons.scout.ui.theme.ScoutSpacing
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * "Set the end" map screen for an unterminated surface stretch (no END tap and no later tag).
 * Shows the line from the stretch start to ride end; rider taps/drags a point on the line
 * or taps "It ran to the end". Leaving it open skips the stretch.
 */
@Composable
fun SurfaceEndPickerScreen(
    stretch: OpenSurfaceStretch,
    onConfirmEnd: (endIndex: Int) -> Unit,
    onLeaveOpen: () -> Unit,
    onBack: () -> Unit,
) {
    val points = stretch.candidateLine
    val lastIdx = points.lastIndex.coerceAtLeast(1)
    var selectedIdx by remember(stretch.localId) {
        mutableIntStateOf((stretch.chosenEndIndex ?: lastIdx).coerceIn(1, lastIdx))
    }
    var canvasSize by remember { mutableStateOf(IntSize.Zero) }

    val surfaceName = RideDraftExtractor.surfaceLabelFor(stretch.detail)
    val totalM = remember(points) { RideDraftExtractor.polylineDistanceMeters(points) }
    val selectedM = remember(points, selectedIdx) {
        RideDraftExtractor.polylineDistanceMeters(points.subList(0, selectedIdx + 1))
    }

    ScoutPage(
        title = stringResource(R.string.cc_surface_end_title),
        onBack = onBack,
        titleColor = ScoutColors.Brand,
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(
                    start = ScoutSpacing.lg,
                    end = ScoutSpacing.lg,
                    bottom = ScoutSpacing.lg,
                ),
            verticalArrangement = Arrangement.spacedBy(ScoutSpacing.md),
        ) {
            Text(
                text = stringResource(
                    R.string.cc_surface_end_subtitle,
                    surfaceName,
                    formatDistance(selectedM),
                    formatDistance(totalM),
                ),
                style = MaterialTheme.typography.bodyMedium,
                color = ScoutColors.TextSecondary,
            )

            // Offline interactive track map
            val projected = remember(points, canvasSize) {
                projectToCanvas(points, canvasSize.width.toFloat(), canvasSize.height.toFloat(), 44f)
            }
            val brandColor = ScoutColors.Brand
            val mutedTrack = ScoutColors.OutlineStrong
            val startColor = Color(0xFF2E7D32)
            val handleFill = ScoutColors.Screen

            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(ScoutDimens.cardCorner))
                    .background(ScoutColors.Surface)
                    .border(1.dp, ScoutColors.Outline, RoundedCornerShape(ScoutDimens.cardCorner))
                    .onSizeChanged { canvasSize = it }
                    .pointerInput(projected) {
                        detectTapGestures { tap ->
                            nearestIndex(projected, tap)?.let { selectedIdx = it }
                        }
                    }
                    .pointerInput(projected) {
                        detectDragGestures { change, _ ->
                            change.consume()
                            nearestIndex(projected, change.position)?.let { selectedIdx = it }
                        }
                    },
            ) {
                Canvas(modifier = Modifier.fillMaxSize()) {
                    if (projected.size >= 2) {
                        // Remaining track after chosen end
                        val fullPath = Path().apply {
                            moveTo(projected.first().x, projected.first().y)
                            for (i in 1 until projected.size) {
                                lineTo(projected[i].x, projected[i].y)
                            }
                        }
                        drawPath(
                            path = fullPath,
                            color = mutedTrack,
                            style = Stroke(width = 7f, cap = StrokeCap.Round, join = StrokeJoin.Round),
                        )

                        // Active surface stretch (start .. selectedIdx)
                        val stretchPath = Path().apply {
                            moveTo(projected.first().x, projected.first().y)
                            for (i in 1..selectedIdx.coerceAtMost(projected.lastIndex)) {
                                lineTo(projected[i].x, projected[i].y)
                            }
                        }
                        drawPath(
                            path = stretchPath,
                            color = brandColor,
                            style = Stroke(width = 12f, cap = StrokeCap.Round, join = StrokeJoin.Round),
                        )

                        // Ride end dot
                        drawCircle(
                            color = mutedTrack,
                            radius = 10f,
                            center = projected.last(),
                        )

                        // Start pin
                        drawCircle(
                            color = startColor,
                            radius = 14f,
                            center = projected.first(),
                        )

                        // Selected end handle
                        val chosen = projected[selectedIdx.coerceIn(1, projected.lastIndex)]
                        drawCircle(color = brandColor, radius = 22f, center = chosen)
                        drawCircle(color = handleFill, radius = 10f, center = chosen)
                    }
                }
                Text(
                    text = "N ↑",
                    style = MaterialTheme.typography.labelSmall,
                    color = ScoutColors.TextSecondary,
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(ScoutSpacing.sm),
                )
                Text(
                    text = stringResource(R.string.cc_surface_end_tap_hint),
                    style = MaterialTheme.typography.labelSmall,
                    color = ScoutColors.TextSecondary,
                    modifier = Modifier
                        .align(Alignment.BottomStart)
                        .padding(ScoutSpacing.sm),
                )
            }

            // Fine-control slider along the track
            Slider(
                value = selectedIdx.toFloat(),
                onValueChange = { selectedIdx = it.roundToInt().coerceIn(1, lastIdx) },
                valueRange = 1f..lastIdx.toFloat(),
                colors = SliderDefaults.colors(
                    thumbColor = ScoutColors.Brand,
                    activeTrackColor = ScoutColors.Brand,
                ),
            )

            ScoutButton(
                label = stringResource(R.string.cc_surface_end_confirm),
                onClick = { onConfirmEnd(selectedIdx) },
                primary = true,
                modifier = Modifier.fillMaxWidth(),
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(ScoutSpacing.sm),
            ) {
                ScoutButton(
                    label = stringResource(R.string.cc_surface_ran_to_end),
                    onClick = { onConfirmEnd(lastIdx) },
                    modifier = Modifier.weight(1f),
                )
                ScoutButton(
                    label = stringResource(R.string.cc_surface_skip),
                    onClick = onLeaveOpen,
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}

private fun projectToCanvas(
    points: List<LatLon>,
    width: Float,
    height: Float,
    padding: Float,
): List<Offset> {
    if (points.isEmpty() || width <= padding * 2 || height <= padding * 2) return emptyList()
    val midLatRad = Math.toRadians(points.sumOf { it.lat } / points.size)
    val cosLat = cos(midLatRad).coerceAtLeast(0.1)

    val xs = points.map { it.lon * cosLat }
    val ys = points.map { it.lat }
    val minX = xs.min()
    val maxX = xs.max()
    val minY = ys.min()
    val maxY = ys.max()

    val spanX = max(maxX - minX, 1e-6)
    val spanY = max(maxY - minY, 1e-6)
    val drawW = (width - padding * 2).toDouble()
    val drawH = (height - padding * 2).toDouble()
    val scale = minOf(drawW / spanX, drawH / spanY)

    val offsetX = padding + (drawW - spanX * scale) / 2.0
    val offsetY = padding + (drawH - spanY * scale) / 2.0

    return points.indices.map { i ->
        val px = offsetX + (xs[i] - minX) * scale
        val py = offsetY + (maxY - ys[i]) * scale
        Offset(px.toFloat(), py.toFloat())
    }
}

private fun nearestIndex(projected: List<Offset>, touch: Offset): Int? {
    if (projected.size < 2) return null
    var bestIdx = 1
    var bestDist = Float.MAX_VALUE
    for (i in 1 until projected.size) {
        val d = hypot(projected[i].x - touch.x, projected[i].y - touch.y)
        if (d < bestDist) {
            bestDist = d
            bestIdx = i
        }
    }
    return bestIdx
}

private fun formatDistance(meters: Double): String =
    if (meters >= 1000.0) "%.2f km".format(meters / 1000.0) else "${meters.roundToInt()} m"
