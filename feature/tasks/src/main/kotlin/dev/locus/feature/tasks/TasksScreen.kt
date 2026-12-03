package dev.locus.feature.tasks

import android.Manifest
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.locus.core.agent.workflow.WorkflowRender
import dev.locus.core.data.tasks.RunNowStatus
import dev.locus.core.designsystem.AddRow
import dev.locus.core.designsystem.CardGroup
import dev.locus.core.designsystem.ConfirmSheet
import dev.locus.core.designsystem.Emphasis
import dev.locus.core.designsystem.EmptyState
import dev.locus.core.designsystem.ErrorState
import dev.locus.core.designsystem.GroupDivider
import dev.locus.core.designsystem.IconSize
import dev.locus.core.designsystem.IconTile
import dev.locus.core.designsystem.InlineSpinner
import dev.locus.core.designsystem.InlineSwitch
import dev.locus.core.designsystem.Insets
import dev.locus.core.designsystem.ListRow
import dev.locus.core.designsystem.LoadingState
import dev.locus.core.designsystem.Locus
import dev.locus.core.designsystem.LocusFeedbackHost
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.LocusSheet
import dev.locus.core.designsystem.LocusTopBar
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.ProvideLocusFeedback
import dev.locus.core.designsystem.Segmented
import dev.locus.core.designsystem.SettingsLink
import dev.locus.core.designsystem.Sizes
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.StatusLine
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.SwitchRow
import dev.locus.core.designsystem.TimeSheet
import dev.locus.core.designsystem.Tone
import dev.locus.core.designsystem.UiText
import dev.locus.core.designsystem.asString
import dev.locus.core.designsystem.color
import dev.locus.core.designsystem.rememberLocusFeedbackState
import dev.locus.core.designsystem.relativeTime
import dev.locus.core.designsystem.scheduleLabel
import dev.locus.core.designsystem.scheduleText
import dev.locus.core.designsystem.shortRes
import dev.locus.core.model.QuietHours
import dev.locus.core.model.ScheduleIntervals
import dev.locus.core.model.ScheduledTask
import dev.locus.core.model.SettingsDestination
import dev.locus.core.model.TaskConditions
import dev.locus.core.model.TaskRunOutcome
import dev.locus.core.model.TriggerSource
import kotlinx.coroutines.launch

@Composable
fun TasksRoute(onBack: () -> Unit, onOpenChat: (String) -> Unit, viewModel: TasksViewModel = hiltViewModel()) {
    // Tasks hosts its own messages (over the app root's), so they sit above its bottom bar.
    val feedbackState = rememberLocusFeedbackState()
    ProvideLocusFeedback(feedbackState) {
        TasksScreen(onBack, onOpenChat, viewModel, snackbarHost = { LocusFeedbackHost(feedbackState) })
    }
}

/**
 * What sheet is open over the list. It names tasks by id, so it can be saved ([SheetTargetSaver]) and
 * the open sheet, with what was typed, comes back after a rotation.
 */
internal sealed interface SheetTarget {
    data class New(val draft: TaskDraft? = null) : SheetTarget
    data class Edit(val taskId: String, val title: String, val draft: TaskDraft) : SheetTarget
    data class Test(val taskId: String) : SheetTarget
    data class History(val taskId: String) : SheetTarget
}

internal val SheetTargetSaver = listSaver<SheetTarget?, Any>(
    save = { t ->
        when (t) {
            null -> emptyList()
            is SheetTarget.New -> listOf("new") + t.draft?.let(TaskDraftState::toList).orEmpty()
            is SheetTarget.Edit -> listOf("edit", t.taskId, t.title) + TaskDraftState.toList(t.draft)
            is SheetTarget.Test -> listOf("test", t.taskId)
            is SheetTarget.History -> listOf("history", t.taskId)
        }
    },
    restore = { v ->
        when (v.firstOrNull()) {
            "new" -> SheetTarget.New(v.drop(1).takeIf { it.size == TaskDraftState.SIZE }?.let(TaskDraftState::fromList))
            "edit" -> SheetTarget.Edit(v[1] as String, v[2] as String, TaskDraftState.fromList(v.drop(3)))
            "test" -> SheetTarget.Test(v[1] as String)
            "history" -> SheetTarget.History(v[1] as String)
            else -> null
        }
    },
)

