package dev.locus.feature.chat

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import dev.locus.core.designsystem.ChatGlyphs
import dev.locus.core.designsystem.ComposerSizes
import dev.locus.core.designsystem.Emphasis
import dev.locus.core.designsystem.IconSize
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.ProviderBadge
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.labelRes
import dev.locus.core.model.ChatMode
import dev.locus.core.model.Part

/** What waits to go with the message, above the text box: the element picked in the browser, then the attachments. */
@Composable
internal fun ComposerPending(attachments: List<Part.Attachment>, picked: String?, actions: ComposerActions) {
    if (attachments.isNotEmpty() || picked != null) {
        Row(
            Modifier.horizontalScroll(rememberScrollState()).padding(start = Spacing.md, end = Spacing.md, top = Spacing.md),
            horizontalArrangement = Arrangement.spacedBy(Spacing.sm),
        ) {
            picked?.let { ComposerPick(it, onRemove = actions.onRemovePick) }
            attachments.forEach { a -> ComposerAttachment(a, onRemove = { actions.onRemoveAttachment(a) }) }
        }
    }
}

/** The `/` list ([SlashSuggestions]) while the box holds a `/` query ([slash]) and saved prompts are offered. */
@Composable
internal fun ComposerSlash(slash: String?, prompts: ComposerPrompts?, text: String, onTextChange: (String) -> Unit, showBtw: Boolean) {
    if (slash != null && prompts != null) {
        SlashSuggestions(
            query = slash,
            prompts = prompts.list,
            showBtw = showBtw,
            onPick = { p -> prompts.pick(p, text, true) },
            onBtw = { onTextChange("/btw ") },
            onOpenPicker = { prompts.open("") },
        )
    }
}

/**
 * The text box, with the panel toggles beside it so it never runs under them. They give way while there
 * is text (the field needs the room) and come back once it's empty.
 */
@Composable
internal fun ComposerFieldRow(
    text: String,
    onTextChange: (String) -> Unit,
    flags: ComposerFlags,
    placeholder: ComposerPlaceholder,
    onSend: () -> Unit,
    focus: FocusRequester,
    panels: List<ComposerPanel>,
) {
    Row(verticalAlignment = Alignment.Top) {
        // Text set from outside (a picked prompt, a suggestion, dictation) puts the cursor at its end;
        // typing keeps it where it is.
        var field by remember { mutableStateOf(TextFieldValue(text, TextRange(text.length))) }
        val shown = if (field.text == text) field else TextFieldValue(text, TextRange(text.length))
        BasicTextField(
            value = shown,
            onValueChange = { field = it; if (it.text != text) onTextChange(it.text) },
            enabled = flags.enabled,
            maxLines = 6,
            textStyle = LocusType.body.copy(color = MaterialTheme.colorScheme.onSurface),
            cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
            keyboardOptions = if (flags.imeSend) KeyboardOptions(imeAction = ImeAction.Send) else KeyboardOptions.Default,
            keyboardActions = if (flags.imeSend) KeyboardActions(onSend = { if (flags.canSend) onSend() }) else KeyboardActions.Default,
            // The tag lets instrumentation tests type into the composer (app/src/androidTest).
            modifier = Modifier.weight(1f).heightIn(min = ComposerSizes.field).padding(start = Spacing.lg, end = Spacing.lg, top = Spacing.md, bottom = Spacing.xs).testTag(COMPOSER_TAG)
                .focusRequester(focus),
            decorationBox = { inner ->
                if (text.isEmpty()) {
                    SupportingText(
                        composerPlaceholder(LocalResources.current, flags.asking, flags.answering, flags.running, placeholder.planMode, idle = placeholder.idle),
                        style = LocusType.body,
                    )
                }
                inner()
            },
        )
        AnimatedVisibility(
            visible = panels.isNotEmpty() && text.isEmpty(),
            enter = fadeIn() + expandHorizontally(expandFrom = Alignment.Start),
            exit = fadeOut() + shrinkHorizontally(shrinkTowards = Alignment.Start),
        ) {
            Row(Modifier.padding(end = Spacing.sm)) {
                panels.forEach { p ->
                    BarButton(p.icon, p.label, onClick = p.onToggle, active = p.open, state = stringResource(if (p.open) R.string.chat_composer_panel_open else R.string.chat_composer_panel_closed), live = p.live)
                }
            }
        }
    }
}

