package dev.locus.feature.chat

import dev.locus.core.ui.providerName
import androidx.compose.animation.AnimatedVisibility
import android.content.res.Resources
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import dev.locus.core.agent.SentBlock
import dev.locus.core.agent.SentMessage
import dev.locus.core.agent.SentTool
import dev.locus.core.agent.SentView
import dev.locus.core.designsystem.CodeSurface
import dev.locus.core.designsystem.IconSize
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.KeyValueRow
import dev.locus.core.designsystem.LocusSheet
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.MonoCaption
import dev.locus.core.designsystem.SectionLabel
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.cardSegment
import dev.locus.core.designsystem.compactCount
import dev.locus.core.model.ApiFormat
import dev.locus.core.model.ModelNames
import kotlinx.coroutines.launch

/** The "What was sent" sheet's state. */
sealed interface SentState {
    data object Loading : SentState

    /** Nothing kept for that reply: older than the last few requests, or from before the app started. */
    data object Missing : SentState

    data class Ready(val view: SentView) : SentState
}

/**
 * What Locus sent for one model request: the request settings, system prompt, tools and messages,
 * scrubbed of secrets and attachment bytes. Long content is a lazy list, in chunks.
 */
@Composable
internal fun WhatWasSentSheet(state: SentState, onDismiss: () -> Unit) {
    when (state) {
        SentState.Loading -> LocusSheet(title = stringResource(R.string.chat_sent_title), onDismiss = onDismiss) {
            SupportingText(stringResource(R.string.chat_sent_loading), style = LocusType.rowSupporting)
        }
        SentState.Missing -> LocusSheet(title = stringResource(R.string.chat_sent_title), onDismiss = onDismiss) {
            SupportingText(
                pluralStringResource(R.plurals.chat_sent_missing, dev.locus.core.agent.SentRequestLog.PER_CHAT, dev.locus.core.agent.SentRequestLog.PER_CHAT),
                style = LocusType.rowSupporting,
            )
        }
        is SentState.Ready -> SentContent(state.view, onDismiss)
    }
}

@Composable
private fun SentContent(view: SentView, onDismiss: () -> Unit) {
    val clipboard = androidx.compose.ui.platform.LocalClipboard.current
    val scope = rememberCoroutineScope()
    var copied by remember { mutableStateOf(false) }
    val resources = LocalResources.current
    val request = remember(view, resources) { requestRows(resources, view) }
    val systemChunks = remember(view) { SentView.chunks(view.system) }
    LocusSheet(
        title = stringResource(R.string.chat_sent_title),
        subtitle = "${providerName(view.provider)} · ${ModelNames.short(view.model)}",
        onDismiss = onDismiss,
        action = stringResource(if (copied) R.string.chat_sent_copied else if (view.onDevice) R.string.chat_sent_copy_text else R.string.chat_sent_copy_json),
        onAction = {
            scope.launch {
                clipboard.setClipEntry(androidx.compose.ui.platform.ClipEntry(android.content.ClipData.newPlainText(resources.getString(R.string.chat_clip_request), view.json)))
                copied = true
            }
        },
        scrollable = false,
    ) {
        LazyColumn(Modifier.fillMaxWidth(), contentPadding = PaddingValues(bottom = Spacing.xxl)) {
            item(key = "note") {
                SupportingText(
                    if (view.onDevice) {
                        stringResource(R.string.chat_sent_note_on_device)
                    } else {
                        stringResource(R.string.chat_sent_note_hosted, formatLabel(resources, view.format, view.model))
                    },
                )
            }

            item(key = "request-label") { Label(stringResource(R.string.chat_sent_request), view.reportedInputTokens?.let { stringResource(R.string.chat_sent_tokens_reported, compactCount(it.toLong())) }) }
            itemsIndexed(request, key = { i, _ -> "request-$i" }) { i, (label, value) ->
                // Long keys ("output_config.effort") go over their value rather than break mid-word.
                KeyValueRow(
                    label,
                    value,
                    Modifier.cardSegment(i, request.size).padding(horizontal = Spacing.lg, vertical = Spacing.xs),
                    mono = true,
                    dense = true,
                    valueMaxLines = 4,
                )
            }

            item(key = "system-label") { Label(stringResource(R.string.chat_sent_system), estimate(view.estimate.system)) }
            if (view.system.isBlank()) {
                item(key = "system-empty") { Quiet(stringResource(R.string.chat_sent_none)) }
            } else {
                itemsIndexed(systemChunks, key = { i, _ -> "system-$i" }) { i, chunk ->
                    SelectionContainer {
                        Text(
                            chunk.trimEnd('\n'),
                            Modifier.cardSegment(i, systemChunks.size).padding(horizontal = Spacing.lg, vertical = Spacing.sm),
                            style = LocusType.supporting,
                        )
                    }
                }
            }

            item(key = "tools-label") { Label(stringResource(R.string.chat_sent_tools, view.tools.size), estimate(view.estimate.tools)) }
            if (view.tools.isEmpty()) item(key = "tools-empty") { Quiet(stringResource(R.string.chat_sent_none)) }
            itemsIndexed(view.tools, key = { i, t -> "tool-$i-${t.name}" }) { i, tool ->
                ToolRow(tool, Modifier.cardSegment(i, view.tools.size))
            }

            item(key = "messages-label") { Label(stringResource(R.string.chat_sent_messages, view.messages.size), estimate(view.estimate.messages)) }
            itemsIndexed(view.messages, key = { i, _ -> "message-$i" }) { i, message ->
                MessageRow(message, Modifier.cardSegment(i, view.messages.size))
            }
        }
    }
}

