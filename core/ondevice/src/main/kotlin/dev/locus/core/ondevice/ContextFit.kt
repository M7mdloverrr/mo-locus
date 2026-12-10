package dev.locus.core.ondevice

import dev.locus.core.model.Message
import dev.locus.core.model.Part
import dev.locus.core.model.Role

/**
 * Keeps a long chat inside the on-device window. The engine refuses a prompt over its token limit, so
 * the transcript is cut to its newest messages before it is sent. Which message the window starts at is
 * kept between steps while it still fits, so the conversation held by the engine stays reusable; when it
 * stops fitting, the window moves forward well past the limit to leave room for many more steps.
 * What was cut is replaced by one short note carrying the user's latest request from before the cut.
 */
@Suppress("MagicNumber", "CyclomaticComplexMethod", "ReturnCount")
internal object ContextFit {
    /** Tokens kept free for the reply and the tool call the model writes. */
    private const val REPLY_RESERVE = 3_000

    /** Gemma on Arabic, code and JSON runs near 2.5 characters per token; this errs on the side of too many. */
    private const val CHARS_PER_TOKEN_X10 = 25

    private const val MIN_ROOM = 1_500
    private const val NOTE_TOKENS = 450
    private const val NOTE_REQUEST_CHARS = 900
    private const val RESULT_CAP_CHARS = 8_000
    private const val RESULT_HEAD_CHARS = 5_500
    private const val RESULT_TAIL_CHARS = 2_000
    private const val ATTACHMENT_CHARS = 140
    private const val REFILL_PERCENT = 60

    class Fitted(val messages: List<Message>, val start: Int)

    fun tokensOfChars(chars: Int): Int = chars * 10 / CHARS_PER_TOKEN_X10 + 1

    /** [fixedChars] is the system prompt and tool declarations; [shrinkPercent] below 100 is a retry after the engine refused the size. */

    fun fit(messages: List<Message>, fixedChars: Int, shrinkPercent: Int, previousStart: Int): Fitted {
        if (messages.isEmpty()) return Fitted(messages, 0)
        val capped = messages.map(::capResults)
        val costs = capped.map { tokens(it) }
        val room = ((ON_DEVICE_CONTEXT_TOKENS - REPLY_RESERVE) * shrinkPercent / 100 - tokensOfChars(fixedChars)).coerceAtLeast(MIN_ROOM)

        fun tail(from: Int): Int {
            var sum = 0
            for (i in from until costs.size) sum += costs[i]
            return sum
        }
        fun startable(i: Int) = capped[i].role != Role.TOOL

        if (tail(0) <= room) return Fitted(capped, 0)
        val keep = previousStart.takeIf { it in 1..capped.lastIndex && startable(it) && tail(it) + NOTE_TOKENS <= room }
        val start = keep ?: run {
            val target = room * REFILL_PERCENT / 100 - NOTE_TOKENS
            (1..capped.lastIndex).firstOrNull { startable(it) && tail(it) <= target }
                ?: (capped.lastIndex downTo 1).firstOrNull { startable(it) }
                ?: 0
        }
        if (start == 0) return Fitted(capped, 0)

        val earlier = capped.subList(0, start).lastOrNull { it.role == Role.USER }?.text.orEmpty().trim().take(NOTE_REQUEST_CHARS)
        val note = buildString {
            append("[Earlier messages of this chat were dropped to fit the model's memory.")
            if (earlier.isNotEmpty()) append(" The user's latest request before that point was: \"").append(earlier).append("\".")
            append(" Continue from what follows.]")
        }
        val head = capped[start]
        val window = capped.subList(start, capped.size)
        val result = if (head.role == Role.USER) {
            listOf(head.copy(parts = listOf<Part>(Part.Text(note + "\n\n" + head.text)) + head.parts.filter { it !is Part.Text })) + window.drop(1)
        } else {
            listOf(Message(id = "context-note", conversationId = head.conversationId, role = Role.USER, parts = listOf(Part.Text(note)), createdAt = head.createdAt)) + window
        }
        return Fitted(result, start)
    }

    /** One tool result can't take the whole window: a long one keeps its start and its end. */
    private fun capResults(message: Message): Message {
        if (message.parts.none { it is Part.ToolResult && it.content.length > RESULT_CAP_CHARS }) return message
        return message.copy(
            parts = message.parts.map { part ->
                if (part is Part.ToolResult && part.content.length > RESULT_CAP_CHARS) {
                    part.copy(content = part.content.take(RESULT_HEAD_CHARS) + "\n[… cut to fit the model's memory …]\n" + part.content.takeLast(RESULT_TAIL_CHARS))
                } else {
                    part
                }
            },
        )
    }

    private fun tokens(message: Message): Int {
        var chars = 24
        message.parts.forEach { part ->
            chars += when (part) {
                is Part.Text -> part.text.length
                is Part.ToolCall -> part.name.length + part.argumentsJson.length + 20
                is Part.ToolResult -> OnDeviceText.toolText(part).length + part.toolName.length + 20
                is Part.Attachment -> ATTACHMENT_CHARS
                else -> 0
            }
        }
        return tokensOfChars(chars)
    }
}
