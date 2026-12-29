package dev.ryvn.kait.tools.files

import dev.ryvn.kait.ExperimentalKaitApi

/** Experimental: what a write tool of [fileTools] is about to do, for the check that allows or denies it. */
@ExperimentalKaitApi
public class FileChange internal constructor(
    /** The file's path from the top of the folder, such as `reports/q3.md`; it has no `..`, no `.` and no empty name. */
    public val path: String,
    /** What the write does to the file. */
    public val kind: Kind,
    /** The size of [newText] in UTF-8. */
    public val bytes: Int,
    /** The text that [newText] takes the place of; null unless [kind] is [Kind.Edit]. */
    public val oldText: String?,
    /** The whole text of the file, or, in an edit, what comes in the place of [oldText]. */
    public val newText: String,
) {
    /** The ways to change a file. A later version may have more, so give a `when` an `else` that denies. */
    public enum class Kind {
        /** Writes a file where there is none; the call is refused when there is one with another text. */
        Create,

        /** Writes the whole text of a file, whether there is one or not. */
        Replace,

        /** Replaces one part of a file that is there. */
        Edit,
    }

    override fun equals(other: Any?): Boolean =
        other is FileChange && path == other.path && kind == other.kind && oldText == other.oldText && newText == other.newText

    override fun hashCode(): Int = listOf(path, kind, oldText, newText).hashCode()

    /** Without the texts, which may be long or private. */
    override fun toString(): String = "FileChange(path=$path, kind=$kind, bytes=$bytes)"
}
