@file:Suppress("MagicNumber")

package dev.locus.core.ondevice

import android.content.Context
import java.io.File

/**
 * How much space the on-device model files (downloaded and imported) may take, set by the user
 * from 1 to [MAX_GB] GB. A download that would pass it is refused before it starts.
 */
object StorageBudget {
    const val MIN_GB = 1
    const val MAX_GB = 40
    const val DEFAULT_GB = 10
    private const val PREFS = "musaed_storage"
    private const val KEY = "model_budget_gb"

    fun gb(context: Context): Int =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt(KEY, DEFAULT_GB).coerceIn(MIN_GB, MAX_GB)

    fun setGb(context: Context, value: Int) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putInt(KEY, value.coerceIn(MIN_GB, MAX_GB)).apply()
    }

    fun budgetBytes(context: Context): Long = gb(context) * 1_000_000_000L

    /** Bytes the model files take now, finished and partial. */
    fun usedBytes(context: Context): Long =
        size(File(context.filesDir, "gguf")) + size(File(context.filesDir, "gguf-downloads"))

    /** Bytes still free under the budget. */
    fun headroomBytes(context: Context): Long = (budgetBytes(context) - usedBytes(context)).coerceAtLeast(0)

    private fun size(root: File): Long =
        if (!root.exists()) 0L else root.walkTopDown().filter { it.isFile }.sumOf { it.length() }
}
