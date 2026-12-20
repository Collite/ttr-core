// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.bundle

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue

/**
 * [SignatureVerifyTest] signs with the same library that verifies, so a change in both halves at once would pass it.
 * The keys and signatures here were written by GnuPG 2.5 over the bytes `the-plugin-jar-bytes` and are checked in, as a
 * publisher's would be. The private halves were thrown away.
 */
class SignatureLiteralKeyTest :
    StringSpec({
        fun resource(name: String): ByteArray =
            checkNotNull(SignatureLiteralKeyTest::class.java.getResourceAsStream("/signature/$name")) { name }
                .use { it.readBytes() }

        val jar = "the-plugin-jar-bytes".toByteArray()

        for (algorithm in listOf("rsa3072", "ed25519")) {
            "a GnuPG signature made with a checked-in $algorithm key verifies" {
                PluginSignature
                    .verifyDetached(jar, resource("$algorithm-signature.asc"), resource("$algorithm-key.asc"))
                    .shouldBeTrue()
            }

            "the same $algorithm signature does not cover other bytes" {
                PluginSignature
                    .verifyDetached(
                        "the-plugin-jar-byteS".toByteArray(),
                        resource("$algorithm-signature.asc"),
                        resource("$algorithm-key.asc"),
                    ).shouldBeFalse()
            }
        }

        "a signature is refused when the keyring holds only another key" {
            PluginSignature
                .verifyDetached(jar, resource("rsa3072-signature.asc"), resource("ed25519-key.asc"))
                .shouldBeFalse()
        }

        "two armored keys one after the other are read up to the first" {
            val both = resource("ed25519-key.asc") + resource("rsa3072-key.asc")
            PluginSignature.verifyDetached(jar, resource("ed25519-signature.asc"), both).shouldBeTrue()
            PluginSignature.verifyDetached(jar, resource("rsa3072-signature.asc"), both).shouldBeFalse()
        }
    })
