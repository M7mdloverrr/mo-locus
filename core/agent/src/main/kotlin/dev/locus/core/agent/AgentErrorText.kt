package dev.locus.core.agent

import java.util.Locale

/**
 * An error core/agent shows the user, as data (docs/design/localization.md): a phrase and the error's own
 * values (a path, a host, a limit). [english] is the exception's message, word for word, which logs, tests
 * and the model (when the same error reaches a tool result) keep reading; screens word the same phrase from
 * core/ui's strings (`AgentErrorTexts.kt`). core/agent can't use Android resources, so this is its
 * `EngineText`. A value may itself be an [AgentErrorText] ("Signing in failed: …"); it is worded first.
 */
data class AgentErrorText(val phrase: AgentErrorPhrase, val args: List<Any> = emptyList()) {
    constructor(phrase: AgentErrorPhrase, vararg values: Any) : this(phrase, values.toList())

    val english: String get() {
        if (args.isEmpty()) return phrase.english
        val values = args.map { if (it is AgentErrorText) it.english else it }.toTypedArray()
        return String.format(Locale.ROOT, phrase.english, *values)
    }
}

/**
 * An exception whose message the user reads: [text] is it as data, for the screen to word in the app's
 * language; null when the message isn't Al-Musaed's own words (a server's or a library's), which shows as it is.
 */
interface AgentTextError {
    val text: AgentErrorText?
}

/**
 * The messages, in English, exactly as core/agent wrote them before they became data. Every entry has a
 * string resource in each language (core/ui `AgentErrorTexts.kt`; AgentErrorTextsTest checks each one says
 * this English).
 */
