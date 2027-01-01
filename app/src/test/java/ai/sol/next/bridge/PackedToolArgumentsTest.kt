// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import kotlinx.serialization.json.*
import org.junit.Assert.assertThrows
import org.junit.Test

class PackedToolArgumentsTest {
    private fun obj(raw: String) = Json.parseToJsonElement(raw).jsonObject
    private fun validate(schema: String, args: String, strict: Boolean = false) {
        val function = buildJsonObject {
            put("name", "inspect")
            put("parameters", obj(schema))
            put("strict", strict)
        }
        PackedToolArguments.validate(function, obj(args))
    }
    private fun reject(schema: String, args: String, strict: Boolean = false) {
        assertThrows(IllegalArgumentException::class.java) { validate(schema, args, strict) }
    }

    @Test fun packedCallsCannotChangeOperationOrAddFields() {
        val schema = """{"type":"object","required":["op"],"additionalProperties":false,
            "properties":{"op":{"type":"string","enum":["inspect"]},"label":{"type":["string","null"]}}}"""
        for (strict in listOf(true, false)) {
            validate(schema, """{"op":"inspect","label":null}""", strict)
            for (args in listOf("{}", """{"op":true}""", """{"op":"delete"}""",
                """{"op":"inspect","extra":true}""", """{"op":"inspect","label":1}""")) reject(schema, args, strict)
        }
    }

    @Test fun checkBoundedItemsAndUnicodeLengthsInNestedObjects() {
        val schema = """{"minProperties":1,"maxProperties":1,"additionalProperties":{
            "type":"array","minItems":1,"maxItems":2,"items":{"type":"object","required":["id","label"],
              "properties":{"id":{"type":"integer","minimum":1,"exclusiveMaximum":3},
                "label":{"type":"string","minLength":1,"maxLength":1}}}}}"""
        validate(schema, """{"x":[{"id":1.0,"label":"😀"},{"id":2,"label":"中"}]}""", true)
        for (args in listOf("{}", """{"x":[]}""", """{"x":[{}]}""", """{"x":[{"id":3,"label":"a"}]}""",
            """{"x":[{"id":0,"label":"a"}]}""", """{"x":[{"id":1.5,"label":"a"}]}""",
            """{"x":[{"id":"1","label":"a"}]}""", """{"x":[{"id":1,"label":"ab"}]}""",
            """{"x":[{"id":1,"label":""}]}""")) reject(schema, args)
    }

    @Test fun combinationsAndConstantsDoNotCoerceStrings() {
        val schema = """{"properties":{"v":{"allOf":[
            {"anyOf":[{"type":"boolean"},{"type":"number","maximum":4}],"not":{"const":false}},
            {"oneOf":[{"const":true},{"type":"number","exclusiveMinimum":0},{"enum":[2.0]}]}
        ]}}}"""
        for (v in listOf("true","1.5","4")) validate(schema, """{"v":$v}""", true)
        for (v in listOf("false","2","5","0","null","\"true\"")) reject(schema, """{"v":$v}""")
    }

    @Test fun strictRejectsUnsupportedConstraintsEvenWhenNotSelected() {
        val schema = """{"properties":{"optional":{"type":"string","pattern":"(a+)+$"}}}"""
        reject(schema, "{}", true)
        reject("""{"anyOf":[{"type":"object"},{"unknown_constraint":true}]}""", "{}", true)
        // The non-strict subset does not execute arbitrary regexes.
        validate(schema, """{"optional":"abc"}""")
        reject(schema, """{"optional":7}""")
    }

    @Test fun nestedAndRepeatedAlternativesShareOneHardBudget() {
        val nested = (1..40).fold("{}") { child, _ -> """{"not":$child}""" }
        reject(nested, "{}")
        val repeated = """{"properties":{"values":{"items":{"anyOf":[{},{},{},{},{},{},{},{}]}}}}"""
        val many = "0,".repeat(5000) + "0"
        reject(repeated, """{"values":[$many]}""")
        reject("""{"properties":{"n":{"type":"number"}}}""", """{"n":1e5000000}""")
    }
}
