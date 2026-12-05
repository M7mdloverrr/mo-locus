package dev.locus.core.agent

import dev.locus.core.agent.tools.Workspace
import dev.locus.core.agent.tools.codeTools
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * project_info's whole output for representative projects. The model reads this text, so it is pinned byte for
 * byte. Each fixture gives every file extension a different count: the "Files by extension" line orders ties by
 * the file system's listing order.
 */
class ProjectInfoOutputTest {
    private val base: File = Files.createTempDirectory("locus").toFile()
    private val ws = Workspace(File(base, "workspace"), File(base, "trash"))
    private val tools = ToolRegistry(codeTools(ws))

    @AfterTest
    fun cleanup() {
        base.deleteRecursively()
    }

    private suspend fun info(path: String? = null): String {
        val args = JsonObject(listOfNotNull(path?.let { "path" to JsonPrimitive(it) }).toMap())
        return tools["project_info"]!!.execute(args).content
    }

    private fun write(path: String, text: String = "") = ws.resolve(path).apply { parentFile?.mkdirs(); writeText(text) }

    private fun pad(folder: String, ext: String, count: Int) = repeat(count) { write("$folder/pad$it.$ext") }

    @Test
    fun `node projects by package manager`() = runTest {
        write("web/package.json", """{"name":"web","scripts":{"build":"vite build","test":"vitest","dev":"vite"}}""")
        write("web/tsconfig.json", "{}")
        write("web/pnpm-lock.yaml")
        write("web/AGENTS.md", "rules")
        write("web/README.md", "readme")
        write("web/docs/guide.md")
        pad("web/src", "ts", 4)
        ws.resolve("web/.git").mkdirs()
        assertEquals(
            "Project web: Node.js (pnpm).\n" +
                "Files by extension (dependency and build folders skipped): ts 4, md 3, json 2, yaml 1\n" +
                "Read first: AGENTS.md, README.md (the project's own instructions and conventions).\n" +
                "\n" +
                "## Node.js (pnpm)\n" +
                "- Toolchain: apk add nodejs npm && npm install -g pnpm\n" +
                "- Dependencies: cd /workspace/web && pnpm install (not installed yet)\n" +
                "- Scripts (run with `pnpm <name>`):\n" +
                "    build: vite build\n" +
                "    test: vitest\n" +
                "    dev: vite\n" +
                "- Test: cd /workspace/web && pnpm test\n" +
                "- Dev server: start it with linux_service_start, not run_command, then open http://localhost:PORT with browser_open.\n" +
                "- TypeScript: type-check with cd /workspace/web && npx tsc --noEmit\n" +
                "\n" +
                "## Version control\n" +
                "- Git repository at web. See changes with git_inspect (status, diff, log). Commit only when the user asks.\n" +
                "\n" +
                "After changing code, run the project's test or build command with run_command and fix what fails before saying it's done.",
            info("web"),
        )

        write("yarnapp/package.json", """{"name":"y"}""")
        write("yarnapp/.eslintrc.json", "{}")
        write("yarnapp/yarn.lock")
        write("yarnapp/node_modules/dep/index.js")
        pad("yarnapp", "js", 3)
        assertEquals(
            "Project yarnapp: Node.js (yarn).\n" +
                "Files by extension (dependency and build folders skipped): js 3, json 2, lock 1\n" +
                "\n" +
                "## Node.js (yarn)\n" +
                "- Toolchain: apk add nodejs yarn\n" +
                "- Dependencies: cd /workspace/yarnapp && yarn install (node_modules exists)\n" +
                "- No scripts in package.json.\n" +
                "\n" +
                "## Version control\n" +
                "- Not a git repository.\n" +
                "\n" +
                "After changing code, run the project's test or build command with run_command and fix what fails before saying it's done.",
            info("yarnapp"),
        )

        write("bunapp/package.json", "{ not json")
        write("bunapp/extra.json", "{}")
        write("bunapp/bun.lock")
        pad("bunapp", "js", 3)
        assertEquals(
            "Project bunapp: Node.js (bun).\n" +
                "Files by extension (dependency and build folders skipped): js 3, json 2, lock 1\n" +
                "\n" +
                "## Node.js (bun)\n" +
                "- Toolchain: bun has no musl build for every phone; try npm instead (apk add nodejs npm)\n" +
                "- Dependencies: cd /workspace/bunapp && bun install (not installed yet)\n" +
                "- No scripts in package.json.\n" +
                "\n" +
                "## Version control\n" +
                "- Not a git repository.\n" +
                "\n" +
                "After changing code, run the project's test or build command with run_command and fix what fails before saying it's done.",
            info("bunapp"),
        )

        write("npmapp/package.json", """{"scripts":{"start":"node .","lint":"eslint ."}}""")
        assertEquals(
            "Project npmapp: Node.js (npm).\n" +
                "Files by extension (dependency and build folders skipped): json 1\n" +
                "\n" +
                "## Node.js (npm)\n" +
                "- Toolchain: apk add nodejs npm\n" +
                "- Dependencies: cd /workspace/npmapp && npm install (not installed yet)\n" +
                "- Scripts (run with `npm run <name>`):\n" +
                "    start: node .\n" +
                "    lint: eslint .\n" +
                "- Dev server: start it with linux_service_start, not run_command, then open http://localhost:PORT with browser_open.\n" +
                "\n" +
                "## Version control\n" +
                "- Not a git repository.\n" +
                "\n" +
                "After changing code, run the project's test or build command with run_command and fix what fails before saying it's done.",
            info("npmapp"),
        )
    }

