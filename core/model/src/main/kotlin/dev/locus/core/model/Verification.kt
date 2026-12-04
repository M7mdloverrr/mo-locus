package dev.locus.core.model

/**
 * Build and test runs in `run_command`, recognised so the chat can show a verification card (pass or
 * fail, duration, failing tests or the first errors) instead of only the raw output. Pure text work:
 * the command the agent ran and the output it got back. See docs/design/change-tracking.md.
 */
object Verification {
    enum class Kind { TEST, BUILD, CHECK }

    /**
     * What a card may claim about a run. [UNCERTAIN] is a run whose exit status can't be read as the
     * check's own (a pipe, a `;` chain, `|| true`) or whose output contradicts a zero exit (failing tests
     * listed): it "finished", and the card shows what the output says instead of "passed".
     */
    enum class Verdict { PASSED, FAILED, TIMED_OUT, UNCERTAIN }

    /** A recognised command: what it does and which tool runs it ("Gradle", "pytest"). */
    data class Command(val kind: Kind, val tool: String)

    /** What the card shows. [passed] is null when the run timed out. */
    data class Outcome(
        val command: Command,
        val passed: Boolean?,
        val exitCode: Int?,
        val durationMs: Long?,
        /** The runner's own tally, e.g. "12 passed, 1 failed", when it printed one. */
        val summary: String?,
        /** Names of failing tests, in order, at most [MAX_ITEMS]. */
        val failures: List<String>,
        /** Total failing tests found, which may be more than [failures] holds. */
        val failureCount: Int,
        /** The first error lines, when no failing test names were found. */
        val errors: List<String>,
        /** The SSH machine it ran on, for a project linked to one (docs/design/remote-execution.md); null on the phone. */
        val host: String? = null,
        /**
         * Whether [exitCode] is the check's own status. False when the command pipes the check into
         * another program (`npm test | tail`: the exit is tail's), runs something after it with `;`, or
         * can hide a failure with `||`. See [exitTrusted].
         */
        val exitTrusted: Boolean = true,
    ) {
        /** What the card may say: never "passed" when the exit status can't be trusted or the output lists failures. */
        val verdict: Verdict
            get() = when (passed) {
                null -> Verdict.TIMED_OUT
                false -> Verdict.FAILED
                true -> if (!exitTrusted || failureCount > 0) Verdict.UNCERTAIN else Verdict.PASSED
            }
    }

    const val MAX_ITEMS = 8

    /** The command [line] runs, when it's a build, test or check; null otherwise. Looks at each `&&`/`;`/`||` step and takes the last match. */
    fun detect(line: String): Command? =
        line.split("&&", "||", ";", "\n").map { normalize(it) }.mapNotNull(Steps::classify).lastOrNull()

    /**
     * A recognised command with what it runs on: its words after the program that aren't flags (subcommands,
     * Gradle tasks, test paths and filters), in order. A flag known to take a value is one target with it
     * ("-k x", "--prefix web", also from `--prefix=web`), so the value is never read as a path or task; a
     * leading `cargo +nightly` is one too. See [covers].
     */
    data class Scope(val command: Command, val targets: List<String>)

    /** [line]'s [Scope], from the same step [detect] picks; null when it isn't a build, test or check. */
    fun scope(line: String): Scope? =
        line.split("&&", "||", ";", "\n").map { normalize(it) }.mapNotNull { step ->
            Steps.read(step)?.let { s -> Steps.classify(s)?.let { Scope(it, s.targets) } }
        }.lastOrNull()

