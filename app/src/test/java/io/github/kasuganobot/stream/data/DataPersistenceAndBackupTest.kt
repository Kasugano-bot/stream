package io.github.kasuganobot.stream.data

import android.content.ContextWrapper
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.edit
import io.github.kasuganobot.stream.core.model.AppPreferences
import io.github.kasuganobot.stream.core.model.DanmakuConfig
import io.github.kasuganobot.stream.core.model.DecodeMode
import io.github.kasuganobot.stream.core.model.LiveCategory
import io.github.kasuganobot.stream.core.model.LiveRoom
import io.github.kasuganobot.stream.core.model.LiveStatus
import io.github.kasuganobot.stream.core.model.Platform
import io.github.kasuganobot.stream.core.model.PlatformAuthHealth
import io.github.kasuganobot.stream.core.model.PlatformAuthStatus
import io.github.kasuganobot.stream.core.model.RecordedVideoItem
import io.github.kasuganobot.stream.core.model.ThemeModePreference
import io.github.kasuganobot.stream.core.platform.PlatformAuthAnomaly
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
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
        assertTrue(exportedJson.contains("\"schemaVersion\": 1"))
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

        assertEquals(customPrefs, targetPrefs.preferencesFlow.value)
        assertEquals(2, targetLib.followedRooms.value.size)
        assertEquals("21452505", targetLib.followedRooms.value.first().roomId)
        assertTrue(targetLib.followedRooms.value.first().isPinned)
        assertEquals(listOf(cat1), targetLib.favoriteCategories.value)
        assertEquals(listOf("21452505", "lpl"), targetLib.watchHistory.value.map { it.roomId })
        assertEquals(listOf("英雄联盟"), targetLib.searchHistory.value)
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
}
