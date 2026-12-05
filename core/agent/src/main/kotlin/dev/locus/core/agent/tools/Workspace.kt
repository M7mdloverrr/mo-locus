package dev.locus.core.agent.tools

import dev.locus.core.agent.ChatScope
import dev.locus.core.agent.ToolException
import dev.locus.core.model.FileTrees
import dev.locus.core.model.NoFollowFiles
import dev.locus.core.model.ProjectPolicy
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File

@Serializable
data class TrashEntry(
    val id: String,
    /** Path relative to the whole workspace (not a project's folder). */
    val originalPath: String,
    val reason: Reason,
    val trashedAt: Long,
    val isDirectory: Boolean,
    /**
     * The connected folder ([dev.locus.core.model.ConnectedFolder.id]) [originalPath] is in, or null for
     * the workspace. Its [originalPath] is then the agent's `folders/<name>/…` path.
     */
    val folderId: String? = null,
) {
    enum class Reason { DELETED, OVERWRITTEN, MOVED_OVER, MOVED_AWAY }
}

/**
 * The agent's folder. Every path the model supplies is resolved inside [root]; anything that
 * escapes it (via `..` or symlinks) is rejected. Destructive changes are made recoverable: deleted
 * files and the previous contents of overwritten files go to [trashDir] and can be restored.
 *
 * In a project chat ([ChatScope]), [root] is the project's folder, so paths resolve, and are shown,
 * relative to it, and nothing outside it can be named (docs/design/projects.md). Trash entries and
 * change records always use paths relative to the whole workspace ([stored]), so the Workspace
 * screen and Undo, which run outside any chat, find them.
 */
