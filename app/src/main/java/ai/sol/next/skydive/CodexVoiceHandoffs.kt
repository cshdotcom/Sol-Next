/* SPDX-License-Identifier: Apache-2.0 */
package ai.sol.next.skydive

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.UUID

/** In-memory only. Never restore screen content into another login, or a different chat. */
internal object CodexVoiceHandoffs {
    data class Item(val id: String, val owner: String, val path: String?, val text: String)

    internal const val CAPACITY = 32
    private val queue = MutableStateFlow<List<Item>>(emptyList())
    val pending: StateFlow<List<Item>> = queue.asStateFlow()
    private var currentOwner: String? = null
    private var currentPath: String? = null

    @Synchronized
    fun setPath(owner: String?, path: String) {
        if (owner != currentOwner || owner.isNullOrBlank()) {
            currentOwner = owner
            currentPath = null
            queue.value = emptyList()
        }
        if (owner.isNullOrBlank()) return
        currentPath = path.takeIf { it.isNotBlank() }
        if (currentPath != null && queue.value.any { it.path == null }) {
            queue.value = queue.value.map { if (it.path == null) it.copy(path = currentPath) else it }
        }
    }

    @Synchronized
    fun enqueue(owner: String?, text: String): Boolean {
        if (owner.isNullOrBlank() || text.isBlank() || queue.value.size >= CAPACITY) return false
        if (currentOwner != null && owner != currentOwner) return false
        currentOwner = owner
        queue.value = queue.value + Item(UUID.randomUUID().toString(), owner, currentPath, text.trim())
        return true
    }

    @Synchronized
    fun acknowledge(owner: String?, id: String, path: String): Boolean {
        if (owner.isNullOrBlank() || owner != currentOwner || path.isBlank()) return false
        val head = queue.value.firstOrNull { it.owner == owner && it.path == path } ?: return false
        if (head.id != id) return false
        queue.value = queue.value - head
        return true
    }
}
