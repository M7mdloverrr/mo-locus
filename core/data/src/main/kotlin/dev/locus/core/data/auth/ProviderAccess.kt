package dev.locus.core.data.auth

import dev.locus.core.agent.auth.ChatGptAuthException
import dev.locus.core.data.network.ProviderHttpClients
import dev.locus.core.data.network.ScrubbingChatModel
import dev.locus.core.data.R
import dev.locus.core.datastore.SecretStore
import dev.locus.core.datastore.VaultState
import dev.locus.core.datastore.userMessage
import dev.locus.core.linux.EngineText
import dev.locus.core.llm.BearerSource
import dev.locus.core.llm.ChatModel
import dev.locus.core.llm.ChatModels
import dev.locus.core.llm.InterruptOnNetworkSwitch
import dev.locus.core.llm.NetworkSwitches
import dev.locus.core.llm.KeyPool
import dev.locus.core.llm.KeyPoolChatModel
import dev.locus.core.llm.parseApiKeys
import dev.locus.core.llm.LlmException
import dev.locus.core.llm.ModelLister
import dev.locus.core.llm.RemoteModel
import dev.locus.core.model.ProviderConfig
import io.ktor.client.HttpClient
import kotlinx.coroutines.flow.first
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The one place model requests get their credentials: the saved API key, or for ChatGPT providers
 * a fresh access token from [ChatGptSignIn] on every request (runs can outlast the hour a token
 * lives). Agent runs, helpers, the reviewer, sub-agents and model lists all come through here.
 */
@Singleton
class ProviderAccess @Inject constructor(
    private val secrets: SecretStore,
    private val chatGpt: ChatGptSignIn,
    /** Each provider's HTTP client, with its extra headers, proxy and trusted CAs (Settings → Network). */
    private val clients: ProviderHttpClients,
    /** Default-network switches; a stream in flight ends at a switch so its retry runs on the new network. */
    private val switches: NetworkSwitches,
    /** Where the bodies of failed responses go instead of the chat (Diagnostics). */
    private val errors: dev.locus.core.data.diagnostics.ProviderErrorLog,
) {
    suspend fun apiKey(providerId: String): String? = secrets.get(SecretStore.providerKey(providerId))

    /** The provider's backup keys, tried after its own key runs out (see [KeyPool]). Empty for none. */
    suspend fun backupKeys(providerId: String): List<String> =
        secrets.get(SecretStore.providerBackupKeys(providerId))?.let(::parseApiKeys).orEmpty()

    /** Which key each provider is on and which are resting; process-wide, so every chat shares it. */
    private val keyPool = KeyPool()

    /** Why [provider] can't answer yet (no key, not signed in), in English (the model, logs and the run read it), or null when it can. */
    suspend fun missing(provider: ProviderConfig): String? = problem(provider)?.english

    /** [missing] with its words for the screen. */
    suspend fun problem(provider: ProviderConfig): ProviderProblem? {
        // Saved keys locked (an unusable Keystore key, or before the first unlock): say so, not "no key".
        val locked = if (provider.signsIn || provider.requiresKey) secrets.unavailableReason() else null
        return when {
            // The settings were changed outside Al-Musaed: no key goes to an address the user hasn't checked.
            provider.addressUnconfirmed -> ProviderProblem.unconfirmed(provider)
            locked != null -> ProviderProblem(locked, VaultTexts.text(locked))
            provider.signsIn -> if (provider.id in chatGpt.signedIn.first()) null else ProviderProblem(
                "${provider.name} isn't signed in. Continue with ChatGPT in Settings → Models.",
                EngineText.Res(R.string.data_provider_not_signed_in, provider.name),
            )
            provider.requiresKey && apiKey(provider.id).isNullOrBlank() -> ProviderProblem(
                "${provider.name} has no API key. Add it in Settings → Models.",
                EngineText.Res(R.string.data_provider_no_key, provider.name),
            )
            else -> null
        }
    }

    /**
     * [text] (a provider's error payload) safe to show and copy: the vault's values, credential patterns
     * (`Bearer …`, `sk-…`, tokens) and base64 blobs replaced (SecretScrubber), as Diagnostics shows its entries.
     */
    suspend fun scrubForDisplay(text: String): String =
        dev.locus.core.agent.SecretScrubber(runCatching { secrets.valuesForScrubbing() }.getOrDefault(emptyList())).scrub(text)

    /** A cloud model for [provider]. On-device models come from the on-device engines instead. */
    suspend fun chatModel(provider: ProviderConfig): ChatModel {
        if (provider.addressUnconfirmed) throw LlmException(ProviderProblem.unconfirmed(provider).english)
        val client = clients.clientFor(provider)
        val model = ProviderCredentials(client.http, ::apiKey, ::bearer, ::backupKeys, keyPool).chatModel(provider)
        val scrubbed = if (client.secretValues.isEmpty()) model else ScrubbingChatModel(model, client.secretValues)
        return InterruptOnNetworkSwitch(errors.watch(scrubbed, provider.name, provider.model), switches)
    }

    /** The provider's models; [typedKey] is a key typed in the editor but not saved yet. */
    suspend fun listModels(config: ProviderConfig, typedKey: String?): List<RemoteModel> {
        // A key the user just typed goes where they're looking; a saved one waits for the address to be confirmed.
        if (config.addressUnconfirmed && typedKey == null) throw LlmException(ProviderProblem.unconfirmed(config).english)
        val credential = if (config.signsIn) bearer(config.id).token() else typedKey ?: apiKey(config.id)
        val client = clients.clientFor(config)
        return try {
            ModelLister.list(client.http, config, credential)
        } catch (e: LlmException) {
            if (client.secretValues.isEmpty()) throw e
            throw LlmException(dev.locus.core.data.network.scrubSecrets(e.message.orEmpty(), client.secretValues), e.httpStatus, e.retryable)
        }
    }

    private fun bearer(providerId: String) = BearerSource {
        try {
            chatGpt.accessToken(providerId)
        } catch (e: ChatGptAuthException) {
            throw LlmException(e.message ?: "The ChatGPT sign-in failed.", httpStatus = 401, cause = e)
        }
    }
}

