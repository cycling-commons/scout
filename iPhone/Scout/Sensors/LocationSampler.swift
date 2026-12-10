// SPDX-License-Identifier: MIT
import CoreLocation
import Foundation

/// ~1 Hz GPS while recording, plus one-shot location requests for standalone photos.
/// Updates run only while recording or briefly for a standalone photo so idle costs nothing.
final class LocationSampler: NSObject, CLLocationManagerDelegate {
    private let manager = CLLocationManager()
    private(set) var latest: LocationFix?
    private var listening = false
    private var singleFixCallback: ((LocationFix?) -> Void)?

    override init() {
        super.init()
        manager.delegate = self
        manager.desiredAccuracy = kCLLocationAccuracyNearestTenMeters
        manager.distanceFilter = kCLDistanceFilterNone
        manager.pausesLocationUpdatesAutomatically = false
        manager.activityType = .fitness
        manager.allowsBackgroundLocationUpdates = true
        manager.showsBackgroundLocationIndicator = true
    }

    var hasPermission: Bool {
        let status = manager.authorizationStatus
        return status == .authorizedAlways || status == .authorizedWhenInUse
    }

    func requestPermission() {
        manager.requestWhenInUseAuthorization()
    }

    func start() {
        if listening || !hasPermission { return }
        cancelSingleFix()
        latest = nil
        listening = true
        manager.startUpdatingLocation()
        if let loc = manager.location, let fix = loc.toFix() {
            latest = fix
        }
    }

    func stop() {
        cancelSingleFix()
        guard listening else { return }
        manager.stopUpdatingLocation()
        listening = false
    }

    /// Requests a one-shot location fix when not actively recording (e.g. standalone photo).
    /// Immediately seeds from `manager.location` if valid, then asks CoreLocation for a fresh fix.
    func requestSingleFix(_ onFix: @escaping (LocationFix?) -> Void) {
        if listening, let latest {
            onFix(latest)
            return
        }
        guard hasPermission else {
            onFix(nil)
            return
        }
        singleFixCallback = onFix
        if let loc = manager.location, let fix = loc.toFix() {
            latest = fix
            onFix(fix)
        }
        manager.requestLocation()
    }

    func cancelSingleFix() {
        singleFixCallback = nil
    }

    func locationManager(_ manager: CLLocationManager, didUpdateLocations locations: [CLLocation]) {
        guard let loc = locations.last, let fix = loc.toFix() else { return }
        latest = fix
        if let cb = singleFixCallback {
            singleFixCallback = nil
            cb(fix)
        }
    }

    func locationManager(_ manager: CLLocationManager, didFailWithError error: Error) {
        if let cb = singleFixCallback {
            singleFixCallback = nil
            cb(latest)
        }
    }

    func locationManagerDidChangeAuthorization(_ manager: CLLocationManager) {
        if !hasPermission, listening { stop() }
    }
}

private extension CLLocation {
    func toFix() -> LocationFix? {
        guard horizontalAccuracy >= 0 else { return nil }
        guard RideImagePrep.isValidGpsCoord(lat: coordinate.latitude, lon: coordinate.longitude) else {
            return nil
        }
        return LocationFix(
            latitude: coordinate.latitude,
            longitude: coordinate.longitude,
            speedMps: speed >= 0 ? Float(speed) : nil,
            accuracyM: horizontalAccuracy >= 0 ? Float(horizontalAccuracy) : nil,
            timeMs: Int64(timestamp.timeIntervalSince1970 * 1000),
            bearingDeg: course >= 0 ? Float(course) : nil
        )
    }
}
