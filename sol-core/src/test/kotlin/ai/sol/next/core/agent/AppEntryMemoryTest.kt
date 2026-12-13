package ai.sol.next.core.agent

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files

class AppEntryMemoryTest {
    private val primary=UiElement(1,"button","搜索",resourceId="app:id/search_primary",className="android.widget.Button",
        bounds=UiBounds(20,50,450,120),clickable=true)
    private val other=primary.copy(id=2,resourceId="app:id/search_secondary",bounds=UiBounds(600,50,900,120))
    private fun frame()=UiSnapshot(1,7,pkg="app.shop",activity="ShopHome",elements=listOf(primary,other.copy(label="帮助"),
        UiElement(3,"text","credential-and-query-not-for-storage",bounds=UiBounds(40,200,800,300))))
    private val now=1900000000000L
    private fun train(context:AppEntryMemory.Context,count:Int=3,page:UiSnapshot=frame(),target:UiElement=primary) {
        repeat(count){context.verified(context.ticket(page,"search-entry",target),now)}
    }
    @Test fun reuseNeedsRepeatedVerifiedResultsAndAMatchingVisibleCandidate() {
        val memory=AppEntryMemory();val context=memory.context("app.shop","101:updated")!!
        val page=frame();val ambiguous=page.copy(elements=page.elements.map {if(it.id==2)other else it})
        assertNull(context.choose(ambiguous,"search-entry",listOf(primary,other),now))
        train(context,2);assertNull(context.choose(ambiguous,"search-entry",listOf(primary,other),now))
        train(context,1)
        assertEquals(primary,context.choose(ambiguous,"search-entry",listOf(primary,other),now))
        assertNull(context.choose(ambiguous,"other-operation",listOf(primary,other),now))
        assertNull(context.choose(ambiguous,"search-entry",listOf(other),now))
    }
    @Test fun changedVersionLayoutAndApplicationInvalidateReuse() {
        val memory=AppEntryMemory();val c=memory.context("app.shop","101")!!;train(c)
        assertNull(memory.context("app.shop","102")!!.choose(frame(),"search-entry",listOf(primary),now))
        assertNull(memory.context("app.other","101")!!.choose(frame().copy(pkg="app.other"),"search-entry",listOf(primary),now))
        val moved=primary.copy(bounds=UiBounds(40,150,500,240))
        val page=frame().copy(elements=listOf(moved,other))
        assertNull(c.choose(page,"search-entry",listOf(moved,other),now))
        assertNull(c.choose(frame().copy(widthPx=2400,heightPx=1080),"search-entry",listOf(primary),now))
    }
    @Test fun aFailedReceiptRemovesTheAssociationWithoutExploration() {
        val memory=AppEntryMemory();val c=memory.context("app.shop","101")!!;train(c)
        assertNotNull(c.choose(frame(),"search-entry",listOf(primary),now))
        c.failed(c.ticket(frame(),"search-entry",primary))
        assertNull(c.choose(frame(),"search-entry",listOf(primary),now))
        assertTrue(memory.export().entries.isEmpty())
    }
    @Test fun conflictingSuccessesKeepThePageAmbiguous() {
        val memory=AppEntryMemory();val c=memory.context("app.shop","101")!!;train(c)
        val page=frame().copy(elements=frame().elements.map {if(it.id==2)other else it})
        c.verified(c.ticket(page,"search-entry",other),now)
        assertNull(c.choose(page,"search-entry",listOf(primary,other),now))
    }
    @Test fun cacheSurvivesReloadWithoutStoringTextValuesOrCredentials() {
        val memory=AppEntryMemory();train(memory.context("app.shop","101")!!)
        val encoded=Json.encodeToString(memory.export())
        assertFalse(encoded.contains("credential-and-query-not-for-storage"))
        assertFalse(encoded.contains("搜索"));assertFalse(encoded.contains("app.shop"));assertFalse(encoded.contains("search_primary"))
        val file=Files.createTempFile("sol-entry-memory",".json").toFile()
        try {
            file.writeText(encoded)
            val next=AppEntryMemory();next.restore(Json.decodeFromString(file.readText()))
            assertEquals(primary,next.context("app.shop","101")!!.choose(frame(),"search-entry",listOf(primary),now))
        }finally{file.delete()}
    }
    @Test fun staleAndFutureReceiptsNeverRaiseConfidence() {
        val memory=AppEntryMemory();val c=memory.context("app.shop","101")!!;train(c)
        assertNull(c.choose(frame(),"search-entry",listOf(primary),now-1))
        assertNull(c.choose(frame(),"search-entry",listOf(primary),now+8L*86400_000))
        assertNull(c.choose(frame(),"search-entry",listOf(primary),now+31L*86400_000))
    }
    @Test fun sameReceiptCannotTrainThreeTimesAndOcrOrInputsAreNotRemembered() {
        val memory=AppEntryMemory();val c=memory.context("app.shop","101")!!
        val ticket=c.ticket(frame(),"search-entry",primary)
        repeat(4){c.verified(ticket,now)}
        assertEquals(1,memory.export().entries.single().successes)
        assertNull(c.choose(frame(),"search-entry",listOf(primary),now))
        val ocr=primary.copy(fromOcr=true)
        assertNull(c.ticket(frame().copy(elements=listOf(ocr)),"search-entry",ocr))
        assertNull(c.ticket(frame().copy(focusedInput=FocusedInputSnapshot(isPassword=true)),"search-entry",primary))
        assertNull(c.ticket(frame().copy(imeVisible=true),"search-entry",primary))
        assertNull(memory.context("app.shop",""))
    }
}
