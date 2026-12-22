#!/usr/bin/env bash
# ==============================================================================
# PureStream 本机 CI 验证与本机 Release 编译/发布脚本
#
# 所有单元测试（含三大平台实网探测）、R8 Release 编译签名与产物打包均在本机执行，
# 不依赖、不触发任何 GitHub Actions 云端 CI。
#
# 用法：
#   ./scripts/local-ci.sh                     # 默认执行完整本机 CI（单元测试 + Release 编译签名 + 产物校验）
#   ./scripts/local-ci.sh ci [vX.Y.Z]         # 同上，可选指定版本号标签
#   ./scripts/local-ci.sh test                # 仅运行本机全量单元测试（含实网协议验证）
#   ./scripts/local-ci.sh build [vX.Y.Z]      # 仅本机编译签名 Release APK 并输出至 dist/
#   ./scripts/local-ci.sh release <vX.Y.Z> [--skip-tests] [--version-code N] [--notes-file FILE] [--replace-assets]
#                                             # 本机测试 + 本机编译签名 APK + 上传 GitHub Release + 自动清理已合并分支
#                                             # （已有 Release 默认拒绝覆盖；仅在本地/远端标签均与 HEAD 一致且显式传入 --replace-assets 时允许 --clobber）
#   ./scripts/local-ci.sh prune-branches [--local-only]
#                                             # 安全清理所有已合并入 main 的本地与远端遗留分支（保护 main 与未合并分支）
# ==============================================================================
set -euo pipefail

PROJECT_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$PROJECT_ROOT"

# 确保不被环境变量误判为海外 GitHub Actions Runner，默认完整执行国内实网回归测试
unset GITHUB_ACTIONS

# 1. 自动探测本机 JDK 21（兼容 Linux 与 macOS）
if [[ -z "${JAVA_HOME:-}" ]]; then
  if [[ -d "/usr/lib/jvm/java-21-openjdk-amd64" ]]; then
    export JAVA_HOME="/usr/lib/jvm/java-21-openjdk-amd64"
  elif [[ -d "/usr/lib/jvm/java-1.21.0-openjdk-amd64" ]]; then
    export JAVA_HOME="/usr/lib/jvm/java-1.21.0-openjdk-amd64"
  elif [[ -d "/opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home" ]]; then
    export JAVA_HOME="/opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home"
  elif [[ -d "/usr/local/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home" ]]; then
    export JAVA_HOME="/usr/local/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home"
  elif [[ -x "/usr/libexec/java_home" ]] && /usr/libexec/java_home -v 21 >/dev/null 2>&1; then
    export JAVA_HOME="$(/usr/libexec/java_home -v 21)"
  elif command -v java >/dev/null 2>&1; then
    JAVA_BIN="$(command -v java)"
    if [[ "$JAVA_BIN" != "/usr/bin/java" ]]; then
      export JAVA_HOME="$(dirname "$(dirname "$(readlink -f "$JAVA_BIN" 2>/dev/null || echo "$JAVA_BIN")")")"
    fi
  fi
fi

# 2. 自动探测本机 Android SDK（优先读取 local.properties，兼容 Linux 与 macOS）
if [[ -z "${ANDROID_HOME:-}" ]]; then
  if [[ -f "$PROJECT_ROOT/local.properties" ]]; then
    SDK_FROM_PROPS="$(grep -E '^sdk\.dir=' "$PROJECT_ROOT/local.properties" | head -n 1 | cut -d'=' -f2- | tr -d '\r' || true)"
    if [[ -n "$SDK_FROM_PROPS" && -d "$SDK_FROM_PROPS" ]]; then
      export ANDROID_HOME="$SDK_FROM_PROPS"
    fi
  fi
  if [[ -z "${ANDROID_HOME:-}" && -d "$HOME/Android/Sdk" ]]; then
    export ANDROID_HOME="$HOME/Android/Sdk"
  elif [[ -z "${ANDROID_HOME:-}" && -d "$HOME/Library/Android/sdk" ]]; then
    export ANDROID_HOME="$HOME/Library/Android/sdk"
  fi
fi
export ANDROID_SDK_ROOT="${ANDROID_SDK_ROOT:-${ANDROID_HOME:-}}"
export GRADLE_OPTS="${GRADLE_OPTS:--Xmx2048m -Dfile.encoding=UTF-8}"

read_default_version_name() {
  sed -n 's/.*versionName *= *.*?: *"\([^"]*\)".*/\1/p' "$PROJECT_ROOT/app/build.gradle.kts" | head -n 1
}

has_formal_release_keystore() {
  if [[ -n "${KEYSTORE_PATH:-}" && -f "${KEYSTORE_PATH}" ]]; then
    return 0
  fi
  if [[ -f "$PROJECT_ROOT/keystore.properties" ]]; then
    local sf
    sf="$(grep -E '^storeFile=' "$PROJECT_ROOT/keystore.properties" | head -n 1 | cut -d'=' -f2- | tr -d '\r' || true)"
    if [[ -n "$sf" ]]; then
      if [[ "$sf" = /* && -f "$sf" ]] || [[ -f "$PROJECT_ROOT/$sf" ]]; then
        return 0
      fi
    fi
  fi
  return 1
}

extract_changelog_notes() {
  local ver="$1"
  local changelog="$PROJECT_ROOT/CHANGELOG.md"
  if [[ ! -f "$changelog" ]]; then
    return 1
  fi
  awk -v ver="$ver" '
    $0 ~ "^## \\[" ver "\\]" { found=1; next }
    found && $0 ~ "^## \\[" { exit }
    found { print }
  ' "$changelog" | sed -e '/^---[[:space:]]*$/d'
}

compute_sha256_hex() {
  local target_file="$1"
  if command -v sha256sum >/dev/null 2>&1; then
    sha256sum "$target_file" | awk '{print tolower($1)}'
  else
    shasum -a 256 "$target_file" | awk '{print tolower($1)}'
  fi
}

verify_staged_sha256() {
  local stage="$1"
  local apk_file="$2"
  local sha_file="$3"
  if [[ ! -f "$apk_file" || ! -f "$sha_file" ]]; then
    echo "错误（${stage}）：暂存发布产物或 SHA-256 校验文件不存在！" >&2
    exit 1
  fi
  local expected_hex expected_name actual_hex actual_name
  expected_hex="$(awk 'NR==1 {print tolower($1)}' "$sha_file")"
  expected_name="$(awk 'NR==1 {print $2}' "$sha_file")"
  expected_name="${expected_name#\*}"
  actual_name="$(basename "$apk_file")"
  actual_hex="$(compute_sha256_hex "$apk_file")"
  if [[ ! "$expected_hex" =~ ^[0-9a-f]{64}$ ]]; then
    echo "错误（${stage}）：SHA-256 校验文件格式无效 (${sha_file})！" >&2
    exit 1
  fi
  if [[ "$expected_name" != "$actual_name" ]]; then
    echo "错误（${stage}）：SHA-256 校验文件名 (${expected_name}) 与暂存 APK (${actual_name}) 不一致！" >&2
    exit 1
  fi
  if [[ "$actual_hex" != "$expected_hex" ]]; then
    echo "错误（${stage}）：暂存 APK (${apk_file}) SHA-256 (${actual_hex}) 与校验文件 (${expected_hex}) 不一致，已中止上传！" >&2
    exit 1
  fi
}

verify_and_stage_apk() {
  local version_tag="$1"
  local stage_dir="${2:-}"
  local build_dir="${3:-$PROJECT_ROOT/app/build}"
  local release_apk_dir="${build_dir}/outputs/apk/release"
  if [[ ! -d "$release_apk_dir" ]]; then
    echo "错误：未在 ${release_apk_dir} 下找到编译产物目录" >&2
    exit 1
  fi
  local raw_apk
  raw_apk="$(find "$release_apk_dir" -maxdepth 2 -name "*.apk" ! -name "*unsigned*" | sort | head -n 1)"
  if [[ -z "$raw_apk" || ! -f "$raw_apk" ]]; then
    echo "错误：未在 ${release_apk_dir} 下找到编译产物 APK" >&2
    exit 1
  fi

  local out_name="PureStream-${version_tag}-universal-release.apk"
  local target_dir="${stage_dir:-$PROJECT_ROOT/dist}"
  mkdir -p "$target_dir"
  local out_apk="${target_dir}/${out_name}"
  local out_sha="${target_dir}/${out_name}.sha256"
  cp -f "$raw_apk" "$out_apk"
  if command -v sha256sum >/dev/null 2>&1; then
    (cd "$target_dir" && sha256sum "$out_name" > "${out_name}.sha256")
  else
    (cd "$target_dir" && shasum -a 256 "$out_name" > "${out_name}.sha256")
  fi

  # 校验 ZIP/APK 魔数 0x504B0304（与 GithubReleaseUpdater 端侧校验一致）
  local magic magic_lower
  magic="$(xxd -p -l 4 "$out_apk" 2>/dev/null || od -An -tx1 -N4 "$out_apk" | tr -d ' \n')"
  magic_lower="$(printf '%s' "$magic" | tr '[:upper:]' '[:lower:]')"
  if [[ "$magic_lower" != "504b0304" ]]; then
    echo "错误：APK 魔数校验失败 (${magic})" >&2
    exit 1
  fi

  # 与 app 模块指定的 Build Tools 保持一致。签名或页对齐不合格时禁止打标签和上传。
  local tools_version tools_dir signature_report
  tools_version="$(sed -n 's/.*buildToolsVersion = "\([^"]*\)".*/\1/p' "$PROJECT_ROOT/app/build.gradle.kts" | head -n 1)"
  tools_dir="${ANDROID_SDK_ROOT}/build-tools/${tools_version}"
  if [[ ! -x "$tools_dir/apksigner" || ! -x "$tools_dir/zipalign" ]]; then
    echo "错误：缺少 Android Build Tools ${tools_version} 的 apksigner 或 zipalign" >&2
    exit 1
  fi
  "$tools_dir/zipalign" -c -P 16 -v 4 "$out_apk" | tail -n 1
  signature_report="$("$tools_dir/apksigner" verify --verbose "$out_apk")"
  grep -E "Verified using v[123] scheme" <<<"$signature_report"

  if has_formal_release_keystore; then
    if ! grep -Eq '^Verified using v3 scheme .*: true$' <<<"$signature_report"; then
      echo "错误：Release APK 未通过 V3 签名校验" >&2
      exit 1
    fi
    echo "签名状态：已使用正式 Release Keystore 签名"
  else
    echo "警告：未检测到正式 keystore.properties / KEYSTORE_PATH，当前产物使用了本机 Debug 签名回退！" >&2
  fi

  # 当使用私有发布暂存目录时，先同步一份副本至 dist/ 供本地查阅，再将暂存产物设为只读（上传绝不回读 dist/）
  if [[ -n "$stage_dir" ]]; then
    mkdir -p "$PROJECT_ROOT/dist"
    cp -f "$out_apk" "$PROJECT_ROOT/dist/${out_name}"
    cp -f "$out_sha" "$PROJECT_ROOT/dist/${out_name}.sha256"
    chmod 644 "$PROJECT_ROOT/dist/${out_name}" "$PROJECT_ROOT/dist/${out_name}.sha256"
    chmod 444 "$out_apk" "$out_sha"
  fi

  echo "产物已就绪："
  ls -lh "$out_apk" "$out_sha"
  cat "$out_sha"
}

usage() {
  sed -n '2,18p' "${BASH_SOURCE[0]}" | sed 's/^# \{0,1\}//'
}

normalize_remote_host() {
  local raw="$1"
  local h
  h="$(printf '%s' "$raw" | tr '[:upper:]' '[:lower:]')"
  case "$h" in
    www.github.com|ssh.github.com)
      printf 'github.com\n'
      ;;
    *)
      printf '%s\n' "$h"
      ;;
  esac
}