    @Test
    fun `python projects by tool`() = runTest {
        write("uvapp/pyproject.toml", "[project]\nname = \"u\"\ndependencies = [\"pytest\"]\n[tool.uv]\n")
        write("uvapp/requirements.txt", "requests\n")
        write("uvapp/notes.txt")
        pad("uvapp", "py", 3)
        assertEquals(
            "Project uvapp: Python (uv).\n" +
                "Files by extension (dependency and build folders skipped): py 3, txt 2, toml 1\n" +
                "\n" +
                "## Python (uv)\n" +
                "- Toolchain: apk add python3 py3-pip uv\n" +
                "- Alpine's Python is externally managed: make a virtualenv first, cd /workspace/uvapp && python3 -m venv .venv && . .venv/bin/activate, then pip install -r requirements.txt\n" +
                "- Packages with C extensions may not have musl wheels; if a build fails, install the Alpine package (e.g. apk add py3-numpy) or apk add build-base python3-dev.\n" +
                "- Test: cd /workspace/uvapp && . .venv/bin/activate && python -m pytest -q\n" +
                "\n" +
                "## Version control\n" +
                "- Not a git repository.\n" +
                "\n" +
                "After changing code, run the project's test or build command with run_command and fix what fails before saying it's done.",
            info("uvapp"),
        )

        write("poetryapp/pyproject.toml", "[tool.poetry]\nname = \"p\"\n")
        write("poetryapp/ruff.toml")
        write("poetryapp/poetry.lock")
        pad("poetryapp", "py", 3)
        assertEquals(
            "Project poetryapp: Python (poetry).\n" +
                "Files by extension (dependency and build folders skipped): py 3, toml 2, lock 1\n" +
                "\n" +
                "## Python (poetry)\n" +
                "- Toolchain: apk add python3 py3-pip poetry\n" +
                "- Alpine's Python is externally managed: make a virtualenv first, cd /workspace/poetryapp && python3 -m venv .venv && . .venv/bin/activate, then poetry install\n" +
                "- Packages with C extensions may not have musl wheels; if a build fails, install the Alpine package (e.g. apk add py3-numpy) or apk add build-base python3-dev.\n" +
                "- Test: cd /workspace/poetryapp && python3 -m unittest discover\n" +
                "\n" +
                "## Version control\n" +
                "- Not a git repository.\n" +
                "\n" +
                "After changing code, run the project's test or build command with run_command and fix what fails before saying it's done.",
            info("poetryapp"),
        )

        write("pipapp/setup.py")
        write("pipapp/tests/test_a.py")
        assertEquals(
            "Project pipapp: Python (pip).\n" +
                "Files by extension (dependency and build folders skipped): py 2\n" +
                "\n" +
                "## Python (pip)\n" +
                "- Toolchain: apk add python3 py3-pip\n" +
                "- Alpine's Python is externally managed: make a virtualenv first, cd /workspace/pipapp && python3 -m venv .venv && . .venv/bin/activate, then pip install -e .\n" +
                "- Packages with C extensions may not have musl wheels; if a build fails, install the Alpine package (e.g. apk add py3-numpy) or apk add build-base python3-dev.\n" +
                "- Test: cd /workspace/pipapp && . .venv/bin/activate && python -m pytest -q\n" +
                "\n" +
                "## Version control\n" +
                "- Not a git repository.\n" +
                "\n" +
                "After changing code, run the project's test or build command with run_command and fix what fails before saying it's done.",
            info("pipapp"),
        )

        write("reqapp/requirements.txt", "flask\npytest\n")
        assertEquals(
            "Project reqapp: Python (pip).\n" +
                "Files by extension (dependency and build folders skipped): txt 1\n" +
                "\n" +
                "## Python (pip)\n" +
                "- Toolchain: apk add python3 py3-pip\n" +
                "- Alpine's Python is externally managed: make a virtualenv first, cd /workspace/reqapp && python3 -m venv .venv && . .venv/bin/activate, then pip install -r requirements.txt\n" +
                "- Packages with C extensions may not have musl wheels; if a build fails, install the Alpine package (e.g. apk add py3-numpy) or apk add build-base python3-dev.\n" +
                "- Test: cd /workspace/reqapp && . .venv/bin/activate && python -m pytest -q\n" +
                "\n" +
                "## Version control\n" +
                "- Not a git repository.\n" +
                "\n" +
                "After changing code, run the project's test or build command with run_command and fix what fails before saying it's done.",
            info("reqapp"),
        )

        write("pipfile/Pipfile")
        write("pipfile/conftest.py")
        write("pipfile/app.py")
        assertEquals(
            "Project pipfile: Python (pip).\n" +
                "Files by extension (dependency and build folders skipped): py 2, (none) 1\n" +
                "\n" +
                "## Python (pip)\n" +
                "- Toolchain: apk add python3 py3-pip\n" +
                "- Alpine's Python is externally managed: make a virtualenv first, cd /workspace/pipfile && python3 -m venv .venv && . .venv/bin/activate, then pip install -e .\n" +
                "- Packages with C extensions may not have musl wheels; if a build fails, install the Alpine package (e.g. apk add py3-numpy) or apk add build-base python3-dev.\n" +
                "- Test: cd /workspace/pipfile && . .venv/bin/activate && python -m pytest -q\n" +
                "\n" +
                "## Version control\n" +
                "- Not a git repository.\n" +
                "\n" +
                "After changing code, run the project's test or build command with run_command and fix what fails before saying it's done.",
            info("pipfile"),
        )
    }

