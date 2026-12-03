package dev.locus.core.testing

import dev.locus.core.data.tasks.RunNowStatus
import dev.locus.core.data.tasks.TaskWork
import dev.locus.core.model.TaskConditions
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

/**
 * WorkManager for tasks, in memory: what is scheduled, and each task's Run now, which stays
 * [RunNowStatus.QUEUED] until a test moves it on with [setRunNow].
 */
class FakeTaskWork : TaskWork {
    /** A task's schedule: its period and conditions. */
    data class Scheduled(val intervalMinutes: Long, val conditions: TaskConditions)

    val scheduled = mutableMapOf<String, Scheduled>()
    val runNowCalls = mutableListOf<String>()
    private val runNow = MutableStateFlow<Map<String, RunNowStatus>>(emptyMap())

    /** Moves [taskId]'s Run now to [status] (null: as if WorkManager pruned it). */
    fun setRunNow(taskId: String, status: RunNowStatus?) {
        runNow.value = if (status == null) runNow.value - taskId else runNow.value + (taskId to status)
    }

    /** The first-run delay each schedule asked for. */
    val initialDelays = mutableMapOf<String, Long>()

    /** The time of day (minutes after local midnight) each task was asked to run at, when it was. */
    val timesOfDay = mutableMapOf<String, Int>()

    override fun schedule(taskId: String, intervalMinutes: Long, conditions: TaskConditions, initialDelayMillis: Long, timeOfDay: Int?) {
        scheduled[taskId] = Scheduled(intervalMinutes, conditions)
        initialDelays[taskId] = initialDelayMillis
        // A schedule set again without a time keeps the one it had, as the real one does; a period that isn't
        // whole days drops it.
        when {
            intervalMinutes % DAY_MINUTES != 0L -> timesOfDay.remove(taskId)
            timeOfDay != null -> timesOfDay[taskId] = timeOfDay
        }
        scheduleCalls += taskId
        onSchedule(timeOfDay)
    }

    /** Called with the time of day each [schedule] call asked for (null: none, keep the one it has). */
    var onSchedule: (Int?) -> Unit = {}

    /** Every [schedule] call, by task id, in order: one per reschedule. */
    val scheduleCalls = mutableListOf<String>()

    override fun cancel(taskId: String, timeOfDay: Int?) {
        scheduled.remove(taskId)
        timeOfDay?.let { timesOfDay[taskId] = it }
    }

    override fun cancelAll() {
        scheduled.clear()
        timesOfDay.clear()
        watched.clear()
    }

    override fun runNow(taskId: String, fromApp: String?): String {
        runNowCalls += taskId
        // KEEP: a run already waiting or running stays as it is.
        if (runNow.value[taskId]?.active != true) setRunNow(taskId, RunNowStatus.QUEUED)
        return taskId
    }

    override suspend fun awaitRunNow(name: String): Boolean =
        runNow.map { it[name] }.filterNotNull().first { !it.active } != RunNowStatus.FAILED

    override fun runNowStatus(taskId: String): Flow<RunNowStatus?> = runNow.map { it[taskId] }.distinctUntilChanged()

    /** Tasks whose trigger source is checked periodically, with whether the check needs a network. */
    val watched = mutableMapOf<String, Boolean>()

    /** Extra checks asked for: task id and delay. */
    val soonChecks = mutableListOf<Pair<String, Long>>()

    /** A run an event started. */
    data class Fired(val taskId: String, val eventId: String, val conditions: TaskConditions, val test: Boolean)

    val fired = mutableListOf<Fired>()

    override fun watch(taskId: String, needsNetwork: Boolean) {
        watched[taskId] = needsNetwork
    }

    override fun checkSoon(taskId: String, delayMillis: Long, needsNetwork: Boolean) {
        soonChecks += taskId to delayMillis
    }

    override fun unwatch(taskId: String) {
        watched.remove(taskId)
    }

    override fun fireEvent(taskId: String, eventId: String, conditions: TaskConditions, test: Boolean) {
        fired += Fired(taskId, eventId, conditions, test)
    }

    private val eventRuns = MutableStateFlow<Map<String, RunNowStatus>>(emptyMap())

    /** Moves [taskId]'s event runs to [status] (null: none). */
    fun setEventRun(taskId: String, status: RunNowStatus?) {
        eventRuns.value = if (status == null) eventRuns.value - taskId else eventRuns.value + (taskId to status)
    }

    override fun eventRuns(taskId: String): Flow<RunNowStatus?> = eventRuns.map { it[taskId] }.distinctUntilChanged()
}

private const val DAY_MINUTES = 1_440L
