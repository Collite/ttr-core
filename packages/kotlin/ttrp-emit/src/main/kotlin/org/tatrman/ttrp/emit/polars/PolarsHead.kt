// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.emit.polars

/** What every script begins with that runs on Polars. */
object PolarsHead {
    /**
     * Below it two decimals with different digits can give an empty value, and a condition then loses the row, without
     * an error. Nobody compares the Python of a run with the bundle's manifest, so the script does it before it reads.
     */
    const val LOWEST = "2.0.0"

    val TEXT: String =
        "import polars as pl\n" +
            "if int(pl.__version__.split(\".\")[0]) < ${LOWEST.substringBefore('.')}: " +
            "raise SystemExit(\"this script needs Polars $LOWEST or newer, and this Python has \" + pl.__version__ + " +
            "\": pip install 'polars>=$LOWEST'\")\n"
}
