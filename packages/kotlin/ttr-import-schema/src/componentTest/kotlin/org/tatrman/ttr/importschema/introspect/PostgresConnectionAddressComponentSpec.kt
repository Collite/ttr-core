// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttr.importschema.introspect

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import org.testcontainers.postgresql.PostgreSQLContainer
import java.sql.DriverManager
import java.sql.SQLException

/**
 * What the PostgreSQL driver makes of the encryption parameters in a `--jdbc-url`. The container offers no encryption, so
 * an address that insists on it is refused with SQLSTATE 08004, and an address that connects did not insist. Of those,
 * only `sslmode=disable` stays unencrypted against a server that does offer encryption.
 */
class PostgresConnectionAddressComponentSpec :
    StringSpec({
        var pg: PostgreSQLContainer? = null

        beforeSpec {
            pg = PostgreSQLContainer("postgres:16-alpine").also { it.start() }
        }

        afterSpec {
            pg?.stop()
        }

        fun connect(parameter: String) {
            val container = pg!!
            val address = "jdbc:postgresql://${container.host}:${container.firstMappedPort}/${container.databaseName}"
            DriverManager.getConnection("$address$parameter", container.username, container.password).close()
        }

        "an address that does not insist on encryption connects" {
            for (parameter in listOf("", "?ssl=false", "?ssl=False", "?sslmode=disable", "?sslmode=prefer")) {
                withClue(parameter) { connect(parameter) }
            }
        }

        "an address that insists on encryption is refused by a server without it" {
            for (parameter in listOf("?ssl", "?ssl=", "?ssl=true", "?ssl=TRUE", "?sslmode=require")) {
                withClue(parameter) { shouldThrow<SQLException> { connect(parameter) }.sqlState shouldBe "08004" }
            }
        }

        // Driver 42.7.4 ignored every one of these: it encrypted if the server offered it, and connected unencrypted if not.
        "an `ssl` value other than true, false or nothing is refused by name" {
            for (value in listOf("1", "0", "yes", "no", "on", "off", "require", "%20true")) {
                val refused = shouldThrow<SQLException> { connect("?ssl=$value") }
                withClue(value) {
                    refused.sqlState shouldBe "08001"
                    refused.message shouldBe "Invalid ssl value: ${value.replace("%20", " ")}"
                }
            }
        }
    })
