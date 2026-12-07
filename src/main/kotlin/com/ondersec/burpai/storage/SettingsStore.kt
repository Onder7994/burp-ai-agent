package com.ondersec.burpai.storage

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import com.ondersec.burpai.security.PathSafety
import com.ondersec.burpai.security.Redactor
import java.nio.file.Files
import java.nio.file.Path

@Serializable
data class Settings(
    // CLI / runtime
    /** Agent for new chats: "claude-code" or "codex" (ProviderKind.id). Existing chats keep theirs. */
    val provider: String = "claude-code",
    val cliPath: String = "",
    val codexCliPath: String = "",
    /** "default" = the model from ~/.codex/config.toml. */
    val codexModel: String = "default",
    val nodePath: String = "",
    val adapterDir: String = "",
    val extraPath: String = "",
    val model: String = "sonnet",
    /** Empty = ~/.ondersec-burpai/workspaces. Applies to new chats. */
    val workspaceRoot: String = "",
    // Limits (bytes / counts / seconds)
    val inlinePartLimit: Int = 64 * 1024,
    val inlineTotalLimit: Int = 256 * 1024,
    val maxAttachments: Int = 10,
    val maxFileBytes: Long = 50L * 1024 * 1024,
    val maxWorkspaceBytes: Long = 500L * 1024 * 1024,
    val maxDecompressedBytes: Long = 50L * 1024 * 1024,
    val permissionTimeoutSec: Int = 300,
    val generationTimeoutSec: Int = 1800,
    // UI
    val enterSends: Boolean = true,
    // Data handling
    val historyEnabled: Boolean = true,
    val maskHeaders: List<String> = Redactor.DEFAULT_HEADERS,
    val maskParams: List<String> = Redactor.DEFAULT_PARAMS,
    val requireBurpScope: Boolean = true,
    val keepOriginals: Boolean = false,
    val dataWarningAccepted: Boolean = false,
    // Trusted configuration (nothing loaded unless the user opts in)
    /** Claude Code setting sources ("user", "project", "local"). */
    val settingSources: List<String> = emptyList(),
    /** Codex: load hooks, plugins and apps from ~/.codex (config.toml). */
    val codexUserConfig: Boolean = false,
    val strictMcpConfig: Boolean = true,
    val mcpConfigPath: String = "",
    val pluginDirs: List<String> = emptyList(),
    val enableSkills: Boolean = false,
    val sandbox: Boolean = false,
    val disallowedTools: List<String> = emptyList(),
)

/** ~/.ondersec-burpai/settings.json, written atomically with 0600. */
class SettingsStore(val home: Path) {
    private val json = Json { ignoreUnknownKeys = true; prettyPrint = true; encodeDefaults = true }
    private val file: Path = home.resolve("settings.json")

    @Volatile
    var current: Settings = load()
        private set

    private fun load(): Settings = try {
        if (Files.exists(file)) json.decodeFromString(Settings.serializer(), Files.readString(file)) else Settings()
    } catch (_: Exception) {
        Settings()
    }

    @Synchronized
    fun update(transform: (Settings) -> Settings): Settings {
        val next = transform(current)
        PathSafety.createPrivateDirs(home)
        PathSafety.atomicWrite(file, json.encodeToString(Settings.serializer(), next).toByteArray())
        current = next
        return next
    }

    companion object {
        fun defaultHome(): Path = Path.of(System.getProperty("user.home"), ".ondersec-burpai")
    }
}