class Workspace(
    base: File,
    private val trashDir: File,
    private val clock: () -> Long = System::currentTimeMillis,
    /** The folders the user connected through Android's picker; null where there are none (tests, the documents provider). */
    connectedFolders: ConnectedFolderSource? = null,
) {
    private val canonicalBase: File = base.apply { mkdirs() }.canonicalFile

    /**
     * The file layer for connected folders (`folders/<name>/…`; docs/design/connected-folders.md), or
     * null without any source. The file tools ask it first; [resolve] refuses its paths, so no other
     * tool (Linux above all) can be pointed at one by accident.
     */
    val connected: ConnectedFiles? = connectedFolders?.let { ConnectedFiles(it, this, clock) }

    /** The whole workspace, whatever chat is running. */
    val base: File get() = canonicalBase

    /** The folder paths resolve in: the project's in a project chat, otherwise the whole workspace. */
    val root: File get() = scopedRoot()

    private fun scopedRoot(): File {
        val folder = ChatScope.current()?.folder ?: return canonicalBase
        // A folder that fails the check can't come from Locus's own project editor; refuse rather than widen.
        val clean = ProjectPolicy.cleanFolder(folder) ?: throw ToolException("This project's folder '$folder' isn't a valid workspace folder.")
        val dir = File(canonicalBase, clean).apply { mkdirs() }.canonicalFile
        if (!dir.path.startsWith(canonicalBase.path + File.separator)) throw ToolException("This project's folder is outside the workspace.")
        return dir
    }

    fun resolve(path: String): File = resolveIn(scopedRoot(), path, if (ChatScope.current() != null) "the project's folder" else "the workspace")

    /** Resolves [path] against the whole workspace, ignoring any project (trash and undo records). */
    fun resolveStored(path: String): File = resolveIn(canonicalBase, path, "the workspace")

    private fun resolveIn(root: File, path: String, what: String): File {
        val cleaned = path.trim().removePrefix("/").ifEmpty { "." }
        val file = File(root, cleaned).canonicalFile
        if (file != root && !file.path.startsWith(root.path + File.separator)) {
            throw ToolException("Path '$path' is outside $what.")
        }
        // A connected folder isn't a file on disk: only the file tools reach it, through [connected].
        connected?.let { c ->
            val rel = file.relativeTo(root).path.replace(File.separatorChar, '/')
            if (c.claims(rel) || c.claims(cleaned)) throw ToolException(c.notReachable(path))
        }
        // Canonicalising resolves every link it can, so a link still on the path is a dangling one,
        // which a write would follow to create its target anywhere on the phone (Linux can plant
        // `notes.md -> /data/data/dev.locus/files/agent-home/...`; docs/design/linux-isolation.md).
        var at: File? = file
        while (at != null && at != root) {
            if (FileTrees.isLink(at)) throw ToolException("'$path' goes through a link to something that doesn't exist; Al-Musaed won't follow it.")
            at = at.parentFile
        }
        return file
    }

    /**
     * Why [path] isn't the plain path it looks like, or null when it is: walking it from the root
     * component by component, no part that exists is a symbolic link, and the real (canonical) file is
     * exactly the named one, outside `.git` and `.locus`. Remembered folder approvals match paths by
     * name, while every tool acts on the canonical file, so they only apply where the two agree.
     */
    fun indirection(path: String): String? {
        // A connected folder has no links, and its paths are only ever matched by name.
        if (connected?.claims(path) == true) return null
        val root = scopedRoot()
        val parts = path.trim().removePrefix("/").split('/').filter { it.isNotEmpty() && it != "." }
        if (parts.any { it == ".." }) return "'$path' climbs out with '..'."
        var current = root
        for (part in parts) {
            current = File(current, part)
            if (java.nio.file.Files.isSymbolicLink(current.toPath())) return "'${current.relativeTo(root).path}' is a symbolic link."
            if (!current.exists()) break
        }
        val named = parts.fold(root) { dir, part -> File(dir, part) }
        val real = named.canonicalFile
        if (real.path != named.path) return "'$path' resolves to somewhere else."
        val segments = real.relativeTo(canonicalBase).path.split(File.separatorChar)
        if (segments.any { it == ".git" || it == ".locus" }) return "'$path' is inside a protected folder."
        return null
    }

    /** [file]'s path as the agent sees it: relative to the project's folder in a project chat. */
    fun relative(file: File): String = file.canonicalFile.relativeTo(scopedRoot()).path.ifEmpty { "." }

    /** [file]'s path relative to the whole workspace, for records read outside the chat (trash, undo). */
    fun stored(file: File): String = file.canonicalFile.relativeTo(canonicalBase).path.ifEmpty { "." }

    /**
     * Writes [text] to [file] (from [resolve]) for the file tools, never through a link: every folder
     * from the workspace down is checked, missing ones are created, the file is opened with
     * `O_NOFOLLOW`, and on Android the opened descriptor must really be [file] before anything is
     * written ([NoFollowFiles]; docs/design/linux-isolation.md, "Closing the write race").
     */
    fun writeText(file: File, text: String) {
        try {
            NoFollowFiles.write(canonicalBase, file, text.toByteArray())
        } catch (e: NoFollowFiles.LinkException) {
            throw ToolException("${e.message} A program in Linux may have put it there.")
        }
    }

    /**
     * Streams content into [file] (from [resolve]) with the same checks as [writeText]: downloads,
     * imports, screenshots, synced and copied files. A partly written file is left when [block] throws.
     */
    inline fun <T> write(file: File, block: (java.io.OutputStream) -> T): T =
        try {
            NoFollowFiles.writeStream(base, file, block = block)
        } catch (e: NoFollowFiles.LinkException) {
            throw ToolException("${e.message} A program in Linux may have put it there.")
        }

    fun existing(path: String): File = resolve(path).also { if (!it.exists()) throw ToolException("'$path' does not exist.") }

    /** Moves [file] into the trash and returns its entry. */
    fun trash(file: File, reason: TrashEntry.Reason): TrashEntry {
        val id = "${clock()}-${(0..0xffff).random().toString(16)}"
        val entryDir = File(trashDir, id).apply { mkdirs() }
        val entry = TrashEntry(id, stored(file), reason, clock(), file.isDirectory)
        if (!file.renameTo(File(entryDir, PAYLOAD))) {
            FileTrees.copy(file, File(entryDir, PAYLOAD), overwrite = true)
            FileTrees.delete(file)
        }
        File(entryDir, META).writeText(json.encodeToString(TrashEntry.serializer(), entry))
        return entry
    }

    /** Keeps a copy of [file]'s current contents before it is overwritten. */
    fun backup(file: File, reason: TrashEntry.Reason): TrashEntry {
        val id = "${clock()}-${(0..0xffff).random().toString(16)}"
        val entryDir = File(trashDir, id).apply { mkdirs() }
        val entry = TrashEntry(id, stored(file), reason, clock(), file.isDirectory)
        FileTrees.copy(file, File(entryDir, PAYLOAD), overwrite = true)
        File(entryDir, META).writeText(json.encodeToString(TrashEntry.serializer(), entry))
        return entry
    }

    fun trashEntries(): List<TrashEntry> =
        trashDir.listFiles().orEmpty()
            .mapNotNull { dir -> runCatching { json.decodeFromString(TrashEntry.serializer(), File(dir, META).readText()) }.getOrNull() }
            .sortedByDescending { it.trashedAt }

    /**
     * Keeps a copy of something outside the workspace (a connected folder's file or folder, at the
     * agent's [originalPath]) in the trash: [fill] writes it to the file it's given.
     */
    fun keep(originalPath: String, folderId: String, reason: TrashEntry.Reason, isDirectory: Boolean, fill: (File) -> Unit): TrashEntry {
        val id = "${clock()}-${(0..0xffff).random().toString(16)}"
        val entryDir = File(trashDir, id).apply { mkdirs() }
        try {
            fill(File(entryDir, PAYLOAD))
        } catch (e: Exception) {
            FileTrees.delete(entryDir)
            throw e
        }
        val entry = TrashEntry(id, originalPath, reason, clock(), isDirectory, folderId)
        File(entryDir, META).writeText(json.encodeToString(TrashEntry.serializer(), entry))
        return entry
    }

    /**
     * What is at [path] now, a path as change records and trash entries store it: relative to the whole
     * workspace, or a connected folder's `folders/<name>/…`. For change tracking and undo.
     */
    fun storedItem(path: String): StoredItem {
        connected?.storedTarget(path)?.let { return connected.item(it) }
        return FileItem(this, resolveStored(path))
    }

    /** Puts a trashed item back. If something now occupies its path, that is trashed first. */
    fun restore(id: String): String {
        val entryDir = File(trashDir, id)
        val entry = json.decodeFromString(TrashEntry.serializer(), File(entryDir, META).readText())
        if (entry.folderId != null) {
            val c = connected ?: throw ToolException("${entry.originalPath} was in a connected folder, which isn't available here.")
            c.restore(entry, File(entryDir, PAYLOAD))
            FileTrees.delete(entryDir)
            return entry.originalPath
        }
        val target = resolveStored(entry.originalPath)
        if (target.exists()) trash(target, TrashEntry.Reason.MOVED_OVER)
        target.parentFile?.mkdirs()
        val payload = File(entryDir, PAYLOAD)
        if (!payload.renameTo(target)) FileTrees.copy(payload, target, overwrite = true)
        FileTrees.delete(entryDir)
        return entry.originalPath
    }

    /**
     * Puts [payload] (a command snapshot's blob; docs/design/shell-snapshots.md) back at [originalPath], a path
     * relative to the whole workspace, with permission bits [mode]. Whatever is there now goes to the trash
     * first, as [restore] does. The payload is copied, never moved: other snapshots share it. Written without
     * following a link ([NoFollowFiles]).
     */
    fun restoreCopy(originalPath: String, payload: File, mode: Int) {
        val target = resolveStored(originalPath)
        if (FileTrees.exists(target)) trash(target, TrashEntry.Reason.MOVED_OVER)
        write(target) { out -> java.nio.file.Files.newInputStream(payload.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS).use { it.copyTo(out) } }
        ShellSnapshots.setMode(target.toPath(), mode)
    }

    /**
     * The kept copy of trash entry [id] (a file, or a folder for a trashed folder), or null once it has
     * been restored or purged. Read it, never move it: [restore] does that.
     */
    fun trashPayload(id: String): File? {
        if (!SAFE_ID.matches(id)) return null
        return File(File(trashDir, id), PAYLOAD).takeIf { it.exists() }
    }

    fun purgeTrash(id: String) {
        // A trashed folder can hold links Linux made; deleting must never follow them.
        File(trashDir, id).let(FileTrees::delete)
    }

    /** Where trashed items are kept, for measuring it (Settings → … → Storage). Read it, never write into it. */
    val trashFolder: File get() = trashDir

    /**
     * Deletes every trash entry (the user confirmed Empty trash), never following a link inside one.
     * Undo for changes whose earlier version was here then says it's gone. Returns how many were removed.
     */
    fun emptyTrash(): Int =
        trashDir.listFiles().orEmpty().count { entry -> FileTrees.delete(entry) }

    private companion object {
        const val PAYLOAD = "payload"
        const val META = "entry.json"
        val SAFE_ID = Regex("[0-9a-f-]{1,40}")
        val json = Json { ignoreUnknownKeys = true }
    }
}
