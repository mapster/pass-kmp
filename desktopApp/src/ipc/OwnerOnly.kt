package no.rosbach.pass.ipc

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileAttribute
import java.nio.file.attribute.PosixFilePermissions

/** Attributes for a new file or directory with these POSIX [permissions]; none on a filesystem without them. */
internal fun Path.ownerOnly(permissions: String): Array<FileAttribute<*>> =
    if (!hasPosix()) emptyArray()
    else arrayOf(PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString(permissions)))

internal fun Path.hasPosix(): Boolean = "posix" in fileSystem.supportedFileAttributeViews()

/** Makes this directory, and what is missing above it, as 0700. One that exists keeps its mode. */
internal fun Path.createOwnDirectory() {
    // Some JDK versions refuse an existing directory that is a symlink.
    if (!Files.isDirectory(this)) Files.createDirectories(this, *ownerOnly("rwx------"))
}
