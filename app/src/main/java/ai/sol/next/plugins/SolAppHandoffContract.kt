package ai.sol.next.plugins

/** Text-only inter-app exchange. Returned text is always an unconfirmed draft. */
object SolAppHandoffContract {
    const val ACTION = "ai.sol.next.action.HANDOFF_TEXT"
    const val VERSION = 1
    const val EXTRA_VERSION = "ai.sol.next.extra.PROTOCOL_VERSION"
    const val EXTRA_ID = "ai.sol.next.extra.REQUEST_ID"
    const val EXTRA_TEXT = "ai.sol.next.extra.TEXT"
    const val EXTRA_RESULT = "ai.sol.next.extra.RESULT_TEXT"
    const val EXTRA_STATUS = "ai.sol.next.extra.STATUS"
    const val MAX_TEXT_CHARS = 100_000
    enum class Mode { PROTOCOL, PROCESS_TEXT, SHARE }
    enum class Kind { REVIEW, CANCELLED, NO_RETURN, INVALID }
    data class Reply(val kind:Kind,val text:String="")
    fun validText(text:String?)=text!=null && text.isNotBlank() && text.length<=MAX_TEXT_CHARS
    fun reply(mode:Mode,requestId:String,resultOk:Boolean,text:String?,returnedId:String?=null,
              status:String?=null,version:Int?=null):Reply {
        if(mode==Mode.SHARE)return Reply(Kind.NO_RETURN)
        if(!resultOk)return Reply(Kind.CANCELLED)
        if(mode==Mode.PROTOCOL) {
            if(requestId.isBlank() || returnedId!=requestId || version!=VERSION)return Reply(Kind.INVALID)
            if(status=="cancelled")return Reply(Kind.CANCELLED)
            if(status!="ok")return Reply(Kind.INVALID)
        }
        return if(validText(text))Reply(Kind.REVIEW,text!!) else Reply(Kind.INVALID)
    }
}