/**
 * Calendar access as the screen asks for it: only when a calendar trigger or the digest needs it, once
 * through Android's prompt, then through the app's settings when Android said no.
 */
internal class CalendarAccess(val denied: Boolean, val request: () -> Unit)

@Composable
private fun rememberCalendarAccess(viewModel: TasksViewModel, onGranted: () -> Unit = {}): CalendarAccess {
    var denied by rememberSaveable { mutableStateOf(false) }
    val granted by rememberUpdatedState(onGranted)
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        denied = !ok
        viewModel.refreshSetup()
        if (ok) granted()
    }
    return CalendarAccess(denied) { launcher.launch(Manifest.permission.READ_CALENDAR) }
}

@Composable
private fun TasksScreen(onBack: () -> Unit, onOpenChat: (String) -> Unit, viewModel: TasksViewModel, snackbarHost: @Composable () -> Unit) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    // Saved (with the draft it holds), so a half-written task survives a rotation or a theme change.
    var sheet by rememberSaveable(stateSaver = SheetTargetSaver) { mutableStateOf<SheetTarget?>(null) }
    val feedback = Locus.feedback
    val openChat by rememberUpdatedState(onOpenChat)
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    val resources = LocalResources.current
    val openChatLabel by rememberUpdatedState(stringResource(R.string.tasks_feedback_open_chat))
    LaunchedEffect(viewModel) {
        viewModel.eventFlow.collect { event ->
            when (event) {
                is TaskEvent.RunFinished -> {
                    val message = runFinishedMessage(event)
                    val chat = event.chatId?.takeIf { event.status != RunNowStatus.SKIPPED }
                    feedback.show(message.first.asString(resources), message.second, action = chat?.let { openChatLabel }, onAction = chat?.let { { openChat(it) } })
                }
                is TaskEvent.TestSent -> testSentMessage(event).let { (text, tone) -> feedback.show(text.asString(resources), tone) }
                is TaskEvent.Failed -> feedback.show(event.message.asString(resources), Tone.Critical)
            }
        }
    }
    val edit: (ScheduledTask) -> Unit = { task -> scope.launch { sheet = SheetTarget.Edit(task.id, task.title, viewModel.draftOf(task)) } }
    val reminders by viewModel.reminders.collectAsStateWithLifecycle()
    val zone = remember { java.time.ZoneId.systemDefault() }
    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        snackbarHost = snackbarHost,
        topBar = {
            val tasks = (state as? TasksUiState.Ready)?.tasks.orEmpty()
            LocusTopBar(
                stringResource(R.string.tasks_list_title),
                onBack = onBack,
                status = {
                    if (tasks.isNotEmpty()) {
                        val running = tasks.count { it.active == RunNowStatus.RUNNING }
                        val active = tasks.count { it.task.enabled }
                        when {
                            running > 0 -> StatusLine(pluralStringResource(R.plurals.tasks_list_status_running, running, running), Tone.Live)
                            active == 0 -> StatusLine(stringResource(R.string.tasks_list_status_paused), Tone.Neutral)
                            else -> StatusLine(stringResource(R.string.tasks_list_status_on, active, tasks.size), Tone.Brand)
                        }
                    }
                },
            )
        },
    ) { padding ->
        // The digests' names, in the app's language: a new task's title the user can change.
        val morningTitle = stringResource(R.string.tasks_list_morning_title)
        val newsTitle = stringResource(R.string.tasks_list_news_title)
        when (val s = state) {
            TasksUiState.Loading -> LoadingState(Modifier.padding(padding))
            is TasksUiState.Error -> ErrorState(
                stringResource(R.string.tasks_list_error_title),
                s.message.asString(),
                onRetry = viewModel::retry,
                modifier = Modifier.padding(padding),
            )
            is TasksUiState.Ready -> if (s.tasks.isEmpty() && reminders.isEmpty()) {
                EmptyState(
                    stringResource(R.string.tasks_list_empty_title),
                    stringResource(R.string.tasks_list_empty_message),
                    Modifier.padding(padding),
                    icon = LocusIcons.Clock,
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Button(onClick = { sheet = SheetTarget.New() }) { Text(stringResource(R.string.tasks_list_new)) }
                        TextButton(onClick = { sheet = SheetTarget.New(TaskDraft.morningDigest(viewModel.defaultConditions.value, morningTitle)) }) { Text(stringResource(R.string.tasks_list_start_digest)) }
                    }
                }
            } else {
                LazyColumn(
                    Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(start = Spacing.lg, end = Spacing.lg, top = padding.calculateTopPadding() + Spacing.sm, bottom = Spacing.xxl),
                ) {
                    remindersSection(reminders, viewModel.clock(), zone, viewModel.exactReminders()) { viewModel.cancelReminder(it.id) }
                    if (reminders.isNotEmpty()) item { dev.locus.core.designsystem.SectionLabel(stringResource(R.string.tasks_list_section_tasks)) }
                    item {
                        CardGroup {
                            s.tasks.forEachIndexed { i, item ->
                                if (i > 0) GroupDivider(inset = Insets.iconRow)
                                TaskRow(
                                    item, viewModel,
                                    onEdit = { edit(item.task) },
                                    onTest = { sheet = SheetTarget.Test(item.task.id) },
                                    onHistory = { sheet = SheetTarget.History(item.task.id) },
                                    onOpenChat = onOpenChat,
                                )
                            }
                            if (s.tasks.isNotEmpty()) GroupDivider(inset = Insets.iconRow)
                            AddRow(stringResource(R.string.tasks_list_new)) { sheet = SheetTarget.New() }
                            GroupDivider(inset = Insets.iconRow)
                            ListRow(
                                stringResource(R.string.tasks_list_morning_title),
                                subtitle = stringResource(R.string.tasks_list_morning_subtitle),
                                leading = { IconTile(LocusIcons.Sunrise) },
                                onClick = { sheet = SheetTarget.New(TaskDraft.morningDigest(viewModel.defaultConditions.value, morningTitle)) },
                            )
                            GroupDivider(inset = Insets.iconRow)
                            ListRow(
                                stringResource(R.string.tasks_list_news_title),
                                subtitle = stringResource(R.string.tasks_list_news_subtitle),
                                leading = { IconTile(LocusIcons.Note) },
                                onClick = { sheet = SheetTarget.New(TaskDraft.newsDigest(viewModel.defaultConditions.value, newsTitle)) },
                            )
                        }
                    }
                    item {
                        SettingsLink(
                            SettingsDestination.Battery,
                            Modifier.padding(top = Spacing.sm),
                            hint = stringResource(R.string.tasks_list_battery_hint),
                        )
                    }
                }
            }
        }
    }
    val taskOf = { id: String -> (state as? TasksUiState.Ready)?.tasks?.firstOrNull { it.task.id == id }?.task }
    when (val target = sheet) {
        null -> Unit
        is SheetTarget.New -> {
            val defaults by viewModel.defaultConditions.collectAsStateWithLifecycle()
            TaskSheet(
                initial = target.draft ?: TaskDraft(conditions = defaults),
                editing = null,
                viewModel = viewModel,
                onDismiss = { sheet = null },
                onSave = { viewModel.create(it); sheet = null },
            )
        }
        is SheetTarget.Edit -> TaskSheet(
            initial = target.draft,
            editing = target.title,
            viewModel = viewModel,
            onDismiss = { sheet = null },
            onSave = { viewModel.update(target.taskId, it); sheet = null },
        )
        is SheetTarget.Test -> taskOf(target.taskId)?.let { task ->
            TestEventSheet(
                task,
                onDismiss = { sheet = null },
                onSend = { viewModel.sendTestEvent(task.id, task.title, it); sheet = null },
            )
        }
        is SheetTarget.History -> taskOf(target.taskId)?.let { task ->
            val events by remember(task.id) { viewModel.history(task.id) }.collectAsStateWithLifecycle(initialValue = null)
            HistorySheet(task, events, onDismiss = { sheet = null }, onOpenChat = { sheet = null; onOpenChat(it) })
        }
    }
}