/** What the empty box says when nothing else applies ([composerPlaceholder]): the caller's text, or plan mode's. */
internal class ComposerPlaceholder(val idle: String, val planMode: Boolean)

/** What the bar's right end does: send, stop the task, or dictate ([onListen]). */
internal class ComposerSendActions(val onSend: () -> Unit, val onStop: () -> Unit, val onListen: () -> Unit, val onVoiceMode: (() -> Unit)?)

/** The slim row under the text box: `+` and the controls (scrolling sideways), then send, stop or the mic. */
@Composable
internal fun ComposerControlRow(
    settings: ComposerSettings,
    actions: ComposerActions,
    flags: ComposerFlags,
    onSheet: (ControlSheet?) -> Unit,
    onAsideChange: ((Boolean) -> Unit)?,
    send: ComposerSendActions,
) {
    Row(
        Modifier.fillMaxWidth().padding(start = Spacing.xs, end = Spacing.sm, bottom = Spacing.sm),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            Modifier.weight(1f).horizontalScroll(rememberScrollState()),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            BarButton(LocusIcons.Add, stringResource(R.string.chat_composer_more), enabled = flags.controlsEnabled, onClick = { onSheet(ControlSheet.More) })
            AsidePill(flags, onAsideChange)
            ComposerStatePills(settings.controls, temporaryOffered = actions.setTemporary != null, flags, onSheet)
            ComposerModelPills(settings, flags, onSheet)
            ComposerToolsButton(settings.controls, flags, onSheet)
        }
        Box(Modifier.padding(start = Spacing.xs)) {
            ComposerSendAction(flags, send)
        }
    }
}

/**
 * Side questions (`/btw`) without typing the command: offered while the task runs, and shown while on.
 * Unlike the other controls it works mid-task, since it never touches the task.
 */
@Composable
private fun AsidePill(flags: ComposerFlags, onAsideChange: ((Boolean) -> Unit)?) {
    val aside = flags.aside
    if (onAsideChange != null && (flags.running || aside)) {
        BarPill(
            label = stringResource(R.string.chat_composer_aside),
            icon = LocusIcons.Chats,
            active = aside,
            enabled = flags.enabled,
            description = stringResource(R.string.chat_composer_aside_description),
            state = stringResource(if (aside) R.string.chat_composer_on else R.string.chat_composer_off),
            onClickLabel = stringResource(if (aside) R.string.chat_composer_aside_to_task else R.string.chat_composer_aside_ask),
            onClick = { onAsideChange(!aside) },
        )
    }
}

/** The chat mode, temporary, plan and compare pills, each while it differs from the default. */
@Composable
private fun ComposerStatePills(controls: ChatControls, temporaryOffered: Boolean, flags: ComposerFlags, onSheet: (ControlSheet?) -> Unit) {
    val controlsEnabled = flags.controlsEnabled
    // Chat mode and plan mode are set in the + sheet; first in the bar, so they stay in view on
    // narrow phones, while they differ from the default. Each opens where it's changed.
    if (controls.mode != ChatMode.FULL) {
        BarPill(
            label = stringResource(controls.mode.labelRes),
            icon = LocusIcons.Shield,
            active = true,
            enabled = controlsEnabled,
            description = stringResource(R.string.chat_composer_mode),
            state = stringResource(controls.mode.labelRes),
            onClickLabel = stringResource(R.string.chat_composer_mode_change),
            onClick = { onSheet(ControlSheet.Mode) },
        )
    }
    // Home: the chat the ask bar starts will be temporary. In a chat, the header says so instead.
    if (controls.temporary && temporaryOffered) {
        BarPill(
            label = stringResource(R.string.chat_temporary_marker),
            icon = LocusIcons.EyeOff,
            active = true,
            enabled = controlsEnabled,
            description = stringResource(R.string.chat_temporary_description),
            state = stringResource(R.string.chat_composer_on),
            onClickLabel = stringResource(R.string.chat_composer_temporary_about),
            onClick = { onSheet(ControlSheet.Temporary) },
        )
    }
    if (controls.planMode) {
        BarPill(
            label = stringResource(R.string.chat_composer_plan),
            icon = LocusIcons.Note,
            active = true,
            enabled = controlsEnabled,
            description = stringResource(R.string.chat_composer_plan_mode),
            state = stringResource(R.string.chat_composer_on),
            onClickLabel = stringResource(R.string.chat_composer_plan_change),
            onClick = { onSheet(ControlSheet.More) },
        )
    }
    // Compare models: the second model the next message also goes to, until it's sent.
    controls.compare?.let { cmp ->
        BarPill(
            label = stringResource(R.string.chat_compare_pill, modelLabel(cmp.ref)).takeUnless { flags.running },
            icon = LocusIcons.Layers,
            active = true,
            enabled = controlsEnabled,
            description = stringResource(R.string.chat_compare_pill_description, cmp.label),
            state = stringResource(R.string.chat_composer_on),
            onClickLabel = stringResource(R.string.chat_compare_pill_change),
            onClick = { onSheet(ControlSheet.Compare) },
        )
    }
}

