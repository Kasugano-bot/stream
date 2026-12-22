package io.github.kasuganobot.stream.scripts

import java.io.File
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LocalCiScriptTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private data class CommandResult(
        val exitCode: Int,
        val output: String
    )

    private data class IsolatedRepoEnv(
        val repoDir: File,
        val bareOriginDir: File,
        val binDir: File,
        val fakeAndroidSdkDir: File,
        val gradlewLog: File,
        val ghLog: File,
        val commitA: String
    )

    private fun locateLocalCiScript(): File {
        val candidates = listOf(
            File("scripts/local-ci.sh"),
            File("../scripts/local-ci.sh")
        )
        return candidates.firstOrNull { it.isFile }
            ?: error("Unable to locate scripts/local-ci.sh from cwd=${File(".").absolutePath}")
    }

    private fun runExec(
        workDir: File,
        command: List<String>,
        extraEnv: Map<String, String> = emptyMap()
    ): CommandResult {
        val pb = ProcessBuilder(command)
            .directory(workDir)
            .redirectErrorStream(true)
        pb.environment().putAll(extraEnv)
        val process = pb.start()
        val output = process.inputStream.bufferedReader(Charsets.UTF_8).readText()
        val finished = process.waitFor(30, TimeUnit.SECONDS)
        if (!finished) {
            process.destroyForcibly()
            error("Command timed out: $command\nOutput:\n$output")
        }
        return CommandResult(process.exitValue(), output)
    }

    private fun git(repoDir: File, vararg args: String): String {
        val res = runExec(repoDir, listOf("git") + args.toList())
        assertEquals("git ${args.joinToString(" ")} failed:\n${res.output}", 0, res.exitCode)
        return res.output.trim()
    }

    private fun createIsolatedRepo(): IsolatedRepoEnv {
        val root = tempFolder.newFolder("ci_repo_${System.nanoTime()}")
        val bareOrigin = File(root, "origin.git").apply { mkdirs() }
        val repoDir = File(root, "repo").apply { mkdirs() }
        val binDir = File(root, "bin").apply { mkdirs() }
        val fakeSdk = File(root, "android-sdk")
        val toolsDir = File(fakeSdk, "build-tools/test-tools").apply { mkdirs() }
        val gradlewLog = File(root, "gradlew.log")
        val ghLog = File(root, "gh.log")

        git(bareOrigin, "init", "--bare", "--initial-branch=main")
        git(repoDir, "init", "--initial-branch=main")
        git(repoDir, "config", "user.name", "PureStream Test")
        git(repoDir, "config", "user.email", "test@purestream.local")
        git(repoDir, "remote", "add", "origin", bareOrigin.absolutePath)

        // Copy real scripts/local-ci.sh into temp repo
        val scriptTarget = File(repoDir, "scripts/local-ci.sh").apply {
            parentFile?.mkdirs()
        }
        locateLocalCiScript().copyTo(scriptTarget, overwrite = true)
        scriptTarget.setExecutable(true)

        // Minimal .gitignore matching real project for dist/ and build/
        File(repoDir, ".gitignore").writeText("dist/\napp/build/\nkeystore.properties\n")

        // Minimal app/build.gradle.kts so read_default_version_name & buildToolsVersion work
        File(repoDir, "app/build.gradle.kts").apply {
            parentFile?.mkdirs()
            writeText(
                """
                android {
                    buildToolsVersion = "test-tools"
                    defaultConfig {
                        versionName = (project.findProperty("appVersionName") as? String) ?: "1.0.0"
                    }
                }
                """.trimIndent()
            )
        }

        // Minimal CHANGELOG.md
        File(repoDir, "CHANGELOG.md").writeText(
            """
            # Changelog

            ## [1.0.0] - 2026-12-22
            - Initial test release
            """.trimIndent()
        )

        // Stub gradlew that logs invocation and produces a valid ZIP-magic APK
        val gradlewStub = File(repoDir, "gradlew").apply {
            writeText(
                """
                #!/usr/bin/env bash
                set -euo pipefail
                printf '%s\n' "$*" >> "${gradlewLog.absolutePath}"
                mkdir -p app/build/outputs/apk/release
                printf '\x50\x4b\x03\x04TEST_APK_PAYLOAD' > app/build/outputs/apk/release/app-release.apk
                """.trimIndent()
            )
            setExecutable(true)
        }
        assertTrue(gradlewStub.canExecute())

        // Stub zipalign & apksigner inside fake Android SDK build-tools
        File(toolsDir, "zipalign").apply {
            writeText(
                """
                #!/usr/bin/env bash
                echo "Verification succesful"
                exit 0
                """.trimIndent()
            )
            setExecutable(true)
        }
        File(toolsDir, "apksigner").apply {
            writeText(
                """
                #!/usr/bin/env bash
                echo "Verifies"
                echo "Verified using v1 scheme (JAR signing): false"
                echo "Verified using v2 scheme (APK Signature Scheme v2): true"
                echo "Verified using v3 scheme (APK Signature Scheme v3): true"
                exit 0
                """.trimIndent()
            )
            setExecutable(true)
        }

        // Stub gh CLI driven by STUB_GH_RELEASE_STATE env var (missing | exists | auth_error)
        File(binDir, "gh").apply {
            writeText(
                """
                #!/usr/bin/env bash
                set -euo pipefail
                printf '%s\n' "$*" >> "${ghLog.absolutePath}"
                if [[ "${'$'}1" == "release" && "${'$'}2" == "view" ]]; then
                  state="${'$'}{STUB_GH_RELEASE_STATE:-missing}"
                  if [[ "${'$'}*" == *"--json url"* ]]; then
                    echo "https://github.com/test/stream/releases/tag/${'$'}3"
                    exit 0
                  fi
                  case "${'$'}state" in
                    exists)
                      echo '{"tagName":"'"${'$'}3"'","assets":[{"name":"PureStream-'"${'$'}3"'-universal-release.apk"}]}'
                      exit 0
                      ;;
                    missing)
                      echo "release not found" >&2
                      exit 1
                      ;;
                    auth_error)
                      echo "HTTP 401: Bad credentials (https://api.github.com/repos/test/stream/releases/tags/${'$'}3)" >&2
                      exit 1
                      ;;
                  esac
                fi
                if [[ "${'$'}1" == "release" && "${'$'}2" == "upload" ]]; then
                  exit 0
                fi
                if [[ "${'$'}1" == "release" && "${'$'}2" == "create" ]]; then
                  exit 0
                fi
                echo "Unexpected gh args: $*" >&2
                exit 1
                """.trimIndent()
            )
            setExecutable(true)
        }

        git(repoDir, "add", ".")
        git(repoDir, "commit", "-m", "Commit A: initial release")
        val commitA = git(repoDir, "rev-parse", "HEAD")
        git(repoDir, "push", "-u", "origin", "main")

        return IsolatedRepoEnv(
            repoDir = repoDir,
            bareOriginDir = bareOrigin,
            binDir = binDir,
            fakeAndroidSdkDir = fakeSdk,
            gradlewLog = gradlewLog,
            ghLog = ghLog,
            commitA = commitA
        )
    }

    private fun runLocalCiRelease(
        env: IsolatedRepoEnv,
        ghReleaseState: String,
        vararg args: String
    ): CommandResult {
        val currentPath = System.getenv("PATH").orEmpty()
        return runExec(
            workDir = env.repoDir,
            command = listOf("bash", "./scripts/local-ci.sh", "release") + args.toList(),
            extraEnv = mapOf(
                "PATH" to "${env.binDir.absolutePath}:$currentPath",
                "ANDROID_HOME" to env.fakeAndroidSdkDir.absolutePath,
                "ANDROID_SDK_ROOT" to env.fakeAndroidSdkDir.absolutePath,
                "STUB_GH_RELEASE_STATE" to ghReleaseState
            )
        )
    }

    @Test
    fun `release aborts before build or upload when local tag points to older commit A while HEAD is commit B`() {
        val env = createIsolatedRepo()
        git(env.repoDir, "tag", "-a", "v1.0.0", "-m", "Release v1.0.0")
        git(env.repoDir, "push", "origin", "v1.0.0")

        // Advance HEAD to commit B
        File(env.repoDir, "feature.txt").writeText("commit B change\n")
        git(env.repoDir, "add", "feature.txt")
        git(env.repoDir, "commit", "-m", "Commit B: newer work")

        val res = runLocalCiRelease(env, ghReleaseState = "exists", "v1.0.0", "--allow-debug-sign")
        assertNotEquals("Expected non-zero exit when tag points to older commit", 0, res.exitCode)
        assertTrue(res.output.contains("v1.0.0"))
        assertFalse("gradlew must NOT run when tag mismatches HEAD", env.gradlewLog.exists())
        val ghCalls = if (env.ghLog.exists()) env.ghLog.readText() else ""
        assertFalse("gh release upload must NOT run", ghCalls.contains("upload"))
    }

    @Test
    fun `release aborts before build or upload when remote tag points to older commit A even if local tag is absent`() {
        val env = createIsolatedRepo()
        git(env.repoDir, "tag", "-a", "v1.0.0", "-m", "Release v1.0.0")
        git(env.repoDir, "push", "origin", "v1.0.0")
        // Delete local tag so only origin still has v1.0.0 -> commit A
        git(env.repoDir, "tag", "-d", "v1.0.0")

        // Advance HEAD to commit B
        File(env.repoDir, "feature.txt").writeText("commit B change\n")
        git(env.repoDir, "add", "feature.txt")
        git(env.repoDir, "commit", "-m", "Commit B: newer work")

        val res = runLocalCiRelease(env, ghReleaseState = "exists", "v1.0.0", "--allow-debug-sign")
        assertNotEquals("Expected non-zero exit when remote tag mismatches HEAD", 0, res.exitCode)
        assertTrue(res.output.contains("origin") || res.output.contains("远端"))
        assertFalse("gradlew must NOT run when remote tag mismatches HEAD", env.gradlewLog.exists())
        val ghCalls = if (env.ghLog.exists()) env.ghLog.readText() else ""
        assertFalse("gh release upload must NOT run", ghCalls.contains("upload"))
    }

    @Test
    fun `release refuses to clobber existing GitHub Release when replace-assets is not explicitly passed`() {
        val env = createIsolatedRepo()
        git(env.repoDir, "tag", "-a", "v1.0.0", "-m", "Release v1.0.0")
        git(env.repoDir, "push", "origin", "v1.0.0")

        val res = runLocalCiRelease(env, ghReleaseState = "exists", "v1.0.0", "--allow-debug-sign")
        assertNotEquals("Expected refusal to clobber without --replace-assets", 0, res.exitCode)
        assertTrue("Output should instruct caller about --replace-assets", res.output.contains("--replace-assets"))
        assertFalse("gradlew must NOT run before refusing clobber", env.gradlewLog.exists())
        val ghCalls = if (env.ghLog.exists()) env.ghLog.readText() else ""
        assertTrue("Preflight should inspect release via gh release view", ghCalls.contains("release view v1.0.0 --json tagName,assets"))
        assertFalse("gh release upload must NOT run without --replace-assets", ghCalls.contains("upload"))
    }

    @Test
    fun `release succeeds on detached HEAD at matching tag with explicit replace-assets and passes clobber`() {
        val env = createIsolatedRepo()
        git(env.repoDir, "tag", "-a", "v1.0.0", "-m", "Release v1.0.0")
        git(env.repoDir, "push", "origin", "v1.0.0")

        // Advance main to commit B, then check out detached HEAD at v1.0.0 (commit A)
        File(env.repoDir, "later.txt").writeText("later commit on main\n")
        git(env.repoDir, "add", "later.txt")
        git(env.repoDir, "commit", "-m", "Commit B on main")
        git(env.repoDir, "push", "origin", "main")
        git(env.repoDir, "checkout", "v1.0.0")

        val res = runLocalCiRelease(
            env,
            ghReleaseState = "exists",
            "v1.0.0",
            "--skip-tests",
            "--allow-debug-sign",
            "--replace-assets"
        )
        assertEquals("Expected detached HEAD --replace-assets release to succeed:\n${res.output}", 0, res.exitCode)
        assertTrue("gradlew should have built APK", env.gradlewLog.exists())
        assertTrue(env.gradlewLog.readText().contains("assembleRelease"))
        val ghCalls = env.ghLog.readText()
        assertTrue("Expected gh release upload with --clobber:\n$ghCalls", ghCalls.contains("release upload v1.0.0") && ghCalls.contains("--clobber"))
    }

    @Test
    fun `release aborts before build or upload when working tree has uncommitted changes`() {
        val env = createIsolatedRepo()
        File(env.repoDir, "uncommitted.txt").writeText("dirty file\n")

        val res = runLocalCiRelease(env, ghReleaseState = "missing", "v1.0.1", "--allow-debug-sign")
        assertNotEquals("Expected non-zero exit on dirty working tree", 0, res.exitCode)
        assertFalse("gradlew must NOT run on dirty working tree", env.gradlewLog.exists())
        assertFalse("gh must NOT run on dirty working tree", env.ghLog.exists())
    }

    @Test
    fun `release aborts when gh release view fails with auth or network error rather than assuming release is missing`() {
        val env = createIsolatedRepo()

        val res = runLocalCiRelease(env, ghReleaseState = "auth_error", "v1.0.1", "--allow-debug-sign")
        assertNotEquals("Expected non-zero exit on gh auth/network error", 0, res.exitCode)
        assertTrue(res.output.contains("HTTP 401"))
        assertFalse("gradlew must NOT run when gh release view errors", env.gradlewLog.exists())
        val ghCalls = if (env.ghLog.exists()) env.ghLog.readText() else ""
        assertFalse("gh release create must NOT run on auth error", ghCalls.contains("create"))
    }

    @Test
    fun `release creates tag pushes branch and tag and creates new GitHub Release for fresh version`() {
        val env = createIsolatedRepo()

        val res = runLocalCiRelease(
            env,
            ghReleaseState = "missing",
            "v1.0.0",
            "--skip-tests",
            "--allow-debug-sign"
        )
        assertEquals("Expected fresh release to succeed:\n${res.output}", 0, res.exitCode)
        assertTrue(env.gradlewLog.exists())
        assertEquals(env.commitA, git(env.repoDir, "rev-parse", "v1.0.0^{commit}"))
        val remoteTag = git(env.repoDir, "ls-remote", "--tags", "origin", "refs/tags/v1.0.0^{}")
        assertTrue("Expected remote tag v1.0.0 on origin:\n$remoteTag", remoteTag.startsWith(env.commitA))
        val ghCalls = env.ghLog.readText()
        assertTrue("Expected gh release create:\n$ghCalls", ghCalls.contains("release create v1.0.0"))
        assertFalse("Fresh release must NOT use --clobber", ghCalls.contains("--clobber"))
    }
}
