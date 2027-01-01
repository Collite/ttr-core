// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.lsp

import io.kotest.core.spec.style.StringSpec
import io.kotest.engine.test.TestResult
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.util.concurrent.CountDownLatch
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class CaseLimitSpec :
    StringSpec({
        "a case that waits for ever is red, with its name and the threads in the log" {
            val log = ByteArrayOutputStream()
            val limit = CaseLimit(300.milliseconds, 30.seconds, PrintStream(log, true)) {}
            val result =
                limit.intercept(testCase) {
                    runCatching { CountDownLatch(1).await() }
                    TestResult.Success(300.milliseconds)
                }
            result.isErrorOrFailure shouldBe true
            val name = "CaseLimitSpec: a case that waits for ever"
            result.errorOrNull?.message.orEmpty() shouldContain name
            "$log" shouldContain name
            "$log" shouldContain "CountDownLatch.await"
        }

        "a case that no interrupt ends, ends the run" {
            val log = ByteArrayOutputStream()
            val ended = CountDownLatch(1)
            val limit = CaseLimit(200.milliseconds, 200.milliseconds, PrintStream(log, true)) { ended.countDown() }
            limit.intercept(testCase) {
                while (ended.count > 0) runCatching { ended.await() }
                TestResult.Success(400.milliseconds)
            }
            ended.count shouldBe 0
            "$log" shouldContain "so the run ends here"
        }

        "a case that ends in time keeps its result" {
            val log = ByteArrayOutputStream()
            val done = TestResult.Success(1.milliseconds)
            CaseLimit(30.seconds, 1.seconds, PrintStream(log, true)) {}.intercept(testCase) { done } shouldBe done
            "$log" shouldBe ""
        }
    })
