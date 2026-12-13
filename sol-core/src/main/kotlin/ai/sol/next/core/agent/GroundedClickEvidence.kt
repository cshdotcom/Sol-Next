package ai.sol.next.core.agent

import kotlinx.serialization.json.*

internal object GroundedClickEvidence {
    suspend fun navigation(raw: String, before: UiSnapshot?, read: suspend () -> UiSnapshot?): String? {
        val action = raw.trim().lowercase()
        if (action.isEmpty()) return null
        if (!ObservedTarget.navigation(action)) return action
        if (before == null) return null
        if (!before.isGameOrCanvas) {
            val after = read() ?: return null
            if (!ObservedTarget.stillSame(before, after)) return null
            if (before.elements.isEmpty() && after.elements.isEmpty() && before.structuralHash.isBlank() &&
                (before.frameDHash.isBlank() || before.frameDHash != after.frameDHash)) return null
        }
        return "back"
    }

    fun key(tool: String, args: JsonObject, snapshot: UiSnapshot?): String {
        if (tool == "ui_action_chain") {
            val first = (args["steps"] as? JsonArray)?.firstOrNull() as? JsonObject
            if (first != null) when ((first["op"] as? JsonPrimitive)?.content?.lowercase()) {
                "click" -> return key("ui_click", first, snapshot)
                "navigate" -> return key("ui_navigate", first, snapshot)
            }
        }
        if (tool == "ui_navigate" && ObservedTarget.navigation((args["action"] as? JsonPrimitive)?.content.orEmpty())) return "ui_navigate:back"
        if (tool != "ui_click" || snapshot == null || snapshot.isGameOrCanvas) return ObservedTarget.key(tool,args,snapshot)
        val normalized = SolGroundedActionValidator.canonicalizeCoordinates(args,snapshot.widthPx,snapshot.heightPx)
        fun field(k:String) = (normalized[k] as? JsonPrimitive)?.content.orEmpty()
        val x = field("x").toIntOrNull()
        val y = field("y").toIntOrNull()
        val target = field("id").removePrefix("#").toIntOrNull()?.let(snapshot::elementById)
            ?: SolPrecisionGroundingEngine.disambiguateElementByText(field("text"),snapshot,x,y,field("near_text"))
            ?: if (x!=null && y!=null) SolPrecisionGroundingEngine.magneticSnapCoordinate(x,y,snapshot).element else null
        return if (target==null) ObservedTarget.key(tool,normalized,snapshot)
            else ObservedTarget.key(tool,buildJsonObject { put("id",target.id) },snapshot)
    }
}
