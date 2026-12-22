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

        // Stub gh CLI driven by env vars:
        // - STUB_GH_RELEASE_STATE (missing | exists | auth_error)
        // - STUB_GH_FAIL_FIRST_UPLOAD (true | false)
        // - STUB_GH_TARGET_COMMITISH (optional SHA)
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
                      tc_part=""
                      if [[ -n "${'$'}{STUB_GH_TARGET_COMMITISH:-}" ]]; then
                        tc_part=',"targetCommitish":"'"${'$'}{STUB_GH_TARGET_COMMITISH}"'"'
                      fi
                      echo '{"tagName":"'"${'$'}3"'","assets":[{"name":"PureStream-'"${'$'}3"'-universal-release.apk"},{"name":"PureStream-'"${'$'}3"'-universal-release.apk.sha256"}]'"${'$'}tc_part"'}'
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
                if [[ "${'$'}1" == "release" && "${'$'}2" == "download" ]]; then
                  pattern=""
                  out_dir="."
                  shift 3
                  while [[ ${'$'}# -gt 0 ]]; do
                    case "${'$'}1" in
                      --pattern|-p)
                        pattern="${'$'}2"
                        shift 2
                        ;;
                      --dir|-D)
                        out_dir="${'$'}2"
                        shift 2
                        ;;
                      -R|--repo)
                        shift 2
                        ;;
                      *)
                        shift
                        ;;
                    esac
                  done
                  mkdir -p "${'$'}out_dir"
                  printf 'OLD_BACKUP_%s\n' "${'$'}pattern" > "${'$'}out_dir/${'$'}pattern"
                  exit 0
                fi
                if [[ "${'$'}1" == "release" && "${'$'}2" == "upload" ]]; then
                  if [[ "${'$'}{STUB_GH_FAIL_FIRST_UPLOAD:-false}" == "true" ]]; then
                    marker="${'$'}{STUB_GH_UPLOAD_MARKER:-${ghLog.absolutePath}.upload_failed_once}"
                    if [[ ! -f "${'$'}marker" ]]; then
                      touch "${'$'}marker"
                      echo "Simulated upload failure after clobber!" >&2
                      exit 1
                    fi
                  fi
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
        vararg args: String,
        extraEnv: Map<String, String> = emptyMap()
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
            ) + extraEnv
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
        assertTrue("Expected gh release create with --verify-tag:\n$ghCalls", ghCalls.contains("release create v1.0.0") && ghCalls.contains("--verify-tag"))
        assertFalse("Fresh release must NOT use --clobber", ghCalls.contains("--clobber"))
    }

    @Test
    fun `release aborts before push or upload when remote tag moves to a different commit during build (TOCTOU)`() {
        val env = createIsolatedRepo()
        git(env.repoDir, "tag", "-a", "v1.0.0", "-m", "Release v1.0.0")
        git(env.repoDir, "push", "origin", "v1.0.0")

        // Create a second commit B in a side clone pushed to a side branch so origin has another valid commit SHA
        val sideClone = tempFolder.newFolder("toctou_side_clone_${System.nanoTime()}")
        git(sideClone, "clone", env.bareOriginDir.absolutePath, ".")
        git(sideClone, "config", "user.name", "Other Maintainer")
        git(sideClone, "config", "user.email", "other@purestream.local")
        File(sideClone, "other.txt").writeText("concurrent commit B\n")
        git(sideClone, "add", "other.txt")
        git(sideClone, "commit", "-m", "Commit B on side clone")
        val commitB = git(sideClone, "rev-parse", "HEAD")
        git(sideClone, "push", "origin", "HEAD:refs/heads/side-work")

        // Replace gradlew stub so DURING the Gradle build, origin's v1.0.0 tag moves to commit B!
        File(env.repoDir, "gradlew").apply {
            writeText(
                """
                #!/usr/bin/env bash
                set -euo pipefail
                printf '%s\n' "$*" >> "${env.gradlewLog.absolutePath}"
                mkdir -p app/build/outputs/apk/release
                printf '\x50\x4b\x03\x04TEST_APK_PAYLOAD' > app/build/outputs/apk/release/app-release.apk
                git --git-dir="${env.bareOriginDir.absolutePath}" update-ref refs/tags/v1.0.0 "$commitB"
                """.trimIndent()
            )
            setExecutable(true)
        }
        // Keep repo working tree clean after updating gradlew stub
        git(env.repoDir, "add", "gradlew")
        git(env.repoDir, "commit", "-m", "Install TOCTOU gradlew stub")
        val newHead = git(env.repoDir, "rev-parse", "HEAD")
        git(env.repoDir, "tag", "-f", "-a", "v1.0.0", "-m", "Release v1.0.0", newHead)
        git(env.repoDir, "push", "-f", "origin", "v1.0.0")
        git(env.repoDir, "push", "origin", "main")

        val res = runLocalCiRelease(
            env,
            ghReleaseState = "exists",
            "v1.0.0",
            "--skip-tests",
            "--allow-debug-sign",
            "--replace-assets"
        )
        assertNotEquals("Expected TOCTOU tag drift during build to abort release", 0, res.exitCode)
        assertTrue("gradlew should have executed before TOCTOU check caught drift", env.gradlewLog.exists())
        val ghCalls = if (env.ghLog.exists()) env.ghLog.readText() else ""
        assertFalse("gh release upload must NOT run after remote tag drifted during build:\n$ghCalls", ghCalls.contains("release upload"))
        assertFalse("gh release download must NOT run after remote tag drifted during build:\n$ghCalls", ghCalls.contains("release download"))
    }

    @Test
    fun `release aborts in preflight when GH_REPO disagrees with GitHub origin and passes -R when aligned`() {
        val env = createIsolatedRepo()
        val fakeGitHubUrl = "https://github.com/Kasugano-bot/stream.git"
        git(env.repoDir, "remote", "set-url", "origin", fakeGitHubUrl)
        // Route git operations transparently to local bare origin while keeping origin URL as GitHub
        git(env.repoDir, "config", "url.${env.bareOriginDir.absolutePath}.insteadOf", fakeGitHubUrl)

        // 1. Mismatched GH_REPO -> must abort immediately BEFORE build or gh calls!
        val mismatchRes = runLocalCiRelease(
            env,
            ghReleaseState = "missing",
            "v1.0.0",
            "--skip-tests",
            "--allow-debug-sign",
            extraEnv = mapOf("GH_REPO" to "other/repo")
        )
        assertNotEquals("Expected non-zero exit when GH_REPO mismatches origin", 0, mismatchRes.exitCode)
        assertTrue(mismatchRes.output.contains("GH_REPO") && mismatchRes.output.contains("Kasugano-bot/stream"))
        assertFalse("gradlew must NOT run on GH_REPO mismatch", env.gradlewLog.exists())
        assertFalse("gh must NOT run on GH_REPO mismatch", env.ghLog.exists())

        // 2. Matching GH_REPO (case-insensitive) -> succeeds and pins -R Kasugano-bot/stream on every gh release call
        val okRes = runLocalCiRelease(
            env,
            ghReleaseState = "missing",
            "v1.0.0",
            "--skip-tests",
            "--allow-debug-sign",
            extraEnv = mapOf("GH_REPO" to "kasugano-bot/stream")
        )
        assertEquals("Expected aligned GH_REPO release to succeed:\n${okRes.output}", 0, okRes.exitCode)
        val ghLines = env.ghLog.readLines().filter { it.isNotBlank() }
        assertTrue("Expected gh calls to be logged", ghLines.isNotEmpty())
        assertTrue(
            "Every gh release call must pass -R Kasugano-bot/stream:\n${ghLines.joinToString("\n")}",
            ghLines.all { it.contains("-R Kasugano-bot/stream") }
        )
        assertTrue(
            "gh release create must include --verify-tag:\n${ghLines.joinToString("\n")}",
            ghLines.any { it.contains("release create v1.0.0") && it.contains("--verify-tag") }
        )
    }

    @Test
    fun `release replace-assets backs up existing assets before clobber and auto-restores them when upload fails`() {
        val env = createIsolatedRepo()
        git(env.repoDir, "tag", "-a", "v1.0.0", "-m", "Release v1.0.0")
        git(env.repoDir, "push", "origin", "v1.0.0")

        val res = runLocalCiRelease(
            env,
            ghReleaseState = "exists",
            "v1.0.0",
            "--skip-tests",
            "--allow-debug-sign",
            "--replace-assets",
            extraEnv = mapOf("STUB_GH_FAIL_FIRST_UPLOAD" to "true")
        )
        assertNotEquals("Expected release to exit non-zero when clobber upload fails", 0, res.exitCode)

        val ghLines = env.ghLog.readLines().filter { it.isNotBlank() }
        val apkBackupIdx = ghLines.indexOfFirst {
            it.contains("release download v1.0.0") && it.contains("PureStream-v1.0.0-universal-release.apk") && !it.contains(".sha256")
        }
        val shaBackupIdx = ghLines.indexOfFirst {
            it.contains("release download v1.0.0") && it.contains("PureStream-v1.0.0-universal-release.apk.sha256")
        }
        val failedUploadIdx = ghLines.indexOfFirst {
            it.contains("release upload v1.0.0") && it.contains("/dist/PureStream-v1.0.0-universal-release.apk")
        }
        val recoveryUploadIdx = ghLines.indexOfFirst {
            it.contains("release upload v1.0.0") && it.contains("/dist/.release-backup/")
        }

        assertTrue("Expected APK backup download before clobber:\n${ghLines.joinToString("\n")}", apkBackupIdx >= 0)
        assertTrue("Expected SHA256 backup download before clobber:\n${ghLines.joinToString("\n")}", shaBackupIdx >= 0)
        assertTrue("Expected initial clobber upload attempt:\n${ghLines.joinToString("\n")}", failedUploadIdx > apkBackupIdx && failedUploadIdx > shaBackupIdx)
        assertTrue("Expected automatic recovery re-upload with backed-up assets:\n${ghLines.joinToString("\n")}", recoveryUploadIdx > failedUploadIdx)
        assertTrue(
            "Recovery upload must restore both APK and SHA256 backup files:\n${ghLines[recoveryUploadIdx]}",
            ghLines[recoveryUploadIdx].contains("PureStream-v1.0.0-universal-release.apk") &&
                ghLines[recoveryUploadIdx].contains("PureStream-v1.0.0-universal-release.apk.sha256")
        )
        assertTrue("Failure output should print manual recovery command", res.output.contains("gh release upload v1.0.0"))
        assertTrue("Backup directory should be preserved on upload failure", File(env.repoDir, "dist/.release-backup").exists())
    }

    @Test
    fun `release aborts when GitHub Release targetCommitish SHA disagrees with BUILD_COMMIT`() {
        val env = createIsolatedRepo()
        git(env.repoDir, "tag", "-a", "v1.0.0", "-m", "Release v1.0.0")
        git(env.repoDir, "push", "origin", "v1.0.0")

        val wrongSha = "0123456789abcdef0123456789abcdef01234567"
        val res = runLocalCiRelease(
            env,
            ghReleaseState = "exists",
            "v1.0.0",
            "--skip-tests",
            "--allow-debug-sign",
            "--replace-assets",
            extraEnv = mapOf("STUB_GH_TARGET_COMMITISH" to wrongSha)
        )
        assertNotEquals("Expected targetCommitish SHA mismatch to abort release", 0, res.exitCode)
        assertTrue(res.output.contains("targetCommitish"))
        assertFalse("gradlew must NOT run when targetCommitish mismatches", env.gradlewLog.exists())
        val ghCalls = if (env.ghLog.exists()) env.ghLog.readText() else ""
        assertFalse("gh release upload must NOT run on targetCommitish mismatch", ghCalls.contains("release upload"))
    }
}
