// SPDX-License-Identifier: MIT
import CoreLocation
import Foundation

/// On-demand compass heading in degrees clockwise from north `[0, 360)`.
/// Uses `CLLocationManager` heading updates only while a photo capture is active.
final class BearingSampler: NSObject, CLLocationManagerDelegate {
    private let manager = CLLocationManager()
    private var listening = false

    private(set) var latestHeadingDeg: Double?

    override init() {
        super.init()
        manager.delegate = self
        manager.headingFilter = 2
    }

    func start() {
        guard !listening, CLLocationManager.headingAvailable() else { return }
        listening = true
        manager.startUpdatingHeading()
        if let heading = manager.heading {
            record(heading)
        }
    }

    func stop() {
        guard listening else { return }
        manager.stopUpdatingHeading()
        listening = false
    }

    /// Current compass heading (true north when available, else magnetic), falling back to GPS course.
    func currentBearingDeg(fix: LocationFix?) -> Double? {
        if let deg = latestHeadingDeg {
            return Self.normalizeDegrees(deg)
        }
        return fix?.bearingDeg.map { Self.normalizeDegrees(Double($0)) }
    }

    func locationManager(_ manager: CLLocationManager, didUpdateHeading newHeading: CLHeading) {
        record(newHeading)
    }

    private func record(_ heading: CLHeading) {
        if heading.trueHeading >= 0 {
            latestHeadingDeg = Self.normalizeDegrees(heading.trueHeading)
        } else if heading.magneticHeading >= 0 {
            latestHeadingDeg = Self.normalizeDegrees(heading.magneticHeading)
        }
    }

    static func normalizeDegrees(_ deg: Double) -> Double {
        let mod = deg.truncatingRemainder(dividingBy: 360.0)
        return mod < 0 ? mod + 360.0 : mod
    }

    static func cardinal(_ deg: Double) -> String {
        let dirs = ["N", "NE", "E", "SE", "S", "SW", "W", "NW"]
        let idx = Int((normalizeDegrees(deg) / 45.0).rounded()) % dirs.count
        return dirs[idx]
    }

    static func format(_ deg: Double) -> String {
        let rounded = Int(normalizeDegrees(deg).rounded()) % 360
        return "\(rounded)° \(cardinal(deg))"
    }
}
