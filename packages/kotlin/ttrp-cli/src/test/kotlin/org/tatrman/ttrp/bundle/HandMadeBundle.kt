// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.bundle

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import java.nio.file.Files
import java.nio.file.Path

/** A small bundle of a program, whose manifest names every file with its sum. */
internal object HandMadeBundle {
    val FILES = mapOf("islands/crunch.sql" to "select 1\n", "run.sh" to "echo hi\n")

    /** Writes [files] into [dir] and a manifest that names them, as a list with [listed]. */
    fun write(
        dir: Path = Files.createTempDirectory("bundle"),
        files: Map<String, String> = FILES,
        listed: Boolean = false,
    ): Path {
        files.forEach { (path, text) -> put(dir, path, text) }
        val sums = files.mapValues { (_, text) -> BundleTar.sha256(text.toByteArray()) }
        name(dir, sums, listed)
        return dir
    }

    /** Writes the manifest of [dir], which names [sums]: a sum by its path. */
    fun name(
        dir: Path,
        sums: Map<String, String>,
        listed: Boolean = false,
    ) {
        val files: JsonElement =
            if (listed) {
                JsonArray(sums.map { (path, sum) -> text("path" to path, "sha256" to sum) })
            } else {
                text(*sums.toList().toTypedArray())
            }
        val world = text("qname" to "w", "fingerprint" to "sha256:w")
        val none = JsonArray(emptyList())
        val manifest =
            mapOf(
                "schemaVersion" to JsonPrimitive(2),
                "toolchain" to JsonPrimitive("org.tatrman:ttrp:test"),
                "world" to world,
                "islands" to none,
                "waves" to none,
                "files" to files,
            )
        put(dir, "manifest.json", "${JsonObject(manifest)}")
    }

    fun put(
        dir: Path,
        path: String,
        text: String,
    ): Path {
        val file = dir.resolve(path)
        Files.createDirectories(file.parent)
        return Files.writeString(file, text)
    }

    /** The entries of a package in their order, each with its text. */
    fun entries(tar: ByteArray): List<Pair<String, String>> =
        TarArchiveInputStream(tar.inputStream()).use { all ->
            generateSequence { all.nextEntry }.map { it.name to all.readBytes().decodeToString() }.toList()
        }

    private fun text(vararg of: Pair<String, String>) = JsonObject(of.associate { (k, v) -> k to JsonPrimitive(v) })
}
