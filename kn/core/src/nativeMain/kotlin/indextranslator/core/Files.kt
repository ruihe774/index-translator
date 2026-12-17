package indextranslator.core

import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem

fun Path.exists(): Boolean = SystemFileSystem.exists(this)

/** The entries of a directory; empty when it cannot be read. */
fun Path.list(): List<Path> = runCatching { SystemFileSystem.list(this).toList() }.getOrDefault(emptyList())