    /**
     * Whether a passing run [later] re-checks what a failed run [earlier] checked: the same runner and kind,
     * and at least as wide. A later run is as wide when it adds no selector of its own and every selector of
     * the earlier one is still there or widened: a path to its folder (`tests/a.py::t` to `tests/a.py`) or a
     * Gradle task to every project's task (`:app:test` to `test`), a Go package to `./...`, or no selector at
     * all for a runner that then runs everything (`pytest`). Selectors are only ever kept or widened,
     * so dropping one (`cargo test parse` to `cargo test`) doesn't count: it's conservative, and an unrelated
     * or narrower run (`pytest tests/b.py` after `pytest tests/a.py`) never clears a failure.
     */
    fun covers(later: Scope, earlier: Scope): Boolean {
        if (later.command != earlier.command) return false
        // A runner given nothing to select (`pytest`, `jest`) runs everything.
        if (later.targets.isEmpty()) return true
        // A flag with its value ("-k x", "--prefix web") only ever matches itself.
        fun widens(p: String, f: String) = p == f || !p.startsWith("-") && !f.startsWith("-") && (
            (f.startsWith(p) && f.getOrNull(p.length) in PATH_BOUNDARY) ||
            (p.endsWith("/...") && f.startsWith(p.removeSuffix("..."))) ||
            (':' !in p && f.endsWith(":$p"))
            )
        return later.targets.all { p -> earlier.targets.any { f -> widens(p, f) } } &&
            earlier.targets.all { f -> later.targets.any { p -> widens(p, f) } }
    }

    private val PATH_BOUNDARY = setOf('/', ':', '.')

    /**
     * Whether [line]'s exit status is the recognised check's own. Without `set -o pipefail` (run_command
     * doesn't set it) a pipeline exits with its last program's status, so `npm test 2>&1 | tail -50`
     * exits 0 even when tests fail. A step after the check joined by `;` or a newline sets the status
     * instead of it, and `||` anywhere can turn a failure into success (`npm test || true`). Steps joined
     * by `&&` keep it: the chain stops at the first failure. Quoted text is ignored.
     */
    fun exitTrusted(line: String): Boolean {
        val bare = line.replace(QUOTED, "''")
        if ("||" in bare) return false
        val pipefail = PIPEFAIL.containsMatchIn(bare)
        // Each step with the separator after it ("" for the last).
        val steps = mutableListOf<Pair<String, String>>()
        var rest = bare
        while (true) {
            val m = SEPARATOR.find(rest) ?: break
            steps += rest.substring(0, m.range.first) to m.value
            rest = rest.substring(m.range.last + 1)
        }
        steps += rest to ""
        // Every build, test or check step must decide the status: one whose failure is hidden (an earlier
        // build piped into tail, then `; npm run lint`) makes the whole run's status unreliable.
        return steps.indices.filter { Steps.classify(normalize(steps[it].first)) != null }.all { check ->
            if (!pipefail && PIPE.containsMatchIn(steps[check].first)) return@all false
            // From the check on, only `&&` may join steps, unless nothing follows it (a trailing `;`).
            steps.drop(check).dropLast(1).all { it.second == "&&" } || steps.drop(check + 1).all { it.first.isBlank() }
        }
    }

    private val QUOTED = Regex("'[^']*'|\"(?:[^\"\\\\]|\\\\.)*\"")
    private val SEPARATOR = Regex("&&|;|\n")
    private val PIPE = Regex("(?<![|>&])\\|(?!\\|)")
    private val PIPEFAIL = Regex("\\bset\\s+(-[a-zA-Z]*\\s+)*-[a-zA-Z]*o\\s+pipefail\\b")

    /** Strips what doesn't change which program runs: env assignments, `timeout N`, `uv run`, `poetry run`, `npx`, `bundle exec`. */
    private fun normalize(step: String): String {
        // Up to the first redirect outside quotes, spaced or not (`npm test>out.txt`, `npm test 2>&1`, `pytest &>log`),
        // without the redirect's file descriptor.
        val piped = step.substringBefore('|')
        val redirect = piped.replace(QUOTED) { "x".repeat(it.value.length) }.indexOf('>')
        var s = (if (redirect < 0) piped else piped.substring(0, redirect).replace(REDIRECT_FD, "")).trim()
        var changed = true
        while (changed) {
            val before = s
            s = s.replace(LEADING_ENV, "").replace(LEADING_WRAPPER, "").trim()
            changed = s != before
        }
        return s
    }

