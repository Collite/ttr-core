// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.bundle

import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest

/** The folder holds no whole bundle, so nothing is packed. The message says what is wrong with it. */
class NotWhole(
    message: String,
) : IllegalArgumentException(message)

/**
 * Packs a built bundle — its `manifest.json` and the files that it names, nothing else that lies in the folder —
 * into the **verbatim F-lite bundle tar** the door deploy API (`POST /v1/envelopes`) ingests — the exact
 * artifact whose `sha256:` is the envelope's `artifact.bundleHash` (contracts §6/§13).
 *
 * The tar is byte-deterministic (bytewise path order, mtime 0, uid/gid 0, mode 0644, no uname/gname) —
 * the same pattern the snapshot writer uses — so re-taring the same bundle re-derives the same hash, also after a
 * run in its folder. Entry names are POSIX-relative to the bundle root, so `manifest.json` sits at the tar root where
 * the door's lenient reader (`BundleReader.extractManifest`) looks for it.
 */
object BundleTar {
    private const val MANIFEST = "manifest.json"

    /** [NotWhole] when a named file is no plain file of the bundle at [bundleDir], or not the one that was built. */
    fun pack(bundleDir: Path): ByteArray {
        val root = bundleDir.toRealPath()
        val manifest = Files.readAllBytes(plain(root, MANIFEST))
        val named = BundlePlaces.named(BundlePlaces.parsed(manifest.decodeToString()))
        if (named.isEmpty()) throw NotWhole("its $MANIFEST cannot be read, or names no file")
        val files =
            named.mapValues { (path, sum) ->
                // Read once, so what is compared is what is packed.
                Files.readAllBytes(plain(root, path)).also {
                    if (sha256(it) != sum) throw NotWhole("$path is not as it was built, by the sum in its $MANIFEST")
                }
            }
        return tar(files + (MANIFEST to manifest))
    }

    /** Where [path] is in [root]. It has to be a plain file there, with no link on the way. */
    private fun plain(
        root: Path,
        path: String,
    ): Path {
        val parts = runCatching { Path.of(path) }.getOrNull()
        if (parts == null || parts.isAbsolute || parts.any { "$it" in NO_NAMES }) {
            throw NotWhole("its $MANIFEST names $path, which is no file of the bundle")
        }
        val way = parts.runningFold(root) { at, part -> at.resolve(part) }.drop(1)
        return when {
            way.any(Files::isSymbolicLink) -> throw NotWhole("$path is a link, or behind one")
            !Files.exists(way.last()) -> throw NotWhole("$path is missing")
            !Files.isRegularFile(way.last()) -> throw NotWhole("$path is no file")
            else -> way.last()
        }
    }

    private fun tar(files: Map<String, ByteArray>): ByteArray {
        val out = ByteArrayOutputStream()
        TarArchiveOutputStream(out).use { tar ->
            tar.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX)
            for ((name, bytes) in files.toSortedMap(BYTEWISE)) {
                val e = TarArchiveEntry(name)
                e.setModTime(0L)
                e.setIds(0, 0)
                e.setNames("", "")
                e.mode = MODE_0644
                e.size = bytes.size.toLong()
                tar.putArchiveEntry(e)
                tar.write(bytes)
                tar.closeArchiveEntry()
            }
            tar.finish()
        }
        return out.toByteArray()
    }

    /** `sha256:<hex>` over [bytes] — identical to the door's `BundleReader.sha256` (§6 content-address). */
    fun sha256(bytes: ByteArray): String =
        "sha256:" + MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private val NO_NAMES = setOf("", ".", "..")

    private const val MODE_0644 = 420 // 0o644

    private val BYTEWISE =
        Comparator<String> { a, b ->
            val x = a.toByteArray(Charsets.UTF_8)
            val y = b.toByteArray(Charsets.UTF_8)
            val n = minOf(x.size, y.size)
            for (i in 0 until n) {
                val c = (x[i].toInt() and 0xff) - (y[i].toInt() and 0xff)
                if (c != 0) return@Comparator c
            }
            x.size - y.size
        }
}
