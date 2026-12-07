package com.ondersec.burpai.domain

/** A model the provider offers: an alias that tracks the latest version, or a pinned version id. */
data class ModelOption(val value: String, val displayName: String, val resolvedModel: String? = null) {
    val isAlias: Boolean get() = !value.contains('-')
}

/** Groups the provider's model list into families (opus, sonnet, …) with selectable versions. */
object ModelCatalog {
    data class Family(val name: String, val versions: List<ModelOption>)

    /** Used until the provider reports its real list (or when it cannot). */
    val FALLBACK = listOf("sonnet", "opus", "haiku", "fable").map { ModelOption(it, it.replaceFirstChar(Char::uppercase)) }

    /** Fallback per provider id; Codex models have no aliases, so only its configured default is known offline. */
    fun fallback(provider: String): List<ModelOption> = if (provider == "codex") listOf(ModelOption("default", "Default (Codex config)")) else FALLBACK

    fun familyOf(m: ModelOption): String =
        if (m.isAlias) m.value else m.displayName.substringBefore(' ').lowercase().ifBlank { familyOf(m.value) }

    /** For a stored value that is not in the list, e.g. "claude-opus-4-7" → "opus". */
    fun familyOf(value: String): String = if (!value.contains('-')) value else value.substringAfter('-').substringBefore('-')

    /** Families in provider order; inside a family the alias ("latest") comes first. */
    fun families(models: List<ModelOption>): List<Family> =
        models.groupBy(::familyOf).map { (name, list) -> Family(name, list.sortedBy { if (it.isAlias) 0 else 1 }) }

    /** The family for [value] and its versions, adding [value] itself if the provider did not list it. */
    fun locate(value: String, models: List<ModelOption>): Pair<String, List<ModelOption>> {
        val known = models.firstOrNull { it.value == value }
        val family = known?.let(::familyOf) ?: familyOf(value)
        val versions = families(models).firstOrNull { it.name == family }?.versions.orEmpty()
        return family to if (known == null) versions + ModelOption(value, value) else versions
    }

    fun label(m: ModelOption): String = when {
        m.value == "default" -> m.displayName
        m.isAlias && m.displayName != m.value && m.displayName.isNotBlank() -> "latest — ${m.displayName}"
        m.isAlias -> "latest"
        else -> "${m.displayName} (${m.value})"
    }
}