    /**
     * Which build, test or check one normalised step runs, by its program: [BY_PROGRAM] holds one classifier
     * per program the card knows, given the step's words; any other program is none.
     */
    private object Steps {
        /**
         * A step's words: [program] without its path (`/` or `\`) or Windows extension (`gradlew.bat`), and the
         * [args] after it that aren't flags or a known flag's value. For `python -m x`, [module] is x and the
         * words after it are x's own.
         */
        class Step(val words: List<String>) {
            val program = WINDOWS_EXTENSION.replace(words[0].substringAfterLast('/').substringAfterLast('\\'), "")
            private val python = if (program in PYTHONS) pythonModule(words) else null
            val module = python?.first

            /** The positional words, for classifying. */
            val args: List<String>

            /** The positional words and each known flag with its value, in order: [Scope.targets]. */
            val targets: List<String>

            init {
                val rest = words.drop(python?.second ?: 1)
                val valueFlags = VALUE_FLAGS[module ?: program].orEmpty()
                val a = mutableListOf<String>()
                val t = mutableListOf<String>()
                var i = 0
                while (i < rest.size) {
                    val w = rest[i++]
                    val flag = w.substringBefore('=')
                    when {
                        w in valueFlags -> rest.getOrNull(i++)?.let { t += "$w $it" }
                        w.startsWith("-") && flag != w && flag in valueFlags -> t += "$flag ${w.substringAfter('=')}"
                        // Other flags are dropped; a value of theirs stays a word, as before.
                        w.startsWith("-") -> Unit
                        // `cargo +nightly test`: a rustup toolchain, not a subcommand.
                        i == 1 && program == "cargo" && w.startsWith("+") -> t += w
                        else -> {
                            a += w
                            t += w
                        }
                    }
                }
                args = a
                targets = t
            }

            val subcommand get() = args.firstOrNull()

            /** The package script `npm run build` or `npm test` runs. */
            val script get() = if (subcommand == "run" || subcommand == "run-script") args.getOrNull(1) else subcommand

            /** Whether an argument is one of [names], alone or after a `:` (`plugin:test`). */
            fun has(vararg names: String) = args.any { a -> names.any { a == it || a.substringAfterLast(':') == it } }

            /** Whether a Gradle task named here, without its project path, matches [task]. */
            fun anyTask(task: (String) -> Boolean) = args.any { task(it.substringAfterLast(':')) }
        }

        fun read(s: String): Step? = s.split(WHITESPACE).filter { it.isNotEmpty() }.takeIf { it.isNotEmpty() }?.let(::Step)

        fun classify(s: String): Command? = read(s)?.let(::classify)

        fun classify(step: Step): Command? = BY_PROGRAM[step.program]?.invoke(step)

        private val PYTHONS = setOf("python", "python3")

        /**
         * `python [options] -m module`: the module and the index of the word after it, or null when the
         * interpreter runs a script, `-c` or stdin. Python's short options can be clustered (`-um pytest`), and
         * `-c`, `-m`, `-W` and `-X` take the rest of the word or the next one as their value (`-mpytest`).
         */
        private fun pythonModule(words: List<String>): Pair<String, Int>? {
            var i = 1
            var module: Pair<String, Int>? = null
            var done = false
            while (!done && i < words.size) {
                val w = words[i++]
                // The option in a cluster that takes a value, and its value.
                val at = if (w.matches(SHORT_OPTIONS)) (1 until w.length).firstOrNull { w[it] in "cmWX" } else null
                val value = at?.let { w.substring(it + 1).ifEmpty { words.getOrNull(i++) } }
                when {
                    // A script, `-` (stdin) or `--`: no module.
                    !w.matches(OPTIONS) -> done = true
                    w == "--check-hash-based-pycs" -> i++
                    at == null -> Unit
                    w[at] == 'm' -> {
                        module = value?.let { it to i }
                        done = true
                    }
                    w[at] == 'c' || value == null -> done = true
                }
            }
            return module
        }

