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
                val tvVersionCode = 101
                val tvVersionName = "1.0.0-tv.1"
                android {
                    buildToolsVersion = "test-tools"
                    defaultConfig {
                        versionCode = requestedVersionCode ?: 100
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
                flavor=phone
                if [[ "$*" == *assembleTvRelease* ]]; then flavor=tv; fi
                mkdir -p "${'$'}build_dir/outputs/apk/${'$'}flavor/release"
                printf '\x50\x4b\x03\x04TEST_APK_PAYLOAD' > "${'$'}build_dir/outputs/apk/${'$'}flavor/release/app-${'$'}flavor-release.apk"
                """.trimIndent()
            )
            setExecutable(true)
        }
        assertTrue(gradlewStub.canExecute())

        // Stub package metadata using the version arguments captured at assembly time.
        File(toolsDir, "aapt").apply {
            writeText(
                """
                #!/usr/bin/env bash
                set -eu
                if [[ "${'$'}1" == list ]]; then
                  echo "classes.dex"
                  if [[ -n "${'$'}{STUB_TV_REGION_ASSET:-}" ]]; then echo "assets/regions.psip"; fi
                  if [[ -n "${'$'}{STUB_TV_SINGLE_ABI:-}" ]]; then echo "lib/arm64-v8a/libtest.so"; fi
                  if [[ -n "${'$'}{STUB_TV_PARTIAL_ARM:-}" ]]; then
                    for abi in armeabi-v7a arm64-v8a x86 x86_64; do
                      echo "lib/${'$'}abi/libtest.so"
                      if [[ "${'$'}abi" != armeabi-v7a ]]; then echo "lib/${'$'}abi/libother.so"; fi
                    done
                  fi
                  exit 0
                fi
                args="${'$'}(tail -1 "${gradlewLog.absolutePath}")"
                version="${'$'}{args#*-PappVersionName=}"
                version="${'$'}{version%% *}"
                code="${'$'}{args#*-PappVersionCode=}"
                code="${'$'}{code%% *}"
                package=io.github.kasuganobot.stream
                if [[ "${'$'}args" == *assembleTvRelease* ]]; then package+=.tv; fi
                echo "package: name='${'$'}{STUB_PACKAGE:-${'$'}package}' versionCode='${'$'}{STUB_APK_VERSION_CODE:-${'$'}code}' versionName='${'$'}version'"
                if [[ "${'$'}package" == *.tv && -z "${'$'}{STUB_TV_NO_LAUNCHER:-}" ]]; then
                  echo "sdkVersion:'${'$'}{STUB_TV_MIN_SDK:-23}'"
                  echo "targetSdkVersion:'${'$'}{STUB_TV_TARGET_SDK:-33}'"
                  echo "launchable-activity: name='MainActivity'"
                  echo "leanback-launchable-activity: name='MainActivity' banner='res/tv.xml'"
                  echo "uses-feature-not-required: name='android.hardware.touchscreen'"
                  echo "uses-feature-not-required: name='android.software.leanback'"
                fi
                """.trimIndent()
            )
            setExecutable(true)
        }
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
                echo "Verified using v1 scheme (JAR signing): ${'$'}{STUB_TV_V1:-true}"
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
        // - STUB_GH_OMIT_RELEASE_DB_ID (true | false; simulates missing numeric release databaseId)
        // - STUB_GH_OMIT_ASSET_DB_ID (true | false; simulates missing numeric asset databaseId)
        // - STUB_GH_RELEASE_ASSETS (optional comma-separated asset names; defaults to APK + SHA256)
        // - STUB_GH_ASSETS_STATE_FILE (optional file tracking live assets across view/api download/delete/upload;
        //   each line is "name" OR "name|id|size|updatedAt|digest")
        // - STUB_GH_ON_DOWNLOAD_SCRIPT (optional path to script executed during asset download backup)
        // - STUB_GH_ON_DELETE_SCRIPT (optional path to script executed before DELETE asset)
        // - STUB_GH_DELETE_DROP_AFTER_SERVER_DELETE_ID (optional asset ID deleted server-side then fails non-404)
        // - STUB_GH_DELETE_FAIL_BEFORE_SERVER_DELETE_ID (optional asset ID fails DELETE non-404 before server delete)
        // - STUB_GH_FAIL_RELEASE_VIEW_AFTER_COUNT (optional int N; fails gh release view calls after N successes)
        // - STUB_GH_ON_UPLOAD_ATTEMPT_SCRIPT (optional path to script executed on POST release asset upload;
        //   receives <target_rel_id> <asset_name> <input_file>)
        // - STUB_GH_ON_UPLOAD_FAIL_SCRIPT (optional path to script executed right before simulated upload failure)
        // - STUB_GH_UPLOAD_CAPTURE_DIR (optional dir where uploaded files are copied for inspection)
        // - STUB_GH_FAIL_FIRST_UPLOAD (true | false; fails first POST upload)
        // - STUB_GH_FAIL_SECOND_UPLOAD (true | false; lets first POST upload succeed with ID 501 then fails second POST upload)
        // - STUB_GH_FAIL_UPLOAD_NAME_SUFFIX (optional suffix, e.g. ".sha256", that fails on first POST attempt)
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

                stub_extract_repo_and_host() {
                  local host="${'$'}{GH_HOST:-github.com}"
                  local repo="test/stream"
                  local args=("$@")
                  local i=0
                  while [[ ${'$'}i -lt ${'$'}{#args[@]} ]]; do
                    if [[ "${'$'}{args[${'$'}i]}" == "-R" || "${'$'}{args[${'$'}i]}" == "--repo" ]]; then
                      local spec="${'$'}{args[$((i + 1))]:-}"
                      if [[ "${'$'}spec" =~ ^([^/]+\.[^/]+)/([^/]+/[^/]+)$ ]]; then
                        host="${'$'}{BASH_REMATCH[1]}"
                        repo="${'$'}{BASH_REMATCH[2]}"
                      elif [[ "${'$'}spec" =~ ^[^/]+/[^/]+$ ]]; then
                        repo="${'$'}spec"
                      fi
                    elif [[ "${'$'}{args[${'$'}i]}" == "--hostname" ]]; then
                      host="${'$'}{args[$((i + 1))]:-${'$'}host}"
                    fi
                    i=$((i + 1))
                  done
                  printf '%s|%s\n' "${'$'}host" "${'$'}repo"
                }

                stub_init_default_state() {
                  local state_file="$1"
                  local tag="$2"
                  if [[ ! -f "${'$'}state_file" ]]; then
                    if [[ -n "${'$'}{STUB_GH_RELEASE_ASSETS:-}" ]]; then
                      : > "${'$'}state_file"
                      local idx=1
                      IFS=',' read -r -a asset_arr <<< "${'$'}{STUB_GH_RELEASE_ASSETS}"
                      for aname in "${'$'}{asset_arr[@]}"; do
                        [[ -z "${'$'}aname" ]] && continue
                        printf '%s|%s|%s|2026-12-22T00:00:00Z|\n' "${'$'}aname" "$((100 + idx))" "$((1000 + idx))" >> "${'$'}state_file"
                        idx=$((idx + 1))
                      done
                    else
                      cat > "${'$'}state_file" <<EOF
                PureStream-${'$'}tag-universal-release.apk|101|1001|2026-12-22T00:00:00Z|
                PureStream-${'$'}tag-universal-release.apk.sha256|102|1002|2026-12-22T00:00:00Z|
                EOF
                    fi
                  fi
                }

                stub_active_state_file() {
                  local tag="${'$'}{1:-v1.0.0}"
                  local default_state_file="${ghLog.absolutePath}.default_assets_state"
                  if [[ -n "${'$'}{STUB_GH_ASSETS_STATE_FILE:-}" ]]; then
                    printf '%s\n' "${'$'}{STUB_GH_ASSETS_STATE_FILE}"
                  else
                    stub_init_default_state "${'$'}default_state_file" "${'$'}tag"
                    printf '%s\n' "${'$'}default_state_file"
                  fi
                }

                stub_current_release_meta() {
                  local rel_id="${'$'}{STUB_GH_RELEASE_ID:-REL_100}"
                  local rel_db_id="${'$'}{STUB_GH_RELEASE_DB_ID:-100}"
                  local rel_is_draft="${'$'}{STUB_GH_RELEASE_IS_DRAFT:-false}"
                  local meta_src=""
                  if [[ -n "${'$'}{STUB_GH_RELEASE_META_FILE:-}" && -f "${'$'}{STUB_GH_RELEASE_META_FILE}" ]]; then
                    meta_src="${'$'}{STUB_GH_RELEASE_META_FILE}"
                  elif [[ -f "${ghLog.absolutePath}.live_release_meta" ]]; then
                    meta_src="${ghLog.absolutePath}.live_release_meta"
                  fi
                  if [[ -n "${'$'}meta_src" ]]; then
                    local file_id="" file_db_id="" file_draft=""
                    IFS='|' read -r file_id file_db_id file_draft < "${'$'}meta_src"
                    [[ -n "${'$'}file_id" ]] && rel_id="${'$'}file_id"
                    [[ -n "${'$'}file_db_id" ]] && rel_db_id="${'$'}file_db_id"
                    [[ -n "${'$'}file_draft" ]] && rel_is_draft="${'$'}file_draft"
                  fi
                  printf '%s|%s|%s\n' "${'$'}rel_id" "${'$'}rel_db_id" "${'$'}rel_is_draft"
                }

                stub_write_release_meta() {
                  local w_id="$1"
                  local w_db_id="$2"
                  local w_draft="$3"
                  printf '%s|%s|%s\n' "${'$'}w_id" "${'$'}w_db_id" "${'$'}w_draft" > "${ghLog.absolutePath}.live_release_meta"
                  if [[ -n "${'$'}{STUB_GH_RELEASE_META_FILE:-}" ]]; then
                    printf '%s|%s|%s\n' "${'$'}w_id" "${'$'}w_db_id" "${'$'}w_draft" > "${'$'}{STUB_GH_RELEASE_META_FILE}"
                  fi
                }

                stub_current_release_state() {
                  local st="${'$'}{STUB_GH_RELEASE_STATE:-missing}"
                  if [[ -n "${'$'}{STUB_GH_RELEASE_STATE_FILE:-}" && -f "${'$'}{STUB_GH_RELEASE_STATE_FILE}" ]]; then
                    st="$(tr -d '\r\n' < "${'$'}{STUB_GH_RELEASE_STATE_FILE}")"
                  elif [[ -f "${ghLog.absolutePath}.live_release_state" ]]; then
                    st="$(tr -d '\r\n' < "${ghLog.absolutePath}.live_release_state")"
                  fi
                  printf '%s\n' "${'$'}st"
                }

                stub_write_release_state() {
                  printf '%s\n' "$1" > "${ghLog.absolutePath}.live_release_state"
                  if [[ -n "${'$'}{STUB_GH_RELEASE_STATE_FILE:-}" ]]; then
                    printf '%s\n' "$1" > "${'$'}{STUB_GH_RELEASE_STATE_FILE}"
                  fi
                }

                stub_current_release_tag() {
                  if [[ -f "${ghLog.absolutePath}.live_release_tag" ]]; then
                    tr -d '\r\n' < "${ghLog.absolutePath}.live_release_tag"
                  else
                    printf 'v1.0.0\n'
                  fi
                }

                stub_effective_omit_digest() {
                  if [[ -f "${ghLog.absolutePath}.omit_asset_digest_override" ]]; then
                    tr -d '\r\n' < "${ghLog.absolutePath}.omit_asset_digest_override"
                  else
                    printf '%s\n' "${'$'}{STUB_GH_OMIT_ASSET_DIGEST:-false}"
                  fi
                }

                stub_format_asset_json() {
                  local line="$1"
                  local tag="$2"
                  local idx="$3"
                  local host="$4"
                  local repo="$5"
                  local aname aid asize aupd adigest
                  IFS='|' read -r aname aid asize aupd adigest <<< "${'$'}line"
                  [[ -z "${'$'}aid" ]] && aid="$((100 + idx))"
                  [[ -z "${'$'}asize" ]] && asize="$((1000 + idx))"
                  [[ -z "${'$'}aupd" ]] && aupd="2026-12-22T00:00:00Z"
                  local digest_part=""
                  if [[ -n "${'$'}adigest" && "$(stub_effective_omit_digest)" != "true" ]]; then
                    digest_part=',"digest":"sha256:'"${'$'}adigest"'"'
                  fi
                  if [[ "${'$'}{STUB_GH_OMIT_ASSET_DB_ID:-false}" == "true" ]]; then
                    printf '{"name":"%s","id":"RA_%s","url":"https://%s/%s/releases/download/%s/%s","size":%s,"updatedAt":"%s"%s}' \
                      "${'$'}aname" "${'$'}aid" "${'$'}host" "${'$'}repo" "${'$'}tag" "${'$'}aname" "${'$'}asize" "${'$'}aupd" "${'$'}digest_part"
                  else
                    printf '{"name":"%s","id":"RA_%s","databaseId":%s,"apiUrl":"https://api.%s/repos/%s/releases/assets/%s","url":"https://%s/%s/releases/download/%s/%s","size":%s,"updatedAt":"%s"%s}' \
                      "${'$'}aname" "${'$'}aid" "${'$'}aid" "${'$'}host" "${'$'}repo" "${'$'}aid" "${'$'}host" "${'$'}repo" "${'$'}tag" "${'$'}aname" "${'$'}asize" "${'$'}aupd" "${'$'}digest_part"
                  fi
                }

                stub_upsert_asset() {
                  local state_file="$1"
                  local asset_name="$2"
                  local file_path="$3"
                  local new_id="$4"
                  local fsize fsha
                  fsize="$(wc -c < "${'$'}file_path" | tr -d ' ')"
                  fsha="$(stub_sha256 "${'$'}file_path")"
                  if [[ -f "${'$'}state_file" ]]; then
                    awk -F'|' -v n="${'$'}asset_name" '$1 != n' "${'$'}state_file" > "${'$'}{state_file}.tmp" || true
                    mv "${'$'}{state_file}.tmp" "${'$'}state_file"
                  fi
                  printf '%s|%s|%s|2026-12-22T00:05:00Z|%s\n' "${'$'}asset_name" "${'$'}new_id" "${'$'}fsize" "${'$'}fsha" >> "${'$'}state_file"
                  cp -f "${'$'}file_path" "${ghLog.absolutePath}.asset_bytes_${'$'}new_id"
                }

                stub_next_asset_id() {
                  local counter_file="${ghLog.absolutePath}.next_asset_id"
                  local next_id=501
                  if [[ -f "${'$'}counter_file" ]]; then
                    next_id="$(cat "${'$'}counter_file")"
                  fi
                  echo $((next_id + 1)) > "${'$'}counter_file"
                  printf '%s\n' "${'$'}next_id"
                }

                if [[ "${'$'}1" == "repo" && "${'$'}2" == "view" ]]; then
                  IFS='|' read -r rel_host rel_repo <<< "$(stub_extract_repo_and_host "$@")"
                  printf '{"nameWithOwner":"%s","url":"https://%s/%s"}\n' "${'$'}rel_repo" "${'$'}rel_host" "${'$'}rel_repo"
                  exit 0
                fi
                if [[ "${'$'}1" == "release" && "${'$'}2" == "view" ]]; then
                  state="${'$'}{STUB_GH_RELEASE_STATE:-missing}"
                  if [[ -n "${'$'}{STUB_GH_RELEASE_STATE_FILE:-}" && -f "${'$'}{STUB_GH_RELEASE_STATE_FILE}" ]]; then
                    state="$(tr -d '\r\n' < "${'$'}{STUB_GH_RELEASE_STATE_FILE}")"
                  elif [[ -f "${ghLog.absolutePath}.live_release_state" ]]; then
                    state="$(tr -d '\r\n' < "${ghLog.absolutePath}.live_release_state")"
                  fi
                  if [[ "${'$'}*" == *"--json url"* ]]; then
                    if [[ "${'$'}{STUB_GH_FAIL_URL_VIEW:-false}" == "true" ]]; then
                      echo "HTTP 404: release not found (simulated --json url failure)" >&2
                      exit 1
                    fi
                    if [[ "${'$'}{STUB_GH_EMPTY_URL_VIEW:-false}" == "true" ]]; then
                      echo ""
                      exit 0
                    fi
                    echo "https://github.com/test/stream/releases/tag/${'$'}3"
                    exit 0
                  fi
                  if [[ -n "${'$'}{STUB_GH_FAIL_RELEASE_VIEW_AFTER_COUNT:-}" ]]; then
                    rv_count_file="${ghLog.absolutePath}.release_view_count"
                    rv_count=0
                    if [[ -f "${'$'}rv_count_file" ]]; then
                      rv_count="$(cat "${'$'}rv_count_file")"
                    fi
                    rv_count=$((rv_count + 1))
                    echo "${'$'}rv_count" > "${'$'}rv_count_file"
                    if [[ "${'$'}rv_count" -gt "${'$'}{STUB_GH_FAIL_RELEASE_VIEW_AFTER_COUNT}" ]]; then
                      if [[ "${'$'}{STUB_GH_RELEASE_VIEW_FAIL_CODE:-503}" == "404" ]]; then
                        echo "HTTP 404: release not found (simulated release view 404 on call ${'$'}rv_count)" >&2
                      else
                        echo "HTTP 503: Service Unavailable (simulated release view failure on call ${'$'}rv_count)" >&2
                      fi
                      exit 1
                    fi
                  fi
                  case "${'$'}state" in
                    exists)
                      IFS='|' read -r rel_host rel_repo <<< "$(stub_extract_repo_and_host "$@")"
                      IFS='|' read -r rel_id rel_db_id rel_is_draft <<< "$(stub_current_release_meta)"
                      tc_part=""
                      if [[ -n "${'$'}{STUB_GH_IS_PRERELEASE:-}" ]]; then
                        tc_part=',"isPrerelease":'"${'$'}STUB_GH_IS_PRERELEASE"
                      fi
                      if [[ -n "${'$'}{STUB_GH_TARGET_COMMITISH:-}" ]]; then
                        tc_part+=',"targetCommitish":"'"${'$'}{STUB_GH_TARGET_COMMITISH}"'"'
                      fi
                      url_part=""
                      if [[ "${'$'}{STUB_GH_OMIT_RELEASE_URL:-false}" != "true" ]]; then
                        url_part=',"url":"https://'"${'$'}rel_host"'/'"${'$'}rel_repo"'/releases/tag/'"${'$'}3"'"'
                      fi
                      active_state_file="$(stub_active_state_file "${'$'}3")"
                      assets_json=""
                      idx=1
                      if [[ -f "${'$'}active_state_file" ]]; then
                        while IFS= read -r aline; do
                          [[ -z "${'$'}aline" ]] && continue
                          if [[ -n "${'$'}assets_json" ]]; then
                            assets_json="${'$'}assets_json,"
                          fi
                          assets_json="${'$'}assets_json$(stub_format_asset_json "${'$'}aline" "${'$'}3" "${'$'}idx" "${'$'}rel_host" "${'$'}rel_repo")"
                          idx=$((idx + 1))
                        done < "${'$'}active_state_file"
                      fi
                      if [[ "${'$'}{STUB_GH_OMIT_RELEASE_DB_ID:-false}" == "true" ]]; then
                        echo '{"id":"'"${'$'}rel_id"'","isDraft":'"${'$'}rel_is_draft"',"tagName":"'"${'$'}3"'","assets":['"${'$'}assets_json"']'"${'$'}tc_part${'$'}url_part"'}'
                      else
                        echo '{"id":"'"${'$'}rel_id"'","databaseId":'"${'$'}rel_db_id"',"isDraft":'"${'$'}rel_is_draft"',"tagName":"'"${'$'}3"'","apiUrl":"https://api.'"${'$'}rel_host"'/repos/'"${'$'}rel_repo"'/releases/'"${'$'}rel_db_id"'","uploadUrl":"https://uploads.'"${'$'}rel_host"'/repos/'"${'$'}rel_repo"'/releases/'"${'$'}rel_db_id"'/assets{?name,label}","assets":['"${'$'}assets_json"']'"${'$'}tc_part${'$'}url_part"'}'
                      fi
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
                if [[ "${'$'}1" == "api" ]]; then
                  method="GET"
                  endpoint=""
                  input_file=""
                  accept_header=""
                  api_host="${'$'}{GH_HOST:-github.com}"
                  gql_owner=""
                  gql_name=""
                  gql_tag=""
                  gql_qualified_tag=""
                  gql_release_node_id=""
                  gql_query=""
                  gql_apk_name=""
                  gql_sha_name=""
                  shift
                  while [[ ${'$'}# -gt 0 ]]; do
                    case "${'$'}1" in
                      -X|--method)
                        method="${'$'}2"
                        shift 2
                        ;;
                      --hostname)
                        api_host="${'$'}2"
                        shift 2
                        ;;
                      -H|--header)
                        if [[ "${'$'}2" == Accept:* ]]; then
                          accept_header="${'$'}2"
                        fi
                        shift 2
                        ;;
                      --input)
                        input_file="${'$'}2"
                        shift 2
                        ;;
                      -f|--raw-field|-F|--field)
                        kv="${'$'}2"
                        case "${'$'}kv" in
                          query=*) gql_query="${'$'}{kv#query=}" ;;
                          owner=*) gql_owner="${'$'}{kv#owner=}" ;;
                          name=*) gql_name="${'$'}{kv#name=}" ;;
                          tag=*) gql_tag="${'$'}{kv#tag=}" ;;
                          qualifiedTag=*) gql_qualified_tag="${'$'}{kv#qualifiedTag=}" ;;
                          releaseNodeId=*) gql_release_node_id="${'$'}{kv#releaseNodeId=}" ;;
                          apkName=*) gql_apk_name="${'$'}{kv#apkName=}" ;;
                          shaName=*) gql_sha_name="${'$'}{kv#shaName=}" ;;
                        esac
                        shift 2
                        ;;
                      *)
                        endpoint="${'$'}1"
                        shift
                        ;;
                    esac
                  done

                  # 0A. GraphQL joint atomic verification: gh api graphql
                  if [[ "${'$'}endpoint" == "graphql" ]]; then
                    effective_gql_tag="${'$'}{gql_tag:-${'$'}{gql_qualified_tag#refs/tags/}}"
                    [[ -z "${'$'}effective_gql_tag" ]] && effective_gql_tag="v1.0.0"
                    active_state_file="$(stub_active_state_file "${'$'}effective_gql_tag")"
                    if [[ -n "${'$'}{STUB_GH_ON_GRAPHQL_SCRIPT:-}" && -x "${'$'}{STUB_GH_ON_GRAPHQL_SCRIPT}" ]]; then
                      "${'$'}{STUB_GH_ON_GRAPHQL_SCRIPT}" "${'$'}effective_gql_tag" "${'$'}active_state_file"
                    fi
                    if [[ -n "${'$'}{STUB_GH_FAIL_GRAPHQL_CODE:-}" ]]; then
                      case "${'$'}{STUB_GH_FAIL_GRAPHQL_CODE}" in
                        404)
                          echo "HTTP 404: Not Found (simulated graphql failure)" >&2
                          exit 1
                          ;;
                        503)
                          echo "HTTP 503: Service Unavailable (simulated graphql failure)" >&2
                          exit 1
                          ;;
                        graphql_error)
                          echo '{"data":null,"errors":[{"message":"Simulated GraphQL resolver error"}]}'
                          exit 0
                          ;;
                        *)
                          echo "HTTP 500: GraphQL failure (${'$'}{STUB_GH_FAIL_GRAPHQL_CODE})" >&2
                          exit 1
                          ;;
                      esac
                    fi

                    bare_origin="${bareOrigin.absolutePath}"
                    ref_peeled_oid="$(git --git-dir="${'$'}bare_origin" rev-parse --verify -q "${'$'}{gql_qualified_tag}^{commit}" 2>/dev/null || true)"
                    ref_json="$(python3 -c '
                import json, subprocess, sys

                git_dir, qref = sys.argv[1:3]
                p = subprocess.run(["git", f"--git-dir={git_dir}", "rev-parse", "--verify", "-q", qref], capture_output=True, text=True)
                if p.returncode != 0 or not p.stdout.strip():
                    print("null")
                    sys.exit(0)

                def build_target(oid, depth_rem):
                    t = subprocess.run(["git", f"--git-dir={git_dir}", "cat-file", "-t", oid], capture_output=True, text=True)
                    otype = t.stdout.strip()
                    if otype == "commit":
                        return {"__typename": "Commit", "oid": oid}
                    if otype == "tag":
                        node = {"__typename": "Tag", "oid": oid}
                        if depth_rem > 0:
                            body = subprocess.run(["git", f"--git-dir={git_dir}", "cat-file", "tag", oid], capture_output=True, text=True).stdout
                            next_oid = ""
                            for line in body.splitlines():
                                if line.startswith("object "):
                                    next_oid = line.split(" ", 1)[1].strip()
                                    break
                            if next_oid:
                                node["target"] = build_target(next_oid, depth_rem - 1)
                        return node
                    return {"__typename": otype.capitalize() or "GitObject", "oid": oid}

                print(json.dumps({"target": build_target(p.stdout.strip(), 5)}))
                ' "${'$'}bare_origin" "${'$'}gql_qualified_tag")"

                    stub_build_filtered_assets_conn() {
                      local filter_name="$1"
                      python3 -c '
                import json, os, re, sys

                state_file, filter_name, omit_digest = sys.argv[1:4]
                matches = []
                idx = 1
                if os.path.isfile(state_file):
                    with open(state_file, "r", encoding="utf-8") as fh:
                        for raw in fh:
                            line = raw.rstrip("\r\n")
                            if not line:
                                continue
                            parts = line.split("|")
                            aname = parts[0] if len(parts) > 0 else ""
                            aid = parts[1] if len(parts) > 1 and parts[1] else str(100 + idx)
                            raw_sz = parts[2] if len(parts) > 2 else ""
                            if raw_sz.startswith("raw:"):
                                asize = f"__RAW_SIZE_TOK__{raw_sz[4:]}__"
                            elif raw_sz.isdigit():
                                asize = int(raw_sz)
                            else:
                                asize = 1000 + idx
                            adigest = parts[4] if len(parts) > 4 else ""
                            idx += 1
                            if aname == filter_name:
                                digest_val = f"sha256:{adigest}" if (adigest and omit_digest != "true") else None
                                matches.append({"id": f"RA_{aid}", "name": aname, "size": asize, "digest": digest_val})
                dumped = json.dumps({
                    "totalCount": len(matches),
                    "pageInfo": {"hasNextPage": len(matches) > 10},
                    "nodes": matches[:10],
                })
                print(re.sub(r"\"__RAW_SIZE_TOK__([^\"]+)__\"", r"\1", dumped))
                ' "${'$'}active_state_file" "${'$'}filter_name" "$(stub_effective_omit_digest)"
                    }

                    gql_state="$(stub_current_release_state)"
                    live_gql_tag="${'$'}effective_gql_tag"
                    if [[ -f "${ghLog.absolutePath}.live_release_tag" ]]; then
                      live_gql_tag="$(tr -d '\r\n' < "${ghLog.absolutePath}.live_release_tag")"
                    fi

                    if [[ -n "${'$'}gql_release_node_id" || "${'$'}gql_query" == *"node(id:"* ]]; then
                      eff_gql_node_null="${'$'}{STUB_GH_GRAPHQL_DRAFT_NODE_NULL:-false}"
                      if [[ -f "${ghLog.absolutePath}.graphql_draft_node_null_override" ]]; then
                        eff_gql_node_null="$(tr -d '\r\n' < "${ghLog.absolutePath}.graphql_draft_node_null_override")"
                      fi
                      if [[ "${'$'}eff_gql_node_null" == "true" || "${'$'}gql_state" != "exists" ]]; then
                        node_json='null'
                      else
                        IFS='|' read -r rel_id rel_db_id rel_is_draft <<< "$(stub_current_release_meta)"
                        if [[ "${'$'}rel_id" != "${'$'}gql_release_node_id" && "${'$'}{STUB_GH_GRAPHQL_DRAFT_FORCE_RETURN_NODE:-false}" != "true" ]]; then
                          node_json='null'
                        else
                          if [[ "${'$'}{STUB_GH_OMIT_RELEASE_URL:-false}" == "true" ]]; then
                            gql_url=""
                          else
                            gql_url="https://${'$'}api_host/${'$'}gql_owner/${'$'}gql_name/releases/tag/${'$'}live_gql_tag"
                          fi
                          apk_conn_json="$(stub_build_filtered_assets_conn "${'$'}gql_apk_name")"
                          sha_conn_json="$(stub_build_filtered_assets_conn "${'$'}gql_sha_name")"
                          node_json='{"__typename":"Release","id":"'"${'$'}rel_id"'","databaseId":'"${'$'}rel_db_id"',"isDraft":'"${'$'}rel_is_draft"',"tagName":"'"${'$'}live_gql_tag"'","url":"'"${'$'}gql_url"'","apkAssets":'"${'$'}apk_conn_json"',"shaAssets":'"${'$'}sha_conn_json"'}'
                        fi
                      fi
                      eff_gql_errors="${'$'}{STUB_GH_GRAPHQL_DRAFT_ERRORS_JSON:-}"
                      if [[ -f "${ghLog.absolutePath}.graphql_draft_errors_json_override" ]]; then
                        eff_gql_errors="$(tr -d '\r\n' < "${ghLog.absolutePath}.graphql_draft_errors_json_override")"
                      fi
                      draft_errors_part=""
                      if [[ -n "${'$'}eff_gql_errors" ]]; then
                        draft_errors_part=',"errors":'"${'$'}eff_gql_errors"
                      fi
                      if [[ "${'$'}{STUB_GH_GRAPHQL_OMIT_NODE_KEY:-false}" == "true" ]]; then
                        echo '{"data":{"repository":{"ref":'"${'$'}ref_json"'}}'"${'$'}draft_errors_part"'}'
                      else
                        echo '{"data":{"repository":{"ref":'"${'$'}ref_json"'},"node":'"${'$'}node_json"'}'"${'$'}draft_errors_part"'}'
                      fi
                      if [[ -n "${'$'}{STUB_GH_GRAPHQL_DRAFT_STDERR:-}" ]]; then
                        echo "${'$'}{STUB_GH_GRAPHQL_DRAFT_STDERR}" >&2
                      fi
                      if [[ -n "${'$'}{STUB_GH_AFTER_GRAPHQL_SCRIPT:-}" && -x "${'$'}{STUB_GH_AFTER_GRAPHQL_SCRIPT}" ]]; then
                        "${'$'}{STUB_GH_AFTER_GRAPHQL_SCRIPT}" "${'$'}effective_gql_tag" "${'$'}active_state_file"
                      fi
                      eff_gql_exit="${'$'}{STUB_GH_GRAPHQL_DRAFT_EXIT_CODE:-0}"
                      if [[ -f "${ghLog.absolutePath}.graphql_draft_exit_code_override" ]]; then
                        eff_gql_exit="$(tr -d '\r\n' < "${ghLog.absolutePath}.graphql_draft_exit_code_override")"
                      fi
                      exit "${'$'}eff_gql_exit"
                    else
                      if [[ "${'$'}gql_state" != "exists" ]]; then
                        rel_json='null'
                      else
                        IFS='|' read -r rel_id rel_db_id rel_is_draft <<< "$(stub_current_release_meta)"
                        tag_commit_oid="${'$'}{STUB_GH_GRAPHQL_TAG_COMMIT_OID:-${'$'}ref_peeled_oid}"
                        if [[ -n "${'$'}tag_commit_oid" ]]; then
                          tag_commit_json='{"oid":"'"${'$'}tag_commit_oid"'"}'
                        else
                          tag_commit_json='null'
                        fi
                        if [[ "${'$'}{STUB_GH_OMIT_RELEASE_URL:-false}" == "true" ]]; then
                          gql_url=""
                        else
                          gql_url="https://${'$'}api_host/${'$'}gql_owner/${'$'}gql_name/releases/tag/${'$'}live_gql_tag"
                        fi
                        apk_conn_json="$(stub_build_filtered_assets_conn "${'$'}gql_apk_name")"
                        sha_conn_json="$(stub_build_filtered_assets_conn "${'$'}gql_sha_name")"
                        gql_extra_field=""
                        if [[ -n "${'$'}{STUB_GH_PUBLIC_GRAPHQL_EXTRA_RAW_FIELD:-}" ]]; then
                          gql_extra_field=",${'$'}{STUB_GH_PUBLIC_GRAPHQL_EXTRA_RAW_FIELD}"
                        fi
                        rel_json='{"id":"'"${'$'}rel_id"'","databaseId":'"${'$'}rel_db_id"',"isDraft":'"${'$'}rel_is_draft"',"tagName":"'"${'$'}live_gql_tag"'","tagCommit":'"${'$'}tag_commit_json"',"url":"'"${'$'}gql_url"'","apkAssets":'"${'$'}apk_conn_json"',"shaAssets":'"${'$'}sha_conn_json"''"${'$'}gql_extra_field"'}'
                      fi
                      echo '{"data":{"repository":{"ref":'"${'$'}ref_json"',"release":'"${'$'}rel_json"'}}}'
                    fi
                    if [[ -n "${'$'}{STUB_GH_AFTER_GRAPHQL_SCRIPT:-}" && -x "${'$'}{STUB_GH_AFTER_GRAPHQL_SCRIPT}" ]]; then
                      "${'$'}{STUB_GH_AFTER_GRAPHQL_SCRIPT}" "${'$'}effective_gql_tag" "${'$'}active_state_file"
                    fi
                    exit 0
                  fi

                  # 0B. POST repos/<owner>/<repo>/releases (fresh Release creation via REST API)
                  if [[ "${'$'}method" == "POST" && "${'$'}endpoint" =~ ^repos/([^/]+/[^/]+)/releases$ ]]; then
                    create_repo="${'$'}{BASH_REMATCH[1]}"
                    create_state_file="${'$'}{STUB_GH_ASSETS_STATE_FILE:-${ghLog.absolutePath}.default_assets_state}"
                    : > "${'$'}create_state_file"
                    if [[ -n "${'$'}input_file" && -f "${'$'}input_file" ]]; then
                      cp -f "${'$'}input_file" "${ghLog.absolutePath}.created_release_payload.json"
                    fi
                    IFS='|' read -r create_tag create_tc create_name create_draft create_pre <<< "$(python3 -c 'import json, sys; d = json.load(open(sys.argv[1], "r", encoding="utf-8")); print("|".join([str(d.get("tag_name", "")), str(d.get("target_commitish", "")), str(d.get("name", "")), "true" if d.get("draft") else "false", "true" if d.get("prerelease") else "false"]))' "${'$'}input_file")"
                    IFS='|' read -r rel_id rel_db_id _ <<< "$(stub_current_release_meta)"
                    rel_is_draft="${'$'}create_draft"
                    if [[ -n "${'$'}{STUB_GH_CREATE_RETURN_DRAFT:-}" ]]; then
                      rel_is_draft="${'$'}{STUB_GH_CREATE_RETURN_DRAFT}"
                    fi
                    printf '%s\n' "${'$'}create_tag" > "${ghLog.absolutePath}.live_release_tag"
                    stub_write_release_meta "${'$'}rel_id" "${'$'}rel_db_id" "${'$'}rel_is_draft"
                    stub_write_release_state "exists"
                    if [[ -n "${'$'}{STUB_GH_ON_CREATE_SCRIPT:-}" && -x "${'$'}{STUB_GH_ON_CREATE_SCRIPT}" ]]; then
                      "${'$'}{STUB_GH_ON_CREATE_SCRIPT}" "${'$'}create_tag" "${'$'}create_state_file"
                    fi
                    printf '{"id":%s,"node_id":"%s","draft":%s,"prerelease":%s,"tag_name":"%s","target_commitish":"%s","name":"%s","html_url":"https://%s/%s/releases/tag/%s","url":"https://api.%s/repos/%s/releases/%s","upload_url":"https://uploads.%s/repos/%s/releases/%s/assets{?name,label}"}\n' \
                      "${'$'}rel_db_id" "${'$'}rel_id" "${'$'}rel_is_draft" "${'$'}create_pre" "${'$'}create_tag" "${'$'}create_tc" "${'$'}create_name" \
                      "${'$'}api_host" "${'$'}create_repo" "${'$'}create_tag" \
                      "${'$'}api_host" "${'$'}create_repo" "${'$'}rel_db_id" \
                      "${'$'}api_host" "${'$'}create_repo" "${'$'}rel_db_id"
                    exit 0
                  fi

                  # 0C. GET repos/<owner>/<repo>/releases/<release_id> (pre-publish draft verification)
                  if [[ "${'$'}method" == "GET" && "${'$'}endpoint" =~ ^repos/([^/]+/[^/]+)/releases/([0-9]+)$ ]]; then
                    get_repo="${'$'}{BASH_REMATCH[1]}"
                    req_rel_id="${'$'}{BASH_REMATCH[2]}"
                    active_state_file="$(stub_active_state_file "$(stub_current_release_tag)")"
                    if [[ -n "${'$'}{STUB_GH_ON_DRAFT_GET_SCRIPT:-}" && -x "${'$'}{STUB_GH_ON_DRAFT_GET_SCRIPT}" ]]; then
                      "${'$'}{STUB_GH_ON_DRAFT_GET_SCRIPT}" "${'$'}req_rel_id" "${'$'}active_state_file"
                    fi
                    if [[ -n "${'$'}{STUB_GH_FAIL_DRAFT_GET_CODE:-}" ]]; then
                      echo "HTTP ${'$'}{STUB_GH_FAIL_DRAFT_GET_CODE}: simulated GET /releases/${'$'}req_rel_id failure" >&2
                      exit 1
                    fi
                    if [[ "$(stub_current_release_state)" != "exists" ]]; then
                      echo "HTTP 404: Release ${'$'}req_rel_id not found" >&2
                      exit 1
                    fi
                    IFS='|' read -r rel_id rel_db_id rel_is_draft <<< "$(stub_current_release_meta)"
                    if [[ "${'$'}req_rel_id" != "${'$'}rel_db_id" ]]; then
                      echo "HTTP 404: Release ${'$'}req_rel_id not found (current live release is ${'$'}rel_db_id)" >&2
                      exit 1
                    fi
                    live_tag="$(stub_current_release_tag)"
                    rest_assets_field=""
                    omit_get_assets="false"
                    if [[ -f "${ghLog.absolutePath}.omit_public_get_assets_override" && "${'$'}rel_is_draft" == "false" ]]; then
                      omit_get_assets="$(tr -d '\r\n' < "${ghLog.absolutePath}.omit_public_get_assets_override")"
                    elif [[ "${'$'}{STUB_GH_OMIT_GET_RELEASE_ASSETS:-false}" == "true" ]]; then
                      omit_get_assets="true"
                    elif [[ "${'$'}{STUB_GH_OMIT_PUBLIC_GET_RELEASE_ASSETS:-false}" == "true" && "${'$'}rel_is_draft" == "false" ]]; then
                      omit_get_assets="true"
                    fi
                    if [[ "${'$'}omit_get_assets" != "true" ]]; then
                      rest_assets_json="$(python3 -c '
                import json, os, re, sys

                state_file, omit_digest = sys.argv[1:3]
                items = []
                idx = 1
                if os.path.isfile(state_file):
                    with open(state_file, "r", encoding="utf-8") as fh:
                        for raw in fh:
                            line = raw.rstrip("\r\n")
                            if not line:
                                continue
                            parts = line.split("|")
                            aname = parts[0] if len(parts) > 0 else ""
                            aid = int(parts[1]) if len(parts) > 1 and parts[1].isdigit() else (100 + idx)
                            raw_sz = parts[2] if len(parts) > 2 else ""
                            if raw_sz.startswith("raw:"):
                                asize = f"__RAW_SIZE_TOK__{raw_sz[4:]}__"
                            elif raw_sz.isdigit():
                                asize = int(raw_sz)
                            else:
                                asize = 1000 + idx
                            adigest = parts[4] if len(parts) > 4 else ""
                            idx += 1
                            entry = {"id": aid, "node_id": f"RA_{aid}", "name": aname, "size": asize}
                            if adigest and omit_digest != "true":
                                entry["digest"] = f"sha256:{adigest}"
                            items.append(entry)
                dumped = json.dumps(items)
                print(re.sub(r"\"__RAW_SIZE_TOK__([^\"]+)__\"", r"\1", dumped))
                ' "${'$'}active_state_file" "$(stub_effective_omit_digest)")"
                      rest_assets_field=",\"assets\":${'$'}rest_assets_json"
                    fi
                    get_extra_field=""
                    if [[ -n "${'$'}{STUB_GH_PUBLIC_GET_EXTRA_RAW_FIELD:-}" && "${'$'}rel_is_draft" == "false" ]]; then
                      get_extra_field=",${'$'}{STUB_GH_PUBLIC_GET_EXTRA_RAW_FIELD}"
                    fi
                    if [[ -f "${ghLog.absolutePath}.live_release_tag_omit" ]]; then
                      printf '{"id":%s,"node_id":"%s","draft":%s,"html_url":"https://%s/%s/releases/tag/%s","url":"https://api.%s/repos/%s/releases/%s","upload_url":"https://uploads.%s/repos/%s/releases/%s/assets{?name,label}"%s%s}\n' \
                        "${'$'}rel_db_id" "${'$'}rel_id" "${'$'}rel_is_draft" \
                        "${'$'}api_host" "${'$'}get_repo" "${'$'}live_tag" \
                        "${'$'}api_host" "${'$'}get_repo" "${'$'}rel_db_id" \
                        "${'$'}api_host" "${'$'}get_repo" "${'$'}rel_db_id" \
                        "${'$'}rest_assets_field" "${'$'}get_extra_field"
                    else
                      printf '{"id":%s,"node_id":"%s","draft":%s,"tag_name":"%s","html_url":"https://%s/%s/releases/tag/%s","url":"https://api.%s/repos/%s/releases/%s","upload_url":"https://uploads.%s/repos/%s/releases/%s/assets{?name,label}"%s%s}\n' \
                        "${'$'}rel_db_id" "${'$'}rel_id" "${'$'}rel_is_draft" "${'$'}live_tag" \
                        "${'$'}api_host" "${'$'}get_repo" "${'$'}live_tag" \
                        "${'$'}api_host" "${'$'}get_repo" "${'$'}rel_db_id" \
                        "${'$'}api_host" "${'$'}get_repo" "${'$'}rel_db_id" \
                        "${'$'}rest_assets_field" "${'$'}get_extra_field"
                    fi
                    if [[ -n "${'$'}{STUB_GH_AFTER_DRAFT_GET_SCRIPT:-}" && -x "${'$'}{STUB_GH_AFTER_DRAFT_GET_SCRIPT}" ]]; then
                      "${'$'}{STUB_GH_AFTER_DRAFT_GET_SCRIPT}" "${'$'}req_rel_id" "${'$'}active_state_file"
                    fi
                    exit 0
                  fi

                  # 0C2. GET repos/<owner>/<repo>/releases/<release_id>/assets(?per_page=...&page=...)
                  if [[ "${'$'}method" == "GET" && "${'$'}endpoint" =~ ^repos/([^/]+/[^/]+)/releases/([0-9]+)/assets(\?.*)?$ ]]; then
                    req_rel_id="${'$'}{BASH_REMATCH[2]}"
                    req_query="${'$'}{BASH_REMATCH[3]:-}"
                    active_state_file="$(stub_active_state_file "$(stub_current_release_tag)")"
                    if [[ -n "${'$'}{STUB_GH_FAIL_ASSETS_LIST_CODE:-}" ]]; then
                      echo "HTTP ${'$'}{STUB_GH_FAIL_ASSETS_LIST_CODE}: simulated GET /releases/${'$'}req_rel_id/assets failure" >&2
                      exit 1
                    fi
                    if [[ "$(stub_current_release_state)" != "exists" ]]; then
                      echo "HTTP 404: Release ${'$'}req_rel_id not found" >&2
                      exit 1
                    fi
                    IFS='|' read -r _ rel_db_id _ <<< "$(stub_current_release_meta)"
                    if [[ "${'$'}req_rel_id" != "${'$'}rel_db_id" ]]; then
                      echo "HTTP 404: Release ${'$'}req_rel_id not found (current live release is ${'$'}rel_db_id)" >&2
                      exit 1
                    fi
                    python3 -c '
                import json, os, re, sys, urllib.parse

                state_file, omit_digest, raw_query = sys.argv[1:4]
                extra_raw = sys.argv[4] if len(sys.argv) > 4 else ""
                qs = urllib.parse.parse_qs(raw_query.lstrip("?"))
                per_page = int(qs.get("per_page", ["30"])[0])
                page = int(qs.get("page", ["1"])[0])
                items = []
                idx = 1
                if os.path.isfile(state_file):
                    with open(state_file, "r", encoding="utf-8") as fh:
                        for raw in fh:
                            line = raw.rstrip("\r\n")
                            if not line:
                                continue
                            parts = line.split("|")
                            aname = parts[0] if len(parts) > 0 else ""
                            aid = int(parts[1]) if len(parts) > 1 and parts[1].isdigit() else (100 + idx)
                            raw_sz = parts[2] if len(parts) > 2 else ""
                            if raw_sz.startswith("raw:"):
                                asize = f"__RAW_SIZE_TOK__{raw_sz[4:]}__"
                            elif raw_sz.isdigit():
                                asize = int(raw_sz)
                            else:
                                asize = 1000 + idx
                            adigest = parts[4] if len(parts) > 4 else ""
                            idx += 1
                            entry = {"id": aid, "node_id": f"RA_{aid}", "name": aname, "size": asize}
                            if adigest and omit_digest != "true":
                                entry["digest"] = f"sha256:{adigest}"
                            items.append(entry)
                start = max(0, (page - 1) * per_page)
                page_items = items[start:start + per_page]
                if extra_raw and page_items:
                    page_items[0]["__STUB_EXTRA_SENTINEL__"] = 1
                dumped = json.dumps(page_items)
                dumped = re.sub(r"\"__RAW_SIZE_TOK__([^\"]+)__\"", r"\1", dumped)
                if extra_raw and page_items:
                    dumped = dumped.replace("\"__STUB_EXTRA_SENTINEL__\": 1", extra_raw, 1)
                print(dumped)
                ' "${'$'}active_state_file" "$(stub_effective_omit_digest)" "${'$'}req_query" "${'$'}{STUB_GH_ASSETS_LIST_EXTRA_RAW_FIELD:-}"
                    if [[ -n "${'$'}{STUB_GH_AFTER_ASSETS_LIST_SCRIPT:-}" && -x "${'$'}{STUB_GH_AFTER_ASSETS_LIST_SCRIPT}" ]]; then
                      "${'$'}{STUB_GH_AFTER_ASSETS_LIST_SCRIPT}" "${'$'}req_rel_id" "${'$'}active_state_file" "${'$'}req_query"
                    fi
                    exit 0
                  fi

                  # 0D. PATCH repos/<owner>/<repo>/releases/<release_id> (publish draft Release)
                  if [[ "${'$'}method" == "PATCH" && "${'$'}endpoint" =~ ^repos/([^/]+/[^/]+)/releases/([0-9]+)$ ]]; then
                    patch_repo="${'$'}{BASH_REMATCH[1]}"
                    req_rel_id="${'$'}{BASH_REMATCH[2]}"
                    live_tag="$(stub_current_release_tag)"
                    active_state_file="$(stub_active_state_file "${'$'}live_tag")"
                    if [[ -n "${'$'}input_file" && -f "${'$'}input_file" ]]; then
                      cp -f "${'$'}input_file" "${ghLog.absolutePath}.publish_release_payload.json"
                      tr -d '\r\n' < "${'$'}input_file" >> "${ghLog.absolutePath}.patch_payloads.jsonl"
                      printf '\n' >> "${ghLog.absolutePath}.patch_payloads.jsonl"
                    fi
                    patch_req_draft="$(python3 -c 'import json, sys; d = json.load(open(sys.argv[1], "r", encoding="utf-8")); print("true" if d.get("draft") else "false")' "${'$'}input_file")"
                    if [[ -n "${'$'}{STUB_GH_ON_PATCH_SCRIPT:-}" && -x "${'$'}{STUB_GH_ON_PATCH_SCRIPT}" ]]; then
                      "${'$'}{STUB_GH_ON_PATCH_SCRIPT}" "${'$'}req_rel_id" "${'$'}active_state_file" "${'$'}patch_req_draft"
                    fi
                    live_tag="$(stub_current_release_tag)"
                    if [[ -n "${'$'}{STUB_GH_FAIL_REVERT_PATCH_CODE:-}" && "${'$'}patch_req_draft" == "true" ]]; then
                      echo "HTTP ${'$'}{STUB_GH_FAIL_REVERT_PATCH_CODE}: simulated revert PATCH /releases/${'$'}req_rel_id failure" >&2
                      exit 1
                    fi
                    if [[ -n "${'$'}{STUB_GH_FAIL_PATCH_CODE:-}" ]]; then
                      echo "HTTP ${'$'}{STUB_GH_FAIL_PATCH_CODE}: simulated PATCH /releases/${'$'}req_rel_id failure" >&2
                      exit 1
                    fi
                    if [[ "$(stub_current_release_state)" != "exists" ]]; then
                      echo "HTTP 404: Release ${'$'}req_rel_id not found" >&2
                      exit 1
                    fi
                    IFS='|' read -r rel_id rel_db_id rel_is_draft <<< "$(stub_current_release_meta)"
                    if [[ "${'$'}req_rel_id" != "${'$'}rel_db_id" ]]; then
                      echo "HTTP 404: Release ${'$'}req_rel_id not found (current live release is ${'$'}rel_db_id)" >&2
                      exit 1
                    fi
                    patch_draft="${'$'}patch_req_draft"
                    if [[ -n "${'$'}{STUB_GH_PATCH_RETURN_DRAFT:-}" ]]; then
                      patch_draft="${'$'}{STUB_GH_PATCH_RETURN_DRAFT}"
                    fi
                    stub_write_release_meta "${'$'}rel_id" "${'$'}rel_db_id" "${'$'}patch_draft"
                    if [[ -n "${'$'}{STUB_GH_PUBLISH_PATCH_DROP_AFTER_APPLY_CODE:-}" && "${'$'}patch_req_draft" == "false" ]]; then
                      echo "HTTP ${'$'}{STUB_GH_PUBLISH_PATCH_DROP_AFTER_APPLY_CODE}: Service Unavailable (simulated dropped publish PATCH response after server publish)" >&2
                      exit 1
                    fi
                    resp_rel_db_id="${'$'}{STUB_GH_PATCH_RESPONSE_DB_ID_OVERRIDE:-${'$'}rel_db_id}"
                    resp_patch_draft="${'$'}{STUB_GH_PATCH_RESPONSE_DRAFT_OVERRIDE:-${'$'}patch_draft}"
                    resp_patch_tag="${'$'}{STUB_GH_PATCH_RESPONSE_TAG_OVERRIDE:-${'$'}live_tag}"
                    patch_html_url="https://${'$'}api_host/${'$'}patch_repo/releases/tag/${'$'}resp_patch_tag"
                    if [[ "${'$'}{STUB_GH_OMIT_PATCH_URL:-false}" == "true" ]]; then
                      patch_html_url=""
                    fi
                    patch_assets_field=""
                    if [[ "${'$'}{STUB_GH_OMIT_PATCH_ASSETS:-false}" != "true" ]]; then
                      patch_assets_json="$(python3 -c '
                import json, os, re, sys

                state_file, omit_digest = sys.argv[1:3]
                items = []
                idx = 1
                if os.path.isfile(state_file):
                    with open(state_file, "r", encoding="utf-8") as fh:
                        for raw in fh:
                            line = raw.rstrip("\r\n")
                            if not line:
                                continue
                            parts = line.split("|")
                            aname = parts[0] if len(parts) > 0 else ""
                            aid = int(parts[1]) if len(parts) > 1 and parts[1].isdigit() else (100 + idx)
                            raw_sz = parts[2] if len(parts) > 2 else ""
                            if raw_sz.startswith("raw:"):
                                asize = f"__RAW_SIZE_TOK__{raw_sz[4:]}__"
                            elif raw_sz.isdigit():
                                asize = int(raw_sz)
                            else:
                                asize = 1000 + idx
                            adigest = parts[4] if len(parts) > 4 else ""
                            idx += 1
                            entry = {"id": aid, "node_id": f"RA_{aid}", "name": aname, "size": asize}
                            if adigest and omit_digest != "true":
                                entry["digest"] = f"sha256:{adigest}"
                            items.append(entry)
                dumped = json.dumps(items)
                print(re.sub(r"\"__RAW_SIZE_TOK__([^\"]+)__\"", r"\1", dumped))
                ' "${'$'}active_state_file" "$(stub_effective_omit_digest)")"
                      patch_assets_field=",\"assets\":${'$'}patch_assets_json"
                    fi
                    printf '{"id":%s,"node_id":"%s","draft":%s,"tag_name":"%s","html_url":"%s","url":"https://api.%s/repos/%s/releases/%s","upload_url":"https://uploads.%s/repos/%s/releases/%s/assets{?name,label}"%s}\n' \
                      "${'$'}resp_rel_db_id" "${'$'}rel_id" "${'$'}resp_patch_draft" "${'$'}resp_patch_tag" "${'$'}patch_html_url" \
                      "${'$'}api_host" "${'$'}patch_repo" "${'$'}rel_db_id" \
                      "${'$'}api_host" "${'$'}patch_repo" "${'$'}rel_db_id" \
                      "${'$'}patch_assets_field"
                    exit 0
                  fi

                  # 0E. DELETE repos/<owner>/<repo>/releases/<release_id> (cleanup unpublished draft Release)
                  if [[ "${'$'}method" == "DELETE" && "${'$'}endpoint" =~ ^repos/([^/]+/[^/]+)/releases/([0-9]+)$ ]]; then
                    del_rel_id="${'$'}{BASH_REMATCH[2]}"
                    if [[ "${'$'}{STUB_GH_FAIL_DELETE_RELEASE:-false}" == "true" ]]; then
                      echo "HTTP 500: simulated DELETE /releases/${'$'}del_rel_id failure" >&2
                      exit 1
                    fi
                    if [[ "$(stub_current_release_state)" != "exists" ]]; then
                      echo "HTTP 404: Release ${'$'}del_rel_id not found" >&2
                      exit 1
                    fi
                    IFS='|' read -r _ rel_db_id _ <<< "$(stub_current_release_meta)"
                    if [[ "${'$'}del_rel_id" != "${'$'}rel_db_id" ]]; then
                      echo "HTTP 404: Release ${'$'}del_rel_id not found (current live release is ${'$'}rel_db_id)" >&2
                      exit 1
                    fi
                    stub_write_release_state "missing"
                    active_state_file="$(stub_active_state_file "$(stub_current_release_tag)")"
                    : > "${'$'}active_state_file"
                    exit 0
                  fi

                  active_state_file="$(stub_active_state_file "v1.0.0")"

                  # 1. GET repos/<owner>/<repo>/releases/assets/<asset_id> (JSON metadata backfill OR octet-stream download)
                  if [[ "${'$'}method" == "GET" && "${'$'}endpoint" =~ /releases/assets/([0-9]+)$ ]]; then
                    dl_id="${'$'}{BASH_REMATCH[1]}"
                    if [[ "${'$'}accept_header" == *"application/octet-stream"* && -n "${'$'}{STUB_GH_BEFORE_DOWNLOAD_SCRIPT:-}" && -x "${'$'}{STUB_GH_BEFORE_DOWNLOAD_SCRIPT}" ]]; then
                      "${'$'}{STUB_GH_BEFORE_DOWNLOAD_SCRIPT}" "${'$'}dl_id" "${'$'}active_state_file"
                    fi
                    matched_line="$(awk -F'|' -v id="${'$'}dl_id" '$2 == id {print; exit}' "${'$'}active_state_file" || true)"
                    if [[ "${'$'}accept_header" != *"application/octet-stream"* ]]; then
                      if [[ "${'$'}{STUB_GH_FAIL_ASSET_META_GET:-false}" == "true" ]]; then
                        echo "HTTP 500: simulated asset metadata GET failure for asset ${'$'}dl_id" >&2
                        exit 1
                      fi
                      if [[ -z "${'$'}matched_line" ]]; then
                        echo "HTTP 404: asset id ${'$'}dl_id not found" >&2
                        exit 1
                      fi
                      IFS='|' read -r meta_name _ _ _ _ <<< "${'$'}matched_line"
                      if [[ "${'$'}{STUB_GH_OMIT_ASSET_META_NODE_ID:-false}" == "true" ]]; then
                        printf '{"id":%s,"name":"%s"}\n' "${'$'}dl_id" "${'$'}meta_name"
                      else
                        printf '{"id":%s,"node_id":"RA_%s","name":"%s"}\n' "${'$'}dl_id" "${'$'}dl_id" "${'$'}meta_name"
                      fi
                      exit 0
                    fi
                    if [[ -n "${'$'}{STUB_GH_FAIL_DOWNLOAD_AFTER_PATCH_ASSET_ID:-}" && "${'$'}dl_id" == "${'$'}{STUB_GH_FAIL_DOWNLOAD_AFTER_PATCH_ASSET_ID}" ]] && grep -q 'api -X PATCH' "${ghLog.absolutePath}" 2>/dev/null; then
                      dl_fail_code="${'$'}{STUB_GH_FAIL_DOWNLOAD_ASSET_CODE:-404}"
                      echo "HTTP ${'$'}dl_fail_code: simulated post-publish binary download error for asset ${'$'}dl_id" >&2
                      exit 1
                    fi
                    if [[ -n "${'$'}{STUB_GH_FAIL_DOWNLOAD_ASSET_ID:-}" && "${'$'}dl_id" == "${'$'}{STUB_GH_FAIL_DOWNLOAD_ASSET_ID}" ]]; then
                      dl_fail_code="${'$'}{STUB_GH_FAIL_DOWNLOAD_ASSET_CODE:-502}"
                      echo "HTTP ${'$'}dl_fail_code: simulated download error for asset ${'$'}dl_id" >&2
                      exit 1
                    fi
                    if [[ -z "${'$'}matched_line" ]]; then
                      echo "HTTP 404: asset id ${'$'}dl_id not found" >&2
                      exit 1
                    fi
                    IFS='|' read -r dl_name _ _ _ _ <<< "${'$'}matched_line"
                    if [[ -n "${'$'}{STUB_GH_ASSET_BYTES_OVERRIDE_DIR:-}" && -f "${'$'}{STUB_GH_ASSET_BYTES_OVERRIDE_DIR}/${'$'}dl_id" ]]; then
                      cat "${'$'}{STUB_GH_ASSET_BYTES_OVERRIDE_DIR}/${'$'}dl_id"
                    elif [[ -f "${ghLog.absolutePath}.asset_bytes_${'$'}dl_id" ]]; then
                      cat "${ghLog.absolutePath}.asset_bytes_${'$'}dl_id"
                    else
                      printf 'OLD_BACKUP_%s_ID_%s\n' "${'$'}dl_name" "${'$'}dl_id"
                    fi
                    if [[ -n "${'$'}{STUB_GH_ON_DOWNLOAD_SCRIPT:-}" && -x "${'$'}{STUB_GH_ON_DOWNLOAD_SCRIPT}" ]]; then
                      "${'$'}{STUB_GH_ON_DOWNLOAD_SCRIPT}" "${'$'}dl_name" "${'$'}dl_id"
                    fi
                    exit 0
                  fi

                  # 2. DELETE repos/<owner>/<repo>/releases/assets/<asset_id>
                  if [[ "${'$'}method" == "DELETE" && "${'$'}endpoint" =~ /releases/assets/([0-9]+)$ ]]; then
                    del_id="${'$'}{BASH_REMATCH[1]}"
                    if [[ -n "${'$'}{STUB_GH_ON_DELETE_SCRIPT:-}" && -x "${'$'}{STUB_GH_ON_DELETE_SCRIPT}" ]]; then
                      "${'$'}{STUB_GH_ON_DELETE_SCRIPT}" "${'$'}del_id"
                    fi
                    if [[ -n "${'$'}{STUB_GH_DELETE_FAIL_BEFORE_SERVER_DELETE_ID:-}" && "${'$'}del_id" == "${'$'}{STUB_GH_DELETE_FAIL_BEFORE_SERVER_DELETE_ID}" ]]; then
                      echo "Delete transport error before reaching server: dial tcp timeout" >&2
                      exit 1
                    fi
                    if [[ -f "${'$'}active_state_file" ]] && awk -F'|' -v id="${'$'}del_id" '$2 == id {found=1} END{exit (found?0:1)}' "${'$'}active_state_file"; then
                      awk -F'|' -v id="${'$'}del_id" '$2 != id' "${'$'}active_state_file" > "${'$'}{active_state_file}.tmp" || true
                      mv "${'$'}{active_state_file}.tmp" "${'$'}active_state_file"
                      if [[ -n "${'$'}{STUB_GH_DELETE_DROP_AFTER_SERVER_DELETE_ID:-}" && "${'$'}del_id" == "${'$'}{STUB_GH_DELETE_DROP_AFTER_SERVER_DELETE_ID}" ]]; then
                        if [[ -n "${'$'}{STUB_GH_ON_DELETE_DROP_SCRIPT:-}" && -x "${'$'}{STUB_GH_ON_DELETE_DROP_SCRIPT}" ]]; then
                          "${'$'}{STUB_GH_ON_DELETE_DROP_SCRIPT}" "${'$'}del_id"
                        fi
                        echo "Delete network error: unexpected EOF (connection reset by peer)" >&2
                        exit 1
                      fi
                      exit 0
                    else
                      echo "HTTP 404: asset id ${'$'}del_id not found" >&2
                      exit 1
                    fi
                  fi

                  # 3. POST https://uploads.../repos/.../releases/<rel_id>/assets?name=<name>
                  if [[ "${'$'}method" == "POST" && "${'$'}endpoint" =~ /releases/([0-9]+)/assets\?name=(.+)$ ]]; then
                    target_rel_id="${'$'}{BASH_REMATCH[1]}"
                    raw_asset_name="${'$'}{BASH_REMATCH[2]}"
                    asset_name="$(python3 -c 'import sys, urllib.parse; print(urllib.parse.unquote(sys.argv[1]))' "${'$'}raw_asset_name")"

                    if [[ -n "${'$'}{STUB_GH_ON_UPLOAD_ATTEMPT_SCRIPT:-}" && -x "${'$'}{STUB_GH_ON_UPLOAD_ATTEMPT_SCRIPT}" ]]; then
                      "${'$'}{STUB_GH_ON_UPLOAD_ATTEMPT_SCRIPT}" "${'$'}target_rel_id" "${'$'}asset_name" "${'$'}input_file"
                    fi

                    IFS='|' read -r _ live_rel_db_id live_rel_is_draft <<< "$(stub_current_release_meta)"
                    if [[ "${'$'}target_rel_id" != "${'$'}live_rel_db_id" ]]; then
                      echo "HTTP 404: Release ${'$'}target_rel_id not found (current live release is ${'$'}live_rel_db_id)" >&2
                      exit 1
                    fi
                    if [[ "${'$'}{STUB_GH_IMMUTABLE_RELEASES:-false}" == "true" && "${'$'}live_rel_is_draft" != "true" ]]; then
                      echo "HTTP 422: Release ${'$'}target_rel_id is immutable and cannot accept uploads after publishing" >&2
                      exit 1
                    fi

                    upload_count_file="${ghLog.absolutePath}.post_upload_count"
                    upload_count=0
                    if [[ -f "${'$'}upload_count_file" ]]; then
                      upload_count="$(cat "${'$'}upload_count_file")"
                    fi
                    upload_count=$((upload_count + 1))
                    echo "${'$'}upload_count" > "${'$'}upload_count_file"

                    should_fail=false
                    if [[ "${'$'}{STUB_GH_FAIL_FIRST_UPLOAD:-false}" == "true" && "${'$'}upload_count" -eq 1 ]]; then
                      should_fail=true
                    fi
                    if [[ "${'$'}{STUB_GH_FAIL_SECOND_UPLOAD:-false}" == "true" && "${'$'}upload_count" -eq 2 ]]; then
                      should_fail=true
                    fi
                    if [[ -n "${'$'}{STUB_GH_FAIL_UPLOAD_NAME_SUFFIX:-}" && "${'$'}asset_name" == *"${'$'}{STUB_GH_FAIL_UPLOAD_NAME_SUFFIX}" ]]; then
                      suffix_marker="${ghLog.absolutePath}.failed_suffix_once"
                      if [[ ! -f "${'$'}suffix_marker" ]]; then
                        touch "${'$'}suffix_marker"
                        should_fail=true
                      fi
                    fi

                    if [[ "${'$'}should_fail" == "true" ]]; then
                      if [[ -n "${'$'}{STUB_GH_ON_UPLOAD_FAIL_SCRIPT:-}" && -x "${'$'}{STUB_GH_ON_UPLOAD_FAIL_SCRIPT}" ]]; then
                        "${'$'}{STUB_GH_ON_UPLOAD_FAIL_SCRIPT}" "${'$'}target_rel_id" "${'$'}asset_name" "${'$'}input_file"
                      fi
                      echo "Simulated HTTP 500 upload failure for ${'$'}asset_name on release ${'$'}target_rel_id!" >&2
                      exit 1
                    fi

                    # Real GitHub POST /releases/<id>/assets refuses overwriting an existing asset with the same name (HTTP 422)
                    if [[ -f "${'$'}active_state_file" ]] && awk -F'|' -v n="${'$'}asset_name" '$1 == n {found=1} END{exit (found?0:1)}' "${'$'}active_state_file"; then
                      echo "HTTP 422: Validation Failed (already_exists: ${'$'}asset_name)" >&2
                      exit 1
                    fi

                    if [[ -n "${'$'}{STUB_GH_UPLOAD_CAPTURE_DIR:-}" && -n "${'$'}input_file" && -f "${'$'}input_file" ]]; then
                      mkdir -p "${'$'}{STUB_GH_UPLOAD_CAPTURE_DIR}"
                      cp -f "${'$'}input_file" "${'$'}{STUB_GH_UPLOAD_CAPTURE_DIR}/${'$'}asset_name"
                    fi

                    new_id="$(stub_next_asset_id)"
                    stub_upsert_asset "${'$'}active_state_file" "${'$'}asset_name" "${'$'}input_file" "${'$'}new_id"
                    if [[ "${'$'}{STUB_GH_OMIT_UPLOAD_NODE_ID:-false}" == "true" ]]; then
                      printf '{"id":%s,"name":"%s"}\n' "${'$'}new_id" "${'$'}asset_name"
                    else
                      printf '{"id":%s,"node_id":"RA_%s","name":"%s"}\n' "${'$'}new_id" "${'$'}new_id" "${'$'}asset_name"
                    fi
                    exit 0
                  fi

                  echo "Unexpected gh api call: method=${'$'}method endpoint=${'$'}endpoint" >&2
                  exit 1
                fi
                if [[ "${'$'}1" == "release" && "${'$'}2" == "create" ]]; then
                  create_tag="${'$'}3"
                  create_state_file="${'$'}{STUB_GH_ASSETS_STATE_FILE:-${ghLog.absolutePath}.default_assets_state}"
                  : > "${'$'}create_state_file"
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
                          if [[ -n "${'$'}{STUB_GH_UPLOAD_CAPTURE_DIR:-}" ]]; then
                            mkdir -p "${'$'}{STUB_GH_UPLOAD_CAPTURE_DIR}"
                            cp -f "${'$'}1" "${'$'}{STUB_GH_UPLOAD_CAPTURE_DIR}/$(basename "${'$'}1")"
                          fi
                          new_id="$(stub_next_asset_id)"
                          stub_upsert_asset "${'$'}create_state_file" "$(basename "${'$'}1")" "${'$'}1" "${'$'}new_id"
                        fi
                        shift
                        ;;
                    esac
                  done
                  printf 'exists\n' > "${ghLog.absolutePath}.live_release_state"
                  if [[ -n "${'$'}{STUB_GH_RELEASE_STATE_FILE:-}" ]]; then
                    printf 'exists\n' > "${'$'}{STUB_GH_RELEASE_STATE_FILE}"
                  fi
                  if [[ -n "${'$'}{STUB_GH_ON_CREATE_SCRIPT:-}" && -x "${'$'}{STUB_GH_ON_CREATE_SCRIPT}" ]]; then
                    "${'$'}{STUB_GH_ON_CREATE_SCRIPT}" "${'$'}create_tag" "${'$'}create_state_file"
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

    @Test
    fun qualifiedReleaseInputsAndMetadataAreCheckedBeforeReplacingAGoodApk() {
        val env = createIsolatedRepo()
        val sdk = env.fakeAndroidSdkDir.absolutePath
        fun build(vararg args: String, extra: Map<String, String> = emptyMap()) = runExec(
            env.repoDir, listOf("bash", "./scripts/local-ci.sh", "build") + args,
            mapOf("ANDROID_HOME" to sdk, "ANDROID_SDK_ROOT" to sdk, "KEYSTORE_PATH" to "") + extra
        )
        for (code in listOf("", "0", "-3", "2147483647", "123oops", "1.4.8")) {
            assertTrue(build("v1.0.0", "--version-code", code).exitCode != 0)
        }
        assertTrue(build("v1.2").exitCode != 0)
        assertFalse(env.gradlewLog.exists())

        File(env.repoDir, "app/local.jks").writeText("placeholder")
        File(env.repoDir, "keystore.properties").writeText("storeFile=local.jks\n")
        assertTrue(build("v1.0.0", extra = mapOf("KEYSTORE_PATH" to "missing.jks")).exitCode != 0)
        assertFalse(env.gradlewLog.exists())
        val success = build("v1.0.0", "--version-code", "155")
        assertEquals(success.output, 0, success.exitCode)
        assertTrue(env.gradlewLog.readText().contains("-PpureStreamRequireReleaseSigning=true"))
        assertTrue(env.gradlewLog.readText().contains("-PappVersionCode=155"))

        File(env.repoDir, "release key.jks").writeText("placeholder")
        for (property in listOf("storeFile release key.jks", "storeFile=release\\ key.jks")) {
            File(env.repoDir, "keystore.properties").writeText(property + "\n")
            env.gradlewLog.writeText("")
            val requested = build("v1.0.0")
            assertEquals(requested.output, 0, requested.exitCode)
            assertTrue(env.gradlewLog.readText().contains("-PpureStreamRequireReleaseSigning=true"))
        }

        val apk = File(env.repoDir, "dist/PureStream-v1.0.0-universal-release.apk")
        val sha = File(apk.absolutePath + ".sha256")
        apk.writeText("previous apk")
        sha.writeText("previous hash")
        val mismatch = build("v1.0.0", extra = mapOf("STUB_APK_VERSION_CODE" to "99"))
        assertTrue(mismatch.output, mismatch.exitCode != 0 && mismatch.output.contains("版本码"))
        assertEquals("previous apk", apk.readText())
        assertEquals("previous hash", sha.readText())
        File(env.repoDir, "app/build/outputs/apk/phone/release/old.apk").writeText("stale file")
        val ambiguous = build("v1.0.0")
        assertTrue(ambiguous.output, ambiguous.exitCode != 0 && ambiguous.output.contains("多个 APK"))
        assertEquals("previous apk", apk.readText())
        assertEquals("previous hash", sha.readText())
        assertFalse(apk.parentFile!!.listFiles().orEmpty().any { it.name.startsWith(".verify.") })
    }

    @Test
    fun tvBuildUsesItsOwnPackageAndNeverStagesOrPublishesThePhoneArtifact() {
        val env = createIsolatedRepo()
        val sdk = env.fakeAndroidSdkDir.absolutePath
        fun run(
            vararg args: String, wrongPackage: Boolean = false, noLauncher: Boolean = false,
            overrides: Map<String, String> = emptyMap()
        ) = runExec(
            env.repoDir, listOf("bash", "./scripts/local-ci.sh") + args,
            mapOf("ANDROID_HOME" to sdk, "ANDROID_SDK_ROOT" to sdk, "KEYSTORE_PATH" to "",
                "STUB_PACKAGE" to if (wrongPackage) "io.github.kasuganobot.stream" else "",
                "STUB_TV_NO_LAUNCHER" to if (noLauncher) "1" else "") + overrides
        )
        assertTrue(run("release", "--tv", "v1.0.0").exitCode != 0)
        assertTrue(run("release", "v1.0.0-tv.1").exitCode != 0)
        for (tag in listOf("v1.0.0-TV.1", "v1.0.0-tv", "v1.0.0+oss.tv.1")) {
            assertTrue(run("build", tag).exitCode != 0)
        }
        assertTrue(run("ci", "--tv", "--tests", "*Tv*").exitCode != 0)
        assertFalse(env.gradlewLog.exists())
        assertFalse(env.ghLog.exists())

        val phone = File(env.repoDir, "dist/PureStream-v1.0.0-universal-release.apk")
        phone.parentFile!!.mkdirs()
        phone.writeText("previous phone build")
        val tv = File(env.repoDir, "dist/PureStream-v1.0.0-tv.1-release.apk")
        val mismatch = run("ci", "--tv", "v1.0.0-tv.1", wrongPackage = true)
        assertTrue(mismatch.output, mismatch.exitCode != 0 && mismatch.output.contains("包名"))
        assertFalse(tv.exists())
        val missing = run("build", "--tv", noLauncher = true)
        assertTrue(missing.output, missing.exitCode != 0 && missing.output.contains("桌面入口"))
        assertFalse(tv.exists())
        for ((key, value, expected) in listOf(
            Triple("STUB_TV_MIN_SDK", "24", "最低 API 23"),
            Triple("STUB_TV_TARGET_SDK", "37", "目标 API 33"),
            Triple("STUB_TV_REGION_ASSET", "1", "离线 IP 库"),
            Triple("STUB_TV_SINGLE_ABI", "1", "armeabi-v7a"),
            Triple("STUB_TV_PARTIAL_ARM", "1", "armeabi-v7a 本机库 libother.so"),
            Triple("STUB_TV_V1", "false", "V1 签名")
        )) {
            val rejected = run("build", "--tv", overrides = mapOf(key to value))
            assertTrue(rejected.output, rejected.exitCode != 0 && expected in rejected.output)
            assertFalse(tv.exists())
        }
        val result = run("ci", "--tv")
        assertEquals(result.output, 0, result.exitCode)
        assertTrue(env.gradlewLog.readText().contains("lintTvRelease testTvDebugUnitTest assembleTvRelease"))
        assertTrue(env.gradlewLog.readText().contains("-PappVersionName=1.0.0-tv.1 -PappVersionCode=101"))
        assertTrue(tv.isFile)
        assertTrue(File(tv.path + ".sha256").readText().trimEnd().endsWith(tv.name))
        assertEquals("previous phone build", phone.readText())
        assertEquals(0, run("test", "--tv", "--tests", "*Tv*").exitCode)
        assertTrue(env.gradlewLog.readText().contains("testTvDebugUnitTest --tests *Tv*"))
    }

    @Test
    fun pruningOnlyRemovesMergedRemoteBranchesAndPreservesAConcurrentUpdate() {
        val env = createIsolatedRepo()
        git(env.repoDir, "push", "origin", "HEAD:refs/heads/merged")
        fun prune() = runExec(
            env.repoDir, listOf("bash", "./scripts/local-ci.sh", "prune-branches"),
            mapOf("PATH" to "${env.binDir}:${System.getenv("PATH")}")
        )
        val first = prune()
        assertEquals(first.output, 0, first.exitCode)
        assertEquals("", git(env.bareOriginDir, "branch", "--list", "merged"))

        git(env.repoDir, "push", "origin", "HEAD:refs/heads/raced")
        val next = git(env.repoDir, "commit-tree", "HEAD^{tree}", "-p", "HEAD", "-m", "New work")
        git(env.repoDir, "push", "origin", "$next:refs/heads/unmerged")
        // Simulate a second contributor advancing the target between fetch and push.
        val gitPath = runExec(env.repoDir, listOf("sh", "-c", "command -v git")).output.trim()
        File(env.binDir, "git").apply {
            writeText(
                """
                #!/bin/sh
                set -eu
                if [ "${'$'}1" = push ]; then
                  '$gitPath' -C '${env.bareOriginDir}' update-ref refs/heads/raced $next
                fi
                exec '$gitPath' "${'$'}@"
                """.trimIndent()
            )
            setExecutable(true)
        }
        val raced = prune()
        assertTrue(raced.output, raced.exitCode != 0)
        assertEquals(next, git(env.bareOriginDir, "rev-parse", "refs/heads/raced"))
        assertEquals(next, git(env.bareOriginDir, "rev-parse", "refs/heads/unmerged"))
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
        assertFalse("gh release upload must NOT run", ghCalls.contains("release upload"))
        assertFalse("gh api POST upload must NOT run", ghCalls.contains("api -X POST"))
        assertFalse("gh api DELETE must NOT run", ghCalls.contains("api -X DELETE"))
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
        assertFalse("gh release upload must NOT run", ghCalls.contains("release upload"))
        assertFalse("gh api POST upload must NOT run", ghCalls.contains("api -X POST"))
        assertFalse("gh api DELETE must NOT run", ghCalls.contains("api -X DELETE"))
    }

    @Test
    fun tvReleaseCreatesAnIndependentPrereleaseDraftWithOnlyTvAssets() {
        val env = createIsolatedRepo()
        val tag = "v1.0.0-tv.1"
        val result = runLocalCiRelease(env, "missing", tag, "--tv", "--allow-debug-sign")
        assertEquals(result.output, 0, result.exitCode)
        val payload = File("${env.ghLog.absolutePath}.created_release_payload.json").readText().replace(" ", "")
        assertTrue(payload.contains("\"tag_name\":\"$tag\""))
        assertTrue(payload.contains("\"draft\":true"))
        assertTrue(payload.contains("\"prerelease\":true"))
        val calls = env.ghLog.readText()
        assertTrue(calls.contains("assets?name=PureStream-$tag-release.apk"))
        assertTrue(calls.contains("assets?name=PureStream-$tag-release.apk.sha256"))
        assertFalse(calls.contains("universal-release.apk"))
        assertFalse(calls.contains("api -X PATCH"))
    }

    @Test
    fun tvReleaseMustNotReplaceAssetsOnAStableOrUnclassifiedRelease() {
        val env = createIsolatedRepo()
        val tag = "v1.0.0-tv.1"
        git(env.repoDir, "tag", "-a", tag, "-m", "TV preview")
        git(env.repoDir, "push", "origin", tag)
        for (state in listOf("false", "", "\"true\"")) {
            val result = runLocalCiRelease(
                env, "exists", tag, "--tv", "--replace-assets", "--allow-debug-sign",
                extraEnv = mapOf("STUB_GH_IS_PRERELEASE" to state)
            )
            assertTrue(result.output, result.exitCode != 0 && result.output.contains("标记为预发布"))
        }
        assertFalse(env.gradlewLog.exists())
        assertFalse(env.ghLog.readText().contains("api -X DELETE"))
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
            ghCalls.contains("release view v1.0.0 --json id,databaseId,tagName,targetCommitish,assets,apiUrl,uploadUrl")
        )
        assertFalse("gh release upload must NOT run without --replace-assets", ghCalls.contains("release upload"))
        assertFalse("gh api POST upload must NOT run without --replace-assets", ghCalls.contains("api -X POST"))
        assertFalse("gh api DELETE must NOT run without --replace-assets", ghCalls.contains("api -X DELETE"))
    }

    @Test
    fun `release succeeds on detached HEAD at matching tag with explicit replace-assets using strictly ID-bound APIs`() {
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
        assertTrue(env.gradlewLog.readText().contains("assemblePhoneRelease"))
        val ghCalls = env.ghLog.readText()
        assertFalse("replace-assets must NEVER call tag-based gh release upload --clobber:\n$ghCalls", ghCalls.contains("release upload"))
        assertFalse("replace-assets must NEVER call tag-based gh release download:\n$ghCalls", ghCalls.contains("release download"))
        assertTrue("Expected ID-bound backup download of asset 101:\n$ghCalls", ghCalls.contains("repos/test/stream/releases/assets/101"))
        assertTrue("Expected ID-bound delete of pre-existing asset 101:\n$ghCalls", ghCalls.contains("api -X DELETE --hostname github.com repos/test/stream/releases/assets/101"))
        assertTrue("Expected ID-bound POST upload directly to Release 100:\n$ghCalls", ghCalls.contains("https://uploads.github.com/repos/test/stream/releases/100/assets?name=PureStream-v1.0.0-universal-release.apk"))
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

    private fun assertAllGhCallsPinnedToHostAndRepo(
        ghLines: List<String>,
        host: String,
        ownerRepo: String
    ) {
        val owner = ownerRepo.substringBefore('/')
        val repo = ownerRepo.substringAfter('/')
        assertTrue("Expected gh calls to be logged", ghLines.isNotEmpty())
        assertTrue(
            "Every gh call must pin $host and $ownerRepo:\n${ghLines.joinToString("\n")}",
            ghLines.all { line ->
                when {
                    line.startsWith("release ") || line.startsWith("repo ") ->
                        line.contains("-R $host/$ownerRepo")
                    line.startsWith("api graphql") ->
                        line.contains("--hostname $host") &&
                            line.contains("-f owner=$owner") &&
                            line.contains("-f name=$repo")
                    line.startsWith("api ") ->
                        line.contains("--hostname $host") &&
                            line.contains("repos/$ownerRepo/")
                    else -> false
                }
            }
        )
    }

    @Test
    fun `release creates tag pushes branch and tag and creates new GitHub Release for fresh version`() {
        val env = createIsolatedRepo()

        val res = runLocalCiRelease(
            env,
            ghReleaseState = "missing",
            "v1.0.0",
            "--skip-tests",
            "--allow-debug-sign",
            "--publish",
            "--confirm-exclusive-writer"
        )
        assertEquals("Expected fresh release to succeed:\n${res.output}", 0, res.exitCode)
        assertTrue(env.gradlewLog.exists())
        assertEquals(env.commitA, git(env.repoDir, "rev-parse", "v1.0.0^{commit}"))
        val remoteTag = git(env.repoDir, "ls-remote", "--tags", "origin", "refs/tags/v1.0.0^{}")
        assertTrue("Expected remote tag v1.0.0 on origin:\n$remoteTag", remoteTag.startsWith(env.commitA))
        val ghCalls = env.ghLog.readText()
        assertTrue(
            "Expected REST Release creation via POST repos/test/stream/releases:\n$ghCalls",
            ghCalls.contains("api -X POST --hostname github.com -H Accept: application/vnd.github+json repos/test/stream/releases")
        )
        assertTrue(
            "Expected ID-bound APK upload to created Release 100:\n$ghCalls",
            ghCalls.contains("https://uploads.github.com/repos/test/stream/releases/100/assets?name=PureStream-v1.0.0-universal-release.apk")
        )
        assertTrue(
            "Expected atomic GraphQL joint final verification:\n$ghCalls",
            ghCalls.contains("api graphql --hostname github.com")
        )
        assertFalse("Fresh release must NOT call opaque gh release create", ghCalls.contains("release create"))
        assertFalse("Fresh release must NOT use --clobber", ghCalls.contains("--clobber"))
        val payloadFile = File("${env.ghLog.absolutePath}.created_release_payload.json")
        assertTrue("Expected REST create payload file to be captured", payloadFile.isFile)
        val payloadText = payloadFile.readText()
        assertTrue("Initial POST payload must pin draft=true:\n$payloadText", payloadText.contains("\"draft\": true") || payloadText.contains("\"draft\":true"))
        assertTrue("Payload must include commitA:\n$payloadText", payloadText.contains(env.commitA))

        val publishPayloadFile = File("${env.ghLog.absolutePath}.publish_release_payload.json")
        assertTrue("Expected PATCH publish payload file to be captured", publishPayloadFile.isFile)
        val publishPayloadText = publishPayloadFile.readText()
        assertTrue("PATCH payload must flip draft=false:\n$publishPayloadText", publishPayloadText.contains("\"draft\":false") || publishPayloadText.contains("\"draft\": false"))

        val ghLines = env.ghLog.readLines().filter { it.isNotBlank() }
        val createDraftIdx = ghLines.indexOfFirst { it.contains("api -X POST") && it.contains("repos/test/stream/releases") }
        val apkUploadIdx = ghLines.indexOfFirst { it.contains("api -X POST") && it.contains("/releases/100/assets?name=PureStream-v1.0.0-universal-release.apk") && !it.contains(".sha256") }
        val shaUploadIdx = ghLines.indexOfFirst { it.contains("api -X POST") && it.contains("/releases/100/assets?name=PureStream-v1.0.0-universal-release.apk.sha256") }
        val draftVerifyIdx = ghLines.indexOfFirst { it.contains("api --hostname github.com -H Accept: application/vnd.github+json repos/test/stream/releases/100") }
        val publishPatchIdx = ghLines.indexOfFirst { it.contains("api -X PATCH --hostname github.com -H Accept: application/vnd.github+json repos/test/stream/releases/100") }
        val postPublishGraphqlIdx = ghLines.indexOfFirst { it.startsWith("api graphql ") }
        assertTrue(
            "Expected strict Draft -> Upload APK -> Upload SHA -> Verify Draft -> Publish PATCH -> Post-Publish GraphQL order:\n${ghLines.joinToString("\n")}",
            createDraftIdx >= 0 &&
                apkUploadIdx > createDraftIdx &&
                shaUploadIdx > apkUploadIdx &&
                draftVerifyIdx > shaUploadIdx &&
                publishPatchIdx > draftVerifyIdx &&
                postPublishGraphqlIdx > publishPatchIdx
        )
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
                mkdir -p "${'$'}build_dir/outputs/apk/phone/release"
                printf '\x50\x4b\x03\x04TEST_APK_PAYLOAD' > "${'$'}build_dir/outputs/apk/phone/release/app-phone-release.apk"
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
        assertFalse("gh api DELETE must NOT run after remote tag drifted during build:\n$ghCalls", ghCalls.contains("api -X DELETE"))
        assertFalse("gh api POST upload must NOT run after remote tag drifted during build:\n$ghCalls", ghCalls.contains("api -X POST"))
        assertFalse("asset backup download must NOT run after remote tag drifted during build:\n$ghCalls", ghCalls.contains("releases/assets/"))
    }

    // Fixed-name transport fixtures use the same simulated GitHub repo and tag across test runs.
    // Only these fixtures should have local lock roots. Cross-clone tests use unique owners and
    // exercise the production default location and contention without any override.
    private fun stubReleaseLocks(env: IsolatedRepoEnv): String =
        File(env.repoDir.parentFile, "stub-release-locks").absolutePath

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
            "--publish",
            "--confirm-exclusive-writer",
            extraEnv = mapOf(
                "PATH" to "${gitShimDir.absolutePath}:${env.binDir.absolutePath}:$currentPath",
                "PURESTREAM_RELEASE_LOCK_DIR" to stubReleaseLocks(env),
                "GH_REPO" to "kasugano-bot/stream"
            )
        )
        assertEquals("Expected aligned GH_REPO release to succeed:\n${okRes.output}", 0, okRes.exitCode)
        val ghLines = env.ghLog.readLines().filter { it.isNotBlank() }
        assertAllGhCallsPinnedToHostAndRepo(ghLines, "github.com", "Kasugano-bot/stream")
        assertTrue(
            "Expected REST Release creation targeting Kasugano-bot/stream:\n${ghLines.joinToString("\n")}",
            ghLines.any { it.contains("api -X POST --hostname github.com") && it.contains("repos/Kasugano-bot/stream/releases") }
        )
        assertTrue(
            "Expected atomic GraphQL joint verification targeting Kasugano-bot/stream:\n${ghLines.joinToString("\n")}",
            ghLines.any { it.startsWith("api graphql --hostname github.com") && it.contains("-f owner=Kasugano-bot") && it.contains("-f name=stream") }
        )
    }

    @Test
    fun `release replace-assets backs up existing assets by ID before delete and auto-restores them to verified Release ID on upload failure`() {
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
        assertNotEquals("Expected release to exit non-zero when ID-bound upload fails", 0, res.exitCode)

        val ghLines = env.ghLog.readLines().filter { it.isNotBlank() }
        val apkBackupIdx = ghLines.indexOfFirst {
            it.contains("api --hostname github.com -H Accept: application/octet-stream repos/test/stream/releases/assets/101")
        }
        val shaBackupIdx = ghLines.indexOfFirst {
            it.contains("api --hostname github.com -H Accept: application/octet-stream repos/test/stream/releases/assets/102")
        }
        val failedUploadIdx = ghLines.indexOfFirst {
            it.contains("api -X POST") &&
                it.contains("purestream-release-v1.0.0.") &&
                it.contains("/releases/100/assets?name=PureStream-v1.0.0-universal-release.apk")
        }
        val apkRecoveryIdx = ghLines.indexOfFirst {
            it.contains("api -X POST") &&
                it.contains("/dist/.release-backup/") &&
                it.contains("/releases/100/assets?name=PureStream-v1.0.0-universal-release.apk") &&
                !it.contains(".sha256")
        }
        val shaRecoveryIdx = ghLines.indexOfFirst {
            it.contains("api -X POST") &&
                it.contains("/dist/.release-backup/") &&
                it.contains("/releases/100/assets?name=PureStream-v1.0.0-universal-release.apk.sha256")
        }

        assertTrue("Expected ID-bound APK backup download before delete:\n${ghLines.joinToString("\n")}", apkBackupIdx >= 0)
        assertTrue("Expected ID-bound SHA256 backup download before delete:\n${ghLines.joinToString("\n")}", shaBackupIdx >= 0)
        assertTrue("Expected initial ID-bound POST upload from private staging dir:\n${ghLines.joinToString("\n")}", failedUploadIdx > apkBackupIdx && failedUploadIdx > shaBackupIdx)
        assertFalse(
            "Initial upload must NOT read from shared mutable dist/ path:\n${ghLines[failedUploadIdx]}",
            ghLines[failedUploadIdx].contains("/dist/PureStream-v1.0.0-universal-release.apk")
        )
        assertTrue("Expected automatic ID-bound recovery POST for APK:\n${ghLines.joinToString("\n")}", apkRecoveryIdx > failedUploadIdx)
        assertTrue("Expected automatic ID-bound recovery POST for SHA256:\n${ghLines.joinToString("\n")}", shaRecoveryIdx > failedUploadIdx)
        assertFalse("Must NEVER invoke tag-based gh release upload --clobber:\n${ghLines.joinToString("\n")}", ghLines.any { it.contains("release upload") })
        assertTrue("Failure output should print manual ID-bound recovery command", res.output.contains("gh api -X POST"))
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
                    "PURESTREAM_RELEASE_LOCK_DIR" to stubReleaseLocks(env),
                    "GH_REPO" to "kasugano-bot/stream"
                )
            )
            assertEquals("Expected aligned release to succeed for $sshUrl:\n${okRes.output}", 0, okRes.exitCode)
            val ghLines = env.ghLog.readLines().filter { it.isNotBlank() }
            assertAllGhCallsPinnedToHostAndRepo(ghLines, "github.com", "Kasugano-bot/stream")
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
        assertTrue("Expected ID-bound backup download to have executed:\n$ghCalls", ghCalls.contains("releases/assets/101"))
        assertFalse(
            "gh api DELETE must NOT run after remote tag moved during backup download:\n$ghCalls",
            ghCalls.contains("api -X DELETE")
        )
        assertFalse(
            "gh api POST upload must NOT run after remote tag moved during backup download:\n$ghCalls",
            ghCalls.contains("api -X POST")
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
    fun `release replace-assets rollback deletes our created APK by ID 501 and restores backed-up APK to verified Release ID when sha256 upload fails`() {
        // Exact Codex Round 5 Finding #4 Repro 3:
        // Existing release 201 has ONLY .apk (assetId=101); our new .apk POST succeeds returning ID=501,
        // then .sha256 POST fails -> rollback deletes ONLY 501 by ID and restores backed-up .apk strictly to Release 201!
        val env = createIsolatedRepo()
        git(env.repoDir, "tag", "-a", "v1.0.0", "-m", "Release v1.0.0")
        git(env.repoDir, "push", "origin", "v1.0.0")

        val assetsStateFile = File(env.repoDir.parentFile, "release_assets_state_r5_repro3.txt").apply {
            writeText("PureStream-v1.0.0-universal-release.apk|101|1001|2026-12-22T00:00:00Z|\n")
        }

        val res = runLocalCiRelease(
            env,
            ghReleaseState = "exists",
            "v1.0.0",
            "--skip-tests",
            "--allow-debug-sign",
            "--replace-assets",
            extraEnv = mapOf(
                "STUB_GH_RELEASE_ID" to "REL_201",
                "STUB_GH_RELEASE_DB_ID" to "201",
                "STUB_GH_ASSETS_STATE_FILE" to assetsStateFile.absolutePath,
                "STUB_GH_FAIL_SECOND_UPLOAD" to "true"
            )
        )
        assertNotEquals("Expected partial upload failure to exit non-zero", 0, res.exitCode)

        val ghLines = env.ghLog.readLines().filter { it.isNotBlank() }
        // 1. Only existing .apk (ID 101) was backed up via ID-bound API (not missing .sha256)
        assertTrue(
            "Expected ID-bound backup download of existing .apk (101):\n${ghLines.joinToString("\n")}",
            ghLines.any { it.contains("Accept: application/octet-stream repos/test/stream/releases/assets/101") }
        )
        assertFalse(
            "Must NOT attempt to back up absent .sha256:\n${ghLines.joinToString("\n")}",
            ghLines.any { it.contains("releases/assets/102") }
        )
        // 2. Rollback deleted ONLY our newly created .apk (ID 501) by exact ID
        assertTrue(
            "Expected rollback to DELETE our exact created asset ID 501:\n${ghLines.joinToString("\n")}",
            ghLines.any { it.contains("api -X DELETE --hostname github.com repos/test/stream/releases/assets/501") }
        )
        // 3. Rollback restored backed-up .apk strictly to Release 201 (NEVER gh release upload --clobber)
        assertTrue(
            "Expected ID-bound restore POST to releases/201/assets:\n${ghLines.joinToString("\n")}",
            ghLines.any {
                it.contains("api -X POST") &&
                    it.contains("/dist/.release-backup/") &&
                    it.contains("/releases/201/assets?name=PureStream-v1.0.0-universal-release.apk")
            }
        )
        assertFalse("Must NEVER call tag-based gh release upload:\n${ghLines.joinToString("\n")}", ghLines.any { it.contains("release upload") })
        assertFalse("Must NEVER call filename-based gh release delete-asset:\n${ghLines.joinToString("\n")}", ghLines.any { it.contains("delete-asset") })
        // 4. Final live asset set contains ONLY the restored .apk with exact backed-up digest!
        val finalLines = assetsStateFile.readLines().filter { it.isNotBlank() }
        assertEquals(listOf("PureStream-v1.0.0-universal-release.apk"), finalLines.map { it.substringBefore('|') })
        val expectedBackupBytes = "OLD_BACKUP_PureStream-v1.0.0-universal-release.apk_ID_101\n".toByteArray(Charsets.UTF_8)
        val expectedBackupSha = java.security.MessageDigest.getInstance("SHA-256")
            .digest(expectedBackupBytes)
            .joinToString("") { "%02x".format(it) }
        assertTrue(
            "Restored asset digest must equal exact backed-up bytes SHA-256 ($expectedBackupSha): ${finalLines.single()}",
            finalLines.single().endsWith("|$expectedBackupSha")
        )
    }

    @Test
    fun `release aborts before gh api delete or upload when asset ID changes with same filename during backup download`() {
        val env = createIsolatedRepo()
        git(env.repoDir, "tag", "-a", "v1.0.0", "-m", "Release v1.0.0")
        git(env.repoDir, "push", "origin", "v1.0.0")

        val assetsStateFile = File(env.repoDir.parentFile, "asset_id_drift_state.txt").apply {
            writeText(
                """
                PureStream-v1.0.0-universal-release.apk|101|1001|2026-12-22T00:00:00Z|
                PureStream-v1.0.0-universal-release.apk.sha256|102|1002|2026-12-22T00:00:00Z|
                """.trimIndent() + "\n"
            )
        }

        // During backup download of asset 101, another publisher replaces PureStream-v1.0.0-universal-release.apk
        // (asset ID changes 101 -> 202 while keeping the exact same filename!)
        val replaceAssetIdHook = File(env.binDir, "replace_asset_id_on_download.sh").apply {
            writeText(
                """
                #!/usr/bin/env bash
                set -euo pipefail
                if [[ "${'$'}2" == "101" ]]; then
                  cat > "${assetsStateFile.absolutePath}" <<'EOF'
                PureStream-v1.0.0-universal-release.apk|202|1001|2026-12-22T00:01:00Z|
                PureStream-v1.0.0-universal-release.apk.sha256|102|1002|2026-12-22T00:00:00Z|
                EOF
                fi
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
        assertTrue("Expected ID-bound backup download to have run:\n$ghCalls", ghCalls.contains("releases/assets/101"))
        assertFalse(
            "gh api DELETE MUST NOT execute after asset ID drifted during backup:\n$ghCalls",
            ghCalls.contains("api -X DELETE")
        )
        assertFalse(
            "gh api POST MUST NOT execute after asset ID drifted during backup:\n$ghCalls",
            ghCalls.contains("api -X POST")
        )
    }

    @Test
    fun `release builds into private pureStreamBuildDir and ignores concurrent overwrite of shared app build APK`() {
        val env = createIsolatedRepo()
        val captureDir = tempFolder.newFolder("isolated_build_capture_${System.nanoTime()}")

        // Exact Codex Repro 2: After gradlew produces the APK in -PpureStreamBuildDir, a concurrent build
        // mutates shared app/build/outputs/apk/phone/release/app-phone-release.apk with completely different bytes!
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
                mkdir -p "${'$'}build_dir/outputs/apk/phone/release"
                printf '\x50\x4b\x03\x04PRIVATE_ISOLATED_APK_PAYLOAD' > "${'$'}build_dir/outputs/apk/phone/release/app-phone-release.apk"
                mkdir -p app/build/outputs/apk/phone/release
                printf '\x50\x4b\x03\x04POISONED_SHARED_APP_BUILD_APK' > app/build/outputs/apk/phone/release/app-phone-release.apk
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
    fun `release replace-assets binds strictly to Release 201 and never touches concurrent Release 202 on upload or rollback`() {
        // Exact Codex Round 5 Finding #4 Repro 1A:
        // Concurrent publisher replaces Release 201 with Release 202 right BEFORE our first upload POST!
        // Script targets strictly /releases/201/assets (gets 404), NEVER calls gh release upload v1.0.0 --clobber,
        // and NEVER overwrites Release 202!
        run {
            val env = createIsolatedRepo()
            git(env.repoDir, "tag", "-a", "v1.0.0", "-m", "Release v1.0.0")
            git(env.repoDir, "push", "origin", "v1.0.0")

            val metaFile = File(env.repoDir.parentFile, "r5_repro1a_meta.txt").apply {
                writeText("REL_201|201\n")
            }
            val assetsStateFile = File(env.repoDir.parentFile, "r5_repro1a_assets.txt").apply {
                writeText("PureStream-v1.0.0-universal-release.apk|101|1001|2026-12-22T00:00:00Z|\n")
            }
            val swapTo202BeforeUploadHook = File(env.binDir, "swap_201_to_202_before_upload.sh").apply {
                writeText(
                    """
                    #!/usr/bin/env bash
                    set -euo pipefail
                    printf 'REL_202|202\n' > "${metaFile.absolutePath}"
                    cat > "${assetsStateFile.absolutePath}" <<'EOF'
                    PureStream-v1.0.0-universal-release.apk|2021|7777|2026-12-22T00:05:00Z|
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
                    "STUB_GH_RELEASE_META_FILE" to metaFile.absolutePath,
                    "STUB_GH_ASSETS_STATE_FILE" to assetsStateFile.absolutePath,
                    "STUB_GH_ON_UPLOAD_ATTEMPT_SCRIPT" to swapTo202BeforeUploadHook.absolutePath
                )
            )
            assertNotEquals(0, res.exitCode)
            val ghCalls = env.ghLog.readText()
            assertFalse("Must NEVER invoke tag-based gh release upload --clobber:\n$ghCalls", ghCalls.contains("release upload"))
            assertFalse("Must NEVER target Release 202:\n$ghCalls", ghCalls.contains("/releases/202/assets"))
            assertTrue("Upload attempt must strictly target verified Release 201:\n$ghCalls", ghCalls.contains("/releases/201/assets"))
            assertTrue("Output must report Release identity change (201 -> 202):\n${res.output}", res.output.contains("REL_202"))
            // Release 202's asset 2021 remains 100% intact!
            assertTrue(assetsStateFile.readText().contains("PureStream-v1.0.0-universal-release.apk|2021|"))
            assertTrue("Backup directory must be preserved on disk", File(env.repoDir, "dist/.release-backup").exists())
        }

        // Exact Codex Round 5 Finding #4 Repro 1B:
        // Concurrent publisher replaces Release 201 with Release 202 right BEFORE rollback restores backup!
        // Rollback detects 201 -> 202, refuses to restore onto Release 202, preserves backups, exits 1!
        run {
            val env = createIsolatedRepo()
            git(env.repoDir, "tag", "-a", "v1.0.0", "-m", "Release v1.0.0")
            git(env.repoDir, "push", "origin", "v1.0.0")

            val metaFile = File(env.repoDir.parentFile, "r5_repro1b_meta.txt").apply {
                writeText("REL_201|201\n")
            }
            val assetsStateFile = File(env.repoDir.parentFile, "r5_repro1b_assets.txt").apply {
                writeText("PureStream-v1.0.0-universal-release.apk|101|1001|2026-12-22T00:00:00Z|\n")
            }
            val swapTo202OnSecondFailHook = File(env.binDir, "swap_201_to_202_on_sha_fail.sh").apply {
                writeText(
                    """
                    #!/usr/bin/env bash
                    set -euo pipefail
                    printf 'REL_202|202\n' > "${metaFile.absolutePath}"
                    cat > "${assetsStateFile.absolutePath}" <<'EOF'
                    PureStream-v1.0.0-universal-release.apk|2022|8888|2026-12-22T00:06:00Z|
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
                    "STUB_GH_RELEASE_META_FILE" to metaFile.absolutePath,
                    "STUB_GH_ASSETS_STATE_FILE" to assetsStateFile.absolutePath,
                    "STUB_GH_FAIL_SECOND_UPLOAD" to "true",
                    "STUB_GH_ON_UPLOAD_FAIL_SCRIPT" to swapTo202OnSecondFailHook.absolutePath
                )
            )
            assertNotEquals(0, res.exitCode)
            val ghCalls = env.ghLog.readText()
            assertFalse("Rollback must NEVER invoke gh release upload --clobber:\n$ghCalls", ghCalls.contains("release upload"))
            assertFalse("Rollback must NEVER target Release 202:\n$ghCalls", ghCalls.contains("/releases/202/assets"))
            assertFalse("Rollback must NOT upload backup after Release 201 -> 202 swap:\n$ghCalls", ghCalls.contains("/dist/.release-backup/"))
            assertTrue("Release 202 asset 2022 must remain completely untouched", assetsStateFile.readText().contains("|2022|"))
            assertTrue("Backup directory must be preserved on disk", File(env.repoDir, "dist/.release-backup").exists())
        }
    }

    @Test
    fun `release replace-assets rollback never deletes concurrent publisher identical-bytes sha256 asset 999 by digest or filename`() {
        // Exact Codex Round 5 Finding #4 Repro 2:
        // Existing Release 201 has ONLY .apk (101). Our .apk upload succeeds (CREATED_APK_ASSET_DB_ID=501),
        // then our .sha256 upload FAILS (so CREATED_SHA_ASSET_DB_ID is empty!), while a concurrent publisher
        // uploads an IDENTICAL-BYTES .sha256 with asset ID 999 (matching exact sha256 digest!).
        // Rollback MUST delete ONLY 501, restore backed-up .apk to Release 201, and NEVER delete ID 999!
        val env = createIsolatedRepo()
        git(env.repoDir, "tag", "-a", "v1.0.0", "-m", "Release v1.0.0")
        git(env.repoDir, "push", "origin", "v1.0.0")
        git(env.repoDir, "remote", "set-url", "origin", "https://github.com/Kasugano-bot/stream.git")

        val assetsStateFile = File(env.repoDir.parentFile, "r5_repro2_identical_sha_999.txt").apply {
            writeText("PureStream-v1.0.0-universal-release.apk|101|1001|2026-12-22T00:00:00Z|\n")
        }
        val concurrentPublisherSha999Hook = File(env.binDir, "concurrent_identical_sha_999.sh").apply {
            writeText(
                """
                #!/usr/bin/env bash
                set -euo pipefail
                # args: <target_rel_id> <asset_name> <input_file>
                asset_name="${'$'}2"
                input_file="${'$'}3"
                fsize="$(wc -c < "${'$'}input_file" | tr -d ' ')"
                if command -v sha256sum >/dev/null 2>&1; then
                  fsha="$(sha256sum "${'$'}input_file" | awk '{print tolower($1)}')"
                else
                  fsha="$(shasum -a 256 "${'$'}input_file" | awk '{print tolower($1)}')"
                fi
                printf '%s|999|%s|2026-12-22T00:07:00Z|%s\n' "${'$'}asset_name" "${'$'}fsize" "${'$'}fsha" >> "${assetsStateFile.absolutePath}"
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
                "PURESTREAM_RELEASE_LOCK_DIR" to stubReleaseLocks(env),
                "STUB_GH_RELEASE_ID" to "REL_201",
                "STUB_GH_RELEASE_DB_ID" to "201",
                "STUB_GH_ASSETS_STATE_FILE" to assetsStateFile.absolutePath,
                "STUB_GH_FAIL_SECOND_UPLOAD" to "true",
                "STUB_GH_ON_UPLOAD_FAIL_SCRIPT" to concurrentPublisherSha999Hook.absolutePath
            )
        )
        assertNotEquals(0, res.exitCode)
        val ghLines = env.ghLog.readLines().filter { it.isNotBlank() }

        // 1. Deleted ONLY our own created APK (ID 501)
        assertTrue(
            "Expected rollback to delete our own created APK ID 501:\n${ghLines.joinToString("\n")}",
            ghLines.any { it.contains("api -X DELETE --hostname github.com repos/Kasugano-bot/stream/releases/assets/501") }
        )
        // 2. NEVER deleted concurrent publisher's identical-bytes .sha256 (ID 999) by ID, digest, or filename!
        assertFalse(
            "Rollback MUST NOT delete concurrent publisher's identical-bytes asset 999:\n${ghLines.joinToString("\n")}",
            ghLines.any { it.contains("releases/assets/999") }
        )
        assertFalse(
            "Rollback MUST NEVER use gh release delete-asset fallback:\n${ghLines.joinToString("\n")}",
            ghLines.any { it.contains("delete-asset") }
        )
        // 3. Restored our backed-up .apk strictly to Release 201
        assertTrue(
            "Expected ID-bound restore of backed-up .apk to Release 201:\n${ghLines.joinToString("\n")}",
            ghLines.any {
                it.contains("api -X POST --hostname github.com") &&
                    it.contains("/dist/.release-backup/") &&
                    it.contains("https://uploads.github.com/repos/Kasugano-bot/stream/releases/201/assets?name=PureStream-v1.0.0-universal-release.apk")
            }
        )
        // 4. Concurrent publisher's asset 999 is STILL intact on Release 201 and backups remain preserved!
        val finalState = assetsStateFile.readText()
        assertTrue("Concurrent publisher's identical-bytes .sha256 (ID 999) must stay intact:\n$finalState", finalState.contains("PureStream-v1.0.0-universal-release.apk.sha256|999|"))
        assertTrue("Backed-up .apk must be restored:\n$finalState", finalState.contains("PureStream-v1.0.0-universal-release.apk|"))
        assertTrue("Backup directory must be preserved on disk", File(env.repoDir, "dist/.release-backup").exists())
    }

    @Test
    fun `release replace-assets aborts before modifying anything when numeric release or asset databaseId is missing or pre-delete returns 404`() {
        // Case 1: Missing numeric release databaseId -> abort before any download/delete/upload!
        run {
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
                extraEnv = mapOf("STUB_GH_OMIT_RELEASE_DB_ID" to "true")
            )
            assertNotEquals("Expected abort when release databaseId is missing", 0, res.exitCode)
            val ghCalls = env.ghLog.readText()
            assertFalse("Must not download/delete/upload without numeric release databaseId:\n$ghCalls", ghCalls.contains("api "))
        }

        // Case 2: Missing numeric asset databaseId -> abort before any download/delete/upload!
        run {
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
                extraEnv = mapOf("STUB_GH_OMIT_ASSET_DB_ID" to "true")
            )
            assertNotEquals("Expected abort when asset databaseId is missing", 0, res.exitCode)
            val ghCalls = env.ghLog.readText()
            assertFalse("Must not download/delete/upload without numeric asset databaseId:\n$ghCalls", ghCalls.contains("api "))
        }

        // Case 3: Concurrent publisher deletes/replaces asset 101 right before our DELETE -> DELETE gets 404 -> STOP immediately before uploading!
        run {
            val env = createIsolatedRepo()
            git(env.repoDir, "tag", "-a", "v1.0.0", "-m", "Release v1.0.0")
            git(env.repoDir, "push", "origin", "v1.0.0")

            val assetsStateFile = File(env.repoDir.parentFile, "r5_pre_delete_404.txt").apply {
                writeText(
                    """
                    PureStream-v1.0.0-universal-release.apk|101|1001|2026-12-22T00:00:00Z|
                    PureStream-v1.0.0-universal-release.apk.sha256|102|1002|2026-12-22T00:00:00Z|
                    """.trimIndent() + "\n"
                )
            }
            val swap101BeforeDeleteHook = File(env.binDir, "swap_101_before_delete.sh").apply {
                writeText(
                    """
                    #!/usr/bin/env bash
                    set -euo pipefail
                    cat > "${assetsStateFile.absolutePath}" <<'EOF'
                    PureStream-v1.0.0-universal-release.apk|888|7777|2026-12-22T00:05:00Z|
                    PureStream-v1.0.0-universal-release.apk.sha256|102|1002|2026-12-22T00:00:00Z|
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
                    "STUB_GH_ON_DELETE_SCRIPT" to swap101BeforeDeleteHook.absolutePath
                )
            )
            assertNotEquals("Expected 404 on pre-delete of replaced asset 101 to abort immediately", 0, res.exitCode)
            val ghCalls = env.ghLog.readText()
            assertFalse("Must NOT delete asset 102 after asset 101 delete failed:\n$ghCalls", ghCalls.contains("releases/assets/102") && ghCalls.contains("DELETE --hostname github.com repos/test/stream/releases/assets/102"))
            assertFalse("Must NOT execute any POST upload after pre-delete 404:\n$ghCalls", ghCalls.contains("api -X POST"))
            assertTrue("Concurrent publisher's asset 888 must remain untouched", assetsStateFile.readText().contains("|888|"))
        }

        // Case 4: Third-party asset occupies deleted filename before rollback restore -> rollback refuses to overwrite!
        run {
            val env = createIsolatedRepo()
            git(env.repoDir, "tag", "-a", "v1.0.0", "-m", "Release v1.0.0")
            git(env.repoDir, "push", "origin", "v1.0.0")

            val assetsStateFile = File(env.repoDir.parentFile, "r5_third_party_occupies_apk.txt").apply {
                writeText("PureStream-v1.0.0-universal-release.apk|101|1001|2026-12-22T00:00:00Z|\n")
            }
            val thirdPartyOccupiesHook = File(env.binDir, "third_party_occupies_apk.sh").apply {
                writeText(
                    """
                    #!/usr/bin/env bash
                    set -euo pipefail
                    cat > "${assetsStateFile.absolutePath}" <<'EOF'
                    PureStream-v1.0.0-universal-release.apk|777|99999|2026-12-22T00:06:00Z|deadbeefdeadbeefdeadbeefdeadbeefdeadbeefdeadbeefdeadbeefdeadbeef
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
                    "STUB_GH_ON_UPLOAD_FAIL_SCRIPT" to thirdPartyOccupiesHook.absolutePath
                )
            )
            assertNotEquals(0, res.exitCode)
            val ghCalls = env.ghLog.readText()
            assertFalse("Rollback must NOT upload backup over third-party asset 777:\n$ghCalls", ghCalls.contains("/dist/.release-backup/"))
            assertTrue("Third-party asset 777 must stay completely intact", assetsStateFile.readText().contains("|777|"))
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
                "PURESTREAM_RELEASE_LOCK_DIR" to stubReleaseLocks(env),
                "GH_HOST" to "GITHUB.COM",
                "STUB_GH_HOST_LOG_FILE" to hostLog.absolutePath
            )
        )
        assertEquals("Expected aligned GH_HOST release to succeed:\n${okRes.output}", 0, okRes.exitCode)
        val ghLines = env.ghLog.readLines().filter { it.isNotBlank() }
        assertAllGhCallsPinnedToHostAndRepo(ghLines, "github.com", "Kasugano-bot/stream")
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
                mkdir -p "${'$'}build_dir/outputs/apk/phone/release"
                printf '\x50\x4b\x03\x04TEST_APK_PAYLOAD' > "${'$'}build_dir/outputs/apk/phone/release/app-phone-release.apk"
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
    fun `release replace-assets rollback refuses to upload locally tampered backup file`() {
        val env = createIsolatedRepo()
        git(env.repoDir, "tag", "-a", "v1.0.0", "-m", "Release v1.0.0")
        git(env.repoDir, "push", "origin", "v1.0.0")

        val assetsStateFile = File(env.repoDir.parentFile, "r5_tampered_backup_assets.txt").apply {
            writeText("PureStream-v1.0.0-universal-release.apk|101|1001|2026-12-22T00:00:00Z|\n")
        }
        val tamperBackupOnFailHook = File(env.binDir, "tamper_backup_on_fail.sh").apply {
            writeText(
                """
                #!/usr/bin/env bash
                set -euo pipefail
                for f in "${env.repoDir.absolutePath}"/dist/.release-backup/*/PureStream-v1.0.0-universal-release.apk; do
                  if [[ -f "${'$'}f" ]]; then
                    printf 'TAMPERED_LOCAL_BACKUP_BYTES\n' > "${'$'}f"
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
                "STUB_GH_ON_UPLOAD_FAIL_SCRIPT" to tamperBackupOnFailHook.absolutePath
            )
        )
        assertNotEquals(0, res.exitCode)
        assertTrue(
            "Expected rollback to detect local backup SHA-256 mismatch:\n${res.output}",
            res.output.contains("SHA-256") && res.output.contains("拒绝")
        )
        val ghCalls = env.ghLog.readText()
        assertFalse(
            "Rollback MUST NOT upload tampered local backup file:\n$ghCalls",
            ghCalls.contains("/dist/.release-backup/")
        )
    }

    @Test
    fun `release replace-assets reconciles lost-response first DELETE by restoring APK backup and verifying final state`() {
        // Exact Codex Round 6 Finding #4 Repro 1:
        // First DELETE (PRE_APK_ASSET_DB_ID=101) succeeds server-side on GitHub, then network drops
        // before gh api returns (non-zero exit, non-404). Rollback MUST NOT assume "remote untouched":
        // it re-queries Release 201, discovers 101 is gone, restores APK backup to Release 201, and
        // re-verifies the final state (both APK & SHA present)!
        val env = createIsolatedRepo()
        git(env.repoDir, "tag", "-a", "v1.0.0", "-m", "Release v1.0.0")
        git(env.repoDir, "push", "origin", "v1.0.0")

        val assetsStateFile = File(env.repoDir.parentFile, "r6_repro1_first_delete_drop.txt").apply {
            writeText(
                """
                PureStream-v1.0.0-universal-release.apk|101|1001|2026-12-22T00:00:00Z|
                PureStream-v1.0.0-universal-release.apk.sha256|102|1002|2026-12-22T00:00:00Z|
                """.trimIndent() + "\n"
            )
        }

        val res = runLocalCiRelease(
            env,
            ghReleaseState = "exists",
            "v1.0.0",
            "--skip-tests",
            "--allow-debug-sign",
            "--replace-assets",
            extraEnv = mapOf(
                "STUB_GH_RELEASE_ID" to "REL_201",
                "STUB_GH_RELEASE_DB_ID" to "201",
                "STUB_GH_ASSETS_STATE_FILE" to assetsStateFile.absolutePath,
                "STUB_GH_DELETE_DROP_AFTER_SERVER_DELETE_ID" to "101"
            )
        )
        assertNotEquals("Expected non-zero exit when first DELETE drops connection", 0, res.exitCode)

        val ghLines = env.ghLog.readLines().filter { it.isNotBlank() }
        // Must stop immediately after first DELETE fails: no DELETE 102, no new staged uploads
        assertFalse(
            "Must NOT attempt to delete SHA asset 102 after APK DELETE failed:\n${ghLines.joinToString("\n")}",
            ghLines.any { it.contains("DELETE") && it.contains("releases/assets/102") }
        )
        assertFalse(
            "Must NOT upload new staged APK/SHA after pre-delete failure:\n${ghLines.joinToString("\n")}",
            ghLines.any { it.contains("api -X POST") && !it.contains("/dist/.release-backup/") }
        )
        // Must restore APK backup directly to Release 201 (and NOT touch intact SHA 102)
        assertTrue(
            "Rollback MUST restore backed-up APK to Release 201:\n${ghLines.joinToString("\n")}",
            ghLines.any {
                it.contains("api -X POST") &&
                    it.contains("/dist/.release-backup/") &&
                    it.contains("/releases/201/assets?name=PureStream-v1.0.0-universal-release.apk")
            }
        )
        assertFalse(
            "Rollback must NOT re-upload untouched SHA backup:\n${ghLines.joinToString("\n")}",
            ghLines.any {
                it.contains("api -X POST") &&
                    it.contains("/releases/201/assets?name=PureStream-v1.0.0-universal-release.apk.sha256")
            }
        )
        // Must perform BOTH reconciliation release view AND post-rollback final verification release view (>= 5 total)
        val viewCount = ghLines.count { it.startsWith("release view ") && !it.contains("--json url") }
        assertTrue("Expected reconciliation + post-rollback verification release views (>= 5), got $viewCount", viewCount >= 5)

        // Final Release 201 state MUST have BOTH restored APK (with exact backup SHA-256) and original SHA (102)
        val finalLines = assetsStateFile.readLines().filter { it.isNotBlank() }
        assertEquals(
            setOf("PureStream-v1.0.0-universal-release.apk", "PureStream-v1.0.0-universal-release.apk.sha256"),
            finalLines.map { it.substringBefore('|') }.toSet()
        )
        val expectedApkBackupSha = java.security.MessageDigest.getInstance("SHA-256")
            .digest("OLD_BACKUP_PureStream-v1.0.0-universal-release.apk_ID_101\n".toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        val finalApkLine = finalLines.single { it.startsWith("PureStream-v1.0.0-universal-release.apk|") }
        val finalShaLine = finalLines.single { it.startsWith("PureStream-v1.0.0-universal-release.apk.sha256|") }
        assertTrue("Restored APK must match backed-up SHA-256 ($expectedApkBackupSha): $finalApkLine", finalApkLine.endsWith("|$expectedApkBackupSha"))
        assertTrue("Untouched SHA must remain original asset ID 102: $finalShaLine", finalShaLine.contains("|102|"))

        assertTrue("Verified rollback should report 回滚完成:\n${res.output}", res.output.contains("回滚完成"))
        assertFalse("Verified rollback must NOT report 回滚状态待人工核查:\n${res.output}", res.output.contains("回滚状态待人工核查"))
    }

    @Test
    fun `release replace-assets reconciles lost-response second DELETE by restoring both APK and SHA backups and verifying final state`() {
        // Exact Codex Round 6 Finding #4 Repro 2:
        // First DELETE (101) succeeds (CONFIRMED_DELETED), second DELETE (102) deletes server-side then
        // drops connection (UNKNOWN). Rollback reconciles Release 201, restores BOTH APK and SHA backups
        // directly to Release 201, and verifies final state!
        val env = createIsolatedRepo()
        git(env.repoDir, "tag", "-a", "v1.0.0", "-m", "Release v1.0.0")
        git(env.repoDir, "push", "origin", "v1.0.0")

        val assetsStateFile = File(env.repoDir.parentFile, "r6_repro2_second_delete_drop.txt").apply {
            writeText(
                """
                PureStream-v1.0.0-universal-release.apk|101|1001|2026-12-22T00:00:00Z|
                PureStream-v1.0.0-universal-release.apk.sha256|102|1002|2026-12-22T00:00:00Z|
                """.trimIndent() + "\n"
            )
        }

        val res = runLocalCiRelease(
            env,
            ghReleaseState = "exists",
            "v1.0.0",
            "--skip-tests",
            "--allow-debug-sign",
            "--replace-assets",
            extraEnv = mapOf(
                "STUB_GH_RELEASE_ID" to "REL_201",
                "STUB_GH_RELEASE_DB_ID" to "201",
                "STUB_GH_ASSETS_STATE_FILE" to assetsStateFile.absolutePath,
                "STUB_GH_DELETE_DROP_AFTER_SERVER_DELETE_ID" to "102"
            )
        )
        assertNotEquals("Expected non-zero exit when second DELETE drops connection", 0, res.exitCode)

        val ghLines = env.ghLog.readLines().filter { it.isNotBlank() }
        assertTrue(
            "Rollback MUST restore backed-up APK to Release 201:\n${ghLines.joinToString("\n")}",
            ghLines.any {
                it.contains("api -X POST") &&
                    it.contains("/dist/.release-backup/") &&
                    it.contains("/releases/201/assets?name=PureStream-v1.0.0-universal-release.apk")
            }
        )
        assertTrue(
            "Rollback MUST ALSO restore backed-up SHA to Release 201:\n${ghLines.joinToString("\n")}",
            ghLines.any {
                it.contains("api -X POST") &&
                    it.contains("/dist/.release-backup/") &&
                    it.contains("/releases/201/assets?name=PureStream-v1.0.0-universal-release.apk.sha256")
            }
        )

        val finalLines = assetsStateFile.readLines().filter { it.isNotBlank() }
        assertEquals(
            setOf("PureStream-v1.0.0-universal-release.apk", "PureStream-v1.0.0-universal-release.apk.sha256"),
            finalLines.map { it.substringBefore('|') }.toSet()
        )
        val expectedApkBackupSha = java.security.MessageDigest.getInstance("SHA-256")
            .digest("OLD_BACKUP_PureStream-v1.0.0-universal-release.apk_ID_101\n".toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        val expectedShaBackupSha = java.security.MessageDigest.getInstance("SHA-256")
            .digest("OLD_BACKUP_PureStream-v1.0.0-universal-release.apk.sha256_ID_102\n".toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        assertTrue(
            "Restored APK must match backup SHA-256:\n$finalLines",
            finalLines.single { it.startsWith("PureStream-v1.0.0-universal-release.apk|") }.endsWith("|$expectedApkBackupSha")
        )
        assertTrue(
            "Restored SHA must match backup SHA-256:\n$finalLines",
            finalLines.single { it.startsWith("PureStream-v1.0.0-universal-release.apk.sha256|") }.endsWith("|$expectedShaBackupSha")
        )

        assertTrue("Verified rollback should report 回滚完成:\n${res.output}", res.output.contains("回滚完成"))
        assertFalse("Verified rollback must NOT report 回滚状态待人工核查:\n${res.output}", res.output.contains("回滚状态待人工核查"))
    }

    @Test
    fun `release replace-assets reports manual verification and preserves backups when DELETE reconciliation or post-rollback verification fails`() {
        // Exact Codex Round 6 Finding #4 Repro 3:
        // DELETE fails with lost response AND reconciliation query ALSO fails -> script preserves backup
        // directory and explicitly reports "回滚状态待人工核查" (NEVER prints false "回滚完成")!
        run {
            val env = createIsolatedRepo()
            git(env.repoDir, "tag", "-a", "v1.0.0", "-m", "Release v1.0.0")
            git(env.repoDir, "push", "origin", "v1.0.0")

            val assetsStateFile = File(env.repoDir.parentFile, "r6_repro3_reconcile_query_fail.txt").apply {
                writeText(
                    """
                    PureStream-v1.0.0-universal-release.apk|101|1001|2026-12-22T00:00:00Z|
                    PureStream-v1.0.0-universal-release.apk.sha256|102|1002|2026-12-22T00:00:00Z|
                    """.trimIndent() + "\n"
                )
            }

            val res = runLocalCiRelease(
                env,
                ghReleaseState = "exists",
                "v1.0.0",
                "--skip-tests",
                "--allow-debug-sign",
                "--replace-assets",
                extraEnv = mapOf(
                    "STUB_GH_RELEASE_ID" to "REL_201",
                    "STUB_GH_RELEASE_DB_ID" to "201",
                    "STUB_GH_ASSETS_STATE_FILE" to assetsStateFile.absolutePath,
                    "STUB_GH_DELETE_DROP_AFTER_SERVER_DELETE_ID" to "101",
                    // 3 pre-mutation release views succeed; 4th (rollback reconciliation) fails!
                    "STUB_GH_FAIL_RELEASE_VIEW_AFTER_COUNT" to "3"
                )
            )
            assertNotEquals(0, res.exitCode)
            assertTrue(
                "Output MUST explicitly report 回滚状态待人工核查:\n${res.output}",
                res.output.contains("回滚状态待人工核查")
            )
            assertFalse(
                "Output MUST NEVER claim false 回滚完成 when reconciliation failed:\n${res.output}",
                res.output.contains("回滚完成")
            )
            val backupRoot = File(env.repoDir, "dist/.release-backup")
            assertTrue("Backup directory must be preserved on disk", backupRoot.isDirectory)
            val backupFiles = backupRoot.walkTopDown().filter { it.isFile }.map { it.name }.toSet()
            assertTrue(
                "Both backed-up files must be preserved on disk: $backupFiles",
                backupFiles.containsAll(
                    listOf(
                        "PureStream-v1.0.0-universal-release.apk",
                        "PureStream-v1.0.0-universal-release.apk.sha256"
                    )
                )
            )
            assertTrue("Output should include exact backup path:\n${res.output}", res.output.contains("/dist/.release-backup/"))
        }

        // Subcase B: Reconciliation & restore succeed, then post-rollback final state verification query fails ->
        // MUST NOT print "回滚完成", MUST preserve backups and report "回滚状态待人工核查"!
        run {
            val env = createIsolatedRepo()
            git(env.repoDir, "tag", "-a", "v1.0.0", "-m", "Release v1.0.0")
            git(env.repoDir, "push", "origin", "v1.0.0")

            val assetsStateFile = File(env.repoDir.parentFile, "r6_repro3b_final_verify_fail.txt").apply {
                writeText(
                    """
                    PureStream-v1.0.0-universal-release.apk|101|1001|2026-12-22T00:00:00Z|
                    PureStream-v1.0.0-universal-release.apk.sha256|102|1002|2026-12-22T00:00:00Z|
                    """.trimIndent() + "\n"
                )
            }

            val res = runLocalCiRelease(
                env,
                ghReleaseState = "exists",
                "v1.0.0",
                "--skip-tests",
                "--allow-debug-sign",
                "--replace-assets",
                extraEnv = mapOf(
                    "STUB_GH_RELEASE_ID" to "REL_201",
                    "STUB_GH_RELEASE_DB_ID" to "201",
                    "STUB_GH_ASSETS_STATE_FILE" to assetsStateFile.absolutePath,
                    "STUB_GH_DELETE_DROP_AFTER_SERVER_DELETE_ID" to "101",
                    // 4th view (reconciliation) succeeds; 5th view (post-rollback verification) fails!
                    "STUB_GH_FAIL_RELEASE_VIEW_AFTER_COUNT" to "4"
                )
            )
            assertNotEquals(0, res.exitCode)
            assertTrue(
                "Output MUST report 回滚状态待人工核查 when post-rollback verification fails:\n${res.output}",
                res.output.contains("回滚状态待人工核查")
            )
            assertFalse(
                "Output MUST NOT print 回滚完成 when post-rollback verification failed:\n${res.output}",
                res.output.contains("回滚完成")
            )
            assertTrue("Backup directory must be preserved on disk", File(env.repoDir, "dist/.release-backup").isDirectory)
        }

        // Subcase C: Lost-response DELETE succeeded server-side AND concurrent publisher uploaded a DIFFERENT asset ID (888)
        // at the same filename -> rollback MUST NOT overwrite 888, MUST preserve backups and report "回滚状态待人工核查"!
        run {
            val env = createIsolatedRepo()
            git(env.repoDir, "tag", "-a", "v1.0.0", "-m", "Release v1.0.0")
            git(env.repoDir, "push", "origin", "v1.0.0")

            val assetsStateFile = File(env.repoDir.parentFile, "r6_repro3c_concurrent_occupies_after_drop.txt").apply {
                writeText(
                    """
                    PureStream-v1.0.0-universal-release.apk|101|1001|2026-12-22T00:00:00Z|
                    PureStream-v1.0.0-universal-release.apk.sha256|102|1002|2026-12-22T00:00:00Z|
                    """.trimIndent() + "\n"
                )
            }
            val occupyAfterDropHook = File(env.binDir, "occupy_888_after_drop.sh").apply {
                writeText(
                    """
                    #!/usr/bin/env bash
                    set -euo pipefail
                    printf 'PureStream-v1.0.0-universal-release.apk|888|9999|2026-12-22T00:09:00Z|\n' >> "${assetsStateFile.absolutePath}"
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
                    "STUB_GH_RELEASE_ID" to "REL_201",
                    "STUB_GH_RELEASE_DB_ID" to "201",
                    "STUB_GH_ASSETS_STATE_FILE" to assetsStateFile.absolutePath,
                    "STUB_GH_DELETE_DROP_AFTER_SERVER_DELETE_ID" to "101",
                    "STUB_GH_ON_DELETE_DROP_SCRIPT" to occupyAfterDropHook.absolutePath
                )
            )
            assertNotEquals(0, res.exitCode)
            val ghCalls = env.ghLog.readText()
            assertFalse("Rollback MUST NOT overwrite concurrent asset 888:\n$ghCalls", ghCalls.contains("/dist/.release-backup/"))
            assertTrue("Concurrent publisher asset 888 must remain intact", assetsStateFile.readText().contains("|888|"))
            assertTrue("Output MUST report 回滚状态待人工核查:\n${res.output}", res.output.contains("回滚状态待人工核查"))
            assertFalse("Output MUST NOT claim 回滚完成:\n${res.output}", res.output.contains("回滚完成"))
        }

        // Subcase D: First DELETE fails with transport error BEFORE reaching server (asset 101 still intact!) ->
        // reconciliation confirms 101 is still present (CONFIRMED_NOT_DELETED), skips unnecessary re-upload,
        // verifies final state, and reports verified 回滚完成!
        run {
            val env = createIsolatedRepo()
            git(env.repoDir, "tag", "-a", "v1.0.0", "-m", "Release v1.0.0")
            git(env.repoDir, "push", "origin", "v1.0.0")

            val assetsStateFile = File(env.repoDir.parentFile, "r6_repro3d_delete_intact.txt").apply {
                writeText(
                    """
                    PureStream-v1.0.0-universal-release.apk|101|1001|2026-12-22T00:00:00Z|
                    PureStream-v1.0.0-universal-release.apk.sha256|102|1002|2026-12-22T00:00:00Z|
                    """.trimIndent() + "\n"
                )
            }

            val res = runLocalCiRelease(
                env,
                ghReleaseState = "exists",
                "v1.0.0",
                "--skip-tests",
                "--allow-debug-sign",
                "--replace-assets",
                extraEnv = mapOf(
                    "STUB_GH_RELEASE_ID" to "REL_201",
                    "STUB_GH_RELEASE_DB_ID" to "201",
                    "STUB_GH_ASSETS_STATE_FILE" to assetsStateFile.absolutePath,
                    "STUB_GH_DELETE_FAIL_BEFORE_SERVER_DELETE_ID" to "101"
                )
            )
            assertNotEquals(0, res.exitCode)
            val ghCalls = env.ghLog.readText()
            assertFalse("Must NOT re-upload backup when reconciliation confirms asset 101 is still intact:\n$ghCalls", ghCalls.contains("api -X POST"))
            assertTrue("Asset 101 must remain intact", assetsStateFile.readText().contains("|101|"))
            assertTrue("Asset 102 must remain intact", assetsStateFile.readText().contains("|102|"))
            assertTrue("Reconciled intact state should report verified 回滚完成:\n${res.output}", res.output.contains("回滚完成"))
        }
    }

    @Test
    fun `release replace-assets reconciles lost-response self-created asset DELETE and restores both APK and SHA backups`() {
        // Exact Codex Round 7 Finding #4A Repro:
        // Existing Release 201 has APK (101) & SHA (102). Both pre-existing assets delete cleanly,
        // new APK uploads cleanly (CREATED_APK_ASSET_DB_ID=501), then SHA upload fails.
        // Rollback runs DELETE 501 which succeeds server-side then drops connection (non-zero exit).
        // Post-cleanup Release query sees 501 is gone and APK slot is free (0 assets) -> script MUST
        // reconcile removed_our_apk=true, restore BOTH APK and SHA backups to Release 201, verify
        // final hashes, and report verified 回滚完成!
        run {
            val env = createIsolatedRepo()
            git(env.repoDir, "tag", "-a", "v1.0.0", "-m", "Release v1.0.0")
            git(env.repoDir, "push", "origin", "v1.0.0")

            val assetsStateFile = File(env.repoDir.parentFile, "r7_4a_created_delete_drop.txt").apply {
                writeText(
                    """
                    PureStream-v1.0.0-universal-release.apk|101|1001|2026-12-22T00:00:00Z|
                    PureStream-v1.0.0-universal-release.apk.sha256|102|1002|2026-12-22T00:00:00Z|
                    """.trimIndent() + "\n"
                )
            }

            val res = runLocalCiRelease(
                env,
                ghReleaseState = "exists",
                "v1.0.0",
                "--skip-tests",
                "--allow-debug-sign",
                "--replace-assets",
                extraEnv = mapOf(
                    "STUB_GH_RELEASE_ID" to "REL_201",
                    "STUB_GH_RELEASE_DB_ID" to "201",
                    "STUB_GH_ASSETS_STATE_FILE" to assetsStateFile.absolutePath,
                    "STUB_GH_FAIL_SECOND_UPLOAD" to "true",
                    "STUB_GH_DELETE_DROP_AFTER_SERVER_DELETE_ID" to "501"
                )
            )
            assertNotEquals("Expected non-zero exit on SHA upload failure", 0, res.exitCode)

            val ghLines = env.ghLog.readLines().filter { it.isNotBlank() }
            assertTrue(
                "Rollback must attempt DELETE on self-created APK asset 501:\n${ghLines.joinToString("\n")}",
                ghLines.any { it.contains("api -X DELETE") && it.contains("releases/assets/501") }
            )
            assertTrue(
                "Rollback MUST reconcile lost-response DELETE 501 and restore APK backup to Release 201:\n${ghLines.joinToString("\n")}",
                ghLines.any {
                    it.contains("api -X POST") &&
                        it.contains("/dist/.release-backup/") &&
                        it.contains("/releases/201/assets?name=PureStream-v1.0.0-universal-release.apk")
                }
            )
            assertTrue(
                "Rollback MUST restore SHA backup to Release 201:\n${ghLines.joinToString("\n")}",
                ghLines.any {
                    it.contains("api -X POST") &&
                        it.contains("/dist/.release-backup/") &&
                        it.contains("/releases/201/assets?name=PureStream-v1.0.0-universal-release.apk.sha256")
                }
            )

            val finalLines = assetsStateFile.readLines().filter { it.isNotBlank() }
            assertEquals(
                setOf("PureStream-v1.0.0-universal-release.apk", "PureStream-v1.0.0-universal-release.apk.sha256"),
                finalLines.map { it.substringBefore('|') }.toSet()
            )
            assertFalse("Self-created orphan 501 must not remain:\n$finalLines", finalLines.any { it.contains("|501|") })
            val expectedApkBackupSha = java.security.MessageDigest.getInstance("SHA-256")
                .digest("OLD_BACKUP_PureStream-v1.0.0-universal-release.apk_ID_101\n".toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
            val expectedShaBackupSha = java.security.MessageDigest.getInstance("SHA-256")
                .digest("OLD_BACKUP_PureStream-v1.0.0-universal-release.apk.sha256_ID_102\n".toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
            assertTrue(
                "Restored APK must match original backup SHA-256 ($expectedApkBackupSha):\n$finalLines",
                finalLines.single { it.startsWith("PureStream-v1.0.0-universal-release.apk|") }.endsWith("|$expectedApkBackupSha")
            )
            assertTrue(
                "Restored SHA must match original backup SHA-256 ($expectedShaBackupSha):\n$finalLines",
                finalLines.single { it.startsWith("PureStream-v1.0.0-universal-release.apk.sha256|") }.endsWith("|$expectedShaBackupSha")
            )
            assertTrue("Reconciled rollback MUST report 回滚完成:\n${res.output}", res.output.contains("回滚完成"))
            assertFalse("Reconciled rollback must NOT report 待人工核查:\n${res.output}", res.output.contains("待人工核查"))
        }

        // Guardrail subcase 1: DELETE 501 fails BEFORE reaching server (501 is STILL present on Release 201) ->
        // MUST keep removed_our_apk=false, skip APK restore, preserve backups, and report 待人工核查!
        run {
            val env = createIsolatedRepo()
            git(env.repoDir, "tag", "-a", "v1.0.0", "-m", "Release v1.0.0")
            git(env.repoDir, "push", "origin", "v1.0.0")

            val assetsStateFile = File(env.repoDir.parentFile, "r7_4a_created_still_present.txt").apply {
                writeText(
                    """
                    PureStream-v1.0.0-universal-release.apk|101|1001|2026-12-22T00:00:00Z|
                    PureStream-v1.0.0-universal-release.apk.sha256|102|1002|2026-12-22T00:00:00Z|
                    """.trimIndent() + "\n"
                )
            }

            val res = runLocalCiRelease(
                env,
                ghReleaseState = "exists",
                "v1.0.0",
                "--skip-tests",
                "--allow-debug-sign",
                "--replace-assets",
                extraEnv = mapOf(
                    "STUB_GH_RELEASE_ID" to "REL_201",
                    "STUB_GH_RELEASE_DB_ID" to "201",
                    "STUB_GH_ASSETS_STATE_FILE" to assetsStateFile.absolutePath,
                    "STUB_GH_FAIL_SECOND_UPLOAD" to "true",
                    "STUB_GH_DELETE_FAIL_BEFORE_SERVER_DELETE_ID" to "501"
                )
            )
            assertNotEquals(0, res.exitCode)
            val ghLines = env.ghLog.readLines().filter { it.isNotBlank() }
            assertFalse(
                "Must NOT restore APK backup while self-created 501 is still present:\n${ghLines.joinToString("\n")}",
                ghLines.any {
                    it.contains("api -X POST") &&
                        it.contains("/dist/.release-backup/") &&
                        it.contains("/releases/201/assets?name=PureStream-v1.0.0-universal-release.apk") &&
                        !it.contains(".sha256")
                }
            )
            assertTrue("Output MUST report 待人工核查:\n${res.output}", res.output.contains("待人工核查"))
            assertFalse("Output MUST NEVER claim 回滚完成:\n${res.output}", res.output.contains("回滚完成"))
            assertTrue("Backup directory must be preserved on disk", File(env.repoDir, "dist/.release-backup").isDirectory)
        }

        // Guardrail subcase 2: DELETE 501 deletes 501 server-side then drops connection, while a concurrent
        // publisher occupies the APK slot with asset 888 -> MUST NOT overwrite 888 and MUST report 待人工核查!
        run {
            val env = createIsolatedRepo()
            git(env.repoDir, "tag", "-a", "v1.0.0", "-m", "Release v1.0.0")
            git(env.repoDir, "push", "origin", "v1.0.0")

            val assetsStateFile = File(env.repoDir.parentFile, "r7_4a_created_slot_occupied.txt").apply {
                writeText(
                    """
                    PureStream-v1.0.0-universal-release.apk|101|1001|2026-12-22T00:00:00Z|
                    PureStream-v1.0.0-universal-release.apk.sha256|102|1002|2026-12-22T00:00:00Z|
                    """.trimIndent() + "\n"
                )
            }
            val occupySlotAfter501DropHook = File(env.binDir, "occupy_apk_888_after_501_drop.sh").apply {
                writeText(
                    """
                    #!/usr/bin/env bash
                    set -euo pipefail
                    printf 'PureStream-v1.0.0-universal-release.apk|888|9999|2026-12-22T00:10:00Z|\n' >> "${assetsStateFile.absolutePath}"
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
                    "STUB_GH_RELEASE_ID" to "REL_201",
                    "STUB_GH_RELEASE_DB_ID" to "201",
                    "STUB_GH_ASSETS_STATE_FILE" to assetsStateFile.absolutePath,
                    "STUB_GH_FAIL_SECOND_UPLOAD" to "true",
                    "STUB_GH_DELETE_DROP_AFTER_SERVER_DELETE_ID" to "501",
                    "STUB_GH_ON_DELETE_DROP_SCRIPT" to occupySlotAfter501DropHook.absolutePath
                )
            )
            assertNotEquals(0, res.exitCode)
            val ghLines = env.ghLog.readLines().filter { it.isNotBlank() }
            assertFalse(
                "Must NOT restore APK backup over concurrent asset 888:\n${ghLines.joinToString("\n")}",
                ghLines.any {
                    it.contains("api -X POST") &&
                        it.contains("/dist/.release-backup/") &&
                        it.contains("/releases/201/assets?name=PureStream-v1.0.0-universal-release.apk") &&
                        !it.contains(".sha256")
                }
            )
            assertTrue("Concurrent asset 888 must stay intact", assetsStateFile.readText().contains("|888|"))
            assertTrue("Output MUST report 待人工核查:\n${res.output}", res.output.contains("待人工核查"))
            assertFalse("Output MUST NEVER claim 回滚完成:\n${res.output}", res.output.contains("回滚完成"))
        }
    }

    @Test
    fun `release replace-assets fails post-rollback verification when final digest is missing and by-ID download returns equal-length wrong bytes or fails`() {
        // Exact Codex Round 7 Finding #4B-bad Repro:
        // Final Release JSON returns BOTH expected asset IDs (501, 502) with matching sizes, OMITS digest
        // fields, and downloading expected asset ID 501 returns EQUAL-LENGTH WRONG BYTES.
        // Post-rollback verification MUST download by databaseId, detect SHA-256 mismatch, preserve backups,
        // and print 待人工核查 (NEVER 回滚完成)!
        run {
            val env = createIsolatedRepo()
            git(env.repoDir, "tag", "-a", "v1.0.0", "-m", "Release v1.0.0")
            git(env.repoDir, "push", "origin", "v1.0.0")

            val assetsStateFile = File(env.repoDir.parentFile, "r7_4b_bad_missing_digest_wrong_bytes.txt").apply {
                writeText(
                    """
                    PureStream-v1.0.0-universal-release.apk|101|1001|2026-12-22T00:00:00Z|
                    PureStream-v1.0.0-universal-release.apk.sha256|102|1002|2026-12-22T00:00:00Z|
                    """.trimIndent() + "\n"
                )
            }
            val overrideBytesDir = tempFolder.newFolder("r7_4b_bad_override_${System.nanoTime()}")
            val originalApkBackup = "OLD_BACKUP_PureStream-v1.0.0-universal-release.apk_ID_101\n"
            val corruptedEqualLenBytes = "XLD_BACKUP_PureStream-v1.0.0-universal-release.apk_ID_101\n"
            assertEquals("Corrupted bytes must have exact same length as original backup", originalApkBackup.length, corruptedEqualLenBytes.length)
            // Restored APK will be assigned asset ID 501 by the stub; serve equal-length wrong bytes on GET /assets/501!
            File(overrideBytesDir, "501").writeText(corruptedEqualLenBytes)

            val res = runLocalCiRelease(
                env,
                ghReleaseState = "exists",
                "v1.0.0",
                "--skip-tests",
                "--allow-debug-sign",
                "--replace-assets",
                extraEnv = mapOf(
                    "STUB_GH_RELEASE_ID" to "REL_201",
                    "STUB_GH_RELEASE_DB_ID" to "201",
                    "STUB_GH_ASSETS_STATE_FILE" to assetsStateFile.absolutePath,
                    "STUB_GH_FAIL_FIRST_UPLOAD" to "true",
                    "STUB_GH_OMIT_ASSET_DIGEST" to "true",
                    "STUB_GH_ASSET_BYTES_OVERRIDE_DIR" to overrideBytesDir.absolutePath
                )
            )
            assertNotEquals(0, res.exitCode)
            val ghLines = env.ghLog.readLines().filter { it.isNotBlank() }
            assertTrue(
                "Post-rollback verification MUST download asset 501 by ID when digest is missing:\n${ghLines.joinToString("\n")}",
                ghLines.any {
                    it.contains("api --hostname github.com -H Accept: application/octet-stream repos/test/stream/releases/assets/501")
                }
            )
            assertTrue("Output MUST report SHA-256 mismatch:\n${res.output}", res.output.contains("SHA-256"))
            assertTrue("Output MUST print 待人工核查:\n${res.output}", res.output.contains("待人工核查"))
            assertFalse("Output MUST NEVER print false 回滚完成:\n${res.output}", res.output.contains("回滚完成"))
            assertTrue("Backup directory must be preserved on disk", File(env.repoDir, "dist/.release-backup").isDirectory)
        }

        // Subcase: Final Release JSON omits digest AND by-ID download fails with HTTP 502 ->
        // MUST fail verification, preserve backups, and print 待人工核查 (NEVER 回滚完成)!
        run {
            val env = createIsolatedRepo()
            git(env.repoDir, "tag", "-a", "v1.0.0", "-m", "Release v1.0.0")
            git(env.repoDir, "push", "origin", "v1.0.0")

            val assetsStateFile = File(env.repoDir.parentFile, "r7_4b_bad_download_fail.txt").apply {
                writeText(
                    """
                    PureStream-v1.0.0-universal-release.apk|101|1001|2026-12-22T00:00:00Z|
                    PureStream-v1.0.0-universal-release.apk.sha256|102|1002|2026-12-22T00:00:00Z|
                    """.trimIndent() + "\n"
                )
            }

            val res = runLocalCiRelease(
                env,
                ghReleaseState = "exists",
                "v1.0.0",
                "--skip-tests",
                "--allow-debug-sign",
                "--replace-assets",
                extraEnv = mapOf(
                    "STUB_GH_RELEASE_ID" to "REL_201",
                    "STUB_GH_RELEASE_DB_ID" to "201",
                    "STUB_GH_ASSETS_STATE_FILE" to assetsStateFile.absolutePath,
                    "STUB_GH_FAIL_FIRST_UPLOAD" to "true",
                    "STUB_GH_OMIT_ASSET_DIGEST" to "true",
                    "STUB_GH_FAIL_DOWNLOAD_ASSET_ID" to "501"
                )
            )
            assertNotEquals(0, res.exitCode)
            assertTrue("Output MUST print 待人工核查 when verification download fails:\n${res.output}", res.output.contains("待人工核查"))
            assertFalse("Output MUST NEVER print 回滚完成 when verification download fails:\n${res.output}", res.output.contains("回滚完成"))
            assertTrue("Backup directory must be preserved on disk", File(env.repoDir, "dist/.release-backup").isDirectory)
        }
    }

    @Test
    fun `release replace-assets completes post-rollback verification via by-ID download when final digest is missing and bytes match backup`() {
        // Exact Codex Round 7 Finding #4B-good Repro:
        // Final Release JSON omits digest on BOTH restored assets (501 & 502), and downloading each
        // expected asset by databaseId returns the EXACT matching backup bytes -> script verifies
        // SHA-256 of both downloaded assets and reports verified 回滚完成!
        val env = createIsolatedRepo()
        git(env.repoDir, "tag", "-a", "v1.0.0", "-m", "Release v1.0.0")
        git(env.repoDir, "push", "origin", "v1.0.0")

        val assetsStateFile = File(env.repoDir.parentFile, "r7_4b_good_missing_digest_matching_bytes.txt").apply {
            writeText(
                """
                PureStream-v1.0.0-universal-release.apk|101|1001|2026-12-22T00:00:00Z|
                PureStream-v1.0.0-universal-release.apk.sha256|102|1002|2026-12-22T00:00:00Z|
                """.trimIndent() + "\n"
            )
        }

        val res = runLocalCiRelease(
            env,
            ghReleaseState = "exists",
            "v1.0.0",
            "--skip-tests",
            "--allow-debug-sign",
            "--replace-assets",
            extraEnv = mapOf(
                "STUB_GH_RELEASE_ID" to "REL_201",
                "STUB_GH_RELEASE_DB_ID" to "201",
                "STUB_GH_ASSETS_STATE_FILE" to assetsStateFile.absolutePath,
                "STUB_GH_FAIL_FIRST_UPLOAD" to "true",
                "STUB_GH_OMIT_ASSET_DIGEST" to "true"
            )
        )
        assertNotEquals(0, res.exitCode)

        val ghLines = env.ghLog.readLines().filter { it.isNotBlank() }
        assertTrue(
            "Expected by-ID verification download of restored APK asset 501:\n${ghLines.joinToString("\n")}",
            ghLines.any {
                it.contains("api --hostname github.com -H Accept: application/octet-stream repos/test/stream/releases/assets/501")
            }
        )
        assertTrue(
            "Expected by-ID verification download of restored SHA asset 502:\n${ghLines.joinToString("\n")}",
            ghLines.any {
                it.contains("api --hostname github.com -H Accept: application/octet-stream repos/test/stream/releases/assets/502")
            }
        )
        assertTrue("Verified by-ID download rollback MUST report 回滚完成:\n${res.output}", res.output.contains("回滚完成"))
        assertFalse("Verified rollback must NOT print 待人工核查:\n${res.output}", res.output.contains("待人工核查"))
    }

    @Test
    fun `release replace-assets fails final verification and preserves backups when APK is concurrently deleted before sha256 upload finishes`() {
        // Exact Codex Round 8 Finding #4A Repro:
        // Both pre-existing assets (101, 102) delete cleanly, new APK uploads cleanly (501), then a
        // concurrent actor deletes 501 BEFORE .sha256 finishes uploading (502). Both POSTs succeed
        // with HTTP 201 + numeric IDs, yet the Release is missing the APK!
        // Script MUST run post-upload final verification, detect missing APK, preserve BOTH local
        // backups, print 发版终态核查失败 / 待人工核查, NEVER print 本机发版完成, and exit non-zero!
        val env = createIsolatedRepo()
        git(env.repoDir, "tag", "-a", "v1.0.0", "-m", "Release v1.0.0")
        git(env.repoDir, "push", "origin", "v1.0.0")

        val assetsStateFile = File(env.repoDir.parentFile, "r8_4a_concurrent_apk_delete_before_sha.txt").apply {
            writeText(
                """
                PureStream-v1.0.0-universal-release.apk|101|1001|2026-12-22T00:00:00Z|
                PureStream-v1.0.0-universal-release.apk.sha256|102|1002|2026-12-22T00:00:00Z|
                """.trimIndent() + "\n"
            )
        }
        val deleteApkBeforeShaUploadHook = File(env.binDir, "delete_apk_501_before_sha_upload.sh").apply {
            writeText(
                """
                #!/usr/bin/env bash
                set -euo pipefail
                # args: <target_rel_id> <asset_name> <input_file>
                if [[ "${'$'}2" == *.sha256 ]]; then
                  awk -F'|' '$2 != "501"' "${assetsStateFile.absolutePath}" > "${assetsStateFile.absolutePath}.tmp" || true
                  mv "${assetsStateFile.absolutePath}.tmp" "${assetsStateFile.absolutePath}"
                fi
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
                "STUB_GH_RELEASE_ID" to "REL_201",
                "STUB_GH_RELEASE_DB_ID" to "201",
                "STUB_GH_ASSETS_STATE_FILE" to assetsStateFile.absolutePath,
                "STUB_GH_ON_UPLOAD_ATTEMPT_SCRIPT" to deleteApkBeforeShaUploadHook.absolutePath
            )
        )

        assertNotEquals("Expected non-zero exit when APK is missing after replace-assets upload", 0, res.exitCode)
        assertFalse(
            "Script MUST NEVER print 本机发版完成 when APK was deleted before final verification:\n${res.output}",
            res.output.contains("本机发版完成")
        )
        assertTrue(
            "Script MUST report 发版终态核查失败 / 待人工核查:\n${res.output}",
            res.output.contains("发版终态核查失败") && res.output.contains("待人工核查")
        )
        assertTrue(
            "Output MUST reference bound Release ID 201 for manual inspection:\n${res.output}",
            res.output.contains("201")
        )
        val backupRoot = File(env.repoDir, "dist/.release-backup")
        assertTrue("Backup directory MUST be preserved when final verification fails", backupRoot.isDirectory)
        val preservedBackups = backupRoot.walkTopDown().filter { it.isFile }.map { it.name }.toSet()
        assertTrue(
            "BOTH local backup files must be preserved on disk: $preservedBackups",
            preservedBackups.containsAll(
                listOf(
                    "PureStream-v1.0.0-universal-release.apk",
                    "PureStream-v1.0.0-universal-release.apk.sha256"
                )
            )
        )
    }

    @Test
    fun `release replace-assets verifies omitted digest via by-ID download plus post-download re-query and fails if APK disappears during verification`() {
        // Subcase A: Happy path when Release JSON omits digest on uploaded assets ->
        // downloads 501 & 502 by ID, hashes both, re-queries Release to confirm both slots still
        // hold 501 & 502, cleans up backups, prints 本机发版完成, and exits 0!
        run {
            val env = createIsolatedRepo()
            git(env.repoDir, "tag", "-a", "v1.0.0", "-m", "Release v1.0.0")
            git(env.repoDir, "push", "origin", "v1.0.0")

            val assetsStateFile = File(env.repoDir.parentFile, "r8_4a_omit_digest_happy.txt").apply {
                writeText(
                    """
                    PureStream-v1.0.0-universal-release.apk|101|1001|2026-12-22T00:00:00Z|
                    PureStream-v1.0.0-universal-release.apk.sha256|102|1002|2026-12-22T00:00:00Z|
                    """.trimIndent() + "\n"
                )
            }

            val res = runLocalCiRelease(
                env,
                ghReleaseState = "exists",
                "v1.0.0",
                "--skip-tests",
                "--allow-debug-sign",
                "--replace-assets",
                extraEnv = mapOf(
                    "STUB_GH_RELEASE_ID" to "REL_201",
                    "STUB_GH_RELEASE_DB_ID" to "201",
                    "STUB_GH_ASSETS_STATE_FILE" to assetsStateFile.absolutePath,
                    "STUB_GH_OMIT_ASSET_DIGEST" to "true"
                )
            )

            assertEquals("Expected omitted-digest replace-assets to succeed after by-ID download + re-query:\n${res.output}", 0, res.exitCode)
            assertTrue("Expected 本机发版完成 on verified replace-assets:\n${res.output}", res.output.contains("本机发版完成"))
            val ghLines = env.ghLog.readLines().filter { it.isNotBlank() }
            val dl501Idx = ghLines.indexOfFirst {
                it.contains("api --hostname github.com -H Accept: application/octet-stream repos/test/stream/releases/assets/501")
            }
            val dl502Idx = ghLines.indexOfFirst {
                it.contains("api --hostname github.com -H Accept: application/octet-stream repos/test/stream/releases/assets/502")
            }
            assertTrue("Expected by-ID verification download of uploaded APK 501:\n${ghLines.joinToString("\n")}", dl501Idx >= 0)
            assertTrue("Expected by-ID verification download of uploaded SHA 502:\n${ghLines.joinToString("\n")}", dl502Idx > dl501Idx)
            val postDlGraphqlIdx = ghLines.indexOfLast { it.startsWith("api graphql ") }
            assertTrue(
                "Expected post-download atomic GraphQL re-query AFTER downloading 502:\n${ghLines.joinToString("\n")}",
                postDlGraphqlIdx > dl502Idx
            )
            assertFalse("Backup dir should be removed only after final verification passes", File(env.repoDir, "dist/.release-backup").exists())
        }

        // Subcase B: Omitted digest on replace-success path, APK 501 passes by-ID download, then
        // concurrent actor deletes 501 WHILE SHA 502 is being downloaded -> post-download re-query
        // MUST fail, preserve backups, NEVER print 本机发版完成, and exit non-zero!
        run {
            val env = createIsolatedRepo()
            git(env.repoDir, "tag", "-a", "v1.0.0", "-m", "Release v1.0.0")
            git(env.repoDir, "push", "origin", "v1.0.0")

            val assetsStateFile = File(env.repoDir.parentFile, "r8_4a_delete_apk_during_sha_verify.txt").apply {
                writeText(
                    """
                    PureStream-v1.0.0-universal-release.apk|101|1001|2026-12-22T00:00:00Z|
                    PureStream-v1.0.0-universal-release.apk.sha256|102|1002|2026-12-22T00:00:00Z|
                    """.trimIndent() + "\n"
                )
            }
            val delete501During502DownloadHook = File(env.binDir, "delete_501_during_502_dl.sh").apply {
                writeText(
                    """
                    #!/usr/bin/env bash
                    set -euo pipefail
                    # args: <dl_name> <dl_id>
                    if [[ "${'$'}2" == "502" ]]; then
                      awk -F'|' '$2 != "501"' "${assetsStateFile.absolutePath}" > "${assetsStateFile.absolutePath}.tmp" || true
                      mv "${assetsStateFile.absolutePath}.tmp" "${assetsStateFile.absolutePath}"
                    fi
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
                    "STUB_GH_RELEASE_ID" to "REL_201",
                    "STUB_GH_RELEASE_DB_ID" to "201",
                    "STUB_GH_ASSETS_STATE_FILE" to assetsStateFile.absolutePath,
                    "STUB_GH_OMIT_ASSET_DIGEST" to "true",
                    "STUB_GH_ON_DOWNLOAD_SCRIPT" to delete501During502DownloadHook.absolutePath
                )
            )

            assertNotEquals("Expected failure when APK is deleted during by-ID verification download", 0, res.exitCode)
            assertFalse("Must NEVER print 本机发版完成 when APK disappeared during verification:\n${res.output}", res.output.contains("本机发版完成"))
            assertTrue(
                "Must report 发版终态核查失败 / 待人工核查:\n${res.output}",
                res.output.contains("发版终态核查失败") && res.output.contains("待人工核查")
            )
            val backupRoot = File(env.repoDir, "dist/.release-backup")
            assertTrue("Backup directory MUST be preserved when post-download verification fails", backupRoot.isDirectory)
            val preservedBackups = backupRoot.walkTopDown().filter { it.isFile }.map { it.name }.toSet()
            assertTrue(
                "Both backup files must remain preserved on disk: $preservedBackups",
                preservedBackups.containsAll(
                    listOf(
                        "PureStream-v1.0.0-universal-release.apk",
                        "PureStream-v1.0.0-universal-release.apk.sha256"
                    )
                )
            )
        }
    }

    @Test
    fun `release replace-assets rollback fails post-download re-query when restored APK is deleted while sha256 is being verified by ID`() {
        // Exact Codex Round 8 Finding #4B Repro:
        // Both backups are restored (501 for APK, 502 for SHA) with omitted digest.
        // verify_final_asset_slot downloads & hashes APK 501 (passes), then downloads & hashes SHA 502.
        // WHILE SHA 502 is being downloaded, a concurrent actor deletes APK 501!
        // Post-download re-query MUST detect missing APK 501, NEVER print 回滚完成, print
        // 警告：回滚状态待人工核查！, and preserve local backups!
        val env = createIsolatedRepo()
        git(env.repoDir, "tag", "-a", "v1.0.0", "-m", "Release v1.0.0")
        git(env.repoDir, "push", "origin", "v1.0.0")

        val assetsStateFile = File(env.repoDir.parentFile, "r8_4b_rollback_apk_deleted_during_sha_dl.txt").apply {
            writeText(
                """
                PureStream-v1.0.0-universal-release.apk|101|1001|2026-12-22T00:00:00Z|
                PureStream-v1.0.0-universal-release.apk.sha256|102|1002|2026-12-22T00:00:00Z|
                """.trimIndent() + "\n"
            )
        }
        val delete501During502DownloadHook = File(env.binDir, "rollback_delete_501_during_502_dl.sh").apply {
            writeText(
                """
                #!/usr/bin/env bash
                set -euo pipefail
                # args: <dl_name> <dl_id>
                if [[ "${'$'}2" == "502" ]]; then
                  awk -F'|' '$2 != "501"' "${assetsStateFile.absolutePath}" > "${assetsStateFile.absolutePath}.tmp" || true
                  mv "${assetsStateFile.absolutePath}.tmp" "${assetsStateFile.absolutePath}"
                fi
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
                "STUB_GH_RELEASE_ID" to "REL_201",
                "STUB_GH_RELEASE_DB_ID" to "201",
                "STUB_GH_ASSETS_STATE_FILE" to assetsStateFile.absolutePath,
                "STUB_GH_FAIL_FIRST_UPLOAD" to "true",
                "STUB_GH_OMIT_ASSET_DIGEST" to "true",
                "STUB_GH_ON_DOWNLOAD_SCRIPT" to delete501During502DownloadHook.absolutePath
            )
        )

        assertNotEquals(0, res.exitCode)
        val ghLines = env.ghLog.readLines().filter { it.isNotBlank() }
        val dl501Idx = ghLines.indexOfFirst {
            it.contains("api --hostname github.com -H Accept: application/octet-stream repos/test/stream/releases/assets/501")
        }
        val dl502Idx = ghLines.indexOfFirst {
            it.contains("api --hostname github.com -H Accept: application/octet-stream repos/test/stream/releases/assets/502")
        }
        val postDlViewIdx = ghLines.indexOfLast { it.startsWith("release view ") && !it.contains("--json url") }
        assertTrue("Expected by-ID download of restored APK 501:\n${ghLines.joinToString("\n")}", dl501Idx >= 0)
        assertTrue("Expected by-ID download of restored SHA 502:\n${ghLines.joinToString("\n")}", dl502Idx > dl501Idx)
        assertTrue(
            "Expected post-download rollback Release re-query AFTER downloading 502:\n${ghLines.joinToString("\n")}",
            postDlViewIdx > dl502Idx
        )
        assertFalse(
            "Rollback MUST NEVER claim 回滚完成 when APK 501 disappeared during SHA 502 verification:\n${res.output}",
            res.output.contains("回滚完成")
        )
        assertTrue(
            "Rollback MUST print 警告：回滚状态待人工核查！:\n${res.output}",
            res.output.contains("警告：回滚状态待人工核查！")
        )
        val backupRoot = File(env.repoDir, "dist/.release-backup")
        assertTrue("Backup directory MUST be preserved on disk", backupRoot.isDirectory)
        val preservedBackups = backupRoot.walkTopDown().filter { it.isFile }.map { it.name }.toSet()
        assertTrue(
            "Both backup files must remain preserved on disk: $preservedBackups",
            preservedBackups.containsAll(
                listOf(
                    "PureStream-v1.0.0-universal-release.apk",
                    "PureStream-v1.0.0-universal-release.apk.sha256"
                )
            )
        )
    }

    @Test
    fun `release replace-assets fails final verification and preserves backups when remote tag drifts during upload or verification`() {
        // Exact Codex Round 9 Finding #4A Repro:
        // Subcase A: During the first asset POST in --replace-assets mode, the bare origin remote
        // tag v1.0.0 moves from commitA (BUILD_COMMIT) to commitB while the Release ID (201), both
        // uploaded asset IDs (501, 502), and both SHA-256 digests stay completely valid.
        // Script MUST catch the drifted remote tag BEFORE deleting backups, exit non-zero, NEVER
        // print 本机发版完成, preserve BOTH backups on disk, and print manual verification warning!
        run {
            val env = createIsolatedRepo()
            git(env.repoDir, "tag", "-a", "v1.0.0", "-m", "Release v1.0.0")
            git(env.repoDir, "push", "origin", "v1.0.0")

            val sideClone = tempFolder.newFolder("r9_4a_upload_drift_side_${System.nanoTime()}")
            git(sideClone, "clone", env.bareOriginDir.absolutePath, ".")
            git(sideClone, "config", "user.name", "Other Maintainer")
            git(sideClone, "config", "user.email", "other@purestream.local")
            File(sideClone, "drifted.txt").writeText("concurrent commit B\n")
            git(sideClone, "add", "drifted.txt")
            git(sideClone, "commit", "-m", "Commit B on side clone")
            val commitB = git(sideClone, "rev-parse", "HEAD")
            git(sideClone, "push", "origin", "HEAD:refs/heads/side-drift")

            val assetsStateFile = File(env.repoDir.parentFile, "r9_4a_tag_drift_during_upload.txt").apply {
                writeText(
                    """
                    PureStream-v1.0.0-universal-release.apk|101|1001|2026-12-22T00:00:00Z|
                    PureStream-v1.0.0-universal-release.apk.sha256|102|1002|2026-12-22T00:00:00Z|
                    """.trimIndent() + "\n"
                )
            }
            val driftTagOnFirstPostHook = File(env.binDir, "drift_tag_on_first_post.sh").apply {
                writeText(
                    """
                    #!/usr/bin/env bash
                    set -euo pipefail
                    # args: <target_rel_id> <asset_name> <input_file>
                    if [[ "${'$'}2" == *.apk ]]; then
                      git --git-dir="${env.bareOriginDir.absolutePath}" update-ref refs/tags/v1.0.0 "$commitB"
                    fi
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
                    "STUB_GH_RELEASE_ID" to "REL_201",
                    "STUB_GH_RELEASE_DB_ID" to "201",
                    "STUB_GH_ASSETS_STATE_FILE" to assetsStateFile.absolutePath,
                    "STUB_GH_ON_UPLOAD_ATTEMPT_SCRIPT" to driftTagOnFirstPostHook.absolutePath
                )
            )

            assertNotEquals("Expected non-zero exit when remote tag drifts during upload", 0, res.exitCode)
            assertFalse(
                "Script MUST NEVER print 本机发版完成 when remote tag drifted during upload:\n${res.output}",
                res.output.contains("本机发版完成")
            )
            assertTrue(
                "Output MUST report 发版终态标签核查 with drifted commit SHA:\n${res.output}",
                res.output.contains("发版终态标签核查") && res.output.contains(commitB)
            )
            assertTrue(
                "Output MUST report 发版终态核查失败 / 待人工核查:\n${res.output}",
                res.output.contains("发版终态核查失败") && res.output.contains("待人工核查")
            )
            val backupRoot = File(env.repoDir, "dist/.release-backup")
            assertTrue("Backup directory MUST be preserved when remote tag drifted", backupRoot.isDirectory)
            val preservedBackups = backupRoot.walkTopDown().filter { it.isFile }.map { it.name }.toSet()
            assertTrue(
                "BOTH local backup files must be preserved on disk: $preservedBackups",
                preservedBackups.containsAll(
                    listOf(
                        "PureStream-v1.0.0-universal-release.apk",
                        "PureStream-v1.0.0-universal-release.apk.sha256"
                    )
                )
            )
        }

        // Subcase B: Omitted digest path -> tag drifts DURING by-ID verification download of
        // asset 502; the final tag check AFTER post-download Release re-query MUST still catch it!
        run {
            val env = createIsolatedRepo()
            git(env.repoDir, "tag", "-a", "v1.0.0", "-m", "Release v1.0.0")
            git(env.repoDir, "push", "origin", "v1.0.0")

            val sideClone = tempFolder.newFolder("r9_4a_dl_drift_side_${System.nanoTime()}")
            git(sideClone, "clone", env.bareOriginDir.absolutePath, ".")
            git(sideClone, "config", "user.name", "Other Maintainer")
            git(sideClone, "config", "user.email", "other@purestream.local")
            File(sideClone, "drifted_dl.txt").writeText("concurrent commit B during download\n")
            git(sideClone, "add", "drifted_dl.txt")
            git(sideClone, "commit", "-m", "Commit B during verify download")
            val commitB = git(sideClone, "rev-parse", "HEAD")
            git(sideClone, "push", "origin", "HEAD:refs/heads/side-drift-dl")

            val assetsStateFile = File(env.repoDir.parentFile, "r9_4a_tag_drift_during_dl.txt").apply {
                writeText(
                    """
                    PureStream-v1.0.0-universal-release.apk|101|1001|2026-12-22T00:00:00Z|
                    PureStream-v1.0.0-universal-release.apk.sha256|102|1002|2026-12-22T00:00:00Z|
                    """.trimIndent() + "\n"
                )
            }
            val driftTagDuring502DownloadHook = File(env.binDir, "drift_tag_during_502_dl.sh").apply {
                writeText(
                    """
                    #!/usr/bin/env bash
                    set -euo pipefail
                    # args: <dl_name> <dl_id>
                    if [[ "${'$'}2" == "502" ]]; then
                      git --git-dir="${env.bareOriginDir.absolutePath}" update-ref refs/tags/v1.0.0 "$commitB"
                    fi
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
                    "STUB_GH_RELEASE_ID" to "REL_201",
                    "STUB_GH_RELEASE_DB_ID" to "201",
                    "STUB_GH_ASSETS_STATE_FILE" to assetsStateFile.absolutePath,
                    "STUB_GH_OMIT_ASSET_DIGEST" to "true",
                    "STUB_GH_ON_DOWNLOAD_SCRIPT" to driftTagDuring502DownloadHook.absolutePath
                )
            )

            assertNotEquals("Expected non-zero exit when remote tag drifts during by-ID verification", 0, res.exitCode)
            assertFalse(
                "Script MUST NEVER print 本机发版完成 when remote tag drifted during verification:\n${res.output}",
                res.output.contains("本机发版完成")
            )
            assertTrue(
                "Output MUST report 发版终态标签核查 + 发版终态核查失败:\n${res.output}",
                res.output.contains("发版终态标签核查") &&
                    res.output.contains(commitB) &&
                    res.output.contains("发版终态核查失败")
            )
            val backupRoot = File(env.repoDir, "dist/.release-backup")
            assertTrue("Backup directory MUST be preserved when remote tag drifted during download verify", backupRoot.isDirectory)
            val preservedBackups = backupRoot.walkTopDown().filter { it.isFile }.map { it.name }.toSet()
            assertTrue(
                "BOTH local backup files must be preserved on disk: $preservedBackups",
                preservedBackups.containsAll(
                    listOf(
                        "PureStream-v1.0.0-universal-release.apk",
                        "PureStream-v1.0.0-universal-release.apk.sha256"
                    )
                )
            )
        }
    }

    @Test
    fun `release replace-assets extracts Release URL from final verified JSON without extra post-cleanup query and fails preserving backups on 404 or missing URL`() {
        // Exact Codex Round 9 Finding #4B Repro (replace-assets path):
        // Subcase A: Happy path with STUB_GH_FAIL_URL_VIEW=true proves NO separate unverified
        // `gh release view --json url` call is ever issued after backup deletion, and the URL from
        // the final identity-bound verified Release JSON is printed on completion!
        run {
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
                extraEnv = mapOf(
                    "STUB_GH_RELEASE_ID" to "REL_201",
                    "STUB_GH_RELEASE_DB_ID" to "201",
                    "STUB_GH_FAIL_URL_VIEW" to "true"
                )
            )

            assertEquals(
                "replace-assets must succeed using URL from final verified Release JSON without calling --json url:\n${res.output}",
                0,
                res.exitCode
            )
            assertTrue(
                "Expected verified Release URL in completion line:\n${res.output}",
                res.output.contains("==> 本机发版完成：https://github.com/test/stream/releases/tag/v1.0.0")
            )
            val ghLines = env.ghLog.readLines().filter { it.isNotBlank() }
            assertTrue(
                "replace-assets must NEVER invoke separate unverified `release view --json url`:\n${ghLines.joinToString("\n")}",
                ghLines.none { it.contains("--json url") }
            )
            assertFalse("Backup dir should be deleted after verified success", File(env.repoDir, "dist/.release-backup").exists())
        }

        // Subcase B: Final verified Release view returns HTTP 404 -> MUST exit non-zero, preserve
        // BOTH backups on disk, report 发版终态核查失败 / 待人工核查, and NEVER print 本机发版完成!
        run {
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
                extraEnv = mapOf(
                    "STUB_GH_RELEASE_ID" to "REL_201",
                    "STUB_GH_RELEASE_DB_ID" to "201",
                    "STUB_GH_FAIL_GRAPHQL_CODE" to "404"
                )
            )

            assertNotEquals("Expected non-zero exit when final verified Release view returns HTTP 404", 0, res.exitCode)
            assertFalse(
                "Script MUST NEVER print 本机发版完成 when final verified Release view returns 404:\n${res.output}",
                res.output.contains("本机发版完成")
            )
            assertTrue(
                "Output MUST include HTTP 404 and 发版终态核查失败 / 待人工核查:\n${res.output}",
                res.output.contains("HTTP 404") &&
                    res.output.contains("发版终态核查失败") &&
                    res.output.contains("待人工核查")
            )
            val backupRoot = File(env.repoDir, "dist/.release-backup")
            assertTrue("Backup directory MUST be preserved when final verified Release view fails with 404", backupRoot.isDirectory)
            val preservedBackups = backupRoot.walkTopDown().filter { it.isFile }.map { it.name }.toSet()
            assertTrue(
                "BOTH local backup files must be preserved on disk: $preservedBackups",
                preservedBackups.containsAll(
                    listOf(
                        "PureStream-v1.0.0-universal-release.apk",
                        "PureStream-v1.0.0-universal-release.apk.sha256"
                    )
                )
            )
        }

        // Subcase C: Final verified Release JSON omits `url` -> MUST exit non-zero, preserve BOTH
        // backups, and NEVER print 本机发版完成 with an empty URL!
        run {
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
                extraEnv = mapOf(
                    "STUB_GH_RELEASE_ID" to "REL_201",
                    "STUB_GH_RELEASE_DB_ID" to "201",
                    "STUB_GH_OMIT_RELEASE_URL" to "true"
                )
            )

            assertNotEquals("Expected non-zero exit when final verified Release JSON lacks url", 0, res.exitCode)
            assertFalse(
                "Script MUST NEVER print 本机发版完成 when Release URL is missing:\n${res.output}",
                res.output.contains("本机发版完成")
            )
            assertTrue(
                "Output MUST report missing Release URL and 发版终态核查失败:\n${res.output}",
                res.output.contains("Release URL") && res.output.contains("发版终态核查失败")
            )
            val backupRoot = File(env.repoDir, "dist/.release-backup")
            assertTrue("Backup directory MUST be preserved when Release URL is missing", backupRoot.isDirectory)
            val preservedBackups = backupRoot.walkTopDown().filter { it.isFile }.map { it.name }.toSet()
            assertTrue(
                "BOTH local backup files must be preserved on disk: $preservedBackups",
                preservedBackups.containsAll(
                    listOf(
                        "PureStream-v1.0.0-universal-release.apk",
                        "PureStream-v1.0.0-universal-release.apk.sha256"
                    )
                )
            )
        }
    }

    @Test
    fun `release fresh create fails and never reports completion when post-create Release view returns 404 or missing URL`() {
        // Subcase A: post-create verified `gh release view` returns HTTP 404 -> MUST
        // exit non-zero and NEVER print 本机发版完成!
        run {
            val env = createIsolatedRepo()
            val res = runLocalCiRelease(
                env,
                ghReleaseState = "missing",
                "v1.0.0",
                "--skip-tests",
                "--allow-debug-sign",
                "--publish",
                "--confirm-exclusive-writer",
                extraEnv = mapOf(
                    "STUB_GH_FAIL_GRAPHQL_CODE" to "404"
                )
            )

            assertNotEquals("Expected non-zero exit when post-create Release view returns 404", 0, res.exitCode)
            assertFalse(
                "Fresh release MUST NEVER print 本机发版完成 when post-create Release view returns 404:\n${res.output}",
                res.output.contains("本机发版完成")
            )
            assertTrue(
                "Output MUST report HTTP 404 and final verification failure:\n${res.output}",
                res.output.contains("HTTP 404") && res.output.contains("终态核查")
            )
            val ghLines = env.ghLog.readLines().filter { it.isNotBlank() }
            assertTrue(
                "Fresh release must NOT use unverified `--json url` view:\n${ghLines.joinToString("\n")}",
                ghLines.none { it.contains("--json url") }
            )
        }

        // Subcase B: post-create verified `gh release view` omits URL ->
        // MUST exit non-zero and NEVER print 本机发版完成 with an empty URL!
        run {
            val env = createIsolatedRepo()
            val res = runLocalCiRelease(
                env,
                ghReleaseState = "missing",
                "v1.0.0",
                "--skip-tests",
                "--allow-debug-sign",
                "--publish",
                "--confirm-exclusive-writer",
                extraEnv = mapOf("STUB_GH_OMIT_RELEASE_URL" to "true")
            )

            assertNotEquals("Expected non-zero exit when post-create Release view omits URL", 0, res.exitCode)
            assertFalse(
                "Fresh release MUST NEVER print 本机发版完成 when post-create Release URL is missing:\n${res.output}",
                res.output.contains("本机发版完成")
            )
            assertTrue(
                "Output MUST report missing valid Release URL:\n${res.output}",
                res.output.contains("未获取到有效 Release URL")
            )
        }
    }

    @Test
    fun `release replace-assets fails post-tag recheck and preserves backups when APK or Release is deleted during final git ls-remote`() {
        val realGit = runExec(tempFolder.root, listOf("which", "git")).output.trim().ifBlank { "/usr/bin/git" }

        // Exact Codex Round 10 Finding #4A Repro — Subcase 1:
        // Step 1 final Release view sees valid APK (501) and .sha256 (502).
        // THEN DURING Step 2's `git ls-remote` inside `verify_release_tag_integrity`, a concurrent
        // actor deletes APK 501 while remote tag v1.0.0 stays on BUILD_COMMIT!
        // Step 3 unconditional post-tag identity-bound recheck MUST catch missing APK 501,
        // exit non-zero, NEVER print 本机发版完成, preserve BOTH backups, and warn for manual check!
        run {
            val env = createIsolatedRepo()
            git(env.repoDir, "tag", "-a", "v1.0.0", "-m", "Release v1.0.0")
            git(env.repoDir, "push", "origin", "v1.0.0")

            val assetsStateFile = File(env.repoDir.parentFile, "r10_4a_delete_apk_during_ls_remote.txt").apply {
                writeText(
                    """
                    PureStream-v1.0.0-universal-release.apk|101|1001|2026-12-22T00:00:00Z|
                    PureStream-v1.0.0-universal-release.apk.sha256|102|1002|2026-12-22T00:00:00Z|
                    """.trimIndent() + "\n"
                )
            }
            val markerFile = File(env.repoDir.parentFile, "r10_4a_deleted_apk_once.marker")
            val gitInterceptDir = tempFolder.newFolder("r10_4a_git_del_apk_${System.nanoTime()}")
            File(gitInterceptDir, "git").apply {
                writeText(
                    """
                    #!/usr/bin/env bash
                    set -euo pipefail
                    if [[ "${'$'}{1:-}" == "ls-remote" && ! -f "${markerFile.absolutePath}" && -f "${env.ghLog.absolutePath}" ]] && \
                       grep -Fq "api -X POST" "${env.ghLog.absolutePath}"; then
                      touch "${markerFile.absolutePath}"
                      awk -F'|' '$2 != "501"' "${assetsStateFile.absolutePath}" > "${assetsStateFile.absolutePath}.tmp" || true
                      mv "${assetsStateFile.absolutePath}.tmp" "${assetsStateFile.absolutePath}"
                    fi
                    exec "$realGit" "$@"
                    """.trimIndent()
                )
                setExecutable(true)
            }

            val currentPath = System.getenv("PATH").orEmpty()
            val res = runLocalCiRelease(
                env,
                ghReleaseState = "exists",
                "v1.0.0",
                "--skip-tests",
                "--allow-debug-sign",
                "--replace-assets",
                extraEnv = mapOf(
                    "PATH" to "${gitInterceptDir.absolutePath}:${env.binDir.absolutePath}:$currentPath",
                    "STUB_GH_RELEASE_ID" to "REL_201",
                    "STUB_GH_RELEASE_DB_ID" to "201",
                    "STUB_GH_ASSETS_STATE_FILE" to assetsStateFile.absolutePath
                )
            )

            assertTrue("Expected final git ls-remote hook to have fired", markerFile.isFile)
            assertNotEquals("Expected non-zero exit when APK 501 is deleted during final git ls-remote", 0, res.exitCode)
            assertFalse(
                "Script MUST NEVER print 本机发版完成 when APK disappeared during final git ls-remote:\n${res.output}",
                res.output.contains("本机发版完成")
            )
            assertTrue(
                "Output MUST report 发版终态联合复核 + 发版终态核查失败 + 待人工核查:\n${res.output}",
                res.output.contains("发版终态联合复核") &&
                    res.output.contains("发版终态核查失败") &&
                    res.output.contains("待人工核查")
            )
            val backupRoot = File(env.repoDir, "dist/.release-backup")
            assertTrue("Backup directory MUST be preserved on disk", backupRoot.isDirectory)
            val preservedBackups = backupRoot.walkTopDown().filter { it.isFile }.map { it.name }.toSet()
            assertTrue(
                "BOTH local backup files must be preserved on disk: $preservedBackups",
                preservedBackups.containsAll(
                    listOf(
                        "PureStream-v1.0.0-universal-release.apk",
                        "PureStream-v1.0.0-universal-release.apk.sha256"
                    )
                )
            )
        }

        // Exact Codex Round 10 Finding #4A Repro — Subcase 2:
        // DURING Step 2's `git ls-remote`, the ENTIRE Release is deleted (404) while remote tag
        // v1.0.0 stays on BUILD_COMMIT -> Step 3 post-tag recheck MUST fail, preserve BOTH backups,
        // NEVER print 本机发版完成, and warn for manual verification!
        run {
            val env = createIsolatedRepo()
            git(env.repoDir, "tag", "-a", "v1.0.0", "-m", "Release v1.0.0")
            git(env.repoDir, "push", "origin", "v1.0.0")

            val releaseStateFile = File(env.repoDir.parentFile, "r10_4a_release_state.txt").apply {
                writeText("exists\n")
            }
            val assetsStateFile = File(env.repoDir.parentFile, "r10_4a_delete_release_during_ls_remote.txt").apply {
                writeText(
                    """
                    PureStream-v1.0.0-universal-release.apk|101|1001|2026-12-22T00:00:00Z|
                    PureStream-v1.0.0-universal-release.apk.sha256|102|1002|2026-12-22T00:00:00Z|
                    """.trimIndent() + "\n"
                )
            }
            val markerFile = File(env.repoDir.parentFile, "r10_4a_deleted_release_once.marker")
            val gitInterceptDir = tempFolder.newFolder("r10_4a_git_del_rel_${System.nanoTime()}")
            File(gitInterceptDir, "git").apply {
                writeText(
                    """
                    #!/usr/bin/env bash
                    set -euo pipefail
                    if [[ "${'$'}{1:-}" == "ls-remote" && ! -f "${markerFile.absolutePath}" && -f "${env.ghLog.absolutePath}" ]] && \
                       grep -Fq "api -X POST" "${env.ghLog.absolutePath}"; then
                      touch "${markerFile.absolutePath}"
                      printf 'missing\n' > "${releaseStateFile.absolutePath}"
                    fi
                    exec "$realGit" "$@"
                    """.trimIndent()
                )
                setExecutable(true)
            }

            val currentPath = System.getenv("PATH").orEmpty()
            val res = runLocalCiRelease(
                env,
                ghReleaseState = "exists",
                "v1.0.0",
                "--skip-tests",
                "--allow-debug-sign",
                "--replace-assets",
                extraEnv = mapOf(
                    "PATH" to "${gitInterceptDir.absolutePath}:${env.binDir.absolutePath}:$currentPath",
                    "STUB_GH_RELEASE_ID" to "REL_201",
                    "STUB_GH_RELEASE_DB_ID" to "201",
                    "STUB_GH_RELEASE_STATE_FILE" to releaseStateFile.absolutePath,
                    "STUB_GH_ASSETS_STATE_FILE" to assetsStateFile.absolutePath
                )
            )

            assertTrue("Expected final git ls-remote hook to have fired", markerFile.isFile)
            assertNotEquals("Expected non-zero exit when Release is deleted during final git ls-remote", 0, res.exitCode)
            assertFalse(
                "Script MUST NEVER print 本机发版完成 when Release was deleted during final git ls-remote:\n${res.output}",
                res.output.contains("本机发版完成")
            )
            assertTrue(
                "Output MUST report 发版终态联合复核 + 发版终态核查失败 + 待人工核查:\n${res.output}",
                res.output.contains("发版终态联合复核") &&
                    res.output.contains("发版终态核查失败") &&
                    res.output.contains("待人工核查")
            )
            val backupRoot = File(env.repoDir, "dist/.release-backup")
            assertTrue("Backup directory MUST be preserved when Release was deleted during ls-remote", backupRoot.isDirectory)
            val preservedBackups = backupRoot.walkTopDown().filter { it.isFile }.map { it.name }.toSet()
            assertTrue(
                "BOTH local backup files must be preserved on disk: $preservedBackups",
                preservedBackups.containsAll(
                    listOf(
                        "PureStream-v1.0.0-universal-release.apk",
                        "PureStream-v1.0.0-universal-release.apk.sha256"
                    )
                )
            )
        }
    }

    @Test
    fun `release fresh create verifies assets and digests and fails when replaced by empty Release on same tag or swapped during verification`() {
        // Exact Codex Round 10 Finding #4B Repro — Subcase 1:
        // `gh release create` succeeds creating Release 100 with APK + .sha256.
        // Immediately after create (before final view runs), Release 100 is deleted and an EMPTY
        // Release 333 is created on the same tag (same URL!).
        // Script MUST verify Release assets & digests, fail non-zero, and NEVER print 本机发版完成!
        run {
            val env = createIsolatedRepo()
            val metaFile = File(env.repoDir.parentFile, "r10_4b_meta.txt").apply {
                writeText("REL_100|100\n")
            }
            val assetsStateFile = File(env.repoDir.parentFile, "r10_4b_assets.txt")
            val swapToEmptyRelease333Hook = File(env.binDir, "swap_to_empty_333_on_create.sh").apply {
                writeText(
                    """
                    #!/usr/bin/env bash
                    set -euo pipefail
                    # args: <tag> <state_file>
                    printf 'REL_333|333\n' > "${metaFile.absolutePath}"
                    : > "${'$'}2"
                    """.trimIndent()
                )
                setExecutable(true)
            }

            val res = runLocalCiRelease(
                env,
                ghReleaseState = "missing",
                "v1.0.0",
                "--skip-tests",
                "--allow-debug-sign",
                "--publish",
                "--confirm-exclusive-writer",
                extraEnv = mapOf(
                    "STUB_GH_RELEASE_META_FILE" to metaFile.absolutePath,
                    "STUB_GH_ASSETS_STATE_FILE" to assetsStateFile.absolutePath,
                    "STUB_GH_ON_GRAPHQL_SCRIPT" to swapToEmptyRelease333Hook.absolutePath
                )
            )

            assertNotEquals("Expected non-zero exit when created Release 100 is replaced by empty Release 333", 0, res.exitCode)
            assertFalse(
                "Fresh release MUST NEVER print 本机发版完成 when Release 333 replaced Release 100:\n${res.output}",
                res.output.contains("本机发版完成")
            )
            assertTrue(
                "Output MUST report Release identity swap (100 -> 333) in final verification:\n${res.output}",
                res.output.contains("333") &&
                    res.output.contains("100") &&
                    res.output.contains("终态核查")
            )
            val ghLines = env.ghLog.readLines().filter { it.isNotBlank() }
            assertTrue(
                "Fresh release must NOT use bare `--json url` view:\n${ghLines.joinToString("\n")}",
                ghLines.none { it.contains("--json url") }
            )
        }

        // Subcase 2: Fresh `release create` happy path WITH `digest` returned in Release JSON ->
        // verifies Release identity, both assets & digests, prints verified URL, exits 0!
        run {
            val env = createIsolatedRepo()
            val res = runLocalCiRelease(
                env,
                ghReleaseState = "missing",
                "v1.0.0",
                "--skip-tests",
                "--allow-debug-sign",
                "--publish",
                "--confirm-exclusive-writer",
                extraEnv = mapOf(
                    "STUB_GH_FAIL_URL_VIEW" to "true"
                )
            )

            assertEquals("Expected fresh release with digests to succeed:\n${res.output}", 0, res.exitCode)
            assertTrue(
                "Expected verified Release URL in completion line:\n${res.output}",
                res.output.contains("==> 本机发版完成：https://github.com/test/stream/releases/tag/v1.0.0")
            )
            val ghLines = env.ghLog.readLines().filter { it.isNotBlank() }
            assertTrue(
                "Fresh release must NOT invoke separate `--json url` view:\n${ghLines.joinToString("\n")}",
                ghLines.none { it.contains("--json url") }
            )
            assertFalse(
                "When valid digests are present, no by-ID download should be needed:\n${ghLines.joinToString("\n")}",
                ghLines.any { it.contains("releases/assets/") }
            )
        }

        // Subcase 3: Fresh `release create` happy path with OMITTED `digest` ->
        // resolves repo via `repoFromUrls`, downloads exact assets 501 & 502 by ID, hashes both,
        // runs post-download Release re-query confirming same identity & slots, prints 本机发版完成, exits 0!
        run {
            val env = createIsolatedRepo()
            val res = runLocalCiRelease(
                env,
                ghReleaseState = "missing",
                "v1.0.0",
                "--skip-tests",
                "--allow-debug-sign",
                "--publish",
                "--confirm-exclusive-writer",
                extraEnv = mapOf(
                    "STUB_GH_OMIT_ASSET_DIGEST" to "true",
                    "STUB_GH_FAIL_URL_VIEW" to "true"
                )
            )

            assertEquals("Expected fresh release with omitted digests to succeed via by-ID verification:\n${res.output}", 0, res.exitCode)
            assertTrue(
                "Expected verified Release URL in completion line:\n${res.output}",
                res.output.contains("==> 本机发版完成：https://github.com/test/stream/releases/tag/v1.0.0")
            )
            val ghLines = env.ghLog.readLines().filter { it.isNotBlank() }
            val dl501Idx = ghLines.indexOfFirst {
                it.contains("api --hostname github.com -H Accept: application/octet-stream repos/test/stream/releases/assets/501")
            }
            val dl502Idx = ghLines.indexOfFirst {
                it.contains("api --hostname github.com -H Accept: application/octet-stream repos/test/stream/releases/assets/502")
            }
            val postDlGraphqlIdx = ghLines.indexOfLast { it.startsWith("api graphql ") }
            assertTrue("Expected by-ID verification download of created APK 501:\n${ghLines.joinToString("\n")}", dl501Idx >= 0)
            assertTrue("Expected by-ID verification download of created SHA 502:\n${ghLines.joinToString("\n")}", dl502Idx > dl501Idx)
            assertTrue(
                "Expected post-download atomic GraphQL re-query AFTER downloading 502:\n${ghLines.joinToString("\n")}",
                postDlGraphqlIdx > dl502Idx
            )
        }

        // Subcase 4: Fresh `release create` with OMITTED `digest`, and Release 100 is swapped to
        // empty Release 333 DURING by-ID download of asset 502 -> post-download re-query MUST fail
        // and NEVER print 本机发版完成!
        run {
            val env = createIsolatedRepo()
            val metaFile = File(env.repoDir.parentFile, "r10_4b_dl_swap_meta.txt").apply {
                writeText("REL_100|100\n")
            }
            val assetsStateFile = File(env.repoDir.parentFile, "r10_4b_dl_swap_assets.txt")
            val dl502CountFile = File(env.repoDir.parentFile, "r10_4b_dl_502_count.txt")
            val swapDuring502DownloadHook = File(env.binDir, "swap_100_to_333_during_502_dl.sh").apply {
                writeText(
                    """
                    #!/usr/bin/env bash
                    set -euo pipefail
                    # args: <dl_name> <dl_id>
                    if [[ "${'$'}2" == "502" ]]; then
                      cnt=0
                      [[ -f "${dl502CountFile.absolutePath}" ]] && cnt="$(cat "${dl502CountFile.absolutePath}")"
                      cnt=$((cnt + 1))
                      echo "${'$'}cnt" > "${dl502CountFile.absolutePath}"
                      # 1st download of 502 is pre-publish draft check; swap on 2nd download (post-publish GraphQL fallback)
                      if [[ "${'$'}cnt" -eq 2 ]]; then
                        printf 'REL_333|333|false\n' > "${metaFile.absolutePath}"
                        : > "${assetsStateFile.absolutePath}"
                      fi
                    fi
                    """.trimIndent()
                )
                setExecutable(true)
            }

            val res = runLocalCiRelease(
                env,
                ghReleaseState = "missing",
                "v1.0.0",
                "--skip-tests",
                "--allow-debug-sign",
                "--publish",
                "--confirm-exclusive-writer",
                extraEnv = mapOf(
                    "STUB_GH_RELEASE_META_FILE" to metaFile.absolutePath,
                    "STUB_GH_ASSETS_STATE_FILE" to assetsStateFile.absolutePath,
                    "STUB_GH_OMIT_ASSET_DIGEST" to "true",
                    "STUB_GH_ON_DOWNLOAD_SCRIPT" to swapDuring502DownloadHook.absolutePath
                )
            )

            assertNotEquals("Expected non-zero exit when Release is swapped during fresh-create by-ID download", 0, res.exitCode)
            assertFalse(
                "Fresh release MUST NEVER print 本机发版完成 when Release swapped during verification:\n${res.output}",
                res.output.contains("本机发版完成")
            )
            assertTrue(
                "Output MUST report Release identity change (REL_100 -> REL_333):\n${res.output}",
                res.output.contains("REL_333") && res.output.contains("终态联合复核")
            )
        }
    }

    @Test
    fun `release fails atomic GraphQL joint verification when remote tag moves during final verification on both replace-assets and fresh create`() {
        // Exact Codex Round 11 Finding #4A Repro:
        // Remote tag stays on commitA during `git ls-remote`, then moves from commitA to commitB
        // right before/during the final atomic GraphQL verification while Release databaseId,
        // asset IDs, and SHA-256 digests all remain valid!

        // Subcase 1: --replace-assets path
        run {
            val env = createIsolatedRepo()
            git(env.repoDir, "tag", "-a", "v1.0.0", "-m", "Release v1.0.0")
            git(env.repoDir, "push", "origin", "v1.0.0")

            val sideClone = tempFolder.newFolder("r11_4a_replace_side_${System.nanoTime()}")
            git(sideClone, "clone", env.bareOriginDir.absolutePath, ".")
            git(sideClone, "config", "user.name", "Other Maintainer")
            git(sideClone, "config", "user.email", "other@purestream.local")
            File(sideClone, "r11_drift.txt").writeText("commit B during final graphql\n")
            git(sideClone, "add", "r11_drift.txt")
            git(sideClone, "commit", "-m", "Commit B")
            val commitB = git(sideClone, "rev-parse", "HEAD")
            git(sideClone, "push", "origin", "HEAD:refs/heads/side-r11-replace")

            val moveTagOnGraphqlHook = File(env.binDir, "move_tag_on_graphql_replace.sh").apply {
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
                extraEnv = mapOf(
                    "STUB_GH_RELEASE_ID" to "REL_201",
                    "STUB_GH_RELEASE_DB_ID" to "201",
                    "STUB_GH_TARGET_COMMITISH" to env.commitA,
                    "STUB_GH_ON_GRAPHQL_SCRIPT" to moveTagOnGraphqlHook.absolutePath
                )
            )

            assertNotEquals("Expected atomic GraphQL check to reject tag drift during final verification (replace-assets)", 0, res.exitCode)
            assertFalse("Must NEVER print 本机发版完成 when tag drifted during final GraphQL:\n${res.output}", res.output.contains("本机发版完成"))
            assertTrue(
                "Output MUST report drifted commitB in atomic GraphQL verification:\n${res.output}",
                res.output.contains(commitB) &&
                    res.output.contains("发版终态联合复核") &&
                    res.output.contains("发版终态核查失败")
            )
            val backupRoot = File(env.repoDir, "dist/.release-backup")
            assertTrue("Backups MUST be preserved when atomic GraphQL check catches tag drift", backupRoot.isDirectory)
            val preservedBackups = backupRoot.walkTopDown().filter { it.isFile }.map { it.name }.toSet()
            assertTrue(
                "Both backup files must remain preserved on disk: $preservedBackups",
                preservedBackups.containsAll(
                    listOf(
                        "PureStream-v1.0.0-universal-release.apk",
                        "PureStream-v1.0.0-universal-release.apk.sha256"
                    )
                )
            )
        }

        // Subcase 2: Fresh create path
        run {
            val env = createIsolatedRepo()

            val sideClone = tempFolder.newFolder("r11_4a_create_side_${System.nanoTime()}")
            git(sideClone, "clone", env.bareOriginDir.absolutePath, ".")
            git(sideClone, "config", "user.name", "Other Maintainer")
            git(sideClone, "config", "user.email", "other@purestream.local")
            File(sideClone, "r11_create_drift.txt").writeText("commit B during create final graphql\n")
            git(sideClone, "add", "r11_create_drift.txt")
            git(sideClone, "commit", "-m", "Commit B")
            val commitB = git(sideClone, "rev-parse", "HEAD")
            git(sideClone, "push", "origin", "HEAD:refs/heads/side-r11-create")

            val moveTagOnGraphqlHook = File(env.binDir, "move_tag_on_graphql_create.sh").apply {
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
                ghReleaseState = "missing",
                "v1.0.0",
                "--skip-tests",
                "--allow-debug-sign",
                "--publish",
                "--confirm-exclusive-writer",
                extraEnv = mapOf(
                    "STUB_GH_ON_GRAPHQL_SCRIPT" to moveTagOnGraphqlHook.absolutePath
                )
            )

            assertNotEquals("Expected atomic GraphQL check to reject tag drift during final verification (fresh create)", 0, res.exitCode)
            assertFalse("Must NEVER print 本机发版完成 when tag drifted during fresh-create GraphQL:\n${res.output}", res.output.contains("本机发版完成"))
            assertTrue(
                "Output MUST report drifted commitB in atomic GraphQL verification:\n${res.output}",
                res.output.contains(commitB) &&
                    res.output.contains("发版终态联合复核") &&
                    res.output.contains("终态核查失败")
            )
        }
    }

    @Test
    fun `release fresh create binds exact created Release and asset IDs and rejects same-tag draft or published substitute Release 333 with identical bytes`() {
        // Exact Codex Round 11 Finding #4B Repro:
        // Fresh create creates Release 100 (REL_100) with APK (501/RA_501) and SHA (502/RA_502).
        // Before final atomic GraphQL verification, Release 100 is deleted and replaced by Release 333
        // (REL_333) on the SAME tag with re-uploaded IDENTICAL APK & SHA bytes under different asset IDs (701, 702)!

        // Subcase 1: Substitute is a DRAFT Release 333 (isDraft: true) with identical bytes & digests!
        run {
            val env = createIsolatedRepo()
            val metaFile = File(env.repoDir.parentFile, "r11_4b_draft_meta.txt").apply {
                writeText("REL_100|100|false\n")
            }
            val assetsStateFile = File(env.repoDir.parentFile, "r11_4b_draft_assets.txt")
            val spoofDraft333Hook = File(env.binDir, "spoof_draft_333_identical_bytes.sh").apply {
                writeText(
                    """
                    #!/usr/bin/env bash
                    set -euo pipefail
                    # args: <tag> <state_file>
                    printf 'REL_333|333|true\n' > "${metaFile.absolutePath}"
                    # Keep IDENTICAL asset names, sizes, and SHA-256 digests, only changing asset IDs 501->701, 502->702!
                    awk -F'|' 'BEGIN{OFS="|"} { if ($2 == "501") $2 = "701"; else if ($2 == "502") $2 = "702"; print }' "${'$'}2" > "${'$'}2.tmp"
                    mv "${'$'}2.tmp" "${'$'}2"
                    """.trimIndent()
                )
                setExecutable(true)
            }

            val res = runLocalCiRelease(
                env,
                ghReleaseState = "missing",
                "v1.0.0",
                "--skip-tests",
                "--allow-debug-sign",
                "--publish",
                "--confirm-exclusive-writer",
                extraEnv = mapOf(
                    "STUB_GH_RELEASE_META_FILE" to metaFile.absolutePath,
                    "STUB_GH_ASSETS_STATE_FILE" to assetsStateFile.absolutePath,
                    "STUB_GH_ON_GRAPHQL_SCRIPT" to spoofDraft333Hook.absolutePath
                )
            )

            assertNotEquals("Expected draft Release 333 spoofing fresh create to be rejected", 0, res.exitCode)
            assertFalse("Must NEVER print 本机发版完成 on draft Release 333:\n${res.output}", res.output.contains("本机发版完成"))
            assertTrue(
                "Output MUST reject draft Release (isDraft=True):\n${res.output}",
                res.output.contains("isDraft=True") || res.output.contains("isDraft=true")
            )
        }

        // Subcase 2: Substitute is a PUBLISHED Release 333 (isDraft: false) with IDENTICAL bytes & digests!
        run {
            val env = createIsolatedRepo()
            val metaFile = File(env.repoDir.parentFile, "r11_4b_published_meta.txt").apply {
                writeText("REL_100|100|false\n")
            }
            val assetsStateFile = File(env.repoDir.parentFile, "r11_4b_published_assets.txt")
            val spoofPublished333Hook = File(env.binDir, "spoof_published_333_identical_bytes.sh").apply {
                writeText(
                    """
                    #!/usr/bin/env bash
                    set -euo pipefail
                    # args: <tag> <state_file>
                    printf 'REL_333|333|false\n' > "${metaFile.absolutePath}"
                    awk -F'|' 'BEGIN{OFS="|"} { if ($2 == "501") $2 = "701"; else if ($2 == "502") $2 = "702"; print }' "${'$'}2" > "${'$'}2.tmp"
                    mv "${'$'}2.tmp" "${'$'}2"
                    """.trimIndent()
                )
                setExecutable(true)
            }

            val res = runLocalCiRelease(
                env,
                ghReleaseState = "missing",
                "v1.0.0",
                "--skip-tests",
                "--allow-debug-sign",
                "--publish",
                "--confirm-exclusive-writer",
                extraEnv = mapOf(
                    "STUB_GH_RELEASE_META_FILE" to metaFile.absolutePath,
                    "STUB_GH_ASSETS_STATE_FILE" to assetsStateFile.absolutePath,
                    "STUB_GH_ON_GRAPHQL_SCRIPT" to spoofPublished333Hook.absolutePath
                )
            )

            assertNotEquals("Expected published substitute Release 333 with identical bytes to be rejected", 0, res.exitCode)
            assertFalse("Must NEVER print 本机发版完成 on substitute Release 333:\n${res.output}", res.output.contains("本机发版完成"))
            assertTrue(
                "Output MUST report Release databaseId mismatch (100 -> 333):\n${res.output}",
                res.output.contains("100") && res.output.contains("333") && res.output.contains("发版终态联合复核")
            )
        }

        // Subcase 3: Same Release 100, published, identical bytes, but APK asset was swapped (RA_501 -> RA_701)!
        run {
            val env = createIsolatedRepo()
            val assetsStateFile = File(env.repoDir.parentFile, "r11_4b_asset_swap.txt")
            val swapAssetNodeIdHook = File(env.binDir, "swap_asset_501_to_701.sh").apply {
                writeText(
                    """
                    #!/usr/bin/env bash
                    set -euo pipefail
                    awk -F'|' 'BEGIN{OFS="|"} { if ($2 == "501") $2 = "701"; print }' "${'$'}2" > "${'$'}2.tmp"
                    mv "${'$'}2.tmp" "${'$'}2"
                    """.trimIndent()
                )
                setExecutable(true)
            }

            val res = runLocalCiRelease(
                env,
                ghReleaseState = "missing",
                "v1.0.0",
                "--skip-tests",
                "--allow-debug-sign",
                "--publish",
                "--confirm-exclusive-writer",
                extraEnv = mapOf(
                    "STUB_GH_ASSETS_STATE_FILE" to assetsStateFile.absolutePath,
                    "STUB_GH_ON_GRAPHQL_SCRIPT" to swapAssetNodeIdHook.absolutePath
                )
            )

            assertNotEquals("Expected replaced asset node_id (RA_501 -> RA_701) to be rejected", 0, res.exitCode)
            assertFalse("Must NEVER print 本机发版完成 when asset node_id changed:\n${res.output}", res.output.contains("本机发版完成"))
            assertTrue(
                "Output MUST report asset node ID mismatch (RA_701 vs RA_501):\n${res.output}",
                res.output.contains("RA_701") && res.output.contains("RA_501")
            )
        }

        // Subcase 4: POST repos/.../releases unexpectedly returns draft=false (non-draft!) -> rejected BEFORE uploading any assets!
        run {
            val env = createIsolatedRepo()
            val res = runLocalCiRelease(
                env,
                ghReleaseState = "missing",
                "v1.0.0",
                "--skip-tests",
                "--allow-debug-sign",
                extraEnv = mapOf("STUB_GH_CREATE_RETURN_DRAFT" to "false")
            )

            assertNotEquals("Expected draft=false on POST /releases to abort before asset uploads", 0, res.exitCode)
            assertFalse("Must NEVER print 本机发版完成 when POST /releases returns draft=false:\n${res.output}", res.output.contains("本机发版完成"))
            val ghCalls = env.ghLog.readText()
            assertFalse(
                "Must NOT upload assets after POST /releases returns non-draft (draft=false):\n$ghCalls",
                ghCalls.contains("/releases/100/assets?name=")
            )
        }
    }

    @Test
    fun `release fails closed on GraphQL endpoint error GraphQL errors array draft Release on replace-assets or missing digest without node_id`() {
        // Subcase 1: GraphQL endpoint returns HTTP 503 on --replace-assets -> preserves backups, exits 1
        run {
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
                extraEnv = mapOf(
                    "STUB_GH_RELEASE_ID" to "REL_201",
                    "STUB_GH_RELEASE_DB_ID" to "201",
                    "STUB_GH_FAIL_GRAPHQL_CODE" to "503"
                )
            )
            assertNotEquals("Expected HTTP 503 from GraphQL to fail closed", 0, res.exitCode)
            assertFalse("Must NEVER print 本机发版完成 on GraphQL 503:\n${res.output}", res.output.contains("本机发版完成"))
            assertTrue("Output must report HTTP 503 and 发版终态核查失败:\n${res.output}", res.output.contains("HTTP 503") && res.output.contains("发版终态核查失败"))
            assertTrue("Backup dir must be preserved on GraphQL HTTP 503", File(env.repoDir, "dist/.release-backup").isDirectory)
        }

        // Subcase 2: GraphQL endpoint returns HTTP 200 with non-empty `errors` array -> fails closed, preserves backups, exits 1
        run {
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
                extraEnv = mapOf(
                    "STUB_GH_RELEASE_ID" to "REL_201",
                    "STUB_GH_RELEASE_DB_ID" to "201",
                    "STUB_GH_FAIL_GRAPHQL_CODE" to "graphql_error"
                )
            )
            assertNotEquals("Expected GraphQL errors array to fail closed", 0, res.exitCode)
            assertFalse("Must NEVER print 本机发版完成 on GraphQL errors:\n${res.output}", res.output.contains("本机发版完成"))
            assertTrue("Output must report GraphQL error:\n${res.output}", res.output.contains("Simulated GraphQL resolver error"))
            assertTrue("Backup dir must be preserved on GraphQL errors", File(env.repoDir, "dist/.release-backup").isDirectory)
        }

        // Subcase 3: Existing Release is a DRAFT (`isDraft: true`) -> --replace-assets refuses immediately in preflight!
        run {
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
                extraEnv = mapOf("STUB_GH_RELEASE_IS_DRAFT" to "true")
            )
            assertNotEquals("Expected --replace-assets to reject draft Release in preflight", 0, res.exitCode)
            assertFalse("gradlew must NOT run when existing Release is a draft", env.gradlewLog.exists())
            assertTrue("Output must report draft Release rejection:\n${res.output}", res.output.contains("isDraft=true"))
        }

        // Subcase 4: Neither upload response nor asset metadata backfill provides node_id -> fail closed, rollback, preserve backups!
        run {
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
                extraEnv = mapOf(
                    "STUB_GH_RELEASE_ID" to "REL_201",
                    "STUB_GH_RELEASE_DB_ID" to "201",
                    "STUB_GH_OMIT_ASSET_DIGEST" to "true",
                    "STUB_GH_OMIT_UPLOAD_NODE_ID" to "true",
                    "STUB_GH_OMIT_ASSET_META_NODE_ID" to "true"
                )
            )
            assertNotEquals("Expected fail-closed exit when BOTH upload and metadata backfill omit node_id", 0, res.exitCode)
            assertFalse("Must NEVER print 本机发版完成 when node_id cannot be bound:\n${res.output}", res.output.contains("本机发版完成"))
            assertTrue("Output must report missing node_id:\n${res.output}", res.output.contains("node_id"))
            assertTrue("Backup dir must be preserved on fail-closed exit", File(env.repoDir, "dist/.release-backup").isDirectory)
        }
    }

    @Test
    fun `release fresh create uses draft-first lifecycle preserves unpublished draft without unguarded DELETE on failures and supports immutable releases`() {
        // Round 12/14 Finding #4A + P1-1 — Subcase 1:
        // 2nd asset upload (.sha256) fails -> NEVER issues unguarded DELETE and NEVER publishes (no PATCH);
        // performs read-only GET inspect, safely preserves private draft (draft == true), and prints manual delete command!
        run {
            val env = createIsolatedRepo()
            val releaseStateFile = File(env.repoDir.parentFile, "r12_4a_fail_second_state.txt").apply {
                writeText("missing\n")
            }
            val metaFile = File(env.repoDir.parentFile, "r12_4a_fail_second_meta.txt").apply {
                writeText("REL_100|100|true\n")
            }
            val res = runLocalCiRelease(
                env,
                ghReleaseState = "missing",
                "v1.0.0",
                "--skip-tests",
                "--allow-debug-sign",
                extraEnv = mapOf(
                    "STUB_GH_RELEASE_STATE_FILE" to releaseStateFile.absolutePath,
                    "STUB_GH_RELEASE_META_FILE" to metaFile.absolutePath,
                    "STUB_GH_FAIL_SECOND_UPLOAD" to "true"
                )
            )

            assertNotEquals("Expected non-zero exit when 2nd asset upload fails during draft creation", 0, res.exitCode)
            assertFalse("Must NEVER print 本机发版完成 when 2nd upload fails:\n${res.output}", res.output.contains("本机发版完成"))
            val ghCalls = env.ghLog.readText()
            assertFalse(
                "Draft-create failure path MUST NEVER issue unguarded DELETE /releases/100:\n$ghCalls",
                ghCalls.contains("api -X DELETE")
            )
            assertFalse(
                "PATCH publish MUST NEVER run when 2nd asset upload fails:\n$ghCalls",
                ghCalls.contains("api -X PATCH")
            )
            assertTrue(
                "Expected read-only GET inspect on failed draft Release 100:\n$ghCalls",
                ghCalls.contains("api --hostname github.com -H Accept: application/vnd.github+json repos/test/stream/releases/100")
            )
            assertEquals("Private unpublished draft MUST remain preserved without DELETE", "exists", releaseStateFile.readText().trim())
            assertEquals("ZERO public Release may exist (draft MUST stay true)", "REL_100|100|true", metaFile.readText().trim())
            assertTrue(
                "Output MUST report databaseId, nodeId, draft=true, and explicit manual DELETE command:\n${res.output}",
                res.output.contains("databaseId=100") &&
                    res.output.contains("nodeId=REL_100") &&
                    res.output.contains("draft=true") &&
                    res.output.contains("gh api -X DELETE --hostname github.com repos/test/stream/releases/100")
            )
        }

        // Round 12/14 Finding #4A + P1-1 — Subcase 2:
        // Pre-publish GET /releases/100 detects tampered draft asset digest -> aborts BEFORE PATCH publish,
        // NEVER issues unguarded DELETE, and preserves private draft (draft == true)!
        run {
            val env = createIsolatedRepo()
            val releaseStateFile = File(env.repoDir.parentFile, "r12_4a_draft_tamper_state.txt").apply {
                writeText("missing\n")
            }
            val metaFile = File(env.repoDir.parentFile, "r12_4a_draft_tamper_meta.txt").apply {
                writeText("REL_100|100|true\n")
            }
            val tamperDraftAssetHook = File(env.binDir, "tamper_draft_asset_digest.sh").apply {
                writeText(
                    """
                    #!/usr/bin/env bash
                    set -euo pipefail
                    # args: <rel_id> <active_state_file>
                    awk -F'|' 'BEGIN{OFS="|"} { if ($2 == "501") $5 = "0000000000000000000000000000000000000000000000000000000000000000"; print }' "${'$'}2" > "${'$'}2.tmp"
                    mv "${'$'}2.tmp" "${'$'}2"
                    """.trimIndent()
                )
                setExecutable(true)
            }

            val res = runLocalCiRelease(
                env,
                ghReleaseState = "missing",
                "v1.0.0",
                "--skip-tests",
                "--allow-debug-sign",
                extraEnv = mapOf(
                    "STUB_GH_RELEASE_STATE_FILE" to releaseStateFile.absolutePath,
                    "STUB_GH_RELEASE_META_FILE" to metaFile.absolutePath,
                    "STUB_GH_ON_DRAFT_GET_SCRIPT" to tamperDraftAssetHook.absolutePath
                )
            )

            assertNotEquals("Expected non-zero exit when pre-publish draft verification sees mismatched SHA-256 digest", 0, res.exitCode)
            assertFalse("Must NEVER print 本机发版完成 when pre-publish draft verification fails:\n${res.output}", res.output.contains("本机发版完成"))
            val ghCalls = env.ghLog.readText()
            assertFalse("PATCH publish MUST NEVER run when pre-publish draft verification fails:\n$ghCalls", ghCalls.contains("api -X PATCH"))
            assertFalse("Draft verification failure MUST NEVER issue unguarded DELETE /releases/100:\n$ghCalls", ghCalls.contains("api -X DELETE"))
            assertEquals("exists", releaseStateFile.readText().trim())
            assertEquals("ZERO public Release may exist (draft MUST stay true)", "REL_100|100|true", metaFile.readText().trim())
            assertTrue(
                "Output MUST report databaseId, nodeId, draft=true, and explicit manual DELETE command:\n${res.output}",
                res.output.contains("databaseId=100") &&
                    res.output.contains("nodeId=REL_100") &&
                    res.output.contains("draft=true") &&
                    res.output.contains("gh api -X DELETE --hostname github.com repos/test/stream/releases/100")
            )
        }

        // Round 12 Finding #4A — Subcase 3:
        // GitHub Immutable Releases simulation (uploading to any published draft=false Release returns HTTP 422!):
        // Fresh create uploads to draft=true -> verifies draft -> PATCH draft=false -> atomic GraphQL -> SUCCEEDS!
        run {
            val env = createIsolatedRepo()
            val res = runLocalCiRelease(
                env,
                ghReleaseState = "missing",
                "v1.0.0",
                "--skip-tests",
                "--allow-debug-sign",
                "--publish",
                "--confirm-exclusive-writer",
                extraEnv = mapOf("STUB_GH_IMMUTABLE_RELEASES" to "true")
            )

            assertEquals("Expected draft-first fresh create to succeed seamlessly under Immutable Releases:\n${res.output}", 0, res.exitCode)
            assertTrue(
                "Expected verified completion URL under Immutable Releases:\n${res.output}",
                res.output.contains("==> 本机发版完成：https://github.com/test/stream/releases/tag/v1.0.0")
            )
            val ghCalls = env.ghLog.readText()
            assertTrue("Expected PATCH publish under Immutable Releases:\n$ghCalls", ghCalls.contains("api -X PATCH"))
        }
    }

    @Test
    fun `release enforces mandatory asset node_id backfill and rejects mismatched node_id or missing backfill on replace-assets and fresh create`() {
        // Round 12 Finding #4B — Subcase 1:
        // Upload response omits node_id -> backfill via GET repos/.../releases/assets/<id> SUCCEEDS and binds RA_501/RA_502,
        // THEN GraphQL returns a different node_id (RA_701) with identical name & matching SHA-256 digest -> MUST FAIL!
        run {
            val env = createIsolatedRepo()
            git(env.repoDir, "tag", "-a", "v1.0.0", "-m", "Release v1.0.0")
            git(env.repoDir, "push", "origin", "v1.0.0")

            val assetsStateFile = File(env.repoDir.parentFile, "r12_4b_backfill_swap_assets.txt").apply {
                writeText(
                    """
                    PureStream-v1.0.0-universal-release.apk|101|1001|2026-12-22T00:00:00Z|
                    PureStream-v1.0.0-universal-release.apk.sha256|102|1002|2026-12-22T00:00:00Z|
                    """.trimIndent() + "\n"
                )
            }
            val swapNodeIdKeepDigestHook = File(env.binDir, "r12_4b_swap_501_to_701_keep_digest.sh").apply {
                writeText(
                    """
                    #!/usr/bin/env bash
                    set -euo pipefail
                    awk -F'|' 'BEGIN{OFS="|"} { if ($2 == "501") $2 = "701"; print }' "${'$'}2" > "${'$'}2.tmp"
                    mv "${'$'}2.tmp" "${'$'}2"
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
                    "STUB_GH_RELEASE_ID" to "REL_201",
                    "STUB_GH_RELEASE_DB_ID" to "201",
                    "STUB_GH_ASSETS_STATE_FILE" to assetsStateFile.absolutePath,
                    "STUB_GH_OMIT_UPLOAD_NODE_ID" to "true",
                    "STUB_GH_ON_GRAPHQL_SCRIPT" to swapNodeIdKeepDigestHook.absolutePath
                )
            )

            assertNotEquals("Expected GraphQL to reject mismatched backfilled node_id (RA_701 vs RA_501) even with matching digest", 0, res.exitCode)
            assertFalse("Must NEVER print 本机发版完成 on mismatched node_id:\n${res.output}", res.output.contains("本机发版完成"))
            assertTrue(
                "Output MUST report node ID mismatch RA_701 vs RA_501:\n${res.output}",
                res.output.contains("RA_701") && res.output.contains("RA_501")
            )
            val ghCalls = env.ghLog.readText()
            assertTrue(
                "Expected REST metadata backfill GET for asset 501:\n$ghCalls",
                ghCalls.contains("api --hostname github.com -H Accept: application/vnd.github+json repos/test/stream/releases/assets/501")
            )
            assertTrue("Backup directory MUST be preserved when node_id verification fails", File(env.repoDir, "dist/.release-backup").isDirectory)
        }

        // Round 12 Finding #4B — Subcase 2:
        // Upload omits node_id, backfill succeeds, no tampering -> BOTH --replace-assets and fresh create succeed cleanly!
        run {
            val env = createIsolatedRepo()
            val res = runLocalCiRelease(
                env,
                ghReleaseState = "missing",
                "v1.0.0",
                "--skip-tests",
                "--allow-debug-sign",
                extraEnv = mapOf("STUB_GH_OMIT_UPLOAD_NODE_ID" to "true")
            )
            assertEquals("Expected fresh create with backfilled node_id to succeed:\n${res.output}", 0, res.exitCode)
            val ghCalls = env.ghLog.readText()
            assertTrue(
                "Expected metadata backfill GET for both 501 and 502:\n$ghCalls",
                ghCalls.contains("api --hostname github.com -H Accept: application/vnd.github+json repos/test/stream/releases/assets/501") &&
                    ghCalls.contains("api --hostname github.com -H Accept: application/vnd.github+json repos/test/stream/releases/assets/502")
            )
        }

        // Round 12 Finding #4B — Subcase 3:
        // On --replace-assets, upload omits node_id AND backfill ALSO omits node_id -> triggers safe rollback (deletes orphan 501 & restores backups)!
        run {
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
                extraEnv = mapOf(
                    "STUB_GH_RELEASE_ID" to "REL_201",
                    "STUB_GH_RELEASE_DB_ID" to "201",
                    "STUB_GH_OMIT_UPLOAD_NODE_ID" to "true",
                    "STUB_GH_OMIT_ASSET_META_NODE_ID" to "true"
                )
            )
            assertNotEquals("Expected non-zero exit when backfill lacks node_id on --replace-assets", 0, res.exitCode)
            assertFalse("Must NEVER print 本机发版完成 when node_id backfill fails:\n${res.output}", res.output.contains("本机发版完成"))
            val ghCalls = env.ghLog.readText()
            assertTrue(
                "Rollback MUST delete orphan created asset 501 when node_id backfill failed:\n$ghCalls",
                ghCalls.contains("api -X DELETE --hostname github.com repos/test/stream/releases/assets/501")
            )
            assertTrue("Backup directory MUST be preserved after rollback", File(env.repoDir, "dist/.release-backup").isDirectory)
        }

        // Round 12/14 Finding #4B + P1-1 — Subcase 4:
        // On fresh create, upload omits node_id AND backfill ALSO omits node_id -> aborts BEFORE publishing draft,
        // NEVER issues unguarded DELETE, and preserves private draft (draft == true)!
        run {
            val env = createIsolatedRepo()
            val releaseStateFile = File(env.repoDir.parentFile, "r12_4b_create_missing_nid_state.txt").apply {
                writeText("missing\n")
            }
            val metaFile = File(env.repoDir.parentFile, "r12_4b_create_missing_nid_meta.txt").apply {
                writeText("REL_100|100|true\n")
            }
            val res = runLocalCiRelease(
                env,
                ghReleaseState = "missing",
                "v1.0.0",
                "--skip-tests",
                "--allow-debug-sign",
                extraEnv = mapOf(
                    "STUB_GH_RELEASE_STATE_FILE" to releaseStateFile.absolutePath,
                    "STUB_GH_RELEASE_META_FILE" to metaFile.absolutePath,
                    "STUB_GH_OMIT_UPLOAD_NODE_ID" to "true",
                    "STUB_GH_OMIT_ASSET_META_NODE_ID" to "true"
                )
            )
            assertNotEquals("Expected non-zero exit when backfill lacks node_id on fresh create", 0, res.exitCode)
            assertFalse("Must NEVER print 本机发版完成 when node_id backfill fails:\n${res.output}", res.output.contains("本机发版完成"))
            val ghCalls = env.ghLog.readText()
            assertFalse("PATCH publish MUST NEVER run when node_id backfill fails:\n$ghCalls", ghCalls.contains("api -X PATCH"))
            assertFalse("Fresh create failure MUST NEVER issue unguarded DELETE /releases/100:\n$ghCalls", ghCalls.contains("api -X DELETE"))
            assertEquals("exists", releaseStateFile.readText().trim())
            assertEquals("ZERO public Release may exist (draft MUST stay true)", "REL_100|100|true", metaFile.readText().trim())
            assertTrue(
                "Output MUST report databaseId, nodeId, draft=true, and explicit manual DELETE command:\n${res.output}",
                res.output.contains("databaseId=100") &&
                    res.output.contains("nodeId=REL_100") &&
                    res.output.contains("draft=true") &&
                    res.output.contains("gh api -X DELETE --hostname github.com repos/test/stream/releases/100")
            )
        }
    }

    @Test
    fun `release replace-assets succeeds cleanly when Release already contains 101 unrelated assets via aliased GraphQL queries`() {
        // Round 12 Finding #4C:
        // Release has 101 unrelated assets + our 2 target assets (103 total > GraphQL page size 100!).
        // Name-filtered aliased `apkAssets` & `shaAssets` queries MUST verify both target assets cleanly!
        val env = createIsolatedRepo()
        git(env.repoDir, "tag", "-a", "v1.0.0", "-m", "Release v1.0.0")
        git(env.repoDir, "push", "origin", "v1.0.0")

        val assetsStateFile = File(env.repoDir.parentFile, "r12_4c_103_assets.txt").apply {
            val sb = StringBuilder()
            for (i in 1..101) {
                val id = 1000 + i
                val name = "unrelated-asset-%03d.bin".format(i)
                sb.append("$name|$id|2048|2026-12-22T00:00:00Z|\n")
            }
            sb.append("PureStream-v1.0.0-universal-release.apk|101|1001|2026-12-22T00:00:00Z|\n")
            sb.append("PureStream-v1.0.0-universal-release.apk.sha256|102|1002|2026-12-22T00:00:00Z|\n")
            writeText(sb.toString())
        }

        val res = runLocalCiRelease(
            env,
            ghReleaseState = "exists",
            "v1.0.0",
            "--skip-tests",
            "--allow-debug-sign",
            "--replace-assets",
            extraEnv = mapOf(
                "STUB_GH_RELEASE_ID" to "REL_201",
                "STUB_GH_RELEASE_DB_ID" to "201",
                "STUB_GH_ASSETS_STATE_FILE" to assetsStateFile.absolutePath
            )
        )

        assertEquals("Expected --replace-assets to succeed cleanly on Release with 101 unrelated assets:\n${res.output}", 0, res.exitCode)
        assertTrue(
            "Expected verified completion line:\n${res.output}",
            res.output.contains("==> 本机发版完成：https://github.com/test/stream/releases/tag/v1.0.0")
        )
        val ghCalls = env.ghLog.readText()
        assertTrue(
            "Expected GraphQL query to pass apkName & shaName variables:\n$ghCalls",
            ghCalls.contains("-f apkName=PureStream-v1.0.0-universal-release.apk") &&
                ghCalls.contains("-f shaName=PureStream-v1.0.0-universal-release.apk.sha256")
        )
        val remainingLines = assetsStateFile.readLines().filter { it.isNotBlank() }
        assertEquals("All 101 unrelated assets + 2 replaced target assets must remain intact", 103, remainingLines.size)
        assertTrue("Unrelated asset #101 must remain untouched", remainingLines.any { it.startsWith("unrelated-asset-101.bin|1101|") })
    }

    @Test
    fun `release peels nested annotated tags up to depth 5 on both replace-assets and fresh create and rejects tags nested deeper than 5`() {
        fun createNestedAnnotatedTag(repoDir: File, finalTagName: String, commitSha: String, depth: Int) {
            var targetOid = commitSha
            for (level in 1..depth) {
                val tmpTag = "tmp-nested-lvl-$level"
                git(repoDir, "tag", "-a", tmpTag, "-m", "Nested tag level $level", targetOid)
                targetOid = git(repoDir, "rev-parse", "refs/tags/$tmpTag")
                git(repoDir, "tag", "-d", tmpTag)
            }
            git(repoDir, "update-ref", "refs/tags/$finalTagName", targetOid)
        }

        // Round 12 Finding #4D — Subcase 1: 2-level nested annotated tag (tag -> tag -> commit) on --replace-assets -> SUCCEEDS!
        run {
            val env = createIsolatedRepo()
            createNestedAnnotatedTag(env.repoDir, "v1.0.0", env.commitA, depth = 2)
            assertEquals("tag", git(env.repoDir, "cat-file", "-t", "refs/tags/v1.0.0"))
            val innerObj = git(env.repoDir, "cat-file", "tag", "refs/tags/v1.0.0")
                .lineSequence()
                .first { it.startsWith("object ") }
                .removePrefix("object ")
                .trim()
            assertEquals("Expected 2-level nested tag pointing to another tag object", "tag", git(env.repoDir, "cat-file", "-t", innerObj))
            git(env.repoDir, "push", "origin", "refs/tags/v1.0.0")

            val res = runLocalCiRelease(
                env,
                ghReleaseState = "exists",
                "v1.0.0",
                "--skip-tests",
                "--allow-debug-sign",
                "--replace-assets",
                extraEnv = mapOf(
                    "STUB_GH_RELEASE_ID" to "REL_201",
                    "STUB_GH_RELEASE_DB_ID" to "201"
                )
            )
            assertEquals("Expected 2-level nested annotated tag on --replace-assets to succeed:\n${res.output}", 0, res.exitCode)
            assertTrue(res.output.contains("==> 本机发版完成：https://github.com/test/stream/releases/tag/v1.0.0"))
        }

        // Round 12 Finding #4D — Subcase 2: 5-level nested annotated tag (max depth 5) on fresh create -> SUCCEEDS!
        run {
            val env = createIsolatedRepo()
            createNestedAnnotatedTag(env.repoDir, "v1.0.0", env.commitA, depth = 5)
            git(env.repoDir, "push", "origin", "refs/tags/v1.0.0")

            val res = runLocalCiRelease(
                env,
                ghReleaseState = "missing",
                "v1.0.0",
                "--skip-tests",
                "--allow-debug-sign",
                "--publish",
                "--confirm-exclusive-writer"
            )
            assertEquals("Expected 5-level nested annotated tag on fresh create to succeed:\n${res.output}", 0, res.exitCode)
            assertTrue(res.output.contains("==> 本机发版完成：https://github.com/test/stream/releases/tag/v1.0.0"))
        }

        // Round 12 Finding #4D — Subcase 3: 6-level nested annotated tag (> MAX_TAG_PEEL_DEPTH=5) -> REJECTED BEFORE build/remote modification!
        run {
            val env = createIsolatedRepo()
            createNestedAnnotatedTag(env.repoDir, "v1.0.0", env.commitA, depth = 6)

            val res = runLocalCiRelease(
                env,
                ghReleaseState = "missing",
                "v1.0.0",
                "--skip-tests",
                "--allow-debug-sign"
            )
            assertNotEquals("Expected 6-level nested annotated tag to be rejected before build or remote push", 0, res.exitCode)
            assertTrue(
                "Output MUST report tag nesting depth exceeded:\n${res.output}",
                res.output.contains("嵌套层数超出支持上限")
            )
            assertFalse("gradlew must NOT run for >5-deep nested tag", env.gradlewLog.exists())
            assertFalse("gh must NOT run for >5-deep nested tag", env.ghLog.exists())
            assertEquals("Remote must NOT receive >5-deep tag", "", git(env.bareOriginDir, "ls-remote", "--tags", ".", "refs/tags/v1.0.0"))
        }
    }

    @Test
    fun `jq fallback path validates aliased apkAssets shaAssets mandatory node_id and nested Tag peeling when python3 is hidden`() {
        val jqPath = runExec(tempFolder.root, listOf("which", "jq")).output.trim()
        assertTrue("Expected jq to be installed on local CI host, got: $jqPath", jqPath.isNotEmpty() && File(jqPath).canExecute())

        // Create an isolated PATH directory containing jq + essential POSIX utilities, explicitly EXCLUDING python3!
        val jqOnlyBin = tempFolder.newFolder("jq_only_bin_${System.nanoTime()}")
        for (tool in listOf("bash", "jq", "sed", "awk", "grep", "cat", "tr", "mktemp", "rm", "mv", "cp", "cut", "head", "tail", "wc", "sort", "dirname", "basename", "chmod", "env", "git")) {
            val resolved = runExec(tempFolder.root, listOf("which", tool)).output.trim()
            if (resolved.isNotEmpty() && File(resolved).exists()) {
                java.nio.file.Files.createSymbolicLink(
                    File(jqOnlyBin, tool).toPath(),
                    File(resolved).toPath()
                )
            }
        }

        val scriptFile = locateLocalCiScript()
        val helperScript = File(tempFolder.root, "local_ci_helpers_${System.nanoTime()}.sh")
        val helperLines = scriptFile.readLines().takeWhile { !it.startsWith("CMD=") }
        helperScript.writeText(helperLines.joinToString("\n") + "\n")

        val commitSha = "1234567890abcdef1234567890abcdef12345678"
        val apkSha = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
        val shaSha = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"
        val payloadOut = File(tempFolder.root, "jq_create_payload_${System.nanoTime()}.json")

        val testDriver = """
            set -euo pipefail
            if command -v python3 >/dev/null 2>&1; then
              echo "FAIL: python3 must be hidden in jq fallback test" >&2
              exit 99
            fi
            source "${helperScript.absolutePath}"

            # 1. build_create_release_payload_json with draft=true via jq
            build_create_release_payload_json "${payloadOut.absolutePath}" "v1.0.0" "$commitSha" "PureStream v1.0.0" "false" "" "true"
            jq -e '.draft == true and .tag_name == "v1.0.0" and .target_commitish == "$commitSha"' "${payloadOut.absolutePath}" >/dev/null

            # 2. parse_asset_metadata_node_id via jq
            nid="${'$'}(parse_asset_metadata_node_id '{"id":501,"node_id":"RA_501","name":"PureStream-v1.0.0-universal-release.apk"}' "501" "PureStream-v1.0.0-universal-release.apk")"
            [[ "${'$'}nid" == "RA_501" ]]
            if parse_asset_metadata_node_id '{"id":501,"name":"PureStream-v1.0.0-universal-release.apk"}' "501" "PureStream-v1.0.0-universal-release.apk" >/dev/null 2>&1; then
              echo "FAIL: expected missing node_id to fail in jq parse_asset_metadata_node_id" >&2
              exit 91
            fi

            # 3. verify_draft_release_rest_json via jq (with mandatory integer size check before digest / already_dl_ok)
            draft_json='{"id":100,"node_id":"REL_100","draft":true,"tag_name":"v1.0.0","assets":[{"id":501,"node_id":"RA_501","name":"PureStream-v1.0.0-universal-release.apk","size":1234,"digest":"sha256:$apkSha"},{"id":502,"node_id":"RA_502","name":"PureStream-v1.0.0-universal-release.apk.sha256","size":96,"digest":"sha256:$shaSha"}]}'
            draft_out="${'$'}(verify_draft_release_rest_json "${'$'}draft_json" "jq草稿测试" "v1.0.0" "100" "REL_100" "PureStream-v1.0.0-universal-release.apk" "501" "RA_501" "1234" "$apkSha" "false" "PureStream-v1.0.0-universal-release.apk.sha256" "502" "RA_502" "96" "$shaSha" "false")"
            [[ "${'$'}draft_out" == ${'$'}'VERIFIED\tVERIFIED' ]]
            # 3b. verify_draft_release_rest_json via jq: MUST reject conflicting, missing, null, boolean, string, or float (1234.5 / 1234.0) size even when already_dl_ok=true!
            for bad_size_asset in \
              '{"id":501,"node_id":"RA_501","name":"PureStream-v1.0.0-universal-release.apk","size":9999}' \
              '{"id":501,"node_id":"RA_501","name":"PureStream-v1.0.0-universal-release.apk"}' \
              '{"id":501,"node_id":"RA_501","name":"PureStream-v1.0.0-universal-release.apk","size":null}' \
              '{"id":501,"node_id":"RA_501","name":"PureStream-v1.0.0-universal-release.apk","size":true}' \
              '{"id":501,"node_id":"RA_501","name":"PureStream-v1.0.0-universal-release.apk","size":"1234"}' \
              '{"id":501,"node_id":"RA_501","name":"PureStream-v1.0.0-universal-release.apk","size":1234.5}' \
              '{"id":501,"node_id":"RA_501","name":"PureStream-v1.0.0-universal-release.apk","size":1234.0}'; do
              bad_draft_json='{"id":100,"node_id":"REL_100","draft":true,"tag_name":"v1.0.0","assets":['"${'$'}bad_size_asset"',{"id":502,"node_id":"RA_502","name":"PureStream-v1.0.0-universal-release.apk.sha256","size":96,"digest":"sha256:$shaSha"}]}'
              bad_sz_err="${'$'}(verify_draft_release_rest_json "${'$'}bad_draft_json" "jq大小校验测试" "v1.0.0" "100" "REL_100" "PureStream-v1.0.0-universal-release.apk" "501" "RA_501" "1234" "$apkSha" "true" "PureStream-v1.0.0-universal-release.apk.sha256" "502" "RA_502" "96" "$shaSha" "true" 2>&1 || true)"
              grep -Fq "字节大小不匹配" <<<"${'$'}bad_sz_err"
            done

            # 4. parse_joint_graphql_verification via jq: happy path with 3-level nested Tag -> Tag -> Tag -> Commit + aliased apkAssets/shaAssets + exact integer size
            outerTagOid="1111111111111111111111111111111111111111"
            ok_gql='{"data":{"repository":{"ref":{"target":{"__typename":"Tag","oid":"1111111111111111111111111111111111111111","target":{"__typename":"Tag","oid":"2222222222222222222222222222222222222222","target":{"__typename":"Tag","oid":"3333333333333333333333333333333333333333","target":{"__typename":"Commit","oid":"$commitSha"}}}}},"release":{"id":"REL_100","databaseId":100,"isDraft":false,"tagName":"v1.0.0","tagCommit":{"oid":"$commitSha"},"url":"https://github.com/test/stream/releases/tag/v1.0.0","apkAssets":{"totalCount":1,"pageInfo":{"hasNextPage":false},"nodes":[{"id":"RA_501","name":"PureStream-v1.0.0-universal-release.apk","size":1234,"digest":"sha256:$apkSha"}]},"shaAssets":{"totalCount":1,"pageInfo":{"hasNextPage":false},"nodes":[{"id":"RA_502","name":"PureStream-v1.0.0-universal-release.apk.sha256","size":96,"digest":"sha256:$shaSha"}]}}}}}'
            gql_out="${'$'}(parse_joint_graphql_verification "${'$'}ok_gql" "jq联合测试" "v1.0.0" "$commitSha" "${'$'}outerTagOid" "100" "REL_100" "PureStream-v1.0.0-universal-release.apk" "1234" "$apkSha" "RA_501" "false" "PureStream-v1.0.0-universal-release.apk.sha256" "96" "$shaSha" "RA_502" "false")"
            [[ "${'$'}gql_out" == ${'$'}'VERIFIED\tVERIFIED\thttps://github.com/test/stream/releases/tag/v1.0.0' ]]

            # 4b. parse_joint_graphql_verification via jq: MUST reject outer ref.target.oid swap (annotated -> lightweight tag on SAME commit!)
            lightweight_swap_gql='{"data":{"repository":{"ref":{"target":{"__typename":"Commit","oid":"$commitSha"}},"release":{"id":"REL_100","databaseId":100,"isDraft":false,"tagName":"v1.0.0","tagCommit":{"oid":"$commitSha"},"url":"https://github.com/test/stream/releases/tag/v1.0.0","apkAssets":{"totalCount":1,"pageInfo":{"hasNextPage":false},"nodes":[{"id":"RA_501","name":"PureStream-v1.0.0-universal-release.apk","size":1234,"digest":"sha256:$apkSha"}]},"shaAssets":{"totalCount":1,"pageInfo":{"hasNextPage":false},"nodes":[{"id":"RA_502","name":"PureStream-v1.0.0-universal-release.apk.sha256","size":96,"digest":"sha256:$shaSha"}]}}}}}'
            outer_swap_err="${'$'}(parse_joint_graphql_verification "${'$'}lightweight_swap_gql" "jq外层OID漂移测试" "v1.0.0" "$commitSha" "${'$'}outerTagOid" "100" "REL_100" "PureStream-v1.0.0-universal-release.apk" "1234" "$apkSha" "RA_501" "false" "PureStream-v1.0.0-universal-release.apk.sha256" "96" "$shaSha" "RA_502" "false" 2>&1 || true)"
            grep -Fq "外层对象 OID 已漂移" <<<"${'$'}outer_swap_err"

            # 4c. parse_joint_graphql_verification via jq: MUST reject missing/invalid expected_tag_outer_oid
            empty_outer_err="${'$'}(parse_joint_graphql_verification "${'$'}ok_gql" "jq空外层OID测试" "v1.0.0" "$commitSha" "" "100" "REL_100" "PureStream-v1.0.0-universal-release.apk" "1234" "$apkSha" "RA_501" "false" "PureStream-v1.0.0-universal-release.apk.sha256" "96" "$shaSha" "RA_502" "false" 2>&1 || true)"
            grep -Fq "缺少有效的期望标签外层对象 OID" <<<"${'$'}empty_outer_err"

            # 5. parse_joint_graphql_verification via jq: MUST reject unpeeled Tag leaf (__typename="Tag")
            unpeeled_gql='{"data":{"repository":{"ref":{"target":{"__typename":"Tag","oid":"1111111111111111111111111111111111111111","target":{"__typename":"Tag","oid":"$commitSha"}}},"release":{"id":"REL_100","databaseId":100,"isDraft":false,"tagName":"v1.0.0","tagCommit":{"oid":"$commitSha"},"url":"https://github.com/test/stream/releases/tag/v1.0.0","apkAssets":{"totalCount":1,"pageInfo":{"hasNextPage":false},"nodes":[{"id":"RA_501","name":"PureStream-v1.0.0-universal-release.apk","size":1234,"digest":"sha256:$apkSha"}]},"shaAssets":{"totalCount":1,"pageInfo":{"hasNextPage":false},"nodes":[{"id":"RA_502","name":"PureStream-v1.0.0-universal-release.apk.sha256","size":96,"digest":"sha256:$shaSha"}]}}}}}'
            unpeeled_err="${'$'}(parse_joint_graphql_verification "${'$'}unpeeled_gql" "jq深层标签测试" "v1.0.0" "$commitSha" "${'$'}outerTagOid" "100" "REL_100" "PureStream-v1.0.0-universal-release.apk" "1234" "$apkSha" "RA_501" "false" "PureStream-v1.0.0-universal-release.apk.sha256" "96" "$shaSha" "RA_502" "false" 2>&1 || true)"
            grep -Fq "远端标签嵌套层数超出支持范围，未能剥离至 Commit 对象" <<<"${'$'}unpeeled_err"

            # 6. parse_joint_graphql_verification via jq: MUST reject empty expected_apk_node_id EVEN when digest matches!
            empty_nid_err="${'$'}(parse_joint_graphql_verification "${'$'}ok_gql" "jq空节点ID测试" "v1.0.0" "$commitSha" "${'$'}outerTagOid" "100" "REL_100" "PureStream-v1.0.0-universal-release.apk" "1234" "$apkSha" "" "false" "PureStream-v1.0.0-universal-release.apk.sha256" "96" "$shaSha" "RA_502" "false" 2>&1 || true)"
            grep -Fq "缺少期望的 GraphQL node_id" <<<"${'$'}empty_nid_err"

            # 7. parse_joint_graphql_verification via jq: MUST reject mismatched node_id EVEN when digest matches!
            mismatch_nid_err="${'$'}(parse_joint_graphql_verification "${'$'}ok_gql" "jq错节点ID测试" "v1.0.0" "$commitSha" "${'$'}outerTagOid" "100" "REL_100" "PureStream-v1.0.0-universal-release.apk" "1234" "$apkSha" "RA_999" "false" "PureStream-v1.0.0-universal-release.apk.sha256" "96" "$shaSha" "RA_502" "false" 2>&1 || true)"
            grep -Fq "节点 ID 不匹配" <<<"${'$'}mismatch_nid_err"

            # 7b. parse_joint_graphql_verification via jq: MUST reject conflicting, missing, null, boolean, string, or float (1234.5 / 1234.0) size BEFORE digest AND BEFORE already_dl_ok=true!
            for bad_gql_apk in \
              '{"id":"RA_501","name":"PureStream-v1.0.0-universal-release.apk","size":999999,"digest":"sha256:$apkSha"}' \
              '{"id":"RA_501","name":"PureStream-v1.0.0-universal-release.apk","digest":"sha256:$apkSha"}' \
              '{"id":"RA_501","name":"PureStream-v1.0.0-universal-release.apk","size":null,"digest":"sha256:$apkSha"}' \
              '{"id":"RA_501","name":"PureStream-v1.0.0-universal-release.apk","size":true,"digest":"sha256:$apkSha"}' \
              '{"id":"RA_501","name":"PureStream-v1.0.0-universal-release.apk","size":"1234","digest":"sha256:$apkSha"}' \
              '{"id":"RA_501","name":"PureStream-v1.0.0-universal-release.apk","size":1234.5,"digest":"sha256:$apkSha"}' \
              '{"id":"RA_501","name":"PureStream-v1.0.0-universal-release.apk","size":1234.0,"digest":"sha256:$apkSha"}' \
              '{"id":"RA_501","name":"PureStream-v1.0.0-universal-release.apk","size":999999}'; do
              bad_gql='{"data":{"repository":{"ref":{"target":{"__typename":"Tag","oid":"1111111111111111111111111111111111111111","target":{"__typename":"Commit","oid":"$commitSha"}}},"release":{"id":"REL_100","databaseId":100,"isDraft":false,"tagName":"v1.0.0","tagCommit":{"oid":"$commitSha"},"url":"https://github.com/test/stream/releases/tag/v1.0.0","apkAssets":{"totalCount":1,"pageInfo":{"hasNextPage":false},"nodes":['"${'$'}bad_gql_apk"']},"shaAssets":{"totalCount":1,"pageInfo":{"hasNextPage":false},"nodes":[{"id":"RA_502","name":"PureStream-v1.0.0-universal-release.apk.sha256","size":96,"digest":"sha256:$shaSha"}]}}}}}'
              if parse_joint_graphql_verification "${'$'}bad_gql" "jq终态大小测试" "v1.0.0" "$commitSha" "${'$'}outerTagOid" "100" "REL_100" "PureStream-v1.0.0-universal-release.apk" "1234" "$apkSha" "RA_501" "true" "PureStream-v1.0.0-universal-release.apk.sha256" "96" "$shaSha" "RA_502" "true" >/dev/null 2>&1; then
                echo "FAIL: parse_joint_graphql_verification jq must reject bad size: ${'$'}bad_gql_apk" >&2
                exit 92
              fi
              bad_gql_sz_err="${'$'}(parse_joint_graphql_verification "${'$'}bad_gql" "jq终态大小测试" "v1.0.0" "$commitSha" "${'$'}outerTagOid" "100" "REL_100" "PureStream-v1.0.0-universal-release.apk" "1234" "$apkSha" "RA_501" "true" "PureStream-v1.0.0-universal-release.apk.sha256" "96" "$shaSha" "RA_502" "true" 2>&1 || true)"
              grep -Fq "字节大小不匹配" <<<"${'$'}bad_gql_sz_err"
            done

            # 7c. parse_joint_draft_graphql_verification via jq: MUST ALSO reject float 1234.0 / 1234.5 / missing / conflicting size!
            for bad_draft_gql_apk in \
              '{"id":"RA_501","name":"PureStream-v1.0.0-universal-release.apk","size":1234.0,"digest":"sha256:$apkSha"}' \
              '{"id":"RA_501","name":"PureStream-v1.0.0-universal-release.apk","size":1234.5,"digest":"sha256:$apkSha"}' \
              '{"id":"RA_501","name":"PureStream-v1.0.0-universal-release.apk","digest":"sha256:$apkSha"}' \
              '{"id":"RA_501","name":"PureStream-v1.0.0-universal-release.apk","size":999999}'; do
              bad_draft_gql='{"data":{"repository":{"ref":{"target":{"__typename":"Tag","oid":"1111111111111111111111111111111111111111","target":{"__typename":"Commit","oid":"$commitSha"}}}},"node":{"__typename":"Release","id":"REL_100","databaseId":100,"isDraft":true,"tagName":"v1.0.0","url":"https://github.com/test/stream/releases/tag/v1.0.0","apkAssets":{"totalCount":1,"pageInfo":{"hasNextPage":false},"nodes":['"${'$'}bad_draft_gql_apk"']},"shaAssets":{"totalCount":1,"pageInfo":{"hasNextPage":false},"nodes":[{"id":"RA_502","name":"PureStream-v1.0.0-universal-release.apk.sha256","size":96,"digest":"sha256:$shaSha"}]}}}}'
              if parse_joint_draft_graphql_verification "${'$'}bad_draft_gql" "jq草稿GQL大小测试" "v1.0.0" "$commitSha" "${'$'}outerTagOid" "100" "REL_100" "PureStream-v1.0.0-universal-release.apk" "1234" "$apkSha" "RA_501" "true" "PureStream-v1.0.0-universal-release.apk.sha256" "96" "$shaSha" "RA_502" "true" "0" >/dev/null 2>&1; then
                echo "FAIL: parse_joint_draft_graphql_verification jq must reject bad size: ${'$'}bad_draft_gql_apk" >&2
                exit 93
              fi
            done

            # 8. verify_published_release_patch_assets_if_present via jq: passes with both assets (including exact size), skips when omitted, rejects missing .sha256 or bad size
            patch_ok_json='{"id":100,"node_id":"REL_100","draft":false,"tag_name":"v1.0.0","assets":[{"id":501,"node_id":"RA_501","name":"PureStream-v1.0.0-universal-release.apk","size":1234,"digest":"sha256:$apkSha"},{"id":502,"node_id":"RA_502","name":"PureStream-v1.0.0-universal-release.apk.sha256","size":96,"digest":"sha256:$shaSha"}]}'
            verify_published_release_patch_assets_if_present "${'$'}patch_ok_json" "jq-PATCH测试" "v1.0.0" "100" "PureStream-v1.0.0-universal-release.apk" "501" "RA_501" "1234" "$apkSha" "PureStream-v1.0.0-universal-release.apk.sha256" "502" "RA_502" "96" "$shaSha"
            verify_published_release_patch_assets_if_present '{"id":100,"node_id":"REL_100","draft":false,"tag_name":"v1.0.0"}' "jq-PATCH缺assets" "v1.0.0" "100" "PureStream-v1.0.0-universal-release.apk" "501" "RA_501" "1234" "$apkSha" "PureStream-v1.0.0-universal-release.apk.sha256" "502" "RA_502" "96" "$shaSha"
            patch_missing_sha='{"id":100,"node_id":"REL_100","draft":false,"tag_name":"v1.0.0","assets":[{"id":501,"node_id":"RA_501","name":"PureStream-v1.0.0-universal-release.apk","size":1234,"digest":"sha256:$apkSha"}]}'
            patch_missing_err="${'$'}(verify_published_release_patch_assets_if_present "${'$'}patch_missing_sha" "jq-PATCH缺sha" "v1.0.0" "100" "PureStream-v1.0.0-universal-release.apk" "501" "RA_501" "1234" "$apkSha" "PureStream-v1.0.0-universal-release.apk.sha256" "502" "RA_502" "96" "$shaSha" 2>&1 || true)"
            grep -Fq "count=0" <<<"${'$'}patch_missing_err"
            for bad_patch_apk in \
              '{"id":501,"node_id":"RA_501","name":"PureStream-v1.0.0-universal-release.apk","size":999999,"digest":"sha256:$apkSha"}' \
              '{"id":501,"node_id":"RA_501","name":"PureStream-v1.0.0-universal-release.apk","size":1234.0,"digest":"sha256:$apkSha"}' \
              '{"id":501,"node_id":"RA_501","name":"PureStream-v1.0.0-universal-release.apk","digest":"sha256:$apkSha"}'; do
              bad_patch_json='{"id":100,"node_id":"REL_100","draft":false,"tag_name":"v1.0.0","assets":['"${'$'}bad_patch_apk"',{"id":502,"node_id":"RA_502","name":"PureStream-v1.0.0-universal-release.apk.sha256","size":96,"digest":"sha256:$shaSha"}]}'
              bad_patch_err="${'$'}(verify_published_release_patch_assets_if_present "${'$'}bad_patch_json" "jq-PATCH大小测试" "v1.0.0" "100" "PureStream-v1.0.0-universal-release.apk" "501" "RA_501" "1234" "$apkSha" "PureStream-v1.0.0-universal-release.apk.sha256" "502" "RA_502" "96" "$shaSha" 2>&1 || true)"
              grep -Fq "字节大小不匹配" <<<"${'$'}bad_patch_err"
            done

            # 9. evaluate_live_release_rest_json & evaluate_live_assets_array_json via jq: enforce exact integer size BEFORE digest (SIZE_CONFLICT -> UNKNOWN even with wrong digest!)
            wrongSha="ffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff"
            live_ok_json='{"id":100,"node_id":"REL_100","draft":false,"tag_name":"v1.0.0","html_url":"https://github.com/test/stream/releases/tag/v1.0.0","assets":[{"id":501,"node_id":"RA_501","name":"PureStream-v1.0.0-universal-release.apk","size":1234,"digest":"sha256:$apkSha"},{"id":502,"node_id":"RA_502","name":"PureStream-v1.0.0-universal-release.apk.sha256","size":96,"digest":"sha256:$shaSha"}]}'
            live_ok_out="${'$'}(evaluate_live_release_rest_json "${'$'}live_ok_json" "100" "REL_100" "v1.0.0" "PureStream-v1.0.0-universal-release.apk" "501" "RA_501" "1234" "$apkSha" "false" "PureStream-v1.0.0-universal-release.apk.sha256" "502" "RA_502" "96" "$shaSha" "false")"
            [[ "${'$'}(printf '%s\n' "${'$'}live_ok_out" | sed -n '1p')" == "PUBLIC_INTACT" ]]
            [[ "${'$'}(printf '%s\n' "${'$'}live_ok_out" | sed -n '2p')" == "VERIFIED" ]]
            [[ "${'$'}(printf '%s\n' "${'$'}live_ok_out" | sed -n '3p')" == "VERIFIED" ]]

            # Control: matching size + wrong digest MUST still yield PUBLIC_INCOMPLETE / MISMATCH
            live_digest_bad_json='{"id":100,"node_id":"REL_100","draft":false,"tag_name":"v1.0.0","html_url":"https://github.com/test/stream/releases/tag/v1.0.0","assets":[{"id":501,"node_id":"RA_501","name":"PureStream-v1.0.0-universal-release.apk","size":1234,"digest":"sha256:'"${'$'}wrongSha"'"},{"id":502,"node_id":"RA_502","name":"PureStream-v1.0.0-universal-release.apk.sha256","size":96,"digest":"sha256:$shaSha"}]}'
            live_digest_bad_out="${'$'}(evaluate_live_release_rest_json "${'$'}live_digest_bad_json" "100" "REL_100" "v1.0.0" "PureStream-v1.0.0-universal-release.apk" "501" "RA_501" "1234" "$apkSha" "false" "PureStream-v1.0.0-universal-release.apk.sha256" "502" "RA_502" "96" "$shaSha" "false")"
            [[ "${'$'}(printf '%s\n' "${'$'}live_digest_bad_out" | sed -n '1p')" == "PUBLIC_INCOMPLETE" ]]
            [[ "${'$'}(printf '%s\n' "${'$'}live_digest_bad_out" | sed -n '2p')" == "MISMATCH" ]]

            live_assets_file="${payloadOut.absolutePath}.live_assets.json"
            printf '[{"id":501,"node_id":"RA_501","name":"PureStream-v1.0.0-universal-release.apk","size":1234,"digest":"sha256:%s"},{"id":502,"node_id":"RA_502","name":"PureStream-v1.0.0-universal-release.apk.sha256","size":96,"digest":"sha256:%s"}]\n' "$apkSha" "$shaSha" > "${'$'}live_assets_file"
            live_arr_ok_out="${'$'}(evaluate_live_assets_array_json "${'$'}live_assets_file" "false" "PureStream-v1.0.0-universal-release.apk" "501" "RA_501" "1234" "$apkSha" "false" "PureStream-v1.0.0-universal-release.apk.sha256" "502" "RA_502" "96" "$shaSha" "false")"
            [[ "${'$'}(printf '%s\n' "${'$'}live_arr_ok_out" | sed -n '1p')" == "PUBLIC_INTACT" ]]

            printf '[{"id":501,"node_id":"RA_501","name":"PureStream-v1.0.0-universal-release.apk","size":1234,"digest":"sha256:%s"},{"id":502,"node_id":"RA_502","name":"PureStream-v1.0.0-universal-release.apk.sha256","size":96,"digest":"sha256:%s"}]\n' "${'$'}wrongSha" "$shaSha" > "${'$'}live_assets_file"
            live_arr_digest_bad_out="${'$'}(evaluate_live_assets_array_json "${'$'}live_assets_file" "false" "PureStream-v1.0.0-universal-release.apk" "501" "RA_501" "1234" "$apkSha" "false" "PureStream-v1.0.0-universal-release.apk.sha256" "502" "RA_502" "96" "$shaSha" "false")"
            [[ "${'$'}(printf '%s\n' "${'$'}live_arr_digest_bad_out" | sed -n '1p')" == "PUBLIC_INCOMPLETE" ]]
            [[ "${'$'}(printf '%s\n' "${'$'}live_arr_digest_bad_out" | sed -n '2p')" == "MISMATCH" ]]

            for bad_live_apk in \
              '{"id":501,"node_id":"RA_501","name":"PureStream-v1.0.0-universal-release.apk","size":999999,"digest":"sha256:$apkSha"}' \
              '{"id":501,"node_id":"RA_501","name":"PureStream-v1.0.0-universal-release.apk","size":999999,"digest":"sha256:'"${'$'}wrongSha"'"}' \
              '{"id":501,"node_id":"RA_501","name":"PureStream-v1.0.0-universal-release.apk","size":999999,"digest":"md5:notasha"}' \
              '{"id":501,"node_id":"RA_501","name":"PureStream-v1.0.0-universal-release.apk","digest":"sha256:'"${'$'}wrongSha"'"}' \
              '{"id":501,"node_id":"RA_501","name":"PureStream-v1.0.0-universal-release.apk","size":null,"digest":"sha256:'"${'$'}wrongSha"'"}' \
              '{"id":501,"node_id":"RA_501","name":"PureStream-v1.0.0-universal-release.apk","size":true,"digest":"sha256:'"${'$'}wrongSha"'"}' \
              '{"id":501,"node_id":"RA_501","name":"PureStream-v1.0.0-universal-release.apk","size":"1234","digest":"sha256:'"${'$'}wrongSha"'"}' \
              '{"id":501,"node_id":"RA_501","name":"PureStream-v1.0.0-universal-release.apk","size":1234.5,"digest":"sha256:'"${'$'}wrongSha"'"}' \
              '{"id":501,"node_id":"RA_501","name":"PureStream-v1.0.0-universal-release.apk","size":1234.0,"digest":"sha256:'"${'$'}wrongSha"'"}' \
              '{"id":501,"node_id":"RA_501","name":"PureStream-v1.0.0-universal-release.apk","size":999999}'; do
              bad_live_json='{"id":100,"node_id":"REL_100","draft":false,"tag_name":"v1.0.0","html_url":"https://github.com/test/stream/releases/tag/v1.0.0","assets":['"${'$'}bad_live_apk"',{"id":502,"node_id":"RA_502","name":"PureStream-v1.0.0-universal-release.apk.sha256","size":96,"digest":"sha256:$shaSha"}]}'
              bad_live_out="${'$'}(evaluate_live_release_rest_json "${'$'}bad_live_json" "100" "REL_100" "v1.0.0" "PureStream-v1.0.0-universal-release.apk" "501" "RA_501" "1234" "$apkSha" "true" "PureStream-v1.0.0-universal-release.apk.sha256" "502" "RA_502" "96" "$shaSha" "true")"
              [[ "${'$'}(printf '%s\n' "${'$'}bad_live_out" | sed -n '1p')" == "UNKNOWN" ]]
              [[ "${'$'}(printf '%s\n' "${'$'}bad_live_out" | sed -n '2p')" == "SIZE_CONFLICT" ]]
              grep -Fq "size_conflict" <<<"${'$'}(printf '%s\n' "${'$'}bad_live_out" | sed -n '6p')"

              printf '[%s,{"id":502,"node_id":"RA_502","name":"PureStream-v1.0.0-universal-release.apk.sha256","size":96,"digest":"sha256:%s"}]\n' "${'$'}bad_live_apk" "$shaSha" > "${'$'}live_assets_file"
              bad_arr_out="${'$'}(evaluate_live_assets_array_json "${'$'}live_assets_file" "false" "PureStream-v1.0.0-universal-release.apk" "501" "RA_501" "1234" "$apkSha" "true" "PureStream-v1.0.0-universal-release.apk.sha256" "502" "RA_502" "96" "$shaSha" "true")"
              [[ "${'$'}(printf '%s\n' "${'$'}bad_arr_out" | sed -n '1p')" == "UNKNOWN" ]]
              [[ "${'$'}(printf '%s\n' "${'$'}bad_arr_out" | sed -n '2p')" == "SIZE_CONFLICT" ]]
              grep -Fq "size_conflict" <<<"${'$'}(printf '%s\n' "${'$'}bad_arr_out" | sed -n '4p')"
            done

            echo "JQ_FALLBACK_ALL_OK"
        """.trimIndent()

        val res = runExec(
            workDir = tempFolder.root,
            command = listOf(File(jqOnlyBin, "bash").absolutePath, "-c", testDriver),
            extraEnv = mapOf("PATH" to jqOnlyBin.absolutePath)
        )
        assertEquals("Expected jq fallback path tests to pass cleanly:\n${res.output}", 0, res.exitCode)
        assertTrue("Expected JQ_FALLBACK_ALL_OK marker:\n${res.output}", res.output.contains("JQ_FALLBACK_ALL_OK"))
    }

    @Test
    fun `release lost-response upload with concurrent publish NEVER deletes published Release and reports exact live state`() {
        // Exact Codex Round 13 Finding #4 P1-1 Repro:
        // Subcase 1: .sha256 upload succeeds server-side with lost HTTP response; another maintainer
        // concurrently publishes draft Release 100 (draft=false); local script enters upload-failure
        // branch -> MUST exit non-zero, MUST NOT issue DELETE against the published Release, and
        // MUST perform read-only GET inspect reporting databaseId, nodeId, tagName, url, and draft=false!
        run {
            val env = createIsolatedRepo()
            val releaseStateFile = File(env.repoDir.parentFile, "r14_p1_1_state.txt").apply {
                writeText("missing\n")
            }
            val metaFile = File(env.repoDir.parentFile, "r14_p1_1_meta.txt").apply {
                writeText("REL_100|100|true\n")
            }
            val assetsStateFile = File(env.repoDir.parentFile, "r14_p1_1_assets.txt")

            val lostResponseAndConcurrentPublishHook = File(env.binDir, "r14_p1_1_lost_resp_publish.sh").apply {
                writeText(
                    """
                    #!/usr/bin/env bash
                    set -euo pipefail
                    # args: <target_rel_id> <asset_name> <input_file>
                    asset_name="${'$'}2"
                    input_file="${'$'}3"
                    fsize="${'$'}(wc -c < "${'$'}input_file" | tr -d ' ')"
                    if command -v sha256sum >/dev/null 2>&1; then
                      fsha="${'$'}(sha256sum "${'$'}input_file" | awk '{print tolower(${'$'}1)}')"
                    else
                      fsha="${'$'}(shasum -a 256 "${'$'}input_file" | awk '{print tolower(${'$'}1)}')"
                    fi
                    # 1. Server-side .sha256 upload actually succeeded before client lost response
                    printf '%s|502|%s|2026-12-22T00:05:00Z|%s\n' "${'$'}asset_name" "${'$'}fsize" "${'$'}fsha" >> "${assetsStateFile.absolutePath}"
                    # 2. Another maintainer concurrently publishes the draft (draft=false)
                    printf 'REL_100|100|false\n' > "${metaFile.absolutePath}"
                    """.trimIndent()
                )
                setExecutable(true)
            }

            val res = runLocalCiRelease(
                env,
                ghReleaseState = "missing",
                "v1.0.0",
                "--skip-tests",
                "--allow-debug-sign",
                extraEnv = mapOf(
                    "STUB_GH_RELEASE_STATE_FILE" to releaseStateFile.absolutePath,
                    "STUB_GH_RELEASE_META_FILE" to metaFile.absolutePath,
                    "STUB_GH_ASSETS_STATE_FILE" to assetsStateFile.absolutePath,
                    "STUB_GH_FAIL_SECOND_UPLOAD" to "true",
                    "STUB_GH_ON_UPLOAD_FAIL_SCRIPT" to lostResponseAndConcurrentPublishHook.absolutePath
                )
            )

            assertNotEquals("Expected non-zero exit on lost-response .sha256 upload", 0, res.exitCode)
            assertFalse("Must NEVER print 本机发版完成 on lost-response upload:\n${res.output}", res.output.contains("本机发版完成"))
            val ghCalls = env.ghLog.readText()
            assertFalse(
                "CRITICAL P1-1: MUST NEVER issue DELETE against concurrently published Release 100:\n$ghCalls",
                ghCalls.contains("api -X DELETE")
            )
            assertFalse("PATCH must NOT run from local failure path:\n$ghCalls", ghCalls.contains("api -X PATCH"))
            assertTrue(
                "Expected read-only GET repos/test/stream/releases/100 to inspect live draft state:\n$ghCalls",
                ghCalls.contains("api --hostname github.com -H Accept: application/vnd.github+json repos/test/stream/releases/100")
            )
            assertEquals("Published Release MUST remain intact (exists)", "exists", releaseStateFile.readText().trim())
            assertEquals("Published Release meta MUST remain draft=false", "REL_100|100|false", metaFile.readText().trim())
            assertTrue(
                "Output MUST loudly warn about concurrent publish with databaseId, nodeId, tagName, url, and draft=false:\n${res.output}",
                res.output.contains("已被并发发布") &&
                    res.output.contains("databaseId=100") &&
                    res.output.contains("nodeId=REL_100") &&
                    res.output.contains("tagName=v1.0.0") &&
                    res.output.contains("draft=false") &&
                    res.output.contains("https://github.com/test/stream/releases/tag/v1.0.0")
            )
        }

        // Subcase 2: Read-only GET inspect itself fails (HTTP 503) during upload-failure handling ->
        // MUST still NEVER issue DELETE and MUST report databaseId, nodeId, and manual inspect command!
        run {
            val env = createIsolatedRepo()
            val releaseStateFile = File(env.repoDir.parentFile, "r14_p1_1_getfail_state.txt").apply {
                writeText("missing\n")
            }
            val res = runLocalCiRelease(
                env,
                ghReleaseState = "missing",
                "v1.0.0",
                "--skip-tests",
                "--allow-debug-sign",
                extraEnv = mapOf(
                    "STUB_GH_RELEASE_STATE_FILE" to releaseStateFile.absolutePath,
                    "STUB_GH_FAIL_SECOND_UPLOAD" to "true",
                    "STUB_GH_FAIL_DRAFT_GET_CODE" to "503"
                )
            )
            assertNotEquals("Expected non-zero exit when upload and inspect GET both fail", 0, res.exitCode)
            val ghCalls = env.ghLog.readText()
            assertFalse("MUST NEVER issue DELETE when read-only GET fails:\n$ghCalls", ghCalls.contains("api -X DELETE"))
            assertEquals("Remote object MUST be preserved intact", "exists", releaseStateFile.readText().trim())
            assertTrue(
                "Output MUST preserve remote object and report databaseId, nodeId, and manual inspect command:\n${res.output}",
                res.output.contains("databaseId=100") &&
                    res.output.contains("nodeId=REL_100") &&
                    res.output.contains("gh api --hostname github.com repos/test/stream/releases/100")
            )
        }
    }

    @Test
    fun `release runs pre-publish tag check BEFORE final draft GET catches deletion during ls-remote and validates PATCH assets`() {
        val realGit = runExec(tempFolder.root, listOf("which", "git")).output.trim().ifBlank { "/usr/bin/git" }

        // Exact Codex Round 13 Finding #4 P1-2 Repro — Subcase 1:
        // During pre-publish `git ls-remote` (after both APK & .sha256 uploads), a concurrent actor
        // deletes .sha256 from draft Release 100. Because pre-publish `verify_release_tag_integrity`
        // runs BEFORE the final draft `GET /releases/100`, the immediately following final draft `GET`
        // catches the missing .sha256 and `PATCH {"draft":false}` is NEVER sent!
        run {
            val env = createIsolatedRepo()
            val releaseStateFile = File(env.repoDir.parentFile, "r14_p1_2_del_sha_state.txt").apply {
                writeText("missing\n")
            }
            val metaFile = File(env.repoDir.parentFile, "r14_p1_2_del_sha_meta.txt").apply {
                writeText("REL_100|100|true\n")
            }
            val assetsStateFile = File(env.repoDir.parentFile, "r14_p1_2_del_sha_assets.txt")
            val hookFiredMarker = File(env.repoDir.parentFile, "r14_p1_2_ls_remote_fired.marker")
            val draftGetSeenBeforeLsRemoteMarker = File(env.repoDir.parentFile, "r14_p1_2_get_seen_before_ls_remote.marker")

            val gitWrapDir = tempFolder.newFolder("r14_p1_2_git_wrap_${System.nanoTime()}")
            File(gitWrapDir, "git").apply {
                writeText(
                    """
                    #!/usr/bin/env bash
                    set -euo pipefail
                    if [[ "${'$'}{1:-}" == "ls-remote" && ! -f "${hookFiredMarker.absolutePath}" && -f "${env.ghLog.absolutePath}" ]] && \
                       grep -q '/releases/100/assets?name=PureStream-v1.0.0-universal-release.apk.sha256' "${env.ghLog.absolutePath}"; then
                      touch "${hookFiredMarker.absolutePath}"
                      if grep -q 'api --hostname github.com -H Accept: application/vnd.github+json repos/test/stream/releases/100' "${env.ghLog.absolutePath}"; then
                        touch "${draftGetSeenBeforeLsRemoteMarker.absolutePath}"
                      fi
                      # Delete .sha256 (asset 502) from draft Release 100 during pre-publish git ls-remote!
                      awk -F'|' '${'$'}2 != "502"' "${assetsStateFile.absolutePath}" > "${assetsStateFile.absolutePath}.tmp" || true
                      mv "${assetsStateFile.absolutePath}.tmp" "${assetsStateFile.absolutePath}"
                    fi
                    exec "$realGit" "$@"
                    """.trimIndent()
                )
                setExecutable(true)
            }

            val currentPath = System.getenv("PATH").orEmpty()
            val res = runLocalCiRelease(
                env,
                ghReleaseState = "missing",
                "v1.0.0",
                "--skip-tests",
                "--allow-debug-sign",
                extraEnv = mapOf(
                    "PATH" to "${gitWrapDir.absolutePath}:${env.binDir.absolutePath}:$currentPath",
                    "STUB_GH_RELEASE_STATE_FILE" to releaseStateFile.absolutePath,
                    "STUB_GH_RELEASE_META_FILE" to metaFile.absolutePath,
                    "STUB_GH_ASSETS_STATE_FILE" to assetsStateFile.absolutePath
                )
            )

            assertTrue("Expected pre-publish git ls-remote hook to have fired after both uploads", hookFiredMarker.isFile)
            assertFalse(
                "Pre-publish git ls-remote MUST run BEFORE the final draft GET (not after it!)",
                draftGetSeenBeforeLsRemoteMarker.isFile
            )
            assertNotEquals("Expected non-zero exit when .sha256 was deleted during pre-publish git ls-remote", 0, res.exitCode)
            assertFalse("Must NEVER print 本机发版完成 when .sha256 disappeared before publish:\n${res.output}", res.output.contains("本机发版完成"))
            val ghCalls = env.ghLog.readText()
            assertFalse(
                "CRITICAL P1-2: PATCH {\"draft\":false} MUST NEVER be sent when .sha256 was deleted during pre-publish git ls-remote:\n$ghCalls",
                ghCalls.contains("api -X PATCH")
            )
            assertFalse("MUST NEVER issue unguarded DELETE:\n$ghCalls", ghCalls.contains("api -X DELETE"))
            assertEquals("Draft MUST remain unpublished (draft=true)", "REL_100|100|true", metaFile.readText().trim())
            assertTrue(
                "Output MUST report missing .sha256 asset (count=0):\n${res.output}",
                res.output.contains("PureStream-v1.0.0-universal-release.apk.sha256") && res.output.contains("count=0")
            )
        }

        // Subcase 2: Happy-path exact event timeline verification —
        // ZERO intervening `git ls-remote` calls between the final draft `GET /releases/100` and `PATCH /releases/100`!
        run {
            val env = createIsolatedRepo()
            val timelineLog = File(env.repoDir.parentFile, "r14_p1_2_timeline.log")

            val gitWrapDir = tempFolder.newFolder("r14_p1_2_timeline_git_${System.nanoTime()}")
            File(gitWrapDir, "git").apply {
                writeText(
                    """
                    #!/usr/bin/env bash
                    set -euo pipefail
                    if [[ "${'$'}{1:-}" == "ls-remote" ]]; then
                      printf 'GIT_LS_REMOTE\n' >> "${timelineLog.absolutePath}"
                    fi
                    exec "$realGit" "$@"
                    """.trimIndent()
                )
                setExecutable(true)
            }
            val ghWrapDir = tempFolder.newFolder("r14_p1_2_timeline_gh_${System.nanoTime()}")
            File(ghWrapDir, "gh").apply {
                writeText(
                    """
                    #!/usr/bin/env bash
                    set -euo pipefail
                    printf 'GH:%s\n' "$*" >> "${timelineLog.absolutePath}"
                    exec "${File(env.binDir, "gh").absolutePath}" "$@"
                    """.trimIndent()
                )
                setExecutable(true)
            }

            val currentPath = System.getenv("PATH").orEmpty()
            val res = runLocalCiRelease(
                env,
                ghReleaseState = "missing",
                "v1.0.0",
                "--skip-tests",
                "--allow-debug-sign",
                "--publish",
                "--confirm-exclusive-writer",
                extraEnv = mapOf(
                    "PATH" to "${gitWrapDir.absolutePath}:${ghWrapDir.absolutePath}:${env.binDir.absolutePath}:$currentPath"
                )
            )
            assertEquals("Expected happy-path fresh create to succeed:\n${res.output}", 0, res.exitCode)
            val events = timelineLog.readLines().filter { it.isNotBlank() }
            val shaUploadIdx = events.indexOfFirst { it.contains("GH:api -X POST") && it.contains(".sha256") }
            val draftGetIdx = events.indexOfLast { it.contains("GH:api --hostname github.com -H Accept: application/vnd.github+json repos/test/stream/releases/100") }
            val patchIdx = events.indexOfFirst { it.contains("GH:api -X PATCH") && it.contains("repos/test/stream/releases/100") }
            val prePublishLsRemoteIdx = events.withIndex()
                .firstOrNull { (i, line) -> i > shaUploadIdx && i < draftGetIdx && line == "GIT_LS_REMOTE" }
                ?.index ?: -1

            assertTrue("Expected pre-publish git ls-remote AFTER .sha256 upload and BEFORE final draft GET:\n${events.joinToString("\n")}", prePublishLsRemoteIdx in (shaUploadIdx + 1) until draftGetIdx)
            assertEquals(
                "PATCH {\"draft\":false} MUST immediately follow the final draft GET with ZERO intervening git ls-remote or gh calls:\n${events.joinToString("\n")}",
                draftGetIdx + 1,
                patchIdx
            )
        }

        // Subcase 3: If PATCH response includes an `assets` array missing `.sha256`, script rejects it immediately!
        run {
            val env = createIsolatedRepo()
            val assetsStateFile = File(env.repoDir.parentFile, "r14_p1_2_patch_assets.txt")
            val dropShaOnPatchHook = File(env.binDir, "r14_p1_2_drop_sha_on_patch.sh").apply {
                writeText(
                    """
                    #!/usr/bin/env bash
                    set -euo pipefail
                    awk -F'|' '${'$'}2 != "502"' "${'$'}2" > "${'$'}2.tmp" || true
                    mv "${'$'}2.tmp" "${'$'}2"
                    """.trimIndent()
                )
                setExecutable(true)
            }
            val res = runLocalCiRelease(
                env,
                ghReleaseState = "missing",
                "v1.0.0",
                "--skip-tests",
                "--allow-debug-sign",
                "--publish",
                "--confirm-exclusive-writer",
                extraEnv = mapOf(
                    "STUB_GH_ASSETS_STATE_FILE" to assetsStateFile.absolutePath,
                    "STUB_GH_ON_PATCH_SCRIPT" to dropShaOnPatchHook.absolutePath
                )
            )
            assertNotEquals("Expected non-zero exit when PATCH response assets array misses .sha256", 0, res.exitCode)
            assertFalse("Must NEVER print 本机发版完成 when PATCH response misses .sha256:\n${res.output}", res.output.contains("本机发版完成"))
            assertTrue(
                "Output MUST report PATCH response asset verification failure:\n${res.output}",
                res.output.contains("PATCH 响应") && res.output.contains("count=0")
            )
            val ghCalls = env.ghLog.readText()
            assertFalse("Should fail immediately on PATCH response check before calling GraphQL:\n$ghCalls", ghCalls.contains("api graphql"))
        }
    }

    @Test
    fun `release exclusive publish lock blocks concurrent second publisher before remote mutation and releases cleanly on success or failure`() {
        // Subcase 1: Pre-existing lock in bareOriginDir blocks publisher immediately BEFORE build/remote mutations
        // AND does NOT remove the pre-existing lock owned by another publisher!
        run {
            val env = createIsolatedRepo()
            val preExistingLock = File(env.bareOriginDir, ".purestream-release-lock-v1.0.0").apply { mkdirs() }
            File(preExistingLock, "owner").writeText("pid=99999\nhost=other-host\ntag=v1.0.0\n")

            val res = runLocalCiRelease(
                env,
                ghReleaseState = "missing",
                "v1.0.0",
                "--skip-tests",
                "--allow-debug-sign"
            )
            assertNotEquals("Expected non-zero exit when exclusive publish lock is already held", 0, res.exitCode)
            assertTrue(
                "Output MUST report exclusive lock contention:\n${res.output}",
                res.output.contains("错误：检测到并发发布锁已占用") && res.output.contains(".purestream-release-lock-v1.0.0")
            )
            assertFalse("gradlew MUST NOT run when lock is held", env.gradlewLog.exists())
            assertFalse("gh MUST NOT run when lock is held", env.ghLog.exists())
            assertEquals("Remote must NOT receive any tag when lock is held", "", git(env.bareOriginDir, "ls-remote", "--tags", ".", "refs/tags/v1.0.0"))
            assertTrue("Blocked publisher MUST NOT delete another publisher's lock directory", preExistingLock.isDirectory)
            assertTrue("Owner marker inside pre-existing lock MUST remain untouched", File(preExistingLock, "owner").isFile)
        }

        // Subcase 2: PURESTREAM_RELEASE_LOCK_DIR override blocks BOTH fresh create and --replace-assets,
        // and cleanly releases the lock on both normal completion AND failure!
        run {
            val env = createIsolatedRepo()
            git(env.repoDir, "tag", "-a", "v1.0.0", "-m", "Release v1.0.0")
            git(env.repoDir, "push", "origin", "v1.0.0")
            val customLockDir = tempFolder.newFolder("r14_custom_locks_${System.nanoTime()}")
            val lockEntry = File(customLockDir, "v1.0.0.lock").apply { mkdirs() }

            val blockedReplace = runLocalCiRelease(
                env,
                ghReleaseState = "exists",
                "v1.0.0",
                "--skip-tests",
                "--allow-debug-sign",
                "--replace-assets",
                extraEnv = mapOf("PURESTREAM_RELEASE_LOCK_DIR" to customLockDir.absolutePath)
            )
            assertNotEquals("Expected --replace-assets to abort when custom lock is held", 0, blockedReplace.exitCode)
            assertTrue(blockedReplace.output.contains("错误：检测到并发发布锁已占用"))
            assertFalse("gradlew MUST NOT run on locked --replace-assets", env.gradlewLog.exists())
            assertFalse("gh MUST NOT run on locked --replace-assets", env.ghLog.exists())
            assertTrue("Blocked --replace-assets MUST NOT remove existing lock", lockEntry.isDirectory)

            // Remove manual lock -> run a failing release -> verify lock is cleanly released on failure!
            assertTrue(lockEntry.delete())
            val failingRes = runLocalCiRelease(
                env,
                ghReleaseState = "exists",
                "v1.0.0",
                "--skip-tests",
                "--allow-debug-sign",
                "--replace-assets",
                extraEnv = mapOf(
                    "PURESTREAM_RELEASE_LOCK_DIR" to customLockDir.absolutePath,
                    "STUB_GH_FAIL_FIRST_UPLOAD" to "true"
                )
            )
            assertNotEquals("Expected failing upload run to exit non-zero", 0, failingRes.exitCode)
            assertFalse("Lock MUST be cleanly released after failed run", lockEntry.exists())
        }

        // Subcase 3: Live multi-clone contention — Publisher 1 holds shared bareOriginDir lock while creating
        // Release 100; a concurrent Publisher 2 from a second clone targeting the SAME bareOriginDir is
        // blocked immediately with ZERO remote mutations; after Publisher 1 completes, lock is cleanly released!
        run {
            val env = createIsolatedRepo()
            val secondClone = tempFolder.newFolder("r14_second_clone_${System.nanoTime()}")
            git(secondClone, "clone", env.bareOriginDir.absolutePath, ".")
            git(secondClone, "config", "user.name", "Second Maintainer")
            git(secondClone, "config", "user.email", "second@purestream.local")
            val secondOutputFile = File(env.repoDir.parentFile, "r14_second_publisher.out")
            val secondExitFile = File(env.repoDir.parentFile, "r14_second_publisher.exit")
            val lockSeenMidFlight = File(env.repoDir.parentFile, "r14_lock_seen_midflight.marker")

            val concurrentSecondPublisherHook = File(env.binDir, "r14_spawn_second_publisher.sh").apply {
                writeText(
                    """
                    #!/usr/bin/env bash
                    set -euo pipefail
                    if [[ -d "${env.bareOriginDir.absolutePath}/.purestream-release-lock-v1.0.0" && -f "${env.bareOriginDir.absolutePath}/.purestream-release-lock-v1.0.0/owner" ]]; then
                      touch "${lockSeenMidFlight.absolutePath}"
                    fi
                    set +e
                    (
                      cd "${secondClone.absolutePath}"
                      ./scripts/local-ci.sh release v1.0.0 --skip-tests --allow-debug-sign > "${secondOutputFile.absolutePath}" 2>&1
                    )
                    echo "${'$'}?" > "${secondExitFile.absolutePath}"
                    """.trimIndent()
                )
                setExecutable(true)
            }

            val res = runLocalCiRelease(
                env,
                ghReleaseState = "missing",
                "v1.0.0",
                "--skip-tests",
                "--allow-debug-sign",
                extraEnv = mapOf(
                    "STUB_GH_ON_CREATE_SCRIPT" to concurrentSecondPublisherHook.absolutePath
                )
            )
            assertEquals("Expected Publisher 1 to succeed cleanly:\n${res.output}", 0, res.exitCode)
            assertTrue("Expected exclusive lock + owner file to exist mid-flight during draft creation", lockSeenMidFlight.isFile)
            assertNotEquals("Expected concurrent Publisher 2 to fail with non-zero exit", "0", secondExitFile.readText().trim())
            val secondOut = secondOutputFile.readText()
            assertTrue(
                "Expected Publisher 2 to be blocked by shared exclusive lock:\n$secondOut",
                secondOut.contains("错误：检测到并发发布锁已占用")
            )
            assertFalse(
                "Exclusive lock MUST be cleanly released after Publisher 1 completes",
                File(env.bareOriginDir, ".purestream-release-lock-v1.0.0").exists()
            )
        }
    }

    @Test
    fun `release rejects remote 6-level nested tag or mismatched remote outer tag OID BEFORE any build or remote modification`() {
        fun createNestedAnnotatedTag(repoDir: File, finalTagName: String, commitSha: String, depth: Int): String {
            var targetOid = commitSha
            for (level in 1..depth) {
                val tmpTag = "tmp-p2-1-lvl-$level"
                git(repoDir, "tag", "-a", tmpTag, "-m", "Nested tag level $level", targetOid)
                targetOid = git(repoDir, "rev-parse", "refs/tags/$tmpTag")
                git(repoDir, "tag", "-d", tmpTag)
            }
            git(repoDir, "update-ref", "refs/tags/$finalTagName", targetOid)
            return targetOid
        }

        // Exact Codex Round 13 Finding #4 P2-1 Repro — Subcase 1:
        // Local tag is 1-level annotated tag pointing to BUILD_COMMIT (oid = L);
        // Remote tag is 6-level nested annotated tag pointing to the SAME BUILD_COMMIT (oid = R != L)!
        // Script MUST abort in preflight BEFORE build or ANY gh POST/PATCH/DELETE calls (on BOTH fresh create & --replace-assets)!
        for ((label, ghState, extraArgs) in listOf(
            Triple("fresh-create", "missing", emptyList<String>()),
            Triple("replace-assets", "exists", listOf("--replace-assets"))
        )) {
            val env = createIsolatedRepo()
            git(env.repoDir, "tag", "-a", "v1.0.0", "-m", "Local 1-level tag", env.commitA)
            val localOuterOid = git(env.repoDir, "rev-parse", "refs/tags/v1.0.0")

            val sideClone = tempFolder.newFolder("r14_p2_1_remote6_${label}_${System.nanoTime()}")
            git(sideClone, "clone", env.bareOriginDir.absolutePath, ".")
            git(sideClone, "config", "user.name", "Other Maintainer")
            git(sideClone, "config", "user.email", "other@purestream.local")
            val remoteOuterOid = createNestedAnnotatedTag(sideClone, "v1.0.0", env.commitA, depth = 6)
            git(sideClone, "push", "origin", "refs/tags/v1.0.0")
            assertNotEquals("Local 1-level OID and remote 6-level OID must differ", localOuterOid, remoteOuterOid)
            assertEquals("Both tags peel to the exact same commitA", env.commitA, git(sideClone, "rev-parse", "refs/tags/v1.0.0^{commit}"))

            val args = arrayOf("v1.0.0", "--skip-tests", "--allow-debug-sign") + extraArgs.toTypedArray()
            val res = runLocalCiRelease(
                env,
                ghReleaseState = ghState,
                *args
            )
            assertNotEquals("Expected non-zero exit ($label) when remote 6-level tag outer OID differs from local 1-level tag", 0, res.exitCode)
            assertTrue(
                "Output ($label) MUST report mismatched outer tag OIDs ($remoteOuterOid vs $localOuterOid):\n${res.output}",
                res.output.contains("外层对象") && res.output.contains(remoteOuterOid) && res.output.contains(localOuterOid)
            )
            assertFalse("gradlew MUST NOT run ($label) when remote outer tag OID mismatches local tag", env.gradlewLog.exists())
            assertFalse("gh MUST NOT run ($label) when remote outer tag OID mismatches local tag", env.ghLog.exists())
        }

        // Subcase 2: Remote-only 6-level nested annotated tag (local tag absent!) pointing to BUILD_COMMIT ->
        // Script fetches ONLY into FETCH_HEAD (without mutating local refs/tags), detects depth > 5,
        // and aborts BEFORE build or ANY gh POST/PATCH/DELETE calls!
        run {
            val env = createIsolatedRepo()
            val sideClone = tempFolder.newFolder("r14_p2_1_remote_only_6_${System.nanoTime()}")
            git(sideClone, "clone", env.bareOriginDir.absolutePath, ".")
            git(sideClone, "config", "user.name", "Other Maintainer")
            git(sideClone, "config", "user.email", "other@purestream.local")
            createNestedAnnotatedTag(sideClone, "v1.0.0", env.commitA, depth = 6)
            git(sideClone, "push", "origin", "refs/tags/v1.0.0")

            val res = runLocalCiRelease(
                env,
                ghReleaseState = "missing",
                "v1.0.0",
                "--skip-tests",
                "--allow-debug-sign"
            )
            assertNotEquals("Expected non-zero exit for remote-only 6-level nested tag", 0, res.exitCode)
            assertTrue(
                "Output MUST report tag nesting depth exceeded for remote tag:\n${res.output}",
                res.output.contains("远端标签 v1.0.0") && res.output.contains("嵌套层数超出支持上限")
            )
            assertFalse("gradlew MUST NOT run for remote-only 6-level tag", env.gradlewLog.exists())
            assertFalse("gh MUST NOT run for remote-only 6-level tag", env.ghLog.exists())
            assertEquals("Local refs/tags MUST NOT be mutated when preflight rejects remote tag", "", git(env.repoDir, "tag", "-l", "v1.0.0"))
        }

        // Subcase 3 (Positive control): Remote-only valid 2-level nested annotated tag (local tag absent!) ->
        // Preflight verifies depth <= 5 via FETCH_HEAD, syncs local tag to the EXACT same outer OID, and succeeds!
        run {
            val env = createIsolatedRepo()
            val sideClone = tempFolder.newFolder("r14_p2_1_remote_only_2_ok_${System.nanoTime()}")
            git(sideClone, "clone", env.bareOriginDir.absolutePath, ".")
            git(sideClone, "config", "user.name", "Other Maintainer")
            git(sideClone, "config", "user.email", "other@purestream.local")
            val remoteOuterOid = createNestedAnnotatedTag(sideClone, "v1.0.0", env.commitA, depth = 2)
            git(sideClone, "push", "origin", "refs/tags/v1.0.0")

            val res = runLocalCiRelease(
                env,
                ghReleaseState = "missing",
                "v1.0.0",
                "--skip-tests",
                "--allow-debug-sign",
                "--publish",
                "--confirm-exclusive-writer"
            )
            assertEquals("Expected remote-only 2-level nested tag to sync and publish cleanly:\n${res.output}", 0, res.exitCode)
            assertTrue(res.output.contains("==> 本机发版完成：https://github.com/test/stream/releases/tag/v1.0.0"))
            assertEquals(
                "Local tag MUST be synced to exact verified remote outer OID",
                remoteOuterOid,
                git(env.repoDir, "rev-parse", "refs/tags/v1.0.0")
            )
        }
    }

    @Test
    fun `release default exclusive publish lock blocks concurrent independent clones targeting the same HTTPS or SSH remote repo`() {
        // Exact Codex Round 14 Finding #4 P1-1 Repro:
        // Two (or more) independent clones targeting the SAME HTTPS/SSH remote repository WITHOUT
        // PURESTREAM_RELEASE_LOCK_DIR MUST compute the exact same user-private cross-clone lock path,
        // block the second clone while the first holds the lock (preserving draft=true on remote),
        // and cleanly release the lock on normal completion AND failure!

        // Subcase 1: Direct default lock path equivalence across HTTPS, uppercase/trailing-slash HTTPS,
        // SCP-style SSH, and ssh://ssh.github.com:443 URLs (and distinctness across different repos/tags).
        run {
            val scriptFile = locateLocalCiScript()
            val helperScript = File(tempFolder.root, "r15_p1_1_helpers_${System.nanoTime()}.sh")
            val helperLines = scriptFile.readLines().takeWhile { !it.startsWith("CMD=") }
            helperScript.writeText(helperLines.joinToString("\n") + "\n")

            val uniqueOrg = "lock-org-${System.nanoTime()}"
            val driver = """
                set -euo pipefail
                unset PURESTREAM_RELEASE_LOCK_DIR
                source "${helperScript.absolutePath}"

                resolve_for_url() {
                  local url="${'$'}1"
                  local tag="${'$'}2"
                  PINNED_ORIGIN_FETCH_URL="${'$'}url"
                  PINNED_ORIGIN_PUSH_URL="${'$'}url"
                  PINNED_GH_HOST=""
                  PINNED_GH_OWNER_REPO=""
                  local parsed=""
                  if parsed="${'$'}(parse_remote_host_and_repo "${'$'}url" 2>/dev/null || true)"; then
                    if [[ -n "${'$'}parsed" ]]; then
                      IFS='|' read -r PINNED_GH_HOST PINNED_GH_OWNER_REPO <<<"${'$'}parsed"
                    fi
                  fi
                  resolve_release_publish_lock_path "${'$'}tag"
                }

                p_https_git="${'$'}(resolve_for_url "https://github.com/${uniqueOrg}/PureStream.git" "v1.0.0")"
                p_https_upper="${'$'}(resolve_for_url "https://GITHUB.COM/${uniqueOrg.uppercase()}/purestream/" "v1.0.0")"
                p_ssh_scp="${'$'}(resolve_for_url "git@github.com:${uniqueOrg}/PureStream.git" "v1.0.0")"
                p_ssh_alt="${'$'}(resolve_for_url "ssh://git@ssh.github.com:443/${uniqueOrg}/purestream" "v1.0.0")"
                p_other_repo="${'$'}(resolve_for_url "https://github.com/${uniqueOrg}/other-repo.git" "v1.0.0")"
                p_other_tag="${'$'}(resolve_for_url "https://github.com/${uniqueOrg}/PureStream.git" "v1.0.1")"

                [[ "${'$'}p_https_git" == "${'$'}p_https_upper" ]]
                [[ "${'$'}p_https_git" == "${'$'}p_ssh_scp" ]]
                [[ "${'$'}p_https_git" == "${'$'}p_ssh_alt" ]]
                [[ "${'$'}p_https_git" != "${'$'}p_other_repo" ]]
                [[ "${'$'}p_https_git" != "${'$'}p_other_tag" ]]

                lock_parent="${'$'}(dirname "${'$'}p_https_git")"
                [[ "${'$'}(basename "${'$'}lock_parent")" == "purestream-release-locks-${'$'}(id -u)" ]]
                perms="${'$'}(stat -f '%Lp' "${'$'}lock_parent" 2>/dev/null || stat -c '%a' "${'$'}lock_parent")"
                [[ "${'$'}perms" == "700" ]]

                echo "LOCK_PATH=${'$'}p_https_git"
            """.trimIndent()

            val res = runExec(tempFolder.root, listOf("bash", "-c", driver))
            assertEquals("Expected cross-clone lock path normalization to pass:\n${res.output}", 0, res.exitCode)
            assertTrue("Expected LOCK_PATH output:\n${res.output}", res.output.contains("LOCK_PATH="))
        }

        // Subcase 2: Live end-to-end contention across THREE completely independent clones (2 HTTPS + 1 SSH)
        // targeting the exact same remote GitHub repository with NO PURESTREAM_RELEASE_LOCK_DIR set!
        run {
            val env = createIsolatedRepo()
            val nonce = System.nanoTime()
            val remoteHttpsUrl = "https://github.com/p1-1-owner-$nonce/stream.git"
            val remoteSshUrl = "git@github.com:p1-1-owner-$nonce/stream.git"

            val clone2 = tempFolder.newFolder("r15_p1_1_clone2_https_$nonce")
            git(clone2, "clone", env.bareOriginDir.absolutePath, ".")
            git(clone2, "config", "user.name", "Clone 2 Maintainer")
            git(clone2, "config", "user.email", "clone2@purestream.local")

            val clone3Ssh = tempFolder.newFolder("r15_p1_1_clone3_ssh_$nonce")
            git(clone3Ssh, "clone", env.bareOriginDir.absolutePath, ".")
            git(clone3Ssh, "config", "user.name", "Clone 3 Maintainer")
            git(clone3Ssh, "config", "user.email", "clone3@purestream.local")

            // Point all three independent clones to the SAME remote repo (Clone 1 & 2 HTTPS, Clone 3 SSH)
            git(env.repoDir, "remote", "set-url", "origin", remoteHttpsUrl)
            git(clone2, "remote", "set-url", "origin", remoteHttpsUrl)
            git(clone3Ssh, "remote", "set-url", "origin", remoteSshUrl)

            val gitShimDir = createGitOriginTransportShim(env)
            val currentPath = System.getenv("PATH").orEmpty()
            val sharedPath = "${gitShimDir.absolutePath}:${env.binDir.absolutePath}:$currentPath"

            val releaseStateFile = File(env.repoDir.parentFile, "r15_p1_1_state.txt").apply { writeText("missing\n") }
            val metaFile = File(env.repoDir.parentFile, "r15_p1_1_meta.txt").apply { writeText("REL_100|100|true\n") }
            val assetsStateFile = File(env.repoDir.parentFile, "r15_p1_1_assets.txt")

            val clone2Out = File(env.repoDir.parentFile, "r15_p1_1_clone2.out")
            val clone2Exit = File(env.repoDir.parentFile, "r15_p1_1_clone2.exit")
            val clone3Out = File(env.repoDir.parentFile, "r15_p1_1_clone3.out")
            val clone3Exit = File(env.repoDir.parentFile, "r15_p1_1_clone3.exit")
            val midFlightMetaSnapshot = File(env.repoDir.parentFile, "r15_p1_1_midflight_meta.txt")
            val midFlightLockPathFile = File(env.repoDir.parentFile, "r15_p1_1_midflight_lockpath.txt")

            // When Clone 1 creates draft Release 100 (draft=true), launch BOTH Clone 2 (HTTPS) and
            // Clone 3 (SSH) concurrently without PURESTREAM_RELEASE_LOCK_DIR!
            val spawnConcurrentClonesHook = File(env.binDir, "r15_p1_1_spawn_clones.sh").apply {
                writeText(
                    """
                    #!/usr/bin/env bash
                    set -euo pipefail
                    lock_dir="/tmp/purestream-release-locks-${'$'}(id -u)"
                    lock_dir_abs="${'$'}(cd "${'$'}lock_dir" 2>/dev/null && pwd -P || printf '%s' "${'$'}lock_dir")"
                    found_lock="${'$'}(find "${'$'}lock_dir_abs" -maxdepth 1 -type d -name "*p1-1-owner-${nonce}*--v1.0.0--*.lock" 2>/dev/null | head -n 1 || true)"
                    printf '%s\n' "${'$'}found_lock" > "${midFlightLockPathFile.absolutePath}"

                    set +e
                    (
                      unset PURESTREAM_RELEASE_LOCK_DIR
                      cd "${clone2.absolutePath}"
                      ./scripts/local-ci.sh release v1.0.0 --skip-tests --allow-debug-sign > "${clone2Out.absolutePath}" 2>&1
                    )
                    echo "${'$'}?" > "${clone2Exit.absolutePath}"

                    (
                      unset PURESTREAM_RELEASE_LOCK_DIR
                      cd "${clone3Ssh.absolutePath}"
                      ./scripts/local-ci.sh release v1.0.0 --skip-tests --allow-debug-sign > "${clone3Out.absolutePath}" 2>&1
                    )
                    echo "${'$'}?" > "${clone3Exit.absolutePath}"

                    # Snapshot remote draft metadata right after both blocked clones exited (still draft=true!)
                    cp -f "${metaFile.absolutePath}" "${midFlightMetaSnapshot.absolutePath}"
                    """.trimIndent()
                )
                setExecutable(true)
            }

            val clone1Res = runLocalCiRelease(
                env,
                ghReleaseState = "missing",
                "v1.0.0",
                "--skip-tests",
                "--allow-debug-sign",
                "--publish",
                "--confirm-exclusive-writer",
                extraEnv = mapOf(
                    "PATH" to sharedPath,
                    "STUB_GH_RELEASE_STATE_FILE" to releaseStateFile.absolutePath,
                    "STUB_GH_RELEASE_META_FILE" to metaFile.absolutePath,
                    "STUB_GH_ASSETS_STATE_FILE" to assetsStateFile.absolutePath,
                    "STUB_GH_ON_CREATE_SCRIPT" to spawnConcurrentClonesHook.absolutePath
                )
            )

            assertEquals("Expected Clone 1 (HTTPS) to succeed cleanly:\n${clone1Res.output}", 0, clone1Res.exitCode)
            assertTrue(
                "Expected Clone 1 completion line for p1-1-owner-$nonce/stream:\n${clone1Res.output}",
                clone1Res.output.contains("==> 本机发版完成：https://github.com/p1-1-owner-$nonce/stream/releases/tag/v1.0.0")
            )

            val acquiredLockPath = midFlightLockPathFile.readText().trim()
            assertTrue(
                "Expected cross-clone shared lock directory to exist mid-flight under purestream-release-locks-<uid>, got: '$acquiredLockPath'",
                acquiredLockPath.isNotEmpty() && acquiredLockPath.contains("purestream-release-locks-")
            )
            assertNotEquals("Expected Clone 2 (HTTPS) to be blocked with non-zero exit", "0", clone2Exit.readText().trim())
            assertNotEquals("Expected Clone 3 (SSH) to be blocked with non-zero exit", "0", clone3Exit.readText().trim())

            val c2Out = clone2Out.readText()
            val c3Out = clone3Out.readText()
            assertTrue("Clone 2 (HTTPS) MUST report lock contention on the exact same lock path ($acquiredLockPath):\n$c2Out", c2Out.contains("错误：检测到并发发布锁已占用") && c2Out.contains(acquiredLockPath))
            assertTrue("Clone 3 (SSH) MUST report lock contention on the exact same lock path ($acquiredLockPath):\n$c3Out", c3Out.contains("错误：检测到并发发布锁已占用") && c3Out.contains(acquiredLockPath))
            assertEquals(
                "Remote draft Release MUST remain unpublished (draft=true) while Clone 2 & Clone 3 were blocked",
                "REL_100|100|true",
                midFlightMetaSnapshot.readText().trim()
            )
            assertFalse(
                "Cross-clone exclusive lock MUST be cleanly released after Clone 1 finishes ($acquiredLockPath)",
                File(acquiredLockPath).exists()
            )

            // Subcase 3: Verify cross-clone lock is ALSO cleanly released on failure for remote HTTPS origin!
            File("${env.ghLog.absolutePath}.post_upload_count").delete()
            val failRes = runLocalCiRelease(
                env,
                ghReleaseState = "exists",
                "v1.0.0",
                "--skip-tests",
                "--allow-debug-sign",
                "--replace-assets",
                extraEnv = mapOf(
                    "PATH" to sharedPath,
                    "STUB_GH_RELEASE_STATE_FILE" to releaseStateFile.absolutePath,
                    "STUB_GH_RELEASE_META_FILE" to metaFile.absolutePath,
                    "STUB_GH_ASSETS_STATE_FILE" to assetsStateFile.absolutePath,
                    "STUB_GH_FAIL_FIRST_UPLOAD" to "true"
                )
            )
            assertNotEquals("Expected failing --replace-assets run to exit non-zero", 0, failRes.exitCode)
            assertFalse(
                "Cross-clone exclusive lock MUST be cleanly released after failed run ($acquiredLockPath)",
                File(acquiredLockPath).exists()
            )
        }
    }

    @Test
    fun `release atomic GraphQL verification rejects outer tag OID swap from annotated tag to lightweight tag in both python3 and jq`() {
        // Exact Codex Round 14 Finding #4 P2-1 Repro:
        // After final `git ls-remote` returns and right before GraphQL executes, remote annotated tag
        // `refs/tags/v1.0.0` is swapped for a lightweight tag pointing to the EXACT SAME `BUILD_COMMIT`!
        // BOTH python3 and jq atomic GraphQL verifiers MUST reject the outer `ref.target.oid` mismatch,
        // exit non-zero, NEVER print `本机发版完成`, and preserve local backups!

        // Subcase 1: End-to-end --replace-assets (python3 path) with backup preservation check
        run {
            val env = createIsolatedRepo()
            git(env.repoDir, "tag", "-a", "v1.0.0", "-m", "Annotated v1.0.0", env.commitA)
            val annotatedOid = git(env.repoDir, "rev-parse", "refs/tags/v1.0.0")
            assertNotEquals("Annotated tag outer OID must differ from peeled commitA", env.commitA, annotatedOid)
            git(env.repoDir, "push", "origin", "refs/tags/v1.0.0")

            val swapToLightweightOnGraphql = File(env.binDir, "r15_p2_1_swap_lightweight_replace.sh").apply {
                writeText(
                    """
                    #!/usr/bin/env bash
                    set -euo pipefail
                    # Swap remote annotated tag for a lightweight tag pointing to the EXACT SAME commitA!
                    git --git-dir="${env.bareOriginDir.absolutePath}" update-ref refs/tags/v1.0.0 "${env.commitA}"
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
                    "STUB_GH_RELEASE_ID" to "REL_201",
                    "STUB_GH_RELEASE_DB_ID" to "201",
                    "STUB_GH_ON_GRAPHQL_SCRIPT" to swapToLightweightOnGraphql.absolutePath
                )
            )
            assertNotEquals("Expected non-zero exit when annotated tag was swapped to lightweight tag before GraphQL", 0, res.exitCode)
            assertFalse("Must NEVER print 本机发版完成 when outer tag OID drifted:\n${res.output}", res.output.contains("本机发版完成"))
            assertTrue(
                "Output MUST report outer tag OID drift (${env.commitA} != $annotatedOid):\n${res.output}",
                res.output.contains("外层对象 OID 已漂移") && res.output.contains(env.commitA) && res.output.contains(annotatedOid)
            )
            val backupRoot = File(env.repoDir, "dist/.release-backup")
            val backupSubDirs = backupRoot.listFiles()?.filter { it.isDirectory }.orEmpty()
            assertTrue("Local backups under dist/.release-backup MUST be preserved when final GraphQL fails", backupSubDirs.isNotEmpty())
            assertTrue(
                "Backed-up APK MUST remain intact on disk",
                backupSubDirs.any { File(it, "PureStream-v1.0.0-universal-release.apk").isFile }
            )
        }

        // Subcase 2: End-to-end fresh create (python3 path) where annotated tag is swapped to lightweight tag right before GraphQL
        run {
            val env = createIsolatedRepo()
            val swapToLightweightOnGraphql = File(env.binDir, "r15_p2_1_swap_lightweight_create.sh").apply {
                writeText(
                    """
                    #!/usr/bin/env bash
                    set -euo pipefail
                    git --git-dir="${env.bareOriginDir.absolutePath}" update-ref refs/tags/v1.0.0 "${env.commitA}"
                    """.trimIndent()
                )
                setExecutable(true)
            }

            val res = runLocalCiRelease(
                env,
                ghReleaseState = "missing",
                "v1.0.0",
                "--skip-tests",
                "--allow-debug-sign",
                "--publish",
                "--confirm-exclusive-writer",
                extraEnv = mapOf(
                    "STUB_GH_ON_GRAPHQL_SCRIPT" to swapToLightweightOnGraphql.absolutePath
                )
            )
            assertNotEquals("Expected fresh create to fail when remote annotated tag swapped to lightweight before GraphQL", 0, res.exitCode)
            assertFalse("Must NEVER print 本机发版完成 on fresh create outer tag OID drift:\n${res.output}", res.output.contains("本机发版完成"))
            assertTrue(
                "Output MUST report outer tag OID drift:\n${res.output}",
                res.output.contains("外层对象 OID 已漂移")
            )
        }

        // Subcase 3: End-to-end --replace-assets under jq-ONLY PATH (hiding python3 from local-ci.sh!)
        // proving the jq GraphQL verifier ALSO rejects outer tag OID swap and preserves backups!
        run {
            val jqPath = runExec(tempFolder.root, listOf("which", "jq")).output.trim()
            assertTrue("Expected jq to be installed on local CI host, got: $jqPath", jqPath.isNotEmpty() && File(jqPath).canExecute())

            val env = createIsolatedRepo()
            git(env.repoDir, "tag", "-a", "v1.0.0", "-m", "Annotated v1.0.0 (jq)", env.commitA)
            val annotatedOid = git(env.repoDir, "rev-parse", "refs/tags/v1.0.0")
            git(env.repoDir, "push", "origin", "refs/tags/v1.0.0")

            val swapToLightweightOnGraphql = File(env.binDir, "r15_p2_1_swap_lightweight_jq.sh").apply {
                writeText(
                    """
                    #!/usr/bin/env bash
                    set -euo pipefail
                    git --git-dir="${env.bareOriginDir.absolutePath}" update-ref refs/tags/v1.0.0 "${env.commitA}"
                    """.trimIndent()
                )
                setExecutable(true)
            }

            val realSystemPath = System.getenv("PATH").orEmpty()
            val jqOnlyBin = tempFolder.newFolder("r15_p2_1_jq_only_bin_${System.nanoTime()}")
            for (tool in listOf(
                "bash", "jq", "sed", "awk", "grep", "cat", "tr", "mktemp", "rm", "mv", "cp",
                "cut", "head", "tail", "wc", "sort", "dirname", "basename", "chmod", "env",
                "git", "find", "mkdir", "rmdir", "ls", "date", "hostname", "id", "stat",
                "shasum", "sha256sum", "xxd", "od", "openssl"
            )) {
                val resolved = runExec(tempFolder.root, listOf("which", tool)).output.trim()
                if (resolved.isNotEmpty() && File(resolved).exists()) {
                    java.nio.file.Files.createSymbolicLink(
                        File(jqOnlyBin, tool).toPath(),
                        File(resolved).toPath()
                    )
                }
            }
            // Wrapper for stub `gh` restores full PATH ONLY for the stub gh script itself,
            // while scripts/local-ci.sh runs completely without python3 on PATH!
            File(jqOnlyBin, "gh").apply {
                writeText(
                    """
                    #!/usr/bin/env bash
                    set -euo pipefail
                    PATH="$realSystemPath" exec "${File(env.binDir, "gh").absolutePath}" "$@"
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
                    "PATH" to jqOnlyBin.absolutePath,
                    "STUB_GH_RELEASE_ID" to "REL_202",
                    "STUB_GH_RELEASE_DB_ID" to "202",
                    "STUB_GH_ON_GRAPHQL_SCRIPT" to swapToLightweightOnGraphql.absolutePath
                )
            )
            assertNotEquals("Expected jq-only path to reject outer tag OID swap before GraphQL", 0, res.exitCode)
            assertFalse("jq-only path MUST NEVER print 本机发版完成:\n${res.output}", res.output.contains("本机发版完成"))
            assertTrue(
                "jq-only output MUST report outer tag OID drift (${env.commitA} != $annotatedOid):\n${res.output}",
                res.output.contains("外层对象 OID 已漂移") && res.output.contains(env.commitA) && res.output.contains(annotatedOid)
            )
            val backupRoot = File(env.repoDir, "dist/.release-backup")
            val backupSubDirs = backupRoot.listFiles()?.filter { it.isDirectory }.orEmpty()
            assertTrue("jq-only path MUST preserve local backups when GraphQL rejects outer tag OID swap", backupSubDirs.isNotEmpty())
            assertTrue(
                "Backed-up APK MUST remain intact under jq-only path",
                backupSubDirs.any { File(it, "PureStream-v1.0.0-universal-release.apk").isFile }
            )
        }
    }

    @Test
    fun `release remote 6-level tag preflight with remote origin fetch tag refspec does not pollute local refs tags`() {
        // Exact Codex Round 14 Finding #4 P2-2 Repro:
        // Clone lacks target tag locally, has `remote.origin.fetch` containing `+refs/tags/*:refs/tags/*`,
        // and remote tag is nested 6 levels deep. Pre-check MUST abort BEFORE any build or remote
        // mutation AND MUST NOT write the 6-level tag into local `refs/tags/<tag>`!
        fun createNestedAnnotatedTag(repoDir: File, finalTagName: String, commitSha: String, depth: Int): String {
            var targetOid = commitSha
            for (level in 1..depth) {
                val tmpTag = "tmp-p2-2-lvl-$level"
                git(repoDir, "tag", "-a", tmpTag, "-m", "Nested tag level $level", targetOid)
                targetOid = git(repoDir, "rev-parse", "refs/tags/$tmpTag")
                git(repoDir, "tag", "-d", tmpTag)
            }
            git(repoDir, "update-ref", "refs/tags/$finalTagName", targetOid)
            return targetOid
        }

        val env = createIsolatedRepo()
        git(env.repoDir, "config", "--add", "remote.origin.fetch", "+refs/tags/*:refs/tags/*")

        // Ensure target tag does NOT exist locally
        val preVerify = runExec(env.repoDir, listOf("git", "rev-parse", "-q", "--verify", "refs/tags/v1.0.0"))
        assertNotEquals("Target tag must not exist locally before test", 0, preVerify.exitCode)

        // Push a 6-level nested annotated tag to remote origin from a side clone
        val sideClone = tempFolder.newFolder("r15_p2_2_side_${System.nanoTime()}")
        git(sideClone, "clone", env.bareOriginDir.absolutePath, ".")
        git(sideClone, "config", "user.name", "Other Maintainer")
        git(sideClone, "config", "user.email", "other@purestream.local")
        createNestedAnnotatedTag(sideClone, "v1.0.0", env.commitA, depth = 6)
        git(sideClone, "push", "origin", "refs/tags/v1.0.0")

        val res = runLocalCiRelease(
            env,
            ghReleaseState = "missing",
            "v1.0.0",
            "--skip-tests",
            "--allow-debug-sign"
        )
        assertNotEquals("Expected preflight to fail for 6-level remote tag", 0, res.exitCode)
        assertTrue(
            "Output MUST report remote tag nesting depth exceeded:\n${res.output}",
            res.output.contains("远端标签 v1.0.0") && res.output.contains("嵌套层数超出支持上限")
        )
        assertFalse("gradlew MUST NOT run when remote 6-level tag preflight fails", env.gradlewLog.exists())
        assertFalse("gh MUST NOT run (zero remote mutations) when preflight fails", env.ghLog.exists())

        // CRITICAL P2-2 assertion: `refs/tags/v1.0.0` MUST STILL NOT exist locally!
        val postVerify = runExec(env.repoDir, listOf("git", "rev-parse", "-q", "--verify", "refs/tags/v1.0.0"))
        assertNotEquals(
            "CRITICAL P2-2: git fetch --no-tags --refmap=\"\" MUST NOT write refs/tags/v1.0.0 into local repo even with remote.origin.fetch=+refs/tags/*:refs/tags/* (got: ${postVerify.output})",
            0,
            postVerify.exitCode
        )
        assertEquals("Local git tag list must remain empty", "", git(env.repoDir, "tag", "-l", "v1.0.0"))
    }

    @Test
    fun `release default cross-clone lock root ignores TMPDIR HOME and XDG_RUNTIME_DIR across concurrent clones`() {
        // Exact Codex Round 15 Finding #4 P1-1 Part A Repro:
        // Two processes running as the same user with DIFFERENT TMPDIR / HOME / XDG_RUNTIME_DIR
        // env vars targeting the exact same canonical remote repo + tag MUST resolve the EXACT SAME
        // OS-stable lock path under /tmp/purestream-release-locks-<uid> (canonicalized via pwd -P)
        // and serialize live concurrent release invocations across separate clones!

        // Subcase 1: Direct resolve_release_publish_lock_path equivalence across divergent TMPDIR, HOME, XDG_RUNTIME_DIR
        run {
            val scriptFile = locateLocalCiScript()
            val helperScript = File(tempFolder.root, "r16_p1_1a_helpers_${System.nanoTime()}.sh")
            val helperLines = scriptFile.readLines().takeWhile { !it.startsWith("CMD=") }
            helperScript.writeText(helperLines.joinToString("\n") + "\n")

            val tmpA = tempFolder.newFolder("r16_p1_1a_tmp_a_${System.nanoTime()}")
            val tmpB = tempFolder.newFolder("r16_p1_1a_tmp_b_${System.nanoTime()}")
            val homeA = tempFolder.newFolder("r16_p1_1a_home_a_${System.nanoTime()}")
            val homeB = tempFolder.newFolder("r16_p1_1a_home_b_${System.nanoTime()}")
            val xdgA = tempFolder.newFolder("r16_p1_1a_xdg_a_${System.nanoTime()}")
            val xdgB = tempFolder.newFolder("r16_p1_1a_xdg_b_${System.nanoTime()}")
            val uniqueOrg = "env-indep-org-${System.nanoTime()}"

            val driver = """
                set -euo pipefail
                unset PURESTREAM_RELEASE_LOCK_DIR
                source "${helperScript.absolutePath}"

                resolve_with_env() {
                  local tmp_val="${'$'}1"
                  local home_val="${'$'}2"
                  local xdg_val="${'$'}3"
                  local url="${'$'}4"
                  (
                    export TMPDIR="${'$'}tmp_val"
                    export HOME="${'$'}home_val"
                    export XDG_RUNTIME_DIR="${'$'}xdg_val"
                    PINNED_ORIGIN_FETCH_URL="${'$'}url"
                    PINNED_ORIGIN_PUSH_URL="${'$'}url"
                    PINNED_GH_HOST=""
                    PINNED_GH_OWNER_REPO=""
                    local parsed=""
                    if parsed="${'$'}(parse_remote_host_and_repo "${'$'}url" 2>/dev/null || true)"; then
                      if [[ -n "${'$'}parsed" ]]; then
                        IFS='|' read -r PINNED_GH_HOST PINNED_GH_OWNER_REPO <<<"${'$'}parsed"
                      fi
                    fi
                    resolve_release_publish_lock_path "v1.0.0"
                  )
                }

                p_a="${'$'}(resolve_with_env "${tmpA.absolutePath}" "${homeA.absolutePath}" "${xdgA.absolutePath}" "https://github.com/${uniqueOrg}/PureStream.git")"
                p_b="${'$'}(resolve_with_env "${tmpB.absolutePath}" "${homeB.absolutePath}" "${xdgB.absolutePath}" "git@github.com:${uniqueOrg}/purestream.git")"
                p_unset="${'$'}(
                  unset TMPDIR HOME XDG_RUNTIME_DIR PURESTREAM_RELEASE_LOCK_DIR
                  PINNED_ORIGIN_FETCH_URL="https://github.com/${uniqueOrg}/PureStream.git"
                  PINNED_ORIGIN_PUSH_URL="https://github.com/${uniqueOrg}/PureStream.git"
                  PINNED_GH_HOST="github.com"
                  PINNED_GH_OWNER_REPO="${uniqueOrg}/PureStream"
                  resolve_release_publish_lock_path "v1.0.0"
                )"

                [[ "${'$'}p_a" == "${'$'}p_b" ]]
                [[ "${'$'}p_a" == "${'$'}p_unset" ]]
                [[ "${'$'}p_a" != "${tmpA.absolutePath}"* ]]
                [[ "${'$'}p_a" != "${tmpB.absolutePath}"* ]]

                expected_root="${'$'}(cd /tmp && pwd -P)/purestream-release-locks-${'$'}(id -u)"
                [[ "${'$'}(dirname "${'$'}p_a")" == "${'$'}expected_root" ]]
                perms="${'$'}(stat -f '%Lp' "${'$'}expected_root" 2>/dev/null || stat -c '%a' "${'$'}expected_root")"
                [[ "${'$'}perms" == "700" ]]

                echo "STABLE_LOCK_PATH=${'$'}p_a"
            """.trimIndent()

            val res = runExec(tempFolder.root, listOf("bash", "-c", driver))
            assertEquals("Expected env-independent lock root check to pass:\n${res.output}", 0, res.exitCode)
            assertTrue("Expected STABLE_LOCK_PATH output:\n${res.output}", res.output.contains("STABLE_LOCK_PATH="))
        }

        // Subcase 2: Live end-to-end concurrent releases from TWO separate clones with DIFFERENT TMPDIR & HOME!
        run {
            val env = createIsolatedRepo()
            val nonce = System.nanoTime()
            val remoteHttpsUrl = "https://github.com/r16-tmpdir-owner-$nonce/stream.git"
            val remoteSshUrl = "git@github.com:r16-tmpdir-owner-$nonce/stream.git"

            val tmpA = tempFolder.newFolder("r16_live_tmp_a_$nonce")
            val tmpB = tempFolder.newFolder("r16_live_tmp_b_$nonce")
            val homeA = tempFolder.newFolder("r16_live_home_a_$nonce")
            val homeB = tempFolder.newFolder("r16_live_home_b_$nonce")

            val clone2 = tempFolder.newFolder("r16_live_clone2_$nonce")
            git(clone2, "clone", env.bareOriginDir.absolutePath, ".")
            git(clone2, "config", "user.name", "Clone 2 Maintainer")
            git(clone2, "config", "user.email", "clone2@purestream.local")

            git(env.repoDir, "remote", "set-url", "origin", remoteHttpsUrl)
            git(clone2, "remote", "set-url", "origin", remoteSshUrl)

            val gitShimDir = createGitOriginTransportShim(env)
            val currentPath = System.getenv("PATH").orEmpty()
            val sharedPath = "${gitShimDir.absolutePath}:${env.binDir.absolutePath}:$currentPath"

            val releaseStateFile = File(env.repoDir.parentFile, "r16_p1_1a_state.txt").apply { writeText("missing\n") }
            val metaFile = File(env.repoDir.parentFile, "r16_p1_1a_meta.txt").apply { writeText("REL_100|100|true\n") }
            val assetsStateFile = File(env.repoDir.parentFile, "r16_p1_1a_assets.txt")

            val clone2Out = File(env.repoDir.parentFile, "r16_p1_1a_clone2.out")
            val clone2Exit = File(env.repoDir.parentFile, "r16_p1_1a_clone2.exit")
            val midFlightLockPathFile = File(env.repoDir.parentFile, "r16_p1_1a_midflight_lockpath.txt")
            val midFlightMetaSnapshot = File(env.repoDir.parentFile, "r16_p1_1a_midflight_meta.txt")

            val spawnSecondWithDifferentTmpdirHook = File(env.binDir, "r16_p1_1a_spawn_clone2.sh").apply {
                writeText(
                    """
                    #!/usr/bin/env bash
                    set -euo pipefail
                    lock_dir_abs="${'$'}(cd /tmp && pwd -P)/purestream-release-locks-${'$'}(id -u)"
                    found_lock="${'$'}(find "${'$'}lock_dir_abs" -maxdepth 1 -type d -name "*r16-tmpdir-owner-${nonce}*--v1.0.0--*.lock" 2>/dev/null | head -n 1 || true)"
                    printf '%s\n' "${'$'}found_lock" > "${midFlightLockPathFile.absolutePath}"

                    set +e
                    (
                      unset PURESTREAM_RELEASE_LOCK_DIR
                      export TMPDIR="${tmpB.absolutePath}"
                      export HOME="${homeB.absolutePath}"
                      cd "${clone2.absolutePath}"
                      ./scripts/local-ci.sh release v1.0.0 --skip-tests --allow-debug-sign > "${clone2Out.absolutePath}" 2>&1
                    )
                    echo "${'$'}?" > "${clone2Exit.absolutePath}"

                    cp -f "${metaFile.absolutePath}" "${midFlightMetaSnapshot.absolutePath}"
                    """.trimIndent()
                )
                setExecutable(true)
            }

            val clone1Res = runLocalCiRelease(
                env,
                ghReleaseState = "missing",
                "v1.0.0",
                "--skip-tests",
                "--allow-debug-sign",
                extraEnv = mapOf(
                    "PATH" to sharedPath,
                    "TMPDIR" to tmpA.absolutePath,
                    "HOME" to homeA.absolutePath,
                    "STUB_GH_RELEASE_STATE_FILE" to releaseStateFile.absolutePath,
                    "STUB_GH_RELEASE_META_FILE" to metaFile.absolutePath,
                    "STUB_GH_ASSETS_STATE_FILE" to assetsStateFile.absolutePath,
                    "STUB_GH_ON_CREATE_SCRIPT" to spawnSecondWithDifferentTmpdirHook.absolutePath
                )
            )

            assertEquals("Expected Clone 1 (TMPDIR=tmpA) to succeed cleanly:\n${clone1Res.output}", 0, clone1Res.exitCode)
            val acquiredLockPath = midFlightLockPathFile.readText().trim()
            assertTrue(
                "Expected OS-stable lock under /tmp/purestream-release-locks-<uid>, got: '$acquiredLockPath'",
                acquiredLockPath.isNotEmpty() &&
                    acquiredLockPath.contains("purestream-release-locks-") &&
                    !acquiredLockPath.startsWith(tmpA.absolutePath) &&
                    !acquiredLockPath.startsWith(tmpB.absolutePath)
            )
            assertNotEquals("Expected Clone 2 (TMPDIR=tmpB) to be blocked with non-zero exit", "0", clone2Exit.readText().trim())
            val c2Out = clone2Out.readText()
            assertTrue(
                "Clone 2 with DIFFERENT TMPDIR MUST be blocked by the EXACT SAME lock ($acquiredLockPath):\n$c2Out",
                c2Out.contains("错误：检测到并发发布锁已占用") && c2Out.contains(acquiredLockPath)
            )
            assertEquals("Remote draft MUST stay unpublished while Clone 2 was blocked", "REL_100|100|true", midFlightMetaSnapshot.readText().trim())
            assertFalse("Shared lock MUST be cleanly released after Clone 1 finishes ($acquiredLockPath)", File(acquiredLockPath).exists())
        }
    }

    @Test
    fun `release reports read-only live verification and never issues unguarded auto-retract PATCH or DELETE when PATCH or GraphQL detects missing assets`() {
        // Round 18 (#4 P2-1): GitHub REST PATCH /releases/{id} lacks an atomic asset-set precondition,
        // so automatic PATCH {"draft":true} retraction is disabled across ALL post-publish failure paths.
        // Instead, EVERY path runs unified read-only live same-identity verification, classifies the exact
        // live state, prints loud manual inspect/retract commands, NEVER sends PATCH {"draft":true} or DELETE,
        // and exits non-zero!

        // Subcase 1: Out-of-band writer removes .sha256 between final draft GET and PATCH {"draft":false}.
        // PATCH {"draft":false} returns draft=false & ONLY the APK -> script runs live same-identity GET,
        // classifies PUBLIC_INCOMPLETE, prints loud warning + manual inspect & retract commands,
        // sends ZERO PATCH {"draft":true} and ZERO DELETE, and exits non-zero!
        run {
            val env = createIsolatedRepo()
            val releaseStateFile = File(env.repoDir.parentFile, "r16_p1_1b_patch_state.txt").apply { writeText("missing\n") }
            val metaFile = File(env.repoDir.parentFile, "r16_p1_1b_patch_meta.txt").apply { writeText("REL_100|100|true\n") }
            val assetsStateFile = File(env.repoDir.parentFile, "r16_p1_1b_patch_assets.txt")

            val dropShaBeforePublishPatchHook = File(env.binDir, "r16_p1_1b_drop_sha_on_publish_patch.sh").apply {
                writeText(
                    """
                    #!/usr/bin/env bash
                    set -euo pipefail
                    # args: <req_rel_id> <active_state_file> <patch_req_draft>
                    if [[ "${'$'}{3:-false}" == "false" ]]; then
                      awk -F'|' '${'$'}2 != "502"' "${'$'}2" > "${'$'}2.tmp" || true
                      mv "${'$'}2.tmp" "${'$'}2"
                    fi
                    """.trimIndent()
                )
                setExecutable(true)
            }

            val res = runLocalCiRelease(
                env,
                ghReleaseState = "missing",
                "v1.0.0",
                "--skip-tests",
                "--allow-debug-sign",
                "--publish",
                "--confirm-exclusive-writer",
                extraEnv = mapOf(
                    "STUB_GH_RELEASE_STATE_FILE" to releaseStateFile.absolutePath,
                    "STUB_GH_RELEASE_META_FILE" to metaFile.absolutePath,
                    "STUB_GH_ASSETS_STATE_FILE" to assetsStateFile.absolutePath,
                    "STUB_GH_ON_PATCH_SCRIPT" to dropShaBeforePublishPatchHook.absolutePath
                )
            )

            assertNotEquals("Expected non-zero exit when PATCH response misses .sha256", 0, res.exitCode)
            assertFalse("Must NEVER print 本机发版完成 after incomplete publish:\n${res.output}", res.output.contains("本机发版完成"))
            val ghCalls = env.ghLog.readText()
            assertFalse("CRITICAL: MUST NEVER send DELETE:\n$ghCalls", ghCalls.contains("api -X DELETE"))
            assertFalse("Should report immediately on PATCH response failure before calling GraphQL:\n$ghCalls", ghCalls.contains("api graphql"))
            val patchPayloads = File("${env.ghLog.absolutePath}.patch_payloads.jsonl").readLines().filter { it.isNotBlank() }
            assertEquals(
                "CRITICAL (#4 P2-1): MUST NEVER send unguarded PATCH {\"draft\":true} — only initial publish {\"draft\":false}:\n$patchPayloads",
                listOf("{\"draft\":false}"),
                patchPayloads
            )
            assertEquals("Release MUST still exist (zero DELETE data loss)", "exists", releaseStateFile.readText().trim())
            assertEquals("Release MUST remain untouched pending manual review", "REL_100|100|false", metaFile.readText().trim())
            assertTrue(
                "Output MUST loudly report PUBLIC_INCOMPLETE with identity, reason, and manual inspect & retract commands:\n${res.output}",
                res.output.contains("严重警告") &&
                    res.output.contains("PUBLIC_INCOMPLETE") &&
                    res.output.contains("databaseId=100") &&
                    res.output.contains("nodeId=REL_100") &&
                    res.output.contains("tagName=v1.0.0") &&
                    res.output.contains("draft=false") &&
                    res.output.contains("gh api --hostname github.com repos/test/stream/releases/100") &&
                    res.output.contains("-F draft=true")
            )
        }

        // Subcase 2: PATCH {"draft":false} omits `assets`, and GraphQL positively observes our published
        // Release 100 (REL_100, isDraft=false) missing .sha256 -> MUST run read-only live same-identity
        // verification, classify PUBLIC_INCOMPLETE, print manual inspect & retract commands, issue ZERO
        // PATCH {"draft":true} and ZERO DELETE, and exit non-zero (BOTH python3 AND jq-only PATH)!
        for (useJqOnly in listOf(false, true)) {
            val env = createIsolatedRepo()
            val mode = if (useJqOnly) "jq" else "py3"
            val releaseStateFile = File(env.repoDir.parentFile, "r16_p1_1b_gql_${mode}_state.txt").apply { writeText("missing\n") }
            val metaFile = File(env.repoDir.parentFile, "r16_p1_1b_gql_${mode}_meta.txt").apply { writeText("REL_100|100|true\n") }
            val assetsStateFile = File(env.repoDir.parentFile, "r16_p1_1b_gql_${mode}_assets.txt")

            val dropShaBeforeGraphqlHook = File(env.binDir, "r16_p1_1b_drop_sha_on_gql_${mode}.sh").apply {
                writeText(
                    """
                    #!/usr/bin/env bash
                    set -euo pipefail
                    awk -F'|' '${'$'}2 != "502"' "${'$'}2" > "${'$'}2.tmp" || true
                    mv "${'$'}2.tmp" "${'$'}2"
                    """.trimIndent()
                )
                setExecutable(true)
            }

            val extraEnv = mutableMapOf(
                "STUB_GH_RELEASE_STATE_FILE" to releaseStateFile.absolutePath,
                "STUB_GH_RELEASE_META_FILE" to metaFile.absolutePath,
                "STUB_GH_ASSETS_STATE_FILE" to assetsStateFile.absolutePath,
                "STUB_GH_OMIT_PATCH_ASSETS" to "true",
                "STUB_GH_ON_GRAPHQL_SCRIPT" to dropShaBeforeGraphqlHook.absolutePath
            )
            if (useJqOnly) {
                extraEnv["PATH"] = createJqOnlyBinDir(env, "r16_p1_1b").absolutePath
            }

            val res = runLocalCiRelease(
                env,
                ghReleaseState = "missing",
                "v1.0.0",
                "--skip-tests",
                "--allow-debug-sign",
                "--publish",
                "--confirm-exclusive-writer",
                extraEnv = extraEnv
            )

            assertNotEquals("Expected non-zero exit ($mode) when GraphQL observes missing .sha256", 0, res.exitCode)
            assertFalse("Must NEVER print 本机发版完成 ($mode):\n${res.output}", res.output.contains("本机发版完成"))
            val ghCalls = env.ghLog.readText()
            assertFalse("CRITICAL ($mode): MUST NEVER send DELETE:\n$ghCalls", ghCalls.contains("api -X DELETE"))
            assertTrue("Expected GraphQL verification to have run ($mode):\n$ghCalls", ghCalls.contains("api graphql"))
            val patchPayloads = File("${env.ghLog.absolutePath}.patch_payloads.jsonl").readLines().filter { it.isNotBlank() }
            assertEquals(
                "CRITICAL (#4 P2-1, $mode): MUST NEVER send unguarded PATCH {\"draft\":true}:\n$patchPayloads",
                listOf("{\"draft\":false}"),
                patchPayloads
            )
            assertEquals("Release MUST remain intact ($mode)", "exists", releaseStateFile.readText().trim())
            assertEquals("Release MUST remain untouched pending manual review ($mode)", "REL_100|100|false", metaFile.readText().trim())
            assertTrue(
                "Output ($mode) MUST loudly report PUBLIC_INCOMPLETE and manual inspect/retract commands:\n${res.output}",
                res.output.contains("严重警告") &&
                    res.output.contains("PUBLIC_INCOMPLETE") &&
                    res.output.contains("databaseId=100") &&
                    res.output.contains("nodeId=REL_100") &&
                    res.output.contains("-F draft=true")
            )
        }

        // Subcase 3 (Control): Unknown GraphQL transport error (HTTP 503) -> runs unified read-only live
        // REST check, confirms PUBLIC_INTACT on server, sends ZERO PATCH {"draft":true} and ZERO DELETE, exits 1!
        run {
            val env = createIsolatedRepo()
            val releaseStateFile = File(env.repoDir.parentFile, "r16_p1_1b_503_state.txt").apply { writeText("missing\n") }
            val metaFile = File(env.repoDir.parentFile, "r16_p1_1b_503_meta.txt").apply { writeText("REL_100|100|true\n") }

            val res = runLocalCiRelease(
                env,
                ghReleaseState = "missing",
                "v1.0.0",
                "--skip-tests",
                "--allow-debug-sign",
                "--publish",
                "--confirm-exclusive-writer",
                extraEnv = mapOf(
                    "STUB_GH_RELEASE_STATE_FILE" to releaseStateFile.absolutePath,
                    "STUB_GH_RELEASE_META_FILE" to metaFile.absolutePath,
                    "STUB_GH_OMIT_PATCH_ASSETS" to "true",
                    "STUB_GH_FAIL_GRAPHQL_CODE" to "503"
                )
            )
            assertNotEquals("Expected non-zero exit on GraphQL HTTP 503", 0, res.exitCode)
            assertFalse("Must NEVER print 本机发版完成 on GraphQL 503:\n${res.output}", res.output.contains("本机发版完成"))
            val patchPayloads = File("${env.ghLog.absolutePath}.patch_payloads.jsonl").readLines().filter { it.isNotBlank() }
            assertEquals(
                "GraphQL 503 transport failure MUST NOT send a second revert PATCH:\n$patchPayloads",
                listOf("{\"draft\":false}"),
                patchPayloads
            )
            assertEquals("Published Release stays intact and public on GraphQL 503", "REL_100|100|false", metaFile.readText().trim())
            assertTrue(
                "Unified live REST check after GraphQL 503 should confirm PUBLIC_INTACT:\n${res.output}",
                res.output.contains("PUBLIC_INTACT") &&
                    res.output.contains("保持公开状态") &&
                    res.output.contains("gh api --hostname github.com repos/test/stream/releases/100")
            )
        }
    }

    @Test
    fun `release remote tag sync uses atomic conditional git update-ref and refuses to overwrite concurrently created local tag object`() {
        // Exact Codex Round 15 Finding #4 P2-1 Repro:
        // Local tag `refs/tags/v1.0.0` is absent at pre-check; remote has annotated tag object B
        // pointing to BUILD_COMMIT (`commitA`). Between pre-check and `git update-ref`, another Git
        // process concurrently creates local annotated tag object A pointing to the SAME `commitA` (A != B).
        // `local-ci.sh` MUST use atomic conditional `git update-ref refs/tags/<tag> <B> ""`,
        // detect the conflict, abort with non-zero exit, and PRESERVE local `refs/tags/v1.0.0` == A!
        val realGit = runExec(tempFolder.root, listOf("which", "git")).output.trim().ifBlank { "/usr/bin/git" }

        // Subcase 1: Concurrent local annotated tag object A (same commitA, A != B) -> ABORTS and preserves A!
        run {
            val env = createIsolatedRepo()
            val sideClone = tempFolder.newFolder("r16_p2_1_remote_tag_b_${System.nanoTime()}")
            git(sideClone, "clone", env.bareOriginDir.absolutePath, ".")
            git(sideClone, "config", "user.name", "Remote Maintainer")
            git(sideClone, "config", "user.email", "remote@purestream.local")
            git(sideClone, "tag", "-a", "v1.0.0", "-m", "Remote Tag Object B", env.commitA)
            val remoteOuterOidB = git(sideClone, "rev-parse", "refs/tags/v1.0.0")
            git(sideClone, "push", "origin", "refs/tags/v1.0.0")

            // Create an independent annotated tag object A in env.repoDir pointing to the exact same commitA,
            // capture its OID A, then delete the temporary ref so local refs/tags/v1.0.0 does NOT exist at pre-check!
            git(env.repoDir, "tag", "-a", "tmp-local-tag-a", "-m", "Concurrent Local Tag Object A", env.commitA)
            val localOuterOidA = git(env.repoDir, "rev-parse", "refs/tags/tmp-local-tag-a")
            git(env.repoDir, "tag", "-d", "tmp-local-tag-a")
            assertNotEquals("Concurrent tag object A and remote tag object B MUST differ", localOuterOidA, remoteOuterOidB)
            assertEquals("Tag A peels to commitA", env.commitA, git(env.repoDir, "rev-parse", "${localOuterOidA}^{commit}"))
            assertEquals("Local refs/tags/v1.0.0 must be absent before test", "", git(env.repoDir, "tag", "-l", "v1.0.0"))

            val raceFiredMarker = File(env.repoDir.parentFile, "r16_p2_1_race_a_fired.marker")
            val gitWrapDir = tempFolder.newFolder("r16_p2_1_git_wrap_a_${System.nanoTime()}")
            File(gitWrapDir, "git").apply {
                writeText(
                    """
                    #!/usr/bin/env bash
                    set -euo pipefail
                    if [[ "${'$'}{1:-}" == "update-ref" && "${'$'}{2:-}" == "refs/tags/v1.0.0" && ! -f "${raceFiredMarker.absolutePath}" ]]; then
                      touch "${raceFiredMarker.absolutePath}"
                      # Simulate concurrent Git process creating local refs/tags/v1.0.0 -> A right before update-ref executes!
                      "$realGit" update-ref refs/tags/v1.0.0 "$localOuterOidA" ""
                    fi
                    exec "$realGit" "$@"
                    """.trimIndent()
                )
                setExecutable(true)
            }

            val currentPath = System.getenv("PATH").orEmpty()
            val res = runLocalCiRelease(
                env,
                ghReleaseState = "missing",
                "v1.0.0",
                "--skip-tests",
                "--allow-debug-sign",
                extraEnv = mapOf("PATH" to "${gitWrapDir.absolutePath}:${env.binDir.absolutePath}:$currentPath")
            )

            assertTrue("Expected git update-ref race hook to fire", raceFiredMarker.isFile)
            assertNotEquals("Expected non-zero exit when concurrent local tag A conflicts with remote tag B", 0, res.exitCode)
            assertFalse("Must NEVER print 本机发版完成 on concurrent tag conflict:\n${res.output}", res.output.contains("本机发版完成"))
            assertEquals(
                "CRITICAL P2-1: local refs/tags/v1.0.0 MUST remain untouched as concurrent object A (NEVER overwritten with B!)",
                localOuterOidA,
                git(env.repoDir, "rev-parse", "refs/tags/v1.0.0")
            )
            assertTrue(
                "Output MUST explicitly report conflicting local ($localOuterOidA) vs remote ($remoteOuterOidB) outer OIDs:\n${res.output}",
                res.output.contains(localOuterOidA) && res.output.contains(remoteOuterOidB) && res.output.contains("已拒绝覆盖本地标签")
            )
            val ghCalls = if (env.ghLog.exists()) env.ghLog.readText() else ""
            assertFalse("Must NOT create Release after aborting on concurrent local tag conflict:\n$ghCalls", ghCalls.contains("api -X POST"))
        }

        // Subcase 2 (Positive control): Concurrent process creates local refs/tags/v1.0.0 pointing to the
        // EXACT SAME remote outer tag object B -> logs clearly, proceeds through re-verification, and succeeds!
        run {
            val env = createIsolatedRepo()
            val sideClone = tempFolder.newFolder("r16_p2_1_remote_tag_b_ok_${System.nanoTime()}")
            git(sideClone, "clone", env.bareOriginDir.absolutePath, ".")
            git(sideClone, "config", "user.name", "Remote Maintainer")
            git(sideClone, "config", "user.email", "remote@purestream.local")
            git(sideClone, "tag", "-a", "v1.0.0", "-m", "Remote Tag Object B (Same)", env.commitA)
            val remoteOuterOidB = git(sideClone, "rev-parse", "refs/tags/v1.0.0")
            git(sideClone, "push", "origin", "refs/tags/v1.0.0")

            val raceFiredMarker = File(env.repoDir.parentFile, "r16_p2_1_race_b_fired.marker")
            val gitWrapDir = tempFolder.newFolder("r16_p2_1_git_wrap_b_${System.nanoTime()}")
            File(gitWrapDir, "git").apply {
                writeText(
                    """
                    #!/usr/bin/env bash
                    set -euo pipefail
                    if [[ "${'$'}{1:-}" == "update-ref" && "${'$'}{2:-}" == "refs/tags/v1.0.0" && ! -f "${raceFiredMarker.absolutePath}" ]]; then
                      touch "${raceFiredMarker.absolutePath}"
                      # Simulate concurrent process creating local refs/tags/v1.0.0 pointing to the EXACT SAME outer OID B!
                      "$realGit" update-ref refs/tags/v1.0.0 "$remoteOuterOidB" ""
                    fi
                    exec "$realGit" "$@"
                    """.trimIndent()
                )
                setExecutable(true)
            }

            val currentPath = System.getenv("PATH").orEmpty()
            val res = runLocalCiRelease(
                env,
                ghReleaseState = "missing",
                "v1.0.0",
                "--skip-tests",
                "--allow-debug-sign",
                "--publish",
                "--confirm-exclusive-writer",
                extraEnv = mapOf("PATH" to "${gitWrapDir.absolutePath}:${env.binDir.absolutePath}:$currentPath")
            )

            assertTrue("Expected git update-ref same-OID race hook to fire", raceFiredMarker.isFile)
            assertEquals("Expected sync to succeed when concurrent process created the exact same outer tag OID B:\n${res.output}", 0, res.exitCode)
            assertTrue("Expected completion URL:\n${res.output}", res.output.contains("==> 本机发版完成：https://github.com/test/stream/releases/tag/v1.0.0"))
            assertTrue(
                "Output should note identical concurrent local tag object:\n${res.output}",
                res.output.contains("已并发创建完全相同的本地标签对象") && res.output.contains(remoteOuterOidB)
            )
            assertEquals("Local refs/tags/v1.0.0 must point to exact verified outer OID B", remoteOuterOidB, git(env.repoDir, "rev-parse", "refs/tags/v1.0.0"))
        }
    }

    private fun createJqOnlyBinDir(env: IsolatedRepoEnv, prefix: String): File {
        val realSystemPath = System.getenv("PATH").orEmpty()
        val jqOnlyBin = tempFolder.newFolder("${prefix}_jq_only_bin_${System.nanoTime()}")
        for (tool in listOf(
            "bash", "jq", "sed", "awk", "grep", "cat", "tr", "mktemp", "rm", "mv", "cp",
            "cut", "head", "tail", "wc", "sort", "dirname", "basename", "chmod", "env",
            "git", "find", "mkdir", "rmdir", "ls", "date", "hostname", "id", "stat",
            "shasum", "sha256sum", "xxd", "od", "openssl"
        )) {
            val resolved = runExec(tempFolder.root, listOf("which", tool)).output.trim()
            if (resolved.isNotEmpty() && File(resolved).exists()) {
                java.nio.file.Files.createSymbolicLink(
                    File(jqOnlyBin, tool).toPath(),
                    File(resolved).toPath()
                )
            }
        }
        File(jqOnlyBin, "gh").apply {
            writeText(
                """
                #!/usr/bin/env bash
                set -euo pipefail
                PATH="$realSystemPath" exec "${File(env.binDir, "gh").absolutePath}" "$@"
                """.trimIndent()
            )
            setExecutable(true)
        }
        return jqOnlyBin
    }

    @Test
    fun `release dropped publish PATCH response performs read-only live same-identity verification across all status classifications`() {
        // Subcase 1 (both python3 AND jq-only): Final draft GET succeeds; server publishes Release
        // (`draft=false`) while `.sha256` is missing AND returns HTTP 503 (dropped response) to
        // `PATCH {"draft":false}`. Script MUST inspect live Release + assets, detect PUBLIC_INCOMPLETE,
        // print loud manual inspect & retract commands, send ZERO PATCH {"draft":true} and ZERO DELETE, and exit 1!
        for (useJqOnly in listOf(false, true)) {
            val env = createIsolatedRepo()
            val mode = if (useJqOnly) "jq" else "py3"
            val releaseStateFile = File(env.repoDir.parentFile, "r17_p1_1_incomp_${mode}_state.txt").apply { writeText("missing\n") }
            val metaFile = File(env.repoDir.parentFile, "r17_p1_1_incomp_${mode}_meta.txt").apply { writeText("REL_100|100|true\n") }
            val assetsStateFile = File(env.repoDir.parentFile, "r17_p1_1_incomp_${mode}_assets.txt")

            val dropShaDuringDroppedPublishHook = File(env.binDir, "r17_p1_1_drop_sha_${mode}.sh").apply {
                writeText(
                    """
                    #!/usr/bin/env bash
                    set -euo pipefail
                    if [[ "${'$'}{3:-false}" == "false" ]]; then
                      awk -F'|' '${'$'}2 != "502"' "${'$'}2" > "${'$'}2.tmp" || true
                      mv "${'$'}2.tmp" "${'$'}2"
                    fi
                    """.trimIndent()
                )
                setExecutable(true)
            }

            val extraEnv = mutableMapOf(
                "STUB_GH_RELEASE_STATE_FILE" to releaseStateFile.absolutePath,
                "STUB_GH_RELEASE_META_FILE" to metaFile.absolutePath,
                "STUB_GH_ASSETS_STATE_FILE" to assetsStateFile.absolutePath,
                "STUB_GH_ON_PATCH_SCRIPT" to dropShaDuringDroppedPublishHook.absolutePath,
                "STUB_GH_PUBLISH_PATCH_DROP_AFTER_APPLY_CODE" to "503"
            )
            if (useJqOnly) {
                extraEnv["PATH"] = createJqOnlyBinDir(env, "r17_p1_1_incomp").absolutePath
            }

            val res = runLocalCiRelease(
                env,
                ghReleaseState = "missing",
                "v1.0.0",
                "--skip-tests",
                "--allow-debug-sign",
                "--publish",
                "--confirm-exclusive-writer",
                extraEnv = extraEnv
            )

            assertNotEquals("Expected non-zero exit ($mode) on dropped 503 incomplete publish", 0, res.exitCode)
            assertFalse("Must NEVER print 本机发版完成 ($mode):\n${res.output}", res.output.contains("本机发版完成"))
            val ghCalls = env.ghLog.readText()
            assertFalse("CRITICAL ($mode): MUST NEVER issue DELETE:\n$ghCalls", ghCalls.contains("api -X DELETE"))
            val patchPayloads = File("${env.ghLog.absolutePath}.patch_payloads.jsonl").readLines().filter { it.isNotBlank() }
            assertEquals(
                "CRITICAL (#4 P2-1, $mode): MUST NEVER send unguarded PATCH {\"draft\":true}:\n$patchPayloads",
                listOf("{\"draft\":false}"),
                patchPayloads
            )
            assertEquals("Release MUST still exist without DELETE ($mode)", "exists", releaseStateFile.readText().trim())
            assertEquals("Release MUST remain untouched pending manual review ($mode)", "REL_100|100|false", metaFile.readText().trim())
            assertTrue(
                "Output ($mode) MUST loudly report PUBLIC_INCOMPLETE with identity and manual inspect/retract commands:\n${res.output}",
                res.output.contains("严重警告") &&
                    res.output.contains("PUBLIC_INCOMPLETE") &&
                    res.output.contains("databaseId=100") &&
                    res.output.contains("nodeId=REL_100") &&
                    res.output.contains("draft=false") &&
                    res.output.contains("gh api --hostname github.com repos/test/stream/releases/100") &&
                    res.output.contains("-F draft=true")
            )
        }

        // Subcase 2 (Control 1 — BOTH digest-present AND omitted-digest by-ID download verification):
        // Dropped HTTP 503 publish response where BOTH APK + .sha256 ARE intact (exact IDs, Node IDs,
        // names, digests) on the confirmed-public Release -> classifies PUBLIC_INTACT, keeps Release public, exits 1!
        for (omitDigest in listOf(false, true)) {
            val env = createIsolatedRepo()
            val label = if (omitDigest) "no_digest_dl" else "with_digest"
            val releaseStateFile = File(env.repoDir.parentFile, "r17_p1_1_intact_${label}_state.txt").apply { writeText("missing\n") }
            val metaFile = File(env.repoDir.parentFile, "r17_p1_1_intact_${label}_meta.txt").apply { writeText("REL_100|100|true\n") }
            val assetsStateFile = File(env.repoDir.parentFile, "r17_p1_1_intact_${label}_assets.txt")

            val extraEnv = mutableMapOf(
                "STUB_GH_RELEASE_STATE_FILE" to releaseStateFile.absolutePath,
                "STUB_GH_RELEASE_META_FILE" to metaFile.absolutePath,
                "STUB_GH_ASSETS_STATE_FILE" to assetsStateFile.absolutePath,
                "STUB_GH_PUBLISH_PATCH_DROP_AFTER_APPLY_CODE" to "503"
            )
            if (omitDigest) {
                extraEnv["STUB_GH_OMIT_ASSET_DIGEST"] = "true"
            }

            val res = runLocalCiRelease(
                env,
                ghReleaseState = "missing",
                "v1.0.0",
                "--skip-tests",
                "--allow-debug-sign",
                "--publish",
                "--confirm-exclusive-writer",
                extraEnv = extraEnv
            )

            assertNotEquals("Expected non-zero exit ($label) on dropped 503 publish response", 0, res.exitCode)
            assertFalse("Must NEVER print 本机发版完成 ($label):\n${res.output}", res.output.contains("本机发版完成"))
            val ghCalls = env.ghLog.readText()
            assertFalse("MUST NEVER issue DELETE ($label):\n$ghCalls", ghCalls.contains("api -X DELETE"))
            val patchPayloads = File("${env.ghLog.absolutePath}.patch_payloads.jsonl").readLines().filter { it.isNotBlank() }
            assertEquals(
                "CRITICAL ($label): Intact public Release MUST NOT receive PATCH {\"draft\":true}:\n$patchPayloads",
                listOf("{\"draft\":false}"),
                patchPayloads
            )
            assertEquals("Intact published Release MUST remain public draft=false ($label)", "REL_100|100|false", metaFile.readText().trim())
            assertTrue(
                "Output ($label) MUST confirm PUBLIC_INTACT, keep public, and print live URL:\n${res.output}",
                res.output.contains("PUBLIC_INTACT") &&
                    res.output.contains("保持公开状态") &&
                    res.output.contains("https://github.com/test/stream/releases/tag/v1.0.0") &&
                    res.output.contains("assetId=501") &&
                    res.output.contains("assetId=502")
            )
        }

        // Subcase 3 (Control 2): Dropped HTTP 503 publish response AND follow-up live GET ALSO fails
        // with HTTP 503 (UNKNOWN) -> MUST NOT send PATCH {"draft":true} or DELETE, prints UNKNOWN + manual guidance, exits 1!
        run {
            val env = createIsolatedRepo()
            val releaseStateFile = File(env.repoDir.parentFile, "r17_p1_1_unk_state.txt").apply { writeText("missing\n") }
            val metaFile = File(env.repoDir.parentFile, "r17_p1_1_unk_meta.txt").apply { writeText("REL_100|100|true\n") }
            val assetsStateFile = File(env.repoDir.parentFile, "r17_p1_1_unk_assets.txt")

            val failGetAfterPublishHook = File(env.binDir, "r17_p1_1_fail_get_after_publish.sh").apply {
                writeText(
                    """
                    #!/usr/bin/env bash
                    set -euo pipefail
                    if grep -q 'api -X PATCH' "${env.ghLog.absolutePath}" 2>/dev/null; then
                      echo "HTTP 503: Service Unavailable (simulated follow-up live GET failure)" >&2
                      exit 1
                    fi
                    """.trimIndent()
                )
                setExecutable(true)
            }

            val res = runLocalCiRelease(
                env,
                ghReleaseState = "missing",
                "v1.0.0",
                "--skip-tests",
                "--allow-debug-sign",
                "--publish",
                "--confirm-exclusive-writer",
                extraEnv = mapOf(
                    "STUB_GH_RELEASE_STATE_FILE" to releaseStateFile.absolutePath,
                    "STUB_GH_RELEASE_META_FILE" to metaFile.absolutePath,
                    "STUB_GH_ASSETS_STATE_FILE" to assetsStateFile.absolutePath,
                    "STUB_GH_PUBLISH_PATCH_DROP_AFTER_APPLY_CODE" to "503",
                    "STUB_GH_ON_DRAFT_GET_SCRIPT" to failGetAfterPublishHook.absolutePath
                )
            )

            assertNotEquals("Expected non-zero exit when follow-up GET returns 503", 0, res.exitCode)
            val ghCalls = env.ghLog.readText()
            assertFalse("MUST NEVER issue DELETE on UNKNOWN:\n$ghCalls", ghCalls.contains("api -X DELETE"))
            val patchPayloads = File("${env.ghLog.absolutePath}.patch_payloads.jsonl").readLines().filter { it.isNotBlank() }
            assertEquals(
                "UNKNOWN follow-up GET 503 MUST NOT send PATCH {\"draft\":true}:\n$patchPayloads",
                listOf("{\"draft\":false}"),
                patchPayloads
            )
            assertEquals("Release stays untouched on UNKNOWN", "REL_100|100|false", metaFile.readText().trim())
            assertTrue(
                "Output MUST report UNKNOWN and print manual check command:\n${res.output}",
                res.output.contains("[UNKNOWN]") &&
                    res.output.contains("gh api --hostname github.com repos/test/stream/releases/100")
            )
        }

        // Subcase 4 (Paginated `/releases/{id}/assets` fallback): Dropped 503 publish where follow-up
        // `GET /releases/100` omits `assets` field -> script falls back to `GET /releases/100/assets?per_page=100`,
        // positively confirms `.sha256` is absent, classifies PUBLIC_INCOMPLETE (read-only!), ZERO PATCH {"draft":true}, exits 1!
        run {
            val env = createIsolatedRepo()
            val releaseStateFile = File(env.repoDir.parentFile, "r17_p1_1_pag_state.txt").apply { writeText("missing\n") }
            val metaFile = File(env.repoDir.parentFile, "r17_p1_1_pag_meta.txt").apply { writeText("REL_100|100|true\n") }
            val assetsStateFile = File(env.repoDir.parentFile, "r17_p1_1_pag_assets.txt")

            val dropShaHook = File(env.binDir, "r17_p1_1_pag_drop_sha.sh").apply {
                writeText(
                    """
                    #!/usr/bin/env bash
                    set -euo pipefail
                    if [[ "${'$'}{3:-false}" == "false" ]]; then
                      awk -F'|' '${'$'}2 != "502"' "${'$'}2" > "${'$'}2.tmp" || true
                      mv "${'$'}2.tmp" "${'$'}2"
                    fi
                    """.trimIndent()
                )
                setExecutable(true)
            }

            val res = runLocalCiRelease(
                env,
                ghReleaseState = "missing",
                "v1.0.0",
                "--skip-tests",
                "--allow-debug-sign",
                "--publish",
                "--confirm-exclusive-writer",
                extraEnv = mapOf(
                    "STUB_GH_RELEASE_STATE_FILE" to releaseStateFile.absolutePath,
                    "STUB_GH_RELEASE_META_FILE" to metaFile.absolutePath,
                    "STUB_GH_ASSETS_STATE_FILE" to assetsStateFile.absolutePath,
                    "STUB_GH_OMIT_PUBLIC_GET_RELEASE_ASSETS" to "true",
                    "STUB_GH_ON_PATCH_SCRIPT" to dropShaHook.absolutePath,
                    "STUB_GH_PUBLISH_PATCH_DROP_AFTER_APPLY_CODE" to "503"
                )
            )

            assertNotEquals("Expected non-zero exit", 0, res.exitCode)
            val ghCalls = env.ghLog.readText()
            assertTrue(
                "Expected fallback call to paginated /releases/100/assets?per_page=100:\n$ghCalls",
                ghCalls.contains("repos/test/stream/releases/100/assets?per_page=100&page=1")
            )
            assertFalse("MUST NEVER issue DELETE:\n$ghCalls", ghCalls.contains("api -X DELETE"))
            val patchPayloads = File("${env.ghLog.absolutePath}.patch_payloads.jsonl").readLines().filter { it.isNotBlank() }
            assertEquals("MUST NEVER send unguarded PATCH {\"draft\":true}", listOf("{\"draft\":false}"), patchPayloads)
            assertEquals("Release stays untouched pending manual review", "REL_100|100|false", metaFile.readText().trim())
            assertTrue(
                "Output MUST report PUBLIC_INCOMPLETE + manual retract command after /assets confirms missing .sha256:\n${res.output}",
                res.output.contains("PUBLIC_INCOMPLETE") &&
                    res.output.contains("-F draft=true")
            )
        }
    }

    @Test
    fun `release routes malformed or incomplete 200 publish PATCH responses through unified read-only live verification`() {
        // Exact Codex Round 17 Finding #4 P1-1 Repro:
        // Final draft GET passes; mock publishes Release (`draft=false`) with `.sha256` missing AND
        // returns HTTP 200 with malformed/incomplete fields:
        //   A) missing `html_url`
        //   B) mismatched `tag_name`
        //   C) `draft=true` in PATCH response (even though server actually flipped to `draft=false`)
        //   D) wrong `databaseId`
        // In EVERY case, script MUST NOT exit early before running live same-identity verification!
        // It MUST call `GET /releases/100`, accurately detect `PUBLIC_INCOMPLETE` (missing `.sha256`),
        // print loud manual inspect & retract commands, issue ZERO `PATCH {"draft":true}` and ZERO `DELETE`,
        // and exit 1!
        data class MalformedPatchCase(
            val label: String,
            val extraPatchEnv: Map<String, String>
        )

        val incompleteCases = listOf(
            MalformedPatchCase("missing_html_url", mapOf("STUB_GH_OMIT_PATCH_URL" to "true")),
            MalformedPatchCase("mismatched_tag_name", mapOf("STUB_GH_PATCH_RESPONSE_TAG_OVERRIDE" to "v9.9.9")),
            MalformedPatchCase("stale_draft_true_response", mapOf("STUB_GH_PATCH_RESPONSE_DRAFT_OVERRIDE" to "true")),
            MalformedPatchCase("wrong_database_id", mapOf("STUB_GH_PATCH_RESPONSE_DB_ID_OVERRIDE" to "999"))
        )

        for (tc in incompleteCases) {
            val env = createIsolatedRepo()
            val releaseStateFile = File(env.repoDir.parentFile, "r18_p1_1_${tc.label}_state.txt").apply { writeText("missing\n") }
            val metaFile = File(env.repoDir.parentFile, "r18_p1_1_${tc.label}_meta.txt").apply { writeText("REL_100|100|true\n") }
            val assetsStateFile = File(env.repoDir.parentFile, "r18_p1_1_${tc.label}_assets.txt")

            val dropShaOnPublishHook = File(env.binDir, "r18_p1_1_${tc.label}_drop_sha.sh").apply {
                writeText(
                    """
                    #!/usr/bin/env bash
                    set -euo pipefail
                    if [[ "${'$'}{3:-false}" == "false" ]]; then
                      awk -F'|' '${'$'}2 != "502"' "${'$'}2" > "${'$'}2.tmp" || true
                      mv "${'$'}2.tmp" "${'$'}2"
                    fi
                    """.trimIndent()
                )
                setExecutable(true)
            }

            val extraEnv = mutableMapOf(
                "STUB_GH_RELEASE_STATE_FILE" to releaseStateFile.absolutePath,
                "STUB_GH_RELEASE_META_FILE" to metaFile.absolutePath,
                "STUB_GH_ASSETS_STATE_FILE" to assetsStateFile.absolutePath,
                "STUB_GH_ON_PATCH_SCRIPT" to dropShaOnPublishHook.absolutePath
            )
            extraEnv.putAll(tc.extraPatchEnv)

            val res = runLocalCiRelease(
                env,
                ghReleaseState = "missing",
                "v1.0.0",
                "--skip-tests",
                "--allow-debug-sign",
                "--publish",
                "--confirm-exclusive-writer",
                extraEnv = extraEnv
            )

            assertNotEquals("Expected non-zero exit (${tc.label})", 0, res.exitCode)
            assertFalse("Must NEVER print 本机发版完成 (${tc.label}):\n${res.output}", res.output.contains("本机发版完成"))
            val ghCalls = env.ghLog.readText()
            assertFalse("CRITICAL (${tc.label}): MUST NEVER send DELETE:\n$ghCalls", ghCalls.contains("api -X DELETE"))
            val getAfterPatch = ghCalls.substringAfter("api -X PATCH", "")
            assertTrue(
                "CRITICAL P1-1 (${tc.label}): MUST run live GET repos/test/stream/releases/100 AFTER malformed PATCH response:\n$ghCalls",
                getAfterPatch.contains("repos/test/stream/releases/100")
            )
            val patchPayloads = File("${env.ghLog.absolutePath}.patch_payloads.jsonl").readLines().filter { it.isNotBlank() }
            assertEquals(
                "CRITICAL (${tc.label}): ZERO unguarded PATCH {\"draft\":true} allowed:\n$patchPayloads",
                listOf("{\"draft\":false}"),
                patchPayloads
            )
            assertTrue(
                "Output (${tc.label}) MUST accurately report PUBLIC_INCOMPLETE + missing .sha256 + manual retract command:\n${res.output}",
                res.output.contains("严重警告") &&
                    res.output.contains("PUBLIC_INCOMPLETE") &&
                    res.output.contains("databaseId=100") &&
                    res.output.contains("nodeId=REL_100") &&
                    res.output.contains("draft=false") &&
                    res.output.contains("PureStream-v1.0.0-universal-release.apk.sha256") &&
                    res.output.contains("gh api --hostname github.com repos/test/stream/releases/100") &&
                    res.output.contains("-F draft=true")
            )
        }

        // Control E: Server genuinely remained `draft=true` when PATCH returned `draft=true` ->
        // live same-identity verification accurately reports ALREADY_DRAFT (ZERO PATCH {"draft":true}, ZERO DELETE, exit 1)!
        run {
            val env = createIsolatedRepo()
            val releaseStateFile = File(env.repoDir.parentFile, "r18_p1_1_already_draft_state.txt").apply { writeText("missing\n") }
            val metaFile = File(env.repoDir.parentFile, "r18_p1_1_already_draft_meta.txt").apply { writeText("REL_100|100|true\n") }
            val assetsStateFile = File(env.repoDir.parentFile, "r18_p1_1_already_draft_assets.txt")

            val res = runLocalCiRelease(
                env,
                ghReleaseState = "missing",
                "v1.0.0",
                "--skip-tests",
                "--allow-debug-sign",
                "--publish",
                "--confirm-exclusive-writer",
                extraEnv = mapOf(
                    "STUB_GH_RELEASE_STATE_FILE" to releaseStateFile.absolutePath,
                    "STUB_GH_RELEASE_META_FILE" to metaFile.absolutePath,
                    "STUB_GH_ASSETS_STATE_FILE" to assetsStateFile.absolutePath,
                    "STUB_GH_PATCH_RETURN_DRAFT" to "true"
                )
            )

            assertNotEquals("Expected non-zero exit when Release stays draft=true", 0, res.exitCode)
            val ghCalls = env.ghLog.readText()
            assertFalse("MUST NEVER send DELETE:\n$ghCalls", ghCalls.contains("api -X DELETE"))
            val patchPayloads = File("${env.ghLog.absolutePath}.patch_payloads.jsonl").readLines().filter { it.isNotBlank() }
            assertEquals("ZERO unguarded PATCH {\"draft\":true} allowed", listOf("{\"draft\":false}"), patchPayloads)
            assertEquals("Release stays draft=true", "REL_100|100|true", metaFile.readText().trim())
            assertTrue(
                "Output MUST classify live state as ALREADY_DRAFT:\n${res.output}",
                res.output.contains("ALREADY_DRAFT") &&
                    res.output.contains("draft=true") &&
                    res.output.contains("gh api --hostname github.com repos/test/stream/releases/100")
            )
        }
    }

    @Test
    fun `release never issues unguarded auto-retract PATCH when external writer restores sha256 after publish or after final GET`() {
        // Exact Codex Round 17 Finding #4 P2-1 Repro (in BOTH python3 AND jq-only PATH):
        // Subcase 1: External writer removes `.sha256` during publish PATCH, then restores `.sha256`
        // BEFORE the post-publish live GET -> live check confirms PUBLIC_INTACT, ZERO PATCH {"draft":true},
        // intact Release stays public (`draft=false`), exits 1!
        // Subcase 2: External writer removes `.sha256` during publish PATCH, keeps it missing during the
        // post-publish live GET, and restores `.sha256` RIGHT AFTER that live GET (the exact TOCTOU window
        // Codex P2-1 exploited!) -> because automatic `PATCH {"draft":true}` is REMOVED, the restored intact
        // Release stays PUBLIC (`draft=false`) and is NEVER hidden! Script prints read-only PUBLIC_INCOMPLETE
        // diagnostics + manual inspect/retract commands, and exits 1!
        for (useJqOnly in listOf(false, true)) {
            for (restoreBeforeLiveGet in listOf(true, false)) {
                val env = createIsolatedRepo()
                val mode = if (useJqOnly) "jq" else "py3"
                val timing = if (restoreBeforeLiveGet) "before_get" else "after_get"
                val releaseStateFile = File(env.repoDir.parentFile, "r18_p2_1_${mode}_${timing}_state.txt").apply { writeText("missing\n") }
                val metaFile = File(env.repoDir.parentFile, "r18_p2_1_${mode}_${timing}_meta.txt").apply { writeText("REL_100|100|true\n") }
                val assetsStateFile = File(env.repoDir.parentFile, "r18_p2_1_${mode}_${timing}_assets.txt")
                val savedShaLineFile = File(env.repoDir.parentFile, "r18_p2_1_${mode}_${timing}_saved_sha.txt")

                val removeShaOnPublishHook = File(env.binDir, "r18_p2_1_${mode}_${timing}_remove_sha.sh").apply {
                    writeText(
                        """
                        #!/usr/bin/env bash
                        set -euo pipefail
                        if [[ "${'$'}{3:-false}" == "false" ]]; then
                          awk -F'|' '${'$'}2 == "502"' "${'$'}2" > "${savedShaLineFile.absolutePath}"
                          awk -F'|' '${'$'}2 != "502"' "${'$'}2" > "${'$'}2.tmp" || true
                          mv "${'$'}2.tmp" "${'$'}2"
                        fi
                        """.trimIndent()
                    )
                    setExecutable(true)
                }

                val restoreShaHook = File(env.binDir, "r18_p2_1_${mode}_${timing}_restore_sha.sh").apply {
                    writeText(
                        """
                        #!/usr/bin/env bash
                        set -euo pipefail
                        if [[ -s "${savedShaLineFile.absolutePath}" ]]; then
                          awk -F'|' '${'$'}2 != "502"' "${'$'}2" > "${'$'}2.tmp" || true
                          cat "${savedShaLineFile.absolutePath}" >> "${'$'}2.tmp"
                          mv "${'$'}2.tmp" "${'$'}2"
                        fi
                        """.trimIndent()
                    )
                    setExecutable(true)
                }

                val extraEnv = mutableMapOf(
                    "STUB_GH_RELEASE_STATE_FILE" to releaseStateFile.absolutePath,
                    "STUB_GH_RELEASE_META_FILE" to metaFile.absolutePath,
                    "STUB_GH_ASSETS_STATE_FILE" to assetsStateFile.absolutePath,
                    "STUB_GH_ON_PATCH_SCRIPT" to removeShaOnPublishHook.absolutePath
                )
                if (restoreBeforeLiveGet) {
                    extraEnv["STUB_GH_ON_DRAFT_GET_SCRIPT"] = restoreShaHook.absolutePath
                }
                if (useJqOnly) {
                    extraEnv["PATH"] = createJqOnlyBinDir(env, "r18_p2_1_${timing}").absolutePath
                }

                val res = runLocalCiRelease(
                    env,
                    ghReleaseState = "missing",
                    "v1.0.0",
                    "--skip-tests",
                    "--allow-debug-sign",
                    "--publish",
                    "--confirm-exclusive-writer",
                    extraEnv = extraEnv
                )

                assertNotEquals("Expected non-zero exit ($mode/$timing)", 0, res.exitCode)
                assertFalse("Must NEVER print 本机发版完成 ($mode/$timing):\n${res.output}", res.output.contains("本机发版完成"))
                val ghCalls = env.ghLog.readText()
                assertFalse("CRITICAL ($mode/$timing): MUST NEVER send DELETE:\n$ghCalls", ghCalls.contains("api -X DELETE"))
                val patchPayloads = File("${env.ghLog.absolutePath}.patch_payloads.jsonl").readLines().filter { it.isNotBlank() }
                assertEquals(
                    "CRITICAL P2-1 ($mode/$timing): Script MUST NEVER send unguarded PATCH {\"draft\":true}:\n$patchPayloads",
                    listOf("{\"draft\":false}"),
                    patchPayloads
                )
                assertEquals("Public Release MUST stay draft=false and NEVER be auto-hidden ($mode/$timing)", "REL_100|100|false", metaFile.readText().trim())
                if (restoreBeforeLiveGet) {
                    assertTrue(
                        "Expected PUBLIC_INTACT when .sha256 recovered before live GET ($mode):\n${res.output}",
                        res.output.contains("PUBLIC_INTACT") &&
                            res.output.contains("保持公开状态")
                    )
                } else {
                    assertTrue(
                        "Expected read-only PUBLIC_INCOMPLETE + manual retract guidance when .sha256 absent during live GET ($mode):\n${res.output}",
                        res.output.contains("严重警告") &&
                            res.output.contains("PUBLIC_INCOMPLETE") &&
                            res.output.contains("原子前置条件") &&
                            res.output.contains("gh api --hostname github.com repos/test/stream/releases/100") &&
                            res.output.contains("-F draft=true")
                    )
                }
            }
        }
    }

    @Test
    fun `release live state verification classifies tag drift and metadata-present binary download 404 strictly as UNKNOWN in both python3 and jq modes`() {
        // Exact Codex Round 17 Finding #4 P2-2 Repro in BOTH python3 AND jq-only PATH:
        // Case A (Tag drift): Same databaseId=100 & node_id=REL_100, both intact assets, `tag_name`
        //   changed `v1.0.0 -> v2.0.0` -> MUST be strictly classified as `UNKNOWN` (`tag_drift`),
        //   NOT `PUBLIC_INCOMPLETE`! ZERO `PATCH {"draft":true}`, ZERO `DELETE`, exits 1!
        // Case B (Binary download HTTP 404 while asset ID 502 IS still listed in Release metadata
        //   without `digest`): MUST re-query fresh Release metadata, observe asset ID 502 still listed,
        //   and classify strictly as `UNKNOWN` (`binary_read_failed`), NOT `PUBLIC_INCOMPLETE`!
        //   ZERO `PATCH {"draft":true}`, ZERO `DELETE`, exits 1!
        // Control: Binary download HTTP 404 followed by fresh metadata confirming asset 502 was
        //   ACTUALLY deleted from non-truncated asset list -> classified as `PUBLIC_INCOMPLETE`
        //   (still strictly read-only + manual retract guidance, ZERO `PATCH {"draft":true}`, exits 1)!
        for (useJqOnly in listOf(false, true)) {
            val mode = if (useJqOnly) "jq" else "py3"

            // Case A: Tag drift v1.0.0 -> v2.0.0 with intact assets
            run {
                val env = createIsolatedRepo()
                val releaseStateFile = File(env.repoDir.parentFile, "r18_p2_2_tag_${mode}_state.txt").apply { writeText("missing\n") }
                val metaFile = File(env.repoDir.parentFile, "r18_p2_2_tag_${mode}_meta.txt").apply { writeText("REL_100|100|true\n") }
                val assetsStateFile = File(env.repoDir.parentFile, "r18_p2_2_tag_${mode}_assets.txt")

                val driftTagOnPublishHook = File(env.binDir, "r18_p2_2_drift_tag_${mode}.sh").apply {
                    writeText(
                        """
                        #!/usr/bin/env bash
                        set -euo pipefail
                        if [[ "${'$'}{3:-false}" == "false" ]]; then
                          printf 'v2.0.0\n' > "${env.ghLog.absolutePath}.live_release_tag"
                        fi
                        """.trimIndent()
                    )
                    setExecutable(true)
                }

                val extraEnv = mutableMapOf(
                    "STUB_GH_RELEASE_STATE_FILE" to releaseStateFile.absolutePath,
                    "STUB_GH_RELEASE_META_FILE" to metaFile.absolutePath,
                    "STUB_GH_ASSETS_STATE_FILE" to assetsStateFile.absolutePath,
                    "STUB_GH_ON_PATCH_SCRIPT" to driftTagOnPublishHook.absolutePath
                )
                if (useJqOnly) {
                    extraEnv["PATH"] = createJqOnlyBinDir(env, "r18_p2_2_tag").absolutePath
                }

                val res = runLocalCiRelease(
                    env,
                    ghReleaseState = "missing",
                    "v1.0.0",
                    "--skip-tests",
                    "--allow-debug-sign",
                    "--publish",
                    "--confirm-exclusive-writer",
                    extraEnv = extraEnv
                )

                assertNotEquals("Expected non-zero exit on tag drift ($mode)", 0, res.exitCode)
                val ghCalls = env.ghLog.readText()
                assertFalse("MUST NEVER send DELETE ($mode):\n$ghCalls", ghCalls.contains("api -X DELETE"))
                val patchPayloads = File("${env.ghLog.absolutePath}.patch_payloads.jsonl").readLines().filter { it.isNotBlank() }
                assertEquals("ZERO unguarded PATCH {\"draft\":true} ($mode)", listOf("{\"draft\":false}"), patchPayloads)
                assertEquals("Release stays untouched on tag drift ($mode)", "REL_100|100|false", metaFile.readText().trim())
                assertTrue(
                    "CRITICAL P2-2 Case A ($mode): Tag drift MUST be classified as [UNKNOWN] with tag_drift diagnostic:\n${res.output}",
                    res.output.contains("[UNKNOWN]") &&
                        res.output.contains("tag_drift") &&
                        res.output.contains("v2.0.0") &&
                        res.output.contains("gh api --hostname github.com repos/test/stream/releases/100")
                )
                assertFalse(
                    "CRITICAL P2-2 Case A ($mode): Tag drift MUST NEVER be misclassified as PUBLIC_INCOMPLETE:\n${res.output}",
                    res.output.contains("PUBLIC_INCOMPLETE")
                )
            }

            // Case B: Binary download HTTP 404 while asset ID 502 IS still listed in Release metadata (no digest)
            run {
                val env = createIsolatedRepo()
                val releaseStateFile = File(env.repoDir.parentFile, "r18_p2_2_dl404_${mode}_state.txt").apply { writeText("missing\n") }
                val metaFile = File(env.repoDir.parentFile, "r18_p2_2_dl404_${mode}_meta.txt").apply { writeText("REL_100|100|true\n") }
                val assetsStateFile = File(env.repoDir.parentFile, "r18_p2_2_dl404_${mode}_assets.txt")

                val extraEnv = mutableMapOf(
                    "STUB_GH_RELEASE_STATE_FILE" to releaseStateFile.absolutePath,
                    "STUB_GH_RELEASE_META_FILE" to metaFile.absolutePath,
                    "STUB_GH_ASSETS_STATE_FILE" to assetsStateFile.absolutePath,
                    "STUB_GH_OMIT_ASSET_DIGEST" to "true",
                    "STUB_GH_PUBLISH_PATCH_DROP_AFTER_APPLY_CODE" to "503",
                    "STUB_GH_FAIL_DOWNLOAD_AFTER_PATCH_ASSET_ID" to "502",
                    "STUB_GH_FAIL_DOWNLOAD_ASSET_CODE" to "404"
                )
                if (useJqOnly) {
                    extraEnv["PATH"] = createJqOnlyBinDir(env, "r18_p2_2_dl404").absolutePath
                }

                val res = runLocalCiRelease(
                    env,
                    ghReleaseState = "missing",
                    "v1.0.0",
                    "--skip-tests",
                    "--allow-debug-sign",
                    "--publish",
                    "--confirm-exclusive-writer",
                    extraEnv = extraEnv
                )

                assertNotEquals("Expected non-zero exit on post-publish binary download 404 ($mode)", 0, res.exitCode)
                val ghCalls = env.ghLog.readText()
                assertFalse("MUST NEVER send DELETE ($mode):\n$ghCalls", ghCalls.contains("api -X DELETE"))
                val patchPayloads = File("${env.ghLog.absolutePath}.patch_payloads.jsonl").readLines().filter { it.isNotBlank() }
                assertEquals("ZERO unguarded PATCH {\"draft\":true} ($mode)", listOf("{\"draft\":false}"), patchPayloads)
                // Verify fresh metadata re-query actually occurred after binary download 404 (at least 2 GET /releases/100 after PATCH)
                val postPatchGets = ghCalls.substringAfter("api -X PATCH", "")
                    .lineSequence()
                    .count { it.contains("repos/test/stream/releases/100") && !it.contains("/assets") }
                assertTrue(
                    "Expected at least 2 live GET /releases/100 calls after PATCH (initial + post-404 metadata re-check), got $postPatchGets ($mode):\n$ghCalls",
                    postPatchGets >= 2
                )
                assertTrue(
                    "CRITICAL P2-2 Case B ($mode): Binary download 404 while asset 502 is still listed in metadata MUST be classified as [UNKNOWN] with binary_read_failed diagnostic:\n${res.output}",
                    res.output.contains("[UNKNOWN]") &&
                        res.output.contains("binary_read_failed: asset still listed in metadata") &&
                        res.output.contains("gh api --hostname github.com repos/test/stream/releases/100")
                )
                assertFalse(
                    "CRITICAL P2-2 Case B ($mode): Binary download 404 while asset is still listed in metadata MUST NEVER be misclassified as PUBLIC_INCOMPLETE:\n${res.output}",
                    res.output.contains("PUBLIC_INCOMPLETE")
                )
            }

            // Control: Binary download HTTP 404 followed by fresh metadata confirming asset 502 was
            // ACTUALLY deleted from non-truncated asset list -> classified as PUBLIC_INCOMPLETE (read-only)!
            run {
                val env = createIsolatedRepo()
                val releaseStateFile = File(env.repoDir.parentFile, "r18_p2_2_ctrl_${mode}_state.txt").apply { writeText("missing\n") }
                val metaFile = File(env.repoDir.parentFile, "r18_p2_2_ctrl_${mode}_meta.txt").apply { writeText("REL_100|100|true\n") }
                val assetsStateFile = File(env.repoDir.parentFile, "r18_p2_2_ctrl_${mode}_assets.txt")

                val deleteShaRightBeforePostPatchDownloadHook = File(env.binDir, "r18_p2_2_ctrl_del_${mode}.sh").apply {
                    writeText(
                        """
                        #!/usr/bin/env bash
                        set -euo pipefail
                        # args: <dl_id> <active_state_file>
                        if [[ "${'$'}1" == "502" ]] && grep -q 'api -X PATCH' "${env.ghLog.absolutePath}" 2>/dev/null; then
                          awk -F'|' '${'$'}2 != "502"' "${'$'}2" > "${'$'}2.tmp" || true
                          mv "${'$'}2.tmp" "${'$'}2"
                        fi
                        """.trimIndent()
                    )
                    setExecutable(true)
                }

                val extraEnv = mutableMapOf(
                    "STUB_GH_RELEASE_STATE_FILE" to releaseStateFile.absolutePath,
                    "STUB_GH_RELEASE_META_FILE" to metaFile.absolutePath,
                    "STUB_GH_ASSETS_STATE_FILE" to assetsStateFile.absolutePath,
                    "STUB_GH_OMIT_ASSET_DIGEST" to "true",
                    "STUB_GH_PUBLISH_PATCH_DROP_AFTER_APPLY_CODE" to "503",
                    "STUB_GH_BEFORE_DOWNLOAD_SCRIPT" to deleteShaRightBeforePostPatchDownloadHook.absolutePath
                )
                if (useJqOnly) {
                    extraEnv["PATH"] = createJqOnlyBinDir(env, "r18_p2_2_ctrl").absolutePath
                }

                val res = runLocalCiRelease(
                    env,
                    ghReleaseState = "missing",
                    "v1.0.0",
                    "--skip-tests",
                    "--allow-debug-sign",
                    "--publish",
                    "--confirm-exclusive-writer",
                    extraEnv = extraEnv
                )

                assertNotEquals("Expected non-zero exit when deleted asset causes 404 + metadata absence ($mode)", 0, res.exitCode)
                val ghCalls = env.ghLog.readText()
                assertFalse("MUST NEVER send DELETE ($mode):\n$ghCalls", ghCalls.contains("api -X DELETE"))
                val patchPayloads = File("${env.ghLog.absolutePath}.patch_payloads.jsonl").readLines().filter { it.isNotBlank() }
                assertEquals("ZERO unguarded PATCH {\"draft\":true} ($mode)", listOf("{\"draft\":false}"), patchPayloads)
                assertTrue(
                    "Control ($mode): Genuine deletion confirmed by post-404 fresh metadata MUST be classified as PUBLIC_INCOMPLETE with manual retract guidance:\n${res.output}",
                    res.output.contains("严重警告") &&
                        res.output.contains("PUBLIC_INCOMPLETE") &&
                        res.output.contains("PureStream-v1.0.0-universal-release.apk.sha256") &&
                        res.output.contains("-F draft=true")
                )
            }
        }
    }

    @Test
    fun `release default fresh flow stops safely at verified private draft and requires paired opt-in flags to auto-publish`() {
        // Exact Codex Round 18 Finding #4 P1-1 Tests:
        // 1. Default `./scripts/local-ci.sh release v1.0.0 --skip-tests --allow-debug-sign` MUST:
        //    - build, sign, verify 16KB alignment, tag & push, create private Draft Release (`draft=true`),
        //    - upload APK + `.sha256` with strict `node_id` binding,
        //    - run `verify_draft_release_before_publish` (`LOCKED_TAG_OUTER_OID` + `GET /releases/100`),
        //    - NEVER send `PATCH {"draft":false}` (even if external writer mutates draft afterwards,
        //      and even under `STUB_GH_IMMUTABLE_RELEASES=true`!),
        //    - leave remote cleanly at `draft=true`,
        //    - print verified draft summary + BOTH Web UI & opt-in `--publish --confirm-exclusive-writer` / manual PATCH guidance,
        //    - still run `prune-branches` and exit 0!
        run {
            val env = createIsolatedRepo()
            // Create a merged local branch to verify `prune-branches` still runs cleanly on default draft completion
            git(env.repoDir, "branch", "feat/merged-before-draft")
            val releaseStateFile = File(env.repoDir.parentFile, "r19_p1_1_default_state.txt").apply { writeText("missing\n") }
            val metaFile = File(env.repoDir.parentFile, "r19_p1_1_default_meta.txt").apply { writeText("REL_100|100|true\n") }
            val assetsStateFile = File(env.repoDir.parentFile, "r19_p1_1_default_assets.txt")

            // Simulate an external uncoordinated writer removing `.sha256` right AFTER the final
            // draft verification completes (when `--publish` would have tried to send `PATCH {"draft":false}`).
            // Because default mode withholds `PATCH {"draft":false}`, ZERO half-baked public Release is ever exposed!
            val removeShaAfterFinalDraftVerifyMarker = File(env.repoDir.parentFile, "r19_p1_1_removed_after_verify.marker")
            val postFinalVerifyMutator = File(env.binDir, "r19_p1_1_post_verify_mutator.sh").apply {
                writeText(
                    """
                    #!/usr/bin/env bash
                    set -euo pipefail
                    # args: <tag> <active_state_file>
                    # Deterministically remove .sha256 (asset 502) AFTER final joint draft GraphQL verification returns!
                    awk -F'|' '${'$'}2 != "502"' "${'$'}2" > "${'$'}2.tmp" || true
                    mv "${'$'}2.tmp" "${'$'}2"
                    touch "${removeShaAfterFinalDraftVerifyMarker.absolutePath}"
                    """.trimIndent()
                )
                setExecutable(true)
            }

            val res = runLocalCiRelease(
                env,
                ghReleaseState = "missing",
                "v1.0.0",
                "--skip-tests",
                "--allow-debug-sign",
                extraEnv = mapOf(
                    "STUB_GH_RELEASE_STATE_FILE" to releaseStateFile.absolutePath,
                    "STUB_GH_RELEASE_META_FILE" to metaFile.absolutePath,
                    "STUB_GH_ASSETS_STATE_FILE" to assetsStateFile.absolutePath,
                    "STUB_GH_IMMUTABLE_RELEASES" to "true",
                    "STUB_GH_AFTER_GRAPHQL_SCRIPT" to postFinalVerifyMutator.absolutePath
                )
            )

            assertEquals("Default draft-first release MUST exit 0 cleanly:\n${res.output}", 0, res.exitCode)
            assertTrue("Expected external post-final-verify mutator to have fired", removeShaAfterFinalDraftVerifyMarker.isFile)
            assertFalse("External writer removed .sha256 after draft verification; remote MUST stay private draft=true (never promoted public!)", assetsStateFile.readText().contains("|502|"))
            val ghCalls = env.ghLog.readText()
            assertTrue(
                "Expected REST draft creation POST repos/test/stream/releases:\n$ghCalls",
                ghCalls.contains("api -X POST --hostname github.com -H Accept: application/vnd.github+json repos/test/stream/releases")
            )
            assertTrue(
                "Expected APK & .sha256 uploads to draft Release 100:\n$ghCalls",
                ghCalls.contains("/releases/100/assets?name=PureStream-v1.0.0-universal-release.apk") &&
                    ghCalls.contains("/releases/100/assets?name=PureStream-v1.0.0-universal-release.apk.sha256")
            )
            assertTrue(
                "Expected draft verification GET repos/test/stream/releases/100:\n$ghCalls",
                ghCalls.contains("api --hostname github.com -H Accept: application/vnd.github+json repos/test/stream/releases/100")
            )
            assertFalse(
                "CRITICAL (#4 P1-1): Default release MUST NEVER send PATCH {\"draft\":false}:\n$ghCalls",
                ghCalls.contains("api -X PATCH")
            )
            assertFalse(
                "Default release MUST NEVER send DELETE:\n$ghCalls",
                ghCalls.contains("api -X DELETE")
            )
            assertFalse(
                "Default release MUST NOT create publish_release_payload.json",
                File("${env.ghLog.absolutePath}.publish_release_payload.json").exists()
            )
            assertEquals("Remote Release MUST remain private draft (draft=true)", "REL_100|100|true", metaFile.readText().trim())
            assertTrue(
                "Output MUST print verified draft summary, explanation, and BOTH publication steps:\n${res.output}",
                res.output.contains("draft=true") &&
                    res.output.contains("databaseId=100") &&
                    res.output.contains("nodeId=REL_100") &&
                    res.output.contains("tagName=v1.0.0") &&
                    res.output.contains("https://github.com/test/stream/releases/tag/v1.0.0") &&
                    res.output.contains("assetId=501") &&
                    res.output.contains("nodeId=RA_501") &&
                    res.output.contains("assetId=502") &&
                    res.output.contains("nodeId=RA_502") &&
                    res.output.contains("Immutable Releases") &&
                    res.output.contains("Publish release") &&
                    res.output.contains("--publish --confirm-exclusive-writer") &&
                    res.output.contains("-F draft=false")
            )
            val remainingBranches = git(env.repoDir, "branch", "--list", "feat/merged-before-draft")
            assertEquals("prune-branches MUST still run and delete merged local branch on default draft completion", "", remainingBranches)
        }

        // 2. Guard tests: `--publish` alone AND `--confirm-exclusive-writer` alone MUST BOTH exit 1
        //    BEFORE any Gradle build, git tag/push, or remote gh mutation!
        for (soloFlag in listOf("--publish", "--confirm-exclusive-writer")) {
            val env = createIsolatedRepo()
            val res = runLocalCiRelease(
                env,
                ghReleaseState = "missing",
                "v1.0.0",
                "--skip-tests",
                "--allow-debug-sign",
                soloFlag
            )
            assertNotEquals("Solo flag $soloFlag MUST fail with non-zero exit", 0, res.exitCode)
            assertTrue(
                "Solo flag $soloFlag error MUST explain paired --publish --confirm-exclusive-writer requirement:\n${res.output}",
                res.output.contains("--publish") && res.output.contains("--confirm-exclusive-writer")
            )
            assertFalse("gradlew MUST NOT execute when $soloFlag is passed without its pair", env.gradlewLog.exists())
            assertFalse("gh MUST NOT execute when $soloFlag is passed without its pair", env.ghLog.exists())
            assertEquals("Local git tags MUST remain untouched for solo $soloFlag", "", git(env.repoDir, "tag", "-l", "v1.0.0"))
            assertEquals("Remote git tags MUST remain untouched for solo $soloFlag", "", git(env.bareOriginDir, "ls-remote", "--tags", ".", "refs/tags/v1.0.0"))
        }
    }

    @Test
    fun `release live diagnostic verifies tag before draft and re-checks live Release metadata after binary CONTENT_MISMATCH in both python3 and jq modes`() {
        // Exact Codex Round 18 Finding #4 P2-1 Repro in BOTH python3 AND jq-only PATH:
        for (useJqOnly in listOf(false, true)) {
            val mode = if (useJqOnly) "jq" else "py3"

            // Bug A1: Same databaseId=100 & node_id=REL_100, draft=true, MISSING tag_name ->
            // MUST be strictly classified as [UNKNOWN] (`tag_drift`), NOT ALREADY_DRAFT,
            // MUST NOT backfill expected `v1.0.0` as observed live tag, and MUST NOT print `-X DELETE`!
            run {
                val env = createIsolatedRepo()
                val releaseStateFile = File(env.repoDir.parentFile, "r19_p2_1_a1_${mode}_state.txt").apply { writeText("missing\n") }
                val metaFile = File(env.repoDir.parentFile, "r19_p2_1_a1_${mode}_meta.txt").apply { writeText("REL_100|100|true\n") }
                val assetsStateFile = File(env.repoDir.parentFile, "r19_p2_1_a1_${mode}_assets.txt")

                val omitTagOnPatchHook = File(env.binDir, "r19_p2_1_a1_omit_tag_${mode}.sh").apply {
                    writeText(
                        """
                        #!/usr/bin/env bash
                        set -euo pipefail
                        touch "${env.ghLog.absolutePath}.live_release_tag_omit"
                        """.trimIndent()
                    )
                    setExecutable(true)
                }

                val extraEnv = mutableMapOf(
                    "STUB_GH_RELEASE_STATE_FILE" to releaseStateFile.absolutePath,
                    "STUB_GH_RELEASE_META_FILE" to metaFile.absolutePath,
                    "STUB_GH_ASSETS_STATE_FILE" to assetsStateFile.absolutePath,
                    "STUB_GH_PATCH_RETURN_DRAFT" to "true",
                    "STUB_GH_ON_PATCH_SCRIPT" to omitTagOnPatchHook.absolutePath
                )
                if (useJqOnly) {
                    extraEnv["PATH"] = createJqOnlyBinDir(env, "r19_p2_1_a1").absolutePath
                }

                val res = runLocalCiRelease(
                    env,
                    ghReleaseState = "missing",
                    "v1.0.0",
                    "--skip-tests",
                    "--allow-debug-sign",
                    "--publish",
                    "--confirm-exclusive-writer",
                    extraEnv = extraEnv
                )

                assertNotEquals("Expected non-zero exit ($mode) for draft with missing tag_name", 0, res.exitCode)
                assertTrue(
                    "CRITICAL P2-1 Bug A1 ($mode): Draft with missing tag_name MUST be classified as [UNKNOWN] with tag_drift & liveTag=<missing>:\n${res.output}",
                    res.output.contains("[UNKNOWN]") &&
                        res.output.contains("tag_drift") &&
                        res.output.contains("liveTag=<missing>") &&
                        res.output.contains("gh api --hostname github.com repos/test/stream/releases/100")
                )
                assertFalse("CRITICAL P2-1 Bug A1 ($mode): MUST NOT classify missing-tag draft as ALREADY_DRAFT:\n${res.output}", res.output.contains("ALREADY_DRAFT"))
                assertFalse("CRITICAL P2-1 Bug A1 ($mode): MUST NOT backfill expected v1.0.0 into observed liveTag/tagName:\n${res.output}", res.output.contains("liveTag=v1.0.0") || res.output.contains("tagName=v1.0.0"))
                assertFalse("CRITICAL P2-1 Bug A1 ($mode): MUST NOT emit manual DELETE command for unverified-tag draft:\n${res.output}", res.output.contains("-X DELETE"))
                assertFalse("CRITICAL P2-1 Bug A1 ($mode): MUST NOT emit manual retract command:\n${res.output}", res.output.contains("-F draft=true"))
                assertFalse("MUST NEVER execute gh api -X DELETE ($mode)", env.ghLog.readText().contains("api -X DELETE"))
            }

            // Bug A2: Same databaseId=100 & node_id=REL_100, draft=true, DRIFTED tag_name="v2.0.0" ->
            // MUST be strictly classified as [UNKNOWN] (`tag_drift`), liveTag=v2.0.0, NOT ALREADY_DRAFT, NO `-X DELETE`!
            run {
                val env = createIsolatedRepo()
                val releaseStateFile = File(env.repoDir.parentFile, "r19_p2_1_a2_${mode}_state.txt").apply { writeText("missing\n") }
                val metaFile = File(env.repoDir.parentFile, "r19_p2_1_a2_${mode}_meta.txt").apply { writeText("REL_100|100|true\n") }
                val assetsStateFile = File(env.repoDir.parentFile, "r19_p2_1_a2_${mode}_assets.txt")

                val driftDraftTagHook = File(env.binDir, "r19_p2_1_a2_drift_tag_${mode}.sh").apply {
                    writeText(
                        """
                        #!/usr/bin/env bash
                        set -euo pipefail
                        printf 'v2.0.0\n' > "${env.ghLog.absolutePath}.live_release_tag"
                        """.trimIndent()
                    )
                    setExecutable(true)
                }

                val extraEnv = mutableMapOf(
                    "STUB_GH_RELEASE_STATE_FILE" to releaseStateFile.absolutePath,
                    "STUB_GH_RELEASE_META_FILE" to metaFile.absolutePath,
                    "STUB_GH_ASSETS_STATE_FILE" to assetsStateFile.absolutePath,
                    "STUB_GH_PATCH_RETURN_DRAFT" to "true",
                    "STUB_GH_ON_PATCH_SCRIPT" to driftDraftTagHook.absolutePath
                )
                if (useJqOnly) {
                    extraEnv["PATH"] = createJqOnlyBinDir(env, "r19_p2_1_a2").absolutePath
                }

                val res = runLocalCiRelease(
                    env,
                    ghReleaseState = "missing",
                    "v1.0.0",
                    "--skip-tests",
                    "--allow-debug-sign",
                    "--publish",
                    "--confirm-exclusive-writer",
                    extraEnv = extraEnv
                )

                assertNotEquals("Expected non-zero exit ($mode) for draft with drifted tag_name=v2.0.0", 0, res.exitCode)
                assertTrue(
                    "CRITICAL P2-1 Bug A2 ($mode): Draft with drifted tag v2.0.0 MUST be classified as [UNKNOWN] with tag_drift & liveTag=v2.0.0:\n${res.output}",
                    res.output.contains("[UNKNOWN]") &&
                        res.output.contains("tag_drift") &&
                        res.output.contains("liveTag=v2.0.0") &&
                        res.output.contains("gh api --hostname github.com repos/test/stream/releases/100")
                )
                assertFalse("CRITICAL P2-1 Bug A2 ($mode): MUST NOT classify drifted-tag draft as ALREADY_DRAFT:\n${res.output}", res.output.contains("ALREADY_DRAFT"))
                assertFalse("CRITICAL P2-1 Bug A2 ($mode): MUST NOT emit manual DELETE command:\n${res.output}", res.output.contains("-X DELETE"))
                assertFalse("CRITICAL P2-1 Bug A2 ($mode): MUST NOT emit manual retract command:\n${res.output}", res.output.contains("-F draft=true"))
            }

            // Bug B1: Initial post-publish GET /releases/100 returns v1.0.0 (no digest); during binary
            // download of APK (501), Release re-binds to v2.0.0 AND download returns non-empty mismatched
            // content -> post-download fresh GET re-check MUST see v2.0.0 and classify strictly as [UNKNOWN]
            // (NOT PUBLIC_INCOMPLETE!), printing ONLY inspect guidance and NO retract command!
            run {
                val env = createIsolatedRepo()
                val releaseStateFile = File(env.repoDir.parentFile, "r19_p2_1_b1_${mode}_state.txt").apply { writeText("missing\n") }
                val metaFile = File(env.repoDir.parentFile, "r19_p2_1_b1_${mode}_meta.txt").apply { writeText("REL_100|100|true\n") }
                val assetsStateFile = File(env.repoDir.parentFile, "r19_p2_1_b1_${mode}_assets.txt")
                val overrideDir = tempFolder.newFolder("r19_p2_1_b1_bytes_${mode}_${System.nanoTime()}")

                val rebindAndCorruptAfterPatchHook = File(env.binDir, "r19_p2_1_b1_rebind_${mode}.sh").apply {
                    writeText(
                        """
                        #!/usr/bin/env bash
                        set -euo pipefail
                        # args: <dl_id> <active_state_file>
                        if [[ "${'$'}1" == "501" ]] && grep -q 'api -X PATCH' "${env.ghLog.absolutePath}" 2>/dev/null; then
                          # Return non-empty mismatched content for asset 501 AND re-bind Release tag to v2.0.0!
                          printf 'TAMPERED_V2_APK_BYTES_MISMATCH\n' > "${overrideDir.absolutePath}/501"
                          printf 'v2.0.0\n' > "${env.ghLog.absolutePath}.live_release_tag"
                        fi
                        """.trimIndent()
                    )
                    setExecutable(true)
                }

                val extraEnv = mutableMapOf(
                    "STUB_GH_RELEASE_STATE_FILE" to releaseStateFile.absolutePath,
                    "STUB_GH_RELEASE_META_FILE" to metaFile.absolutePath,
                    "STUB_GH_ASSETS_STATE_FILE" to assetsStateFile.absolutePath,
                    "STUB_GH_OMIT_ASSET_DIGEST" to "true",
                    "STUB_GH_PUBLISH_PATCH_DROP_AFTER_APPLY_CODE" to "503",
                    "STUB_GH_ASSET_BYTES_OVERRIDE_DIR" to overrideDir.absolutePath,
                    "STUB_GH_BEFORE_DOWNLOAD_SCRIPT" to rebindAndCorruptAfterPatchHook.absolutePath
                )
                if (useJqOnly) {
                    extraEnv["PATH"] = createJqOnlyBinDir(env, "r19_p2_1_b1").absolutePath
                }

                val res = runLocalCiRelease(
                    env,
                    ghReleaseState = "missing",
                    "v1.0.0",
                    "--skip-tests",
                    "--allow-debug-sign",
                    "--publish",
                    "--confirm-exclusive-writer",
                    extraEnv = extraEnv
                )

                assertNotEquals("Expected non-zero exit ($mode) when tag re-binds to v2.0.0 during mismatched download", 0, res.exitCode)
                val ghCalls = env.ghLog.readText()
                val postPatchGets = ghCalls.substringAfter("api -X PATCH", "")
                    .lineSequence()
                    .count { it.contains("repos/test/stream/releases/100") && !it.contains("/assets") }
                assertTrue(
                    "CRITICAL P2-1 Bug B1 ($mode): MUST re-query live GET /releases/100 AFTER binary CONTENT_MISMATCH (got $postPatchGets):\n$ghCalls",
                    postPatchGets >= 2
                )
                assertTrue(
                    "CRITICAL P2-1 Bug B1 ($mode): Re-bound tag v2.0.0 after CONTENT_MISMATCH MUST be classified as [UNKNOWN] with tag_drift & liveTag=v2.0.0:\n${res.output}",
                    res.output.contains("[UNKNOWN]") &&
                        res.output.contains("tag_drift") &&
                        res.output.contains("liveTag=v2.0.0") &&
                        res.output.contains("gh api --hostname github.com repos/test/stream/releases/100")
                )
                assertFalse("CRITICAL P2-1 Bug B1 ($mode): MUST NOT misclassify drifted Release as PUBLIC_INCOMPLETE:\n${res.output}", res.output.contains("PUBLIC_INCOMPLETE"))
                assertFalse("CRITICAL P2-1 Bug B1 ($mode): MUST NOT emit retract command (-F draft=true) for drifted Release:\n${res.output}", res.output.contains("-F draft=true"))
                assertFalse("CRITICAL P2-1 Bug B1 ($mode): MUST NOT emit delete command (-X DELETE):\n${res.output}", res.output.contains("-X DELETE"))
            }

            // Bug B2 (Control): Binary download of APK (501) returns CONTENT_MISMATCH, and fresh
            // post-download GET /releases/100 STILL confirms v1.0.0 + draft=false + exact databaseId=100,
            // node_id=REL_100 + bound asset 501 -> classified strictly as PUBLIC_INCOMPLETE!
            run {
                val env = createIsolatedRepo()
                val releaseStateFile = File(env.repoDir.parentFile, "r19_p2_1_b2_${mode}_state.txt").apply { writeText("missing\n") }
                val metaFile = File(env.repoDir.parentFile, "r19_p2_1_b2_${mode}_meta.txt").apply { writeText("REL_100|100|true\n") }
                val assetsStateFile = File(env.repoDir.parentFile, "r19_p2_1_b2_${mode}_assets.txt")
                val overrideDir = tempFolder.newFolder("r19_p2_1_b2_bytes_${mode}_${System.nanoTime()}")

                val corruptWithoutRebindHook = File(env.binDir, "r19_p2_1_b2_corrupt_${mode}.sh").apply {
                    writeText(
                        """
                        #!/usr/bin/env bash
                        set -euo pipefail
                        if [[ "${'$'}1" == "501" ]] && grep -q 'api -X PATCH' "${env.ghLog.absolutePath}" 2>/dev/null; then
                          printf 'CORRUPTED_SAME_RELEASE_APK_BYTES\n' > "${overrideDir.absolutePath}/501"
                        fi
                        """.trimIndent()
                    )
                    setExecutable(true)
                }

                val extraEnv = mutableMapOf(
                    "STUB_GH_RELEASE_STATE_FILE" to releaseStateFile.absolutePath,
                    "STUB_GH_RELEASE_META_FILE" to metaFile.absolutePath,
                    "STUB_GH_ASSETS_STATE_FILE" to assetsStateFile.absolutePath,
                    "STUB_GH_OMIT_ASSET_DIGEST" to "true",
                    "STUB_GH_PUBLISH_PATCH_DROP_AFTER_APPLY_CODE" to "503",
                    "STUB_GH_ASSET_BYTES_OVERRIDE_DIR" to overrideDir.absolutePath,
                    "STUB_GH_BEFORE_DOWNLOAD_SCRIPT" to corruptWithoutRebindHook.absolutePath
                )
                if (useJqOnly) {
                    extraEnv["PATH"] = createJqOnlyBinDir(env, "r19_p2_1_b2").absolutePath
                }

                val res = runLocalCiRelease(
                    env,
                    ghReleaseState = "missing",
                    "v1.0.0",
                    "--skip-tests",
                    "--allow-debug-sign",
                    "--publish",
                    "--confirm-exclusive-writer",
                    extraEnv = extraEnv
                )

                assertNotEquals("Expected non-zero exit ($mode) for genuine same-release CONTENT_MISMATCH", 0, res.exitCode)
                val ghCalls = env.ghLog.readText()
                val postPatchGets = ghCalls.substringAfter("api -X PATCH", "")
                    .lineSequence()
                    .count { it.contains("repos/test/stream/releases/100") && !it.contains("/assets") }
                assertTrue(
                    "Control Bug B2 ($mode): Expected post-download fresh GET /releases/100 re-check (got $postPatchGets):\n$ghCalls",
                    postPatchGets >= 2
                )
                assertTrue(
                    "Control Bug B2 ($mode): Same-release verified CONTENT_MISMATCH MUST be classified as PUBLIC_INCOMPLETE with manual retract guidance:\n${res.output}",
                    res.output.contains("严重警告") &&
                        res.output.contains("PUBLIC_INCOMPLETE") &&
                        res.output.contains("tagName=v1.0.0") &&
                        res.output.contains("-F draft=true")
                )
            }

            // Bug B3: During binary download of `.sha256` (502) returning CONTENT_MISMATCH, Release is
            // reverted to `draft=true` (keeping `v1.0.0`) -> post-download fresh GET re-check MUST classify
            // as [ALREADY_DRAFT] (NOT PUBLIC_INCOMPLETE!) and NEVER emit `-F draft=true` retract guidance!
            run {
                val env = createIsolatedRepo()
                val releaseStateFile = File(env.repoDir.parentFile, "r19_p2_1_b3_${mode}_state.txt").apply { writeText("missing\n") }
                val metaFile = File(env.repoDir.parentFile, "r19_p2_1_b3_${mode}_meta.txt").apply { writeText("REL_100|100|true\n") }
                val assetsStateFile = File(env.repoDir.parentFile, "r19_p2_1_b3_${mode}_assets.txt")
                val overrideDir = tempFolder.newFolder("r19_p2_1_b3_bytes_${mode}_${System.nanoTime()}")

                val revertDraftDuringShaMismatchHook = File(env.binDir, "r19_p2_1_b3_revert_${mode}.sh").apply {
                    writeText(
                        """
                        #!/usr/bin/env bash
                        set -euo pipefail
                        if [[ "${'$'}1" == "502" ]] && grep -q 'api -X PATCH' "${env.ghLog.absolutePath}" 2>/dev/null; then
                          printf 'CORRUPTED_SHA_BYTES_BEFORE_DRAFT_REVERT\n' > "${overrideDir.absolutePath}/502"
                          printf 'REL_100|100|true\n' > "${metaFile.absolutePath}"
                        fi
                        """.trimIndent()
                    )
                    setExecutable(true)
                }

                val extraEnv = mutableMapOf(
                    "STUB_GH_RELEASE_STATE_FILE" to releaseStateFile.absolutePath,
                    "STUB_GH_RELEASE_META_FILE" to metaFile.absolutePath,
                    "STUB_GH_ASSETS_STATE_FILE" to assetsStateFile.absolutePath,
                    "STUB_GH_OMIT_ASSET_DIGEST" to "true",
                    "STUB_GH_PUBLISH_PATCH_DROP_AFTER_APPLY_CODE" to "503",
                    "STUB_GH_ASSET_BYTES_OVERRIDE_DIR" to overrideDir.absolutePath,
                    "STUB_GH_BEFORE_DOWNLOAD_SCRIPT" to revertDraftDuringShaMismatchHook.absolutePath
                )
                if (useJqOnly) {
                    extraEnv["PATH"] = createJqOnlyBinDir(env, "r19_p2_1_b3").absolutePath
                }

                val res = runLocalCiRelease(
                    env,
                    ghReleaseState = "missing",
                    "v1.0.0",
                    "--skip-tests",
                    "--allow-debug-sign",
                    "--publish",
                    "--confirm-exclusive-writer",
                    extraEnv = extraEnv
                )

                assertNotEquals("Expected non-zero exit ($mode) after dropped PATCH + post-mismatch draft revert", 0, res.exitCode)
                assertTrue(
                    "Bug B3 ($mode): Reverted draft=true with matching tag v1.0.0 after .sha256 CONTENT_MISMATCH MUST classify as [ALREADY_DRAFT]:\n${res.output}",
                    res.output.contains("[ALREADY_DRAFT]") &&
                        res.output.contains("tagName=v1.0.0") &&
                        res.output.contains("draft=true")
                )
                assertFalse("Bug B3 ($mode): MUST NOT misclassify reverted draft as PUBLIC_INCOMPLETE:\n${res.output}", res.output.contains("PUBLIC_INCOMPLETE"))
                assertFalse("Bug B3 ($mode): MUST NOT emit retract command (-F draft=true) for ALREADY_DRAFT:\n${res.output}", res.output.contains("-F draft=true"))
            }
        }
    }

    @Test
    fun `release default draft exit re-verifies live tag and joint GraphQL state after final draft GET in both python3 and jq modes`() {
        // Exact Codex Round 19 Finding #4 P2-5 Repro in BOTH python3 AND jq-only PATH:
        for (useJqOnly in listOf(false, true)) {
            val mode = if (useJqOnly) "jq" else "py3"

            // Subcase A (Exact Codex Round 19 repro): Remote tag in bare origin is DELETED AFTER
            // `verify_draft_release_before_publish`'s pre-GET tag check and BEFORE the final draft
            // `GET /releases/100` returns (while draft ID & both assets still match).
            // Default draft mode MUST exit 1 (NOT 0!), print clear drift/deletion warning,
            // NEVER print draft-verified success or publish instructions, and preserve draft untouched (ZERO DELETE)!
            run {
                val env = createIsolatedRepo()
                val releaseStateFile = File(env.repoDir.parentFile, "r20_p2_5_a_${mode}_state.txt").apply { writeText("missing\n") }
                val metaFile = File(env.repoDir.parentFile, "r20_p2_5_a_${mode}_meta.txt").apply { writeText("REL_100|100|true\n") }
                val assetsStateFile = File(env.repoDir.parentFile, "r20_p2_5_a_${mode}_assets.txt")
                val tagDeletedMarker = File(env.repoDir.parentFile, "r20_p2_5_a_${mode}_deleted.marker")

                val deleteRemoteTagDuringDraftGetHook = File(env.binDir, "r20_p2_5_a_del_tag_${mode}.sh").apply {
                    writeText(
                        """
                        #!/usr/bin/env bash
                        set -euo pipefail
                        if [[ ! -f "${tagDeletedMarker.absolutePath}" ]]; then
                          git --git-dir="${env.bareOriginDir.absolutePath}" update-ref -d refs/tags/v1.0.0
                          touch "${tagDeletedMarker.absolutePath}"
                        fi
                        """.trimIndent()
                    )
                    setExecutable(true)
                }

                val extraEnv = mutableMapOf(
                    "STUB_GH_RELEASE_STATE_FILE" to releaseStateFile.absolutePath,
                    "STUB_GH_RELEASE_META_FILE" to metaFile.absolutePath,
                    "STUB_GH_ASSETS_STATE_FILE" to assetsStateFile.absolutePath,
                    "STUB_GH_ON_DRAFT_GET_SCRIPT" to deleteRemoteTagDuringDraftGetHook.absolutePath
                )
                if (useJqOnly) {
                    extraEnv["PATH"] = createJqOnlyBinDir(env, "r20_p2_5_a").absolutePath
                }

                val res = runLocalCiRelease(
                    env,
                    ghReleaseState = "missing",
                    "v1.0.0",
                    "--skip-tests",
                    "--allow-debug-sign",
                    extraEnv = extraEnv
                )

                assertTrue("Expected remote tag delete hook to have fired ($mode)", tagDeletedMarker.isFile)
                assertEquals("Remote tag MUST actually be gone on bare origin ($mode)", "", git(env.bareOriginDir, "ls-remote", "--tags", ".", "refs/tags/v1.0.0"))
                assertNotEquals("CRITICAL P2-5 ($mode): Default draft mode MUST exit 1 when remote tag was deleted during final draft GET:\n${res.output}", 0, res.exitCode)
                assertFalse("CRITICAL P2-5 ($mode): MUST NOT print draft-verified success:\n${res.output}", res.output.contains("已完成私有草稿 Release 核验") || res.output.contains("本机草稿发版完成") || res.output.contains("tagOuterOid="))
                assertFalse("CRITICAL P2-5 ($mode): MUST NOT print publish instructions:\n${res.output}", res.output.contains("Publish release") || res.output.contains("-F draft=false") || res.output.contains("--publish --confirm-exclusive-writer"))
                assertTrue("Expected clear draft final tag verification failure warning ($mode):\n${res.output}", res.output.contains("草稿终态标签复核") && res.output.contains("草稿终态"))
                val ghCalls = env.ghLog.readText()
                assertFalse("MUST NEVER send PATCH ($mode):\n$ghCalls", ghCalls.contains("api -X PATCH"))
                assertFalse("MUST NEVER send DELETE ($mode):\n$ghCalls", ghCalls.contains("api -X DELETE"))
                assertEquals("Remote draft Release MUST be preserved untouched ($mode)", "REL_100|100|true", metaFile.readText().trim())
                assertEquals("Remote draft state MUST remain exists ($mode)", "exists", releaseStateFile.readText().trim())
            }

            // Subcase B: Joint GraphQL catches remote tag outer OID swap (annotated -> lightweight tag
            // pointing to the SAME commit) right before GraphQL executes in default draft mode!
            run {
                val env = createIsolatedRepo()
                val releaseStateFile = File(env.repoDir.parentFile, "r20_p2_5_b_${mode}_state.txt").apply { writeText("missing\n") }
                val metaFile = File(env.repoDir.parentFile, "r20_p2_5_b_${mode}_meta.txt").apply { writeText("REL_100|100|true\n") }
                val assetsStateFile = File(env.repoDir.parentFile, "r20_p2_5_b_${mode}_assets.txt")

                val swapToLightweightOnGraphqlHook = File(env.binDir, "r20_p2_5_b_swap_tag_${mode}.sh").apply {
                    writeText(
                        """
                        #!/usr/bin/env bash
                        set -euo pipefail
                        git --git-dir="${env.bareOriginDir.absolutePath}" update-ref refs/tags/v1.0.0 "${env.commitA}"
                        """.trimIndent()
                    )
                    setExecutable(true)
                }

                val extraEnv = mutableMapOf(
                    "STUB_GH_RELEASE_STATE_FILE" to releaseStateFile.absolutePath,
                    "STUB_GH_RELEASE_META_FILE" to metaFile.absolutePath,
                    "STUB_GH_ASSETS_STATE_FILE" to assetsStateFile.absolutePath,
                    "STUB_GH_ON_GRAPHQL_SCRIPT" to swapToLightweightOnGraphqlHook.absolutePath
                )
                if (useJqOnly) {
                    extraEnv["PATH"] = createJqOnlyBinDir(env, "r20_p2_5_b").absolutePath
                }

                val res = runLocalCiRelease(
                    env,
                    ghReleaseState = "missing",
                    "v1.0.0",
                    "--skip-tests",
                    "--allow-debug-sign",
                    extraEnv = extraEnv
                )

                assertNotEquals("CRITICAL P2-5 ($mode): Joint draft GraphQL MUST reject tag outer OID drift:\n${res.output}", 0, res.exitCode)
                assertTrue("Expected outer OID drift warning from joint draft GraphQL ($mode):\n${res.output}", res.output.contains("外层对象 OID 已漂移"))
                assertFalse("MUST NOT print draft-verified success or publish instructions ($mode):\n${res.output}", res.output.contains("已完成私有草稿 Release 核验") || res.output.contains("Publish release"))
                val ghCalls = env.ghLog.readText()
                assertTrue("Expected joint draft GraphQL call with releaseNodeId=REL_100 ($mode):\n$ghCalls", ghCalls.contains("api graphql") && ghCalls.contains("releaseNodeId=REL_100"))
                assertFalse("MUST NEVER send PATCH or DELETE ($mode):\n$ghCalls", ghCalls.contains("api -X PATCH") || ghCalls.contains("api -X DELETE"))
                assertEquals("Remote draft MUST be preserved untouched ($mode)", "REL_100|100|true", metaFile.readText().trim())
            }

            // Subcase C: Joint GraphQL `node(id: REL_100)` catches asset removal occurring right AFTER
            // `verify_draft_release_before_publish`'s REST GET!
            run {
                val env = createIsolatedRepo()
                val releaseStateFile = File(env.repoDir.parentFile, "r20_p2_5_c_${mode}_state.txt").apply { writeText("missing\n") }
                val metaFile = File(env.repoDir.parentFile, "r20_p2_5_c_${mode}_meta.txt").apply { writeText("REL_100|100|true\n") }
                val assetsStateFile = File(env.repoDir.parentFile, "r20_p2_5_c_${mode}_assets.txt")

                val dropShaAfterRestGetHook = File(env.binDir, "r20_p2_5_c_drop_sha_${mode}.sh").apply {
                    writeText(
                        """
                        #!/usr/bin/env bash
                        set -euo pipefail
                        awk -F'|' '${'$'}2 != "502"' "${'$'}2" > "${'$'}2.tmp" || true
                        mv "${'$'}2.tmp" "${'$'}2"
                        """.trimIndent()
                    )
                    setExecutable(true)
                }

                val extraEnv = mutableMapOf(
                    "STUB_GH_RELEASE_STATE_FILE" to releaseStateFile.absolutePath,
                    "STUB_GH_RELEASE_META_FILE" to metaFile.absolutePath,
                    "STUB_GH_ASSETS_STATE_FILE" to assetsStateFile.absolutePath,
                    "STUB_GH_AFTER_DRAFT_GET_SCRIPT" to dropShaAfterRestGetHook.absolutePath
                )
                if (useJqOnly) {
                    extraEnv["PATH"] = createJqOnlyBinDir(env, "r20_p2_5_c").absolutePath
                }

                val res = runLocalCiRelease(
                    env,
                    ghReleaseState = "missing",
                    "v1.0.0",
                    "--skip-tests",
                    "--allow-debug-sign",
                    extraEnv = extraEnv
                )

                assertNotEquals("CRITICAL P2-5 ($mode): Joint draft GraphQL MUST reject missing .sha256 removed after REST GET:\n${res.output}", 0, res.exitCode)
                assertTrue("Expected missing .sha256 asset warning from joint draft GraphQL ($mode):\n${res.output}", res.output.contains("PureStream-v1.0.0-universal-release.apk.sha256"))
                assertFalse("MUST NOT print draft-verified success or publish instructions ($mode):\n${res.output}", res.output.contains("已完成私有草稿 Release 核验") || res.output.contains("Publish release"))
                val ghCalls = env.ghLog.readText()
                assertFalse("MUST NEVER send PATCH or DELETE ($mode):\n$ghCalls", ghCalls.contains("api -X PATCH") || ghCalls.contains("api -X DELETE"))
                assertEquals("Remote draft MUST stay draft=true ($mode)", "REL_100|100|true", metaFile.readText().trim())
            }

            // Subcase D: Server hides draft Release from GraphQL `node(id:...)` (`data.node == null`):
            // - D1: `ref` passes + fallback REST draft re-check + post-GraphQL tag check pass -> exits 0 cleanly!
            // - D2: `data.node == null` AND remote tag is deleted on GraphQL -> `ref` check fails IMMEDIATELY (exits 1)!
            for (deleteTagWhenNodeNull in listOf(false, true)) {
                val env = createIsolatedRepo()
                val tagSuffix = if (deleteTagWhenNodeNull) "del" else "ok"
                val releaseStateFile = File(env.repoDir.parentFile, "r20_p2_5_d_${tagSuffix}_${mode}_state.txt").apply { writeText("missing\n") }
                val metaFile = File(env.repoDir.parentFile, "r20_p2_5_d_${tagSuffix}_${mode}_meta.txt").apply { writeText("REL_100|100|true\n") }
                val assetsStateFile = File(env.repoDir.parentFile, "r20_p2_5_d_${tagSuffix}_${mode}_assets.txt")

                val extraEnv = mutableMapOf(
                    "STUB_GH_RELEASE_STATE_FILE" to releaseStateFile.absolutePath,
                    "STUB_GH_RELEASE_META_FILE" to metaFile.absolutePath,
                    "STUB_GH_ASSETS_STATE_FILE" to assetsStateFile.absolutePath,
                    "STUB_GH_GRAPHQL_DRAFT_NODE_NULL" to "true"
                )
                if (deleteTagWhenNodeNull) {
                    val delTagOnGqlHook = File(env.binDir, "r20_p2_5_d_del_${mode}.sh").apply {
                        writeText(
                            """
                            #!/usr/bin/env bash
                            set -euo pipefail
                            git --git-dir="${env.bareOriginDir.absolutePath}" update-ref -d refs/tags/v1.0.0
                            """.trimIndent()
                        )
                        setExecutable(true)
                    }
                    extraEnv["STUB_GH_ON_GRAPHQL_SCRIPT"] = delTagOnGqlHook.absolutePath
                }
                if (useJqOnly) {
                    extraEnv["PATH"] = createJqOnlyBinDir(env, "r20_p2_5_d_${tagSuffix}").absolutePath
                }

                val res = runLocalCiRelease(
                    env,
                    ghReleaseState = "missing",
                    "v1.0.0",
                    "--skip-tests",
                    "--allow-debug-sign",
                    extraEnv = extraEnv
                )

                if (deleteTagWhenNodeNull) {
                    assertNotEquals("CRITICAL P2-5 D2 ($mode): Even when GraphQL hides draft node, missing ref MUST fail immediately:\n${res.output}", 0, res.exitCode)
                    assertFalse("MUST NOT print draft-verified success ($mode):\n${res.output}", res.output.contains("已完成私有草稿 Release 核验") || res.output.contains("Publish release"))
                } else {
                    assertEquals("P2-5 D1 ($mode): When GraphQL hides draft node while ref + REST + final tag pass, default draft MUST succeed:\n${res.output}", 0, res.exitCode)
                    assertTrue("Expected verified draft summary ($mode):\n${res.output}", res.output.contains("已完成私有草稿 Release 核验") && res.output.contains("draft=true"))
                }
                assertFalse("MUST NEVER send PATCH or DELETE ($mode)", env.ghLog.readText().contains("api -X PATCH") || env.ghLog.readText().contains("api -X DELETE"))
            }
        }
    }

    @Test
    fun `release live diagnostic never reports PUBLIC_INTACT when computed SHA-256 mismatch contradicts subsequent metadata digest in both python3 and jq modes`() {
        // Exact Codex Round 19 Finding #4 P2-6 Repro in BOTH python3 AND jq-only PATH:
        // Initial post-publish GET /releases/100 omits asset digests -> script downloads APK (501)
        // by bound assetId and computes WRONG SHA-256 (`CONTENT_MISMATCH`) -> `recheck_live_metadata_after_content_mismatch`
        // performs a second GET /releases/100 returning the SAME `tag_name=v1.0.0`, `id=100`, `node_id=REL_100`,
        // `assetId=501` which NOW claims `digest: "sha256:<expected>"` (`PUBLIC_INTACT`).
        // Script MUST NOT overwrite the computed SHA-256 mismatch with `PUBLIC_INTACT`!
        // It MUST classify strictly as `[UNKNOWN]` with `contradictory_evidence`, preserve the mismatch warning,
        // send ZERO PATCH {"draft":true} and ZERO DELETE, and exit 1!
        for (useJqOnly in listOf(false, true)) {
            val mode = if (useJqOnly) "jq" else "py3"

            val env = createIsolatedRepo()
            val releaseStateFile = File(env.repoDir.parentFile, "r20_p2_6_${mode}_state.txt").apply { writeText("missing\n") }
            val metaFile = File(env.repoDir.parentFile, "r20_p2_6_${mode}_meta.txt").apply { writeText("REL_100|100|true\n") }
            val assetsStateFile = File(env.repoDir.parentFile, "r20_p2_6_${mode}_assets.txt")
            val overrideDir = tempFolder.newFolder("r20_p2_6_bytes_${mode}_${System.nanoTime()}")

            val contradictDigestAfterCorruptDownloadHook = File(env.binDir, "r20_p2_6_contradict_${mode}.sh").apply {
                writeText(
                    """
                    #!/usr/bin/env bash
                    set -euo pipefail
                    # args: <dl_id> <active_state_file>
                    if [[ "${'$'}1" == "501" ]] && grep -q 'api -X PATCH' "${env.ghLog.absolutePath}" 2>/dev/null; then
                      # 1. Serve corrupted non-empty bytes so computed SHA-256 triggers CONTENT_MISMATCH
                      printf 'CORRUPTED_APK_BYTES_CONTRADICTORY_SERVER\n' > "${overrideDir.absolutePath}/501"
                      # 2. Immediately flip server metadata to start advertising the matching sha256 digest on the next GET!
                      printf 'false\n' > "${env.ghLog.absolutePath}.omit_asset_digest_override"
                    fi
                    """.trimIndent()
                )
                setExecutable(true)
            }

            val extraEnv = mutableMapOf(
                "STUB_GH_RELEASE_STATE_FILE" to releaseStateFile.absolutePath,
                "STUB_GH_RELEASE_META_FILE" to metaFile.absolutePath,
                "STUB_GH_ASSETS_STATE_FILE" to assetsStateFile.absolutePath,
                "STUB_GH_OMIT_ASSET_DIGEST" to "true",
                "STUB_GH_PUBLISH_PATCH_DROP_AFTER_APPLY_CODE" to "503",
                "STUB_GH_ASSET_BYTES_OVERRIDE_DIR" to overrideDir.absolutePath,
                "STUB_GH_BEFORE_DOWNLOAD_SCRIPT" to contradictDigestAfterCorruptDownloadHook.absolutePath
            )
            if (useJqOnly) {
                extraEnv["PATH"] = createJqOnlyBinDir(env, "r20_p2_6").absolutePath
            }

            val res = runLocalCiRelease(
                env,
                ghReleaseState = "missing",
                "v1.0.0",
                "--skip-tests",
                "--allow-debug-sign",
                "--publish",
                "--confirm-exclusive-writer",
                extraEnv = extraEnv
            )

            assertNotEquals("Expected non-zero exit ($mode) on contradictory computed SHA-256 vs metadata digest", 0, res.exitCode)
            val ghCalls = env.ghLog.readText()
            val postPatchGets = ghCalls.substringAfter("api -X PATCH", "")
                .lineSequence()
                .count { it.contains("repos/test/stream/releases/100") && !it.contains("/assets") }
            assertTrue(
                "Expected post-mismatch fresh GET /releases/100 re-check (got $postPatchGets) ($mode):\n$ghCalls",
                postPatchGets >= 2
            )
            val patchPayloads = File("${env.ghLog.absolutePath}.patch_payloads.jsonl").readLines().filter { it.isNotBlank() }
            assertEquals("ZERO unguarded PATCH {\"draft\":true} allowed ($mode)", listOf("{\"draft\":false}"), patchPayloads)
            assertFalse("MUST NEVER send DELETE ($mode):\n$ghCalls", ghCalls.contains("api -X DELETE"))
            assertTrue(
                "CRITICAL P2-6 ($mode): Contradictory metadata claiming valid digest after computed CONTENT_MISMATCH MUST classify strictly as [UNKNOWN] with contradictory_evidence:\n${res.output}",
                res.output.contains("[UNKNOWN]") &&
                    res.output.contains("contradictory_evidence") &&
                    res.output.contains("SHA-256") &&
                    res.output.contains("gh api --hostname github.com repos/test/stream/releases/100")
            )
            assertFalse(
                "CRITICAL P2-6 ($mode): MUST NEVER report PUBLIC_INTACT or '完整无误' after a computed SHA-256 CONTENT_MISMATCH:\n${res.output}",
                res.output.contains("PUBLIC_INTACT") || res.output.contains("完整无误")
            )
            assertFalse("CRITICAL P2-6 ($mode): MUST NOT emit retract (-F draft=true) or DELETE on UNKNOWN contradiction:\n${res.output}", res.output.contains("-F draft=true") || res.output.contains("-X DELETE"))
        }
    }

    @Test
    fun `release early draft creation non-draft response performs read-only live inspection and never prints unverified DELETE command`() {
        // Exact Codex Round 19 Finding #4 P2-7 Repro in BOTH python3 AND jq-only PATH:
        for (useJqOnly in listOf(false, true)) {
            val mode = if (useJqOnly) "jq" else "py3"

            // Subcase A (Exact Codex Round 19 repro): POST /releases returns `draft=false` while live
            // object for ID 100 is already published (`draft=false`) and bound to different tag `v2.0.0`!
            run {
                val env = createIsolatedRepo()
                val metaFile = File(env.repoDir.parentFile, "r20_p2_7_a_${mode}_meta.txt").apply { writeText("REL_100|100|true\n") }
                val rebindToPublishedV2Hook = File(env.binDir, "r20_p2_7_a_rebind_${mode}.sh").apply {
                    writeText(
                        """
                        #!/usr/bin/env bash
                        set -euo pipefail
                        printf 'v2.0.0\n' > "${env.ghLog.absolutePath}.live_release_tag"
                        printf 'REL_100|100|false\n' > "${metaFile.absolutePath}"
                        """.trimIndent()
                    )
                    setExecutable(true)
                }

                val extraEnv = mutableMapOf(
                    "STUB_GH_RELEASE_META_FILE" to metaFile.absolutePath,
                    "STUB_GH_CREATE_RETURN_DRAFT" to "false",
                    "STUB_GH_ON_CREATE_SCRIPT" to rebindToPublishedV2Hook.absolutePath
                )
                if (useJqOnly) {
                    extraEnv["PATH"] = createJqOnlyBinDir(env, "r20_p2_7_a").absolutePath
                }

                val res = runLocalCiRelease(
                    env,
                    ghReleaseState = "missing",
                    "v1.0.0",
                    "--skip-tests",
                    "--allow-debug-sign",
                    extraEnv = extraEnv
                )

                assertNotEquals("Expected non-zero exit ($mode) when POST /releases returns draft=false", 0, res.exitCode)
                val ghCalls = env.ghLog.readText()
                assertTrue(
                    "CRITICAL P2-7 A ($mode): MUST perform read-only live GET /releases/100 inspection:\n$ghCalls",
                    ghCalls.contains("api --hostname github.com -H Accept: application/vnd.github+json repos/test/stream/releases/100")
                )
                assertFalse("Must NOT upload assets ($mode):\n$ghCalls", ghCalls.contains("/releases/100/assets?name="))
                assertFalse("MUST NEVER send DELETE or PATCH ($mode):\n$ghCalls", ghCalls.contains("api -X DELETE") || ghCalls.contains("api -X PATCH"))
                assertTrue(
                    "CRITICAL P2-7 A ($mode): Output MUST classify drifted v2.0.0 as [UNKNOWN] with tag_drift and read-only inspect command:\n${res.output}",
                    res.output.contains("[UNKNOWN]") &&
                        res.output.contains("tag_drift") &&
                        res.output.contains("liveTag=v2.0.0") &&
                        res.output.contains("gh api --hostname github.com repos/test/stream/releases/100")
                )
                assertFalse(
                    "CRITICAL P2-7 A ($mode): MUST NEVER print any -X DELETE command for published/drifted Release:\n${res.output}",
                    res.output.contains("-X DELETE")
                )
            }

            // Subcase B: POST /releases returns `draft=false`, while live object is `draft=true` BUT drifted to `v2.0.0`!
            run {
                val env = createIsolatedRepo()
                val metaFile = File(env.repoDir.parentFile, "r20_p2_7_b_${mode}_meta.txt").apply { writeText("REL_100|100|true\n") }
                val rebindToDraftV2Hook = File(env.binDir, "r20_p2_7_b_rebind_${mode}.sh").apply {
                    writeText(
                        """
                        #!/usr/bin/env bash
                        set -euo pipefail
                        printf 'v2.0.0\n' > "${env.ghLog.absolutePath}.live_release_tag"
                        printf 'REL_100|100|true\n' > "${metaFile.absolutePath}"
                        """.trimIndent()
                    )
                    setExecutable(true)
                }

                val extraEnv = mutableMapOf(
                    "STUB_GH_RELEASE_META_FILE" to metaFile.absolutePath,
                    "STUB_GH_CREATE_RETURN_DRAFT" to "false",
                    "STUB_GH_ON_CREATE_SCRIPT" to rebindToDraftV2Hook.absolutePath
                )
                if (useJqOnly) {
                    extraEnv["PATH"] = createJqOnlyBinDir(env, "r20_p2_7_b").absolutePath
                }

                val res = runLocalCiRelease(
                    env,
                    ghReleaseState = "missing",
                    "v1.0.0",
                    "--skip-tests",
                    "--allow-debug-sign",
                    extraEnv = extraEnv
                )

                assertNotEquals("Expected non-zero exit ($mode)", 0, res.exitCode)
                assertTrue("Expected live GET /releases/100 ($mode)", env.ghLog.readText().contains("repos/test/stream/releases/100"))
                assertTrue(
                    "CRITICAL P2-7 B ($mode): Drifted draft v2.0.0 MUST output [UNKNOWN] + tag_drift + read-only inspect command:\n${res.output}",
                    res.output.contains("[UNKNOWN]") &&
                        res.output.contains("tag_drift") &&
                        res.output.contains("liveTag=v2.0.0") &&
                        res.output.contains("gh api --hostname github.com repos/test/stream/releases/100")
                )
                assertFalse("CRITICAL P2-7 B ($mode): MUST NEVER print -X DELETE for drifted draft:\n${res.output}", res.output.contains("-X DELETE"))
            }

            // Subcase C: POST /releases returns `draft=false`, and live GET /releases/100 fails with HTTP 503!
            run {
                val env = createIsolatedRepo()
                val extraEnv = mutableMapOf(
                    "STUB_GH_CREATE_RETURN_DRAFT" to "false",
                    "STUB_GH_FAIL_DRAFT_GET_CODE" to "503"
                )
                if (useJqOnly) {
                    extraEnv["PATH"] = createJqOnlyBinDir(env, "r20_p2_7_c").absolutePath
                }

                val res = runLocalCiRelease(
                    env,
                    ghReleaseState = "missing",
                    "v1.0.0",
                    "--skip-tests",
                    "--allow-debug-sign",
                    extraEnv = extraEnv
                )

                assertNotEquals("Expected non-zero exit ($mode)", 0, res.exitCode)
                assertTrue("Expected live GET /releases/100 attempt ($mode)", env.ghLog.readText().contains("repos/test/stream/releases/100"))
                assertTrue(
                    "CRITICAL P2-7 C ($mode): Failed live GET 503 MUST output [UNKNOWN] + read-only inspect command:\n${res.output}",
                    res.output.contains("[UNKNOWN]") &&
                        res.output.contains("503") &&
                        res.output.contains("gh api --hostname github.com repos/test/stream/releases/100")
                )
                assertFalse("CRITICAL P2-7 C ($mode): MUST NEVER print -X DELETE when live GET failed:\n${res.output}", res.output.contains("-X DELETE"))
            }

            // Subcase D (Control): POST /releases returns `draft=false`, while live GET /releases/100
            // POSITIVELY confirms exact databaseId=100, node_id=REL_100, tag_name=v1.0.0, AND draft=true ->
            // exits 1, executes ZERO DELETE, and manual cleanup suggestion IS allowed!
            run {
                val env = createIsolatedRepo()
                val metaFile = File(env.repoDir.parentFile, "r20_p2_7_d_${mode}_meta.txt").apply { writeText("REL_100|100|true\n") }
                val restoreDraftLiveStateHook = File(env.binDir, "r20_p2_7_d_draft_${mode}.sh").apply {
                    writeText(
                        """
                        #!/usr/bin/env bash
                        set -euo pipefail
                        printf 'REL_100|100|true\n' > "${metaFile.absolutePath}"
                        """.trimIndent()
                    )
                    setExecutable(true)
                }

                val extraEnv = mutableMapOf(
                    "STUB_GH_RELEASE_META_FILE" to metaFile.absolutePath,
                    "STUB_GH_CREATE_RETURN_DRAFT" to "false",
                    "STUB_GH_ON_CREATE_SCRIPT" to restoreDraftLiveStateHook.absolutePath
                )
                if (useJqOnly) {
                    extraEnv["PATH"] = createJqOnlyBinDir(env, "r20_p2_7_d").absolutePath
                }

                val res = runLocalCiRelease(
                    env,
                    ghReleaseState = "missing",
                    "v1.0.0",
                    "--skip-tests",
                    "--allow-debug-sign",
                    extraEnv = extraEnv
                )

                assertNotEquals("Expected non-zero exit ($mode)", 0, res.exitCode)
                val ghCalls = env.ghLog.readText()
                assertTrue("Expected live GET /releases/100 ($mode)", ghCalls.contains("repos/test/stream/releases/100"))
                assertFalse("MUST NEVER execute automatic DELETE ($mode)", ghCalls.contains("api -X DELETE"))
                assertTrue(
                    "Control P2-7 D ($mode): When live GET positively verifies draft=true + exact identity + tag v1.0.0, manual cleanup DELETE suggestion IS allowed:\n${res.output}",
                    res.output.contains("draft=true") &&
                        res.output.contains("tagName=v1.0.0") &&
                        res.output.contains("gh api -X DELETE --hostname github.com repos/test/stream/releases/100")
                )
            }
        }
    }

    @Test
    fun `release live diagnostic never overwrites prior binary download 404 failure with PUBLIC_INTACT in both python3 and jq modes`() {
        // Exact Codex Round 20 Finding #4 P2-5 Repro in BOTH python3 AND jq-only PATH:
        // Publish PATCH succeeded server-side with dropped 503 response -> initial GET /releases/100
        // omits APK digest -> bound-ID binary download of APK (501) returns HTTP 404 -> follow-up
        // GET /releases/100 still lists same assetId 501 and now advertises expected sha256 digest!
        // Script MUST NOT declare PUBLIC_INTACT without re-downloading & verifying bytes:
        // MUST classify strictly as [UNKNOWN] with `binary_read_failed`, preserve 404 download
        // failure evidence, emit ZERO retract/DELETE commands, and execute ZERO PATCH {"draft":true} / DELETE!
        for (useJqOnly in listOf(false, true)) {
            val mode = if (useJqOnly) "jq" else "py3"

            val env = createIsolatedRepo()
            val releaseStateFile = File(env.repoDir.parentFile, "r21_p2_5_${mode}_state.txt").apply { writeText("missing\n") }
            val metaFile = File(env.repoDir.parentFile, "r21_p2_5_${mode}_meta.txt").apply { writeText("REL_100|100|true\n") }
            val assetsStateFile = File(env.repoDir.parentFile, "r21_p2_5_${mode}_assets.txt")

            val advertiseDigestAfterDownload404Hook = File(env.binDir, "r21_p2_5_flip_digest_${mode}.sh").apply {
                writeText(
                    """
                    #!/usr/bin/env bash
                    set -euo pipefail
                    if [[ "${'$'}1" == "501" ]] && grep -q 'api -X PATCH' "${env.ghLog.absolutePath}" 2>/dev/null; then
                      # Right before asset 501 download returns HTTP 404, flip subsequent GET /releases/100
                      # metadata to advertise the matching sha256 digest for asset 501!
                      printf 'false\n' > "${env.ghLog.absolutePath}.omit_asset_digest_override"
                    fi
                    """.trimIndent()
                )
                setExecutable(true)
            }

            val extraEnv = mutableMapOf(
                "STUB_GH_RELEASE_STATE_FILE" to releaseStateFile.absolutePath,
                "STUB_GH_RELEASE_META_FILE" to metaFile.absolutePath,
                "STUB_GH_ASSETS_STATE_FILE" to assetsStateFile.absolutePath,
                "STUB_GH_OMIT_ASSET_DIGEST" to "true",
                "STUB_GH_PUBLISH_PATCH_DROP_AFTER_APPLY_CODE" to "503",
                "STUB_GH_FAIL_DOWNLOAD_AFTER_PATCH_ASSET_ID" to "501",
                "STUB_GH_FAIL_DOWNLOAD_ASSET_CODE" to "404",
                "STUB_GH_BEFORE_DOWNLOAD_SCRIPT" to advertiseDigestAfterDownload404Hook.absolutePath
            )
            if (useJqOnly) {
                extraEnv["PATH"] = createJqOnlyBinDir(env, "r21_p2_5").absolutePath
            }

            val res = runLocalCiRelease(
                env,
                ghReleaseState = "missing",
                "v1.0.0",
                "--skip-tests",
                "--allow-debug-sign",
                "--publish",
                "--confirm-exclusive-writer",
                extraEnv = extraEnv
            )

            assertNotEquals("Expected non-zero exit ($mode) after dropped PATCH + 404 binary download failure", 0, res.exitCode)
            val ghCalls = env.ghLog.readText()
            val postPatchGets = ghCalls.substringAfter("api -X PATCH", "")
                .lineSequence()
                .count { it.contains("repos/test/stream/releases/100") && !it.contains("/assets") }
            assertTrue(
                "Expected post-download follow-up GET /releases/100 (got $postPatchGets) ($mode):\n$ghCalls",
                postPatchGets >= 2
            )
            val patchPayloads = File("${env.ghLog.absolutePath}.patch_payloads.jsonl").readLines().filter { it.isNotBlank() }
            assertEquals("ZERO unguarded PATCH {\"draft\":true} allowed ($mode)", listOf("{\"draft\":false}"), patchPayloads)
            assertFalse("MUST NEVER send DELETE ($mode):\n$ghCalls", ghCalls.contains("api -X DELETE"))
            assertTrue(
                "CRITICAL P2-5 ($mode): Follow-up metadata claiming digest after 404 binary download failure MUST classify strictly as [UNKNOWN] with binary_read_failed and 404 evidence:\n${res.output}",
                res.output.contains("[UNKNOWN]") &&
                    res.output.contains("binary_read_failed") &&
                    res.output.contains("404") &&
                    res.output.contains("gh api --hostname github.com repos/test/stream/releases/100")
            )
            assertFalse(
                "CRITICAL P2-5 ($mode): MUST NEVER overwrite prior 404 download failure with PUBLIC_INTACT or '完整无误':\n${res.output}",
                res.output.contains("PUBLIC_INTACT") || res.output.contains("完整无误")
            )
            assertFalse(
                "CRITICAL P2-5 ($mode): MUST NOT emit retract (-F draft=true) or DELETE on UNKNOWN:\n${res.output}",
                res.output.contains("-F draft=true") || res.output.contains("-X DELETE")
            )
        }
    }

    @Test
    fun `release paginated assets verification re-confirms live release identity tag and draft state after pagination in both python3 and jq modes`() {
        // Exact Codex Round 20 Finding #4 P2-6 Repro in BOTH python3 AND jq-only PATH:
        for (useJqOnly in listOf(false, true)) {
            val mode = if (useJqOnly) "jq" else "py3"

            // Subcase A (Exact Codex Round 20 repro — after computed digest mismatch):
            // Initial GET omits digest -> APK (501) download computes mismatched SHA-256 ->
            // post-mismatch GET /releases/100 returns v1.0.0 WITHOUT `assets` (`NEED_ASSETS_LIST`) ->
            // during `/releases/100/assets?per_page=100` pagination, Release ID 100 re-binds to `v2.0.0`!
            // Post-pagination GET /releases/100 MUST detect `v2.0.0` drift and classify strictly as [UNKNOWN]
            // (read-only inspect only, ZERO retract command `-F draft=true`)!
            run {
                val env = createIsolatedRepo()
                val releaseStateFile = File(env.repoDir.parentFile, "r21_p2_6_a_${mode}_state.txt").apply { writeText("missing\n") }
                val metaFile = File(env.repoDir.parentFile, "r21_p2_6_a_${mode}_meta.txt").apply { writeText("REL_100|100|true\n") }
                val assetsStateFile = File(env.repoDir.parentFile, "r21_p2_6_a_${mode}_assets.txt")
                val overrideDir = tempFolder.newFolder("r21_p2_6_a_bytes_${mode}_${System.nanoTime()}")

                val triggerCorruptThenOmitAssetsHook = File(env.binDir, "r21_p2_6_a_corrupt_${mode}.sh").apply {
                    writeText(
                        """
                        #!/usr/bin/env bash
                        set -euo pipefail
                        if [[ "${'$'}1" == "501" ]] && grep -q 'api -X PATCH' "${env.ghLog.absolutePath}" 2>/dev/null; then
                          printf 'CORRUPTED_APK_BYTES_FOR_PAGINATION_DRIFT\n' > "${overrideDir.absolutePath}/501"
                          printf 'true\n' > "${env.ghLog.absolutePath}.omit_public_get_assets_override"
                        fi
                        """.trimIndent()
                    )
                    setExecutable(true)
                }

                val rebindToV2DuringPaginationHook = File(env.binDir, "r21_p2_6_a_rebind_${mode}.sh").apply {
                    writeText(
                        """
                        #!/usr/bin/env bash
                        set -euo pipefail
                        printf 'v2.0.0\n' > "${env.ghLog.absolutePath}.live_release_tag"
                        """.trimIndent()
                    )
                    setExecutable(true)
                }

                val extraEnv = mutableMapOf(
                    "STUB_GH_RELEASE_STATE_FILE" to releaseStateFile.absolutePath,
                    "STUB_GH_RELEASE_META_FILE" to metaFile.absolutePath,
                    "STUB_GH_ASSETS_STATE_FILE" to assetsStateFile.absolutePath,
                    "STUB_GH_OMIT_ASSET_DIGEST" to "true",
                    "STUB_GH_PUBLISH_PATCH_DROP_AFTER_APPLY_CODE" to "503",
                    "STUB_GH_ASSET_BYTES_OVERRIDE_DIR" to overrideDir.absolutePath,
                    "STUB_GH_BEFORE_DOWNLOAD_SCRIPT" to triggerCorruptThenOmitAssetsHook.absolutePath,
                    "STUB_GH_AFTER_ASSETS_LIST_SCRIPT" to rebindToV2DuringPaginationHook.absolutePath
                )
                if (useJqOnly) {
                    extraEnv["PATH"] = createJqOnlyBinDir(env, "r21_p2_6_a").absolutePath
                }

                val res = runLocalCiRelease(
                    env,
                    ghReleaseState = "missing",
                    "v1.0.0",
                    "--skip-tests",
                    "--allow-debug-sign",
                    "--publish",
                    "--confirm-exclusive-writer",
                    extraEnv = extraEnv
                )

                assertNotEquals("Expected non-zero exit ($mode)", 0, res.exitCode)
                val ghCalls = env.ghLog.readText()
                assertTrue(
                    "Expected paginated /releases/100/assets call ($mode):\n$ghCalls",
                    ghCalls.contains("repos/test/stream/releases/100/assets?per_page=100&page=1")
                )
                val afterAssetsCall = ghCalls.substringAfter("releases/100/assets?per_page=100&page=1", "")
                assertTrue(
                    "CRITICAL P2-6 A ($mode): MUST execute post-pagination GET /releases/100 re-check:\n$ghCalls",
                    afterAssetsCall.contains("repos/test/stream/releases/100")
                )
                assertTrue(
                    "CRITICAL P2-6 A ($mode): Tag drift to v2.0.0 during pagination MUST classify strictly as [UNKNOWN] with post_pagination_identity_drift:\n${res.output}",
                    res.output.contains("[UNKNOWN]") &&
                        res.output.contains("post_pagination_identity_drift") &&
                        res.output.contains("liveTag=v2.0.0") &&
                        res.output.contains("gh api --hostname github.com repos/test/stream/releases/100")
                )
                assertFalse("CRITICAL P2-6 A ($mode): MUST NOT classify drifted Release as PUBLIC_INCOMPLETE:\n${res.output}", res.output.contains("PUBLIC_INCOMPLETE"))
                assertFalse("CRITICAL P2-6 A ($mode): MUST NOT emit retract command (-F draft=true) for drifted v2.0.0:\n${res.output}", res.output.contains("-F draft=true"))
                assertFalse("MUST NEVER send DELETE ($mode)", ghCalls.contains("api -X DELETE"))
            }

            // Subcase B (Direct post-publish pagination drift without download mismatch):
            // Initial GET /releases/100 returns v1.0.0 without `assets` (`NEED_ASSETS_LIST`) while `.sha256`
            // is missing -> during `/releases/100/assets?per_page=100` pagination, Release re-binds to `v2.0.0`!
            // Post-pagination GET /releases/100 MUST detect `v2.0.0` drift -> [UNKNOWN], ZERO retract command!
            run {
                val env = createIsolatedRepo()
                val releaseStateFile = File(env.repoDir.parentFile, "r21_p2_6_b_${mode}_state.txt").apply { writeText("missing\n") }
                val metaFile = File(env.repoDir.parentFile, "r21_p2_6_b_${mode}_meta.txt").apply { writeText("REL_100|100|true\n") }
                val assetsStateFile = File(env.repoDir.parentFile, "r21_p2_6_b_${mode}_assets.txt")

                val dropShaOnPatchHook = File(env.binDir, "r21_p2_6_b_drop_sha_${mode}.sh").apply {
                    writeText(
                        """
                        #!/usr/bin/env bash
                        set -euo pipefail
                        if [[ "${'$'}{3:-false}" == "false" ]]; then
                          awk -F'|' '${'$'}2 != "502"' "${'$'}2" > "${'$'}2.tmp" || true
                          mv "${'$'}2.tmp" "${'$'}2"
                        fi
                        """.trimIndent()
                    )
                    setExecutable(true)
                }

                val rebindToV2DuringPaginationHook = File(env.binDir, "r21_p2_6_b_rebind_${mode}.sh").apply {
                    writeText(
                        """
                        #!/usr/bin/env bash
                        set -euo pipefail
                        printf 'v2.0.0\n' > "${env.ghLog.absolutePath}.live_release_tag"
                        """.trimIndent()
                    )
                    setExecutable(true)
                }

                val extraEnv = mutableMapOf(
                    "STUB_GH_RELEASE_STATE_FILE" to releaseStateFile.absolutePath,
                    "STUB_GH_RELEASE_META_FILE" to metaFile.absolutePath,
                    "STUB_GH_ASSETS_STATE_FILE" to assetsStateFile.absolutePath,
                    "STUB_GH_OMIT_PUBLIC_GET_RELEASE_ASSETS" to "true",
                    "STUB_GH_ON_PATCH_SCRIPT" to dropShaOnPatchHook.absolutePath,
                    "STUB_GH_PUBLISH_PATCH_DROP_AFTER_APPLY_CODE" to "503",
                    "STUB_GH_AFTER_ASSETS_LIST_SCRIPT" to rebindToV2DuringPaginationHook.absolutePath
                )
                if (useJqOnly) {
                    extraEnv["PATH"] = createJqOnlyBinDir(env, "r21_p2_6_b").absolutePath
                }

                val res = runLocalCiRelease(
                    env,
                    ghReleaseState = "missing",
                    "v1.0.0",
                    "--skip-tests",
                    "--allow-debug-sign",
                    "--publish",
                    "--confirm-exclusive-writer",
                    extraEnv = extraEnv
                )

                assertNotEquals("Expected non-zero exit ($mode)", 0, res.exitCode)
                assertTrue(
                    "CRITICAL P2-6 B ($mode): Direct pagination drift to v2.0.0 MUST classify strictly as [UNKNOWN] with post_pagination_identity_drift:\n${res.output}",
                    res.output.contains("[UNKNOWN]") &&
                        res.output.contains("post_pagination_identity_drift") &&
                        res.output.contains("liveTag=v2.0.0")
                )
                assertFalse("CRITICAL P2-6 B ($mode): MUST NOT classify drifted Release as PUBLIC_INCOMPLETE:\n${res.output}", res.output.contains("PUBLIC_INCOMPLETE"))
                assertFalse("CRITICAL P2-6 B ($mode): MUST NOT emit retract command (-F draft=true):\n${res.output}", res.output.contains("-F draft=true"))
            }

            // Subcase C (Post-pagination revert to draft=true keeping v1.0.0):
            // During `/assets` pagination, Release reverts to `draft=true` keeping `v1.0.0` ->
            // post-pagination GET /releases/100 MUST report [ALREADY_DRAFT], ZERO PUBLIC_INCOMPLETE, ZERO `-F draft=true`!
            run {
                val env = createIsolatedRepo()
                val releaseStateFile = File(env.repoDir.parentFile, "r21_p2_6_c_${mode}_state.txt").apply { writeText("missing\n") }
                val metaFile = File(env.repoDir.parentFile, "r21_p2_6_c_${mode}_meta.txt").apply { writeText("REL_100|100|true\n") }
                val assetsStateFile = File(env.repoDir.parentFile, "r21_p2_6_c_${mode}_assets.txt")

                val dropShaOnPatchHook = File(env.binDir, "r21_p2_6_c_drop_sha_${mode}.sh").apply {
                    writeText(
                        """
                        #!/usr/bin/env bash
                        set -euo pipefail
                        if [[ "${'$'}{3:-false}" == "false" ]]; then
                          awk -F'|' '${'$'}2 != "502"' "${'$'}2" > "${'$'}2.tmp" || true
                          mv "${'$'}2.tmp" "${'$'}2"
                        fi
                        """.trimIndent()
                    )
                    setExecutable(true)
                }

                val revertDraftDuringPaginationHook = File(env.binDir, "r21_p2_6_c_draft_${mode}.sh").apply {
                    writeText(
                        """
                        #!/usr/bin/env bash
                        set -euo pipefail
                        printf 'REL_100|100|true\n' > "${metaFile.absolutePath}"
                        """.trimIndent()
                    )
                    setExecutable(true)
                }

                val extraEnv = mutableMapOf(
                    "STUB_GH_RELEASE_STATE_FILE" to releaseStateFile.absolutePath,
                    "STUB_GH_RELEASE_META_FILE" to metaFile.absolutePath,
                    "STUB_GH_ASSETS_STATE_FILE" to assetsStateFile.absolutePath,
                    "STUB_GH_OMIT_PUBLIC_GET_RELEASE_ASSETS" to "true",
                    "STUB_GH_ON_PATCH_SCRIPT" to dropShaOnPatchHook.absolutePath,
                    "STUB_GH_PUBLISH_PATCH_DROP_AFTER_APPLY_CODE" to "503",
                    "STUB_GH_AFTER_ASSETS_LIST_SCRIPT" to revertDraftDuringPaginationHook.absolutePath
                )
                if (useJqOnly) {
                    extraEnv["PATH"] = createJqOnlyBinDir(env, "r21_p2_6_c").absolutePath
                }

                val res = runLocalCiRelease(
                    env,
                    ghReleaseState = "missing",
                    "v1.0.0",
                    "--skip-tests",
                    "--allow-debug-sign",
                    "--publish",
                    "--confirm-exclusive-writer",
                    extraEnv = extraEnv
                )

                assertNotEquals("Expected non-zero exit ($mode)", 0, res.exitCode)
                assertTrue(
                    "CRITICAL P2-6 C ($mode): Draft revert during pagination MUST classify as [ALREADY_DRAFT]:\n${res.output}",
                    res.output.contains("[ALREADY_DRAFT]") && res.output.contains("tagName=v1.0.0")
                )
                assertFalse("MUST NOT classify as PUBLIC_INCOMPLETE ($mode):\n${res.output}", res.output.contains("PUBLIC_INCOMPLETE"))
                assertFalse("MUST NOT emit retract command (-F draft=true) ($mode):\n${res.output}", res.output.contains("-F draft=true"))
            }

            // Subcase D (Control): Release stays `v1.0.0` + `draft=false` post-pagination with missing `.sha256` ->
            // post-pagination GET /releases/100 confirms identity/tag/draft=false -> PUBLIC_INCOMPLETE stands!
            run {
                val env = createIsolatedRepo()
                val releaseStateFile = File(env.repoDir.parentFile, "r21_p2_6_d_${mode}_state.txt").apply { writeText("missing\n") }
                val metaFile = File(env.repoDir.parentFile, "r21_p2_6_d_${mode}_meta.txt").apply { writeText("REL_100|100|true\n") }
                val assetsStateFile = File(env.repoDir.parentFile, "r21_p2_6_d_${mode}_assets.txt")

                val dropShaOnPatchHook = File(env.binDir, "r21_p2_6_d_drop_sha_${mode}.sh").apply {
                    writeText(
                        """
                        #!/usr/bin/env bash
                        set -euo pipefail
                        if [[ "${'$'}{3:-false}" == "false" ]]; then
                          awk -F'|' '${'$'}2 != "502"' "${'$'}2" > "${'$'}2.tmp" || true
                          mv "${'$'}2.tmp" "${'$'}2"
                        fi
                        """.trimIndent()
                    )
                    setExecutable(true)
                }

                val extraEnv = mutableMapOf(
                    "STUB_GH_RELEASE_STATE_FILE" to releaseStateFile.absolutePath,
                    "STUB_GH_RELEASE_META_FILE" to metaFile.absolutePath,
                    "STUB_GH_ASSETS_STATE_FILE" to assetsStateFile.absolutePath,
                    "STUB_GH_OMIT_PUBLIC_GET_RELEASE_ASSETS" to "true",
                    "STUB_GH_ON_PATCH_SCRIPT" to dropShaOnPatchHook.absolutePath,
                    "STUB_GH_PUBLISH_PATCH_DROP_AFTER_APPLY_CODE" to "503"
                )
                if (useJqOnly) {
                    extraEnv["PATH"] = createJqOnlyBinDir(env, "r21_p2_6_d").absolutePath
                }

                val res = runLocalCiRelease(
                    env,
                    ghReleaseState = "missing",
                    "v1.0.0",
                    "--skip-tests",
                    "--allow-debug-sign",
                    "--publish",
                    "--confirm-exclusive-writer",
                    extraEnv = extraEnv
                )

                assertNotEquals("Expected non-zero exit ($mode)", 0, res.exitCode)
                val ghCalls = env.ghLog.readText()
                val afterAssetsCall = ghCalls.substringAfter("releases/100/assets?per_page=100&page=1", "")
                assertTrue(
                    "Control P2-6 D ($mode): Expected post-pagination GET /releases/100 re-check:\n$ghCalls",
                    afterAssetsCall.contains("repos/test/stream/releases/100")
                )
                assertTrue(
                    "Control P2-6 D ($mode): Stable v1.0.0 + draft=false post-pagination with missing .sha256 MUST classify PUBLIC_INCOMPLETE:\n${res.output}",
                    res.output.contains("PUBLIC_INCOMPLETE") &&
                        res.output.contains("tagName=v1.0.0") &&
                        res.output.contains("-F draft=true")
                )
            }
        }
    }

    @Test
    fun `release default draft GraphQL partial-success NOT_FOUND on node enters bound-ID REST fallback even on non-zero gh exit and rejects all other errors in both python3 and jq modes`() {
        // Exact Codex Round 20 Finding #4 P2-7 Repro in BOTH python3 AND jq-only PATH:
        val strictNodeNotFoundErrors =
            """[{"type":"NOT_FOUND","path":["node"],"message":"Could not resolve to a node with the global id of 'REL_100'."}]"""

        for (useJqOnly in listOf(false, true)) {
            val mode = if (useJqOnly) "jq" else "py3"

            // Positive cases: valid repository.ref + node:null + errors strictly path:["node"], type:"NOT_FOUND"
            // with BOTH gh exit 1 (real gh api graphql behavior!) AND gh exit 0 ->
            // MUST enter bound-ID REST fallback (GET /releases/100), re-check live tag, and exit 0!
            for (gqlExit in listOf("1", "0")) {
                val env = createIsolatedRepo()
                val releaseStateFile = File(env.repoDir.parentFile, "r21_p2_7_ok_rc${gqlExit}_${mode}_state.txt").apply { writeText("missing\n") }
                val metaFile = File(env.repoDir.parentFile, "r21_p2_7_ok_rc${gqlExit}_${mode}_meta.txt").apply { writeText("REL_100|100|true\n") }
                val assetsStateFile = File(env.repoDir.parentFile, "r21_p2_7_ok_rc${gqlExit}_${mode}_assets.txt")

                val extraEnv = mutableMapOf(
                    "STUB_GH_RELEASE_STATE_FILE" to releaseStateFile.absolutePath,
                    "STUB_GH_RELEASE_META_FILE" to metaFile.absolutePath,
                    "STUB_GH_ASSETS_STATE_FILE" to assetsStateFile.absolutePath,
                    "STUB_GH_GRAPHQL_DRAFT_NODE_NULL" to "true",
                    "STUB_GH_GRAPHQL_DRAFT_ERRORS_JSON" to strictNodeNotFoundErrors,
                    "STUB_GH_GRAPHQL_DRAFT_EXIT_CODE" to gqlExit,
                    "STUB_GH_GRAPHQL_DRAFT_STDERR" to "gh: Could not resolve to a node with the global id of 'REL_100'."
                )
                if (useJqOnly) {
                    extraEnv["PATH"] = createJqOnlyBinDir(env, "r21_p2_7_ok_rc${gqlExit}").absolutePath
                }

                val res = runLocalCiRelease(
                    env,
                    ghReleaseState = "missing",
                    "v1.0.0",
                    "--skip-tests",
                    "--allow-debug-sign",
                    extraEnv = extraEnv
                )

                assertEquals(
                    "CRITICAL P2-7 ($mode, gqlExit=$gqlExit): Strict partial-success NOT_FOUND on [\"node\"] with valid ref MUST fall back to bound-ID REST and exit 0:\n${res.output}",
                    0,
                    res.exitCode
                )
                val ghCalls = env.ghLog.readText()
                val afterGql = ghCalls.substringAfter("api graphql", "")
                assertTrue(
                    "CRITICAL P2-7 ($mode, gqlExit=$gqlExit): MUST enter bound-ID REST fallback GET /releases/100 after GraphQL partial-success:\n$ghCalls",
                    afterGql.contains("repos/test/stream/releases/100")
                )
                assertTrue(
                    "Expected verified draft summary ($mode, gqlExit=$gqlExit):\n${res.output}",
                    res.output.contains("已完成私有草稿 Release 核验") && res.output.contains("draft=true")
                )
                assertFalse("MUST NEVER send PATCH or DELETE ($mode)", ghCalls.contains("api -X PATCH") || ghCalls.contains("api -X DELETE"))
            }

            // Negative controls: ALL MUST FAIL (exit != 0) and NEVER claim draft verification success!
            data class NegativeCase(
                val label: String,
                val errorsJson: String?,
                val gqlExit: String,
                val deleteRefOnGraphql: Boolean = false,
                val omitNodeKey: Boolean = false
            )

            val negativeCases = listOf(
                NegativeCase(
                    label = "forbidden_on_node_rc1",
                    errorsJson = """[{"type":"FORBIDDEN","path":["node"],"message":"Resource not accessible"}]""",
                    gqlExit = "1"
                ),
                NegativeCase(
                    label = "forbidden_on_node_rc0",
                    errorsJson = """[{"type":"FORBIDDEN","path":["node"],"message":"Resource not accessible"}]""",
                    gqlExit = "0"
                ),
                NegativeCase(
                    label = "not_found_on_ref",
                    errorsJson = """[{"type":"NOT_FOUND","path":["repository","ref"],"message":"Ref missing"}]""",
                    gqlExit = "1"
                ),
                NegativeCase(
                    label = "extra_error_path",
                    errorsJson = """[{"type":"NOT_FOUND","path":["node"],"message":"Node hidden"},{"type":"NOT_FOUND","path":["node","id"],"message":"Extra"}]""",
                    gqlExit = "1"
                ),
                NegativeCase(
                    label = "strict_node_not_found_but_ref_deleted",
                    errorsJson = strictNodeNotFoundErrors,
                    gqlExit = "1",
                    deleteRefOnGraphql = true
                ),
                NegativeCase(
                    label = "strict_node_not_found_but_node_key_omitted",
                    errorsJson = strictNodeNotFoundErrors,
                    gqlExit = "1",
                    omitNodeKey = true
                ),
                NegativeCase(
                    label = "nonzero_exit_without_errors",
                    errorsJson = null,
                    gqlExit = "1"
                )
            )

            for (neg in negativeCases) {
                val env = createIsolatedRepo()
                val releaseStateFile = File(env.repoDir.parentFile, "r21_p2_7_neg_${neg.label}_${mode}_state.txt").apply { writeText("missing\n") }
                val metaFile = File(env.repoDir.parentFile, "r21_p2_7_neg_${neg.label}_${mode}_meta.txt").apply { writeText("REL_100|100|true\n") }
                val assetsStateFile = File(env.repoDir.parentFile, "r21_p2_7_neg_${neg.label}_${mode}_assets.txt")

                val extraEnv = mutableMapOf(
                    "STUB_GH_RELEASE_STATE_FILE" to releaseStateFile.absolutePath,
                    "STUB_GH_RELEASE_META_FILE" to metaFile.absolutePath,
                    "STUB_GH_ASSETS_STATE_FILE" to assetsStateFile.absolutePath,
                    "STUB_GH_GRAPHQL_DRAFT_NODE_NULL" to "true",
                    "STUB_GH_GRAPHQL_DRAFT_EXIT_CODE" to neg.gqlExit
                )
                if (neg.errorsJson != null) {
                    extraEnv["STUB_GH_GRAPHQL_DRAFT_ERRORS_JSON"] = neg.errorsJson
                }
                if (neg.omitNodeKey) {
                    extraEnv["STUB_GH_GRAPHQL_OMIT_NODE_KEY"] = "true"
                }
                if (neg.deleteRefOnGraphql) {
                    val delRefHook = File(env.binDir, "r21_p2_7_neg_delref_${neg.label}_${mode}.sh").apply {
                        writeText(
                            """
                            #!/usr/bin/env bash
                            set -euo pipefail
                            git --git-dir="${env.bareOriginDir.absolutePath}" update-ref -d refs/tags/v1.0.0
                            """.trimIndent()
                        )
                        setExecutable(true)
                    }
                    extraEnv["STUB_GH_ON_GRAPHQL_SCRIPT"] = delRefHook.absolutePath
                }
                if (useJqOnly) {
                    extraEnv["PATH"] = createJqOnlyBinDir(env, "r21_p2_7_neg_${neg.label}").absolutePath
                }

                val res = runLocalCiRelease(
                    env,
                    ghReleaseState = "missing",
                    "v1.0.0",
                    "--skip-tests",
                    "--allow-debug-sign",
                    extraEnv = extraEnv
                )

                assertNotEquals(
                    "CRITICAL P2-7 Negative (${neg.label}, $mode): MUST fail with non-zero exit:\n${res.output}",
                    0,
                    res.exitCode
                )
                assertFalse(
                    "CRITICAL P2-7 Negative (${neg.label}, $mode): MUST NOT print draft-verified success or publish instructions:\n${res.output}",
                    res.output.contains("已完成私有草稿 Release 核验") || res.output.contains("Publish release")
                )
                val ghCalls = env.ghLog.readText()
                assertFalse("MUST NEVER send PATCH or DELETE (${neg.label}, $mode)", ghCalls.contains("api -X PATCH") || ghCalls.contains("api -X DELETE"))
            }
        }
    }

    @Test
    fun `release post-pagination recheck compares per-asset statuses and rejects flipped NEED_DOWNLOAD contradiction as UNKNOWN in both python3 and jq modes`() {
        // Exact Codex Round 21 Finding #4 P2-5 Repro in BOTH python3 AND jq-only PATH:
        // APK by-ID download returns computed SHA-256 mismatch (CONTENT_MISMATCH) ->
        // recheck GET /releases/100 omits assets (NEED_ASSETS_LIST) -> paginated /assets returns
        // paged_verdict=NEED_DOWNLOAD (paged_apk_st=NEED_DOWNLOAD, paged_sha_st=VERIFIED) ->
        // post-pagination GET /releases/100 returns assets with flipped digests:
        // post_verdict=NEED_DOWNLOAD (post_apk_st=VERIFIED, post_sha_st=NEED_DOWNLOAD)!
        // Overall verdict matches (`NEED_DOWNLOAD == NEED_DOWNLOAD`), but per-asset statuses contradict ->
        // MUST classify strictly as [UNKNOWN] (`post_pagination_state_changed`), read-only inspect only,
        // ZERO PUBLIC_INCOMPLETE, ZERO retract command (`-F draft=true`), ZERO DELETE!
        for (useJqOnly in listOf(false, true)) {
            val mode = if (useJqOnly) "jq" else "py3"

            // Subcase A (Exact Codex Round 21 repro — flipped per-asset NEED_DOWNLOAD vs VERIFIED):
            run {
                val env = createIsolatedRepo()
                val releaseStateFile = File(env.repoDir.parentFile, "r22_p2_5_a_${mode}_state.txt").apply { writeText("missing\n") }
                val metaFile = File(env.repoDir.parentFile, "r22_p2_5_a_${mode}_meta.txt").apply { writeText("REL_100|100|true\n") }
                val assetsStateFile = File(env.repoDir.parentFile, "r22_p2_5_a_${mode}_assets.txt")
                val origAssetsBackup = File(env.repoDir.parentFile, "r22_p2_5_a_${mode}_assets_orig.txt")
                val overrideDir = tempFolder.newFolder("r22_p2_5_a_bytes_${mode}_${System.nanoTime()}")

                val stripApkDigestOnPatchHook = File(env.binDir, "r22_p2_5_a_on_patch_${mode}.sh").apply {
                    writeText(
                        """
                        #!/usr/bin/env bash
                        set -euo pipefail
                        if [[ "${'$'}{3:-false}" == "false" ]]; then
                          cp -f "${'$'}2" "${origAssetsBackup.absolutePath}"
                          # Strip digest ONLY from APK (501) -> APK=NEED_DOWNLOAD, SHA(502)=VERIFIED
                          awk -F'|' 'BEGIN{OFS="|"} ${'$'}2 == "501" {${'$'}5 = ""} {print}' "${origAssetsBackup.absolutePath}" > "${'$'}2.tmp"
                          mv "${'$'}2.tmp" "${'$'}2"
                        fi
                        """.trimIndent()
                    )
                    setExecutable(true)
                }

                val corruptApkAndOmitRecheckAssetsHook = File(env.binDir, "r22_p2_5_a_before_dl_${mode}.sh").apply {
                    writeText(
                        """
                        #!/usr/bin/env bash
                        set -euo pipefail
                        if [[ "${'$'}1" == "501" ]] && grep -q 'api -X PATCH' "${env.ghLog.absolutePath}" 2>/dev/null; then
                          printf 'CORRUPTED_APK_BYTES_FOR_PER_ASSET_FLIP\n' > "${overrideDir.absolutePath}/501"
                          printf 'true\n' > "${env.ghLog.absolutePath}.omit_public_get_assets_override"
                        fi
                        """.trimIndent()
                    )
                    setExecutable(true)
                }

                val flipPerAssetDigestAfterPaginationHook = File(env.binDir, "r22_p2_5_a_after_pages_${mode}.sh").apply {
                    writeText(
                        """
                        #!/usr/bin/env bash
                        set -euo pipefail
                        # Post-pagination GET /releases/100 now includes assets, with flipped digests:
                        # APK(501)=VERIFIED (real sha256 restored), SHA(502)=NEED_DOWNLOAD (digest stripped)!
                        printf 'false\n' > "${env.ghLog.absolutePath}.omit_public_get_assets_override"
                        awk -F'|' 'BEGIN{OFS="|"} ${'$'}2 == "502" {${'$'}5 = ""} {print}' "${origAssetsBackup.absolutePath}" > "${'$'}2.tmp"
                        mv "${'$'}2.tmp" "${'$'}2"
                        """.trimIndent()
                    )
                    setExecutable(true)
                }

                val extraEnv = mutableMapOf(
                    "STUB_GH_RELEASE_STATE_FILE" to releaseStateFile.absolutePath,
                    "STUB_GH_RELEASE_META_FILE" to metaFile.absolutePath,
                    "STUB_GH_ASSETS_STATE_FILE" to assetsStateFile.absolutePath,
                    "STUB_GH_ON_PATCH_SCRIPT" to stripApkDigestOnPatchHook.absolutePath,
                    "STUB_GH_PUBLISH_PATCH_DROP_AFTER_APPLY_CODE" to "503",
                    "STUB_GH_ASSET_BYTES_OVERRIDE_DIR" to overrideDir.absolutePath,
                    "STUB_GH_BEFORE_DOWNLOAD_SCRIPT" to corruptApkAndOmitRecheckAssetsHook.absolutePath,
                    "STUB_GH_AFTER_ASSETS_LIST_SCRIPT" to flipPerAssetDigestAfterPaginationHook.absolutePath
                )
                if (useJqOnly) {
                    extraEnv["PATH"] = createJqOnlyBinDir(env, "r22_p2_5_a").absolutePath
                }

                val res = runLocalCiRelease(
                    env,
                    ghReleaseState = "missing",
                    "v1.0.0",
                    "--skip-tests",
                    "--allow-debug-sign",
                    "--publish",
                    "--confirm-exclusive-writer",
                    extraEnv = extraEnv
                )

                assertNotEquals("Expected non-zero exit ($mode)", 0, res.exitCode)
                val ghCalls = env.ghLog.readText()
                assertTrue(
                    "Expected paginated /releases/100/assets call ($mode):\n$ghCalls",
                    ghCalls.contains("repos/test/stream/releases/100/assets?per_page=100&page=1")
                )
                val afterAssetsCall = ghCalls.substringAfter("releases/100/assets?per_page=100&page=1", "")
                assertTrue(
                    "Expected post-pagination GET /releases/100 re-check ($mode):\n$ghCalls",
                    afterAssetsCall.contains("repos/test/stream/releases/100")
                )
                val patchPayloads = File("${env.ghLog.absolutePath}.patch_payloads.jsonl").readLines().filter { it.isNotBlank() }
                assertEquals("ZERO unguarded PATCH {\"draft\":true} allowed ($mode)", listOf("{\"draft\":false}"), patchPayloads)
                assertFalse("MUST NEVER send DELETE ($mode)", ghCalls.contains("api -X DELETE"))
                assertTrue(
                    "CRITICAL P2-5 A ($mode): Flipped per-asset statuses (apk=NEED_DOWNLOAD,sha=VERIFIED vs apk=VERIFIED,sha=NEED_DOWNLOAD) MUST classify strictly as [UNKNOWN] with post_pagination_state_changed:\n${res.output}",
                    res.output.contains("[UNKNOWN]") &&
                        res.output.contains("post_pagination_state_changed") &&
                        res.output.contains("apk=NEED_DOWNLOAD, sha=VERIFIED") &&
                        res.output.contains("apk=VERIFIED, sha=NEED_DOWNLOAD") &&
                        res.output.contains("gh api --hostname github.com repos/test/stream/releases/100")
                )
                assertFalse(
                    "CRITICAL P2-5 A ($mode): MUST NOT classify contradicted per-asset state as PUBLIC_INCOMPLETE:\n${res.output}",
                    res.output.contains("PUBLIC_INCOMPLETE")
                )
                assertFalse(
                    "CRITICAL P2-5 A ($mode): MUST NOT emit retract command (-F draft=true) or DELETE on UNKNOWN:\n${res.output}",
                    res.output.contains("-F draft=true") || res.output.contains("-X DELETE")
                )
            }

            // Subcase B (Control): Post-pagination GET /releases/100 returns assets AGREEING on per-asset
            // statuses (both paged & post have verdict=NEED_DOWNLOAD, apk=NEED_DOWNLOAD, sha=VERIFIED) ->
            // PUBLIC_INCOMPLETE stands cleanly!
            run {
                val env = createIsolatedRepo()
                val releaseStateFile = File(env.repoDir.parentFile, "r22_p2_5_b_${mode}_state.txt").apply { writeText("missing\n") }
                val metaFile = File(env.repoDir.parentFile, "r22_p2_5_b_${mode}_meta.txt").apply { writeText("REL_100|100|true\n") }
                val assetsStateFile = File(env.repoDir.parentFile, "r22_p2_5_b_${mode}_assets.txt")
                val overrideDir = tempFolder.newFolder("r22_p2_5_b_bytes_${mode}_${System.nanoTime()}")

                val stripApkDigestOnPatchHook = File(env.binDir, "r22_p2_5_b_on_patch_${mode}.sh").apply {
                    writeText(
                        """
                        #!/usr/bin/env bash
                        set -euo pipefail
                        if [[ "${'$'}{3:-false}" == "false" ]]; then
                          awk -F'|' 'BEGIN{OFS="|"} ${'$'}2 == "501" {${'$'}5 = ""} {print}' "${'$'}2" > "${'$'}2.tmp"
                          mv "${'$'}2.tmp" "${'$'}2"
                        fi
                        """.trimIndent()
                    )
                    setExecutable(true)
                }

                val corruptApkAndOmitRecheckAssetsHook = File(env.binDir, "r22_p2_5_b_before_dl_${mode}.sh").apply {
                    writeText(
                        """
                        #!/usr/bin/env bash
                        set -euo pipefail
                        if [[ "${'$'}1" == "501" ]] && grep -q 'api -X PATCH' "${env.ghLog.absolutePath}" 2>/dev/null; then
                          printf 'CORRUPTED_APK_BYTES_CONSISTENT_CONTROL\n' > "${overrideDir.absolutePath}/501"
                          printf 'true\n' > "${env.ghLog.absolutePath}.omit_public_get_assets_override"
                        fi
                        """.trimIndent()
                    )
                    setExecutable(true)
                }

                val keepMatchingPerAssetDigestAfterPaginationHook = File(env.binDir, "r22_p2_5_b_after_pages_${mode}.sh").apply {
                    writeText(
                        """
                        #!/usr/bin/env bash
                        set -euo pipefail
                        # Post-pagination GET /releases/100 includes assets with SAME per-asset status (apk=NEED_DOWNLOAD, sha=VERIFIED)
                        printf 'false\n' > "${env.ghLog.absolutePath}.omit_public_get_assets_override"
                        """.trimIndent()
                    )
                    setExecutable(true)
                }

                val extraEnv = mutableMapOf(
                    "STUB_GH_RELEASE_STATE_FILE" to releaseStateFile.absolutePath,
                    "STUB_GH_RELEASE_META_FILE" to metaFile.absolutePath,
                    "STUB_GH_ASSETS_STATE_FILE" to assetsStateFile.absolutePath,
                    "STUB_GH_ON_PATCH_SCRIPT" to stripApkDigestOnPatchHook.absolutePath,
                    "STUB_GH_PUBLISH_PATCH_DROP_AFTER_APPLY_CODE" to "503",
                    "STUB_GH_ASSET_BYTES_OVERRIDE_DIR" to overrideDir.absolutePath,
                    "STUB_GH_BEFORE_DOWNLOAD_SCRIPT" to corruptApkAndOmitRecheckAssetsHook.absolutePath,
                    "STUB_GH_AFTER_ASSETS_LIST_SCRIPT" to keepMatchingPerAssetDigestAfterPaginationHook.absolutePath
                )
                if (useJqOnly) {
                    extraEnv["PATH"] = createJqOnlyBinDir(env, "r22_p2_5_b").absolutePath
                }

                val res = runLocalCiRelease(
                    env,
                    ghReleaseState = "missing",
                    "v1.0.0",
                    "--skip-tests",
                    "--allow-debug-sign",
                    "--publish",
                    "--confirm-exclusive-writer",
                    extraEnv = extraEnv
                )

                assertNotEquals("Expected non-zero exit ($mode)", 0, res.exitCode)
                assertTrue(
                    "Control P2-5 B ($mode): Matching per-asset statuses post-pagination MUST confirm PUBLIC_INCOMPLETE:\n${res.output}",
                    res.output.contains("PUBLIC_INCOMPLETE") && res.output.contains("-F draft=true")
                )
                assertFalse("Control P2-5 B ($mode): MUST NOT fail with post_pagination_state_changed:\n${res.output}", res.output.contains("post_pagination_state_changed"))
            }
        }
    }

    @Test
    fun `release second post-download draft GraphQL hidden node falls back to bound-ID REST inheriting verified downloads in both python3 and jq modes`() {
        // Exact Codex Round 21 Finding #4 P2-6 Repro in BOTH python3 AND jq-only PATH:
        // 1st draft GraphQL returns visible node with missing digests on both assets -> both by-ID
        // downloads (501 & 502) succeed (apk_dl_done=true, sha_dl_done=true) ->
        // 2nd post-download draft GraphQL returns valid `repository.ref`, `node: null`, and
        // `errors: [{"type":"NOT_FOUND","path":["node"]}]` (tested with BOTH gh exit 1 AND exit 0) ->
        // MUST invoke bound-ID REST fallback inheriting BOTH verified downloads, re-check tag, and exit 0!
        val strictNodeNotFoundErrors =
            """[{"type":"NOT_FOUND","path":["node"],"message":"Could not resolve to a node with the global id of 'REL_100'."}]"""

        for (useJqOnly in listOf(false, true)) {
            val mode = if (useJqOnly) "jq" else "py3"

            // Positive cases: 2nd GraphQL returns DRAFT_NODE_HIDDEN with gh exit 1 AND exit 0
            for (gql2Exit in listOf("1", "0")) {
                val env = createIsolatedRepo()
                val releaseStateFile = File(env.repoDir.parentFile, "r22_p2_6_ok_rc${gql2Exit}_${mode}_state.txt").apply { writeText("missing\n") }
                val metaFile = File(env.repoDir.parentFile, "r22_p2_6_ok_rc${gql2Exit}_${mode}_meta.txt").apply { writeText("REL_100|100|true\n") }
                val assetsStateFile = File(env.repoDir.parentFile, "r22_p2_6_ok_rc${gql2Exit}_${mode}_assets.txt")
                val gqlCountFile = File(env.repoDir.parentFile, "r22_p2_6_ok_rc${gql2Exit}_${mode}_gql_cnt.txt")

                val twoStepGraphqlHook = File(env.binDir, "r22_p2_6_ok_rc${gql2Exit}_gql_${mode}.sh").apply {
                    writeText(
                        """
                        #!/usr/bin/env bash
                        set -euo pipefail
                        cnt=0
                        if [[ -f "${gqlCountFile.absolutePath}" ]]; then
                          cnt="$(cat "${gqlCountFile.absolutePath}")"
                        fi
                        cnt=$((cnt + 1))
                        echo "${'$'}cnt" > "${gqlCountFile.absolutePath}"
                        if [[ "${'$'}cnt" -eq 1 ]]; then
                          # 1st GraphQL: visible draft node, but omit asset digests -> triggers both by-ID downloads!
                          printf 'true\n' > "${env.ghLog.absolutePath}.omit_asset_digest_override"
                        else
                          # 2nd post-download GraphQL: hide draft node with strict NOT_FOUND on ["node"]
                          # while keeping omit_asset_digest_override=true so bound-ID REST fallback MUST inherit
                          # apk_dl_done=true & sha_dl_done=true!
                          printf 'true\n' > "${env.ghLog.absolutePath}.graphql_draft_node_null_override"
                          printf '%s\n' '${strictNodeNotFoundErrors}' > "${env.ghLog.absolutePath}.graphql_draft_errors_json_override"
                          printf '%s\n' '${gql2Exit}' > "${env.ghLog.absolutePath}.graphql_draft_exit_code_override"
                        fi
                        """.trimIndent()
                    )
                    setExecutable(true)
                }

                val extraEnv = mutableMapOf(
                    "STUB_GH_RELEASE_STATE_FILE" to releaseStateFile.absolutePath,
                    "STUB_GH_RELEASE_META_FILE" to metaFile.absolutePath,
                    "STUB_GH_ASSETS_STATE_FILE" to assetsStateFile.absolutePath,
                    "STUB_GH_ON_GRAPHQL_SCRIPT" to twoStepGraphqlHook.absolutePath,
                    "STUB_GH_GRAPHQL_DRAFT_STDERR" to "gh: Could not resolve to a node with the global id of 'REL_100'."
                )
                if (useJqOnly) {
                    extraEnv["PATH"] = createJqOnlyBinDir(env, "r22_p2_6_ok_rc${gql2Exit}").absolutePath
                }

                val res = runLocalCiRelease(
                    env,
                    ghReleaseState = "missing",
                    "v1.0.0",
                    "--skip-tests",
                    "--allow-debug-sign",
                    extraEnv = extraEnv
                )

                assertEquals(
                    "CRITICAL P2-6 ($mode, gql2Exit=$gql2Exit): 2nd post-download GraphQL DRAFT_NODE_HIDDEN MUST fall back to bound-ID REST inheriting both verified downloads and exit 0:\n${res.output}",
                    0,
                    res.exitCode
                )
                val ghLines = env.ghLog.readLines()
                val gqlIndices = ghLines.mapIndexedNotNull { idx, line -> if (line.contains("api graphql")) idx else null }
                assertEquals("Expected exactly 2 GraphQL checks ($mode, gql2Exit=$gql2Exit):\n${ghLines.joinToString("\n")}", 2, gqlIndices.size)
                val betweenGqlLines = ghLines.subList(gqlIndices[0] + 1, gqlIndices[1]).joinToString("\n")
                assertTrue(
                    "Expected by-ID downloads for BOTH APK (501) and SHA (502) between 1st and 2nd GraphQL ($mode):\n$betweenGqlLines",
                    betweenGqlLines.contains("releases/assets/501") && betweenGqlLines.contains("releases/assets/502")
                )
                val afterSecondGql = ghLines.subList(gqlIndices[1] + 1, ghLines.size).joinToString("\n")
                assertTrue(
                    "CRITICAL P2-6 ($mode, gql2Exit=$gql2Exit): Expected bound-ID REST fallback GET /releases/100 AFTER 2nd GraphQL:\n$afterSecondGql",
                    afterSecondGql.contains("repos/test/stream/releases/100")
                )
                assertTrue(
                    "Expected verified draft summary ($mode, gql2Exit=$gql2Exit):\n${res.output}",
                    res.output.contains("已完成私有草稿 Release 核验") && res.output.contains("draft=true")
                )
                val ghCalls = env.ghLog.readText()
                assertFalse("MUST NEVER send PATCH or DELETE ($mode)", ghCalls.contains("api -X PATCH") || ghCalls.contains("api -X DELETE"))
            }

            // Negative controls on 2nd post-download GraphQL check: ALL MUST exit non-zero and NEVER report draft verified!
            data class SecondGqlNegativeCase(
                val label: String,
                val errorsJson: String,
                val gql2Exit: String,
                val deleteRefOnSecondGql: Boolean = false,
                val mutateDraftPublishedOnSecondGql: Boolean = false
            )

            val negativeCases = listOf(
                SecondGqlNegativeCase(
                    label = "second_gql_forbidden_on_node",
                    errorsJson = """[{"type":"FORBIDDEN","path":["node"],"message":"Resource not accessible"}]""",
                    gql2Exit = "1"
                ),
                SecondGqlNegativeCase(
                    label = "second_gql_ref_deleted",
                    errorsJson = strictNodeNotFoundErrors,
                    gql2Exit = "1",
                    deleteRefOnSecondGql = true
                ),
                SecondGqlNegativeCase(
                    label = "second_gql_hidden_but_rest_published",
                    errorsJson = strictNodeNotFoundErrors,
                    gql2Exit = "1",
                    mutateDraftPublishedOnSecondGql = true
                )
            )

            for (neg in negativeCases) {
                val env = createIsolatedRepo()
                val releaseStateFile = File(env.repoDir.parentFile, "r22_p2_6_neg_${neg.label}_${mode}_state.txt").apply { writeText("missing\n") }
                val metaFile = File(env.repoDir.parentFile, "r22_p2_6_neg_${neg.label}_${mode}_meta.txt").apply { writeText("REL_100|100|true\n") }
                val assetsStateFile = File(env.repoDir.parentFile, "r22_p2_6_neg_${neg.label}_${mode}_assets.txt")
                val gqlCountFile = File(env.repoDir.parentFile, "r22_p2_6_neg_${neg.label}_${mode}_gql_cnt.txt")

                val extraAction = buildString {
                    if (neg.deleteRefOnSecondGql) {
                        appendLine("""git --git-dir="${env.bareOriginDir.absolutePath}" update-ref -d refs/tags/v1.0.0""")
                    }
                    if (neg.mutateDraftPublishedOnSecondGql) {
                        appendLine("""printf 'REL_100|100|false\n' > "${metaFile.absolutePath}"""")
                    }
                }

                val twoStepNegHook = File(env.binDir, "r22_p2_6_neg_${neg.label}_gql_${mode}.sh").apply {
                    writeText(
                        """
                        #!/usr/bin/env bash
                        set -euo pipefail
                        cnt=0
                        if [[ -f "${gqlCountFile.absolutePath}" ]]; then
                          cnt="$(cat "${gqlCountFile.absolutePath}")"
                        fi
                        cnt=$((cnt + 1))
                        echo "${'$'}cnt" > "${gqlCountFile.absolutePath}"
                        if [[ "${'$'}cnt" -eq 1 ]]; then
                          printf 'true\n' > "${env.ghLog.absolutePath}.omit_asset_digest_override"
                        else
                          printf 'true\n' > "${env.ghLog.absolutePath}.graphql_draft_node_null_override"
                          printf '%s\n' '${neg.errorsJson}' > "${env.ghLog.absolutePath}.graphql_draft_errors_json_override"
                          printf '%s\n' '${neg.gql2Exit}' > "${env.ghLog.absolutePath}.graphql_draft_exit_code_override"
                          $extraAction
                        fi
                        """.trimIndent()
                    )
                    setExecutable(true)
                }

                val extraEnv = mutableMapOf(
                    "STUB_GH_RELEASE_STATE_FILE" to releaseStateFile.absolutePath,
                    "STUB_GH_RELEASE_META_FILE" to metaFile.absolutePath,
                    "STUB_GH_ASSETS_STATE_FILE" to assetsStateFile.absolutePath,
                    "STUB_GH_ON_GRAPHQL_SCRIPT" to twoStepNegHook.absolutePath
                )
                if (useJqOnly) {
                    extraEnv["PATH"] = createJqOnlyBinDir(env, "r22_p2_6_neg_${neg.label}").absolutePath
                }

                val res = runLocalCiRelease(
                    env,
                    ghReleaseState = "missing",
                    "v1.0.0",
                    "--skip-tests",
                    "--allow-debug-sign",
                    extraEnv = extraEnv
                )

                assertNotEquals(
                    "CRITICAL P2-6 Negative (${neg.label}, $mode): MUST exit non-zero:\n${res.output}",
                    0,
                    res.exitCode
                )
                assertFalse(
                    "CRITICAL P2-6 Negative (${neg.label}, $mode): MUST NOT claim draft verified:\n${res.output}",
                    res.output.contains("已完成私有草稿 Release 核验") || res.output.contains("Publish release")
                )
                val ghCalls = env.ghLog.readText()
                assertFalse("MUST NEVER send PATCH or DELETE (${neg.label}, $mode)", ghCalls.contains("api -X PATCH") || ghCalls.contains("api -X DELETE"))
            }
        }
    }

    @Test
    fun `release pre-pagination truncated preview VERIFIED observation contradicted by pagination classifies strictly as UNKNOWN in both python3 and jq modes`() {
        // Exact Codex Round 22 Finding #4 P2-5 Repro in BOTH python3 AND jq-only PATH:
        // APK by-ID download returns computed SHA-256 mismatch (CONTENT_MISMATCH) ->
        // recheck initial GET /releases/100 returns >=30 assets truncated preview where APK ALREADY
        // has valid digest (`pre_apk_st=VERIFIED`) and SHA is missing (`pre_sha_st=MISSING`,
        // `meta_verdict=NEED_ASSETS_LIST`) -> paginated `/assets` omits APK digest (`paged_apk_st=NEED_DOWNLOAD`,
        // `paged_sha_st=VERIFIED`) -> post-pagination GET /releases/100 either:
        //   - Subcase A (exact repro): returns truncated preview omitting APK (`post_apk_st=MISSING`,
        //     `post_verdict=NEED_ASSETS_LIST`) -> MUST preserve `pre_apk_st=VERIFIED` contradiction
        //     and classify strictly as `[UNKNOWN]` (`pre_pagination_state_changed`), ZERO retract command!
        //   - Subcase B: returns non-truncated assets matching paged (`post_verdict=NEED_DOWNLOAD`,
        //     `post_apk_st=NEED_DOWNLOAD`, `post_sha_st=VERIFIED`) -> MUST STILL detect `pre_apk_st=VERIFIED`
        //     contradiction and classify strictly as `[UNKNOWN]` (`pre_pagination_state_changed`)!
        //   - Subcase C (control): pre-pagination truncated preview observed `pre_apk_st=NEED_DOWNLOAD`
        //     (consistent with `paged_apk_st=NEED_DOWNLOAD`), post-pagination omits APK (`MISSING`) ->
        //     NO contradiction -> confirms `PUBLIC_INCOMPLETE` with manual retract command!
        for (useJqOnly in listOf(false, true)) {
            val mode = if (useJqOnly) "jq" else "py3"

            // Subcase A (Exact Codex Round 22 repro — post-pagination truncated preview omits APK)
            // and Subcase B (Post-pagination full list agrees with paged, contradicting pre_apk_st=VERIFIED)
            for (postMode in listOf("truncated_missing_apk", "full_matching_paged")) {
                val env = createIsolatedRepo()
                val releaseStateFile = File(env.repoDir.parentFile, "r23_p2_5_${postMode}_${mode}_state.txt").apply { writeText("missing\n") }
                val metaFile = File(env.repoDir.parentFile, "r23_p2_5_${postMode}_${mode}_meta.txt").apply { writeText("REL_100|100|true\n") }
                val assetsStateFile = File(env.repoDir.parentFile, "r23_p2_5_${postMode}_${mode}_assets.txt")
                val origAssetsBackup = File(env.repoDir.parentFile, "r23_p2_5_${postMode}_${mode}_assets_orig.txt")
                val phaseFile = File(env.repoDir.parentFile, "r23_p2_5_${postMode}_${mode}_phase.txt")
                val overrideDir = tempFolder.newFolder("r23_p2_5_${postMode}_bytes_${mode}_${System.nanoTime()}")

                val onPatchHook = File(env.binDir, "r23_p2_5_${postMode}_on_patch_${mode}.sh").apply {
                    writeText(
                        """
                        #!/usr/bin/env bash
                        set -euo pipefail
                        if [[ "${'$'}{3:-false}" == "false" ]]; then
                          cp -f "${'$'}2" "${origAssetsBackup.absolutePath}"
                          # Strip digest ONLY from APK (501) so attempt 1 triggers APK by-ID download
                          awk -F'|' 'BEGIN{OFS="|"} ${'$'}2 == "501" {${'$'}5 = ""} {print}' "${origAssetsBackup.absolutePath}" > "${'$'}2.tmp"
                          mv "${'$'}2.tmp" "${'$'}2"
                        fi
                        """.trimIndent()
                    )
                    setExecutable(true)
                }

                val beforeDownloadHook = File(env.binDir, "r23_p2_5_${postMode}_before_dl_${mode}.sh").apply {
                    writeText(
                        """
                        #!/usr/bin/env bash
                        set -euo pipefail
                        if [[ "${'$'}1" == "501" ]] && grep -q 'api -X PATCH' "${env.ghLog.absolutePath}" 2>/dev/null; then
                          # 1. Corrupt APK download so verify_live_asset_download_by_id returns CONTENT_MISMATCH
                          printf 'CORRUPTED_APK_BYTES_FOR_PRE_PAGINATION_CONFLICT\n' > "${overrideDir.absolutePath}/501"
                          # 2. Prepare recheck pre-pagination GET /releases/100 as >=30-item truncated preview:
                          #    APK (501) WITH valid sha256 digest (pre_apk_st=VERIFIED!) + 29 dummy assets, SHA (502) omitted (pre_sha_st=MISSING)!
                          apk_line="$(awk -F'|' '${'$'}2 == "501" {print}' "${origAssetsBackup.absolutePath}")"
                          {
                            printf '%s\n' "${'$'}apk_line"
                            for i in $(seq -w 1 29); do
                              printf 'dummy-preview-%s.bin|%d|10|2026-12-22T00:05:00Z|\n' "${'$'}i" "$((700 + 10#${'$'}i))"
                            done
                          } > "${'$'}2"
                          printf 'pre_get_ready\n' > "${phaseFile.absolutePath}"
                        fi
                        """.trimIndent()
                    )
                    setExecutable(true)
                }

                val afterDraftGetHook = File(env.binDir, "r23_p2_5_${postMode}_after_get_${mode}.sh").apply {
                    writeText(
                        """
                        #!/usr/bin/env bash
                        set -euo pipefail
                        if [[ -f "${phaseFile.absolutePath}" ]] && [[ "$(cat "${phaseFile.absolutePath}")" == "pre_get_ready" ]]; then
                          # Pre-pagination GET just returned APK=VERIFIED + SHA=MISSING (len=30 -> NEED_ASSETS_LIST).
                          # Now switch assets list for /assets pagination: APK (501) digest stripped (paged_apk_st=NEED_DOWNLOAD),
                          # SHA (502) valid digest (paged_sha_st=VERIFIED), plus 29 dummy assets.
                          apk_no_digest="$(awk -F'|' 'BEGIN{OFS="|"} ${'$'}2 == "501" {${'$'}5 = ""; print}' "${origAssetsBackup.absolutePath}")"
                          sha_valid="$(awk -F'|' '${'$'}2 == "502" {print}' "${origAssetsBackup.absolutePath}")"
                          {
                            printf '%s\n' "${'$'}apk_no_digest"
                            printf '%s\n' "${'$'}sha_valid"
                            for i in $(seq -w 1 29); do
                              printf 'dummy-preview-%s.bin|%d|10|2026-12-22T00:05:00Z|\n' "${'$'}i" "$((700 + 10#${'$'}i))"
                            done
                          } > "${'$'}2"
                          printf 'paged_ready\n' > "${phaseFile.absolutePath}"
                        fi
                        """.trimIndent()
                    )
                    setExecutable(true)
                }

                val postHookBody = if (postMode == "truncated_missing_apk") {
                    """
                    # Post-pagination GET /releases/100 truncated preview omits APK (post_apk_st=MISSING, post_verdict=NEED_ASSETS_LIST)
                    sha_valid="$(awk -F'|' '${'$'}2 == "502" {print}' "${origAssetsBackup.absolutePath}")"
                    {
                      printf '%s\n' "${'$'}sha_valid"
                      for i in $(seq -w 1 29); do
                        printf 'dummy-post-%s.bin|%d|10|2026-12-22T00:05:00Z|\n' "${'$'}i" "$((800 + 10#${'$'}i))"
                      done
                    } > "${'$'}2"
                    """.trimIndent()
                } else {
                    """
                    # Post-pagination GET /releases/100 returns non-truncated 2-asset list agreeing with paged
                    # (post_verdict=NEED_DOWNLOAD, post_apk_st=NEED_DOWNLOAD, post_sha_st=VERIFIED),
                    # contradicting pre_apk_st=VERIFIED!
                    apk_no_digest="$(awk -F'|' 'BEGIN{OFS="|"} ${'$'}2 == "501" {${'$'}5 = ""; print}' "${origAssetsBackup.absolutePath}")"
                    sha_valid="$(awk -F'|' '${'$'}2 == "502" {print}' "${origAssetsBackup.absolutePath}")"
                    {
                      printf '%s\n' "${'$'}apk_no_digest"
                      printf '%s\n' "${'$'}sha_valid"
                    } > "${'$'}2"
                    """.trimIndent()
                }

                val afterAssetsListHook = File(env.binDir, "r23_p2_5_${postMode}_after_pages_${mode}.sh").apply {
                    writeText(
                        """
                        #!/usr/bin/env bash
                        set -euo pipefail
                        $postHookBody
                        """.trimIndent()
                    )
                    setExecutable(true)
                }

                val extraEnv = mutableMapOf(
                    "STUB_GH_RELEASE_STATE_FILE" to releaseStateFile.absolutePath,
                    "STUB_GH_RELEASE_META_FILE" to metaFile.absolutePath,
                    "STUB_GH_ASSETS_STATE_FILE" to assetsStateFile.absolutePath,
                    "STUB_GH_ON_PATCH_SCRIPT" to onPatchHook.absolutePath,
                    "STUB_GH_PUBLISH_PATCH_DROP_AFTER_APPLY_CODE" to "503",
                    "STUB_GH_ASSET_BYTES_OVERRIDE_DIR" to overrideDir.absolutePath,
                    "STUB_GH_BEFORE_DOWNLOAD_SCRIPT" to beforeDownloadHook.absolutePath,
                    "STUB_GH_AFTER_DRAFT_GET_SCRIPT" to afterDraftGetHook.absolutePath,
                    "STUB_GH_AFTER_ASSETS_LIST_SCRIPT" to afterAssetsListHook.absolutePath
                )
                if (useJqOnly) {
                    extraEnv["PATH"] = createJqOnlyBinDir(env, "r23_p2_5_${postMode}").absolutePath
                }

                val res = runLocalCiRelease(
                    env,
                    ghReleaseState = "missing",
                    "v1.0.0",
                    "--skip-tests",
                    "--allow-debug-sign",
                    "--publish",
                    "--confirm-exclusive-writer",
                    extraEnv = extraEnv
                )

                assertNotEquals("Expected non-zero exit ($postMode, $mode)", 0, res.exitCode)
                val ghCalls = env.ghLog.readText()
                assertTrue(
                    "Expected paginated /releases/100/assets call ($postMode, $mode):\n$ghCalls",
                    ghCalls.contains("repos/test/stream/releases/100/assets?per_page=100&page=1")
                )
                val patchPayloads = File("${env.ghLog.absolutePath}.patch_payloads.jsonl").readLines().filter { it.isNotBlank() }
                assertEquals("ZERO unguarded PATCH {\"draft\":true} allowed ($postMode, $mode)", listOf("{\"draft\":false}"), patchPayloads)
                assertFalse("MUST NEVER send DELETE ($postMode, $mode)", ghCalls.contains("api -X DELETE"))
                assertTrue(
                    "CRITICAL P2-5 ($postMode, $mode): Pre-pagination VERIFIED observation contradicted by pagination MUST classify strictly as [UNKNOWN] with pre_pagination_state_changed:\n${res.output}",
                    res.output.contains("[UNKNOWN]") &&
                        res.output.contains("pre_pagination_state_changed") &&
                        res.output.contains("apk=VERIFIED, sha=MISSING") &&
                        res.output.contains("paged: apk=NEED_DOWNLOAD, sha=VERIFIED") &&
                        res.output.contains("gh api --hostname github.com repos/test/stream/releases/100")
                )
                assertFalse(
                    "CRITICAL P2-5 ($postMode, $mode): MUST NOT classify contradicted pre-pagination state as PUBLIC_INCOMPLETE:\n${res.output}",
                    res.output.contains("PUBLIC_INCOMPLETE")
                )
                assertFalse(
                    "CRITICAL P2-5 ($postMode, $mode): MUST NOT emit retract command (-F draft=true) or DELETE on UNKNOWN:\n${res.output}",
                    res.output.contains("-F draft=true") || res.output.contains("-X DELETE")
                )
            }

            // Subcase C (Control): Pre-pagination truncated preview observes APK=NEED_DOWNLOAD (matching paged),
            // SHA=MISSING -> pagination observes APK=NEED_DOWNLOAD, SHA=VERIFIED -> post-pagination truncated
            // preview omits APK (MISSING) -> NO contradiction -> confirms PUBLIC_INCOMPLETE!
            run {
                val env = createIsolatedRepo()
                val releaseStateFile = File(env.repoDir.parentFile, "r23_p2_5_ctrl_${mode}_state.txt").apply { writeText("missing\n") }
                val metaFile = File(env.repoDir.parentFile, "r23_p2_5_ctrl_${mode}_meta.txt").apply { writeText("REL_100|100|true\n") }
                val assetsStateFile = File(env.repoDir.parentFile, "r23_p2_5_ctrl_${mode}_assets.txt")
                val origAssetsBackup = File(env.repoDir.parentFile, "r23_p2_5_ctrl_${mode}_assets_orig.txt")
                val phaseFile = File(env.repoDir.parentFile, "r23_p2_5_ctrl_${mode}_phase.txt")
                val overrideDir = tempFolder.newFolder("r23_p2_5_ctrl_bytes_${mode}_${System.nanoTime()}")

                val onPatchHook = File(env.binDir, "r23_p2_5_ctrl_on_patch_${mode}.sh").apply {
                    writeText(
                        """
                        #!/usr/bin/env bash
                        set -euo pipefail
                        if [[ "${'$'}{3:-false}" == "false" ]]; then
                          cp -f "${'$'}2" "${origAssetsBackup.absolutePath}"
                          awk -F'|' 'BEGIN{OFS="|"} ${'$'}2 == "501" {${'$'}5 = ""} {print}' "${origAssetsBackup.absolutePath}" > "${'$'}2.tmp"
                          mv "${'$'}2.tmp" "${'$'}2"
                        fi
                        """.trimIndent()
                    )
                    setExecutable(true)
                }

                val beforeDownloadHook = File(env.binDir, "r23_p2_5_ctrl_before_dl_${mode}.sh").apply {
                    writeText(
                        """
                        #!/usr/bin/env bash
                        set -euo pipefail
                        if [[ "${'$'}1" == "501" ]] && grep -q 'api -X PATCH' "${env.ghLog.absolutePath}" 2>/dev/null; then
                          printf 'CORRUPTED_APK_BYTES_CONSISTENT_PRE_PAGINATION\n' > "${overrideDir.absolutePath}/501"
                          apk_no_digest="$(awk -F'|' 'BEGIN{OFS="|"} ${'$'}2 == "501" {${'$'}5 = ""; print}' "${origAssetsBackup.absolutePath}")"
                          {
                            printf '%s\n' "${'$'}apk_no_digest"
                            for i in $(seq -w 1 29); do
                              printf 'dummy-preview-%s.bin|%d|10|2026-12-22T00:05:00Z|\n' "${'$'}i" "$((700 + 10#${'$'}i))"
                            done
                          } > "${'$'}2"
                          printf 'pre_get_ready\n' > "${phaseFile.absolutePath}"
                        fi
                        """.trimIndent()
                    )
                    setExecutable(true)
                }

                val afterDraftGetHook = File(env.binDir, "r23_p2_5_ctrl_after_get_${mode}.sh").apply {
                    writeText(
                        """
                        #!/usr/bin/env bash
                        set -euo pipefail
                        if [[ -f "${phaseFile.absolutePath}" ]] && [[ "$(cat "${phaseFile.absolutePath}")" == "pre_get_ready" ]]; then
                          apk_no_digest="$(awk -F'|' 'BEGIN{OFS="|"} ${'$'}2 == "501" {${'$'}5 = ""; print}' "${origAssetsBackup.absolutePath}")"
                          sha_valid="$(awk -F'|' '${'$'}2 == "502" {print}' "${origAssetsBackup.absolutePath}")"
                          {
                            printf '%s\n' "${'$'}apk_no_digest"
                            printf '%s\n' "${'$'}sha_valid"
                            for i in $(seq -w 1 29); do
                              printf 'dummy-preview-%s.bin|%d|10|2026-12-22T00:05:00Z|\n' "${'$'}i" "$((700 + 10#${'$'}i))"
                            done
                          } > "${'$'}2"
                          printf 'paged_ready\n' > "${phaseFile.absolutePath}"
                        fi
                        """.trimIndent()
                    )
                    setExecutable(true)
                }

                val afterAssetsListHook = File(env.binDir, "r23_p2_5_ctrl_after_pages_${mode}.sh").apply {
                    writeText(
                        """
                        #!/usr/bin/env bash
                        set -euo pipefail
                        sha_valid="$(awk -F'|' '${'$'}2 == "502" {print}' "${origAssetsBackup.absolutePath}")"
                        {
                          printf '%s\n' "${'$'}sha_valid"
                          for i in $(seq -w 1 29); do
                            printf 'dummy-post-%s.bin|%d|10|2026-12-22T00:05:00Z|\n' "${'$'}i" "$((800 + 10#${'$'}i))"
                          done
                        } > "${'$'}2"
                        """.trimIndent()
                    )
                    setExecutable(true)
                }

                val extraEnv = mutableMapOf(
                    "STUB_GH_RELEASE_STATE_FILE" to releaseStateFile.absolutePath,
                    "STUB_GH_RELEASE_META_FILE" to metaFile.absolutePath,
                    "STUB_GH_ASSETS_STATE_FILE" to assetsStateFile.absolutePath,
                    "STUB_GH_ON_PATCH_SCRIPT" to onPatchHook.absolutePath,
                    "STUB_GH_PUBLISH_PATCH_DROP_AFTER_APPLY_CODE" to "503",
                    "STUB_GH_ASSET_BYTES_OVERRIDE_DIR" to overrideDir.absolutePath,
                    "STUB_GH_BEFORE_DOWNLOAD_SCRIPT" to beforeDownloadHook.absolutePath,
                    "STUB_GH_AFTER_DRAFT_GET_SCRIPT" to afterDraftGetHook.absolutePath,
                    "STUB_GH_AFTER_ASSETS_LIST_SCRIPT" to afterAssetsListHook.absolutePath
                )
                if (useJqOnly) {
                    extraEnv["PATH"] = createJqOnlyBinDir(env, "r23_p2_5_ctrl").absolutePath
                }

                val res = runLocalCiRelease(
                    env,
                    ghReleaseState = "missing",
                    "v1.0.0",
                    "--skip-tests",
                    "--allow-debug-sign",
                    "--publish",
                    "--confirm-exclusive-writer",
                    extraEnv = extraEnv
                )

                assertNotEquals("Expected non-zero exit (control, $mode)", 0, res.exitCode)
                assertTrue(
                    "Control P2-5 ($mode): Consistent pre-pagination NEED_DOWNLOAD observation MUST confirm PUBLIC_INCOMPLETE:\n${res.output}",
                    res.output.contains("PUBLIC_INCOMPLETE") && res.output.contains("-F draft=true")
                )
                assertFalse("Control P2-5 ($mode): MUST NOT fail with pre_pagination_state_changed:\n${res.output}", res.output.contains("pre_pagination_state_changed"))
            }
        }
    }

    @Test
    fun `release draft REST fallback validates exact expected asset size even after prior downloads in both python3 and jq modes`() {
        // Exact Codex Round 22 Finding #4 P2-6 Repro in BOTH python3 AND jq-only PATH:
        // 1st final draft GraphQL returns visible draft node with correct sizes, omitted digests ->
        // both bound-ID downloads (501 & 502) pass ->
        // 2nd final draft GraphQL hides draft node (`DRAFT_NODE_HIDDEN`) ->
        // REST fallback keeps exact IDs/node_ids/names, omits digest, AND reports a conflicting `size`
        // for APK (501) -> verify_draft_release_rest_json MUST reject size mismatch BEFORE trusting
        // already_dl_ok=true, exit non-zero, and preserve draft (ZERO PATCH, ZERO DELETE)!
        val strictNodeNotFoundErrors =
            """[{"type":"NOT_FOUND","path":["node"],"message":"Could not resolve to a node with the global id of 'REL_100'."}]"""

        for (useJqOnly in listOf(false, true)) {
            val mode = if (useJqOnly) "jq" else "py3"

            // Subcase A (Exact Codex Round 22 repro: conflicting size after both by-ID downloads passed)
            // Subcase B (Conflicting size even when REST fallback restores valid digest -> size MUST be checked BEFORE digest!)
            for (omitDigestInFallback in listOf(true, false)) {
                val label = if (omitDigestInFallback) "omit_digest" else "with_digest"
                val env = createIsolatedRepo()
                val releaseStateFile = File(env.repoDir.parentFile, "r23_p2_6_${label}_${mode}_state.txt").apply { writeText("missing\n") }
                val metaFile = File(env.repoDir.parentFile, "r23_p2_6_${label}_${mode}_meta.txt").apply { writeText("REL_100|100|true\n") }
                val assetsStateFile = File(env.repoDir.parentFile, "r23_p2_6_${label}_${mode}_assets.txt")
                val gqlCountFile = File(env.repoDir.parentFile, "r23_p2_6_${label}_${mode}_gql_cnt.txt")

                val omitOverrideFlag = if (omitDigestInFallback) "true" else "false"
                val twoStepSizeConflictHook = File(env.binDir, "r23_p2_6_${label}_gql_${mode}.sh").apply {
                    writeText(
                        """
                        #!/usr/bin/env bash
                        set -euo pipefail
                        cnt=0
                        if [[ -f "${gqlCountFile.absolutePath}" ]]; then
                          cnt="$(cat "${gqlCountFile.absolutePath}")"
                        fi
                        cnt=$((cnt + 1))
                        echo "${'$'}cnt" > "${gqlCountFile.absolutePath}"
                        if [[ "${'$'}cnt" -eq 1 ]]; then
                          # 1st GraphQL: visible draft node with valid sizes, omitted digests -> triggers both by-ID downloads
                          printf 'true\n' > "${env.ghLog.absolutePath}.omit_asset_digest_override"
                        else
                          # 2nd post-download GraphQL: hide draft node AND mutate APK (501) size to conflicting value
                          # before REST fallback GET /releases/100 runs!
                          printf 'true\n' > "${env.ghLog.absolutePath}.graphql_draft_node_null_override"
                          printf '%s\n' '${strictNodeNotFoundErrors}' > "${env.ghLog.absolutePath}.graphql_draft_errors_json_override"
                          printf '1\n' > "${env.ghLog.absolutePath}.graphql_draft_exit_code_override"
                          printf '%s\n' '${omitOverrideFlag}' > "${env.ghLog.absolutePath}.omit_asset_digest_override"
                          awk -F'|' 'BEGIN{OFS="|"} ${'$'}2 == "501" {${'$'}3 = "999999"} {print}' "${'$'}2" > "${'$'}2.tmp"
                          mv "${'$'}2.tmp" "${'$'}2"
                        fi
                        """.trimIndent()
                    )
                    setExecutable(true)
                }

                val extraEnv = mutableMapOf(
                    "STUB_GH_RELEASE_STATE_FILE" to releaseStateFile.absolutePath,
                    "STUB_GH_RELEASE_META_FILE" to metaFile.absolutePath,
                    "STUB_GH_ASSETS_STATE_FILE" to assetsStateFile.absolutePath,
                    "STUB_GH_ON_GRAPHQL_SCRIPT" to twoStepSizeConflictHook.absolutePath
                )
                if (useJqOnly) {
                    extraEnv["PATH"] = createJqOnlyBinDir(env, "r23_p2_6_${label}").absolutePath
                }

                val res = runLocalCiRelease(
                    env,
                    ghReleaseState = "missing",
                    "v1.0.0",
                    "--skip-tests",
                    "--allow-debug-sign",
                    extraEnv = extraEnv
                )

                assertNotEquals(
                    "CRITICAL P2-6 ($label, $mode): Conflicting APK size in REST fallback MUST fail with non-zero exit:\n${res.output}",
                    0,
                    res.exitCode
                )
                assertTrue(
                    "CRITICAL P2-6 ($label, $mode): Expected size mismatch diagnostic (actual=999999):\n${res.output}",
                    res.output.contains("字节大小不匹配") && res.output.contains("999999")
                )
                assertFalse(
                    "CRITICAL P2-6 ($label, $mode): MUST NOT claim draft verified:\n${res.output}",
                    res.output.contains("已完成私有草稿 Release 核验") || res.output.contains("Publish release")
                )
                val ghCalls = env.ghLog.readText()
                assertTrue(
                    "Expected BOTH by-ID downloads before 2nd GraphQL ($label, $mode):\n$ghCalls",
                    ghCalls.contains("releases/assets/501") && ghCalls.contains("releases/assets/502")
                )
                assertFalse("MUST NEVER send PATCH or DELETE ($label, $mode)", ghCalls.contains("api -X PATCH") || ghCalls.contains("api -X DELETE"))
            }
        }
    }

    @Test
    fun `release first draft GraphQL hidden node with REST fallback omitting digests runs bound-ID downloads rechecks REST and succeeds in both python3 and jq modes`() {
        // Exact Codex Round 22 Finding #4 P2-7 Repro in BOTH python3 AND jq-only PATH:
        // Pre-publish REST had valid digests (so NO prior by-ID download ran) ->
        // 1st final draft GraphQL returns `DRAFT_NODE_HIDDEN` (tested with BOTH gh exit 1 AND exit 0) ->
        // REST fallback GET /releases/100 omits BOTH digests (while identity, draft=true, sizes, tag are valid) ->
        // verify_draft_rest_fallback_after_hidden_node MUST perform bound-ID downloads for 501 & 502
        // (validating non-empty, exact byte size, and SHA-256), re-fetch GET /releases/100, re-verify
        // REST + sizes + live tag, and exit 0 (ZERO PATCH, ZERO DELETE)!
        val strictNodeNotFoundErrors =
            """[{"type":"NOT_FOUND","path":["node"],"message":"Could not resolve to a node with the global id of 'REL_100'."}]"""

        for (useJqOnly in listOf(false, true)) {
            val mode = if (useJqOnly) "jq" else "py3"

            // Positive cases: gh exit 1 AND exit 0 on hidden draft node
            for (gqlExit in listOf("1", "0")) {
                val env = createIsolatedRepo()
                val releaseStateFile = File(env.repoDir.parentFile, "r23_p2_7_ok_rc${gqlExit}_${mode}_state.txt").apply { writeText("missing\n") }
                val metaFile = File(env.repoDir.parentFile, "r23_p2_7_ok_rc${gqlExit}_${mode}_meta.txt").apply { writeText("REL_100|100|true\n") }
                val assetsStateFile = File(env.repoDir.parentFile, "r23_p2_7_ok_rc${gqlExit}_${mode}_assets.txt")

                val hideNodeAndStripFallbackDigestsHook = File(env.binDir, "r23_p2_7_ok_rc${gqlExit}_gql_${mode}.sh").apply {
                    writeText(
                        """
                        #!/usr/bin/env bash
                        set -euo pipefail
                        # Pre-publish REST already passed with valid digests (no prior downloads!).
                        # Now on 1st final draft GraphQL: hide draft node AND strip digests for REST fallback!
                        printf 'true\n' > "${env.ghLog.absolutePath}.omit_asset_digest_override"
                        """.trimIndent()
                    )
                    setExecutable(true)
                }

                val extraEnv = mutableMapOf(
                    "STUB_GH_RELEASE_STATE_FILE" to releaseStateFile.absolutePath,
                    "STUB_GH_RELEASE_META_FILE" to metaFile.absolutePath,
                    "STUB_GH_ASSETS_STATE_FILE" to assetsStateFile.absolutePath,
                    "STUB_GH_ON_GRAPHQL_SCRIPT" to hideNodeAndStripFallbackDigestsHook.absolutePath,
                    "STUB_GH_GRAPHQL_DRAFT_NODE_NULL" to "true",
                    "STUB_GH_GRAPHQL_DRAFT_ERRORS_JSON" to strictNodeNotFoundErrors,
                    "STUB_GH_GRAPHQL_DRAFT_EXIT_CODE" to gqlExit,
                    "STUB_GH_GRAPHQL_DRAFT_STDERR" to "gh: Could not resolve to a node with the global id of 'REL_100'."
                )
                if (useJqOnly) {
                    extraEnv["PATH"] = createJqOnlyBinDir(env, "r23_p2_7_ok_rc${gqlExit}").absolutePath
                }

                val res = runLocalCiRelease(
                    env,
                    ghReleaseState = "missing",
                    "v1.0.0",
                    "--skip-tests",
                    "--allow-debug-sign",
                    extraEnv = extraEnv
                )

                assertEquals(
                    "CRITICAL P2-7 ($mode, gqlExit=$gqlExit): Hidden draft node + REST fallback omitting digests MUST perform bound-ID downloads, recheck REST + tag, and exit 0:\n${res.output}",
                    0,
                    res.exitCode
                )
                val ghLines = env.ghLog.readLines()
                val gqlIdx = ghLines.indexOfFirst { it.contains("api graphql") }
                assertTrue("Expected GraphQL call ($mode, gqlExit=$gqlExit):\n${ghLines.joinToString("\n")}", gqlIdx >= 0)
                val beforeGql = ghLines.subList(0, gqlIdx).joinToString("\n")
                assertFalse(
                    "Pre-publish REST had valid digests, so ZERO by-ID downloads should run before GraphQL ($mode):\n$beforeGql",
                    beforeGql.contains("releases/assets/501") || beforeGql.contains("releases/assets/502")
                )
                val afterGqlLines = ghLines.subList(gqlIdx + 1, ghLines.size)
                val firstFallbackGetIdx = afterGqlLines.indexOfFirst { it.contains("repos/test/stream/releases/100") }
                val dl501Idx = afterGqlLines.indexOfFirst { it.contains("releases/assets/501") }
                val dl502Idx = afterGqlLines.indexOfFirst { it.contains("releases/assets/502") }
                val secondFallbackGetIdx = afterGqlLines.indexOfLast { it.contains("repos/test/stream/releases/100") }
                assertTrue(
                    "CRITICAL P2-7 ($mode, gqlExit=$gqlExit): Expected sequence GET /releases/100 -> download 501 & 502 -> recheck GET /releases/100:\n${afterGqlLines.joinToString("\n")}",
                    firstFallbackGetIdx >= 0 &&
                        dl501Idx > firstFallbackGetIdx &&
                        dl502Idx > firstFallbackGetIdx &&
                        secondFallbackGetIdx > dl501Idx &&
                        secondFallbackGetIdx > dl502Idx
                )
                assertTrue(
                    "Expected verified draft summary ($mode, gqlExit=$gqlExit):\n${res.output}",
                    res.output.contains("已完成私有草稿 Release 核验") && res.output.contains("draft=true")
                )
                val ghCalls = env.ghLog.readText()
                assertFalse("MUST NEVER send PATCH or DELETE ($mode)", ghCalls.contains("api -X PATCH") || ghCalls.contains("api -X DELETE"))
            }

            // Negative controls on P2-7 REST fallback download + recheck:
            // (1) Downloaded APK has wrong byte size -> rejected!
            // (2) Downloads pass, but post-download REST recheck returns conflicting APK size -> rejected!
            for (negKind in listOf("bad_download_size", "post_dl_rest_size_conflict")) {
                val env = createIsolatedRepo()
                val releaseStateFile = File(env.repoDir.parentFile, "r23_p2_7_neg_${negKind}_${mode}_state.txt").apply { writeText("missing\n") }
                val metaFile = File(env.repoDir.parentFile, "r23_p2_7_neg_${negKind}_${mode}_meta.txt").apply { writeText("REL_100|100|true\n") }
                val assetsStateFile = File(env.repoDir.parentFile, "r23_p2_7_neg_${negKind}_${mode}_assets.txt")
                val overrideDir = tempFolder.newFolder("r23_p2_7_neg_${negKind}_bytes_${mode}_${System.nanoTime()}")

                val gqlHook = File(env.binDir, "r23_p2_7_neg_${negKind}_gql_${mode}.sh").apply {
                    writeText(
                        """
                        #!/usr/bin/env bash
                        set -euo pipefail
                        printf 'true\n' > "${env.ghLog.absolutePath}.omit_asset_digest_override"
                        """.trimIndent()
                    )
                    setExecutable(true)
                }

                val beforeDlHook = File(env.binDir, "r23_p2_7_neg_${negKind}_before_dl_${mode}.sh").apply {
                    writeText(
                        if (negKind == "bad_download_size") {
                            """
                            #!/usr/bin/env bash
                            set -euo pipefail
                            if [[ "${'$'}1" == "501" ]]; then
                              printf 'TINY_WRONG_SIZE' > "${overrideDir.absolutePath}/501"
                            fi
                            """.trimIndent()
                        } else {
                            """
                            #!/usr/bin/env bash
                            set -euo pipefail
                            if [[ "${'$'}1" == "502" ]]; then
                              # After 501 passed and during 502 download, mutate APK (501) size so post-download
                              # REST recheck catches conflicting size!
                              awk -F'|' 'BEGIN{OFS="|"} ${'$'}2 == "501" {${'$'}3 = "888888"} {print}' "${'$'}2" > "${'$'}2.tmp"
                              mv "${'$'}2.tmp" "${'$'}2"
                            fi
                            """.trimIndent()
                        }
                    )
                    setExecutable(true)
                }

                val extraEnv = mutableMapOf(
                    "STUB_GH_RELEASE_STATE_FILE" to releaseStateFile.absolutePath,
                    "STUB_GH_RELEASE_META_FILE" to metaFile.absolutePath,
                    "STUB_GH_ASSETS_STATE_FILE" to assetsStateFile.absolutePath,
                    "STUB_GH_ON_GRAPHQL_SCRIPT" to gqlHook.absolutePath,
                    "STUB_GH_GRAPHQL_DRAFT_NODE_NULL" to "true",
                    "STUB_GH_GRAPHQL_DRAFT_ERRORS_JSON" to strictNodeNotFoundErrors,
                    "STUB_GH_GRAPHQL_DRAFT_EXIT_CODE" to "1",
                    "STUB_GH_ASSET_BYTES_OVERRIDE_DIR" to overrideDir.absolutePath,
                    "STUB_GH_BEFORE_DOWNLOAD_SCRIPT" to beforeDlHook.absolutePath
                )
                if (useJqOnly) {
                    extraEnv["PATH"] = createJqOnlyBinDir(env, "r23_p2_7_neg_${negKind}").absolutePath
                }

                val res = runLocalCiRelease(
                    env,
                    ghReleaseState = "missing",
                    "v1.0.0",
                    "--skip-tests",
                    "--allow-debug-sign",
                    extraEnv = extraEnv
                )

                assertNotEquals(
                    "CRITICAL P2-7 Negative ($negKind, $mode): MUST fail with non-zero exit:\n${res.output}",
                    0,
                    res.exitCode
                )
                assertTrue(
                    "CRITICAL P2-7 Negative ($negKind, $mode): Expected byte-size mismatch diagnostic:\n${res.output}",
                    res.output.contains("字节大小")
                )
                assertFalse(
                    "CRITICAL P2-7 Negative ($negKind, $mode): MUST NOT claim draft verified:\n${res.output}",
                    res.output.contains("已完成私有草稿 Release 核验") || res.output.contains("Publish release")
                )
                val ghCalls = env.ghLog.readText()
                assertFalse("MUST NEVER send PATCH or DELETE ($negKind, $mode)", ghCalls.contains("api -X PATCH") || ghCalls.contains("api -X DELETE"))
            }
        }
    }

    @Test
    fun `release draft REST fallback handles staggered missing asset digests across rounds and rejects explicit mismatches in both python3 and jq modes`() {
        // Exact Codex Round 23 Finding #4 P2-5 Repro in BOTH python3 AND jq-only PATH:
        // After GraphQL DRAFT_NODE_HIDDEN, verify_draft_rest_fallback_after_hidden_node fetches REST GET /releases/100:
        //   - REST response #1 omits `digest` on APK (501) ONLY while `.sha256` (502) has valid digest ->
        //     downloads & verifies 501 by ID (`fb_apk_dl_ok="true"`), then re-fetches REST GET /releases/100;
        //   - REST response #2 restores APK's `digest` while `.sha256` (502) omits `digest` for the first time
        //     (with stable IDs, node_ids, sizes, and tag) -> MUST download & verify 502 by ID (`fb_sha_dl_ok="true"`),
        //     then re-fetch REST GET /releases/100 (#3) to verify both assets & live tag and exit 0!
        // Negative controls: response #2 has wrong `.sha256` size OR wrong `.sha256` digest -> MUST fail
        // immediately (exit 1, ZERO download of 502, draft preserved, ZERO PATCH/DELETE)!
        val strictNodeNotFoundErrors =
            """[{"type":"NOT_FOUND","path":["node"],"message":"Could not resolve to a node with the global id of 'REL_100'."}]"""

        for (useJqOnly in listOf(false, true)) {
            val mode = if (useJqOnly) "jq" else "py3"

            // Positive case: staggered missing digest (response #1 omits APK only -> response #2 omits .sha256 only -> response #3 verifies both)
            run {
                val env = createIsolatedRepo()
                val releaseStateFile = File(env.repoDir.parentFile, "r24_p2_5_ok_${mode}_state.txt").apply { writeText("missing\n") }
                val metaFile = File(env.repoDir.parentFile, "r24_p2_5_ok_${mode}_meta.txt").apply { writeText("REL_100|100|true\n") }
                val assetsStateFile = File(env.repoDir.parentFile, "r24_p2_5_ok_${mode}_assets.txt")
                val origBackup = File(env.repoDir.parentFile, "r24_p2_5_ok_${mode}_orig.txt")
                val fbGetCountFile = File(env.repoDir.parentFile, "r24_p2_5_ok_${mode}_fb_cnt.txt")

                val staggeredFallbackGetHook = File(env.binDir, "r24_p2_5_ok_get_${mode}.sh").apply {
                    writeText(
                        """
                        #!/usr/bin/env bash
                        set -euo pipefail
                        if ! grep -q 'api graphql' "${env.ghLog.absolutePath}" 2>/dev/null; then
                          # Pre-publish REST GET: keep both digests intact (0 downloads before GraphQL)
                          exit 0
                        fi
                        cnt=0
                        if [[ -f "${fbGetCountFile.absolutePath}" ]]; then
                          cnt="$(cat "${fbGetCountFile.absolutePath}")"
                        fi
                        cnt=$((cnt + 1))
                        echo "${'$'}cnt" > "${fbGetCountFile.absolutePath}"
                        if [[ "${'$'}cnt" -eq 1 ]]; then
                          cp -f "${'$'}2" "${origBackup.absolutePath}"
                          # Fallback GET #1: omit digest on APK (501) ONLY; .sha256 (502) keeps valid digest
                          awk -F'|' 'BEGIN{OFS="|"} ${'$'}2 == "501" {${'$'}5 = ""} {print}' "${origBackup.absolutePath}" > "${'$'}2.tmp"
                          mv "${'$'}2.tmp" "${'$'}2"
                        elif [[ "${'$'}cnt" -eq 2 ]]; then
                          # Fallback GET #2: restore APK (501) digest; omit digest on .sha256 (502) for the first time
                          awk -F'|' 'BEGIN{OFS="|"} ${'$'}2 == "502" {${'$'}5 = ""} {print}' "${origBackup.absolutePath}" > "${'$'}2.tmp"
                          mv "${'$'}2.tmp" "${'$'}2"
                        else
                          # Fallback GET #3: restore both digests (stable IDs, node_ids, sizes, tag)
                          cp -f "${origBackup.absolutePath}" "${'$'}2"
                        fi
                        """.trimIndent()
                    )
                    setExecutable(true)
                }

                val extraEnv = mutableMapOf(
                    "STUB_GH_RELEASE_STATE_FILE" to releaseStateFile.absolutePath,
                    "STUB_GH_RELEASE_META_FILE" to metaFile.absolutePath,
                    "STUB_GH_ASSETS_STATE_FILE" to assetsStateFile.absolutePath,
                    "STUB_GH_ON_DRAFT_GET_SCRIPT" to staggeredFallbackGetHook.absolutePath,
                    "STUB_GH_GRAPHQL_DRAFT_NODE_NULL" to "true",
                    "STUB_GH_GRAPHQL_DRAFT_ERRORS_JSON" to strictNodeNotFoundErrors,
                    "STUB_GH_GRAPHQL_DRAFT_EXIT_CODE" to "1"
                )
                if (useJqOnly) {
                    extraEnv["PATH"] = createJqOnlyBinDir(env, "r24_p2_5_ok").absolutePath
                }

                val res = runLocalCiRelease(
                    env,
                    ghReleaseState = "missing",
                    "v1.0.0",
                    "--skip-tests",
                    "--allow-debug-sign",
                    extraEnv = extraEnv
                )

                assertEquals(
                    "CRITICAL P2-5 ($mode): Staggered missing digests in draft REST fallback MUST download each bound ID once, recheck REST + tag, and exit 0:\n${res.output}",
                    0,
                    res.exitCode
                )
                val ghLines = env.ghLog.readLines()
                val gqlIdx = ghLines.indexOfFirst { it.contains("api graphql") }
                assertTrue("Expected GraphQL call ($mode):\n${ghLines.joinToString("\n")}", gqlIdx >= 0)
                val beforeGql = ghLines.subList(0, gqlIdx).joinToString("\n")
                assertFalse(
                    "Pre-publish REST had valid digests, so ZERO downloads should precede GraphQL ($mode):\n$beforeGql",
                    beforeGql.contains("releases/assets/501") || beforeGql.contains("releases/assets/502")
                )
                val afterGql = ghLines.subList(gqlIdx + 1, ghLines.size)
                val getIndices = afterGql.withIndex()
                    .filter { it.value.contains("repos/test/stream/releases/100") && !it.value.contains("/assets") }
                    .map { it.index }
                val dl501Indices = afterGql.withIndex().filter { it.value.contains("releases/assets/501") }.map { it.index }
                val dl502Indices = afterGql.withIndex().filter { it.value.contains("releases/assets/502") }.map { it.index }
                assertEquals("Expected exactly 3 fallback REST GETs ($mode):\n${afterGql.joinToString("\n")}", 3, getIndices.size)
                assertEquals("Expected APK (501) downloaded exactly once ($mode):\n${afterGql.joinToString("\n")}", 1, dl501Indices.size)
                assertEquals("Expected .sha256 (502) downloaded exactly once ($mode):\n${afterGql.joinToString("\n")}", 1, dl502Indices.size)
                assertTrue(
                    "Expected strict staggered order GET#1 -> dl501 -> GET#2 -> dl502 -> GET#3 ($mode):\n${afterGql.joinToString("\n")}",
                    getIndices[0] < dl501Indices[0] &&
                        dl501Indices[0] < getIndices[1] &&
                        getIndices[1] < dl502Indices[0] &&
                        dl502Indices[0] < getIndices[2]
                )
                assertTrue(
                    "Expected verified draft summary ($mode):\n${res.output}",
                    res.output.contains("已完成私有草稿 Release 核验") && res.output.contains("draft=true")
                )
                val ghCalls = env.ghLog.readText()
                assertFalse("MUST NEVER send PATCH or DELETE ($mode)", ghCalls.contains("api -X PATCH") || ghCalls.contains("api -X DELETE"))
            }

            // Negative controls: response #2 has wrong .sha256 size OR wrong .sha256 digest -> MUST fail cleanly (draft preserved)
            for (negKind in listOf("wrong_sha_size_on_round2", "wrong_sha_digest_on_round2")) {
                val env = createIsolatedRepo()
                val releaseStateFile = File(env.repoDir.parentFile, "r24_p2_5_neg_${negKind}_${mode}_state.txt").apply { writeText("missing\n") }
                val metaFile = File(env.repoDir.parentFile, "r24_p2_5_neg_${negKind}_${mode}_meta.txt").apply { writeText("REL_100|100|true\n") }
                val assetsStateFile = File(env.repoDir.parentFile, "r24_p2_5_neg_${negKind}_${mode}_assets.txt")
                val origBackup = File(env.repoDir.parentFile, "r24_p2_5_neg_${negKind}_${mode}_orig.txt")
                val fbGetCountFile = File(env.repoDir.parentFile, "r24_p2_5_neg_${negKind}_${mode}_fb_cnt.txt")

                val round2Mutation = if (negKind == "wrong_sha_size_on_round2") {
                    """awk -F'|' 'BEGIN{OFS="|"} ${'$'}2 == "502" {${'$'}3 = "777777"; ${'$'}5 = ""} {print}' "${origBackup.absolutePath}" > "${'$'}2.tmp""""
                } else {
                    """awk -F'|' 'BEGIN{OFS="|"} ${'$'}2 == "502" {${'$'}5 = "ffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff"} {print}' "${origBackup.absolutePath}" > "${'$'}2.tmp""""
                }

                val negFallbackGetHook = File(env.binDir, "r24_p2_5_neg_${negKind}_get_${mode}.sh").apply {
                    writeText(
                        """
                        #!/usr/bin/env bash
                        set -euo pipefail
                        if ! grep -q 'api graphql' "${env.ghLog.absolutePath}" 2>/dev/null; then
                          exit 0
                        fi
                        cnt=0
                        if [[ -f "${fbGetCountFile.absolutePath}" ]]; then
                          cnt="$(cat "${fbGetCountFile.absolutePath}")"
                        fi
                        cnt=$((cnt + 1))
                        echo "${'$'}cnt" > "${fbGetCountFile.absolutePath}"
                        if [[ "${'$'}cnt" -eq 1 ]]; then
                          cp -f "${'$'}2" "${origBackup.absolutePath}"
                          awk -F'|' 'BEGIN{OFS="|"} ${'$'}2 == "501" {${'$'}5 = ""} {print}' "${origBackup.absolutePath}" > "${'$'}2.tmp"
                          mv "${'$'}2.tmp" "${'$'}2"
                        else
                          $round2Mutation
                          mv "${'$'}2.tmp" "${'$'}2"
                        fi
                        """.trimIndent()
                    )
                    setExecutable(true)
                }

                val extraEnv = mutableMapOf(
                    "STUB_GH_RELEASE_STATE_FILE" to releaseStateFile.absolutePath,
                    "STUB_GH_RELEASE_META_FILE" to metaFile.absolutePath,
                    "STUB_GH_ASSETS_STATE_FILE" to assetsStateFile.absolutePath,
                    "STUB_GH_ON_DRAFT_GET_SCRIPT" to negFallbackGetHook.absolutePath,
                    "STUB_GH_GRAPHQL_DRAFT_NODE_NULL" to "true",
                    "STUB_GH_GRAPHQL_DRAFT_ERRORS_JSON" to strictNodeNotFoundErrors,
                    "STUB_GH_GRAPHQL_DRAFT_EXIT_CODE" to "1"
                )
                if (useJqOnly) {
                    extraEnv["PATH"] = createJqOnlyBinDir(env, "r24_p2_5_neg_${negKind}").absolutePath
                }

                val res = runLocalCiRelease(
                    env,
                    ghReleaseState = "missing",
                    "v1.0.0",
                    "--skip-tests",
                    "--allow-debug-sign",
                    extraEnv = extraEnv
                )

                assertNotEquals(
                    "CRITICAL P2-5 Negative ($negKind, $mode): Explicit mismatch on round 2 MUST fail with non-zero exit:\n${res.output}",
                    0,
                    res.exitCode
                )
                if (negKind == "wrong_sha_size_on_round2") {
                    assertTrue(
                        "Expected byte-size mismatch diagnostic ($negKind, $mode):\n${res.output}",
                        res.output.contains("字节大小不匹配") && res.output.contains("777777")
                    )
                } else {
                    assertTrue(
                        "Expected sha256 digest mismatch diagnostic ($negKind, $mode):\n${res.output}",
                        res.output.contains("digest") && res.output.contains("不一致")
                    )
                }
                assertFalse(
                    "Negative ($negKind, $mode) MUST NOT claim draft verified:\n${res.output}",
                    res.output.contains("已完成私有草稿 Release 核验") || res.output.contains("Publish release")
                )
                val ghCalls = env.ghLog.readText()
                assertTrue("Expected APK (501) download on round 1 ($negKind, $mode):\n$ghCalls", ghCalls.contains("releases/assets/501"))
                assertFalse("MUST NOT download .sha256 (502) after explicit round-2 mismatch ($negKind, $mode):\n$ghCalls", ghCalls.contains("releases/assets/502"))
                assertFalse("MUST NEVER send PATCH or DELETE ($negKind, $mode)", ghCalls.contains("api -X PATCH") || ghCalls.contains("api -X DELETE"))
            }
        }
    }

    @Test
    fun `release pre-publish draft REST and visible final draft GraphQL handle staggered missing digests in both python3 and jq modes`() {
        // Symmetry verification for P2-5 across BOTH verify_draft_release_before_publish (pre-publish REST)
        // AND verify_draft_release_final_state_atomic (visible draft GraphQL node) in BOTH python3 AND jq-only PATH!
        for (useJqOnly in listOf(false, true)) {
            val mode = if (useJqOnly) "jq" else "py3"

            // Subcase A: Pre-publish REST GET #1 omits APK digest only -> downloads 501 -> GET #2 restores APK & omits .sha256 -> downloads 502 -> GET #3 verifies both
            run {
                val env = createIsolatedRepo()
                val releaseStateFile = File(env.repoDir.parentFile, "r24_p2_5_sym_pre_${mode}_state.txt").apply { writeText("missing\n") }
                val metaFile = File(env.repoDir.parentFile, "r24_p2_5_sym_pre_${mode}_meta.txt").apply { writeText("REL_100|100|true\n") }
                val assetsStateFile = File(env.repoDir.parentFile, "r24_p2_5_sym_pre_${mode}_assets.txt")
                val origBackup = File(env.repoDir.parentFile, "r24_p2_5_sym_pre_${mode}_orig.txt")
                val getCountFile = File(env.repoDir.parentFile, "r24_p2_5_sym_pre_${mode}_cnt.txt")

                val staggeredPreGetHook = File(env.binDir, "r24_p2_5_sym_pre_get_${mode}.sh").apply {
                    writeText(
                        """
                        #!/usr/bin/env bash
                        set -euo pipefail
                        cnt=0
                        if [[ -f "${getCountFile.absolutePath}" ]]; then
                          cnt="$(cat "${getCountFile.absolutePath}")"
                        fi
                        cnt=$((cnt + 1))
                        echo "${'$'}cnt" > "${getCountFile.absolutePath}"
                        if [[ "${'$'}cnt" -eq 1 ]]; then
                          cp -f "${'$'}2" "${origBackup.absolutePath}"
                          awk -F'|' 'BEGIN{OFS="|"} ${'$'}2 == "501" {${'$'}5 = ""} {print}' "${origBackup.absolutePath}" > "${'$'}2.tmp"
                          mv "${'$'}2.tmp" "${'$'}2"
                        elif [[ "${'$'}cnt" -eq 2 ]]; then
                          awk -F'|' 'BEGIN{OFS="|"} ${'$'}2 == "502" {${'$'}5 = ""} {print}' "${origBackup.absolutePath}" > "${'$'}2.tmp"
                          mv "${'$'}2.tmp" "${'$'}2"
                        else
                          cp -f "${origBackup.absolutePath}" "${'$'}2"
                        fi
                        """.trimIndent()
                    )
                    setExecutable(true)
                }

                val extraEnv = mutableMapOf(
                    "STUB_GH_RELEASE_STATE_FILE" to releaseStateFile.absolutePath,
                    "STUB_GH_RELEASE_META_FILE" to metaFile.absolutePath,
                    "STUB_GH_ASSETS_STATE_FILE" to assetsStateFile.absolutePath,
                    "STUB_GH_ON_DRAFT_GET_SCRIPT" to staggeredPreGetHook.absolutePath
                )
                if (useJqOnly) {
                    extraEnv["PATH"] = createJqOnlyBinDir(env, "r24_p2_5_sym_pre").absolutePath
                }

                val res = runLocalCiRelease(
                    env,
                    ghReleaseState = "missing",
                    "v1.0.0",
                    "--skip-tests",
                    "--allow-debug-sign",
                    extraEnv = extraEnv
                )

                assertEquals(
                    "P2-5 Symmetry A (pre-publish REST, $mode): Staggered missing digests MUST succeed:\n${res.output}",
                    0,
                    res.exitCode
                )
                val ghLines = env.ghLog.readLines()
                val gqlIdx = ghLines.indexOfFirst { it.contains("api graphql") }
                assertTrue("Expected final GraphQL call ($mode)", gqlIdx > 0)
                val preGql = ghLines.subList(0, gqlIdx)
                val getIndices = preGql.withIndex()
                    .filter { it.value.contains("repos/test/stream/releases/100") && !it.value.contains("/assets") }
                    .map { it.index }
                val dl501 = preGql.withIndex().filter { it.value.contains("releases/assets/501") }.map { it.index }
                val dl502 = preGql.withIndex().filter { it.value.contains("releases/assets/502") }.map { it.index }
                assertEquals("Expected 3 pre-publish REST GETs ($mode):\n${preGql.joinToString("\n")}", 3, getIndices.size)
                assertEquals("Expected 501 downloaded once ($mode)", 1, dl501.size)
                assertEquals("Expected 502 downloaded once ($mode)", 1, dl502.size)
                assertTrue(
                    "Expected staggered order GET#1 -> dl501 -> GET#2 -> dl502 -> GET#3 ($mode):\n${preGql.joinToString("\n")}",
                    getIndices[0] < dl501[0] && dl501[0] < getIndices[1] && getIndices[1] < dl502[0] && dl502[0] < getIndices[2]
                )
                assertTrue("Expected draft verified summary ($mode):\n${res.output}", res.output.contains("已完成私有草稿 Release 核验"))
            }

            // Subcase B: Visible final draft GraphQL #1 omits APK digest only -> downloads 501 -> GraphQL #2 restores APK & omits .sha256 -> downloads 502 -> GraphQL #3 verifies both
            run {
                val env = createIsolatedRepo()
                val releaseStateFile = File(env.repoDir.parentFile, "r24_p2_5_sym_gql_${mode}_state.txt").apply { writeText("missing\n") }
                val metaFile = File(env.repoDir.parentFile, "r24_p2_5_sym_gql_${mode}_meta.txt").apply { writeText("REL_100|100|true\n") }
                val assetsStateFile = File(env.repoDir.parentFile, "r24_p2_5_sym_gql_${mode}_assets.txt")
                val origBackup = File(env.repoDir.parentFile, "r24_p2_5_sym_gql_${mode}_orig.txt")
                val gqlCountFile = File(env.repoDir.parentFile, "r24_p2_5_sym_gql_${mode}_cnt.txt")

                val staggeredGqlHook = File(env.binDir, "r24_p2_5_sym_gql_${mode}.sh").apply {
                    writeText(
                        """
                        #!/usr/bin/env bash
                        set -euo pipefail
                        cnt=0
                        if [[ -f "${gqlCountFile.absolutePath}" ]]; then
                          cnt="$(cat "${gqlCountFile.absolutePath}")"
                        fi
                        cnt=$((cnt + 1))
                        echo "${'$'}cnt" > "${gqlCountFile.absolutePath}"
                        if [[ "${'$'}cnt" -eq 1 ]]; then
                          cp -f "${'$'}2" "${origBackup.absolutePath}"
                          awk -F'|' 'BEGIN{OFS="|"} ${'$'}2 == "501" {${'$'}5 = ""} {print}' "${origBackup.absolutePath}" > "${'$'}2.tmp"
                          mv "${'$'}2.tmp" "${'$'}2"
                        elif [[ "${'$'}cnt" -eq 2 ]]; then
                          awk -F'|' 'BEGIN{OFS="|"} ${'$'}2 == "502" {${'$'}5 = ""} {print}' "${origBackup.absolutePath}" > "${'$'}2.tmp"
                          mv "${'$'}2.tmp" "${'$'}2"
                        else
                          cp -f "${origBackup.absolutePath}" "${'$'}2"
                        fi
                        """.trimIndent()
                    )
                    setExecutable(true)
                }

                val extraEnv = mutableMapOf(
                    "STUB_GH_RELEASE_STATE_FILE" to releaseStateFile.absolutePath,
                    "STUB_GH_RELEASE_META_FILE" to metaFile.absolutePath,
                    "STUB_GH_ASSETS_STATE_FILE" to assetsStateFile.absolutePath,
                    "STUB_GH_ON_GRAPHQL_SCRIPT" to staggeredGqlHook.absolutePath
                )
                if (useJqOnly) {
                    extraEnv["PATH"] = createJqOnlyBinDir(env, "r24_p2_5_sym_gql").absolutePath
                }

                val res = runLocalCiRelease(
                    env,
                    ghReleaseState = "missing",
                    "v1.0.0",
                    "--skip-tests",
                    "--allow-debug-sign",
                    extraEnv = extraEnv
                )

                assertEquals(
                    "P2-5 Symmetry B (visible draft GraphQL, $mode): Staggered missing digests MUST succeed:\n${res.output}",
                    0,
                    res.exitCode
                )
                val ghLines = env.ghLog.readLines()
                val gqlIndices = ghLines.withIndex().filter { it.value.contains("api graphql") }.map { it.index }
                val dl501 = ghLines.withIndex().filter { it.value.contains("releases/assets/501") }.map { it.index }
                val dl502 = ghLines.withIndex().filter { it.value.contains("releases/assets/502") }.map { it.index }
                assertEquals("Expected 3 GraphQL calls ($mode):\n${ghLines.joinToString("\n")}", 3, gqlIndices.size)
                assertEquals("Expected 501 downloaded once ($mode)", 1, dl501.size)
                assertEquals("Expected 502 downloaded once ($mode)", 1, dl502.size)
                assertTrue(
                    "Expected staggered order GQL#1 -> dl501 -> GQL#2 -> dl502 -> GQL#3 ($mode):\n${ghLines.joinToString("\n")}",
                    gqlIndices[0] < dl501[0] && dl501[0] < gqlIndices[1] && gqlIndices[1] < dl502[0] && dl502[0] < gqlIndices[2]
                )
                assertTrue("Expected draft verified summary ($mode):\n${res.output}", res.output.contains("已完成私有草稿 Release 核验"))
            }
        }
    }

    @Test
    fun `release post-publish live diagnosis classifies explicit asset size conflict as UNKNOWN on direct REST and paginated assets in both python3 and jq modes`() {
        // Exact Codex Round 23 Finding #4 P2-6 Repro in BOTH python3 AND jq-only PATH:
        // Publish `PATCH {"draft":false}` succeeds on server then loses response (`503`).
        // Post-publish read-only diagnosis queries live public REST release metadata (and/or paginated `/assets`):
        //   - Subcase A (Direct REST, matching digest + conflicting `"size": 999999`):
        //     Live public REST response keeps APK's numeric ID, `node_id`, `name`, and expected `digest`,
        //     YET reports `"size": 999999` instead of verified 20 bytes -> MUST output `[UNKNOWN]` with
        //     explicit `size_conflict` detail and read-only manual check guidance (NEVER `PUBLIC_INTACT`,
        //     NEVER `PUBLIC_INCOMPLETE` retract command, ZERO revert PATCH / DELETE)!
        //   - Subcase B (Direct REST, omitted digest + conflicting `"size": 999999`):
        //     MUST ALSO output `[UNKNOWN]` with `size_conflict` (NEVER `PUBLIC_INTACT`, NEVER `PUBLIC_INCOMPLETE`)!
        //   - Subcase C (Paginated `/assets` via BOTH omitted `assets` AND 30+ asset truncation):
        //     Paginated `/assets` keeps APK's `id`, `node_id`, `name`, expected `digest`, YET reports `"size": 999999` ->
        //     MUST output `[UNKNOWN]` with `size_conflict` and read-only guidance!
        //   - Subcase D (Positive controls): Direct REST & paginated `/assets` with exact matching `size` + `digest`
        //     continue to output `PUBLIC_INTACT`!
        for (useJqOnly in listOf(false, true)) {
            val mode = if (useJqOnly) "jq" else "py3"

            // Subcases A & B: Direct REST size conflict (with valid digest AND with omitted digest)
            for (omitDigest in listOf(false, true)) {
                val label = if (omitDigest) "direct_omit_digest" else "direct_with_digest"
                val env = createIsolatedRepo()
                val releaseStateFile = File(env.repoDir.parentFile, "r24_p2_6_${label}_${mode}_state.txt").apply { writeText("missing\n") }
                val metaFile = File(env.repoDir.parentFile, "r24_p2_6_${label}_${mode}_meta.txt").apply { writeText("REL_100|100|true\n") }
                val assetsStateFile = File(env.repoDir.parentFile, "r24_p2_6_${label}_${mode}_assets.txt")

                val awkMutation = if (omitDigest) {
                    """awk -F'|' 'BEGIN{OFS="|"} ${'$'}2 == "501" {${'$'}3 = "999999"; ${'$'}5 = ""} {print}' "${'$'}2" > "${'$'}2.tmp""""
                } else {
                    """awk -F'|' 'BEGIN{OFS="|"} ${'$'}2 == "501" {${'$'}3 = "999999"} {print}' "${'$'}2" > "${'$'}2.tmp""""
                }
                val mutateSizeOnPublishHook = File(env.binDir, "r24_p2_6_${label}_patch_${mode}.sh").apply {
                    writeText(
                        """
                        #!/usr/bin/env bash
                        set -euo pipefail
                        if [[ "${'$'}{3:-false}" == "false" ]]; then
                          $awkMutation
                          mv "${'$'}2.tmp" "${'$'}2"
                        fi
                        """.trimIndent()
                    )
                    setExecutable(true)
                }

                val extraEnv = mutableMapOf(
                    "STUB_GH_RELEASE_STATE_FILE" to releaseStateFile.absolutePath,
                    "STUB_GH_RELEASE_META_FILE" to metaFile.absolutePath,
                    "STUB_GH_ASSETS_STATE_FILE" to assetsStateFile.absolutePath,
                    "STUB_GH_ON_PATCH_SCRIPT" to mutateSizeOnPublishHook.absolutePath,
                    "STUB_GH_PUBLISH_PATCH_DROP_AFTER_APPLY_CODE" to "503"
                )
                if (useJqOnly) {
                    extraEnv["PATH"] = createJqOnlyBinDir(env, "r24_p2_6_${label}").absolutePath
                }

                val res = runLocalCiRelease(
                    env,
                    ghReleaseState = "missing",
                    "v1.0.0",
                    "--skip-tests",
                    "--allow-debug-sign",
                    "--publish",
                    "--confirm-exclusive-writer",
                    extraEnv = extraEnv
                )

                assertNotEquals("Expected non-zero exit ($label, $mode)", 0, res.exitCode)
                assertTrue(
                    "CRITICAL P2-6 ($label, $mode): Conflicting live asset size MUST output [UNKNOWN], size_conflict, 999999, and read-only inspect command:\n${res.output}",
                    res.output.contains("[UNKNOWN]") &&
                        res.output.contains("size_conflict") &&
                        res.output.contains("999999") &&
                        res.output.contains("gh api --hostname github.com repos/test/stream/releases/100")
                )
                assertFalse(
                    "CRITICAL P2-6 ($label, $mode): MUST NEVER output PUBLIC_INTACT or '完整无误':\n${res.output}",
                    res.output.contains("PUBLIC_INTACT") || res.output.contains("完整无误")
                )
                assertFalse(
                    "CRITICAL P2-6 ($label, $mode): MUST NEVER output PUBLIC_INCOMPLETE or retract command (-F draft=true):\n${res.output}",
                    res.output.contains("PUBLIC_INCOMPLETE") || res.output.contains("-F draft=true")
                )
                val ghLines = env.ghLog.readLines()
                assertEquals("Expected ONLY the 1 initial publish PATCH ($label, $mode)", 1, ghLines.count { it.contains("api -X PATCH") })
                assertFalse("MUST NEVER send DELETE ($label, $mode)", ghLines.any { it.contains("api -X DELETE") })
            }

            // Subcase C: Paginated `/assets` size conflict (BOTH omitted `assets` AND 30+ assets truncation triggering NEED_ASSETS_LIST)
            for (paginationTrigger in listOf("omit_assets", "truncated_30_assets")) {
                val env = createIsolatedRepo()
                val releaseStateFile = File(env.repoDir.parentFile, "r24_p2_6_paged_${paginationTrigger}_${mode}_state.txt").apply { writeText("missing\n") }
                val metaFile = File(env.repoDir.parentFile, "r24_p2_6_paged_${paginationTrigger}_${mode}_meta.txt").apply { writeText("REL_100|100|true\n") }
                val assetsStateFile = File(env.repoDir.parentFile, "r24_p2_6_paged_${paginationTrigger}_${mode}_assets.txt")
                val origBackup = File(env.repoDir.parentFile, "r24_p2_6_paged_${paginationTrigger}_${mode}_orig.txt")
                val phaseFile = File(env.repoDir.parentFile, "r24_p2_6_paged_${paginationTrigger}_${mode}_phase.txt")

                val extraEnv = mutableMapOf(
                    "STUB_GH_RELEASE_STATE_FILE" to releaseStateFile.absolutePath,
                    "STUB_GH_RELEASE_META_FILE" to metaFile.absolutePath,
                    "STUB_GH_ASSETS_STATE_FILE" to assetsStateFile.absolutePath,
                    "STUB_GH_PUBLISH_PATCH_DROP_AFTER_APPLY_CODE" to "503"
                )

                if (paginationTrigger == "omit_assets") {
                    val onPatchHook = File(env.binDir, "r24_p2_6_paged_omit_patch_${mode}.sh").apply {
                        writeText(
                            """
                            #!/usr/bin/env bash
                            set -euo pipefail
                            if [[ "${'$'}{3:-false}" == "false" ]]; then
                              awk -F'|' 'BEGIN{OFS="|"} ${'$'}2 == "501" {${'$'}3 = "999999"} {print}' "${'$'}2" > "${'$'}2.tmp"
                              mv "${'$'}2.tmp" "${'$'}2"
                            fi
                            """.trimIndent()
                        )
                        setExecutable(true)
                    }
                    extraEnv["STUB_GH_OMIT_PUBLIC_GET_RELEASE_ASSETS"] = "true"
                    extraEnv["STUB_GH_ON_PATCH_SCRIPT"] = onPatchHook.absolutePath
                } else {
                    val onPatchHook = File(env.binDir, "r24_p2_6_paged_30_patch_${mode}.sh").apply {
                        writeText(
                            """
                            #!/usr/bin/env bash
                            set -euo pipefail
                            if [[ "${'$'}{3:-false}" == "false" ]]; then
                              cp -f "${'$'}2" "${origBackup.absolutePath}"
                              # Live GET /releases/100 returns 30 filler assets -> NEED_ASSETS_LIST!
                              : > "${'$'}2"
                              for i in $(seq -w 1 30); do
                                printf 'dummy-filler-%s.bin|%d|10|2026-12-22T00:05:00Z|\n' "${'$'}i" "$((700 + 10#${'$'}i))" >> "${'$'}2"
                              done
                              printf 'pre_get_ready\n' > "${phaseFile.absolutePath}"
                            fi
                            """.trimIndent()
                        )
                        setExecutable(true)
                    }
                    val afterDraftGetHook = File(env.binDir, "r24_p2_6_paged_30_after_get_${mode}.sh").apply {
                        writeText(
                            """
                            #!/usr/bin/env bash
                            set -euo pipefail
                            if [[ -f "${phaseFile.absolutePath}" ]] && [[ "$(cat "${phaseFile.absolutePath}")" == "pre_get_ready" ]]; then
                              # Switch to 32 assets for paginated /assets: APK (501) has valid id/node_id/name/digest YET size=999999!
                              : > "${'$'}2"
                              for i in $(seq -w 1 30); do
                                printf 'dummy-filler-%s.bin|%d|10|2026-12-22T00:05:00Z|\n' "${'$'}i" "$((700 + 10#${'$'}i))" >> "${'$'}2"
                              done
                              awk -F'|' 'BEGIN{OFS="|"} ${'$'}2 == "501" {${'$'}3 = "999999"} {print}' "${origBackup.absolutePath}" >> "${'$'}2"
                              printf 'paged_ready\n' > "${phaseFile.absolutePath}"
                            fi
                            """.trimIndent()
                        )
                        setExecutable(true)
                    }
                    val afterAssetsListHook = File(env.binDir, "r24_p2_6_paged_30_after_pages_${mode}.sh").apply {
                        writeText(
                            """
                            #!/usr/bin/env bash
                            set -euo pipefail
                            # Post-pagination GET /releases/100 returns truncated 30 filler assets (NEED_ASSETS_LIST)
                            : > "${'$'}2"
                            for i in $(seq -w 1 30); do
                              printf 'dummy-filler-%s.bin|%d|10|2026-12-22T00:05:00Z|\n' "${'$'}i" "$((700 + 10#${'$'}i))" >> "${'$'}2"
                            done
                            """.trimIndent()
                        )
                        setExecutable(true)
                    }
                    extraEnv["STUB_GH_ON_PATCH_SCRIPT"] = onPatchHook.absolutePath
                    extraEnv["STUB_GH_AFTER_DRAFT_GET_SCRIPT"] = afterDraftGetHook.absolutePath
                    extraEnv["STUB_GH_AFTER_ASSETS_LIST_SCRIPT"] = afterAssetsListHook.absolutePath
                }

                if (useJqOnly) {
                    extraEnv["PATH"] = createJqOnlyBinDir(env, "r24_p2_6_paged_${paginationTrigger}").absolutePath
                }

                val res = runLocalCiRelease(
                    env,
                    ghReleaseState = "missing",
                    "v1.0.0",
                    "--skip-tests",
                    "--allow-debug-sign",
                    "--publish",
                    "--confirm-exclusive-writer",
                    extraEnv = extraEnv
                )

                assertNotEquals("Expected non-zero exit (paged $paginationTrigger, $mode)", 0, res.exitCode)
                val ghCalls = env.ghLog.readText()
                assertTrue(
                    "Expected paginated /assets query (paged $paginationTrigger, $mode):\n$ghCalls",
                    ghCalls.contains("repos/test/stream/releases/100/assets?per_page=100&page=1")
                )
                assertTrue(
                    "CRITICAL P2-6 (paged $paginationTrigger, $mode): Conflicting size in paginated /assets MUST output [UNKNOWN], size_conflict, 999999, and read-only guidance:\n${res.output}",
                    res.output.contains("[UNKNOWN]") &&
                        res.output.contains("size_conflict") &&
                        res.output.contains("999999") &&
                        res.output.contains("gh api --hostname github.com repos/test/stream/releases/100")
                )
                assertFalse(
                    "CRITICAL P2-6 (paged $paginationTrigger, $mode): MUST NEVER output PUBLIC_INTACT or '完整无误':\n${res.output}",
                    res.output.contains("PUBLIC_INTACT") || res.output.contains("完整无误")
                )
                assertFalse(
                    "CRITICAL P2-6 (paged $paginationTrigger, $mode): MUST NEVER output PUBLIC_INCOMPLETE or retract command:\n${res.output}",
                    res.output.contains("PUBLIC_INCOMPLETE") || res.output.contains("-F draft=true")
                )
                val ghLines = env.ghLog.readLines()
                assertEquals("Expected ONLY the 1 initial publish PATCH (paged $paginationTrigger, $mode)", 1, ghLines.count { it.contains("api -X PATCH") })
                assertFalse("MUST NEVER send DELETE (paged $paginationTrigger, $mode)", ghLines.any { it.contains("api -X DELETE") })
            }

            // Subcase D: Positive controls (exact matching size + digest on BOTH direct REST AND paginated /assets -> PUBLIC_INTACT)
            for (usePagination in listOf(false, true)) {
                val ctrlLabel = if (usePagination) "ctrl_paginated_intact" else "ctrl_direct_intact"
                val env = createIsolatedRepo()
                val releaseStateFile = File(env.repoDir.parentFile, "r24_p2_6_${ctrlLabel}_${mode}_state.txt").apply { writeText("missing\n") }
                val metaFile = File(env.repoDir.parentFile, "r24_p2_6_${ctrlLabel}_${mode}_meta.txt").apply { writeText("REL_100|100|true\n") }
                val assetsStateFile = File(env.repoDir.parentFile, "r24_p2_6_${ctrlLabel}_${mode}_assets.txt")

                val extraEnv = mutableMapOf(
                    "STUB_GH_RELEASE_STATE_FILE" to releaseStateFile.absolutePath,
                    "STUB_GH_RELEASE_META_FILE" to metaFile.absolutePath,
                    "STUB_GH_ASSETS_STATE_FILE" to assetsStateFile.absolutePath,
                    "STUB_GH_PUBLISH_PATCH_DROP_AFTER_APPLY_CODE" to "503"
                )
                if (usePagination) {
                    extraEnv["STUB_GH_OMIT_PUBLIC_GET_RELEASE_ASSETS"] = "true"
                }
                if (useJqOnly) {
                    extraEnv["PATH"] = createJqOnlyBinDir(env, "r24_p2_6_${ctrlLabel}").absolutePath
                }

                val res = runLocalCiRelease(
                    env,
                    ghReleaseState = "missing",
                    "v1.0.0",
                    "--skip-tests",
                    "--allow-debug-sign",
                    "--publish",
                    "--confirm-exclusive-writer",
                    extraEnv = extraEnv
                )

                assertNotEquals("Expected non-zero exit ($ctrlLabel, $mode)", 0, res.exitCode)
                if (usePagination) {
                    assertTrue(
                        "Expected paginated /assets query ($ctrlLabel, $mode):\n${env.ghLog.readText()}",
                        env.ghLog.readText().contains("repos/test/stream/releases/100/assets?per_page=100&page=1")
                    )
                }
                assertTrue(
                    "Control P2-6 ($ctrlLabel, $mode): Exact matching size + digest MUST still confirm PUBLIC_INTACT:\n${res.output}",
                    res.output.contains("PUBLIC_INTACT") &&
                        res.output.contains("https://github.com/test/stream/releases/tag/v1.0.0")
                )
                assertFalse("Control P2-6 ($ctrlLabel, $mode): MUST NOT emit size_conflict:\n${res.output}", res.output.contains("size_conflict"))
            }
        }
    }

    @Test
    fun `release post-publish live diagnosis prioritizes SIZE_CONFLICT as UNKNOWN over simultaneous digest mismatch on direct REST and paginated assets in both python3 and jq modes`() {
        // Exact Codex Round 24 Finding #4 P2-7 Repro in BOTH python3 AND jq-only PATH:
        // Keep Release and asset bound identities (id, node_id, name) matching.
        // In direct live REST OR paginated `/assets` during post-publish read-only diagnosis, return
        // BOTH wrong `size: 999999` AND another valid SHA-256 `digest` (`ffffffff...`):
        //   - Subcase A (Direct REST): simultaneous size conflict + wrong valid SHA-256 digest ->
        //     MUST output `[UNKNOWN]` with `size_conflict` and read-only `gh api` guidance (ZERO `PUBLIC_INCOMPLETE`,
        //     ZERO `-F draft=true` manual retract command, ZERO revert PATCH / DELETE)!
        //   - Subcase B (Paginated `/assets` via BOTH `omit_assets` AND `truncated_30_assets`, PLUS cross-asset
        //     case where APK has `size: 999999` + wrong digest AND `.sha256` has matching size + wrong digest):
        //     MUST output `[UNKNOWN]` with `size_conflict` and read-only guidance (ZERO `-F draft=true`)!
        //   - Subcase C (Controls):
        //     1) Matching `size` + wrong valid SHA-256 `digest` (direct REST & paginated `/assets`) MUST STILL output `PUBLIC_INCOMPLETE`!
        //     2) Matching `size` + matching `digest` MUST STILL output `PUBLIC_INTACT`!
        val wrongValidSha = "ffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff"

        for (useJqOnly in listOf(false, true)) {
            val mode = if (useJqOnly) "jq" else "py3"

            // Subcase A: Direct live REST returns BOTH wrong size (999999) AND another valid SHA-256 digest
            run {
                val env = createIsolatedRepo()
                val releaseStateFile = File(env.repoDir.parentFile, "r25_p2_7_direct_${mode}_state.txt").apply { writeText("missing\n") }
                val metaFile = File(env.repoDir.parentFile, "r25_p2_7_direct_${mode}_meta.txt").apply { writeText("REL_100|100|true\n") }
                val assetsStateFile = File(env.repoDir.parentFile, "r25_p2_7_direct_${mode}_assets.txt")

                val mutateSizeAndDigestHook = File(env.binDir, "r25_p2_7_direct_patch_${mode}.sh").apply {
                    writeText(
                        """
                        #!/usr/bin/env bash
                        set -euo pipefail
                        if [[ "${'$'}{3:-false}" == "false" ]]; then
                          awk -F'|' 'BEGIN{OFS="|"} ${'$'}2 == "501" {${'$'}3 = "999999"; ${'$'}5 = "$wrongValidSha"} {print}' "${'$'}2" > "${'$'}2.tmp"
                          mv "${'$'}2.tmp" "${'$'}2"
                        fi
                        """.trimIndent()
                    )
                    setExecutable(true)
                }

                val extraEnv = mutableMapOf(
                    "STUB_GH_RELEASE_STATE_FILE" to releaseStateFile.absolutePath,
                    "STUB_GH_RELEASE_META_FILE" to metaFile.absolutePath,
                    "STUB_GH_ASSETS_STATE_FILE" to assetsStateFile.absolutePath,
                    "STUB_GH_ON_PATCH_SCRIPT" to mutateSizeAndDigestHook.absolutePath,
                    "STUB_GH_PUBLISH_PATCH_DROP_AFTER_APPLY_CODE" to "503"
                )
                if (useJqOnly) {
                    extraEnv["PATH"] = createJqOnlyBinDir(env, "r25_p2_7_direct").absolutePath
                }

                val res = runLocalCiRelease(
                    env,
                    ghReleaseState = "missing",
                    "v1.0.0",
                    "--skip-tests",
                    "--allow-debug-sign",
                    "--publish",
                    "--confirm-exclusive-writer",
                    extraEnv = extraEnv
                )

                assertNotEquals("Expected non-zero exit (direct simultaneous conflict, $mode)", 0, res.exitCode)
                assertTrue(
                    "CRITICAL P2-7 (direct, $mode): Simultaneous wrong size + wrong digest MUST output [UNKNOWN], size_conflict, 999999, and read-only inspect command:\n${res.output}",
                    res.output.contains("[UNKNOWN]") &&
                        res.output.contains("size_conflict") &&
                        res.output.contains("999999") &&
                        res.output.contains("gh api --hostname github.com repos/test/stream/releases/100")
                )
                assertFalse(
                    "CRITICAL P2-7 (direct, $mode): MUST NEVER output PUBLIC_INCOMPLETE or manual retract command (-F draft=true):\n${res.output}",
                    res.output.contains("PUBLIC_INCOMPLETE") || res.output.contains("-F draft=true")
                )
                assertFalse(
                    "CRITICAL P2-7 (direct, $mode): MUST NEVER output PUBLIC_INTACT:\n${res.output}",
                    res.output.contains("PUBLIC_INTACT")
                )
                val ghLines = env.ghLog.readLines()
                assertEquals("Expected ONLY the 1 initial publish PATCH (direct, $mode)", 1, ghLines.count { it.contains("api -X PATCH") })
                assertFalse("MUST NEVER send DELETE (direct, $mode)", ghLines.any { it.contains("api -X DELETE") })
            }

            // Subcase B: Paginated `/assets` returns BOTH wrong size (999999) AND another valid SHA-256 digest
            // (covering BOTH `omit_assets` + cross-asset sha digest mismatch AND `truncated_30_assets` pagination)
            for (paginationKind in listOf("omit_assets_cross_mismatch", "truncated_30_assets")) {
                val env = createIsolatedRepo()
                val releaseStateFile = File(env.repoDir.parentFile, "r25_p2_7_paged_${paginationKind}_${mode}_state.txt").apply { writeText("missing\n") }
                val metaFile = File(env.repoDir.parentFile, "r25_p2_7_paged_${paginationKind}_${mode}_meta.txt").apply { writeText("REL_100|100|true\n") }
                val assetsStateFile = File(env.repoDir.parentFile, "r25_p2_7_paged_${paginationKind}_${mode}_assets.txt")
                val origBackup = File(env.repoDir.parentFile, "r25_p2_7_paged_${paginationKind}_${mode}_orig.txt")
                val phaseFile = File(env.repoDir.parentFile, "r25_p2_7_paged_${paginationKind}_${mode}_phase.txt")

                val extraEnv = mutableMapOf(
                    "STUB_GH_RELEASE_STATE_FILE" to releaseStateFile.absolutePath,
                    "STUB_GH_RELEASE_META_FILE" to metaFile.absolutePath,
                    "STUB_GH_ASSETS_STATE_FILE" to assetsStateFile.absolutePath,
                    "STUB_GH_PUBLISH_PATCH_DROP_AFTER_APPLY_CODE" to "503"
                )

                if (paginationKind == "omit_assets_cross_mismatch") {
                    // APK (501) has BOTH size=999999 AND wrong digest; `.sha256` (502) ALSO has wrong digest (matching size) ->
                    // SIZE_CONFLICT on APK MUST STILL beat MISMATCH on `.sha256` and emit UNKNOWN!
                    val onPatchHook = File(env.binDir, "r25_p2_7_paged_omit_patch_${mode}.sh").apply {
                        writeText(
                            """
                            #!/usr/bin/env bash
                            set -euo pipefail
                            if [[ "${'$'}{3:-false}" == "false" ]]; then
                              awk -F'|' 'BEGIN{OFS="|"} ${'$'}2 == "501" {${'$'}3 = "999999"; ${'$'}5 = "$wrongValidSha"} ${'$'}2 == "502" {${'$'}5 = "$wrongValidSha"} {print}' "${'$'}2" > "${'$'}2.tmp"
                              mv "${'$'}2.tmp" "${'$'}2"
                            fi
                            """.trimIndent()
                        )
                        setExecutable(true)
                    }
                    extraEnv["STUB_GH_OMIT_PUBLIC_GET_RELEASE_ASSETS"] = "true"
                    extraEnv["STUB_GH_ON_PATCH_SCRIPT"] = onPatchHook.absolutePath
                } else {
                    val onPatchHook = File(env.binDir, "r25_p2_7_paged_30_patch_${mode}.sh").apply {
                        writeText(
                            """
                            #!/usr/bin/env bash
                            set -euo pipefail
                            if [[ "${'$'}{3:-false}" == "false" ]]; then
                              cp -f "${'$'}2" "${origBackup.absolutePath}"
                              : > "${'$'}2"
                              for i in $(seq -w 1 30); do
                                printf 'dummy-filler-%s.bin|%d|10|2026-12-22T00:05:00Z|\n' "${'$'}i" "$((700 + 10#${'$'}i))" >> "${'$'}2"
                              done
                              printf 'pre_get_ready\n' > "${phaseFile.absolutePath}"
                            fi
                            """.trimIndent()
                        )
                        setExecutable(true)
                    }
                    val afterDraftGetHook = File(env.binDir, "r25_p2_7_paged_30_after_get_${mode}.sh").apply {
                        writeText(
                            """
                            #!/usr/bin/env bash
                            set -euo pipefail
                            if [[ -f "${phaseFile.absolutePath}" ]] && [[ "$(cat "${phaseFile.absolutePath}")" == "pre_get_ready" ]]; then
                              : > "${'$'}2"
                              for i in $(seq -w 1 30); do
                                printf 'dummy-filler-%s.bin|%d|10|2026-12-22T00:05:00Z|\n' "${'$'}i" "$((700 + 10#${'$'}i))" >> "${'$'}2"
                              done
                              awk -F'|' 'BEGIN{OFS="|"} ${'$'}2 == "501" {${'$'}3 = "999999"; ${'$'}5 = "$wrongValidSha"} {print}' "${origBackup.absolutePath}" >> "${'$'}2"
                              printf 'paged_ready\n' > "${phaseFile.absolutePath}"
                            fi
                            """.trimIndent()
                        )
                        setExecutable(true)
                    }
                    val afterAssetsListHook = File(env.binDir, "r25_p2_7_paged_30_after_pages_${mode}.sh").apply {
                        writeText(
                            """
                            #!/usr/bin/env bash
                            set -euo pipefail
                            : > "${'$'}2"
                            for i in $(seq -w 1 30); do
                              printf 'dummy-filler-%s.bin|%d|10|2026-12-22T00:05:00Z|\n' "${'$'}i" "$((700 + 10#${'$'}i))" >> "${'$'}2"
                            done
                            """.trimIndent()
                        )
                        setExecutable(true)
                    }
                    extraEnv["STUB_GH_ON_PATCH_SCRIPT"] = onPatchHook.absolutePath
                    extraEnv["STUB_GH_AFTER_DRAFT_GET_SCRIPT"] = afterDraftGetHook.absolutePath
                    extraEnv["STUB_GH_AFTER_ASSETS_LIST_SCRIPT"] = afterAssetsListHook.absolutePath
                }

                if (useJqOnly) {
                    extraEnv["PATH"] = createJqOnlyBinDir(env, "r25_p2_7_paged_${paginationKind}").absolutePath
                }

                val res = runLocalCiRelease(
                    env,
                    ghReleaseState = "missing",
                    "v1.0.0",
                    "--skip-tests",
                    "--allow-debug-sign",
                    "--publish",
                    "--confirm-exclusive-writer",
                    extraEnv = extraEnv
                )

                assertNotEquals("Expected non-zero exit (paged $paginationKind, $mode)", 0, res.exitCode)
                assertTrue(
                    "Expected paginated /assets query (paged $paginationKind, $mode):\n${env.ghLog.readText()}",
                    env.ghLog.readText().contains("repos/test/stream/releases/100/assets?per_page=100&page=1")
                )
                assertTrue(
                    "CRITICAL P2-7 (paged $paginationKind, $mode): Simultaneous size conflict + digest mismatch MUST output [UNKNOWN], size_conflict, 999999, and read-only guidance:\n${res.output}",
                    res.output.contains("[UNKNOWN]") &&
                        res.output.contains("size_conflict") &&
                        res.output.contains("999999") &&
                        res.output.contains("gh api --hostname github.com repos/test/stream/releases/100")
                )
                assertFalse(
                    "CRITICAL P2-7 (paged $paginationKind, $mode): MUST NEVER output PUBLIC_INCOMPLETE or retract command (-F draft=true):\n${res.output}",
                    res.output.contains("PUBLIC_INCOMPLETE") || res.output.contains("-F draft=true")
                )
                assertFalse(
                    "CRITICAL P2-7 (paged $paginationKind, $mode): MUST NEVER output PUBLIC_INTACT:\n${res.output}",
                    res.output.contains("PUBLIC_INTACT")
                )
                val ghLines = env.ghLog.readLines()
                assertEquals("Expected ONLY the 1 initial publish PATCH (paged $paginationKind, $mode)", 1, ghLines.count { it.contains("api -X PATCH") })
                assertFalse("MUST NEVER send DELETE (paged $paginationKind, $mode)", ghLines.any { it.contains("api -X DELETE") })
            }

            // Subcase C: Controls — matching size + wrong valid SHA-256 digest STILL outputs PUBLIC_INCOMPLETE;
            // matching size + matching digest STILL outputs PUBLIC_INTACT!
            for (ctrl in listOf("direct_digest_only_mismatch", "paged_digest_only_mismatch", "direct_intact")) {
                val env = createIsolatedRepo()
                val releaseStateFile = File(env.repoDir.parentFile, "r25_p2_7_ctrl_${ctrl}_${mode}_state.txt").apply { writeText("missing\n") }
                val metaFile = File(env.repoDir.parentFile, "r25_p2_7_ctrl_${ctrl}_${mode}_meta.txt").apply { writeText("REL_100|100|true\n") }
                val assetsStateFile = File(env.repoDir.parentFile, "r25_p2_7_ctrl_${ctrl}_${mode}_assets.txt")

                val extraEnv = mutableMapOf(
                    "STUB_GH_RELEASE_STATE_FILE" to releaseStateFile.absolutePath,
                    "STUB_GH_RELEASE_META_FILE" to metaFile.absolutePath,
                    "STUB_GH_ASSETS_STATE_FILE" to assetsStateFile.absolutePath,
                    "STUB_GH_PUBLISH_PATCH_DROP_AFTER_APPLY_CODE" to "503"
                )
                if (ctrl != "direct_intact") {
                    val digestOnlyHook = File(env.binDir, "r25_p2_7_ctrl_${ctrl}_patch_${mode}.sh").apply {
                        writeText(
                            """
                            #!/usr/bin/env bash
                            set -euo pipefail
                            if [[ "${'$'}{3:-false}" == "false" ]]; then
                              awk -F'|' 'BEGIN{OFS="|"} ${'$'}2 == "501" {${'$'}5 = "$wrongValidSha"} {print}' "${'$'}2" > "${'$'}2.tmp"
                              mv "${'$'}2.tmp" "${'$'}2"
                            fi
                            """.trimIndent()
                        )
                        setExecutable(true)
                    }
                    extraEnv["STUB_GH_ON_PATCH_SCRIPT"] = digestOnlyHook.absolutePath
                }
                if (ctrl == "paged_digest_only_mismatch") {
                    extraEnv["STUB_GH_OMIT_PUBLIC_GET_RELEASE_ASSETS"] = "true"
                }
                if (useJqOnly) {
                    extraEnv["PATH"] = createJqOnlyBinDir(env, "r25_p2_7_ctrl_${ctrl}").absolutePath
                }

                val res = runLocalCiRelease(
                    env,
                    ghReleaseState = "missing",
                    "v1.0.0",
                    "--skip-tests",
                    "--allow-debug-sign",
                    "--publish",
                    "--confirm-exclusive-writer",
                    extraEnv = extraEnv
                )

                assertNotEquals("Expected non-zero exit ($ctrl, $mode)", 0, res.exitCode)
                if (ctrl == "direct_intact") {
                    assertTrue(
                        "Control P2-7 ($ctrl, $mode): Matching size + matching digest MUST output PUBLIC_INTACT:\n${res.output}",
                        res.output.contains("PUBLIC_INTACT")
                    )
                    assertFalse("Control P2-7 ($ctrl, $mode): MUST NOT output PUBLIC_INCOMPLETE:\n${res.output}", res.output.contains("PUBLIC_INCOMPLETE"))
                } else {
                    if (ctrl == "paged_digest_only_mismatch") {
                        assertTrue(
                            "Expected paginated /assets query ($ctrl, $mode):\n${env.ghLog.readText()}",
                            env.ghLog.readText().contains("repos/test/stream/releases/100/assets?per_page=100&page=1")
                        )
                    }
                    assertTrue(
                        "Control P2-7 ($ctrl, $mode): Matching size + wrong digest MUST still output PUBLIC_INCOMPLETE with manual retract guidance:\n${res.output}",
                        res.output.contains("[PUBLIC_INCOMPLETE]") && res.output.contains("-F draft=true")
                    )
                    assertFalse("Control P2-7 ($ctrl, $mode): MUST NOT emit size_conflict:\n${res.output}", res.output.contains("size_conflict"))
                }
            }
        }
    }

    @Test
    fun `release final public GraphQL verification enforces exact asset size before digest and inherited download proof in both python3 and jq modes`() {
        // Exact Codex Round 24 Finding #4 P2-8 Repro in BOTH python3 AND jq-only PATH:
        // Simulate a full `--publish --confirm-exclusive-writer` release where draft GET and publish PATCH
        // succeed with verified 20-byte assets, and ONLY the final public GraphQL query returns matching
        // `id`, `name`, and expected `digest`, YET `"size": 999999`:
        //   - Subcase A1 (GraphQL-only size conflict — live REST remains 20 bytes after GraphQL):
        //     `verify_release_final_state_atomic` MUST FAIL, exit non-zero, NEVER print `"本机发版完成"`,
        //     and trigger post-publish read-only live diagnosis!
        //   - Subcase A2 (GraphQL + live REST both report `"size": 999999`):
        //     `verify_release_final_state_atomic` MUST FAIL, exit non-zero, NEVER print `"本机发版完成"`,
        //     and post-publish live diagnosis MUST classify as `[UNKNOWN]` (`size_conflict`, ZERO `-F draft=true`)!
        //   - Subcase B (Inherited download proof `already_dl_ok="true"` with omitted digest):
        //     Public GraphQL #1 omits APK digest (20-byte size) -> downloads & verifies 501 by ID (`apk_dl_done=true`) ->
        //     Public GraphQL #2 omits APK digest AND mutates APK `size` to `999999` -> MUST STILL FAIL before
        //     honoring `apk_dl_done=true`, exit non-zero, NEVER print `"本机发版完成"`!
        //   - Subcase C (`download_and_verify_created_asset_by_id` byte count check):
        //     Public GraphQL #1 omits APK digest (20-byte size), and binary download returns wrong-length bytes ->
        //     MUST reject byte-size mismatch, exit non-zero, NEVER print `"本机发版完成"`!
        //   - Subcase D (Direct `python3` & `jq` unit checks on `parse_joint_graphql_verification`):
        //     Reject missing, null, bool, string, float (`1234.5`, `1234.0`), and wrong-int (`999999`) sizes
        //     even when `digest` matches OR `already_dl_ok="true"`!
        //   - Subcase E (Positive control):
        //     Full `--publish --confirm-exclusive-writer` with exact matching sizes exits `0` and prints `"本机发版完成"`!
        for (useJqOnly in listOf(false, true)) {
            val mode = if (useJqOnly) "jq" else "py3"

            // Subcases A1 & A2: Draft & PATCH verified 20-byte assets; ONLY final public GraphQL returns size=999999 (matching id/name/digest)
            for (restoreRestAfterGql in listOf(true, false)) {
                val variant = if (restoreRestAfterGql) "gql_only_size_999999" else "gql_and_live_rest_size_999999"
                val env = createIsolatedRepo()
                val releaseStateFile = File(env.repoDir.parentFile, "r25_p2_8_${variant}_${mode}_state.txt").apply { writeText("missing\n") }
                val metaFile = File(env.repoDir.parentFile, "r25_p2_8_${variant}_${mode}_meta.txt").apply { writeText("REL_100|100|true\n") }
                val assetsStateFile = File(env.repoDir.parentFile, "r25_p2_8_${variant}_${mode}_assets.txt")
                val origBackup = File(env.repoDir.parentFile, "r25_p2_8_${variant}_${mode}_orig.txt")

                val onGqlMutateSizeHook = File(env.binDir, "r25_p2_8_${variant}_on_gql_${mode}.sh").apply {
                    writeText(
                        """
                        #!/usr/bin/env bash
                        set -euo pipefail
                        cp -f "${'$'}2" "${origBackup.absolutePath}"
                        awk -F'|' 'BEGIN{OFS="|"} ${'$'}2 == "501" {${'$'}3 = "999999"} {print}' "${origBackup.absolutePath}" > "${'$'}2.tmp"
                        mv "${'$'}2.tmp" "${'$'}2"
                        """.trimIndent()
                    )
                    setExecutable(true)
                }

                val extraEnv = mutableMapOf(
                    "STUB_GH_RELEASE_STATE_FILE" to releaseStateFile.absolutePath,
                    "STUB_GH_RELEASE_META_FILE" to metaFile.absolutePath,
                    "STUB_GH_ASSETS_STATE_FILE" to assetsStateFile.absolutePath,
                    "STUB_GH_ON_GRAPHQL_SCRIPT" to onGqlMutateSizeHook.absolutePath
                )
                if (restoreRestAfterGql) {
                    val afterGqlRestoreHook = File(env.binDir, "r25_p2_8_${variant}_after_gql_${mode}.sh").apply {
                        writeText(
                            """
                            #!/usr/bin/env bash
                            set -euo pipefail
                            if [[ -f "${origBackup.absolutePath}" ]]; then
                              cp -f "${origBackup.absolutePath}" "${'$'}2"
                            fi
                            """.trimIndent()
                        )
                        setExecutable(true)
                    }
                    extraEnv["STUB_GH_AFTER_GRAPHQL_SCRIPT"] = afterGqlRestoreHook.absolutePath
                }
                if (useJqOnly) {
                    extraEnv["PATH"] = createJqOnlyBinDir(env, "r25_p2_8_${variant}").absolutePath
                }

                val res = runLocalCiRelease(
                    env,
                    ghReleaseState = "missing",
                    "v1.0.0",
                    "--skip-tests",
                    "--allow-debug-sign",
                    "--publish",
                    "--confirm-exclusive-writer",
                    extraEnv = extraEnv
                )

                assertNotEquals(
                    "CRITICAL P2-8 ($variant, $mode): Final public GraphQL size=999999 MUST exit non-zero:\n${res.output}",
                    0,
                    res.exitCode
                )
                assertFalse(
                    "CRITICAL P2-8 ($variant, $mode): MUST NEVER print 本机发版完成 when public GraphQL size mismatches:\n${res.output}",
                    res.output.contains("本机发版完成")
                )
                assertTrue(
                    "CRITICAL P2-8 ($variant, $mode): Expected byte-size mismatch warning and post-publish live diagnosis:\n${res.output}",
                    res.output.contains("字节大小不匹配") &&
                        res.output.contains("999999") &&
                        res.output.contains("发版终态原子 GraphQL 联合核查失败")
                )
                if (restoreRestAfterGql) {
                    assertTrue(
                        "Expected post-publish read-only live diagnosis to see live 20-byte REST as PUBLIC_INTACT ($variant, $mode):\n${res.output}",
                        res.output.contains("[PUBLIC_INTACT]")
                    )
                } else {
                    assertTrue(
                        "Expected post-publish read-only live diagnosis to classify 999999 live REST as [UNKNOWN] size_conflict ($variant, $mode):\n${res.output}",
                        res.output.contains("[UNKNOWN]") && res.output.contains("size_conflict")
                    )
                }
                assertFalse("MUST NEVER print -F draft=true retract command ($variant, $mode):\n${res.output}", res.output.contains("-F draft=true"))
                val ghLines = env.ghLog.readLines()
                assertTrue("Expected final public GraphQL query to have executed ($variant, $mode)", ghLines.any { it.contains("api graphql") })
                assertEquals("Expected ONLY the 1 initial publish PATCH ($variant, $mode)", 1, ghLines.count { it.contains("api -X PATCH") })
                assertFalse("MUST NEVER send DELETE ($variant, $mode)", ghLines.any { it.contains("api -X DELETE") })
            }

            // Subcase B: Inherited download proof (`apk_dl_done=true`) with omitted digest MUST STILL reject `size: 999999` on post-download public GraphQL!
            run {
                val env = createIsolatedRepo()
                val releaseStateFile = File(env.repoDir.parentFile, "r25_p2_8_dl_ok_${mode}_state.txt").apply { writeText("missing\n") }
                val metaFile = File(env.repoDir.parentFile, "r25_p2_8_dl_ok_${mode}_meta.txt").apply { writeText("REL_100|100|true\n") }
                val assetsStateFile = File(env.repoDir.parentFile, "r25_p2_8_dl_ok_${mode}_assets.txt")
                val origBackup = File(env.repoDir.parentFile, "r25_p2_8_dl_ok_${mode}_orig.txt")
                val gqlCountFile = File(env.repoDir.parentFile, "r25_p2_8_dl_ok_${mode}_cnt.txt")

                val twoStepPublicGqlHook = File(env.binDir, "r25_p2_8_dl_ok_gql_${mode}.sh").apply {
                    writeText(
                        """
                        #!/usr/bin/env bash
                        set -euo pipefail
                        cnt=0
                        if [[ -f "${gqlCountFile.absolutePath}" ]]; then
                          cnt="$(cat "${gqlCountFile.absolutePath}")"
                        fi
                        cnt=$((cnt + 1))
                        echo "${'$'}cnt" > "${gqlCountFile.absolutePath}"
                        if [[ "${'$'}cnt" -eq 1 ]]; then
                          cp -f "${'$'}2" "${origBackup.absolutePath}"
                          # GQL #1: omit APK digest (matching 20-byte size) -> forces by-ID download verification (apk_dl_done=true)
                          awk -F'|' 'BEGIN{OFS="|"} ${'$'}2 == "501" {${'$'}5 = ""} {print}' "${origBackup.absolutePath}" > "${'$'}2.tmp"
                          mv "${'$'}2.tmp" "${'$'}2"
                        else
                          # GQL #2: keep APK digest omitted (relying on apk_dl_done=true) YET mutate size to 999999!
                          awk -F'|' 'BEGIN{OFS="|"} ${'$'}2 == "501" {${'$'}3 = "999999"; ${'$'}5 = ""} {print}' "${origBackup.absolutePath}" > "${'$'}2.tmp"
                          mv "${'$'}2.tmp" "${'$'}2"
                        fi
                        """.trimIndent()
                    )
                    setExecutable(true)
                }

                val extraEnv = mutableMapOf(
                    "STUB_GH_RELEASE_STATE_FILE" to releaseStateFile.absolutePath,
                    "STUB_GH_RELEASE_META_FILE" to metaFile.absolutePath,
                    "STUB_GH_ASSETS_STATE_FILE" to assetsStateFile.absolutePath,
                    "STUB_GH_ON_GRAPHQL_SCRIPT" to twoStepPublicGqlHook.absolutePath
                )
                if (useJqOnly) {
                    extraEnv["PATH"] = createJqOnlyBinDir(env, "r25_p2_8_dl_ok").absolutePath
                }

                val res = runLocalCiRelease(
                    env,
                    ghReleaseState = "missing",
                    "v1.0.0",
                    "--skip-tests",
                    "--allow-debug-sign",
                    "--publish",
                    "--confirm-exclusive-writer",
                    extraEnv = extraEnv
                )

                assertNotEquals("CRITICAL P2-8 (dl_ok, $mode): Inherited download proof MUST NOT bypass GraphQL size check:\n${res.output}", 0, res.exitCode)
                assertFalse("CRITICAL P2-8 (dl_ok, $mode): MUST NEVER print 本机发版完成:\n${res.output}", res.output.contains("本机发版完成"))
                assertTrue(
                    "CRITICAL P2-8 (dl_ok, $mode): Expected byte-size mismatch on post-download GraphQL + read-only live diagnosis:\n${res.output}",
                    res.output.contains("字节大小不匹配") &&
                        res.output.contains("999999") &&
                        res.output.contains("[UNKNOWN]") &&
                        res.output.contains("size_conflict")
                )
                val ghLines = env.ghLog.readLines()
                assertEquals("Expected 2 GraphQL calls (pre-dl + post-dl) ($mode)", 2, ghLines.count { it.contains("api graphql") })
                assertTrue("Expected APK (501) by-ID download between GQL #1 and GQL #2 ($mode)", ghLines.any { it.contains("releases/assets/501") })
                assertFalse("MUST NEVER print -F draft=true retract command (dl_ok, $mode):\n${res.output}", res.output.contains("-F draft=true"))
            }

            // Subcase C: `download_and_verify_created_asset_by_id` validates exact byte count BEFORE SHA-256!
            run {
                val env = createIsolatedRepo()
                val releaseStateFile = File(env.repoDir.parentFile, "r25_p2_8_dl_sz_${mode}_state.txt").apply { writeText("missing\n") }
                val metaFile = File(env.repoDir.parentFile, "r25_p2_8_dl_sz_${mode}_meta.txt").apply { writeText("REL_100|100|true\n") }
                val assetsStateFile = File(env.repoDir.parentFile, "r25_p2_8_dl_sz_${mode}_assets.txt")
                val origBackup = File(env.repoDir.parentFile, "r25_p2_8_dl_sz_${mode}_orig.txt")
                val overrideDir = tempFolder.newFolder("r25_p2_8_dl_sz_ov_${mode}_${System.nanoTime()}")
                File(overrideDir, "501").writeBytes("SHORT_BYTES\n".toByteArray())

                val stripApkDigestOnGqlHook = File(env.binDir, "r25_p2_8_dl_sz_gql_${mode}.sh").apply {
                    writeText(
                        """
                        #!/usr/bin/env bash
                        set -euo pipefail
                        cp -f "${'$'}2" "${origBackup.absolutePath}"
                        awk -F'|' 'BEGIN{OFS="|"} ${'$'}2 == "501" {${'$'}5 = ""} {print}' "${origBackup.absolutePath}" > "${'$'}2.tmp"
                        mv "${'$'}2.tmp" "${'$'}2"
                        """.trimIndent()
                    )
                    setExecutable(true)
                }

                val extraEnv = mutableMapOf(
                    "STUB_GH_RELEASE_STATE_FILE" to releaseStateFile.absolutePath,
                    "STUB_GH_RELEASE_META_FILE" to metaFile.absolutePath,
                    "STUB_GH_ASSETS_STATE_FILE" to assetsStateFile.absolutePath,
                    "STUB_GH_ON_GRAPHQL_SCRIPT" to stripApkDigestOnGqlHook.absolutePath,
                    "STUB_GH_ASSET_BYTES_OVERRIDE_DIR" to overrideDir.absolutePath
                )
                if (useJqOnly) {
                    extraEnv["PATH"] = createJqOnlyBinDir(env, "r25_p2_8_dl_sz").absolutePath
                }

                val res = runLocalCiRelease(
                    env,
                    ghReleaseState = "missing",
                    "v1.0.0",
                    "--skip-tests",
                    "--allow-debug-sign",
                    "--publish",
                    "--confirm-exclusive-writer",
                    extraEnv = extraEnv
                )

                assertNotEquals("CRITICAL P2-8 (dl_sz, $mode): Wrong downloaded byte count MUST fail:\n${res.output}", 0, res.exitCode)
                assertFalse("CRITICAL P2-8 (dl_sz, $mode): MUST NEVER print 本机发版完成:\n${res.output}", res.output.contains("本机发版完成"))
                assertTrue(
                    "CRITICAL P2-8 (dl_sz, $mode): Expected downloaded byte-size mismatch diagnostic before SHA-256:\n${res.output}",
                    res.output.contains("下载复核") && res.output.contains("字节大小 (12)")
                )
            }

            // Subcase E: Positive control — full `--publish --confirm-exclusive-writer` with exact matching sizes exits 0 and prints 本机发版完成!
            run {
                val env = createIsolatedRepo()
                val releaseStateFile = File(env.repoDir.parentFile, "r25_p2_8_ok_${mode}_state.txt").apply { writeText("missing\n") }
                val metaFile = File(env.repoDir.parentFile, "r25_p2_8_ok_${mode}_meta.txt").apply { writeText("REL_100|100|true\n") }
                val assetsStateFile = File(env.repoDir.parentFile, "r25_p2_8_ok_${mode}_assets.txt")

                val extraEnv = mutableMapOf(
                    "STUB_GH_RELEASE_STATE_FILE" to releaseStateFile.absolutePath,
                    "STUB_GH_RELEASE_META_FILE" to metaFile.absolutePath,
                    "STUB_GH_ASSETS_STATE_FILE" to assetsStateFile.absolutePath
                )
                if (useJqOnly) {
                    extraEnv["PATH"] = createJqOnlyBinDir(env, "r25_p2_8_ok").absolutePath
                }

                val res = runLocalCiRelease(
                    env,
                    ghReleaseState = "missing",
                    "v1.0.0",
                    "--skip-tests",
                    "--allow-debug-sign",
                    "--publish",
                    "--confirm-exclusive-writer",
                    extraEnv = extraEnv
                )

                assertEquals(
                    "Control P2-8 (positive, $mode): Full --publish --confirm-exclusive-writer with exact matching sizes MUST exit 0:\n${res.output}",
                    0,
                    res.exitCode
                )
                assertTrue(
                    "Control P2-8 (positive, $mode): Expected 本机发版完成:\n${res.output}",
                    res.output.contains("本机发版完成：https://github.com/test/stream/releases/tag/v1.0.0")
                )
            }
        }

        // Subcase D: Direct Python3 unit verification of `parse_joint_graphql_verification` across ALL malformed size types
        // (matching the jq-only coverage in the jq fallback test: missing, null, bool, string, float 1234.5 & 1234.0, wrong int 999999)
        run {
            val scriptFile = locateLocalCiScript()
            val helperScript = File(tempFolder.root, "local_ci_py3_gql_size_${System.nanoTime()}.sh")
            helperScript.writeText(scriptFile.readLines().takeWhile { !it.startsWith("CMD=") }.joinToString("\n") + "\n")

            val commitSha = "1234567890abcdef1234567890abcdef12345678"
            val outerTagOid = "1111111111111111111111111111111111111111"
            val apkSha = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
            val shaSha = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"

            val py3Driver = """
                set -euo pipefail
                command -v python3 >/dev/null 2>&1
                source "${helperScript.absolutePath}"

                ok_gql='{"data":{"repository":{"ref":{"target":{"__typename":"Tag","oid":"$outerTagOid","target":{"__typename":"Commit","oid":"$commitSha"}}},"release":{"id":"REL_100","databaseId":100,"isDraft":false,"tagName":"v1.0.0","tagCommit":{"oid":"$commitSha"},"url":"https://github.com/test/stream/releases/tag/v1.0.0","apkAssets":{"totalCount":1,"pageInfo":{"hasNextPage":false},"nodes":[{"id":"RA_501","name":"PureStream-v1.0.0-universal-release.apk","size":1234,"digest":"sha256:$apkSha"}]},"shaAssets":{"totalCount":1,"pageInfo":{"hasNextPage":false},"nodes":[{"id":"RA_502","name":"PureStream-v1.0.0-universal-release.apk.sha256","size":96,"digest":"sha256:$shaSha"}]}}}}}'
                ok_out="${'$'}(parse_joint_graphql_verification "${'$'}ok_gql" "py3终态大小测试" "v1.0.0" "$commitSha" "$outerTagOid" "100" "REL_100" "PureStream-v1.0.0-universal-release.apk" "1234" "$apkSha" "RA_501" "false" "PureStream-v1.0.0-universal-release.apk.sha256" "96" "$shaSha" "RA_502" "false")"
                [[ "${'$'}ok_out" == ${'$'}'VERIFIED\tVERIFIED\thttps://github.com/test/stream/releases/tag/v1.0.0' ]]

                for bad_gql_apk in \
                  '{"id":"RA_501","name":"PureStream-v1.0.0-universal-release.apk","size":999999,"digest":"sha256:$apkSha"}' \
                  '{"id":"RA_501","name":"PureStream-v1.0.0-universal-release.apk","digest":"sha256:$apkSha"}' \
                  '{"id":"RA_501","name":"PureStream-v1.0.0-universal-release.apk","size":null,"digest":"sha256:$apkSha"}' \
                  '{"id":"RA_501","name":"PureStream-v1.0.0-universal-release.apk","size":true,"digest":"sha256:$apkSha"}' \
                  '{"id":"RA_501","name":"PureStream-v1.0.0-universal-release.apk","size":false,"digest":"sha256:$apkSha"}' \
                  '{"id":"RA_501","name":"PureStream-v1.0.0-universal-release.apk","size":"1234","digest":"sha256:$apkSha"}' \
                  '{"id":"RA_501","name":"PureStream-v1.0.0-universal-release.apk","size":1234.5,"digest":"sha256:$apkSha"}' \
                  '{"id":"RA_501","name":"PureStream-v1.0.0-universal-release.apk","size":1234.0,"digest":"sha256:$apkSha"}' \
                  '{"id":"RA_501","name":"PureStream-v1.0.0-universal-release.apk","size":999999}'; do
                  bad_gql='{"data":{"repository":{"ref":{"target":{"__typename":"Tag","oid":"$outerTagOid","target":{"__typename":"Commit","oid":"$commitSha"}}},"release":{"id":"REL_100","databaseId":100,"isDraft":false,"tagName":"v1.0.0","tagCommit":{"oid":"$commitSha"},"url":"https://github.com/test/stream/releases/tag/v1.0.0","apkAssets":{"totalCount":1,"pageInfo":{"hasNextPage":false},"nodes":['"${'$'}bad_gql_apk"']},"shaAssets":{"totalCount":1,"pageInfo":{"hasNextPage":false},"nodes":[{"id":"RA_502","name":"PureStream-v1.0.0-universal-release.apk.sha256","size":96,"digest":"sha256:$shaSha"}]}}}}}'
                  if parse_joint_graphql_verification "${'$'}bad_gql" "py3终态大小测试" "v1.0.0" "$commitSha" "$outerTagOid" "100" "REL_100" "PureStream-v1.0.0-universal-release.apk" "1234" "$apkSha" "RA_501" "true" "PureStream-v1.0.0-universal-release.apk.sha256" "96" "$shaSha" "RA_502" "true" >/dev/null 2>&1; then
                    echo "FAIL: python3 parse_joint_graphql_verification must reject bad size: ${'$'}bad_gql_apk" >&2
                    exit 94
                  fi
                  err="${'$'}(parse_joint_graphql_verification "${'$'}bad_gql" "py3终态大小测试" "v1.0.0" "$commitSha" "$outerTagOid" "100" "REL_100" "PureStream-v1.0.0-universal-release.apk" "1234" "$apkSha" "RA_501" "true" "PureStream-v1.0.0-universal-release.apk.sha256" "96" "$shaSha" "RA_502" "true" 2>&1 || true)"
                  grep -Fq "字节大小不匹配" <<<"${'$'}err"
                done

                echo "PY3_GQL_SIZE_ALL_OK"
            """.trimIndent()

            val res = runExec(tempFolder.root, listOf("bash", "-c", py3Driver))
            assertEquals("Expected python3 direct parse_joint_graphql_verification size tests to pass:\n${res.output}", 0, res.exitCode)
            assertTrue("Expected PY3_GQL_SIZE_ALL_OK marker:\n${res.output}", res.output.contains("PY3_GQL_SIZE_ALL_OK"))
        }
    }

    @Test
    fun `strict JSON integer parsing rejects scientific notation sizes and preserves strings across all verification and paginated merge helpers in both python3 and jq modes`() {
        // Exact Codex Round 25 Finding #4 P2-2 Repro across BOTH python3 AND jq-only PATH:
        // jq 1.7.1-apple normalizes scientific-notation JSON numbers (`1.234e3`, `1234e0`, `1234E+0`,
        // `12340e-1`, etc.) to integer `1234` during standard parsing or `jq -s add` pagination merging.
        // Verify that EVERY parser + `merge_json_array_files` rejects ALL scientific/decimal size tokens
        // (and scientific IDs/totalCount) in BOTH python3 AND jq-only modes, while keeping strings
        // containing escaped quotes, backslashes, and scientific numbers (`"body": "release \"1.234e3\" 1234e0 \\\"1234.0\\\""`)
        // 100% intact and ACCEPTED when `size` is a valid plain integer (`1234`)!
        val jqPath = runExec(tempFolder.root, listOf("which", "jq")).output.trim()
        assertTrue("Expected jq to be installed on local CI host, got: $jqPath", jqPath.isNotEmpty() && File(jqPath).canExecute())

        val scriptFile = locateLocalCiScript()
        val helperScript = File(tempFolder.root, "local_ci_r26_strict_int_${System.nanoTime()}.sh")
        helperScript.writeText(scriptFile.readLines().takeWhile { !it.startsWith("CMD=") }.joinToString("\n") + "\n")

        val commitSha = "1234567890abcdef1234567890abcdef12345678"
        val outerTagOid = "1111111111111111111111111111111111111111"
        val apkSha = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
        val shaSha = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"
        val wrongSha = "ffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff"

        for (useJqOnly in listOf(false, true)) {
            val mode = if (useJqOnly) "jq" else "py3"
            val workDir = tempFolder.newFolder("r26_strict_int_${mode}_${System.nanoTime()}")
            val execEnv = mutableMapOf<String, String>()
            var bashBin = "bash"
            if (useJqOnly) {
                val jqOnlyBin = tempFolder.newFolder("r26_strict_jq_bin_${System.nanoTime()}")
                for (tool in listOf("bash", "jq", "sed", "awk", "grep", "cat", "tr", "mktemp", "rm", "mv", "cp", "cut", "head", "tail", "wc", "sort", "dirname", "basename", "chmod", "env", "git")) {
                    val resolved = runExec(tempFolder.root, listOf("which", tool)).output.trim()
                    if (resolved.isNotEmpty() && File(resolved).exists()) {
                        java.nio.file.Files.createSymbolicLink(
                            File(jqOnlyBin, tool).toPath(),
                            File(resolved).toPath()
                        )
                    }
                }
                execEnv["PATH"] = jqOnlyBin.absolutePath
                bashBin = File(jqOnlyBin, "bash").absolutePath
            }

            val modePrecondition = if (useJqOnly) {
                """
                if command -v python3 >/dev/null 2>&1; then
                  echo "FAIL: python3 must be hidden in jq-only strict int test" >&2
                  exit 99
                fi
                """.trimIndent()
            } else {
                """
                command -v python3 >/dev/null 2>&1
                """.trimIndent()
            }

            // Extra non-RFC-8259 malformed tokens that jq's lenient parser would normally accept as integers!
            val extraNonRfcCheck = if (useJqOnly) {
                """
                for non_rfc_tok in 1234. 1234.e0 1234.E+0 +1234 +1234e0 01234 01234e0 NaN Infinity; do
                  malformed_gql='{"data":{"repository":{"ref":{"target":{"__typename":"Tag","oid":"$outerTagOid","target":{"__typename":"Commit","oid":"$commitSha"}}},"release":{"id":"REL_100","databaseId":100,"isDraft":false,"tagName":"v1.0.0","tagCommit":{"oid":"$commitSha"},"url":"https://github.com/test/stream/releases/tag/v1.0.0","apkAssets":{"totalCount":1,"pageInfo":{"hasNextPage":false},"nodes":[{"id":"RA_501","name":"PureStream-v1.0.0-universal-release.apk","size":'"${'$'}non_rfc_tok"',"digest":"sha256:$apkSha"}]},"shaAssets":{"totalCount":1,"pageInfo":{"hasNextPage":false},"nodes":[{"id":"RA_502","name":"PureStream-v1.0.0-universal-release.apk.sha256","size":96,"digest":"sha256:$shaSha"}]}}}}}'
                  if parse_joint_graphql_verification "${'$'}malformed_gql" "jq非标准JSON测试" "v1.0.0" "$commitSha" "$outerTagOid" "100" "REL_100" "PureStream-v1.0.0-universal-release.apk" "1234" "$apkSha" "RA_501" "true" "PureStream-v1.0.0-universal-release.apk.sha256" "96" "$shaSha" "RA_502" "true" >/dev/null 2>&1; then
                    echo "FAIL: jq must reject non-RFC-8259 numeric token: ${'$'}non_rfc_tok" >&2
                    exit 97
                  fi
                  malformed_live='{"id":100,"node_id":"REL_100","draft":false,"tag_name":"v1.0.0","html_url":"https://github.com/test/stream/releases/tag/v1.0.0","assets":[{"id":501,"node_id":"RA_501","name":"PureStream-v1.0.0-universal-release.apk","size":'"${'$'}non_rfc_tok"',"digest":"sha256:$apkSha"},{"id":502,"node_id":"RA_502","name":"PureStream-v1.0.0-universal-release.apk.sha256","size":96,"digest":"sha256:$shaSha"}]}'
                  malformed_live_out="${'$'}(evaluate_live_release_rest_json "${'$'}malformed_live" "100" "REL_100" "v1.0.0" "PureStream-v1.0.0-universal-release.apk" "501" "RA_501" "1234" "$apkSha" "true" "PureStream-v1.0.0-universal-release.apk.sha256" "502" "RA_502" "96" "$shaSha" "true")"
                  [[ "${'$'}(printf '%s\n' "${'$'}malformed_live_out" | sed -n '1p')" == "UNKNOWN" ]]
                done
                """.trimIndent()
            } else {
                ""
            }

            val driver = """
                set -euo pipefail
                $modePrecondition
                source "${helperScript.absolutePath}"

                # 1. STRING-SAFETY CONTROLS across ALL 7 paths (including multi-line + multi-page merge!):
                # Valid integer sizes (1234 / 96) alongside escaped quotes, backslashes, UTF-8, scientific notation
                # INSIDE JSON strings, AND unrelated float field ("ratio": 0.5) MUST be ACCEPTED!
                tricky_body='release \"1.234e3\" 1234e0 \\\"1234.0\\\" 1234E+0 流光直播 end\\'

                ctrl_pub_gql='{"data":{"repository":{"ref":{"target":{"__typename":"Tag","oid":"$outerTagOid","target":{"__typename":"Commit","oid":"$commitSha"}}},"release":{"id":"REL_100","databaseId":100,"isDraft":false,"tagName":"v1.0.0","tagCommit":{"oid":"$commitSha"},"url":"https://github.com/test/stream/releases/tag/v1.0.0","description":"'"${'$'}tricky_body"'","apkAssets":{"totalCount":1,"pageInfo":{"hasNextPage":false},"nodes":[{"id":"RA_501","name":"PureStream-v1.0.0-universal-release.apk","size":1234,"digest":"sha256:$apkSha"}]},"shaAssets":{"totalCount":1,"pageInfo":{"hasNextPage":false},"nodes":[{"id":"RA_502","name":"PureStream-v1.0.0-universal-release.apk.sha256","size":96,"digest":"sha256:$shaSha"}]}}}}}'
                ctrl_pub_out="${'$'}(parse_joint_graphql_verification "${'$'}ctrl_pub_gql" "字符串控制($mode)" "v1.0.0" "$commitSha" "$outerTagOid" "100" "REL_100" "PureStream-v1.0.0-universal-release.apk" "1234" "$apkSha" "RA_501" "false" "PureStream-v1.0.0-universal-release.apk.sha256" "96" "$shaSha" "RA_502" "false")"
                [[ "${'$'}ctrl_pub_out" == ${'$'}'VERIFIED\tVERIFIED\thttps://github.com/test/stream/releases/tag/v1.0.0' ]]

                ctrl_draft_gql='{"data":{"repository":{"ref":{"target":{"__typename":"Tag","oid":"$outerTagOid","target":{"__typename":"Commit","oid":"$commitSha"}}}},"node":{"__typename":"Release","id":"REL_100","databaseId":100,"isDraft":true,"tagName":"v1.0.0","url":"https://github.com/test/stream/releases/tag/v1.0.0","description":"'"${'$'}tricky_body"'","apkAssets":{"totalCount":1,"pageInfo":{"hasNextPage":false},"nodes":[{"id":"RA_501","name":"PureStream-v1.0.0-universal-release.apk","size":1234,"digest":"sha256:$apkSha"}]},"shaAssets":{"totalCount":1,"pageInfo":{"hasNextPage":false},"nodes":[{"id":"RA_502","name":"PureStream-v1.0.0-universal-release.apk.sha256","size":96,"digest":"sha256:$shaSha"}]}}}}'
                ctrl_draft_gql_out="${'$'}(parse_joint_draft_graphql_verification "${'$'}ctrl_draft_gql" "草稿GQL控制($mode)" "v1.0.0" "$commitSha" "$outerTagOid" "100" "REL_100" "PureStream-v1.0.0-universal-release.apk" "1234" "$apkSha" "RA_501" "false" "PureStream-v1.0.0-universal-release.apk.sha256" "96" "$shaSha" "RA_502" "false" "0")"
                [[ "${'$'}ctrl_draft_gql_out" == ${'$'}'VERIFIED_NODE\tVERIFIED\tVERIFIED\thttps://github.com/test/stream/releases/tag/v1.0.0' ]]

                ctrl_draft_rest='{"id":100,"node_id":"REL_100","draft":true,"tag_name":"v1.0.0","body":"'"${'$'}tricky_body"'","ratio":0.5,"assets":[{"id":501,"node_id":"RA_501","name":"PureStream-v1.0.0-universal-release.apk","size":1234,"digest":"sha256:$apkSha","label":"'"${'$'}tricky_body"'"},{"id":502,"node_id":"RA_502","name":"PureStream-v1.0.0-universal-release.apk.sha256","size":96,"digest":"sha256:$shaSha"}]}'
                ctrl_draft_rest_out="${'$'}(verify_draft_release_rest_json "${'$'}ctrl_draft_rest" "草稿REST控制($mode)" "v1.0.0" "100" "REL_100" "PureStream-v1.0.0-universal-release.apk" "501" "RA_501" "1234" "$apkSha" "false" "PureStream-v1.0.0-universal-release.apk.sha256" "502" "RA_502" "96" "$shaSha" "false")"
                [[ "${'$'}ctrl_draft_rest_out" == ${'$'}'VERIFIED\tVERIFIED' ]]

                ctrl_patch_rest='{"id":100,"node_id":"REL_100","draft":false,"tag_name":"v1.0.0","body":"'"${'$'}tricky_body"'","assets":[{"id":501,"node_id":"RA_501","name":"PureStream-v1.0.0-universal-release.apk","size":1234,"digest":"sha256:$apkSha"},{"id":502,"node_id":"RA_502","name":"PureStream-v1.0.0-universal-release.apk.sha256","size":96,"digest":"sha256:$shaSha"}]}'
                verify_published_release_patch_assets_if_present "${'$'}ctrl_patch_rest" "PATCH控制($mode)" "v1.0.0" "100" "PureStream-v1.0.0-universal-release.apk" "501" "RA_501" "1234" "$apkSha" "PureStream-v1.0.0-universal-release.apk.sha256" "502" "RA_502" "96" "$shaSha"

                ctrl_live_rest='{"id":100,"node_id":"REL_100","draft":false,"tag_name":"v1.0.0","html_url":"https://github.com/test/stream/releases/tag/v1.0.0","body":"'"${'$'}tricky_body"'","ratio":0.5,"assets":[{"id":501,"node_id":"RA_501","name":"PureStream-v1.0.0-universal-release.apk","size":1234,"digest":"sha256:$apkSha","label":"'"${'$'}tricky_body"'"},{"id":502,"node_id":"RA_502","name":"PureStream-v1.0.0-universal-release.apk.sha256","size":96,"digest":"sha256:$shaSha"}]}'
                ctrl_live_out="${'$'}(evaluate_live_release_rest_json "${'$'}ctrl_live_rest" "100" "REL_100" "v1.0.0" "PureStream-v1.0.0-universal-release.apk" "501" "RA_501" "1234" "$apkSha" "false" "PureStream-v1.0.0-universal-release.apk.sha256" "502" "RA_502" "96" "$shaSha" "false")"
                [[ "${'$'}(printf '%s\n' "${'$'}ctrl_live_out" | sed -n '1p')" == "PUBLIC_INTACT" ]]
                [[ "${'$'}(printf '%s\n' "${'$'}ctrl_live_out" | sed -n '2p')" == "VERIFIED" ]]
                [[ "${'$'}(printf '%s\n' "${'$'}ctrl_live_out" | sed -n '3p')" == "VERIFIED" ]]

                # Multi-line + multi-page merge string-safety control
                page1="${workDir.absolutePath}/ctrl_page1.json"
                page2="${workDir.absolutePath}/ctrl_page2.json"
                merged="${workDir.absolutePath}/ctrl_merged.json"
                cat <<EOF > "${'$'}page1"
[
  {
    "id": 701,
    "node_id": "RA_701",
    "name": "filler.bin",
    "size": 10,
    "ratio": 0.5,
    "label": "${'$'}tricky_body"
  },
  {
    "id": 501,
    "node_id": "RA_501",
    "name": "PureStream-v1.0.0-universal-release.apk",
    "size": 1234,
    "digest": "sha256:$apkSha",
    "label": "${'$'}tricky_body"
  }
]
EOF
                cat <<EOF > "${'$'}page2"
[
  {
    "id": 502,
    "node_id": "RA_502",
    "name": "PureStream-v1.0.0-universal-release.apk.sha256",
    "size": 96,
    "digest": "sha256:$shaSha"
  }
]
EOF
                [[ "${'$'}(json_array_length_from_file "${'$'}page1")" == "2" ]]
                [[ "${'$'}(json_array_length_from_file "${'$'}page2")" == "1" ]]
                merge_json_array_files "${'$'}merged" "${'$'}page1" "${'$'}page2"
                ctrl_arr_out="${'$'}(evaluate_live_assets_array_json "${'$'}merged" "false" "PureStream-v1.0.0-universal-release.apk" "501" "RA_501" "1234" "$apkSha" "false" "PureStream-v1.0.0-universal-release.apk.sha256" "502" "RA_502" "96" "$shaSha" "false")"
                [[ "${'$'}(printf '%s\n' "${'$'}ctrl_arr_out" | sed -n '1p')" == "PUBLIC_INTACT" ]]
                [[ "${'$'}(printf '%s\n' "${'$'}ctrl_arr_out" | sed -n '2p')" == "VERIFIED" ]]
                [[ "${'$'}(printf '%s\n' "${'$'}ctrl_arr_out" | sed -n '3p')" == "VERIFIED" ]]

                # 2. ADVERSARIAL SCIENTIFIC & DECIMAL SIZE TOKENS across ALL 7 paths!
                for sci_tok in 1.234e3 1.234E3 1.234e+3 1234e0 1234E0 1234e+0 1234e-0 12340e-1 1234.0 1234.5 0e0 -0e0; do
                  # 2a. parse_joint_graphql_verification (matching digest + already_dl_ok=true MUST STILL REJECT!)
                  bad_pub_gql='{"data":{"repository":{"ref":{"target":{"__typename":"Tag","oid":"$outerTagOid","target":{"__typename":"Commit","oid":"$commitSha"}}},"release":{"id":"REL_100","databaseId":100,"isDraft":false,"tagName":"v1.0.0","tagCommit":{"oid":"$commitSha"},"url":"https://github.com/test/stream/releases/tag/v1.0.0","apkAssets":{"totalCount":1,"pageInfo":{"hasNextPage":false},"nodes":[{"id":"RA_501","name":"PureStream-v1.0.0-universal-release.apk","size":'"${'$'}sci_tok"',"digest":"sha256:$apkSha"}]},"shaAssets":{"totalCount":1,"pageInfo":{"hasNextPage":false},"nodes":[{"id":"RA_502","name":"PureStream-v1.0.0-universal-release.apk.sha256","size":96,"digest":"sha256:$shaSha"}]}}}}}'
                  set +e
                  pub_err="${'$'}(parse_joint_graphql_verification "${'$'}bad_pub_gql" "科学计数法GQL($mode)" "v1.0.0" "$commitSha" "$outerTagOid" "100" "REL_100" "PureStream-v1.0.0-universal-release.apk" "1234" "$apkSha" "RA_501" "true" "PureStream-v1.0.0-universal-release.apk.sha256" "96" "$shaSha" "RA_502" "true" 2>&1)"
                  pub_rc=$?
                  set -e
                  if [[ "${'$'}pub_rc" -ne 2 ]]; then
                    echo "FAIL ($mode): parse_joint_graphql_verification must exit 2 for size=${'$'}sci_tok, got rc=${'$'}pub_rc out=${'$'}pub_err" >&2
                    exit 91
                  fi
                  grep -Fq "字节大小不匹配" <<<"${'$'}pub_err"

                  # 2b. parse_joint_draft_graphql_verification
                  bad_draft_gql='{"data":{"repository":{"ref":{"target":{"__typename":"Tag","oid":"$outerTagOid","target":{"__typename":"Commit","oid":"$commitSha"}}}},"node":{"__typename":"Release","id":"REL_100","databaseId":100,"isDraft":true,"tagName":"v1.0.0","url":"https://github.com/test/stream/releases/tag/v1.0.0","apkAssets":{"totalCount":1,"pageInfo":{"hasNextPage":false},"nodes":[{"id":"RA_501","name":"PureStream-v1.0.0-universal-release.apk","size":'"${'$'}sci_tok"',"digest":"sha256:$apkSha"}]},"shaAssets":{"totalCount":1,"pageInfo":{"hasNextPage":false},"nodes":[{"id":"RA_502","name":"PureStream-v1.0.0-universal-release.apk.sha256","size":96,"digest":"sha256:$shaSha"}]}}}}'
                  if parse_joint_draft_graphql_verification "${'$'}bad_draft_gql" "科学计数法草稿GQL($mode)" "v1.0.0" "$commitSha" "$outerTagOid" "100" "REL_100" "PureStream-v1.0.0-universal-release.apk" "1234" "$apkSha" "RA_501" "true" "PureStream-v1.0.0-universal-release.apk.sha256" "96" "$shaSha" "RA_502" "true" "0" >/dev/null 2>&1; then
                    echo "FAIL ($mode): parse_joint_draft_graphql_verification must reject size=${'$'}sci_tok" >&2
                    exit 92
                  fi

                  # 2c. verify_draft_release_rest_json
                  bad_draft_rest='{"id":100,"node_id":"REL_100","draft":true,"tag_name":"v1.0.0","assets":[{"id":501,"node_id":"RA_501","name":"PureStream-v1.0.0-universal-release.apk","size":'"${'$'}sci_tok"',"digest":"sha256:$apkSha"},{"id":502,"node_id":"RA_502","name":"PureStream-v1.0.0-universal-release.apk.sha256","size":96,"digest":"sha256:$shaSha"}]}'
                  if verify_draft_release_rest_json "${'$'}bad_draft_rest" "科学计数法草稿REST($mode)" "v1.0.0" "100" "REL_100" "PureStream-v1.0.0-universal-release.apk" "501" "RA_501" "1234" "$apkSha" "true" "PureStream-v1.0.0-universal-release.apk.sha256" "502" "RA_502" "96" "$shaSha" "true" >/dev/null 2>&1; then
                    echo "FAIL ($mode): verify_draft_release_rest_json must reject size=${'$'}sci_tok" >&2
                    exit 93
                  fi

                  # 2d. verify_published_release_patch_assets_if_present
                  bad_patch_rest='{"id":100,"node_id":"REL_100","draft":false,"tag_name":"v1.0.0","assets":[{"id":501,"node_id":"RA_501","name":"PureStream-v1.0.0-universal-release.apk","size":'"${'$'}sci_tok"',"digest":"sha256:$apkSha"},{"id":502,"node_id":"RA_502","name":"PureStream-v1.0.0-universal-release.apk.sha256","size":96,"digest":"sha256:$shaSha"}]}'
                  if verify_published_release_patch_assets_if_present "${'$'}bad_patch_rest" "科学计数法PATCH($mode)" "v1.0.0" "100" "PureStream-v1.0.0-universal-release.apk" "501" "RA_501" "1234" "$apkSha" "PureStream-v1.0.0-universal-release.apk.sha256" "502" "RA_502" "96" "$shaSha" >/dev/null 2>&1; then
                    echo "FAIL ($mode): verify_published_release_patch_assets_if_present must reject size=${'$'}sci_tok" >&2
                    exit 94
                  fi

                  # 2e. evaluate_live_release_rest_json (BOTH matching digest AND wrong digest -> MUST emit UNKNOWN / SIZE_CONFLICT!)
                  for test_digest in "$apkSha" "$wrongSha"; do
                    bad_live_rest='{"id":100,"node_id":"REL_100","draft":false,"tag_name":"v1.0.0","html_url":"https://github.com/test/stream/releases/tag/v1.0.0","assets":[{"id":501,"node_id":"RA_501","name":"PureStream-v1.0.0-universal-release.apk","size":'"${'$'}sci_tok"',"digest":"sha256:'"${'$'}test_digest"'"},{"id":502,"node_id":"RA_502","name":"PureStream-v1.0.0-universal-release.apk.sha256","size":96,"digest":"sha256:$shaSha"}]}'
                    bad_live_out="${'$'}(evaluate_live_release_rest_json "${'$'}bad_live_rest" "100" "REL_100" "v1.0.0" "PureStream-v1.0.0-universal-release.apk" "501" "RA_501" "1234" "$apkSha" "true" "PureStream-v1.0.0-universal-release.apk.sha256" "502" "RA_502" "96" "$shaSha" "true")"
                    [[ "${'$'}(printf '%s\n' "${'$'}bad_live_out" | sed -n '1p')" == "UNKNOWN" ]]
                    [[ "${'$'}(printf '%s\n' "${'$'}bad_live_out" | sed -n '2p')" == "SIZE_CONFLICT" ]]
                    grep -Fq "size_conflict" <<<"${'$'}(printf '%s\n' "${'$'}bad_live_out" | sed -n '6p')"
                  done

                  # 2f. merge_json_array_files (2 pages, multi-line!) + evaluate_live_assets_array_json -> MUST preserve non-int spelling and emit UNKNOWN / SIZE_CONFLICT!
                  bad_p1="${workDir.absolutePath}/bad_p1.json"
                  bad_p2="${workDir.absolutePath}/bad_p2.json"
                  bad_merged="${workDir.absolutePath}/bad_merged.json"
                  cat <<EOF > "${'$'}bad_p1"
[
  {
    "id": 701,
    "node_id": "RA_701",
    "name": "filler.bin",
    "size": 10,
    "label": "${'$'}tricky_body"
  }
]
EOF
                  cat <<EOF > "${'$'}bad_p2"
[
  {
    "id": 501,
    "node_id": "RA_501",
    "name": "PureStream-v1.0.0-universal-release.apk",
    "size": ${'$'}sci_tok,
    "digest": "sha256:$apkSha"
  },
  {
    "id": 502,
    "node_id": "RA_502",
    "name": "PureStream-v1.0.0-universal-release.apk.sha256",
    "size": 96,
    "digest": "sha256:$shaSha"
  }
]
EOF
                  merge_json_array_files "${'$'}bad_merged" "${'$'}bad_p1" "${'$'}bad_p2"
                  bad_arr_out="${'$'}(evaluate_live_assets_array_json "${'$'}bad_merged" "false" "PureStream-v1.0.0-universal-release.apk" "501" "RA_501" "1234" "$apkSha" "true" "PureStream-v1.0.0-universal-release.apk.sha256" "502" "RA_502" "96" "$shaSha" "true")"
                  [[ "${'$'}(printf '%s\n' "${'$'}bad_arr_out" | sed -n '1p')" == "UNKNOWN" ]]
                  [[ "${'$'}(printf '%s\n' "${'$'}bad_arr_out" | sed -n '2p')" == "SIZE_CONFLICT" ]]
                  grep -Fq "size_conflict" <<<"${'$'}(printf '%s\n' "${'$'}bad_arr_out" | sed -n '4p')"
                done

                # 3. Scientific-notation databaseId (100e0), asset id (501e0), and totalCount (1e0 / 1.0) MUST ALSO be rejected!
                sci_dbid_gql='{"data":{"repository":{"ref":{"target":{"__typename":"Tag","oid":"$outerTagOid","target":{"__typename":"Commit","oid":"$commitSha"}}},"release":{"id":"REL_100","databaseId":100e0,"isDraft":false,"tagName":"v1.0.0","tagCommit":{"oid":"$commitSha"},"url":"https://github.com/test/stream/releases/tag/v1.0.0","apkAssets":{"totalCount":1,"pageInfo":{"hasNextPage":false},"nodes":[{"id":"RA_501","name":"PureStream-v1.0.0-universal-release.apk","size":1234,"digest":"sha256:$apkSha"}]},"shaAssets":{"totalCount":1,"pageInfo":{"hasNextPage":false},"nodes":[{"id":"RA_502","name":"PureStream-v1.0.0-universal-release.apk.sha256","size":96,"digest":"sha256:$shaSha"}]}}}}}'
                if parse_joint_graphql_verification "${'$'}sci_dbid_gql" "科学databaseId($mode)" "v1.0.0" "$commitSha" "$outerTagOid" "100" "REL_100" "PureStream-v1.0.0-universal-release.apk" "1234" "$apkSha" "RA_501" "false" "PureStream-v1.0.0-universal-release.apk.sha256" "96" "$shaSha" "RA_502" "false" >/dev/null 2>&1; then
                  echo "FAIL ($mode): parse_joint_graphql_verification must reject databaseId=100e0" >&2
                  exit 95
                fi
                for sci_tc in 1e0 1.0; do
                  sci_tc_gql='{"data":{"repository":{"ref":{"target":{"__typename":"Tag","oid":"$outerTagOid","target":{"__typename":"Commit","oid":"$commitSha"}}},"release":{"id":"REL_100","databaseId":100,"isDraft":false,"tagName":"v1.0.0","tagCommit":{"oid":"$commitSha"},"url":"https://github.com/test/stream/releases/tag/v1.0.0","apkAssets":{"totalCount":'"${'$'}sci_tc"',"pageInfo":{"hasNextPage":false},"nodes":[{"id":"RA_501","name":"PureStream-v1.0.0-universal-release.apk","size":1234,"digest":"sha256:$apkSha"}]},"shaAssets":{"totalCount":1,"pageInfo":{"hasNextPage":false},"nodes":[{"id":"RA_502","name":"PureStream-v1.0.0-universal-release.apk.sha256","size":96,"digest":"sha256:$shaSha"}]}}}}}'
                  if parse_joint_graphql_verification "${'$'}sci_tc_gql" "科学totalCount($mode)" "v1.0.0" "$commitSha" "$outerTagOid" "100" "REL_100" "PureStream-v1.0.0-universal-release.apk" "1234" "$apkSha" "RA_501" "false" "PureStream-v1.0.0-universal-release.apk.sha256" "96" "$shaSha" "RA_502" "false" >/dev/null 2>&1; then
                    echo "FAIL ($mode): parse_joint_graphql_verification must reject totalCount=${'$'}sci_tc" >&2
                    exit 96
                  fi
                done
                sci_aid_live='{"id":100,"node_id":"REL_100","draft":false,"tag_name":"v1.0.0","html_url":"https://github.com/test/stream/releases/tag/v1.0.0","assets":[{"id":501e0,"node_id":"RA_501","name":"PureStream-v1.0.0-universal-release.apk","size":1234,"digest":"sha256:$apkSha"},{"id":502,"node_id":"RA_502","name":"PureStream-v1.0.0-universal-release.apk.sha256","size":96,"digest":"sha256:$shaSha"}]}'
                sci_aid_out="${'$'}(evaluate_live_release_rest_json "${'$'}sci_aid_live" "100" "REL_100" "v1.0.0" "PureStream-v1.0.0-universal-release.apk" "501" "RA_501" "1234" "$apkSha" "false" "PureStream-v1.0.0-universal-release.apk.sha256" "502" "RA_502" "96" "$shaSha" "false")"
                [[ "${'$'}(printf '%s\n' "${'$'}sci_aid_out" | sed -n '1p')" == "PUBLIC_INCOMPLETE" ]]
                [[ "${'$'}(printf '%s\n' "${'$'}sci_aid_out" | sed -n '2p')" == "MISMATCH" ]]

                $extraNonRfcCheck

                echo "R26_STRICT_INT_ALL_OK_$mode"
            """.trimIndent()

            val res = runExec(
                workDir = workDir,
                command = listOf(bashBin, "-c", driver),
                extraEnv = execEnv
            )
            assertEquals("Expected strict JSON integer parsing tests ($mode) to pass:\n${res.output}", 0, res.exitCode)
            assertTrue("Expected R26_STRICT_INT_ALL_OK_$mode marker:\n${res.output}", res.output.contains("R26_STRICT_INT_ALL_OK_$mode"))
        }
    }

    @Test
    fun `release end-to-end public GraphQL and post-publish live diagnosis reject scientific-notation size tokens in both python3 and jq modes`() {
        // End-to-end Codex Round 25 Finding #4 P2-2 Repro in BOTH python3 AND jq-only PATH:
        // The staged stub APK is exactly 20 bytes. Inject numerically-equivalent scientific-notation
        // JSON size tokens (`2e1`, `20e0`, `2.0e1`, `200e-1`) while keeping Release identity, asset ID,
        // `node_id`, `name`, and `digest` 100% valid:
        //   - Subcase A (Final public GraphQL): `size: 2e1` on public GraphQL -> MUST FAIL final
        //     verification, exit non-zero, NEVER print `"本机发版完成"`, and classify live `2e1` REST
        //     as `[UNKNOWN]` (`size_conflict`, ZERO `-F draft=true`)!
        //   - Subcase B (Direct live REST diagnosis after dropped publish PATCH 503): `size: 20e0` ->
        //     MUST classify as `[UNKNOWN]` (`size_conflict`, ZERO `PUBLIC_INTACT`, ZERO `-F draft=true`)!
        //   - Subcase C (Paginated live `/assets` merge + diagnosis after dropped publish PATCH 503):
        //     `size: 200e-1` across paginated `/assets` -> `merge_json_array_files` MUST preserve
        //     the non-integer token into `evaluate_live_assets_array_json` -> `[UNKNOWN]` (`size_conflict`,
        //     ZERO `PUBLIC_INTACT`, ZERO `PUBLIC_INCOMPLETE`, ZERO `-F draft=true`)!
        for (useJqOnly in listOf(false, true)) {
            val mode = if (useJqOnly) "jq" else "py3"

            // Subcase A: Final public GraphQL returns `size: 2e1` (matching numeric value 20, valid id/node_id/digest)
            run {
                val env = createIsolatedRepo()
                val releaseStateFile = File(env.repoDir.parentFile, "r26_e2e_gql_${mode}_state.txt").apply { writeText("missing\n") }
                val metaFile = File(env.repoDir.parentFile, "r26_e2e_gql_${mode}_meta.txt").apply { writeText("REL_100|100|true\n") }
                val assetsStateFile = File(env.repoDir.parentFile, "r26_e2e_gql_${mode}_assets.txt")

                val onGqlSciHook = File(env.binDir, "r26_e2e_gql_sci_${mode}.sh").apply {
                    writeText(
                        """
                        #!/usr/bin/env bash
                        set -euo pipefail
                        awk -F'|' 'BEGIN{OFS="|"} ${'$'}2 == "501" {${'$'}3 = "raw:2e1"} {print}' "${'$'}2" > "${'$'}2.tmp"
                        mv "${'$'}2.tmp" "${'$'}2"
                        """.trimIndent()
                    )
                    setExecutable(true)
                }

                val extraEnv = mutableMapOf(
                    "STUB_GH_RELEASE_STATE_FILE" to releaseStateFile.absolutePath,
                    "STUB_GH_RELEASE_META_FILE" to metaFile.absolutePath,
                    "STUB_GH_ASSETS_STATE_FILE" to assetsStateFile.absolutePath,
                    "STUB_GH_ON_GRAPHQL_SCRIPT" to onGqlSciHook.absolutePath
                )
                if (useJqOnly) {
                    extraEnv["PATH"] = createJqOnlyBinDir(env, "r26_e2e_gql").absolutePath
                }

                val res = runLocalCiRelease(
                    env,
                    ghReleaseState = "missing",
                    "v1.0.0",
                    "--skip-tests",
                    "--allow-debug-sign",
                    "--publish",
                    "--confirm-exclusive-writer",
                    extraEnv = extraEnv
                )

                assertNotEquals("CRITICAL P2-2 E2E (GraphQL 2e1, $mode): MUST exit non-zero:\n${res.output}", 0, res.exitCode)
                assertFalse("CRITICAL P2-2 E2E (GraphQL 2e1, $mode): MUST NEVER print 本机发版完成:\n${res.output}", res.output.contains("本机发版完成"))
                assertTrue(
                    "CRITICAL P2-2 E2E (GraphQL 2e1, $mode): Expected byte-size mismatch + [UNKNOWN] size_conflict live diagnosis:\n${res.output}",
                    res.output.contains("字节大小不匹配") &&
                        res.output.contains("发版终态原子 GraphQL 联合核查失败") &&
                        res.output.contains("[UNKNOWN]") &&
                        res.output.contains("size_conflict")
                )
                assertFalse("CRITICAL P2-2 E2E (GraphQL 2e1, $mode): MUST NEVER print PUBLIC_INTACT or -F draft=true:\n${res.output}", res.output.contains("PUBLIC_INTACT") || res.output.contains("-F draft=true"))
                val ghLines = env.ghLog.readLines()
                assertTrue("Expected GraphQL query to have executed ($mode)", ghLines.any { it.contains("api graphql") })
                assertEquals("Expected ONLY the 1 initial publish PATCH ($mode)", 1, ghLines.count { it.contains("api -X PATCH") })
                assertFalse("MUST NEVER send DELETE ($mode)", ghLines.any { it.contains("api -X DELETE") })
            }

            // Subcases B & C: Dropped publish PATCH (503) -> Direct live REST (`20e0`) AND Paginated `/assets` (`200e-1`)
            for (usePagination in listOf(false, true)) {
                val variant = if (usePagination) "paged_200e-1" else "direct_20e0"
                val rawTok = if (usePagination) "raw:200e-1" else "raw:20e0"
                val env = createIsolatedRepo()
                val releaseStateFile = File(env.repoDir.parentFile, "r26_e2e_${variant}_${mode}_state.txt").apply { writeText("missing\n") }
                val metaFile = File(env.repoDir.parentFile, "r26_e2e_${variant}_${mode}_meta.txt").apply { writeText("REL_100|100|true\n") }
                val assetsStateFile = File(env.repoDir.parentFile, "r26_e2e_${variant}_${mode}_assets.txt")

                val onPatchSciHook = File(env.binDir, "r26_e2e_${variant}_patch_${mode}.sh").apply {
                    writeText(
                        """
                        #!/usr/bin/env bash
                        set -euo pipefail
                        if [[ "${'$'}{3:-false}" == "false" ]]; then
                          awk -F'|' 'BEGIN{OFS="|"} ${'$'}2 == "501" {${'$'}3 = "$rawTok"} {print}' "${'$'}2" > "${'$'}2.tmp"
                          mv "${'$'}2.tmp" "${'$'}2"
                        fi
                        """.trimIndent()
                    )
                    setExecutable(true)
                }

                val extraEnv = mutableMapOf(
                    "STUB_GH_RELEASE_STATE_FILE" to releaseStateFile.absolutePath,
                    "STUB_GH_RELEASE_META_FILE" to metaFile.absolutePath,
                    "STUB_GH_ASSETS_STATE_FILE" to assetsStateFile.absolutePath,
                    "STUB_GH_ON_PATCH_SCRIPT" to onPatchSciHook.absolutePath,
                    "STUB_GH_PUBLISH_PATCH_DROP_AFTER_APPLY_CODE" to "503"
                )
                if (usePagination) {
                    extraEnv["STUB_GH_OMIT_PUBLIC_GET_RELEASE_ASSETS"] = "true"
                }
                if (useJqOnly) {
                    extraEnv["PATH"] = createJqOnlyBinDir(env, "r26_e2e_${variant}").absolutePath
                }

                val res = runLocalCiRelease(
                    env,
                    ghReleaseState = "missing",
                    "v1.0.0",
                    "--skip-tests",
                    "--allow-debug-sign",
                    "--publish",
                    "--confirm-exclusive-writer",
                    extraEnv = extraEnv
                )

                assertNotEquals("CRITICAL P2-2 E2E ($variant, $mode): MUST exit non-zero:\n${res.output}", 0, res.exitCode)
                if (usePagination) {
                    assertTrue(
                        "Expected paginated /assets query ($variant, $mode):\n${env.ghLog.readText()}",
                        env.ghLog.readText().contains("repos/test/stream/releases/100/assets?per_page=100&page=1")
                    )
                }
                assertTrue(
                    "CRITICAL P2-2 E2E ($variant, $mode): Scientific-notation size MUST classify as [UNKNOWN] with size_conflict and read-only guidance:\n${res.output}",
                    res.output.contains("[UNKNOWN]") &&
                        res.output.contains("size_conflict") &&
                        res.output.contains("gh api --hostname github.com repos/test/stream/releases/100")
                )
                assertFalse(
                    "CRITICAL P2-2 E2E ($variant, $mode): MUST NEVER classify scientific-notation size as PUBLIC_INTACT or '完整无误':\n${res.output}",
                    res.output.contains("PUBLIC_INTACT") || res.output.contains("完整无误")
                )
                assertFalse(
                    "CRITICAL P2-2 E2E ($variant, $mode): MUST NEVER classify scientific-notation size as PUBLIC_INCOMPLETE or print -F draft=true:\n${res.output}",
                    res.output.contains("PUBLIC_INCOMPLETE") || res.output.contains("-F draft=true")
                )
                val ghLines = env.ghLog.readLines()
                assertEquals("Expected ONLY the 1 initial publish PATCH ($variant, $mode)", 1, ghLines.count { it.contains("api -X PATCH") })
                assertFalse("MUST NEVER send DELETE ($variant, $mode)", ghLines.any { it.contains("api -X DELETE") })
            }
        }
    }

    @Test
    fun `strict RFC 8259 JSON parsing rejects NaN and Infinity constants and preserves string controls across all parsers and paginated merge in both python3 and jq modes`() {
        // Exact Codex Round 26 Finding #4 P2-3 Repro across BOTH python3 AND jq-only PATH:
        // Python's `json.load` accepts non-RFC-8259 `NaN`, `Infinity`, and `-Infinity` by default
        // (and `json.dump` defaults to `allow_nan=True`), whereas `jq` rejects them.
        // Verify BOTH `python3` and `jq` strictly reject `NaN`, `Infinity`, `-Infinity`, `+Infinity`,
        // `-NaN`, and `+NaN` in an unrelated field across EVERY verification, live-diagnostic,
        // pagination merge, and auxiliary JSON parser helper, while still accepting valid JSON
        // containing `"body": "note: NaN Infinity -Infinity"` inside JSON strings!
        val jqPath = runExec(tempFolder.root, listOf("which", "jq")).output.trim()
        assertTrue("Expected jq to be installed on local CI host, got: $jqPath", jqPath.isNotEmpty() && File(jqPath).canExecute())

        val scriptFile = locateLocalCiScript()
        val helperScript = File(tempFolder.root, "local_ci_r27_rfc8259_${System.nanoTime()}.sh")
        helperScript.writeText(scriptFile.readLines().takeWhile { !it.startsWith("CMD=") }.joinToString("\n") + "\n")

        val commitSha = "1234567890abcdef1234567890abcdef12345678"
        val outerTagOid = "1111111111111111111111111111111111111111"
        val apkSha = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
        val shaSha = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"

        for (useJqOnly in listOf(false, true)) {
            val mode = if (useJqOnly) "jq" else "py3"
            val workDir = tempFolder.newFolder("r27_rfc8259_${mode}_${System.nanoTime()}")
            val execEnv = mutableMapOf<String, String>()
            var bashBin = "bash"
            if (useJqOnly) {
                val jqOnlyBin = tempFolder.newFolder("r27_rfc8259_jq_bin_${System.nanoTime()}")
                for (tool in listOf("bash", "jq", "sed", "awk", "grep", "cat", "tr", "mktemp", "rm", "mv", "cp", "cut", "head", "tail", "wc", "sort", "dirname", "basename", "chmod", "env", "git")) {
                    val resolved = runExec(tempFolder.root, listOf("which", tool)).output.trim()
                    if (resolved.isNotEmpty() && File(resolved).exists()) {
                        java.nio.file.Files.createSymbolicLink(
                            File(jqOnlyBin, tool).toPath(),
                            File(resolved).toPath()
                        )
                    }
                }
                execEnv["PATH"] = jqOnlyBin.absolutePath
                bashBin = File(jqOnlyBin, "bash").absolutePath
            }

            val modePrecondition = if (useJqOnly) {
                """
                if command -v python3 >/dev/null 2>&1; then
                  echo "FAIL: python3 must be hidden in jq-only RFC 8259 test" >&2
                  exit 99
                fi
                """.trimIndent()
            } else {
                """
                command -v python3 >/dev/null 2>&1
                """.trimIndent()
            }

            val driver = """
                set -euo pipefail
                $modePrecondition
                source "${helperScript.absolutePath}"

                # 1. STRING-SAFETY POSITIVE CONTROL: "body": "note: NaN Infinity -Infinity" MUST PASS in BOTH py3 and jq!
                str_ctrl='note: NaN Infinity -Infinity \"NaN\" \"Infinity\" \"-Infinity\" +Infinity -NaN'

                ok_pub_gql='{"data":{"repository":{"ref":{"target":{"__typename":"Tag","oid":"$outerTagOid","target":{"__typename":"Commit","oid":"$commitSha"}}},"release":{"id":"REL_100","databaseId":100,"isDraft":false,"tagName":"v1.0.0","tagCommit":{"oid":"$commitSha"},"url":"https://github.com/test/stream/releases/tag/v1.0.0","body":"'"${'$'}str_ctrl"'","apkAssets":{"totalCount":1,"pageInfo":{"hasNextPage":false},"nodes":[{"id":"RA_501","name":"PureStream-v1.0.0-universal-release.apk","size":1234,"digest":"sha256:$apkSha"}]},"shaAssets":{"totalCount":1,"pageInfo":{"hasNextPage":false},"nodes":[{"id":"RA_502","name":"PureStream-v1.0.0-universal-release.apk.sha256","size":96,"digest":"sha256:$shaSha"}]}}}}}'
                ok_pub_out="${'$'}(parse_joint_graphql_verification "${'$'}ok_pub_gql" "字符串控制GQL($mode)" "v1.0.0" "$commitSha" "$outerTagOid" "100" "REL_100" "PureStream-v1.0.0-universal-release.apk" "1234" "$apkSha" "RA_501" "false" "PureStream-v1.0.0-universal-release.apk.sha256" "96" "$shaSha" "RA_502" "false")"
                [[ "${'$'}ok_pub_out" == ${'$'}'VERIFIED\tVERIFIED\thttps://github.com/test/stream/releases/tag/v1.0.0' ]]

                ok_draft_gql='{"data":{"repository":{"ref":{"target":{"__typename":"Tag","oid":"$outerTagOid","target":{"__typename":"Commit","oid":"$commitSha"}}}},"node":{"__typename":"Release","id":"REL_100","databaseId":100,"isDraft":true,"tagName":"v1.0.0","url":"https://github.com/test/stream/releases/tag/v1.0.0","body":"'"${'$'}str_ctrl"'","apkAssets":{"totalCount":1,"pageInfo":{"hasNextPage":false},"nodes":[{"id":"RA_501","name":"PureStream-v1.0.0-universal-release.apk","size":1234,"digest":"sha256:$apkSha"}]},"shaAssets":{"totalCount":1,"pageInfo":{"hasNextPage":false},"nodes":[{"id":"RA_502","name":"PureStream-v1.0.0-universal-release.apk.sha256","size":96,"digest":"sha256:$shaSha"}]}}}}'
                ok_draft_gql_out="${'$'}(parse_joint_draft_graphql_verification "${'$'}ok_draft_gql" "字符串控制草稿GQL($mode)" "v1.0.0" "$commitSha" "$outerTagOid" "100" "REL_100" "PureStream-v1.0.0-universal-release.apk" "1234" "$apkSha" "RA_501" "false" "PureStream-v1.0.0-universal-release.apk.sha256" "96" "$shaSha" "RA_502" "false" "0")"
                [[ "${'$'}ok_draft_gql_out" == ${'$'}'VERIFIED_NODE\tVERIFIED\tVERIFIED\thttps://github.com/test/stream/releases/tag/v1.0.0' ]]

                ok_draft_rest='{"id":100,"node_id":"REL_100","draft":true,"tag_name":"v1.0.0","body":"'"${'$'}str_ctrl"'","assets":[{"id":501,"node_id":"RA_501","name":"PureStream-v1.0.0-universal-release.apk","size":1234,"digest":"sha256:$apkSha"},{"id":502,"node_id":"RA_502","name":"PureStream-v1.0.0-universal-release.apk.sha256","size":96,"digest":"sha256:$shaSha"}]}'
                ok_draft_rest_out="${'$'}(verify_draft_release_rest_json "${'$'}ok_draft_rest" "字符串控制草稿REST($mode)" "v1.0.0" "100" "REL_100" "PureStream-v1.0.0-universal-release.apk" "501" "RA_501" "1234" "$apkSha" "false" "PureStream-v1.0.0-universal-release.apk.sha256" "502" "RA_502" "96" "$shaSha" "false")"
                [[ "${'$'}ok_draft_rest_out" == ${'$'}'VERIFIED\tVERIFIED' ]]

                ok_patch_rest='{"id":100,"node_id":"REL_100","draft":false,"tag_name":"v1.0.0","body":"'"${'$'}str_ctrl"'","assets":[{"id":501,"node_id":"RA_501","name":"PureStream-v1.0.0-universal-release.apk","size":1234,"digest":"sha256:$apkSha"},{"id":502,"node_id":"RA_502","name":"PureStream-v1.0.0-universal-release.apk.sha256","size":96,"digest":"sha256:$shaSha"}]}'
                verify_published_release_patch_assets_if_present "${'$'}ok_patch_rest" "字符串控制PATCH($mode)" "v1.0.0" "100" "PureStream-v1.0.0-universal-release.apk" "501" "RA_501" "1234" "$apkSha" "PureStream-v1.0.0-universal-release.apk.sha256" "502" "RA_502" "96" "$shaSha"

                ok_live_rest='{"id":100,"node_id":"REL_100","draft":false,"tag_name":"v1.0.0","html_url":"https://github.com/test/stream/releases/tag/v1.0.0","body":"'"${'$'}str_ctrl"'","assets":[{"id":501,"node_id":"RA_501","name":"PureStream-v1.0.0-universal-release.apk","size":1234,"digest":"sha256:$apkSha"},{"id":502,"node_id":"RA_502","name":"PureStream-v1.0.0-universal-release.apk.sha256","size":96,"digest":"sha256:$shaSha"}]}'
                ok_live_out="${'$'}(evaluate_live_release_rest_json "${'$'}ok_live_rest" "100" "REL_100" "v1.0.0" "PureStream-v1.0.0-universal-release.apk" "501" "RA_501" "1234" "$apkSha" "false" "PureStream-v1.0.0-universal-release.apk.sha256" "502" "RA_502" "96" "$shaSha" "false")"
                [[ "${'$'}(printf '%s\n' "${'$'}ok_live_out" | sed -n '1p')" == "PUBLIC_INTACT" ]]
                [[ "${'$'}(printf '%s\n' "${'$'}ok_live_out" | sed -n '2p')" == "VERIFIED" ]]
                [[ "${'$'}(printf '%s\n' "${'$'}ok_live_out" | sed -n '3p')" == "VERIFIED" ]]

                ok_p1="${workDir.absolutePath}/ok_p1.json"
                ok_p2="${workDir.absolutePath}/ok_p2.json"
                ok_merged="${workDir.absolutePath}/ok_merged.json"
                printf '[{"id":501,"node_id":"RA_501","name":"PureStream-v1.0.0-universal-release.apk","size":1234,"digest":"sha256:%s","body":"%s"}]\n' "$apkSha" "${'$'}str_ctrl" > "${'$'}ok_p1"
                printf '[{"id":502,"node_id":"RA_502","name":"PureStream-v1.0.0-universal-release.apk.sha256","size":96,"digest":"sha256:%s"}]\n' "$shaSha" > "${'$'}ok_p2"
                [[ "${'$'}(json_array_length_from_file "${'$'}ok_p1")" == "1" ]]
                merge_json_array_files "${'$'}ok_merged" "${'$'}ok_p1" "${'$'}ok_p2"
                ok_arr_out="${'$'}(evaluate_live_assets_array_json "${'$'}ok_merged" "false" "PureStream-v1.0.0-universal-release.apk" "501" "RA_501" "1234" "$apkSha" "false" "PureStream-v1.0.0-universal-release.apk.sha256" "502" "RA_502" "96" "$shaSha" "false")"
                [[ "${'$'}(printf '%s\n' "${'$'}ok_arr_out" | sed -n '1p')" == "PUBLIC_INTACT" ]]
                [[ "${'$'}(printf '%s\n' "${'$'}ok_arr_out" | sed -n '2p')" == "VERIFIED" ]]
                [[ "${'$'}(printf '%s\n' "${'$'}ok_arr_out" | sed -n '3p')" == "VERIFIED" ]]

                # Auxiliary parsers string-safety positive controls
                [[ "${'$'}(parse_release_json "tagName" '{"tagName":"v1.0.0","body":"'"${'$'}str_ctrl"'"}')" == "v1.0.0" ]]
                [[ "${'$'}(parse_uploaded_asset_id '{"id":501,"body":"'"${'$'}str_ctrl"'"}')" == "501" ]]
                [[ "${'$'}(parse_uploaded_asset_node_id '{"node_id":"RA_501","body":"'"${'$'}str_ctrl"'"}')" == "RA_501" ]]
                [[ "${'$'}(parse_asset_metadata_node_id '{"id":501,"name":"PureStream-v1.0.0-universal-release.apk","node_id":"RA_501","body":"'"${'$'}str_ctrl"'"}' "501" "PureStream-v1.0.0-universal-release.apk")" == "RA_501" ]]
                [[ "${'$'}(parse_created_release_json "databaseId" '{"id":100,"node_id":"REL_100","body":"'"${'$'}str_ctrl"'"}')" == "100" ]]
                [[ "${'$'}(parse_repo_view_json '{"nameWithOwner":"test/stream","url":"https://github.com/test/stream","body":"'"${'$'}str_ctrl"'"}')" == "github.com|test/stream" ]]

                # 2. ADVERSARIAL NON-RFC-8259 CONSTANTS in an UNRELATED field ("extra": <tok>) across EVERY helper!
                for bad_const in NaN Infinity -Infinity +Infinity -NaN +NaN; do
                  # 2a. parse_joint_graphql_verification (must exit 1 — JSON parse error, NEVER 0 and NEVER 2)
                  bad_pub_gql='{"data":{"repository":{"ref":{"target":{"__typename":"Tag","oid":"$outerTagOid","target":{"__typename":"Commit","oid":"$commitSha"}}},"release":{"id":"REL_100","databaseId":100,"isDraft":false,"tagName":"v1.0.0","tagCommit":{"oid":"$commitSha"},"url":"https://github.com/test/stream/releases/tag/v1.0.0","extra":'"${'$'}bad_const"',"apkAssets":{"totalCount":1,"pageInfo":{"hasNextPage":false},"nodes":[{"id":"RA_501","name":"PureStream-v1.0.0-universal-release.apk","size":1234,"digest":"sha256:$apkSha"}]},"shaAssets":{"totalCount":1,"pageInfo":{"hasNextPage":false},"nodes":[{"id":"RA_502","name":"PureStream-v1.0.0-universal-release.apk.sha256","size":96,"digest":"sha256:$shaSha"}]}}}}}'
                  set +e
                  pub_out="${'$'}(parse_joint_graphql_verification "${'$'}bad_pub_gql" "非法常量GQL($mode)" "v1.0.0" "$commitSha" "$outerTagOid" "100" "REL_100" "PureStream-v1.0.0-universal-release.apk" "1234" "$apkSha" "RA_501" "true" "PureStream-v1.0.0-universal-release.apk.sha256" "96" "$shaSha" "RA_502" "true" 2>&1)"
                  pub_rc=$?
                  set -e
                  if [[ "${'$'}pub_rc" -ne 1 ]]; then
                    echo "FAIL ($mode): parse_joint_graphql_verification must exit 1 for extra=${'$'}bad_const, got rc=${'$'}pub_rc out=${'$'}pub_out" >&2
                    exit 91
                  fi

                  # 2b. parse_joint_draft_graphql_verification
                  bad_draft_gql='{"data":{"repository":{"ref":{"target":{"__typename":"Tag","oid":"$outerTagOid","target":{"__typename":"Commit","oid":"$commitSha"}}}},"node":{"__typename":"Release","id":"REL_100","databaseId":100,"isDraft":true,"tagName":"v1.0.0","url":"https://github.com/test/stream/releases/tag/v1.0.0","extra":'"${'$'}bad_const"',"apkAssets":{"totalCount":1,"pageInfo":{"hasNextPage":false},"nodes":[{"id":"RA_501","name":"PureStream-v1.0.0-universal-release.apk","size":1234,"digest":"sha256:$apkSha"}]},"shaAssets":{"totalCount":1,"pageInfo":{"hasNextPage":false},"nodes":[{"id":"RA_502","name":"PureStream-v1.0.0-universal-release.apk.sha256","size":96,"digest":"sha256:$shaSha"}]}}}}'
                  if parse_joint_draft_graphql_verification "${'$'}bad_draft_gql" "非法常量草稿GQL($mode)" "v1.0.0" "$commitSha" "$outerTagOid" "100" "REL_100" "PureStream-v1.0.0-universal-release.apk" "1234" "$apkSha" "RA_501" "true" "PureStream-v1.0.0-universal-release.apk.sha256" "96" "$shaSha" "RA_502" "true" "0" >/dev/null 2>&1; then
                    echo "FAIL ($mode): parse_joint_draft_graphql_verification must reject extra=${'$'}bad_const" >&2
                    exit 92
                  fi

                  # 2c. verify_draft_release_rest_json
                  bad_draft_rest='{"id":100,"node_id":"REL_100","draft":true,"tag_name":"v1.0.0","extra":'"${'$'}bad_const"',"assets":[{"id":501,"node_id":"RA_501","name":"PureStream-v1.0.0-universal-release.apk","size":1234,"digest":"sha256:$apkSha"},{"id":502,"node_id":"RA_502","name":"PureStream-v1.0.0-universal-release.apk.sha256","size":96,"digest":"sha256:$shaSha"}]}'
                  if verify_draft_release_rest_json "${'$'}bad_draft_rest" "非法常量草稿REST($mode)" "v1.0.0" "100" "REL_100" "PureStream-v1.0.0-universal-release.apk" "501" "RA_501" "1234" "$apkSha" "true" "PureStream-v1.0.0-universal-release.apk.sha256" "502" "RA_502" "96" "$shaSha" "true" >/dev/null 2>&1; then
                    echo "FAIL ($mode): verify_draft_release_rest_json must reject extra=${'$'}bad_const" >&2
                    exit 93
                  fi

                  # 2d. verify_published_release_patch_assets_if_present
                  bad_patch_rest='{"id":100,"node_id":"REL_100","draft":false,"tag_name":"v1.0.0","extra":'"${'$'}bad_const"',"assets":[{"id":501,"node_id":"RA_501","name":"PureStream-v1.0.0-universal-release.apk","size":1234,"digest":"sha256:$apkSha"},{"id":502,"node_id":"RA_502","name":"PureStream-v1.0.0-universal-release.apk.sha256","size":96,"digest":"sha256:$shaSha"}]}'
                  if verify_published_release_patch_assets_if_present "${'$'}bad_patch_rest" "非法常量PATCH($mode)" "v1.0.0" "100" "PureStream-v1.0.0-universal-release.apk" "501" "RA_501" "1234" "$apkSha" "PureStream-v1.0.0-universal-release.apk.sha256" "502" "RA_502" "96" "$shaSha" >/dev/null 2>&1; then
                    echo "FAIL ($mode): verify_published_release_patch_assets_if_present must reject extra=${'$'}bad_const" >&2
                    exit 94
                  fi

                  # 2e. json_array_length_from_file & merge_json_array_files (must exit != 0 AND NOT emit invalid JSON!)
                  bad_p1="${workDir.absolutePath}/bad_const_p1.json"
                  bad_p2="${workDir.absolutePath}/bad_const_p2.json"
                  bad_merged="${workDir.absolutePath}/bad_const_merged.json"
                  rm -f "${'$'}bad_merged"
                  printf '[{"id":501,"node_id":"RA_501","name":"PureStream-v1.0.0-universal-release.apk","size":1234,"digest":"sha256:%s"}]\n' "$apkSha" > "${'$'}bad_p1"
                  printf '[{"id":502,"node_id":"RA_502","name":"PureStream-v1.0.0-universal-release.apk.sha256","size":96,"digest":"sha256:%s","extra":%s}]\n' "$shaSha" "${'$'}bad_const" > "${'$'}bad_p2"
                  if json_array_length_from_file "${'$'}bad_p2" >/dev/null 2>&1; then
                    echo "FAIL ($mode): json_array_length_from_file must reject extra=${'$'}bad_const" >&2
                    exit 95
                  fi
                  if merge_json_array_files "${'$'}bad_merged" "${'$'}bad_p1" "${'$'}bad_p2" >/dev/null 2>&1; then
                    echo "FAIL ($mode): merge_json_array_files must reject extra=${'$'}bad_const" >&2
                    exit 96
                  fi
                  if [[ -e "${'$'}bad_merged" ]]; then
                    echo "FAIL ($mode): merge_json_array_files must not emit output file on extra=${'$'}bad_const" >&2
                    exit 97
                  fi

                  # 2f. evaluate_live_release_rest_json (MUST output UNKNOWN, NEVER PUBLIC_INTACT!)
                  bad_live_rest='{"id":100,"node_id":"REL_100","draft":false,"tag_name":"v1.0.0","html_url":"https://github.com/test/stream/releases/tag/v1.0.0","extra":'"${'$'}bad_const"',"assets":[{"id":501,"node_id":"RA_501","name":"PureStream-v1.0.0-universal-release.apk","size":1234,"digest":"sha256:$apkSha"},{"id":502,"node_id":"RA_502","name":"PureStream-v1.0.0-universal-release.apk.sha256","size":96,"digest":"sha256:$shaSha"}]}'
                  bad_live_out="${'$'}(evaluate_live_release_rest_json "${'$'}bad_live_rest" "100" "REL_100" "v1.0.0" "PureStream-v1.0.0-universal-release.apk" "501" "RA_501" "1234" "$apkSha" "true" "PureStream-v1.0.0-universal-release.apk.sha256" "502" "RA_502" "96" "$shaSha" "true")"
                  [[ "${'$'}(printf '%s\n' "${'$'}bad_live_out" | sed -n '1p')" == "UNKNOWN" ]]
                  [[ "${'$'}(printf '%s\n' "${'$'}bad_live_out" | sed -n '2p')" == "UNKNOWN" ]]
                  [[ "${'$'}(printf '%s\n' "${'$'}bad_live_out" | sed -n '3p')" == "UNKNOWN" ]]

                  # 2g. evaluate_live_assets_array_json (MUST output UNKNOWN, NEVER PUBLIC_INTACT!)
                  bad_arr_file="${workDir.absolutePath}/bad_arr_const.json"
                  printf '[{"id":501,"node_id":"RA_501","name":"PureStream-v1.0.0-universal-release.apk","size":1234,"digest":"sha256:%s","extra":%s},{"id":502,"node_id":"RA_502","name":"PureStream-v1.0.0-universal-release.apk.sha256","size":96,"digest":"sha256:%s"}]\n' "$apkSha" "${'$'}bad_const" "$shaSha" > "${'$'}bad_arr_file"
                  bad_arr_out="${'$'}(evaluate_live_assets_array_json "${'$'}bad_arr_file" "false" "PureStream-v1.0.0-universal-release.apk" "501" "RA_501" "1234" "$apkSha" "true" "PureStream-v1.0.0-universal-release.apk.sha256" "502" "RA_502" "96" "$shaSha" "true")"
                  [[ "${'$'}(printf '%s\n' "${'$'}bad_arr_out" | sed -n '1p')" == "UNKNOWN" ]]
                  [[ "${'$'}(printf '%s\n' "${'$'}bad_arr_out" | sed -n '2p')" == "UNKNOWN" ]]
                  [[ "${'$'}(printf '%s\n' "${'$'}bad_arr_out" | sed -n '3p')" == "UNKNOWN" ]]

                  # 2h. Auxiliary JSON parsers MUST ALSO reject non-RFC-8259 constants!
                  if parse_release_json "tagName" '{"tagName":"v1.0.0","extra":'"${'$'}bad_const"'}' >/dev/null 2>&1; then
                    echo "FAIL ($mode): parse_release_json must reject extra=${'$'}bad_const" >&2
                    exit 98
                  fi
                  if parse_uploaded_asset_id '{"id":501,"extra":'"${'$'}bad_const"'}' >/dev/null 2>&1; then
                    echo "FAIL ($mode): parse_uploaded_asset_id must reject extra=${'$'}bad_const" >&2
                    exit 98
                  fi
                  if parse_uploaded_asset_node_id '{"node_id":"RA_501","extra":'"${'$'}bad_const"'}' >/dev/null 2>&1; then
                    echo "FAIL ($mode): parse_uploaded_asset_node_id must reject extra=${'$'}bad_const" >&2
                    exit 98
                  fi
                  if parse_asset_metadata_node_id '{"id":501,"name":"PureStream-v1.0.0-universal-release.apk","node_id":"RA_501","extra":'"${'$'}bad_const"'}' "501" "PureStream-v1.0.0-universal-release.apk" >/dev/null 2>&1; then
                    echo "FAIL ($mode): parse_asset_metadata_node_id must reject extra=${'$'}bad_const" >&2
                    exit 98
                  fi
                  if parse_created_release_json "databaseId" '{"id":100,"node_id":"REL_100","extra":'"${'$'}bad_const"'}' >/dev/null 2>&1; then
                    echo "FAIL ($mode): parse_created_release_json must reject extra=${'$'}bad_const" >&2
                    exit 98
                  fi
                  if parse_repo_view_json '{"nameWithOwner":"test/stream","url":"https://github.com/test/stream","extra":'"${'$'}bad_const"'}' >/dev/null 2>&1; then
                    echo "FAIL ($mode): parse_repo_view_json must reject extra=${'$'}bad_const" >&2
                    exit 98
                  fi
                done

                echo "R27_RFC8259_CONSTANTS_ALL_OK_$mode"
            """.trimIndent()

            val res = runExec(
                workDir = workDir,
                command = listOf(bashBin, "-c", driver),
                extraEnv = execEnv
            )
            assertEquals("Expected strict RFC 8259 JSON constant tests ($mode) to pass:\n${res.output}", 0, res.exitCode)
            assertTrue("Expected R27_RFC8259_CONSTANTS_ALL_OK_$mode marker:\n${res.output}", res.output.contains("R27_RFC8259_CONSTANTS_ALL_OK_$mode"))
        }
    }

    @Test
    fun `release end-to-end public GraphQL and post-publish live diagnosis reject NaN and Infinity constants and accept string controls in both python3 and jq modes`() {
        // End-to-end Codex Round 26 Finding #4 P2-3 Repro across BOTH python3 AND jq-only PATH:
        // Keep Release identity, bound asset IDs, node_ids, integer sizes, and digests 100% VALID,
        // and inject non-RFC-8259 `"extra": NaN` / `"extra": Infinity` / `"extra": -Infinity`
        // into an unrelated field:
        //   - Subcase A (Final public GraphQL with `"extra": NaN` + live REST with `"extra": Infinity`):
        //     BOTH python3 and jq MUST reject final verification, exit non-zero, NEVER print
        //     "本机发版完成", and classify live diagnosis strictly as [UNKNOWN] (ZERO PUBLIC_INTACT / -F draft=true)!
        //   - Subcase B (Dropped publish PATCH 503 -> Direct live REST with `"extra": Infinity`):
        //     BOTH python3 and jq MUST classify strictly as [UNKNOWN] (ZERO PUBLIC_INTACT / PUBLIC_INCOMPLETE)!
        //   - Subcase C (Dropped publish PATCH 503 -> Paginated `/assets` with `"extra": -Infinity`):
        //     BOTH python3 and jq MUST classify strictly as [UNKNOWN] (ZERO PUBLIC_INTACT / PUBLIC_INCOMPLETE)!
        //   - Subcase D (Positive String-Safety Control: `"body": "note: NaN Infinity -Infinity"` in
        //     final public GraphQL): BOTH python3 and jq MUST SUCCEED (exit 0, "本机发版完成")!
        for (useJqOnly in listOf(false, true)) {
            val mode = if (useJqOnly) "jq" else "py3"

            // Subcase A: Final public GraphQL contains `"extra": NaN` and post-failure live REST contains `"extra": Infinity`
            run {
                val env = createIsolatedRepo()
                val releaseStateFile = File(env.repoDir.parentFile, "r27_e2e_gql_${mode}_state.txt").apply { writeText("missing\n") }
                val metaFile = File(env.repoDir.parentFile, "r27_e2e_gql_${mode}_meta.txt").apply { writeText("REL_100|100|true\n") }
                val assetsStateFile = File(env.repoDir.parentFile, "r27_e2e_gql_${mode}_assets.txt")

                val extraEnv = mutableMapOf(
                    "STUB_GH_RELEASE_STATE_FILE" to releaseStateFile.absolutePath,
                    "STUB_GH_RELEASE_META_FILE" to metaFile.absolutePath,
                    "STUB_GH_ASSETS_STATE_FILE" to assetsStateFile.absolutePath,
                    "STUB_GH_PUBLIC_GRAPHQL_EXTRA_RAW_FIELD" to "\"extra\": NaN",
                    "STUB_GH_PUBLIC_GET_EXTRA_RAW_FIELD" to "\"extra\": Infinity"
                )
                if (useJqOnly) {
                    extraEnv["PATH"] = createJqOnlyBinDir(env, "r27_e2e_gql").absolutePath
                }

                val res = runLocalCiRelease(
                    env,
                    ghReleaseState = "missing",
                    "v1.0.0",
                    "--skip-tests",
                    "--allow-debug-sign",
                    "--publish",
                    "--confirm-exclusive-writer",
                    extraEnv = extraEnv
                )

                assertNotEquals("CRITICAL P2-3 E2E (GraphQL NaN, $mode): MUST exit non-zero:\n${res.output}", 0, res.exitCode)
                assertFalse("CRITICAL P2-3 E2E (GraphQL NaN, $mode): MUST NEVER print 本机发版完成:\n${res.output}", res.output.contains("本机发版完成"))
                assertTrue(
                    "CRITICAL P2-3 E2E (GraphQL NaN, $mode): Expected GraphQL verification failure + [UNKNOWN] live diagnosis:\n${res.output}",
                    res.output.contains("发版终态原子 GraphQL 联合核查失败") &&
                        res.output.contains("[UNKNOWN]")
                )
                assertFalse(
                    "CRITICAL P2-3 E2E (GraphQL NaN, $mode): MUST NEVER print PUBLIC_INTACT, 完整无误, or -F draft=true:\n${res.output}",
                    res.output.contains("PUBLIC_INTACT") || res.output.contains("完整无误") || res.output.contains("-F draft=true")
                )
                val ghLines = env.ghLog.readLines()
                assertTrue("Expected GraphQL query to have executed ($mode)", ghLines.any { it.contains("api graphql") })
                assertEquals("Expected ONLY the 1 initial publish PATCH ($mode)", 1, ghLines.count { it.contains("api -X PATCH") })
                assertFalse("MUST NEVER send DELETE ($mode)", ghLines.any { it.contains("api -X DELETE") })
            }

            // Subcases B & C: Dropped publish PATCH (503) -> Direct live REST (`"extra": Infinity`) AND Paginated `/assets` (`"extra": -Infinity`)
            for (usePagination in listOf(false, true)) {
                val variant = if (usePagination) "paged_neg_inf" else "direct_pos_inf"
                val env = createIsolatedRepo()
                val releaseStateFile = File(env.repoDir.parentFile, "r27_e2e_${variant}_${mode}_state.txt").apply { writeText("missing\n") }
                val metaFile = File(env.repoDir.parentFile, "r27_e2e_${variant}_${mode}_meta.txt").apply { writeText("REL_100|100|true\n") }
                val assetsStateFile = File(env.repoDir.parentFile, "r27_e2e_${variant}_${mode}_assets.txt")

                val extraEnv = mutableMapOf(
                    "STUB_GH_RELEASE_STATE_FILE" to releaseStateFile.absolutePath,
                    "STUB_GH_RELEASE_META_FILE" to metaFile.absolutePath,
                    "STUB_GH_ASSETS_STATE_FILE" to assetsStateFile.absolutePath,
                    "STUB_GH_PUBLISH_PATCH_DROP_AFTER_APPLY_CODE" to "503"
                )
                if (usePagination) {
                    extraEnv["STUB_GH_OMIT_PUBLIC_GET_RELEASE_ASSETS"] = "true"
                    extraEnv["STUB_GH_ASSETS_LIST_EXTRA_RAW_FIELD"] = "\"extra\": -Infinity"
                } else {
                    extraEnv["STUB_GH_PUBLIC_GET_EXTRA_RAW_FIELD"] = "\"extra\": Infinity"
                }
                if (useJqOnly) {
                    extraEnv["PATH"] = createJqOnlyBinDir(env, "r27_e2e_${variant}").absolutePath
                }

                val res = runLocalCiRelease(
                    env,
                    ghReleaseState = "missing",
                    "v1.0.0",
                    "--skip-tests",
                    "--allow-debug-sign",
                    "--publish",
                    "--confirm-exclusive-writer",
                    extraEnv = extraEnv
                )

                assertNotEquals("CRITICAL P2-3 E2E ($variant, $mode): MUST exit non-zero:\n${res.output}", 0, res.exitCode)
                if (usePagination) {
                    assertTrue(
                        "Expected paginated /assets query ($variant, $mode):\n${env.ghLog.readText()}",
                        env.ghLog.readText().contains("repos/test/stream/releases/100/assets?per_page=100&page=1")
                    )
                }
                assertTrue(
                    "CRITICAL P2-3 E2E ($variant, $mode): Non-RFC-8259 constant MUST classify strictly as [UNKNOWN] with read-only guidance:\n${res.output}",
                    res.output.contains("[UNKNOWN]") &&
                        res.output.contains("gh api --hostname github.com repos/test/stream/releases/100")
                )
                assertFalse(
                    "CRITICAL P2-3 E2E ($variant, $mode): MUST NEVER classify as PUBLIC_INTACT or '完整无误':\n${res.output}",
                    res.output.contains("PUBLIC_INTACT") || res.output.contains("完整无误")
                )
                assertFalse(
                    "CRITICAL P2-3 E2E ($variant, $mode): MUST NEVER classify as PUBLIC_INCOMPLETE or print -F draft=true:\n${res.output}",
                    res.output.contains("PUBLIC_INCOMPLETE") || res.output.contains("-F draft=true")
                )
                val ghLines = env.ghLog.readLines()
                assertEquals("Expected ONLY the 1 initial publish PATCH ($variant, $mode)", 1, ghLines.count { it.contains("api -X PATCH") })
                assertFalse("MUST NEVER send DELETE ($variant, $mode)", ghLines.any { it.contains("api -X DELETE") })
            }

            // Subcase D: String-safety positive E2E control: `"body": "note: NaN Infinity -Infinity"` MUST PASS!
            run {
                val env = createIsolatedRepo()
                val releaseStateFile = File(env.repoDir.parentFile, "r27_e2e_ctrl_${mode}_state.txt").apply { writeText("missing\n") }
                val metaFile = File(env.repoDir.parentFile, "r27_e2e_ctrl_${mode}_meta.txt").apply { writeText("REL_100|100|true\n") }
                val assetsStateFile = File(env.repoDir.parentFile, "r27_e2e_ctrl_${mode}_assets.txt")

                val extraEnv = mutableMapOf(
                    "STUB_GH_RELEASE_STATE_FILE" to releaseStateFile.absolutePath,
                    "STUB_GH_RELEASE_META_FILE" to metaFile.absolutePath,
                    "STUB_GH_ASSETS_STATE_FILE" to assetsStateFile.absolutePath,
                    "STUB_GH_PUBLIC_GRAPHQL_EXTRA_RAW_FIELD" to "\"body\": \"note: NaN Infinity -Infinity\""
                )
                if (useJqOnly) {
                    extraEnv["PATH"] = createJqOnlyBinDir(env, "r27_e2e_ctrl").absolutePath
                }

                val res = runLocalCiRelease(
                    env,
                    ghReleaseState = "missing",
                    "v1.0.0",
                    "--skip-tests",
                    "--allow-debug-sign",
                    "--publish",
                    "--confirm-exclusive-writer",
                    extraEnv = extraEnv
                )

                assertEquals("P2-3 E2E string-safety control ($mode) MUST succeed:\n${res.output}", 0, res.exitCode)
                assertTrue("P2-3 E2E string-safety control ($mode) MUST print 本机发版完成:\n${res.output}", res.output.contains("本机发版完成"))
            }
        }
    }
}