/** The message for a finished Run now, and its tone. */
internal fun runFinishedMessage(event: TaskEvent.RunFinished): Pair<UiText, Tone> = when (event.status) {
    RunNowStatus.DONE -> UiText.Res(R.string.tasks_run_finished_done, event.title) to Tone.Live
    RunNowStatus.SKIPPED -> UiText.Res(R.string.tasks_run_finished_skipped, event.title) to Tone.Caution
    else -> UiText.Res(R.string.tasks_run_finished_failed, event.title) to Tone.Critical
}

/**
 * The line under a scheduled task's name: its schedule ("Daily at 7:00 AM" when it runs at a time of day,
 * [at] formatted) and how its last run went, or that it's paused.
 */
internal fun taskStatusLine(task: ScheduledTask, at: String? = null, now: (Long) -> String): UiText {
    if (task.trigger != null) return triggerStatusLine(task, now)
    val schedule = scheduleText(task.intervalMinutes).let { if (at != null) UiText.Res(R.string.tasks_schedule_at, it, at) else it }
    val at = task.lastRunAt?.let { now(it).lowercase() }
    return when {
        !task.enabled -> UiText.Res(R.string.tasks_status_paused, schedule)
        task.lastOutcome == TaskRunOutcome.FAILED ->
            if (at != null) UiText.Res(R.string.tasks_status_last_failed_at, schedule, at) else UiText.Res(R.string.tasks_status_last_failed, schedule)
        task.lastOutcome == TaskRunOutcome.STOPPED ->
            if (at != null) UiText.Res(R.string.tasks_status_last_stopped_at, schedule, at) else UiText.Res(R.string.tasks_status_last_stopped, schedule)
        at != null -> UiText.Res(R.string.tasks_status_ran, schedule, at)
        else -> UiText.Res(R.string.tasks_status_not_run, schedule)
    }
}

