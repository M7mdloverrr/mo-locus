package dev.locus.core.data.integrations

import dev.locus.core.agent.integrations.Integrations
import dev.locus.core.agent.integrations.Telegram
import dev.locus.core.data.R
import dev.locus.core.datastore.SecretStore
import dev.locus.core.linux.EngineInputException
import dev.locus.core.linux.EngineText
import io.ktor.client.HttpClient
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Settings → Integrations → Telegram. The bot token and chat id are stored together in the vault
 * (see [Telegram.parse]). A blank token in any call means "the one already saved", so the user can
 * change the chat or send a test without pasting the token again. Errors never contain the token.
 */
@Singleton
class TelegramSetup @Inject constructor(
    private val http: HttpClient,
    private val secrets: SecretStore,
    private val settings: dev.locus.core.data.repository.SettingsRepository,
) {
    /** The remote channel's settings (docs/design/telegram-remote.md). */
    val remote: Flow<dev.locus.core.model.TelegramRemoteSettings> = settings.settings.map { it.telegramRemote }.distinctUntilChanged()

    /** Approvals of background tasks go to the bot chat with Allow and Deny buttons. */
    suspend fun setRemoteApprovals(on: Boolean) = settings.updateTelegramRemote { it.copy(approvals = on) }

    /**
     * Remote mode on for [durationMs] (capped at TelegramRemote.MAX_REMOTE_MS), or off. Switching on
     * starts the clock: messages sent to the bot before now are never run.
     */
    suspend fun setRemoteMode(on: Boolean, durationMs: Long) = settings.updateTelegramRemote {
        if (!on) it.copy(inbound = false)
        else {
            val now = System.currentTimeMillis()
            it.copy(inbound = true, since = now, until = dev.locus.core.agent.integrations.TelegramRemote.until(now, durationMs))
        }
    }

    /** Whether Telegram tasks may do more than read (approvals as in a chat). */
    suspend fun setRemoteWidened(on: Boolean) = settings.updateTelegramRemote { it.copy(widened = on) }

    private val name = SecretStore.connectorSecret(Integrations.telegram.secret)

    private suspend fun saved(): Telegram.Target? = secrets.get(name)?.let(Telegram::parse)

    /**
     * Whether Telegram is set up: a saved value that [Telegram.parse] accepts. Anything else (say, a bare
     * token from an older version) can't deliver a message, so it never counts as connected.
     */
    val connected: Flow<Boolean> = secrets.names.map { names -> name in names && saved() != null }.distinctUntilChanged()

    /** The saved chat id, for showing in the sheet (the token is never read back to the UI). */
    suspend fun savedChatId(): Long? = saved()?.chatId

    private suspend fun token(entered: String?): String {
        val token = entered?.trim()?.takeIf { it.isNotEmpty() } ?: saved()?.token
            ?: throw EngineInputException(EngineText.Res(R.string.data_telegram_token_first), "Paste the bot token from @BotFather first.")
        if (!Telegram.isToken(token)) {
            throw EngineInputException(
                EngineText.Res(R.string.data_telegram_not_a_token),
                "That doesn't look like a bot token. It has the form 123456789:AAH… (copy it whole from @BotFather).",
            )
        }
        return token
    }

    /** Checks the token and lists the chats that have messaged the bot, newest first. */
    suspend fun findChats(token: String?): Telegram.Discovery = Telegram.findChats(http, token(token))

    suspend fun sendTest(token: String?, chatId: Long) =
        Telegram.send(http, Telegram.Target(token(token), chatId), "Al-Musaed", "Telegram is connected. Notifications and scheduled task results will arrive here.")

    suspend fun save(token: String?, chatId: Long) = secrets.put(name, Telegram.format(token(token), chatId))

    suspend fun remove() {
        secrets.put(name, null)
        settings.updateTelegramRemote { it.copy(approvals = false, inbound = false, widened = false) }
    }
}