enum class AgentErrorPhrase(val english: String) {
    // ---- Skill import (SkillImport, GitHubSkills, SkillFrontmatter, SkillManifest) ----
    SKILL_UNSAFE_PATH("The import has a file with an unsafe path (%1\$s), so nothing was imported."),
    SKILL_TOO_DEEP("The import has folders nested more than %1\$d levels deep."),
    SKILL_ZIP_TOO_MANY_ENTRIES("The zip has more than %1\$d entries. Zip just the skill's folder."),
    SKILL_ZIP_DUPLICATE("The zip lists %1\$s twice."),
    SKILL_ZIP_UNREADABLE("That file isn't a readable zip (%1\$s)."),
    SKILL_ZIP_CORRUPT("corrupt archive"),
    SKILL_NOT_A_ZIP("That file isn't a zip, or it's empty."),
    SKILL_IMPORT_TOO_LARGE_UNPACKED("The import is larger than %1\$s unpacked, the limit for one skill."),
    SKILL_FILE_TOO_LARGE("%1\$s is larger than %2\$s, the limit for one file in a skill."),
    SKILL_MD_CAPITALS("The skill file must be named SKILL.md in capitals."),
    SKILL_NO_SKILL_MD("There is no SKILL.md in the import, so it isn't an Agent Skill."),
    SKILL_SEVERAL("The import holds %1\$s skills (%2\$s). Import one skill folder at a time."),
    SKILL_NO_SKILL_MD_IN_FOLDER("There is no SKILL.md in the skill's folder, so it isn't an Agent Skill."),
    SKILL_MD_TOO_LARGE("SKILL.md is larger than %1\$d KB."),
    SKILL_TOO_MANY_FILES_COUNT("The skill has %1\$d files; the limit is %2\$d."),
    SKILL_TOO_LARGE_SIZE("The skill is %1\$s; the limit is %2\$s."),
    SKILL_HASH_MISMATCH(
        "The skill's files don't match the hash in its SKILL.md (it says %1\$s…, the files give %2\$s…). " +
            "They changed after the author pinned them, so nothing was imported.",
    ),
    SKILL_COULDNT_OPEN_FILE("Couldn't open that file."),
    SKILL_NO_FRONTMATTER("SKILL.md must start with a frontmatter block: a line with ---, then name: and description:, then another ---."),
    SKILL_NO_NAME("SKILL.md has no name in its frontmatter."),
    SKILL_BAD_NAME("The skill name “%1\$s” isn't valid. Names use 1–64 lowercase letters, digits and single hyphens, like “pdf-tools”."),
    SKILL_NO_DESCRIPTION("SKILL.md has no description in its frontmatter."),
    SKILL_DESCRIPTION_TOO_LONG("The description is %1\$d characters; the limit is 1024."),
    SKILL_DESCRIPTION_XML("The description contains XML tags, which skills may not use."),
    SKILL_COMPATIBILITY_TOO_LONG("The compatibility field is %1\$d characters; the limit is 500."),
    SKILL_BAD_VERSION("The version “%1\$s” isn't valid. Use a version number like 1.2.0."),
    SKILL_BAD_SOURCE("source must be an https:// link to where the skill is published."),
    SKILL_BAD_HASH("hash must be sha256: followed by 64 hex digits."),
    SKILL_BAD_SCOPED_ID("“%1\$s” names an invalid %2\$s id."),
    SKILL_UNKNOWN_SCOPED_CAPABILITY("Unknown capability “%1\$s”. Only %2\$s take an id."),
    SKILL_UNKNOWN_CAPABILITY("Unknown capability “%1\$s”. Use a tool group (%2\$s), a tool name, or mcp:<server>."),
    SKILL_NETWORK_LINK("network lists hosts, not links: write “%1\$s” instead of “%2\$s”."),
    SKILL_NETWORK_PORT("network host “%1\$s” has a port; list just the host."),
    SKILL_NETWORK_NOT_HOST("“%1\$s” isn't a host. Use a name like api.example.com, *.example.com for its subdomains, or * for any host."),
    SKILL_DEPENDENCIES_NOT_MAP("dependencies is a map: put apk:, npm:, pip: or skills: on the lines under it."),
    SKILL_DEPENDENCY_UNKNOWN_KIND("Unknown dependency kind “%1\$s”. Use %2\$s."),
    SKILL_DEPENDENCY_INVALID("The %1\$s dependency “%2\$s” isn't valid. Write it like “%3\$s”."),
    SKILL_DEPENDENCIES_BAD_LINE("dependencies has a line that isn't “kind: …”: “%1\$s”."),
    SKILL_DEPENDENCIES_TWICE("dependencies lists %1\$s twice."),
    SKILL_DEPENDENCIES_ITEM_FIRST("dependencies has an item before any kind (apk:, npm:, pip:, skills:)."),
    SKILL_FIELD_SINGLE_VALUE("%1\$s must be a single value on its line."),
    SKILL_FIELD_EMPTY("%1\$s is empty."),
    SKILL_FIELD_ONE_LINE_LIST("%1\$s: write the list on one line, like [a, b], or as - items under it."),
    SKILL_FIELD_ITEM_LINES("%1\$s: each item goes on its own line starting with “- ”."),
    SKILL_FIELD_NOT_LIST("%1\$s must be a list, like [%2\$s] or - items on the lines under it."),
    SKILL_FIELD_EMPTY_ITEM("%1\$s has an empty item."),
    SKILL_FIELD_TOO_MANY_ITEMS("%1\$s lists %2\$d items; the limit is %3\$d."),
    SKILL_FIELD_ITEM_TOO_LONG("%1\$s has an item longer than 200 characters."),
    GITHUB_USE_HTTPS("Use a https://github.com/… link."),
    GITHUB_ONLY_GITHUB("Only github.com links can be imported. For other places, download the skill as a zip and import the file."),
    GITHUB_LINK_TO_REPO("Link to a repository or a skill folder, like https://github.com/owner/repo/tree/main/skills/my-skill."),
    GITHUB_NOT_A_REPO("That doesn't look like a GitHub repository link."),
    GITHUB_UNSAFE_PATH("The link has an unsafe path."),
    GITHUB_NO_BRANCH("The link is missing a branch after /tree/."),
    GITHUB_SINGLE_FILE("That links to a single file. Link to the skill's folder, or to its SKILL.md."),
    GITHUB_ROOT_OR_FOLDER("Link to a repository root or a folder (…/tree/<branch>/<folder>)."),
    GITHUB_TOO_MANY_FOLDERS("The skill has more than %1\$d folders."),
    GITHUB_UNEXPECTED_LISTING("GitHub sent an unexpected answer for %1\$s."),
    GITHUB_SUBMODULE("%1\$s is a git submodule. Skills with submodules can't be imported."),
    GITHUB_TOO_LARGE("The skill is larger than %1\$s, the limit for one skill."),
    GITHUB_TOO_MANY_FILES("The skill has more than %1\$d files."),
    GITHUB_SYMLINK("%1\$s is a symbolic link. Skills with links can't be imported."),
    GITHUB_UNKNOWN_TYPE("%1\$s has a type Al-Musaed can't import."),
    GITHUB_NO_SKILL_MD_TOP("There is no SKILL.md in the repository's top folder. Link to the folder that holds the skill's SKILL.md."),
    GITHUB_NO_SKILL_MD_IN("There is no SKILL.md in %1\$s. Link to the folder that holds the skill's SKILL.md."),
    GITHUB_LINK_IS_FILE("That link points to a file. Link to the skill's folder instead."),
    GITHUB_NOT_FOUND_NO_TOKEN(
        "GitHub couldn't find that repository, branch or folder. Check the link. Private repositories need a GitHub token in Settings → Integrations → GitHub.",
    ),
    GITHUB_NOT_FOUND_TOKEN("GitHub couldn't find that repository, branch or folder. Check the link, and that your GitHub token can read the repository."),
    GITHUB_CHANGED("GitHub couldn't find part of the skill. It may have changed while importing; try again."),
    GITHUB_RATE_LIMIT("GitHub's hourly request limit is used up. Adding a GitHub token in Settings → Integrations → GitHub raises the limit from 60 to 5,000 requests an hour."),
    GITHUB_RATE_LIMIT_RESET(
        "GitHub's hourly request limit is used up; it resets at %1\$s. Adding a GitHub token in Settings → Integrations → GitHub raises the limit from 60 to 5,000 requests an hour.",
    ),
    GITHUB_TOKEN_REJECTED("GitHub rejected the token saved in Settings → Integrations → GitHub. Replace it, or remove it to import public skills without one."),
    GITHUB_ANSWERED("GitHub answered %1\$s."),
    GITHUB_ANSWERED_MESSAGE("GitHub answered %1\$s: %2\$s."),
    GITHUB_UNREADABLE("GitHub sent an answer Al-Musaed couldn't read."),

