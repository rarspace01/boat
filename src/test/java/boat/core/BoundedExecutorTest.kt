package boat.core

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

internal class BoundedExecutorTest {

    @Test
    fun shouldRunAtMostItsLimitAtATime() {
        val executor = BoundedExecutor(3)
        val running = AtomicInteger()
        val mostAtOnce = AtomicInteger()

        (1..12).map {
            executor.submit {
                mostAtOnce.accumulateAndGet(running.incrementAndGet(), ::maxOf)
                Thread.sleep(50)
                running.decrementAndGet()
            }
        }.forEach { it.get() }

        assertThat(mostAtOnce.get()).isEqualTo(3)
        executor.shutdownNow()
    }

    @Test
    fun shouldCancelTheTasksWhichWaitWhenItIsShutDown() {
        val executor = BoundedExecutor(1)
        val blocking = CountDownLatch(1)
        val hasThePermit = CountDownLatch(1)
        val first = executor.submit { hasThePermit.countDown(); blocking.await() }
        // the tasks race for the permit on their own threads, the second one is only submitted once the first has it
        assertThat(hasThePermit.await(5, TimeUnit.SECONDS)).isTrue()
        val waiting = executor.submit { }

        // the waiting task has a virtual thread which waits for the permit
        Thread.sleep(50)
        executor.shutdownNow()

        assertThat(executor.awaitTermination(5, TimeUnit.SECONDS)).isTrue()
        assertThat(waiting.isCancelled).isTrue()
        assertThat(first.isDone).isTrue()
    }
}
