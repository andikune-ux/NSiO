package com.example.tiktok

import com.example.data.model.MediaItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TikTodFeedPolicyTest {
    private fun item(id: String, source: String = "DRIVE", type: String = "VIDEO") = MediaItem(
        id = id,
        profileId = "profile-a",
        title = id,
        url = if (source == "DRIVE") "https://drive.google.com/file/d/$id/view" else "https://example.test/$id.mp4",
        type = type,
        sourceType = source
    )

    @Test
    fun feedContainsDriveVideosAndPhotosFromActiveProfile() {
        val items = listOf(
            item("drive-a"),
            item("link-a", "LINK"),
            item("photo-a", "DRIVE", "PHOTO").copy(url = "https://lh3.googleusercontent.com/d/photo-a=w2000"),
            item("other-profile").copy(profileId = "profile-b")
        )
        val result = TikTodFeedPolicy.eligible(items, "profile-a", emptySet())
        assertEquals(listOf("drive-a", "photo-a"), result.map { it.id })
    }

    @Test
    fun eligibleCombinesConfiguredDriveAndTelegramPhotosAndVideosWithoutDuplicates() {
        val telegramVideo = item("tg-video", "TELEGRAM", "VIDEO").copy(playlistId = "tg-chat-1")
        val telegramPhoto = item("tg-photo", "TELEGRAM", "PHOTO").copy(playlistId = "tg-chat-1")
        val duplicateTelegramPhoto = telegramPhoto.copy(title = "duplicate row")
        val unconfiguredTelegram = item("tg-unconfigured", "TELEGRAM").copy(playlistId = "not-selected")
        val link = item("link", "LINK")
        val result = TikTodFeedPolicy.eligible(
            listOf(item("drive"), telegramVideo, telegramPhoto, duplicateTelegramPhoto, unconfiguredTelegram, link),
            "profile-a", emptySet(), setOf("tg-chat-1")
        )
        assertEquals(listOf("drive", "tg-video", "tg-photo"), result.map { it.id })
    }

    @Test
    fun unconfiguredTelegramWithDriveLookingUrlIsExcludedFromSharedFeed() {
        val telegram = item("tg-unselected", "TELEGRAM").copy(
            playlistId = "not-selected",
            url = "https://drive.google.com/file/d/fake-drive-id/view"
        )
        assertTrue(
            TikTodFeedPolicy.eligible(
                listOf(telegram),
                "profile-a",
                emptySet(),
                setOf("selected-playlist")
            ).isEmpty()
        )
    }

    @Test
    fun telegramPlaylistProfileContainsOnlyItsOwnAvailablePhotosAndVideos() {
        val video = item("tg-video", "TELEGRAM", "VIDEO").copy(playlistId = "chat-a")
        val photo = item("tg-photo", "TELEGRAM", "PHOTO").copy(playlistId = "chat-a")
        val other = item("tg-other", "TELEGRAM").copy(playlistId = "chat-b")
        val unavailable = video.copy(id = "tg-gone", availabilityStatus = "UNAVAILABLE")
        assertEquals(
            listOf("tg-video", "tg-photo"),
            TikTodFeedPolicy.forTelegramPlaylist(listOf(video, photo, other, unavailable), "chat-a").map { it.id }
        )
    }

    @Test
    fun telegramAssignmentKeyDoesNotReuseDriveUrlIdentity() {
        val telegram = item("tg-message", "TELEGRAM").copy(
            url = "https://lh3.googleusercontent.com/d/not-a-drive-assignment=w0"
        )
        assertEquals("tg-message", TikTodFeedPolicy.assignmentKey(telegram))
    }

    @Test
    fun driveAvatarAndJedagJedugNeverAcceptTelegramAssignments() {
        val drive = item("drive").copy(playlistId = "drive-list")
        val telegram = item("telegram", "TELEGRAM").copy(playlistId = "chat-a")
        val assignments = mapOf("drive" to "p2:balqyz", "telegram" to "p2:balqyz")
        assertEquals(listOf("drive"), TikTodFeedPolicy.forAvatar(listOf(drive, telegram), assignments, "p2:balqyz").map { it.id })
        assertEquals(
            listOf("drive"),
            TikTodFeedPolicy.jedagJedug(
                listOf(drive, telegram),
                assignments,
                listOf("p2:balqyz"),
                "profile-a"
            ).map { it.id }
        )
    }

    @Test
    fun drivePhotoImageUrlKeepsCanonicalDriveAssignmentIdentity() {
        val photo = item("photo-entry", "DRIVE", "PHOTO").copy(
            url = "https://lh3.googleusercontent.com/d/actual-drive-file-id=w2000",
            thumbnailUrl = "https://lh3.googleusercontent.com/d/actual-drive-file-id=w400"
        )
        assertEquals("drive:actual-drive-file-id", TikTodFeedPolicy.assignmentKey(photo))
        assertEquals(
            listOf("photo-entry"),
            TikTodFeedPolicy.forAvatar(listOf(photo), mapOf("drive:actual-drive-file-id" to "p1:balqyz"), "p1:balqyz").map { it.id }
        )
    }

    @Test
    fun mauMuUsesOnlyTheSelectedAvatarIncludingPageTwoAvatars() {
        val items = listOf(item("page-one"), item("jj-one"), item("jj-two"))
        val assignments = mapOf(
            "page-one" to "p1:balqyz",
            "jj-one" to "p2:balqyz",
            "jj-two" to "p2:ayu"
        )
        assertEquals(listOf("jj-one"), TikTodFeedPolicy.forAvatar(items, assignments, "p2:balqyz").map { it.id })
        assertEquals(listOf("page-one"), TikTodFeedPolicy.forAvatar(items, assignments, "p1:balqyz").map { it.id })
    }

    @Test
    fun avatarVideoCountsIncludeEmptyAvatarsAndCountSharedDriveFileOnce() {
        val first = item("same-drive-file")
        val duplicateEntry = first.copy(id = "second-entry")
        val other = item("other-drive-file")
        val assignments = mapOf(
            "drive:same-drive-file" to "p1:balqyz",
            "drive:other-drive-file" to "p2:rawina"
        )

        assertEquals(
            mapOf("p1:balqyz" to 1, "p1:ayu" to 0, "p2:rawina" to 1),
            TikTodFeedPolicy.avatarVideoCounts(
                listOf(first, duplicateEntry, other),
                assignments,
                listOf("p1:balqyz", "p1:ayu", "p2:rawina")
            )
        )
    }

    @Test
    fun jedagJedugAggregatesAllAssignedPageTwoDriveVideos() {
        val items = listOf(
            item("page-one"),
            item("jj-balqyz"),
            item("jj-ayu"),
            item("unassigned"),
            item("telegram", "TELEGRAM"),
            item("photo", "DRIVE", "PHOTO"),
            item("unavailable").copy(availabilityStatus = "UNAVAILABLE"),
            item("other-profile").copy(profileId = "profile-b")
        )
        val assignments = mapOf(
            "page-one" to "p1:balqyz",
            "jj-balqyz" to "p2:balqyz",
            "jj-ayu" to "p2:ayu",
            "unassigned" to "p1:rawina",
            "telegram" to "p2:balqyz",
            "photo" to "p2:balqyz",
            "unavailable" to "p2:balqyz",
            "other-profile" to "p2:balqyz"
        )
        assertEquals(
            listOf("jj-balqyz", "jj-ayu"),
            TikTodFeedPolicy.jedagJedug(
                items,
                assignments,
                TikTodFeedPolicy.pageTwoAvatarIds,
                "profile-a"
            ).map { it.id }
        )
    }

    @Test
    fun unassignedVideosAreNotAddedToAvatarFeeds() {
        val items = listOf(item("assigned"), item("unassigned"))
        val assignments = mapOf("assigned" to "p1:balqyz")
        assertEquals(listOf("assigned"), TikTodFeedPolicy.forAvatar(items, assignments, "p1:balqyz").map { it.id })
        assertTrue(
            TikTodFeedPolicy.jedagJedug(
                items,
                assignments,
                TikTodFeedPolicy.pageTwoAvatarIds,
                "profile-a"
            ).isEmpty()
        )
    }

    @Test
    fun cycleContainsEveryVideoOnce() {
        val source = listOf(item("a"), item("b"), item("c"))
        val result = TikTodFeedPolicy.newCycle(source)
        assertEquals(source.map { it.id }.toSet(), result.map { it.id }.toSet())
        assertEquals(result.size, result.map { it.id }.distinct().size)
    }

    @Test
    fun refreshedCycleDoesNotStartWithCurrentVideoWhenAlternativesExist() {
        val items = listOf(item("current"), item("other-a"), item("other-b"))
        repeat(20) { seed ->
            val result = TikTodFeedPolicy.newCycle(
                items = items,
                previousFirstId = "current",
                random = kotlin.random.Random(seed)
            )
            assertTrue(result.first().id != "current")
            assertEquals(items.map { it.id }.toSet(), result.map { it.id }.toSet())
            assertEquals(result.size, result.map { it.id }.distinct().size)
        }
    }

    @Test
    fun sessionStartPrioritizesNewItemsAndAvoidsPreviousVideo() {
        val items = listOf(item("old-a"), item("new-a"), item("new-b"))
        val result = TikTodFeedPolicy.sessionStartOrder(
            items = items,
            pendingNewIds = setOf("new-a", "new-b"),
            previousVideoId = "new-a",
            random = kotlin.random.Random(7)
        )
        assertTrue(result.first().id != "new-a")
        assertTrue(result.take(2).all { it.id.startsWith("new-") })
        assertEquals(items.map { it.id }.toSet(), result.map { it.id }.toSet())
    }

    @Test
    fun sessionStartAvoidsPreviousVideoEvenWhenOnlyOneFreshItemRemains() {
        val items = listOf(item("previous"), item("regular"))
        val result = TikTodFeedPolicy.sessionStartOrder(
            items = items,
            pendingNewIds = setOf("previous"),
            previousVideoId = "previous",
            random = kotlin.random.Random(2)
        )
        assertEquals("regular", result.first().id)
        assertEquals(items.map { it.id }.toSet(), result.map { it.id }.toSet())
    }

    @Test
    fun sessionStartFallsBackToAnotherVideoWhenOnlyRegularQueueHasPreviousFirst() {
        val items = listOf(item("old-a"), item("old-b"))
        val result = TikTodFeedPolicy.sessionStartOrder(
            items = items,
            pendingNewIds = emptySet(),
            previousVideoId = resultIdForTest(items),
            random = kotlin.random.Random(3)
        )
        assertTrue(result.first().id != resultIdForTest(items))
    }

    private fun resultIdForTest(items: List<MediaItem>): String = items.first().id

    @Test
    fun refreshedQueueRetainsCurrentItemEvenWhenTemporarilyMissingFromTarget() {
        val current = listOf(item("before"), item("active"), item("after"))
        val target = listOf(item("newer"), item("before"), item("after"))
        val (updated, requestedIndex, retainedIndex) = TikTodFeedPolicy.mergeQueuePreservingCurrent(
            current = current,
            target = target,
            currentId = "active",
            pendingId = null
        )

        assertEquals(listOf("before", "active", "after", "newer"), updated.map { it.id })
        assertEquals(-1, requestedIndex)
        assertEquals(1, retainedIndex)
    }

    @Test
    fun refreshedQueueKeepsCurrentItemWhenCatalogTemporarilyReturnsNoItems() {
        val current = listOf(item("active"), item("later"))
        val (updated, requestedIndex, retainedIndex) = TikTodFeedPolicy.mergeQueuePreservingCurrent(
            current = current,
            target = emptyList(),
            currentId = "active",
            pendingId = null
        )

        assertEquals(listOf("active", "later"), updated.map { it.id })
        assertEquals(-1, requestedIndex)
        assertEquals(0, retainedIndex)
    }

    @Test
    fun refreshedQueueUsesRequestedItemBeforeRetainingCurrentItem() {
        val current = listOf(item("active"), item("later"))
        val target = listOf(item("requested"), item("later"))
        val (updated, requestedIndex, retainedIndex) = TikTodFeedPolicy.mergeQueuePreservingCurrent(
            current = current,
            target = target,
            currentId = "active",
            pendingId = "requested"
        )

        assertEquals(listOf("active", "later", "requested"), updated.map { it.id })
        assertEquals(2, requestedIndex)
        assertEquals(0, retainedIndex)
    }

    @Test
    fun newlyDiscoveredItemsAreReturnedAheadOfExistingQueue() {
        val current = listOf(item("current"), item("later"))
        val added = TikTodFeedPolicy.appendNewItems(current, listOf(item("new")), setOf("already-played"))
        assertEquals(listOf("new", "current", "later"), added.map { it.id })
        assertFalse(added.any { it.id == "already-played" })
        assertTrue(added.first().id == "new")
    }
}