    // ---- MCP sign-in (McpOAuth, core/data McpSignIn) ----
    MCP_NO_METADATA("This server asks for sign-in but doesn't publish how (no protected resource metadata)."),
    MCP_METADATA_OTHER_ADDRESS("The server's sign-in metadata is for a different address (%1\$s)."),
    MCP_NO_AUTH_SERVER("The server's metadata names no authorization server."),
    MCP_AUTH_SERVER_NOT_HTTPS("The authorization server isn't on HTTPS, so signing in isn't safe."),
    MCP_AUTH_METADATA_UNREADABLE("Couldn't read the authorization server's metadata at %1\$s."),
    MCP_NO_PKCE("The authorization server doesn't support PKCE S256, so signing in isn't safe."),
    MCP_ENDPOINT_NOT_HTTPS("The authorization server's %1\$s isn't HTTPS, so signing in isn't safe."),
    MCP_NO_AUTHORIZATION_ENDPOINT("No authorization endpoint."),
    MCP_NO_TOKEN_ENDPOINT("No token endpoint."),
    MCP_NEEDS_PREREGISTERED_CLIENT("This authorization server needs a pre-registered client, which Al-Musaed doesn't have yet."),
    MCP_NO_CLIENT_ID("Registration returned no client id."),
    MCP_RESPONSE_MISMATCH("Sign-in response didn't match this request; ignored it."),
    MCP_RESPONSE_UNEXPECTED_SERVER("Sign-in response came from an unexpected server; ignored it."),
    MCP_RESPONSE_NO_ISSUER("Sign-in response is missing its issuer; ignored it."),
    MCP_NOT_COMPLETED("Sign-in was not completed: %1\$s."),
    MCP_NO_CODE("Sign-in returned no authorization code."),
    MCP_EXPIRED("Sign-in expired. Sign in again in Library → Connectors."),
    MCP_NO_ACCESS_TOKEN("The server returned no access token."),
    MCP_REGISTRATION_FAILED("Client registration failed (%1\$s): %2\$s"),
    MCP_TOKEN_REQUEST_FAILED("Token request failed (%1\$s): %2\$s"),
    MCP_TOKEN_REFRESH_FAILED("Token refresh failed (%1\$s): %2\$s"),
    MCP_UNREACHABLE("Couldn't reach %1\$s: %2\$s"),
    MCP_NO_SIGN_IN("This server doesn't ask for sign-in."),
    MCP_PORT_BUSY("Another sign-in is using port %1\$d. Close it and try again."),