/** What a run in progress says on its row. */
internal fun runNowLine(status: RunNowStatus, fromEvent: Boolean = false): UiText = when (status) {
    RunNowStatus.QUEUED -> UiText.Res(if (fromEvent) R.string.tasks_run_line_event_queued else R.string.tasks_run_line_queued)
    RunNowStatus.RUNNING -> UiText.Res(if (fromEvent) R.string.tasks_run_line_event_running else R.string.tasks_run_line_running)
    else -> UiText.Plain("")
}

/** A task: what starts it and on/off up front; its prompt, last result and actions when opened. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TaskRow(
    item: TaskItem,
    viewModel: TasksViewModel,
    onEdit: () -> Unit,
    onTest: () -> Unit,
    onHistory: () -> Unit,
    onOpenChat: (String) -> Unit,
) {
    val task = item.task
    val trigger = task.trigger
    val resources = LocalResources.current
    var expanded by rememberSaveable(task.id) { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf(false) }
    val calendar = rememberCalendarAccess(viewModel) { viewModel.checkNow(task.id) }
    if (confirmDelete) {
        ConfirmSheet(
            title = stringResource(R.string.tasks_row_delete_title, task.title),
            message = stringResource(if (trigger != null) R.string.tasks_row_delete_message_event else R.string.tasks_row_delete_message_schedule),
            confirmLabel = stringResource(R.string.tasks_row_delete_confirm),
            tone = Tone.Critical,
            onConfirm = { viewModel.delete(task.id); confirmDelete = false },
            onDismiss = { confirmDelete = false },
        )
    }
    val problem = lastRunProblem(task)
    val red = if (trigger != null) triggerHasProblem(task) else task.enabled && problem != null
    val context = androidx.compose.ui.platform.LocalContext.current
    val at = item.timeOfDay?.let { clockText(context, it) }
    Column(Modifier.fillMaxWidth()) {
        ListRow(
            title = task.title,
            onClick = { expanded = !expanded },
            leading = { IconTile(trigger?.source?.icon() ?: LocusIcons.Clock, tint = if (task.enabled) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant) },
            meta = {
                val run = item.active
                if (run != null) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        InlineSpinner(Modifier.padding(end = Spacing.xs), size = IconSize.small, color = MaterialTheme.colorScheme.primary)
                        Text(
                            runNowLine(run, fromEvent = item.run?.active != true).asString(),
                            style = LocusType.rowSupporting, color = MaterialTheme.colorScheme.primary, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        )
                    }
                } else {
                    Text(
                        taskStatusLine(task, at) { relativeTime(resources, it) }.asString(),
                        style = LocusType.rowSupporting,
                        color = if (red) Tone.Critical.color() else MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            },
            trailing = {
                InlineSwitch(
                    checked = task.enabled,
                    onCheckedChange = { viewModel.setEnabled(task.id, it) },
                    contentDescription = stringResource(if (trigger != null) R.string.tasks_row_switch_event else R.string.tasks_row_switch_schedule, task.title),
                )
            },
        )
        AnimatedVisibility(expanded) {
            Column(
                Modifier.padding(start = Spacing.lg, end = Spacing.lg, bottom = Spacing.sm),
                verticalArrangement = Arrangement.spacedBy(Spacing.sm),
            ) {
                Text(WorkflowRender.visible(task.prompt), style = LocusType.rowSupporting)
                if (trigger != null) {
                    SupportingText(triggerDetails(trigger))
                    if (task.enabled) SourceProblem(task, calendar.denied, calendar.request)
                } else if (item.timeOfDay == null && runsOnDays(task.intervalMinutes)) {
                    // A daily task saved before tasks ran at a time of day: it drifts with each run until it's given one.
                    SupportingText(stringResource(R.string.tasks_row_no_time))
                }
                SupportingText(task.conditions.summary)
                task.lastSummary?.takeIf { it.isNotBlank() }?.let { summary ->
                    Column(
                        Modifier.fillMaxWidth()
                            .background(MaterialTheme.colorScheme.onSurface.copy(alpha = Emphasis.subtleFill), MaterialTheme.shapes.medium)
                            .padding(Spacing.md),
                        verticalArrangement = Arrangement.spacedBy(Spacing.xs),
                    ) {
                        Text(
                            problem?.asString() ?: stringResource(R.string.tasks_row_last_result),
                            style = LocusType.chip,
                            color = if (problem != null) Tone.Critical.color() else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(summary.trim(), style = LocusType.rowSupporting, maxLines = 8, overflow = TextOverflow.Ellipsis)
                    }
                }
                FlowRow(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(Spacing.xs, Alignment.End),
                ) {
                    task.lastConversationId?.let { chat ->
                        RowAction(stringResource(R.string.tasks_row_action_open_last_run), LocusIcons.Chats) { onOpenChat(chat) }
                    }
                    if (trigger != null) {
                        RowAction(stringResource(R.string.tasks_row_action_history), LocusIcons.Activity, onClick = onHistory)
                        RowAction(stringResource(R.string.tasks_row_action_test_event), LocusIcons.Send, onClick = onTest)
                    }
                    RowAction(stringResource(if (item.running) R.string.tasks_row_action_running else R.string.tasks_row_action_run_now), LocusIcons.Play, enabled = !item.running) { viewModel.runNow(task.id) }
                    RowAction(stringResource(R.string.tasks_row_action_edit), LocusIcons.Edit, onClick = onEdit)
                    RowAction(stringResource(R.string.tasks_row_action_delete), LocusIcons.Trash, color = Tone.Critical.color()) { confirmDelete = true }
                }
            }
        }
    }
}

/** A text action under an opened task, with its icon (described by the label beside it). */
@Composable
private fun RowAction(
    label: String,
    icon: ImageVector,
    enabled: Boolean = true,
    color: Color = MaterialTheme.colorScheme.primary,
    onClick: () -> Unit,
) {
    TextButton(onClick = onClick, enabled = enabled, modifier = Modifier.heightIn(min = Sizes.touchTarget)) {
        val tint = if (enabled) color else color.copy(alpha = Emphasis.disabled)
        Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.padding(end = Spacing.xs).size(IconSize.small))
        Text(label, style = LocusType.label, color = tint)
    }
}

