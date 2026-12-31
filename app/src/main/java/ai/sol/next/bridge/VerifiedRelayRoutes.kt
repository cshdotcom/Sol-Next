// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import ai.sol.next.core.net.SolMeshClient.PrimaryRouteSnapshot
import ai.sol.next.core.net.SolProviderGateway as Gateway
import ai.sol.next.personal.SolLocalCipher
import java.io.File
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.zip.CRC32

/** Only completed requests may populate this cache. A hit is a routing hint, never a request to replay. */
internal class VerifiedRelayRoutes(
    directory: File,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val file = File(directory.absoluteFile.normalize(), "routes-v1.bin")

    private data class Entry(val wire: String, val at: Long)
    private class Index {
        val entries = LinkedHashMap<ByteBuffer, Entry>()
        var dirty = false
    }

    private companion object {
        const val LIMIT = 64
        const val ROW_BYTES = 32 + 8 + 1 // fingerprint, timestamp, wire
        val lifetime = TimeUnit.HOURS.toMillis(24)
        val refresh = TimeUnit.MINUTES.toMillis(5)

        // All CLI sessions in the application share the same lock and hot index.
        val indexes = object : LinkedHashMap<File, Index>(4, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<File, Index>?) = size > 4
        }
    }

    /** Capture the choice for one attempt. Concurrent tools cannot change the
     * direction of a fallback while this request is already on the wire. */
    inner class Selection(private val owner: String, private val route: PrimaryRouteSnapshot) {
        val preferred = preference(owner, route)
        fun matches(other: PrimaryRouteSnapshot) = route == other
        fun confirmed(wire: String) = remember(owner, route, wire)
        fun rejected(wire: String) = forget(owner, route, wire)
    }

    fun preference(owner: String, route: PrimaryRouteSnapshot): String? {
        val key = fingerprint(owner, route)
        synchronized(indexes) {
            val index = index()
            val entry = index.entries[key] ?: return null
            if (fresh(entry, clock())) return entry.wire
            index.entries.remove(key)
            index.dirty = true
            return null
        }
    }

    fun remember(owner: String, route: PrimaryRouteSnapshot, wire: String) {
        if (wire != Gateway.PROTO_OPENAI && wire != Gateway.PROTO_OPENAI_RESPONSES) return
        val key = fingerprint(owner, route)
        synchronized(indexes) {
            val index = index()
            val entries = index.entries
            val now = clock()
            if (now < 0L) return
            val old = entries[key]
            // A long tool run should not force a disk sync on every round.
            if (!index.dirty && old != null && old.wire == wire && now - old.at in 0L until refresh) return
            entries.values.removeAll { !fresh(it, now) }
            entries.remove(key)
            if (entries.size >= LIMIT) entries.remove(entries.keys.first())
            entries[key] = Entry(wire, now)
            persist(index)
        }
    }

    fun forget(owner: String, route: PrimaryRouteSnapshot, wire: String) {
        val key = fingerprint(owner, route)
        synchronized(indexes) {
            val index = index()
            // An older failed turn must not erase a newer success on the other wire.
            if (index.entries[key]?.wire != wire) return
            index.entries.remove(key)
            persist(index)
        }
    }

    private fun fresh(entry: Entry, now: Long): Boolean =
        entry.at >= 0 && now >= entry.at && now - entry.at < lifetime

    private fun fingerprint(owner: String, route: PrimaryRouteSnapshot): ByteBuffer {
        val digest = MessageDigest.getInstance("SHA-256")
        val length = ByteBuffer.allocate(4)
        fun field(value: String) {
            val raw = value.toByteArray(Charsets.UTF_8)
            length.putInt(0, raw.size)
            digest.update(length.array())
            digest.update(raw)
        }
        field(owner)
        field(route.baseUrl)
        field(route.model)
        field(route.apiKey)
        field(Gateway.normalizeProtocol(route.protocol))
        return ByteBuffer.wrap(digest.digest())
    }

    private fun index(): Index = indexes.getOrPut(file) {
        // A missing or damaged cache never blocks inference.
        runCatching { read() }.getOrNull() ?: Index()
    }

    private fun read(): Index {
        val size = file.length()
        require(size in 4L..(LIMIT * ROW_BYTES + 4).toLong() && (size - 4) % ROW_BYTES == 0L)
        val bytes = ByteArray(size.toInt())
        file.inputStream().use { java.io.DataInputStream(it).readFully(bytes) }
        val buffer = ByteBuffer.wrap(bytes)
        require(buffer.int == checksum(bytes))
        val index = Index()
        val now = clock()
        while (buffer.hasRemaining()) {
            val key = ByteBuffer.wrap(ByteArray(32).also { buffer.get(it) })
            val timestamp = buffer.long
            val wire = when (buffer.get().toInt()) {
                1 -> Gateway.PROTO_OPENAI
                2 -> Gateway.PROTO_OPENAI_RESPONSES
                else -> error("wire")
            }
            val entry = Entry(wire, timestamp)
            if (fresh(entry, now)) index.entries[key] = entry
        }
        return index
    }

    private fun persist(index: Index) {
        // Keep the live result even when storage is unavailable and retry on the next save.
        index.dirty = runCatching {
            val buffer = ByteBuffer.allocate(4 + ROW_BYTES * index.entries.size)
            buffer.putInt(0)
            for ((key, entry) in index.entries) {
                buffer.put(key.duplicate())
                buffer.putLong(entry.at)
                buffer.put(if (entry.wire == Gateway.PROTO_OPENAI) 1.toByte() else 2.toByte())
            }
            buffer.putInt(0, checksum(buffer.array()))
            SolLocalCipher.writeBytesAtomically(file, buffer.array())
        }.isFailure
    }

    private fun checksum(bytes: ByteArray): Int =
        CRC32().apply { update(bytes, 4, bytes.size - 4) }.value.toInt()
}
