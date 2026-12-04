package dev.locus.core.model

import dev.locus.core.model.Verification.Kind
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Recognising build and test commands, and reading their output for the verification card. */
class VerificationTest {
    private fun kind(command: String) = Verification.detect(command)?.kind

    @Test
    fun `common build and test commands are recognised`() {
        assertEquals(Kind.TEST, kind("./gradlew test"))
        assertEquals(Kind.TEST, kind("./gradlew :app:testDebugUnitTest --console=plain"))
        assertEquals(Kind.TEST, kind("gradle check"))
        assertEquals(Kind.BUILD, kind("./gradlew assembleDebug"))
        assertEquals(Kind.BUILD, kind("./gradlew build"))
        assertEquals(Kind.TEST, kind("npm test"))
        assertEquals(Kind.TEST, kind("npm run test:unit"))
        assertEquals(Kind.BUILD, kind("pnpm build"))
        assertEquals(Kind.BUILD, kind("yarn run build"))
        assertEquals(Kind.CHECK, kind("npm run lint"))
        assertEquals(Kind.TEST, kind("npx vitest run"))
        assertEquals(Kind.CHECK, kind("npx tsc --noEmit"))
        assertEquals(Kind.TEST, kind("pytest -q tests/"))
        assertEquals(Kind.TEST, kind("python3 -m pytest -x"))
        assertEquals(Kind.TEST, kind("uv run pytest"))
        assertEquals(Kind.TEST, kind("python3 -m unittest discover"))
        assertEquals(Kind.TEST, kind("cargo test --all"))
        assertEquals(Kind.BUILD, kind("cargo build --release"))
        assertEquals(Kind.CHECK, kind("cargo clippy"))
        assertEquals(Kind.TEST, kind("go test ./..."))
        assertEquals(Kind.BUILD, kind("go build ./..."))
        assertEquals(Kind.CHECK, kind("go vet ./..."))
        assertEquals(Kind.TEST, kind("mvn -q test"))
        assertEquals(Kind.BUILD, kind("mvn -q package"))
        assertEquals(Kind.TEST, kind("make test"))
        assertEquals(Kind.BUILD, kind("make"))
        assertEquals(Kind.TEST, kind("ctest --test-dir build"))
        assertEquals(Kind.TEST, kind("dotnet test"))
        assertEquals(Kind.TEST, kind("bundle exec rspec"))
        assertEquals(Kind.TEST, kind("vendor/bin/phpunit"))
    }

    @Test
    fun `project_info's commands, with cd, venvs and env, are recognised`() {
        assertEquals(Kind.TEST, kind("cd api && . .venv/bin/activate && python -m pytest -q"))
        assertEquals(Kind.TEST, kind("cd app && ./gradlew test"))
        assertEquals(Kind.BUILD, kind("cmake -B build && cmake --build build"))
        assertEquals(Kind.TEST, kind("CI=1 timeout 600 npm test 2>&1 | tail -50"))
        assertEquals("pytest", Verification.detect("cd x; pytest")?.tool)
    }

    @Test
    fun `other commands aren't`() {
        assertNull(kind("ls -la"))
        assertNull(kind("npm install"))
        assertNull(kind("npm run dev"))
        assertNull(kind("python3 app.py"))
        assertNull(kind("git status"))
        assertNull(kind("cargo run"))
        assertNull(kind("./gradlew tasks"))
        assertNull(kind("apk add nodejs npm"))
        assertNull(kind("cat test.txt"))
    }

    @Test
    fun `gradle failures name the failing tests`() {
        val out = """
            Exit code 1 (84.2 s).
            > Task :app:testDebugUnitTest

            com.example.ParserTest > parsesDates FAILED
                java.lang.AssertionError at ParserTest.kt:42

            com.example.ParserTest > handlesEmpty FAILED
                java.lang.NullPointerException at Parser.kt:10

            12 tests completed, 2 failed

            FAILURE: Build failed with an exception.
        """.trimIndent()
        val o = Verification.parse(Verification.detect("./gradlew test")!!, out, isError = true)
        assertEquals(false, o.passed)
        assertEquals(1, o.exitCode)
        assertEquals(84_200L, o.durationMs)
        assertEquals("12 tests completed, 2 failed", o.summary)
        assertEquals(listOf("com.example.ParserTest > parsesDates", "com.example.ParserTest > handlesEmpty"), o.failures)
        assertEquals("Tests failed", Verification.title(o))
    }

