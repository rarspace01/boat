package boat.core

import org.springframework.stereotype.Component
import java.time.Duration
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * What the end of the process waits for. A restart which was asked for ([close]) lets the running *jobs* finish, e.g.
 * writing the copy of a video, and no new one starts. A *step* is the short part of a job which must not be cut in the middle,
 * e.g. the copy taking the place of the video: every end of the process waits for it, also a forced one ([terminate]).
 */
@Component
class ShutdownGuard {
    private val lock = ReentrantLock()
    private val stepEnded = lock.newCondition()
    private var isClosed = false
    private var isTerminated = false
    private var jobs = 0
    private var steps = 0

    val isBusy: Boolean get() = lock.withLock { jobs > 0 || steps > 0 }

    /** No new jobs from now on, the running ones finish. */
    fun close() = lock.withLock { isClosed = true }

    /** False if boat is about to end: then the job must not start. Else [endJob] has to follow. */
    fun beginJob(): Boolean = lock.withLock { !isClosed && !isTerminated && true.also { jobs++ } }

    fun endJob() = lock.withLock { jobs-- }

    /** False if boat is ending: then nothing may be changed. Else [endStep] has to follow. */
    fun beginStep(): Boolean = lock.withLock { !isTerminated && true.also { steps++ } }

    fun endStep() = lock.withLock {
        steps--
        stepEnded.signalAll()
    }

    /** boat ends now: no new steps, waits for the running ones, at most [maxWait]. False if one still runs. */
    fun terminate(maxWait: Duration = MAX_WAIT): Boolean = lock.withLock {
        isTerminated = true
        var left = maxWait.toNanos()
        while (steps > 0 && left > 0) left = stepEnded.awaitNanos(left)
        steps == 0
    }

    companion object {
        /** Longer than any step takes, a service manager kills a process which doesn't end soon anyway. */
        private val MAX_WAIT: Duration = Duration.ofNanos(TimeUnit.SECONDS.toNanos(30))
    }
}
