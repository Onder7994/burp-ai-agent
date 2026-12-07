package com.ondersec.burpai.provider

import com.ondersec.burpai.security.PathSafety
import java.io.File
import java.nio.file.Files
import java.nio.file.Path

/**
 * The adapter sources ship inside the JAR. The Claude adapter's npm dependency (the official Agent SDK, not
 * redistributable by us) is installed only when the user explicitly confirms the shown command.
 */
class AdapterInstaller(private val supervisor: ProcessSupervisor = ProcessSupervisor()) {
    private val files = listOf("adapter.mjs", "codex-adapter.mjs", "package.json", "package-lock.json")

    /** Copies changed adapter files from the JAR. Never touches node_modules. */
    fun extract(dir: Path): Boolean {
        PathSafety.createPrivateDirs(dir)
        var changed = false
        for (name in files) {
            val bytes = javaClass.getResourceAsStream("/adapter/$name")?.use { it.readAllBytes() } ?: continue
            val target = dir.resolve(name)
            if (!Files.exists(target) || !Files.readAllBytes(target).contentEquals(bytes)) {
                PathSafety.atomicWrite(target, bytes, privateFile = false)
                changed = true
            }
        }
        return changed
    }

    fun npmFor(node: String): String {
        val win = System.getProperty("os.name").lowercase().contains("win")
        val sibling = File(File(node).parentFile, if (win) "npm.cmd" else "npm")
        return if (sibling.canExecute()) sibling.absolutePath else if (win) "npm.cmd" else "npm"
    }

    fun installCommand(node: String): List<String> = listOf(npmFor(node), "ci", "--omit=optional", "--ignore-scripts", "--no-audit", "--no-fund")

    /** Runs the install command shown to the user. Blocking; call off the EDT. */
    fun install(dir: Path, node: String, pathEnv: String, timeoutSec: Long = 600): ProcessSupervisor.ShortResult =
        supervisor.runShort(installCommand(node), mapOf("PATH" to pathEnv), timeoutSec, 256 * 1024, cwd = dir)
}