        /**
         * Flags that take a value (`--flag value` or `--flag=value`), per program, from each tool's own
         * reference: where they come before a subcommand or can be read as a target. Unknown flags are dropped
         * and their value kept, as before. pnpm's `-w` is `--workspace-root` and takes none.
         */
        private val VALUE_FLAGS: Map<String, Set<String>> = buildMap {
            val gradle = setOf(
                "-p", "--project-dir", "-x", "--exclude-task", "--tests", "-c", "--settings-file", "-I", "--init-script", "-g",
                "--gradle-user-home", "--console", "--warning-mode",
            )
            for (p in listOf("gradlew", "gradle")) put(p, gradle)
            put("npm", setOf("--prefix", "-C", "--workspace", "-w"))
            put("pnpm", setOf("-C", "--dir", "--filter", "-F", "--filter-prod"))
            put("yarn", setOf("--cwd"))
            put("bun", setOf("--cwd", "--filter", "-F"))
            val pytest = setOf(
                "-k", "-m", "-c", "--config-file", "--rootdir", "-o", "--override-ini", "-p", "--deselect", "--ignore",
                "--ignore-glob", "--maxfail", "--tb", "-W", "-r", "--junitxml", "--junit-xml", "--durations", "--basetemp",
            )
            for (p in listOf("pytest", "py.test")) put(p, pytest)
            put(
                "cargo",
                setOf(
                    "--manifest-path", "-p", "--package", "--test", "--bin", "--target", "-F", "--features", "-j", "--jobs",
                    "--profile", "--target-dir", "-Z", "--config",
                ),
            )
            put("go", setOf("-C", "-run", "-skip", "-tags", "-timeout", "-count", "-p"))
            val maven = setOf(
                "-f", "--file", "-pl", "--projects", "-P", "--activate-profiles", "-s", "--settings", "-gs", "-T", "--threads",
                "-rf", "--resume-from", "-l", "-t",
            )
            for (p in listOf("mvn", "mvnw")) put(p, maven)
            put("make", setOf("-C", "--directory", "-f", "--file", "--makefile", "-I", "--include-dir", "-o", "-W", "-E", "--eval"))
        }

        /** The first [rules] entry whose test holds for the step, in order. */
        private fun firstOf(vararg rules: Pair<Command, (Step) -> Boolean>): (Step) -> Command? =
            { step -> rules.firstOrNull { (_, holds) -> holds(step) }?.first }

        /** By the step's first argument: `cargo test`, `go vet`. */
        private fun bySubcommand(tool: String, kinds: Map<String, Kind>): (Step) -> Command? =
            { step -> step.subcommand?.let { kinds[it] }?.let { Command(it, tool) } }

        /** By the package script it runs, for npm, pnpm, Yarn and Bun. */
        private fun byScript(tool: String) = firstOf(
            Command(Kind.TEST, tool) to { s -> s.script.let { it == "test" || it?.startsWith("test:") == true || it == "t" } },
            Command(Kind.BUILD, tool) to { s -> s.script.let { it == "build" || it?.startsWith("build:") == true } },
            Command(Kind.CHECK, tool) to { s -> s.script in setOf("lint", "typecheck", "check", "tsc") },
        )

        private val PYTHON_MODULES = mapOf("pytest" to Command(Kind.TEST, "pytest"), "unittest" to Command(Kind.TEST, "unittest"))