    @Test
    fun `a gradle build error shows what went wrong`() {
        val out = """
            Exit code 1 (30.0 s).
            e: file:///workspace/app/src/Main.kt:3:5 Unresolved reference 'foo'.

            FAILURE: Build failed with an exception.

            * What went wrong:
            Execution failed for task ':app:compileKotlin'.
            > Compilation error. See log for more details

            * Try:
            > Run with --stacktrace option to get the stack trace.
        """.trimIndent()
        val o = Verification.parse(Verification.detect("./gradlew build")!!, out, isError = true)
        assertEquals("Build failed", Verification.title(o))
        assertEquals(listOf("Execution failed for task ':app:compileKotlin'.", "> Compilation error. See log for more details"), o.errors)
    }

    @Test
    fun `pytest names failures and keeps its tally`() {
        val out = """
            Exit code 1 (2.1 s).
            ..F.F
            =========================== short test summary info ============================
            FAILED tests/test_api.py::test_login - AssertionError: assert 401 == 200
            FAILED tests/test_api.py::test_logout
            ========================= 2 failed, 3 passed in 1.92s ==========================
        """.trimIndent()
        val o = Verification.parse(Verification.detect("pytest")!!, out, isError = true)
        assertEquals(listOf("tests/test_api.py::test_login", "tests/test_api.py::test_logout"), o.failures)
        assertEquals("2 failed, 3 passed", o.summary)
    }

    @Test
    fun `jest, cargo, go and dotnet failures`() {
        val jest = Verification.parse(
            Verification.detect("npm test")!!,
            "Exit code 1 (5.0 s).\nFAIL src/sum.test.js\n  ● sum › adds numbers\n\n    expect(received).toBe(expected)\n\nTests:       1 failed, 4 passed, 5 total",
            isError = true,
        )
        assertEquals(listOf("sum › adds numbers"), jest.failures)
        assertEquals("1 failed, 4 passed, 5 total", jest.summary)

        val cargo = Verification.parse(
            Verification.detect("cargo test")!!,
            "Exit code 101 (9.9 s).\ntest tests::it_works ... ok\ntest tests::it_fails ... FAILED\n\ntest result: FAILED. 1 passed; 1 failed; 0 ignored; 0 measured; 0 filtered out; finished in 0.00s",
            isError = true,
        )
        assertEquals(listOf("tests::it_fails"), cargo.failures)
        assertEquals("1 passed; 1 failed; 0 ignored; 0 measured; 0 filtered out", cargo.summary)

        val go = Verification.parse(
            Verification.detect("go test ./...")!!,
            "Exit code 1 (3.0 s).\n--- FAIL: TestAdd (0.00s)\n    add_test.go:9: got 3, want 4\nFAIL\nFAIL\texample.com/m\t0.002s",
            isError = true,
        )
        assertEquals(listOf("TestAdd"), go.failures)

        val dotnet = Verification.parse(
            Verification.detect("dotnet test")!!,
            "Exit code 1 (20.0 s).\n  Failed Calc.Tests.AddsTwo [12 ms]\nFailed!  - Failed:     1, Passed:     9, Skipped:     0, Total:    10",
            isError = true,
        )
        assertEquals(listOf("Calc.Tests.AddsTwo"), dotnet.failures)
    }

