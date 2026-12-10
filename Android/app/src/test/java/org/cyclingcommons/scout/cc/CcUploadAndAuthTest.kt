package org.cyclingcommons.scout.cc

import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.cyclingcommons.scout.instance.InstanceConfig
import org.cyclingcommons.scout.recording.RidePhoto
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.InetAddress

class CcUploadAndAuthTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var server: MockWebServer
    private lateinit var http: OkHttpClient
    private lateinit var instance: InstanceConfig
    private lateinit var store: InMemoryTokenStore
    private lateinit var discovery: CcDiscoveryClient
    private lateinit var auth: CcAuthManager
    private lateinit var upload: CcUploadClient

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start(InetAddress.getByName("127.0.0.1"), 0)
        http = OkHttpClient.Builder().build()
        val baseUrl = "http://127.0.0.1:${server.port}"
        instance = InstanceConfig(
            instanceUrl = baseUrl,
            instanceName = "CC Test",
            oauthClientId = "scout-android-staging",
        )
        store = InMemoryTokenStore()
        discovery = CcDiscoveryClient(http)
        auth = CcAuthManager(http, discovery, store, "android/1.4.0")
        upload = CcUploadClient(http, discovery, auth, "android/1.4.0", sleepMs = {})
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun pkceSignInExchangesCodeAndFetchesDisplayName() = runTest {
        // Discovery falls back on 404
        server.enqueue(MockResponse().setResponseCode(404))
        val authUrl = auth.beginSignIn(instance, "org.cyclingcommons.scout.staging://oauth/callback")
        assertTrue(authUrl.contains("/oauth/authorize"))
        assertTrue(authUrl.contains("client_id=scout-android-staging"))
        assertTrue(authUrl.contains("code_challenge_method=S256"))
        assertTrue(authUrl.contains("scope=tags%3Acreate%20photos%3Acreate"))
        val state = store.loadPendingPkce()!!.state

        // Discovery 404, Token 200, /v1/me 200
        server.enqueue(MockResponse().setResponseCode(404))
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"access_token":"acc_1","refresh_token":"ref_1","expires_in":3600}""",
            ),
        )
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"id":"u_42","display_name":"Xander"}""",
            ),
        )

        val account = auth.completeSignIn(instance, code = "code_xyz", state = state, null, null)
        assertTrue(account.signedIn)
        assertEquals("u_42", account.userId)
        assertEquals("Xander", account.displayName)
        assertEquals("ref_1", store.loadSession()!!.refreshToken)

        // Sign-out revokes refresh token and clears local session
        server.enqueue(MockResponse().setResponseCode(404))
        server.enqueue(MockResponse().setResponseCode(200))
        assertTrue(auth.signOut(instance))
        assertFalse(auth.isSignedIn())
        assertNull(store.loadSession())
    }

    @Test
    fun uploadsPhotosFirstThenDraftsWithIdempotencyAndRotatesTokenOn401() = runTest {
        val jpegFile = File(tmp.root, "p_001.jpg").apply {
            writeBytes(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0x01, 0x02))
        }
        val photo = RidePhoto(
            id = "p_001",
            fileName = "p_001.jpg",
            file = jpegFile,
            capturedAtMs = 1_726_680_000_000L,
            lat = 50.8467,
            lon = 4.3525,
            accuracyM = 4.5,
            bearingDeg = 142.0,
            title = "Old mill",
            note = "Morning light",
        )
        store.saveSession(
            CcAuthSession(
                accessToken = "expired_acc",
                refreshToken = "ref_old",
                expiresAtMs = System.currentTimeMillis() + 3_600_000L,
                userId = "u_1",
                displayName = "Rider",
            ),
        )

        // 1) Discovery returns real descriptor
        val baseUrl = instance.baseUrl
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """
                {
                  "spec_version": 1,
                  "name": "CC Staging",
                  "authorization_endpoint": "$baseUrl/oauth/authorize",
                  "token_endpoint": "$baseUrl/oauth/token",
                  "revocation_endpoint": "$baseUrl/oauth/revoke",
                  "userinfo_endpoint": "$baseUrl/v1/me",
                  "photo_upload_endpoint": "$baseUrl/v1/photos",
                  "drafts_endpoint": "$baseUrl/v1/scout/drafts",
                  "scopes_supported": ["tags:create", "photos:create"],
                  "max_photo_bytes": 15728640,
                  "max_photos_per_draft": 6,
                  "max_segment_points": 3000
                }
                """.trimIndent(),
            ),
        )
        // 2) First POST /v1/photos -> 401 invalid_token
        server.enqueue(
            MockResponse().setResponseCode(401).setBody("""{"error":"invalid_token","message":"expired"}"""),
        )
        // 3) POST /oauth/token refresh -> rotated refresh_token!
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"access_token":"acc_new","refresh_token":"ref_rotated","expires_in":3600}""",
            ),
        )
        // 4) Retried POST /v1/photos -> 202 Accepted
        server.enqueue(
            MockResponse().setResponseCode(202).setBody("""{"id":"ph_999","status":"pending_scan"}"""),
        )
        // 5) POST /v1/scout/drafts -> 201 Created
        server.enqueue(
            MockResponse().setResponseCode(201).setBody(
                """{"id":"d_abc","status":"draft","web_url":"$baseUrl/scout/inbox#d_abc"}""",
            ),
        )

        val draft = ScoutDraftItem.PhotoOnly(
            localId = "photo_p_001",
            atMs = photo.capturedAtMs,
            lat = 50.8467,
            lon = 4.3525,
            title = "Old mill",
            description = "Morning light",
            photos = listOf(photo),
        )
        val result = upload.sendDrafts(instance, listOf(draft))
        assertNull(result.error)
        assertEquals(1, result.photosSent)
        assertEquals(1, result.draftsSent)
        assertEquals("$baseUrl/scout/inbox#d_abc", result.firstWebUrl)
        // Rotated refresh token must be saved immediately
        assertEquals("ref_rotated", store.loadSession()!!.refreshToken)

        // Inspect recorded HTTP requests
        server.takeRequest() // discovery
        val photoReq1 = server.takeRequest()
        assertEquals("/v1/photos", photoReq1.path)
        assertEquals("Bearer expired_acc", photoReq1.getHeader("Authorization"))
        assertEquals("android/1.4.0", photoReq1.getHeader("Scout-Client"))
        assertNotNull(photoReq1.getHeader("Idempotency-Key"))

        val refreshReq = server.takeRequest()
        assertEquals("/oauth/token", refreshReq.path)
        assertTrue(refreshReq.body.readUtf8().contains("refresh_token=ref_old"))

        val photoReq2 = server.takeRequest()
        assertEquals("/v1/photos", photoReq2.path)
        assertEquals("Bearer acc_new", photoReq2.getHeader("Authorization"))
        val mpBody = photoReq2.body.readUtf8()
        assertTrue(mpBody.contains("name=\"bearing_deg\""))
        assertTrue(mpBody.contains("142.0"))

        val draftReq = server.takeRequest()
        assertEquals("/v1/scout/drafts", draftReq.path)
        val draftJson = JSONObject(draftReq.body.readUtf8())
        assertFalse(draftJson.has("tag"))
        assertEquals("Old mill", draftJson.getString("title"))
        assertEquals("Morning light", draftJson.getString("description"))
        assertEquals("ph_999", draftJson.getJSONArray("photo_ids").getString(0))
    }

    @Test
    fun surfaceStretchPayloadUsesLonLatOrderRequiredDetailAndOnlyAllowedKeys() {
        val draft = ScoutDraftItem.SurfaceStretch(
            localId = "s_1",
            detail = 5,
            osmSurface = "cobblestone",
            atMs = 1_726_680_000_000L,
            lat = 50.8467,
            lon = 4.3525,
            line = listOf(LatLon(50.8467, 4.3525), LatLon(50.8502, 4.3611)),
            note = null,
            photos = emptyList(),
        )
        val json = JSONObject(CcUploadClient.buildDraftJson(draft, emptyList()))
        assertEquals("surface", json.getString("tag"))
        assertEquals(5, json.getInt("detail"))
        assertFalse("osm_surface must not be sent (refused with 422 invalid_field)", json.has("osm_surface"))
        val seg = json.getJSONObject("segment")
        assertEquals(4.3525, seg.getJSONArray("a").getDouble(0), 1e-6)
        assertEquals(50.8467, seg.getJSONArray("a").getDouble(1), 1e-6)
        assertEquals(4.3611, seg.getJSONArray("b").getDouble(0), 1e-6)
        assertEquals(50.8502, seg.getJSONArray("b").getDouble(1), 1e-6)
        val keys = json.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            assertTrue("Key $k not in spec table", k in CcUploadClient.ALLOWED_DRAFT_KEYS)
        }
    }

    @Test
    fun retries503InProgressHonouringRetryAfter() = runTest {
        val sleeps = mutableListOf<Long>()
        val client = CcUploadClient(http, discovery, auth, "android/1.4.0", sleepMs = { sleeps += it })
        store.saveSession(
            CcAuthSession("acc", "ref", System.currentTimeMillis() + 3_600_000L),
        )
        val baseUrl = instance.baseUrl
        server.enqueue(MockResponse().setResponseCode(404))
        server.enqueue(
            MockResponse()
                .setResponseCode(503)
                .addHeader("Retry-After", "3")
                .setBody("""{"error":"in_progress","message":"Still processing"}"""),
        )
        server.enqueue(
            MockResponse().setResponseCode(201).setBody(
                """{"id":"0193b1c4-5f2e-7a10-9c3d-2b8e4f6a1d77","status":"draft","web_url":"$baseUrl/scout/inbox#d-0193b1c4-5f2e-7a10-9c3d-2b8e4f6a1d77"}""",
            ),
        )
        val draft = ScoutDraftItem.PointTag(
            localId = "t_1", tag = "closure", detail = 3,
            atMs = 1_726_680_000_000L, lat = 50.8467, lon = 4.3525, note = "Works", photos = emptyList(),
        )
        val res = client.sendDrafts(instance, listOf(draft))
        assertNull(res.error)
        assertEquals(1, res.draftsSent)
        assertEquals(listOf(3000L), sleeps)
    }

    @Test
    fun stagingSendsBasicAuthOnEveryCallAndXScoutTokenWithoutBearer() = runTest {
        val stagingInstance = instance.copy(basicAuthHeader = "Basic c3RhZ2luZzpzZWNyZXQ=")
        // 1) Sign-in: discovery 404, token 200, /v1/me 200
        server.enqueue(MockResponse().setResponseCode(404))
        auth.beginSignIn(stagingInstance, "org.cyclingcommons.scout.staging://oauth/callback")
        val state = store.loadPendingPkce()!!.state

        server.enqueue(MockResponse().setResponseCode(404))
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"access_token":"cca_8Hq2","refresh_token":"ref_s1","expires_in":3600}""",
            ),
        )
        server.enqueue(
            MockResponse().setResponseCode(200).setBody("""{"id":"u_7","display_name":"Tester"}"""),
        )
        val acct = auth.completeSignIn(stagingInstance, code = "abc", state = state, null, null)
        assertEquals("Tester", acct.displayName)

        // 2) Draft upload: discovery 404, draft 201
        server.enqueue(MockResponse().setResponseCode(404))
        server.enqueue(
            MockResponse().setResponseCode(201).setBody(
                """{"id":"d_s1","status":"draft","web_url":"${stagingInstance.baseUrl}/scout/inbox#d-s1"}""",
            ),
        )
        val draft = ScoutDraftItem.PointTag(
            localId = "t_1", tag = "other", detail = null,
            atMs = 1_726_680_000_000L, lat = 50.8467, lon = 4.3525, note = null, photos = emptyList(),
        )
        val res = upload.sendDrafts(stagingInstance, listOf(draft))
        assertNull(res.error)

        // Verify headers on every request
        val discReq1 = server.takeRequest()
        assertEquals("Basic c3RhZ2luZzpzZWNyZXQ=", discReq1.getHeader("Authorization"))
        assertNull(discReq1.getHeader("X-Scout-Token"))

        server.takeRequest() // discReq2
        val tokenReq = server.takeRequest()
        assertEquals("Basic c3RhZ2luZzpzZWNyZXQ=", tokenReq.getHeader("Authorization"))
        assertNull(tokenReq.getHeader("X-Scout-Token"))

        val meReq = server.takeRequest()
        assertEquals("Basic c3RhZ2luZzpzZWNyZXQ=", meReq.getHeader("Authorization"))
        assertEquals("cca_8Hq2", meReq.getHeader("X-Scout-Token"))

        server.takeRequest() // discReq3
        val draftReq = server.takeRequest()
        assertEquals("Basic c3RhZ2luZzpzZWNyZXQ=", draftReq.getHeader("Authorization"))
        assertEquals("cca_8Hq2", draftReq.getHeader("X-Scout-Token"))
    }

    @Test
    fun stagingBasicAuth401DoesNotWipeOAuthSession() = runTest {
        val stagingInstance = instance.copy(basicAuthHeader = "Basic d3Jvbmc6cGFzcw==")
        store.saveSession(
            CcAuthSession("cca_valid", "ref_valid", System.currentTimeMillis() + 3_600_000L),
        )
        server.enqueue(MockResponse().setResponseCode(404))
        server.enqueue(
            MockResponse()
                .setResponseCode(401)
                .addHeader("WWW-Authenticate", """Basic realm="Staging Environment""""),
        )
        val draft = ScoutDraftItem.PointTag(
            localId = "t_1", tag = "other", detail = null,
            atMs = 1_726_680_000_000L, lat = 50.8467, lon = 4.3525, note = null, photos = emptyList(),
        )
        val res = upload.sendDrafts(stagingInstance, listOf(draft))
        val err = res.error as CcUploadOutcome.Failed
        assertEquals("staging_auth_failed", err.errorCode)
        // OAuth session must stay intact
        assertNotNull(store.loadSession())
    }

    @Test
    fun revokedAppInvalidGrantProducesPlainLanguageMessageAndClearsSession() = runTest {
        store.saveSession(
            CcAuthSession("acc_revoked", "ref_revoked", System.currentTimeMillis() + 3_600_000L),
        )
        server.enqueue(MockResponse().setResponseCode(404)) // discovery (sendDrafts)
        server.enqueue(
            MockResponse().setResponseCode(401).setBody("""{"error":"invalid_token"}"""),
        )
        server.enqueue(MockResponse().setResponseCode(404)) // discovery (refresh)
        server.enqueue(
            MockResponse().setResponseCode(400).setBody("""{"error":"invalid_grant"}"""),
        )
        val draft = ScoutDraftItem.PointTag(
            localId = "t_1", tag = "other", detail = null,
            atMs = 1_726_680_000_000L, lat = 50.8467, lon = 4.3525, note = null, photos = emptyList(),
        )
        val res = upload.sendDrafts(instance, listOf(draft))
        val err = res.error as CcUploadOutcome.AuthRequired
        assertFalse("Should not show raw OAuth code", err.message.contains("invalid_grant"))
        assertTrue(err.message.contains("sign in again", ignoreCase = true))
        assertNull(store.loadSession())
        assertFalse(auth.isSignedIn())
    }

    @Test
    fun photoConsent403ReturnsActionRequiredWithUrl() = runTest {
        store.saveSession(
            CcAuthSession("acc", "ref", System.currentTimeMillis() + 3_600_000L),
        )
        val baseUrl = instance.baseUrl
        server.enqueue(MockResponse().setResponseCode(404)) // fallback discovery
        server.enqueue(
            MockResponse().setResponseCode(403).setBody(
                """{"error":"photo_consent_required","message":"Agree to photo licence","url":"$baseUrl/consent/photos"}""",
            ),
        )

        val jpegFile = File(tmp.root, "p_consent.jpg").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val photo = RidePhoto(
            id = "p_1", fileName = "p_1.jpg", file = jpegFile,
            capturedAtMs = 1_726_680_000_000L, lat = 50.8, lon = 4.3, accuracyM = null,
        )
        val draft = ScoutDraftItem.PhotoOnly("photo_p_1", photo.capturedAtMs, 50.8, 4.3, null, null, listOf(photo))
        val res = upload.sendDrafts(instance, listOf(draft))
        val err = res.error as CcUploadOutcome.ActionRequired
        assertEquals("photo_consent_required", err.errorCode)
        assertEquals("$baseUrl/consent/photos", err.actionUrl)
    }

    private class InMemoryTokenStore : CcTokenStore {
        private var session: CcAuthSession? = null
        private var pkce: PendingPkce? = null
        override fun loadSession(): CcAuthSession? = session
        override fun saveSession(session: CcAuthSession) { this.session = session }
        override fun clearSession() { this.session = null }
        override fun loadPendingPkce(): PendingPkce? = pkce
        override fun savePendingPkce(pkce: PendingPkce) { this.pkce = pkce }
        override fun clearPendingPkce() { this.pkce = null }
    }
}