/** "Last run failed" or "Last run stopped" when the last run didn't finish; null when it did (or hasn't run). */
internal fun lastRunProblem(task: ScheduledTask): UiText? = when (task.lastOutcome) {
    TaskRunOutcome.FAILED -> UiText.Res(R.string.tasks_row_last_run_failed)
    TaskRunOutcome.STOPPED -> UiText.Res(R.string.tasks_row_last_run_stopped)
    TaskRunOutcome.DONE, null -> null
}

/**
 * A task's name, prompt, what starts it (a schedule, or an event with its filter) and conditions: blank
 * for a new task, filled in to edit one ([editing] is its current name), or a template's.
 */
@Composable
internal fun TaskSheet(initial: TaskDraft, editing: String?, viewModel: TasksViewModel, onDismiss: () -> Unit, onSave: (TaskDraft) -> Unit) {
    var draft by rememberSaveable(initial, stateSaver = TaskDraftSaver) { mutableStateOf(initial) }
    var pickingStart by rememberSaveable { mutableStateOf(false) }
    val setup by viewModel.setup.collectAsStateWithLifecycle()
    val calendar = rememberCalendarAccess(viewModel)
    LaunchedEffect(Unit) { viewModel.refreshSetup() }
    val digest = editing == null && initial.firstRunAt != null
    LocusSheet(
        title = editing?.let { stringResource(R.string.tasks_sheet_title_edit, it) } ?: if (digest) initial.title else stringResource(R.string.tasks_sheet_title_new),
        subtitle = stringResource(R.string.tasks_sheet_subtitle),
        onDismiss = onDismiss,
        action = stringResource(if (editing != null) R.string.tasks_sheet_save else R.string.tasks_sheet_create),
        actionEnabled = draft.valid && (editing == null || draft != initial),
        onAction = { onSave(draft) },
    ) {
        OutlinedTextField(draft.title, { draft = draft.copy(title = it) }, label = { Text(stringResource(R.string.tasks_sheet_name)) }, singleLine = true, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(draft.prompt, { draft = draft.copy(prompt = it) }, label = { Text(stringResource(R.string.tasks_sheet_prompt)) }, minLines = 3, modifier = Modifier.fillMaxWidth())
        Text(stringResource(R.string.tasks_sheet_starts), style = LocusType.cardTitle)
        Segmented(
            listOf(stringResource(R.string.tasks_sheet_mode_schedule), stringResource(R.string.tasks_sheet_mode_event)),
            selected = draft.mode.ordinal,
            onSelect = { draft = draft.copy(mode = StartMode.entries[it]) },
            modifier = Modifier.fillMaxWidth(),
            compact = true,
        )
        if (draft.mode == StartMode.SCHEDULE) {
            Text(stringResource(R.string.tasks_sheet_how_often), style = LocusType.cardTitle)
            Segmented(
                ScheduleIntervals.all.map { stringResource(it.shortRes) },
                selected = ScheduleIntervals.indexOf(draft.intervalMinutes),
                onSelect = { draft = draft.copy(intervalMinutes = ScheduleIntervals.all[it].minutes) },
                modifier = Modifier.fillMaxWidth(),
                compact = true,
            )
            if (ScheduleIntervals.indexOf(draft.intervalMinutes) < 0) {
                SupportingText(stringResource(R.string.tasks_sheet_custom_interval, scheduleLabel(draft.intervalMinutes).lowercase()))
            }
            // When a new task starts: a time of day ("every day at 07:30") or right after saving. An edit asks for a
            // time of day only on whole days (daily, weekly); other periods keep their timing.
            if (editing == null) {
                StartingAt(draft, viewModel.zone(), viewModel.clock(), onPick = { pickingStart = true })
            } else if (runsOnDays(draft.intervalMinutes)) {
                TimeOfDay(draft, changed = draft.firstRunAt != initial.firstRunAt, viewModel.zone(), viewModel.clock(), onPick = { pickingStart = true })
            }
            if (digest) {
                if (initial.readsCalendar && !setup.calendarAllowed) CalendarAccessBanner(stringResource(R.string.tasks_sheet_digest_calendar), calendar.denied, calendar.request)
                if (setup.ntfyResults) {
                    SupportingText(stringResource(R.string.tasks_sheet_digest_ntfy))
                } else {
                    SettingsLink(SettingsDestination.Integrations, hint = stringResource(R.string.tasks_sheet_digest_ntfy_hint))
                }
            }
        } else {
            TriggerFields(draft, setup, calendar.denied, calendar.request) { draft = it }
        }
        Text(stringResource(R.string.tasks_sheet_only_run), style = LocusType.cardTitle)
        CardGroup { ConditionSwitches(draft.conditions) { draft = draft.copy(conditions = it) } }
    }
    if (pickingStart) {
        TimeSheet(
            title = stringResource(if (editing == null) R.string.tasks_sheet_start_title else R.string.tasks_sheet_time_title),
            subtitle = stringResource(R.string.tasks_sheet_start_zone, zoneName(viewModel.zone())),
            minuteOfDay = draft.firstRunAt ?: nextWholeHour(viewModel.clock(), viewModel.zone()),
            onPick = { draft = draft.copy(firstRunAt = it); pickingStart = false },
            onDismiss = { pickingStart = false },
            // A task being edited has no "right after saving": it would run straight away and drift again.
            clearLabel = if (editing == null) stringResource(R.string.tasks_sheet_start_now) else null,
            onClear = if (editing == null) ({ draft = draft.copy(firstRunAt = null); pickingStart = false }) else null,
        )
    }
}

/**
 * "Time of day" for a task being edited on whole days: the time it runs at, or, for one that runs a period after
 * its last run, that and an offer to set one. Once another time is picked, the next three runs under it.
 */
@Composable
private fun TimeOfDay(draft: TaskDraft, changed: Boolean, zone: java.time.ZoneId, now: Long, onPick: () -> Unit) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val at = draft.firstRunAt
    CardGroup {
        ListRow(
            stringResource(R.string.tasks_sheet_time_title),
            subtitle = if (at != null) clockText(context, at) else stringResource(R.string.tasks_sheet_time_set),
            leading = { IconTile(LocusIcons.Clock) },
            trailing = { dev.locus.core.designsystem.RowChevron() },
            onClick = onPick,
        )
    }
    if (at == null) {
        // What it does now: one period after each run, so the hour drifts.
        SupportingText(
            if (draft.intervalMinutes == ScheduleIntervals.DAILY.minutes) stringResource(R.string.tasks_sheet_time_unset_daily)
            else stringResource(R.string.tasks_sheet_time_unset, scheduleLabel(draft.intervalMinutes).lowercase()),
        )
    }
    if (at != null && changed) {
        val runs = nextRuns(at, draft.intervalMinutes, java.time.Instant.ofEpochMilli(now).atZone(zone))
        val flags = android.text.format.DateUtils.FORMAT_SHOW_TIME or android.text.format.DateUtils.FORMAT_SHOW_WEEKDAY or android.text.format.DateUtils.FORMAT_ABBREV_WEEKDAY
        val times = runs.joinToString(", ") { android.text.format.DateUtils.formatDateTime(context, it.toInstant().toEpochMilli(), flags) }
        SupportingText(stringResource(R.string.tasks_sheet_next_runs, times, zoneName(zone)))
    }
}

