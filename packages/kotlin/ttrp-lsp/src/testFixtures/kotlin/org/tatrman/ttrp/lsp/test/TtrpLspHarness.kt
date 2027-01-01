// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.lsp.test

import org.eclipse.lsp4j.Diagnostic
import org.eclipse.lsp4j.DidChangeTextDocumentParams
import org.eclipse.lsp4j.DidOpenTextDocumentParams
import org.eclipse.lsp4j.InitializeParams
import org.eclipse.lsp4j.InitializeResult
import org.eclipse.lsp4j.Range
import org.eclipse.lsp4j.TextDocumentContentChangeEvent
import org.eclipse.lsp4j.TextDocumentItem
import org.eclipse.lsp4j.VersionedTextDocumentIdentifier
import org.eclipse.lsp4j.jsonrpc.Launcher
import org.eclipse.lsp4j.services.LanguageClient
import org.tatrman.ttrp.lsp.TtrpLanguageServer
import org.tatrman.ttrp.lsp.protocol.TtrpLanguageServerApi
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * The Kotlin twin of the TS `PassThrough` paired-connection harness (CLAUDE.md
 * §Cross-package integration tests): a [Connection] each way, one LSP4J launcher per
 * side, fully in-process — no sockets, no child process. The server binds the shared
 * erp-project world via [FixtureProjectResolver] and records ζ remaps via [renameParticipant].
 */
class TtrpLspHarness(
    /** Project resolution; default the shared erp-project fixture world, or e.g. a real walk-up resolver. */
    projects: org.tatrman.ttrp.lsp.project.ProjectResolver = FixtureProjectResolver(),
) : AutoCloseable {
    val renameParticipant = RecordingRenameParticipant()
    val server = TtrpLanguageServer(projects, listOf(renameParticipant))
    val client = RecordingLanguageClient()
    val remote: TtrpLanguageServerApi

    private val serverListening: java.util.concurrent.Future<Void>
    private val clientListening: java.util.concurrent.Future<Void>

    private val clientToServer = Connection()
    private val serverToClient = Connection()

    /** How many bytes of the server's the client has not read yet. */
    val unread: Long get() = serverToClient.unread

    init {
        val serverLauncher =
            Launcher
                .Builder<LanguageClient>()
                .setLocalService(server)
                .setRemoteInterface(LanguageClient::class.java)
                .setInput(clientToServer.input)
                .setOutput(serverToClient.output)
                .create()
        server.connect(serverLauncher.remoteProxy)

        val clientLauncher =
            Launcher
                .Builder<TtrpLanguageServerApi>()
                .setLocalService(client)
                .setRemoteInterface(TtrpLanguageServerApi::class.java)
                .setInput(serverToClient.input)
                .setOutput(clientToServer.output)
                .create()
        remote = clientLauncher.remoteProxy

        serverListening = serverLauncher.startListening()
        clientListening = clientLauncher.startListening()
    }

    fun initialize(rootUri: String? = null): InitializeResult {
        val params = InitializeParams()
        params.rootUri = rootUri
        return remote.initialize(params).get()
    }

    fun open(
        uri: String,
        text: String,
        languageId: String = "ttrp",
        version: Int = 1,
    ) {
        client.resetLatch(uri)
        remote.textDocumentService.didOpen(
            DidOpenTextDocumentParams(TextDocumentItem(uri, languageId, version, text)),
        )
    }

    /** Incremental change: splice [newText] into [range] at [version]. */
    fun change(
        uri: String,
        version: Int,
        range: Range,
        newText: String,
    ) {
        client.resetLatch(uri)
        val change = TextDocumentContentChangeEvent(range, newText)
        remote.textDocumentService.didChange(
            DidChangeTextDocumentParams(VersionedTextDocumentIdentifier(uri, version), listOf(change)),
        )
    }

    /** Full-document change (whole text replaced) at [version]. */
    fun replace(
        uri: String,
        version: Int,
        newText: String,
    ) {
        client.resetLatch(uri)
        remote.textDocumentService.didChange(
            DidChangeTextDocumentParams(
                VersionedTextDocumentIdentifier(uri, version),
                listOf(TextDocumentContentChangeEvent(newText)),
            ),
        )
    }

    fun awaitDiagnostics(
        uri: String,
        timeoutMs: Long = 5_000,
    ): List<Diagnostic> = client.awaitDiagnostics(uri, timeoutMs).diagnostics

    override fun close() {
        remote.textDocumentService // touch to keep proxy referenced
        val stopped = runCatching { remote.shutdown().get(STOP_SECONDS, TimeUnit.SECONDS) }
        runCatching { remote.exit() }
        serverListening.cancel(true)
        clientListening.cancel(true)
        clientToServer.output.close()
        serverToClient.output.close()
        if (stopped.exceptionOrNull() is TimeoutException) {
            throw AssertionError("the server did not answer `shutdown` within $STOP_SECONDS seconds")
        }
    }

    private companion object {
        const val STOP_SECONDS = 20L
    }
}
