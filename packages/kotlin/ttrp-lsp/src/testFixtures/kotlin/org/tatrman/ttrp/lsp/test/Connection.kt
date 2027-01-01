// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.lsp.test

import java.io.InputStream
import java.io.InterruptedIOException
import java.io.OutputStream
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicLong

/**
 * One direction between the two ends of the harness: what is written to [output] is read from [input]. A write never
 * waits and never breaks off, as on the stdio of an editor. Java's pipes have room for 1,024 bytes: a thread that waited
 * there for more was interrupted by `shutdown`, the rest of its message was never sent, and the other end took the next
 * answers for that rest and waited for ever.
 */
internal class Connection {
    private val sent = LinkedBlockingQueue<ByteArray>()
    private val waiting = AtomicLong()

    /** How many bytes are written and not read yet. */
    val unread: Long get() = waiting.get()

    val output: OutputStream =
        object : OutputStream() {
            override fun write(b: Int) = write(byteArrayOf(b.toByte()))

            override fun write(
                b: ByteArray,
                off: Int,
                len: Int,
            ) {
                // An empty piece is the end.
                if (len == 0) return
                waiting.addAndGet(len.toLong())
                sent.add(b.copyOfRange(off, off + len))
            }

            override fun close() {
                sent.add(END)
            }
        }

    val input: InputStream =
        object : InputStream() {
            private var piece = END
            private var at = 0
            private var ended = false

            override fun read(): Int {
                if (!more()) return -1
                waiting.decrementAndGet()
                return piece[at++].toInt() and 0xff
            }

            override fun read(
                b: ByteArray,
                off: Int,
                len: Int,
            ): Int {
                if (len == 0) return 0
                if (!more()) return -1
                val count = minOf(len, piece.size - at)
                piece.copyInto(b, off, at, at + count)
                at += count
                waiting.addAndGet(-count.toLong())
                return count
            }

            override fun available(): Int = piece.size - at

            /** Waits for the next piece when this one is read; false at the end. */
            private fun more(): Boolean {
                if (at < piece.size) return true
                if (ended) return false
                piece =
                    try {
                        sent.take()
                    } catch (_: InterruptedException) {
                        throw InterruptedIOException("interrupted while it waited for the other end")
                    }
                at = 0
                ended = piece.isEmpty()
                return !ended
            }
        }

    private companion object {
        val END = ByteArray(0)
    }
}
