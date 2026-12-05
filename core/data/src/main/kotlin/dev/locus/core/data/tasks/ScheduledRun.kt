package dev.locus.core.data.tasks

import dev.locus.core.model.ModeNote

import androidx.work.WorkInfo
import dev.locus.core.agent.home.SecretResolver
import dev.locus.core.agent.integrations.ReachMe
import dev.locus.core.data.R
import dev.locus.core.data.agent.AgentRunner
import dev.locus.core.linux.EngineText
import dev.locus.core.agent.workflow.WorkflowRender
import dev.locus.core.data.repository.ConversationRepository
import dev.locus.core.data.repository.SettingsRepository
import dev.locus.core.model.TaskOutcome
import dev.locus.core.model.TaskRunOutcome
import dev.locus.core.model.TriggerDecision
import dev.locus.core.model.TriggerSource
import dev.locus.core.agent.EventNote
import dev.locus.core.agent.SecretScrubber
import dev.locus.core.datastore.SecretStore
import io.ktor.client.HttpClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.text.DateFormat
import java.util.Date
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

/**
 * A run holding its task whose worker hasn't returned yet: the single-flight claim and per-run idempotency
 * marker. [conversationId] is empty from the claim until the run names its chat, just before its prompt
 * goes out; a marker with a chat means the prompt may have been sent.
 */
data class RunMarker(val workId: String, val conversationId: String, val startedAt: Long)

/** What a starting run does, given the task's [RunMarker] (see [decideStart]). */
internal sealed interface RunStart {
    /** Nothing of this run has gone out yet: claim the task (see [TaskRepository.claim]) and send the prompt. */
    data object Send : RunStart

    /** This work already sent the prompt (WorkManager retried it after a stop, or the process died): never send it again. */
    data class AlreadySent(val marker: RunMarker) : RunStart

    /** Another run of the same task (Run now next to the schedule) is still going: leave this one out. */
    data object Busy : RunStart
}

/**
 * The idempotency rule, a first look before the atomic claim decides. The marker is claimed before
 * anything happens, gets its chat just before the prompt goes out and is cleared when the worker returns,
 * so a marker with a chat for the same work id means a retry of a run whose prompt was sent; without a
 * chat, that run died before sending anything. Another work's marker counts until it is older than
 * [ScheduledRun.MARKER_STALE]: no worker runs that long (WorkManager stops it at ten minutes), so an
 * older one was left by a run that died.
 */
internal fun decideStart(marker: RunMarker?, workId: String, now: Long): RunStart = when {
    marker == null -> RunStart.Send
    marker.workId == workId -> if (marker.conversationId.isEmpty()) RunStart.Send else RunStart.AlreadySent(marker)
    now - marker.startedAt < ScheduledRun.MARKER_STALE.inWholeMilliseconds -> RunStart.Busy
    else -> RunStart.Send
}

/** Why Android stopped a worker, for "Stopped by Android (…)". Values are WorkInfo's (JobParameters') stop reasons. */
internal fun stopReasonText(reason: Int): String = when (reason) {
    WorkInfo.STOP_REASON_TIMEOUT -> "time limit for background work"
    WorkInfo.STOP_REASON_QUOTA -> "background work quota used up"
    WorkInfo.STOP_REASON_CONSTRAINT_CONNECTIVITY -> "network lost"
    WorkInfo.STOP_REASON_DEVICE_STATE -> "device state changed"
    WorkInfo.STOP_REASON_PREEMPT -> "preempted by other work"
    WorkInfo.STOP_REASON_BACKGROUND_RESTRICTION -> "background use restricted for Al-Musaed"
    WorkInfo.STOP_REASON_APP_STANDBY -> "app standby"
    WorkInfo.STOP_REASON_USER -> "stopped from system settings"
    WorkInfo.STOP_REASON_SYSTEM_PROCESSING -> "system busy"
    WorkInfo.STOP_REASON_CONSTRAINT_DEVICE_IDLE -> "device idle"
    WorkInfo.STOP_REASON_CONSTRAINT_BATTERY_NOT_LOW -> "battery low"
    WorkInfo.STOP_REASON_CONSTRAINT_CHARGING -> "not charging"
    WorkInfo.STOP_REASON_CONSTRAINT_STORAGE_NOT_LOW -> "storage low"
    WorkInfo.STOP_REASON_ESTIMATED_APP_LAUNCH_TIME_CHANGED -> "app launch expected"
    WorkInfo.STOP_REASON_FOREGROUND_SERVICE_TIMEOUT -> "foreground service time limit"
    WorkInfo.STOP_REASON_CANCELLED_BY_APP -> "cancelled"
    else -> "reason unknown"
}

