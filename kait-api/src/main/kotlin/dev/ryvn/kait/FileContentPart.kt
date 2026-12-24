package dev.ryvn.kait

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * Experimental: a file a run made or was given, named by reference. It holds no content: [id] is the SHA-256 of the
 * bytes in lower-case hex, and the bytes are in a [FileStore] under ([run], [id]). On the wire it is the part
 * `{"type":"file","payload":{"id","bytes","mediaType","name","run"}}`; `name` and `run` are left out when null, and a
 * payload without `run`, as an earlier writer left it, reads as null. [contentPartFromJson] reads such a part as this
 * class, and as [UnknownContentPart] when its payload has a field this class does not or is not one it can read, so
 * that nothing is dropped.
 */
@ExperimentalKaitApi
public class FileContentPart(
    /** SHA-256 of the file's bytes, 64 lower-case hex digits; other bytes are another file. */
    public val id: String,
    /** How many bytes the file has. */
    public val bytes: Long,
    /** Media type such as `image/png`, as whoever saved the file gave it; it is not checked against the bytes. */
    public val mediaType: String,
    /** A file name to show, or null. */
    public val name: String? = null,
    /** Id of the run the file is stored under, or null when the writer did not say. */
    public val run: String? = null,
) : ContentPart {
    init {
        require(isFileId(id)) { "A file id is the SHA-256 of the file's bytes as 64 lower-case hex digits, but was '$id'. Pass the hash of the bytes." }
        require(bytes >= 0) { "bytes must be 0 or more, but was $bytes. Pass the number of bytes of the file." }
        require(mediaType.isNotBlank()) { "mediaType must not be blank. Pass a type such as image/png, or application/octet-stream when it is not known." }
    }

    /** Wire name of this part kind: `file`. */
    override val type: String get() = TYPE

    /** JSON payload of this part, without the type envelope. */
    override fun payload(): JsonObject = buildJsonObject {
        put("id", id)
        put("bytes", bytes)
        put("mediaType", mediaType)
        if (name != null) put("name", name)
        if (run != null) put("run", run)
    }

    /** Returns a copy with [id] replaced. */
    public fun withId(id: String): FileContentPart = FileContentPart(id, bytes, mediaType, name, run)

    /** Returns a copy with [bytes] replaced. */
    public fun withBytes(bytes: Long): FileContentPart = FileContentPart(id, bytes, mediaType, name, run)

    /** Returns a copy with [mediaType] replaced. */
    public fun withMediaType(mediaType: String): FileContentPart = FileContentPart(id, bytes, mediaType, name, run)

    /** Returns a copy with [name] replaced. */
    public fun withName(name: String?): FileContentPart = FileContentPart(id, bytes, mediaType, name, run)

    /** Returns a copy with [run] replaced. */
    public fun withRun(run: String?): FileContentPart = FileContentPart(id, bytes, mediaType, name, run)

    override fun equals(other: Any?): Boolean =
        other is FileContentPart && id == other.id && bytes == other.bytes && mediaType == other.mediaType && name == other.name && run == other.run

    override fun hashCode(): Int = listOf(id, bytes, mediaType, name, run).hashCode()

    override fun toString(): String = "FileContentPart(id=$id, bytes=$bytes, mediaType=$mediaType, name=$name, run=$run)"

    public companion object {
        /** Wire name of a file part. */
        public const val TYPE: String = "file"

        /** Reads the payload of a `file` part; a payload without its `id`, `bytes` or `mediaType` throws SerializationException. */
        public fun fromPayload(payload: JsonObject): FileContentPart {
            fun text(field: String): String? = (payload[field] as? JsonPrimitive)?.takeIf { it.isString }?.content
            val id = text("id")?.takeIf(::isFileId)
            val bytes = (payload["bytes"] as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull?.takeIf { it >= 0 }
            val mediaType = text("mediaType")?.takeIf { it.isNotBlank() }
            if (id == null || bytes == null || mediaType == null) {
                throw SerializationException(
                    "A file part needs \"id\" (64 lower-case hex digits), \"bytes\" (0 or more) and \"mediaType\": pass " +
                        "{\"id\":\"...\",\"bytes\":3,\"mediaType\":\"image/png\"} instead of $payload.",
                )
            }
            return FileContentPart(id, bytes, mediaType, text("name"), text("run"))
        }
    }
}

private fun isFileId(id: String): Boolean = id.length == 64 && id.all { it in '0'..'9' || it in 'a'..'f' }
