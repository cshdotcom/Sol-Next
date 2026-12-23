// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

/** Bind the available Android getTasks overloads once per service.
 * The single-result limit is safe only when Android filters by display first.
 * Older releases need the full cross-display query before selecting the top. */
internal class DisplayTaskReader(private val manager: Any, taskClass: Class<*>) {
    private val display = runCatching { taskClass.getField("displayId") }.getOrNull()
    private val scoped: java.lang.reflect.Method?
    private val legacy: java.lang.reflect.Method?
    private val arity: Int

    init {
        val methods = manager.javaClass.methods.filter { it.name == "getTasks" }
        val int = Integer.TYPE
        val bool = java.lang.Boolean.TYPE
        scoped = methods.firstOrNull { it.parameterTypes.contentEquals(arrayOf(int, bool, bool, int)) }
        legacy = methods.filter { method ->
            val args = method.parameterTypes
            args.size in 1..3 && args[0] == int && args.drop(1).all { it == bool }
        }.minByOrNull { it.parameterCount }
        arity = legacy?.parameterCount ?: 0
    }

    fun top(displayId: Int): Any? {
        val result = scoped(displayId, 1)
        if (result != null) {
            val first = result.firstOrNull() ?: return null
            if (display == null || matches(first, displayId)) return first
            // A vendor implementation may ignore the display argument.
            // Never substitute another display's foreground.
            return scoped(displayId, 32)?.firstOrNull { matches(it, displayId) }
        }
        return legacy().firstOrNull { matches(it, displayId) }
    }

    fun all(displayId: Int): List<Any> =
        scoped(displayId, 32) ?: legacy().filter { matches(it, displayId) }

    private fun matches(task: Any, id: Int): Boolean =
        runCatching { display?.getInt(task) == id }.getOrDefault(false)

    @Suppress("UNCHECKED_CAST")
    private fun scoped(displayId: Int, limit: Int): List<Any>? = runCatching {
        scoped?.invoke(manager, limit, false, false, displayId) as? List<Any>
    }.getOrNull()

    @Suppress("UNCHECKED_CAST")
    private fun legacy(): List<Any> = runCatching {
        when (arity) {
            1 -> legacy?.invoke(manager, 50)
            2 -> legacy?.invoke(manager, 50, false)
            3 -> legacy?.invoke(manager, 50, false, false)
            else -> null
        } as? List<Any>
    }.getOrNull().orEmpty()
}