/**
 * One scheduled task's run, outside the Android worker so it can be tested: a fresh chat, read-only
 * tools, a wall-clock budget below WorkManager's ten minutes, and a recorded outcome with a
 * notification however it ends, stopped by Android included (docs/design/scheduled-runs.md).
 */
@Singleton
class ScheduledRun @Inject constructor(
    private val tasks: TaskRepository,
    private val conversations: ConversationRepository,
    private val settings: SettingsRepository,
    private val runner: AgentRunner,
    private val secrets: SecretResolver,
    private val http: HttpClient,
    /** The vault, whose values are taken out of an event's text before the model sees it. */
    private val vault: SecretStore,
) {
    /** How long a run may take; tests shorten it. */
    internal var budget: Duration = RUN_BUDGET

    internal var clock: () -> Long = System::currentTimeMillis

    /** Runs between the first look at the marker and the claim; tests park two starts here to race them. */
    internal var beforeClaim: suspend () -> Unit = {}

    /** Runs right after the claim, won or lost; tests hold the winner here until the other start has tried too. */
    internal var afterClaim: suspend () -> Unit = {}

    /**
     * Whether Al-Musaed is on screen. A run the user took over (they sent a message or tapped Stop in its chat) is
     * then told about in the chat, not in a notification. Replaced in tests.
     */
    internal var onScreen: () -> Boolean = {
        runCatching {
            androidx.lifecycle.ProcessLifecycleOwner.get().lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)
        }.getOrDefault(false)
    }

    enum class Result { DONE, FAILED, SKIPPED }

    /**
     * Runs task [taskId] as work [workId]. [stopReason] tells why the worker was stopped when it is
     * cancelled (WorkInfo.STOP_REASON_*); [notify] posts the result, with the chat the run happened in
     * so the notification opens it. A cancellation is rethrown after the stop is recorded.
     */
    suspend fun run(
        taskId: String,
        workId: String,
        runNow: Boolean,
        stopReason: () -> Int,
        notify: (title: EngineText, text: String, conversationId: String) -> Unit,
        /** Another app that started this run (docs/design/android-bridge.md): the run is tainted. */
        fromApp: String? = null,
        /** The trigger event that started this run (docs/design/event-triggers.md): its text rides as untrusted input, and the run is tainted. */
        eventId: String? = null,
    ): Result {
        val task = tasks.get(taskId) ?: return Result.FAILED
        // An event's row goes with its task; one pruned or gone has nothing left to run.
        val event = eventId?.let { tasks.event(it) ?: return Result.SKIPPED }
        if (!task.enabled && !runNow) {
            eventId?.let { tasks.recordEventSkipped(it, TriggerDecision.DISABLED, "The task was paused before the run started.") }
            return Result.SKIPPED
        }
        when (val start = decideStart(tasks.marker(taskId), workId, clock())) {
            RunStart.Busy -> {
                eventId?.let { tasks.recordEventSkipped(it, TriggerDecision.BUSY, "Another run of this task was still going.") }
                return Result.SKIPPED
            }
            is RunStart.AlreadySent -> {
                closeInterrupted(taskId, task.title, start.marker, notify)
                tasks.clearMarker(taskId, workId)
                return Result.SKIPPED
            }
            RunStart.Send -> Unit
        }
        // The claim is what decides: of two workers that both saw the task free (the schedule and Run now
        // starting together), one gets it and the other leaves.
        beforeClaim()
        val claimed = tasks.claim(taskId, workId, clock())
        afterClaim()
        val claim = claimed ?: run {
            eventId?.let { tasks.recordEventSkipped(it, TriggerDecision.BUSY, "Another run of this task was still going.") }
            return Result.SKIPPED
        }
        claim.abandoned?.let { closeInterrupted(taskId, task.title, it, notify = null) }

        // A scheduled workflow: its text, its plan as a note, and its project's chat (docs/design/workflows.md).
        val (text, note) = WorkflowRender.split(task.prompt)
        val project = note?.let(WorkflowRender::planInNote)?.project
        val conversation = try {
            val chat = project?.let { id -> runCatching { conversations.create(settings.current().defaultProviderId, id) }.getOrNull() }
                ?: conversations.create(settings.current().defaultProviderId)
            conversations.rename(chat.id, (if (event != null) "Event: " else "Scheduled: ") + "${task.title} · ${DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(clock()))}")
            chat
        } catch (e: Throwable) {
            // Nothing went out: free the task so the next run isn't held off by this claim.
            withContext(NonCancellable) { tasks.clearMarker(taskId, workId) }
            throw e
        }
        // Written before the prompt goes out: from here on, a retry of this work never sends it again.
        // False only if a run took over this claim as stale, which no live worker lets happen; leave it to that run.
        if (!tasks.markSent(taskId, workId, conversation.id)) return Result.SKIPPED
        eventId?.let { tasks.recordEventRun(it, conversation.id, null, null) }
        // The event's text, scrubbed of every vault value and marked untrusted; it taints the run (docs/design/event-triggers.md).
        val eventNote = event?.let { e ->
            val source = TriggerSource.entries.firstOrNull { it.name == e.source }?.noun ?: "event"
            EventNote.of(source, e.payload, SecretScrubber(vault.valuesForScrubbing()))
        }
        try {
            val notes = listOfNotNull(note, fromApp?.let { ModeNote.external(it, textFromApp = false) }, eventNote)
            // Its outward calls (an email, a calendar event, a new file) wait in Needs you under this task (docs/design/needs-you.md).
            val origin = dev.locus.core.data.needsyou.ProposalOrigin(taskId, task.title)
            val run = withTimeoutOrNull(budget) { runner.runInBackground(conversation.id, prompt(text, event != null), notes, origin) }
            val (outcome, summary) = when {
                run == null -> TaskRunOutcome.STOPPED to "Stopped: it took longer than ${budget.inWholeMinutes} minutes, the limit for a scheduled run. The chat has what it found so far."
                run.error != null -> TaskRunOutcome.FAILED to "Failed: ${run.error}"
                // The user sent a message or tapped Stop in the chat: it stopped at a step boundary, and their message runs there as a normal turn.
                run.takenOver -> TaskRunOutcome.STOPPED to TAKEN_OVER_SUMMARY
                // Ended without finishing (budget, step limit, a refusal): say so, not a mid-task reply as the answer.
                run.outcome == TaskOutcome.REFUSED -> TaskRunOutcome.FAILED to run.endLine.orEmpty()
                run.outcome != TaskOutcome.DONE -> TaskRunOutcome.STOPPED to run.endLine.orEmpty()
                else -> TaskRunOutcome.DONE to (run.answer ?: "Finished with no answer.")
            }
            tasks.recordRun(taskId, conversation.id, summary, outcome)
            eventId?.let { tasks.recordEventRun(it, conversation.id, outcome, plain(summary)) }
            // Taken over: the user is in the chat, which says so; a notification only if they've left Al-Musaed since.
            val takenOver = run?.takenOver == true
            if (!takenOver || !onScreen()) notify(titleText(task.title, outcome), withReceipt(plain(summary), conversation.id), conversation.id)
            // Also to the user's reach-me channels (ntfy, Telegram, Gotify, a webhook) when any is set up, so the answer reaches their other devices.
            // ReachMe catches each channel's failure; this guards the rest. Not for a run the user took over: they were there.
            if (!takenOver) runCatching { ReachMe.send(http, secrets, title(task.title, outcome), summary) }
            // Released even when taken over: the prompt was sent once, and the user's own turn needs no claim.
            tasks.clearMarker(taskId, workId)
            return if (outcome == TaskRunOutcome.FAILED) Result.FAILED else Result.DONE
        } catch (e: CancellationException) {
            withContext(NonCancellable) {
                val reason = stopReason()
                if (reason == WorkInfo.STOP_REASON_CANCELLED_BY_APP) {
                    // Turned off or deleted: nothing will retry this work, so the marker goes too.
                    tasks.recordRun(taskId, conversation.id, "Stopped: the task was turned off.", TaskRunOutcome.STOPPED)
                    eventId?.let { tasks.recordEventRun(it, conversation.id, TaskRunOutcome.STOPPED, "Stopped: the task was turned off.") }
                    tasks.clearMarker(taskId, workId)
                } else {
                    val summary = "Stopped by Android (${stopReasonText(reason)}). It runs again at its next time; the chat has what it found so far."
                    tasks.recordRun(taskId, conversation.id, summary, TaskRunOutcome.STOPPED)
                    eventId?.let { tasks.recordEventRun(it, conversation.id, TaskRunOutcome.STOPPED, summary) }
                    notify(titleText(task.title, TaskRunOutcome.STOPPED), withReceipt(summary, conversation.id), conversation.id)
                    // The marker stays: WorkManager retries a stopped worker, and that retry must not send the prompt again.
                }
            }
            throw e
        } catch (e: Exception) {
            val summary = "Failed: ${e.message ?: e::class.java.simpleName}"
            tasks.recordRun(taskId, conversation.id, summary, TaskRunOutcome.FAILED)
            eventId?.let { tasks.recordEventRun(it, conversation.id, TaskRunOutcome.FAILED, summary) }
            notify(titleText(task.title, TaskRunOutcome.FAILED), withReceipt(summary, conversation.id), conversation.id)
            tasks.clearMarker(taskId, workId)
            return Result.FAILED
        }
    }

    /** [taskId]'s task while it exists and is turned on, as it is now; null otherwise. */
    suspend fun enabledTask(taskId: String): dev.locus.core.database.ScheduledTaskEntity? = tasks.get(taskId)?.takeIf { it.enabled }

    /** Records a run whose prompt went out but whose end was never recorded (the process died), and tells the user. */
    private suspend fun closeInterrupted(taskId: String, title: String, marker: RunMarker, notify: ((EngineText, String, String) -> Unit)?) {
        val task = tasks.get(taskId) ?: return
        if (task.lastConversationId == marker.conversationId) return // Its stop was recorded already.
        val summary = "Stopped: Al-Musaed was closed before the run finished. It runs again at its next time; the chat has what it found so far."
        tasks.recordRun(taskId, marker.conversationId, summary, TaskRunOutcome.STOPPED)
        notify?.invoke(titleText(title, TaskRunOutcome.STOPPED), summary, marker.conversationId)
    }

    /** [text] with the run's task receipt as one more line ("Done · 42s · ≈$0.01"), when there is one. */
    private suspend fun withReceipt(text: String, conversationId: String): String {
        val line = try {
            runner.receiptLine(conversationId)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        } ?: return text
        return "$text\n$line"
    }

    private fun prompt(text: String, fromEvent: Boolean = false) =
        "$text\n\n(This is a scheduled task running in the background" +
            (if (fromEvent) ", started by the event described in the note below" else "") +
            ". You can open and read web pages, files and connectors, but not click or type. Sending an email, adding a calendar event " +
            "or writing a file isn't done now: Al-Musaed records it as a proposal the user approves later. Reply with a short plain-text " +
            "summary the user will see in a notification, including anything you proposed.)"

    /** The title the reach-me channels get, in English: "Weather: failed". */
    private fun title(task: String, outcome: TaskRunOutcome) = when (outcome) {
        TaskRunOutcome.DONE -> task
        TaskRunOutcome.FAILED -> "$task: failed"
        TaskRunOutcome.STOPPED -> "$task: stopped"
    }

    /**
     * The result notification's title, worded in the app's language when posted ([title] in English). The
     * text under it is the run's summary as recorded, which Tasks shows too, so it stays as stored.
     */
    private fun titleText(task: String, outcome: TaskRunOutcome): EngineText = when (outcome) {
        TaskRunOutcome.DONE -> EngineText.Plain(task)
        TaskRunOutcome.FAILED -> EngineText.Res(R.string.data_notif_task_failed, task)
        TaskRunOutcome.STOPPED -> EngineText.Res(R.string.data_notif_task_stopped, task)
    }

    companion object {
        /**
         * The wall-clock budget: WorkManager gives a worker at most ten minutes, and this leaves time to
         * record the outcome and notify before it would be stopped.
         */
        val RUN_BUDGET: Duration = 8.minutes

        /** What a run the user took over records and, if they left Al-Musaed, notifies. */
        const val TAKEN_OVER_SUMMARY = "Stopped: you took over in the chat, so the run stopped after its last step. It runs again at its next time."

        /** A marker older than this was left by a run that died: no worker lives past ten minutes. */
        val MARKER_STALE: Duration = 15.minutes

        /** Notifications show plain text, so drop Markdown emphasis, code and link syntax. */
        internal fun plain(markdown: String) = markdown
            .replace(Regex("\\[([^\\]]+)]\\([^)]+\\)"), "$1")
            .replace(Regex("[*_`#>]+"), "")
            .replace(Regex("[ \\t]+"), " ")
            .trim()
    }
}
