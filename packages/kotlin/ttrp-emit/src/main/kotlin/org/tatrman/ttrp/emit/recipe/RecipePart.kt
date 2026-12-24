// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.emit.recipe

import org.tatrman.ttrp.emit.sql.EmitColumn

/** One maximal single-storage door read, shared across all outputs by content and storage. */
data class RecipePart(
    val name: String,
    val storage: String,
    val engine: String,
    val sql: String,
    val columns: List<EmitColumn>,
    val params: List<String>,
) {
    val file: String get() = "parts/$name.sql"

    companion object {
        /** A part named by its content. The storage belongs to it: one text on two databases is two reads. */
        fun of(
            storage: String,
            engine: String,
            sql: String,
            columns: List<EmitColumn>,
            params: List<String>,
        ): RecipePart {
            val hash =
                java.security.MessageDigest
                    .getInstance("SHA-256")
                    .digest((storage + "\n" + sql).toByteArray())
                    .joinToString("") { "%02x".format(it) }
            return RecipePart("p_" + hash.take(8), storage, engine, sql, columns, params)
        }
    }
}
