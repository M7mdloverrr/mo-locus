package dev.locus.feature.chat.voice

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.scale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.locus.core.agent.ApprovalRequest
import dev.locus.core.designsystem.Emphasis
import dev.locus.core.designsystem.IconSize
import dev.locus.core.designsystem.IconTile
import dev.locus.core.designsystem.Locus
import dev.locus.core.designsystem.LocusCard
import dev.locus.core.designsystem.LocusChip
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.LocusScreen
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.Sizes
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.Tone
import dev.locus.core.designsystem.VoiceOrb
import dev.locus.core.designsystem.VoiceSizes
import androidx.compose.ui.platform.LocalDensity
import dev.locus.core.designsystem.screenContentPadding
import dev.locus.core.model.VoiceSettings
import dev.locus.feature.chat.ChatItem
import dev.locus.feature.chat.ChatUiState
import dev.locus.feature.chat.R
import kotlinx.coroutines.delay

/** What voice mode needs from the chat's state, with voice mode's own words from [words]. Pure, so it's tested. */
internal fun voiceView(state: ChatUiState, words: VoiceWords = VoiceWords()): VoiceAgentView {
    val reply = state.items.lastOrNull { it is ChatItem.Assistant } as ChatItem.Assistant?
    val question = state.pendingQuestion
    return VoiceAgentView(
        running = state.run.running,
        approval = state.pendingApproval,
        question = question?.let { q ->
            var said = q.question.trim()
            q.origin?.let { said = words.fill(words.asks, it.label, said) }
            if (q.options.isNotEmpty()) {
                if (said.lastOrNull() !in SENTENCE_ENDS) said += "."
                val options = if (q.options.size == 1) {
                    q.options.single()
                } else {
                    words.fill(words.listLast, q.options.dropLast(1).reduce { all, next -> words.fill(words.listJoin, all, next) }, q.options.last())
                }
                said = words.fill(words.youCanSay, said, options)
            }
            said
        },
        questionId = question?.callId,
        replyKey = reply?.key,
        replyText = reply?.text,
        activeTool = state.run.activeTool,
        error = state.run.error,
    )
}

/**
 * Full-screen voice mode over a chat (docs/design/voice-mode.md). It talks to this chat's agent through
 * [onSend] and [onAnswer], the same calls the composer and approval card use, so tools, approvals and
 * caching are the chat's own. [blocked] is set when the chat screen needs the user (a send warning, a
 * heat hold). The microphone permission is asked for here, the first time voice mode opens.
 */
@Composable
internal fun VoiceMode(
    state: ChatUiState,
    settings: VoiceSettings,
    onSend: (String) -> Unit,
    onAnswer: (String, Boolean) -> Unit,
    blocked: String?,
    onExit: () -> Unit,
) {
    val context = LocalContext.current
    var granted by remember { mutableStateOf(ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) }
    var asked by rememberSaveable { mutableStateOf(false) }
    var denied by rememberSaveable { mutableStateOf(false) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        granted = ok
        denied = !ok
    }
    LaunchedEffect(Unit) {
        if (!granted && !asked) {
            asked = true
            permission.launch(Manifest.permission.RECORD_AUDIO)
        }
    }
    BackHandler(onBack = onExit)
    // Back from App info, where the user may have allowed it.
    val owner = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(owner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) granted = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        }
        owner.addObserver(observer)
        onDispose { owner.removeObserver(observer) }
    }

    Surface(
        // Swallow touches so the chat underneath can't be tapped through.
        Modifier.fillMaxSize().clickable(interactionSource = remember { MutableInteractionSource() }, indication = null, onClick = {}),
        color = MaterialTheme.colorScheme.background,
    ) {
        if (!granted) {
            MicPermission(denied = denied, onAsk = { permission.launch(Manifest.permission.RECORD_AUDIO) }, onExit = onExit)
        } else {
            VoiceLoop(state, settings, onSend, onAnswer, blocked, onExit)
        }
    }
}