/**
 * [minuteOfDay] as a time in the phone's 12- or 24-hour format ("7:00 AM", "07:00"): the wall-clock time
 * itself, read in UTC, so a day the clocks change can't shift it.
 */
internal fun clockText(context: android.content.Context, minuteOfDay: Int): String =
    android.text.format.DateUtils.formatDateTime(
        context,
        minuteOfDay * MINUTE_MS,
        android.text.format.DateUtils.FORMAT_SHOW_TIME or android.text.format.DateUtils.FORMAT_UTC,
    )

/**
 * "Starting at 07:30" for a new scheduled task, as a row that opens the time picker, and the next three
 * runs in the phone's time zone under it ("Thu 07:30, Fri 07:30, Sat 07:30 · Nepal Time").
 */
@Composable
private fun StartingAt(draft: TaskDraft, zone: java.time.ZoneId, now: Long, onPick: () -> Unit) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val at = draft.firstRunAt
    val runs = nextRuns(at, draft.intervalMinutes, java.time.Instant.ofEpochMilli(now).atZone(zone))
    // In the phone's 12- or 24-hour format, with the weekday for the list.
    fun format(run: java.time.ZonedDateTime, flags: Int) =
        android.text.format.DateUtils.formatDateTime(context, run.toInstant().toEpochMilli(), android.text.format.DateUtils.FORMAT_SHOW_TIME or flags)
    CardGroup {
        ListRow(
            stringResource(R.string.tasks_sheet_start_title),
            subtitle = if (at != null) format(runs.first(), 0) else stringResource(R.string.tasks_sheet_start_now),
            leading = { IconTile(LocusIcons.Clock) },
            trailing = { dev.locus.core.designsystem.RowChevron() },
            onClick = onPick,
        )
    }
    val times = runs.joinToString(", ") { format(it, android.text.format.DateUtils.FORMAT_SHOW_WEEKDAY or android.text.format.DateUtils.FORMAT_ABBREV_WEEKDAY) }
    SupportingText(stringResource(R.string.tasks_sheet_next_runs, times, zoneName(zone)))
}