        private val BY_PROGRAM: Map<String, (Step) -> Command?> = buildMap {
            val gradle = firstOf(
                Command(Kind.TEST, "Gradle") to { s -> s.anyTask { it == "test" || it == "check" || it.matches(GRADLE_TEST) } },
                Command(Kind.BUILD, "Gradle") to { s -> s.anyTask { it == "build" || it.startsWith("assemble") || it.startsWith("compile") } },
                Command(Kind.CHECK, "Gradle") to { s -> s.anyTask { it.startsWith("lint") } },
            )
            for (p in listOf("gradlew", "gradle")) put(p, gradle)
            for (p in listOf("npm", "pnpm", "yarn", "bun")) put(p, byScript(p))
            for (p in listOf("jest", "vitest", "mocha")) put(p) { Command(Kind.TEST, p) }
            put("tsc") { Command(Kind.CHECK, "tsc") }
            put("eslint") { Command(Kind.CHECK, "ESLint") }
            for (p in listOf("pytest", "py.test")) put(p) { Command(Kind.TEST, "pytest") }
            // `python -m pytest`: the module `-m` names.
            for (p in PYTHONS) put(p) { s -> s.module?.let { PYTHON_MODULES[it] } }
            put("cargo", bySubcommand("cargo", mapOf("test" to Kind.TEST, "nextest" to Kind.TEST, "build" to Kind.BUILD, "check" to Kind.CHECK, "clippy" to Kind.CHECK)))
            put("go", bySubcommand("go", mapOf("test" to Kind.TEST, "build" to Kind.BUILD, "vet" to Kind.CHECK)))
            val maven = firstOf(
                Command(Kind.TEST, "Maven") to { s -> s.has("test", "verify", "install") },
                Command(Kind.BUILD, "Maven") to { s -> s.has("package", "compile") },
            )
            for (p in listOf("mvn", "mvnw")) put(p, maven)
            put(
                "make",
                firstOf(
                    Command(Kind.BUILD, "make") to { s -> s.args.isEmpty() || s.has("all", "build") },
                    Command(Kind.TEST, "make") to { s -> s.has("test", "check") },
                ),
            )
            put("ctest") { Command(Kind.TEST, "CTest") }
            put("cmake", firstOf(Command(Kind.BUILD, "CMake") to { s -> s.words.contains("--build") }))
            put("dotnet", bySubcommand(".NET", mapOf("test" to Kind.TEST, "build" to Kind.BUILD)))
            put("rspec") { Command(Kind.TEST, "RSpec") }
            put("rake", firstOf(Command(Kind.TEST, "rake") to { s -> s.args.isEmpty() || s.has("test", "spec") }))
            put("phpunit") { Command(Kind.TEST, "PHPUnit") }
        }
    }

    /**
     * Reads `run_command`'s [result] for [command]: its status line ("Exit code 1 (12.3 s)." or "Stopped
     * after …"), then the output. [isError] is the tool result's flag.
     */
    fun parse(command: Command, result: String, isError: Boolean): Outcome {
        val status = result.lineSequence().firstOrNull().orEmpty()
        val timedOut = status.startsWith("Stopped after")
        val exit = EXIT.find(status)?.groupValues?.get(1)?.toIntOrNull()
        val duration = DURATION.find(status)?.groupValues?.get(1)?.toDoubleOrNull()?.let { (it * 1000).toLong() }
        val rest = result.lines().drop(1)
        val host = rest.firstOrNull { it.startsWith(REMOTE_NOTE) }?.removePrefix(REMOTE_NOTE)?.substringBefore(" in ")?.trim()?.ifEmpty { null }
        // The safety envelope run_command puts around output is for the model; it isn't output.
        val output = Envelopes.stripLines(rest).filterNot { it.startsWith(SAVED_NOTE) || it.startsWith(REMOTE_NOTE) }
        val passed = when {
            timedOut -> null
            exit != null -> exit == 0
            else -> !isError
        }
        val failures = failingTests(output).distinct()
        // A zero exit can hide a failure (a pipe, `;`): look for errors then too, so the card can show them.
        val errors = if (failures.isEmpty()) errorLines(output, lastLines = passed != true) else emptyList()
        return Outcome(command, passed, exit, duration, summary(output), failures.take(MAX_ITEMS), failures.size, errors, host)
    }

