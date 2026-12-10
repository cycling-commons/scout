package org.cyclingcommons.scout.recording

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.time.Instant
import java.util.zip.ZipFile

class RidePhotoStoreTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun saveListAndDeleteCompanion() {
        val fit = tmp.newFile("scout-20260918-214400.fit")
        fit.writeText("fit")
        val first = RidePhotoStore.addPreparedJpeg(
            fitFile = fit,
            jpegBytes = byteArrayOf(0xFF.toByte(), 0xD8.toByte()),
            capturedAtMs = 1_726_680_000_000L,
            lat = 52.0016,
            lon = 4.0024,
            accuracyM = 4.2,
            caption = "closure sign",
        )
        assertEquals("p_001", first.id)
        assertEquals("p_001.jpg", first.fileName)
        assertTrue(first.file.isFile)

        val second = RidePhotoStore.addPreparedJpeg(
            fitFile = fit,
            jpegBytes = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0x01),
            capturedAtMs = 1_726_680_001_000L,
            lat = null,
            lon = null,
            accuracyM = null,
            caption = "  trimmed  ",
        )
        assertEquals("p_002", second.id)
        assertEquals("trimmed", second.caption)

        val listed = RidePhotoStore.list(fit)
        assertEquals(2, listed.size)
        assertEquals(52.0016, listed[0].lat)
        assertEquals("trimmed", listed[1].caption)
        val bundled = RideFiles.toRideFile(fit)
        assertEquals(2, bundled.photoCount)
        assertEquals("scout-20260918-214400.zip", bundled.name)

        assertTrue(RidePhotoStore.deleteCompanion(fit))
        assertEquals(0, RidePhotoStore.count(fit))
        assertTrue(fit.isFile)
        assertEquals("scout-20260918-214400.fit", RideFiles.toRideFile(fit).name)
    }

    @Test
    fun captionIsCappedAtBundleLimit() {
        val fit = tmp.newFile("scout-cap.fit")
        val photo = RidePhotoStore.addPreparedJpeg(
            fitFile = fit,
            jpegBytes = byteArrayOf(1),
            capturedAtMs = 1L,
            lat = null,
            lon = null,
            accuracyM = null,
            caption = "x".repeat(600),
        )
        assertEquals(200, RidePhotoStore.CAPTION_MAX)
        assertEquals(300, RidePhotoStore.NOTE_MAX)
        assertEquals(300, photo.note.length)
        assertEquals(200, RideZipPackager.bundleNote(photo).length)
    }

    @Test
    fun deleteRideRemovesFitAndPhotos() {
        val fit = tmp.newFile("scout-del.fit")
        RidePhotoStore.addPreparedJpeg(
            fitFile = fit,
            jpegBytes = byteArrayOf(1),
            capturedAtMs = 1L,
            lat = 1.0,
            lon = 2.0,
            accuracyM = 3.0,
            caption = "a",
        )
        val ride = RideFiles.toRideFile(fit)
        assertEquals(1, ride.photoCount)
        assertTrue(RideFiles.delete(ride))
        assertFalse(fit.exists())
        assertFalse(RidePhotoStore.companionDir(fit).exists())
    }

    @Test
    fun zipIsScoutBundleWithRideFitAndScoutJson() {
        val fit = tmp.newFile("scout-zip.fit")
        fit.writeText("FITBYTES")
        val atMs = Instant.parse("2026-09-12T14:46:33Z").toEpochMilli()
        RidePhotoStore.addPreparedJpeg(
            fitFile = fit,
            jpegBytes = byteArrayOf(9, 8, 7),
            capturedAtMs = atMs,
            lat = 51.0,
            lon = 4.0,
            accuracyM = 5.0,
            caption = "view",
        )
        val zipFile = File(tmp.root, "out.zip")
        RideZipPackager.pack(fit, zipFile)
        assertTrue(RideZipPackager.needsZip(fit))

        ZipFile(zipFile).use { zip ->
            val names = zip.entries().toList().map { it.name }.toSet()
            assertEquals(
                setOf(
                    "ride.fit",
                    "scout.json",
                    "photos.json",
                    "photos/20260912T144633Z-1.jpg",
                ),
                names,
            )
            zip.getInputStream(zip.getEntry("ride.fit")).use {
                assertEquals("FITBYTES", it.readBytes().toString(Charsets.UTF_8))
            }
            val manifest = zip.getInputStream(zip.getEntry("scout.json")).use {
                it.readBytes().toString(Charsets.UTF_8)
            }
            val json = JSONObject(manifest)
            assertEquals("scout-bundle", json.getString("format"))
            assertEquals(1, json.getInt("version"))
            assertEquals("ride.fit", json.getString("fit"))
            val tag = json.getJSONArray("tags").getJSONObject(0)
            assertEquals("2026-09-12T14:46:33Z", tag.getString("at"))
            assertEquals("view", tag.getString("note"))
            assertEquals("photos/20260912T144633Z-1.jpg", tag.getJSONArray("photos").getString(0))
            assertFalse(tag.has("n"))
        }
    }

    @Test
    fun twoPhotosInTheSameSecondShareOneTag() {
        val fit = tmp.newFile("scout-same-sec.fit")
        fit.writeText("x")
        val atMs = Instant.parse("2026-09-12T14:46:33Z").toEpochMilli()
        RidePhotoStore.addPreparedJpeg(
            fitFile = fit,
            jpegBytes = byteArrayOf(1),
            capturedAtMs = atMs,
            lat = null,
            lon = null,
            accuracyM = null,
            caption = "first",
        )
        RidePhotoStore.addPreparedJpeg(
            fitFile = fit,
            jpegBytes = byteArrayOf(2),
            capturedAtMs = atMs + 400,
            lat = null,
            lon = null,
            accuracyM = null,
            caption = "second",
        )
        val zipFile = File(tmp.root, "same.zip")
        RideZipPackager.pack(fit, zipFile)
        ZipFile(zipFile).use { zip ->
            val json = JSONObject(
                zip.getInputStream(zip.getEntry("scout.json")).use {
                    it.readBytes().toString(Charsets.UTF_8)
                },
            )
            val tags = json.getJSONArray("tags")
            assertEquals(1, tags.length())
            val photos = tags.getJSONObject(0).getJSONArray("photos")
            assertEquals(2, photos.length())
            assertEquals("photos/20260912T144633Z-1.jpg", photos.getString(0))
            assertEquals("photos/20260912T144633Z-2.jpg", photos.getString(1))
            assertEquals("first", tags.getJSONObject(0).getString("note"))
        }
    }

    @Test
    fun ridesWithoutPhotosDoNotNeedZip() {
        val fit = tmp.newFile("scout-plain.fit")
        fit.writeText("x")
        assertFalse(RideZipPackager.needsZip(fit))
    }

    @Test
    fun sampleSizeHalvesUntilMaxEdge() {
        assertEquals(1, RideImagePrep.sampleSize(1024, 768, 2048))
        assertEquals(2, RideImagePrep.sampleSize(4096, 3072, 2048))
        assertEquals(4, RideImagePrep.sampleSize(8192, 6144, 2048))
        assertFalse(RideImagePrep.isValidGpsCoord(0.0, 0.0))
        assertTrue(RideImagePrep.isValidGpsCoord(50.8467, 4.3525))
    }

    @Test
    fun bearingTitleNoteAndEditingPersist() {
        val dir = tmp.newFolder("standalone-photos")
        val saved = RidePhotoStore.addPreparedJpegToDir(
            dir = dir,
            jpegBytes = byteArrayOf(0xFF.toByte(), 0xD8.toByte()),
            capturedAtMs = 1_726_680_000_000L,
            lat = 52.1,
            lon = 4.3,
            accuracyM = 3.5,
            bearingDeg = 405.5,
            title = "  Bridge detour  ",
            note = "  Use north ramp  ",
        )
        assertEquals(45.5, saved.bearingDeg!!, 1e-6)
        assertEquals("Bridge detour", saved.title)
        assertEquals("Use north ramp", saved.note)

        val reloaded = RidePhotoStore.listInDir(dir)
        assertEquals(1, reloaded.size)
        assertEquals(45.5, reloaded[0].bearingDeg!!, 1e-6)
        assertEquals("Bridge detour", reloaded[0].title)
        assertEquals("Use north ramp", reloaded[0].note)

        val edited = RidePhotoStore.updateMetaInDir(
            dir = dir,
            photoId = saved.id,
            title = "t".repeat(150),
            note = "n".repeat(600),
        )
        assertEquals(RidePhotoStore.TITLE_MAX, edited!!.title.length)
        assertEquals(RidePhotoStore.NOTE_MAX, edited.note.length)

        assertTrue(RidePhotoStore.deletePhotoInDir(dir, saved.id))
        assertEquals(0, RidePhotoStore.countInDir(dir))
    }

    @Test
    fun legacyCaptionManifestParsesIntoNote() {
        val dir = tmp.newFolder("legacy-photos")
        File(dir, "p_001.jpg").writeBytes(byteArrayOf(1))
        val legacyJson = """{"photos":[{"id":"p_001","file":"p_001.jpg","capturedAtMs":1000,"caption":"old note"}]}"""
        val parsed = RidePhotoStore.parseManifest(legacyJson, dir)
        assertEquals(1, parsed.size)
        assertEquals("", parsed[0].title)
        assertEquals("old note", parsed[0].note)
        assertEquals("old note", parsed[0].caption)
        assertEquals(null, parsed[0].bearingDeg)
    }

    @Test
    fun bundleNoteCombinesTitleAndNote() {
        val fit = tmp.newFile("scout-title-note.fit")
        fit.writeText("FIT")
        val atMs = Instant.parse("2026-09-12T14:46:33Z").toEpochMilli()
        RidePhotoStore.addPreparedJpeg(
            fitFile = fit,
            jpegBytes = byteArrayOf(1, 2, 3),
            capturedAtMs = atMs,
            lat = 52.0,
            lon = 4.0,
            accuracyM = 4.0,
            bearingDeg = 180.0,
            title = "Cobbles",
            note = "Starts after the bridge",
        )
        val zipFile = File(tmp.root, "title-note.zip")
        RideZipPackager.pack(fit, zipFile)
        ZipFile(zipFile).use { zip ->
            val json = JSONObject(
                zip.getInputStream(zip.getEntry("scout.json")).use {
                    it.readBytes().toString(Charsets.UTF_8)
                },
            )
            assertEquals("Cobbles — Starts after the bridge", json.getJSONArray("tags").getJSONObject(0).getString("note"))
        }
    }

    @Test
    fun packPhotosExportsManifestWithBearingTitleAndNote() {
        val dir = tmp.newFolder("export-photos")
        val photo = RidePhotoStore.addPreparedJpegToDir(
            dir = dir,
            jpegBytes = byteArrayOf(7, 8, 9),
            capturedAtMs = Instant.parse("2026-09-12T14:46:33Z").toEpochMilli(),
            lat = 52.0016,
            lon = 4.0024,
            accuracyM = 4.5,
            bearingDeg = 142.0,
            title = "Roadworks",
            note = "Cycle path closed",
        )
        val zipFile = File(tmp.root, "standalone-export.zip")
        RideZipPackager.packPhotos(listOf(photo), zipFile)
        ZipFile(zipFile).use { zip ->
            val names = zip.entries().toList().map { it.name }.toSet()
            assertEquals(setOf("photos.json", "photos/p_001.jpg"), names)
            val manifest = zip.getInputStream(zip.getEntry("photos.json")).use {
                it.readBytes().toString(Charsets.UTF_8)
            }
            val item = JSONObject(manifest).getJSONArray("photos").getJSONObject(0)
            assertEquals(142.0, item.getDouble("bearingDeg"), 1e-6)
            assertEquals("Roadworks", item.getString("title"))
            assertEquals("Cycle path closed", item.getString("note"))
        }
    }

    @Test
    fun prepareJpegForStorageKeepsOriginalJpegBytesVerbatim() {
        val original = byteArrayOf(
            0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE1.toByte(),
            0x00, 0x0A, 'E'.code.toByte(), 'x'.code.toByte(), 'i'.code.toByte(), 'f'.code.toByte(),
            0x00, 0x00, 0xFF.toByte(), 0xD9.toByte(),
        )
        val file = tmp.newFile("orig.jpg")
        file.writeBytes(original)

        assertTrue(RideImagePrep.isJpegFile(file))
        val out = RideImagePrep.prepareJpegForStorage(file)
        assertEquals(original.toList(), out.toList())
    }

    @Test
    fun exifDmsAndDateTimeHelpersRoundTrip() {
        assertEquals("52/1,5/1,265200/10000", RideImagePrep.formatExifDms(52.0907))
        val ms = Instant.parse("2026-09-12T14:46:33Z").toEpochMilli()
        val (dt, offset) = RideImagePrep.formatExifDateTime(ms, java.time.ZoneOffset.UTC)
        assertEquals("2026:09:12 14:46:33", dt)
        assertEquals("+00:00", offset)
        assertEquals(ms, RideImagePrep.parseExifDateTimeMs(dt, offset))
        assertEquals(
            Instant.parse("2026-09-12T12:46:33Z").toEpochMilli(),
            RideImagePrep.parseExifDateTimeMs("2026:09:12 14:46:33", "+02:00"),
        )
    }
}
