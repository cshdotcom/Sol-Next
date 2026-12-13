package ai.sol.next.canvas.orbit

import ai.sol.next.core.chat.SolConversationStore.PersistedMediaAttachment
import org.junit.Assert.*
import org.junit.Test

class ConversationPhotoTest {
    @Test fun uploadedPhotosStayInOrderByTheQuestion() {
        val own=listOf(PersistedMediaAttachment(title="用户上传图片"),
            PersistedMediaAttachment(fileId="attach_2"),
            PersistedMediaAttachment(filePath="/images/attach_3.jpg"))
        val generated=PersistedMediaAttachment(filePath="/images/result_4.jpg",modelUsed="image")
        val video=PersistedMediaAttachment(kind="video",fileId="attach_5")
        val (questions,results)=(own+generated+video).partition {it.isConversationInputPhoto()}
        assertEquals(own,questions)
        assertEquals(listOf(generated,video),results)
    }
}
