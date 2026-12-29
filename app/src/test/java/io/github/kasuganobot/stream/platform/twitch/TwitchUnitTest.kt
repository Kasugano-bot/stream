package io.github.kasuganobot.stream.platform.twitch

import io.github.kasuganobot.stream.core.model.DanmakuEvent
import io.github.kasuganobot.stream.core.model.DanmakuType
import io.github.kasuganobot.stream.core.model.LiveCategory
import io.github.kasuganobot.stream.core.model.LiveRoom
import io.github.kasuganobot.stream.core.model.LiveStatus
import io.github.kasuganobot.stream.core.model.Platform
import io.github.kasuganobot.stream.core.model.StreamFormat
import io.github.kasuganobot.stream.core.platform.LivePlatformRegistry
import io.github.kasuganobot.stream.ui.screens.PagedRoomFeedReducer
import io.github.kasuganobot.stream.ui.screens.PagedRoomFeedState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedReader
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.io.InterruptedIOException
import java.io.OutputStream
import java.net.ConnectException
import java.net.InetAddress
import java.net.NoRouteToHostException
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Base64
import java.util.Collections
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException

class TwitchUnitTest {

    private val json = Json { ignoreUnknownKeys = true }

    // -------------------------------------------------------------------------
    // 1. GQL Parsing, Dual Client-Id Fallback, Popular, Categories, Search, Detail
    // -------------------------------------------------------------------------

    @Test
    fun gqlDualClientIdFallback_recoversFromHttp401AndIntegrityCheckFailed_withFixed32CharDeviceId() = runBlocking {
        val observedClientIds = CopyOnWriteArrayList<String>()
        val observedDeviceIds = CopyOnWriteArrayList<String>()
        var mode = "http_401"

        val client = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                val req = chain.request()
                val cid = req.header("Client-Id").orEmpty()
                val did = req.header("X-Device-Id").orEmpty()
                observedClientIds.add(cid)
                observedDeviceIds.add(did)

                if (cid == TwitchExtractor.CLIENT_ID_WEBTV) {
                    if (mode == "http_401") {
                        return@Interceptor jsonResponse(req, """{"error":"Unauthorized","status":401}""", code = 401)
                    } else {
                        return@Interceptor jsonResponse(
                            req,
                            """{"errors":[{"message":"IntegrityCheckFailed"}],"data":{"user":null}}""",
                            code = 200
                        )
                    }
                }

                assertEquals(TwitchExtractor.CLIENT_ID_ANDROID, cid)
                jsonResponse(
                    req,
                    """
                    {
                      "data": {
                        "user": {
                          "id": "26490481",
                          "login": "Summit1G",
                          "displayName": "summit1g",
                          "description": "Variety streamer",
                          "profileImageURL": "https://static-cdn.jtvnw.net/avatar-300x300.png",
                          "offlineImageURL": "https://static-cdn.jtvnw.net/offline.png",
                          "stream": {
                            "id": "999111",
                            "title": "Live CS2 matches",
                            "type": "live",
                            "viewersCount": 14520,
                            "previewImageURL": "https://static-cdn.jtvnw.net/previews-ttv/live_user_summit1g-640x360.jpg",
                            "game": { "id": "32399", "slug": "counter-strike", "name": "Counter-Strike", "displayName": "Counter-Strike" }
                          }
                        }
                      }
                    }
                    """.trimIndent()
                )
            })
            .build()

        val extractor = TwitchExtractor(httpClient = client)
        assertTrue(
            "Expected fixed 32-char lowercase alphanumeric X-Device-Id, got ${extractor.deviceId}",
            extractor.deviceId.matches(Regex("^[a-z0-9]{32}$"))
        )

        // Case A: HTTP 401 on WebTV Client-Id -> falls back to Android Client-Id
        val roomA = extractor.getRoomDetail("https://www.twitch.tv/Summit1G").getOrThrow()
        assertEquals(Platform.TWITCH, roomA.platform)
        assertEquals("summit1g", roomA.roomId)
        assertEquals("summit1g", roomA.realRoomId)
        assertEquals("26490481", roomA.extraData["channelId"])
        assertEquals(LiveStatus.LIVE, roomA.status)
        assertEquals(14520L, roomA.viewerCount)
        assertEquals(
            listOf(TwitchExtractor.CLIENT_ID_WEBTV, TwitchExtractor.CLIENT_ID_ANDROID),
            observedClientIds.toList()
        )

        // Case B: GraphQL IntegrityCheckFailed on WebTV Client-Id -> falls back to Android Client-Id
        observedClientIds.clear()
        mode = "gql_integrity"
        val roomB = extractor.getRoomDetail("twitch:SUMMIT1G").getOrThrow()
        assertEquals("summit1g", roomB.roomId)
        assertEquals(
            listOf(TwitchExtractor.CLIENT_ID_WEBTV, TwitchExtractor.CLIENT_ID_ANDROID),
            observedClientIds.toList()
        )

        // Every request used the exact same 32-char session deviceId
        assertEquals(4, observedDeviceIds.size)
        assertTrue(observedDeviceIds.all { it == extractor.deviceId })
    }

    @Test
    fun popularCategoriesAndCategoryRooms_supportCursorPaginationCacheAndDeduplication() = runBlocking {
        val popularCalls = AtomicInteger(0)
        val gamesCalls = AtomicInteger(0)
        val catStreamCalls = CopyOnWriteArrayList<String>()

        val client = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                val req = chain.request()
                val body = readBody(req)
                val bodyObj = json.parseToJsonElement(body).jsonObject
                val query = (bodyObj["query"] as? JsonPrimitive)?.content.orEmpty()
                val vars = bodyObj["variables"]!!.jsonObject

                when {
                    query.contains("PopularStreams") -> {
                        popularCalls.incrementAndGet()
                        assertEquals("24", (vars["first"] as JsonPrimitive).content)
                        val after = (vars["after"] as? JsonPrimitive)?.takeUnless { it is JsonNull }?.content
                        if (after == null) {
                            jsonResponse(
                                req,
                                """
                                {
                                  "data": {
                                    "streams": {
                                      "pageInfo": { "hasNextPage": true },
                                      "edges": [
                                        {
                                          "cursor": "cur_p1_a",
                                          "node": {
                                            "id": "1",
                                            "title": "Worlds Watch Party",
                                            "type": "live",
                                            "viewersCount": 42000,
                                            "previewImageURL": "https://static-cdn.jtvnw.net/previews-ttv/live_user_caedrel-640x360.jpg",
                                            "broadcaster": { "id": "1001", "login": "Caedrel", "displayName": "Caedrel", "profileImageURL": "https://static-cdn.jtvnw.net/av1.png" },
                                            "game": { "id": "21779", "slug": "league-of-legends", "name": "League of Legends", "displayName": "英雄联盟" }
                                          }
                                        },
                                        {
                                          "cursor": "cur_p1_tail",
                                          "node": {
                                            "id": "2",
                                            "title": "Overwatch Ranked",
                                            "type": "live",
                                            "viewersCount": 9500,
                                            "previewImageURL": "https://static-cdn.jtvnw.net/previews-ttv/live_user_supertf-{width}x{height}.jpg",
                                            "broadcaster": { "id": "1002", "login": "SuperTF", "displayName": "supertf", "profileImageURL": "https://static-cdn.jtvnw.net/av2.png" },
                                            "game": { "id": "515025", "slug": "overwatch-2", "name": "Overwatch 2", "displayName": "Overwatch 2" }
                                          }
                                        }
                                      ]
                                    }
                                  }
                                }
                                """.trimIndent()
                            )
                        } else {
                            assertEquals("cur_p1_tail", after)
                            // Includes boundary overlap "supertf" to verify boundary deduplication
                            jsonResponse(
                                req,
                                """
                                {
                                  "data": {
                                    "streams": {
                                      "pageInfo": { "hasNextPage": false },
                                      "edges": [
                                        {
                                          "cursor": "cur_p2_dup",
                                          "node": {
                                            "id": "2",
                                            "title": "Overwatch Ranked",
                                            "type": "live",
                                            "viewersCount": 9500,
                                            "previewImageURL": "https://static-cdn.jtvnw.net/previews-ttv/live_user_supertf-640x360.jpg",
                                            "broadcaster": { "id": "1002", "login": "supertf", "displayName": "supertf", "profileImageURL": "https://static-cdn.jtvnw.net/av2.png" },
                                            "game": { "id": "515025", "slug": "overwatch-2", "name": "Overwatch 2", "displayName": "Overwatch 2" }
                                          }
                                        },
                                        {
                                          "cursor": "cur_p2_end",
                                          "node": {
                                            "id": "3",
                                            "title": "ESL Rerun Broadcast",
                                            "type": "rerun",
                                            "viewersCount": 1200,
                                            "previewImageURL": "https://static-cdn.jtvnw.net/previews-ttv/live_user_eslcs-640x360.jpg",
                                            "broadcaster": { "id": "1003", "login": "ESLCS", "displayName": "ESLCS", "profileImageURL": "https://static-cdn.jtvnw.net/av3.png" },
                                            "game": { "id": "32399", "slug": "counter-strike", "name": "Counter-Strike", "displayName": "" }
                                          }
                                        }
                                      ]
                                    }
                                  }
                                }
                                """.trimIndent()
                            )
                        }
                    }

                    query.contains("TopCategories") -> {
                        gamesCalls.incrementAndGet()
                        val after = (vars["after"] as? JsonPrimitive)?.takeUnless { it is JsonNull }?.content
                        if (after == null) {
                            // Omit edge cursor deliberately to verify deterministic fallback cursor eyJzIjozMCwiZCI6ZmFsc2UsInQiOnRydWV9
                            jsonResponse(
                                req,
                                """
                                {
                                  "data": {
                                    "games": {
                                      "pageInfo": { "hasNextPage": true },
                                      "edges": [
                                        {
                                          "cursor": "",
                                          "node": {
                                            "id": "509658",
                                            "slug": "just-chatting",
                                            "name": "Just Chatting",
                                            "displayName": "Just Chatting",
                                            "boxArtURL": "https://static-cdn.jtvnw.net/ttv-boxart/509658-285x380.jpg"
                                          }
                                        }
                                      ]
                                    }
                                  }
                                }
                                """.trimIndent()
                            )
                        } else {
                            assertEquals(TwitchExtractor.DETERMINISTIC_GAMES_CURSOR_30, after)
                            jsonResponse(
                                req,
                                """
                                {
                                  "data": {
                                    "games": {
                                      "pageInfo": { "hasNextPage": false },
                                      "edges": [
                                        {
                                          "cursor": "g_31",
                                          "node": {
                                            "id": "21779",
                                            "slug": "league-of-legends",
                                            "name": "League of Legends",
                                            "displayName": "",
                                            "boxArtURL": "https://static-cdn.jtvnw.net/ttv-boxart/21779-{width}x{height}.jpg"
                                          }
                                        }
                                      ]
                                    }
                                  }
                                }
                                """.trimIndent()
                            )
                        }
                    }

                    query.contains("CategoryStreams") -> {
                        val slug = (vars["slug"] as JsonPrimitive).content
                        val after = (vars["after"] as? JsonPrimitive)?.takeUnless { it is JsonNull }?.content
                        catStreamCalls.add("$slug:${after ?: "NULL"}")
                        jsonResponse(
                            req,
                            """
                            {
                              "data": {
                                "game": {
                                  "id": "21779",
                                  "slug": "$slug",
                                  "displayName": "$slug",
                                  "streams": {
                                    "pageInfo": { "hasNextPage": true },
                                    "edges": [
                                      {
                                        "cursor": "cat_${slug}_${if (after == null) "c1" else "c2"}",
                                        "node": {
                                          "id": "88",
                                          "title": "Category Stream $slug ${after ?: "p1"}",
                                          "type": "live",
                                          "viewersCount": 3300,
                                          "previewImageURL": "https://static-cdn.jtvnw.net/previews-ttv/live_user_${slug}_1-640x360.jpg",
                                          "broadcaster": { "id": "5501", "login": "p_${slug.replace('-', '_').take(12)}_${if (after == null) "1" else "2"}", "displayName": "Player", "profileImageURL": "" },
                                          "game": { "id": "21779", "slug": "$slug", "name": "$slug", "displayName": "$slug" }
                                        }
                                      }
                                    ]
                                  }
                                }
                              }
                            }
                            """.trimIndent()
                        )
                    }

                    else -> error("Unexpected query: $query")
                }
            })
            .build()

        val extractor = TwitchExtractor(httpClient = client)

        // 1) Popular rooms page 1 & page 2 + end-of-feed page 3
        val p1 = extractor.getPopularRooms(1).getOrThrow()
        assertEquals(2, p1.size)
        assertEquals("caedrel", p1[0].roomId)
        assertEquals("caedrel", p1[0].realRoomId)
        assertEquals("1001", p1[0].extraData["channelId"])
        assertEquals("英雄联盟", p1[0].areaName)
        assertEquals("https://static-cdn.jtvnw.net/previews-ttv/live_user_supertf-640x360.jpg", p1[1].coverUrl)

        val p2 = extractor.getPopularRooms(2).getOrThrow()
        assertEquals("Boundary duplicate supertf should be filtered out on page 2", 1, p2.size)
        assertEquals("eslcs", p2[0].roomId)
        assertEquals(LiveStatus.REPLAY, p2[0].status)
        assertEquals("Counter-Strike", p2[0].areaName)

        // Page 3 knows hasNextPage == false without issuing an extra network call
        val callsBeforeP3 = popularCalls.get()
        val p3 = extractor.getPopularRooms(3).getOrThrow()
        assertTrue(p3.isEmpty())
        assertEquals(callsBeforeP3, popularCalls.get())

        // 2) Categories Top 60 + 10-minute memory cache + clearMemoryCaches()
        val catGroups = extractor.getCategories().getOrThrow()
        assertEquals(1, catGroups.size)
        assertEquals("twitch_top", catGroups[0].id)
        assertEquals("热门品类", catGroups[0].name)
        assertEquals(2, catGroups[0].children.size)
        assertEquals("just-chatting", catGroups[0].children[0].id)
        assertEquals("league-of-legends", catGroups[0].children[1].id)
        assertEquals("League of Legends", catGroups[0].children[1].name)
        assertEquals("https://static-cdn.jtvnw.net/ttv-boxart/21779-285x380.jpg", catGroups[0].children[1].iconUrl)
        assertEquals(2, gamesCalls.get())

        // Second call hits 10-minute cache (zero additional GQL calls)
        assertEquals(1, extractor.getCategories().getOrThrow().size)
        assertEquals(2, gamesCalls.get())

        // 3) Per-slug isolated category cursor pagination
        val lolCat = catGroups[0].children[1]
        val jcCat = catGroups[0].children[0]
        assertEquals(1, extractor.getCategoryRooms(lolCat, 1).getOrThrow().size)
        assertEquals(1, extractor.getCategoryRooms(jcCat, 1).getOrThrow().size)
        assertEquals(1, extractor.getCategoryRooms(lolCat, 2).getOrThrow().size)
        assertEquals(1, extractor.getCategoryRooms(jcCat, 2).getOrThrow().size)
        assertEquals(
            listOf(
                "league-of-legends:NULL",
                "just-chatting:NULL",
                "league-of-legends:cat_league-of-legends_c1",
                "just-chatting:cat_just-chatting_c1"
            ),
            catStreamCalls.toList()
        )

        // clearMemoryCaches() resets category cache & cursor caches
        extractor.clearMemoryCaches()
        assertEquals(1, extractor.getCategories().getOrThrow().size)
        assertEquals(4, gamesCalls.get())
    }

    @Test
    fun searchRooms_usesStatelessBase64OffsetCursor_andSortsExactLoginFirstThenLiveBeforeOffline() = runBlocking {
        val observedCursors = CopyOnWriteArrayList<String>()

        val client = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                val req = chain.request()
                val vars = json.parseToJsonElement(readBody(req)).jsonObject["variables"]!!.jsonObject
                assertEquals("20", (vars["limit"] as JsonPrimitive).content)
                val cursorElem = vars["cursor"]
                val cursorStr = if (cursorElem == null || cursorElem is JsonNull) "NULL" else (cursorElem as JsonPrimitive).content
                observedCursors.add(cursorStr)

                jsonResponse(
                    req,
                    """
                    {
                      "data": {
                        "searchFor": {
                          "channels": {
                            "cursor": "MjA=",
                            "edges": [
                              {
                                "item": {
                                  "id": "10",
                                  "login": "shroud_fan_offline",
                                  "displayName": "Shroud Fan Offline",
                                  "description": "Offline fan channel",
                                  "profileImageURL": "https://static-cdn.jtvnw.net/p1.png",
                                  "broadcastSettings": { "title": "Last Title", "game": { "name": "VALORANT", "displayName": "VALORANT" } },
                                  "stream": null
                                }
                              },
                              {
                                "item": {
                                  "id": "20",
                                  "login": "other_live_pro",
                                  "displayName": "OtherLivePro",
                                  "description": "",
                                  "profileImageURL": "https://static-cdn.jtvnw.net/p2.png",
                                  "broadcastSettings": null,
                                  "stream": {
                                    "id": "s20",
                                    "title": "英雄联盟排位赛",
                                    "type": "live",
                                    "viewersCount": 50000,
                                    "previewImageURL": "https://static-cdn.jtvnw.net/live2.jpg",
                                    "game": { "name": "League of Legends", "displayName": "League of Legends" }
                                  }
                                }
                              },
                              {
                                "item": {
                                  "id": "30",
                                  "login": "Shroud",
                                  "displayName": "shroud",
                                  "description": "Official shroud",
                                  "profileImageURL": "https://static-cdn.jtvnw.net/p3.png",
                                  "broadcastSettings": { "title": "Offline chill", "game": { "name": "Deadlock", "displayName": "Deadlock" } },
                                  "stream": null
                                }
                              }
                            ]
                          }
                        }
                      }
                    }
                    """.trimIndent()
                )
            })
            .build()

        val extractor = TwitchExtractor(httpClient = client)
        val page1 = extractor.searchRooms("shroud", page = 1).getOrThrow()
        val page2 = extractor.searchRooms("英雄联盟", page = 2).getOrThrow()
        val page3 = extractor.searchRooms("英雄联盟", page = 3).getOrThrow()
        assertEquals(3, page3.size)

        // Page 1 -> null; Page 2 -> Base64("20") == "MjA="; Page 3 -> Base64("40") == "NDA="
        assertEquals(listOf("NULL", "MjA=", "NDA="), observedCursors.toList())

        // Sorting on page1 (query = "shroud"):
        // 1st: exact login match "shroud" (pinned to top even when OFFLINE!)
        // 2nd: LIVE room "other_live_pro"
        // 3rd: OFFLINE non-exact room "shroud_fan_offline"
        assertEquals(listOf("shroud", "other_live_pro", "shroud_fan_offline"), page1.map { it.roomId })
        assertEquals(LiveStatus.OFFLINE, page1[0].status)
        assertEquals(LiveStatus.LIVE, page1[1].status)
        assertEquals(LiveStatus.OFFLINE, page1[2].status)

        // Sorting on page2 (query = "英雄联盟", no exact login match): LIVE ahead of OFFLINE
        assertEquals(LiveStatus.LIVE, page2[0].status)
        assertEquals("other_live_pro", page2[0].roomId)
    }

    @Test
    fun roomDetail_handlesOfflineFallbackRerunMissingUserAndUrlNormalization() = runBlocking {
        val client = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                val req = chain.request()
                val login = (json.parseToJsonElement(readBody(req)).jsonObject["variables"]!!
                    .jsonObject["login"] as JsonPrimitive).content

                when (login) {
                    "offline_chan" -> jsonResponse(
                        req,
                        """
                        {
                          "data": {
                            "user": {
                              "id": "777",
                              "login": "offline_chan",
                              "displayName": "OfflineStreamer",
                              "description": "See you tomorrow",
                              "profileImageURL": "https://static-cdn.jtvnw.net/avatar.png",
                              "offlineImageURL": "https://static-cdn.jtvnw.net/offline-banner.png",
                              "broadcastSettings": { "title": "", "game": null },
                              "lastBroadcast": { "id": "lb1", "title": "Last Night Elden Ring", "game": { "name": "Elden Ring", "displayName": "Elden Ring" } },
                              "stream": null
                            }
                          }
                        }
                        """.trimIndent()
                    )
                    "rerun_chan" -> jsonResponse(
                        req,
                        """
                        {
                          "data": {
                            "user": {
                              "id": "778",
                              "login": "rerun_chan",
                              "displayName": "RerunChannel",
                              "description": "",
                              "profileImageURL": "https://static-cdn.jtvnw.net/avatar2.png",
                              "offlineImageURL": "",
                              "stream": {
                                "id": "s_rerun",
                                "title": "24/7 Classic VOD Rerun",
                                "type": "rerun",
                                "viewersCount": 420,
                                "previewImageURL": "https://static-cdn.jtvnw.net/rerun-640x360.jpg",
                                "game": { "name": "Retro", "displayName": "Retro" }
                              }
                            }
                          }
                        }
                        """.trimIndent()
                    )
                    else -> jsonResponse(req, """{"data":{"user":null}}""")
                }
            })
            .build()

        val extractor = TwitchExtractor(httpClient = client)

        val offline = extractor.getRoomDetail("https://player.twitch.tv/?channel=OFFLINE_CHAN&parent=twitch.tv").getOrThrow()
        assertEquals("offline_chan", offline.roomId)
        assertEquals(LiveStatus.OFFLINE, offline.status)
        assertEquals("Last Night Elden Ring", offline.title)
        assertEquals("https://static-cdn.jtvnw.net/offline-banner.png", offline.coverUrl)
        assertEquals("Elden Ring", offline.areaName)

        val rerun = extractor.getRoomDetail("https://m.twitch.tv/popout/ReRuN_ChAn/chat").getOrThrow()
        assertEquals("rerun_chan", rerun.roomId)
        assertEquals(LiveStatus.REPLAY, rerun.status)

        val missing = extractor.getRoomDetail("ghost_nonexistent_user")
        assertTrue("Expected failure when user == null", missing.isFailure)

        val invalid = extractor.getRoomDetail("invalid channel name!!!")
        assertTrue("Expected failure on invalid channel syntax", invalid.isFailure)
    }

    @Test
    fun refreshRoomsStatusBatch_queriesMultipleChannelsInSingleAliasedGqlPost() = runBlocking {
        val postCount = AtomicInteger(0)
        var capturedPayload = ""
        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val req = chain.request()
                postCount.incrementAndGet()
                val buf = okio.Buffer()
                req.body?.writeTo(buf)
                capturedPayload = buf.readUtf8()
                jsonResponse(
                    req,
                    """
                    {
                      "data": {
                        "u0": {
                          "id": "101",
                          "login": "shroud",
                          "displayName": "shroud",
                          "description": "FPS",
                          "profileImageURL": "https://static-cdn.jtvnw.net/shroud.png",
                          "offlineImageURL": "",
                          "stream": {
                            "id": "s1",
                            "title": "Live Ranked",
                            "type": "live",
                            "viewersCount": 24500,
                            "previewImageURL": "https://static-cdn.jtvnw.net/shroud-640x360.jpg",
                            "game": { "name": "VALORANT", "displayName": "VALORANT" }
                          }
                        },
                        "u1": {
                          "id": "102",
                          "login": "caedrel",
                          "displayName": "Caedrel",
                          "description": "LoL",
                          "profileImageURL": "https://static-cdn.jtvnw.net/caedrel.png",
                          "offlineImageURL": "https://static-cdn.jtvnw.net/caedrel_off.png",
                          "broadcastSettings": { "title": "LCK Costream", "game": { "name": "League of Legends", "displayName": "League of Legends" } },
                          "stream": null
                        },
                        "u2": null
                      }
                    }
                    """.trimIndent()
                )
            }
            .build()

        val extractor = TwitchExtractor(httpClient = client)

        // Single room returns null to use standard getRoomDetail directly
        val singleRes = extractor.refreshRoomsStatusBatch(
            listOf(LiveRoom(platform = Platform.TWITCH, roomId = "shroud", title = "Old", streamerName = "shroud"))
        )
        assertNull(singleRes)
        assertEquals(0, postCount.get())

        val batch = extractor.refreshRoomsStatusBatch(
            listOf(
                LiveRoom(platform = Platform.TWITCH, roomId = "SHROUD", title = "Old", streamerName = "shroud"),
                LiveRoom(platform = Platform.TWITCH, roomId = "caedrel", title = "Old", streamerName = "Caedrel"),
                LiveRoom(platform = Platform.TWITCH, roomId = "missing_chan", title = "Old", streamerName = "Missing")
            )
        )
        assertEquals("3 channels must be queried in exactly 1 GQL POST", 1, postCount.get())
        assertTrue(capturedPayload.contains("BatchRoomDetail"))
        assertTrue(capturedPayload.contains("u0: user(login: \$l0)"))
        assertTrue(capturedPayload.contains("u1: user(login: \$l1)"))
        assertEquals(2, batch?.size)

        val r0 = batch!!.getValue("SHROUD")
        assertEquals(LiveStatus.LIVE, r0.status)
        assertEquals(24500L, r0.viewerCount)
        assertEquals("Live Ranked", r0.title)

        val r1 = batch.getValue("caedrel")
        assertEquals(LiveStatus.OFFLINE, r1.status)
        assertEquals("LCK Costream", r1.title)

        assertFalse(batch.containsKey("missing_chan"))
    }

    // -------------------------------------------------------------------------
    // 2. TwitchHlsMasterParser & resolvePlayableStream 4K/2K/HEVC/AV1/Portrait/Audio
    // -------------------------------------------------------------------------

    @Test
    fun hlsMasterParser_sortsUncapped4k2k1080pMultiCodecPortraitAndAudioOnly_andNeverAutoSelectsAudio() {
        // Deliberately shuffled Master M3U8 covering 4K AV1, 2K HEVC, 1080p120, 1080p60 HEVC/AVC/AV1/transcode,
        // 900p60, 720p60, 480p, 360p, 160p, Dual-Format Portrait, and audio_only.
        val masterM3u8 = """
            #EXTM3U
            #EXT-X-MEDIA:TYPE=VIDEO,GROUP-ID="chunked",NAME="1080p60 (source)",AUTOSELECT=YES,DEFAULT=YES
            #EXT-X-MEDIA:TYPE=VIDEO,GROUP-ID="audio_only",NAME="Audio Only",AUTOSELECT=NO,DEFAULT=NO
            #EXT-X-STREAM-INF:BANDWIDTH=211109,CODECS="mp4a.40.2",STABLE-VARIANT-ID="audio_only",IVS-NAME="audio_only",IVS-GROUPS="landscape,portrait",IVS-VARIANT-SOURCE="source"
            https://edge.ttvnw.net/v1/playlist/audio_only.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=6200000,RESOLUTION=1080x1920,CODECS="avc1.64002A,mp4a.40.2",FRAME-RATE=60.000,STABLE-VARIANT-ID="1080p60-portrait",IVS-NAME="1080p60-portrait",IVS-GROUPS="portrait",IVS-VARIANT-SOURCE="source"
            https://edge.ttvnw.net/v1/playlist/portrait_1080p60_h264.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=5800000,RESOLUTION=1080x1920,CODECS="hev1.1.6.L123.B0,mp4a.40.2",FRAME-RATE=60.000,STABLE-VARIANT-ID="1080p60-portrait",IVS-NAME="1080p60-portrait",IVS-GROUPS="portrait",IVS-VARIANT-SOURCE="source"
            https://edge.ttvnw.net/v1/playlist/portrait_1080p60_hevc.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=216299,RESOLUTION=284x160,CODECS="avc1.4D400C,mp4a.40.2",FRAME-RATE=30.000,STABLE-VARIANT-ID="160p30",IVS-NAME="160p30",IVS-GROUPS="landscape",IVS-VARIANT-SOURCE="source"
            https://edge.ttvnw.net/v1/playlist/160p30.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=627900,RESOLUTION=640x360,CODECS="avc1.4D401E,mp4a.40.2",FRAME-RATE=30.000,STABLE-VARIANT-ID="360p30",IVS-NAME="360p30",IVS-GROUPS="landscape",IVS-VARIANT-SOURCE="source"
            https://edge.ttvnw.net/v1/playlist/360p30.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=1327200,RESOLUTION=852x480,CODECS="avc1.4D401F,mp4a.40.2",FRAME-RATE=30.000,STABLE-VARIANT-ID="480p30",IVS-NAME="480p30",IVS-GROUPS="landscape",IVS-VARIANT-SOURCE="source"
            https://edge.ttvnw.net/v1/playlist/480p30.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=3322199,RESOLUTION=1280x720,CODECS="avc1.4D4020,mp4a.40.2",FRAME-RATE=60.000,STABLE-VARIANT-ID="720p60",IVS-NAME="720p60",IVS-GROUPS="landscape",IVS-VARIANT-SOURCE="source"
            https://edge.ttvnw.net/v1/playlist/720p60.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=4800000,RESOLUTION=1600x900,CODECS="avc1.64002A,mp4a.40.2",FRAME-RATE=60.000,STABLE-VARIANT-ID="900p60",IVS-NAME="900p60",IVS-GROUPS="landscape",IVS-VARIANT-SOURCE="transcode"
            https://edge.ttvnw.net/v1/playlist/900p60.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=6100000,RESOLUTION=1920x1080,CODECS="avc1.64002A,mp4a.40.2",FRAME-RATE=60.000,STABLE-VARIANT-ID="1080p60",IVS-NAME="1080p60",IVS-GROUPS="landscape",IVS-VARIANT-SOURCE="transcode"
            https://edge.ttvnw.net/v1/playlist/1080p60_transcode.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=6500000,RESOLUTION=1920x1080,CODECS="av01.0.08M.08,mp4a.40.2",FRAME-RATE=60.000,STABLE-VARIANT-ID="1080p60",IVS-NAME="1080p60",IVS-GROUPS="landscape",IVS-VARIANT-SOURCE="source"
            https://edge.ttvnw.net/v1/playlist/1080p60_av1.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=8400000,RESOLUTION=1920x1080,CODECS="avc1.64002A,mp4a.40.2",FRAME-RATE=60.000,STABLE-VARIANT-ID="1080p60",IVS-NAME="1080p60",IVS-GROUPS="landscape",IVS-VARIANT-SOURCE="source",VIDEO="chunked"
            https://edge.ttvnw.net/v1/playlist/1080p60_h264_source.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=7600000,RESOLUTION=1920x1080,CODECS="hev1.1.6.L123.B0,mp4a.40.2",FRAME-RATE=59.940,STABLE-VARIANT-ID="1080p60",IVS-NAME="1080p60",IVS-GROUPS="landscape",IVS-VARIANT-SOURCE="source"
            https://edge.ttvnw.net/v1/playlist/1080p60_hevc_source.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=10500000,RESOLUTION=1920x1080,CODECS="hev1.1.6.L150.B0,mp4a.40.2",FRAME-RATE=120.000,STABLE-VARIANT-ID="1080p120",IVS-NAME="1080p120",IVS-GROUPS="landscape",IVS-VARIANT-SOURCE="source"
            https://edge.ttvnw.net/v1/playlist/1080p120_hevc.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=11200000,RESOLUTION=2560x1440,CODECS="hvc1.1.6.L150.90,mp4a.40.2",FRAME-RATE=60.000,STABLE-VARIANT-ID="1440p60",IVS-NAME="1440p60",IVS-GROUPS="landscape",IVS-VARIANT-SOURCE="source"
            https://edge.ttvnw.net/v1/playlist/1440p60_hevc.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=15500000,AVERAGE-BANDWIDTH=14800000,RESOLUTION=3840x2160,CODECS="av01.0.13M.08,mp4a.40.2",FRAME-RATE=60.000,STABLE-VARIANT-ID="2160p60",IVS-NAME="2160p60",IVS-GROUPS="landscape",IVS-VARIANT-SOURCE="source"
            https://edge.ttvnw.net/v1/playlist/2160p60_av1.m3u8
        """.trimIndent()

        val parsed = TwitchHlsMasterParser.parse(masterM3u8)
        assertEquals(15, parsed.variants.size)

        // All quality IDs and display names must be unique
        assertEquals(15, parsed.qualities.map { it.id }.toSet().size)
        assertEquals(15, parsed.qualities.map { it.name }.toSet().size)

        val orderedUrls = parsed.variants.map { it.url.substringAfterLast('/') }
        assertEquals(
            listOf(
                "2160p60_av1.m3u8",          // 1. 4K60 AV1 (highest pixel area beats 2K HEVC!)
                "1440p60_hevc.m3u8",         // 2. 2K60 HEVC
                "1080p120_hevc.m3u8",        // 3. 1080p120 > 1080p60
                "1080p60_hevc_source.m3u8",  // 4. 1080p60 source HEVC >= AVC (even though AVC has higher bitrate!)
                "1080p60_h264_source.m3u8",  // 5. 1080p60 source AVC >= AV1
                "1080p60_av1.m3u8",          // 6. 1080p60 source AV1 > transcode
                "1080p60_transcode.m3u8",    // 7. 1080p60 transcode AVC
                "900p60.m3u8",               // 8. 900p60
                "720p60.m3u8",               // 9. 720p60
                "480p30.m3u8",               // 10. 480p
                "360p30.m3u8",               // 11. 360p
                "160p30.m3u8",               // 12. 160p
                "portrait_1080p60_hevc.m3u8",// 13. Dual-format portrait HEVC (strictly after all landscape!)
                "portrait_1080p60_h264.m3u8",// 14. Dual-format portrait AVC
                "audio_only.m3u8"            // 15. Audio only strictly last!
            ),
            orderedUrls
        )

        // Verify expected Chinese labels
        assertEquals("原画 4K60 (AV1)", parsed.qualities[0].name)
        assertEquals("原画 2K60 (HEVC)", parsed.qualities[1].name)
        assertEquals("原画 1080p120 (HEVC)", parsed.qualities[2].name)
        assertEquals("原画 1080p60 (HEVC)", parsed.qualities[3].name)
        assertEquals("原画 1080p60", parsed.qualities[4].name)
        assertEquals("原画 1080p60 (AV1)", parsed.qualities[5].name)
        assertEquals("1080p60", parsed.qualities[6].name)
        assertEquals("720p60", parsed.qualities[8].name)
        assertEquals("480p", parsed.qualities[9].name)
        assertEquals("360p", parsed.qualities[10].name)
        assertEquals("160p", parsed.qualities[11].name)
        assertEquals("竖屏 1080p60 (HEVC)", parsed.qualities[12].name)
        assertEquals("竖屏 1080p60", parsed.qualities[13].name)
        assertEquals("仅音频", parsed.qualities[14].name)
        assertEquals("audio_only", parsed.qualities[14].id)

        // Default selection (null or unknown ID) picks 4K60 AV1, NEVER audio_only
        assertEquals("2160p60_av1.m3u8", parsed.selectVariant(null)!!.url.substringAfterLast('/'))
        assertEquals("2160p60_av1.m3u8", parsed.selectVariant("nonexistent_id")!!.url.substringAfterLast('/'))

        // Base ID "1080p60" selects exact AVC "1080p60", while "1080p60_hevc" selects HEVC
        assertEquals("1080p60_hevc_source.m3u8", parsed.selectVariant("1080p60_hevc")!!.url.substringAfterLast('/'))
        assertEquals("1080p60_h264_source.m3u8", parsed.selectVariant("1080p60")!!.url.substringAfterLast('/'))

        // Only explicit "audio_only" selects audio stream
        assertEquals("audio_only.m3u8", parsed.selectVariant("audio_only")!!.url.substringAfterLast('/'))
    }

    @Test
    fun resolvePlayableStream_cascadesPopoutToEmbedToPersistedQuery_checksTokenRestrictions_andBuildsUsherV2Stream() = runBlocking {
        val tokenAttempts = CopyOnWriteArrayList<String>()
        var capturedUsherUrl = ""

        val sampleM3u8 = """
            #EXTM3U
            #EXT-X-STREAM-INF:BANDWIDTH=8200000,RESOLUTION=1920x1080,CODECS="hev1.1.6.L123.B0,mp4a.40.2",FRAME-RATE=60.000,STABLE-VARIANT-ID="1080p60",IVS-GROUPS="landscape",IVS-VARIANT-SOURCE="source"
            https://aps13.playlist.ttvnw.net/v1/playlist/child_1080p60_hevc.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=3300000,RESOLUTION=1280x720,CODECS="avc1.4D4020,mp4a.40.2",FRAME-RATE=60.000,STABLE-VARIANT-ID="720p60",IVS-GROUPS="landscape",IVS-VARIANT-SOURCE="source"
            https://aps13.playlist.ttvnw.net/v1/playlist/child_720p60.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=211000,CODECS="mp4a.40.2",STABLE-VARIANT-ID="audio_only",IVS-GROUPS="landscape,portrait",IVS-VARIANT-SOURCE="source"
            https://aps13.playlist.ttvnw.net/v1/playlist/child_audio.m3u8
        """.trimIndent()

        var scenario = "persisted_fallback"

        val client = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                val req = chain.request()
                if (req.url.host == "usher.ttvnw.net") {
                    capturedUsherUrl = req.url.toString()
                    return@Interceptor Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body(sampleM3u8.toResponseBody("application/vnd.apple.mpegurl".toMediaType()))
                        .build()
                }

                val bodyObj = json.parseToJsonElement(readBody(req)).jsonObject
                val opName = (bodyObj["operationName"] as? JsonPrimitive)?.content.orEmpty()
                val vars = bodyObj["variables"]!!.jsonObject
                val playerType = (vars["playerType"] as? JsonPrimitive)?.content.orEmpty()
                val platform = (vars["platform"] as? JsonPrimitive)?.content.orEmpty()

                if (opName == "PlaybackAccessToken") {
                    val sha = bodyObj["extensions"]!!.jsonObject["persistedQuery"]!!
                        .jsonObject["sha256Hash"]!!.let { (it as JsonPrimitive).content }
                    tokenAttempts.add("PQ:$sha:$playerType:$platform")
                } else {
                    tokenAttempts.add("RAW:$playerType:$platform")
                }

                when (scenario) {
                    "persisted_fallback" -> {
                        if (opName != "PlaybackAccessToken") {
                            jsonResponse(req, """{"data":{"streamPlaybackAccessToken":null}}""")
                        } else {
                            val tokVal = """{"channel":"jbottg","expires":1999999999,"authorization":{"forbidden":false,"reason":""},"geoblock_reason":"","private":{"allowed_to_view":true}}"""
                            val escapedVal = tokVal.replace("\"", "\\\"")
                            jsonResponse(
                                req,
                                """{"data":{"streamPlaybackAccessToken":{"value":"$escapedVal","signature":"abcdef123456"}}}"""
                            )
                        }
                    }
                    "geoblocked" -> {
                        val tokVal = """{"channel":"locked","authorization":{"forbidden":true,"reason":"Geo-Blocked"},"geoblock_reason":"COUNTRY_RESTRICTED","private":{"allowed_to_view":true}}"""
                        val escapedVal = tokVal.replace("\"", "\\\"")
                        jsonResponse(
                            req,
                            """{"data":{"streamPlaybackAccessToken":{"value":"$escapedVal","signature":"sig1"}}}"""
                        )
                    }
                    "sub_only" -> {
                        val tokVal = """{"channel":"subchan","authorization":{"forbidden":false,"reason":""},"geoblock_reason":"","private":{"allowed_to_view":false}}"""
                        val escapedVal = tokVal.replace("\"", "\\\"")
                        jsonResponse(
                            req,
                            """{"data":{"streamPlaybackAccessToken":{"value":"$escapedVal","signature":"sig2"}}}"""
                        )
                    }
                    else -> error("Unknown scenario $scenario")
                }
            })
            .build()

        val extractor = TwitchExtractor(httpClient = client)

        // 1) Verify popout -> embed -> PersistedQuery fallback + Usher v2 query params + stream contract
        val stream = extractor.resolvePlayableStream("jbottg").getOrThrow()
        assertEquals(
            listOf(
                "RAW:popout:web",
                "RAW:embed:site",
                "PQ:${TwitchExtractor.PERSISTED_QUERY_PLAYBACK_TOKEN_SHA256}:embed:site"
            ),
            tokenAttempts.toList()
        )
        assertTrue(capturedUsherUrl.contains("/api/v2/channel/hls/jbottg.m3u8?"))
        assertTrue(
            "Usher must receive supported_codecs=av1,h265,h264 (never FourCC)",
            capturedUsherUrl.contains("supported_codecs=av1,h265,h264")
        )
        assertTrue(capturedUsherUrl.contains("multigroup_video=true"))
        assertTrue(capturedUsherUrl.contains("allow_source=true"))
        assertTrue(capturedUsherUrl.contains("allow_audio_only=true"))
        assertTrue(capturedUsherUrl.contains("playlist_include_framerate=true"))
        assertTrue(capturedUsherUrl.contains("fast_bread=true"))

        assertEquals(StreamFormat.HLS, stream.format)
        assertNull("expiresAtEpochSec MUST be null to prevent 20-min rebuffer interrupts", stream.expiresAtEpochSec)
        assertEquals("https://aps13.playlist.ttvnw.net/v1/playlist/child_1080p60_hevc.m3u8", stream.url)
        assertEquals("1080p60_hevc", stream.currentQuality.id)
        assertEquals("https://player.twitch.tv/", stream.headers["Referer"])
        assertEquals("https://player.twitch.tv", stream.headers["Origin"])
        assertTrue(!stream.headers["User-Agent"].isNullOrBlank())

        // Switch quality to 720p60 and audio_only
        val stream720 = extractor.resolvePlayableStream("jbottg", preferredQualityId = "720p60").getOrThrow()
        assertEquals("https://aps13.playlist.ttvnw.net/v1/playlist/child_720p60.m3u8", stream720.url)

        val streamAudio = extractor.resolvePlayableStream("jbottg", preferredQualityId = "audio_only").getOrThrow()
        assertEquals("https://aps13.playlist.ttvnw.net/v1/playlist/child_audio.m3u8", streamAudio.url)

        // 2) Geoblocked token returns clear Chinese error
        scenario = "geoblocked"
        val geoRes = extractor.resolvePlayableStream("locked")
        assertTrue(geoRes.isFailure)
        assertTrue(
            "Expected Chinese geoblock hint, got ${geoRes.exceptionOrNull()?.message}",
            geoRes.exceptionOrNull()?.message.orEmpty().contains("地区限制")
        )

        // 3) Subscriber-only (private.allowed_to_view == false) returns clear Chinese error
        scenario = "sub_only"
        val subRes = extractor.resolvePlayableStream("subchan")
        assertTrue(subRes.isFailure)
        assertTrue(
            "Expected Chinese subscriber hint, got ${subRes.exceptionOrNull()?.message}",
            subRes.exceptionOrNull()?.message.orEmpty().contains("订阅")
        )
    }

    @Test
    fun resolvePlayableStream_propagatesExternalDemuxedAudioFlagFromMasterPlaylist() = runBlocking {
        val externalAudioMasterM3u8 = """
            #EXTM3U
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="aud",NAME="English",DEFAULT=YES,AUTOSELECT=YES,URI="audio.m3u8"
            #EXT-X-STREAM-INF:BANDWIDTH=8200000,RESOLUTION=1920x1080,CODECS="avc1.64002A",FRAME-RATE=60.000,AUDIO="aud",STABLE-VARIANT-ID="1080p60",IVS-GROUPS="landscape",IVS-VARIANT-SOURCE="source"
            video_1080p60.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=160000,CODECS="mp4a.40.2",STABLE-VARIANT-ID="audio_only",IVS-GROUPS="landscape,portrait",IVS-VARIANT-SOURCE="source"
            audio_only.m3u8
        """.trimIndent()

        val muxedMasterM3u8 = """
            #EXTM3U
            #EXT-X-STREAM-INF:BANDWIDTH=8200000,RESOLUTION=1920x1080,CODECS="avc1.64002A,mp4a.40.2",FRAME-RATE=60.000,STABLE-VARIANT-ID="1080p60",IVS-GROUPS="landscape",IVS-VARIANT-SOURCE="source"
            muxed_1080p60.m3u8
        """.trimIndent()

        val mixedMuxedAndExternalGroupM3u8 = """
            #EXTM3U
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="aud",NAME="Default Muxed",DEFAULT=YES,AUTOSELECT=YES
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="aud",NAME="Commentary External",DEFAULT=NO,AUTOSELECT=NO,URI="commentary_audio.m3u8"
            #EXT-X-STREAM-INF:BANDWIDTH=8200000,RESOLUTION=1920x1080,CODECS="avc1.64002A,mp4a.40.2",FRAME-RATE=60.000,AUDIO="aud",STABLE-VARIANT-ID="1080p60",IVS-GROUPS="landscape",IVS-VARIANT-SOURCE="source"
            mixed_1080p60.m3u8
        """.trimIndent()

        var activeM3u8 = externalAudioMasterM3u8
        val client = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                val req = chain.request()
                if (req.url.host == "usher.ttvnw.net") {
                    return@Interceptor Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body(activeM3u8.toResponseBody("application/vnd.apple.mpegurl".toMediaType()))
                        .build()
                }
                val tokVal = """{"channel":"demuxtest","authorization":{"forbidden":false,"reason":""},"geoblock_reason":"","private":{"allowed_to_view":true}}"""
                val escapedVal = tokVal.replace("\"", "\\\"")
                jsonResponse(
                    req,
                    """{"data":{"streamPlaybackAccessToken":{"value":"$escapedVal","signature":"sig_ok"}}}"""
                )
            })
            .build()

        val extractor = TwitchExtractor(httpClient = client)

        // 1) External demuxed audio group without no-URI muxed rendition -> true on PlayableStream and candidateUrls
        val demuxed = extractor.resolvePlayableStream("demuxtest").getOrThrow()
        assertTrue(demuxed.url.endsWith("/video_1080p60.m3u8"))
        assertTrue("PlayableStream must preserve external demuxed audio metadata", demuxed.hasExternalDemuxedAudio)
        assertTrue("StreamCandidateUrl must preserve external demuxed audio metadata", demuxed.candidateUrls.single().hasExternalDemuxedAudio)

        // Audio-only variant itself does NOT depend on external demuxed audio
        val audioOnly = extractor.resolvePlayableStream("demuxtest", preferredQualityId = "audio_only").getOrThrow()
        assertTrue(audioOnly.url.endsWith("/audio_only.m3u8"))
        assertFalse(audioOnly.hasExternalDemuxedAudio)
        assertFalse(audioOnly.candidateUrls.single().hasExternalDemuxedAudio)

        // 2) Control A: Standard muxed variant (no external audio group) -> false
        activeM3u8 = muxedMasterM3u8
        val muxed = extractor.resolvePlayableStream("demuxtest").getOrThrow()
        assertTrue(muxed.url.endsWith("/muxed_1080p60.m3u8"))
        assertFalse(muxed.hasExternalDemuxedAudio)
        assertFalse(muxed.candidateUrls.single().hasExternalDemuxedAudio)

        // 3) Control B: RFC 8216 §4.3.4.2.1 mixed group with no-URI muxed rendition -> false
        activeM3u8 = mixedMuxedAndExternalGroupM3u8
        val mixed = extractor.resolvePlayableStream("demuxtest").getOrThrow()
        assertTrue(mixed.url.endsWith("/mixed_1080p60.m3u8"))
        assertFalse(mixed.hasExternalDemuxedAudio)
        assertFalse(mixed.candidateUrls.single().hasExternalDemuxedAudio)
    }

    @Test
    fun resolvePlayableStream_preservesRfc3986CaseSensitivityForVariantPathsAndAudioGroupIds() = runBlocking {
        // Exact Codex repro: /Video.m3u8 (muxed, 1 Mbps) appears FIRST; /video.m3u8 (external audio, 6 Mbps) appears SECOND
        val caseSensitivePathMasterM3u8 = """
            #EXTM3U
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="aud",NAME="English",DEFAULT=YES,AUTOSELECT=YES,URI="audio.m3u8"
            #EXT-X-STREAM-INF:BANDWIDTH=1000000,RESOLUTION=1280x720,CODECS="avc1.4D401F,mp4a.40.2",STABLE-VARIANT-ID="720p",IVS-GROUPS="landscape"
            /Video.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=6000000,RESOLUTION=1920x1080,CODECS="avc1.64002A",AUDIO="aud",STABLE-VARIANT-ID="1080p",IVS-GROUPS="landscape",IVS-VARIANT-SOURCE="source"
            /video.m3u8
        """.trimIndent()

        // Case-sensitive GROUP-ID: "Aud" is muxed (no URI), while "aud" requires external audio.m3u8
        val caseSensitiveGroupIdMasterM3u8 = """
            #EXTM3U
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="Aud",NAME="Muxed Upper",DEFAULT=YES,AUTOSELECT=YES
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="aud",NAME="External Lower",DEFAULT=YES,AUTOSELECT=YES,URI="audio.m3u8"
            #EXT-X-STREAM-INF:BANDWIDTH=6000000,RESOLUTION=1920x1080,CODECS="avc1.64002A",AUDIO="aud",STABLE-VARIANT-ID="1080p",IVS-GROUPS="landscape",IVS-VARIANT-SOURCE="source"
            /video.m3u8
        """.trimIndent()

        var activeM3u8 = caseSensitivePathMasterM3u8
        val client = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                val req = chain.request()
                if (req.url.host == "usher.ttvnw.net") {
                    return@Interceptor Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body(activeM3u8.toResponseBody("application/vnd.apple.mpegurl".toMediaType()))
                        .build()
                }
                val tokVal = """{"channel":"casetest","authorization":{"forbidden":false,"reason":""},"geoblock_reason":"","private":{"allowed_to_view":true}}"""
                val escapedVal = tokVal.replace("\"", "\\\"")
                jsonResponse(
                    req,
                    """{"data":{"streamPlaybackAccessToken":{"value":"$escapedVal","signature":"sig_ok"}}}"""
                )
            })
            .build()

        val extractor = TwitchExtractor(httpClient = client)

        val resolved = extractor.resolvePlayableStream("casetest").getOrThrow()
        assertEquals("https://usher.ttvnw.net/video.m3u8", resolved.url)
        assertTrue(
            "Must match /video.m3u8 case-sensitively instead of hitting /Video.m3u8 first",
            resolved.hasExternalDemuxedAudio
        )
        assertTrue(resolved.candidateUrls.single().hasExternalDemuxedAudio)

        activeM3u8 = caseSensitiveGroupIdMasterM3u8
        val groupResolved = extractor.resolvePlayableStream("casetest").getOrThrow()
        assertTrue(
            "GROUP-ID matching must preserve exact case ('aud' != 'Aud')",
            groupResolved.hasExternalDemuxedAudio
        )
        assertTrue(groupResolved.candidateUrls.single().hasExternalDemuxedAudio)
    }

    @Test
    fun resolvePlayableStream_preservesRfc8216WhitespaceAndExtXDefineQueryParamForExternalAudio() = runBlocking {
        // Exact Codex Round 21 #1/#7 P1-1 Repro:
        // Master declares external-only audio group GROUP-ID="voice " and muxed group GROUP-ID="voice" (no URI),
        // with highest-quality video variant referencing AUDIO="voice ".
        val whitespaceExternalMasterM3u8 = """
            #EXTM3U
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="voice",NAME="Muxed Trimmed",DEFAULT=YES,AUTOSELECT=YES
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="voice ",NAME="External Trailing Space",DEFAULT=YES,AUTOSELECT=YES,URI="voice_space_audio.m3u8"
            #EXT-X-STREAM-INF:BANDWIDTH=8000000,RESOLUTION=1920x1080,CODECS="avc1.64002A",FRAME-RATE=60.000,AUDIO="voice ",STABLE-VARIANT-ID="1080p60",IVS-GROUPS="landscape",IVS-VARIANT-SOURCE="source"
            /video_1080p60.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=3000000,RESOLUTION=1280x720,CODECS="avc1.4D401F,mp4a.40.2",FRAME-RATE=30.000,AUDIO="voice",STABLE-VARIANT-ID="720p30",IVS-GROUPS="landscape"
            /video_720p30.m3u8
        """.trimIndent()

        // #EXT-X-DEFINE:QUERYPARAM="grp" with ?grp=a+: RFC 8216bis preserves literal '+' ("a+"),
        // NOT collapsing to "a" or "a ".
        val defineQueryParamMasterM3u8 = """
            #EXTM3U
            #EXT-X-DEFINE:QUERYPARAM="grp"
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="a",NAME="Muxed Plain",DEFAULT=YES,AUTOSELECT=YES
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="a ",NAME="Muxed Space",DEFAULT=YES,AUTOSELECT=YES
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="a+",NAME="External Plus",DEFAULT=YES,AUTOSELECT=YES,URI="audio_plus.m3u8"
            #EXT-X-STREAM-INF:BANDWIDTH=8000000,RESOLUTION=1920x1080,CODECS="avc1.64002A",FRAME-RATE=60.000,AUDIO="{${'$'}grp}",STABLE-VARIANT-ID="1080p60",IVS-GROUPS="landscape",IVS-VARIANT-SOURCE="source"
            /define_video_1080p60.m3u8
        """.trimIndent()

        var activeM3u8 = whitespaceExternalMasterM3u8
        var effectiveMasterUrlOverride: String? = null
        val client = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                val req = chain.request()
                if (req.url.host == "usher.ttvnw.net") {
                    val effectiveReq = effectiveMasterUrlOverride?.let { target ->
                        req.newBuilder().url(target).build()
                    } ?: req
                    return@Interceptor Response.Builder()
                        .request(effectiveReq)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body(activeM3u8.toResponseBody("application/vnd.apple.mpegurl".toMediaType()))
                        .build()
                }
                val tokVal = """{"channel":"wstest","authorization":{"forbidden":false,"reason":""},"geoblock_reason":"","private":{"allowed_to_view":true}}"""
                val escapedVal = tokVal.replace("\"", "\\\"")
                jsonResponse(
                    req,
                    """{"data":{"streamPlaybackAccessToken":{"value":"$escapedVal","signature":"sig_ok"}}}"""
                )
            })
            .build()

        val extractor = TwitchExtractor(httpClient = client)

        // 1) Highest-quality variant referencing AUDIO="voice " MUST be flagged external on both stream and candidate!
        val externalStream = extractor.resolvePlayableStream("wstest").getOrThrow()
        assertEquals("https://usher.ttvnw.net/video_1080p60.m3u8", externalStream.url)
        assertTrue(
            "GROUP-ID=\"voice \" must NOT be trimmed into muxed GROUP-ID=\"voice\" on PlayableStream",
            externalStream.hasExternalDemuxedAudio
        )
        assertTrue(
            "GROUP-ID=\"voice \" must NOT be trimmed into muxed GROUP-ID=\"voice\" on StreamCandidateUrl",
            externalStream.candidateUrls.first().hasExternalDemuxedAudio
        )

        // 2) Control: Selecting the 720p variant referencing muxed AUDIO="voice" MUST remain false on both!
        val muxedControl = extractor.resolvePlayableStream("wstest", preferredQualityId = "720p30").getOrThrow()
        assertEquals("https://usher.ttvnw.net/video_720p30.m3u8", muxedControl.url)
        assertFalse(
            "Variant referencing muxed AUDIO=\"voice\" must remain false on PlayableStream",
            muxedControl.hasExternalDemuxedAudio
        )
        assertFalse(
            "Variant referencing muxed AUDIO=\"voice\" must remain false on StreamCandidateUrl",
            muxedControl.candidateUrls.first().hasExternalDemuxedAudio
        )

        // 3) #EXT-X-DEFINE:QUERYPARAM="grp" with final Master URL carrying ?grp=a+ -> AUDIO="{$grp}" resolves to "a+" (external)
        activeM3u8 = defineQueryParamMasterM3u8
        effectiveMasterUrlOverride = "https://usher.ttvnw.net/api/v2/channel/hls/wstest.m3u8?grp=a+"
        val defineExternal = extractor.resolvePlayableStream("wstest").getOrThrow()
        assertEquals("https://usher.ttvnw.net/define_video_1080p60.m3u8", defineExternal.url)
        assertTrue(
            "EXT-X-DEFINE QUERYPARAM=\"grp\" with ?grp=a+ must preserve '+' and flag external audio on PlayableStream",
            defineExternal.hasExternalDemuxedAudio
        )
        assertTrue(
            "EXT-X-DEFINE QUERYPARAM=\"grp\" with ?grp=a+ must preserve '+' and flag external audio on StreamCandidateUrl",
            defineExternal.candidateUrls.first().hasExternalDemuxedAudio
        )

        // 4) Control: Same playlist with ?grp=a resolves AUDIO="{$grp}" to muxed "a" -> false on both!
        effectiveMasterUrlOverride = "https://usher.ttvnw.net/api/v2/channel/hls/wstest.m3u8?grp=a"
        val defineMuxedControl = extractor.resolvePlayableStream("wstest").getOrThrow()
        assertFalse(
            "EXT-X-DEFINE QUERYPARAM=\"grp\" with ?grp=a must resolve to muxed group \"a\" on PlayableStream",
            defineMuxedControl.hasExternalDemuxedAudio
        )
        assertFalse(
            "EXT-X-DEFINE QUERYPARAM=\"grp\" with ?grp=a must resolve to muxed group \"a\" on StreamCandidateUrl",
            defineMuxedControl.candidateUrls.first().hasExternalDemuxedAudio
        )
    }

    @Test
    fun graphQlErrorsTargetingEdgesFailWithoutEndSentinel_whileUnrelatedLeafErrorsOnValidRoomsSucceed() = runBlocking {
        var mode = "edges_error"

        val client = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                val req = chain.request()
                val body = readBody(req)
                when {
                    body.contains("PopularStreams") -> when (mode) {
                        "edges_error" -> jsonResponse(
                            req,
                            """{"data":{"streams":{"edges":[],"pageInfo":{"hasNextPage":false}}},"errors":[{"message":"upstream timeout","path":["streams","edges"]}]}"""
                        )
                        "root_error" -> jsonResponse(
                            req,
                            """{"data":{"streams":{"edges":[],"pageInfo":{"hasNextPage":false}}},"errors":[{"message":"backend overloaded"}]}"""
                        )
                        "leaf_error_with_valid_room" -> jsonResponse(
                            req,
                            """
                            {
                              "data": {
                                "streams": {
                                  "pageInfo": { "hasNextPage": true },
                                  "edges": [
                                    {
                                      "cursor": "cur_leaf_ok",
                                      "node": {
                                        "id": "10",
                                        "title": "Valid Stream Despite Preview Error",
                                        "type": "live",
                                        "viewersCount": 8800,
                                        "previewImageURL": "",
                                        "broadcaster": { "id": "99", "login": "validstreamer", "displayName": "ValidStreamer", "profileImageURL": "" },
                                        "game": { "id": "1", "slug": "just-chatting", "name": "Just Chatting", "displayName": "Just Chatting" }
                                      }
                                    }
                                  ]
                                }
                              },
                              "errors": [
                                {
                                  "message": "preview image unavailable",
                                  "path": ["streams", "edges", 0, "node", "previewImageURL"]
                                }
                              ]
                            }
                            """.trimIndent()
                        )
                        else -> error("Unexpected popular mode: $mode")
                    }
                    body.contains("CategoryStreams") -> jsonResponse(
                        req,
                        """{"data":{"game":{"id":"1","slug":"just-chatting","displayName":"Just Chatting","streams":{"edges":[],"pageInfo":{"hasNextPage":false}}}},"errors":[{"message":"category timeout","path":["game","streams","edges"]}]}"""
                    )
                    body.contains("SearchChannels") -> jsonResponse(
                        req,
                        """{"data":{"searchFor":{"channels":{"edges":[]}}},"errors":[{"message":"search timeout","path":["searchFor","channels","edges"]}]}"""
                    )
                    body.contains("TopCategories") -> jsonResponse(
                        req,
                        """{"data":{"games":{"edges":[],"pageInfo":{"hasNextPage":false}}},"errors":[{"message":"games timeout","path":["games","edges"]}]}"""
                    )
                    else -> error("Unexpected query: $body")
                }
            })
            .build()

        val extractor = TwitchExtractor(httpClient = client)

        // 1) Exact Codex repro: errors targeting ["streams", "edges"] with empty edges + hasNextPage=false
        val edgesErr = extractor.getPopularRooms(1)
        assertTrue("Expected IOException on errors.path=['streams','edges']", edgesErr.exceptionOrNull() is IOException)
        assertTrue("END_SENTINEL must NOT be written on GraphQL error", extractor.supportsPopularPage(2))

        // 2) Root-level error without path + empty edges
        mode = "root_error"
        val rootErr = extractor.getPopularRooms(1)
        assertTrue("Expected IOException on root-level error with empty edges", rootErr.exceptionOrNull() is IOException)
        assertTrue("END_SENTINEL must NOT be written on root GraphQL error", extractor.supportsPopularPage(2))

        // 3) Category streams, Search, and Categories container errors
        val catErr = extractor.getCategoryRooms(
            LiveCategory(Platform.TWITCH, "just-chatting", "twitch_top", "Just Chatting"),
            1
        )
        assertTrue("Expected IOException on category streams edges error", catErr.exceptionOrNull() is IOException)
        assertTrue("Expected IOException on search edges error", extractor.searchRooms("shroud", 1).exceptionOrNull() is IOException)
        assertTrue("Expected IOException on categories edges error", extractor.getCategories().exceptionOrNull() is IOException)

        // 4) Control: unrelated leaf-field error on a valid room still succeeds normally
        mode = "leaf_error_with_valid_room"
        val rooms = extractor.getPopularRooms(1).getOrThrow()
        assertEquals(listOf("validstreamer"), rooms.map { it.roomId })
        assertTrue(extractor.supportsPopularPage(2))
    }

    @Test
    fun malformedStreamsAndSearchPayloads_missingEdgesFailWithoutWritingEndSentinel() = runBlocking {
        var mode = "malformed"
        val popularHits = AtomicInteger(0)

        val client = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                val req = chain.request()
                val body = readBody(req)
                when {
                    body.contains("PopularStreams") -> {
                        popularHits.incrementAndGet()
                        if (mode == "malformed") {
                            jsonResponse(req, """{"data":{"streams":{}}}""")
                        } else {
                            jsonResponse(
                                req,
                                """
                                {
                                  "data": {
                                    "streams": {
                                      "pageInfo": { "hasNextPage": true },
                                      "edges": [
                                        {
                                          "cursor": "cur_ok_1",
                                          "node": {
                                            "id": "1",
                                            "title": "Recovered Stream",
                                            "type": "live",
                                            "viewersCount": 5000,
                                            "previewImageURL": "https://static-cdn.jtvnw.net/ok.jpg",
                                            "broadcaster": { "id": "10", "login": "recovered", "displayName": "Recovered", "profileImageURL": "" },
                                            "game": { "id": "1", "slug": "just-chatting", "name": "Just Chatting", "displayName": "Just Chatting" }
                                          }
                                        }
                                      ]
                                    }
                                  }
                                }
                                """.trimIndent()
                            )
                        }
                    }
                    body.contains("SearchChannels") -> {
                        jsonResponse(req, """{"data":{"searchFor":{"channels":{}}}}""")
                    }
                    else -> error("Unexpected query: $body")
                }
            })
            .build()

        val extractor = TwitchExtractor(httpClient = client)

        val popFail = extractor.getPopularRooms(1)
        assertTrue("Missing edges must fail with IOException", popFail.exceptionOrNull() is IOException)
        assertTrue("Malformed streams:{} MUST NOT record END_SENTINEL", extractor.supportsPopularPage(2))

        val searchFail = extractor.searchRooms("shroud", 1)
        assertTrue("Search missing channels.edges must fail with IOException", searchFail.exceptionOrNull() is IOException)

        // Recovery call still fetches from network and succeeds
        mode = "recovered"
        val recovered = extractor.getPopularRooms(1).getOrThrow()
        assertEquals(listOf("recovered"), recovered.map { it.roomId })
        assertEquals(2, popularHits.get())
    }

    // -------------------------------------------------------------------------
    // 3. TwitchIrcCodec & TwitchDanmakuClient Unit + Local WebSocket Tests
    // -------------------------------------------------------------------------

    @Test
    fun ircCodec_parsesMultiLineFramesTagEscapesColorsActionBitsSuperChatAndUserNotice() {
        // Single-pass tag unescape verification (including tricky "\\s" -> "\s", NOT space!)
        assertEquals("Rasmir X;VIP\\Path", TwitchIrcCodec.unescapeTagValue("Rasmir\\sX\\:VIP\\\\Path"))
        assertEquals("Semi;Alt\\sLiteral", TwitchIrcCodec.unescapeTagValue("Semi\\;Alt\\\\sLiteral"))
        assertEquals("NoCrLf", TwitchIrcCodec.unescapeTagValue("No\\rCr\\nLf\r\n"))

        val multiLineFrame = listOf(
            "PING :tmi.twitch.tv",
            ":tmi.twitch.tv 366 justinfan12345 #summit1g :End of /NAMES list",
            "@badge-info=;color=#00FFEC;display-name=Rasmir\\sX;tmi-sent-ts=1797321401123 :rasmirx!rasmirx@rasmirx.tmi.twitch.tv PRIVMSG #summit1g :\u0001ACTION waves to chat!\u0001",
            "@bits=500;color=;display-name=;tmi-sent-ts=1797321402000 :cheerer99!cheerer99@cheerer99.tmi.twitch.tv PRIVMSG #summit1g :Cheer500 great clutch!",
            "@color=#9146FF;display-name=SubHero;msg-id=resub;msg-param-cumulative-months=24;system-msg=SubHero\\ssubscribed\\sfor\\s24\\smonths! :tmi.twitch.tv USERNOTICE #summit1g :Love the stream!",
            "@display-name=RaiderBoss;msg-id=raid;msg-param-displayName=RaiderBoss;msg-param-viewerCount=350;system-msg=350\\sraiders\\sfrom\\sRaiderBoss\\shave\\sjoined! :tmi.twitch.tv USERNOTICE #summit1g"
        ).joinToString("\r\n") + "\r\n"

        val actions = TwitchIrcCodec.parseFrame(multiLineFrame, targetChannelLogin = "summit1g")
        assertEquals(6, actions.size)

        // 0: PING -> PONG
        assertEquals(
            TwitchIrcCodec.TwitchIrcAction.ReplyPong("PONG :tmi.twitch.tv"),
            actions[0]
        )
        // 1: 366 -> SessionJoined
        assertEquals(TwitchIrcCodec.TwitchIrcAction.SessionJoined, actions[1])

        // 2: PRIVMSG with unescaped display-name, #00FFEC color, and stripped \u0001ACTION ...\u0001
        val actionMsg = (actions[2] as TwitchIrcCodec.TwitchIrcAction.ChatDanmaku).message
        assertEquals("Rasmir X", actionMsg.userName)
        assertEquals("waves to chat!", actionMsg.content)
        assertEquals(0x00FFEC, actionMsg.colorRgb)
        assertEquals(DanmakuType.SCROLL, actionMsg.type)
        assertNull(actionMsg.priceText)
        assertEquals(1797321401123L, actionMsg.timestampMs)

        // 3: PRIVMSG with empty display-name (falls back to prefixNick), empty color (0xFFFFFF), bits=500 -> SUPER_CHAT
        val bitsMsg = (actions[3] as TwitchIrcCodec.TwitchIrcAction.ChatDanmaku).message
        assertEquals("cheerer99", bitsMsg.userName)
        assertEquals("Cheer500 great clutch!", bitsMsg.content)
        assertEquals(0xFFFFFF, bitsMsg.colorRgb)
        assertEquals(DanmakuType.SUPER_CHAT, bitsMsg.type)
        assertEquals("500 Bits", bitsMsg.priceText)

        // 4: USERNOTICE resub -> SUPER_CHAT with system-msg + comment
        val resubMsg = (actions[4] as TwitchIrcCodec.TwitchIrcAction.ChatDanmaku).message
        assertEquals("SubHero", resubMsg.userName)
        assertEquals(DanmakuType.SUPER_CHAT, resubMsg.type)
        assertEquals("Resub ×24", resubMsg.priceText)
        assertEquals("SubHero subscribed for 24 months!: Love the stream!", resubMsg.content)

        // 5: USERNOTICE raid -> SYSTEM
        val raidMsg = (actions[5] as TwitchIrcCodec.TwitchIrcAction.ChatDanmaku).message
        assertEquals("RaiderBoss", raidMsg.userName)
        assertEquals(DanmakuType.SYSTEM, raidMsg.type)
        assertEquals("350 raiders from RaiderBoss have joined!", raidMsg.content)
    }

    @Test
    fun danmakuClient_completesAnonymousHandshakePongKeepalivePopularityReconnectAndCleanDisconnect() = runBlocking {
        val handshakeFrames = CopyOnWriteArrayList<String>()
        val pongSignal = CompletableDeferred<String>()
        val activePingSignal = CompletableDeferred<String>()
        val connectionAttempts = AtomicInteger(0)

        ServerSocket(0, 8, InetAddress.getByName("127.0.0.1")).use { server ->
            val wsPort = server.localPort
            val serverThread = Thread {
                try {
                    // Connection #1: drops right after ROOMSTATE to verify exponential backoff reconnect
                    server.accept().use { sock1 ->
                        connectionAttempts.incrementAndGet()
                        sock1.soTimeout = 4_000
                        performWsServerHandshake(sock1.getInputStream(), sock1.getOutputStream())
                        repeat(4) {
                            readClientTextFrame(sock1.getInputStream())?.let { handshakeFrames.add(it) }
                        }
                        writeServerTextFrame(
                            sock1.getOutputStream(),
                            "@room-id=123 :tmi.twitch.tv ROOMSTATE #caedrel\r\n"
                        )
                        // Abruptly close socket #1 to trigger client reconnect
                    }

                    // Connection #2: full session with PING -> PONG, multi-line PRIVMSG, and active keepalive PING
                    server.accept().use { sock2 ->
                        connectionAttempts.incrementAndGet()
                        sock2.soTimeout = 5_000
                        val input = sock2.getInputStream()
                        val output = sock2.getOutputStream()
                        performWsServerHandshake(input, output)

                        val conn2Handshake = ArrayList<String>(4)
                        repeat(4) {
                            readClientTextFrame(input)?.let { conn2Handshake.add(it) }
                        }

                        writeServerTextFrame(
                            output,
                            ":tmi.twitch.tv 366 ${conn2Handshake[2].removePrefix("NICK ")} #caedrel :End of /NAMES list\r\n" +
                                "PING :tmi.twitch.tv\r\n" +
                                "@color=#FF5500;display-name=LeagueFan :leaguefan!leaguefan@leaguefan.tmi.twitch.tv PRIVMSG #caedrel :GGWP T1!\r\n"
                        )

                        // Read client's PONG reply and active keepalive PING
                        val deadline = System.currentTimeMillis() + 4_000L
                        while (System.currentTimeMillis() < deadline && (!pongSignal.isCompleted || !activePingSignal.isCompleted)) {
                            val frame = readClientTextFrame(input) ?: break
                            if (frame.startsWith("PONG")) {
                                pongSignal.complete(frame)
                            } else if (frame.startsWith("PING")) {
                                activePingSignal.complete(frame)
                            }
                        }

                        // Wait until client disconnects
                        while (readClientTextFrame(input) != null) {
                            // drain
                        }
                    }
                } catch (_: Throwable) {
                }
            }.apply {
                isDaemon = true
                start()
            }

            val wsAndGqlHttpClient = OkHttpClient.Builder()
                .addInterceptor(Interceptor { chain ->
                    val req = chain.request()
                    if (req.url.host == "127.0.0.1") {
                        return@Interceptor chain.proceed(req)
                    }
                    // Mock 45s viewerCount GQL query
                    jsonResponse(req, """{"data":{"user":{"stream":{"viewersCount":67890}}}}""")
                })
                .build()

            val extractor = TwitchExtractor(
                httpClient = wsAndGqlHttpClient,
                ircWsUrl = "ws://127.0.0.1:$wsPort"
            )
            val room = LiveRoom(
                platform = Platform.TWITCH,
                roomId = "Caedrel",
                realRoomId = "Caedrel",
                title = "LCK Watchparty",
                streamerName = "Caedrel"
            )

            val client = TwitchDanmakuClient(
                room = room,
                extractor = extractor,
                httpClient = wsAndGqlHttpClient,
                ircWsUrl = "ws://127.0.0.1:$wsPort",
                heartbeatIntervalMs = 120L,
                popularityPollIntervalMs = 150L,
                initialBackoffMs = 80L,
                maxBackoffMs = 300L
            )

            val transitions = CopyOnWriteArrayList<DanmakuEvent>()
            val popularityDeferred = CompletableDeferred<Long>()
            val chatDeferred = CompletableDeferred<DanmakuEvent.Message>()
            val disconnectedDeferred = CompletableDeferred<Boolean>()

            val collectJob = launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
                client.events.collect { ev ->
                    when (ev) {
                        is DanmakuEvent.Connected -> transitions.add(ev)
                        is DanmakuEvent.Popularity -> popularityDeferred.complete(ev.count)
                        is DanmakuEvent.Message -> chatDeferred.complete(ev)
                        is DanmakuEvent.Disconnected -> {
                            transitions.add(ev)
                            if (transitions.size == 4) disconnectedDeferred.complete(true)
                        }
                        else -> Unit
                    }
                }
            }

            try {
                client.connect()

                val chatEv = withTimeoutOrNull(5_000L) { chatDeferred.await() }
                assertNotNull("Expected live PRIVMSG after reconnect", chatEv)
                assertEquals("LeagueFan", chatEv!!.message.userName)
                assertEquals("GGWP T1!", chatEv.message.content)
                assertEquals(0xFF5500, chatEv.message.colorRgb)

                assertEquals("PONG :tmi.twitch.tv", withTimeoutOrNull(3_000L) { pongSignal.await() })
                assertEquals("PING :purestream", withTimeoutOrNull(3_000L) { activePingSignal.await() })
                assertEquals(67890L, withTimeoutOrNull(3_000L) { popularityDeferred.await() })
                assertTrue("Expected reconnect to establish 2nd connection", connectionAttempts.get() >= 2)
                assertEquals(
                    listOf(DanmakuEvent.Connected, DanmakuEvent.Disconnected, DanmakuEvent.Connected),
                    transitions
                )

                // Verify exact 4-step anonymous handshake order
                assertEquals("CAP REQ :twitch.tv/tags twitch.tv/commands", handshakeFrames[0])
                assertEquals("PASS SCHMOOPIIE", handshakeFrames[1])
                assertTrue(
                    "Expected NICK justinfan<5 digits>, got ${handshakeFrames[2]}",
                    handshakeFrames[2].matches(Regex("^NICK justinfan\\d{5}$"))
                )
                assertEquals("JOIN #caedrel", handshakeFrames[3])
            } finally {
                client.disconnect()
                assertEquals(true, withTimeoutOrNull(2_000L) { disconnectedDeferred.await() })
                assertFalse("Client CoroutineScope must stop immediately without leaking", client.isScopeActiveForTest)
                val attemptsAfterDisconnect = connectionAttempts.get()
                delay(200L)
                assertEquals("No reconnect attempts may occur after disconnect()", attemptsAfterDisconnect, connectionAttempts.get())
                collectJob.cancel()
                serverThread.join(2_000L)
            }
        }
    }

    @Test
    fun transportSinkhole_fastFailsWithout3xRetries_enforces15sCircuitBreaker_andLetsResolvePlayableStreamBypass() =
        runBlocking {
            assertTrue(TwitchExtractor.isTransportUnreachableError(ConnectException("Failed to connect to 31.13.80.54")))
            assertTrue(TwitchExtractor.isTransportUnreachableError(UnknownHostException("gql.twitch.tv")))
            assertTrue(TwitchExtractor.isTransportUnreachableError(NoRouteToHostException("No route")))
            assertTrue(TwitchExtractor.isTransportUnreachableError(SocketTimeoutException("connect timed out")))
            assertTrue(TwitchExtractor.isTransportUnreachableError(InterruptedIOException("timeout")))
            assertFalse(TwitchExtractor.isTransportUnreachableError(CancellationException("cancelled")))
            assertFalse(TwitchExtractor.isTransportUnreachableError(IOException("Twitch GQL 请求失败: HTTP 500")))
            assertFalse(TwitchExtractor.isTransportUnreachableError(IllegalStateException("Invalid GQL JSON response")))

            val fakeNowMs = AtomicLong(1_000L)
            val sinkholeActive = AtomicBoolean(true)
            val httpAttempts = AtomicInteger(0)

            val sampleMasterM3u8 = """
                #EXTM3U
                #EXT-X-MEDIA:TYPE=VIDEO,GROUP-ID="chunked",NAME="1080p60 (source)",AUTOSELECT=YES,DEFAULT=YES
                #EXT-X-STREAM-INF:BANDWIDTH=8000000,RESOLUTION=1920x1080,CODECS="avc1.64002A,mp4a.40.2",VIDEO="chunked",FRAME-RATE=60.000
                https://video-weaver.sjc05.hls.ttvnw.net/v1/playlist/source.m3u8
            """.trimIndent()

            val client = OkHttpClient.Builder()
                .addInterceptor(Interceptor { chain ->
                    val req = chain.request()
                    httpAttempts.incrementAndGet()
                    if (sinkholeActive.get()) {
                        throw SocketTimeoutException("connect timed out to poisoned sinkhole 31.13.80.54:443")
                    }
                    if (req.url.encodedPath.contains("/api/v2/channel/hls/")) {
                        return@Interceptor Response.Builder()
                            .request(req)
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .body(sampleMasterM3u8.toResponseBody("application/vnd.apple.mpegurl".toMediaType()))
                            .build()
                    }
                    val body = readBody(req)
                    if (body.contains("streamPlaybackAccessToken")) {
                        jsonResponse(
                            req,
                            """{"data":{"streamPlaybackAccessToken":{"value":"{\"authorization\":{\"forbidden\":false}}","signature":"sig_ok"}}}"""
                        )
                    } else {
                        jsonResponse(
                            req,
                            """{"data":{"user":{"id":"1001","login":"caedrel","displayName":"Caedrel","stream":{"id":"9","title":"Live","type":"live","viewersCount":35000}}}}"""
                        )
                    }
                })
                .build()

            val extractor = TwitchExtractor(
                httpClient = client,
                monotonicClockMs = { fakeNowMs.get() }
            )
            assertEquals(5_000, extractor.gqlClient.connectTimeoutMillis)
            assertEquals(8_000, extractor.gqlClient.readTimeoutMillis)
            assertEquals(8_000, extractor.gqlClient.writeTimeoutMillis)

            // 1) Sinkhole during resolvePlayableStream must make EXACTLY 1 GQL attempt (no backup Client-Id, no embed, no PersistedQuery!)
            val playFail = extractor.resolvePlayableStream("caedrel")
            assertTrue(playFail.isFailure)
            assertTrue(playFail.exceptionOrNull() is SocketTimeoutException)
            assertEquals("Must NOT retry backup Client-Id, embed, or PersistedQuery on sinkhole timeout", 1, httpAttempts.get())
            assertEquals(1_000L, extractor.lastTransportFailureAtMs)

            // 2) Within 15_000ms cooldown, discovery/search/detail endpoints fail immediately with 0 HTTP calls!
            fakeNowMs.set(9_500L)
            val breakerEndpoints = listOf(
                extractor.getPopularRooms(1),
                extractor.getCategories(),
                extractor.getCategoryRooms(LiveCategory(Platform.TWITCH, "just-chatting", "twitch_top", "Just Chatting"), 1),
                extractor.searchRooms("caedrel", 1),
                extractor.getRoomDetail("caedrel")
            )
            for (res in breakerEndpoints) {
                assertTrue(res.isFailure)
                assertEquals(TwitchExtractor.TRANSPORT_CIRCUIT_BREAKER_MESSAGE, res.exceptionOrNull()?.message)
            }
            assertEquals("Circuit breaker must prevent redundant sinkhole requests during 15s cooldown", 1, httpAttempts.get())

            // 3) User enables proxy at t=10_000ms (still inside 15s cooldown): resolvePlayableStream ALWAYS attempts live network!
            fakeNowMs.set(10_000L)
            sinkholeActive.set(false)
            val recoveredStream = extractor.resolvePlayableStream("caedrel").getOrThrow()
            assertEquals("https://video-weaver.sjc05.hls.ttvnw.net/v1/playlist/source.m3u8", recoveredStream.url)
            assertEquals("Successful GQL call must reset lastTransportFailureAtMs to 0L", 0L, extractor.lastTransportFailureAtMs)

            // 4) Subsequent getRoomDetail succeeds immediately because circuit breaker was reset by live GQL success
            val roomDetail = extractor.getRoomDetail("caedrel").getOrThrow()
            assertEquals("caedrel", roomDetail.roomId)

            // 5) Verify 15s expiry + clearMemoryCaches() reset
            sinkholeActive.set(true)
            fakeNowMs.set(20_000L)
            assertTrue(extractor.getPopularRooms(1).isFailure)
            val attemptsAfterTrip = httpAttempts.get()
            fakeNowMs.set(34_999L)
            assertTrue(extractor.getPopularRooms(1).isFailure)
            assertEquals("Still inside 15s window at +14_999ms", attemptsAfterTrip, httpAttempts.get())

            // At +15_000ms cooldown expires -> live attempt executes
            sinkholeActive.set(false)
            fakeNowMs.set(35_000L)
            val detailAfterCooldown = extractor.getRoomDetail("caedrel").getOrThrow()
            assertEquals("caedrel", detailAfterCooldown.roomId)

            // Trip once more and verify clearMemoryCaches() resets immediately
            sinkholeActive.set(true)
            fakeNowMs.set(50_000L)
            assertTrue(extractor.getRoomDetail("caedrel").isFailure)
            assertEquals(50_000L, extractor.lastTransportFailureAtMs)
            extractor.clearMemoryCaches()
            assertEquals(0L, extractor.lastTransportFailureAtMs)
        }

    @Test
    fun explicitRoomEntryCanRetryDuringDiscoveryCooldownWhileFollowChecksStayLocal() = runBlocking {
        val calls = AtomicInteger()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            if (calls.incrementAndGet() <= 2) throw SocketTimeoutException("unavailable")
            jsonResponse(chain.request(), """{"data":{"user":{"id":"99","login":"sample","displayName":"Sample","stream":null}}}""")
        }.build()
        val extractor = TwitchExtractor(client, monotonicClockMs = { 1_000L })
        val registry = LivePlatformRegistry(listOf(extractor))
        val saved = listOf("sample", "other").map { login ->
            LiveRoom(Platform.TWITCH, login, title = login, streamerName = login, status = LiveStatus.OFFLINE)
        }
        assertTrue(extractor.searchRooms("sample").isFailure)
        assertEquals(saved, registry.refreshRoomsStatus(saved))
        assertEquals(1, calls.get())
        val opening = registry.get(Platform.TWITCH)
        assertTrue(opening.getRoomDetailForPlayback("sample").exceptionOrNull() is SocketTimeoutException)
        assertEquals(2, calls.get())
        assertEquals(TwitchExtractor.TRANSPORT_CIRCUIT_BREAKER_MESSAGE,
            opening.getRoomDetail("sample").exceptionOrNull()?.message)
        assertEquals(2, calls.get())
        assertEquals("sample", opening.getRoomDetailForPlayback("sample").getOrThrow().roomId)
        assertEquals(3, calls.get())
        assertEquals(0L, extractor.lastTransportFailureAtMs)
    }

    @Test
    fun oldSuccessCannotClearANewNetworkFailureBetweenCheckingAndPublishing() = runBlocking {
        val period = AtomicReference(Any())
        val checkNext = AtomicBoolean(false)
        val checked = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val calls = AtomicInteger()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            if (calls.incrementAndGet() > 1) throw SocketTimeoutException("new route failed")
            checkNext.set(true)
            jsonResponse(chain.request(), """{"data":{"searchFor":{"channels":{"edges":[]}}}}""")
        }.build()
        val extractor = TwitchExtractor(client, networkPeriod = {
            val current = period.get()
            if (checkNext.compareAndSet(true, false)) {
                checked.complete(Unit)
                check(release.await(4, TimeUnit.SECONDS))
            }
            current
        }, monotonicClockMs = { 1_000L })
        val previous = async { extractor.searchRooms("previous") }
        try {
            withTimeout(2_000L) { checked.await() }
            period.set(Any())
            assertTrue(extractor.searchRooms("current").isFailure)
        } finally {
            release.countDown()
        }
        assertTrue(previous.await().isSuccess)
        assertEquals(1_000L, extractor.lastTransportFailureAtMs)
        assertTrue(extractor.searchRooms("current").isFailure)
        assertEquals(2, calls.get())
    }

    @Test
    fun repeatedTransportFailuresBackOffAndAChangedNetworkCanRetryImmediately() = runBlocking {
        val now = AtomicLong(1_000)
        val period = AtomicReference(Any())
        val calls = AtomicInteger()
        val retryEntered = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val call = calls.incrementAndGet()
            if (call == 2) {
                retryEntered.complete(Unit)
                if (!release.await(4, TimeUnit.SECONDS)) throw IOException("probe did not resume")
            }
            if (call <= 4) throw SocketTimeoutException("timed out")
            jsonResponse(chain.request(), """{"data":{"searchFor":{"channels":{"edges":[]}}}}""")
        }.build()
        val extractor = TwitchExtractor(client, networkPeriod = period::get, monotonicClockMs = now::get)
        assertTrue(extractor.searchRooms("a").isFailure)
        now.set(16_000)
        val probe = async { extractor.searchRooms("b") }
        try {
            withTimeout(2_000L) { retryEntered.await() }
            val other = async(start = CoroutineStart.UNDISPATCHED) {
                runCatching { extractor.executeGql("{}") }
            }
            release.countDown()
            assertTrue(probe.await().isFailure)
            assertEquals(TwitchExtractor.TRANSPORT_CIRCUIT_BREAKER_MESSAGE,
                other.await().exceptionOrNull()?.message)
        } finally {
            release.countDown()
        }
        assertEquals(2, calls.get())
        for ((due, count) in listOf(46_000L to 3, 106_000L to 4)) {
            now.set(due - 1)
            assertTrue(extractor.searchRooms("x").isFailure)
            assertEquals(count - 1, calls.get())
            now.set(due)
            assertTrue(extractor.searchRooms("x").isFailure)
            assertEquals(count, calls.get())
        }
        period.set(Any())
        assertTrue(extractor.searchRooms("new network").getOrThrow().isEmpty())
        assertEquals(5, calls.get())
        assertEquals(0L, extractor.lastTransportFailureAtMs)
    }

    @Test
    fun aLateTimeoutFromThePreviousNetworkDoesNotBlockFreshQueries() = runBlocking {
        val period = AtomicReference(Any())
        val calls = AtomicInteger()
        val entered = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            if (calls.incrementAndGet() == 1) {
                entered.complete(Unit)
                if (!release.await(4, TimeUnit.SECONDS)) throw IOException("old network did not finish")
                throw SocketTimeoutException("old route timed out")
            }
            jsonResponse(chain.request(), """{"data":{"searchFor":{"channels":{"edges":[]}}}}""")
        }.build()
        val extractor = TwitchExtractor(client, networkPeriod = period::get)
        val previous = async { extractor.searchRooms("previous") }
        try {
            withTimeout(2_000L) { entered.await() }
            period.set(Any())
        } finally {
            release.countDown()
        }
        assertTrue(previous.await().isFailure)
        assertEquals(0L, extractor.lastTransportFailureAtMs)
        assertTrue(extractor.searchRooms("current").getOrThrow().isEmpty())
        assertEquals(2, calls.get())
    }

    @Test
    fun gqlCoroutineCancellation_abortsUnderlyingOkHttpCallImmediatelyWithoutFallbackRetries() = runBlocking {
        val requestEntered = CompletableDeferred<Unit>()
        val observedCanceled = CompletableDeferred<Boolean>()
        val totalAttempts = AtomicInteger(0)

        val client = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                totalAttempts.incrementAndGet()
                requestEntered.complete(Unit)
                val deadlineNs = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                while (!chain.call().isCanceled() && System.nanoTime() < deadlineNs) {
                    Thread.sleep(15L)
                }
                observedCanceled.complete(chain.call().isCanceled())
                throw IOException("Canceled")
            })
            .build()

        val extractor = TwitchExtractor(httpClient = client)
        val job = launch(Dispatchers.IO) {
            extractor.resolvePlayableStream("caedrel")
        }

        assertNotNull(withTimeoutOrNull(1_500L) { requestEntered.await() })
        job.cancel()
        job.join()

        assertEquals(true, withTimeoutOrNull(1_000L) { observedCanceled.await() })
        assertEquals("Cancelled coroutine must not retry embed or PersistedQuery", 1, totalAttempts.get())
    }

    @Test
    fun popularAndCategoryRooms_coldPageJumpPastMultipleCachedPagesDoesNotThrowCmeAndResumesFromHighestCursor() =
        runBlocking {
            val observedPopularCursors = CopyOnWriteArrayList<String>()
            val observedCategoryCursors = CopyOnWriteArrayList<String>()

            fun streamPageJson(pageTag: String, nextCursor: String?, hasNextPage: Boolean): String = """
                {
                  "pageInfo": { "hasNextPage": $hasNextPage },
                  "edges": [
                    {
                      "cursor": "${nextCursor ?: ""}",
                      "node": {
                        "id": "id_$pageTag",
                        "title": "Stream $pageTag",
                        "type": "live",
                        "viewersCount": 1000,
                        "previewImageURL": "https://static-cdn.jtvnw.net/previews-ttv/$pageTag-640x360.jpg",
                        "broadcaster": { "id": "b_$pageTag", "login": "streamer_$pageTag", "displayName": "Streamer $pageTag", "profileImageURL": "" },
                        "game": { "id": "21779", "slug": "league-of-legends", "name": "League of Legends", "displayName": "英雄联盟" }
                      }
                    }
                  ]
                }
            """.trimIndent()

            fun cursorToPageIndex(after: String?): Int = when (after) {
                null -> 1
                "cur_p1" -> 2
                "cur_p2" -> 3
                "cur_p3" -> 4
                "cur_p4" -> 5
                else -> error("Unexpected cursor: $after")
            }

            val client = OkHttpClient.Builder()
                .addInterceptor(Interceptor { chain ->
                    val req = chain.request()
                    val bodyObj = json.parseToJsonElement(readBody(req)).jsonObject
                    val query = (bodyObj["query"] as? JsonPrimitive)?.content.orEmpty()
                    val vars = bodyObj["variables"]!!.jsonObject
                    val after = (vars["after"] as? JsonPrimitive)?.takeUnless { it is JsonNull }?.content
                    val idx = cursorToPageIndex(after)
                    val nextCursor = if (idx < 5) "cur_p$idx" else null
                    val hasNext = idx < 5

                    when {
                        query.contains("PopularStreams") -> {
                            observedPopularCursors.add(after ?: "NULL")
                            jsonResponse(req, """{"data":{"streams":${streamPageJson("pop_$idx", nextCursor, hasNext)}}}""")
                        }
                        query.contains("CategoryStreams") -> {
                            observedCategoryCursors.add(after ?: "NULL")
                            jsonResponse(
                                req,
                                """{"data":{"game":{"id":"21779","slug":"league-of-legends","displayName":"英雄联盟","streams":${streamPageJson("cat_$idx", nextCursor, hasNext)}}}}"""
                            )
                        }
                        else -> error("Unexpected query: $query")
                    }
                })
                .build()

            val extractor = TwitchExtractor(httpClient = client)

            // Populate pages 1 and 2 so nextCursorByTargetPage has >= 2 entries ({2 -> cur_p1, 3 -> cur_p2})
            assertEquals(listOf("streamer_pop_1"), extractor.getPopularRooms(1).getOrThrow().map { it.roomId })
            assertEquals(listOf("streamer_pop_2"), extractor.getPopularRooms(2).getOrThrow().map { it.roomId })
            observedPopularCursors.clear()

            // Jump directly to page 4 -> must NOT throw ConcurrentModificationException and must resume from page 3 (cur_p2)!
            val page4 = extractor.getPopularRooms(4).getOrThrow()
            assertEquals(listOf("streamer_pop_4"), page4.map { it.roomId })
            assertEquals(
                "Cold-walk must resume from highest cached cursor below page 4 (cur_p2) without re-fetching pages 1 & 2",
                listOf("cur_p2", "cur_p3"),
                observedPopularCursors.toList()
            )

            // Fresh cache with pages 1 & 2 populated, jump directly to page 5
            extractor.clearMemoryCaches()
            assertEquals(listOf("streamer_pop_1"), extractor.getPopularRooms(1).getOrThrow().map { it.roomId })
            assertEquals(listOf("streamer_pop_2"), extractor.getPopularRooms(2).getOrThrow().map { it.roomId })
            observedPopularCursors.clear()

            val page5 = extractor.getPopularRooms(5).getOrThrow()
            assertEquals(listOf("streamer_pop_5"), page5.map { it.roomId })
            assertEquals(listOf("cur_p2", "cur_p3", "cur_p4"), observedPopularCursors.toList())

            // Same non-CME cold-walk verification for category rooms
            val category = LiveCategory(Platform.TWITCH, "league-of-legends", "twitch_top", "英雄联盟")
            assertEquals(listOf("streamer_cat_1"), extractor.getCategoryRooms(category, 1).getOrThrow().map { it.roomId })
            assertEquals(listOf("streamer_cat_2"), extractor.getCategoryRooms(category, 2).getOrThrow().map { it.roomId })
            observedCategoryCursors.clear()

            val catPage4 = extractor.getCategoryRooms(category, 4).getOrThrow()
            assertEquals(listOf("streamer_cat_4"), catPage4.map { it.roomId })
            assertEquals(listOf("cur_p2", "cur_p3"), observedCategoryCursors.toList())
        }

    @Test
    fun searchRooms_succeedsOnValidEmptyEdgesWhenGraphQlErrorOnlyTargetsUnusedSiblingField() = runBlocking {
        var mode = "unused_cursor_error"
        val client = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                val req = chain.request()
                when (mode) {
                    "unused_cursor_error" -> jsonResponse(
                        req,
                        """
                        {
                          "data": { "searchFor": { "channels": { "cursor": null, "edges": [] } } },
                          "errors": [ { "message": "cursor unavailable", "path": ["searchFor", "channels", "cursor"] } ]
                        }
                        """.trimIndent()
                    )
                    "edge_item_error" -> jsonResponse(
                        req,
                        """
                        {
                          "data": { "searchFor": { "channels": { "edges": [ { "item": null } ] } } },
                          "errors": [ { "message": "item lookup failed", "path": ["searchFor", "channels", "edges", 0, "item"] } ]
                        }
                        """.trimIndent()
                    )
                    "channels_container_error" -> jsonResponse(
                        req,
                        """
                        {
                          "data": { "searchFor": { "channels": { "edges": [] } } },
                          "errors": [ { "message": "channels unavailable", "path": ["searchFor", "channels"] } ]
                        }
                        """.trimIndent()
                    )
                    else -> error("Unknown mode $mode")
                }
            })
            .build()

        val extractor = TwitchExtractor(httpClient = client)

        // 1) Unused sibling error on ["searchFor", "channels", "cursor"] with valid empty edges -> succeeds!
        val emptyOk = extractor.searchRooms("nonexistent_xyz", 1).getOrThrow()
        assertTrue("Valid empty edges must succeed when error only targets unused cursor field", emptyOk.isEmpty())

        // 2) Control: error on consumed descendant ["searchFor", "channels", "edges", 0, "item"] with 0 usable results -> fails!
        mode = "edge_item_error"
        assertTrue(extractor.searchRooms("nonexistent_xyz", 1).exceptionOrNull() is IOException)

        // 3) Control: error on ancestor ["searchFor", "channels"] -> fails!
        mode = "channels_container_error"
        assertTrue(extractor.searchRooms("nonexistent_xyz", 1).exceptionOrNull() is IOException)
    }

    @Test
    fun stalePage2FromPreviousGenerationCannotOverwriteRefreshedPage3CursorWithEndSentinel() = runBlocking {
        fun streamPageJson(login: String, cursor: String, hasNextPage: Boolean): String = """
            {
              "data": {
                "streams": {
                  "pageInfo": { "hasNextPage": $hasNextPage },
                  "edges": [
                    {
                      "cursor": "$cursor",
                      "node": {
                        "id": "id_$login",
                        "title": "Stream $login",
                        "type": "live",
                        "viewersCount": 1000,
                        "previewImageURL": "https://static-cdn.jtvnw.net/$login.jpg",
                        "broadcaster": { "id": "b_$login", "login": "$login", "displayName": "$login", "profileImageURL": "" },
                        "game": { "id": "1", "slug": "just-chatting", "name": "Just Chatting", "displayName": "Just Chatting" }
                      }
                    }
                  ]
                }
              }
            }
        """.trimIndent()

        val page1Calls = AtomicInteger(0)
        val newPage2Calls = AtomicInteger(0)
        val oldPage2Entered = CountDownLatch(1)
        val releaseOldPage2 = CountDownLatch(1)
        val page3AfterSeen = CompletableDeferred<String>()
        var extractorRef: TwitchExtractor? = null

        val client = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                val req = chain.request()
                val bodyObj = json.parseToJsonElement(readBody(req)).jsonObject
                val afterElem = bodyObj["variables"]!!.jsonObject["after"]
                val afterCursor = if (afterElem is JsonNull || afterElem == null) null else (afterElem as JsonPrimitive).content

                when (afterCursor) {
                    null -> {
                        val gen = page1Calls.incrementAndGet()
                        if (gen == 1) {
                            jsonResponse(req, streamPageJson("old_p1", "cur_p2_old", hasNextPage = true))
                        } else {
                            jsonResponse(req, streamPageJson("new_p1", "cur_p2_new", hasNextPage = true))
                        }
                    }
                    "cur_p2_old" -> {
                        oldPage2Entered.countDown()
                        assertTrue("Timed out waiting to resume old Page 2", releaseOldPage2.await(5, TimeUnit.SECONDS))
                        // Stale Page 2 finishes late claiming end of feed (hasNextPage = false)!
                        jsonResponse(req, streamPageJson("old_p2", "cur_end_old", hasNextPage = false))
                    }
                    "cur_p2_new" -> {
                        if (newPage2Calls.incrementAndGet() >= 2) {
                            // Verify BEFORE retry completes that stale cur_p2_old NEVER poisoned END_SENTINEL!
                            assertTrue(
                                "Stale Page 2 from previous generation must NOT poison Page 3 before drift retry",
                                extractorRef!!.supportsPopularPage(3)
                            )
                        }
                        jsonResponse(req, streamPageJson("new_p2", "cur_p3_new", hasNextPage = true))
                    }
                    "cur_p3_new" -> {
                        page3AfterSeen.complete(afterCursor)
                        jsonResponse(req, streamPageJson("new_p3", "cur_p4_new", hasNextPage = true))
                    }
                    else -> error("Unexpected after cursor: $afterCursor")
                }
            })
            .build()

        val extractor = TwitchExtractor(httpClient = client)
        extractorRef = extractor

        // 1) Initial Page 1 (Gen 1) populates cur_p2_old
        assertEquals(listOf("old_p1"), extractor.getPopularRooms(1).getOrThrow().map { it.roomId })

        // 2) Start OLD Page 2 and pause it in flight
        val oldPage2Deferred = async(Dispatchers.IO) { extractor.getPopularRooms(2) }
        assertTrue("Old Page 2 never reached network", oldPage2Entered.await(3, TimeUnit.SECONDS))

        // 3) Refresh Page 1 (Gen 2) and complete NEW Page 2 -> caches cur_p3_new for Page 3!
        assertEquals(listOf("new_p1"), extractor.getPopularRooms(1).getOrThrow().map { it.roomId })
        assertEquals(listOf("new_p2"), extractor.getPopularRooms(2).getOrThrow().map { it.roomId })
        assertTrue("Page 3 must be supported after refreshed Page 2", extractor.supportsPopularPage(3))

        // 4) Resume OLD Page 2 returning hasNextPage=false -> MUST NOT overwrite Page 3 cursor with END_SENTINEL
        //    and MUST transparently re-sync to the refreshed cur_p2_new cursor!
        releaseOldPage2.countDown()
        assertEquals(listOf("new_p2"), withTimeout(3_000L) { oldPage2Deferred.await().getOrThrow() }.map { it.roomId })
        assertEquals(2, newPage2Calls.get())

        assertTrue(
            "Stale Page 2 from previous generation must NOT poison Page 3 with END_SENTINEL",
            extractor.supportsPopularPage(3)
        )
        val page3 = extractor.getPopularRooms(3).getOrThrow()
        assertEquals(listOf("new_p3"), page3.map { it.roomId })
        assertEquals("cur_p3_new", withTimeout(2_000L) { page3AfterSeen.await() })
    }

    @Test
    fun page2StartedDuringInFlightPage1RefreshReadsOldCursorWithOldGenerationTokenAndCannotPoisonNewGeneration() =
        runBlocking {
            fun streamPageJson(login: String, cursor: String, hasNextPage: Boolean): String = """
                {
                  "data": {
                    "streams": {
                      "pageInfo": { "hasNextPage": $hasNextPage },
                      "edges": [
                        {
                          "cursor": "$cursor",
                          "node": {
                            "id": "id_$login",
                            "title": "Stream $login",
                            "type": "live",
                            "viewersCount": 1000,
                            "previewImageURL": "https://static-cdn.jtvnw.net/$login.jpg",
                            "broadcaster": { "id": "b_$login", "login": "$login", "displayName": "$login", "profileImageURL": "" },
                            "game": { "id": "1", "slug": "just-chatting", "name": "Just Chatting", "displayName": "Just Chatting" }
                          }
                        }
                      ]
                    }
                  }
                }
            """.trimIndent()

            // Exact Codex Round 5 Repro (both without new Page 2 fetched yet, AND with new Page 2 fetched):
            // Gen 1 populated -> start Page 1 refresh and pause mid-flight -> start Page 2 during that window
            // (reads Gen 1 cursor) and pause -> release Page 1 refresh (commits Gen 2) -> release old Page 2
            // returning hasNextPage=false -> must NOT write END_SENTINEL into Gen 2!
            for (fetchNewPage2BeforeReleasingOld in listOf(false, true)) {
                val page1Calls = AtomicInteger(0)
                val gen1Page2Calls = AtomicInteger(0)
                val gen2Page2Calls = AtomicInteger(0)
                val refreshPage1Entered = CountDownLatch(1)
                val releaseRefreshPage1 = CountDownLatch(1)
                val overlappedOldPage2Entered = CountDownLatch(1)
                val releaseOverlappedOldPage2 = CountDownLatch(1)
                val page3AfterSeen = CompletableDeferred<String>()
                var extractorRef: TwitchExtractor? = null

                val client = OkHttpClient.Builder()
                    .addInterceptor(Interceptor { chain ->
                        val req = chain.request()
                        val bodyObj = json.parseToJsonElement(readBody(req)).jsonObject
                        val afterElem = bodyObj["variables"]!!.jsonObject["after"]
                        val afterCursor =
                            if (afterElem is JsonNull || afterElem == null) null else (afterElem as JsonPrimitive).content

                        when (afterCursor) {
                            null -> {
                                val callNo = page1Calls.incrementAndGet()
                                if (callNo == 1) {
                                    jsonResponse(req, streamPageJson("gen1_p1", "cur_p2_gen1", hasNextPage = true))
                                } else {
                                    // Pause Page 1 refresh mid-flight!
                                    refreshPage1Entered.countDown()
                                    assertTrue(
                                        "Timed out waiting to release Page 1 refresh",
                                        releaseRefreshPage1.await(5, TimeUnit.SECONDS)
                                    )
                                    jsonResponse(req, streamPageJson("gen2_p1", "cur_p2_gen2", hasNextPage = true))
                                }
                            }
                            "cur_p2_gen1" -> {
                                val callNo = gen1Page2Calls.incrementAndGet()
                                if (callNo == 1) {
                                    jsonResponse(req, streamPageJson("gen1_p2", "cur_p3_gen1", hasNextPage = true))
                                } else {
                                    // Started while Page 1 refresh was paused mid-flight!
                                    overlappedOldPage2Entered.countDown()
                                    assertTrue(
                                        "Timed out waiting to release overlapped Page 2",
                                        releaseOverlappedOldPage2.await(5, TimeUnit.SECONDS)
                                    )
                                    jsonResponse(req, streamPageJson("stale_gen1_p2", "cur_end_gen1", hasNextPage = false))
                                }
                            }
                            "cur_p2_gen2" -> {
                                gen2Page2Calls.incrementAndGet()
                                // Verify stale cur_p2_gen1 NEVER wrote END_SENTINEL before retry ran!
                                assertTrue(
                                    "Overlapped old Page 2 must NOT poison Gen 2 before drift retry (fetchNewPage2=$fetchNewPage2BeforeReleasingOld)",
                                    extractorRef!!.supportsPopularPage(3)
                                )
                                jsonResponse(req, streamPageJson("gen2_p2", "cur_p3_gen2", hasNextPage = true))
                            }
                            "cur_p3_gen2" -> {
                                page3AfterSeen.complete(afterCursor)
                                jsonResponse(req, streamPageJson("gen2_p3", "cur_p4_gen2", hasNextPage = true))
                            }
                            else -> error("Unexpected cursor: $afterCursor")
                        }
                    })
                    .build()

                val extractor = TwitchExtractor(httpClient = client)
                extractorRef = extractor

                // 1) Populate Gen 1 (Page 1 + Page 2)
                assertEquals(listOf("gen1_p1"), extractor.getPopularRooms(1).getOrThrow().map { it.roomId })
                assertEquals(listOf("gen1_p2"), extractor.getPopularRooms(2).getOrThrow().map { it.roomId })

                // 2) Start Page 1 refresh and pause mid-flight
                val refreshP1Deferred = async(Dispatchers.IO) { extractor.getPopularRooms(1) }
                assertTrue("Page 1 refresh never reached network", refreshPage1Entered.await(3, TimeUnit.SECONDS))

                // 3) While Page 1 refresh is paused mid-flight, start Page 2 -> reads Gen 1 cursor (cur_p2_gen1)
                val overlappedOldP2Deferred = async(Dispatchers.IO) { extractor.getPopularRooms(2) }
                assertTrue("Overlapped Page 2 never reached network", overlappedOldPage2Entered.await(3, TimeUnit.SECONDS))

                // 4) Release Page 1 refresh -> commits Gen 2 (cur_p2_gen2)
                releaseRefreshPage1.countDown()
                assertEquals(
                    listOf("gen2_p1"),
                    withTimeout(3_000L) { refreshP1Deferred.await().getOrThrow() }.map { it.roomId }
                )

                if (fetchNewPage2BeforeReleasingOld) {
                    assertEquals(listOf("gen2_p2"), extractor.getPopularRooms(2).getOrThrow().map { it.roomId })
                }

                // 5) Release overlapped old Page 2 returning hasNextPage=false -> MUST be rejected
                //    and transparently re-sync to Gen 2's cur_p2_gen2 cursor!
                releaseOverlappedOldPage2.countDown()
                assertEquals(
                    listOf("gen2_p2"),
                    withTimeout(3_000L) { overlappedOldP2Deferred.await().getOrThrow() }.map { it.roomId }
                )
                assertEquals(if (fetchNewPage2BeforeReleasingOld) 2 else 1, gen2Page2Calls.get())

                assertTrue(
                    "Overlapped old Page 2 must NOT poison Gen 2 with END_SENTINEL (fetchNewPage2=$fetchNewPage2BeforeReleasingOld)",
                    extractor.supportsPopularPage(3)
                )

                if (!fetchNewPage2BeforeReleasingOld) {
                    assertEquals(listOf("gen2_p2"), extractor.getPopularRooms(2).getOrThrow().map { it.roomId })
                }
                val page3 = extractor.getPopularRooms(3).getOrThrow()
                assertEquals(listOf("gen2_p3"), page3.map { it.roomId })
                assertEquals("cur_p3_gen2", withTimeout(2_000L) { page3AfterSeen.await() })
            }
        }

    @Test
    fun sameGenerationPage2CursorUpdateInvalidatesPausedPage3SoStaleHasNextPageFalseCannotPoisonPage4() =
        runBlocking {
            fun streamPageJson(login: String, cursor: String, hasNextPage: Boolean): String = """
                {
                  "data": {
                    "streams": {
                      "pageInfo": { "hasNextPage": $hasNextPage },
                      "edges": [
                        {
                          "cursor": "$cursor",
                          "node": {
                            "id": "id_$login",
                            "title": "Stream $login",
                            "type": "live",
                            "viewersCount": 1000,
                            "previewImageURL": "https://static-cdn.jtvnw.net/$login.jpg",
                            "broadcaster": { "id": "b_$login", "login": "$login", "displayName": "$login", "profileImageURL": "" },
                            "game": { "id": "1", "slug": "just-chatting", "name": "Just Chatting", "displayName": "Just Chatting" }
                          }
                        }
                      ]
                    }
                  }
                }
            """.trimIndent()

            val page2Calls = AtomicInteger(0)
            val cursorBCalls = AtomicInteger(0)
            val pausedPage3Entered = CountDownLatch(1)
            val releasePausedPage3 = CountDownLatch(1)
            val page4CursorSeen = CompletableDeferred<String>()
            var extractorRef: TwitchExtractor? = null

            val client = OkHttpClient.Builder()
                .addInterceptor(Interceptor { chain ->
                    val req = chain.request()
                    val bodyObj = json.parseToJsonElement(readBody(req)).jsonObject
                    val afterElem = bodyObj["variables"]!!.jsonObject["after"]
                    val afterCursor =
                        if (afterElem is JsonNull || afterElem == null) null else (afterElem as JsonPrimitive).content

                    when (afterCursor) {
                        null -> jsonResponse(req, streamPageJson("p1", "cur_p2", hasNextPage = true))
                        "cur_p2" -> {
                            val callNo = page2Calls.incrementAndGet()
                            if (callNo == 1) {
                                // First Page 2 run returns cursor A for Page 3
                                jsonResponse(req, streamPageJson("p2_first", "cursor_A", hasNextPage = true))
                            } else {
                                // Same-generation Page 2 re-run returns NEW cursor B (!= A) for Page 3!
                                jsonResponse(req, streamPageJson("p2_second", "cursor_B", hasNextPage = true))
                            }
                        }
                        "cursor_A" -> {
                            // Paused old Page 3 that fetched using superseded cursor A!
                            pausedPage3Entered.countDown()
                            assertTrue(
                                "Timed out waiting to release paused Page 3",
                                releasePausedPage3.await(5, TimeUnit.SECONDS)
                            )
                            jsonResponse(req, streamPageJson("stale_p3_a", "cur_end_a", hasNextPage = false))
                        }
                        "cursor_B" -> {
                            cursorBCalls.incrementAndGet()
                            // Verify BEFORE retry returns that stale cursor_A NEVER wrote END_SENTINEL!
                            assertTrue(
                                "Stale Page 3 using superseded cursor_A must NOT poison Page 4 before drift retry",
                                extractorRef!!.supportsPopularPage(4)
                            )
                            jsonResponse(req, streamPageJson("fresh_p3_b", "cur_p4_b", hasNextPage = true))
                        }
                        "cur_p4_b" -> {
                            page4CursorSeen.complete(afterCursor)
                            jsonResponse(req, streamPageJson("fresh_p4_b", "cur_p5_b", hasNextPage = true))
                        }
                        else -> error("Unexpected cursor: $afterCursor")
                    }
                })
                .build()

            val extractor = TwitchExtractor(httpClient = client)
            extractorRef = extractor

            // 1) Page 1 -> cur_p2, Page 2 (1st run) -> cursor_A
            assertEquals(listOf("p1"), extractor.getPopularRooms(1).getOrThrow().map { it.roomId })
            assertEquals(listOf("p2_first"), extractor.getPopularRooms(2).getOrThrow().map { it.roomId })

            // 2) Start Page 3 using cursor_A and pause mid-flight
            val pausedPage3Deferred = async(Dispatchers.IO) { extractor.getPopularRooms(3) }
            assertTrue("Paused Page 3 never reached network", pausedPage3Entered.await(3, TimeUnit.SECONDS))

            // 3) Same-generation Page 2 re-runs and updates Page 3's cursor from cursor_A to cursor_B!
            assertEquals(listOf("p2_second"), extractor.getPopularRooms(2).getOrThrow().map { it.roomId })

            // 4) Release paused old Page 3 returning hasNextPage=false -> MUST be rejected (entryCursor A != B)
            //    and transparently re-sync to cursor_B!
            releasePausedPage3.countDown()
            assertEquals(
                listOf("fresh_p3_b"),
                withTimeout(3_000L) { pausedPage3Deferred.await().getOrThrow() }.map { it.roomId }
            )
            assertEquals(1, cursorBCalls.get())

            // Page 4 must remain supported (NOT poisoned with END_SENTINEL by stale Page 3!)
            assertTrue(
                "Stale Page 3 using superseded cursor_A must NOT write END_SENTINEL for Page 4",
                extractor.supportsPopularPage(4)
            )
            assertEquals(listOf("fresh_p3_b"), extractor.getPopularRooms(3).getOrThrow().map { it.roomId })
            assertEquals(listOf("fresh_p4_b"), extractor.getPopularRooms(4).getOrThrow().map { it.roomId })
            assertEquals("cur_p4_b", withTimeout(2_000L) { page4CursorSeen.await() })
        }

    @Test
    fun evictedOrClearedCategoryCacheTokenCannotOverwriteRecreatedCategoryCacheInstance() =
        runBlocking {
            fun categoryPageJson(slug: String, login: String, cursor: String, hasNextPage: Boolean): String = """
                {
                  "data": {
                    "game": {
                      "id": "g_$slug",
                      "slug": "$slug",
                      "name": "$slug",
                      "displayName": "$slug",
                      "streams": {
                        "pageInfo": { "hasNextPage": $hasNextPage },
                        "edges": [
                          {
                            "cursor": "$cursor",
                            "node": {
                              "id": "id_$login",
                              "title": "Stream $login",
                              "type": "live",
                              "viewersCount": 1000,
                              "previewImageURL": "https://static-cdn.jtvnw.net/$login.jpg",
                              "broadcaster": { "id": "b_$login", "login": "$login", "displayName": "$login", "profileImageURL": "" },
                              "game": { "id": "g_$slug", "slug": "$slug", "name": "$slug", "displayName": "$slug" }
                            }
                          }
                        ]
                      }
                    }
                  }
                }
            """.trimIndent()

            for (evictionMode in listOf("clearMemoryCaches", "lruEviction")) {
                val lolPage1Calls = AtomicInteger(0)
                val oldLolPage1Entered = CountDownLatch(1)
                val releaseOldLolPage1 = CountDownLatch(1)
                val lolPage2CursorSeen = CompletableDeferred<String>()

                val client = OkHttpClient.Builder()
                    .addInterceptor(Interceptor { chain ->
                        val req = chain.request()
                        val vars = json.parseToJsonElement(readBody(req)).jsonObject["variables"]!!.jsonObject
                        val slug = (vars["slug"] as JsonPrimitive).content
                        val afterElem = vars["after"]
                        val afterCursor =
                            if (afterElem is JsonNull || afterElem == null) null else (afterElem as JsonPrimitive).content

                        if (slug == "lol") {
                            when (afterCursor) {
                                null -> {
                                    val callNo = lolPage1Calls.incrementAndGet()
                                    if (callNo == 1) {
                                        // Pause old Page 1 from original cache instance!
                                        oldLolPage1Entered.countDown()
                                        assertTrue(
                                            "Timed out waiting to release old lol Page 1 ($evictionMode)",
                                            releaseOldLolPage1.await(5, TimeUnit.SECONDS)
                                        )
                                        jsonResponse(
                                            req,
                                            categoryPageJson("lol", "stale_lol_p1", "cur_stale_end", hasNextPage = false)
                                        )
                                    } else {
                                        // Fresh Page 1 on recreated cache instance!
                                        jsonResponse(
                                            req,
                                            categoryPageJson("lol", "fresh_lol_p1", "cur_lol_p2_fresh", hasNextPage = true)
                                        )
                                    }
                                }
                                "cur_lol_p2_fresh" -> {
                                    lolPage2CursorSeen.complete(afterCursor)
                                    jsonResponse(
                                        req,
                                        categoryPageJson("lol", "fresh_lol_p2", "cur_lol_p3_fresh", hasNextPage = true)
                                    )
                                }
                                else -> error("Unexpected lol cursor: $afterCursor ($evictionMode)")
                            }
                        } else {
                            // Other categories used to trigger removeEldestEntry LRU eviction (> 8 slugs)
                            jsonResponse(
                                req,
                                categoryPageJson(slug, "${slug}_p1", "cur_${slug}_p2", hasNextPage = true)
                            )
                        }
                    })
                    .build()

                val extractor = TwitchExtractor(httpClient = client)
                val lolCategory = LiveCategory(
                    platform = Platform.TWITCH,
                    id = "lol",
                    parentId = "twitch_top",
                    name = "League of Legends",
                    parentName = "热门品类"
                )

                // 1) Start old Page 1 for "lol" and pause mid-flight
                val oldLolDeferred = async(Dispatchers.IO) { extractor.getCategoryRooms(lolCategory, page = 1) }
                assertTrue("Old lol Page 1 never reached network ($evictionMode)", oldLolPage1Entered.await(3, TimeUnit.SECONDS))

                // 2) Evict or clear "lol"'s BoundedPageCursorCache
                if (evictionMode == "clearMemoryCaches") {
                    extractor.clearMemoryCaches()
                } else {
                    for (idx in 1..10) {
                        val otherCat = LiveCategory(
                            platform = Platform.TWITCH,
                            id = "other_cat_$idx",
                            parentId = "twitch_top",
                            name = "Other $idx",
                            parentName = "热门品类"
                        )
                        assertEquals(
                            listOf("other_cat_${idx}_p1"),
                            extractor.getCategoryRooms(otherCat, page = 1).getOrThrow().map { it.roomId }
                        )
                    }
                }

                // 3) Recreate "lol"'s cache instance with fresh Page 1 -> caches cur_lol_p2_fresh
                assertEquals(
                    listOf("fresh_lol_p1"),
                    extractor.getCategoryRooms(lolCategory, page = 1).getOrThrow().map { it.roomId }
                )

                // 4) Release old paused "lol" Page 1 returning hasNextPage=false -> MUST be rejected by cacheInstanceId!
                releaseOldLolPage1.countDown()
                assertEquals(
                    listOf("stale_lol_p1"),
                    withTimeout(3_000L) { oldLolDeferred.await().getOrThrow() }.map { it.roomId }
                )

                // 5) "lol" Page 2 must STILL use cur_lol_p2_fresh (NOT poisoned with END_SENTINEL!)
                val lolPage2 = extractor.getCategoryRooms(lolCategory, page = 2).getOrThrow()
                assertEquals(
                    "Stale token from evicted/cleared cache must not poison recreated cache ($evictionMode)",
                    listOf("fresh_lol_p2"),
                    lolPage2.map { it.roomId }
                )
                assertEquals("cur_lol_p2_fresh", withTimeout(2_000L) { lolPage2CursorSeen.await() })
            }
        }

    @Test
    fun upstreamPageMemberChangeWithSameEndCursorRededupesInFlightPage3FreshlyAndBlocksStaleEndSentinel() =
        runBlocking {
            fun multiRoomPageJson(logins: List<String>, endCursor: String, hasNextPage: Boolean): String {
                val edgesJson = logins.mapIndexed { idx, login ->
                    val edgeCursor = if (idx == logins.lastIndex) endCursor else "mid_${login}_$idx"
                    """
                    {
                      "cursor": "$edgeCursor",
                      "node": {
                        "id": "id_$login",
                        "title": "Stream $login",
                        "type": "live",
                        "viewersCount": ${2000 - idx * 10},
                        "previewImageURL": "https://static-cdn.jtvnw.net/$login.jpg",
                        "broadcaster": { "id": "b_$login", "login": "$login", "displayName": "$login", "profileImageURL": "" },
                        "game": { "id": "1", "slug": "just-chatting", "name": "Just Chatting", "displayName": "Just Chatting" }
                      }
                    }
                    """.trimIndent()
                }.joinToString(",")
                return """
                    {
                      "data": {
                        "streams": {
                          "pageInfo": { "hasNextPage": $hasNextPage },
                          "edges": [$edgesJson]
                        }
                      }
                    }
                """.trimIndent()
            }

            // 1) Exact Codex Round 7 Repro:
            //    Page 2 initially commits [r1, r2] with cursor C2.
            //    Page 3 starts (raw response will be [r1, r3, r5] with hasNextPage = false) and pauses mid-flight.
            //    Page 2 re-runs and commits [r3, r4] with the EXACT SAME cursor C2!
            //    Release paused Page 3 -> MUST return [r1, r5] (no duplicate r3, no missing r1)
            //    AND MUST NOT poison supportsPopularPage(4) with stale END_SENTINEL!
            val page2Calls = AtomicInteger(0)
            val page3Calls = AtomicInteger(0)
            val pausedPage3Entered = CountDownLatch(1)
            val releasePausedPage3 = CountDownLatch(1)
            val page4CursorSeen = CompletableDeferred<String>()

            val client = OkHttpClient.Builder()
                .addInterceptor(Interceptor { chain ->
                    val req = chain.request()
                    val vars = json.parseToJsonElement(readBody(req)).jsonObject["variables"]!!.jsonObject
                    val afterElem = vars["after"]
                    val afterCursor =
                        if (afterElem is JsonNull || afterElem == null) null else (afterElem as JsonPrimitive).content

                    when (afterCursor) {
                        null -> jsonResponse(req, multiRoomPageJson(listOf("r0"), endCursor = "C1", hasNextPage = true))
                        "C1" -> {
                            if (page2Calls.incrementAndGet() == 1) {
                                // Initial Page 2: [r1, r2], cursor C2
                                jsonResponse(req, multiRoomPageJson(listOf("r1", "r2"), endCursor = "C2", hasNextPage = true))
                            } else {
                                // Re-run Page 2: [r3, r4], EXACT SAME end cursor C2!
                                jsonResponse(req, multiRoomPageJson(listOf("r3", "r4"), endCursor = "C2", hasNextPage = true))
                            }
                        }
                        "C2" -> {
                            if (page3Calls.incrementAndGet() == 1) {
                                // Paused Page 3 returning [r1, r3, r5] with hasNextPage = false
                                pausedPage3Entered.countDown()
                                assertTrue(
                                    "Timed out waiting to release paused Page 3",
                                    releasePausedPage3.await(5, TimeUnit.SECONDS)
                                )
                                jsonResponse(req, multiRoomPageJson(listOf("r1", "r3", "r5"), endCursor = "C3_stale", hasNextPage = false))
                            } else {
                                // Fresh follow-up Page 3 after paused Page 3 completed
                                jsonResponse(req, multiRoomPageJson(listOf("r1", "r3", "r5"), endCursor = "C3_fresh", hasNextPage = true))
                            }
                        }
                        "C3_fresh" -> {
                            page4CursorSeen.complete(afterCursor)
                            jsonResponse(req, multiRoomPageJson(listOf("r6"), endCursor = "C4", hasNextPage = true))
                        }
                        else -> error("Unexpected cursor: $afterCursor")
                    }
                })
                .build()

            val extractor = TwitchExtractor(httpClient = client)

            // Populate Page 1 -> C1, Page 2 (1st run) -> [r1, r2], C2
            assertEquals(listOf("r0"), extractor.getPopularRooms(1).getOrThrow().map { it.roomId })
            assertEquals(listOf("r1", "r2"), extractor.getPopularRooms(2).getOrThrow().map { it.roomId })

            // Start Page 3 (capturing old Page 2 = {r1, r2}) and pause mid-flight
            val pausedPage3Deferred = async(Dispatchers.IO) { extractor.getPopularRooms(3) }
            assertTrue("Paused Page 3 never reached network", pausedPage3Entered.await(3, TimeUnit.SECONDS))

            // Page 2 re-runs and commits [r3, r4] with the EXACT SAME cursor C2
            assertEquals(listOf("r3", "r4"), extractor.getPopularRooms(2).getOrThrow().map { it.roomId })

            // Release paused Page 3 -> must deduplicate freshly against Page 2's NEW {r3, r4} -> [r1, r5]!
            releasePausedPage3.countDown()
            val pausedPage3Rooms = withTimeout(3_000L) { pausedPage3Deferred.await().getOrThrow() }.map { it.roomId }
            assertEquals(
                "In-flight Page 3 must freshly dedup against updated Page 2 {r3, r4} -> [r1, r5] (no duplicate r3, no missing r1)",
                listOf("r1", "r5"),
                pausedPage3Rooms
            )
            assertEquals(
                "Same-cursor Page 2 member change must NOT issue any extra network retry",
                1,
                page3Calls.get()
            )

            // Paused stale Page 3 (hasNextPage=false) must NOT have poisoned supportsPopularPage(4) with END_SENTINEL!
            assertTrue(
                "Stale Page 3 invalidated by Page 2 member change must NOT poison supportsPopularPage(4)",
                extractor.supportsPopularPage(4)
            )

            // Fresh Page 3 and Page 4 continue normally using C2 -> C3_fresh
            assertEquals(listOf("r1", "r5"), extractor.getPopularRooms(3).getOrThrow().map { it.roomId })
            assertEquals(listOf("r6"), extractor.getPopularRooms(4).getOrThrow().map { it.roomId })
            assertEquals("C3_fresh", withTimeout(2_000L) { page4CursorSeen.await() })

            // 2) Same invariant when Page 1 changes members [r1, r2] -> [r3, r4] with the SAME end cursor C1 while Page 2 is paused!
            val p1Calls = AtomicInteger(0)
            val p2Calls = AtomicInteger(0)
            val p2Entered = CountDownLatch(1)
            val releaseP2 = CountDownLatch(1)
            val clientP1SameCursor = OkHttpClient.Builder()
                .addInterceptor(Interceptor { chain ->
                    val req = chain.request()
                    val vars = json.parseToJsonElement(readBody(req)).jsonObject["variables"]!!.jsonObject
                    val afterElem = vars["after"]
                    val afterCursor =
                        if (afterElem is JsonNull || afterElem == null) null else (afterElem as JsonPrimitive).content
                    when (afterCursor) {
                        null -> {
                            if (p1Calls.incrementAndGet() == 1) {
                                jsonResponse(req, multiRoomPageJson(listOf("r1", "r2"), endCursor = "C1", hasNextPage = true))
                            } else {
                                jsonResponse(req, multiRoomPageJson(listOf("r3", "r4"), endCursor = "C1", hasNextPage = true))
                            }
                        }
                        "C1" -> {
                            p2Calls.incrementAndGet()
                            p2Entered.countDown()
                            assertTrue(releaseP2.await(5, TimeUnit.SECONDS))
                            jsonResponse(req, multiRoomPageJson(listOf("r1", "r3", "r5"), endCursor = "C2", hasNextPage = false))
                        }
                        else -> error("Unexpected cursor: $afterCursor")
                    }
                })
                .build()

            val p1Extractor = TwitchExtractor(httpClient = clientP1SameCursor)
            assertEquals(listOf("r1", "r2"), p1Extractor.getPopularRooms(1).getOrThrow().map { it.roomId })
            val pausedP2 = async(Dispatchers.IO) { p1Extractor.getPopularRooms(2) }
            assertTrue(p2Entered.await(3, TimeUnit.SECONDS))
            assertEquals(listOf("r3", "r4"), p1Extractor.getPopularRooms(1).getOrThrow().map { it.roomId })
            releaseP2.countDown()
            assertEquals(
                listOf("r1", "r5"),
                withTimeout(3_000L) { pausedP2.await().getOrThrow() }.map { it.roomId }
            )
            assertEquals(
                "Same-cursor Page 1 member change must NOT issue any extra network retry",
                1,
                p2Calls.get()
            )
            assertTrue("Stale Page 2 must not poison supportsPopularPage(3)", p1Extractor.supportsPopularPage(3))
        }

    @Test
    fun sameGenerationEntryCursorDriftRetriesWithNewCursorAndHandlesEndSentinelWithoutMismatchedDedup() =
        runBlocking {
            fun multiRoomPageJson(logins: List<String>, endCursor: String, hasNextPage: Boolean): String {
                val edgesJson = logins.mapIndexed { idx, login ->
                    val edgeCursor = if (idx == logins.lastIndex) endCursor else "mid_${login}_$idx"
                    """
                    {
                      "cursor": "$edgeCursor",
                      "node": {
                        "id": "id_$login",
                        "title": "Stream $login",
                        "type": "live",
                        "viewersCount": ${2000 - idx * 10},
                        "previewImageURL": "https://static-cdn.jtvnw.net/$login.jpg",
                        "broadcaster": { "id": "b_$login", "login": "$login", "displayName": "$login", "profileImageURL": "" },
                        "game": { "id": "1", "slug": "just-chatting", "name": "Just Chatting", "displayName": "Just Chatting" }
                      }
                    }
                    """.trimIndent()
                }.joinToString(",")
                return """
                    {
                      "data": {
                        "streams": {
                          "pageInfo": { "hasNextPage": $hasNextPage },
                          "edges": [$edgesJson]
                        }
                      }
                    }
                """.trimIndent()
            }

            // 1) Exact Codex Round 8 #17A Repro:
            //    Page 2 starts as [A] / C2 (Gen 1).
            //    Page 3 starts with C2 (previousPageLogins={A}) and pauses mid-flight; its response is [B, C], hasNextPage=false.
            //    Page 2 updates in the SAME generation to [B] / C2'.
            //    Release paused Page 3 -> MUST NOT commit stale END_SENTINEL, MUST NOT dedup [B, C] against [B] -> [C],
            //    MUST transparently retry with C2' returning [B, D, E] deduped against [B] -> [D, E],
            //    and keep supportsPopularPage(4) == true!
            val page2Calls = AtomicInteger(0)
            val c2PrimeCalls = AtomicInteger(0)
            val pausedPage3Entered = CountDownLatch(1)
            val releasePausedPage3 = CountDownLatch(1)
            val page4CursorSeen = CompletableDeferred<String>()
            var extractorRef: TwitchExtractor? = null

            val client = OkHttpClient.Builder()
                .addInterceptor(Interceptor { chain ->
                    val req = chain.request()
                    val vars = json.parseToJsonElement(readBody(req)).jsonObject["variables"]!!.jsonObject
                    val afterElem = vars["after"]
                    val afterCursor =
                        if (afterElem is JsonNull || afterElem == null) null else (afterElem as JsonPrimitive).content

                    when (afterCursor) {
                        null -> jsonResponse(req, multiRoomPageJson(listOf("p1"), endCursor = "C1", hasNextPage = true))
                        "C1" -> {
                            if (page2Calls.incrementAndGet() == 1) {
                                jsonResponse(req, multiRoomPageJson(listOf("room_a"), endCursor = "C2", hasNextPage = true))
                            } else {
                                jsonResponse(req, multiRoomPageJson(listOf("room_b"), endCursor = "C2_prime", hasNextPage = true))
                            }
                        }
                        "C2" -> {
                            pausedPage3Entered.countDown()
                            assertTrue("Timed out waiting to release paused Page 3", releasePausedPage3.await(5, TimeUnit.SECONDS))
                            jsonResponse(req, multiRoomPageJson(listOf("room_b", "room_c"), endCursor = "C3_stale", hasNextPage = false))
                        }
                        "C2_prime" -> {
                            c2PrimeCalls.incrementAndGet()
                            // Prove BEFORE C2_prime commits that stale C2's hasNextPage=false NEVER wrote END_SENTINEL!
                            assertTrue(
                                "Stale C2 response with hasNextPage=false must NOT poison supportsPopularPage(4)",
                                extractorRef!!.supportsPopularPage(4)
                            )
                            jsonResponse(
                                req,
                                multiRoomPageJson(listOf("room_b", "room_d", "room_e"), endCursor = "C3_prime", hasNextPage = true)
                            )
                        }
                        "C3_prime" -> {
                            page4CursorSeen.complete(afterCursor)
                            jsonResponse(req, multiRoomPageJson(listOf("room_f"), endCursor = "C4_prime", hasNextPage = true))
                        }
                        else -> error("Unexpected cursor: $afterCursor")
                    }
                })
                .build()

            val extractor = TwitchExtractor(httpClient = client)
            extractorRef = extractor

            assertEquals(listOf("p1"), extractor.getPopularRooms(1).getOrThrow().map { it.roomId })
            assertEquals(listOf("room_a"), extractor.getPopularRooms(2).getOrThrow().map { it.roomId })

            val pausedPage3Deferred = async(Dispatchers.IO) { extractor.getPopularRooms(3) }
            assertTrue("Paused Page 3 never reached network", pausedPage3Entered.await(3, TimeUnit.SECONDS))

            // Same-generation Page 2 updates [room_a]/C2 -> [room_b]/C2_prime
            assertEquals(listOf("room_b"), extractor.getPopularRooms(2).getOrThrow().map { it.roomId })

            // Release paused Page 3 (C2) -> must retry with C2_prime and dedup [room_b, room_d, room_e] against [room_b] -> [room_d, room_e]
            releasePausedPage3.countDown()
            val page3Rooms = withTimeout(3_000L) { pausedPage3Deferred.await().getOrThrow() }.map { it.roomId }
            assertEquals(
                "Paused Page 3 must retry using C2_prime and return [room_d, room_e] instead of corrupted [room_c]",
                listOf("room_d", "room_e"),
                page3Rooms
            )
            assertEquals(1, c2PrimeCalls.get())
            assertTrue("supportsPopularPage(4) must remain true after C2_prime retry", extractor.supportsPopularPage(4))
            assertEquals(listOf("room_f"), extractor.getPopularRooms(4).getOrThrow().map { it.roomId })
            assertEquals("C3_prime", withTimeout(2_000L) { page4CursorSeen.await() })

            // 2) Sub-case: Page 2 updates [room_a]/C2 -> [room_b]/hasNextPage=false (END_SENTINEL) while Page 3 (C2) is paused.
            //    Paused Page 3 sees ReachedEnd on retry and returns emptyList() (NEVER stale [room_b, room_c] or [room_c])!
            val endPage2Calls = AtomicInteger(0)
            val endPage3Calls = AtomicInteger(0)
            val endPausedP3Entered = CountDownLatch(1)
            val releaseEndPausedP3 = CountDownLatch(1)

            val endClient = OkHttpClient.Builder()
                .addInterceptor(Interceptor { chain ->
                    val req = chain.request()
                    val vars = json.parseToJsonElement(readBody(req)).jsonObject["variables"]!!.jsonObject
                    val afterElem = vars["after"]
                    val afterCursor =
                        if (afterElem is JsonNull || afterElem == null) null else (afterElem as JsonPrimitive).content

                    when (afterCursor) {
                        null -> jsonResponse(req, multiRoomPageJson(listOf("p1"), endCursor = "C1", hasNextPage = true))
                        "C1" -> {
                            if (endPage2Calls.incrementAndGet() == 1) {
                                jsonResponse(req, multiRoomPageJson(listOf("room_a"), endCursor = "C2", hasNextPage = true))
                            } else {
                                jsonResponse(req, multiRoomPageJson(listOf("room_b"), endCursor = "C2_end", hasNextPage = false))
                            }
                        }
                        "C2" -> {
                            endPage3Calls.incrementAndGet()
                            endPausedP3Entered.countDown()
                            assertTrue(releaseEndPausedP3.await(5, TimeUnit.SECONDS))
                            jsonResponse(req, multiRoomPageJson(listOf("room_b", "room_c"), endCursor = "C3_stale", hasNextPage = true))
                        }
                        else -> error("Unexpected cursor in END_SENTINEL sub-case: $afterCursor")
                    }
                })
                .build()

            val endExtractor = TwitchExtractor(httpClient = endClient)
            assertEquals(listOf("p1"), endExtractor.getPopularRooms(1).getOrThrow().map { it.roomId })
            assertEquals(listOf("room_a"), endExtractor.getPopularRooms(2).getOrThrow().map { it.roomId })

            val endPausedP3 = async(Dispatchers.IO) { endExtractor.getPopularRooms(3) }
            assertTrue(endPausedP3Entered.await(3, TimeUnit.SECONDS))

            // Page 2 ends the feed with hasNextPage=false -> writes END_SENTINEL for Page 3
            assertEquals(listOf("room_b"), endExtractor.getPopularRooms(2).getOrThrow().map { it.roomId })
            assertFalse(endExtractor.supportsPopularPage(3))

            releaseEndPausedP3.countDown()
            val endPage3Rooms = withTimeout(3_000L) { endPausedP3.await().getOrThrow() }
            assertTrue(
                "Paused Page 3 must see ReachedEnd on retry and return emptyList() instead of stale [room_b, room_c] or [room_c]",
                endPage3Rooms.isEmpty()
            )
            assertEquals(1, endPage3Calls.get())
            assertFalse(endExtractor.supportsPopularPage(3))
            assertFalse(endExtractor.supportsPopularPage(4))
        }

    @Test
    fun continuousEntryCursorDriftExhaustsRetryBudgetWithIoExceptionAndColdWalkDriftRetriesCleanly() =
        runBlocking {
            fun multiRoomPageJson(logins: List<String>, endCursor: String, hasNextPage: Boolean): String {
                val edgesJson = logins.mapIndexed { idx, login ->
                    val edgeCursor = if (idx == logins.lastIndex) endCursor else "mid_${login}_$idx"
                    """
                    {
                      "cursor": "$edgeCursor",
                      "node": {
                        "id": "id_$login",
                        "title": "Stream $login",
                        "type": "live",
                        "viewersCount": ${2000 - idx * 10},
                        "previewImageURL": "https://static-cdn.jtvnw.net/$login.jpg",
                        "broadcaster": { "id": "b_$login", "login": "$login", "displayName": "$login", "profileImageURL": "" },
                        "game": { "id": "1", "slug": "just-chatting", "name": "Just Chatting", "displayName": "Just Chatting" }
                      }
                    }
                    """.trimIndent()
                }.joinToString(",")
                return """
                    {
                      "data": {
                        "streams": {
                          "pageInfo": { "hasNextPage": $hasNextPage },
                          "edges": [$edgesJson]
                        }
                      }
                    }
                """.trimIndent()
            }

            // 1) Continuous cursor drift across all 3 attempts (initial + MAX_CURSOR_DRIFT_RETRIES = 2) ->
            //    MUST return Result.failure(IOException) and NEVER silently return corrupted [c_stale]!
            val page2Gen = AtomicInteger(0)
            val attemptEntered = Array(3) { CountDownLatch(1) }
            val attemptRelease = Array(3) { CountDownLatch(1) }
            val observedPage3Cursors = CopyOnWriteArrayList<String>()

            val driftClient = OkHttpClient.Builder()
                .addInterceptor(Interceptor { chain ->
                    val req = chain.request()
                    val vars = json.parseToJsonElement(readBody(req)).jsonObject["variables"]!!.jsonObject
                    val afterElem = vars["after"]
                    val afterCursor =
                        if (afterElem is JsonNull || afterElem == null) null else (afterElem as JsonPrimitive).content

                    when (afterCursor) {
                        null -> jsonResponse(req, multiRoomPageJson(listOf("p1"), endCursor = "C1", hasNextPage = true))
                        "C1" -> {
                            val idx = page2Gen.getAndIncrement()
                            jsonResponse(req, multiRoomPageJson(listOf("room_a_$idx"), endCursor = "C2_$idx", hasNextPage = true))
                        }
                        "C2_0", "C2_1", "C2_2" -> {
                            val attemptIdx = afterCursor.substringAfter("C2_").toInt()
                            observedPage3Cursors.add(afterCursor)
                            attemptEntered[attemptIdx].countDown()
                            assertTrue(
                                "Timed out waiting to release drift attempt $attemptIdx",
                                attemptRelease[attemptIdx].await(5, TimeUnit.SECONDS)
                            )
                            jsonResponse(
                                req,
                                multiRoomPageJson(listOf("room_a_${attemptIdx + 1}", "c_stale"), endCursor = "C3_stale", hasNextPage = false)
                            )
                        }
                        else -> error("Unexpected cursor during continuous drift test: $afterCursor")
                    }
                })
                .build()

            val driftExtractor = TwitchExtractor(httpClient = driftClient)
            assertEquals(listOf("p1"), driftExtractor.getPopularRooms(1).getOrThrow().map { it.roomId })
            assertEquals(listOf("room_a_0"), driftExtractor.getPopularRooms(2).getOrThrow().map { it.roomId })

            val driftingPage3 = async(Dispatchers.IO) { driftExtractor.getPopularRooms(3) }
            for (attemptIdx in 0..2) {
                assertTrue("Drift attempt $attemptIdx never started", attemptEntered[attemptIdx].await(3, TimeUnit.SECONDS))
                // Drift Page 2's cursor C2_attemptIdx -> C2_(attemptIdx+1) while Page 3 is in flight!
                assertEquals(listOf("room_a_${attemptIdx + 1}"), driftExtractor.getPopularRooms(2).getOrThrow().map { it.roomId })
                attemptRelease[attemptIdx].countDown()
            }

            val driftResult = withTimeout(3_000L) { driftingPage3.await() }
            assertTrue(
                "Continuous drift past retry budget must fail with IOException instead of returning corrupted rooms",
                driftResult.exceptionOrNull() is IOException
            )
            assertEquals(listOf("C2_0", "C2_1", "C2_2"), observedPage3Cursors.toList())
            assertTrue("Drifted stale responses must never poison supportsPopularPage(4)", driftExtractor.supportsPopularPage(4))

            // 2) ColdWalk step drift: Page 4 walk starts at Page 3 (C2), pauses while Page 2 updates to [room_b]/C2_prime,
            //    then restarts cleanly from C2_prime -> C3_prime -> returns Page 4 [room_g]!
            val walkPage2Calls = AtomicInteger(0)
            val walkStep3Entered = CountDownLatch(1)
            val releaseWalkStep3 = CountDownLatch(1)

            val walkClient = OkHttpClient.Builder()
                .addInterceptor(Interceptor { chain ->
                    val req = chain.request()
                    val vars = json.parseToJsonElement(readBody(req)).jsonObject["variables"]!!.jsonObject
                    val afterElem = vars["after"]
                    val afterCursor =
                        if (afterElem is JsonNull || afterElem == null) null else (afterElem as JsonPrimitive).content

                    when (afterCursor) {
                        null -> jsonResponse(req, multiRoomPageJson(listOf("p1"), endCursor = "C1", hasNextPage = true))
                        "C1" -> {
                            if (walkPage2Calls.incrementAndGet() == 1) {
                                jsonResponse(req, multiRoomPageJson(listOf("room_a"), endCursor = "C2", hasNextPage = true))
                            } else {
                                jsonResponse(req, multiRoomPageJson(listOf("room_b"), endCursor = "C2_prime", hasNextPage = true))
                            }
                        }
                        "C2" -> {
                            walkStep3Entered.countDown()
                            assertTrue(releaseWalkStep3.await(5, TimeUnit.SECONDS))
                            jsonResponse(req, multiRoomPageJson(listOf("room_b", "room_c"), endCursor = "C3_stale", hasNextPage = false))
                        }
                        "C2_prime" -> {
                            jsonResponse(req, multiRoomPageJson(listOf("room_b", "room_d"), endCursor = "C3_prime", hasNextPage = true))
                        }
                        "C3_prime" -> {
                            jsonResponse(req, multiRoomPageJson(listOf("room_d", "room_g"), endCursor = "C4_prime", hasNextPage = true))
                        }
                        else -> error("Unexpected cursor in ColdWalk drift test: $afterCursor")
                    }
                })
                .build()

            val walkExtractor = TwitchExtractor(httpClient = walkClient)
            assertEquals(listOf("p1"), walkExtractor.getPopularRooms(1).getOrThrow().map { it.roomId })
            assertEquals(listOf("room_a"), walkExtractor.getPopularRooms(2).getOrThrow().map { it.roomId })

            val coldWalkPage4 = async(Dispatchers.IO) { walkExtractor.getPopularRooms(4) }
            assertTrue("ColdWalk step 3 never reached network", walkStep3Entered.await(3, TimeUnit.SECONDS))

            // Update Page 2 to [room_b]/C2_prime while ColdWalk step 3 is paused on C2
            assertEquals(listOf("room_b"), walkExtractor.getPopularRooms(2).getOrThrow().map { it.roomId })
            releaseWalkStep3.countDown()

            val page4Rooms = withTimeout(3_000L) { coldWalkPage4.await().getOrThrow() }.map { it.roomId }
            assertEquals(
                "ColdWalk must retry cleanly from C2_prime -> C3_prime and return fresh Page 4 [room_g]",
                listOf("room_g"),
                page4Rooms
            )
            assertTrue(walkExtractor.supportsPopularPage(5))
        }

    @Test
    fun coldStartDirectPage3WalksPastDedupEmptyIntermediatePageWithHasNextPageTrueForPopularAndCategory() =
        runBlocking {
            fun popularPageJson(logins: List<String>, endCursor: String, hasNextPage: Boolean): String {
                val edgesJson = logins.mapIndexed { idx, login ->
                    val edgeCursor = if (idx == logins.lastIndex) endCursor else "mid_${login}_$idx"
                    """
                    {
                      "cursor": "$edgeCursor",
                      "node": {
                        "id": "id_$login",
                        "title": "Stream $login",
                        "type": "live",
                        "viewersCount": ${2000 - idx * 10},
                        "previewImageURL": "https://static-cdn.jtvnw.net/$login.jpg",
                        "broadcaster": { "id": "b_$login", "login": "$login", "displayName": "$login", "profileImageURL": "" },
                        "game": { "id": "1", "slug": "just-chatting", "name": "Just Chatting", "displayName": "Just Chatting" }
                      }
                    }
                    """.trimIndent()
                }.joinToString(",")
                return """
                    {
                      "data": {
                        "streams": {
                          "pageInfo": { "hasNextPage": $hasNextPage },
                          "edges": [$edgesJson]
                        }
                      }
                    }
                """.trimIndent()
            }

            fun categoryPageJson(slug: String, logins: List<String>, endCursor: String, hasNextPage: Boolean): String {
                val edgesJson = logins.mapIndexed { idx, login ->
                    val edgeCursor = if (idx == logins.lastIndex) endCursor else "mid_${login}_$idx"
                    """
                    {
                      "cursor": "$edgeCursor",
                      "node": {
                        "id": "id_$login",
                        "title": "Stream $login",
                        "type": "live",
                        "viewersCount": ${2000 - idx * 10},
                        "previewImageURL": "https://static-cdn.jtvnw.net/$login.jpg",
                        "broadcaster": { "id": "b_$login", "login": "$login", "displayName": "$login", "profileImageURL": "" },
                        "game": { "id": "g_$slug", "slug": "$slug", "name": "$slug", "displayName": "$slug" }
                      }
                    }
                    """.trimIndent()
                }.joinToString(",")
                return """
                    {
                      "data": {
                        "game": {
                          "id": "g_$slug",
                          "slug": "$slug",
                          "name": "$slug",
                          "displayName": "$slug",
                          "streams": {
                            "pageInfo": { "hasNextPage": $hasNextPage },
                            "edges": [$edgesJson]
                          }
                        }
                      }
                    }
                """.trimIndent()
            }

            // 1) Exact Codex Round 8 #17B Repro — Popular streams cold-start direct Page 3:
            //    Page 1: [same_streamer] (C1, hasNextPage=true)
            //    Page 2: [same_streamer] (C2, hasNextPage=true -> dedups to emptyList()!)
            //    Page 3: [page3_streamer] (C3, hasNextPage=true)
            //    FIRST cold call to getPopularRooms(3) MUST issue all 3 page requests and return [page3_streamer]!
            val popCursors = CopyOnWriteArrayList<String>()
            val popClient = OkHttpClient.Builder()
                .addInterceptor(Interceptor { chain ->
                    val req = chain.request()
                    val vars = json.parseToJsonElement(readBody(req)).jsonObject["variables"]!!.jsonObject
                    val afterElem = vars["after"]
                    val afterCursor =
                        if (afterElem is JsonNull || afterElem == null) null else (afterElem as JsonPrimitive).content
                    popCursors.add(afterCursor ?: "<null>")
                    when (afterCursor) {
                        null -> jsonResponse(req, popularPageJson(listOf("same_streamer"), endCursor = "C1", hasNextPage = true))
                        "C1" -> jsonResponse(req, popularPageJson(listOf("same_streamer"), endCursor = "C2", hasNextPage = true))
                        "C2" -> jsonResponse(req, popularPageJson(listOf("page3_streamer"), endCursor = "C3", hasNextPage = true))
                        else -> error("Unexpected popular cursor: $afterCursor")
                    }
                })
                .build()

            val popExtractor = TwitchExtractor(httpClient = popClient)
            val popPage3 = popExtractor.getPopularRooms(3).getOrThrow()
            assertEquals(
                "Cold-start getPopularRooms(3) must walk past dedup-empty Page 2 when hasNextPage=true and cursor advances",
                listOf("page3_streamer"),
                popPage3.map { it.roomId }
            )
            assertEquals(listOf("<null>", "C1", "C2"), popCursors.toList())
            assertTrue(popExtractor.supportsPopularPage(4))

            // 2) Exact Codex Round 8 #17B Repro — Category streams cold-start direct Page 3:
            //    Also include same_streamer on Page 3 to verify raw Page 2 pageLogins still dedups Page 3!
            val catCursors = CopyOnWriteArrayList<String>()
            val catClient = OkHttpClient.Builder()
                .addInterceptor(Interceptor { chain ->
                    val req = chain.request()
                    val vars = json.parseToJsonElement(readBody(req)).jsonObject["variables"]!!.jsonObject
                    val slug = (vars["slug"] as JsonPrimitive).content
                    val afterElem = vars["after"]
                    val afterCursor =
                        if (afterElem is JsonNull || afterElem == null) null else (afterElem as JsonPrimitive).content
                    catCursors.add(afterCursor ?: "<null>")
                    when (afterCursor) {
                        null -> jsonResponse(req, categoryPageJson(slug, listOf("same_streamer"), endCursor = "C1", hasNextPage = true))
                        "C1" -> jsonResponse(req, categoryPageJson(slug, listOf("same_streamer"), endCursor = "C2", hasNextPage = true))
                        "C2" -> jsonResponse(
                            req,
                            categoryPageJson(slug, listOf("same_streamer", "cat_page3_streamer"), endCursor = "C3", hasNextPage = true)
                        )
                        else -> error("Unexpected category cursor: $afterCursor")
                    }
                })
                .build()

            val catExtractor = TwitchExtractor(httpClient = catClient)
            val category = LiveCategory(
                platform = Platform.TWITCH,
                id = "valorant",
                parentId = "twitch_top",
                name = "VALORANT",
                parentName = "热门品类"
            )
            val catPage3 = catExtractor.getCategoryRooms(category, 3).getOrThrow()
            assertEquals(
                "Cold-start getCategoryRooms(cat, 3) must walk past dedup-empty Page 2 and still dedup Page 3 against raw Page 2 logins",
                listOf("cat_page3_streamer"),
                catPage3.map { it.roomId }
            )
            assertEquals(listOf("<null>", "C1", "C2"), catCursors.toList())

            // 3) Negative control: cold-start getPopularRooms(3) where Page 2 returns [same_streamer] with hasNextPage=false ->
            //    MUST stop after Page 2 (only 2 requests) and return emptyList()!
            val endCursors = CopyOnWriteArrayList<String>()
            val endClient = OkHttpClient.Builder()
                .addInterceptor(Interceptor { chain ->
                    val req = chain.request()
                    val vars = json.parseToJsonElement(readBody(req)).jsonObject["variables"]!!.jsonObject
                    val afterElem = vars["after"]
                    val afterCursor =
                        if (afterElem is JsonNull || afterElem == null) null else (afterElem as JsonPrimitive).content
                    endCursors.add(afterCursor ?: "<null>")
                    when (afterCursor) {
                        null -> jsonResponse(req, popularPageJson(listOf("same_streamer"), endCursor = "C1", hasNextPage = true))
                        "C1" -> jsonResponse(req, popularPageJson(listOf("same_streamer"), endCursor = "C2", hasNextPage = false))
                        else -> error("Must not request Page 3 after Page 2 hasNextPage=false (cursor=$afterCursor)")
                    }
                })
                .build()

            val endExtractor = TwitchExtractor(httpClient = endClient)
            val endPage3 = endExtractor.getPopularRooms(3).getOrThrow()
            assertTrue("Cold-start walk must stop and return emptyList() when Page 2 has hasNextPage=false", endPage3.isEmpty())
            assertEquals(listOf("<null>", "C1"), endCursors.toList())
            assertFalse(endExtractor.supportsPopularPage(3))

            // 4) Negative control: non-progressing identical cursor (C1 -> C1) stops after Page 2!
            val stuckCursors = CopyOnWriteArrayList<String>()
            val stuckClient = OkHttpClient.Builder()
                .addInterceptor(Interceptor { chain ->
                    val req = chain.request()
                    val vars = json.parseToJsonElement(readBody(req)).jsonObject["variables"]!!.jsonObject
                    val afterElem = vars["after"]
                    val afterCursor =
                        if (afterElem is JsonNull || afterElem == null) null else (afterElem as JsonPrimitive).content
                    stuckCursors.add(afterCursor ?: "<null>")
                    when (afterCursor) {
                        null -> jsonResponse(req, popularPageJson(listOf("same_streamer"), endCursor = "C1", hasNextPage = true))
                        "C1" -> jsonResponse(req, popularPageJson(listOf("same_streamer"), endCursor = "C1", hasNextPage = true))
                        else -> error("Unexpected cursor in stuck cursor control: $afterCursor")
                    }
                })
                .build()

            val stuckExtractor = TwitchExtractor(httpClient = stuckClient)
            val stuckPage3 = stuckExtractor.getPopularRooms(3)
            assertTrue(
                "Cold-start walk must fail with IOException on non-progressing identical cursor instead of caching it",
                stuckPage3.exceptionOrNull() is IOException
            )
            assertEquals(listOf("<null>", "C1"), stuckCursors.toList())
        }

    @Test
    fun staleCursorGraphQlErrorAndNullConnectionRetryOnDriftWhilePreservingCancellationAndGenuineErrors() =
        runBlocking {
            fun popularPageJson(logins: List<String>, endCursor: String, hasNextPage: Boolean): String {
                val edgesJson = logins.mapIndexed { idx, login ->
                    val edgeCursor = if (idx == logins.lastIndex) endCursor else "mid_${login}_$idx"
                    """
                    {
                      "cursor": "$edgeCursor",
                      "node": {
                        "id": "id_$login",
                        "title": "Stream $login",
                        "type": "live",
                        "viewersCount": ${2000 - idx * 10},
                        "previewImageURL": "https://static-cdn.jtvnw.net/$login.jpg",
                        "broadcaster": { "id": "b_$login", "login": "$login", "displayName": "$login", "profileImageURL": "" },
                        "game": { "id": "1", "slug": "just-chatting", "name": "Just Chatting", "displayName": "Just Chatting" }
                      }
                    }
                    """.trimIndent()
                }.joinToString(",")
                return """
                    {
                      "data": {
                        "streams": {
                          "pageInfo": { "hasNextPage": $hasNextPage },
                          "edges": [$edgesJson]
                        }
                      }
                    }
                """.trimIndent()
            }

            fun categoryPageJson(slug: String, logins: List<String>, endCursor: String, hasNextPage: Boolean): String {
                val edgesJson = logins.mapIndexed { idx, login ->
                    val edgeCursor = if (idx == logins.lastIndex) endCursor else "mid_${login}_$idx"
                    """
                    {
                      "cursor": "$edgeCursor",
                      "node": {
                        "id": "id_$login",
                        "title": "Stream $login",
                        "type": "live",
                        "viewersCount": ${2000 - idx * 10},
                        "previewImageURL": "https://static-cdn.jtvnw.net/$login.jpg",
                        "broadcaster": { "id": "b_$login", "login": "$login", "displayName": "$login", "profileImageURL": "" },
                        "game": { "id": "g_$slug", "slug": "$slug", "name": "$slug", "displayName": "$slug" }
                      }
                    }
                    """.trimIndent()
                }.joinToString(",")
                return """
                    {
                      "data": {
                        "game": {
                          "id": "g_$slug",
                          "slug": "$slug",
                          "name": "$slug",
                          "displayName": "$slug",
                          "streams": {
                            "pageInfo": { "hasNextPage": $hasNextPage },
                            "edges": [$edgesJson]
                          }
                        }
                      }
                    }
                """.trimIndent()
            }

            val category = LiveCategory(
                platform = Platform.TWITCH,
                id = "valorant",
                parentId = "twitch_top",
                name = "VALORANT",
                parentName = "热门品类"
            )

            // 1) Exact Codex Round 9 #17A Repro — Popular streams:
            //    Both "Invalid cursor" GraphQL error AND {"data":{"streams":null}} trigger drift retry to cursor B.
            for (staleBody in listOf(
                """{"data":{"streams":null},"errors":[{"message":"Invalid cursor","path":["streams"]}]}""",
                """{"data":{"streams":null}}"""
            )) {
                val page1Calls = AtomicInteger(0)
                val bCalls = AtomicInteger(0)
                val pausedEntered = CountDownLatch(1)
                val releasePaused = CountDownLatch(1)

                val client = OkHttpClient.Builder()
                    .addInterceptor(Interceptor { chain ->
                        val req = chain.request()
                        val vars = json.parseToJsonElement(readBody(req)).jsonObject["variables"]!!.jsonObject
                        val afterElem = vars["after"]
                        val afterCursor =
                            if (afterElem is JsonNull || afterElem == null) null else (afterElem as JsonPrimitive).content

                        when (afterCursor) {
                            null -> {
                                if (page1Calls.incrementAndGet() == 1) {
                                    jsonResponse(req, popularPageJson(listOf("p1_old"), endCursor = "A", hasNextPage = true))
                                } else {
                                    jsonResponse(req, popularPageJson(listOf("p1_new"), endCursor = "B", hasNextPage = true))
                                }
                            }
                            "A" -> {
                                pausedEntered.countDown()
                                assertTrue("Timed out waiting to release paused popular Page 2", releasePaused.await(5, TimeUnit.SECONDS))
                                jsonResponse(req, staleBody)
                            }
                            "B" -> {
                                bCalls.incrementAndGet()
                                jsonResponse(req, popularPageJson(listOf("p1_new", "p2_fresh"), endCursor = "C_fresh", hasNextPage = true))
                            }
                            else -> error("Unexpected popular cursor: $afterCursor")
                        }
                    })
                    .build()

                val extractor = TwitchExtractor(httpClient = client)
                assertEquals(listOf("p1_old"), extractor.getPopularRooms(1).getOrThrow().map { it.roomId })

                val pausedP2 = async(Dispatchers.IO) { extractor.getPopularRooms(2) }
                assertTrue("Paused popular Page 2 never reached network", pausedEntered.await(3, TimeUnit.SECONDS))

                // Refresh Page 1 so nextCursorByTargetPage[2] commits cursor B
                assertEquals(listOf("p1_new"), extractor.getPopularRooms(1).getOrThrow().map { it.roomId })

                // Release stale Page 2 (cursor A) returning error/null -> must retry with cursor B and succeed
                releasePaused.countDown()
                val recovered = withTimeout(3_000L) { pausedP2.await().getOrThrow() }.map { it.roomId }
                assertEquals(
                    "Stale popular Page 2 error ($staleBody) must retry with cursor B",
                    listOf("p2_fresh"),
                    recovered
                )
                assertEquals(1, bCalls.get())
            }

            // 2) Exact Codex Round 9 #17A Repro — Category streams:
            //    "Invalid cursor" on game.streams, game.streams == null without errors, AND data.game == null
            //    must all transparently retry using cursor B.
            for (staleBody in listOf(
                """{"data":{"game":{"id":"g_valorant","slug":"valorant","name":"VALORANT","displayName":"VALORANT","streams":null}},"errors":[{"message":"Invalid cursor","path":["game","streams"]}]}""",
                """{"data":{"game":{"id":"g_valorant","slug":"valorant","name":"VALORANT","displayName":"VALORANT","streams":null}}}""",
                """{"data":{"game":null}}"""
            )) {
                val page1Calls = AtomicInteger(0)
                val bCalls = AtomicInteger(0)
                val pausedEntered = CountDownLatch(1)
                val releasePaused = CountDownLatch(1)

                val client = OkHttpClient.Builder()
                    .addInterceptor(Interceptor { chain ->
                        val req = chain.request()
                        val vars = json.parseToJsonElement(readBody(req)).jsonObject["variables"]!!.jsonObject
                        val slug = (vars["slug"] as JsonPrimitive).content
                        val afterElem = vars["after"]
                        val afterCursor =
                            if (afterElem is JsonNull || afterElem == null) null else (afterElem as JsonPrimitive).content

                        when (afterCursor) {
                            null -> {
                                if (page1Calls.incrementAndGet() == 1) {
                                    jsonResponse(req, categoryPageJson(slug, listOf("cat_p1_old"), endCursor = "A", hasNextPage = true))
                                } else {
                                    jsonResponse(req, categoryPageJson(slug, listOf("cat_p1_new"), endCursor = "B", hasNextPage = true))
                                }
                            }
                            "A" -> {
                                pausedEntered.countDown()
                                assertTrue("Timed out waiting to release paused category Page 2", releasePaused.await(5, TimeUnit.SECONDS))
                                jsonResponse(req, staleBody)
                            }
                            "B" -> {
                                bCalls.incrementAndGet()
                                jsonResponse(
                                    req,
                                    categoryPageJson(slug, listOf("cat_p1_new", "cat_p2_fresh"), endCursor = "C_fresh", hasNextPage = true)
                                )
                            }
                            else -> error("Unexpected category cursor: $afterCursor")
                        }
                    })
                    .build()

                val extractor = TwitchExtractor(httpClient = client)
                assertEquals(listOf("cat_p1_old"), extractor.getCategoryRooms(category, 1).getOrThrow().map { it.roomId })

                val pausedP2 = async(Dispatchers.IO) { extractor.getCategoryRooms(category, 2) }
                assertTrue("Paused category Page 2 never reached network", pausedEntered.await(3, TimeUnit.SECONDS))

                assertEquals(listOf("cat_p1_new"), extractor.getCategoryRooms(category, 1).getOrThrow().map { it.roomId })

                releasePaused.countDown()
                val recovered = withTimeout(3_000L) { pausedP2.await().getOrThrow() }.map { it.roomId }
                assertEquals(
                    "Stale category Page 2 error ($staleBody) must retry with cursor B",
                    listOf("cat_p2_fresh"),
                    recovered
                )
                assertEquals(1, bCalls.get())
            }

            // 3) Cancellation control: cancel paused Page 2 after Page 1 commits cursor B and release with error ->
            //    MUST propagate CancellationException and MUST NOT issue any retry request to cursor B!
            run {
                val page1Calls = AtomicInteger(0)
                val bCalls = AtomicInteger(0)
                val pausedEntered = CountDownLatch(1)
                val releasePaused = CountDownLatch(1)

                val cancelClient = OkHttpClient.Builder()
                    .addInterceptor(Interceptor { chain ->
                        val req = chain.request()
                        val vars = json.parseToJsonElement(readBody(req)).jsonObject["variables"]!!.jsonObject
                        val afterElem = vars["after"]
                        val afterCursor =
                            if (afterElem is JsonNull || afterElem == null) null else (afterElem as JsonPrimitive).content

                        when (afterCursor) {
                            null -> {
                                if (page1Calls.incrementAndGet() == 1) {
                                    jsonResponse(req, popularPageJson(listOf("p1_old"), endCursor = "A", hasNextPage = true))
                                } else {
                                    jsonResponse(req, popularPageJson(listOf("p1_new"), endCursor = "B", hasNextPage = true))
                                }
                            }
                            "A" -> {
                                pausedEntered.countDown()
                                releasePaused.await(5, TimeUnit.SECONDS)
                                jsonResponse(
                                    req,
                                    """{"data":{"streams":null},"errors":[{"message":"Invalid cursor","path":["streams"]}]}"""
                                )
                            }
                            "B" -> {
                                bCalls.incrementAndGet()
                                jsonResponse(req, popularPageJson(listOf("should_never_fetch"), endCursor = "C", hasNextPage = true))
                            }
                            else -> error("Unexpected cursor in cancellation control: $afterCursor")
                        }
                    })
                    .build()

                val cancelExtractor = TwitchExtractor(httpClient = cancelClient)
                assertEquals(listOf("p1_old"), cancelExtractor.getPopularRooms(1).getOrThrow().map { it.roomId })

                val pausedP2 = async(Dispatchers.IO) { cancelExtractor.getPopularRooms(2) }
                try {
                    assertTrue("Paused Page 2 never reached network", pausedEntered.await(3, TimeUnit.SECONDS))
                    assertEquals(listOf("p1_new"), cancelExtractor.getPopularRooms(1).getOrThrow().map { it.roomId })

                    pausedP2.cancel()
                    releasePaused.countDown()

                    var caughtCancellation = false
                    try {
                        withTimeout(3_000L) { pausedP2.await() }
                    } catch (_: CancellationException) {
                        caughtCancellation = true
                    }
                    assertTrue("Cancelled paused Page 2 must propagate CancellationException", caughtCancellation)
                    delay(100L)
                    assertEquals(
                        "Cancelled paused Page 2 must NEVER issue a drift retry request to cursor B",
                        0,
                        bCalls.get()
                    )
                } finally {
                    releasePaused.countDown()
                }
            }

            // 4) Non-drifted error control: genuine "Invalid cursor" and data.streams == null when cursor did NOT drift
            //    MUST fail with IOException without spurious pagination retry!
            for (genuineBody in listOf(
                """{"data":{"streams":null},"errors":[{"message":"Invalid cursor","path":["streams"]}]}""",
                """{"data":{"streams":null}}"""
            )) {
                val primaryPage2Calls = AtomicInteger(0)
                val genuineClient = OkHttpClient.Builder()
                    .addInterceptor(Interceptor { chain ->
                        val req = chain.request()
                        val vars = json.parseToJsonElement(readBody(req)).jsonObject["variables"]!!.jsonObject
                        val afterElem = vars["after"]
                        val afterCursor =
                            if (afterElem is JsonNull || afterElem == null) null else (afterElem as JsonPrimitive).content

                        when (afterCursor) {
                            null -> jsonResponse(req, popularPageJson(listOf("p1"), endCursor = "A", hasNextPage = true))
                            "A" -> {
                                if (req.header("Client-Id") == TwitchExtractor.CLIENT_ID_WEBTV) {
                                    primaryPage2Calls.incrementAndGet()
                                }
                                jsonResponse(req, genuineBody)
                            }
                            else -> error("Unexpected cursor in genuine popular error control: $afterCursor")
                        }
                    })
                    .build()

                val genuineExtractor = TwitchExtractor(httpClient = genuineClient)
                assertEquals(listOf("p1"), genuineExtractor.getPopularRooms(1).getOrThrow().map { it.roomId })
                val res = genuineExtractor.getPopularRooms(2)
                assertTrue(
                    "Non-drifted popular error ($genuineBody) must fail with IOException",
                    res.exceptionOrNull() is IOException
                )
                assertEquals(
                    "Non-drifted popular error ($genuineBody) must NOT trigger a pagination drift retry",
                    1,
                    primaryPage2Calls.get()
                )
            }

            for (genuineCatBody in listOf(
                """{"data":{"game":{"id":"g_valorant","slug":"valorant","name":"VALORANT","displayName":"VALORANT","streams":null}},"errors":[{"message":"Invalid cursor","path":["game","streams"]}]}""",
                """{"data":{"game":{"id":"g_valorant","slug":"valorant","name":"VALORANT","displayName":"VALORANT","streams":null}}}"""
            )) {
                val catPage2Calls = AtomicInteger(0)
                val genuineCatClient = OkHttpClient.Builder()
                    .addInterceptor(Interceptor { chain ->
                        val req = chain.request()
                        val vars = json.parseToJsonElement(readBody(req)).jsonObject["variables"]!!.jsonObject
                        val slug = (vars["slug"] as JsonPrimitive).content
                        val afterElem = vars["after"]
                        val afterCursor =
                            if (afterElem is JsonNull || afterElem == null) null else (afterElem as JsonPrimitive).content

                        when (afterCursor) {
                            null -> jsonResponse(req, categoryPageJson(slug, listOf("cat_p1"), endCursor = "A", hasNextPage = true))
                            "A" -> {
                                catPage2Calls.incrementAndGet()
                                jsonResponse(req, genuineCatBody)
                            }
                            else -> error("Unexpected cursor in genuine category error control: $afterCursor")
                        }
                    })
                    .build()

                val genuineCatExtractor = TwitchExtractor(httpClient = genuineCatClient)
                assertEquals(listOf("cat_p1"), genuineCatExtractor.getCategoryRooms(category, 1).getOrThrow().map { it.roomId })
                val res = genuineCatExtractor.getCategoryRooms(category, 2)
                assertTrue(
                    "Non-drifted category error ($genuineCatBody) must fail with IOException",
                    res.exceptionOrNull() is IOException
                )
                assertEquals(
                    "Non-drifted category error ($genuineCatBody) must NOT trigger a pagination drift retry",
                    1,
                    catPage2Calls.get()
                )
            }
        }

    @Test
    fun nonAdvancingCursorRejectedBeforeCachingAndRecoversCleanlyForColdWalkAndDirectPage() =
        runBlocking {
            fun popularPageJson(logins: List<String>, endCursor: String, hasNextPage: Boolean): String {
                val edgesJson = logins.mapIndexed { idx, login ->
                    val edgeCursor = if (idx == logins.lastIndex) endCursor else "mid_${login}_$idx"
                    """
                    {
                      "cursor": "$edgeCursor",
                      "node": {
                        "id": "id_$login",
                        "title": "Stream $login",
                        "type": "live",
                        "viewersCount": ${2000 - idx * 10},
                        "previewImageURL": "https://static-cdn.jtvnw.net/$login.jpg",
                        "broadcaster": { "id": "b_$login", "login": "$login", "displayName": "$login", "profileImageURL": "" },
                        "game": { "id": "1", "slug": "just-chatting", "name": "Just Chatting", "displayName": "Just Chatting" }
                      }
                    }
                    """.trimIndent()
                }.joinToString(",")
                return """
                    {
                      "data": {
                        "streams": {
                          "pageInfo": { "hasNextPage": $hasNextPage },
                          "edges": [$edgesJson]
                        }
                      }
                    }
                """.trimIndent()
            }

            fun categoryPageJson(slug: String, logins: List<String>, endCursor: String, hasNextPage: Boolean): String {
                val edgesJson = logins.mapIndexed { idx, login ->
                    val edgeCursor = if (idx == logins.lastIndex) endCursor else "mid_${login}_$idx"
                    """
                    {
                      "cursor": "$edgeCursor",
                      "node": {
                        "id": "id_$login",
                        "title": "Stream $login",
                        "type": "live",
                        "viewersCount": ${2000 - idx * 10},
                        "previewImageURL": "https://static-cdn.jtvnw.net/$login.jpg",
                        "broadcaster": { "id": "b_$login", "login": "$login", "displayName": "$login", "profileImageURL": "" },
                        "game": { "id": "g_$slug", "slug": "$slug", "name": "$slug", "displayName": "$slug" }
                      }
                    }
                    """.trimIndent()
                }.joinToString(",")
                return """
                    {
                      "data": {
                        "game": {
                          "id": "g_$slug",
                          "slug": "$slug",
                          "name": "$slug",
                          "displayName": "$slug",
                          "streams": {
                            "pageInfo": { "hasNextPage": $hasNextPage },
                            "edges": [$edgesJson]
                          }
                        }
                      }
                    }
                """.trimIndent()
            }

            // 1) Exact Codex Round 9 #17B Repro — Popular cold-start direct Page 3:
            //    Page 1 -> [r1], C1 (hasNextPage=true).
            //    Page 2 (after=C1) echoes C1 with hasNextPage=true -> MUST fail with IOException and NOT cache C1 for Page 3!
            //    Once Page 2 returns advancing cursor C2, subsequent getPopularRooms(3) walks C1 -> C2 -> returns [r3]!
            val popHealed = AtomicBoolean(false)
            val popCursors = CopyOnWriteArrayList<String>()
            val popClient = OkHttpClient.Builder()
                .addInterceptor(Interceptor { chain ->
                    val req = chain.request()
                    val vars = json.parseToJsonElement(readBody(req)).jsonObject["variables"]!!.jsonObject
                    val afterElem = vars["after"]
                    val afterCursor =
                        if (afterElem is JsonNull || afterElem == null) null else (afterElem as JsonPrimitive).content
                    popCursors.add(afterCursor ?: "<null>")
                    when (afterCursor) {
                        null -> jsonResponse(req, popularPageJson(listOf("r1"), endCursor = "C1", hasNextPage = true))
                        "C1" -> {
                            if (!popHealed.get()) {
                                jsonResponse(req, popularPageJson(listOf("r2_stuck"), endCursor = "C1", hasNextPage = true))
                            } else {
                                jsonResponse(req, popularPageJson(listOf("r2_ok"), endCursor = "C2", hasNextPage = true))
                            }
                        }
                        "C2" -> jsonResponse(req, popularPageJson(listOf("r3_ok"), endCursor = "C3", hasNextPage = true))
                        else -> error("Unexpected popular cursor: $afterCursor")
                    }
                })
                .build()

            val popExtractor = TwitchExtractor(httpClient = popClient)
            val failedPopPage3 = popExtractor.getPopularRooms(3)
            assertTrue(
                "Cold-start getPopularRooms(3) must fail with IOException when Page 2 echoes its own cursor C1",
                failedPopPage3.exceptionOrNull() is IOException
            )
            assertEquals(listOf("<null>", "C1"), popCursors.toList())
            assertTrue("supportsPopularPage(3) must remain true after rejecting stuck cursor", popExtractor.supportsPopularPage(3))

            // Heal server: Page 2 now advances C1 -> C2. Because C1 was NEVER cached for Page 3,
            // follow-up getPopularRooms(3) walks C1 -> C2 and returns Page 3 [r3_ok] (NOT [r2_ok]!).
            popCursors.clear()
            popHealed.set(true)
            val recoveredPopPage3 = popExtractor.getPopularRooms(3).getOrThrow().map { it.roomId }
            assertEquals(listOf("r3_ok"), recoveredPopPage3)
            assertEquals(
                "Recovery getPopularRooms(3) must walk C1 -> C2 proving C1 was never poisoned into Page 3 cache",
                listOf("C1", "C2"),
                popCursors.toList()
            )

            // 2) Exact Codex Round 9 #17B Repro — Category cold-start direct Page 3:
            val category = LiveCategory(
                platform = Platform.TWITCH,
                id = "valorant",
                parentId = "twitch_top",
                name = "VALORANT",
                parentName = "热门品类"
            )
            val catHealed = AtomicBoolean(false)
            val catCursors = CopyOnWriteArrayList<String>()
            val catClient = OkHttpClient.Builder()
                .addInterceptor(Interceptor { chain ->
                    val req = chain.request()
                    val vars = json.parseToJsonElement(readBody(req)).jsonObject["variables"]!!.jsonObject
                    val slug = (vars["slug"] as JsonPrimitive).content
                    val afterElem = vars["after"]
                    val afterCursor =
                        if (afterElem is JsonNull || afterElem == null) null else (afterElem as JsonPrimitive).content
                    catCursors.add(afterCursor ?: "<null>")
                    when (afterCursor) {
                        null -> jsonResponse(req, categoryPageJson(slug, listOf("cat_r1"), endCursor = "C1", hasNextPage = true))
                        "C1" -> {
                            if (!catHealed.get()) {
                                jsonResponse(req, categoryPageJson(slug, listOf("cat_r2_stuck"), endCursor = "C1", hasNextPage = true))
                            } else {
                                jsonResponse(req, categoryPageJson(slug, listOf("cat_r2_ok"), endCursor = "C2", hasNextPage = true))
                            }
                        }
                        "C2" -> jsonResponse(req, categoryPageJson(slug, listOf("cat_r3_ok"), endCursor = "C3", hasNextPage = true))
                        else -> error("Unexpected category cursor: $afterCursor")
                    }
                })
                .build()

            val catExtractor = TwitchExtractor(httpClient = catClient)
            val failedCatPage3 = catExtractor.getCategoryRooms(category, 3)
            assertTrue(
                "Cold-start getCategoryRooms(cat, 3) must fail with IOException when Page 2 echoes its own cursor C1",
                failedCatPage3.exceptionOrNull() is IOException
            )
            assertEquals(listOf("<null>", "C1"), catCursors.toList())

            catCursors.clear()
            catHealed.set(true)
            val recoveredCatPage3 = catExtractor.getCategoryRooms(category, 3).getOrThrow().map { it.roomId }
            assertEquals(listOf("cat_r3_ok"), recoveredCatPage3)
            assertEquals(listOf("C1", "C2"), catCursors.toList())

            // 3) Direct cached getPopularRooms(2) receiving hasNextPage=true with cursor == C1 fails with IOException
            //    WITHOUT poisoning Page 3's cached cursor!
            val directHealed = AtomicBoolean(false)
            val directCursors = CopyOnWriteArrayList<String>()
            val directClient = OkHttpClient.Builder()
                .addInterceptor(Interceptor { chain ->
                    val req = chain.request()
                    val vars = json.parseToJsonElement(readBody(req)).jsonObject["variables"]!!.jsonObject
                    val afterElem = vars["after"]
                    val afterCursor =
                        if (afterElem is JsonNull || afterElem == null) null else (afterElem as JsonPrimitive).content
                    directCursors.add(afterCursor ?: "<null>")
                    when (afterCursor) {
                        null -> jsonResponse(req, popularPageJson(listOf("r1"), endCursor = "C1", hasNextPage = true))
                        "C1" -> {
                            if (!directHealed.get()) {
                                jsonResponse(req, popularPageJson(listOf("r2_stuck"), endCursor = "C1", hasNextPage = true))
                            } else {
                                jsonResponse(req, popularPageJson(listOf("r2_ok"), endCursor = "C2", hasNextPage = true))
                            }
                        }
                        "C2" -> jsonResponse(req, popularPageJson(listOf("r3_ok"), endCursor = "C3", hasNextPage = true))
                        else -> error("Unexpected cursor in direct cached Page 2 test: $afterCursor")
                    }
                })
                .build()

            val directExtractor = TwitchExtractor(httpClient = directClient)
            assertEquals(listOf("r1"), directExtractor.getPopularRooms(1).getOrThrow().map { it.roomId })
            val directPage2Fail = directExtractor.getPopularRooms(2)
            assertTrue(
                "Direct cached getPopularRooms(2) with non-advancing cursor C1 must fail with IOException",
                directPage2Fail.exceptionOrNull() is IOException
            )
            directCursors.clear()
            directHealed.set(true)
            // If Page 3 had been poisoned with C1, getPopularRooms(3) would have sent only ["C1"] and returned [r2_ok]!
            val directPage3Recovered = directExtractor.getPopularRooms(3).getOrThrow().map { it.roomId }
            assertEquals(listOf("r3_ok"), directPage3Recovered)
            assertEquals(listOf("C1", "C2"), directCursors.toList())

            // 4) Valid hasNextPage=false echoing entry cursor C1 MUST still succeed and record END_SENTINEL!
            val endEchoClient = OkHttpClient.Builder()
                .addInterceptor(Interceptor { chain ->
                    val req = chain.request()
                    val vars = json.parseToJsonElement(readBody(req)).jsonObject["variables"]!!.jsonObject
                    val afterElem = vars["after"]
                    val afterCursor =
                        if (afterElem is JsonNull || afterElem == null) null else (afterElem as JsonPrimitive).content
                    when (afterCursor) {
                        null -> jsonResponse(req, popularPageJson(listOf("r1"), endCursor = "C1", hasNextPage = true))
                        "C1" -> jsonResponse(req, popularPageJson(listOf("r2_last"), endCursor = "C1", hasNextPage = false))
                        else -> error("Unexpected cursor in end-echo control: $afterCursor")
                    }
                })
                .build()

            val endEchoExtractor = TwitchExtractor(httpClient = endEchoClient)
            assertEquals(listOf("r1"), endEchoExtractor.getPopularRooms(1).getOrThrow().map { it.roomId })
            assertEquals(listOf("r2_last"), endEchoExtractor.getPopularRooms(2).getOrThrow().map { it.roomId })
            assertFalse("hasNextPage=false echoing C1 must still mark feed end", endEchoExtractor.supportsPopularPage(3))

            // 5) Drifted stale request echoing its own stale cursor A with hasNextPage=true MUST retry with cursor B!
            val driftP1Calls = AtomicInteger(0)
            val driftBCalls = AtomicInteger(0)
            val driftEntered = CountDownLatch(1)
            val driftRelease = CountDownLatch(1)
            val driftStuckClient = OkHttpClient.Builder()
                .addInterceptor(Interceptor { chain ->
                    val req = chain.request()
                    val vars = json.parseToJsonElement(readBody(req)).jsonObject["variables"]!!.jsonObject
                    val afterElem = vars["after"]
                    val afterCursor =
                        if (afterElem is JsonNull || afterElem == null) null else (afterElem as JsonPrimitive).content
                    when (afterCursor) {
                        null -> {
                            if (driftP1Calls.incrementAndGet() == 1) {
                                jsonResponse(req, popularPageJson(listOf("p1_old"), endCursor = "A", hasNextPage = true))
                            } else {
                                jsonResponse(req, popularPageJson(listOf("p1_new"), endCursor = "B", hasNextPage = true))
                            }
                        }
                        "A" -> {
                            driftEntered.countDown()
                            assertTrue(driftRelease.await(5, TimeUnit.SECONDS))
                            jsonResponse(req, popularPageJson(listOf("p2_stale_stuck"), endCursor = "A", hasNextPage = true))
                        }
                        "B" -> {
                            driftBCalls.incrementAndGet()
                            jsonResponse(req, popularPageJson(listOf("p1_new", "p2_fresh"), endCursor = "C_fresh", hasNextPage = true))
                        }
                        else -> error("Unexpected cursor in drifted stuck cursor control: $afterCursor")
                    }
                })
                .build()

            val driftStuckExtractor = TwitchExtractor(httpClient = driftStuckClient)
            assertEquals(listOf("p1_old"), driftStuckExtractor.getPopularRooms(1).getOrThrow().map { it.roomId })
            val pausedStuckP2 = async(Dispatchers.IO) { driftStuckExtractor.getPopularRooms(2) }
            assertTrue(driftEntered.await(3, TimeUnit.SECONDS))
            assertEquals(listOf("p1_new"), driftStuckExtractor.getPopularRooms(1).getOrThrow().map { it.roomId })
            driftRelease.countDown()
            assertEquals(
                listOf("p2_fresh"),
                withTimeout(3_000L) { pausedStuckP2.await().getOrThrow() }.map { it.roomId }
            )
            assertEquals(1, driftBCalls.get())
        }

    @Test
    fun missingOrErroredContinuationCursorFailsWithoutClearingVerifiedDownstreamCursorAndRetriesWhenDrifted() =
        runBlocking {
            fun edgeJson(login: String, cursorLiteral: String): String = """
                {
                  "cursor": $cursorLiteral,
                  "node": {
                    "id": "id_$login",
                    "title": "Stream $login",
                    "type": "live",
                    "viewersCount": 1500,
                    "previewImageURL": "https://static-cdn.jtvnw.net/$login.jpg",
                    "broadcaster": { "id": "b_$login", "login": "$login", "displayName": "$login", "profileImageURL": "" },
                    "game": { "id": "g_valorant", "slug": "valorant", "name": "VALORANT", "displayName": "VALORANT" }
                  }
                }
            """.trimIndent()

            fun popularConnJson(edgesBody: String, hasNextPage: Boolean, errorsBody: String? = null): String {
                val errorsPart = if (errorsBody != null) ""","errors":$errorsBody""" else ""
                return """{"data":{"streams":{"pageInfo":{"hasNextPage":$hasNextPage},"edges":[$edgesBody]}}$errorsPart}"""
            }

            fun categoryConnJson(slug: String, edgesBody: String, hasNextPage: Boolean, errorsBody: String? = null): String {
                val errorsPart = if (errorsBody != null) ""","errors":$errorsBody""" else ""
                return """{"data":{"game":{"id":"g_$slug","slug":"$slug","name":"$slug","displayName":"$slug","streams":{"pageInfo":{"hasNextPage":$hasNextPage},"edges":[$edgesBody]}}}${errorsPart}}"""
            }

            val category = LiveCategory(
                platform = Platform.TWITCH,
                id = "valorant",
                parentId = "twitch_top",
                name = "VALORANT",
                parentName = "热门品类"
            )

            // 1) Exact Codex Round 10 #17A Repro — Popular streams:
            //    Populate Page 1 (A) -> Page 2 (B) -> Page 3 (p3_room).
            //    Re-fetch Page 2 across all missing/errored continuation cursor variants when hasNextPage=true:
            //      a) edges[0].cursor = null + error at ["streams","edges",0,"cursor"]
            //      b) edges[0].cursor = null without errors
            //      c) 2 edges where edges[0].cursor = "X", edges[1].cursor = null + error at ["streams","edges",1,"cursor"]
            //      d) edges[0].cursor = "X" + explicit error at ["streams","edges",0,"cursor"]
            //      e) 2 edges where edges[0].cursor = "X", edges[1] = null
            //    Each MUST fail with IOException AND preserve cached Page 3 cursor B so immediate getPopularRooms(3)
            //    still fetches via B and returns [p3_room]!
            val popularFaultPayloads = listOf(
                "null_cursor_with_error" to popularConnJson(
                    edgesBody = edgeJson("p2_partial", "null"),
                    hasNextPage = true,
                    errorsBody = """[{"message":"cursor failed","path":["streams","edges",0,"cursor"]}]"""
                ),
                "null_cursor_without_error" to popularConnJson(
                    edgesBody = edgeJson("p2_no_cursor", "null"),
                    hasNextPage = true
                ),
                "second_edge_null_cursor_with_error" to popularConnJson(
                    edgesBody = "${edgeJson("p2_first", "\"X\"")},${edgeJson("p2_second", "null")}",
                    hasNextPage = true,
                    errorsBody = """[{"message":"terminal cursor failed","path":["streams","edges",1,"cursor"]}]"""
                ),
                "non_empty_cursor_with_error_at_consumed_index" to popularConnJson(
                    edgesBody = edgeJson("p2_err_cursor", "\"X\""),
                    hasNextPage = true,
                    errorsBody = """[{"message":"corrupt cursor","path":["streams","edges",0,"cursor"]}]"""
                ),
                "trailing_null_edge" to popularConnJson(
                    edgesBody = "${edgeJson("p2_first", "\"X\"")},null",
                    hasNextPage = true
                )
            )

            for ((label, faultPayload) in popularFaultPayloads) {
                val page2Calls = AtomicInteger(0)
                val observedCursors = CopyOnWriteArrayList<String>()
                val client = OkHttpClient.Builder()
                    .addInterceptor(Interceptor { chain ->
                        val req = chain.request()
                        val vars = json.parseToJsonElement(readBody(req)).jsonObject["variables"]!!.jsonObject
                        val afterElem = vars["after"]
                        val afterCursor =
                            if (afterElem is JsonNull || afterElem == null) null else (afterElem as JsonPrimitive).content
                        observedCursors.add(afterCursor ?: "<null>")
                        when (afterCursor) {
                            null -> jsonResponse(req, popularConnJson(edgeJson("p1_room", "\"A\""), hasNextPage = true))
                            "A" -> {
                                if (page2Calls.incrementAndGet() == 1) {
                                    jsonResponse(req, popularConnJson(edgeJson("p2_room", "\"B\""), hasNextPage = true))
                                } else {
                                    jsonResponse(req, faultPayload)
                                }
                            }
                            "B" -> jsonResponse(req, popularConnJson(edgeJson("p3_room", "\"C\""), hasNextPage = true))
                            else -> error("Unexpected popular cursor in #17A ($label): $afterCursor")
                        }
                    })
                    .build()

                val extractor = TwitchExtractor(httpClient = client)
                assertEquals(listOf("p1_room"), extractor.getPopularRooms(1).getOrThrow().map { it.roomId })
                assertEquals(listOf("p2_room"), extractor.getPopularRooms(2).getOrThrow().map { it.roomId })
                assertEquals(listOf("p3_room"), extractor.getPopularRooms(3).getOrThrow().map { it.roomId })
                observedCursors.clear()

                val faultRes = extractor.getPopularRooms(2)
                assertTrue(
                    "Popular Page 2 ($label) must fail with IOException when hasNextPage=true has missing/errored cursor",
                    faultRes.exceptionOrNull() is IOException
                )
                assertTrue("supportsPopularPage(3) must stay true ($label)", extractor.supportsPopularPage(3))

                // Immediate Page 3 must STILL use cached cursor B directly (never cleared to null/cold-walk)!
                val p3AfterFault = extractor.getPopularRooms(3).getOrThrow().map { it.roomId }
                assertEquals("Verified Page 3 room must still load via preserved cursor B ($label)", listOf("p3_room"), p3AfterFault)
                assertEquals(
                    "Page 2 re-fetch requested A and immediate Page 3 hit preserved cursor B directly ($label)",
                    listOf("A", "B"),
                    observedCursors.toList()
                )
            }

            // 2) Exact Codex Round 10 #17A Repro — Category streams:
            val categoryFaultPayloads = listOf(
                "cat_null_cursor_with_error" to categoryConnJson(
                    slug = "valorant",
                    edgesBody = edgeJson("cat_p2_partial", "null"),
                    hasNextPage = true,
                    errorsBody = """[{"message":"cursor failed","path":["game","streams","edges",0,"cursor"]}]"""
                ),
                "cat_null_cursor_without_error" to categoryConnJson(
                    slug = "valorant",
                    edgesBody = edgeJson("cat_p2_no_cursor", "null"),
                    hasNextPage = true
                ),
                "cat_second_edge_null_cursor_with_error" to categoryConnJson(
                    slug = "valorant",
                    edgesBody = "${edgeJson("cat_p2_first", "\"X\"")},${edgeJson("cat_p2_second", "null")}",
                    hasNextPage = true,
                    errorsBody = """[{"message":"terminal cursor failed","path":["game","streams","edges",1,"cursor"]}]"""
                ),
                "cat_non_empty_cursor_with_error_at_consumed_index" to categoryConnJson(
                    slug = "valorant",
                    edgesBody = edgeJson("cat_p2_err_cursor", "\"X\""),
                    hasNextPage = true,
                    errorsBody = """[{"message":"corrupt cursor","path":["game","streams","edges",0,"cursor"]}]"""
                )
            )

            for ((label, faultPayload) in categoryFaultPayloads) {
                val page2Calls = AtomicInteger(0)
                val observedCursors = CopyOnWriteArrayList<String>()
                val client = OkHttpClient.Builder()
                    .addInterceptor(Interceptor { chain ->
                        val req = chain.request()
                        val vars = json.parseToJsonElement(readBody(req)).jsonObject["variables"]!!.jsonObject
                        val slug = (vars["slug"] as JsonPrimitive).content
                        val afterElem = vars["after"]
                        val afterCursor =
                            if (afterElem is JsonNull || afterElem == null) null else (afterElem as JsonPrimitive).content
                        observedCursors.add(afterCursor ?: "<null>")
                        when (afterCursor) {
                            null -> jsonResponse(req, categoryConnJson(slug, edgeJson("cat_p1", "\"A\""), hasNextPage = true))
                            "A" -> {
                                if (page2Calls.incrementAndGet() == 1) {
                                    jsonResponse(req, categoryConnJson(slug, edgeJson("cat_p2", "\"B\""), hasNextPage = true))
                                } else {
                                    jsonResponse(req, faultPayload)
                                }
                            }
                            "B" -> jsonResponse(req, categoryConnJson(slug, edgeJson("cat_p3", "\"C\""), hasNextPage = true))
                            else -> error("Unexpected category cursor in #17A ($label): $afterCursor")
                        }
                    })
                    .build()

                val extractor = TwitchExtractor(httpClient = client)
                assertEquals(listOf("cat_p1"), extractor.getCategoryRooms(category, 1).getOrThrow().map { it.roomId })
                assertEquals(listOf("cat_p2"), extractor.getCategoryRooms(category, 2).getOrThrow().map { it.roomId })
                assertEquals(listOf("cat_p3"), extractor.getCategoryRooms(category, 3).getOrThrow().map { it.roomId })
                observedCursors.clear()

                val faultRes = extractor.getCategoryRooms(category, 2)
                assertTrue(
                    "Category Page 2 ($label) must fail with IOException when hasNextPage=true has missing/errored cursor",
                    faultRes.exceptionOrNull() is IOException
                )

                val p3AfterFault = extractor.getCategoryRooms(category, 3).getOrThrow().map { it.roomId }
                assertEquals("Category Page 3 must still load via preserved cursor B ($label)", listOf("cat_p3"), p3AfterFault)
                assertEquals(listOf("A", "B"), observedCursors.toList())
            }

            // 3) Control: Cold contradictory empty edges: [] with hasNextPage=true (no cached cursor) fails retryably
            //    with IOException without poisoning supportsPopularPage(2); once a verified cursor is cached,
            //    error-free empty edges: [] + hasNextPage=true reuses it cleanly while edge cursor error still fails.
            run {
                var emptyMode = "clean"
                val emptyClient = OkHttpClient.Builder()
                    .addInterceptor(Interceptor { chain ->
                        val req = chain.request()
                        when (emptyMode) {
                            "seed" -> jsonResponse(req, popularConnJson(edgeJson("p1_seed", "\"A\""), hasNextPage = true))
                            "clean" -> jsonResponse(req, popularConnJson(edgesBody = "", hasNextPage = true))
                            "cursor_error" -> jsonResponse(
                                req,
                                popularConnJson(
                                    edgesBody = "",
                                    hasNextPage = true,
                                    errorsBody = """[{"message":"cursor failed","path":["streams","edges",0,"cursor"]}]"""
                                )
                            )
                            else -> error("Unknown mode: $emptyMode")
                        }
                    })
                    .build()

                val emptyExtractor = TwitchExtractor(httpClient = emptyClient)
                assertTrue(
                    "Cold contradictory empty edges with hasNextPage=true and no cached cursor must fail retryably with IOException",
                    emptyExtractor.getPopularRooms(1).exceptionOrNull() is IOException
                )
                assertTrue(
                    "Cold contradictory empty Page 1 must NOT poison supportsPopularPage(2)",
                    emptyExtractor.supportsPopularPage(2)
                )
                // Seed verified cursor A for Page 2; transient error-free empty Page 1 reuses authoritative cursor A,
                // while an explicit edge cursor error still fails with IOException.
                emptyMode = "seed"
                assertEquals(listOf("p1_seed"), emptyExtractor.getPopularRooms(1).getOrThrow().map { it.roomId })
                emptyMode = "clean"
                assertTrue(
                    "Error-free empty edges with hasNextPage=true must succeed when verified cursor A is already cached",
                    emptyExtractor.getPopularRooms(1).getOrThrow().isEmpty()
                )
                emptyMode = "cursor_error"
                assertTrue(
                    "Empty edges with hasNextPage=true and edge cursor error must fail with IOException",
                    emptyExtractor.getPopularRooms(1).exceptionOrNull() is IOException
                )
            }

            // 4) Drifted stale Page 2 returning missing/errored cursor transparently retries on the refreshed cursor!
            run {
                val p1Calls = AtomicInteger(0)
                val bCalls = AtomicInteger(0)
                val staleEntered = CountDownLatch(1)
                val releaseStale = CountDownLatch(1)

                val driftClient = OkHttpClient.Builder()
                    .addInterceptor(Interceptor { chain ->
                        val req = chain.request()
                        val vars = json.parseToJsonElement(readBody(req)).jsonObject["variables"]!!.jsonObject
                        val afterElem = vars["after"]
                        val afterCursor =
                            if (afterElem is JsonNull || afterElem == null) null else (afterElem as JsonPrimitive).content
                        when (afterCursor) {
                            null -> {
                                if (p1Calls.incrementAndGet() == 1) {
                                    jsonResponse(req, popularConnJson(edgeJson("p1_old", "\"A\""), hasNextPage = true))
                                } else {
                                    jsonResponse(req, popularConnJson(edgeJson("p1_new", "\"B\""), hasNextPage = true))
                                }
                            }
                            "A" -> {
                                staleEntered.countDown()
                                assertTrue("Timed out waiting to release drifted stale Page 2", releaseStale.await(5, TimeUnit.SECONDS))
                                jsonResponse(
                                    req,
                                    popularConnJson(
                                        edgesBody = edgeJson("p2_stale_missing_cursor", "null"),
                                        hasNextPage = true,
                                        errorsBody = """[{"message":"stale cursor error","path":["streams","edges",0,"cursor"]}]"""
                                    )
                                )
                            }
                            "B" -> {
                                bCalls.incrementAndGet()
                                jsonResponse(req, popularConnJson(edgeJson("p2_fresh", "\"C_fresh\""), hasNextPage = true))
                            }
                            else -> error("Unexpected cursor in drifted missing-cursor test: $afterCursor")
                        }
                    })
                    .build()

                val driftExtractor = TwitchExtractor(httpClient = driftClient)
                assertEquals(listOf("p1_old"), driftExtractor.getPopularRooms(1).getOrThrow().map { it.roomId })

                val pausedP2 = async(Dispatchers.IO) { driftExtractor.getPopularRooms(2) }
                assertTrue("Drifted Page 2 never reached network", staleEntered.await(3, TimeUnit.SECONDS))

                // Page 1 refreshes cursor A -> B while stale Page 2 (A) is in flight
                assertEquals(listOf("p1_new"), driftExtractor.getPopularRooms(1).getOrThrow().map { it.roomId })

                releaseStale.countDown()
                val recoveredP2 = withTimeout(3_000L) { pausedP2.await().getOrThrow() }.map { it.roomId }
                assertEquals(
                    "Drifted stale Page 2 with missing/errored cursor must transparently retry on cursor B",
                    listOf("p2_fresh"),
                    recoveredP2
                )
                assertEquals(1, bCalls.get())
            }
        }

    @Test
    fun multiCursorCyclesRejectedBeforeCachingForColdWalkAndSequentialCachedPages() =
        runBlocking {
            fun popularPageJson(login: String, endCursor: String, hasNextPage: Boolean): String = """
                {
                  "data": {
                    "streams": {
                      "pageInfo": { "hasNextPage": $hasNextPage },
                      "edges": [
                        {
                          "cursor": "$endCursor",
                          "node": {
                            "id": "id_$login",
                            "title": "Stream $login",
                            "type": "live",
                            "viewersCount": 1800,
                            "previewImageURL": "https://static-cdn.jtvnw.net/$login.jpg",
                            "broadcaster": { "id": "b_$login", "login": "$login", "displayName": "$login", "profileImageURL": "" },
                            "game": { "id": "1", "slug": "just-chatting", "name": "Just Chatting", "displayName": "Just Chatting" }
                          }
                        }
                      ]
                    }
                  }
                }
            """.trimIndent()

            fun categoryPageJson(slug: String, login: String, endCursor: String, hasNextPage: Boolean): String = """
                {
                  "data": {
                    "game": {
                      "id": "g_$slug",
                      "slug": "$slug",
                      "name": "$slug",
                      "displayName": "$slug",
                      "streams": {
                        "pageInfo": { "hasNextPage": $hasNextPage },
                        "edges": [
                          {
                            "cursor": "$endCursor",
                            "node": {
                              "id": "id_$login",
                              "title": "Stream $login",
                              "type": "live",
                              "viewersCount": 1800,
                              "previewImageURL": "https://static-cdn.jtvnw.net/$login.jpg",
                              "broadcaster": { "id": "b_$login", "login": "$login", "displayName": "$login", "profileImageURL": "" },
                              "game": { "id": "g_$slug", "slug": "$slug", "name": "$slug", "displayName": "$slug" }
                            }
                          }
                        ]
                      }
                    }
                  }
                }
            """.trimIndent()

            val category = LiveCategory(
                platform = Platform.TWITCH,
                id = "valorant",
                parentId = "twitch_top",
                name = "VALORANT",
                parentName = "热门品类"
            )

            // 1) Exact Codex Round 10 #17B Repro — Popular cold-start direct Page 4 against A -> B -> A cycle:
            //    MUST fail with IOException at Page 3 BEFORE requesting A a second time (trace: <null>, A, B)
            //    and MUST NOT cache A at Page 4!
            run {
                val healed = AtomicBoolean(false)
                val trace = CopyOnWriteArrayList<String>()
                val client = OkHttpClient.Builder()
                    .addInterceptor(Interceptor { chain ->
                        val req = chain.request()
                        val vars = json.parseToJsonElement(readBody(req)).jsonObject["variables"]!!.jsonObject
                        val afterElem = vars["after"]
                        val afterCursor =
                            if (afterElem is JsonNull || afterElem == null) null else (afterElem as JsonPrimitive).content
                        trace.add(afterCursor ?: "<null>")
                        when (afterCursor) {
                            null -> jsonResponse(req, popularPageJson("p1", "A", hasNextPage = true))
                            "A" -> jsonResponse(req, popularPageJson("p2", "B", hasNextPage = true))
                            "B" -> {
                                if (!healed.get()) {
                                    jsonResponse(req, popularPageJson("p3_cyclic", "A", hasNextPage = true))
                                } else {
                                    jsonResponse(req, popularPageJson("p3_ok", "C", hasNextPage = true))
                                }
                            }
                            "C" -> jsonResponse(req, popularPageJson("p4_ok", "D", hasNextPage = true))
                            else -> error("Unexpected popular cursor in cold-walk A->B->A test: $afterCursor")
                        }
                    })
                    .build()

                val extractor = TwitchExtractor(httpClient = client)
                val failedP4 = extractor.getPopularRooms(4)
                assertTrue(
                    "Cold-start getPopularRooms(4) must fail with IOException on A -> B -> A cycle",
                    failedP4.exceptionOrNull() is IOException
                )
                assertEquals(
                    "Must abort at Page 3 BEFORE requesting cursor A a second time",
                    listOf("<null>", "A", "B"),
                    trace.toList()
                )
                assertTrue(extractor.supportsPopularPage(4))

                // Heal backend: B now advances to C -> Page 4 walks B -> C (proving A was NEVER cached at Page 4!)
                trace.clear()
                healed.set(true)
                assertEquals(listOf("p4_ok"), extractor.getPopularRooms(4).getOrThrow().map { it.roomId })
                assertEquals(listOf("B", "C"), trace.toList())
            }

            // 2) Exact Codex Round 10 #17B Repro — Category cold-start direct Page 4 against A -> B -> A cycle:
            run {
                val healed = AtomicBoolean(false)
                val trace = CopyOnWriteArrayList<String>()
                val client = OkHttpClient.Builder()
                    .addInterceptor(Interceptor { chain ->
                        val req = chain.request()
                        val vars = json.parseToJsonElement(readBody(req)).jsonObject["variables"]!!.jsonObject
                        val slug = (vars["slug"] as JsonPrimitive).content
                        val afterElem = vars["after"]
                        val afterCursor =
                            if (afterElem is JsonNull || afterElem == null) null else (afterElem as JsonPrimitive).content
                        trace.add(afterCursor ?: "<null>")
                        when (afterCursor) {
                            null -> jsonResponse(req, categoryPageJson(slug, "cat_p1", "A", hasNextPage = true))
                            "A" -> jsonResponse(req, categoryPageJson(slug, "cat_p2", "B", hasNextPage = true))
                            "B" -> {
                                if (!healed.get()) {
                                    jsonResponse(req, categoryPageJson(slug, "cat_p3_cyclic", "A", hasNextPage = true))
                                } else {
                                    jsonResponse(req, categoryPageJson(slug, "cat_p3_ok", "C", hasNextPage = true))
                                }
                            }
                            "C" -> jsonResponse(req, categoryPageJson(slug, "cat_p4_ok", "D", hasNextPage = true))
                            else -> error("Unexpected category cursor in cold-walk A->B->A test: $afterCursor")
                        }
                    })
                    .build()

                val extractor = TwitchExtractor(httpClient = client)
                val failedP4 = extractor.getCategoryRooms(category, 4)
                assertTrue(
                    "Cold-start getCategoryRooms(cat, 4) must fail with IOException on A -> B -> A cycle",
                    failedP4.exceptionOrNull() is IOException
                )
                assertEquals(listOf("<null>", "A", "B"), trace.toList())

                trace.clear()
                healed.set(true)
                assertEquals(listOf("cat_p4_ok"), extractor.getCategoryRooms(category, 4).getOrThrow().map { it.roomId })
                assertEquals(listOf("B", "C"), trace.toList())
            }

            // 3) Sequential cached calls (Popular & Category): page 1 (A) -> page 2 (B) -> page 3 (returns A, hasNextPage=true)
            //    Page 3 MUST fail with IOException without caching A for Page 4; once Page 3 returns C, Page 3 & Page 4 succeed!
            run {
                val popHealed = AtomicBoolean(false)
                val popTrace = CopyOnWriteArrayList<String>()
                val popClient = OkHttpClient.Builder()
                    .addInterceptor(Interceptor { chain ->
                        val req = chain.request()
                        val vars = json.parseToJsonElement(readBody(req)).jsonObject["variables"]!!.jsonObject
                        val afterElem = vars["after"]
                        val afterCursor =
                            if (afterElem is JsonNull || afterElem == null) null else (afterElem as JsonPrimitive).content
                        popTrace.add(afterCursor ?: "<null>")
                        when (afterCursor) {
                            null -> jsonResponse(req, popularPageJson("seq_p1", "A", hasNextPage = true))
                            "A" -> jsonResponse(req, popularPageJson("seq_p2", "B", hasNextPage = true))
                            "B" -> {
                                if (!popHealed.get()) {
                                    jsonResponse(req, popularPageJson("seq_p3_cyclic", "A", hasNextPage = true))
                                } else {
                                    jsonResponse(req, popularPageJson("seq_p3_ok", "C", hasNextPage = true))
                                }
                            }
                            "C" -> jsonResponse(req, popularPageJson("seq_p4_ok", "D", hasNextPage = true))
                            else -> error("Unexpected popular cursor in sequential cycle test: $afterCursor")
                        }
                    })
                    .build()

                val popExtractor = TwitchExtractor(httpClient = popClient)
                assertEquals(listOf("seq_p1"), popExtractor.getPopularRooms(1).getOrThrow().map { it.roomId })
                assertEquals(listOf("seq_p2"), popExtractor.getPopularRooms(2).getOrThrow().map { it.roomId })
                val popP3Fail = popExtractor.getPopularRooms(3)
                assertTrue(
                    "Sequential popular Page 3 returning upstream cursor A must fail with IOException",
                    popP3Fail.exceptionOrNull() is IOException
                )
                // Prove A was NOT cached for Page 4: calling getPopularRooms(4) while still broken walks B -> fails at Page 3 (NEVER requests A!)
                popTrace.clear()
                assertTrue(popExtractor.getPopularRooms(4).exceptionOrNull() is IOException)
                assertEquals("Page 4 must NOT have cached A; it must re-try Page 3 via B", listOf("B"), popTrace.toList())

                // Heal Page 3 -> C: Page 3 and Page 4 now succeed cleanly
                popTrace.clear()
                popHealed.set(true)
                assertEquals(listOf("seq_p3_ok"), popExtractor.getPopularRooms(3).getOrThrow().map { it.roomId })
                assertEquals(listOf("seq_p4_ok"), popExtractor.getPopularRooms(4).getOrThrow().map { it.roomId })
                assertEquals(listOf("B", "C"), popTrace.toList())

                // Same sequential test for Category rooms
                val catHealed = AtomicBoolean(false)
                val catTrace = CopyOnWriteArrayList<String>()
                val catClient = OkHttpClient.Builder()
                    .addInterceptor(Interceptor { chain ->
                        val req = chain.request()
                        val vars = json.parseToJsonElement(readBody(req)).jsonObject["variables"]!!.jsonObject
                        val slug = (vars["slug"] as JsonPrimitive).content
                        val afterElem = vars["after"]
                        val afterCursor =
                            if (afterElem is JsonNull || afterElem == null) null else (afterElem as JsonPrimitive).content
                        catTrace.add(afterCursor ?: "<null>")
                        when (afterCursor) {
                            null -> jsonResponse(req, categoryPageJson(slug, "cat_seq_p1", "A", hasNextPage = true))
                            "A" -> jsonResponse(req, categoryPageJson(slug, "cat_seq_p2", "B", hasNextPage = true))
                            "B" -> {
                                if (!catHealed.get()) {
                                    jsonResponse(req, categoryPageJson(slug, "cat_seq_p3_cyclic", "A", hasNextPage = true))
                                } else {
                                    jsonResponse(req, categoryPageJson(slug, "cat_seq_p3_ok", "C", hasNextPage = true))
                                }
                            }
                            "C" -> jsonResponse(req, categoryPageJson(slug, "cat_seq_p4_ok", "D", hasNextPage = true))
                            else -> error("Unexpected category cursor in sequential cycle test: $afterCursor")
                        }
                    })
                    .build()

                val catExtractor = TwitchExtractor(httpClient = catClient)
                assertEquals(listOf("cat_seq_p1"), catExtractor.getCategoryRooms(category, 1).getOrThrow().map { it.roomId })
                assertEquals(listOf("cat_seq_p2"), catExtractor.getCategoryRooms(category, 2).getOrThrow().map { it.roomId })
                assertTrue(catExtractor.getCategoryRooms(category, 3).exceptionOrNull() is IOException)
                catTrace.clear()
                assertTrue(catExtractor.getCategoryRooms(category, 4).exceptionOrNull() is IOException)
                assertEquals(listOf("B"), catTrace.toList())

                catTrace.clear()
                catHealed.set(true)
                assertEquals(listOf("cat_seq_p3_ok"), catExtractor.getCategoryRooms(category, 3).getOrThrow().map { it.roomId })
                assertEquals(listOf("cat_seq_p4_ok"), catExtractor.getCategoryRooms(category, 4).getOrThrow().map { it.roomId })
                assertEquals(listOf("B", "C"), catTrace.toList())
            }

            // 4) 3-cursor cycle A -> B -> C -> A on cold-start direct Page 5 (Popular & Category):
            //    MUST be rejected at Page 4 (trace: <null>, A, B, C) before caching A at Page 5!
            run {
                val popTrace = CopyOnWriteArrayList<String>()
                val pop3Client = OkHttpClient.Builder()
                    .addInterceptor(Interceptor { chain ->
                        val req = chain.request()
                        val vars = json.parseToJsonElement(readBody(req)).jsonObject["variables"]!!.jsonObject
                        val afterElem = vars["after"]
                        val afterCursor =
                            if (afterElem is JsonNull || afterElem == null) null else (afterElem as JsonPrimitive).content
                        popTrace.add(afterCursor ?: "<null>")
                        when (afterCursor) {
                            null -> jsonResponse(req, popularPageJson("c3_p1", "A", hasNextPage = true))
                            "A" -> jsonResponse(req, popularPageJson("c3_p2", "B", hasNextPage = true))
                            "B" -> jsonResponse(req, popularPageJson("c3_p3", "C", hasNextPage = true))
                            "C" -> jsonResponse(req, popularPageJson("c3_p4_loop", "A", hasNextPage = true))
                            else -> error("Unexpected popular cursor in 3-cursor cycle: $afterCursor")
                        }
                    })
                    .build()

                val pop3Extractor = TwitchExtractor(httpClient = pop3Client)
                assertTrue(
                    "3-cursor cycle A -> B -> C -> A must fail with IOException at Page 4",
                    pop3Extractor.getPopularRooms(5).exceptionOrNull() is IOException
                )
                assertEquals(listOf("<null>", "A", "B", "C"), popTrace.toList())

                // Re-calling Page 5 resumes from Page 4 (C) and fails again without ever caching A at Page 5
                popTrace.clear()
                assertTrue(pop3Extractor.getPopularRooms(5).exceptionOrNull() is IOException)
                assertEquals(listOf("C"), popTrace.toList())

                val catTrace = CopyOnWriteArrayList<String>()
                val cat3Client = OkHttpClient.Builder()
                    .addInterceptor(Interceptor { chain ->
                        val req = chain.request()
                        val vars = json.parseToJsonElement(readBody(req)).jsonObject["variables"]!!.jsonObject
                        val slug = (vars["slug"] as JsonPrimitive).content
                        val afterElem = vars["after"]
                        val afterCursor =
                            if (afterElem is JsonNull || afterElem == null) null else (afterElem as JsonPrimitive).content
                        catTrace.add(afterCursor ?: "<null>")
                        when (afterCursor) {
                            null -> jsonResponse(req, categoryPageJson(slug, "cat_c3_p1", "A", hasNextPage = true))
                            "A" -> jsonResponse(req, categoryPageJson(slug, "cat_c3_p2", "B", hasNextPage = true))
                            "B" -> jsonResponse(req, categoryPageJson(slug, "cat_c3_p3", "C", hasNextPage = true))
                            "C" -> jsonResponse(req, categoryPageJson(slug, "cat_c3_p4_loop", "A", hasNextPage = true))
                            else -> error("Unexpected category cursor in 3-cursor cycle: $afterCursor")
                        }
                    })
                    .build()

                val cat3Extractor = TwitchExtractor(httpClient = cat3Client)
                assertTrue(cat3Extractor.getCategoryRooms(category, 5).exceptionOrNull() is IOException)
                assertEquals(listOf("<null>", "A", "B", "C"), catTrace.toList())
            }

            // 5) Control: valid hasNextPage=false returning upstream cursor A on Page 3 succeeds and marks feed end,
            //    and drifted stale Page 3 returning cyclic cursor A retries cleanly on new cursor B_new!
            run {
                val endClient = OkHttpClient.Builder()
                    .addInterceptor(Interceptor { chain ->
                        val req = chain.request()
                        val vars = json.parseToJsonElement(readBody(req)).jsonObject["variables"]!!.jsonObject
                        val afterElem = vars["after"]
                        val afterCursor =
                            if (afterElem is JsonNull || afterElem == null) null else (afterElem as JsonPrimitive).content
                        when (afterCursor) {
                            null -> jsonResponse(req, popularPageJson("end_p1", "A", hasNextPage = true))
                            "A" -> jsonResponse(req, popularPageJson("end_p2", "B", hasNextPage = true))
                            "B" -> jsonResponse(req, popularPageJson("end_p3", "A", hasNextPage = false))
                            else -> error("Unexpected cursor in hasNextPage=false control: $afterCursor")
                        }
                    })
                    .build()

                val endExtractor = TwitchExtractor(httpClient = endClient)
                assertEquals(listOf("end_p3"), endExtractor.getPopularRooms(3).getOrThrow().map { it.roomId })
                assertFalse("hasNextPage=false must still mark feed end even if last edge cursor repeats A", endExtractor.supportsPopularPage(4))

                val page2Calls = AtomicInteger(0)
                val bNewCalls = AtomicInteger(0)
                val staleP3Entered = CountDownLatch(1)
                val releaseStaleP3 = CountDownLatch(1)
                val driftCycleClient = OkHttpClient.Builder()
                    .addInterceptor(Interceptor { chain ->
                        val req = chain.request()
                        val vars = json.parseToJsonElement(readBody(req)).jsonObject["variables"]!!.jsonObject
                        val afterElem = vars["after"]
                        val afterCursor =
                            if (afterElem is JsonNull || afterElem == null) null else (afterElem as JsonPrimitive).content
                        when (afterCursor) {
                            null -> jsonResponse(req, popularPageJson("dc_p1", "A", hasNextPage = true))
                            "A" -> {
                                if (page2Calls.incrementAndGet() == 1) {
                                    jsonResponse(req, popularPageJson("dc_p2_old", "B_old", hasNextPage = true))
                                } else {
                                    jsonResponse(req, popularPageJson("dc_p2_new", "B_new", hasNextPage = true))
                                }
                            }
                            "B_old" -> {
                                staleP3Entered.countDown()
                                assertTrue("Timed out waiting to release drifted cyclic Page 3", releaseStaleP3.await(5, TimeUnit.SECONDS))
                                jsonResponse(req, popularPageJson("dc_p3_stale_cycle", "A", hasNextPage = true))
                            }
                            "B_new" -> {
                                bNewCalls.incrementAndGet()
                                jsonResponse(req, popularPageJson("dc_p3_fresh", "C_new", hasNextPage = true))
                            }
                            else -> error("Unexpected cursor in drifted cycle control: $afterCursor")
                        }
                    })
                    .build()

                val driftCycleExtractor = TwitchExtractor(httpClient = driftCycleClient)
                assertEquals(listOf("dc_p1"), driftCycleExtractor.getPopularRooms(1).getOrThrow().map { it.roomId })
                assertEquals(listOf("dc_p2_old"), driftCycleExtractor.getPopularRooms(2).getOrThrow().map { it.roomId })

                val pausedP3 = async(Dispatchers.IO) { driftCycleExtractor.getPopularRooms(3) }
                assertTrue("Drifted cyclic Page 3 never reached network", staleP3Entered.await(3, TimeUnit.SECONDS))

                // Page 2 refreshes B_old -> B_new while Page 3 (B_old) is in flight
                assertEquals(listOf("dc_p2_new"), driftCycleExtractor.getPopularRooms(2).getOrThrow().map { it.roomId })
                releaseStaleP3.countDown()

                assertEquals(
                    "Drifted stale Page 3 returning cyclic cursor A must retry cleanly on B_new",
                    listOf("dc_p3_fresh"),
                    withTimeout(3_000L) { pausedP3.await().getOrThrow() }.map { it.roomId }
                )
                assertEquals(1, bNewCalls.get())
            }
        }

    @Test
    fun errorFreeEmptyPageWithHasNextPageTruePreservesVerifiedDownstreamCursorWhileExplicitEndCommitsSentinel() =
        runBlocking {
            fun edgeJson(login: String, cursor: String): String = """
                {
                  "cursor": "$cursor",
                  "node": {
                    "id": "id_$login",
                    "title": "Stream $login",
                    "type": "live",
                    "viewersCount": 1900,
                    "previewImageURL": "https://static-cdn.jtvnw.net/$login.jpg",
                    "broadcaster": { "id": "b_$login", "login": "$login", "displayName": "$login", "profileImageURL": "" },
                    "game": { "id": "g_valorant", "slug": "valorant", "name": "VALORANT", "displayName": "VALORANT" }
                  }
                }
            """.trimIndent()

            fun popularConnJson(edgesBody: String, hasNextPage: Boolean?): String {
                val pageInfoPart = if (hasNextPage != null) """"pageInfo":{"hasNextPage":$hasNextPage},""" else ""
                return """{"data":{"streams":{${pageInfoPart}"edges":[$edgesBody]}}}"""
            }

            fun categoryConnJson(slug: String, edgesBody: String, hasNextPage: Boolean?): String {
                val pageInfoPart = if (hasNextPage != null) """"pageInfo":{"hasNextPage":$hasNextPage},""" else ""
                return """{"data":{"game":{"id":"g_$slug","slug":"$slug","name":"$slug","displayName":"$slug","streams":{${pageInfoPart}"edges":[$edgesBody]}}}}"""
            }

            val category = LiveCategory(
                platform = Platform.TWITCH,
                id = "valorant",
                parentId = "twitch_top",
                name = "VALORANT",
                parentName = "热门品类"
            )

            // 1) Exact Codex Round 11 #17A Repro — Popular streams:
            //    Page 1 (A) -> Page 2 (B) -> Page 3 (p3_room).
            //    Re-fetch Page 2 returning edges=[], hasNextPage=true, NO errors ->
            //    returns emptyList(), preserves Page 3 cursor B (and Page 2 members),
            //    so immediate getPopularRooms(3) requests B directly (NOT A!) and returns [p3_room].
            //    Also verify non-empty Page 2 with omitted pageInfo and transient empty Page 1 preserve B,
            //    while explicit hasNextPage=false DOES commit END_SENTINEL.
            run {
                var p1Mode = "normal"
                var p2Mode = "normal"
                val trace = CopyOnWriteArrayList<String>()
                val client = OkHttpClient.Builder()
                    .addInterceptor(Interceptor { chain ->
                        val req = chain.request()
                        val vars = json.parseToJsonElement(readBody(req)).jsonObject["variables"]!!.jsonObject
                        val afterElem = vars["after"]
                        val afterCursor =
                            if (afterElem is JsonNull || afterElem == null) null else (afterElem as JsonPrimitive).content
                        trace.add(afterCursor ?: "<null>")
                        when (afterCursor) {
                            null -> when (p1Mode) {
                                "normal" -> jsonResponse(req, popularConnJson(edgeJson("p1_room", "A"), hasNextPage = true))
                                "transient_empty" -> jsonResponse(req, popularConnJson(edgesBody = "", hasNextPage = true))
                                "explicit_end" -> jsonResponse(req, popularConnJson(edgesBody = "", hasNextPage = false))
                                else -> error("Unknown p1Mode: $p1Mode")
                            }
                            "A" -> when (p2Mode) {
                                "normal" -> jsonResponse(req, popularConnJson(edgeJson("p2_room", "B"), hasNextPage = true))
                                "transient_empty" -> jsonResponse(req, popularConnJson(edgesBody = "", hasNextPage = true))
                                "omitted_page_info" -> jsonResponse(req, popularConnJson(edgeJson("p2_room", "B"), hasNextPage = null))
                                "explicit_end" -> jsonResponse(req, popularConnJson(edgesBody = "", hasNextPage = false))
                                else -> error("Unknown p2Mode: $p2Mode")
                            }
                            "B" -> jsonResponse(
                                req,
                                popularConnJson(
                                    edgesBody = "${edgeJson("p2_room", "B_dup")},${edgeJson("p3_room", "C")}",
                                    hasNextPage = true
                                )
                            )
                            else -> error("Unexpected popular cursor in #17A test: $afterCursor")
                        }
                    })
                    .build()

                val extractor = TwitchExtractor(httpClient = client)
                assertEquals(listOf("p1_room"), extractor.getPopularRooms(1).getOrThrow().map { it.roomId })
                assertEquals(listOf("p2_room"), extractor.getPopularRooms(2).getOrThrow().map { it.roomId })
                assertEquals(listOf("p3_room"), extractor.getPopularRooms(3).getOrThrow().map { it.roomId })

                // Re-fetch Page 2 with error-free edges=[], hasNextPage=true
                trace.clear()
                p2Mode = "transient_empty"
                assertEquals(emptyList<String>(), extractor.getPopularRooms(2).getOrThrow().map { it.roomId })
                assertTrue("supportsPopularPage(3) must remain true after transient empty Page 2", extractor.supportsPopularPage(3))

                // Immediate Page 3 must use preserved cursor B directly (NOT re-request A!) and still dedupe p2_room
                assertEquals(listOf("p3_room"), extractor.getPopularRooms(3).getOrThrow().map { it.roomId })
                assertEquals(listOf("A", "B"), trace.toList())

                // Non-empty Page 2 with omitted pageInfo also preserves verified cursor B
                trace.clear()
                p2Mode = "omitted_page_info"
                assertEquals(listOf("p2_room"), extractor.getPopularRooms(2).getOrThrow().map { it.roomId })
                assertEquals(listOf("p3_room"), extractor.getPopularRooms(3).getOrThrow().map { it.roomId })
                assertEquals(listOf("A", "B"), trace.toList())

                // Ambiguous empty Page 1 (edges=[], hasNextPage=true) preserves active committed session (A & B)
                trace.clear()
                p1Mode = "transient_empty"
                assertEquals(emptyList<String>(), extractor.getPopularRooms(1).getOrThrow().map { it.roomId })
                assertEquals(listOf("p3_room"), extractor.getPopularRooms(3).getOrThrow().map { it.roomId })
                assertEquals(listOf("<null>", "B"), trace.toList())

                // Explicit end control on Page 2: edges=[], hasNextPage=false DOES commit END_SENTINEL
                trace.clear()
                p2Mode = "explicit_end"
                assertEquals(emptyList<String>(), extractor.getPopularRooms(2).getOrThrow().map { it.roomId })
                assertFalse("Explicit hasNextPage=false on Page 2 must mark supportsPopularPage(3) false", extractor.supportsPopularPage(3))
                assertEquals(emptyList<String>(), extractor.getPopularRooms(3).getOrThrow().map { it.roomId })
                assertEquals("Page 3 after explicit end must short-circuit without hitting network", listOf("A"), trace.toList())

                // Explicit end control on Page 1: edges=[], hasNextPage=false DOES commit END_SENTINEL
                trace.clear()
                p1Mode = "explicit_end"
                assertEquals(emptyList<String>(), extractor.getPopularRooms(1).getOrThrow().map { it.roomId })
                assertFalse("Explicit hasNextPage=false on Page 1 must mark supportsPopularPage(2) false", extractor.supportsPopularPage(2))
                assertEquals(emptyList<String>(), extractor.getPopularRooms(2).getOrThrow().map { it.roomId })
                assertEquals(listOf("<null>"), trace.toList())
            }

            // 2) Exact Codex Round 11 #17A Repro — Category streams (plus explicit end control):
            run {
                var p1Mode = "normal"
                var p2Mode = "normal"
                val trace = CopyOnWriteArrayList<String>()
                val client = OkHttpClient.Builder()
                    .addInterceptor(Interceptor { chain ->
                        val req = chain.request()
                        val vars = json.parseToJsonElement(readBody(req)).jsonObject["variables"]!!.jsonObject
                        val slug = (vars["slug"] as JsonPrimitive).content
                        val afterElem = vars["after"]
                        val afterCursor =
                            if (afterElem is JsonNull || afterElem == null) null else (afterElem as JsonPrimitive).content
                        trace.add(afterCursor ?: "<null>")
                        when (afterCursor) {
                            null -> when (p1Mode) {
                                "normal" -> jsonResponse(req, categoryConnJson(slug, edgeJson("cat_p1", "A"), hasNextPage = true))
                                "transient_empty" -> jsonResponse(req, categoryConnJson(slug, edgesBody = "", hasNextPage = true))
                                else -> error("Unknown category p1Mode: $p1Mode")
                            }
                            "A" -> when (p2Mode) {
                                "normal" -> jsonResponse(req, categoryConnJson(slug, edgeJson("cat_p2", "B"), hasNextPage = true))
                                "transient_empty" -> jsonResponse(req, categoryConnJson(slug, edgesBody = "", hasNextPage = true))
                                "explicit_end" -> jsonResponse(req, categoryConnJson(slug, edgesBody = "", hasNextPage = false))
                                else -> error("Unknown category p2Mode: $p2Mode")
                            }
                            "B" -> jsonResponse(
                                req,
                                categoryConnJson(
                                    slug = slug,
                                    edgesBody = "${edgeJson("cat_p2", "B_dup")},${edgeJson("cat_p3", "C")}",
                                    hasNextPage = true
                                )
                            )
                            else -> error("Unexpected category cursor in #17A test: $afterCursor")
                        }
                    })
                    .build()

                val extractor = TwitchExtractor(httpClient = client)
                assertEquals(listOf("cat_p1"), extractor.getCategoryRooms(category, 1).getOrThrow().map { it.roomId })
                assertEquals(listOf("cat_p2"), extractor.getCategoryRooms(category, 2).getOrThrow().map { it.roomId })
                assertEquals(listOf("cat_p3"), extractor.getCategoryRooms(category, 3).getOrThrow().map { it.roomId })

                trace.clear()
                p2Mode = "transient_empty"
                assertEquals(emptyList<String>(), extractor.getCategoryRooms(category, 2).getOrThrow().map { it.roomId })
                assertEquals(listOf("cat_p3"), extractor.getCategoryRooms(category, 3).getOrThrow().map { it.roomId })
                assertEquals(listOf("A", "B"), trace.toList())

                trace.clear()
                p1Mode = "transient_empty"
                assertEquals(emptyList<String>(), extractor.getCategoryRooms(category, 1).getOrThrow().map { it.roomId })
                assertEquals(listOf("cat_p3"), extractor.getCategoryRooms(category, 3).getOrThrow().map { it.roomId })
                assertEquals(listOf("<null>", "B"), trace.toList())

                // Explicit end control: category Page 2 edges=[], hasNextPage=false short-circuits Page 3
                trace.clear()
                p2Mode = "explicit_end"
                assertEquals(emptyList<String>(), extractor.getCategoryRooms(category, 2).getOrThrow().map { it.roomId })
                assertEquals(emptyList<String>(), extractor.getCategoryRooms(category, 3).getOrThrow().map { it.roomId })
                assertEquals(listOf("A"), trace.toList())
            }
        }

    @Test
    fun longCursorCyclePastLruEvictionRejectedAcrossFullSupportedRangeAndEnforcesMaxPageBound() =
        runBlocking {
            fun popularPageJson(login: String, endCursor: String, hasNextPage: Boolean): String = """
                {
                  "data": {
                    "streams": {
                      "pageInfo": { "hasNextPage": $hasNextPage },
                      "edges": [
                        {
                          "cursor": "$endCursor",
                          "node": {
                            "id": "id_$login",
                            "title": "Stream $login",
                            "type": "live",
                            "viewersCount": 2100,
                            "previewImageURL": "https://static-cdn.jtvnw.net/$login.jpg",
                            "broadcaster": { "id": "b_$login", "login": "$login", "displayName": "$login", "profileImageURL": "" },
                            "game": { "id": "1", "slug": "just-chatting", "name": "Just Chatting", "displayName": "Just Chatting" }
                          }
                        }
                      ]
                    }
                  }
                }
            """.trimIndent()

            fun categoryPageJson(slug: String, login: String, endCursor: String, hasNextPage: Boolean): String = """
                {
                  "data": {
                    "game": {
                      "id": "g_$slug",
                      "slug": "$slug",
                      "name": "$slug",
                      "displayName": "$slug",
                      "streams": {
                        "pageInfo": { "hasNextPage": $hasNextPage },
                        "edges": [
                          {
                            "cursor": "$endCursor",
                            "node": {
                              "id": "id_$login",
                              "title": "Stream $login",
                              "type": "live",
                              "viewersCount": 2100,
                              "previewImageURL": "https://static-cdn.jtvnw.net/$login.jpg",
                              "broadcaster": { "id": "b_$login", "login": "$login", "displayName": "$login", "profileImageURL": "" },
                              "game": { "id": "g_$slug", "slug": "$slug", "name": "$slug", "displayName": "$slug" }
                            }
                          }
                        ]
                      }
                    }
                  }
                }
            """.trimIndent()

            val category = LiveCategory(
                platform = Platform.TWITCH,
                id = "valorant",
                parentId = "twitch_top",
                name = "VALORANT",
                parentName = "热门品类"
            )

            // 1) Exact Codex Round 11 #17B Repro — Popular streams (> 16 pages LRU eviction):
            //    Walk Page 1 (C1) -> Page 2 (C2) -> ... -> Page 17 (C17) [evicts 2 -> C1 from 16-entry LRU].
            //    Page 18 (after = C17) returns C1 with hasNextPage = true ->
            //    MUST fail with IOException BEFORE caching C1 for Page 19, and Page 19 must NOT request C1!
            //    Recovery control: once Page 18 returns C18, Page 18 and Page 19 succeed cleanly.
            run {
                val healed = AtomicBoolean(false)
                val trace = CopyOnWriteArrayList<String>()
                val client = OkHttpClient.Builder()
                    .addInterceptor(Interceptor { chain ->
                        val req = chain.request()
                        val vars = json.parseToJsonElement(readBody(req)).jsonObject["variables"]!!.jsonObject
                        val afterElem = vars["after"]
                        val afterCursor =
                            if (afterElem is JsonNull || afterElem == null) null else (afterElem as JsonPrimitive).content
                        trace.add(afterCursor ?: "<null>")
                        val pageIdx = if (afterCursor == null) {
                            1
                        } else {
                            afterCursor.removePrefix("C").toIntOrNull()
                                ?.plus(1)
                                ?: error("Unexpected popular cursor in #17B test: $afterCursor")
                        }
                        when (pageIdx) {
                            18 -> {
                                if (!healed.get()) {
                                    jsonResponse(req, popularPageJson("p18_loop", "C1", hasNextPage = true))
                                } else {
                                    jsonResponse(req, popularPageJson("p18_ok", "C18", hasNextPage = true))
                                }
                            }
                            else -> jsonResponse(req, popularPageJson("p$pageIdx", "C$pageIdx", hasNextPage = true))
                        }
                    })
                    .build()

                val extractor = TwitchExtractor(httpClient = client)
                for (p in 1..17) {
                    assertEquals(listOf("p$p"), extractor.getPopularRooms(p).getOrThrow().map { it.roomId })
                }

                // Page 18 returning evicted upstream cursor C1 MUST fail with IOException before caching
                trace.clear()
                assertTrue(
                    "Popular Page 18 returning evicted upstream cursor C1 must fail with IOException",
                    extractor.getPopularRooms(18).exceptionOrNull() is IOException
                )
                assertEquals(listOf("C17"), trace.toList())

                // Calling Page 19 while Page 18 is still broken must NOT use C1 (retries Page 18 via C17 and fails)
                trace.clear()
                assertTrue(
                    "Popular Page 19 must not have cached C1 from rejected Page 18",
                    extractor.getPopularRooms(19).exceptionOrNull() is IOException
                )
                assertEquals(listOf("C17"), trace.toList())

                // Recovery control: Page 18 now returns fresh C18 -> Page 18 and Page 19 succeed cleanly
                trace.clear()
                healed.set(true)
                assertEquals(listOf("p18_ok"), extractor.getPopularRooms(18).getOrThrow().map { it.roomId })
                assertEquals(listOf("p19"), extractor.getPopularRooms(19).getOrThrow().map { it.roomId })
                assertEquals(listOf("C17", "C18"), trace.toList())
            }

            // 2) Exact Codex Round 11 #17B Repro — Category streams (> 16 pages LRU eviction + recovery):
            run {
                val healed = AtomicBoolean(false)
                val trace = CopyOnWriteArrayList<String>()
                val client = OkHttpClient.Builder()
                    .addInterceptor(Interceptor { chain ->
                        val req = chain.request()
                        val vars = json.parseToJsonElement(readBody(req)).jsonObject["variables"]!!.jsonObject
                        val slug = (vars["slug"] as JsonPrimitive).content
                        val afterElem = vars["after"]
                        val afterCursor =
                            if (afterElem is JsonNull || afterElem == null) null else (afterElem as JsonPrimitive).content
                        trace.add(afterCursor ?: "<null>")
                        val pageIdx = if (afterCursor == null) {
                            1
                        } else {
                            afterCursor.removePrefix("C").toIntOrNull()
                                ?.plus(1)
                                ?: error("Unexpected category cursor in #17B test: $afterCursor")
                        }
                        when (pageIdx) {
                            18 -> {
                                if (!healed.get()) {
                                    jsonResponse(req, categoryPageJson(slug, "cat_p18_loop", "C1", hasNextPage = true))
                                } else {
                                    jsonResponse(req, categoryPageJson(slug, "cat_p18_ok", "C18", hasNextPage = true))
                                }
                            }
                            else -> jsonResponse(req, categoryPageJson(slug, "cat_p$pageIdx", "C$pageIdx", hasNextPage = true))
                        }
                    })
                    .build()

                val extractor = TwitchExtractor(httpClient = client)
                for (p in 1..17) {
                    assertEquals(listOf("cat_p$p"), extractor.getCategoryRooms(category, p).getOrThrow().map { it.roomId })
                }

                trace.clear()
                assertTrue(
                    "Category Page 18 returning evicted upstream cursor C1 must fail with IOException",
                    extractor.getCategoryRooms(category, 18).exceptionOrNull() is IOException
                )
                assertEquals(listOf("C17"), trace.toList())

                trace.clear()
                assertTrue(
                    "Category Page 19 must not have cached C1 from rejected Page 18",
                    extractor.getCategoryRooms(category, 19).exceptionOrNull() is IOException
                )
                assertEquals(listOf("C17"), trace.toList())

                trace.clear()
                healed.set(true)
                assertEquals(listOf("cat_p18_ok"), extractor.getCategoryRooms(category, 18).getOrThrow().map { it.roomId })
                assertEquals(listOf("cat_p19"), extractor.getCategoryRooms(category, 19).getOrThrow().map { it.roomId })
                assertEquals(listOf("C17", "C18"), trace.toList())
            }

            // 3) Full supported pagination upper bound (MAX_GENERATION_CURSOR_HISTORY + 1) and zero-request cap past bound:
            run {
                val maxSupportedPage = TwitchExtractor.MAX_GENERATION_CURSOR_HISTORY + 1
                val overBoundPage = maxSupportedPage + 1
                val boundaryHealed = AtomicBoolean(false)
                val requestCount = AtomicInteger(0)

                val client = OkHttpClient.Builder()
                    .addInterceptor(Interceptor { chain ->
                        requestCount.incrementAndGet()
                        val req = chain.request()
                        val body = readBody(req)
                        val vars = json.parseToJsonElement(body).jsonObject["variables"]!!.jsonObject
                        val afterElem = vars["after"]
                        val afterCursor =
                            if (afterElem is JsonNull || afterElem == null) null else (afterElem as JsonPrimitive).content
                        val isCategory = body.contains("CategoryStreams")
                        val slug = (vars["slug"] as? JsonPrimitive)?.content.orEmpty()
                        val pageIdx = if (afterCursor == null) {
                            1
                        } else {
                            afterCursor.removePrefix("C").toIntOrNull()
                                ?: error("Unexpected cursor at boundary test: $afterCursor")
                        }.let { if (afterCursor == null) 1 else it + 1 }

                        val endCursor = if (pageIdx == maxSupportedPage && !boundaryHealed.get()) {
                            "C1"
                        } else {
                            "C$pageIdx"
                        }
                        val payload = if (isCategory) {
                            categoryPageJson(slug, "bound_cat_p$pageIdx", endCursor, hasNextPage = true)
                        } else {
                            popularPageJson("bound_p$pageIdx", endCursor, hasNextPage = true)
                        }
                        jsonResponse(req, payload)
                    })
                    .build()

                val extractor = TwitchExtractor(httpClient = client)

                // Cold over-bound check: supportsPopularPage returns false and fetches issue 0 requests
                assertFalse(
                    "supportsPopularPage($overBoundPage) must return false past MAX_GENERATION_CURSOR_HISTORY + 1",
                    extractor.supportsPopularPage(overBoundPage)
                )
                assertEquals(emptyList<String>(), extractor.getPopularRooms(overBoundPage).getOrThrow().map { it.roomId })
                assertEquals(emptyList<String>(), extractor.getCategoryRooms(category, overBoundPage).getOrThrow().map { it.roomId })
                assertEquals("Over-bound requests must not hit network", 0, requestCount.get())

                // Walk popular all the way to maxSupportedPage - 1 (recording MAX_GENERATION_CURSOR_HISTORY cursors)
                for (p in 1 until maxSupportedPage) {
                    assertEquals(listOf("bound_p$p"), extractor.getPopularRooms(p).getOrThrow().map { it.roomId })
                }
                assertTrue(
                    "Last supported page ($maxSupportedPage) must still be supported",
                    extractor.supportsPopularPage(maxSupportedPage)
                )

                // Even on the final supported page (257), C1 from Page 1 is STILL detected as a cycle!
                assertTrue(
                    "Cycle back to C1 on final supported page ($maxSupportedPage) must still fail with IOException",
                    extractor.getPopularRooms(maxSupportedPage).exceptionOrNull() is IOException
                )

                // Heal final supported page -> succeeds, while overBoundPage (258) terminates cleanly with 0 requests!
                boundaryHealed.set(true)
                assertEquals(
                    listOf("bound_p$maxSupportedPage"),
                    extractor.getPopularRooms(maxSupportedPage).getOrThrow().map { it.roomId }
                )
                val callsBeforeOverBound = requestCount.get()
                assertFalse(
                    "supportsPopularPage($overBoundPage) must return false after walking to maxSupportedPage",
                    extractor.supportsPopularPage(overBoundPage)
                )
                assertEquals(emptyList<String>(), extractor.getPopularRooms(overBoundPage).getOrThrow().map { it.roomId })
                assertEquals("Popular over-bound page after full walk must issue 0 requests", callsBeforeOverBound, requestCount.get())

                // Same full-range cycle & upper-bound check for Category streams
                boundaryHealed.set(false)
                for (p in 1 until maxSupportedPage) {
                    assertEquals(listOf("bound_cat_p$p"), extractor.getCategoryRooms(category, p).getOrThrow().map { it.roomId })
                }
                assertTrue(
                    "Category cycle back to C1 on final supported page ($maxSupportedPage) must fail with IOException",
                    extractor.getCategoryRooms(category, maxSupportedPage).exceptionOrNull() is IOException
                )
                boundaryHealed.set(true)
                assertEquals(
                    listOf("bound_cat_p$maxSupportedPage"),
                    extractor.getCategoryRooms(category, maxSupportedPage).getOrThrow().map { it.roomId }
                )
                val catCallsBeforeOverBound = requestCount.get()
                assertEquals(emptyList<String>(), extractor.getCategoryRooms(category, overBoundPage).getOrThrow().map { it.roomId })
                assertEquals("Category over-bound page after full walk must issue 0 requests", catCallsBeforeOverBound, requestCount.get())
            }

            // 4) Cold-walk across the 16-entry LRU eviction boundary (walk Pages 1..16, jump directly to Page 19
            //    where Page 17 -> C17 evicts 2 -> C1 and Page 18 returns C1): MUST fail at Page 18 before requesting C1!
            run {
                val trace = CopyOnWriteArrayList<String>()
                val client = OkHttpClient.Builder()
                    .addInterceptor(Interceptor { chain ->
                        val req = chain.request()
                        val vars = json.parseToJsonElement(readBody(req)).jsonObject["variables"]!!.jsonObject
                        val afterElem = vars["after"]
                        val afterCursor =
                            if (afterElem is JsonNull || afterElem == null) null else (afterElem as JsonPrimitive).content
                        trace.add(afterCursor ?: "<null>")
                        val pageIdx = if (afterCursor == null) {
                            1
                        } else {
                            afterCursor.removePrefix("C").toIntOrNull()
                                ?.plus(1)
                                ?: error("Unexpected cursor in cold-walk LRU cycle test: $afterCursor")
                        }
                        val nextCur = if (pageIdx == 18) "C1" else "C$pageIdx"
                        jsonResponse(req, popularPageJson("cw_p$pageIdx", nextCur, hasNextPage = true))
                    })
                    .build()

                val extractor = TwitchExtractor(httpClient = client)
                for (p in 1..16) {
                    assertEquals(listOf("cw_p$p"), extractor.getPopularRooms(p).getOrThrow().map { it.roomId })
                }
                trace.clear()
                assertTrue(
                    "Cold-walk jumping Page 16 -> Page 19 must reject evicted upstream cursor C1 at Page 18",
                    extractor.getPopularRooms(19).exceptionOrNull() is IOException
                )
                assertEquals(
                    "Cold-walk must stop at Page 18 (C17) without requesting C1",
                    listOf("C16", "C17"),
                    trace.toList()
                )
            }
        }

    @Test
    fun invalidErroredOrNonBooleanPageInfoHasNextPagePreservesVerifiedCursorsWhileValidBooleansCommitNormally() =
        runBlocking {
            fun edgeJson(login: String, cursor: String?): String {
                val cursorLit = if (cursor != null) "\"$cursor\"" else "null"
                return """
                    {
                      "cursor": $cursorLit,
                      "node": {
                        "id": "id_$login",
                        "title": "Stream $login",
                        "type": "live",
                        "viewersCount": 2400,
                        "previewImageURL": "https://static-cdn.jtvnw.net/$login.jpg",
                        "broadcaster": { "id": "b_$login", "login": "$login", "displayName": "$login", "profileImageURL": "" },
                        "game": { "id": "g_valorant", "slug": "valorant", "name": "VALORANT", "displayName": "VALORANT" }
                      }
                    }
                """.trimIndent()
            }

            fun popularRawPageInfoJson(
                edgesBody: String,
                pageInfoJson: String?,
                errorsJson: String? = null
            ): String {
                val pageInfoPart = if (pageInfoJson != null) """"pageInfo":$pageInfoJson,""" else ""
                val errorsPart = if (errorsJson != null) ""","errors":$errorsJson""" else ""
                return """{"data":{"streams":{${pageInfoPart}"edges":[$edgesBody]}}$errorsPart}"""
            }

            fun categoryRawPageInfoJson(
                slug: String,
                edgesBody: String,
                pageInfoJson: String?,
                errorsJson: String? = null
            ): String {
                val pageInfoPart = if (pageInfoJson != null) """"pageInfo":$pageInfoJson,""" else ""
                val errorsPart = if (errorsJson != null) ""","errors":$errorsJson""" else ""
                return """{"data":{"game":{"id":"g_$slug","slug":"$slug","name":"$slug","displayName":"$slug","streams":{${pageInfoPart}"edges":[$edgesBody]}}}${errorsPart}}"""
            }

            val category = LiveCategory(
                platform = Platform.TWITCH,
                id = "valorant",
                parentId = "twitch_top",
                name = "VALORANT",
                parentName = "热门品类"
            )

            // 1) Popular streams — Exact Codex Round 12 #17 repros + non-boolean + cold-start + valid boolean controls
            run {
                var p1Mode = "normal"
                var p2Mode = "normal"
                val trace = CopyOnWriteArrayList<String>()

                val client = OkHttpClient.Builder()
                    .addInterceptor(Interceptor { chain ->
                        val req = chain.request()
                        val vars = json.parseToJsonElement(readBody(req)).jsonObject["variables"]!!.jsonObject
                        val afterElem = vars["after"]
                        val afterCursor =
                            if (afterElem is JsonNull || afterElem == null) null else (afterElem as JsonPrimitive).content
                        trace.add(afterCursor ?: "<null>")
                        when (afterCursor) {
                            null -> when (p1Mode) {
                                "normal" -> jsonResponse(
                                    req,
                                    popularRawPageInfoJson(edgeJson("p1_room", "A"), """{"hasNextPage":true}""")
                                )
                                "null_with_pageinfo_error" -> jsonResponse(
                                    req,
                                    popularRawPageInfoJson(
                                        edgesBody = edgeJson("p1_refreshed_err", "A_ignored"),
                                        pageInfoJson = """{"hasNextPage":null}""",
                                        errorsJson = """[{"message":"pageInfo unavailable","path":["streams","pageInfo","hasNextPage"]}]"""
                                    )
                                )
                                "bool_false_with_pageinfo_error" -> jsonResponse(
                                    req,
                                    popularRawPageInfoJson(
                                        edgesBody = edgeJson("p1_refreshed_false_err", "A_ignored"),
                                        pageInfoJson = """{"hasNextPage":false}""",
                                        errorsJson = """[{"message":"pageInfo failed","path":["streams","pageInfo","hasNextPage"]}]"""
                                    )
                                )
                                "bool_true_with_pageinfo_error" -> jsonResponse(
                                    req,
                                    popularRawPageInfoJson(
                                        edgesBody = edgeJson("p1_refreshed_true_err", "A_errored"),
                                        pageInfoJson = """{"hasNextPage":true}""",
                                        errorsJson = """[{"message":"pageInfo failed","path":["streams","pageInfo"]}]"""
                                    )
                                )
                                "string_false" -> jsonResponse(
                                    req,
                                    popularRawPageInfoJson(edgeJson("p1_str_false", "A_ignored"), """{"hasNextPage":"false"}""")
                                )
                                "string_true" -> jsonResponse(
                                    req,
                                    popularRawPageInfoJson(edgeJson("p1_str_true", "A_str_true"), """{"hasNextPage":"true"}""")
                                )
                                "number_zero" -> jsonResponse(
                                    req,
                                    popularRawPageInfoJson(edgeJson("p1_num_zero", "A_ignored"), """{"hasNextPage":0}""")
                                )
                                "object_value" -> jsonResponse(
                                    req,
                                    popularRawPageInfoJson(edgeJson("p1_obj_val", "A_ignored"), """{"hasNextPage":{}}""")
                                )
                                "omitted_page_info" -> jsonResponse(
                                    req,
                                    popularRawPageInfoJson(edgeJson("p1_no_pi", "A_ignored"), pageInfoJson = null)
                                )
                                "valid_next_gen" -> jsonResponse(
                                    req,
                                    popularRawPageInfoJson(edgeJson("p1_v2", "A2"), """{"hasNextPage":true}""")
                                )
                                "valid_explicit_end" -> jsonResponse(
                                    req,
                                    popularRawPageInfoJson(edgeJson("p1_only", "A_end"), """{"hasNextPage":false}""")
                                )
                                else -> error("Unknown popular p1Mode: $p1Mode")
                            }
                            "A" -> when (p2Mode) {
                                "normal" -> jsonResponse(
                                    req,
                                    popularRawPageInfoJson(edgeJson("p2_room", "B"), """{"hasNextPage":true}""")
                                )
                                "string_false" -> jsonResponse(
                                    req,
                                    popularRawPageInfoJson(edgeJson("p2_str_false_other", "B_ignored"), """{"hasNextPage":"false"}""")
                                )
                                "string_true" -> jsonResponse(
                                    req,
                                    popularRawPageInfoJson(edgeJson("p2_str_true_other", "B_str_true"), """{"hasNextPage":"true"}""")
                                )
                                "null_with_pageinfo_error" -> jsonResponse(
                                    req,
                                    popularRawPageInfoJson(
                                        edgesBody = edgeJson("p2_err_other", "B_ignored"),
                                        pageInfoJson = """{"hasNextPage":null}""",
                                        errorsJson = """[{"message":"pageInfo unavailable","path":["streams","pageInfo","hasNextPage"]}]"""
                                    )
                                )
                                "valid_explicit_end" -> jsonResponse(
                                    req,
                                    popularRawPageInfoJson(edgeJson("p2_end", "B_end"), """{"hasNextPage":false}""")
                                )
                                else -> error("Unknown popular p2Mode: $p2Mode")
                            }
                            "B" -> jsonResponse(
                                req,
                                popularRawPageInfoJson(
                                    edgesBody = "${edgeJson("p2_room", "B_dup")},${edgeJson("p3_room", "C")}",
                                    pageInfoJson = """{"hasNextPage":true}"""
                                )
                            )
                            "A2" -> jsonResponse(
                                req,
                                popularRawPageInfoJson(edgeJson("p2_v2", "B2"), """{"hasNextPage":true}""")
                            )
                            else -> error("Unexpected popular cursor in #17 test: $afterCursor")
                        }
                    })
                    .build()

                val extractor = TwitchExtractor(httpClient = client)

                // Populate Page 1 (A) -> Page 2 (B) -> Page 3 (p3_room)
                assertEquals(listOf("p1_room"), extractor.getPopularRooms(1).getOrThrow().map { it.roomId })
                assertEquals(listOf("p2_room"), extractor.getPopularRooms(2).getOrThrow().map { it.roomId })
                assertEquals(listOf("p3_room"), extractor.getPopularRooms(3).getOrThrow().map { it.roomId })

                // Exact Codex repro: Page 1 refresh with valid room + hasNextPage=null + pageInfo error
                // MUST return Result.success(validRooms) AND preserve A & B so Page 3 fetches via B!
                val invalidPage1Modes = listOf(
                    "null_with_pageinfo_error" to "p1_refreshed_err",
                    "bool_false_with_pageinfo_error" to "p1_refreshed_false_err",
                    "bool_true_with_pageinfo_error" to "p1_refreshed_true_err",
                    "string_false" to "p1_str_false",
                    "string_true" to "p1_str_true",
                    "number_zero" to "p1_num_zero",
                    "object_value" to "p1_obj_val",
                    "omitted_page_info" to "p1_no_pi"
                )
                for ((mode, expectedRoom) in invalidPage1Modes) {
                    trace.clear()
                    p1Mode = mode
                    val refreshed = extractor.getPopularRooms(1).getOrThrow()
                    assertEquals("Page 1 ($mode) must return displayable room", listOf(expectedRoom), refreshed.map { it.roomId })
                    assertTrue("supportsPopularPage(2) must remain true after Page 1 ($mode)", extractor.supportsPopularPage(2))
                    assertTrue("supportsPopularPage(3) must remain true after Page 1 ($mode)", extractor.supportsPopularPage(3))
                    assertEquals(
                        "Immediate Page 3 after Page 1 ($mode) must still fetch via preserved cursor B",
                        listOf("p3_room"),
                        extractor.getPopularRooms(3).getOrThrow().map { it.roomId }
                    )
                    assertEquals(
                        "Page 1 ($mode) followed by Page 3 must hit [<null>, B] directly",
                        listOf("<null>", "B"),
                        trace.toList()
                    )
                }

                // Invalid Page 2 metadata ("false", "true", null+error) MUST NOT commit END_SENTINEL,
                // overwrite B, or clobber membersByPage[2] (so Page 3 still fetches B and dedupes p2_room!)
                val invalidPage2Modes = listOf(
                    "string_false" to "p2_str_false_other",
                    "string_true" to "p2_str_true_other",
                    "null_with_pageinfo_error" to "p2_err_other"
                )
                for ((mode, expectedRoom) in invalidPage2Modes) {
                    trace.clear()
                    p2Mode = mode
                    val refreshedP2 = extractor.getPopularRooms(2).getOrThrow()
                    assertEquals("Page 2 ($mode) must return displayable room", listOf(expectedRoom), refreshedP2.map { it.roomId })
                    assertTrue("supportsPopularPage(3) must remain true after Page 2 ($mode)", extractor.supportsPopularPage(3))
                    assertEquals(
                        "Immediate Page 3 after Page 2 ($mode) must use preserved cursor B and dedupe p2_room",
                        listOf("p3_room"),
                        extractor.getPopularRooms(3).getOrThrow().map { it.roomId }
                    )
                    assertEquals(listOf("A", "B"), trace.toList())
                }

                // Valid boolean control 1: genuine hasNextPage=false on Page 2 DOES commit END_SENTINEL
                trace.clear()
                p2Mode = "valid_explicit_end"
                assertEquals(listOf("p2_end"), extractor.getPopularRooms(2).getOrThrow().map { it.roomId })
                assertFalse("Genuine boolean hasNextPage=false on Page 2 must disable Page 3", extractor.supportsPopularPage(3))
                assertEquals(emptyList<String>(), extractor.getPopularRooms(3).getOrThrow().map { it.roomId })
                assertEquals(listOf("A"), trace.toList())

                // Valid boolean control 2: genuine hasNextPage=true + A2 on Page 1 DOES advance generation cleanly
                trace.clear()
                p1Mode = "valid_next_gen"
                assertEquals(listOf("p1_v2"), extractor.getPopularRooms(1).getOrThrow().map { it.roomId })
                assertTrue("New generation Page 1 with hasNextPage=true must re-enable Page 2", extractor.supportsPopularPage(2))
                assertEquals(listOf("p2_v2"), extractor.getPopularRooms(2).getOrThrow().map { it.roomId })
                assertEquals(listOf("<null>", "A2"), trace.toList())

                // Valid boolean control 3: genuine hasNextPage=false on Page 1 DOES commit END_SENTINEL
                trace.clear()
                p1Mode = "valid_explicit_end"
                assertEquals(listOf("p1_only"), extractor.getPopularRooms(1).getOrThrow().map { it.roomId })
                assertFalse("Genuine boolean hasNextPage=false on Page 1 must disable Page 2", extractor.supportsPopularPage(2))
                assertEquals(emptyList<String>(), extractor.getPopularRooms(2).getOrThrow().map { it.roomId })
                assertEquals(listOf("<null>"), trace.toList())
            }

            // 2) Cold-start Page 1 with invalid/string-"false"/errored pageInfo returns rooms without poisoning cache
            run {
                var p1Mode = "string_false"
                val trace = CopyOnWriteArrayList<String>()
                val client = OkHttpClient.Builder()
                    .addInterceptor(Interceptor { chain ->
                        val req = chain.request()
                        val vars = json.parseToJsonElement(readBody(req)).jsonObject["variables"]!!.jsonObject
                        val afterElem = vars["after"]
                        val afterCursor =
                            if (afterElem is JsonNull || afterElem == null) null else (afterElem as JsonPrimitive).content
                        trace.add(afterCursor ?: "<null>")
                        when (afterCursor) {
                            null -> when (p1Mode) {
                                "string_false" -> jsonResponse(
                                    req,
                                    popularRawPageInfoJson(edgeJson("cold_p1_str", "A_bad"), """{"hasNextPage":"false"}""")
                                )
                                "null_with_pageinfo_error" -> jsonResponse(
                                    req,
                                    popularRawPageInfoJson(
                                        edgesBody = edgeJson("cold_p1_err", "A_bad"),
                                        pageInfoJson = """{"hasNextPage":null}""",
                                        errorsJson = """[{"message":"pageInfo failed","path":["streams","pageInfo","hasNextPage"]}]"""
                                    )
                                )
                                "healthy" -> jsonResponse(
                                    req,
                                    popularRawPageInfoJson(edgeJson("cold_p1_ok", "A_ok"), """{"hasNextPage":true}""")
                                )
                                else -> error("Unknown cold p1Mode: $p1Mode")
                            }
                            "A_ok" -> jsonResponse(
                                req,
                                popularRawPageInfoJson(edgeJson("cold_p2_ok", "B_ok"), """{"hasNextPage":true}""")
                            )
                            else -> error("Unexpected cursor in cold-start test: $afterCursor")
                        }
                    })
                    .build()

                val extractor = TwitchExtractor(httpClient = client)
                assertEquals(listOf("cold_p1_str"), extractor.getPopularRooms(1).getOrThrow().map { it.roomId })
                assertTrue("Cold-start string \"false\" must NOT commit END_SENTINEL", extractor.supportsPopularPage(2))

                p1Mode = "null_with_pageinfo_error"
                assertEquals(listOf("cold_p1_err"), extractor.getPopularRooms(1).getOrThrow().map { it.roomId })
                assertTrue("Cold-start errored pageInfo must NOT commit END_SENTINEL", extractor.supportsPopularPage(2))

                // Once healthy, Page 2 cold-walks Page 1 -> A_ok -> Page 2 cleanly
                trace.clear()
                p1Mode = "healthy"
                assertEquals(listOf("cold_p2_ok"), extractor.getPopularRooms(2).getOrThrow().map { it.roomId })
                assertEquals(listOf("<null>", "A_ok"), trace.toList())
            }

            // 3) Category streams — Exact Codex Round 12 #17 repro + non-boolean + valid boolean controls
            run {
                var p1Mode = "normal"
                var p2Mode = "normal"
                val trace = CopyOnWriteArrayList<String>()

                val client = OkHttpClient.Builder()
                    .addInterceptor(Interceptor { chain ->
                        val req = chain.request()
                        val vars = json.parseToJsonElement(readBody(req)).jsonObject["variables"]!!.jsonObject
                        val slug = (vars["slug"] as JsonPrimitive).content
                        val afterElem = vars["after"]
                        val afterCursor =
                            if (afterElem is JsonNull || afterElem == null) null else (afterElem as JsonPrimitive).content
                        trace.add(afterCursor ?: "<null>")
                        when (afterCursor) {
                            null -> when (p1Mode) {
                                "normal" -> jsonResponse(
                                    req,
                                    categoryRawPageInfoJson(slug, edgeJson("cat_p1", "A"), """{"hasNextPage":true}""")
                                )
                                "null_with_pageinfo_error" -> jsonResponse(
                                    req,
                                    categoryRawPageInfoJson(
                                        slug = slug,
                                        edgesBody = edgeJson("cat_p1_err", "A_ignored"),
                                        pageInfoJson = """{"hasNextPage":null}""",
                                        errorsJson = """[{"message":"category pageInfo failed","path":["game","streams","pageInfo","hasNextPage"]}]"""
                                    )
                                )
                                "bool_false_with_pageinfo_error" -> jsonResponse(
                                    req,
                                    categoryRawPageInfoJson(
                                        slug = slug,
                                        edgesBody = edgeJson("cat_p1_false_err", "A_ignored"),
                                        pageInfoJson = """{"hasNextPage":false}""",
                                        errorsJson = """[{"message":"category pageInfo failed","path":["game","streams","pageInfo","hasNextPage"]}]"""
                                    )
                                )
                                "string_false" -> jsonResponse(
                                    req,
                                    categoryRawPageInfoJson(slug, edgeJson("cat_p1_str_false", "A_ignored"), """{"hasNextPage":"false"}""")
                                )
                                "string_true" -> jsonResponse(
                                    req,
                                    categoryRawPageInfoJson(slug, edgeJson("cat_p1_str_true", "A_str_true"), """{"hasNextPage":"true"}""")
                                )
                                "valid_next_gen" -> jsonResponse(
                                    req,
                                    categoryRawPageInfoJson(slug, edgeJson("cat_p1_v2", "A2"), """{"hasNextPage":true}""")
                                )
                                "valid_explicit_end" -> jsonResponse(
                                    req,
                                    categoryRawPageInfoJson(slug, edgeJson("cat_p1_only", "A_end"), """{"hasNextPage":false}""")
                                )
                                else -> error("Unknown category p1Mode: $p1Mode")
                            }
                            "A" -> when (p2Mode) {
                                "normal" -> jsonResponse(
                                    req,
                                    categoryRawPageInfoJson(slug, edgeJson("cat_p2", "B"), """{"hasNextPage":true}""")
                                )
                                "string_false" -> jsonResponse(
                                    req,
                                    categoryRawPageInfoJson(slug, edgeJson("cat_p2_str_false", "B_ignored"), """{"hasNextPage":"false"}""")
                                )
                                "string_true" -> jsonResponse(
                                    req,
                                    categoryRawPageInfoJson(slug, edgeJson("cat_p2_str_true", "B_str_true"), """{"hasNextPage":"true"}""")
                                )
                                "null_with_pageinfo_error" -> jsonResponse(
                                    req,
                                    categoryRawPageInfoJson(
                                        slug = slug,
                                        edgesBody = edgeJson("cat_p2_err", "B_ignored"),
                                        pageInfoJson = """{"hasNextPage":null}""",
                                        errorsJson = """[{"message":"category pageInfo failed","path":["game","streams","pageInfo","hasNextPage"]}]"""
                                    )
                                )
                                else -> error("Unknown category p2Mode: $p2Mode")
                            }
                            "B" -> jsonResponse(
                                req,
                                categoryRawPageInfoJson(
                                    slug = slug,
                                    edgesBody = "${edgeJson("cat_p2", "B_dup")},${edgeJson("cat_p3", "C")}",
                                    pageInfoJson = """{"hasNextPage":true}"""
                                )
                            )
                            "A2" -> jsonResponse(
                                req,
                                categoryRawPageInfoJson(slug, edgeJson("cat_p2_v2", "B2"), """{"hasNextPage":true}""")
                            )
                            else -> error("Unexpected category cursor in #17 test: $afterCursor")
                        }
                    })
                    .build()

                val extractor = TwitchExtractor(httpClient = client)
                assertEquals(listOf("cat_p1"), extractor.getCategoryRooms(category, 1).getOrThrow().map { it.roomId })
                assertEquals(listOf("cat_p2"), extractor.getCategoryRooms(category, 2).getOrThrow().map { it.roomId })
                assertEquals(listOf("cat_p3"), extractor.getCategoryRooms(category, 3).getOrThrow().map { it.roomId })

                val invalidCatPage1Modes = listOf(
                    "null_with_pageinfo_error" to "cat_p1_err",
                    "bool_false_with_pageinfo_error" to "cat_p1_false_err",
                    "string_false" to "cat_p1_str_false",
                    "string_true" to "cat_p1_str_true"
                )
                for ((mode, expectedRoom) in invalidCatPage1Modes) {
                    trace.clear()
                    p1Mode = mode
                    assertEquals(listOf(expectedRoom), extractor.getCategoryRooms(category, 1).getOrThrow().map { it.roomId })
                    assertEquals(listOf("cat_p3"), extractor.getCategoryRooms(category, 3).getOrThrow().map { it.roomId })
                    assertEquals(listOf("<null>", "B"), trace.toList())
                }

                val invalidCatPage2Modes = listOf(
                    "string_false" to "cat_p2_str_false",
                    "string_true" to "cat_p2_str_true",
                    "null_with_pageinfo_error" to "cat_p2_err"
                )
                for ((mode, expectedRoom) in invalidCatPage2Modes) {
                    trace.clear()
                    p2Mode = mode
                    assertEquals(listOf(expectedRoom), extractor.getCategoryRooms(category, 2).getOrThrow().map { it.roomId })
                    assertEquals(listOf("cat_p3"), extractor.getCategoryRooms(category, 3).getOrThrow().map { it.roomId })
                    assertEquals(listOf("A", "B"), trace.toList())
                }

                // Valid boolean control: genuine hasNextPage=true + A2 advances category generation cleanly
                trace.clear()
                p1Mode = "valid_next_gen"
                assertEquals(listOf("cat_p1_v2"), extractor.getCategoryRooms(category, 1).getOrThrow().map { it.roomId })
                assertEquals(listOf("cat_p2_v2"), extractor.getCategoryRooms(category, 2).getOrThrow().map { it.roomId })
                assertEquals(listOf("<null>", "A2"), trace.toList())

                // Valid boolean control: genuine hasNextPage=false on category Page 1 commits END_SENTINEL
                trace.clear()
                p1Mode = "valid_explicit_end"
                assertEquals(listOf("cat_p1_only"), extractor.getCategoryRooms(category, 1).getOrThrow().map { it.roomId })
                assertEquals(emptyList<String>(), extractor.getCategoryRooms(category, 2).getOrThrow().map { it.roomId })
                assertEquals(listOf("<null>"), trace.toList())
            }
        }

    @Test
    fun coldWalkIntermediateInvalidOrErroredPageInfoFailsRetryablyForPopularAndCategoryWhileControlsSucceed() =
        runBlocking {
            fun edgeJson(login: String, cursor: String?): String {
                val cursorLit = if (cursor != null) "\"$cursor\"" else "null"
                return """
                    {
                      "cursor": $cursorLit,
                      "node": {
                        "id": "id_$login",
                        "title": "Stream $login",
                        "type": "live",
                        "viewersCount": 3100,
                        "previewImageURL": "https://static-cdn.jtvnw.net/$login.jpg",
                        "broadcaster": { "id": "b_$login", "login": "$login", "displayName": "$login", "profileImageURL": "" },
                        "game": { "id": "g_valorant", "slug": "valorant", "name": "VALORANT", "displayName": "VALORANT" }
                      }
                    }
                """.trimIndent()
            }

            fun popularRawPageInfoJson(
                edgesBody: String,
                pageInfoJson: String?,
                errorsJson: String? = null
            ): String {
                val pageInfoPart = if (pageInfoJson != null) """"pageInfo":$pageInfoJson,""" else ""
                val errorsPart = if (errorsJson != null) ""","errors":$errorsJson""" else ""
                return """{"data":{"streams":{${pageInfoPart}"edges":[$edgesBody]}}$errorsPart}"""
            }

            fun categoryRawPageInfoJson(
                slug: String,
                edgesBody: String,
                pageInfoJson: String?,
                errorsJson: String? = null
            ): String {
                val pageInfoPart = if (pageInfoJson != null) """"pageInfo":$pageInfoJson,""" else ""
                val errorsPart = if (errorsJson != null) ""","errors":$errorsJson""" else ""
                return """{"data":{"game":{"id":"g_$slug","slug":"$slug","name":"$slug","displayName":"$slug","streams":{${pageInfoPart}"edges":[$edgesBody]}}}${errorsPart}}"""
            }

            fun buildInvalidPageInfoResponse(
                mode: String,
                roomId: String,
                cursor: String,
                isCategory: Boolean,
                slug: String = "valorant"
            ): String {
                val pageInfoPath = if (isCategory) """["game","streams","pageInfo","hasNextPage"]""" else """["streams","pageInfo","hasNextPage"]"""
                val pageInfoParentPath = if (isCategory) """["game","streams","pageInfo"]""" else """["streams","pageInfo"]"""
                val (piJson, errJson) = when (mode) {
                    "null_with_pageinfo_error" -> """{"hasNextPage":null}""" to """[{"message":"pageInfo unavailable","path":$pageInfoPath}]"""
                    "bool_false_with_pageinfo_error" -> """{"hasNextPage":false}""" to """[{"message":"pageInfo failed","path":$pageInfoPath}]"""
                    "bool_true_with_pageinfo_error" -> """{"hasNextPage":true}""" to """[{"message":"pageInfo failed","path":$pageInfoParentPath}]"""
                    "null_without_error" -> """{"hasNextPage":null}""" to null
                    "string_false" -> """{"hasNextPage":"false"}""" to null
                    "string_true" -> """{"hasNextPage":"true"}""" to null
                    "number_zero" -> """{"hasNextPage":0}""" to null
                    "empty_page_info" -> """{}""" to null
                    "omitted_page_info" -> null to null
                    else -> error("Unknown invalid pageInfo mode: $mode")
                }
                return if (isCategory) {
                    categoryRawPageInfoJson(slug, edgeJson(roomId, cursor), piJson, errJson)
                } else {
                    popularRawPageInfoJson(edgeJson(roomId, cursor), piJson, errJson)
                }
            }

            val invalidModes = listOf(
                "null_with_pageinfo_error",
                "bool_false_with_pageinfo_error",
                "bool_true_with_pageinfo_error",
                "null_without_error",
                "string_false",
                "string_true",
                "number_zero",
                "empty_page_info",
                "omitted_page_info"
            )

            val category = LiveCategory(
                platform = Platform.TWITCH,
                id = "valorant",
                parentId = "twitch_top",
                name = "VALORANT",
                parentName = "热门品类"
            )

            // 1) Exact Codex Round 13 #17 P2-5 repro — Popular cold-start direct Page 3 with Page 1 invalid/errored pageInfo
            for (mode in invalidModes) {
                var p1Mode = mode
                val trace = CopyOnWriteArrayList<String>()
                val client = OkHttpClient.Builder()
                    .addInterceptor(Interceptor { chain ->
                        val req = chain.request()
                        val vars = json.parseToJsonElement(readBody(req)).jsonObject["variables"]!!.jsonObject
                        val afterElem = vars["after"]
                        val afterCursor =
                            if (afterElem is JsonNull || afterElem == null) null else (afterElem as JsonPrimitive).content
                        trace.add(afterCursor ?: "<null>")
                        when (afterCursor) {
                            null -> if (p1Mode == "healthy") {
                                jsonResponse(req, popularRawPageInfoJson(edgeJson("pop_p1", "C1"), """{"hasNextPage":true}"""))
                            } else {
                                jsonResponse(req, buildInvalidPageInfoResponse(p1Mode, "pop_p1_bad", "C1_ignored", isCategory = false))
                            }
                            "C1" -> jsonResponse(req, popularRawPageInfoJson(edgeJson("pop_p2", "C2"), """{"hasNextPage":true}"""))
                            "C2" -> jsonResponse(req, popularRawPageInfoJson(edgeJson("pop_p3", "C3"), """{"hasNextPage":true}"""))
                            else -> error("Unexpected popular cursor in P1 cold-walk test ($mode): $afterCursor")
                        }
                    })
                    .build()

                val extractor = TwitchExtractor(httpClient = client)
                val failed = extractor.getPopularRooms(3)
                assertTrue(
                    "Cold-start popular Page 3 with Page 1 ($mode) must fail with IOException (not emptyList)",
                    failed.exceptionOrNull() is IOException
                )
                assertEquals("Should stop after failed Page 1 ($mode)", listOf("<null>"), trace.toList())
                assertTrue("supportsPopularPage(2) must remain true after Page 1 ($mode)", extractor.supportsPopularPage(2))
                assertTrue("supportsPopularPage(3) must remain true after Page 1 ($mode)", extractor.supportsPopularPage(3))

                // Once healthy, retry succeeds cleanly without cache poisoning
                trace.clear()
                p1Mode = "healthy"
                assertEquals(listOf("pop_p3"), extractor.getPopularRooms(3).getOrThrow().map { it.roomId })
                assertEquals(listOf("<null>", "C1", "C2"), trace.toList())
            }

            // 2) Exact Codex Round 13 #17 P2-5 repro — Popular cold-start direct Page 3 with Page 1 valid (C1) & Page 2 invalid/errored pageInfo
            for (mode in invalidModes) {
                var p2Mode = mode
                val trace = CopyOnWriteArrayList<String>()
                val client = OkHttpClient.Builder()
                    .addInterceptor(Interceptor { chain ->
                        val req = chain.request()
                        val vars = json.parseToJsonElement(readBody(req)).jsonObject["variables"]!!.jsonObject
                        val afterElem = vars["after"]
                        val afterCursor =
                            if (afterElem is JsonNull || afterElem == null) null else (afterElem as JsonPrimitive).content
                        trace.add(afterCursor ?: "<null>")
                        when (afterCursor) {
                            null -> jsonResponse(req, popularRawPageInfoJson(edgeJson("pop_p1", "C1"), """{"hasNextPage":true}"""))
                            "C1" -> if (p2Mode == "healthy") {
                                jsonResponse(req, popularRawPageInfoJson(edgeJson("pop_p2", "C2"), """{"hasNextPage":true}"""))
                            } else {
                                jsonResponse(req, buildInvalidPageInfoResponse(p2Mode, "pop_p2_bad", "C2_ignored", isCategory = false))
                            }
                            "C2" -> jsonResponse(req, popularRawPageInfoJson(edgeJson("pop_p3", "C3"), """{"hasNextPage":true}"""))
                            else -> error("Unexpected popular cursor in P2 cold-walk test ($mode): $afterCursor")
                        }
                    })
                    .build()

                val extractor = TwitchExtractor(httpClient = client)
                val failed = extractor.getPopularRooms(3)
                assertTrue(
                    "Cold-start popular Page 3 with Page 2 ($mode) must fail with IOException (not emptyList)",
                    failed.exceptionOrNull() is IOException
                )
                assertEquals("Should walk Page 1 -> C1 and fail on Page 2 ($mode)", listOf("<null>", "C1"), trace.toList())
                assertTrue("supportsPopularPage(3) must remain true after Page 2 ($mode)", extractor.supportsPopularPage(3))

                // Retry preserves verified C1 (no re-fetch of Page 1) and loads Page 3 cleanly once Page 2 heals
                trace.clear()
                p2Mode = "healthy"
                assertEquals(listOf("pop_p3"), extractor.getPopularRooms(3).getOrThrow().map { it.roomId })
                assertEquals("Retry must resume directly from verified C1 -> C2", listOf("C1", "C2"), trace.toList())
            }

            // 3) Exact Codex Round 13 #17 P2-5 repro — Category cold-start direct Page 3 (Page 1 error & Page 2 error)
            for (mode in invalidModes) {
                // 3a) Category Page 1 invalid/errored pageInfo
                run {
                    var p1Mode = mode
                    val trace = CopyOnWriteArrayList<String>()
                    val client = OkHttpClient.Builder()
                        .addInterceptor(Interceptor { chain ->
                            val req = chain.request()
                            val vars = json.parseToJsonElement(readBody(req)).jsonObject["variables"]!!.jsonObject
                            val slug = (vars["slug"] as JsonPrimitive).content
                            val afterElem = vars["after"]
                            val afterCursor =
                                if (afterElem is JsonNull || afterElem == null) null else (afterElem as JsonPrimitive).content
                            trace.add(afterCursor ?: "<null>")
                            when (afterCursor) {
                                null -> if (p1Mode == "healthy") {
                                    jsonResponse(req, categoryRawPageInfoJson(slug, edgeJson("cat_p1", "C1"), """{"hasNextPage":true}"""))
                                } else {
                                    jsonResponse(req, buildInvalidPageInfoResponse(p1Mode, "cat_p1_bad", "C1_ignored", isCategory = true, slug = slug))
                                }
                                "C1" -> jsonResponse(req, categoryRawPageInfoJson(slug, edgeJson("cat_p2", "C2"), """{"hasNextPage":true}"""))
                                "C2" -> jsonResponse(req, categoryRawPageInfoJson(slug, edgeJson("cat_p3", "C3"), """{"hasNextPage":true}"""))
                                else -> error("Unexpected category cursor in P1 cold-walk test ($mode): $afterCursor")
                            }
                        })
                        .build()

                    val extractor = TwitchExtractor(httpClient = client)
                    assertTrue(
                        "Cold-start category Page 3 with Page 1 ($mode) must fail with IOException",
                        extractor.getCategoryRooms(category, 3).exceptionOrNull() is IOException
                    )
                    assertEquals(listOf("<null>"), trace.toList())

                    trace.clear()
                    p1Mode = "healthy"
                    assertEquals(listOf("cat_p3"), extractor.getCategoryRooms(category, 3).getOrThrow().map { it.roomId })
                    assertEquals(listOf("<null>", "C1", "C2"), trace.toList())
                }

                // 3b) Category Page 2 invalid/errored pageInfo after valid Page 1 (C1)
                run {
                    var p2Mode = mode
                    val trace = CopyOnWriteArrayList<String>()
                    val client = OkHttpClient.Builder()
                        .addInterceptor(Interceptor { chain ->
                            val req = chain.request()
                            val vars = json.parseToJsonElement(readBody(req)).jsonObject["variables"]!!.jsonObject
                            val slug = (vars["slug"] as JsonPrimitive).content
                            val afterElem = vars["after"]
                            val afterCursor =
                                if (afterElem is JsonNull || afterElem == null) null else (afterElem as JsonPrimitive).content
                            trace.add(afterCursor ?: "<null>")
                            when (afterCursor) {
                                null -> jsonResponse(req, categoryRawPageInfoJson(slug, edgeJson("cat_p1", "C1"), """{"hasNextPage":true}"""))
                                "C1" -> if (p2Mode == "healthy") {
                                    jsonResponse(req, categoryRawPageInfoJson(slug, edgeJson("cat_p2", "C2"), """{"hasNextPage":true}"""))
                                } else {
                                    jsonResponse(req, buildInvalidPageInfoResponse(p2Mode, "cat_p2_bad", "C2_ignored", isCategory = true, slug = slug))
                                }
                                "C2" -> jsonResponse(req, categoryRawPageInfoJson(slug, edgeJson("cat_p3", "C3"), """{"hasNextPage":true}"""))
                                else -> error("Unexpected category cursor in P2 cold-walk test ($mode): $afterCursor")
                            }
                        })
                        .build()

                    val extractor = TwitchExtractor(httpClient = client)
                    assertTrue(
                        "Cold-start category Page 3 with Page 2 ($mode) must fail with IOException",
                        extractor.getCategoryRooms(category, 3).exceptionOrNull() is IOException
                    )
                    assertEquals(listOf("<null>", "C1"), trace.toList())

                    trace.clear()
                    p2Mode = "healthy"
                    assertEquals(listOf("cat_p3"), extractor.getCategoryRooms(category, 3).getOrThrow().map { it.roomId })
                    assertEquals(listOf("C1", "C2"), trace.toList())
                }
            }

            // 4) Controls:
            //    4a) Cold-start Page 3 where Page 2 returns genuine boolean hasNextPage=false (no error) -> Result.success(emptyList())
            //    4b) Cold-start category Page 3 where data.game == null (no error) -> Result.success(emptyList())
            //    4c) Cold-start Page 3 where Page 2 returns error-free empty edges: [] + hasNextPage: true -> Result.failure(IOException) without poisoning cache, while direct Page 2 still succeeds with emptyList()
            //    4d) Direct targetPage (FirstPage, CachedPage, ColdWalk final targetPage) with displayable rooms + pageInfo error -> Result.success(displayableRooms)
            run {
                // 4a) Genuine boolean hasNextPage=false on Page 2 (Popular + Category)
                val endClient = OkHttpClient.Builder()
                    .addInterceptor(Interceptor { chain ->
                        val req = chain.request()
                        val root = json.parseToJsonElement(readBody(req)).jsonObject
                        val query = (root["query"] as JsonPrimitive).content
                        val vars = root["variables"]!!.jsonObject
                        val afterElem = vars["after"]
                        val afterCursor =
                            if (afterElem is JsonNull || afterElem == null) null else (afterElem as JsonPrimitive).content
                        if (query.contains("CategoryStreams")) {
                            val slug = (vars["slug"] as JsonPrimitive).content
                            if (slug == "nonexistent-game") {
                                jsonResponse(req, """{"data":{"game":null}}""")
                            } else {
                                when (afterCursor) {
                                    null -> jsonResponse(req, categoryRawPageInfoJson(slug, edgeJson("cat_p1", "C1"), """{"hasNextPage":true}"""))
                                    "C1" -> jsonResponse(req, categoryRawPageInfoJson(slug, edgeJson("cat_p2_last", "C2_end"), """{"hasNextPage":false}"""))
                                    else -> error("Unexpected cursor in explicit-end category control: $afterCursor")
                                }
                            }
                        } else {
                            when (afterCursor) {
                                null -> jsonResponse(req, popularRawPageInfoJson(edgeJson("pop_p1", "C1"), """{"hasNextPage":true}"""))
                                "C1" -> jsonResponse(req, popularRawPageInfoJson(edgeJson("pop_p2_last", "C2_end"), """{"hasNextPage":false}"""))
                                else -> error("Unexpected cursor in explicit-end popular control: $afterCursor")
                            }
                        }
                    })
                    .build()

                val endExtractor = TwitchExtractor(httpClient = endClient)
                assertEquals(emptyList<String>(), endExtractor.getPopularRooms(3).getOrThrow().map { it.roomId })
                assertFalse("Genuine boolean hasNextPage=false on Page 2 must mark supportsPopularPage(3) false", endExtractor.supportsPopularPage(3))
                assertEquals(emptyList<String>(), endExtractor.getCategoryRooms(category, 3).getOrThrow().map { it.roomId })

                // 4b) Legitimate data.game == null (nonexistent category slug) on ColdWalk Page 3 -> Result.success(emptyList())
                val missingCat = category.copy(id = "nonexistent-game", name = "Nonexistent")
                assertEquals(emptyList<String>(), endExtractor.getCategoryRooms(missingCat, 3).getOrThrow().map { it.roomId })

                // 4c) Contradictory empty edges: [] + hasNextPage: true without cached cursor for Page 3 ->
                //     BOTH ColdWalk Page 3 AND direct Page 2 fail retryably with IOException without writing END_SENTINEL!
                val emptyEdgesClient = OkHttpClient.Builder()
                    .addInterceptor(Interceptor { chain ->
                        val req = chain.request()
                        val vars = json.parseToJsonElement(readBody(req)).jsonObject["variables"]!!.jsonObject
                        val afterElem = vars["after"]
                        val afterCursor =
                            if (afterElem is JsonNull || afterElem == null) null else (afterElem as JsonPrimitive).content
                        when (afterCursor) {
                            null -> jsonResponse(req, popularRawPageInfoJson(edgeJson("pop_p1", "C1"), """{"hasNextPage":true}"""))
                            "C1" -> jsonResponse(req, popularRawPageInfoJson(edgesBody = "", pageInfoJson = """{"hasNextPage":true}"""))
                            else -> error("Unexpected cursor in empty-edges control: $afterCursor")
                        }
                    })
                    .build()
                val emptyEdgesExtractor = TwitchExtractor(httpClient = emptyEdgesClient)
                assertTrue(
                    "ColdWalk Page 3 over intermediate empty edges with hasNextPage=true must fail retryably with IOException",
                    emptyEdgesExtractor.getPopularRooms(3).exceptionOrNull() is IOException
                )
                assertTrue(
                    "Error-free empty edges with hasNextPage=true must NOT poison supportsPopularPage(3)",
                    emptyEdgesExtractor.supportsPopularPage(3)
                )
                assertTrue(
                    "Direct Page 2 with contradictory cursorless empty edges + hasNextPage=true (no cached cursor) must fail retryably with IOException",
                    emptyEdgesExtractor.getPopularRooms(2).exceptionOrNull() is IOException
                )
                assertTrue(
                    "Retryable direct Page 2 failure must preserve cursor C1 and supportsPopularPage(3)",
                    emptyEdgesExtractor.supportsPopularPage(3)
                )

                // 4d) Direct targetPage controls (FirstPage, ColdWalk final targetPage, CachedPage) with displayable rooms + pageInfo error
                var directP1Errored = true
                var directP2Errored = true
                val directClient = OkHttpClient.Builder()
                    .addInterceptor(Interceptor { chain ->
                        val req = chain.request()
                        val root = json.parseToJsonElement(readBody(req)).jsonObject
                        val query = (root["query"] as JsonPrimitive).content
                        val vars = root["variables"]!!.jsonObject
                        val isCat = query.contains("CategoryStreams")
                        val slug = if (isCat) (vars["slug"] as JsonPrimitive).content else "valorant"
                        val afterElem = vars["after"]
                        val afterCursor =
                            if (afterElem is JsonNull || afterElem == null) null else (afterElem as JsonPrimitive).content
                        when (afterCursor) {
                            null -> if (directP1Errored) {
                                jsonResponse(req, buildInvalidPageInfoResponse("null_with_pageinfo_error", if (isCat) "cat_d1" else "pop_d1", "C1_bad", isCategory = isCat, slug = slug))
                            } else {
                                jsonResponse(
                                    req,
                                    if (isCat) categoryRawPageInfoJson(slug, edgeJson("cat_p1", "C1"), """{"hasNextPage":true}""")
                                    else popularRawPageInfoJson(edgeJson("pop_p1", "C1"), """{"hasNextPage":true}""")
                                )
                            }
                            "C1" -> if (directP2Errored) {
                                jsonResponse(req, buildInvalidPageInfoResponse("null_with_pageinfo_error", if (isCat) "cat_d2" else "pop_d2", "C2_bad", isCategory = isCat, slug = slug))
                            } else {
                                jsonResponse(
                                    req,
                                    if (isCat) categoryRawPageInfoJson(slug, edgeJson("cat_p2", "C2"), """{"hasNextPage":true}""")
                                    else popularRawPageInfoJson(edgeJson("pop_p2", "C2"), """{"hasNextPage":true}""")
                                )
                            }
                            "C2" -> jsonResponse(
                                req,
                                if (isCat) categoryRawPageInfoJson(slug, edgeJson("cat_p3", "C3"), """{"hasNextPage":true}""")
                                else popularRawPageInfoJson(edgeJson("pop_p3", "C3"), """{"hasNextPage":true}""")
                            )
                            else -> error("Unexpected cursor in direct targetPage control: $afterCursor")
                        }
                    })
                    .build()

                val directExtractor = TwitchExtractor(httpClient = directClient)
                // Direct Page 1 (FirstPage) with pageInfo error -> succeeds with displayable room
                assertEquals(listOf("pop_d1"), directExtractor.getPopularRooms(1).getOrThrow().map { it.roomId })
                assertEquals(listOf("cat_d1"), directExtractor.getCategoryRooms(category, 1).getOrThrow().map { it.roomId })

                // Cold-walk final targetPage (Page 2) with pageInfo error -> succeeds with displayable room & doesn't poison Page 3
                directP1Errored = false
                assertEquals(listOf("pop_d2"), directExtractor.getPopularRooms(2).getOrThrow().map { it.roomId })
                assertTrue("Final targetPage pageInfo error must NOT poison supportsPopularPage(3)", directExtractor.supportsPopularPage(3))
                assertEquals(listOf("cat_d2"), directExtractor.getCategoryRooms(category, 2).getOrThrow().map { it.roomId })

                // Populate verified C2, then direct CachedPage Page 2 with pageInfo error -> succeeds AND preserves C2 for Page 3
                directP2Errored = false
                assertEquals(listOf("pop_p2"), directExtractor.getPopularRooms(2).getOrThrow().map { it.roomId })
                assertEquals(listOf("cat_p2"), directExtractor.getCategoryRooms(category, 2).getOrThrow().map { it.roomId })
                directP2Errored = true
                assertEquals(listOf("pop_d2"), directExtractor.getPopularRooms(2).getOrThrow().map { it.roomId })
                assertEquals(listOf("pop_p3"), directExtractor.getPopularRooms(3).getOrThrow().map { it.roomId })
                assertEquals(listOf("cat_d2"), directExtractor.getCategoryRooms(category, 2).getOrThrow().map { it.roomId })
                assertEquals(listOf("cat_p3"), directExtractor.getCategoryRooms(category, 3).getOrThrow().map { it.roomId })
            }
        }

    @Test
    fun coldWalkIntermediateInvalidPageInfoUsesConcurrentVerifiedFallbackCursorAndHandlesReachedEnd() =
        runBlocking {
            fun edgeJson(login: String, cursor: String): String = """
                {
                  "cursor": "$cursor",
                  "node": {
                    "id": "id_$login",
                    "title": "Stream $login",
                    "type": "live",
                    "viewersCount": 4200,
                    "previewImageURL": "https://static-cdn.jtvnw.net/$login.jpg",
                    "broadcaster": { "id": "b_$login", "login": "$login", "displayName": "$login", "profileImageURL": "" },
                    "game": { "id": "g_valorant", "slug": "valorant", "name": "VALORANT", "displayName": "VALORANT" }
                  }
                }
            """.trimIndent()

            fun popularJson(edgesBody: String, pageInfoJson: String, errorsJson: String? = null): String {
                val errorsPart = if (errorsJson != null) ""","errors":$errorsJson""" else ""
                return """{"data":{"streams":{"pageInfo":$pageInfoJson,"edges":[$edgesBody]}}$errorsPart}"""
            }

            // 1) Same-generation concurrent verified fallback cursor:
            //    Page 1 cached (2 -> C1). Walk for Page 3 enters Page 2 (C1) and pauses while a concurrent
            //    getPopularRooms(2) commits verified 3 -> C2 and members [p2_verified].
            //    Walk's Page 2 then returns errored pageInfo -> advances via verified C2, dedupes p2_verified, returns [p3_room].
            run {
                val walkP2Entered = CountDownLatch(1)
                val releaseWalkP2 = CountDownLatch(1)
                val p2Calls = AtomicInteger(0)

                val client = OkHttpClient.Builder()
                    .addInterceptor(Interceptor { chain ->
                        val req = chain.request()
                        val vars = json.parseToJsonElement(readBody(req)).jsonObject["variables"]!!.jsonObject
                        val afterElem = vars["after"]
                        val afterCursor =
                            if (afterElem is JsonNull || afterElem == null) null else (afterElem as JsonPrimitive).content
                        when (afterCursor) {
                            null -> jsonResponse(req, popularJson(edgeJson("p1_room", "C1"), """{"hasNextPage":true}"""))
                            "C1" -> {
                                val callNo = p2Calls.incrementAndGet()
                                if (callNo == 1) {
                                    walkP2Entered.countDown()
                                    assertTrue(releaseWalkP2.await(5, TimeUnit.SECONDS))
                                    jsonResponse(
                                        req,
                                        popularJson(
                                            edgesBody = edgeJson("p2_partial", "C2_ignored"),
                                            pageInfoJson = """{"hasNextPage":null}""",
                                            errorsJson = """[{"message":"pageInfo unavailable","path":["streams","pageInfo","hasNextPage"]}]"""
                                        )
                                    )
                                } else {
                                    jsonResponse(
                                        req,
                                        popularJson(edgeJson("p2_verified", "C2"), """{"hasNextPage":true}""")
                                    )
                                }
                            }
                            "C2" -> jsonResponse(
                                req,
                                popularJson(
                                    edgesBody = "${edgeJson("p2_verified", "C2_dup")},${edgeJson("p3_room", "C3")}",
                                    pageInfoJson = """{"hasNextPage":true}"""
                                )
                            )
                            else -> error("Unexpected cursor in fallback Found test: $afterCursor")
                        }
                    })
                    .build()

                val extractor = TwitchExtractor(httpClient = client)
                assertEquals(listOf("p1_room"), extractor.getPopularRooms(1).getOrThrow().map { it.roomId })

                val walkJob = async(Dispatchers.IO) { extractor.getPopularRooms(3) }
                assertTrue("Walk Page 2 did not enter network", walkP2Entered.await(5, TimeUnit.SECONDS))

                assertEquals(listOf("p2_verified"), extractor.getPopularRooms(2).getOrThrow().map { it.roomId })
                releaseWalkP2.countDown()

                assertEquals(
                    "Walk must advance via concurrent verified fallback cursor C2 and dedupe p2_verified",
                    listOf("p3_room"),
                    walkJob.await().getOrThrow().map { it.roomId }
                )
            }

            // 2) Same-generation concurrent explicit end (ReachedEnd):
            //    Concurrent getPopularRooms(2) commits verified hasNextPage=false (3 -> END_SENTINEL) while walk's
            //    Page 2 is in flight; walk's Page 2 returns errored pageInfo -> sees ReachedEnd and returns emptyList().
            run {
                val walkP2Entered = CountDownLatch(1)
                val releaseWalkP2 = CountDownLatch(1)
                val p2Calls = AtomicInteger(0)

                val client = OkHttpClient.Builder()
                    .addInterceptor(Interceptor { chain ->
                        val req = chain.request()
                        val vars = json.parseToJsonElement(readBody(req)).jsonObject["variables"]!!.jsonObject
                        val afterElem = vars["after"]
                        val afterCursor =
                            if (afterElem is JsonNull || afterElem == null) null else (afterElem as JsonPrimitive).content
                        when (afterCursor) {
                            null -> jsonResponse(req, popularJson(edgeJson("p1_room", "C1"), """{"hasNextPage":true}"""))
                            "C1" -> {
                                val callNo = p2Calls.incrementAndGet()
                                if (callNo == 1) {
                                    walkP2Entered.countDown()
                                    assertTrue(releaseWalkP2.await(5, TimeUnit.SECONDS))
                                    jsonResponse(
                                        req,
                                        popularJson(
                                            edgesBody = edgeJson("p2_partial", "C2_ignored"),
                                            pageInfoJson = """{"hasNextPage":null}""",
                                            errorsJson = """[{"message":"pageInfo unavailable","path":["streams","pageInfo","hasNextPage"]}]"""
                                        )
                                    )
                                } else {
                                    jsonResponse(
                                        req,
                                        popularJson(edgeJson("p2_end", "C2_end"), """{"hasNextPage":false}""")
                                    )
                                }
                            }
                            else -> error("Unexpected cursor in fallback ReachedEnd test: $afterCursor")
                        }
                    })
                    .build()

                val extractor = TwitchExtractor(httpClient = client)
                assertEquals(listOf("p1_room"), extractor.getPopularRooms(1).getOrThrow().map { it.roomId })

                val walkJob = async(Dispatchers.IO) { extractor.getPopularRooms(3) }
                assertTrue("Walk Page 2 did not enter network", walkP2Entered.await(5, TimeUnit.SECONDS))

                assertEquals(listOf("p2_end"), extractor.getPopularRooms(2).getOrThrow().map { it.roomId })
                releaseWalkP2.countDown()

                assertEquals(emptyList<String>(), walkJob.await().getOrThrow().map { it.roomId })
            }

            // 3) Concurrent Page 1 generation refresh while cold-walk Page 1 returns errored pageInfo:
            //    Walk detects GenerationDrifted and retries cleanly from fresh generation's cursor C1_fresh -> C2_fresh -> [p3_fresh].
            run {
                val walkP1Entered = CountDownLatch(1)
                val releaseWalkP1 = CountDownLatch(1)
                val p1Calls = AtomicInteger(0)

                val client = OkHttpClient.Builder()
                    .addInterceptor(Interceptor { chain ->
                        val req = chain.request()
                        val vars = json.parseToJsonElement(readBody(req)).jsonObject["variables"]!!.jsonObject
                        val afterElem = vars["after"]
                        val afterCursor =
                            if (afterElem is JsonNull || afterElem == null) null else (afterElem as JsonPrimitive).content
                        when (afterCursor) {
                            null -> {
                                val callNo = p1Calls.incrementAndGet()
                                if (callNo == 1) {
                                    walkP1Entered.countDown()
                                    assertTrue(releaseWalkP1.await(5, TimeUnit.SECONDS))
                                    jsonResponse(
                                        req,
                                        popularJson(
                                            edgesBody = edgeJson("p1_stale_err", "C1_ignored"),
                                            pageInfoJson = """{"hasNextPage":null}""",
                                            errorsJson = """[{"message":"pageInfo failed","path":["streams","pageInfo","hasNextPage"]}]"""
                                        )
                                    )
                                } else {
                                    jsonResponse(
                                        req,
                                        popularJson(edgeJson("p1_fresh", "C1_fresh"), """{"hasNextPage":true}""")
                                    )
                                }
                            }
                            "C1_fresh" -> jsonResponse(
                                req,
                                popularJson(edgeJson("p2_fresh", "C2_fresh"), """{"hasNextPage":true}""")
                            )
                            "C2_fresh" -> jsonResponse(
                                req,
                                popularJson(edgeJson("p3_fresh", "C3_fresh"), """{"hasNextPage":true}""")
                            )
                            else -> error("Unexpected cursor in generation drift fallback test: $afterCursor")
                        }
                    })
                    .build()

                val extractor = TwitchExtractor(httpClient = client)
                val walkJob = async(Dispatchers.IO) { extractor.getPopularRooms(3) }
                assertTrue("Walk Page 1 did not enter network", walkP1Entered.await(5, TimeUnit.SECONDS))

                assertEquals(listOf("p1_fresh"), extractor.getPopularRooms(1).getOrThrow().map { it.roomId })
                releaseWalkP1.countDown()

                assertEquals(
                    "Walk must restart on refreshed generation and fetch Page 3 cleanly",
                    listOf("p3_fresh"),
                    walkJob.await().getOrThrow().map { it.roomId }
                )
            }
        }

    @Test
    fun coldWalkStaleExplicitEndSupersededByConcurrentCommitRetriesAndReachesTargetPage() =
        runBlocking {
            fun edgeJson(login: String, cursor: String): String = """
                {
                  "cursor": "$cursor",
                  "node": {
                    "id": "id_$login",
                    "title": "Stream $login",
                    "type": "live",
                    "viewersCount": 3100,
                    "previewImageURL": "https://static-cdn.jtvnw.net/$login.jpg",
                    "broadcaster": { "id": "b_$login", "login": "$login", "displayName": "$login", "profileImageURL": "" },
                    "game": { "id": "g_valorant", "slug": "valorant", "name": "VALORANT", "displayName": "VALORANT" }
                  }
                }
            """.trimIndent()

            fun popularJson(edgesBody: String, hasNextPage: Boolean): String =
                """{"data":{"streams":{"pageInfo":{"hasNextPage":$hasNextPage},"edges":[$edgesBody]}}}"""

            fun categoryJson(slug: String, edgesBody: String, hasNextPage: Boolean): String =
                """{"data":{"game":{"id":"g_$slug","slug":"$slug","displayName":"$slug","streams":{"pageInfo":{"hasNextPage":$hasNextPage},"edges":[$edgesBody]}}}}"""

            val category = LiveCategory(
                platform = Platform.TWITCH,
                id = "valorant",
                parentId = "twitch_top",
                name = "VALORANT"
            )

            // 1) Exact Codex Round 14 #17 P2-7 Repro — Popular streams (stale Page 1 hasNextPage=false):
            //    Start getPopularRooms(3) (ColdWalk Page 1, seq=1), pause Page 1; concurrent getPopularRooms(1) (seq=2)
            //    commits hasNextPage=true + cursor A; release paused Page 1 returning hasNextPage=false ->
            //    getPopularRooms(3) MUST NOT return Success([]), MUST retry with cursor A -> Page 2 (B) -> Page 3 ([p3_room]).
            run {
                val walkP1Entered = CountDownLatch(1)
                val releaseWalkP1 = CountDownLatch(1)
                val p1Calls = AtomicInteger(0)
                val trace = CopyOnWriteArrayList<String>()

                val client = OkHttpClient.Builder()
                    .addInterceptor(Interceptor { chain ->
                        val req = chain.request()
                        val vars = json.parseToJsonElement(readBody(req)).jsonObject["variables"]!!.jsonObject
                        val afterElem = vars["after"]
                        val afterCursor =
                            if (afterElem is JsonNull || afterElem == null) null else (afterElem as JsonPrimitive).content
                        trace.add(afterCursor ?: "<null>")
                        when (afterCursor) {
                            null -> {
                                val callNo = p1Calls.incrementAndGet()
                                if (callNo == 1) {
                                    walkP1Entered.countDown()
                                    assertTrue(releaseWalkP1.await(5, TimeUnit.SECONDS))
                                    jsonResponse(req, popularJson(edgeJson("p1_stale_end", "A_stale"), hasNextPage = false))
                                } else {
                                    jsonResponse(req, popularJson(edgeJson("p1_fresh", "A"), hasNextPage = true))
                                }
                            }
                            "A" -> jsonResponse(req, popularJson(edgeJson("p2_room", "B"), hasNextPage = true))
                            "B" -> jsonResponse(
                                req,
                                popularJson("${edgeJson("p2_room", "B_dup")},${edgeJson("p3_room", "C")}", hasNextPage = true)
                            )
                            else -> error("Unexpected popular cursor in P2-7 Page 1 repro: $afterCursor")
                        }
                    })
                    .build()

                val extractor = TwitchExtractor(httpClient = client)
                val walkJob = async(Dispatchers.IO) { extractor.getPopularRooms(3) }
                assertTrue("Walk Page 1 did not enter network", walkP1Entered.await(5, TimeUnit.SECONDS))

                assertEquals(listOf("p1_fresh"), extractor.getPopularRooms(1).getOrThrow().map { it.roomId })
                releaseWalkP1.countDown()

                assertEquals(
                    "Superseded stale Page 1 hasNextPage=false must retry via committed cursor A and return Page 3",
                    listOf("p3_room"),
                    walkJob.await().getOrThrow().map { it.roomId }
                )
                assertTrue("Cache must remain navigable after superseded stale explicit end", extractor.supportsPopularPage(3))
                assertTrue("Retry must walk A -> B after concurrent Page 1 commit", trace.containsAll(listOf("A", "B")))
            }

            // 2) Exact Codex Round 14 #17 P2-7 Repro — Category streams (stale Page 1 hasNextPage=false):
            run {
                val walkP1Entered = CountDownLatch(1)
                val releaseWalkP1 = CountDownLatch(1)
                val p1Calls = AtomicInteger(0)
                val trace = CopyOnWriteArrayList<String>()

                val client = OkHttpClient.Builder()
                    .addInterceptor(Interceptor { chain ->
                        val req = chain.request()
                        val vars = json.parseToJsonElement(readBody(req)).jsonObject["variables"]!!.jsonObject
                        val slug = (vars["slug"] as JsonPrimitive).content
                        val afterElem = vars["after"]
                        val afterCursor =
                            if (afterElem is JsonNull || afterElem == null) null else (afterElem as JsonPrimitive).content
                        trace.add(afterCursor ?: "<null>")
                        when (afterCursor) {
                            null -> {
                                val callNo = p1Calls.incrementAndGet()
                                if (callNo == 1) {
                                    walkP1Entered.countDown()
                                    assertTrue(releaseWalkP1.await(5, TimeUnit.SECONDS))
                                    jsonResponse(req, categoryJson(slug, edgeJson("cat_p1_stale_end", "A_stale"), hasNextPage = false))
                                } else {
                                    jsonResponse(req, categoryJson(slug, edgeJson("cat_p1_fresh", "A"), hasNextPage = true))
                                }
                            }
                            "A" -> jsonResponse(req, categoryJson(slug, edgeJson("cat_p2", "B"), hasNextPage = true))
                            "B" -> jsonResponse(
                                req,
                                categoryJson(slug, "${edgeJson("cat_p2", "B_dup")},${edgeJson("cat_p3", "C")}", hasNextPage = true)
                            )
                            else -> error("Unexpected category cursor in P2-7 Page 1 repro: $afterCursor")
                        }
                    })
                    .build()

                val extractor = TwitchExtractor(httpClient = client)
                val walkJob = async(Dispatchers.IO) { extractor.getCategoryRooms(category, 3) }
                assertTrue("Category walk Page 1 did not enter network", walkP1Entered.await(5, TimeUnit.SECONDS))

                assertEquals(listOf("cat_p1_fresh"), extractor.getCategoryRooms(category, 1).getOrThrow().map { it.roomId })
                releaseWalkP1.countDown()

                assertEquals(
                    "Superseded stale category Page 1 hasNextPage=false must retry via committed cursor A and return Page 3",
                    listOf("cat_p3"),
                    walkJob.await().getOrThrow().map { it.roomId }
                )
                assertTrue("Retry must walk A -> B after concurrent category Page 1 commit", trace.containsAll(listOf("A", "B")))
            }

            // 3) Stale Page 2 hasNextPage=false during ColdWalk to Page 4 (Popular + Category):
            //    Page 1 committed (2 -> A). ColdWalk to Page 4 starts at Page 2 (after=A) and pauses;
            //    concurrent Page 2 commits hasNextPage=true + cursor B (same entry cursor A, newer requestSeq!);
            //    paused Page 2 returns hasNextPage=false -> walk MUST detect superseded token, retry from cached B -> C -> Page 4!
            for (isCategory in listOf(false, true)) {
                val walkP2Entered = CountDownLatch(1)
                val releaseWalkP2 = CountDownLatch(1)
                val p2Calls = AtomicInteger(0)
                val trace = CopyOnWriteArrayList<String>()
                val prefix = if (isCategory) "cat" else "pop"

                val client = OkHttpClient.Builder()
                    .addInterceptor(Interceptor { chain ->
                        val req = chain.request()
                        val vars = json.parseToJsonElement(readBody(req)).jsonObject["variables"]!!.jsonObject
                        val slug = if (isCategory) (vars["slug"] as JsonPrimitive).content else "valorant"
                        val afterElem = vars["after"]
                        val afterCursor =
                            if (afterElem is JsonNull || afterElem == null) null else (afterElem as JsonPrimitive).content
                        trace.add(afterCursor ?: "<null>")

                        fun pageResp(edgesBody: String, hasNextPage: Boolean): Response =
                            jsonResponse(
                                req,
                                if (isCategory) categoryJson(slug, edgesBody, hasNextPage)
                                else popularJson(edgesBody, hasNextPage)
                            )

                        when (afterCursor) {
                            null -> pageResp(edgeJson("${prefix}_p1", "A"), hasNextPage = true)
                            "A" -> {
                                val callNo = p2Calls.incrementAndGet()
                                if (callNo == 1) {
                                    walkP2Entered.countDown()
                                    assertTrue(releaseWalkP2.await(5, TimeUnit.SECONDS))
                                    pageResp(edgeJson("${prefix}_p2_stale_end", "B_stale"), hasNextPage = false)
                                } else {
                                    pageResp(edgeJson("${prefix}_p2_fresh", "B"), hasNextPage = true)
                                }
                            }
                            "B" -> pageResp(
                                "${edgeJson("${prefix}_p2_fresh", "B_dup")},${edgeJson("${prefix}_p3", "C")}",
                                hasNextPage = true
                            )
                            "C" -> pageResp(
                                "${edgeJson("${prefix}_p3", "C_dup")},${edgeJson("${prefix}_p4", "D")}",
                                hasNextPage = true
                            )
                            else -> error("Unexpected cursor in P2-7 Page 2 stale-end test (isCategory=$isCategory): $afterCursor")
                        }
                    })
                    .build()

                val extractor = TwitchExtractor(httpClient = client)
                val p1 = if (isCategory) extractor.getCategoryRooms(category, 1) else extractor.getPopularRooms(1)
                assertEquals(listOf("${prefix}_p1"), p1.getOrThrow().map { it.roomId })

                val walkJob = async(Dispatchers.IO) {
                    if (isCategory) extractor.getCategoryRooms(category, 4) else extractor.getPopularRooms(4)
                }
                assertTrue("Walk Page 2 did not enter network (isCategory=$isCategory)", walkP2Entered.await(5, TimeUnit.SECONDS))

                val p2 = if (isCategory) extractor.getCategoryRooms(category, 2) else extractor.getPopularRooms(2)
                assertEquals(listOf("${prefix}_p2_fresh"), p2.getOrThrow().map { it.roomId })
                releaseWalkP2.countDown()

                assertEquals(
                    "Superseded stale Page 2 hasNextPage=false must retry from cached cursor B and reach Page 4 (isCategory=$isCategory)",
                    listOf("${prefix}_p4"),
                    walkJob.await().getOrThrow().map { it.roomId }
                )
                assertEquals(
                    "Page 2 must only be called twice (paused walk + concurrent Page 2); retry jumps directly to B -> C",
                    2,
                    p2Calls.get()
                )
                assertTrue(trace.containsAll(listOf("B", "C")))
            }

            // 4) Control: Non-superseded genuine Page 1 hasNextPage=false during ColdWalk to Page 3 commits END_SENTINEL and returns emptyList()
            run {
                val p1Calls = AtomicInteger(0)
                val client = OkHttpClient.Builder()
                    .addInterceptor(Interceptor { chain ->
                        val req = chain.request()
                        p1Calls.incrementAndGet()
                        jsonResponse(req, popularJson(edgeJson("only_p1", "A_end"), hasNextPage = false))
                    })
                    .build()
                val extractor = TwitchExtractor(httpClient = client)
                assertEquals(emptyList<String>(), extractor.getPopularRooms(3).getOrThrow().map { it.roomId })
                assertEquals(1, p1Calls.get())
                assertFalse("Genuine non-superseded Page 1 hasNextPage=false must mark supportsPopularPage(2) false", extractor.supportsPopularPage(2))
                assertEquals(emptyList<String>(), extractor.getPopularRooms(3).getOrThrow().map { it.roomId })
                assertEquals("Subsequent Page 3 must short-circuit via committed END_SENTINEL", 1, p1Calls.get())
            }
        }

    @Test
    fun coldWalkIntermediateEmptyEdgesWithHasNextPageTrueFailsRetryablyUnlessVerifiedCacheFallbackExists() =
        runBlocking {
            fun edgeJson(login: String, cursor: String): String = """
                {
                  "cursor": "$cursor",
                  "node": {
                    "id": "id_$login",
                    "title": "Stream $login",
                    "type": "live",
                    "viewersCount": 2700,
                    "previewImageURL": "https://static-cdn.jtvnw.net/$login.jpg",
                    "broadcaster": { "id": "b_$login", "login": "$login", "displayName": "$login", "profileImageURL": "" },
                    "game": { "id": "g_valorant", "slug": "valorant", "name": "VALORANT", "displayName": "VALORANT" }
                  }
                }
            """.trimIndent()

            fun popularJson(edgesBody: String, hasNextPage: Boolean): String =
                """{"data":{"streams":{"pageInfo":{"hasNextPage":$hasNextPage},"edges":[$edgesBody]}}}"""

            fun categoryJson(slug: String, edgesBody: String, hasNextPage: Boolean): String =
                """{"data":{"game":{"id":"g_$slug","slug":"$slug","displayName":"$slug","streams":{"pageInfo":{"hasNextPage":$hasNextPage},"edges":[$edgesBody]}}}}"""

            val category = LiveCategory(
                platform = Platform.TWITCH,
                id = "valorant",
                parentId = "twitch_top",
                name = "VALORANT"
            )

            // 1) Exact Codex Round 14 + Round 19 #17 P2-8 Repro — Popular & Category streams:
            //    Cold start Page 3: Page 1 -> A (hasNextPage=true), Page 2 (A) -> edges=[], hasNextPage=true ->
            //    ColdWalk Page 3 AND direct Page 2 (without cached cursor B) BOTH fail retryably with IOException
            //    without poisoning cache, and recovery loads Page 3 cleanly via cached A -> B!
            for (isCategory in listOf(false, true)) {
                var p2Empty = true
                val trace = CopyOnWriteArrayList<String>()
                val prefix = if (isCategory) "cat" else "pop"

                val client = OkHttpClient.Builder()
                    .addInterceptor(Interceptor { chain ->
                        val req = chain.request()
                        val vars = json.parseToJsonElement(readBody(req)).jsonObject["variables"]!!.jsonObject
                        val slug = if (isCategory) (vars["slug"] as JsonPrimitive).content else "valorant"
                        val afterElem = vars["after"]
                        val afterCursor =
                            if (afterElem is JsonNull || afterElem == null) null else (afterElem as JsonPrimitive).content
                        trace.add(afterCursor ?: "<null>")

                        fun pageResp(edgesBody: String, hasNextPage: Boolean): Response =
                            jsonResponse(
                                req,
                                if (isCategory) categoryJson(slug, edgesBody, hasNextPage)
                                else popularJson(edgesBody, hasNextPage)
                            )

                        when (afterCursor) {
                            null -> pageResp(edgeJson("${prefix}_p1", "A"), hasNextPage = true)
                            "A" -> if (p2Empty) {
                                pageResp(edgesBody = "", hasNextPage = true)
                            } else {
                                pageResp(edgeJson("${prefix}_p2", "B"), hasNextPage = true)
                            }
                            "B" -> pageResp(
                                "${edgeJson("${prefix}_p2", "B_dup")},${edgeJson("${prefix}_p3", "C")}",
                                hasNextPage = true
                            )
                            else -> error("Unexpected cursor in P2-8 cold-walk test (isCategory=$isCategory): $afterCursor")
                        }
                    })
                    .build()

                val extractor = TwitchExtractor(httpClient = client)
                val p3Fail = if (isCategory) extractor.getCategoryRooms(category, 3) else extractor.getPopularRooms(3)
                assertTrue(
                    "ColdWalk Page 3 over intermediate edges=[] + hasNextPage=true must fail with IOException (isCategory=$isCategory)",
                    p3Fail.exceptionOrNull() is IOException
                )
                assertEquals(listOf("<null>", "A"), trace.toList())
                if (!isCategory) {
                    assertTrue("Intermediate empty edges with hasNextPage=true must NOT poison supportsPopularPage(3)", extractor.supportsPopularPage(3))
                }

                // Direct Page 2 without cached cursor B MUST also fail retryably with IOException while preserving cursor A
                trace.clear()
                val directP2 = if (isCategory) extractor.getCategoryRooms(category, 2) else extractor.getPopularRooms(2)
                assertTrue(
                    "Direct Page 2 with contradictory edges=[] + hasNextPage=true and no cached cursor B must fail retryably with IOException (isCategory=$isCategory)",
                    directP2.exceptionOrNull() is IOException
                )
                assertEquals(listOf("A"), trace.toList())
                if (!isCategory) {
                    assertTrue("Direct Page 2 retryable failure must preserve supportsPopularPage(3)", extractor.supportsPopularPage(3))
                }

                // Once Page 2 recovers, Page 3 resumes cleanly from cached cursor A -> B -> [p3]
                trace.clear()
                p2Empty = false
                val p3Recovered = if (isCategory) extractor.getCategoryRooms(category, 3) else extractor.getPopularRooms(3)
                assertEquals(listOf("${prefix}_p3"), p3Recovered.getOrThrow().map { it.roomId })
                assertEquals(listOf("A", "B"), trace.toList())
            }

            // 2) Control: Same-generation verified cached cursor B allows ColdWalk to pass empty Page 2 (edges=[], hasNextPage=true)
            //    and dedupe verified Page 2 logins on Page 3.
            run {
                val walkP2Entered = CountDownLatch(1)
                val releaseWalkP2 = CountDownLatch(1)
                val p2Calls = AtomicInteger(0)

                val client = OkHttpClient.Builder()
                    .addInterceptor(Interceptor { chain ->
                        val req = chain.request()
                        val vars = json.parseToJsonElement(readBody(req)).jsonObject["variables"]!!.jsonObject
                        val afterElem = vars["after"]
                        val afterCursor =
                            if (afterElem is JsonNull || afterElem == null) null else (afterElem as JsonPrimitive).content
                        when (afterCursor) {
                            null -> jsonResponse(req, popularJson(edgeJson("p1_room", "A"), hasNextPage = true))
                            "A" -> {
                                val callNo = p2Calls.incrementAndGet()
                                if (callNo == 1) {
                                    walkP2Entered.countDown()
                                    assertTrue(releaseWalkP2.await(5, TimeUnit.SECONDS))
                                    jsonResponse(req, popularJson(edgesBody = "", hasNextPage = true))
                                } else {
                                    jsonResponse(req, popularJson(edgeJson("p2_verified", "B"), hasNextPage = true))
                                }
                            }
                            "B" -> jsonResponse(
                                req,
                                popularJson("${edgeJson("p2_verified", "B_dup")},${edgeJson("p3_room", "C")}", hasNextPage = true)
                            )
                            else -> error("Unexpected cursor in P2-8 verified cursor fallback test: $afterCursor")
                        }
                    })
                    .build()

                val extractor = TwitchExtractor(httpClient = client)
                assertEquals(listOf("p1_room"), extractor.getPopularRooms(1).getOrThrow().map { it.roomId })

                val walkJob = async(Dispatchers.IO) { extractor.getPopularRooms(3) }
                assertTrue("Walk Page 2 did not enter network", walkP2Entered.await(5, TimeUnit.SECONDS))

                assertEquals(listOf("p2_verified"), extractor.getPopularRooms(2).getOrThrow().map { it.roomId })
                releaseWalkP2.countDown()

                assertEquals(
                    "ColdWalk over empty Page 2 (hasNextPage=true) must advance via same-generation verified cursor B and dedupe p2_verified",
                    listOf("p3_room"),
                    walkJob.await().getOrThrow().map { it.roomId }
                )
            }

            // 3) Control: Same-generation verified END_SENTINEL allows ColdWalk over empty Page 2 (edges=[], hasNextPage=true) to return emptyList()
            run {
                val walkP2Entered = CountDownLatch(1)
                val releaseWalkP2 = CountDownLatch(1)
                val p2Calls = AtomicInteger(0)

                val client = OkHttpClient.Builder()
                    .addInterceptor(Interceptor { chain ->
                        val req = chain.request()
                        val vars = json.parseToJsonElement(readBody(req)).jsonObject["variables"]!!.jsonObject
                        val afterElem = vars["after"]
                        val afterCursor =
                            if (afterElem is JsonNull || afterElem == null) null else (afterElem as JsonPrimitive).content
                        when (afterCursor) {
                            null -> jsonResponse(req, popularJson(edgeJson("p1_room", "A"), hasNextPage = true))
                            "A" -> {
                                val callNo = p2Calls.incrementAndGet()
                                if (callNo == 1) {
                                    walkP2Entered.countDown()
                                    assertTrue(releaseWalkP2.await(5, TimeUnit.SECONDS))
                                    jsonResponse(req, popularJson(edgesBody = "", hasNextPage = true))
                                } else {
                                    jsonResponse(req, popularJson(edgeJson("p2_end", "B_end"), hasNextPage = false))
                                }
                            }
                            else -> error("Unexpected cursor in P2-8 verified END_SENTINEL fallback test: $afterCursor")
                        }
                    })
                    .build()

                val extractor = TwitchExtractor(httpClient = client)
                assertEquals(listOf("p1_room"), extractor.getPopularRooms(1).getOrThrow().map { it.roomId })

                val walkJob = async(Dispatchers.IO) { extractor.getPopularRooms(3) }
                assertTrue("Walk Page 2 did not enter network", walkP2Entered.await(5, TimeUnit.SECONDS))

                assertEquals(listOf("p2_end"), extractor.getPopularRooms(2).getOrThrow().map { it.roomId })
                releaseWalkP2.countDown()

                assertEquals(
                    "ColdWalk over empty Page 2 (hasNextPage=true) must return emptyList() when same-generation END_SENTINEL is cached",
                    emptyList<String>(),
                    walkJob.await().getOrThrow().map { it.roomId }
                )
            }

            // 4) Control: Concurrent Page 1 generation refresh while cold-walk Page 1 returns edges=[] + hasNextPage=true:
            //    Walk detects GenerationDrifted and retries cleanly from fresh cursor A_fresh -> B_fresh -> [p3_fresh].
            run {
                val walkP1Entered = CountDownLatch(1)
                val releaseWalkP1 = CountDownLatch(1)
                val p1Calls = AtomicInteger(0)

                val client = OkHttpClient.Builder()
                    .addInterceptor(Interceptor { chain ->
                        val req = chain.request()
                        val vars = json.parseToJsonElement(readBody(req)).jsonObject["variables"]!!.jsonObject
                        val afterElem = vars["after"]
                        val afterCursor =
                            if (afterElem is JsonNull || afterElem == null) null else (afterElem as JsonPrimitive).content
                        when (afterCursor) {
                            null -> {
                                val callNo = p1Calls.incrementAndGet()
                                if (callNo == 1) {
                                    walkP1Entered.countDown()
                                    assertTrue(releaseWalkP1.await(5, TimeUnit.SECONDS))
                                    jsonResponse(req, popularJson(edgesBody = "", hasNextPage = true))
                                } else {
                                    jsonResponse(req, popularJson(edgeJson("p1_fresh", "A_fresh"), hasNextPage = true))
                                }
                            }
                            "A_fresh" -> jsonResponse(req, popularJson(edgeJson("p2_fresh", "B_fresh"), hasNextPage = true))
                            "B_fresh" -> jsonResponse(req, popularJson(edgeJson("p3_fresh", "C_fresh"), hasNextPage = true))
                            else -> error("Unexpected cursor in P2-8 generation drift fallback test: $afterCursor")
                        }
                    })
                    .build()

                val extractor = TwitchExtractor(httpClient = client)
                val walkJob = async(Dispatchers.IO) { extractor.getPopularRooms(3) }
                assertTrue("Walk Page 1 did not enter network", walkP1Entered.await(5, TimeUnit.SECONDS))

                assertEquals(listOf("p1_fresh"), extractor.getPopularRooms(1).getOrThrow().map { it.roomId })
                releaseWalkP1.countDown()

                assertEquals(
                    "ColdWalk over empty Page 1 (hasNextPage=true) must retry on refreshed generation and return Page 3",
                    listOf("p3_fresh"),
                    walkJob.await().getOrThrow().map { it.roomId }
                )
            }

            // 5) Controls: genuine data.game == null (nonexistent category) AND genuine hasNextPage=false still return Result.success(emptyList())
            run {
                val controlClient = OkHttpClient.Builder()
                    .addInterceptor(Interceptor { chain ->
                        val req = chain.request()
                        val root = json.parseToJsonElement(readBody(req)).jsonObject
                        val query = (root["query"] as JsonPrimitive).content
                        val vars = root["variables"]!!.jsonObject
                        val afterElem = vars["after"]
                        val afterCursor =
                            if (afterElem is JsonNull || afterElem == null) null else (afterElem as JsonPrimitive).content
                        if (query.contains("CategoryStreams")) {
                            val slug = (vars["slug"] as JsonPrimitive).content
                            if (slug == "missing-category") {
                                jsonResponse(req, """{"data":{"game":null}}""")
                            } else {
                                when (afterCursor) {
                                    null -> jsonResponse(req, categoryJson(slug, edgeJson("cat_p1", "A"), hasNextPage = true))
                                    "A" -> jsonResponse(req, categoryJson(slug, edgesBody = "", hasNextPage = false))
                                    else -> error("Unexpected category control cursor: $afterCursor")
                                }
                            }
                        } else {
                            when (afterCursor) {
                                null -> jsonResponse(req, popularJson(edgeJson("pop_p1", "A"), hasNextPage = true))
                                "A" -> jsonResponse(req, popularJson(edgesBody = "", hasNextPage = false))
                                else -> error("Unexpected popular control cursor: $afterCursor")
                            }
                        }
                    })
                    .build()

                val controlExtractor = TwitchExtractor(httpClient = controlClient)
                val missingCat = category.copy(id = "missing-category", name = "Missing")
                assertEquals(
                    "Genuine data.game == null must still succeed with emptyList() on ColdWalk Page 3",
                    emptyList<String>(),
                    controlExtractor.getCategoryRooms(missingCat, 3).getOrThrow().map { it.roomId }
                )
                assertEquals(
                    "Genuine hasNextPage=false with edges=[] on Page 2 must still succeed with emptyList() on ColdWalk Page 3 (Popular)",
                    emptyList<String>(),
                    controlExtractor.getPopularRooms(3).getOrThrow().map { it.roomId }
                )
                assertFalse(controlExtractor.supportsPopularPage(3))
                assertEquals(
                    "Genuine hasNextPage=false with edges=[] on Page 2 must still succeed with emptyList() on ColdWalk Page 3 (Category)",
                    emptyList<String>(),
                    controlExtractor.getCategoryRooms(category, 3).getOrThrow().map { it.roomId }
                )
            }
        }

    @Test
    fun coldWalkStaleMissingGameConnectionSupersededByConcurrentCommitRetriesAndReachesTargetPage() =
        runBlocking {
            fun edgeJson(login: String, cursor: String): String = """
                {
                  "cursor": "$cursor",
                  "node": {
                    "id": "id_$login",
                    "title": "Stream $login",
                    "type": "live",
                    "viewersCount": 3200,
                    "previewImageURL": "https://static-cdn.jtvnw.net/$login.jpg",
                    "broadcaster": { "id": "b_$login", "login": "$login", "displayName": "$login", "profileImageURL": "" },
                    "game": { "id": "g_valorant", "slug": "valorant", "name": "VALORANT", "displayName": "VALORANT" }
                  }
                }
            """.trimIndent()

            fun categoryJson(slug: String, edgesBody: String, hasNextPage: Boolean): String =
                """{"data":{"game":{"id":"g_$slug","slug":"$slug","displayName":"$slug","streams":{"pageInfo":{"hasNextPage":$hasNextPage},"edges":[$edgesBody]}}}}"""

            val category = LiveCategory(
                platform = Platform.TWITCH,
                id = "valorant",
                parentId = "twitch_top",
                name = "VALORANT"
            )

            // 1) Exact Codex Round 15 #17 P2-5 Repro:
            //    Pause getCategoryRooms(category, 3) ColdWalk Page 1 -> concurrent getCategoryRooms(category, 1)
            //    commits valid cursor A -> release paused Page 1 returning error-free {"data":{"game":null}} ->
            //    retry picks up committed cursor A -> walks Page 2 (B) -> returns Page 3 rooms (NOT Success([])).
            run {
                val walkP1Entered = CountDownLatch(1)
                val releaseWalkP1 = CountDownLatch(1)
                val p1Calls = AtomicInteger(0)
                val trace = CopyOnWriteArrayList<String>()

                val client = OkHttpClient.Builder()
                    .addInterceptor(Interceptor { chain ->
                        val req = chain.request()
                        val vars = json.parseToJsonElement(readBody(req)).jsonObject["variables"]!!.jsonObject
                        val slug = (vars["slug"] as JsonPrimitive).content
                        val afterElem = vars["after"]
                        val afterCursor =
                            if (afterElem is JsonNull || afterElem == null) null else (afterElem as JsonPrimitive).content
                        trace.add(afterCursor ?: "<null>")
                        when (afterCursor) {
                            null -> {
                                val callNo = p1Calls.incrementAndGet()
                                if (callNo == 1) {
                                    walkP1Entered.countDown()
                                    assertTrue(releaseWalkP1.await(5, TimeUnit.SECONDS))
                                    jsonResponse(req, """{"data":{"game":null}}""")
                                } else {
                                    jsonResponse(req, categoryJson(slug, edgeJson("cat_p1_fresh", "A"), hasNextPage = true))
                                }
                            }
                            "A" -> jsonResponse(req, categoryJson(slug, edgeJson("cat_p2", "B"), hasNextPage = true))
                            "B" -> jsonResponse(
                                req,
                                categoryJson(
                                    slug,
                                    "${edgeJson("cat_p2", "B_dup")},${edgeJson("cat_p3", "C")}",
                                    hasNextPage = true
                                )
                            )
                            else -> error("Unexpected cursor in P2-5 Page 1 missing-game repro: $afterCursor")
                        }
                    })
                    .build()

                val extractor = TwitchExtractor(httpClient = client)
                val walkJob = async(Dispatchers.IO) { extractor.getCategoryRooms(category, 3) }
                assertTrue("Walk Page 1 did not enter network", walkP1Entered.await(5, TimeUnit.SECONDS))

                assertEquals(listOf("cat_p1_fresh"), extractor.getCategoryRooms(category, 1).getOrThrow().map { it.roomId })
                releaseWalkP1.countDown()

                assertEquals(
                    "Superseded stale Page 1 data.game==null must retry via committed cursor A and return Page 3",
                    listOf("cat_p3"),
                    withTimeout(5_000L) { walkJob.await().getOrThrow() }.map { it.roomId }
                )
                assertEquals("Page 1 must only run twice (paused walk + concurrent commit); retry reuses cursor A", 2, p1Calls.get())
                assertTrue("Retry must walk A -> B after concurrent Page 1 commit", trace.containsAll(listOf("A", "B")))
            }

            // 2) Intermediate Page 2 returning stale {"data":{"game":null}} during ColdWalk to Page 4
            //    after concurrent Page 2 commits cursor B -> retries directly from cached B -> C -> Page 4!
            run {
                val walkP2Entered = CountDownLatch(1)
                val releaseWalkP2 = CountDownLatch(1)
                val p2Calls = AtomicInteger(0)
                val trace = CopyOnWriteArrayList<String>()

                val client = OkHttpClient.Builder()
                    .addInterceptor(Interceptor { chain ->
                        val req = chain.request()
                        val vars = json.parseToJsonElement(readBody(req)).jsonObject["variables"]!!.jsonObject
                        val slug = (vars["slug"] as JsonPrimitive).content
                        val afterElem = vars["after"]
                        val afterCursor =
                            if (afterElem is JsonNull || afterElem == null) null else (afterElem as JsonPrimitive).content
                        trace.add(afterCursor ?: "<null>")
                        when (afterCursor) {
                            null -> jsonResponse(req, categoryJson(slug, edgeJson("cat_p1", "A"), hasNextPage = true))
                            "A" -> {
                                val callNo = p2Calls.incrementAndGet()
                                if (callNo == 1) {
                                    walkP2Entered.countDown()
                                    assertTrue(releaseWalkP2.await(5, TimeUnit.SECONDS))
                                    jsonResponse(req, """{"data":{"game":null}}""")
                                } else {
                                    jsonResponse(req, categoryJson(slug, edgeJson("cat_p2_fresh", "B"), hasNextPage = true))
                                }
                            }
                            "B" -> jsonResponse(
                                req,
                                categoryJson(
                                    slug,
                                    "${edgeJson("cat_p2_fresh", "B_dup")},${edgeJson("cat_p3", "C")}",
                                    hasNextPage = true
                                )
                            )
                            "C" -> jsonResponse(
                                req,
                                categoryJson(
                                    slug,
                                    "${edgeJson("cat_p3", "C_dup")},${edgeJson("cat_p4", "D")}",
                                    hasNextPage = true
                                )
                            )
                            else -> error("Unexpected cursor in P2-5 Page 2 missing-game test: $afterCursor")
                        }
                    })
                    .build()

                val extractor = TwitchExtractor(httpClient = client)
                assertEquals(listOf("cat_p1"), extractor.getCategoryRooms(category, 1).getOrThrow().map { it.roomId })

                val walkJob = async(Dispatchers.IO) { extractor.getCategoryRooms(category, 4) }
                assertTrue("Walk Page 2 did not enter network", walkP2Entered.await(5, TimeUnit.SECONDS))

                assertEquals(listOf("cat_p2_fresh"), extractor.getCategoryRooms(category, 2).getOrThrow().map { it.roomId })
                releaseWalkP2.countDown()

                assertEquals(
                    "Superseded stale Page 2 data.game==null must retry from cached cursor B and reach Page 4",
                    listOf("cat_p4"),
                    withTimeout(5_000L) { walkJob.await().getOrThrow() }.map { it.roomId }
                )
                assertEquals("Page 2 must only run twice (paused walk + concurrent commit); retry jumps to B -> C", 2, p2Calls.get())
                assertTrue(trace.containsAll(listOf("B", "C")))
            }

            // 3) Cache eviction / instance replacement (clearMemoryCaches & LRU eviction, with and without
            //    subsequent recreation) while ColdWalk Page 1 is paused returning {"data":{"game":null}}:
            //    tracker == null || instanceId mismatch -> supersededByNewerRequest == true -> retries cleanly!
            for (evictionMode in listOf("clearMemoryCaches", "lruEviction")) {
                for (recreateWithNewInstance in listOf(false, true)) {
                    val walkP1Entered = CountDownLatch(1)
                    val releaseWalkP1 = CountDownLatch(1)
                    val valorantP1Calls = AtomicInteger(0)

                    val client = OkHttpClient.Builder()
                        .addInterceptor(Interceptor { chain ->
                            val req = chain.request()
                            val vars = json.parseToJsonElement(readBody(req)).jsonObject["variables"]!!.jsonObject
                            val slug = (vars["slug"] as JsonPrimitive).content
                            val afterElem = vars["after"]
                            val afterCursor =
                                if (afterElem is JsonNull || afterElem == null) null else (afterElem as JsonPrimitive).content

                            if (slug != "valorant") {
                                return@Interceptor jsonResponse(
                                    req,
                                    categoryJson(slug, edgeJson("${slug}_p1", "cur_${slug}_p2"), hasNextPage = true)
                                )
                            }

                            when (afterCursor) {
                                null -> {
                                    val callNo = valorantP1Calls.incrementAndGet()
                                    if (callNo == 1) {
                                        walkP1Entered.countDown()
                                        assertTrue(releaseWalkP1.await(5, TimeUnit.SECONDS))
                                        jsonResponse(req, """{"data":{"game":null}}""")
                                    } else {
                                        jsonResponse(req, categoryJson(slug, edgeJson("cat_p1_reborn", "A"), hasNextPage = true))
                                    }
                                }
                                "A" -> jsonResponse(req, categoryJson(slug, edgeJson("cat_p2", "B"), hasNextPage = true))
                                "B" -> jsonResponse(req, categoryJson(slug, edgeJson("cat_p3", "C"), hasNextPage = true))
                                else -> error("Unexpected cursor in eviction test ($evictionMode, recreate=$recreateWithNewInstance): $afterCursor")
                            }
                        })
                        .build()

                    val extractor = TwitchExtractor(httpClient = client)
                    val walkJob = async(Dispatchers.IO) { extractor.getCategoryRooms(category, 3) }
                    assertTrue(
                        "Walk Page 1 did not enter network ($evictionMode, recreate=$recreateWithNewInstance)",
                        walkP1Entered.await(5, TimeUnit.SECONDS)
                    )

                    if (evictionMode == "clearMemoryCaches") {
                        extractor.clearMemoryCaches()
                    } else {
                        for (idx in 1..10) {
                            val otherCat = LiveCategory(Platform.TWITCH, "other_cat_$idx", "twitch_top", "Other $idx")
                            assertEquals(
                                listOf("other_cat_${idx}_p1"),
                                extractor.getCategoryRooms(otherCat, 1).getOrThrow().map { it.roomId }
                            )
                        }
                    }

                    if (recreateWithNewInstance) {
                        assertEquals(
                            listOf("cat_p1_reborn"),
                            extractor.getCategoryRooms(category, 1).getOrThrow().map { it.roomId }
                        )
                    }

                    releaseWalkP1.countDown()
                    assertEquals(
                        "Evicted/replaced cache instance returning data.game==null must retry and reach Page 3 ($evictionMode, recreate=$recreateWithNewInstance)",
                        listOf("cat_p3"),
                        withTimeout(5_000L) { walkJob.await().getOrThrow() }.map { it.roomId }
                    )
                    assertEquals(2, valorantP1Calls.get())
                }
            }

            // 4) Control 1: Genuine {"data":{"game":null}} with NO concurrent request returns Success(emptyList())
            //    in exactly 1 network call (no unnecessary retry) on both ColdWalk Page 1, ColdWalk Page 2, and Direct Page 1.
            run {
                val missingCalls = AtomicInteger(0)
                val p2MissingCalls = AtomicInteger(0)
                val client = OkHttpClient.Builder()
                    .addInterceptor(Interceptor { chain ->
                        val req = chain.request()
                        val vars = json.parseToJsonElement(readBody(req)).jsonObject["variables"]!!.jsonObject
                        val slug = (vars["slug"] as JsonPrimitive).content
                        val afterElem = vars["after"]
                        val afterCursor =
                            if (afterElem is JsonNull || afterElem == null) null else (afterElem as JsonPrimitive).content
                        when (slug) {
                            "nonexistent-slug" -> {
                                missingCalls.incrementAndGet()
                                jsonResponse(req, """{"data":{"game":null}}""")
                            }
                            "vanishing-page2-slug" -> when (afterCursor) {
                                null -> jsonResponse(req, categoryJson(slug, edgeJson("p1_ok", "A"), hasNextPage = true))
                                "A" -> {
                                    p2MissingCalls.incrementAndGet()
                                    jsonResponse(req, """{"data":{"game":null}}""")
                                }
                                else -> error("Unexpected cursor for vanishing-page2-slug: $afterCursor")
                            }
                            else -> error("Unexpected slug: $slug")
                        }
                    })
                    .build()

                val extractor = TwitchExtractor(httpClient = client)
                val missingCat = category.copy(id = "nonexistent-slug", name = "Missing")
                assertEquals(emptyList<String>(), extractor.getCategoryRooms(missingCat, 3).getOrThrow().map { it.roomId })
                assertEquals("Genuine data.game==null ColdWalk must issue exactly 1 network call", 1, missingCalls.get())

                assertEquals(emptyList<String>(), extractor.getCategoryRooms(missingCat, 1).getOrThrow().map { it.roomId })
                assertEquals("Direct Page 1 genuine data.game==null must issue exactly 1 network call", 2, missingCalls.get())

                val vanishingP2Cat = category.copy(id = "vanishing-page2-slug", name = "VanishingP2")
                assertEquals(emptyList<String>(), extractor.getCategoryRooms(vanishingP2Cat, 4).getOrThrow().map { it.roomId })
                assertEquals("Non-superseded Page 2 data.game==null during ColdWalk must issue exactly 1 Page 2 call", 1, p2MissingCalls.get())
            }

            // 5) Control 2: Concurrent Page 1 started and threw transient error (leaving latestPage1Seq > token.requestSeq)
            //    while paused Page 1 returns genuine {"data":{"game":null}} -> retries once with fresh seq and returns Success(emptyList()).
            run {
                val walkP1Entered = CountDownLatch(1)
                val releaseWalkP1 = CountDownLatch(1)
                val p1Calls = AtomicInteger(0)

                val client = OkHttpClient.Builder()
                    .addInterceptor(Interceptor { chain ->
                        val req = chain.request()
                        when (p1Calls.incrementAndGet()) {
                            1 -> {
                                walkP1Entered.countDown()
                                assertTrue(releaseWalkP1.await(5, TimeUnit.SECONDS))
                                jsonResponse(req, """{"data":{"game":null}}""")
                            }
                            2 -> jsonResponse(req, """{"error":"upstream 500"}""", code = 500)
                            3 -> jsonResponse(req, """{"data":{"game":null}}""")
                            else -> error("Unexpected retry count after fresh seq confirmed genuine data.game==null")
                        }
                    })
                    .build()

                val extractor = TwitchExtractor(httpClient = client)
                val missingCat = category.copy(id = "missing-with-failed-peer", name = "MissingPeerFail")
                val walkJob = async(Dispatchers.IO) { extractor.getCategoryRooms(missingCat, 3) }
                assertTrue("Walk Page 1 did not enter network", walkP1Entered.await(5, TimeUnit.SECONDS))

                val failedPeer = extractor.getCategoryRooms(missingCat, 1)
                assertTrue("Concurrent Page 1 peer should fail with HTTP 500 IOException", failedPeer.exceptionOrNull() is IOException)
                releaseWalkP1.countDown()

                assertEquals(
                    "After failed concurrent peer advanced latestPage1Seq, ColdWalk must retry once with fresh seq and return Success(emptyList())",
                    emptyList<String>(),
                    withTimeout(5_000L) { walkJob.await().getOrThrow() }.map { it.roomId }
                )
                assertEquals("Expected exactly 3 calls (paused walk + failed peer + single fresh-seq confirmation)", 3, p1Calls.get())
            }
        }

    @Test
    fun targetPageCachedAndColdWalkRetrySupersededStaleEmptyResponsesAcrossSameCursorGenerationRefresh() =
        runBlocking {
            fun edgeJson(login: String, cursor: String): String = """
                {
                  "cursor": "$cursor",
                  "node": {
                    "id": "id_$login",
                    "title": "Stream $login",
                    "type": "live",
                    "viewersCount": 3500,
                    "previewImageURL": "https://static-cdn.jtvnw.net/$login.jpg",
                    "broadcaster": { "id": "b_$login", "login": "$login", "displayName": "$login", "profileImageURL": "" },
                    "game": { "id": "g_valorant", "slug": "valorant", "name": "VALORANT", "displayName": "VALORANT" }
                  }
                }
            """.trimIndent()

            fun popularJson(edgesBody: String, hasNextPage: Boolean): String =
                """{"data":{"streams":{"pageInfo":{"hasNextPage":$hasNextPage},"edges":[$edgesBody]}}}"""

            fun categoryJson(slug: String, edgesBody: String, hasNextPage: Boolean): String =
                """{"data":{"game":{"id":"g_$slug","slug":"$slug","displayName":"$slug","streams":{"pageInfo":{"hasNextPage":$hasNextPage},"edges":[$edgesBody]}}}}"""

            val category = LiveCategory(
                platform = Platform.TWITCH,
                id = "valorant",
                parentId = "twitch_top",
                name = "VALORANT"
            )

            // 1) Exact Codex Round 16 #17 P2-8 Repro — CachedPage returning error-free {"data":{"game":null}}
            //    after Page 1 refreshes gen 1 -> gen 2 committing literally identical cursor "A":
            //    entryCursorDrifted == false, supersededByNewerRequest == true, committedGeneration == null ->
            //    MUST retry Page 2 under gen 2 and return live Page 2 rooms!
            run {
                val p1Calls = AtomicInteger(0)
                val p2Calls = AtomicInteger(0)
                val pausedP2Entered = CountDownLatch(1)
                val releasePausedP2 = CountDownLatch(1)

                val client = OkHttpClient.Builder()
                    .addInterceptor(Interceptor { chain ->
                        val req = chain.request()
                        val vars = json.parseToJsonElement(readBody(req)).jsonObject["variables"]!!.jsonObject
                        val slug = (vars["slug"] as JsonPrimitive).content
                        val afterElem = vars["after"]
                        val afterCursor =
                            if (afterElem is JsonNull || afterElem == null) null else (afterElem as JsonPrimitive).content
                        when (afterCursor) {
                            null -> {
                                val gen = p1Calls.incrementAndGet()
                                jsonResponse(
                                    req,
                                    categoryJson(slug, edgeJson("cat_p1_gen$gen", "A"), hasNextPage = true)
                                )
                            }
                            "A" -> {
                                val callNo = p2Calls.incrementAndGet()
                                if (callNo == 1) {
                                    pausedP2Entered.countDown()
                                    assertTrue(releasePausedP2.await(5, TimeUnit.SECONDS))
                                    jsonResponse(req, """{"data":{"game":null}}""")
                                } else {
                                    jsonResponse(
                                        req,
                                        categoryJson(
                                            slug,
                                            "${edgeJson("cat_p1_gen2", "A_dup")},${edgeJson("cat_p2_live", "B")}",
                                            hasNextPage = true
                                        )
                                    )
                                }
                            }
                            else -> error("Unexpected cursor in P2-8 CachedPage null-game repro: $afterCursor")
                        }
                    })
                    .build()

                val extractor = TwitchExtractor(httpClient = client)
                assertEquals(listOf("cat_p1_gen1"), extractor.getCategoryRooms(category, 1).getOrThrow().map { it.roomId })

                val pausedP2Job = async(Dispatchers.IO) { extractor.getCategoryRooms(category, 2) }
                assertTrue("CachedPage Page 2 did not enter network", pausedP2Entered.await(5, TimeUnit.SECONDS))

                // Refresh Page 1 -> gen 2 committing the EXACT SAME literal cursor "A"
                assertEquals(listOf("cat_p1_gen2"), extractor.getCategoryRooms(category, 1).getOrThrow().map { it.roomId })
                releasePausedP2.countDown()

                assertEquals(
                    "Superseded CachedPage data.game==null across same-cursor gen 1->2 refresh must retry and return live Page 2 rooms",
                    listOf("cat_p2_live"),
                    withTimeout(5_000L) { pausedP2Job.await().getOrThrow() }.map { it.roomId }
                )
                assertEquals("Expected initial paused call + 1 gen-2 retry for Page 2", 2, p2Calls.get())
            }

            // 2) Same repro for CachedPage returning stale edges=[] (both hasNextPage=false and hasNextPage=true)
            //    for BOTH Popular and Category streams across same-cursor gen 1 -> gen 2 refresh!
            for (isCategory in listOf(false, true)) {
                for (staleHasNextPage in listOf(false, true)) {
                    val p1Calls = AtomicInteger(0)
                    val p2Calls = AtomicInteger(0)
                    val pausedP2Entered = CountDownLatch(1)
                    val releasePausedP2 = CountDownLatch(1)
                    val prefix = if (isCategory) "cat" else "pop"

                    val client = OkHttpClient.Builder()
                        .addInterceptor(Interceptor { chain ->
                            val req = chain.request()
                            val vars = json.parseToJsonElement(readBody(req)).jsonObject["variables"]!!.jsonObject
                            val slug = if (isCategory) (vars["slug"] as JsonPrimitive).content else "valorant"
                            val afterElem = vars["after"]
                            val afterCursor =
                                if (afterElem is JsonNull || afterElem == null) null else (afterElem as JsonPrimitive).content

                            fun pageResp(edgesBody: String, hasNextPage: Boolean): Response =
                                jsonResponse(
                                    req,
                                    if (isCategory) categoryJson(slug, edgesBody, hasNextPage)
                                    else popularJson(edgesBody, hasNextPage)
                                )

                            when (afterCursor) {
                                null -> {
                                    val gen = p1Calls.incrementAndGet()
                                    pageResp(edgeJson("${prefix}_p1_gen$gen", "A"), hasNextPage = true)
                                }
                                "A" -> {
                                    val callNo = p2Calls.incrementAndGet()
                                    if (callNo == 1) {
                                        pausedP2Entered.countDown()
                                        assertTrue(releasePausedP2.await(5, TimeUnit.SECONDS))
                                        pageResp(edgesBody = "", hasNextPage = staleHasNextPage)
                                    } else {
                                        pageResp(
                                            "${edgeJson("${prefix}_p1_gen2", "A_dup")},${edgeJson("${prefix}_p2_live", "B")}",
                                            hasNextPage = true
                                        )
                                    }
                                }
                                "B" -> pageResp(edgeJson("${prefix}_p3_live", "C"), hasNextPage = true)
                                else -> error("Unexpected cursor in P2-8 CachedPage empty-edges test (isCategory=$isCategory): $afterCursor")
                            }
                        })
                        .build()

                    val extractor = TwitchExtractor(httpClient = client)
                    val p1Gen1 = if (isCategory) extractor.getCategoryRooms(category, 1) else extractor.getPopularRooms(1)
                    assertEquals(listOf("${prefix}_p1_gen1"), p1Gen1.getOrThrow().map { it.roomId })

                    val pausedP2Job = async(Dispatchers.IO) {
                        if (isCategory) extractor.getCategoryRooms(category, 2) else extractor.getPopularRooms(2)
                    }
                    assertTrue(
                        "CachedPage Page 2 did not enter network (isCategory=$isCategory, staleHasNextPage=$staleHasNextPage)",
                        pausedP2Entered.await(5, TimeUnit.SECONDS)
                    )

                    val p1Gen2 = if (isCategory) extractor.getCategoryRooms(category, 1) else extractor.getPopularRooms(1)
                    assertEquals(listOf("${prefix}_p1_gen2"), p1Gen2.getOrThrow().map { it.roomId })
                    releasePausedP2.countDown()

                    assertEquals(
                        "Superseded CachedPage empty edges must retry under gen 2 (isCategory=$isCategory, staleHasNextPage=$staleHasNextPage)",
                        listOf("${prefix}_p2_live"),
                        withTimeout(5_000L) { pausedP2Job.await().getOrThrow() }.map { it.roomId }
                    )
                    assertEquals(2, p2Calls.get())

                    // Page 3 remains navigable via committed gen-2 cursor B
                    val p3 = if (isCategory) extractor.getCategoryRooms(category, 3) else extractor.getPopularRooms(3)
                    assertEquals(listOf("${prefix}_p3_live"), p3.getOrThrow().map { it.roomId })
                }
            }

            // 3) ColdWalk finalResult target-page exit across same-cursor gen 1 -> gen 2 refresh (cursors A, B unchanged):
            //    ColdWalk walks Page 1 (A) -> Page 2 (B) -> pauses on target Page 3 -> Page 1 & Page 2 refresh to gen 2
            //    committing literally identical cursors A and B -> paused Page 3 returns stale {"data":{"game":null}}
            //    or stale edges=[], hasNextPage=false -> MUST retry cleanly and return live Page 3 rooms!
            for (mode in listOf("category_null_game", "category_empty_end", "popular_empty_end")) {
                val isCategory = mode != "popular_empty_end"
                val p1Calls = AtomicInteger(0)
                val p2Calls = AtomicInteger(0)
                val p3Calls = AtomicInteger(0)
                val pausedP3Entered = CountDownLatch(1)
                val releasePausedP3 = CountDownLatch(1)
                val prefix = if (isCategory) "cat" else "pop"

                val client = OkHttpClient.Builder()
                    .addInterceptor(Interceptor { chain ->
                        val req = chain.request()
                        val vars = json.parseToJsonElement(readBody(req)).jsonObject["variables"]!!.jsonObject
                        val slug = if (isCategory) (vars["slug"] as JsonPrimitive).content else "valorant"
                        val afterElem = vars["after"]
                        val afterCursor =
                            if (afterElem is JsonNull || afterElem == null) null else (afterElem as JsonPrimitive).content

                        fun pageResp(edgesBody: String, hasNextPage: Boolean): Response =
                            jsonResponse(
                                req,
                                if (isCategory) categoryJson(slug, edgesBody, hasNextPage)
                                else popularJson(edgesBody, hasNextPage)
                            )

                        when (afterCursor) {
                            null -> {
                                val gen = p1Calls.incrementAndGet()
                                pageResp(edgeJson("${prefix}_p1_gen$gen", "A"), hasNextPage = true)
                            }
                            "A" -> {
                                val gen = p2Calls.incrementAndGet()
                                pageResp(edgeJson("${prefix}_p2_gen$gen", "B"), hasNextPage = true)
                            }
                            "B" -> {
                                val callNo = p3Calls.incrementAndGet()
                                if (callNo == 1) {
                                    pausedP3Entered.countDown()
                                    assertTrue(releasePausedP3.await(5, TimeUnit.SECONDS))
                                    if (mode == "category_null_game") {
                                        jsonResponse(req, """{"data":{"game":null}}""")
                                    } else {
                                        pageResp(edgesBody = "", hasNextPage = false)
                                    }
                                } else {
                                    pageResp(
                                        "${edgeJson("${prefix}_p2_gen2", "B_dup")},${edgeJson("${prefix}_p3_live", "C")}",
                                        hasNextPage = true
                                    )
                                }
                            }
                            else -> error("Unexpected cursor in P2-8 ColdWalk finalResult test ($mode): $afterCursor")
                        }
                    })
                    .build()

                val extractor = TwitchExtractor(httpClient = client)
                val coldWalkP3Job = async(Dispatchers.IO) {
                    if (isCategory) extractor.getCategoryRooms(category, 3) else extractor.getPopularRooms(3)
                }
                assertTrue("ColdWalk target Page 3 did not enter network ($mode)", pausedP3Entered.await(5, TimeUnit.SECONDS))

                // Refresh Page 1 -> gen 2 (same cursor A) and Page 2 -> gen 2 (same cursor B)
                val p1Gen2 = if (isCategory) extractor.getCategoryRooms(category, 1) else extractor.getPopularRooms(1)
                assertEquals(listOf("${prefix}_p1_gen2"), p1Gen2.getOrThrow().map { it.roomId })
                val p2Gen2 = if (isCategory) extractor.getCategoryRooms(category, 2) else extractor.getPopularRooms(2)
                assertEquals(listOf("${prefix}_p2_gen2"), p2Gen2.getOrThrow().map { it.roomId })

                releasePausedP3.countDown()
                assertEquals(
                    "Superseded ColdWalk finalResult empty response across same-cursor gen 1->2 refresh must retry and return live Page 3 ($mode)",
                    listOf("${prefix}_p3_live"),
                    withTimeout(5_000L) { coldWalkP3Job.await().getOrThrow() }.map { it.roomId }
                )
                assertEquals("Expected 2 Page 3 calls (paused ColdWalk + retry under gen 2) ($mode)", 2, p3Calls.get())
            }

            // 4) CachedPage superseded by same-generation concurrent Page 2 AND by cache clear (eviction):
            //    Both stale {"data":{"game":null}} and stale edges=[], hasNextPage=false retry cleanly!
            run {
                // 4a: Same-generation concurrent Page 2
                for (isCategory in listOf(false, true)) {
                    val p2Calls = AtomicInteger(0)
                    val pausedP2Entered = CountDownLatch(1)
                    val releasePausedP2 = CountDownLatch(1)
                    val prefix = if (isCategory) "cat" else "pop"

                    val client = OkHttpClient.Builder()
                        .addInterceptor(Interceptor { chain ->
                            val req = chain.request()
                            val vars = json.parseToJsonElement(readBody(req)).jsonObject["variables"]!!.jsonObject
                            val slug = if (isCategory) (vars["slug"] as JsonPrimitive).content else "valorant"
                            val afterElem = vars["after"]
                            val afterCursor =
                                if (afterElem is JsonNull || afterElem == null) null else (afterElem as JsonPrimitive).content
                            fun pageResp(edgesBody: String, hasNextPage: Boolean): Response =
                                jsonResponse(
                                    req,
                                    if (isCategory) categoryJson(slug, edgesBody, hasNextPage)
                                    else popularJson(edgesBody, hasNextPage)
                                )
                            when (afterCursor) {
                                null -> pageResp(edgeJson("${prefix}_p1", "A"), hasNextPage = true)
                                "A" -> {
                                    when (p2Calls.incrementAndGet()) {
                                        1 -> {
                                            pausedP2Entered.countDown()
                                            assertTrue(releasePausedP2.await(5, TimeUnit.SECONDS))
                                            if (isCategory) jsonResponse(req, """{"data":{"game":null}}""")
                                            else pageResp(edgesBody = "", hasNextPage = false)
                                        }
                                        else -> pageResp(edgeJson("${prefix}_p2_same_gen_live", "B"), hasNextPage = true)
                                    }
                                }
                                else -> error("Unexpected cursor in same-gen concurrent Page 2 test: $afterCursor")
                            }
                        })
                        .build()

                    val extractor = TwitchExtractor(httpClient = client)
                    val p1 = if (isCategory) extractor.getCategoryRooms(category, 1) else extractor.getPopularRooms(1)
                    assertEquals(listOf("${prefix}_p1"), p1.getOrThrow().map { it.roomId })

                    val oldP2Job = async(Dispatchers.IO) {
                        if (isCategory) extractor.getCategoryRooms(category, 2) else extractor.getPopularRooms(2)
                    }
                    assertTrue(pausedP2Entered.await(5, TimeUnit.SECONDS))

                    // Concurrent Page 2 in same generation supersedes oldP2Job's requestSeq
                    val peerP2 = if (isCategory) extractor.getCategoryRooms(category, 2) else extractor.getPopularRooms(2)
                    assertEquals(listOf("${prefix}_p2_same_gen_live"), peerP2.getOrThrow().map { it.roomId })
                    releasePausedP2.countDown()

                    assertEquals(
                        "Same-generation superseded CachedPage empty response must retry (isCategory=$isCategory)",
                        listOf("${prefix}_p2_same_gen_live"),
                        withTimeout(5_000L) { oldP2Job.await().getOrThrow() }.map { it.roomId }
                    )
                    assertEquals(3, p2Calls.get())
                }

                // 4b: Cache eviction via clearMemoryCaches() while Category CachedPage Page 2 is paused
                val p1Calls = AtomicInteger(0)
                val p2Calls = AtomicInteger(0)
                val pausedP2Entered = CountDownLatch(1)
                val releasePausedP2 = CountDownLatch(1)

                val evictionClient = OkHttpClient.Builder()
                    .addInterceptor(Interceptor { chain ->
                        val req = chain.request()
                        val vars = json.parseToJsonElement(readBody(req)).jsonObject["variables"]!!.jsonObject
                        val slug = (vars["slug"] as JsonPrimitive).content
                        val afterElem = vars["after"]
                        val afterCursor =
                            if (afterElem is JsonNull || afterElem == null) null else (afterElem as JsonPrimitive).content
                        when (afterCursor) {
                            null -> {
                                val n = p1Calls.incrementAndGet()
                                jsonResponse(req, categoryJson(slug, edgeJson("cat_p1_$n", "A"), hasNextPage = true))
                            }
                            "A" -> {
                                if (p2Calls.incrementAndGet() == 1) {
                                    pausedP2Entered.countDown()
                                    assertTrue(releasePausedP2.await(5, TimeUnit.SECONDS))
                                    jsonResponse(req, """{"data":{"game":null}}""")
                                } else {
                                    jsonResponse(req, categoryJson(slug, edgeJson("cat_p2_reborn", "B"), hasNextPage = true))
                                }
                            }
                            else -> error("Unexpected cursor in CachedPage eviction test: $afterCursor")
                        }
                    })
                    .build()

                val evictionExtractor = TwitchExtractor(httpClient = evictionClient)
                assertEquals(listOf("cat_p1_1"), evictionExtractor.getCategoryRooms(category, 1).getOrThrow().map { it.roomId })

                val pausedP2Job = async(Dispatchers.IO) { evictionExtractor.getCategoryRooms(category, 2) }
                assertTrue(pausedP2Entered.await(5, TimeUnit.SECONDS))

                evictionExtractor.clearMemoryCaches()
                releasePausedP2.countDown()

                assertEquals(
                    "Cleared cache CachedPage returning data.game==null must retry cleanly and return reborn Page 2",
                    listOf("cat_p2_reborn"),
                    withTimeout(5_000L) { pausedP2Job.await().getOrThrow() }.map { it.roomId }
                )
                assertEquals(2, p1Calls.get())
                assertEquals(2, p2Calls.get())
            }

            // 5) FirstPage superseded by concurrent Page 1 commit returning stale {"data":{"game":null}}
            //    or stale edges=[], hasNextPage=false retries cleanly and returns live Page 1 rooms!
            for (isCategory in listOf(false, true)) {
                val p1Calls = AtomicInteger(0)
                val pausedP1Entered = CountDownLatch(1)
                val releasePausedP1 = CountDownLatch(1)
                val prefix = if (isCategory) "cat" else "pop"

                val client = OkHttpClient.Builder()
                    .addInterceptor(Interceptor { chain ->
                        val req = chain.request()
                        val vars = json.parseToJsonElement(readBody(req)).jsonObject["variables"]!!.jsonObject
                        val slug = if (isCategory) (vars["slug"] as JsonPrimitive).content else "valorant"
                        when (p1Calls.incrementAndGet()) {
                            1 -> {
                                pausedP1Entered.countDown()
                                assertTrue(releasePausedP1.await(5, TimeUnit.SECONDS))
                                if (isCategory) jsonResponse(req, """{"data":{"game":null}}""")
                                else jsonResponse(req, popularJson(edgesBody = "", hasNextPage = false))
                            }
                            else -> jsonResponse(
                                req,
                                if (isCategory) categoryJson(slug, edgeJson("${prefix}_p1_live", "A"), hasNextPage = true)
                                else popularJson(edgeJson("${prefix}_p1_live", "A"), hasNextPage = true)
                            )
                        }
                    })
                    .build()

                val extractor = TwitchExtractor(httpClient = client)
                val oldP1Job = async(Dispatchers.IO) {
                    if (isCategory) extractor.getCategoryRooms(category, 1) else extractor.getPopularRooms(1)
                }
                assertTrue(pausedP1Entered.await(5, TimeUnit.SECONDS))

                val peerP1 = if (isCategory) extractor.getCategoryRooms(category, 1) else extractor.getPopularRooms(1)
                assertEquals(listOf("${prefix}_p1_live"), peerP1.getOrThrow().map { it.roomId })
                releasePausedP1.countDown()

                assertEquals(
                    "Superseded FirstPage returning stale empty response must retry and return live Page 1 (isCategory=$isCategory)",
                    listOf("${prefix}_p1_live"),
                    withTimeout(5_000L) { oldP1Job.await().getOrThrow() }.map { it.roomId }
                )
                assertEquals(3, p1Calls.get())
            }

            // 6) Controls:
            //    6a) Legitimate empty {"data":{"game":null}} and legitimate edges=[], hasNextPage=false on Page 2
            //        in CURRENT generation (supersededByNewerRequest == false) -> Success(emptyList()) in 1 call!
            //    6b) Non-empty Page 2 response with same literal cursor A across gen 1 -> gen 2 -> returns rooms in 1 call!
            run {
                val catNullP2Calls = AtomicInteger(0)
                val catEndP2Calls = AtomicInteger(0)
                val popEndP2Calls = AtomicInteger(0)

                val controlClient = OkHttpClient.Builder()
                    .addInterceptor(Interceptor { chain ->
                        val req = chain.request()
                        val root = json.parseToJsonElement(readBody(req)).jsonObject
                        val query = (root["query"] as JsonPrimitive).content
                        val vars = root["variables"]!!.jsonObject
                        val afterElem = vars["after"]
                        val afterCursor =
                            if (afterElem is JsonNull || afterElem == null) null else (afterElem as JsonPrimitive).content
                        if (query.contains("CategoryStreams")) {
                            val slug = (vars["slug"] as JsonPrimitive).content
                            val loginSlug = slug.replace('-', '_')
                            when (afterCursor) {
                                null -> jsonResponse(req, categoryJson(slug, edgeJson("p1_$loginSlug", "A"), hasNextPage = true))
                                "A" -> if (slug == "null-p2-cat") {
                                    catNullP2Calls.incrementAndGet()
                                    jsonResponse(req, """{"data":{"game":null}}""")
                                } else {
                                    catEndP2Calls.incrementAndGet()
                                    jsonResponse(req, categoryJson(slug, edgesBody = "", hasNextPage = false))
                                }
                                else -> error("Unexpected category control cursor: $afterCursor")
                            }
                        } else {
                            when (afterCursor) {
                                null -> jsonResponse(req, popularJson(edgeJson("pop_p1", "A"), hasNextPage = true))
                                "A" -> {
                                    popEndP2Calls.incrementAndGet()
                                    jsonResponse(req, popularJson(edgesBody = "", hasNextPage = false))
                                }
                                else -> error("Unexpected popular control cursor: $afterCursor")
                            }
                        }
                    })
                    .build()

                val controlExtractor = TwitchExtractor(httpClient = controlClient)
                val nullP2Cat = category.copy(id = "null-p2-cat", name = "NullP2")
                assertEquals(listOf("p1_null_p2_cat"), controlExtractor.getCategoryRooms(nullP2Cat, 1).getOrThrow().map { it.roomId })
                assertEquals(emptyList<String>(), controlExtractor.getCategoryRooms(nullP2Cat, 2).getOrThrow().map { it.roomId })
                assertEquals("Genuine current-gen Page 2 data.game==null must issue exactly 1 Page 2 call", 1, catNullP2Calls.get())

                val endP2Cat = category.copy(id = "end-p2-cat", name = "EndP2")
                assertEquals(listOf("p1_end_p2_cat"), controlExtractor.getCategoryRooms(endP2Cat, 1).getOrThrow().map { it.roomId })
                assertEquals(emptyList<String>(), controlExtractor.getCategoryRooms(endP2Cat, 2).getOrThrow().map { it.roomId })
                assertEquals("Genuine current-gen Page 2 edges=[] hasNextPage=false must issue exactly 1 Page 2 call", 1, catEndP2Calls.get())

                assertEquals(listOf("pop_p1"), controlExtractor.getPopularRooms(1).getOrThrow().map { it.roomId })
                assertEquals(emptyList<String>(), controlExtractor.getPopularRooms(2).getOrThrow().map { it.roomId })
                assertEquals("Genuine current-gen popular Page 2 edges=[] hasNextPage=false must issue exactly 1 Page 2 call", 1, popEndP2Calls.get())
                assertFalse("Genuine current-gen Page 2 hasNextPage=false must mark supportsPopularPage(3) false", controlExtractor.supportsPopularPage(3))

                // 6a-bis: Genuine non-superseded FirstPage returning data.game==null or edges=[], hasNextPage=false -> 1 call each
                val p1NullCalls = AtomicInteger(0)
                val p1EmptyCalls = AtomicInteger(0)
                val p1ControlClient = OkHttpClient.Builder()
                    .addInterceptor(Interceptor { chain ->
                        val req = chain.request()
                        val root = json.parseToJsonElement(readBody(req)).jsonObject
                        val query = (root["query"] as JsonPrimitive).content
                        if (query.contains("CategoryStreams")) {
                            p1NullCalls.incrementAndGet()
                            jsonResponse(req, """{"data":{"game":null}}""")
                        } else {
                            p1EmptyCalls.incrementAndGet()
                            jsonResponse(req, popularJson(edgesBody = "", hasNextPage = false))
                        }
                    })
                    .build()
                val p1ControlExtractor = TwitchExtractor(httpClient = p1ControlClient)
                assertEquals(emptyList<String>(), p1ControlExtractor.getCategoryRooms(category, 1).getOrThrow().map { it.roomId })
                assertEquals("Genuine non-superseded FirstPage data.game==null must issue exactly 1 call", 1, p1NullCalls.get())
                assertEquals(emptyList<String>(), p1ControlExtractor.getPopularRooms(1).getOrThrow().map { it.roomId })
                assertEquals("Genuine non-superseded FirstPage edges=[] hasNextPage=false must issue exactly 1 call", 1, p1EmptyCalls.get())

                // 6b: Non-empty Page 2 with same literal cursor A across gen 1 -> gen 2 returns without extra retry
                val nonEmptyP1Calls = AtomicInteger(0)
                val nonEmptyP2Calls = AtomicInteger(0)
                val nonEmptyP2Entered = CountDownLatch(1)
                val releaseNonEmptyP2 = CountDownLatch(1)

                val nonEmptyClient = OkHttpClient.Builder()
                    .addInterceptor(Interceptor { chain ->
                        val req = chain.request()
                        val vars = json.parseToJsonElement(readBody(req)).jsonObject["variables"]!!.jsonObject
                        val slug = (vars["slug"] as JsonPrimitive).content
                        val afterElem = vars["after"]
                        val afterCursor =
                            if (afterElem is JsonNull || afterElem == null) null else (afterElem as JsonPrimitive).content
                        when (afterCursor) {
                            null -> {
                                val g = nonEmptyP1Calls.incrementAndGet()
                                jsonResponse(req, categoryJson(slug, edgeJson("p1_gen$g", "A"), hasNextPage = true))
                            }
                            "A" -> {
                                nonEmptyP2Calls.incrementAndGet()
                                nonEmptyP2Entered.countDown()
                                assertTrue(releaseNonEmptyP2.await(5, TimeUnit.SECONDS))
                                jsonResponse(req, categoryJson(slug, edgeJson("p2_non_empty", "B"), hasNextPage = true))
                            }
                            else -> error("Unexpected cursor in non-empty control: $afterCursor")
                        }
                    })
                    .build()

                val nonEmptyExtractor = TwitchExtractor(httpClient = nonEmptyClient)
                assertEquals(listOf("p1_gen1"), nonEmptyExtractor.getCategoryRooms(category, 1).getOrThrow().map { it.roomId })
                val nonEmptyP2Job = async(Dispatchers.IO) { nonEmptyExtractor.getCategoryRooms(category, 2) }
                assertTrue(nonEmptyP2Entered.await(5, TimeUnit.SECONDS))
                assertEquals(listOf("p1_gen2"), nonEmptyExtractor.getCategoryRooms(category, 1).getOrThrow().map { it.roomId })
                releaseNonEmptyP2.countDown()

                assertEquals(
                    "Non-empty superseded Page 2 with unchanged cursor A must return rooms without unnecessary retry",
                    listOf("p2_non_empty"),
                    withTimeout(5_000L) { nonEmptyP2Job.await().getOrThrow() }.map { it.roomId }
                )
                assertEquals(1, nonEmptyP2Calls.get())
            }

            // 7) Bounded retry exhaustion: continuous same-cursor generation superseding with stale empty response
            //    across all 3 attempts (initial + MAX_CURSOR_DRIFT_RETRIES = 2) MUST fail with IOException!
            for (staleMode in listOf("null_game", "empty_end")) {
                val p1Calls = AtomicInteger(0)
                val p2Calls = AtomicInteger(0)
                val attemptEntered = Array(3) { CountDownLatch(1) }
                val attemptRelease = Array(3) { CountDownLatch(1) }

                val exhaustClient = OkHttpClient.Builder()
                    .addInterceptor(Interceptor { chain ->
                        val req = chain.request()
                        val vars = json.parseToJsonElement(readBody(req)).jsonObject["variables"]!!.jsonObject
                        val slug = (vars["slug"] as JsonPrimitive).content
                        val afterElem = vars["after"]
                        val afterCursor =
                            if (afterElem is JsonNull || afterElem == null) null else (afterElem as JsonPrimitive).content
                        when (afterCursor) {
                            null -> {
                                val g = p1Calls.incrementAndGet()
                                jsonResponse(req, categoryJson(slug, edgeJson("p1_gen$g", "A"), hasNextPage = true))
                            }
                            "A" -> {
                                val idx = p2Calls.getAndIncrement()
                                attemptEntered[idx].countDown()
                                assertTrue(
                                    "Timed out releasing exhaustion attempt $idx ($staleMode)",
                                    attemptRelease[idx].await(5, TimeUnit.SECONDS)
                                )
                                if (staleMode == "null_game") {
                                    jsonResponse(req, """{"data":{"game":null}}""")
                                } else {
                                    jsonResponse(req, categoryJson(slug, edgesBody = "", hasNextPage = false))
                                }
                            }
                            else -> error("Unexpected cursor in exhaustion test ($staleMode): $afterCursor")
                        }
                    })
                    .build()

                val exhaustExtractor = TwitchExtractor(httpClient = exhaustClient)
                assertEquals(listOf("p1_gen1"), exhaustExtractor.getCategoryRooms(category, 1).getOrThrow().map { it.roomId })

                val exhaustJob = async(Dispatchers.IO) { exhaustExtractor.getCategoryRooms(category, 2) }
                for (attemptIdx in 0..2) {
                    assertTrue(
                        "Exhaustion attempt $attemptIdx did not enter network ($staleMode)",
                        attemptEntered[attemptIdx].await(5, TimeUnit.SECONDS)
                    )
                    // Refresh Page 1 with literally identical cursor "A" to supersede each in-flight attempt!
                    assertEquals(
                        listOf("p1_gen${attemptIdx + 2}"),
                        exhaustExtractor.getCategoryRooms(category, 1).getOrThrow().map { it.roomId }
                    )
                    attemptRelease[attemptIdx].countDown()
                }

                val exhaustResult = withTimeout(5_000L) { exhaustJob.await() }
                assertTrue(
                    "Continuous superseded stale empty responses past retry budget must fail with IOException ($staleMode)",
                    exhaustResult.exceptionOrNull() is IOException
                )
                assertEquals("Expected exactly 3 Page 2 attempts (initial + 2 retries) ($staleMode)", 3, p2Calls.get())
            }
        }

    @Test
    fun deduplicatedEmptyIntermediatePage_preservesHasMoreAndAdvancesPagedRoomFeedToPage3_forPopularAndCategory() =
        runBlocking {
            val category = LiveCategory(
                platform = Platform.TWITCH,
                id = "valorant",
                parentId = "twitch_top",
                name = "VALORANT"
            )

            fun edgeJson(login: String, cursor: String): String = """
                {
                  "cursor": "$cursor",
                  "node": {
                    "id": "id_$login",
                    "title": "Stream $login",
                    "type": "live",
                    "viewersCount": 4200,
                    "previewImageURL": "https://static-cdn.jtvnw.net/$login.jpg",
                    "broadcaster": { "id": "b_$login", "login": "$login", "displayName": "$login", "profileImageURL": "" },
                    "game": { "id": "516575", "slug": "valorant", "name": "VALORANT", "displayName": "VALORANT" }
                  }
                }
            """.trimIndent()

            fun pageJson(
                isCategory: Boolean,
                edgesBody: String,
                hasNextPage: Boolean,
                errorsJson: String? = null
            ): String {
                val errPart = if (errorsJson != null) ""","errors":$errorsJson""" else ""
                val streamsObj = """{"pageInfo":{"hasNextPage":$hasNextPage},"edges":[$edgesBody]}"""
                return if (isCategory) {
                    """{"data":{"game":{"id":"516575","slug":"valorant","displayName":"VALORANT","streams":$streamsObj}}$errPart}"""
                } else {
                    """{"data":{"streams":$streamsObj}$errPart}"""
                }
            }

            // 1) Exact Codex Round 17 #17 P2-6 repro for BOTH Popular and Category:
            //    Page 1: [repeated], cursor=A, hasNextPage=true
            //    Page 2: [repeated], cursor=B, hasNextPage=true -> dedups to [], MUST keep hasMore=true!
            //    Page 3: [unique_p3], cursor=C, hasNextPage=false -> reducer reaches [repeated, unique_p3], hasMore=false!
            for (isCategory in listOf(false, true)) {
                val observedCursors = CopyOnWriteArrayList<String>()
                val client = OkHttpClient.Builder()
                    .addInterceptor(Interceptor { chain ->
                        val req = chain.request()
                        val vars = json.parseToJsonElement(readBody(req)).jsonObject["variables"]!!.jsonObject
                        val afterElem = vars["after"]
                        val afterCursor =
                            if (afterElem is JsonNull || afterElem == null) null else (afterElem as JsonPrimitive).content
                        observedCursors.add(afterCursor ?: "NULL")
                        when (afterCursor) {
                            null -> jsonResponse(req, pageJson(isCategory, edgeJson("repeated", "A"), hasNextPage = true))
                            "A" -> jsonResponse(req, pageJson(isCategory, edgeJson("repeated", "B"), hasNextPage = true))
                            "B" -> jsonResponse(req, pageJson(isCategory, edgeJson("unique_p3", "C"), hasNextPage = false))
                            else -> error("Unexpected cursor: $afterCursor")
                        }
                    })
                    .build()

                val extractor = TwitchExtractor(httpClient = client)
                suspend fun fetchPage(page: Int) =
                    if (isCategory) extractor.getCategoryRoomPage(category, page)
                    else extractor.getPopularRoomPage(page)

                // Step 1: Page 1 via actual PagedRoomFeedReducer
                val r1 = PagedRoomFeedReducer.startRefresh(PagedRoomFeedState())!!
                val p1Res = fetchPage(1)
                val p1Page = p1Res.getOrThrow()
                assertEquals(listOf("repeated"), p1Page.rooms.map { it.roomId })
                assertEquals(true, p1Page.hasMore)

                var feedState = PagedRoomFeedReducer.completeRefreshPage(r1.state, r1.token, p1Res)
                assertEquals(listOf("repeated"), feedState.rooms.map { it.roomId })
                assertEquals(1, feedState.currentPage)
                assertTrue(feedState.hasMore)
                assertTrue(feedState.canAutoLoadMore)
                assertEquals(0, feedState.consecutiveEmptyAppends)

                // Step 2: Page 2 dedups [repeated] to emptyList(), commits cursor B, and preserves hasMore = true!
                val a2 = PagedRoomFeedReducer.startAppend(feedState, page = feedState.nextAppendPage)!!
                assertEquals(2, a2.page)
                val p2Res = fetchPage(2)
                val p2Page = p2Res.getOrThrow()
                assertTrue("Page 2 must deduplicate repeated channel to emptyList()", p2Page.rooms.isEmpty())
                assertEquals("Page 2 with cursor B must report hasMore = true (isCategory=$isCategory)", true, p2Page.hasMore)
                if (!isCategory) {
                    assertTrue("supportsPopularPage(3) must be true after committing cursor B", extractor.supportsPopularPage(3))
                }

                feedState = PagedRoomFeedReducer.completeAppendPage(a2.state, a2.generation, a2.token, a2.page, p2Res)
                assertEquals(listOf("repeated"), feedState.rooms.map { it.roomId })
                assertEquals(2, feedState.currentPage)
                assertTrue("Reducer must preserve hasMore = true on dedup-empty intermediate page", feedState.hasMore)
                assertEquals(1, feedState.consecutiveEmptyAppends)
                assertTrue("UI must remain eligible to auto-advance to Page 3", feedState.canAutoLoadMore)
                assertFalse(feedState.needsManualLoadMore)

                // Step 3: Page 3 uses committed cursor B and delivers [unique_p3] with hasMore = false!
                val a3 = PagedRoomFeedReducer.startAppend(feedState, page = feedState.nextAppendPage)!!
                assertEquals(3, a3.page)
                val p3Res = fetchPage(3)
                val p3Page = p3Res.getOrThrow()
                assertEquals(listOf("unique_p3"), p3Page.rooms.map { it.roomId })
                assertEquals(false, p3Page.hasMore)
                if (!isCategory) {
                    assertFalse("supportsPopularPage(4) must be false after explicit end on Page 3", extractor.supportsPopularPage(4))
                }

                feedState = PagedRoomFeedReducer.completeAppendPage(a3.state, a3.generation, a3.token, a3.page, p3Res)
                assertEquals(listOf("repeated", "unique_p3"), feedState.rooms.map { it.roomId })
                assertEquals(3, feedState.currentPage)
                assertFalse("Reducer must stop pagination at explicit end on Page 3", feedState.hasMore)
                assertEquals(0, feedState.consecutiveEmptyAppends)
                assertFalse(feedState.canAutoLoadMore)
                assertEquals(listOf("NULL", "A", "B"), observedCursors.toList())

                // Step 4: ColdWalk directly to Page 2 on a fresh extractor also preserves hasMore = true and commits cursor B!
                observedCursors.clear()
                val coldExtractor = TwitchExtractor(httpClient = client)
                val coldP2 = if (isCategory) coldExtractor.getCategoryRoomPage(category, 2).getOrThrow()
                else coldExtractor.getPopularRoomPage(2).getOrThrow()
                assertTrue(coldP2.rooms.isEmpty())
                assertEquals(true, coldP2.hasMore)
                val coldP3 = if (isCategory) coldExtractor.getCategoryRoomPage(category, 3).getOrThrow()
                else coldExtractor.getPopularRoomPage(3).getOrThrow()
                assertEquals(listOf("unique_p3"), coldP3.rooms.map { it.roomId })
                assertEquals(false, coldP3.hasMore)
                assertEquals(listOf("NULL", "A", "B"), observedCursors.toList())
            }

            // 2) Negative controls (for BOTH Popular & Category):
            for (isCategory in listOf(false, true)) {
                // Control A: Page 2 returns [repeated] with hasNextPage=false -> rooms=[], hasMore=false -> reducer stops!
                run {
                    val client = OkHttpClient.Builder()
                        .addInterceptor(Interceptor { chain ->
                            val req = chain.request()
                            val vars = json.parseToJsonElement(readBody(req)).jsonObject["variables"]!!.jsonObject
                            val afterElem = vars["after"]
                            val afterCursor =
                                if (afterElem is JsonNull || afterElem == null) null else (afterElem as JsonPrimitive).content
                            when (afterCursor) {
                                null -> jsonResponse(req, pageJson(isCategory, edgeJson("repeated", "A"), hasNextPage = true))
                                "A" -> jsonResponse(req, pageJson(isCategory, edgeJson("repeated", "B"), hasNextPage = false))
                                else -> error("Unexpected cursor: $afterCursor")
                            }
                        })
                        .build()
                    val extractor = TwitchExtractor(httpClient = client)
                    val r1 = PagedRoomFeedReducer.startRefresh(PagedRoomFeedState())!!
                    val p1 = if (isCategory) extractor.getCategoryRoomPage(category, 1) else extractor.getPopularRoomPage(1)
                    var state = PagedRoomFeedReducer.completeRefreshPage(r1.state, r1.token, p1)
                    val a2 = PagedRoomFeedReducer.startAppend(state)!!
                    val p2 = if (isCategory) extractor.getCategoryRoomPage(category, 2) else extractor.getPopularRoomPage(2)
                    assertTrue(p2.getOrThrow().rooms.isEmpty())
                    assertEquals(false, p2.getOrThrow().hasMore)
                    state = PagedRoomFeedReducer.completeAppendPage(a2.state, a2.generation, a2.token, a2.page, p2)
                    assertFalse("Dedup-empty final page (hasNextPage=false) must set reducer hasMore=false", state.hasMore)
                    assertEquals(0, state.consecutiveEmptyAppends)
                }

                // Control B: Page 2 returns [unique_p2] with hasNextPage=false -> rooms=[unique_p2], hasMore=false!
                run {
                    val client = OkHttpClient.Builder()
                        .addInterceptor(Interceptor { chain ->
                            val req = chain.request()
                            val vars = json.parseToJsonElement(readBody(req)).jsonObject["variables"]!!.jsonObject
                            val afterElem = vars["after"]
                            val afterCursor =
                                if (afterElem is JsonNull || afterElem == null) null else (afterElem as JsonPrimitive).content
                            when (afterCursor) {
                                null -> jsonResponse(req, pageJson(isCategory, edgeJson("p1_room", "A"), hasNextPage = true))
                                "A" -> jsonResponse(req, pageJson(isCategory, edgeJson("unique_p2", "B"), hasNextPage = false))
                                else -> error("Unexpected cursor: $afterCursor")
                            }
                        })
                        .build()
                    val extractor = TwitchExtractor(httpClient = client)
                    val r1 = PagedRoomFeedReducer.startRefresh(PagedRoomFeedState())!!
                    val p1 = if (isCategory) extractor.getCategoryRoomPage(category, 1) else extractor.getPopularRoomPage(1)
                    var state = PagedRoomFeedReducer.completeRefreshPage(r1.state, r1.token, p1)
                    val a2 = PagedRoomFeedReducer.startAppend(state)!!
                    val p2 = if (isCategory) extractor.getCategoryRoomPage(category, 2) else extractor.getPopularRoomPage(2)
                    assertEquals(listOf("unique_p2"), p2.getOrThrow().rooms.map { it.roomId })
                    assertEquals(false, p2.getOrThrow().hasMore)
                    state = PagedRoomFeedReducer.completeAppendPage(a2.state, a2.generation, a2.token, a2.page, p2)
                    assertEquals(listOf("p1_room", "unique_p2"), state.rooms.map { it.roomId })
                    assertFalse("Non-empty final page (hasNextPage=false) must set reducer hasMore=false", state.hasMore)
                }

                // Control C: Cold Page 2 returns edges=[] with hasNextPage=true and NO cursor ->
                //            retryable IOException (NOT terminal hasMore=false, and pauses auto-load with appendError)!
                run {
                    val client = OkHttpClient.Builder()
                        .addInterceptor(Interceptor { chain ->
                            val req = chain.request()
                            val vars = json.parseToJsonElement(readBody(req)).jsonObject["variables"]!!.jsonObject
                            val afterElem = vars["after"]
                            val afterCursor =
                                if (afterElem is JsonNull || afterElem == null) null else (afterElem as JsonPrimitive).content
                            when (afterCursor) {
                                null -> jsonResponse(req, pageJson(isCategory, edgeJson("p1_room", "A"), hasNextPage = true))
                                "A" -> jsonResponse(req, pageJson(isCategory, edgesBody = "", hasNextPage = true))
                                else -> error("Unexpected cursor: $afterCursor")
                            }
                        })
                        .build()
                    val extractor = TwitchExtractor(httpClient = client)
                    val r1 = PagedRoomFeedReducer.startRefresh(PagedRoomFeedState())!!
                    val p1 = if (isCategory) extractor.getCategoryRoomPage(category, 1) else extractor.getPopularRoomPage(1)
                    var state = PagedRoomFeedReducer.completeRefreshPage(r1.state, r1.token, p1)
                    val a2 = PagedRoomFeedReducer.startAppend(state)!!
                    val p2 = if (isCategory) extractor.getCategoryRoomPage(category, 2) else extractor.getPopularRoomPage(2)
                    assertTrue(
                        "Cold empty edges=[] with hasNextPage=true and NO cached cursor must fail retryably with IOException",
                        p2.exceptionOrNull() is IOException
                    )
                    if (!isCategory) {
                        assertTrue("supportsPopularPage(3) must stay true after retryable Page 2 failure", extractor.supportsPopularPage(3))
                    }
                    state = PagedRoomFeedReducer.completeAppendPage(a2.state, a2.generation, a2.token, a2.page, p2)
                    assertEquals(1, state.currentPage)
                    assertTrue("Reducer must keep hasMore=true so user can retry Page 2", state.hasMore)
                    assertNotNull("Reducer must surface appendError for retry UI", state.appendError)
                    assertFalse("Auto-load must pause while appendError is shown (no infinite loop)", state.canAutoLoadMore)
                }

                // Control D: Page 2 returns [unique_p2] with errored pageInfo -> rooms=[unique_p2], hasMore=null -> fallback true!
                run {
                    val pageInfoErrPath = if (isCategory) """["game","streams","pageInfo"]""" else """["streams","pageInfo"]"""
                    val client = OkHttpClient.Builder()
                        .addInterceptor(Interceptor { chain ->
                            val req = chain.request()
                            val vars = json.parseToJsonElement(readBody(req)).jsonObject["variables"]!!.jsonObject
                            val afterElem = vars["after"]
                            val afterCursor =
                                if (afterElem is JsonNull || afterElem == null) null else (afterElem as JsonPrimitive).content
                            when (afterCursor) {
                                null -> jsonResponse(req, pageJson(isCategory, edgeJson("p1_room", "A"), hasNextPage = true))
                                "A" -> jsonResponse(
                                    req,
                                    pageJson(
                                        isCategory = isCategory,
                                        edgesBody = edgeJson("unique_p2", "B"),
                                        hasNextPage = false,
                                        errorsJson = """[{"message":"pageInfo unavailable","path":$pageInfoErrPath}]"""
                                    )
                                )
                                else -> error("Unexpected cursor: $afterCursor")
                            }
                        })
                        .build()
                    val extractor = TwitchExtractor(httpClient = client)
                    val r1 = PagedRoomFeedReducer.startRefresh(PagedRoomFeedState())!!
                    val p1 = if (isCategory) extractor.getCategoryRoomPage(category, 1) else extractor.getPopularRoomPage(1)
                    var state = PagedRoomFeedReducer.completeRefreshPage(r1.state, r1.token, p1)
                    val a2 = PagedRoomFeedReducer.startAppend(state)!!
                    val p2 = if (isCategory) extractor.getCategoryRoomPage(category, 2) else extractor.getPopularRoomPage(2)
                    assertEquals(listOf("unique_p2"), p2.getOrThrow().rooms.map { it.roomId })
                    assertNull("Errored pageInfo on non-empty target page must report hasMore=null", p2.getOrThrow().hasMore)
                    state = PagedRoomFeedReducer.completeAppendPage(a2.state, a2.generation, a2.token, a2.page, p2)
                    assertTrue("hasMore=null with non-empty rooms must fall back to hasMore=true", state.hasMore)
                }
            }
        }

    @Test
    fun authoritativeCommittedCacheDrivesHasMore_neverEmitsStaleFalseOrIgnoresPreservedCursor_forPopularAndCategory() =
        runBlocking {
            val category = LiveCategory(
                platform = Platform.TWITCH,
                id = "valorant",
                parentId = "twitch_top",
                name = "VALORANT"
            )

            fun edgeJson(login: String, cursor: String): String = """
                {
                  "cursor": "$cursor",
                  "node": {
                    "id": "id_$login",
                    "title": "Stream $login",
                    "type": "live",
                    "viewersCount": 4200,
                    "previewImageURL": "https://static-cdn.jtvnw.net/$login.jpg",
                    "broadcaster": { "id": "b_$login", "login": "$login", "displayName": "$login", "profileImageURL": "" },
                    "game": { "id": "516575", "slug": "valorant", "name": "VALORANT", "displayName": "VALORANT" }
                  }
                }
            """.trimIndent()

            fun pageJson(
                isCategory: Boolean,
                edgesBody: String,
                hasNextPage: Boolean
            ): String {
                val streamsObj = """{"pageInfo":{"hasNextPage":$hasNextPage},"edges":[$edgesBody]}"""
                return if (isCategory) {
                    """{"data":{"game":{"id":"516575","slug":"valorant","displayName":"VALORANT","streams":$streamsObj}}}"""
                } else {
                    """{"data":{"streams":$streamsObj}}"""
                }
            }

            // 1) Round 18 #17 P2-5 Repro 1 (Popular AND Category):
            //    Two concurrent Page 2 requests both use entry cursor A.
            //    Newer Page 2 finishes first and commits cursor B (`supportsPopularPage(3) == true`).
            //    Older Page 2 finishes second with non-empty [r2_old] and `hasNextPage=false`
            //    (supersededByNewerRequest=true, committedGeneration=null).
            //    -> Older call MUST return hasMore=true (derived from authoritative committed cursor B),
            //       UI reducer MUST stay hasMore=true, and Page 3 MUST succeed via cursor B!
            for (isCategory in listOf(false, true)) {
                val page2Calls = AtomicInteger(0)
                val olderP2Entered = CountDownLatch(1)
                val releaseOlderP2 = CountDownLatch(1)

                val client = OkHttpClient.Builder()
                    .addInterceptor(Interceptor { chain ->
                        val req = chain.request()
                        val vars = json.parseToJsonElement(readBody(req)).jsonObject["variables"]!!.jsonObject
                        val afterElem = vars["after"]
                        val afterCursor =
                            if (afterElem is JsonNull || afterElem == null) null else (afterElem as JsonPrimitive).content
                        when (afterCursor) {
                            null -> jsonResponse(req, pageJson(isCategory, edgeJson("p1_room", "A"), hasNextPage = true))
                            "A" -> {
                                val callNo = page2Calls.incrementAndGet()
                                if (callNo == 1) {
                                    olderP2Entered.countDown()
                                    assertTrue(releaseOlderP2.await(5, TimeUnit.SECONDS))
                                    jsonResponse(req, pageJson(isCategory, edgeJson("r2_old", "OLD_END"), hasNextPage = false))
                                } else {
                                    jsonResponse(req, pageJson(isCategory, edgeJson("r2_new", "B"), hasNextPage = true))
                                }
                            }
                            "B" -> jsonResponse(req, pageJson(isCategory, edgeJson("p3_room", "C"), hasNextPage = false))
                            else -> error("Unexpected cursor in Repro 1: $afterCursor")
                        }
                    })
                    .build()

                val extractor = TwitchExtractor(httpClient = client)
                suspend fun fetchPage(page: Int) =
                    if (isCategory) extractor.getCategoryRoomPage(category, page)
                    else extractor.getPopularRoomPage(page)

                val r1 = PagedRoomFeedReducer.startRefresh(PagedRoomFeedState())!!
                val p1Res = fetchPage(1)
                var feedState = PagedRoomFeedReducer.completeRefreshPage(r1.state, r1.token, p1Res)
                assertEquals(listOf("p1_room"), feedState.rooms.map { it.roomId })

                val a2 = PagedRoomFeedReducer.startAppend(feedState, page = feedState.nextAppendPage)!!
                val olderP2Job = async(Dispatchers.IO) { fetchPage(2) }
                assertTrue(olderP2Entered.await(5, TimeUnit.SECONDS))

                // Newer Page 2 runs and commits verified cursor B
                val newerP2 = fetchPage(2).getOrThrow()
                assertEquals(listOf("r2_new"), newerP2.rooms.map { it.roomId })
                assertEquals(true, newerP2.hasMore)
                if (!isCategory) {
                    assertTrue(extractor.supportsPopularPage(3))
                }

                // Release older Page 2 returning non-empty [r2_old] with uncommitted hasNextPage=false
                releaseOlderP2.countDown()
                val olderP2Res = withTimeout(5_000L) { olderP2Job.await() }
                val olderP2 = olderP2Res.getOrThrow()
                assertEquals(listOf("r2_old"), olderP2.rooms.map { it.roomId })
                assertEquals(
                    "Superseded older Page 2 must reflect authoritative committed cursor B (hasMore=true, isCategory=$isCategory)",
                    true,
                    olderP2.hasMore
                )
                if (!isCategory) {
                    assertTrue(extractor.supportsPopularPage(3))
                }

                feedState = PagedRoomFeedReducer.completeAppendPage(a2.state, a2.generation, a2.token, a2.page, olderP2Res)
                assertTrue("Reducer must stay hasMore=true after superseded Page 2", feedState.hasMore)

                val a3 = PagedRoomFeedReducer.startAppend(feedState, page = feedState.nextAppendPage)!!
                val p3Res = fetchPage(3)
                assertEquals(listOf("p3_room"), p3Res.getOrThrow().rooms.map { it.roomId })
                assertEquals(false, p3Res.getOrThrow().hasMore)
                feedState = PagedRoomFeedReducer.completeAppendPage(a3.state, a3.generation, a3.token, a3.page, p3Res)
                assertEquals(listOf("p1_room", "r2_old", "p3_room"), feedState.rooms.map { it.roomId })
                assertFalse(feedState.hasMore)
            }

            // 1b) Reverse of Repro 1: newer Page 2 commits explicit END, older Page 2 finishes second with
            //     non-empty [r2_old] and stale hasNextPage=true -> must emit authoritative hasMore=false!
            for (isCategory in listOf(false, true)) {
                val page2Calls = AtomicInteger(0)
                val olderP2Entered = CountDownLatch(1)
                val releaseOlderP2 = CountDownLatch(1)

                val client = OkHttpClient.Builder()
                    .addInterceptor(Interceptor { chain ->
                        val req = chain.request()
                        val vars = json.parseToJsonElement(readBody(req)).jsonObject["variables"]!!.jsonObject
                        val afterElem = vars["after"]
                        val afterCursor =
                            if (afterElem is JsonNull || afterElem == null) null else (afterElem as JsonPrimitive).content
                        when (afterCursor) {
                            null -> jsonResponse(req, pageJson(isCategory, edgeJson("p1_room", "A"), hasNextPage = true))
                            "A" -> {
                                val callNo = page2Calls.incrementAndGet()
                                if (callNo == 1) {
                                    olderP2Entered.countDown()
                                    assertTrue(releaseOlderP2.await(5, TimeUnit.SECONDS))
                                    jsonResponse(req, pageJson(isCategory, edgeJson("r2_old", "B_STALE"), hasNextPage = true))
                                } else {
                                    jsonResponse(req, pageJson(isCategory, edgeJson("r2_new", "END_CUR"), hasNextPage = false))
                                }
                            }
                            else -> error("Unexpected cursor in reverse Repro 1: $afterCursor")
                        }
                    })
                    .build()

                val extractor = TwitchExtractor(httpClient = client)
                suspend fun fetchPage(page: Int) =
                    if (isCategory) extractor.getCategoryRoomPage(category, page)
                    else extractor.getPopularRoomPage(page)

                val p1 = fetchPage(1).getOrThrow()
                assertEquals(true, p1.hasMore)
                val olderP2Job = async(Dispatchers.IO) { fetchPage(2) }
                assertTrue(olderP2Entered.await(5, TimeUnit.SECONDS))

                val newerP2 = fetchPage(2).getOrThrow()
                assertEquals(false, newerP2.hasMore)
                if (!isCategory) {
                    assertFalse(extractor.supportsPopularPage(3))
                }

                releaseOlderP2.countDown()
                val olderP2 = withTimeout(5_000L) { olderP2Job.await().getOrThrow() }
                assertEquals(listOf("r2_old"), olderP2.rooms.map { it.roomId })
                assertEquals(
                    "Superseded older Page 2 with stale hasNextPage=true must respect authoritative END_SENTINEL (hasMore=false)",
                    false,
                    olderP2.hasMore
                )
            }

            // 2) Round 18 #17 P2-5 Repro 2 (Popular AND Category):
            //    Page 2 already committed verified cursor B; re-fetching Page 2 transiently returns
            //    edges=[] + hasNextPage=true (nextCursor=null, cache preserves cursor B).
            //    -> Re-fetched Page 2 MUST return RoomPageResult(rooms=[], hasMore=true) (NOT false!),
            //       reducer MUST stay hasMore=true, and Page 3 MUST succeed via preserved cursor B!
            for (isCategory in listOf(false, true)) {
                val page2Calls = AtomicInteger(0)
                val observedCursors = CopyOnWriteArrayList<String>()

                val client = OkHttpClient.Builder()
                    .addInterceptor(Interceptor { chain ->
                        val req = chain.request()
                        val vars = json.parseToJsonElement(readBody(req)).jsonObject["variables"]!!.jsonObject
                        val afterElem = vars["after"]
                        val afterCursor =
                            if (afterElem is JsonNull || afterElem == null) null else (afterElem as JsonPrimitive).content
                        observedCursors.add(afterCursor ?: "NULL")
                        when (afterCursor) {
                            null -> jsonResponse(req, pageJson(isCategory, edgeJson("p1_room", "A"), hasNextPage = true))
                            "A" -> {
                                val callNo = page2Calls.incrementAndGet()
                                if (callNo == 1) {
                                    jsonResponse(req, pageJson(isCategory, edgeJson("p2_room", "B"), hasNextPage = true))
                                } else {
                                    jsonResponse(req, pageJson(isCategory, edgesBody = "", hasNextPage = true))
                                }
                            }
                            "B" -> jsonResponse(req, pageJson(isCategory, edgeJson("p3_room", "C"), hasNextPage = false))
                            else -> error("Unexpected cursor in Repro 2: $afterCursor")
                        }
                    })
                    .build()

                val extractor = TwitchExtractor(httpClient = client)
                suspend fun fetchPage(page: Int) =
                    if (isCategory) extractor.getCategoryRoomPage(category, page)
                    else extractor.getPopularRoomPage(page)

                // Warm cache with Page 1 (cursor A) and Page 2 (cursor B)
                val r1 = PagedRoomFeedReducer.startRefresh(PagedRoomFeedState())!!
                val p1Res = fetchPage(1)
                var feedState = PagedRoomFeedReducer.completeRefreshPage(r1.state, r1.token, p1Res)
                val firstP2 = fetchPage(2).getOrThrow()
                assertEquals(listOf("p2_room"), firstP2.rooms.map { it.roomId })
                assertEquals(true, firstP2.hasMore)
                if (!isCategory) {
                    assertTrue(extractor.supportsPopularPage(3))
                }

                // Re-fetch Page 2 -> transiently returns edges=[] + hasNextPage=true -> cache preserves B
                val a2 = PagedRoomFeedReducer.startAppend(feedState, page = feedState.nextAppendPage)!!
                val transientP2Res = fetchPage(2)
                val transientP2 = transientP2Res.getOrThrow()
                assertTrue(transientP2.rooms.isEmpty())
                assertEquals(
                    "Re-fetched Page 2 with preserved cursor B must return hasMore=true even on transient edges=[] (isCategory=$isCategory)",
                    true,
                    transientP2.hasMore
                )
                if (!isCategory) {
                    assertTrue(extractor.supportsPopularPage(3))
                }

                feedState = PagedRoomFeedReducer.completeAppendPage(a2.state, a2.generation, a2.token, a2.page, transientP2Res)
                assertTrue("Reducer must stay hasMore=true when preserved cursor B exists", feedState.hasMore)

                val a3 = PagedRoomFeedReducer.startAppend(feedState, page = feedState.nextAppendPage)!!
                val p3Res = fetchPage(3)
                assertEquals(listOf("p3_room"), p3Res.getOrThrow().rooms.map { it.roomId })
                assertEquals(false, p3Res.getOrThrow().hasMore)
                feedState = PagedRoomFeedReducer.completeAppendPage(a3.state, a3.generation, a3.token, a3.page, p3Res)
                assertEquals(listOf("p1_room", "p3_room"), feedState.rooms.map { it.roomId })
                assertFalse(feedState.hasMore)
                assertEquals(listOf("NULL", "A", "A", "B"), observedCursors.toList())
            }

            // 3) Round 18 #17 P2-5 Control 1 (Popular AND Category):
            //    Superseded non-empty Page 2 with hasNextPage=false when newer Page 1 advanced generation
            //    (with same cursor A, and NO Page 2 committed yet in the new generation) ->
            //    MUST return hasMore=null (NEVER stale false!), so UI keeps hasMore=true!
            for (isCategory in listOf(false, true)) {
                val p1Calls = AtomicInteger(0)
                val p2Entered = CountDownLatch(1)
                val releaseP2 = CountDownLatch(1)

                val client = OkHttpClient.Builder()
                    .addInterceptor(Interceptor { chain ->
                        val req = chain.request()
                        val vars = json.parseToJsonElement(readBody(req)).jsonObject["variables"]!!.jsonObject
                        val afterElem = vars["after"]
                        val afterCursor =
                            if (afterElem is JsonNull || afterElem == null) null else (afterElem as JsonPrimitive).content
                        when (afterCursor) {
                            null -> {
                                val g = p1Calls.incrementAndGet()
                                jsonResponse(req, pageJson(isCategory, edgeJson("p1_gen$g", "A"), hasNextPage = true))
                            }
                            "A" -> {
                                p2Entered.countDown()
                                assertTrue(releaseP2.await(5, TimeUnit.SECONDS))
                                jsonResponse(req, pageJson(isCategory, edgeJson("r2_stale_end", "END_OLD"), hasNextPage = false))
                            }
                            else -> error("Unexpected cursor in generation-advance control: $afterCursor")
                        }
                    })
                    .build()

                val extractor = TwitchExtractor(httpClient = client)
                suspend fun fetchPage(page: Int) =
                    if (isCategory) extractor.getCategoryRoomPage(category, page)
                    else extractor.getPopularRoomPage(page)

                val r1 = PagedRoomFeedReducer.startRefresh(PagedRoomFeedState())!!
                val p1g1 = fetchPage(1)
                var feedState = PagedRoomFeedReducer.completeRefreshPage(r1.state, r1.token, p1g1)

                val a2 = PagedRoomFeedReducer.startAppend(feedState, page = feedState.nextAppendPage)!!
                val p2Job = async(Dispatchers.IO) { fetchPage(2) }
                assertTrue(p2Entered.await(5, TimeUnit.SECONDS))

                // Newer Page 1 advances generation (gen 1 -> gen 2) with cursor A, no Page 2 committed yet in gen 2
                val p1g2 = fetchPage(1).getOrThrow()
                assertEquals(listOf("p1_gen2"), p1g2.rooms.map { it.roomId })
                assertEquals(true, p1g2.hasMore)

                // Older Page 2 finishes with non-empty [r2_stale_end] and uncommitted hasNextPage=false
                releaseP2.countDown()
                val staleP2Res = withTimeout(5_000L) { p2Job.await() }
                val staleP2 = staleP2Res.getOrThrow()
                assertEquals(listOf("r2_stale_end"), staleP2.rooms.map { it.roomId })
                assertNull(
                    "Superseded non-empty Page 2 with unknown new-gen continuation must return hasMore=null, never stale false (isCategory=$isCategory)",
                    staleP2.hasMore
                )
                feedState = PagedRoomFeedReducer.completeAppendPage(a2.state, a2.generation, a2.token, a2.page, staleP2Res)
                assertTrue("Reducer must keep hasMore=true when superseded non-empty Page 2 returns hasMore=null", feedState.hasMore)
            }

            // 4) Round 18 #17 P2-5 + Round 19 #17 P2-8 Controls (Popular AND Category):
            //    (a) Genuine non-superseded Page 2 with hasNextPage=false -> commits END_SENTINEL and returns hasMore=false!
            //    (b) Cold cursorless edges=[] + hasNextPage=true with NO cached cursor B -> returns retryable IOException
            //        without poisoning cache!
            for (isCategory in listOf(false, true)) {
                run {
                    val client = OkHttpClient.Builder()
                        .addInterceptor(Interceptor { chain ->
                            val req = chain.request()
                            val vars = json.parseToJsonElement(readBody(req)).jsonObject["variables"]!!.jsonObject
                            val afterElem = vars["after"]
                            val afterCursor =
                                if (afterElem is JsonNull || afterElem == null) null else (afterElem as JsonPrimitive).content
                            when (afterCursor) {
                                null -> jsonResponse(req, pageJson(isCategory, edgeJson("p1_ctrl", "A"), hasNextPage = true))
                                "A" -> jsonResponse(req, pageJson(isCategory, edgeJson("p2_end", "B"), hasNextPage = false))
                                else -> error("Unexpected cursor: $afterCursor")
                            }
                        })
                        .build()
                    val extractor = TwitchExtractor(httpClient = client)
                    val p1 = if (isCategory) extractor.getCategoryRoomPage(category, 1).getOrThrow() else extractor.getPopularRoomPage(1).getOrThrow()
                    assertEquals(true, p1.hasMore)
                    val p2 = if (isCategory) extractor.getCategoryRoomPage(category, 2).getOrThrow() else extractor.getPopularRoomPage(2).getOrThrow()
                    assertEquals(listOf("p2_end"), p2.rooms.map { it.roomId })
                    assertEquals(false, p2.hasMore)
                    if (!isCategory) {
                        assertFalse(extractor.supportsPopularPage(3))
                    }
                }

                run {
                    val client = OkHttpClient.Builder()
                        .addInterceptor(Interceptor { chain ->
                            val req = chain.request()
                            val vars = json.parseToJsonElement(readBody(req)).jsonObject["variables"]!!.jsonObject
                            val afterElem = vars["after"]
                            val afterCursor =
                                if (afterElem is JsonNull || afterElem == null) null else (afterElem as JsonPrimitive).content
                            when (afterCursor) {
                                null -> jsonResponse(req, pageJson(isCategory, edgeJson("p1_cold", "A"), hasNextPage = true))
                                "A" -> jsonResponse(req, pageJson(isCategory, edgesBody = "", hasNextPage = true))
                                else -> error("Unexpected cursor: $afterCursor")
                            }
                        })
                        .build()
                    val extractor = TwitchExtractor(httpClient = client)
                    val p1 = if (isCategory) extractor.getCategoryRoomPage(category, 1).getOrThrow() else extractor.getPopularRoomPage(1).getOrThrow()
                    assertEquals(true, p1.hasMore)
                    val p2Res = if (isCategory) extractor.getCategoryRoomPage(category, 2) else extractor.getPopularRoomPage(2)
                    assertTrue(
                        "Cold cursorless edges=[] + hasNextPage=true with NO cached cursor B must fail retryably with IOException",
                        p2Res.exceptionOrNull() is IOException
                    )
                    if (!isCategory) {
                        assertTrue("supportsPopularPage(2) must stay true", extractor.supportsPopularPage(2))
                        assertTrue("supportsPopularPage(3) must stay true", extractor.supportsPopularPage(3))
                    }
                }

                // 5) Superseded Page 1 returning non-empty [r1_old] with hasNextPage=false after newer Page 1
                //    already committed cursor A2 in new generation -> MUST return authoritative hasMore=true!
                run {
                    val p1Calls = AtomicInteger(0)
                    val olderP1Entered = CountDownLatch(1)
                    val releaseOlderP1 = CountDownLatch(1)
                    val client = OkHttpClient.Builder()
                        .addInterceptor(Interceptor { chain ->
                            val req = chain.request()
                            val vars = json.parseToJsonElement(readBody(req)).jsonObject["variables"]!!.jsonObject
                            val afterElem = vars["after"]
                            val afterCursor =
                                if (afterElem is JsonNull || afterElem == null) null else (afterElem as JsonPrimitive).content
                            when (afterCursor) {
                                null -> {
                                    val callNo = p1Calls.incrementAndGet()
                                    if (callNo == 1) {
                                        olderP1Entered.countDown()
                                        assertTrue(releaseOlderP1.await(5, TimeUnit.SECONDS))
                                        jsonResponse(req, pageJson(isCategory, edgeJson("r1_old", "OLD_P1"), hasNextPage = false))
                                    } else {
                                        jsonResponse(req, pageJson(isCategory, edgeJson("r1_new", "A2"), hasNextPage = true))
                                    }
                                }
                                "A2" -> jsonResponse(req, pageJson(isCategory, edgeJson("r2_from_a2", "B2"), hasNextPage = false))
                                else -> error("Unexpected cursor in Page 1 race: $afterCursor")
                            }
                        })
                        .build()
                    val extractor = TwitchExtractor(httpClient = client)
                    suspend fun fetchPage(page: Int) =
                        if (isCategory) extractor.getCategoryRoomPage(category, page)
                        else extractor.getPopularRoomPage(page)

                    val olderP1Job = async(Dispatchers.IO) { fetchPage(1) }
                    assertTrue(olderP1Entered.await(5, TimeUnit.SECONDS))

                    val newerP1 = fetchPage(1).getOrThrow()
                    assertEquals(listOf("r1_new"), newerP1.rooms.map { it.roomId })
                    assertEquals(true, newerP1.hasMore)

                    releaseOlderP1.countDown()
                    val olderP1 = withTimeout(5_000L) { olderP1Job.await().getOrThrow() }
                    assertEquals(listOf("r1_old"), olderP1.rooms.map { it.roomId })
                    assertEquals(
                        "Superseded Page 1 with stale hasNextPage=false must adopt authoritative new-gen cursor A2 (hasMore=true)",
                        true,
                        olderP1.hasMore
                    )

                    val p2 = fetchPage(2).getOrThrow()
                    assertEquals(listOf("r2_from_a2"), p2.rooms.map { it.roomId })
                    assertEquals(false, p2.hasMore)
                }
            }
        }

    @Test
    fun contradictoryCursorlessEmptyPage_returnsRetryableErrorUnlessAuthoritativeCacheExists_forPopularAndCategory() =
        runBlocking {
            val category = LiveCategory(
                platform = Platform.TWITCH,
                id = "valorant",
                parentId = "twitch_top",
                name = "VALORANT"
            )

            fun edgeJson(login: String, cursor: String): String = """
                {
                  "cursor": "$cursor",
                  "node": {
                    "id": "id_$login",
                    "title": "Stream $login",
                    "type": "live",
                    "viewersCount": 4200,
                    "previewImageURL": "https://static-cdn.jtvnw.net/$login.jpg",
                    "broadcaster": { "id": "b_$login", "login": "$login", "displayName": "$login", "profileImageURL": "" },
                    "game": { "id": "516575", "slug": "valorant", "name": "VALORANT", "displayName": "VALORANT" }
                  }
                }
            """.trimIndent()

            fun pageJson(
                isCategory: Boolean,
                edgesBody: String,
                hasNextPage: Boolean?
            ): String {
                val pageInfoPart = if (hasNextPage != null) """"pageInfo":{"hasNextPage":$hasNextPage},""" else ""
                val streamsObj = """{${pageInfoPart}"edges":[$edgesBody]}"""
                return if (isCategory) {
                    """{"data":{"game":{"id":"516575","slug":"valorant","displayName":"VALORANT","streams":$streamsObj}}}"""
                } else {
                    """{"data":{"streams":$streamsObj}}"""
                }
            }

            // 1) Exact Codex Round 19 #17 P2-8 End-to-End Repro (Popular AND Category + actual PagedRoomFeedReducer):
            //    Page 1 -> [p1_room], cursor=A, hasNextPage=true -> completeRefreshPage (currentPage=1, hasMore=true).
            //    First Page 2 -> edges=[], hasNextPage=true (NO cached cursor B!) -> Result.failure(IOException),
            //    cache NOT poisoned (cursor A intact, supportsPopularPage(2/3) == true) -> completeAppendPage preserves
            //    currentPage=1, hasMore=true, isLoadingMore=false, appendError != null.
            //    Retry Page 2 -> [p2_room], cursor=B, hasNextPage=true -> completeAppendPage advances to currentPage=2,
            //    hasMore=true, appendError=null, rooms=[p1_room, p2_room].
            //    Page 3 -> uses cursor B -> [p3_room], hasNextPage=false -> completeAppendPage sets currentPage=3,
            //    hasMore=false, rooms=[p1_room, p2_room, p3_room].
            for (isCategory in listOf(false, true)) {
                val p2Calls = AtomicInteger(0)
                val observedCursors = CopyOnWriteArrayList<String>()
                val client = OkHttpClient.Builder()
                    .addInterceptor(Interceptor { chain ->
                        val req = chain.request()
                        val vars = json.parseToJsonElement(readBody(req)).jsonObject["variables"]!!.jsonObject
                        val afterElem = vars["after"]
                        val afterCursor =
                            if (afterElem is JsonNull || afterElem == null) null else (afterElem as JsonPrimitive).content
                        observedCursors.add(afterCursor ?: "NULL")
                        when (afterCursor) {
                            null -> jsonResponse(req, pageJson(isCategory, edgeJson("p1_room", "A"), hasNextPage = true))
                            "A" -> {
                                val callNo = p2Calls.incrementAndGet()
                                if (callNo <= 2) {
                                    // First two calls (get*RoomPage(2) and get*Rooms(2)) return contradictory empty page
                                    jsonResponse(req, pageJson(isCategory, edgesBody = "", hasNextPage = true))
                                } else {
                                    jsonResponse(req, pageJson(isCategory, edgeJson("p2_room", "B"), hasNextPage = true))
                                }
                            }
                            "B" -> jsonResponse(req, pageJson(isCategory, edgeJson("p3_room", "C"), hasNextPage = false))
                            else -> error("Unexpected cursor in P2-8 e2e repro (isCategory=$isCategory): $afterCursor")
                        }
                    })
                    .build()

                val extractor = TwitchExtractor(httpClient = client)
                suspend fun fetchPage(page: Int) =
                    if (isCategory) extractor.getCategoryRoomPage(category, page)
                    else extractor.getPopularRoomPage(page)

                suspend fun fetchRooms(page: Int) =
                    if (isCategory) extractor.getCategoryRooms(category, page)
                    else extractor.getPopularRooms(page)

                // Step 1: Page 1 refresh
                val r1 = PagedRoomFeedReducer.startRefresh(PagedRoomFeedState())!!
                val p1Res = fetchPage(1)
                assertEquals(listOf("p1_room"), p1Res.getOrThrow().rooms.map { it.roomId })
                assertEquals(true, p1Res.getOrThrow().hasMore)
                var feedState = PagedRoomFeedReducer.completeRefreshPage(r1.state, r1.token, p1Res)
                assertEquals(1, feedState.currentPage)
                assertTrue(feedState.hasMore)
                assertEquals(listOf("p1_room"), feedState.rooms.map { it.roomId })

                // Step 2: First Page 2 transiently returns edges=[] + hasNextPage=true (no cached cursor B)
                val a2Fail = PagedRoomFeedReducer.startAppend(feedState, page = feedState.nextAppendPage)!!
                assertEquals(2, a2Fail.page)
                val p2FailRes = fetchPage(2)
                assertTrue(
                    "Cold Page 2 edges=[] + hasNextPage=true must return retryable IOException (isCategory=$isCategory)",
                    p2FailRes.exceptionOrNull() is IOException
                )
                // Legacy get*Rooms(2) must also surface the retryable IOException
                val p2LegacyFailRes = fetchRooms(2)
                assertTrue(
                    "Legacy get*Rooms(2) must also return retryable IOException (isCategory=$isCategory)",
                    p2LegacyFailRes.exceptionOrNull() is IOException
                )
                if (!isCategory) {
                    assertTrue("supportsPopularPage(2) must remain true", extractor.supportsPopularPage(2))
                    assertTrue("supportsPopularPage(3) must remain true", extractor.supportsPopularPage(3))
                }

                feedState = PagedRoomFeedReducer.completeAppendPage(
                    a2Fail.state,
                    a2Fail.generation,
                    a2Fail.token,
                    a2Fail.page,
                    p2FailRes
                )
                assertEquals("Failed append must preserve currentPage=1", 1, feedState.currentPage)
                assertTrue("Failed append must preserve hasMore=true for retry", feedState.hasMore)
                assertFalse(feedState.isLoadingMore)
                assertNotNull("Failed append must set appendError so UI renders retry entry", feedState.appendError)
                assertFalse("Auto-load pauses while appendError is displayed", feedState.canAutoLoadMore)
                assertEquals(listOf("p1_room"), feedState.rooms.map { it.roomId })

                // Step 3: Retry Page 2 succeeds cleanly via preserved cursor A, commits cursor B
                val a2Retry = PagedRoomFeedReducer.startAppend(feedState, page = feedState.nextAppendPage)!!
                assertEquals(2, a2Retry.page)
                val p2OkRes = fetchPage(2)
                assertEquals(listOf("p2_room"), p2OkRes.getOrThrow().rooms.map { it.roomId })
                assertEquals(true, p2OkRes.getOrThrow().hasMore)
                if (!isCategory) {
                    assertTrue(extractor.supportsPopularPage(3))
                }
                feedState = PagedRoomFeedReducer.completeAppendPage(
                    a2Retry.state,
                    a2Retry.generation,
                    a2Retry.token,
                    a2Retry.page,
                    p2OkRes
                )
                assertEquals(2, feedState.currentPage)
                assertTrue(feedState.hasMore)
                assertNull(feedState.appendError)
                assertEquals(listOf("p1_room", "p2_room"), feedState.rooms.map { it.roomId })

                // Step 4: Page 3 loads via committed cursor B and reaches explicit end
                val a3 = PagedRoomFeedReducer.startAppend(feedState, page = feedState.nextAppendPage)!!
                assertEquals(3, a3.page)
                val p3Res = fetchPage(3)
                assertEquals(listOf("p3_room"), p3Res.getOrThrow().rooms.map { it.roomId })
                assertEquals(false, p3Res.getOrThrow().hasMore)
                feedState = PagedRoomFeedReducer.completeAppendPage(
                    a3.state,
                    a3.generation,
                    a3.token,
                    a3.page,
                    p3Res
                )
                assertEquals(3, feedState.currentPage)
                assertFalse(feedState.hasMore)
                assertEquals(listOf("p1_room", "p2_room", "p3_room"), feedState.rooms.map { it.roomId })
                assertEquals(listOf("NULL", "A", "A", "A", "B"), observedCursors.toList())
            }

            // 2) ColdWalk finalResult (direct cold Page 2 on fresh extractor) returning edges=[] + hasNextPage=true
            //    returns retryable IOException, keeps Page 1 cursor A intact, and retry hits A directly!
            for (isCategory in listOf(false, true)) {
                val p2Calls = AtomicInteger(0)
                val observedCursors = CopyOnWriteArrayList<String>()
                val client = OkHttpClient.Builder()
                    .addInterceptor(Interceptor { chain ->
                        val req = chain.request()
                        val vars = json.parseToJsonElement(readBody(req)).jsonObject["variables"]!!.jsonObject
                        val afterElem = vars["after"]
                        val afterCursor =
                            if (afterElem is JsonNull || afterElem == null) null else (afterElem as JsonPrimitive).content
                        observedCursors.add(afterCursor ?: "NULL")
                        when (afterCursor) {
                            null -> jsonResponse(req, pageJson(isCategory, edgeJson("cw_p1", "A"), hasNextPage = true))
                            "A" -> {
                                if (p2Calls.incrementAndGet() == 1) {
                                    jsonResponse(req, pageJson(isCategory, edgesBody = "", hasNextPage = true))
                                } else {
                                    jsonResponse(req, pageJson(isCategory, edgeJson("cw_p2", "B"), hasNextPage = false))
                                }
                            }
                            else -> error("Unexpected cursor in ColdWalk P2-8 test (isCategory=$isCategory): $afterCursor")
                        }
                    })
                    .build()

                val extractor = TwitchExtractor(httpClient = client)
                val firstTry = if (isCategory) extractor.getCategoryRoomPage(category, 2) else extractor.getPopularRoomPage(2)
                assertTrue(
                    "ColdWalk target Page 2 with edges=[] + hasNextPage=true must fail retryably with IOException",
                    firstTry.exceptionOrNull() is IOException
                )
                val retry = if (isCategory) extractor.getCategoryRoomPage(category, 2).getOrThrow() else extractor.getPopularRoomPage(2).getOrThrow()
                assertEquals(listOf("cw_p2"), retry.rooms.map { it.roomId })
                assertEquals(false, retry.hasMore)
                assertEquals(
                    "Retry after ColdWalk Page 2 failure must reuse committed cursor A without re-fetching Page 1",
                    listOf("NULL", "A", "A"),
                    observedCursors.toList()
                )
            }

            // 3) Page 1 (FirstPage) cold contradictory edges=[] + hasNextPage=true (Popular AND Category):
            //    returns retryable IOException -> PagedRoomFeedReducer.completeRefreshPage sets refreshError instead of
            //    false empty terminal state -> retry recovers cleanly!
            for (isCategory in listOf(false, true)) {
                val p1Calls = AtomicInteger(0)
                val client = OkHttpClient.Builder()
                    .addInterceptor(Interceptor { chain ->
                        val req = chain.request()
                        val vars = json.parseToJsonElement(readBody(req)).jsonObject["variables"]!!.jsonObject
                        val afterElem = vars["after"]
                        val afterCursor =
                            if (afterElem is JsonNull || afterElem == null) null else (afterElem as JsonPrimitive).content
                        when (afterCursor) {
                            null -> if (p1Calls.incrementAndGet() == 1) {
                                jsonResponse(req, pageJson(isCategory, edgesBody = "", hasNextPage = true))
                            } else {
                                jsonResponse(req, pageJson(isCategory, edgeJson("p1_recovered", "A"), hasNextPage = true))
                            }
                            else -> error("Unexpected cursor in FirstPage P2-8 test: $afterCursor")
                        }
                    })
                    .build()

                val extractor = TwitchExtractor(httpClient = client)
                val r1 = PagedRoomFeedReducer.startRefresh(PagedRoomFeedState())!!
                val p1Fail = if (isCategory) extractor.getCategoryRoomPage(category, 1) else extractor.getPopularRoomPage(1)
                assertTrue(
                    "Cold Page 1 edges=[] + hasNextPage=true must fail retryably with IOException (isCategory=$isCategory)",
                    p1Fail.exceptionOrNull() is IOException
                )
                if (!isCategory) {
                    assertTrue("Cold Page 1 failure must not poison supportsPopularPage(2)", extractor.supportsPopularPage(2))
                }
                var feedState = PagedRoomFeedReducer.completeRefreshPage(r1.state, r1.token, p1Fail)
                assertEquals(0, feedState.currentPage)
                assertTrue("Failed initial refresh must keep hasMore=true", feedState.hasMore)
                assertNotNull("Failed initial refresh must set refreshError for retry", feedState.refreshError)

                val r2 = PagedRoomFeedReducer.startRefresh(feedState)!!
                val p1Ok = if (isCategory) extractor.getCategoryRoomPage(category, 1) else extractor.getPopularRoomPage(1)
                assertEquals(listOf("p1_recovered"), p1Ok.getOrThrow().rooms.map { it.roomId })
                assertEquals(true, p1Ok.getOrThrow().hasMore)
                feedState = PagedRoomFeedReducer.completeRefreshPage(r2.state, r2.token, p1Ok)
                assertEquals(1, feedState.currentPage)
                assertTrue(feedState.hasMore)
                assertNull(feedState.refreshError)
                assertEquals(listOf("p1_recovered"), feedState.rooms.map { it.roomId })
            }

            // 4) Controls (Popular AND Category):
            for (isCategory in listOf(false, true)) {
                // Control 4a: Cached cursor B already present + Page 2 returns edges=[] + hasNextPage=true ->
                //             STILL returns Success(RoomPageResult([], hasMore = true)) and Page 3 uses B!
                run {
                    val p2Calls = AtomicInteger(0)
                    val client = OkHttpClient.Builder()
                        .addInterceptor(Interceptor { chain ->
                            val req = chain.request()
                            val vars = json.parseToJsonElement(readBody(req)).jsonObject["variables"]!!.jsonObject
                            val afterElem = vars["after"]
                            val afterCursor =
                                if (afterElem is JsonNull || afterElem == null) null else (afterElem as JsonPrimitive).content
                            when (afterCursor) {
                                null -> jsonResponse(req, pageJson(isCategory, edgeJson("p1_room", "A"), hasNextPage = true))
                                "A" -> if (p2Calls.incrementAndGet() == 1) {
                                    jsonResponse(req, pageJson(isCategory, edgeJson("p2_room", "B"), hasNextPage = true))
                                } else {
                                    jsonResponse(req, pageJson(isCategory, edgesBody = "", hasNextPage = true))
                                }
                                "B" -> jsonResponse(req, pageJson(isCategory, edgeJson("p3_room", "C"), hasNextPage = false))
                                else -> error("Unexpected cursor in Control 4a: $afterCursor")
                            }
                        })
                        .build()
                    val extractor = TwitchExtractor(httpClient = client)
                    assertEquals(true, (if (isCategory) extractor.getCategoryRoomPage(category, 1) else extractor.getPopularRoomPage(1)).getOrThrow().hasMore)
                    assertEquals(true, (if (isCategory) extractor.getCategoryRoomPage(category, 2) else extractor.getPopularRoomPage(2)).getOrThrow().hasMore)
                    val transientP2 = (if (isCategory) extractor.getCategoryRoomPage(category, 2) else extractor.getPopularRoomPage(2)).getOrThrow()
                    assertTrue(transientP2.rooms.isEmpty())
                    assertEquals(true, transientP2.hasMore)
                    val p3 = (if (isCategory) extractor.getCategoryRoomPage(category, 3) else extractor.getPopularRoomPage(3)).getOrThrow()
                    assertEquals(listOf("p3_room"), p3.rooms.map { it.roomId })
                    assertEquals(false, p3.hasMore)
                }

                // Control 4b: Cached END_SENTINEL already present + Page 2 returns edges=[] + hasNextPage=true ->
                //             STILL returns Success(RoomPageResult([], hasMore = false))!
                run {
                    val p2Calls = AtomicInteger(0)
                    val client = OkHttpClient.Builder()
                        .addInterceptor(Interceptor { chain ->
                            val req = chain.request()
                            val vars = json.parseToJsonElement(readBody(req)).jsonObject["variables"]!!.jsonObject
                            val afterElem = vars["after"]
                            val afterCursor =
                                if (afterElem is JsonNull || afterElem == null) null else (afterElem as JsonPrimitive).content
                            when (afterCursor) {
                                null -> jsonResponse(req, pageJson(isCategory, edgeJson("p1_room", "A"), hasNextPage = true))
                                "A" -> if (p2Calls.incrementAndGet() == 1) {
                                    jsonResponse(req, pageJson(isCategory, edgeJson("p2_end", "B_END"), hasNextPage = false))
                                } else {
                                    jsonResponse(req, pageJson(isCategory, edgesBody = "", hasNextPage = true))
                                }
                                else -> error("Unexpected cursor in Control 4b: $afterCursor")
                            }
                        })
                        .build()
                    val extractor = TwitchExtractor(httpClient = client)
                    assertEquals(true, (if (isCategory) extractor.getCategoryRoomPage(category, 1) else extractor.getPopularRoomPage(1)).getOrThrow().hasMore)
                    assertEquals(false, (if (isCategory) extractor.getCategoryRoomPage(category, 2) else extractor.getPopularRoomPage(2)).getOrThrow().hasMore)
                    val transientP2 = (if (isCategory) extractor.getCategoryRoomPage(category, 2) else extractor.getPopularRoomPage(2)).getOrThrow()
                    assertTrue(transientP2.rooms.isEmpty())
                    assertEquals(
                        "Re-fetched Page 2 with cached END_SENTINEL must return hasMore=false without throwing (isCategory=$isCategory)",
                        false,
                        transientP2.hasMore
                    )
                    if (!isCategory) {
                        assertFalse(extractor.supportsPopularPage(3))
                    }
                }

                // Control 4c: Genuine edges=[] + hasNextPage=false -> commits END_SENTINEL & returns Success([], hasMore=false)!
                run {
                    val client = OkHttpClient.Builder()
                        .addInterceptor(Interceptor { chain ->
                            val req = chain.request()
                            val vars = json.parseToJsonElement(readBody(req)).jsonObject["variables"]!!.jsonObject
                            val afterElem = vars["after"]
                            val afterCursor =
                                if (afterElem is JsonNull || afterElem == null) null else (afterElem as JsonPrimitive).content
                            when (afterCursor) {
                                null -> jsonResponse(req, pageJson(isCategory, edgeJson("p1_room", "A"), hasNextPage = true))
                                "A" -> jsonResponse(req, pageJson(isCategory, edgesBody = "", hasNextPage = false))
                                else -> error("Unexpected cursor in Control 4c: $afterCursor")
                            }
                        })
                        .build()
                    val extractor = TwitchExtractor(httpClient = client)
                    assertEquals(true, (if (isCategory) extractor.getCategoryRoomPage(category, 1) else extractor.getPopularRoomPage(1)).getOrThrow().hasMore)
                    val p2 = (if (isCategory) extractor.getCategoryRoomPage(category, 2) else extractor.getPopularRoomPage(2)).getOrThrow()
                    assertTrue(p2.rooms.isEmpty())
                    assertEquals(false, p2.hasMore)
                    if (!isCategory) {
                        assertFalse(extractor.supportsPopularPage(3))
                    }
                }

                // Control 4d: Non-empty Page 2 with omitted pageInfo -> returns Success([real_room], hasMore = null)
                //             so UI renders the room AND keeps hasMore = true!
                run {
                    val client = OkHttpClient.Builder()
                        .addInterceptor(Interceptor { chain ->
                            val req = chain.request()
                            val vars = json.parseToJsonElement(readBody(req)).jsonObject["variables"]!!.jsonObject
                            val afterElem = vars["after"]
                            val afterCursor =
                                if (afterElem is JsonNull || afterElem == null) null else (afterElem as JsonPrimitive).content
                            when (afterCursor) {
                                null -> jsonResponse(req, pageJson(isCategory, edgeJson("p1_room", "A"), hasNextPage = true))
                                "A" -> jsonResponse(req, pageJson(isCategory, edgeJson("p2_real", "B"), hasNextPage = null))
                                else -> error("Unexpected cursor in Control 4d: $afterCursor")
                            }
                        })
                        .build()
                    val extractor = TwitchExtractor(httpClient = client)
                    val r1 = PagedRoomFeedReducer.startRefresh(PagedRoomFeedState())!!
                    val p1 = if (isCategory) extractor.getCategoryRoomPage(category, 1) else extractor.getPopularRoomPage(1)
                    var state = PagedRoomFeedReducer.completeRefreshPage(r1.state, r1.token, p1)
                    val a2 = PagedRoomFeedReducer.startAppend(state)!!
                    val p2 = if (isCategory) extractor.getCategoryRoomPage(category, 2) else extractor.getPopularRoomPage(2)
                    assertEquals(listOf("p2_real"), p2.getOrThrow().rooms.map { it.roomId })
                    assertNull(p2.getOrThrow().hasMore)
                    state = PagedRoomFeedReducer.completeAppendPage(a2.state, a2.generation, a2.token, a2.page, p2)
                    assertEquals(listOf("p1_room", "p2_real"), state.rooms.map { it.roomId })
                    assertTrue(state.hasMore)
                }
            }

            // Control 4e: Genuine data.game == null -> returns Success([], hasMore = false) without throwing!
            run {
                val client = OkHttpClient.Builder()
                    .addInterceptor(Interceptor { chain ->
                        jsonResponse(chain.request(), """{"data":{"game":null}}""")
                    })
                    .build()
                val extractor = TwitchExtractor(httpClient = client)
                val p1 = extractor.getCategoryRoomPage(category, 1).getOrThrow()
                assertTrue(p1.rooms.isEmpty())
                assertEquals(false, p1.hasMore)
            }

            // Control 4f (Updated for Round 21 #17 P2-7):
            // Max pagination page (MAX_SUPPORTED_PAGINATION_PAGE = 257) returning edges=[] + hasNextPage=true
            // MUST validate the current page BEFORE applying the next-page ceiling -> returns retryable IOException
            // without poisoning cursor C256, and subsequent valid Page 257 (either rooms or genuine hasNextPage=false)
            // succeeds with hasMore = false!
            run {
                val maxPage = TwitchExtractor.MAX_GENERATION_CURSOR_HISTORY + 1
                var maxPageMode = "empty_has_next_true"
                val client = OkHttpClient.Builder()
                    .addInterceptor(Interceptor { chain ->
                        val req = chain.request()
                        val vars = json.parseToJsonElement(readBody(req)).jsonObject["variables"]!!.jsonObject
                        val afterElem = vars["after"]
                        val afterCursor =
                            if (afterElem is JsonNull || afterElem == null) null else (afterElem as JsonPrimitive).content
                        val pageIdx = if (afterCursor == null) 1 else afterCursor.removePrefix("cur_").toInt()
                        if (pageIdx < maxPage) {
                            jsonResponse(
                                req,
                                pageJson(false, edgeJson("room_$pageIdx", "cur_${pageIdx + 1}"), hasNextPage = true)
                            )
                        } else {
                            when (maxPageMode) {
                                "empty_has_next_true" ->
                                    jsonResponse(req, pageJson(false, edgesBody = "", hasNextPage = true))
                                "valid_rooms_has_next_true" ->
                                    jsonResponse(
                                        req,
                                        pageJson(false, edgeJson("room_$maxPage", "cur_${maxPage + 1}"), hasNextPage = true)
                                    )
                                "genuine_empty_end" ->
                                    jsonResponse(req, pageJson(false, edgesBody = "", hasNextPage = false))
                                else -> error("Unexpected maxPageMode: $maxPageMode")
                            }
                        }
                    })
                    .build()
                val extractor = TwitchExtractor(httpClient = client)
                for (p in 1 until maxPage) {
                    val res = extractor.getPopularRoomPage(p).getOrThrow()
                    assertEquals(true, res.hasMore)
                }
                val failedMaxPage = extractor.getPopularRoomPage(maxPage)
                assertTrue(
                    "Max pagination page (257) returning edges=[] + hasNextPage=true must fail retryably with IOException",
                    failedMaxPage.exceptionOrNull() is IOException
                )
                assertTrue(
                    "Failed Page 257 must preserve supportsPopularPage(257) for retry",
                    extractor.supportsPopularPage(maxPage)
                )

                maxPageMode = "valid_rooms_has_next_true"
                val recoveredMaxPage = extractor.getPopularRoomPage(maxPage).getOrThrow()
                assertEquals(listOf("room_$maxPage"), recoveredMaxPage.rooms.map { it.roomId })
                assertEquals(
                    "Valid Page 257 with hasNextPage=true must still cap hasMore=false at ceiling",
                    false,
                    recoveredMaxPage.hasMore
                )

                maxPageMode = "genuine_empty_end"
                val genuineEndMaxPage = extractor.getPopularRoomPage(maxPage).getOrThrow()
                assertTrue(genuineEndMaxPage.rooms.isEmpty())
                assertEquals(false, genuineEndMaxPage.hasMore)
            }
        }

    @Test
    fun emptyTargetPageWithMissingInvalidOrErroredPageInfo_returnsRetryableErrorUnlessAuthoritativeCacheExists_forPopularAndCategory() =
        runBlocking {
            val category = LiveCategory(
                platform = Platform.TWITCH,
                id = "valorant",
                parentId = "twitch_top",
                name = "VALORANT"
            )

            fun edgeJson(login: String, cursor: String): String = """
                {
                  "cursor": "$cursor",
                  "node": {
                    "id": "id_$login",
                    "title": "Stream $login",
                    "type": "live",
                    "viewersCount": 4200,
                    "previewImageURL": "https://static-cdn.jtvnw.net/$login.jpg",
                    "broadcaster": { "id": "b_$login", "login": "$login", "displayName": "$login", "profileImageURL": "" },
                    "game": { "id": "516575", "slug": "valorant", "name": "VALORANT", "displayName": "VALORANT" }
                  }
                }
            """.trimIndent()

            fun rawPageJson(
                isCategory: Boolean,
                edgesBody: String,
                pageInfoJson: String?,
                errorsJson: String? = null
            ): String {
                val pageInfoPart = if (pageInfoJson != null) """"pageInfo":$pageInfoJson,""" else ""
                val errorsPart = if (errorsJson != null) ""","errors":$errorsJson""" else ""
                val streamsObj = """{${pageInfoPart}"edges":[$edgesBody]}"""
                return if (isCategory) {
                    """{"data":{"game":{"id":"516575","slug":"valorant","displayName":"VALORANT","streams":$streamsObj}}$errorsPart}"""
                } else {
                    """{"data":{"streams":$streamsObj}$errorsPart}"""
                }
            }

            fun untrustedPageInfoResponse(
                isCategory: Boolean,
                mode: String,
                edgesBody: String = ""
            ): String {
                val pageInfoHasNextPath = if (isCategory) {
                    """["game","streams","pageInfo","hasNextPage"]"""
                } else {
                    """["streams","pageInfo","hasNextPage"]"""
                }
                val pageInfoParentPath = if (isCategory) {
                    """["game","streams","pageInfo"]"""
                } else {
                    """["streams","pageInfo"]"""
                }
                return when (mode) {
                    "missing_page_info" -> rawPageJson(
                        isCategory = isCategory,
                        edgesBody = edgesBody,
                        pageInfoJson = null
                    )
                    "null_has_next_page" -> rawPageJson(
                        isCategory = isCategory,
                        edgesBody = edgesBody,
                        pageInfoJson = """{"hasNextPage":null}"""
                    )
                    "string_false_has_next_page" -> rawPageJson(
                        isCategory = isCategory,
                        edgesBody = edgesBody,
                        pageInfoJson = """{"hasNextPage":"false"}"""
                    )
                    "errored_page_info_has_next_page" -> rawPageJson(
                        isCategory = isCategory,
                        edgesBody = edgesBody,
                        pageInfoJson = """{"hasNextPage":false}""",
                        errorsJson = """[{"message":"pageInfo unavailable","path":$pageInfoHasNextPath}]"""
                    )
                    "errored_page_info_parent" -> rawPageJson(
                        isCategory = isCategory,
                        edgesBody = edgesBody,
                        pageInfoJson = """{"hasNextPage":null}""",
                        errorsJson = """[{"message":"pageInfo unavailable","path":$pageInfoParentPath}]"""
                    )
                    else -> error("Unknown untrusted pageInfo mode: $mode")
                }
            }

            val untrustedModes = listOf(
                "missing_page_info",
                "null_has_next_page",
                "string_false_has_next_page",
                "errored_page_info_has_next_page",
                "errored_page_info_parent"
            )

            // 1) Exact Codex Round 20 #17 P2-8 End-to-End Repro (Popular AND Category + actual PagedRoomFeedReducer):
            //    Page 1 obtains cursor A (hasNextPage=true).
            //    Cold Page 2 returns edges=[] with missing pageInfo / hasNextPage:null / "false" / pageInfo GraphQL error ->
            //    MUST return retryable IOException (NOT Success([], hasMore=false)), preserve cursor A and
            //    supportsPopularPage(2/3), keep PagedRoomFeedReducer at currentPage=1, hasMore=true, appendError != null ->
            //    retry loads Page 2 (cursor B) -> Page 3 loads cleanly!
            for (isCategory in listOf(false, true)) {
                for (mode in untrustedModes) {
                    val p2Calls = AtomicInteger(0)
                    val observedCursors = CopyOnWriteArrayList<String>()
                    val client = OkHttpClient.Builder()
                        .addInterceptor(Interceptor { chain ->
                            val req = chain.request()
                            val vars = json.parseToJsonElement(readBody(req)).jsonObject["variables"]!!.jsonObject
                            val afterElem = vars["after"]
                            val afterCursor =
                                if (afterElem is JsonNull || afterElem == null) null else (afterElem as JsonPrimitive).content
                            observedCursors.add(afterCursor ?: "NULL")
                            when (afterCursor) {
                                null -> jsonResponse(
                                    req,
                                    rawPageJson(isCategory, edgeJson("p1_room", "A"), """{"hasNextPage":true}""")
                                )
                                "A" -> {
                                    val callNo = p2Calls.incrementAndGet()
                                    if (callNo <= 2) {
                                        // First two calls (get*RoomPage(2) and get*Rooms(2)) return empty page with untrusted pageInfo
                                        jsonResponse(req, untrustedPageInfoResponse(isCategory, mode, edgesBody = ""))
                                    } else {
                                        jsonResponse(
                                            req,
                                            rawPageJson(isCategory, edgeJson("p2_room", "B"), """{"hasNextPage":true}""")
                                        )
                                    }
                                }
                                "B" -> jsonResponse(
                                    req,
                                    rawPageJson(isCategory, edgeJson("p3_room", "C"), """{"hasNextPage":false}""")
                                )
                                else -> error("Unexpected cursor in Round 20 P2-8 e2e ($isCategory/$mode): $afterCursor")
                            }
                        })
                        .build()

                    val extractor = TwitchExtractor(httpClient = client)
                    suspend fun fetchPage(page: Int) =
                        if (isCategory) extractor.getCategoryRoomPage(category, page)
                        else extractor.getPopularRoomPage(page)

                    suspend fun fetchRooms(page: Int) =
                        if (isCategory) extractor.getCategoryRooms(category, page)
                        else extractor.getPopularRooms(page)

                    // Step 1: Page 1 refresh
                    val r1 = PagedRoomFeedReducer.startRefresh(PagedRoomFeedState())!!
                    val p1Res = fetchPage(1)
                    assertEquals(listOf("p1_room"), p1Res.getOrThrow().rooms.map { it.roomId })
                    assertEquals(true, p1Res.getOrThrow().hasMore)
                    var feedState = PagedRoomFeedReducer.completeRefreshPage(r1.state, r1.token, p1Res)
                    assertEquals(1, feedState.currentPage)
                    assertTrue(feedState.hasMore)
                    assertEquals(listOf("p1_room"), feedState.rooms.map { it.roomId })

                    // Step 2: Cold Page 2 returns empty edges + untrusted pageInfo -> retryable IOException
                    val a2Fail = PagedRoomFeedReducer.startAppend(feedState, page = feedState.nextAppendPage)!!
                    assertEquals(2, a2Fail.page)
                    val p2FailRes = fetchPage(2)
                    assertTrue(
                        "Cold empty Page 2 ($mode, isCategory=$isCategory) must return retryable IOException",
                        p2FailRes.exceptionOrNull() is IOException
                    )
                    val p2LegacyFailRes = fetchRooms(2)
                    assertTrue(
                        "Legacy get*Rooms(2) ($mode, isCategory=$isCategory) must also return retryable IOException",
                        p2LegacyFailRes.exceptionOrNull() is IOException
                    )
                    if (!isCategory) {
                        assertTrue("supportsPopularPage(2) must stay true ($mode)", extractor.supportsPopularPage(2))
                        assertTrue("supportsPopularPage(3) must stay true ($mode)", extractor.supportsPopularPage(3))
                    }

                    feedState = PagedRoomFeedReducer.completeAppendPage(
                        a2Fail.state,
                        a2Fail.generation,
                        a2Fail.token,
                        a2Fail.page,
                        p2FailRes
                    )
                    assertEquals("Failed append must preserve currentPage=1 ($mode)", 1, feedState.currentPage)
                    assertTrue("Failed append must preserve hasMore=true ($mode)", feedState.hasMore)
                    assertFalse(feedState.isLoadingMore)
                    assertNotNull("Failed append must set appendError for retry ($mode)", feedState.appendError)
                    assertFalse("Auto-load pauses while appendError is shown ($mode)", feedState.canAutoLoadMore)
                    assertEquals(listOf("p1_room"), feedState.rooms.map { it.roomId })

                    // Step 3: Retry Page 2 succeeds via preserved cursor A -> commits cursor B
                    val a2Retry = PagedRoomFeedReducer.startAppend(feedState, page = feedState.nextAppendPage)!!
                    assertEquals(2, a2Retry.page)
                    val p2OkRes = fetchPage(2)
                    assertEquals(listOf("p2_room"), p2OkRes.getOrThrow().rooms.map { it.roomId })
                    assertEquals(true, p2OkRes.getOrThrow().hasMore)
                    feedState = PagedRoomFeedReducer.completeAppendPage(
                        a2Retry.state,
                        a2Retry.generation,
                        a2Retry.token,
                        a2Retry.page,
                        p2OkRes
                    )
                    assertEquals(2, feedState.currentPage)
                    assertTrue(feedState.hasMore)
                    assertNull(feedState.appendError)
                    assertEquals(listOf("p1_room", "p2_room"), feedState.rooms.map { it.roomId })

                    // Step 4: Page 3 loads cleanly via cursor B
                    val a3 = PagedRoomFeedReducer.startAppend(feedState, page = feedState.nextAppendPage)!!
                    assertEquals(3, a3.page)
                    val p3Res = fetchPage(3)
                    assertEquals(listOf("p3_room"), p3Res.getOrThrow().rooms.map { it.roomId })
                    assertEquals(false, p3Res.getOrThrow().hasMore)
                    feedState = PagedRoomFeedReducer.completeAppendPage(
                        a3.state,
                        a3.generation,
                        a3.token,
                        a3.page,
                        p3Res
                    )
                    assertEquals(3, feedState.currentPage)
                    assertFalse(feedState.hasMore)
                    assertEquals(listOf("p1_room", "p2_room", "p3_room"), feedState.rooms.map { it.roomId })
                    assertEquals(listOf("NULL", "A", "A", "A", "B"), observedCursors.toList())
                }
            }

            // 2) ColdWalk finalResult (direct cold Page 2 on fresh extractor) with empty + untrusted pageInfo:
            //    fails retryably with IOException without poisoning cursor A, and retry hits A directly!
            for (isCategory in listOf(false, true)) {
                for (mode in listOf("missing_page_info", "errored_page_info_has_next_page")) {
                    val p2Calls = AtomicInteger(0)
                    val observedCursors = CopyOnWriteArrayList<String>()
                    val client = OkHttpClient.Builder()
                        .addInterceptor(Interceptor { chain ->
                            val req = chain.request()
                            val vars = json.parseToJsonElement(readBody(req)).jsonObject["variables"]!!.jsonObject
                            val afterElem = vars["after"]
                            val afterCursor =
                                if (afterElem is JsonNull || afterElem == null) null else (afterElem as JsonPrimitive).content
                            observedCursors.add(afterCursor ?: "NULL")
                            when (afterCursor) {
                                null -> jsonResponse(
                                    req,
                                    rawPageJson(isCategory, edgeJson("cw_p1", "A"), """{"hasNextPage":true}""")
                                )
                                "A" -> if (p2Calls.incrementAndGet() == 1) {
                                    jsonResponse(req, untrustedPageInfoResponse(isCategory, mode, edgesBody = ""))
                                } else {
                                    jsonResponse(
                                        req,
                                        rawPageJson(isCategory, edgeJson("cw_p2", "B"), """{"hasNextPage":false}""")
                                    )
                                }
                                else -> error("Unexpected cursor in ColdWalk untrusted pageInfo test: $afterCursor")
                            }
                        })
                        .build()

                    val extractor = TwitchExtractor(httpClient = client)
                    val firstTry = if (isCategory) extractor.getCategoryRoomPage(category, 2) else extractor.getPopularRoomPage(2)
                    assertTrue(
                        "ColdWalk target Page 2 ($mode, isCategory=$isCategory) must fail retryably with IOException",
                        firstTry.exceptionOrNull() is IOException
                    )
                    if (!isCategory) {
                        assertTrue("ColdWalk target failure must preserve supportsPopularPage(2)", extractor.supportsPopularPage(2))
                        assertTrue("ColdWalk target failure must preserve supportsPopularPage(3)", extractor.supportsPopularPage(3))
                    }
                    val retry = (if (isCategory) extractor.getCategoryRoomPage(category, 2) else extractor.getPopularRoomPage(2)).getOrThrow()
                    assertEquals(listOf("cw_p2"), retry.rooms.map { it.roomId })
                    assertEquals(false, retry.hasMore)
                    assertEquals(
                        "Retry after ColdWalk Page 2 failure must reuse committed cursor A directly",
                        listOf("NULL", "A", "A"),
                        observedCursors.toList()
                    )
                }
            }

            // 3) Cold Page 1 (FirstPage) empty with missing/errored pageInfo (Popular AND Category + PagedRoomFeedReducer):
            //    returns retryable IOException -> reducer sets refreshError instead of false empty terminal state -> retry recovers!
            for (isCategory in listOf(false, true)) {
                for (mode in listOf("missing_page_info", "null_has_next_page", "string_false_has_next_page", "errored_page_info_has_next_page")) {
                    val p1Calls = AtomicInteger(0)
                    val client = OkHttpClient.Builder()
                        .addInterceptor(Interceptor { chain ->
                            val req = chain.request()
                            val vars = json.parseToJsonElement(readBody(req)).jsonObject["variables"]!!.jsonObject
                            val afterElem = vars["after"]
                            val afterCursor =
                                if (afterElem is JsonNull || afterElem == null) null else (afterElem as JsonPrimitive).content
                            when (afterCursor) {
                                null -> if (p1Calls.incrementAndGet() == 1) {
                                    jsonResponse(req, untrustedPageInfoResponse(isCategory, mode, edgesBody = ""))
                                } else {
                                    jsonResponse(
                                        req,
                                        rawPageJson(isCategory, edgeJson("p1_recovered", "A"), """{"hasNextPage":true}""")
                                    )
                                }
                                "A" -> jsonResponse(
                                    req,
                                    rawPageJson(isCategory, edgeJson("p2_after_p1_recovery", "B"), """{"hasNextPage":false}""")
                                )
                                else -> error("Unexpected cursor in FirstPage untrusted pageInfo test: $afterCursor")
                            }
                        })
                        .build()

                    val extractor = TwitchExtractor(httpClient = client)
                    val r1 = PagedRoomFeedReducer.startRefresh(PagedRoomFeedState())!!
                    val p1Fail = if (isCategory) extractor.getCategoryRoomPage(category, 1) else extractor.getPopularRoomPage(1)
                    assertTrue(
                        "Cold empty Page 1 ($mode, isCategory=$isCategory) must fail retryably with IOException",
                        p1Fail.exceptionOrNull() is IOException
                    )
                    if (!isCategory) {
                        assertTrue("Cold Page 1 failure must NOT poison supportsPopularPage(2) ($mode)", extractor.supportsPopularPage(2))
                    }
                    var feedState = PagedRoomFeedReducer.completeRefreshPage(r1.state, r1.token, p1Fail)
                    assertEquals(0, feedState.currentPage)
                    assertTrue("Failed initial refresh must keep hasMore=true ($mode)", feedState.hasMore)
                    assertNotNull("Failed initial refresh must set refreshError ($mode)", feedState.refreshError)

                    val r2 = PagedRoomFeedReducer.startRefresh(feedState)!!
                    val p1Ok = if (isCategory) extractor.getCategoryRoomPage(category, 1) else extractor.getPopularRoomPage(1)
                    assertEquals(listOf("p1_recovered"), p1Ok.getOrThrow().rooms.map { it.roomId })
                    assertEquals(true, p1Ok.getOrThrow().hasMore)
                    feedState = PagedRoomFeedReducer.completeRefreshPage(r2.state, r2.token, p1Ok)
                    assertEquals(1, feedState.currentPage)
                    assertTrue(feedState.hasMore)
                    assertNull(feedState.refreshError)
                    assertEquals(listOf("p1_recovered"), feedState.rooms.map { it.roomId })

                    val p2Ok = (if (isCategory) extractor.getCategoryRoomPage(category, 2) else extractor.getPopularRoomPage(2)).getOrThrow()
                    assertEquals(listOf("p2_after_p1_recovery"), p2Ok.rooms.map { it.roomId })
                    assertEquals(false, p2Ok.hasMore)
                }
            }

            // 4) Controls (Popular AND Category):
            for (isCategory in listOf(false, true)) {
                // Control 4a: Authoritative cached cursor B already exists + Page 2 returns empty + untrusted pageInfo ->
                //             STILL returns Success(RoomPageResult([], hasMore = true)) and Page 3 loads via B!
                run {
                    var p2UntrustedMode: String? = null
                    val client = OkHttpClient.Builder()
                        .addInterceptor(Interceptor { chain ->
                            val req = chain.request()
                            val vars = json.parseToJsonElement(readBody(req)).jsonObject["variables"]!!.jsonObject
                            val afterElem = vars["after"]
                            val afterCursor =
                                if (afterElem is JsonNull || afterElem == null) null else (afterElem as JsonPrimitive).content
                            when (afterCursor) {
                                null -> jsonResponse(
                                    req,
                                    rawPageJson(isCategory, edgeJson("p1_room", "A"), """{"hasNextPage":true}""")
                                )
                                "A" -> {
                                    val badMode = p2UntrustedMode
                                    if (badMode == null) {
                                        jsonResponse(
                                            req,
                                            rawPageJson(isCategory, edgeJson("p2_room", "B"), """{"hasNextPage":true}""")
                                        )
                                    } else {
                                        jsonResponse(req, untrustedPageInfoResponse(isCategory, badMode, edgesBody = ""))
                                    }
                                }
                                "B" -> jsonResponse(
                                    req,
                                    rawPageJson(isCategory, edgeJson("p3_room", "C"), """{"hasNextPage":false}""")
                                )
                                else -> error("Unexpected cursor in Control 4a: $afterCursor")
                            }
                        })
                        .build()
                    val extractor = TwitchExtractor(httpClient = client)
                    assertEquals(true, (if (isCategory) extractor.getCategoryRoomPage(category, 1) else extractor.getPopularRoomPage(1)).getOrThrow().hasMore)
                    assertEquals(true, (if (isCategory) extractor.getCategoryRoomPage(category, 2) else extractor.getPopularRoomPage(2)).getOrThrow().hasMore)

                    for (mode in untrustedModes) {
                        p2UntrustedMode = mode
                        val reFetchedP2 = (if (isCategory) extractor.getCategoryRoomPage(category, 2) else extractor.getPopularRoomPage(2)).getOrThrow()
                        assertTrue("Cached cursor B reuse must return empty rooms ($mode)", reFetchedP2.rooms.isEmpty())
                        assertEquals(
                            "Cached cursor B reuse must return authoritative hasMore=true without throwing ($mode, isCategory=$isCategory)",
                            true,
                            reFetchedP2.hasMore
                        )
                    }
                    val p3 = (if (isCategory) extractor.getCategoryRoomPage(category, 3) else extractor.getPopularRoomPage(3)).getOrThrow()
                    assertEquals(listOf("p3_room"), p3.rooms.map { it.roomId })
                    assertEquals(false, p3.hasMore)
                }

                // Control 4b: Authoritative cached END_SENTINEL already exists + Page 2 returns empty + untrusted pageInfo ->
                //             STILL returns Success(RoomPageResult([], hasMore = false)) without throwing!
                run {
                    var p2UntrustedMode: String? = null
                    val client = OkHttpClient.Builder()
                        .addInterceptor(Interceptor { chain ->
                            val req = chain.request()
                            val vars = json.parseToJsonElement(readBody(req)).jsonObject["variables"]!!.jsonObject
                            val afterElem = vars["after"]
                            val afterCursor =
                                if (afterElem is JsonNull || afterElem == null) null else (afterElem as JsonPrimitive).content
                            when (afterCursor) {
                                null -> jsonResponse(
                                    req,
                                    rawPageJson(isCategory, edgeJson("p1_room", "A"), """{"hasNextPage":true}""")
                                )
                                "A" -> {
                                    val badMode = p2UntrustedMode
                                    if (badMode == null) {
                                        jsonResponse(
                                            req,
                                            rawPageJson(isCategory, edgeJson("p2_end", "B_END"), """{"hasNextPage":false}""")
                                        )
                                    } else {
                                        jsonResponse(req, untrustedPageInfoResponse(isCategory, badMode, edgesBody = ""))
                                    }
                                }
                                else -> error("Unexpected cursor in Control 4b: $afterCursor")
                            }
                        })
                        .build()
                    val extractor = TwitchExtractor(httpClient = client)
                    assertEquals(true, (if (isCategory) extractor.getCategoryRoomPage(category, 1) else extractor.getPopularRoomPage(1)).getOrThrow().hasMore)
                    assertEquals(false, (if (isCategory) extractor.getCategoryRoomPage(category, 2) else extractor.getPopularRoomPage(2)).getOrThrow().hasMore)

                    for (mode in untrustedModes) {
                        p2UntrustedMode = mode
                        val reFetchedP2 = (if (isCategory) extractor.getCategoryRoomPage(category, 2) else extractor.getPopularRoomPage(2)).getOrThrow()
                        assertTrue("Cached END_SENTINEL reuse must return empty rooms ($mode)", reFetchedP2.rooms.isEmpty())
                        assertEquals(
                            "Cached END_SENTINEL reuse must return authoritative hasMore=false without throwing ($mode, isCategory=$isCategory)",
                            false,
                            reFetchedP2.hasMore
                        )
                    }
                    if (!isCategory) {
                        assertFalse(extractor.supportsPopularPage(3))
                    }
                }

                // Control 4c: Legitimate edges=[] with boolean hasNextPage=false (no pageInfo error) ->
                //             commits END_SENTINEL and returns Success([], hasMore = false)!
                run {
                    val client = OkHttpClient.Builder()
                        .addInterceptor(Interceptor { chain ->
                            val req = chain.request()
                            val vars = json.parseToJsonElement(readBody(req)).jsonObject["variables"]!!.jsonObject
                            val afterElem = vars["after"]
                            val afterCursor =
                                if (afterElem is JsonNull || afterElem == null) null else (afterElem as JsonPrimitive).content
                            when (afterCursor) {
                                null -> jsonResponse(
                                    req,
                                    rawPageJson(isCategory, edgeJson("p1_room", "A"), """{"hasNextPage":true}""")
                                )
                                "A" -> jsonResponse(
                                    req,
                                    rawPageJson(isCategory, edgesBody = "", pageInfoJson = """{"hasNextPage":false}""")
                                )
                                else -> error("Unexpected cursor in Control 4c: $afterCursor")
                            }
                        })
                        .build()
                    val extractor = TwitchExtractor(httpClient = client)
                    assertEquals(true, (if (isCategory) extractor.getCategoryRoomPage(category, 1) else extractor.getPopularRoomPage(1)).getOrThrow().hasMore)
                    val p2 = (if (isCategory) extractor.getCategoryRoomPage(category, 2) else extractor.getPopularRoomPage(2)).getOrThrow()
                    assertTrue(p2.rooms.isEmpty())
                    assertEquals(false, p2.hasMore)
                    if (!isCategory) {
                        assertFalse(extractor.supportsPopularPage(3))
                    }
                }

                // Control 4d: Non-empty Page 2 with missing/invalid/errored pageInfo ->
                //             does NOT throw away real rooms; returns Success([r2], hasMore = null) so UI renders r2 AND keeps hasMore = true!
                for (mode in untrustedModes) {
                    val client = OkHttpClient.Builder()
                        .addInterceptor(Interceptor { chain ->
                            val req = chain.request()
                            val vars = json.parseToJsonElement(readBody(req)).jsonObject["variables"]!!.jsonObject
                            val afterElem = vars["after"]
                            val afterCursor =
                                if (afterElem is JsonNull || afterElem == null) null else (afterElem as JsonPrimitive).content
                            when (afterCursor) {
                                null -> jsonResponse(
                                    req,
                                    rawPageJson(isCategory, edgeJson("p1_room", "A"), """{"hasNextPage":true}""")
                                )
                                "A" -> jsonResponse(
                                    req,
                                    untrustedPageInfoResponse(isCategory, mode, edgesBody = edgeJson("r2", "B_untrusted"))
                                )
                                else -> error("Unexpected cursor in Control 4d ($mode): $afterCursor")
                            }
                        })
                        .build()
                    val extractor = TwitchExtractor(httpClient = client)
                    val r1 = PagedRoomFeedReducer.startRefresh(PagedRoomFeedState())!!
                    val p1 = if (isCategory) extractor.getCategoryRoomPage(category, 1) else extractor.getPopularRoomPage(1)
                    var state = PagedRoomFeedReducer.completeRefreshPage(r1.state, r1.token, p1)
                    val a2 = PagedRoomFeedReducer.startAppend(state)!!
                    val p2 = if (isCategory) extractor.getCategoryRoomPage(category, 2) else extractor.getPopularRoomPage(2)
                    assertEquals(
                        "Non-empty Page 2 ($mode, isCategory=$isCategory) must return displayable rooms",
                        listOf("r2"),
                        p2.getOrThrow().rooms.map { it.roomId }
                    )
                    assertNull(
                        "Non-empty Page 2 ($mode, isCategory=$isCategory) must report hasMore=null",
                        p2.getOrThrow().hasMore
                    )
                    state = PagedRoomFeedReducer.completeAppendPage(a2.state, a2.generation, a2.token, a2.page, p2)
                    assertEquals(listOf("p1_room", "r2"), state.rooms.map { it.roomId })
                    assertTrue("Reducer must keep hasMore=true when non-empty Page 2 reports hasMore=null ($mode)", state.hasMore)
                }
            }

            // Control 4e: Legitimate data.game == null (no pageInfo error) -> STILL returns Success([], hasMore = false)!
            //             Contrast: data.game == null WITH pageInfo error -> returns retryable IOException!
            run {
                var includePageInfoError = false
                val client = OkHttpClient.Builder()
                    .addInterceptor(Interceptor { chain ->
                        val req = chain.request()
                        val vars = json.parseToJsonElement(readBody(req)).jsonObject["variables"]!!.jsonObject
                        val afterElem = vars["after"]
                        val afterCursor =
                            if (afterElem is JsonNull || afterElem == null) null else (afterElem as JsonPrimitive).content
                        when (afterCursor) {
                            null -> if (!includePageInfoError) {
                                jsonResponse(req, """{"data":{"game":null}}""")
                            } else {
                                jsonResponse(
                                    req,
                                    """{"data":{"game":null},"errors":[{"message":"pageInfo failed","path":["game","streams","pageInfo"]}]}"""
                                )
                            }
                            else -> error("Unexpected cursor in Control 4e: $afterCursor")
                        }
                    })
                    .build()
                val extractor = TwitchExtractor(httpClient = client)
                val cleanNullGame = extractor.getCategoryRoomPage(category, 1).getOrThrow()
                assertTrue(cleanNullGame.rooms.isEmpty())
                assertEquals(false, cleanNullGame.hasMore)

                includePageInfoError = true
                val erroredNullGame = extractor.getCategoryRoomPage(category, 1)
                assertTrue(
                    "data.game == null with explicit pageInfo error must fail retryably with IOException",
                    erroredNullGame.exceptionOrNull() is IOException
                )
            }
        }

    @Test
    fun maxSupportedPaginationPage257_validatesCurrentPageBeforeApplyingCeiling_forPopularAndCategoryWithReducer() =
        runBlocking {
            val maxPage = TwitchExtractor.MAX_GENERATION_CURSOR_HISTORY + 1 // 257
            val category = LiveCategory(
                platform = Platform.TWITCH,
                id = "valorant",
                parentId = "twitch_top",
                name = "VALORANT"
            )

            fun edgeJson(login: String, cursor: String): String = """
                {
                  "cursor": "$cursor",
                  "node": {
                    "id": "id_$login",
                    "title": "Stream $login",
                    "type": "live",
                    "viewersCount": 4200,
                    "previewImageURL": "https://static-cdn.jtvnw.net/$login.jpg",
                    "broadcaster": { "id": "b_$login", "login": "$login", "displayName": "$login", "profileImageURL": "" },
                    "game": { "id": "516575", "slug": "valorant", "name": "VALORANT", "displayName": "VALORANT" }
                  }
                }
            """.trimIndent()

            fun rawPageJson(
                isCategory: Boolean,
                edgesBody: String,
                pageInfoJson: String?,
                errorsJson: String? = null
            ): String {
                val pageInfoPart = if (pageInfoJson != null) """"pageInfo":$pageInfoJson,""" else ""
                val errorsPart = if (errorsJson != null) ""","errors":$errorsJson""" else ""
                val streamsObj = """{${pageInfoPart}"edges":[$edgesBody]}"""
                return if (isCategory) {
                    """{"data":{"game":{"id":"516575","slug":"valorant","displayName":"VALORANT","streams":$streamsObj}}$errorsPart}"""
                } else {
                    """{"data":{"streams":$streamsObj}$errorsPart}"""
                }
            }

            // 1) Exact Codex Round 21 #17 P2-7 Repro (BOTH Popular AND Category + PagedRoomFeedReducer):
            //    Pages 1..256 succeed with cursors C1..C256.
            //    Page 257 transiently returns edges=[] with:
            //      - missing pageInfo
            //      - hasNextPage=true (no cursor)
            //      - GraphQL error targeting pageInfo.hasNextPage
            //    MUST return Result.failure(IOException), keep Reducer at currentPage=256, hasMore=true,
            //    appendError != null, and retry Page 257 with the EXACT SAME cursor C256 to load [p257_room]
            //    and advance Reducer to currentPage=257, hasMore=false!
            val failureModes = listOf(
                "missing_page_info",
                "has_next_true_without_cursor",
                "errored_page_info_has_next_page"
            )
            for (isCategory in listOf(false, true)) {
                for (mode in failureModes) {
                    val p257Attempts = AtomicInteger(0)
                    val p257ObservedCursors = CopyOnWriteArrayList<String>()
                    val totalRequests = AtomicInteger(0)

                    val client = OkHttpClient.Builder()
                        .addInterceptor(Interceptor { chain ->
                            totalRequests.incrementAndGet()
                            val req = chain.request()
                            val vars = json.parseToJsonElement(readBody(req)).jsonObject["variables"]!!.jsonObject
                            val afterElem = vars["after"]
                            val afterCursor =
                                if (afterElem is JsonNull || afterElem == null) null else (afterElem as JsonPrimitive).content
                            val pageIdx = if (afterCursor == null) {
                                1
                            } else {
                                afterCursor.removePrefix("C").toInt() + 1
                            }
                            if (pageIdx < maxPage) {
                                jsonResponse(
                                    req,
                                    rawPageJson(
                                        isCategory = isCategory,
                                        edgesBody = edgeJson("p${pageIdx}_room", "C$pageIdx"),
                                        pageInfoJson = """{"hasNextPage":true}"""
                                    )
                                )
                            } else {
                                assertEquals(maxPage, pageIdx)
                                p257ObservedCursors.add(afterCursor ?: "NULL")
                                val attempt = p257Attempts.incrementAndGet()
                                if (attempt <= 2) {
                                    // First two attempts (get*RoomPage(257) and legacy get*Rooms(257)) fail transiently
                                    val pageInfoHasNextPath = if (isCategory) {
                                        """["game","streams","pageInfo","hasNextPage"]"""
                                    } else {
                                        """["streams","pageInfo","hasNextPage"]"""
                                    }
                                    val body = when (mode) {
                                        "missing_page_info" -> rawPageJson(
                                            isCategory = isCategory,
                                            edgesBody = "",
                                            pageInfoJson = null
                                        )
                                        "has_next_true_without_cursor" -> rawPageJson(
                                            isCategory = isCategory,
                                            edgesBody = "",
                                            pageInfoJson = """{"hasNextPage":true}"""
                                        )
                                        "errored_page_info_has_next_page" -> rawPageJson(
                                            isCategory = isCategory,
                                            edgesBody = "",
                                            pageInfoJson = """{"hasNextPage":false}""",
                                            errorsJson = """[{"message":"pageInfo failed","path":$pageInfoHasNextPath}]"""
                                        )
                                        else -> error("Unknown mode: $mode")
                                    }
                                    jsonResponse(req, body)
                                } else {
                                    jsonResponse(
                                        req,
                                        rawPageJson(
                                            isCategory = isCategory,
                                            edgesBody = edgeJson("p257_room", "C257"),
                                            pageInfoJson = """{"hasNextPage":true}"""
                                        )
                                    )
                                }
                            }
                        })
                        .build()

                    val extractor = TwitchExtractor(httpClient = client)
                    suspend fun fetchPage(page: Int) =
                        if (isCategory) extractor.getCategoryRoomPage(category, page)
                        else extractor.getPopularRoomPage(page)

                    suspend fun fetchRooms(page: Int) =
                        if (isCategory) extractor.getCategoryRooms(category, page)
                        else extractor.getPopularRooms(page)

                    // Walk Pages 1..256 through PagedRoomFeedReducer
                    val r1 = PagedRoomFeedReducer.startRefresh(PagedRoomFeedState())!!
                    val p1Res = fetchPage(1)
                    assertEquals(true, p1Res.getOrThrow().hasMore)
                    var feedState = PagedRoomFeedReducer.completeRefreshPage(r1.state, r1.token, p1Res)
                    for (p in 2 until maxPage) {
                        val ap = PagedRoomFeedReducer.startAppend(feedState, page = feedState.nextAppendPage)!!
                        assertEquals(p, ap.page)
                        val res = fetchPage(p)
                        assertEquals(true, res.getOrThrow().hasMore)
                        feedState = PagedRoomFeedReducer.completeAppendPage(
                            ap.state,
                            ap.generation,
                            ap.token,
                            ap.page,
                            res
                        )
                    }
                    assertEquals(maxPage - 1, feedState.currentPage)
                    assertTrue(feedState.hasMore)

                    // Attempt 1 on Page 257: transient empty/broken response -> retryable IOException!
                    val a257Fail = PagedRoomFeedReducer.startAppend(feedState, page = feedState.nextAppendPage)!!
                    assertEquals(maxPage, a257Fail.page)
                    val p257FailRes = fetchPage(maxPage)
                    assertTrue(
                        "Page 257 ($mode, isCategory=$isCategory) must return Result.failure(IOException)",
                        p257FailRes.exceptionOrNull() is IOException
                    )
                    val p257LegacyFailRes = fetchRooms(maxPage)
                    assertTrue(
                        "Legacy get*Rooms(257) ($mode, isCategory=$isCategory) must also return Result.failure(IOException)",
                        p257LegacyFailRes.exceptionOrNull() is IOException
                    )
                    if (!isCategory) {
                        assertTrue("supportsPopularPage(257) must remain true after failure ($mode)", extractor.supportsPopularPage(maxPage))
                        assertFalse("supportsPopularPage(258) must remain false ($mode)", extractor.supportsPopularPage(maxPage + 1))
                    }

                    feedState = PagedRoomFeedReducer.completeAppendPage(
                        a257Fail.state,
                        a257Fail.generation,
                        a257Fail.token,
                        a257Fail.page,
                        p257FailRes
                    )
                    assertEquals("Reducer must stay on Page 256 after Page 257 failure ($mode)", 256, feedState.currentPage)
                    assertTrue("Reducer must keep hasMore=true for retry ($mode)", feedState.hasMore)
                    assertNotNull("Reducer must expose appendError for retry ($mode)", feedState.appendError)
                    assertFalse("Auto-load pauses while appendError is shown ($mode)", feedState.canAutoLoadMore)

                    // Retry Page 257 uses the EXACT SAME cursor C256 and recovers [p257_room] with hasMore = false!
                    val a257Retry = PagedRoomFeedReducer.startAppend(feedState, page = feedState.nextAppendPage)!!
                    assertEquals(maxPage, a257Retry.page)
                    val p257OkRes = fetchPage(maxPage)
                    assertEquals(listOf("p257_room"), p257OkRes.getOrThrow().rooms.map { it.roomId })
                    assertEquals(
                        "Valid Page 257 with hasNextPage=true must cap hasMore=false at MAX_SUPPORTED_PAGINATION_PAGE",
                        false,
                        p257OkRes.getOrThrow().hasMore
                    )
                    feedState = PagedRoomFeedReducer.completeAppendPage(
                        a257Retry.state,
                        a257Retry.generation,
                        a257Retry.token,
                        a257Retry.page,
                        p257OkRes
                    )
                    assertEquals("Reducer must advance to Page 257 after retry succeeds ($mode)", 257, feedState.currentPage)
                    assertFalse("Reducer must close pagination at Page 257 ceiling ($mode)", feedState.hasMore)
                    assertNull(feedState.appendError)
                    assertEquals("p257_room", feedState.rooms.last().roomId)
                    assertEquals(
                        "All 3 Page 257 requests (fail, legacy fail, retry) must reuse exact cursor C256",
                        listOf("C256", "C256", "C256"),
                        p257ObservedCursors.toList()
                    )

                    // Page 258 terminates immediately with 0 network requests
                    val requestsBefore258 = totalRequests.get()
                    val p258Res = fetchPage(maxPage + 1).getOrThrow()
                    assertTrue(p258Res.rooms.isEmpty())
                    assertEquals(false, p258Res.hasMore)
                    assertEquals("Page 258 must issue 0 network requests", requestsBefore258, totalRequests.get())
                }
            }

            // 2) Controls on Page 257 (Popular AND Category):
            //    a) Genuine edges=[] + boolean hasNextPage=false -> returns Success([], hasMore=false) cleanly!
            //    b) Once genuine hasNextPage=false committed real END_SENTINEL on Page 257, a subsequent broken
            //       empty + missing pageInfo re-fetch honors authoritative CONFIRMED_END without throwing!
            //    c) Category genuine data.game == null (no pageInfo error) on Page 257 -> Success([], hasMore=false)!
            for (isCategory in listOf(false, true)) {
                var p257ControlMode = "genuine_empty_end"
                val client = OkHttpClient.Builder()
                    .addInterceptor(Interceptor { chain ->
                        val req = chain.request()
                        val vars = json.parseToJsonElement(readBody(req)).jsonObject["variables"]!!.jsonObject
                        val afterElem = vars["after"]
                        val afterCursor =
                            if (afterElem is JsonNull || afterElem == null) null else (afterElem as JsonPrimitive).content
                        val pageIdx = if (afterCursor == null) 1 else afterCursor.removePrefix("C").toInt() + 1
                        if (pageIdx < maxPage) {
                            jsonResponse(
                                req,
                                rawPageJson(
                                    isCategory = isCategory,
                                    edgesBody = edgeJson("ctrl_${pageIdx}", "C$pageIdx"),
                                    pageInfoJson = """{"hasNextPage":true}"""
                                )
                            )
                        } else {
                            when (p257ControlMode) {
                                "genuine_empty_end" -> jsonResponse(
                                    req,
                                    rawPageJson(
                                        isCategory = isCategory,
                                        edgesBody = "",
                                        pageInfoJson = """{"hasNextPage":false}"""
                                    )
                                )
                                "missing_page_info_after_committed_end" -> jsonResponse(
                                    req,
                                    rawPageJson(
                                        isCategory = isCategory,
                                        edgesBody = "",
                                        pageInfoJson = null
                                    )
                                )
                                "clean_null_game" -> jsonResponse(req, """{"data":{"game":null}}""")
                                else -> error("Unexpected p257ControlMode: $p257ControlMode")
                            }
                        }
                    })
                    .build()

                val extractor = TwitchExtractor(httpClient = client)
                suspend fun fetchPage(page: Int) =
                    if (isCategory) extractor.getCategoryRoomPage(category, page)
                    else extractor.getPopularRoomPage(page)

                for (p in 1 until maxPage) {
                    assertEquals(true, fetchPage(p).getOrThrow().hasMore)
                }

                val cleanEnd = fetchPage(maxPage).getOrThrow()
                assertTrue(cleanEnd.rooms.isEmpty())
                assertEquals(false, cleanEnd.hasMore)

                p257ControlMode = "missing_page_info_after_committed_end"
                val afterCommittedEnd = fetchPage(maxPage).getOrThrow()
                assertTrue(afterCommittedEnd.rooms.isEmpty())
                assertEquals(false, afterCommittedEnd.hasMore)

                if (isCategory) {
                    val freshNullGameClient = OkHttpClient.Builder()
                        .addInterceptor(Interceptor { chain ->
                            val req = chain.request()
                            val vars = json.parseToJsonElement(readBody(req)).jsonObject["variables"]!!.jsonObject
                            val afterElem = vars["after"]
                            val afterCursor =
                                if (afterElem is JsonNull || afterElem == null) null else (afterElem as JsonPrimitive).content
                            val pageIdx = if (afterCursor == null) 1 else afterCursor.removePrefix("C").toInt() + 1
                            if (pageIdx < maxPage) {
                                jsonResponse(
                                    req,
                                    rawPageJson(
                                        isCategory = true,
                                        edgesBody = edgeJson("ng_${pageIdx}", "C$pageIdx"),
                                        pageInfoJson = """{"hasNextPage":true}"""
                                    )
                                )
                            } else {
                                jsonResponse(req, """{"data":{"game":null}}""")
                            }
                        })
                        .build()
                    val ngExtractor = TwitchExtractor(httpClient = freshNullGameClient)
                    for (p in 1 until maxPage) {
                        assertEquals(true, ngExtractor.getCategoryRoomPage(category, p).getOrThrow().hasMore)
                    }
                    val ngRes = ngExtractor.getCategoryRoomPage(category, maxPage).getOrThrow()
                    assertTrue(ngRes.rooms.isEmpty())
                    assertEquals(false, ngRes.hasMore)
                }
            }
        }

    @Test
    fun resolvePlayableStream_expandsExtXDefineNameAndQueryParamInVariantUrisAndFlagsExternalAudio() = runBlocking {
        // 1) Exact Codex Round 22 #7 P2-4 Repro: #EXT-X-DEFINE:NAME="clip",VALUE="blue"
        //    with sole video variant URI /video.m3u8?clip={$clip} referencing required external audio.
        val defineNameExternalM3u8 = """
            #EXTM3U
            #EXT-X-DEFINE:NAME="clip",VALUE="blue"
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="aud",NAME="English",DEFAULT=YES,AUTOSELECT=YES,URI="/audio.m3u8?clip={${'$'}clip}"
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="audio_only",NAME="Audio Only",DEFAULT=NO,AUTOSELECT=NO,URI="/audio_only.m3u8?clip={${'$'}clip}"
            #EXT-X-STREAM-INF:BANDWIDTH=8000000,RESOLUTION=1920x1080,CODECS="avc1.64002A",FRAME-RATE=60.000,AUDIO="aud",STABLE-VARIANT-ID="1080p60",IVS-GROUPS="landscape",IVS-VARIANT-SOURCE="source"
            /video.m3u8?clip={${'$'}clip}
        """.trimIndent()

        // 2) #EXT-X-DEFINE:QUERYPARAM="clip" with Master URL ?clip=a+b (RFC 3986 literal '+' preserved)
        val defineQueryParamExternalM3u8 = """
            #EXTM3U
            #EXT-X-DEFINE:QUERYPARAM="clip"
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="aud",NAME="English",DEFAULT=YES,AUTOSELECT=YES,URI="/audio.m3u8?clip={${'$'}clip}"
            #EXT-X-STREAM-INF:BANDWIDTH=8000000,RESOLUTION=1920x1080,CODECS="avc1.64002A",FRAME-RATE=60.000,AUDIO="aud",STABLE-VARIANT-ID="1080p60",IVS-GROUPS="landscape",IVS-VARIANT-SOURCE="source"
            /video.m3u8?clip={${'$'}clip}
        """.trimIndent()

        // 3) Chained #EXT-X-DEFINE + unresolved higher-resolution variant MUST be skipped (never returned with literal {$missing})
        val defineChainedAndUnresolvedM3u8 = """
            #EXTM3U
            #EXT-X-DEFINE:NAME="base",VALUE="blue"
            #EXT-X-DEFINE:NAME="clip",VALUE="{${'$'}base}_hd"
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="aud",NAME="English",DEFAULT=YES,AUTOSELECT=YES,URI="/audio.m3u8?clip={${'$'}clip}"
            #EXT-X-STREAM-INF:BANDWIDTH=15000000,RESOLUTION=3840x2160,CODECS="avc1.640033",FRAME-RATE=60.000,AUDIO="aud",STABLE-VARIANT-ID="2160p60",IVS-GROUPS="landscape",IVS-VARIANT-SOURCE="source"
            /video_4k.m3u8?clip={${'$'}missing}
            #EXT-X-STREAM-INF:BANDWIDTH=8000000,RESOLUTION=1920x1080,CODECS="avc1.64002A",FRAME-RATE=60.000,AUDIO="aud",STABLE-VARIANT-ID="1080p60",IVS-GROUPS="landscape",IVS-VARIANT-SOURCE="source"
            /video.m3u8?clip={${'$'}clip}
        """.trimIndent()

        // 4) Muxed control with #EXT-X-DEFINE:NAME="clip",VALUE="blue" (no external audio)
        val defineNameMuxedControlM3u8 = """
            #EXTM3U
            #EXT-X-DEFINE:NAME="clip",VALUE="blue"
            #EXT-X-STREAM-INF:BANDWIDTH=8000000,RESOLUTION=1920x1080,CODECS="avc1.64002A,mp4a.40.2",FRAME-RATE=60.000,STABLE-VARIANT-ID="1080p60",IVS-GROUPS="landscape",IVS-VARIANT-SOURCE="source"
            /video.m3u8?clip={${'$'}clip}
        """.trimIndent()

        var activeM3u8 = defineNameExternalM3u8
        var effectiveMasterUrlOverride: String? = null
        val client = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                val req = chain.request()
                if (req.url.host == "usher.ttvnw.net") {
                    val effectiveReq = effectiveMasterUrlOverride?.let { target ->
                        req.newBuilder().url(target).build()
                    } ?: req
                    return@Interceptor Response.Builder()
                        .request(effectiveReq)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body(activeM3u8.toResponseBody("application/vnd.apple.mpegurl".toMediaType()))
                        .build()
                }
                val tokVal = """{"channel":"definetest","authorization":{"forbidden":false,"reason":""},"geoblock_reason":"","private":{"allowed_to_view":true}}"""
                val escapedVal = tokVal.replace("\"", "\\\"")
                jsonResponse(
                    req,
                    """{"data":{"streamPlaybackAccessToken":{"value":"$escapedVal","signature":"sig_ok"}}}"""
                )
            })
            .build()

        val extractor = TwitchExtractor(httpClient = client)

        // Case 1: NAME/VALUE expansion on variant URI + external audio detection
        val nameExternal = extractor.resolvePlayableStream("definetest").getOrThrow()
        assertEquals("https://usher.ttvnw.net/video.m3u8?clip=blue", nameExternal.url)
        assertEquals("https://usher.ttvnw.net/video.m3u8?clip=blue", nameExternal.candidateUrls.single().url)
        assertFalse(nameExternal.url.contains("{\$"))
        assertTrue(
            "PlayableStream must flag external demuxed audio after expanding #EXT-X-DEFINE NAME/VALUE",
            nameExternal.hasExternalDemuxedAudio
        )
        assertTrue(
            "StreamCandidateUrl must flag external demuxed audio after expanding #EXT-X-DEFINE NAME/VALUE",
            nameExternal.candidateUrls.single().hasExternalDemuxedAudio
        )

        // Standalone audio_only #EXT-X-MEDIA URI also expands {$clip} cleanly
        val audioOnly = extractor.resolvePlayableStream("definetest", preferredQualityId = "audio_only").getOrThrow()
        assertEquals("https://usher.ttvnw.net/audio_only.m3u8?clip=blue", audioOnly.url)
        assertEquals("https://usher.ttvnw.net/audio_only.m3u8?clip=blue", audioOnly.candidateUrls.single().url)
        assertFalse(audioOnly.hasExternalDemuxedAudio)
        assertFalse(audioOnly.candidateUrls.single().hasExternalDemuxedAudio)

        // Case 2: QUERYPARAM="clip" with ?clip=a+b preserves literal '+' in expanded URI and flags external audio
        activeM3u8 = defineQueryParamExternalM3u8
        effectiveMasterUrlOverride = "https://usher.ttvnw.net/api/v2/channel/hls/definetest.m3u8?clip=a+b"
        val queryParamExternal = extractor.resolvePlayableStream("definetest").getOrThrow()
        assertEquals("https://usher.ttvnw.net/video.m3u8?clip=a+b", queryParamExternal.url)
        assertEquals("https://usher.ttvnw.net/video.m3u8?clip=a+b", queryParamExternal.candidateUrls.single().url)
        assertFalse(queryParamExternal.url.contains("{\$"))
        assertTrue(
            "PlayableStream must flag external demuxed audio after expanding QUERYPARAM ?clip=a+b",
            queryParamExternal.hasExternalDemuxedAudio
        )
        assertTrue(
            "StreamCandidateUrl must flag external demuxed audio after expanding QUERYPARAM ?clip=a+b",
            queryParamExternal.candidateUrls.single().hasExternalDemuxedAudio
        )

        // Case 3: Chained #EXT-X-DEFINE expansion & unresolved 4K variant skipped cleanly
        activeM3u8 = defineChainedAndUnresolvedM3u8
        effectiveMasterUrlOverride = null
        val chainedExternal = extractor.resolvePlayableStream("definetest").getOrThrow()
        assertEquals("https://usher.ttvnw.net/video.m3u8?clip=blue_hd", chainedExternal.url)
        assertEquals("https://usher.ttvnw.net/video.m3u8?clip=blue_hd", chainedExternal.candidateUrls.single().url)
        assertEquals(1, chainedExternal.qualities.size)
        assertTrue(chainedExternal.hasExternalDemuxedAudio)
        assertTrue(chainedExternal.candidateUrls.single().hasExternalDemuxedAudio)

        // Case 4: Muxed control expands URI cleanly and keeps hasExternalDemuxedAudio == false
        activeM3u8 = defineNameMuxedControlM3u8
        val muxedControl = extractor.resolvePlayableStream("definetest").getOrThrow()
        assertEquals("https://usher.ttvnw.net/video.m3u8?clip=blue", muxedControl.url)
        assertEquals("https://usher.ttvnw.net/video.m3u8?clip=blue", muxedControl.candidateUrls.single().url)
        assertFalse(muxedControl.hasExternalDemuxedAudio)
        assertFalse(muxedControl.candidateUrls.single().hasExternalDemuxedAudio)
    }

    @Test
    fun pagination_treatsLiteralEndOfFeedCursorAsOpaqueCursorAcrossPopularCategoryCachedAndColdWalk() = runBlocking {
        val literalSentinelLikeCursor = "__END_OF_FEED__"
        val category = LiveCategory(
            platform = Platform.TWITCH,
            id = "valorant",
            parentId = "twitch_top",
            name = "VALORANT",
            parentName = "热门品类"
        )

        fun edgeJson(login: String, cursor: String): String =
            """{"cursor":"$cursor","node":{"id":"id_$login","title":"Stream $login","type":"live","viewersCount":100,"previewImageURL":"","broadcaster":{"id":"b_$login","login":"$login","displayName":"$login","profileImageURL":""},"game":{"id":"516575","slug":"valorant","name":"VALORANT","displayName":"VALORANT"}}}"""

        fun pageJson(isCategory: Boolean, edgesBody: String, hasNextPage: Boolean): String {
            val streamsObj = """{"pageInfo":{"hasNextPage":$hasNextPage},"edges":[$edgesBody]}"""
            return if (isCategory) {
                """{"data":{"game":{"id":"516575","slug":"valorant","displayName":"VALORANT","streams":$streamsObj}}}"""
            } else {
                """{"data":{"streams":$streamsObj}}"""
            }
        }

        // 1) Exact Codex Round 22 #17 P2-8 Repro (BOTH Popular AND Category):
        //    Page 1 returns rooms + hasNextPage=true + literal opaque cursor "__END_OF_FEED__".
        //    Page 2 MUST issue an actual GraphQL HTTP request with after="__END_OF_FEED__" and return Page 2 rooms!
        //    Page 3 issues HTTP request with after="cur_p2" and commits genuine EndOfFeed (hasNextPage=false).
        //    Page 4 short-circuits with 0 HTTP requests!
        for (isCategory in listOf(false, true)) {
            val observedCursors = CopyOnWriteArrayList<String>()
            val client = OkHttpClient.Builder()
                .addInterceptor(Interceptor { chain ->
                    val req = chain.request()
                    val vars = json.parseToJsonElement(readBody(req)).jsonObject["variables"]!!.jsonObject
                    val afterElem = vars["after"]
                    val afterCursor =
                        if (afterElem is JsonNull || afterElem == null) null else (afterElem as JsonPrimitive).content
                    observedCursors.add(afterCursor ?: "NULL")
                    when (afterCursor) {
                        null -> jsonResponse(
                            req,
                            pageJson(
                                isCategory = isCategory,
                                edgesBody = edgeJson("p1_room", literalSentinelLikeCursor),
                                hasNextPage = true
                            )
                        )
                        literalSentinelLikeCursor -> jsonResponse(
                            req,
                            pageJson(
                                isCategory = isCategory,
                                edgesBody = edgeJson("p2_room", "cur_p2"),
                                hasNextPage = true
                            )
                        )
                        "cur_p2" -> jsonResponse(
                            req,
                            pageJson(
                                isCategory = isCategory,
                                edgesBody = edgeJson("p3_room", "cur_p3_end"),
                                hasNextPage = false
                            )
                        )
                        else -> error("Unexpected cursor: $afterCursor")
                    }
                })
                .build()

            val extractor = TwitchExtractor(httpClient = client)
            suspend fun fetchPage(page: Int) =
                if (isCategory) extractor.getCategoryRoomPage(category, page)
                else extractor.getPopularRoomPage(page)

            val p1 = fetchPage(1).getOrThrow()
            assertEquals(listOf("p1_room"), p1.rooms.map { it.roomId })
            assertEquals("Page 1 with literal '__END_OF_FEED__' cursor must report hasMore=true (isCategory=$isCategory)", true, p1.hasMore)
            if (!isCategory) {
                assertTrue("supportsPopularPage(2) must be true for opaque '__END_OF_FEED__' cursor", extractor.supportsPopularPage(2))
                assertTrue("supportsPopularPage(3) must be true for opaque '__END_OF_FEED__' cursor", extractor.supportsPopularPage(3))
            }

            // Page 2 MUST execute a real HTTP request with after="__END_OF_FEED__" (NOT 0 HTTP requests!)
            val p2 = fetchPage(2).getOrThrow()
            assertEquals(listOf("p2_room"), p2.rooms.map { it.roomId })
            assertEquals(true, p2.hasMore)
            assertEquals(listOf("NULL", literalSentinelLikeCursor), observedCursors.toList())

            // Page 3 commits genuine hasNextPage=false -> EndOfFeed
            val p3 = fetchPage(3).getOrThrow()
            assertEquals(listOf("p3_room"), p3.rooms.map { it.roomId })
            assertEquals(false, p3.hasMore)
            assertEquals(listOf("NULL", literalSentinelLikeCursor, "cur_p2"), observedCursors.toList())

            // Page 4 short-circuits via genuine EndOfFeed with 0 additional HTTP requests
            if (!isCategory) {
                assertFalse("supportsPopularPage(4) must be false after genuine hasNextPage=false", extractor.supportsPopularPage(4))
            }
            val p4 = fetchPage(4).getOrThrow()
            assertTrue(p4.rooms.isEmpty())
            assertEquals(false, p4.hasMore)
            assertEquals(3, observedCursors.size)
        }

        // 2) ColdWalk across literal "__END_OF_FEED__" cursor (BOTH from cached Page 1 AND from cold cache -> Page 3)
        for (isCategory in listOf(false, true)) {
            for (warmPage1First in listOf(true, false)) {
                val observedCursors = CopyOnWriteArrayList<String>()
                val client = OkHttpClient.Builder()
                    .addInterceptor(Interceptor { chain ->
                        val req = chain.request()
                        val vars = json.parseToJsonElement(readBody(req)).jsonObject["variables"]!!.jsonObject
                        val afterElem = vars["after"]
                        val afterCursor =
                            if (afterElem is JsonNull || afterElem == null) null else (afterElem as JsonPrimitive).content
                        observedCursors.add(afterCursor ?: "NULL")
                        when (afterCursor) {
                            null -> jsonResponse(
                                req,
                                pageJson(
                                    isCategory = isCategory,
                                    edgesBody = edgeJson("cw1_room", literalSentinelLikeCursor),
                                    hasNextPage = true
                                )
                            )
                            literalSentinelLikeCursor -> jsonResponse(
                                req,
                                pageJson(
                                    isCategory = isCategory,
                                    edgesBody = edgeJson("cw2_room", "cw_cur_p2"),
                                    hasNextPage = true
                                )
                            )
                            "cw_cur_p2" -> jsonResponse(
                                req,
                                pageJson(
                                    isCategory = isCategory,
                                    edgesBody = edgeJson("cw3_room", "cw_cur_p3"),
                                    hasNextPage = false
                                )
                            )
                            else -> error("Unexpected ColdWalk cursor: $afterCursor")
                        }
                    })
                    .build()

                val extractor = TwitchExtractor(httpClient = client)
                suspend fun fetchPage(page: Int) =
                    if (isCategory) extractor.getCategoryRoomPage(category, page)
                    else extractor.getPopularRoomPage(page)

                if (warmPage1First) {
                    val p1 = fetchPage(1).getOrThrow()
                    assertEquals(true, p1.hasMore)
                }

                // Jump straight to Page 3: ColdWalk must walk Page 2 with after="__END_OF_FEED__" then Page 3 with "cw_cur_p2"
                val p3 = fetchPage(3).getOrThrow()
                assertEquals(listOf("cw3_room"), p3.rooms.map { it.roomId })
                assertEquals(false, p3.hasMore)
                assertEquals(
                    "ColdWalk (isCategory=$isCategory, warmPage1First=$warmPage1First) must traverse '__END_OF_FEED__' verbatim",
                    listOf("NULL", literalSentinelLikeCursor, "cw_cur_p2"),
                    observedCursors.toList()
                )
            }
        }

        // 3) Cyclic detection still rejects "__END_OF_FEED__" -> "__END_OF_FEED__" loop, while genuine hasNextPage=false
        //    on Page 1 still commits real EndOfFeed with 0 requests on Page 2.
        val cycleClient = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                val req = chain.request()
                val vars = json.parseToJsonElement(readBody(req)).jsonObject["variables"]!!.jsonObject
                val afterElem = vars["after"]
                val afterCursor =
                    if (afterElem is JsonNull || afterElem == null) null else (afterElem as JsonPrimitive).content
                val roomId = if (afterCursor == null) "cyc_p1" else "cyc_p2"
                jsonResponse(
                    req,
                    pageJson(
                        isCategory = false,
                        edgesBody = edgeJson(roomId, literalSentinelLikeCursor),
                        hasNextPage = true
                    )
                )
            })
            .build()
        val cycleExtractor = TwitchExtractor(httpClient = cycleClient)
        assertEquals(true, cycleExtractor.getPopularRoomPage(1).getOrThrow().hasMore)
        val cycleResult = cycleExtractor.getPopularRoomPage(2)
        assertTrue(
            "Repeating '__END_OF_FEED__' as Page 2 nextCursor must still trigger cyclic cursor IOException",
            cycleResult.exceptionOrNull() is IOException
        )

        val genuineEndRequests = AtomicInteger(0)
        val genuineEndClient = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                genuineEndRequests.incrementAndGet()
                val req = chain.request()
                jsonResponse(
                    req,
                    pageJson(
                        isCategory = false,
                        edgesBody = edgeJson("only_room", literalSentinelLikeCursor),
                        hasNextPage = false
                    )
                )
            })
            .build()
        val genuineEndExtractor = TwitchExtractor(httpClient = genuineEndClient)
        val endP1 = genuineEndExtractor.getPopularRoomPage(1).getOrThrow()
        assertEquals(listOf("only_room"), endP1.rooms.map { it.roomId })
        assertEquals(false, endP1.hasMore)
        assertFalse(genuineEndExtractor.supportsPopularPage(2))
        val endP2 = genuineEndExtractor.getPopularRoomPage(2).getOrThrow()
        assertTrue(endP2.rooms.isEmpty())
        assertEquals(false, endP2.hasMore)
        assertEquals("Genuine hasNextPage=false must still short-circuit Page 2 with 0 extra HTTP calls", 1, genuineEndRequests.get())
    }

    // -------------------------------------------------------------------------
    // Local HTTP & RFC 6455 WebSocket Test Helpers
    // -------------------------------------------------------------------------

    private fun readBody(req: Request): String {
        val buf = Buffer()
        req.body?.writeTo(buf)
        return buf.readUtf8()
    }

    private fun jsonResponse(req: Request, body: String, code: Int = 200): Response =
        Response.Builder()
            .request(req)
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message(if (code == 200) "OK" else "Error")
            .body(body.toResponseBody("application/json; charset=utf-8".toMediaType()))
            .build()

    private fun performWsServerHandshake(input: InputStream, output: OutputStream) {
        val reader = BufferedReader(InputStreamReader(input, StandardCharsets.US_ASCII))
        var wsKey = ""
        while (true) {
            val line = reader.readLine() ?: throw EOFException("EOF during WS HTTP upgrade")
            if (line.isEmpty()) break
            if (line.startsWith("Sec-WebSocket-Key:", ignoreCase = true)) {
                wsKey = line.substringAfter(':').trim()
            }
        }
        val acceptSha1 = MessageDigest.getInstance("SHA-1").digest(
            "${wsKey}258EAFA5-E914-47DA-95CA-C5AB0DC85B11".toByteArray(StandardCharsets.US_ASCII)
        )
        val acceptB64 = Base64.getEncoder().encodeToString(acceptSha1)
        val resp = "HTTP/1.1 101 Switching Protocols\r\n" +
            "Upgrade: websocket\r\n" +
            "Connection: Upgrade\r\n" +
            "Sec-WebSocket-Accept: $acceptB64\r\n\r\n"
        output.write(resp.toByteArray(StandardCharsets.US_ASCII))
        output.flush()
    }

    private fun readClientTextFrame(input: InputStream): String? {
        val b0 = input.read()
        if (b0 < 0) return null
        val opcode = b0 and 0x0F
        if (opcode == 0x8) return null // CLOSE frame
        val b1 = input.read()
        if (b1 < 0) return null
        val masked = (b1 and 0x80) != 0
        var length = b1 and 0x7F
        if (length == 126) {
            length = ((input.read() and 0xFF) shl 8) or (input.read() and 0xFF)
        } else if (length == 127) {
            var len64 = 0L
            repeat(8) { len64 = (len64 shl 8) or (input.read().toLong() and 0xFFL) }
            length = len64.toInt()
        }
        val maskKey = if (masked) ByteArray(4) { input.read().toByte() } else null
        val payload = ByteArray(length)
        var offset = 0
        while (offset < length) {
            val r = input.read(payload, offset, length - offset)
            if (r < 0) return null
            offset += r
        }
        if (maskKey != null) {
            for (i in payload.indices) {
                payload[i] = (payload[i].toInt() xor maskKey[i % 4].toInt()).toByte()
            }
        }
        return if (opcode == 0x1) String(payload, StandardCharsets.UTF_8) else ""
    }

    private fun writeServerTextFrame(output: OutputStream, text: String) {
        val bytes = text.toByteArray(StandardCharsets.UTF_8)
        output.write(0x81) // FIN + TEXT
        when {
            bytes.size < 126 -> output.write(bytes.size)
            bytes.size <= 0xFFFF -> {
                output.write(126)
                output.write((bytes.size ushr 8) and 0xFF)
                output.write(bytes.size and 0xFF)
            }
            else -> error("Frame too large for test helper")
        }
        output.write(bytes)
        output.flush()
    }
}
