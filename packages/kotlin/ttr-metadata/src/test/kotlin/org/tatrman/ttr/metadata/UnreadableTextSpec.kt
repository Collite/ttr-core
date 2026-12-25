// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttr.metadata

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.tatrman.ttr.metadata.source.FileBasedSource
import org.tatrman.ttr.metadata.source.LocalFsStorage
import java.nio.file.Files

/** A model text that is no UTF-8 ends the load, and the load says which one it is. */
class UnreadableTextSpec :
    StringSpec({
        "the load names the text" {
            val root = Files.createTempDirectory("latin")
            try {
                Files.write(root.resolve("latin.ttrm"), "model er // ".toByteArray() + byteArrayOf(0xe9.toByte(), 0x0a))
                val result = MetadataLoader(FileBasedSource("test", 100, LocalFsStorage("test", root))).load()
                result.model shouldBe null
                result.issues.single().message shouldContain "latin.ttrm"
                result.issues.single().message shouldContain "no UTF-8"
            } finally {
                root.toFile().deleteRecursively()
            }
        }
    })