    /**
     * The verification a finished `run_command` call was, from its [argumentsJson] and result: null for
     * other commands and for calls that didn't run (refused, invalid, still running).
     */
    fun ofRunCommand(argumentsJson: String, result: String, isError: Boolean): Outcome? {
        // Only a command that ran has a status line; a refused or invalid call doesn't.
        if (!result.startsWith("Exit code") && !result.startsWith("Stopped after")) return null
        val command = runCatching {
            (kotlinx.serialization.json.Json.parseToJsonElement(argumentsJson) as kotlinx.serialization.json.JsonObject)["command"]
                ?.let { (it as? kotlinx.serialization.json.JsonPrimitive)?.content }
        }.getOrNull() ?: return null
        val kind = detect(command) ?: return null
        return parse(kind, result, isError).copy(exitTrusted = exitTrusted(command))
    }

    /** "Tests passed", "Build failed", "Check timed out". */
    fun title(outcome: Outcome): String {
        val what = when (outcome.command.kind) {
            Kind.TEST -> "Tests"
            Kind.BUILD -> "Build"
            Kind.CHECK -> "Check"
        }
        return when (outcome.verdict) {
            Verdict.PASSED -> "$what passed"
            Verdict.FAILED -> "$what failed"
            Verdict.TIMED_OUT -> "$what timed out"
            Verdict.UNCERTAIN -> "$what finished"
        }
    }

    private fun failingTests(lines: List<String>): List<String> = lines.mapNotNull { raw ->
        val line = ANSI.replace(raw, "").trimEnd()
        GRADLE_FAILED.matchEntire(line)?.let { return@mapNotNull "${it.groupValues[1]} > ${it.groupValues[2]}" }
        PYTEST_FAILED.matchEntire(line)?.let { return@mapNotNull it.groupValues[1] }
        CARGO_FAILED.matchEntire(line)?.let { return@mapNotNull it.groupValues[1] }
        GO_FAILED.matchEntire(line)?.let { return@mapNotNull it.groupValues[1] }
        JEST_FAILED.matchEntire(line)?.let { m -> return@mapNotNull m.groupValues[1].takeUnless { it.startsWith("Console") } }
        VITEST_FAILED.matchEntire(line)?.let { m -> return@mapNotNull m.groupValues[1].takeUnless { BUNDLER_FAILED.matches(it) } }
        DOTNET_FAILED.matchEntire(line)?.let { return@mapNotNull it.groupValues[1] }
        UNITTEST_FAILED.matchEntire(line)?.let { return@mapNotNull "${it.groupValues[2]}.${it.groupValues[1]}" }
        null
    }

    /** The first lines that look like errors; failing that, the last lines of output. */
    private fun errorLines(lines: List<String>, lastLines: Boolean = true): List<String> {
        val clean = lines.map { ANSI.replace(it, "").trimEnd() }.filter { it.isNotBlank() }
        val wrong = clean.indexOfFirst { it.trim() == "* What went wrong:" }
        if (wrong >= 0) return clean.drop(wrong + 1).takeWhile { !it.startsWith("* ") }.take(MAX_ITEMS).map { it.trim().take(MAX_LINE) }
        val errors = clean.filter { ERROR_LINE.containsMatchIn(it) && !it.trimStart().startsWith("(") }
        return (errors.ifEmpty { if (lastLines) clean.takeLast(MAX_ITEMS) else emptyList() }).take(MAX_ITEMS).map { it.trim().take(MAX_LINE) }
    }

    /** The runner's last tally line, cleaned up. */
    private fun summary(lines: List<String>): String? = lines.map { ANSI.replace(it, "").trim() }.asReversed().firstNotNullOfOrNull { line ->
        PYTEST_SUMMARY.matchEntire(line)?.groupValues?.get(1)
            ?: JEST_SUMMARY.matchEntire(line)?.groupValues?.get(1)?.trim()
            ?: CARGO_SUMMARY.matchEntire(line)?.groupValues?.get(1)
            ?: GRADLE_SUMMARY.matchEntire(line)?.groupValues?.get(1)
            ?: MAVEN_SUMMARY.matchEntire(line)?.groupValues?.get(1)
            ?: DOTNET_SUMMARY.matchEntire(line)?.groupValues?.get(1)
            ?: UNITTEST_SUMMARY.matchEntire(line)?.value
    }

