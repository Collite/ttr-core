// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.lsp

import io.kotest.core.extensions.TestCaseExtension
import io.kotest.core.test.TestCase
import io.kotest.engine.test.TestResult
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.withContext
import java.io.FileDescriptor
import java.io.FileOutputStream
import java.io.PrintStream
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * A case that waits for ever ends here, with its name and with what every thread does at that moment. Its thread is
 * interrupted, and the case is red. Where that does not help, as with two threads that wait for each other's classes, the
 * whole run ends. Kotest's own limit does not interrupt a thread that waits.
 */
class CaseLimit(
    private val limit: Duration = 60.seconds,
    private val grace: Duration = 10.seconds,
    /** The process's own stderr: Gradle shows it at once, and it is not lost with the process. */
    private val out: PrintStream = PrintStream(FileOutputStream(FileDescriptor.err), true),
    private val endRun: () -> Unit = { Runtime.getRuntime().halt(1) },
) : TestCaseExtension {
    override suspend fun intercept(
        testCase: TestCase,
        execute: suspend (TestCase) -> TestResult,
    ): TestResult {
        val name = "${testCase.spec::class.simpleName}: ${testCase.name.name}"
        val over = AtomicReference<AssertionError>()
        val worker = AtomicReference<Thread>()
        val case = Executors.newSingleThreadExecutor { task -> daemon(task, "case").also(worker::set) }
        val clock = Executors.newSingleThreadScheduledExecutor { task -> daemon(task, "case-limit") }
        clock.schedule({
            over.set(AssertionError("$name: not at its end after $limit; the threads stand in the log"))
            out.println("$name: not at its end after $limit. The threads:\n${threads()}")
            worker.get()?.interrupt()
        }, limit.inWholeMilliseconds, TimeUnit.MILLISECONDS)
        clock.schedule({
            out.println("$name: the interrupt did not end it, so the run ends here.")
            endRun()
        }, (limit + grace).inWholeMilliseconds, TimeUnit.MILLISECONDS)
        try {
            val result = withContext(case.asCoroutineDispatcher()) { execute(testCase) }
            return over.get()?.let { TestResult.Error(result.duration, it) } ?: result
        } finally {
            clock.shutdownNow()
            case.shutdown()
        }
    }

    private fun daemon(
        task: Runnable,
        name: String,
    ) = Thread(task, name).apply { isDaemon = true }

    private fun threads() =
        Thread.getAllStackTraces().entries.sortedBy { it.key.name }.joinToString("\n") { (thread, frames) ->
            "\"${thread.name}\" ${thread.state}" + frames.joinToString("") { "\n    at $it" }
        }
}
