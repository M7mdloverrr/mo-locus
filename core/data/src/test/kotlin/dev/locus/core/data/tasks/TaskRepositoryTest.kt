package dev.locus.core.data.tasks

import android.app.PendingIntent
import androidx.work.WorkInfo
import dev.locus.core.model.ModeNote
import dev.locus.core.model.TaskConditions
import dev.locus.core.model.TaskRunOutcome
import dev.locus.core.testing.FakeTaskWork
import dev.locus.core.testing.TestGraph
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Tasks as the app sees them (the last run's chat included), editing, and how Run now and its notification are followed. */
class TaskRepositoryTest {
    @Test
    fun `a task carries its last run's chat and outcome`() = runTest {
        val g = TestGraph(backgroundScope)
        g.tasks.create("Weather", "Will it rain?", 60)
        val id = g.tasks.tasks.first().single().id
        assertNull(g.tasks.tasks.first().single().lastConversationId)

        g.tasks.recordRun(id, "chat-7", "No rain.", TaskRunOutcome.FAILED)
        val task = g.tasks.tasks.first().single()
        assertEquals("chat-7", task.lastConversationId)
        assertEquals(TaskRunOutcome.FAILED, task.lastOutcome)
        assertEquals("No rain.", task.lastSummary)
    }

    @Test
    fun `opening a run's chat marks that task's result read, and only that task's`() = runTest {
        val g = TestGraph(backgroundScope)
        g.tasks.create("Weather", "Will it rain?", 60)
        g.tasks.create("Inbox", "Anything urgent?", 60)
        val (weather, inbox) = g.tasks.tasks.first().sortedBy { it.title }.let { it[1].id to it[0].id }
        g.tasks.recordRun(weather, "chat-weather", "No rain.")
        g.tasks.recordRun(inbox, "chat-inbox", "Two new mails.")
        assertTrue(g.tasks.tasks.first().all { it.resultUnread })

        g.tasks.markSeenForChat("chat-weather")
        val byId = g.tasks.tasks.first().associateBy { it.id }
        assertFalse(byId.getValue(weather).resultUnread)
        assertTrue(byId.getValue(inbox).resultUnread, "another task's result stays unread")

        // A chat that isn't any task's latest run changes nothing.
        g.tasks.markSeenForChat("chat-other")
        assertTrue(g.tasks.tasks.first().single { it.id == inbox }.resultUnread)
    }

    @Test
    fun `editing changes name, prompt, period and conditions, and reschedules`() = runTest {
        val g = TestGraph(backgroundScope)
        g.tasks.create("Weather", "Will it rain?", 60)
        val id = g.tasks.tasks.first().single().id
        val conditions = TaskConditions(requiresCharging = true, unmeteredOnly = true, batteryNotLow = false)

        assertTrue(g.tasks.update(id, " Forecast ", " Will it snow? ", 1_440, conditions))
        val task = g.tasks.tasks.first().single()
        assertEquals("Forecast", task.title)
        assertEquals("Will it snow?", task.prompt)
        assertEquals(1_440, task.intervalMinutes)
        assertEquals(conditions, task.conditions)
        assertEquals(FakeTaskWork.Scheduled(1_440, conditions), g.taskWork.scheduled[id])
    }

    @Test
    fun `a daily task with a time of day asks for that wall-clock time, and keeps it when edited`() = runTest {
        val g = TestGraph(backgroundScope)
        val id = g.tasks.create("Briefing", "What's on?", 1_440, firstRunDelayMillis = 3_600_000, firstRunMinuteOfDay = 7 * 60)
        assertEquals(7 * 60, g.taskWork.timesOfDay[id])

        // An edit schedules again without a time; the schedule keeps the one it has.
        assertTrue(g.tasks.update(id, "Briefing", "What's on?", 1_440, TaskConditions(requiresCharging = true)))
        assertEquals(7 * 60, g.taskWork.timesOfDay[id])
        // Paused and turned on again, it still runs at that time.
        g.tasks.setEnabled(id, false)
        g.tasks.setEnabled(id, true)
        assertEquals(7 * 60, g.taskWork.timesOfDay[id])
    }

    @Test
    fun `an edit gives a daily task on a plain period a time of day, and moves one to another time`() = runTest {
        val g = TestGraph(backgroundScope)
        // A daily task from before tasks ran at a time of day: 24 hours from its last run.
        val id = g.tasks.create("Morning digest", "Digest", 1_440)
        assertNull(g.taskWork.timesOfDay[id])
        assertNull(g.tasks.dailySlot(id))

        // Plain to 07:00: rescheduled once, at that time.
        val before = g.taskWork.scheduleCalls.size
        assertTrue(g.tasks.update(id, "Morning digest", "Digest", 1_440, TaskConditions(), timeOfDay = 7 * 60))
        assertEquals(7 * 60, g.taskWork.timesOfDay[id])
        assertEquals(7 * 60, g.tasks.dailySlot(id)?.minuteOfDay)
        assertEquals(before + 1, g.taskWork.scheduleCalls.size)

        // 07:00 to 06:30.
        assertTrue(g.tasks.update(id, "Morning digest", "Digest", 1_440, TaskConditions(), timeOfDay = 6 * 60 + 30))
        assertEquals(6 * 60 + 30, g.taskWork.timesOfDay[id])

        // The same time again isn't a new time: the schedule keeps its planned run (no time passed on).
        val asked = mutableListOf<Int?>()
        val g2 = TestGraph(backgroundScope)
        val keep = g2.tasks.create("Plants", "Water?", 1_440, firstRunMinuteOfDay = 8 * 60)
        g2.taskWork.onSchedule = { asked += it }
        assertTrue(g2.tasks.update(keep, "Plants", "Water?", 1_440, TaskConditions(), timeOfDay = 8 * 60))
        assertEquals(listOf<Int?>(null), asked)
        assertEquals(8 * 60, g2.taskWork.timesOfDay[keep])
    }

    @Test
    fun `a time of day is ignored off whole days and for an event trigger, and waits while a task is off`() = runTest {
        val g = TestGraph(backgroundScope)
        val sixHourly = g.tasks.create("Feeds", "Anything new?", 360)
        assertTrue(g.tasks.update(sixHourly, "Feeds", "Anything new?", 360, TaskConditions(), timeOfDay = 7 * 60))
        assertNull(g.taskWork.timesOfDay[sixHourly])
        assertEquals(FakeTaskWork.Scheduled(360, TaskConditions()), g.taskWork.scheduled[sixHourly])

        // A daily task with a time put on every 6 hours drops it.
        val daily = g.tasks.create("Digest", "Digest", 1_440, firstRunMinuteOfDay = 7 * 60)
        assertTrue(g.tasks.update(daily, "Digest", "Digest", 360, TaskConditions(), timeOfDay = 7 * 60))
        assertNull(g.taskWork.timesOfDay[daily])

        // Paused: not scheduled, but the time is kept for when it's turned on.
        val paused = g.tasks.create("Weekly review", "Review", 10_080)
        g.tasks.setEnabled(paused, false)
        assertTrue(g.tasks.update(paused, "Weekly review", "Review", 10_080, TaskConditions(), timeOfDay = 18 * 60))
        assertFalse(paused in g.taskWork.scheduled)
        assertEquals(18 * 60, g.taskWork.timesOfDay[paused])
        g.tasks.setEnabled(paused, true)
        assertEquals(FakeTaskWork.Scheduled(10_080, TaskConditions()), g.taskWork.scheduled[paused])
        assertEquals(18 * 60, g.taskWork.timesOfDay[paused])
    }

    @Test
    fun `the task list emits again when only a task's time of day changed`() = runTest {
        val g = TestGraph(backgroundScope)
        val id = g.tasks.create("Morning digest", "Digest", 1_440)
        val seen = mutableListOf<Int?>()
        val job = launch(kotlinx.coroutines.test.UnconfinedTestDispatcher(testScheduler)) {
            g.tasks.tasks.collect { seen += g.tasks.dailySlot(id)?.minuteOfDay }
        }
        g.tasks.update(id, "Morning digest", "Digest", 1_440, TaskConditions(), timeOfDay = 7 * 60)
        testScheduler.advanceUntilIdle()
        // What the widget and the list read from the last emission is the new time.
        assertEquals(7 * 60, seen.last())
        job.cancel()
    }

    @Test
    fun `editing a paused task doesn't schedule it, and a deleted one reports it's gone`() = runTest {
        val g = TestGraph(backgroundScope)
        g.tasks.create("Weather", "Will it rain?", 60)
        val id = g.tasks.tasks.first().single().id
        g.tasks.setEnabled(id, false)
        assertFalse(id in g.taskWork.scheduled)

        assertTrue(g.tasks.update(id, "Weather", "Will it rain?", 10_080, TaskConditions()))
        assertFalse(id in g.taskWork.scheduled)
        g.tasks.delete(id)
        assertFalse(g.tasks.update(id, "Weather", "x", 60, TaskConditions()))
    }

    @Test
    fun `editing a scheduled workflow keeps its plan`() = runTest {
        val g = TestGraph(backgroundScope)
        val note = "The user started their saved workflow “Digest”. <workflow_plan>{}</workflow_plan>"
        g.tasks.create("Digest", "Summarise the news" + ModeNote.wrap(note), 1_440)
        val id = g.tasks.tasks.first().single().id

        g.tasks.update(id, "Digest", "Summarise tech news", 1_440, TaskConditions())
        assertEquals("Summarise tech news" + ModeNote.wrap(note), g.tasks.tasks.first().single().prompt)
    }

    @Test
    fun `a period below WorkManager's minimum is raised to 15 minutes`() = runTest {
        val g = TestGraph(backgroundScope)
        g.tasks.create("Weather", "Will it rain?", 60)
        val id = g.tasks.tasks.first().single().id
        g.tasks.update(id, "Weather", "Will it rain?", 5, TaskConditions())
        assertEquals(15, g.tasks.tasks.first().single().intervalMinutes)
    }

    @Test
    fun `run now's work states map to what Tasks shows`() {
        assertNull(runNowStatus(null, null))
        assertEquals(RunNowStatus.QUEUED, runNowStatus(WorkInfo.State.ENQUEUED, null))
        assertEquals(RunNowStatus.QUEUED, runNowStatus(WorkInfo.State.BLOCKED, null))
        assertEquals(RunNowStatus.RUNNING, runNowStatus(WorkInfo.State.RUNNING, null))
        assertEquals(RunNowStatus.DONE, runNowStatus(WorkInfo.State.SUCCEEDED, ScheduledRun.Result.DONE.name))
        // Run before this version wrote a result: it ran.
        assertEquals(RunNowStatus.DONE, runNowStatus(WorkInfo.State.SUCCEEDED, null))
        assertEquals(RunNowStatus.SKIPPED, runNowStatus(WorkInfo.State.SUCCEEDED, ScheduledRun.Result.SKIPPED.name))
        assertEquals(RunNowStatus.FAILED, runNowStatus(WorkInfo.State.FAILED, ScheduledRun.Result.FAILED.name))
        assertEquals(RunNowStatus.FAILED, runNowStatus(WorkInfo.State.CANCELLED, null))
        assertTrue(RunNowStatus.QUEUED.active && RunNowStatus.RUNNING.active)
        assertFalse(RunNowStatus.DONE.active || RunNowStatus.SKIPPED.active || RunNowStatus.FAILED.active)
    }

    @Test
    fun `a result notification opens its run's chat, with one immutable intent per task`() {
        val a = TaskResultLink("task-a", "chat-1")
        val b = TaskResultLink("task-b", "chat-1")
        assertEquals("chat-1", a.chatId)
        // Each task has its own request code and notification; a later run of the same task reuses them.
        assertNotEquals(a.requestCode, b.requestCode)
        assertNotEquals(a.notificationId, b.notificationId)
        assertEquals(a.requestCode, TaskResultLink("task-a", "chat-2").requestCode)
        assertEquals(a.notificationId, TaskResultLink("task-a", "chat-2").notificationId)
        // Not the codes AgentService uses for a chat's own notifications (the chat id's hash).
        assertNotEquals("chat-1".hashCode(), a.requestCode)
        // Immutable (Android 12+), and the newest run's chat replaces the older one's extras.
        assertEquals(PendingIntent.FLAG_IMMUTABLE, a.flags and PendingIntent.FLAG_IMMUTABLE)
        assertEquals(PendingIntent.FLAG_UPDATE_CURRENT, a.flags and PendingIntent.FLAG_UPDATE_CURRENT)
    }
}