    // ---- Both sign-ins' browser redirect (core/data LoopbackRedirect) ----
    SIGN_IN_TIMED_OUT("Sign-in timed out. Try again."),
    SIGN_IN_NOT_REOPENED("Sign-in wasn't finished: Al-Musaed wasn't reopened. Try again."),

    // ---- ChatGPT sign-in (ChatGptOAuth, core/data ChatGptSignIn) ----
    CHATGPT_UNREACHABLE("Couldn't reach OpenAI's sign-in service. Check the connection and try again."),
    CHATGPT_UNEXPECTED_ISSUER("OpenAI's sign-in metadata names an unexpected issuer; stopped."),
    CHATGPT_NO_KEY_SET("OpenAI's sign-in metadata has no key set."),
    CHATGPT_RESPONSE_MISMATCH("The sign-in response didn't match this request; ignored it."),
    CHATGPT_CANCELLED("Sign-in was cancelled in the browser."),
    CHATGPT_NOT_COMPLETED("Sign-in was not completed: %1\$s."),
    CHATGPT_NOT_REGISTERED("OpenAI didn't finish registering Al-Musaed. Try again."),
    CHATGPT_OTHER_REGISTRATION("The sign-in came back for a different registration; ignored it."),
    CHATGPT_NO_CODE("Sign-in returned no authorization code."),
    CHATGPT_NO_ID_TOKEN("OpenAI returned no ID token."),
    CHATGPT_NO_ACCOUNT("The ID token names no account."),
    CHATGPT_OTHER_ACCOUNT("That's a different ChatGPT account from the one this provider uses. Add another ChatGPT provider for it."),
    CHATGPT_EXPIRED("The ChatGPT sign-in expired. Continue with ChatGPT again in Settings → Models."),
    CHATGPT_CLIENT_INVALID("OpenAI no longer knows this Al-Musaed registration. Continue with ChatGPT again in Settings → Models."),
    CHATGPT_EXPIRED_OR_DISCONNECTED("The ChatGPT sign-in expired or was disconnected. Continue with ChatGPT again in Settings → Models."),
    CHATGPT_NO_ACCESS_TOKEN("OpenAI returned no access token."),
    CHATGPT_NO_SIGNING_KEYS("Couldn't load OpenAI's signing keys to check the sign-in."),
    CHATGPT_TOKEN_MALFORMED("The ID token is malformed."),
    CHATGPT_TOKEN_ALGORITHM("The ID token uses an unexpected signature algorithm."),
    CHATGPT_TOKEN_UNKNOWN_KEY("The ID token was signed with an unknown key."),
    CHATGPT_TOKEN_SIGNATURE("The ID token's signature didn't verify; stopped."),
    CHATGPT_TOKEN_ISSUER("The ID token came from an unexpected issuer; stopped."),
    CHATGPT_TOKEN_AUDIENCE("The ID token was issued for a different app; stopped."),
    CHATGPT_TOKEN_NO_EXPIRY("The ID token has no expiry."),
    CHATGPT_TOKEN_EXPIRED("The ID token has expired. Check the phone's clock and try again."),
    CHATGPT_TOKEN_NONCE("The ID token didn't match this sign-in; stopped."),
    CHATGPT_SIGN_IN_CODE_USED("Signing in failed: the code was already used or expired. Try again."),
    CHATGPT_SIGN_IN_FAILED("Signing in failed (%1\$s): %2\$s"),
    CHATGPT_REFRESH_CODE_USED("Refreshing the ChatGPT sign-in failed: the code was already used or expired. Try again."),
    CHATGPT_REFRESH_FAILED("Refreshing the ChatGPT sign-in failed (%1\$s): %2\$s"),
    CHATGPT_NOT_SIGNED_IN("Not signed in to ChatGPT. Continue with ChatGPT in Settings → Models."),
    CHATGPT_PLAN_NOT_ALLOWED("This sign-in doesn't allow Al-Musaed to use your ChatGPT plan. Continue with ChatGPT again and allow it."),
    CHATGPT_COULDNT_REFRESH("Couldn't refresh the ChatGPT sign-in: %1\$s"),
    CHATGPT_NO_PORT("Couldn't open a port for the sign-in. Try again."),
    CHATGPT_PLAN_REFUSED("ChatGPT didn't allow Al-Musaed to use your plan. Continue with ChatGPT again and allow plan use, or use an API key provider."),

