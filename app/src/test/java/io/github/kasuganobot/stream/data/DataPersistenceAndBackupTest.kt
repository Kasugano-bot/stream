package io.github.kasuganobot.stream.data

import android.content.ContextWrapper
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.edit
import io.github.kasuganobot.stream.core.model.AppPreferences
import io.github.kasuganobot.stream.core.model.DanmakuConfig
import io.github.kasuganobot.stream.core.model.DanmakuFilters
import io.github.kasuganobot.stream.core.model.DecodeMode
import io.github.kasuganobot.stream.core.model.MutedNickname
import io.github.kasuganobot.stream.core.model.FollowGroupEdit
import io.github.kasuganobot.stream.core.model.FollowGroups
import io.github.kasuganobot.stream.core.model.followKey
import io.github.kasuganobot.stream.core.model.LiveCategory
import io.github.kasuganobot.stream.core.model.LiveCategoryGroup
import io.github.kasuganobot.stream.core.model.LiveRoom
import io.github.kasuganobot.stream.core.model.LiveStatus
import io.github.kasuganobot.stream.core.model.Platform
import io.github.kasuganobot.stream.core.model.PlatformAuthHealth
import io.github.kasuganobot.stream.core.model.PlatformAuthStatus
import io.github.kasuganobot.stream.core.model.PlayableStream
import io.github.kasuganobot.stream.core.model.RecordedVideoItem
import io.github.kasuganobot.stream.core.model.ThemeModePreference
import io.github.kasuganobot.stream.core.platform.DanmakuClient
import io.github.kasuganobot.stream.core.platform.LivePlatformExtractor
import io.github.kasuganobot.stream.core.platform.LivePlatformRegistry
import io.github.kasuganobot.stream.core.platform.PlatformAuthAnomaly
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DataPersistenceAndBackupTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var dsScope: CoroutineScope

    @Before
    fun setUp() {
        dsScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }

    @After
    fun tearDown() {
        dsScope.cancel()
    }

    private fun createPrefsRepo(fileName: String): AppPreferencesRepository {
        val file = File(tempFolder.root, fileName)
        val store = PreferenceDataStoreFactory.create(scope = dsScope) { file }
        return AppPreferencesRepository(dataStore = store, scope = dsScope)
    }

    private fun createLibraryRepo(fileName: String): UserLibraryRepository {
        val file = File(tempFolder.root, fileName)
        val store = PreferenceDataStoreFactory.create(scope = dsScope) { file }
        return UserLibraryRepository(dataStore = store, scope = dsScope)
    }

    @Test
    fun `AppPreferencesRepository persists preferences danmakuConfig and platform cookies`() = runBlocking {
        val repo = createPrefsRepo("prefs_1.preferences_pb")
        repo.awaitLoaded()

        repo.updatePreferences {
            it.copy(
                defaultPlatform = Platform.HUYA,
                decodeMode = DecodeMode.SOFTWARE_ONLY,
                themeMode = ThemeModePreference.AMOLED,
                dynamicColor = false,
                githubToken = "ghp_readonly_test"
            )
        }
        repo.updateDanmakuConfig {
            it.copy(areaFraction = 0.25f, opacity = 0.6f, fontSizeSp = 20f, showBottom = false)
        }

        repo.setCookie(Platform.BILIBILI, "  SESSDATA=abc123; DedeUserID=42  ")
        repo.setCookie(Platform.DOUYU, "acf_auth=xyz")
        repo.setCookie(Platform.DOUYIN, "  sessionid=dy_sess_9988; ttwid=1%7Cdy  ")
        repo.setCookie(Platform.KUAISHOU, "kuaishou.live.web_st=ks_st_7766; did=web_ks")

        assertEquals(Platform.HUYA, repo.preferencesFlow.value.defaultPlatform)
        assertEquals(DecodeMode.SOFTWARE_ONLY, repo.preferencesFlow.value.decodeMode)
        assertEquals(ThemeModePreference.AMOLED, repo.preferencesFlow.value.themeMode)
        assertEquals(0.25f, repo.preferencesFlow.value.danmakuConfig.areaFraction, 0.0001f)
        assertEquals(0.6f, repo.preferencesFlow.value.danmakuConfig.opacity, 0.0001f)
        assertFalse(repo.preferencesFlow.value.danmakuConfig.showBottom)

        assertEquals("SESSDATA=abc123; DedeUserID=42", repo.getCookie(Platform.BILIBILI))
        assertEquals("acf_auth=xyz", repo.getCookie(Platform.DOUYU))
        assertEquals("sessionid=dy_sess_9988; ttwid=1%7Cdy", repo.getCookie(Platform.DOUYIN))
        assertEquals("kuaishou.live.web_st=ks_st_7766; did=web_ks", repo.getCookie(Platform.KUAISHOU))
        assertEquals("", repo.getCookie(Platform.HUYA))

        repo.updatePreferences { it.copy(defaultPlatform = Platform.DOUYIN) }
        assertEquals(Platform.DOUYIN, repo.preferencesFlow.value.defaultPlatform)
        repo.updatePreferences { it.copy(defaultPlatform = Platform.KUAISHOU) }
        assertEquals(Platform.KUAISHOU, repo.preferencesFlow.value.defaultPlatform)

        repo.clearCookie(Platform.DOUYU)
        assertEquals("", repo.getCookie(Platform.DOUYU))
        assertEquals(
            mapOf(
                Platform.BILIBILI to "SESSDATA=abc123; DedeUserID=42",
                Platform.DOUYIN to "sessionid=dy_sess_9988; ttwid=1%7Cdy",
                Platform.KUAISHOU to "kuaishou.live.web_st=ks_st_7766; did=web_ks"
            ),
            repo.cookiesFlow.value
        )
    }

    @Test
    fun `UserLibraryRepository preserves isPinned and sorts pinned first then LIVE REPLAY OFFLINE`() = runBlocking {
        val library = createLibraryRepo("library_sort.preferences_pb")
        library.awaitLoaded()

        val roomOfflinePinned = LiveRoom(
            platform = Platform.BILIBILI,
            roomId = "6",
            realRoomId = "5279",
            title = "Pinned Offline Room",
            streamerName = "Anchor A",
            status = LiveStatus.OFFLINE
        )
        val roomLiveUnpinned = LiveRoom(
            platform = Platform.HUYA,
            roomId = "lpl",
            title = "LPL Live",
            streamerName = "Anchor B",
            status = LiveStatus.LIVE
        )
        val roomReplayUnpinned = LiveRoom(
            platform = Platform.DOUYU,
            roomId = "9999",
            title = "Replay Room",
            streamerName = "Anchor C",
            status = LiveStatus.REPLAY
        )
        val roomOfflineUnpinned = LiveRoom(
            platform = Platform.BILIBILI,
            roomId = "100",
            title = "Offline Unpinned",
            streamerName = "Anchor D",
            status = LiveStatus.OFFLINE
        )
        val roomLivePinned = LiveRoom(
            platform = Platform.DOUYU,
            roomId = "8888",
            title = "Pinned Live Room",
            streamerName = "Anchor E",
            status = LiveStatus.LIVE
        )

        library.toggleFollow(roomOfflineUnpinned)
        library.toggleFollow(roomReplayUnpinned)
        library.toggleFollow(roomOfflinePinned)
        library.toggleFollow(roomLiveUnpinned)
        library.toggleFollow(roomLivePinned)

        // Pin two rooms
        assertTrue(library.togglePin(Platform.BILIBILI, "6"))
        assertTrue(library.togglePin(Platform.DOUYU, "8888"))
        assertTrue(library.isFollowed(Platform.BILIBILI, "5279")) // matches via realRoomId too!

        // Simulate status refresh returning fresh objects without isPinned set
        val refreshed = listOf(
            roomOfflineUnpinned.copy(status = LiveStatus.OFFLINE, isPinned = false),
            roomReplayUnpinned.copy(status = LiveStatus.REPLAY, isPinned = false),
            roomOfflinePinned.copy(title = "Pinned Still Offline", status = LiveStatus.OFFLINE, isPinned = false),
            roomLiveUnpinned.copy(viewerCount = 250_000L, status = LiveStatus.LIVE, isPinned = false),
            roomLivePinned.copy(viewerCount = 90_000L, status = LiveStatus.LIVE, isPinned = false)
        )
        library.updateRefreshedRooms(refreshed)

        val ordered = library.followedRooms.value
        assertEquals(5, ordered.size)
        // Pinned rooms must come first (LIVE pinned, then OFFLINE pinned), followed by unpinned LIVE -> REPLAY -> OFFLINE
        assertEquals(
            listOf(
                "douyu:8888",    // Pinned + LIVE
                "bilibili:6",    // Pinned + OFFLINE
                "huya:lpl",      // Unpinned + LIVE
                "douyu:9999",    // Unpinned + REPLAY
                "bilibili:100"   // Unpinned + OFFLINE
            ),
            ordered.map { it.uniqueKey }
        )
        assertTrue(ordered[0].isPinned)
        assertTrue(ordered[1].isPinned)
        assertEquals("Pinned Still Offline", ordered[1].title)
        assertFalse(ordered[2].isPinned)
    }

    @Test
    fun `UserLibraryRepository enforces MRU caps for watchHistory and searchHistory and deletes recording files`() = runBlocking {
        val library = createLibraryRepo("library_mru.preferences_pb")
        library.awaitLoaded()

        // Watch history MRU cap = 100
        for (i in 1..105) {
            library.recordWatch(
                LiveRoom(
                    platform = Platform.BILIBILI,
                    roomId = i.toString(),
                    title = "Room $i",
                    streamerName = "Streamer $i"
                )
            )
        }
        assertEquals(100, library.watchHistory.value.size)
        assertEquals("105", library.watchHistory.value.first().roomId)
        assertEquals("6", library.watchHistory.value.last().roomId)

        // Re-watching room 50 promotes it to index 0 without duplication
        library.recordWatch(
            LiveRoom(
                platform = Platform.BILIBILI,
                roomId = "50",
                title = "Room 50 Rewatched",
                streamerName = "Streamer 50"
            )
        )
        assertEquals(100, library.watchHistory.value.size)
        assertEquals("50", library.watchHistory.value.first().roomId)

        // Search history MRU cap = 20
        for (i in 1..25) {
            library.addSearchQuery("  query_$i  ")
        }
        assertEquals(20, library.searchHistory.value.size)
        assertEquals("query_25", library.searchHistory.value.first())
        library.addSearchQuery("query_10")
        assertEquals("query_10", library.searchHistory.value.first())
        assertEquals(20, library.searchHistory.value.size)
        library.removeSearchQuery("query_10")
        assertFalse("query_10" in library.searchHistory.value)

        // Recordings & physical file deletion
        val recordedFile = tempFolder.newFile("sample_record.flv").apply {
            writeBytes(byteArrayOf(0x46, 0x4C, 0x56, 0x01))
        }
        val recItem = RecordedVideoItem(
            id = "rec-1",
            platform = Platform.HUYA,
            roomId = "880205",
            streamerName = "Tester",
            title = "Test Recording",
            fileName = recordedFile.name,
            uriString = "",
            filePath = recordedFile.absolutePath,
            sizeBytes = 4L,
            durationSec = 12L,
            createdAtMs = 1700000000000L
        )
        library.addRecording(recItem)
        assertEquals(1, library.recordings.value.size)
        assertTrue(recordedFile.exists())

        library.deleteRecording(ContextWrapper(null), recItem)
        assertTrue(library.recordings.value.isEmpty())
        assertFalse(recordedFile.exists())
    }

    @Test
    fun `BackupManager round-trip exports and restores preferences followedRooms categories and watchHistory`() = runBlocking {
        val sourcePrefs = createPrefsRepo("source_prefs.preferences_pb")
        val sourceLib = createLibraryRepo("source_lib.preferences_pb")
        sourcePrefs.awaitLoaded()
        sourceLib.awaitLoaded()

        val customPrefs = AppPreferences(
            defaultPlatform = Platform.DOUYU,
            decodeMode = DecodeMode.SOFTWARE_ONLY,
            preferredQualityRank = 1,
            themeMode = ThemeModePreference.AMOLED,
            dynamicColor = false,
            highRefreshRate = true,
            backgroundPlay = true,
            autoPiP = false,
            autoCheckUpdate = true,
            compactFavorites = true,
            favoritesRefreshIntervalSec = 120,
            githubOwner = "Kasugano-bot",
            githubRepo = "stream",
            githubToken = "ghp_backup_token",
            danmakuConfig = DanmakuConfig(
                enabled = true,
                areaFraction = 0.75f,
                opacity = 0.8f,
                fontSizeSp = 18f,
                speedFactor = 1.2f,
                strokeWidthDp = 1.6f,
                showScroll = true,
                showTop = true,
                showBottom = false,
                maxOnScreen = 60
            )
        )
        sourcePrefs.replacePreferences(customPrefs)

        val room1 = LiveRoom(
            platform = Platform.BILIBILI,
            roomId = "21452505",
            title = "B站直播",
            streamerName = "UP主",
            status = LiveStatus.OFFLINE
        )
        val room2 = LiveRoom(
            platform = Platform.HUYA,
            roomId = "lpl",
            title = "英雄联盟职业联赛",
            streamerName = "LPL",
            status = LiveStatus.LIVE
        )
        sourceLib.toggleFollow(room1)
        sourceLib.toggleFollow(room2)
        sourceLib.togglePin(Platform.BILIBILI, "21452505")

        val cat1 = LiveCategory(
            platform = Platform.BILIBILI,
            id = "86",
            parentId = "2",
            name = "英雄联盟",
            parentName = "网游"
        )
        sourceLib.toggleFavoriteCategory(cat1)
        sourceLib.recordWatch(room2)
        sourceLib.recordWatch(room1)
        sourceLib.addSearchQuery("英雄联盟")

        val sourceBackupManager = BackupManager(sourcePrefs, sourceLib)
        val exportedJson = sourceBackupManager.exportBackupJson()
        assertTrue(exportedJson.contains("\"schemaVersion\": 2"))
        assertFalse(exportedJson.contains("ghp_backup_token"))
        assertTrue(exportedJson.contains("\"AMOLED\""))

        // Import into completely fresh repositories
        val targetPrefs = createPrefsRepo("target_prefs.preferences_pb")
        val targetLib = createLibraryRepo("target_lib.preferences_pb")
        targetPrefs.awaitLoaded()
        targetLib.awaitLoaded()
        val targetBackupManager = BackupManager(targetPrefs, targetLib)

        val importResult = targetBackupManager.importBackupJson(exportedJson)
        assertTrue(importResult.isSuccess)
        // 2 followed rooms + 1 favorite category + 2 watch history entries = 5
        assertEquals(5, importResult.getOrThrow())

        assertEquals(customPrefs.copy(githubToken = ""), targetPrefs.preferencesFlow.value)
        assertEquals(2, targetLib.followedRooms.value.size)
        assertEquals("21452505", targetLib.followedRooms.value.first().roomId)
        assertTrue(targetLib.followedRooms.value.first().isPinned)
        assertEquals(listOf(cat1), targetLib.favoriteCategories.value)
        assertEquals(listOf("21452505", "lpl"), targetLib.watchHistory.value.map { it.roomId })
        assertEquals(listOf("英雄联盟"), targetLib.searchHistory.value)
    }

    @Test
    fun `groups isolate platforms and survive status pin and alias changes but not unfollow`() = runBlocking {
        val library = createLibraryRepo("group_update.preferences_pb")
        library.awaitLoaded()
        val twitch = LiveRoom(Platform.TWITCH, "AbC", "100", "Music", streamerName = "T")
        val kick = twitch.copy(platform = Platform.KICK, streamerName = "K")
        val rooms = listOf(twitch, kick)
        rooms.forEach { library.toggleFollow(it) }
        library.editFollowGroups(FollowGroupEdit.Save(null, "  Music  ", setOf(twitch.followKey, "unknown")))
        val group = library.followGroups.value.single()
        assertEquals("Music", group.name)
        assertEquals(setOf("twitch:abc"), group.roomKeys)
        assertEquals(listOf(kick), FollowGroups.select(rooms, listOf(group), FollowGroups.UNGROUPED))
        assertEquals(listOf(twitch), FollowGroups.select(rooms, listOf(group), group.id))
        assertEquals(rooms, FollowGroups.select(rooms, listOf(group), "deleted"))
        assertTrue(runCatching {
            library.editFollowGroups(FollowGroupEdit.Save(null, "muSiC", emptySet()))
        }.isFailure)
        library.editFollowGroups(FollowGroupEdit.Save(null, "常听", setOf(twitch.followKey, kick.followKey)))
        library.togglePin(Platform.TWITCH, "abc")
        library.updateRefreshedRooms(listOf(twitch.copy(roomId = "100", title = "New")))
        assertTrue(library.followedRooms.value.first().isPinned)
        assertEquals("New", library.followedRooms.value.first().title)
        assertEquals(2, library.followGroups.value.count { twitch.followKey in it.roomKeys })
        library.editFollowGroups(FollowGroupEdit.Assign(twitch.followKey, setOf(group.id)))
        assertEquals(setOf(kick.followKey), library.followGroups.value.last().roomKeys)
        library.editFollowGroups(FollowGroupEdit.Save(group.id, "新名字", group.roomKeys))
        assertEquals(group.id, library.followGroups.value.first().id)
        library.editFollowGroups(FollowGroupEdit.Delete(group.id))
        assertEquals(2, library.followedRooms.value.size)
        library.toggleFollow(twitch.copy(roomId = "100"))
        library.toggleFollow(kick)
        library.updateRefreshedRooms(rooms)
        assertTrue(library.followedRooms.value.isEmpty())
        assertTrue(library.followGroups.value.single().roomKeys.isEmpty())
    }

    @Test
    fun `backup transfers groups by room key and keeps local credentials out of imports and exports`() = runBlocking {
        val source = createLibraryRepo("group_export.preferences_pb")
        val prefs = createPrefsRepo("group_source.preferences_pb")
        val target = createLibraryRepo("group_import.preferences_pb")
        val local = createPrefsRepo("group_local.preferences_pb")
        source.awaitLoaded()
        prefs.awaitLoaded()
        target.awaitLoaded()
        local.awaitLoaded()
        val rules = DanmakuFilters(
            keywords = listOf("BlockMe"), nicknames = listOf(MutedNickname("One", Platform.TWITCH)), hideSystem = true
        )
        prefs.updatePreferences { it.copy(githubToken = "source-only-token", danmakuFilters = rules) }
        val room = LiveRoom(Platform.HUYA, "music", "123", "Concert", streamerName = "Artist",
            extraData = mapOf("wsToken" to "chat-secret", "wsUrls" to "chat-endpoint", "id" to "123"))
        source.toggleFollow(room)
        source.editFollowGroups(FollowGroupEdit.Save(null, "音乐", setOf(room.followKey)))
        source.recordWatch(room)
        val exported = BackupManager(prefs, source).exportBackupJson()
        assertFalse("source-only-token" in exported || "chat-secret" in exported || "chat-endpoint" in exported)
        local.updatePreferences { it.copy(githubToken = "on-device", githubRepo = "private") }
        val manager = BackupManager(local, target)
        assertEquals(2, manager.importBackupJson(exported).getOrThrow())
        assertEquals(source.followGroups.value, target.followGroups.value)
        assertEquals(rules, local.preferencesFlow.value.danmakuFilters)
        assertEquals(mapOf("id" to "123"), target.followedRooms.value.single().extraData)
        assertEquals(mapOf("id" to "123"), target.watchHistory.value.single().extraData)
        val legacy = """{"schemaVersion":1,"preferences":{"githubToken":"from-file"},
          "followedRooms":[{"platform":"HUYA","roomId":"123","streamerName":"Artist","title":"live"}]}"""
        assertEquals(1, manager.importBackupJson(legacy).getOrThrow())
        assertEquals(1, target.watchHistory.value.size)
        assertEquals(rules, local.preferencesFlow.value.danmakuFilters)
        assertEquals("on-device", local.preferencesFlow.value.githubToken)
        assertEquals("private", local.preferencesFlow.value.githubRepo)
        assertEquals(setOf("huya:123"), target.followGroups.value.single().roomKeys)
        assertTrue(manager.importBackupJson(exported.replace("BlockMe", "x".repeat(65))).isFailure)
        assertEquals("123", target.followedRooms.value.single().roomId)
        target.togglePin(Platform.HUYA, "123")
        assertTrue(manager.importBackupJson(exported, merge = true).getOrThrow() > 0)
        assertEquals(1, target.followedRooms.value.size)
        assertTrue(target.followedRooms.value.single().isPinned)
        assertEquals(setOf("huya:music"), target.followGroups.value.single().roomKeys)
        assertTrue(manager.importBackupJson(exported.replace("音乐", "未分组")).isFailure)
        assertEquals("音乐", target.followGroups.value.single().name)
        assertTrue(manager.importBackupJson("""{"schemaVersion":2}""").isFailure)
        assertEquals(1, target.followedRooms.value.size)
    }

    @Test
    fun previewIsReadOnlyAndRepeatedMergesKeepLocalSettingsMembershipAndFilters() = runBlocking {
        val prefs = createPrefsRepo("merge_prefs.preferences_pb")
        val lib = createLibraryRepo("merge_lib.preferences_pb")
        prefs.awaitLoaded()
        lib.awaitLoaded()
        val room = LiveRoom(Platform.BILIBILI, "100", title = "A", streamerName = "Local")
        lib.toggleFollow(room)
        lib.editFollowGroups(FollowGroupEdit.Save(null, "游戏", setOf(room.followKey)))
        val original = DanmakuFilters(enabled = false, keywords = listOf("Local", "SAME"), hideSystem = true)
        prefs.updatePreferences { it.copy(dynamicColor = false, danmakuFilters = original) }
        val manager = BackupManager(prefs, lib)
        val json = """{
            "schemaVersion":2,
            "preferences":{"dynamicColor":true,"danmakuFilters":{"keywords":["same","Other"],"hideSuperChat":true}},
            "followedRooms":[{"platform":"HUYA","roomId":"10","streamerName":"B","title":"live"}],
            "followGroups":[{"id":"g","name":"游戏","roomKeys":["huya:10"]}]
        }"""
        val preview = manager.prepareBackupJson(json)
        assertEquals(1, preview.followedCount)
        assertEquals(1, preview.groupCount)
        assertEquals(2, preview.keywordCount)
        assertEquals(null, preview.searchCount)
        assertEquals(original, prefs.preferencesFlow.value.danmakuFilters)
        assertEquals(setOf(room.followKey), lib.followGroups.value.single().roomKeys)
        repeat(2) { assertEquals(2, manager.restore(preview, merge = true).getOrThrow()) }
        assertEquals(setOf(room.followKey, "huya:10"), lib.followGroups.value.single().roomKeys)
        assertFalse(prefs.preferencesFlow.value.dynamicColor)
        assertEquals(
            original.copy(keywords = listOf("Local", "SAME", "Other"), hideSuperChat = true),
            prefs.preferencesFlow.value.danmakuFilters
        )
        // Old files don't carry filters. Missing history and follows must not become empty lists.
        assertEquals(0, manager.importBackupJson("""{"preferences":{"dynamicColor":true}}""").getOrThrow())
        assertTrue(prefs.preferencesFlow.value.dynamicColor)
        assertEquals(3, prefs.preferencesFlow.value.danmakuFilters.keywords.size)
        assertEquals(2, lib.followedRooms.value.size)
        assertEquals(1, manager.restore(preview, merge = false).getOrThrow())
        assertEquals(listOf("same", "Other"), prefs.preferencesFlow.value.danmakuFilters.keywords)
        assertEquals(setOf("huya:10"), lib.followGroups.value.single().roomKeys)
    }

    @Test
    fun mergePrioritizesLocalRecentItemsAndReplaceHonorsEmptyLists() = runBlocking {
        val prefs = createPrefsRepo("recent_prefs.preferences_pb")
        val lib = createLibraryRepo("recent_lib.preferences_pb")
        prefs.awaitLoaded()
        lib.awaitLoaded()
        val room = LiveRoom(Platform.TWITCH, "local", title = "Live", streamerName = "Local")
        lib.recordWatch(room)
        lib.addSearchQuery("recent")
        val manager = BackupManager(prefs, lib)
        val histories = (1..101).joinToString(",") {
            """{"platform":"TWITCH","roomId":"m$it","streamerName":"A","title":"Test"}"""
        }
        val searches = (1..22).joinToString(",") { "\"q$it\"" }
        val json = """{"watchHistory":[$histories],"searchHistory":[$searches]}"""
        repeat(2) { assertEquals(100, manager.importBackupJson(json, merge = true).getOrThrow()) }
        assertEquals("recent", lib.searchHistory.value.first())
        assertEquals(20, lib.searchHistory.value.size)
        assertEquals("local", lib.watchHistory.value.first().roomId)
        assertEquals(100, lib.watchHistory.value.size)
        assertEquals(0, manager.importBackupJson("""{"searchHistory":[]}""", merge = false).getOrThrow())
        assertTrue(lib.searchHistory.value.isEmpty())
        assertEquals(100, lib.watchHistory.value.size)
    }

    @Test
    fun backupLimitsAndInvalidFieldsAreRejectedBeforeChangingTheLibrary() = runBlocking {
        val prefs = createPrefsRepo("limit_prefs.preferences_pb")
        val lib = createLibraryRepo("limit_lib.preferences_pb")
        prefs.awaitLoaded()
        lib.awaitLoaded()
        val rules = DanmakuFilters(keywords = (1..DanmakuFilters.MAX_RULES).map { "Rule$it" })
        prefs.updatePreferences { it.copy(danmakuFilters = rules) }
        lib.toggleFollow(LiveRoom(Platform.HUYA, "123", title = "A", streamerName = "A"))
        val manager = BackupManager(prefs, lib)
        val extra = """{"preferences":{"danmakuFilters":{"keywords":["new"]}},
            "followedRooms":[{"platform":"HUYA","roomId":"456","streamerName":"B","title":"live"}]}"""
        assertTrue(manager.importBackupJson(extra, merge = true).isFailure)
        assertEquals(rules, rules.mergedWith(rules))
        assertEquals(rules, prefs.preferencesFlow.value.danmakuFilters)
        for (bad in listOf(
            """{"appName":"Other","followedRooms":[]}""",
            """{"followedRooms":null}""",
            """{"schemaVersion":0,"followedRooms":[]}""",
            """{"followGroups":[]}""",
            """{"preferences":{"danmakuFilters":null}}"""
        )) assertTrue(manager.importBackupJson(bad).isFailure)
        assertEquals("123", lib.followedRooms.value.single().roomId)
        assertEquals(extra, BackupManager.readBounded(extra.reader()))
        assertTrue(runCatching { BackupManager.readBounded("x".repeat(8 * 1024 * 1024 + 1).reader()) }.isFailure)
    }

    @Test
    fun `BackupManager rejects malformed or unrelated JSON without corrupting existing data`() = runBlocking {
        val prefs = createPrefsRepo("invalid_backup_prefs.preferences_pb")
        val lib = createLibraryRepo("invalid_backup_lib.preferences_pb")
        prefs.awaitLoaded()
        lib.awaitLoaded()

        prefs.updatePreferences { it.copy(defaultPlatform = Platform.HUYA) }
        val manager = BackupManager(prefs, lib)

        assertTrue(manager.importBackupJson("").isFailure)
        assertTrue(manager.importBackupJson("not json at all").isFailure)
        assertTrue(manager.importBackupJson("{\"unrelated_key\": 123}").isFailure)

        // Existing preference remains untouched
        assertEquals(Platform.HUYA, prefs.preferencesFlow.value.defaultPlatform)
    }

    @Test
    fun `BackupManager and repositories persist and restore Douyin and Kuaishou preferences rooms and categories`() = runBlocking {
        val prefsFile = File(tempFolder.root, "five_platform_prefs.preferences_pb")
        val sourcePrefs = AppPreferencesRepository(
            dataStore = PreferenceDataStoreFactory.create(scope = dsScope) { prefsFile },
            scope = dsScope
        )
        val sourceLib = createLibraryRepo("five_platform_source_lib.preferences_pb")
        sourcePrefs.awaitLoaded()
        sourceLib.awaitLoaded()

        sourcePrefs.updatePreferences { it.copy(defaultPlatform = Platform.KUAISHOU) }
        sourcePrefs.setCookie(Platform.DOUYIN, "sessionid=dy_cookie_persist_1; sid_tt=dy_sid_1")
        sourcePrefs.setCookie(Platform.KUAISHOU, "passToken=ks_pass_persist_1; kuaishou.live.web_st=ks_st_1")

        val douyinRoom = LiveRoom(
            platform = Platform.DOUYIN,
            roomId = "954422906607",
            realRoomId = "7391827364512345678",
            title = "抖音无损测试间",
            streamerName = "抖音技术主播",
            status = LiveStatus.LIVE
        )
        val kuaishouRoom = LiveRoom(
            platform = Platform.KUAISHOU,
            roomId = "3xabtjri8u2svtg",
            title = "快手电竞赛事",
            streamerName = "快手官方",
            status = LiveStatus.OFFLINE
        )
        val douyinCat = LiveCategory(
            platform = Platform.DOUYIN,
            id = "dy_game_101",
            parentId = "dy_game",
            name = "英雄联盟",
            parentName = "游戏"
        )
        val kuaishouCat = LiveCategory(
            platform = Platform.KUAISHOU,
            id = "ks_WZRY",
            parentId = "GAME",
            name = "王者荣耀",
            parentName = "游戏"
        )

        sourceLib.toggleFollow(douyinRoom)
        sourceLib.toggleFollow(kuaishouRoom)
        sourceLib.togglePin(Platform.KUAISHOU, "3xabtjri8u2svtg")
        sourceLib.toggleFavoriteCategory(douyinCat)
        sourceLib.toggleFavoriteCategory(kuaishouCat)
        sourceLib.recordWatch(douyinRoom)

        val exportedJson = BackupManager(sourcePrefs, sourceLib).exportBackupJson()
        assertTrue(exportedJson.contains("\"KUAISHOU\""))
        assertTrue(exportedJson.contains("\"DOUYIN\""))
        assertTrue(exportedJson.contains("954422906607"))
        assertTrue(exportedJson.contains("3xabtjri8u2svtg"))

        val targetPrefs = createPrefsRepo("five_platform_target_prefs.preferences_pb")
        val targetLib = createLibraryRepo("five_platform_target_lib.preferences_pb")
        targetPrefs.awaitLoaded()
        targetLib.awaitLoaded()

        val restoredCount = BackupManager(targetPrefs, targetLib).importBackupJson(exportedJson).getOrThrow()
        // 2 followed rooms + 2 favorite categories + 1 watch history = 5
        assertEquals(5, restoredCount)
        assertEquals(Platform.KUAISHOU, targetPrefs.preferencesFlow.value.defaultPlatform)
        assertEquals(
            listOf("kuaishou:3xabtjri8u2svtg", "douyin:954422906607"),
            targetLib.followedRooms.value.map { it.uniqueKey }
        )
        assertTrue(targetLib.followedRooms.value.first().isPinned)
        assertEquals(listOf(douyinCat, kuaishouCat), targetLib.favoriteCategories.value)
        assertEquals(listOf("douyin:954422906607"), targetLib.watchHistory.value.map { it.uniqueKey })
    }

    @Test
    fun `UserLibraryRepository matches case-insensitive principalIds and never collides offline zero realRoomIds`() = runBlocking {
        val lib = createLibraryRepo("case_and_zero_id_lib.preferences_pb")
        lib.awaitLoaded()

        val ksRoomLower = LiveRoom(
            platform = Platform.KUAISHOU,
            roomId = "3xabtjri8u2svtg",
            realRoomId = "3xabtjri8u2svtg",
            title = "快手小写房间",
            streamerName = "主播A"
        )
        lib.toggleFollow(ksRoomLower)
        assertTrue(lib.isFollowed(Platform.KUAISHOU, "3XABTJRI8U2SVTG"))

        val offlineDouyinA = LiveRoom(
            platform = Platform.DOUYIN,
            roomId = "11111111",
            realRoomId = "0",
            title = "离线主播A",
            streamerName = "A",
            status = LiveStatus.OFFLINE
        )
        val offlineDouyinB = LiveRoom(
            platform = Platform.DOUYIN,
            roomId = "22222222",
            realRoomId = "0",
            title = "离线主播B",
            streamerName = "B",
            status = LiveStatus.OFFLINE
        )
        lib.toggleFollow(offlineDouyinA)
        assertEquals(false, lib.isFollowed(Platform.DOUYIN, "22222222"))
        lib.toggleFollow(offlineDouyinB)
        assertEquals(3, lib.followedRooms.value.size)
    }

    @Test
    fun `AppPreferencesRepository maps legacy non-blank cookies to UNVERIFIED and persists authHealthFlow without saving VERIFYING`() = runBlocking {
        val dsFile = File(tempFolder.root, "legacy_upgrade_auth.preferences_pb")
        val rawStore = PreferenceDataStoreFactory.create(scope = dsScope) { dsFile }

        // Simulate upgrade from legacy app version: cookies exist in DataStore without platform_auth_health_json
        rawStore.edit { prefs ->
            prefs[AppPreferencesRepository.KEY_PLATFORM_COOKIES] =
                """{"bilibili":"SESSDATA=legacy_bili; DedeUserID=1001","douyu":"acf_auth=legacy_dy; acf_jwt_token=jwt_1"}"""
        }

        val repo = AppPreferencesRepository(dataStore = rawStore, scope = dsScope)
        repo.awaitLoaded()

        val initialHealth = repo.authHealthFlow.value
        assertEquals(Platform.entries.toSet(), initialHealth.keys)
        assertEquals(PlatformAuthStatus.UNVERIFIED, initialHealth.getValue(Platform.BILIBILI).status)
        assertEquals(PlatformAuthStatus.UNVERIFIED, initialHealth.getValue(Platform.DOUYU).status)
        assertEquals(PlatformAuthStatus.NOT_LOGGED_IN, initialHealth.getValue(Platform.HUYA).status)
        assertEquals(PlatformAuthStatus.NOT_LOGGED_IN, initialHealth.getValue(Platform.DOUYIN).status)
        assertEquals(PlatformAuthStatus.NOT_LOGGED_IN, initialHealth.getValue(Platform.KUAISHOU).status)

        // Persist VALID health for Bilibili and EXPIRED for Douyu
        repo.updateAuthHealth(Platform.BILIBILI) {
            it.copy(
                status = PlatformAuthStatus.VALID,
                accountName = "流光测试员",
                accountId = "1001",
                lastCheckedAtEpochMs = 1_760_000_000_000L,
                lastVerifiedValidAtEpochMs = 1_760_000_000_000L,
                lastAutoRenewedAtEpochMs = 1_760_000_000_000L,
                expiresAtEpochSec = 1_765_000_000L,
                statusMessage = "凭证已自动续期"
            )
        }
        repo.updateAuthHealth(Platform.DOUYU) {
            it.copy(
                status = PlatformAuthStatus.EXPIRED,
                accountName = "旧斗鱼号",
                statusMessage = "JWT 已过期",
                lastCheckedAtEpochMs = 1_760_000_001_000L
            )
        }
        assertEquals(PlatformAuthStatus.VALID, repo.getAuthHealth(Platform.BILIBILI).status)
        assertEquals(PlatformAuthStatus.EXPIRED, repo.getAuthHealth(Platform.DOUYU).status)

        // Mark Bilibili as transient VERIFYING in memory, then simulate process death / restart
        repo.updateAuthHealth(Platform.BILIBILI) {
            it.copy(status = PlatformAuthStatus.VERIFYING)
        }
        assertEquals(
            "In-memory flow must expose VERIFYING for UI spinner",
            PlatformAuthStatus.VERIFYING,
            repo.authHealthFlow.value.getValue(Platform.BILIBILI).status
        )
        val rawPersistedHealthJson = rawStore.data.first()[AppPreferencesRepository.KEY_PLATFORM_AUTH_HEALTH].orEmpty()
        assertFalse(
            "Transient VERIFYING must never be serialized onto disk",
            rawPersistedHealthJson.contains("VERIFYING")
        )

        // Reload fresh repository on the same DataStore: must fall back to previous durable VALID (never stuck on VERIFYING!)
        val reloadedRepo = AppPreferencesRepository(dataStore = rawStore, scope = dsScope)
        reloadedRepo.awaitLoaded()
        val reloadedBili = reloadedRepo.getAuthHealth(Platform.BILIBILI)
        assertEquals(PlatformAuthStatus.VALID, reloadedBili.status)
        assertEquals("流光测试员", reloadedBili.accountName)
        assertEquals("1001", reloadedBili.accountId)
        assertEquals(1_765_000_000L, reloadedBili.expiresAtEpochSec)

        val reloadedDouyu = reloadedRepo.getAuthHealth(Platform.DOUYU)
        assertEquals(PlatformAuthStatus.EXPIRED, reloadedDouyu.status)
        assertEquals("旧斗鱼号", reloadedDouyu.accountName)
    }

    @Test
    fun `AppPreferencesRepository enforces CAS updateCookieIfMatch clearCookie cleanup and setCookie reset`() = runBlocking {
        val repo = createPrefsRepo("cas_and_clear_auth.preferences_pb")
        repo.awaitLoaded()

        repo.setCookie(Platform.KUAISHOU, "passToken=old_pt; kuaishou.live.web_st=old_st")
        repo.updateAuthHealth(Platform.KUAISHOU) {
            it.copy(
                status = PlatformAuthStatus.VALID,
                accountName = "快手老用户",
                accountId = "8899"
            )
        }

        // 1. CAS succeeds when expectedCookie matches (trimmed), keeping health record for coordinator update
        val casOk = repo.updateCookieIfMatch(
            platform = Platform.KUAISHOU,
            expectedCookie = "  passToken=old_pt; kuaishou.live.web_st=old_st  ",
            newCookie = "passToken=old_pt; kuaishou.live.web_st=renewed_st_v2"
        )
        assertTrue(casOk)
        assertEquals("passToken=old_pt; kuaishou.live.web_st=renewed_st_v2", repo.getCookie(Platform.KUAISHOU))
        assertEquals(PlatformAuthStatus.VALID, repo.getAuthHealth(Platform.KUAISHOU).status)
        assertEquals("快手老用户", repo.getAuthHealth(Platform.KUAISHOU).accountName)

        // 2. CAS fails if user switched account concurrently via setCookie (even directly from VALID Account A -> Account B)
        repo.setCookie(Platform.KUAISHOU, "passToken=new_user_pt; kuaishou.live.web_st=new_user_st")
        val switchedHealth = repo.getAuthHealth(Platform.KUAISHOU)
        assertEquals(
            "User switching directly from VALID Account A to Account B via setCookie must reset status to clean UNVERIFIED",
            PlatformAuthStatus.UNVERIFIED,
            switchedHealth.status
        )
        assertEquals(
            "Stale Account A nickname must never leak onto freshly switched Account B",
            "",
            switchedHealth.accountName
        )

        // Stale updateAuthHealth bound to Account A's cookie must be rejected
        repo.updateAuthHealth(
            platform = Platform.KUAISHOU,
            expectedCookie = "passToken=old_pt; kuaishou.live.web_st=renewed_st_v2"
        ) {
            it.copy(status = PlatformAuthStatus.VALID, accountName = "幽灵老账号")
        }
        assertEquals(PlatformAuthStatus.UNVERIFIED, repo.getAuthHealth(Platform.KUAISHOU).status)
        assertEquals("", repo.getAuthHealth(Platform.KUAISHOU).accountName)

        val staleCasAfterSwitch = repo.updateCookieIfMatch(
            platform = Platform.KUAISHOU,
            expectedCookie = "passToken=old_pt; kuaishou.live.web_st=renewed_st_v2",
            newCookie = "passToken=old_pt; kuaishou.live.web_st=stale_bg_renewal"
        )
        assertFalse("Stale background renewal must not overwrite switched account cookie", staleCasAfterSwitch)
        assertEquals("passToken=new_user_pt; kuaishou.live.web_st=new_user_st", repo.getCookie(Platform.KUAISHOU))

        // 3. clearCookie atomically removes both cookie and health record -> NOT_LOGGED_IN, and rejects late CAS
        repo.clearCookie(Platform.KUAISHOU)
        assertEquals("", repo.getCookie(Platform.KUAISHOU))
        assertEquals(
            PlatformAuthHealth(platform = Platform.KUAISHOU, status = PlatformAuthStatus.NOT_LOGGED_IN),
            repo.getAuthHealth(Platform.KUAISHOU)
        )
        val staleCasAfterLogout = repo.updateCookieIfMatch(
            platform = Platform.KUAISHOU,
            expectedCookie = "passToken=new_user_pt; kuaishou.live.web_st=new_user_st",
            newCookie = "passToken=new_user_pt; kuaishou.live.web_st=zombie_cookie"
        )
        assertFalse("Stale background renewal must not resurrect cleared cookie after logout", staleCasAfterLogout)
        assertEquals("", repo.getCookie(Platform.KUAISHOU))

        // 4. Non-blocking passive auth anomaly stream emits events
        val anomalyDeferred = async(start = CoroutineStart.UNDISPATCHED) {
            repo.authAnomalyEvents.first()
        }
        repo.notifyAuthAnomaly(Platform.DOUYIN, "sessionid=expired_dy", "HTTP 401 guest fallback")
        val anomaly: PlatformAuthAnomaly = anomalyDeferred.await()
        assertEquals(Platform.DOUYIN, anomaly.platform)
        assertEquals("sessionid=expired_dy", anomaly.failedCookie)
        assertEquals("HTTP 401 guest fallback", anomaly.reason)
    }

    @Test
    fun `AppPreferencesRepository isolates login-free Twitch and Kick platforms from cookies authHealth and anomaly alerts`() = runBlocking {
        val dsFile = File(tempFolder.root, "login_free_isolation.preferences_pb")
        val rawStore = PreferenceDataStoreFactory.create(scope = dsScope) { dsFile }

        // Seed dirty historical cookies & EXPIRED/INVALID_FORMAT health records for Twitch & Kick alongside valid Bilibili
        rawStore.edit { prefs ->
            prefs[AppPreferencesRepository.KEY_PLATFORM_COOKIES] =
                """{"bilibili":"SESSDATA=bili_ok; DedeUserID=7","twitch":"auth-token=dirty_twitch","kick":"session_token=dirty_kick"}"""
            prefs[AppPreferencesRepository.KEY_PLATFORM_AUTH_HEALTH] =
                """{
                    "bilibili":{"platform":"BILIBILI","status":"VALID","accountName":"BiliTester","accountId":"7"},
                    "twitch":{"platform":"TWITCH","status":"EXPIRED","accountName":"DirtyTw","statusMessage":"expired"},
                    "kick":{"platform":"KICK","status":"INVALID_FORMAT","accountName":"DirtyKk","statusMessage":"invalid"}
                }""".trimIndent()
        }

        val repo = AppPreferencesRepository(dataStore = rawStore, scope = dsScope)
        repo.awaitLoaded()

        // 1. decodeCookies & decodeAuthHealth filter out supportsAccountLogin == false platforms
        assertEquals(mapOf(Platform.BILIBILI to "SESSDATA=bili_ok; DedeUserID=7"), repo.cookiesFlow.value)
        assertEquals("", repo.getCookie(Platform.TWITCH))
        assertEquals("", repo.getCookie(Platform.KICK))
        assertEquals("SESSDATA=bili_ok; DedeUserID=7", repo.getCookie(Platform.BILIBILI))

        // 2. buildCompleteAuthHealthMap includes all Platform.entries keys with NOT_LOGGED_IN and hasExpiredAlert == false for Twitch/Kick
        val healthMap = repo.authHealthFlow.value
        assertEquals(Platform.entries.toSet(), healthMap.keys)
        for (platform in listOf(Platform.TWITCH, Platform.KICK)) {
            val health = healthMap.getValue(platform)
            assertEquals(PlatformAuthHealth(platform = platform, status = PlatformAuthStatus.NOT_LOGGED_IN), health)
            assertFalse(health.hasExpiredAlert)
            assertEquals(health, repo.getAuthHealth(platform))
        }
        assertEquals(PlatformAuthStatus.VALID, healthMap.getValue(Platform.BILIBILI).status)

        // 3. setCookie, updateCookieIfMatch, updateAuthHealth, clearCookie, and notifyAuthAnomaly safely short-circuit
        repo.setCookie(Platform.TWITCH, "auth-token=should_be_ignored")
        repo.setCookie(Platform.KICK, "session_token=should_be_ignored")
        assertFalse(repo.updateCookieIfMatch(Platform.TWITCH, "", "auth-token=cas_ignored"))
        assertFalse(repo.updateCookieIfMatch(Platform.KICK, "session_token=dirty_kick", "session_token=cas_ignored"))
        repo.updateAuthHealth(Platform.TWITCH) {
            it.copy(status = PlatformAuthStatus.EXPIRED, accountName = "ShouldNeverApply")
        }
        repo.updateAuthHealth(Platform.KICK, expectedCookie = "") {
            it.copy(status = PlatformAuthStatus.VALID, accountName = "ShouldNeverApply")
        }
        repo.clearCookie(Platform.TWITCH)

        assertEquals("", repo.getCookie(Platform.TWITCH))
        assertEquals("", repo.getCookie(Platform.KICK))
        assertEquals(
            PlatformAuthHealth(platform = Platform.TWITCH, status = PlatformAuthStatus.NOT_LOGGED_IN),
            repo.getAuthHealth(Platform.TWITCH)
        )
        assertEquals(
            PlatformAuthHealth(platform = Platform.KICK, status = PlatformAuthStatus.NOT_LOGGED_IN),
            repo.getAuthHealth(Platform.KICK)
        )
        assertFalse(repo.authHealthFlow.value.values.any { !it.platform.supportsAccountLogin && it.hasExpiredAlert })

        // Direct buildCompleteAuthHealthMap call with dirty maps must also neutralize login-free platforms
        val directBuilt = AppPreferencesRepository.buildCompleteAuthHealthMap(
            cookies = mapOf(Platform.TWITCH to "dirty", Platform.KICK to "dirty"),
            durableHealth = mapOf(
                Platform.TWITCH to PlatformAuthHealth(Platform.TWITCH, PlatformAuthStatus.EXPIRED),
                Platform.KICK to PlatformAuthHealth(Platform.KICK, PlatformAuthStatus.VERIFYING)
            ),
            verifying = mapOf(
                Platform.TWITCH to PlatformAuthHealth(Platform.TWITCH, PlatformAuthStatus.VERIFYING)
            )
        )
        assertEquals(Platform.entries.toSet(), directBuilt.keys)
        assertEquals(PlatformAuthStatus.NOT_LOGGED_IN, directBuilt.getValue(Platform.TWITCH).status)
        assertEquals(PlatformAuthStatus.NOT_LOGGED_IN, directBuilt.getValue(Platform.KICK).status)

        // notifyAuthAnomaly must ignore Twitch/Kick and only emit login-supported platforms
        val nextAnomaly = async(start = CoroutineStart.UNDISPATCHED) {
            repo.authAnomalyEvents.first()
        }
        repo.notifyAuthAnomaly(Platform.TWITCH, "auth-token=tw", "HTTP 401")
        repo.notifyAuthAnomaly(Platform.KICK, "session_token=kk", "HTTP 403")
        repo.notifyAuthAnomaly(Platform.BILIBILI, "SESSDATA=bili_expired", "code=-101")
        val emitted = nextAnomaly.await()
        assertEquals(Platform.BILIBILI, emitted.platform)
        assertEquals("SESSDATA=bili_expired", emitted.failedCookie)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `LivePlatformRegistry bounds getAggregatedPopularRooms and searchAllPlatforms to 6000ms per platform`() = runTest {
        fun stubExtractor(
            platform: Platform,
            delayMs: Long,
            roomId: String,
            shouldThrow: Boolean = false
        ): LivePlatformExtractor = object : LivePlatformExtractor {
            override val platform: Platform = platform
            override suspend fun getPopularRooms(page: Int): Result<List<LiveRoom>> {
                delay(delayMs)
                if (shouldThrow) throw IllegalStateException("Network unreachable for ${platform.id}")
                return Result.success(
                    listOf(
                        LiveRoom(
                            platform = platform,
                            roomId = roomId,
                            title = "${platform.displayName} Popular",
                            streamerName = "Anchor_${platform.id}"
                        )
                    )
                )
            }

            override suspend fun getCategories(): Result<List<LiveCategoryGroup>> = Result.success(emptyList())
            override suspend fun getCategoryRooms(category: LiveCategory, page: Int): Result<List<LiveRoom>> =
                Result.success(emptyList())

            override suspend fun searchRooms(keyword: String, page: Int): Result<List<LiveRoom>> {
                delay(delayMs)
                if (shouldThrow) throw IllegalStateException("Search unreachable for ${platform.id}")
                return Result.success(
                    listOf(
                        LiveRoom(
                            platform = platform,
                            roomId = roomId,
                            title = "$keyword on ${platform.displayName}",
                            streamerName = "Anchor_${platform.id}"
                        )
                    )
                )
            }

            override suspend fun getRoomDetail(roomId: String): Result<LiveRoom> =
                Result.failure(UnsupportedOperationException())

            override suspend fun resolvePlayableStream(
                roomId: String,
                preferredQualityId: String?,
                preferredLineId: String?
            ): Result<PlayableStream> = Result.failure(UnsupportedOperationException())

            override fun createDanmakuClient(room: LiveRoom): DanmakuClient = object : DanmakuClient {
                override val events = emptyFlow<io.github.kasuganobot.stream.core.model.DanmakuEvent>()
                override fun connect() = Unit
                override fun disconnect() = Unit
            }
        }

        val registry = LivePlatformRegistry(
            listOf(
                stubExtractor(Platform.BILIBILI, delayMs = 120L, roomId = "6"),
                stubExtractor(Platform.KICK, delayMs = 250L, roomId = "xqc"),
                stubExtractor(Platform.TWITCH, delayMs = 12_000L, roomId = "shroud"), // hangs 12s (> 6s budget)
                stubExtractor(Platform.HUYA, delayMs = 80L, roomId = "lpl", shouldThrow = true)
            )
        )

        val startPopular = currentTime
        val popular = registry.getAggregatedPopularRooms(page = 1)
        val elapsedPopular = currentTime - startPopular
        assertEquals(6_000L, elapsedPopular)
        assertEquals(listOf("bilibili:6", "kick:xqc"), popular.map { it.uniqueKey })

        val startSearch = currentTime
        val searched = registry.searchAllPlatforms(keyword = "esports", page = 1)
        val elapsedSearch = currentTime - startSearch
        assertEquals(6_000L, elapsedSearch)
        assertEquals(listOf("6"), searched.getValue(Platform.BILIBILI).map { it.roomId })
        assertEquals(listOf("xqc"), searched.getValue(Platform.KICK).map { it.roomId })
        assertTrue(searched.getValue(Platform.TWITCH).isEmpty())
        assertTrue(searched.getValue(Platform.HUYA).isEmpty())
    }

    @Test
    fun `AppPreferencesRepository and UserLibraryRepository serialize concurrent mutations via Mutex without losing updates`() = runBlocking {
        val prefs = createPrefsRepo("concurrent_mutex_prefs.preferences_pb")
        val library = createLibraryRepo("concurrent_mutex_lib.preferences_pb")
        prefs.awaitLoaded()
        library.awaitLoaded()

        // 1. Concurrent preference + cookie mutations across multiple IO threads
        val prefJobs = (1..20).map { idx ->
            async(Dispatchers.IO) {
                prefs.updatePreferences { current ->
                    val nextKeywords = (current.danmakuFilters.keywords + "kw_$idx").distinct()
                    current.copy(
                        favoritesRefreshIntervalSec = 60 + idx,
                        danmakuFilters = current.danmakuFilters.copy(keywords = nextKeywords)
                    )
                }
            }
        }
        prefJobs.awaitAll()
        assertEquals(
            20,
            prefs.preferencesFlow.value.danmakuFilters.keywords.size
        )

        // 2. Concurrent follow + search history mutations on UserLibraryRepository
        val libJobs = (1..20).map { idx ->
            async(Dispatchers.IO) {
                library.toggleFollow(
                    LiveRoom(
                        platform = Platform.BILIBILI,
                        roomId = "room_$idx",
                        title = "Concurrent Room $idx",
                        streamerName = "Anchor $idx"
                    )
                )
                library.addSearchQuery("concurrent_q_$idx")
            }
        }
        libJobs.awaitAll()

        assertEquals(20, library.followedRooms.value.size)
        assertEquals(20, library.searchHistory.value.size)
    }
}
