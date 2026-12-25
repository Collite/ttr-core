// SPDX-License-Identifier: Apache-2.0

package org.tatrman.ttrp.yaml

import java.nio.file.Path

/** The two files a piece can be written in: `<name>.ttrp` and `<name>.ttrp.yaml`. */
object PieceFiles {
    const val TTR = ".ttrp"
    const val YAML = ".ttrp.yaml"

    fun isYaml(file: String): Boolean = file.endsWith(YAML)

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