    // ---- The email setting (EmailConfig.parse) ----
    EMAIL_EMPTY("The email setting is empty."),
    EMAIL_LINE_ORDER("Expected the SMTP URL, then the IMAP URL, then an optional name."),
    EMAIL_CREDENTIALS_IN_URL("Put the username and password in the SMTP URL: smtps://USER:PASSWORD@HOST:465"),
    EMAIL_NO_PASSWORD("The SMTP URL has a username but no password (USER:PASSWORD@HOST)."),
    EMAIL_SAME_ACCOUNT("Use the same account for SMTP and IMAP."),
    EMAIL_BAD_JSON("The email setting looks like JSON but doesn't parse."),
    EMAIL_JSON_NEEDS_SMTP("JSON form needs \"smtp\", e.g. \"smtps://smtp.example.com:465\"."),
    EMAIL_JSON_NEEDS_USERNAME("JSON form needs \"username\"."),
    EMAIL_JSON_NEEDS_PASSWORD("JSON form needs \"password\"."),
    EMAIL_NEEDS_FROM("The username isn't an email address, so add the From address at the end, e.g. Al-Musaed Agent <agent@example.com>."),
    EMAIL_BAD_ADDRESS("“%1\$s” isn't a valid email address."),
    EMAIL_NAME_LINE_BREAKS("The From name can't contain line breaks."),
    EMAIL_BAD_SCHEME("%1\$s URL must start with %2\$s or %3\$s."),
    EMAIL_WRONG_KIND("Expected an %1\$s URL but found %2\$s://."),
    EMAIL_NEEDS_TLS("%1\$s without TLS is only allowed for a server on this phone (localhost). Use %2\$s or %3\$s (STARTTLS)."),
    EMAIL_BAD_HOST("%1\$s host “%2\$s” isn't a valid host name."),
    EMAIL_BAD_PORT("%1\$s port “%2\$s” isn't a valid port."),
}
