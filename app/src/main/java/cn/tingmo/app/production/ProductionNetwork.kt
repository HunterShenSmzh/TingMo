package cn.tingmo.app

import java.io.IOException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.UnknownHostException
import javax.net.ssl.SSLException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first

// Only failures at the HTTP boundary enter recovery. File I/O, malformed audio, credentials
// and billing errors must never cause another purchase.
internal class NetworkDrop(val provider: String, cause: IOException, beforeBody: Boolean? = null) :
    IOException(
        if (cause is InterruptedIOException) "$provider 请求超时，可在「设置 → 服务」延长等待时间"
        else "$provider 连接失败，请检查网络后续做",
        cause,
    ) {
    val timedOut = cause is InterruptedIOException
    val uncertain = if (beforeBody != null) !beforeBody else
        cause !is UnknownHostException && cause !is ConnectException &&
            cause !is NoRouteToHostException && cause !is SSLHandshakeException &&
            cause !is SSLPeerUnverifiedException
    val retryable = cause !is SSLException
}

internal class OfflineTimeout : IOException("等待网络恢复超时，进度已保留，可在制作队列继续")

private class CancelledBeforeSend(cause: CancellationException) : CancellationException(cause.message) {
    init { initCause(cause) }
}

// Only wrap a preflight or a delay after a confirmed refusal. Cancelling an active call
// cannot establish whether its response, a charge or a private voice was created.
internal suspend fun waitingToSubmit(wait: suspend () -> Unit) {
    try {
        wait()
    } catch (e: CancellationException) {
        throw CancelledBeforeSend(e)
    }
}

/** A gateway timeout or a dropped response does not establish whether the operation ran. */
internal fun Exception.notSubmitted() =
    this is NetworkDrop && !uncertain ||
        this is OfflineTimeout ||
        this is CancelledBeforeSend ||
        this is ServiceError && code in setOf(400, 401, 402, 403, 404, 405, 413, 415, 422, 429)

/** Scoped to each production job, including player prefetch and sound arrangement.
 * Workers share one status, even when a peer finishes a clip. */
internal class ProductionNetwork(
    private val online: StateFlow<Boolean>,
    private val status: (String?) -> Unit,
    val event: (String) -> Unit,
    private val timeoutMs: Long = 30 * 60_000L,
    private val delays: List<Long> = MOSS_RETRY_DELAYS,
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<ProductionNetwork>

    private var waiting = 0

    @Synchronized
    private fun change(delta: Int) {
        waiting += delta
        if (waiting == 1 && delta == 1) {
            event("请求挂起，等待联网")
            status("等待网络恢复 · 已保留进度")
        } else if (waiting == 0) status(null)
    }

    suspend fun awaitReady() {
        currentCoroutineContext().ensureActive()
        if (online.value) return
        change(1)
        try {
            withTimeoutOrNull(timeoutMs) { online.first { it } } ?: throw OfflineTimeout()
        } finally {
            change(-1)
        }
    }

    // Speech uses RequestGate instead so all parallel workers observe its cooldown.
    suspend fun <T> textOrLookup(
        readOnly: Boolean,
        request: suspend () -> T,
    ): T {
        var retries = 0
        while (true) {
            try {
                return request()
            } catch (drop: NetworkDrop) {
                if (!drop.retryable || retries >= delays.size || (!readOnly && drop.uncertain))
                    throw drop
                event("${drop.provider} · 第 ${retries + 1} 次重试")
                waitingToSubmit {
                    delay(delays[retries++])
                    awaitReady()
                }
            }
        }
    }
}
