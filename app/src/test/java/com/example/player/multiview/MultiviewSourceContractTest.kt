package com.example.player.multiview

import android.net.Uri
import com.example.data.model.MediaItem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MultiviewSourceContractTest {
    @Test
    fun registryReportsOnlyRegisteredSourceKinds() {
        val registry = MultiviewSourceRegistry(listOf(GoogleDriveMultiviewAdapter(), LocalFileMultiviewAdapter(), TelegramMultiviewAdapter()))
        assertTrue(registry.supports(MultiviewSourceKind.GOOGLE_DRIVE))
        assertTrue(registry.supports(MultiviewSourceKind.LOCAL_FILE))
        assertTrue(registry.supports(MultiviewSourceKind.TELEGRAM))
    }

    @Test
    fun registryReturnsFailureForAnUnregisteredAdapter() = runBlocking {
        val result = MultiviewSourceRegistry(emptyList()).resolve(
            MultiviewSourceRequest(kind = MultiviewSourceKind.TELEGRAM)
        )
        assertTrue(result is MultiviewResolveResult.Failure)
        assertTrue((result as MultiviewResolveResult.Failure).reason.contains("belum tersedia"))
    }

    @Test
    fun registryPreservesCoroutineCancellation() = runBlocking {
        val adapter = object : MultiviewSourceAdapter {
            override val kind = MultiviewSourceKind.CLOUDSTREAM
            override suspend fun resolve(request: MultiviewSourceRequest): MultiviewResolveResult {
                throw CancellationException("cancelled by caller")
            }
        }
        try {
            MultiviewSourceRegistry(listOf(adapter)).resolve(
                MultiviewSourceRequest(kind = MultiviewSourceKind.CLOUDSTREAM)
            )
            throw AssertionError("Cancellation must propagate to the caller")
        } catch (expected: CancellationException) {
            assertEquals("cancelled by caller", expected.message)
        }
    }

    @Test
    fun googleDriveAdapterAcceptsDriveLinksAndRejectsUnrelatedHosts() = runBlocking {
        val adapter = GoogleDriveMultiviewAdapter()
        val valid = adapter.resolve(MultiviewSourceRequest(
            kind = MultiviewSourceKind.GOOGLE_DRIVE,
            uri = Uri.parse("https://drive.google.com/file/d/example/view")
        ))
        val invalid = adapter.resolve(MultiviewSourceRequest(
            kind = MultiviewSourceKind.GOOGLE_DRIVE,
            uri = Uri.parse("https://example.com/video.mp4")
        ))
        assertTrue(valid is MultiviewResolveResult.Success)
        val resolved = (valid as MultiviewResolveResult.Success).source
        assertEquals(MultiviewSourceKind.GOOGLE_DRIVE, resolved.sourceKind)
        assertEquals(
            "https://drive.usercontent.google.com/download?id=example&export=download&confirm=t",
            resolved.uri.toString()
        )
        assertTrue(invalid is MultiviewResolveResult.Failure)

        val photo = adapter.resolve(MultiviewSourceRequest(
            kind = MultiviewSourceKind.GOOGLE_DRIVE,
            mediaItem = MediaItem(
                id = "drive-photo", profileId = "profile", title = "Foto NSiO",
                url = "https://drive.google.com/file/d/photo-id/view",
                type = "PHOTO", sourceType = "DRIVE"
            )
        ))
        assertTrue(photo is MultiviewResolveResult.Success)
        assertTrue((photo as MultiviewResolveResult.Success).source.isImage)
    }

    @Test
    fun localAdapterPreservesContentUriInsteadOfConvertingToAFilePath() = runBlocking {
        val uri = Uri.parse("content://com.example.provider/video/123")
        val result = LocalFileMultiviewAdapter().resolve(
            MultiviewSourceRequest(kind = MultiviewSourceKind.LOCAL_FILE, uri = uri)
        )
        assertTrue(result is MultiviewResolveResult.Success)
        assertEquals(uri, (result as MultiviewResolveResult.Success).source.uri)

        val photoItem = MediaItem(
            id = "local-photo", profileId = "profile", title = "Foto lokal",
            url = uri.toString(), type = "PHOTO", sourceType = "FILE"
        )
        val photo = LocalFileMultiviewAdapter().resolve(MultiviewSourceRequest(
            kind = MultiviewSourceKind.LOCAL_FILE, uri = uri, mediaItem = photoItem
        ))
        assertTrue(photo is MultiviewResolveResult.Success)
        assertTrue((photo as MultiviewResolveResult.Success).source.isImage)
    }

    @Test
    fun telegramAdapterUsesCanonicalTdlibMediaUriAndRejectsNonVideoItems() = runBlocking {
        val adapter = TelegramMultiviewAdapter()
        val video = MediaItem(
            id = "telegram-video",
            profileId = "profile",
            title = "Video Telegram",
            url = "https://expired-cdn.example/video.mp4",
            type = "VIDEO",
            sourceType = "TELEGRAM",
            extraInfo = "chatId=-100123&messageId=456&fileId=789&mimeType=video/mp4"
        )
        val resolved = adapter.resolve(
            MultiviewSourceRequest(kind = MultiviewSourceKind.TELEGRAM, mediaItem = video)
        )
        assertTrue(resolved is MultiviewResolveResult.Success)
        val source = (resolved as MultiviewResolveResult.Success).source
        assertEquals(MultiviewSourceKind.TELEGRAM, source.sourceKind)
        assertEquals("telegram://media/-100123/456/789.mp4", source.uri.toString())
        assertEquals("video/mp4", source.mimeType)

        val photo = adapter.resolve(
            MultiviewSourceRequest(
                kind = MultiviewSourceKind.TELEGRAM,
                mediaItem = video.copy(type = "PHOTO")
            )
        )
        assertTrue(photo is MultiviewResolveResult.Failure)
    }

    @Test
    fun cloudStreamAdapterRejectsNonPluginMedia() = runBlocking {
        val adapter = CloudStreamMultiviewAdapter {
            MultiviewResolveResult.Failure("should not be called")
        }
        val result = adapter.resolve(MultiviewSourceRequest(
            kind = MultiviewSourceKind.CLOUDSTREAM,
            mediaItem = MediaItem(
                id = "local",
                profileId = "profile",
                title = "Local video",
                url = "content://media/video/1",
                sourceType = "FILE"
            )
        ))
        assertTrue(result is MultiviewResolveResult.Failure)
        assertTrue((result as MultiviewResolveResult.Failure).reason.contains("bukan konten CloudStream"))
    }
}