    private const val MAX_LINE = 300
    private const val SAVED_NOTE = "[The output was too long to show in full"

    /** The line run_command adds when a project's commands run on an SSH machine: "[Ran on build-server in /home/me/locus/app. …]". */
    const val REMOTE_NOTE = "[Ran on "

    private val WHITESPACE = Regex("\\s+")
    private val OPTIONS = Regex("-[^-].*|--.+")
    private val SHORT_OPTIONS = Regex("-[^-].*")
    private val REDIRECT_FD = Regex("(\\s\\d+|&)$")
    private val WINDOWS_EXTENSION = Regex("\\.(bat|cmd|exe)$", RegexOption.IGNORE_CASE)
    private val LEADING_ENV = Regex("^([A-Za-z_][A-Za-z0-9_]*=\\S*\\s+)+")
    private val LEADING_WRAPPER = Regex("^(timeout\\s+\\S+|uv\\s+run|poetry\\s+run|pipenv\\s+run|npx|pnpm\\s+exec|bundle\\s+exec|exec|time|env)\\s+")
    private val GRADLE_TEST = Regex("test\\w*|\\w*Test|connected\\w*Test")
    private val EXIT = Regex("^Exit code (-?\\d+)")
    private val DURATION = Regex("\\(([\\d.]+) s\\)")
    private val ANSI = Regex("\u001B\\[[0-9;]*[A-Za-z]")

    private val GRADLE_FAILED = Regex("^\\s*([\\w.$]+) > (.+?) FAILED$")
    private val PYTEST_FAILED = Regex("^(?:FAILED|ERROR) (\\S+)(?: - .*)?$")
    private val CARGO_FAILED = Regex("^test (\\S+) \\.\\.\\. FAILED$")
    private val GO_FAILED = Regex("^\\s*--- FAIL: (\\S+).*$")
    private val JEST_FAILED = Regex("^\\s*● (.+)$")
    private val VITEST_FAILED = Regex("^\\s*(?:×|✗|✕) (.+?)(?: \\d+ms)?$")
    private val DOTNET_FAILED = Regex("^\\s*Failed (\\S+) \\[.*$")

    /** Vite, esbuild and Rollup print "✗ Build failed in 1.2s": an error, not a failing test of that name. */
    private val BUNDLER_FAILED = Regex("^Build failed\\b.*", RegexOption.IGNORE_CASE)
    private val UNITTEST_FAILED = Regex("^(?:FAIL|ERROR): (\\w+) \\(([\\w.]+)\\)$")

    private val PYTEST_SUMMARY = Regex("^=+ (.*\\b(?:passed|failed|error|errors|skipped)\\b.*?)(?: in [\\d.]+s.*)? =+$")
    private val JEST_SUMMARY = Regex("^Tests:?\\s+(.*\\b(?:passed|failed)\\b.*)$")
    private val CARGO_SUMMARY = Regex("^test result: \\w+\\. (.*?)(?:; finished in .*)?$")
    private val GRADLE_SUMMARY = Regex("^(\\d+ tests? completed, \\d+ failed.*)$")
    private val MAVEN_SUMMARY = Regex("^(?:\\[\\w+\\] )?(Tests run: \\d+, Failures: \\d+, Errors: \\d+, Skipped: \\d+)$")
    private val DOTNET_SUMMARY = Regex("^(?:Passed|Failed)!\\s+-\\s+(.*)$")
    private val UNITTEST_SUMMARY = Regex("^Ran \\d+ tests? in [\\d.]+s$")
    private val ERROR_LINE = Regex("(^e: )|(\\berror\\b[\\w\\[\\] ]{0,20}:)|(^Error:)|(^ERROR\\b)|(^\\S+\\.\\w+:\\d+(:\\d+)?: )|(\\bFAILED\\b)|(^FAIL\\b)|(\\bBuild failed\\b)", RegexOption.IGNORE_CASE)
}