/**
 * Why a provider can't answer yet ([ProviderAccess.problem]): [english] is what the model, the logs and
 * the run's state read; [text] is the same in the app's language, for the screen.
 */
data class ProviderProblem(val english: String, val text: EngineText) {
    companion object {
        fun unconfirmed(provider: ProviderConfig) = ProviderProblem(
            "${provider.name}'s settings were changed outside Al-Musaed, so its key isn't sent until you check its address (${provider.baseUrl}) and save it in Settings → Models.",
            EngineText.Res(R.string.data_provider_unconfirmed, provider.name, provider.baseUrl),
        )
    }
}

/** The saved-keys messages ([dev.locus.core.datastore.userMessage]) in the app's language; any other as it is. */
object VaultTexts {
    fun text(english: String): EngineText = when (english) {
        VaultState.Locked.userMessage() -> EngineText.Res(R.string.data_selftest_vault_locked)
        VaultState.NeedsReset("", permanent = false).userMessage() -> EngineText.Res(R.string.data_vault_needs_reset)
        VaultState.NotOpened.userMessage() -> EngineText.Res(R.string.data_vault_unavailable)
        else -> EngineText.Plain(english)
    }
}

/**
 * Builds a provider's model with that provider's own credential, looked up by its id on every call:
 * the key saved for it, or its ChatGPT sign-in. Nothing is cached across providers, so a chat that
 * switches provider can't carry one provider's key to another. Split out of [ProviderAccess] so the
 * isolation is testable without Android.
 */
internal class ProviderCredentials(
    private val http: HttpClient,
    private val apiKey: suspend (providerId: String) -> String?,
    private val bearer: (providerId: String) -> BearerSource,
    /** The provider's backup keys; with any, requests go through a [KeyPoolChatModel]. */
    private val backupKeys: suspend (providerId: String) -> List<String> = { emptyList() },
    private val pool: KeyPool = KeyPool(),
) {
    suspend fun chatModel(provider: ProviderConfig): ChatModel {
        if (provider.signsIn) return ChatModels.create(http, provider, apiKey = null, bearer = bearer(provider.id))
        val own = apiKey(provider.id)
        val keys = (listOfNotNull(own?.takeIf { it.isNotBlank() }) + if (provider.requiresKey) backupKeys(provider.id) else emptyList()).distinct()
        if (keys.size < 2) return ChatModels.create(http, provider, own)
        return KeyPoolChatModel(provider.format, provider.id, keys, pool) { key -> ChatModels.create(http, provider, key) }
    }
}
