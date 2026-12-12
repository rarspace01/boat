package boat.utilities

import java.util.concurrent.AbstractExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

/**
 * Runs each task on a virtual thread of its own, at most [limit] at a time: for blocking IO against one resource, a
 * remote or an API. A task waiting for its turn holds a virtual thread, not a thread of the platform.
 */
class BoundedExecutor(val limit: Int) : AbstractExecutorService() {
    private val threads = Executors.newVirtualThreadPerTaskExecutor()
    private val permits = Semaphore(limit)

    override fun execute(command: Runnable) {
        threads.execute {
            try {
                permits.acquire()
            } catch (e: InterruptedException) {
                // shut down while waiting, the task never runs
                (command as? Future<*>)?.cancel(false)
                return@execute
            }
            try {
                // a permit freed by the shutdown doesn't let a waiting task start
                if (threads.isShutdown) (command as? Future<*>)?.cancel(false) else command.run()
            } finally {
                permits.release()
            }
        }
    }

    override fun shutdown() = threads.shutdown()
    override fun shutdownNow(): List<Runnable> = threads.shutdownNow()
    override fun isShutdown() = threads.isShutdown
    override fun isTerminated() = threads.isTerminated
    override fun awaitTermination(timeout: Long, unit: TimeUnit) = threads.awaitTermination(timeout, unit)
}
