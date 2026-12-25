// SPDX-License-Identifier: Apache-2.0

package org.tatrman.ttrp.yaml

import java.nio.charset.CharacterCodingException
import java.nio.file.FileSystemException
import java.nio.file.Files
import java.nio.file.Path

/** The two files a piece can be written in: `<name>.ttrp` and `<name>.ttrp.yaml`. */
object PieceFiles {
    const val TTR = ".ttrp"
    const val YAML = ".ttrp.yaml"

    /** Another way to end the name of a YAML file, and no document: whoever meets one says how the name ends. */
    const val YML = ".ttrp.yml"
    const val YML_SAID = "a piece in YAML is read from a file whose name ends with `$YAML`"

    fun isYaml(file: String): Boolean = file.endsWith(YAML)

    /** The text of [file]; one that is no UTF-8 is refused by the name of its file, as one that may not be read is. */
    fun read(file: Path): String =
        try {
            Files.readString(file)
        } catch (e: CharacterCodingException) {
            throw FileSystemException("$file", null, "it is no UTF-8 text").initCause(e)
        }

    /** Whether [file] is a document of TTR-P, in either form. */
    fun isDocument(file: String): Boolean = file.endsWith(TTR) || isYaml(file)

    /** The file beside [file] that would hold the same piece in the other form. */
    fun other(file: Path): Path {
        val name = file.fileName.toString()
        return file.resolveSibling(if (isYaml(name)) name.removeSuffix(YAML) + TTR else name.removeSuffix(TTR) + YAML)
    }

    /** [file] without its directories and without `.ttrp` or `.ttrp.yaml`: the name both forms share. */
    fun nameOf(file: String): String = file.substringAfterLast('/').removeSuffix(YAML).removeSuffix(TTR)
}
