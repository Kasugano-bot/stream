package io.github.kasuganobot.stream.data

import android.content.ContextWrapper
import android.os.Environment
import androidx.datastore.core.DataStore
import androidx.datastore.core.InterProcessCoordinator
import androidx.datastore.core.ReadScope
import androidx.datastore.core.Storage
import androidx.datastore.core.StorageConnection
import androidx.datastore.core.WriteScope
import androidx.datastore.core.okio.OkioStorage
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.PreferencesSerializer
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.preferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import io.github.kasuganobot.stream.di.RecordingIndexWriter
import io.github.kasuganobot.stream.core.model.AppPreferences
import io.github.kasuganobot.stream.core.model.DanmakuConfig
import io.github.kasuganobot.stream.core.model.DanmakuFilters
import io.github.kasuganobot.stream.core.model.DecodeMode
import io.github.kasuganobot.stream.core.model.MutedNickname
import io.github.kasuganobot.stream.core.model.FollowGroup
import io.github.kasuganobot.stream.core.model.FollowGroupEdit
import io.github.kasuganobot.stream.core.model.FollowGroups
import io.github.kasuganobot.stream.core.model.followKey
import io.github.kasuganobot.stream.core.model.matchesRoomId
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
import java.io.FileNotFoundException
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import okio.FileSystem
import okio.Path.Companion.toPath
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
    fun macNativeBackupRoundTripWithAndroid() = runBlocking {
        val prefs = createPrefsRepo("native_prefs.preferences_pb")
        val lib = createLibraryRepo("native_lib.preferences_pb")
        prefs.awaitLoaded()
        lib.awaitLoaded()
        val rules = DanmakuFilters(
            keywords = listOf("BlockMe"), nicknames = listOf(MutedNickname("One", Platform.TWITCH)), hideSystem = true
        )
        prefs.updatePreferences { it.copy(danmakuFilters = rules) }
        val room = LiveRoom(Platform.HUYA, "music", "123", "Concert", streamerName = "Artist")
        lib.toggleFollow(room)
        lib.editFollowGroups(FollowGroupEdit.Save(null, "音乐", setOf(room.followKey)))
        lib.recordWatch(room)
        val manager = BackupManager(prefs, lib)
        val output = File(System.getProperty("purestream.interop.output", "build/interop/Android.json"))
        output.parentFile.mkdirs()
        output.writeText(manager.exportBackupJson())
        val swift = javaClass.getResourceAsStream("/macos-v2.json")?.bufferedReader()?.use { it.readText() }
        requireNotNull(swift)
        manager.importBackupJson(swift).getOrThrow()
        val imported = lib.followedRooms.value.single()
        assertEquals("music", imported.roomId)
        assertEquals("123", imported.realRoomId)
        assertTrue(imported.isPinned)
        assertEquals("音乐", lib.followGroups.value.single().name)
        assertEquals(setOf(imported.followKey), lib.followGroups.value.single().roomKeys)
        assertEquals(imported.roomId, lib.watchHistory.value.single().roomId)
        assertEquals(rules, prefs.preferencesFlow.value.danmakuFilters)
        assertEquals(0.65f, prefs.preferencesFlow.value.danmakuConfig.opacity, 0.001f)
        assertFalse(prefs.preferencesFlow.value.dynamicColor)
        assertEquals("直播测试", lib.searchHistory.value.first())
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
    fun backupExportUsesCompactJsonBeforeRejectingUnrestorableFiles() {
        val payload = PureStreamBackupPayload(searchHistory = listOf("关注", "直播"))
        val pretty = BackupManager.encodeBackup(payload)
        val compact = BackupManager.encodeBackup(payload, limit = pretty.length - 1)
        assertTrue(compact.length < pretty.length)
        assertEquals(payload, BackupManager.backupJson.decodeFromString(PureStreamBackupPayload.serializer(), compact))
        assertEquals(compact, BackupManager.encodeBackup(payload, limit = compact.length))
        assertTrue(runCatching { BackupManager.encodeBackup(payload, limit = compact.length - 1) }.isFailure)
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

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun transientReadFailureKeepsLastGoodHistoryAndResubscribesWithBackoff() = runTest {
        val key = stringPreferencesKey("search_history_json")
        var attempts = 0
        val store = object : DataStore<Preferences> {
            override val data = flow {
                when (++attempts) {
                    1 -> {
                        emit(preferencesOf(key to """["old"]"""))
                        throw IOException("disk busy")
                    }
                    2 -> throw IOException("still unavailable")
                    else -> emit(preferencesOf(key to """["new"]"""))
                }
            }

            override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences =
                error("must not persist defaults")
        }
        val library = UserLibraryRepository(store, backgroundScope)
        library.awaitLoaded()
        assertEquals(listOf("old"), library.searchHistory.value)
        advanceTimeBy(2_999L)
        runCurrent()
        assertEquals(2, attempts)
        assertEquals(listOf("old"), library.searchHistory.value)
        advanceTimeBy(1L)
        runCurrent()
        assertEquals(listOf("new"), library.searchHistory.value)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun onlySuccessfulReadAfterFailureWaitsForExportAndDoesNotUndoLocalWrites() = runTest {
        val key = stringPreferencesKey("followed")
        val mutex = kotlinx.coroutines.sync.Mutex(locked = true)
        var attempts = 0
        var saved = "old"
        val observed = mutableListOf<String?>()
        val store = object : DataStore<Preferences> {
            override val data = flow {
                if (++attempts == 1) throw IOException("storage busy")
                emit(preferencesOf(key to saved))
            }
            override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences =
                error("read only")
        }
        store.observePreferences(backgroundScope, mutex, preload = false) { observed.add(it[key]) }.await()
        advanceTimeBy(1_000L)
        runCurrent()
        assertEquals(2, attempts)
        assertTrue(observed.isEmpty())
        saved = "current"
        mutex.unlock()
        runCurrent()
        assertEquals(listOf("current"), observed)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun startupReadErrorDoesNotHangPreferencesOrPreventSubsequentLoad() = runTest {
        var attempts = 0
        val store = object : DataStore<Preferences> {
            override val data = flow {
                if (++attempts == 1) throw IOException("offline storage")
                emit(preferencesOf(AppPreferencesRepository.KEY_APP_PREFERENCES to """{"defaultPlatform":"HUYA"}"""))
            }

            override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences =
                error("must not persist defaults")
        }
        val settings = AppPreferencesRepository(store, backgroundScope)
        settings.awaitLoaded()
        assertEquals(1, attempts)
        advanceTimeBy(1_000L)
        runCurrent()
        assertEquals(Platform.HUYA, settings.preferencesFlow.value.defaultPlatform)
    }

    @Test
    fun recordingIndexRetriesAfterStorageFailureAndDeduplicatesConcurrentCompletions() = runBlocking {
        val raw = PreferenceDataStoreFactory.create(scope = dsScope) {
            File(tempFolder.root, "index-failure.preferences_pb")
        }
        val attempts = AtomicInteger()
        val library = UserLibraryRepository(FaultInjectingDataStore(raw) {
            attempts.incrementAndGet()
            it == 1
        }, dsScope)
        library.awaitLoaded()
        val file = RecordedVideoItem("a", Platform.HUYA, "1", "name", "title", "one.flv",
            "content://video/1", sizeBytes = 500L, durationSec = 30L, createdAtMs = 10L)
        val errors = mutableListOf<Throwable>()
        val writer = RecordingIndexWriter(library::addRecording) { errors.add(it) }
        writer.save(file)
        assertTrue(errors.single() is IOException)
        assertTrue(library.recordings.value.isEmpty())
        List(5) { async { writer.save(file) } }.awaitAll()
        assertEquals(2, attempts.get())
        assertEquals(listOf(file), library.recordings.value)
    }

    private class FaultInjectingDataStore(
        private val delegate: DataStore<Preferences>,
        private val shouldFailWrite: (attempt: Int) -> Boolean
    ) : DataStore<Preferences> {
        private val writeAttempts = AtomicInteger(0)

        override val data: Flow<Preferences>
            get() = delegate.data

        override suspend fun updateData(
            transform: suspend (t: Preferences) -> Preferences
        ): Preferences {
            val attempt = writeAttempts.incrementAndGet()
            if (shouldFailWrite(attempt)) {
                throw IOException("Injected DataStore write failure on attempt #$attempt")
            }
            return delegate.updateData(transform)
        }
    }

    private suspend fun closeDataStoreScope(scope: CoroutineScope) {
        scope.coroutineContext[Job]?.cancelAndJoin()
    }

    private fun sampleOverwriteBackupJson(): String = """
        {
          "schemaVersion": 2,
          "appName": "PureStream",
          "preferences": {
            "defaultPlatform": "DOUYU",
            "dynamicColor": true,
            "compactFavorites": true,
            "danmakuFilters": {
              "keywords": ["new_keyword"],
              "hideSystem": true
            }
          },
          "followedRooms": [
            {
              "platform": "HUYA",
              "roomId": "lpl",
              "realRoomId": "lpl",
              "title": "New LPL Room",
              "streamerName": "LPL Official"
            }
          ],
          "followGroups": [
            {
              "id": "g_new",
              "name": "新分组",
              "roomKeys": ["huya:lpl"]
            }
          ],
          "watchHistory": [
            {
              "platform": "HUYA",
              "roomId": "lpl",
              "realRoomId": "lpl",
              "title": "New LPL Room",
              "streamerName": "LPL Official"
            }
          ],
          "searchHistory": ["new_search"]
        }
    """.trimIndent()

    @Test
    fun `BackupManager overwrite restore leaves both stores intact when either prefsRepo or libraryRepo write fails`() = runBlocking {
        suspend fun verifyRollbackOnFailure(failStore: String) {
            val prefsFile = File(tempFolder.root, "p1_3_${failStore}_prefs.preferences_pb")
            val libFile = File(tempFolder.root, "p1_3_${failStore}_lib.preferences_pb")

            // 1. Seed initial durable state on disk
            val seedScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val seedPrefs = AppPreferencesRepository(
                dataStore = PreferenceDataStoreFactory.create(scope = seedScope) { prefsFile },
                scope = seedScope
            )
            val seedLib = UserLibraryRepository(
                dataStore = PreferenceDataStoreFactory.create(scope = seedScope) { libFile },
                scope = seedScope
            )
            seedPrefs.awaitLoaded()
            seedLib.awaitLoaded()

            val oldRoom = LiveRoom(
                platform = Platform.BILIBILI,
                roomId = "100",
                realRoomId = "200",
                title = "Old Followed Room",
                streamerName = "Old Streamer"
            )
            seedPrefs.updatePreferences {
                it.copy(
                    defaultPlatform = Platform.HUYA,
                    dynamicColor = false,
                    compactFavorites = false,
                    githubOwner = "private-owner",
                    githubRepo = "private-repo",
                    githubToken = "local_secret_token",
                    danmakuFilters = DanmakuFilters(keywords = listOf("old_kw"))
                )
            }
            seedLib.toggleFollow(oldRoom)
            seedLib.editFollowGroups(FollowGroupEdit.Save(null, "老分组", setOf(oldRoom.followKey)))
            seedLib.recordWatch(oldRoom)
            seedLib.addSearchQuery("old_search")
            closeDataStoreScope(seedScope)

            // 2. Reopen with fault injected into either prefsRepo (Phase 1) or libraryRepo (Phase 2)
            val faultScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val rawPrefsStore = PreferenceDataStoreFactory.create(scope = faultScope) { prefsFile }
            val rawLibStore = PreferenceDataStoreFactory.create(scope = faultScope) { libFile }
            val prefsStore = if (failStore == "prefs") {
                FaultInjectingDataStore(rawPrefsStore) { attempt -> attempt == 1 }
            } else {
                rawPrefsStore
            }
            val libStore = if (failStore == "library") {
                FaultInjectingDataStore(rawLibStore) { attempt -> attempt == 1 }
            } else {
                rawLibStore
            }

            val prefsRepo = AppPreferencesRepository(dataStore = prefsStore, scope = faultScope)
            val libRepo = UserLibraryRepository(dataStore = libStore, scope = faultScope)
            prefsRepo.awaitLoaded()
            libRepo.awaitLoaded()

            val manager = BackupManager(prefsRepo, libRepo)
            val preview = manager.prepareBackupJson(sampleOverwriteBackupJson())
            val res = manager.restore(preview, merge = false)
            assertTrue("Expected failure when $failStore write throws IOException", res.isFailure)

            // In-memory state of BOTH stores must stay completely intact
            assertEquals(Platform.HUYA, prefsRepo.preferencesFlow.value.defaultPlatform)
            assertFalse(prefsRepo.preferencesFlow.value.dynamicColor)
            assertEquals("local_secret_token", prefsRepo.preferencesFlow.value.githubToken)
            assertEquals(listOf("old_kw"), prefsRepo.preferencesFlow.value.danmakuFilters.keywords)
            assertEquals(listOf("bilibili:100"), libRepo.followedRooms.value.map { it.uniqueKey })
            assertEquals(listOf("老分组"), libRepo.followGroups.value.map { it.name })
            assertEquals(listOf("bilibili:100"), libRepo.watchHistory.value.map { it.uniqueKey })
            assertEquals(listOf("old_search"), libRepo.searchHistory.value)
            closeDataStoreScope(faultScope)

            // 3. Recreate fresh repositories from the same files -> on-disk state must also be 100% intact
            val verifyScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                val verifyPrefsStore = PreferenceDataStoreFactory.create(scope = verifyScope) { prefsFile }
                val verifyLibStore = PreferenceDataStoreFactory.create(scope = verifyScope) { libFile }
                val reopenedPrefs = AppPreferencesRepository(dataStore = verifyPrefsStore, scope = verifyScope)
                val reopenedLib = UserLibraryRepository(dataStore = verifyLibStore, scope = verifyScope)
                reopenedPrefs.awaitLoaded()
                reopenedLib.awaitLoaded()

                assertNull(
                    "Immediate rollback must clear pending restore journal on disk",
                    verifyPrefsStore.data.first()[AppPreferencesRepository.KEY_PENDING_BACKUP_RESTORE]
                )
                assertEquals(Platform.HUYA, reopenedPrefs.preferencesFlow.value.defaultPlatform)
                assertFalse(reopenedPrefs.preferencesFlow.value.dynamicColor)
                assertEquals("local_secret_token", reopenedPrefs.preferencesFlow.value.githubToken)
                assertEquals(listOf("old_kw"), reopenedPrefs.preferencesFlow.value.danmakuFilters.keywords)
                assertEquals(listOf("bilibili:100"), reopenedLib.followedRooms.value.map { it.uniqueKey })
                assertEquals(listOf("老分组"), reopenedLib.followGroups.value.map { it.name })
                assertEquals(listOf("bilibili:100"), reopenedLib.watchHistory.value.map { it.uniqueKey })
                assertEquals(listOf("old_search"), reopenedLib.searchHistory.value)
            } finally {
                closeDataStoreScope(verifyScope)
            }
        }

        verifyRollbackOnFailure("prefs")
        verifyRollbackOnFailure("library")
    }

    @Test
    fun `BackupManager recovers cleanly via persistent journal when both Phase 2 and immediate rollback fail`() = runBlocking {
        val prefsFile = File(tempFolder.root, "p1_3_crash_rollback_prefs.preferences_pb")
        val libFile = File(tempFolder.root, "p1_3_crash_rollback_lib.preferences_pb")

        // 1. Seed initial state
        val seedScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val seedPrefs = AppPreferencesRepository(
            dataStore = PreferenceDataStoreFactory.create(scope = seedScope) { prefsFile },
            scope = seedScope
        )
        val seedLib = UserLibraryRepository(
            dataStore = PreferenceDataStoreFactory.create(scope = seedScope) { libFile },
            scope = seedScope
        )
        seedPrefs.awaitLoaded()
        seedLib.awaitLoaded()
        seedPrefs.updatePreferences {
            it.copy(
                defaultPlatform = Platform.HUYA,
                dynamicColor = false,
                githubToken = "keep_my_token"
            )
        }
        seedLib.toggleFollow(
            LiveRoom(Platform.BILIBILI, "100", "200", "Old Room", streamerName = "Old")
        )
        closeDataStoreScope(seedScope)

        // 2. Phase 1 succeeds on prefsRepo (#1), Phase 2 fails on libraryRepo (#1), immediate rollback fails on prefsRepo (#2)
        val faultScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val rawPrefsStore = PreferenceDataStoreFactory.create(scope = faultScope) { prefsFile }
        val rawLibStore = PreferenceDataStoreFactory.create(scope = faultScope) { libFile }
        val prefsStore = FaultInjectingDataStore(rawPrefsStore) { attempt -> attempt == 2 }
        val libStore = FaultInjectingDataStore(rawLibStore) { attempt -> attempt == 1 }

        val prefsRepo = AppPreferencesRepository(dataStore = prefsStore, scope = faultScope)
        val libRepo = UserLibraryRepository(dataStore = libStore, scope = faultScope)
        prefsRepo.awaitLoaded()
        libRepo.awaitLoaded()

        val failingManager = BackupManager(prefsRepo, libRepo)
        val preview = failingManager.prepareBackupJson(sampleOverwriteBackupJson())
        val failedResult = failingManager.restore(preview, merge = false)
        assertTrue(failedResult.isFailure)

        // Even after async collector settles, uncommitted prepared prefs must NEVER leak in memory
        delay(80L)
        assertEquals(Platform.HUYA, prefsRepo.preferencesFlow.value.defaultPlatform)
        assertFalse(prefsRepo.preferencesFlow.value.dynamicColor)
        assertEquals(listOf("bilibili:100"), libRepo.followedRooms.value.map { it.uniqueKey })
        assertNotNull(
            "Pending journal must remain persisted on disk after rollback failure",
            rawPrefsStore.data.first()[AppPreferencesRepository.KEY_PENDING_BACKUP_RESTORE]
        )
        closeDataStoreScope(faultScope)

        // 3. Recreate healthy repositories + BackupManager, reconcile, verify pre-restore state, then retry restore
        val recoverScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val healthyPrefsStore = PreferenceDataStoreFactory.create(scope = recoverScope) { prefsFile }
            val healthyLibStore = PreferenceDataStoreFactory.create(scope = recoverScope) { libFile }
            val recoveredPrefs = AppPreferencesRepository(dataStore = healthyPrefsStore, scope = recoverScope)
            val recoveredLib = UserLibraryRepository(dataStore = healthyLibStore, scope = recoverScope)
            recoveredPrefs.awaitLoaded()
            recoveredLib.awaitLoaded()

            // Before explicit reconcile, uncommitted state still does not leak
            assertEquals(Platform.HUYA, recoveredPrefs.preferencesFlow.value.defaultPlatform)

            val recoveredManager = BackupManager(recoveredPrefs, recoveredLib)
            recoveredManager.reconcilePendingRestore()

            assertNull(
                "reconcilePendingRestore must remove rolled-back journal marker",
                healthyPrefsStore.data.first()[AppPreferencesRepository.KEY_PENDING_BACKUP_RESTORE]
            )
            assertEquals(Platform.HUYA, recoveredPrefs.preferencesFlow.value.defaultPlatform)
            assertFalse(recoveredPrefs.preferencesFlow.value.dynamicColor)
            assertEquals("keep_my_token", recoveredPrefs.preferencesFlow.value.githubToken)
            assertEquals(listOf("bilibili:100"), recoveredLib.followedRooms.value.map { it.uniqueKey })

            // Retry restore now succeeds completely across both stores
            val retryResult = recoveredManager.restore(preview, merge = false)
            assertTrue(retryResult.isSuccess)
            assertEquals(2, retryResult.getOrThrow())
            assertEquals(Platform.DOUYU, recoveredPrefs.preferencesFlow.value.defaultPlatform)
            assertTrue(recoveredPrefs.preferencesFlow.value.dynamicColor)
            assertEquals("keep_my_token", recoveredPrefs.preferencesFlow.value.githubToken)
            assertEquals(listOf("huya:lpl"), recoveredLib.followedRooms.value.map { it.uniqueKey })
            assertEquals(listOf("新分组"), recoveredLib.followGroups.value.map { it.name })
            assertEquals(listOf("new_search"), recoveredLib.searchHistory.value)
        } finally {
            closeDataStoreScope(recoverScope)
        }

        // 4. Also verify direct restore(merge = true) without manually calling reconcilePendingRestore() first
        // reconciles an aborted overwrite journal back to pre-restore prefs before merging.
        val directPrefsFile = File(tempFolder.root, "p1_3_direct_retry_prefs.preferences_pb")
        val directLibFile = File(tempFolder.root, "p1_3_direct_retry_lib.preferences_pb")
        val seedDirectScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val seedDirectPrefs = AppPreferencesRepository(
            dataStore = PreferenceDataStoreFactory.create(scope = seedDirectScope) { directPrefsFile },
            scope = seedDirectScope
        )
        val seedDirectLib = UserLibraryRepository(
            dataStore = PreferenceDataStoreFactory.create(scope = seedDirectScope) { directLibFile },
            scope = seedDirectScope
        )
        seedDirectPrefs.awaitLoaded()
        seedDirectLib.awaitLoaded()
        seedDirectPrefs.updatePreferences {
            it.copy(defaultPlatform = Platform.HUYA, danmakuFilters = DanmakuFilters(keywords = listOf("local_kw")))
        }
        seedDirectLib.toggleFollow(LiveRoom(Platform.BILIBILI, "100", "200", "Local", streamerName = "Local"))
        closeDataStoreScope(seedDirectScope)

        val failDirectScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val failDirectPrefs = AppPreferencesRepository(
            dataStore = FaultInjectingDataStore(
                PreferenceDataStoreFactory.create(scope = failDirectScope) { directPrefsFile }
            ) { attempt -> attempt == 2 },
            scope = failDirectScope
        )
        val failDirectLib = UserLibraryRepository(
            dataStore = FaultInjectingDataStore(
                PreferenceDataStoreFactory.create(scope = failDirectScope) { directLibFile }
            ) { attempt -> attempt == 1 },
            scope = failDirectScope
        )
        failDirectPrefs.awaitLoaded()
        failDirectLib.awaitLoaded()
        assertTrue(BackupManager(failDirectPrefs, failDirectLib).restore(preview, merge = false).isFailure)
        closeDataStoreScope(failDirectScope)

        val directRetryScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val retryPrefsStore = PreferenceDataStoreFactory.create(scope = directRetryScope) { directPrefsFile }
            val retryPrefs = AppPreferencesRepository(dataStore = retryPrefsStore, scope = directRetryScope)
            val retryLib = UserLibraryRepository(
                dataStore = PreferenceDataStoreFactory.create(scope = directRetryScope) { directLibFile },
                scope = directRetryScope
            )
            retryPrefs.awaitLoaded()
            retryLib.awaitLoaded()

            // Directly calling restore(merge = true) reconciles first so defaultPlatform stays HUYA and keywords merge cleanly!
            val directMergeRes = BackupManager(retryPrefs, retryLib).restore(preview, merge = true)
            assertTrue(directMergeRes.isSuccess)
            assertNull(retryPrefsStore.data.first()[AppPreferencesRepository.KEY_PENDING_BACKUP_RESTORE])
            assertEquals(Platform.HUYA, retryPrefs.preferencesFlow.value.defaultPlatform)
            assertEquals(listOf("local_kw", "new_keyword"), retryPrefs.preferencesFlow.value.danmakuFilters.keywords)
            assertEquals(setOf("bilibili:100", "huya:lpl"), retryLib.followedRooms.value.map { it.uniqueKey }.toSet())
        } finally {
            closeDataStoreScope(directRetryScope)
        }
    }

    @Test
    fun `BackupManager succeeds when only Phase 3 journal cleanup fails and preserves committed data on reconcile`() = runBlocking {
        val prefsFile = File(tempFolder.root, "p1_3_phase3_fail_prefs.preferences_pb")
        val libFile = File(tempFolder.root, "p1_3_phase3_fail_lib.preferences_pb")

        // 1. Seed initial state
        val seedScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val seedPrefs = AppPreferencesRepository(
            dataStore = PreferenceDataStoreFactory.create(scope = seedScope) { prefsFile },
            scope = seedScope
        )
        val seedLib = UserLibraryRepository(
            dataStore = PreferenceDataStoreFactory.create(scope = seedScope) { libFile },
            scope = seedScope
        )
        seedPrefs.awaitLoaded()
        seedLib.awaitLoaded()
        seedPrefs.updatePreferences { it.copy(defaultPlatform = Platform.HUYA, githubToken = "keep_tok") }
        seedLib.toggleFollow(LiveRoom(Platform.BILIBILI, "100", "200", "Old", streamerName = "Old"))
        closeDataStoreScope(seedScope)

        // 2. Phase 1 (#1 prefs) succeeds, Phase 2 (#1 lib) succeeds, Phase 3 cleanup (#2 prefs) fails
        val faultScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val rawPrefsStore = PreferenceDataStoreFactory.create(scope = faultScope) { prefsFile }
        val rawLibStore = PreferenceDataStoreFactory.create(scope = faultScope) { libFile }
        val prefsStore = FaultInjectingDataStore(rawPrefsStore) { attempt -> attempt == 2 }

        val prefsRepo = AppPreferencesRepository(dataStore = prefsStore, scope = faultScope)
        val libRepo = UserLibraryRepository(dataStore = rawLibStore, scope = faultScope)
        prefsRepo.awaitLoaded()
        libRepo.awaitLoaded()

        val manager = BackupManager(prefsRepo, libRepo)
        val preview = manager.prepareBackupJson(sampleOverwriteBackupJson())
        val result = manager.restore(preview, merge = false)
        assertTrue("Phase 3 cleanup failure must NOT fail an already committed restore", result.isSuccess)
        assertEquals(2, result.getOrThrow())

        delay(80L)
        assertEquals(Platform.DOUYU, prefsRepo.preferencesFlow.value.defaultPlatform)
        assertEquals("keep_tok", prefsRepo.preferencesFlow.value.githubToken)
        assertEquals(listOf("huya:lpl"), libRepo.followedRooms.value.map { it.uniqueKey })
        assertNotNull(rawPrefsStore.data.first()[AppPreferencesRepository.KEY_PENDING_BACKUP_RESTORE])
        assertNotNull(rawLibStore.data.first()[UserLibraryRepository.KEY_LAST_RESTORE_TX])
        closeDataStoreScope(faultScope)

        // 3. Recreate healthy repos + reconcilePendingRestore -> newly restored data preserved & stale marker cleaned
        val verifyScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val healthyPrefsStore = PreferenceDataStoreFactory.create(scope = verifyScope) { prefsFile }
            val healthyLibStore = PreferenceDataStoreFactory.create(scope = verifyScope) { libFile }
            val reopenedPrefs = AppPreferencesRepository(dataStore = healthyPrefsStore, scope = verifyScope)
            val reopenedLib = UserLibraryRepository(dataStore = healthyLibStore, scope = verifyScope)
            reopenedPrefs.awaitLoaded()
            reopenedLib.awaitLoaded()

            val reopenedManager = BackupManager(reopenedPrefs, reopenedLib)
            reopenedManager.reconcilePendingRestore()

            assertNull(
                "reconcilePendingRestore must clear stale journal marker after committed tx",
                healthyPrefsStore.data.first()[AppPreferencesRepository.KEY_PENDING_BACKUP_RESTORE]
            )
            assertEquals(Platform.DOUYU, reopenedPrefs.preferencesFlow.value.defaultPlatform)
            assertTrue(reopenedPrefs.preferencesFlow.value.dynamicColor)
            assertEquals("keep_tok", reopenedPrefs.preferencesFlow.value.githubToken)
            assertEquals(listOf("huya:lpl"), reopenedLib.followedRooms.value.map { it.uniqueKey })
            assertEquals(listOf("新分组"), reopenedLib.followGroups.value.map { it.name })
        } finally {
            closeDataStoreScope(verifyScope)
        }
    }

    @Test
    fun `UserLibraryRepository deleteRecording retains index entry on storage failure and prunes only when deleted or confirmed absent`() = runBlocking {
        val libFile = File(tempFolder.root, "p2_5_delete_recording.preferences_pb")
        val localScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val library = UserLibraryRepository(
            dataStore = PreferenceDataStoreFactory.create(scope = localScope) { libFile },
            scope = localScope
        )
        library.awaitLoaded()

        val unremovableFile = tempFolder.newFile("locked_record.flv").apply { writeBytes(byteArrayOf(1, 2, 3, 4)) }
        val fileFailItem = RecordedVideoItem(
            id = "rec-file-fail",
            platform = Platform.BILIBILI,
            roomId = "6",
            streamerName = "Anchor",
            title = "Locked File",
            fileName = unremovableFile.name,
            uriString = "",
            filePath = unremovableFile.absolutePath,
            sizeBytes = 4L,
            durationSec = 10L,
            createdAtMs = 1L
        )
        library.addRecording(fileFailItem)

        // 1. File deletion returns false while file still exists -> Result.failure & item preserved in memory + DataStore
        val fileFailRes = library.deleteRecording(
            item = fileFailItem,
            storage = object : UserLibraryRepository.RecordingStorageAccess {
                override fun deleteContentUri(uriString: String): Int = 0
                override fun probeContentUri(uriString: String): UserLibraryRepository.StoragePresence =
                    UserLibraryRepository.StoragePresence.ABSENT
                override fun fileExists(file: File): Boolean = true
                override fun deleteFile(file: File): Boolean = false
            }
        )
        assertTrue(fileFailRes.isFailure)
        assertEquals(listOf("rec-file-fail"), library.recordings.value.map { it.id })

        // 2. content:// delete returns 0 while URI still exists -> Result.failure & item preserved
        val contentStillExistsItem = RecordedVideoItem(
            id = "rec-content-locked",
            platform = Platform.HUYA,
            roomId = "lpl",
            streamerName = "LPL",
            title = "Scoped MediaStore Video",
            fileName = "lpl.flv",
            uriString = "content://media/external/video/media/42",
            filePath = "Movies/PureStream/lpl.flv",
            sizeBytes = 100L,
            durationSec = 20L,
            createdAtMs = 2L
        )
        library.addRecording(contentStillExistsItem)
        val contentFailRes = library.deleteRecording(
            item = contentStillExistsItem,
            storage = object : UserLibraryRepository.RecordingStorageAccess {
                override fun deleteContentUri(uriString: String): Int = 0
                override fun probeContentUri(uriString: String): UserLibraryRepository.StoragePresence =
                    UserLibraryRepository.StoragePresence.EXISTS
            }
        )
        assertTrue(contentFailRes.isFailure)
        assertTrue(library.recordings.value.any { it.id == "rec-content-locked" })

        // 3. content:// delete throws SecurityException -> Result.failure & item preserved
        val securityFailRes = library.deleteRecording(
            item = contentStillExistsItem,
            storage = object : UserLibraryRepository.RecordingStorageAccess {
                override fun deleteContentUri(uriString: String): Int {
                    throw SecurityException("No write permission for MediaStore item")
                }
                override fun probeContentUri(uriString: String): UserLibraryRepository.StoragePresence =
                    UserLibraryRepository.StoragePresence.EXISTS
            }
        )
        assertTrue(securityFailRes.isFailure)
        assertTrue(securityFailRes.exceptionOrNull() is SecurityException)
        assertTrue(library.recordings.value.any { it.id == "rec-content-locked" })

        // 4. content:// delete returns 0 and URI is confirmed absent -> Result.success & stale index removed
        // (and relative MediaStore display path "Movies/PureStream/lpl.flv" must NOT be treated as a File target)
        var fileCheckedForRelativePath = false
        val stalePruneRes = library.deleteRecording(
            item = contentStillExistsItem,
            storage = object : UserLibraryRepository.RecordingStorageAccess {
                override fun deleteContentUri(uriString: String): Int = 0
                override fun probeContentUri(uriString: String): UserLibraryRepository.StoragePresence =
                    UserLibraryRepository.StoragePresence.ABSENT
                override fun fileExists(file: File): Boolean {
                    fileCheckedForRelativePath = true
                    return true
                }
                override fun deleteFile(file: File): Boolean = false
            }
        )
        assertTrue(stalePruneRes.isSuccess)
        assertFalse("Relative MediaStore display path must be ignored for content:// recordings", fileCheckedForRelativePath)
        assertFalse(library.recordings.value.any { it.id == "rec-content-locked" })

        // 5. Normal real file deletion succeeds -> Result.success, file removed & index removed
        val realFile = tempFolder.newFile("deletable_record.flv").apply { writeBytes(byteArrayOf(0x46, 0x4C, 0x56, 0x01)) }
        val realItem = RecordedVideoItem(
            id = "rec-real-ok",
            platform = Platform.DOUYU,
            roomId = "9999",
            streamerName = "Tester",
            title = "Deletable File",
            fileName = realFile.name,
            uriString = realFile.toURI().toString(),
            filePath = realFile.absolutePath,
            sizeBytes = 4L,
            durationSec = 5L,
            createdAtMs = 3L
        )
        library.addRecording(realItem)
        val okRes = library.deleteRecording(ContextWrapper(null), realItem)
        assertTrue(okRes.isSuccess)
        assertFalse(realFile.exists())
        assertFalse(library.recordings.value.any { it.id == "rec-real-ok" })

        // Verify persisted DataStore still holds the failed item ("rec-file-fail") after reopening
        closeDataStoreScope(localScope)
        val reopenScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val reopened = UserLibraryRepository(
                dataStore = PreferenceDataStoreFactory.create(scope = reopenScope) { libFile },
                scope = reopenScope
            )
            reopened.awaitLoaded()
            assertEquals(listOf("rec-file-fail"), reopened.recordings.value.map { it.id })
        } finally {
            closeDataStoreScope(reopenScope)
        }
    }

    @Test
    fun `UserLibraryRepository matches Bilibili short and real room aliases bidirectionally with idempotent setFollow`() = runBlocking {
        val library = createLibraryRepo("p2_6_bilibili_alias.preferences_pb")
        library.awaitLoaded()

        // Direction 1: follow short room (roomId="100", realRoomId="200"), then query & setFollow via real room ("200")
        val shortRoom = LiveRoom(
            platform = Platform.BILIBILI,
            roomId = "100",
            realRoomId = "200",
            title = "B站短号直播间",
            streamerName = "短号主播"
        )
        val resolvedRealRoom = LiveRoom(
            platform = Platform.BILIBILI,
            roomId = "200",
            realRoomId = "200",
            title = "B站短号直播间",
            streamerName = "短号主播",
            extraData = mapOf("short_id" to "100")
        )

        assertTrue(library.setFollow(shortRoom, follow = true))
        assertTrue(library.togglePin(Platform.BILIBILI, "100"))
        library.editFollowGroups(FollowGroupEdit.Save(null, "B站常看", setOf(shortRoom.followKey)))

        assertEquals("100", library.findFollowed(resolvedRealRoom)?.roomId)
        assertTrue(library.isFollowed(resolvedRealRoom))
        assertTrue(library.isPinned(resolvedRealRoom))

        // Idempotent setFollow(room200, true) must NEVER unfollow, must preserve roomId="100", pin, and groups!
        assertTrue(library.setFollow(resolvedRealRoom, follow = true))
        assertEquals(1, library.followedRooms.value.size)
        val kept = library.followedRooms.value.single()
        assertEquals("100", kept.roomId)
        assertEquals("200", kept.realRoomId)
        assertEquals("100", kept.extraData["short_id"])
        assertTrue(kept.isPinned)
        assertEquals(setOf("bilibili:100"), library.followGroups.value.single().roomKeys)

        // Explicit setFollow(room200, false) unfollows "100" cleanly and cleans its followKey from FollowGroups
        assertFalse(library.setFollow(resolvedRealRoom, follow = false))
        assertTrue(library.followedRooms.value.isEmpty())
        assertTrue(library.followGroups.value.single().roomKeys.isEmpty())

        // Direction 2: follow real room carrying extraData["short_id"]="100", then match via shortId "100"
        assertTrue(library.setFollow(resolvedRealRoom, follow = true))
        assertTrue(library.isFollowed(Platform.BILIBILI, "100"))
        val shortOnlyQuery = LiveRoom(
            platform = Platform.BILIBILI,
            roomId = "100",
            realRoomId = "100",
            title = "短号入口",
            streamerName = "短号主播"
        )
        assertEquals("200", library.findFollowed(shortOnlyQuery)?.roomId)
        assertTrue(library.isFollowed(shortOnlyQuery))
        assertTrue(library.setFollow(shortOnlyQuery, follow = true))
        assertEquals(1, library.followedRooms.value.size)
        assertEquals("200", library.followedRooms.value.single().roomId)

        assertFalse(library.setFollow(shortOnlyQuery, follow = false))
        assertTrue(library.followedRooms.value.isEmpty())
    }

    @Test
    fun `BackupManager does not roll back prefsRepo when CancellationException fires right after libraryRepo disk commit`() = runBlocking {
        val prefsFile = File(tempFolder.root, "codex_repro_a1_prefs.preferences_pb")
        val libFile = File(tempFolder.root, "codex_repro_a1_lib.preferences_pb")

        // 1. Seed initial pre-restore state on disk
        val seedScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val seedPrefs = AppPreferencesRepository(
            dataStore = PreferenceDataStoreFactory.create(scope = seedScope) { prefsFile },
            scope = seedScope
        )
        val seedLib = UserLibraryRepository(
            dataStore = PreferenceDataStoreFactory.create(scope = seedScope) { libFile },
            scope = seedScope
        )
        seedPrefs.awaitLoaded()
        seedLib.awaitLoaded()
        seedPrefs.updatePreferences {
            it.copy(defaultPlatform = Platform.HUYA, dynamicColor = false, githubToken = "keep_tok_a1")
        }
        seedLib.toggleFollow(LiveRoom(Platform.BILIBILI, "100", "200", "Old Room", streamerName = "Old"))
        closeDataStoreScope(seedScope)

        // 2. Wrap library DataStore so updateData commits to disk FIRST and then throws CancellationException!
        val faultScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val rawPrefsStore = PreferenceDataStoreFactory.create(scope = faultScope) { prefsFile }
        val rawLibStore = PreferenceDataStoreFactory.create(scope = faultScope) { libFile }
        val cancelAfterCommitLibStore = object : DataStore<Preferences> {
            override val data: Flow<Preferences> get() = rawLibStore.data
            override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences {
                rawLibStore.updateData(transform)
                throw CancellationException("Simulated caller cancellation right after Phase 2 disk commit")
            }
        }

        val prefsRepo = AppPreferencesRepository(dataStore = rawPrefsStore, scope = faultScope)
        val libRepo = UserLibraryRepository(dataStore = cancelAfterCommitLibStore, scope = faultScope)
        prefsRepo.awaitLoaded()
        libRepo.awaitLoaded()

        val manager = BackupManager(prefsRepo, libRepo)
        val preview = manager.prepareBackupJson(sampleOverwriteBackupJson())

        var caughtCancel = false
        try {
            manager.restore(preview, merge = false)
        } catch (_: CancellationException) {
            caughtCancel = true
        }
        assertTrue("CancellationException must still propagate after committing forward", caughtCancel)

        // In-memory state of BOTH stores must reflect the committed restore (NOT half-committed!)
        assertEquals(Platform.DOUYU, prefsRepo.preferencesFlow.value.defaultPlatform)
        assertTrue(prefsRepo.preferencesFlow.value.dynamicColor)
        assertEquals("keep_tok_a1", prefsRepo.preferencesFlow.value.githubToken)
        assertEquals(listOf("huya:lpl"), libRepo.followedRooms.value.map { it.uniqueKey })
        assertNull(
            "Committed forward restore must clean KEY_PENDING_BACKUP_RESTORE",
            rawPrefsStore.data.first()[AppPreferencesRepository.KEY_PENDING_BACKUP_RESTORE]
        )
        closeDataStoreScope(faultScope)

        // 3. Reopen fresh repositories from disk -> both stores read 100% consistent restored state!
        val verifyScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val verifyPrefsStore = PreferenceDataStoreFactory.create(scope = verifyScope) { prefsFile }
            val verifyLibStore = PreferenceDataStoreFactory.create(scope = verifyScope) { libFile }
            val reopenedPrefs = AppPreferencesRepository(dataStore = verifyPrefsStore, scope = verifyScope)
            val reopenedLib = UserLibraryRepository(dataStore = verifyLibStore, scope = verifyScope)
            reopenedPrefs.awaitLoaded()
            reopenedLib.awaitLoaded()

            assertNull(verifyPrefsStore.data.first()[AppPreferencesRepository.KEY_PENDING_BACKUP_RESTORE])
            assertEquals(Platform.DOUYU, reopenedPrefs.preferencesFlow.value.defaultPlatform)
            assertTrue(reopenedPrefs.preferencesFlow.value.dynamicColor)
            assertEquals("keep_tok_a1", reopenedPrefs.preferencesFlow.value.githubToken)
            assertEquals(listOf("huya:lpl"), reopenedLib.followedRooms.value.map { it.uniqueKey })
            assertEquals(listOf("新分组"), reopenedLib.followGroups.value.map { it.name })
        } finally {
            closeDataStoreScope(verifyScope)
        }
    }

    @Test
    fun `BackupManager preserves pending journal when library commit and probe both throw IOException then reconciles once readable`() = runBlocking {
        val prefsFile = File(tempFolder.root, "codex_repro_a2_prefs.preferences_pb")
        val libFile = File(tempFolder.root, "codex_repro_a2_lib.preferences_pb")

        // 1. Seed initial state
        val seedScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val seedPrefs = AppPreferencesRepository(
            dataStore = PreferenceDataStoreFactory.create(scope = seedScope) { prefsFile },
            scope = seedScope
        )
        val seedLib = UserLibraryRepository(
            dataStore = PreferenceDataStoreFactory.create(scope = seedScope) { libFile },
            scope = seedScope
        )
        seedPrefs.awaitLoaded()
        seedLib.awaitLoaded()
        seedPrefs.updatePreferences { it.copy(defaultPlatform = Platform.HUYA, dynamicColor = false) }
        seedLib.toggleFollow(LiveRoom(Platform.BILIBILI, "100", "200", "Old", streamerName = "Old"))
        closeDataStoreScope(seedScope)

        // 2. Simulate disk commit succeeding while updateData throws IOException AND immediate reads throw IOException (outcome UNKNOWN!)
        val faultScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val rawPrefsStore = PreferenceDataStoreFactory.create(scope = faultScope) { prefsFile }
        val rawLibStore = PreferenceDataStoreFactory.create(scope = faultScope) { libFile }
        val libUnreadable = AtomicBoolean(false)
        val flakyLibStore = object : DataStore<Preferences> {
            override val data: Flow<Preferences>
                get() = kotlinx.coroutines.flow.flow {
                    if (libUnreadable.get()) {
                        throw IOException("Simulated unreadable library DataStore during probe")
                    }
                    rawLibStore.data.collect { emit(it) }
                }

            override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences {
                rawLibStore.updateData(transform)
                libUnreadable.set(true)
                throw IOException("Simulated post-write IOException while library storage becomes unreadable")
            }
        }

        val prefsRepo = AppPreferencesRepository(dataStore = rawPrefsStore, scope = faultScope)
        val libRepo = UserLibraryRepository(dataStore = flakyLibStore, scope = faultScope)
        prefsRepo.awaitLoaded()
        libRepo.awaitLoaded()

        val manager = BackupManager(prefsRepo, libRepo)
        val preview = manager.prepareBackupJson(sampleOverwriteBackupJson())
        val failedResult = manager.restore(preview, merge = false)
        assertTrue("Restore must fail when Phase 2 throws and probe cannot verify commit", failedResult.isFailure)

        // Journal MUST remain intact on disk because outcome was UNKNOWN!
        assertNotNull(
            "KEY_PENDING_BACKUP_RESTORE must NOT be deleted when library probe fails",
            rawPrefsStore.data.first()[AppPreferencesRepository.KEY_PENDING_BACKUP_RESTORE]
        )

        // Calling reconcilePendingRestore while library is still unreadable must fail and keep journal intact
        val reconcileWhileUnreadable = runCatching { manager.reconcilePendingRestore() }
        assertTrue(reconcileWhileUnreadable.isFailure)
        assertNotNull(rawPrefsStore.data.first()[AppPreferencesRepository.KEY_PENDING_BACKUP_RESTORE])

        // Once library becomes readable again, reconcilePendingRestore deterministically commits forward & clears journal
        libUnreadable.set(false)
        manager.reconcilePendingRestore()
        assertNull(rawPrefsStore.data.first()[AppPreferencesRepository.KEY_PENDING_BACKUP_RESTORE])
        assertEquals(Platform.DOUYU, prefsRepo.preferencesFlow.value.defaultPlatform)
        assertTrue(prefsRepo.preferencesFlow.value.dynamicColor)
        assertEquals(listOf("huya:lpl"), libRepo.followedRooms.value.map { it.uniqueKey })
        closeDataStoreScope(faultScope)
    }

    @Test
    fun `AppPreferencesRepository reconciles pending restore before normal updatePreferences immediately after restart`() = runBlocking {
        val prefsFile = File(tempFolder.root, "codex_repro_b_prefs.preferences_pb")
        val libFile = File(tempFolder.root, "codex_repro_b_lib.preferences_pb")

        // 1. Seed initial pre-restore state
        val seedScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val seedPrefs = AppPreferencesRepository(
            dataStore = PreferenceDataStoreFactory.create(scope = seedScope) { prefsFile },
            scope = seedScope
        )
        val seedLib = UserLibraryRepository(
            dataStore = PreferenceDataStoreFactory.create(scope = seedScope) { libFile },
            scope = seedScope
        )
        seedPrefs.awaitLoaded()
        seedLib.awaitLoaded()
        seedPrefs.updatePreferences {
            it.copy(
                defaultPlatform = Platform.HUYA,
                dynamicColor = false,
                compactFavorites = false,
                githubToken = "keep_tok_b"
            )
        }
        seedLib.toggleFollow(LiveRoom(Platform.BILIBILI, "100", "200", "Old", streamerName = "Old"))
        closeDataStoreScope(seedScope)

        // 2. Dual-store restore commits both stores, but Phase 3 journal cleanup fails (leaving KEY_PENDING_BACKUP_RESTORE on disk)
        val faultScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val rawPrefsStore = PreferenceDataStoreFactory.create(scope = faultScope) { prefsFile }
        val rawLibStore = PreferenceDataStoreFactory.create(scope = faultScope) { libFile }
        val failPhase3PrefsStore = FaultInjectingDataStore(rawPrefsStore) { attempt -> attempt == 2 }
        val faultPrefs = AppPreferencesRepository(dataStore = failPhase3PrefsStore, scope = faultScope)
        val faultLib = UserLibraryRepository(dataStore = rawLibStore, scope = faultScope)
        faultPrefs.awaitLoaded()
        faultLib.awaitLoaded()

        val faultManager = BackupManager(faultPrefs, faultLib)
        val backupJson = sampleOverwriteBackupJson().replace("\"compactFavorites\": true", "\"compactFavorites\": false")
        val preview = faultManager.prepareBackupJson(backupJson)
        assertTrue(faultManager.restore(preview, merge = false).isSuccess)
        assertNotNull(rawPrefsStore.data.first()[AppPreferencesRepository.KEY_PENDING_BACKUP_RESTORE])
        assertNotNull(rawLibStore.data.first()[UserLibraryRepository.KEY_LAST_RESTORE_TX])
        closeDataStoreScope(faultScope)

        // 3. Simulate restart: recreate fresh repos + BackupManager, and IMMEDIATELY call updatePreferences
        // BEFORE manually invoking reconcilePendingRestore()!
        val restartScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val restartPrefsStore = PreferenceDataStoreFactory.create(scope = restartScope) { prefsFile }
        val restartLibStore = PreferenceDataStoreFactory.create(scope = restartScope) { libFile }
        val restartedPrefs = AppPreferencesRepository(dataStore = restartPrefsStore, scope = restartScope)
        val restartedLib = UserLibraryRepository(dataStore = restartLibStore, scope = restartScope)
        // Constructing BackupManager registers prefsRepo.pendingRestoreReconciler automatically
        BackupManager(restartedPrefs, restartedLib)

        restartedPrefs.updatePreferences { it.copy(compactFavorites = true) }

        // Both restored preferences (DOUYU, dynamicColor=true, new_keyword) AND compactFavorites=true MUST survive!
        assertNull(restartPrefsStore.data.first()[AppPreferencesRepository.KEY_PENDING_BACKUP_RESTORE])
        assertEquals(Platform.DOUYU, restartedPrefs.preferencesFlow.value.defaultPlatform)
        assertTrue(restartedPrefs.preferencesFlow.value.dynamicColor)
        assertTrue(restartedPrefs.preferencesFlow.value.compactFavorites)
        assertEquals("keep_tok_b", restartedPrefs.preferencesFlow.value.githubToken)
        assertEquals(listOf("new_keyword"), restartedPrefs.preferencesFlow.value.danmakuFilters.keywords)
        closeDataStoreScope(restartScope)

        // 4. Verify persisted on disk after reopening again
        val verifyScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val verifyPrefs = AppPreferencesRepository(
                dataStore = PreferenceDataStoreFactory.create(scope = verifyScope) { prefsFile },
                scope = verifyScope
            )
            verifyPrefs.awaitLoaded()
            assertEquals(Platform.DOUYU, verifyPrefs.preferencesFlow.value.defaultPlatform)
            assertTrue(verifyPrefs.preferencesFlow.value.dynamicColor)
            assertTrue(verifyPrefs.preferencesFlow.value.compactFavorites)
            assertEquals("keep_tok_b", verifyPrefs.preferencesFlow.value.githubToken)
            assertEquals(listOf("new_keyword"), verifyPrefs.preferencesFlow.value.danmakuFilters.keywords)
        } finally {
            closeDataStoreScope(verifyScope)
        }
    }

    @Test
    fun `BackupManager restore preserves followGroup membership when backup contains duplicate short and real room aliases`() = runBlocking {
        val prefs = createPrefsRepo("dup_alias_group_prefs.preferences_pb")
        val lib = createLibraryRepo("dup_alias_group_lib.preferences_pb")
        prefs.awaitLoaded()
        lib.awaitLoaded()

        val manager = BackupManager(prefs, lib)
        val duplicateAliasBackup = """
            {
              "schemaVersion": 2,
              "appName": "PureStream",
              "followedRooms": [
                {
                  "platform": "BILIBILI",
                  "roomId": "200",
                  "realRoomId": "200",
                  "title": "Real Room 200",
                  "streamerName": "Bili Anchor"
                },
                {
                  "platform": "BILIBILI",
                  "roomId": "100",
                  "realRoomId": "200",
                  "title": "Short Alias 100",
                  "streamerName": "Bili Anchor"
                }
              ],
              "followGroups": [
                {
                  "id": "g_alias",
                  "name": "G",
                  "roomKeys": ["bilibili:100"]
                }
              ]
            }
        """.trimIndent()

        val res = manager.importBackupJson(duplicateAliasBackup, merge = false)
        assertTrue(res.isSuccess)
        assertEquals(1, lib.followedRooms.value.size)
        val surviving = lib.followedRooms.value.single()
        assertEquals("200", surviving.roomId)
        assertEquals("100", surviving.extraData["short_id"])
        assertEquals(1, lib.followGroups.value.size)
        assertEquals("G", lib.followGroups.value.single().name)
        assertEquals(setOf("bilibili:200"), lib.followGroups.value.single().roomKeys)
    }

    @Test
    fun `UserLibraryRepository probeContentUriWith treats null query and null AFD as UNKNOWN and deleteRecording retains entry`() = runBlocking {
        // 1. Direct verification of real Android probe logic (probeContentUriWith)
        assertEquals(
            UserLibraryRepository.StoragePresence.UNKNOWN,
            UserLibraryRepository.probeContentUriWith(
                queryHasRow = { null },
                openReadableAfd = { null }
            )
        )
        assertEquals(
            UserLibraryRepository.StoragePresence.ABSENT,
            UserLibraryRepository.probeContentUriWith(
                queryHasRow = { null },
                openReadableAfd = { throw FileNotFoundException("Gone") }
            )
        )
        assertEquals(
            UserLibraryRepository.StoragePresence.ABSENT,
            UserLibraryRepository.probeContentUriWith(
                queryHasRow = { throw FileNotFoundException("Deleted") },
                openReadableAfd = { null }
            )
        )
        assertEquals(
            UserLibraryRepository.StoragePresence.UNKNOWN,
            UserLibraryRepository.probeContentUriWith(
                queryHasRow = { throw SecurityException("Provider denied") },
                openReadableAfd = { null }
            )
        )
        assertEquals(
            UserLibraryRepository.StoragePresence.UNKNOWN,
            UserLibraryRepository.probeContentUriWith(
                queryHasRow = { null },
                openReadableAfd = { throw SecurityException("AFD denied") }
            )
        )
        var afdClosed = false
        assertEquals(
            UserLibraryRepository.StoragePresence.EXISTS,
            UserLibraryRepository.probeContentUriWith(
                queryHasRow = { null },
                openReadableAfd = { AutoCloseable { afdClosed = true } }
            )
        )
        assertTrue("Non-null AFD must be closed after EXISTS probe", afdClosed)
        assertEquals(
            UserLibraryRepository.StoragePresence.EXISTS,
            UserLibraryRepository.probeContentUriWith(queryHasRow = { true }, openReadableAfd = { null })
        )
        assertEquals(
            UserLibraryRepository.StoragePresence.ABSENT,
            UserLibraryRepository.probeContentUriWith(queryHasRow = { false }, openReadableAfd = { null })
        )

        // 2. deleteRecording when deleteContentUri returns 0 and probe returns UNKNOWN -> Result.failure & recording retained on disk
        val libFile = File(tempFolder.root, "codex_repro_9_unknown_probe.preferences_pb")
        val localScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val library = UserLibraryRepository(
            dataStore = PreferenceDataStoreFactory.create(scope = localScope) { libFile },
            scope = localScope
        )
        library.awaitLoaded()

        val mediaStoreItem = RecordedVideoItem(
            id = "rec-media-unknown",
            platform = Platform.BILIBILI,
            roomId = "6",
            streamerName = "Anchor",
            title = "MediaProvider Crashed Video",
            fileName = "video.flv",
            uriString = "content://media/external/video/media/99",
            filePath = "Movies/PureStream/video.flv",
            sizeBytes = 512L,
            durationSec = 15L,
            createdAtMs = 99L
        )
        library.addRecording(mediaStoreItem)

        val unknownRes = library.deleteRecording(
            item = mediaStoreItem,
            storage = object : UserLibraryRepository.RecordingStorageAccess {
                override fun deleteContentUri(uriString: String): Int = 0
                override fun probeContentUri(uriString: String): UserLibraryRepository.StoragePresence =
                    UserLibraryRepository.probeContentUriWith(
                        queryHasRow = { null },
                        openReadableAfd = { null }
                    )
            }
        )
        assertTrue("UNKNOWN probe must fail deletion instead of silently dropping index", unknownRes.isFailure)
        assertEquals(listOf("rec-media-unknown"), library.recordings.value.map { it.id })

        // Confirm persisted DataStore still retains the recording after reopening
        closeDataStoreScope(localScope)
        val reopenScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val reopened = UserLibraryRepository(
                dataStore = PreferenceDataStoreFactory.create(scope = reopenScope) { libFile },
                scope = reopenScope
            )
            reopened.awaitLoaded()
            assertEquals(listOf("rec-media-unknown"), reopened.recordings.value.map { it.id })

            // Once FileNotFoundException confirms ABSENT, stale recording is pruned cleanly
            val absentRes = reopened.deleteRecording(
                item = mediaStoreItem,
                storage = object : UserLibraryRepository.RecordingStorageAccess {
                    override fun deleteContentUri(uriString: String): Int = 0
                    override fun probeContentUri(uriString: String): UserLibraryRepository.StoragePresence =
                        UserLibraryRepository.probeContentUriWith(
                            queryHasRow = { null },
                            openReadableAfd = { throw FileNotFoundException("Not found") }
                        )
                }
            )
            assertTrue(absentRes.isSuccess)
            assertTrue(reopened.recordings.value.isEmpty())
        } finally {
            closeDataStoreScope(reopenScope)
        }
    }

    /**
     * Real AndroidX DataStore Storage wrapper backed by OkioStorage + PreferencesSerializer that
     * deterministically pauses inside DataStore's internal actor during a targeted disk write.
     */
    private class PausablePreferencesStorage(
        file: File,
        private val pauseOnWriteAttempt: Int,
        private val onWritePaused: CompletableDeferred<Unit>,
        private val allowWriteToFinish: CompletableDeferred<Unit>
    ) : Storage<Preferences> {
        private val delegate: Storage<Preferences> = OkioStorage(
            fileSystem = FileSystem.SYSTEM,
            serializer = PreferencesSerializer
        ) { file.absolutePath.toPath() }
        private val writeAttempts = AtomicInteger(0)

        override fun createConnection(): StorageConnection<Preferences> {
            val inner = delegate.createConnection()
            return object : StorageConnection<Preferences> {
                override val coordinator: InterProcessCoordinator
                    get() = inner.coordinator

                override suspend fun <R> readScope(
                    block: suspend ReadScope<Preferences>.(locked: Boolean) -> R
                ): R = inner.readScope(block)

                override suspend fun writeScope(
                    block: suspend WriteScope<Preferences>.() -> Unit
                ) {
                    inner.writeScope {
                        val realWriteScope = this
                        val wrapped = object : WriteScope<Preferences> {
                            override suspend fun readData(): Preferences = realWriteScope.readData()

                            override suspend fun writeData(value: Preferences) {
                                val attempt = writeAttempts.incrementAndGet()
                                if (attempt == pauseOnWriteAttempt) {
                                    onWritePaused.complete(Unit)
                                    allowWriteToFinish.await()
                                }
                                realWriteScope.writeData(value)
                            }

                            override fun close() = realWriteScope.close()
                        }
                        block(wrapped)
                    }
                }

                override fun close() = inner.close()
            }
        }
    }

    @Test
    fun `BackupManager waits for in-flight AndroidX DataStore library write on caller cancellation without splitting stores`() = runBlocking {
        val prefsFile = File(tempFolder.root, "codex_r2_3_inflight_lib_prefs.preferences_pb")
        val libFile = File(tempFolder.root, "codex_r2_3_inflight_lib_lib.preferences_pb")

        // 1. Seed pre-restore state on disk
        val seedScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val seedPrefs = AppPreferencesRepository(
            dataStore = PreferenceDataStoreFactory.create(scope = seedScope) { prefsFile },
            scope = seedScope
        )
        val seedLib = UserLibraryRepository(
            dataStore = PreferenceDataStoreFactory.create(scope = seedScope) { libFile },
            scope = seedScope
        )
        seedPrefs.awaitLoaded()
        seedLib.awaitLoaded()
        val oldRoom = LiveRoom(Platform.BILIBILI, "100", "200", "Old Room", streamerName = "Old")
        seedPrefs.updatePreferences {
            it.copy(
                defaultPlatform = Platform.HUYA,
                dynamicColor = false,
                githubToken = "keep_tok_r2_3"
            )
        }
        seedLib.toggleFollow(oldRoom)
        seedLib.editFollowGroups(FollowGroupEdit.Save(null, "老分组", setOf(oldRoom.followKey)))
        seedLib.addSearchQuery("old_search")
        closeDataStoreScope(seedScope)

        // 2. Construct REAL AndroidX DataStore with pausable OkioStorage for libraryRepo
        val writeEntered = CompletableDeferred<Unit>()
        val writeRelease = CompletableDeferred<Unit>()
        val runScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val rawPrefsStore = PreferenceDataStoreFactory.create(scope = runScope) { prefsFile }
        val pausableLibStore = PreferenceDataStoreFactory.create(
            storage = PausablePreferencesStorage(
                file = libFile,
                pauseOnWriteAttempt = 1,
                onWritePaused = writeEntered,
                allowWriteToFinish = writeRelease
            ),
            scope = runScope
        )

        val prefsRepo = AppPreferencesRepository(dataStore = rawPrefsStore, scope = runScope)
        val libRepo = UserLibraryRepository(dataStore = pausableLibStore, scope = runScope)
        prefsRepo.awaitLoaded()
        libRepo.awaitLoaded()

        val manager = BackupManager(prefsRepo, libRepo)
        val preview = manager.prepareBackupJson(sampleOverwriteBackupJson())

        val restoreJob = launch(Dispatchers.Default) {
            manager.restore(preview, merge = false)
        }

        // Wait until real DataStore actor enters writeData(...) for Phase 2 library commit
        withTimeout(5_000L) { writeEntered.await() }

        // Cancel caller coroutine while libraryRepo's disk write is STILL in flight inside DataStore's actor!
        restoreJob.cancel()
        delay(80L)

        // restoreJob MUST stay attached via NonCancellable until DataStore finishes writing
        // and MUST NOT prematurely roll back prefsRepo or delete KEY_PENDING_BACKUP_RESTORE!
        assertFalse(
            "restoreJob must not detach from in-flight Phase 2 DataStore write",
            restoreJob.isCompleted
        )
        assertNotNull(
            "KEY_PENDING_BACKUP_RESTORE must remain intact while Phase 2 write is still in flight",
            rawPrefsStore.data.first()[AppPreferencesRepository.KEY_PENDING_BACKUP_RESTORE]
        )

        // Release gate so DataStore's internal actor finishes committing the new library to disk
        writeRelease.complete(Unit)
        withTimeout(5_000L) { restoreJob.join() }
        assertTrue("Caller cancellation must still propagate after consistent commit", restoreJob.isCancelled)

        // In-memory state of BOTH stores must be 100% consistent (both restored, journal cleaned)
        assertNull(rawPrefsStore.data.first()[AppPreferencesRepository.KEY_PENDING_BACKUP_RESTORE])
        assertEquals(Platform.DOUYU, prefsRepo.preferencesFlow.value.defaultPlatform)
        assertTrue(prefsRepo.preferencesFlow.value.dynamicColor)
        assertEquals("keep_tok_r2_3", prefsRepo.preferencesFlow.value.githubToken)
        assertEquals(listOf("huya:lpl"), libRepo.followedRooms.value.map { it.uniqueKey })
        assertEquals(listOf("新分组"), libRepo.followGroups.value.map { it.name })
        assertEquals(listOf("new_search"), libRepo.searchHistory.value)
        closeDataStoreScope(runScope)

        // 3. Reopen fresh repositories from disk -> ZERO split across both stores!
        val verifyScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val verifyPrefsStore = PreferenceDataStoreFactory.create(scope = verifyScope) { prefsFile }
            val verifyLibStore = PreferenceDataStoreFactory.create(scope = verifyScope) { libFile }
            val reopenedPrefs = AppPreferencesRepository(dataStore = verifyPrefsStore, scope = verifyScope)
            val reopenedLib = UserLibraryRepository(dataStore = verifyLibStore, scope = verifyScope)
            reopenedPrefs.awaitLoaded()
            reopenedLib.awaitLoaded()

            assertNull(verifyPrefsStore.data.first()[AppPreferencesRepository.KEY_PENDING_BACKUP_RESTORE])
            assertEquals(Platform.DOUYU, reopenedPrefs.preferencesFlow.value.defaultPlatform)
            assertTrue(reopenedPrefs.preferencesFlow.value.dynamicColor)
            assertEquals("keep_tok_r2_3", reopenedPrefs.preferencesFlow.value.githubToken)
            assertEquals(listOf("huya:lpl"), reopenedLib.followedRooms.value.map { it.uniqueKey })
            assertEquals(listOf("新分组"), reopenedLib.followGroups.value.map { it.name })
            assertEquals(listOf("new_search"), reopenedLib.searchHistory.value)
        } finally {
            closeDataStoreScope(verifyScope)
        }
    }

    @Test
    fun `BackupManager rolls back cleanly to pre-restore values when cancelled during Phase 1 prefsRepo write before Phase 2 starts`() = runBlocking {
        val prefsFile = File(tempFolder.root, "codex_r2_3_phase1_cancel_prefs.preferences_pb")
        val libFile = File(tempFolder.root, "codex_r2_3_phase1_cancel_lib.preferences_pb")

        // 1. Seed initial pre-restore state on disk
        val seedScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val seedPrefs = AppPreferencesRepository(
            dataStore = PreferenceDataStoreFactory.create(scope = seedScope) { prefsFile },
            scope = seedScope
        )
        val seedLib = UserLibraryRepository(
            dataStore = PreferenceDataStoreFactory.create(scope = seedScope) { libFile },
            scope = seedScope
        )
        seedPrefs.awaitLoaded()
        seedLib.awaitLoaded()
        val oldRoom = LiveRoom(Platform.BILIBILI, "100", "200", "Old Room", streamerName = "Old")
        seedPrefs.updatePreferences {
            it.copy(
                defaultPlatform = Platform.HUYA,
                dynamicColor = false,
                githubToken = "keep_tok_phase1"
            )
        }
        seedLib.toggleFollow(oldRoom)
        seedLib.editFollowGroups(FollowGroupEdit.Save(null, "老分组", setOf(oldRoom.followKey)))
        seedLib.addSearchQuery("old_search")
        closeDataStoreScope(seedScope)

        // 2. Pause inside REAL AndroidX DataStore during Phase 1 prefsRepo write (attempt 1 only)
        val prefsWriteEntered = CompletableDeferred<Unit>()
        val prefsWriteRelease = CompletableDeferred<Unit>()
        val runScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val pausablePrefsStore = PreferenceDataStoreFactory.create(
            storage = PausablePreferencesStorage(
                file = prefsFile,
                pauseOnWriteAttempt = 1,
                onWritePaused = prefsWriteEntered,
                allowWriteToFinish = prefsWriteRelease
            ),
            scope = runScope
        )
        val rawLibStore = PreferenceDataStoreFactory.create(scope = runScope) { libFile }

        val prefsRepo = AppPreferencesRepository(dataStore = pausablePrefsStore, scope = runScope)
        val libRepo = UserLibraryRepository(dataStore = rawLibStore, scope = runScope)
        prefsRepo.awaitLoaded()
        libRepo.awaitLoaded()

        val manager = BackupManager(prefsRepo, libRepo)
        val preview = manager.prepareBackupJson(sampleOverwriteBackupJson())

        val restoreJob = launch(Dispatchers.Default) {
            manager.restore(preview, merge = false)
        }

        // Wait until Phase 1 pauses mid-writeData, then cancel BEFORE Phase 2 ever starts
        withTimeout(5_000L) { prefsWriteEntered.await() }
        restoreJob.cancel()
        prefsWriteRelease.complete(Unit)
        withTimeout(5_000L) { restoreJob.join() }
        assertTrue(restoreJob.isCancelled)

        // Both stores must remain consistently at pre-restore values with journal already cleaned up
        assertNull(pausablePrefsStore.data.first()[AppPreferencesRepository.KEY_PENDING_BACKUP_RESTORE])
        assertNull(rawLibStore.data.first()[UserLibraryRepository.KEY_LAST_RESTORE_TX])
        assertEquals(Platform.HUYA, prefsRepo.preferencesFlow.value.defaultPlatform)
        assertFalse(prefsRepo.preferencesFlow.value.dynamicColor)
        assertEquals("keep_tok_phase1", prefsRepo.preferencesFlow.value.githubToken)
        assertEquals(listOf("bilibili:100"), libRepo.followedRooms.value.map { it.uniqueKey })
        assertEquals(listOf("老分组"), libRepo.followGroups.value.map { it.name })
        assertEquals(listOf("old_search"), libRepo.searchHistory.value)
        closeDataStoreScope(runScope)

        // 3. Reopen fresh stores from disk -> BOTH stores remain 100% at pre-restore values!
        val verifyScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val verifyPrefsStore = PreferenceDataStoreFactory.create(scope = verifyScope) { prefsFile }
            val verifyLibStore = PreferenceDataStoreFactory.create(scope = verifyScope) { libFile }
            val reopenedPrefs = AppPreferencesRepository(dataStore = verifyPrefsStore, scope = verifyScope)
            val reopenedLib = UserLibraryRepository(dataStore = verifyLibStore, scope = verifyScope)
            reopenedPrefs.awaitLoaded()
            reopenedLib.awaitLoaded()

            assertNull(verifyPrefsStore.data.first()[AppPreferencesRepository.KEY_PENDING_BACKUP_RESTORE])
            assertNull(verifyLibStore.data.first()[UserLibraryRepository.KEY_LAST_RESTORE_TX])
            assertEquals(Platform.HUYA, reopenedPrefs.preferencesFlow.value.defaultPlatform)
            assertFalse(reopenedPrefs.preferencesFlow.value.dynamicColor)
            assertEquals("keep_tok_phase1", reopenedPrefs.preferencesFlow.value.githubToken)
            assertEquals(listOf("bilibili:100"), reopenedLib.followedRooms.value.map { it.uniqueKey })
            assertEquals(listOf("老分组"), reopenedLib.followGroups.value.map { it.name })
            assertEquals(listOf("old_search"), reopenedLib.searchHistory.value)
        } finally {
            closeDataStoreScope(verifyScope)
        }
    }

    @Test
    fun `BackupManager exportBackupJson reconciles committed pending restore before exporting so snapshot never mixes old prefs with new library`() = runBlocking {
        val prefsFile = File(tempFolder.root, "codex_r3_3_export_prefs.preferences_pb")
        val libFile = File(tempFolder.root, "codex_r3_3_export_lib.preferences_pb")

        // 1. Seed initial pre-restore state: defaultPlatform=HUYA and one followed room
        val seedScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val seedPrefs = AppPreferencesRepository(
            dataStore = PreferenceDataStoreFactory.create(scope = seedScope) { prefsFile },
            scope = seedScope
        )
        val seedLib = UserLibraryRepository(
            dataStore = PreferenceDataStoreFactory.create(scope = seedScope) { libFile },
            scope = seedScope
        )
        seedPrefs.awaitLoaded()
        seedLib.awaitLoaded()
        seedPrefs.updatePreferences {
            it.copy(
                defaultPlatform = Platform.HUYA,
                dynamicColor = false,
                githubToken = "secret_tok_r3_3"
            )
        }
        seedLib.toggleFollow(LiveRoom(Platform.BILIBILI, "100", "200", "Old Room", streamerName = "Old"))
        closeDataStoreScope(seedScope)

        // 2. Dual-store restore commits NEW prefs (DOUYU, dynamicColor=true) + NEW emptied followedRooms,
        //    but Phase 3 journal cleanup fails (leaving KEY_PENDING_BACKUP_RESTORE on disk).
        val faultScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val rawPrefsStore = PreferenceDataStoreFactory.create(scope = faultScope) { prefsFile }
        val rawLibStore = PreferenceDataStoreFactory.create(scope = faultScope) { libFile }
        val failPhase3PrefsStore = FaultInjectingDataStore(rawPrefsStore) { attempt -> attempt == 2 }

        val faultPrefs = AppPreferencesRepository(dataStore = failPhase3PrefsStore, scope = faultScope)
        val faultLib = UserLibraryRepository(dataStore = rawLibStore, scope = faultScope)
        faultPrefs.awaitLoaded()
        faultLib.awaitLoaded()

        val faultManager = BackupManager(faultPrefs, faultLib)
        val newEmptyLibraryBackup = """
            {
              "schemaVersion": 2,
              "appName": "PureStream",
              "preferences": {
                "defaultPlatform": "DOUYU",
                "dynamicColor": true
              },
              "followedRooms": [],
              "followGroups": []
            }
        """.trimIndent()
        val preview = faultManager.prepareBackupJson(newEmptyLibraryBackup)
        assertTrue(faultManager.restore(preview, merge = false).isSuccess)
        assertNotNull(rawPrefsStore.data.first()[AppPreferencesRepository.KEY_PENDING_BACKUP_RESTORE])
        assertNotNull(rawLibStore.data.first()[UserLibraryRepository.KEY_LAST_RESTORE_TX])
        closeDataStoreScope(faultScope)

        // 3. Simulate restart: recreate fresh repos + BackupManager and IMMEDIATELY call
        //    exportBackupJson() BEFORE calling reconcilePendingRestore()!
        val restartScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val restartPrefsStore = PreferenceDataStoreFactory.create(scope = restartScope) { prefsFile }
            val restartLibStore = PreferenceDataStoreFactory.create(scope = restartScope) { libFile }
            val reopenedPrefs = AppPreferencesRepository(dataStore = restartPrefsStore, scope = restartScope)
            val reopenedLib = UserLibraryRepository(dataStore = restartLibStore, scope = restartScope)
            val reopenedManager = BackupManager(reopenedPrefs, reopenedLib)

            val exportedJson = reopenedManager.exportBackupJson()
            val payload = BackupManager.backupJson.decodeFromString(
                PureStreamBackupPayload.serializer(),
                exportedJson
            )

            // Exported JSON MUST contain consistent NEW prefs AND NEW library (zero mix of old HUYA + new empty library!)
            assertEquals(Platform.DOUYU, payload.preferences.defaultPlatform)
            assertTrue(payload.preferences.dynamicColor)
            assertEquals("", payload.preferences.githubToken)
            assertTrue(payload.followedRooms.isEmpty())
            assertTrue(payload.followGroups.isEmpty())
            assertNull(
                "exportBackupJson must reconcile and clear stale pending journal",
                restartPrefsStore.data.first()[AppPreferencesRepository.KEY_PENDING_BACKUP_RESTORE]
            )
            assertFalse(reopenedManager.hasPendingRestore())
            assertEquals(Platform.DOUYU, reopenedPrefs.preferencesFlow.value.defaultPlatform)
        } finally {
            closeDataStoreScope(restartScope)
        }
    }

    @Test
    fun `BackupManager exportBackupJson fails cleanly without leaking mixed JSON and preserves journal when libraryRepo is unreadable`() = runBlocking {
        val prefsFile = File(tempFolder.root, "codex_r3_3_unreadable_prefs.preferences_pb")
        val libFile = File(tempFolder.root, "codex_r3_3_unreadable_lib.preferences_pb")

        // 1. Seed initial state & leave a committed pending journal on disk
        val seedScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val seedPrefs = AppPreferencesRepository(
            dataStore = PreferenceDataStoreFactory.create(scope = seedScope) { prefsFile },
            scope = seedScope
        )
        val seedLib = UserLibraryRepository(
            dataStore = PreferenceDataStoreFactory.create(scope = seedScope) { libFile },
            scope = seedScope
        )
        seedPrefs.awaitLoaded()
        seedLib.awaitLoaded()
        seedPrefs.updatePreferences { it.copy(defaultPlatform = Platform.HUYA, dynamicColor = false) }
        seedLib.toggleFollow(LiveRoom(Platform.BILIBILI, "100", "200", "Old", streamerName = "Old"))
        closeDataStoreScope(seedScope)

        val faultScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val rawPrefsStore = PreferenceDataStoreFactory.create(scope = faultScope) { prefsFile }
        val rawLibStore = PreferenceDataStoreFactory.create(scope = faultScope) { libFile }
        val failPhase3Prefs = AppPreferencesRepository(
            dataStore = FaultInjectingDataStore(rawPrefsStore) { attempt -> attempt == 2 },
            scope = faultScope
        )
        val healthyLib = UserLibraryRepository(dataStore = rawLibStore, scope = faultScope)
        failPhase3Prefs.awaitLoaded()
        healthyLib.awaitLoaded()
        val faultManager = BackupManager(failPhase3Prefs, healthyLib)
        assertTrue(faultManager.importBackupJson(sampleOverwriteBackupJson(), merge = false).isSuccess)
        assertNotNull(rawPrefsStore.data.first()[AppPreferencesRepository.KEY_PENDING_BACKUP_RESTORE])
        closeDataStoreScope(faultScope)

        // 2. Reopen with libraryRepo unreadable: exportBackupJson() must fail cleanly & keep journal intact
        val restartScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val restartPrefsStore = PreferenceDataStoreFactory.create(scope = restartScope) { prefsFile }
            val restartLibStore = PreferenceDataStoreFactory.create(scope = restartScope) { libFile }
            val libUnreadable = AtomicBoolean(true)
            val flakyLibStore = object : DataStore<Preferences> {
                override val data: Flow<Preferences>
                    get() = kotlinx.coroutines.flow.flow {
                        if (libUnreadable.get()) {
                            throw IOException("Simulated unreadable library store during export")
                        }
                        restartLibStore.data.collect { emit(it) }
                    }

                override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences {
                    if (libUnreadable.get()) {
                        throw IOException("Simulated unreadable library store during export")
                    }
                    return restartLibStore.updateData(transform)
                }
            }

            val reopenedPrefs = AppPreferencesRepository(dataStore = restartPrefsStore, scope = restartScope)
            val reopenedLib = UserLibraryRepository(dataStore = flakyLibStore, scope = restartScope)
            val reopenedManager = BackupManager(reopenedPrefs, reopenedLib)

            val failedExport = runCatching { reopenedManager.exportBackupJson() }
            assertTrue("exportBackupJson must fail when libraryRepo is unreadable", failedExport.isFailure)
            assertTrue(failedExport.exceptionOrNull() is IOException)
            assertNotNull(
                "Pending restore journal must stay intact when export fails during reconciliation",
                restartPrefsStore.data.first()[AppPreferencesRepository.KEY_PENDING_BACKUP_RESTORE]
            )

            // 3. Once libraryRepo becomes readable again, exportBackupJson() reconciles & exports consistent NEW data
            libUnreadable.set(false)
            val exportedJson = reopenedManager.exportBackupJson()
            val payload = BackupManager.backupJson.decodeFromString(
                PureStreamBackupPayload.serializer(),
                exportedJson
            )
            assertEquals(Platform.DOUYU, payload.preferences.defaultPlatform)
            assertTrue(payload.preferences.dynamicColor)
            assertEquals(listOf("huya:lpl"), payload.followedRooms.map { it.uniqueKey })
            assertNull(restartPrefsStore.data.first()[AppPreferencesRepository.KEY_PENDING_BACKUP_RESTORE])
        } finally {
            closeDataStoreScope(restartScope)
        }
    }

    @Test
    fun `UserLibraryRepository probeFileWith and deleteRecording retain entry when external volume is unmounted and prune when mounted and absent`() = runBlocking {
        // 1. Direct verification of pure probeFileWith state machine
        assertEquals(
            UserLibraryRepository.StoragePresence.EXISTS,
            UserLibraryRepository.probeFileWith(
                fileExists = { true },
                externalStorageStateProvider = { Environment.MEDIA_UNMOUNTED },
                isExternalStoragePath = { true },
                parentDirReadable = { false },
                storageRootAvailable = { false }
            )
        )

        for (unmountedState in listOf(
            Environment.MEDIA_UNMOUNTED,
            Environment.MEDIA_REMOVED,
            Environment.MEDIA_EJECTING,
            Environment.MEDIA_UNKNOWN,
            Environment.MEDIA_BAD_REMOVAL,
            Environment.MEDIA_CHECKING,
            null
        )) {
            assertEquals(
                "Expected UNKNOWN when external volume state is $unmountedState",
                UserLibraryRepository.StoragePresence.UNKNOWN,
                UserLibraryRepository.probeFileWith(
                    fileExists = { false },
                    externalStorageStateProvider = { unmountedState },
                    isExternalStoragePath = { true },
                    parentDirReadable = { false },
                    storageRootAvailable = { false }
                )
            )
        }

        // Mounted external volume + readable parent dir -> ABSENT
        assertEquals(
            UserLibraryRepository.StoragePresence.ABSENT,
            UserLibraryRepository.probeFileWith(
                fileExists = { false },
                externalStorageStateProvider = { Environment.MEDIA_MOUNTED },
                isExternalStoragePath = { true },
                parentDirReadable = { true },
                storageRootAvailable = { false }
            )
        )
        assertEquals(
            UserLibraryRepository.StoragePresence.ABSENT,
            UserLibraryRepository.probeFileWith(
                fileExists = { false },
                externalStorageStateProvider = { Environment.MEDIA_MOUNTED_READ_ONLY },
                isExternalStoragePath = { true },
                parentDirReadable = { true },
                storageRootAvailable = { false }
            )
        )

        // Mounted external volume + deleted PureStream subdir + live storage root -> ABSENT
        assertEquals(
            UserLibraryRepository.StoragePresence.ABSENT,
            UserLibraryRepository.probeFileWith(
                fileExists = { false },
                externalStorageStateProvider = { Environment.MEDIA_MOUNTED },
                isExternalStoragePath = { true },
                parentDirReadable = { false },
                storageRootAvailable = { true }
            )
        )

        // Neither parent dir nor storage root readable -> UNKNOWN
        assertEquals(
            UserLibraryRepository.StoragePresence.UNKNOWN,
            UserLibraryRepository.probeFileWith(
                fileExists = { false },
                externalStorageStateProvider = { Environment.MEDIA_MOUNTED },
                isExternalStoragePath = { true },
                parentDirReadable = { false },
                storageRootAvailable = { false }
            )
        )

        // Path heuristic recognizes Android external storage paths even when Context external dirs are unavailable
        assertTrue(
            UserLibraryRepository.isExternalStorageFile(
                ContextWrapper(null),
                File("/storage/emulated/0/Android/data/io.github.kasuganobot.stream/files/Movies/PureStream/rec.flv")
            )
        )
        assertTrue(
            UserLibraryRepository.isExternalStorageFile(
                ContextWrapper(null),
                File("/storage/1234-5678/Android/data/io.github.kasuganobot.stream/files/Movies/PureStream/rec.flv")
            )
        )
        assertFalse(
            UserLibraryRepository.isExternalStorageFile(
                ContextWrapper(null),
                tempFolder.newFile("non_external_probe.flv")
            )
        )

        // 2. End-to-end deleteRecording: unmounted external volume -> Result.failure & recording retained on disk
        val libFile = File(tempFolder.root, "codex_r3_9_unmounted_volume.preferences_pb")
        val localScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val library = UserLibraryRepository(
            dataStore = PreferenceDataStoreFactory.create(scope = localScope) { libFile },
            scope = localScope
        )
        library.awaitLoaded()

        val externalFallbackPath =
            "/storage/1234-5678/Android/data/io.github.kasuganobot.stream/files/Movies/PureStream/fallback_rec.flv"
        val recItem = RecordedVideoItem(
            id = "rec-ext-unmounted",
            platform = Platform.DOUYU,
            roomId = "9999",
            streamerName = "Anchor",
            title = "External SD Fallback Recording",
            fileName = "fallback_rec.flv",
            uriString = "file://$externalFallbackPath",
            filePath = externalFallbackPath,
            sizeBytes = 2048L,
            durationSec = 30L,
            createdAtMs = 1_760_000_000_000L
        )
        library.addRecording(recItem)

        val unmountedRes = library.deleteRecording(
            item = recItem,
            storage = object : UserLibraryRepository.RecordingStorageAccess {
                override fun deleteContentUri(uriString: String): Int = 0
                override fun probeContentUri(uriString: String): UserLibraryRepository.StoragePresence =
                    UserLibraryRepository.StoragePresence.ABSENT
                override fun probeFile(file: File): UserLibraryRepository.StoragePresence =
                    UserLibraryRepository.probeFileWith(
                        fileExists = { false },
                        externalStorageStateProvider = { Environment.MEDIA_UNMOUNTED },
                        isExternalStoragePath = { true },
                        parentDirReadable = { false },
                        storageRootAvailable = { false }
                    )
            }
        )
        assertTrue("Unmounted external volume must fail deletion and preserve index", unmountedRes.isFailure)
        assertTrue(unmountedRes.exceptionOrNull()?.message.orEmpty().contains("外部存储卷"))
        assertEquals(listOf("rec-ext-unmounted"), library.recordings.value.map { it.id })

        // Verify persisted DataStore still retains the recording after reopening
        closeDataStoreScope(localScope)
        val reopenScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val reopened = UserLibraryRepository(
                dataStore = PreferenceDataStoreFactory.create(scope = reopenScope) { libFile },
                scope = reopenScope
            )
            reopened.awaitLoaded()
            assertEquals(listOf("rec-ext-unmounted"), reopened.recordings.value.map { it.id })

            // 3. Once volume is mounted and parent directory is readable (confirmed ABSENT) -> prunes stale index cleanly
            val mountedAbsentRes = reopened.deleteRecording(
                item = recItem,
                storage = object : UserLibraryRepository.RecordingStorageAccess {
                    override fun deleteContentUri(uriString: String): Int = 0
                    override fun probeContentUri(uriString: String): UserLibraryRepository.StoragePresence =
                        UserLibraryRepository.StoragePresence.ABSENT
                    override fun probeFile(file: File): UserLibraryRepository.StoragePresence =
                        UserLibraryRepository.probeFileWith(
                            fileExists = { false },
                            externalStorageStateProvider = { Environment.MEDIA_MOUNTED },
                            isExternalStoragePath = { true },
                            parentDirReadable = { true },
                            storageRootAvailable = { true }
                        )
                }
            )
            assertTrue("Mounted volume with confirmed absent file should prune stale index", mountedAbsentRes.isSuccess)
            assertTrue(reopened.recordings.value.isEmpty())
        } finally {
            closeDataStoreScope(reopenScope)
        }
    }

    @Test
    fun `BackupManager exportBackupJson never exports impossible mixed snapshot when concurrent updatePreferences is cancelled mid-write`() = runBlocking {
        // Exact Codex Round 4 Finding #3 repro:
        // Pause prefsRepo.updatePreferences(DOUYU) AND libraryRepo.addSearchQuery("new-search")
        // inside real AndroidX DataStore, cancel updatePreferences caller, start exportBackupJson(),
        // then release DOUYU before releasing new-search -> exported snapshot must NEVER be HUYA + [new-search]!
        val prefsFile = File(tempFolder.root, "codex_r4_3_export_atomic_prefs.preferences_pb")
        val libFile = File(tempFolder.root, "codex_r4_3_export_atomic_lib.preferences_pb")

        // 1. Seed initial simultaneous state: (HUYA, [])
        val seedScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val seedPrefs = AppPreferencesRepository(
            dataStore = PreferenceDataStoreFactory.create(scope = seedScope) { prefsFile },
            scope = seedScope
        )
        val seedLib = UserLibraryRepository(
            dataStore = PreferenceDataStoreFactory.create(scope = seedScope) { libFile },
            scope = seedScope
        )
        seedPrefs.awaitLoaded()
        seedLib.awaitLoaded()
        seedPrefs.updatePreferences { it.copy(defaultPlatform = Platform.HUYA) }
        closeDataStoreScope(seedScope)

        // 2. Reopen BOTH stores backed by real AndroidX DataStore + PausablePreferencesStorage
        val prefsWritePaused = CompletableDeferred<Unit>()
        val prefsWriteRelease = CompletableDeferred<Unit>()
        val libWritePaused = CompletableDeferred<Unit>()
        val libWriteRelease = CompletableDeferred<Unit>()

        val runScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val pausablePrefsStore = PreferenceDataStoreFactory.create(
                storage = PausablePreferencesStorage(
                    file = prefsFile,
                    pauseOnWriteAttempt = 1,
                    onWritePaused = prefsWritePaused,
                    allowWriteToFinish = prefsWriteRelease
                ),
                scope = runScope
            )
            val pausableLibStore = PreferenceDataStoreFactory.create(
                storage = PausablePreferencesStorage(
                    file = libFile,
                    pauseOnWriteAttempt = 1,
                    onWritePaused = libWritePaused,
                    allowWriteToFinish = libWriteRelease
                ),
                scope = runScope
            )

            val prefsRepo = AppPreferencesRepository(dataStore = pausablePrefsStore, scope = runScope)
            val libRepo = UserLibraryRepository(dataStore = pausableLibStore, scope = runScope)
            prefsRepo.awaitLoaded()
            libRepo.awaitLoaded()

            val manager = BackupManager(prefsRepo, libRepo)

            val prefsJob = launch(Dispatchers.Default) {
                prefsRepo.updatePreferences { it.copy(defaultPlatform = Platform.DOUYU) }
            }
            val libJob = launch(Dispatchers.Default) {
                libRepo.addSearchQuery("new-search")
            }

            // Wait until BOTH real DataStore actors are paused mid-writeData
            withTimeout(5_000L) { prefsWritePaused.await() }
            withTimeout(5_000L) { libWritePaused.await() }

            // Cancel the updatePreferences caller while DOUYU is still in flight inside DataStore's actor!
            prefsJob.cancel()
            delay(80L)

            // prefsRepo.writeMutex MUST stay locked via NonCancellable until DataStore finishes writing DOUYU
            assertFalse(
                "updatePreferences must not detach and release writeMutex while DataStore write is still in flight",
                prefsJob.isCompleted
            )

            // Start exportBackupJson() concurrently while DOUYU is still paused
            val exportDeferred = async(Dispatchers.Default) {
                manager.exportBackupJson()
            }
            delay(80L)
            assertFalse(
                "exportBackupJson must wait behind in-flight prefs write instead of reading stale HUYA",
                exportDeferred.isCompleted
            )

            // Release DOUYU first (commits at t1 -> (DOUYU, [])), then release new-search (commits at t2 -> (DOUYU, [new-search]))
            prefsWriteRelease.complete(Unit)
            withTimeout(5_000L) { prefsJob.join() }
            assertTrue("Caller cancellation must still propagate after DOUYU commits", prefsJob.isCancelled)
            assertEquals(Platform.DOUYU, prefsRepo.preferencesFlow.value.defaultPlatform)

            libWriteRelease.complete(Unit)
            withTimeout(5_000L) { libJob.join() }

            val exportedJson = withTimeout(5_000L) { exportDeferred.await() }
            val payload = BackupManager.backupJson.decodeFromString(
                PureStreamBackupPayload.serializer(),
                exportedJson
            )

            // State (HUYA, ["new-search"]) NEVER existed simultaneously at any point in history!
            assertFalse(
                "Exported impossible mixed snapshot (HUYA + [new-search]) that never existed simultaneously!",
                payload.preferences.defaultPlatform == Platform.HUYA && payload.searchHistory.contains("new-search")
            )
            assertEquals(Platform.DOUYU, payload.preferences.defaultPlatform)
            assertEquals(listOf("new-search"), payload.searchHistory)
        } finally {
            prefsWriteRelease.complete(Unit)
            libWriteRelease.complete(Unit)
            closeDataStoreScope(runScope)
        }
    }

    @Test
    fun `UserLibraryRepository probeFile and deleteRecording classify chmod 000 parent or ancestor dir as UNKNOWN and retain recording`() = runBlocking {
        // Exact Codex Round 4 Finding #9 repro on a real mounted local filesystem
        val mountedBase = tempFolder.newFolder("codex_r4_9_mounted")
        val lockedDir = File(mountedBase, "locked_parent").apply { mkdirs() }
        val realRecording = File(lockedDir, "live_clip.flv").apply {
            writeBytes(byteArrayOf(0x46, 0x4C, 0x56, 0x01, 0x05))
        }

        val lockedGrandparent = File(mountedBase, "locked_grandparent")
        val nestedDir = File(lockedGrandparent, "nested").apply { mkdirs() }
        val nestedRecording = File(nestedDir, "nested_clip.flv").apply {
            writeBytes(byteArrayOf(0x46, 0x4C, 0x56, 0x01, 0x05))
        }

        val readOnlyNoExecDir = File(mountedBase, "read_only_no_exec").apply { mkdirs() }
        val noExecRecording = File(readOnlyNoExecDir, "no_exec_clip.flv").apply {
            writeBytes(byteArrayOf(0x46, 0x4C, 0x56, 0x01, 0x05))
        }

        val genuinelyMissingFile = File(mountedBase, "deleted_subdir/gone_clip.flv")

        val storageAccess = UserLibraryRepository.AndroidRecordingStorageAccess(ContextWrapper(null))
        val libFile = File(tempFolder.root, "codex_r4_9_chmod000.preferences_pb")
        val localScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        try {
            // Apply chmod 000 on lockedDir and lockedGrandparent, chmod 444 (no search bit) on readOnlyNoExecDir
            assertTrue(lockedDir.setReadable(false, false))
            assertTrue(lockedDir.setExecutable(false, false))
            assertTrue(lockedGrandparent.setReadable(false, false))
            assertTrue(lockedGrandparent.setExecutable(false, false))
            assertTrue(readOnlyNoExecDir.setReadable(true, false))
            assertTrue(readOnlyNoExecDir.setExecutable(false, false))

            // Confirm the OS enforces chmod 000 for this non-root process
            assertTrue("Parent dir itself should still exist", lockedDir.exists())
            assertFalse("file.exists() returns false under chmod 000 parent", realRecording.exists())
            assertFalse("parent.canRead() returns false under chmod 000", lockedDir.canRead())
            assertFalse("parent.canExecute() returns false under chmod 000", lockedDir.canExecute())

            // 1. Direct probeFile assertions
            assertEquals(
                "chmod 000 parent directory must be classified as UNKNOWN, NEVER ABSENT",
                UserLibraryRepository.StoragePresence.UNKNOWN,
                storageAccess.probeFile(realRecording)
            )
            assertEquals(
                "chmod 000 grandparent directory must be classified as UNKNOWN, NEVER ABSENT",
                UserLibraryRepository.StoragePresence.UNKNOWN,
                storageAccess.probeFile(nestedRecording)
            )
            assertEquals(
                "Directory missing execute/search bit (chmod 444) must be classified as UNKNOWN",
                UserLibraryRepository.StoragePresence.UNKNOWN,
                storageAccess.probeFile(noExecRecording)
            )
            assertEquals(
                "Genuinely missing subdir under readable/searchable mounted dir should still be ABSENT",
                UserLibraryRepository.StoragePresence.ABSENT,
                storageAccess.probeFile(genuinelyMissingFile)
            )

            // 2. End-to-end deleteRecording must fail and preserve KEY_RECORDINGS on disk
            val library = UserLibraryRepository(
                dataStore = PreferenceDataStoreFactory.create(scope = localScope) { libFile },
                scope = localScope
            )
            library.awaitLoaded()

            val lockedItem = RecordedVideoItem(
                id = "rec-chmod-000",
                platform = Platform.BILIBILI,
                roomId = "6",
                streamerName = "Anchor",
                title = "Locked Dir Recording",
                fileName = realRecording.name,
                uriString = realRecording.toURI().toString(),
                filePath = realRecording.absolutePath,
                sizeBytes = 5L,
                durationSec = 12L,
                createdAtMs = 1_760_000_000_000L
            )
            library.addRecording(lockedItem)

            val deleteRes = library.deleteRecording(lockedItem, storageAccess)
            assertTrue("deleteRecording must fail on chmod 000 parent dir", deleteRes.isFailure)
            assertEquals(listOf("rec-chmod-000"), library.recordings.value.map { it.id })
            closeDataStoreScope(localScope)

            // Reopen DataStore to verify KEY_RECORDINGS persisted intact
            val reopenScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                val reopened = UserLibraryRepository(
                    dataStore = PreferenceDataStoreFactory.create(scope = reopenScope) { libFile },
                    scope = reopenScope
                )
                reopened.awaitLoaded()
                assertEquals(listOf("rec-chmod-000"), reopened.recordings.value.map { it.id })
            } finally {
                closeDataStoreScope(reopenScope)
            }
        } finally {
            // Always restore permissions so TemporaryFolder cleanup succeeds cleanly
            lockedDir.setReadable(true, false)
            lockedDir.setExecutable(true, false)
            lockedGrandparent.setReadable(true, false)
            lockedGrandparent.setExecutable(true, false)
            readOnlyNoExecDir.setReadable(true, false)
            readOnlyNoExecDir.setExecutable(true, false)
            closeDataStoreScope(localScope)
        }

        // Verify the real file was never deleted while inaccessible
        assertTrue("Underlying recording file must still exist after restoring permissions", realRecording.exists())
    }

    @Test
    fun `UserLibraryRepository setFollow and deduplicateRooms transitively merge pre-existing duplicate alias rooms and remap all groups`() = runBlocking {
        // Exact Codex Round 4 Finding #10 repro:
        // 1. Pre-populate real DataStore with BOTH room("123") in Group A AND room("456", isPinned=true) in Group B
        val libFile = File(tempFolder.root, "codex_r4_10_merge_aliases.preferences_pb")
        val localScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val library = UserLibraryRepository(
            dataStore = PreferenceDataStoreFactory.create(scope = localScope) { libFile },
            scope = localScope
        )
        library.awaitLoaded()

        val room123 = LiveRoom(
            platform = Platform.BILIBILI,
            roomId = "123",
            realRoomId = "123",
            title = "Short ID Room",
            streamerName = "Streamer"
        )
        val room456 = LiveRoom(
            platform = Platform.BILIBILI,
            roomId = "456",
            realRoomId = "456",
            title = "Real ID Room",
            streamerName = "Streamer"
        )
        library.setFollow(room123, true)
        library.setFollow(room456, true)
        library.togglePin(Platform.BILIBILI, "456")
        library.editFollowGroups(FollowGroupEdit.Save(null, "Group A", setOf(room123.followKey)))
        library.editFollowGroups(FollowGroupEdit.Save(null, "Group B", setOf(room456.followKey)))
        assertEquals(2, library.followedRooms.value.size)

        // Call setFollow(true) with a room bridging 123 <-> 456
        val bridgingRoom = LiveRoom(
            platform = Platform.BILIBILI,
            roomId = "123",
            realRoomId = "456",
            title = "Bridged Room",
            streamerName = "Streamer"
        )
        assertTrue(library.setFollow(bridgingRoom, true))

        // Must collapse into 1 surviving room preserving isPinned=true and BOTH aliases!
        assertEquals(1, library.followedRooms.value.size)
        val surviving = library.followedRooms.value.single()
        assertTrue("Merged room must preserve isPinned if any duplicate was pinned", surviving.isPinned)
        assertTrue(surviving.matchesRoomId(Platform.BILIBILI, "123"))
        assertTrue(surviving.matchesRoomId(Platform.BILIBILI, "456"))

        // BOTH Group A and Group B must now reference surviving.followKey (zero dangling removed keys!)
        val groupA = library.followGroups.value.first { it.name == "Group A" }
        val groupB = library.followGroups.value.first { it.name == "Group B" }
        assertEquals(setOf(surviving.followKey), groupA.roomKeys)
        assertEquals(setOf(surviving.followKey), groupB.roomKeys)
        closeDataStoreScope(localScope)

        // Verify persisted DataStore state after reopen
        val reopenScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val reopened = UserLibraryRepository(
                dataStore = PreferenceDataStoreFactory.create(scope = reopenScope) { libFile },
                scope = reopenScope
            )
            reopened.awaitLoaded()
            assertEquals(1, reopened.followedRooms.value.size)
            val reopenedSurviving = reopened.followedRooms.value.single()
            assertEquals(surviving.followKey, reopenedSurviving.followKey)
            assertTrue(reopenedSurviving.isPinned)
            assertEquals(setOf(surviving.followKey), reopened.followGroups.value.first { it.name == "Group A" }.roomKeys)
            assertEquals(setOf(surviving.followKey), reopened.followGroups.value.first { it.name == "Group B" }.roomKeys)
        } finally {
            closeDataStoreScope(reopenScope)
        }

        // 2. Transitive connected-component merging in deduplicateRooms + BackupManager restore
        val transitiveInput = listOf(
            LiveRoom(Platform.BILIBILI, roomId = "123", realRoomId = "123", title = "A", streamerName = "S"),
            LiveRoom(Platform.BILIBILI, roomId = "456", realRoomId = "456", title = "B", streamerName = "S", isPinned = true),
            LiveRoom(Platform.BILIBILI, roomId = "123", realRoomId = "456", title = "Bridge", streamerName = "S")
        )
        val deduped = UserLibraryRepository.deduplicateRooms(transitiveInput, keepPins = true)
        assertEquals("Transitive bridge must collapse all 3 entries into 1 room", 1, deduped.size)
        assertTrue(deduped.single().isPinned)
        assertTrue(deduped.single().matchesRoomId(Platform.BILIBILI, "123"))
        assertTrue(deduped.single().matchesRoomId(Platform.BILIBILI, "456"))

        val backupLibFile = File(tempFolder.root, "codex_r4_10_transitive_restore.preferences_pb")
        val backupScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val restoreLib = UserLibraryRepository(
                dataStore = PreferenceDataStoreFactory.create(scope = backupScope) { backupLibFile },
                scope = backupScope
            )
            restoreLib.awaitLoaded()
            restoreLib.restoreLibrarySnapshot(
                followed = transitiveInput,
                categories = null,
                history = null,
                merge = false,
                groups = listOf(
                    FollowGroup(id = "ga", name = "Group A", roomKeys = setOf("bilibili:123")),
                    FollowGroup(id = "gb", name = "Group B", roomKeys = setOf("bilibili:456"))
                )
            )
            assertEquals(1, restoreLib.followedRooms.value.size)
            val restoredKey = restoreLib.followedRooms.value.single().followKey
            assertEquals(setOf(restoredKey), restoreLib.followGroups.value.first { it.name == "Group A" }.roomKeys)
            assertEquals(setOf(restoredKey), restoreLib.followGroups.value.first { it.name == "Group B" }.roomKeys)
        } finally {
            closeDataStoreScope(backupScope)
        }
    }

    @Test
    fun `AppPreferencesRepository readReconciledPreferences and updatePreferencesReturning return authoritative reconciled snapshots`() = runBlocking {
        val prefsFile = File(tempFolder.root, "codex_r5_3_reconciled_prefs.preferences_pb")
        val libFile = File(tempFolder.root, "codex_r5_3_reconciled_lib.preferences_pb")

        // 1. Seed initial state & verify updatePreferencesReturning returns exact committed AppPreferences
        val seedScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val seedPrefs = AppPreferencesRepository(
            dataStore = PreferenceDataStoreFactory.create(scope = seedScope) { prefsFile },
            scope = seedScope
        )
        val seedLib = UserLibraryRepository(
            dataStore = PreferenceDataStoreFactory.create(scope = seedScope) { libFile },
            scope = seedScope
        )
        seedPrefs.awaitLoaded()
        seedLib.awaitLoaded()

        val committed = seedPrefs.updatePreferencesReturning {
            it.copy(
                defaultPlatform = Platform.HUYA,
                githubOwner = "owner-before",
                githubRepo = "repo-before",
                autoCheckUpdate = false
            )
        }
        assertEquals(Platform.HUYA, committed.defaultPlatform)
        assertEquals("owner-before", committed.githubOwner)
        assertEquals("repo-before", committed.githubRepo)
        assertFalse(committed.autoCheckUpdate)
        assertEquals(committed, seedPrefs.readReconciledPreferences())
        closeDataStoreScope(seedScope)

        // 2. Leave a committed two-phase restore journal on disk (Phase 2 committed DOUYU + new repo, Phase 3 cleanup failed)
        val faultScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val rawPrefsStore = PreferenceDataStoreFactory.create(scope = faultScope) { prefsFile }
        val rawLibStore = PreferenceDataStoreFactory.create(scope = faultScope) { libFile }
        val failPhase3Prefs = AppPreferencesRepository(
            dataStore = FaultInjectingDataStore(rawPrefsStore) { attempt -> attempt == 2 },
            scope = faultScope
        )
        val healthyLib = UserLibraryRepository(dataStore = rawLibStore, scope = faultScope)
        failPhase3Prefs.awaitLoaded()
        healthyLib.awaitLoaded()

        val faultManager = BackupManager(failPhase3Prefs, healthyLib)
        val newBackup = """
            {
              "schemaVersion": 2,
              "appName": "PureStream",
              "preferences": {
                "defaultPlatform": "DOUYU",
                "githubOwner": "owner-after",
                "githubRepo": "repo-after",
                "autoCheckUpdate": true
              },
              "followedRooms": []
            }
        """.trimIndent()
        assertTrue(faultManager.importBackupJson(newBackup, merge = false).isSuccess)
        assertNotNull(rawPrefsStore.data.first()[AppPreferencesRepository.KEY_PENDING_BACKUP_RESTORE])
        closeDataStoreScope(faultScope)

        // 3. Reopen fresh repos: before reconciliation preferencesFlow shows masked previousPreferences (HUYA / owner-before),
        //    whereas readReconciledPreferences() reconciles the journal and returns exact committed (DOUYU / owner-after)!
        val reopenScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val reopenPrefsStore = PreferenceDataStoreFactory.create(scope = reopenScope) { prefsFile }
            val reopenLibStore = PreferenceDataStoreFactory.create(scope = reopenScope) { libFile }
            val reopenedPrefs = AppPreferencesRepository(dataStore = reopenPrefsStore, scope = reopenScope)
            val reopenedLib = UserLibraryRepository(dataStore = reopenLibStore, scope = reopenScope)
            // Wire reconciler just like AppContainer does
            val reopenedManager = BackupManager(reopenedPrefs, reopenedLib)
            reopenedPrefs.awaitLoaded()
            reopenedLib.awaitLoaded()

            assertEquals("owner-before", reopenedPrefs.preferencesFlow.value.githubOwner)

            val reconciled = reopenedPrefs.readReconciledPreferences()
            assertEquals(Platform.DOUYU, reconciled.defaultPlatform)
            assertEquals("owner-after", reconciled.githubOwner)
            assertEquals("repo-after", reconciled.githubRepo)
            assertTrue(reconciled.autoCheckUpdate)
            assertEquals(reconciled, reopenedPrefs.preferencesFlow.value)
            assertFalse(reopenedManager.hasPendingRestore())
        } finally {
            closeDataStoreScope(reopenScope)
        }
    }

    @Test
    fun `UserLibraryRepository probeFileWith and deleteRecording classify target file-level ACL or listed entry as UNKNOWN and retain recording`() = runBlocking {
        // Exact Codex Round 5 Finding #9 repro:
        // 1. Parent dir is readable & searchable, parent.list() STILL contains target.name, yet File.exists() == false!
        assertEquals(
            "Target listed in readable parent dir while File.exists()==false must be UNKNOWN, NEVER ABSENT",
            UserLibraryRepository.StoragePresence.UNKNOWN,
            UserLibraryRepository.probeFileWith(
                fileExists = { false },
                externalStorageStateProvider = { Environment.MEDIA_MOUNTED },
                isExternalStoragePath = { false },
                parentDirReadable = { true },
                storageRootAvailable = { true },
                parentOrAncestorState = { UserLibraryRepository.DirectoryProbeState.ACCESSIBLE },
                targetProbe = { UserLibraryRepository.StoragePresence.ABSENT },
                parentDirContainsTarget = { true }
            )
        )

        // 2. Target NIO readAttributes throws AccessDeniedException / IOException / SecurityException -> UNKNOWN!
        assertEquals(
            "Target AccessDeniedException must be classified as UNKNOWN",
            UserLibraryRepository.StoragePresence.UNKNOWN,
            UserLibraryRepository.probeFileWith(
                fileExists = { false },
                externalStorageStateProvider = { Environment.MEDIA_MOUNTED },
                isExternalStoragePath = { false },
                parentDirReadable = { true },
                storageRootAvailable = { true },
                parentOrAncestorState = { UserLibraryRepository.DirectoryProbeState.ACCESSIBLE },
                targetProbe = { throw java.nio.file.AccessDeniedException("/tmp/acl_denied.flv") },
                parentDirContainsTarget = { false }
            )
        )
        assertEquals(
            "Target IOException must be classified as UNKNOWN",
            UserLibraryRepository.StoragePresence.UNKNOWN,
            UserLibraryRepository.probeFileWith(
                fileExists = { false },
                externalStorageStateProvider = { Environment.MEDIA_MOUNTED },
                isExternalStoragePath = { false },
                parentDirReadable = { true },
                storageRootAvailable = { true },
                parentOrAncestorState = { UserLibraryRepository.DirectoryProbeState.ACCESSIBLE },
                targetProbe = { throw IOException("Simulated EIO on stat") },
                parentDirContainsTarget = { false }
            )
        )

        // 3. Parent directory list() returns null (I/O error) -> UNKNOWN!
        assertEquals(
            "Null parent listing must be classified as UNKNOWN",
            UserLibraryRepository.StoragePresence.UNKNOWN,
            UserLibraryRepository.probeFileWith(
                fileExists = { false },
                externalStorageStateProvider = { Environment.MEDIA_MOUNTED },
                isExternalStoragePath = { false },
                parentDirReadable = { true },
                storageRootAvailable = { true },
                parentOrAncestorState = { UserLibraryRepository.DirectoryProbeState.ACCESSIBLE },
                targetProbe = { UserLibraryRepository.StoragePresence.ABSENT },
                parentDirContainsTarget = { null }
            )
        )

        // 4. Normal confirmed absent: NoSuchFileException + parent accessible + !parentEntries.contains(name) -> ABSENT!
        assertEquals(
            "Confirmed NoSuchFileException with readable parent excluding file name must be ABSENT",
            UserLibraryRepository.StoragePresence.ABSENT,
            UserLibraryRepository.probeFileWith(
                fileExists = { false },
                externalStorageStateProvider = { Environment.MEDIA_MOUNTED },
                isExternalStoragePath = { false },
                parentDirReadable = { true },
                storageRootAvailable = { true },
                parentOrAncestorState = { UserLibraryRepository.DirectoryProbeState.ACCESSIBLE },
                targetProbe = { throw java.nio.file.NoSuchFileException("/tmp/really_gone.flv") },
                parentDirContainsTarget = { false }
            )
        )

        // 5. Real filesystem: broken symlink has File.exists()==false yet entry exists in parent -> NOT ABSENT!
        val dir = tempFolder.newFolder("codex_r5_9_acl_dir")
        val brokenLink = File(dir, "dangling_rec.flv")
        java.nio.file.Files.createSymbolicLink(
            brokenLink.toPath(),
            File(dir, "nonexistent_target.flv").toPath()
        )
        assertFalse("Broken symlink reports File.exists()==false", brokenLink.exists())
        val realStorage = UserLibraryRepository.AndroidRecordingStorageAccess(ContextWrapper(null))
        assertEquals(
            "Broken symlink still has directory entry (NOFOLLOW_LINKS stat succeeds -> EXISTS)",
            UserLibraryRepository.StoragePresence.EXISTS,
            realStorage.probeFile(brokenLink)
        )

        // 6. End-to-end deleteRecording: ACL-denied file retains KEY_RECORDINGS; confirmed absent prunes index!
        val libFile = File(tempFolder.root, "codex_r5_9_acl_delete.preferences_pb")
        val localScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val library = UserLibraryRepository(
            dataStore = PreferenceDataStoreFactory.create(scope = localScope) { libFile },
            scope = localScope
        )
        library.awaitLoaded()

        val aclFile = File(dir, "acl_protected.flv")
        val aclItem = RecordedVideoItem(
            id = "rec-acl-denied",
            platform = Platform.BILIBILI,
            roomId = "6",
            streamerName = "Anchor",
            title = "ACL Protected Recording",
            fileName = aclFile.name,
            uriString = aclFile.toURI().toString(),
            filePath = aclFile.absolutePath,
            sizeBytes = 4096L,
            durationSec = 20L,
            createdAtMs = 1_760_000_000_000L
        )
        library.addRecording(aclItem)

        val aclRes = library.deleteRecording(
            item = aclItem,
            storage = object : UserLibraryRepository.RecordingStorageAccess {
                override fun deleteContentUri(uriString: String): Int = 0
                override fun probeContentUri(uriString: String): UserLibraryRepository.StoragePresence =
                    UserLibraryRepository.StoragePresence.ABSENT
                override fun probeFile(file: File): UserLibraryRepository.StoragePresence =
                    UserLibraryRepository.probeFileWith(
                        fileExists = { false },
                        externalStorageStateProvider = { Environment.MEDIA_MOUNTED },
                        isExternalStoragePath = { false },
                        parentDirReadable = { true },
                        storageRootAvailable = { true },
                        parentOrAncestorState = { UserLibraryRepository.DirectoryProbeState.ACCESSIBLE },
                        targetProbe = { throw java.nio.file.AccessDeniedException(file.path) },
                        parentDirContainsTarget = { true }
                    )
            }
        )
        assertTrue("ACL-denied target must fail deletion and preserve recording index", aclRes.isFailure)
        assertEquals(listOf("rec-acl-denied"), library.recordings.value.map { it.id })
        closeDataStoreScope(localScope)

        // Reopen from disk to verify KEY_RECORDINGS was preserved, then confirm genuine ABSENT prunes cleanly
        val reopenScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val reopened = UserLibraryRepository(
                dataStore = PreferenceDataStoreFactory.create(scope = reopenScope) { libFile },
                scope = reopenScope
            )
            reopened.awaitLoaded()
            assertEquals(listOf("rec-acl-denied"), reopened.recordings.value.map { it.id })

            val confirmedAbsentRes = reopened.deleteRecording(
                item = aclItem,
                storage = object : UserLibraryRepository.RecordingStorageAccess {
                    override fun deleteContentUri(uriString: String): Int = 0
                    override fun probeContentUri(uriString: String): UserLibraryRepository.StoragePresence =
                        UserLibraryRepository.StoragePresence.ABSENT
                    override fun probeFile(file: File): UserLibraryRepository.StoragePresence =
                        UserLibraryRepository.probeFileWith(
                            fileExists = { false },
                            externalStorageStateProvider = { Environment.MEDIA_MOUNTED },
                            isExternalStoragePath = { false },
                            parentDirReadable = { true },
                            storageRootAvailable = { true },
                            parentOrAncestorState = { UserLibraryRepository.DirectoryProbeState.ACCESSIBLE },
                            targetProbe = { throw java.nio.file.NoSuchFileException(file.path) },
                            parentDirContainsTarget = { false }
                        )
                }
            )
            assertTrue("Confirmed absent recording should prune stale index", confirmedAbsentRes.isSuccess)
            assertTrue(reopened.recordings.value.isEmpty())
        } finally {
            closeDataStoreScope(reopenScope)
        }
    }

    @Test
    fun `UserLibraryRepository overwrite restore persists all merged component aliases in room_aliases and preserves isPinned`() = runBlocking {
        // Exact Codex Round 5 Finding #10 repro:
        // Overwrite restore (merge = false) of 5 short rooms 100..104 all mapped to realRoomId = "900",
        // where 104 has isPinned = true and belongs to Group X.
        val libFile = File(tempFolder.root, "codex_r5_10_five_aliases_overwrite.preferences_pb")
        val seedScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val library = UserLibraryRepository(
            dataStore = PreferenceDataStoreFactory.create(scope = seedScope) { libFile },
            scope = seedScope
        )
        library.awaitLoaded()

        // Seed an unrelated on-device pinned room to ensure overwrite restore still replaces pre-restore rooms
        library.setFollow(
            LiveRoom(
                platform = Platform.HUYA,
                roomId = "old-device-room",
                realRoomId = "old-device-room",
                title = "Old Device Room",
                streamerName = "Old",
                isPinned = true
            ),
            follow = true
        )
        library.togglePin(Platform.HUYA, "old-device-room")

        val importedFiveShortRooms = listOf("100", "101", "102", "103", "104").map { shortId ->
            LiveRoom(
                platform = Platform.BILIBILI,
                roomId = shortId,
                realRoomId = "900",
                title = "Short Room $shortId",
                streamerName = "Anchor 900",
                isPinned = shortId == "104"
            )
        }
        val importedGroups = listOf(
            FollowGroup(id = "group-x", name = "Group X", roomKeys = setOf("bilibili:104"))
        )

        library.restoreLibrarySnapshot(
            followed = importedFiveShortRooms,
            categories = null,
            history = null,
            merge = false,
            groups = importedGroups
        )

        // 1. Collapsed into 1 surviving room with isPinned == true (and old-device-room replaced!)
        assertEquals(1, library.followedRooms.value.size)
        val surviving = library.followedRooms.value.single()
        assertEquals(Platform.BILIBILI, surviving.platform)
        assertTrue("Merged room MUST preserve isPinned=true from member 104 on overwrite restore", surviving.isPinned)
        assertEquals("900", surviving.realRoomId)
        assertTrue(
            "Persisted room_aliases must retain all secondary short aliases",
            io.github.kasuganobot.stream.core.model.parsePersistedRoomAliases(
                surviving.extraData[io.github.kasuganobot.stream.core.model.ROOM_ALIASES_EXTRA_KEY]
            ).containsAll(listOf("101", "102", "103", "104"))
        )

        // 2. Group X points to the surviving room's followKey
        val groupX = library.followGroups.value.single { it.name == "Group X" }
        assertEquals(setOf(surviving.followKey), groupX.roomKeys)
        closeDataStoreScope(seedScope)

        // 3. Reopen fresh UserLibraryRepository from disk and verify ALL aliases survive persistence!
        val reopenScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val reopened = UserLibraryRepository(
                dataStore = PreferenceDataStoreFactory.create(scope = reopenScope) { libFile },
                scope = reopenScope
            )
            reopened.awaitLoaded()

            assertEquals(1, reopened.followedRooms.value.size)
            assertTrue(reopened.followedRooms.value.single().isPinned)
            for (aliasId in listOf("100", "101", "102", "103", "104", "900")) {
                assertTrue(
                    "Reopened repo must recognize merged alias $aliasId",
                    reopened.isFollowed(Platform.BILIBILI, aliasId)
                )
            }

            // Following short-id-only "104" MUST NOT create a duplicate!
            val short104Only = LiveRoom(
                platform = Platform.BILIBILI,
                roomId = "104",
                realRoomId = "104",
                title = "Short 104 Entry",
                streamerName = "Anchor 900"
            )
            assertTrue(reopened.setFollow(short104Only, follow = true))
            assertEquals("Following merged alias 104 must NOT create a duplicate", 1, reopened.followedRooms.value.size)
            val afterSetFollow = reopened.followedRooms.value.single()
            assertTrue("Room must remain pinned after setFollow(104, true)", afterSetFollow.isPinned)
            assertEquals(setOf(afterSetFollow.followKey), reopened.followGroups.value.single { it.name == "Group X" }.roomKeys)
            assertTrue(reopened.isFollowed(Platform.BILIBILI, "103"))
            assertTrue(reopened.isFollowed(Platform.BILIBILI, "104"))

            // Refreshing with a 6th alias "105" mapped to "900" preserves ALL aliases 100..105 + 900!
            reopened.updateRefreshedRooms(
                listOf(
                    LiveRoom(
                        platform = Platform.BILIBILI,
                        roomId = "105",
                        realRoomId = "900",
                        title = "Refreshed via 105",
                        streamerName = "Anchor 900"
                    )
                )
            )
            assertEquals(1, reopened.followedRooms.value.size)
            assertTrue(reopened.followedRooms.value.single().isPinned)
            for (aliasId in listOf("100", "101", "102", "103", "104", "105", "900")) {
                assertTrue(
                    "Refreshed room must retain alias $aliasId",
                    reopened.isFollowed(Platform.BILIBILI, aliasId)
                )
            }

            // 4. End-to-end BackupManager.importBackupJson(merge = false) verification on fresh stores
            val e2ePrefsFile = File(tempFolder.root, "codex_r5_10_e2e_prefs.preferences_pb")
            val e2eLibFile = File(tempFolder.root, "codex_r5_10_e2e_lib.preferences_pb")
            val e2ePrefs = AppPreferencesRepository(
                dataStore = PreferenceDataStoreFactory.create(scope = reopenScope) { e2ePrefsFile },
                scope = reopenScope
            )
            val e2eLib = UserLibraryRepository(
                dataStore = PreferenceDataStoreFactory.create(scope = reopenScope) { e2eLibFile },
                scope = reopenScope
            )
            e2ePrefs.awaitLoaded()
            e2eLib.awaitLoaded()
            val backupManager = BackupManager(e2ePrefs, e2eLib)
            val payloadJson = BackupManager.backupJson.encodeToString(
                PureStreamBackupPayload.serializer(),
                PureStreamBackupPayload(
                    followedRooms = importedFiveShortRooms,
                    followGroups = importedGroups
                )
            )
            assertTrue(backupManager.importBackupJson(payloadJson, merge = false).isSuccess)
            assertEquals(1, e2eLib.followedRooms.value.size)
            assertTrue(e2eLib.followedRooms.value.single().isPinned)
            assertTrue(e2eLib.isFollowed(Platform.BILIBILI, "103"))
            assertTrue(e2eLib.isFollowed(Platform.BILIBILI, "104"))
            assertEquals(
                setOf(e2eLib.followedRooms.value.single().followKey),
                e2eLib.followGroups.value.single { it.name == "Group X" }.roomKeys
            )
        } finally {
            closeDataStoreScope(reopenScope)
        }
    }

    @Test
    fun `UserLibraryRepository deduplicateRooms and restoreLibrarySnapshot collapse 5000 aliased rooms in linear time preserving pin and all aliases`() = runBlocking {
        // Exact Codex Round 6 Finding #10 regression & performance test:
        // 5,000 short rooms (1..5000) all sharing realRoomId = "999999", with room "5000" pinned.
        val count = 5_000
        val rooms = (1..count).map { idx ->
            LiveRoom(
                platform = Platform.BILIBILI,
                roomId = idx.toString(),
                realRoomId = "999999",
                title = if (idx == 1) "" else "Live Room $idx",
                coverUrl = if (idx == 1) "" else "https://example.com/cover_$idx.jpg",
                streamerName = if (idx == 1) "" else "Anchor 999999",
                isPinned = idx == count
            )
        }

        // 1. Direct deduplicateRooms benchmark: strictly O(N * alpha(N)) + single O(|C|) alias serialization
        val dedupStartNs = System.nanoTime()
        val deduped = UserLibraryRepository.deduplicateRooms(rooms, keepPins = true)
        val dedupElapsedMs = (System.nanoTime() - dedupStartNs) / 1_000_000L

        assertTrue(
            "Expected O(N) deduplicateRooms of $count aliased rooms to finish well under 1500 ms, took ${dedupElapsedMs} ms",
            dedupElapsedMs < 1_500L
        )
        assertEquals(1, deduped.size)
        val merged = deduped.single()
        assertEquals("1", merged.roomId)
        assertEquals("999999", merged.realRoomId)
        assertTrue("Merged room MUST preserve isPinned=true from room 5000", merged.isPinned)
        assertEquals("Live Room 2", merged.title)
        assertEquals("https://example.com/cover_2.jpg", merged.coverUrl)
        assertEquals("Anchor 999999", merged.streamerName)
        assertTrue(merged.matchesRoomId(Platform.BILIBILI, "1"))
        assertTrue(merged.matchesRoomId(Platform.BILIBILI, "2500"))
        assertTrue(merged.matchesRoomId(Platform.BILIBILI, "5000"))
        assertTrue(merged.matchesRoomId(Platform.BILIBILI, "999999"))
        val persistedAliases = io.github.kasuganobot.stream.core.model.parsePersistedRoomAliases(
            merged.extraData[io.github.kasuganobot.stream.core.model.ROOM_ALIASES_EXTRA_KEY]
        ).toSet()
        assertEquals(count - 1, persistedAliases.size)
        for (idx in 2..count) {
            assertTrue("Missing alias $idx in persisted room_aliases", idx.toString() in persistedAliases)
        }

        // 2. End-to-end restoreLibrarySnapshot on real DataStore (with group referencing room 5000)
        val libFile = File(tempFolder.root, "codex_r6_10_5000_aliases.preferences_pb")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val library = UserLibraryRepository(
                dataStore = PreferenceDataStoreFactory.create(scope = scope) { libFile },
                scope = scope
            )
            library.awaitLoaded()

            val restoreStartNs = System.nanoTime()
            library.restoreLibrarySnapshot(
                followed = rooms,
                categories = null,
                history = null,
                merge = false,
                groups = listOf(FollowGroup(id = "vip", name = "VIP", roomKeys = setOf("bilibili:5000")))
            )
            val restoreElapsedMs = (System.nanoTime() - restoreStartNs) / 1_000_000L
            assertTrue(
                "Expected restoreLibrarySnapshot of $count aliased rooms to finish well under 3000 ms, took ${restoreElapsedMs} ms",
                restoreElapsedMs < 3_000L
            )
            assertEquals(1, library.followedRooms.value.size)
            val surviving = library.followedRooms.value.single()
            assertTrue(surviving.isPinned)
            assertTrue(surviving.matchesRoomId(Platform.BILIBILI, "1"))
            assertTrue(surviving.matchesRoomId(Platform.BILIBILI, "2500"))
            assertTrue(surviving.matchesRoomId(Platform.BILIBILI, "5000"))
            assertTrue(surviving.matchesRoomId(Platform.BILIBILI, "999999"))
            assertEquals(
                setOf(surviving.followKey),
                library.followGroups.value.single { it.name == "VIP" }.roomKeys
            )

            // 3. Linear-time transitive component merge inside mutateFollowInPrefs (setFollow)
            val chainLibFile = File(tempFolder.root, "codex_r6_10_setfollow_chain.preferences_pb")
            val chainStore = PreferenceDataStoreFactory.create(scope = scope) { chainLibFile }
            val chainCount = 1_500
            // Seed a reverse-ordered chain of 1500 rooms bridged when incoming room touches node 1
            val seededChain = (chainCount downTo 1).map { idx ->
                LiveRoom(
                    platform = Platform.BILIBILI,
                    roomId = "c$idx",
                    realRoomId = if (idx < chainCount) "c${idx + 1}" else "c$idx",
                    title = "Chain $idx",
                    streamerName = "Chain Anchor",
                    isFollowed = true,
                    isPinned = idx == chainCount
                )
            }
            chainStore.edit { prefs ->
                prefs[androidx.datastore.preferences.core.stringPreferencesKey("followed_rooms_json")] =
                    AppPreferencesRepository.json.encodeToString(
                        kotlinx.serialization.builtins.ListSerializer(LiveRoom.serializer()),
                        seededChain
                    )
            }
            val chainLib = UserLibraryRepository(dataStore = chainStore, scope = scope)
            chainLib.awaitLoaded()

            val followStartNs = System.nanoTime()
            val followedResult = chainLib.setFollow(
                LiveRoom(
                    platform = Platform.BILIBILI,
                    roomId = "c1",
                    realRoomId = "c1",
                    title = "Incoming Bridge",
                    streamerName = "Chain Anchor"
                ),
                follow = true
            )
            val followElapsedMs = (System.nanoTime() - followStartNs) / 1_000_000L
            assertTrue(followedResult)
            assertTrue(
                "Expected linear-time setFollow transitive merge of $chainCount chain rooms < 2000 ms, took ${followElapsedMs} ms",
                followElapsedMs < 2_000L
            )
            assertEquals(1, chainLib.followedRooms.value.size)
            val chainSurviving = chainLib.followedRooms.value.single()
            assertTrue(chainSurviving.isPinned)
            assertTrue(chainSurviving.matchesRoomId(Platform.BILIBILI, "c1"))
            assertTrue(chainSurviving.matchesRoomId(Platform.BILIBILI, "c750"))
            assertTrue(chainSurviving.matchesRoomId(Platform.BILIBILI, "c$chainCount"))
        } finally {
            closeDataStoreScope(scope)
        }
    }

    @Test
    fun `FollowGroups restore resolves 5000-room reverse-ordered alias chain in linear time via BFS worklist`() {
        // Exact Codex Round 7 Finding #10 benchmark/repro:
        // Build a 5,000-room reverse-ordered alias chain (previousRooms from 5000 down to 1 where
        // room k links k <-> k+1), import only chain head (1), with a FollowGroup referencing
        // chain tail ("bilibili:5000"): assert FollowGroups.restore resolves "bilibili:5000" ->
        // "bilibili:1" cleanly AND runs well under 500 ms!
        val chainLength = 5_000
        val headRoom = LiveRoom(
            platform = Platform.BILIBILI,
            roomId = "1",
            realRoomId = "1",
            title = "Chain Head",
            streamerName = "Anchor 1"
        )
        val reversePreviousRooms = (chainLength downTo 1).map { k ->
            LiveRoom(
                platform = Platform.BILIBILI,
                roomId = k.toString(),
                realRoomId = if (k < chainLength) (k + 1).toString() else k.toString(),
                title = "Old Room $k",
                streamerName = "Anchor 1"
            )
        }
        val groupReferencingTail = FollowGroup(
            id = "tail-group",
            name = "Chain Tail",
            roomKeys = setOf("bilibili:$chainLength")
        )

        val startNs = System.nanoTime()
        val restored = FollowGroups.restore(
            imported = listOf(groupReferencingTail),
            rooms = listOf(headRoom),
            previousRooms = reversePreviousRooms
        )
        val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L

        assertEquals(1, restored.size)
        assertEquals(setOf("bilibili:1"), restored.single().roomKeys)
        assertTrue(
            "Expected O(N) BFS FollowGroups.restore on $chainLength-room reverse chain < 500 ms, took ${elapsedMs} ms",
            elapsedMs < 500L
        )

        // Also verify reverse chain via existing group + aliasRooms AND cyclic alias graph termination
        val cyclicAliasRooms = listOf(
            LiveRoom(Platform.BILIBILI, roomId = "5000", realRoomId = "5001", title = "Cycle A", streamerName = "Anchor 1"),
            LiveRoom(Platform.BILIBILI, roomId = "5001", realRoomId = "1", title = "Cycle B", streamerName = "Anchor 1")
        )
        val startCycleNs = System.nanoTime()
        val restoredCycle = FollowGroups.restore(
            imported = emptyList(),
            rooms = listOf(headRoom),
            existing = listOf(FollowGroup(id = "cycle-group", name = "Cycle", roomKeys = setOf("bilibili:5001", "bilibili:5000"))),
            previousRooms = reversePreviousRooms,
            aliasRooms = cyclicAliasRooms
        )
        val cycleElapsedMs = (System.nanoTime() - startCycleNs) / 1_000_000L
        assertEquals(setOf("bilibili:1"), restoredCycle.single().roomKeys)
        assertTrue(
            "Expected O(N) BFS with cycle < 500 ms, took ${cycleElapsedMs} ms",
            cycleElapsedMs < 500L
        )

        // Fast-path: when all group members are already resolved in surviving rooms, skip alias traversal cleanly
        val alreadyResolvedStartNs = System.nanoTime()
        val fastPathRestored = FollowGroups.restore(
            imported = listOf(FollowGroup(id = "direct", name = "Direct", roomKeys = setOf("BILIBILI:1"))),
            rooms = listOf(headRoom),
            previousRooms = reversePreviousRooms
        )
        val fastPathElapsedMs = (System.nanoTime() - alreadyResolvedStartNs) / 1_000_000L
        assertEquals(setOf("bilibili:1"), fastPathRestored.single().roomKeys)
        assertTrue(
            "Expected fast-path skip < 100 ms, took ${fastPathElapsedMs} ms",
            fastPathElapsedMs < 100L
        )
    }

    @Test
    fun `FollowGroups restore and UserLibraryRepository restore deterministically migrate group ownership regardless of pin status or list order`() = runBlocking {
        // Exact Codex Round 8 Finding #10 repro:
        // Historical room P has roomId="9000", realRoomId="20000", extraData["short_id"]="10000"
        // and belongs to Group G ("bilibili:9000").
        // Old-format backup (no groups field) overwrites followed rooms with two independent rooms:
        // 10000 (roomId="10000", realRoomId="10000") and 20000 (roomId="20000", realRoomId="20000").
        // Regardless of which room is pinned, LIVE, or ordered first in the backup, canonical
        // realRoomId (20000, role rank 1) MUST deterministically beat short_id (10000, role rank 2)!
        val historicalRoom = LiveRoom(
            platform = Platform.BILIBILI,
            roomId = "9000",
            realRoomId = "20000",
            title = "Historical Room 9000",
            streamerName = "Anchor",
            extraData = mapOf("short_id" to "10000")
        )

        data class RestoreVariant(
            val label: String,
            val rooms: List<LiveRoom>
        )

        val variants = listOf(
            RestoreVariant(
                label = "10000 pinned+LIVE first, 20000 unpinned+OFFLINE second",
                rooms = listOf(
                    LiveRoom(
                        platform = Platform.BILIBILI,
                        roomId = "10000",
                        realRoomId = "10000",
                        title = "Short 10000",
                        streamerName = "Anchor A",
                        status = LiveStatus.LIVE,
                        isPinned = true
                    ),
                    LiveRoom(
                        platform = Platform.BILIBILI,
                        roomId = "20000",
                        realRoomId = "20000",
                        title = "Real 20000",
                        streamerName = "Anchor B",
                        status = LiveStatus.OFFLINE,
                        isPinned = false
                    )
                )
            ),
            RestoreVariant(
                label = "20000 pinned+LIVE first, 10000 unpinned+OFFLINE second",
                rooms = listOf(
                    LiveRoom(
                        platform = Platform.BILIBILI,
                        roomId = "20000",
                        realRoomId = "20000",
                        title = "Real 20000",
                        streamerName = "Anchor B",
                        status = LiveStatus.LIVE,
                        isPinned = true
                    ),
                    LiveRoom(
                        platform = Platform.BILIBILI,
                        roomId = "10000",
                        realRoomId = "10000",
                        title = "Short 10000",
                        streamerName = "Anchor A",
                        status = LiveStatus.OFFLINE,
                        isPinned = false
                    )
                )
            ),
            RestoreVariant(
                label = "unpinned reverse order [10000, 20000]",
                rooms = listOf(
                    LiveRoom(
                        platform = Platform.BILIBILI,
                        roomId = "10000",
                        realRoomId = "10000",
                        title = "Short 10000",
                        streamerName = "Anchor A",
                        status = LiveStatus.OFFLINE,
                        isPinned = false
                    ),
                    LiveRoom(
                        platform = Platform.BILIBILI,
                        roomId = "20000",
                        realRoomId = "20000",
                        title = "Real 20000",
                        streamerName = "Anchor B",
                        status = LiveStatus.OFFLINE,
                        isPinned = false
                    )
                )
            ),
            RestoreVariant(
                label = "unpinned order [20000, 10000]",
                rooms = listOf(
                    LiveRoom(
                        platform = Platform.BILIBILI,
                        roomId = "20000",
                        realRoomId = "20000",
                        title = "Real 20000",
                        streamerName = "Anchor B",
                        status = LiveStatus.OFFLINE,
                        isPinned = false
                    ),
                    LiveRoom(
                        platform = Platform.BILIBILI,
                        roomId = "10000",
                        realRoomId = "10000",
                        title = "Short 10000",
                        streamerName = "Anchor A",
                        status = LiveStatus.OFFLINE,
                        isPinned = false
                    )
                )
            )
        )

        for ((idx, variant) in variants.withIndex()) {
            val lib = createLibraryRepo("codex_r8_10_repro_$idx.preferences_pb")
            lib.awaitLoaded()
            lib.toggleFollow(historicalRoom)
            lib.editFollowGroups(FollowGroupEdit.Save(null, "Group G", setOf(historicalRoom.followKey)))

            // Old-format backup overwrite (merge = false, groups = null)
            lib.restoreLibrarySnapshot(
                followed = variant.rooms,
                categories = null,
                history = null,
                merge = false,
                groups = null
            )

            assertEquals(
                "Variant '${variant.label}' must keep both independent surviving rooms",
                setOf("bilibili:10000", "bilibili:20000"),
                lib.followedRooms.value.map { it.followKey }.toSet()
            )
            val migratedGroup = lib.followGroups.value.single { it.name == "Group G" }
            assertEquals(
                "Variant '${variant.label}' MUST deterministically migrate Group G to canonical realRoomId bilibili:20000",
                setOf("bilibili:20000"),
                migratedGroup.roomKeys
            )
        }

        // Symmetric secondary-alias tie-break: both surviving rooms enter historical room P2 via
        // equal-rank room_aliases (role rank 2) -> canonical lexicographical tie-break MUST stay
        // 100% invariant when pin/status/list order reverses!
        val symmetricHistorical = LiveRoom(
            platform = Platform.BILIBILI,
            roomId = "9000",
            realRoomId = "9000",
            title = "Symmetric Alias Room",
            streamerName = "Anchor",
            extraData = mapOf(
                io.github.kasuganobot.stream.core.model.ROOM_ALIASES_EXTRA_KEY to "20000,10000"
            )
        )
        val symPin10000Lib = createLibraryRepo("codex_r8_10_sym_10000.preferences_pb")
        val symPin20000Lib = createLibraryRepo("codex_r8_10_sym_20000.preferences_pb")
        symPin10000Lib.awaitLoaded()
        symPin20000Lib.awaitLoaded()

        for (lib in listOf(symPin10000Lib, symPin20000Lib)) {
            lib.toggleFollow(symmetricHistorical)
            lib.editFollowGroups(FollowGroupEdit.Save(null, "SymGroup", setOf("bilibili:9000")))
        }

        symPin10000Lib.restoreLibrarySnapshot(
            followed = variants[0].rooms, // 10000 pinned+LIVE first
            categories = null,
            history = null,
            merge = false,
            groups = null
        )
        symPin20000Lib.restoreLibrarySnapshot(
            followed = variants[1].rooms, // 20000 pinned+LIVE first
            categories = null,
            history = null,
            merge = false,
            groups = null
        )

        val winner1 = symPin10000Lib.followGroups.value.single { it.name == "SymGroup" }.roomKeys
        val winner2 = symPin20000Lib.followGroups.value.single { it.name == "SymGroup" }.roomKeys
        assertEquals(
            "Symmetric secondary-alias migration MUST be invariant to pin/live/list ordering",
            setOf("bilibili:10000"),
            winner1
        )
        assertEquals(winner1, winner2)

        // Direct surviving room conflict (same alias present directly on two surviving rooms at
        // different direct tiers, and at equal direct tiers): order-independent!
        val directPrimary = LiveRoom(Platform.BILIBILI, roomId = "5555", realRoomId = "5555", title = "Primary", streamerName = "A")
        val directSecondary = LiveRoom(
            Platform.BILIBILI,
            roomId = "1111",
            realRoomId = "1111",
            title = "Secondary",
            streamerName = "B",
            extraData = mapOf("short_id" to "5555")
        )
        val gDirect = listOf(FollowGroup(id = "d", name = "Direct", roomKeys = setOf("bilibili:5555")))
        assertEquals(
            setOf("bilibili:5555"),
            FollowGroups.restore(gDirect, listOf(directSecondary, directPrimary)).single().roomKeys
        )
        assertEquals(
            setOf("bilibili:5555"),
            FollowGroups.restore(gDirect, listOf(directPrimary, directSecondary)).single().roomKeys
        )
    }
}