    @Test
    fun `a pass, a timeout, and errors without test names`() {
        val pass = Verification.parse(Verification.detect("go test ./...")!!, "Exit code 0 (1.2 s).\nok  \texample.com/m\t0.002s", isError = false)
        assertEquals(true, pass.passed)
        assertEquals("Tests passed", Verification.title(pass))
        assertTrue(pass.failures.isEmpty() && pass.errors.isEmpty())

        val slow = Verification.parse(Verification.detect("npm run build")!!, "Stopped after 120s (timeout). If it needs longer, raise timeout_seconds.\nbuilding…", isError = true)
        assertNull(slow.passed)
        assertEquals("Build timed out", Verification.title(slow))

        val tsc = Verification.parse(
            Verification.detect("npx tsc --noEmit")!!,
            "Exit code 2 (4.0 s).\nsrc/a.ts(3,7): error TS2322: Type 'string' is not assignable to type 'number'.\nFound 1 error.",
            isError = true,
        )
        assertEquals(listOf("src/a.ts(3,7): error TS2322: Type 'string' is not assignable to type 'number'."), tsc.errors)

        // An older result without a duration, and output with colour codes.
        val old = Verification.parse(Verification.detect("pytest")!!, "Exit code 1.\n\u001B[31mFAILED\u001B[0m t.py::x", isError = true)
        assertNull(old.durationMs)
        assertEquals(listOf("t.py::x"), old.failures)
    }

    @Test
    fun `long failure lists are cut, with the full count kept`() {
        val out = "Exit code 1 (1.0 s).\n" + (1..20).joinToString("\n") { "FAILED t.py::test_$it" }
        val o = Verification.parse(Verification.detect("pytest")!!, out, isError = true)
        assertEquals(Verification.MAX_ITEMS, o.failures.size)
        assertEquals(20, o.failureCount)
    }

    @Test
    fun `a later run covers an earlier one only when it re-checks the same thing`() {
        fun covers(later: String, earlier: String) = Verification.covers(Verification.scope(later)!!, Verification.scope(earlier)!!)
        assertTrue(covers("pytest", "pytest"))
        assertTrue(covers("pytest", "pytest tests/test_a.py"), "a bare run runs everything")
        assertTrue(covers("pytest tests/test_a.py", "pytest tests/test_a.py::test_x"), "a test's file")
        assertTrue(covers("uv run pytest -q tests", "pytest tests/unit/test_a.py"), "a folder, wrappers and flags aside")
        assertTrue(covers("./gradlew test", "./gradlew :app:test"), "every project's task")
        assertTrue(covers("go test ./...", "go test ./pkg/parse"))
        assertTrue(covers("npm test", "npm test"))
        assertFalse(covers("pytest tests/test_a.py::test_x", "pytest"), "narrower")
        assertFalse(covers("pytest tests/test_b.py", "pytest tests/test_a.py"), "unrelated")
        assertFalse(covers("pytest tests/test_a.py", "pytest tests/test_a.py tests/test_b.py"), "one of two")
        assertFalse(covers("./gradlew :core:test", "./gradlew :app:test"))
        assertFalse(covers("cargo build", "cargo test"), "another kind")
        assertFalse(covers("jest", "pytest"), "another runner")
        assertNull(Verification.scope("ls -la"))
    }

