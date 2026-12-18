package io.github.kasuganobot.stream.platform.douyu

import io.github.kasuganobot.stream.core.json.FlexJson
import io.github.kasuganobot.stream.core.network.NetworkClientFactory
import io.github.kasuganobot.stream.core.network.readUtf8Limited
import io.github.kasuganobot.stream.core.network.useCancellable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException

data class DouyuEncryptionDescriptor(
    val did: String,
    val key: String,
    val randStr: String,
    val encTime: Int,
    val encData: String,
    val isSpecial: Int,
    val expireAtEpochSec: Long,
    val fetchedAtMs: Long
) {
    fun isValidAt(nowMs: Long): Boolean {
        val nowEpochSec = nowMs / 1000L
        return key.isNotBlank() &&
            randStr.isNotBlank() &&
            encData.isNotBlank() &&
            encTime in 0..MAX_ENC_ITERATIONS &&
            (nowMs - fetchedAtMs) < DouyuEncryptionSigner.CACHE_TTL_MS &&
            expireAtEpochSec > (nowEpochSec + DouyuEncryptionSigner.EXPIRY_GUARD_SEC)
    }

    companion object {
        const val MAX_ENC_ITERATIONS = 10_000
    }
}

data class DouyuSignedPlayForm(
    val encData: String,
    val tt: String,
    val did: String,
    val auth: String,
    val cdn: String,
    val rate: String,
    val ver: String = DEFAULT_VER,
    val iar: String = "0",
    val ive: String = "0",
    val hevc: String = "0",
    val fa: String = "0"
) {
    fun toFormMap(): Map<String, String> = linkedMapOf(
        "enc_data" to encData,
        "tt" to tt,
        "did" to did,
        "auth" to auth,
        "cdn" to cdn,
        "rate" to rate,
        "ver" to ver,
        "iar" to iar,
        "ive" to ive,
        "hevc" to hevc,
        "fa" to fa
    )

    fun toFormBody(): FormBody {
        val builder = FormBody.Builder()
        for ((k, v) in toFormMap()) {
            builder.add(k, v)
        }
        return builder.build()
    }

    companion object {
        const val DEFAULT_VER = "Douyu_new"
    }
}

/**
 * Zero-JS 2026 Douyu White-Key MD5 Chain Signer.
 *
 * Fetches `wgapi/livenc/liveweb/websec/getEncryption?did=<did>`, caches descriptors for 5 minutes
 * per `(did, authFingerprint)` under a coroutine [Mutex] with a 30-second expiry guard, and
 * computes `auth` deterministically in pure Kotlin without any embedded JavaScript engine.
 */