# Parses a Git remote URL into "<normalized_host>\t<owner/repo>" (supports github.com,
# www.github.com, ssh.github.com -> github.com, and GHE hosts). Returns 1 for local paths/file://.
parse_remote_host_and_repo() {
  local url="$1"
  local lower_url
  lower_url="$(printf '%s' "$url" | tr '[:upper:]' '[:lower:]')"
  local raw_host=""
  local path=""
  local re_http='^(https?|git)://([^/@[:space:]]+@)?([a-z0-9.-]+\.[a-z0-9-]+)(:[0-9]+)?/(.+)$'
  local re_ssh_url='^ssh://([^/@[:space:]]+@)?([a-z0-9.-]+\.[a-z0-9-]+)(:[0-9]+)?/(.+)$'
  local re_scp='^[^/@[:space:]]+@([a-z0-9.-]+\.[a-z0-9-]+):(.+)$'
  local re_slug='^[^/[:space:]]+/[^/[:space:]]+$'

  if [[ "$lower_url" =~ $re_http ]]; then
    raw_host="${BASH_REMATCH[3]}"
    local prefix_len=$(( ${#url} - ${#BASH_REMATCH[5]} ))
    path="${url:$prefix_len}"
  elif [[ "$lower_url" =~ $re_ssh_url ]]; then
    raw_host="${BASH_REMATCH[2]}"
    local prefix_len=$(( ${#url} - ${#BASH_REMATCH[4]} ))
    path="${url:$prefix_len}"
  elif [[ "$lower_url" =~ $re_scp ]]; then
    raw_host="${BASH_REMATCH[1]}"
    local prefix_len=$(( ${#url} - ${#BASH_REMATCH[2]} ))
    path="${url:$prefix_len}"
  else
    return 1
  fi

  path="${path#/}"
  path="${path%/}"
  path="${path%.git}"
  if [[ "$path" =~ $re_slug ]]; then
    local norm_host
    norm_host="$(normalize_remote_host "$raw_host")"
    printf '%s|%s\n' "$norm_host" "$path"
    return 0
  fi
  return 1
}

# Parses GH_REPO ([HOST/]OWNER/REPO or full Git URL) into "<host_or_empty>|<owner/repo>".
parse_gh_repo_spec() {
  local raw="$1"
  local parsed=""
  if parsed="$(parse_remote_host_and_repo "$raw" 2>/dev/null)"; then
    printf '%s\n' "$parsed"
    return 0
  fi
  local cleaned="${raw#/}"
  cleaned="${cleaned%/}"
  cleaned="${cleaned%.git}"
  local re_host_slug='^([A-Za-z0-9.-]+\.[A-Za-z0-9-]+)/([^/[:space:]]+/[^/[:space:]]+)$'
  local re_slug='^[^/[:space:]]+/[^/[:space:]]+$'
  if [[ "$cleaned" =~ $re_host_slug ]]; then
    local h
    h="$(normalize_remote_host "${BASH_REMATCH[1]}")"
    printf '%s|%s\n' "$h" "${BASH_REMATCH[2]}"
    return 0
  elif [[ "$cleaned" =~ $re_slug ]]; then
    printf '|%s\n' "$cleaned"
    return 0
  fi
  return 1
}

run_gh() {
  if [[ -n "${PINNED_GH_HOST:-}" ]]; then
    env -u GH_REPO GH_HOST="$PINNED_GH_HOST" gh "$@"
  else
    env -u GH_REPO -u GH_HOST gh "$@"
  fi
}

parse_release_json() {
  local mode="$1"
  local json_input="$2"
  local arg="${3:-}"
  if command -v python3 >/dev/null 2>&1; then
    python3 -c '
import json, re, sys

mode = sys.argv[1]
arg = sys.argv[2] if len(sys.argv) > 2 else ""
try:
    data = json.load(sys.stdin)
except Exception:
    sys.exit(1)

if not isinstance(data, dict):
    sys.exit(1)

def norm_str(v):
    if v is None:
        return ""
    return str(v)

def extract_asset_db_id(a):
    dbid = norm_str(a.get("databaseId")).strip()
    if dbid.isdigit():
        return dbid
    api_url = norm_str(a.get("apiUrl")).strip()
    m = re.search(r"/releases/assets/([0-9]+)$", api_url)
    if m:
        return m.group(1)
    return ""

def asset_identity(a):
    return "|".join([
        "id=" + norm_str(a.get("id")),
        "databaseId=" + norm_str(a.get("databaseId")),
        "apiUrl=" + norm_str(a.get("apiUrl")),
        "url=" + norm_str(a.get("url")),
        "size=" + norm_str(a.get("size")),
        "updatedAt=" + norm_str(a.get("updatedAt")),
        "digest=" + norm_str(a.get("digest")),
    ])

if mode == "targetCommitish":
    print(norm_str(data.get("targetCommitish")))
elif mode == "releaseIdentity":
    rid = norm_str(data.get("id"))
    dbid = norm_str(data.get("databaseId"))
    tag = norm_str(data.get("tagName"))
    print(f"id={rid}|databaseId={dbid}|tagName={tag}")
elif mode == "releaseDatabaseId":
    dbid = norm_str(data.get("databaseId")).strip()
    print(dbid if dbid else norm_str(data.get("id")).strip())
elif mode == "assetFingerprint":
    assets = data.get("assets") or []
    rows = []
    for a in assets:
        if isinstance(a, dict):
            rows.append((norm_str(a.get("name")), asset_identity(a)))
    rows.sort()
    for name, ident in rows:
        print(f"{name}\t{ident}")
elif mode == "hasAsset":
    assets = data.get("assets") or []
    found = any(isinstance(a, dict) and norm_str(a.get("name")) == arg for a in assets)
    sys.exit(0 if found else 1)
elif mode == "assetIdentity":
    assets = data.get("assets") or []
    matches = [asset_identity(a) for a in assets if isinstance(a, dict) and norm_str(a.get("name")) == arg]
    if not matches:
        sys.exit(1)
    matches.sort()
    print("\n".join(matches))
elif mode == "assetId":
    assets = data.get("assets") or []
    for a in assets:
        if isinstance(a, dict) and norm_str(a.get("name")) == arg:
            dbid = extract_asset_db_id(a)
            print(dbid if dbid else norm_str(a.get("id")).strip())
            sys.exit(0)
    sys.exit(1)
elif mode == "assetDatabaseId":
    assets = data.get("assets") or []
    for a in assets:
        if isinstance(a, dict) and norm_str(a.get("name")) == arg:
            dbid = extract_asset_db_id(a)
            if dbid:
                print(dbid)
                sys.exit(0)
            sys.exit(1)
    sys.exit(1)
elif mode == "assetSize":
    assets = data.get("assets") or []
    for a in assets:
        if isinstance(a, dict) and norm_str(a.get("name")) == arg:
            print(norm_str(a.get("size")))
            sys.exit(0)
    sys.exit(1)
elif mode == "assetDigest":
    assets = data.get("assets") or []
    for a in assets:
        if isinstance(a, dict) and norm_str(a.get("name")) == arg:
            d = norm_str(a.get("digest")).strip().lower()
            if d.startswith("sha256:"):
                d = d[len("sha256:"):]
            print(d)
            sys.exit(0)
    sys.exit(1)
else:
    sys.exit(2)
' "$mode" "$arg" <<<"$json_input"
    return $?
  elif command -v jq >/dev/null 2>&1; then
    case "$mode" in
      targetCommitish)
        jq -r '.targetCommitish // ""' <<<"$json_input"
        ;;
      releaseIdentity)
        jq -r '"id=\(.id // "")|databaseId=\(.databaseId // "")|tagName=\(.tagName // "")"' <<<"$json_input"
        ;;
      releaseDatabaseId)
        jq -r '((.databaseId // "") | tostring) | if length > 0 then . else "" end' <<<"$json_input"
        ;;
      assetFingerprint)
        jq -r '(.assets // []) | map("\(.name // "")\tid=\(.id // "")|databaseId=\(.databaseId // "")|apiUrl=\(.apiUrl // "")|url=\(.url // "")|size=\(.size // "")|updatedAt=\(.updatedAt // "")|digest=\(.digest // "")") | sort | .[]' <<<"$json_input"
        ;;
      hasAsset)
        jq -e --arg name "$arg" 'any((.assets // [])[]; (.name // "") == $name)' >/dev/null <<<"$json_input"
        ;;
      assetIdentity)
        jq -e -r --arg name "$arg" '
          [(.assets // [])[] | select((.name // "") == $name) |
            "id=\(.id // "")|databaseId=\(.databaseId // "")|apiUrl=\(.apiUrl // "")|url=\(.url // "")|size=\(.size // "")|updatedAt=\(.updatedAt // "")|digest=\(.digest // "")"]
          | if length == 0 then empty else sort | .[] end
        ' <<<"$json_input"
        ;;
      assetId)
        jq -e -r --arg name "$arg" 'first((.assets // [])[] | select((.name // "") == $name) | ((.databaseId // .id // "") | tostring))' <<<"$json_input"
        ;;
      assetDatabaseId)
        jq -e -r --arg name "$arg" '
          first((.assets // [])[] | select((.name // "") == $name) |
            ((.databaseId // "") | tostring) | select(test("^[0-9]+$")))
        ' <<<"$json_input"
        ;;
      assetSize)
        jq -e -r --arg name "$arg" 'first((.assets // [])[] | select((.name // "") == $name) | (.size // "") | tostring)' <<<"$json_input"
        ;;
      assetDigest)
        jq -e -r --arg name "$arg" 'first((.assets // [])[] | select((.name // "") == $name) | (.digest // "") | ascii_downcase | sub("^sha256:"; ""))' <<<"$json_input"
        ;;
      *)
        return 2
        ;;
    esac
    return $?
  else
    echo "错误：本机缺少 python3 与 jq，无法解析 GitHub Release JSON 身份信息。" >&2
    return 1
  fi
}

release_json_has_asset() {
  local json="$1"
  local asset_name="$2"
  parse_release_json "hasAsset" "$json" "$asset_name"
}

asset_matches_staged_file() {
  local json="$1"
  local asset_name="$2"
  local staged_file="$3"
  if [[ ! -f "$staged_file" ]]; then
    return 1
  fi
  local cur_size cur_digest staged_size staged_sha256
  cur_size="$(parse_release_json "assetSize" "$json" "$asset_name" 2>/dev/null || true)"
  cur_digest="$(parse_release_json "assetDigest" "$json" "$asset_name" 2>/dev/null || true)"
  staged_size="$(wc -c < "$staged_file" | tr -d ' ')"
  staged_sha256="$(compute_sha256_hex "$staged_file")"

  # 严禁在缺少有效 SHA-256 digest 时仅凭文件大小判定资产归属（防止等长并发文件被误覆写或误删）
  if [[ ! "$cur_digest" =~ ^[0-9a-f]{64}$ ]]; then
    return 1
  fi
  if [[ "$cur_digest" != "$staged_sha256" ]]; then
    return 1
  fi
  if [[ -n "$cur_size" && "$cur_size" != "$staged_size" ]]; then
    return 1
  fi
  return 0
}

# Re-verifies pinned origin fetch/push URLs, clean working tree, HEAD == BUILD_COMMIT,
# local tag, and live remote origin tag.
# Populates VERIFIED_LOCAL_TAG_EXISTS, VERIFIED_LOCAL_TAG_COMMIT,
# VERIFIED_REMOTE_TAG_EXISTS, and VERIFIED_REMOTE_TAG_COMMIT.
verify_release_tag_integrity() {
  local stage="$1"
  local tag_name="$2"
  local expected_commit="$3"
  local require_tags_exist="${4:-false}"

  if [[ -n "${PINNED_ORIGIN_FETCH_URL:-}" || -n "${PINNED_ORIGIN_PUSH_URL:-}" ]]; then
    local cur_fetch_url cur_push_url cur_all_fetch cur_fetch_count cur_all_push cur_push_count
    if ! cur_fetch_url="$(git remote get-url origin 2>&1)"; then
      echo "错误（${stage}）：重新校验 Git 远端 origin fetch 地址失败：${cur_fetch_url}" >&2
      exit 1
    fi
    if ! cur_push_url="$(git remote get-url --push origin 2>&1)"; then
      echo "错误（${stage}）：重新校验 Git 远端 origin push 地址失败：${cur_push_url}" >&2
      exit 1
    fi
    cur_all_fetch="$(git remote get-url --all origin 2>/dev/null || printf '%s\n' "$cur_fetch_url")"
    cur_fetch_count="$(printf '%s\n' "$cur_all_fetch" | sed '/^$/d' | wc -l | tr -d ' ')"
    cur_all_push="$(git remote get-url --all --push origin 2>/dev/null || printf '%s\n' "$cur_push_url")"
    cur_push_count="$(printf '%s\n' "$cur_all_push" | sed '/^$/d' | wc -l | tr -d ' ')"
    if [[ "$cur_fetch_count" -gt 1 || "$cur_push_count" -gt 1 ]]; then
      echo "错误（${stage}）：Git 远端 origin 在发布期间变为多 URL 配置，已中止发布！" >&2
      exit 1
    fi
    if [[ "$cur_fetch_url" != "$PINNED_ORIGIN_FETCH_URL" || "$cur_push_url" != "$PINNED_ORIGIN_PUSH_URL" ]]; then
      echo "错误（${stage}）：Git 远端 origin 地址已漂移（fetch: ${PINNED_ORIGIN_FETCH_URL} -> ${cur_fetch_url}；push: ${PINNED_ORIGIN_PUSH_URL} -> ${cur_push_url}），已中止发布！" >&2
      exit 1
    fi
  fi

  if [[ -n "$(git status --porcelain)" ]]; then
    echo "错误（${stage}）：当前 Git 工作区不干净（存在未提交或未跟踪改动），禁止执行 release！" >&2
    echo "请先提交或清理工作区后再重试。" >&2
    exit 1
  fi

  local current_head
  current_head="$(git rev-parse HEAD)"
  if [[ "$current_head" != "$expected_commit" ]]; then
    echo "错误（${stage}）：当前 HEAD (${current_head}) 已偏离构建锁定提交 (${expected_commit})，已中止发布！" >&2
    exit 1
  fi

  VERIFIED_LOCAL_TAG_EXISTS=false
  VERIFIED_LOCAL_TAG_COMMIT=""
  if git rev-parse -q --verify "refs/tags/${tag_name}" >/dev/null 2>&1; then
    VERIFIED_LOCAL_TAG_EXISTS=true
    VERIFIED_LOCAL_TAG_COMMIT="$(git rev-parse "${tag_name}^{commit}")"
    if [[ "$VERIFIED_LOCAL_TAG_COMMIT" != "$expected_commit" ]]; then
      echo "错误（${stage}）：本地标签 ${tag_name} 指向提交 ${VERIFIED_LOCAL_TAG_COMMIT}，与构建锁定提交 (${expected_commit}) 不一致！" >&2
      echo "为防止将当前提交的 APK 覆盖到旧版本标签，已中止发布。" >&2
      echo "如需发布新版本，请递增版本号标签；如需重传旧版本资产，请先 checkout 到 ${tag_name} 并显式传入 --replace-assets。" >&2
      exit 1
    fi
  fi

  VERIFIED_REMOTE_TAG_EXISTS=false
  VERIFIED_REMOTE_TAG_COMMIT=""
  local remote_tag_lines
  if ! remote_tag_lines="$(git ls-remote --tags origin "refs/tags/${tag_name}" "refs/tags/${tag_name}^{}" 2>&1)"; then
    echo "错误（${stage}）：查询远端 origin 标签 ${tag_name} 失败：${remote_tag_lines}" >&2
    exit 1
  fi
  if [[ -n "$remote_tag_lines" ]]; then
    VERIFIED_REMOTE_TAG_EXISTS=true
    VERIFIED_REMOTE_TAG_COMMIT="$(printf '%s\n' "$remote_tag_lines" | awk -v tag="refs/tags/${tag_name}" '
      $2 == tag "^{}" { peeled = $1 }
      $2 == tag { direct = $1 }
      END { print (peeled != "" ? peeled : direct) }
    ')"
    if [[ -z "$VERIFIED_REMOTE_TAG_COMMIT" ]]; then
      echo "错误（${stage}）：无法解析远端 origin 标签 ${tag_name} 指向的提交哈希。" >&2
      exit 1
    fi
    if [[ "$VERIFIED_REMOTE_TAG_COMMIT" != "$expected_commit" ]]; then
      echo "错误（${stage}）：远端 origin 标签 ${tag_name} 指向提交 ${VERIFIED_REMOTE_TAG_COMMIT}，与构建锁定提交 (${expected_commit}) 不一致！" >&2
      echo "为防止将当前提交的 APK 覆盖到旧版本标签，已中止发布。" >&2
      echo "如需发布新版本，请递增版本号标签；如需重传旧版本资产，请先 checkout 到 ${tag_name} 并显式传入 --replace-assets。" >&2
      exit 1
    fi
    if [[ "$VERIFIED_LOCAL_TAG_EXISTS" == "true" && "$VERIFIED_LOCAL_TAG_COMMIT" != "$VERIFIED_REMOTE_TAG_COMMIT" ]]; then
      echo "错误（${stage}）：本地标签 ${tag_name} (${VERIFIED_LOCAL_TAG_COMMIT}) 与远端标签 (${VERIFIED_REMOTE_TAG_COMMIT}) 不一致，已中止发布。" >&2
      exit 1
    fi
  fi

  if [[ "$require_tags_exist" == "true" ]]; then
    if [[ "$VERIFIED_LOCAL_TAG_EXISTS" != "true" || "$VERIFIED_LOCAL_TAG_COMMIT" != "$expected_commit" || "$VERIFIED_REMOTE_TAG_EXISTS" != "true" || "$VERIFIED_REMOTE_TAG_COMMIT" != "$expected_commit" ]]; then
      echo "错误（${stage}）：本地与远端标签 ${tag_name} 必须均存在且指向构建锁定提交 (${expected_commit})。" >&2
      exit 1
    fi
  fi
}

# Queries GitHub Release state and verifies targetCommitish (when a 40-char SHA) & --replace-assets policy.
# Populates RELEASE_EXISTS and GH_VIEW_OUTPUT.
inspect_github_release() {
  local stage="$1"
  local tag_name="$2"
  local expected_commit="$3"

  RELEASE_EXISTS=false
  GH_VIEW_OUTPUT=""
  if GH_VIEW_OUTPUT="$(run_gh release view "$tag_name" --json id,databaseId,tagName,targetCommitish,assets ${GH_REPO_ARGS[@]+"${GH_REPO_ARGS[@]}"} 2>&1)"; then
    RELEASE_EXISTS=true
  else
    local gh_view_exit=$?
    if grep -Eiq 'release not found|not found \(HTTP 404\)|HTTP 404' <<<"$GH_VIEW_OUTPUT"; then
      RELEASE_EXISTS=false
    else
      echo "错误（${stage}）：查询 GitHub Release ${tag_name} 状态失败（exit=${gh_view_exit}），请检查 gh 登录状态或网络连接：" >&2
      echo "$GH_VIEW_OUTPUT" >&2
      exit 1
    fi
  fi

  if [[ "$RELEASE_EXISTS" == "true" ]]; then
    local target_commitish
    if ! target_commitish="$(parse_release_json "targetCommitish" "$GH_VIEW_OUTPUT")"; then
      echo "错误（${stage}）：解析 GitHub Release ${tag_name} 元数据 JSON 失败，已中止发布！" >&2
      exit 1
    fi
    if [[ "$target_commitish" =~ ^[0-9a-fA-F]{40}$ ]]; then
      local tc_lc ec_lc
      tc_lc="$(printf '%s' "$target_commitish" | tr '[:upper:]' '[:lower:]')"
      ec_lc="$(printf '%s' "$expected_commit" | tr '[:upper:]' '[:lower:]')"
      if [[ "$tc_lc" != "$ec_lc" ]]; then
        echo "错误（${stage}）：GitHub Release ${tag_name} 的 targetCommitish (${target_commitish}) 与构建锁定提交 (${expected_commit}) 不一致，已中止发布！" >&2
        exit 1
      fi
    fi

    if [[ "$REPLACE_ASSETS" != "true" ]]; then
      echo "错误（${stage}）：GitHub Release ${tag_name} 已存在，默认禁止覆盖已有发布资产（--clobber）！" >&2
      echo "恢复指引：" >&2
      echo "  1) 若要发布新版本，请递增版本号标签，例如：./scripts/local-ci.sh release vX.Y.Z" >&2
      echo "  2) 若已确认当前 HEAD (${expected_commit}) 与 ${tag_name} 标签一致且确需替换该 Release 的资产，请显式追加 --replace-assets" >&2
      exit 1
    fi
    if [[ "$VERIFIED_LOCAL_TAG_EXISTS" != "true" || "$VERIFIED_LOCAL_TAG_COMMIT" != "$expected_commit" || "$VERIFIED_REMOTE_TAG_EXISTS" != "true" || "$VERIFIED_REMOTE_TAG_COMMIT" != "$expected_commit" ]]; then
      echo "错误（${stage}）：即使指定了 --replace-assets，也必须确保本地与远端标签 ${tag_name} 均存在且指向当前 HEAD (${expected_commit})。" >&2
      exit 1
    fi
  fi
}

prune_merged_branches() {
  local local_only="${1:-false}"
  echo "==> 执行已合并分支与失效 Worktree 清理 (local_only=${local_only})..."
  git worktree prune

  # 收集当前仍挂载在活跃 worktree 中的分支名，避免误删仍在使用的工作树分支
  local active_wt_branches
  active_wt_branches="$(git worktree list --porcelain | sed -n 's/^branch refs\/heads\///p')"

  local deleted_local=0
  while IFS= read -r br; do
    [[ -z "$br" || "$br" == "main" ]] && continue
    if printf "%s\n" "$active_wt_branches" | grep -Fxq "$br"; then
      echo "  [跳过] 本地分支 '$br' 当前挂载于活跃 worktree"
      continue
    fi
    git branch -d "$br"
    deleted_local=$((deleted_local + 1))
  done < <(git for-each-ref --format='%(refname:short)' --merged=main refs/heads/)

  local deleted_remote=0
  if [[ "$local_only" != "true" ]] && git remote get-url origin >/dev/null 2>&1; then
    git fetch --prune origin
    local remote_to_delete=()
    while IFS= read -r rbr; do
      [[ -z "$rbr" || "$rbr" == "origin" || "$rbr" == "origin/main" || "$rbr" == "origin/HEAD" ]] && continue
      local short_name="${rbr#origin/}"
      [[ -z "$short_name" || "$short_name" == "main" || "$short_name" == "HEAD" ]] && continue
      remote_to_delete+=("$short_name")
    done < <(git for-each-ref --format='%(refname:short)' --merged=origin/main refs/remotes/origin/)

    if [[ ${#remote_to_delete[@]} -gt 0 ]]; then
      git push origin --delete "${remote_to_delete[@]}"
      git fetch --prune origin
      deleted_remote=${#remote_to_delete[@]}
    fi
  fi

  echo "==> 分支清理完成：清理本地已合并分支 ${deleted_local} 个，清理远端已合并分支 ${deleted_remote} 个。"
}

CMD="${1:-ci}"
shift || true

SKIP_TESTS=false
ALLOW_DEBUG_SIGN=false
LOCAL_ONLY=false
REPLACE_ASSETS=false
VERSION_ARG=""
VERSION_CODE_ARG=""
NOTES_FILE=""

while [[ $# -gt 0 ]]; do
  case "$1" in
    --skip-tests)
      SKIP_TESTS=true
      shift
      ;;
    --allow-debug-sign)
      ALLOW_DEBUG_SIGN=true
      shift
      ;;
    --local-only)
      LOCAL_ONLY=true
      shift
      ;;
    --replace-assets)
      REPLACE_ASSETS=true
      shift
      ;;
    --version-code)
      VERSION_CODE_ARG="${2:-}"
      shift 2
      ;;
    --notes-file)
      NOTES_FILE="${2:-}"
      shift 2
      ;;
    -h|--help|help)
      usage
      exit 0
      ;;
    v*|[0-9]*)
      VERSION_ARG="$1"
      shift
      ;;
    *)
      echo "未知参数：$1" >&2
      usage
      exit 1
      ;;
  esac
