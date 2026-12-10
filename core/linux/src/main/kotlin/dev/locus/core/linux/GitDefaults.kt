package dev.locus.core.linux

/**
 * Git works on first use in the phone's shell: a default identity (commits otherwise fail), main as the
 * first branch, a first push that sets its own upstream, no "dubious ownership" stop in the shared
 * workspace, and no prompt for a username or password (there is no terminal to answer it).
 */
internal object GitDefaults {
    private const val NAME = "Zoor AI"
    private const val EMAIL = "zoor-ai@users.noreply.github.com"

    val ENVIRONMENT: Map<String, String> = mapOf(
        "GIT_TERMINAL_PROMPT" to "0",
        "GIT_AUTHOR_NAME" to NAME,
        "GIT_AUTHOR_EMAIL" to EMAIL,
        "GIT_COMMITTER_NAME" to NAME,
        "GIT_COMMITTER_EMAIL" to EMAIL,
        "GIT_CONFIG_COUNT" to "3",
        "GIT_CONFIG_KEY_0" to "init.defaultBranch",
        "GIT_CONFIG_VALUE_0" to "main",
        "GIT_CONFIG_KEY_1" to "push.autoSetupRemote",
        "GIT_CONFIG_VALUE_1" to "true",
        "GIT_CONFIG_KEY_2" to "safe.directory",
        "GIT_CONFIG_VALUE_2" to "*",
    )
}