/** The model as logo + short name, and thinking where the provider has it. */
@Composable
private fun ComposerModelPills(settings: ComposerSettings, flags: ComposerFlags, onSheet: (ControlSheet?) -> Unit) {
    val controls = settings.controls
    val provider = settings.provider ?: return
    BarPill(
        // While a task runs the Aside pill and Stop take the row: the model shows as its badge
        // alone (named for TalkBack) rather than a name cut off at the edge.
        label = composerModelName(controls, provider).takeUnless { flags.running },
        active = controls.modelOverridden,
        enabled = flags.controlsEnabled && settings.providers.isNotEmpty(),
        description = stringResource(R.string.chat_composer_model, composerModelName(controls, provider)),
        onClickLabel = stringResource(R.string.chat_composer_model_change),
        onClick = { onSheet(ControlSheet.Model) },
        leading = { ProviderBadge(provider.name, provider.baseUrl, provider.onDevice, size = IconSize.medium, model = controls.model) },
    )
    if (provider.supportsEffort) {
        BarPill(
            label = stringResource(controls.effort.labelRes).takeIf { controls.effortOverridden },
            icon = ChatGlyphs.Thought,
            active = controls.effortOverridden,
            enabled = flags.controlsEnabled,
            description = stringResource(R.string.chat_composer_thinking, stringResource(controls.effort.labelRes)),
            onClickLabel = stringResource(R.string.chat_composer_thinking_change),
            onClick = { onSheet(ControlSheet.Effort) },
        )
    }
}

/** Tools: tinted with a count while some are off, or when the chat has none. */
@Composable
private fun ComposerToolsButton(controls: ChatControls, flags: ComposerFlags, onSheet: (ControlSheet?) -> Unit) {
    BarButton(
        LocusIcons.Tool,
        stringResource(R.string.chat_composer_tools),
        enabled = flags.controlsEnabled,
        active = controls.chatOnly || controls.disabledCount > 0,
        badge = controls.disabledCount.takeIf { it > 0 && !controls.chatOnly },
        state = when {
            controls.chatOnly -> stringResource(R.string.chat_composer_tools_none)
            controls.disabledCount > 0 -> pluralStringResource(R.plurals.chat_composer_tools_off, controls.disabledCount, controls.disabledCount)
            else -> stringResource(R.string.chat_composer_tools_all)
        },
        onClick = { onSheet(ControlSheet.Tools) },
    )
}

/** Stop while the task runs and nothing is typed, the mic while the box is empty, else Send (queue, answer or aside). */
@Composable
private fun ComposerSendAction(flags: ComposerFlags, send: ComposerSendActions) {
    val canSend = flags.canSend
    when {
        flags.running && !canSend -> RoundAction(LocusIcons.Stop, stringResource(R.string.chat_composer_stop), MaterialTheme.colorScheme.onSurface, MaterialTheme.colorScheme.surface, onClick = send.onStop)
        !canSend && flags.canListen && flags.enabled -> BarButton(
            LocusIcons.Mic, stringResource(R.string.chat_composer_speak), onLongClick = send.onVoiceMode,
            longClickLabel = stringResource(R.string.chat_composer_voice_mode), onClick = send.onListen,
        )
        else -> RoundAction(
            LocusIcons.Send,
            stringResource(
                when {
                    flags.asking -> R.string.chat_composer_send_aside
                    flags.running && !flags.answering -> R.string.chat_composer_send_tell
                    else -> R.string.chat_composer_send
                },
            ),
            if (canSend) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface.copy(alpha = Emphasis.subtleFill),
            if (canSend) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurface.copy(alpha = Emphasis.disabled),
            enabled = canSend,
            onClick = send.onSend,
        )
    }
}
