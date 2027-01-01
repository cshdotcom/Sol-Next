// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import java.math.BigDecimal
import kotlinx.serialization.json.*

/** Packing moves the selected function's schema out of the provider's validator. */
internal object PackedToolArguments {
    private val groups = setOf("allOf", "anyOf", "oneOf")
    private val children = setOf("items", "additionalProperties", "not")
    private val known = groups + children + setOf(
        "type", "properties", "required", "enum", "const", "minItems", "maxItems",
        "minLength", "maxLength", "minProperties", "maxProperties", "minimum", "maximum",
        "exclusiveMinimum", "exclusiveMaximum", "description", "title", "default", "examples",
    )

    fun validate(function: JsonObject, args: JsonObject) {
        val strict = function["strict"]
        require(strict == null || strict == JsonPrimitive(true) || strict == JsonPrimitive(false))
        val schema = function["parameters"]
        if (schema == null) {
            require(strict != JsonPrimitive(true))
            return
        }
        require(schema is JsonObject)
        val validator = Validator()
        if (strict == JsonPrimitive(true)) validator.checkSchema(schema, 0)
        require(validator.matches(schema, args, 0))
    }

    private class Validator {
        // Shared by every branch. Exhaustion must never become a successful "not" or "anyOf".
        private var remaining = 32_768
        private fun spend(depth: Int, cost: Int = 1) {
            require(depth <= 32 && cost <= remaining)
            remaining -= cost
        }

        // Check even unused optional fields and alternatives. No provider-supplied
        // regular expressions are compiled, and schema references are never followed.
        fun checkSchema(node: JsonElement, depth: Int) {
            spend(depth)
            if (node == JsonPrimitive(true) || node == JsonPrimitive(false)) return
            require(node is JsonObject && node.keys.all { it in known })
            node["properties"]?.jsonObject?.values?.forEach { checkSchema(it, depth + 1) }
            for (key in children) node[key]?.let { checkSchema(it, depth + 1) }
            for (key in groups) node[key]?.jsonArray?.forEach { checkSchema(it, depth + 1) }
        }

        private fun JsonElement.number(): BigDecimal {
            require(this is JsonPrimitive && !isString && content.length <= 128)
            return requireNotNull(content.toBigDecimalOrNull()?.takeIf { it.scale() in -4096..4096 })
        }

        private fun JsonObject.sizeAllowed(size: Int, kind: String): Boolean {
            fun bound(key: String, default: Int): Int {
                val n = get(key) ?: return default
                require(n is JsonPrimitive && !n.isString)
                return requireNotNull(n.intOrNull?.takeIf { it >= 0 })
            }
            return size in bound("min$kind", 0)..bound("max$kind", Int.MAX_VALUE)
        }

        private fun equal(a: JsonElement, b: JsonElement, depth: Int): Boolean {
            spend(depth)
            return when {
                a is JsonObject && b is JsonObject -> a.size == b.size && a.all { (k, v) ->
                    b[k]?.let { equal(v, it, depth + 1) } == true
                }
                a is JsonArray && b is JsonArray ->
                    a.size == b.size && a.indices.all { equal(a[it], b[it], depth + 1) }
                a !is JsonPrimitive || b !is JsonPrimitive -> false
                a.isString || b.isString || a is JsonNull || b is JsonNull ||
                    a.booleanOrNull != null || b.booleanOrNull != null -> {
                    spend(depth, minOf(a.content.length, b.content.length) / 128)
                    a == b
                }
                else -> a.number().compareTo(b.number()) == 0
            }
        }

        fun matches(schema: JsonElement, value: JsonElement, depth: Int): Boolean {
            spend(depth)
            if (schema is JsonPrimitive) {
                require(!schema.isString)
                return requireNotNull(schema.booleanOrNull)
            }
            require(schema is JsonObject)
            val numeric = if (value is JsonPrimitive && value !is JsonNull &&
                !value.isString && value.booleanOrNull == null) value.number() else null
            fun isType(type: JsonElement): Boolean {
                spend(depth)
                require(type is JsonPrimitive && type.isString)
                return when (type.content) {
                    "object" -> value is JsonObject
                    "array" -> value is JsonArray
                    "string" -> value is JsonPrimitive && value.isString
                    "boolean" -> value is JsonPrimitive && !value.isString && value.booleanOrNull != null
                    "null" -> value is JsonNull
                    "number" -> numeric != null
                    "integer" -> numeric != null && numeric.stripTrailingZeros().scale() <= 0
                    else -> throw IllegalArgumentException("Unknown schema type")
                }
            }
            schema["type"]?.let {
                if (if (it is JsonArray) it.none(::isType) else !isType(it)) return false
            }
            schema["const"]?.let { if (!equal(it, value, depth)) return false }
            schema["enum"]?.let { if (it.jsonArray.none { option -> equal(option, value, depth) }) return false }
            for (key in groups) {
                val options = schema[key]?.jsonArray ?: continue
                require(options.isNotEmpty())
                val count = options.count { matches(it, value, depth + 1) }
                if (count == 0 || key == "oneOf" && count != 1 || key == "allOf" && count != options.size) return false
            }
            schema["not"]?.let { if (matches(it, value, depth + 1)) return false }
            when (value) {
                is JsonObject -> {
                    if (!schema.sizeAllowed(value.size, "Properties")) return false
                    schema["required"]?.jsonArray?.forEach {
                        spend(depth)
                        require(it is JsonPrimitive && it.isString)
                        if (it.content !in value) return false
                    }
                    val fields = schema["properties"]?.jsonObject
                    for ((key, item) in value) {
                        spend(depth)
                        val rule = fields?.get(key) ?: schema["additionalProperties"] ?: continue
                        if (!matches(rule, item, depth + 1)) return false
                    }
                }
                is JsonArray -> {
                    if (!schema.sizeAllowed(value.size, "Items")) return false
                    schema["items"]?.let { rule -> if (!value.all { matches(rule, it, depth + 1) }) return false }
                }
                is JsonPrimitive -> if (value.isString) {
                    spend(depth, value.content.length / 128)
                    if (!schema.sizeAllowed(value.content.codePointCount(0, value.content.length), "Length")) return false
                } else if (numeric != null) {
                    schema["minimum"]?.let { if (numeric < it.number()) return false }
                    schema["maximum"]?.let { if (numeric > it.number()) return false }
                    schema["exclusiveMinimum"]?.let { if (numeric <= it.number()) return false }
                    schema["exclusiveMaximum"]?.let { if (numeric >= it.number()) return false }
                }
            }
            return true
        }
    }
}