    @Test
    fun `gradle projects with and without the wrapper`() = runTest {
        write("droid/build.gradle.kts", "plugins { id(\"com.android.application\") }")
        write("droid/settings.gradle.kts")
        write("droid/gradlew")
        assertEquals(
            "Project droid: Gradle (Android).\n" +
                "Files by extension (dependency and build folders skipped): kts 2, (none) 1\n" +
                "\n" +
                "## Gradle (Android)\n" +
                "- Toolchain: apk add openjdk21-jdk\n" +
                "- Build: cd /workspace/droid && ./gradlew build    Test: cd /workspace/droid && ./gradlew test (gradle is slow on a phone: give run_command a long timeout_seconds)\n" +
                "- Android apps need the Android SDK, which isn't available in Al-Musaed's Linux; edit the code here, and build it on a computer or in CI.\n" +
                "\n" +
                "## Version control\n" +
                "- Not a git repository.\n" +
                "\n" +
                "After changing code, run the project's test or build command with run_command and fix what fails before saying it's done.",
            info("droid"),
        )

        write("droidapp/settings.gradle")
        write("droidapp/app/build.gradle", "apply plugin: 'com.android.library'")
        assertEquals(
            "Project droidapp: Gradle (Android).\n" +
                "Files by extension (dependency and build folders skipped): gradle 2\n" +
                "\n" +
                "## Gradle (Android)\n" +
                "- Toolchain: apk add openjdk21-jdk gradle\n" +
                "- Build: cd /workspace/droidapp && gradle build    Test: cd /workspace/droidapp && gradle test (gradle is slow on a phone: give run_command a long timeout_seconds)\n" +
                "- Android apps need the Android SDK, which isn't available in Al-Musaed's Linux; edit the code here, and build it on a computer or in CI.\n" +
                "\n" +
                "## Version control\n" +
                "- Not a git repository.\n" +
                "\n" +
                "After changing code, run the project's test or build command with run_command and fix what fails before saying it's done.",
            info("droidapp"),
        )

        write("jvm/build.gradle", "apply plugin: 'java'")
        assertEquals(
            "Project jvm: Gradle.\n" +
                "Files by extension (dependency and build folders skipped): gradle 1\n" +
                "\n" +
                "## Gradle\n" +
                "- Toolchain: apk add openjdk21-jdk gradle\n" +
                "- Build: cd /workspace/jvm && gradle build    Test: cd /workspace/jvm && gradle test (gradle is slow on a phone: give run_command a long timeout_seconds)\n" +
                "\n" +
                "## Version control\n" +
                "- Not a git repository.\n" +
                "\n" +
                "After changing code, run the project's test or build command with run_command and fix what fails before saying it's done.",
            info("jvm"),
        )
    }