@Composable
private fun Label(text: String, trailing: String?) {
    SectionLabel(if (trailing != null) "$text · $trailing" else text)
}

@Composable
private fun Quiet(text: String) {
    SupportingText(text, modifier = Modifier.padding(horizontal = Spacing.xs), style = LocusType.rowSupporting)
}

@Composable
private fun ToolRow(tool: SentTool, modifier: Modifier) {
    var open by rememberSaveable(tool.name) { mutableStateOf(false) }
    Column(modifier.clickable(onClickLabel = stringResource(if (open) R.string.chat_sent_hide_schema else R.string.chat_sent_show_schema)) { open = !open }.padding(horizontal = Spacing.lg, vertical = Spacing.sm)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(tool.name, Modifier.weight(1f), style = MonoCaption.copy(fontSize = LocusType.rowSupporting.fontSize), maxLines = 1, overflow = TextOverflow.Ellipsis)
            Chevron(open)
        }
        SupportingText(tool.description, maxLines = if (open) Int.MAX_VALUE else 2)
        AnimatedVisibility(open) { Code(SentView.capped(tool.schema, SentView.MAX_BLOCK_CHARS), Modifier.padding(top = Spacing.xs)) }
    }
}

@Composable
private fun MessageRow(message: SentMessage, modifier: Modifier) {
    Column(modifier.padding(horizontal = Spacing.lg, vertical = Spacing.sm), verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
        Text(message.role, style = MonoCaption, color = MaterialTheme.colorScheme.primary)
        message.blocks.forEachIndexed { i, block ->
            when (block) {
                is SentBlock.Text -> if (block.text.isNotEmpty()) SelectionContainer {
                    Text(SentView.capped(block.text, SentView.MAX_BLOCK_CHARS), style = LocusType.rowSupporting)
                }
                is SentBlock.Attachment -> SupportingText(block.label.take(300), style = LocusType.mono)
                is SentBlock.ToolCall -> Collapsible("$i-call", stringResource(R.string.chat_sent_tool_call, block.name), block.arguments)
                is SentBlock.ToolResult -> Collapsible(
                    "$i-result",
                    stringResource(if (block.isError) R.string.chat_sent_tool_result_error else R.string.chat_sent_tool_result, compactCount(block.content.length.toLong())),
                    block.content,
                )
                is SentBlock.Other -> Collapsible("$i-other", block.type, block.json)
            }
        }
    }
}

