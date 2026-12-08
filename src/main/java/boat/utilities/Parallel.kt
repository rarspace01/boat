package boat.utilities

import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Future

/** Requests which don't depend on each other at the same time, each on a virtual thread of its own. */
object Parallel {

    private val executor = Executors.newVirtualThreadPerTaskExecutor()

    fun <T> async(task: () -> T): Future<T> = executor.submit(Callable { task() })

    /** The result of the task, an exception of it is thrown as it is. */
    fun <T> Future<T>.await(): T =
        try {
            get()
        } catch (e: ExecutionException) {
            throw e.cause ?: e
        }

    /** The results of the tasks in their order. */
    fun <T> all(tasks: List<() -> T>): List<T> =
        if (tasks.size <= 1) tasks.map { it() } else tasks.map { async(it) }.map { it.await() }
}