    @Test
    fun `many build systems at the workspace root`() = runTest {
        write("pom.xml")
        write("Cargo.toml")
        write("wrangler.toml")
        pad("mods", "mod", 2)
        write("go.mod")
        write("CMakeLists.txt")
        pad("txt", "txt", 3)
        write("Makefile", "all: build\nbuild:\n\tcc main.c\n.PHONY: all\ntest :\nX := 1\nbuild: again\n")
        write("Gemfile")
        write("Rakefile")
        write("README")
        write("LICENSE")
        write("composer.json", "{}")
        write("deno.json", "{}")
        pad("json", "json", 4)
        write("pubspec.yaml")
        pad("yaml", "yaml", 6)
        write("App.csproj")
        pad("cs", "csproj", 7)
        write("CLAUDE.md")
        write("CONTRIBUTING.md")
        pad("docs", "md", 7)
        write(".cursorrules")
        assertEquals(
            "Project at the workspace root: Maven, Rust (cargo), Go, CMake, Make, Ruby (bundler), PHP (composer), Deno, Cloudflare (wrangler), Dart / Flutter, .NET.\n" +
                "Files by extension (dependency and build folders skipped): md 9, csproj 8, yaml 7, json 6, (none) 5, txt 4, mod 3, toml 2\n" +
                "Read first: CLAUDE.md, .cursorrules, CONTRIBUTING.md, README (the project's own instructions and conventions).\n" +
                "\n" +
                "## Maven\n" +
                "- Toolchain: apk add openjdk21-jdk maven\n" +
                "- Build: mvn -q package    Test: mvn -q test\n" +
                "\n" +
                "## Rust (cargo)\n" +
                "- Toolchain: apk add cargo (or rust cargo)\n" +
                "- Build: cargo build    Test: cargo test    Check fast: cargo check\n" +
                "\n" +
                "## Go\n" +
                "- Toolchain: apk add go\n" +
                "- Build: go build ./...    Test: go test ./...    Vet: go vet ./...\n" +
                "\n" +
                "## CMake\n" +
                "- Toolchain: apk add build-base cmake\n" +
                "- Build: cmake -B build && cmake --build build    Test: ctest --test-dir build\n" +
                "\n" +
                "## Make\n" +
                "- Toolchain: apk add make build-base\n" +
                "- Targets: all, build, test\n" +
                "- Run: make <target>\n" +
                "\n" +
                "## Ruby (bundler)\n" +
                "- Toolchain: apk add ruby ruby-bundler ruby-dev build-base\n" +
                "- Dependencies: bundle install\n" +
                "- Tasks: bundle exec rake -T\n" +
                "\n" +
                "## PHP (composer)\n" +
                "- Toolchain: apk add php composer\n" +
                "- Dependencies: composer install\n" +
                "\n" +
                "## Deno\n" +
                "- Deno has no official musl build; it may not run in Al-Musaed's Linux.\n" +
                "\n" +
                "## Cloudflare (wrangler)\n" +
                "- wrangler needs Cloudflare's workerd, which is built for glibc, so wrangler deploy, dev and pages deploy fail in Al-Musaed's Alpine Linux. Build the site here, then publish the output folder with cloudflare_deploy_static.\n" +
                "\n" +
                "## Dart / Flutter\n" +
                "- The Flutter and Dart SDKs need glibc and don't run in Al-Musaed's Alpine Linux; edit the code here and build it elsewhere.\n" +
                "\n" +
                "## .NET\n" +
                "- Toolchain: apk add dotnet8-sdk (not available on every architecture)\n" +
                "- Build: dotnet build    Test: dotnet test\n" +
                "\n" +
                "## Version control\n" +
                "- Not a git repository.\n" +
                "\n" +
                "After changing code, run the project's test or build command with run_command and fix what fails before saying it's done.",
            info(),
        )
    }