/** The loop itself, once the microphone is allowed. */
@Composable
private fun VoiceLoop(
    state: ChatUiState,
    settings: VoiceSettings,
    onSend: (String) -> Unit,
    onAnswer: (String, Boolean) -> Unit,
    blocked: String?,
    onExit: () -> Unit,
) {
    val context = LocalContext.current.applicationContext
    val words = rememberVoiceWords()
    val language = androidx.compose.ui.platform.LocalResources.current.configuration.locales[0]
    val sendNow = androidx.compose.runtime.rememberUpdatedState(onSend)
    val answerNow = androidx.compose.runtime.rememberUpdatedState(onAnswer)
    val parts = remember {
        var holder: VoiceSession? = null
        val ears = SystemEars(context, words) { holder }
        val mouth = SystemMouth(context, words, language) { holder }
        val focus = VoiceFocus(context) { holder }
        val agent = object : VoiceAgent {
            override fun send(text: String) = sendNow.value(text)
            override fun answer(callId: String, approved: Boolean) = answerNow.value(callId, approved)
        }
        val session = VoiceSession(ears, mouth, agent, System::currentTimeMillis, settings, words)
        holder = session
        VoiceParts(session, ears, mouth, focus)
    }
    val session = parts.session
    // Settings can change while it's open (they're read live).
    LaunchedEffect(settings) {
        session.settings = settings
        parts.mouth.rate = settings.rate
    }
    LaunchedEffect(voiceView(state, words)) { session.onAgent(voiceView(state, words)) }
    DisposableEffect(parts) {
        session.onAgent(voiceView(state, words))
        parts.mouth.rate = settings.rate
        session.start()
        parts.focus.request()
        onDispose {
            session.end()
            parts.ears.destroy()
            parts.mouth.shutdown()
            parts.focus.abandon()
        }
    }
    // About once a second: lets a finished run whose reply never showed move on.
    LaunchedEffect(session) { while (true) { delay(1_000); session.tick() } }
    LaunchedEffect(blocked) { blocked?.let(session::needsScreen) }
    // No microphone in the background: leaving the screen pauses it.
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_STOP) session.backgrounded() }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    val phase by session.phase.collectAsStateWithLifecycle()
    val level by session.level.collectAsStateWithLifecycle()
    val engine by parts.ears.engine.collectAsStateWithLifecycle()
    LaunchedEffect(phase) { if (phase == VoicePhase.Ended) onExit() }

    VoiceScreen(
        phase = phase,
        level = level,
        engine = engine,
        approval = state.pendingApproval,
        onTap = session::tap,
        onAnswer = onAnswer,
        onExit = { session.end() },
    )
}

private class VoiceParts(val session: VoiceSession, val ears: SystemEars, val mouth: SystemMouth, val focus: VoiceFocus)

