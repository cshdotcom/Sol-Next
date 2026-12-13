package ai.sol.next.core.net

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class SolImageQuestionTest {
    private val mesh=SolMeshClient(routerBaseUrl="",publicEngineUrl="",deepseekBaseUrl="",worldPublicUrl="")
    private val photos=(1..6).map { SolInputImage("photo-$it","image/jpeg", if(it==3)"" else "read-$it") }
    private val request=SolMeshClient.ChatMessage("user","compare",imageBase64Png=photos.first().base64,imageBatch=photos)

    @Test fun openaiSingleTurnPreservesSixImagesAndEarlierText() {
        val text=SolMeshClient.ChatMessage("user","previous")
        val json=mesh.serializeMessagesJson(listOf(text,request))
        val blocks=json.single().jsonObject.getValue("content").jsonArray
        assertEquals(7,blocks.size)
        assertTrue(blocks.first().toString().contains("previous"))
        assertEquals(photos.map { "data:image/jpeg;base64,${it.base64}" },
            blocks.drop(1).map {it.jsonObject.getValue("image_url").jsonObject.getValue("url").jsonPrimitive.content})
    }
    @Test fun anthropicAndGeminiKeepOrder() {
        val a=Json.parseToJsonElement(mesh.buildAnthropicRequestJson("claude",listOf(request),null,false,true)).jsonObject
        val g=Json.parseToJsonElement(mesh.buildGeminiRequestJson("gemini",listOf(request),null,true)).jsonObject
        val blocks=a.getValue("messages").jsonArray.single().jsonObject.getValue("content").jsonArray
        val parts=g.getValue("contents").jsonArray.single().jsonObject.getValue("parts").jsonArray
        assertEquals(photos.map {it.base64},blocks.mapNotNull {it.jsonObject["source"]?.jsonObject?.get("data")?.jsonPrimitive?.content})
        assertEquals(photos.map {it.base64},parts.mapNotNull {it.jsonObject["inlineData"]?.jsonObject?.get("data")?.jsonPrimitive?.content})
    }
    @Test fun localOnlyNoSidecarAndNoImageBytesWhenTextFallback()=runBlocking {
        var invoked=false
        mesh.visionDistiller={_,_,_->invoked=true;"unexpected"}
        val text=mesh.distillImagesForTextModel(listOf(request)).single()
        assertFalse(invoked)
        assertFalse(text.hasImages)
        assertTrue(text.content.contains("Image 3 / 6: [No readable text"))
        assertTrue(text.content.contains("read-6"))
        assertFalse(text.content.contains("photo-"))
        val direct=mesh.serializeMessagesJson(listOf(request),allowImages=false).toString()
        assertFalse(direct.contains("image_url"))
        assertTrue(direct.contains("read-6"))
    }
    @Test fun singlePictureApiStillProducesOneImage() {
        val legacy=SolMeshClient.ChatMessage("user","one","abc","image/png")
        assertEquals("image/png",legacy.orderedImages().single().mime)
        assertEquals(2,mesh.serializeMessagesJson(listOf(legacy)).single().jsonObject.getValue("content").jsonArray.size)
    }
}
