package cn.tingmo.app

import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class RequestGateTest {
    @Test
    fun priorityAndSerialFallbackLastThroughNextChapter() = runBlocking {
        withTimeout(5000) {
            val gate = RequestGate(0, listOf(15, 15, 15))
            val failure = AtomicReference<Exception?>()
            val sends = mutableListOf<Int>()
            var active = 0
            var peak = 0
            var attempts = 0
            suspend fun task(id: Int) =
                gate.speech("第 $id 句", 4, failure, {}) {
                    sends += id
                    if (id == 1 && ++attempts <= 2) throw ServiceError(502, "MOSS 502")
                    active++
                    peak = maxOf(peak, active)
                    try {
                        delay(16)
                    } finally {
                        active--
                    }
                    id
                }
            repeat(2) { chapter ->
                val workers =
                    (1..4).map { i ->
                        async(start = CoroutineStart.UNDISPATCHED) { task(chapter * 4 + i) }
                    }
                assertEquals((1..4).map { chapter * 4 + it }, workers.awaitAll())
            }
            assertEquals(listOf(1, 1, 1), sends.take(3))
            assertEquals(10, sends.size)
            assertEquals(1, peak)
        }
    }

    @Test
    fun neverStackRetriesAcrossConcurrentFailures() = runBlocking {
        withTimeout(5000) {
            val gate = RequestGate(0, listOf(25, 25, 25))
            val failure = AtomicReference<Exception?>()
            val barrier = CompletableDeferred<Unit>()
            val starts = mutableListOf<Int>()
            var retriesInFlight = 0
            val tasks =
                (1..4).map { id ->
                    async(start = CoroutineStart.UNDISPATCHED) {
                        var attempt = 0
                        gate.speech("第 $id 句", 4, failure, {}) {
                            starts += id
                            if (++attempt == 1) {
                                if (starts.size == 4) barrier.complete(Unit)
                                barrier.await()
                                throw ServiceError(503, "MOSS 503")
                            }
                            assertEquals(1, ++retriesInFlight)
                            delay(10)
                            retriesInFlight--
                            id
                        }
                    }
                }
            assertEquals(listOf(1, 2, 3, 4), tasks.awaitAll())
            assertEquals(8, starts.size)
        }
    }

    @Test
    fun recheckCooldownForWorkersAlreadyWaiting() = runBlocking {
        withTimeout(5000) {
            val gate = RequestGate(35, listOf(110, 110, 110))
            val failure = AtomicReference<Exception?>()
            val starts = mutableListOf<Long>()
            var failed = 0L
            val tasks =
                (1..3).map { id ->
                    async(start = CoroutineStart.UNDISPATCHED) {
                        gate.speech("第 $id 句", 3, failure, {}) {
                            starts += System.nanoTime()
                            if (starts.size == 1) {
                                delay(5)
                                failed = System.nanoTime()
                                throw ServiceError(504, "MOSS 504")
                            }
                            id
                        }
                    }
                }
            tasks.awaitAll()
            assertEquals(4, starts.size)
            assertTrue(starts[1] - failed >= 105_000_000L)
            assertTrue(starts.zipWithNext().all { (a, b) -> b - a >= 30_000_000L })
        }
    }
}
