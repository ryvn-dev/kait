package dev.ryvn.kait.tools.files

import java.net.URI
import java.nio.channels.SeekableByteChannel
import java.nio.file.AccessMode
import java.nio.file.CopyOption
import java.nio.file.DirectoryStream
import java.nio.file.FileStore
import java.nio.file.FileSystem
import java.nio.file.FileSystems
import java.nio.file.LinkOption
import java.nio.file.OpenOption
import java.nio.file.Path
import java.nio.file.PathMatcher
import java.nio.file.WatchService
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileAttribute
import java.nio.file.attribute.FileAttributeView
import java.nio.file.attribute.UserPrincipalLookupService
import java.nio.file.spi.FileSystemProvider

/**
 * The real disk with [before] called ahead of each operation on it, so that a test can count the operations, hold one up,
 * change the folder between two of them, or refuse one. [moving] carries out each move. [on] gives a path of this file
 * system.
 */
internal class Disk(
    private val moving: (move: () -> Unit) -> Unit = { it() },
    private val before: (operation: String, path: Path) -> Unit = { _, _ -> },
) : FileSystemProvider() {
    private val real = FileSystems.getDefault()
    private val disk = real.provider()

    fun on(path: Path): Path = At(path)

    private fun under(path: Path): Path = (path as At).path

    private fun told(operation: String, path: Path): Path = under(path).also { before(operation, it) }

    private val system = object : FileSystem() {
        override fun provider(): FileSystemProvider = this@Disk
        override fun close() = Unit
        override fun isOpen(): Boolean = true
        override fun isReadOnly(): Boolean = false
        override fun getSeparator(): String = real.separator
        override fun getRootDirectories(): Iterable<Path> = real.rootDirectories.map(::At)
        override fun getFileStores(): Iterable<FileStore> = real.fileStores
        override fun supportedFileAttributeViews(): Set<String> = real.supportedFileAttributeViews()
        override fun getPath(first: String, vararg more: String): Path = At(real.getPath(first, *more))
        override fun getPathMatcher(syntaxAndPattern: String): PathMatcher =
            real.getPathMatcher(syntaxAndPattern).let { matcher -> PathMatcher { matcher.matches(under(it)) } }
        override fun getUserPrincipalLookupService(): UserPrincipalLookupService = real.userPrincipalLookupService
        override fun newWatchService(): WatchService = real.newWatchService()
    }

    private inner class At(val path: Path) : Path by path {
        override fun getFileSystem(): FileSystem = system
        override fun getRoot(): Path? = path.root?.let(::At)
        override fun getFileName(): Path? = path.fileName?.let(::At)
        override fun getParent(): Path? = path.parent?.let(::At)
        override fun getName(index: Int): Path = At(path.getName(index))
        override fun subpath(beginIndex: Int, endIndex: Int): Path = At(path.subpath(beginIndex, endIndex))
        override fun startsWith(other: Path): Boolean = path.startsWith(under(other))
        override fun endsWith(other: Path): Boolean = path.endsWith(under(other))
        override fun normalize(): Path = At(path.normalize())
        override fun resolve(other: Path): Path = At(path.resolve(under(other)))
        override fun relativize(other: Path): Path = At(path.relativize(under(other)))
        override fun toAbsolutePath(): Path = At(path.toAbsolutePath())
        override fun toRealPath(vararg options: LinkOption): Path = At(told("find", this).toRealPath(*options))
        override fun iterator(): MutableIterator<Path> = (0 until nameCount).map(::getName).toMutableList().iterator()
        override fun compareTo(other: Path): Int = path.compareTo(under(other))
        override fun equals(other: Any?): Boolean = other is At && path == other.path
        override fun hashCode(): Int = path.hashCode()
        override fun toString(): String = path.toString()
    }

    override fun getScheme(): String = "disk"
    override fun newFileSystem(uri: URI, env: Map<String, *>): FileSystem = throw UnsupportedOperationException()
    override fun getFileSystem(uri: URI): FileSystem = system
    override fun getPath(uri: URI): Path = throw UnsupportedOperationException()

    override fun newByteChannel(path: Path, options: Set<OpenOption>, vararg attrs: FileAttribute<*>): SeekableByteChannel =
        disk.newByteChannel(told("open", path), options, *attrs)

    override fun newDirectoryStream(dir: Path, filter: DirectoryStream.Filter<in Path>): DirectoryStream<Path> {
        val stream = disk.newDirectoryStream(told("list", dir)) { filter.accept(At(it)) }
        return object : DirectoryStream<Path> {
            override fun iterator(): MutableIterator<Path> = stream.map { At(it) as Path }.toMutableList().iterator()
            override fun close() = stream.close()
        }
    }

    override fun createDirectory(dir: Path, vararg attrs: FileAttribute<*>) = disk.createDirectory(told("make folder", dir), *attrs)
    override fun delete(path: Path) = disk.delete(told("delete", path))
    override fun copy(source: Path, target: Path, vararg options: CopyOption) = disk.copy(told("copy", source), under(target), *options)
    override fun move(source: Path, target: Path, vararg options: CopyOption) =
        told("move", source).let { from -> moving { disk.move(from, under(target), *options) } }
    override fun isSameFile(path: Path, path2: Path): Boolean = disk.isSameFile(under(path), under(path2))
    override fun isHidden(path: Path): Boolean = disk.isHidden(under(path))
    override fun getFileStore(path: Path): FileStore = disk.getFileStore(under(path))
    override fun checkAccess(path: Path, vararg modes: AccessMode) = disk.checkAccess(told("look", path), *modes)

    override fun <V : FileAttributeView?> getFileAttributeView(path: Path, type: Class<V>, vararg options: LinkOption): V =
        disk.getFileAttributeView(told("look", path), type, *options)

    override fun <A : BasicFileAttributes?> readAttributes(path: Path, type: Class<A>, vararg options: LinkOption): A =
        disk.readAttributes(told("look", path), type, *options)

    override fun readAttributes(path: Path, attributes: String, vararg options: LinkOption): Map<String, Any?> =
        disk.readAttributes(told("look", path), attributes, *options)

    override fun setAttribute(path: Path, attribute: String, value: Any?, vararg options: LinkOption) =
        disk.setAttribute(told("change", path), attribute, value, *options)
}
