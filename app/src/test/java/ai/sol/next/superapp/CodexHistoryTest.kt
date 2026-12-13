package ai.sol.next.superapp

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CodexHistoryTest {
    @get:Rule val temp=TemporaryFolder()
    private fun vault(uid:String?="alice",thread:String="phone")=CodexHistory(temp.root,uid,thread)
    @Test fun usageIdFollowsQueuedRequestAndCannotOverwriteAnotherTurn() {
        val queue=List(2){CodexQueuedInput("same text",true)}
        val first=CodexHistory.Book("local").append("same text","reply 1",true,queue.first().id)
        val next=first.append("same text","reply 2",true,queue.last().id)
        assertEquals(queue.map { it.id },next.path().map { it.id })
        assertThrows(IllegalArgumentException::class.java) {
            next.append("third","reply 3",false,queue.first().id)
        }
    }
    @Test fun restoresMoreThanSixteenTurnsAndKeepsBothBranches() {
        val store=vault()
        var book=store.load()
        repeat(21){book=store.commit(book,book.append("user-$it","private reply $it",it%2==0)){true}}
        assertEquals(book,vault().load())
        val original=book.head
        book=store.commit(book,book.branch(book.entries[3].id)){true}
        book=store.commit(book,book.append("alternate","second answer",true)){true}
        assertEquals(listOf("user-0","user-1","user-2","user-3","alternate"),vault().load().path().map {it.goal})
        book=store.commit(book,book.branch(original)){true}
        assertEquals(21,book.path().size)
        assertEquals("private reply 20",book.path().last().answer)
        book=store.commit(book,book.branch("")){true}
        assertTrue(book.path().isEmpty())
        assertEquals(22,vault().load().entries.size)
        assertFalse(temp.root.walk().filter {it.isFile}.any {it.readBytes().decodeToString().contains("private reply")})
    }
    @Test fun accountThreadAndStaleWritesCannotCross() {
        val store=vault()
        val before=store.load()
        val saved=store.commit(before,before.append("alpha","one",true)){true}
        for(other in listOf(vault("bob"),vault(null),vault("alice","tablet"))) {
            assertTrue(other.load().entries.isEmpty())
            assertThrows(IllegalStateException::class.java){other.commit(before,saved){true}}
        }
        assertThrows(IllegalStateException::class.java){store.commit(before,before.append("stale","two",false)){true}}
        var n=0
        assertThrows(IllegalStateException::class.java){store.commit(saved,saved.branch("")){++n==1}}
        assertEquals(saved,vault().load())
    }
    @Test fun corruptArchiveCannotBeReplaced() {
        val store=vault();val empty=store.load()
        val saved=store.commit(empty,empty.append("one","two",false)){true}
        val file=temp.root.walk().single {it.isFile}
        val damaged=file.readBytes().also {it[it.lastIndex]=(it.last().toInt() xor 1).toByte()}
        file.writeBytes(damaged)
        assertThrows(Exception::class.java){store.load()}
        assertThrows(Exception::class.java){store.commit(saved,saved.branch("")){true}}
        assertArrayEquals(damaged,file.readBytes())
    }
    @Test fun inputQueueIsFifoAndWithdrawsExactlyOneEvenWithRepeatedText() {
        val a=CodexQueuedInput("same",true)
        val b=CodexQueuedInput("same",false)
        val two=CodexInputQueue.add(listOf(a),b)!!
        assertNull(CodexInputQueue.next(two,true,false))
        assertNull(CodexInputQueue.next(two,false,true))
        assertEquals(a,CodexInputQueue.next(two,false,false))
        assertEquals(listOf(b),CodexInputQueue.withdraw(two,a.id))
        assertNull(CodexInputQueue.add(List(CodexInputQueue.LIMIT){a},b))
        assertNull(CodexInputQueue.add(two,CodexQueuedInput(" ",true)))
    }
}
