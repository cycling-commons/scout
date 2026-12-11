// SPDX-License-Identifier: MIT
import XCTest
@testable import Scout

final class ScoutCcTests: XCTestCase {
    var tmp: URL!

    override func setUp() {
        super.setUp()
        tmp = FileManager.default.temporaryDirectory
            .appendingPathComponent("scout-cc-\(UUID().uuidString)", isDirectory: true)
        try! FileManager.default.createDirectory(at: tmp, withIntermediateDirectories: true)
    }

    override func tearDown() {
        try? FileManager.default.removeItem(at: tmp)
        super.tearDown()
    }

    func testFitReaderRoundTripAndCrcCheck() throws {
        let fitURL = tmp.appendingPathComponent("roundtrip.fit")
        let writer = ScoutFitWriter(outFile: fitURL)
        let baseMs: Int64 = 1_750_000_000_000
        writer.append(ScoutSample(
            timestampFit: ScoutSample.unixMsToFit(baseMs),
            latSemi: ScoutSample.degreesToSemi(52.0907),
            lonSemi: ScoutSample.degreesToSemi(5.1214),
            speedMmPerS: 6500,
            poiType: PoiType.danger,
            poiDetail: Danger.potholes
        ))
        writer.append(ScoutSample(
            timestampFit: ScoutSample.unixMsToFit(baseMs + 5_000),
            latSemi: ScoutSample.degreesToSemi(52.0910),
            lonSemi: ScoutSample.degreesToSemi(5.1220),
            speedMmPerS: 6800,
            poiType: PoiType.none,
            poiDetail: 0
        ))
        writer.finish()

        let records = try ScoutFitReader.readFile(fitURL)
        XCTAssertEqual(2, records.count)
        XCTAssertEqual(PoiType.danger, records[0].poiType)
        XCTAssertEqual(Danger.potholes, records[0].poiDetail)
        XCTAssertEqual(52.0907, records[0].lat ?? 0, accuracy: 0.0001)
        XCTAssertEqual(5.1214, records[0].lon ?? 0, accuracy: 0.0001)

        // Corrupt a byte in the payload and verify CRC failure.
        var corrupted = [UInt8](try Data(contentsOf: fitURL))
        corrupted[corrupted.count - 5] ^= 0xFF
        XCTAssertThrowsError(try ScoutFitReader.readBytes(corrupted))
    }

    func testDraftExtractorUndoStretchEndAndOpenStretch() {
        let t0: Int64 = 1_750_000_000_000
        let records: [ParsedFitRecord] = [
            // Tap danger, then undo within 3s
            ParsedFitRecord(unixMs: t0, lat: 52.000, lon: 5.000, poiType: PoiType.danger, poiDetail: 1),
            ParsedFitRecord(unixMs: t0 + 2_000, lat: 52.001, lon: 5.001, poiType: PoiType.danger, poiDetail: 1),
            // Start gravel surface stretch
            ParsedFitRecord(unixMs: t0 + 10_000, lat: 52.010, lon: 5.010, poiType: PoiType.surface, poiDetail: Surface.gravel),
            ParsedFitRecord(unixMs: t0 + 15_000, lat: 52.012, lon: 5.012, poiType: PoiType.none, poiDetail: 0),
            // Another tag type (water) closes the gravel stretch AND emits a resupply tag
            ParsedFitRecord(unixMs: t0 + 20_000, lat: 52.015, lon: 5.015, poiType: PoiType.water, poiDetail: 0),
            // Start cobbles stretch and forget END
            ParsedFitRecord(unixMs: t0 + 30_000, lat: 52.020, lon: 5.020, poiType: PoiType.surface, poiDetail: Surface.cobbles),
            ParsedFitRecord(unixMs: t0 + 40_000, lat: 52.025, lon: 5.025, poiType: PoiType.none, poiDetail: 0),
        ]

        let extracted = RideDraftExtractor.extract(records: records, photos: [])
        XCTAssertEqual(2, extracted.readyDrafts.count)
        if case .surfaceStretch(let s) = extracted.readyDrafts[0] {
            XCTAssertEqual(Surface.gravel, s.detail)
            XCTAssertEqual(3, s.line.count)
        } else {
            XCTFail("Expected gravel surface stretch first")
        }
        if case .pointTag(let p) = extracted.readyDrafts[1] {
            XCTAssertEqual("resupply", p.tag)
            XCTAssertEqual(Resupply.water, p.detail)
        } else {
            XCTFail("Expected normalized resupply tag second")
        }

        XCTAssertEqual(1, extracted.openStretches.count)
        XCTAssertEqual(Surface.cobbles, extracted.openStretches[0].detail)
        var resolved = extracted.openStretches[0]
        resolved.chosenEndIndex = 1
        XCTAssertNotNil(resolved.toSurfaceDraft())
    }

    func testThinLinePreservesEndpointsAndCapsCount() {
        let pts = (0..<5000).map { i in LatLon(lat: 52.0 + Double(i) * 0.0001, lon: 5.0) }
        let thinned = RideDraftExtractor.thinLine(pts, maxPoints: 3000)
        XCTAssertEqual(3000, thinned.count)
        XCTAssertEqual(pts.first, thinned.first)
        XCTAssertEqual(pts.last, thinned.last)
    }

