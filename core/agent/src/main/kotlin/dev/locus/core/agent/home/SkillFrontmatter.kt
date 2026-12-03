package dev.locus.core.agent.home

import dev.locus.core.agent.AgentErrorPhrase
/**
 * The `---` frontmatter of SKILL.md and AGENT.md files.
 *
 * Only the YAML that skill files use in practice is understood: top-level `key: value` lines (plain,
 * 'single' or "double" quoted), plain values continued on indented lines, and `|` / `>` block
 * scalars. Nested maps and lists (`metadata:`, `tools:` with `- item` lines) are skipped; their key
 * maps to an empty string. That is enough for the fields Locus reads and validates.
 */
object SkillFrontmatter {

    /** Frontmatter fields and the Markdown body, or null when [md] doesn't start with a frontmatter block. */
    fun parse(md: String): Pair<Map<String, String>, String>? {
        val text = md.removePrefix("﻿").replace("\r\n", "\n")
        val lines = text.split('\n')
        if (lines.firstOrNull()?.trimEnd() != "---") return null
        val end = (1 until lines.size).firstOrNull { lines[it].trimEnd() == "---" } ?: return null
        val body = lines.drop(end + 1).joinToString("\n")
        return fields(lines.subList(1, end)) to body
    }

    /**
     * One top-level key as written: what follows its colon, and the indented (or `- item`) lines under
     * it. [SkillManifest] reads its lists and maps from these.
     */
    data class Entry(val rest: String, val following: List<String>)

    /** Every top-level key with its raw lines, or null when [md] doesn't start with a frontmatter block. */
    fun entries(md: String): Map<String, Entry>? {
        val text = md.removePrefix("﻿").replace("\r\n", "\n")
        val lines = text.split('\n')
        if (lines.firstOrNull()?.trimEnd() != "---") return null
        val end = (1 until lines.size).firstOrNull { lines[it].trimEnd() == "---" } ?: return null
        return entries(lines.subList(1, end))
    }

    private fun entries(lines: List<String>): Map<String, Entry> {
        val out = LinkedHashMap<String, Entry>()
        var i = 0
        while (i < lines.size) {
            val line = lines[i]
            i++
            if (line.isBlank() || line.trimStart().startsWith("#") || line[0].isWhitespace() || line.startsWith("- ")) continue
            val colon = line.indexOf(':').takeIf { it > 0 } ?: continue
            val key = line.substring(0, colon).trim()
            val rest = line.substring(colon + 1).trim()
            // Indented lines that follow belong to this key: a block scalar, a continued value or a nested map.
            val start = i
            while (i < lines.size && (lines[i].isBlank() || lines[i][0].isWhitespace() || lines[i].startsWith("- "))) i++
            out[key] = Entry(rest, lines.subList(start, i))
        }
        return out
    }

    private fun fields(lines: List<String>): Map<String, String> = entries(lines).mapValues { (_, entry) ->
        val rest = entry.rest
        val following = entry.following
        when {
            rest.startsWith("|") || rest.startsWith(">") -> block(following, folded = rest.startsWith(">"))
            rest.isEmpty() -> ""
            rest.startsWith("\"") || rest.startsWith("'") -> unquote((listOf(rest) + following.map { it.trim() }).joinToString(" ").trim())
            else -> (listOf(rest) + following.map { it.trim() }.filter { it.isNotEmpty() }).joinToString(" ")
        }
    }

    private fun block(lines: List<String>, folded: Boolean): String {
        val content = lines.dropLastWhile { it.isBlank() }
        val indent = content.filter { it.isNotBlank() }.minOfOrNull { l -> l.indexOfFirst { !it.isWhitespace() } } ?: 0
        val dedented = content.map { if (it.isBlank()) "" else it.substring(indent) }
        if (!folded) return dedented.joinToString("\n")
        return dedented.joinToString("\n").split("\n\n").joinToString("\n") { p -> p.lines().joinToString(" ") { it.trim() } }
    }

    internal fun unquote(v: String): String = when {
        v.length >= 2 && v.startsWith("\"") && v.endsWith("\"") -> v.substring(1, v.length - 1).replace("\\\"", "\"").replace("\\\\", "\\")
        v.length >= 2 && v.startsWith("'") && v.endsWith("'") -> v.substring(1, v.length - 1).replace("''", "'")
        else -> v.trim('"', '\'')
    }

    /**
     * Checks a SKILL.md against the Agent Skills specification (agentskills.io/specification):
     * `name` 1–64 lowercase letters, digits and single hyphens; `description` 1–1024 characters;
     * `compatibility` at most 500 characters. Anthropic's rule against XML tags in name and description
     * is also enforced, because the description is placed in Locus's own system prompt.
     * Returns the frontmatter fields, or throws [SkillImportException] with a message for the user.
     */
    fun validate(md: String): Map<String, String> {
        val (front, _) = parse(md)
            ?: throw SkillImportException(AgentErrorPhrase.SKILL_NO_FRONTMATTER)
        val name = front["name"]?.trim().orEmpty()
        if (name.isEmpty()) throw SkillImportException(AgentErrorPhrase.SKILL_NO_NAME)
        if (!AgentHome.SKILL_NAME.matches(name)) {
            throw SkillImportException(AgentErrorPhrase.SKILL_BAD_NAME, name.take(80))
        }
        val description = front["description"]?.trim().orEmpty()
        if (description.isEmpty()) throw SkillImportException(AgentErrorPhrase.SKILL_NO_DESCRIPTION)
        if (description.length > 1024) throw SkillImportException(AgentErrorPhrase.SKILL_DESCRIPTION_TOO_LONG, description.length)
        if (XML_TAG.containsMatchIn(description)) throw SkillImportException(AgentErrorPhrase.SKILL_DESCRIPTION_XML)
        front["compatibility"]?.let { if (it.length > 500) throw SkillImportException(AgentErrorPhrase.SKILL_COMPATIBILITY_TOO_LONG, it.length) }
        return front
    }

    /** Sets the top-level `name:` line of a SKILL.md, keeping everything else as it was. */
    fun rename(md: String, newName: String): String {
        val text = md.removePrefix("﻿").replace("\r\n", "\n")
        val lines = text.split('\n').toMutableList()
        val end = (1 until lines.size).firstOrNull { lines[it].trimEnd() == "---" } ?: return text
        val at = (1 until end).firstOrNull { NAME_LINE.matches(lines[it]) }
        if (at != null) lines[at] = "name: $newName" else lines.add(1, "name: $newName")
        return lines.joinToString("\n")
    }

    private val NAME_LINE = Regex("^name\\s*:.*$")
    private val XML_TAG = Regex("</?[A-Za-z][A-Za-z0-9_:-]*(\\s[^<>]*)?/?>")
}