done

DEFAULT_VER="$(read_default_version_name)"
if [[ -n "$VERSION_ARG" ]]; then
  RAW_VER="${VERSION_ARG#v}"
else
  RAW_VER="${DEFAULT_VER:-1.0.0}"
fi
TAG_NAME="v${RAW_VER}"

GRADLE_VER_ARGS=("-PappVersionName=${RAW_VER}")
if [[ -n "$VERSION_CODE_ARG" ]]; then
  GRADLE_VER_ARGS+=("-PappVersionCode=${VERSION_CODE_ARG}")
fi

echo "==> 本机环境: JAVA_HOME=${JAVA_HOME:-system} | ANDROID_HOME=${ANDROID_HOME:-unset} | 目标版本=${TAG_NAME}"

case "$CMD" in
  test)
    ./gradlew testDebugUnitTest --no-daemon --stacktrace
    ;;

  build)
    ./gradlew assembleRelease "${GRADLE_VER_ARGS[@]}" --no-daemon --stacktrace
    verify_and_stage_apk "$TAG_NAME"
    ;;

  ci)
    ./gradlew lintRelease testDebugUnitTest assembleRelease "${GRADLE_VER_ARGS[@]}" --no-daemon --stacktrace
    verify_and_stage_apk "$TAG_NAME"
    ;;

  release)
    if [[ -z "$VERSION_ARG" ]]; then
      echo "错误：release 子命令必须显式传入版本标签，例如：./scripts/local-ci.sh release v${RAW_VER}" >&2
      exit 1
    fi
    if ! has_formal_release_keystore && [[ "$ALLOW_DEBUG_SIGN" != "true" ]]; then
      echo "错误：发布正式 GitHub Release 必须配置 keystore.properties（或 KEYSTORE_PATH），以确保应用内覆盖更新签名一致！" >&2
      echo "（如确需使用 Debug 签名测试，请追加 --allow-debug-sign）" >&2
      exit 1
    fi
    if ! command -v gh >/dev/null 2>&1; then
      echo "错误：未安装 gh (GitHub CLI)，无法从本机上传 Release 产物。" >&2
      exit 1
    fi

    # ---- 发版前安全预检（在任何 Gradle 编译、git tag、git push 或 gh release 操作之前）----
    if ! ORIGIN_FETCH_URL="$(git remote get-url origin 2>&1)"; then
      echo "错误：无法获取 Git 远端 origin fetch 地址：${ORIGIN_FETCH_URL}" >&2
      exit 1
    fi
    if ! ORIGIN_PUSH_URL="$(git remote get-url --push origin 2>&1)"; then
      echo "错误：无法获取 Git 远端 origin push 地址：${ORIGIN_PUSH_URL}" >&2
      exit 1
    fi
    ORIGIN_ALL_FETCH_URLS="$(git remote get-url --all origin 2>/dev/null || printf '%s\n' "$ORIGIN_FETCH_URL")"
    ORIGIN_FETCH_URL_COUNT="$(printf '%s\n' "$ORIGIN_ALL_FETCH_URLS" | sed '/^$/d' | wc -l | tr -d ' ')"
    if [[ "$ORIGIN_FETCH_URL_COUNT" -gt 1 ]]; then
      echo "错误：Git 远端 origin 配置了多个 fetch URL，无法唯一确定发布目标仓库，已中止发布！" >&2
      exit 1
    fi
    ORIGIN_ALL_PUSH_URLS="$(git remote get-url --all --push origin 2>/dev/null || printf '%s\n' "$ORIGIN_PUSH_URL")"
    ORIGIN_PUSH_URL_COUNT="$(printf '%s\n' "$ORIGIN_ALL_PUSH_URLS" | sed '/^$/d' | wc -l | tr -d ' ')"
    if [[ "$ORIGIN_PUSH_URL_COUNT" -gt 1 ]]; then
      echo "错误：Git 远端 origin 配置了多个 push URL，无法唯一确定发布目标仓库，已中止发布！" >&2
      exit 1
    fi

    PINNED_ORIGIN_FETCH_URL="$ORIGIN_FETCH_URL"
    PINNED_ORIGIN_PUSH_URL="$ORIGIN_PUSH_URL"

    ORIGIN_RAW_URL="$(git config --get remote.origin.url 2>/dev/null || true)"
    FETCH_PARSED="$(parse_remote_host_and_repo "$ORIGIN_FETCH_URL" 2>/dev/null || true)"
    PUSH_PARSED="$(parse_remote_host_and_repo "$ORIGIN_PUSH_URL" 2>/dev/null || true)"
    RAW_PARSED=""
    if [[ -n "$ORIGIN_RAW_URL" ]]; then
      RAW_PARSED="$(parse_remote_host_and_repo "$ORIGIN_RAW_URL" 2>/dev/null || true)"
    fi

    FETCH_GH_HOST=""
    FETCH_GH_REPO=""
    if [[ -n "$FETCH_PARSED" ]]; then
      IFS='|' read -r FETCH_GH_HOST FETCH_GH_REPO <<<"$FETCH_PARSED"
    fi
    PUSH_GH_HOST=""
    PUSH_GH_REPO=""
    if [[ -n "$PUSH_PARSED" ]]; then
      IFS='|' read -r PUSH_GH_HOST PUSH_GH_REPO <<<"$PUSH_PARSED"
    fi
    RAW_GH_HOST=""
    RAW_GH_REPO=""
    if [[ -n "$RAW_PARSED" ]]; then
      IFS='|' read -r RAW_GH_HOST RAW_GH_REPO <<<"$RAW_PARSED"
    fi

    # 严格仅使用生效的 fetch/push URL 推断主机与 GitHub 仓库，严禁回退读取原始 remote.origin.url！
    if [[ -n "$FETCH_GH_REPO" && -z "$PUSH_GH_REPO" ]] || [[ -z "$FETCH_GH_REPO" && -n "$PUSH_GH_REPO" ]]; then
      echo "错误：Git 远端 origin 的 fetch 地址 (${ORIGIN_FETCH_URL}) 与 push 地址 (${ORIGIN_PUSH_URL}) 不一致（仅一侧指向远程 Git 托管仓库），已中止发布！" >&2
      exit 1
    fi
    if [[ -n "$FETCH_GH_REPO" && -n "$PUSH_GH_REPO" ]]; then
      FETCH_GH_NORM="$(printf '%s' "$FETCH_GH_REPO" | tr '[:upper:]' '[:lower:]')"
      PUSH_GH_NORM="$(printf '%s' "$PUSH_GH_REPO" | tr '[:upper:]' '[:lower:]')"
      if [[ "$FETCH_GH_HOST" != "$PUSH_GH_HOST" || "$FETCH_GH_NORM" != "$PUSH_GH_NORM" ]]; then
        echo "错误：Git 远端 origin 的 fetch 仓库 (${FETCH_GH_HOST}/${FETCH_GH_REPO}) 与 push 仓库 (${PUSH_GH_HOST}/${PUSH_GH_REPO}) 不一致，已中止发布！" >&2
        exit 1
      fi
    fi
    if [[ -n "$RAW_GH_REPO" ]]; then
      RAW_GH_NORM="$(printf '%s' "$RAW_GH_REPO" | tr '[:upper:]' '[:lower:]')"
      PUSH_GH_NORM="$(printf '%s' "$PUSH_GH_REPO" | tr '[:upper:]' '[:lower:]')"
      if [[ -z "$PUSH_GH_REPO" || "$PUSH_GH_HOST" != "$RAW_GH_HOST" || "$PUSH_GH_NORM" != "$RAW_GH_NORM" ]]; then
        echo "错误：remote.origin.url (${ORIGIN_RAW_URL}) 指向 ${RAW_GH_HOST}/${RAW_GH_REPO}，但生效的 push URL (${ORIGIN_PUSH_URL}) 已被 insteadOf/pushurl 重定向至不同目标，已中止发布！" >&2
        exit 1
      fi
    fi

    PINNED_GH_HOST=""
    PINNED_GH_OWNER_REPO=""
    PINNED_GH_REPO_SPEC=""
    GH_REPO_ARGS=()
    if [[ -n "$PUSH_GH_REPO" ]]; then
      PINNED_GH_HOST="$PUSH_GH_HOST"
      PINNED_GH_OWNER_REPO="$PUSH_GH_REPO"
      PINNED_GH_REPO_SPEC="${PINNED_GH_HOST}/${PINNED_GH_OWNER_REPO}"

      if [[ -n "${GH_HOST:-}" ]]; then
        ENV_GH_HOST_NORM="$(printf '%s' "${GH_HOST}" | tr '[:upper:]' '[:lower:]')"
        if [[ "$ENV_GH_HOST_NORM" != "$PINNED_GH_HOST" ]]; then
          echo "错误：环境变量 GH_HOST (${GH_HOST}) 与 Git 远端 origin 主机 (${PINNED_GH_HOST}) 不一致，已中止发布！" >&2
          exit 1
        fi
      fi
      if [[ -n "${GH_REPO:-}" ]]; then
        ENV_GH_REPO_PARSED="$(parse_gh_repo_spec "${GH_REPO}" 2>/dev/null || true)"
        if [[ -z "$ENV_GH_REPO_PARSED" ]]; then
          echo "错误：环境变量 GH_REPO (${GH_REPO}) 格式无效，无法与 Git 远端 origin (${PINNED_GH_REPO_SPEC}) 对齐，已中止发布！" >&2
          exit 1
        fi
        ENV_GH_REPO_HOST=""
        ENV_GH_REPO_SLUG=""
        IFS='|' read -r ENV_GH_REPO_HOST ENV_GH_REPO_SLUG <<<"$ENV_GH_REPO_PARSED"
        ENV_GH_REPO_SLUG_NORM="$(printf '%s' "$ENV_GH_REPO_SLUG" | tr '[:upper:]' '[:lower:]')"
        PINNED_GH_OWNER_REPO_NORM="$(printf '%s' "$PINNED_GH_OWNER_REPO" | tr '[:upper:]' '[:lower:]')"
        if [[ -n "$ENV_GH_REPO_HOST" && "$ENV_GH_REPO_HOST" != "$PINNED_GH_HOST" ]]; then
          echo "错误：环境变量 GH_REPO (${GH_REPO}) 的主机 (${ENV_GH_REPO_HOST}) 与 Git 远端 origin 主机 (${PINNED_GH_HOST}) 不一致，已中止发布！" >&2
          exit 1
        fi
        if [[ "$ENV_GH_REPO_SLUG_NORM" != "$PINNED_GH_OWNER_REPO_NORM" ]]; then
          echo "错误：环境变量 GH_REPO (${GH_REPO}) 与 Git 远端 origin (${PINNED_GH_OWNER_REPO}) 指向不同仓库，已中止发布！" >&2
          exit 1
        fi
      fi
      GH_REPO_ARGS=(-R "$PINNED_GH_REPO_SPEC")
    elif [[ -n "${GH_REPO:-}" ]]; then
      ENV_GH_REPO_PARSED="$(parse_gh_repo_spec "${GH_REPO}" 2>/dev/null || true)"
      ENV_GH_REPO_HOST=""
      ENV_GH_REPO_SLUG=""
      if [[ -n "$ENV_GH_REPO_PARSED" ]]; then
        IFS='|' read -r ENV_GH_REPO_HOST ENV_GH_REPO_SLUG <<<"$ENV_GH_REPO_PARSED"
        PINNED_GH_OWNER_REPO="$ENV_GH_REPO_SLUG"
      fi
      if [[ -n "$ENV_GH_REPO_HOST" && -n "${GH_HOST:-}" ]]; then
        ENV_GH_HOST_NORM="$(printf '%s' "${GH_HOST}" | tr '[:upper:]' '[:lower:]')"
        if [[ "$ENV_GH_HOST_NORM" != "$ENV_GH_REPO_HOST" ]]; then
          echo "错误：环境变量 GH_HOST (${GH_HOST}) 与 GH_REPO (${GH_REPO}) 的主机 (${ENV_GH_REPO_HOST}) 不一致，已中止发布！" >&2
          exit 1
        fi
      fi
      if [[ -n "$ENV_GH_REPO_HOST" ]]; then
        PINNED_GH_HOST="$ENV_GH_REPO_HOST"
        PINNED_GH_REPO_SPEC="${PINNED_GH_HOST}/${PINNED_GH_OWNER_REPO}"
        GH_REPO_ARGS=(-R "$PINNED_GH_REPO_SPEC")
      elif [[ -n "${GH_HOST:-}" ]]; then
        PINNED_GH_HOST="$(printf '%s' "${GH_HOST}" | tr '[:upper:]' '[:lower:]')"
        if [[ -n "$PINNED_GH_OWNER_REPO" ]]; then
          PINNED_GH_REPO_SPEC="${PINNED_GH_HOST}/${PINNED_GH_OWNER_REPO}"
          GH_REPO_ARGS=(-R "$PINNED_GH_REPO_SPEC")
        else
          GH_REPO_ARGS=(-R "$GH_REPO")
        fi
      else
        GH_REPO_ARGS=(-R "$GH_REPO")
      fi
    elif [[ -n "${GH_HOST:-}" ]]; then
      PINNED_GH_HOST="$(printf '%s' "${GH_HOST}" | tr '[:upper:]' '[:lower:]')"
    fi

    if [[ -n "$(git status --porcelain)" ]]; then
      echo "错误：当前 Git 工作区不干净（存在未提交或未跟踪改动），禁止执行 release！" >&2
      echo "请先提交或清理工作区后再重试。" >&2
      exit 1
    fi

    BUILD_COMMIT="$(git rev-parse HEAD)"

    VERIFIED_LOCAL_TAG_EXISTS=false
    VERIFIED_LOCAL_TAG_COMMIT=""
    VERIFIED_REMOTE_TAG_EXISTS=false
    VERIFIED_REMOTE_TAG_COMMIT=""
    RELEASE_EXISTS=false
    GH_VIEW_OUTPUT=""

    verify_release_tag_integrity "发版前预检" "$TAG_NAME" "$BUILD_COMMIT" "false"
    inspect_github_release "发版前预检" "$TAG_NAME" "$BUILD_COMMIT"

    RELEASE_STAGE_DIR="$(mktemp -d "${TMPDIR:-/tmp}/purestream-release-${TAG_NAME}.XXXXXX")"
    chmod 700 "$RELEASE_STAGE_DIR"
    RELEASE_BUILD_DIR="${RELEASE_STAGE_DIR}/gradle-build"
    mkdir -p "$RELEASE_BUILD_DIR"
    chmod 700 "$RELEASE_BUILD_DIR"
    TEMP_NOTES=""
    cleanup_release_temp() {
      if [[ -n "${TEMP_NOTES:-}" && -f "${TEMP_NOTES}" ]]; then
        rm -f "${TEMP_NOTES}" || true
      fi
      if [[ -n "${RELEASE_STAGE_DIR:-}" && -d "${RELEASE_STAGE_DIR}" ]]; then
        chmod -R u+w "${RELEASE_STAGE_DIR}" 2>/dev/null || true
        rm -rf "${RELEASE_STAGE_DIR}" || true
      fi
    }
    trap cleanup_release_temp EXIT

    RELEASE_GRADLE_ARGS=("${GRADLE_VER_ARGS[@]}" "-PpureStreamBuildDir=${RELEASE_BUILD_DIR}")
    if [[ "$SKIP_TESTS" == "true" ]]; then
      ./gradlew assembleRelease "${RELEASE_GRADLE_ARGS[@]}" --no-daemon --stacktrace
    else
      ./gradlew lintRelease testDebugUnitTest assembleRelease "${RELEASE_GRADLE_ARGS[@]}" --no-daemon --stacktrace
    fi

    verify_and_stage_apk "$TAG_NAME" "$RELEASE_STAGE_DIR" "$RELEASE_BUILD_DIR"

    OUT_APK_NAME="PureStream-${TAG_NAME}-universal-release.apk"
    OUT_SHA_NAME="${OUT_APK_NAME}.sha256"
    STAGED_APK="${RELEASE_STAGE_DIR}/${OUT_APK_NAME}"
    STAGED_SHA="${RELEASE_STAGE_DIR}/${OUT_SHA_NAME}"

    # ---- 推送前 TOCTOU 复检（防止构建期间 HEAD、工作区或远端 origin 标签发生漂移）----
    verify_release_tag_integrity "推送前复检" "$TAG_NAME" "$BUILD_COMMIT" "$RELEASE_EXISTS"

    # 确保本地与远端存在对应 Git 标签（已指向 BUILD_COMMIT 时跳过重复创建/推送，并兼容 detached HEAD）
    if [[ "$VERIFIED_LOCAL_TAG_EXISTS" != "true" ]]; then
      echo "==> 创建本地 Git 标签 ${TAG_NAME} -> ${BUILD_COMMIT}"
      git tag -a "$TAG_NAME" -m "PureStream ${TAG_NAME}" "$BUILD_COMMIT"
    fi
    if git symbolic-ref -q HEAD >/dev/null 2>&1; then
      echo "==> 推送当前分支 HEAD 至 origin（远端 GitHub CI 已关闭，不会触发云端构建）"
      git push origin HEAD
    else
      echo "==> 当前处于 detached HEAD (${BUILD_COMMIT})，跳过分支推送"
    fi
    if [[ "$VERIFIED_REMOTE_TAG_EXISTS" != "true" ]]; then
      echo "==> 推送标签 ${TAG_NAME} 至 origin"
      git push origin "$TAG_NAME"
    else
      echo "==> 远端标签 ${TAG_NAME} 已指向 ${BUILD_COMMIT}，跳过标签推送"
    fi

    # ---- 上传/创建 Release 前复检（确保本地与远端标签均已锁定到 BUILD_COMMIT 且 Release 状态一致）----
    verify_release_tag_integrity "上传前复检" "$TAG_NAME" "$BUILD_COMMIT" "true"
    inspect_github_release "上传前复检" "$TAG_NAME" "$BUILD_COMMIT"

    PRERELEASE_FLAG=()
    if [[ "$TAG_NAME" == *-* ]]; then
      PRERELEASE_FLAG+=(--prerelease)
    fi

    if [[ "$RELEASE_EXISTS" == "true" ]]; then
      echo "==> Release ${TAG_NAME} 已存在且已显式指定 --replace-assets，正在快照 Release 与资产身份并备份已有资产..."
      PRE_RELEASE_IDENTITY="$(parse_release_json "releaseIdentity" "$GH_VIEW_OUTPUT")"
      PRE_RELEASE_DATABASE_ID="$(parse_release_json "releaseDatabaseId" "$GH_VIEW_OUTPUT" 2>/dev/null || true)"
      PRE_ASSET_FINGERPRINT="$(parse_release_json "assetFingerprint" "$GH_VIEW_OUTPUT")"
      PRE_APK_IDENTITY="$(parse_release_json "assetIdentity" "$GH_VIEW_OUTPUT" "$OUT_APK_NAME" 2>/dev/null || true)"
      PRE_SHA_IDENTITY="$(parse_release_json "assetIdentity" "$GH_VIEW_OUTPUT" "$OUT_SHA_NAME" 2>/dev/null || true)"
      PRE_APK_ASSET_ID="$(parse_release_json "assetId" "$GH_VIEW_OUTPUT" "$OUT_APK_NAME" 2>/dev/null || true)"
      PRE_SHA_ASSET_ID="$(parse_release_json "assetId" "$GH_VIEW_OUTPUT" "$OUT_SHA_NAME" 2>/dev/null || true)"
      PRE_APK_DIGEST="$(parse_release_json "assetDigest" "$GH_VIEW_OUTPUT" "$OUT_APK_NAME" 2>/dev/null || true)"
      PRE_SHA_DIGEST="$(parse_release_json "assetDigest" "$GH_VIEW_OUTPUT" "$OUT_SHA_NAME" 2>/dev/null || true)"

      APK_EXISTED_BEFORE=false
      SHA_EXISTED_BEFORE=false
      EXISTING_ASSETS_TO_BACKUP=()
      NEWLY_ADDED_ASSETS=()
      if release_json_has_asset "$GH_VIEW_OUTPUT" "$OUT_APK_NAME"; then
        APK_EXISTED_BEFORE=true
        EXISTING_ASSETS_TO_BACKUP+=("$OUT_APK_NAME")
      else
        NEWLY_ADDED_ASSETS+=("$OUT_APK_NAME")
      fi
      if release_json_has_asset "$GH_VIEW_OUTPUT" "$OUT_SHA_NAME"; then
        SHA_EXISTED_BEFORE=true
        EXISTING_ASSETS_TO_BACKUP+=("$OUT_SHA_NAME")
      else
        NEWLY_ADDED_ASSETS+=("$OUT_SHA_NAME")
      fi

      BACKUP_DIR=""
      BACKUP_FILES=()
      PRE_APK_BACKUP_SHA256=""
      PRE_SHA_BACKUP_SHA256=""
      if [[ ${#EXISTING_ASSETS_TO_BACKUP[@]} -gt 0 ]]; then
        BACKUP_DIR="$PROJECT_ROOT/dist/.release-backup/${TAG_NAME}-$(date +%Y%m%d%H%M%S)-$$"
        mkdir -p "$BACKUP_DIR"
        for asset_name in "${EXISTING_ASSETS_TO_BACKUP[@]}"; do
          local_asset_id=""
          local_expected_digest=""
          if [[ "$asset_name" == "$OUT_APK_NAME" ]]; then
            local_asset_id="$PRE_APK_ASSET_ID"
            local_expected_digest="$PRE_APK_DIGEST"
          elif [[ "$asset_name" == "$OUT_SHA_NAME" ]]; then
            local_asset_id="$PRE_SHA_ASSET_ID"
            local_expected_digest="$PRE_SHA_DIGEST"
          fi
          echo "==> 备份已有 Release 资产：${asset_name} (release=${PRE_RELEASE_DATABASE_ID:-unknown}, asset=${local_asset_id:-unknown}) -> ${BACKUP_DIR}"
          if ! run_gh release download "$TAG_NAME" --pattern "$asset_name" --dir "$BACKUP_DIR" ${GH_REPO_ARGS[@]+"${GH_REPO_ARGS[@]}"}; then
            echo "错误：备份已有 Release 资产 ${asset_name} 失败，已在执行 --clobber 前中止发布！" >&2
            exit 1
          fi
          if [[ ! -f "${BACKUP_DIR}/${asset_name}" ]]; then
            echo "错误：备份文件 ${BACKUP_DIR}/${asset_name} 未生成，已在执行 --clobber 前中止发布！" >&2
            exit 1
          fi
          local_backup_sha256="$(compute_sha256_hex "${BACKUP_DIR}/${asset_name}")"
          if [[ "$local_expected_digest" =~ ^[0-9a-f]{64}$ && "$local_backup_sha256" != "$local_expected_digest" ]]; then
            echo "错误：备份资产 ${asset_name} 的 SHA-256 (${local_backup_sha256}) 与远端快照 digest (${local_expected_digest}) 不一致，已在执行 --clobber 前中止发布！" >&2
            exit 1
          fi
          if [[ "$asset_name" == "$OUT_APK_NAME" ]]; then
            PRE_APK_BACKUP_SHA256="$local_backup_sha256"
          elif [[ "$asset_name" == "$OUT_SHA_NAME" ]]; then
            PRE_SHA_BACKUP_SHA256="$local_backup_sha256"
          fi
          BACKUP_FILES+=("${BACKUP_DIR}/${asset_name}")
        done
      fi

      # ---- 备份完成后、执行 gh release upload 前最终完整性与身份漂移复检 ----
      verify_release_tag_integrity "备份后上传前最终复检" "$TAG_NAME" "$BUILD_COMMIT" "true"
      inspect_github_release "备份后上传前最终复检" "$TAG_NAME" "$BUILD_COMMIT"
      if [[ "$RELEASE_EXISTS" != "true" ]]; then
        echo "错误（备份后上传前最终复检）：Release ${TAG_NAME} 在备份期间状态变化（已不存在），已中止上传！" >&2
        exit 1
      fi
      POST_RELEASE_IDENTITY="$(parse_release_json "releaseIdentity" "$GH_VIEW_OUTPUT")"
      POST_ASSET_FINGERPRINT="$(parse_release_json "assetFingerprint" "$GH_VIEW_OUTPUT")"
      if [[ "$POST_RELEASE_IDENTITY" != "$PRE_RELEASE_IDENTITY" ]]; then
        echo "错误（备份后上传前最终复检）：Release ${TAG_NAME} 对象身份在备份期间发生漂移（${PRE_RELEASE_IDENTITY} -> ${POST_RELEASE_IDENTITY}），已中止覆盖上传！" >&2
        exit 1
      fi
      if [[ "$POST_ASSET_FINGERPRINT" != "$PRE_ASSET_FINGERPRINT" ]]; then
        echo "错误（备份后上传前最终复检）：Release ${TAG_NAME} 资产列表或资产 ID/元数据在备份期间发生漂移，已中止覆盖上传！" >&2
        exit 1
      fi
      verify_staged_sha256 "上传前最终复检" "$STAGED_APK" "$STAGED_SHA"

      if ! run_gh release upload "$TAG_NAME" "$STAGED_APK" "$STAGED_SHA" --clobber ${GH_REPO_ARGS[@]+"${GH_REPO_ARGS[@]}"}; then
        echo "错误：覆盖上传 Release ${TAG_NAME} 资产失败！正在核对 Release 与资产身份并执行最小范围回滚..." >&2
        ROLLBACK_HAD_ERROR=false

        CUR_GH_VIEW_OUTPUT=""
        if ! CUR_GH_VIEW_OUTPUT="$(run_gh release view "$TAG_NAME" --json id,databaseId,tagName,targetCommitish,assets ${GH_REPO_ARGS[@]+"${GH_REPO_ARGS[@]}"} 2>&1)"; then
          ROLLBACK_HAD_ERROR=true
          echo "警告：回滚前重新查询 Release ${TAG_NAME} 状态失败，为避免覆盖未知状态已跳过自动回滚：${CUR_GH_VIEW_OUTPUT}" >&2
        else
          CUR_RELEASE_IDENTITY="$(parse_release_json "releaseIdentity" "$CUR_GH_VIEW_OUTPUT" 2>/dev/null || true)"
          if [[ -z "$CUR_RELEASE_IDENTITY" || "$CUR_RELEASE_IDENTITY" != "$PRE_RELEASE_IDENTITY" ]]; then
            ROLLBACK_HAD_ERROR=true
            echo "警告：Release ${TAG_NAME} 对象身份已变更（${PRE_RELEASE_IDENTITY} -> ${CUR_RELEASE_IDENTITY:-unknown}），禁止覆盖不同 Release 对象，请手动核查恢复！" >&2
          else
            RESTORE_FILES=()
            RESTORE_NAMES=()
            if [[ "$APK_EXISTED_BEFORE" == "true" ]]; then
              CUR_APK_IDENTITY="$(parse_release_json "assetIdentity" "$CUR_GH_VIEW_OUTPUT" "$OUT_APK_NAME" 2>/dev/null || true)"
              if [[ -z "$CUR_APK_IDENTITY" ]]; then
                RESTORE_FILES+=("${BACKUP_DIR}/${OUT_APK_NAME}")
                RESTORE_NAMES+=("$OUT_APK_NAME")
              elif [[ "$CUR_APK_IDENTITY" == "$PRE_APK_IDENTITY" ]]; then
                echo "==> 资产 ${OUT_APK_NAME} 仍保持上传前身份 (${PRE_APK_IDENTITY})，无需覆盖恢复。" >&2
              elif asset_matches_staged_file "$CUR_GH_VIEW_OUTPUT" "$OUT_APK_NAME" "$STAGED_APK"; then
                RESTORE_FILES+=("${BACKUP_DIR}/${OUT_APK_NAME}")
                RESTORE_NAMES+=("$OUT_APK_NAME")
              else
                ROLLBACK_HAD_ERROR=true
                echo "警告：资产 ${OUT_APK_NAME} 的 SHA-256 digest 缺失或与本次上传产物不一致（无法证明归属，严禁按文件大小匹配覆写其他发布者的资产），跳过自动覆盖恢复，请手动核查！" >&2
              fi
            fi

            if [[ "$SHA_EXISTED_BEFORE" == "true" ]]; then
              CUR_SHA_IDENTITY="$(parse_release_json "assetIdentity" "$CUR_GH_VIEW_OUTPUT" "$OUT_SHA_NAME" 2>/dev/null || true)"
              if [[ -z "$CUR_SHA_IDENTITY" ]]; then
                RESTORE_FILES+=("${BACKUP_DIR}/${OUT_SHA_NAME}")
                RESTORE_NAMES+=("$OUT_SHA_NAME")
              elif [[ "$CUR_SHA_IDENTITY" == "$PRE_SHA_IDENTITY" ]]; then
                echo "==> 资产 ${OUT_SHA_NAME} 仍保持上传前身份 (${PRE_SHA_IDENTITY})，无需覆盖恢复。" >&2
              elif asset_matches_staged_file "$CUR_GH_VIEW_OUTPUT" "$OUT_SHA_NAME" "$STAGED_SHA"; then
                RESTORE_FILES+=("${BACKUP_DIR}/${OUT_SHA_NAME}")
                RESTORE_NAMES+=("$OUT_SHA_NAME")
              else
                ROLLBACK_HAD_ERROR=true
                echo "警告：资产 ${OUT_SHA_NAME} 的 SHA-256 digest 缺失或与本次上传产物不一致（无法证明归属，严禁按文件大小匹配覆写其他发布者的资产），跳过自动覆盖恢复，请手动核查！" >&2
              fi
            fi

            if [[ ${#RESTORE_FILES[@]} -gt 0 ]]; then
              echo "==> 正在自动恢复上传前已存在的 Release 资产：${RESTORE_NAMES[*]}" >&2
              if run_gh release upload "$TAG_NAME" "${RESTORE_FILES[@]}" --clobber ${GH_REPO_ARGS[@]+"${GH_REPO_ARGS[@]}"}; then
                echo "==> 已自动恢复上传前旧版 Release 资产。本地备份仍保留于：${BACKUP_DIR}" >&2
              else
                ROLLBACK_HAD_ERROR=true
                echo "警告：自动恢复旧版 Release 资产失败！本地备份保留于：${BACKUP_DIR}" >&2
              fi
            fi

            if [[ ${#NEWLY_ADDED_ASSETS[@]} -gt 0 ]]; then
              for new_asset in "${NEWLY_ADDED_ASSETS[@]}"; do
                if ! release_json_has_asset "$CUR_GH_VIEW_OUTPUT" "$new_asset"; then
                  echo "==> 新增资产 ${new_asset} 未残留在 Release 上，无需删除。" >&2
                  continue
                fi
                new_staged_file=""
                if [[ "$new_asset" == "$OUT_APK_NAME" ]]; then
                  new_staged_file="$STAGED_APK"
                elif [[ "$new_asset" == "$OUT_SHA_NAME" ]]; then
                  new_staged_file="$STAGED_SHA"
                fi
                if [[ -z "$new_staged_file" ]] || ! asset_matches_staged_file "$CUR_GH_VIEW_OUTPUT" "$new_asset" "$new_staged_file"; then
                  ROLLBACK_HAD_ERROR=true
                  echo "警告：新增资产 ${new_asset} 的 SHA-256 digest 缺失或与本次上传产物不一致（无法证明归属，严禁按文件大小匹配删除并发资产），跳过自动删除，请手动核查！" >&2
                  continue
                fi
                cur_new_asset_db_id="$(parse_release_json "assetDatabaseId" "$CUR_GH_VIEW_OUTPUT" "$new_asset" 2>/dev/null || true)"
                echo "==> 检查并清理上传失败遗留的新增资产（上传前不存在）：${new_asset} (assetId=${cur_new_asset_db_id:-unknown})" >&2
                DELETE_ASSET_OUTPUT=""
                if [[ -n "$PINNED_GH_OWNER_REPO" && "$cur_new_asset_db_id" =~ ^[0-9]+$ ]]; then
                  GH_API_HOST_ARGS=()
                  if [[ -n "$PINNED_GH_HOST" ]]; then
                    GH_API_HOST_ARGS=(--hostname "$PINNED_GH_HOST")
                  fi
                  if DELETE_ASSET_OUTPUT="$(run_gh api -X DELETE ${GH_API_HOST_ARGS[@]+"${GH_API_HOST_ARGS[@]}"} "repos/${PINNED_GH_OWNER_REPO}/releases/assets/${cur_new_asset_db_id}" 2>&1)"; then
                    echo "==> 已按资产 ID (${cur_new_asset_db_id}) 删除遗留新增资产：${new_asset}" >&2
                  elif grep -Eiq 'not found|no asset|HTTP 404' <<<"$DELETE_ASSET_OUTPUT"; then
                    echo "==> 新增资产 ${new_asset} (assetId=${cur_new_asset_db_id}) 已不存在，无需删除。" >&2
                  else
                    ROLLBACK_HAD_ERROR=true
                    echo "警告：按资产 ID (${cur_new_asset_db_id}) 删除遗留新增资产 ${new_asset} 失败：${DELETE_ASSET_OUTPUT}" >&2
                    if [[ ${#GH_API_HOST_ARGS[@]} -gt 0 ]]; then
                      echo "手动删除命令：gh api -X DELETE ${GH_API_HOST_ARGS[*]} repos/${PINNED_GH_OWNER_REPO}/releases/assets/${cur_new_asset_db_id}" >&2
                    else
                      echo "手动删除命令：gh api -X DELETE repos/${PINNED_GH_OWNER_REPO}/releases/assets/${cur_new_asset_db_id}" >&2
                    fi
                  fi
                elif DELETE_ASSET_OUTPUT="$(run_gh release delete-asset "$TAG_NAME" "$new_asset" -y ${GH_REPO_ARGS[@]+"${GH_REPO_ARGS[@]}"} 2>&1)"; then
                  echo "==> 已删除遗留新增资产：${new_asset}" >&2
                elif grep -Eiq 'not found|no asset|HTTP 404' <<<"$DELETE_ASSET_OUTPUT"; then
                  echo "==> 新增资产 ${new_asset} 未残留在 Release 上，无需删除。" >&2
                else
                  ROLLBACK_HAD_ERROR=true
                  echo "警告：删除遗留新增资产 ${new_asset} 失败：${DELETE_ASSET_OUTPUT}" >&2
                  if [[ ${#GH_REPO_ARGS[@]} -gt 0 ]]; then
                    echo "手动删除命令：gh release delete-asset ${TAG_NAME} ${new_asset} -y ${GH_REPO_ARGS[*]}" >&2
                  else
                    echo "手动删除命令：gh release delete-asset ${TAG_NAME} ${new_asset} -y" >&2
                  fi
                fi
              done
            fi
          fi
        fi

        if [[ ${#BACKUP_FILES[@]} -gt 0 ]]; then
          echo "手动恢复命令：" >&2
          if [[ ${#GH_REPO_ARGS[@]} -gt 0 ]]; then
            echo "  gh release upload ${TAG_NAME} ${BACKUP_FILES[*]} --clobber ${GH_REPO_ARGS[*]}" >&2
          else
            echo "  gh release upload ${TAG_NAME} ${BACKUP_FILES[*]} --clobber" >&2
          fi
        fi
        if [[ "$ROLLBACK_HAD_ERROR" == "true" ]]; then
          echo "回滚状态：部分或全部回滚步骤跳过/失败，请按上述命令核查并手动恢复（备份路径：${BACKUP_DIR:-无}）。" >&2
        else
          echo "回滚状态：已回滚至上传前资产集合（备份路径：${BACKUP_DIR:-无}）。" >&2
        fi
        exit 1
      fi

      if [[ -n "$BACKUP_DIR" && -d "$BACKUP_DIR" ]]; then
        rm -rf "$BACKUP_DIR"
        rmdir "$PROJECT_ROOT/dist/.release-backup" 2>/dev/null || true
      fi
    else
      NOTES_ARGS=()
      if [[ -n "$NOTES_FILE" && -f "$NOTES_FILE" ]]; then
        NOTES_ARGS=(--notes-file "$NOTES_FILE")
      else
        EXTRACTED_NOTES="$(extract_changelog_notes "$RAW_VER" || true)"
        if [[ -n "${EXTRACTED_NOTES// /}" ]]; then
          TEMP_NOTES="$(mktemp)"
          printf "%s\n" "$EXTRACTED_NOTES" > "$TEMP_NOTES"
          NOTES_ARGS=(--notes-file "$TEMP_NOTES")
        else
          NOTES_ARGS=(--generate-notes)
        fi
      fi

      verify_staged_sha256 "创建 Release 前最终复检" "$STAGED_APK" "$STAGED_SHA"

      echo "==> 正在从本机创建 GitHub Release ${TAG_NAME} 并上传 APK 与 SHA-256..."
      run_gh release create "$TAG_NAME" "$STAGED_APK" "$STAGED_SHA" \
        --verify-tag \
        --title "PureStream ${TAG_NAME}" \
        ${PRERELEASE_FLAG[@]+"${PRERELEASE_FLAG[@]}"} \
        ${NOTES_ARGS[@]+"${NOTES_ARGS[@]}"} \
        ${GH_REPO_ARGS[@]+"${GH_REPO_ARGS[@]}"}

      [[ -n "$TEMP_NOTES" && -f "$TEMP_NOTES" ]] && rm -f "$TEMP_NOTES"
      TEMP_NOTES=""
    fi

    echo "==> 本机发版完成：$(run_gh release view "$TAG_NAME" --json url -q .url ${GH_REPO_ARGS[@]+"${GH_REPO_ARGS[@]}"})"
    prune_merged_branches "false"
    ;;

  prune-branches)
    prune_merged_branches "$LOCAL_ONLY"
    ;;

  -h|--help|help)
    usage
    ;;

  *)
    echo "未知子命令：$CMD" >&2
    usage
    exit 1
    ;;
esac
