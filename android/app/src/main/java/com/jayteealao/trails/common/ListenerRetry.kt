package com.jayteealao.trails.common

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.retryWhen
import timber.log.Timber
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/** The wait before the [failures]th new listener after an error: 2 s, doubling, at most 30 s. */
internal fun listenerBackoffMs(failures: Long): Long =
    (2_000L shl failures.coerceIn(0L, 4L).toInt()).coerceAtMost(30_000L)

/**
 * How long a listener has to run before its failure counts as a new one: a listener that worked
 * this long and then dropped listens again after the shortest wait.
 */
internal val HEALTHY_LISTEN: Duration = 60.seconds

/**
 * Listens again after a listener error, waiting [listenerBackoffMs], for as long as the caller
 * collects: a Firestore snapshot listener sends nothing after an error. The wait grows with the
 * failures in a row and starts over once a listener ran for [HEALTHY_LISTEN], so a screen left
 * open for long never waits the longest wait after one dropped connection.
 */
fun <T> Flow<T>.retryWithBackoff(name: String, timeSource: TimeSource = TimeSource.Monotonic): Flow<T> = flow {
    var failures = 0L
    var started = timeSource.markNow()
    emitAll(
        this@retryWithBackoff
            .onStart { started = timeSource.markNow() }
            .retryWhen { cause, _ ->
                if (cause is CancellationException) return@retryWhen false
                if (started.elapsedNow() >= HEALTHY_LISTEN) failures = 0
                val wait = listenerBackoffMs(failures)
                failures++
                Timber.d(cause, "$name — listening again in ${wait}ms (failure $failures in a row)")
                delay(wait)
                true
            },
    )
}
