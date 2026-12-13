package ai.sol.next.superapp

import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class FolderCatalogTest {
    @get:Rule val temp=TemporaryFolder()
    private val grants=mutableSetOf<String>()
    private val denied=mutableSetOf<String>()
    private val access=object:FolderCatalog.Access {
        override fun readable(tree:String)=tree in grants
        override fun takeRead(tree:String) { if(tree !in denied)grants+=tree }
        override fun releaseRead(tree:String) { grants-=tree }
    }
    private fun catalog(uid:String?="alice")=FolderCatalog(temp.root,uid,access)
    private val uri="content://documents/tree/invoices"

    @Test fun reopenDeduplicateIsolateAndReleaseOnlyLastReference() {
        val alice=catalog()
        val original=alice.add(uri,"Invoices",null){true}
        assertEquals(original,alice.add(uri,"Invoices",null){true})
        assertEquals(listOf(original),catalog().list().map {it.link})
        assertTrue(catalog("bob").list().isEmpty())
        assertTrue(catalog(null).list().isEmpty())
        assertFalse(temp.root.listFiles()!!.single().readBytes().decodeToString().contains("Invoices"))
        val b=catalog("bob").add(uri,"Work",null){true}
        assertThrows(IllegalStateException::class.java){alice.remove(b){true}}
        alice.remove(original){true}
        assertTrue(uri in grants)
        catalog("bob").remove(b){true}
        assertFalse(uri in grants)
    }
    @Test fun revokedLinkCanBeRepairedOrRemovedWithoutTouchingCopies() {
        val catalog=catalog()
        val a=catalog.add(uri,"Work",null){true}
        grants.clear()
        assertFalse(catalog.list().single().readable)
        assertThrows(IllegalStateException::class.java){catalog.checkAccess(a)}
        val repaired=catalog.add(uri,"Work",a){true}
        catalog.checkAccess(repaired)
        val copy=temp.newFile("copy.txt").apply {writeText("original contents")}
        grants.clear()
        catalog.remove(repaired){true}
        assertTrue(catalog.list().isEmpty())
        assertEquals("original contents",copy.readText())
    }
    @Test fun failedSelectionKeepsOldRootAndAccountChangesReleaseNewGrant() {
        val old=catalog().add(uri,"Work",null){true}
        val next=uri+"-new"
        denied+=next
        assertThrows(IllegalStateException::class.java){catalog().add(next,"Next",old){true}}
        assertEquals(old,catalog().list().single().link)
        denied.clear()
        var checks=0
        assertThrows(IllegalStateException::class.java){catalog().add(next,"Next",old){++checks==1}}
        assertEquals(setOf(uri),grants)
        catalog().add(next,"Next",old){true}
        assertEquals(setOf(next),grants)
    }
    @Test fun removingAnExistingGrantDoesNotBreakAnotherFeature() {
        grants+=uri
        val link=catalog().add(uri,"Old",null){true}
        catalog().remove(link){true}
        assertTrue(uri in grants)
    }
    @Test fun corruptedIndexIsNeverReplaced() {
        catalog().add(uri,"Work",null){true}
        val file=temp.root.listFiles()!!.single()
        val bytes=file.readBytes().also {it[it.lastIndex]=(it.last().toInt() xor 1).toByte()}
        file.writeBytes(bytes)
        assertThrows(Exception::class.java){catalog().add(uri+"-other","other",null){true}}
        assertArrayEquals(bytes,file.readBytes())
    }
    @Test fun traversesCyclesAndNestedFoldersWithoutDuplicatesOrCrossingFailedBranches()=runBlocking {
        fun dir(id:String)=FolderSearch.Node(id,id,directory=true)
        val root=listOf(dir("Invoices"),dir("unavailable"),FolderSearch.Node("1","Trip.PDF",modified=22))
        val nested=listOf(dir("root"),FolderSearch.Node("2","Trip.PDF",modified=99),
            FolderSearch.Node("3","费用明细.XLSX"),FolderSearch.Node("1","Trip.PDF"))
        val result=FolderSearch.scan("root",{id,_->when(id) {
            "root"->FolderSearch.Page(root)
            "Invoices"->FolderSearch.Page(nested)
            else->throw IOException()
        }})
        assertEquals(3,result.files.size)
        assertEquals(1,result.inaccessible)
        assertEquals(listOf("2","1"),FolderSearch.filter(result.files,"trip",FolderSearch.Kind.PDF,true).map {it.node.id})
        assertEquals("2",FolderSearch.filter(result.files,"invoices ＴＲＩＰ",FolderSearch.Kind.ALL,false).single().node.id)
        assertEquals("3",FolderSearch.filter(result.files,"费用",FolderSearch.Kind.SHEET,false).single().node.id)
    }
    @Test fun boundsTraversalAndPropagatesCancellation() {
        val result=runBlocking {FolderSearch.scan("0",{id,_->FolderSearch.Page(listOf(
            FolderSearch.Node((id.toInt()+1).toString(),"d",directory=true)))})}
        assertTrue(result.truncated)
        assertEquals(FolderSearch.MAX_DEPTH+1,result.directories)
        assertThrows(CancellationException::class.java){runBlocking {
            FolderSearch.scan("0",{_,_->throw CancellationException("stopped")})
        }}
    }
    @Test fun importRejectsUnknownSizeOverflowTruncationAndChangedMetadata() {
        val bytes=byteArrayOf(1,2,3,4)
        assertArrayEquals(bytes,FolderSearch.copyBounded(bytes.inputStream(),4,null){true})
        assertThrows(IOException::class.java){FolderSearch.copyBounded(bytes.inputStream(),3,null){true}}
        assertThrows(IllegalStateException::class.java){FolderSearch.copyBounded(bytes.inputStream(),5,5){true}}
        assertThrows(CancellationException::class.java){FolderSearch.copyBounded(bytes.inputStream(),5,null){false}}
        val node=FolderSearch.Node("a","x.pdf",bytes=4,modified=44)
        assertFalse(FolderSearch.matches(node,node.copy(modified=45)))
        assertFalse(FolderSearch.matches(node,node.copy(id="b")))
        assertFalse(FolderSearch.matches(node,node.copy(directory=true)))
    }
}
