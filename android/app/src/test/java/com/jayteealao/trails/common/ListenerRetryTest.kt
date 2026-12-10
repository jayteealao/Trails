package com.jayteealao.trails.common

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

/** How a listener listens again after an error, and how long it waits. */
@OptIn(ExperimentalCoroutinesApi::class)
class ListenerRetryTest {

    @Test
    fun `the wait doubles from 2 s to at most 30 s`() {
        assertEquals(listOf(2_000L, 4_000L, 8_000L, 16_000L, 30_000L, 30_000L), (0L..5L).map(::listenerBackoffMs))
    }

    @Test
    fun `failures in a row wait longer each time`() = runTest {
        val times = mutableListOf<Long>()
        var listens = 0
        val source = flow<Int> {
            times += currentTime
            listens++
            if (listens < 4) throw IllegalStateException("denied")
            emit(listens)
        }
        assertEquals(listOf(4), source.retryWithBackoff("test", TestTimeSource()).toList())
        assertEquals(listOf(0L, 2_000L, 6_000L, 14_000L), times)
    }

    @Test
    fun `a listener that ran for long starts again at the shortest wait`() = runTest {
        val clock = TestTimeSource()
        val times = mutableListOf<Long>()
        var listens = 0
        val source = flow {
            times += currentTime
            listens++
            when (listens) {
                // Five quick failures in a row: the wait reaches 30 s.
                in 1..5 -> throw IllegalStateException("denied")
                // Then a listener that works for two minutes and drops.
                6 -> {
                    emit(listens)
                    clock += 120.seconds
                    throw IllegalStateException("dropped")
                }
                else -> emit(listens)
            }
        }
        val result = mutableListOf<Int>()
        val job = launch { source.retryWithBackoff("test", clock).take(2).toList(result) }
        job.join()
        assertEquals(listOf(6, 7), result)
        // After the drop the next listen comes 2 s later, not 30 s.
        assertEquals(2_000L, times[6] - times[5])
    }
}
