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

        // Stub gradlew that logs invocation, honors -PpureStreamBuildDir=..., and produces a valid ZIP-magic APK
        val gradlewStub = File(repoDir, "gradlew").apply {
            writeText(
                """
                #!/usr/bin/env bash
                set -euo pipefail
                printf '%s\n' "$*" >> "${gradlewLog.absolutePath}"
                build_dir="app/build"
                for arg in "$@"; do
                  case "${'$'}arg" in
                    -PpureStreamBuildDir=*)
                      build_dir="${'$'}{arg#-PpureStreamBuildDir=}"
                      ;;
                  esac
                done
                mkdir -p "${'$'}build_dir/outputs/apk/release"
                printf '\x50\x4b\x03\x04TEST_APK_PAYLOAD' > "${'$'}build_dir/outputs/apk/release/app-release.apk"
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
        // - STUB_GH_RELEASE_ID (optional release node id, default REL_100)
        // - STUB_GH_RELEASE_DB_ID (optional numeric release databaseId, default 100)
        // - STUB_GH_RELEASE_META_FILE (optional file containing "id|databaseId" to allow mid-run release swap)
        // - STUB_GH_RELEASE_ASSETS (optional comma-separated asset names; defaults to APK + SHA256)
        // - STUB_GH_ASSETS_STATE_FILE (optional file tracking live assets across view/upload/delete-asset;
        //   each line is "name" OR "name|id|size|updatedAt|digest")
        // - STUB_GH_ON_DOWNLOAD_SCRIPT (optional path to script executed during gh release download)
        // - STUB_GH_ON_UPLOAD_FAIL_SCRIPT (optional path to script executed right before simulated upload failure)
        // - STUB_GH_UPLOAD_CAPTURE_DIR (optional dir where uploaded files are copied for inspection)
        // - STUB_GH_FAIL_FIRST_UPLOAD (true | false; simulates clobbering existing assets then failing once)
        // - STUB_GH_FAIL_APK_AFTER_SHA (true | false; uploads .sha256 & clobbers .apk then fails once)
        // - STUB_GH_TARGET_COMMITISH (optional SHA)
        File(binDir, "gh").apply {
            writeText(
                """
                #!/usr/bin/env bash
                set -euo pipefail
                printf '%s\n' "$*" >> "${ghLog.absolutePath}"
                if [[ -n "${'$'}{STUB_GH_HOST_LOG_FILE:-}" ]]; then
                  printf '%s\n' "${'$'}{GH_HOST:-<unset>}" >> "${'$'}{STUB_GH_HOST_LOG_FILE}"
                fi

                stub_sha256() {
                  if command -v sha256sum >/dev/null 2>&1; then
                    sha256sum "$1" | awk '{print tolower($1)}'
                  else
                    shasum -a 256 "$1" | awk '{print tolower($1)}'
                  fi
                }

                stub_format_asset_json() {
                  local line="$1"
                  local tag="$2"
                  local idx="$3"
                  local aname aid asize aupd adigest
                  IFS='|' read -r aname aid asize aupd adigest <<< "${'$'}line"
                  [[ -z "${'$'}aid" ]] && aid="$((100 + idx))"
                  [[ -z "${'$'}asize" ]] && asize="$((1000 + idx))"
                  [[ -z "${'$'}aupd" ]] && aupd="2026-12-22T00:00:00Z"
                  local digest_part=""
                  if [[ -n "${'$'}adigest" ]]; then
                    digest_part=',"digest":"sha256:'"${'$'}adigest"'"'
                  fi
                  printf '{"name":"%s","id":"RA_%s","databaseId":%s,"apiUrl":"https://api.github.com/repos/test/stream/releases/assets/%s","url":"https://github.com/test/stream/releases/download/%s/%s","size":%s,"updatedAt":"%s"%s}' \
                    "${'$'}aname" "${'$'}aid" "${'$'}aid" "${'$'}aid" "${'$'}tag" "${'$'}aname" "${'$'}asize" "${'$'}aupd" "${'$'}digest_part"
                }

                stub_upsert_asset() {
                  local state_file="$1"
                  local file_path="$2"
                  local new_id="$3"
                  local bn fsize fsha
                  bn="$(basename "${'$'}file_path")"
                  fsize="$(wc -c < "${'$'}file_path" | tr -d ' ')"
                  fsha="$(stub_sha256 "${'$'}file_path")"
                  if [[ -f "${'$'}state_file" ]]; then
                    awk -F'|' -v n="${'$'}bn" '$1 != n' "${'$'}state_file" > "${'$'}{state_file}.tmp" || true
                    mv "${'$'}{state_file}.tmp" "${'$'}state_file"
                  fi
                  printf '%s|%s|%s|2026-12-22T00:05:00Z|%s\n' "${'$'}bn" "${'$'}new_id" "${'$'}fsize" "${'$'}fsha" >> "${'$'}state_file"
                }

                stub_delete_asset_line() {
                  local state_file="$1"
                  local bn="$2"
                  if [[ -f "${'$'}state_file" ]]; then
                    awk -F'|' -v n="${'$'}bn" '$1 != n' "${'$'}state_file" > "${'$'}{state_file}.tmp" || true
                    mv "${'$'}{state_file}.tmp" "${'$'}state_file"
                  fi
                }

                if [[ "${'$'}1" == "release" && "${'$'}2" == "view" ]]; then
                  state="${'$'}{STUB_GH_RELEASE_STATE:-missing}"
                  if [[ "${'$'}*" == *"--json url"* ]]; then
                    echo "https://github.com/test/stream/releases/tag/${'$'}3"
                    exit 0
                  fi
                  case "${'$'}state" in
                    exists)
                      rel_id="${'$'}{STUB_GH_RELEASE_ID:-REL_100}"
                      rel_db_id="${'$'}{STUB_GH_RELEASE_DB_ID:-100}"
                      if [[ -n "${'$'}{STUB_GH_RELEASE_META_FILE:-}" && -f "${'$'}{STUB_GH_RELEASE_META_FILE}" ]]; then
                        IFS='|' read -r rel_id rel_db_id < "${'$'}{STUB_GH_RELEASE_META_FILE}"
                      fi
                      tc_part=""
                      if [[ -n "${'$'}{STUB_GH_TARGET_COMMITISH:-}" ]]; then
                        tc_part=',"targetCommitish":"'"${'$'}{STUB_GH_TARGET_COMMITISH}"'"'
                      fi
                      default_state_file="${ghLog.absolutePath}.default_assets_state"
                      active_state_file="${'$'}{STUB_GH_ASSETS_STATE_FILE:-}"
                      if [[ -z "${'$'}active_state_file" && -f "${'$'}default_state_file" ]]; then
                        active_state_file="${'$'}default_state_file"
                      fi
                      assets_json=""
                      idx=1
                      if [[ -n "${'$'}active_state_file" && -f "${'$'}active_state_file" ]]; then
                        while IFS= read -r aline; do
                          [[ -z "${'$'}aline" ]] && continue
                          if [[ -n "${'$'}assets_json" ]]; then
                            assets_json="${'$'}assets_json,"
                          fi
                          assets_json="${'$'}assets_json$(stub_format_asset_json "${'$'}aline" "${'$'}3" "${'$'}idx")"
                          idx=$((idx + 1))
                        done < "${'$'}active_state_file"
                      elif [[ -n "${'$'}{STUB_GH_RELEASE_ASSETS:-}" ]]; then
                        IFS=',' read -r -a asset_arr <<< "${'$'}{STUB_GH_RELEASE_ASSETS}"
                        for aname in "${'$'}{asset_arr[@]}"; do
                          [[ -z "${'$'}aname" ]] && continue
                          if [[ -n "${'$'}assets_json" ]]; then
                            assets_json="${'$'}assets_json,"
                          fi
                          assets_json="${'$'}assets_json$(stub_format_asset_json "${'$'}aname" "${'$'}3" "${'$'}idx")"
                          idx=$((idx + 1))
                        done
                      else
                        assets_json="$(stub_format_asset_json "PureStream-${'$'}3-universal-release.apk|101|1001|2026-12-22T00:00:00Z|" "${'$'}3" 1),$(stub_format_asset_json "PureStream-${'$'}3-universal-release.apk.sha256|102|1002|2026-12-22T00:00:00Z|" "${'$'}3" 2)"
                      fi
                      echo '{"id":"'"${'$'}rel_id"'","databaseId":'"${'$'}rel_db_id"',"tagName":"'"${'$'}3"'","assets":['"${'$'}assets_json"']'"${'$'}tc_part"'}'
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
                  default_state_file="${ghLog.absolutePath}.default_assets_state"
                  active_state_file="${'$'}{STUB_GH_ASSETS_STATE_FILE:-${'$'}default_state_file}"
                  if [[ "${'$'}{STUB_GH_FAIL_APK_AFTER_SHA:-false}" == "true" ]]; then
                    marker="${'$'}{STUB_GH_UPLOAD_MARKER:-${ghLog.absolutePath}.partial_failed_once}"
                    if [[ ! -f "${'$'}marker" ]]; then
                      touch "${'$'}marker"
                      if [[ -n "${'$'}{STUB_GH_ON_UPLOAD_FAIL_SCRIPT:-}" && -x "${'$'}{STUB_GH_ON_UPLOAD_FAIL_SCRIPT}" ]]; then
                        "${'$'}{STUB_GH_ON_UPLOAD_FAIL_SCRIPT}" "${'$'}{upload_files[@]}"
                      else
                        for f in "${'$'}{upload_files[@]}"; do
                          bn="$(basename "${'$'}f")"
                          if [[ "${'$'}bn" == *.sha256 ]]; then
                            stub_upsert_asset "${'$'}active_state_file" "${'$'}f" 502
                          elif [[ "${'$'}bn" == *.apk ]]; then
                            # --clobber deleted old .apk before upload failed
                            stub_delete_asset_line "${'$'}active_state_file" "${'$'}bn"
                          fi
                        done
                      fi
                      echo "Simulated partial upload failure: .sha256 uploaded, .apk failed after clobber!" >&2
                      exit 1
                    fi
                  fi
                  if [[ "${'$'}{STUB_GH_FAIL_FIRST_UPLOAD:-false}" == "true" ]]; then
                    marker="${'$'}{STUB_GH_UPLOAD_MARKER:-${ghLog.absolutePath}.upload_failed_once}"
                    if [[ ! -f "${'$'}marker" ]]; then
                      touch "${'$'}marker"
                      if [[ -n "${'$'}{STUB_GH_ON_UPLOAD_FAIL_SCRIPT:-}" && -x "${'$'}{STUB_GH_ON_UPLOAD_FAIL_SCRIPT}" ]]; then
                        "${'$'}{STUB_GH_ON_UPLOAD_FAIL_SCRIPT}" "${'$'}{upload_files[@]}"
                      else
                        # Simulate --clobber removing/replacing existing assets before failing
                        : > "${'$'}active_state_file"
                      fi
                      echo "Simulated upload failure after clobber!" >&2
                      exit 1
                    fi
                  fi
                  if [[ -n "${'$'}{STUB_GH_ASSETS_STATE_FILE:-}" || -f "${'$'}default_state_file" ]]; then
                    uid=600
                    for f in "${'$'}{upload_files[@]}"; do
                      uid=$((uid + 1))
                      stub_upsert_asset "${'$'}active_state_file" "${'$'}f" "${'$'}uid"
                    done
                  fi
                  exit 0
                fi
                if [[ "${'$'}1" == "release" && "${'$'}2" == "delete-asset" ]]; then
                  asset_to_delete="${'$'}4"
                  if [[ -n "${'$'}{STUB_GH_ASSETS_STATE_FILE:-}" && -f "${'$'}{STUB_GH_ASSETS_STATE_FILE}" ]]; then
                    if awk -F'|' -v n="${'$'}asset_to_delete" '$1 == n {found=1} END{exit (found?0:1)}' "${'$'}{STUB_GH_ASSETS_STATE_FILE}"; then
                      stub_delete_asset_line "${'$'}{STUB_GH_ASSETS_STATE_FILE}" "${'$'}asset_to_delete"
                      exit 0
                    else
                      echo "asset not found: ${'$'}asset_to_delete" >&2
                      exit 1
                    fi
                  fi
                  exit 0
                fi
                if [[ "${'$'}1" == "api" ]]; then
                  method="GET"
                  endpoint=""
                  shift
                  while [[ ${'$'}# -gt 0 ]]; do
                    case "${'$'}1" in
                      -X|--method)
                        method="${'$'}2"
                        shift 2
                        ;;
                      --hostname)
                        shift 2
                        ;;
                      *)
                        endpoint="${'$'}1"
                        shift
                        ;;
                    esac
                  done
                  if [[ "${'$'}method" == "DELETE" && "${'$'}endpoint" =~ /releases/assets/([0-9]+)$ ]]; then
                    del_id="${'$'}{BASH_REMATCH[1]}"
                    if [[ -n "${'$'}{STUB_GH_ASSETS_STATE_FILE:-}" && -f "${'$'}{STUB_GH_ASSETS_STATE_FILE}" ]]; then
                      if awk -F'|' -v id="${'$'}del_id" '$2 == id {found=1} END{exit (found?0:1)}' "${'$'}{STUB_GH_ASSETS_STATE_FILE}"; then
                        awk -F'|' -v id="${'$'}del_id" '$2 != id' "${'$'}{STUB_GH_ASSETS_STATE_FILE}" > "${'$'}{STUB_GH_ASSETS_STATE_FILE}.tmp" || true
                        mv "${'$'}{STUB_GH_ASSETS_STATE_FILE}.tmp" "${'$'}{STUB_GH_ASSETS_STATE_FILE}"
                        exit 0
                      else
                        echo "HTTP 404: asset id ${'$'}del_id not found" >&2
                        exit 1
                      fi
                    fi
                    exit 0
                  fi
                  echo "Unexpected gh api call: method=${'$'}method endpoint=${'$'}endpoint" >&2
                  exit 1
                fi
                if [[ "${'$'}1" == "release" && "${'$'}2" == "create" ]]; then
                  if [[ -n "${'$'}{STUB_GH_UPLOAD_CAPTURE_DIR:-}" ]]; then
                    mkdir -p "${'$'}{STUB_GH_UPLOAD_CAPTURE_DIR}"
                    shift 3
                    while [[ ${'$'}# -gt 0 ]]; do
                      case "${'$'}1" in
                        --title|--notes-file|--notes|-R|--repo)
                          shift 2
                          ;;
                        --verify-tag|--prerelease|--generate-notes)
                          shift
                          ;;
                        *)
                          if [[ -f "${'$'}1" ]]; then
                            cp -f "${'$'}1" "${'$'}{STUB_GH_UPLOAD_CAPTURE_DIR}/$(basename "${'$'}1")"
                          fi
                          shift
                          ;;
                      esac
                    done
                  fi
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
        assertTrue(
            "Preflight should inspect release via gh release view",
            ghCalls.contains("release view v1.0.0 --json id,databaseId,tagName,targetCommitish,assets")
        )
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
                build_dir="app/build"
                for arg in "$@"; do
                  case "${'$'}arg" in
                    -PpureStreamBuildDir=*)
                      build_dir="${'$'}{arg#-PpureStreamBuildDir=}"
                      ;;
                  esac
                done
                mkdir -p "${'$'}build_dir/outputs/apk/release"
                printf '\x50\x4b\x03\x04TEST_APK_PAYLOAD' > "${'$'}build_dir/outputs/apk/release/app-release.apk"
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

    private fun createGitOriginTransportShim(env: IsolatedRepoEnv): File {
        val shimDir = tempFolder.newFolder("git_shim_${System.nanoTime()}")
        val realGit = runExec(env.repoDir, listOf("which", "git")).output.trim().ifBlank { "/usr/bin/git" }
        File(shimDir, "git").apply {
            writeText(
                """
                #!/usr/bin/env bash
                set -euo pipefail
                REAL_GIT="$realGit"
                BARE_ORIGIN="${env.bareOriginDir.absolutePath}"
                if [[ "${'$'}{1:-}" == "ls-remote" || "${'$'}{1:-}" == "push" || "${'$'}{1:-}" == "fetch" ]]; then
                  args=()
                  for a in "$@"; do
                    if [[ "${'$'}a" == "origin" ]]; then
                      args+=("${'$'}BARE_ORIGIN")
                    else
                      args+=("${'$'}a")
                    fi
                  done
                  exec "${'$'}REAL_GIT" "${'$'}{args[@]}"
                fi
                exec "${'$'}REAL_GIT" "$@"
                """.trimIndent()
            )
            setExecutable(true)
        }
        return shimDir
    }

    @Test
    fun `release aborts in preflight when GH_REPO disagrees with GitHub origin and passes -R when aligned`() {
        val env = createIsolatedRepo()
        val fakeGitHubUrl = "https://github.com/Kasugano-bot/stream.git"
        git(env.repoDir, "remote", "set-url", "origin", fakeGitHubUrl)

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

        // 2. Matching GH_REPO (case-insensitive) with real effective GitHub fetch+push URLs -> succeeds and pins -R Kasugano-bot/stream
        val gitShimDir = createGitOriginTransportShim(env)
        val currentPath = System.getenv("PATH").orEmpty()
        val okRes = runLocalCiRelease(
            env,
            ghReleaseState = "missing",
            "v1.0.0",
            "--skip-tests",
            "--allow-debug-sign",
            extraEnv = mapOf(
                "PATH" to "${gitShimDir.absolutePath}:${env.binDir.absolutePath}:$currentPath",
                "GH_REPO" to "kasugano-bot/stream"
            )
        )
        assertEquals("Expected aligned GH_REPO release to succeed:\n${okRes.output}", 0, okRes.exitCode)
        val ghLines = env.ghLog.readLines().filter { it.isNotBlank() }
        assertTrue("Expected gh calls to be logged", ghLines.isNotEmpty())
        assertTrue(
            "Every gh release call must pass -R github.com/Kasugano-bot/stream:\n${ghLines.joinToString("\n")}",
            ghLines.all { it.contains("-R github.com/Kasugano-bot/stream") }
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
            val gitShimDir = createGitOriginTransportShim(env)
            val currentPath = System.getenv("PATH").orEmpty()
            val okRes = runLocalCiRelease(
                env,
                ghReleaseState = "missing",
                "v1.0.0",
                "--skip-tests",
                "--allow-debug-sign",
                extraEnv = mapOf(
                    "PATH" to "${gitShimDir.absolutePath}:${env.binDir.absolutePath}:$currentPath",
                    "GH_REPO" to "kasugano-bot/stream"
                )
            )
            assertEquals("Expected aligned release to succeed for $sshUrl:\n${okRes.output}", 0, okRes.exitCode)
            val ghLines = env.ghLog.readLines().filter { it.isNotBlank() }
            assertTrue(
                "Every gh call must pin -R github.com/Kasugano-bot/stream for $sshUrl:\n${ghLines.joinToString("\n")}",
                ghLines.isNotEmpty() && ghLines.all { it.contains("-R github.com/Kasugano-bot/stream") }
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
        val finalAssets = assetsStateFile.readLines().filter { it.isNotBlank() }.map { it.substringBefore('|') }
        assertEquals(listOf("PureStream-v1.0.0-universal-release.apk"), finalAssets)
    }

    @Test
    fun `release aborts before gh release upload when asset ID changes with same filename during backup download`() {
        val env = createIsolatedRepo()
        git(env.repoDir, "tag", "-a", "v1.0.0", "-m", "Release v1.0.0")
        git(env.repoDir, "push", "origin", "v1.0.0")

        val assetsStateFile = File(env.repoDir.parentFile, "asset_id_drift_state.txt").apply {
            writeText(
                """
                PureStream-v1.0.0-universal-release.apk|101|1001|2026-12-22T00:00:00Z|aaaa
                PureStream-v1.0.0-universal-release.apk.sha256|102|1002|2026-12-22T00:00:00Z|bbbb
                """.trimIndent() + "\n"
            )
        }

        // Exact Codex Repro 1: During backup download, another publisher replaces PureStream-v1.0.0-universal-release.apk
        // (asset ID changes 101 -> 202 while keeping the exact same filename!)
        val replaceAssetIdHook = File(env.binDir, "replace_asset_id_on_download.sh").apply {
            writeText(
                """
                #!/usr/bin/env bash
                set -euo pipefail
                cat > "${assetsStateFile.absolutePath}" <<'EOF'
                PureStream-v1.0.0-universal-release.apk|202|1001|2026-12-22T00:01:00Z|cccc
                PureStream-v1.0.0-universal-release.apk.sha256|102|1002|2026-12-22T00:00:00Z|bbbb
                EOF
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
                "STUB_GH_ASSETS_STATE_FILE" to assetsStateFile.absolutePath,
                "STUB_GH_ON_DOWNLOAD_SCRIPT" to replaceAssetIdHook.absolutePath
            )
        )
        assertNotEquals("Expected asset ID drift (101 -> 202) during backup to abort release", 0, res.exitCode)
        assertTrue("Output should report asset drift:\n${res.output}", res.output.contains("漂移"))
        val ghCalls = env.ghLog.readText()
        assertTrue("Expected backup download to have run:\n$ghCalls", ghCalls.contains("release download v1.0.0"))
        assertFalse(
            "gh release upload MUST NOT execute after asset ID drifted during backup:\n$ghCalls",
            ghCalls.contains("release upload")
        )
    }

    @Test
    fun `release builds into private pureStreamBuildDir and ignores concurrent overwrite of shared app build APK`() {
        val env = createIsolatedRepo()
        val captureDir = tempFolder.newFolder("isolated_build_capture_${System.nanoTime()}")

        // Exact Codex Repro 2: After gradlew produces the APK in -PpureStreamBuildDir, a concurrent build
        // mutates shared app/build/outputs/apk/release/app-release.apk with completely different bytes!
        File(env.repoDir, "gradlew").apply {
            writeText(
                """
                #!/usr/bin/env bash
                set -euo pipefail
                printf '%s\n' "$*" >> "${env.gradlewLog.absolutePath}"
                build_dir=""
                for arg in "$@"; do
                  case "${'$'}arg" in
                    -PpureStreamBuildDir=*)
                      build_dir="${'$'}{arg#-PpureStreamBuildDir=}"
                      ;;
                  esac
                done
                if [[ -z "${'$'}build_dir" ]]; then
                  echo "ERROR: release mode did not pass -PpureStreamBuildDir" >&2
                  exit 1
                fi
                mkdir -p "${'$'}build_dir/outputs/apk/release"
                printf '\x50\x4b\x03\x04PRIVATE_ISOLATED_APK_PAYLOAD' > "${'$'}build_dir/outputs/apk/release/app-release.apk"
                mkdir -p app/build/outputs/apk/release
                printf '\x50\x4b\x03\x04POISONED_SHARED_APP_BUILD_APK' > app/build/outputs/apk/release/app-release.apk
                """.trimIndent()
            )
            setExecutable(true)
        }
        git(env.repoDir, "add", "gradlew")
        git(env.repoDir, "commit", "-m", "Install isolated build dir test gradlew stub")
        git(env.repoDir, "push", "origin", "main")

        val res = runLocalCiRelease(
            env,
            ghReleaseState = "missing",
            "v1.0.0",
            "--skip-tests",
            "--allow-debug-sign",
            extraEnv = mapOf("STUB_GH_UPLOAD_CAPTURE_DIR" to captureDir.absolutePath)
        )
        assertEquals("Expected isolated build release to succeed:\n${res.output}", 0, res.exitCode)
        val gradlewArgs = env.gradlewLog.readText()
        assertTrue(
            "gradlew must receive -PpureStreamBuildDir inside private staging dir:\n$gradlewArgs",
            gradlewArgs.contains("-PpureStreamBuildDir=") && gradlewArgs.contains("gradle-build")
        )

        val uploadedApk = File(captureDir, "PureStream-v1.0.0-universal-release.apk")
        assertTrue("Expected uploaded APK to be captured", uploadedApk.isFile)
        val expectedBytes = byteArrayOf(0x50, 0x4B, 0x03, 0x04) + "PRIVATE_ISOLATED_APK_PAYLOAD".toByteArray(Charsets.UTF_8)
        assertTrue(
            "Release MUST upload APK exclusively from private -PpureStreamBuildDir, never shared app/build",
            expectedBytes.contentEquals(uploadedApk.readBytes())
        )
    }

    @Test
    fun `release aborts before build or gh when insteadOf redirects GitHub origin to a non-GitHub URL`() {
        val env = createIsolatedRepo()
        val rawGitHubUrl = "https://github.com/Kasugano-bot/stream.git"
        git(env.repoDir, "remote", "set-url", "origin", rawGitHubUrl)
        // Exact Codex Repro 3: url.<base>.insteadOf silently redirects Git operations to a non-GitHub remote!
        git(env.repoDir, "config", "url.${env.bareOriginDir.absolutePath}.insteadOf", rawGitHubUrl)

        val res = runLocalCiRelease(
            env,
            ghReleaseState = "missing",
            "v1.0.0",
            "--skip-tests",
            "--allow-debug-sign"
        )
        assertNotEquals("Expected non-zero exit when insteadOf redirects GitHub origin away from GitHub", 0, res.exitCode)
        assertTrue(
            "Output should explain insteadOf/pushurl divergence:\n${res.output}",
            res.output.contains("insteadOf") || res.output.contains("重定向")
        )
        assertFalse("gradlew must NOT run when origin rewrite diverges", env.gradlewLog.exists())
        assertFalse("gh must NOT run when origin rewrite diverges", env.ghLog.exists())
    }

    @Test
    fun `release replace-assets rollback skips untouched assets and refuses to clobber a drifted release ID`() {
        // Subcase 1: Pre-existing .apk stays untouched at ID 101 while .sha256 is replaced with our staged .sha256 ->
        // rollback restores ONLY .sha256 and never unnecessarily clobbers untouched .apk!
        run {
            val env = createIsolatedRepo()
            git(env.repoDir, "tag", "-a", "v1.0.0", "-m", "Release v1.0.0")
            git(env.repoDir, "push", "origin", "v1.0.0")

            val assetsStateFile = File(env.repoDir.parentFile, "partial_untouched_assets.txt").apply {
                writeText(
                    """
                    PureStream-v1.0.0-universal-release.apk|101|1001|2026-12-22T00:00:00Z|aaaa
                    PureStream-v1.0.0-universal-release.apk.sha256|102|1002|2026-12-22T00:00:00Z|bbbb
                    """.trimIndent() + "\n"
                )
            }
            val replaceOnlyShaHook = File(env.binDir, "replace_only_sha_on_fail.sh").apply {
                writeText(
                    """
                    #!/usr/bin/env bash
                    set -euo pipefail
                    for f in "$@"; do
                      bn="$(basename "${'$'}f")"
                      if [[ "${'$'}bn" == *.sha256 ]]; then
                        fsize="$(wc -c < "${'$'}f" | tr -d ' ')"
                        if command -v sha256sum >/dev/null 2>&1; then
                          fsha="$(sha256sum "${'$'}f" | awk '{print tolower($1)}')"
                        else
                          fsha="$(shasum -a 256 "${'$'}f" | awk '{print tolower($1)}')"
                        fi
                        cat > "${assetsStateFile.absolutePath}" <<EOF
                    PureStream-v1.0.0-universal-release.apk|101|1001|2026-12-22T00:00:00Z|aaaa
                    ${'$'}bn|502|${'$'}fsize|2026-12-22T00:05:00Z|${'$'}fsha
                    EOF
                      fi
                    done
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
                    "STUB_GH_ASSETS_STATE_FILE" to assetsStateFile.absolutePath,
                    "STUB_GH_FAIL_FIRST_UPLOAD" to "true",
                    "STUB_GH_ON_UPLOAD_FAIL_SCRIPT" to replaceOnlyShaHook.absolutePath
                )
            )
            assertNotEquals(0, res.exitCode)
            val recoveryUploads = env.ghLog.readLines().filter {
                it.contains("release upload v1.0.0") && it.contains("/dist/.release-backup/")
            }
            assertEquals("Expected one scoped rollback upload:\n${env.ghLog.readText()}", 1, recoveryUploads.size)
            assertTrue(
                "Scoped rollback must restore modified .sha256:\n${recoveryUploads.single()}",
                recoveryUploads.single().contains("PureStream-v1.0.0-universal-release.apk.sha256")
            )
            assertFalse(
                "Scoped rollback must NOT clobber untouched .apk:\n${recoveryUploads.single()}",
                recoveryUploads.single().contains("PureStream-v1.0.0-universal-release.apk ")
            )
        }

        // Subcase 2: During failed upload, Release ID changes (REL_100 -> REL_999) ->
        // rollback MUST refuse to clobber the different Release object and report manual recovery!
        run {
            val env = createIsolatedRepo()
            git(env.repoDir, "tag", "-a", "v1.0.0", "-m", "Release v1.0.0")
            git(env.repoDir, "push", "origin", "v1.0.0")

            val metaFile = File(env.repoDir.parentFile, "release_meta.txt").apply {
                writeText("REL_100|100\n")
            }
            val swapReleaseIdHook = File(env.binDir, "swap_release_id_on_fail.sh").apply {
                writeText(
                    """
                    #!/usr/bin/env bash
                    set -euo pipefail
                    printf 'REL_999|999\n' > "${metaFile.absolutePath}"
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
                    "STUB_GH_RELEASE_META_FILE" to metaFile.absolutePath,
                    "STUB_GH_FAIL_FIRST_UPLOAD" to "true",
                    "STUB_GH_ON_UPLOAD_FAIL_SCRIPT" to swapReleaseIdHook.absolutePath
                )
            )
            assertNotEquals(0, res.exitCode)
            assertTrue("Expected warning about Release identity change:\n${res.output}", res.output.contains("REL_999"))
            val recoveryUploads = env.ghLog.readLines().filter {
                it.contains("release upload v1.0.0") && it.contains("/dist/.release-backup/")
            }
            assertTrue(
                "Rollback MUST NOT overwrite a different Release object:\n${env.ghLog.readText()}",
                recoveryUploads.isEmpty()
            )
        }

        // Subcase 3: During failed upload, another publisher concurrently replaces .apk with a third-party file
        // (different size & digest on the same Release ID) -> rollback MUST refuse to clobber the third-party .apk!
        run {
            val env = createIsolatedRepo()
            git(env.repoDir, "tag", "-a", "v1.0.0", "-m", "Release v1.0.0")
            git(env.repoDir, "push", "origin", "v1.0.0")

            val assetsStateFile = File(env.repoDir.parentFile, "third_party_replace_assets.txt").apply {
                writeText(
                    """
                    PureStream-v1.0.0-universal-release.apk|101|1001|2026-12-22T00:00:00Z|aaaa
                    PureStream-v1.0.0-universal-release.apk.sha256|102|1002|2026-12-22T00:00:00Z|bbbb
                    """.trimIndent() + "\n"
                )
            }
            val thirdPartyReplaceHook = File(env.binDir, "third_party_replace_on_fail.sh").apply {
                writeText(
                    """
                    #!/usr/bin/env bash
                    set -euo pipefail
                    cat > "${assetsStateFile.absolutePath}" <<'EOF'
                    PureStream-v1.0.0-universal-release.apk|888|99999|2026-12-22T00:06:00Z|deadbeefdeadbeefdeadbeefdeadbeefdeadbeefdeadbeefdeadbeefdeadbeef
                    PureStream-v1.0.0-universal-release.apk.sha256|102|1002|2026-12-22T00:00:00Z|bbbb
                    EOF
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
                    "STUB_GH_ASSETS_STATE_FILE" to assetsStateFile.absolutePath,
                    "STUB_GH_FAIL_FIRST_UPLOAD" to "true",
                    "STUB_GH_ON_UPLOAD_FAIL_SCRIPT" to thirdPartyReplaceHook.absolutePath
                )
            )
            assertNotEquals(0, res.exitCode)
            assertTrue(
                "Expected warning that third-party asset replacement was skipped:\n${res.output}",
                res.output.contains("其他发布者") || res.output.contains("跳过自动覆盖恢复")
            )
            val recoveryUploads = env.ghLog.readLines().filter {
                it.contains("release upload v1.0.0") && it.contains("/dist/.release-backup/")
            }
            assertTrue(
                "Rollback MUST NOT clobber a third-party publisher's asset:\n${env.ghLog.readText()}",
                recoveryUploads.isEmpty()
            )
        }
    }

    @Test
    fun `release aborts in preflight when GH_HOST disagrees with GitHub origin and pins HOST OWNER REPO when aligned`() {
        // Exact Codex Round 4 Finding #4 Repro 1: GH_HOST=ghe.example.com vs github.com origin
        val env = createIsolatedRepo()
        git(env.repoDir, "remote", "set-url", "origin", "https://github.com/Kasugano-bot/stream.git")

        val badHostRes = runLocalCiRelease(
            env,
            ghReleaseState = "missing",
            "v1.0.0",
            "--skip-tests",
            "--allow-debug-sign",
            extraEnv = mapOf("GH_HOST" to "ghe.example.com")
        )
        assertNotEquals("Expected preflight failure when GH_HOST disagrees with origin host", 0, badHostRes.exitCode)
        assertTrue(
            "Expected GH_HOST mismatch message:\n${badHostRes.output}",
            badHostRes.output.contains("GH_HOST") && badHostRes.output.contains("github.com")
        )
        assertFalse("gradlew must NOT run when GH_HOST disagrees", env.gradlewLog.exists())
        assertFalse("gh must NOT run when GH_HOST disagrees", env.ghLog.exists())

        // Also reject GH_REPO specifying a different host
        val badRepoHostRes = runLocalCiRelease(
            env,
            ghReleaseState = "missing",
            "v1.0.0",
            "--skip-tests",
            "--allow-debug-sign",
            extraEnv = mapOf("GH_REPO" to "ghe.example.com/Kasugano-bot/stream")
        )
        assertNotEquals("Expected preflight failure when GH_REPO host disagrees with origin", 0, badRepoHostRes.exitCode)
        assertFalse("gradlew must NOT run when GH_REPO host disagrees", env.gradlewLog.exists())
        assertFalse("gh must NOT run when GH_REPO host disagrees", env.ghLog.exists())

        // Aligned GH_HOST (case-insensitive) succeeds and pins -R github.com/Kasugano-bot/stream + GH_HOST=github.com
        val gitShimDir = createGitOriginTransportShim(env)
        val hostLog = File(env.repoDir.parentFile, "gh_host.log")
        val currentPath = System.getenv("PATH").orEmpty()
        val okRes = runLocalCiRelease(
            env,
            ghReleaseState = "missing",
            "v1.0.0",
            "--skip-tests",
            "--allow-debug-sign",
            extraEnv = mapOf(
                "PATH" to "${gitShimDir.absolutePath}:${env.binDir.absolutePath}:$currentPath",
                "GH_HOST" to "GITHUB.COM",
                "STUB_GH_HOST_LOG_FILE" to hostLog.absolutePath
            )
        )
        assertEquals("Expected aligned GH_HOST release to succeed:\n${okRes.output}", 0, okRes.exitCode)
        val ghLines = env.ghLog.readLines().filter { it.isNotBlank() }
        assertTrue(ghLines.isNotEmpty() && ghLines.all { it.contains("-R github.com/Kasugano-bot/stream") })
        val recordedHosts = hostLog.readLines().filter { it.isNotBlank() }
        assertTrue(
            "Every gh invocation must run with normalized GH_HOST=github.com:\n$recordedHosts",
            recordedHosts.isNotEmpty() && recordedHosts.all { it == "github.com" }
        )
    }

    @Test
    fun `release aborts before push or upload when origin URL drifts during build`() {
        // Exact Codex Round 4 Finding #4 Repro 2: origin URL changed mid-build
        val env = createIsolatedRepo()
        val otherBare = tempFolder.newFolder("drifted_origin_${System.nanoTime()}.git")
        git(otherBare, "init", "--bare", "--initial-branch=main")

        File(env.repoDir, "gradlew").apply {
            writeText(
                """
                #!/usr/bin/env bash
                set -euo pipefail
                printf '%s\n' "$*" >> "${env.gradlewLog.absolutePath}"
                build_dir="app/build"
                for arg in "$@"; do
                  case "${'$'}arg" in
                    -PpureStreamBuildDir=*)
                      build_dir="${'$'}{arg#-PpureStreamBuildDir=}"
                      ;;
                  esac
                done
                mkdir -p "${'$'}build_dir/outputs/apk/release"
                printf '\x50\x4b\x03\x04TEST_APK_PAYLOAD' > "${'$'}build_dir/outputs/apk/release/app-release.apk"
                git remote set-url origin "${otherBare.absolutePath}"
                """.trimIndent()
            )
            setExecutable(true)
        }
        git(env.repoDir, "add", "gradlew")
        git(env.repoDir, "commit", "-m", "Install origin-drift gradlew stub")
        git(env.repoDir, "push", "origin", "main")

        val res = runLocalCiRelease(
            env,
            ghReleaseState = "missing",
            "v1.0.0",
            "--skip-tests",
            "--allow-debug-sign"
        )
        assertNotEquals("Expected non-zero exit when origin URL drifts during build", 0, res.exitCode)
        assertTrue(
            "Output should report origin URL drift:\n${res.output}",
            res.output.contains("origin") && res.output.contains("漂移")
        )
        assertTrue("gradlew should have run before post-build verification caught drift", env.gradlewLog.exists())
        val ghCalls = if (env.ghLog.exists()) env.ghLog.readText() else ""
        assertFalse("gh release create must NOT execute after origin URL drifted:\n$ghCalls", ghCalls.contains("release create"))
        assertFalse("gh release upload must NOT execute after origin URL drifted:\n$ghCalls", ghCalls.contains("release upload"))
        // Tag must NOT have been pushed to either original or drifted bare remote
        assertEquals("", git(env.bareOriginDir, "ls-remote", "--tags", ".", "refs/tags/v1.0.0"))
        assertEquals("", git(otherBare, "ls-remote", "--tags", ".", "refs/tags/v1.0.0"))
    }

    @Test
    fun `release replace-assets rollback refuses size-only match without digest and preserves backups`() {
        // Exact Codex Round 4 Finding #4 Repro 3A:
        // Pre-existing .apk replaced with an EQUAL-LENGTH file WITHOUT digest -> must NOT clobber!
        run {
            val env = createIsolatedRepo()
            git(env.repoDir, "tag", "-a", "v1.0.0", "-m", "Release v1.0.0")
            git(env.repoDir, "push", "origin", "v1.0.0")

            val assetsStateFile = File(env.repoDir.parentFile, "no_digest_equal_len_apk.txt").apply {
                writeText(
                    """
                    PureStream-v1.0.0-universal-release.apk|101|1001|2026-12-22T00:00:00Z|
                    PureStream-v1.0.0-universal-release.apk.sha256|102|1002|2026-12-22T00:00:00Z|
                    """.trimIndent() + "\n"
                )
            }
            val equalLenNoDigestHook = File(env.binDir, "equal_len_no_digest_apk.sh").apply {
                writeText(
                    """
                    #!/usr/bin/env bash
                    set -euo pipefail
                    for f in "$@"; do
                      bn="$(basename "${'$'}f")"
                      if [[ "${'$'}bn" == *.apk ]]; then
                        fsize="$(wc -c < "${'$'}f" | tr -d ' ')"
                        cat > "${assetsStateFile.absolutePath}" <<EOF
                    ${'$'}bn|777|${'$'}fsize|2026-12-22T00:08:00Z|
                    PureStream-v1.0.0-universal-release.apk.sha256|102|1002|2026-12-22T00:00:00Z|
                    EOF
                      fi
                    done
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
                    "STUB_GH_ASSETS_STATE_FILE" to assetsStateFile.absolutePath,
                    "STUB_GH_FAIL_FIRST_UPLOAD" to "true",
                    "STUB_GH_ON_UPLOAD_FAIL_SCRIPT" to equalLenNoDigestHook.absolutePath
                )
            )
            assertNotEquals(0, res.exitCode)
            assertTrue(
                "Expected refusal of size-only match with manual recovery guidance:\n${res.output}",
                res.output.contains("digest") && res.output.contains("手动恢复")
            )
            val recoveryUploads = env.ghLog.readLines().filter {
                it.contains("release upload v1.0.0") && it.contains("/dist/.release-backup/")
            }
            assertTrue(
                "Rollback MUST NOT overwrite equal-length asset lacking digest:\n${env.ghLog.readText()}",
                recoveryUploads.isEmpty()
            )
            assertTrue("Backup directory must remain intact", File(env.repoDir, "dist/.release-backup").exists())
        }

        // Exact Codex Round 4 Finding #4 Repro 3B:
        // Newly-added .sha256 has EQUAL byte length to staged .sha256 but NO digest -> must NOT delete!
        run {
            val env = createIsolatedRepo()
            git(env.repoDir, "tag", "-a", "v1.0.0", "-m", "Release v1.0.0")
            git(env.repoDir, "push", "origin", "v1.0.0")

            val assetsStateFile = File(env.repoDir.parentFile, "no_digest_equal_len_new_sha.txt").apply {
                writeText("PureStream-v1.0.0-universal-release.apk|101|1001|2026-12-22T00:00:00Z|\n")
            }
            val equalLenNewShaHook = File(env.binDir, "equal_len_no_digest_new_sha.sh").apply {
                writeText(
                    """
                    #!/usr/bin/env bash
                    set -euo pipefail
                    for f in "$@"; do
                      bn="$(basename "${'$'}f")"
                      if [[ "${'$'}bn" == *.sha256 ]]; then
                        fsize="$(wc -c < "${'$'}f" | tr -d ' ')"
                        cat > "${assetsStateFile.absolutePath}" <<EOF
                    PureStream-v1.0.0-universal-release.apk|101|1001|2026-12-22T00:00:00Z|
                    ${'$'}bn|888|${'$'}fsize|2026-12-22T00:08:00Z|
                    EOF
                      fi
                    done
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
                    "STUB_GH_ASSETS_STATE_FILE" to assetsStateFile.absolutePath,
                    "STUB_GH_FAIL_APK_AFTER_SHA" to "true",
                    "STUB_GH_ON_UPLOAD_FAIL_SCRIPT" to equalLenNewShaHook.absolutePath
                )
            )
            assertNotEquals(0, res.exitCode)
            assertTrue(
                "Expected warning refusing deletion without digest:\n${res.output}",
                res.output.contains("digest") && res.output.contains("跳过自动删除")
            )
            val ghCalls = env.ghLog.readText()
            assertFalse("Rollback MUST NOT delete newly observed asset without digest:\n$ghCalls", ghCalls.contains("delete-asset"))
            assertFalse("Rollback MUST NOT call gh api DELETE without digest:\n$ghCalls", ghCalls.contains("api -X DELETE"))
            assertTrue("Backup directory must remain intact", File(env.repoDir, "dist/.release-backup").exists())
            assertTrue(
                "Equal-length asset without digest must stay intact in live state",
                assetsStateFile.readText().contains("PureStream-v1.0.0-universal-release.apk.sha256|888|")
            )
        }
    }

    @Test
    fun `release replace-assets rollback restores pre-existing asset and deletes newly added asset by verified asset ID when digests match`() {
        // Exact Codex Round 4 Finding #4 Repro 4:
        // GitHub origin + pre-existing .apk replaced with our staged .apk (matching sha256 digest)
        // + newly added .sha256 (matching sha256 digest, databaseId=502) ->
        // rollback restores backed-up .apk AND deletes asset 502 via verified gh api -X DELETE!
        val env = createIsolatedRepo()
        git(env.repoDir, "tag", "-a", "v1.0.0", "-m", "Release v1.0.0")
        git(env.repoDir, "push", "origin", "v1.0.0")
        git(env.repoDir, "remote", "set-url", "origin", "https://github.com/Kasugano-bot/stream.git")

        val assetsStateFile = File(env.repoDir.parentFile, "verified_digest_rollback.txt").apply {
            writeText("PureStream-v1.0.0-universal-release.apk|101|1001|2026-12-22T00:00:00Z|\n")
        }
        val replaceApkAndAddShaHook = File(env.binDir, "replace_apk_and_add_sha_with_digest.sh").apply {
            writeText(
                """
                #!/usr/bin/env bash
                set -euo pipefail
                : > "${assetsStateFile.absolutePath}"
                for f in "$@"; do
                  bn="$(basename "${'$'}f")"
                  fsize="$(wc -c < "${'$'}f" | tr -d ' ')"
                  if command -v sha256sum >/dev/null 2>&1; then
                    fsha="$(sha256sum "${'$'}f" | awk '{print tolower($1)}')"
                  else
                    fsha="$(shasum -a 256 "${'$'}f" | awk '{print tolower($1)}')"
                  fi
                  if [[ "${'$'}bn" == *.sha256 ]]; then
                    printf '%s|502|%s|2026-12-22T00:09:00Z|%s\n' "${'$'}bn" "${'$'}fsize" "${'$'}fsha" >> "${assetsStateFile.absolutePath}"
                  else
                    printf '%s|501|%s|2026-12-22T00:09:00Z|%s\n' "${'$'}bn" "${'$'}fsize" "${'$'}fsha" >> "${assetsStateFile.absolutePath}"
                  fi
                done
                """.trimIndent()
            )
            setExecutable(true)
        }

        val gitShimDir = createGitOriginTransportShim(env)
        val currentPath = System.getenv("PATH").orEmpty()
        val res = runLocalCiRelease(
            env,
            ghReleaseState = "exists",
            "v1.0.0",
            "--skip-tests",
            "--allow-debug-sign",
            "--replace-assets",
            extraEnv = mapOf(
                "PATH" to "${gitShimDir.absolutePath}:${env.binDir.absolutePath}:$currentPath",
                "STUB_GH_ASSETS_STATE_FILE" to assetsStateFile.absolutePath,
                "STUB_GH_FAIL_FIRST_UPLOAD" to "true",
                "STUB_GH_ON_UPLOAD_FAIL_SCRIPT" to replaceApkAndAddShaHook.absolutePath
            )
        )
        assertNotEquals(0, res.exitCode)
        val ghLines = env.ghLog.readLines().filter { it.isNotBlank() }

        // 1. Pre-existing .apk (whose digest matched our staged .apk) was restored from backup
        assertTrue(
            "Expected rollback upload of backed-up .apk with pinned -R github.com/Kasugano-bot/stream:\n${ghLines.joinToString("\n")}",
            ghLines.any {
                it.contains("release upload v1.0.0") &&
                    it.contains("/dist/.release-backup/") &&
                    it.contains("PureStream-v1.0.0-universal-release.apk") &&
                    it.contains("--clobber") &&
                    it.contains("-R github.com/Kasugano-bot/stream")
            }
        )
        // 2. Newly-added .sha256 (whose digest matched our staged .sha256) was deleted by verified asset ID 502 via gh api
        assertTrue(
            "Expected asset-ID-verified deletion via gh api -X DELETE --hostname github.com repos/Kasugano-bot/stream/releases/assets/502:\n${ghLines.joinToString("\n")}",
            ghLines.any {
                it.contains("api -X DELETE --hostname github.com repos/Kasugano-bot/stream/releases/assets/502")
            }
        )
        // 3. Final live asset state contains ONLY the restored .apk (zero orphaned .sha256!)
        val finalAssets = assetsStateFile.readLines().filter { it.isNotBlank() }.map { it.substringBefore('|') }
        assertEquals(listOf("PureStream-v1.0.0-universal-release.apk"), finalAssets)
    }
}
