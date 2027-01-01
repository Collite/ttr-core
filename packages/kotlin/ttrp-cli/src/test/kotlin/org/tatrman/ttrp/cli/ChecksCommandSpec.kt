// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.cli

import com.github.ajalt.clikt.core.subcommands
import com.github.ajalt.clikt.testing.CliktCommandTestResult
import com.github.ajalt.clikt.testing.test
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors

/** `ttrp checks` against a server of our own that answers as an `automation` service does. */
class ChecksCommandSpec :
    StringSpec({
        "a check that passes: the answer is kept as it came, and nothing of the token is said" {
            Service(running(2), DONE).use { s ->
                val r = s.checks("--piece", "workflow:release", "--piece", "recipe:block")
                r.ends(0)
                Files.readString(s.out) shouldBe DONE
                s.asked shouldContainExactly
                    listOf(
                        """POST /automation/checks {"slot":"feat/x \"y\"","pieces":["workflow:release","recipe:block"]}""",
                        "GET /automation/checks/c-1 ",
                        "GET /automation/checks/c-1 ",
                        "GET /automation/checks/c-1 ",
                    )
                s.tokens.distinct() shouldContainExactly listOf("Bearer $SECRET")
                r.output shouldContain "2 cases: 2 passed, 0 failed"
            }
        }

        "without a piece the service chooses" {
            Service(DONE).use { s ->
                s.checks().ends(0)
                s.asked.first() shouldBe """POST /automation/checks {"slot":"feat/x \"y\""}"""
            }
        }

        "a case that failed, and a piece without a case" {
            val failed = DONE.replace(""""case":"b","passed":true""", """"case":"b\u001b[2J","passed":false""")
            Service(failed).use { s ->
                val r = s.checks()
                r.ends(1)
                r.output shouldContain "FAILED recipe:block: b"
                r.output shouldNotContain "\u001b"
                Files.readString(s.out) shouldBe failed
            }
            Service(DONE).use { s ->
                val r = s.checks("--piece", "workflow:other")
                r.ends(1)
                r.output shouldContain "NO CASE workflow:other"
            }
            Service(DONE.replace(NONE, """"withoutCases":["recipe:late","llm_call:typing"]""")).use { s ->
                val r = s.checks()
                r.ends(1)
                r.output shouldContain "NO CASE recipe:late"
                r.output shouldContain "NO CASE llm_call:typing"
            }
            // What the service names as not looked at can be of a kind that this command does not know.
            Service(EMPTY.replace(NONE, """"withoutCases":["job:try_block"]""")).use { s ->
                val r = s.checks()
                r.ends(1)
                r.output shouldContain "NO CASE job:try_block"
                r.output shouldContain "there was no golden case to run"
                r.output shouldNotContain "nothing to check"
            }
        }

        "a piece whose bundle the service cannot read lacks no case, and is not passed" {
            val both = """"withoutCases":["job:try_block","recipe:late"],"notRead":["job:try_block"]"""
            Service(DONE.replace(NONE, both)).use { s ->
                val r = s.checks()
                r.ends(1)
                r.output shouldContain "NOT READ job:try_block: the service cannot read its bundle"
                r.output shouldNotContain "NO CASE job:try_block"
                r.output shouldContain "NO CASE recipe:late"
            }
            // It counts by itself too, beside cases that passed and without any.
            for (answer in listOf(DONE, EMPTY)) {
                Service(answer.replace(NONE, """$NONE,"notRead":["recipe:late"]""")).use { s ->
                    withClue(answer) { s.checks().ends(1) }
                }
            }
            Service(EMPTY.replace(NONE, """$NONE,"notRead":[]""")).use { s -> s.checks().ends(0) }
        }

        "a branch that changed no piece and no case has nothing to check, and the line says what was compared" {
            Service(EMPTY).use { s ->
                val r = s.checks()
                r.ends(0)
                r.output shouldContain
                    "nothing to check: no piece and no case of $BUNDLE differs from main's"
                r.output shouldNotContain "0 cases"
                Files.readString(s.out) shouldBe EMPTY
            }
            // Somebody meant a piece, so an empty answer does not pass.
            Service(EMPTY).use { s ->
                val r = s.checks("--piece", "workflow:release")
                r.ends(1)
                r.output shouldContain "NO CASE workflow:release"
                r.output shouldNotContain "nothing to check"
            }
        }

        "main is not compared with itself, for that is always empty; its pieces are checked by name" {
            Service(EMPTY).use { s ->
                val r = s.checks("--slot", "main")
                r.ends(2)
                r.output shouldContain "`--piece`"
                s.asked.size shouldBe 0
            }
            Service(DONE).use { s ->
                s.checks("--slot", "main", "--piece", "workflow:release").ends(0)
                s.asked.first() shouldBe """POST /automation/checks {"slot":"main","pieces":["workflow:release"]}"""
            }
        }

        "a call to measure goes with its model beside what the service chooses, and an earlier score says so" {
            Service(MEASURED).use { s ->
                // Only the first `=` parts the two.
                val r = s.checks("--measure", "typing=small-7", "--measure", "other=eu/small:7=b")
                r.ends(0)
                s.asked.first() shouldBe
                    """POST /automation/checks {"slot":"feat/x \"y\"","measure":""" +
                    """[{"llmCall":"typing","model":"small-7"},{"llmCall":"other","model":"eu/small:7=b"}]}"""
                r.output shouldContain "llm_call:typing: 0.9"
                r.output shouldNotContain "0.9, "
                r.output shouldContain "llm_call:other: 0.8, measured by the check c-0"
                Files.readString(s.out) shouldBe MEASURED
            }
        }

        "a call to measure that the answer does not have, or has no score of, is not passed" {
            Service(EMPTY).use { s ->
                val r = s.checks("--measure", "typing=small-7")
                r.ends(1)
                r.output shouldContain "NO CASE llm_call:typing"
                r.output shouldNotContain "nothing to check"
            }
            Service(MEASURED.replace(""""score":0.9""", """"score":null,"reason":"it asks small-8"""")).use { s ->
                val r = s.checks("--measure", "typing=small-7")
                r.ends(1)
                r.output shouldContain "NOT MEASURED llm_call:typing: it asks small-8"
            }
        }

        // The line shows that the service has an older commit, or that nobody has built; the option stays in a pipeline.
        "when nothing but the calls to measure was checked, the line says so and what was compared" {
            val line = "nothing else to check: no other piece of b1 differs from main's"
            val both = arrayOf("--measure", "typing=small-7", "--measure", "other=small-7")
            Service(MEASURED).use { s ->
                val r = s.checks(*both)
                r.ends(0)
                r.output shouldContain line
                r.output shouldNotContain "0 cases"
                // `other` was changed, so it is more than what was asked for.
                s.checks("--measure", "typing=small-7").output shouldNotContain "nothing else"
                s.checks("--slot", "main", *both).output shouldNotContain "nothing else"
            }
            for (more in listOf(
                MEASURED.replace(NONE, """"withoutCases":["recipe:late"]"""),
                MEASURED.replace(NONE, """$NONE,"notRead":["recipe:late"]"""),
                MEASURED.replace(""""cases":[]""", """"cases":[{"piece":"recipe:late","case":"a","passed":true}]"""),
            )) {
                Service(more).use { s -> s.checks(*both).output shouldNotContain "nothing else" }
            }
        }

        "main has something to do when a call of it is to be measured" {
            Service(MEASURED).use { s ->
                s.checks("--slot", "main", "--measure", "typing=small-7").ends(0)
                s.asked.first() shouldBe
                    """POST /automation/checks {"slot":"main","measure":[{"llmCall":"typing","model":"small-7"}]}"""
            }
        }

        "a call to measure that is written wrongly, or beside a piece, does not reach the service" {
            Service(DONE).use { s ->
                for (wrong in listOf("typing", "typing=", "=small-7", "llm_call:typing=small-7", "typing=small 7")) {
                    val r = s.checks("--measure", wrong)
                    withClue(wrong) {
                        r.ends(2)
                        r.output shouldContain "`$wrong`"
                        r.output shouldContain "<call>=<model>"
                    }
                }
                val r = s.checks("--measure", "typing=small-7", "--piece", "workflow:release")
                r.ends(2)
                r.output shouldContain "`--piece`"
                s.asked.size shouldBe 0
            }
        }

        "a service that does not know the field refuses it, and the command says which version does" {
            Service(DONE, start = 400).use { s ->
                val r = s.checks("--measure", "typing=small-7")
                r.ends(2)
                r.output shouldContain "`--measure` needs `automation` 0.17.0 or newer"
                // Without the field a 400 has another reason.
                s.checks().output shouldNotContain "--measure"
            }
        }

        "a case that something else ended has neither passed nor failed, and the reason is said" {
            val deadline = "the deadline of 60 s"
            for ((reason, says) in listOf(""","reason":"$deadline"""" to deadline, "" to "no reason is given")) {
                val open = DONE.replace(""""case":"b","passed":true""", """"case":"b","passed":null$reason""")
                Service(open).use { s ->
                    val r = s.checks()
                    r.ends(1)
                    r.output shouldContain "NOT DECIDED recipe:block: b: $says"
                    r.output shouldNotContain "FAILED"
                    r.output shouldContain "2 cases: 1 passed, 0 failed, 1 not decided"
                    Files.readString(s.out) shouldBe open
                }
            }
        }

        "a score is no verdict, and a call that was not measured is one" {
            fun of(score: String) =
                """{"state":"done","bundleId":"b","cases":[],$NONE,"scores":[{"llmCall":"typing",$score}]}"""
            Service(of(""""score":0.1""")).use { s ->
                val r = s.checks("--piece", "llm_call:typing")
                r.ends(0)
                r.output shouldContain "llm_call:typing: 0.1"
            }
            Service(of(""""score":null,"reason":"a new model"""")).use { s ->
                val r = s.checks("--piece", "llm_call:typing")
                r.ends(1)
                r.output shouldContain "NOT MEASURED llm_call:typing: a new model"
                r.output shouldNotContain "NO CASE"
            }
        }

        "a check that does not end is not a passed one, and an earlier answer does not stay" {
            Service(running(1000)).use { s ->
                Files.writeString(s.out, DONE)
                val r = s.checks("--timeout", "1")
                r.ends(2)
                r.output shouldContain "did not end in 1 seconds"
                Files.exists(s.out) shouldBe false
            }
        }

        "the service may be away for a while when the check has begun" {
            Service("503", "drop", DONE).use { s -> s.checks().ends(0) }
        }

        "not allowed, not known, sent elsewhere: each ends with 2 and is asked once" {
            for ((status, says) in listOf(
                401 to "does not take the token",
                403 to "does not allow this",
                404 to "404",
                302 to "sends elsewhere",
                503 to "503",
                200 to "200",
            )) {
                Service(DONE, start = status).use { s ->
                    val r = s.checks()
                    withClue(status) {
                        r.ends(2)
                        r.output shouldContain says
                        s.asked.size shouldBe 1
                        Files.exists(s.out) shouldBe false
                    }
                }
            }
            Service("403").use { s -> s.checks().ends(2) }
        }

        "why the service refused is said, in the form that it has there and in a proxy's" {
            Service(DONE, start = 404).use { s ->
                val r = s.checks()
                r.ends(2)
                r.output shouldContain "the service answered 404: it refused (piece_unknown · it has the token ***)"
            }
            val flat = """{"error":"no_route","message":"nothing is here"}"""
            Service(DONE, start = 404, refusal = flat).use { s ->
                s.checks().output shouldContain "it refused (no_route · nothing is here)"
            }
        }

        "why a token was not taken is said: one that has expired is not a wrong one" {
            val expired =
                """{"error":{"code":"unauthenticated","message":"a verified bearer token is required",""" +
                    """"detail":{"reason":"expired","more":"not for here"}}}"""
            Service(DONE, start = 401, refusal = expired).use { s ->
                val r = s.checks()
                r.ends(2)
                r.output shouldContain
                    "it does not take the token (unauthenticated · a verified bearer token is required · expired)"
                r.output shouldNotContain "not for here"
            }
        }

        "a silent service, and one that is not there" {
            Service("silent").use { s ->
                val r = s.checks("--timeout", "1")
                r.ends(2)
                r.output shouldContain "did not end in 1 seconds"
            }
            val gone = Service(DONE).also { it.close() }
            val r = gone.checks()
            r.ends(2)
            r.output shouldContain "was not reached"
        }

        "answers that are no check" {
            Service(DONE.replace(",$NONE", "")).use { s ->
                val r = s.checks()
                r.ends(2)
                r.output shouldContain "withoutCases"
            }
            // Read as empty, each of these would say that there is nothing to check.
            for ((there, instead) in listOf(
                ""","scores":[]""" to "",
                """"scores":[]""" to """"scores":null""",
                """"scores":[]""" to """"scores":["typing"]""",
                """"cases":[]""" to """"cases":[null]""",
                NONE to """"withoutCases":[null]""",
                NONE to """"withoutCases":[{"piece":"recipe:late"}]""",
                NONE to """$NONE,"notRead":null""",
                NONE to """$NONE,"notRead":[7]""",
                """"bundleId":"$BUNDLE",""" to "",
                """"bundleId":"$BUNDLE"""" to """"bundleId":""""",
            )) {
                val answer = EMPTY.replace(there, instead)
                withClue(answer) {
                    (answer == EMPTY) shouldBe false
                    Service(answer).use { s -> s.checks().ends(2) }
                }
            }
            for (answer in listOf("[]", "<html/>", "{}", """{"state":"gone"}""", """{"state":"done"}""")) {
                Service(answer).use { s -> withClue(answer) { s.checks().ends(2) } }
            }
            Service(DONE, id = "../../runs").use { s ->
                val r = s.checks()
                r.ends(2)
                s.asked.size shouldBe 1
            }
        }

        "what is asked wrongly does not reach the service" {
            Service(DONE).use { s ->
                s.checks("--piece", "release").let {
                    it.ends(2)
                    it.output shouldContain "`release` is no piece"
                }
                s.asked.size shouldBe 0
            }
            for (address in listOf(
                "automation",
                "ftp://a.example",
                "https://me:pass@a.example",
                "http://a.example",
                "https://a.example/a#b",
            )) {
                val r = run(address, Files.createTempDirectory("checks").resolve("a.json"))
                withClue(address) { r.ends(2) }
            }
        }

        "an answer without a place ends with 2, and no check is begun for it" {
            Service(DONE).use { s ->
                val file = Files.writeString(Files.createTempDirectory("checks").resolve("a"), "x")
                run(s.address, file.resolve("answer.json")).let {
                    it.ends(2)
                    it.output shouldContain "cannot be written"
                }
                s.asked.size shouldBe 0
                Files.readString(file) shouldBe "x"
            }
        }

        "a token that is broken over two lines is not sent, and not said" {
            Service(DONE).use { s ->
                val command = TtrpCommand().subcommands(ChecksCommand())
                val asked = listOf("checks", "--service", s.address, "--slot", "a", "--out", "${s.out}")
                val r = command.test(asked, envvars = mapOf("TTR_AUTOMATION_TOKEN" to "$SECRET\nmore"))
                r.ends(2)
                r.output shouldContain "TTR_AUTOMATION_TOKEN"
                s.asked.size shouldBe 0
            }
        }

        "the help names the variable of the token, and no option takes one" {
            val help = ttrp().test(listOf("checks", "--help"))
            help.output shouldContain "TTR_AUTOMATION_TOKEN"
            help.output shouldNotContain "--token"
        }
    })

private const val SECRET = "s3cr3t-token"
private const val RUNNING = """{"state":"running"}"""
private const val NONE = """"withoutCases":[]"""
private const val DONE =
    """{"state":"done", "bundleId":"b1","cases":[""" +
        """{"piece":"workflow:release","fingerprint":"sha256:1","case":"a","passed":true,"diff":{}},""" +
        """{"piece":"recipe:block","fingerprint":"sha256:2","case":"b","passed":true,"diff":{}}],$NONE,"scores":[]}"""
private const val MEASURED =
    """{"state":"done","bundleId":"b1","cases":[],$NONE,"scores":[{"llmCall":"typing","score":0.9},""" +
        """{"llmCall":"other","score":0.8,"checkId":"c-0"}]}"""
private const val BUNDLE = "preview:feat/x@0123456789ab"
private const val EMPTY = """{"state":"done","bundleId":"$BUNDLE","cases":[],$NONE,"scores":[]}"""

private fun running(times: Int) = List(times) { RUNNING }.joinToString("|")

private fun run(
    address: String,
    out: Path,
    vararg more: String,
): CliktCommandTestResult =
    TtrpCommand()
        .subcommands(ChecksCommand(pause = Duration.ofMillis(5)))
        .test(
            listOf("checks", "--service", address, "--slot", "feat/x \"y\"", "--out", "$out", *more),
            envvars = mapOf("TTR_AUTOMATION_TOKEN" to SECRET),
        )

private fun CliktCommandTestResult.ends(code: Int) {
    withClue(output) { statusCode shouldBe code }
    output shouldNotContain SECRET
}

/** Answers the state with [states], one after another and the last one on and on; `|` stands between several of one text. */
private class Service(
    vararg states: String,
    private val start: Int = 202,
    private val id: String = "c-1",
    private val refusal: String =
        """{"error":{"code":"piece_unknown","message":"it has the token $SECRET","detail":{}}}""",
) : AutoCloseable {
    private val states = states.flatMap { it.split("|") }
    private var next = 0
    private val threads = Executors.newCachedThreadPool()
    val asked = CopyOnWriteArrayList<String>()
    val tokens = CopyOnWriteArrayList<String>()
    val out: Path = Files.createTempDirectory("checks").resolve("answer.json")
    private val server =
        HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).also {
            it.executor = threads
            it.createContext("/") { e -> answer(e) }
            it.start()
        }

    /** Also when the server is gone. */
    val address = "http://127.0.0.1:${server.address.port}/"

    fun checks(vararg more: String) = run(address, out, *more)

    private fun answer(e: HttpExchange) {
        asked += "${e.requestMethod} ${e.requestURI} ${e.requestBody.readBytes().decodeToString()}"
        tokens += e.requestHeaders.getFirst("Authorization").orEmpty()
        if (e.requestMethod == "POST") {
            if (start == 302) e.responseHeaders.add("Location", "/automation/checks/elsewhere")
            val begun = """{"checkId":"$id","message":"it has the token $SECRET"}"""
            return e.send(start, if (start in 200..299) begun else refusal)
        }
        val state = synchronized(this) { states[minOf(next++, states.lastIndex)] }
        when {
            state == "silent" -> runCatching { Thread.sleep(5_000) }
            state == "drop" -> e.close()
            state.toIntOrNull() != null -> e.send(state.toInt(), "{}")
            else -> e.send(200, state)
        }
    }

    private fun HttpExchange.send(
        status: Int,
        body: String,
    ) {
        val bytes = body.toByteArray()
        sendResponseHeaders(status, bytes.size.toLong())
        responseBody.use { it.write(bytes) }
    }

    override fun close() {
        server.stop(0)
        threads.shutdownNow()
    }
}