    @Test
    fun `a flag's value is not read as a subcommand, script or target (#449)`() {
        assertEquals(Kind.BUILD, kind("npm --prefix web run build"))
        assertEquals(Kind.BUILD, kind("npm -C web run build"))
        assertEquals(Kind.TEST, kind("npm --prefix=web test"))
        assertEquals(Kind.TEST, kind("npm -w api test"))
        assertEquals(Kind.TEST, kind("pnpm --filter web test"))
        assertEquals(Kind.TEST, kind("pnpm -C web test"))
        assertEquals(Kind.TEST, kind("pnpm -w test"), "pnpm's -w takes no value")
        assertEquals(Kind.TEST, kind("yarn --cwd web test"))
        assertEquals(Kind.BUILD, kind("bun --filter web run build"))
        assertEquals(Kind.TEST, kind("go -C x test ./..."))
        assertEquals(Kind.BUILD, kind("make -C sub"))
        assertEquals(Kind.BUILD, kind("make -f other.mk"))
        assertEquals(Kind.TEST, kind("make -C sub test"))
        assertEquals(Kind.TEST, kind("cargo +nightly test"))
        assertEquals(Kind.CHECK, kind("cargo +stable clippy"))
        assertEquals(Kind.TEST, kind("cargo --manifest-path a/Cargo.toml test"))
        assertEquals(Kind.BUILD, kind("./gradlew -p app build"))
        assertNull(kind("./gradlew -x test"), "an excluded task isn't run")
        assertEquals(Kind.BUILD, kind("./gradlew build -x test"))
        assertEquals(Kind.TEST, kind("mvn -f sub/pom.xml test"))
        assertEquals(listOf("tests/a.py::t", "-k x"), Verification.scope("pytest tests/a.py::t -k x")?.targets)
        assertEquals(listOf("-k x", "tests"), Verification.scope("python -m pytest -k=x tests")?.targets)
        assertEquals(listOf("--prefix web", "test"), Verification.scope("npm --prefix web test")?.targets)
        assertEquals(listOf("+nightly", "test", "-p core"), Verification.scope("cargo +nightly test -p core")?.targets)
        assertEquals(listOf("--rootdir .", "tests"), Verification.scope("pytest --rootdir=. tests")?.targets)
    }

    @Test
    fun `a flag's value doesn't stand in for a path when a run covers another (#449)`() {
        fun covers(later: String, earlier: String) = Verification.covers(Verification.scope(later)!!, Verification.scope(earlier)!!)
        assertFalse(covers("pytest x", "pytest tests/a.py::t -k x"), "a path x isn't the filter -k x")
        assertTrue(covers("pytest tests/a.py -k x", "pytest tests/a.py::t -k x"))
        assertFalse(covers("pytest tests/a.py -k y", "pytest tests/a.py::t -k x"))
        assertFalse(covers("npm --prefix api test", "npm --prefix web test"), "another project")
        assertTrue(covers("npm --prefix web test", "npm --prefix=web test"))
        assertFalse(covers("npm --prefix web test", "npm --prefix web/sub test"), "a folder of a project isn't the project")
        assertFalse(covers("cargo test -p a", "cargo test -p b"))
    }

    @Test
    fun `python options before -m are skipped (#449)`() {
        assertEquals(Kind.TEST, kind("python -u -m pytest"))
        assertEquals(Kind.TEST, kind("python3 -B -X dev -W error -m pytest -x"))
        assertEquals(Kind.TEST, kind("python -um unittest"))
        assertEquals(Kind.TEST, kind("python -mpytest"))
        assertEquals(listOf("tests"), Verification.scope("python -u -m pytest -q tests")?.targets)
        assertNull(kind("python -c 'import x' -m pytest"), "-c runs its code; -m after it is the code's argument")
        assertNull(kind("python script.py -m pytest"), "a script's own -m")
        assertNull(kind("python -W -m pytest"), "-m here is -W's value")
    }

    @Test
    fun `redirects without spaces are dropped like spaced ones (#449)`() {
        assertEquals(Kind.TEST, kind("npm test>out.txt"))
        assertEquals(Kind.TEST, kind("npm test 2>&1"))
        assertEquals(Kind.TEST, kind("npm test 2>err.txt"))
        assertEquals(Kind.TEST, kind("pytest&>log"))
        assertEquals(Kind.TEST, kind("pytest>>log"))
        assertEquals(listOf("tests"), Verification.scope("pytest tests>log")?.targets)
        assertEquals(listOf("-k a>b"), Verification.scope("pytest -k 'a>b'")?.targets?.map { it.replace("'", "") }, "a quoted > isn't a redirect")
    }

    @Test
    fun `Windows program paths and extensions are stripped (#449)`() {
        assertEquals(Kind.TEST, kind("C:\\tools\\gradlew test"))
        assertEquals(Kind.TEST, kind("gradlew.bat test"))
        assertEquals(Kind.BUILD, kind(".\\gradlew.bat assembleDebug"))
        assertEquals(Kind.TEST, kind("npm.cmd test"))
        assertEquals(Kind.TEST, kind("C:\\Python312\\python.exe -m pytest"))
    }
}