/** Voice mode's one screen: what it's doing, the big circle to tap, an approval to answer, and Exit. */
@Composable
internal fun VoiceScreen(
    phase: VoicePhase,
    level: Float,
    engine: VoiceEngine,
    approval: ApprovalRequest?,
    onTap: () -> Unit,
    onAnswer: (String, Boolean) -> Unit,
    onExit: () -> Unit,
) {
    // At a large font the screen scrolls, and with an approval waiting the orb shrinks so the card and its
    // buttons fit; otherwise the orb would be squeezed into a pill and the buttons pushed off.
    val large = LocalDensity.current.fontScale > LARGE_FONT
    LocusScreen(title = stringResource(R.string.chat_voice_title), subtitle = engine.label, onBack = onExit) { bars ->
        Column(
            Modifier.fillMaxSize()
                .then(if (large) Modifier.verticalScroll(rememberScrollState()) else Modifier)
                .padding(screenContentPadding(bars).withoutBottomGap()),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            // The microphone indicator: only while Locus is actually listening.
            val listening = phase is VoicePhase.Listening
            Box(Modifier.height(VoiceSizes.indicatorRow), contentAlignment = Alignment.Center) {
                if (listening) LocusChip(stringResource(R.string.chat_voice_mic_on), tone = Tone.Critical, icon = LocusIcons.Mic)
            }
            Column(
                (if (large) Modifier.padding(vertical = Spacing.md) else Modifier.weight(1f)).fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                Orb(phase, level, onTap, size = if (large && approval != null) VoiceSizes.orbCompact else VoiceSizes.orb)
                Spacer(Modifier.height(Spacing.xl))
                Text(
                    phaseTitle(phase),
                    style = LocusType.screenTitle,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                )
                val detail = phaseDetail(phase)
                if (detail.isNotBlank()) {
                    SupportingText(
                        detail,
                        Modifier.padding(top = Spacing.sm).heightIn(max = VoiceSizes.detail).verticalScroll(rememberScrollState()),
                        style = LocusType.body,
                        textAlign = TextAlign.Center,
                    )
                }
                if (phase is VoicePhase.Failed) FailureActions(phase.fix, onTap, onExit)
            }
            if (approval != null) VoiceApprovalCard(approval, phase, onAnswer)
            SupportingText(
                stringResource(R.string.chat_voice_note, engine.note),
                Modifier.fillMaxWidth().padding(top = Spacing.lg),
                textAlign = TextAlign.Center,
            )
            Button(
                onClick = onExit,
                modifier = Modifier.fillMaxWidth().padding(vertical = Spacing.lg).height(Sizes.row),
                colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.surfaceVariant, contentColor = MaterialTheme.colorScheme.onSurface),
            ) {
                Icon(LocusIcons.Stop, contentDescription = null, modifier = Modifier.size(IconSize.medium))
                Spacer(Modifier.width(Spacing.sm))
                Text(stringResource(R.string.chat_voice_end), style = LocusType.cardTitle)
            }
        }
    }
}

/** The screen inset without its extra gap above the navigation bar: the End button sits on it. */
@Composable
private fun PaddingValues.withoutBottomGap(): PaddingValues {
    val direction = LocalLayoutDirection.current
    return PaddingValues(
        start = calculateStartPadding(direction),
        end = calculateEndPadding(direction),
        top = calculateTopPadding(),
        bottom = calculateBottomPadding() - Spacing.xxl,
    )
}

/** What to do about a failure: the fix it names first, and trying again. */
@Composable
private fun FailureActions(fix: VoiceFix, onRetry: () -> Unit, onExit: () -> Unit) {
    val context = LocalContext.current
    Row(Modifier.padding(top = Spacing.lg), horizontalArrangement = Arrangement.spacedBy(Spacing.sm), verticalAlignment = Alignment.CenterVertically) {
        when (fix) {
            VoiceFix.RETRY -> Button(onClick = onRetry) { Text(stringResource(R.string.chat_voice_try_again)) }
            VoiceFix.MIC_PERMISSION -> {
                Button(onClick = { openAppSettings(context) }) { Text(stringResource(R.string.chat_voice_allow_settings)) }
                TextButton(onClick = onRetry) { Text(stringResource(R.string.chat_voice_try_again)) }
            }
            VoiceFix.SPEECH_SETTINGS -> {
                Button(onClick = {
                    runCatching { context.startActivity(Intent(Settings.ACTION_VOICE_INPUT_SETTINGS)) }
                        .onFailure { runCatching { context.startActivity(Intent(Settings.ACTION_SETTINGS)) } }
                }) { Text(stringResource(R.string.chat_voice_speech_settings)) }
                TextButton(onClick = onRetry) { Text(stringResource(R.string.chat_voice_try_again)) }
            }
            VoiceFix.CHAT -> {
                Button(onClick = onExit) { Text(stringResource(R.string.chat_voice_back)) }
                TextButton(onClick = onRetry) { Text(stringResource(R.string.chat_voice_try_again)) }
            }
        }
    }
}

