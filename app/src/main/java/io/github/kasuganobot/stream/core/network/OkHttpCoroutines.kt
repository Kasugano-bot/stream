package io.github.kasuganobot.stream.core.network

import java.io.IOException
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Response
import okhttp3.ResponseBody

/**
 * Cancellable equivalent of [kotlin.runCatching] for `suspend` blocks: always rethrows
 * [CancellationException] to preserve structured concurrency and catches only [Exception]
 * (never masking [VirtualMachineError] / [OutOfMemoryError]).
 */
suspend inline fun <T> runCatchingCancellable(crossinline block: suspend () -> T): Result<T> {
    return try {
        Result.success(block())
    } catch (ce: CancellationException) {
        throw ce
    } catch (e: Exception) {
        currentCoroutineContext().ensureActive()
        Result.failure(e)
    }
}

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

/**
 * Keep cancellation connected after headers arrive. The callback in [awaitCancellable]
 * stops listening once the response is delivered, while a slow body can block a
 * worker for many seconds. A child Job observes parent cancellation immediately,
 * even while its parent is blocked in an InputStream read. It owns no worker.
 */
internal suspend inline fun <T> Call.useCancellable(block: (Response) -> T): T {
    val context = currentCoroutineContext()
    context.ensureActive()
    val response = awaitCancellable()
    val reading = Job(context[Job])
    reading.invokeOnCompletion { cause ->
        if (cause != null) cancel()
    }
    try {
        return response.use {
            context.ensureActive()
            block(it)
        }
    } catch (error: IOException) {
        // Don't turn the socket close into an ordinary transport failure and retry.
        context.ensureActive()
        throw error
    } finally {
        reading.complete()
    }
}

/** Cap the decoded body before materializing it, including gzip and chunked responses. */
internal fun ResponseBody.readUtf8Limited(maxBytes: Int, label: String): String {
    val source = source()
    if (contentLength() > maxBytes || source.request(maxBytes.toLong() + 1)) {
        throw IOException("$label 体积超限 (>$maxBytes bytes)")
    }
    return source.buffer.readUtf8()
}

/** Cap the decoded binary body before allocating a [ByteArray], protecting against gzip bombs. */
internal fun ResponseBody.readBytesLimited(maxBytes: Int, label: String): ByteArray {
    val source = source()
    if (contentLength() > maxBytes || source.request(maxBytes.toLong() + 1)) {
        throw IOException("$label 体积超限 (>$maxBytes bytes)")
    }
    return source.buffer.readByteArray()
}
