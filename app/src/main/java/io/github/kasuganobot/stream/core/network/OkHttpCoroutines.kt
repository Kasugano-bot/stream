package io.github.kasuganobot.stream.core.network

import java.io.IOException
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Response

/**
 * Suspends until this OkHttp [Call] completes, immediately aborting the underlying TCP/TLS
 * socket via [Call.cancel] if the calling coroutine is cancelled (e.g. room exit or `withTimeout`).
 *
 * Also closes any late [Response] body that races with coroutine cancellation so pooled
 * connections and buffers never leak.
 */
@OptIn(ExperimentalCoroutinesApi::class)
suspend fun Call.awaitCancellable(): Response = suspendCancellableCoroutine { cont ->
    cont.invokeOnCancellation {
        runCatching { cancel() }
    }
    enqueue(object : Callback {
        override fun onResponse(call: Call, response: Response) {
            if (!cont.isActive) {
                runCatching { response.close() }
                return
            }
            cont.resume(response) { _, value, _ ->
                runCatching { value.close() }
            }
        }

        override fun onFailure(call: Call, e: IOException) {
            if (!cont.isActive) return
            cont.resumeWithException(e)
        }
    })
}
