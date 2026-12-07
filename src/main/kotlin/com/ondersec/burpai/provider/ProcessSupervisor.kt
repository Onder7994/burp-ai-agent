package com.ondersec.burpai.provider

import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/** Owns only the processes it spawned (and their descendants). */
class ProcessSupervisor {
    private val owned = ConcurrentHashMap.newKeySet<Process>()

    /** Separate argv elements, never a shell; user text and HTTP data never go into argv. */
    fun start(command: List<String>, cwd: Path?, env: Map<String, String>): Process {
        val pb = ProcessBuilder(command).redirectErrorStream(false)
        cwd?.let { pb.directory(it.toFile()) }
        pb.environment().putAll(env)
        val p = pb.start()
        owned += p
        p.onExit().thenRun { owned -= p }
        return p
    }

    /** Graceful termination, then forced, including children (the CLI and its tools). */
    fun terminate(p: Process, graceMillis: Long = 3000) {
        val tree = runCatching { p.descendants().toList() }.getOrDefault(emptyList())
        p.destroy()
        tree.forEach { it.destroy() }
        if (!p.waitFor(graceMillis, TimeUnit.MILLISECONDS)) p.destroyForcibly()
        tree.forEach { h -> if (h.isAlive) h.destroyForcibly() }
        p.waitFor(2, TimeUnit.SECONDS)
        owned -= p
    }

    fun terminateAll() = owned.toList().forEach { terminate(it, 1500) }

    fun liveCount(): Int = owned.count { it.isAlive }

    /** Runs a short helper command (version/auth checks) with a hard timeout; stdout only, bounded. */
    fun runShort(command: List<String>, env: Map<String, String>, timeoutSec: Long = 15, maxBytes: Int = 64 * 1024, cwd: Path? = null): ShortResult {
        val p = try { start(command, cwd, env) } catch (e: Exception) { return ShortResult(-1, "", e.message ?: "spawn failed") }
        p.outputStream.close()
        val out = StringBuilder()
        val err = StringBuilder()
        val t1 = Thread { readBounded(p.inputStream, out, maxBytes) }.apply { isDaemon = true; start() }
        val t2 = Thread { readBounded(p.errorStream, err, 8 * 1024) }.apply { isDaemon = true; start() }
        if (!p.waitFor(timeoutSec, TimeUnit.SECONDS)) {
            terminate(p, 500)
            return ShortResult(-1, out.toString(), "timeout")
        }
        t1.join(1000); t2.join(1000)
        return ShortResult(p.exitValue(), out.toString(), err.toString())
    }

    data class ShortResult(val exit: Int, val stdout: String, val stderr: String)

    companion object {
        fun readBounded(input: InputStream, sink: StringBuilder, maxBytes: Int) {
            val buf = ByteArray(8192)
            var total = 0
            input.use {
                while (true) {
                    val n = it.read(buf)
                    if (n < 0) break
                    if (total < maxBytes) {
                        val take = minOf(n, maxBytes - total)
                        synchronized(sink) { sink.append(String(buf, 0, take, Charsets.UTF_8)) }
                    }
                    total += n
                }
            }
        }

        /** Finds an executable: explicit setting, then PATH, then common GUI-launch locations. */
        fun locate(explicit: String, name: String, pathEnv: String, extraDirs: List<String> = emptyList()): String? =
            if (explicit.isNotBlank()) explicit.takeIf { File(it).canExecute() } else locateAll(name, pathEnv, extraDirs).firstOrNull()

        /** Every distinct executable [name] in search order (PATH, then common locations). */
        fun locateAll(name: String, pathEnv: String, extraDirs: List<String> = emptyList()): List<String> {
            val home = System.getProperty("user.home")
            val candidates = pathEnv.split(File.pathSeparator).filter { it.isNotBlank() } + extraDirs + listOf(
                "$home/.local/bin", "$home/.claude/local", "/usr/local/bin", "/usr/bin", "/opt/homebrew/bin", "$home/.volta/bin",
            ) + nvmBins(home)
            val names = if (System.getProperty("os.name").lowercase().contains("win")) listOf("$name.exe", "$name.cmd", name) else listOf(name)
            return candidates.flatMap { d -> names.map { File(d, it) } }.filter { it.isFile && it.canExecute() }
                .distinctBy { runCatching { it.canonicalPath }.getOrDefault(it.absolutePath) }.map { it.absolutePath }
        }

        private fun nvmBins(home: String): List<String> {
            val dir = Path.of(home, ".nvm", "versions", "node")
            if (!Files.isDirectory(dir)) return emptyList()
            return Files.list(dir).use { s -> s.map { it.resolve("bin").toString() }.toList().sortedDescending() }
        }
    }
}