private fun openAppSettings(context: android.content.Context) {
    runCatching { context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null))) }
}

/** The big circle: grows with the voice while listening, breathes while working or talking. Tap: talk, interrupt or finish. */
@Composable
private fun Orb(phase: VoicePhase, level: Float, onTap: () -> Unit, size: androidx.compose.ui.unit.Dp = VoiceSizes.orb) {
    val listening = phase is VoicePhase.Listening
    val breathing = phase is VoicePhase.Working || phase is VoicePhase.Speaking
    val pulse = rememberInfiniteTransition(label = "orb").animateFloat(1f, 1.08f, infiniteRepeatable(tween(900), RepeatMode.Reverse), label = "pulse")
    val voice by animateFloatAsState(if (listening) 1f + level * 0.35f else 1f, tween(90), label = "level")
    val scale = when {
        listening -> voice
        breathing -> pulse.value
        else -> 1f
    }
    val color = when (phase) {
        is VoicePhase.Listening -> MaterialTheme.colorScheme.primary
        is VoicePhase.Speaking -> Locus.colors.live
        is VoicePhase.TapApproval -> Locus.colors.caution
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    VoiceOrb(
        color = color,
        icon = when (phase) {
            is VoicePhase.Speaking -> LocusIcons.Speaker
            is VoicePhase.Working -> LocusIcons.Activity
            else -> LocusIcons.Mic
        },
        contentDescription = tapLabel(phase),
        onTap = onTap,
        scale = scale,
        size = size,
    )
}

/** The approval waiting: allow or deny by tap always; by voice only when [VoiceApprovals] allows it, and why not otherwise. */
@Composable
private fun VoiceApprovalCard(request: ApprovalRequest, phase: VoicePhase, onAnswer: (String, Boolean) -> Unit) {
    val reason = VoiceApprovals.tapReason(request, rememberVoiceWords())
    val caution = Locus.colors.caution
    LocusCard(Modifier.fillMaxWidth(), outline = caution.copy(alpha = Emphasis.toneOutline)) {
        Text(request.origin?.let { stringResource(R.string.chat_voice_wants_to, it.label) } ?: stringResource(R.string.chat_voice_allow_this), style = LocusType.cardTitle)
        SupportingText(dev.locus.core.designsystem.localizedApprovalSummary(request.summary, request.summaryText, request.reasonTexts), style = LocusType.rowSupporting, maxLines = 3)
        // A memory change is answered by tap only, after a look at what it saves: the whole note, scrolling in place.
        request.preview?.memory?.let { change ->
            Column(Modifier.heightIn(max = Sizes.inlineScroll).verticalScroll(rememberScrollState())) { dev.locus.core.ui.MemoryChangeRows(change) }
        }
        Text(
            when {
                reason != null -> stringResource(R.string.chat_voice_cannot_answer, reason)
                (phase as? VoicePhase.TapApproval) != null -> stringResource(R.string.chat_voice_unclear)
                else -> stringResource(R.string.chat_voice_say)
            },
            style = LocusType.supporting,
            color = if (reason != null) caution else MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = Spacing.xs),
        )
        Row(Modifier.fillMaxWidth().padding(top = Spacing.sm), horizontalArrangement = Arrangement.End) {
            OutlinedButton(onClick = { onAnswer(request.callId, false) }) { Text(stringResource(R.string.chat_voice_deny)) }
            Button(onClick = { onAnswer(request.callId, true) }, modifier = Modifier.padding(start = Spacing.sm)) { Text(stringResource(R.string.chat_voice_allow)) }
        }
    }
}

