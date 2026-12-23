package io.github.kasuganobot.stream.platform.kick

import io.github.kasuganobot.stream.core.model.DanmakuEvent
import io.github.kasuganobot.stream.core.model.DanmakuMessage
import io.github.kasuganobot.stream.core.model.LiveCategory
import io.github.kasuganobot.stream.core.model.LiveRoom
import io.github.kasuganobot.stream.core.model.LiveStatus
import io.github.kasuganobot.stream.core.model.Platform
import io.github.kasuganobot.stream.core.model.StreamFormat
import io.github.kasuganobot.stream.core.network.NetworkClientFactory
import io.github.kasuganobot.stream.core.platform.LivePlatformExtractor
import io.github.kasuganobot.stream.core.platform.QrLoginCapable
import io.github.kasuganobot.stream.core.platform.RoomUnavailableException
import java.io.IOException
import java.util.Collections
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.Buffer
import okio.ByteString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class KickUnitTest {

    @Before
    fun setUp() {
        KickExtractor.invalidateCachedPusherCredentials()
    }

    // =========================================================================
    // 1. Popular Rooms Dual-Channel & Unpadded Base64Url Cursor
    // =========================================================================

    @Test
    fun `getPopularRooms uses web api v1 livestreams with Base64Url cursor and falls back to stream livestreams all`() =
        runBlocking {
            assertEquals("eyJvIjoyNH0", KickJson.encodePopularCursor(page = 2, limit = 24))
            assertEquals("eyJvIjo0OH0", KickJson.encodePopularCursor(page = 3, limit = 24))

            val failPrimary = AtomicBoolean(false)
            val capturedUrls = Collections.synchronizedList(ArrayList<String>())

            val mockClient = OkHttpClient.Builder()
                .addInterceptor(Interceptor { chain ->
                    val req = chain.request()
                    capturedUrls.add(req.url.toString())
                    assertEquals(NetworkClientFactory.DESKTOP_CHROME_UA, req.header("User-Agent"))
                    assertEquals("application/json", req.header("Accept"))
                    assertEquals("https://kick.com", req.header("Origin"))
                    assertEquals("https://kick.com/", req.header("Referer"))

                    when {
                        req.url.host == "web.kick.com" && req.url.encodedPath == "/api/v1/livestreams" -> {
                            if (failPrimary.get()) {
                                return@Interceptor jsonResponse(req, """{"message":"Service Unavailable"}""", code = 503)
                            }
                            val after = req.url.queryParameter("after")
                            if (after == null) {
                                jsonResponse(
                                    req,
                                    """
                                    {
                                      "data": {
                                        "livestreams": [
                                          {
                                            "id": "01a275e8-uuid",
                                            "title": "SUBATHON DAY 5",
                                            "viewer_count": 48210,
                                            "thumbnail": { "src": "https://web.kick.com/api/v1/channels/668/thumbnail.jpeg?height=720" },
                                            "channel": {
                                              "id": 668,
                                              "slug": "xQc",
                                              "username": "xQc",
                                              "profile_pic": "https://files.kick.com/images/user/676/avatar.webp"
                                            },
                                            "category": { "id": 15, "name": "Just Chatting", "slug": "just-chatting" }
                                          }
                                        ]
                                      }
                                    }
                                    """.trimIndent()
                                )
                            } else {
                                assertEquals("eyJvIjoyNH0", after)
                                jsonResponse(
                                    req,
                                    """
                                    {
                                      "data": {
                                        "livestreams": [
                                          {
                                            "id": "01a275e9-uuid",
                                            "title": "CS2 Major Watchparty",
                                            "viewer_count": 12900,
                                            "thumbnail": null,
                                            "channel": {
                                              "id": 991122,
                                              "slug": "Trainwreckstv",
                                              "username": "Trainwreckstv",
                                              "profile_picture": "https://files.kick.com/images/user/991122/avatar2.webp"
                                            },
                                            "category": { "id": 22, "name": "Counter-Strike 2", "slug": "counter-strike-2" }
                                          }
                                        ]
                                      }
                                    }
                                    """.trimIndent()
                                )
                            }
                        }

                        req.url.host == "kick.com" && req.url.encodedPath == "/stream/livestreams/all" -> {
                            assertEquals("2", req.url.queryParameter("page"))
                            assertEquals("24", req.url.queryParameter("limit"))
                            assertEquals("desc", req.url.queryParameter("sort"))
                            jsonResponse(
                                req,
                                """
                                {
                                  "current_page": 2,
                                  "data": [
                                    {
                                      "id": 143786746,
                                      "slug": "c644dc7d-broadcast-session-slug-not-channel",
                                      "channel_id": 26869410,
                                      "session_title": "Fallback Channel Stream",
                                      "is_live": true,
                                      "viewer_count": 34037,
                                      "categories": [{ "id": 15, "name": "Just Chatting", "slug": "just-chatting" }],
                                      "channel": {
                                        "id": 26869410,
                                        "slug": "Absi",
                                        "user": {
                                          "username": "Absi",
                                          "profilepic": "https://files.kick.com/images/user/27894320/fallback.webp"
                                        }
                                      }
                                    }
                                  ]
                                }
                                """.trimIndent()
                            )
                        }

                        else -> jsonResponse(req, "{}", code = 404)
                    }
                })
                .build()

            val extractor = KickExtractor(httpClient = mockClient)
            val asBaseExtractor: LivePlatformExtractor = extractor
            assertFalse("KickExtractor is 100% login-free and must NOT implement QrLoginCapable", asBaseExtractor is QrLoginCapable)
            assertFalse(Platform.KICK.supportsAccountLogin)
            assertEquals(Platform.KICK, extractor.platform)

            // Page 1 via primary channel
            val page1 = extractor.getPopularRooms(1).getOrThrow()
            assertEquals(1, page1.size)
            assertEquals("xqc", page1[0].roomId)
            assertEquals("668", page1[0].realRoomId)
            assertEquals("SUBATHON DAY 5", page1[0].title)
            assertEquals("xQc", page1[0].streamerName)
            assertEquals("Just Chatting", page1[0].areaName)
            assertEquals(48_210L, page1[0].viewerCount)
            assertEquals("https://files.kick.com/images/user/676/avatar.webp", page1[0].streamerAvatar)

            // Page 2 via primary channel with `&after=eyJvIjoyNH0`
            val page2 = extractor.getPopularRooms(2).getOrThrow()
            assertEquals(1, page2.size)
            assertEquals("trainwreckstv", page2[0].roomId)
            assertEquals("991122", page2[0].realRoomId)
            assertEquals(
                "https://web.kick.com/api/v1/channels/991122/thumbnail.jpeg?height=720",
                page2[0].coverUrl
            )
            assertTrue(capturedUrls.any { it.contains("after=eyJvIjoyNH0") })

            // Primary fails -> automatic fallback to /stream/livestreams/all
            failPrimary.set(true)
            val fallbackPage2 = extractor.getPopularRooms(2).getOrThrow()
            assertEquals(1, fallbackPage2.size)
            assertEquals("absi", fallbackPage2[0].roomId) // Must use channel.slug, never broadcast session slug!
            assertEquals("26869410", fallbackPage2[0].realRoomId)
            assertEquals("Fallback Channel Stream", fallbackPage2[0].title)
            assertEquals("https://files.kick.com/images/user/27894320/fallback.webp", fallbackPage2[0].streamerAvatar)
        }

    // =========================================================================
    // 2. Two-Level Categories Assembly, 10-Min Cache & Category Rooms Routing
    // =========================================================================

    @Test
    fun `getCategories groups Top 64 subcategories under 6 parents inserts parent All child caches 10m and routes getCategoryRooms`() =
        runBlocking {
            var nowMs = 1_800_000_000_000L
            val categoriesApiCalls = AtomicInteger(0)
            val capturedCategoryRoomQueries = Collections.synchronizedList(ArrayList<String>())

            // Build 40 page-1 subcategories + 35 page-2 subcategories (75 total -> must cap at Top 64)
            val subPage1Items = (1..40).joinToString(",") { idx ->
                val catId = if (idx % 2 == 1) 1 else 2
                val bannerField = if (idx % 2 == 1) {
                    """"url":"https://files.kick.com/sub/$idx/banner.webp""""
                } else {
                    """"src":"https://files.kick.com/sub/$idx/banner_src.webp""""
                }
                """{"id":$idx,"category_id":$catId,"name":"Sub $idx","slug":"sub-$idx","banner":{$bannerField}}"""
            }
            val subPage2Items = (41..75).joinToString(",") { idx ->
                val catId = ((idx - 1) % 6) + 1
                """{"id":$idx,"category_id":$catId,"name":"Sub $idx","slug":"sub-$idx","banner":{"url":"https://files.kick.com/sub/$idx/banner.webp"}}"""
            }

            val mockClient = OkHttpClient.Builder()
                .addInterceptor(Interceptor { chain ->
                    val req = chain.request()
                    when (req.url.encodedPath) {
                        "/api/v1/categories" -> {
                            categoriesApiCalls.incrementAndGet()
                            jsonResponse(
                                req,
                                """
                                [
                                  {"id":1,"name":"Games","slug":"games"},
                                  {"id":2,"name":"IRL","slug":"irl"},
                                  {"id":3,"name":"Music","slug":"music"},
                                  {"id":4,"name":"Gambling","slug":"gambling"},
                                  {"id":5,"name":"Creative","slug":"creative"},
                                  {"id":6,"name":"Alternative","slug":"alternative"}
                                ]
                                """.trimIndent()
                            )
                        }
                        "/api/v1/subcategories" -> {
                            when (req.url.queryParameter("page")) {
                                "1" -> jsonResponse(req, """{"current_page":1,"data":[$subPage1Items]}""")
                                "2" -> jsonResponse(req, """{"current_page":2,"data":[$subPage2Items]}""")
                                else -> jsonResponse(req, """{"data":[]}""")
                            }
                        }
                        "/stream/livestreams/all" -> {
                            capturedCategoryRoomQueries.add(req.url.encodedQuery.orEmpty())
                            jsonResponse(
                                req,
                                """{"data":[{"id":1,"channel_id":77,"session_title":"Cat Room","viewer_count":500,"channel":{"id":77,"slug":"gamer77","username":"Gamer77"}}]}"""
                            )
                        }
                        else -> jsonResponse(req, "{}", code = 404)
                    }
                })
                .build()

            val extractor = KickExtractor(httpClient = mockClient, clockMs = { nowMs })
            val groups = extractor.getCategories().getOrThrow()

            assertEquals(6, groups.size)
            assertEquals(1, categoriesApiCalls.get())

            // Every group must start with `parent:${parent.slug}` ("全部 ${parent.name}")
            for (group in groups) {
                val firstChild = group.children.first()
                assertEquals(Platform.KICK, firstChild.platform)
                assertEquals("parent:${group.id}", firstChild.id)
                assertEquals(group.id, firstChild.parentId)
                assertEquals("全部 ${group.name}", firstChild.name)
                assertEquals(group.name, firstChild.parentName)
            }

            // Total non-parent subcategories across all 6 groups must be capped at Top 64
            val allSubs = groups.flatMap { it.children.drop(1) }
            assertEquals(64, allSubs.size)
            val sub1 = allSubs.first { it.id == "sub-1" }
            assertEquals("https://files.kick.com/sub/1/banner.webp", sub1.iconUrl)
            val sub2 = allSubs.first { it.id == "sub-2" }
            assertEquals("https://files.kick.com/sub/2/banner_src.webp", sub2.iconUrl)

            // Within 10-minute TTL -> served from memory cache with zero network calls
            nowMs += 9 * 60 * 1000L
            assertEquals(6, extractor.getCategories().getOrThrow().size)
            assertEquals(1, categoriesApiCalls.get())

            // After 10-minute TTL -> refreshes from network
            nowMs += 2 * 60 * 1000L
            assertEquals(6, extractor.getCategories().getOrThrow().size)
            assertEquals(2, categoriesApiCalls.get())

            // clearMemoryCaches() forces refresh immediately
            extractor.clearMemoryCaches()
            assertEquals(6, extractor.getCategories().getOrThrow().size)
            assertEquals(3, categoriesApiCalls.get())

            // Routing for parent vs subcategory in getCategoryRooms
            val gamesAllCategory = groups.first { it.id == "games" }.children.first()
            val subCategory = LiveCategory(
                platform = Platform.KICK,
                id = "just-chatting",
                parentId = "irl",
                name = "Just Chatting",
                parentName = "IRL"
            )
            assertEquals(1, extractor.getCategoryRooms(gamesAllCategory, page = 1).getOrThrow().size)
            assertEquals(1, extractor.getCategoryRooms(subCategory, page = 2).getOrThrow().size)

            assertTrue(capturedCategoryRoomQueries[0].contains("category=games"))
            assertFalse(capturedCategoryRoomQueries[0].contains("subcategory="))
            assertTrue(capturedCategoryRoomQueries[1].contains("subcategory=just-chatting"))
            assertTrue(capturedCategoryRoomQueries[1].contains("page=2"))
        }

    // =========================================================================
    // 3. Enriched Search Deduplication, 4 Avatar Field Variants & Fallback
    // =========================================================================

    @Test
    fun `searchRooms returns empty on page greater than 1 deduplicates enriched results supports 4 avatar keys and falls back`() =
        runBlocking {
            val failEnriched = AtomicBoolean(false)
            val httpCalls = AtomicInteger(0)

            val mockClient = OkHttpClient.Builder()
                .addInterceptor(Interceptor { chain ->
                    val req = chain.request()
                    httpCalls.incrementAndGet()
                    when {
                        req.url.host == "search.kick.com" && req.url.encodedPath == "/api/v1/search/enriched" -> {
                            assertEquals("web", req.header("x-app-platform"))
                            if (failEnriched.get()) {
                                return@Interceptor jsonResponse(req, """{"error":"down"}""", code = 502)
                            }
                            jsonResponse(
                                req,
                                """
                                {
                                  "data": {
                                    "livestreams": [
                                      {
                                        "id": "ls-1",
                                        "title": "LIVE FROM ENRICHED LIVESTREAMS",
                                        "viewer_count": 21500,
                                        "category": { "name": "Grand Theft Auto V" },
                                        "thumbnail": { "src": "https://web.kick.com/api/v1/channels/101/thumbnail.jpeg?height=720" },
                                        "channel": {
                                          "id": 101,
                                          "slug": "StreamerOne",
                                          "username": "StreamerOne",
                                          "profile_pic": "https://files.kick.com/avatars/1_profile_pic.webp"
                                        }
                                      }
                                    ],
                                    "channels": [
                                      {
                                        "id": 101,
                                        "slug": "streamerone",
                                        "username": "StreamerOne",
                                        "is_live": true,
                                        "profile_picture": "https://files.kick.com/avatars/duplicate_should_dedup.webp"
                                      },
                                      {
                                        "id": 202,
                                        "slug": "StreamerTwo",
                                        "username": "StreamerTwo",
                                        "is_live": true,
                                        "profile_picture": "https://files.kick.com/avatars/2_profile_picture.webp"
                                      },
                                      {
                                        "id": 303,
                                        "slug": "StreamerThree",
                                        "username": "StreamerThree",
                                        "is_live": false,
                                        "profilePic": "https://files.kick.com/avatars/3_profilePic.webp"
                                      },
                                      {
                                        "id": 404,
                                        "slug": "StreamerFour",
                                        "username": "StreamerFour",
                                        "is_live": false,
                                        "user": {
                                          "profilepic": "https://files.kick.com/avatars/4_profilepic.webp"
                                        }
                                      }
                                    ]
                                  }
                                }
                                """.trimIndent()
                            )
                        }

                        req.url.host == "kick.com" && req.url.encodedPath == "/api/search" -> {
                            assertEquals("xqc", req.url.queryParameter("searched_word"))
                            jsonResponse(
                                req,
                                """
                                {
                                  "channels": [
                                    {
                                      "id": 668,
                                      "slug": "xQc",
                                      "isLive": true,
                                      "user": {
                                        "username": "xQc",
                                        "profilePic": "https://files.kick.com/avatars/xqc_fallback.webp"
                                      }
                                    }
                                  ]
                                }
                                """.trimIndent()
                            )
                        }

                        else -> jsonResponse(req, "{}", code = 404)
                    }
                })
                .build()

            val extractor = KickExtractor(httpClient = mockClient)

            // Page > 1 must short-circuit to emptyList() without any HTTP call
            val page2 = extractor.searchRooms("xqc", page = 2).getOrThrow()
            assertTrue(page2.isEmpty())
            assertEquals(0, httpCalls.get())

            // Page 1 enriched search with slug deduplication & all 4 avatar field variants
            val results = extractor.searchRooms("streamer", page = 1).getOrThrow()
            assertEquals(4, results.size)

            assertEquals("streamerone", results[0].roomId)
            assertEquals(LiveStatus.LIVE, results[0].status)
            assertEquals("LIVE FROM ENRICHED LIVESTREAMS", results[0].title)
            assertEquals(21_500L, results[0].viewerCount)
            assertEquals("https://files.kick.com/avatars/1_profile_pic.webp", results[0].streamerAvatar)

            assertEquals("streamertwo", results[1].roomId)
            assertEquals(LiveStatus.LIVE, results[1].status)
            assertEquals(
                "https://web.kick.com/api/v1/channels/202/thumbnail.jpeg?height=720",
                results[1].coverUrl
            )
            assertEquals("https://files.kick.com/avatars/2_profile_picture.webp", results[1].streamerAvatar)

            assertEquals("streamerthree", results[2].roomId)
            assertEquals(LiveStatus.OFFLINE, results[2].status)
            assertEquals("https://files.kick.com/avatars/3_profilePic.webp", results[2].streamerAvatar)

            assertEquals("streamerfour", results[3].roomId)
            assertEquals(LiveStatus.OFFLINE, results[3].status)
            assertEquals("https://files.kick.com/avatars/4_profilepic.webp", results[3].streamerAvatar)

            // Fallback to /api/search?searched_word=...
            failEnriched.set(true)
            val fallbackResults = extractor.searchRooms("xqc", page = 1).getOrThrow()
            assertEquals(1, fallbackResults.size)
            assertEquals("xqc", fallbackResults[0].roomId)
            assertEquals(LiveStatus.LIVE, fallbackResults[0].status)
            assertEquals("https://web.kick.com/api/v1/channels/668/thumbnail.jpeg?height=720", fallbackResults[0].coverUrl)
            assertEquals("https://files.kick.com/avatars/xqc_fallback.webp", fallbackResults[0].streamerAvatar)
        }

    // =========================================================================
    // 4. Room Detail (_ -> - 404 Retry, chatroom.id != channel.id, Thumbnail Fallback)
    // =========================================================================

    @Test
    fun `getRoomDetail normalizes URLs retries underscore to hyphen on 404 separates chatroomId from channelId and falls back thumbnail`() =
        runBlocking {
            val requestedPaths = Collections.synchronizedList(ArrayList<String>())

            val mockClient = OkHttpClient.Builder()
                .addInterceptor(Interceptor { chain ->
                    val req = chain.request()
                    requestedPaths.add(req.url.encodedPath)
                    when (req.url.encodedPath) {
                        "/api/v2/channels/adin_ross" -> {
                            jsonResponse(req, """{"message":"Not Found"}""", code = 404)
                        }
                        "/api/v2/channels/adin-ross" -> {
                            jsonResponse(
                                req,
                                """
                                {
                                  "id": 70707,
                                  "slug": "adin-ross",
                                  "user": {
                                    "username": "AdinRoss",
                                    "bio": "Welcome to Kick!",
                                    "profile_pic": "https://files.kick.com/images/user/70707/avatar.webp"
                                  },
                                  "chatroom": {
                                    "id": 989898,
                                    "channel_id": 70707
                                  },
                                  "livestream": {
                                    "id": 555111,
                                    "session_title": "IRL STREAM IN MIAMI",
                                    "is_live": true,
                                    "viewer_count": 64200,
                                    "thumbnail": null,
                                    "categories": [{ "name": "IRL" }]
                                  }
                                }
                                """.trimIndent()
                            )
                        }
                        else -> jsonResponse(req, "{}", code = 404)
                    }
                })
                .build()

            val extractor = KickExtractor(httpClient = mockClient)
            val detail = extractor.getRoomDetail("https://kick.com/Adin_Ross?ref=share").getOrThrow()

            assertEquals(
                listOf("/api/v2/channels/adin_ross", "/api/v2/channels/adin-ross"),
                requestedPaths
            )
            assertEquals("adin-ross", detail.roomId)
            assertEquals("70707", detail.realRoomId)
            assertEquals("AdinRoss", detail.streamerName)
            assertEquals("IRL STREAM IN MIAMI", detail.title)
            assertEquals("IRL", detail.areaName)
            assertEquals(64_200L, detail.viewerCount)
            assertEquals(LiveStatus.LIVE, detail.status)
            assertEquals(
                "https://web.kick.com/api/v1/channels/70707/thumbnail.jpeg?height=720",
                detail.coverUrl
            )
            // Crucial invariant: chatroom.id != channel.id
            assertEquals("70707", detail.extraData["channelId"])
            assertEquals("989898", detail.extraData["chatroomId"])
            assertNotEquals(detail.extraData["channelId"], detail.extraData["chatroomId"])
        }

    // =========================================================================
    // 5. AWS IVS Master .m3u8 Uncapped 4K/2K/1080p60/900p60 Source Resolution
    // =========================================================================

    @Test
    fun `resolvePlayableStream sorts uncapped 4K 2K 1080p60 900p60 Source tiers and filters audio_only and SUBTITLES`() =
        runBlocking {
            val signedMasterUrl =
                "https://fa723fc1b171.us-west-2.playback.live-video.net/api/video/v1/us-west-2.196.channel.TEST.m3u8?token=eyJhbGciOiJFUzM4NCJ9.payload.sig"

            // Master playlist deliberately puts lower tiers first + audio_only + pure mp4a audio + SUBTITLES
            val masterM3u8 = """
                #EXTM3U
                #EXT-X-MEDIA:TYPE=SUBTITLES,GROUP-ID="subtitles",NAME="English",LANGUAGE="en",URI="https://fa723fc1b171.aps12.playlist.live-video.net/v1/subtitle/en.m3u8"
                #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="audio_only",NAME="audio_only",AUTOSELECT=YES,DEFAULT=NO
                #EXT-X-STREAM-INF:BANDWIDTH=160000,CODECS="mp4a.40.2",VIDEO="audio_only"
                https://fa723fc1b171.aps12.playlist.live-video.net/v1/playlist/audio_only.m3u8
                #EXT-X-STREAM-INF:BANDWIDTH=128000,CODECS="mp4a.40.2"
                https://fa723fc1b171.aps12.playlist.live-video.net/v1/playlist/pure_audio_no_res.m3u8
                #EXT-X-MEDIA:TYPE=VIDEO,GROUP-ID="160p30",NAME="160p",AUTOSELECT=YES,DEFAULT=YES
                #EXT-X-STREAM-INF:BANDWIDTH=230000,RESOLUTION=284x160,CODECS="avc1.4D401F,mp4a.40.2",VIDEO="160p30",FRAME-RATE=30.000
                /v1/playlist/160p30.m3u8
                #EXT-X-MEDIA:TYPE=VIDEO,GROUP-ID="360p30",NAME="360p",AUTOSELECT=YES,DEFAULT=YES
                #EXT-X-STREAM-INF:BANDWIDTH=630000,RESOLUTION=640x360,CODECS="avc1.4D401F,mp4a.40.2",VIDEO="360p30",FRAME-RATE=30.000
                /v1/playlist/360p30.m3u8
                #EXT-X-MEDIA:TYPE=VIDEO,GROUP-ID="480p30",NAME="480p",AUTOSELECT=YES,DEFAULT=YES
                #EXT-X-STREAM-INF:BANDWIDTH=1427999,RESOLUTION=852x480,CODECS="avc1.4D401F,mp4a.40.2",VIDEO="480p30",FRAME-RATE=30.000
                /v1/playlist/480p30.m3u8
                #EXT-X-MEDIA:TYPE=VIDEO,GROUP-ID="720p60",NAME="720p60",AUTOSELECT=YES,DEFAULT=YES
                #EXT-X-STREAM-INF:BANDWIDTH=3422999,RESOLUTION=1280x720,CODECS="avc1.4D401F,mp4a.40.2",VIDEO="720p60",FRAME-RATE=60.000
                /v1/playlist/720p60.m3u8
                #EXT-X-MEDIA:TYPE=VIDEO,GROUP-ID="900p60",NAME="900p60",AUTOSELECT=YES,DEFAULT=YES
                #EXT-X-STREAM-INF:BANDWIDTH=6100000,RESOLUTION=1600x900,CODECS="avc1.64002A,mp4a.40.2",VIDEO="900p60",FRAME-RATE=60.000
                /v1/playlist/900p60.m3u8
                #EXT-X-MEDIA:TYPE=VIDEO,GROUP-ID="1080p60",NAME="1080p60",AUTOSELECT=YES,DEFAULT=YES
                #EXT-X-STREAM-INF:BANDWIDTH=9035000,RESOLUTION=1920x1080,CODECS="avc1.640033,mp4a.40.2",VIDEO="1080p60",FRAME-RATE=60.000,SUBTITLES="subtitles"
                /v1/playlist/1080p60_high51.m3u8
                #EXT-X-MEDIA:TYPE=VIDEO,GROUP-ID="1440p60",NAME="1440p60",AUTOSELECT=YES,DEFAULT=YES
                #EXT-X-STREAM-INF:BANDWIDTH=14500000,RESOLUTION=2560x1440,CODECS="hev1.1.6.L150.90,mp4a.40.2",VIDEO="1440p60",FRAME-RATE=60.000
                /v1/playlist/1440p60_2k.m3u8
                #EXT-X-MEDIA:TYPE=VIDEO,GROUP-ID="chunked",NAME="2160p60",AUTOSELECT=YES,DEFAULT=YES
                #EXT-X-STREAM-INF:BANDWIDTH=24800000,RESOLUTION=3840x2160,CODECS="av01.0.13M.08,mp4a.40.2",VIDEO="chunked",FRAME-RATE=60.000,SUBTITLES="subtitles"
                /v1/playlist/2160p60_source.m3u8
            """.trimIndent()

            val mockClient = OkHttpClient.Builder()
                .addInterceptor(Interceptor { chain ->
                    val req = chain.request()
                    when {
                        req.url.encodedPath == "/api/v2/channels/shroud" -> {
                            jsonResponse(
                                req,
                                """
                                {
                                  "id": 888,
                                  "slug": "shroud",
                                  "playback_url": "$signedMasterUrl",
                                  "livestream": { "id": 9001, "is_live": true, "session_title": "4K60 Source Test" }
                                }
                                """.trimIndent()
                            )
                        }
                        req.url.encodedPath == "/api/v2/channels/offlineguy" -> {
                            jsonResponse(
                                req,
                                """
                                {
                                  "id": 889,
                                  "slug": "offlineguy",
                                  "playback_url": "",
                                  "livestream": null
                                }
                                """.trimIndent()
                            )
                        }
                        req.url.host.endsWith("live-video.net") -> {
                            Response.Builder()
                                .request(req)
                                .protocol(Protocol.HTTP_1_1)
                                .code(200)
                                .message("OK")
                                .body(masterM3u8.toResponseBody("application/vnd.apple.mpegurl".toMediaType()))
                                .build()
                        }
                        else -> jsonResponse(req, "{}", code = 404)
                    }
                })
                .build()

            val extractor = KickExtractor(httpClient = mockClient)

            // Default selection picks uncapped 4K60 `chunked` Source tier
            val playable = extractor.resolvePlayableStream("kick:Shroud").getOrThrow()
            assertEquals(Platform.KICK, playable.platform)
            assertEquals("shroud", playable.roomId)
            assertEquals("888", playable.realRoomId)
            assertEquals(StreamFormat.HLS, playable.format)
            assertNull("expiresAtEpochSec must be null to prevent 10-minute playback interruption", playable.expiresAtEpochSec)
            assertEquals("https://kick.com", playable.headers["Origin"])
            assertEquals("https://kick.com/", playable.headers["Referer"])
            assertEquals(NetworkClientFactory.DESKTOP_CHROME_UA, playable.headers["User-Agent"])

            val qualityNames = playable.qualities.map { it.name }
            assertEquals(
                listOf(
                    "原画 (2160p60)",
                    "1440p60",
                    "1080p60",
                    "900p60",
                    "720p60",
                    "480p",
                    "360p",
                    "160p"
                ),
                qualityNames
            )
            assertFalse(playable.qualities.any { it.id.contains("audio", ignoreCase = true) })
            assertTrue(playable.audioOnlyQuality?.isAudioOnly == true)
            val listening = extractor.resolvePlayableStream("shroud", preferredQualityId = "audio_only").getOrThrow()
            assertTrue(listening.currentQuality.isAudioOnly)
            assertTrue(listening.url.endsWith("/audio_only.m3u8"))
            assertEquals(listening.url, listening.candidateUrls.single().url)
            assertEquals(playable.qualities, listening.qualities)
            assertFalse(playable.url.contains("subtitle", ignoreCase = true))
            assertEquals(
                "https://fa723fc1b171.us-west-2.playback.live-video.net/v1/playlist/2160p60_source.m3u8",
                playable.url
            )

            // Selecting a specific lower tier resolves its relative URL properly
            val q720 = extractor.resolvePlayableStream("shroud", preferredQualityId = "720p60").getOrThrow()
            assertEquals("720p60", q720.currentQuality.name)
            assertEquals(
                "https://fa723fc1b171.us-west-2.playback.live-video.net/v1/playlist/720p60.m3u8",
                q720.url
            )

            // Offline channel returns explicit Chinese offline failure message
            val offlineResult = extractor.resolvePlayableStream("offlineguy")
            assertTrue(offlineResult.isFailure)
            assertTrue(
                "Expected Chinese offline prompt, got: ${offlineResult.exceptionOrNull()?.message}",
                offlineResult.exceptionOrNull()?.message.orEmpty().contains("未开播")
            )
        }

    @Test
    fun `resolvePlayableStream propagates external demuxed audio metadata from AWS IVS master playlist`() =
        runBlocking {
            val signedMasterUrl =
                "https://fa723fc1b171.us-west-2.playback.live-video.net/api/video/v1/us-west-2.196.channel.DEMUX.m3u8?token=sig"

            val externalAudioMasterM3u8 = """
                #EXTM3U
                #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="aud",NAME="English",DEFAULT=YES,AUTOSELECT=YES,URI="audio.m3u8"
                #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="audio_only",NAME="Audio Only",DEFAULT=NO,AUTOSELECT=NO,URI="audio_only.m3u8"
                #EXT-X-MEDIA:TYPE=VIDEO,GROUP-ID="chunked",NAME="1080p60",AUTOSELECT=YES,DEFAULT=YES
                #EXT-X-STREAM-INF:BANDWIDTH=9035000,RESOLUTION=1920x1080,CODECS="avc1.640033",VIDEO="chunked",AUDIO="aud",FRAME-RATE=60.000
                /v1/playlist/1080p60_video_only.m3u8
            """.trimIndent()

            val muxedMasterM3u8 = """
                #EXTM3U
                #EXT-X-MEDIA:TYPE=VIDEO,GROUP-ID="chunked",NAME="1080p60",AUTOSELECT=YES,DEFAULT=YES
                #EXT-X-STREAM-INF:BANDWIDTH=9035000,RESOLUTION=1920x1080,CODECS="avc1.640033,mp4a.40.2",VIDEO="chunked",FRAME-RATE=60.000
                /v1/playlist/1080p60_muxed.m3u8
            """.trimIndent()

            val mixedMuxedAndExternalGroupM3u8 = """
                #EXTM3U
                #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="aud",NAME="Default Muxed",DEFAULT=YES,AUTOSELECT=YES
                #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="aud",NAME="External Alt",DEFAULT=NO,AUTOSELECT=NO,URI="alt_audio.m3u8"
                #EXT-X-MEDIA:TYPE=VIDEO,GROUP-ID="chunked",NAME="1080p60",AUTOSELECT=YES,DEFAULT=YES
                #EXT-X-STREAM-INF:BANDWIDTH=9035000,RESOLUTION=1920x1080,CODECS="avc1.640033,mp4a.40.2",VIDEO="chunked",AUDIO="aud",FRAME-RATE=60.000
                /v1/playlist/1080p60_mixed.m3u8
            """.trimIndent()

            var activeMasterM3u8 = externalAudioMasterM3u8
            val mockClient = OkHttpClient.Builder()
                .addInterceptor(Interceptor { chain ->
                    val req = chain.request()
                    when {
                        req.url.encodedPath == "/api/v2/channels/demuxkick" -> {
                            jsonResponse(
                                req,
                                """
                                {
                                  "id": 999,
                                  "slug": "demuxkick",
                                  "playback_url": "$signedMasterUrl",
                                  "livestream": { "id": 9002, "is_live": true, "session_title": "External Audio Test" }
                                }
                                """.trimIndent()
                            )
                        }
                        req.url.host.endsWith("live-video.net") -> {
                            Response.Builder()
                                .request(req)
                                .protocol(Protocol.HTTP_1_1)
                                .code(200)
                                .message("OK")
                                .body(activeMasterM3u8.toResponseBody("application/vnd.apple.mpegurl".toMediaType()))
                                .build()
                        }
                        else -> jsonResponse(req, "{}", code = 404)
                    }
                })
                .build()

            val extractor = KickExtractor(httpClient = mockClient)

            // 1) Video variant referencing external AUDIO group without muxed rendition -> true
            val demuxed = extractor.resolvePlayableStream("demuxkick").getOrThrow()
            assertTrue(demuxed.url.endsWith("/1080p60_video_only.m3u8"))
            assertTrue("PlayableStream must flag external demuxed audio", demuxed.hasExternalDemuxedAudio)
            assertTrue("StreamCandidateUrl must flag external demuxed audio", demuxed.candidateUrls.single().hasExternalDemuxedAudio)

            // Selecting audio_only explicitly must keep hasExternalDemuxedAudio == false
            val audioOnly = extractor.resolvePlayableStream("demuxkick", preferredQualityId = "audio_only").getOrThrow()
            assertTrue(audioOnly.currentQuality.isAudioOnly)
            assertFalse(audioOnly.hasExternalDemuxedAudio)
            assertFalse(audioOnly.candidateUrls.single().hasExternalDemuxedAudio)

            // 2) Control A: Muxed variant (no external audio group) -> false
            activeMasterM3u8 = muxedMasterM3u8
            val muxed = extractor.resolvePlayableStream("demuxkick").getOrThrow()
            assertTrue(muxed.url.endsWith("/1080p60_muxed.m3u8"))
            assertFalse(muxed.hasExternalDemuxedAudio)
            assertFalse(muxed.candidateUrls.single().hasExternalDemuxedAudio)

            // 3) Control B: RFC 8216 §4.3.4.2.1 mixed audio group with no-URI muxed default -> false
            activeMasterM3u8 = mixedMuxedAndExternalGroupM3u8
            val mixed = extractor.resolvePlayableStream("demuxkick").getOrThrow()
            assertTrue(mixed.url.endsWith("/1080p60_mixed.m3u8"))
            assertFalse(mixed.hasExternalDemuxedAudio)
            assertFalse(mixed.candidateUrls.single().hasExternalDemuxedAudio)
        }

    @Test
    fun `resolvePlayableStream preserves RFC 3986 case sensitivity for variant paths and AUDIO group IDs`() =
        runBlocking {
            val signedMasterUrl =
                "https://fa723fc1b171.us-west-2.playback.live-video.net/api/video/v1/us-west-2.196.channel.CASE.m3u8?token=sig"

            // Exact Codex repro: /Video.m3u8 (muxed, 1 Mbps) appears FIRST; /video.m3u8 (external audio, 6 Mbps) appears SECOND
            val caseSensitivePathMasterM3u8 = """
                #EXTM3U
                #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="aud",NAME="English",DEFAULT=YES,AUTOSELECT=YES,URI="audio.m3u8"
                #EXT-X-STREAM-INF:BANDWIDTH=1000000,RESOLUTION=1280x720,CODECS="avc1.4D401F,mp4a.40.2"
                /Video.m3u8
                #EXT-X-STREAM-INF:BANDWIDTH=6000000,RESOLUTION=1920x1080,CODECS="avc1.64002A",AUDIO="aud"
                /video.m3u8
            """.trimIndent()

            // Case-sensitive GROUP-ID: "Aud" is muxed (no URI), while "aud" requires external audio.m3u8
            val caseSensitiveGroupIdMasterM3u8 = """
                #EXTM3U
                #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="Aud",NAME="Muxed Upper",DEFAULT=YES,AUTOSELECT=YES
                #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="aud",NAME="External Lower",DEFAULT=YES,AUTOSELECT=YES,URI="audio.m3u8"
                #EXT-X-STREAM-INF:BANDWIDTH=6000000,RESOLUTION=1920x1080,CODECS="avc1.64002A",AUDIO="aud"
                /video.m3u8
            """.trimIndent()

            var activeMasterM3u8 = caseSensitivePathMasterM3u8
            val mockClient = OkHttpClient.Builder()
                .addInterceptor(Interceptor { chain ->
                    val req = chain.request()
                    when {
                        req.url.encodedPath == "/api/v2/channels/casekick" -> {
                            jsonResponse(
                                req,
                                """
                                {
                                  "id": 1001,
                                  "slug": "casekick",
                                  "playback_url": "$signedMasterUrl",
                                  "livestream": { "id": 9003, "is_live": true, "session_title": "Case Sensitivity Test" }
                                }
                                """.trimIndent()
                            )
                        }
                        req.url.host.endsWith("live-video.net") -> {
                            Response.Builder()
                                .request(req)
                                .protocol(Protocol.HTTP_1_1)
                                .code(200)
                                .message("OK")
                                .body(activeMasterM3u8.toResponseBody("application/vnd.apple.mpegurl".toMediaType()))
                                .build()
                        }
                        else -> jsonResponse(req, "{}", code = 404)
                    }
                })
                .build()

            val extractor = KickExtractor(httpClient = mockClient)

            val resolved = extractor.resolvePlayableStream("casekick").getOrThrow()
            assertEquals(
                "https://fa723fc1b171.us-west-2.playback.live-video.net/video.m3u8",
                resolved.url
            )
            assertTrue(
                "Must match /video.m3u8 case-sensitively instead of /Video.m3u8",
                resolved.hasExternalDemuxedAudio
            )
            assertTrue(resolved.candidateUrls.single().hasExternalDemuxedAudio)

            activeMasterM3u8 = caseSensitiveGroupIdMasterM3u8
            val groupResolved = extractor.resolvePlayableStream("casekick").getOrThrow()
            assertTrue(
                "GROUP-ID matching must preserve exact case ('aud' != 'Aud')",
                groupResolved.hasExternalDemuxedAudio
            )
            assertTrue(groupResolved.candidateUrls.single().hasExternalDemuxedAudio)
        }

    @Test
    fun `resolvePlayableStream preserves RFC 8216 whitespace, HTTP-to-HTTPS upgrade, and EXT-X-DEFINE for external audio`() =
        runBlocking {
            val defaultSignedMasterUrl =
                "https://fa723fc1b171.us-west-2.playback.live-video.net/api/video/v1/us-west-2.196.channel.WS.m3u8?token=sig"

            // Exact Codex Round 21 #1/#7 P1-1 Repro:
            // Master declares external-only audio group GROUP-ID="voice " and muxed group GROUP-ID="voice" (no URI),
            // with highest-quality video variant referencing AUDIO="voice ".
            val whitespaceExternalMasterM3u8 = """
                #EXTM3U
                #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="voice",NAME="Muxed Trimmed",DEFAULT=YES,AUTOSELECT=YES
                #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="voice ",NAME="External Trailing Space",DEFAULT=YES,AUTOSELECT=YES,URI="voice_space_audio.m3u8"
                #EXT-X-MEDIA:TYPE=VIDEO,GROUP-ID="chunked",NAME="1080p60",AUTOSELECT=YES,DEFAULT=YES
                #EXT-X-MEDIA:TYPE=VIDEO,GROUP-ID="720p30",NAME="720p30",AUTOSELECT=NO,DEFAULT=NO
                #EXT-X-STREAM-INF:BANDWIDTH=9035000,RESOLUTION=1920x1080,CODECS="avc1.640033",VIDEO="chunked",AUDIO="voice ",FRAME-RATE=60.000
                /v1/playlist/1080p60_voice_space.m3u8
                #EXT-X-STREAM-INF:BANDWIDTH=3000000,RESOLUTION=1280x720,CODECS="avc1.4D401F,mp4a.40.2",VIDEO="720p30",AUDIO="voice",FRAME-RATE=30.000
                /v1/playlist/720p30_voice_muxed.m3u8
            """.trimIndent()

            // Remote http:// variant URI rewritten to https:// by KickJson.enforceHttpsIfRemote + GROUP-ID="voice "
            val httpUpgradeWhitespaceMasterM3u8 = """
                #EXTM3U
                #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="voice",NAME="Muxed Trimmed",DEFAULT=YES,AUTOSELECT=YES
                #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="voice ",NAME="External Trailing Space",DEFAULT=YES,AUTOSELECT=YES,URI="http://cdn.live-video.net/v1/audio_voice_space.m3u8"
                #EXT-X-MEDIA:TYPE=VIDEO,GROUP-ID="chunked",NAME="1080p60",AUTOSELECT=YES,DEFAULT=YES
                #EXT-X-STREAM-INF:BANDWIDTH=9035000,RESOLUTION=1920x1080,CODECS="avc1.640033",VIDEO="chunked",AUDIO="voice ",FRAME-RATE=60.000
                http://cdn.live-video.net/v1/1080p60_upgraded.m3u8
            """.trimIndent()

            // #EXT-X-DEFINE:QUERYPARAM="grp" with ?grp=a+ (preserving literal '+' per RFC 8216bis)
            val defineQueryParamMasterM3u8 = """
                #EXTM3U
                #EXT-X-DEFINE:QUERYPARAM="grp"
                #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="a",NAME="Muxed Plain",DEFAULT=YES,AUTOSELECT=YES
                #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="a ",NAME="Muxed Space",DEFAULT=YES,AUTOSELECT=YES
                #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="a+",NAME="External Plus",DEFAULT=YES,AUTOSELECT=YES,URI="audio_plus.m3u8"
                #EXT-X-MEDIA:TYPE=VIDEO,GROUP-ID="chunked",NAME="1080p60",AUTOSELECT=YES,DEFAULT=YES
                #EXT-X-STREAM-INF:BANDWIDTH=9035000,RESOLUTION=1920x1080,CODECS="avc1.640033",VIDEO="chunked",AUDIO="{${'$'}grp}",FRAME-RATE=60.000
                /v1/playlist/1080p60_define.m3u8
            """.trimIndent()

            var activePlaybackUrl = defaultSignedMasterUrl
            var activeMasterM3u8 = whitespaceExternalMasterM3u8
            var redirectedMasterUrlOverride: String? = null

            val mockClient = OkHttpClient.Builder()
                .addInterceptor(Interceptor { chain ->
                    val req = chain.request()
                    when {
                        req.url.encodedPath.startsWith("/api/v2/channels/") -> {
                            val slug = req.url.encodedPath.substringAfterLast('/')
                            jsonResponse(
                                req,
                                """
                                {
                                  "id": 1002,
                                  "slug": "$slug",
                                  "playback_url": "$activePlaybackUrl",
                                  "livestream": { "id": 9004, "is_live": true, "session_title": "RFC 8216 Whitespace Test" }
                                }
                                """.trimIndent()
                            )
                        }
                        req.url.host.endsWith("live-video.net") -> {
                            val effectiveReq = redirectedMasterUrlOverride?.let { target ->
                                req.newBuilder().url(target).build()
                            } ?: req
                            Response.Builder()
                                .request(effectiveReq)
                                .protocol(Protocol.HTTP_1_1)
                                .code(200)
                                .message("OK")
                                .body(activeMasterM3u8.toResponseBody("application/vnd.apple.mpegurl".toMediaType()))
                                .build()
                        }
                        else -> jsonResponse(req, "{}", code = 404)
                    }
                })
                .build()

            val extractor = KickExtractor(httpClient = mockClient)

            // 1) Highest-quality variant referencing AUDIO="voice " MUST be flagged external on both stream and candidate!
            val externalStream = extractor.resolvePlayableStream("wskick1").getOrThrow()
            assertEquals(
                "https://fa723fc1b171.us-west-2.playback.live-video.net/v1/playlist/1080p60_voice_space.m3u8",
                externalStream.url
            )
            assertTrue(
                "GROUP-ID=\"voice \" must NOT collapse into muxed GROUP-ID=\"voice\" on PlayableStream",
                externalStream.hasExternalDemuxedAudio
            )
            assertTrue(
                "GROUP-ID=\"voice \" must NOT collapse into muxed GROUP-ID=\"voice\" on StreamCandidateUrl",
                externalStream.candidateUrls.first().hasExternalDemuxedAudio
            )

            // 2) Control: Selecting the 720p variant referencing muxed AUDIO="voice" MUST remain false on both!
            val muxedControl = extractor.resolvePlayableStream("wskick1", preferredQualityId = "720p30").getOrThrow()
            assertEquals(
                "https://fa723fc1b171.us-west-2.playback.live-video.net/v1/playlist/720p30_voice_muxed.m3u8",
                muxedControl.url
            )
            assertFalse(
                "Variant referencing muxed AUDIO=\"voice\" must remain false on PlayableStream",
                muxedControl.hasExternalDemuxedAudio
            )
            assertFalse(
                "Variant referencing muxed AUDIO=\"voice\" must remain false on StreamCandidateUrl",
                muxedControl.candidateUrls.first().hasExternalDemuxedAudio
            )

            // 3) HTTP -> HTTPS enforceHttpsIfRemote rewrite + GROUP-ID="voice " preserves hasExternalDemuxedAudio == true
            activeMasterM3u8 = httpUpgradeWhitespaceMasterM3u8
            val upgradedStream = extractor.resolvePlayableStream("wskick2").getOrThrow()
            assertEquals("https://cdn.live-video.net/v1/1080p60_upgraded.m3u8", upgradedStream.url)
            assertTrue(
                "HTTP->HTTPS upgraded variant referencing AUDIO=\"voice \" must preserve external audio on PlayableStream",
                upgradedStream.hasExternalDemuxedAudio
            )
            assertTrue(
                "HTTP->HTTPS upgraded variant referencing AUDIO=\"voice \" must preserve external audio on StreamCandidateUrl",
                upgradedStream.candidateUrls.first().hasExternalDemuxedAudio
            )

            // 4) #EXT-X-DEFINE:QUERYPARAM="grp" with redirected effective Master URL ?grp=a+ -> external true; ?grp=a -> false
            activeMasterM3u8 = defineQueryParamMasterM3u8
            redirectedMasterUrlOverride =
                "https://fa723fc1b171.us-west-2.playback.live-video.net/api/video/v1/final.m3u8?grp=a+"
            val defineExternal = extractor.resolvePlayableStream("wskick3").getOrThrow()
            assertEquals(
                "https://fa723fc1b171.us-west-2.playback.live-video.net/v1/playlist/1080p60_define.m3u8",
                defineExternal.url
            )
            assertTrue(
                "EXT-X-DEFINE QUERYPARAM=\"grp\" with ?grp=a+ must preserve '+' and flag external audio on PlayableStream",
                defineExternal.hasExternalDemuxedAudio
            )
            assertTrue(
                "EXT-X-DEFINE QUERYPARAM=\"grp\" with ?grp=a+ must preserve '+' and flag external audio on StreamCandidateUrl",
                defineExternal.candidateUrls.first().hasExternalDemuxedAudio
            )

            redirectedMasterUrlOverride =
                "https://fa723fc1b171.us-west-2.playback.live-video.net/api/video/v1/final.m3u8?grp=a"
            val defineMuxedControl = extractor.resolvePlayableStream("wskick4").getOrThrow()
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
    fun `getPopularRooms and searchRooms reject HTTP 200 status 503 or error envelopes even when arrays are empty`() =
        runBlocking {
            for (badBody in listOf(
                """{"status": 503, "data": {"livestreams": [], "channels": []}}""",
                """{"status": 200, "data": {"status": 503, "livestreams": [], "channels": []}}""",
                """{"status": 200, "data": {"statusCode": 503, "livestreams": [], "channels": []}}""",
                """{"status": 200, "data": {"error": "upstream_down", "livestreams": [], "channels": []}}""",
                """{"status": 200, "data": {"livestreams": {"status": 503}, "channels": {"status": 503}}}""",
                """{"statusCode": 503, "data": {"livestreams": [], "channels": []}}""",
                """{"error": "service_unavailable", "data": {"livestreams": [], "channels": []}}""",
                """{"status": {"error": true, "code": 503}, "data": {"livestreams": [], "channels": []}}"""
            )) {
                val client = OkHttpClient.Builder()
                    .addInterceptor(Interceptor { chain -> jsonResponse(chain.request(), badBody, code = 200) })
                    .build()
                val extractor = KickExtractor(httpClient = client)
                assertTrue(
                    "Kick getPopularRooms(2) must fail on '$badBody'",
                    extractor.getPopularRooms(2).exceptionOrNull() is IOException
                )
                assertTrue(
                    "Kick searchRooms(1) must fail on '$badBody'",
                    extractor.searchRooms("xqc", 1).exceptionOrNull() is IOException
                )
            }

            // Inner data.status=503 on categories must also throw IOException
            val badCatClient = OkHttpClient.Builder()
                .addInterceptor(Interceptor { chain ->
                    jsonResponse(chain.request(), """{"status": 200, "data": {"status": 503, "categories": []}}""", code = 200)
                })
                .build()
            assertTrue(
                "Kick getCategories() must fail on inner data.status=503",
                KickExtractor(httpClient = badCatClient).getCategories().exceptionOrNull() is IOException
            )

            // Control: HTTP 200 with status=200 and inner data.status=200 empty livestreams array on page 2 succeeds as emptyList()
            val okClient = OkHttpClient.Builder()
                .addInterceptor(Interceptor { chain ->
                    jsonResponse(chain.request(), """{"status": 200, "data": {"status": 200, "livestreams": []}}""", code = 200)
                })
                .build()
            val okExtractor = KickExtractor(httpClient = okClient)
            assertTrue(okExtractor.getPopularRooms(2).getOrThrow().isEmpty())
        }

    @Test
    fun `channel endpoint HTTP 200 business error is not cached and throws IOException instead of OFFLINE`() =
        runBlocking {
            val channelCalls = AtomicInteger(0)
            var returnErrorEnvelope = true

            val mockClient = OkHttpClient.Builder()
                .addInterceptor(Interceptor { chain ->
                    val req = chain.request()
                    when (req.url.encodedPath) {
                        "/api/v2/channels/flakykick" -> {
                            channelCalls.incrementAndGet()
                            if (returnErrorEnvelope) {
                                jsonResponse(req, """{"status": 503, "error": "busy", "message": "try again"}""", code = 200)
                            } else {
                                jsonResponse(
                                    req,
                                    """
                                    {
                                      "id": 77711,
                                      "slug": "flakykick",
                                      "playback_url": "https://example.live-video.net/master.m3u8",
                                      "livestream": { "id": 11, "is_live": true, "session_title": "Recovered Live" }
                                    }
                                    """.trimIndent()
                                )
                            }
                        }
                        "/api/v2/channels/no_identity_kick" -> {
                            jsonResponse(req, """{"message": "temporarily unavailable"}""", code = 200)
                        }
                        else -> jsonResponse(req, "{}", code = 404)
                    }
                })
                .build()

            val extractor = KickExtractor(httpClient = mockClient, clockMs = { 1_800_000_000_000L })

            // 1) HTTP 200 error envelope must throw IOException (NOT RoomUnavailableException(OFFLINE))
            val streamErr = extractor.resolvePlayableStream("flakykick")
            assertTrue(streamErr.isFailure)
            assertFalse(
                "Error envelope must NOT be misclassified as RoomUnavailableException(OFFLINE)",
                streamErr.exceptionOrNull() is RoomUnavailableException
            )
            assertTrue("Expected IOException, got ${streamErr.exceptionOrNull()}", streamErr.exceptionOrNull() is IOException)

            val detailErr = extractor.getRoomDetail("flakykick")
            assertTrue(detailErr.exceptionOrNull() is IOException)
            assertEquals("Error envelope must NOT be cached in channelJsonCache", 2, channelCalls.get())

            // 2) Next call after transient error recovers hits network immediately (not poisoned cache)
            returnErrorEnvelope = false
            val recoveredDetail = extractor.getRoomDetail("flakykick").getOrThrow()
            assertEquals(3, channelCalls.get())
            assertEquals(LiveStatus.LIVE, recoveredDetail.status)
            assertEquals("Recovered Live", recoveredDetail.title)

            // 3) Envelope lacking channel identity fields (id/slug/user/livestream) is also rejected as IOException
            val missingIdErr = extractor.resolvePlayableStream("no_identity_kick")
            assertFalse(missingIdErr.exceptionOrNull() is RoomUnavailableException)
            assertTrue(missingIdErr.exceptionOrNull() is IOException)
        }

    @Test
    fun `channel endpoint missing livestream key or invalid livestream type is rejected as transient IOException and never cached as OFFLINE`() =
        runBlocking {
            val incompleteCalls = AtomicInteger(0)
            val invalidTypeCalls = AtomicInteger(0)
            val confirmedOfflineCalls = AtomicInteger(0)
            var invalidBody = """{"id": 123, "slug": "badtype", "livestream": "offline"}"""

            val mockClient = OkHttpClient.Builder()
                .addInterceptor(Interceptor { chain ->
                    val req = chain.request()
                    when (req.url.encodedPath) {
                        "/api/v2/channels/xqc" -> {
                            incompleteCalls.incrementAndGet()
                            // Exact Codex Round 5 Repro: HTTP 200 with id & slug ONLY (missing "livestream" key!)
                            jsonResponse(req, """{"id": 123, "slug": "xqc"}""", code = 200)
                        }
                        "/api/v2/channels/badtype" -> {
                            invalidTypeCalls.incrementAndGet()
                            jsonResponse(req, invalidBody, code = 200)
                        }
                        "/api/v2/channels/confirmed_offline" -> {
                            confirmedOfflineCalls.incrementAndGet()
                            // Control: explicit "livestream": null per Kick API v2
                            jsonResponse(req, """{"id": 123, "slug": "confirmed_offline", "livestream": null}""", code = 200)
                        }
                        else -> jsonResponse(req, "{}", code = 404)
                    }
                })
                .build()

            val extractor = KickExtractor(httpClient = mockClient, clockMs = { 1_800_000_000_000L })

            // 1) Exact Codex Repro: two consecutive renewals on {"id": 123, "slug": "xqc"} must BOTH throw IOException
            //    (NEVER RoomUnavailableException(OFFLINE)) and BOTH hit the network (NOT cached!).
            val firstRenewal = extractor.resolvePlayableStream("xqc")
            assertTrue(firstRenewal.isFailure)
            assertFalse(
                "Missing livestream key must NOT throw RoomUnavailableException(OFFLINE)",
                firstRenewal.exceptionOrNull() is RoomUnavailableException
            )
            assertTrue(
                "Expected transient IOException, got ${firstRenewal.exceptionOrNull()}",
                firstRenewal.exceptionOrNull() is IOException
            )

            val secondRenewal = extractor.resolvePlayableStream("xqc")
            assertTrue(secondRenewal.isFailure)
            assertFalse(secondRenewal.exceptionOrNull() is RoomUnavailableException)
            assertTrue(secondRenewal.exceptionOrNull() is IOException)
            assertEquals("Incomplete channel JSON must NOT be cached across renewals", 2, incompleteCalls.get())

            val detailAttempt = extractor.getRoomDetail("xqc")
            assertTrue(detailAttempt.exceptionOrNull() is IOException)
            assertEquals(3, incompleteCalls.get())

            // 2) Invalid livestream field types/structures must also throw transient IOException and NOT be cached
            val malformedPayloads = listOf(
                """{"id": 123, "slug": "badtype", "livestream": "offline"}""",
                """{"id": 123, "slug": "badtype", "livestream": false}""",
                """{"id": 123, "slug": "badtype", "livestream": []}""",
                """{"id": 123, "slug": "badtype", "livestream": {}}""",
                """{"id": 123, "slug": "badtype", "livestream": {"is_live": "yes", "id": 1}}"""
            )
            for ((idx, payload) in malformedPayloads.withIndex()) {
                invalidBody = payload
                val res = extractor.resolvePlayableStream("badtype")
                assertFalse("Malformed payload $payload must NOT be treated as OFFLINE", res.exceptionOrNull() is RoomUnavailableException)
                assertTrue("Malformed payload $payload must throw IOException, got ${res.exceptionOrNull()}", res.exceptionOrNull() is IOException)
                assertEquals("Malformed payload must NOT be cached", idx + 1, invalidTypeCalls.get())
            }

            // 3) Control: explicit {"id": 123, "slug": "confirmed_offline", "livestream": null} -> confirmed OFFLINE!
            val offlineRes = extractor.resolvePlayableStream("confirmed_offline")
            assertTrue(offlineRes.isFailure)
            val offlineEx = offlineRes.exceptionOrNull()
            assertTrue("Expected RoomUnavailableException, got $offlineEx", offlineEx is RoomUnavailableException)
            assertEquals(LiveStatus.OFFLINE, (offlineEx as RoomUnavailableException).status)

            val offlineDetail = extractor.getRoomDetail("confirmed_offline").getOrThrow()
            assertEquals(LiveStatus.OFFLINE, offlineDetail.status)
            assertEquals(1, confirmedOfflineCalls.get())
        }

    @Test
    fun `getPopularRooms recognizes top-level empty array and livestreams empty array on page 1 and page 2 even when fallback fails`() =
        runBlocking {
            for (emptyPayload in listOf("[]", """{"livestreams": []}""")) {
                val fallbackHits = AtomicInteger(0)
                val client = OkHttpClient.Builder()
                    .addInterceptor(Interceptor { chain ->
                        val req = chain.request()
                        if (req.url.host == "web.kick.com") {
                            jsonResponse(req, emptyPayload, code = 200)
                        } else {
                            fallbackHits.incrementAndGet()
                            jsonResponse(req, """{"status": 503, "error": "down"}""", code = 503)
                        }
                    })
                    .build()

                val extractor = KickExtractor(httpClient = client)
                assertTrue(
                    "Page 2 valid empty '$emptyPayload' must succeed without falling back to broken endpoint",
                    extractor.getPopularRooms(2).getOrThrow().isEmpty()
                )
                assertEquals(0, fallbackHits.get())

                assertTrue(
                    "Page 1 valid empty '$emptyPayload' must preserve empty success when fallback fails",
                    extractor.getPopularRooms(1).getOrThrow().isEmpty()
                )
            }
        }

    // =========================================================================
    // 6. Dynamic Pusher Negotiation, 4001 Key Rotation Self-Healing & Danmaku
    // =========================================================================

    @Test
    fun audioRenditionsRequireRealAudioAndDoNotPolluteVideoChoices() {
        val masterUrl = "https://example.org/master.m3u8"
        val video = """
            #EXTM3U
            #EXT-X-STREAM-INF:BANDWIDTH=2000000,RESOLUTION=1280x720,CODECS="avc1.640020,mp4a.40.2"
            video.m3u8
            #EXT-X-MEDIA:TYPE=SUBTITLES,GROUP-ID="subtitles",NAME="English",URI="english.m3u8"
            #EXT-X-STREAM-INF:BANDWIDTH=10000,VIDEO="subtitles",CODECS="mp4a.40.2"
            subtitle.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=100000,VIDEO="audio_only",CODECS="avc1.640020,mp4a.40.2"
            bad.m3u8
        """.trimIndent()
        val controls = KickHlsParser.parseRenditions(video, masterUrl)
        assertNull(controls.audioUrl)
        assertEquals("https://example.org/video.m3u8", controls.video.single().url)
        val plain = KickHlsParser.parseRenditions(video + """
            |
            |#EXT-X-STREAM-INF:BANDWIDTH=120000,CODECS="mp4a.40.2"
            |only.m3u8
        """.trimMargin(), masterUrl)
        assertEquals("https://example.org/only.m3u8", plain.audioUrl)
        val named = KickHlsParser.parseRenditions(
            video + "\n" + """#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="audio_only",NAME="Audio Only",URI="/audio/index.m3u8"""",
            masterUrl
        )
        assertEquals("https://example.org/audio/index.m3u8", named.audioUrl)
        assertEquals(controls.video, named.video)
    }

    @Test
    fun `KickDanmakuClient negotiates Pusher key heals on 4001 rotation sends ping polls popularity and cleans emotes`() =
        runBlocking {
            val realtimeCalls = AtomicInteger(0)
            val channelDetailCalls = AtomicInteger(0)
            val wsConnectUrls = CopyOnWriteArrayList<String>()
            val sentWsFrames = CopyOnWriteArrayList<String>()

            val firstSessionKey = "stale_rotated_key_001"
            val secondSessionKey = "fresh_2026_key_002"

            val wsAndHttpMock = object : OkHttpClient() {
                private val delegate = OkHttpClient.Builder()
                    .addInterceptor(Interceptor { chain ->
                        val req = chain.request()
                        when {
                            req.url.host == "web.kick.com" && req.url.encodedPath == "/api/v1/realtime/connection" -> {
                                assertEquals("POST", req.method)
                                val reqBodyBuf = Buffer()
                                req.body?.writeTo(reqBodyBuf)
                                val bodyStr = reqBodyBuf.readUtf8()
                                assertTrue(
                                    "realtime/connection POST must declare pusher provider, got: $bodyStr",
                                    bodyStr.contains(""""accepted_providers":[{"provider":"pusher"}]""")
                                )
                                assertFalse("Must not declare centrifugo", bodyStr.contains("centrifugo"))

                                val callIdx = realtimeCalls.incrementAndGet()
                                val keyToReturn = if (callIdx == 1) firstSessionKey else secondSessionKey
                                val clusterToReturn = if (callIdx == 1) "us2" else "eu"
                                jsonResponse(
                                    req,
                                    """
                                    {
                                      "data": {
                                        "connections": [
                                          {
                                            "provider": "pusher",
                                            "credentials": {
                                              "app_key": "$keyToReturn",
                                              "cluster": "$clusterToReturn"
                                            }
                                          }
                                        ],
                                        "mode": "websocket"
                                      },
                                      "message": "success"
                                    }
                                    """.trimIndent()
                                )
                            }

                            req.url.host == "kick.com" && req.url.encodedPath == "/api/v2/channels/xqc" -> {
                                channelDetailCalls.incrementAndGet()
                                jsonResponse(
                                    req,
                                    """
                                    {
                                      "id": 668,
                                      "slug": "xqc",
                                      "user": { "username": "xQc" },
                                      "chatroom": { "id": 667788 },
                                      "livestream": { "id": 143000, "is_live": true, "viewer_count": 51234 }
                                    }
                                    """.trimIndent()
                                )
                            }

                            req.url.host == "kick.com" && req.url.encodedPath == "/current-viewers" -> {
                                jsonResponse(req, """[{"livestream_id":143000,"viewers":52345,"show_view_count":true}]""")
                            }

                            else -> jsonResponse(req, "{}", code = 404)
                        }
                    })
                    .build()

                override fun newCall(request: Request) = delegate.newCall(request)

                override fun newWebSocket(request: Request, listener: WebSocketListener): WebSocket {
                    val urlStr = request.url.toString()
                    wsConnectUrls.add(urlStr)
                    assertEquals("https://kick.com", request.header("Origin"))

                    val fakeWs = object : WebSocket {
                        override fun request(): Request = request
                        override fun queueSize(): Long = 0L
                        override fun send(bytes: ByteString): Boolean = true
                        override fun cancel() {}
                        override fun close(code: Int, reason: String?): Boolean = true

                        override fun send(text: String): Boolean {
                            sentWsFrames.add(text)
                            if (text.contains(""""event":"pusher:subscribe"""")) {
                                listener.onMessage(
                                    this,
                                    """{"event":"pusher_internal:subscription_succeeded","data":"{}","channel":"chatrooms.667788.v2"}"""
                                )
                                // Push a normal message with 6 consecutive unspaced emotes + color
                                val innerChat1 = """{"id":"msg-uuid-1","chatroom_id":667788,"content":" Pog [emote:37226:KEKW][emote:37226:KEKW][emote:37226:KEKW][emote:37226:KEKW][emote:37226:KEKW][emote:37226:KEKW] ","type":"message","sender":{"id":1,"username":"ViewerA","identity":{"color":"#53FC18"}}}"""
                                    .replace("\\", "\\\\")
                                    .replace("\"", "\\\"")
                                listener.onMessage(
                                    this,
                                    """{"event":"App\\Events\\ChatMessageEvent","data":"$innerChat1","channel":"chatrooms.667788.v2"}"""
                                )

                                // Push a reply message with 5 space-separated identical emotes
                                val innerChat2 = """{"id":"msg-uuid-2","chatroom_id":667788,"content":"true [emote:99:EZ] [emote:99:EZ] [emote:99:EZ] [emote:99:EZ] [emote:99:EZ]","type":"reply","sender":{"id":2,"username":"ViewerB","identity":{"color":"#00F1FF"}},"metadata":{"original_sender":{"id":1,"username":"ViewerA"}}}"""
                                    .replace("\\", "\\\\")
                                    .replace("\"", "\\\"")
                                listener.onMessage(
                                    this,
                                    """{"event":"App\\Events\\ChatMessageEvent","data":"$innerChat2","channel":"chatrooms.667788.v2"}"""
                                )
                            }
                            return true
                        }
                    }

                    val handshakeResp = Response.Builder()
                        .request(request)
                        .protocol(Protocol.HTTP_1_1)
                        .code(101)
                        .message("Switching Protocols")
                        .body(ByteArray(0).toResponseBody(null))
                        .build()

                    listener.onOpen(fakeWs, handshakeResp)
                    if (urlStr.contains(firstSessionKey)) {
                        // Simulate Pusher 4001 key rotation rejection on first key!
                        listener.onMessage(
                            fakeWs,
                            """{"event":"pusher:error","data":"{\"message\":\"Application does not exist\",\"code\":4001}"}"""
                        )
                    } else {
                        listener.onMessage(
                            fakeWs,
                            """{"event":"pusher:connection_established","data":"{\"socket_id\":\"123.456\",\"activity_timeout\":120}"}"""
                        )
                    }
                    return fakeWs
                }
            }

            val extractor = KickExtractor(httpClient = wsAndHttpMock)
            // Room intentionally omits extraData["chatroomId"] to verify Step 1 auto-fetch of /api/v2/channels/xqc
            val roomWithoutChatroomId = LiveRoom(
                platform = Platform.KICK,
                roomId = "xqc",
                realRoomId = "668",
                title = "Live",
                streamerName = "xQc",
                extraData = emptyMap()
            )

            val danmakuClient = KickDanmakuClient(
                room = roomWithoutChatroomId,
                extractor = extractor,
                httpClient = wsAndHttpMock,
                pingIntervalMs = 40L,
                popularityIntervalMs = 40L
            )

            val connectedDef = CompletableDeferred<Unit>()
            val popularityDef = CompletableDeferred<Long>()
            val receivedMessages = CopyOnWriteArrayList<DanmakuMessage>()
            val twoMessagesDef = CompletableDeferred<Unit>()

            val collectJob = launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
                danmakuClient.events.collect { ev ->
                    when (ev) {
                        is DanmakuEvent.Connected -> connectedDef.complete(Unit)
                        is DanmakuEvent.Popularity -> popularityDef.complete(ev.count)
                        is DanmakuEvent.Message -> {
                            receivedMessages.add(ev.message)
                            if (receivedMessages.size >= 2) {
                                twoMessagesDef.complete(Unit)
                            }
                        }
                        else -> Unit
                    }
                }
            }

            danmakuClient.connect()
            val observedPopularity = withTimeout(4_000L) {
                connectedDef.await()
                twoMessagesDef.await()
                popularityDef.await()
            }
            // Wait briefly for at least one 40ms pusher:ping keepalive frame
            withTimeout(2_000L) {
                while (sentWsFrames.none { it == KickDanmakuClient.PUSHER_PING_FRAME }) {
                    kotlinx.coroutines.delay(15L)
                }
            }
            danmakuClient.disconnect()
            collectJob.cancel()

            // Verify Step 1 fetched /api/v2/channels/xqc once and subscribed to chatrooms.667788.v2 (NOT 668!)
            assertEquals(1, channelDetailCalls.get())
            assertTrue(
                sentWsFrames.any {
                    it == """{"event":"pusher:subscribe","data":{"auth":"","channel":"chatrooms.667788.v2"}}"""
                }
            )

            // Verify Step 2 negotiated key, hit 4001 on first key, invalidated cache, re-negotiated second key & cluster
            assertEquals(2, realtimeCalls.get())
            assertEquals(2, wsConnectUrls.size)
            assertEquals(
                "wss://ws-us2.pusher.com/app/$firstSessionKey?protocol=7&client=js&version=8.4.0&flash=false",
                KickDanmakuClient.buildDefaultPusherWsUrl(KickPusherCredentials(firstSessionKey, "us2"))
            )
            // Note: OkHttp Request.Builder().url("wss://...") canonicalizes request.url scheme to "https://"
            assertEquals(
                "https://ws-us2.pusher.com/app/$firstSessionKey?protocol=7&client=js&version=8.4.0&flash=false",
                wsConnectUrls[0]
            )
            assertEquals(
                "https://ws-eu.pusher.com/app/$secondSessionKey?protocol=7&client=js&version=8.4.0&flash=false",
                wsConnectUrls[1]
            )

            // Verify Step 3 keepalive ping, popularity, sender color, emote cleaning/folding, and @origUser reply prefix
            assertTrue(sentWsFrames.contains("""{"event":"pusher:ping","data":{}}"""))
            assertEquals(52_345L, observedPopularity)

            assertEquals(2, receivedMessages.size)
            val msg1 = receivedMessages[0]
            assertEquals("ViewerA", msg1.userName)
            assertEquals(0x53FC18, msg1.colorRgb)
            assertEquals("Pog [KEKW][KEKW][KEKW]", msg1.content)

            val msg2 = receivedMessages[1]
            assertEquals("ViewerB", msg2.userName)
            assertEquals(0x00F1FF, msg2.colorRgb)
            assertEquals("@ViewerA true [EZ] [EZ] [EZ]", msg2.content)
        }

    @Test
    fun `negotiatePusherCredentials falls back to 2026 production key 34bf7a0ff419a2a775b9 on network failure`() =
        runBlocking {
            val failingClient = OkHttpClient.Builder()
                .addInterceptor(Interceptor {
                    throw IOException("Simulated offline network")
                })
                .build()

            val extractor = KickExtractor(httpClient = failingClient)
            val creds = extractor.negotiatePusherCredentials(forceRefresh = true)
            assertEquals("34bf7a0ff419a2a775b9", creds.appKey)
            assertEquals("us2", creds.cluster)
            assertNotEquals("32cbd69e4b950bf97679", creds.appKey) // Defunct pre-2026 key must never be used
        }

    @Test
    fun `thumbnail parser supports string url-object src-object and standard 1080p60 chunked Source plus cached chatroomId & Pusher key`() =
        runBlocking {
            // 1. Thumbnail string / {url} / {src} / null fallback compatibility
            assertEquals(
                "https://files.kick.com/string_thumb.jpg",
                KickJson.extractThumbnailUrl(
                    KickJson.parseElement(""""https://files.kick.com/string_thumb.jpg""""),
                    channelId = "10",
                    isLive = true
                )
            )
            assertEquals(
                "https://files.kick.com/url_obj_thumb.jpg",
                KickJson.extractThumbnailUrl(
                    KickJson.parseElement("""{"url":"https://files.kick.com/url_obj_thumb.jpg"}"""),
                    channelId = "10",
                    isLive = true
                )
            )
            assertEquals(
                "https://files.kick.com/src_obj_thumb.jpg",
                KickJson.extractThumbnailUrl(
                    KickJson.parseElement("""{"src":"https://files.kick.com/src_obj_thumb.jpg"}"""),
                    channelId = "10",
                    isLive = true
                )
            )

            // 2. Standard 1080p60 High@L5.1 9.03 Mbps Source + missing EXT-X-MEDIA fallback label
            val standard1080p60M3u8 = """
                #EXTM3U
                #EXT-X-MEDIA:TYPE=VIDEO,GROUP-ID="chunked",NAME="1080p60",AUTOSELECT=YES,DEFAULT=YES
                #EXT-X-STREAM-INF:BANDWIDTH=9032000,RESOLUTION=1920x1080,CODECS="avc1.640033,mp4a.40.2",VIDEO="chunked",FRAME-RATE=60.000
                chunked.m3u8
                #EXT-X-MEDIA:TYPE=VIDEO,GROUP-ID="720p60",NAME="720p60",AUTOSELECT=YES,DEFAULT=YES
                #EXT-X-STREAM-INF:BANDWIDTH=3422999,RESOLUTION=1280x720,CODECS="avc1.4D401F,mp4a.40.2",VIDEO="720p60",FRAME-RATE=60.000
                720p60.m3u8
            """.trimIndent()
            val parsed1080 = KickHlsParser.parseMasterPlaylist(
                standard1080p60M3u8,
                "https://fa723.us-west-2.playback.live-video.net/api/video/v1/master.m3u8?token=jwt"
            )
            assertEquals(listOf("原画 (1080p60)", "720p60"), parsed1080.map { it.quality.name })
            assertEquals(
                "https://fa723.us-west-2.playback.live-video.net/api/video/v1/chunked.m3u8",
                parsed1080.first().url
            )

            val noExtMediaM3u8 = """
                #EXTM3U
                #EXT-X-STREAM-INF:BANDWIDTH=4500000,RESOLUTION=1920x1080,CODECS="avc1.64002A,mp4a.40.2",VIDEO="chunked"
                source_1080.m3u8
            """.trimIndent()
            val parsedNoMedia = KickHlsParser.parseMasterPlaylist(
                noExtMediaM3u8,
                "https://fa723.us-west-2.playback.live-video.net/api/video/v1/master.m3u8"
            )
            assertEquals("原画 (1080p)", parsedNoMedia.single().quality.name)

            // 3. When room.extraData["chatroomId"] is present & Pusher key is already cached -> 0 channel/realtime HTTP calls
            val channelCalls = AtomicInteger(0)
            val realtimeCalls = AtomicInteger(0)
            val subscribedChannels = CopyOnWriteArrayList<String>()

            val cachingMock = object : OkHttpClient() {
                private val delegate = OkHttpClient.Builder()
                    .addInterceptor(Interceptor { chain ->
                        val req = chain.request()
                        when (req.url.encodedPath) {
                            "/api/v1/realtime/connection" -> {
                                realtimeCalls.incrementAndGet()
                                jsonResponse(
                                    req,
                                    """{"data":{"connections":[{"provider":"pusher","credentials":{"app_key":"cached_key_777","cluster":"us2"}}]}}"""
                                )
                            }
                            else -> {
                                channelCalls.incrementAndGet()
                                jsonResponse(req, "{}", code = 500)
                            }
                        }
                    })
                    .build()

                override fun newCall(request: Request) = delegate.newCall(request)

                override fun newWebSocket(request: Request, listener: WebSocketListener): WebSocket {
                    val ws = object : WebSocket {
                        override fun request(): Request = request
                        override fun queueSize(): Long = 0L
                        override fun send(bytes: ByteString): Boolean = true
                        override fun cancel() {}
                        override fun close(code: Int, reason: String?): Boolean = true
                        override fun send(text: String): Boolean {
                            if (text.contains("pusher:subscribe")) {
                                subscribedChannels.add(text)
                                listener.onMessage(this, """{"event":"pusher_internal:subscription_succeeded","data":"{}"}""")
                            }
                            return true
                        }
                    }
                    listener.onOpen(
                        ws,
                        Response.Builder()
                            .request(request)
                            .protocol(Protocol.HTTP_1_1)
                            .code(101)
                            .message("Switching Protocols")
                            .body(ByteArray(0).toResponseBody(null))
                            .build()
                    )
                    listener.onMessage(ws, """{"event":"pusher:connection_established","data":"{}"}""")
                    return ws
                }
            }

            val extractor = KickExtractor(httpClient = cachingMock)
            extractor.clearMemoryCaches()

            val roomWithChatroom = LiveRoom(
                platform = Platform.KICK,
                roomId = "xqc",
                realRoomId = "668",
                title = "Live",
                streamerName = "xQc",
                extraData = mapOf("channelId" to "668", "chatroomId" to "999888")
            )

            // First Danmaku connection negotiates Pusher key once and makes 0 channel detail calls
            for (round in 1..2) {
                val client = extractor.createDanmakuClient(roomWithChatroom)
                val connected = CompletableDeferred<Unit>()
                val job = launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
                    client.events.collect { if (it is DanmakuEvent.Connected) connected.complete(Unit) }
                }
                client.connect()
                withTimeout(3_000L) { connected.await() }
                client.disconnect()
                job.cancel()
            }

            assertEquals(0, channelCalls.get())
            assertEquals("Second connection must reuse cached Pusher key", 1, realtimeCalls.get())
            assertEquals(2, subscribedChannels.size)
            assertTrue(subscribedChannels.all { it.contains("chatrooms.999888.v2") })
        }

    @Test
    fun `validateLivestreamObject rejects malformed viewer_count object and missing live evidence without caching and never defaults to LIVE`() =
        runBlocking {
            val channelHits = AtomicInteger(0)
            var currentBody = """{"id": 123, "slug": "xqc", "livestream": {"viewer_count": {}}}"""

            val client = OkHttpClient.Builder()
                .addInterceptor(Interceptor { chain ->
                    val req = chain.request()
                    if (req.url.encodedPath.startsWith("/api/v2/channels/")) {
                        channelHits.incrementAndGet()
                        jsonResponse(req, currentBody, code = 200)
                    } else {
                        error("Unexpected URL: ${req.url}")
                    }
                })
                .build()

            val extractor = KickExtractor(httpClient = client)

            // 1. Exact Codex Round 6 Repro: {"id": 123, "slug": "xqc", "livestream": {"viewer_count": {}}}
            // Must fail with transient IOException, MUST NOT be cached, and MUST NEVER return LIVE!
            val firstRes = extractor.getRoomDetail("xqc")
            assertTrue("Malformed viewer_count object must fail, got $firstRes", firstRes.isFailure)
            assertTrue(
                "Malformed viewer_count object must throw transient IOException, got ${firstRes.exceptionOrNull()}",
                firstRes.exceptionOrNull() is IOException
            )
            assertFalse(
                "Malformed viewer_count object must not throw RoomUnavailableException",
                firstRes.exceptionOrNull() is RoomUnavailableException
            )
            assertEquals(1, channelHits.get())

            // Second request MUST hit network again (proving invalid payload was NEVER cached!)
            val secondRes = extractor.getRoomDetail("xqc")
            assertTrue(secondRes.isFailure)
            assertTrue(secondRes.exceptionOrNull() is IOException)
            assertEquals("Invalid livestream payload must NOT be cached", 2, channelHits.get())

            // resolvePlayableStream must also reject as transient IOException and hit network
            val streamRes = extractor.resolvePlayableStream("xqc")
            assertTrue(streamRes.isFailure)
            assertTrue(streamRes.exceptionOrNull() is IOException)
            assertEquals(3, channelHits.get())

            // 2. Additional malformed livestream objects: invalid field types or missing both is_live and id
            val invalidPayloads = listOf(
                """{"id": 123, "slug": "xqc", "livestream": {"viewer_count": 42}}""",
                """{"id": 123, "slug": "xqc", "livestream": {"session_title": "No ID or is_live"}}""",
                """{"id": 123, "slug": "xqc", "livestream": {"id": 999, "viewer_count": {}}}""",
                """{"id": 123, "slug": "xqc", "livestream": {"id": 999, "is_live": true, "viewer_count": -1}}""",
                """{"id": 123, "slug": "xqc", "livestream": {"id": 999, "is_live": true, "viewers": true}}""",
                """{"id": 123, "slug": "xqc", "livestream": {"id": 999, "is_live": true, "viewer_count": "42"}}""",
                """{"id": 123, "slug": "xqc", "livestream": {"id": 0, "is_live": true}}""",
                """{"id": 123, "slug": "xqc", "livestream": {"id": {}, "is_live": true}}""",
                """{"id": 123, "slug": "xqc", "livestream": {"id": null, "is_live": true}}""",
                """{"id": 123, "slug": "xqc", "livestream": {"id": 999, "is_live": true, "session_title": {}}}""",
                """{"id": 123, "slug": "xqc", "livestream": {"id": 999, "is_live": true, "title": 123}}""",
                """{"id": 123, "slug": "xqc", "livestream": {"id": 999, "is_live": true, "playback_url": []}}"""
            )
            for (payload in invalidPayloads) {
                currentBody = payload
                val beforeHits = channelHits.get()
                val res = extractor.getRoomDetail("xqc")
                assertTrue("Expected failure for $payload, got $res", res.isFailure)
                assertTrue(
                    "Expected transient IOException for $payload, got ${res.exceptionOrNull()}",
                    res.exceptionOrNull() is IOException
                )
                assertEquals("Must hit network for uncached invalid payload $payload", beforeHits + 1, channelHits.get())
            }

            // 3. Control: valid live object succeeds as LIVE
            currentBody = """{"id": 123, "slug": "xqc", "livestream": {"id": 999, "is_live": true, "session_title": "Live", "viewer_count": 42}}"""
            val validLive = extractor.getRoomDetail("xqc").getOrThrow()
            assertEquals(LiveStatus.LIVE, validLive.status)
            assertEquals("Live", validLive.title)
            assertEquals(42L, validLive.viewerCount)
            assertEquals("999", validLive.extraData["livestreamId"])

            // 4. Control: valid explicit is_live=false succeeds as OFFLINE (never defaults to LIVE)
            currentBody = """{"id": 124, "slug": "xqc_off", "livestream": {"id": 1000, "is_live": false, "session_title": "Ended"}}"""
            val validOffline = extractor.getRoomDetail("xqc_off").getOrThrow()
            assertEquals(LiveStatus.OFFLINE, validOffline.status)
            assertEquals(0L, validOffline.viewerCount)
        }

    @Test
    fun `validateLivestreamObject rejects overflow negative non-numeric and non-positive livestream id strings without caching`() =
        runBlocking {
            val fixedClockMs = 1_800_000_000_000L
            val channelHits = AtomicInteger(0)
            var currentBody = """{"id": 123, "slug": "xqc", "livestream": {"id": "-9223372036854775809"}}"""

            val client = OkHttpClient.Builder()
                .addInterceptor(Interceptor { chain ->
                    val req = chain.request()
                    if (req.url.encodedPath.startsWith("/api/v2/channels/")) {
                        channelHits.incrementAndGet()
                        jsonResponse(req, currentBody, code = 200)
                    } else {
                        error("Unexpected URL: ${req.url}")
                    }
                })
                .build()

            val extractor = KickExtractor(httpClient = client, clockMs = { fixedClockMs })

            // 1. Exact Codex Round 7 Repro:
            // HTTP 200 {"id": 123, "slug": "xqc", "livestream": {"id": "-9223372036854775809"}} (no is_live)
            // Must fail with transient IOException and MUST NOT be cached as LIVE!
            val overflowDetail = extractor.getRoomDetail("xqc")
            assertTrue("Negative overflow livestream.id must fail, got $overflowDetail", overflowDetail.isFailure)
            assertTrue(
                "Expected transient IOException, got ${overflowDetail.exceptionOrNull()}",
                overflowDetail.exceptionOrNull() is IOException
            )
            assertFalse(
                "Invalid livestream.id must not be misclassified as RoomUnavailableException",
                overflowDetail.exceptionOrNull() is RoomUnavailableException
            )
            assertEquals(1, channelHits.get())

            val overflowStream = extractor.resolvePlayableStream("xqc")
            assertTrue(overflowStream.isFailure)
            assertTrue(overflowStream.exceptionOrNull() is IOException)
            assertEquals("Invalid livestream.id must NOT be cached across calls", 2, channelHits.get())

            // Next response at the exact same clock timestamp returning livestream: null immediately yields OFFLINE
            currentBody = """{"id": 123, "slug": "xqc", "livestream": null}"""
            val immediateOffline = extractor.getRoomDetail("xqc").getOrThrow()
            assertEquals(LiveStatus.OFFLINE, immediateOffline.status)
            assertEquals(3, channelHits.get())

            // Clear cache and test all invalid livestream.id string & numeric formats (all rejected, never cached)
            val invalidIds = listOf(
                """"-9223372036854775809"""",
                """"0"""",
                """0""",
                """"-5"""",
                """-5""",
                """"-1"""",
                """"+123"""",
                """"0123"""",
                """"not_a_number"""",
                """"abc"""",
                """"null"""",
                """""""",
                """"   """",
                """"99999999999999999999999"""",
                """"9223372036854775808"""",
                """9223372036854775808""",
                """"12.3"""",
                """12.3""",
                """12.0""",
                """1e5""",
                """true""",
                """false"""
            )
            for ((idx, badIdJson) in invalidIds.withIndex()) {
                val slug = "badid_$idx"
                currentBody = """{"id": 123, "slug": "$slug", "livestream": {"id": $badIdJson}}"""
                val before = channelHits.get()
                val res = extractor.getRoomDetail(slug)
                assertTrue("Expected failure for id=$badIdJson, got $res", res.isFailure)
                assertTrue(
                    "Expected IOException for id=$badIdJson, got ${res.exceptionOrNull()}",
                    res.exceptionOrNull() is IOException
                )
                assertEquals("First attempt for $badIdJson must hit network", before + 1, channelHits.get())

                // Immediately confirm it was NOT cached by following with livestream: null
                currentBody = """{"id": 123, "slug": "$slug", "livestream": null}"""
                val nextRes = extractor.getRoomDetail(slug).getOrThrow()
                assertEquals(LiveStatus.OFFLINE, nextRes.status)
                assertEquals("Uncached invalid id=$badIdJson must allow immediate fresh fetch", before + 2, channelHits.get())
            }

            // 2. Controls: valid positive 64-bit integer string ("123456"), number (123456), and Long.MAX_VALUE -> accepted as LIVE!
            currentBody = """{"id": 123, "slug": "valid_str_id", "livestream": {"id": "123456"}}"""
            val validStrRoom = extractor.getRoomDetail("valid_str_id").getOrThrow()
            assertEquals(LiveStatus.LIVE, validStrRoom.status)
            assertEquals("123456", validStrRoom.extraData["livestreamId"])

            currentBody = """{"id": 124, "slug": "valid_num_id", "livestream": {"id": 123456}}"""
            val validNumRoom = extractor.getRoomDetail("valid_num_id").getOrThrow()
            assertEquals(LiveStatus.LIVE, validNumRoom.status)
            assertEquals("123456", validNumRoom.extraData["livestreamId"])

            currentBody = """{"id": 125, "slug": "valid_max_id", "livestream": {"id": "9223372036854775807"}}"""
            val validMaxRoom = extractor.getRoomDetail("valid_max_id").getOrThrow()
            assertEquals(LiveStatus.LIVE, validMaxRoom.status)
            assertEquals("9223372036854775807", validMaxRoom.extraData["livestreamId"])
        }

    @Test
    fun `resolvePlayableStream expands EXT-X-DEFINE NAME and QUERYPARAM in variant URIs and flags external demuxed audio`() =
        runBlocking {
            val defaultSignedMasterUrl =
                "https://fa723fc1b171.us-west-2.playback.live-video.net/api/video/v1/us-west-2.196.channel.DEF.m3u8?token=sig"

            // 1) Exact Codex Round 22 #7 P2-4 Repro: #EXT-X-DEFINE:NAME="clip",VALUE="blue"
            //    with sole video variant URI /video.m3u8?clip={$clip} referencing required external audio.
            val defineNameExternalM3u8 = """
                #EXTM3U
                #EXT-X-DEFINE:NAME="clip",VALUE="blue"
                #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="aud",NAME="English",DEFAULT=YES,AUTOSELECT=YES,URI="/audio.m3u8?clip={${'$'}clip}"
                #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="audio_only",NAME="Audio Only",DEFAULT=NO,AUTOSELECT=NO,URI="/audio_only.m3u8?clip={${'$'}clip}"
                #EXT-X-MEDIA:TYPE=VIDEO,GROUP-ID="chunked",NAME="1080p60",AUTOSELECT=YES,DEFAULT=YES
                #EXT-X-STREAM-INF:BANDWIDTH=9035000,RESOLUTION=1920x1080,CODECS="avc1.640033",VIDEO="chunked",AUDIO="aud",FRAME-RATE=60.000
                /video.m3u8?clip={${'$'}clip}
            """.trimIndent()

            // 2) #EXT-X-DEFINE:QUERYPARAM="clip" on ?clip=a+b WITH remote http:// -> https:// upgrade!
            val defineQueryParamHttpUpgradeExternalM3u8 = """
                #EXTM3U
                #EXT-X-DEFINE:QUERYPARAM="clip"
                #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="aud",NAME="English",DEFAULT=YES,AUTOSELECT=YES,URI="http://cdn.live-video.net/v1/audio.m3u8?clip={${'$'}clip}"
                #EXT-X-MEDIA:TYPE=VIDEO,GROUP-ID="chunked",NAME="1080p60",AUTOSELECT=YES,DEFAULT=YES
                #EXT-X-STREAM-INF:BANDWIDTH=9035000,RESOLUTION=1920x1080,CODECS="avc1.640033",VIDEO="chunked",AUDIO="aud",FRAME-RATE=60.000
                http://cdn.live-video.net/v1/video.m3u8?clip={${'$'}clip}
            """.trimIndent()

            // 3) Chained #EXT-X-DEFINE + unresolved higher-resolution variant skipped cleanly
            val defineChainedAndUnresolvedM3u8 = """
                #EXTM3U
                #EXT-X-DEFINE:NAME="base",VALUE="blue"
                #EXT-X-DEFINE:NAME="clip",VALUE="{${'$'}base}_hd"
                #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="aud",NAME="English",DEFAULT=YES,AUTOSELECT=YES,URI="/audio.m3u8?clip={${'$'}clip}"
                #EXT-X-MEDIA:TYPE=VIDEO,GROUP-ID="chunked",NAME="1080p60",AUTOSELECT=YES,DEFAULT=YES
                #EXT-X-STREAM-INF:BANDWIDTH=18000000,RESOLUTION=3840x2160,CODECS="avc1.640033",AUDIO="aud",FRAME-RATE=60.000
                /video_4k.m3u8?clip={${'$'}missing}
                #EXT-X-STREAM-INF:BANDWIDTH=9035000,RESOLUTION=1920x1080,CODECS="avc1.640033",VIDEO="chunked",AUDIO="aud",FRAME-RATE=60.000
                /video.m3u8?clip={${'$'}clip}
            """.trimIndent()

            // 4) Muxed control with #EXT-X-DEFINE:NAME="clip",VALUE="blue"
            val defineNameMuxedControlM3u8 = """
                #EXTM3U
                #EXT-X-DEFINE:NAME="clip",VALUE="blue"
                #EXT-X-MEDIA:TYPE=VIDEO,GROUP-ID="chunked",NAME="1080p60",AUTOSELECT=YES,DEFAULT=YES
                #EXT-X-STREAM-INF:BANDWIDTH=9035000,RESOLUTION=1920x1080,CODECS="avc1.640033,mp4a.40.2",VIDEO="chunked",FRAME-RATE=60.000
                /video.m3u8?clip={${'$'}clip}
            """.trimIndent()

            var activeMasterM3u8 = defineNameExternalM3u8
            var redirectedMasterUrlOverride: String? = null
            val mockClient = OkHttpClient.Builder()
                .addInterceptor(Interceptor { chain ->
                    val req = chain.request()
                    when {
                        req.url.encodedPath.startsWith("/api/v2/channels/") -> {
                            val slug = req.url.encodedPath.substringAfterLast('/')
                            jsonResponse(
                                req,
                                """
                                {
                                  "id": 1009,
                                  "slug": "$slug",
                                  "playback_url": "$defaultSignedMasterUrl",
                                  "livestream": { "id": 9009, "is_live": true, "session_title": "EXT-X-DEFINE URI Test" }
                                }
                                """.trimIndent()
                            )
                        }
                        req.url.host.endsWith("live-video.net") -> {
                            val effectiveReq = redirectedMasterUrlOverride?.let { target ->
                                req.newBuilder().url(target).build()
                            } ?: req
                            Response.Builder()
                                .request(effectiveReq)
                                .protocol(Protocol.HTTP_1_1)
                                .code(200)
                                .message("OK")
                                .body(activeMasterM3u8.toResponseBody("application/vnd.apple.mpegurl".toMediaType()))
                                .build()
                        }
                        else -> jsonResponse(req, "{}", code = 404)
                    }
                })
                .build()

            val extractor = KickExtractor(httpClient = mockClient)

            // Case 1: NAME/VALUE expansion on variant URI + external audio detection
            val nameExternal = extractor.resolvePlayableStream("defkick1").getOrThrow()
            assertEquals(
                "https://fa723fc1b171.us-west-2.playback.live-video.net/video.m3u8?clip=blue",
                nameExternal.url
            )
            assertEquals(
                "https://fa723fc1b171.us-west-2.playback.live-video.net/video.m3u8?clip=blue",
                nameExternal.candidateUrls.single().url
            )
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
            val audioOnly = extractor.resolvePlayableStream("defkick1", preferredQualityId = "audio_only").getOrThrow()
            assertEquals(
                "https://fa723fc1b171.us-west-2.playback.live-video.net/audio_only.m3u8?clip=blue",
                audioOnly.url
            )
            assertEquals(
                "https://fa723fc1b171.us-west-2.playback.live-video.net/audio_only.m3u8?clip=blue",
                audioOnly.candidateUrls.single().url
            )
            assertFalse(audioOnly.hasExternalDemuxedAudio)
            assertFalse(audioOnly.candidateUrls.single().hasExternalDemuxedAudio)

            // Case 2: QUERYPARAM="clip" with ?clip=a+b + remote http:// -> https:// upgrade!
            activeMasterM3u8 = defineQueryParamHttpUpgradeExternalM3u8
            redirectedMasterUrlOverride =
                "https://fa723fc1b171.us-west-2.playback.live-video.net/api/video/v1/final.m3u8?clip=a+b"
            val queryParamExternal = extractor.resolvePlayableStream("defkick2").getOrThrow()
            assertEquals("https://cdn.live-video.net/v1/video.m3u8?clip=a+b", queryParamExternal.url)
            assertEquals("https://cdn.live-video.net/v1/video.m3u8?clip=a+b", queryParamExternal.candidateUrls.single().url)
            assertFalse(queryParamExternal.url.contains("{\$"))
            assertTrue(
                "PlayableStream must flag external demuxed audio after QUERYPARAM ?clip=a+b + HTTP->HTTPS upgrade",
                queryParamExternal.hasExternalDemuxedAudio
            )
            assertTrue(
                "StreamCandidateUrl must flag external demuxed audio after QUERYPARAM ?clip=a+b + HTTP->HTTPS upgrade",
                queryParamExternal.candidateUrls.single().hasExternalDemuxedAudio
            )

            // Case 3: Chained #EXT-X-DEFINE + unresolved 4K variant skipped cleanly
            activeMasterM3u8 = defineChainedAndUnresolvedM3u8
            redirectedMasterUrlOverride = null
            val chainedExternal = extractor.resolvePlayableStream("defkick3").getOrThrow()
            assertEquals(
                "https://fa723fc1b171.us-west-2.playback.live-video.net/video.m3u8?clip=blue_hd",
                chainedExternal.url
            )
            assertEquals(
                "https://fa723fc1b171.us-west-2.playback.live-video.net/video.m3u8?clip=blue_hd",
                chainedExternal.candidateUrls.single().url
            )
            assertEquals(1, chainedExternal.qualities.size)
            assertTrue(chainedExternal.hasExternalDemuxedAudio)
            assertTrue(chainedExternal.candidateUrls.single().hasExternalDemuxedAudio)

            // Case 4: Muxed control expands URI cleanly and keeps hasExternalDemuxedAudio == false
            activeMasterM3u8 = defineNameMuxedControlM3u8
            val muxedControl = extractor.resolvePlayableStream("defkick4").getOrThrow()
            assertEquals(
                "https://fa723fc1b171.us-west-2.playback.live-video.net/video.m3u8?clip=blue",
                muxedControl.url
            )
            assertEquals(
                "https://fa723fc1b171.us-west-2.playback.live-video.net/video.m3u8?clip=blue",
                muxedControl.candidateUrls.single().url
            )
            assertFalse(muxedControl.hasExternalDemuxedAudio)
            assertFalse(muxedControl.candidateUrls.single().hasExternalDemuxedAudio)
        }

    private fun jsonResponse(
        request: Request,
        body: String,
        code: Int = 200
    ): Response = Response.Builder()
        .request(request)
        .protocol(Protocol.HTTP_1_1)
        .code(code)
        .message(if (code in 200..299) "OK" else "Error")
        .body(body.toResponseBody("application/json; charset=utf-8".toMediaType()))
        .build()
}
