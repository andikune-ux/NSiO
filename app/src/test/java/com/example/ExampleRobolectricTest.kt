package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.room.Room
import com.example.data.local.AppDatabase
import com.example.data.extractor.LinkExtractor
import com.example.data.extractor.ParseResult
import com.example.data.extractor.isHlsManifestPayload
import com.example.data.backup.BackupUtils
import com.example.data.backup.ProfileBackupCrypto
import com.example.data.model.SourcePlaylist
import com.example.data.model.MediaItem
import com.example.data.model.Profile
import com.example.data.model.ProfileSettings
import org.json.JSONObject
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ExampleRobolectricTest {

  @Test
  fun `disabling active profile PIN updates only the selected database row`() = runBlocking {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val database = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
      .allowMainThreadQueries()
      .build()
    try {
      val dao = database.profileDao()
      dao.insertProfile(Profile(id = "active-profile", name = "Aktif", pin = "2468", isPinEnabled = true))
      dao.insertProfile(Profile(id = "other-profile", name = "Lain", pin = "1357", isPinEnabled = true))

      assertEquals(1, dao.disableProfilePin("active-profile"))
      val active = dao.getProfileById("active-profile")
      val other = dao.getProfileById("other-profile")

      assertEquals("", active?.pin)
      assertEquals(false, active?.isPinEnabled)
      assertEquals("1357", other?.pin)
      assertEquals(true, other?.isPinEnabled)
      assertEquals(0, dao.disableProfilePin("missing-profile"))
    } finally {
      database.close()
    }
  }

  @Test
  fun `restore from another profile keeps recipient identity and settings`() = runBlocking {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val database = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
      .allowMainThreadQueries().build()
    try {
      val dao = database.profileDao()
      dao.insertProfile(Profile(
        id = "recipient-profile", name = "Profil Penerima", avatarEmoji = "🛡️",
        pin = "recipient-encrypted-pin", isPinEnabled = true
      ))
      dao.insertSettings(ProfileSettings(
        profileId = "recipient-profile", language = "EN", themeMode = "DARK",
        serverPin = "recipient-server-pin"
      ))
      val backup = createTestProfileBackup(
        profileId = "source-profile", name = "Profil Sumber", avatar = "🌟",
        language = "ID", theme = "LIGHT"
      )

      val result = BackupUtils.restoreFromFile(context, database, backup, "recipient-profile")
      assertTrue(result.message, result.isSuccess)
      val profile = dao.getProfileById("recipient-profile")!!
      val settings = dao.getSettings("recipient-profile")!!
      assertEquals("Profil Penerima", profile.name)
      assertEquals("🛡️", profile.avatarEmoji)
      assertEquals("recipient-encrypted-pin", profile.pin)
      assertTrue(profile.isPinEnabled)
      assertEquals("EN", settings.language)
      assertEquals("DARK", settings.themeMode)
      assertEquals("recipient-server-pin", settings.serverPin)
    } finally {
      database.close()
    }
  }

  @Test
  fun `restore matching profile updates identity but preserves its PIN credential`() = runBlocking {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val database = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
      .allowMainThreadQueries().build()
    try {
      val dao = database.profileDao()
      dao.insertProfile(Profile(
        id = "same-profile", name = "Nama Lama", avatarEmoji = "👤",
        pin = "device-encrypted-pin", isPinEnabled = true
      ))
      dao.insertSettings(ProfileSettings(
        profileId = "same-profile", language = "EN", themeMode = "DARK",
        serverPin = "device-server-pin"
      ))
      val backup = createTestProfileBackup(
        profileId = "same-profile", name = "Nama Baru", avatar = "🌈",
        language = "ID", theme = "LIGHT"
      )

      val result = BackupUtils.restoreFromFile(context, database, backup, "same-profile")
      assertTrue(result.message, result.isSuccess)
      val profile = dao.getProfileById("same-profile")!!
      val settings = dao.getSettings("same-profile")!!
      assertEquals("Nama Baru", profile.name)
      assertEquals("🌈", profile.avatarEmoji)
      assertEquals("device-encrypted-pin", profile.pin)
      assertTrue(profile.isPinEnabled)
      assertEquals("ID", settings.language)
      assertEquals("LIGHT", settings.themeMode)
      assertEquals("device-server-pin", settings.serverPin)
    } finally {
      database.close()
    }
  }

  @Test
  fun `same profile restore maps stable media ID even when its URL changed`() = runBlocking {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val database = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
      .allowMainThreadQueries().build()
    try {
      database.profileDao().insertProfile(Profile(id = "same-profile", name = "Same"))
      database.profileDao().insertSettings(ProfileSettings(profileId = "same-profile"))
      database.mediaDao().insertMedia(MediaItem(
        id = "stable-media-id", profileId = "same-profile", title = "Judul Lokal",
        url = "https://example.com/current-version.mp4", isFavorite = true, progressMs = 1200L
      ))
      val incomingMedia = org.json.JSONArray().put(
        JSONObject()
          .put("id", "stable-media-id")
          .put("profileId", "same-profile")
          .put("title", "Judul Backup Lama")
          .put("url", "https://example.com/old-version.mp4")
          .put("type", "VIDEO")
          .put("sourceType", "LINK")
      )
      val backup = createTestProfileBackup(
        profileId = "same-profile", name = "Same", avatar = "🎬",
        mediaItems = incomingMedia
      )

      val result = BackupUtils.restoreFromFile(context, database, backup, "same-profile")
      assertTrue(result.message, result.isSuccess)
      val rows = database.mediaDao().getMediaListForProfile("same-profile")
      assertEquals(1, rows.size)
      assertEquals("stable-media-id", rows.single().id)
      assertEquals("Judul Lokal", rows.single().title)
      assertEquals("https://example.com/current-version.mp4", rows.single().url)
      assertEquals(1200L, rows.single().progressMs)
    } finally {
      database.close()
    }
  }

  @Test
  fun `repeated profile restore skips duplicate media without overwriting recipient row`() = runBlocking {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val database = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
      .allowMainThreadQueries().build()
    try {
      val dao = database.profileDao()
      dao.insertProfile(Profile(id = "recipient-profile", name = "Recipient"))
      database.mediaDao().insertMedia(MediaItem(
        id = "recipient-media", profileId = "recipient-profile", title = "Judul Lokal",
        url = "https://example.com/shared-video.mp4", isFavorite = true, progressMs = 900L
      ))
      val incomingMedia = org.json.JSONArray().put(
        JSONObject()
          .put("id", "source-media")
          .put("profileId", "source-profile")
          .put("title", "Judul dari Backup")
          .put("url", "https://example.com/shared-video.mp4")
          .put("type", "VIDEO")
          .put("sourceType", "LINK")
          .put("isFavorite", false)
          .put("progressMs", 0L)
      )
      val backup = createTestProfileBackup(
        profileId = "source-profile", name = "Sumber", avatar = "🎬",
        mediaItems = incomingMedia
      )

      repeat(2) {
        val result = BackupUtils.restoreFromFile(context, database, backup, "recipient-profile")
        assertTrue(result.message, result.isSuccess)
      }
      val rows = database.mediaDao().getMediaListForProfile("recipient-profile")
      assertEquals(1, rows.size)
      assertEquals("recipient-media", rows.single().id)
      assertEquals("Judul Lokal", rows.single().title)
      assertTrue(rows.single().isFavorite)
      assertEquals(900L, rows.single().progressMs)
    } finally {
      database.close()
    }
  }


  @Test
  fun `M3U IPTV catalog parses extensionless source entries as channel streams`() {
    val playlist = """
      #EXTM3U
      #EXTINF:-1 tvg-logo="https://cdn.example/logo.png" group-title="Berita",News HD
      /live/news.m3u8
      #EXTINF:-1 group-title="Olahraga",Sports HD
      https://cdn.example/live/sports.ts
    """.trimIndent()

    val items = LinkExtractor.parseM3uContent(
      playlist,
      "profile_test",
      "https://cixar.web.id/playlist/wow45"
    )

    assertEquals(2, items.size)
    assertEquals("News HD", items[0].title)
    assertEquals("Berita", items[0].category)
    assertEquals("https://cixar.web.id/live/news.m3u8", items[0].url)
    assertEquals("STREAM", items[0].type)
    assertEquals("STREAM", items[1].type)
  }

  @Test
  fun `HLS media manifest is detected from payload when URL has no extension`() {
    val hls = """
      #EXTM3U
      #EXT-X-TARGETDURATION:6
      #EXT-X-MEDIA-SEQUENCE:1
      #EXTINF:6,
      segment001.ts
    """.trimIndent()
    val channelCatalog = """
      #EXTM3U
      #EXTINF:-1 group-title="Berita",News HD
      https://cdn.example/live/news.m3u8
    """.trimIndent()

    assertTrue(isHlsManifestPayload(hls))
    assertEquals(false, isHlsManifestPayload(channelCatalog))
  }

  private fun createTestProfileBackup(
    profileId: String,
    name: String,
    avatar: String,
    language: String = "ID",
    theme: String = "DARK",
    mediaItems: org.json.JSONArray = org.json.JSONArray()
  ): String = JSONObject().apply {
    put("backupType", "PROFILE_BACKUP")
    put("version", 6)
    put("sourceProfileName", name)
    put("profile", JSONObject()
      .put("id", profileId)
      .put("name", name)
      .put("avatarEmoji", avatar)
      .put("avatarImageBase64", ""))
    put("settings", JSONObject()
      .put("language", language)
      .put("themeMode", theme)
      .put("displayMode", "HP")
      .put("gridColumns", 4)
      .put("gridColumnsPhone", 2)
      .put("gridColumnsTv", 4))
    put("mediaItems", mediaItems)
    put("sourcePlaylists", org.json.JSONArray())
    put("avatarAssignments", JSONObject())
    put("tikTodPreferences", JSONObject())
    put("tikTodEngagement", org.json.JSONArray())
    put("profilePreferences", JSONObject()
      .put("homeFilter", "ALL")
      .put("homeSort", "RECENT"))
  }.toString()

  @Test
  fun `read app_name from context`() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val appName = context.getString(R.string.app_name)
    assertEquals("Net Stream iO", appName)
  }

  @Test
  fun `test link extractor with direct mp4 url`() = runBlocking {
    val result = LinkExtractor.parseUrl(
      "https://commondatastorage.googleapis.com/gtv-videos-bucket/sample/BigBuckBunny.mp4",
      "profile_test"
    )
    assertTrue(result is ParseResult.Single)
    val single = result as ParseResult.Single
    assertEquals("VIDEO", single.item.type)
  }



  @Test
  fun `profile backup crypto still opens legacy version one envelopes`() {
    val pin = "2468"
    val payload = """{"backupType":"PROFILE_BACKUP","version":4,"mediaItems":[]}"""
    val salt = ByteArray(16) { it.toByte() }
    val nonce = ByteArray(12) { (it + 1).toByte() }
    val spec = javax.crypto.spec.PBEKeySpec(pin.toCharArray(), salt, 600_000, 256)
    val keyBytes = javax.crypto.SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
      .generateSecret(spec).encoded
    spec.clearPassword()
    val cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
    cipher.init(
      javax.crypto.Cipher.ENCRYPT_MODE,
      javax.crypto.spec.SecretKeySpec(keyBytes, "AES"),
      javax.crypto.spec.GCMParameterSpec(128, nonce)
    )
    val ciphertext = cipher.doFinal(payload.toByteArray(Charsets.UTF_8))
    val encoder = java.util.Base64.getEncoder()
    val envelope = JSONObject()
      .put("backupType", "PROFILE_BACKUP_ENCRYPTED")
      .put("encryption", "PBKDF2-HMAC-SHA256+A256GCM")
      .put("formatVersion", 1)
      .put("iterations", 600_000)
      .put("salt", encoder.encodeToString(salt))
      .put("nonce", encoder.encodeToString(nonce))
      .put("ciphertext", encoder.encodeToString(ciphertext))

    assertEquals(payload, ProfileBackupCrypto.decrypt(envelope, pin))
  }

  @Test
  fun `profile backup encryption uses profile pin and rejects wrong pin`() {
    val payload = """{"backupType":"PROFILE_BACKUP","version":3,"sourceProfileName":"Balqyz","mediaItems":[]}"""
    val encrypted = ProfileBackupCrypto.encrypt(payload, "2468")
    val envelope = JSONObject(encrypted)
    assertEquals("PROFILE_BACKUP_ENCRYPTED", envelope.getString("backupType"))
    assertEquals(2, envelope.getInt("formatVersion"))
    assertEquals("GZIP", envelope.getString("compression"))
    assertEquals(payload, ProfileBackupCrypto.decrypt(envelope, "2468"))
    var rejected = false
    try {
      ProfileBackupCrypto.decrypt(envelope, "1357")
    } catch (_: IllegalArgumentException) {
      rejected = true
    }
    assertTrue(rejected)
  }




  @Test
  fun `profile backup omits settings belonging to another profile`() = runBlocking {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val root = File(context.cacheDir, "profile-backup-mismatched-settings").apply {
      deleteRecursively()
      mkdirs()
    }
    val result = BackupUtils.createProfileBackup(
      context = context,
      profile = Profile(id = "profile_settings_owner", name = "Owner"),
      settings = ProfileSettings(profileId = "different_profile", language = "EN"),
      mediaList = emptyList(),
      sourcePlaylists = emptyList(),
      profilePin = "",
      avatarAssignments = emptyMap(),
      storageRootOverride = root
    )
    assertTrue(result.message, result.isSuccess)
    assertTrue(!JSONObject(File(result.filePath).readText()).has("settings"))
  }

  @Test
  fun `Telegram integration is global across NSiO profiles`() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    context.getSharedPreferences("nsio_telegram_profile_binding", Context.MODE_PRIVATE)
      .edit().clear().commit()

    assertTrue(com.example.data.telegram.TelegramClientManager.claimProfile(context, "telegram-owner-a"))
    assertTrue(com.example.data.telegram.TelegramClientManager.isProfileOwner(context, "telegram-owner-a"))
    assertTrue(com.example.data.telegram.TelegramClientManager.claimProfile(context, "telegram-owner-b"))
    assertTrue(com.example.data.telegram.TelegramClientManager.isProfileOwner(context, "telegram-owner-b"))
    assertEquals("__nsio_app_global__", com.example.data.telegram.TelegramClientManager.ownerProfileId(context))
  }

  @Test
  fun `TikTod recent watch history is isolated by profile and Avatar collection`() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val store = com.example.tiktok.TikTodLocalStore(context)
    val profileId = "recent_watch_test_${System.nanoTime()}"

    store.markRecentlyWatched(profileId, "p1:balqyz", "older-video", 100L)
    store.markRecentlyWatched(profileId, "p1:balqyz", "newer-video", 200L)
    store.markRecentlyWatched(profileId, "p2:balqyz", "page-two-video", 300L)
    store.markRecentlyWatched("${profileId}_other", "p1:balqyz", "other-profile-video", 400L)

    assertEquals(
      listOf("newer-video", "older-video"),
      store.recentlyWatchedIds(profileId, "p1:balqyz")
    )
    assertEquals(
      listOf("page-two-video"),
      store.recentlyWatchedIds(profileId, "p2:balqyz")
    )
    assertEquals(
      emptyList<String>(),
      store.recentlyWatchedIds("${profileId}_other", "p2:balqyz")
    )
  }

  @Test
  fun `TikTod profile preferences restore with remapped media IDs`() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val store = com.example.tiktok.TikTodLocalStore(context)
    val profileA = "backup_tiktod_source"
    val profileB = "backup_tiktod_target"
    store.setSelectedAvatar(profileA, "p2:custom-avatar")
    store.syncEligibleVideos(profileA, listOf("source-one", "source-two"))
    store.markVideoStarted(profileA, "source-one")

    val snapshot = store.exportProfilePreferences(profileA)
    store.importProfilePreferences(
      profileB,
      snapshot,
      mapOf("source-one" to "target-one", "source-two" to "target-two")
    )

    assertEquals("p2:custom-avatar", store.selectedAvatar(profileB))
    assertEquals("target-one", store.lastVideoId(profileB))
    val restored = store.exportProfilePreferences(profileB)
    val known = restored.getJSONArray("knownVideos")
    assertEquals(2, known.length())
    val pending = restored.getJSONArray("newVideos")
    assertEquals(1, pending.length())
    assertEquals("target-two", pending.getString(0))
  }

  @Test
  fun `profile backup exports only matching profile media and settings`() = runBlocking {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val profile = Profile(id = "profile_a", name = "Profile A")
    context.getSharedPreferences("nsio_catalog_preferences", Context.MODE_PRIVATE).edit()
      .putString("home_filter_profile_a", "CLOUDSTREAM_PLUGIN:provider-a")
      .putString("home_sort_profile_a", "TITLE").commit()
    context.getSharedPreferences("nsio_cloudstream_plugin_order", Context.MODE_PRIVATE).edit()
      .putString("plugin_order_profile_a", """["provider-a","provider-b"]""").commit()
    com.example.tiktok.TikTodLocalStore(context).apply {
      setSelectedAvatar("profile_a", "p2:custom-avatar")
      syncEligibleVideos("profile_a", listOf("a1", "tg1"))
      markVideoStarted("profile_a", "tg1")
    }
    val media = listOf(
      MediaItem(id = "a1", profileId = "profile_a", title = "Owned", url = "https://example.com/a.mp4", caption = "Caption milik profil A"),
      // Source identity must exclude Telegram even when its title was renamed or URL looks generic.
      MediaItem(id = "tg1", profileId = "profile_a", title = "Judul sudah diedit", url = "https://cdn.example.com/video.mp4", sourceType = "TELEGRAM_CHANNEL"),
      MediaItem(id = "tg2", profileId = "profile_a", title = "Metadata Telegram", url = "https://cdn.example.com/other.mp4", sourceType = "LINK", extraInfo = "chatId=123&messageId=456&fileId=789"),
      MediaItem(id = "tg3", profileId = "profile_a", title = "Playlist Telegram", url = "https://cdn.example.com/third.mp4", sourceType = "LINK", playlistId = "telegram_playlist"),
      MediaItem(id = "b1", profileId = "profile_b", title = "Other", url = "https://example.com/b.mp4")
    )

    val result = BackupUtils.createProfileBackup(
      context = context,
      profile = profile,
      settings = ProfileSettings(profileId = "profile_a", language = "EN", themeMode = "LIGHT", displayMode = "HP", gridColumnsPhone = 3),
      mediaList = media,
      sourcePlaylists = listOf(
        SourcePlaylist(id = "playlist_a", profileId = "profile_a", name = "Favorit", url = "https://example.com/list"),
        SourcePlaylist(id = "telegram_playlist", profileId = "profile_a", name = "Sumber Telegram", url = "telegram://chat/123", sourceType = "TELEGRAM_CHANNEL")
      ),
      profilePin = "",
      avatarAssignments = mapOf("a1" to "p1:balqyz"),
      storageRootOverride = File(context.cacheDir, "profile-backup-test-root")
    )

    assertTrue(result.message, result.isSuccess)
    val backupFile = File(result.filePath)
    assertTrue(backupFile.isFile)
    val json = JSONObject(backupFile.readText())
    val exportedMedia = json.getJSONArray("mediaItems")
    assertEquals(1, exportedMedia.length())
    assertEquals("a1", exportedMedia.getJSONObject(0).getString("id"))
    assertEquals(1, json.getJSONArray("sourcePlaylists").length())
    assertEquals("playlist_a", json.getJSONArray("sourcePlaylists").getJSONObject(0).getString("id"))
    val exportedTikTod = json.getJSONObject("tikTodPreferences")
    assertEquals("", exportedTikTod.getString("lastVideoId"))
    assertEquals(1, exportedTikTod.getJSONArray("knownVideos").length())
    assertEquals("a1", exportedTikTod.getJSONArray("knownVideos").getString(0))
    assertEquals("Caption milik profil A", exportedMedia.getJSONObject(0).getString("caption"))
    assertEquals("Profile A", json.getString("sourceProfileName"))
    val exportedSettings = json.getJSONObject("settings")
    assertEquals("EN", exportedSettings.getString("language"))
    assertEquals("LIGHT", exportedSettings.getString("themeMode"))
    assertEquals("HP", exportedSettings.getString("displayMode"))
    assertEquals(3, exportedSettings.getInt("gridColumnsPhone"))
    // Profile backups now carry identity metadata so the same profile can restore
    // its own name/avatar. Restore code must ignore this identity for a different ID.
    val exportedProfile = json.getJSONObject("profile")
    assertEquals("profile_a", exportedProfile.getString("id"))
    assertEquals("Profile A", exportedProfile.getString("name"))
    assertEquals("🎬", exportedProfile.getString("avatarEmoji"))
    assertEquals("p1:balqyz", json.getJSONObject("avatarAssignments").getString("a1"))
    assertEquals("p2:custom-avatar", json.getJSONObject("tikTodPreferences").getString("selectedAvatar"))
    val profilePreferences = json.getJSONObject("profilePreferences")
    assertEquals("CLOUDSTREAM_PLUGIN:provider-a", profilePreferences.getString("homeFilter"))
    assertEquals("TITLE", profilePreferences.getString("homeSort"))
    assertEquals("provider-b", profilePreferences.getJSONArray("cloudStreamPluginOrder").getString(1))
    val cloudStreamBackup = json.getJSONObject("cloudStreamBackup")
    assertTrue(cloudStreamBackup.has("repositories"))
    assertTrue(cloudStreamBackup.has("installedPlugins"))
    assertEquals("Favorit", json.getJSONArray("sourcePlaylists").getJSONObject(0).getString("name"))
    assertTrue(backupFile.name.contains("profile_a"))
  }

  @Test
  fun telegramMediaIsClassifiedBySourceIdentity() {
    assertTrue(BackupUtils.isTelegramSourceReference("TELEGRAM_BOT", "https://cdn.example.com/video.mp4"))
    assertTrue(BackupUtils.isTelegramSourceReference("LINK", "https://cdn.example.com/video.mp4", extraInfo = "chatId=7&messageId=9&fileId=11"))
    assertTrue(BackupUtils.isTelegramSourceReference("LINK", "https://cdn.example.com/video.mp4", playlistId = "tg-source", telegramPlaylistIds = setOf("tg-source")))
    assertTrue(BackupUtils.isTelegramSourceReference("TELEGRAM_GROUP", "telegram://media/7/9/11.mp4"))
  }

}