class DouyuEncryptionSigner(
    private val httpClient: OkHttpClient = NetworkClientFactory.apiClient,
    private val json: Json = FlexJson.parser
) {
    private val cacheMutex = Mutex()
    private val descriptorCache = object : LinkedHashMap<String, DouyuEncryptionDescriptor>(16, 0.75f, true) {
        override fun removeEldestEntry(
            eldest: MutableMap.MutableEntry<String, DouyuEncryptionDescriptor>?
        ): Boolean = size > MAX_DESCRIPTOR_CACHE_ENTRIES
    }

    suspend fun signPlayRequest(
        realRoomId: String,
        auth: SanitizedDouyuAuth,
        cdn: String,
        rate: String,
        forceRefresh: Boolean = false,
        nowMs: Long = System.currentTimeMillis()
    ): DouyuSignedPlayForm {
        val descriptor = getOrFetchDescriptor(
            auth = auth,
            forceRefresh = forceRefresh,
            nowMs = nowMs
        )
        val tsEpochSec = nowMs / 1000L
        return buildSignedForm(
            descriptor = descriptor,
            realRoomId = realRoomId,
            did = auth.did,
            tsEpochSec = tsEpochSec,
            cdn = cdn,
            rate = rate
        )
    }

    suspend fun getOrFetchDescriptor(
        auth: SanitizedDouyuAuth,
        forceRefresh: Boolean = false,
        nowMs: Long = System.currentTimeMillis()
    ): DouyuEncryptionDescriptor = cacheMutex.withLock {
        val cacheKey = "${auth.did}|${auth.authFingerprint}"
        val cached = descriptorCache[cacheKey]
        if (!forceRefresh && cached != null && cached.isValidAt(nowMs)) {
            return@withLock cached
        }

        val fresh = fetchEncryptionDescriptor(auth, nowMs)
        val iter = descriptorCache.entries.iterator()
        while (iter.hasNext()) {
            if (!iter.next().value.isValidAt(nowMs)) {
                iter.remove()
            }
        }
        descriptorCache[cacheKey] = fresh
        fresh
    }

    suspend fun invalidate(did: String? = null) = cacheMutex.withLock {
        if (did == null) {
            descriptorCache.clear()
        } else {
            val iterator = descriptorCache.keys.iterator()
            while (iterator.hasNext()) {
                if (iterator.next().startsWith("$did|")) {
                    iterator.remove()
                }
            }
        }
    }

    private suspend fun fetchEncryptionDescriptor(
        auth: SanitizedDouyuAuth,
        nowMs: Long
    ): DouyuEncryptionDescriptor = withContext(Dispatchers.IO) {
        val url = "$GET_ENCRYPTION_URL?did=${auth.did}"
        val request = Request.Builder()
            .url(url)
            .get()
            .header("Accept", "application/json, text/plain, */*")
            .header("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.7")
            .header("Origin", "https://www.douyu.com")
            .header("Referer", "https://www.douyu.com/")
            .header("User-Agent", NetworkClientFactory.DESKTOP_CHROME_UA)
            .header("Cookie", auth.cookieHeader)
            .build()

        httpClient.newCall(request).useCancellable { response ->
            if (!response.isSuccessful) {
                throw IOException("Douyu getEncryption failed with HTTP ${response.code}")
            }
            val bodyText = response.body.readUtf8Limited(MAX_ENCRYPTION_JSON_BYTES, "Douyu getEncryption")
            if (bodyText.isBlank()) {
                throw IOException("Douyu getEncryption returned empty response")
            }
            parseEncryptionResponse(bodyText, auth.did, nowMs)
        }
    }

    internal fun parseEncryptionResponse(
        bodyText: String,
        did: String,
        nowMs: Long = System.currentTimeMillis()
    ): DouyuEncryptionDescriptor {
        val root = json.parseToJsonElement(bodyText).jsonObject
        val error = root.intField("error") ?: -1
        if (error != 0) {
            val msg = root.stringField("msg")
            throw IOException("Douyu getEncryption error=$error msg=$msg")
        }
        val data = root.objectField("data")
            ?: throw IOException("Douyu getEncryption missing data object")

        val key = data.stringField("key").trim()
        val randStr = data.stringField("rand_str").trim()
        val encData = data.stringField("enc_data").trim()
        val encTime = data.intField("enc_time") ?: 0
        val isSpecial = data.intField("is_special") ?: 0
        val expireAt = data.longField("expire_at") ?: 0L

        if (key.isEmpty() || randStr.isEmpty() || encData.isEmpty()) {
            throw IOException("Douyu getEncryption returned incomplete key parameters")
        }
        if (encTime !in 0..DouyuEncryptionDescriptor.MAX_ENC_ITERATIONS) {
            throw IOException("Douyu getEncryption returned invalid enc_time=$encTime")
        }
        val nowEpochSec = nowMs / 1000L
        if (expireAt <= nowEpochSec + EXPIRY_GUARD_SEC) {
            throw IOException("Douyu getEncryption descriptor already expired (expire_at=$expireAt, now=$nowEpochSec)")
        }

        return DouyuEncryptionDescriptor(
            did = did,
            key = key,
            randStr = randStr,
            encTime = encTime,
            encData = encData,
            isSpecial = isSpecial,
            expireAtEpochSec = expireAt,
            fetchedAtMs = nowMs
        )
    }

    companion object {
        const val GET_ENCRYPTION_URL = "https://www.douyu.com/wgapi/livenc/liveweb/websec/getEncryption"
        const val CACHE_TTL_MS = 5 * 60 * 1000L
        const val EXPIRY_GUARD_SEC = 30L
        const val MAX_ENC_ITERATIONS = DouyuEncryptionDescriptor.MAX_ENC_ITERATIONS
        internal const val MAX_DESCRIPTOR_CACHE_ENTRIES = 64
        private const val MAX_ENCRYPTION_JSON_BYTES = 512 * 1024

        /**
         * Pure white-key MD5 chain computation:
         * ```
         * secret = rand_str
         * repeat(enc_time) { secret = md5Hex(secret + key) }
         * suffix = if (is_special == 1) "" else "$realRoomId$ts"
         * auth = md5Hex(secret + key + suffix)
         * ```
         */
        fun computeAuth(
            randStr: String,
            key: String,
            encTime: Int,
            isSpecial: Int,
            realRoomId: String,
            tsEpochSec: Long
        ): String {
            require(encTime >= 0) { "encTime must be non-negative: $encTime" }
            var secret = randStr
            repeat(encTime) {
                secret = NetworkClientFactory.md5Hex(secret + key)
            }
            val suffix = if (isSpecial == 1) "" else "$realRoomId$tsEpochSec"
            return NetworkClientFactory.md5Hex(secret + key + suffix)
        }

        fun buildSignedForm(
            descriptor: DouyuEncryptionDescriptor,
            realRoomId: String,
            did: String = descriptor.did,
            tsEpochSec: Long,
            cdn: String,
            rate: String
        ): DouyuSignedPlayForm {
            val auth = computeAuth(
                randStr = descriptor.randStr,
                key = descriptor.key,
                encTime = descriptor.encTime,
                isSpecial = descriptor.isSpecial,
                realRoomId = realRoomId,
                tsEpochSec = tsEpochSec
            )
            return DouyuSignedPlayForm(
                encData = descriptor.encData,
                tt = tsEpochSec.toString(),
                did = did,
                auth = auth,
                cdn = cdn,
                rate = rate
            )
        }
    }
}
