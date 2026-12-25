// SPDX-License-Identifier: Apache-2.0
package io.github.nautrahq

import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteIfExists
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile
import kotlin.io.path.isSymbolicLink
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.readBytes
import kotlin.io.path.relativeTo
import kotlin.io.path.writeBytes

/** Keeps a storage's files on the device. Symbolic links are neither shown nor followed. */
internal class Store(val storage: Storage) {
    private val root: Path = storage.directory.toPath()

    /** Where a path of the box goes, or null if it is not kept or would leave the directory. */
    private fun place(path: String): Path? {
        val parts = path.split('/')
        if (parts.any { it.isEmpty() || it == "." || it == ".." || it.startsWith(PASSING) }) return null
        if (storage.excluding.any { path == it || path.startsWith("$it/") }) return null
        return parts.fold(root) { at, part -> at.resolve(part).also { if (it.isSymbolicLink()) return null } }
    }

    /** Without [data] it is a directory. A file is there whole or as it was before. */
    fun write(path: String, data: ByteArray?) {
        val to = place(path) ?: return
        if (data == null) { to.createDirectories(); return }
        to.parent.createDirectories()
        val passing = Files.createTempFile(to.parent, PASSING, null)
        try {
            passing.writeBytes(data)
            Files.move(passing, to, ATOMIC_MOVE)
        } catch (e: IOException) {
            passing.deleteIfExists()
            throw e
        }
    }

    fun remove(path: String) { place(path)?.let(::remove) }

    private fun remove(at: Path) {
        if (at.isDirectory(NOFOLLOW_LINKS)) at.listDirectoryEntries().forEach(::remove)
        at.deleteIfExists()
    }

    fun load(): Map<String, ByteArray?> = buildMap { if (root.isDirectory()) load(root) }

    private fun MutableMap<String, ByteArray?>.load(directory: Path) {
        for (at in directory.listDirectoryEntries()) {
            if (at.name.startsWith(PASSING)) { at.deleteIfExists(); continue } // left by an app that was ended as it wrote
            val path = at.relativeTo(root).toString()
            if (place(path) == null) continue
            if (at.isDirectory(NOFOLLOW_LINKS)) { put(path, null); load(at) } else if (at.isRegularFile(NOFOLLOW_LINKS)) put(path, at.readBytes())
        }
    }

    private companion object { const val PASSING = ".nautra-passing-" }
}
