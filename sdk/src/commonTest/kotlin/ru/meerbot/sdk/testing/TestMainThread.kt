package ru.meerbot.sdk.testing

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import kotlin.coroutines.CoroutineContext

/**
 * «Главный поток» теста — то, что у `MeerBot` даёт `Dispatchers.Main.immediate`.
 *
 * `ChatController` требует, чтобы и его методы управления, и его `scope` жили на одном потоке:
 * флаги экрана — обычные поля, а участки задач между точками приостановки атомарны только
 * относительно главного потока. Тест, зовущий `stop()` с потока JUnit при `scope` на
 * `Dispatchers.Default`, ловит перемежения, невозможные в проде: например, `stop()` между
 * `setReady(true)` и `startPolling()` старта — и вечный опрос в scope.
 *
 * Управление — через [run]; `scope` — на [dispatcher]. Как и `Main.immediate`, диспетчер не
 * откладывает задачу, если её запускают уже с главного потока.
 */
class TestMainThread : AutoCloseable {

    private val executor = Executors.newSingleThreadExecutor { task ->
        Thread(task, "test-main").apply { isDaemon = true }
    }
    private val thread: Thread = executor.submit(Callable { Thread.currentThread() }).get()

    val dispatcher: CoroutineDispatcher = object : CoroutineDispatcher() {
        override fun isDispatchNeeded(context: CoroutineContext): Boolean = Thread.currentThread() !== thread

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            try {
                executor.execute(block)
            } catch (e: RejectedExecutionException) {
                // Тест закончился, поток остановлен: задачу отменяем и даём ей дойти до конца
                // где угодно — так же поступает `ExecutorCoroutineDispatcher` после `close()`.
                context.cancel(CancellationException("test-main закрыт", e))
                Dispatchers.IO.dispatch(context, block)
            }
        }

        override fun toString(): String = "TestMainThread"
    }

    /** Выполнить [block] на главном потоке и вернуть результат. */
    fun <T> run(block: () -> T): T = runBlocking(dispatcher) { block() }

    /** Выполнить suspend-[block] на главном потоке (догон, ожидание состояния вместе со стартом). */
    fun <T> runSuspending(block: suspend CoroutineScope.() -> T): T = runBlocking(dispatcher, block)

    override fun close() {
        executor.shutdown()
    }
}
