// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.rules

/**
 * A constant with blanks at its end that something is compared with. The service reads and compares every text without
 * them, so it would be equal to none: the service refuses the step where it sees the constant, and else says nothing.
 */
object PaddedText {
    fun isPadded(text: String): Boolean = text.endsWith(' ')

    fun said(text: String): String = "\"$text\" has a blank at its end, and a text that is compared has none"
}
