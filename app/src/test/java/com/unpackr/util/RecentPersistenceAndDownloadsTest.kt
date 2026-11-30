package com.unpackr.util

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.unpackr.engine.model.ExtractedFile
import com.unpackr.engine.model.ExtractionOptions
import com.unpackr.ui.viewmodel.RecentFirmwareItem
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class RecentPersistenceAndDownloadsTest {

    @Test
    fun recentItemsSerializeAndDeserializeRoundTrip() {
        val items = listOf(
            RecentFirmwareItem(
                name = "miui_ROCKIDGlobal_OS1.0.7.0.ULUIDXM.zip",
                uriString = "https://bigota.d.miui.com/OS1.0.7.0.ULUIDXM/miui_ROCKIDGlobal_OS1.0.7.0.ULUIDXM_71390f0723_14.0.zip",
                sizeBytes = 3_899_499_384L,
                detectedFormat = "Android OTA Zip (A/B Payload)"
            ),
            RecentFirmwareItem(
                name = "boot \"custom\" \\ test.img",
                uriString = "content://com.android.externalstorage.documents/document/primary%3ADownload%2Fboot.img",
                sizeBytes = 67_108_864L,
                detectedFormat = "Android Sparse Image"
            )
        )

        val json = RecentItemsSerializer.serialize(items)
        val restored = RecentItemsSerializer.deserialize(json)

        assertEquals(items, restored)
        assertTrue(RecentItemsSerializer.deserialize("").isEmpty())
        assertTrue(RecentItemsSerializer.deserialize("not-valid-json").isEmpty())
    }

    @Test
    fun unpackrPreferencesPersistRecentsAndOptionsAcrossSessions() = runBlocking {
        val tempDir = File(System.getProperty("java.io.tmpdir"), "unpackr_prefs_test_${System.currentTimeMillis()}").apply { mkdirs() }
        val prefsFile = File(tempDir, "unpackr_prefs.preferences_pb")

        val expectedItems = listOf(
            RecentFirmwareItem(
                name = "ota.zip",
                uriString = "/sdcard/Download/Unpackr/ota.zip",
                sizeBytes = 1_234_567_890L,
                detectedFormat = "Android OTA Zip (A/B Payload)"
            )
        )
        val expectedOptions = ExtractionOptions(
            verifyHashes = false,
            strictMode = true,
            sanityCheck = false,
            convertSparseToRaw = true,
            parallelism = 6
        )

        val writerJob = SupervisorJob()
        val writerScope = CoroutineScope(writerJob + Dispatchers.IO)
        val writerStore = PreferenceDataStoreFactory.create(scope = writerScope) { prefsFile }
        val writerPrefs = UnpackrPreferences(writerStore)
        writerPrefs.saveRecentItems(expectedItems)
        writerPrefs.saveExtractionOptions(expectedOptions)
        writerJob.cancelAndJoin()

        val readerJob = SupervisorJob()
        val readerScope = CoroutineScope(readerJob + Dispatchers.IO)
        try {
            // Simulate reading from the persisted file after app restart
            val readerStore = PreferenceDataStoreFactory.create(scope = readerScope) { prefsFile }
            val readerPrefs = UnpackrPreferences(readerStore)
            assertEquals(expectedItems, readerPrefs.loadRecentItems())
            assertEquals(expectedOptions, readerPrefs.loadExtractionOptions())

            readerPrefs.clearRecentItems()
            assertTrue(readerPrefs.loadRecentItems().isEmpty())
        } finally {
            readerJob.cancelAndJoin()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun extractedFileExposesDisplayPathAndOptionalContentUri() {
        val publicFile = File("/sdcard/Download/Unpackr/boot.img")
        val defaultExtracted = ExtractedFile(
            partitionName = "boot.img",
            file = publicFile,
            sizeBytes = 67_108_864L,
            sha256 = "abc123"
        )
        assertNull(defaultExtracted.contentUri)
        assertEquals(publicFile.absolutePath, defaultExtracted.displayPath)

        val exported = defaultExtracted.copy(
            contentUri = "content://media/external/downloads/42",
            displayPath = "/sdcard/Download/Unpackr/boot.img"
        )
        assertEquals("content://media/external/downloads/42", exported.contentUri)
        assertEquals("/sdcard/Download/Unpackr/boot.img", exported.displayPath)
    }

    @Test
    fun buildArchiveFolderNameStripsExtensionsAndSanitizes() {
        assertEquals(
            "miui_ROCKIDGlobal_OS1.0.7.0.ULUIDXM_71390f0723_14.0",
            PublicDownloadsHelper.buildArchiveFolderName("miui_ROCKIDGlobal_OS1.0.7.0.ULUIDXM_71390f0723_14.0.zip")
        )
        assertEquals(
            "AP_S918BXXU1AWC8",
            PublicDownloadsHelper.buildArchiveFolderName("AP_S918BXXU1AWC8.tar.md5")
        )
        assertEquals(
            "fastboot_rom",
            PublicDownloadsHelper.buildArchiveFolderName("https://cdn.example.com/roms/fastboot_rom.tgz?token=123")
        )
        assertEquals(
            "payload",
            PublicDownloadsHelper.buildArchiveFolderName("payload.bin")
        )
        assertEquals(
            "bad_name_test",
            PublicDownloadsHelper.buildArchiveFolderName("bad:name*test.zip")
        )
        assertEquals(
            "extracted",
            PublicDownloadsHelper.buildArchiveFolderName("   ")
        )
    }

    @Test
    fun fastestServerResolverBuildsXiaomiMirrorsPreservingPath() {
        val original = "https://bigota.d.miui.com/OS1.0.7.0.ULUIDXM/miui_ROCKIDGlobal_OS1.0.7.0.ULUIDXM_71390f0723_14.0.zip"
        val candidates = com.unpackr.engine.source.FastestServerResolver.buildCandidateUrls(original)
        assertTrue(candidates.contains(original))
        assertTrue(candidates.any { it.startsWith("https://cdnorg.d.miui.com/OS1.0.7.0.ULUIDXM/") })
        assertTrue(candidates.any { it.startsWith("https://hugeota.d.miui.com/OS1.0.7.0.ULUIDXM/") })

        val other = "https://example.com/firmware.zip"
        assertEquals(listOf(other), com.unpackr.engine.source.FastestServerResolver.buildCandidateUrls(other))
    }

    @Test
    fun googleDriveResolverExtractsIdsAndConfirmationForm() {
        val gdrive = com.unpackr.engine.source.GoogleDriveResolver
        assertTrue(gdrive.isGoogleDriveUrl("https://drive.google.com/file/d/1AbCdEfGhIjKlMnOpQrStUvWxYz_01234/view?usp=sharing"))
        assertTrue(gdrive.isGoogleDriveUrl("https://drive.usercontent.google.com/download?id=1AbCdEf&export=download"))

        assertEquals(
            "1AbCdEfGhIjKlMnOpQrStUvWxYz_01234",
            gdrive.extractFileId("https://drive.google.com/file/d/1AbCdEfGhIjKlMnOpQrStUvWxYz_01234/view?usp=sharing")
        )
        assertEquals(
            "9XyZ_test-ID",
            gdrive.extractFileId("https://drive.google.com/open?id=9XyZ_test-ID")
        )
        assertEquals(
            "9XyZ_test-ID",
            gdrive.extractFileId("https://drive.usercontent.google.com/download?id=9XyZ_test-ID&export=download&confirm=t")
        )

        val folderResult = runCatching {
            gdrive.extractFileId("https://drive.google.com/drive/folders/1AbCdEfGhIjKl")
        }
        assertTrue(folderResult.isFailure)

        val sampleHtml = """
            <html><body>
            <form id="download-form" action="https://drive.usercontent.google.com/download" method="get">
              <input type="hidden" name="id" value="1AbCdEf">
              <input type="hidden" name="export" value="download">
              <input type="hidden" name="confirm" value="t">
              <input type="hidden" value="abc-uuid-123" name="uuid">
            </form>
            </body></html>
        """.trimIndent()
        val confirmedUrl = gdrive.extractConfirmationFormUrl(sampleHtml, "https://drive.usercontent.google.com/download")
        assertEquals(
            "https://drive.usercontent.google.com/download?id=1AbCdEf&export=download&confirm=t&uuid=abc-uuid-123",
            confirmedUrl
        )

        assertEquals(
            "ota v2.zip",
            gdrive.parseContentDispositionFileName("attachment;filename=\"ota.zip\";filename*=UTF-8''ota%20v2.zip")
        )
        assertEquals(
            "miui_test.zip",
            gdrive.parseContentDispositionFileName("attachment; filename=\"miui_test.zip\"")
        )
    }
}
