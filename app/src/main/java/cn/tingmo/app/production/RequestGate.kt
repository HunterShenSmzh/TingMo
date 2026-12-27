package cn.tingmo.app

import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first

internal const val MOSS_RETRY_NOTICE = "临时错误最多重试 3 次，重试可能重复计费。"
internal val MOSS_RETRY_DELAYS = listOf(4000L, 10000L, 25000L)

internal fun Take.location(ch: Chapter): String {
    val range =
        if (cues.size == 1) cues.first().id.toString() else "${cues.first().id}–${cues.last().id}"
    return "第 ${ch.no} 章 · 第 $range 句 · ${cues.first().role.take(24)}"
}

// One gate per production run, shared across workers and chapters. No lock spans a
// suspension or an HTTP request. A waiting worker must recheck the latest cooldown.
class RequestGate(private val spacing: Long, private val waits: List<Long> = MOSS_RETRY_DELAYS) {
    private val updates = MutableStateFlow(0L)
    private var next = 0L
    private var active = 0
    private var recovering = 0
    private var limit = 4
    @Volatile
    internal var waitingLabel: String? = null
        private set

    private fun now() = System.nanoTime() / 1_000_000L

    // Design calls are sequential. Breeze keeps its previous local pacing.
    suspend fun await(local: Boolean = false) {
        val pause =
            synchronized(this) {
                val now = now()
                val at = maxOf(now, next)
                next = at + if (local) minOf(930L, spacing) else spacing
                at - now
            }
        delay(pause)
    }

    private suspend fun acquire(retry: Boolean, failure: AtomicReference<Exception?>): Boolean {
        while (true) {
            currentCoroutineContext().ensureActive()
            if (failure.get() != null) return false
            // Wait before reserving a send slot. Reconnecting workers must still be staggered.
            currentCoroutineContext()[ProductionNetwork]?.awaitReady()
            val version = updates.value
            val pause =
                synchronized(this) {
                    if (failure.get() != null) return false
                    val now = now()
                    when {
                        active >= limit || recovering > 0 && !retry -> -1L
                        next > now -> next - now
                        else -> {
                            waitingLabel = null
                            active++
                            next = now + spacing
                            return true
                        }
                    }
                }
            if (pause < 0) updates.first { it != version }
            else withTimeoutOrNull(pause) { updates.first { it != version } }
        }
    }

    // The service may retry one ambiguous speech submission. Each attempt gets a fresh
    // reservation. A successful take is committed outside this loop and never replayed here.
    internal suspend fun <T : Any> speech(
        location: String,
        parallelism: Int,
        failure: AtomicReference<Exception?>,
        report: (String) -> Unit,
        send: suspend () -> T,
    ): T? {
        var retries = 0
        var lastCode = 0
        var replayed = false
        try {
            while (acquire(retries > 0, failure)) {
                try {
                    currentCoroutineContext().ensureActive()
                    val serial = synchronized(this) { limit == 1 || parallelism == 1 }
                    report((if (serial) "单路" else "合成") + " · " + location)
                    return send()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    val http = e as? ServiceError
                    val network = currentCoroutineContext()[ProductionNetwork]
                    val drop = e as? NetworkDrop
                    val recover =
                        network != null && drop != null && drop.retryable &&
                            (!drop.uncertain || !replayed)
                    val transient = http?.code in setOf(429, 502, 503, 504)
                    if (
                        (!recover && !transient) ||
                            retries >= waits.size ||
                            (http?.retryAfterMs ?: 0L) > 120000
                    ) {
                        val reason = buildString {
                            append(location).append(" · ")
                            if (http == null && lastCode != 0)
                                append("MOSS ").append(lastCode).append(" · ")
                            append(e.userMessage())
                            if (http != null && retries > 0) append("（已重试 $retries 次）")
                            if (http != null && http.retryAfterMs > 120000) append("，请稍后继续")
                            if (transient || retries > 0 || drop?.uncertain == true)
                                append("。进度已保留，重试可能重复计费。")
                        }
                        val error =
                            when (e) {
                                is ServiceError -> ServiceError(e.code, reason, e.retryAfterMs)
                                is java.io.IOException -> java.io.IOException(reason, e)
                                else -> IllegalStateException(reason, e)
                            }
                        failure.compareAndSet(null, error)
                        throw error
                    }
                    if (drop?.uncertain == true) replayed = true
                    val ms = maxOf(waits[retries], http?.retryAfterMs ?: 0L)
                    lastCode = http?.code ?: 0
                    val reason = if (http != null) "MOSS $lastCode" else "网络中断"
                    network?.event("$reason · 第 ${retries + 1} 次重试")
                    val notice =
                        synchronized(this) {
                            if (retries == 0) recovering++
                            // Finish already submitted work, then give retries priority.
                            limit = if (limit <= 2 || retries > 0) 1 else minOf(2, parallelism)
                            next = maxOf(next, now() + ms)
                            retries++
                            val mode = if (limit == 1) "单路" else "$limit 路"
                            val seconds = (next - now() + 999) / 1000
                            "$reason · $location · $mode · $seconds 秒后重试 $retries/${waits.size}"
                                .also { waitingLabel = it }
                        }
                    report(notice)
                } finally {
                    synchronized(this) {
                        active--
                        updates.value++
                    }
                }
            }
            return null
        } finally {
            if (retries > 0)
                synchronized(this) {
                    recovering--
                    if (recovering == 0) waitingLabel = null
                    updates.value++
                }
        }
    }
}
