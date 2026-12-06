package dev.locus.core.ondevice

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Zoor AI: a small text log of what the on-device engine did and why Android ended the app, kept in the
 * app's own files and shown in Settings → Models, with a share button. Only engine steps, backend names,
 * model ids, memory figures and Android's exit records go in it: never a chat message, a prompt, a file
 * name from the user or a key.
 */
object DiagLog {
    private const val FILE = "ondevice-diag.log"
    private const val SEEN_FILE = "ondevice-diag-lastexit"
    private const val MAX_BYTES = 60_000
    private const val KEEP_BYTES = 40_000
    private const val EXITS_SHOWN = 6
    private const val TRACE_BYTES = 262_144
    private const val TRACE_LINES = 40
    private const val MIN_RUN = 6
    private const val MB = 1_048_576L
    private const val KB = 1024L
    private const val MAX_RUN = 160

    @Volatile private var dir: File? = null
    private val exitsLogged = AtomicBoolean(false)
    private val clock = SimpleDateFormat("MM-dd HH:mm:ss", Locale.US)

    fun init(context: Context) {
        dir = context.filesDir
    }

    fun log(line: String) {
        val folder = dir ?: return
        synchronized(this) {
            runCatching {
                val file = File(folder, FILE)
                if (file.length() > MAX_BYTES) file.writeText(file.readText().takeLast(KEEP_BYTES))
                file.appendText("${clock.format(Date())} $line\n")
            }
        }
    }

    fun read(): String = dir?.let { runCatching { File(it, FILE).readText() }.getOrNull() }?.ifBlank { null } ?: "(nothing logged yet)"

    fun clear() {
        dir?.let { runCatching { File(it, FILE).delete() } }
    }

    /** Free and total memory now, for the load lines. */
    fun memory(context: Context): String = runCatching {
        val info = ActivityManager.MemoryInfo()
        context.getSystemService(ActivityManager::class.java).getMemoryInfo(info)
        "ram total=${info.totalMem / MB}MB free=${info.availMem / MB}MB lowMemory=${info.lowMemory}"
    }.getOrDefault("ram unknown")

    /** Once per process: Android's own record of how this app's last processes ended, new ones only. */
    fun logExits(context: Context) {
        if (!exitsLogged.compareAndSet(false, true)) return
        runCatching {
            val folder = context.filesDir
            val seen = runCatching { File(folder, SEEN_FILE).readText().trim().toLong() }.getOrDefault(0L)
            val am = context.getSystemService(ActivityManager::class.java)
            val fresh = am.getHistoricalProcessExitReasons(context.packageName, 0, EXITS_SHOWN).filter { it.timestamp > seen }
            fresh.reversed().forEach { describeExit(it) }
            fresh.maxOfOrNull { it.timestamp }?.let { File(folder, SEEN_FILE).writeText(it.toString()) }
        }
    }

    private fun describeExit(info: ApplicationExitInfo) {
        log(
            "EXIT ${clock.format(Date(info.timestamp))} ${reasonName(info.reason)} status=${info.status} " +
                "importance=${info.importance} pss=${info.pss / KB}MB rss=${info.rss / KB}MB desc=${info.description.orEmpty()}",
        )
        if (info.reason == ApplicationExitInfo.REASON_CRASH_NATIVE) {
            runCatching { info.traceInputStream?.use { it.readNBytes(TRACE_BYTES) } }.getOrNull()?.let { traceLines(it).forEach { l -> log("  native: $l") } }
        }
    }

    /** The readable strings in a native crash record (library names, signal, fault, function names). */
    private fun traceLines(bytes: ByteArray): List<String> {
        val text = String(bytes, Charsets.ISO_8859_1)
        val keep = Regex("""[\x20-\x7e]{$MIN_RUN,$MAX_RUN}""").findAll(text).map { it.value }
            .filter { it.contains(".so") || it.contains("SIG") || it.contains("fault") || it.contains("Abort") || it.contains("lite", true) }
        return keep.distinct().take(TRACE_LINES).toList()
    }

    private fun reasonName(reason: Int): String = when (reason) {
        ApplicationExitInfo.REASON_CRASH_NATIVE -> "NATIVE CRASH"
        ApplicationExitInfo.REASON_CRASH -> "java crash"
        ApplicationExitInfo.REASON_LOW_MEMORY -> "LOW MEMORY kill"
        ApplicationExitInfo.REASON_SIGNALED -> "killed by signal"
        ApplicationExitInfo.REASON_ANR -> "ANR"
        ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "excessive resource use"
        ApplicationExitInfo.REASON_USER_REQUESTED -> "user requested"
        ApplicationExitInfo.REASON_USER_STOPPED -> "user stopped"
        ApplicationExitInfo.REASON_DEPENDENCY_DIED -> "dependency died"
        else -> "reason $reason"
    }
}
