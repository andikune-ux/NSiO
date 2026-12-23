package com.example.embedded.modules.ddtv.server

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.security.KeyPairGenerator
import java.security.Signature

class DdtvProtocolTest {
    private val aesKey = ByteArray(32) { (it + 3).toByte() }

    @Test
    fun aesCbcEnvelopePrefixesTheSixteenByteIv() {
        val iv = ByteArray(16) { (it * 7).toByte() }
        val plain = """{"method":"categories","lang":"id"}"""
        val encoded = DdtvProtocolCodec.encryptPayload(plain, aesKey, iv)
        val raw = DdtvBase64.decode(encoded)

        assertTrue(raw.copyOfRange(0, 16).contentEquals(iv))
        assertEquals(plain, DdtvProtocolCodec.decryptPayload(encoded, aesKey))
    }

    @Test
    fun signedResponseIsDecryptedAndVerifiedWithRsaSha256() {
        val pair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val plain = """{"categories":[{"id":1}]}"""
        val iv = ByteArray(16) { it.toByte() }
        val encrypted = DdtvProtocolCodec.encryptPayload(plain, aesKey, iv)
        val signer = Signature.getInstance("SHA256withRSA").apply {
            initSign(pair.private)
            update(plain.toByteArray(Charsets.UTF_8))
        }
        val response = JSONObject()
            .put("code", 200)
            .put("data", encrypted)
            .put("s", DdtvBase64.encode(signer.sign()))

        val decoded = DdtvProtocolCodec.decodeResponse(response, aesKey, pair.public) as JSONObject
        assertTrue(decoded.getJSONArray("categories").getJSONObject(0).getInt("id") == 1)
    }

    @Test
    fun invalidRsaSignatureIsRejected() {
        val pair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val plain = """{"ok":true}"""
        val encrypted = DdtvProtocolCodec.encryptPayload(plain, aesKey, ByteArray(16))
        val response = JSONObject()
            .put("code", 0)
            .put("data", encrypted)
            .put("s", DdtvBase64.encode(ByteArray(256)))

        var rejected = false
        try {
            DdtvProtocolCodec.decodeResponse(response, aesKey, pair.public)
        } catch (_: IOException) {
            rejected = true
        }
        assertTrue(rejected)
    }

    @Test
    fun categoryParserPreservesServerCategoryIdsAndVideoType() {
        val category = DdtvCategory.fromJson(
            JSONObject()
                .put("id", "film")
                .put("name", "Film")
                .put("video_type", 1)
                .put("category_id", JSONArray().put(12).put(18))
        )

        assertEquals("film", category.id)
        assertEquals("Film", category.name)
        assertEquals(1, category.videoType)
        assertTrue(category.related)
        assertEquals(12, category.categoryIds().getInt(0))
        assertEquals(18, category.categoryIds().getInt(1))
    }

    @Test
    fun categoryParserSupportsAlternateAndNestedDisplayNames() {
        val camelCase = DdtvCategory.fromJson(
            JSONObject().put("id", "movies").put("typeName", "Film")
        )
        val nested = DdtvCategory.fromJson(
            JSONObject().put("id", "series").put("category", JSONObject().put("display_name", "Serial"))
        )
        val dynamic = DdtvCategory.fromJson(
            JSONObject().put("id", "documentary").put("category_title", "Dokumenter")
        )

        assertEquals("Film", camelCase.name)
        assertEquals("Serial", nested.name)
        assertEquals("Dokumenter", dynamic.name)
    }

    @Test
    fun categoryParserUsesDistinctFallbackWhenServerOmitsName() {
        val first = DdtvCategory.fromJson(
            JSONObject().put("id", "12").put("video_type", 1)
        )
        val second = DdtvCategory.fromJson(
            JSONObject().put("id", "18").put("video_type", 1)
        )

        assertEquals("Kategori 12", first.name)
        assertEquals("Kategori 18", second.name)
        assertFalse(first.name == second.name)
    }

