// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.lsp

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import org.tatrman.ttrp.lsp.test.TtrpLspHarness
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class HarnessSpec :
    StringSpec({
        "initialize handshake advertises the Stage-4.1 capabilities" {
            TtrpLspHarness().use { h ->
                val result = h.initialize()
                val caps = result.capabilities
                caps.shouldNotBeNull()
                caps.hoverProvider.left shouldBe true
                caps.definitionProvider.left shouldBe true
                caps.renameProvider.right.prepareProvider shouldBe true
                caps.textDocumentSync.left shouldBe org.eclipse.lsp4j.TextDocumentSyncKind.Incremental
            }
        }

        "clean close after initialize does not hang" {
            val h = TtrpLspHarness()
            h.initialize()
            h.close()
        }

        // The analysis thread is held in the middle of a long list of findings, for the client does not read on.
        "findings that are on their way when the server stops arrive whole, and the stop is answered" {
            TtrpLspHarness().use { h ->
                h.initialize()
                val reading = CountDownLatch(1)
                val readOn = CountDownLatch(1)
                h.client.beforeFindings = { uri ->
                    if (uri == "file:///first.ttrp") {
                        reading.countDown()
                        readOn.await(30, TimeUnit.SECONDS)
                    }
                }
                h.open("file:///first.ttrp", "x = load(nope)\n")
                reading.await(30, TimeUnit.SECONDS) shouldBe true
                val long = (1..60).joinToString("") { "x$it = load(nope$it)\n" }
                h.open("file:///long.ttrp", long)
                val analysis = Thread.getAllStackTraces().keys.filter { it.name == "ttrp-analysis" }
                val sending = { analysis.any { t -> t.stackTrace.any { it.methodName == "awaitSpace" } } }
                val limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
                while (h.unread <= 1024 && !sending() && System.nanoTime() < limit) Thread.sleep(10)
                (h.unread > 1024 || sending()) shouldBe true

                val stopped = h.remote.shutdown()
                analysis.forEach { it.join(10_000) }
                readOn.countDown()
                stopped.get(10, TimeUnit.SECONDS)
                val found = h.client.latest("file:///long.ttrp").shouldNotBeNull()
                found.diagnostics.sumOf { it.message.length } shouldBeGreaterThan 1024
            }
        }
    })
