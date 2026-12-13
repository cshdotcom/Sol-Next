package ai.sol.next.vision

import kotlinx.coroutines.withContext
import kotlin.coroutines.CoroutineContext

/** The caller already owns the resource, so even cancellation before dispatch must release it. */
internal suspend fun <T> withRecognitionResource(context:CoroutineContext,release:()->Unit,block:suspend ()->T):T =
    try {withContext(context){block()}} finally {release()}