    @Test
    fun encryptedApiResponseRequiresRsaSignature() {
        val pair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val encrypted = DdtvProtocolCodec.encryptPayload(
            """{"ok":true}""",
            aesKey,
            ByteArray(16) { it.toByte() }
        )
        val response = JSONObject().put("code", 200).put("data", encrypted)

        var rejected = false
        try {
            DdtvProtocolCodec.decodeResponse(
                response,
                aesKey,
                pair.public,
                requireSignature = true
            )
        } catch (_: IOException) {
            rejected = true
        }
        assertTrue(rejected)
    }

    @Test
    fun streamResolverUsesExactPlaybackUrlReturnedByServer() {
        val streams = DdtvStreamResolver.resolve(
            JSONObject().put("code", "movie_123"),
            JSONObject()
                .put("sig", "signature-token")
                .put("data", JSONObject().put("play_url", "https://media.example.test/live/master.m3u8?token=abc"))
        )

        assertEquals(1, streams.size)
        assertEquals("https://media.example.test/live/master.m3u8?token=abc", streams.first().url)
        assertEquals("hls", streams.first().manifestType)
        assertEquals("okhttp/4.12.0", streams.first().headers["User-Agent"])
        assertEquals("signature-token", streams.first().headers["Authorization"])
    }

    @Test
    fun streamResolverAddsSignedMirrorsAfterTheExactServerUrl() {
        val signature = fakeSig("movie_123")
        val streams = DdtvStreamResolver.resolve(
            JSONObject()
                .put("code", "movie_123")
                .put("domain", "v8.ddtvhd.com"),
            JSONObject()
                .put("sig", signature)
                .put("data", JSONObject().put("play_url", "https://v8.ddtvhd.com/movie_123/index.m3u8"))
        )

        assertEquals("https://v8.ddtvhd.com/movie_123/index.m3u8", streams.first().url)
        assertTrue(streams.size > 1)
        assertTrue(streams.all { it.manifestType == "hls" })
        assertTrue(streams.all { it.headers["Authorization"] == signature })
    }

    @Test
    fun streamResolverSupportsNestedUrlArraysAndProgressiveMedia() {
        val streams = DdtvStreamResolver.resolve(
            JSONObject(),
            JSONObject().put(
                "sources",
                JSONArray().put(JSONObject().put("url", "https://cdn.example.test/movie.mp4?auth=xyz"))
            )
        )

        assertEquals(1, streams.size)
        assertEquals("https://cdn.example.test/movie.mp4?auth=xyz", streams.first().url)
        assertEquals("progressive", streams.first().manifestType)
    }

    @Test
    fun streamResolverExtractsUrlsFromMacCmsVodPlayUrlStrings() {
        val streams = DdtvStreamResolver.resolve(
            JSONObject(),
            JSONObject().put(
                "data",
                JSONObject().put(
                    "vod_play_url",
                    "Main\$https://cdn.example.test/video/master.m3u8?token=abc#Backup\$https://backup.example.test/video.mp4"
                )
            )
        )

        assertEquals(2, streams.size)
        assertEquals("https://cdn.example.test/video/master.m3u8?token=abc", streams[0].url)
        assertEquals("hls", streams[0].manifestType)
        assertEquals("https://backup.example.test/video.mp4", streams[1].url)
        assertEquals("progressive", streams[1].manifestType)
    }

    @Test
    fun streamResolverBuildsSignedPlaylistFromDetailToken() {
        val sig = fakeSig("YMDS-290")
        val streams = DdtvStreamResolver.resolve(
            JSONObject()
                .put("code", "YMDS-290")
                .put("domain", "v8.ddtvhd.com"),
            JSONObject()
                .put("code", "YMDS-290")
                .put("sig", sig)
        )

        assertTrue(streams.isNotEmpty())
        assertEquals("https://v8.ddtvhd.com/YMDS-290/index.m3u8", streams.first().url)
        assertEquals("hls", streams.first().manifestType)
        assertEquals("okhttp/4.12.0", streams.first().headers["User-Agent"])
        assertEquals(sig, streams.first().headers["Authorization"])
    }

