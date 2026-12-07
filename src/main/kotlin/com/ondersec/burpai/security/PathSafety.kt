package com.ondersec.burpai.security

import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFilePermissions

/** Path handling for operations performed by the extension itself (not by the AI CLI's tools). */
object PathSafety {
    private val unsafeChars = Regex("[^A-Za-z0-9._-]")

    /** A file name with no separators, no leading dots, bounded length. */
    fun safeFileName(name: String, fallback: String = "file"): String {
        val base = name.substringAfterLast('/').substringAfterLast('\\')
        val cleaned = unsafeChars.replace(base, "_").trimStart('.', '_').take(100)
        return cleaned.ifEmpty { fallback }
    }

    /**
     * Resolves [relative] under [root]; rejects absolute paths, traversal and any symlink
     * on the way (symlink escape), so the result is guaranteed to stay inside [root].
     */
    fun resolveInside(root: Path, relative: String): Path {
        require(relative.isNotBlank()) { "Empty path" }
        val rel = Path.of(relative)
        require(!rel.isAbsolute) { "Absolute path not allowed: $relative" }
        val realRoot = root.toAbsolutePath().normalize()
        val target = realRoot.resolve(rel).normalize()
        require(target.startsWith(realRoot) && target != realRoot) { "Path escapes workspace: $relative" }
        var p = realRoot
        for (part in realRoot.relativize(target)) {
            p = p.resolve(part)
            require(!Files.isSymbolicLink(p)) { "Symlink in path not allowed: $relative" }
        }
        if (Files.exists(realRoot)) {
            val realRootResolved = realRoot.toRealPath()
            val existing = generateSequence(target) { it.parent }.firstOrNull { Files.exists(it, LinkOption.NOFOLLOW_LINKS) }
            if (existing != null) require(existing.toRealPath().startsWith(realRootResolved)) { "Path escapes workspace: $relative" }
        }
        return target
    }

    /** True if [path] (normalized, made absolute against [cwd]) is inside [dir]. */
    fun isUnder(path: String, dir: String, cwd: String? = null): Boolean {
        if (path.isBlank() || dir.isBlank()) return false
        val base = cwd?.let { Path.of(it) }
        val p = Path.of(path).let { if (!it.isAbsolute && base != null) base.resolve(it) else it }.toAbsolutePath().normalize()
        val d = Path.of(dir).toAbsolutePath().normalize()
        return p.startsWith(d)
    }

    /** Writes via a temp file in the same directory and an atomic move. */
    fun atomicWrite(target: Path, bytes: ByteArray, privateFile: Boolean = true) {
        Files.createDirectories(target.parent)
        val tmp = Files.createTempFile(target.parent, ".tmp-", ".part")
        try {
            Files.write(tmp, bytes, StandardOpenOption.TRUNCATE_EXISTING)
            if (privateFile) restrictFile(tmp)
            Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(tmp)
        }
    }

    fun restrictFile(p: Path) = runCatching { Files.setPosixFilePermissions(p, PosixFilePermissions.fromString("rw-------")) }

    fun restrictDir(p: Path) = runCatching { Files.setPosixFilePermissions(p, PosixFilePermissions.fromString("rwx------")) }

    fun createPrivateDirs(p: Path): Path {
        Files.createDirectories(p)
        restrictDir(p)
        return p
    }
}
