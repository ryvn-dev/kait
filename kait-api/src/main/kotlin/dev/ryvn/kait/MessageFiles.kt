package dev.ryvn.kait

import kotlinx.coroutines.currentCoroutineContext
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/**
 * Experimental, for authors of a provider module: the bytes of [part], a file of a message in the request that is being
 * written, or null when they are no longer stored. Call it in `ChatModel.complete`, or in the flow of `ChatModel.stream`,
 * before the request is sent. For null, say in the request that the file is gone; never leave a part out silently, and
 * refuse one of a type the provider does not take with KAIT-E212. What the file store throws is thrown on: the run then
 * fails, and a turn keeps its state. Outside a model call of an agent's run it throws KAIT-E265.
 */
@ExperimentalKaitApi
public suspend fun messageFile(part: FileContentPart): ByteArray? =
    (currentCoroutineContext()[MessageFiles] ?: throw outsideModelCall(part)).read(part)

/**
 * Experimental: what [messageFile] asks for the bytes. A runtime puts one in the coroutine context of each model call it
 * makes; an application does not make one, except to test a provider module.
 */
@ExperimentalKaitApi
@SubclassOptInRequired(ExperimentalKaitApi::class)
public abstract class MessageFiles : AbstractCoroutineContextElement(Key) {
    /** The bytes of [part], or null when they are no longer stored; a failure of the storage is thrown, never null. */
    public abstract suspend fun read(part: FileContentPart): ByteArray?

    /** Coroutine-context key for the element. */
    public companion object Key : CoroutineContext.Key<MessageFiles>
}

@OptIn(ExperimentalKaitApi::class)
private fun outsideModelCall(part: FileContentPart): KaitConfigurationException = KaitConfigurationException(
    "KAIT-E265",
    "The bytes of the file ${part.name?.let { "'$it'" } ?: part.id} in a message were asked for outside a model call of an agent's " +
        "run, so there is no file store to read them from and nothing was sent. Ask the model through the agent the file was " +
        "given to, or during a run with KaitRun.callModel, not by calling the ChatModel yourself.",
)
