package dev.locus.core.data.diagnostics

import android.content.Context
import android.os.StatFs
import androidx.annotation.StringRes
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.locus.core.agent.tools.ShellSnapshots
import dev.locus.core.agent.tools.Workspace
import dev.locus.core.data.R
import dev.locus.core.database.DatabaseBackup
import dev.locus.core.linux.LinuxEnvironment
import dev.locus.core.model.FileTrees
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.CoroutineContext

/** A part of Al-Musaed's storage the Storage screen lists, in the order shown, with its name and what it holds. */
enum class StorageArea(@param:StringRes val titleRes: Int, @param:StringRes val noteRes: Int) {
    Database(R.string.data_storage_database_title, R.string.data_storage_database_note),
    Workspace(R.string.data_storage_workspace_title, R.string.data_storage_workspace_note),
    Trash(R.string.data_storage_trash_title, R.string.data_storage_trash_note),
    Snapshots(R.string.data_storage_snapshots_title, R.string.data_storage_snapshots_note),
    Linux(R.string.data_storage_linux_title, R.string.data_storage_linux_note),
    Models(R.string.data_storage_models_title, R.string.data_storage_models_note),
    Browser(R.string.data_storage_browser_title, R.string.data_storage_browser_note),
    Caches(R.string.data_storage_caches_title, R.string.data_storage_caches_note),
    Logs(R.string.data_storage_logs_title, R.string.data_storage_logs_note),
    AgentHome(R.string.data_storage_agent_home_title, R.string.data_storage_agent_home_note),
}

/** One area's size; [bytes] is null when it couldn't be measured. */
data class StorageItem(val area: StorageArea, val bytes: Long?)

/** What [StorageUsage.measure] found. [freeBytes]/[totalBytes] are the phone storage Al-Musaed's files live on, 0 when unknown. */
data class StorageReport(val items: List<StorageItem>, val freeBytes: Long, val totalBytes: Long, val takenAt: Long) {
    val locusBytes: Long get() = items.sumOf { it.bytes ?: 0 }
    fun bytes(area: StorageArea): Long? = items.firstOrNull { it.area == area }?.bytes
}

/**
 * Settings → About & privacy → Diagnostics → Storage: how much space each part of Al-Musaed uses, and the
 * safe clean-ups (docs/design/diagnostics.md, "Storage"). Sizes are measured off the main thread with
 * [FileTrees.size], which never follows a link: the workspace and the Linux rootfs are written by
 * programs Al-Musaed doesn't control (docs/design/linux-isolation.md).
 */
@Singleton
class StorageUsage internal constructor(
    private val areas: () -> Map<StorageArea, List<File>>,
    private val cacheDir: File,
    private val workspace: Workspace,
    private val phone: () -> Pair<Long, Long>?,
    private val clock: () -> Long = System::currentTimeMillis,
    /** Command snapshots (docs/design/shell-snapshots.md), cleared from here. */
    private val snapshots: ShellSnapshots? = null,
) {
    @Inject constructor(@ApplicationContext context: Context, workspace: Workspace, linux: LinuxEnvironment, snapshots: ShellSnapshots) : this(
        areas = { StorageMeter.areas(context, workspace, linux, snapshots) },
        cacheDir = context.cacheDir,
        workspace = workspace,
        phone = { runCatching { StatFs(context.filesDir.path).let { it.availableBytes to it.totalBytes } }.getOrNull() },
        snapshots = snapshots,
    )

    /** Every area's size. Cancelling the caller stops the walk between files. */
    suspend fun measure(): StorageReport = withContext(Dispatchers.IO) {
        val context = currentCoroutineContext()
        val items = areas().map { (area, roots) -> StorageItem(area, StorageMeter.size(roots, context)) }
        val (free, total) = phone() ?: (0L to 0L)
        StorageReport(items, free, total, clock())
    }

    /** Clears the caches the user confirmed; returns the bytes freed. See [StorageMeter.clearCaches]. */
    suspend fun clearCaches(): Long = withContext(Dispatchers.IO) { StorageMeter.clearCaches(cacheDir, clock()) }

    /** Empties the workspace trash the user confirmed; returns how many entries went. */
    suspend fun emptyTrash(): Int = withContext(Dispatchers.IO) { workspace.emptyTrash() }

    /**
     * Deletes every command snapshot the user confirmed; returns the bytes freed. The commands' changes stay on
     * their cards, but can't be undone any more (their earlier versions were in the snapshots).
     */
    suspend fun clearSnapshots(): Long = withContext(Dispatchers.IO) { snapshots?.clear() ?: 0L }
}

