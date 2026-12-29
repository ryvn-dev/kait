@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.openai

import dev.ryvn.kait.ContentPart
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.FileContentPart
import dev.ryvn.kait.KaitConfigurationException
import dev.ryvn.kait.Message
import dev.ryvn.kait.messageFile
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.util.Base64

/** What a provider takes a file as. */
private enum class SentAs { Image, Pdf, Sound }

/** The media types that are sent, under every name in use for them, with the one the request says. */
private val sentTypes: Map<String, Pair<SentAs, String>> = mapOf(
    "image/png" to (SentAs.Image to "image/png"),
    "image/jpeg" to (SentAs.Image to "image/jpeg"),
    "image/jpg" to (SentAs.Image to "image/jpeg"),
    "image/gif" to (SentAs.Image to "image/gif"),
    "image/webp" to (SentAs.Image to "image/webp"),
    "application/pdf" to (SentAs.Pdf to "application/pdf"),
    "audio/wav" to (SentAs.Sound to WAV),
    "audio/x-wav" to (SentAs.Sound to WAV),
    "audio/wave" to (SentAs.Sound to WAV),
    "audio/mpeg" to (SentAs.Sound to "audio/mpeg"),
    "audio/mp3" to (SentAs.Sound to "audio/mpeg"),
)

private const val WAV = "audio/wav"

private fun sent(part: FileContentPart): Pair<SentAs, String>? = sentTypes[part.mediaType.substringBefore(';').trim().lowercase()]

/**
 * Writes the files of user messages into the content of a request to [api]. With [openAiLimits], a file over a size that
 * OpenAI states for its own API is refused before it is sent; another server's limits are not known here.
 */
internal class UserMessageFiles(private val api: OpenAiApi, private val openAiLimits: Boolean) {
    /**
     * The files that the user messages of [messages] name, in base64, and null for one that is no longer stored. A part
     * that cannot be sent throws KAIT-E212 before any file is read.
     */
    suspend fun read(messages: List<Message>): Map<FileContentPart, String?> {
        for (message in messages) refuseUnsendable(message)
        val parts = messages.filterIsInstance<Message.User>().flatMap { it.parts }.filterIsInstance<FileContentPart>()
        val contents = HashMap<FileContentPart, String?>()
        for (part in parts) if (part !in contents) contents[part] = messageFile(part)?.let { Base64.getEncoder().encodeToString(it) }
        if (openAiLimits) refuseTooLarge(parts.filter { contents[it] != null }, contents)
        return contents
    }

    /** The content of [message]: its text alone, or with files its text and then each file of [contents] in order. */
    fun content(message: Message.User, contents: Map<FileContentPart, String?>): JsonElement {
        if (message.parts.isEmpty()) return JsonPrimitive(message.text)
        return buildJsonArray {
            if (message.text.isNotEmpty()) add(text(message.text))
            for (part in message.parts) {
                part as FileContentPart
                add(contents.getValue(part)?.let { file(part, it) } ?: text(goneLine(part)))
            }
        }
    }

    private fun text(text: String): JsonObject = buildJsonObject {
        put("type", if (api == OpenAiApi.Responses) "input_text" else "text")
        put("text", text)
    }

    private fun file(part: FileContentPart, base64: String): JsonObject {
        val (kind, type) = checkNotNull(sent(part))
        val url = dataUrl(type, base64)
        return buildJsonObject {
            if (api == OpenAiApi.Responses) {
                when (kind) {
                    SentAs.Image -> {
                        put("type", "input_image")
                        put("image_url", url)
                    }
                    SentAs.Pdf -> {
                        put("type", "input_file")
                        put("filename", part.name ?: UNNAMED_PDF)
                        put("file_data", url)
                    }
                    SentAs.Sound -> {
                        put("type", "input_audio")
                        put("audio_url", url)
                    }
                }
            } else {
                when (kind) {
                    SentAs.Image -> {
                        put("type", "image_url")
                        putJsonObject("image_url") { put("url", url) }
                    }
                    SentAs.Pdf -> {
                        put("type", "file")
                        putJsonObject("file") {
                            put("filename", part.name ?: UNNAMED_PDF)
                            put("file_data", url)
                        }
                    }
                    SentAs.Sound -> {
                        put("type", "input_audio")
                        putJsonObject("input_audio") {
                            put("data", base64)
                            put("format", if (type == WAV) "wav" else "mp3")
                        }
                    }
                }
            }
        }
    }

    private fun refuseUnsendable(message: Message) {
        val parts: List<ContentPart> = when (message) {
            is Message.User -> message.parts.filterNot { it is FileContentPart && sent(it) != null }
            is Message.Assistant -> message.parts
            else -> emptyList()
        }
        val refused = parts.firstOrNull() ?: return
        if (refused is FileContentPart && message is Message.User) {
            throw unsendable(
                "A file of type '${refused.mediaType}' cannot be sent to this model through kait-openai, and nothing was sent. It sends " +
                    "images (png, jpeg, gif, webp), PDF and audio (wav, mp3). Remove the file or convert it first.",
            )
        }
        throw unsendable(
            "Content part '${refused.type}' cannot be sent by this provider yet and " +
                "would be dropped: remove the part, convert it to text, or use a provider " +
                "that supports '${refused.type}' content.",
        )
    }

    private fun refuseTooLarge(parts: List<FileContentPart>, contents: Map<FileContentPart, String?>) {
        for (part in parts) {
            val (kind, type) = checkNotNull(sent(part))
            val most = if (api == OpenAiApi.Responses) MOST_CHARS[kind] else null
            val chars = dataUrl(type, "").length + contents.getValue(part)!!.length
            if (most != null && chars > most) {
                throw unsendable(
                    "The file ${part.name?.let { "'$it'" } ?: "of type '${part.mediaType}'"} has ${part.bytes} bytes, which are $chars characters in a " +
                        "request, and OpenAI's Responses API takes at most $most for one, so nothing was sent. Send a smaller file.",
                )
            }
        }
        val pdfs = parts.filter { sent(it)?.first == SentAs.Pdf }.sumOf { it.bytes }
        if (pdfs > MOST_FILE_BYTES) {
            throw unsendable(
                "The PDF files of this request have $pdfs bytes together, those of earlier messages in the conversation included, and OpenAI " +
                    "takes at most $MOST_FILE_BYTES, so nothing was sent. Send smaller files, or go on in a new conversation.",
            )
        }
    }

    private fun unsendable(sentence: String): KaitConfigurationException = KaitConfigurationException("KAIT-E212", sentence)

    private fun dataUrl(type: String, base64: String): String = "data:$type;base64,$base64"

    private companion object {
        const val UNNAMED_PDF = "file.pdf"

        /** The `maxLength` of `image_url` and `audio_url` in the reference of the Responses API, read on 2026-12-29. */
        val MOST_CHARS: Map<SentAs, Int> = mapOf(SentAs.Image to 20_971_520, SentAs.Sound to 52_428_800)

        /** 50 MB for all file inputs of one request, as OpenAI's guide on file inputs says, read on 2026-12-29. */
        const val MOST_FILE_BYTES = 52_428_800L
    }
}

/** What the model reads in place of [file], whose bytes are no longer stored: the line a tool's file has, and that it is gone. */
internal fun goneLine(file: FileContentPart): String =
    "[file${file.name?.let { " $it" }.orEmpty()}, ${file.mediaType}, ${file.bytes} bytes: no longer stored]"