/** The time zone as people say it ("Nepal Time", "Central European Standard Time"), in the app's language. */
@Composable
private fun zoneName(zone: java.time.ZoneId): String {
    val locale = androidx.compose.ui.platform.LocalConfiguration.current.locales[0]
    return java.util.TimeZone.getTimeZone(zone).getDisplayName(false, java.util.TimeZone.LONG, locale)
}

private const val MINUTE_MS = 60_000L

/** Where the picker starts for a task with no start time yet: the next whole hour. */
internal fun nextWholeHour(now: Long, zone: java.time.ZoneId): Int = (java.time.Instant.ofEpochMilli(now).atZone(zone).hour + 1) % 24 * 60

/** The three run conditions, as WorkManager constraints (docs/design/battery-thermal.md). */
@Composable
private fun ConditionSwitches(conditions: TaskConditions, onChange: (TaskConditions) -> Unit) {
    SwitchRow(
        stringResource(R.string.tasks_sheet_charging_title),
        conditions.requiresCharging,
        { onChange(conditions.copy(requiresCharging = it)) },
        subtitle = stringResource(R.string.tasks_sheet_charging_subtitle),
    )
    GroupDivider()
    SwitchRow(
        stringResource(R.string.tasks_sheet_wifi_title),
        conditions.unmeteredOnly,
        { onChange(conditions.copy(unmeteredOnly = it)) },
        subtitle = stringResource(R.string.tasks_sheet_wifi_subtitle),
    )
    GroupDivider()
    SwitchRow(
        stringResource(R.string.tasks_sheet_battery_title),
        conditions.batteryNotLow,
        { onChange(conditions.copy(batteryNotLow = it)) },
        subtitle = stringResource(R.string.tasks_sheet_battery_subtitle),
    )
}
