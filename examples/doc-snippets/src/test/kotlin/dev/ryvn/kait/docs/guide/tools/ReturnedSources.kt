@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.docs.guide.tools

import dev.ryvn.kait.AgentResult
import dev.ryvn.kait.ChatModel
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.SimpleAgent
import dev.ryvn.kait.ToolContent
import dev.ryvn.kait.core.createAgent
import kotlinx.serialization.Serializable

// region tool-content
@Serializable
data class NoteSearch(val words: String, val skip: Int = 0)

@Serializable
data class NoteSource(val title: String, val page: Int)
// endregion

internal class FoundNotes(val text: String, val sources: List<NoteSource>, val hasMore: Boolean)

internal fun interface Notes {
    fun search(words: String, skip: Int): FoundNotes
}

internal fun noteAgent(model: ChatModel, notes: Notes): SimpleAgent = createAgent {
    this.model = model
    // region note-tool
    tools {
        readTool<NoteSearch, ToolContent>("search_notes", "Search the notes") { search ->
            val found = notes.search(search.words, search.skip)
            val content = ToolContent(found.text).withArtifact("sources", found.sources)
            if (found.hasMore) content.withNext("search_notes", search.copy(skip = search.skip + 20)) else content
        }
    }
    // endregion
}

internal fun returnedSources(result: AgentResult): List<NoteSource> {
    // region returned-sources
    val sources = result.toolCalls.flatMap { it.content?.artifact<List<NoteSource>>("sources").orEmpty() }
    // endregion
    return sources
}