    @Test
    fun streamResolverUsesVideoCodeAndMirrorsWhenHostIsStale() {
        val streams = DdtvStreamResolver.resolve(
            JSONObject()
                .put("code", "FC2PPV-4899471")
                .put("domain", "www.dead-domain.example"),
            JSONObject().put("sig", "signature-token")
        )

        assertTrue(streams.any { it.url == "https://v8.ddtvhd.com/FC2PPV-4899471/index.m3u8" })
        assertTrue(streams.all { it.manifestType == "hls" })
    }

    @Test
    fun streamResolverRejectsUnsafePlaylistPath() {
        var rejected = false
        try {
            DdtvStreamResolver.resolve(
                JSONObject().put("code", "movie_123").put("domain", "media.example.test"),
                JSONObject().put("sig", fakeSig("../etc/passwd"))
            )
        } catch (_: IOException) {
            rejected = true
        }
        assertTrue(rejected)
    }

    @Test
    fun contentFieldsBuildsDdtvCoverUrlsFromFlags() {
        val video = JSONObject()
            .put("code", "STARS-822")
            .put("domain", "v9.ddtvhd.com")
            .put("cover_full", true)
            .put("cover_thumb", true)
            .put("highlights", true)

        // Grids request one source and get the small thumb; detail/playback
        // pass the detail payload as a second source and get the full cover.
        assertEquals(
            "https://v9.ddtvhd.com/STARS-822/cover_thumb.jpg",
            DdtvContentFields.imageUrl(video)
        )
        assertEquals(
            "https://v9.ddtvhd.com/STARS-822/cover_full.jpg",
            DdtvContentFields.imageUrl(video, JSONObject())
        )
    }

    @Test
    fun contentFieldsUsesHighlightsCoverAndLocalizedTitle() {
        val video = JSONObject()
            .put("code", "YMDS-290")
            .put("domain", "v8.ddtvhd.com")
            .put("highlights", true)
            .put(
                "titles",
                JSONArray().put(JSONObject().put("lang", "id").put("title", "Judul Indonesia"))
            )

        assertEquals("Judul Indonesia", DdtvContentFields.title(video))
        assertEquals(
            "https://v8.ddtvhd.com/YMDS-290/highlights_cover.jpg",
            DdtvContentFields.imageUrl(video, JSONObject())
        )
    }

    @Test
    fun contentFieldsReadsActressNamesFromObjects() {
        val detail = JSONObject().put(
            "actresses",
            JSONArray().put(
                JSONObject()
                    .put("name_romaji", "Mana Sakura")
                    .put("name_kanji", "紗倉まな")
            )
        )

        assertEquals(
            "Mana Sakura",
            DdtvContentFields.metadataValue(JSONObject(), detail, "actresses")
        )
    }

    @Test
    fun contentFieldsFormatsDurationAndViewCounts() {
        assertEquals("2 j 33 mnt", DdtvContentFields.formatDuration("9214"))
        assertEquals("2 mnt 5 dtk", DdtvContentFields.formatDuration("125"))
        assertEquals("993.1 rb", DdtvContentFields.formatCount("993103"))
        assertEquals("1 jt", DdtvContentFields.formatCount("1000000"))
    }

    private fun fakeSig(path: String): String {
        fun encode(value: String): String = DdtvBase64.encode(value.toByteArray(Charsets.UTF_8))
            .trimEnd('=')
            .replace('+', '-')
            .replace('/', '_')
        val header = encode("""{"alg":"HS256","typ":"JWT"}""")
        val payload = encode("""{"path":"$path","exp":${System.currentTimeMillis() / 1000 + 600}}""")
        return "Bearer $header.$payload.signature"
    }

    @Test
    fun urlPolicyRejectsNonHttpsCredentialsAndNonRootBootstrapUrls() {
        assertFalse(DdtvServerUrlPolicy.isPublicHttps("http://media.example.test"))
        assertFalse(DdtvServerUrlPolicy.isPublicHttps("https://user:pass@media.example.test"))
        assertFalse(DdtvServerUrlPolicy.isPublicHttps("https://media.example.test:444"))
        assertEquals("https://media.example.test", DdtvServerUrlPolicy.origin("https://media.example.test/"))
        var rejected = false
        try {
            DdtvServerUrlPolicy.origin("https://media.example.test/api")
        } catch (_: IOException) {
            rejected = true
        }
        assertTrue(rejected)
    }
}
