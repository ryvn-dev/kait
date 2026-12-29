package dev.ryvn.kait

import java.io.ByteArrayInputStream
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.Callable

/**
 * Experimental: what a user sends in one message when it is more than text: [text], and [files] such as a picture, a PDF
 * or a sound recording. Pass it to `invoke`, `stream`, `start`, `streamTurn` or `invokeStructuredOutput` in place of the
 * message.
 *
 * Before the run starts Kait reads every file, checks it against the agent's file limits and saves its bytes in the
 * agent's file store under the run; one that is refused, or cannot be read, throws KAIT-E150 and nothing ran. The
 * message then holds one [FileContentPart] for each file, in order, which names it and has none of its bytes, and so do
 * the run's state and the stored conversation. The model's provider module reads the bytes when it writes a request.
 * The agent's `timeout` begins with the run and does not cover the reading.
 */
@ExperimentalKaitApi
public class UserInput @JvmOverloads constructor(
    /** What the user wrote; it may be empty when the files say it all. */
    public val text: String,
    /** The files that go with the text, in the order the model gets them; none by default. */
    public val files: List<InputFile> = emptyList(),
) {
    /** Returns a copy with [text] replaced. */
    public fun withText(text: String): UserInput = UserInput(text, files)

    /** Returns a copy with [files] replaced. */
    public fun withFiles(files: List<InputFile>): UserInput = UserInput(text, files)

    override fun equals(other: Any?): Boolean = other is UserInput && text == other.text && files == other.files

    override fun hashCode(): Int = listOf(text, files).hashCode()

    override fun toString(): String = "UserInput(text=$text, files=$files)"
}

/**
 * Experimental: one file of a [UserInput], made with [of] from a path, from bytes or from a function that opens a stream.
 * Making one reads nothing: the bytes are read when the call it is passed to starts. Two are equal only when they are the
 * same object.
 */
@ExperimentalKaitApi
public class InputFile private constructor(
    /** A file name to show, or null. The run keeps it with every character outside `A-Z a-z 0-9 . _ -` replaced. */
    public val name: String?,
    /** Media type such as `image/png`, or null to have it read from the first bytes. A given one is not checked. */
    public val mediaType: String?,
    private val source: Callable<InputStream>,
) {
    /** For an agent runtime: the bytes from their start, in a new stream on each call, which the caller closes. */
    public fun open(): InputStream = source.call()

    override fun toString(): String = "InputFile(name=$name, mediaType=$mediaType)"

    public companion object {
        /** The file at [path], under its own name. */
        @JvmStatic
        public fun of(path: Path): InputFile = of(path, name = null)

        /** The file at [path]. Its name is the path's file name unless [name] is given. */
        @JvmStatic
        public fun of(path: Path, name: String? = null, mediaType: String? = null): InputFile =
            InputFile(name ?: path.fileName?.toString(), mediaType) { Files.newInputStream(path) }

        /** A copy of [bytes] as they are now, without a name. */
        @JvmStatic
        public fun of(bytes: ByteArray): InputFile = of(bytes, name = null)

        /** A copy of [bytes] as they are now. */
        @JvmStatic
        public fun of(bytes: ByteArray, name: String? = null, mediaType: String? = null): InputFile {
            val copy = bytes.copyOf()
            return InputFile(name, mediaType) { ByteArrayInputStream(copy) }
        }

        /**
         * What [open] gives, for bytes that are neither in memory nor in a file. It is called more than once, first to hash
         * the bytes and then to save them, so it opens a new stream over the same bytes each time; Kait closes them. For a
         * stream that can be read only once, pass its bytes or a file they were written to.
         */
        @JvmStatic
        public fun of(name: String?, mediaType: String?, open: Callable<InputStream>): InputFile = InputFile(name, mediaType, open)
    }
}

/** KAIT-E219: this agent's runtime takes no files with a message, so [call] ran nothing. */
@OptIn(ExperimentalKaitApi::class)
internal fun inputFilesNotSupported(call: String): KaitConfigurationException = KaitConfigurationException(
    "KAIT-E219",
    "This agent's runtime takes no files with a message, so $call was refused and nothing ran. Build the agent " +
        "with the built-in runtime (createAgent { } from kait-core), or override the members of its AgentCalls that take a UserInput.",
)