/** A tool call, result or provider block: one line until tapped. */
@Composable
private fun Collapsible(key: String, title: String, body: String) {
    var open by rememberSaveable(key) { mutableStateOf(false) }
    Column {
        Row(
            Modifier.fillMaxWidth().clip(MaterialTheme.shapes.small).clickable { open = !open }.padding(vertical = Spacing.xs),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            SupportingText(title, Modifier.weight(1f), style = LocusType.mono, maxLines = 1)
            Chevron(open)
        }
        AnimatedVisibility(open) { Code(SentView.capped(body, SentView.MAX_BLOCK_CHARS)) }
    }
}

@Composable
private fun Chevron(open: Boolean) {
    Icon(
        LocusIcons.ChevronRight,
        contentDescription = null,
        modifier = Modifier.size(IconSize.small).rotate(if (open) 90f else 0f),
        tint = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun Code(text: String, modifier: Modifier = Modifier) {
    SelectionContainer {
        CodeSurface(modifier.fillMaxWidth()) {
            Text(text, Modifier.padding(Spacing.sm), style = LocusType.code)
        }
    }
}

@Composable
private fun estimate(tokens: Int): String? = if (tokens <= 0) null else stringResource(R.string.chat_sent_estimate, compactCount(tokens.toLong()))

/** The API a request used, by its own name (the names aren't translated). */
private fun formatLabel(resources: Resources, format: ApiFormat, model: String) = when (format) {
    ApiFormat.ANTHROPIC_MESSAGES -> "Anthropic Messages"
    ApiFormat.OPENAI_CHAT -> "Chat Completions"
    ApiFormat.OPENAI_RESPONSES -> "Responses"
    ApiFormat.CHATGPT -> resources.getString(R.string.chat_sent_format_chatgpt)
    ApiFormat.ON_DEVICE -> if (dev.locus.core.model.isGgufModel(model)) "llama.cpp (GGUF)" else "LiteRT-LM"
}

/** The request card's rows: who it went to, then every setting sent besides the content. */
internal fun requestRows(resources: Resources, view: SentView): List<Pair<String, String>> = buildList {
    add(resources.getString(R.string.chat_sent_row_provider) to resources.providerName(view.provider))
    // The model by name; its exact id (what the request body carries) too when that reads differently.
    add(resources.getString(R.string.chat_sent_row_model) to ModelNames.short(view.model))
    ModelNames.idIfDifferent(view.model)?.let { add(resources.getString(R.string.chat_sent_row_model_id) to it) }
    add(resources.getString(R.string.chat_sent_row_endpoint) to (view.host ?: resources.getString(R.string.chat_sent_on_this_phone)))
    add(resources.getString(R.string.chat_sent_row_format) to formatLabel(resources, view.format, view.model))
    // The settings are the request's own parameter names (temperature, max_tokens…), as sent.
    view.params.filter { it.first != "model" }.forEach { (k, v) -> add(k to v.take(400)) }
    view.reportedInputTokens?.let { add(resources.getString(R.string.chat_sent_row_prompt_tokens) to resources.getQuantityString(R.plurals.chat_sent_reported, it, it)) }
    // Old tool results this request sent as a short note, past a cold-cache gap (docs/design/cold-cache-clearing.md).
    view.cleared?.let { c ->
        add(resources.getString(R.string.chat_sent_row_cleared) to resources.getQuantityString(R.plurals.chat_sent_cleared, c.count, c.count, compactCount(resources, c.tokens.toLong())))
    }
    // Warm or cold, hit share and writes, from the reply's usage (docs/design/cost.md; core/agent's words).
    view.cache?.let { add(resources.getString(R.string.chat_sent_row_cache) to it) }
}