/** Before the microphone is allowed: why it's needed, and how to allow it. */
@Composable
private fun MicPermission(denied: Boolean, onAsk: () -> Unit, onExit: () -> Unit) {
    val context = LocalContext.current
    LocusScreen(title = stringResource(R.string.chat_voice_title), onBack = onExit) { bars ->
    Column(
        Modifier.fillMaxSize().padding(screenContentPadding(bars)).padding(horizontal = Spacing.sm),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        IconTile(LocusIcons.Mic, size = IconSize.hero, tint = MaterialTheme.colorScheme.primary)
        Spacer(Modifier.height(Spacing.lg))
        Text(stringResource(R.string.chat_voice_needs_mic), Modifier.semantics { heading() }, style = LocusType.stateTitle, textAlign = TextAlign.Center)
        SupportingText(
            stringResource(R.string.chat_voice_privacy),
            Modifier.padding(top = Spacing.sm),
            style = LocusType.rowSupporting,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(Spacing.xl))
        Button(onClick = {
            // Asked and refused: Android won't ask again, so open Locus's app settings.
            if (denied) openAppSettings(context) else onAsk()
        }) { Text(stringResource(if (denied) R.string.chat_voice_allow_settings else R.string.chat_voice_allow_mic)) }
        TextButton(onClick = onExit) { Text(stringResource(R.string.chat_voice_not_now)) }
    }
    }
}

@Composable
internal fun phaseTitle(phase: VoicePhase): String = when (phase) {
    is VoicePhase.Idle -> phase.hint
    is VoicePhase.Listening -> when (phase.purpose) {
        ListenFor.MESSAGE -> stringResource(R.string.chat_voice_listening)
        ListenFor.APPROVAL -> stringResource(R.string.chat_voice_allow_or_deny)
        ListenFor.CONFIRM -> stringResource(R.string.chat_voice_say_confirm)
    }
    is VoicePhase.Working -> phase.status + "…"
    is VoicePhase.Speaking -> when (phase.kind) {
        SpeechKind.REPLY -> stringResource(R.string.chat_voice_speaking)
        SpeechKind.STATUS, SpeechKind.NOTICE -> stringResource(R.string.chat_voice_locus)
        SpeechKind.PROMPT -> stringResource(R.string.chat_voice_locus_asks)
    }
    is VoicePhase.TapApproval -> stringResource(R.string.chat_voice_tap_answer)
    is VoicePhase.Paused -> stringResource(R.string.chat_voice_paused)
    is VoicePhase.Failed -> stringResource(R.string.chat_voice_stopped)
    VoicePhase.Ended -> stringResource(R.string.chat_voice_ended)
}

@Composable
internal fun phaseDetail(phase: VoicePhase): String = when (phase) {
    is VoicePhase.Listening -> phase.partial
    is VoicePhase.Speaking -> phase.text
    is VoicePhase.Working -> stringResource(R.string.chat_voice_working_hint)
    is VoicePhase.TapApproval -> phase.reason
    is VoicePhase.Paused -> phase.reason
    is VoicePhase.Failed -> phase.message
    is VoicePhase.Idle, VoicePhase.Ended -> ""
}

@Composable
private fun tapLabel(phase: VoicePhase): String = when (phase) {
    is VoicePhase.Speaking -> stringResource(R.string.chat_voice_tap_stop)
    is VoicePhase.Listening -> stringResource(R.string.chat_voice_tap_done)
    is VoicePhase.Paused -> stringResource(R.string.chat_voice_tap_go_on)
    is VoicePhase.Failed -> stringResource(R.string.chat_voice_try_again)
    else -> stringResource(R.string.chat_voice_tap_talk)
}

/** Voice mode's own words in the app's language; the composition's resources follow a language change. */
@Composable
private fun rememberVoiceWords(): VoiceWords {
    val resources = androidx.compose.ui.platform.LocalResources.current
    return remember(resources) { voiceWords(resources) }
}

/** Where a question already ends a sentence, so "You can say…" needs no full stop before it. */
private val SENTENCE_ENDS = setOf('.', '?', '!', '。', '？', '！')

/** From this font scale the voice screen scrolls and shrinks its orb for an approval. */
private const val LARGE_FONT = 1.3f
