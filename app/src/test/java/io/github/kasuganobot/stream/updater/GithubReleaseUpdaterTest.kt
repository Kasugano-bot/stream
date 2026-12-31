package io.github.kasuganobot.stream.updater

import android.content.ContextWrapper
import com.sun.net.httpserver.HttpServer
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.net.InetSocketAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.CRC32
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.buffer
import okio.source
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class GithubReleaseUpdaterTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun phoneUpdatesPagePastConsecutiveTvReleasesAndMislabelledLatest() = runBlocking {
        for (status in listOf(200, 404)) {
            val pages = mutableListOf<String>()
            val tvOnly = """{"tag_name":"v2.0.0","assets":[{"name":"PureStream-TV-release.apk"}]}"""
            val recent = (1..5).joinToString(",", "[", "]") { """{"tag_name":"v2.1.0-TV.$it"}""" }
            val client = OkHttpClient.Builder().addInterceptor { chain ->
                val request = chain.request()
                val latest = request.url.encodedPath.endsWith("/latest")
                val page = if (latest) "latest" else request.url.queryParameter("page") ?: "1"
                pages.add(page)
                val body = when (page) {
                    "latest" -> tvOnly
                    "1" -> recent
                    else -> """[{"tag_name":"v1.5.1","assets":[{"name":"PureStream-v1.5.1-universal.apk",
                        "browser_download_url":"https://example.org/app.apk"}]}]"""
                }
                Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                    .code(if (latest) status else 200).message("Test")
                    .body(body.toResponseBody("application/json".toMediaType())).build()
            }.build()
            val updater = GithubReleaseUpdater(
                context = TestCacheContext(tempFolder.newFolder("phone-$status")),
                httpClient = client, currentVersionName = "1.4.10", apiBaseUrl = "https://api.github.com"
            )
            val info = updater.checkForUpdate("owner", "repo", "", force = true).getOrThrow()
            assertTrue(info.hasUpdate)
            assertEquals("v1.5.1", info.latestTagName)
            assertEquals(listOf("latest", "1", "2"), pages)
        }
    }

    @Test
    fun phoneUpdatesExcludeTvTagsAssetsAndRenamedTvArchives() {
        val phone = GithubReleaseUpdater.GithubReleaseDto(tagName = "v1.5.0")
        val tv = phone.copy(tagName = "v1.6.0-tv.1", prerelease = true)
        assertEquals(phone, GithubReleaseUpdater.selectNewestRelease(listOf(tv, phone)))
        assertNull(GithubReleaseUpdater.selectNewestRelease(listOf(tv)))
        val assets = listOf(
            "PureStream-v1.6.0-tv.1-release.apk", "PureStream-v1.6.0-tv-release.apk",
            "PureStream-TV-universal-release.apk", "PureStream-v1.5.0-universal-release.apk"
        ).map { GithubReleaseUpdater.GithubAssetDto(name = it) }
        assertEquals(listOf(assets.last()), GithubReleaseUpdater.rankCompatibleApkAssets(assets))
        val file = tempFolder.newFile("universal.apk")
        file.writeBytes(buildMinimalApkZipBytes(manifestBytes = buildBinaryAndroidManifest(packageName = "io.github.kasuganobot.stream.tv")))
        val error = GithubReleaseUpdater.validateApkArchive(file, expectedPackage = "io.github.kasuganobot.stream")
        assertTrue(error.orEmpty().contains("包名"))
        assertNull(GithubReleaseUpdater.validateApkArchive(file, expectedPackage = "io.github.kasuganobot.stream.tv"))
    }

    @Test
    fun onlyPhoneApkIsOfferedFromCombinedReleaseInAnyOrder() {
        val names = listOf(
            "PureStream-v1.5.0-universal-release.apk",
            "PureStream-v1.5.0-tv-release.apk",
            "PureStream-v1.5.0-macos-arm64.zip"
        )
        val all = (names + names.map { "$it.sha256" }).map { GithubReleaseUpdater.GithubAssetDto(name = it) }
        for (assets in listOf(all, all.reversed())) {
            val release = GithubReleaseUpdater.GithubReleaseDto(tagName = "v1.5.0", assets = assets)
            assertEquals(release, GithubReleaseUpdater.selectNewestRelease(listOf(release)))
            assertEquals(listOf(all.first()), GithubReleaseUpdater.rankCompatibleApkAssets(assets))
        }
        assertTrue(GithubReleaseUpdater.rankCompatibleApkAssets(all.drop(1)).isEmpty())
    }

    private class TestCacheContext(private val testCacheDir: File) : ContextWrapper(null) {
        override fun getCacheDir(): File = testCacheDir
        override fun getPackageName(): String = "io.github.kasuganobot.stream"
    }

    private data class AxmlAttrSpec(
        val namespace: String? = null,
        val name: String,
        val resId: Int = 0,
        val stringValue: String? = null,
        val boolValue: Boolean? = null,
        val intValue: Int? = null,
        val customValueType: Int? = null,
        val customValueData: Int = 0,
        val rawValueWithNonStringType: String? = null,
        val stripName: Boolean = false
    )

    private fun ByteArrayOutputStream.writeU16Le(v: Int) {
        write(v and 0xFF)
        write((v ushr 8) and 0xFF)
    }

    private fun ByteArrayOutputStream.writeI32Le(v: Int) {
        write(v and 0xFF)
        write((v ushr 8) and 0xFF)
        write((v ushr 16) and 0xFF)
        write((v ushr 24) and 0xFF)
    }

    /**
     * Generates a real Android Binary XML (`AXML`) `AndroidManifest.xml` payload conforming to
     * AOSP `ResourceTypes.h` (`RES_XML_TYPE` + UTF-16LE or UTF-8 `RES_STRING_POOL_TYPE` +
     * optional `RES_XML_RESOURCE_MAP_TYPE` + `<manifest>` + optional `<application>`).
     */
    private fun buildBinaryAndroidManifest(
        packageName: String? = "io.github.kasuganobot.stream",
        split: String? = null,
        configForSplit: String? = null,
        isFeatureSplit: Boolean? = null,
        manifestIsSplitRequired: Boolean? = null,
        requiredSplitTypes: String? = null,
        includeApplication: Boolean = true,
        isSplitRequired: Boolean? = null,
        debuggable: Boolean? = null,
        utf8StringPool: Boolean = false,
        stripAttrNamesWithResId: Boolean = false,
        extraManifestAttrs: List<AxmlAttrSpec> = emptyList(),
        extraAppAttrs: List<AxmlAttrSpec> = emptyList(),
        manifestElementNamespace: String? = null,
        applicationElementNamespace: String? = null,
        usesSdkElements: List<Pair<String?, List<AxmlAttrSpec>>> = emptyList(),
        usesSdkExtensionSdkChildren: List<List<AxmlAttrSpec>> = emptyList(),
        manifestExtensionSdkChildren: List<List<AxmlAttrSpec>> = emptyList(),
        applicationExtensionSdkChildren: List<List<AxmlAttrSpec>> = emptyList()
    ): ByteArray {
        val androidNs = "http://schemas.android.com/apk/res/android"
        val manifestAttrs = buildList {
            if (packageName != null) {
                add(AxmlAttrSpec(name = "package", stringValue = packageName))
            }
            if (split != null) {
                add(AxmlAttrSpec(name = "split", stringValue = split))
            }
            if (configForSplit != null) {
                add(AxmlAttrSpec(name = "configForSplit", stringValue = configForSplit))
            }
            if (isFeatureSplit != null) {
                add(
                    AxmlAttrSpec(
                        namespace = androidNs,
                        name = "isFeatureSplit",
                        resId = 0x0101055b,
                        boolValue = isFeatureSplit,
                        stripName = stripAttrNamesWithResId
                    )
                )
            }
            if (manifestIsSplitRequired != null) {
                add(
                    AxmlAttrSpec(
                        namespace = androidNs,
                        name = "isSplitRequired",
                        resId = 0x01010591,
                        boolValue = manifestIsSplitRequired,
                        stripName = stripAttrNamesWithResId
                    )
                )
            }
            if (requiredSplitTypes != null) {
                add(
                    AxmlAttrSpec(
                        namespace = androidNs,
                        name = "requiredSplitTypes",
                        resId = 0x0101064e,
                        stringValue = requiredSplitTypes,
                        stripName = stripAttrNamesWithResId
                    )
                )
            }
            addAll(extraManifestAttrs)
        }
        val appAttrs = buildList {
            if (isSplitRequired != null) {
                add(
                    AxmlAttrSpec(
                        namespace = androidNs,
                        name = "isSplitRequired",
                        resId = 0x01010591,
                        boolValue = isSplitRequired,
                        stripName = stripAttrNamesWithResId
                    )
                )
            }
            if (debuggable != null) {
                add(
                    AxmlAttrSpec(
                        namespace = androidNs,
                        name = "debuggable",
                        resId = 0x0101000f,
                        boolValue = debuggable,
                        stripName = stripAttrNamesWithResId
                    )
                )
            }
            addAll(extraAppAttrs)
        }

        // Build string pool (attributes with resource IDs placed first so RES_XML_RESOURCE_MAP aligns)
        val strings = ArrayList<String>()
        val resMap = ArrayList<Int>()
        val attrNameIndexMap = HashMap<AxmlAttrSpec, Int>()
        val allUsesSdkAttrs = usesSdkElements.flatMap { it.second }
        val allExtensionSdkAttrs = usesSdkExtensionSdkChildren.flatten() +
            manifestExtensionSdkChildren.flatten() +
            applicationExtensionSdkChildren.flatten()
        val allAttrs = manifestAttrs + appAttrs + allUsesSdkAttrs + allExtensionSdkAttrs

        for (spec in allAttrs) {
            if (spec.resId != 0) {
                val idx = strings.size
                strings.add(if (spec.stripName) "" else spec.name)
                resMap.add(spec.resId)
                attrNameIndexMap[spec] = idx
            }
        }
        fun intern(s: String): Int {
            val existing = strings.indexOf(s)
            // Avoid colliding with resource-mapped stripped slots
            if (existing >= resMap.size) return existing
            val idx = strings.size
            strings.add(s)
            return idx
        }
        for (spec in allAttrs) {
            if (spec.resId == 0) {
                attrNameIndexMap[spec] = intern(spec.name)
            }
            spec.namespace?.let { intern(it) }
            spec.stringValue?.let { intern(it) }
            spec.rawValueWithNonStringType?.let { intern(it) }
        }
        val manifestTagIdx = intern("manifest")
        val applicationTagIdx = if (includeApplication) intern("application") else -1
        val usesSdkTagIdx = if (usesSdkElements.isNotEmpty() || usesSdkExtensionSdkChildren.isNotEmpty()) intern("uses-sdk") else -1
        val extensionSdkTagIdx = if (
            usesSdkExtensionSdkChildren.isNotEmpty() ||
            manifestExtensionSdkChildren.isNotEmpty() ||
            applicationExtensionSdkChildren.isNotEmpty()
        ) {
            intern("extension-sdk")
        } else {
            -1
        }
        val manifestElemNsIdx = manifestElementNamespace?.let { intern(it) } ?: -1
        val appElemNsIdx = applicationElementNamespace?.let { intern(it) } ?: -1
        val usesSdkElemNsIndices = usesSdkElements.map { (ns, _) -> ns?.let { intern(it) } ?: -1 }

        // 1. Encode RES_STRING_POOL_TYPE chunk
        val stringDataOut = ByteArrayOutputStream()
        val stringOffsets = IntArray(strings.size)
        for ((i, s) in strings.withIndex()) {
            stringOffsets[i] = stringDataOut.size()
            if (utf8StringPool) {
                val utf8Bytes = s.toByteArray(Charsets.UTF_8)
                val u16Len = s.length
                if (u16Len >= 0x80) {
                    stringDataOut.write(((u16Len ushr 8) and 0x7F) or 0x80)
                    stringDataOut.write(u16Len and 0xFF)
                } else {
                    stringDataOut.write(u16Len)
                }
                if (utf8Bytes.size >= 0x80) {
                    stringDataOut.write(((utf8Bytes.size ushr 8) and 0x7F) or 0x80)
                    stringDataOut.write(utf8Bytes.size and 0xFF)
                } else {
                    stringDataOut.write(utf8Bytes.size)
                }
                stringDataOut.write(utf8Bytes)
                stringDataOut.write(0)
            } else {
                val u16Len = s.length
                if (u16Len >= 0x8000) {
                    stringDataOut.writeU16Le(((u16Len ushr 16) and 0x7FFF) or 0x8000)
                    stringDataOut.writeU16Le(u16Len and 0xFFFF)
                } else {
                    stringDataOut.writeU16Le(u16Len)
                }
                stringDataOut.write(s.toByteArray(Charsets.UTF_16LE))
                stringDataOut.writeU16Le(0)
            }
        }
        while (stringDataOut.size() % 4 != 0) {
            stringDataOut.write(0)
        }
        val stringDataBytes = stringDataOut.toByteArray()
        val spHeaderSize = 28
        val stringsStart = spHeaderSize + strings.size * 4
        val spTotalSize = stringsStart + stringDataBytes.size
        val spChunk = ByteArrayOutputStream().apply {
            writeU16Le(0x0001) // RES_STRING_POOL_TYPE
            writeU16Le(spHeaderSize)
            writeI32Le(spTotalSize)
            writeI32Le(strings.size)
            writeI32Le(0) // styleCount
            writeI32Le(if (utf8StringPool) (1 shl 8) else 0)
            writeI32Le(stringsStart)
            writeI32Le(0) // stylesStart
            for (off in stringOffsets) writeI32Le(off)
            write(stringDataBytes)
        }.toByteArray()

        // 2. Encode optional RES_XML_RESOURCE_MAP_TYPE chunk
        val resMapChunk = if (resMap.isNotEmpty()) {
            ByteArrayOutputStream().apply {
                writeU16Le(0x0180)
                writeU16Le(8)
                writeI32Le(8 + resMap.size * 4)
                for (id in resMap) writeI32Le(id)
            }.toByteArray()
        } else {
            ByteArray(0)
        }

        fun encodeStartElement(tagIdx: Int, attrs: List<AxmlAttrSpec>, elemNsIdx: Int = -1): ByteArray {
            val chunkSize = 16 + 20 + attrs.size * 20
            return ByteArrayOutputStream().apply {
                writeU16Le(0x0102) // RES_XML_START_ELEMENT_TYPE
                writeU16Le(16) // headerSize
                writeI32Le(chunkSize)
                writeI32Le(1) // lineNumber
                writeI32Le(-1) // comment
                writeI32Le(elemNsIdx) // ns
                writeI32Le(tagIdx) // name
                writeU16Le(20) // attributeStart
                writeU16Le(20) // attributeSize
                writeU16Le(attrs.size) // attributeCount
                writeU16Le(0) // idIndex
                writeU16Le(0) // classIndex
                writeU16Le(0) // styleIndex
                for (attr in attrs) {
                    val nsIdx = attr.namespace?.let { intern(it) } ?: -1
                    val nameIdx = attrNameIndexMap.getValue(attr)
                    writeI32Le(nsIdx)
                    writeI32Le(nameIdx)
                    if (attr.customValueType != null) {
                        val rawIdx = attr.rawValueWithNonStringType?.let { intern(it) } ?: -1
                        writeI32Le(rawIdx) // rawValue
                        writeU16Le(8) // typedValue.size
                        write(0) // res0
                        write(attr.customValueType and 0xFF)
                        writeI32Le(attr.customValueData)
                    } else if (attr.stringValue != null) {
                        val valIdx = intern(attr.stringValue)
                        writeI32Le(valIdx) // rawValue
                        writeU16Le(8) // typedValue.size
                        write(0) // res0
                        write(0x03) // TYPE_STRING
                        writeI32Le(valIdx)
                    } else if (attr.intValue != null) {
                        val rawIdx = attr.rawValueWithNonStringType?.let { intern(it) } ?: -1
                        writeI32Le(rawIdx) // rawValue
                        writeU16Le(8) // typedValue.size
                        write(0) // res0
                        write(0x10) // TYPE_INT_DEC
                        writeI32Le(attr.intValue)
                    } else {
                        val rawIdx = attr.rawValueWithNonStringType?.let { intern(it) } ?: -1
                        val boolInt = if (attr.boolValue == true) -1 else 0
                        writeI32Le(rawIdx) // rawValue
                        writeU16Le(8) // typedValue.size
                        write(0) // res0
                        write(0x12) // TYPE_INT_BOOLEAN
                        writeI32Le(boolInt)
                    }
                }
            }.toByteArray()
        }

        fun encodeEndElement(tagIdx: Int, elemNsIdx: Int = -1): ByteArray {
            return ByteArrayOutputStream().apply {
                writeU16Le(0x0103) // RES_XML_END_ELEMENT_TYPE
                writeU16Le(16)
                writeI32Le(24)
                writeI32Le(2) // lineNumber
                writeI32Le(-1) // comment
                writeI32Le(elemNsIdx) // ns
                writeI32Le(tagIdx) // name
            }.toByteArray()
        }

        val body = ByteArrayOutputStream().apply {
            write(spChunk)
            write(resMapChunk)
            write(encodeStartElement(manifestTagIdx, manifestAttrs, manifestElemNsIdx))
            for ((idx, pair) in usesSdkElements.withIndex()) {
                val nsIdx = usesSdkElemNsIndices[idx]
                write(encodeStartElement(usesSdkTagIdx, pair.second, nsIdx))
                if (idx == 0) {
                    for (extAttrs in usesSdkExtensionSdkChildren) {
                        write(encodeStartElement(extensionSdkTagIdx, extAttrs))
                        write(encodeEndElement(extensionSdkTagIdx))
                    }
                }
                write(encodeEndElement(usesSdkTagIdx, nsIdx))
            }
            if (usesSdkElements.isEmpty() && usesSdkExtensionSdkChildren.isNotEmpty()) {
                write(encodeStartElement(usesSdkTagIdx, emptyList()))
                for (extAttrs in usesSdkExtensionSdkChildren) {
                    write(encodeStartElement(extensionSdkTagIdx, extAttrs))
                    write(encodeEndElement(extensionSdkTagIdx))
                }
                write(encodeEndElement(usesSdkTagIdx))
            }
            for (extAttrs in manifestExtensionSdkChildren) {
                write(encodeStartElement(extensionSdkTagIdx, extAttrs))
                write(encodeEndElement(extensionSdkTagIdx))
            }
            if (includeApplication) {
                write(encodeStartElement(applicationTagIdx, appAttrs, appElemNsIdx))
                for (extAttrs in applicationExtensionSdkChildren) {
                    write(encodeStartElement(extensionSdkTagIdx, extAttrs))
                    write(encodeEndElement(extensionSdkTagIdx))
                }
                write(encodeEndElement(applicationTagIdx, appElemNsIdx))
            }
            write(encodeEndElement(manifestTagIdx, manifestElemNsIdx))
        }.toByteArray()

        return ByteArrayOutputStream().apply {
            writeU16Le(0x0003) // RES_XML_TYPE
            writeU16Le(8)
            writeI32Le(8 + body.size)
            write(body)
        }.toByteArray()
    }

    private fun buildMinimalApkZipBytes(
        includeManifest: Boolean = true,
        nativeAbis: List<String> = emptyList(),
        manifestBytes: ByteArray? = null
    ): ByteArray {
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            if (includeManifest) {
                zos.putNextEntry(ZipEntry("AndroidManifest.xml"))
                zos.write(manifestBytes ?: buildBinaryAndroidManifest())
                zos.closeEntry()
            }
            for (abi in nativeAbis) {
                zos.putNextEntry(ZipEntry("lib/$abi/libfoo.so"))
                zos.write(byteArrayOf(0x7F, 0x45, 0x4C, 0x46))
                zos.closeEntry()
            }
        }
        return baos.toByteArray()
    }

    @Test
    fun `toReleaseUpdateInfo picks arm64-v8a APK over other ABIs and handles nullable JSON fields`() {
        val sampleJson = """
            {
              "tag_name": "v1.2.0",
              "name": null,
              "body": "### 更新内容\n- Android 17 120Hz 弹幕优化",
              "draft": false,
              "prerelease": false,
              "published_at": "2026-12-14T08:00:00Z",
              "html_url": "https://github.com/Kasugano-bot/stream/releases/tag/v1.2.0",
              "assets": [
                {
                  "id": 101,
                  "name": "PureStream-v1.2.0-armeabi-v7a-release.apk",
                  "size": 14000000,
                  "browser_download_url": "https://github.com/Kasugano-bot/stream/releases/download/v1.2.0/armeabi.apk",
                  "url": "https://api.github.com/repos/Kasugano-bot/stream/releases/assets/101"
                },
                {
                  "id": 102,
                  "name": "PureStream-v1.2.0-universal-release.apk.sha256",
                  "size": 96,
                  "browser_download_url": "https://github.com/Kasugano-bot/stream/releases/download/v1.2.0/sha256",
                  "url": "https://api.github.com/repos/Kasugano-bot/stream/releases/assets/102"
                },
                {
                  "id": 103,
                  "name": "PureStream-v1.2.0-arm64-v8a-release.apk",
                  "size": 16500000,
                  "browser_download_url": "https://github.com/Kasugano-bot/stream/releases/download/v1.2.0/arm64.apk",
                  "url": "https://api.github.com/repos/Kasugano-bot/stream/releases/assets/103"
                },
                {
                  "id": 104,
                  "name": "PureStream-v1.2.0-x86_64-release.apk",
                  "size": 17200000,
                  "browser_download_url": "https://github.com/Kasugano-bot/stream/releases/download/v1.2.0/x86_64.apk",
                  "url": "https://api.github.com/repos/Kasugano-bot/stream/releases/assets/104"
                }
              ]
            }
        """.trimIndent()

        val dto = GithubReleaseUpdater.parseSingleRelease(sampleJson)
        val info = GithubReleaseUpdater.toReleaseUpdateInfo(
            release = dto,
            currentVersion = "1.0.0",
            supportedAbis = listOf("arm64-v8a", "armeabi-v7a")
        )

        assertTrue(info.hasUpdate)
        assertEquals("v1.2.0", info.latestTagName)
        assertEquals("1.2.0", info.latestVersionName)
        assertEquals("v1.2.0", info.releaseTitle) // falls back to tag_name when name is null
        assertEquals("PureStream-v1.2.0-arm64-v8a-release.apk", info.apkAssetName)
        assertEquals(16500000L, info.apkSizeBytes)
        assertEquals(
            "https://github.com/Kasugano-bot/stream/releases/download/v1.2.0/arm64.apk",
            info.browserDownloadUrl
        )
        assertEquals(
            "https://api.github.com/repos/Kasugano-bot/stream/releases/assets/103",
            info.apiAssetUrl
        )
    }

    @Test
    fun `selectBestApkAsset prefers universal APK when no arm64 split exists`() {
        val assets = listOf(
            GithubReleaseUpdater.GithubAssetDto(
                id = 1,
                name = "PureStream-v1.1.0-x86_64-release.apk"
            ),
            GithubReleaseUpdater.GithubAssetDto(
                id = 2,
                name = "PureStream-v1.1.0-release.apk"
            )
        )
        val best = GithubReleaseUpdater.selectBestApkAsset(assets)
        assertNotNull(best)
        assertEquals("PureStream-v1.1.0-release.apk", best?.name)
    }

    @Test
    fun `isValidApkFile validates non-empty ZIP APK magic bytes 0x50 0x4B 0x03 0x04`() {
        val validApk = tempFolder.newFile("valid.apk").apply {
            writeBytes(byteArrayOf(0x50, 0x4B, 0x03, 0x04, 0x14, 0x00, 0x00, 0x00))
        }
        val emptyApk = tempFolder.newFile("empty.apk")
        val shortApk = tempFolder.newFile("short.apk").apply {
            writeBytes(byteArrayOf(0x50, 0x4B, 0x03))
        }
        val htmlErrorPage = tempFolder.newFile("login.apk").apply {
            writeText("<!DOCTYPE html><html><body>Not Found</body></html>")
        }

        assertTrue(GithubReleaseUpdater.isValidApkFile(validApk))
        assertFalse(GithubReleaseUpdater.isValidApkFile(emptyApk))
        assertFalse(GithubReleaseUpdater.isValidApkFile(shortApk))
        assertFalse(GithubReleaseUpdater.isValidApkFile(htmlErrorPage))
    }

    @Test
    fun `checkForUpdate falls back to releases list on 404 and reports Chinese hint when private or missing`() = runBlocking {
        // Case 1: /releases/latest -> 404, /releases?per_page=5 -> 200 with pre-release
        val preReleaseClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val path = chain.request().url.encodedPath
                val (code, body) = if (path.endsWith("/releases/latest")) {
                    404 to """{"message":"Not Found"}"""
                } else {
                    200 to """
                        [
                          {
                            "tag_name": "v1.1.0-rc.1",
                            "name": "1.1.0 RC1",
                            "body": "Pre-release changelog",
                            "draft": false,
                            "prerelease": true,
                            "assets": [
                              {
                                "id": 9,
                                "name": "PureStream-v1.1.0-rc.1-universal.apk",
                                "size": 1024,
                                "browser_download_url": "https://example.com/rc1.apk",
                                "url": "https://api.github.com/repos/o/r/releases/assets/9"
                              }
                            ]
                          }
                        ]
                    """.trimIndent()
                }
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(code)
                    .message(if (code == 200) "OK" else "Not Found")
                    .body(body.toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()

        val updater1 = GithubReleaseUpdater(
            context = TestCacheContext(tempFolder.newFolder("cache1")),
            httpClient = preReleaseClient,
            currentVersionName = "1.0.0",
            apiBaseUrl = "https://api.github.com"
        )
        val res1 = updater1.checkForUpdate(owner = "Kasugano-bot", repo = "stream", githubToken = "")
        assertTrue(res1.isSuccess)
        val state1 = updater1.state.value
        assertTrue(state1 is UpdateDownloadState.Available)
        assertEquals("v1.1.0-rc.1", (state1 as UpdateDownloadState.Available).info.latestTagName)

        // Case 2: Both /releases/latest and /releases?per_page=5 return 404 without token
        val private404Client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(404)
                    .message("Not Found")
                    .body("""{"message":"Not Found"}""".toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()

        val updater2 = GithubReleaseUpdater(
            context = TestCacheContext(tempFolder.newFolder("cache2")),
            httpClient = private404Client,
            currentVersionName = "1.0.0",
            apiBaseUrl = "https://api.github.com"
        )
        val res2 = updater2.checkForUpdate(owner = "Kasugano-bot", repo = "private-stream", githubToken = "")
        assertTrue(res2.isFailure)
        val state2 = updater2.state.value
        assertTrue(state2 is UpdateDownloadState.Error)
        val errState = state2 as UpdateDownloadState.Error
        assertTrue(errState.isPrivateOrNotFound)
        assertTrue(errState.message.contains("GitHub Token"))
        assertTrue(errState.message.contains("Public") || errState.message.contains("公开"))
    }

    @Test
    fun `downloadUpdate handles private repo API redirect stripping Authorization across ports and validates APK magic`() = runBlocking {
        val fakeApkPayload = buildMinimalApkZipBytes(
            includeManifest = true,
            nativeAbis = listOf("arm64-v8a")
        )

        val apiAuthHeader = AtomicReference<String?>()
        val apiAcceptHeader = AtomicReference<String?>()
        val cdnAuthHeader = AtomicReference<String?>("UNSET")

        // Server B simulates objects.githubusercontent.com (different origin port -> cross-origin in OkHttp)
        val cdnServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        cdnServer.createContext("/github-production-release-asset/purestream.apk") { exchange ->
            cdnAuthHeader.set(exchange.requestHeaders.getFirst("Authorization"))
            exchange.responseHeaders.add("Content-Type", "application/vnd.android.package-archive")
            exchange.sendResponseHeaders(200, fakeApkPayload.size.toLong())
            exchange.responseBody.use { it.write(fakeApkPayload) }
        }
        cdnServer.start()

        // Server A simulates api.github.com returning 302 redirect to Server B
        val apiServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val cdnPort = cdnServer.address.port
        apiServer.createContext("/repos/Kasugano-bot/stream/releases/assets/777") { exchange ->
            apiAuthHeader.set(exchange.requestHeaders.getFirst("Authorization"))
            apiAcceptHeader.set(exchange.requestHeaders.getFirst("Accept"))
            exchange.responseHeaders.add(
                "Location",
                "http://127.0.0.1:$cdnPort/github-production-release-asset/purestream.apk"
            )
            exchange.sendResponseHeaders(302, -1)
            exchange.close()
        }
        apiServer.start()

        try {
            val apiPort = apiServer.address.port
            val cacheDir = tempFolder.newFolder("private_dl_cache")
            val updater = GithubReleaseUpdater(
                context = TestCacheContext(cacheDir),
                httpClient = OkHttpClient.Builder()
                    .followRedirects(true)
                    .followSslRedirects(true)
                    .build(),
                currentVersionName = "1.0.0",
                apiBaseUrl = "http://127.0.0.1:$apiPort",
                supportedAbisProvider = { listOf("arm64-v8a", "armeabi-v7a") }
            )

            val info = io.github.kasuganobot.stream.core.model.ReleaseUpdateInfo(
                currentVersionName = "1.0.0",
                latestTagName = "v1.2.0",
                latestVersionName = "1.2.0",
                hasUpdate = true,
                releaseTitle = "v1.2.0",
                releaseNotes = "Private release",
                publishedAt = "2026-12-14T08:00:00Z",
                apkAssetName = "PureStream-v1.2.0-arm64-v8a.apk",
                apkSizeBytes = fakeApkPayload.size.toLong(),
                browserDownloadUrl = "http://127.0.0.1:$cdnPort/should-not-be-called-directly",
                apiAssetUrl = "http://127.0.0.1:$apiPort/repos/Kasugano-bot/stream/releases/assets/777",
                htmlReleaseUrl = "https://github.com/Kasugano-bot/stream/releases/tag/v1.2.0"
            )

            val downloadResult = updater.downloadUpdate(
                info = info,
                githubToken = "github_pat_readonly_12345"
            )
            assertTrue(downloadResult.isSuccess)

            // Verify API server received Bearer token + Accept: application/octet-stream
            assertEquals("Bearer github_pat_readonly_12345", apiAuthHeader.get())
            assertEquals("application/octet-stream", apiAcceptHeader.get())
            // Verify cross-origin redirect stripped Authorization header automatically!
            assertNull(cdnAuthHeader.get())

            val state = updater.state.value
            assertTrue(state is UpdateDownloadState.ReadyToInstall)
            val apkFile = (state as UpdateDownloadState.ReadyToInstall).apkFile
            assertEquals(File(cacheDir, "updates/PureStream-v1.2.0-arm64-v8a.apk"), apkFile)
            assertTrue(GithubReleaseUpdater.isValidApkFile(apkFile))
            assertEquals(fakeApkPayload.size.toLong(), apkFile.length())
        } finally {
            apiServer.stop(0)
            cdnServer.stop(0)
        }
    }

    @Test
    fun `downloadUpdate uses browserDownloadUrl when githubToken is blank and rejects invalid magic bytes`() = runBlocking {
        val badHtmlClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                assertEquals("https://github.com/Kasugano-bot/stream/releases/download/v1.1.0/app.apk", chain.request().url.toString())
                assertNull(chain.request().header("Authorization"))
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body("<html>Error Page</html>".toResponseBody("text/html".toMediaType()))
                    .build()
            }
            .build()

        val cacheDir = tempFolder.newFolder("public_bad_magic_cache")
        val updater = GithubReleaseUpdater(
            context = TestCacheContext(cacheDir),
            httpClient = badHtmlClient,
            currentVersionName = "1.0.0",
            apiBaseUrl = "https://api.github.com"
        )

        val info = io.github.kasuganobot.stream.core.model.ReleaseUpdateInfo(
            currentVersionName = "1.0.0",
            latestTagName = "v1.1.0",
            latestVersionName = "1.1.0",
            hasUpdate = true,
            releaseTitle = "v1.1.0",
            releaseNotes = "",
            publishedAt = "",
            apkAssetName = "PureStream-v1.1.0.apk",
            apkSizeBytes = 23L,
            browserDownloadUrl = "https://github.com/Kasugano-bot/stream/releases/download/v1.1.0/app.apk",
            apiAssetUrl = "https://api.github.com/repos/Kasugano-bot/stream/releases/assets/1",
            htmlReleaseUrl = "https://github.com/Kasugano-bot/stream/releases/tag/v1.1.0"
        )

        val res = updater.downloadUpdate(info = info, githubToken = "")
        assertTrue(res.isFailure)
        assertTrue(updater.state.value is UpdateDownloadState.Error)
        assertFalse(File(cacheDir, "updates/PureStream-v1.1.0.apk").exists())
    }

    @Test
    fun localStorageFailureStopsDownloadBeforeTryingAnotherAsset() = runBlocking {
        val cacheDir = tempFolder.newFolder("blocked-update-cache")
        val requests = AtomicInteger()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            requests.incrementAndGet()
            // Simulate a local write failure after networking has started.
            File(cacheDir, "updates/app.apk.part").mkdir()
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(200).message("OK").body("payload".toResponseBody()).build()
        }.build()
        val updater = GithubReleaseUpdater(TestCacheContext(cacheDir), client, "1.0.0")
        val info = io.github.kasuganobot.stream.core.model.ReleaseUpdateInfo(
            "1.0.0", "v1.1.0", "1.1.0", true, "v1.1.0", "", "",
            "app.apk", 7L, "https://example.com/app.apk", null, "",
            listOf(io.github.kasuganobot.stream.core.model.ReleaseApkCandidate(
                "other.apk", 7L, "https://example.com/other.apk", null
            ))
        )
        assertTrue(updater.downloadUpdate(info).isFailure)
        assertEquals(1, requests.get())
        assertTrue((updater.state.value as UpdateDownloadState.Error).message.contains("存储"))
        assertFalse(File(cacheDir, "updates/app.apk.part").exists())
    }

    @Test
    fun `checkForUpdate caches successful responses for 60s by owner repo trimmed token and version without caching failures`() = runBlocking {
        var clockMs = 1_000L
        val networkCalls = AtomicInteger(0)
        var shouldFail = true
        var returnedTag = "v1.2.1"

        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val count = networkCalls.incrementAndGet()
                if (shouldFail) {
                    Response.Builder()
                        .request(chain.request())
                        .protocol(Protocol.HTTP_1_1)
                        .code(502)
                        .message("Bad Gateway")
                        .body("""{"message":"upstream error $count"}""".toResponseBody("application/json".toMediaType()))
                        .build()
                } else {
                    Response.Builder()
                        .request(chain.request())
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body(
                            """
                            {
                              "tag_name": "$returnedTag",
                              "name": "PureStream $returnedTag",
                              "draft": false,
                              "prerelease": false,
                              "assets": []
                            }
                            """.trimIndent().toResponseBody("application/json".toMediaType())
                        )
                        .build()
                }
            }
            .build()

        val updater = GithubReleaseUpdater(
            context = TestCacheContext(tempFolder.newFolder("cache_60s")),
            httpClient = client,
            currentVersionName = "1.0.0",
            apiBaseUrl = "https://api.github.com",
            monotonicClockMs = { clockMs }
        )

        // 1. Failure must NEVER be cached -> immediate retry hits network cleanly
        val failRes = updater.checkForUpdate(owner = "Kasugano-bot", repo = "stream", githubToken = " tok_a ")
        assertTrue(failRes.isFailure)
        assertEquals(1, networkCalls.get())

        shouldFail = false
        val firstOk = updater.checkForUpdate(owner = "Kasugano-bot", repo = "stream", githubToken = "tok_a")
        assertTrue(firstOk.isSuccess)
        assertEquals("v1.2.1", firstOk.getOrThrow().latestTagName)
        assertEquals(2, networkCalls.get())

        // 2. Within 60s (59,999ms later) with whitespace-trimmed token -> returns cached Result with ZERO HTTP calls
        clockMs += 59_999L
        returnedTag = "v1.3.0"
        updater.resetState()
        val cachedOk = updater.checkForUpdate(owner = "Kasugano-bot", repo = "stream", githubToken = "  tok_a  ")
        assertTrue(cachedOk.isSuccess)
        assertEquals("v1.2.1", cachedOk.getOrThrow().latestTagName)
        assertEquals(2, networkCalls.get())
        assertTrue("Cache hit must still restore Available state", updater.state.value is UpdateDownloadState.Available)

        // 3. Different key (different token or repo) misses cache and queries network
        val otherRepoOk = updater.checkForUpdate(owner = "Kasugano-bot", repo = "other-repo", githubToken = "tok_a")
        assertTrue(otherRepoOk.isSuccess)
        assertEquals("v1.3.0", otherRepoOk.getOrThrow().latestTagName)
        assertEquals(3, networkCalls.get())

        // 4. force = true bypasses and refreshes the cache immediately even before 60s expires
        val forcedOk = updater.checkForUpdate(
            owner = "Kasugano-bot",
            repo = "stream",
            githubToken = "tok_a",
            force = true
        )
        assertTrue(forcedOk.isSuccess)
        assertEquals("v1.3.0", forcedOk.getOrThrow().latestTagName)
        assertEquals(4, networkCalls.get())

        // Subsequent non-forced call within 60s of the forced refresh gets the refreshed v1.3.0
        returnedTag = "v1.4.0"
        val afterForceCached = updater.checkForUpdate(owner = "Kasugano-bot", repo = "stream", githubToken = "tok_a")
        assertEquals("v1.3.0", afterForceCached.getOrThrow().latestTagName)
        assertEquals(4, networkCalls.get())

        // 5. Advancing >= 60,000ms expires the cache and fetches v1.4.0
        clockMs += 60_000L
        val expiredRefresh = updater.checkForUpdate(owner = "Kasugano-bot", repo = "stream", githubToken = "tok_a")
        assertEquals("v1.4.0", expiredRefresh.getOrThrow().latestTagName)
        assertEquals(5, networkCalls.get())
    }

    @Test
    fun `checkForUpdate uses awaitCancellable to abort in-flight OkHttp call on coroutine cancellation`() = runBlocking {
        val enteredInterceptor = CountDownLatch(1)
        val callCanceledObserved = AtomicBoolean(false)
        val unblockLatch = CountDownLatch(1)

        val hangingClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                enteredInterceptor.countDown()
                unblockLatch.await(5, TimeUnit.SECONDS)
                if (chain.call().isCanceled()) {
                    callCanceledObserved.set(true)
                    throw IOException("Canceled")
                }
                error("Expected OkHttp Call to be canceled")
            }
            .build()

        val updater = GithubReleaseUpdater(
            context = TestCacheContext(tempFolder.newFolder("cancel_check_cache")),
            httpClient = hangingClient,
            currentVersionName = "1.0.0",
            apiBaseUrl = "https://api.github.com"
        )

        val job = launch(Dispatchers.Default) {
            updater.checkForUpdate(owner = "Kasugano-bot", repo = "stream")
        }

        assertTrue("Expected request to enter OkHttp interceptor", enteredInterceptor.await(3, TimeUnit.SECONDS))
        job.cancel()
        unblockLatch.countDown()
        job.join()

        assertTrue(job.isCancelled)
        // Wait briefly for OkHttp worker thread to observe cancel before returning
        var spins = 0
        while (!callCanceledObserved.get() && spins < 50) {
            Thread.sleep(10)
            spins++
        }
        assertTrue("Cancelling checkForUpdate must immediately cancel the OkHttp Call", callCanceledObserved.get())
        assertEquals(UpdateDownloadState.Idle, updater.state.value)
    }

    @Test
    fun clearedInstallCacheOffersRecoveryWithoutLaunchingAnIntent() {
        val cache = tempFolder.newFolder("cleared_cache")
        val updater = GithubReleaseUpdater(TestCacheContext(cache), OkHttpClient())
        val apk = File(cache, "removed.apk")
        updater.launchInstaller(apk) { error("Missing APK must not launch the installer") }
        assertTrue((updater.state.value as UpdateDownloadState.Error).message.contains("重新"))
        updater.resetState()
        apk.createNewFile()
        updater.launchInstaller(apk) { error("Empty APK must not launch the installer") }
        assertTrue(updater.state.value is UpdateDownloadState.Error)
    }

    @Test
    fun `downloadUpdate purges stale APK and part files resets state to Idle on cancellation and caps release JSON`() = runBlocking {
        val cacheDir = tempFolder.newFolder("cancel_dl_and_purge_cache")
        val updatesDir = File(cacheDir, "updates").apply { mkdirs() }
        val staleApk = File(updatesDir, "PureStream-v0.9.0-arm64-v8a.apk").apply { writeBytes(ByteArray(32)) }
        val stalePart = File(updatesDir, "PureStream-v1.0.0-arm64-v8a.apk.part").apply { writeBytes(ByteArray(16)) }

        val pipedOut = PipedOutputStream()
        val pipedIn = PipedInputStream(pipedOut, 64 * 1024)
        val streamingStarted = CountDownLatch(1)

        val streamingClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val body = pipedIn.source().buffer()
                    .asResponseBody("application/vnd.android.package-archive".toMediaType(), -1L)
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(body)
                    .build()
            }
            .build()

        val updater = GithubReleaseUpdater(
            context = TestCacheContext(cacheDir),
            httpClient = streamingClient,
            currentVersionName = "1.0.0"
        )
        val info = io.github.kasuganobot.stream.core.model.ReleaseUpdateInfo(
            currentVersionName = "1.0.0",
            latestTagName = "v1.2.0",
            latestVersionName = "1.2.0",
            hasUpdate = true,
            releaseTitle = "v1.2.0",
            releaseNotes = "",
            publishedAt = "",
            apkAssetName = "PureStream-v1.2.0-arm64-v8a.apk",
            apkSizeBytes = 0L,
            browserDownloadUrl = "https://github.com/Kasugano-bot/stream/releases/download/v1.2.0/app.apk",
            apiAssetUrl = "",
            htmlReleaseUrl = ""
        )

        val dlJob = launch(Dispatchers.IO) {
            updater.downloadUpdate(info = info, githubToken = "")
        }

        // Feed initial ZIP magic chunk so downloadUpdate enters Downloading state and writes .part
        pipedOut.write(byteArrayOf(0x50, 0x4B, 0x03, 0x04) + ByteArray(4096))
        pipedOut.flush()
        var spins = 0
        while (spins < 100) {
            val st = updater.state.value
            if (st is UpdateDownloadState.Downloading && st.bytesRead > 0L) {
                streamingStarted.countDown()
                break
            }
            Thread.sleep(15L)
            spins++
        }
        assertTrue("Expected updater to enter Downloading state", streamingStarted.await(1, TimeUnit.SECONDS))
        assertFalse("Stale prior APK must be purged before new download", staleApk.exists())
        assertFalse("Stale prior .part file must be purged before new download", stalePart.exists())

        val active = updater.state.value
        assertEquals(-1L, (active as UpdateDownloadState.Downloading).totalBytes)
        kotlinx.coroutines.withTimeout(2_000) {
            assertTrue(updater.downloadUpdate(info).isFailure)
            assertTrue(updater.checkForUpdate(owner = "test", repo = "stream").isFailure)
        }
        assertEquals(active, updater.state.value)
        assertTrue(File(updatesDir, "PureStream-v1.2.0-arm64-v8a.apk.part").exists())

        // Cancel coroutine mid-download -> must reset state to Idle and delete partial .part file
        dlJob.cancel()
        try {
            pipedOut.close()
        } catch (_: IOException) {
            // Ignore cleanup close error on cancelled pipe.
        }
        dlJob.join()

        assertEquals(
            "Cancelling downloadUpdate must reset state back to Idle instead of remaining stuck in Downloading",
            UpdateDownloadState.Idle,
            updater.state.value
        )
        assertFalse(File(updatesDir, "PureStream-v1.2.0-arm64-v8a.apk.part").exists())

        // Oversized (> 2 MiB) GitHub Release JSON response must be rejected cleanly by readUtf8Limited
        val oversizedJson = """{"tag_name":"v9.9.9","body":"""" + "A".repeat(2 * 1024 * 1024 + 64) + """"}"""
        val oversizedClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(oversizedJson.toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()
        val cappedUpdater = GithubReleaseUpdater(
            context = TestCacheContext(tempFolder.newFolder("oversized_json_cache")),
            httpClient = oversizedClient,
            currentVersionName = "1.0.0"
        )
        val oversizedRes = cappedUpdater.checkForUpdate(owner = "Kasugano-bot", repo = "stream", force = true)
        assertTrue(oversizedRes.isFailure)
        assertTrue(cappedUpdater.state.value is UpdateDownloadState.Error)
    }

    @Test
    fun `selectBestApkAsset and scoreApkAsset honor device supportedAbis and strictly exclude incompatible ABIs`() {
        fun asset(id: Long, name: String) = GithubReleaseUpdater.GithubAssetDto(
            id = id,
            name = name,
            size = 10_000_000L,
            browserDownloadUrl = "https://example.com/$name",
            url = "https://api.github.com/repos/o/r/releases/assets/$id"
        )

        val arm64 = asset(1, "PureStream-v1.5.0-arm64-v8a-release.apk")
        val armeabiV7a = asset(2, "PureStream-v1.5.0-armeabi-v7a-release.apk")
        val x8664 = asset(3, "PureStream-v1.5.0-x86_64-release.apk")
        val x86 = asset(4, "PureStream-v1.5.0-x86-release.apk")
        val riscv64 = asset(5, "PureStream-v1.5.0-riscv64-release.apk")
        val universal = asset(6, "PureStream-v1.5.0-universal-release.apk")
        val neutral = asset(7, "PureStream-v1.5.0-release.apk")

        // 1. armeabi-v7a-only device with [arm64-v8a, universal] -> picks universal, NEVER arm64-v8a
        assertEquals(
            universal.name,
            GithubReleaseUpdater.selectBestApkAsset(
                listOf(arm64, universal),
                supportedAbis = listOf("armeabi-v7a")
            )?.name
        )
        assertNull(GithubReleaseUpdater.scoreApkAsset(arm64.name, supportedAbis = listOf("armeabi-v7a")))

        // 2. armeabi-v7a-only device with [arm64-v8a, armeabi-v7a, universal] -> picks native armeabi-v7a
        assertEquals(
            armeabiV7a.name,
            GithubReleaseUpdater.selectBestApkAsset(
                listOf(arm64, armeabiV7a, universal),
                supportedAbis = listOf("armeabi-v7a")
            )?.name
        )

        // 3. x86_64 device (["x86_64", "x86"]) picks x86_64 over arm64-v8a & universal
        assertEquals(
            x8664.name,
            GithubReleaseUpdater.selectBestApkAsset(
                listOf(arm64, x8664, universal),
                supportedAbis = listOf("x86_64", "x86")
            )?.name
        )

        // 4. x86-only device (["x86"]) rejects x86_64 & arm64-v8a, picks x86 or falls back to universal
        assertNull(GithubReleaseUpdater.scoreApkAsset(x8664.name, supportedAbis = listOf("x86")))
        assertNull(GithubReleaseUpdater.scoreApkAsset(arm64.name, supportedAbis = listOf("x86")))
        assertEquals(
            x86.name,
            GithubReleaseUpdater.selectBestApkAsset(
                listOf(x8664, arm64, x86, universal),
                supportedAbis = listOf("x86")
            )?.name
        )
        assertEquals(
            universal.name,
            GithubReleaseUpdater.selectBestApkAsset(
                listOf(x8664, arm64, universal),
                supportedAbis = listOf("x86")
            )?.name
        )

        // 5. arm64-v8a device (["arm64-v8a", "armeabi-v7a"]) with [armeabi-v7a, universal] prefers universal over 32-bit secondary
        assertEquals(
            universal.name,
            GithubReleaseUpdater.selectBestApkAsset(
                listOf(armeabiV7a, universal),
                supportedAbis = listOf("arm64-v8a", "armeabi-v7a")
            )?.name
        )
        // Secondary ABI is still usable when no universal / ABI-neutral / primary split exists
        assertEquals(
            armeabiV7a.name,
            GithubReleaseUpdater.selectBestApkAsset(
                listOf(armeabiV7a),
                supportedAbis = listOf("arm64-v8a", "armeabi-v7a")
            )?.name
        )

        // 6. Release with ONLY arm64-v8a on x86_64-only device (or ONLY riscv64 on arm64-v8a device) -> null!
        assertNull(
            GithubReleaseUpdater.selectBestApkAsset(
                listOf(arm64),
                supportedAbis = listOf("x86_64")
            )
        )
        assertNull(
            GithubReleaseUpdater.selectBestApkAsset(
                listOf(riscv64),
                supportedAbis = listOf("arm64-v8a", "armeabi-v7a")
            )
        )

        // 7. Empty supportedAbis picks universal / ABI-neutral and NEVER guesses arm64-v8a
        assertEquals(
            universal.name,
            GithubReleaseUpdater.selectBestApkAsset(
                listOf(arm64, universal),
                supportedAbis = emptyList()
            )?.name
        )
        assertEquals(
            neutral.name,
            GithubReleaseUpdater.selectBestApkAsset(
                listOf(arm64, neutral),
                supportedAbis = emptyList()
            )?.name
        )
        assertNull(
            GithubReleaseUpdater.selectBestApkAsset(
                listOf(arm64),
                supportedAbis = emptyList()
            )
        )
    }

    @Test
    fun `checkForUpdate uses supportedAbisProvider separates cache by ABI and reports incompatible download cleanly`() = runBlocking {
        val multiAssetReleaseJson = """
            {
              "tag_name": "v2.0.0",
              "name": "PureStream v2.0.0",
              "draft": false,
              "prerelease": false,
              "assets": [
                {
                  "id": 1,
                  "name": "PureStream-v2.0.0-arm64-v8a-release.apk",
                  "size": 15000000,
                  "browser_download_url": "https://example.com/arm64.apk",
                  "url": "https://api.github.com/repos/o/r/releases/assets/1"
                }
              ]
            }
        """.trimIndent()

        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(multiAssetReleaseJson.toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()

        var currentAbis = listOf("x86_64")
        val updater = GithubReleaseUpdater(
            context = TestCacheContext(tempFolder.newFolder("abi_provider_cache")),
            httpClient = client,
            currentVersionName = "1.0.0",
            apiBaseUrl = "https://api.github.com",
            supportedAbisProvider = { currentAbis }
        )

        // On x86_64-only device, arm64-only release has no compatible APK asset
        val x86Info = updater.checkForUpdate(owner = "o", repo = "r").getOrThrow()
        assertTrue(x86Info.hasUpdate)
        assertNull(x86Info.apkAssetName)
        assertNull(x86Info.browserDownloadUrl)

        val dlFailure = updater.downloadUpdate(x86Info)
        assertTrue(dlFailure.isFailure)
        assertTrue(dlFailure.exceptionOrNull()?.message.orEmpty().contains("架构"))

        // Switching supportedAbis misses cache key and resolves arm64-v8a cleanly
        currentAbis = listOf("arm64-v8a", "armeabi-v7a")
        val arm64Info = updater.checkForUpdate(owner = "o", repo = "r").getOrThrow()
        assertEquals("PureStream-v2.0.0-arm64-v8a-release.apk", arm64Info.apkAssetName)
    }

    @Test
    fun `selectBestApkAsset and scoreApkAsset penalize split-hinted filenames and strictly exclude incompatible or unrecognized ABIs`() {
        fun asset(id: Long, name: String) = GithubReleaseUpdater.GithubAssetDto(
            id = id,
            name = name,
            size = 10_000_000L,
            browserDownloadUrl = "https://example.com/$name",
            url = "https://api.github.com/repos/o/r/releases/assets/$id"
        )

        val arm64Device = listOf("arm64-v8a", "armeabi-v7a")
        val x8664Device = listOf("x86_64", "x86")

        // 1. ARM64 device with [split_config.arm64_v8a.apk, PureStream-v2.0.0-universal.apk]
        // MUST pick universal first (split_config is strongly penalized below clean universal, not preferred!)
        val splitArm64 = asset(1, "split_config.arm64_v8a.apk")
        val universal = asset(2, "PureStream-v2.0.0-universal.apk")
        val splitArm64Score = GithubReleaseUpdater.scoreApkAsset(splitArm64.name, supportedAbis = arm64Device)
        val universalScore = GithubReleaseUpdater.scoreApkAsset(universal.name, supportedAbis = arm64Device)
        assertNotNull(splitArm64Score)
        assertNotNull(universalScore)
        assertTrue(
            "Clean universal ($universalScore) must outrank split_config ($splitArm64Score)",
            universalScore!! > splitArm64Score!!
        )
        assertNull(
            "Incompatible-ABI split APK must still be hard-excluded",
            GithubReleaseUpdater.scoreApkAsset("split_config.x86_64.apk", supportedAbis = arm64Device)
        )
        assertEquals(
            universal.name,
            GithubReleaseUpdater.selectBestApkAsset(
                listOf(splitArm64, universal),
                supportedAbis = arm64Device
            )?.name
        )

        // 2. Other split / config / density / bundle-base APK names are strongly penalized below clean universal
        for (splitHinted in listOf(
            "config.arm64_v8a.apk",
            "split-xxhdpi.apk",
            "base-arm64_v8a.apk",
            "base-master.apk",
            "split-config-arm64_v8a.apk",
            "feature-chat.apk",
            "PureStream-v2.0.0-xxhdpi-release.apk"
        )) {
            val score = GithubReleaseUpdater.scoreApkAsset(splitHinted, supportedAbis = arm64Device)
            assertNotNull("ABI-compatible filename '$splitHinted' should remain eligible for AXML validation", score)
            assertTrue(
                "Clean universal ($universalScore) must outrank split-hinted '$splitHinted' ($score)",
                universalScore > score!!
            )
        }

        // 3. Unrecognized / non-Android ABI spellings MUST be rejected (NEVER treated as ABI-neutral 85!)
        for (unknownAbiApk in listOf(
            "PureStream-loongarch64.apk",
            "PureStream-armhf.apk",
            "PureStream-armel.apk",
            "PureStream-ppc64le.apk",
            "PureStream-mips64el.apk",
            "PureStream-s390x.apk",
            "PureStream-sparc64.apk",
            "PureStream-aarch32.apk",
            "PureStream-arm64-v9a.apk",
            "PureStream-x86_32.apk"
        )) {
            assertNull(
                "Unrecognized ABI APK '$unknownAbiApk' must be rejected instead of scored as ABI-neutral",
                GithubReleaseUpdater.scoreApkAsset(unknownAbiApk, supportedAbis = arm64Device)
            )
            assertNull(
                "Unrecognized ABI APK '$unknownAbiApk' must be rejected on x86_64 too",
                GithubReleaseUpdater.scoreApkAsset(unknownAbiApk, supportedAbis = x8664Device)
            )
        }

        // 4. Compact known ABI spellings (arm64v8, armv8a, armv7a, x8664) map cleanly to canonical ABIs
        assertNotNull(GithubReleaseUpdater.scoreApkAsset("PureStream-arm64v8.apk", supportedAbis = arm64Device))
        assertNull(GithubReleaseUpdater.scoreApkAsset("PureStream-arm64v8.apk", supportedAbis = x8664Device))
        assertNotNull(GithubReleaseUpdater.scoreApkAsset("PureStream-armv8a.apk", supportedAbis = arm64Device))
        assertNull(GithubReleaseUpdater.scoreApkAsset("PureStream-armv8a.apk", supportedAbis = x8664Device))
        assertNotNull(GithubReleaseUpdater.scoreApkAsset("PureStream-armv7a.apk", supportedAbis = listOf("armeabi-v7a")))
        assertNull(GithubReleaseUpdater.scoreApkAsset("PureStream-armv7a.apk", supportedAbis = x8664Device))
        assertNotNull(GithubReleaseUpdater.scoreApkAsset("PureStream-x8664.apk", supportedAbis = x8664Device))
        assertNull(GithubReleaseUpdater.scoreApkAsset("PureStream-x8664.apk", supportedAbis = arm64Device))

        // Normal prerelease names like alpha/beta/rc remain unaffected
        assertNotNull(GithubReleaseUpdater.scoreApkAsset("PureStream-v2.0.0-alpha.1-release.apk", supportedAbis = arm64Device))
        assertNotNull(GithubReleaseUpdater.scoreApkAsset("PureStream-v2.0.0-arm64-release.apk", supportedAbis = arm64Device))
    }

    @Test
    fun `validateApkArchive and downloadUpdate reject incompatible native lib ABIs and missing AndroidManifest`() = runBlocking {
        // 1. Real ZIP with AndroidManifest.xml + lib/arm64-v8a/libfoo.so
        val arm64OnlyApk = tempFolder.newFile("arm64_only.apk").apply {
            writeBytes(buildMinimalApkZipBytes(includeManifest = true, nativeAbis = listOf("arm64-v8a")))
        }
        assertNull(GithubReleaseUpdater.validateApkArchive(arm64OnlyApk, supportedAbis = listOf("arm64-v8a")))
        val mismatchErr = GithubReleaseUpdater.validateApkArchive(arm64OnlyApk, supportedAbis = listOf("x86_64"))
        assertNotNull("Expected ABI mismatch error on x86_64-only device", mismatchErr)
        assertTrue(mismatchErr!!.contains("arm64-v8a"))

        // 2. Real ZIP missing AndroidManifest.xml -> rejected on all devices
        val noManifestApk = tempFolder.newFile("no_manifest.apk").apply {
            writeBytes(buildMinimalApkZipBytes(includeManifest = false, nativeAbis = listOf("arm64-v8a")))
        }
        val manifestErr = GithubReleaseUpdater.validateApkArchive(noManifestApk, supportedAbis = listOf("arm64-v8a"))
        assertNotNull(manifestErr)
        assertTrue(manifestErr!!.contains("AndroidManifest.xml"))

        // 3. Universal / pure-DEX ZIP APKs pass on any device
        val universalApk = tempFolder.newFile("universal.apk").apply {
            writeBytes(buildMinimalApkZipBytes(includeManifest = true, nativeAbis = listOf("arm64-v8a", "x86_64")))
        }
        val pureDexApk = tempFolder.newFile("pure_dex.apk").apply {
            writeBytes(buildMinimalApkZipBytes(includeManifest = true, nativeAbis = emptyList()))
        }
        assertNull(GithubReleaseUpdater.validateApkArchive(universalApk, supportedAbis = listOf("x86_64")))
        assertNull(GithubReleaseUpdater.validateApkArchive(pureDexApk, supportedAbis = listOf("x86_64")))

        // 4. End-to-end downloadUpdate rejects mismatched native ABI APK before emitting ReadyToInstall
        val arm64Bytes = arm64OnlyApk.readBytes()
        val mismatchClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(arm64Bytes.toResponseBody("application/vnd.android.package-archive".toMediaType()))
                    .build()
            }
            .build()
        val cacheDir = tempFolder.newFolder("mismatch_zip_cache")
        val x86Updater = GithubReleaseUpdater(
            context = TestCacheContext(cacheDir),
            httpClient = mismatchClient,
            currentVersionName = "1.0.0",
            supportedAbisProvider = { listOf("x86_64") }
        )
        val info = io.github.kasuganobot.stream.core.model.ReleaseUpdateInfo(
            currentVersionName = "1.0.0",
            latestTagName = "v2.0.0",
            latestVersionName = "2.0.0",
            hasUpdate = true,
            releaseTitle = "v2.0.0",
            releaseNotes = "",
            publishedAt = "",
            apkAssetName = "PureStream-v2.0.0-release.apk",
            apkSizeBytes = arm64Bytes.size.toLong(),
            browserDownloadUrl = "https://github.com/Kasugano-bot/stream/releases/download/v2.0.0/app.apk",
            apiAssetUrl = null,
            htmlReleaseUrl = "https://github.com/Kasugano-bot/stream/releases/tag/v2.0.0"
        )
        val dlRes = x86Updater.downloadUpdate(info)
        assertTrue("downloadUpdate must reject mismatched APK archive", dlRes.isFailure)
        assertTrue(x86Updater.state.value is UpdateDownloadState.Error)
        assertFalse(File(cacheDir, "updates/PureStream-v2.0.0-release.apk").exists())
    }

    @Test
    fun `validateBinaryAndroidManifest rejects split configForSplit isFeatureSplit isSplitRequired and corrupt AXML in both UTF16 and UTF8`() {
        for (utf8 in listOf(false, true)) {
            val label = if (utf8) "UTF-8" else "UTF-16LE"

            // Standalone valid APK passes
            val validStandalone = buildBinaryAndroidManifest(
                packageName = "io.github.kasuganobot.stream",
                isFeatureSplit = false,
                isSplitRequired = false,
                utf8StringPool = utf8
            )
            assertNull("Valid standalone AXML ($label) must pass", GithubReleaseUpdater.validateBinaryAndroidManifest(validStandalone))

            // 1. manifest split="config.arm64_v8a" -> rejected
            val splitManifest = buildBinaryAndroidManifest(
                split = "config.arm64_v8a",
                utf8StringPool = utf8
            )
            val splitErr = GithubReleaseUpdater.validateBinaryAndroidManifest(splitManifest)
            assertNotNull("Expected split AXML ($label) rejection", splitErr)
            assertTrue(splitErr!!.contains("config.arm64_v8a"))

            // 2. manifest configForSplit="feature_chat" -> rejected
            val configSplitManifest = buildBinaryAndroidManifest(
                configForSplit = "feature_chat",
                utf8StringPool = utf8
            )
            val configErr = GithubReleaseUpdater.validateBinaryAndroidManifest(configSplitManifest)
            assertNotNull("Expected configForSplit AXML ($label) rejection", configErr)
            assertTrue(configErr!!.contains("feature_chat"))

            // 3. manifest android:isFeatureSplit="true" -> rejected (both named and stripped resource-ID-only)
            val featureSplitManifest = buildBinaryAndroidManifest(
                isFeatureSplit = true,
                utf8StringPool = utf8
            )
            val featureErr = GithubReleaseUpdater.validateBinaryAndroidManifest(featureSplitManifest)
            assertNotNull("Expected isFeatureSplit=true AXML ($label) rejection", featureErr)
            assertTrue(featureErr!!.contains("isFeatureSplit"))

            val strippedFeatureSplitManifest = buildBinaryAndroidManifest(
                isFeatureSplit = true,
                utf8StringPool = utf8,
                stripAttrNamesWithResId = true
            )
            assertNotNull(
                "Expected resource-ID-only isFeatureSplit=true ($label) rejection",
                GithubReleaseUpdater.validateBinaryAndroidManifest(strippedFeatureSplitManifest)
            )

            // 4. application android:isSplitRequired="true" -> rejected (named and resource-ID-only)
            val splitRequiredManifest = buildBinaryAndroidManifest(
                isSplitRequired = true,
                utf8StringPool = utf8,
                stripAttrNamesWithResId = true
            )
            assertNotNull(
                "Expected isSplitRequired=true ($label) rejection",
                GithubReleaseUpdater.validateBinaryAndroidManifest(splitRequiredManifest)
            )

            // 5. manifest android:requiredSplitTypes -> rejected
            val requiredSplitTypesManifest = buildBinaryAndroidManifest(
                requiredSplitTypes = "base__abi",
                utf8StringPool = utf8
            )
            assertNotNull(
                "Expected requiredSplitTypes ($label) rejection",
                GithubReleaseUpdater.validateBinaryAndroidManifest(requiredSplitTypesManifest)
            )

            // 6. Missing <application> node -> rejected
            val noAppManifest = buildBinaryAndroidManifest(
                includeApplication = false,
                utf8StringPool = utf8
            )
            val noAppErr = GithubReleaseUpdater.validateBinaryAndroidManifest(noAppManifest)
            assertNotNull("Expected missing <application> ($label) rejection", noAppErr)
            assertTrue(noAppErr!!.contains("<application>"))
        }

        // Plain-text XML or truncated/corrupt binary bytes -> rejected
        val plainXml = """<manifest package="io.github.kasuganobot.stream" split="config.arm64_v8a"><application/></manifest>""".toByteArray()
        assertNotNull(GithubReleaseUpdater.validateBinaryAndroidManifest(plainXml))
        assertNotNull(GithubReleaseUpdater.validateBinaryAndroidManifest(byteArrayOf(0x03, 0x00, 0x08, 0x00)))
    }

    @Test
    fun `downloadUpdate rejects disguised split APK via binary AXML and automatically falls back to universal APK`() = runBlocking {
        // Exact Codex Repro 1: innocent filename PureStream-v2.0.0-arm64-v8a.apk actually has
        // binary AndroidManifest.xml with split="config.arm64_v8a"!
        val disguisedSplitBytes = buildMinimalApkZipBytes(
            includeManifest = true,
            nativeAbis = listOf("arm64-v8a"),
            manifestBytes = buildBinaryAndroidManifest(
                packageName = "io.github.kasuganobot.stream",
                split = "config.arm64_v8a",
                utf8StringPool = true
            )
        )
        val validUniversalBytes = buildMinimalApkZipBytes(
            includeManifest = true,
            nativeAbis = listOf("arm64-v8a", "armeabi-v7a"),
            manifestBytes = buildBinaryAndroidManifest(
                packageName = "io.github.kasuganobot.stream",
                utf8StringPool = false
            )
        )

        val releaseJson = """
            {
              "tag_name": "v2.0.0",
              "name": "PureStream v2.0.0",
              "draft": false,
              "prerelease": false,
              "assets": [
                {
                  "id": 10,
                  "name": "PureStream-v2.0.0-arm64-v8a.apk",
                  "size": ${disguisedSplitBytes.size},
                  "browser_download_url": "https://cdn.example.com/PureStream-v2.0.0-arm64-v8a.apk",
                  "url": "https://api.github.com/repos/o/r/releases/assets/10"
                },
                {
                  "id": 11,
                  "name": "PureStream-v2.0.0-universal.apk",
                  "size": ${validUniversalBytes.size},
                  "browser_download_url": "https://cdn.example.com/PureStream-v2.0.0-universal.apk",
                  "url": "https://api.github.com/repos/o/r/releases/assets/11"
                }
              ]
            }
        """.trimIndent()

        val requestedDownloads = ArrayList<String>()
        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val url = chain.request().url.toString()
                when {
                    url.endsWith("/releases/latest") -> Response.Builder()
                        .request(chain.request())
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body(releaseJson.toResponseBody("application/json".toMediaType()))
                        .build()

                    url.endsWith("PureStream-v2.0.0-arm64-v8a.apk") -> {
                        requestedDownloads.add("arm64-v8a")
                        Response.Builder()
                            .request(chain.request())
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .body(disguisedSplitBytes.toResponseBody("application/vnd.android.package-archive".toMediaType()))
                            .build()
                    }

                    url.endsWith("PureStream-v2.0.0-universal.apk") -> {
                        requestedDownloads.add("universal")
                        Response.Builder()
                            .request(chain.request())
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .body(validUniversalBytes.toResponseBody("application/vnd.android.package-archive".toMediaType()))
                            .build()
                    }

                    else -> error("Unexpected URL: $url")
                }
            }
            .build()

        val cacheDir = tempFolder.newFolder("axml_split_fallback_cache")
        val updater = GithubReleaseUpdater(
            context = TestCacheContext(cacheDir),
            httpClient = client,
            currentVersionName = "1.0.0",
            apiBaseUrl = "https://api.github.com",
            supportedAbisProvider = { listOf("arm64-v8a", "armeabi-v7a") }
        )

        val info = updater.checkForUpdate(owner = "o", repo = "r").getOrThrow()
        assertEquals("PureStream-v2.0.0-arm64-v8a.apk", info.apkAssetName)
        assertEquals(
            listOf("PureStream-v2.0.0-universal.apk"),
            info.fallbackApkCandidates.map { it.apkAssetName }
        )

        val dlRes = updater.downloadUpdate(info)
        assertTrue("Expected automatic fallback to universal APK to succeed: ${dlRes.exceptionOrNull()}", dlRes.isSuccess)
        assertEquals(listOf("arm64-v8a", "universal"), requestedDownloads)

        val readyState = updater.state.value
        assertTrue("Expected ReadyToInstall state, got $readyState", readyState is UpdateDownloadState.ReadyToInstall)
        val ready = readyState as UpdateDownloadState.ReadyToInstall
        assertEquals("PureStream-v2.0.0-universal.apk", ready.info.apkAssetName)
        assertEquals(File(cacheDir, "updates/PureStream-v2.0.0-universal.apk"), ready.apkFile)
        assertTrue(ready.apkFile.isFile)
        assertFalse(File(cacheDir, "updates/PureStream-v2.0.0-arm64-v8a.apk").exists())
        assertFalse(File(cacheDir, "updates/PureStream-v2.0.0-arm64-v8a.apk.part").exists())
    }

    @Test
    fun `downloadUpdate rejects mislabeled native ABI APK and automatically falls back to universal APK`() = runBlocking {
        // Exact Codex Repro 2: PureStream-v2.0.0-arm64-v8a.apk has standalone AXML but packages
        // lib/x86_64/libbad.so instead of arm64 -> falls back automatically to universal.apk!
        val mislabeledArm64Bytes = buildMinimalApkZipBytes(
            includeManifest = true,
            nativeAbis = listOf("x86_64")
        )
        val validUniversalBytes = buildMinimalApkZipBytes(
            includeManifest = true,
            nativeAbis = listOf("arm64-v8a", "x86_64")
        )

        val releaseJson = """
            {
              "tag_name": "v2.0.0",
              "name": "PureStream v2.0.0",
              "draft": false,
              "prerelease": false,
              "assets": [
                {
                  "id": 20,
                  "name": "PureStream-v2.0.0-arm64-v8a.apk",
                  "size": ${mislabeledArm64Bytes.size},
                  "browser_download_url": "https://cdn.example.com/PureStream-v2.0.0-arm64-v8a.apk",
                  "url": "https://api.github.com/repos/o/r/releases/assets/20"
                },
                {
                  "id": 21,
                  "name": "PureStream-v2.0.0-universal.apk",
                  "size": ${validUniversalBytes.size},
                  "browser_download_url": "https://cdn.example.com/PureStream-v2.0.0-universal.apk",
                  "url": "https://api.github.com/repos/o/r/releases/assets/21"
                }
              ]
            }
        """.trimIndent()

        val requestedDownloads = ArrayList<String>()
        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val url = chain.request().url.toString()
                when {
                    url.endsWith("/releases/latest") -> Response.Builder()
                        .request(chain.request())
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body(releaseJson.toResponseBody("application/json".toMediaType()))
                        .build()

                    url.endsWith("PureStream-v2.0.0-arm64-v8a.apk") -> {
                        requestedDownloads.add("arm64-v8a")
                        Response.Builder()
                            .request(chain.request())
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .body(mislabeledArm64Bytes.toResponseBody("application/vnd.android.package-archive".toMediaType()))
                            .build()
                    }

                    url.endsWith("PureStream-v2.0.0-universal.apk") -> {
                        requestedDownloads.add("universal")
                        Response.Builder()
                            .request(chain.request())
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .body(validUniversalBytes.toResponseBody("application/vnd.android.package-archive".toMediaType()))
                            .build()
                    }

                    else -> error("Unexpected URL: $url")
                }
            }
            .build()

        val cacheDir = tempFolder.newFolder("abi_fallback_cache")
        val updater = GithubReleaseUpdater(
            context = TestCacheContext(cacheDir),
            httpClient = client,
            currentVersionName = "1.0.0",
            apiBaseUrl = "https://api.github.com",
            supportedAbisProvider = { listOf("arm64-v8a") }
        )

        val info = updater.checkForUpdate(owner = "o", repo = "r").getOrThrow()
        val dlRes = updater.downloadUpdate(info)
        assertTrue("Expected fallback to universal APK to succeed: ${dlRes.exceptionOrNull()}", dlRes.isSuccess)
        assertEquals(listOf("arm64-v8a", "universal"), requestedDownloads)

        val ready = updater.state.value as UpdateDownloadState.ReadyToInstall
        assertEquals("PureStream-v2.0.0-universal.apk", ready.info.apkAssetName)
        assertEquals(File(cacheDir, "updates/PureStream-v2.0.0-universal.apk"), ready.apkFile)
        assertFalse(File(cacheDir, "updates/PureStream-v2.0.0-arm64-v8a.apk").exists())
    }

    @Test
    fun `downloadUpdate emits Error and cleans temp files when every compatible candidate fails validation`() = runBlocking {
        val splitArm64Bytes = buildMinimalApkZipBytes(
            includeManifest = true,
            nativeAbis = listOf("arm64-v8a"),
            manifestBytes = buildBinaryAndroidManifest(split = "config.arm64_v8a", utf8StringPool = true)
        )
        val splitUniversalBytes = buildMinimalApkZipBytes(
            includeManifest = true,
            nativeAbis = listOf("arm64-v8a"),
            manifestBytes = buildBinaryAndroidManifest(configForSplit = "base", utf8StringPool = false)
        )

        val releaseJson = """
            {
              "tag_name": "v2.0.0",
              "name": "PureStream v2.0.0",
              "draft": false,
              "prerelease": false,
              "assets": [
                {
                  "id": 30,
                  "name": "PureStream-v2.0.0-arm64-v8a.apk",
                  "size": ${splitArm64Bytes.size},
                  "browser_download_url": "https://cdn.example.com/arm64.apk"
                },
                {
                  "id": 31,
                  "name": "PureStream-v2.0.0-universal.apk",
                  "size": ${splitUniversalBytes.size},
                  "browser_download_url": "https://cdn.example.com/universal.apk"
                }
              ]
            }
        """.trimIndent()

        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val url = chain.request().url.toString()
                when {
                    url.endsWith("/releases/latest") -> Response.Builder()
                        .request(chain.request())
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body(releaseJson.toResponseBody("application/json".toMediaType()))
                        .build()

                    url.endsWith("arm64.apk") -> Response.Builder()
                        .request(chain.request())
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body(splitArm64Bytes.toResponseBody("application/vnd.android.package-archive".toMediaType()))
                        .build()

                    url.endsWith("universal.apk") -> Response.Builder()
                        .request(chain.request())
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body(splitUniversalBytes.toResponseBody("application/vnd.android.package-archive".toMediaType()))
                        .build()

                    else -> error("Unexpected URL: $url")
                }
            }
            .build()

        val cacheDir = tempFolder.newFolder("all_candidates_fail_cache")
        val updater = GithubReleaseUpdater(
            context = TestCacheContext(cacheDir),
            httpClient = client,
            currentVersionName = "1.0.0",
            apiBaseUrl = "https://api.github.com",
            supportedAbisProvider = { listOf("arm64-v8a") }
        )

        val info = updater.checkForUpdate(owner = "o", repo = "r").getOrThrow()
        val dlRes = updater.downloadUpdate(info)
        assertTrue("Expected failure when every candidate fails AXML validation", dlRes.isFailure)
        val errState = updater.state.value
        assertTrue("Expected Error state, got $errState", errState is UpdateDownloadState.Error)
        assertTrue((errState as UpdateDownloadState.Error).message.contains("configForSplit"))
        assertTrue(File(cacheDir, "updates").listFiles().orEmpty().isEmpty())
    }

    @Test
    fun `scoreApkAsset and downloadUpdate accept standalone feature or hdpi APKs while AXML still rejects real split APKs`() = runBlocking {
        val arm64Only = listOf("arm64-v8a")

        // 1. Exact Codex #18 repro: legitimate standalone filenames containing "feature" or "hdpi" are NOT excluded
        val cleanUniversalScore = GithubReleaseUpdater.scoreApkAsset(
            "PureStream-universal-release.apk",
            supportedAbis = arm64Only
        )
        val featurePreviewScore = GithubReleaseUpdater.scoreApkAsset(
            "PureStream-feature-preview-universal.apk",
            supportedAbis = arm64Only
        )
        val hdpiUniversalScore = GithubReleaseUpdater.scoreApkAsset(
            "PureStream-hdpi-universal.apk",
            supportedAbis = arm64Only
        )
        val strongSplitScore = GithubReleaseUpdater.scoreApkAsset(
            "split_config.arm64_v8a.apk",
            supportedAbis = arm64Only
        )

        assertNotNull(cleanUniversalScore)
        assertNotNull("PureStream-feature-preview-universal.apk must NOT be excluded by filename", featurePreviewScore)
        assertNotNull("PureStream-hdpi-universal.apk must NOT be excluded by filename", hdpiUniversalScore)
        assertNotNull(strongSplitScore)
        assertTrue(cleanUniversalScore!! > featurePreviewScore!!)
        assertTrue(cleanUniversalScore > hdpiUniversalScore!!)
        assertTrue(featurePreviewScore > strongSplitScore!!)
        assertTrue(hdpiUniversalScore > strongSplitScore)

        // 2. Release with ONLY PureStream-feature-preview-universal.apk (valid standalone binary AXML) -> ReadyToInstall!
        val validStandaloneBytes = buildMinimalApkZipBytes(
            includeManifest = true,
            nativeAbis = listOf("arm64-v8a", "armeabi-v7a"),
            manifestBytes = buildBinaryAndroidManifest(
                packageName = "io.github.kasuganobot.stream",
                utf8StringPool = true
            )
        )
        val featureReleaseJson = """
            {
              "tag_name": "v2.1.0",
              "name": "PureStream v2.1.0 Feature Preview",
              "draft": false,
              "prerelease": false,
              "assets": [
                {
                  "id": 101,
                  "name": "PureStream-feature-preview-universal.apk",
                  "size": ${validStandaloneBytes.size},
                  "browser_download_url": "https://cdn.example.com/PureStream-feature-preview-universal.apk"
                }
              ]
            }
        """.trimIndent()

        val featureClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val url = chain.request().url.toString()
                when {
                    url.endsWith("/releases/latest") -> Response.Builder()
                        .request(chain.request())
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body(featureReleaseJson.toResponseBody("application/json".toMediaType()))
                        .build()

                    url.endsWith("PureStream-feature-preview-universal.apk") -> Response.Builder()
                        .request(chain.request())
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body(validStandaloneBytes.toResponseBody("application/vnd.android.package-archive".toMediaType()))
                        .build()

                    else -> error("Unexpected URL: $url")
                }
            }
            .build()

        val featureCacheDir = tempFolder.newFolder("codex_r3_18_feature_cache")
        val featureUpdater = GithubReleaseUpdater(
            context = TestCacheContext(featureCacheDir),
            httpClient = featureClient,
            currentVersionName = "1.0.0",
            apiBaseUrl = "https://api.github.com",
            supportedAbisProvider = { arm64Only }
        )

        val featureInfo = featureUpdater.checkForUpdate(owner = "o", repo = "r").getOrThrow()
        assertEquals("PureStream-feature-preview-universal.apk", featureInfo.apkAssetName)
        val featureDl = featureUpdater.downloadUpdate(featureInfo)
        assertTrue("Expected standalone feature preview APK to pass AXML validation", featureDl.isSuccess)
        assertTrue(featureUpdater.state.value is UpdateDownloadState.ReadyToInstall)
        assertEquals(
            File(featureCacheDir, "updates/PureStream-feature-preview-universal.apk"),
            (featureUpdater.state.value as UpdateDownloadState.ReadyToInstall).apkFile
        )

        // 3. Release with ONLY PureStream-hdpi-universal.apk (valid standalone binary AXML) -> ReadyToInstall!
        val hdpiReleaseJson = """
            {
              "tag_name": "v2.1.0",
              "name": "PureStream v2.1.0 HDPI",
              "draft": false,
              "prerelease": false,
              "assets": [
                {
                  "id": 102,
                  "name": "PureStream-hdpi-universal.apk",
                  "size": ${validStandaloneBytes.size},
                  "browser_download_url": "https://cdn.example.com/PureStream-hdpi-universal.apk"
                }
              ]
            }
        """.trimIndent()
        val hdpiClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val url = chain.request().url.toString()
                when {
                    url.endsWith("/releases/latest") -> Response.Builder()
                        .request(chain.request())
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body(hdpiReleaseJson.toResponseBody("application/json".toMediaType()))
                        .build()

                    url.endsWith("PureStream-hdpi-universal.apk") -> Response.Builder()
                        .request(chain.request())
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body(validStandaloneBytes.toResponseBody("application/vnd.android.package-archive".toMediaType()))
                        .build()

                    else -> error("Unexpected URL: $url")
                }
            }
            .build()
        val hdpiUpdater = GithubReleaseUpdater(
            context = TestCacheContext(tempFolder.newFolder("codex_r3_18_hdpi_cache")),
            httpClient = hdpiClient,
            currentVersionName = "1.0.0",
            apiBaseUrl = "https://api.github.com",
            supportedAbisProvider = { arm64Only }
        )
        val hdpiInfo = hdpiUpdater.checkForUpdate(owner = "o", repo = "r").getOrThrow()
        assertEquals("PureStream-hdpi-universal.apk", hdpiInfo.apkAssetName)
        assertTrue(hdpiUpdater.downloadUpdate(hdpiInfo).isSuccess)
        assertTrue(hdpiUpdater.state.value is UpdateDownloadState.ReadyToInstall)

        // 4. Release with ONLY split_config.arm64_v8a.apk (real split AXML) -> STILL rejected by AXML validation!
        val realSplitBytes = buildMinimalApkZipBytes(
            includeManifest = true,
            nativeAbis = listOf("arm64-v8a"),
            manifestBytes = buildBinaryAndroidManifest(
                packageName = "io.github.kasuganobot.stream",
                split = "config.arm64_v8a",
                utf8StringPool = true
            )
        )
        val splitOnlyReleaseJson = """
            {
              "tag_name": "v2.1.0",
              "name": "PureStream v2.1.0 Split Only",
              "draft": false,
              "prerelease": false,
              "assets": [
                {
                  "id": 103,
                  "name": "split_config.arm64_v8a.apk",
                  "size": ${realSplitBytes.size},
                  "browser_download_url": "https://cdn.example.com/split_config.arm64_v8a.apk"
                }
              ]
            }
        """.trimIndent()
        val splitOnlyClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val url = chain.request().url.toString()
                when {
                    url.endsWith("/releases/latest") -> Response.Builder()
                        .request(chain.request())
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body(splitOnlyReleaseJson.toResponseBody("application/json".toMediaType()))
                        .build()

                    url.endsWith("split_config.arm64_v8a.apk") -> Response.Builder()
                        .request(chain.request())
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body(realSplitBytes.toResponseBody("application/vnd.android.package-archive".toMediaType()))
                        .build()

                    else -> error("Unexpected URL: $url")
                }
            }
            .build()
        val splitCacheDir = tempFolder.newFolder("codex_r3_18_split_only_cache")
        val splitUpdater = GithubReleaseUpdater(
            context = TestCacheContext(splitCacheDir),
            httpClient = splitOnlyClient,
            currentVersionName = "1.0.0",
            apiBaseUrl = "https://api.github.com",
            supportedAbisProvider = { arm64Only }
        )
        val splitInfo = splitUpdater.checkForUpdate(owner = "o", repo = "r").getOrThrow()
        assertEquals("split_config.arm64_v8a.apk", splitInfo.apkAssetName)
        val splitDl = splitUpdater.downloadUpdate(splitInfo)
        assertTrue("Real split APK must still be rejected by binary AXML validation", splitDl.isFailure)
        val splitErr = splitUpdater.state.value
        assertTrue("Expected Error state, got $splitErr", splitErr is UpdateDownloadState.Error)
        assertTrue((splitErr as UpdateDownloadState.Error).message.contains("config.arm64_v8a"))
        assertFalse(File(splitCacheDir, "updates/split_config.arm64_v8a.apk").exists())
    }

    private fun findHostAapt2AndAndroidJar(): Pair<File, File>? {
        val sdkCandidates = listOfNotNull(
            System.getenv("ANDROID_HOME"),
            System.getenv("ANDROID_SDK_ROOT"),
            File(System.getProperty("user.home"), "Library/Android/sdk").absolutePath,
            File(System.getProperty("user.home"), "Android/Sdk").absolutePath
        ).map(::File).filter { it.isDirectory }

        for (sdkDir in sdkCandidates) {
            val aapt2 = File(sdkDir, "build-tools")
                .listFiles()
                ?.filter { it.isDirectory }
                ?.sortedByDescending { it.name }
                ?.map { File(it, "aapt2") }
                ?.firstOrNull { it.isFile && it.canExecute() }
                ?: continue
            val androidJar = File(sdkDir, "platforms")
                .listFiles()
                ?.filter { it.isDirectory }
                ?.sortedByDescending { it.name }
                ?.map { File(it, "android.jar") }
                ?.firstOrNull { it.isFile }
                ?: continue
            return aapt2 to androidJar
        }
        return null
    }

    private fun compileRealApkWithAapt2(
        aapt2: File,
        androidJar: File,
        manifestXml: String,
        outputApk: File,
        minSdkVersion: String? = "26",
        targetSdkVersion: String? = "35"
    ) {
        val manifestFile = File(outputApk.parentFile, "${outputApk.nameWithoutExtension}_AndroidManifest.xml")
        manifestFile.writeText(manifestXml)
        val cmd = mutableListOf(
            aapt2.absolutePath,
            "link",
            "-I", androidJar.absolutePath,
            "--manifest", manifestFile.absolutePath,
            "-o", outputApk.absolutePath
        )
        if (minSdkVersion != null) {
            cmd += listOf("--min-sdk-version", minSdkVersion)
        }
        if (targetSdkVersion != null) {
            cmd += listOf("--target-sdk-version", targetSdkVersion)
        }
        val process = ProcessBuilder(cmd).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader(Charsets.UTF_8).readText()
        val finished = process.waitFor(30, TimeUnit.SECONDS)
        assertTrue("aapt2 link timed out:\n$output", finished)
        assertEquals("aapt2 link failed:\n$output", 0, process.exitValue())
        assertTrue("Expected compiled APK at ${outputApk.absolutePath}", outputApk.isFile)
    }

    private fun findHostZipalign(aapt2: File): File? =
        File(aapt2.parentFile, "zipalign").takeIf { it.isFile && it.canExecute() }

    private fun findHostApksigner(aapt2: File): File? =
        File(aapt2.parentFile, "apksigner").takeIf { it.isFile && it.canExecute() }

    private fun runHostZipalign(zipalign: File, inputApk: File, outputApk: File) {
        val proc = ProcessBuilder(
            zipalign.absolutePath,
            "-f",
            "-p",
            "4",
            inputApk.absolutePath,
            outputApk.absolutePath
        ).redirectErrorStream(true).start()
        val out = proc.inputStream.bufferedReader(Charsets.UTF_8).readText()
        assertTrue("zipalign timed out:\n$out", proc.waitFor(30, TimeUnit.SECONDS))
        assertEquals("zipalign failed:\n$out", 0, proc.exitValue())
        assertTrue("Expected aligned APK at ${outputApk.absolutePath}", outputApk.isFile)
    }

    private fun writeStoredZipEntry(
        baos: ByteArrayOutputStream,
        zos: ZipOutputStream,
        entryName: String,
        bytes: ByteArray,
        alignTo: Int = 4
    ) {
        zos.flush()
        val crc = CRC32().apply { update(bytes) }.value
        val entry = ZipEntry(entryName).apply {
            method = ZipEntry.STORED
            size = bytes.size.toLong()
            compressedSize = bytes.size.toLong()
            this.crc = crc
            if (alignTo > 1) {
                val baseDataOffset = baos.size() + 30 + entryName.toByteArray(Charsets.UTF_8).size
                val pad = (alignTo - (baseDataOffset % alignTo)) % alignTo
                if (pad > 0) {
                    extra = ByteArray(pad)
                }
            }
        }
        zos.putNextEntry(entry)
        zos.write(bytes)
        zos.closeEntry()
    }

    private fun repackageLinkedApkWithNativeAbis(
        linkedApk: File,
        nativeAbis: List<String>,
        aapt2: File,
        workDir: File,
        outputName: String
    ): ByteArray {
        val rawOut = ByteArrayOutputStream()
        ZipFile(linkedApk).use { srcZip ->
            ZipOutputStream(rawOut).use { dstZip ->
                val entries = srcZip.entries()
                while (entries.hasMoreElements()) {
                    val entry = entries.nextElement()
                    if (entry.isDirectory) continue
                    val entryBytes = srcZip.getInputStream(entry).use { it.readBytes() }
                    if (entry.name == "resources.arsc") {
                        // Store uncompressed; real host zipalign below writes LFH-only 4-byte padding
                        // (falling back to inline 4-byte alignment if zipalign is absent).
                        val alignFallback = if (findHostZipalign(aapt2) != null) 0 else 4
                        writeStoredZipEntry(rawOut, dstZip, entry.name, entryBytes, alignTo = alignFallback)
                    } else {
                        dstZip.putNextEntry(ZipEntry(entry.name))
                        dstZip.write(entryBytes)
                        dstZip.closeEntry()
                    }
                }
                for (abi in nativeAbis) {
                    dstZip.putNextEntry(ZipEntry("lib/$abi/libpurestream.so"))
                    dstZip.write(byteArrayOf(0x7F, 0x45, 0x4C, 0x46))
                    dstZip.closeEntry()
                }
            }
        }
        val zipalign = findHostZipalign(aapt2) ?: return rawOut.toByteArray()
        val unalignedFile = File(workDir, "${outputName}_unaligned.apk").apply {
            writeBytes(rawOut.toByteArray())
        }
        val alignedFile = File(workDir, "${outputName}_aligned.apk")
        runHostZipalign(zipalign, unalignedFile, alignedFile)
        return alignedFile.readBytes()
    }

    @Test
    fun `validateApkArchive and downloadUpdate reject root manifest android isSplitRequired true and fall back to universal APK`() = runBlocking {
        // Exact Codex Round 4 Finding #18 repro:
        // 1. Synthetic binary AXML with android:isSplitRequired="true" on root <manifest> (UTF-16LE, UTF-8, and stripped resId-only)
        for (utf8 in listOf(false, true)) {
            val label = if (utf8) "UTF-8" else "UTF-16LE"
            val rootSplitRequiredNamed = buildBinaryAndroidManifest(
                manifestIsSplitRequired = true,
                utf8StringPool = utf8,
                stripAttrNamesWithResId = false
            )
            val errNamed = GithubReleaseUpdater.validateBinaryAndroidManifest(rootSplitRequiredNamed)
            assertNotNull("Root <manifest android:isSplitRequired=\"true\"> ($label) must be rejected", errNamed)
            assertTrue("Expected isSplitRequired error, got: $errNamed", errNamed!!.contains("isSplitRequired"))

            val rootSplitRequiredStripped = buildBinaryAndroidManifest(
                manifestIsSplitRequired = true,
                utf8StringPool = utf8,
                stripAttrNamesWithResId = true
            )
            val errStripped = GithubReleaseUpdater.validateBinaryAndroidManifest(rootSplitRequiredStripped)
            assertNotNull("Stripped-name root <manifest isSplitRequired=\"true\"> ($label) must be rejected", errStripped)
            assertTrue("Expected isSplitRequired error, got: $errStripped", errStripped!!.contains("isSplitRequired"))

            val rootSplitRequiredFalse = buildBinaryAndroidManifest(
                manifestIsSplitRequired = false,
                utf8StringPool = utf8
            )
            assertNull(
                "Root <manifest android:isSplitRequired=\"false\"> ($label) must pass",
                GithubReleaseUpdater.validateBinaryAndroidManifest(rootSplitRequiredFalse)
            )
        }

        // 2. Compile REAL APKs with host aapt2 when Android SDK build-tools is present, otherwise use synthetic AXML
        val aapt2Tools = findHostAapt2AndAndroidJar()
        val splitRequiredArm64Bytes: ByteArray
        val standaloneUniversalBytes: ByteArray
        if (aapt2Tools != null) {
            val (aapt2, androidJar) = aapt2Tools
            val aaptDir = tempFolder.newFolder("codex_r4_18_aapt2")
            val splitRequiredApk = File(aaptDir, "root_split_required.apk")
            val standaloneApk = File(aaptDir, "standalone.apk")

            compileRealApkWithAapt2(
                aapt2 = aapt2,
                androidJar = androidJar,
                manifestXml = """
                    <?xml version="1.0" encoding="utf-8"?>
                    <manifest xmlns:android="http://schemas.android.com/apk/res/android"
                        package="io.github.kasuganobot.stream"
                        android:versionCode="200"
                        android:versionName="2.0.0"
                        android:isSplitRequired="true">
                        <application android:label="PureStream" />
                    </manifest>
                """.trimIndent(),
                outputApk = splitRequiredApk
            )
            compileRealApkWithAapt2(
                aapt2 = aapt2,
                androidJar = androidJar,
                manifestXml = """
                    <?xml version="1.0" encoding="utf-8"?>
                    <manifest xmlns:android="http://schemas.android.com/apk/res/android"
                        package="io.github.kasuganobot.stream"
                        android:versionCode="200"
                        android:versionName="2.0.0">
                        <application android:label="PureStream" />
                    </manifest>
                """.trimIndent(),
                outputApk = standaloneApk
            )

            val realErr = GithubReleaseUpdater.validateApkArchive(
                splitRequiredApk,
                supportedAbis = listOf("arm64-v8a")
            )
            assertNotNull("Real aapt2-compiled <manifest android:isSplitRequired=\"true\"> APK must be rejected", realErr)
            assertTrue("Expected isSplitRequired error, got: $realErr", realErr!!.contains("isSplitRequired"))
            assertNull(
                "Real aapt2-compiled standalone APK must pass validation",
                GithubReleaseUpdater.validateApkArchive(standaloneApk, supportedAbis = listOf("arm64-v8a"))
            )

            splitRequiredArm64Bytes = splitRequiredApk.readBytes()
            standaloneUniversalBytes = standaloneApk.readBytes()
        } else {
            splitRequiredArm64Bytes = buildMinimalApkZipBytes(
                includeManifest = true,
                nativeAbis = listOf("arm64-v8a"),
                manifestBytes = buildBinaryAndroidManifest(
                    manifestIsSplitRequired = true,
                    utf8StringPool = true
                )
            )
            standaloneUniversalBytes = buildMinimalApkZipBytes(
                includeManifest = true,
                nativeAbis = listOf("arm64-v8a", "armeabi-v7a"),
                manifestBytes = buildBinaryAndroidManifest(utf8StringPool = true)
            )
        }

        // 3. End-to-end downloadUpdate rejects arm64-v8a base split APK and automatically falls back to universal APK
        val releaseJson = """
            {
              "tag_name": "v2.0.0",
              "name": "PureStream v2.0.0",
              "draft": false,
              "prerelease": false,
              "assets": [
                {
                  "id": 201,
                  "name": "PureStream-v2.0.0-arm64-v8a.apk",
                  "size": ${splitRequiredArm64Bytes.size},
                  "browser_download_url": "https://cdn.example.com/PureStream-v2.0.0-arm64-v8a.apk"
                },
                {
                  "id": 202,
                  "name": "PureStream-v2.0.0-universal.apk",
                  "size": ${standaloneUniversalBytes.size},
                  "browser_download_url": "https://cdn.example.com/PureStream-v2.0.0-universal.apk"
                }
              ]
            }
        """.trimIndent()

        val requestedDownloads = ArrayList<String>()
        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val url = chain.request().url.toString()
                when {
                    url.endsWith("/releases/latest") -> Response.Builder()
                        .request(chain.request())
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body(releaseJson.toResponseBody("application/json".toMediaType()))
                        .build()

                    url.endsWith("PureStream-v2.0.0-arm64-v8a.apk") -> {
                        requestedDownloads.add("arm64-v8a")
                        Response.Builder()
                            .request(chain.request())
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .body(splitRequiredArm64Bytes.toResponseBody("application/vnd.android.package-archive".toMediaType()))
                            .build()
                    }

                    url.endsWith("PureStream-v2.0.0-universal.apk") -> {
                        requestedDownloads.add("universal")
                        Response.Builder()
                            .request(chain.request())
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .body(standaloneUniversalBytes.toResponseBody("application/vnd.android.package-archive".toMediaType()))
                            .build()
                    }

                    else -> error("Unexpected URL: $url")
                }
            }
            .build()

        val cacheDir = tempFolder.newFolder("codex_r4_18_fallback_cache")
        val updater = GithubReleaseUpdater(
            context = TestCacheContext(cacheDir),
            httpClient = client,
            currentVersionName = "1.0.0",
            apiBaseUrl = "https://api.github.com",
            supportedAbisProvider = { listOf("arm64-v8a") }
        )

        val info = updater.checkForUpdate(owner = "o", repo = "r").getOrThrow()
        assertEquals("PureStream-v2.0.0-arm64-v8a.apk", info.apkAssetName)
        val dlRes = updater.downloadUpdate(info)
        assertTrue("Expected fallback to PureStream-v2.0.0-universal.apk to succeed: ${dlRes.exceptionOrNull()}", dlRes.isSuccess)
        assertEquals(listOf("arm64-v8a", "universal"), requestedDownloads)

        val ready = updater.state.value as UpdateDownloadState.ReadyToInstall
        assertEquals("PureStream-v2.0.0-universal.apk", ready.info.apkAssetName)
        assertEquals(File(cacheDir, "updates/PureStream-v2.0.0-universal.apk"), ready.apkFile)
        assertFalse(File(cacheDir, "updates/PureStream-v2.0.0-arm64-v8a.apk").exists())
    }

    @Test
    fun `validateBinaryAndroidManifest and validateApkArchive strictly enforce Android XML namespace on split attributes`() {
        val customNs = "http://example.com/ns"
        val androidNs = "http://schemas.android.com/apk/res/android"

        // 1. Synthetic binary AXML checks in both UTF-16LE and UTF-8
        for (utf8 in listOf(false, true)) {
            val label = if (utf8) "UTF-8" else "UTF-16LE"

            // android:isSplitRequired="true" (with Android namespace, even without resId) -> REJECTED!
            val androidNsNamedOnly = buildBinaryAndroidManifest(
                utf8StringPool = utf8,
                extraManifestAttrs = listOf(
                    AxmlAttrSpec(
                        namespace = androidNs,
                        name = "isSplitRequired",
                        resId = 0,
                        boolValue = true
                    )
                )
            )
            assertNotNull(
                "<manifest android:isSplitRequired=\"true\"> ($label) must be rejected",
                GithubReleaseUpdater.validateBinaryAndroidManifest(androidNsNamedOnly)
            )

            // Un-namespaced isSplitRequired="true" on <manifest> -> ACCEPTED!
            val unnamespacedManifestSplitReq = buildBinaryAndroidManifest(
                utf8StringPool = utf8,
                extraManifestAttrs = listOf(
                    AxmlAttrSpec(
                        namespace = null,
                        name = "isSplitRequired",
                        resId = 0,
                        boolValue = true
                    )
                )
            )
            assertNull(
                "<manifest isSplitRequired=\"true\"> (no namespace, $label) must be accepted",
                GithubReleaseUpdater.validateBinaryAndroidManifest(unnamespacedManifestSplitReq)
            )

            // Custom-namespaced custom:isSplitRequired="true", custom:isFeatureSplit="true",
            // custom:requiredSplitTypes="base__abi", custom:split="foo", custom:configForSplit="base" -> ACCEPTED!
            val customNsManifest = buildBinaryAndroidManifest(
                utf8StringPool = utf8,
                extraManifestAttrs = listOf(
                    AxmlAttrSpec(namespace = customNs, name = "isSplitRequired", resId = 0, boolValue = true),
                    AxmlAttrSpec(namespace = customNs, name = "isFeatureSplit", resId = 0, boolValue = true),
                    AxmlAttrSpec(namespace = customNs, name = "requiredSplitTypes", resId = 0, stringValue = "base__abi"),
                    AxmlAttrSpec(namespace = customNs, name = "split", resId = 0, stringValue = "foo"),
                    AxmlAttrSpec(namespace = customNs, name = "configForSplit", resId = 0, stringValue = "base")
                ),
                extraAppAttrs = listOf(
                    AxmlAttrSpec(namespace = null, name = "isSplitRequired", resId = 0, boolValue = true),
                    AxmlAttrSpec(namespace = customNs, name = "isSplitRequired", resId = 0, boolValue = true)
                )
            )
            assertNull(
                "Custom-namespaced and un-namespaced non-framework attributes ($label) must be accepted",
                GithubReleaseUpdater.validateBinaryAndroidManifest(customNsManifest)
            )

            // Un-namespaced split="foo" on <manifest> -> STILL REJECTED!
            val unnamespacedSplit = buildBinaryAndroidManifest(
                split = "foo",
                utf8StringPool = utf8
            )
            assertNotNull(
                "Un-namespaced <manifest split=\"foo\"> ($label) must still be rejected",
                GithubReleaseUpdater.validateBinaryAndroidManifest(unnamespacedSplit)
            )

            // android:split="foo" (wrong namespace for split, which is un-namespaced in AOSP) -> ACCEPTED!
            val androidNsSplit = buildBinaryAndroidManifest(
                utf8StringPool = utf8,
                extraManifestAttrs = listOf(
                    AxmlAttrSpec(namespace = androidNs, name = "split", resId = 0, stringValue = "foo")
                )
            )
            assertNull(
                "Namespaced android:split=\"foo\" ($label) must not be misclassified as un-namespaced manifest split",
                GithubReleaseUpdater.validateBinaryAndroidManifest(androidNsSplit)
            )
        }

        // 2. Real host aapt2 link verification (exact Codex Round 5 Finding #18 repro)
        val aapt2Tools = findHostAapt2AndAndroidJar()
        if (aapt2Tools != null) {
            val (aapt2, androidJar) = aapt2Tools
            val aaptDir = tempFolder.newFolder("codex_r5_18_aapt2_ns")

            val realAndroidSplitReqApk = File(aaptDir, "android_is_split_required.apk")
            compileRealApkWithAapt2(
                aapt2 = aapt2,
                androidJar = androidJar,
                manifestXml = """
                    <?xml version="1.0" encoding="utf-8"?>
                    <manifest xmlns:android="http://schemas.android.com/apk/res/android"
                        package="io.github.kasuganobot.stream"
                        android:versionCode="201"
                        android:versionName="2.0.1"
                        android:isSplitRequired="true">
                        <application android:label="PureStream" />
                    </manifest>
                """.trimIndent(),
                outputApk = realAndroidSplitReqApk
            )
            val rejectedErr = GithubReleaseUpdater.validateApkArchive(
                realAndroidSplitReqApk,
                supportedAbis = listOf("arm64-v8a")
            )
            assertNotNull("Real aapt2 <manifest android:isSplitRequired=\"true\"> MUST be rejected", rejectedErr)
            assertTrue("Expected isSplitRequired error, got: $rejectedErr", rejectedErr!!.contains("isSplitRequired"))

            val realUnnamespacedSplitReqApk = File(aaptDir, "unnamespaced_is_split_required.apk")
            compileRealApkWithAapt2(
                aapt2 = aapt2,
                androidJar = androidJar,
                manifestXml = """
                    <?xml version="1.0" encoding="utf-8"?>
                    <manifest xmlns:android="http://schemas.android.com/apk/res/android"
                        package="io.github.kasuganobot.stream"
                        android:versionCode="201"
                        android:versionName="2.0.1"
                        isSplitRequired="true">
                        <application android:label="PureStream" isSplitRequired="true" />
                    </manifest>
                """.trimIndent(),
                outputApk = realUnnamespacedSplitReqApk
            )
            assertNull(
                "Real aapt2 <manifest isSplitRequired=\"true\"> (no namespace) MUST be accepted",
                GithubReleaseUpdater.validateApkArchive(realUnnamespacedSplitReqApk, supportedAbis = listOf("arm64-v8a"))
            )

            val realCustomNsSplitReqApk = File(aaptDir, "custom_ns_is_split_required.apk")
            compileRealApkWithAapt2(
                aapt2 = aapt2,
                androidJar = androidJar,
                manifestXml = """
                    <?xml version="1.0" encoding="utf-8"?>
                    <manifest xmlns:android="http://schemas.android.com/apk/res/android"
                        xmlns:custom="http://example.com/ns"
                        package="io.github.kasuganobot.stream"
                        android:versionCode="201"
                        android:versionName="2.0.1"
                        custom:isSplitRequired="true">
                        <application android:label="PureStream" custom:isSplitRequired="true" />
                    </manifest>
                """.trimIndent(),
                outputApk = realCustomNsSplitReqApk
            )
            assertNull(
                "Real aapt2 <manifest custom:isSplitRequired=\"true\"> MUST be accepted",
                GithubReleaseUpdater.validateApkArchive(realCustomNsSplitReqApk, supportedAbis = listOf("arm64-v8a"))
            )

            val realCustomNsSplitApk = File(aaptDir, "custom_ns_split.apk")
            compileRealApkWithAapt2(
                aapt2 = aapt2,
                androidJar = androidJar,
                manifestXml = """
                    <?xml version="1.0" encoding="utf-8"?>
                    <manifest xmlns:android="http://schemas.android.com/apk/res/android"
                        xmlns:custom="http://example.com/ns"
                        package="io.github.kasuganobot.stream"
                        android:versionCode="201"
                        android:versionName="2.0.1"
                        custom:split="foo">
                        <application android:label="PureStream" />
                    </manifest>
                """.trimIndent(),
                outputApk = realCustomNsSplitApk
            )
            assertNull(
                "Real aapt2 <manifest custom:split=\"foo\"> MUST be accepted",
                GithubReleaseUpdater.validateApkArchive(realCustomNsSplitApk, supportedAbis = listOf("arm64-v8a"))
            )

            val realUnnamespacedSplitApk = File(aaptDir, "real_split.apk")
            compileRealApkWithAapt2(
                aapt2 = aapt2,
                androidJar = androidJar,
                manifestXml = """
                    <?xml version="1.0" encoding="utf-8"?>
                    <manifest xmlns:android="http://schemas.android.com/apk/res/android"
                        package="io.github.kasuganobot.stream"
                        android:versionCode="201"
                        android:versionName="2.0.1"
                        split="config.arm64_v8a">
                        <application android:label="PureStream" />
                    </manifest>
                """.trimIndent(),
                outputApk = realUnnamespacedSplitApk
            )
            val realSplitErr = GithubReleaseUpdater.validateApkArchive(
                realUnnamespacedSplitApk,
                supportedAbis = listOf("arm64-v8a")
            )
            assertNotNull("Real aapt2 un-namespaced <manifest split=\"config.arm64_v8a\"> MUST be rejected", realSplitErr)
            assertTrue("Expected split error, got: $realSplitErr", realSplitErr!!.contains("config.arm64_v8a"))

            // Shared string-pool edge case: android:isSplitRequired="false" alongside custom:isSplitRequired="true"
            // and un-namespaced isSplitRequired="true" (aapt2 may share the string pool entry with resId 0x01010591!)
            val sharedPoolApk = File(aaptDir, "shared_pool_android_false_custom_true.apk")
            compileRealApkWithAapt2(
                aapt2 = aapt2,
                androidJar = androidJar,
                manifestXml = """
                    <?xml version="1.0" encoding="utf-8"?>
                    <manifest xmlns:android="http://schemas.android.com/apk/res/android"
                        xmlns:custom="http://example.com/ns"
                        package="io.github.kasuganobot.stream"
                        android:versionCode="201"
                        android:versionName="2.0.1"
                        android:isSplitRequired="false"
                        custom:isSplitRequired="true"
                        isSplitRequired="true">
                        <application android:label="PureStream" />
                    </manifest>
                """.trimIndent(),
                outputApk = sharedPoolApk
            )
            assertNull(
                "Real aapt2 manifest with android:isSplitRequired=\"false\" + custom/un-namespaced isSplitRequired=\"true\" MUST be accepted",
                GithubReleaseUpdater.validateApkArchive(sharedPoolApk, supportedAbis = listOf("arm64-v8a"))
            )
        }
    }

    @Test
    fun `validateBinaryAndroidManifest and validateApkArchive accept prefix-qualified application element by local name while keeping strict attribute namespace checks`() {
        // Exact Codex Round 6 Finding #18 repro:
        // AOSP ApkLiteParseUtils.java#L505 recognizes <application> (and <manifest>) by local element name
        // (accepting <x:application>), while strictly enforcing Android XML namespace on attributes.
        val xNs = "http://example.com/x"

        // 1. Synthetic binary AXML checks in both UTF-16LE and UTF-8
        for (utf8 in listOf(false, true)) {
            val label = if (utf8) "UTF-8" else "UTF-16LE"

            val prefixedAppManifest = buildBinaryAndroidManifest(
                utf8StringPool = utf8,
                applicationElementNamespace = xNs
            )
            assertNull(
                "<manifest><x:application/></manifest> ($label) MUST be accepted as valid standalone APK",
                GithubReleaseUpdater.validateBinaryAndroidManifest(prefixedAppManifest)
            )

            val prefixedManifestAndApp = buildBinaryAndroidManifest(
                utf8StringPool = utf8,
                manifestElementNamespace = xNs,
                applicationElementNamespace = xNs
            )
            assertNull(
                "<x:manifest><x:application/></x:manifest> ($label) MUST be accepted by local element name",
                GithubReleaseUpdater.validateBinaryAndroidManifest(prefixedManifestAndApp)
            )

            val prefixedAppWithAndroidSplitReq = buildBinaryAndroidManifest(
                utf8StringPool = utf8,
                applicationElementNamespace = xNs,
                isSplitRequired = true
            )
            val splitErr = GithubReleaseUpdater.validateBinaryAndroidManifest(prefixedAppWithAndroidSplitReq)
            assertNotNull(
                "<x:application android:isSplitRequired=\"true\"/> ($label) MUST still be rejected",
                splitErr
            )
            assertTrue("Expected isSplitRequired error, got: $splitErr", splitErr!!.contains("isSplitRequired"))

            val prefixedAppWithCustomSplitReq = buildBinaryAndroidManifest(
                utf8StringPool = utf8,
                applicationElementNamespace = xNs,
                extraAppAttrs = listOf(
                    AxmlAttrSpec(namespace = xNs, name = "isSplitRequired", resId = 0, boolValue = true)
                )
            )
            assertNull(
                "<x:application x:isSplitRequired=\"true\"/> ($label) MUST be accepted (non-Android attr namespace)",
                GithubReleaseUpdater.validateBinaryAndroidManifest(prefixedAppWithCustomSplitReq)
            )
        }

        // 2. Real host aapt2 link verification (SDK build-tools)
        val aapt2Tools = findHostAapt2AndAndroidJar()
        if (aapt2Tools != null) {
            val (aapt2, androidJar) = aapt2Tools
            val aaptDir = tempFolder.newFolder("codex_r6_18_aapt2_prefixed_app")

            val prefixedAppApk = File(aaptDir, "prefixed_x_application.apk")
            compileRealApkWithAapt2(
                aapt2 = aapt2,
                androidJar = androidJar,
                manifestXml = """
                    <?xml version="1.0" encoding="utf-8"?>
                    <manifest xmlns:android="http://schemas.android.com/apk/res/android"
                        xmlns:x="http://example.com/x"
                        package="io.github.kasuganobot.stream"
                        android:versionCode="202"
                        android:versionName="2.0.2">
                        <x:application android:label="PureStream" />
                    </manifest>
                """.trimIndent(),
                outputApk = prefixedAppApk
            )
            assertNull(
                "Real aapt2-linked APK with <x:application android:label=\"PureStream\"/> MUST be accepted as standalone valid APK",
                GithubReleaseUpdater.validateApkArchive(prefixedAppApk, supportedAbis = listOf("arm64-v8a"))
            )

            val prefixedAppAndroidSplitReqApk = File(aaptDir, "prefixed_x_app_android_split_req.apk")
            compileRealApkWithAapt2(
                aapt2 = aapt2,
                androidJar = androidJar,
                manifestXml = """
                    <?xml version="1.0" encoding="utf-8"?>
                    <manifest xmlns:android="http://schemas.android.com/apk/res/android"
                        xmlns:x="http://example.com/x"
                        package="io.github.kasuganobot.stream"
                        android:versionCode="202"
                        android:versionName="2.0.2">
                        <x:application android:label="PureStream" android:isSplitRequired="true" />
                    </manifest>
                """.trimIndent(),
                outputApk = prefixedAppAndroidSplitReqApk
            )
            val realSplitErr = GithubReleaseUpdater.validateApkArchive(
                prefixedAppAndroidSplitReqApk,
                supportedAbis = listOf("arm64-v8a")
            )
            assertNotNull(
                "Real aapt2-linked APK with <x:application android:isSplitRequired=\"true\"/> MUST be rejected",
                realSplitErr
            )
            assertTrue("Expected isSplitRequired error, got: $realSplitErr", realSplitErr!!.contains("isSplitRequired"))

            val prefixedAppCustomSplitReqApk = File(aaptDir, "prefixed_x_app_custom_split_req.apk")
            compileRealApkWithAapt2(
                aapt2 = aapt2,
                androidJar = androidJar,
                manifestXml = """
                    <?xml version="1.0" encoding="utf-8"?>
                    <manifest xmlns:android="http://schemas.android.com/apk/res/android"
                        xmlns:x="http://example.com/x"
                        package="io.github.kasuganobot.stream"
                        android:versionCode="202"
                        android:versionName="2.0.2">
                        <x:application android:label="PureStream" x:isSplitRequired="true" />
                    </manifest>
                """.trimIndent(),
                outputApk = prefixedAppCustomSplitReqApk
            )
            assertNull(
                "Real aapt2-linked APK with <x:application x:isSplitRequired=\"true\"/> MUST be accepted",
                GithubReleaseUpdater.validateApkArchive(prefixedAppCustomSplitReqApk, supportedAbis = listOf("arm64-v8a"))
            )
        }
    }

    @Test
    fun `validateBinaryAndroidManifest rejects empty missing namespaced non-string and invalid package names in UTF16 and UTF8`() {
        // 1. Direct isValidAndroidPackageName boundary checks (AOSP FrameworkParsingPackageUtils rules)
        for (validPkg in listOf("io.github.kasuganobot.stream", "com.a_1.b2", "a.B")) {
            assertTrue("Expected valid package name: $validPkg", GithubReleaseUpdater.isValidAndroidPackageName(validPkg))
        }
        val invalidPackages = listOf(
            "",
            "   ",
            "nodot",
            ".com.app",
            "com.app.",
            "com..app",
            "com.1bad.app",
            "com._bad.app",
            "com.bad-dash.app",
            "com.trailing.",
            "com.示例.app",
            "com.app\u0000.x"
        )
        assertFalse(GithubReleaseUpdater.isValidAndroidPackageName(null))
        for (badPkg in invalidPackages) {
            assertFalse("Expected invalid package name: '$badPkg'", GithubReleaseUpdater.isValidAndroidPackageName(badPkg))
        }

        val androidNs = "http://schemas.android.com/apk/res/android"
        for (utf8 in listOf(false, true)) {
            val label = if (utf8) "UTF-8" else "UTF-16LE"

            // Valid package passes
            assertNull(
                "Valid package ($label) must pass",
                GithubReleaseUpdater.validateBinaryAndroidManifest(
                    buildBinaryAndroidManifest(packageName = "com.a_1.b2", utf8StringPool = utf8)
                )
            )

            // Every invalid syntax (including empty string "") is rejected
            for (badPkg in invalidPackages) {
                val err = GithubReleaseUpdater.validateBinaryAndroidManifest(
                    buildBinaryAndroidManifest(packageName = badPkg, utf8StringPool = utf8)
                )
                assertNotNull("Invalid manifest package='$badPkg' ($label) MUST be rejected", err)
                assertTrue("Error should mention package, got: $err", err!!.contains("package"))
            }

            // Missing package attribute is rejected
            val missingErr = GithubReleaseUpdater.validateBinaryAndroidManifest(
                buildBinaryAndroidManifest(packageName = null, utf8StringPool = utf8)
            )
            assertNotNull("Missing manifest package ($label) MUST be rejected", missingErr)
            assertTrue("Error should mention package, got: $missingErr", missingErr!!.contains("package"))

            // Namespaced android:package="io.github.kasuganobot.stream" (not unnamespaced) is rejected
            val namespacedErr = GithubReleaseUpdater.validateBinaryAndroidManifest(
                buildBinaryAndroidManifest(
                    packageName = null,
                    utf8StringPool = utf8,
                    extraManifestAttrs = listOf(
                        AxmlAttrSpec(
                            namespace = androidNs,
                            name = "package",
                            stringValue = "io.github.kasuganobot.stream"
                        )
                    )
                )
            )
            assertNotNull("Namespaced android:package ($label) MUST be rejected", namespacedErr)
            assertTrue("Error should mention package, got: $namespacedErr", namespacedErr!!.contains("package"))

            // Non-string typed package (boolean, integer without raw string, and integer with raw string) -> rejected
            for (nonStringAttr in listOf(
                AxmlAttrSpec(name = "package", boolValue = true),
                AxmlAttrSpec(name = "package", intValue = 42),
                AxmlAttrSpec(
                    name = "package",
                    intValue = 42,
                    rawValueWithNonStringType = "io.github.kasuganobot.stream"
                )
            )) {
                val typedErr = GithubReleaseUpdater.validateBinaryAndroidManifest(
                    buildBinaryAndroidManifest(
                        packageName = null,
                        utf8StringPool = utf8,
                        extraManifestAttrs = listOf(nonStringAttr)
                    )
                )
                assertNotNull("Non-string typed package=$nonStringAttr ($label) MUST be rejected", typedErr)
                assertTrue("Error should mention package, got: $typedErr", typedErr!!.contains("package"))
            }
        }
    }

    @Test
    fun `validateApkArchive and downloadUpdate reject preferred ABI APK with empty package and fall back to universal APK`() = runBlocking {
        // Exact Codex Round 8 Finding #18 repro:
        // Preferred arm64-v8a APK has <manifest package=""> + <application>;
        // validateApkArchive() must reject it and downloadUpdate() must fall back to the valid
        // universal APK instead of emitting ReadyToInstall on the broken arm64-v8a APK!
        val emptyPkgArm64Bytes = buildMinimalApkZipBytes(
            includeManifest = true,
            nativeAbis = listOf("arm64-v8a"),
            manifestBytes = buildBinaryAndroidManifest(
                packageName = "",
                includeApplication = true,
                utf8StringPool = true
            )
        )
        val validUniversalBytes = buildMinimalApkZipBytes(
            includeManifest = true,
            nativeAbis = listOf("arm64-v8a", "armeabi-v7a"),
            manifestBytes = buildBinaryAndroidManifest(
                packageName = "io.github.kasuganobot.stream",
                includeApplication = true,
                utf8StringPool = false
            )
        )

        val brokenApkFile = tempFolder.newFile("codex_r8_18_empty_pkg.apk").apply {
            writeBytes(emptyPkgArm64Bytes)
        }
        val archiveErr = GithubReleaseUpdater.validateApkArchive(
            brokenApkFile,
            supportedAbis = listOf("arm64-v8a")
        )
        assertNotNull("APK with <manifest package=\"\"> MUST fail validateApkArchive", archiveErr)
        assertTrue("Expected package error, got: $archiveErr", archiveErr!!.contains("package"))

        val releaseJson = """
            {
              "tag_name": "v2.2.0",
              "name": "PureStream v2.2.0",
              "draft": false,
              "prerelease": false,
              "assets": [
                {
                  "id": 301,
                  "name": "PureStream-v2.2.0-arm64-v8a.apk",
                  "size": ${emptyPkgArm64Bytes.size},
                  "browser_download_url": "https://cdn.example.com/PureStream-v2.2.0-arm64-v8a.apk"
                },
                {
                  "id": 302,
                  "name": "PureStream-v2.2.0-universal.apk",
                  "size": ${validUniversalBytes.size},
                  "browser_download_url": "https://cdn.example.com/PureStream-v2.2.0-universal.apk"
                }
              ]
            }
        """.trimIndent()

        val requestedDownloads = ArrayList<String>()
        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val url = chain.request().url.toString()
                when {
                    url.endsWith("/releases/latest") -> Response.Builder()
                        .request(chain.request())
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body(releaseJson.toResponseBody("application/json".toMediaType()))
                        .build()

                    url.endsWith("PureStream-v2.2.0-arm64-v8a.apk") -> {
                        requestedDownloads.add("arm64-v8a")
                        Response.Builder()
                            .request(chain.request())
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .body(emptyPkgArm64Bytes.toResponseBody("application/vnd.android.package-archive".toMediaType()))
                            .build()
                    }

                    url.endsWith("PureStream-v2.2.0-universal.apk") -> {
                        requestedDownloads.add("universal")
                        Response.Builder()
                            .request(chain.request())
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .body(validUniversalBytes.toResponseBody("application/vnd.android.package-archive".toMediaType()))
                            .build()
                    }

                    else -> error("Unexpected URL: $url")
                }
            }
            .build()

        val cacheDir = tempFolder.newFolder("codex_r8_18_fallback_cache")
        val updater = GithubReleaseUpdater(
            context = TestCacheContext(cacheDir),
            httpClient = client,
            currentVersionName = "1.0.0",
            apiBaseUrl = "https://api.github.com",
            supportedAbisProvider = { listOf("arm64-v8a") }
        )

        val info = updater.checkForUpdate(owner = "o", repo = "r").getOrThrow()
        assertEquals("PureStream-v2.2.0-arm64-v8a.apk", info.apkAssetName)
        val dlRes = updater.downloadUpdate(info)
        assertTrue("Expected automatic fallback to universal APK to succeed: ${dlRes.exceptionOrNull()}", dlRes.isSuccess)
        assertEquals(listOf("arm64-v8a", "universal"), requestedDownloads)

        val ready = updater.state.value as UpdateDownloadState.ReadyToInstall
        assertEquals("PureStream-v2.2.0-universal.apk", ready.info.apkAssetName)
        assertEquals(File(cacheDir, "updates/PureStream-v2.2.0-universal.apk"), ready.apkFile)
        assertTrue(ready.apkFile.isFile)
        assertFalse(File(cacheDir, "updates/PureStream-v2.2.0-arm64-v8a.apk").exists())
    }

    @Test
    fun `isValidAndroidPackageName validateBinaryAndroidManifest and validateApkArchive enforce 223-char package name boundary`() {
        // Exact Codex Round 9 Finding #18 boundary test:
        // AOSP FrameworkParsingPackageUtils.MAX_FILE_NAME_SIZE = 223.
        assertEquals(223, GithubReleaseUpdater.MAX_ANDROID_PACKAGE_NAME_LENGTH)

        val pkg223 = "com." + "a".repeat(219)
        val pkg224 = "com." + "a".repeat(220)
        val pkg300 = "com." + "a".repeat(296)
        assertEquals(223, pkg223.length)
        assertEquals(224, pkg224.length)
        assertEquals(300, pkg300.length)

        // 1. Direct isValidAndroidPackageName boundary checks
        assertTrue("223-char ASCII package name MUST pass", GithubReleaseUpdater.isValidAndroidPackageName(pkg223))
        assertFalse("224-char ASCII package name MUST be rejected", GithubReleaseUpdater.isValidAndroidPackageName(pkg224))
        assertFalse("300-char ASCII package name MUST be rejected", GithubReleaseUpdater.isValidAndroidPackageName(pkg300))

        // 2. Binary AXML validation in both UTF-16LE and UTF-8 string pools
        for (utf8 in listOf(false, true)) {
            val label = if (utf8) "UTF-8" else "UTF-16LE"

            assertNull(
                "223-char package name ($label) MUST pass validateBinaryAndroidManifest",
                GithubReleaseUpdater.validateBinaryAndroidManifest(
                    buildBinaryAndroidManifest(packageName = pkg223, utf8StringPool = utf8)
                )
            )

            for ((lenLabel, overlongPkg) in listOf("224-char" to pkg224, "300-char" to pkg300)) {
                val err = GithubReleaseUpdater.validateBinaryAndroidManifest(
                    buildBinaryAndroidManifest(packageName = overlongPkg, utf8StringPool = utf8)
                )
                assertNotNull("$lenLabel package name ($label) MUST be rejected by validateBinaryAndroidManifest", err)
                assertTrue("Error should mention package, got: $err", err!!.contains("package"))
            }
        }

        // 3. Synthetic APK archive validation
        val apk223File = tempFolder.newFile("codex_r9_18_pkg223.apk").apply {
            writeBytes(
                buildMinimalApkZipBytes(
                    includeManifest = true,
                    nativeAbis = listOf("arm64-v8a"),
                    manifestBytes = buildBinaryAndroidManifest(packageName = pkg223, utf8StringPool = true)
                )
            )
        }
        assertNull(
            "Synthetic 223-char package APK MUST pass validateApkArchive",
            GithubReleaseUpdater.validateApkArchive(apk223File, supportedAbis = listOf("arm64-v8a"))
        )

        for ((lenLabel, overlongPkg) in listOf("224" to pkg224, "300" to pkg300)) {
            val overlongApk = tempFolder.newFile("codex_r9_18_pkg${lenLabel}.apk").apply {
                writeBytes(
                    buildMinimalApkZipBytes(
                        includeManifest = true,
                        nativeAbis = listOf("arm64-v8a"),
                        manifestBytes = buildBinaryAndroidManifest(packageName = overlongPkg, utf8StringPool = true)
                    )
                )
            }
            val err = GithubReleaseUpdater.validateApkArchive(overlongApk, supportedAbis = listOf("arm64-v8a"))
            assertNotNull("Synthetic $lenLabel-char package APK MUST fail validateApkArchive", err)
            assertTrue("Error should mention package, got: $err", err!!.contains("package"))
        }

        // 4. Real host SDK aapt2 boundary verification when available
        val aapt2Tools = findHostAapt2AndAndroidJar()
        if (aapt2Tools != null) {
            val (aapt2, androidJar) = aapt2Tools
            val aaptDir = tempFolder.newFolder("codex_r9_18_aapt2_pkg_len")
            val realApk223 = File(aaptDir, "pkg_223.apk")
            compileRealApkWithAapt2(
                aapt2 = aapt2,
                androidJar = androidJar,
                manifestXml = """
                    <?xml version="1.0" encoding="utf-8"?>
                    <manifest xmlns:android="http://schemas.android.com/apk/res/android"
                        package="$pkg223"
                        android:versionCode="203"
                        android:versionName="2.0.3">
                        <application android:label="PureStream" />
                    </manifest>
                """.trimIndent(),
                outputApk = realApk223
            )
            assertNull(
                "Real aapt2-compiled 223-char package APK MUST pass validateApkArchive",
                GithubReleaseUpdater.validateApkArchive(realApk223, supportedAbis = listOf("arm64-v8a"))
            )
        }
    }

    @Test
    fun `downloadUpdate rejects preferred ABI APK with 224-char overlong package name and falls back to universal APK`() = runBlocking {
        // Exact Codex Round 9 Finding #18 end-to-end fallback repro:
        // Preferred arm64-v8a APK has a 224-char ASCII package name (> MAX_ANDROID_PACKAGE_NAME_LENGTH=223),
        // placed ahead of a valid universal APK. validateApkArchive() MUST reject it and downloadUpdate()
        // MUST fall back cleanly to the universal APK instead of emitting ReadyToInstall on the broken APK!
        val pkg224 = "com." + "a".repeat(220)
        assertEquals(224, pkg224.length)

        val overlongArm64Bytes = buildMinimalApkZipBytes(
            includeManifest = true,
            nativeAbis = listOf("arm64-v8a"),
            manifestBytes = buildBinaryAndroidManifest(
                packageName = pkg224,
                includeApplication = true,
                utf8StringPool = true
            )
        )
        val validUniversalBytes = buildMinimalApkZipBytes(
            includeManifest = true,
            nativeAbis = listOf("arm64-v8a", "armeabi-v7a"),
            manifestBytes = buildBinaryAndroidManifest(
                packageName = "io.github.kasuganobot.stream",
                includeApplication = true,
                utf8StringPool = false
            )
        )

        val releaseJson = """
            {
              "tag_name": "v2.3.0",
              "name": "PureStream v2.3.0",
              "draft": false,
              "prerelease": false,
              "assets": [
                {
                  "id": 401,
                  "name": "PureStream-v2.3.0-arm64-v8a.apk",
                  "size": ${overlongArm64Bytes.size},
                  "browser_download_url": "https://cdn.example.com/PureStream-v2.3.0-arm64-v8a.apk"
                },
                {
                  "id": 402,
                  "name": "PureStream-v2.3.0-universal.apk",
                  "size": ${validUniversalBytes.size},
                  "browser_download_url": "https://cdn.example.com/PureStream-v2.3.0-universal.apk"
                }
              ]
            }
        """.trimIndent()

        val requestedDownloads = ArrayList<String>()
        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val url = chain.request().url.toString()
                when {
                    url.endsWith("/releases/latest") -> Response.Builder()
                        .request(chain.request())
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body(releaseJson.toResponseBody("application/json".toMediaType()))
                        .build()

                    url.endsWith("PureStream-v2.3.0-arm64-v8a.apk") -> {
                        requestedDownloads.add("arm64-v8a")
                        Response.Builder()
                            .request(chain.request())
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .body(overlongArm64Bytes.toResponseBody("application/vnd.android.package-archive".toMediaType()))
                            .build()
                    }

                    url.endsWith("PureStream-v2.3.0-universal.apk") -> {
                        requestedDownloads.add("universal")
                        Response.Builder()
                            .request(chain.request())
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .body(validUniversalBytes.toResponseBody("application/vnd.android.package-archive".toMediaType()))
                            .build()
                    }

                    else -> error("Unexpected URL: $url")
                }
            }
            .build()

        val cacheDir = tempFolder.newFolder("codex_r9_18_fallback_cache")
        val updater = GithubReleaseUpdater(
            context = TestCacheContext(cacheDir),
            httpClient = client,
            currentVersionName = "1.0.0",
            apiBaseUrl = "https://api.github.com",
            supportedAbisProvider = { listOf("arm64-v8a") }
        )

        val info = updater.checkForUpdate(owner = "o", repo = "r").getOrThrow()
        assertEquals("PureStream-v2.3.0-arm64-v8a.apk", info.apkAssetName)
        val dlRes = updater.downloadUpdate(info)
        assertTrue("Expected fallback to universal APK to succeed: ${dlRes.exceptionOrNull()}", dlRes.isSuccess)
        assertEquals(listOf("arm64-v8a", "universal"), requestedDownloads)

        val ready = updater.state.value as UpdateDownloadState.ReadyToInstall
        assertEquals("PureStream-v2.3.0-universal.apk", ready.info.apkAssetName)
        assertEquals(File(cacheDir, "updates/PureStream-v2.3.0-universal.apk"), ready.apkFile)
        assertTrue(ready.apkFile.isFile)
        assertFalse(File(cacheDir, "updates/PureStream-v2.3.0-arm64-v8a.apk").exists())
    }

    @Test
    fun `validateApkArchive enforces exact AOSP ABI directory names matching NativeLibraryHelper without alias normalization`() {
        // Exact Codex Round 10 Finding #18 repro:
        // Android's NativeLibraryHelper.cpp matches ZIP `lib/<abi>/` directory names byte-for-byte
        // literally against Build.SUPPORTED_ABIS and rejects non-standard aliases or wrong casing!
        val invalidArm64Aliases = listOf(
            "arm64",
            "aarch64",
            "ARM64-V8A",
            "arm64_v8a",
            "arm64-v8a."
        )
        for (nonStandardDir in invalidArm64Aliases) {
            val safeFileSuffix = nonStandardDir.replace(Regex("[^A-Za-z0-9]"), "_")
            val apk = tempFolder.newFile("codex_r10_18_bad_${safeFileSuffix}_${System.nanoTime()}.apk").apply {
                writeBytes(buildMinimalApkZipBytes(includeManifest = true, nativeAbis = listOf(nonStandardDir)))
            }
            val err = GithubReleaseUpdater.validateApkArchive(
                apk,
                supportedAbis = listOf("arm64-v8a")
            )
            assertNotNull(
                "APK with non-AOSP lib/$nonStandardDir/libfoo.so MUST be rejected on arm64-v8a device",
                err
            )
            assertTrue(
                "Error should report packaged dir '$nonStandardDir' and device ABI 'arm64-v8a', got: $err",
                err!!.contains(nonStandardDir) && err.contains("arm64-v8a")
            )
        }

        // Also verify non-AOSP aliases for other architectures are rejected (no alias normalization!)
        val amd64Apk = tempFolder.newFile("codex_r10_18_bad_amd64.apk").apply {
            writeBytes(buildMinimalApkZipBytes(includeManifest = true, nativeAbis = listOf("amd64")))
        }
        assertNotNull(
            "APK with lib/amd64/libfoo.so MUST be rejected on x86_64 device",
            GithubReleaseUpdater.validateApkArchive(amd64Apk, supportedAbis = listOf("x86_64"))
        )

        val arm32Apk = tempFolder.newFile("codex_r10_18_bad_arm32.apk").apply {
            writeBytes(buildMinimalApkZipBytes(includeManifest = true, nativeAbis = listOf("arm32")))
        }
        assertNotNull(
            "APK with lib/arm32/libfoo.so MUST be rejected on armeabi-v7a device",
            GithubReleaseUpdater.validateApkArchive(arm32Apk, supportedAbis = listOf("armeabi-v7a"))
        )

        // Exact canonical AOSP directory name MUST pass
        val exactArm64Apk = tempFolder.newFile("codex_r10_18_exact_arm64_v8a.apk").apply {
            writeBytes(buildMinimalApkZipBytes(includeManifest = true, nativeAbis = listOf("arm64-v8a")))
        }
        assertNull(
            "APK with exact lib/arm64-v8a/libfoo.so MUST pass on arm64-v8a device",
            GithubReleaseUpdater.validateApkArchive(exactArm64Apk, supportedAbis = listOf("arm64-v8a"))
        )
    }

    @Test
    fun `downloadUpdate rejects preferred ABI APK with non-AOSP lib directory and falls back to universal APK while accepting exact lib dir under alias filename`() = runBlocking {
        val validUniversalBytes = buildMinimalApkZipBytes(
            includeManifest = true,
            nativeAbis = listOf("arm64-v8a", "armeabi-v7a")
        )

        // 1. End-to-end fallback repro for both `lib/arm64/` and `lib/aarch64/` inside preferred ABI candidates
        for ((assetFileName, badLibDir) in listOf(
            "PureStream-v1.5.0-arm64-release.apk" to "arm64",
            "PureStream-v1.5.0-aarch64-release.apk" to "aarch64"
        )) {
            val badPreferredBytes = buildMinimalApkZipBytes(
                includeManifest = true,
                nativeAbis = listOf(badLibDir)
            )
            val universalFileName = "PureStream-v1.5.0-universal-release.apk"
            val releaseJson = """
                {
                  "tag_name": "v1.5.0",
                  "name": "PureStream v1.5.0",
                  "draft": false,
                  "prerelease": false,
                  "assets": [
                    {
                      "id": 501,
                      "name": "$assetFileName",
                      "size": ${badPreferredBytes.size},
                      "browser_download_url": "https://cdn.example.com/$assetFileName"
                    },
                    {
                      "id": 502,
                      "name": "$universalFileName",
                      "size": ${validUniversalBytes.size},
                      "browser_download_url": "https://cdn.example.com/$universalFileName"
                    }
                  ]
                }
            """.trimIndent()

            val requestedDownloads = ArrayList<String>()
            val client = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    val url = chain.request().url.toString()
                    when {
                        url.endsWith("/releases/latest") -> Response.Builder()
                            .request(chain.request())
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .body(releaseJson.toResponseBody("application/json".toMediaType()))
                            .build()

                        url.endsWith(assetFileName) -> {
                            requestedDownloads.add(assetFileName)
                            Response.Builder()
                                .request(chain.request())
                                .protocol(Protocol.HTTP_1_1)
                                .code(200)
                                .message("OK")
                                .body(badPreferredBytes.toResponseBody("application/vnd.android.package-archive".toMediaType()))
                                .build()
                        }

                        url.endsWith(universalFileName) -> {
                            requestedDownloads.add(universalFileName)
                            Response.Builder()
                                .request(chain.request())
                                .protocol(Protocol.HTTP_1_1)
                                .code(200)
                                .message("OK")
                                .body(validUniversalBytes.toResponseBody("application/vnd.android.package-archive".toMediaType()))
                                .build()
                        }

                        else -> error("Unexpected URL: $url")
                    }
                }
                .build()

            val cacheDir = tempFolder.newFolder("codex_r10_18_fallback_${badLibDir}_${System.nanoTime()}")
            val updater = GithubReleaseUpdater(
                context = TestCacheContext(cacheDir),
                httpClient = client,
                currentVersionName = "1.0.0",
                apiBaseUrl = "https://api.github.com",
                supportedAbisProvider = { listOf("arm64-v8a") }
            )

            // Filename ranking MUST still select the preferred ABI alias filename first
            val info = updater.checkForUpdate(owner = "o", repo = "r").getOrThrow()
            assertEquals(assetFileName, info.apkAssetName)
            assertEquals(listOf(universalFileName), info.fallbackApkCandidates.map { it.apkAssetName })

            // downloadUpdate MUST reject lib/<badLibDir>/ and fall back cleanly to universal APK
            val dlRes = updater.downloadUpdate(info)
            assertTrue(
                "Expected fallback to universal APK when preferred candidate uses lib/$badLibDir/: ${dlRes.exceptionOrNull()}",
                dlRes.isSuccess
            )
            assertEquals(listOf(assetFileName, universalFileName), requestedDownloads)

            val ready = updater.state.value as UpdateDownloadState.ReadyToInstall
            assertEquals(universalFileName, ready.info.apkAssetName)
            assertEquals(File(cacheDir, "updates/$universalFileName"), ready.apkFile)
            assertTrue(ready.apkFile.isFile)
            assertFalse(File(cacheDir, "updates/$assetFileName").exists())
        }

        // 2. Positive control: asset named `PureStream-v1.5.0-aarch64-release.apk` whose internal
        // ZIP uses exact `lib/arm64-v8a/libfoo.so` -> ranked FIRST AND ACCEPTED without fallback!
        run {
            val validAarch64NamedApkBytes = buildMinimalApkZipBytes(
                includeManifest = true,
                nativeAbis = listOf("arm64-v8a")
            )
            val aarch64FileName = "PureStream-v1.5.0-aarch64-release.apk"
            val universalFileName = "PureStream-v1.5.0-universal-release.apk"
            val releaseJson = """
                {
                  "tag_name": "v1.5.0",
                  "name": "PureStream v1.5.0",
                  "draft": false,
                  "prerelease": false,
                  "assets": [
                    {
                      "id": 601,
                      "name": "$universalFileName",
                      "size": ${validUniversalBytes.size},
                      "browser_download_url": "https://cdn.example.com/$universalFileName"
                    },
                    {
                      "id": 602,
                      "name": "$aarch64FileName",
                      "size": ${validAarch64NamedApkBytes.size},
                      "browser_download_url": "https://cdn.example.com/$aarch64FileName"
                    }
                  ]
                }
            """.trimIndent()

            val requestedDownloads = ArrayList<String>()
            val client = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    val url = chain.request().url.toString()
                    when {
                        url.endsWith("/releases/latest") -> Response.Builder()
                            .request(chain.request())
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .body(releaseJson.toResponseBody("application/json".toMediaType()))
                            .build()

                        url.endsWith(aarch64FileName) -> {
                            requestedDownloads.add(aarch64FileName)
                            Response.Builder()
                                .request(chain.request())
                                .protocol(Protocol.HTTP_1_1)
                                .code(200)
                                .message("OK")
                                .body(validAarch64NamedApkBytes.toResponseBody("application/vnd.android.package-archive".toMediaType()))
                                .build()
                        }

                        else -> error("Should not have requested fallback URL: $url")
                    }
                }
                .build()

            val cacheDir = tempFolder.newFolder("codex_r10_18_positive_control_${System.nanoTime()}")
            val updater = GithubReleaseUpdater(
                context = TestCacheContext(cacheDir),
                httpClient = client,
                currentVersionName = "1.0.0",
                apiBaseUrl = "https://api.github.com",
                supportedAbisProvider = { listOf("arm64-v8a") }
            )

            val info = updater.checkForUpdate(owner = "o", repo = "r").getOrThrow()
            assertEquals(aarch64FileName, info.apkAssetName)
            val dlRes = updater.downloadUpdate(info)
            assertTrue("Expected aarch64-named APK with exact lib/arm64-v8a/ to succeed: ${dlRes.exceptionOrNull()}", dlRes.isSuccess)
            assertEquals(listOf(aarch64FileName), requestedDownloads)

            val ready = updater.state.value as UpdateDownloadState.ReadyToInstall
            assertEquals(aarch64FileName, ready.info.apkAssetName)
            assertEquals(File(cacheDir, "updates/$aarch64FileName"), ready.apkFile)
            assertTrue(ready.apkFile.isFile)
        }
    }

    private fun buildApkZipWithNativeEntries(
        nativeEntryPaths: List<String>,
        manifestBytes: ByteArray? = null
    ): ByteArray {
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            zos.putNextEntry(ZipEntry("AndroidManifest.xml"))
            zos.write(manifestBytes ?: buildBinaryAndroidManifest())
            zos.closeEntry()
            for (path in nativeEntryPaths) {
                zos.putNextEntry(ZipEntry(path))
                zos.write(byteArrayOf(0x7F, 0x45, 0x4C, 0x46))
                zos.closeEntry()
            }
        }
        return baos.toByteArray()
    }

    @Test
    fun `isValidAospNativeLibraryFileName and validateApkArchive strictly enforce AOSP ApkParsing and NativeLibraryHelper filename filter`() {
        // 1. Direct isValidAospSafeSegment & isValidAospNativeLibraryFileName unit boundary checks
        assertTrue(GithubReleaseUpdater.isValidAospSafeSegment("arm64-v8a"))
        assertTrue(GithubReleaseUpdater.isValidAospSafeSegment("x86_64"))
        assertTrue(GithubReleaseUpdater.isValidAospSafeSegment("a+b,c-d.e=f_0"))
        assertFalse(GithubReleaseUpdater.isValidAospSafeSegment(""))
        assertFalse(GithubReleaseUpdater.isValidAospSafeSegment("."))
        assertFalse(GithubReleaseUpdater.isValidAospSafeSegment(".."))
        assertFalse(GithubReleaseUpdater.isValidAospSafeSegment(" arm64-v8a "))
        assertFalse(GithubReleaseUpdater.isValidAospSafeSegment("lib bad.so"))
        assertFalse(GithubReleaseUpdater.isValidAospSafeSegment("a/b"))
        assertFalse(GithubReleaseUpdater.isValidAospSafeSegment("libfoo$.so"))

        assertTrue(GithubReleaseUpdater.isValidAospNativeLibraryFileName("libfoo.so"))
        assertTrue(GithubReleaseUpdater.isValidAospNativeLibraryFileName("liba.so"))
        assertTrue(GithubReleaseUpdater.isValidAospNativeLibraryFileName("lib.so"))
        assertTrue(GithubReleaseUpdater.isValidAospNativeLibraryFileName("libtest,dep.so"))
        assertTrue(GithubReleaseUpdater.isValidAospNativeLibraryFileName("libtest=dep.so"))
        assertTrue(GithubReleaseUpdater.isValidAospNativeLibraryFileName("libfoo-1.2+bar_3,v=4.so"))
        assertTrue(GithubReleaseUpdater.isValidAospNativeLibraryFileName("libNative_V2.so"))

        assertFalse(GithubReleaseUpdater.isValidAospNativeLibraryFileName("libtest.SO"))
        assertFalse(GithubReleaseUpdater.isValidAospNativeLibraryFileName("test.so"))
        assertFalse(GithubReleaseUpdater.isValidAospNativeLibraryFileName("LIBtest.so"))
        assertFalse(GithubReleaseUpdater.isValidAospNativeLibraryFileName("libso"))
        assertFalse(GithubReleaseUpdater.isValidAospNativeLibraryFileName(".so"))
        assertFalse(GithubReleaseUpdater.isValidAospNativeLibraryFileName("lib"))
        assertFalse(GithubReleaseUpdater.isValidAospNativeLibraryFileName("lib bad.so"))
        assertFalse(GithubReleaseUpdater.isValidAospNativeLibraryFileName("libfoo$.so"))
        assertFalse(GithubReleaseUpdater.isValidAospNativeLibraryFileName("libfoo/bar.so"))

        // 2. Exact Codex Round 11 + Round 12 decoy repros:
        // APK contains valid lib/x86_64/libreal.so PLUS decoy arm64-v8a entry ignored by AOSP ApkParsing/NativeLibraryHelper
        val decoyEntries = listOf(
            "lib/arm64-v8a/libtest.SO",
            "lib/arm64-v8a/test.so",
            "lib/arm64-v8a/LIBtest.so",
            "lib/arm64-v8a/lib bad.so",
            "lib/arm64-v8a/sub/libfoo.so",
            "lib/ arm64-v8a /libfoo.so",
            "lib/./libfoo.so",
            "lib/../libfoo.so"
        )
        for (decoyPath in decoyEntries) {
            val safeSuffix = decoyPath.replace(Regex("[^A-Za-z0-9]"), "_")
            val apk = tempFolder.newFile("codex_r11_18_decoy_${safeSuffix}_${System.nanoTime()}.apk").apply {
                writeBytes(
                    buildApkZipWithNativeEntries(
                        listOf("lib/x86_64/libreal.so", decoyPath)
                    )
                )
            }
            val err = GithubReleaseUpdater.validateApkArchive(
                apk,
                supportedAbis = listOf("arm64-v8a")
            )
            assertNotNull(
                "Decoy entry '$decoyPath' MUST NOT satisfy arm64-v8a when only x86_64 has a real native lib",
                err
            )
            assertTrue(
                "Error should report x86_64 mismatch on arm64-v8a, got: $err",
                err!!.contains("x86_64") && err.contains("arm64-v8a")
            )
        }

        // 3. Positive control: valid AOSP native library filename with allowed punctuation (including ',', '=', and lib.so)
        for (validArm64Path in listOf(
            "lib/arm64-v8a/libfoo-1.2+bar_3.so",
            "lib/arm64-v8a/libtest,dep.so",
            "lib/arm64-v8a/libtest=dep.so",
            "lib/arm64-v8a/lib.so"
        )) {
            val safeSuffix = validArm64Path.replace(Regex("[^A-Za-z0-9]"), "_")
            val validControlApk = tempFolder.newFile("codex_r12_18_valid_${safeSuffix}_${System.nanoTime()}.apk").apply {
                writeBytes(
                    buildApkZipWithNativeEntries(
                        listOf("lib/x86_64/libreal.so", validArm64Path)
                    )
                )
            }
            assertNull(
                "Valid AOSP entry '$validArm64Path' MUST be accepted on arm64-v8a",
                GithubReleaseUpdater.validateApkArchive(validControlApk, supportedAbis = listOf("arm64-v8a"))
            )
        }

        // 4. Exact Codex Round 12 Finding #18 repros:
        // Real x86_64 APKs containing ONLY lib/x86_64/libtest,dep.so, lib/x86_64/libtest=dep.so,
        // or lib/x86_64/lib.so MUST be recognized as x86_64 native libraries and REJECTED on arm64-v8a!
        for (x86OnlyPath in listOf(
            "lib/x86_64/libtest,dep.so",
            "lib/x86_64/libtest=dep.so",
            "lib/x86_64/lib.so"
        )) {
            val safeSuffix = x86OnlyPath.replace(Regex("[^A-Za-z0-9]"), "_")
            val x86Apk = tempFolder.newFile("codex_r12_18_x86_${safeSuffix}_${System.nanoTime()}.apk").apply {
                writeBytes(buildApkZipWithNativeEntries(listOf(x86OnlyPath)))
            }
            val errOnArm64 = GithubReleaseUpdater.validateApkArchive(
                x86Apk,
                supportedAbis = listOf("arm64-v8a")
            )
            assertNotNull(
                "Real x86_64 APK with '$x86OnlyPath' MUST be rejected on arm64-v8a",
                errOnArm64
            )
            assertTrue(
                "Error should report x86_64 vs arm64-v8a incompatibility, got: $errOnArm64",
                errOnArm64!!.contains("x86_64") && errOnArm64.contains("arm64-v8a")
            )
            assertNull(
                "Real x86_64 APK with '$x86OnlyPath' MUST pass on x86_64 device",
                GithubReleaseUpdater.validateApkArchive(x86Apk, supportedAbis = listOf("x86_64"))
            )
        }
    }

    @Test
    fun `downloadUpdate rejects preferred APK containing x86_64 comma equals or lib dot so native libs on arm64-v8a and falls back to universal APK`() = runBlocking {
        val validUniversalBytes = buildMinimalApkZipBytes(
            includeManifest = true,
            nativeAbis = listOf("arm64-v8a", "x86_64")
        )

        for ((label, x86LibPath) in listOf(
            "comma" to "lib/x86_64/libtest,dep.so",
            "equals" to "lib/x86_64/libtest=dep.so",
            "lib_dot_so" to "lib/x86_64/lib.so"
        )) {
            val mislabeledX86ApkBytes = buildApkZipWithNativeEntries(listOf(x86LibPath))
            val arm64AssetName = "PureStream-v2.5.0-arm64-v8a-release.apk"
            val universalAssetName = "PureStream-v2.5.0-universal-release.apk"
            val releaseJson = """
                {
                  "tag_name": "v2.5.0",
                  "name": "PureStream v2.5.0",
                  "draft": false,
                  "prerelease": false,
                  "assets": [
                    {
                      "id": 801,
                      "name": "$arm64AssetName",
                      "size": ${mislabeledX86ApkBytes.size},
                      "browser_download_url": "https://cdn.example.com/$arm64AssetName"
                    },
                    {
                      "id": 802,
                      "name": "$universalAssetName",
                      "size": ${validUniversalBytes.size},
                      "browser_download_url": "https://cdn.example.com/$universalAssetName"
                    }
                  ]
                }
            """.trimIndent()

            val requestedDownloads = ArrayList<String>()
            val client = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    val url = chain.request().url.toString()
                    when {
                        url.endsWith("/releases/latest") -> Response.Builder()
                            .request(chain.request())
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .body(releaseJson.toResponseBody("application/json".toMediaType()))
                            .build()

                        url.endsWith(arm64AssetName) -> {
                            requestedDownloads.add(arm64AssetName)
                            Response.Builder()
                                .request(chain.request())
                                .protocol(Protocol.HTTP_1_1)
                                .code(200)
                                .message("OK")
                                .body(mislabeledX86ApkBytes.toResponseBody("application/vnd.android.package-archive".toMediaType()))
                                .build()
                        }

                        url.endsWith(universalAssetName) -> {
                            requestedDownloads.add(universalAssetName)
                            Response.Builder()
                                .request(chain.request())
                                .protocol(Protocol.HTTP_1_1)
                                .code(200)
                                .message("OK")
                                .body(validUniversalBytes.toResponseBody("application/vnd.android.package-archive".toMediaType()))
                                .build()
                        }

                        else -> error("Unexpected URL: $url")
                    }
                }
                .build()

            val cacheDir = tempFolder.newFolder("codex_r12_18_fallback_${label}_${System.nanoTime()}")
            val updater = GithubReleaseUpdater(
                context = TestCacheContext(cacheDir),
                httpClient = client,
                currentVersionName = "1.0.0",
                apiBaseUrl = "https://api.github.com",
                supportedAbisProvider = { listOf("arm64-v8a") }
            )

            val info = updater.checkForUpdate(owner = "o", repo = "r").getOrThrow()
            assertEquals(arm64AssetName, info.apkAssetName)
            assertEquals(listOf(universalAssetName), info.fallbackApkCandidates.map { it.apkAssetName })

            val dlRes = updater.downloadUpdate(info)
            assertTrue(
                "Expected fallback to universal APK when preferred APK only packs '$x86LibPath': ${dlRes.exceptionOrNull()}",
                dlRes.isSuccess
            )
            assertEquals(listOf(arm64AssetName, universalAssetName), requestedDownloads)

            val ready = updater.state.value as UpdateDownloadState.ReadyToInstall
            assertEquals(universalAssetName, ready.info.apkAssetName)
            assertEquals(File(cacheDir, "updates/$universalAssetName"), ready.apkFile)
            assertTrue(ready.apkFile.isFile)
            assertFalse(File(cacheDir, "updates/$arm64AssetName").exists())
        }
    }

    @Test
    fun `downloadUpdate rejects preferred arm64 APK with uppercase SO or missing lib prefix decoy and falls back to universal APK`() = runBlocking {
        val validUniversalBytes = buildMinimalApkZipBytes(
            includeManifest = true,
            nativeAbis = listOf("arm64-v8a", "x86_64")
        )

        for ((label, decoyPath) in listOf(
            "uppercase_SO" to "lib/arm64-v8a/libtest.SO",
            "missing_lib_prefix" to "lib/arm64-v8a/test.so"
        )) {
            val decoyArm64Bytes = buildApkZipWithNativeEntries(
                listOf("lib/x86_64/libreal.so", decoyPath)
            )
            val arm64AssetName = "PureStream-v2.4.0-arm64-v8a-release.apk"
            val universalAssetName = "PureStream-v2.4.0-universal-release.apk"
            val releaseJson = """
                {
                  "tag_name": "v2.4.0",
                  "name": "PureStream v2.4.0",
                  "draft": false,
                  "prerelease": false,
                  "assets": [
                    {
                      "id": 701,
                      "name": "$arm64AssetName",
                      "size": ${decoyArm64Bytes.size},
                      "browser_download_url": "https://cdn.example.com/$arm64AssetName"
                    },
                    {
                      "id": 702,
                      "name": "$universalAssetName",
                      "size": ${validUniversalBytes.size},
                      "browser_download_url": "https://cdn.example.com/$universalAssetName"
                    }
                  ]
                }
            """.trimIndent()

            val requestedDownloads = ArrayList<String>()
            val client = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    val url = chain.request().url.toString()
                    when {
                        url.endsWith("/releases/latest") -> Response.Builder()
                            .request(chain.request())
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .body(releaseJson.toResponseBody("application/json".toMediaType()))
                            .build()

                        url.endsWith(arm64AssetName) -> {
                            requestedDownloads.add(arm64AssetName)
                            Response.Builder()
                                .request(chain.request())
                                .protocol(Protocol.HTTP_1_1)
                                .code(200)
                                .message("OK")
                                .body(decoyArm64Bytes.toResponseBody("application/vnd.android.package-archive".toMediaType()))
                                .build()
                        }

                        url.endsWith(universalAssetName) -> {
                            requestedDownloads.add(universalAssetName)
                            Response.Builder()
                                .request(chain.request())
                                .protocol(Protocol.HTTP_1_1)
                                .code(200)
                                .message("OK")
                                .body(validUniversalBytes.toResponseBody("application/vnd.android.package-archive".toMediaType()))
                                .build()
                        }

                        else -> error("Unexpected URL: $url")
                    }
                }
                .build()

            val cacheDir = tempFolder.newFolder("codex_r11_18_fallback_${label}_${System.nanoTime()}")
            val updater = GithubReleaseUpdater(
                context = TestCacheContext(cacheDir),
                httpClient = client,
                currentVersionName = "1.0.0",
                apiBaseUrl = "https://api.github.com",
                supportedAbisProvider = { listOf("arm64-v8a") }
            )

            val info = updater.checkForUpdate(owner = "o", repo = "r").getOrThrow()
            assertEquals(arm64AssetName, info.apkAssetName)
            assertEquals(listOf(universalAssetName), info.fallbackApkCandidates.map { it.apkAssetName })

            val dlRes = updater.downloadUpdate(info)
            assertTrue(
                "Expected fallback to universal APK for decoy '$decoyPath': ${dlRes.exceptionOrNull()}",
                dlRes.isSuccess
            )
            assertEquals(listOf(arm64AssetName, universalAssetName), requestedDownloads)

            val ready = updater.state.value as UpdateDownloadState.ReadyToInstall
            assertEquals(universalAssetName, ready.info.apkAssetName)
            assertEquals(File(cacheDir, "updates/$universalAssetName"), ready.apkFile)
            assertTrue(ready.apkFile.isFile)
            assertFalse(File(cacheDir, "updates/$arm64AssetName").exists())
        }
    }

    @Test
    fun `validateApkArchive and downloadUpdate reject non-canonical ABI directories instead of treating APK as pure-DEX and fall back to universal APK`() = runBlocking {
        // Exact Codex Round 13 Finding #18 P2-6 Repro:
        // APK contains valid standalone AndroidManifest.xml + a valid AOSP native library filename
        // under a non-canonical ABI directory (`lib/x86_64?/libnormal.so`, `lib/bad dir/libnormal.so`,
        // `lib/../libnormal.so`, `lib/./libnormal.so`). `validateApkArchive` MUST record the raw
        // non-empty ABI directory name into `packagedAbis` instead of filtering it out (which would
        // leave `packagedAbis` empty and falsely accept the APK as pure-DEX universal!), REJECT it
        // on `arm64-v8a`, and allow `downloadUpdate()` to fall back cleanly to the valid universal APK.
        val nonCanonicalCases = listOf(
            "question_mark" to ("x86_64?" to "lib/x86_64?/libnormal.so"),
            "space_in_abi" to ("bad dir" to "lib/bad dir/libnormal.so"),
            "dotdot_abi" to (".." to "lib/../libnormal.so"),
            "dot_abi" to ("." to "lib/./libnormal.so")
        )

        val validUniversalBytes = buildMinimalApkZipBytes(
            includeManifest = true,
            nativeAbis = listOf("arm64-v8a", "x86_64")
        )

        for ((label, abiAndPath) in nonCanonicalCases) {
            val (rawAbiDir, entryPath) = abiAndPath
            val badApkBytes = buildApkZipWithNativeEntries(listOf(entryPath))

            // 1. Direct validateApkArchive check MUST reject on arm64-v8a (NOT treat as pure-DEX!)
            val badApkFile = tempFolder.newFile("codex_r13_18_p2_6_${label}_${System.nanoTime()}.apk").apply {
                writeBytes(badApkBytes)
            }
            val err = GithubReleaseUpdater.validateApkArchive(
                badApkFile,
                supportedAbis = listOf("arm64-v8a")
            )
            assertNotNull(
                "APK containing '$entryPath' MUST be rejected on arm64-v8a instead of being silently treated as pure-DEX",
                err
            )
            assertTrue(
                "Error for '$entryPath' should report raw ABI '$rawAbiDir' vs 'arm64-v8a', got: $err",
                err!!.contains(rawAbiDir) && err.contains("arm64-v8a")
            )

            // 2. End-to-end downloadUpdate() rejects preferred candidate and falls back cleanly to universal APK
            val arm64AssetName = "PureStream-v2.6.0-arm64-v8a-release.apk"
            val universalAssetName = "PureStream-v2.6.0-universal-release.apk"
            val releaseJson = """
                {
                  "tag_name": "v2.6.0",
                  "name": "PureStream v2.6.0",
                  "draft": false,
                  "prerelease": false,
                  "assets": [
                    {
                      "id": 901,
                      "name": "$arm64AssetName",
                      "size": ${badApkBytes.size},
                      "browser_download_url": "https://cdn.example.com/$arm64AssetName"
                    },
                    {
                      "id": 902,
                      "name": "$universalAssetName",
                      "size": ${validUniversalBytes.size},
                      "browser_download_url": "https://cdn.example.com/$universalAssetName"
                    }
                  ]
                }
            """.trimIndent()

            val requestedDownloads = ArrayList<String>()
            val client = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    val url = chain.request().url.toString()
                    when {
                        url.endsWith("/releases/latest") -> Response.Builder()
                            .request(chain.request())
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .body(releaseJson.toResponseBody("application/json".toMediaType()))
                            .build()

                        url.endsWith(arm64AssetName) -> {
                            requestedDownloads.add(arm64AssetName)
                            Response.Builder()
                                .request(chain.request())
                                .protocol(Protocol.HTTP_1_1)
                                .code(200)
                                .message("OK")
                                .body(badApkBytes.toResponseBody("application/vnd.android.package-archive".toMediaType()))
                                .build()
                        }

                        url.endsWith(universalAssetName) -> {
                            requestedDownloads.add(universalAssetName)
                            Response.Builder()
                                .request(chain.request())
                                .protocol(Protocol.HTTP_1_1)
                                .code(200)
                                .message("OK")
                                .body(validUniversalBytes.toResponseBody("application/vnd.android.package-archive".toMediaType()))
                                .build()
                        }

                        else -> error("Unexpected URL: $url")
                    }
                }
                .build()

            val cacheDir = tempFolder.newFolder("codex_r13_18_p2_6_fallback_${label}_${System.nanoTime()}")
            val updater = GithubReleaseUpdater(
                context = TestCacheContext(cacheDir),
                httpClient = client,
                currentVersionName = "1.0.0",
                apiBaseUrl = "https://api.github.com",
                supportedAbisProvider = { listOf("arm64-v8a") }
            )

            val info = updater.checkForUpdate(owner = "o", repo = "r").getOrThrow()
            assertEquals(arm64AssetName, info.apkAssetName)
            assertEquals(listOf(universalAssetName), info.fallbackApkCandidates.map { it.apkAssetName })

            val dlRes = updater.downloadUpdate(info)
            assertTrue(
                "Expected fallback to universal APK when preferred APK packs '$entryPath': ${dlRes.exceptionOrNull()}",
                dlRes.isSuccess
            )
            assertEquals(listOf(arm64AssetName, universalAssetName), requestedDownloads)

            val ready = updater.state.value as UpdateDownloadState.ReadyToInstall
            assertEquals(universalAssetName, ready.info.apkAssetName)
            assertEquals(File(cacheDir, "updates/$universalAssetName"), ready.apkFile)
            assertTrue(ready.apkFile.isFile)
            assertFalse(File(cacheDir, "updates/$arm64AssetName").exists())
        }
    }

    @Test
    fun `extractAospNativeLibraryAbi validateApkArchive and downloadUpdate honor android debuggable true per AOSP ApkParsing`() = runBlocking {
        // Exact Codex Round 14 Finding #18 P2-9 Repro:
        // In AOSP libs/androidfw/ApkParsing.cpp (ValidLibraryPathLastSlash):
        // - Full path length >= 14, starts with "lib/", single "/" after "lib/", safe basename.
        // - When android:debuggable="true", skip `lib` prefix & `.so` suffix check so debug tools
        //   like `lib/x86_64/wrap.sh` and `lib/x86_64/gdbserver` count as native ABI payloads!
        // - When android:debuggable is false/omitted/custom-namespace, require `lib*.so`.

        // 1. Direct extractAospNativeLibraryAbi boundary checks
        assertEquals("x86_64", GithubReleaseUpdater.extractAospNativeLibraryAbi("lib/x86_64/wrap.sh", isDebuggable = true))
        assertEquals("x86_64", GithubReleaseUpdater.extractAospNativeLibraryAbi("lib/x86_64/gdbserver", isDebuggable = true))
        assertEquals("arm64-v8a", GithubReleaseUpdater.extractAospNativeLibraryAbi("lib/arm64-v8a/wrap.sh", isDebuggable = true))
        assertEquals("x86", GithubReleaseUpdater.extractAospNativeLibraryAbi("lib/x86/wrap.sh", isDebuggable = true))
        assertNull("Length 12 < AOSP minLength 14 must return null even when debuggable", GithubReleaseUpdater.extractAospNativeLibraryAbi("lib/x86/a.sh", isDebuggable = true))
        assertNull("Unsafe filename char (space) must return null even when debuggable", GithubReleaseUpdater.extractAospNativeLibraryAbi("lib/x86_64/bad file.sh", isDebuggable = true))
        assertNull("Subdirectory under ABI must return null even when debuggable", GithubReleaseUpdater.extractAospNativeLibraryAbi("lib/x86_64/sub/wrap.sh", isDebuggable = true))
        assertNull("UTF-8 byte length 12 < AOSP minLength 14 must return null even when debuggable", GithubReleaseUpdater.extractAospNativeLibraryAbi("lib//wrap.sh", isDebuggable = true))
        assertEquals("Empty ABI with UTF-8 byte length 14 >= 14 must return empty ABI when debuggable", "", GithubReleaseUpdater.extractAospNativeLibraryAbi("lib//wrap12.sh", isDebuggable = true))
        assertNull("Non-debuggable MUST ignore lib//wrap12.sh", GithubReleaseUpdater.extractAospNativeLibraryAbi("lib//wrap12.sh", isDebuggable = false))
        assertNull("Non-debuggable MUST ignore wrap.sh", GithubReleaseUpdater.extractAospNativeLibraryAbi("lib/x86_64/wrap.sh", isDebuggable = false))
        assertNull("Non-debuggable MUST ignore gdbserver", GithubReleaseUpdater.extractAospNativeLibraryAbi("lib/x86_64/gdbserver", isDebuggable = false))
        assertEquals("x86_64", GithubReleaseUpdater.extractAospNativeLibraryAbi("lib/x86_64/libnormal.so", isDebuggable = false))

        // 2. Collect synthetic UTF-16LE, UTF-8, stripped-resId-only, AND real host SDK aapt2 manifests!
        data class ManifestVariant(
            val label: String,
            val debuggableTrue: ByteArray,
            val debuggableFalse: ByteArray,
            val debuggableOmitted: ByteArray,
            val customNsDebuggableTrue: ByteArray
        )

        val variants = mutableListOf<ManifestVariant>()
        for (utf8 in listOf(false, true)) {
            val enc = if (utf8) "synthetic_utf8" else "synthetic_utf16le"
            variants += ManifestVariant(
                label = enc,
                debuggableTrue = buildBinaryAndroidManifest(debuggable = true, utf8StringPool = utf8),
                debuggableFalse = buildBinaryAndroidManifest(debuggable = false, utf8StringPool = utf8),
                debuggableOmitted = buildBinaryAndroidManifest(debuggable = null, utf8StringPool = utf8),
                customNsDebuggableTrue = buildBinaryAndroidManifest(
                    utf8StringPool = utf8,
                    extraAppAttrs = listOf(
                        AxmlAttrSpec(
                            namespace = "http://example.com/custom",
                            name = "debuggable",
                            boolValue = true
                        )
                    )
                )
            )
            variants += ManifestVariant(
                label = "${enc}_stripped_resid",
                debuggableTrue = buildBinaryAndroidManifest(
                    debuggable = true,
                    utf8StringPool = utf8,
                    stripAttrNamesWithResId = true
                ),
                debuggableFalse = buildBinaryAndroidManifest(
                    debuggable = false,
                    utf8StringPool = utf8,
                    stripAttrNamesWithResId = true
                ),
                debuggableOmitted = buildBinaryAndroidManifest(debuggable = null, utf8StringPool = utf8),
                customNsDebuggableTrue = buildBinaryAndroidManifest(
                    utf8StringPool = utf8,
                    extraAppAttrs = listOf(
                        AxmlAttrSpec(
                            namespace = null,
                            name = "debuggable",
                            boolValue = true
                        )
                    )
                )
            )
        }

        // Compile REAL binary manifests with host SDK aapt2 when present!
        val aapt2Tools = findHostAapt2AndAndroidJar()
        if (aapt2Tools != null) {
            val (aapt2, androidJar) = aapt2Tools
            val aaptDir = tempFolder.newFolder("codex_r14_18_p2_9_aapt2_${System.nanoTime()}")
            fun compileManifestBytes(name: String, xml: String): ByteArray {
                val outApk = File(aaptDir, "$name.apk")
                compileRealApkWithAapt2(aapt2, androidJar, xml, outApk)
                return ZipFile(outApk).use { zip ->
                    val entry = zip.getEntry("AndroidManifest.xml")
                        ?: error("Missing AndroidManifest.xml in aapt2 output $outApk")
                    zip.getInputStream(entry).use { it.readBytes() }
                }
            }

            variants += ManifestVariant(
                label = "real_aapt2",
                debuggableTrue = compileManifestBytes(
                    "debuggable_true",
                    """
                    <?xml version="1.0" encoding="utf-8"?>
                    <manifest xmlns:android="http://schemas.android.com/apk/res/android"
                        package="io.github.kasuganobot.stream"
                        android:versionCode="10"
                        android:versionName="2.7.0">
                        <application android:label="PureStream" android:debuggable="true" />
                    </manifest>
                    """.trimIndent()
                ),
                debuggableFalse = compileManifestBytes(
                    "debuggable_false",
                    """
                    <?xml version="1.0" encoding="utf-8"?>
                    <manifest xmlns:android="http://schemas.android.com/apk/res/android"
                        package="io.github.kasuganobot.stream"
                        android:versionCode="10"
                        android:versionName="2.7.0">
                        <application android:label="PureStream" android:debuggable="false" />
                    </manifest>
                    """.trimIndent()
                ),
                debuggableOmitted = compileManifestBytes(
                    "debuggable_omitted",
                    """
                    <?xml version="1.0" encoding="utf-8"?>
                    <manifest xmlns:android="http://schemas.android.com/apk/res/android"
                        package="io.github.kasuganobot.stream"
                        android:versionCode="10"
                        android:versionName="2.7.0">
                        <application android:label="PureStream" />
                    </manifest>
                    """.trimIndent()
                ),
                customNsDebuggableTrue = compileManifestBytes(
                    "custom_ns_debuggable_true",
                    """
                    <?xml version="1.0" encoding="utf-8"?>
                    <manifest xmlns:android="http://schemas.android.com/apk/res/android"
                        xmlns:custom="http://example.com/custom"
                        package="io.github.kasuganobot.stream"
                        android:versionCode="10"
                        android:versionName="2.7.0">
                        <application android:label="PureStream" custom:debuggable="true" />
                    </manifest>
                    """.trimIndent()
                )
            )
        }

        val validUniversalBytes = buildMinimalApkZipBytes(
            includeManifest = true,
            nativeAbis = listOf("arm64-v8a", "x86_64")
        )

        for (variant in variants) {
            // Inspect manifest debuggable flag directly
            val inspTrue = GithubReleaseUpdater.inspectBinaryAndroidManifest(variant.debuggableTrue)
            assertNull("Expected valid debuggable=true manifest (${variant.label})", inspTrue.error)
            assertTrue("Expected isDebuggable=true (${variant.label})", inspTrue.isDebuggable)

            val inspFalse = GithubReleaseUpdater.inspectBinaryAndroidManifest(variant.debuggableFalse)
            assertNull("Expected valid debuggable=false manifest (${variant.label})", inspFalse.error)
            assertFalse("Expected isDebuggable=false (${variant.label})", inspFalse.isDebuggable)

            val inspOmitted = GithubReleaseUpdater.inspectBinaryAndroidManifest(variant.debuggableOmitted)
            assertNull("Expected valid omitted debuggable manifest (${variant.label})", inspOmitted.error)
            assertFalse("Expected omitted debuggable -> isDebuggable=false (${variant.label})", inspOmitted.isDebuggable)

            val inspCustom = GithubReleaseUpdater.inspectBinaryAndroidManifest(variant.customNsDebuggableTrue)
            assertNull("Expected valid custom:debuggable manifest (${variant.label})", inspCustom.error)
            assertFalse("Custom/non-Android debuggable MUST NOT enable isDebuggable (${variant.label})", inspCustom.isDebuggable)

            // (A) Debuggable APK with ONLY lib/x86_64/wrap.sh or lib/x86_64/gdbserver -> REJECTED on arm64-v8a, ACCEPTED on x86_64!
            for (debugToolPath in listOf("lib/x86_64/wrap.sh", "lib/x86_64/gdbserver")) {
                val safeTag = debugToolPath.replace(Regex("[^A-Za-z0-9]"), "_")
                val debugX86Apk = tempFolder.newFile("r14_p2_9_${variant.label}_${safeTag}_${System.nanoTime()}.apk").apply {
                    writeBytes(buildApkZipWithNativeEntries(listOf(debugToolPath), manifestBytes = variant.debuggableTrue))
                }
                val errOnArm64 = GithubReleaseUpdater.validateApkArchive(debugX86Apk, supportedAbis = listOf("arm64-v8a"))
                assertNotNull(
                    "Debuggable APK (${variant.label}) with ONLY '$debugToolPath' MUST be rejected on arm64-v8a",
                    errOnArm64
                )
                assertTrue(
                    "Error should cite x86_64 vs arm64-v8a (${variant.label}), got: $errOnArm64",
                    errOnArm64!!.contains("x86_64") && errOnArm64.contains("arm64-v8a")
                )
                assertNull(
                    "Debuggable APK (${variant.label}) with '$debugToolPath' MUST be accepted on x86_64",
                    GithubReleaseUpdater.validateApkArchive(debugX86Apk, supportedAbis = listOf("x86_64"))
                )
            }

            // (B) Debuggable APK with lib/arm64-v8a/wrap.sh -> ACCEPTED on arm64-v8a!
            val debugArm64Apk = tempFolder.newFile("r14_p2_9_${variant.label}_arm64_wrap_${System.nanoTime()}.apk").apply {
                writeBytes(buildApkZipWithNativeEntries(listOf("lib/arm64-v8a/wrap.sh"), manifestBytes = variant.debuggableTrue))
            }
            assertNull(
                "Debuggable APK (${variant.label}) with lib/arm64-v8a/wrap.sh MUST be accepted on arm64-v8a",
                GithubReleaseUpdater.validateApkArchive(debugArm64Apk, supportedAbis = listOf("arm64-v8a"))
            )

            // (C) Non-debuggable (debuggable=false, omitted, AND custom-namespace debuggable=true) with
            //     lib/x86_64/libnormal.so + lib/arm64-v8a/wrap.sh -> wrap.sh NOT counted -> REJECTED on arm64-v8a!
            for ((nonDbgLabel, nonDbgManifest) in listOf(
                "false" to variant.debuggableFalse,
                "omitted" to variant.debuggableOmitted,
                "custom_ns" to variant.customNsDebuggableTrue
            )) {
                val mixedApk = tempFolder.newFile("r14_p2_9_${variant.label}_${nonDbgLabel}_${System.nanoTime()}.apk").apply {
                    writeBytes(
                        buildApkZipWithNativeEntries(
                            listOf("lib/x86_64/libnormal.so", "lib/arm64-v8a/wrap.sh"),
                            manifestBytes = nonDbgManifest
                        )
                    )
                }
                val errMixed = GithubReleaseUpdater.validateApkArchive(mixedApk, supportedAbis = listOf("arm64-v8a"))
                assertNotNull(
                    "Non-debuggable ($nonDbgLabel, ${variant.label}) APK with x86_64/libnormal.so + arm64-v8a/wrap.sh MUST reject on arm64-v8a",
                    errMixed
                )
                assertTrue(
                    "Error should cite x86_64 vs arm64-v8a ($nonDbgLabel, ${variant.label}), got: $errMixed",
                    errMixed!!.contains("x86_64") && errMixed.contains("arm64-v8a")
                )
            }
        }

        // 3. End-to-end downloadUpdate() fallback test using real aapt2 manifest when available (else UTF-8 synthetic):
        // Preferred arm64-named APK is android:debuggable="true" containing ONLY lib/x86_64/wrap.sh ->
        // downloadUpdate() REJECTS it on arm64-v8a and falls back cleanly to universal APK (ReadyToInstall)!
        val e2eVariant = variants.lastOrNull { it.label == "real_aapt2" } ?: variants.first()
        for ((toolLabel, debugToolPath) in listOf("wrap_sh" to "lib/x86_64/wrap.sh", "gdbserver" to "lib/x86_64/gdbserver")) {
            val badPreferredBytes = buildApkZipWithNativeEntries(
                listOf(debugToolPath),
                manifestBytes = e2eVariant.debuggableTrue
            )
            val arm64AssetName = "PureStream-v2.7.0-arm64-v8a-release.apk"
            val universalAssetName = "PureStream-v2.7.0-universal-release.apk"
            val releaseJson = """
                {
                  "tag_name": "v2.7.0",
                  "name": "PureStream v2.7.0",
                  "draft": false,
                  "prerelease": false,
                  "assets": [
                    {
                      "id": 951,
                      "name": "$arm64AssetName",
                      "size": ${badPreferredBytes.size},
                      "browser_download_url": "https://cdn.example.com/$arm64AssetName"
                    },
                    {
                      "id": 952,
                      "name": "$universalAssetName",
                      "size": ${validUniversalBytes.size},
                      "browser_download_url": "https://cdn.example.com/$universalAssetName"
                    }
                  ]
                }
            """.trimIndent()

            val requestedDownloads = ArrayList<String>()
            val client = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    val url = chain.request().url.toString()
                    when {
                        url.endsWith("/releases/latest") -> Response.Builder()
                            .request(chain.request())
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .body(releaseJson.toResponseBody("application/json".toMediaType()))
                            .build()

                        url.endsWith(arm64AssetName) -> {
                            requestedDownloads.add(arm64AssetName)
                            Response.Builder()
                                .request(chain.request())
                                .protocol(Protocol.HTTP_1_1)
                                .code(200)
                                .message("OK")
                                .body(badPreferredBytes.toResponseBody("application/vnd.android.package-archive".toMediaType()))
                                .build()
                        }

                        url.endsWith(universalAssetName) -> {
                            requestedDownloads.add(universalAssetName)
                            Response.Builder()
                                .request(chain.request())
                                .protocol(Protocol.HTTP_1_1)
                                .code(200)
                                .message("OK")
                                .body(validUniversalBytes.toResponseBody("application/vnd.android.package-archive".toMediaType()))
                                .build()
                        }

                        else -> error("Unexpected URL: $url")
                    }
                }
                .build()

            val cacheDir = tempFolder.newFolder("codex_r14_18_p2_9_fallback_${toolLabel}_${System.nanoTime()}")
            val updater = GithubReleaseUpdater(
                context = TestCacheContext(cacheDir),
                httpClient = client,
                currentVersionName = "1.0.0",
                apiBaseUrl = "https://api.github.com",
                supportedAbisProvider = { listOf("arm64-v8a") }
            )

            val info = updater.checkForUpdate(owner = "o", repo = "r").getOrThrow()
            assertEquals(arm64AssetName, info.apkAssetName)
            assertEquals(listOf(universalAssetName), info.fallbackApkCandidates.map { it.apkAssetName })

            val dlRes = updater.downloadUpdate(info)
            assertTrue(
                "Expected fallback to universal APK when preferred debuggable APK (${e2eVariant.label}) packs ONLY '$debugToolPath': ${dlRes.exceptionOrNull()}",
                dlRes.isSuccess
            )
            assertEquals(listOf(arm64AssetName, universalAssetName), requestedDownloads)

            val ready = updater.state.value as UpdateDownloadState.ReadyToInstall
            assertEquals(universalAssetName, ready.info.apkAssetName)
            assertEquals(File(cacheDir, "updates/$universalAssetName"), ready.apkFile)
            assertTrue(ready.apkFile.isFile)
            assertFalse(File(cacheDir, "updates/$arm64AssetName").exists())
        }
    }

    @Test
    fun `extractAospNativeLibraryAbi validateApkArchive and downloadUpdate use UTF-8 byte length and preserve empty ABI per AOSP ApkParsing and SDK 37 aapt2`() = runBlocking {
        // Exact Codex Round 15 Finding #18 P2-6 Repro:
        // 1. AOSP `ValidLibraryPathLastSlash(std::string_view)` measures UTF-8 BYTE length (>= 14),
        //    NOT UTF-16 `String.length`. `lib/甲/lib.so` has UTF-16 length 12 but 14 UTF-8 bytes
        //    ("lib/" 4 + "甲" 3 + "/lib.so" 7 = 14) -> AOSP & SDK 37 aapt2 recognize ABI "甲"!
        // 2. AOSP checks `last_slash >= 4` (not `> 4`), preserving empty ABI `""` for paths such as
        //    `lib//libnormal.so` (17 UTF-8 bytes >= 14) -> AOSP & SDK 37 aapt2 report ABI ""!

        // 1. Direct extractAospNativeLibraryAbi UTF-8 byte-length and empty-ABI boundary checks
        assertEquals("甲", GithubReleaseUpdater.extractAospNativeLibraryAbi("lib/甲/lib.so", isDebuggable = false))
        assertEquals("甲", GithubReleaseUpdater.extractAospNativeLibraryAbi("lib/甲/lib.so", isDebuggable = true))
        assertEquals("", GithubReleaseUpdater.extractAospNativeLibraryAbi("lib//libnormal.so", isDebuggable = false))
        assertEquals("", GithubReleaseUpdater.extractAospNativeLibraryAbi("lib//libnormal.so", isDebuggable = true))
        assertEquals("", GithubReleaseUpdater.extractAospNativeLibraryAbi("lib//lib123.so", isDebuggable = false))
        assertNull("13 UTF-8 bytes < 14 must return null", GithubReleaseUpdater.extractAospNativeLibraryAbi("lib//lib12.so", isDebuggable = false))
        assertNull("12 UTF-8 bytes < 14 must return null", GithubReleaseUpdater.extractAospNativeLibraryAbi("lib/a/lib.so", isDebuggable = false))
        assertNull("13 UTF-8 bytes < 14 must return null", GithubReleaseUpdater.extractAospNativeLibraryAbi("lib/ab/lib.so", isDebuggable = false))
        assertEquals("abc", GithubReleaseUpdater.extractAospNativeLibraryAbi("lib/abc/lib.so", isDebuggable = false))
        assertNull("2-byte UTF-8 'é' yields 13 UTF-8 bytes < 14 -> null", GithubReleaseUpdater.extractAospNativeLibraryAbi("lib/é/lib.so", isDebuggable = false))
        assertEquals("é", GithubReleaseUpdater.extractAospNativeLibraryAbi("lib/é/lib1.so", isDebuggable = false))
        assertEquals("😀", GithubReleaseUpdater.extractAospNativeLibraryAbi("lib/😀/lib.so", isDebuggable = false))
        assertEquals("arm64-v8a", GithubReleaseUpdater.extractAospNativeLibraryAbi("lib/arm64-v8a/libnormal.so", isDebuggable = false))
        assertNull("Nested subdir under ABI must return null", GithubReleaseUpdater.extractAospNativeLibraryAbi("lib/arm64-v8a/sub/libfoo.so", isDebuggable = false))
        assertNull("Triple slash lib///libnormal.so must return null", GithubReleaseUpdater.extractAospNativeLibraryAbi("lib///libnormal.so", isDebuggable = false))

        // 2. Compile REAL standalone binary manifest with host SDK 37 aapt2 when available (else UTF-8 synthetic)
        val aapt2Tools = findHostAapt2AndAndroidJar()
        val realManifestBytes: ByteArray = if (aapt2Tools != null) {
            val (aapt2, androidJar) = aapt2Tools
            val aaptDir = tempFolder.newFolder("codex_r15_18_p2_6_aapt2_${System.nanoTime()}")
            val baseApk = File(aaptDir, "standalone_base.apk")
            compileRealApkWithAapt2(
                aapt2 = aapt2,
                androidJar = androidJar,
                manifestXml = """
                    <?xml version="1.0" encoding="utf-8"?>
                    <manifest xmlns:android="http://schemas.android.com/apk/res/android"
                        package="io.github.kasuganobot.stream"
                        android:versionCode="11"
                        android:versionName="2.8.0">
                        <application android:label="PureStream" />
                    </manifest>
                """.trimIndent(),
                outputApk = baseApk
            )
            ZipFile(baseApk).use { zip ->
                val entry = zip.getEntry("AndroidManifest.xml")
                    ?: error("Missing AndroidManifest.xml in aapt2 output $baseApk")
                zip.getInputStream(entry).use { it.readBytes() }
            }
        } else {
            buildBinaryAndroidManifest(utf8StringPool = true)
        }

        fun dumpBadgingNativeCodeLines(aapt2: File, apkFile: File): List<String> {
            val proc = ProcessBuilder(aapt2.absolutePath, "dump", "badging", apkFile.absolutePath)
                .redirectErrorStream(true)
                .start()
            val out = proc.inputStream.bufferedReader(Charsets.UTF_8).readText()
            assertTrue("aapt2 dump badging timed out", proc.waitFor(15, TimeUnit.SECONDS))
            assertEquals("aapt2 dump badging failed:\n$out", 0, proc.exitValue())
            return out.lineSequence().filter { it.startsWith("native-code:") }.toList()
        }

        val validUniversalBytes = buildMinimalApkZipBytes(
            includeManifest = true,
            nativeAbis = listOf("arm64-v8a", "x86_64"),
            manifestBytes = realManifestBytes
        )

        // 3. Negative control: APK with ONLY `lib/a/lib.so` (12 UTF-8 bytes < 14) -> ignored by AOSP/aapt2
        //    and therefore treated as pure-DEX (accepted on arm64-v8a)!
        run {
            val shortLibApk = tempFolder.newFile("codex_r15_18_p2_6_short_${System.nanoTime()}.apk").apply {
                writeBytes(buildApkZipWithNativeEntries(listOf("lib/a/lib.so"), manifestBytes = realManifestBytes))
            }
            if (aapt2Tools != null) {
                assertEquals(
                    "Host aapt2 dump badging must ignore 12-byte lib/a/lib.so",
                    emptyList<String>(),
                    dumpBadgingNativeCodeLines(aapt2Tools.first, shortLibApk)
                )
            }
            assertNull(
                "APK containing only 12-byte lib/a/lib.so should be treated as pure-DEX on arm64-v8a",
                GithubReleaseUpdater.validateApkArchive(shortLibApk, supportedAbis = listOf("arm64-v8a"))
            )
        }

        // 4. Both Codex Round 15 adversarial cases (`lib/甲/lib.so` and `lib//libnormal.so`):
        //    - Confirm real host SDK 37 aapt2 dump badging reports the exact ABI (`'甲'` / `''`)
        //    - Confirm validateApkArchive REJECTS both on arm64-v8a with clear diagnostic output
        //    - Confirm end-to-end downloadUpdate() rejects preferred candidate and falls back to universal APK!
        data class AdversarialNativeCase(
            val label: String,
            val entryPath: String,
            val expectedBadgingToken: String,
            val expectedErrorToken: String
        )

        val cases = listOf(
            AdversarialNativeCase(
                label = "utf8_multibyte_abi",
                entryPath = "lib/甲/lib.so",
                expectedBadgingToken = "'甲'",
                expectedErrorToken = "甲"
            ),
            AdversarialNativeCase(
                label = "empty_abi_segment",
                entryPath = "lib//libnormal.so",
                expectedBadgingToken = "''",
                expectedErrorToken = "<empty>"
            )
        )

        for (case in cases) {
            val badApkBytes = buildApkZipWithNativeEntries(
                listOf(case.entryPath),
                manifestBytes = realManifestBytes
            )
            val badApkFile = tempFolder.newFile("codex_r15_18_p2_6_${case.label}_${System.nanoTime()}.apk").apply {
                writeBytes(badApkBytes)
            }

            if (aapt2Tools != null) {
                val nativeLines = dumpBadgingNativeCodeLines(aapt2Tools.first, badApkFile)
                assertTrue(
                    "Host SDK aapt2 dump badging must recognize ${case.entryPath} as ${case.expectedBadgingToken}, got: $nativeLines",
                    nativeLines.any { it.contains(case.expectedBadgingToken) }
                )
            }

            val err = GithubReleaseUpdater.validateApkArchive(
                badApkFile,
                supportedAbis = listOf("arm64-v8a")
            )
            assertNotNull(
                "APK containing ONLY '${case.entryPath}' MUST be rejected on arm64-v8a (NOT accepted as pure-DEX!)",
                err
            )
            assertTrue(
                "Error for '${case.entryPath}' should cite '${case.expectedErrorToken}' and 'arm64-v8a', got: $err",
                err!!.contains(case.expectedErrorToken) && err.contains("arm64-v8a")
            )

            // End-to-end downloadUpdate() fallback verification
            val arm64AssetName = "PureStream-v2.8.0-arm64-v8a-release.apk"
            val universalAssetName = "PureStream-v2.8.0-universal-release.apk"
            val releaseJson = """
                {
                  "tag_name": "v2.8.0",
                  "name": "PureStream v2.8.0",
                  "draft": false,
                  "prerelease": false,
                  "assets": [
                    {
                      "id": 981,
                      "name": "$arm64AssetName",
                      "size": ${badApkBytes.size},
                      "browser_download_url": "https://cdn.example.com/$arm64AssetName"
                    },
                    {
                      "id": 982,
                      "name": "$universalAssetName",
                      "size": ${validUniversalBytes.size},
                      "browser_download_url": "https://cdn.example.com/$universalAssetName"
                    }
                  ]
                }
            """.trimIndent()

            val requestedDownloads = ArrayList<String>()
            val client = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    val url = chain.request().url.toString()
                    when {
                        url.endsWith("/releases/latest") -> Response.Builder()
                            .request(chain.request())
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .body(releaseJson.toResponseBody("application/json".toMediaType()))
                            .build()

                        url.endsWith(arm64AssetName) -> {
                            requestedDownloads.add(arm64AssetName)
                            Response.Builder()
                                .request(chain.request())
                                .protocol(Protocol.HTTP_1_1)
                                .code(200)
                                .message("OK")
                                .body(badApkBytes.toResponseBody("application/vnd.android.package-archive".toMediaType()))
                                .build()
                        }

                        url.endsWith(universalAssetName) -> {
                            requestedDownloads.add(universalAssetName)
                            Response.Builder()
                                .request(chain.request())
                                .protocol(Protocol.HTTP_1_1)
                                .code(200)
                                .message("OK")
                                .body(validUniversalBytes.toResponseBody("application/vnd.android.package-archive".toMediaType()))
                                .build()
                        }

                        else -> error("Unexpected URL: $url")
                    }
                }
                .build()

            val cacheDir = tempFolder.newFolder("codex_r15_18_p2_6_fallback_${case.label}_${System.nanoTime()}")
            val updater = GithubReleaseUpdater(
                context = TestCacheContext(cacheDir),
                httpClient = client,
                currentVersionName = "1.0.0",
                apiBaseUrl = "https://api.github.com",
                supportedAbisProvider = { listOf("arm64-v8a") }
            )

            val info = updater.checkForUpdate(owner = "o", repo = "r").getOrThrow()
            assertEquals(arm64AssetName, info.apkAssetName)
            assertEquals(listOf(universalAssetName), info.fallbackApkCandidates.map { it.apkAssetName })

            val dlRes = updater.downloadUpdate(info)
            assertTrue(
                "Expected downloadUpdate() fallback to universal APK for '${case.entryPath}': ${dlRes.exceptionOrNull()}",
                dlRes.isSuccess
            )
            assertEquals(listOf(arm64AssetName, universalAssetName), requestedDownloads)

            val ready = updater.state.value as UpdateDownloadState.ReadyToInstall
            assertEquals(universalAssetName, ready.info.apkAssetName)
            assertEquals(File(cacheDir, "updates/$universalAssetName"), ready.apkFile)
            assertTrue(ready.apkFile.isFile)
            assertFalse(File(cacheDir, "updates/$arm64AssetName").exists())
        }
    }

    @Test
    fun `validateApkArchive and downloadUpdate enforce uses-sdk minSdkVersion minSdkCodename and maxSdkVersion against device API level`() = runBlocking {
        // Exact Codex Round 16 Finding #18 P2-9 Repro:
        // Two standalone APKs compiled with host SDK 37 aapt2 (same package name):
        // - Preferred ARM64 asset declares minSdkVersion=37
        // - Fallback universal asset declares minSdkVersion=28
        // On API 28 (default JVM fallback matching app minSdk=28), 34, and 36: ARM64 (minSdk=37)
        // MUST be rejected and downloadUpdate() MUST fall back cleanly to universal (minSdk=28)!
        // On API 37: ARM64 (minSdk=37) MUST be accepted directly!
        val androidNs = "http://schemas.android.com/apk/res/android"
        assertEquals(
            "Plain JVM fallback deviceApiLevel() must match app minSdk=28",
            28,
            GithubReleaseUpdater.deviceApiLevel()
        )
        assertEquals(
            "Plain JVM fallback deviceSdkCodename() must default to REL",
            "REL",
            GithubReleaseUpdater.deviceSdkCodename()
        )

        val aapt2Tools = findHostAapt2AndAndroidJar()
        assertNotNull("Expected host Android SDK aapt2 and android.jar for real SDK 37 manifest verification", aapt2Tools)
        val (aapt2, androidJar) = aapt2Tools!!
        val aaptDir = tempFolder.newFolder("codex_r16_18_p2_9_aapt2_${System.nanoTime()}")

        fun compileManifestWithAapt2(name: String, xml: String): ByteArray {
            val outApk = File(aaptDir, "$name.apk")
            compileRealApkWithAapt2(
                aapt2 = aapt2,
                androidJar = androidJar,
                manifestXml = xml,
                outputApk = outApk,
                minSdkVersion = null,
                targetSdkVersion = null
            )
            return ZipFile(outApk).use { zip ->
                val entry = zip.getEntry("AndroidManifest.xml")
                    ?: error("Missing AndroidManifest.xml in aapt2 output $outApk")
                zip.getInputStream(entry).use { it.readBytes() }
            }
        }

        val realMin37Manifest = compileManifestWithAapt2(
            "min37",
            """
            <?xml version="1.0" encoding="utf-8"?>
            <manifest xmlns:android="http://schemas.android.com/apk/res/android"
                package="io.github.kasuganobot.stream"
                android:versionCode="29"
                android:versionName="2.9.0">
                <uses-sdk android:minSdkVersion="37" android:targetSdkVersion="37" />
                <application android:label="PureStream" />
            </manifest>
            """.trimIndent()
        )
        val realMin28Manifest = compileManifestWithAapt2(
            "min28",
            """
            <?xml version="1.0" encoding="utf-8"?>
            <manifest xmlns:android="http://schemas.android.com/apk/res/android"
                package="io.github.kasuganobot.stream"
                android:versionCode="29"
                android:versionName="2.9.0">
                <uses-sdk android:minSdkVersion="28" android:targetSdkVersion="37" />
                <application android:label="PureStream" />
            </manifest>
            """.trimIndent()
        )
        val realMax33Manifest = compileManifestWithAapt2(
            "max33",
            """
            <?xml version="1.0" encoding="utf-8"?>
            <manifest xmlns:android="http://schemas.android.com/apk/res/android"
                package="io.github.kasuganobot.stream"
                android:versionCode="29"
                android:versionName="2.9.0">
                <uses-sdk android:minSdkVersion="28" android:maxSdkVersion="33" />
                <application android:label="PureStream" />
            </manifest>
            """.trimIndent()
        )
        val realPreviewCodenameManifest = compileManifestWithAapt2(
            "preview_cinnamonbun",
            """
            <?xml version="1.0" encoding="utf-8"?>
            <manifest xmlns:android="http://schemas.android.com/apk/res/android"
                package="io.github.kasuganobot.stream"
                android:versionCode="29"
                android:versionName="2.9.0">
                <uses-sdk android:minSdkVersion="CinnamonBun" />
                <application android:label="PureStream" />
            </manifest>
            """.trimIndent()
        )
        val realCustomNsMin37Manifest = compileManifestWithAapt2(
            "custom_ns_min37",
            """
            <?xml version="1.0" encoding="utf-8"?>
            <manifest xmlns:android="http://schemas.android.com/apk/res/android"
                xmlns:custom="http://example.com/custom"
                package="io.github.kasuganobot.stream"
                android:versionCode="29"
                android:versionName="2.9.0">
                <uses-sdk android:minSdkVersion="28" custom:minSdkVersion="37" />
                <application android:label="PureStream" />
            </manifest>
            """.trimIndent()
        )
        val realPrefixedUsesSdkManifest = compileManifestWithAapt2(
            "prefixed_uses_sdk",
            """
            <?xml version="1.0" encoding="utf-8"?>
            <manifest xmlns:android="http://schemas.android.com/apk/res/android"
                xmlns:x="http://example.com/x"
                package="io.github.kasuganobot.stream"
                android:versionCode="29"
                android:versionName="2.9.0">
                <x:uses-sdk android:minSdkVersion="37" />
                <application android:label="PureStream" />
            </manifest>
            """.trimIndent()
        )
        val realMultiUsesSdkManifest = compileManifestWithAapt2(
            "multi_uses_sdk",
            """
            <?xml version="1.0" encoding="utf-8"?>
            <manifest xmlns:android="http://schemas.android.com/apk/res/android"
                package="io.github.kasuganobot.stream"
                android:versionCode="29"
                android:versionName="2.9.0">
                <uses-sdk android:minSdkVersion="37" />
                <uses-sdk android:minSdkVersion="28" />
                <application android:label="PureStream" />
            </manifest>
            """.trimIndent()
        )
        val realRefMinSdkManifest = compileManifestWithAapt2(
            "ref_min_sdk",
            """
            <?xml version="1.0" encoding="utf-8"?>
            <manifest xmlns:android="http://schemas.android.com/apk/res/android"
                package="io.github.kasuganobot.stream"
                android:versionCode="29"
                android:versionName="2.9.0">
                <uses-sdk android:minSdkVersion="@android:integer/config_shortAnimTime" />
                <application android:label="PureStream" />
            </manifest>
            """.trimIndent()
        )

        // 1. Direct BinaryManifestInspection checks on real aapt2 manifests
        val insp37 = GithubReleaseUpdater.inspectBinaryAndroidManifest(realMin37Manifest)
        assertNull(insp37.error)
        assertEquals(37, insp37.minSdkVersion)
        assertNull(insp37.minSdkCodename)
        assertNull(insp37.maxSdkVersion)

        val insp28 = GithubReleaseUpdater.inspectBinaryAndroidManifest(realMin28Manifest)
        assertNull(insp28.error)
        assertEquals(28, insp28.minSdkVersion)

        val inspMax33 = GithubReleaseUpdater.inspectBinaryAndroidManifest(realMax33Manifest)
        assertNull(inspMax33.error)
        assertEquals(28, inspMax33.minSdkVersion)
        assertEquals(33, inspMax33.maxSdkVersion)

        val inspPreview = GithubReleaseUpdater.inspectBinaryAndroidManifest(realPreviewCodenameManifest)
        assertNull(inspPreview.error)
        assertEquals("CinnamonBun", inspPreview.minSdkCodename)

        val inspCustomNs = GithubReleaseUpdater.inspectBinaryAndroidManifest(realCustomNsMin37Manifest)
        assertNull(inspCustomNs.error)
        assertEquals("custom:minSdkVersion=37 MUST be ignored", 28, inspCustomNs.minSdkVersion)

        val inspPrefixed = GithubReleaseUpdater.inspectBinaryAndroidManifest(realPrefixedUsesSdkManifest)
        assertNull(inspPrefixed.error)
        assertEquals("Prefix-qualified <x:uses-sdk android:minSdkVersion=37> MUST be parsed", 37, inspPrefixed.minSdkVersion)

        val inspMulti = GithubReleaseUpdater.inspectBinaryAndroidManifest(realMultiUsesSdkManifest)
        assertNull(inspMulti.error)
        assertEquals("Multiple <uses-sdk> tags MUST enforce strictest minSdkVersion=37", 37, inspMulti.minSdkVersion)

        val inspRef = GithubReleaseUpdater.inspectBinaryAndroidManifest(realRefMinSdkManifest)
        assertNotNull("Unresolvable @resource minSdkVersion reference MUST be rejected", inspRef.error)

        // 2. Synthetic AXML checks (UTF-8, UTF-16LE, stripped resId-only, string numeric, REL codename)
        for (utf8 in listOf(false, true)) {
            for (stripped in listOf(false, true)) {
                val synMin37 = buildBinaryAndroidManifest(
                    utf8StringPool = utf8,
                    usesSdkElements = listOf(
                        null to listOf(
                            AxmlAttrSpec(
                                namespace = androidNs,
                                name = "minSdkVersion",
                                resId = 0x0101020c,
                                intValue = 37,
                                stripName = stripped
                            ),
                            AxmlAttrSpec(
                                namespace = androidNs,
                                name = "maxSdkVersion",
                                resId = 0x01010271,
                                intValue = 38,
                                stripName = stripped
                            )
                        )
                    )
                )
                val synInsp = GithubReleaseUpdater.inspectBinaryAndroidManifest(synMin37)
                assertNull("Expected valid synthetic uses-sdk (utf8=$utf8, stripped=$stripped)", synInsp.error)
                assertEquals(37, synInsp.minSdkVersion)
                assertEquals(38, synInsp.maxSdkVersion)

                val synStringNumeric = buildBinaryAndroidManifest(
                    utf8StringPool = utf8,
                    usesSdkElements = listOf(
                        null to listOf(
                            AxmlAttrSpec(
                                namespace = androidNs,
                                name = "minSdkVersion",
                                resId = 0x0101020c,
                                stringValue = "37",
                                stripName = stripped
                            ),
                            AxmlAttrSpec(
                                namespace = androidNs,
                                name = "maxSdkVersion",
                                resId = 0x01010271,
                                stringValue = "39",
                                stripName = stripped
                            )
                        )
                    )
                )
                val synStrInsp = GithubReleaseUpdater.inspectBinaryAndroidManifest(synStringNumeric)
                assertNull(synStrInsp.error)
                assertEquals(37, synStrInsp.minSdkVersion)
                assertEquals(39, synStrInsp.maxSdkVersion)
            }
        }

        // Adversarial minSdkVersion="REL" MUST be rejected on REL devices (matching AOSP ACTIVE_CODENAMES=[])
        val relCodenameApk = tempFolder.newFile("r16_p2_9_rel_codename_${System.nanoTime()}.apk").apply {
            writeBytes(
                buildMinimalApkZipBytes(
                    includeManifest = true,
                    nativeAbis = listOf("arm64-v8a"),
                    manifestBytes = buildBinaryAndroidManifest(
                        usesSdkElements = listOf(
                            null to listOf(
                                AxmlAttrSpec(
                                    namespace = androidNs,
                                    name = "minSdkVersion",
                                    resId = 0x0101020c,
                                    stringValue = "REL"
                                )
                            )
                        )
                    )
                )
            )
        }
        assertNotNull(
            "Adversarial minSdkVersion=\"REL\" MUST be rejected on REL devices",
            GithubReleaseUpdater.validateApkArchive(relCodenameApk, supportedAbis = listOf("arm64-v8a"), deviceSdkInt = 37, deviceSdkCodename = "REL")
        )

        // 3. Direct validateApkArchive checks for maxSdkVersion (AOSP: NOT enforced for normal APKs),
        //    preview codename, and custom namespace
        val max33Apk = tempFolder.newFile("r16_p2_9_max33_${System.nanoTime()}.apk").apply {
            writeBytes(buildMinimalApkZipBytes(includeManifest = true, nativeAbis = listOf("arm64-v8a"), manifestBytes = realMax33Manifest))
        }
        assertNull("maxSdkVersion=33 MUST pass on API 33", GithubReleaseUpdater.validateApkArchive(max33Apk, supportedAbis = listOf("arm64-v8a"), deviceSdkInt = 33))
        assertNull(
            "AOSP ParsingPackageUtils only enforces maxSdkVersion for APEX packages; normal APK with maxSdkVersion=33 MUST pass on API 34",
            GithubReleaseUpdater.validateApkArchive(max33Apk, supportedAbis = listOf("arm64-v8a"), deviceSdkInt = 34)
        )

        val previewApk = tempFolder.newFile("r16_p2_9_preview_${System.nanoTime()}.apk").apply {
            writeBytes(buildMinimalApkZipBytes(includeManifest = true, nativeAbis = listOf("arm64-v8a"), manifestBytes = realPreviewCodenameManifest))
        }
        val previewRelErr = GithubReleaseUpdater.validateApkArchive(previewApk, supportedAbis = listOf("arm64-v8a"), deviceSdkInt = 37, deviceSdkCodename = "REL")
        assertNotNull("Preview codename CinnamonBun MUST be rejected on REL", previewRelErr)
        assertTrue("Expected preview codename error, got: $previewRelErr", previewRelErr!!.contains("CinnamonBun"))
        assertNotNull(
            "Preview codename CinnamonBun MUST be rejected on Baklava",
            GithubReleaseUpdater.validateApkArchive(previewApk, supportedAbis = listOf("arm64-v8a"), deviceSdkInt = 36, deviceSdkCodename = "Baklava")
        )
        assertNull(
            "Preview codename CinnamonBun MUST be accepted on CinnamonBun",
            GithubReleaseUpdater.validateApkArchive(previewApk, supportedAbis = listOf("arm64-v8a"), deviceSdkInt = 36, deviceSdkCodename = "CinnamonBun")
        )

        val customNsApk = tempFolder.newFile("r16_p2_9_custom_ns_${System.nanoTime()}.apk").apply {
            writeBytes(buildMinimalApkZipBytes(includeManifest = true, nativeAbis = listOf("arm64-v8a"), manifestBytes = realCustomNsMin37Manifest))
        }
        assertNull(
            "custom:minSdkVersion=37 MUST be ignored so APK passes on API 28",
            GithubReleaseUpdater.validateApkArchive(customNsApk, supportedAbis = listOf("arm64-v8a"), deviceSdkInt = 28)
        )

        // 4. End-to-end checkForUpdate + downloadUpdate exact Codex Round 16 repro:
        // Preferred ARM64 (minSdk=37) vs Universal (minSdk=28) across default JVM (API 28), API 34, API 36, AND API 37!
        val arm64Min37Bytes = buildMinimalApkZipBytes(
            includeManifest = true,
            nativeAbis = listOf("arm64-v8a"),
            manifestBytes = realMin37Manifest
        )
        val universalMin28Bytes = buildMinimalApkZipBytes(
            includeManifest = true,
            nativeAbis = listOf("arm64-v8a", "x86_64"),
            manifestBytes = realMin28Manifest
        )

        val arm64AssetName = "PureStream-v2.9.0-arm64-v8a-release.apk"
        val universalAssetName = "PureStream-v2.9.0-universal-release.apk"
        val releaseJson = """
            {
              "tag_name": "v2.9.0",
              "name": "PureStream v2.9.0",
              "draft": false,
              "prerelease": false,
              "assets": [
                {
                  "id": 991,
                  "name": "$arm64AssetName",
                  "size": ${arm64Min37Bytes.size},
                  "browser_download_url": "https://cdn.example.com/$arm64AssetName"
                },
                {
                  "id": 992,
                  "name": "$universalAssetName",
                  "size": ${universalMin28Bytes.size},
                  "browser_download_url": "https://cdn.example.com/$universalAssetName"
                }
              ]
            }
        """.trimIndent()

        data class ApiLevelScenario(
            val label: String,
            val explicitSdkInt: Int?, // null => use default GithubReleaseUpdater deviceApiLevel() (28 on JVM)
            val expectFallbackToUniversal: Boolean
        )

        val scenarios = listOf(
            ApiLevelScenario("default_jvm_api28", explicitSdkInt = null, expectFallbackToUniversal = true),
            ApiLevelScenario("explicit_api34", explicitSdkInt = 34, expectFallbackToUniversal = true),
            ApiLevelScenario("explicit_api36", explicitSdkInt = 36, expectFallbackToUniversal = true),
            ApiLevelScenario("explicit_api37", explicitSdkInt = 37, expectFallbackToUniversal = false)
        )

        for (scenario in scenarios) {
            val requestedDownloads = ArrayList<String>()
            val client = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    val url = chain.request().url.toString()
                    when {
                        url.endsWith("/releases/latest") -> Response.Builder()
                            .request(chain.request())
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .body(releaseJson.toResponseBody("application/json".toMediaType()))
                            .build()

                        url.endsWith(arm64AssetName) -> {
                            requestedDownloads.add(arm64AssetName)
                            Response.Builder()
                                .request(chain.request())
                                .protocol(Protocol.HTTP_1_1)
                                .code(200)
                                .message("OK")
                                .body(arm64Min37Bytes.toResponseBody("application/vnd.android.package-archive".toMediaType()))
                                .build()
                        }

                        url.endsWith(universalAssetName) -> {
                            requestedDownloads.add(universalAssetName)
                            Response.Builder()
                                .request(chain.request())
                                .protocol(Protocol.HTTP_1_1)
                                .code(200)
                                .message("OK")
                                .body(universalMin28Bytes.toResponseBody("application/vnd.android.package-archive".toMediaType()))
                                .build()
                        }

                        else -> error("Unexpected URL: $url")
                    }
                }
                .build()

            val cacheDir = tempFolder.newFolder("codex_r16_18_p2_9_${scenario.label}_${System.nanoTime()}")
            val updater = if (scenario.explicitSdkInt == null) {
                GithubReleaseUpdater(
                    context = TestCacheContext(cacheDir),
                    httpClient = client,
                    currentVersionName = "1.0.0",
                    apiBaseUrl = "https://api.github.com",
                    supportedAbisProvider = { listOf("arm64-v8a") }
                )
            } else {
                GithubReleaseUpdater(
                    context = TestCacheContext(cacheDir),
                    httpClient = client,
                    currentVersionName = "1.0.0",
                    apiBaseUrl = "https://api.github.com",
                    supportedAbisProvider = { listOf("arm64-v8a") },
                    deviceSdkIntProvider = { scenario.explicitSdkInt },
                    deviceSdkCodenameProvider = { "REL" }
                )
            }

            val info = updater.checkForUpdate(owner = "o", repo = "r").getOrThrow()
            assertEquals(arm64AssetName, info.apkAssetName)
            assertEquals(listOf(universalAssetName), info.fallbackApkCandidates.map { it.apkAssetName })

            val dlRes = updater.downloadUpdate(info)
            assertTrue("Expected downloadUpdate to succeed (${scenario.label}): ${dlRes.exceptionOrNull()}", dlRes.isSuccess)

            val ready = updater.state.value as UpdateDownloadState.ReadyToInstall
            if (scenario.expectFallbackToUniversal) {
                assertEquals(
                    "Scenario ${scenario.label} MUST reject minSdk=37 ARM64 and fall back to minSdk=28 universal",
                    listOf(arm64AssetName, universalAssetName),
                    requestedDownloads
                )
                assertEquals(universalAssetName, ready.info.apkAssetName)
                assertEquals(File(cacheDir, "updates/$universalAssetName"), ready.apkFile)
                assertTrue(ready.apkFile.isFile)
                assertFalse(File(cacheDir, "updates/$arm64AssetName").exists())
            } else {
                assertEquals(
                    "Scenario ${scenario.label} MUST accept minSdk=37 ARM64 directly without fallback",
                    listOf(arm64AssetName),
                    requestedDownloads
                )
                assertEquals(arm64AssetName, ready.info.apkAssetName)
                assertEquals(File(cacheDir, "updates/$arm64AssetName"), ready.apkFile)
                assertTrue(ready.apkFile.isFile)
                assertFalse(File(cacheDir, "updates/$universalAssetName").exists())
            }
        }
    }

    @Test
    fun `validateApkArchive and downloadUpdate align uses-sdk maxSdkVersion targetSdkCodename and preview codename matching with AOSP`() = runBlocking {
        // Exact Codex Round 17 Finding #18 P2-7 Repro against real host SDK 37 aapt2:
        // 1. maxSdkVersion MUST NOT reject normal APKs (`min=28, target=34, max=33` on API 34 REL -> ACCEPTED!).
        // 2. targetSdkVersion preview codename MUST be validated (`min=28, target=CinnamonBun` on REL -> REJECTED + fallback;
        //    on active CinnamonBun -> ACCEPTED!).
        // 3. Preview codename fingerprint suffix stripping & active codename set matching (`CinnamonBun.123456` on active
        //    CinnamonBun -> ACCEPTED; on REL or active OtherPreview -> REJECTED + fallback!).
        val androidNs = "http://schemas.android.com/apk/res/android"
        assertEquals(emptySet<String>(), GithubReleaseUpdater.deviceActiveCodenames())
        assertTrue(GithubReleaseUpdater.matchAospPreviewCodename(setOf("CinnamonBun"), "CinnamonBun"))
        assertTrue(GithubReleaseUpdater.matchAospPreviewCodename(setOf("CinnamonBun"), "CinnamonBun.123456"))
        assertTrue(GithubReleaseUpdater.matchAospPreviewCodename(setOf("Baklava", "CinnamonBun"), "CinnamonBun.123456"))
        assertTrue(GithubReleaseUpdater.matchAospPreviewCodename(setOf("CinnamonBun.999999"), "CinnamonBun.123456"))
        assertFalse(GithubReleaseUpdater.matchAospPreviewCodename(emptySet(), "CinnamonBun"))
        assertFalse(GithubReleaseUpdater.matchAospPreviewCodename(emptySet(), "CinnamonBun.123456"))
        assertFalse(GithubReleaseUpdater.matchAospPreviewCodename(setOf("OtherPreview"), "CinnamonBun.123456"))
        assertFalse(GithubReleaseUpdater.matchAospPreviewCodename(setOf("REL"), "REL"))
        assertFalse(GithubReleaseUpdater.matchAospPreviewCodename(setOf("CinnamonBun"), "REL.123456"))
        assertFalse(GithubReleaseUpdater.matchAospPreviewCodename(setOf("CinnamonBun"), ".123456"))
        assertFalse(GithubReleaseUpdater.matchAospPreviewCodename(setOf("CinnamonBun"), "cinnamonbun"))

        val aapt2Tools = findHostAapt2AndAndroidJar()
        assertNotNull("Expected host Android SDK aapt2 and android.jar for real SDK 37 manifest verification", aapt2Tools)
        val (aapt2, androidJar) = aapt2Tools!!
        val aaptDir = tempFolder.newFolder("codex_r17_18_p2_7_aapt2_${System.nanoTime()}")

        fun compileManifestWithAapt2(name: String, xml: String): ByteArray {
            val outApk = File(aaptDir, "$name.apk")
            compileRealApkWithAapt2(
                aapt2 = aapt2,
                androidJar = androidJar,
                manifestXml = xml,
                outputApk = outApk,
                minSdkVersion = null,
                targetSdkVersion = null
            )
            return ZipFile(outApk).use { zip ->
                val entry = zip.getEntry("AndroidManifest.xml")
                    ?: error("Missing AndroidManifest.xml in aapt2 output $outApk")
                zip.getInputStream(entry).use { it.readBytes() }
            }
        }

        val manifestMin28Target34Max33 = compileManifestWithAapt2(
            "min28_target34_max33",
            """
            <?xml version="1.0" encoding="utf-8"?>
            <manifest xmlns:android="http://schemas.android.com/apk/res/android"
                package="io.github.kasuganobot.stream"
                android:versionCode="30"
                android:versionName="3.0.0">
                <uses-sdk android:minSdkVersion="28" android:targetSdkVersion="34" android:maxSdkVersion="33" />
                <application android:label="PureStream" />
            </manifest>
            """.trimIndent()
        )
        val manifestMin28Target34 = compileManifestWithAapt2(
            "min28_target34",
            """
            <?xml version="1.0" encoding="utf-8"?>
            <manifest xmlns:android="http://schemas.android.com/apk/res/android"
                package="io.github.kasuganobot.stream"
                android:versionCode="30"
                android:versionName="3.0.0">
                <uses-sdk android:minSdkVersion="28" android:targetSdkVersion="34" />
                <application android:label="PureStream" />
            </manifest>
            """.trimIndent()
        )
        val manifestMin28TargetCinnamonBun = compileManifestWithAapt2(
            "min28_target_cinnamonbun",
            """
            <?xml version="1.0" encoding="utf-8"?>
            <manifest xmlns:android="http://schemas.android.com/apk/res/android"
                package="io.github.kasuganobot.stream"
                android:versionCode="30"
                android:versionName="3.0.0">
                <uses-sdk android:minSdkVersion="28" android:targetSdkVersion="CinnamonBun" />
                <application android:label="PureStream" />
            </manifest>
            """.trimIndent()
        )
        val manifestMinCinnamonBunFp = compileManifestWithAapt2(
            "min_cinnamonbun_fp",
            """
            <?xml version="1.0" encoding="utf-8"?>
            <manifest xmlns:android="http://schemas.android.com/apk/res/android"
                package="io.github.kasuganobot.stream"
                android:versionCode="30"
                android:versionName="3.0.0">
                <uses-sdk android:minSdkVersion="CinnamonBun.123456" />
                <application android:label="PureStream" />
            </manifest>
            """.trimIndent()
        )
        val manifestMin28TargetCinnamonBunFp = compileManifestWithAapt2(
            "min28_target_cinnamonbun_fp",
            """
            <?xml version="1.0" encoding="utf-8"?>
            <manifest xmlns:android="http://schemas.android.com/apk/res/android"
                package="io.github.kasuganobot.stream"
                android:versionCode="30"
                android:versionName="3.0.0">
                <uses-sdk android:minSdkVersion="28" android:targetSdkVersion="CinnamonBun.123456" />
                <application android:label="PureStream" />
            </manifest>
            """.trimIndent()
        )
        val manifestTargetRef = compileManifestWithAapt2(
            "target_ref",
            """
            <?xml version="1.0" encoding="utf-8"?>
            <manifest xmlns:android="http://schemas.android.com/apk/res/android"
                package="io.github.kasuganobot.stream"
                android:versionCode="30"
                android:versionName="3.0.0">
                <uses-sdk android:minSdkVersion="28" android:targetSdkVersion="@android:integer/config_shortAnimTime" />
                <application android:label="PureStream" />
            </manifest>
            """.trimIndent()
        )
        val manifestCustomNsTargetPreview = compileManifestWithAapt2(
            "custom_ns_target_preview",
            """
            <?xml version="1.0" encoding="utf-8"?>
            <manifest xmlns:android="http://schemas.android.com/apk/res/android"
                xmlns:custom="http://example.com/custom"
                package="io.github.kasuganobot.stream"
                android:versionCode="30"
                android:versionName="3.0.0">
                <uses-sdk android:minSdkVersion="28" android:targetSdkVersion="34" custom:targetSdkVersion="CinnamonBun" />
                <application android:label="PureStream" />
            </manifest>
            """.trimIndent()
        )

        // Direct BinaryManifestInspection checks
        val inspMax33 = GithubReleaseUpdater.inspectBinaryAndroidManifest(manifestMin28Target34Max33)
        assertNull(inspMax33.error)
        assertEquals(28, inspMax33.minSdkVersion)
        assertEquals(34, inspMax33.targetSdkVersion)
        assertNull(inspMax33.targetSdkCodename)
        assertEquals(33, inspMax33.maxSdkVersion)

        val inspTargetCb = GithubReleaseUpdater.inspectBinaryAndroidManifest(manifestMin28TargetCinnamonBun)
        assertNull(inspTargetCb.error)
        assertEquals(28, inspTargetCb.minSdkVersion)
        assertEquals("CinnamonBun", inspTargetCb.targetSdkCodename)

        val inspMinCbFp = GithubReleaseUpdater.inspectBinaryAndroidManifest(manifestMinCinnamonBunFp)
        assertNull(inspMinCbFp.error)
        assertEquals("CinnamonBun.123456", inspMinCbFp.minSdkCodename)

        val inspTargetCbFp = GithubReleaseUpdater.inspectBinaryAndroidManifest(manifestMin28TargetCinnamonBunFp)
        assertNull(inspTargetCbFp.error)
        assertEquals("CinnamonBun.123456", inspTargetCbFp.targetSdkCodename)

        assertNotNull(
            "Unresolvable @resource targetSdkVersion reference MUST be rejected",
            GithubReleaseUpdater.inspectBinaryAndroidManifest(manifestTargetRef).error
        )

        val inspCustomNsTarget = GithubReleaseUpdater.inspectBinaryAndroidManifest(manifestCustomNsTargetPreview)
        assertNull(inspCustomNsTarget.error)
        assertEquals(34, inspCustomNsTarget.targetSdkVersion)
        assertNull("custom:targetSdkVersion=CinnamonBun MUST be ignored", inspCustomNsTarget.targetSdkCodename)

        // Synthetic AXML checks for targetSdkVersion (0x01010270) across UTF-8, UTF-16LE, stripped resId-only, and numeric string
        for (utf8 in listOf(false, true)) {
            for (stripped in listOf(false, true)) {
                val synTargetPreview = buildBinaryAndroidManifest(
                    utf8StringPool = utf8,
                    usesSdkElements = listOf(
                        null to listOf(
                            AxmlAttrSpec(
                                namespace = androidNs,
                                name = "minSdkVersion",
                                resId = 0x0101020c,
                                intValue = 28,
                                stripName = stripped
                            ),
                            AxmlAttrSpec(
                                namespace = androidNs,
                                name = "targetSdkVersion",
                                resId = 0x01010270,
                                stringValue = "CinnamonBun.123456",
                                stripName = stripped
                            )
                        )
                    )
                )
                val synInsp = GithubReleaseUpdater.inspectBinaryAndroidManifest(synTargetPreview)
                assertNull("Expected valid synthetic targetSdkVersion (utf8=$utf8, stripped=$stripped)", synInsp.error)
                assertEquals("CinnamonBun.123456", synInsp.targetSdkCodename)

                val synTargetNumericStr = buildBinaryAndroidManifest(
                    utf8StringPool = utf8,
                    usesSdkElements = listOf(
                        null to listOf(
                            AxmlAttrSpec(
                                namespace = androidNs,
                                name = "minSdkVersion",
                                resId = 0x0101020c,
                                intValue = 28,
                                stripName = stripped
                            ),
                            AxmlAttrSpec(
                                namespace = androidNs,
                                name = "targetSdkVersion",
                                resId = 0x01010270,
                                stringValue = "37",
                                stripName = stripped
                            )
                        )
                    )
                )
                val synNumInsp = GithubReleaseUpdater.inspectBinaryAndroidManifest(synTargetNumericStr)
                assertNull(synNumInsp.error)
                assertEquals(37, synNumInsp.targetSdkVersion)
                assertNull(synNumInsp.targetSdkCodename)
            }
        }

        // Direct validateApkArchive tests for all 4 Codex Round 17 #18 P2-7 scenarios
        val apkMax33 = tempFolder.newFile("r18_p2_7_max33_${System.nanoTime()}.apk").apply {
            writeBytes(buildMinimalApkZipBytes(includeManifest = true, nativeAbis = listOf("arm64-v8a"), manifestBytes = manifestMin28Target34Max33))
        }
        val apkTargetCb = tempFolder.newFile("r18_p2_7_target_cb_${System.nanoTime()}.apk").apply {
            writeBytes(buildMinimalApkZipBytes(includeManifest = true, nativeAbis = listOf("arm64-v8a"), manifestBytes = manifestMin28TargetCinnamonBun))
        }
        val apkMinCbFp = tempFolder.newFile("r18_p2_7_min_cb_fp_${System.nanoTime()}.apk").apply {
            writeBytes(buildMinimalApkZipBytes(includeManifest = true, nativeAbis = listOf("arm64-v8a"), manifestBytes = manifestMinCinnamonBunFp))
        }
        val apkTargetCbFp = tempFolder.newFile("r18_p2_7_target_cb_fp_${System.nanoTime()}.apk").apply {
            writeBytes(buildMinimalApkZipBytes(includeManifest = true, nativeAbis = listOf("arm64-v8a"), manifestBytes = manifestMin28TargetCinnamonBunFp))
        }

        // 1. min=28, target=34, max=33 on API 34 (REL) -> ACCEPTED!
        assertNull(
            "Normal APK with min=28, target=34, max=33 MUST be accepted on API 34 REL (AOSP maxSdkVersion is APEX-only)",
            GithubReleaseUpdater.validateApkArchive(apkMax33, supportedAbis = listOf("arm64-v8a"), deviceSdkInt = 34, deviceSdkCodename = "REL")
        )

        // 2. min=28, target=CinnamonBun -> REJECTED on REL, ACCEPTED on active CinnamonBun
        val targetCbRelErr = GithubReleaseUpdater.validateApkArchive(apkTargetCb, supportedAbis = listOf("arm64-v8a"), deviceSdkInt = 36, deviceSdkCodename = "REL")
        assertNotNull("min=28, target=CinnamonBun MUST be rejected on REL", targetCbRelErr)
        assertTrue("Expected targetSdkVersion codename error, got: $targetCbRelErr", targetCbRelErr!!.contains("targetSdkVersion") && targetCbRelErr.contains("CinnamonBun"))
        assertNull(
            "min=28, target=CinnamonBun MUST be accepted on active CinnamonBun",
            GithubReleaseUpdater.validateApkArchive(apkTargetCb, supportedAbis = listOf("arm64-v8a"), deviceSdkInt = 36, deviceSdkCodename = "CinnamonBun")
        )
        assertNull(
            "min=28, target=CinnamonBun MUST be accepted when CinnamonBun is in deviceActiveCodenames",
            GithubReleaseUpdater.validateApkArchive(apkTargetCb, supportedAbis = listOf("arm64-v8a"), deviceSdkInt = 36, deviceActiveCodenames = setOf("Baklava", "CinnamonBun"))
        )

        // 3. min=CinnamonBun.123456 -> ACCEPTED on active CinnamonBun, REJECTED on REL or OtherPreview
        assertNull(
            "min=CinnamonBun.123456 MUST strip fingerprint suffix and match active CinnamonBun",
            GithubReleaseUpdater.validateApkArchive(apkMinCbFp, supportedAbis = listOf("arm64-v8a"), deviceSdkInt = 36, deviceSdkCodename = "CinnamonBun")
        )
        assertNull(
            "min=CinnamonBun.123456 MUST match when CinnamonBun is in deviceActiveCodenames",
            GithubReleaseUpdater.validateApkArchive(apkMinCbFp, supportedAbis = listOf("arm64-v8a"), deviceSdkInt = 36, deviceActiveCodenames = setOf("Baklava", "CinnamonBun"))
        )
        assertNotNull(
            "min=CinnamonBun.123456 MUST be rejected on REL",
            GithubReleaseUpdater.validateApkArchive(apkMinCbFp, supportedAbis = listOf("arm64-v8a"), deviceSdkInt = 37, deviceSdkCodename = "REL")
        )
        assertNotNull(
            "min=CinnamonBun.123456 MUST be rejected on OtherPreview",
            GithubReleaseUpdater.validateApkArchive(apkMinCbFp, supportedAbis = listOf("arm64-v8a"), deviceSdkInt = 36, deviceSdkCodename = "OtherPreview")
        )

        // 4. target=CinnamonBun.123456 -> ACCEPTED on active CinnamonBun, REJECTED on REL or OtherPreview
        assertNull(
            "target=CinnamonBun.123456 MUST strip fingerprint suffix and match active CinnamonBun",
            GithubReleaseUpdater.validateApkArchive(apkTargetCbFp, supportedAbis = listOf("arm64-v8a"), deviceSdkInt = 36, deviceSdkCodename = "CinnamonBun")
        )
        assertNotNull(
            "target=CinnamonBun.123456 MUST be rejected on REL",
            GithubReleaseUpdater.validateApkArchive(apkTargetCbFp, supportedAbis = listOf("arm64-v8a"), deviceSdkInt = 37, deviceSdkCodename = "REL")
        )
        assertNotNull(
            "target=CinnamonBun.123456 MUST be rejected on OtherPreview",
            GithubReleaseUpdater.validateApkArchive(apkTargetCbFp, supportedAbis = listOf("arm64-v8a"), deviceSdkInt = 36, deviceSdkCodename = "OtherPreview")
        )

        // End-to-end checkForUpdate + downloadUpdate fallback verification for all #18 P2-7 scenarios
        val universalCompatibleBytes = buildMinimalApkZipBytes(
            includeManifest = true,
            nativeAbis = listOf("arm64-v8a", "x86_64"),
            manifestBytes = manifestMin28Target34
        )

        data class EndToEndUsesSdkScenario(
            val label: String,
            val primaryManifestBytes: ByteArray,
            val deviceSdkInt: Int,
            val deviceCodename: String,
            val deviceActiveCodenames: Set<String>?,
            val expectFallbackToUniversal: Boolean
        )

        val e2eScenarios = listOf(
            EndToEndUsesSdkScenario(
                label = "max33_on_api34_rel_accepted",
                primaryManifestBytes = manifestMin28Target34Max33,
                deviceSdkInt = 34,
                deviceCodename = "REL",
                deviceActiveCodenames = null,
                expectFallbackToUniversal = false
            ),
            EndToEndUsesSdkScenario(
                label = "target_cinnamonbun_on_rel_fallback",
                primaryManifestBytes = manifestMin28TargetCinnamonBun,
                deviceSdkInt = 36,
                deviceCodename = "REL",
                deviceActiveCodenames = null,
                expectFallbackToUniversal = true
            ),
            EndToEndUsesSdkScenario(
                label = "target_cinnamonbun_on_active_cinnamonbun_accepted",
                primaryManifestBytes = manifestMin28TargetCinnamonBun,
                deviceSdkInt = 36,
                deviceCodename = "CinnamonBun",
                deviceActiveCodenames = setOf("Baklava", "CinnamonBun"),
                expectFallbackToUniversal = false
            ),
            EndToEndUsesSdkScenario(
                label = "min_cinnamonbun_fp_on_active_cinnamonbun_accepted",
                primaryManifestBytes = manifestMinCinnamonBunFp,
                deviceSdkInt = 36,
                deviceCodename = "CinnamonBun",
                deviceActiveCodenames = setOf("CinnamonBun"),
                expectFallbackToUniversal = false
            ),
            EndToEndUsesSdkScenario(
                label = "min_cinnamonbun_fp_on_rel_fallback",
                primaryManifestBytes = manifestMinCinnamonBunFp,
                deviceSdkInt = 37,
                deviceCodename = "REL",
                deviceActiveCodenames = null,
                expectFallbackToUniversal = true
            ),
            EndToEndUsesSdkScenario(
                label = "min_cinnamonbun_fp_on_other_preview_fallback",
                primaryManifestBytes = manifestMinCinnamonBunFp,
                deviceSdkInt = 36,
                deviceCodename = "OtherPreview",
                deviceActiveCodenames = setOf("OtherPreview"),
                expectFallbackToUniversal = true
            ),
            EndToEndUsesSdkScenario(
                label = "target_cinnamonbun_fp_on_rel_fallback",
                primaryManifestBytes = manifestMin28TargetCinnamonBunFp,
                deviceSdkInt = 37,
                deviceCodename = "REL",
                deviceActiveCodenames = null,
                expectFallbackToUniversal = true
            ),
            EndToEndUsesSdkScenario(
                label = "target_cinnamonbun_fp_on_active_cinnamonbun_accepted",
                primaryManifestBytes = manifestMin28TargetCinnamonBunFp,
                deviceSdkInt = 36,
                deviceCodename = "CinnamonBun",
                deviceActiveCodenames = setOf("CinnamonBun"),
                expectFallbackToUniversal = false
            )
        )

        for (scenario in e2eScenarios) {
            val primaryBytes = buildMinimalApkZipBytes(
                includeManifest = true,
                nativeAbis = listOf("arm64-v8a"),
                manifestBytes = scenario.primaryManifestBytes
            )
            val arm64AssetName = "PureStream-v3.0.0-arm64-v8a-release.apk"
            val universalAssetName = "PureStream-v3.0.0-universal-release.apk"
            val releaseJson = """
                {
                  "tag_name": "v3.0.0",
                  "name": "PureStream v3.0.0",
                  "draft": false,
                  "prerelease": false,
                  "assets": [
                    {
                      "id": 1001,
                      "name": "$arm64AssetName",
                      "size": ${primaryBytes.size},
                      "browser_download_url": "https://cdn.example.com/$arm64AssetName"
                    },
                    {
                      "id": 1002,
                      "name": "$universalAssetName",
                      "size": ${universalCompatibleBytes.size},
                      "browser_download_url": "https://cdn.example.com/$universalAssetName"
                    }
                  ]
                }
            """.trimIndent()

            val requestedDownloads = ArrayList<String>()
            val client = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    val url = chain.request().url.toString()
                    when {
                        url.endsWith("/releases/latest") -> Response.Builder()
                            .request(chain.request())
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .body(releaseJson.toResponseBody("application/json".toMediaType()))
                            .build()

                        url.endsWith(arm64AssetName) -> {
                            requestedDownloads.add(arm64AssetName)
                            Response.Builder()
                                .request(chain.request())
                                .protocol(Protocol.HTTP_1_1)
                                .code(200)
                                .message("OK")
                                .body(primaryBytes.toResponseBody("application/vnd.android.package-archive".toMediaType()))
                                .build()
                        }

                        url.endsWith(universalAssetName) -> {
                            requestedDownloads.add(universalAssetName)
                            Response.Builder()
                                .request(chain.request())
                                .protocol(Protocol.HTTP_1_1)
                                .code(200)
                                .message("OK")
                                .body(universalCompatibleBytes.toResponseBody("application/vnd.android.package-archive".toMediaType()))
                                .build()
                        }

                        else -> error("Unexpected URL: $url")
                    }
                }
                .build()

            val cacheDir = tempFolder.newFolder("codex_r17_18_p2_7_${scenario.label}_${System.nanoTime()}")
            val updater = GithubReleaseUpdater(
                context = TestCacheContext(cacheDir),
                httpClient = client,
                currentVersionName = "1.0.0",
                apiBaseUrl = "https://api.github.com",
                supportedAbisProvider = { listOf("arm64-v8a") },
                deviceSdkIntProvider = { scenario.deviceSdkInt },
                deviceSdkCodenameProvider = { scenario.deviceCodename },
                deviceActiveCodenamesProvider = scenario.deviceActiveCodenames?.let { set -> { set } }
            )

            val info = updater.checkForUpdate(owner = "o", repo = "r").getOrThrow()
            assertEquals(arm64AssetName, info.apkAssetName)
            val dlRes = updater.downloadUpdate(info)
            assertTrue("Expected downloadUpdate to succeed (${scenario.label}): ${dlRes.exceptionOrNull()}", dlRes.isSuccess)
            val ready = updater.state.value as UpdateDownloadState.ReadyToInstall
            if (scenario.expectFallbackToUniversal) {
                assertEquals(
                    "Scenario ${scenario.label} MUST reject incompatible ARM64 and fall back to universal",
                    listOf(arm64AssetName, universalAssetName),
                    requestedDownloads
                )
                assertEquals(universalAssetName, ready.info.apkAssetName)
                assertEquals(File(cacheDir, "updates/$universalAssetName"), ready.apkFile)
                assertFalse(File(cacheDir, "updates/$arm64AssetName").exists())
            } else {
                assertEquals(
                    "Scenario ${scenario.label} MUST accept compatible ARM64 directly without fallback",
                    listOf(arm64AssetName),
                    requestedDownloads
                )
                assertEquals(arm64AssetName, ready.info.apkAssetName)
                assertEquals(File(cacheDir, "updates/$arm64AssetName"), ready.apkFile)
                assertFalse(File(cacheDir, "updates/$universalAssetName").exists())
            }
        }
    }

    @Test
    fun `validateApkArchive and downloadUpdate enforce Android 14 and 15 minimum numeric targetSdkVersion install floor`() = runBlocking {
        // Exact Codex Round 18 Finding #18 P2-7 Repro against real host SDK 37 aapt2:
        // - Android 14 (API 34) blocks normal install of APKs with targetSdkVersion < 23
        //   (INSTALL_FAILED_DEPRECATED_SDK_VERSION).
        // - Android 15+ (API 35, 36, 37) blocks normal install of APKs with targetSdkVersion < 24.
        // - When android:targetSdkVersion is omitted (or 0), effective targetSdkVersion defaults
        //   to minSdkVersion (or 1 when <uses-sdk> is absent).
        assertEquals(1, GithubReleaseUpdater.minimumInstallableTargetSdk(28))
        assertEquals(1, GithubReleaseUpdater.minimumInstallableTargetSdk(33))
        assertEquals(23, GithubReleaseUpdater.minimumInstallableTargetSdk(34))
        assertEquals(24, GithubReleaseUpdater.minimumInstallableTargetSdk(35))
        assertEquals(24, GithubReleaseUpdater.minimumInstallableTargetSdk(36))
        assertEquals(24, GithubReleaseUpdater.minimumInstallableTargetSdk(37))

        val aapt2Tools = findHostAapt2AndAndroidJar()
        assertNotNull("Expected host Android SDK aapt2 and android.jar for real SDK 37 manifest verification", aapt2Tools)
        val (aapt2, androidJar) = aapt2Tools!!
        val aaptDir = tempFolder.newFolder("codex_r18_18_p2_7_aapt2_${System.nanoTime()}")

        fun compileManifestWithAapt2(name: String, xml: String): ByteArray {
            val outApk = File(aaptDir, "$name.apk")
            compileRealApkWithAapt2(
                aapt2 = aapt2,
                androidJar = androidJar,
                manifestXml = xml,
                outputApk = outApk,
                minSdkVersion = null,
                targetSdkVersion = null
            )
            return ZipFile(outApk).use { zip ->
                val entry = zip.getEntry("AndroidManifest.xml")
                    ?: error("Missing AndroidManifest.xml in aapt2 output $outApk")
                zip.getInputStream(entry).use { it.readBytes() }
            }
        }

        val manifestMin21Target22 = compileManifestWithAapt2(
            "min21_target22",
            """
            <?xml version="1.0" encoding="utf-8"?>
            <manifest xmlns:android="http://schemas.android.com/apk/res/android"
                package="io.github.kasuganobot.stream"
                android:versionCode="31"
                android:versionName="3.1.0">
                <uses-sdk android:minSdkVersion="21" android:targetSdkVersion="22" />
                <application android:label="PureStream" />
            </manifest>
            """.trimIndent()
        )
        val manifestMin21Target23 = compileManifestWithAapt2(
            "min21_target23",
            """
            <?xml version="1.0" encoding="utf-8"?>
            <manifest xmlns:android="http://schemas.android.com/apk/res/android"
                package="io.github.kasuganobot.stream"
                android:versionCode="31"
                android:versionName="3.1.0">
                <uses-sdk android:minSdkVersion="21" android:targetSdkVersion="23" />
                <application android:label="PureStream" />
            </manifest>
            """.trimIndent()
        )
        val manifestMin21Target24 = compileManifestWithAapt2(
            "min21_target24",
            """
            <?xml version="1.0" encoding="utf-8"?>
            <manifest xmlns:android="http://schemas.android.com/apk/res/android"
                package="io.github.kasuganobot.stream"
                android:versionCode="31"
                android:versionName="3.1.0">
                <uses-sdk android:minSdkVersion="21" android:targetSdkVersion="24" />
                <application android:label="PureStream" />
            </manifest>
            """.trimIndent()
        )
        val manifestMin21OmittedTarget = compileManifestWithAapt2(
            "min21_omitted_target",
            """
            <?xml version="1.0" encoding="utf-8"?>
            <manifest xmlns:android="http://schemas.android.com/apk/res/android"
                package="io.github.kasuganobot.stream"
                android:versionCode="31"
                android:versionName="3.1.0">
                <uses-sdk android:minSdkVersion="21" />
                <application android:label="PureStream" />
            </manifest>
            """.trimIndent()
        )
        val manifestMin24OmittedTarget = compileManifestWithAapt2(
            "min24_omitted_target",
            """
            <?xml version="1.0" encoding="utf-8"?>
            <manifest xmlns:android="http://schemas.android.com/apk/res/android"
                package="io.github.kasuganobot.stream"
                android:versionCode="31"
                android:versionName="3.1.0">
                <uses-sdk android:minSdkVersion="24" />
                <application android:label="PureStream" />
            </manifest>
            """.trimIndent()
        )
        val manifestNoUsesSdk = compileManifestWithAapt2(
            "no_uses_sdk",
            """
            <?xml version="1.0" encoding="utf-8"?>
            <manifest xmlns:android="http://schemas.android.com/apk/res/android"
                package="io.github.kasuganobot.stream"
                android:versionCode="31"
                android:versionName="3.1.0">
                <application android:label="PureStream" />
            </manifest>
            """.trimIndent()
        )
        val manifestUniversalMin28Target34 = compileManifestWithAapt2(
            "universal_min28_target34",
            """
            <?xml version="1.0" encoding="utf-8"?>
            <manifest xmlns:android="http://schemas.android.com/apk/res/android"
                package="io.github.kasuganobot.stream"
                android:versionCode="31"
                android:versionName="3.1.0">
                <uses-sdk android:minSdkVersion="28" android:targetSdkVersion="34" />
                <application android:label="PureStream" />
            </manifest>
            """.trimIndent()
        )

        // Direct BinaryManifestInspection checks (including effectiveTargetSdkVersion fallback)
        val inspT22 = GithubReleaseUpdater.inspectBinaryAndroidManifest(manifestMin21Target22)
        assertNull(inspT22.error)
        assertEquals(21, inspT22.minSdkVersion)
        assertEquals(22, inspT22.targetSdkVersion)
        assertEquals(22, inspT22.effectiveTargetSdkVersion)

        val inspOmit21 = GithubReleaseUpdater.inspectBinaryAndroidManifest(manifestMin21OmittedTarget)
        assertNull(inspOmit21.error)
        assertEquals(21, inspOmit21.minSdkVersion)
        assertNull(inspOmit21.targetSdkVersion)
        assertEquals(21, inspOmit21.effectiveTargetSdkVersion)

        val inspOmit24 = GithubReleaseUpdater.inspectBinaryAndroidManifest(manifestMin24OmittedTarget)
        assertNull(inspOmit24.error)
        assertEquals(24, inspOmit24.minSdkVersion)
        assertNull(inspOmit24.targetSdkVersion)
        assertEquals(24, inspOmit24.effectiveTargetSdkVersion)

        val inspNoUsesSdk = GithubReleaseUpdater.inspectBinaryAndroidManifest(manifestNoUsesSdk)
        assertNull(inspNoUsesSdk.error)
        assertEquals(1, inspNoUsesSdk.minSdkVersion)
        assertNull(inspNoUsesSdk.targetSdkVersion)
        assertEquals(1, inspNoUsesSdk.effectiveTargetSdkVersion)

        // Synthetic AXML with explicit targetSdkVersion=0 preserves explicit 0 (does NOT fall back to minSdkVersion=21)
        val androidNs = "http://schemas.android.com/apk/res/android"
        val manifestTargetZero = buildBinaryAndroidManifest(
            usesSdkElements = listOf(
                null to listOf(
                    AxmlAttrSpec(namespace = androidNs, name = "minSdkVersion", resId = 0x0101020c, intValue = 21),
                    AxmlAttrSpec(namespace = androidNs, name = "targetSdkVersion", resId = 0x01010270, intValue = 0)
                )
            )
        )
        val inspZero = GithubReleaseUpdater.inspectBinaryAndroidManifest(manifestTargetZero)
        assertNull(inspZero.error)
        assertEquals(0, inspZero.targetSdkVersion)
        assertEquals(0, inspZero.effectiveTargetSdkVersion)

        // Direct validateApkArchive boundary assertions
        fun writeTempApk(prefix: String, manifest: ByteArray): File =
            tempFolder.newFile("${prefix}_${System.nanoTime()}.apk").apply {
                writeBytes(buildMinimalApkZipBytes(includeManifest = true, nativeAbis = listOf("arm64-v8a"), manifestBytes = manifest))
            }

        val apkT22 = writeTempApk("r19_t22", manifestMin21Target22)
        val apkT23 = writeTempApk("r19_t23", manifestMin21Target23)
        val apkT24 = writeTempApk("r19_t24", manifestMin21Target24)
        val apkOmit21 = writeTempApk("r19_omit21", manifestMin21OmittedTarget)
        val apkOmit24 = writeTempApk("r19_omit24", manifestMin24OmittedTarget)
        val apkNoUsesSdk = writeTempApk("r19_nousessdk", manifestNoUsesSdk)
        val apkTargetZero = writeTempApk("r19_tzero", manifestTargetZero)

        // target=22: accepted on API 33, rejected on API 34 & API 35
        assertNull("target=22 MUST be accepted on API 33", GithubReleaseUpdater.validateApkArchive(apkT22, supportedAbis = listOf("arm64-v8a"), deviceSdkInt = 33))
        val errT22Api34 = GithubReleaseUpdater.validateApkArchive(apkT22, supportedAbis = listOf("arm64-v8a"), deviceSdkInt = 34)
        assertNotNull("target=22 MUST be rejected on API 34", errT22Api34)
        assertTrue("Expected targetSdkVersion=22 / API 34 / API 23 error, got: $errT22Api34", errT22Api34!!.contains("targetSdkVersion=22") && errT22Api34.contains("API 34") && errT22Api34.contains("API 23"))
        assertNotNull("target=22 MUST be rejected on API 35", GithubReleaseUpdater.validateApkArchive(apkT22, supportedAbis = listOf("arm64-v8a"), deviceSdkInt = 35))

        // target=23: accepted on API 34, rejected on API 35 & API 36
        assertNull("target=23 MUST be accepted on API 34", GithubReleaseUpdater.validateApkArchive(apkT23, supportedAbis = listOf("arm64-v8a"), deviceSdkInt = 34))
        val errT23Api35 = GithubReleaseUpdater.validateApkArchive(apkT23, supportedAbis = listOf("arm64-v8a"), deviceSdkInt = 35)
        assertNotNull("target=23 MUST be rejected on API 35", errT23Api35)
        assertTrue("Expected targetSdkVersion=23 / API 35 / API 24 error, got: $errT23Api35", errT23Api35!!.contains("targetSdkVersion=23") && errT23Api35.contains("API 35") && errT23Api35.contains("API 24"))
        assertNotNull("target=23 MUST be rejected on API 36", GithubReleaseUpdater.validateApkArchive(apkT23, supportedAbis = listOf("arm64-v8a"), deviceSdkInt = 36))

        // target=24: accepted on API 34, API 35, API 36
        assertNull("target=24 MUST be accepted on API 34", GithubReleaseUpdater.validateApkArchive(apkT24, supportedAbis = listOf("arm64-v8a"), deviceSdkInt = 34))
        assertNull("target=24 MUST be accepted on API 35", GithubReleaseUpdater.validateApkArchive(apkT24, supportedAbis = listOf("arm64-v8a"), deviceSdkInt = 35))
        assertNull("target=24 MUST be accepted on API 36", GithubReleaseUpdater.validateApkArchive(apkT24, supportedAbis = listOf("arm64-v8a"), deviceSdkInt = 36))

        // Omitted targetSdkVersion: min=21 rejected on API 34; min=24 accepted on API 35; no uses-sdk rejected on API 34; target=0 rejected on API 34
        val errOmit21 = GithubReleaseUpdater.validateApkArchive(apkOmit21, supportedAbis = listOf("arm64-v8a"), deviceSdkInt = 34)
        assertNotNull("min=21 with omitted targetSdkVersion (effective=21) MUST be rejected on API 34", errOmit21)
        assertTrue("Expected targetSdkVersion=21 error, got: $errOmit21", errOmit21!!.contains("targetSdkVersion=21"))
        assertNull("min=24 with omitted targetSdkVersion (effective=24) MUST be accepted on API 35", GithubReleaseUpdater.validateApkArchive(apkOmit24, supportedAbis = listOf("arm64-v8a"), deviceSdkInt = 35))
        assertNotNull("APK omitting <uses-sdk> (effective target=1) MUST be rejected on API 34", GithubReleaseUpdater.validateApkArchive(apkNoUsesSdk, supportedAbis = listOf("arm64-v8a"), deviceSdkInt = 34))
        assertNotNull("APK with explicit targetSdkVersion=0 and minSdk=21 (effective=0) MUST be rejected on API 34", GithubReleaseUpdater.validateApkArchive(apkTargetZero, supportedAbis = listOf("arm64-v8a"), deviceSdkInt = 34))

        // End-to-end checkForUpdate + downloadUpdate fallback matrix across all required scenarios!
        val universalBytes = buildMinimalApkZipBytes(
            includeManifest = true,
            nativeAbis = listOf("arm64-v8a", "x86_64"),
            manifestBytes = manifestUniversalMin28Target34
        )

        data class TargetFloorScenario(
            val label: String,
            val primaryManifestBytes: ByteArray,
            val deviceSdkInt: Int,
            val expectFallbackToUniversal: Boolean
        )

        val scenarios = listOf(
            TargetFloorScenario("target22_on_api34_fallback", manifestMin21Target22, 34, expectFallbackToUniversal = true),
            TargetFloorScenario("target22_on_api33_accepted", manifestMin21Target22, 33, expectFallbackToUniversal = false),
            TargetFloorScenario("target23_on_api34_accepted", manifestMin21Target23, 34, expectFallbackToUniversal = false),
            TargetFloorScenario("target23_on_api35_fallback", manifestMin21Target23, 35, expectFallbackToUniversal = true),
            TargetFloorScenario("target23_on_api36_fallback", manifestMin21Target23, 36, expectFallbackToUniversal = true),
            TargetFloorScenario("omitted_target_min21_on_api34_fallback", manifestMin21OmittedTarget, 34, expectFallbackToUniversal = true),
            TargetFloorScenario("omitted_target_min24_on_api35_accepted", manifestMin24OmittedTarget, 35, expectFallbackToUniversal = false),
            TargetFloorScenario("target24_on_api35_accepted", manifestMin21Target24, 35, expectFallbackToUniversal = false),
            TargetFloorScenario("target24_on_api36_accepted", manifestMin21Target24, 36, expectFallbackToUniversal = false)
        )

        for (scenario in scenarios) {
            val primaryBytes = buildMinimalApkZipBytes(
                includeManifest = true,
                nativeAbis = listOf("arm64-v8a"),
                manifestBytes = scenario.primaryManifestBytes
            )
            val arm64AssetName = "PureStream-v3.1.0-arm64-v8a-release.apk"
            val universalAssetName = "PureStream-v3.1.0-universal-release.apk"
            val releaseJson = """
                {
                  "tag_name": "v3.1.0",
                  "name": "PureStream v3.1.0",
                  "draft": false,
                  "prerelease": false,
                  "assets": [
                    {
                      "id": 1101,
                      "name": "$arm64AssetName",
                      "size": ${primaryBytes.size},
                      "browser_download_url": "https://cdn.example.com/$arm64AssetName"
                    },
                    {
                      "id": 1102,
                      "name": "$universalAssetName",
                      "size": ${universalBytes.size},
                      "browser_download_url": "https://cdn.example.com/$universalAssetName"
                    }
                  ]
                }
            """.trimIndent()

            val requestedDownloads = ArrayList<String>()
            val client = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    val url = chain.request().url.toString()
                    when {
                        url.endsWith("/releases/latest") -> Response.Builder()
                            .request(chain.request())
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .body(releaseJson.toResponseBody("application/json".toMediaType()))
                            .build()

                        url.endsWith(arm64AssetName) -> {
                            requestedDownloads.add(arm64AssetName)
                            Response.Builder()
                                .request(chain.request())
                                .protocol(Protocol.HTTP_1_1)
                                .code(200)
                                .message("OK")
                                .body(primaryBytes.toResponseBody("application/vnd.android.package-archive".toMediaType()))
                                .build()
                        }

                        url.endsWith(universalAssetName) -> {
                            requestedDownloads.add(universalAssetName)
                            Response.Builder()
                                .request(chain.request())
                                .protocol(Protocol.HTTP_1_1)
                                .code(200)
                                .message("OK")
                                .body(universalBytes.toResponseBody("application/vnd.android.package-archive".toMediaType()))
                                .build()
                        }

                        else -> error("Unexpected URL: $url")
                    }
                }
                .build()

            val cacheDir = tempFolder.newFolder("codex_r18_18_p2_7_${scenario.label}_${System.nanoTime()}")
            val updater = GithubReleaseUpdater(
                context = TestCacheContext(cacheDir),
                httpClient = client,
                currentVersionName = "1.0.0",
                apiBaseUrl = "https://api.github.com",
                supportedAbisProvider = { listOf("arm64-v8a") },
                deviceSdkIntProvider = { scenario.deviceSdkInt },
                deviceSdkCodenameProvider = { "REL" }
            )

            val info = updater.checkForUpdate(owner = "o", repo = "r").getOrThrow()
            assertEquals(arm64AssetName, info.apkAssetName)
            assertEquals(listOf(universalAssetName), info.fallbackApkCandidates.map { it.apkAssetName })

            val dlRes = updater.downloadUpdate(info)
            assertTrue("Expected downloadUpdate to succeed (${scenario.label}): ${dlRes.exceptionOrNull()}", dlRes.isSuccess)
            val ready = updater.state.value as UpdateDownloadState.ReadyToInstall
            if (scenario.expectFallbackToUniversal) {
                assertEquals(
                    "Scenario ${scenario.label} MUST reject deprecated-targetSdk ARM64 and fall back to universal",
                    listOf(arm64AssetName, universalAssetName),
                    requestedDownloads
                )
                assertEquals(universalAssetName, ready.info.apkAssetName)
                assertEquals(File(cacheDir, "updates/$universalAssetName"), ready.apkFile)
                assertFalse(File(cacheDir, "updates/$arm64AssetName").exists())
            } else {
                assertEquals(
                    "Scenario ${scenario.label} MUST accept compatible ARM64 directly without fallback",
                    listOf(arm64AssetName),
                    requestedDownloads
                )
                assertEquals(arm64AssetName, ready.info.apkAssetName)
                assertEquals(File(cacheDir, "updates/$arm64AssetName"), ready.apkFile)
                assertFalse(File(cacheDir, "updates/$universalAssetName").exists())
            }
        }
    }

    @Test
    fun `validateApkArchive and downloadUpdate preserve explicit zero and negative targetSdkVersion from real aapt2 manifests`() = runBlocking {
        // Exact Codex Round 19 Finding #18 P2-9 Repro against real host SDK 37 aapt2:
        // Real `aapt2 link` preserves explicit `android:targetSdkVersion="0"` and
        // `android:targetSdkVersion="-1"` in binary AXML, and AOSP `ParsingPackageUtils`
        // (`sa.getInt(..., minSdkVersion)`) only falls back to `minSdkVersion` when the
        // attribute is genuinely ABSENT — explicit `0` and `-1` are preserved and fail the
        // Android 14 (>= 23) / Android 15+ (>= 24) install floor!
        val aapt2Tools = findHostAapt2AndAndroidJar()
        assertNotNull("Expected host Android SDK aapt2 and android.jar for real SDK 37 manifest verification", aapt2Tools)
        val (aapt2, androidJar) = aapt2Tools!!
        val aaptDir = tempFolder.newFolder("codex_r19_18_p2_9_aapt2_${System.nanoTime()}")

        fun compileManifestWithAapt2(name: String, xml: String): ByteArray {
            val outApk = File(aaptDir, "$name.apk")
            compileRealApkWithAapt2(
                aapt2 = aapt2,
                androidJar = androidJar,
                manifestXml = xml,
                outputApk = outApk,
                minSdkVersion = null,
                targetSdkVersion = null
            )
            return ZipFile(outApk).use { zip ->
                val entry = zip.getEntry("AndroidManifest.xml")
                    ?: error("Missing AndroidManifest.xml in aapt2 output $outApk")
                zip.getInputStream(entry).use { it.readBytes() }
            }
        }

        val manifestMin28Target0 = compileManifestWithAapt2(
            "min28_target0",
            """
            <?xml version="1.0" encoding="utf-8"?>
            <manifest xmlns:android="http://schemas.android.com/apk/res/android"
                package="io.github.kasuganobot.stream"
                android:versionCode="32"
                android:versionName="3.2.0">
                <uses-sdk android:minSdkVersion="28" android:targetSdkVersion="0" />
                <application android:label="PureStream" />
            </manifest>
            """.trimIndent()
        )
        val manifestMin28TargetNeg1 = compileManifestWithAapt2(
            "min28_target_neg1",
            """
            <?xml version="1.0" encoding="utf-8"?>
            <manifest xmlns:android="http://schemas.android.com/apk/res/android"
                package="io.github.kasuganobot.stream"
                android:versionCode="32"
                android:versionName="3.2.0">
                <uses-sdk android:minSdkVersion="28" android:targetSdkVersion="-1" />
                <application android:label="PureStream" />
            </manifest>
            """.trimIndent()
        )
        val manifestMin28OmittedTarget = compileManifestWithAapt2(
            "min28_omitted_target",
            """
            <?xml version="1.0" encoding="utf-8"?>
            <manifest xmlns:android="http://schemas.android.com/apk/res/android"
                package="io.github.kasuganobot.stream"
                android:versionCode="32"
                android:versionName="3.2.0">
                <uses-sdk android:minSdkVersion="28" />
                <application android:label="PureStream" />
            </manifest>
            """.trimIndent()
        )
        val manifestUniversalMin28Target34 = compileManifestWithAapt2(
            "universal_min28_target34",
            """
            <?xml version="1.0" encoding="utf-8"?>
            <manifest xmlns:android="http://schemas.android.com/apk/res/android"
                package="io.github.kasuganobot.stream"
                android:versionCode="32"
                android:versionName="3.2.0">
                <uses-sdk android:minSdkVersion="28" android:targetSdkVersion="34" />
                <application android:label="PureStream" />
            </manifest>
            """.trimIndent()
        )

        // 1. Direct BinaryManifestInspection verification on real aapt2 binary AXML
        val inspZero = GithubReleaseUpdater.inspectBinaryAndroidManifest(manifestMin28Target0)
        assertNull("Real aapt2 targetSdkVersion=0 manifest should parse cleanly", inspZero.error)
        assertEquals(28, inspZero.minSdkVersion)
        assertEquals("Explicit targetSdkVersion=0 MUST be preserved (not null)", 0, inspZero.targetSdkVersion)
        assertEquals("effectiveTargetSdkVersion MUST stay 0 (not inherit minSdkVersion=28)", 0, inspZero.effectiveTargetSdkVersion)

        val inspNeg1 = GithubReleaseUpdater.inspectBinaryAndroidManifest(manifestMin28TargetNeg1)
        assertNull("Real aapt2 targetSdkVersion=-1 manifest should parse cleanly", inspNeg1.error)
        assertEquals(28, inspNeg1.minSdkVersion)
        assertEquals("Explicit targetSdkVersion=-1 MUST be preserved (not null)", -1, inspNeg1.targetSdkVersion)
        assertEquals("effectiveTargetSdkVersion MUST stay -1 (not inherit minSdkVersion=28)", -1, inspNeg1.effectiveTargetSdkVersion)

        val inspOmitted = GithubReleaseUpdater.inspectBinaryAndroidManifest(manifestMin28OmittedTarget)
        assertNull("Real aapt2 omitted targetSdkVersion manifest should parse cleanly", inspOmitted.error)
        assertEquals(28, inspOmitted.minSdkVersion)
        assertNull("Omitted targetSdkVersion MUST remain null", inspOmitted.targetSdkVersion)
        assertEquals("Omitted targetSdkVersion MUST inherit minSdkVersion=28", 28, inspOmitted.effectiveTargetSdkVersion)

        // 2. Synthetic AXML string-encoded signed integers ("0", "-1") across UTF-8 / UTF-16LE / stripped resId-only
        val androidNs = "http://schemas.android.com/apk/res/android"
        for (utf8 in listOf(false, true)) {
            for (stripped in listOf(false, true)) {
                for (expected in listOf(0, -1)) {
                    val synManifest = buildBinaryAndroidManifest(
                        utf8StringPool = utf8,
                        usesSdkElements = listOf(
                            null to listOf(
                                AxmlAttrSpec(
                                    namespace = androidNs,
                                    name = "minSdkVersion",
                                    resId = 0x0101020c,
                                    intValue = 28,
                                    stripName = stripped
                                ),
                                AxmlAttrSpec(
                                    namespace = androidNs,
                                    name = "targetSdkVersion",
                                    resId = 0x01010270,
                                    stringValue = expected.toString(),
                                    stripName = stripped
                                )
                            )
                        )
                    )
                    val synInsp = GithubReleaseUpdater.inspectBinaryAndroidManifest(synManifest)
                    assertNull("Expected valid synthetic string targetSdkVersion=$expected (utf8=$utf8, stripped=$stripped)", synInsp.error)
                    assertEquals(expected, synInsp.targetSdkVersion)
                    assertEquals(expected, synInsp.effectiveTargetSdkVersion)
                    assertNull("Signed numeric string '$expected' MUST NOT be treated as preview codename", synInsp.targetSdkCodename)
                }
            }
        }

        // 3. Direct validateApkArchive verification on API 34 & API 35
        fun writeTempApk(prefix: String, manifest: ByteArray): File =
            tempFolder.newFile("${prefix}_${System.nanoTime()}.apk").apply {
                writeBytes(buildMinimalApkZipBytes(includeManifest = true, nativeAbis = listOf("arm64-v8a"), manifestBytes = manifest))
            }

        val apkTarget0 = writeTempApk("r20_p2_9_t0", manifestMin28Target0)
        val apkTargetNeg1 = writeTempApk("r20_p2_9_tneg1", manifestMin28TargetNeg1)
        val apkOmitted = writeTempApk("r20_p2_9_omitted", manifestMin28OmittedTarget)

        for (api in listOf(34, 35)) {
            val err0 = GithubReleaseUpdater.validateApkArchive(apkTarget0, supportedAbis = listOf("arm64-v8a"), deviceSdkInt = api)
            assertNotNull("CRITICAL P2-9: Explicit targetSdkVersion=0 (minSdk=28) MUST be rejected on API $api", err0)
            assertTrue("Expected targetSdkVersion=0 error on API $api, got: $err0", err0!!.contains("targetSdkVersion=0"))

            val errNeg1 = GithubReleaseUpdater.validateApkArchive(apkTargetNeg1, supportedAbis = listOf("arm64-v8a"), deviceSdkInt = api)
            assertNotNull("CRITICAL P2-9: Explicit targetSdkVersion=-1 (minSdk=28) MUST be rejected on API $api", errNeg1)
            assertTrue("Expected targetSdkVersion=-1 error on API $api, got: $errNeg1", errNeg1!!.contains("targetSdkVersion=-1"))

            assertNull(
                "Control P2-9: Omitted targetSdkVersion (minSdk=28 -> effective=28) MUST be accepted on API $api",
                GithubReleaseUpdater.validateApkArchive(apkOmitted, supportedAbis = listOf("arm64-v8a"), deviceSdkInt = api)
            )
        }

        // 4. End-to-end checkForUpdate + downloadUpdate fallback verification on API 34 & API 35
        val universalBytes = buildMinimalApkZipBytes(
            includeManifest = true,
            nativeAbis = listOf("arm64-v8a", "x86_64"),
            manifestBytes = manifestUniversalMin28Target34
        )

        data class NonPositiveTargetScenario(
            val label: String,
            val primaryManifestBytes: ByteArray,
            val deviceSdkInt: Int,
            val expectFallbackToUniversal: Boolean
        )

        val scenarios = listOf(
            NonPositiveTargetScenario("target0_api34_fallback", manifestMin28Target0, 34, expectFallbackToUniversal = true),
            NonPositiveTargetScenario("target0_api35_fallback", manifestMin28Target0, 35, expectFallbackToUniversal = true),
            NonPositiveTargetScenario("target_neg1_api34_fallback", manifestMin28TargetNeg1, 34, expectFallbackToUniversal = true),
            NonPositiveTargetScenario("target_neg1_api35_fallback", manifestMin28TargetNeg1, 35, expectFallbackToUniversal = true),
            NonPositiveTargetScenario("omitted_min28_api34_accepted", manifestMin28OmittedTarget, 34, expectFallbackToUniversal = false),
            NonPositiveTargetScenario("omitted_min28_api35_accepted", manifestMin28OmittedTarget, 35, expectFallbackToUniversal = false)
        )

        for (scenario in scenarios) {
            val primaryBytes = buildMinimalApkZipBytes(
                includeManifest = true,
                nativeAbis = listOf("arm64-v8a"),
                manifestBytes = scenario.primaryManifestBytes
            )
            val arm64AssetName = "PureStream-v3.2.0-arm64-v8a-release.apk"
            val universalAssetName = "PureStream-v3.2.0-universal-release.apk"
            val releaseJson = """
                {
                  "tag_name": "v3.2.0",
                  "name": "PureStream v3.2.0",
                  "draft": false,
                  "prerelease": false,
                  "assets": [
                    {
                      "id": 1201,
                      "name": "$arm64AssetName",
                      "size": ${primaryBytes.size},
                      "browser_download_url": "https://cdn.example.com/$arm64AssetName"
                    },
                    {
                      "id": 1202,
                      "name": "$universalAssetName",
                      "size": ${universalBytes.size},
                      "browser_download_url": "https://cdn.example.com/$universalAssetName"
                    }
                  ]
                }
            """.trimIndent()

            val requestedDownloads = ArrayList<String>()
            val client = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    val url = chain.request().url.toString()
                    when {
                        url.endsWith("/releases/latest") -> Response.Builder()
                            .request(chain.request())
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .body(releaseJson.toResponseBody("application/json".toMediaType()))
                            .build()

                        url.endsWith(arm64AssetName) -> {
                            requestedDownloads.add(arm64AssetName)
                            Response.Builder()
                                .request(chain.request())
                                .protocol(Protocol.HTTP_1_1)
                                .code(200)
                                .message("OK")
                                .body(primaryBytes.toResponseBody("application/vnd.android.package-archive".toMediaType()))
                                .build()
                        }

                        url.endsWith(universalAssetName) -> {
                            requestedDownloads.add(universalAssetName)
                            Response.Builder()
                                .request(chain.request())
                                .protocol(Protocol.HTTP_1_1)
                                .code(200)
                                .message("OK")
                                .body(universalBytes.toResponseBody("application/vnd.android.package-archive".toMediaType()))
                                .build()
                        }

                        else -> error("Unexpected URL: $url")
                    }
                }
                .build()

            val cacheDir = tempFolder.newFolder("codex_r19_18_p2_9_${scenario.label}_${System.nanoTime()}")
            val updater = GithubReleaseUpdater(
                context = TestCacheContext(cacheDir),
                httpClient = client,
                currentVersionName = "1.0.0",
                apiBaseUrl = "https://api.github.com",
                supportedAbisProvider = { listOf("arm64-v8a") },
                deviceSdkIntProvider = { scenario.deviceSdkInt },
                deviceSdkCodenameProvider = { "REL" }
            )

            val info = updater.checkForUpdate(owner = "o", repo = "r").getOrThrow()
            assertEquals(arm64AssetName, info.apkAssetName)
            assertEquals(listOf(universalAssetName), info.fallbackApkCandidates.map { it.apkAssetName })

            val dlRes = updater.downloadUpdate(info)
            assertTrue("Expected downloadUpdate to succeed (${scenario.label}): ${dlRes.exceptionOrNull()}", dlRes.isSuccess)
            val ready = updater.state.value as UpdateDownloadState.ReadyToInstall
            if (scenario.expectFallbackToUniversal) {
                assertEquals(
                    "CRITICAL P2-9 (${scenario.label}): MUST reject explicit non-positive targetSdkVersion ARM64 and fall back cleanly to universal",
                    listOf(arm64AssetName, universalAssetName),
                    requestedDownloads
                )
                assertEquals(universalAssetName, ready.info.apkAssetName)
                assertEquals(File(cacheDir, "updates/$universalAssetName"), ready.apkFile)
                assertFalse(File(cacheDir, "updates/$arm64AssetName").exists())
            } else {
                assertEquals(
                    "Control P2-9 (${scenario.label}): Omitted targetSdkVersion with minSdk=28 MUST accept ARM64 directly",
                    listOf(arm64AssetName),
                    requestedDownloads
                )
                assertEquals(arm64AssetName, ready.info.apkAssetName)
                assertEquals(File(cacheDir, "updates/$arm64AssetName"), ready.apkFile)
                assertFalse(File(cacheDir, "updates/$universalAssetName").exists())
            }
        }
    }

    @Test
    fun `validateApkArchive and downloadUpdate enforce uses-sdk extension-sdk versions from real aapt2 manifests and synthetic controls`() = runBlocking {
        // Exact Codex Round 20 Finding #18 P2-9 Repro against real host SDK 37 aapt2:
        // Real SDK 37 `aapt2 link` APK has minSdk=28, targetSdk=34, AND
        // `<uses-sdk><extension-sdk android:sdkVersion="30" android:minExtensionVersion="1000"/></uses-sdk>`.
        // On API 34 (without extension >= 1000) or API 29 (< 30, where SdkExtensions does not exist),
        // `validateApkArchive` / `downloadUpdate` MUST reject ARM64 and fall back cleanly to universal!
        val aapt2Tools = findHostAapt2AndAndroidJar()
        assertNotNull("Expected host Android SDK aapt2 and android.jar for real SDK 37 manifest verification", aapt2Tools)
        val (aapt2, androidJar) = aapt2Tools!!
        val aaptDir = tempFolder.newFolder("codex_r20_18_p2_9_aapt2_${System.nanoTime()}")

        fun compileManifestWithAapt2(name: String, xml: String): ByteArray {
            val outApk = File(aaptDir, "$name.apk")
            compileRealApkWithAapt2(
                aapt2 = aapt2,
                androidJar = androidJar,
                manifestXml = xml,
                outputApk = outApk,
                minSdkVersion = null,
                targetSdkVersion = null
            )
            return ZipFile(outApk).use { zip ->
                val entry = zip.getEntry("AndroidManifest.xml")
                    ?: error("Missing AndroidManifest.xml in aapt2 output $outApk")
                zip.getInputStream(entry).use { it.readBytes() }
            }
        }

        val manifestExt30Min1000 = compileManifestWithAapt2(
            "ext_30_1000",
            """
            <?xml version="1.0" encoding="utf-8"?>
            <manifest xmlns:android="http://schemas.android.com/apk/res/android"
                package="io.github.kasuganobot.stream"
                android:versionCode="33"
                android:versionName="3.3.0">
                <uses-sdk android:minSdkVersion="28" android:targetSdkVersion="34">
                    <extension-sdk android:sdkVersion="30" android:minExtensionVersion="1000" />
                </uses-sdk>
                <application android:label="PureStream" />
            </manifest>
            """.trimIndent()
        )
        val manifestExtMulti = compileManifestWithAapt2(
            "ext_multi",
            """
            <?xml version="1.0" encoding="utf-8"?>
            <manifest xmlns:android="http://schemas.android.com/apk/res/android"
                package="io.github.kasuganobot.stream"
                android:versionCode="33"
                android:versionName="3.3.0">
                <uses-sdk android:minSdkVersion="28" android:targetSdkVersion="34">
                    <extension-sdk android:sdkVersion="30" android:minExtensionVersion="3" />
                    <extension-sdk android:sdkVersion="30" android:minExtensionVersion="5" />
                    <extension-sdk android:sdkVersion="34" android:minExtensionVersion="100" />
                </uses-sdk>
                <application android:label="PureStream" />
            </manifest>
            """.trimIndent()
        )
        val manifestExtMinZero = compileManifestWithAapt2(
            "ext_min_zero",
            """
            <?xml version="1.0" encoding="utf-8"?>
            <manifest xmlns:android="http://schemas.android.com/apk/res/android"
                package="io.github.kasuganobot.stream"
                android:versionCode="33"
                android:versionName="3.3.0">
                <uses-sdk android:minSdkVersion="28" android:targetSdkVersion="34">
                    <extension-sdk android:sdkVersion="30" android:minExtensionVersion="0" />
                </uses-sdk>
                <application android:label="PureStream" />
            </manifest>
            """.trimIndent()
        )
        val manifestExtMissingMin = compileManifestWithAapt2(
            "ext_missing_min",
            """
            <?xml version="1.0" encoding="utf-8"?>
            <manifest xmlns:android="http://schemas.android.com/apk/res/android"
                package="io.github.kasuganobot.stream"
                android:versionCode="33"
                android:versionName="3.3.0">
                <uses-sdk android:minSdkVersion="28" android:targetSdkVersion="34">
                    <extension-sdk android:sdkVersion="30" />
                </uses-sdk>
                <application android:label="PureStream" />
            </manifest>
            """.trimIndent()
        )
        val manifestExtMissingSdk = compileManifestWithAapt2(
            "ext_missing_sdk",
            """
            <?xml version="1.0" encoding="utf-8"?>
            <manifest xmlns:android="http://schemas.android.com/apk/res/android"
                package="io.github.kasuganobot.stream"
                android:versionCode="33"
                android:versionName="3.3.0">
                <uses-sdk android:minSdkVersion="28" android:targetSdkVersion="34">
                    <extension-sdk android:minExtensionVersion="5" />
                </uses-sdk>
                <application android:label="PureStream" />
            </manifest>
            """.trimIndent()
        )
        val manifestExtNegativeMin = compileManifestWithAapt2(
            "ext_neg_min",
            """
            <?xml version="1.0" encoding="utf-8"?>
            <manifest xmlns:android="http://schemas.android.com/apk/res/android"
                package="io.github.kasuganobot.stream"
                android:versionCode="33"
                android:versionName="3.3.0">
                <uses-sdk android:minSdkVersion="28" android:targetSdkVersion="34">
                    <extension-sdk android:sdkVersion="30" android:minExtensionVersion="-1" />
                </uses-sdk>
                <application android:label="PureStream" />
            </manifest>
            """.trimIndent()
        )
        val manifestExtZeroSdk = compileManifestWithAapt2(
            "ext_zero_sdk",
            """
            <?xml version="1.0" encoding="utf-8"?>
            <manifest xmlns:android="http://schemas.android.com/apk/res/android"
                package="io.github.kasuganobot.stream"
                android:versionCode="33"
                android:versionName="3.3.0">
                <uses-sdk android:minSdkVersion="28" android:targetSdkVersion="34">
                    <extension-sdk android:sdkVersion="0" android:minExtensionVersion="5" />
                </uses-sdk>
                <application android:label="PureStream" />
            </manifest>
            """.trimIndent()
        )
        val manifestUniversalMin28Target34 = compileManifestWithAapt2(
            "universal_min28_target34",
            """
            <?xml version="1.0" encoding="utf-8"?>
            <manifest xmlns:android="http://schemas.android.com/apk/res/android"
                package="io.github.kasuganobot.stream"
                android:versionCode="33"
                android:versionName="3.3.0">
                <uses-sdk android:minSdkVersion="28" android:targetSdkVersion="34" />
                <application android:label="PureStream" />
            </manifest>
            """.trimIndent()
        )

        // 1. Direct BinaryManifestInspection checks on real aapt2 manifests
        val insp30 = GithubReleaseUpdater.inspectBinaryAndroidManifest(manifestExt30Min1000)
        assertNull("Real aapt2 <extension-sdk> manifest must parse cleanly", insp30.error)
        assertEquals(mapOf(30 to 1000), insp30.requiredExtensionSdks)

        val inspMulti = GithubReleaseUpdater.inspectBinaryAndroidManifest(manifestExtMulti)
        assertNull("Real aapt2 multi <extension-sdk> manifest must parse cleanly", inspMulti.error)
        assertEquals(mapOf(30 to 5, 34 to 100), inspMulti.requiredExtensionSdks)

        val inspMinZero = GithubReleaseUpdater.inspectBinaryAndroidManifest(manifestExtMinZero)
        assertNull("minExtensionVersion=0 must parse cleanly", inspMinZero.error)
        assertEquals(mapOf(30 to 0), inspMinZero.requiredExtensionSdks)

        // Malformed <extension-sdk> elements record `extensionSdkError` without failing base manifest
        // `error` so Android 9/10 (API 28/29) PackageParser skips <uses-sdk> child subtrees while
        // Android 11+ (API 30+) strictly rejects them!
        for ((label, badManifest) in listOf(
            "missing_min" to manifestExtMissingMin,
            "missing_sdk" to manifestExtMissingSdk,
            "neg_min" to manifestExtNegativeMin,
            "zero_sdk" to manifestExtZeroSdk
        )) {
            val badInsp = GithubReleaseUpdater.inspectBinaryAndroidManifest(badManifest)
            assertNull("Malformed <extension-sdk> ($label) must not fail base manifest error for API 28/29", badInsp.error)
            assertNotNull("Malformed <extension-sdk> ($label) MUST record extensionSdkError for API 30+", badInsp.extensionSdkError)
            val badApk = tempFolder.newFile("r21_bad_${label}_${System.nanoTime()}.apk").apply {
                writeBytes(buildMinimalApkZipBytes(includeManifest = true, nativeAbis = listOf("arm64-v8a"), manifestBytes = badManifest))
            }
            assertNull("API 28 skips <uses-sdk> child subtrees ($label)", GithubReleaseUpdater.validateApkArchive(badApk, supportedAbis = listOf("arm64-v8a"), deviceSdkInt = 28))
            assertNull("API 29 skips <uses-sdk> child subtrees ($label)", GithubReleaseUpdater.validateApkArchive(badApk, supportedAbis = listOf("arm64-v8a"), deviceSdkInt = 29))
            assertNotNull("API 30 MUST reject malformed <extension-sdk> ($label)", GithubReleaseUpdater.validateApkArchive(badApk, supportedAbis = listOf("arm64-v8a"), deviceSdkInt = 30))
            assertNotNull("API 34 MUST reject malformed <extension-sdk> ($label)", GithubReleaseUpdater.validateApkArchive(badApk, supportedAbis = listOf("arm64-v8a"), deviceSdkInt = 34))
        }

        // 2. Direct validateApkArchive checks
        fun writeTempApk(prefix: String, manifest: ByteArray): File =
            tempFolder.newFile("${prefix}_${System.nanoTime()}.apk").apply {
                writeBytes(buildMinimalApkZipBytes(includeManifest = true, nativeAbis = listOf("arm64-v8a"), manifestBytes = manifest))
            }

        val apkExt30 = writeTempApk("r21_p2_9_ext30", manifestExt30Min1000)
        val apkExtMulti = writeTempApk("r21_p2_9_multi", manifestExtMulti)
        val apkExtMinZero = writeTempApk("r21_p2_9_min0", manifestExtMinZero)

        // Default JVM provider returns 0 -> rejected on API 34
        val errDefault = GithubReleaseUpdater.validateApkArchive(
            apkExt30,
            supportedAbis = listOf("arm64-v8a"),
            deviceSdkInt = 34
        )
        assertNotNull("Default extensionVersion=0 on API 34 MUST reject sdk=30,min=1000", errDefault)
        assertTrue("Expected sdk=30, minExtension=1000 error, got: $errDefault", errDefault!!.contains("sdk=30") && errDefault.contains("minExtension=1000") && errDefault.contains("0"))

        // API 34 with ext=12 -> rejected
        val errExt12 = GithubReleaseUpdater.validateApkArchive(
            apkExt30,
            supportedAbis = listOf("arm64-v8a"),
            deviceSdkInt = 34,
            deviceExtensionVersion = { if (it == 30) 12 else 0 }
        )
        assertNotNull("extensionVersion=12 on API 34 MUST reject sdk=30,min=1000", errExt12)
        assertTrue("Expected current version 12 in error, got: $errExt12", errExt12!!.contains("12"))

        // API 34 with ext=1000 -> accepted
        assertNull(
            "extensionVersion=1000 on API 34 MUST accept sdk=30,min=1000",
            GithubReleaseUpdater.validateApkArchive(
                apkExt30,
                supportedAbis = listOf("arm64-v8a"),
                deviceSdkInt = 34,
                deviceExtensionVersion = { if (it == 30) 1000 else 0 }
            )
        )

        // API 28 & API 29 (< 30): AOSP Android 9/10 PackageParser skips all child subtrees inside
        // <uses-sdk> completely, so <extension-sdk> is NOT enforced and the APK installs normally!
        assertNull(
            "On API 28, PackageParser skips <uses-sdk> child subtrees so <extension-sdk> MUST be accepted",
            GithubReleaseUpdater.validateApkArchive(
                apkExt30,
                supportedAbis = listOf("arm64-v8a"),
                deviceSdkInt = 28
            )
        )
        assertNull(
            "On API 29, PackageParser skips <uses-sdk> child subtrees so <extension-sdk> MUST be accepted",
            GithubReleaseUpdater.validateApkArchive(
                apkExt30,
                supportedAbis = listOf("arm64-v8a"),
                deviceSdkInt = 29
            )
        )

        // Multiple <extension-sdk>: sdk=30 satisfied (5) + sdk=34 unsatisfied (99) -> REJECTED; both satisfied -> ACCEPTED
        val errMultiPartial = GithubReleaseUpdater.validateApkArchive(
            apkExtMulti,
            supportedAbis = listOf("arm64-v8a"),
            deviceSdkInt = 34,
            deviceExtensionVersion = { sdk -> if (sdk == 30) 5 else if (sdk == 34) 99 else 0 }
        )
        assertNotNull("Multi <extension-sdk> with unsatisfied sdk=34 MUST be rejected", errMultiPartial)
        assertTrue("Expected sdk=34, minExtension=100 in error, got: $errMultiPartial", errMultiPartial!!.contains("sdk=34") && errMultiPartial.contains("minExtension=100"))

        assertNull(
            "Multi <extension-sdk> with both sdk=30>=5 and sdk=34>=100 MUST be accepted",
            GithubReleaseUpdater.validateApkArchive(
                apkExtMulti,
                supportedAbis = listOf("arm64-v8a"),
                deviceSdkInt = 34,
                deviceExtensionVersion = { sdk -> if (sdk == 30) 5 else if (sdk == 34) 100 else 0 }
            )
        )

        // minExtensionVersion=0 accepted on API 34 and API 29
        assertNull(GithubReleaseUpdater.validateApkArchive(apkExtMinZero, supportedAbis = listOf("arm64-v8a"), deviceSdkInt = 34))
        assertNull(GithubReleaseUpdater.validateApkArchive(apkExtMinZero, supportedAbis = listOf("arm64-v8a"), deviceSdkInt = 29))

        // 3. Synthetic AXML controls: placement, namespace, stripped resId-only, UTF-8/UTF-16LE, @resource rejection
        val androidNs = "http://schemas.android.com/apk/res/android"
        val customNs = "http://schemas.example.com/custom"

        // <extension-sdk> outside <uses-sdk> (direct child of <manifest> or inside <application>) MUST be ignored
        val manifestExtOutside = buildBinaryAndroidManifest(
            usesSdkElements = listOf(
                null to listOf(
                    AxmlAttrSpec(namespace = androidNs, name = "minSdkVersion", resId = 0x0101020c, intValue = 28),
                    AxmlAttrSpec(namespace = androidNs, name = "targetSdkVersion", resId = 0x01010270, intValue = 34)
                )
            ),
            manifestExtensionSdkChildren = listOf(
                listOf(
                    AxmlAttrSpec(namespace = androidNs, name = "sdkVersion", resId = 0x01010610, intValue = 30),
                    AxmlAttrSpec(namespace = androidNs, name = "minExtensionVersion", resId = 0x01010611, intValue = 9999)
                )
            ),
            applicationExtensionSdkChildren = listOf(
                listOf(
                    AxmlAttrSpec(namespace = androidNs, name = "sdkVersion", resId = 0x01010610, intValue = 31),
                    AxmlAttrSpec(namespace = androidNs, name = "minExtensionVersion", resId = 0x01010611, intValue = 9999)
                )
            )
        )
        val inspOutside = GithubReleaseUpdater.inspectBinaryAndroidManifest(manifestExtOutside)
        assertNull("<extension-sdk> outside <uses-sdk> must be ignored without error", inspOutside.error)
        assertTrue("<extension-sdk> outside <uses-sdk> must not populate requiredExtensionSdks", inspOutside.requiredExtensionSdks.isEmpty())

        // Custom-namespace custom:sdkVersion / custom:minExtensionVersion MUST be ignored (android: attrs take effect, and
        // custom-only attrs fail as missing required android: attrs!)
        val manifestCustomNsAlongsideValid = buildBinaryAndroidManifest(
            usesSdkElements = listOf(
                null to listOf(
                    AxmlAttrSpec(namespace = androidNs, name = "minSdkVersion", resId = 0x0101020c, intValue = 28),
                    AxmlAttrSpec(namespace = androidNs, name = "targetSdkVersion", resId = 0x01010270, intValue = 34)
                )
            ),
            usesSdkExtensionSdkChildren = listOf(
                listOf(
                    AxmlAttrSpec(namespace = customNs, name = "sdkVersion", intValue = 35),
                    AxmlAttrSpec(namespace = customNs, name = "minExtensionVersion", intValue = 9999),
                    AxmlAttrSpec(namespace = androidNs, name = "sdkVersion", resId = 0x01010610, intValue = 30),
                    AxmlAttrSpec(namespace = androidNs, name = "minExtensionVersion", resId = 0x01010611, intValue = 7)
                )
            )
        )
        val inspCustomNs = GithubReleaseUpdater.inspectBinaryAndroidManifest(manifestCustomNsAlongsideValid)
        assertNull("Custom-namespace attrs alongside valid android: attrs must parse cleanly", inspCustomNs.error)
        assertEquals(mapOf(30 to 7), inspCustomNs.requiredExtensionSdks)

        val manifestCustomNsOnly = buildBinaryAndroidManifest(
            usesSdkElements = listOf(
                null to listOf(
                    AxmlAttrSpec(namespace = androidNs, name = "minSdkVersion", resId = 0x0101020c, intValue = 28),
                    AxmlAttrSpec(namespace = androidNs, name = "targetSdkVersion", resId = 0x01010270, intValue = 34)
                )
            ),
            usesSdkExtensionSdkChildren = listOf(
                listOf(
                    AxmlAttrSpec(namespace = customNs, name = "sdkVersion", intValue = 30),
                    AxmlAttrSpec(namespace = customNs, name = "minExtensionVersion", intValue = 7)
                )
            )
        )
        val inspCustomNsOnly = GithubReleaseUpdater.inspectBinaryAndroidManifest(manifestCustomNsOnly)
        assertNull("Custom-namespace-only <extension-sdk> must keep base error null for API 28/29", inspCustomNsOnly.error)
        assertNotNull("Custom-namespace-only <extension-sdk> lacks required android:sdkVersion and MUST record extensionSdkError for API 30+", inspCustomNsOnly.extensionSdkError)

        // Stripped resId-only (0x01010610 / 0x01010611) + UTF-8/UTF-16LE + string digits + @resource reference rejection
        for (utf8 in listOf(false, true)) {
            for (stripped in listOf(false, true)) {
                val synManifest = buildBinaryAndroidManifest(
                    utf8StringPool = utf8,
                    usesSdkElements = listOf(
                        null to listOf(
                            AxmlAttrSpec(namespace = androidNs, name = "minSdkVersion", resId = 0x0101020c, intValue = 28, stripName = stripped),
                            AxmlAttrSpec(namespace = androidNs, name = "targetSdkVersion", resId = 0x01010270, intValue = 34, stripName = stripped)
                        )
                    ),
                    usesSdkExtensionSdkChildren = listOf(
                        listOf(
                            AxmlAttrSpec(namespace = androidNs, name = "sdkVersion", resId = 0x01010610, stringValue = "30", stripName = stripped),
                            AxmlAttrSpec(namespace = androidNs, name = "minExtensionVersion", resId = 0x01010611, stringValue = "1000", stripName = stripped)
                        )
                    )
                )
                val synInsp = GithubReleaseUpdater.inspectBinaryAndroidManifest(synManifest)
                assertNull("Synthetic extension-sdk (utf8=$utf8, stripped=$stripped) must parse cleanly", synInsp.error)
                assertEquals(mapOf(30 to 1000), synInsp.requiredExtensionSdks)
            }
        }

        val manifestResourceRefExt = buildBinaryAndroidManifest(
            usesSdkElements = listOf(
                null to listOf(
                    AxmlAttrSpec(namespace = androidNs, name = "minSdkVersion", resId = 0x0101020c, intValue = 28),
                    AxmlAttrSpec(namespace = androidNs, name = "targetSdkVersion", resId = 0x01010270, intValue = 34)
                )
            ),
            usesSdkExtensionSdkChildren = listOf(
                listOf(
                    AxmlAttrSpec(namespace = androidNs, name = "sdkVersion", resId = 0x01010610, intValue = 30),
                    AxmlAttrSpec(namespace = androidNs, name = "minExtensionVersion", resId = 0x01010611, customValueType = 0x01, customValueData = 0x7f050001)
                )
            )
        )
        val inspResourceRefExt = GithubReleaseUpdater.inspectBinaryAndroidManifest(manifestResourceRefExt)
        assertNull("Unresolvable @resource reference in minExtensionVersion must keep base error null for API 28/29", inspResourceRefExt.error)
        assertNotNull("Unresolvable @resource reference in minExtensionVersion MUST record extensionSdkError for API 30+", inspResourceRefExt.extensionSdkError)

        // 4. End-to-end checkForUpdate + downloadUpdate fallback matrix
        val primaryBytes = buildMinimalApkZipBytes(
            includeManifest = true,
            nativeAbis = listOf("arm64-v8a"),
            manifestBytes = manifestExt30Min1000
        )
        val universalBytes = buildMinimalApkZipBytes(
            includeManifest = true,
            nativeAbis = listOf("arm64-v8a", "x86_64"),
            manifestBytes = manifestUniversalMin28Target34
        )

        data class ExtSdkScenario(
            val label: String,
            val deviceSdkInt: Int,
            val extProvider: (Int) -> Int,
            val expectFallbackToUniversal: Boolean
        )

        val scenarios = listOf(
            ExtSdkScenario("api30_default0_fallback", 30, { 0 }, expectFallbackToUniversal = true),
            ExtSdkScenario("api34_default0_fallback", 34, { 0 }, expectFallbackToUniversal = true),
            ExtSdkScenario("api34_ext12_fallback", 34, { if (it == 30) 12 else 0 }, expectFallbackToUniversal = true),
            ExtSdkScenario("api34_ext1000_accepted", 34, { if (it == 30) 1000 else 0 }, expectFallbackToUniversal = false),
            ExtSdkScenario("api28_skips_extension_sdk_accepted", 28, { 0 }, expectFallbackToUniversal = false),
            ExtSdkScenario("api29_skips_extension_sdk_accepted", 29, { 0 }, expectFallbackToUniversal = false)
        )

        for (scenario in scenarios) {
            val arm64AssetName = "PureStream-v3.3.0-arm64-v8a-release.apk"
            val universalAssetName = "PureStream-v3.3.0-universal-release.apk"
            val releaseJson = """
                {
                  "tag_name": "v3.3.0",
                  "name": "PureStream v3.3.0",
                  "draft": false,
                  "prerelease": false,
                  "assets": [
                    {
                      "id": 1301,
                      "name": "$arm64AssetName",
                      "size": ${primaryBytes.size},
                      "browser_download_url": "https://cdn.example.com/$arm64AssetName"
                    },
                    {
                      "id": 1302,
                      "name": "$universalAssetName",
                      "size": ${universalBytes.size},
                      "browser_download_url": "https://cdn.example.com/$universalAssetName"
                    }
                  ]
                }
            """.trimIndent()

            val requestedDownloads = ArrayList<String>()
            val client = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    val url = chain.request().url.toString()
                    when {
                        url.endsWith("/releases/latest") -> Response.Builder()
                            .request(chain.request())
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .body(releaseJson.toResponseBody("application/json".toMediaType()))
                            .build()

                        url.endsWith(arm64AssetName) -> {
                            requestedDownloads.add(arm64AssetName)
                            Response.Builder()
                                .request(chain.request())
                                .protocol(Protocol.HTTP_1_1)
                                .code(200)
                                .message("OK")
                                .body(primaryBytes.toResponseBody("application/vnd.android.package-archive".toMediaType()))
                                .build()
                        }

                        url.endsWith(universalAssetName) -> {
                            requestedDownloads.add(universalAssetName)
                            Response.Builder()
                                .request(chain.request())
                                .protocol(Protocol.HTTP_1_1)
                                .code(200)
                                .message("OK")
                                .body(universalBytes.toResponseBody("application/vnd.android.package-archive".toMediaType()))
                                .build()
                        }

                        else -> error("Unexpected URL: $url")
                    }
                }
                .build()

            val cacheDir = tempFolder.newFolder("codex_r20_18_p2_9_${scenario.label}_${System.nanoTime()}")
            val updater = GithubReleaseUpdater(
                context = TestCacheContext(cacheDir),
                httpClient = client,
                currentVersionName = "1.0.0",
                apiBaseUrl = "https://api.github.com",
                supportedAbisProvider = { listOf("arm64-v8a") },
                deviceSdkIntProvider = { scenario.deviceSdkInt },
                deviceSdkCodenameProvider = { "REL" },
                deviceExtensionVersionProvider = scenario.extProvider
            )

            val info = updater.checkForUpdate(owner = "o", repo = "r").getOrThrow()
            assertEquals(arm64AssetName, info.apkAssetName)
            assertEquals(listOf(universalAssetName), info.fallbackApkCandidates.map { it.apkAssetName })

            val dlRes = updater.downloadUpdate(info)
            assertTrue("Expected downloadUpdate to succeed (${scenario.label}): ${dlRes.exceptionOrNull()}", dlRes.isSuccess)
            val ready = updater.state.value as UpdateDownloadState.ReadyToInstall
            if (scenario.expectFallbackToUniversal) {
                assertEquals(
                    "CRITICAL P2-9 (${scenario.label}): MUST reject incompatible <extension-sdk> ARM64 and fall back cleanly to universal",
                    listOf(arm64AssetName, universalAssetName),
                    requestedDownloads
                )
                assertEquals(universalAssetName, ready.info.apkAssetName)
                assertEquals(File(cacheDir, "updates/$universalAssetName"), ready.apkFile)
                assertFalse(File(cacheDir, "updates/$arm64AssetName").exists())
            } else {
                assertEquals(
                    "Control P2-9 (${scenario.label}): Satisfied <extension-sdk> MUST accept ARM64 directly",
                    listOf(arm64AssetName),
                    requestedDownloads
                )
                assertEquals(arm64AssetName, ready.info.apkAssetName)
                assertEquals(File(cacheDir, "updates/$arm64AssetName"), ready.apkFile)
                assertFalse(File(cacheDir, "updates/$universalAssetName").exists())
            }
        }
    }

    @Test
    fun `validateApkArchive and downloadUpdate match AOSP API 28-29 skip and API 30+ invalid extension-sdk ID rejection`() = runBlocking {
        // Exact Codex Round 21 Findings #18 P2-8 & P2-9 against real host SDK 37 aapt2:
        // - P2-8: minSdk=28, targetSdk=34, <extension-sdk android:sdkVersion="30" android:minExtensionVersion="1"/>
        //   -> Android 9/10 (API 28 & 29) skip child subtrees inside <uses-sdk> -> ACCEPTED directly!
        //   -> Android 11+ (API 30 & 34) with ext=0 -> REJECTED & falls back to universal!
        // - P2-9: minSdk=28, targetSdk=34, <extension-sdk android:sdkVersion="29" android:minExtensionVersion="0"/>
        //   -> Android 11+ (API 30 & 34) reject invalid extension ID (< 30) and any ID rejected by
        //      SdkExtensions.getExtensionVersion (null / IllegalArgumentException), distinct from
        //      legitimate extension version 0 satisfying minExtensionVersion=0!
        val aapt2Tools = findHostAapt2AndAndroidJar()
        assertNotNull("Expected host Android SDK aapt2 and android.jar for real SDK 37 manifest verification", aapt2Tools)
        val (aapt2, androidJar) = aapt2Tools!!
        val aaptDir = tempFolder.newFolder("codex_r21_18_p2_8_9_aapt2_${System.nanoTime()}")

        fun compileManifestWithAapt2(name: String, xml: String): ByteArray {
            val outApk = File(aaptDir, "$name.apk")
            compileRealApkWithAapt2(
                aapt2 = aapt2,
                androidJar = androidJar,
                manifestXml = xml,
                outputApk = outApk,
                minSdkVersion = null,
                targetSdkVersion = null
            )
            return ZipFile(outApk).use { zip ->
                val entry = zip.getEntry("AndroidManifest.xml")
                    ?: error("Missing AndroidManifest.xml in aapt2 output $outApk")
                zip.getInputStream(entry).use { it.readBytes() }
            }
        }

        // Direct unit checks on deviceExtensionVersion(sdkVersion): invalid IDs (< 30) MUST return null,
        // while valid IDs (>= 30) on plain JVM return 0.
        assertNull("sdkVersion=29 MUST return null from deviceExtensionVersion", GithubReleaseUpdater.deviceExtensionVersion(29))
        assertNull("sdkVersion=0 MUST return null from deviceExtensionVersion", GithubReleaseUpdater.deviceExtensionVersion(0))
        assertNull("sdkVersion=-1 MUST return null from deviceExtensionVersion", GithubReleaseUpdater.deviceExtensionVersion(-1))
        assertEquals("sdkVersion=30 on JVM stub MUST return 0", 0, GithubReleaseUpdater.deviceExtensionVersion(30))
        assertEquals("sdkVersion=34 on JVM stub MUST return 0", 0, GithubReleaseUpdater.deviceExtensionVersion(34))

        val manifestExt30Min1 = compileManifestWithAapt2(
            "p2_8_ext_30_min_1",
            """
            <?xml version="1.0" encoding="utf-8"?>
            <manifest xmlns:android="http://schemas.android.com/apk/res/android"
                package="io.github.kasuganobot.stream"
                android:versionCode="34"
                android:versionName="3.4.0">
                <uses-sdk android:minSdkVersion="28" android:targetSdkVersion="34">
                    <extension-sdk android:sdkVersion="30" android:minExtensionVersion="1" />
                </uses-sdk>
                <application android:label="PureStream" />
            </manifest>
            """.trimIndent()
        )
        val manifestExt29Min0 = compileManifestWithAapt2(
            "p2_9_ext_29_min_0",
            """
            <?xml version="1.0" encoding="utf-8"?>
            <manifest xmlns:android="http://schemas.android.com/apk/res/android"
                package="io.github.kasuganobot.stream"
                android:versionCode="34"
                android:versionName="3.4.0">
                <uses-sdk android:minSdkVersion="28" android:targetSdkVersion="34">
                    <extension-sdk android:sdkVersion="29" android:minExtensionVersion="0" />
                </uses-sdk>
                <application android:label="PureStream" />
            </manifest>
            """.trimIndent()
        )
        val manifestExtUnknownMin0 = compileManifestWithAapt2(
            "p2_9_ext_unknown_min_0",
            """
            <?xml version="1.0" encoding="utf-8"?>
            <manifest xmlns:android="http://schemas.android.com/apk/res/android"
                package="io.github.kasuganobot.stream"
                android:versionCode="34"
                android:versionName="3.4.0">
                <uses-sdk android:minSdkVersion="28" android:targetSdkVersion="34">
                    <extension-sdk android:sdkVersion="999999" android:minExtensionVersion="0" />
                </uses-sdk>
                <application android:label="PureStream" />
            </manifest>
            """.trimIndent()
        )
        val manifestExt30Min0 = compileManifestWithAapt2(
            "p2_9_ext_30_min_0",
            """
            <?xml version="1.0" encoding="utf-8"?>
            <manifest xmlns:android="http://schemas.android.com/apk/res/android"
                package="io.github.kasuganobot.stream"
                android:versionCode="34"
                android:versionName="3.4.0">
                <uses-sdk android:minSdkVersion="28" android:targetSdkVersion="34">
                    <extension-sdk android:sdkVersion="30" android:minExtensionVersion="0" />
                </uses-sdk>
                <application android:label="PureStream" />
            </manifest>
            """.trimIndent()
        )
        val manifestUniversal = compileManifestWithAapt2(
            "p2_8_9_universal",
            """
            <?xml version="1.0" encoding="utf-8"?>
            <manifest xmlns:android="http://schemas.android.com/apk/res/android"
                package="io.github.kasuganobot.stream"
                android:versionCode="34"
                android:versionName="3.4.0">
                <uses-sdk android:minSdkVersion="28" android:targetSdkVersion="34" />
                <application android:label="PureStream" />
            </manifest>
            """.trimIndent()
        )

        fun writeTempApk(prefix: String, manifest: ByteArray): File =
            tempFolder.newFile("${prefix}_${System.nanoTime()}.apk").apply {
                writeBytes(buildMinimalApkZipBytes(includeManifest = true, nativeAbis = listOf("arm64-v8a"), manifestBytes = manifest))
            }

        val apkExt30Min1 = writeTempApk("r22_p2_8_ext30_min1", manifestExt30Min1)
        val apkExt29Min0 = writeTempApk("r22_p2_9_ext29_min0", manifestExt29Min0)
        val apkExtUnknownMin0 = writeTempApk("r22_p2_9_ext999999_min0", manifestExtUnknownMin0)
        val apkExt30Min0 = writeTempApk("r22_p2_9_ext30_min0", manifestExt30Min0)

        // 1. P2-8 validateApkArchive checks: API 28 & 29 accept; API 30 & 34 reject with default ext=0
        assertNull("CRITICAL P2-8: API 28 MUST accept <extension-sdk sdkVersion=30 minExtensionVersion=1>", GithubReleaseUpdater.validateApkArchive(apkExt30Min1, supportedAbis = listOf("arm64-v8a"), deviceSdkInt = 28))
        assertNull("CRITICAL P2-8: API 29 MUST accept <extension-sdk sdkVersion=30 minExtensionVersion=1>", GithubReleaseUpdater.validateApkArchive(apkExt30Min1, supportedAbis = listOf("arm64-v8a"), deviceSdkInt = 29))
        val errP28Api30 = GithubReleaseUpdater.validateApkArchive(apkExt30Min1, supportedAbis = listOf("arm64-v8a"), deviceSdkInt = 30)
        val errP28Api34 = GithubReleaseUpdater.validateApkArchive(apkExt30Min1, supportedAbis = listOf("arm64-v8a"), deviceSdkInt = 34)
        assertNotNull("CRITICAL P2-8: API 30 with ext=0 MUST reject minExtensionVersion=1", errP28Api30)
        assertNotNull("CRITICAL P2-8: API 34 with ext=0 MUST reject minExtensionVersion=1", errP28Api34)

        // 2. P2-9 validateApkArchive checks:
        //    - sdkVersion=29, minExtensionVersion=0: accepted on API 28/29; REJECTED on API 30 & 34!
        assertNull("API 28 skips <uses-sdk> child subtrees for sdkVersion=29", GithubReleaseUpdater.validateApkArchive(apkExt29Min0, supportedAbis = listOf("arm64-v8a"), deviceSdkInt = 28))
        assertNull("API 29 skips <uses-sdk> child subtrees for sdkVersion=29", GithubReleaseUpdater.validateApkArchive(apkExt29Min0, supportedAbis = listOf("arm64-v8a"), deviceSdkInt = 29))
        val errP29Api30 = GithubReleaseUpdater.validateApkArchive(apkExt29Min0, supportedAbis = listOf("arm64-v8a"), deviceSdkInt = 30)
        val errP29Api34 = GithubReleaseUpdater.validateApkArchive(apkExt29Min0, supportedAbis = listOf("arm64-v8a"), deviceSdkInt = 34)
        val errP29Api34EvenWithMock100 = GithubReleaseUpdater.validateApkArchive(
            apkExt29Min0,
            supportedAbis = listOf("arm64-v8a"),
            deviceSdkInt = 34,
            deviceExtensionVersion = { 100 }
        )
        assertNotNull("CRITICAL P2-9: API 30 MUST reject invalid sdkVersion=29 even with minExtensionVersion=0", errP29Api30)
        assertTrue("Expected sdkVersion=29 < 30 message, got: $errP29Api30", errP29Api30!!.contains("sdkVersion=29 < 30"))
        assertNotNull("CRITICAL P2-9: API 34 MUST reject invalid sdkVersion=29 even with minExtensionVersion=0", errP29Api34)
        assertTrue("Expected sdkVersion=29 < 30 message, got: $errP29Api34", errP29Api34!!.contains("sdkVersion=29 < 30"))
        assertNotNull("CRITICAL P2-9: Invalid sdkVersion=29 MUST be rejected before consulting provider", errP29Api34EvenWithMock100)

        //    - Unknown extension ID rejected by platform (provider throws IllegalArgumentException or returns null)
        //      MUST be rejected on API 34 even when minExtensionVersion=0, while legitimate 0 for sdkVersion=30 IS accepted!
        val errProviderNull = GithubReleaseUpdater.validateApkArchive(
            apkExtUnknownMin0,
            supportedAbis = listOf("arm64-v8a"),
            deviceSdkInt = 34,
            deviceExtensionVersion = { null }
        )
        assertNotNull("CRITICAL P2-9: Provider returning null for unknown extension ID MUST reject on API 34", errProviderNull)
        assertTrue("Expected sdk=999999 rejection message, got: $errProviderNull", errProviderNull!!.contains("sdk=999999"))

        val errProviderThrows = GithubReleaseUpdater.validateApkArchive(
            apkExtUnknownMin0,
            supportedAbis = listOf("arm64-v8a"),
            deviceSdkInt = 34,
            deviceExtensionVersion = { throw IllegalArgumentException("not a valid extension: $it") }
        )
        assertNotNull("CRITICAL P2-9: Provider throwing IllegalArgumentException MUST reject on API 34", errProviderThrows)
        assertTrue("Expected sdk=999999 rejection message, got: $errProviderThrows", errProviderThrows!!.contains("sdk=999999"))

        // Legitimate version 0 for valid ID >= 30 with minExtensionVersion=0 IS accepted on API 30 & 34!
        assertNull("Valid sdkVersion=30 with ext=0 and minExtensionVersion=0 MUST be accepted on API 30", GithubReleaseUpdater.validateApkArchive(apkExt30Min0, supportedAbis = listOf("arm64-v8a"), deviceSdkInt = 30))
        assertNull("Valid sdkVersion=30 with ext=0 and minExtensionVersion=0 MUST be accepted on API 34", GithubReleaseUpdater.validateApkArchive(apkExt30Min0, supportedAbis = listOf("arm64-v8a"), deviceSdkInt = 34))

        // 3. End-to-end checkForUpdate + downloadUpdate matrix for P2-8 & P2-9
        val universalBytes = buildMinimalApkZipBytes(
            includeManifest = true,
            nativeAbis = listOf("arm64-v8a", "x86_64"),
            manifestBytes = manifestUniversal
        )

        data class Round22ExtScenario(
            val label: String,
            val primaryManifest: ByteArray,
            val deviceSdkInt: Int,
            val extProvider: (Int) -> Int?,
            val expectFallbackToUniversal: Boolean
        )

        val scenarios = listOf(
            // P2-8: sdkVersion=30, minExtensionVersion=1
            Round22ExtScenario("p2_8_api28_accept_direct", manifestExt30Min1, 28, { GithubReleaseUpdater.deviceExtensionVersion(it) }, expectFallbackToUniversal = false),
            Round22ExtScenario("p2_8_api29_accept_direct", manifestExt30Min1, 29, { GithubReleaseUpdater.deviceExtensionVersion(it) }, expectFallbackToUniversal = false),
            Round22ExtScenario("p2_8_api30_fallback", manifestExt30Min1, 30, { GithubReleaseUpdater.deviceExtensionVersion(it) }, expectFallbackToUniversal = true),
            Round22ExtScenario("p2_8_api34_fallback", manifestExt30Min1, 34, { GithubReleaseUpdater.deviceExtensionVersion(it) }, expectFallbackToUniversal = true),
            // P2-9: sdkVersion=29, minExtensionVersion=0
            Round22ExtScenario("p2_9_ext29_api30_fallback", manifestExt29Min0, 30, { GithubReleaseUpdater.deviceExtensionVersion(it) }, expectFallbackToUniversal = true),
            Round22ExtScenario("p2_9_ext29_api34_fallback", manifestExt29Min0, 34, { GithubReleaseUpdater.deviceExtensionVersion(it) }, expectFallbackToUniversal = true),
            // P2-9: provider throws IllegalArgumentException / returns null for unknown ID with minExtensionVersion=0
            Round22ExtScenario("p2_9_unknown_throws_api34_fallback", manifestExtUnknownMin0, 34, { throw IllegalArgumentException("bad ext $it") }, expectFallbackToUniversal = true),
            Round22ExtScenario("p2_9_unknown_null_api34_fallback", manifestExtUnknownMin0, 34, { null }, expectFallbackToUniversal = true),
            // Control: legitimate ext=0 satisfies valid sdkVersion=30, minExtensionVersion=0
            Round22ExtScenario("p2_9_ext30_min0_api34_accept_direct", manifestExt30Min0, 34, { GithubReleaseUpdater.deviceExtensionVersion(it) }, expectFallbackToUniversal = false)
        )

        for (scenario in scenarios) {
            val primaryBytes = buildMinimalApkZipBytes(
                includeManifest = true,
                nativeAbis = listOf("arm64-v8a"),
                manifestBytes = scenario.primaryManifest
            )
            val arm64AssetName = "PureStream-v3.4.0-arm64-v8a-release.apk"
            val universalAssetName = "PureStream-v3.4.0-universal-release.apk"
            val releaseJson = """
                {
                  "tag_name": "v3.4.0",
                  "name": "PureStream v3.4.0",
                  "draft": false,
                  "prerelease": false,
                  "assets": [
                    {
                      "id": 1401,
                      "name": "$arm64AssetName",
                      "size": ${primaryBytes.size},
                      "browser_download_url": "https://cdn.example.com/$arm64AssetName"
                    },
                    {
                      "id": 1402,
                      "name": "$universalAssetName",
                      "size": ${universalBytes.size},
                      "browser_download_url": "https://cdn.example.com/$universalAssetName"
                    }
                  ]
                }
            """.trimIndent()

            val requestedDownloads = ArrayList<String>()
            val client = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    val url = chain.request().url.toString()
                    when {
                        url.endsWith("/releases/latest") -> Response.Builder()
                            .request(chain.request())
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .body(releaseJson.toResponseBody("application/json".toMediaType()))
                            .build()

                        url.endsWith(arm64AssetName) -> {
                            requestedDownloads.add(arm64AssetName)
                            Response.Builder()
                                .request(chain.request())
                                .protocol(Protocol.HTTP_1_1)
                                .code(200)
                                .message("OK")
                                .body(primaryBytes.toResponseBody("application/vnd.android.package-archive".toMediaType()))
                                .build()
                        }

                        url.endsWith(universalAssetName) -> {
                            requestedDownloads.add(universalAssetName)
                            Response.Builder()
                                .request(chain.request())
                                .protocol(Protocol.HTTP_1_1)
                                .code(200)
                                .message("OK")
                                .body(universalBytes.toResponseBody("application/vnd.android.package-archive".toMediaType()))
                                .build()
                        }

                        else -> error("Unexpected URL: $url")
                    }
                }
                .build()

            val cacheDir = tempFolder.newFolder("codex_r21_18_${scenario.label}_${System.nanoTime()}")
            val updater = GithubReleaseUpdater(
                context = TestCacheContext(cacheDir),
                httpClient = client,
                currentVersionName = "1.0.0",
                apiBaseUrl = "https://api.github.com",
                supportedAbisProvider = { listOf("arm64-v8a") },
                deviceSdkIntProvider = { scenario.deviceSdkInt },
                deviceSdkCodenameProvider = { "REL" },
                deviceExtensionVersionProvider = scenario.extProvider
            )

            val info = updater.checkForUpdate(owner = "o", repo = "r").getOrThrow()
            assertEquals(arm64AssetName, info.apkAssetName)
            assertEquals(listOf(universalAssetName), info.fallbackApkCandidates.map { it.apkAssetName })

            val dlRes = updater.downloadUpdate(info)
            assertTrue("Expected downloadUpdate to succeed (${scenario.label}): ${dlRes.exceptionOrNull()}", dlRes.isSuccess)
            val ready = updater.state.value as UpdateDownloadState.ReadyToInstall
            if (scenario.expectFallbackToUniversal) {
                assertEquals(
                    "CRITICAL (${scenario.label}): MUST reject ARM64 and fall back cleanly to universal",
                    listOf(arm64AssetName, universalAssetName),
                    requestedDownloads
                )
                assertEquals(universalAssetName, ready.info.apkAssetName)
                assertEquals(File(cacheDir, "updates/$universalAssetName"), ready.apkFile)
                assertFalse(File(cacheDir, "updates/$arm64AssetName").exists())
            } else {
                assertEquals(
                    "CRITICAL (${scenario.label}): MUST accept ARM64 directly without falling back to universal",
                    listOf(arm64AssetName),
                    requestedDownloads
                )
                assertEquals(arm64AssetName, ready.info.apkAssetName)
                assertEquals(File(cacheDir, "updates/$arm64AssetName"), ready.apkFile)
                assertFalse(File(cacheDir, "updates/$universalAssetName").exists())
            }
        }
    }

    @Test
    fun `validateApkArchive and downloadUpdate resolve extension-sdk integer resource references from resources arsc on API 30+`() = runBlocking {
        // Exact Codex Round 22 Finding #18 P2-9 Repro against real host SDK 37 aapt2:
        // Real APK compiles res/values/integers.xml (`base=30`, `ver=1`, chained alias `ver_alias -> ver`,
        // `bad_base=29`, `ver_zero=0`, `hex_base=0x1e`, plus `string/not_an_int` and versioned `values-v31/ver=2`)
        // and links <extension-sdk android:sdkVersion="@integer/..." android:minExtensionVersion="@integer/..." />.
        // Verifies BOTH standard resources.arsc AND compact/sparse (`--enable-compact-entries --enable-sparse-encoding`)
        // layouts, API 30/34 accept & reject/fallback, bad resolved values, unresolvable/non-int refs, cycles,
        // and API 28/29 skipping <uses-sdk> child subtrees!
        val aapt2Tools = findHostAapt2AndAndroidJar()
        assertNotNull("Expected host Android SDK aapt2 and android.jar for real SDK 37 resources.arsc verification", aapt2Tools)
        val (aapt2, androidJar) = aapt2Tools!!
        val aaptDir = tempFolder.newFolder("codex_r22_18_p2_9_arsc_${System.nanoTime()}")

        fun compileApkWithResources(
            name: String,
            manifestXml: String,
            resFiles: Map<String, String>,
            extraLinkFlags: List<String> = emptyList(),
            nativeAbis: List<String> = listOf("arm64-v8a")
        ): ByteArray {
            val caseDir = File(aaptDir, name).apply { mkdirs() }
            val resDir = File(caseDir, "res").apply { mkdirs() }
            for ((relPath, content) in resFiles) {
                val target = File(resDir, relPath)
                target.parentFile?.mkdirs()
                target.writeText(content)
            }
            val compiledResZip = File(caseDir, "compiled_res.zip")
            val compileProc = ProcessBuilder(
                aapt2.absolutePath,
                "compile",
                "--dir", resDir.absolutePath,
                "-o", compiledResZip.absolutePath
            ).redirectErrorStream(true).start()
            val compileOut = compileProc.inputStream.bufferedReader(Charsets.UTF_8).readText()
            assertTrue("aapt2 compile timed out ($name):\n$compileOut", compileProc.waitFor(30, TimeUnit.SECONDS))
            assertEquals("aapt2 compile failed ($name):\n$compileOut", 0, compileProc.exitValue())

            val manifestFile = File(caseDir, "AndroidManifest.xml").apply { writeText(manifestXml) }
            val linkedApk = File(caseDir, "$name.apk")
            val linkCmd = mutableListOf(
                aapt2.absolutePath,
                "link",
                "-I", androidJar.absolutePath,
                "--manifest", manifestFile.absolutePath,
                "-o", linkedApk.absolutePath,
                compiledResZip.absolutePath
            )
            linkCmd.addAll(extraLinkFlags)
            val linkProc = ProcessBuilder(linkCmd).redirectErrorStream(true).start()
            val linkOut = linkProc.inputStream.bufferedReader(Charsets.UTF_8).readText()
            assertTrue("aapt2 link timed out ($name):\n$linkOut", linkProc.waitFor(30, TimeUnit.SECONDS))
            assertEquals("aapt2 link failed ($name):\n$linkOut", 0, linkProc.exitValue())

            // Repackage real aapt2 AndroidManifest.xml + resources.arsc (STORED + 4-byte zipaligned)
            // with native ABI stub so validateApkArchive exercises manifest, resources.arsc, alignment & ABI checks!
            return repackageLinkedApkWithNativeAbis(
                linkedApk = linkedApk,
                nativeAbis = nativeAbis,
                aapt2 = aapt2,
                workDir = caseDir,
                outputName = name
            )
        }

        val standardIntegersXml = """
            <?xml version="1.0" encoding="utf-8"?>
            <resources>
                <integer name="base">30</integer>
                <integer name="ver">1</integer>
                <integer name="ver_alias">@integer/ver</integer>
                <integer name="bad_base">29</integer>
                <integer name="ver_zero">0</integer>
                <integer name="hex_base">0x1e</integer>
                <string name="not_an_int">not_a_number</string>
            </resources>
        """.trimIndent()

        // 1. Direct @integer/base=30, @integer/ver=1 (exact Codex Round 22 repro)
        val apkDirectRefBytes = compileApkWithResources(
            name = "direct_ref",
            manifestXml = """
                <?xml version="1.0" encoding="utf-8"?>
                <manifest xmlns:android="http://schemas.android.com/apk/res/android"
                    package="io.github.kasuganobot.stream"
                    android:versionCode="35"
                    android:versionName="3.5.0">
                    <uses-sdk android:minSdkVersion="28" android:targetSdkVersion="34">
                        <extension-sdk android:sdkVersion="@integer/base" android:minExtensionVersion="@integer/ver" />
                    </uses-sdk>
                    <application android:label="PureStream" />
                </manifest>
            """.trimIndent(),
            resFiles = mapOf("values/integers.xml" to standardIntegersXml)
        )

        // 2. Chained alias @integer/hex_base (0x1e=30) + @integer/ver_alias -> @integer/ver (=1)
        val apkAliasRefBytes = compileApkWithResources(
            name = "alias_ref",
            manifestXml = """
                <?xml version="1.0" encoding="utf-8"?>
                <manifest xmlns:android="http://schemas.android.com/apk/res/android"
                    package="io.github.kasuganobot.stream"
                    android:versionCode="35"
                    android:versionName="3.5.0">
                    <uses-sdk android:minSdkVersion="28" android:targetSdkVersion="34">
                        <extension-sdk android:sdkVersion="@integer/hex_base" android:minExtensionVersion="@integer/ver_alias" />
                    </uses-sdk>
                    <application android:label="PureStream" />
                </manifest>
            """.trimIndent(),
            resFiles = mapOf("values/integers.xml" to standardIntegersXml)
        )

        // 3. Invalid resolved @integer/bad_base=29 + @integer/ver_zero=0
        val apkBadBaseRefBytes = compileApkWithResources(
            name = "bad_base_ref",
            manifestXml = """
                <?xml version="1.0" encoding="utf-8"?>
                <manifest xmlns:android="http://schemas.android.com/apk/res/android"
                    package="io.github.kasuganobot.stream"
                    android:versionCode="35"
                    android:versionName="3.5.0">
                    <uses-sdk android:minSdkVersion="28" android:targetSdkVersion="34">
                        <extension-sdk android:sdkVersion="@integer/bad_base" android:minExtensionVersion="@integer/ver_zero" />
                    </uses-sdk>
                    <application android:label="PureStream" />
                </manifest>
            """.trimIndent(),
            resFiles = mapOf("values/integers.xml" to standardIntegersXml)
        )

        // 4. Compact + sparse resources.arsc (`--enable-compact-entries --enable-sparse-encoding`, minSdk=34)
        //    with values/ver=1 and values-v35/ver=2 (sparse chunk for v35, offset16 + compact chunk for default!)
        val manyIntegersXml = buildString {
            appendLine("""<?xml version="1.0" encoding="utf-8"?>""")
            appendLine("<resources>")
            appendLine("""    <integer name="base">30</integer>""")
            appendLine("""    <integer name="ver">1</integer>""")
            appendLine("""    <integer name="ver_alias">@integer/ver</integer>""")
            for (i in 0 until 50) {
                appendLine("""    <integer name="pad_$i">$i</integer>""")
            }
            appendLine("</resources>")
        }
        val v35OverrideXml = """
            <?xml version="1.0" encoding="utf-8"?>
            <resources>
                <integer name="ver">2</integer>
            </resources>
        """.trimIndent()
        val apkCompactSparseBytes = compileApkWithResources(
            name = "compact_sparse_ref",
            manifestXml = """
                <?xml version="1.0" encoding="utf-8"?>
                <manifest xmlns:android="http://schemas.android.com/apk/res/android"
                    package="io.github.kasuganobot.stream"
                    android:versionCode="35"
                    android:versionName="3.5.0">
                    <uses-sdk android:minSdkVersion="34" android:targetSdkVersion="35">
                        <extension-sdk android:sdkVersion="@integer/base" android:minExtensionVersion="@integer/ver_alias" />
                    </uses-sdk>
                    <application android:label="PureStream" />
                </manifest>
            """.trimIndent(),
            resFiles = mapOf(
                "values/integers.xml" to manyIntegersXml,
                "values-v35/integers.xml" to v35OverrideXml
            ),
            extraLinkFlags = listOf("--enable-compact-entries", "--enable-sparse-encoding")
        )

        // 5. Compatible universal fallback APK
        val universalApkFile = File(aaptDir, "universal_fallback.apk")
        compileRealApkWithAapt2(
            aapt2 = aapt2,
            androidJar = androidJar,
            manifestXml = """
                <?xml version="1.0" encoding="utf-8"?>
                <manifest xmlns:android="http://schemas.android.com/apk/res/android"
                    package="io.github.kasuganobot.stream"
                    android:versionCode="35"
                    android:versionName="3.5.0">
                    <uses-sdk android:minSdkVersion="28" android:targetSdkVersion="34" />
                    <application android:label="PureStream" />
                </manifest>
            """.trimIndent(),
            outputApk = universalApkFile,
            minSdkVersion = null,
            targetSdkVersion = null
        )
        val universalManifestBytes = ZipFile(universalApkFile).use { z ->
            z.getInputStream(z.getEntry("AndroidManifest.xml")).use { it.readBytes() }
        }
        val universalBytes = buildMinimalApkZipBytes(
            includeManifest = true,
            nativeAbis = listOf("arm64-v8a", "x86_64"),
            manifestBytes = universalManifestBytes
        )

        fun writeTempApkBytes(prefix: String, bytes: ByteArray): File =
            tempFolder.newFile("${prefix}_${System.nanoTime()}.apk").apply { writeBytes(bytes) }

        val directRefFile = writeTempApkBytes("r23_p2_9_direct", apkDirectRefBytes)
        val aliasRefFile = writeTempApkBytes("r23_p2_9_alias", apkAliasRefBytes)
        val badBaseRefFile = writeTempApkBytes("r23_p2_9_bad_base", apkBadBaseRefBytes)
        val compactSparseFile = writeTempApkBytes("r23_p2_9_compact_sparse", apkCompactSparseBytes)

        // Direct validateApkArchive matrix for direct & chained alias APKs:
        for ((label, apkFile) in listOf("direct" to directRefFile, "alias" to aliasRefFile)) {
            // API 30 & API 34 with ext(30)=1 -> ACCEPTED!
            assertNull(
                "CRITICAL P2-9 ($label): API 30 with ext(30)=1 MUST accept @integer ref",
                GithubReleaseUpdater.validateApkArchive(
                    apkFile,
                    supportedAbis = listOf("arm64-v8a"),
                    deviceSdkInt = 30,
                    deviceExtensionVersion = { if (it == 30) 1 else 0 }
                )
            )
            assertNull(
                "CRITICAL P2-9 ($label): API 34 with ext(30)=1 MUST accept @integer ref",
                GithubReleaseUpdater.validateApkArchive(
                    apkFile,
                    supportedAbis = listOf("arm64-v8a"),
                    deviceSdkInt = 34,
                    deviceExtensionVersion = { if (it == 30) 1 else 0 }
                )
            )
            // API 30 & API 34 with ext(30)=0 -> REJECTED!
            val errApi30 = GithubReleaseUpdater.validateApkArchive(
                apkFile,
                supportedAbis = listOf("arm64-v8a"),
                deviceSdkInt = 30,
                deviceExtensionVersion = { 0 }
            )
            val errApi34 = GithubReleaseUpdater.validateApkArchive(
                apkFile,
                supportedAbis = listOf("arm64-v8a"),
                deviceSdkInt = 34,
                deviceExtensionVersion = { 0 }
            )
            assertNotNull("CRITICAL P2-9 ($label): API 30 with ext(30)=0 MUST reject", errApi30)
            assertTrue("Expected sdk=30, minExtension=1 in error ($label), got: $errApi30", errApi30!!.contains("sdk=30") && errApi30.contains("minExtension=1"))
            assertNotNull("CRITICAL P2-9 ($label): API 34 with ext(30)=0 MUST reject", errApi34)
            assertTrue("Expected sdk=30, minExtension=1 in error ($label), got: $errApi34", errApi34!!.contains("sdk=30") && errApi34.contains("minExtension=1"))
            // API 28 & API 29 -> ACCEPTED (skips <extension-sdk> child subtree)!
            assertNull("API 28 skips <extension-sdk> ($label)", GithubReleaseUpdater.validateApkArchive(apkFile, supportedAbis = listOf("arm64-v8a"), deviceSdkInt = 28, deviceExtensionVersion = { 0 }))
            assertNull("API 29 skips <extension-sdk> ($label)", GithubReleaseUpdater.validateApkArchive(apkFile, supportedAbis = listOf("arm64-v8a"), deviceSdkInt = 29, deviceExtensionVersion = { 0 }))
        }

        // Compact + sparse + v35 SDK config override checks:
        // On API 34 -> values/ver=1 -> ext(30)=1 ACCEPTED, ext(30)=0 REJECTED!
        // On API 35 -> sparse values-v35/ver=2 -> ext(30)=1 REJECTED (needs 2!), ext(30)=2 ACCEPTED!
        assertNull(
            "Compact+offset16 APK on API 34 with ext(30)=1 MUST accept (ver=1)",
            GithubReleaseUpdater.validateApkArchive(
                compactSparseFile,
                supportedAbis = listOf("arm64-v8a"),
                deviceSdkInt = 34,
                deviceExtensionVersion = { if (it == 30) 1 else 0 }
            )
        )
        assertNotNull(
            "Compact+offset16 APK on API 34 with ext(30)=0 MUST reject (ver=1)",
            GithubReleaseUpdater.validateApkArchive(
                compactSparseFile,
                supportedAbis = listOf("arm64-v8a"),
                deviceSdkInt = 34,
                deviceExtensionVersion = { 0 }
            )
        )
        val errV35Ext1 = GithubReleaseUpdater.validateApkArchive(
            compactSparseFile,
            supportedAbis = listOf("arm64-v8a"),
            deviceSdkInt = 35,
            deviceExtensionVersion = { if (it == 30) 1 else 0 }
        )
        assertNotNull("Compact+sparse APK on API 35 with ext(30)=1 MUST reject (values-v35 ver=2)", errV35Ext1)
        assertTrue("Expected minExtension=2 in error, got: $errV35Ext1", errV35Ext1!!.contains("minExtension=2"))
        assertNull(
            "Compact+sparse APK on API 35 with ext(30)=2 MUST accept (values-v35 ver=2)",
            GithubReleaseUpdater.validateApkArchive(
                compactSparseFile,
                supportedAbis = listOf("arm64-v8a"),
                deviceSdkInt = 35,
                deviceExtensionVersion = { if (it == 30) 2 else 0 }
            )
        )

        // Invalid resolved @integer/bad_base=29 + @integer/ver_zero=0:
        assertNull("API 28 skips <extension-sdk> for bad_base=29", GithubReleaseUpdater.validateApkArchive(badBaseRefFile, supportedAbis = listOf("arm64-v8a"), deviceSdkInt = 28))
        assertNull("API 29 skips <extension-sdk> for bad_base=29", GithubReleaseUpdater.validateApkArchive(badBaseRefFile, supportedAbis = listOf("arm64-v8a"), deviceSdkInt = 29))
        val errBadBase30 = GithubReleaseUpdater.validateApkArchive(badBaseRefFile, supportedAbis = listOf("arm64-v8a"), deviceSdkInt = 30)
        val errBadBase34 = GithubReleaseUpdater.validateApkArchive(badBaseRefFile, supportedAbis = listOf("arm64-v8a"), deviceSdkInt = 34)
        assertNotNull("API 30 MUST reject resolved @integer/bad_base=29", errBadBase30)
        assertTrue("Expected sdkVersion=29 < 30, got: $errBadBase30", errBadBase30!!.contains("sdkVersion=29 < 30"))
        assertNotNull("API 34 MUST reject resolved @integer/bad_base=29", errBadBase34)
        assertTrue("Expected sdkVersion=29 < 30, got: $errBadBase34", errBadBase34!!.contains("sdkVersion=29 < 30"))

        // Unresolvable @integer ID, non-integer @string ref, missing resources.arsc, and reference cycle:
        val realArscBytes = ZipFile(directRefFile).use { z ->
            z.getInputStream(z.getEntry("resources.arsc")).use { it.readBytes() }
        }
        // Extract actual @string/not_an_int ID (typeId=0x02, entryIndex=0 -> 0x7f020000) and verify resolver returns null
        assertNull("Non-integer @string/not_an_int MUST resolve to null", GithubReleaseUpdater.resolveApkIntegerResource(realArscBytes, 0x7f020000, 34))
        assertNull("Unknown resource ID MUST resolve to null", GithubReleaseUpdater.resolveApkIntegerResource(realArscBytes, 0x7f019999, 34))
        assertNull("@null (resId=0) MUST resolve to null", GithubReleaseUpdater.resolveApkIntegerResource(realArscBytes, 0, 34))

        val androidNs = "http://schemas.android.com/apk/res/android"
        fun buildApkWithManifestAndOptionalArsc(manifestBytes: ByteArray, arscBytes: ByteArray?): File {
            val out = ByteArrayOutputStream()
            ZipOutputStream(out).use { zos ->
                zos.putNextEntry(ZipEntry("AndroidManifest.xml"))
                zos.write(manifestBytes)
                zos.closeEntry()
                if (arscBytes != null) {
                    writeStoredZipEntry(out, zos, "resources.arsc", arscBytes, alignTo = 4)
                }
                zos.putNextEntry(ZipEntry("lib/arm64-v8a/libpurestream.so"))
                zos.write(byteArrayOf(0x7F, 0x45, 0x4C, 0x46))
                zos.closeEntry()
            }
            return writeTempApkBytes("r23_p2_9_syn", out.toByteArray())
        }

        val manifestUnresolvableRef = buildBinaryAndroidManifest(
            usesSdkElements = listOf(
                null to listOf(
                    AxmlAttrSpec(namespace = androidNs, name = "minSdkVersion", resId = 0x0101020c, intValue = 28),
                    AxmlAttrSpec(namespace = androidNs, name = "targetSdkVersion", resId = 0x01010270, intValue = 34)
                )
            ),
            usesSdkExtensionSdkChildren = listOf(
                listOf(
                    AxmlAttrSpec(namespace = androidNs, name = "sdkVersion", resId = 0x01010610, customValueType = 0x01, customValueData = 0x7f019999),
                    AxmlAttrSpec(namespace = androidNs, name = "minExtensionVersion", resId = 0x01010611, intValue = 1)
                )
            )
        )
        val manifestStringRef = buildBinaryAndroidManifest(
            usesSdkElements = listOf(
                null to listOf(
                    AxmlAttrSpec(namespace = androidNs, name = "minSdkVersion", resId = 0x0101020c, intValue = 28),
                    AxmlAttrSpec(namespace = androidNs, name = "targetSdkVersion", resId = 0x01010270, intValue = 34)
                )
            ),
            usesSdkExtensionSdkChildren = listOf(
                listOf(
                    AxmlAttrSpec(namespace = androidNs, name = "sdkVersion", resId = 0x01010610, intValue = 30),
                    AxmlAttrSpec(namespace = androidNs, name = "minExtensionVersion", resId = 0x01010611, customValueType = 0x01, customValueData = 0x7f020000)
                )
            )
        )
        val apkUnresolvable = buildApkWithManifestAndOptionalArsc(manifestUnresolvableRef, realArscBytes)
        val apkNonIntStringRef = buildApkWithManifestAndOptionalArsc(manifestStringRef, realArscBytes)
        val apkMissingArsc = buildApkWithManifestAndOptionalArsc(manifestUnresolvableRef, null)

        for ((label, badApk) in listOf(
            "unresolvable_id" to apkUnresolvable,
            "non_int_string_ref" to apkNonIntStringRef,
            "missing_arsc" to apkMissingArsc
        )) {
            assertNotNull("API 30 MUST reject $label", GithubReleaseUpdater.validateApkArchive(badApk, supportedAbis = listOf("arm64-v8a"), deviceSdkInt = 30))
            assertNotNull("API 34 MUST reject $label", GithubReleaseUpdater.validateApkArchive(badApk, supportedAbis = listOf("arm64-v8a"), deviceSdkInt = 34))
            assertNull("API 28 skips <extension-sdk> for $label", GithubReleaseUpdater.validateApkArchive(badApk, supportedAbis = listOf("arm64-v8a"), deviceSdkInt = 28))
            assertNull("API 29 skips <extension-sdk> for $label", GithubReleaseUpdater.validateApkArchive(badApk, supportedAbis = listOf("arm64-v8a"), deviceSdkInt = 29))
        }

        // Reference cycle A (0x7f010000) -> B (0x7f010001) -> A (0x7f010000) in minimal synthetic resources.arsc
        val cyclicArsc = run {
            fun putU16(buf: ByteArrayOutputStream, v: Int) {
                buf.write(v and 0xFF); buf.write((v ushr 8) and 0xFF)
            }
            fun putU32(buf: ByteArrayOutputStream, v: Int) {
                buf.write(v and 0xFF); buf.write((v ushr 8) and 0xFF)
                buf.write((v ushr 16) and 0xFF); buf.write((v ushr 24) and 0xFF)
            }
            // Build RES_TABLE_TYPE_TYPE chunk (header=24, offsets=8, 2 entries * 16B = 32 -> size=64)
            val typeChunk = ByteArrayOutputStream().apply {
                putU16(this, 0x0201); putU16(this, 24); putU32(this, 64)
                write(1); write(0); putU16(this, 0) // typeId=1, flags=0, reserved=0
                putU32(this, 2) // entryCount=2
                putU32(this, 32) // entriesStart=32
                putU32(this, 4) // config.size=4
                putU32(this, 0); putU32(this, 16) // offsets[0]=0, offsets[1]=16
                // entry 0: ref -> 0x7f010001
                putU16(this, 8); putU16(this, 0); putU32(this, 0)
                putU16(this, 8); write(0); write(0x01); putU32(this, 0x7f010001)
                // entry 1: ref -> 0x7f010000
                putU16(this, 8); putU16(this, 0); putU32(this, 1)
                putU16(this, 8); write(0); write(0x01); putU32(this, 0x7f010000)
            }.toByteArray()
            val pkgChunk = ByteArrayOutputStream().apply {
                putU16(this, 0x0200); putU16(this, 12); putU32(this, 12 + typeChunk.size)
                putU32(this, 0x7f)
                write(typeChunk)
            }.toByteArray()
            ByteArrayOutputStream().apply {
                putU16(this, 0x0002); putU16(this, 12); putU32(this, 12 + pkgChunk.size)
                putU32(this, 1)
                write(pkgChunk)
            }.toByteArray()
        }
        assertNull("Cyclic @integer reference MUST terminate cleanly and return null", GithubReleaseUpdater.resolveApkIntegerResource(cyclicArsc, 0x7f010000, 34))

        // End-to-end checkForUpdate + downloadUpdate matrix:
        data class ResRefScenario(
            val label: String,
            val primaryBytes: ByteArray,
            val deviceSdkInt: Int,
            val extProvider: (Int) -> Int?,
            val expectFallbackToUniversal: Boolean
        )

        val scenarios = listOf(
            ResRefScenario("direct_api30_ext1_accept", apkDirectRefBytes, 30, { if (it == 30) 1 else 0 }, expectFallbackToUniversal = false),
            ResRefScenario("direct_api34_ext1_accept", apkDirectRefBytes, 34, { if (it == 30) 1 else 0 }, expectFallbackToUniversal = false),
            ResRefScenario("alias_api34_ext1_accept", apkAliasRefBytes, 34, { if (it == 30) 1 else 0 }, expectFallbackToUniversal = false),
            ResRefScenario("direct_api30_ext0_fallback", apkDirectRefBytes, 30, { 0 }, expectFallbackToUniversal = true),
            ResRefScenario("direct_api34_ext0_fallback", apkDirectRefBytes, 34, { 0 }, expectFallbackToUniversal = true),
            ResRefScenario("bad_base29_api30_fallback", apkBadBaseRefBytes, 30, { 100 }, expectFallbackToUniversal = true),
            ResRefScenario("bad_base29_api34_fallback", apkBadBaseRefBytes, 34, { 100 }, expectFallbackToUniversal = true),
            ResRefScenario("direct_api28_accept", apkDirectRefBytes, 28, { 0 }, expectFallbackToUniversal = false),
            ResRefScenario("direct_api29_accept", apkDirectRefBytes, 29, { 0 }, expectFallbackToUniversal = false)
        )

        for (scenario in scenarios) {
            val arm64AssetName = "PureStream-v3.5.0-arm64-v8a-release.apk"
            val universalAssetName = "PureStream-v3.5.0-universal-release.apk"
            val releaseJson = """
                {
                  "tag_name": "v3.5.0",
                  "name": "PureStream v3.5.0",
                  "draft": false,
                  "prerelease": false,
                  "assets": [
                    {
                      "id": 1501,
                      "name": "$arm64AssetName",
                      "size": ${scenario.primaryBytes.size},
                      "browser_download_url": "https://cdn.example.com/$arm64AssetName"
                    },
                    {
                      "id": 1502,
                      "name": "$universalAssetName",
                      "size": ${universalBytes.size},
                      "browser_download_url": "https://cdn.example.com/$universalAssetName"
                    }
                  ]
                }
            """.trimIndent()

            val requestedDownloads = ArrayList<String>()
            val client = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    val url = chain.request().url.toString()
                    when {
                        url.endsWith("/releases/latest") -> Response.Builder()
                            .request(chain.request())
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .body(releaseJson.toResponseBody("application/json".toMediaType()))
                            .build()

                        url.endsWith(arm64AssetName) -> {
                            requestedDownloads.add(arm64AssetName)
                            Response.Builder()
                                .request(chain.request())
                                .protocol(Protocol.HTTP_1_1)
                                .code(200)
                                .message("OK")
                                .body(scenario.primaryBytes.toResponseBody("application/vnd.android.package-archive".toMediaType()))
                                .build()
                        }

                        url.endsWith(universalAssetName) -> {
                            requestedDownloads.add(universalAssetName)
                            Response.Builder()
                                .request(chain.request())
                                .protocol(Protocol.HTTP_1_1)
                                .code(200)
                                .message("OK")
                                .body(universalBytes.toResponseBody("application/vnd.android.package-archive".toMediaType()))
                                .build()
                        }

                        else -> error("Unexpected URL: $url")
                    }
                }
                .build()

            val cacheDir = tempFolder.newFolder("codex_r22_18_${scenario.label}_${System.nanoTime()}")
            val updater = GithubReleaseUpdater(
                context = TestCacheContext(cacheDir),
                httpClient = client,
                currentVersionName = "1.0.0",
                apiBaseUrl = "https://api.github.com",
                supportedAbisProvider = { listOf("arm64-v8a") },
                deviceSdkIntProvider = { scenario.deviceSdkInt },
                deviceSdkCodenameProvider = { "REL" },
                deviceExtensionVersionProvider = scenario.extProvider
            )

            val info = updater.checkForUpdate(owner = "o", repo = "r").getOrThrow()
            assertEquals(arm64AssetName, info.apkAssetName)
            assertEquals(listOf(universalAssetName), info.fallbackApkCandidates.map { it.apkAssetName })

            val dlRes = updater.downloadUpdate(info)
            assertTrue("Expected downloadUpdate to succeed (${scenario.label}): ${dlRes.exceptionOrNull()}", dlRes.isSuccess)
            val ready = updater.state.value as UpdateDownloadState.ReadyToInstall
            if (scenario.expectFallbackToUniversal) {
                assertEquals(
                    "CRITICAL P2-9 (${scenario.label}): MUST reject ARM64 and fall back cleanly to universal",
                    listOf(arm64AssetName, universalAssetName),
                    requestedDownloads
                )
                assertEquals(universalAssetName, ready.info.apkAssetName)
                assertEquals(File(cacheDir, "updates/$universalAssetName"), ready.apkFile)
                assertFalse(File(cacheDir, "updates/$arm64AssetName").exists())
            } else {
                assertEquals(
                    "CRITICAL P2-9 (${scenario.label}): MUST accept ARM64 directly without fallback",
                    listOf(arm64AssetName),
                    requestedDownloads
                )
                assertEquals(arm64AssetName, ready.info.apkAssetName)
                assertEquals(File(cacheDir, "updates/$arm64AssetName"), ready.apkFile)
                assertFalse(File(cacheDir, "updates/$universalAssetName").exists())
            }
        }
    }

    @Test
    fun `validateApkArchive and downloadUpdate filter ResTable_config and use RESOURCES_SDK_INT matching AOSP DefaultSplitAssetLoader`() = runBlocking {
        // Exact Codex Round 23 Finding #18 P2-7 Repros against real host SDK 37 aapt2:
        // 1. Non-matching qualifiers (e.g. values-fr, values-land, values-night, values-sw600dp,
        //    values-ldrtl, values-mcc310, values-b+zh+Hans, values-round, values-widecg,
        //    values-highdr, values-feminine, values-v36 on API 35 REL) MUST be rejected by
        //    AOSP ResTable_config::match(installerSettings) instead of merely deprioritized.
        // 2. Preview Build.VERSION.RESOURCES_SDK_INT (SDK_INT + ACTIVE_CODENAMES.length, e.g.
        //    API 35 Baklava preview -> 36) MUST be passed to resource selection so values-v36
        //    overrides default values/ exactly as Android's DefaultSplitAssetLoader does.
        // 3. Density qualifiers MUST match AOSP ResTable_config::match (always match) and
        //    ResTable_config::isBetterThan (DENSITY_ANY > default/160 > hdpi/240 > nodpi > ldpi/120).
        // 4. Chained aliases MUST enforce the exact same match/isBetterThan + RESOURCES_SDK_INT rules.

        // 0. Pure unit checks for computeResourcesSdkInt / synthetic ResTable_config boundary checks
        assertEquals(35, GithubReleaseUpdater.computeResourcesSdkInt(35, emptySet()))
        assertEquals(35, GithubReleaseUpdater.computeResourcesSdkInt(35, setOf("REL")))
        assertEquals(35, GithubReleaseUpdater.computeResourcesSdkInt(35, setOf("", "  ", "rel")))
        assertEquals(36, GithubReleaseUpdater.computeResourcesSdkInt(35, setOf("Baklava")))
        assertEquals(37, GithubReleaseUpdater.computeResourcesSdkInt(35, setOf("Baklava", "CinnamonBun")))
        assertEquals(0, GithubReleaseUpdater.computeResourcesSdkInt(0, setOf("Baklava")))
        assertTrue(GithubReleaseUpdater.deviceResourcesSdkInt() >= 28)

        fun buildSyntheticArscWithConfig(configBytes: ByteArray, intValue: Int): ByteArray {
            fun putU16(buf: ByteArrayOutputStream, v: Int) {
                buf.write(v and 0xFF); buf.write((v ushr 8) and 0xFF)
            }
            fun putU32(buf: ByteArrayOutputStream, v: Int) {
                buf.write(v and 0xFF); buf.write((v ushr 8) and 0xFF)
                buf.write((v ushr 16) and 0xFF); buf.write((v ushr 24) and 0xFF)
            }
            val cfgLen = configBytes.size
            val typeHeaderSize = 20 + cfgLen
            val entriesStart = typeHeaderSize + 4 // 1 offset entry (4 bytes)
            val typeSize = entriesStart + 16 // 1 standard entry (8B) + Res_value (8B)
            val typeChunk = ByteArrayOutputStream().apply {
                putU16(this, 0x0201); putU16(this, typeHeaderSize); putU32(this, typeSize)
                write(1); write(0); putU16(this, 0) // typeId=1, flags=0, reserved=0
                putU32(this, 1) // entryCount=1
                putU32(this, entriesStart)
                write(configBytes)
                putU32(this, 0) // offsets[0]=0
                putU16(this, 8); putU16(this, 0); putU32(this, 0) // ResTable_entry
                putU16(this, 8); write(0); write(0x10); putU32(this, intValue) // Res_value INT_DEC
            }.toByteArray()
            val pkgChunk = ByteArrayOutputStream().apply {
                putU16(this, 0x0200); putU16(this, 12); putU32(this, 12 + typeChunk.size)
                putU32(this, 0x7f)
                write(typeChunk)
            }.toByteArray()
            return ByteArrayOutputStream().apply {
                putU16(this, 0x0002); putU16(this, 12); putU32(this, 12 + pkgChunk.size)
                putU32(this, 1)
                write(pkgChunk)
            }.toByteArray()
        }

        fun makeConfig(size: Int = 64, mutate: (ByteArray) -> Unit = {}): ByteArray {
            val cfg = ByteArray(size)
            cfg[0] = (size and 0xFF).toByte()
            cfg[1] = ((size ushr 8) and 0xFF).toByte()
            cfg[2] = ((size ushr 16) and 0xFF).toByte()
            cfg[3] = ((size ushr 24) and 0xFF).toByte()
            mutate(cfg)
            return cfg
        }

        // minorVersion != 0 rejected
        val arscMinorVer = buildSyntheticArscWithConfig(makeConfig { it[26] = 1 }, 42)
        assertNull(
            "minorVersion != 0 MUST be rejected against empty installer config",
            GithubReleaseUpdater.resolveApkIntegerResource(arscMinorVer, 0x7f010000, resourcesSdkInt = 35)
        )
        // localeNumberingSystem (bytes 53..60) non-zero rejected
        val arscNumSys = buildSyntheticArscWithConfig(makeConfig { it[53] = 'a'.code.toByte() }, 42)
        assertNull(
            "Non-zero localeNumberingSystem MUST be rejected against empty installer config",
            GithubReleaseUpdater.resolveApkIntegerResource(arscNumSys, 0x7f010000, resourcesSdkInt = 35)
        )
        // Future unknown qualifier beyond sizeof(ResTable_config) == 64 rejected
        val arscFutureQual = buildSyntheticArscWithConfig(makeConfig(68) { it[64] = 1 }, 42)
        assertNull(
            "Non-zero unknown qualifier beyond 64 bytes MUST be rejected",
            GithubReleaseUpdater.resolveApkIntegerResource(arscFutureQual, 0x7f010000, resourcesSdkInt = 35)
        )
        // resourcesSdkInt = 0 rejects sdkVersion > 0 while accepting default sdkVersion == 0
        val arscV30 = buildSyntheticArscWithConfig(makeConfig { it[24] = 30 }, 42)
        assertNull(
            "sdkVersion=30 MUST NOT match when resourcesSdkInt=0",
            GithubReleaseUpdater.resolveApkIntegerResource(arscV30, 0x7f010000, resourcesSdkInt = 0)
        )
        assertEquals(
            42,
            GithubReleaseUpdater.resolveApkIntegerResource(arscV30, 0x7f010000, resourcesSdkInt = 30)
        )
        val arscDefault = buildSyntheticArscWithConfig(makeConfig(), 7)
        assertEquals(
            7,
            GithubReleaseUpdater.resolveApkIntegerResource(arscDefault, 0x7f010000, resourcesSdkInt = 0)
        )

        // Real host SDK 37 aapt2 verification
        val aapt2Tools = findHostAapt2AndAndroidJar()
        assertNotNull("Expected host Android SDK aapt2 and android.jar for real SDK 37 verification", aapt2Tools)
        val (aapt2, androidJar) = aapt2Tools!!
        val aaptDir = tempFolder.newFolder("codex_r23_18_p2_7_${System.nanoTime()}")

        fun compileApkWithResources(
            name: String,
            manifestXml: String,
            resFiles: Map<String, String>,
            extraLinkFlags: List<String> = emptyList(),
            nativeAbis: List<String> = listOf("arm64-v8a")
        ): ByteArray {
            val caseDir = File(aaptDir, name).apply { mkdirs() }
            val resDir = File(caseDir, "res").apply { mkdirs() }
            for ((relPath, content) in resFiles) {
                val target = File(resDir, relPath)
                target.parentFile?.mkdirs()
                target.writeText(content)
            }
            val compiledResZip = File(caseDir, "compiled_res.zip")
            val compileProc = ProcessBuilder(
                aapt2.absolutePath,
                "compile",
                "--dir", resDir.absolutePath,
                "-o", compiledResZip.absolutePath
            ).redirectErrorStream(true).start()
            val compileOut = compileProc.inputStream.bufferedReader(Charsets.UTF_8).readText()
            assertTrue("aapt2 compile timed out ($name):\n$compileOut", compileProc.waitFor(30, TimeUnit.SECONDS))
            assertEquals("aapt2 compile failed ($name):\n$compileOut", 0, compileProc.exitValue())

            val manifestFile = File(caseDir, "AndroidManifest.xml").apply { writeText(manifestXml) }
            val linkedApk = File(caseDir, "$name.apk")
            val linkCmd = mutableListOf(
                aapt2.absolutePath,
                "link",
                "-I", androidJar.absolutePath,
                "--manifest", manifestFile.absolutePath,
                "-o", linkedApk.absolutePath,
                compiledResZip.absolutePath
            )
            linkCmd.addAll(extraLinkFlags)
            val linkProc = ProcessBuilder(linkCmd).redirectErrorStream(true).start()
            val linkOut = linkProc.inputStream.bufferedReader(Charsets.UTF_8).readText()
            assertTrue("aapt2 link timed out ($name):\n$linkOut", linkProc.waitFor(30, TimeUnit.SECONDS))
            assertEquals("aapt2 link failed ($name):\n$linkOut", 0, linkProc.exitValue())

            return repackageLinkedApkWithNativeAbis(
                linkedApk = linkedApk,
                nativeAbis = nativeAbis,
                aapt2 = aapt2,
                workDir = caseDir,
                outputName = name
            )
        }

        fun extManifestXml(
            sdkRef: String = "@integer/base",
            verRef: String = "@integer/ver",
            minSdk: String = "28",
            targetSdk: String = "35"
        ): String = """
            <?xml version="1.0" encoding="utf-8"?>
            <manifest xmlns:android="http://schemas.android.com/apk/res/android"
                package="io.github.kasuganobot.stream"
                android:versionCode="36"
                android:versionName="3.6.0">
                <uses-sdk android:minSdkVersion="$minSdk" android:targetSdkVersion="$targetSdk">
                    <extension-sdk android:sdkVersion="$sdkRef" android:minExtensionVersion="$verRef" />
                </uses-sdk>
                <application android:label="PureStream" />
            </manifest>
        """.trimIndent()

        fun writeTempApk(prefix: String, bytes: ByteArray): File =
            tempFolder.newFile("${prefix}_${System.nanoTime()}.apk").apply { writeBytes(bytes) }

        val baseOnlyXml = """
            <?xml version="1.0" encoding="utf-8"?>
            <resources>
                <integer name="base">30</integer>
            </resources>
        """.trimIndent()

        fun verXml(v: Int): String = """
            <?xml version="1.0" encoding="utf-8"?>
            <resources>
                <integer name="ver">$v</integer>
            </resources>
        """.trimIndent()

        // 1. EXACT CODEX REPRO 1: @integer/ver defined ONLY in values-fr (plus full qualifier matrix)
        val nonMatchingQualifiers = listOf(
            "values-fr",
            "values-land",
            "values-night",
            "values-sw600dp",
            "values-ldrtl",
            "values-mcc310",
            "values-b+zh+Hans",
            "values-round",
            "values-widecg",
            "values-highdr",
            "values-feminine"
        )
        var apkFrOnlyBytes: ByteArray? = null
        for (qualDir in nonMatchingQualifiers) {
            val safeName = "only_${qualDir.replace('+', '_').replace('-', '_')}"
            val apkBytes = compileApkWithResources(
                name = safeName,
                manifestXml = extManifestXml(),
                resFiles = mapOf(
                    "values/base.xml" to baseOnlyXml,
                    "$qualDir/ver.xml" to verXml(1)
                ),
                extraLinkFlags = listOf("--no-resource-removal")
            )
            if (qualDir == "values-fr") apkFrOnlyBytes = apkBytes
            val apkFile = writeTempApk(safeName, apkBytes)
            val errApi34 = GithubReleaseUpdater.validateApkArchive(
                apkFile,
                supportedAbis = listOf("arm64-v8a"),
                deviceSdkInt = 34,
                deviceSdkCodename = "REL",
                deviceExtensionVersion = { 100 }
            )
            assertNotNull(
                "CRITICAL P2-7 ($qualDir-only): API 34 installer config MUST NOT match $qualDir and MUST reject APK",
                errApi34
            )
            assertTrue(
                "Expected unresolvable resource error for $qualDir-only, got: $errApi34",
                errApi34!!.contains("无法解析")
            )
            // Control: API 28/29 skips <extension-sdk>
            assertNull(
                "API 29 skips <extension-sdk> ($qualDir-only)",
                GithubReleaseUpdater.validateApkArchive(apkFile, supportedAbis = listOf("arm64-v8a"), deviceSdkInt = 29)
            )
        }

        // Qualifier values-v36-only: rejected on API 35 REL (resourcesSdkInt=35), matched on API 35 Baklava (resourcesSdkInt=36)
        val apkV36OnlyBytes = compileApkWithResources(
            name = "only_values_v36",
            manifestXml = extManifestXml(),
            resFiles = mapOf(
                "values/base.xml" to baseOnlyXml,
                "values-v36/ver.xml" to verXml(2)
            ),
            extraLinkFlags = listOf("--no-resource-removal")
        )
        val apkV36OnlyFile = writeTempApk("only_v36", apkV36OnlyBytes)
        assertNotNull(
            "values-v36-only MUST be rejected on API 35 REL (resourcesSdkInt=35)",
            GithubReleaseUpdater.validateApkArchive(
                apkV36OnlyFile,
                supportedAbis = listOf("arm64-v8a"),
                deviceSdkInt = 35,
                deviceSdkCodename = "REL",
                deviceExtensionVersion = { 100 }
            )
        )
        assertNull(
            "values-v36-only MUST match on API 35 Baklava preview (resourcesSdkInt=36) when ext(30)=2",
            GithubReleaseUpdater.validateApkArchive(
                apkV36OnlyFile,
                supportedAbis = listOf("arm64-v8a"),
                deviceSdkInt = 35,
                deviceSdkCodename = "Baklava",
                deviceExtensionVersion = { if (it == 30) 2 else 0 }
            )
        )
        val errV36OnlyBaklavaExt1 = GithubReleaseUpdater.validateApkArchive(
            apkV36OnlyFile,
            supportedAbis = listOf("arm64-v8a"),
            deviceSdkInt = 35,
            deviceSdkCodename = "Baklava",
            deviceExtensionVersion = { if (it == 30) 1 else 0 }
        )
        assertNotNull("values-v36-only on API 35 Baklava with ext(30)=1 MUST reject (minExtension=2)", errV36OnlyBaklavaExt1)
        assertTrue("Expected minExtension=2, got: $errV36OnlyBaklavaExt1", errV36OnlyBaklavaExt1!!.contains("minExtension=2"))

        // 2. Default + non-matching qualifier: values/ver=1 + values-fr/ver=99 -> picks default 1!
        val apkDefaultPlusFrBytes = compileApkWithResources(
            name = "default_plus_fr",
            manifestXml = extManifestXml(),
            resFiles = mapOf(
                "values/integers.xml" to """
                    <?xml version="1.0" encoding="utf-8"?>
                    <resources>
                        <integer name="base">30</integer>
                        <integer name="ver">1</integer>
                    </resources>
                """.trimIndent(),
                "values-fr/integers.xml" to verXml(99)
            )
        )
        val apkDefaultPlusFrFile = writeTempApk("default_plus_fr", apkDefaultPlusFrBytes)
        assertNull(
            "values/ver=1 + values-fr/ver=99 MUST ignore values-fr and accept ext(30)=1 on API 34",
            GithubReleaseUpdater.validateApkArchive(
                apkDefaultPlusFrFile,
                supportedAbis = listOf("arm64-v8a"),
                deviceSdkInt = 34,
                deviceSdkCodename = "REL",
                deviceExtensionVersion = { if (it == 30) 1 else 0 }
            )
        )
        val errDefaultPlusFrExt0 = GithubReleaseUpdater.validateApkArchive(
            apkDefaultPlusFrFile,
            supportedAbis = listOf("arm64-v8a"),
            deviceSdkInt = 34,
            deviceSdkCodename = "REL",
            deviceExtensionVersion = { 0 }
        )
        assertNotNull(errDefaultPlusFrExt0)
        assertTrue("Expected minExtension=1 (not 99), got: $errDefaultPlusFrExt0", errDefaultPlusFrExt0!!.contains("minExtension=1"))

        // 3. EXACT CODEX REPRO 2: values/ver=1 + values-v36/ver=2 (+ values-v37/ver=3 for multi-codename)
        val apkPreviewV36Bytes = compileApkWithResources(
            name = "preview_v36_override",
            manifestXml = extManifestXml(),
            resFiles = mapOf(
                "values/integers.xml" to """
                    <?xml version="1.0" encoding="utf-8"?>
                    <resources>
                        <integer name="base">30</integer>
                        <integer name="ver">1</integer>
                    </resources>
                """.trimIndent(),
                "values-v36/integers.xml" to verXml(2),
                "values-v37/integers.xml" to verXml(3)
            )
        )
        val apkPreviewV36File = writeTempApk("preview_v36", apkPreviewV36Bytes)

        // API 35 Baklava preview (deviceSdkInt=35, codename="Baklava" -> resourcesSdkInt=36), ext=1 -> REJECTED!
        val errBaklavaExt1 = GithubReleaseUpdater.validateApkArchive(
            apkPreviewV36File,
            supportedAbis = listOf("arm64-v8a"),
            deviceSdkInt = 35,
            deviceSdkCodename = "Baklava",
            deviceExtensionVersion = { if (it == 30) 1 else 0 }
        )
        assertNotNull("CRITICAL P2-7: API 35 Baklava preview (RESOURCES_SDK_INT=36) MUST pick values-v36=2 and reject ext=1", errBaklavaExt1)
        assertTrue("Expected minExtension=2, got: $errBaklavaExt1", errBaklavaExt1!!.contains("minExtension=2"))

        // API 35 Baklava preview via deviceActiveCodenames, ext=1 -> REJECTED; ext=2 -> ACCEPTED!
        assertNotNull(
            "API 35 activeCodenames={Baklava} with ext=1 MUST reject (values-v36=2)",
            GithubReleaseUpdater.validateApkArchive(
                apkPreviewV36File,
                supportedAbis = listOf("arm64-v8a"),
                deviceSdkInt = 35,
                deviceActiveCodenames = setOf("Baklava"),
                deviceExtensionVersion = { if (it == 30) 1 else 0 }
            )
        )
        assertNull(
            "API 35 Baklava preview with ext=2 MUST accept (values-v36=2)",
            GithubReleaseUpdater.validateApkArchive(
                apkPreviewV36File,
                supportedAbis = listOf("arm64-v8a"),
                deviceSdkInt = 35,
                deviceSdkCodename = "Baklava",
                deviceExtensionVersion = { if (it == 30) 2 else 0 }
            )
        )
        // Multi-active-codename (SDK_INT=35 + 2 active codenames -> RESOURCES_SDK_INT=37 -> values-v37=3)
        val errMultiCodenameExt2 = GithubReleaseUpdater.validateApkArchive(
            apkPreviewV36File,
            supportedAbis = listOf("arm64-v8a"),
            deviceSdkInt = 35,
            deviceActiveCodenames = setOf("Baklava", "CinnamonBun"),
            deviceExtensionVersion = { if (it == 30) 2 else 0 }
        )
        assertNotNull("API 35 + 2 active codenames (RESOURCES_SDK_INT=37) MUST pick values-v37=3 and reject ext=2", errMultiCodenameExt2)
        assertTrue("Expected minExtension=3, got: $errMultiCodenameExt2", errMultiCodenameExt2!!.contains("minExtension=3"))
        assertNull(
            "API 35 + 2 active codenames (RESOURCES_SDK_INT=37) MUST accept ext=3",
            GithubReleaseUpdater.validateApkArchive(
                apkPreviewV36File,
                supportedAbis = listOf("arm64-v8a"),
                deviceSdkInt = 35,
                deviceActiveCodenames = setOf("Baklava", "CinnamonBun"),
                deviceExtensionVersion = { if (it == 30) 3 else 0 }
            )
        )
        // API 35 stable REL (resourcesSdkInt=35), ext=1 -> ACCEPTED (values/ver=1)!
        assertNull(
            "API 35 stable REL (RESOURCES_SDK_INT=35) MUST ignore values-v36 and accept ext=1",
            GithubReleaseUpdater.validateApkArchive(
                apkPreviewV36File,
                supportedAbis = listOf("arm64-v8a"),
                deviceSdkInt = 35,
                deviceSdkCodename = "REL",
                deviceExtensionVersion = { if (it == 30) 1 else 0 }
            )
        )
        // API 36 stable REL (resourcesSdkInt=36), ext=1 -> REJECTED (values-v36=2)!
        val errApi36Ext1 = GithubReleaseUpdater.validateApkArchive(
            apkPreviewV36File,
            supportedAbis = listOf("arm64-v8a"),
            deviceSdkInt = 36,
            deviceSdkCodename = "REL",
            deviceExtensionVersion = { if (it == 30) 1 else 0 }
        )
        assertNotNull("API 36 stable REL MUST pick values-v36=2 and reject ext=1", errApi36Ext1)
        assertTrue("Expected minExtension=2, got: $errApi36Ext1", errApi36Ext1!!.contains("minExtension=2"))
        // Direct deviceResourcesSdkInt override on API 35 REL
        val errOverride36 = GithubReleaseUpdater.validateApkArchive(
            apkPreviewV36File,
            supportedAbis = listOf("arm64-v8a"),
            deviceSdkInt = 35,
            deviceSdkCodename = "REL",
            deviceExtensionVersion = { if (it == 30) 1 else 0 },
            deviceResourcesSdkInt = 36
        )
        assertNotNull("Explicit deviceResourcesSdkInt=36 override MUST pick values-v36=2", errOverride36)
        assertTrue("Expected minExtension=2, got: $errOverride36", errOverride36!!.contains("minExtension=2"))

        // 4. Density qualifier matching & AOSP isBetterThan ranking (requested.density = 0 -> 160)
        // 4a. values-hdpi-only STILL matches per AOSP ResTable_config::match (density always matches!)
        val apkHdpiOnlyFile = writeTempApk(
            "hdpi_only",
            compileApkWithResources(
                name = "hdpi_only",
                manifestXml = extManifestXml(),
                resFiles = mapOf(
                    "values/base.xml" to baseOnlyXml,
                    "values-hdpi/ver.xml" to verXml(2)
                ),
                extraLinkFlags = listOf("--no-resource-removal")
            )
        )
        assertNull(
            "values-hdpi-only MUST match per AOSP density rule and accept ext=2",
            GithubReleaseUpdater.validateApkArchive(
                apkHdpiOnlyFile,
                supportedAbis = listOf("arm64-v8a"),
                deviceSdkInt = 34,
                deviceExtensionVersion = { if (it == 30) 2 else 0 }
            )
        )
        val errHdpiOnlyExt1 = GithubReleaseUpdater.validateApkArchive(
            apkHdpiOnlyFile,
            supportedAbis = listOf("arm64-v8a"),
            deviceSdkInt = 34,
            deviceExtensionVersion = { if (it == 30) 1 else 0 }
        )
        assertNotNull("values-hdpi-only MUST resolve to 2 and reject ext=1", errHdpiOnlyExt1)
        assertTrue("Expected minExtension=2, got: $errHdpiOnlyExt1", errHdpiOnlyExt1!!.contains("minExtension=2"))

        // 4b. values/ (default -> 160) beats values-hdpi (240)
        val apkDefaultVsHdpiFile = writeTempApk(
            "default_vs_hdpi",
            compileApkWithResources(
                name = "default_vs_hdpi",
                manifestXml = extManifestXml(),
                resFiles = mapOf(
                    "values/integers.xml" to """
                        <?xml version="1.0" encoding="utf-8"?>
                        <resources>
                            <integer name="base">30</integer>
                            <integer name="ver">1</integer>
                        </resources>
                    """.trimIndent(),
                    "values-hdpi/integers.xml" to verXml(99)
                )
            )
        )
        assertNull(
            "Default values/ (160) MUST beat values-hdpi (240) when requested density is 0 -> 160",
            GithubReleaseUpdater.validateApkArchive(
                apkDefaultVsHdpiFile,
                supportedAbis = listOf("arm64-v8a"),
                deviceSdkInt = 34,
                deviceExtensionVersion = { if (it == 30) 1 else 0 }
            )
        )

        // 4c. values-hdpi (240) beats values-ldpi (120) — AOSP prefers scaling down over scaling up
        val apkLdpiVsHdpiFile = writeTempApk(
            "ldpi_vs_hdpi",
            compileApkWithResources(
                name = "ldpi_vs_hdpi",
                manifestXml = extManifestXml(),
                resFiles = mapOf(
                    "values/base.xml" to baseOnlyXml,
                    "values-ldpi/ver.xml" to verXml(99),
                    "values-hdpi/ver.xml" to verXml(2)
                ),
                extraLinkFlags = listOf("--no-resource-removal")
            )
        )
        assertNull(
            "values-hdpi (240) MUST beat values-ldpi (120) per AOSP downscale preference",
            GithubReleaseUpdater.validateApkArchive(
                apkLdpiVsHdpiFile,
                supportedAbis = listOf("arm64-v8a"),
                deviceSdkInt = 34,
                deviceExtensionVersion = { if (it == 30) 2 else 0 }
            )
        )

        // 4d. values-anydpi (0xFFFE) beats default values/ (160) per AOSP DENSITY_ANY precedence
        val apkDefaultVsAnydpiFile = writeTempApk(
            "default_vs_anydpi",
            compileApkWithResources(
                name = "default_vs_anydpi",
                manifestXml = extManifestXml(),
                resFiles = mapOf(
                    "values/integers.xml" to """
                        <?xml version="1.0" encoding="utf-8"?>
                        <resources>
                            <integer name="base">30</integer>
                            <integer name="ver">1</integer>
                        </resources>
                    """.trimIndent(),
                    "values-anydpi/integers.xml" to verXml(2)
                )
            )
        )
        val errAnydpiExt1 = GithubReleaseUpdater.validateApkArchive(
            apkDefaultVsAnydpiFile,
            supportedAbis = listOf("arm64-v8a"),
            deviceSdkInt = 34,
            deviceExtensionVersion = { if (it == 30) 1 else 0 }
        )
        assertNotNull("values-anydpi (DENSITY_ANY) MUST beat default values/ per AOSP ResourceTypes.cpp", errAnydpiExt1)
        assertTrue("Expected minExtension=2, got: $errAnydpiExt1", errAnydpiExt1!!.contains("minExtension=2"))
        assertNull(
            "values-anydpi with ext=2 MUST accept",
            GithubReleaseUpdater.validateApkArchive(
                apkDefaultVsAnydpiFile,
                supportedAbis = listOf("arm64-v8a"),
                deviceSdkInt = 34,
                deviceExtensionVersion = { if (it == 30) 2 else 0 }
            )
        )

        // 4e. values-hdpi (240) beats values-nodpi (0xFFFF), and values-nodpi (0xFFFF) beats values-ldpi (120)
        val apkHdpiVsNodpiFile = writeTempApk(
            "hdpi_vs_nodpi",
            compileApkWithResources(
                name = "hdpi_vs_nodpi",
                manifestXml = extManifestXml(),
                resFiles = mapOf(
                    "values/base.xml" to baseOnlyXml,
                    "values-hdpi/ver.xml" to verXml(2),
                    "values-nodpi/ver.xml" to verXml(99)
                ),
                extraLinkFlags = listOf("--no-resource-removal")
            )
        )
        assertNull(
            "values-hdpi (240) MUST beat values-nodpi (0xFFFF)",
            GithubReleaseUpdater.validateApkArchive(
                apkHdpiVsNodpiFile,
                supportedAbis = listOf("arm64-v8a"),
                deviceSdkInt = 34,
                deviceExtensionVersion = { if (it == 30) 2 else 0 }
            )
        )
        val apkLdpiVsNodpiFile = writeTempApk(
            "ldpi_vs_nodpi",
            compileApkWithResources(
                name = "ldpi_vs_nodpi",
                manifestXml = extManifestXml(),
                resFiles = mapOf(
                    "values/base.xml" to baseOnlyXml,
                    "values-ldpi/ver.xml" to verXml(99),
                    "values-nodpi/ver.xml" to verXml(2)
                ),
                extraLinkFlags = listOf("--no-resource-removal")
            )
        )
        assertNull(
            "values-nodpi (0xFFFF) MUST beat values-ldpi (120) per AOSP ResourceTypes.cpp",
            GithubReleaseUpdater.validateApkArchive(
                apkLdpiVsNodpiFile,
                supportedAbis = listOf("arm64-v8a"),
                deviceSdkInt = 34,
                deviceExtensionVersion = { if (it == 30) 2 else 0 }
            )
        )

        // 5. Chained alias + qualifier tests
        // 5a. values/ alias -> target ONLY in values-fr -> REJECTED!
        val apkAliasToFrOnlyFile = writeTempApk(
            "alias_to_fr_only",
            compileApkWithResources(
                name = "alias_to_fr_only",
                manifestXml = extManifestXml(verRef = "@integer/ver_alias"),
                resFiles = mapOf(
                    "values/integers.xml" to """
                        <?xml version="1.0" encoding="utf-8"?>
                        <resources>
                            <integer name="base">30</integer>
                            <integer name="ver_alias">@integer/ver_fr</integer>
                        </resources>
                    """.trimIndent(),
                    "values-fr/integers.xml" to """
                        <?xml version="1.0" encoding="utf-8"?>
                        <resources>
                            <integer name="ver_fr">1</integer>
                        </resources>
                    """.trimIndent()
                ),
                extraLinkFlags = listOf("--no-resource-removal")
            )
        )
        assertNotNull(
            "Chained alias pointing to values-fr-only target MUST be rejected on API 34",
            GithubReleaseUpdater.validateApkArchive(
                apkAliasToFrOnlyFile,
                supportedAbis = listOf("arm64-v8a"),
                deviceSdkInt = 34,
                deviceExtensionVersion = { 100 }
            )
        )

        // 5b. values/ alias -> ver_low(1), overridden in values-v36/ -> ver_high(2)
        val apkAliasV36OverrideFile = writeTempApk(
            "alias_v36_override",
            compileApkWithResources(
                name = "alias_v36_override",
                manifestXml = extManifestXml(verRef = "@integer/ver_alias"),
                resFiles = mapOf(
                    "values/integers.xml" to """
                        <?xml version="1.0" encoding="utf-8"?>
                        <resources>
                            <integer name="base">30</integer>
                            <integer name="ver_low">1</integer>
                            <integer name="ver_high">2</integer>
                            <integer name="ver_alias">@integer/ver_low</integer>
                        </resources>
                    """.trimIndent(),
                    "values-v36/integers.xml" to """
                        <?xml version="1.0" encoding="utf-8"?>
                        <resources>
                            <integer name="ver_alias">@integer/ver_high</integer>
                        </resources>
                    """.trimIndent()
                )
            )
        )
        assertNull(
            "Alias override on API 35 REL MUST follow values/ -> ver_low=1 and accept ext=1",
            GithubReleaseUpdater.validateApkArchive(
                apkAliasV36OverrideFile,
                supportedAbis = listOf("arm64-v8a"),
                deviceSdkInt = 35,
                deviceSdkCodename = "REL",
                deviceExtensionVersion = { if (it == 30) 1 else 0 }
            )
        )
        val errAliasBaklavaExt1 = GithubReleaseUpdater.validateApkArchive(
            apkAliasV36OverrideFile,
            supportedAbis = listOf("arm64-v8a"),
            deviceSdkInt = 35,
            deviceSdkCodename = "Baklava",
            deviceExtensionVersion = { if (it == 30) 1 else 0 }
        )
        assertNotNull("Alias override on API 35 Baklava preview MUST follow values-v36 -> ver_high=2 and reject ext=1", errAliasBaklavaExt1)
        assertTrue("Expected minExtension=2, got: $errAliasBaklavaExt1", errAliasBaklavaExt1!!.contains("minExtension=2"))
        assertNull(
            "Alias override on API 35 Baklava preview with ext=2 MUST accept",
            GithubReleaseUpdater.validateApkArchive(
                apkAliasV36OverrideFile,
                supportedAbis = listOf("arm64-v8a"),
                deviceSdkInt = 35,
                deviceSdkCodename = "Baklava",
                deviceExtensionVersion = { if (it == 30) 2 else 0 }
            )
        )

        // 6. End-to-end checkForUpdate + downloadUpdate matrix for BOTH Codex Round 23 repros
        val universalApkFile = File(aaptDir, "universal_fallback_r23.apk")
        compileRealApkWithAapt2(
            aapt2 = aapt2,
            androidJar = androidJar,
            manifestXml = """
                <?xml version="1.0" encoding="utf-8"?>
                <manifest xmlns:android="http://schemas.android.com/apk/res/android"
                    package="io.github.kasuganobot.stream"
                    android:versionCode="36"
                    android:versionName="3.6.0">
                    <uses-sdk android:minSdkVersion="28" android:targetSdkVersion="35" />
                    <application android:label="PureStream" />
                </manifest>
            """.trimIndent(),
            outputApk = universalApkFile,
            minSdkVersion = null,
            targetSdkVersion = null
        )
        val universalManifestBytes = ZipFile(universalApkFile).use { z ->
            z.getInputStream(z.getEntry("AndroidManifest.xml")).use { it.readBytes() }
        }
        val universalBytes = buildMinimalApkZipBytes(
            includeManifest = true,
            nativeAbis = listOf("arm64-v8a", "x86_64"),
            manifestBytes = universalManifestBytes
        )

        data class Round23ConfigScenario(
            val label: String,
            val primaryBytes: ByteArray,
            val deviceSdkInt: Int,
            val deviceCodename: String,
            val extProvider: (Int) -> Int?,
            val expectFallbackToUniversal: Boolean
        )

        val scenarios = listOf(
            // Codex Repro 1: values-fr-only @integer/ver -> API 34 MUST reject and fall back!
            Round23ConfigScenario(
                label = "fr_only_api34_fallback",
                primaryBytes = apkFrOnlyBytes!!,
                deviceSdkInt = 34,
                deviceCodename = "REL",
                extProvider = { 100 },
                expectFallbackToUniversal = true
            ),
            // Codex Repro 2: values/1 + values-v36/2 on API 35 Baklava preview (ext=1) -> MUST reject and fall back!
            Round23ConfigScenario(
                label = "preview_baklava_ext1_fallback",
                primaryBytes = apkPreviewV36Bytes,
                deviceSdkInt = 35,
                deviceCodename = "Baklava",
                extProvider = { if (it == 30) 1 else 0 },
                expectFallbackToUniversal = true
            ),
            // Codex Repro 2 control: API 35 Baklava preview (ext=2) -> MUST accept ARM64 directly!
            Round23ConfigScenario(
                label = "preview_baklava_ext2_accept",
                primaryBytes = apkPreviewV36Bytes,
                deviceSdkInt = 35,
                deviceCodename = "Baklava",
                extProvider = { if (it == 30) 2 else 0 },
                expectFallbackToUniversal = false
            ),
            // Codex Repro 2 control: API 35 stable REL (ext=1) -> MUST accept ARM64 directly!
            Round23ConfigScenario(
                label = "stable_api35_ext1_accept",
                primaryBytes = apkPreviewV36Bytes,
                deviceSdkInt = 35,
                deviceCodename = "REL",
                extProvider = { if (it == 30) 1 else 0 },
                expectFallbackToUniversal = false
            ),
            // Codex Repro 2 control: API 36 stable REL (ext=1) -> MUST reject and fall back!
            Round23ConfigScenario(
                label = "stable_api36_ext1_fallback",
                primaryBytes = apkPreviewV36Bytes,
                deviceSdkInt = 36,
                deviceCodename = "REL",
                extProvider = { if (it == 30) 1 else 0 },
                expectFallbackToUniversal = true
            )
        )

        for (scenario in scenarios) {
            val arm64AssetName = "PureStream-v3.6.0-arm64-v8a-release.apk"
            val universalAssetName = "PureStream-v3.6.0-universal-release.apk"
            val releaseJson = """
                {
                  "tag_name": "v3.6.0",
                  "name": "PureStream v3.6.0",
                  "draft": false,
                  "prerelease": false,
                  "assets": [
                    {
                      "id": 1601,
                      "name": "$arm64AssetName",
                      "size": ${scenario.primaryBytes.size},
                      "browser_download_url": "https://cdn.example.com/$arm64AssetName"
                    },
                    {
                      "id": 1602,
                      "name": "$universalAssetName",
                      "size": ${universalBytes.size},
                      "browser_download_url": "https://cdn.example.com/$universalAssetName"
                    }
                  ]
                }
            """.trimIndent()

            val requestedDownloads = ArrayList<String>()
            val client = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    val url = chain.request().url.toString()
                    when {
                        url.endsWith("/releases/latest") -> Response.Builder()
                            .request(chain.request())
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .body(releaseJson.toResponseBody("application/json".toMediaType()))
                            .build()

                        url.endsWith(arm64AssetName) -> {
                            requestedDownloads.add(arm64AssetName)
                            Response.Builder()
                                .request(chain.request())
                                .protocol(Protocol.HTTP_1_1)
                                .code(200)
                                .message("OK")
                                .body(scenario.primaryBytes.toResponseBody("application/vnd.android.package-archive".toMediaType()))
                                .build()
                        }

                        url.endsWith(universalAssetName) -> {
                            requestedDownloads.add(universalAssetName)
                            Response.Builder()
                                .request(chain.request())
                                .protocol(Protocol.HTTP_1_1)
                                .code(200)
                                .message("OK")
                                .body(universalBytes.toResponseBody("application/vnd.android.package-archive".toMediaType()))
                                .build()
                        }

                        else -> error("Unexpected URL: $url")
                    }
                }
                .build()

            val cacheDir = tempFolder.newFolder("codex_r23_18_${scenario.label}_${System.nanoTime()}")
            val updater = GithubReleaseUpdater(
                context = TestCacheContext(cacheDir),
                httpClient = client,
                currentVersionName = "1.0.0",
                apiBaseUrl = "https://api.github.com",
                supportedAbisProvider = { listOf("arm64-v8a") },
                deviceSdkIntProvider = { scenario.deviceSdkInt },
                deviceSdkCodenameProvider = { scenario.deviceCodename },
                deviceExtensionVersionProvider = scenario.extProvider
            )

            val info = updater.checkForUpdate(owner = "o", repo = "r").getOrThrow()
            assertEquals(arm64AssetName, info.apkAssetName)
            assertEquals(listOf(universalAssetName), info.fallbackApkCandidates.map { it.apkAssetName })

            val dlRes = updater.downloadUpdate(info)
            assertTrue("Expected downloadUpdate to succeed (${scenario.label}): ${dlRes.exceptionOrNull()}", dlRes.isSuccess)
            val ready = updater.state.value as UpdateDownloadState.ReadyToInstall
            if (scenario.expectFallbackToUniversal) {
                assertEquals(
                    "CRITICAL P2-7 (${scenario.label}): MUST reject ARM64 and fall back cleanly to universal",
                    listOf(arm64AssetName, universalAssetName),
                    requestedDownloads
                )
                assertEquals(universalAssetName, ready.info.apkAssetName)
                assertEquals(File(cacheDir, "updates/$universalAssetName"), ready.apkFile)
                assertFalse(File(cacheDir, "updates/$arm64AssetName").exists())
            } else {
                assertEquals(
                    "CRITICAL P2-7 (${scenario.label}): MUST accept ARM64 directly without fallback",
                    listOf(arm64AssetName),
                    requestedDownloads
                )
                assertEquals(arm64AssetName, ready.info.apkAssetName)
                assertEquals(File(cacheDir, "updates/$arm64AssetName"), ready.apkFile)
                assertFalse(File(cacheDir, "updates/$universalAssetName").exists())
            }
        }
    }

    @Test
    fun `validateApkArchive and downloadUpdate match Android 11-12L vs Android 13+ AOSP density selection rules`() = runBlocking {
        // Exact Codex Round 24 Finding #18 P2-9 verification against real host SDK 37 aapt2:
        // - Android 11 (API 30), 12 (API 31), 12L (API 32) ResourceTypes.cpp weighted rule:
        //   when l < requestedDensity(160) < h, prefers scaling down 2x over scaling up:
        //   if (((2 * l) - 160) * h > 160 * 160) pick l else pick h.
        // - Android 13+ (API 33+) ResourceTypes.cpp always-prefer-scaling-down rule:
        //   if (h == 160) pick h else if (l >= 160) pick l else pick h.
        // - platformSdkInt controls which AOSP density formula runs, separately from
        //   resourcesSdkInt (Build.VERSION.RESOURCES_SDK_INT) which controls -vN matching/ranking.

        // 0. Pure synthetic ARSC unit checks for platformSdkInt <= 0 default & explicit separation
        fun buildSyntheticTwoDensityArsc(
            densityA: Int,
            valueA: Int,
            densityB: Int,
            valueB: Int,
            sdkVersionA: Int = 0,
            sdkVersionB: Int = 0
        ): ByteArray {
            fun putU16(buf: ByteArrayOutputStream, v: Int) {
                buf.write(v and 0xFF); buf.write((v ushr 8) and 0xFF)
            }
            fun putU32(buf: ByteArrayOutputStream, v: Int) {
                buf.write(v and 0xFF); buf.write((v ushr 8) and 0xFF)
                buf.write((v ushr 16) and 0xFF); buf.write((v ushr 24) and 0xFF)
            }
            fun makeTypeChunk(density: Int, sdkVersion: Int, intValue: Int): ByteArray {
                val cfg = ByteArray(64)
                cfg[0] = 64
                cfg[14] = (density and 0xFF).toByte()
                cfg[15] = ((density ushr 8) and 0xFF).toByte()
                cfg[24] = (sdkVersion and 0xFF).toByte()
                cfg[25] = ((sdkVersion ushr 8) and 0xFF).toByte()
                val typeHeaderSize = 20 + cfg.size
                val entriesStart = typeHeaderSize + 4
                val typeSize = entriesStart + 16
                return ByteArrayOutputStream().apply {
                    putU16(this, 0x0201); putU16(this, typeHeaderSize); putU32(this, typeSize)
                    write(1); write(0); putU16(this, 0)
                    putU32(this, 1)
                    putU32(this, entriesStart)
                    write(cfg)
                    putU32(this, 0)
                    putU16(this, 8); putU16(this, 0); putU32(this, 0)
                    putU16(this, 8); write(0); write(0x10); putU32(this, intValue)
                }.toByteArray()
            }
            val typeA = makeTypeChunk(densityA, sdkVersionA, valueA)
            val typeB = makeTypeChunk(densityB, sdkVersionB, valueB)
            val pkgChunk = ByteArrayOutputStream().apply {
                putU16(this, 0x0200); putU16(this, 12); putU32(this, 12 + typeA.size + typeB.size)
                putU32(this, 0x7f)
                write(typeA)
                write(typeB)
            }.toByteArray()
            return ByteArrayOutputStream().apply {
                putU16(this, 0x0002); putU16(this, 12); putU32(this, 12 + pkgChunk.size)
                putU32(this, 1)
                write(pkgChunk)
            }.toByteArray()
        }

        val synth150vs200 = buildSyntheticTwoDensityArsc(150, 2, 200, 1)
        val synth200vs150 = buildSyntheticTwoDensityArsc(200, 1, 150, 2)
        // Default unspecified platformSdkInt=0 -> Android 13+ rule (picks 200dpi=1)
        assertEquals(1, GithubReleaseUpdater.resolveApkIntegerResource(synth150vs200, 0x7f010000, resourcesSdkInt = 0))
        assertEquals(1, GithubReleaseUpdater.resolveApkIntegerResource(synth200vs150, 0x7f010000, resourcesSdkInt = 0))
        // Explicit platformSdkInt=30..32 -> Android 11-12L weighted rule (picks 150dpi=2 regardless of chunk order)
        for (api in 30..32) {
            assertEquals(2, GithubReleaseUpdater.resolveApkIntegerResource(synth150vs200, 0x7f010000, resourcesSdkInt = api))
            assertEquals(2, GithubReleaseUpdater.resolveApkIntegerResource(synth200vs150, 0x7f010000, resourcesSdkInt = api))
            assertEquals(2, GithubReleaseUpdater.resolveApkIntegerResource(synth150vs200, 0x7f010000, resourcesSdkInt = 0, platformSdkInt = api))
        }
        // Explicit platformSdkInt=33..35 -> Android 13+ rule (picks 200dpi=1 regardless of chunk order)
        for (api in 33..35) {
            assertEquals(1, GithubReleaseUpdater.resolveApkIntegerResource(synth150vs200, 0x7f010000, resourcesSdkInt = api))
            assertEquals(1, GithubReleaseUpdater.resolveApkIntegerResource(synth200vs150, 0x7f010000, resourcesSdkInt = api))
        }
        // Explicit separation: resourcesSdkInt=33 with platformSdkInt=32 vs resourcesSdkInt=30 with platformSdkInt=33
        assertEquals(2, GithubReleaseUpdater.resolveApkIntegerResource(synth150vs200, 0x7f010000, resourcesSdkInt = 33, platformSdkInt = 32))
        assertEquals(1, GithubReleaseUpdater.resolveApkIntegerResource(synth150vs200, 0x7f010000, resourcesSdkInt = 30, platformSdkInt = 33))

        // Real host SDK 37 aapt2 verification
        val aapt2Tools = findHostAapt2AndAndroidJar()
        assertNotNull("Expected host Android SDK aapt2 and android.jar for real SDK 37 verification", aapt2Tools)
        val (aapt2, androidJar) = aapt2Tools!!
        val aaptDir = tempFolder.newFolder("codex_r24_18_p2_9_${System.nanoTime()}")

        fun compileApkWithResources(
            name: String,
            manifestXml: String,
            resFiles: Map<String, String>,
            extraLinkFlags: List<String> = listOf("--no-resource-removal"),
            nativeAbis: List<String> = listOf("arm64-v8a")
        ): ByteArray {
            val caseDir = File(aaptDir, name).apply { mkdirs() }
            val resDir = File(caseDir, "res").apply { mkdirs() }
            for ((relPath, content) in resFiles) {
                val target = File(resDir, relPath)
                target.parentFile?.mkdirs()
                target.writeText(content)
            }
            val compiledResZip = File(caseDir, "compiled_res.zip")
            val compileProc = ProcessBuilder(
                aapt2.absolutePath,
                "compile",
                "--dir", resDir.absolutePath,
                "-o", compiledResZip.absolutePath
            ).redirectErrorStream(true).start()
            val compileOut = compileProc.inputStream.bufferedReader(Charsets.UTF_8).readText()
            assertTrue("aapt2 compile timed out ($name):\n$compileOut", compileProc.waitFor(30, TimeUnit.SECONDS))
            assertEquals("aapt2 compile failed ($name):\n$compileOut", 0, compileProc.exitValue())

            val manifestFile = File(caseDir, "AndroidManifest.xml").apply { writeText(manifestXml) }
            val linkedApk = File(caseDir, "$name.apk")
            val linkCmd = mutableListOf(
                aapt2.absolutePath,
                "link",
                "-I", androidJar.absolutePath,
                "--manifest", manifestFile.absolutePath,
                "-o", linkedApk.absolutePath,
                compiledResZip.absolutePath
            )
            linkCmd.addAll(extraLinkFlags)
            val linkProc = ProcessBuilder(linkCmd).redirectErrorStream(true).start()
            val linkOut = linkProc.inputStream.bufferedReader(Charsets.UTF_8).readText()
            assertTrue("aapt2 link timed out ($name):\n$linkOut", linkProc.waitFor(30, TimeUnit.SECONDS))
            assertEquals("aapt2 link failed ($name):\n$linkOut", 0, linkProc.exitValue())

            return repackageLinkedApkWithNativeAbis(
                linkedApk = linkedApk,
                nativeAbis = nativeAbis,
                aapt2 = aapt2,
                workDir = caseDir,
                outputName = name
            )
        }

        val extManifest = """
            <?xml version="1.0" encoding="utf-8"?>
            <manifest xmlns:android="http://schemas.android.com/apk/res/android"
                package="io.github.kasuganobot.stream"
                android:versionCode="37"
                android:versionName="3.7.0">
                <uses-sdk android:minSdkVersion="28" android:targetSdkVersion="35">
                    <extension-sdk android:sdkVersion="@integer/ext_sdk" android:minExtensionVersion="@integer/ext_ver" />
                </uses-sdk>
                <application android:label="PureStream" />
            </manifest>
        """.trimIndent()

        val extSdkBaseXml = """
            <?xml version="1.0" encoding="utf-8"?>
            <resources>
                <integer name="ext_sdk">30</integer>
            </resources>
        """.trimIndent()

        fun extVerXml(v: Int): String = """
            <?xml version="1.0" encoding="utf-8"?>
            <resources>
                <integer name="ext_ver">$v</integer>
            </resources>
        """.trimIndent()

        fun writeTempApk(prefix: String, bytes: ByteArray): File =
            tempFolder.newFile("${prefix}_${System.nanoTime()}.apk").apply { writeBytes(bytes) }

        // 1. EXACT CODEX REPRO: values-150dpi/ = 2, values-200dpi/ = 1, simulated ext(30) = 1
        //    ((2 * 150) - 160) * 200 = 28000 > 25600 (160 * 160):
        //    - API 30, 31, 32 (REL): selects 150dpi (2) -> REJECTED (minExtension=2)!
        //    - API 33, 34, 35 (REL): selects 200dpi (1) -> ACCEPTED!
        val codex150vs200Bytes = compileApkWithResources(
            name = "codex_150dpi_2_vs_200dpi_1",
            manifestXml = extManifest,
            resFiles = mapOf(
                "values/ext_sdk.xml" to extSdkBaseXml,
                "values-150dpi/ext_ver.xml" to extVerXml(2),
                "values-200dpi/ext_ver.xml" to extVerXml(1)
            )
        )
        val codex150vs200File = writeTempApk("codex_150_2_vs_200_1", codex150vs200Bytes)

        for (api in listOf(30, 31, 32)) {
            val errExt1 = GithubReleaseUpdater.validateApkArchive(
                codex150vs200File,
                supportedAbis = listOf("arm64-v8a"),
                deviceSdkInt = api,
                deviceSdkCodename = "REL",
                deviceExtensionVersion = { if (it == 30) 1 else 0 }
            )
            assertNotNull(
                "CRITICAL P2-9 (API $api REL): Android 11-12L weighted rule MUST select 150dpi (2) over 200dpi (1) and reject ext=1",
                errExt1
            )
            assertTrue("Expected minExtension=2 on API $api, got: $errExt1", errExt1!!.contains("minExtension=2"))

            assertNull(
                "API $api REL with ext=2 MUST accept 150dpi (2)",
                GithubReleaseUpdater.validateApkArchive(
                    codex150vs200File,
                    supportedAbis = listOf("arm64-v8a"),
                    deviceSdkInt = api,
                    deviceSdkCodename = "REL",
                    deviceExtensionVersion = { if (it == 30) 2 else 0 }
                )
            )
        }
        for (api in listOf(33, 34, 35)) {
            assertNull(
                "CRITICAL P2-9 (API $api REL): Android 13+ rule MUST select 200dpi (1) over 150dpi (2) and accept ext=1",
                GithubReleaseUpdater.validateApkArchive(
                    codex150vs200File,
                    supportedAbis = listOf("arm64-v8a"),
                    deviceSdkInt = api,
                    deviceSdkCodename = "REL",
                    deviceExtensionVersion = { if (it == 30) 1 else 0 }
                )
            )
            val errExt0 = GithubReleaseUpdater.validateApkArchive(
                codex150vs200File,
                supportedAbis = listOf("arm64-v8a"),
                deviceSdkInt = api,
                deviceSdkCodename = "REL",
                deviceExtensionVersion = { 0 }
            )
            assertNotNull(errExt0)
            assertTrue("Expected minExtension=1 on API $api, got: $errExt0", errExt0!!.contains("minExtension=1"))
        }

        // Swapped values polarity: values-150dpi/ = 1, values-200dpi/ = 2 -> API 30-32 accepts ext=1, API 33-35 rejects ext=1
        val swapped150vs200File = writeTempApk(
            "swapped_150_1_vs_200_2",
            compileApkWithResources(
                name = "swapped_150dpi_1_vs_200dpi_2",
                manifestXml = extManifest,
                resFiles = mapOf(
                    "values/ext_sdk.xml" to extSdkBaseXml,
                    "values-150dpi/ext_ver.xml" to extVerXml(1),
                    "values-200dpi/ext_ver.xml" to extVerXml(2)
                )
            )
        )
        for (api in listOf(30, 31, 32)) {
            assertNull(
                "Swapped polarity (API $api REL): MUST select 150dpi (1) and accept ext=1",
                GithubReleaseUpdater.validateApkArchive(
                    swapped150vs200File,
                    supportedAbis = listOf("arm64-v8a"),
                    deviceSdkInt = api,
                    deviceSdkCodename = "REL",
                    deviceExtensionVersion = { if (it == 30) 1 else 0 }
                )
            )
        }
        for (api in listOf(33, 34, 35)) {
            val err = GithubReleaseUpdater.validateApkArchive(
                swapped150vs200File,
                supportedAbis = listOf("arm64-v8a"),
                deviceSdkInt = api,
                deviceSdkCodename = "REL",
                deviceExtensionVersion = { if (it == 30) 1 else 0 }
            )
            assertNotNull("Swapped polarity (API $api REL): MUST select 200dpi (2) and reject ext=1", err)
            assertTrue("Expected minExtension=2 on API $api, got: $err", err!!.contains("minExtension=2"))
        }

        // 2. Weighted-boundary tests on API 30-32 vs API 33+
        // 2a. values-120dpi (l=120, val=99) vs values-240dpi (h=240, val=2):
        //     ((2 * 120) - 160) * 240 = 19200 <= 25600 -> selects h = 240dpi (2) on BOTH API 30-32 AND API 33+!
        val apk120vs240File = writeTempApk(
            "boundary_120_vs_240",
            compileApkWithResources(
                name = "boundary_120dpi_vs_240dpi",
                manifestXml = extManifest,
                resFiles = mapOf(
                    "values/ext_sdk.xml" to extSdkBaseXml,
                    "values-120dpi/ext_ver.xml" to extVerXml(99),
                    "values-240dpi/ext_ver.xml" to extVerXml(2)
                )
            )
        )
        for (api in listOf(30, 31, 32, 33, 34, 35)) {
            assertNull(
                "120dpi vs 240dpi (API $api): 19200 <= 25600 MUST select 240dpi (2) and accept ext=2",
                GithubReleaseUpdater.validateApkArchive(
                    apk120vs240File,
                    supportedAbis = listOf("arm64-v8a"),
                    deviceSdkInt = api,
                    deviceSdkCodename = "REL",
                    deviceExtensionVersion = { if (it == 30) 2 else 0 }
                )
            )
            val errExt1 = GithubReleaseUpdater.validateApkArchive(
                apk120vs240File,
                supportedAbis = listOf("arm64-v8a"),
                deviceSdkInt = api,
                deviceSdkCodename = "REL",
                deviceExtensionVersion = { if (it == 30) 1 else 0 }
            )
            assertNotNull(errExt1)
            assertTrue("Expected minExtension=2 (not 99) on API $api, got: $errExt1", errExt1!!.contains("minExtension=2"))
        }

        // 2b. Exact equality tie boundary: values-144dpi (l=144, val=99) vs values-200dpi (h=200, val=2):
        //     ((2 * 144) - 160) * 200 = 128 * 200 = 25600 == 160 * 160 (strict '>' is false!) -> selects h = 200dpi (2)!
        //     Contrast with values-145dpi (l=145, val=2) vs values-200dpi (h=200, val=1):
        //     ((2 * 145) - 160) * 200 = 130 * 200 = 26000 > 25600 -> selects 145dpi (2) on API 30-32, 200dpi (1) on API 33+!
        val apk144vs200File = writeTempApk(
            "boundary_exact_144_vs_200",
            compileApkWithResources(
                name = "boundary_exact_144dpi_vs_200dpi",
                manifestXml = extManifest,
                resFiles = mapOf(
                    "values/ext_sdk.xml" to extSdkBaseXml,
                    "values-144dpi/ext_ver.xml" to extVerXml(99),
                    "values-200dpi/ext_ver.xml" to extVerXml(2)
                )
            )
        )
        for (api in listOf(30, 32, 33)) {
            assertNull(
                "Exact tie 144dpi vs 200dpi (25600 == 25600, API $api): strict '>' MUST pick 200dpi (2)",
                GithubReleaseUpdater.validateApkArchive(
                    apk144vs200File,
                    supportedAbis = listOf("arm64-v8a"),
                    deviceSdkInt = api,
                    deviceSdkCodename = "REL",
                    deviceExtensionVersion = { if (it == 30) 2 else 0 }
                )
            )
        }
        val apk145vs200File = writeTempApk(
            "boundary_145_vs_200",
            compileApkWithResources(
                name = "boundary_145dpi_vs_200dpi",
                manifestXml = extManifest,
                resFiles = mapOf(
                    "values/ext_sdk.xml" to extSdkBaseXml,
                    "values-145dpi/ext_ver.xml" to extVerXml(2),
                    "values-200dpi/ext_ver.xml" to extVerXml(1)
                )
            )
        )
        val err145Api32 = GithubReleaseUpdater.validateApkArchive(
            apk145vs200File,
            supportedAbis = listOf("arm64-v8a"),
            deviceSdkInt = 32,
            deviceSdkCodename = "REL",
            deviceExtensionVersion = { if (it == 30) 1 else 0 }
        )
        assertNotNull("145dpi vs 200dpi (26000 > 25600) on API 32 MUST pick 145dpi (2) and reject ext=1", err145Api32)
        assertTrue("Expected minExtension=2, got: $err145Api32", err145Api32!!.contains("minExtension=2"))
        assertNull(
            "145dpi vs 200dpi on API 33 MUST pick 200dpi (1) and accept ext=1",
            GithubReleaseUpdater.validateApkArchive(
                apk145vs200File,
                supportedAbis = listOf("arm64-v8a"),
                deviceSdkInt = 33,
                deviceSdkCodename = "REL",
                deviceExtensionVersion = { if (it == 30) 1 else 0 }
            )
        )

        // 2c. values-120dpi (ldpi, l=120, val=2) vs values-nodpi (0xFFFF=65535, val=1):
        //     - API 30-32: ((2 * 120) - 160) * 65535 = 5,242,800 > 25,600 -> selects 120dpi (2) -> REJECTS ext=1!
        //     - API 33+: always prefers scaling down -> selects nodpi (1) -> ACCEPTS ext=1!
        val apk120vsNodpiFile = writeTempApk(
            "boundary_120_vs_nodpi",
            compileApkWithResources(
                name = "boundary_120dpi_vs_nodpi",
                manifestXml = extManifest,
                resFiles = mapOf(
                    "values/ext_sdk.xml" to extSdkBaseXml,
                    "values-120dpi/ext_ver.xml" to extVerXml(2),
                    "values-nodpi/ext_ver.xml" to extVerXml(1)
                )
            )
        )
        for (api in listOf(30, 31, 32)) {
            val err = GithubReleaseUpdater.validateApkArchive(
                apk120vsNodpiFile,
                supportedAbis = listOf("arm64-v8a"),
                deviceSdkInt = api,
                deviceSdkCodename = "REL",
                deviceExtensionVersion = { if (it == 30) 1 else 0 }
            )
            assertNotNull("120dpi vs nodpi on API $api MUST select 120dpi (2) and reject ext=1", err)
            assertTrue("Expected minExtension=2 on API $api, got: $err", err!!.contains("minExtension=2"))
        }
        for (api in listOf(33, 34, 35)) {
            assertNull(
                "120dpi vs nodpi on API $api MUST select nodpi (1) and accept ext=1",
                GithubReleaseUpdater.validateApkArchive(
                    apk120vsNodpiFile,
                    supportedAbis = listOf("arm64-v8a"),
                    deviceSdkInt = api,
                    deviceSdkCodename = "REL",
                    deviceExtensionVersion = { if (it == 30) 1 else 0 }
                )
            )
        }

        // 2d. values-80dpi (l=80, val=99) vs values-nodpi (h=65535, val=2):
        //     ((2 * 80) - 160) * 65535 = 0 <= 25600 -> selects nodpi (2) on BOTH API 30-32 AND API 33+!
        val apk80vsNodpiFile = writeTempApk(
            "boundary_80_vs_nodpi",
            compileApkWithResources(
                name = "boundary_80dpi_vs_nodpi",
                manifestXml = extManifest,
                resFiles = mapOf(
                    "values/ext_sdk.xml" to extSdkBaseXml,
                    "values-80dpi/ext_ver.xml" to extVerXml(99),
                    "values-nodpi/ext_ver.xml" to extVerXml(2)
                )
            )
        )
        for (api in listOf(30, 32, 33)) {
            assertNull(
                "80dpi vs nodpi (0 <= 25600, API $api) MUST select nodpi (2) and accept ext=2",
                GithubReleaseUpdater.validateApkArchive(
                    apk80vsNodpiFile,
                    supportedAbis = listOf("arm64-v8a"),
                    deviceSdkInt = api,
                    deviceSdkCodename = "REL",
                    deviceExtensionVersion = { if (it == 30) 2 else 0 }
                )
            )
        }

        // 2e. Both below 160: values-120dpi (99) vs values-150dpi (2) -> reqValue(160) >= h(150) -> selects 150dpi (2) on all APIs!
        val apk120vs150File = writeTempApk(
            "both_below_160_120_vs_150",
            compileApkWithResources(
                name = "both_below_160_120dpi_vs_150dpi",
                manifestXml = extManifest,
                resFiles = mapOf(
                    "values/ext_sdk.xml" to extSdkBaseXml,
                    "values-120dpi/ext_ver.xml" to extVerXml(99),
                    "values-150dpi/ext_ver.xml" to extVerXml(2)
                )
            )
        )
        for (api in listOf(30, 32, 33, 35)) {
            assertNull(
                "120dpi vs 150dpi (API $api) MUST select 150dpi (2) and accept ext=2",
                GithubReleaseUpdater.validateApkArchive(
                    apk120vs150File,
                    supportedAbis = listOf("arm64-v8a"),
                    deviceSdkInt = api,
                    deviceSdkCodename = "REL",
                    deviceExtensionVersion = { if (it == 30) 2 else 0 }
                )
            )
        }

        // 2f. DENSITY_ANY (values-anydpi) always wins over 150dpi/200dpi/nodpi on BOTH API 30-32 AND API 33+!
        val apkAnydpiVs150File = writeTempApk(
            "anydpi_vs_150_and_nodpi",
            compileApkWithResources(
                name = "anydpi_vs_150dpi_and_nodpi",
                manifestXml = extManifest,
                resFiles = mapOf(
                    "values/ext_sdk.xml" to extSdkBaseXml,
                    "values-150dpi/ext_ver.xml" to extVerXml(99),
                    "values-nodpi/ext_ver.xml" to extVerXml(98),
                    "values-anydpi/ext_ver.xml" to extVerXml(2)
                )
            )
        )
        for (api in listOf(30, 32, 33, 35)) {
            assertNull(
                "values-anydpi (API $api) MUST beat 150dpi and nodpi and accept ext=2",
                GithubReleaseUpdater.validateApkArchive(
                    apkAnydpiVs150File,
                    supportedAbis = listOf("arm64-v8a"),
                    deviceSdkInt = api,
                    deviceSdkCodename = "REL",
                    deviceExtensionVersion = { if (it == 30) 2 else 0 }
                )
            )
        }

        // 3. Separation of platformSdkInt vs resourcesSdkInt on preview builds
        // 3a. API 32 + "Tiramisu" preview (platformSdkInt=32 -> Android 11-12L density rule,
        //     resourcesSdkInt=33 -> matches -v33):
        val apkV33DensitySplitFile = writeTempApk(
            "v33_150_vs_200",
            compileApkWithResources(
                name = "v33_150dpi_vs_200dpi",
                manifestXml = extManifest,
                resFiles = mapOf(
                    "values/ext_sdk.xml" to extSdkBaseXml,
                    "values-150dpi-v33/ext_ver.xml" to extVerXml(2),
                    "values-200dpi-v33/ext_ver.xml" to extVerXml(1)
                )
            )
        )
        // API 32 REL (resourcesSdkInt=32): neither -v33 matches -> unresolvable!
        val errV33Api32Rel = GithubReleaseUpdater.validateApkArchive(
            apkV33DensitySplitFile,
            supportedAbis = listOf("arm64-v8a"),
            deviceSdkInt = 32,
            deviceSdkCodename = "REL",
            deviceExtensionVersion = { 100 }
        )
        assertNotNull("API 32 REL MUST NOT match -v33 configs", errV33Api32Rel)
        assertTrue("Expected unresolvable error on API 32 REL, got: $errV33Api32Rel", errV33Api32Rel!!.contains("无法解析"))

        // API 32 Tiramisu preview (resourcesSdkInt=33 matches -v33, platformSdkInt=32 uses 11-12L weighted rule -> 150dpi=2!)
        val errV33Api32TiramisuExt1 = GithubReleaseUpdater.validateApkArchive(
            apkV33DensitySplitFile,
            supportedAbis = listOf("arm64-v8a"),
            deviceSdkInt = 32,
            deviceSdkCodename = "Tiramisu",
            deviceExtensionVersion = { if (it == 30) 1 else 0 }
        )
        assertNotNull(
            "API 32 Tiramisu preview MUST match -v33 via resourcesSdkInt=33 AND pick 150dpi (2) via platformSdkInt=32",
            errV33Api32TiramisuExt1
        )
        assertTrue("Expected minExtension=2, got: $errV33Api32TiramisuExt1", errV33Api32TiramisuExt1!!.contains("minExtension=2"))
        assertNull(
            "API 32 Tiramisu preview with ext=2 MUST accept 150dpi-v33 (2)",
            GithubReleaseUpdater.validateApkArchive(
                apkV33DensitySplitFile,
                supportedAbis = listOf("arm64-v8a"),
                deviceSdkInt = 32,
                deviceSdkCodename = "Tiramisu",
                deviceExtensionVersion = { if (it == 30) 2 else 0 }
            )
        )
        // Explicit deviceResourcesSdkInt=33 override on API 32 REL matches -v33 while keeping platformSdkInt=32 density rule
        val errV33Api32Override = GithubReleaseUpdater.validateApkArchive(
            apkV33DensitySplitFile,
            supportedAbis = listOf("arm64-v8a"),
            deviceSdkInt = 32,
            deviceSdkCodename = "REL",
            deviceExtensionVersion = { if (it == 30) 1 else 0 },
            deviceResourcesSdkInt = 33
        )
        assertNotNull(errV33Api32Override)
        assertTrue("Expected minExtension=2, got: $errV33Api32Override", errV33Api32Override!!.contains("minExtension=2"))

        // API 33 REL (resourcesSdkInt=33 matches -v33, platformSdkInt=33 uses Android 13+ rule -> 200dpi=1!)
        assertNull(
            "API 33 REL MUST match -v33 AND pick 200dpi (1) via platformSdkInt=33",
            GithubReleaseUpdater.validateApkArchive(
                apkV33DensitySplitFile,
                supportedAbis = listOf("arm64-v8a"),
                deviceSdkInt = 33,
                deviceSdkCodename = "REL",
                deviceExtensionVersion = { if (it == 30) 1 else 0 }
            )
        )

        // 3b. API 35 + "Baklava" preview (resourcesSdkInt=36 matches -v36, platformSdkInt=35 uses Android 13+ rule -> 200dpi-v36=1!)
        val apkV36DensitySplitFile = writeTempApk(
            "v36_150_vs_200",
            compileApkWithResources(
                name = "v36_150dpi_vs_200dpi",
                manifestXml = extManifest,
                resFiles = mapOf(
                    "values/ext_sdk.xml" to extSdkBaseXml,
                    "values-150dpi/ext_ver.xml" to extVerXml(9),
                    "values-200dpi/ext_ver.xml" to extVerXml(8),
                    "values-150dpi-v36/ext_ver.xml" to extVerXml(2),
                    "values-200dpi-v36/ext_ver.xml" to extVerXml(1)
                )
            )
        )
        val errV36Api35Rel = GithubReleaseUpdater.validateApkArchive(
            apkV36DensitySplitFile,
            supportedAbis = listOf("arm64-v8a"),
            deviceSdkInt = 35,
            deviceSdkCodename = "REL",
            deviceExtensionVersion = { if (it == 30) 7 else 0 }
        )
        assertNotNull("API 35 REL MUST ignore -v36 and pick 200dpi (8)", errV36Api35Rel)
        assertTrue("Expected minExtension=8, got: $errV36Api35Rel", errV36Api35Rel!!.contains("minExtension=8"))
        assertNull(
            "API 35 Baklava preview MUST match -v36 via resourcesSdkInt=36 AND pick 200dpi-v36 (1) via platformSdkInt=35",
            GithubReleaseUpdater.validateApkArchive(
                apkV36DensitySplitFile,
                supportedAbis = listOf("arm64-v8a"),
                deviceSdkInt = 35,
                deviceSdkCodename = "Baklava",
                deviceExtensionVersion = { if (it == 30) 1 else 0 }
            )
        )

        // 4. End-to-end checkForUpdate + downloadUpdate fallback matrix for Exact Codex Repro (values-150dpi=2, values-200dpi=1, ext=1)
        val universalApkFile = File(aaptDir, "universal_fallback_r24.apk")
        compileRealApkWithAapt2(
            aapt2 = aapt2,
            androidJar = androidJar,
            manifestXml = """
                <?xml version="1.0" encoding="utf-8"?>
                <manifest xmlns:android="http://schemas.android.com/apk/res/android"
                    package="io.github.kasuganobot.stream"
                    android:versionCode="37"
                    android:versionName="3.7.0">
                    <uses-sdk android:minSdkVersion="28" android:targetSdkVersion="35" />
                    <application android:label="PureStream" />
                </manifest>
            """.trimIndent(),
            outputApk = universalApkFile,
            minSdkVersion = null,
            targetSdkVersion = null
        )
        val universalManifestBytes = ZipFile(universalApkFile).use { z ->
            z.getInputStream(z.getEntry("AndroidManifest.xml")).use { it.readBytes() }
        }
        val universalBytes = buildMinimalApkZipBytes(
            includeManifest = true,
            nativeAbis = listOf("arm64-v8a", "x86_64"),
            manifestBytes = universalManifestBytes
        )

        data class Round24DensityScenario(
            val label: String,
            val deviceSdkInt: Int,
            val expectFallbackToUniversal: Boolean
        )

        val scenarios = listOf(
            Round24DensityScenario("api30_rel_fallback", deviceSdkInt = 30, expectFallbackToUniversal = true),
            Round24DensityScenario("api31_rel_fallback", deviceSdkInt = 31, expectFallbackToUniversal = true),
            Round24DensityScenario("api32_rel_fallback", deviceSdkInt = 32, expectFallbackToUniversal = true),
            Round24DensityScenario("api33_rel_accept", deviceSdkInt = 33, expectFallbackToUniversal = false),
            Round24DensityScenario("api34_rel_accept", deviceSdkInt = 34, expectFallbackToUniversal = false),
            Round24DensityScenario("api35_rel_accept", deviceSdkInt = 35, expectFallbackToUniversal = false)
        )

        for (scenario in scenarios) {
            val arm64AssetName = "PureStream-v3.7.0-arm64-v8a-release.apk"
            val universalAssetName = "PureStream-v3.7.0-universal-release.apk"
            val releaseJson = """
                {
                  "tag_name": "v3.7.0",
                  "name": "PureStream v3.7.0",
                  "draft": false,
                  "prerelease": false,
                  "assets": [
                    {
                      "id": 1701,
                      "name": "$arm64AssetName",
                      "size": ${codex150vs200Bytes.size},
                      "browser_download_url": "https://cdn.example.com/$arm64AssetName"
                    },
                    {
                      "id": 1702,
                      "name": "$universalAssetName",
                      "size": ${universalBytes.size},
                      "browser_download_url": "https://cdn.example.com/$universalAssetName"
                    }
                  ]
                }
            """.trimIndent()

            val requestedDownloads = ArrayList<String>()
            val client = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    val url = chain.request().url.toString()
                    when {
                        url.endsWith("/releases/latest") -> Response.Builder()
                            .request(chain.request())
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .body(releaseJson.toResponseBody("application/json".toMediaType()))
                            .build()

                        url.endsWith(arm64AssetName) -> {
                            requestedDownloads.add(arm64AssetName)
                            Response.Builder()
                                .request(chain.request())
                                .protocol(Protocol.HTTP_1_1)
                                .code(200)
                                .message("OK")
                                .body(codex150vs200Bytes.toResponseBody("application/vnd.android.package-archive".toMediaType()))
                                .build()
                        }

                        url.endsWith(universalAssetName) -> {
                            requestedDownloads.add(universalAssetName)
                            Response.Builder()
                                .request(chain.request())
                                .protocol(Protocol.HTTP_1_1)
                                .code(200)
                                .message("OK")
                                .body(universalBytes.toResponseBody("application/vnd.android.package-archive".toMediaType()))
                                .build()
                        }

                        else -> error("Unexpected URL: $url")
                    }
                }
                .build()

            val cacheDir = tempFolder.newFolder("codex_r24_18_${scenario.label}_${System.nanoTime()}")
            val updater = GithubReleaseUpdater(
                context = TestCacheContext(cacheDir),
                httpClient = client,
                currentVersionName = "1.0.0",
                apiBaseUrl = "https://api.github.com",
                supportedAbisProvider = { listOf("arm64-v8a") },
                deviceSdkIntProvider = { scenario.deviceSdkInt },
                deviceSdkCodenameProvider = { "REL" },
                deviceExtensionVersionProvider = { if (it == 30) 1 else 0 }
            )

            val info = updater.checkForUpdate(owner = "o", repo = "r").getOrThrow()
            assertEquals(arm64AssetName, info.apkAssetName)
            assertEquals(listOf(universalAssetName), info.fallbackApkCandidates.map { it.apkAssetName })

            val dlRes = updater.downloadUpdate(info)
            assertTrue("Expected downloadUpdate to succeed (${scenario.label}): ${dlRes.exceptionOrNull()}", dlRes.isSuccess)
            val ready = updater.state.value as UpdateDownloadState.ReadyToInstall
            if (scenario.expectFallbackToUniversal) {
                assertEquals(
                    "CRITICAL P2-9 (${scenario.label}): MUST reject ARM64 (150dpi=2) and fall back cleanly to universal",
                    listOf(arm64AssetName, universalAssetName),
                    requestedDownloads
                )
                assertEquals(universalAssetName, ready.info.apkAssetName)
                assertEquals(File(cacheDir, "updates/$universalAssetName"), ready.apkFile)
                assertFalse(File(cacheDir, "updates/$arm64AssetName").exists())
            } else {
                assertEquals(
                    "CRITICAL P2-9 (${scenario.label}): MUST accept ARM64 (200dpi=1) directly without fallback",
                    listOf(arm64AssetName),
                    requestedDownloads
                )
                assertEquals(arm64AssetName, ready.info.apkAssetName)
                assertEquals(File(cacheDir, "updates/$arm64AssetName"), ready.apkFile)
                assertFalse(File(cacheDir, "updates/$universalAssetName").exists())
            }
        }
    }

    @Test
    fun `validateApkArchive and downloadUpdate reject compressed or unaligned resources arsc on Android 11+ targeting R+ and fall back to universal APK`() = runBlocking {
        // Exact Codex Round 25 Finding #18 P2-3 Repro (AOSP ParsingPackageUtils.java#L555 /
        // DeferredError.RESOURCES_ARSC_COMPRESSED):
        // On Android 11+ (API 30+), APKs targeting API 30+ MUST store resources.arsc uncompressed
        // (STORED, method 0) AND with its Local File Header data offset 4-byte aligned.
        val aapt2Tools = findHostAapt2AndAndroidJar()
        assertNotNull("Expected host Android SDK aapt2 and android.jar for real SDK 37 resources.arsc alignment verification", aapt2Tools)
        val (aapt2, androidJar) = aapt2Tools!!
        val zipalign = findHostZipalign(aapt2)
        assertNotNull("Expected host Android SDK zipalign next to aapt2", zipalign)
        val apksigner = findHostApksigner(aapt2)
        assertNotNull("Expected host Android SDK apksigner next to aapt2", apksigner)

        val workDir = tempFolder.newFolder("codex_r26_18_p2_3_repro_${System.nanoTime()}")

        // 1. Compile REAL targetSdkVersion=35 APK with @integer <extension-sdk> using host SDK 37 aapt2
        val resDir = File(workDir, "res/values").apply { mkdirs() }
        File(resDir, "integers.xml").writeText(
            """
            <?xml version="1.0" encoding="utf-8"?>
            <resources>
                <integer name="ext_sdk">30</integer>
                <integer name="ext_ver">1</integer>
            </resources>
            """.trimIndent()
        )
        val compiledResZip = File(workDir, "compiled_res.zip")
        val compileProc = ProcessBuilder(
            aapt2.absolutePath,
            "compile",
            "--dir", File(workDir, "res").absolutePath,
            "-o", compiledResZip.absolutePath
        ).redirectErrorStream(true).start()
        val compileOut = compileProc.inputStream.bufferedReader(Charsets.UTF_8).readText()
        assertTrue("aapt2 compile timed out:\n$compileOut", compileProc.waitFor(30, TimeUnit.SECONDS))
        assertEquals("aapt2 compile failed:\n$compileOut", 0, compileProc.exitValue())

        val manifestXml = """
            <?xml version="1.0" encoding="utf-8"?>
            <manifest xmlns:android="http://schemas.android.com/apk/res/android"
                package="io.github.kasuganobot.stream"
                android:versionCode="38"
                android:versionName="3.8.0">
                <uses-sdk android:minSdkVersion="28" android:targetSdkVersion="35">
                    <extension-sdk android:sdkVersion="@integer/ext_sdk" android:minExtensionVersion="@integer/ext_ver" />
                </uses-sdk>
                <application android:label="PureStream" />
            </manifest>
        """.trimIndent()
        val manifestFile = File(workDir, "AndroidManifest.xml").apply { writeText(manifestXml) }
        val baseLinkedApk = File(workDir, "base_linked.apk")
        val linkProc = ProcessBuilder(
            aapt2.absolutePath,
            "link",
            "-I", androidJar.absolutePath,
            "--manifest", manifestFile.absolutePath,
            "-o", baseLinkedApk.absolutePath,
            compiledResZip.absolutePath
        ).redirectErrorStream(true).start()
        val linkOut = linkProc.inputStream.bufferedReader(Charsets.UTF_8).readText()
        assertTrue("aapt2 link timed out:\n$linkOut", linkProc.waitFor(30, TimeUnit.SECONDS))
        assertEquals("aapt2 link failed:\n$linkOut", 0, linkProc.exitValue())

        val realManifestBytes: ByteArray
        val realArscBytes: ByteArray
        ZipFile(baseLinkedApk).use { z ->
            realManifestBytes = z.getInputStream(z.getEntry("AndroidManifest.xml")).use { it.readBytes() }
            realArscBytes = z.getInputStream(z.getEntry("resources.arsc")).use { it.readBytes() }
        }

        // 2. Generate temp keystore and sign APKs with real host apksigner (APK Sig Block v1+v2+v3)
        val keytool = File(System.getProperty("java.home"), "bin/keytool")
        assertTrue("Expected keytool at ${keytool.absolutePath}", keytool.isFile && keytool.canExecute())
        val keystoreFile = File(workDir, "test_debug.p12")
        val keytoolProc = ProcessBuilder(
            keytool.absolutePath,
            "-genkeypair",
            "-storetype", "PKCS12",
            "-keystore", keystoreFile.absolutePath,
            "-storepass", "testpass",
            "-keypass", "testpass",
            "-alias", "testkey",
            "-keyalg", "RSA",
            "-keysize", "2048",
            "-validity", "365",
            "-dname", "CN=PureStreamTest,O=Test,C=US"
        ).redirectErrorStream(true).start()
        val keytoolOut = keytoolProc.inputStream.bufferedReader(Charsets.UTF_8).readText()
        assertTrue("keytool timed out:\n$keytoolOut", keytoolProc.waitFor(30, TimeUnit.SECONDS))
        assertEquals("keytool failed:\n$keytoolOut", 0, keytoolProc.exitValue())

        fun signApk(inputApk: File, signedApk: File, preserveAlignment: Boolean = true): File {
            val cmd = mutableListOf(
                apksigner!!.absolutePath,
                "sign",
                "--ks", keystoreFile.absolutePath,
                "--ks-type", "PKCS12",
                "--ks-pass", "pass:testpass",
                "--key-pass", "pass:testpass",
                "--ks-key-alias", "testkey"
            )
            if (preserveAlignment) {
                cmd += "--alignment-preserved"
            }
            cmd += listOf("--out", signedApk.absolutePath, inputApk.absolutePath)
            val pb = ProcessBuilder(cmd).redirectErrorStream(true)
            pb.environment()["JAVA_HOME"] = System.getProperty("java.home")
            val proc = pb.start()
            val out = proc.inputStream.bufferedReader(Charsets.UTF_8).readText()
            assertTrue("apksigner timed out:\n$out", proc.waitFor(30, TimeUnit.SECONDS))
            assertEquals("apksigner failed:\n$out", 0, proc.exitValue())
            assertTrue("Expected signed APK at ${signedApk.absolutePath}", signedApk.isFile)
            return signedApk
        }

        fun buildCandidateApk(
            name: String,
            arscMode: String, // "aligned", "deflated", "unaligned_75", "unaligned_77", "unaligned_78"
            nativeAbis: List<String> = listOf("arm64-v8a")
        ): File {
            val rawOut = ByteArrayOutputStream()
            ZipOutputStream(rawOut).use { zos ->
                when (arscMode) {
                    "aligned" -> {
                        zos.putNextEntry(ZipEntry("AndroidManifest.xml"))
                        zos.write(realManifestBytes)
                        zos.closeEntry()
                        writeStoredZipEntry(rawOut, zos, "resources.arsc", realArscBytes, alignTo = 0)
                    }
                    "deflated" -> {
                        zos.putNextEntry(ZipEntry("AndroidManifest.xml"))
                        zos.write(realManifestBytes)
                        zos.closeEntry()
                        val deflatedEntry = ZipEntry("resources.arsc").apply { method = ZipEntry.DEFLATED }
                        zos.putNextEntry(deflatedEntry)
                        zos.write(realArscBytes)
                        zos.closeEntry()
                    }
                    "unaligned_75", "unaligned_77", "unaligned_78" -> {
                        // Entry "a" (1-byte name, 30-byte LFH):
                        // - 0 bytes payload -> next LFH at 31 -> resources.arsc dataOffset = 31 + 30 + 14 = 75 (mod 4 == 3)
                        // - 2 bytes payload -> next LFH at 33 -> resources.arsc dataOffset = 33 + 30 + 14 = 77 (mod 4 == 1)
                        // - 3 bytes payload -> next LFH at 34 -> resources.arsc dataOffset = 34 + 30 + 14 = 78 (mod 4 == 2)
                        val prefixLen = when (arscMode) {
                            "unaligned_75" -> 0
                            "unaligned_77" -> 2
                            else -> 3
                        }
                        writeStoredZipEntry(rawOut, zos, "a", ByteArray(prefixLen), alignTo = 0)
                        writeStoredZipEntry(rawOut, zos, "resources.arsc", realArscBytes, alignTo = 0)
                        zos.putNextEntry(ZipEntry("AndroidManifest.xml"))
                        zos.write(realManifestBytes)
                        zos.closeEntry()
                    }
                    else -> error("Unknown mode: $arscMode")
                }
                for (abi in nativeAbis) {
                    zos.putNextEntry(ZipEntry("lib/$abi/libpurestream.so"))
                    zos.write(byteArrayOf(0x7F, 0x45, 0x4C, 0x46))
                    zos.closeEntry()
                }
            }
            val rawFile = File(workDir, "${name}_raw.apk").apply { writeBytes(rawOut.toByteArray()) }
            val preSignFile = if (arscMode == "aligned") {
                File(workDir, "${name}_aligned.apk").also { runHostZipalign(zipalign!!, rawFile, it) }
            } else {
                rawFile
            }
            return signApk(preSignFile, File(workDir, "${name}_signed.apk"))
        }

        val validControlApk = buildCandidateApk("valid_control", "aligned")
        val compressedArscApk = buildCandidateApk("compressed_arsc", "deflated")
        val unaligned75Apk = buildCandidateApk("unaligned_75", "unaligned_75")
        val unaligned77Apk = buildCandidateApk("unaligned_77", "unaligned_77")
        val unaligned78Apk = buildCandidateApk("unaligned_78", "unaligned_78")
        val universalFallbackApk = buildCandidateApk(
            "universal_fallback",
            "aligned",
            nativeAbis = listOf("arm64-v8a", "x86_64")
        )

        // 3. Verify raw ZIP Local File Header layout inspection on signed APKs (with APK Sig Block v2/v3)
        val controlLayout = GithubReleaseUpdater.inspectZipEntryStorageLayout(validControlApk, "resources.arsc")
        assertNotNull(controlLayout)
        assertNull(controlLayout!!.error)
        assertEquals(ZipEntry.STORED, controlLayout.centralMethod)
        assertEquals(ZipEntry.STORED, controlLayout.localMethod)
        assertEquals(0L, controlLayout.dataOffset % 4L)

        val compressedLayout = GithubReleaseUpdater.inspectZipEntryStorageLayout(compressedArscApk, "resources.arsc")
        assertNotNull(compressedLayout)
        assertNull(compressedLayout!!.error)
        assertEquals(ZipEntry.DEFLATED, compressedLayout.centralMethod)
        assertEquals(ZipEntry.DEFLATED, compressedLayout.localMethod)

        val layout75 = GithubReleaseUpdater.inspectZipEntryStorageLayout(unaligned75Apk, "resources.arsc")
        assertNotNull(layout75)
        assertNull(layout75!!.error)
        assertEquals(ZipEntry.STORED, layout75.centralMethod)
        assertEquals(ZipEntry.STORED, layout75.localMethod)
        assertEquals("Exact Codex repro requires resources.arsc dataOffset == 75", 75L, layout75.dataOffset)

        val layout77 = GithubReleaseUpdater.inspectZipEntryStorageLayout(unaligned77Apk, "resources.arsc")!!
        assertEquals(77L, layout77.dataOffset)
        val layout78 = GithubReleaseUpdater.inspectZipEntryStorageLayout(unaligned78Apk, "resources.arsc")!!
        assertEquals(78L, layout78.dataOffset)

        // 4. Direct validateApkArchive verification across API 30, 34, 35
        for (api in listOf(30, 34, 35)) {
            assertNull(
                "Valid aligned STORED control APK MUST be accepted on API $api",
                GithubReleaseUpdater.validateApkArchive(
                    validControlApk,
                    supportedAbis = listOf("arm64-v8a"),
                    deviceSdkInt = api,
                    deviceSdkCodename = "REL",
                    deviceExtensionVersion = { if (it == 30) 1 else 0 }
                )
            )
            val compErr = GithubReleaseUpdater.validateApkArchive(
                compressedArscApk,
                supportedAbis = listOf("arm64-v8a"),
                deviceSdkInt = api,
                deviceSdkCodename = "REL",
                deviceExtensionVersion = { if (it == 30) 1 else 0 }
            )
            assertNotNull("Compressed resources.arsc MUST be rejected on API $api", compErr)
            assertTrue("Expected compressed resources.arsc error on API $api, got: $compErr", compErr!!.contains("resources.arsc") && compErr.contains("压缩"))

            for ((expectedOff, unalignedApk) in listOf(75L to unaligned75Apk, 77L to unaligned77Apk, 78L to unaligned78Apk)) {
                val alignErr = GithubReleaseUpdater.validateApkArchive(
                    unalignedApk,
                    supportedAbis = listOf("arm64-v8a"),
                    deviceSdkInt = api,
                    deviceSdkCodename = "REL",
                    deviceExtensionVersion = { if (it == 30) 1 else 0 }
                )
                assertNotNull("Unaligned resources.arsc (offset=$expectedOff) MUST be rejected on API $api", alignErr)
                assertTrue(
                    "Expected alignment error mentioning offset $expectedOff on API $api, got: $alignErr",
                    alignErr!!.contains("resources.arsc") && alignErr.contains("$expectedOff") && alignErr.contains("4 字节对齐")
                )
            }
        }

        // 5. End-to-end checkForUpdate + downloadUpdate fallback matrix
        data class ArscFallbackScenario(
            val label: String,
            val primaryApk: File,
            val deviceSdkInt: Int,
            val expectFallbackToUniversal: Boolean
        )

        val universalBytes = universalFallbackApk.readBytes()
        val scenarios = listOf(
            ArscFallbackScenario("control_api30_accept", validControlApk, 30, expectFallbackToUniversal = false),
            ArscFallbackScenario("control_api34_accept", validControlApk, 34, expectFallbackToUniversal = false),
            ArscFallbackScenario("control_api35_accept", validControlApk, 35, expectFallbackToUniversal = false),
            ArscFallbackScenario("compressed_api30_fallback", compressedArscApk, 30, expectFallbackToUniversal = true),
            ArscFallbackScenario("compressed_api34_fallback", compressedArscApk, 34, expectFallbackToUniversal = true),
            ArscFallbackScenario("compressed_api35_fallback", compressedArscApk, 35, expectFallbackToUniversal = true),
            ArscFallbackScenario("unaligned75_api30_fallback", unaligned75Apk, 30, expectFallbackToUniversal = true),
            ArscFallbackScenario("unaligned75_api34_fallback", unaligned75Apk, 34, expectFallbackToUniversal = true),
            ArscFallbackScenario("unaligned75_api35_fallback", unaligned75Apk, 35, expectFallbackToUniversal = true),
            ArscFallbackScenario("compressed_api29_accept", compressedArscApk, 29, expectFallbackToUniversal = false),
            ArscFallbackScenario("unaligned75_api29_accept", unaligned75Apk, 29, expectFallbackToUniversal = false)
        )

        for (scenario in scenarios) {
            val primaryBytes = scenario.primaryApk.readBytes()
            val arm64AssetName = "PureStream-v3.8.0-arm64-v8a-release.apk"
            val universalAssetName = "PureStream-v3.8.0-universal-release.apk"
            val releaseJson = """
                {
                  "tag_name": "v3.8.0",
                  "name": "PureStream v3.8.0",
                  "draft": false,
                  "prerelease": false,
                  "assets": [
                    {
                      "id": 1801,
                      "name": "$arm64AssetName",
                      "size": ${primaryBytes.size},
                      "browser_download_url": "https://cdn.example.com/$arm64AssetName"
                    },
                    {
                      "id": 1802,
                      "name": "$universalAssetName",
                      "size": ${universalBytes.size},
                      "browser_download_url": "https://cdn.example.com/$universalAssetName"
                    }
                  ]
                }
            """.trimIndent()

            val requestedDownloads = ArrayList<String>()
            val client = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    val url = chain.request().url.toString()
                    when {
                        url.endsWith("/releases/latest") -> Response.Builder()
                            .request(chain.request())
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .body(releaseJson.toResponseBody("application/json".toMediaType()))
                            .build()

                        url.endsWith(arm64AssetName) -> {
                            requestedDownloads.add(arm64AssetName)
                            Response.Builder()
                                .request(chain.request())
                                .protocol(Protocol.HTTP_1_1)
                                .code(200)
                                .message("OK")
                                .body(primaryBytes.toResponseBody("application/vnd.android.package-archive".toMediaType()))
                                .build()
                        }

                        url.endsWith(universalAssetName) -> {
                            requestedDownloads.add(universalAssetName)
                            Response.Builder()
                                .request(chain.request())
                                .protocol(Protocol.HTTP_1_1)
                                .code(200)
                                .message("OK")
                                .body(universalBytes.toResponseBody("application/vnd.android.package-archive".toMediaType()))
                                .build()
                        }

                        else -> error("Unexpected URL: $url")
                    }
                }
                .build()

            val cacheDir = tempFolder.newFolder("codex_r26_18_${scenario.label}_${System.nanoTime()}")
            val updater = GithubReleaseUpdater(
                context = TestCacheContext(cacheDir),
                httpClient = client,
                currentVersionName = "1.0.0",
                apiBaseUrl = "https://api.github.com",
                supportedAbisProvider = { listOf("arm64-v8a") },
                deviceSdkIntProvider = { scenario.deviceSdkInt },
                deviceSdkCodenameProvider = { "REL" },
                deviceExtensionVersionProvider = { if (it == 30) 1 else 0 }
            )

            val info = updater.checkForUpdate(owner = "o", repo = "r").getOrThrow()
            assertEquals(arm64AssetName, info.apkAssetName)
            assertEquals(listOf(universalAssetName), info.fallbackApkCandidates.map { it.apkAssetName })

            val dlRes = updater.downloadUpdate(info)
            assertTrue("Expected downloadUpdate to succeed (${scenario.label}): ${dlRes.exceptionOrNull()}", dlRes.isSuccess)
            val ready = updater.state.value as UpdateDownloadState.ReadyToInstall
            if (scenario.expectFallbackToUniversal) {
                assertEquals(
                    "CRITICAL P2-3 (${scenario.label}): MUST reject broken ARM64 APK and fall back cleanly to universal",
                    listOf(arm64AssetName, universalAssetName),
                    requestedDownloads
                )
                assertEquals(universalAssetName, ready.info.apkAssetName)
                assertEquals(File(cacheDir, "updates/$universalAssetName"), ready.apkFile)
                assertFalse(File(cacheDir, "updates/$arm64AssetName").exists())
            } else {
                assertEquals(
                    "CRITICAL P2-3 (${scenario.label}): MUST accept ARM64 APK directly without fallback",
                    listOf(arm64AssetName),
                    requestedDownloads
                )
                assertEquals(arm64AssetName, ready.info.apkAssetName)
                assertEquals(File(cacheDir, "updates/$arm64AssetName"), ready.apkFile)
                assertFalse(File(cacheDir, "updates/$universalAssetName").exists())
            }
        }
    }

    @Test
    fun `validateApkArchive enforces R+ resources arsc applicability boundaries and raw ZIP Local File Header layout edge cases`() {
        val workDir = tempFolder.newFolder("codex_r26_18_p2_3_edges_${System.nanoTime()}")
        val androidNs = "http://schemas.android.com/apk/res/android"

        // Minimal synthetic resources.arsc payload (valid RES_TABLE_TYPE header + 40 bytes)
        val sampleArscBytes = ByteArray(40).apply {
            this[0] = 0x02; this[1] = 0x00 // RES_TABLE_TYPE
            this[2] = 0x0C; this[3] = 0x00 // headerSize = 12
            this[4] = 40 // chunkSize = 40
        }

        // Low-level raw ZIP writer allowing exact control over LFH extra vs CD extra, CD/LFH
        // methods, duplicate entries, EOCD comment with decoy signature, and ZIP64 records.
        data class RawZipSpec(
            val name: String,
            val data: ByteArray,
            val cdMethod: Int = ZipEntry.STORED,
            val localMethod: Int = cdMethod,
            val localExtra: ByteArray = ByteArray(0),
            val cdExtra: ByteArray = ByteArray(0),
            val forceZip64Entry: Boolean = false
        )

        fun putU16(out: ByteArrayOutputStream, v: Int) {
            out.write(v and 0xFF); out.write((v ushr 8) and 0xFF)
        }
        fun putU32(out: ByteArrayOutputStream, v: Long) {
            out.write((v and 0xFF).toInt())
            out.write(((v ushr 8) and 0xFF).toInt())
            out.write(((v ushr 16) and 0xFF).toInt())
            out.write(((v ushr 24) and 0xFF).toInt())
        }
        fun putU64(out: ByteArrayOutputStream, v: Long) {
            putU32(out, v and 0xFFFF_FFFFL)
            putU32(out, (v ushr 32) and 0xFFFF_FFFFL)
        }
        fun deflateRaw(input: ByteArray): ByteArray {
            val deflater = Deflater(Deflater.DEFAULT_COMPRESSION, true)
            deflater.setInput(input)
            deflater.finish()
            val out = ByteArrayOutputStream()
            val buf = ByteArray(1024)
            while (!deflater.finished()) {
                val n = deflater.deflate(buf)
                if (n > 0) out.write(buf, 0, n)
            }
            deflater.end()
            return out.toByteArray()
        }

        fun writeRawZip(
            fileName: String,
            entries: List<RawZipSpec>,
            zipComment: ByteArray = ByteArray(0),
            useZip64Eocd: Boolean = false
        ): File {
            val out = ByteArrayOutputStream()
            val cd = ByteArrayOutputStream()
            for (spec in entries) {
                val nameBytes = spec.name.toByteArray(Charsets.UTF_8)
                val crc = CRC32().apply { update(spec.data) }.value
                val payload = if (spec.cdMethod == ZipEntry.DEFLATED || spec.localMethod == ZipEntry.DEFLATED) {
                    deflateRaw(spec.data)
                } else {
                    spec.data
                }
                val compSize = payload.size.toLong()
                val uncompSize = spec.data.size.toLong()
                val lfhOffset = out.size().toLong()

                // Local File Header
                putU32(out, 0x04034b50L)
                putU16(out, if (spec.forceZip64Entry) 45 else 20)
                putU16(out, 0) // gpFlag
                putU16(out, spec.localMethod)
                putU16(out, 0); putU16(out, 0) // time/date
                putU32(out, crc)
                putU32(out, compSize)
                putU32(out, uncompSize)
                putU16(out, nameBytes.size)
                putU16(out, spec.localExtra.size)
                out.write(nameBytes)
                out.write(spec.localExtra)
                out.write(payload)

                // Central Directory Header (optional ZIP64 0x0001 extra block)
                val effectiveCdExtra = if (spec.forceZip64Entry) {
                    ByteArrayOutputStream().apply {
                        write(spec.cdExtra)
                        putU16(this, 0x0001) // ZIP64 extra header ID
                        putU16(this, 24) // uncomp(8) + comp(8) + offset(8)
                        putU64(this, uncompSize)
                        putU64(this, compSize)
                        putU64(this, lfhOffset)
                    }.toByteArray()
                } else {
                    spec.cdExtra
                }

                putU32(cd, 0x02014b50L)
                putU16(cd, if (spec.forceZip64Entry) 45 else 20)
                putU16(cd, if (spec.forceZip64Entry) 45 else 20)
                putU16(cd, 0)
                putU16(cd, spec.cdMethod)
                putU16(cd, 0); putU16(cd, 0)
                putU32(cd, crc)
                putU32(cd, if (spec.forceZip64Entry) 0xFFFFFFFFL else compSize)
                putU32(cd, if (spec.forceZip64Entry) 0xFFFFFFFFL else uncompSize)
                putU16(cd, nameBytes.size)
                putU16(cd, effectiveCdExtra.size)
                putU16(cd, 0) // comment len
                putU16(cd, 0) // disk start
                putU16(cd, 0) // internal attr
                putU32(cd, 0) // external attr
                putU32(cd, if (spec.forceZip64Entry) 0xFFFFFFFFL else lfhOffset)
                cd.write(nameBytes)
                cd.write(effectiveCdExtra)
            }

            val cdBytes = cd.toByteArray()
            val cdOffset = out.size().toLong()
            val cdSize = cdBytes.size.toLong()
            out.write(cdBytes)

            if (useZip64Eocd) {
                val zip64EocdOffset = out.size().toLong()
                // ZIP64 EOCD Record (56 bytes)
                putU32(out, 0x06064b50L)
                putU64(out, 44L)
                putU16(out, 45); putU16(out, 45)
                putU32(out, 0L); putU32(out, 0L)
                putU64(out, entries.size.toLong())
                putU64(out, entries.size.toLong())
                putU64(out, cdSize)
                putU64(out, cdOffset)
                // ZIP64 EOCD Locator (20 bytes)
                putU32(out, 0x07064b50L)
                putU32(out, 0L)
                putU64(out, zip64EocdOffset)
                putU32(out, 1L)
            }

            // Standard EOCD (22 + commentLen)
            putU32(out, 0x06054b50L)
            putU16(out, 0); putU16(out, 0)
            putU16(out, entries.size)
            putU16(out, entries.size)
            putU32(out, if (useZip64Eocd) 0xFFFFFFFFL else cdSize)
            putU32(out, if (useZip64Eocd) 0xFFFFFFFFL else cdOffset)
            putU16(out, zipComment.size)
            out.write(zipComment)

            return File(workDir, "$fileName.apk").apply { writeBytes(out.toByteArray()) }
        }

        fun manifestWithSdk(
            minSdkInt: Int? = 28,
            minSdkCodename: String? = null,
            targetSdkInt: Int? = 35,
            targetSdkCodename: String? = null
        ): ByteArray {
            val attrs = mutableListOf<AxmlAttrSpec>()
            if (minSdkCodename != null) {
                attrs += AxmlAttrSpec(namespace = androidNs, name = "minSdkVersion", resId = 0x0101020c, stringValue = minSdkCodename)
            } else if (minSdkInt != null) {
                attrs += AxmlAttrSpec(namespace = androidNs, name = "minSdkVersion", resId = 0x0101020c, intValue = minSdkInt)
            }
            if (targetSdkCodename != null) {
                attrs += AxmlAttrSpec(namespace = androidNs, name = "targetSdkVersion", resId = 0x01010270, stringValue = targetSdkCodename)
            } else if (targetSdkInt != null) {
                attrs += AxmlAttrSpec(namespace = androidNs, name = "targetSdkVersion", resId = 0x01010270, intValue = targetSdkInt)
            }
            return buildBinaryAndroidManifest(usesSdkElements = listOf(null to attrs))
        }

        fun makeApkPair(namePrefix: String, manifest: ByteArray): Triple<File, File, File> {
            val manifestEntry = RawZipSpec("AndroidManifest.xml", manifest, cdMethod = ZipEntry.DEFLATED)
            // Aligned STORED (first entry "a" len 1 -> offset 31, LFH extra 1B -> dataOffset = 76)
            val aligned = writeRawZip(
                "${namePrefix}_aligned",
                listOf(
                    RawZipSpec("a", ByteArray(0), cdMethod = ZipEntry.STORED),
                    RawZipSpec("resources.arsc", sampleArscBytes, cdMethod = ZipEntry.STORED, localExtra = ByteArray(1)),
                    manifestEntry
                )
            )
            // Compressed DEFLATED
            val compressed = writeRawZip(
                "${namePrefix}_compressed",
                listOf(
                    RawZipSpec("resources.arsc", sampleArscBytes, cdMethod = ZipEntry.DEFLATED),
                    manifestEntry
                )
            )
            // Unaligned STORED (dataOffset = 75)
            val unaligned = writeRawZip(
                "${namePrefix}_unaligned",
                listOf(
                    RawZipSpec("a", ByteArray(0), cdMethod = ZipEntry.STORED),
                    RawZipSpec("resources.arsc", sampleArscBytes, cdMethod = ZipEntry.STORED),
                    manifestEntry
                )
            )
            return Triple(aligned, compressed, unaligned)
        }

        // 1. Applicability controls
        // 1a. deviceSdkInt = 28 & 29 (Android 9/10) with targetSdk=35 -> NOT enforced (ACCEPTED!)
        val (_, target35Comp, target35Unaligned) = makeApkPair("target35", manifestWithSdk(minSdkInt = 28, targetSdkInt = 35))
        for (oldApi in listOf(28, 29)) {
            assertNull("API $oldApi MUST accept compressed resources.arsc", GithubReleaseUpdater.validateApkArchive(target35Comp, supportedAbis = listOf("arm64-v8a"), deviceSdkInt = oldApi, deviceSdkCodename = "REL"))
            assertNull("API $oldApi MUST accept unaligned resources.arsc", GithubReleaseUpdater.validateApkArchive(target35Unaligned, supportedAbis = listOf("arm64-v8a"), deviceSdkInt = oldApi, deviceSdkCodename = "REL"))
        }

        // 1b. deviceSdkInt = 30, 34, 35 with targetSdk = 29 -> NOT enforced (ACCEPTED!)
        val (_, target29Comp, target29Unaligned) = makeApkPair("target29", manifestWithSdk(minSdkInt = 28, targetSdkInt = 29))
        for (api in listOf(30, 34, 35)) {
            assertNull("targetSdk=29 on API $api MUST accept compressed resources.arsc", GithubReleaseUpdater.validateApkArchive(target29Comp, supportedAbis = listOf("arm64-v8a"), deviceSdkInt = api, deviceSdkCodename = "REL"))
            assertNull("targetSdk=29 on API $api MUST accept unaligned resources.arsc", GithubReleaseUpdater.validateApkArchive(target29Unaligned, supportedAbis = listOf("arm64-v8a"), deviceSdkInt = api, deviceSdkCodename = "REL"))
        }

        // 1c. Omitted targetSdkVersion inherits minSdkVersion: minSdk=29 accepted vs minSdk=30 rejected on API 30!
        val (_, min29OmittedComp, min29OmittedUnaligned) = makeApkPair("min29_omitted", manifestWithSdk(minSdkInt = 29, targetSdkInt = null))
        assertNull("minSdk=29 (omitted targetSdk) on API 30 MUST accept compressed resources.arsc", GithubReleaseUpdater.validateApkArchive(min29OmittedComp, supportedAbis = listOf("arm64-v8a"), deviceSdkInt = 30, deviceSdkCodename = "REL"))
        assertNull("minSdk=29 (omitted targetSdk) on API 30 MUST accept unaligned resources.arsc", GithubReleaseUpdater.validateApkArchive(min29OmittedUnaligned, supportedAbis = listOf("arm64-v8a"), deviceSdkInt = 30, deviceSdkCodename = "REL"))

        val (min30OmittedAligned, min30OmittedComp, min30OmittedUnaligned) = makeApkPair("min30_omitted", manifestWithSdk(minSdkInt = 30, targetSdkInt = null))
        assertNull("minSdk=30 (omitted targetSdk) aligned STORED MUST pass on API 30", GithubReleaseUpdater.validateApkArchive(min30OmittedAligned, supportedAbis = listOf("arm64-v8a"), deviceSdkInt = 30, deviceSdkCodename = "REL"))
        assertNotNull("minSdk=30 (omitted targetSdk) compressed MUST be rejected on API 30", GithubReleaseUpdater.validateApkArchive(min30OmittedComp, supportedAbis = listOf("arm64-v8a"), deviceSdkInt = 30, deviceSdkCodename = "REL"))
        assertNotNull("minSdk=30 (omitted targetSdk) unaligned MUST be rejected on API 30", GithubReleaseUpdater.validateApkArchive(min30OmittedUnaligned, supportedAbis = listOf("arm64-v8a"), deviceSdkInt = 30, deviceSdkCodename = "REL"))

        // 1d. Preview targetSdkCodename = "Baklava" (no numeric targetSdk) on API 35 Baklava -> ENFORCED!
        val (previewTargetAligned, previewTargetComp, previewTargetUnaligned) = makeApkPair(
            "preview_target_baklava",
            manifestWithSdk(minSdkInt = 28, targetSdkInt = null, targetSdkCodename = "Baklava")
        )
        assertNull("Preview targetSdkCodename=Baklava aligned STORED MUST pass", GithubReleaseUpdater.validateApkArchive(previewTargetAligned, supportedAbis = listOf("arm64-v8a"), deviceSdkInt = 35, deviceSdkCodename = "Baklava"))
        assertNotNull("Preview targetSdkCodename=Baklava compressed MUST be rejected", GithubReleaseUpdater.validateApkArchive(previewTargetComp, supportedAbis = listOf("arm64-v8a"), deviceSdkInt = 35, deviceSdkCodename = "Baklava"))
        assertNotNull("Preview targetSdkCodename=Baklava unaligned MUST be rejected", GithubReleaseUpdater.validateApkArchive(previewTargetUnaligned, supportedAbis = listOf("arm64-v8a"), deviceSdkInt = 35, deviceSdkCodename = "Baklava"))

        // 1e. Preview minSdkCodename = "Baklava" with omitted targetSdk on API 35 Baklava -> ENFORCED!
        val (previewMinAligned, previewMinComp, previewMinUnaligned) = makeApkPair(
            "preview_min_baklava",
            manifestWithSdk(minSdkInt = null, minSdkCodename = "Baklava", targetSdkInt = null, targetSdkCodename = null)
        )
        assertNull("Preview minSdkCodename=Baklava (omitted targetSdk) aligned STORED MUST pass", GithubReleaseUpdater.validateApkArchive(previewMinAligned, supportedAbis = listOf("arm64-v8a"), deviceSdkInt = 35, deviceSdkCodename = "Baklava"))
        assertNotNull("Preview minSdkCodename=Baklava (omitted targetSdk) compressed MUST be rejected", GithubReleaseUpdater.validateApkArchive(previewMinComp, supportedAbis = listOf("arm64-v8a"), deviceSdkInt = 35, deviceSdkCodename = "Baklava"))
        assertNotNull("Preview minSdkCodename=Baklava (omitted targetSdk) unaligned MUST be rejected", GithubReleaseUpdater.validateApkArchive(previewMinUnaligned, supportedAbis = listOf("arm64-v8a"), deviceSdkInt = 35, deviceSdkCodename = "Baklava"))

        // 1f. Target API 35 APK with NO root resources.arsc (even with compressed assets/resources.arsc) -> ACCEPTED!
        val noArscApk = writeRawZip(
            "no_root_arsc",
            listOf(
                RawZipSpec("AndroidManifest.xml", manifestWithSdk(minSdkInt = 28, targetSdkInt = 35), cdMethod = ZipEntry.DEFLATED),
                RawZipSpec("assets/resources.arsc", sampleArscBytes, cdMethod = ZipEntry.DEFLATED)
            )
        )
        assertNull("APK without root resources.arsc MUST be accepted on API 35", GithubReleaseUpdater.validateApkArchive(noArscApk, supportedAbis = listOf("arm64-v8a"), deviceSdkInt = 35, deviceSdkCodename = "REL"))
        assertNull("inspectZipEntryStorageLayout MUST return null when entry does not exist", GithubReleaseUpdater.inspectZipEntryStorageLayout(noArscApk, "resources.arsc"))

        // 2. Adversarial raw ZIP binary layout edge cases
        val manifest35 = manifestWithSdk(minSdkInt = 28, targetSdkInt = 35)
        val manifest35Entry = RawZipSpec("AndroidManifest.xml", manifest35, cdMethod = ZipEntry.DEFLATED)

        // 2a. LFH-only alignment (aapt2/zipalign style): cdExtra=0B, localExtra=1B -> dataOffset = 76 (aligned) -> ACCEPTED!
        val lfhOnlyAlignedApk = writeRawZip(
            "lfh_only_aligned",
            listOf(
                RawZipSpec("a", ByteArray(0), cdMethod = ZipEntry.STORED),
                RawZipSpec("resources.arsc", sampleArscBytes, cdMethod = ZipEntry.STORED, localExtra = ByteArray(1), cdExtra = ByteArray(0)),
                manifest35Entry
            )
        )
        assertEquals(76L, GithubReleaseUpdater.inspectZipEntryStorageLayout(lfhOnlyAlignedApk, "resources.arsc")!!.dataOffset)
        assertNull("LFH-only 4-byte alignment (cdExtra=0, localExtra=1) MUST be accepted", GithubReleaseUpdater.validateApkArchive(lfhOnlyAlignedApk, supportedAbis = listOf("arm64-v8a"), deviceSdkInt = 35, deviceSdkCodename = "REL"))

        // 2b. Tricky CD-extra alignment spoof: cdExtra=5B (valid TLV block; 31+30+14+5=80 aligned!),
        //     yet localExtra=0B so actual LFH dataOffset = 75 (75 % 4 == 3) -> MUST be REJECTED!
        val spoofCdExtra = byteArrayOf(0x99.toByte(), 0x99.toByte(), 0x01, 0x00, 0x00)
        val cdExtraSpoofApk = writeRawZip(
            "cd_extra_spoof",
            listOf(
                RawZipSpec("a", ByteArray(0), cdMethod = ZipEntry.STORED),
                RawZipSpec("resources.arsc", sampleArscBytes, cdMethod = ZipEntry.STORED, localExtra = ByteArray(0), cdExtra = spoofCdExtra),
                manifest35Entry
            )
        )
        val spoofLayout = GithubReleaseUpdater.inspectZipEntryStorageLayout(cdExtraSpoofApk, "resources.arsc")!!
        assertEquals("MUST compute dataOffset from LFH extra (0), ignoring CD extra (5)", 75L, spoofLayout.dataOffset)
        val spoofErr = GithubReleaseUpdater.validateApkArchive(cdExtraSpoofApk, supportedAbis = listOf("arm64-v8a"), deviceSdkInt = 35, deviceSdkCodename = "REL")
        assertNotNull("CD-extra spoofed unaligned APK MUST be rejected on API 35", spoofErr)
        assertTrue("Expected unaligned offset 75 error, got: $spoofErr", spoofErr!!.contains("75") && spoofErr.contains("4 字节对齐"))

        // 2c. CD vs LFH compression method mismatch (both directions) -> REJECTED!
        val cdStoredLfhDeflatedApk = writeRawZip(
            "cd_stored_lfh_deflated",
            listOf(
                RawZipSpec("a", ByteArray(0), cdMethod = ZipEntry.STORED),
                RawZipSpec("resources.arsc", sampleArscBytes, cdMethod = ZipEntry.STORED, localMethod = ZipEntry.DEFLATED, localExtra = ByteArray(1)),
                manifest35Entry
            )
        )
        assertNotNull("CD=STORED / LFH=DEFLATED mismatch MUST be rejected", GithubReleaseUpdater.validateApkArchive(cdStoredLfhDeflatedApk, supportedAbis = listOf("arm64-v8a"), deviceSdkInt = 35, deviceSdkCodename = "REL"))

        val cdDeflatedLfhStoredApk = writeRawZip(
            "cd_deflated_lfh_stored",
            listOf(
                RawZipSpec("a", ByteArray(0), cdMethod = ZipEntry.STORED),
                RawZipSpec("resources.arsc", sampleArscBytes, cdMethod = ZipEntry.DEFLATED, localMethod = ZipEntry.STORED, localExtra = ByteArray(1)),
                manifest35Entry
            )
        )
        assertNotNull("CD=DEFLATED / LFH=STORED mismatch MUST be rejected", GithubReleaseUpdater.validateApkArchive(cdDeflatedLfhStoredApk, supportedAbis = listOf("arm64-v8a"), deviceSdkInt = 35, deviceSdkCodename = "REL"))

        // 2d. Duplicate resources.arsc entries (good-then-bad AND bad-then-good) -> BOTH REJECTED!
        val dupGoodThenBadApk = writeRawZip(
            "dup_good_then_bad",
            listOf(
                RawZipSpec("a", ByteArray(0), cdMethod = ZipEntry.STORED),
                RawZipSpec("resources.arsc", sampleArscBytes, cdMethod = ZipEntry.STORED, localExtra = ByteArray(1)), // dataOffset=76 (aligned)
                RawZipSpec("resources.arsc", sampleArscBytes, cdMethod = ZipEntry.DEFLATED), // compressed duplicate!
                manifest35Entry
            )
        )
        assertNotNull("Duplicate resources.arsc (aligned then compressed) MUST be rejected", GithubReleaseUpdater.validateApkArchive(dupGoodThenBadApk, supportedAbis = listOf("arm64-v8a"), deviceSdkInt = 35, deviceSdkCodename = "REL"))

        val dupBadThenGoodApk = writeRawZip(
            "dup_bad_then_good",
            listOf(
                RawZipSpec("a", ByteArray(0), cdMethod = ZipEntry.STORED),
                RawZipSpec("resources.arsc", sampleArscBytes, cdMethod = ZipEntry.STORED, localExtra = ByteArray(0)), // dataOffset=75 (unaligned!)
                RawZipSpec("b", ByteArray(0), cdMethod = ZipEntry.STORED),
                RawZipSpec("resources.arsc", sampleArscBytes, cdMethod = ZipEntry.STORED, localExtra = ByteArray(2)), // aligned duplicate!
                manifest35Entry
            )
        )
        assertNotNull("Duplicate resources.arsc (unaligned then aligned) MUST be rejected", GithubReleaseUpdater.validateApkArchive(dupBadThenGoodApk, supportedAbis = listOf("arm64-v8a"), deviceSdkInt = 35, deviceSdkCodename = "REL"))

        // 2e. ZIP EOCD comment containing decoy 0x06054b50 signature bytes -> parser locates real EOCD!
        val decoyComment = byteArrayOf(
            0x50, 0x4B, 0x05, 0x06, 0x00, 0x00, 0x00, 0x00,
            0x01, 0x00, 0x01, 0x00, 0x10, 0x00, 0x00, 0x00,
            0x00, 0x00, 0x00, 0x00, 0x09, 0x00, // mismatched commentLen (9 != 4 remaining bytes)
            0x41, 0x42, 0x43, 0x44
        )
        val decoyCommentAlignedApk = writeRawZip(
            "decoy_comment_aligned",
            listOf(
                RawZipSpec("a", ByteArray(0), cdMethod = ZipEntry.STORED),
                RawZipSpec("resources.arsc", sampleArscBytes, cdMethod = ZipEntry.STORED, localExtra = ByteArray(1)),
                manifest35Entry
            ),
            zipComment = decoyComment
        )
        assertNull("Valid aligned APK with decoy EOCD signature in comment MUST pass", GithubReleaseUpdater.validateApkArchive(decoyCommentAlignedApk, supportedAbis = listOf("arm64-v8a"), deviceSdkInt = 35, deviceSdkCodename = "REL"))

        val decoyCommentUnalignedApk = writeRawZip(
            "decoy_comment_unaligned",
            listOf(
                RawZipSpec("a", ByteArray(0), cdMethod = ZipEntry.STORED),
                RawZipSpec("resources.arsc", sampleArscBytes, cdMethod = ZipEntry.STORED, localExtra = ByteArray(0)),
                manifest35Entry
            ),
            zipComment = decoyComment
        )
        assertNotNull("Unaligned APK with decoy EOCD signature in comment MUST be rejected", GithubReleaseUpdater.validateApkArchive(decoyCommentUnalignedApk, supportedAbis = listOf("arm64-v8a"), deviceSdkInt = 35, deviceSdkCodename = "REL"))

        // 2f. ZIP64 EOCD + ZIP64 Locator + ZIP64 0x0001 CD extra block
        val zip64AlignedApk = writeRawZip(
            "zip64_aligned",
            listOf(
                RawZipSpec("a", ByteArray(0), cdMethod = ZipEntry.STORED),
                RawZipSpec("resources.arsc", sampleArscBytes, cdMethod = ZipEntry.STORED, localExtra = ByteArray(1), forceZip64Entry = true),
                manifest35Entry
            ),
            useZip64Eocd = true
        )
        val zip64AlignedLayout = GithubReleaseUpdater.inspectZipEntryStorageLayout(zip64AlignedApk, "resources.arsc")!!
        assertNull("ZIP64 aligned layout must parse cleanly: ${zip64AlignedLayout.error}", zip64AlignedLayout.error)
        assertEquals(76L, zip64AlignedLayout.dataOffset)
        assertNull("ZIP64 aligned APK MUST pass validateApkArchive", GithubReleaseUpdater.validateApkArchive(zip64AlignedApk, supportedAbis = listOf("arm64-v8a"), deviceSdkInt = 35, deviceSdkCodename = "REL"))

        val zip64UnalignedApk = writeRawZip(
            "zip64_unaligned",
            listOf(
                RawZipSpec("a", ByteArray(0), cdMethod = ZipEntry.STORED),
                RawZipSpec("resources.arsc", sampleArscBytes, cdMethod = ZipEntry.STORED, localExtra = ByteArray(0), forceZip64Entry = true),
                manifest35Entry
            ),
            useZip64Eocd = true
        )
        val zip64UnalignedLayout = GithubReleaseUpdater.inspectZipEntryStorageLayout(zip64UnalignedApk, "resources.arsc")!!
        assertNull("ZIP64 unaligned layout must parse cleanly: ${zip64UnalignedLayout.error}", zip64UnalignedLayout.error)
        assertEquals(75L, zip64UnalignedLayout.dataOffset)
        assertNotNull("ZIP64 unaligned APK MUST be rejected by validateApkArchive", GithubReleaseUpdater.validateApkArchive(zip64UnalignedApk, supportedAbis = listOf("arm64-v8a"), deviceSdkInt = 35, deviceSdkCodename = "REL"))
    }

    @Test
    fun `validateApkArchive and downloadUpdate reject duplicate resources arsc or AndroidManifest and ZIP LFH filename mismatches across all API levels`() = runBlocking {
        // Exact Codex Round 26 Finding #18 P2-4 Repro (AOSP system/core/libziparchive/zip_archive.cc):
        // Android's libziparchive / aapt2 rejects APKs with:
        //   1. Duplicate exact Central Directory entries (even if BOTH resources.arsc entries are
        //      STORED and 4-byte aligned!), OR
        //   2. A Local File Header raw filename at localHeaderOffset + 30 that differs from the
        //      Central Directory filename (same byte length like "resources.arsx" OR different
        //      length like "res.arsc"), OR
        //   3. Duplicate AndroidManifest.xml or mismatched LFH name ("AndroidManifest.xmx") or
        //      CD/LFH header mismatches on ANY Android API level (28+, 29, 30, 34, 35).
        val aapt2Tools = findHostAapt2AndAndroidJar()
        assertNotNull("Expected host Android SDK aapt2 and android.jar for real SDK 37 ZIP identity verification", aapt2Tools)
        val (aapt2, androidJar) = aapt2Tools!!
        val zipalign = findHostZipalign(aapt2)
        assertNotNull("Expected host Android SDK zipalign next to aapt2", zipalign)
        val apksigner = findHostApksigner(aapt2)
        assertNotNull("Expected host Android SDK apksigner next to aapt2", apksigner)

        val workDir = tempFolder.newFolder("codex_r27_18_p2_4_repro_${System.nanoTime()}")

        // 1. Compile REAL targetSdkVersion=35 APK with host SDK 37 aapt2
        val resDir = File(workDir, "res/values").apply { mkdirs() }
        File(resDir, "integers.xml").writeText(
            """
            <?xml version="1.0" encoding="utf-8"?>
            <resources>
                <integer name="ext_sdk">30</integer>
                <integer name="ext_ver">1</integer>
            </resources>
            """.trimIndent()
        )
        val compiledResZip = File(workDir, "compiled_res.zip")
        val compileProc = ProcessBuilder(
            aapt2.absolutePath,
            "compile",
            "--dir", File(workDir, "res").absolutePath,
            "-o", compiledResZip.absolutePath
        ).redirectErrorStream(true).start()
        val compileOut = compileProc.inputStream.bufferedReader(Charsets.UTF_8).readText()
        assertTrue("aapt2 compile timed out:\n$compileOut", compileProc.waitFor(30, TimeUnit.SECONDS))
        assertEquals("aapt2 compile failed:\n$compileOut", 0, compileProc.exitValue())

        fun compileManifestAndArsc(label: String, targetSdk: Int): Pair<ByteArray, ByteArray> {
            val manifestXml = """
                <?xml version="1.0" encoding="utf-8"?>
                <manifest xmlns:android="http://schemas.android.com/apk/res/android"
                    package="io.github.kasuganobot.stream"
                    android:versionCode="39"
                    android:versionName="3.9.0">
                    <uses-sdk android:minSdkVersion="28" android:targetSdkVersion="$targetSdk">
                        <extension-sdk android:sdkVersion="@integer/ext_sdk" android:minExtensionVersion="@integer/ext_ver" />
                    </uses-sdk>
                    <application android:label="PureStream" />
                </manifest>
            """.trimIndent()
            val manifestFile = File(workDir, "${label}_AndroidManifest.xml").apply { writeText(manifestXml) }
            val linkedApk = File(workDir, "${label}_linked.apk")
            val linkProc = ProcessBuilder(
                aapt2.absolutePath,
                "link",
                "-I", androidJar.absolutePath,
                "--manifest", manifestFile.absolutePath,
                "-o", linkedApk.absolutePath,
                compiledResZip.absolutePath
            ).redirectErrorStream(true).start()
            val linkOut = linkProc.inputStream.bufferedReader(Charsets.UTF_8).readText()
            assertTrue("aapt2 link ($label) timed out:\n$linkOut", linkProc.waitFor(30, TimeUnit.SECONDS))
            assertEquals("aapt2 link ($label) failed:\n$linkOut", 0, linkProc.exitValue())

            return ZipFile(linkedApk).use { z ->
                val m = z.getInputStream(z.getEntry("AndroidManifest.xml")).use { it.readBytes() }
                val a = z.getInputStream(z.getEntry("resources.arsc")).use { it.readBytes() }
                m to a
            }
        }

        val (realManifest35Bytes, realArscBytes) = compileManifestAndArsc("target35", 35)
        val (realManifest29Bytes, _) = compileManifestAndArsc("target29", 29)

        // 2. Generate keystore and build signed real aligned control + universal fallback APKs
        val keytool = File(System.getProperty("java.home"), "bin/keytool")
        assertTrue("Expected keytool at ${keytool.absolutePath}", keytool.isFile && keytool.canExecute())
        val keystoreFile = File(workDir, "test_r27.p12")
        val keytoolProc = ProcessBuilder(
            keytool.absolutePath,
            "-genkeypair",
            "-storetype", "PKCS12",
            "-keystore", keystoreFile.absolutePath,
            "-storepass", "testpass",
            "-keypass", "testpass",
            "-alias", "testkey",
            "-keyalg", "RSA",
            "-keysize", "2048",
            "-validity", "365",
            "-dname", "CN=PureStreamTestR27,O=Test,C=US"
        ).redirectErrorStream(true).start()
        val keytoolOut = keytoolProc.inputStream.bufferedReader(Charsets.UTF_8).readText()
        assertTrue("keytool timed out:\n$keytoolOut", keytoolProc.waitFor(30, TimeUnit.SECONDS))
        assertEquals("keytool failed:\n$keytoolOut", 0, keytoolProc.exitValue())

        fun buildSignedValidApk(name: String, nativeAbis: List<String>): File {
            val rawOut = ByteArrayOutputStream()
            ZipOutputStream(rawOut).use { zos ->
                zos.putNextEntry(ZipEntry("AndroidManifest.xml"))
                zos.write(realManifest35Bytes)
                zos.closeEntry()
                writeStoredZipEntry(rawOut, zos, "resources.arsc", realArscBytes, alignTo = 0)
                for (abi in nativeAbis) {
                    zos.putNextEntry(ZipEntry("lib/$abi/libpurestream.so"))
                    zos.write(byteArrayOf(0x7F, 0x45, 0x4C, 0x46))
                    zos.closeEntry()
                }
            }
            val rawFile = File(workDir, "${name}_raw.apk").apply { writeBytes(rawOut.toByteArray()) }
            val alignedFile = File(workDir, "${name}_aligned.apk").also { runHostZipalign(zipalign!!, rawFile, it) }
            val signedFile = File(workDir, "${name}_signed.apk")
            val pb = ProcessBuilder(
                apksigner!!.absolutePath,
                "sign",
                "--ks", keystoreFile.absolutePath,
                "--ks-type", "PKCS12",
                "--ks-pass", "pass:testpass",
                "--key-pass", "pass:testpass",
                "--ks-key-alias", "testkey",
                "--alignment-preserved",
                "--out", signedFile.absolutePath,
                alignedFile.absolutePath
            ).redirectErrorStream(true)
            pb.environment()["JAVA_HOME"] = System.getProperty("java.home")
            val proc = pb.start()
            val out = proc.inputStream.bufferedReader(Charsets.UTF_8).readText()
            assertTrue("apksigner timed out:\n$out", proc.waitFor(30, TimeUnit.SECONDS))
            assertEquals("apksigner failed:\n$out", 0, proc.exitValue())
            return signedFile
        }

        fun runAapt2DumpBadging(apk: File): Pair<Int, String> {
            val proc = ProcessBuilder(aapt2.absolutePath, "dump", "badging", apk.absolutePath)
                .redirectErrorStream(true)
                .start()
            val out = proc.inputStream.bufferedReader(Charsets.UTF_8).readText()
            assertTrue("aapt2 dump badging timed out for ${apk.name}:\n$out", proc.waitFor(20, TimeUnit.SECONDS))
            return proc.exitValue() to out
        }

        // Low-level ZIP writer with independent CD name vs LFH raw filename, alignment control,
        // duplicate entry support, and CD/LFH compression method & CRC control.
        data class ZipIdentitySpec(
            val cdName: String,
            val lfhName: String = cdName,
            val data: ByteArray,
            val cdMethod: Int = ZipEntry.STORED,
            val localMethod: Int = cdMethod,
            val alignDataTo4: Boolean = false,
            val lfhCrcOverride: Long? = null
        )

        fun putU16(out: ByteArrayOutputStream, v: Int) {
            out.write(v and 0xFF); out.write((v ushr 8) and 0xFF)
        }
        fun putU32(out: ByteArrayOutputStream, v: Long) {
            out.write((v and 0xFF).toInt())
            out.write(((v ushr 8) and 0xFF).toInt())
            out.write(((v ushr 16) and 0xFF).toInt())
            out.write(((v ushr 24) and 0xFF).toInt())
        }
        fun deflateRaw(input: ByteArray): ByteArray {
            val deflater = Deflater(Deflater.DEFAULT_COMPRESSION, true)
            deflater.setInput(input)
            deflater.finish()
            val out = ByteArrayOutputStream()
            val buf = ByteArray(1024)
            while (!deflater.finished()) {
                val n = deflater.deflate(buf)
                if (n > 0) out.write(buf, 0, n)
            }
            deflater.end()
            return out.toByteArray()
        }

        fun writeIdentityApk(fileName: String, specs: List<ZipIdentitySpec>): Pair<File, List<Long>> {
            val out = ByteArrayOutputStream()
            val cd = ByteArrayOutputStream()
            val dataOffsets = ArrayList<Long>(specs.size)
            for (spec in specs) {
                val cdNameBytes = spec.cdName.toByteArray(Charsets.UTF_8)
                val lfhNameBytes = spec.lfhName.toByteArray(Charsets.UTF_8)
                val crc = CRC32().apply { update(spec.data) }.value
                val payload = if (spec.cdMethod == ZipEntry.DEFLATED || spec.localMethod == ZipEntry.DEFLATED) {
                    deflateRaw(spec.data)
                } else {
                    spec.data
                }
                val lfhOffset = out.size().toLong()
                val baseDataOffset = lfhOffset + 30L + lfhNameBytes.size.toLong()
                val padLen = if (spec.alignDataTo4) ((4 - (baseDataOffset % 4L).toInt()) % 4) else 0
                val lfhExtra = ByteArray(padLen)
                dataOffsets.add(baseDataOffset + padLen.toLong())

                // Local File Header
                putU32(out, 0x04034b50L)
                putU16(out, 20)
                putU16(out, 0) // gpFlag (bit 3 = 0)
                putU16(out, spec.localMethod)
                putU16(out, 0); putU16(out, 0)
                putU32(out, spec.lfhCrcOverride ?: crc)
                putU32(out, payload.size.toLong())
                putU32(out, spec.data.size.toLong())
                putU16(out, lfhNameBytes.size)
                putU16(out, lfhExtra.size)
                out.write(lfhNameBytes)
                out.write(lfhExtra)
                out.write(payload)

                // Central Directory Header
                putU32(cd, 0x02014b50L)
                putU16(cd, 20); putU16(cd, 20)
                putU16(cd, 0)
                putU16(cd, spec.cdMethod)
                putU16(cd, 0); putU16(cd, 0)
                putU32(cd, crc)
                putU32(cd, payload.size.toLong())
                putU32(cd, spec.data.size.toLong())
                putU16(cd, cdNameBytes.size)
                putU16(cd, 0); putU16(cd, 0); putU16(cd, 0); putU16(cd, 0)
                putU32(cd, 0)
                putU32(cd, lfhOffset)
                cd.write(cdNameBytes)
            }
            val cdBytes = cd.toByteArray()
            val cdOffset = out.size().toLong()
            out.write(cdBytes)
            putU32(out, 0x06054b50L)
            putU16(out, 0); putU16(out, 0)
            putU16(out, specs.size); putU16(out, specs.size)
            putU32(out, cdBytes.size.toLong())
            putU32(out, cdOffset)
            putU16(out, 0)
            return File(workDir, "$fileName.apk").apply { writeBytes(out.toByteArray()) } to dataOffsets
        }

        val elfStub = byteArrayOf(0x7F, 0x45, 0x4C, 0x46)
        val arm64LibSpec = ZipIdentitySpec("lib/arm64-v8a/libpurestream.so", data = elfStub, cdMethod = ZipEntry.DEFLATED)

        // 3. Build valid signed control & universal fallback APKs
        val validControlApk = buildSignedValidApk("valid_control_r27", listOf("arm64-v8a"))
        val universalFallbackApk = buildSignedValidApk("universal_fallback_r27", listOf("arm64-v8a", "x86_64"))
        val (validRc, validOut) = runAapt2DumpBadging(validControlApk)
        assertEquals("Host SDK 37 aapt2 dump badging MUST accept valid control APK:\n$validOut", 0, validRc)

        // 4. Exact Codex Repro 1: TWO uncompressed, 4-byte-aligned "resources.arsc" entries!
        val (dupAlignedArscApk, dupAlignedOffsets) = writeIdentityApk(
            "codex_repro1_dup_aligned_arsc",
            listOf(
                ZipIdentitySpec("resources.arsc", data = realArscBytes, cdMethod = ZipEntry.STORED, alignDataTo4 = true),
                ZipIdentitySpec("resources.arsc", data = realArscBytes, cdMethod = ZipEntry.STORED, alignDataTo4 = true),
                ZipIdentitySpec("AndroidManifest.xml", data = realManifest35Bytes, cdMethod = ZipEntry.DEFLATED),
                arm64LibSpec
            )
        )
        assertEquals("First duplicate resources.arsc MUST be 4-byte aligned", 0L, dupAlignedOffsets[0] % 4L)
        assertEquals("Second duplicate resources.arsc MUST be 4-byte aligned", 0L, dupAlignedOffsets[1] % 4L)
        val (dupArscAaptRc, dupArscAaptOut) = runAapt2DumpBadging(dupAlignedArscApk)
        assertTrue(
            "Host SDK 37 aapt2 MUST reject duplicate resources.arsc (rc=$dupArscAaptRc):\n$dupArscAaptOut",
            dupArscAaptRc != 0 && dupArscAaptOut.contains("Duplicate entries", ignoreCase = true)
        )
        val dupArscLayout = GithubReleaseUpdater.inspectZipEntryStorageLayout(dupAlignedArscApk, "resources.arsc")!!
        val dupArscError = requireNotNull(dupArscLayout.error) {
            "inspectZipEntryStorageLayout MUST report error for duplicate resources.arsc"
        }
        assertTrue(
            "Expected duplicate resources.arsc error with count=2, got: $dupArscError",
            dupArscError.contains("重复") && dupArscError.contains("resources.arsc") && dupArscError.contains("count=2")
        )

        // Also verify pre-R targetSdk=29 with duplicate resources.arsc is rejected on ALL API levels!
        val (dupArscTarget29Apk, _) = writeIdentityApk(
            "dup_aligned_arsc_target29",
            listOf(
                ZipIdentitySpec("resources.arsc", data = realArscBytes, cdMethod = ZipEntry.STORED, alignDataTo4 = true),
                ZipIdentitySpec("resources.arsc", data = realArscBytes, cdMethod = ZipEntry.STORED, alignDataTo4 = true),
                ZipIdentitySpec("AndroidManifest.xml", data = realManifest29Bytes, cdMethod = ZipEntry.DEFLATED),
                arm64LibSpec
            )
        )

        // 5. Exact Codex Repro 2: CD "resources.arsc" (STORED, 4-byte aligned) vs LFH "resources.arsx" (same 14-byte length!)
        val (lfhSameLenArscApk, lfhSameLenOffsets) = writeIdentityApk(
            "codex_repro2_lfh_same_len_arsx",
            listOf(
                ZipIdentitySpec(
                    cdName = "resources.arsc",
                    lfhName = "resources.arsx",
                    data = realArscBytes,
                    cdMethod = ZipEntry.STORED,
                    alignDataTo4 = true
                ),
                ZipIdentitySpec("AndroidManifest.xml", data = realManifest35Bytes, cdMethod = ZipEntry.DEFLATED),
                arm64LibSpec
            )
        )
        assertEquals("Repro 2 resources.arsc data offset MUST be 4-byte aligned", 0L, lfhSameLenOffsets[0] % 4L)
        val (lfhSameLenAaptRc, lfhSameLenAaptOut) = runAapt2DumpBadging(lfhSameLenArscApk)
        assertTrue(
            "Host SDK 37 aapt2 MUST reject same-length LFH filename mismatch (rc=$lfhSameLenAaptRc):\n$lfhSameLenAaptOut",
            lfhSameLenAaptRc != 0 && lfhSameLenAaptOut.contains("lfh name did not match", ignoreCase = true)
        )
        val lfhSameLenLayout = GithubReleaseUpdater.inspectZipEntryStorageLayout(lfhSameLenArscApk, "resources.arsc")!!
        val lfhSameLenError = requireNotNull(lfhSameLenLayout.error) {
            "inspectZipEntryStorageLayout MUST report error for LFH filename mismatch"
        }
        assertTrue(
            "Expected LFH/CD mismatch error, got: $lfhSameLenError",
            lfhSameLenError.contains("resources.arsc") && lfhSameLenError.contains("本地文件头名称与中央目录不一致")
        )

        // Also mutate a REAL signed (v1+v2+v3 APK Signing Block) APK's LFH filename byte from "resources.arsc" to "resources.arsx"!
        val signedMutatedBytes = validControlApk.readBytes()
        val arscNamePattern = "resources.arsc".toByteArray(Charsets.UTF_8)
        var mutatedLfhOffset = -1
        for (i in 0..(signedMutatedBytes.size - 30 - arscNamePattern.size)) {
            if (signedMutatedBytes[i] == 0x50.toByte() &&
                signedMutatedBytes[i + 1] == 0x4B.toByte() &&
                signedMutatedBytes[i + 2] == 0x03.toByte() &&
                signedMutatedBytes[i + 3] == 0x04.toByte()
            ) {
                var matched = true
                for (j in arscNamePattern.indices) {
                    if (signedMutatedBytes[i + 30 + j] != arscNamePattern[j]) {
                        matched = false
                        break
                    }
                }
                if (matched) {
                    mutatedLfhOffset = i
                    signedMutatedBytes[i + 30 + arscNamePattern.size - 1] = 'x'.code.toByte()
                    break
                }
            }
        }
        assertTrue("Expected to find resources.arsc LFH inside signed control APK", mutatedLfhOffset >= 0)
        val signedLfhMutatedApk = File(workDir, "signed_lfh_mutated_arsx.apk").apply { writeBytes(signedMutatedBytes) }
        val (signedMutAaptRc, signedMutAaptOut) = runAapt2DumpBadging(signedLfhMutatedApk)
        assertTrue(
            "Host SDK 37 aapt2 MUST reject LFH-mutated signed APK (rc=$signedMutAaptRc):\n$signedMutAaptOut",
            signedMutAaptRc != 0 && signedMutAaptOut.contains("lfh name did not match", ignoreCase = true)
        )

        // 6. Different-length LFH filename test: CD "resources.arsc" (14B) vs LFH "res.arsc" (8B, 4-byte aligned!)
        val (lfhDiffLenArscApk, lfhDiffLenOffsets) = writeIdentityApk(
            "lfh_diff_len_res_arsc",
            listOf(
                ZipIdentitySpec(
                    cdName = "resources.arsc",
                    lfhName = "res.arsc",
                    data = realArscBytes,
                    cdMethod = ZipEntry.STORED,
                    alignDataTo4 = true
                ),
                ZipIdentitySpec("AndroidManifest.xml", data = realManifest35Bytes, cdMethod = ZipEntry.DEFLATED),
                arm64LibSpec
            )
        )
        assertEquals(0L, lfhDiffLenOffsets[0] % 4L)
        val (lfhDiffLenAaptRc, lfhDiffLenAaptOut) = runAapt2DumpBadging(lfhDiffLenArscApk)
        assertTrue(
            "Host SDK 37 aapt2 MUST reject different-length LFH name (rc=$lfhDiffLenAaptRc):\n$lfhDiffLenAaptOut",
            lfhDiffLenAaptRc != 0 && lfhDiffLenAaptOut.contains("lfh name length did not match", ignoreCase = true)
        )

        // 7. AndroidManifest.xml identity tests: duplicate, same-length LFH mismatch, diff-length LFH mismatch, CD/LFH method mismatch
        val (dupManifestApk, _) = writeIdentityApk(
            "dup_android_manifest",
            listOf(
                ZipIdentitySpec("resources.arsc", data = realArscBytes, cdMethod = ZipEntry.STORED, alignDataTo4 = true),
                ZipIdentitySpec("AndroidManifest.xml", data = realManifest35Bytes, cdMethod = ZipEntry.DEFLATED),
                ZipIdentitySpec("AndroidManifest.xml", data = realManifest35Bytes, cdMethod = ZipEntry.DEFLATED),
                arm64LibSpec
            )
        )
        val (dupManAaptRc, dupManAaptOut) = runAapt2DumpBadging(dupManifestApk)
        assertTrue(
            "Host SDK 37 aapt2 MUST reject duplicate AndroidManifest.xml (rc=$dupManAaptRc):\n$dupManAaptOut",
            dupManAaptRc != 0 && dupManAaptOut.contains("Duplicate entries", ignoreCase = true)
        )

        val (lfhSameLenManifestApk, _) = writeIdentityApk(
            "lfh_same_len_manifest_xmx",
            listOf(
                ZipIdentitySpec("resources.arsc", data = realArscBytes, cdMethod = ZipEntry.STORED, alignDataTo4 = true),
                ZipIdentitySpec(
                    cdName = "AndroidManifest.xml",
                    lfhName = "AndroidManifest.xmx",
                    data = realManifest35Bytes,
                    cdMethod = ZipEntry.DEFLATED
                ),
                arm64LibSpec
            )
        )
        val (lfhManAaptRc, lfhManAaptOut) = runAapt2DumpBadging(lfhSameLenManifestApk)
        assertTrue(
            "Host SDK 37 aapt2 MUST reject AndroidManifest.xml LFH mismatch (rc=$lfhManAaptRc):\n$lfhManAaptOut",
            lfhManAaptRc != 0 && lfhManAaptOut.contains("lfh name did not match", ignoreCase = true)
        )

        val (lfhDiffLenManifestApk, _) = writeIdentityApk(
            "lfh_diff_len_manifest",
            listOf(
                ZipIdentitySpec("resources.arsc", data = realArscBytes, cdMethod = ZipEntry.STORED, alignDataTo4 = true),
                ZipIdentitySpec(
                    cdName = "AndroidManifest.xml",
                    lfhName = "Manifest.xml",
                    data = realManifest35Bytes,
                    cdMethod = ZipEntry.DEFLATED
                ),
                arm64LibSpec
            )
        )
        val (lfhDiffManAaptRc, _) = runAapt2DumpBadging(lfhDiffLenManifestApk)
        assertTrue("Host SDK 37 aapt2 MUST reject different-length AndroidManifest.xml LFH name", lfhDiffManAaptRc != 0)

        val (manifestMethodMismatchApk, _) = writeIdentityApk(
            "manifest_cd_lfh_method_mismatch",
            listOf(
                ZipIdentitySpec("resources.arsc", data = realArscBytes, cdMethod = ZipEntry.STORED, alignDataTo4 = true),
                ZipIdentitySpec(
                    cdName = "AndroidManifest.xml",
                    data = realManifest35Bytes,
                    cdMethod = ZipEntry.DEFLATED,
                    localMethod = ZipEntry.STORED
                ),
                arm64LibSpec
            )
        )

        val (arscMethodMismatchApk, _) = writeIdentityApk(
            "arsc_cd_lfh_method_mismatch_pre_r",
            listOf(
                ZipIdentitySpec(
                    cdName = "resources.arsc",
                    data = realArscBytes,
                    cdMethod = ZipEntry.STORED,
                    localMethod = ZipEntry.DEFLATED,
                    alignDataTo4 = true
                ),
                ZipIdentitySpec("AndroidManifest.xml", data = realManifest35Bytes, cdMethod = ZipEntry.DEFLATED),
                arm64LibSpec
            )
        )

        val (arscCrcMismatchApk, _) = writeIdentityApk(
            "arsc_lfh_crc_mismatch",
            listOf(
                ZipIdentitySpec(
                    cdName = "resources.arsc",
                    data = realArscBytes,
                    cdMethod = ZipEntry.STORED,
                    alignDataTo4 = true,
                    lfhCrcOverride = 0x12345678L
                ),
                ZipIdentitySpec("AndroidManifest.xml", data = realManifest35Bytes, cdMethod = ZipEntry.DEFLATED),
                arm64LibSpec
            )
        )
        val (crcAaptRc, crcAaptOut) = runAapt2DumpBadging(arscCrcMismatchApk)
        assertTrue(
            "Host SDK 37 aapt2 MUST reject LFH CRC32 mismatch when data descriptor bit is unset (rc=$crcAaptRc):\n$crcAaptOut",
            crcAaptRc != 0 && crcAaptOut.contains("crc32 mismatch", ignoreCase = true)
        )

        // 8. Direct validateApkArchive verification across API 29, 30, 34, 35
        for (api in listOf(29, 30, 34, 35)) {
            assertNull(
                "Valid aligned signed control APK MUST be accepted on API $api",
                GithubReleaseUpdater.validateApkArchive(
                    validControlApk,
                    supportedAbis = listOf("arm64-v8a"),
                    deviceSdkInt = api,
                    deviceSdkCodename = "REL",
                    deviceExtensionVersion = { if (it == 30) 1 else 0 }
                )
            )
        }

        val malformedCases = listOf(
            Triple("codex_repro1_dup_aligned_arsc", dupAlignedArscApk, "重复"),
            Triple("dup_arsc_target29", dupArscTarget29Apk, "重复"),
            Triple("codex_repro2_lfh_same_len_arsx", lfhSameLenArscApk, "本地文件头名称与中央目录不一致"),
            Triple("signed_lfh_mutated_arsx", signedLfhMutatedApk, "本地文件头名称与中央目录不一致"),
            Triple("lfh_diff_len_res_arsc", lfhDiffLenArscApk, "本地文件头名称与中央目录不一致"),
            Triple("dup_android_manifest", dupManifestApk, "重复"),
            Triple("lfh_same_len_manifest_xmx", lfhSameLenManifestApk, "本地文件头名称与中央目录不一致"),
            Triple("lfh_diff_len_manifest", lfhDiffLenManifestApk, "本地文件头名称与中央目录不一致"),
            Triple("manifest_method_mismatch", manifestMethodMismatchApk, "压缩方式"),
            Triple("arsc_method_mismatch", arscMethodMismatchApk, "压缩方式"),
            Triple("arsc_lfh_crc_mismatch", arscCrcMismatchApk, "CRC32")
        )

        for ((label, apk, expectedSnippet) in malformedCases) {
            for (api in listOf(29, 30, 35)) {
                val err = GithubReleaseUpdater.validateApkArchive(
                    apk,
                    supportedAbis = listOf("arm64-v8a"),
                    deviceSdkInt = api,
                    deviceSdkCodename = "REL",
                    deviceExtensionVersion = { if (it == 30) 1 else 0 }
                )
                assertNotNull("Malformed APK ($label) MUST be rejected on API $api", err)
                assertTrue(
                    "Expected error containing '$expectedSnippet' for $label on API $api, got: $err",
                    err!!.contains(expectedSnippet)
                )
                assertFalse(
                    "Error message must not duplicate prefix for $label: $err",
                    err.indexOf("下载文件校验失败：") != err.lastIndexOf("下载文件校验失败：")
                )
            }
        }

        // 9. End-to-end checkForUpdate + downloadUpdate fallback matrix for Codex Repro 1, Repro 2,
        //    different-length LFH mismatch, AndroidManifest.xml identity violations, and valid control!
        data class ZipIdentityFallbackScenario(
            val label: String,
            val primaryApk: File,
            val deviceSdkInt: Int,
            val expectFallbackToUniversal: Boolean
        )

        val universalBytes = universalFallbackApk.readBytes()
        val scenarios = listOf(
            ZipIdentityFallbackScenario("control_api29_accept", validControlApk, 29, expectFallbackToUniversal = false),
            ZipIdentityFallbackScenario("control_api30_accept", validControlApk, 30, expectFallbackToUniversal = false),
            ZipIdentityFallbackScenario("control_api35_accept", validControlApk, 35, expectFallbackToUniversal = false),
            ZipIdentityFallbackScenario("repro1_dup_arsc_api29_fallback", dupAlignedArscApk, 29, expectFallbackToUniversal = true),
            ZipIdentityFallbackScenario("repro1_dup_arsc_api30_fallback", dupAlignedArscApk, 30, expectFallbackToUniversal = true),
            ZipIdentityFallbackScenario("repro1_dup_arsc_api35_fallback", dupAlignedArscApk, 35, expectFallbackToUniversal = true),
            ZipIdentityFallbackScenario("repro2_lfh_arsx_api29_fallback", lfhSameLenArscApk, 29, expectFallbackToUniversal = true),
            ZipIdentityFallbackScenario("repro2_lfh_arsx_api30_fallback", lfhSameLenArscApk, 30, expectFallbackToUniversal = true),
            ZipIdentityFallbackScenario("repro2_lfh_arsx_api35_fallback", lfhSameLenArscApk, 35, expectFallbackToUniversal = true),
            ZipIdentityFallbackScenario("signed_lfh_arsx_api35_fallback", signedLfhMutatedApk, 35, expectFallbackToUniversal = true),
            ZipIdentityFallbackScenario("diff_len_lfh_arsc_api35_fallback", lfhDiffLenArscApk, 35, expectFallbackToUniversal = true),
            ZipIdentityFallbackScenario("dup_manifest_api35_fallback", dupManifestApk, 35, expectFallbackToUniversal = true),
            ZipIdentityFallbackScenario("lfh_manifest_xmx_api35_fallback", lfhSameLenManifestApk, 35, expectFallbackToUniversal = true)
        )

        for (scenario in scenarios) {
            val primaryBytes = scenario.primaryApk.readBytes()
            val arm64AssetName = "PureStream-v3.9.0-arm64-v8a-release.apk"
            val universalAssetName = "PureStream-v3.9.0-universal-release.apk"
            val releaseJson = """
                {
                  "tag_name": "v3.9.0",
                  "name": "PureStream v3.9.0",
                  "draft": false,
                  "prerelease": false,
                  "assets": [
                    {
                      "id": 1901,
                      "name": "$arm64AssetName",
                      "size": ${primaryBytes.size},
                      "browser_download_url": "https://cdn.example.com/$arm64AssetName"
                    },
                    {
                      "id": 1902,
                      "name": "$universalAssetName",
                      "size": ${universalBytes.size},
                      "browser_download_url": "https://cdn.example.com/$universalAssetName"
                    }
                  ]
                }
            """.trimIndent()

            val requestedDownloads = ArrayList<String>()
            val client = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    val url = chain.request().url.toString()
                    when {
                        url.endsWith("/releases/latest") -> Response.Builder()
                            .request(chain.request())
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .body(releaseJson.toResponseBody("application/json".toMediaType()))
                            .build()

                        url.endsWith(arm64AssetName) -> {
                            requestedDownloads.add(arm64AssetName)
                            Response.Builder()
                                .request(chain.request())
                                .protocol(Protocol.HTTP_1_1)
                                .code(200)
                                .message("OK")
                                .body(primaryBytes.toResponseBody("application/vnd.android.package-archive".toMediaType()))
                                .build()
                        }

                        url.endsWith(universalAssetName) -> {
                            requestedDownloads.add(universalAssetName)
                            Response.Builder()
                                .request(chain.request())
                                .protocol(Protocol.HTTP_1_1)
                                .code(200)
                                .message("OK")
                                .body(universalBytes.toResponseBody("application/vnd.android.package-archive".toMediaType()))
                                .build()
                        }

                        else -> error("Unexpected URL: $url")
                    }
                }
                .build()

            val cacheDir = tempFolder.newFolder("codex_r27_18_${scenario.label}_${System.nanoTime()}")
            val updater = GithubReleaseUpdater(
                context = TestCacheContext(cacheDir),
                httpClient = client,
                currentVersionName = "1.0.0",
                apiBaseUrl = "https://api.github.com",
                supportedAbisProvider = { listOf("arm64-v8a") },
                deviceSdkIntProvider = { scenario.deviceSdkInt },
                deviceSdkCodenameProvider = { "REL" },
                deviceExtensionVersionProvider = { if (it == 30) 1 else 0 }
            )

            val info = updater.checkForUpdate(owner = "o", repo = "r").getOrThrow()
            assertEquals(arm64AssetName, info.apkAssetName)
            assertEquals(listOf(universalAssetName), info.fallbackApkCandidates.map { it.apkAssetName })

            val dlRes = updater.downloadUpdate(info)
            assertTrue("Expected downloadUpdate to succeed (${scenario.label}): ${dlRes.exceptionOrNull()}", dlRes.isSuccess)
            val ready = updater.state.value as UpdateDownloadState.ReadyToInstall
            if (scenario.expectFallbackToUniversal) {
                assertEquals(
                    "CRITICAL P2-4 (${scenario.label}): MUST reject malformed ARM64 APK and fall back cleanly to universal",
                    listOf(arm64AssetName, universalAssetName),
                    requestedDownloads
                )
                assertEquals(universalAssetName, ready.info.apkAssetName)
                assertEquals(File(cacheDir, "updates/$universalAssetName"), ready.apkFile)
                assertFalse(File(cacheDir, "updates/$arm64AssetName").exists())
            } else {
                assertEquals(
                    "CRITICAL P2-4 (${scenario.label}): MUST accept valid ARM64 APK directly without fallback",
                    listOf(arm64AssetName),
                    requestedDownloads
                )
                assertEquals(arm64AssetName, ready.info.apkAssetName)
                assertEquals(File(cacheDir, "updates/$arm64AssetName"), ready.apkFile)
                assertFalse(File(cacheDir, "updates/$universalAssetName").exists())
            }
        }
    }
}
