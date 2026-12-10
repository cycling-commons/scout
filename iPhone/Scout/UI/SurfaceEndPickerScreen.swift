// SPDX-License-Identifier: MIT
import SwiftUI

/// Interactive map + slider letting the rider pick where an unfinished surface stretch ended.
struct SurfaceEndPickerScreen: View {
    var stretch: OpenSurfaceStretch
    var onConfirm: (Int) -> Void
    var onLeaveOpen: () -> Void
    var onBack: () -> Void

    @State private var selectedIndex: Int
    @Environment(\.scoutColors) private var colors

    init(
        stretch: OpenSurfaceStretch,
        onConfirm: @escaping (Int) -> Void,
        onLeaveOpen: @escaping () -> Void,
        onBack: @escaping () -> Void
    ) {
        self.stretch = stretch
        self.onConfirm = onConfirm
        self.onLeaveOpen = onLeaveOpen
        self.onBack = onBack
        let initial = stretch.chosenEndIndex ?? max(stretch.candidateLine.count - 1, 1)
        _selectedIndex = State(initialValue: min(max(initial, 1), max(stretch.candidateLine.count - 1, 1)))
    }

    var body: some View {
        let maxIdx = max(stretch.candidateLine.count - 1, 1)
        let clamped = min(max(selectedIndex, 1), maxIdx)
        let surfaceName = RideDraftExtractor.surfaceLabelFor(stretch.detail)
        let selectedKm = RideDraftExtractor.polylineDistanceMeters(Array(stretch.candidateLine[0...clamped])) / 1000.0
        let totalKm = RideDraftExtractor.polylineDistanceMeters(stretch.candidateLine) / 1000.0

        ScoutPage(title: L10n.surfaceEndTitle, titleColor: colors.brand, onBack: onBack) {
            VStack(alignment: .leading, spacing: ScoutSpacing.md) {
                Text(String(format: L10n.surfaceEndHint, surfaceName))
                    .font(ScoutType.body)
                    .foregroundStyle(colors.textSecondary)

                StretchCanvas(
                    points: stretch.candidateLine,
                    selectedIndex: clamped,
                    onPickIndex: { idx in selectedIndex = idx }
                )
                .frame(maxWidth: .infinity)
                .frame(height: 280)
                .background(colors.surface, in: RoundedRectangle(cornerRadius: ScoutDimens.cardCorner))
                .overlay(
                    RoundedRectangle(cornerRadius: ScoutDimens.cardCorner)
                        .stroke(colors.outline, lineWidth: 1)
                )

                Text(String(format: L10n.surfaceEndDistance, selectedKm, totalKm))
                    .font(ScoutType.label)
                    .foregroundStyle(colors.textPrimary)

                if maxIdx > 1 {
                    Slider(
                        value: Binding(
                            get: { Double(clamped) },
                            set: { selectedIndex = min(max(Int($0.rounded()), 1), maxIdx) }
                        ),
                        in: 1...Double(maxIdx),
                        step: 1
                    )
                    .tint(colors.brand)
                }

                Spacer()

                VStack(spacing: ScoutSpacing.sm) {
                    ScoutButton(label: L10n.surfaceEndConfirm, primary: true) {
                        onConfirm(clamped)
                    }
                    ScoutButton(label: L10n.surfaceEndToEnd) {
                        onConfirm(maxIdx)
                    }
                    ScoutButton(label: L10n.surfaceEndLeaveOpen, action: onLeaveOpen)
                }
            }
            .padding(.horizontal, ScoutSpacing.lg)
            .padding(.bottom, ScoutSpacing.xl)
        }
    }
}

private struct StretchCanvas: View {
    var points: [LatLon]
    var selectedIndex: Int
    var onPickIndex: (Int) -> Void

    @Environment(\.scoutColors) private var colors

    var body: some View {
        GeometryReader { geo in
            let projected = project(points: points, size: geo.size, padding: 24)
            Canvas { context, _ in
                guard projected.count >= 2 else { return }

                // Full candidate track (remaining path after chosen end)
                var fullPath = Path()
                fullPath.move(to: projected[0])
                for pt in projected.dropFirst() { fullPath.addLine(to: pt) }
                context.stroke(fullPath, with: .color(colors.outlineStrong), style: StrokeStyle(lineWidth: 4, lineCap: .round, lineJoin: .round))

                // Selected surface stretch in brand color
                let end = min(max(selectedIndex, 1), projected.count - 1)
                var selPath = Path()
                selPath.move(to: projected[0])
                for pt in projected[1...end] { selPath.addLine(to: pt) }
                context.stroke(selPath, with: .color(colors.brand), style: StrokeStyle(lineWidth: 6, lineCap: .round, lineJoin: .round))

                // Start marker (green)
                let startPt = projected[0]
                context.fill(
                    Path(ellipseIn: CGRect(x: startPt.x - 7, y: startPt.y - 7, width: 14, height: 14)),
                    with: .color(colors.recording)
                )

                // Chosen end marker (brand with white ring)
                let endPt = projected[end]
                context.fill(
                    Path(ellipseIn: CGRect(x: endPt.x - 10, y: endPt.y - 10, width: 20, height: 20)),
                    with: .color(.white)
                )
                context.fill(
                    Path(ellipseIn: CGRect(x: endPt.x - 7, y: endPt.y - 7, width: 14, height: 14)),
                    with: .color(colors.brand)
                )
            }
            .contentShape(Rectangle())
            .gesture(
                DragGesture(minimumDistance: 0)
                    .onChanged { value in
                        guard projected.count >= 2 else { return }
                        let tap = value.location
                        var bestIdx = 1
                        var bestDist = CGFloat.greatestFiniteMagnitude
                        for i in 1..<projected.count {
                            let dx = projected[i].x - tap.x
                            let dy = projected[i].y - tap.y
                            let d2 = dx * dx + dy * dy
                            if d2 < bestDist {
                                bestDist = d2
                                bestIdx = i
                            }
                        }
                        onPickIndex(bestIdx)
                    }
            )
        }
    }

    private func project(points: [LatLon], size: CGSize, padding: CGFloat) -> [CGPoint] {
        guard !points.isEmpty else { return [] }
        let lats = points.map(\.lat)
        let lons = points.map(\.lon)
        let minLat = lats.min() ?? 0
        let maxLat = lats.max() ?? 0
        let minLon = lons.min() ?? 0
        let maxLon = lons.max() ?? 0
        let midLatRad = ((minLat + maxLat) / 2.0) * .pi / 180.0
        let lonScale = max(cos(midLatRad), 0.1)

        let spanX = max((maxLon - minLon) * lonScale, 1e-6)
        let spanY = max(maxLat - minLat, 1e-6)
        let drawW = max(size.width - padding * 2, 1)
        let drawH = max(size.height - padding * 2, 1)
        let scale = min(drawW / CGFloat(spanX), drawH / CGFloat(spanY))
        let offsetX = padding + (drawW - CGFloat(spanX) * scale) / 2
        let offsetY = padding + (drawH - CGFloat(spanY) * scale) / 2

        return points.map { pt in
            let x = offsetX + CGFloat((pt.lon - minLon) * lonScale) * scale
            let y = offsetY + CGFloat(maxLat - pt.lat) * scale
            return CGPoint(x: x, y: y)
        }
    }
}
