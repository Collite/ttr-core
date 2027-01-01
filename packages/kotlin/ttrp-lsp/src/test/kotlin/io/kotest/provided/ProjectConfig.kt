// SPDX-License-Identifier: Apache-2.0
package io.kotest.provided

import io.kotest.core.config.AbstractProjectConfig
import io.kotest.core.extensions.Extension
import org.tatrman.ttrp.lsp.CaseLimit

/** Kotest looks for this class by its name. */
class ProjectConfig : AbstractProjectConfig() {
    override val extensions: List<Extension> = listOf(CaseLimit())
}
