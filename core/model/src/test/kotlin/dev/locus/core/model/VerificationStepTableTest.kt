package dev.locus.core.model

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * How [Verification] classifies one step of a command line, against what it said when that was one `when`
 * over the program name: every program it knows (and near misses), each alone and with every word any
 * branch looks at, alone, in pairs, after flags and behind `run`; then paths, wrappers, env assignments,
 * case, whitespace, chains, pipes and redirections. Records [Verification.detect], [Verification.scope]
 * and [Verification.exitTrusted] for each line.
 */
class VerificationStepTableTest {
    /** Every program the classifier knows, taken from its source when it was a `when`. */
    private val programs = listOf(
        "gradlew", "gradle", "npm", "pnpm", "yarn", "bun", "jest", "vitest", "mocha", "tsc", "eslint", "pytest", "py.test", "python",
        "python3", "cargo", "go", "mvn", "mvnw", "make", "ctest", "cmake", "dotnet", "rspec", "rake", "phpunit",
    )

    /** Programs close to known ones that it doesn't know (and `gradlew.bat`, known since #449: Windows extensions are stripped). */
    private val nearMisses = listOf("Gradle", "gradlew.bat", "NPM", "python3.12", "py", "node", "cargo-test", "gmake", "ruby", "x")

    /** Every word any branch compares an argument with, and near misses of them. */
    private val words = listOf(
        "test", "check", "testDebugUnitTest", "testing", "unitTest", "connectedAndroidTest", "build", "assemble", "assembleRelease",
        "compile", "compileKotlin", "lint", "lintDebug", "linter", "run", "run-script", "test:unit", "t", "build:prod", "typecheck", "tsc",
        "nextest", "clippy", "vet", "verify", "install", "package", "all", "spec", "pytest", "unittest", ":app:test", ":app:assembleDebug",
        "app:lintDebug", "x:check", "clean", "Test", "TEST", "Build", "tests", "builder", "assembl", "checkstyle", "t:", "",
    )

    /** The words tried in pairs: the ones whose order or combination decides the outcome. */
    private val pairWords = listOf("test", "build", "lint", "run", "check", "install", "package", "all")

    private val edges = listOf(
        "", " ", "\t", "\n", "&&", ";", "||", "  gradlew   test  ", "gradlew\ttest", "gradlew\ntest", "./gradlew test", "/usr/bin/make",
        "../tools/gradlew build", "a/b/c/pytest", "vendor/bin/phpunit --filter X", "C:\\tools\\gradlew test", "gradlew -x test",
        "gradlew --tests Foo", "gradlew --tests=Foo test", "gradlew -Pa=b", "gradlew :a:b:c:testFooTest", "gradlew :", "gradlew ::",
        "gradlew test:", "npm", "npm run", "npm run-script", "npm -s test", "npm --prefix web run build", "npm run -- test", "yarn test:",
        "yarn tests", "bun t", "pnpm exec vitest", "npx jest", "npx --yes tsc", "python -m", "python -m pytest", "python -m unittest",
        "python -u -m pytest", "python -mpytest", "python pytest", "python3 -m pytest tests/a.py::t -k x", "python -m http.server",
        "cargo", "cargo -q test", "cargo +nightly test", "cargo nextest run", "go", "go test ./...", "go -C x test", "mvn",
        "mvn -pl core clean install", "mvn org.apache:plugin:test", "mvnw verify", "make", "make -j4", "make -C sub", "make -C sub test",
        "make all test", "make test build", "make clean", "cmake", "cmake -B build", "cmake --build build", "cmake -S . --build",
        "cmake --build=x", "dotnet", "dotnet build", "dotnet test x.sln", "dotnet run", "rake", "rake -T", "rake spec", "rake db:test",
        "rake db:migrate", "ctest -j8", "rspec spec/a_spec.rb", "eslint .", "tsc --noEmit", "jest --watch", "mocha", "phpunit",
        // Wrappers and env assignments that the normalisation strips, and ones it doesn't.
        "CI=1 npm test", "A=1 B=2 timeout 60 ./gradlew check", "timeout 60 pytest", "time make", "env pytest", "exec go test",
        "uv run pytest", "poetry run pytest -q", "pipenv run python -m pytest", "bundle exec rake", "pnpm exec jest", "npx npx jest",
        "sudo make", "nice pytest", "env A=1 pytest", "time timeout 5 cargo test", "1A=2 pytest", "A= pytest", "timeout pytest",
        // Chains, pipes and redirections.
        "cd app && ./gradlew test", "cd x; pytest", "npm test || true", "npm test | tail -50", "npm test 2>&1 | tail", "npm test > out.txt",
        "npm test>out.txt", "pytest; echo done", "pytest;", "pytest && echo ok", "make && make test", "make test && make", "go vet ./... && go build",
        "cargo build\ncargo test", "set -o pipefail; npm test | tail", "set -eo pipefail && pytest | tee log", "echo 'npm test' | sh",
        "echo \"a && b\"; cargo check", "ls -la", "git status", "npm install", "echo test", "cat build", "gradlew test | grep FAIL; echo",
    )

    private val corpus: List<String> = buildList {
        for (p in programs) {
            add(p)
            for (w in words) add("$p $w")
            for (w in pairWords) add("$p -q $w")
            for (a in pairWords) for (b in pairWords) add("$p $a $b")
            for (w in listOf("test", "build", "lint", "check", "typecheck", "t")) add("$p run $w extra")
            for (m in listOf("pytest", "unittest", "test", "")) add("$p -m $m")
        }
        for (p in nearMisses) {
            add(p)
            for (w in words) add("$p $w")
            add("$p -m pytest")
        }
        addAll(edges)
    }

    private fun show(s: String) = s.replace("\\", "\\\\").replace("\n", "\\n").replace("\t", "\\t")

    @Test
    fun everyStepIsClassifiedAsBefore() {
        val out = StringBuilder()
        for (line in corpus) {
            val d = Verification.detect(line)
            val s = Verification.scope(line)
            out.append("[${show(line)}] => $d | ${s?.targets} | ${Verification.exitTrusted(line)}\n")
        }
        val golden = javaClass.getResource("/verification-steps-golden.txt")!!.readText()
        assertEquals(golden, out.toString())
    }
}