    @Test
    fun `make, static sites, deno, flutter, dotnet and nothing recognised`() = runTest {
        write("mk/makefile", "# no targets\n")
        assertEquals(
            "Project mk: Make.\n" +
                "Files by extension (dependency and build folders skipped): (none) 1\n" +
                "\n" +
                "## Make\n" +
                "- Toolchain: apk add make build-base\n" +
                "- Targets: (none found)\n" +
                "- Run: cd /workspace/mk && make <target>\n" +
                "\n" +
                "## Version control\n" +
                "- Not a git repository.\n" +
                "\n" +
                "After changing code, run the project's test or build command with run_command and fix what fails before saying it's done.",
            info("mk"),
        )

        write("site/index.html", "<h1>hi</h1>")
        pad("site", "css", 2)
        assertEquals(
            "Project site: Static website.\n" +
                "Files by extension (dependency and build folders skipped): css 2, html 1\n" +
                "\n" +
                "## Static website\n" +
                "- Preview: linux_service_start with `python3 -m http.server 8000` (after apk add python3) in this folder, then browser_open http://localhost:8000\n" +
                "\n" +
                "## Version control\n" +
                "- Not a git repository.\n" +
                "\n" +
                "After changing code, run the project's test or build command with run_command and fix what fails before saying it's done.",
            info("site"),
        )

        write("sitewithnode/index.html")
        write("sitewithnode/package.json", "{}")
        write("sitewithnode/jsconfig.json", "{}")
        pad("sitewithnode", "js", 3)
        assertEquals(
            "Project sitewithnode: Node.js (npm).\n" +
                "Files by extension (dependency and build folders skipped): js 3, json 2, html 1\n" +
                "\n" +
                "## Node.js (npm)\n" +
                "- Toolchain: apk add nodejs npm\n" +
                "- Dependencies: cd /workspace/sitewithnode && npm install (not installed yet)\n" +
                "- No scripts in package.json.\n" +
                "\n" +
                "## Version control\n" +
                "- Not a git repository.\n" +
                "\n" +
                "After changing code, run the project's test or build command with run_command and fix what fails before saying it's done.",
            info("sitewithnode"),
        )

        write("denoapp/deno.jsonc")
        assertEquals(
            "Project denoapp: Deno.\n" +
                "Files by extension (dependency and build folders skipped): jsonc 1\n" +
                "\n" +
                "## Deno\n" +
                "- Deno has no official musl build; it may not run in Al-Musaed's Linux.\n" +
                "\n" +
                "## Version control\n" +
                "- Not a git repository.\n" +
                "\n" +
                "After changing code, run the project's test or build command with run_command and fix what fails before saying it's done.",
            info("denoapp"),
        )

        write("flutter/pubspec.yaml")
        assertEquals(
            "Project flutter: Dart / Flutter.\n" +
                "Files by extension (dependency and build folders skipped): yaml 1\n" +
                "\n" +
                "## Dart / Flutter\n" +
                "- The Flutter and Dart SDKs need glibc and don't run in Al-Musaed's Alpine Linux; edit the code here and build it elsewhere.\n" +
                "\n" +
                "## Version control\n" +
                "- Not a git repository.\n" +
                "\n" +
                "After changing code, run the project's test or build command with run_command and fix what fails before saying it's done.",
            info("flutter"),
        )

        write("dotnet/App.sln")
        assertEquals(
            "Project dotnet: .NET.\n" +
                "Files by extension (dependency and build folders skipped): sln 1\n" +
                "\n" +
                "## .NET\n" +
                "- Toolchain: apk add dotnet8-sdk (not available on every architecture)\n" +
                "- Build: cd /workspace/dotnet && dotnet build    Test: cd /workspace/dotnet && dotnet test\n" +
                "\n" +
                "## Version control\n" +
                "- Not a git repository.\n" +
                "\n" +
                "After changing code, run the project's test or build command with run_command and fix what fails before saying it's done.",
            info("dotnet"),
        )

        write("cf/wrangler.json")
        assertEquals(
            "Project cf: Cloudflare (wrangler).\n" +
                "Files by extension (dependency and build folders skipped): json 1\n" +
                "\n" +
                "## Cloudflare (wrangler)\n" +
                "- wrangler needs Cloudflare's workerd, which is built for glibc, so wrangler deploy, dev and pages deploy fail in Al-Musaed's Alpine Linux. Build the site here, then publish the output folder with cloudflare_deploy_static.\n" +
                "\n" +
                "## Version control\n" +
                "- Not a git repository.\n" +
                "\n" +
                "After changing code, run the project's test or build command with run_command and fix what fails before saying it's done.",
            info("cf"),
        )

        write("ruby/Gemfile")
        assertEquals(
            "Project ruby: Ruby (bundler).\n" +
                "Files by extension (dependency and build folders skipped): (none) 1\n" +
                "\n" +
                "## Ruby (bundler)\n" +
                "- Toolchain: apk add ruby ruby-bundler ruby-dev build-base\n" +
                "- Dependencies: cd /workspace/ruby && bundle install\n" +
                "\n" +
                "## Version control\n" +
                "- Not a git repository.\n" +
                "\n" +
                "After changing code, run the project's test or build command with run_command and fix what fails before saying it's done.",
            info("ruby"),
        )

        write("notes/a.txt", "x")
        assertEquals(
            "Project notes: no build system recognised.\n" +
                "Files by extension (dependency and build folders skipped): txt 1\n" +
                "\n" +
                "## Version control\n" +
                "- Not a git repository.\n" +
                "\n" +
                "After changing code, run the project's test or build command with run_command and fix what fails before saying it's done.",
            info("notes"),
        )

        ws.resolve("empty").mkdirs()
        assertEquals(
            "Project empty: no build system recognised.\n" +
                "Files by extension (dependency and build folders skipped): none\n" +
                "\n" +
                "## Version control\n" +
                "- Not a git repository.\n" +
                "\n" +
                "After changing code, run the project's test or build command with run_command and fix what fails before saying it's done.",
            info("empty"),
        )
    }
}
