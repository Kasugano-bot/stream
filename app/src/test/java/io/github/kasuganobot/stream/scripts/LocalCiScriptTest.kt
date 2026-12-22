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
        // - STUB_GH_RELEASE_ASSETS (optional comma-separated asset names; defaults to APK + SHA256)
        // - STUB_GH_ASSETS_STATE_FILE (optional file tracking live assets across upload/delete-asset)
        // - STUB_GH_ON_DOWNLOAD_SCRIPT (optional path to script executed during gh release download)
        // - STUB_GH_UPLOAD_CAPTURE_DIR (optional dir where uploaded files are copied for inspection)
        // - STUB_GH_FAIL_FIRST_UPLOAD (true | false)
        // - STUB_GH_FAIL_APK_AFTER_SHA (true | false; uploads .sha256 into state file then fails on .apk)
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
                      assets_json=""
                      if [[ -n "${'$'}{STUB_GH_ASSETS_STATE_FILE:-}" && -f "${'$'}{STUB_GH_ASSETS_STATE_FILE}" ]]; then
                        while IFS= read -r aname; do
                          [[ -z "${'$'}aname" ]] && continue
                          if [[ -n "${'$'}assets_json" ]]; then
                            assets_json="${'$'}assets_json,"
                          fi
                          assets_json="${'$'}assets_json{\"name\":\"${'$'}aname\"}"
                        done < "${'$'}{STUB_GH_ASSETS_STATE_FILE}"
                      elif [[ -n "${'$'}{STUB_GH_RELEASE_ASSETS:-}" ]]; then
                        IFS=',' read -r -a asset_arr <<< "${'$'}{STUB_GH_RELEASE_ASSETS}"
                        for aname in "${'$'}{asset_arr[@]}"; do
                          [[ -z "${'$'}aname" ]] && continue
                          if [[ -n "${'$'}assets_json" ]]; then
                            assets_json="${'$'}assets_json,"
                          fi
                          assets_json="${'$'}assets_json{\"name\":\"${'$'}aname\"}"
                        done
                      else
                        assets_json='{"name":"PureStream-'"${'$'}3"'-universal-release.apk"},{"name":"PureStream-'"${'$'}3"'-universal-release.apk.sha256"}'
                      fi
                      echo '{"tagName":"'"${'$'}3"'","assets":['"${'$'}assets_json"']'"${'$'}tc_part"'}'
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
                  if [[ -n "${'$'}{STUB_GH_ON_DOWNLOAD_SCRIPT:-}" && -x "${'$'}{STUB_GH_ON_DOWNLOAD_SCRIPT}" ]]; then
                    "${'$'}{STUB_GH_ON_DOWNLOAD_SCRIPT}" "${'$'}pattern" "${'$'}out_dir"
                  fi
                  exit 0
                fi
                if [[ "${'$'}1" == "release" && "${'$'}2" == "upload" ]]; then
                  shift 3
                  upload_files=()
                  while [[ ${'$'}# -gt 0 ]]; do
                    case "${'$'}1" in
                      --clobber)
                        shift
                        ;;
                      -R|--repo)
                        shift 2
                        ;;
                      *)
                        upload_files+=("${'$'}1")
                        shift
                        ;;
                    esac
                  done
                  if [[ -n "${'$'}{STUB_GH_UPLOAD_CAPTURE_DIR:-}" ]]; then
                    mkdir -p "${'$'}{STUB_GH_UPLOAD_CAPTURE_DIR}"
                    for f in "${'$'}{upload_files[@]}"; do
                      cp -f "${'$'}f" "${'$'}{STUB_GH_UPLOAD_CAPTURE_DIR}/$(basename "${'$'}f")"
                    done
                  fi
                  if [[ "${'$'}{STUB_GH_FAIL_APK_AFTER_SHA:-false}" == "true" ]]; then
                    marker="${'$'}{STUB_GH_UPLOAD_MARKER:-${ghLog.absolutePath}.partial_failed_once}"
                    if [[ ! -f "${'$'}marker" ]]; then
                      touch "${'$'}marker"
                      if [[ -n "${'$'}{STUB_GH_ASSETS_STATE_FILE:-}" ]]; then
                        for f in "${'$'}{upload_files[@]}"; do
                          bn="$(basename "${'$'}f")"
                          if [[ "${'$'}bn" == *.sha256 ]]; then
                            if ! grep -Fxq "${'$'}bn" "${'$'}{STUB_GH_ASSETS_STATE_FILE}" 2>/dev/null; then
                              printf '%s\n' "${'$'}bn" >> "${'$'}{STUB_GH_ASSETS_STATE_FILE}"
                            fi
                          fi
                        done
                      fi
                      echo "Simulated partial upload failure: .sha256 uploaded, .apk failed!" >&2
                      exit 1
                    fi
                  fi
                  if [[ "${'$'}{STUB_GH_FAIL_FIRST_UPLOAD:-false}" == "true" ]]; then
                    marker="${'$'}{STUB_GH_UPLOAD_MARKER:-${ghLog.absolutePath}.upload_failed_once}"
                    if [[ ! -f "${'$'}marker" ]]; then
                      touch "${'$'}marker"
                      echo "Simulated upload failure after clobber!" >&2
                      exit 1
                    fi
                  fi
                  if [[ -n "${'$'}{STUB_GH_ASSETS_STATE_FILE:-}" ]]; then
                    for f in "${'$'}{upload_files[@]}"; do
                      bn="$(basename "${'$'}f")"
                      if ! grep -Fxq "${'$'}bn" "${'$'}{STUB_GH_ASSETS_STATE_FILE}" 2>/dev/null; then
                        printf '%s\n' "${'$'}bn" >> "${'$'}{STUB_GH_ASSETS_STATE_FILE}"
                      fi
                    done
                  fi
                  exit 0
                fi
                if [[ "${'$'}1" == "release" && "${'$'}2" == "delete-asset" ]]; then
                  asset_to_delete="${'$'}4"
                  if [[ -n "${'$'}{STUB_GH_ASSETS_STATE_FILE:-}" && -f "${'$'}{STUB_GH_ASSETS_STATE_FILE}" ]]; then
                    if grep -Fxq "${'$'}asset_to_delete" "${'$'}{STUB_GH_ASSETS_STATE_FILE}"; then
                      grep -Fxv "${'$'}asset_to_delete" "${'$'}{STUB_GH_ASSETS_STATE_FILE}" > "${'$'}{STUB_GH_ASSETS_STATE_FILE}.tmp" || true
                      mv "${'$'}{STUB_GH_ASSETS_STATE_FILE}.tmp" "${'$'}{STUB_GH_ASSETS_STATE_FILE}"
                      exit 0
                    else
                      echo "asset not found: ${'$'}asset_to_delete" >&2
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
            it.contains("release upload v1.0.0") &&
                it.contains("purestream-release-v1.0.0.") &&
                !it.contains("/dist/.release-backup/")
        }
        val recoveryUploadIdx = ghLines.indexOfFirst {
            it.contains("release upload v1.0.0") && it.contains("/dist/.release-backup/")
        }

        assertTrue("Expected APK backup download before clobber:\n${ghLines.joinToString("\n")}", apkBackupIdx >= 0)
        assertTrue("Expected SHA256 backup download before clobber:\n${ghLines.joinToString("\n")}", shaBackupIdx >= 0)
        assertTrue("Expected initial clobber upload attempt from private staging dir:\n${ghLines.joinToString("\n")}", failedUploadIdx > apkBackupIdx && failedUploadIdx > shaBackupIdx)
        assertFalse(
            "Initial clobber upload must NOT read from shared mutable dist/ path:\n${ghLines[failedUploadIdx]}",
            ghLines[failedUploadIdx].contains("/dist/PureStream-v1.0.0-universal-release.apk")
        )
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

    @Test
    fun `release rejects GH_REPO mismatch for ssh github com 443 and git ssh github com origins before build`() {
        for (sshUrl in listOf(
            "ssh://git@ssh.github.com:443/Kasugano-bot/stream.git",
            "git@ssh.github.com:Kasugano-bot/stream.git"
        )) {
            val env = createIsolatedRepo()
            git(env.repoDir, "remote", "set-url", "origin", sshUrl)
            git(env.repoDir, "config", "url.${env.bareOriginDir.absolutePath}.insteadOf", sshUrl)

            val mismatchRes = runLocalCiRelease(
                env,
                ghReleaseState = "missing",
                "v1.0.0",
                "--skip-tests",
                "--allow-debug-sign",
                extraEnv = mapOf("GH_REPO" to "other/repo")
            )
            assertNotEquals("Expected preflight rejection for $sshUrl with GH_REPO=other/repo", 0, mismatchRes.exitCode)
            assertTrue(
                "Expected mismatch output mentioning GH_REPO and Kasugano-bot/stream:\n${mismatchRes.output}",
                mismatchRes.output.contains("GH_REPO") && mismatchRes.output.contains("Kasugano-bot/stream")
            )
            assertFalse("gradlew must NOT run on GH_REPO mismatch for $sshUrl", env.gradlewLog.exists())
            assertFalse("gh must NOT run on GH_REPO mismatch for $sshUrl", env.ghLog.exists())

            // Aligned GH_REPO succeeds and pins -R Kasugano-bot/stream on all gh calls
            val okRes = runLocalCiRelease(
                env,
                ghReleaseState = "missing",
                "v1.0.0",
                "--skip-tests",
                "--allow-debug-sign",
                extraEnv = mapOf("GH_REPO" to "kasugano-bot/stream")
            )
            assertEquals("Expected aligned release to succeed for $sshUrl:\n${okRes.output}", 0, okRes.exitCode)
            val ghLines = env.ghLog.readLines().filter { it.isNotBlank() }
            assertTrue(
                "Every gh call must pin -R Kasugano-bot/stream for $sshUrl:\n${ghLines.joinToString("\n")}",
                ghLines.isNotEmpty() && ghLines.all { it.contains("-R Kasugano-bot/stream") }
            )
        }
    }

    @Test
    fun `release aborts before gh release upload when remote tag moves during backup download`() {
        val env = createIsolatedRepo()
        git(env.repoDir, "tag", "-a", "v1.0.0", "-m", "Release v1.0.0")
        git(env.repoDir, "push", "origin", "v1.0.0")

        // Push a second commit B onto a side ref in origin so bareOriginDir has another valid commit
        val sideClone = tempFolder.newFolder("post_backup_side_${System.nanoTime()}")
        git(sideClone, "clone", env.bareOriginDir.absolutePath, ".")
        git(sideClone, "config", "user.name", "Other Maintainer")
        git(sideClone, "config", "user.email", "other@purestream.local")
        File(sideClone, "moved.txt").writeText("moved tag commit B\n")
        git(sideClone, "add", "moved.txt")
        git(sideClone, "commit", "-m", "Commit B")
        val commitB = git(sideClone, "rev-parse", "HEAD")
        git(sideClone, "push", "origin", "HEAD:refs/heads/side-move")

        // Hook script that moves remote tag v1.0.0 on origin DURING gh release download backup!
        val moveTagHook = File(env.binDir, "move_tag_on_download.sh").apply {
            writeText(
                """
                #!/usr/bin/env bash
                set -euo pipefail
                git --git-dir="${env.bareOriginDir.absolutePath}" update-ref refs/tags/v1.0.0 "$commitB"
                """.trimIndent()
            )
            setExecutable(true)
        }

        val res = runLocalCiRelease(
            env,
            ghReleaseState = "exists",
            "v1.0.0",
            "--skip-tests",
            "--allow-debug-sign",
            "--replace-assets",
            extraEnv = mapOf("STUB_GH_ON_DOWNLOAD_SCRIPT" to moveTagHook.absolutePath)
        )
        assertNotEquals("Expected post-backup tag move to abort release before upload", 0, res.exitCode)
        val ghCalls = env.ghLog.readText()
        assertTrue("Expected backup download to have executed:\n$ghCalls", ghCalls.contains("release download v1.0.0"))
        assertFalse(
            "gh release upload must NOT run after remote tag moved during backup download:\n$ghCalls",
            ghCalls.contains("release upload")
        )
    }

    @Test
    fun `release uploads immutable staged APK matching sha256 even if dist APK is overwritten during backup`() {
        val env = createIsolatedRepo()
        git(env.repoDir, "tag", "-a", "v1.0.0", "-m", "Release v1.0.0")
        git(env.repoDir, "push", "origin", "v1.0.0")

        val captureDir = tempFolder.newFolder("uploaded_capture_${System.nanoTime()}")
        val privateTmpDir = tempFolder.newFolder("release_stage_tmp_${System.nanoTime()}")

        // Hook script that tampers with shared dist/ APK during backup download!
        val tamperDistHook = File(env.binDir, "tamper_dist_on_download.sh").apply {
            writeText(
                """
                #!/usr/bin/env bash
                set -euo pipefail
                printf 'TAMPERED_BOGUS_DIST_APK_CONTENT' > "${env.repoDir.absolutePath}/dist/PureStream-v1.0.0-universal-release.apk"
                """.trimIndent()
            )
            setExecutable(true)
        }

        val res = runLocalCiRelease(
            env,
            ghReleaseState = "exists",
            "v1.0.0",
            "--skip-tests",
            "--allow-debug-sign",
            "--replace-assets",
            extraEnv = mapOf(
                "TMPDIR" to privateTmpDir.absolutePath,
                "STUB_GH_ON_DOWNLOAD_SCRIPT" to tamperDistHook.absolutePath,
                "STUB_GH_UPLOAD_CAPTURE_DIR" to captureDir.absolutePath
            )
        )
        assertEquals("Expected immutable staged upload to succeed despite dist/ tampering:\n${res.output}", 0, res.exitCode)

        // Confirm dist/ really was overwritten by the hook
        val distApk = File(env.repoDir, "dist/PureStream-v1.0.0-universal-release.apk")
        assertEquals("TAMPERED_BOGUS_DIST_APK_CONTENT", distApk.readText())

        // Confirm gh release upload received the ORIGINAL immutable staged APK matching the built .sha256!
        val uploadedApk = File(captureDir, "PureStream-v1.0.0-universal-release.apk")
        val uploadedSha = File(captureDir, "PureStream-v1.0.0-universal-release.apk.sha256")
        assertTrue("Uploaded APK should be captured", uploadedApk.isFile)
        assertTrue("Uploaded SHA256 should be captured", uploadedSha.isFile)
        val expectedApkBytes = byteArrayOf(0x50, 0x4B, 0x03, 0x04) + "TEST_APK_PAYLOAD".toByteArray(Charsets.UTF_8)
        assertTrue(
            "Uploaded APK must match original built bytes, NOT tampered dist/ bytes",
            expectedApkBytes.contentEquals(uploadedApk.readBytes())
        )
        val digestHex = java.security.MessageDigest.getInstance("SHA-256")
            .digest(uploadedApk.readBytes())
            .joinToString("") { "%02x".format(it) }
        val shaLine = uploadedSha.readText().trim()
        assertTrue(
            "Uploaded .sha256 ($shaLine) must match uploaded APK digest ($digestHex)",
            shaLine.lowercase().startsWith(digestHex)
        )

        // Confirm private staging directory was cleaned up on EXIT via trap
        val leftoverStages = privateTmpDir.listFiles()?.filter { it.name.startsWith("purestream-release-") }.orEmpty()
        assertTrue("Expected private staging temp dir to be cleaned up on exit: $leftoverStages", leftoverStages.isEmpty())
    }

    @Test
    fun `release replace-assets rollback restores original APK and deletes newly-added sha256 when partial upload fails`() {
        val env = createIsolatedRepo()
        git(env.repoDir, "tag", "-a", "v1.0.0", "-m", "Release v1.0.0")
        git(env.repoDir, "push", "origin", "v1.0.0")

        // Existing release originally has ONLY .apk (NO .sha256!)
        val assetsStateFile = File(env.repoDir.parentFile, "release_assets_state.txt").apply {
            writeText("PureStream-v1.0.0-universal-release.apk\n")
        }

        val res = runLocalCiRelease(
            env,
            ghReleaseState = "exists",
            "v1.0.0",
            "--skip-tests",
            "--allow-debug-sign",
            "--replace-assets",
            extraEnv = mapOf(
                "STUB_GH_ASSETS_STATE_FILE" to assetsStateFile.absolutePath,
                "STUB_GH_FAIL_APK_AFTER_SHA" to "true"
            )
        )
        assertNotEquals("Expected partial upload failure to exit non-zero", 0, res.exitCode)

        val ghLines = env.ghLog.readLines().filter { it.isNotBlank() }
        // 1. Only existing .apk was backed up (not missing .sha256)
        assertTrue(
            "Expected backup download of existing .apk:\n${ghLines.joinToString("\n")}",
            ghLines.any { it.contains("release download v1.0.0") && it.contains("--pattern PureStream-v1.0.0-universal-release.apk ") }
        )
        assertFalse(
            "Must NOT attempt to back up absent .sha256:\n${ghLines.joinToString("\n")}",
            ghLines.any { it.contains("release download v1.0.0") && it.contains(".sha256") }
        )
        // 2. Rollback re-uploaded original backed-up .apk with --clobber
        assertTrue(
            "Expected rollback upload of backed-up .apk:\n${ghLines.joinToString("\n")}",
            ghLines.any {
                it.contains("release upload v1.0.0") &&
                    it.contains("/dist/.release-backup/") &&
                    it.contains("PureStream-v1.0.0-universal-release.apk") &&
                    it.contains("--clobber")
            }
        )
        // 3. Rollback deleted the newly-added orphaned .sha256 via gh release delete-asset
        assertTrue(
            "Expected rollback to invoke gh release delete-asset for newly-added .sha256:\n${ghLines.joinToString("\n")}",
            ghLines.any {
                it.contains("release delete-asset v1.0.0 PureStream-v1.0.0-universal-release.apk.sha256 -y")
            }
        )
        // 4. Final live asset set on the release matches exact pre-release state (ONLY .apk, zero orphaned .sha256!)
        val finalAssets = assetsStateFile.readLines().filter { it.isNotBlank() }
        assertEquals(listOf("PureStream-v1.0.0-universal-release.apk"), finalAssets)
    }
}