/** Where each area lives and how it's measured and cleaned; kept apart from Android's APIs so it's tested on temp folders. */
internal object StorageMeter {
    /** Chromium's own folders in the cache: counted as browser data and left to the WebView. */
    private val BROWSER_CACHES = setOf("WebView", "org.chromium.android_webview")

    /** A cache entry touched this recently may be in use (a backup's scratch copy, a photo being taken): kept. */
    const val IN_USE_MS = 10 * 60_000L

    fun areas(context: Context, workspace: Workspace, linux: LinuxEnvironment, snapshots: ShellSnapshots): Map<StorageArea, List<File>> {
        val db = context.getDatabasePath(DatabaseBackup.NAME)
        val cache = context.cacheDir
        return linkedMapOf(
            StorageArea.Database to listOf(db, File(db.path + "-wal"), File(db.path + "-shm")),
            StorageArea.Workspace to listOf(workspace.base),
            StorageArea.Trash to listOf(workspace.trashFolder),
            StorageArea.Snapshots to listOf(snapshots.folder),
            StorageArea.Linux to listOf(linux.storageDir),
            StorageArea.Models to modelRoots(context.filesDir),
            StorageArea.Browser to listOf(File(context.dataDir, "app_webview")) + BROWSER_CACHES.map { File(cache, it) },
            StorageArea.Caches to cacheEntries(cache),
            StorageArea.Logs to listOf(File(context.noBackupFilesDir, "diagnostics")),
            StorageArea.AgentHome to listOf(
                File(context.filesDir, "agent-home"),
                File(context.noBackupFilesDir, "memory-index"),
                File(context.filesDir, "datastore"),
            ),
        )
    }

    /**
     * Where on-device models live, for both engines: LiteRT-LM's `.litertlm` files (OnDeviceModels),
     * GGUF files with their index (GgufModels) and unfinished GGUF downloads (GgufDownloads).
     */
    fun modelRoots(filesDir: File): List<File> = listOf(File(filesDir, "models"), File(filesDir, "gguf"), File(filesDir, "gguf-downloads"))

    /** What "Caches" counts: everything in the cache folder but the browser's own. */
    fun cacheEntries(cache: File): List<File> = cache.listFiles().orEmpty().filter { it.name !in BROWSER_CACHES }

    /** The size of [roots] together, never following a link; null when a walk failed. */
    fun size(roots: List<File>, context: CoroutineContext? = null): Long? = runCatching {
        roots.sumOf { root -> FileTrees.size(root) { context?.ensureActive() } }
    }.getOrElse { if (it is kotlinx.coroutines.CancellationException) throw it else null }

    /**
     * Deletes what's in [cache] except the browser's folders and anything touched in the last
     * [IN_USE_MS] (it may be in use). Never follows a link. Returns the bytes freed.
     */
    fun clearCaches(cache: File, now: Long): Long = cacheEntries(cache)
        .filter { now - it.lastModified() > IN_USE_MS }
        .sumOf { entry ->
            val before = FileTrees.size(entry)
            FileTrees.delete(entry)
            // A file that couldn't be deleted is still there: only what went counts.
            (before - FileTrees.size(entry)).coerceAtLeast(0)
        }
}