    func testBearingFormattingAndNormalization() {
        XCTAssertEqual("0° N", BearingSampler.format(0))
        XCTAssertEqual("122° SE", BearingSampler.format(122.2))
        XCTAssertEqual("315° NW", BearingSampler.format(-45.0))
        XCTAssertEqual("0° N", BearingSampler.format(359.8))
    }

    func testBuildDraftJsonEnforcesContractSchemaAndLonLatOrder() throws {
        let stretch = ScoutDraftItem.surfaceStretch(SurfaceStretchDraft(
            localId: "s1",
            detail: Surface.gravel,
            atMs: 1_750_000_000_000,
            lat: 52.01,
            lon: 5.01,
            line: [LatLon(lat: 52.01, lon: 5.01), LatLon(lat: 52.02, lon: 5.02)],
            note: "Loose gravel",
            photos: []
        ))
        let jsonStr = try CcUploadClient.buildDraftJson(draft: stretch, photoIds: ["ph_1"])
        let obj = try JSONSerialization.jsonObject(with: Data(jsonStr.utf8)) as! [String: Any]

        XCTAssertEqual("surface", obj["tag"] as? String)
        XCTAssertEqual(Surface.gravel, obj["detail"] as? Int)
        XCTAssertNil(obj["osm_surface"])
        for key in obj.keys {
            XCTAssertTrue(CcUploadClient.allowedDraftKeys.contains(key), "Unexpected key: \(key)")
            XCTAssertFalse(CcUploadClient.forbiddenDraftKeys.contains(key), "Forbidden key: \(key)")
        }
        let seg = obj["segment"] as! [String: Any]
        let a = seg["a"] as! [Double]
        XCTAssertEqual(5.01, a[0], accuracy: 1e-6) // lon first
        XCTAssertEqual(52.01, a[1], accuracy: 1e-6) // lat second
    }

    func testApplyCcAuthProductionVsStagingDualHeader() {
        let prod = InstanceConfig(instanceUrl: "https://cyclingcommons.org", instanceName: "Cycling Commons")
        var prodReq = URLRequest(url: URL(string: "https://cyclingcommons.org/v1/me")!)
        prodReq.applyCcAuth(instance: prod, accessToken: "tok_123")
        XCTAssertEqual("Bearer tok_123", prodReq.value(forHTTPHeaderField: "Authorization"))
        XCTAssertNil(prodReq.value(forHTTPHeaderField: "X-Scout-Token"))

        let staging = InstanceConfig(
            instanceUrl: "https://staging.cyclingcommons.org",
            instanceName: "CC Staging",
            oauthClientId: "scout-ios-staging",
            basicAuthHeader: "Basic dXNlcjpwYXNz"
        )
        var stgReq = URLRequest(url: URL(string: "https://staging.cyclingcommons.org/v1/me")!)
        stgReq.applyCcAuth(instance: staging, accessToken: "tok_456")
        XCTAssertEqual("Basic dXNlcjpwYXNz", stgReq.value(forHTTPHeaderField: "Authorization"))
        XCTAssertEqual("tok_456", stgReq.value(forHTTPHeaderField: "X-Scout-Token"))
        XCTAssertTrue(isBasicAuthChallenge("Basic realm=\"staging\""))
        XCTAssertFalse(isBasicAuthChallenge("Bearer error=\"invalid_token\""))
    }

    func testPkceChallengeAndHumanErrorMessage() {
        // RFC 7636 Appendix B test vector
        let verifier = "dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk"
        XCTAssertEqual("E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM", CcAuthManager.sha256Base64Url(verifier))

        let fallback = "Your sign-in expired or was revoked. Please sign in again."
        XCTAssertEqual(
            fallback,
            CcAuthManager.parseHumanErrorMessage("{\"error\":\"invalid_grant\"}", fallback: fallback)
        )
        XCTAssertEqual(
            "Refresh token expired",
            CcAuthManager.parseHumanErrorMessage("{\"error\":\"invalid_grant\",\"message\":\"Refresh token expired\"}", fallback: fallback)
        )
    }

    func testDiscoveryRequiresHttpsExceptLocalhost() {
        XCTAssertNoThrow(try CcDiscoveryClient.requireAllowedUrl("https://cyclingcommons.org"))
        XCTAssertNoThrow(try CcDiscoveryClient.requireAllowedUrl("http://localhost:8080"))
        XCTAssertThrowsError(try CcDiscoveryClient.requireAllowedUrl("http://example.com"))
    }

    func testSentStoreKeysAreDistinctAcrossRideStandaloneAndRidePhoto() {
        let store = CcSentStore(fileURL: tmp.appendingPathComponent("cc_sent.json"))
        let rec = SentInboxRecord(sentAtMs: 1_750_000_000_000, draftsSent: 1, photosSent: 1, webUrl: "https://cyclingcommons.org/scout/inbox")
        let rideKey = CcSentStore.rideKey("2026-12-10.fit")
        let standaloneKey = CcSentStore.photoKey("p_001")
        let ridePhotoKey = CcSentStore.ridePhotoKey("2026-12-10.fit", "p_001")

        XCTAssertNotEqual(standaloneKey, ridePhotoKey)
        XCTAssertNotEqual(rideKey, ridePhotoKey)

        store.record(ridePhotoKey, entry: rec)
        XCTAssertNotNil(store.get(ridePhotoKey))
        XCTAssertNil(store.get(standaloneKey))
        store.remove(ridePhotoKey)
        XCTAssertNil(store.get(ridePhotoKey))
    }
}
