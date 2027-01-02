// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.expr

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import java.time.LocalDate
import java.time.LocalDateTime

/** The texts that a step on Polars takes for a date: those that PostgreSQL reads as the same one under every setting. */
class DateTextSpec :
    StringSpec({
        "a date is a year, a month and a day, and blanks around it do not count" {
            for (text in listOf("2026-01-02", "2026-1-2", " 2026-01-2\t", "\n2026-01-02\r")) {
                withClue(text) {
                    DateText.date(text) shouldBe LocalDate.of(2026, 1, 2)
                    DateText.timestamp(text) shouldBe LocalDateTime.of(2026, 1, 2, 0, 0)
                }
            }
        }

        "a timestamp has a time of day behind the date, and it is no date" {
            for ((text, expected) in mapOf(
                "2026-01-02 10:30" to LocalDateTime.of(2026, 1, 2, 10, 30),
                "2026-01-02T9:05:07" to LocalDateTime.of(2026, 1, 2, 9, 5, 7),
                "2026-01-02 00:00:00" to LocalDateTime.of(2026, 1, 2, 0, 0),
                " 2026-01-02 10:30:00.5Z " to LocalDateTime.of(2026, 1, 2, 10, 30, 0, 500_000_000),
                "2026-01-02 10:30:00.000001" to LocalDateTime.of(2026, 1, 2, 10, 30, 0, 1_000),
            )) {
                withClue(text) {
                    DateText.timestamp(text) shouldBe expected
                    DateText.date(text) shouldBe null
                }
            }
        }

        "every other text is neither" {
            for (text in listOf(
                "",
                " ",
                "abc",
                "today",
                "2026",
                "20260102",
                "2.1.2026",
                "2026/01/02",
                "26-01-02",
                "2026-02-30",
                "2026-13-01",
                "0000-01-01",
                "-2026-01-02",
                "2026-01-02Z",
                "2026-01-02 24:00",
                "2026-01-02 10",
                "2026-01-02 10:60",
                "2026-01-02 10:30:60",
                "2026-01-02 10:30+02:00",
                "2026-01-02 10:30:00.1234567",
                "2026-01-02 10:30 PM",
                "\u00a02026-01-02",
                "٢٠٢٦-01-02",
            )) {
                withClue(text) {
                    DateText.timestamp(text) shouldBe null
                    DateText.date(text) shouldBe null
                }
            }
        }
    })
