#!/usr/bin/env bash
# ==============================================================================
# PureStream 本机 CI 验证与本机 Release 编译/发布脚本
#
# 所有单元测试（含国内五平台实网探测）、R8 Release 编译签名与产物打包均在本机执行，
# 不依赖、不触发任何 GitHub Actions 云端 CI。
#
# 用法：
#   ./scripts/local-ci.sh                     # 默认执行完整本机 CI（单元测试 + Release 编译签名 + 产物校验）
#   ./scripts/local-ci.sh ci [vX.Y.Z] [--tv]  # 默认手机版，--tv 为电视与投影仪版
#   ./scripts/local-ci.sh lint [--tv]         # 仅静态审查所选版本
#   ./scripts/local-ci.sh test [--tv] [--tests PATTERN]  # 单元测试，可按类或方法筛选
#   ./scripts/local-ci.sh build [vX.Y.Z] [--tv] # 编译签名所选版本的 Release APK 至 dist/
#   ./scripts/local-ci.sh {test|build|ci} --macos  # 原生 macOS 客户端
#   ./scripts/local-ci.sh ci --all          # 三端编译和测试
#   ./scripts/local-ci.sh release <vX.Y.Z> [--skip-tests] [--publish --confirm-exclusive-writer]  # 同一草稿内核验全部三端
#                                             # 默认停在已核验的草稿。公开须同时启用两个发布参数
#                                             # --resume-draft ID 只补缺失产物，不替换已有资产
#   ./scripts/local-ci.sh {compare|compare-ui} --macos  # 可选性能对照
#   ./scripts/local-ci.sh test --suite       # 测试统一发布逻辑，无网络请求
#   ./scripts/local-ci.sh prune-branches [--local-only]
#                                             # 安全清理所有已合并入 main 的本地与远端遗留分支（保护 main 与未合并分支）
# ==============================================================================
set -euo pipefail

PROJECT_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$PROJECT_ROOT"

# 确保不被环境变量误判为海外 GitHub Actions Runner，默认完整执行国内实网回归测试
unset GITHUB_ACTIONS

# Keep the single-device build actions for incremental development. A release
# from the unified project must go through the three-artifact gate.
# The single-file Android test fixture has no application manifests. The
# actual repository must fail closed even if a client source is missing.
if [[ "${1:-}" == release && ( -e scripts/release-suite.py || -d macos || -d app/src ) ]]; then
  shift
  exec python3 scripts/release-suite.py release "$@"
fi
if [[ "${1:-}" == test && "${2:-}" == --suite ]]; then
  exec python3 scripts/test_release_suite.py
fi
if [[ "${2:-}" == --all && "${1:-}" == ci ]]; then
  shift 2
  exec python3 scripts/release-suite.py ci "$@"
fi
if [[ "${2:-}" == --macos ]]; then
  action=$1
  shift 2
  exec bash scripts/macos.sh "$action" "$@"
fi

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
  if [[ "$FLAVOR" == tv ]]; then
    sed -n 's/^val tvVersionName *= *"\([^"]*\)".*/\1/p' "$PROJECT_ROOT/app/build.gradle.kts"
    return
  fi
  sed -n 's/.*versionName *= *.*?: *"\([^"]*\)".*/\1/p' "$PROJECT_ROOT/app/build.gradle.kts" | head -n 1
}

read_default_version_code() {
  if [[ "$FLAVOR" == tv ]]; then
    sed -n 's/^val tvVersionCode *= *\([0-9][0-9]*\) *$/\1/p' "$PROJECT_ROOT/app/build.gradle.kts"
  else
    sed -n 's/^[[:space:]]*versionCode *= *.*?: *\([0-9][0-9]*\) *$/\1/p' "$PROJECT_ROOT/app/build.gradle.kts"
  fi
}

has_formal_release_keystore() {
  [[ "$FORMAL_SIGNING" == true ]]
}

extract_changelog_notes() {
  local ver="$1"
  local changelog="$PROJECT_ROOT/CHANGELOG.md"
  if [[ ! -f "$changelog" ]]; then
    return 1
  fi
  awk -v ver="$ver" '
    index($0, "## [" ver "]") == 1 { found=1; next }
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

compute_sha256_string_hex() {
  local input="$1"
  if command -v sha256sum >/dev/null 2>&1; then
    printf '%s' "$input" | sha256sum | awk '{print tolower($1)}'
  elif command -v shasum >/dev/null 2>&1; then
    printf '%s' "$input" | shasum -a 256 | awk '{print tolower($1)}'
  elif command -v openssl >/dev/null 2>&1; then
    printf '%s' "$input" | openssl dgst -sha256 | awk '{print tolower($NF)}'
  else
    echo "错误：本机缺少 sha256sum / shasum / openssl，无法计算 SHA-256 哈希！" >&2
    return 1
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

verify_and_stage_apk() (
  local version_tag="$1"
  local stage_dir="${2:-}"
  local build_dir="${3:-$PROJECT_ROOT/app/build}"
  local release_apk_dir="${build_dir}/outputs/apk/${FLAVOR}/release"
  if [[ ! -d "$release_apk_dir" ]]; then
    echo "错误：未在 ${release_apk_dir} 下找到编译产物目录" >&2
    exit 1
  fi
  local raw_apk="" candidate_apk
  while IFS= read -r -d '' candidate_apk; do
    if [[ -n "$raw_apk" ]]; then
      echo "错误：Release 目录存在多个 APK，无法确认唯一发布产物" >&2
      exit 1
    fi
    raw_apk="$candidate_apk"
  done < <(find "$release_apk_dir" -maxdepth 2 -type f -name "*.apk" ! -name "*unsigned*" -print0)
  if [[ -z "$raw_apk" ]]; then
    echo "错误：未在 ${release_apk_dir} 下找到编译产物 APK" >&2
    exit 1
  fi

  local out_name="$OUT_APK_NAME"
  local destination="${stage_dir:-$PROJECT_ROOT/dist}"
  mkdir -p "$destination"
  # Validate a private copy before replacing a previously good dist package.
  local target_dir
  target_dir="$(mktemp -d "$destination/.verify.XXXXXXXX")"
  trap 'rm -rf -- "$target_dir"' EXIT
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
  if [[ ! -x "$tools_dir/apksigner" || ! -x "$tools_dir/zipalign" || ! -x "$tools_dir/aapt" ]]; then
    echo "错误：缺少 Android Build Tools ${tools_version} 的 aapt、apksigner 或 zipalign" >&2
    exit 1
  fi
  local badging package_row
  badging="$("$tools_dir/aapt" dump badging "$out_apk")"
  package_row="${badging%%$'\n'*}"
  if [[ "$package_row" != "package: name='${EXPECTED_PACKAGE}' versionCode='${EXPECTED_VERSION_CODE}' versionName='${version_tag#v}'"* ]]; then
    echo "错误：APK 包名、版本号或版本码与本次构建不一致" >&2
    exit 1
  fi
  if [[ "$FLAVOR" == tv ]]; then
    if ! grep -q '^launchable-activity: ' <<<"$badging" ||
       ! grep -Eq "^leanback-launchable-activity: .*banner='[^']+'" <<<"$badging" ||
       ! grep -Fq "uses-feature-not-required: name='android.hardware.touchscreen'" <<<"$badging" ||
       ! grep -Fq "uses-feature-not-required: name='android.software.leanback'" <<<"$badging"; then
      echo "错误：电视 APK 缺少普通桌面入口、TV 桌面入口或横幅，或强制依赖触屏或 Leanback" >&2
      exit 1
    fi
    if ! grep -Fxq "sdkVersion:'23'" <<<"$badging" ||
       ! grep -Fxq "targetSdkVersion:'33'" <<<"$badging" ||
       grep -q '^maxSdkVersion:' <<<"$badging"; then
      echo "错误：电视 APK 需为最低 API 23、目标 API 33，且允许安装在更新的系统上" >&2
      exit 1
    fi
    local entries abi library
    entries="$("$tools_dir/aapt" list "$out_apk")"
    if grep -Eq '^assets/(regions\.psip|ip2region-LICENSE\.txt)$' <<<"$entries"; then
      echo "错误：电视 APK 包含手机离线 IP 库或其附属资源" >&2
      exit 1
    fi
    # A 32-bit Android system can only load the armeabi-v7a copy, even on a 64-bit SoC.
    # A single unrelated .so in the directory is not enough.
    while IFS= read -r library; do
      for abi in armeabi-v7a arm64-v8a x86 x86_64; do
        if ! grep -Fxq "lib/$abi/$library" <<<"$entries"; then
          echo "错误：电视 APK 缺少 $abi 本机库 $library" >&2
          exit 1
        fi
      done
    done < <(awk -F/ '$1 == "lib" && NF == 3 && $3 ~ /\.so$/ && !seen[$3]++ { print $3 }' <<<"$entries")
  fi
  "$tools_dir/zipalign" -c -P 16 -v 4 "$out_apk" | tail -n 1
  signature_report="$("$tools_dir/apksigner" verify --verbose "$out_apk")"
  grep -E "Verified using v[123] scheme" <<<"$signature_report"
  if [[ "$FLAVOR" == tv ]] && ! grep -Eq '^Verified using v1 scheme .*: true$' <<<"$signature_report"; then
    echo "错误：Android 6 所需的电视 APK V1 签名未通过校验" >&2
    exit 1
  fi
  if [[ "$FLAVOR" == tv ]] && ! grep -Eq '^Verified using v2 scheme .*: true$' <<<"$signature_report"; then
    echo "错误：Android 7 和 8 所需的电视 APK V2 签名未通过校验" >&2
    exit 1
  fi

  if has_formal_release_keystore; then
    if ! grep -Eq '^Verified using v3 scheme .*: true$' <<<"$signature_report"; then
      echo "错误：Release APK 未通过 V3 签名校验" >&2
      exit 1
    fi
    echo "签名状态：已使用正式 Release Keystore 签名"
  else
    echo "警告：未检测到正式 keystore.properties / KEYSTORE_PATH，当前产物使用了本机 Debug 签名回退！" >&2
  fi

  verify_staged_sha256 "本机校验" "$out_apk" "$out_sha"
  mv -f "$out_apk" "$destination/$out_name"
  mv -f "$out_sha" "$destination/$out_name.sha256"
  out_apk="$destination/$out_name"
  out_sha="$destination/$out_name.sha256"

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
)

usage() {
  sed -n '2,22p' "${BASH_SOURCE[0]}" | sed 's/^# \{0,1\}//'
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

# Shared jq prelude for strict RFC 8259 JSON parsing via `jq -Rs` (raw text slurp BEFORE `fromjson`).
# Prevents jq 1.7.1-apple from normalizing scientific-notation or decimal JSON number tokens
# (`1.234e3`, `1234e0`, `1234E+0`, `12340e-1`, `1234.0`, `0e0`, etc.) or non-RFC-8259 numbers
# (`1234.`, `1234.e0`, `+1234`, `01234`, `NaN`, `Infinity`) into plain integer `number` values.
# Preserves all JSON strings verbatim while rewriting valid RFC 8259 non-integer numbers into
# sentinel objects `{"__non_int_json_number__":"<raw>"}` so strict integer checks reject them
# consistently with python3 across single-shot and paginated-merge paths.
JQ_PARSE_STRICT_INT_JSON='
def parse_strict_json:
  gsub("(?<str>\"[^\"\\\\]*(?:\\\\.[^\"\\\\]*)*\")|(?<tok>[^\\t\\r\\n \"{}\\[\\]:,]+)";
    if .str != null then .str
    elif (.tok | test("^(?:true|false|null|-?(?:0|[1-9][0-9]*))$")) then .tok
    elif (.tok | test("^-?(?:0|[1-9][0-9]*)(?:\\.[0-9]+(?:[eE][+-]?[0-9]+)?|[eE][+-]?[0-9]+)$")) then
      ("{\"__non_int_json_number__\":" + (.tok | tojson) + "}")
    else
      error("invalid JSON token: \(.tok)")
    end
  ) | fromjson;
def fmt_json_val($v):
  if ($v | type) == "object" and ($v | length) == 1 and ($v | has("__non_int_json_number__")) and (($v.__non_int_json_number__ | type) == "string") then
    $v.__non_int_json_number__
  else
    ($v | tostring)
  end;
'

parse_release_json() {
  local mode="$1"
  local json_input="$2"
  local arg="${3:-}"
  if command -v python3 >/dev/null 2>&1; then
    python3 -c '
import json, re, sys

def _reject_json_constant(token):
    raise ValueError(f"invalid non-RFC-8259 JSON constant: {token}")

mode = sys.argv[1]
arg = sys.argv[2] if len(sys.argv) > 2 else ""
try:
    data = json.load(sys.stdin, parse_constant=_reject_json_constant)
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
    raw_id = norm_str(a.get("id")).strip()
    if raw_id.isdigit():
        return raw_id
    return ""

def extract_release_db_id(d):
    dbid = norm_str(d.get("databaseId")).strip()
    if dbid.isdigit():
        return dbid
    api_url = norm_str(d.get("apiUrl") or d.get("api_url")).strip()
    m = re.search(r"/releases/([0-9]+)$", api_url)
    if m:
        return m.group(1)
    upload_url = norm_str(d.get("uploadUrl") or d.get("upload_url")).strip()
    upload_base = upload_url.split("{", 1)[0].split("?", 1)[0]
    m2 = re.search(r"/releases/([0-9]+)/assets$", upload_base)
    if m2:
        return m2.group(1)
    return ""

def normalize_gh_api_host(host):
    h = host.strip().lower()
    if h in ("api.github.com", "uploads.github.com", "www.github.com", "ssh.github.com"):
        return "github.com"
    if h.startswith("uploads.") and "." in h[len("uploads."):]:
        return h[len("uploads."):]
    if h.startswith("api.") and "." in h[len("api."):]:
        return h[len("api."):]
    return h

def extract_repo_from_url(raw_url):
    u = norm_str(raw_url).strip()
    if not u:
        return ""
    u = u.split("{", 1)[0].split("?", 1)[0]
    m = re.match(r"^https?://([^/]+)(?:/api/(?:v3|uploads))?/repos/([^/]+/[^/]+)/releases(?:/|$)", u, re.IGNORECASE)
    if m:
        return f"{normalize_gh_api_host(m.group(1))}|{m.group(2)}"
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
elif mode == "tagName":
    print(norm_str(data.get("tagName")))
elif mode == "isPrerelease":
    val = data.get("isPrerelease")
    print("true" if val is True else "false" if val is False else "unknown")
elif mode == "isDraft":
    val = data.get("isDraft")
    if val is None and "draft" in data:
        val = data.get("draft")
    if isinstance(val, bool):
        print("true" if val else "false")
    else:
        print("unknown")
elif mode == "releaseNodeId":
    val = data.get("node_id")
    if not (isinstance(val, str) and val.strip()):
        val = data.get("id")
    if isinstance(val, str) and val.strip():
        print(val.strip())
        sys.exit(0)
    sys.exit(1)
elif mode == "releaseIdentity":
    rid = norm_str(data.get("id"))
    dbid = extract_release_db_id(data) or norm_str(data.get("databaseId"))
    tag = norm_str(data.get("tagName"))
    print(f"id={rid}|databaseId={dbid}|tagName={tag}")
elif mode == "releaseDatabaseId":
    dbid = extract_release_db_id(data)
    if dbid:
        print(dbid)
        sys.exit(0)
    sys.exit(1)
elif mode == "releaseUploadUrl":
    u = norm_str(data.get("uploadUrl") or data.get("upload_url")).strip()
    if u:
        print(u.split("{", 1)[0].split("?", 1)[0])
elif mode == "releaseApiUrl":
    print(norm_str(data.get("apiUrl") or data.get("api_url")).strip())
elif mode == "releaseUrl":
    print(norm_str(data.get("url") or data.get("html_url")).strip())
elif mode == "repoFromUrls":
    candidates = [
        data.get("apiUrl") or data.get("api_url"),
        data.get("uploadUrl") or data.get("upload_url"),
    ]
    for a in (data.get("assets") or []):
        if isinstance(a, dict):
            candidates.append(a.get("apiUrl"))
    for c in candidates:
        res = extract_repo_from_url(c)
        if res:
            print(res)
            sys.exit(0)
    sys.exit(1)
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
elif mode == "hasAssetByDatabaseId":
    assets = data.get("assets") or []
    found = any(isinstance(a, dict) and extract_asset_db_id(a) == arg for a in assets)
    sys.exit(0 if found else 1)
elif mode == "assetCountByName":
    assets = data.get("assets") or []
    count = sum(1 for a in assets if isinstance(a, dict) and norm_str(a.get("name")) == arg)
    print(count)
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
            if re.fullmatch(r"sha256:[0-9a-f]{64}", d):
                print(d[len("sha256:"):])
                sys.exit(0)
            sys.exit(1)
    sys.exit(1)
elif mode == "assetNodeId":
    assets = data.get("assets") or []
    for a in assets:
        if isinstance(a, dict) and norm_str(a.get("name")) == arg:
            val = a.get("node_id")
            if not (isinstance(val, str) and val.strip()):
                val = a.get("id")
            if isinstance(val, str) and val.strip():
                print(val.strip())
                sys.exit(0)
            sys.exit(1)
    sys.exit(1)
elif mode == "assetNodeIdByDatabaseId":
    assets = data.get("assets") or []
    for a in assets:
        if isinstance(a, dict) and extract_asset_db_id(a) == arg:
            val = a.get("node_id")
            if not (isinstance(val, str) and val.strip()):
                val = a.get("id")
            if isinstance(val, str) and val.strip():
                print(val.strip())
                sys.exit(0)
            sys.exit(1)
    sys.exit(1)
elif mode == "assetDigestByDatabaseId":
    assets = data.get("assets") or []
    for a in assets:
        if isinstance(a, dict) and extract_asset_db_id(a) == arg:
            d = norm_str(a.get("digest")).strip().lower()
            if re.fullmatch(r"sha256:[0-9a-f]{64}", d):
                print(d[len("sha256:"):])
                sys.exit(0)
            sys.exit(1)
    sys.exit(1)
else:
    sys.exit(2)
' "$mode" "$arg" <<<"$json_input"
    return $?
  elif command -v jq >/dev/null 2>&1; then
    case "$mode" in
      targetCommitish)
        jq -Rsr "${JQ_PARSE_STRICT_INT_JSON}"'parse_strict_json | if type != "object" then error("not object") else (.targetCommitish // "") end' <<<"$json_input"
        ;;
      tagName)
        jq -Rsr "${JQ_PARSE_STRICT_INT_JSON}"'parse_strict_json | if type != "object" then error("not object") else (.tagName // "") end' <<<"$json_input"
        ;;
      isPrerelease)
        jq -Rsr "${JQ_PARSE_STRICT_INT_JSON}"'parse_strict_json | if type != "object" then error("not object")
               elif (.isPrerelease | type) == "boolean" then (.isPrerelease | tostring)
               else "unknown" end' <<<"$json_input"
        ;;
      isDraft)
        jq -Rsr "${JQ_PARSE_STRICT_INT_JSON}"'parse_strict_json | if type != "object" then error("not object")
               elif (has("isDraft") and (.isDraft | type) == "boolean") then (.isDraft | tostring)
               elif (has("draft") and (.draft | type) == "boolean") then (.draft | tostring)
               else "unknown" end' <<<"$json_input"
        ;;
      releaseNodeId)
        jq -e -Rsr "${JQ_PARSE_STRICT_INT_JSON}"'
          parse_strict_json | select(type == "object")
          | (if ((.node_id | type) == "string") and ((.node_id | gsub("^\\s+|\\s+$"; "")) | length) > 0 then (.node_id | gsub("^\\s+|\\s+$"; ""))
             elif ((.id | type) == "string") and ((.id | gsub("^\\s+|\\s+$"; "")) | length) > 0 then (.id | gsub("^\\s+|\\s+$"; ""))
             else empty end)
        ' <<<"$json_input"
        ;;
      releaseIdentity)
        jq -Rsr "${JQ_PARSE_STRICT_INT_JSON}"'
          parse_strict_json | if type != "object" then error("not object") else
            (
              ((if (.databaseId | type) == "number" or (.databaseId | type) == "string" then (.databaseId | tostring) else "" end) | select(test("^[0-9]+$")))
              // (((.apiUrl // .api_url // "") | capture("/releases/(?<id>[0-9]+)$") | .id)?)
              // (((.uploadUrl // .upload_url // "") | split("{")[0] | split("?")[0] | capture("/releases/(?<id>[0-9]+)/assets$") | .id)?)
              // fmt_json_val(.databaseId // "")
            ) as $dbid
            | "id=\(fmt_json_val(.id // ""))|databaseId=\($dbid)|tagName=\(.tagName // "")"
          end
        ' <<<"$json_input"
        ;;
      releaseDatabaseId)
        jq -e -Rsr "${JQ_PARSE_STRICT_INT_JSON}"'
          parse_strict_json | select(type == "object")
          | ((if (.databaseId | type) == "number" or (.databaseId | type) == "string" then (.databaseId | tostring) else "" end) | select(test("^[0-9]+$")))
          // (((.apiUrl // .api_url // "") | capture("/releases/(?<id>[0-9]+)$") | .id)?)
          // (((.uploadUrl // .upload_url // "") | split("{")[0] | split("?")[0] | capture("/releases/(?<id>[0-9]+)/assets$") | .id)?)
        ' <<<"$json_input"
        ;;
      releaseUploadUrl)
        jq -Rsr "${JQ_PARSE_STRICT_INT_JSON}"'parse_strict_json | if type != "object" then error("not object") else ((.uploadUrl // .upload_url // "") | split("{")[0] | split("?")[0]) end' <<<"$json_input"
        ;;
      releaseApiUrl)
        jq -Rsr "${JQ_PARSE_STRICT_INT_JSON}"'parse_strict_json | if type != "object" then error("not object") else (.apiUrl // .api_url // "") end' <<<"$json_input"
        ;;
      releaseUrl)
        jq -Rsr "${JQ_PARSE_STRICT_INT_JSON}"'parse_strict_json | if type != "object" then error("not object") elif ((.url // "") | length) > 0 then .url else (.html_url // "") end' <<<"$json_input"
        ;;
      repoFromUrls)
        jq -e -Rsr "${JQ_PARSE_STRICT_INT_JSON}"'
          parse_strict_json | select(type == "object")
          | first(
            [(.apiUrl // .api_url // ""), (.uploadUrl // .upload_url // ""), ((.assets // [])[] | (.apiUrl // ""))][]
            | split("{")[0] | split("?")[0]
            | capture("^https?://(?<host>[^/]+)(?:/api/(?:v3|uploads))?/repos/(?<repo>[^/]+/[^/]+)/releases(?:/|$)")
            | (.host | ascii_downcase
                | if . == "api.github.com" or . == "uploads.github.com" or . == "www.github.com" or . == "ssh.github.com" then "github.com"
                  elif startswith("uploads.") then ltrimstr("uploads.")
                  elif startswith("api.") then ltrimstr("api.")
                  else . end) + "|" + .repo
          )
        ' <<<"$json_input"
        ;;
      assetFingerprint)
        jq -Rsr "${JQ_PARSE_STRICT_INT_JSON}"'parse_strict_json | if type != "object" then error("not object") else (.assets // []) | map("\(.name // "")\tid=\(fmt_json_val(.id // ""))|databaseId=\(fmt_json_val(.databaseId // ""))|apiUrl=\(.apiUrl // "")|url=\(.url // "")|size=\(fmt_json_val(.size // ""))|updatedAt=\(.updatedAt // "")|digest=\(.digest // "")") | sort | .[] end' <<<"$json_input"
        ;;
      hasAsset)
        jq -e -Rs --arg name "$arg" "${JQ_PARSE_STRICT_INT_JSON}"'parse_strict_json | if type != "object" then error("not object") else any((.assets // [])[]; (type == "object") and ((.name // "") == $name)) end' >/dev/null <<<"$json_input"
        ;;
      hasAssetByDatabaseId)
        jq -e -Rs --arg id "$arg" "${JQ_PARSE_STRICT_INT_JSON}"'
          parse_strict_json | if type != "object" then error("not object") else
            any((.assets // [])[];
              (type == "object") and ((first(
                ((if (.databaseId | type) == "number" or (.databaseId | type) == "string" then (.databaseId | tostring) else "" end) | select(test("^[0-9]+$"))),
                (((.apiUrl // "") | capture("/releases/assets/(?<id>[0-9]+)$") | .id)? // empty),
                ((if (.id | type) == "number" or (.id | type) == "string" then (.id | tostring) else "" end) | select(test("^[0-9]+$")))
              ) // "") == $id))
          end
        ' >/dev/null <<<"$json_input"
        ;;
      assetCountByName)
        jq -Rsr --arg name "$arg" "${JQ_PARSE_STRICT_INT_JSON}"'parse_strict_json | if type != "object" then error("not object") else [(.assets // [])[] | select((type == "object") and ((.name // "") == $name))] | length end' <<<"$json_input"
        ;;
      assetIdentity)
        jq -e -Rsr --arg name "$arg" "${JQ_PARSE_STRICT_INT_JSON}"'
          parse_strict_json | select(type == "object")
          | [(.assets // [])[] | select((type == "object") and ((.name // "") == $name)) |
              "id=\(fmt_json_val(.id // ""))|databaseId=\(fmt_json_val(.databaseId // ""))|apiUrl=\(.apiUrl // "")|url=\(.url // "")|size=\(fmt_json_val(.size // ""))|updatedAt=\(.updatedAt // "")|digest=\(.digest // "")"]
          | if length == 0 then empty else sort | .[] end
        ' <<<"$json_input"
        ;;
      assetId)
        jq -e -Rsr --arg name "$arg" "${JQ_PARSE_STRICT_INT_JSON}"'parse_strict_json | select(type == "object") | first((.assets // [])[] | select((type == "object") and ((.name // "") == $name)) | fmt_json_val(.databaseId // .id // ""))' <<<"$json_input"
        ;;
      assetDatabaseId)
        jq -e -Rsr --arg name "$arg" "${JQ_PARSE_STRICT_INT_JSON}"'
          parse_strict_json | select(type == "object")
          | first((.assets // [])[] | select((type == "object") and ((.name // "") == $name)) |
              (((if (.databaseId | type) == "number" or (.databaseId | type) == "string" then (.databaseId | tostring) else "" end) | select(test("^[0-9]+$")))
                // ((.apiUrl // "") | capture("/releases/assets/(?<id>[0-9]+)$") | .id)))
        ' <<<"$json_input"
        ;;
      assetSize)
        jq -e -Rsr --arg name "$arg" "${JQ_PARSE_STRICT_INT_JSON}"'parse_strict_json | select(type == "object") | first((.assets // [])[] | select((type == "object") and ((.name // "") == $name)) | fmt_json_val(.size // ""))' <<<"$json_input"
        ;;
      assetDigest)
        jq -e -Rsr --arg name "$arg" "${JQ_PARSE_STRICT_INT_JSON}"'
          parse_strict_json | select(type == "object")
          | first((.assets // [])[] | select((type == "object") and ((.name // "") == $name))
              | ((.digest // "") | ascii_downcase | select(test("^sha256:[0-9a-f]{64}$")) | sub("^sha256:"; "")))
        ' <<<"$json_input"
        ;;
      assetNodeId)
        jq -e -Rsr --arg name "$arg" "${JQ_PARSE_STRICT_INT_JSON}"'
          parse_strict_json | select(type == "object")
          | first((.assets // [])[] | select((type == "object") and ((.name // "") == $name)) |
              (if ((.node_id | type) == "string") and ((.node_id | gsub("^\\s+|\\s+$"; "")) | length) > 0 then (.node_id | gsub("^\\s+|\\s+$"; ""))
               elif ((.id | type) == "string") and ((.id | gsub("^\\s+|\\s+$"; "")) | length) > 0 then (.id | gsub("^\\s+|\\s+$"; ""))
               else empty end))
        ' <<<"$json_input"
        ;;
      assetNodeIdByDatabaseId)
        jq -e -Rsr --arg id "$arg" "${JQ_PARSE_STRICT_INT_JSON}"'
          parse_strict_json | select(type == "object")
          | first((.assets // [])[] | select(
              (type == "object") and ((first(
                ((if (.databaseId | type) == "number" or (.databaseId | type) == "string" then (.databaseId | tostring) else "" end) | select(test("^[0-9]+$"))),
                (((.apiUrl // "") | capture("/releases/assets/(?<id>[0-9]+)$") | .id)? // empty),
                ((if (.id | type) == "number" or (.id | type) == "string" then (.id | tostring) else "" end) | select(test("^[0-9]+$")))
              ) // "") == $id))
              | (if ((.node_id | type) == "string") and ((.node_id | gsub("^\\s+|\\s+$"; "")) | length) > 0 then (.node_id | gsub("^\\s+|\\s+$"; ""))
                 elif ((.id | type) == "string") and ((.id | gsub("^\\s+|\\s+$"; "")) | length) > 0 then (.id | gsub("^\\s+|\\s+$"; ""))
                 else empty end))
        ' <<<"$json_input"
        ;;
      assetDigestByDatabaseId)
        jq -e -Rsr --arg id "$arg" "${JQ_PARSE_STRICT_INT_JSON}"'
          parse_strict_json | select(type == "object")
          | first((.assets // [])[] | select(
              (type == "object") and ((first(
                ((if (.databaseId | type) == "number" or (.databaseId | type) == "string" then (.databaseId | tostring) else "" end) | select(test("^[0-9]+$"))),
                (((.apiUrl // "") | capture("/releases/assets/(?<id>[0-9]+)$") | .id)? // empty),
                ((if (.id | type) == "number" or (.id | type) == "string" then (.id | tostring) else "" end) | select(test("^[0-9]+$")))
              ) // "") == $id))
              | ((.digest // "") | ascii_downcase | select(test("^sha256:[0-9a-f]{64}$")) | sub("^sha256:"; "")))
        ' <<<"$json_input"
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

parse_uploaded_asset_id() {
  local json_input="$1"
  if command -v python3 >/dev/null 2>&1; then
    python3 -c '
import json, sys

def _reject_json_constant(token):
    raise ValueError(f"invalid non-RFC-8259 JSON constant: {token}")

try:
    data = json.load(sys.stdin, parse_constant=_reject_json_constant)
except Exception:
    sys.exit(1)
if not isinstance(data, dict):
    sys.exit(1)
for key in ("id", "databaseId"):
    val = data.get(key)
    if val is not None and not isinstance(val, bool):
        s = str(val).strip()
        if s.isdigit():
            print(s)
            sys.exit(0)
sys.exit(1)
' <<<"$json_input"
    return $?
  elif command -v jq >/dev/null 2>&1; then
    jq -e -Rsr "${JQ_PARSE_STRICT_INT_JSON}"'
      parse_strict_json | select(type == "object")
      | (if (.id | type) == "number" or ((.id | type) == "string" and (.id | gsub("^\\s+|\\s+$"; "") | test("^[0-9]+$"))) then (.id | tostring | gsub("^\\s+|\\s+$"; ""))
         elif (.databaseId | type) == "number" or ((.databaseId | type) == "string" and (.databaseId | gsub("^\\s+|\\s+$"; "") | test("^[0-9]+$"))) then (.databaseId | tostring | gsub("^\\s+|\\s+$"; ""))
         else empty end) | select(test("^[0-9]+$"))
    ' <<<"$json_input"
    return $?
  else
    return 1
  fi
}

parse_uploaded_asset_node_id() {
  local json_input="$1"
  if command -v python3 >/dev/null 2>&1; then
    python3 -c '
import json, sys

def _reject_json_constant(token):
    raise ValueError(f"invalid non-RFC-8259 JSON constant: {token}")

try:
    data = json.load(sys.stdin, parse_constant=_reject_json_constant)
except Exception:
    sys.exit(1)
if not isinstance(data, dict):
    sys.exit(1)
val = data.get("node_id")
if isinstance(val, str) and val.strip():
    print(val.strip())
    sys.exit(0)
sys.exit(1)
' <<<"$json_input"
    return $?
  elif command -v jq >/dev/null 2>&1; then
    jq -e -Rsr "${JQ_PARSE_STRICT_INT_JSON}"'parse_strict_json | select(type == "object") | select((.node_id | type) == "string") | .node_id | gsub("^\\s+|\\s+$"; "") | select(length > 0)' <<<"$json_input"
    return $?
  else
    return 1
  fi
}

parse_asset_metadata_node_id() {
  local json_input="$1"
  local expected_asset_db_id="$2"
  local expected_asset_name="$3"

  if command -v python3 >/dev/null 2>&1; then
    python3 -c '
import json, sys

def _reject_json_constant(token):
    raise ValueError(f"invalid non-RFC-8259 JSON constant: {token}")

expected_id, expected_name = sys.argv[1:3]
try:
    data = json.load(sys.stdin, parse_constant=_reject_json_constant)
except Exception:
    sys.exit(1)
if not isinstance(data, dict):
    sys.exit(1)

actual_id = ""
for key in ("id", "databaseId"):
    val = data.get(key)
    if val is not None and not isinstance(val, bool):
        s = str(val).strip()
        if s.isdigit():
            actual_id = s
            break
if actual_id != expected_id:
    sys.exit(1)

actual_name = data.get("name")
if not isinstance(actual_name, str) or actual_name != expected_name:
    sys.exit(1)

node_id = data.get("node_id")
if isinstance(node_id, str) and node_id.strip():
    print(node_id.strip())
    sys.exit(0)
sys.exit(1)
' "$expected_asset_db_id" "$expected_asset_name" <<<"$json_input"
    return $?
  elif command -v jq >/dev/null 2>&1; then
    jq -e -Rsr \
      --arg expected_id "$expected_asset_db_id" \
      --arg expected_name "$expected_asset_name" "${JQ_PARSE_STRICT_INT_JSON}"'
      parse_strict_json | select(type == "object")
      | (if (.id | type) == "number" or ((.id | type) == "string" and (.id | gsub("^\\s+|\\s+$"; "") | test("^[0-9]+$"))) then (.id | tostring | gsub("^\\s+|\\s+$"; ""))
         elif (.databaseId | type) == "number" or ((.databaseId | type) == "string" and (.databaseId | gsub("^\\s+|\\s+$"; "") | test("^[0-9]+$"))) then (.databaseId | tostring | gsub("^\\s+|\\s+$"; ""))
         else "" end) as $aid
      | select($aid == $expected_id)
      | select((.name | type) == "string" and .name == $expected_name)
      | select((.node_id | type) == "string")
      | .node_id | gsub("^\\s+|\\s+$"; "") | select(length > 0)
    ' <<<"$json_input"
    return $?
  else
    return 1
  fi
}

resolve_uploaded_asset_node_id() {
  local gh_host="$1"
  local gh_owner_repo="$2"
  local asset_name="$3"
  local asset_db_id="$4"
  local upload_resp="$5"

  local node_id=""
  node_id="$(parse_uploaded_asset_node_id "$upload_resp" 2>/dev/null || true)"
  if [[ -n "$node_id" ]]; then
    printf '%s\n' "$node_id"
    return 0
  fi

  if [[ ! "$asset_db_id" =~ ^[0-9]+$ || -z "$gh_host" || -z "$gh_owner_repo" ]]; then
    echo "错误：资产 ${asset_name} 上传响应未提供 node_id，且缺少有效的资产数字 ID (${asset_db_id:-missing}) 或仓库标识，无法回查补全 node_id！" >&2
    return 1
  fi

  echo "==> 上传响应未包含资产 ${asset_name} (assetId=${asset_db_id}) 的 node_id，正在按资产 ID 回查元数据补全 node_id..." >&2
  local asset_meta_resp=""
  if ! asset_meta_resp="$(run_gh api --hostname "$gh_host" \
      -H "Accept: application/vnd.github+json" \
      "repos/${gh_owner_repo}/releases/assets/${asset_db_id}" 2>&1)"; then
    echo "错误：按资产 ID (${asset_db_id}) 回查 ${asset_name} 元数据以补全 node_id 失败：${asset_meta_resp}" >&2
    return 1
  fi

  node_id="$(parse_asset_metadata_node_id "$asset_meta_resp" "$asset_db_id" "$asset_name" 2>/dev/null || true)"
  if [[ -z "$node_id" ]]; then
    echo "错误：资产 ${asset_name} (assetId=${asset_db_id}) 元数据回查响应仍缺失有效 node_id 或 id/name 不匹配，无法原子绑定资产身份！" >&2
    return 1
  fi

  printf '%s\n' "$node_id"
  return 0
}

parse_created_release_json() {
  local mode="$1"
  local json_input="$2"
  if command -v python3 >/dev/null 2>&1; then
    python3 -c '
import json, sys

def _reject_json_constant(token):
    raise ValueError(f"invalid non-RFC-8259 JSON constant: {token}")

mode = sys.argv[1]
try:
    data = json.load(sys.stdin, parse_constant=_reject_json_constant)
except Exception:
    sys.exit(1)

if not isinstance(data, dict):
    sys.exit(1)

def norm_str(v):
    if v is None or isinstance(v, bool):
        return ""
    return str(v)

if mode == "databaseId":
    for key in ("id", "databaseId"):
        v = data.get(key)
        if v is not None and not isinstance(v, bool):
            s = str(v).strip()
            if s.isdigit():
                print(s)
                sys.exit(0)
    sys.exit(1)
elif mode == "nodeId":
    v = data.get("node_id")
    if isinstance(v, str) and v.strip():
        print(v.strip())
        sys.exit(0)
    sys.exit(1)
elif mode == "isDraft":
    v = data.get("draft")
    if v is None and "isDraft" in data:
        v = data.get("isDraft")
    if isinstance(v, bool):
        print("true" if v else "false")
    else:
        print("unknown")
elif mode == "tagName":
    print(norm_str(data.get("tag_name") if "tag_name" in data else data.get("tagName")))
elif mode == "targetCommitish":
    print(norm_str(data.get("target_commitish") if "target_commitish" in data else data.get("targetCommitish")))
elif mode == "uploadUrl":
    u = norm_str(data.get("upload_url") if "upload_url" in data else data.get("uploadUrl")).strip()
    if u:
        print(u.split("{", 1)[0].split("?", 1)[0])
elif mode == "apiUrl":
    print(norm_str(data.get("url")).strip())
elif mode == "releaseUrl":
    print(norm_str(data.get("html_url")).strip())
else:
    sys.exit(2)
' "$mode" <<<"$json_input"
    return $?
  elif command -v jq >/dev/null 2>&1; then
    case "$mode" in
      databaseId)
        jq -e -Rsr "${JQ_PARSE_STRICT_INT_JSON}"'
          parse_strict_json | select(type == "object")
          | (if (.id | type) == "number" or ((.id | type) == "string" and (.id | gsub("^\\s+|\\s+$"; "") | test("^[0-9]+$"))) then (.id | tostring | gsub("^\\s+|\\s+$"; ""))
             elif (.databaseId | type) == "number" or ((.databaseId | type) == "string" and (.databaseId | gsub("^\\s+|\\s+$"; "") | test("^[0-9]+$"))) then (.databaseId | tostring | gsub("^\\s+|\\s+$"; ""))
             else empty end) | select(test("^[0-9]+$"))
        ' <<<"$json_input"
        ;;
      nodeId)
        jq -e -Rsr "${JQ_PARSE_STRICT_INT_JSON}"'parse_strict_json | select(type == "object") | select((.node_id | type) == "string") | .node_id | gsub("^\\s+|\\s+$"; "") | select(length > 0)' <<<"$json_input"
        ;;
      isDraft)
        jq -Rsr "${JQ_PARSE_STRICT_INT_JSON}"'parse_strict_json | if type != "object" then error("not object")
               elif (has("draft") and (.draft | type) == "boolean") then (.draft | tostring)
               elif (has("isDraft") and (.isDraft | type) == "boolean") then (.isDraft | tostring)
               else "unknown" end' <<<"$json_input"
        ;;
      tagName)
        jq -Rsr "${JQ_PARSE_STRICT_INT_JSON}"'parse_strict_json | if type != "object" then error("not object") elif has("tag_name") then (.tag_name // "") else (.tagName // "") end' <<<"$json_input"
        ;;
      targetCommitish)
        jq -Rsr "${JQ_PARSE_STRICT_INT_JSON}"'parse_strict_json | if type != "object" then error("not object") elif has("target_commitish") then (.target_commitish // "") else (.targetCommitish // "") end' <<<"$json_input"
        ;;
      uploadUrl)
        jq -Rsr "${JQ_PARSE_STRICT_INT_JSON}"'parse_strict_json | if type != "object" then error("not object") else ((if has("upload_url") then (.upload_url // "") else (.uploadUrl // "") end) | split("{")[0] | split("?")[0]) end' <<<"$json_input"
        ;;
      apiUrl)
        jq -Rsr "${JQ_PARSE_STRICT_INT_JSON}"'parse_strict_json | if type != "object" then error("not object") else ((.url // "") | tostring) end' <<<"$json_input"
        ;;
      releaseUrl)
        jq -Rsr "${JQ_PARSE_STRICT_INT_JSON}"'parse_strict_json | if type != "object" then error("not object") else ((.html_url // "") | tostring) end' <<<"$json_input"
        ;;
      *)
        return 2
        ;;
    esac
    return $?
  else
    echo "错误：本机缺少 python3 与 jq，无法解析新建 Release 响应 JSON。" >&2
    return 1
  fi
}

parse_repo_view_json() {
  local json_input="$1"
  if command -v python3 >/dev/null 2>&1; then
    python3 -c '
import json, re, sys

def _reject_json_constant(token):
    raise ValueError(f"invalid non-RFC-8259 JSON constant: {token}")

try:
    data = json.load(sys.stdin, parse_constant=_reject_json_constant)
except Exception:
    sys.exit(1)
if not isinstance(data, dict):
    sys.exit(1)
slug = str(data.get("nameWithOwner") or "").strip()
if not re.fullmatch(r"[^/\s]+/[^/\s]+", slug):
    sys.exit(1)
url = str(data.get("url") or "").strip()
host = "github.com"
m = re.match(r"^https?://([^/]+)/", url, re.IGNORECASE)
if m:
    h = m.group(1).strip().lower()
    if h in ("api.github.com", "uploads.github.com", "www.github.com", "ssh.github.com"):
        host = "github.com"
    elif h:
        host = h
print(f"{host}|{slug}")
' <<<"$json_input"
    return $?
  elif command -v jq >/dev/null 2>&1; then
    jq -e -Rsr "${JQ_PARSE_STRICT_INT_JSON}"'
      parse_strict_json | select(type == "object")
      | (.nameWithOwner // "") as $slug
      | select(($slug | type) == "string" and ($slug | test("^[^/\\s]+/[^/\\s]+$")))
      | (((.url // "") | capture("^https?://(?<h>[^/]+)/") | .h | ascii_downcase)? // "github.com") as $h
      | (if $h == "api.github.com" or $h == "uploads.github.com" or $h == "www.github.com" or $h == "ssh.github.com" then "github.com" else $h end) + "|" + $slug
    ' <<<"$json_input"
    return $?
  else
    return 1
  fi
}

build_create_release_payload_json() {
  local out_file="$1"
  local tag_name="$2"
  local target_commitish="$3"
  local release_name="$4"
  local is_prerelease="$5"
  local notes_file="${6:-}"
  local draft_flag="${7:-true}"

  if command -v python3 >/dev/null 2>&1; then
    python3 -c '
import json, sys

out_file, tag_name, target_commitish, release_name, is_prerelease, notes_file, draft_flag = sys.argv[1:8]
payload = {
    "tag_name": tag_name,
    "target_commitish": target_commitish,
    "name": release_name,
    "draft": (draft_flag == "true"),
    "prerelease": (is_prerelease == "true"),
}
if notes_file:
    with open(notes_file, "r", encoding="utf-8") as nf:
        payload["body"] = nf.read()
    payload["generate_release_notes"] = False
else:
    payload["generate_release_notes"] = True

with open(out_file, "w", encoding="utf-8") as of:
    json.dump(payload, of, ensure_ascii=False, allow_nan=False)
' "$out_file" "$tag_name" "$target_commitish" "$release_name" "$is_prerelease" "$notes_file" "$draft_flag"
    return $?
  elif command -v jq >/dev/null 2>&1; then
    local pre_bool="false"
    local draft_bool="false"
    [[ "$is_prerelease" == "true" ]] && pre_bool="true"
    [[ "$draft_flag" == "true" ]] && draft_bool="true"
    if [[ -n "$notes_file" ]]; then
      jq -n \
        --arg tag_name "$tag_name" \
        --arg target_commitish "$target_commitish" \
        --arg name "$release_name" \
        --argjson draft "$draft_bool" \
        --argjson prerelease "$pre_bool" \
        --rawfile body "$notes_file" \
        '{tag_name:$tag_name, target_commitish:$target_commitish, name:$name, draft:$draft, prerelease:$prerelease, body:$body, generate_release_notes:false}' \
        > "$out_file"
    else
      jq -n \
        --arg tag_name "$tag_name" \
        --arg target_commitish "$target_commitish" \
        --arg name "$release_name" \
        --argjson draft "$draft_bool" \
        --argjson prerelease "$pre_bool" \
        '{tag_name:$tag_name, target_commitish:$target_commitish, name:$name, draft:$draft, prerelease:$prerelease, generate_release_notes:true}' \
        > "$out_file"
    fi
    return $?
  else
    echo "错误：本机缺少 python3 与 jq，无法构造创建 Release 请求 JSON。" >&2
    return 1
  fi
}

# Validates REST `GET repos/{owner}/{repo}/releases/{release_id}` response for a draft Release
# BEFORE publishing (`PATCH {"draft": false}`).
# Verifies: draft === true, exact id & node_id, tag_name == expected_tag, and BOTH bound assets
# (exact name count 1, exact numeric id, exact node_id, exact integer size, and sha256 digest or NEED_DOWNLOAD).
# Outputs "<apk_status>\t<sha_status>" on stdout when valid.
verify_draft_release_rest_json() {
  local json_input="$1"
  local phase_label="$2"
  local expected_tag="$3"
  local expected_rel_db_id="$4"
  local expected_rel_node_id="$5"
  local apk_name="$6"
  local expected_apk_db_id="$7"
  local expected_apk_node_id="$8"
  local expected_apk_size="$9"
  local expected_apk_sha="${10}"
  local apk_dl_ok="${11}"
  local sha_name="${12}"
  local expected_sha_db_id="${13}"
  local expected_sha_node_id="${14}"
  local expected_sha_size="${15}"
  local expected_sha_sha="${16}"
  local sha_dl_ok="${17}"

  if command -v python3 >/dev/null 2>&1; then
    python3 -c '
import json, re, sys

(
    phase_label,
    expected_tag,
    expected_rel_db_id,
    expected_rel_node_id,
    apk_name,
    expected_apk_db_id,
    expected_apk_node_id,
    expected_apk_size,
    expected_apk_sha,
    apk_dl_ok,
    sha_name,
    expected_sha_db_id,
    expected_sha_node_id,
    expected_sha_size,
    expected_sha_sha,
    sha_dl_ok,
) = sys.argv[1:17]

def fail(msg):
    sys.stderr.write(f"警告（{phase_label}）：{msg}\n")
    sys.exit(1)

def _reject_json_constant(token):
    raise ValueError(f"invalid non-RFC-8259 JSON constant: {token}")

try:
    rel = json.load(sys.stdin, parse_constant=_reject_json_constant)
except Exception as exc:
    fail(f"解析草稿 Release 核查响应 JSON 失败：{exc}")

if not isinstance(rel, dict):
    fail("草稿 Release 核查响应格式无效（非 JSON 对象）！")

actual_db_id = rel.get("id")
if actual_db_id is None or isinstance(actual_db_id, bool) or str(actual_db_id).strip() != expected_rel_db_id:
    fail(f"草稿 Release ID 不匹配（actual={actual_db_id!r}, expected={expected_rel_db_id}）！")

actual_node_id = rel.get("node_id")
if not isinstance(actual_node_id, str) or actual_node_id.strip() != expected_rel_node_id:
    fail(f"草稿 Release node_id 不匹配（actual={actual_node_id!r}, expected={expected_rel_node_id}）！")

is_draft = rel.get("draft")
if not isinstance(is_draft, bool) or is_draft is not True:
    fail(f"Release {expected_tag} (releaseId={expected_rel_db_id}) 已非草稿状态（draft={is_draft!r}），拒绝继续发布！")

actual_tag = rel.get("tag_name")
if not isinstance(actual_tag, str) or actual_tag != expected_tag:
    fail(f"草稿 Release 标签不匹配（actual={actual_tag!r}, expected={expected_tag!r}）！")

assets = rel.get("assets")
if not isinstance(assets, list):
    fail(f"草稿 Release {expected_tag} (releaseId={expected_rel_db_id}) 缺少 assets 列表！")

digits_re = re.compile(r"^[0-9]+$")
digest_re = re.compile(r"^sha256:([0-9a-f]{64})$")

def check_asset(asset_name, expected_db_id, expected_node_id, expected_size_str, expected_sha, already_dl_ok):
    expected_node_id = expected_node_id.strip()
    if not expected_node_id:
        fail(f"草稿资产 {asset_name} 缺少期望的 node_id，拒绝发布！")
    if not digits_re.fullmatch(expected_size_str.strip()):
        fail(f"草稿资产 {asset_name} 缺少有效的期望字节大小 ({expected_size_str!r})！")
    expected_size_int = int(expected_size_str.strip())
    matches = [a for a in assets if isinstance(a, dict) and a.get("name") == asset_name]
    if len(matches) != 1:
        fail(f"草稿 Release {expected_tag} (releaseId={expected_rel_db_id}) 资产 {asset_name} 数量异常（count={len(matches)}，期望 1）！")
    a = matches[0]
    aid = a.get("id")
    if aid is None or isinstance(aid, bool) or str(aid).strip() != expected_db_id:
        fail(f"草稿资产 {asset_name} 数字 ID 不匹配（actual={aid!r}, expected={expected_db_id}）！")
    nid = a.get("node_id")
    if not isinstance(nid, str) or not nid.strip():
        fail(f"草稿资产 {asset_name} (assetId={expected_db_id}) 缺少有效 node_id！")
    nid = nid.strip()
    if nid != expected_node_id:
        fail(f"草稿资产 {asset_name} node_id 不匹配（actual={nid}, expected={expected_node_id}）！")
    item_size = a.get("size")
    if isinstance(item_size, bool) or not isinstance(item_size, int) or item_size != expected_size_int:
        fail(f"草稿资产 {asset_name} (assetId={expected_db_id}, nodeId={nid}) 字节大小不匹配（actual={item_size!r}, expected={expected_size_int}）！")
    raw_digest = a.get("digest")
    if isinstance(raw_digest, str) and raw_digest.strip():
        m = digest_re.fullmatch(raw_digest.strip().lower())
        if not m:
            fail(f"草稿资产 {asset_name} (assetId={expected_db_id}, nodeId={nid}) 远端 digest 格式无效 ({raw_digest!r})！")
        if m.group(1) != expected_sha.strip().lower():
            fail(f"草稿资产 {asset_name} (assetId={expected_db_id}, nodeId={nid}) 远端 sha256 digest ({m.group(1)}) 与上传产物 SHA-256 ({expected_sha}) 不一致！")
        return "VERIFIED"
    if already_dl_ok == "true":
        return "VERIFIED"
    return "NEED_DOWNLOAD"

apk_st = check_asset(apk_name, expected_apk_db_id, expected_apk_node_id, expected_apk_size, expected_apk_sha, apk_dl_ok)
sha_st = check_asset(sha_name, expected_sha_db_id, expected_sha_node_id, expected_sha_size, expected_sha_sha, sha_dl_ok)
print(f"{apk_st}\t{sha_st}")
' \
      "$phase_label" \
      "$expected_tag" \
      "$expected_rel_db_id" \
      "$expected_rel_node_id" \
      "$apk_name" \
      "$expected_apk_db_id" \
      "$expected_apk_node_id" \
      "$expected_apk_size" \
      "$expected_apk_sha" \
      "$apk_dl_ok" \
      "$sha_name" \
      "$expected_sha_db_id" \
      "$expected_sha_node_id" \
      "$expected_sha_size" \
      "$expected_sha_sha" \
      "$sha_dl_ok" <<<"$json_input"
    return $?
  elif command -v jq >/dev/null 2>&1; then
    local jq_out=""
    if ! jq_out="$(jq -e -Rsr \
      --arg phase_label "$phase_label" \
      --arg expected_tag "$expected_tag" \
      --arg expected_rel_db_id "$expected_rel_db_id" \
      --arg expected_rel_node_id "$expected_rel_node_id" \
      --arg apk_name "$apk_name" \
      --arg expected_apk_db_id "$expected_apk_db_id" \
      --arg expected_apk_node_id "$expected_apk_node_id" \
      --arg expected_apk_size "$expected_apk_size" \
      --arg expected_apk_sha "$expected_apk_sha" \
      --arg apk_dl_ok "$apk_dl_ok" \
      --arg sha_name "$sha_name" \
      --arg expected_sha_db_id "$expected_sha_db_id" \
      --arg expected_sha_node_id "$expected_sha_node_id" \
      --arg expected_sha_size "$expected_sha_size" \
      --arg expected_sha_sha "$expected_sha_sha" \
      --arg sha_dl_ok "$sha_dl_ok" "${JQ_PARSE_STRICT_INT_JSON}"'
      def fail($m): error("警告（\($phase_label)）：\($m)");
      def size_matches($a; $exp_sz):
        ($a | has("size"))
        and (($a.size | type) == "number")
        and (($a.size | floor) == $a.size)
        and ($a.size == $exp_sz)
        and (($a.size | tostring) == ($exp_sz | tostring));
      def check_draft_asset($assets; $aname; $eid; $enode; $esize_str; $esha; $dl_ok):
        ($enode | gsub("^\\s+|\\s+$"; "")) as $exp_nid
        | ($esize_str | gsub("^\\s+|\\s+$"; "")) as $exp_sz_s
        | if ($exp_nid | length) == 0 then
            fail("草稿资产 \($aname) 缺少期望的 node_id，拒绝发布！")
          elif ($exp_sz_s | test("^[0-9]+$") | not) then
            fail("草稿资产 \($aname) 缺少有效的期望字节大小 (\($esize_str))！")
          else
            ($exp_sz_s | tonumber) as $exp_sz
            | [$assets[] | select((type == "object") and (.name == $aname))] as $m
            | if ($m | length) != 1 then
                fail("草稿 Release \($expected_tag) (releaseId=\($expected_rel_db_id)) 资产 \($aname) 数量异常（count=\($m | length)，期望 1）！")
              else
                $m[0] as $a
                | (if ($a.id | type) == "number" or (($a.id | type) == "string" and ($a.id | gsub("^\\s+|\\s+$"; "") | test("^[0-9]+$"))) then ($a.id | tostring | gsub("^\\s+|\\s+$"; "")) else "" end) as $aid
                | if $aid != $eid then
                    fail("草稿资产 \($aname) 数字 ID 不匹配（actual=\(fmt_json_val($a.id)), expected=\($eid)）！")
                  elif (($a.node_id | type) != "string") or (($a.node_id | gsub("^\\s+|\\s+$"; "")) | length) == 0 then
                    fail("草稿资产 \($aname) (assetId=\($aid)) 缺少有效 node_id！")
                  else
                    ($a.node_id | gsub("^\\s+|\\s+$"; "")) as $nid
                    | if $nid != $exp_nid then
                        fail("草稿资产 \($aname) node_id 不匹配（actual=\($nid), expected=\($exp_nid)）！")
                      elif (size_matches($a; $exp_sz) | not) then
                        fail("草稿资产 \($aname) (assetId=\($aid), nodeId=\($nid)) 字节大小不匹配（actual=\(fmt_json_val($a.size)), expected=\($exp_sz)）！")
                      elif (($a.digest | type) == "string") and (($a.digest | gsub("^\\s+|\\s+$"; "")) | length) > 0 then
                        ($a.digest | gsub("^\\s+|\\s+$"; "") | ascii_downcase) as $d
                        | if ($d | test("^sha256:[0-9a-f]{64}$") | not) then
                            fail("草稿资产 \($aname) (assetId=\($aid), nodeId=\($nid)) 远端 digest 格式无效！")
                          elif ($d | sub("^sha256:"; "")) != ($esha | ascii_downcase) then
                            fail("草稿资产 \($aname) (assetId=\($aid), nodeId=\($nid)) 远端 sha256 digest 与上传产物 SHA-256 不一致！")
                          else "VERIFIED" end
                      elif $dl_ok == "true" then "VERIFIED"
                      else "NEED_DOWNLOAD" end
                  end
              end
          end;

      parse_strict_json
      | if (type != "object") then fail("草稿 Release 核查响应格式无效！")
        else
          (if (.id | type) == "number" or ((.id | type) == "string" and (.id | gsub("^\\s+|\\s+$"; "") | test("^[0-9]+$"))) then (.id | tostring | gsub("^\\s+|\\s+$"; "")) else "" end) as $rid
          | if $rid != $expected_rel_db_id then
              fail("草稿 Release ID 不匹配（actual=\(fmt_json_val(.id)), expected=\($expected_rel_db_id)）！")
            elif ((.node_id | type) != "string") or ((.node_id | gsub("^\\s+|\\s+$"; "")) != $expected_rel_node_id) then
              fail("草稿 Release node_id 不匹配（actual=\(.node_id), expected=\($expected_rel_node_id)）！")
            elif ((.draft | type) != "boolean") or (.draft != true) then
              fail("Release \($expected_tag) (releaseId=\($expected_rel_db_id)) 已非草稿状态（draft=\(.draft)），拒绝继续发布！")
            elif ((.tag_name | type) != "string") or (.tag_name != $expected_tag) then
              fail("草稿 Release 标签不匹配（actual=\(.tag_name), expected=\($expected_tag)）！")
            elif ((.assets | type) != "array") then
              fail("草稿 Release \($expected_tag) (releaseId=\($expected_rel_db_id)) 缺少 assets 列表！")
            else
              (check_draft_asset(.assets; $apk_name; $expected_apk_db_id; $expected_apk_node_id; $expected_apk_size; $expected_apk_sha; $apk_dl_ok)) as $apk_st
              | (check_draft_asset(.assets; $sha_name; $expected_sha_db_id; $expected_sha_node_id; $expected_sha_size; $expected_sha_sha; $sha_dl_ok)) as $sha_st
              | "\($apk_st)\t\($sha_st)"
            end
        end
    ' <<<"$json_input" 2>&1)"; then
      echo "$jq_out" >&2
      return 1
    fi
    printf '%s\n' "$jq_out"
    return 0
  else
    echo "错误：本机缺少 python3 与 jq，无法解析草稿 Release 核查响应。" >&2
    return 1
  fi
}

# If REST `PATCH repos/{owner}/{repo}/releases/{release_id}` response includes an `assets` array,
# verify BOTH bound assets (exact name count 1, exact numeric id, exact node_id, exact integer size,
# and when present, matching sha256 digest) are still attached right in the PATCH response.
# If `assets` is omitted or null, succeeds so post-publish atomic GraphQL verification remains authoritative.
verify_published_release_patch_assets_if_present() {
  local json_input="$1"
  local phase_label="$2"
  local expected_tag="$3"
  local expected_rel_db_id="$4"
  local apk_name="$5"
  local expected_apk_db_id="$6"
  local expected_apk_node_id="$7"
  local expected_apk_size="$8"
  local expected_apk_sha="$9"
  local sha_name="${10}"
  local expected_sha_db_id="${11}"
  local expected_sha_node_id="${12}"
  local expected_sha_size="${13}"
  local expected_sha_sha="${14}"

  if command -v python3 >/dev/null 2>&1; then
    python3 -c '
import json, re, sys

(
    phase_label,
    expected_tag,
    expected_rel_db_id,
    apk_name,
    expected_apk_db_id,
    expected_apk_node_id,
    expected_apk_size,
    expected_apk_sha,
    sha_name,
    expected_sha_db_id,
    expected_sha_node_id,
    expected_sha_size,
    expected_sha_sha,
) = sys.argv[1:14]

def fail(msg):
    sys.stderr.write(f"警告（{phase_label}）：{msg}\n")
    sys.exit(1)

def _reject_json_constant(token):
    raise ValueError(f"invalid non-RFC-8259 JSON constant: {token}")

try:
    rel = json.load(sys.stdin, parse_constant=_reject_json_constant)
except Exception as exc:
    fail(f"解析 PATCH 发布响应 JSON 失败：{exc}")

if not isinstance(rel, dict):
    fail("PATCH 发布响应格式无效（非 JSON 对象）！")

if "assets" not in rel or rel["assets"] is None:
    sys.exit(0)

assets = rel["assets"]
if not isinstance(assets, list):
    fail(f"Release {expected_tag} (releaseId={expected_rel_db_id}) PATCH 响应中的 assets 字段格式无效！")

digits_re = re.compile(r"^[0-9]+$")
digest_re = re.compile(r"^sha256:([0-9a-f]{64})$")

def check_asset(asset_name, expected_db_id, expected_node_id, expected_size_str, expected_sha):
    expected_node_id = expected_node_id.strip()
    if not expected_node_id:
        fail(f"PATCH 响应核验：资产 {asset_name} 缺少期望的 node_id！")
    if not digits_re.fullmatch(expected_size_str.strip()):
        fail(f"PATCH 响应核验：资产 {asset_name} 缺少有效的期望字节大小 ({expected_size_str!r})！")
    expected_size_int = int(expected_size_str.strip())
    matches = [a for a in assets if isinstance(a, dict) and a.get("name") == asset_name]
    if len(matches) != 1:
        fail(f"Release {expected_tag} (releaseId={expected_rel_db_id}) PATCH 响应中资产 {asset_name} 数量异常（count={len(matches)}，期望 1）！")
    a = matches[0]
    aid = a.get("id")
    if aid is None or isinstance(aid, bool) or str(aid).strip() != expected_db_id:
        fail(f"PATCH 响应中资产 {asset_name} 数字 ID 不匹配（actual={aid!r}, expected={expected_db_id}）！")
    nid = a.get("node_id")
    if not isinstance(nid, str) or not nid.strip():
        fail(f"PATCH 响应中资产 {asset_name} (assetId={expected_db_id}) 缺少有效 node_id！")
    nid = nid.strip()
    if nid != expected_node_id:
        fail(f"PATCH 响应中资产 {asset_name} node_id 不匹配（actual={nid}, expected={expected_node_id}）！")
    item_size = a.get("size")
    if isinstance(item_size, bool) or not isinstance(item_size, int) or item_size != expected_size_int:
        fail(f"PATCH 响应中资产 {asset_name} (assetId={expected_db_id}, nodeId={nid}) 字节大小不匹配（actual={item_size!r}, expected={expected_size_int}）！")
    raw_digest = a.get("digest")
    if isinstance(raw_digest, str) and raw_digest.strip():
        m = digest_re.fullmatch(raw_digest.strip().lower())
        if not m:
            fail(f"PATCH 响应中资产 {asset_name} (assetId={expected_db_id}, nodeId={nid}) digest 格式无效 ({raw_digest!r})！")
        if m.group(1) != expected_sha.strip().lower():
            fail(f"PATCH 响应中资产 {asset_name} (assetId={expected_db_id}, nodeId={nid}) sha256 digest ({m.group(1)}) 与上传产物 SHA-256 ({expected_sha}) 不一致！")

check_asset(apk_name, expected_apk_db_id, expected_apk_node_id, expected_apk_size, expected_apk_sha)
check_asset(sha_name, expected_sha_db_id, expected_sha_node_id, expected_sha_size, expected_sha_sha)
' \
      "$phase_label" \
      "$expected_tag" \
      "$expected_rel_db_id" \
      "$apk_name" \
      "$expected_apk_db_id" \
      "$expected_apk_node_id" \
      "$expected_apk_size" \
      "$expected_apk_sha" \
      "$sha_name" \
      "$expected_sha_db_id" \
      "$expected_sha_node_id" \
      "$expected_sha_size" \
      "$expected_sha_sha" <<<"$json_input"
    return $?
  elif command -v jq >/dev/null 2>&1; then
    local jq_out=""
    if ! jq_out="$(jq -e -Rsr \
      --arg phase_label "$phase_label" \
      --arg expected_tag "$expected_tag" \
      --arg expected_rel_db_id "$expected_rel_db_id" \
      --arg apk_name "$apk_name" \
      --arg expected_apk_db_id "$expected_apk_db_id" \
      --arg expected_apk_node_id "$expected_apk_node_id" \
      --arg expected_apk_size "$expected_apk_size" \
      --arg expected_apk_sha "$expected_apk_sha" \
      --arg sha_name "$sha_name" \
      --arg expected_sha_db_id "$expected_sha_db_id" \
      --arg expected_sha_node_id "$expected_sha_node_id" \
      --arg expected_sha_size "$expected_sha_size" \
      --arg expected_sha_sha "$expected_sha_sha" "${JQ_PARSE_STRICT_INT_JSON}"'
      def fail($m): error("警告（\($phase_label)）：\($m)");
      def size_matches($a; $exp_sz):
        ($a | has("size"))
        and (($a.size | type) == "number")
        and (($a.size | floor) == $a.size)
        and ($a.size == $exp_sz)
        and (($a.size | tostring) == ($exp_sz | tostring));
      def check_patch_asset($assets; $aname; $eid; $enode; $esize_str; $esha):
        ($enode | gsub("^\\s+|\\s+$"; "")) as $exp_nid
        | ($esize_str | gsub("^\\s+|\\s+$"; "")) as $exp_sz_s
        | if ($exp_nid | length) == 0 then
            fail("PATCH 响应核验：资产 \($aname) 缺少期望的 node_id！")
          elif ($exp_sz_s | test("^[0-9]+$") | not) then
            fail("PATCH 响应核验：资产 \($aname) 缺少有效的期望字节大小 (\($esize_str))！")
          else
            ($exp_sz_s | tonumber) as $exp_sz
            | [$assets[] | select((type == "object") and (.name == $aname))] as $m
            | if ($m | length) != 1 then
                fail("Release \($expected_tag) (releaseId=\($expected_rel_db_id)) PATCH 响应中资产 \($aname) 数量异常（count=\($m | length)，期望 1）！")
              else
                $m[0] as $a
                | (if ($a.id | type) == "number" or (($a.id | type) == "string" and ($a.id | gsub("^\\s+|\\s+$"; "") | test("^[0-9]+$"))) then ($a.id | tostring | gsub("^\\s+|\\s+$"; "")) else "" end) as $aid
                | if $aid != $eid then
                    fail("PATCH 响应中资产 \($aname) 数字 ID 不匹配（actual=\(fmt_json_val($a.id)), expected=\($eid)）！")
                  elif (($a.node_id | type) != "string") or (($a.node_id | gsub("^\\s+|\\s+$"; "")) | length) == 0 then
                    fail("PATCH 响应中资产 \($aname) (assetId=\($aid)) 缺少有效 node_id！")
                  else
                    ($a.node_id | gsub("^\\s+|\\s+$"; "")) as $nid
                    | if $nid != $exp_nid then
                        fail("PATCH 响应中资产 \($aname) node_id 不匹配（actual=\($nid), expected=\($exp_nid)）！")
                      elif (size_matches($a; $exp_sz) | not) then
                        fail("PATCH 响应中资产 \($aname) (assetId=\($aid), nodeId=\($nid)) 字节大小不匹配（actual=\(fmt_json_val($a.size)), expected=\($exp_sz)）！")
                      elif (($a.digest | type) == "string") and (($a.digest | gsub("^\\s+|\\s+$"; "")) | length) > 0 then
                        ($a.digest | gsub("^\\s+|\\s+$"; "") | ascii_downcase) as $d
                        | if ($d | test("^sha256:[0-9a-f]{64}$") | not) then
                            fail("PATCH 响应中资产 \($aname) (assetId=\($aid), nodeId=\($nid)) digest 格式无效！")
                          elif ($d | sub("^sha256:"; "")) != ($esha | ascii_downcase) then
                            fail("PATCH 响应中资产 \($aname) (assetId=\($aid), nodeId=\($nid)) sha256 digest 与上传产物 SHA-256 不一致！")
                          else "OK" end
                      else "OK" end
                  end
              end
          end;

      parse_strict_json
      | if (type != "object") then fail("PATCH 发布响应格式无效！")
        elif ((has("assets") | not) or (.assets == null)) then "SKIPPED"
        elif ((.assets | type) != "array") then fail("Release \($expected_tag) (releaseId=\($expected_rel_db_id)) PATCH 响应中的 assets 字段格式无效！")
        else
          (check_patch_asset(.assets; $apk_name; $expected_apk_db_id; $expected_apk_node_id; $expected_apk_size; $expected_apk_sha)) as $_a
          | (check_patch_asset(.assets; $sha_name; $expected_sha_db_id; $expected_sha_node_id; $expected_sha_size; $expected_sha_sha)) as $_s
          | "OK"
        end
    ' <<<"$json_input" 2>&1)"; then
      echo "$jq_out" >&2
      return 1
    fi
    return 0
  else
    echo "错误：本机缺少 python3 与 jq，无法校验 PATCH 发布响应资产。" >&2
    return 1
  fi
}

# Atomically validates ONE single `gh api graphql` joint response covering:
#   - live remote tag ref outer `ref.target.oid` == expected_tag_outer_oid (rejecting annotated -> lightweight or tag-object swaps)
#     AND peeled nested annotated Tag -> Commit leaf (`__typename == "Commit"`, `oid == expected_commit`)
#   - Release existence, isDraft === false, tagName == expected_tag, tagCommit.oid == expected_commit
#   - Release databaseId == expected_release_db_id and (when known) id == expected_release_node_id
#   - non-empty Release url
#   - aliased name-filtered `apkAssets` & `shaAssets` connections (supporting >100 unrelated assets):
#     pageInfo.hasNextPage != true, totalCount (when present) == 1, exact single asset per name,
#     UNCONDITIONAL non-empty expected_node_id & node.id == expected_node_id, strict exact integer
#     `node.size == expected_size` BEFORE digest / inherited download proof, and sha256 digest
#     verification (or explicit NEED_DOWNLOAD when digest is absent).
# Outputs "<apk_status>\t<sha_status>\t<release_url>" on stdout when valid.
parse_joint_graphql_verification() {
  local json_input="$1"
  local phase_label="$2"
  local expected_tag="$3"
  local expected_commit="$4"
  local expected_tag_outer_oid="$5"
  local expected_rel_db_id="$6"
  local expected_rel_node_id="$7"
  local apk_name="$8"
  local expected_apk_size="$9"
  local expected_apk_sha="${10}"
  local expected_apk_node_id="${11}"
  local apk_already_dl_verified="${12}"
  local sha_name="${13}"
  local expected_sha_size="${14}"
  local expected_sha_sha="${15}"
  local expected_sha_node_id="${16}"
  local sha_already_dl_verified="${17}"

  if command -v python3 >/dev/null 2>&1; then
    python3 -c '
import json, re, sys

(
    phase_label,
    expected_tag,
    expected_commit,
    expected_tag_outer_oid,
    expected_rel_db_id,
    expected_rel_node_id,
    apk_name,
    expected_apk_size,
    expected_apk_sha,
    expected_apk_node_id,
    apk_dl_ok,
    sha_name,
    expected_sha_size,
    expected_sha_sha,
    expected_sha_node_id,
    sha_dl_ok,
) = sys.argv[1:17]

def fail(msg):
    sys.stderr.write(f"警告（{phase_label}）：{msg}\n")
    sys.exit(1)

def _reject_json_constant(token):
    raise ValueError(f"invalid non-RFC-8259 JSON constant: {token}")

try:
    root = json.load(sys.stdin, parse_constant=_reject_json_constant)
except Exception as exc:
    fail(f"解析原子 GraphQL 联合核查响应 JSON 失败：{exc}")

if not isinstance(root, dict):
    fail("原子 GraphQL 联合核查响应格式无效（非 JSON 对象）！")

errors = root.get("errors")
if errors:
    first_msg = ""
    if isinstance(errors, list) and errors:
        e0 = errors[0]
        first_msg = e0.get("message", str(e0)) if isinstance(e0, dict) else str(e0)
    else:
        first_msg = str(errors)
    fail(f"原子 GraphQL 联合核查返回 errors：{first_msg}")

data = root.get("data")
repo = data.get("repository") if isinstance(data, dict) else None
if not isinstance(repo, dict):
    fail("原子 GraphQL 联合核查响应缺少 data.repository 对象！")

sha40_re = re.compile(r"^[0-9a-fA-F]{40}$")
digest_re = re.compile(r"^sha256:([0-9a-f]{64})$")
digits_re = re.compile(r"^[0-9]+$")
expected_commit_lc = expected_commit.strip().lower()
expected_outer_oid_clean = expected_tag_outer_oid.strip()
if not sha40_re.fullmatch(expected_outer_oid_clean):
    fail(f"缺少有效的期望标签外层对象 OID ({expected_tag_outer_oid!r})！")
expected_outer_oid_lc = expected_outer_oid_clean.lower()

# 1. Verify live remote tag ref outer target OID BEFORE peeling, then peel up to 6 hops to Commit leaf
ref = repo.get("ref")
if not isinstance(ref, dict):
    fail(f"远端标签 refs/tags/{expected_tag} 不存在或无法解析！")
outer_target = ref.get("target")
if not isinstance(outer_target, dict):
    fail(f"远端标签 refs/tags/{expected_tag} 缺少有效 target 对象！")
outer_oid = outer_target.get("oid")
if not isinstance(outer_oid, str) or not sha40_re.fullmatch(outer_oid.strip()):
    fail(f"远端标签 refs/tags/{expected_tag} 外层对象 OID 无效 ({outer_oid!r})！")
if outer_oid.strip().lower() != expected_outer_oid_lc:
    fail(
        f"发版终态标签核查失败：远端标签 {expected_tag} 外层对象 OID 已漂移 "
        f"({outer_oid.strip()} != {expected_outer_oid_clean}，可能被替换为轻量标签或其他标签对象)！"
    )

target = outer_target
hops = 0
while isinstance(target, dict) and isinstance(target.get("target"), dict) and hops < 6:
    target = target.get("target")
    hops += 1
if not isinstance(target, dict):
    fail(f"远端标签 refs/tags/{expected_tag} 缺少有效 target 对象！")
if isinstance(target.get("target"), dict):
    fail(f"远端标签嵌套层数超出支持范围，未能剥离至 Commit 对象（refs/tags/{expected_tag}）！")
leaf_typename = target.get("__typename")
if not isinstance(leaf_typename, str) or leaf_typename.strip() != "Commit":
    fail(f"远端标签嵌套层数超出支持范围，未能剥离至 Commit 对象（__typename={leaf_typename!r}）！")
ref_oid = target.get("oid")
if not isinstance(ref_oid, str) or not sha40_re.fullmatch(ref_oid.strip()):
    fail(f"远端标签 refs/tags/{expected_tag} 目标提交 OID 无效 ({ref_oid!r})！")
if ref_oid.strip().lower() != expected_commit_lc:
    fail(f"发版终态标签核查失败：远端标签 {expected_tag} 已漂移至 {ref_oid.strip()}，与构建锁定提交 ({expected_commit}) 不一致！")

# 2. Verify live Release object, isDraft == false, identity, tagName, tagCommit, url
rel = repo.get("release")
if not isinstance(rel, dict):
    fail(f"Release {expected_tag} 不存在（可能已被删除或转为草稿）！")

is_draft = rel.get("isDraft")
if not isinstance(is_draft, bool) or is_draft is not False:
    fail(f"Release {expected_tag} 不是已发布状态（isDraft={is_draft!r}），拒绝草稿或未知状态 Release！")

actual_tag = rel.get("tagName")
if not isinstance(actual_tag, str) or actual_tag != expected_tag:
    fail(f"Release 标签不匹配（actual={actual_tag!r}, expected={expected_tag!r}）！")

tag_commit = rel.get("tagCommit")
tag_commit_oid = tag_commit.get("oid") if isinstance(tag_commit, dict) else None
if not isinstance(tag_commit_oid, str) or not sha40_re.fullmatch(tag_commit_oid.strip()):
    fail(f"Release {expected_tag} 的 tagCommit.oid 无效 ({tag_commit_oid!r})！")
if tag_commit_oid.strip().lower() != expected_commit_lc:
    fail(f"Release {expected_tag} 的 tagCommit.oid ({tag_commit_oid.strip()}) 与构建锁定提交 ({expected_commit}) 不一致！")

actual_db_id = rel.get("databaseId")
if actual_db_id is None or isinstance(actual_db_id, bool) or str(actual_db_id).strip() != expected_rel_db_id:
    exp_nid_display = expected_rel_node_id or "<unset>"
    act_nid_display = rel.get("id")
    fail(
        f"Release {expected_tag} 对象身份已变更（databaseId: {expected_rel_db_id} -> {actual_db_id!r}, "
        f"id: {exp_nid_display} -> {act_nid_display!r}）！"
    )

actual_rel_node_id = rel.get("id")
if not isinstance(actual_rel_node_id, str) or not actual_rel_node_id.strip():
    fail(f"Release {expected_tag} (releaseId={expected_rel_db_id}) 缺少有效 GraphQL node id！")
actual_rel_node_id = actual_rel_node_id.strip()
if expected_rel_node_id and actual_rel_node_id != expected_rel_node_id:
    fail(
        f"Release {expected_tag} 对象身份已变更（id: {expected_rel_node_id} -> {actual_rel_node_id}, "
        f"databaseId={actual_db_id}）！"
    )

rel_url = rel.get("url")
if not isinstance(rel_url, str) or not rel_url.strip() or re.search(r"\s", rel_url.strip()):
    fail(f"Release {expected_tag} (releaseId={expected_rel_db_id}) 未获取到有效 Release URL！")
rel_url = rel_url.strip()

# 3. Verify aliased name-filtered releaseAssets connections (apkAssets & shaAssets)
# At this point we have POSITIVELY verified that `release` is our exact published Release
# (isDraft === False, databaseId == expected_rel_db_id, id == expected_rel_node_id).
# Exit with code 2 on remote asset mismatch/incompleteness so callers can retract an
# incomplete freshly-published Release back to private draft without guessing on network errors.
def fail_asset(msg):
    sys.stderr.write(f"警告（{phase_label}）：{msg}\n")
    sys.exit(2)

def verify_asset_connection(conn_key, asset_name, expected_size_str, expected_sha, expected_node_id, already_dl_ok):
    expected_node_id = expected_node_id.strip()
    if not expected_node_id:
        fail(f"资产 {asset_name} 缺少期望的 GraphQL node_id，拒绝跳过资产身份绑定校验！")
    if not digits_re.fullmatch(expected_size_str.strip()):
        fail(f"资产 {asset_name} 缺少有效的期望字节大小 ({expected_size_str!r})！")
    expected_size_int = int(expected_size_str.strip())

    conn = rel.get(conn_key)
    if not isinstance(conn, dict):
        fail_asset(f"Release {expected_tag} (releaseId={expected_rel_db_id}) 缺少 {conn_key} 列表！")
    page_info = conn.get("pageInfo")
    if isinstance(page_info, dict) and page_info.get("hasNextPage") is True:
        fail_asset(f"Release {expected_tag} (releaseId={expected_rel_db_id}) 资产 {asset_name} 分页未完整返回 (hasNextPage=true)！")
    total_count = conn.get("totalCount")
    if total_count is not None:
        if isinstance(total_count, bool) or not isinstance(total_count, int) or total_count != 1:
            fail_asset(f"Release {expected_tag} (releaseId={expected_rel_db_id}) 资产 {asset_name} 总数异常（totalCount={total_count!r}，期望 1）！")
    nodes = conn.get("nodes")
    if not isinstance(nodes, list):
        fail_asset(f"Release {expected_tag} (releaseId={expected_rel_db_id}) {conn_key}.nodes 无效！")

    matches = [n for n in nodes if isinstance(n, dict) and n.get("name") == asset_name]
    if len(matches) != 1:
        fail_asset(f"Release {expected_tag} (releaseId={expected_rel_db_id}) 资产 {asset_name} 数量异常（count={len(matches)}，期望 1）！")
    node = matches[0]
    node_id = node.get("id")
    if not isinstance(node_id, str) or not node_id.strip():
        fail_asset(f"资产 {asset_name} 缺少有效 GraphQL node id！")
    node_id = node_id.strip()
    if node_id != expected_node_id:
        fail_asset(f"资产 {asset_name} 节点 ID 不匹配（actual={node_id}, expected={expected_node_id}）！")

    item_size = node.get("size")
    if isinstance(item_size, bool) or not isinstance(item_size, int) or item_size != expected_size_int:
        fail_asset(f"资产 {asset_name} (nodeId={node_id}) 字节大小不匹配（actual={item_size!r}, expected={expected_size_int}）！")

    raw_digest = node.get("digest")
    if isinstance(raw_digest, str) and raw_digest.strip():
        m = digest_re.fullmatch(raw_digest.strip().lower())
        if not m:
            fail_asset(f"资产 {asset_name} (nodeId={node_id}) 远端 digest 格式无效 ({raw_digest!r})！")
        if m.group(1) != expected_sha.strip().lower():
            fail_asset(f"资产 {asset_name} (nodeId={node_id}) 远端 sha256 digest ({m.group(1)}) 与上传产物 SHA-256 ({expected_sha}) 不一致！")
        return "VERIFIED"

    if already_dl_ok == "true":
        return "VERIFIED"
    return "NEED_DOWNLOAD"

apk_status = verify_asset_connection("apkAssets", apk_name, expected_apk_size, expected_apk_sha, expected_apk_node_id, apk_dl_ok)
sha_status = verify_asset_connection("shaAssets", sha_name, expected_sha_size, expected_sha_sha, expected_sha_node_id, sha_dl_ok)
print(f"{apk_status}\t{sha_status}\t{rel_url}")
' \
      "$phase_label" \
      "$expected_tag" \
      "$expected_commit" \
      "$expected_tag_outer_oid" \
      "$expected_rel_db_id" \
      "$expected_rel_node_id" \
      "$apk_name" \
      "$expected_apk_size" \
      "$expected_apk_sha" \
      "$expected_apk_node_id" \
      "$apk_already_dl_verified" \
      "$sha_name" \
      "$expected_sha_size" \
      "$expected_sha_sha" \
      "$expected_sha_node_id" \
      "$sha_already_dl_verified" <<<"$json_input"
    return $?
  elif command -v jq >/dev/null 2>&1; then
    local jq_out=""
    if ! jq_out="$(jq -e -Rsr \
      --arg phase_label "$phase_label" \
      --arg expected_tag "$expected_tag" \
      --arg expected_commit "$expected_commit" \
      --arg expected_tag_outer_oid "$expected_tag_outer_oid" \
      --arg expected_rel_db_id "$expected_rel_db_id" \
      --arg expected_rel_node_id "$expected_rel_node_id" \
      --arg apk_name "$apk_name" \
      --arg expected_apk_size "$expected_apk_size" \
      --arg expected_apk_sha "$expected_apk_sha" \
      --arg expected_apk_node_id "$expected_apk_node_id" \
      --arg apk_dl_ok "$apk_already_dl_verified" \
      --arg sha_name "$sha_name" \
      --arg expected_sha_size "$expected_sha_size" \
      --arg expected_sha_sha "$expected_sha_sha" \
      --arg expected_sha_node_id "$expected_sha_node_id" \
      --arg sha_dl_ok "$sha_already_dl_verified" "${JQ_PARSE_STRICT_INT_JSON}"'
      def fail($m): error("警告（\($phase_label)）：\($m)");
      def fail_asset($m): error("ASSET_MISMATCH|警告（\($phase_label)）：\($m)");
      def size_matches($n; $exp_sz):
        ($n | has("size"))
        and (($n.size | type) == "number")
        and (($n.size | floor) == $n.size)
        and ($n.size == $exp_sz)
        and (($n.size | tostring) == ($exp_sz | tostring));
      def peel($rem):
        if (type == "object") and ((.target | type) == "object") then
          if $rem > 0 then .target | peel($rem - 1)
          else fail("远端标签嵌套层数超出支持范围，未能剥离至 Commit 对象（refs/tags/\($expected_tag)）！")
          end
        else . end;
      def check_asset_conn($rel; $conn_key; $aname; $esize_str; $esha; $enode; $dl_ok):
        ($enode | gsub("^\\s+|\\s+$"; "")) as $exp_nid
        | ($esize_str | gsub("^\\s+|\\s+$"; "")) as $exp_sz_s
        | if ($exp_nid | length) == 0 then
            fail("资产 \($aname) 缺少期望的 GraphQL node_id，拒绝跳过资产身份绑定校验！")
          elif ($exp_sz_s | test("^[0-9]+$") | not) then
            fail("资产 \($aname) 缺少有效的期望字节大小 (\($esize_str))！")
          elif (($rel[$conn_key] | type) != "object") then
            fail_asset("Release \($expected_tag) (releaseId=\($expected_rel_db_id)) 缺少 \($conn_key) 列表！")
          else
            ($exp_sz_s | tonumber) as $exp_sz
            | $rel[$conn_key] as $conn
            | if (($conn.pageInfo.hasNextPage // false) == true) then
                fail_asset("Release \($expected_tag) (releaseId=\($expected_rel_db_id)) 资产 \($aname) 分页未完整返回 (hasNextPage=true)！")
              elif (($conn | has("totalCount")) and ($conn.totalCount != null) and ((($conn.totalCount | type) != "number") or ($conn.totalCount != 1))) then
                fail_asset("Release \($expected_tag) (releaseId=\($expected_rel_db_id)) 资产 \($aname) 总数异常（totalCount=\(fmt_json_val($conn.totalCount))，期望 1）！")
              elif (($conn.nodes | type) != "array") then
                fail_asset("Release \($expected_tag) (releaseId=\($expected_rel_db_id)) \($conn_key).nodes 无效！")
              else
                [$conn.nodes[] | select((type == "object") and (.name == $aname))] as $m
                | if ($m | length) != 1 then
                    fail_asset("Release \($expected_tag) (releaseId=\($expected_rel_db_id)) 资产 \($aname) 数量异常（count=\($m | length)，期望 1）！")
                  else
                    $m[0] as $n
                    | if (($n.id | type) != "string") or (($n.id | gsub("^\\s+|\\s+$"; "")) | length) == 0 then
                        fail_asset("资产 \($aname) 缺少有效 GraphQL node id！")
                      else
                        ($n.id | gsub("^\\s+|\\s+$"; "")) as $nid
                        | if $nid != $exp_nid then
                            fail_asset("资产 \($aname) 节点 ID 不匹配（actual=\($nid), expected=\($exp_nid)）！")
                          elif (size_matches($n; $exp_sz) | not) then
                            fail_asset("资产 \($aname) (nodeId=\($nid)) 字节大小不匹配（actual=\(fmt_json_val($n.size)), expected=\($exp_sz)）！")
                          elif (($n.digest | type) == "string") and (($n.digest | gsub("^\\s+|\\s+$"; "")) | length) > 0 then
                            ($n.digest | gsub("^\\s+|\\s+$"; "") | ascii_downcase) as $d
                            | if ($d | test("^sha256:[0-9a-f]{64}$") | not) then
                                fail_asset("资产 \($aname) (nodeId=\($nid)) 远端 digest 格式无效！")
                              elif ($d | sub("^sha256:"; "")) != ($esha | ascii_downcase) then
                                fail_asset("资产 \($aname) (nodeId=\($nid)) 远端 sha256 digest 与上传产物 SHA-256 不一致！")
                              else "VERIFIED" end
                          elif $dl_ok == "true" then "VERIFIED"
                          else "NEED_DOWNLOAD" end
                      end
                  end
              end
          end;

      parse_strict_json
      | ($expected_tag_outer_oid | gsub("^\\s+|\\s+$"; "")) as $exp_outer
      | if (type != "object") then fail("原子 GraphQL 联合核查响应格式无效！")
        elif ((.errors // []) | length) > 0 then fail("原子 GraphQL 联合核查返回 errors：\((.errors[0].message // (.errors[0] | tostring)))")
        elif ((.data.repository | type) != "object") then fail("原子 GraphQL 联合核查响应缺少 data.repository！")
        elif ($exp_outer | test("^[0-9a-fA-F]{40}$") | not) then fail("缺少有效的期望标签外层对象 OID (\($expected_tag_outer_oid))！")
        else
          .data.repository as $repo
          | if (($repo.ref | type) != "object") then
              fail("远端标签 refs/tags/\($expected_tag) 不存在或无法解析！")
            elif (($repo.ref.target | type) != "object") then
              fail("远端标签 refs/tags/\($expected_tag) 缺少有效 target 对象！")
            else
              ($repo.ref.target.oid // "") as $outer_oid
              | if (($outer_oid | type) != "string") or (($outer_oid | gsub("^\\s+|\\s+$"; "")) | test("^[0-9a-fA-F]{40}$") | not) then
                  fail("远端标签 refs/tags/\($expected_tag) 外层对象 OID 无效！")
                elif (($outer_oid | gsub("^\\s+|\\s+$"; "") | ascii_downcase) != ($exp_outer | ascii_downcase)) then
                  fail("发版终态标签核查失败：远端标签 \($expected_tag) 外层对象 OID 已漂移（\($outer_oid) != \($exp_outer)，可能被替换为轻量标签或其他标签对象）！")
                else
                  ($repo.ref.target | peel(6)) as $leaf
                  | if ($leaf | type) != "object" then
                      fail("远端标签 refs/tags/\($expected_tag) 缺少有效 target 对象！")
                    elif (($leaf.__typename | type) != "string") or (($leaf.__typename | gsub("^\\s+|\\s+$"; "")) != "Commit") then
                      fail("远端标签嵌套层数超出支持范围，未能剥离至 Commit 对象（__typename=\($leaf.__typename)）！")
                    else
                      ($leaf.oid // "") as $ref_oid
                      | if (($ref_oid | type) != "string") or (($ref_oid | gsub("^\\s+|\\s+$"; "")) | test("^[0-9a-fA-F]{40}$") | not) then
                          fail("远端标签 refs/tags/\($expected_tag) 目标提交 OID 无效！")
                        elif (($ref_oid | gsub("^\\s+|\\s+$"; "") | ascii_downcase) != ($expected_commit | gsub("^\\s+|\\s+$"; "") | ascii_downcase)) then
                          fail("发版终态标签核查失败：远端标签 \($expected_tag) 已漂移至 \($ref_oid)，与构建锁定提交 (\($expected_commit)) 不一致！")
                        elif (($repo.release | type) != "object") then
                          fail("Release \($expected_tag) 不存在（可能已被删除或转为草稿）！")
                        else
                          $repo.release as $rel
                          | if (($rel.isDraft | type) != "boolean") or ($rel.isDraft != false) then
                              fail("Release \($expected_tag) 不是已发布状态（isDraft=\($rel.isDraft)），拒绝草稿或未知状态 Release！")
                            elif ($rel.tagName != $expected_tag) then
                              fail("Release 标签不匹配（actual=\($rel.tagName), expected=\($expected_tag)）！")
                            elif ((($rel.tagCommit.oid // "") | type) != "string") or (($rel.tagCommit.oid // "") | test("^[0-9a-fA-F]{40}$") | not) then
                              fail("Release \($expected_tag) 的 tagCommit.oid 无效！")
                            elif (($rel.tagCommit.oid | ascii_downcase) != ($expected_commit | ascii_downcase)) then
                              fail("Release \($expected_tag) 的 tagCommit.oid (\($rel.tagCommit.oid)) 与构建锁定提交 (\($expected_commit)) 不一致！")
                            elif ((($rel.databaseId | type) != "number") and (($rel.databaseId | type) != "string")) or (($rel.databaseId | tostring | gsub("^\\s+|\\s+$"; "")) != ($expected_rel_db_id | gsub("^\\s+|\\s+$"; ""))) then
                              fail("Release \($expected_tag) 对象身份已变更（databaseId: \($expected_rel_db_id) -> \(fmt_json_val($rel.databaseId)), id: \($expected_rel_node_id) -> \($rel.id)）！")
                            elif (($rel.id | type) != "string") or (($rel.id | gsub("^\\s+|\\s+$"; "")) | length) == 0 then
                              fail("Release \($expected_tag) 缺少有效 GraphQL node id！")
                            elif ($expected_rel_node_id != "") and (($rel.id | gsub("^\\s+|\\s+$"; "")) != $expected_rel_node_id) then
                              fail("Release \($expected_tag) 对象身份已变更（id: \($expected_rel_node_id) -> \($rel.id)）！")
                            elif (($rel.url | type) != "string") or (($rel.url | gsub("^\\s+|\\s+$"; "")) | length) == 0 or (($rel.url | gsub("^\\s+|\\s+$"; "")) | test("\\s")) then
                              fail("Release \($expected_tag) (releaseId=\($expected_rel_db_id)) 未获取到有效 Release URL！")
                            else
                              (check_asset_conn($rel; "apkAssets"; $apk_name; $expected_apk_size; $expected_apk_sha; $expected_apk_node_id; $apk_dl_ok)) as $apk_st
                              | (check_asset_conn($rel; "shaAssets"; $sha_name; $expected_sha_size; $expected_sha_sha; $expected_sha_node_id; $sha_dl_ok)) as $sha_st
                              | "\($apk_st)\t\($sha_st)\t\($rel.url | gsub("^\\s+|\\s+$"; ""))"
                            end
                        end
                    end
                end
            end
        end
    ' <<<"$json_input" 2>&1)"; then
      if [[ "$jq_out" == *"ASSET_MISMATCH|"* ]]; then
        echo "${jq_out/ASSET_MISMATCH|/}" >&2
        return 2
      fi
      echo "$jq_out" >&2
      return 1
    fi
    printf '%s\n' "$jq_out"
    return 0
  else
    echo "错误：本机缺少 python3 与 jq，无法解析原子 GraphQL 联合核查响应。" >&2
    return 1
  fi
}

# Atomically validates ONE single `gh api graphql` joint response for a DRAFT Release covering:
#   - live remote tag ref outer `ref.target.oid` == expected_tag_outer_oid AND peeled nested
#     annotated Tag -> Commit leaf (peel depth <= 5, `__typename == "Commit"`, `oid == expected_commit`)
#   - draft Release node `node(id: $releaseNodeId)` when returned by the server:
#     `__typename == "Release"` (if present), `databaseId == expected_rel_db_id`,
#     `id == expected_rel_node_id`, `isDraft === true`, `tagName == expected_tag`, non-blank `url`,
#     and BOTH `apkAssets` & `shaAssets` matching exact `id`, `name`, `size`, and `digest`
#     (or explicit `NEED_DOWNLOAD` when digest is absent and not yet download-verified).
# Outputs on stdout when valid:
#   - `VERIFIED_NODE\t<apk_status>\t<sha_status>\t<release_url>` when `data.node` is returned & valid
#   - `DRAFT_NODE_HIDDEN` when `data.repository.ref` PASSED and `data.node` is absent/null (including
#     partial-success GraphQL responses whose `errors` are strictly `path == ["node"]` + `type == "NOT_FOUND"`)
parse_joint_draft_graphql_verification() {
  local json_input="$1"
  local phase_label="$2"
  local expected_tag="$3"
  local expected_commit="$4"
  local expected_tag_outer_oid="$5"
  local expected_rel_db_id="$6"
  local expected_rel_node_id="$7"
  local apk_name="$8"
  local expected_apk_size="$9"
  local expected_apk_sha="${10}"
  local expected_apk_node_id="${11}"
  local apk_already_dl_verified="${12}"
  local sha_name="${13}"
  local expected_sha_size="${14}"
  local expected_sha_sha="${15}"
  local expected_sha_node_id="${16}"
  local sha_already_dl_verified="${17}"
  local gql_rc="${18:-0}"

  if command -v python3 >/dev/null 2>&1; then
    python3 -c '
import json, re, sys

(
    phase_label,
    expected_tag,
    expected_commit,
    expected_tag_outer_oid,
    expected_rel_db_id,
    expected_rel_node_id,
    apk_name,
    expected_apk_size,
    expected_apk_sha,
    expected_apk_node_id,
    apk_dl_ok,
    sha_name,
    expected_sha_size,
    expected_sha_sha,
    expected_sha_node_id,
    sha_dl_ok,
    gql_rc,
) = sys.argv[1:18]

def fail(msg):
    sys.stderr.write(f"警告（{phase_label}）：{msg}\n")
    sys.exit(1)

def _reject_json_constant(token):
    raise ValueError(f"invalid non-RFC-8259 JSON constant: {token}")

try:
    root = json.load(sys.stdin, parse_constant=_reject_json_constant)
except Exception as exc:
    fail(f"解析原子 GraphQL 草稿联合核查响应 JSON 失败：{exc}")

if not isinstance(root, dict):
    fail("原子 GraphQL 草稿联合核查响应格式无效（非 JSON 对象）！")

data = root.get("data")
has_errors = ("errors" in root) and (root.get("errors") is not None) and (root.get("errors") != [])
if not has_errors:
    if gql_rc != "0":
        fail(f"原子 GraphQL 草稿联合核查命令非零退出（exit={gql_rc}）且未返回草稿节点 NOT_FOUND 部分成功响应！")
else:
    errors = root.get("errors")
    is_strict_draft_node_not_found = (
        isinstance(errors, list)
        and len(errors) > 0
        and all(
            isinstance(e, dict)
            and e.get("path") == ["node"]
            and e.get("type") == "NOT_FOUND"
            for e in errors
        )
        and isinstance(data, dict)
        and ("node" in data)
        and data.get("node") is None
    )
    if not is_strict_draft_node_not_found:
        first_msg = ""
        if isinstance(errors, list) and errors:
            e0 = errors[0]
            first_msg = e0.get("message", str(e0)) if isinstance(e0, dict) else str(e0)
        else:
            first_msg = str(errors)
        fail(f"原子 GraphQL 草稿联合核查返回 errors：{first_msg}")

repo = data.get("repository") if isinstance(data, dict) else None
if not isinstance(repo, dict):
    fail("原子 GraphQL 草稿联合核查响应缺少 data.repository 对象！")

sha40_re = re.compile(r"^[0-9a-fA-F]{40}$")
digest_re = re.compile(r"^sha256:([0-9a-f]{64})$")
digits_re = re.compile(r"^[0-9]+$")
expected_commit_clean = expected_commit.strip()
if not sha40_re.fullmatch(expected_commit_clean):
    fail(f"缺少有效的期望提交 OID ({expected_commit!r})！")
expected_commit_lc = expected_commit_clean.lower()
expected_outer_oid_clean = expected_tag_outer_oid.strip()
if not sha40_re.fullmatch(expected_outer_oid_clean):
    fail(f"缺少有效的期望标签外层对象 OID ({expected_tag_outer_oid!r})！")
expected_outer_oid_lc = expected_outer_oid_clean.lower()

# 1. UNCONDITIONALLY verify live remote tag ref outer target OID + peel depth <= 5 to Commit leaf
ref = repo.get("ref")
if not isinstance(ref, dict):
    fail(f"草稿终态标签核查失败：远端标签 refs/tags/{expected_tag} 不存在或已被删除！")
outer_target = ref.get("target")
if not isinstance(outer_target, dict):
    fail(f"草稿终态标签核查失败：远端标签 refs/tags/{expected_tag} 缺少有效 target 对象！")
outer_oid = outer_target.get("oid")
if not isinstance(outer_oid, str) or not sha40_re.fullmatch(outer_oid.strip()):
    fail(f"草稿终态标签核查失败：远端标签 refs/tags/{expected_tag} 外层对象 OID 无效 ({outer_oid!r})！")
if outer_oid.strip().lower() != expected_outer_oid_lc:
    fail(
        f"草稿终态标签核查失败：远端标签 {expected_tag} 外层对象 OID 已漂移 "
        f"({outer_oid.strip()} != {expected_outer_oid_clean}，可能被替换为轻量标签或其他标签对象)！"
    )

target = outer_target
hops = 0
while isinstance(target, dict) and isinstance(target.get("target"), dict) and hops < 5:
    target = target.get("target")
    hops += 1
if not isinstance(target, dict):
    fail(f"草稿终态标签核查失败：远端标签 refs/tags/{expected_tag} 缺少有效 target 对象！")
if isinstance(target.get("target"), dict):
    fail(f"草稿终态标签核查失败：远端标签嵌套层数超出支持上限（最大 5 层），未能剥离至 Commit 对象（refs/tags/{expected_tag}）！")
leaf_typename = target.get("__typename")
if not isinstance(leaf_typename, str) or leaf_typename.strip() != "Commit":
    fail(f"草稿终态标签核查失败：远端标签未能剥离至 Commit 对象（__typename={leaf_typename!r}）！")
ref_oid = target.get("oid")
if not isinstance(ref_oid, str) or not sha40_re.fullmatch(ref_oid.strip()):
    fail(f"草稿终态标签核查失败：远端标签 refs/tags/{expected_tag} 目标提交 OID 无效 ({ref_oid!r})！")
if ref_oid.strip().lower() != expected_commit_lc:
    fail(f"草稿终态标签核查失败：远端标签 {expected_tag} 已漂移至 {ref_oid.strip()}，与构建锁定提交 ({expected_commit}) 不一致！")

# 2. Check optional/supported draft Release `node(id: $releaseNodeId)`
if "node" not in data or data.get("node") is None:
    print("DRAFT_NODE_HIDDEN")
    sys.exit(0)

node = data.get("node")
if not isinstance(node, dict):
    fail("原子 GraphQL 草稿联合核查响应中的 data.node 格式无效！")

node_typename = node.get("__typename")
if node_typename is not None and (not isinstance(node_typename, str) or node_typename.strip() != "Release"):
    fail(f"草稿 Release node 类型异常（__typename={node_typename!r}，期望 Release）！")

actual_db_id = node.get("databaseId")
if actual_db_id is None or isinstance(actual_db_id, bool) or str(actual_db_id).strip() != expected_rel_db_id.strip():
    fail(
        f"草稿 Release {expected_tag} 对象身份不匹配（databaseId: expected={expected_rel_db_id}, actual={actual_db_id!r}）！"
    )

actual_rel_node_id = node.get("id")
if not isinstance(actual_rel_node_id, str) or actual_rel_node_id.strip() != expected_rel_node_id.strip():
    fail(
        f"草稿 Release {expected_tag} 对象节点 ID 不匹配（id: expected={expected_rel_node_id}, actual={actual_rel_node_id!r}）！"
    )

is_draft = node.get("isDraft")
if not isinstance(is_draft, bool) or is_draft is not True:
    fail(f"草稿 Release {expected_tag} (releaseId={expected_rel_db_id}) 已非草稿状态（isDraft={is_draft!r}）！")

actual_tag = node.get("tagName")
if not isinstance(actual_tag, str) or actual_tag != expected_tag:
    fail(f"草稿 Release 标签不匹配（actual={actual_tag!r}, expected={expected_tag!r}）！")

rel_url = node.get("url")
if not isinstance(rel_url, str) or not rel_url.strip() or re.search(r"\s", rel_url.strip()):
    fail(f"草稿 Release {expected_tag} (releaseId={expected_rel_db_id}) 未获取到有效 Release URL！")
rel_url = rel_url.strip()

def verify_draft_asset_conn(conn_key, asset_name, expected_size_str, expected_sha, expected_node_id, already_dl_ok):
    expected_node_id = expected_node_id.strip()
    if not expected_node_id:
        fail(f"草稿资产 {asset_name} 缺少期望的 GraphQL node_id！")
    if not digits_re.fullmatch(expected_size_str.strip()):
        fail(f"草稿资产 {asset_name} 缺少有效的期望字节大小 ({expected_size_str!r})！")
    expected_size_int = int(expected_size_str.strip())

    conn = node.get(conn_key)
    if not isinstance(conn, dict):
        fail(f"草稿 Release {expected_tag} (releaseId={expected_rel_db_id}) 缺少 {conn_key} 列表！")
    page_info = conn.get("pageInfo")
    if isinstance(page_info, dict) and page_info.get("hasNextPage") is True:
        fail(f"草稿 Release {expected_tag} (releaseId={expected_rel_db_id}) 资产 {asset_name} 分页未完整返回 (hasNextPage=true)！")
    total_count = conn.get("totalCount")
    if total_count is not None:
        if isinstance(total_count, bool) or not isinstance(total_count, int) or total_count != 1:
            fail(f"草稿 Release {expected_tag} (releaseId={expected_rel_db_id}) 资产 {asset_name} 总数异常（totalCount={total_count!r}，期望 1）！")
    nodes = conn.get("nodes")
    if not isinstance(nodes, list):
        fail(f"草稿 Release {expected_tag} (releaseId={expected_rel_db_id}) {conn_key}.nodes 无效！")

    matches = [n for n in nodes if isinstance(n, dict) and n.get("name") == asset_name]
    if len(matches) != 1:
        fail(f"草稿 Release {expected_tag} (releaseId={expected_rel_db_id}) 资产 {asset_name} 数量异常（count={len(matches)}，期望 1）！")
    item = matches[0]
    item_id = item.get("id")
    if not isinstance(item_id, str) or not item_id.strip():
        fail(f"草稿资产 {asset_name} 缺少有效 GraphQL node id！")
    item_id = item_id.strip()
    if item_id != expected_node_id:
        fail(f"草稿资产 {asset_name} 节点 ID 不匹配（actual={item_id}, expected={expected_node_id}）！")

    item_size = item.get("size")
    if isinstance(item_size, bool) or not isinstance(item_size, int) or item_size != expected_size_int:
        fail(f"草稿资产 {asset_name} (nodeId={item_id}) 字节大小不匹配（actual={item_size!r}, expected={expected_size_int}）！")

    raw_digest = item.get("digest")
    if isinstance(raw_digest, str) and raw_digest.strip():
        m = digest_re.fullmatch(raw_digest.strip().lower())
        if not m:
            fail(f"草稿资产 {asset_name} (nodeId={item_id}) 远端 digest 格式无效 ({raw_digest!r})！")
        if m.group(1) != expected_sha.strip().lower():
            fail(f"草稿资产 {asset_name} (nodeId={item_id}) 远端 sha256 digest ({m.group(1)}) 与上传产物 SHA-256 ({expected_sha}) 不一致！")
        return "VERIFIED"

    if already_dl_ok == "true":
        return "VERIFIED"
    return "NEED_DOWNLOAD"

apk_status = verify_draft_asset_conn("apkAssets", apk_name, expected_apk_size, expected_apk_sha, expected_apk_node_id, apk_dl_ok)
sha_status = verify_draft_asset_conn("shaAssets", sha_name, expected_sha_size, expected_sha_sha, expected_sha_node_id, sha_dl_ok)
print(f"VERIFIED_NODE\t{apk_status}\t{sha_status}\t{rel_url}")
' \
      "$phase_label" \
      "$expected_tag" \
      "$expected_commit" \
      "$expected_tag_outer_oid" \
      "$expected_rel_db_id" \
      "$expected_rel_node_id" \
      "$apk_name" \
      "$expected_apk_size" \
      "$expected_apk_sha" \
      "$expected_apk_node_id" \
      "$apk_already_dl_verified" \
      "$sha_name" \
      "$expected_sha_size" \
      "$expected_sha_sha" \
      "$expected_sha_node_id" \
      "$sha_already_dl_verified" \
      "$gql_rc" <<<"$json_input"
    return $?
  elif command -v jq >/dev/null 2>&1; then
    local jq_out=""
    if ! jq_out="$(jq -e -Rsr \
      --arg phase_label "$phase_label" \
      --arg expected_tag "$expected_tag" \
      --arg expected_commit "$expected_commit" \
      --arg expected_tag_outer_oid "$expected_tag_outer_oid" \
      --arg expected_rel_db_id "$expected_rel_db_id" \
      --arg expected_rel_node_id "$expected_rel_node_id" \
      --arg apk_name "$apk_name" \
      --arg expected_apk_size "$expected_apk_size" \
      --arg expected_apk_sha "$expected_apk_sha" \
      --arg expected_apk_node_id "$expected_apk_node_id" \
      --arg apk_dl_ok "$apk_already_dl_verified" \
      --arg sha_name "$sha_name" \
      --arg expected_sha_size "$expected_sha_size" \
      --arg expected_sha_sha "$expected_sha_sha" \
      --arg expected_sha_node_id "$expected_sha_node_id" \
      --arg sha_dl_ok "$sha_already_dl_verified" \
      --arg gql_rc "$gql_rc" "${JQ_PARSE_STRICT_INT_JSON}"'
      def fail($m): error("警告（\($phase_label)）：\($m)");
      def has_errors:
        has("errors") and (.errors != null) and (.errors != []);
      def is_strict_draft_node_not_found:
        ((.errors | type) == "array")
        and ((.errors | length) > 0)
        and all(.errors[]; (type == "object") and (.path == ["node"]) and (.type == "NOT_FOUND"))
        and ((.data | type) == "object")
        and (.data | has("node"))
        and (.data.node == null);
      def first_error_msg:
        if ((.errors | type) == "array") and ((.errors | length) > 0) then
          if (.errors[0] | type) == "object" then
            (.errors[0].message // (.errors[0] | tostring))
          else
            (.errors[0] | tostring)
          end
        else
          (.errors | tostring)
        end;
      def peel($rem):
        if (type == "object") and ((.target | type) == "object") then
          if $rem > 0 then .target | peel($rem - 1)
          else fail("草稿终态标签核查失败：远端标签嵌套层数超出支持上限（最大 5 层），未能剥离至 Commit 对象（refs/tags/\($expected_tag)）！")
          end
        else . end;
      def size_matches($n; $exp_sz):
        ($n | has("size"))
        and (($n.size | type) == "number")
        and (($n.size | floor) == $n.size)
        and ($n.size == $exp_sz)
        and (($n.size | tostring) == ($exp_sz | tostring));
      def check_draft_asset_conn($rel; $conn_key; $aname; $esize_str; $esha; $enode; $dl_ok):
        ($enode | gsub("^\\s+|\\s+$"; "")) as $exp_nid
        | ($esize_str | gsub("^\\s+|\\s+$"; "")) as $exp_sz_s
        | if ($exp_nid | length) == 0 then
            fail("草稿资产 \($aname) 缺少期望的 GraphQL node_id！")
          elif ($exp_sz_s | test("^[0-9]+$") | not) then
            fail("草稿资产 \($aname) 缺少有效的期望字节大小 (\($esize_str))！")
          elif (($rel[$conn_key] | type) != "object") then
            fail("草稿 Release \($expected_tag) (releaseId=\($expected_rel_db_id)) 缺少 \($conn_key) 列表！")
          else
            ($exp_sz_s | tonumber) as $exp_sz
            | $rel[$conn_key] as $conn
            | if (($conn.pageInfo.hasNextPage // false) == true) then
                fail("草稿 Release \($expected_tag) (releaseId=\($expected_rel_db_id)) 资产 \($aname) 分页未完整返回 (hasNextPage=true)！")
              elif (($conn | has("totalCount")) and ($conn.totalCount != null) and ((($conn.totalCount | type) != "number") or ($conn.totalCount != 1))) then
                fail("草稿 Release \($expected_tag) (releaseId=\($expected_rel_db_id)) 资产 \($aname) 总数异常（totalCount=\(fmt_json_val($conn.totalCount))，期望 1）！")
              elif (($conn.nodes | type) != "array") then
                fail("草稿 Release \($expected_tag) (releaseId=\($expected_rel_db_id)) \($conn_key).nodes 无效！")
              else
                [$conn.nodes[] | select((type == "object") and (.name == $aname))] as $m
                | if ($m | length) != 1 then
                    fail("草稿 Release \($expected_tag) (releaseId=\($expected_rel_db_id)) 资产 \($aname) 数量异常（count=\($m | length)，期望 1）！")
                  else
                    $m[0] as $n
                    | if (($n.id | type) != "string") or (($n.id | gsub("^\\s+|\\s+$"; "")) | length) == 0 then
                        fail("草稿资产 \($aname) 缺少有效 GraphQL node id！")
                      else
                        ($n.id | gsub("^\\s+|\\s+$"; "")) as $nid
                        | if $nid != $exp_nid then
                            fail("草稿资产 \($aname) 节点 ID 不匹配（actual=\($nid), expected=\($exp_nid)）！")
                          elif (size_matches($n; $exp_sz) | not) then
                            fail("草稿资产 \($aname) (nodeId=\($nid)) 字节大小不匹配（actual=\(fmt_json_val($n.size)), expected=\($exp_sz)）！")
                          elif (($n.digest | type) == "string") and (($n.digest | gsub("^\\s+|\\s+$"; "")) | length) > 0 then
                            ($n.digest | gsub("^\\s+|\\s+$"; "") | ascii_downcase) as $d
                            | if ($d | test("^sha256:[0-9a-f]{64}$") | not) then
                                fail("草稿资产 \($aname) (nodeId=\($nid)) 远端 digest 格式无效！")
                              elif ($d | sub("^sha256:"; "")) != ($esha | ascii_downcase) then
                                fail("草稿资产 \($aname) (nodeId=\($nid)) 远端 sha256 digest 与上传产物 SHA-256 不一致！")
                              else "VERIFIED" end
                          elif $dl_ok == "true" then "VERIFIED"
                          else "NEED_DOWNLOAD" end
                      end
                  end
              end
          end;

      parse_strict_json
      | ($expected_tag_outer_oid | gsub("^\\s+|\\s+$"; "")) as $exp_outer
      | ($expected_commit | gsub("^\\s+|\\s+$"; "")) as $exp_commit
      | if (type != "object") then fail("原子 GraphQL 草稿联合核查响应格式无效！")
        elif (has_errors | not) and ($gql_rc != "0") then
          fail("原子 GraphQL 草稿联合核查命令非零退出（exit=\($gql_rc)）且未返回草稿节点 NOT_FOUND 部分成功响应！")
        elif has_errors and (is_strict_draft_node_not_found | not) then
          fail("原子 GraphQL 草稿联合核查返回 errors：\(first_error_msg)")
        elif ((.data.repository | type) != "object") then fail("原子 GraphQL 草稿联合核查响应缺少 data.repository！")
        elif ($exp_commit | test("^[0-9a-fA-F]{40}$") | not) then fail("缺少有效的期望提交 OID (\($expected_commit))！")
        elif ($exp_outer | test("^[0-9a-fA-F]{40}$") | not) then fail("缺少有效的期望标签外层对象 OID (\($expected_tag_outer_oid))！")
        else
          .data as $data
          | $data.repository as $repo
          | if (($repo.ref | type) != "object") then
              fail("草稿终态标签核查失败：远端标签 refs/tags/\($expected_tag) 不存在或已被删除！")
            elif (($repo.ref.target | type) != "object") then
              fail("草稿终态标签核查失败：远端标签 refs/tags/\($expected_tag) 缺少有效 target 对象！")
            else
              ($repo.ref.target.oid // "") as $outer_oid
              | if (($outer_oid | type) != "string") or (($outer_oid | gsub("^\\s+|\\s+$"; "")) | test("^[0-9a-fA-F]{40}$") | not) then
                  fail("草稿终态标签核查失败：远端标签 refs/tags/\($expected_tag) 外层对象 OID 无效！")
                elif (($outer_oid | gsub("^\\s+|\\s+$"; "") | ascii_downcase) != ($exp_outer | ascii_downcase)) then
                  fail("草稿终态标签核查失败：远端标签 \($expected_tag) 外层对象 OID 已漂移（\($outer_oid) != \($exp_outer)，可能被替换为轻量标签或其他标签对象）！")
                else
                  ($repo.ref.target | peel(5)) as $leaf
                  | if ($leaf | type) != "object" then
                      fail("草稿终态标签核查失败：远端标签 refs/tags/\($expected_tag) 缺少有效 target 对象！")
                    elif (($leaf.__typename | type) != "string") or (($leaf.__typename | gsub("^\\s+|\\s+$"; "")) != "Commit") then
                      fail("草稿终态标签核查失败：远端标签未能剥离至 Commit 对象（__typename=\($leaf.__typename)）！")
                    else
                      ($leaf.oid // "") as $ref_oid
                      | if (($ref_oid | type) != "string") or (($ref_oid | gsub("^\\s+|\\s+$"; "")) | test("^[0-9a-fA-F]{40}$") | not) then
                          fail("草稿终态标签核查失败：远端标签 refs/tags/\($expected_tag) 目标提交 OID 无效！")
                        elif (($ref_oid | gsub("^\\s+|\\s+$"; "") | ascii_downcase) != ($exp_commit | ascii_downcase)) then
                          fail("草稿终态标签核查失败：远端标签 \($expected_tag) 已漂移至 \($ref_oid)，与构建锁定提交 (\($expected_commit)) 不一致！")
                        elif (($data | has("node") | not) or ($data.node == null)) then
                          "DRAFT_NODE_HIDDEN"
                        elif (($data.node | type) != "object") then
                          fail("原子 GraphQL 草稿联合核查响应中的 data.node 格式无效！")
                        else
                          $data.node as $node
                          | if (($node | has("__typename")) and ($node.__typename != null) and ((($node.__typename | type) != "string") or (($node.__typename | gsub("^\\s+|\\s+$"; "")) != "Release"))) then
                              fail("草稿 Release node 类型异常（__typename=\($node.__typename)，期望 Release）！")
                            elif ((($node.databaseId | type) != "number") and (($node.databaseId | type) != "string")) or (($node.databaseId | tostring | gsub("^\\s+|\\s+$"; "")) != ($expected_rel_db_id | gsub("^\\s+|\\s+$"; ""))) then
                              fail("草稿 Release \($expected_tag) 对象身份不匹配（databaseId: expected=\($expected_rel_db_id), actual=\(fmt_json_val($node.databaseId))）！")
                            elif (($node.id | type) != "string") or (($node.id | gsub("^\\s+|\\s+$"; "")) != ($expected_rel_node_id | gsub("^\\s+|\\s+$"; ""))) then
                              fail("草稿 Release \($expected_tag) 对象节点 ID 不匹配（id: expected=\($expected_rel_node_id), actual=\($node.id)）！")
                            elif (($node.isDraft | type) != "boolean") or ($node.isDraft != true) then
                              fail("草稿 Release \($expected_tag) (releaseId=\($expected_rel_db_id)) 已非草稿状态（isDraft=\($node.isDraft)）！")
                            elif (($node.tagName | type) != "string") or ($node.tagName != $expected_tag) then
                              fail("草稿 Release 标签不匹配（actual=\($node.tagName), expected=\($expected_tag)）！")
                            elif (($node.url | type) != "string") or (($node.url | gsub("^\\s+|\\s+$"; "")) | length) == 0 or (($node.url | gsub("^\\s+|\\s+$"; "")) | test("\\s")) then
                              fail("草稿 Release \($expected_tag) (releaseId=\($expected_rel_db_id)) 未获取到有效 Release URL！")
                            else
                              (check_draft_asset_conn($node; "apkAssets"; $apk_name; $expected_apk_size; $expected_apk_sha; $expected_apk_node_id; $apk_dl_ok)) as $apk_st
                              | (check_draft_asset_conn($node; "shaAssets"; $sha_name; $expected_sha_size; $expected_sha_sha; $expected_sha_node_id; $sha_dl_ok)) as $sha_st
                              | "VERIFIED_NODE\t\($apk_st)\t\($sha_st)\t\($node.url | gsub("^\\s+|\\s+$"; ""))"
                            end
                        end
                    end
                end
            end
        end
    ' <<<"$json_input" 2>&1)"; then
      echo "$jq_out" >&2
      return 1
    fi
    printf '%s\n' "$jq_out"
    return 0
  else
    echo "错误：本机缺少 python3 与 jq，无法解析原子 GraphQL 草稿联合核查响应。" >&2
    return 1
  fi
}

# Helper: returns the element count of a JSON array file (stdout), or exits non-zero if invalid.
json_array_length_from_file() {
  local json_file="$1"
  if command -v python3 >/dev/null 2>&1; then
    python3 -c '
import json, sys

def _reject_json_constant(token):
    raise ValueError(f"invalid non-RFC-8259 JSON constant: {token}")

try:
    with open(sys.argv[1], "r", encoding="utf-8") as fh:
        data = json.load(fh, parse_constant=_reject_json_constant)
except Exception:
    sys.exit(1)
if not isinstance(data, list):
    sys.exit(1)
print(len(data))
' "$json_file"
    return $?
  elif command -v jq >/dev/null 2>&1; then
    jq -e -Rsr "${JQ_PARSE_STRICT_INT_JSON}"'parse_strict_json | if type == "array" then length else error("not array") end' "$json_file" 2>/dev/null
    return $?
  else
    return 1
  fi
}

# Helper: merges one or more JSON array files into a single JSON array file.
merge_json_array_files() {
  local out_file="$1"
  shift
  if command -v python3 >/dev/null 2>&1; then
    python3 -c '
import json, sys

def _reject_json_constant(token):
    raise ValueError(f"invalid non-RFC-8259 JSON constant: {token}")

out_file = sys.argv[1]
merged = []
for p in sys.argv[2:]:
    try:
        with open(p, "r", encoding="utf-8") as fh:
            arr = json.load(fh, parse_constant=_reject_json_constant)
    except Exception:
        sys.exit(1)
    if not isinstance(arr, list):
        sys.exit(1)
    merged.extend(arr)
try:
    serialized = json.dumps(merged, allow_nan=False)
except Exception:
    sys.exit(1)
with open(out_file, "w", encoding="utf-8") as of:
    of.write(serialized)
' "$out_file" "$@"
    return $?
  elif command -v jq >/dev/null 2>&1; then
    local tmp_stream=""
    tmp_stream="$(mktemp "${out_file}.stream.XXXXXX" 2>/dev/null)" || return 1
    local f
    for f in "$@"; do
      if ! jq -Rs "${JQ_PARSE_STRICT_INT_JSON}"'
        parse_strict_json
        | if type == "array" then . else error("not array") end
      ' "$f" >> "$tmp_stream" 2>/dev/null; then
        rm -f "$tmp_stream"
        return 1
      fi
    done
    if ! jq -s 'add // []' "$tmp_stream" > "$out_file" 2>/dev/null; then
      rm -f "$tmp_stream"
      return 1
    fi
    rm -f "$tmp_stream"
    return 0
  else
    return 1
  fi
}

# Evaluates a fresh REST `GET repos/{owner}/{repo}/releases/{release_id}` response against exact
# expected Release identity and bound APK + .sha256 assets (including exact integer byte size).
# Always prints exactly 6 lines on stdout (verdict, apk_state, sha_state, release_url, live_tag, detail):
#   verdict: ALREADY_DRAFT | PUBLIC_INTACT | PUBLIC_INCOMPLETE | NEED_ASSETS_LIST | NEED_DOWNLOAD | UNKNOWN
evaluate_live_release_rest_json() {
  local json_input="$1"
  local expected_rel_db_id="$2"
  local expected_rel_node_id="$3"
  local expected_tag="$4"
  local apk_name="$5"
  local expected_apk_db_id="$6"
  local expected_apk_node_id="$7"
  local expected_apk_size="$8"
  local expected_apk_sha="$9"
  local apk_dl_ok="${10}"
  local sha_name="${11}"
  local expected_sha_db_id="${12}"
  local expected_sha_node_id="${13}"
  local expected_sha_size="${14}"
  local expected_sha_sha="${15}"
  local sha_dl_ok="${16}"

  if command -v python3 >/dev/null 2>&1; then
    python3 -c '
import json, re, sys

(
    expected_rel_db_id,
    expected_rel_node_id,
    expected_tag,
    apk_name,
    expected_apk_db_id,
    expected_apk_node_id,
    expected_apk_size,
    expected_apk_sha,
    apk_dl_ok,
    sha_name,
    expected_sha_db_id,
    expected_sha_node_id,
    expected_sha_size,
    expected_sha_sha,
    sha_dl_ok,
) = sys.argv[1:16]

def clean_line(val):
    if not isinstance(val, str):
        val = "" if val is None else str(val)
    return re.sub(r"[\r\n]+", " ", val).strip()

def emit(verdict, apk_st="UNKNOWN", sha_st="UNKNOWN", rel_url="", live_tag="", detail=""):
    print(clean_line(verdict))
    print(clean_line(apk_st))
    print(clean_line(sha_st))
    print(clean_line(rel_url))
    print(clean_line(live_tag))
    print(clean_line(detail))
    sys.exit(0)

digits_re = re.compile(r"^[0-9]+$")
sha64_re = re.compile(r"^[0-9a-f]{64}$")
digest_re = re.compile(r"^sha256:([0-9a-f]{64})$")

if (
    not digits_re.fullmatch(expected_rel_db_id.strip())
    or not expected_rel_node_id.strip()
    or not expected_tag
    or not apk_name
    or not digits_re.fullmatch(expected_apk_db_id.strip())
    or not expected_apk_node_id.strip()
    or not digits_re.fullmatch(expected_apk_size.strip())
    or not sha64_re.fullmatch(expected_apk_sha.strip().lower())
    or not sha_name
    or not digits_re.fullmatch(expected_sha_db_id.strip())
    or not expected_sha_node_id.strip()
    or not digits_re.fullmatch(expected_sha_size.strip())
    or not sha64_re.fullmatch(expected_sha_sha.strip().lower())
):
    emit("UNKNOWN", detail="缺少有效的期望 Release 或资产绑定参数，无法核查实时状态")

def _reject_json_constant(token):
    raise ValueError(f"invalid non-RFC-8259 JSON constant: {token}")

try:
    rel = json.load(sys.stdin, parse_constant=_reject_json_constant)
except Exception as exc:
    emit("UNKNOWN", detail=f"解析远端 Release 实时状态 JSON 失败：{exc}")

if not isinstance(rel, dict):
    emit("UNKNOWN", detail="远端 Release 实时状态响应不是 JSON 对象")

rel_url = rel.get("html_url") if isinstance(rel.get("html_url"), str) else ""
live_tag_raw = rel.get("tag_name")
live_tag = live_tag_raw if isinstance(live_tag_raw, str) else ""

actual_db_id = rel.get("id")
actual_db_id_str = ""
if not isinstance(actual_db_id, bool):
    if isinstance(actual_db_id, int):
        actual_db_id_str = str(actual_db_id)
    elif isinstance(actual_db_id, str) and digits_re.fullmatch(actual_db_id.strip()):
        actual_db_id_str = actual_db_id.strip()

actual_node_id = rel.get("node_id")
actual_node_id_str = actual_node_id.strip() if isinstance(actual_node_id, str) else ""

if actual_db_id_str != expected_rel_db_id.strip() or actual_node_id_str != expected_rel_node_id.strip():
    emit(
        "UNKNOWN",
        rel_url=rel_url,
        live_tag=live_tag,
        detail=(
            f"远端 Release 对象身份不匹配（expected: databaseId={expected_rel_db_id}, nodeId={expected_rel_node_id}; "
            f"live: databaseId={actual_db_id!r}, nodeId={actual_node_id!r}）"
        ),
    )

is_draft = rel.get("draft")
if not isinstance(live_tag_raw, str) or live_tag_raw != expected_tag:
    emit(
        "UNKNOWN",
        rel_url=rel_url,
        live_tag=live_tag,
        detail=f"tag_drift: 远端 Release 标签漂移或缺失（expected={expected_tag!r}, actual={live_tag_raw!r}, draft={is_draft!r}），需人工核查",
    )

if not isinstance(is_draft, bool):
    emit("UNKNOWN", rel_url=rel_url, live_tag=live_tag, detail=f"远端 Release draft 字段无效（draft={is_draft!r}）")

if is_draft is True:
    emit("ALREADY_DRAFT", rel_url=rel_url, live_tag=live_tag, detail="远端 Release 当前已处于私有草稿状态（draft=true）")

if "assets" not in rel or rel["assets"] is None:
    emit(
        "NEED_ASSETS_LIST",
        rel_url=rel_url,
        live_tag=live_tag,
        detail="REST Release 响应未包含 assets 列表，需拉取分页资产接口核查",
    )

assets = rel["assets"]
if not isinstance(assets, list):
    emit("UNKNOWN", rel_url=rel_url, live_tag=live_tag, detail="REST Release 响应中的 assets 字段类型无效")

def check_asset(asset_name, exp_db_id, exp_node_id, exp_size_str, exp_sha, already_dl_ok):
    exp_db_id = exp_db_id.strip()
    exp_node_id = exp_node_id.strip()
    exp_size_int = int(exp_size_str.strip())
    exp_sha_lc = exp_sha.strip().lower()
    matches = [a for a in assets if isinstance(a, dict) and a.get("name") == asset_name]
    if len(matches) == 0:
        return ("MISSING", f"资产 {asset_name} 缺失（count=0，期望 1）")
    if len(matches) > 1:
        return ("MISMATCH", f"资产 {asset_name} 数量异常（count={len(matches)}，期望 1）")
    a = matches[0]
    aid = a.get("id")
    aid_str = ""
    if not isinstance(aid, bool):
        if isinstance(aid, int):
            aid_str = str(aid)
        elif isinstance(aid, str) and digits_re.fullmatch(aid.strip()):
            aid_str = aid.strip()
    if aid_str != exp_db_id:
        return ("MISMATCH", f"资产 {asset_name} 数字 ID 不匹配（actual={aid!r}, expected={exp_db_id}）")
    nid = a.get("node_id")
    if not isinstance(nid, str) or not nid.strip():
        return ("MISMATCH", f"资产 {asset_name} (assetId={exp_db_id}) 缺少有效 node_id")
    nid = nid.strip()
    if nid != exp_node_id:
        return ("MISMATCH", f"资产 {asset_name} node_id 不匹配（actual={nid}, expected={exp_node_id}）")
    item_size = a.get("size")
    size_ok = (not isinstance(item_size, bool)) and isinstance(item_size, int) and (item_size == exp_size_int)
    if not size_ok:
        return (
            "SIZE_CONFLICT",
            f"size_conflict: 资产 {asset_name} (assetId={exp_db_id}, nodeId={nid}) 字节大小 ({item_size!r}) 与已核验期望大小 ({exp_size_int}) 不一致，存在元数据冲突，需人工核查",
        )
    raw_digest = a.get("digest")
    if isinstance(raw_digest, str) and raw_digest.strip():
        m = digest_re.fullmatch(raw_digest.strip().lower())
        if not m:
            return ("MISMATCH", f"资产 {asset_name} (assetId={exp_db_id}, nodeId={nid}) 远端 digest 格式无效 ({raw_digest!r})")
        if m.group(1) != exp_sha_lc:
            return ("MISMATCH", f"资产 {asset_name} (assetId={exp_db_id}, nodeId={nid}) 远端 sha256 digest ({m.group(1)}) 与期望 ({exp_sha_lc}) 不一致")
        return ("VERIFIED", "")
    if already_dl_ok == "true":
        return ("VERIFIED", "")
    return ("NEED_DOWNLOAD", f"资产 {asset_name} (assetId={exp_db_id}) 未提供 sha256 digest，需按资产 ID 下载复核")

apk_st, apk_msg = check_asset(apk_name, expected_apk_db_id, expected_apk_node_id, expected_apk_size, expected_apk_sha, apk_dl_ok)
sha_st, sha_msg = check_asset(sha_name, expected_sha_db_id, expected_sha_node_id, expected_sha_size, expected_sha_sha, sha_dl_ok)

if apk_st == "SIZE_CONFLICT":
    emit("UNKNOWN", apk_st, sha_st, rel_url, live_tag, apk_msg)
if sha_st == "SIZE_CONFLICT":
    emit("UNKNOWN", apk_st, sha_st, rel_url, live_tag, sha_msg)
if apk_st == "MISMATCH":
    emit("PUBLIC_INCOMPLETE", apk_st, sha_st, rel_url, live_tag, apk_msg)
if sha_st == "MISMATCH":
    emit("PUBLIC_INCOMPLETE", apk_st, sha_st, rel_url, live_tag, sha_msg)
if apk_st == "MISSING" or sha_st == "MISSING":
    if len(assets) < 30:
        emit("PUBLIC_INCOMPLETE", apk_st, sha_st, rel_url, live_tag, apk_msg if apk_st == "MISSING" else sha_msg)
    emit(
        "NEED_ASSETS_LIST",
        apk_st,
        sha_st,
        rel_url,
        live_tag,
        f"REST Release 响应包含 {len(assets)} 项资产且未命中全部目标资产，可能存在分页截断，需核查分页资产列表",
    )
if apk_st == "NEED_DOWNLOAD" or sha_st == "NEED_DOWNLOAD":
    emit("NEED_DOWNLOAD", apk_st, sha_st, rel_url, live_tag, apk_msg if apk_st == "NEED_DOWNLOAD" else sha_msg)
emit("PUBLIC_INTACT", apk_st, sha_st, rel_url, live_tag, "")
' \
      "$expected_rel_db_id" \
      "$expected_rel_node_id" \
      "$expected_tag" \
      "$apk_name" \
      "$expected_apk_db_id" \
      "$expected_apk_node_id" \
      "$expected_apk_size" \
      "$expected_apk_sha" \
      "$apk_dl_ok" \
      "$sha_name" \
      "$expected_sha_db_id" \
      "$expected_sha_node_id" \
      "$expected_sha_size" \
      "$expected_sha_sha" \
      "$sha_dl_ok" <<<"$json_input"
    return 0
  elif command -v jq >/dev/null 2>&1; then
    local jq_out=""
    if jq_out="$(jq -Rsr \
      --arg expected_rel_db_id "$expected_rel_db_id" \
      --arg expected_rel_node_id "$expected_rel_node_id" \
      --arg expected_tag "$expected_tag" \
      --arg apk_name "$apk_name" \
      --arg expected_apk_db_id "$expected_apk_db_id" \
      --arg expected_apk_node_id "$expected_apk_node_id" \
      --arg expected_apk_size "$expected_apk_size" \
      --arg expected_apk_sha "$expected_apk_sha" \
      --arg apk_dl_ok "$apk_dl_ok" \
      --arg sha_name "$sha_name" \
      --arg expected_sha_db_id "$expected_sha_db_id" \
      --arg expected_sha_node_id "$expected_sha_node_id" \
      --arg expected_sha_size "$expected_sha_size" \
      --arg expected_sha_sha "$expected_sha_sha" \
      --arg sha_dl_ok "$sha_dl_ok" "${JQ_PARSE_STRICT_INT_JSON}"'
      def clean($v): (($v // "") | tostring | gsub("[\\r\\n]+"; " ") | gsub("^\\s+|\\s+$"; ""));
      def emit($v; $a; $s; $u; $t; $d):
        "\(clean($v))\n\(clean($a))\n\(clean($s))\n\(clean($u))\n\(clean($t))\n\(clean($d))";
      def norm_id($v):
        if ($v | type) == "number" then ($v | tostring)
        elif (($v | type) == "string") and (($v | gsub("^\\s+|\\s+$"; "")) | test("^[0-9]+$")) then ($v | gsub("^\\s+|\\s+$"; ""))
        else "" end;
      def size_matches($a; $exp_sz):
        ($a | has("size"))
        and (($a.size | type) == "number")
        and (($a.size | floor) == $a.size)
        and ($a.size == $exp_sz)
        and (($a.size | tostring) == ($exp_sz | tostring));
      def check_one($assets; $aname; $eid; $enode; $esize_str; $esha; $dl_ok):
        ($eid | gsub("^\\s+|\\s+$"; "")) as $exp_id
        | ($enode | gsub("^\\s+|\\s+$"; "")) as $exp_nid
        | (($esize_str | gsub("^\\s+|\\s+$"; "")) | tonumber) as $exp_sz
        | ($esha | gsub("^\\s+|\\s+$"; "") | ascii_downcase) as $exp_sha
        | [$assets[] | select((type == "object") and (.name == $aname))] as $m
        | if ($m | length) == 0 then
            {st: "MISSING", msg: "资产 \($aname) 缺失（count=0，期望 1）"}
          elif ($m | length) > 1 then
            {st: "MISMATCH", msg: "资产 \($aname) 数量异常（count=\($m | length)，期望 1）"}
          else
            $m[0] as $a
            | norm_id($a.id) as $aid
            | if $aid != $exp_id then
                {st: "MISMATCH", msg: "资产 \($aname) 数字 ID 不匹配（actual=\(fmt_json_val($a.id)), expected=\($exp_id)）"}
              elif (($a.node_id | type) != "string") or (($a.node_id | gsub("^\\s+|\\s+$"; "")) | length) == 0 then
                {st: "MISMATCH", msg: "资产 \($aname) (assetId=\($exp_id)) 缺少有效 node_id"}
              else
                ($a.node_id | gsub("^\\s+|\\s+$"; "")) as $nid
                | if $nid != $exp_nid then
                    {st: "MISMATCH", msg: "资产 \($aname) node_id 不匹配（actual=\($nid), expected=\($exp_nid)）"}
                  elif (size_matches($a; $exp_sz) | not) then
                    {st: "SIZE_CONFLICT", msg: "size_conflict: 资产 \($aname) (assetId=\($exp_id), nodeId=\($nid)) 字节大小 (\(fmt_json_val($a.size))) 与已核验期望大小 (\($exp_sz)) 不一致，存在元数据冲突，需人工核查"}
                  elif (($a.digest | type) == "string") and (($a.digest | gsub("^\\s+|\\s+$"; "")) | length) > 0 then
                    ($a.digest | gsub("^\\s+|\\s+$"; "") | ascii_downcase) as $d
                    | if ($d | test("^sha256:[0-9a-f]{64}$") | not) then
                        {st: "MISMATCH", msg: "资产 \($aname) (assetId=\($exp_id), nodeId=\($nid)) 远端 digest 格式无效"}
                      elif ($d | sub("^sha256:"; "")) != $exp_sha then
                        {st: "MISMATCH", msg: "资产 \($aname) (assetId=\($exp_id), nodeId=\($nid)) 远端 sha256 digest 与期望不一致"}
                      else {st: "VERIFIED", msg: ""} end
                  elif $dl_ok == "true" then {st: "VERIFIED", msg: ""}
                  else {st: "NEED_DOWNLOAD", msg: "资产 \($aname) (assetId=\($exp_id)) 未提供 sha256 digest，需按资产 ID 下载复核"} end
              end
          end;

      if (($expected_rel_db_id | gsub("^\\s+|\\s+$"; "")) | test("^[0-9]+$") | not)
         or (($expected_rel_node_id | gsub("^\\s+|\\s+$"; "")) | length) == 0
         or ($expected_tag | length) == 0
         or ($apk_name | length) == 0
         or (($expected_apk_db_id | gsub("^\\s+|\\s+$"; "")) | test("^[0-9]+$") | not)
         or (($expected_apk_node_id | gsub("^\\s+|\\s+$"; "")) | length) == 0
         or (($expected_apk_size | gsub("^\\s+|\\s+$"; "")) | test("^[0-9]+$") | not)
         or (($expected_apk_sha | gsub("^\\s+|\\s+$"; "") | ascii_downcase) | test("^[0-9a-f]{64}$") | not)
         or ($sha_name | length) == 0
         or (($expected_sha_db_id | gsub("^\\s+|\\s+$"; "")) | test("^[0-9]+$") | not)
         or (($expected_sha_node_id | gsub("^\\s+|\\s+$"; "")) | length) == 0
         or (($expected_sha_size | gsub("^\\s+|\\s+$"; "")) | test("^[0-9]+$") | not)
         or (($expected_sha_sha | gsub("^\\s+|\\s+$"; "") | ascii_downcase) | test("^[0-9a-f]{64}$") | not) then
        emit("UNKNOWN"; "UNKNOWN"; "UNKNOWN"; ""; ""; "缺少有效的期望 Release 或资产绑定参数，无法核查实时状态")
      else
        parse_strict_json
        | if (type != "object") then
            emit("UNKNOWN"; "UNKNOWN"; "UNKNOWN"; ""; ""; "远端 Release 实时状态响应不是 JSON 对象")
          else
            (if (.html_url | type) == "string" then .html_url else "" end) as $url
            | (if (.tag_name | type) == "string" then .tag_name else "" end) as $live_tag
            | norm_id(.id) as $rid
            | (if (.node_id | type) == "string" then (.node_id | gsub("^\\s+|\\s+$"; "")) else "" end) as $rnid
            | if ($rid != ($expected_rel_db_id | gsub("^\\s+|\\s+$"; ""))) or ($rnid != ($expected_rel_node_id | gsub("^\\s+|\\s+$"; ""))) then
                emit("UNKNOWN"; "UNKNOWN"; "UNKNOWN"; $url; $live_tag; "远端 Release 对象身份不匹配（expected: databaseId=\($expected_rel_db_id), nodeId=\($expected_rel_node_id); live: databaseId=\(fmt_json_val(.id)), nodeId=\(.node_id)）")
              elif ((.tag_name | type) != "string") or (.tag_name != $expected_tag) then
                emit("UNKNOWN"; "UNKNOWN"; "UNKNOWN"; $url; $live_tag; "tag_drift: 远端 Release 标签漂移或缺失（expected=\($expected_tag), actual=\(.tag_name), draft=\(.draft)），需人工核查")
              elif (.draft | type) != "boolean" then
                emit("UNKNOWN"; "UNKNOWN"; "UNKNOWN"; $url; $live_tag; "远端 Release draft 字段无效（draft=\(.draft)）")
              elif .draft == true then
                emit("ALREADY_DRAFT"; "UNKNOWN"; "UNKNOWN"; $url; $live_tag; "远端 Release 当前已处于私有草稿状态（draft=true）")
              elif ((has("assets") | not) or (.assets == null)) then
                emit("NEED_ASSETS_LIST"; "UNKNOWN"; "UNKNOWN"; $url; $live_tag; "REST Release 响应未包含 assets 列表，需拉取分页资产接口核查")
              elif (.assets | type) != "array" then
                emit("UNKNOWN"; "UNKNOWN"; "UNKNOWN"; $url; $live_tag; "REST Release 响应中的 assets 字段类型无效")
              else
                (check_one(.assets; $apk_name; $expected_apk_db_id; $expected_apk_node_id; $expected_apk_size; $expected_apk_sha; $apk_dl_ok)) as $apk_r
                | (check_one(.assets; $sha_name; $expected_sha_db_id; $expected_sha_node_id; $expected_sha_size; $expected_sha_sha; $sha_dl_ok)) as $sha_r
                | if $apk_r.st == "SIZE_CONFLICT" then
                    emit("UNKNOWN"; $apk_r.st; $sha_r.st; $url; $live_tag; $apk_r.msg)
                  elif $sha_r.st == "SIZE_CONFLICT" then
                    emit("UNKNOWN"; $apk_r.st; $sha_r.st; $url; $live_tag; $sha_r.msg)
                  elif $apk_r.st == "MISMATCH" then
                    emit("PUBLIC_INCOMPLETE"; $apk_r.st; $sha_r.st; $url; $live_tag; $apk_r.msg)
                  elif $sha_r.st == "MISMATCH" then
                    emit("PUBLIC_INCOMPLETE"; $apk_r.st; $sha_r.st; $url; $live_tag; $sha_r.msg)
                  elif ($apk_r.st == "MISSING") or ($sha_r.st == "MISSING") then
                    if (.assets | length) < 30 then
                      emit("PUBLIC_INCOMPLETE"; $apk_r.st; $sha_r.st; $url; $live_tag; (if $apk_r.st == "MISSING" then $apk_r.msg else $sha_r.msg end))
                    else
                      emit("NEED_ASSETS_LIST"; $apk_r.st; $sha_r.st; $url; $live_tag; "REST Release 响应包含 \(.assets | length) 项资产且未命中全部目标资产，可能存在分页截断，需核查分页资产列表")
                    end
                  elif ($apk_r.st == "NEED_DOWNLOAD") or ($sha_r.st == "NEED_DOWNLOAD") then
                    emit("NEED_DOWNLOAD"; $apk_r.st; $sha_r.st; $url; $live_tag; (if $apk_r.st == "NEED_DOWNLOAD" then $apk_r.msg else $sha_r.msg end))
                  else
                    emit("PUBLIC_INTACT"; $apk_r.st; $sha_r.st; $url; $live_tag; "")
                  end
              end
          end
      end
    ' <<<"$json_input" 2>/dev/null)"; then
      printf '%s\n' "$jq_out"
      return 0
    fi
    printf 'UNKNOWN\nUNKNOWN\nUNKNOWN\n\n\n解析远端 Release 实时状态 JSON 失败\n'
    return 0
  else
    printf 'UNKNOWN\nUNKNOWN\nUNKNOWN\n\n\n本机缺少 python3 与 jq，无法解析远端 Release 实时状态 JSON\n'
    return 0
  fi
}

# Evaluates a concatenated JSON array file of Release assets (from paginated `/releases/{id}/assets`).
# Always prints exactly 4 lines on stdout: verdict, apk_state, sha_state, detail.
evaluate_live_assets_array_json() {
  local assets_file="$1"
  local is_truncated="$2"
  local apk_name="$3"
  local expected_apk_db_id="$4"
  local expected_apk_node_id="$5"
  local expected_apk_size="$6"
  local expected_apk_sha="$7"
  local apk_dl_ok="$8"
  local sha_name="$9"
  local expected_sha_db_id="${10}"
  local expected_sha_node_id="${11}"
  local expected_sha_size="${12}"
  local expected_sha_sha="${13}"
  local sha_dl_ok="${14}"

  if command -v python3 >/dev/null 2>&1; then
    python3 -c '
import json, re, sys

(
    assets_file,
    is_truncated,
    apk_name,
    expected_apk_db_id,
    expected_apk_node_id,
    expected_apk_size,
    expected_apk_sha,
    apk_dl_ok,
    sha_name,
    expected_sha_db_id,
    expected_sha_node_id,
    expected_sha_size,
    expected_sha_sha,
    sha_dl_ok,
) = sys.argv[1:15]

def clean_line(val):
    if not isinstance(val, str):
        val = "" if val is None else str(val)
    return re.sub(r"[\r\n]+", " ", val).strip()

def emit(verdict, apk_st="UNKNOWN", sha_st="UNKNOWN", detail=""):
    print(clean_line(verdict))
    print(clean_line(apk_st))
    print(clean_line(sha_st))
    print(clean_line(detail))
    sys.exit(0)

digits_re = re.compile(r"^[0-9]+$")
sha64_re = re.compile(r"^[0-9a-f]{64}$")
digest_re = re.compile(r"^sha256:([0-9a-f]{64})$")

if (
    not apk_name
    or not digits_re.fullmatch(expected_apk_db_id.strip())
    or not expected_apk_node_id.strip()
    or not digits_re.fullmatch(expected_apk_size.strip())
    or not sha64_re.fullmatch(expected_apk_sha.strip().lower())
    or not sha_name
    or not digits_re.fullmatch(expected_sha_db_id.strip())
    or not expected_sha_node_id.strip()
    or not digits_re.fullmatch(expected_sha_size.strip())
    or not sha64_re.fullmatch(expected_sha_sha.strip().lower())
):
    emit("UNKNOWN", detail="缺少有效的期望资产绑定参数，无法核查分页资产列表")

def _reject_json_constant(token):
    raise ValueError(f"invalid non-RFC-8259 JSON constant: {token}")

try:
    with open(assets_file, "r", encoding="utf-8") as fh:
        assets = json.load(fh, parse_constant=_reject_json_constant)
except Exception as exc:
    emit("UNKNOWN", detail=f"解析分页资产列表 JSON 失败：{exc}")

if not isinstance(assets, list):
    emit("UNKNOWN", detail="分页资产列表响应不是 JSON 数组")

def check_asset(asset_name, exp_db_id, exp_node_id, exp_size_str, exp_sha, already_dl_ok):
    exp_db_id = exp_db_id.strip()
    exp_node_id = exp_node_id.strip()
    exp_size_int = int(exp_size_str.strip())
    exp_sha_lc = exp_sha.strip().lower()
    matches = [a for a in assets if isinstance(a, dict) and a.get("name") == asset_name]
    if len(matches) == 0:
        return ("MISSING", f"资产 {asset_name} 在完整资产列表中缺失（count=0，期望 1）")
    if len(matches) > 1:
        return ("MISMATCH", f"资产 {asset_name} 数量异常（count={len(matches)}，期望 1）")
    a = matches[0]
    aid = a.get("id")
    aid_str = ""
    if not isinstance(aid, bool):
        if isinstance(aid, int):
            aid_str = str(aid)
        elif isinstance(aid, str) and digits_re.fullmatch(aid.strip()):
            aid_str = aid.strip()
    if aid_str != exp_db_id:
        return ("MISMATCH", f"资产 {asset_name} 数字 ID 不匹配（actual={aid!r}, expected={exp_db_id}）")
    nid = a.get("node_id")
    if not isinstance(nid, str) or not nid.strip():
        return ("MISMATCH", f"资产 {asset_name} (assetId={exp_db_id}) 缺少有效 node_id")
    nid = nid.strip()
    if nid != exp_node_id:
        return ("MISMATCH", f"资产 {asset_name} node_id 不匹配（actual={nid}, expected={exp_node_id}）")
    item_size = a.get("size")
    size_ok = (not isinstance(item_size, bool)) and isinstance(item_size, int) and (item_size == exp_size_int)
    if not size_ok:
        return (
            "SIZE_CONFLICT",
            f"size_conflict: 资产 {asset_name} (assetId={exp_db_id}, nodeId={nid}) 字节大小 ({item_size!r}) 与已核验期望大小 ({exp_size_int}) 不一致，存在元数据冲突，需人工核查",
        )
    raw_digest = a.get("digest")
    if isinstance(raw_digest, str) and raw_digest.strip():
        m = digest_re.fullmatch(raw_digest.strip().lower())
        if not m:
            return ("MISMATCH", f"资产 {asset_name} (assetId={exp_db_id}, nodeId={nid}) 远端 digest 格式无效 ({raw_digest!r})")
        if m.group(1) != exp_sha_lc:
            return ("MISMATCH", f"资产 {asset_name} (assetId={exp_db_id}, nodeId={nid}) 远端 sha256 digest ({m.group(1)}) 与期望 ({exp_sha_lc}) 不一致")
        return ("VERIFIED", "")
    if already_dl_ok == "true":
        return ("VERIFIED", "")
    return ("NEED_DOWNLOAD", f"资产 {asset_name} (assetId={exp_db_id}) 未提供 sha256 digest，需按资产 ID 下载复核")

apk_st, apk_msg = check_asset(apk_name, expected_apk_db_id, expected_apk_node_id, expected_apk_size, expected_apk_sha, apk_dl_ok)
sha_st, sha_msg = check_asset(sha_name, expected_sha_db_id, expected_sha_node_id, expected_sha_size, expected_sha_sha, sha_dl_ok)

if apk_st == "SIZE_CONFLICT":
    emit("UNKNOWN", apk_st, sha_st, apk_msg)
if sha_st == "SIZE_CONFLICT":
    emit("UNKNOWN", apk_st, sha_st, sha_msg)
if apk_st == "MISMATCH":
    emit("PUBLIC_INCOMPLETE", apk_st, sha_st, apk_msg)
if sha_st == "MISMATCH":
    emit("PUBLIC_INCOMPLETE", apk_st, sha_st, sha_msg)
if apk_st == "MISSING" or sha_st == "MISSING":
    if is_truncated != "true":
        emit("PUBLIC_INCOMPLETE", apk_st, sha_st, apk_msg if apk_st == "MISSING" else sha_msg)
    emit("UNKNOWN", apk_st, sha_st, "Release 资产列表达到分页核查上限，无法确认缺失资产状态")
if apk_st == "NEED_DOWNLOAD" or sha_st == "NEED_DOWNLOAD":
    emit("NEED_DOWNLOAD", apk_st, sha_st, apk_msg if apk_st == "NEED_DOWNLOAD" else sha_msg)
emit("PUBLIC_INTACT", apk_st, sha_st, "")
' \
      "$assets_file" \
      "$is_truncated" \
      "$apk_name" \
      "$expected_apk_db_id" \
      "$expected_apk_node_id" \
      "$expected_apk_size" \
      "$expected_apk_sha" \
      "$apk_dl_ok" \
      "$sha_name" \
      "$expected_sha_db_id" \
      "$expected_sha_node_id" \
      "$expected_sha_size" \
      "$expected_sha_sha" \
      "$sha_dl_ok"
    return 0
  elif command -v jq >/dev/null 2>&1; then
    local jq_out=""
    if jq_out="$(jq -Rsr \
      --arg is_truncated "$is_truncated" \
      --arg apk_name "$apk_name" \
      --arg expected_apk_db_id "$expected_apk_db_id" \
      --arg expected_apk_node_id "$expected_apk_node_id" \
      --arg expected_apk_size "$expected_apk_size" \
      --arg expected_apk_sha "$expected_apk_sha" \
      --arg apk_dl_ok "$apk_dl_ok" \
      --arg sha_name "$sha_name" \
      --arg expected_sha_db_id "$expected_sha_db_id" \
      --arg expected_sha_node_id "$expected_sha_node_id" \
      --arg expected_sha_size "$expected_sha_size" \
      --arg expected_sha_sha "$expected_sha_sha" \
      --arg sha_dl_ok "$sha_dl_ok" "${JQ_PARSE_STRICT_INT_JSON}"'
      def clean($v): (($v // "") | tostring | gsub("[\\r\\n]+"; " ") | gsub("^\\s+|\\s+$"; ""));
      def emit($v; $a; $s; $d):
        "\(clean($v))\n\(clean($a))\n\(clean($s))\n\(clean($d))";
      def norm_id($v):
        if ($v | type) == "number" then ($v | tostring)
        elif (($v | type) == "string") and (($v | gsub("^\\s+|\\s+$"; "")) | test("^[0-9]+$")) then ($v | gsub("^\\s+|\\s+$"; ""))
        else "" end;
      def size_matches($a; $exp_sz):
        ($a | has("size"))
        and (($a.size | type) == "number")
        and (($a.size | floor) == $a.size)
        and ($a.size == $exp_sz)
        and (($a.size | tostring) == ($exp_sz | tostring));
      def check_one($assets; $aname; $eid; $enode; $esize_str; $esha; $dl_ok):
        ($eid | gsub("^\\s+|\\s+$"; "")) as $exp_id
        | ($enode | gsub("^\\s+|\\s+$"; "")) as $exp_nid
        | (($esize_str | gsub("^\\s+|\\s+$"; "")) | tonumber) as $exp_sz
        | ($esha | gsub("^\\s+|\\s+$"; "") | ascii_downcase) as $exp_sha
        | [$assets[] | select((type == "object") and (.name == $aname))] as $m
        | if ($m | length) == 0 then
            {st: "MISSING", msg: "资产 \($aname) 在完整资产列表中缺失（count=0，期望 1）"}
          elif ($m | length) > 1 then
            {st: "MISMATCH", msg: "资产 \($aname) 数量异常（count=\($m | length)，期望 1）"}
          else
            $m[0] as $a
            | norm_id($a.id) as $aid
            | if $aid != $exp_id then
                {st: "MISMATCH", msg: "资产 \($aname) 数字 ID 不匹配（actual=\(fmt_json_val($a.id)), expected=\($exp_id)）"}
              elif (($a.node_id | type) != "string") or (($a.node_id | gsub("^\\s+|\\s+$"; "")) | length) == 0 then
                {st: "MISMATCH", msg: "资产 \($aname) (assetId=\($exp_id)) 缺少有效 node_id"}
              else
                ($a.node_id | gsub("^\\s+|\\s+$"; "")) as $nid
                | if $nid != $exp_nid then
                    {st: "MISMATCH", msg: "资产 \($aname) node_id 不匹配（actual=\($nid), expected=\($exp_nid)）"}
                  elif (size_matches($a; $exp_sz) | not) then
                    {st: "SIZE_CONFLICT", msg: "size_conflict: 资产 \($aname) (assetId=\($exp_id), nodeId=\($nid)) 字节大小 (\(fmt_json_val($a.size))) 与已核验期望大小 (\($exp_sz)) 不一致，存在元数据冲突，需人工核查"}
                  elif (($a.digest | type) == "string") and (($a.digest | gsub("^\\s+|\\s+$"; "")) | length) > 0 then
                    ($a.digest | gsub("^\\s+|\\s+$"; "") | ascii_downcase) as $d
                    | if ($d | test("^sha256:[0-9a-f]{64}$") | not) then
                        {st: "MISMATCH", msg: "资产 \($aname) (assetId=\($exp_id), nodeId=\($nid)) 远端 digest 格式无效"}
                      elif ($d | sub("^sha256:"; "")) != $exp_sha then
                        {st: "MISMATCH", msg: "资产 \($aname) (assetId=\($exp_id), nodeId=\($nid)) 远端 sha256 digest 与期望不一致"}
                      else {st: "VERIFIED", msg: ""} end
                  elif $dl_ok == "true" then {st: "VERIFIED", msg: ""}
                  else {st: "NEED_DOWNLOAD", msg: "资产 \($aname) (assetId=\($exp_id)) 未提供 sha256 digest，需按资产 ID 下载复核"} end
              end
          end;

      if ($apk_name | length) == 0
         or (($expected_apk_db_id | gsub("^\\s+|\\s+$"; "")) | test("^[0-9]+$") | not)
         or (($expected_apk_node_id | gsub("^\\s+|\\s+$"; "")) | length) == 0
         or (($expected_apk_size | gsub("^\\s+|\\s+$"; "")) | test("^[0-9]+$") | not)
         or (($expected_apk_sha | gsub("^\\s+|\\s+$"; "") | ascii_downcase) | test("^[0-9a-f]{64}$") | not)
         or ($sha_name | length) == 0
         or (($expected_sha_db_id | gsub("^\\s+|\\s+$"; "")) | test("^[0-9]+$") | not)
         or (($expected_sha_node_id | gsub("^\\s+|\\s+$"; "")) | length) == 0
         or (($expected_sha_size | gsub("^\\s+|\\s+$"; "")) | test("^[0-9]+$") | not)
         or (($expected_sha_sha | gsub("^\\s+|\\s+$"; "") | ascii_downcase) | test("^[0-9a-f]{64}$") | not) then
        emit("UNKNOWN"; "UNKNOWN"; "UNKNOWN"; "缺少有效的期望资产绑定参数，无法核查分页资产列表")
      else
        parse_strict_json
        | if (type != "array") then
            emit("UNKNOWN"; "UNKNOWN"; "UNKNOWN"; "分页资产列表响应不是 JSON 数组")
          else
            (check_one(.; $apk_name; $expected_apk_db_id; $expected_apk_node_id; $expected_apk_size; $expected_apk_sha; $apk_dl_ok)) as $apk_r
            | (check_one(.; $sha_name; $expected_sha_db_id; $expected_sha_node_id; $expected_sha_size; $expected_sha_sha; $sha_dl_ok)) as $sha_r
            | if $apk_r.st == "SIZE_CONFLICT" then
                emit("UNKNOWN"; $apk_r.st; $sha_r.st; $apk_r.msg)
              elif $sha_r.st == "SIZE_CONFLICT" then
                emit("UNKNOWN"; $apk_r.st; $sha_r.st; $sha_r.msg)
              elif $apk_r.st == "MISMATCH" then
                emit("PUBLIC_INCOMPLETE"; $apk_r.st; $sha_r.st; $apk_r.msg)
              elif $sha_r.st == "MISMATCH" then
                emit("PUBLIC_INCOMPLETE"; $apk_r.st; $sha_r.st; $sha_r.msg)
              elif ($apk_r.st == "MISSING") or ($sha_r.st == "MISSING") then
                if $is_truncated != "true" then
                  emit("PUBLIC_INCOMPLETE"; $apk_r.st; $sha_r.st; (if $apk_r.st == "MISSING" then $apk_r.msg else $sha_r.msg end))
                else
                  emit("UNKNOWN"; $apk_r.st; $sha_r.st; "Release 资产列表达到分页核查上限，无法确认缺失资产状态")
                end
              elif ($apk_r.st == "NEED_DOWNLOAD") or ($sha_r.st == "NEED_DOWNLOAD") then
                emit("NEED_DOWNLOAD"; $apk_r.st; $sha_r.st; (if $apk_r.st == "NEED_DOWNLOAD" then $apk_r.msg else $sha_r.msg end))
              else
                emit("PUBLIC_INTACT"; $apk_r.st; $sha_r.st; "")
              end
          end
      end
    ' "$assets_file" 2>/dev/null)"; then
      printf '%s\n' "$jq_out"
      return 0
    fi
    printf 'UNKNOWN\nUNKNOWN\nUNKNOWN\n解析分页资产列表 JSON 失败\n'
    return 0
  else
    printf 'UNKNOWN\nUNKNOWN\nUNKNOWN\n本机缺少 python3 与 jq，无法解析分页资产列表 JSON\n'
    return 0
  fi
}

# Downloads a bound release asset by numeric ID (`Accept: application/octet-stream`) when REST
# metadata omits `digest` and checks BOTH exact byte size AND SHA-256 against expected values.
# Populates LIVE_ASSET_DOWNLOAD_VERDICT (VERIFIED | CONTENT_MISMATCH | READ_FAILED) and
# LIVE_ASSET_DOWNLOAD_DETAIL.
# Note: HTTP 404 / transport errors / empty reads NEVER return CONTENT_MISMATCH directly (per
# GitHub REST troubleshooting docs, 404 on binary download does not prove asset deletion); the
# caller must re-query fresh Release metadata to distinguish true metadata absence from read failure.
verify_live_asset_download_by_id() {
  LIVE_ASSET_DOWNLOAD_VERDICT="READ_FAILED"
  LIVE_ASSET_DOWNLOAD_DETAIL=""

  local d_host="$1"
  local d_owner_repo="$2"
  local d_asset_name="$3"
  local d_asset_db_id="$4"
  local d_expected_size="$5"
  local d_expected_sha="$6"

  if [[ ! "$d_expected_size" =~ ^[0-9]+$ ]]; then
    LIVE_ASSET_DOWNLOAD_VERDICT="READ_FAILED"
    LIVE_ASSET_DOWNLOAD_DETAIL="按资产 ID (${d_asset_db_id}) 下载复核 ${d_asset_name} 缺少有效的期望字节大小 (${d_expected_size:-missing})"
    return 0
  fi

  local stage_tmp_dir="${RELEASE_STAGE_DIR:-/tmp}"
  local tmp_file=""
  local err_log=""
  tmp_file="$(mktemp "${stage_tmp_dir}/verify-live-asset-${d_asset_db_id}.XXXXXX")"
  err_log="$(mktemp "${stage_tmp_dir}/verify-live-asset-${d_asset_db_id}-err.XXXXXX")"

  echo "==> 实时资产核查：REST 元数据未提供资产 ${d_asset_name} (assetId=${d_asset_db_id}) 的 sha256 digest，正在按资产 ID 下载复核字节大小与内容哈希..." >&2
  if ! run_gh api --hostname "$d_host" \
      -H "Accept: application/octet-stream" \
      "repos/${d_owner_repo}/releases/assets/${d_asset_db_id}" \
      > "$tmp_file" 2>"$err_log"; then
    local dl_err=""
    dl_err="$(cat "$err_log" 2>/dev/null || true)"
    rm -f "$tmp_file" "$err_log"
    LIVE_ASSET_DOWNLOAD_VERDICT="READ_FAILED"
    LIVE_ASSET_DOWNLOAD_DETAIL="按资产 ID (${d_asset_db_id}) 下载复核 ${d_asset_name} 失败：${dl_err}"
    return 0
  fi
  rm -f "$err_log"

  if [[ ! -f "$tmp_file" || ! -s "$tmp_file" ]]; then
    rm -f "$tmp_file"
    LIVE_ASSET_DOWNLOAD_VERDICT="READ_FAILED"
    LIVE_ASSET_DOWNLOAD_DETAIL="按资产 ID (${d_asset_db_id}) 下载复核 ${d_asset_name} 返回空内容（0 字节）"
    return 0
  fi

  local downloaded_size downloaded_sha expected_sha_lc
  downloaded_size="$(wc -c < "$tmp_file" | tr -d '[:space:]')"
  downloaded_sha="$(compute_sha256_hex "$tmp_file" | tr '[:upper:]' '[:lower:]')"
  expected_sha_lc="$(printf '%s' "$d_expected_sha" | tr '[:upper:]' '[:lower:]')"
  rm -f "$tmp_file"

  if [[ ! "$downloaded_sha" =~ ^[0-9a-f]{64}$ ]]; then
    LIVE_ASSET_DOWNLOAD_VERDICT="READ_FAILED"
    LIVE_ASSET_DOWNLOAD_DETAIL="按资产 ID (${d_asset_db_id}) 下载复核 ${d_asset_name} 后计算 SHA-256 失败"
    return 0
  fi

  if [[ "$downloaded_sha" != "$expected_sha_lc" ]]; then
    LIVE_ASSET_DOWNLOAD_VERDICT="CONTENT_MISMATCH"
    LIVE_ASSET_DOWNLOAD_DETAIL="按资产 ID (${d_asset_db_id}) 下载复核 ${d_asset_name} SHA-256 (${downloaded_sha}) 与期望 (${expected_sha_lc}) 不一致（size=${downloaded_size:-missing}, expected=${d_expected_size}）"
    return 0
  fi

  if [[ "$downloaded_size" != "$d_expected_size" ]]; then
    LIVE_ASSET_DOWNLOAD_VERDICT="READ_FAILED"
    LIVE_ASSET_DOWNLOAD_DETAIL="size_conflict: 按资产 ID (${d_asset_db_id}) 下载复核 ${d_asset_name} 字节大小 (${downloaded_size:-missing}) 与期望 (${d_expected_size}) 不一致（SHA-256=${downloaded_sha}）"
    return 0
  fi

  echo "==> 实时资产核查：按资产 ID (${d_asset_db_id}) 下载复核 ${d_asset_name} 字节大小 (${downloaded_size}) 与 SHA-256 一致 (${downloaded_sha})。" >&2
  LIVE_ASSET_DOWNLOAD_VERDICT="VERIFIED"
  LIVE_ASSET_DOWNLOAD_DETAIL=""
  return 0
}

# Shared read-only live same-identity Release + assets state verifier used by all post-publish
# failure / ambiguity paths (`report_post_publish_live_state_for_manual_check`).
#
# Populates:
#   LIVE_RELEASE_ASSET_STATE: ALREADY_DRAFT | PUBLIC_INTACT | PUBLIC_INCOMPLETE | UNKNOWN
#   LIVE_RELEASE_URL
#   LIVE_RELEASE_TAG_NAME
#   LIVE_RELEASE_DETAIL
verify_live_published_release_assets_state() {
  LIVE_RELEASE_ASSET_STATE="UNKNOWN"
  LIVE_RELEASE_URL=""
  LIVE_RELEASE_TAG_NAME=""
  LIVE_RELEASE_DETAIL=""

  local v_host="$1"
  local v_owner_repo="$2"
  local v_rel_db_id="$3"
  local v_rel_node_id="$4"
  local v_tag_name="$5"
  local v_apk_name="$6"
  local v_apk_db_id="$7"
  local v_apk_node_id="$8"
  local v_apk_size="$9"
  local v_apk_sha256="${10}"
  local v_sha_name="${11}"
  local v_sha_db_id="${12}"
  local v_sha_node_id="${13}"
  local v_sha_size="${14}"
  local v_sha_sha256="${15}"
  local prefetched_release_json="${16:-}"

  if [[ -z "$v_host" || -z "$v_owner_repo" || ! "$v_rel_db_id" =~ ^[0-9]+$ || -z "${v_rel_node_id// /}" || -z "$v_tag_name" || \
        -z "$v_apk_name" || ! "$v_apk_db_id" =~ ^[0-9]+$ || -z "${v_apk_node_id// /}" || ! "$v_apk_size" =~ ^[0-9]+$ || ! "$v_apk_sha256" =~ ^[0-9a-fA-F]{64}$ || \
        -z "$v_sha_name" || ! "$v_sha_db_id" =~ ^[0-9]+$ || -z "${v_sha_node_id// /}" || ! "$v_sha_size" =~ ^[0-9]+$ || ! "$v_sha_sha256" =~ ^[0-9a-fA-F]{64}$ ]]; then
    LIVE_RELEASE_ASSET_STATE="UNKNOWN"
    LIVE_RELEASE_DETAIL="缺少完整的 Release 或资产绑定标识（databaseId/node_id/size/sha256），无法安全判定远端资产完整性"
    return 0
  fi

  local stage_tmp_dir="${RELEASE_STAGE_DIR:-/tmp}"
  local apk_dl_ok="false"
  local sha_dl_ok="false"
  local meta_verdict="" meta_apk_st="" meta_sha_st="" meta_url="" meta_live_tag="" meta_detail=""

  fetch_and_evaluate_live_release_metadata() {
    local use_prefetched="$1"
    local cur_apk_dl_ok="$2"
    local cur_sha_dl_ok="$3"

    meta_verdict="UNKNOWN"
    meta_apk_st="UNKNOWN"
    meta_sha_st="UNKNOWN"
    meta_url=""
    meta_live_tag=""
    meta_detail=""

    local rel_json=""
    if [[ "$use_prefetched" == "true" && -n "$prefetched_release_json" ]]; then
      rel_json="$prefetched_release_json"
    else
      local get_err_log=""
      get_err_log="$(mktemp "${stage_tmp_dir}/live-rel-get-err.XXXXXX")"
      if ! rel_json="$(run_gh api --hostname "$v_host" \
          -H "Accept: application/vnd.github+json" \
          "repos/${v_owner_repo}/releases/${v_rel_db_id}" 2>"$get_err_log")"; then
        local get_err_msg=""
        get_err_msg="$(cat "$get_err_log" 2>/dev/null || true)"
        rm -f "$get_err_log"
        meta_verdict="UNKNOWN"
        meta_detail="实时查询 GET repos/${v_owner_repo}/releases/${v_rel_db_id} 失败：${get_err_msg} ${rel_json}"
        return 0
      fi
      rm -f "$get_err_log"
    fi

    local eval_out=""
    eval_out="$(evaluate_live_release_rest_json \
      "$rel_json" \
      "$v_rel_db_id" "$v_rel_node_id" "$v_tag_name" \
      "$v_apk_name" "$v_apk_db_id" "$v_apk_node_id" "$v_apk_size" "$v_apk_sha256" "$cur_apk_dl_ok" \
      "$v_sha_name" "$v_sha_db_id" "$v_sha_node_id" "$v_sha_size" "$v_sha_sha256" "$cur_sha_dl_ok")"

    {
      IFS= read -r meta_verdict || true
      IFS= read -r meta_apk_st || true
      IFS= read -r meta_sha_st || true
      IFS= read -r meta_url || true
      IFS= read -r meta_live_tag || true
      IFS= read -r meta_detail || true
    } <<<"$eval_out"

    local pre_apk_st="$meta_apk_st"
    local pre_sha_st="$meta_sha_st"

    if [[ "$meta_verdict" == "NEED_ASSETS_LIST" ]]; then
      local pages_dir=""
      pages_dir="$(mktemp -d "${stage_tmp_dir}/live-assets-pages.XXXXXX")"
      local page=1
      local max_pages=20
      local is_truncated="false"
      local page_files=()
      while [[ "$page" -le "$max_pages" ]]; do
        local p_file="${pages_dir}/page_${page}.json"
        local p_err="${pages_dir}/page_${page}.err"
        if ! run_gh api --hostname "$v_host" \
            -H "Accept: application/vnd.github+json" \
            "repos/${v_owner_repo}/releases/${v_rel_db_id}/assets?per_page=100&page=${page}" \
            > "$p_file" 2>"$p_err"; then
          local p_err_msg=""
          p_err_msg="$(cat "$p_err" 2>/dev/null || true)"
          rm -rf "$pages_dir"
          meta_verdict="UNKNOWN"
          meta_detail="分页查询 Release 资产列表失败 (page=${page})：${p_err_msg}"
          return 0
        fi
        local p_len=""
        if ! p_len="$(json_array_length_from_file "$p_file")"; then
          rm -rf "$pages_dir"
          meta_verdict="UNKNOWN"
          meta_detail="Release 资产分页响应不是有效的 JSON 数组 (page=${page})"
          return 0
        fi
        page_files+=("$p_file")
        if [[ "$p_len" -lt 100 ]]; then
          break
        fi
        if [[ "$page" -eq "$max_pages" ]]; then
          is_truncated="true"
        fi
        page=$((page + 1))
      done

      local merged_assets_file="${pages_dir}/merged_assets.json"
      if ! merge_json_array_files "$merged_assets_file" "${page_files[@]}"; then
        rm -rf "$pages_dir"
        meta_verdict="UNKNOWN"
        meta_detail="合并 Release 资产分页 JSON 失败"
        return 0
      fi

      local assets_eval_out=""
      assets_eval_out="$(evaluate_live_assets_array_json \
        "$merged_assets_file" "$is_truncated" \
        "$v_apk_name" "$v_apk_db_id" "$v_apk_node_id" "$v_apk_size" "$v_apk_sha256" "$cur_apk_dl_ok" \
        "$v_sha_name" "$v_sha_db_id" "$v_sha_node_id" "$v_sha_size" "$v_sha_sha256" "$cur_sha_dl_ok")"
      rm -rf "$pages_dir"

      local paged_verdict="" paged_apk_st="" paged_sha_st="" paged_detail=""
      {
        IFS= read -r paged_verdict || true
        IFS= read -r paged_apk_st || true
        IFS= read -r paged_sha_st || true
        IFS= read -r paged_detail || true
      } <<<"$assets_eval_out"

      # Post-pagination live Release identity, tag, and draft state re-check:
      # `/releases/{id}/assets` pages carry no Release `tag_name`, `node_id`, or `draft` flag,
      # so re-verify live Release metadata AFTER pagination completes before allowing any
      # paginated assets verdict (`PUBLIC_INCOMPLETE` / `PUBLIC_INTACT` / `NEED_DOWNLOAD`) to stand.
      local post_rel_json=""
      local post_get_err_log=""
      post_get_err_log="$(mktemp "${stage_tmp_dir}/live-rel-post-page-get-err.XXXXXX")"
      if ! post_rel_json="$(run_gh api --hostname "$v_host" \
          -H "Accept: application/vnd.github+json" \
          "repos/${v_owner_repo}/releases/${v_rel_db_id}" 2>"$post_get_err_log")"; then
        local post_get_err_msg=""
        post_get_err_msg="$(cat "$post_get_err_log" 2>/dev/null || true)"
        rm -f "$post_get_err_log"
        meta_verdict="UNKNOWN"
        meta_apk_st="UNKNOWN"
        meta_sha_st="UNKNOWN"
        meta_url=""
        meta_live_tag=""
        meta_detail="分页资产核查后复核 Release 身份与标签失败：${post_get_err_msg} ${post_rel_json}"
        return 0
      fi
      rm -f "$post_get_err_log"

      local post_eval_out=""
      post_eval_out="$(evaluate_live_release_rest_json \
        "$post_rel_json" \
        "$v_rel_db_id" "$v_rel_node_id" "$v_tag_name" \
        "$v_apk_name" "$v_apk_db_id" "$v_apk_node_id" "$v_apk_size" "$v_apk_sha256" "$cur_apk_dl_ok" \
        "$v_sha_name" "$v_sha_db_id" "$v_sha_node_id" "$v_sha_size" "$v_sha_sha256" "$cur_sha_dl_ok")"

      local post_verdict="" post_apk_st="" post_sha_st="" post_url="" post_live_tag="" post_detail=""
      {
        IFS= read -r post_verdict || true
        IFS= read -r post_apk_st || true
        IFS= read -r post_sha_st || true
        IFS= read -r post_url || true
        IFS= read -r post_live_tag || true
        IFS= read -r post_detail || true
      } <<<"$post_eval_out"

      case "$post_verdict" in
        UNKNOWN)
          meta_verdict="UNKNOWN"
          meta_apk_st="$post_apk_st"
          meta_sha_st="$post_sha_st"
          meta_url="$post_url"
          meta_live_tag="$post_live_tag"
          if [[ "$post_apk_st" == "SIZE_CONFLICT" || "$post_sha_st" == "SIZE_CONFLICT" ]]; then
            meta_detail="post_pagination_size_conflict: ${post_detail}"
          else
            meta_apk_st="UNKNOWN"
            meta_sha_st="UNKNOWN"
            meta_detail="post_pagination_identity_drift: ${post_detail}"
          fi
          ;;
        ALREADY_DRAFT)
          meta_verdict="ALREADY_DRAFT"
          meta_apk_st="UNKNOWN"
          meta_sha_st="UNKNOWN"
          meta_url="$post_url"
          meta_live_tag="$post_live_tag"
          meta_detail="$post_detail"
          ;;
        NEED_ASSETS_LIST)
          if [[ "$paged_apk_st" == "SIZE_CONFLICT" || "$paged_sha_st" == "SIZE_CONFLICT" ]]; then
            meta_verdict="UNKNOWN"
            meta_apk_st="$paged_apk_st"
            meta_sha_st="$paged_sha_st"
            if [[ -n "$post_url" ]]; then
              meta_url="$post_url"
            fi
            meta_live_tag="$post_live_tag"
            meta_detail="$paged_detail"
          elif [[ ( "$pre_apk_st" != "UNKNOWN" && "$pre_apk_st" != "MISSING" && \
                  ( "$pre_apk_st" != "$paged_apk_st" || ( "$post_apk_st" != "UNKNOWN" && "$post_apk_st" != "MISSING" && "$pre_apk_st" != "$post_apk_st" ) ) ) || \
                ( "$pre_sha_st" != "UNKNOWN" && "$pre_sha_st" != "MISSING" && \
                  ( "$pre_sha_st" != "$paged_sha_st" || ( "$post_sha_st" != "UNKNOWN" && "$post_sha_st" != "MISSING" && "$pre_sha_st" != "$post_sha_st" ) ) ) ]]; then
            meta_verdict="UNKNOWN"
            meta_apk_st="UNKNOWN"
            meta_sha_st="UNKNOWN"
            if [[ -n "$post_url" ]]; then
              meta_url="$post_url"
            fi
            meta_live_tag="$post_live_tag"
            meta_detail="pre_pagination_state_changed: 分页前观测逐项状态 (apk=${pre_apk_st}, sha=${pre_sha_st}) 与分页/分页后状态 (paged: apk=${paged_apk_st}, sha=${paged_sha_st}; post: apk=${post_apk_st}, sha=${post_sha_st}) 不一致，存在摘要证据冲突，需人工核查"
          elif [[ ( "$post_apk_st" != "UNKNOWN" && "$post_apk_st" != "MISSING" && "$post_apk_st" != "$paged_apk_st" ) || \
                  ( "$post_sha_st" != "UNKNOWN" && "$post_sha_st" != "MISSING" && "$post_sha_st" != "$paged_sha_st" ) ]]; then
            meta_verdict="UNKNOWN"
            meta_apk_st="UNKNOWN"
            meta_sha_st="UNKNOWN"
            if [[ -n "$post_url" ]]; then
              meta_url="$post_url"
            fi
            meta_live_tag="$post_live_tag"
            meta_detail="post_pagination_state_changed: 分页资产逐项状态 (verdict=${paged_verdict}, apk=${paged_apk_st}, sha=${paged_sha_st}) 与分页后复核截断观测状态 (verdict=${post_verdict}, apk=${post_apk_st}, sha=${post_sha_st}) 不一致，远端资产可能发生并发变更，需人工核查"
          else
            meta_verdict="$paged_verdict"
            meta_apk_st="$paged_apk_st"
            meta_sha_st="$paged_sha_st"
            if [[ -n "$post_url" ]]; then
              meta_url="$post_url"
            fi
            meta_live_tag="$post_live_tag"
            meta_detail="$paged_detail"
          fi
          ;;
        PUBLIC_INCOMPLETE|PUBLIC_INTACT|NEED_DOWNLOAD)
          if [[ "$paged_apk_st" == "SIZE_CONFLICT" || "$paged_sha_st" == "SIZE_CONFLICT" ]]; then
            meta_verdict="UNKNOWN"
            meta_apk_st="$paged_apk_st"
            meta_sha_st="$paged_sha_st"
            if [[ -n "$post_url" ]]; then
              meta_url="$post_url"
            fi
            meta_live_tag="$post_live_tag"
            meta_detail="$paged_detail"
          elif [[ ( "$pre_apk_st" != "UNKNOWN" && "$pre_apk_st" != "MISSING" && \
                  ( "$pre_apk_st" != "$paged_apk_st" || ( "$post_apk_st" != "UNKNOWN" && "$post_apk_st" != "MISSING" && "$pre_apk_st" != "$post_apk_st" ) ) ) || \
                ( "$pre_sha_st" != "UNKNOWN" && "$pre_sha_st" != "MISSING" && \
                  ( "$pre_sha_st" != "$paged_sha_st" || ( "$post_sha_st" != "UNKNOWN" && "$post_sha_st" != "MISSING" && "$pre_sha_st" != "$post_sha_st" ) ) ) ]]; then
            meta_verdict="UNKNOWN"
            meta_apk_st="UNKNOWN"
            meta_sha_st="UNKNOWN"
            if [[ -n "$post_url" ]]; then
              meta_url="$post_url"
            fi
            meta_live_tag="$post_live_tag"
            meta_detail="pre_pagination_state_changed: 分页前观测逐项状态 (apk=${pre_apk_st}, sha=${pre_sha_st}) 与分页/分页后状态 (paged: apk=${paged_apk_st}, sha=${paged_sha_st}; post: apk=${post_apk_st}, sha=${post_sha_st}) 不一致，存在摘要证据冲突，需人工核查"
          elif [[ "$post_verdict" == "$paged_verdict" && "$post_apk_st" == "$paged_apk_st" && "$post_sha_st" == "$paged_sha_st" ]]; then
            meta_verdict="$paged_verdict"
            meta_apk_st="$paged_apk_st"
            meta_sha_st="$paged_sha_st"
            if [[ -n "$post_url" ]]; then
              meta_url="$post_url"
            fi
            meta_live_tag="$post_live_tag"
            meta_detail="$paged_detail"
          else
            meta_verdict="UNKNOWN"
            meta_apk_st="UNKNOWN"
            meta_sha_st="UNKNOWN"
            if [[ -n "$post_url" ]]; then
              meta_url="$post_url"
            fi
            meta_live_tag="$post_live_tag"
            meta_detail="post_pagination_state_changed: 分页资产逐项状态 (verdict=${paged_verdict}, apk=${paged_apk_st}, sha=${paged_sha_st}) 与分页后复核逐项状态 (verdict=${post_verdict}, apk=${post_apk_st}, sha=${post_sha_st}) 不一致，远端资产可能发生并发变更，需人工核查"
          fi
          ;;
        *)
          meta_verdict="UNKNOWN"
          meta_apk_st="UNKNOWN"
          meta_sha_st="UNKNOWN"
          meta_url="$post_url"
          meta_live_tag="$post_live_tag"
          meta_detail="post_pagination_identity_drift: 分页资产核查后复核返回未知状态 (${post_verdict:-empty})"
          ;;
      esac
    fi
    return 0
  }

  recheck_live_metadata_after_content_mismatch() {
    local mismatched_which="$1"
    local mismatch_detail="$2"

    fetch_and_evaluate_live_release_metadata "false" "false" "false"
    LIVE_RELEASE_URL="$meta_url"
    LIVE_RELEASE_TAG_NAME="$meta_live_tag"

    case "$meta_verdict" in
      UNKNOWN)
        LIVE_RELEASE_ASSET_STATE="UNKNOWN"
        LIVE_RELEASE_DETAIL="下载复核内容不匹配后重查实时元数据未确认同标签公开状态：${meta_detail}（原下载复核：${mismatch_detail}）"
        return 0
        ;;
      ALREADY_DRAFT)
        LIVE_RELEASE_ASSET_STATE="ALREADY_DRAFT"
        LIVE_RELEASE_DETAIL="$meta_detail"
        return 0
        ;;
      PUBLIC_INTACT)
        LIVE_RELEASE_ASSET_STATE="UNKNOWN"
        LIVE_RELEASE_DETAIL="contradictory_evidence: 首次按资产 ID 下载实算 SHA-256 不匹配，但后续元数据声称摘要一致，证据冲突，需人工核查（原下载复核：${mismatch_detail}）"
        return 0
        ;;
      PUBLIC_INCOMPLETE)
        LIVE_RELEASE_ASSET_STATE="PUBLIC_INCOMPLETE"
        LIVE_RELEASE_DETAIL="下载复核内容不匹配且实时元数据确认公开资产不完整：${meta_detail}（原下载复核：${mismatch_detail}）"
        return 0
        ;;
      NEED_DOWNLOAD)
        local target_st=""
        if [[ "$mismatched_which" == "apk" ]]; then
          target_st="$meta_apk_st"
        else
          target_st="$meta_sha_st"
        fi
        if [[ "$target_st" == "NEED_DOWNLOAD" ]]; then
          LIVE_RELEASE_ASSET_STATE="PUBLIC_INCOMPLETE"
          LIVE_RELEASE_DETAIL="${mismatch_detail}（下载后已重查实时 Release 身份、标签与绑定资产 ID 仍一致）"
        else
          LIVE_RELEASE_ASSET_STATE="UNKNOWN"
          LIVE_RELEASE_DETAIL="contradictory_evidence: 下载复核内容不匹配后实时元数据状态冲突（${mismatched_which}=${target_st}, apk=${meta_apk_st}, sha=${meta_sha_st}；原下载复核：${mismatch_detail}）"
        fi
        return 0
        ;;
      *)
        LIVE_RELEASE_ASSET_STATE="UNKNOWN"
        LIVE_RELEASE_DETAIL="下载复核内容不匹配后重查实时元数据返回未知状态 (${meta_verdict:-empty})（原下载复核：${mismatch_detail}）"
        return 0
        ;;
    esac
  }

  local attempt=0
  local dl_rounds=0
  while [[ "$attempt" -lt 3 ]]; do
    attempt=$((attempt + 1))

    local use_prefetched="false"
    if [[ "$attempt" -eq 1 && -n "$prefetched_release_json" ]]; then
      use_prefetched="true"
    fi

    fetch_and_evaluate_live_release_metadata "$use_prefetched" "$apk_dl_ok" "$sha_dl_ok"
    LIVE_RELEASE_URL="$meta_url"
    LIVE_RELEASE_TAG_NAME="$meta_live_tag"
    LIVE_RELEASE_DETAIL="$meta_detail"

    case "$meta_verdict" in
      ALREADY_DRAFT|PUBLIC_INTACT|PUBLIC_INCOMPLETE|UNKNOWN)
        LIVE_RELEASE_ASSET_STATE="$meta_verdict"
        return 0
        ;;
      NEED_DOWNLOAD)
        local need_apk_dl="false"
        local need_sha_dl="false"
        if [[ "$meta_apk_st" == "NEED_DOWNLOAD" && "$apk_dl_ok" != "true" ]]; then
          need_apk_dl="true"
        fi
        if [[ "$meta_sha_st" == "NEED_DOWNLOAD" && "$sha_dl_ok" != "true" ]]; then
          need_sha_dl="true"
        fi
        if [[ "$dl_rounds" -ge 2 || ( "$need_apk_dl" != "true" && "$need_sha_dl" != "true" ) ]]; then
          LIVE_RELEASE_ASSET_STATE="UNKNOWN"
          LIVE_RELEASE_DETAIL="下载复核后仍无法确认资产摘要状态"
          return 0
        fi
        dl_rounds=$((dl_rounds + 1))
        local any_read_failed="false"
        local read_failed_details=""
        if [[ "$need_apk_dl" == "true" ]]; then
          verify_live_asset_download_by_id "$v_host" "$v_owner_repo" "$v_apk_name" "$v_apk_db_id" "$v_apk_size" "$v_apk_sha256"
          case "$LIVE_ASSET_DOWNLOAD_VERDICT" in
            VERIFIED)
              apk_dl_ok="true"
              ;;
            CONTENT_MISMATCH)
              recheck_live_metadata_after_content_mismatch "apk" "$LIVE_ASSET_DOWNLOAD_DETAIL"
              return 0
              ;;
            *)
              any_read_failed="true"
              read_failed_details="$LIVE_ASSET_DOWNLOAD_DETAIL"
              ;;
          esac
        fi
        if [[ "$need_sha_dl" == "true" ]]; then
          verify_live_asset_download_by_id "$v_host" "$v_owner_repo" "$v_sha_name" "$v_sha_db_id" "$v_sha_size" "$v_sha_sha256"
          case "$LIVE_ASSET_DOWNLOAD_VERDICT" in
            VERIFIED)
              sha_dl_ok="true"
              ;;
            CONTENT_MISMATCH)
              recheck_live_metadata_after_content_mismatch "sha" "$LIVE_ASSET_DOWNLOAD_DETAIL"
              return 0
              ;;
            *)
              any_read_failed="true"
              if [[ -n "$read_failed_details" ]]; then
                read_failed_details="${read_failed_details}; ${LIVE_ASSET_DOWNLOAD_DETAIL}"
              else
                read_failed_details="$LIVE_ASSET_DOWNLOAD_DETAIL"
              fi
              ;;
          esac
        fi

        if [[ "$any_read_failed" == "true" ]]; then
          # Binary download failed (including HTTP 404 or empty read). Re-query fresh Release
          # metadata once: ONLY if fresh non-truncated metadata positively proves asset absence
          # or id/node_id/digest mismatch may we classify as PUBLIC_INCOMPLETE. If the asset ID
          # is STILL listed in metadata (or re-query fails), classify strictly as UNKNOWN!
          fetch_and_evaluate_live_release_metadata "false" "$apk_dl_ok" "$sha_dl_ok"
          LIVE_RELEASE_URL="$meta_url"
          LIVE_RELEASE_TAG_NAME="$meta_live_tag"
          case "$meta_verdict" in
            PUBLIC_INCOMPLETE)
              LIVE_RELEASE_ASSET_STATE="PUBLIC_INCOMPLETE"
              LIVE_RELEASE_DETAIL="二进制下载复核失败后经实时元数据确认资产缺失或不匹配：${meta_detail}（原下载异常：${read_failed_details}）"
              return 0
              ;;
            ALREADY_DRAFT)
              LIVE_RELEASE_ASSET_STATE="ALREADY_DRAFT"
              LIVE_RELEASE_DETAIL="$meta_detail"
              return 0
              ;;
            PUBLIC_INTACT)
              LIVE_RELEASE_ASSET_STATE="UNKNOWN"
              LIVE_RELEASE_DETAIL="binary_read_failed: 首次按资产 ID 下载复核失败，后续元数据虽列出同 ID 并宣称摘要一致，但尚未重新验证二进制字节，需人工核查（原下载异常：${read_failed_details}）"
              return 0
              ;;
            NEED_DOWNLOAD)
              LIVE_RELEASE_ASSET_STATE="UNKNOWN"
              LIVE_RELEASE_DETAIL="binary_read_failed: asset still listed in metadata（${read_failed_details}）"
              return 0
              ;;
            *)
              LIVE_RELEASE_ASSET_STATE="UNKNOWN"
              LIVE_RELEASE_DETAIL="binary_read_failed: 实时元数据复核未能确认资产缺失（${meta_detail:-未知原因}；原下载异常：${read_failed_details}）"
              return 0
              ;;
          esac
        fi
        ;;
      *)
        LIVE_RELEASE_ASSET_STATE="UNKNOWN"
        LIVE_RELEASE_DETAIL="实时核查返回未知状态 (${meta_verdict:-empty})"
        return 0
        ;;
    esac
  done

  LIVE_RELEASE_ASSET_STATE="UNKNOWN"
  LIVE_RELEASE_DETAIL="实时资产核查未能得出确定结论"
  return 0
}

# Unified 100% read-only post-publish live same-identity state verifier and manual-check reporter.
# Always queries live GitHub REST state by bound (databaseId, nodeId) via
# `verify_live_published_release_assets_state` and prints an explicit status classification
# (`PUBLIC_INCOMPLETE` | `PUBLIC_INTACT` | `ALREADY_DRAFT` | `UNKNOWN`) plus exact manual
# inspection / remediation commands.
#
# CRITICAL INVARIANT:
# Because GitHub REST `PATCH /releases/{id}` has NO atomic asset-set precondition to coordinate
# with uncoordinated external writers (and `DELETE` has no `If-Draft`), this helper is strictly
# 100% read-only: ZERO automatic `PATCH {"draft":true}`, ZERO automatic `DELETE`. Callers must
# still exit non-zero.
report_post_publish_live_state_for_manual_check() {
  local r_host="$1"
  local r_owner_repo="$2"
  local r_rel_db_id="$3"
  local r_rel_node_id="$4"
  local r_tag_name="$5"
  local r_apk_name="$6"
  local r_apk_db_id="$7"
  local r_apk_node_id="$8"
  local r_apk_size="$9"
  local r_apk_sha256="${10}"
  local r_sha_name="${11}"
  local r_sha_db_id="${12}"
  local r_sha_node_id="${13}"
  local r_sha_size="${14}"
  local r_sha_sha256="${15}"
  local r_reason="${16}"

  echo "==> ${r_reason}：正在执行发布后只读实时同身份状态与资产核查 (releaseId=${r_rel_db_id}, nodeId=${r_rel_node_id})..." >&2

  verify_live_published_release_assets_state \
    "$r_host" "$r_owner_repo" \
    "$r_rel_db_id" "$r_rel_node_id" "$r_tag_name" \
    "$r_apk_name" "$r_apk_db_id" "$r_apk_node_id" "$r_apk_size" "$r_apk_sha256" \
    "$r_sha_name" "$r_sha_db_id" "$r_sha_node_id" "$r_sha_size" "$r_sha_sha256"

  local live_state="${LIVE_RELEASE_ASSET_STATE:-UNKNOWN}"
  local live_url="${LIVE_RELEASE_URL:-unknown}"
  local live_tag="${LIVE_RELEASE_TAG_NAME:-<missing>}"
  local live_detail="${LIVE_RELEASE_DETAIL:-未知原因}"

  case "$live_state" in
    PUBLIC_INCOMPLETE)
      echo "严重警告 [PUBLIC_INCOMPLETE]：实时同身份核查确认公开 Release（draft=false）资产不完整或校验不匹配（${live_detail}）！" >&2
      echo "  databaseId=${r_rel_db_id} | nodeId=${r_rel_node_id} | tagName=${live_tag} | draft=false | url=${live_url}" >&2
      echo "  expected assets: apk=${r_apk_name} (assetId=${r_apk_db_id}, nodeId=${r_apk_node_id}) | sha256=${r_sha_name} (assetId=${r_sha_db_id}, nodeId=${r_sha_node_id})" >&2
      echo "说明：GitHub REST PATCH /releases/{id} 不支持资产集合原子前置条件，无法与未协同的外部写入方排他协调；已禁用自动 PATCH {\"draft\":true} 撤回（亦绝不自动 DELETE），避免误将并发恢复完整的公开 Release 隐藏。" >&2
      echo "请立即人工核查并按需手动撤回为私有草稿：" >&2
      echo "  人工核查命令：gh api --hostname ${r_host} repos/${r_owner_repo}/releases/${r_rel_db_id}" >&2
      echo "  人工撤回草稿命令：gh api -X PATCH --hostname ${r_host} -H 'Accept: application/vnd.github+json' repos/${r_owner_repo}/releases/${r_rel_db_id} -F draft=true" >&2
      ;;
    PUBLIC_INTACT)
      echo "警告 [PUBLIC_INTACT]：实时同身份核查确认该已发布 Release（draft=false）的 APK 与 SHA-256 资产（ID、node_id、字节大小与 SHA-256 digest）均完整无误，保持公开状态（未发送 PATCH {\"draft\":true}，绝不执行 DELETE）：" >&2
      echo "  databaseId=${r_rel_db_id} | nodeId=${r_rel_node_id} | tagName=${live_tag} | draft=false | url=${live_url}" >&2
      echo "  apk=${r_apk_name} (assetId=${r_apk_db_id}, nodeId=${r_apk_node_id}) | sha256=${r_sha_name} (assetId=${r_sha_db_id}, nodeId=${r_sha_node_id})" >&2
      echo "由于发布响应或终态核查异常，脚本以非零状态退出，请人工复核确认发版结果（切勿盲目撤回或删除）：" >&2
      echo "  人工核查命令：gh api --hostname ${r_host} repos/${r_owner_repo}/releases/${r_rel_db_id}" >&2
      ;;
    ALREADY_DRAFT)
      if [[ "$LIVE_RELEASE_TAG_NAME" == "$r_tag_name" ]]; then
        echo "==> [ALREADY_DRAFT] 实时同身份核查确认远端 Release 当前仍为私有未发布草稿（draft=true，不对外公开可见），已保持只读未做任何远端修改（未发送 PATCH {\"draft\":true}，亦未执行自动 DELETE）：" >&2
        echo "  databaseId=${r_rel_db_id} | nodeId=${r_rel_node_id} | tagName=${live_tag} | draft=true | url=${live_url}" >&2
        echo "请人工核查草稿资产状态：" >&2
        echo "  人工核查命令：gh api --hostname ${r_host} repos/${r_owner_repo}/releases/${r_rel_db_id}" >&2
        echo "如需人工清理该未发布草稿，请在确认其仍为 draft=true 后手动执行：" >&2
        echo "  gh api -X DELETE --hostname ${r_host} repos/${r_owner_repo}/releases/${r_rel_db_id}" >&2
      else
        echo "严重警告 [UNKNOWN]：实时同身份核查发现草稿 Release 标签缺失或漂移（expectedTag=${r_tag_name}, liveTag=${live_tag}）；已保持只读未做任何远端修改（未发送 PATCH {\"draft\":true}，亦绝不自动 DELETE），请立即人工核查！" >&2
        echo "  databaseId=${r_rel_db_id} | nodeId=${r_rel_node_id} | expectedTag=${r_tag_name} | liveTag=${live_tag} | url=${live_url}" >&2
        echo "  人工核查命令：gh api --hostname ${r_host} repos/${r_owner_repo}/releases/${r_rel_db_id}" >&2
      fi
      ;;
    *)
      echo "严重警告 [UNKNOWN]：实时同身份核查未能得出确定的公开/资产完整性结论（${live_detail}）；已保持只读未做任何远端修改（未发送 PATCH {\"draft\":true}，亦绝不自动 DELETE），请立即人工核查！" >&2
      echo "  databaseId=${r_rel_db_id} | nodeId=${r_rel_node_id} | expectedTag=${r_tag_name} | liveTag=${live_tag} | url=${live_url}" >&2
      echo "  人工核查命令：gh api --hostname ${r_host} repos/${r_owner_repo}/releases/${r_rel_db_id}" >&2
      ;;
  esac
  return 0
}

url_encode_query_value() {
  local raw="$1"
  if command -v python3 >/dev/null 2>&1; then
    python3 -c 'import sys, urllib.parse; print(urllib.parse.quote(sys.argv[1], safe="-_.~"))' "$raw"
  elif command -v jq >/dev/null 2>&1; then
    jq -rn --arg v "$raw" '$v|@uri'
  else
    printf '%s\n' "$raw"
  fi
}

resolve_and_validate_upload_base_url() {
  local raw_upload_url="$1"
  local target_host="$2"
  local target_owner_repo="$3"
  local release_db_id="$4"

  local target_host_lc target_repo_lc
  target_host_lc="$(printf '%s' "$target_host" | tr '[:upper:]' '[:lower:]')"
  target_repo_lc="$(printf '%s' "$target_owner_repo" | tr '[:upper:]' '[:lower:]')"

  if [[ -n "$raw_upload_url" ]]; then
    local base="${raw_upload_url%%\{*}"
    base="${base%%\?*}"
    local re_upload='^https://([^/]+)(/api/uploads)?/repos/([^/]+/[^/]+)/releases/([0-9]+)/assets$'
    if [[ ! "$base" =~ $re_upload ]]; then
      echo "错误：Release uploadUrl 格式异常 (${raw_upload_url})，无法安全绑定至 Release ID ${release_db_id}！" >&2
      return 1
    fi
    local url_host_lc url_repo_lc url_rel_id
    url_host_lc="$(printf '%s' "${BASH_REMATCH[1]}" | tr '[:upper:]' '[:lower:]')"
    url_repo_lc="$(printf '%s' "${BASH_REMATCH[3]}" | tr '[:upper:]' '[:lower:]')"
    url_rel_id="${BASH_REMATCH[4]}"
    if [[ "$url_host_lc" != "uploads.${target_host_lc}" && "$url_host_lc" != "$target_host_lc" ]]; then
      echo "错误：Release uploadUrl 主机 (${url_host_lc}) 与目标主机 (${target_host_lc}) 不一致！" >&2
      return 1
    fi
    if [[ "$url_repo_lc" != "$target_repo_lc" ]]; then
      echo "错误：Release uploadUrl 仓库 (${BASH_REMATCH[3]}) 与目标仓库 (${target_owner_repo}) 不一致！" >&2
      return 1
    fi
    if [[ "$url_rel_id" != "$release_db_id" ]]; then
      echo "错误：Release uploadUrl 中的 Release ID (${url_rel_id}) 与目标 Release ID (${release_db_id}) 不一致！" >&2
      return 1
    fi
    printf '%s\n' "$base"
    return 0
  fi

  printf 'https://uploads.%s/repos/%s/releases/%s/assets\n' "$target_host_lc" "$target_owner_repo" "$release_db_id"
  return 0
}

validate_release_api_url_if_present() {
  local raw_api_url="$1"
  local target_host="$2"
  local target_owner_repo="$3"
  local release_db_id="$4"

  [[ -z "$raw_api_url" ]] && return 0

  local target_host_lc target_repo_lc
  target_host_lc="$(printf '%s' "$target_host" | tr '[:upper:]' '[:lower:]')"
  target_repo_lc="$(printf '%s' "$target_owner_repo" | tr '[:upper:]' '[:lower:]')"

  local re_api='^https://([^/]+)(/api/v3)?/repos/([^/]+/[^/]+)/releases/([0-9]+)$'
  if [[ ! "$raw_api_url" =~ $re_api ]]; then
    echo "错误：Release apiUrl 格式异常 (${raw_api_url})，无法验证 Release ID ${release_db_id}！" >&2
    return 1
  fi
  local url_host_lc url_repo_lc url_rel_id
  url_host_lc="$(printf '%s' "${BASH_REMATCH[1]}" | tr '[:upper:]' '[:lower:]')"
  url_repo_lc="$(printf '%s' "${BASH_REMATCH[3]}" | tr '[:upper:]' '[:lower:]')"
  url_rel_id="${BASH_REMATCH[4]}"
  if [[ "$url_host_lc" != "api.${target_host_lc}" && "$url_host_lc" != "$target_host_lc" ]]; then
    echo "错误：Release apiUrl 主机 (${url_host_lc}) 与目标主机 (${target_host_lc}) 不一致！" >&2
    return 1
  fi
  if [[ "$url_repo_lc" != "$target_repo_lc" ]]; then
    echo "错误：Release apiUrl 仓库 (${BASH_REMATCH[3]}) 与目标仓库 (${target_owner_repo}) 不一致！" >&2
    return 1
  fi
  if [[ "$url_rel_id" != "$release_db_id" ]]; then
    echo "错误：Release apiUrl 中的 Release ID (${url_rel_id}) 与目标 Release ID (${release_db_id}) 不一致！" >&2
    return 1
  fi
  return 0
}

release_json_has_asset() {
  local json="$1"
  local asset_name="$2"
  parse_release_json "hasAsset" "$json" "$asset_name"
}

# Walks annotated tag objects starting from `start_oid` up to MAX_TAG_PEEL_DEPTH=5 hops,
# verifying the final object is a `commit` matching `expected_commit` (case-insensitive 40-hex).
# Outputs the peeled commit OID on stdout when valid.
verify_tag_object_peel_depth() {
  local stage="$1"
  local label="$2"
  local start_oid="$3"
  local expected_commit="$4"
  local max_tag_peel_depth=5

  if [[ ! "$start_oid" =~ ^[0-9a-fA-F]{40}$ ]]; then
    echo "错误（${stage}）：${label}对象哈希无效 (${start_oid:-missing})，已中止发布！" >&2
    return 1
  fi

  local cur_obj="$start_oid"
  local tag_depth=0
  local tag_type=""
  local next_obj=""
  while true; do
    if ! tag_type="$(git cat-file -t "$cur_obj" 2>/dev/null)"; then
      echo "错误（${stage}）：无法读取${label}对象类型 (${cur_obj})，已中止发布！" >&2
      return 1
    fi
    if [[ "$tag_type" == "commit" ]]; then
      break
    fi
    if [[ "$tag_type" != "tag" ]]; then
      echo "错误（${stage}）：${label}指向非提交对象（类型=${tag_type}, oid=${cur_obj}），已中止发布！" >&2
      return 1
    fi
    tag_depth=$((tag_depth + 1))
    if [[ "$tag_depth" -gt "$max_tag_peel_depth" ]]; then
      echo "错误（${stage}）：${label}嵌套层数超出支持上限（最大 ${max_tag_peel_depth} 层附注标签），已中止发布！" >&2
      return 1
    fi
    next_obj="$(git cat-file tag "$cur_obj" 2>/dev/null | awk '$1 == "object" { print $2; exit }')"
    if [[ ! "$next_obj" =~ ^[0-9a-fA-F]{40}$ ]]; then
      echo "错误（${stage}）：无法剥离${label}（第 ${tag_depth} 层, oid=${cur_obj}）的目标对象，已中止发布！" >&2
      return 1
    fi
    cur_obj="$next_obj"
  done

  local cur_lc exp_lc
  cur_lc="$(printf '%s' "$cur_obj" | tr '[:upper:]' '[:lower:]')"
  exp_lc="$(printf '%s' "$expected_commit" | tr '[:upper:]' '[:lower:]')"
  if [[ "$cur_lc" != "$exp_lc" ]]; then
    echo "错误（${stage}）：${label}指向提交 ${cur_obj}，与构建锁定提交 (${expected_commit}) 不一致！" >&2
    echo "为防止将当前提交的 APK 覆盖到旧版本标签，已中止发布。" >&2
    echo "如需发布新版本，请递增版本号标签；如需重传旧版本资产，请先 checkout 到对应标签并显式传入 --replace-assets。" >&2
    return 1
  fi

  printf '%s\n' "$cur_obj"
  return 0
}

# Re-verifies pinned origin fetch/push URLs, clean working tree, HEAD == BUILD_COMMIT,
# local tag (peel depth <= 5), and live remote origin tag (matching outer OID or fetched
# into FETCH_HEAD and verified peel depth <= 5 without mutating local refs).
# Populates VERIFIED_LOCAL_TAG_EXISTS, VERIFIED_LOCAL_TAG_COMMIT, VERIFIED_LOCAL_TAG_OUTER_OID,
# VERIFIED_REMOTE_TAG_EXISTS, VERIFIED_REMOTE_TAG_COMMIT, and VERIFIED_REMOTE_TAG_OUTER_OID.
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
  VERIFIED_LOCAL_TAG_OUTER_OID=""
  local local_tag_outer_oid=""
  if local_tag_outer_oid="$(git rev-parse -q --verify "refs/tags/${tag_name}" 2>/dev/null)"; then
    VERIFIED_LOCAL_TAG_EXISTS=true
    VERIFIED_LOCAL_TAG_OUTER_OID="$local_tag_outer_oid"
    if ! VERIFIED_LOCAL_TAG_COMMIT="$(verify_tag_object_peel_depth "$stage" "本地标签 ${tag_name} " "$local_tag_outer_oid" "$expected_commit")"; then
      exit 1
    fi
  fi

  VERIFIED_REMOTE_TAG_EXISTS=false
  VERIFIED_REMOTE_TAG_COMMIT=""
  VERIFIED_REMOTE_TAG_OUTER_OID=""
  local remote_tag_lines
  if ! remote_tag_lines="$(git ls-remote --tags origin "refs/tags/${tag_name}" "refs/tags/${tag_name}^{}" 2>&1)"; then
    echo "错误（${stage}）：查询远端 origin 标签 ${tag_name} 失败：${remote_tag_lines}" >&2
    exit 1
  fi
  if [[ -n "$remote_tag_lines" ]]; then
    VERIFIED_REMOTE_TAG_EXISTS=true
    local remote_tag_outer_oid=""
    remote_tag_outer_oid="$(printf '%s\n' "$remote_tag_lines" | awk -v tag="refs/tags/${tag_name}" '
      $2 == tag { print $1; exit }
    ')"
    VERIFIED_REMOTE_TAG_COMMIT="$(printf '%s\n' "$remote_tag_lines" | awk -v tag="refs/tags/${tag_name}" '
      $2 == tag "^{}" { peeled = $1 }
      $2 == tag { direct = $1 }
      END { print (peeled != "" ? peeled : direct) }
    ')"
    if [[ ! "$remote_tag_outer_oid" =~ ^[0-9a-fA-F]{40}$ ]]; then
      echo "错误（${stage}）：无法解析远端 origin 标签 ${tag_name} 的外层对象哈希 (${remote_tag_outer_oid:-missing})，已中止发布！" >&2
      exit 1
    fi
    VERIFIED_REMOTE_TAG_OUTER_OID="$remote_tag_outer_oid"
    if [[ -z "$VERIFIED_REMOTE_TAG_COMMIT" ]]; then
      echo "错误（${stage}）：无法解析远端 origin 标签 ${tag_name} 指向的提交哈希。" >&2
      exit 1
    fi
    local remote_commit_lc expected_commit_lc
    remote_commit_lc="$(printf '%s' "$VERIFIED_REMOTE_TAG_COMMIT" | tr '[:upper:]' '[:lower:]')"
    expected_commit_lc="$(printf '%s' "$expected_commit" | tr '[:upper:]' '[:lower:]')"
    if [[ "$remote_commit_lc" != "$expected_commit_lc" ]]; then
      echo "错误（${stage}）：远端 origin 标签 ${tag_name} 指向提交 ${VERIFIED_REMOTE_TAG_COMMIT}，与构建锁定提交 (${expected_commit}) 不一致！" >&2
      echo "为防止将当前提交的 APK 覆盖到旧版本标签，已中止发布。" >&2
      echo "如需发布新版本，请递增版本号标签；如需重传旧版本资产，请先 checkout 到 ${tag_name} 并显式传入 --replace-assets。" >&2
      exit 1
    fi

    if [[ "$VERIFIED_LOCAL_TAG_EXISTS" == "true" ]]; then
      local local_commit_lc local_outer_lc remote_outer_lc
      local_commit_lc="$(printf '%s' "$VERIFIED_LOCAL_TAG_COMMIT" | tr '[:upper:]' '[:lower:]')"
      if [[ "$local_commit_lc" != "$remote_commit_lc" ]]; then
        echo "错误（${stage}）：本地标签 ${tag_name} (${VERIFIED_LOCAL_TAG_COMMIT}) 与远端标签 (${VERIFIED_REMOTE_TAG_COMMIT}) 不一致，已中止发布。" >&2
        exit 1
      fi
      local_outer_lc="$(printf '%s' "$local_tag_outer_oid" | tr '[:upper:]' '[:lower:]')"
      remote_outer_lc="$(printf '%s' "$remote_tag_outer_oid" | tr '[:upper:]' '[:lower:]')"
      if [[ "$remote_outer_lc" != "$local_outer_lc" ]]; then
        echo "错误（${stage}）：远端标签 ${tag_name} 外层对象 (${remote_tag_outer_oid}) 与已验证的本地标签对象 (${local_tag_outer_oid}) 不一致（可能存在不同标签对象或超限嵌套附注标签），已中止发布！" >&2
        exit 1
      fi
    else
      # 仅远端存在标签、本地缺失时：使用 --refmap="" 禁用所有 remote.origin.fetch 映射，
      # 只将远端标签对象抓取至 FETCH_HEAD（绝不写入任何本地 refs/tags），
      # 立即核查 FETCH_HEAD 与远端外层 OID 一致且附注标签嵌套层数 <= 5，防止 >5 层远端标签在修改远端后才失败！
      local fetch_tag_out=""
      if ! fetch_tag_out="$(git fetch --no-tags --refmap="" origin "refs/tags/${tag_name}" 2>&1)"; then
        echo "错误（${stage}）：拉取远端标签对象 ${tag_name} 以校验嵌套层数失败：${fetch_tag_out}" >&2
        exit 1
      fi
      local fetched_outer_oid=""
      if ! fetched_outer_oid="$(git rev-parse -q --verify FETCH_HEAD 2>/dev/null)"; then
        echo "错误（${stage}）：无法读取远端标签 ${tag_name} 的 FETCH_HEAD 对象，已中止发布！" >&2
        exit 1
      fi
      local fetched_outer_lc remote_outer_lc
      fetched_outer_lc="$(printf '%s' "$fetched_outer_oid" | tr '[:upper:]' '[:lower:]')"
      remote_outer_lc="$(printf '%s' "$remote_tag_outer_oid" | tr '[:upper:]' '[:lower:]')"
      if [[ "$fetched_outer_lc" != "$remote_outer_lc" ]]; then
        echo "错误（${stage}）：拉取到的远端标签 ${tag_name} FETCH_HEAD (${fetched_outer_oid}) 与 ls-remote 外层对象 (${remote_tag_outer_oid}) 不一致（可能发生并发改写），已中止发布！" >&2
        exit 1
      fi
      if ! VERIFIED_REMOTE_TAG_COMMIT="$(verify_tag_object_peel_depth "$stage" "远端标签 ${tag_name} " "$fetched_outer_oid" "$expected_commit")"; then
        exit 1
      fi
    fi
  fi

  if [[ "$require_tags_exist" == "true" ]]; then
    if [[ "$VERIFIED_LOCAL_TAG_EXISTS" != "true" || "$VERIFIED_LOCAL_TAG_COMMIT" != "$expected_commit" || "$VERIFIED_REMOTE_TAG_EXISTS" != "true" || "$VERIFIED_REMOTE_TAG_COMMIT" != "$expected_commit" ]]; then
      echo "错误（${stage}）：本地与远端标签 ${tag_name} 必须均存在且指向构建锁定提交 (${expected_commit})。" >&2
      exit 1
    fi
  fi

  if [[ -n "${LOCKED_TAG_OUTER_OID:-}" ]]; then
    local locked_outer_lc
    locked_outer_lc="$(printf '%s' "$LOCKED_TAG_OUTER_OID" | tr '[:upper:]' '[:lower:]')"
    if [[ "$VERIFIED_LOCAL_TAG_EXISTS" == "true" ]]; then
      local local_locked_check_lc
      local_locked_check_lc="$(printf '%s' "$VERIFIED_LOCAL_TAG_OUTER_OID" | tr '[:upper:]' '[:lower:]')"
      if [[ "$local_locked_check_lc" != "$locked_outer_lc" ]]; then
        echo "错误（${stage}）：本地标签 ${tag_name} 外层对象 (${VERIFIED_LOCAL_TAG_OUTER_OID}) 已偏离锁定标签对象 (${LOCKED_TAG_OUTER_OID})，已中止发布！" >&2
        exit 1
      fi
    fi
    if [[ "$VERIFIED_REMOTE_TAG_EXISTS" == "true" ]]; then
      local remote_locked_check_lc
      remote_locked_check_lc="$(printf '%s' "$VERIFIED_REMOTE_TAG_OUTER_OID" | tr '[:upper:]' '[:lower:]')"
      if [[ "$remote_locked_check_lc" != "$locked_outer_lc" ]]; then
        echo "错误（${stage}）：远端标签 ${tag_name} 外层对象 (${VERIFIED_REMOTE_TAG_OUTER_OID}) 已偏离锁定标签对象 (${LOCKED_TAG_OUTER_OID})，已中止发布！" >&2
        exit 1
      fi
    fi
  fi
}

# Queries GitHub Release state and verifies targetCommitish (when a 40-char SHA), isDraft, & --replace-assets policy.
# Populates RELEASE_EXISTS and GH_VIEW_OUTPUT.
inspect_github_release() {
  local stage="$1"
  local tag_name="$2"
  local expected_commit="$3"

  RELEASE_EXISTS=false
  GH_VIEW_OUTPUT=""
  if GH_VIEW_OUTPUT="$(run_gh release view "$tag_name" --json id,databaseId,tagName,targetCommitish,assets,apiUrl,uploadUrl,isDraft,isPrerelease ${GH_REPO_ARGS[@]+"${GH_REPO_ARGS[@]}"} 2>&1)"; then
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
    local target_commitish is_draft
    if ! target_commitish="$(parse_release_json "targetCommitish" "$GH_VIEW_OUTPUT")"; then
      echo "错误（${stage}）：解析 GitHub Release ${tag_name} 元数据 JSON 失败，已中止发布！" >&2
      exit 1
    fi
    is_draft="$(parse_release_json "isDraft" "$GH_VIEW_OUTPUT" 2>/dev/null || echo "unknown")"
    if [[ "$FLAVOR" == tv ]] && [[ "$(parse_release_json isPrerelease "$GH_VIEW_OUTPUT")" != true ]]; then
      echo "错误（${stage}）：仅允许替换明确标记为预发布的电视版本，已中止发布！" >&2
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
      echo "错误（${stage}）：GitHub Release ${tag_name} 已存在（isDraft=${is_draft}），默认禁止覆盖已有发布资产（--clobber）！" >&2
      echo "恢复指引：" >&2
      echo "  1) 若要发布新版本，请递增版本号标签，例如：./scripts/local-ci.sh release vX.Y.Z" >&2
      echo "  2) 若已确认当前 HEAD (${expected_commit}) 与 ${tag_name} 标签一致且确需替换该已发布 Release 的资产，请显式追加 --replace-assets" >&2
      exit 1
    fi
    if [[ "$is_draft" != "false" ]]; then
      echo "错误（${stage}）：GitHub Release ${tag_name} 为草稿或草稿状态未知（isDraft=${is_draft}），禁止按已发布 Release 替换资产！" >&2
      exit 1
    fi
    if [[ "$VERIFIED_LOCAL_TAG_EXISTS" != "true" || "$VERIFIED_LOCAL_TAG_COMMIT" != "$expected_commit" || "$VERIFIED_REMOTE_TAG_EXISTS" != "true" || "$VERIFIED_REMOTE_TAG_COMMIT" != "$expected_commit" ]]; then
      echo "错误（${stage}）：即使指定了 --replace-assets，也必须确保本地与远端标签 ${tag_name} 均存在且指向当前 HEAD (${expected_commit})。" >&2
      exit 1
    fi
  fi
}

resolve_release_publish_lock_path() {
  local tag_name="$1"
  local safe_tag="${tag_name//\//_}"

  if [[ -n "${PURESTREAM_RELEASE_LOCK_DIR:-}" ]]; then
    local lock_parent="${PURESTREAM_RELEASE_LOCK_DIR%/}"
    [[ -z "$lock_parent" ]] && lock_parent="/"
    if ! mkdir -p "$lock_parent" 2>/dev/null; then
      echo "错误：无法创建发布互斥锁目录 (${lock_parent})，请检查 PURESTREAM_RELEASE_LOCK_DIR 权限！" >&2
      return 1
    fi
    local lock_parent_abs=""
    if ! lock_parent_abs="$(cd "$lock_parent" 2>/dev/null && pwd -P)"; then
      echo "错误：无法解析发布互斥锁目录绝对路径 (${lock_parent})！" >&2
      return 1
    fi
    printf '%s/%s.lock\n' "$lock_parent_abs" "$safe_tag"
    return 0
  fi

  local origin_url="${PINNED_ORIGIN_PUSH_URL:-${PINNED_ORIGIN_FETCH_URL:-}}"
  if [[ -z "$origin_url" ]]; then
    origin_url="$(git remote get-url --push origin 2>/dev/null || git remote get-url origin 2>/dev/null || true)"
  fi
  local candidate_dir=""
  if [[ "$origin_url" == file://* ]]; then
    candidate_dir="${origin_url#file://}"
  elif [[ -n "$origin_url" && ! "$origin_url" =~ ^[a-zA-Z][a-zA-Z0-9+.-]*:// && "$origin_url" != *:* ]]; then
    candidate_dir="$origin_url"
  fi
  if [[ -n "$candidate_dir" && -d "$candidate_dir" ]]; then
    local origin_abs_dir=""
    if origin_abs_dir="$(cd "$candidate_dir" 2>/dev/null && pwd -P)"; then
      if [[ -d "${origin_abs_dir}/.git" ]]; then
        printf '%s/.git/.purestream-release-lock-%s\n' "$origin_abs_dir" "$safe_tag"
      else
        printf '%s/.purestream-release-lock-%s\n' "$origin_abs_dir" "$safe_tag"
      fi
      return 0
    fi
  fi

  # Remote HTTPS/SSH origin: derive a cross-clone canonical repo identity so independent clones
  # targeting the same remote repository (including HTTPS vs SSH / case differences / different
  # TMPDIR or HOME values) share ONE OS-stable, environment-independent, user-private exclusive
  # lock directory under /tmp/purestream-release-locks-<uid> (falling back to /var/tmp only if
  # /tmp itself is unavailable or unwritable; NEVER reading TMPDIR, HOME, or XDG_RUNTIME_DIR).
  local canonical_repo=""
  if [[ -n "${PINNED_GH_HOST:-}" && -n "${PINNED_GH_OWNER_REPO:-}" ]]; then
    canonical_repo="$(printf '%s/%s' "$PINNED_GH_HOST" "$PINNED_GH_OWNER_REPO" | tr '[:upper:]' '[:lower:]')"
  elif [[ -n "$origin_url" ]]; then
    local parsed_origin=""
    if parsed_origin="$(parse_remote_host_and_repo "$origin_url" 2>/dev/null)"; then
      local parsed_host="" parsed_slug=""
      IFS='|' read -r parsed_host parsed_slug <<<"$parsed_origin"
      if [[ -n "$parsed_host" && -n "$parsed_slug" ]]; then
        canonical_repo="$(printf '%s/%s' "$parsed_host" "$parsed_slug" | tr '[:upper:]' '[:lower:]')"
      fi
    fi
    if [[ -z "$canonical_repo" ]]; then
      canonical_repo="$(printf '%s' "$origin_url" | tr '[:upper:]' '[:lower:]')"
      while [[ "$canonical_repo" == */ ]]; do
        canonical_repo="${canonical_repo%/}"
      done
      canonical_repo="${canonical_repo%.git}"
      while [[ "$canonical_repo" == */ ]]; do
        canonical_repo="${canonical_repo%/}"
      done
    fi
  fi

  if [[ -n "$canonical_repo" ]]; then
    local uid_str=""
    uid_str="$(id -u 2>/dev/null || echo "0")"
    local lock_base_dir=""
    if [[ -d "/tmp" && -w "/tmp" ]]; then
      lock_base_dir="/tmp/purestream-release-locks-${uid_str}"
    elif [[ -d "/var/tmp" && -w "/var/tmp" ]]; then
      lock_base_dir="/var/tmp/purestream-release-locks-${uid_str}"
    else
      echo "错误：系统临时目录 /tmp 与 /var/tmp 均不可用或不可写，无法创建跨克隆发布互斥锁目录！" >&2
      return 1
    fi
    if [[ -L "$lock_base_dir" ]]; then
      echo "错误：发布互斥锁目录不能为符号链接 (${lock_base_dir})！" >&2
      return 1
    fi
    if ! mkdir -m 700 -p "$lock_base_dir" 2>/dev/null; then
      if [[ "$lock_base_dir" == "/tmp/"* && ! -e "$lock_base_dir" && -d "/var/tmp" && -w "/var/tmp" ]]; then
        lock_base_dir="/var/tmp/purestream-release-locks-${uid_str}"
        if [[ -L "$lock_base_dir" ]]; then
          echo "错误：发布互斥锁目录不能为符号链接 (${lock_base_dir})！" >&2
          return 1
        fi
        if ! mkdir -m 700 -p "$lock_base_dir" 2>/dev/null; then
          echo "错误：无法创建跨克隆发布互斥锁目录 (${lock_base_dir})！" >&2
          return 1
        fi
      else
        echo "错误：无法创建跨克隆发布互斥锁目录 (${lock_base_dir})！" >&2
        return 1
      fi
    fi
    if [[ ! -d "$lock_base_dir" || -L "$lock_base_dir" || ! -O "$lock_base_dir" ]]; then
      echo "错误：跨克隆发布互斥锁目录 (${lock_base_dir}) 非当前用户拥有或类型无效！" >&2
      return 1
    fi
    chmod 700 "$lock_base_dir" 2>/dev/null || true
    local lock_base_abs=""
    if ! lock_base_abs="$(cd "$lock_base_dir" 2>/dev/null && pwd -P)"; then
      echo "错误：无法解析跨克隆发布互斥锁目录绝对路径 (${lock_base_dir})！" >&2
      return 1
    fi
    local lock_hash=""
    if ! lock_hash="$(compute_sha256_string_hex "${canonical_repo}|${tag_name}")" || [[ ! "$lock_hash" =~ ^[0-9a-f]{64}$ ]]; then
      echo "错误：无法计算跨克隆发布互斥锁哈希 (${canonical_repo}|${tag_name})！" >&2
      return 1
    fi
    local safe_repo safe_tag_part
    safe_repo="$(printf '%s' "$canonical_repo" | tr -cs 'a-zA-Z0-9._-' '_' | sed 's/^_//; s/_$//')"
    safe_tag_part="$(printf '%s' "$safe_tag" | tr -cs 'a-zA-Z0-9._-' '_' | sed 's/^_//; s/_$//')"
    [[ -z "$safe_repo" ]] && safe_repo="repo"
    [[ -z "$safe_tag_part" ]] && safe_tag_part="tag"
    printf '%s/%s--%s--%s.lock\n' "$lock_base_abs" "${safe_repo:0:64}" "${safe_tag_part:0:48}" "${lock_hash:0:24}"
    return 0
  fi

  local common_dir=""
  common_dir="$(git rev-parse --git-common-dir 2>/dev/null || true)"
  if [[ -z "$common_dir" ]]; then
    echo "错误：无法确定 Git 公共目录以创建发布互斥锁！" >&2
    return 1
  fi
  local common_abs_dir=""
  if ! common_abs_dir="$(cd "$common_dir" 2>/dev/null && pwd -P)"; then
    echo "错误：无法解析 Git 公共目录绝对路径 (${common_dir})！" >&2
    return 1
  fi
  printf '%s/purestream-release-lock-%s\n' "$common_abs_dir" "$safe_tag"
  return 0
}

acquire_release_publish_lock() {
  local tag_name="$1"
  local lock_path=""
  if ! lock_path="$(resolve_release_publish_lock_path "$tag_name")"; then
    exit 1
  fi
  if mkdir "$lock_path" 2>/dev/null; then
    RELEASE_LOCK_PATH="$lock_path"
    RELEASE_LOCK_ACQUIRED=true
    local lock_host=""
    lock_host="$(hostname 2>/dev/null || echo "unknown")"
    printf 'pid=%s\nhost=%s\ntag=%s\n' "$$" "$lock_host" "$tag_name" > "${lock_path}/owner" 2>/dev/null || true
    echo "==> 已获取发布互斥锁：${lock_path}"
  else
    if [[ -e "$lock_path" ]]; then
      echo "错误：检测到并发发布锁已占用 (${lock_path})，请等待另一发布任务完成后重试！" >&2
      if [[ -f "${lock_path}/owner" ]]; then
        local owner_info=""
        owner_info="$(tr '\n' ' ' < "${lock_path}/owner" 2>/dev/null | sed 's/[[:space:]]*$//' || true)"
        [[ -n "$owner_info" ]] && echo "锁持有者信息：${owner_info}" >&2
      fi
    else
      echo "错误：无法创建发布互斥锁 (${lock_path})，请检查目录权限！" >&2
    fi
    exit 1
  fi
}

release_publish_lock() {
  if [[ "${RELEASE_LOCK_ACQUIRED:-false}" == "true" && -n "${RELEASE_LOCK_PATH:-}" ]]; then
    RELEASE_LOCK_ACQUIRED=false
    if [[ -d "$RELEASE_LOCK_PATH" ]]; then
      rm -f "${RELEASE_LOCK_PATH}/owner" 2>/dev/null || true
      rmdir "$RELEASE_LOCK_PATH" 2>/dev/null || true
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
    git branch -d -- "$br"
    deleted_local=$((deleted_local + 1))
  done < <(git for-each-ref --format='%(refname:short)' --merged=main refs/heads/)

  local deleted_remote=0
  if [[ "$local_only" != "true" ]] && git remote get-url origin >/dev/null 2>&1; then
    git fetch --prune origin
    local remote_to_delete=() leases=()
    local expected_oid short_name
    while IFS=' ' read -r expected_oid short_name; do
      [[ -z "$short_name" || "$short_name" == "main" || "$short_name" == "HEAD" ]] && continue
      if printf "%s\n" "$active_wt_branches" | grep -Fxq -- "$short_name"; then
        continue
      fi
      # Delete only the exact merged revision. A branch advanced since fetch must survive.
      leases+=("--force-with-lease=refs/heads/${short_name}:${expected_oid}")
      remote_to_delete+=(":refs/heads/${short_name}")
    done < <(git for-each-ref --format='%(objectname) %(refname:strip=3)' --merged=refs/remotes/origin/main refs/remotes/origin/)

    if [[ ${#remote_to_delete[@]} -gt 0 ]]; then
      git push "${leases[@]}" origin "${remote_to_delete[@]}"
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
PUBLISH_DRAFT=false
CONFIRM_EXCLUSIVE_WRITER=false
VERSION_ARG=""
VERSION_CODE_ARG=""
NOTES_FILE=""
FLAVOR=phone
TEST_FILTER=""

while [[ $# -gt 0 ]]; do
  case "$1" in
    --tv)
      FLAVOR=tv
      shift
      ;;
    --tests)
      if [[ "$CMD" != test || -z "${2:-}" || "${2:-}" == -* || -n "$TEST_FILTER" ]]; then
        echo "错误：仅 test 支持一个 --tests 筛选条件，ci 和 release 不接受筛选" >&2
        exit 1
      fi
      TEST_FILTER="$2"
      shift 2
      ;;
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
    --publish)
      PUBLISH_DRAFT=true
      shift
      ;;
    --confirm-exclusive-writer)
      CONFIRM_EXCLUSIVE_WRITER=true
      shift
      ;;
    --version-code)
      VERSION_CODE_ARG="${2:-}"
      if [[ ! "$VERSION_CODE_ARG" =~ ^[1-9][0-9]{0,9}$ ]] || (( VERSION_CODE_ARG > 2100000000 )); then
        echo "错误：--version-code 必须是 1 到 2100000000 的整数" >&2
        exit 1
      fi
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
elif [[ "$FLAVOR" == tv && -z "$DEFAULT_VER" ]]; then
  echo "错误：无法确认电视版默认版本" >&2
  exit 1
else
  RAW_VER="${DEFAULT_VER:-1.0.0}"
fi
TAG_NAME="v${RAW_VER}"

if [[ ! "$RAW_VER" =~ ^[0-9]+\.[0-9]+\.[0-9]+(-[0-9A-Za-z-]+(\.[0-9A-Za-z-]+)*)?(\+[0-9A-Za-z-]+(\.[0-9A-Za-z-]+)*)?$ ]]; then
  echo "错误：版本号应为 vX.Y.Z 或带预发布标识的版本" >&2
  exit 1
fi
FORMAL_SIGNING=false
EXPECTED_PACKAGE=io.github.kasuganobot.stream
OUT_APK_NAME="PureStream-${TAG_NAME}-universal-release.apk"
VARIANT=Phone
if [[ "$FLAVOR" == tv ]]; then
  VARIANT=Tv
  EXPECTED_PACKAGE+=.tv
  OUT_APK_NAME="PureStream-${TAG_NAME}-tv-release.apk"
  # The phone updater uses GitHub's latest stable release. Give TV its own prerelease
  # tags and asset namespace, including when replacing assets on an existing release.
  if [[ "$RAW_VER" =~ ^[0-9]+\.[0-9]+\.[0-9]+-tv\.[1-9][0-9]*$ ]]; then
    OUT_APK_NAME="PureStream-${TAG_NAME}-release.apk"
  elif [[ "$CMD" == release ]]; then
    echo "错误：电视版 release 必须使用独立标签 vX.Y.Z-tv.N（N 从 1 开始）" >&2
    exit 1
  fi
elif [[ "$OUT_APK_NAME" =~ (^|[-_.])[Tt][Vv][-_.] ]]; then
  echo "错误：电视版标签请配合 --tv 使用" >&2
  exit 1
fi
TEST_TASK="test${VARIANT}DebugUnitTest"
BUILD_TASK="assemble${VARIANT}Release"
LINT_TASK="lint${VARIANT}Release"
GRADLE_VER_ARGS=("-PappVersionName=${RAW_VER}")
if [[ "$CMD" == "build" || "$CMD" == "ci" || "$CMD" == "release" ]]; then
  EXPECTED_VERSION_CODE="${VERSION_CODE_ARG:-$(read_default_version_code)}"
  if [[ ! "$EXPECTED_VERSION_CODE" =~ ^[1-9][0-9]{0,9}$ ]] || (( EXPECTED_VERSION_CODE > 2100000000 )); then
    echo "错误：无法确认构建使用的版本码" >&2
    exit 1
  fi
  GRADLE_VER_ARGS+=("-PappVersionCode=${EXPECTED_VERSION_CODE}")
  # Gradle owns Java Properties decoding (escaped spaces, separators and continuations).
  # The presence of a configuration requests formal signing, even when it is malformed.
  STORE_PATH="${KEYSTORE_PATH:-}"
  if [[ "$STORE_PATH" =~ [^[:space:]] ]]; then
    if [[ ! -f "$STORE_PATH" && ( "$STORE_PATH" == /* || ! -f "$PROJECT_ROOT/app/$STORE_PATH" ) ]]; then
      echo "错误：指定的签名文件不存在，已停止构建" >&2
      exit 1
    fi
    FORMAL_SIGNING=true
  elif [[ -f "$PROJECT_ROOT/keystore.properties" ]]; then
    FORMAL_SIGNING=true
  fi
  if [[ "$FORMAL_SIGNING" == true ]]; then
    GRADLE_VER_ARGS+=("-PpureStreamRequireReleaseSigning=true")
  fi
fi

echo "==> 本机环境: JAVA_HOME=${JAVA_HOME:-system} | ANDROID_HOME=${ANDROID_HOME:-unset} | 目标版本=${TAG_NAME} (${FLAVOR})"

case "$CMD" in
  lint)
    ./gradlew "$LINT_TASK" --no-daemon --stacktrace
    ;;
  test)
    if [[ -n "$TEST_FILTER" ]]; then
      ./gradlew "$TEST_TASK" --tests "$TEST_FILTER" --no-daemon --stacktrace
    else
      ./gradlew "$TEST_TASK" --no-daemon --stacktrace
    fi
    ;;

  build)
    ./gradlew "$BUILD_TASK" "${GRADLE_VER_ARGS[@]}" --no-daemon --stacktrace
    verify_and_stage_apk "$TAG_NAME"
    ;;

  ci)
    ./gradlew "$LINT_TASK" "$TEST_TASK" "$BUILD_TASK" "${GRADLE_VER_ARGS[@]}" --no-daemon --stacktrace
    verify_and_stage_apk "$TAG_NAME"
    ;;

  release)
    if [[ -z "$VERSION_ARG" ]]; then
      echo "错误：release 子命令必须显式传入版本标签，例如：./scripts/local-ci.sh release v${RAW_VER}" >&2
      exit 1
    fi
    if [[ "$PUBLISH_DRAFT" != "$CONFIRM_EXCLUSIVE_WRITER" ]]; then
      echo "错误：自动公开草稿 Release 必须同时显式传入 --publish 与 --confirm-exclusive-writer！" >&2
      echo "原因：GitHub REST PATCH /releases/{id} 不具备针对未协同外部写入方的资产集合原子前置条件，且已公开的不可变 Release（Immutable Releases）无法在公开后补齐或修复缺失资产。" >&2
      echo "默认模式（不传这两个参数）会在完成全部标签与草稿资产完整性核验后安全停留在私有草稿（draft=true）。" >&2
      echo "仅当您确认对目标仓库具备单写入方排他控制时，才可显式传入：./scripts/local-ci.sh release ${TAG_NAME} --publish --confirm-exclusive-writer" >&2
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

    RELEASE_LOCK_PATH=""
    RELEASE_LOCK_ACQUIRED=false
    RELEASE_STAGE_DIR=""
    TEMP_NOTES=""
    cleanup_release_stage() {
      release_publish_lock
      if [[ -n "${TEMP_NOTES:-}" && -f "${TEMP_NOTES}" ]]; then
        rm -f "${TEMP_NOTES}" || true
      fi
      if [[ -n "${RELEASE_STAGE_DIR:-}" && -d "${RELEASE_STAGE_DIR}" ]]; then
        chmod -R u+w "${RELEASE_STAGE_DIR}" 2>/dev/null || true
        rm -rf "${RELEASE_STAGE_DIR}" || true
      fi
    }
    trap cleanup_release_stage EXIT
    trap 'cleanup_release_stage; exit 130' INT
    trap 'cleanup_release_stage; exit 143' TERM

    # 在任何远端查询、构建或修改之前先获取针对该标签的独占发布互斥锁
    acquire_release_publish_lock "$TAG_NAME"

    VERIFIED_LOCAL_TAG_EXISTS=false
    VERIFIED_LOCAL_TAG_COMMIT=""
    VERIFIED_LOCAL_TAG_OUTER_OID=""
    VERIFIED_REMOTE_TAG_EXISTS=false
    VERIFIED_REMOTE_TAG_COMMIT=""
    VERIFIED_REMOTE_TAG_OUTER_OID=""
    LOCKED_TAG_OUTER_OID=""
    RELEASE_EXISTS=false
    GH_VIEW_OUTPUT=""

    verify_release_tag_integrity "发版前预检" "$TAG_NAME" "$BUILD_COMMIT" "false"
    inspect_github_release "发版前预检" "$TAG_NAME" "$BUILD_COMMIT"

    RELEASE_STAGE_DIR="$(mktemp -d "${TMPDIR:-/tmp}/purestream-release-${TAG_NAME}.XXXXXX")"
    chmod 700 "$RELEASE_STAGE_DIR"
    RELEASE_BUILD_DIR="${RELEASE_STAGE_DIR}/gradle-build"
    mkdir -p "$RELEASE_BUILD_DIR"
    chmod 700 "$RELEASE_BUILD_DIR"

    RELEASE_GRADLE_ARGS=("${GRADLE_VER_ARGS[@]}" "-PpureStreamBuildDir=${RELEASE_BUILD_DIR}")
    if [[ "$SKIP_TESTS" == "true" ]]; then
      ./gradlew "$BUILD_TASK" "${RELEASE_GRADLE_ARGS[@]}" --no-daemon --stacktrace
    else
      ./gradlew "$LINT_TASK" "$TEST_TASK" "$BUILD_TASK" "${RELEASE_GRADLE_ARGS[@]}" --no-daemon --stacktrace
    fi

    verify_and_stage_apk "$TAG_NAME" "$RELEASE_STAGE_DIR" "$RELEASE_BUILD_DIR"

    OUT_SHA_NAME="${OUT_APK_NAME}.sha256"
    STAGED_APK="${RELEASE_STAGE_DIR}/${OUT_APK_NAME}"
    STAGED_SHA="${RELEASE_STAGE_DIR}/${OUT_SHA_NAME}"

    # ---- 推送前 TOCTOU 复检（防止构建期间 HEAD、工作区或远端 origin 标签发生漂移）----
    verify_release_tag_integrity "推送前复检" "$TAG_NAME" "$BUILD_COMMIT" "$RELEASE_EXISTS"

    # 确保本地与远端存在对应 Git 标签（若仅远端已存在且已通过深度<=5校验，则原子创建本地标签指向同一外层对象，绝不覆盖并发创建的本地标签；已指向 BUILD_COMMIT 时跳过重复推送，并兼容 detached HEAD）
    if [[ "$VERIFIED_LOCAL_TAG_EXISTS" != "true" ]]; then
      if [[ "$VERIFIED_REMOTE_TAG_EXISTS" == "true" && -n "$VERIFIED_REMOTE_TAG_OUTER_OID" ]]; then
        echo "==> 同步已校验的远端标签 ${TAG_NAME} (${VERIFIED_REMOTE_TAG_OUTER_OID}) 至本地"
        UPDATE_REF_ERR=""
        if ! UPDATE_REF_ERR="$(git update-ref "refs/tags/${TAG_NAME}" "$VERIFIED_REMOTE_TAG_OUTER_OID" "" 2>&1)"; then
          CONCURRENT_LOCAL_OUTER_OID="$(git rev-parse --verify -q "refs/tags/${TAG_NAME}" 2>/dev/null || true)"
          CONCURRENT_LOCAL_LC="$(printf '%s' "$CONCURRENT_LOCAL_OUTER_OID" | tr '[:upper:]' '[:lower:]')"
          VERIFIED_REMOTE_LC="$(printf '%s' "$VERIFIED_REMOTE_TAG_OUTER_OID" | tr '[:upper:]' '[:lower:]')"
          if [[ -n "$CONCURRENT_LOCAL_OUTER_OID" && "$CONCURRENT_LOCAL_LC" == "$VERIFIED_REMOTE_LC" ]]; then
            echo "==> 检测到另一进程已并发创建完全相同的本地标签对象 ${TAG_NAME} (${CONCURRENT_LOCAL_OUTER_OID})，继续后续标签完整性复检。"
          elif [[ -n "$CONCURRENT_LOCAL_OUTER_OID" ]]; then
            echo "错误：同步远端标签 ${TAG_NAME} 时检测到本地已并发创建不同外层标签对象（local=${CONCURRENT_LOCAL_OUTER_OID}, remote=${VERIFIED_REMOTE_TAG_OUTER_OID}），已拒绝覆盖本地标签并中止发布！" >&2
            echo "git update-ref 详情：${UPDATE_REF_ERR}" >&2
            exit 1
          else
            echo "错误：原子创建本地标签 ${TAG_NAME} (${VERIFIED_REMOTE_TAG_OUTER_OID}) 失败：${UPDATE_REF_ERR}" >&2
            exit 1
          fi
        fi
      else
        echo "==> 创建本地 Git 标签 ${TAG_NAME} -> ${BUILD_COMMIT}"
        git tag -a "$TAG_NAME" -m "PureStream ${TAG_NAME}" "$BUILD_COMMIT"
      fi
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
    LOCKED_TAG_OUTER_OID="${VERIFIED_REMOTE_TAG_OUTER_OID:-$VERIFIED_LOCAL_TAG_OUTER_OID}"
    if [[ ! "$LOCKED_TAG_OUTER_OID" =~ ^[0-9a-fA-F]{40}$ ]]; then
      echo "错误（上传前复检）：未能锁定标签 ${TAG_NAME} 的外层对象 OID (${LOCKED_TAG_OUTER_OID:-missing})，已中止发布！" >&2
      exit 1
    fi
    inspect_github_release "上传前复检" "$TAG_NAME" "$BUILD_COMMIT"

    IS_PRERELEASE=false
    if [[ "$TAG_NAME" == *-* ]]; then
      IS_PRERELEASE=true
    fi

    FINAL_RELEASE_URL=""
    EXPECTED_NEW_APK_SHA256="$(compute_sha256_hex "$STAGED_APK")"
    EXPECTED_NEW_SHA_SHA256="$(compute_sha256_hex "$STAGED_SHA")"
    EXPECTED_NEW_APK_SIZE="$(wc -c < "$STAGED_APK" | tr -d ' ')"
    EXPECTED_NEW_SHA_SIZE="$(wc -c < "$STAGED_SHA" | tr -d ' ')"

    # Shared atomic single-request GraphQL joint verification for BOTH --replace-assets and fresh create.
    # Verifies in ONE single server-side GraphQL query:
    #   live remote tag ref outer `ref.target.oid` == LOCKED_TAG_OUTER_OID AND peeled Commit == BUILD_COMMIT,
    #   Release existence, isDraft === false, tagName == TAG_NAME, tagCommit.oid == BUILD_COMMIT,
    #   exact databaseId & node id, non-empty url, and exact APK + SHA256 asset node IDs & SHA-256 digests
    #   (with by-ID download fallback + post-download atomic GraphQL re-check when GraphQL omits digest).
    verify_release_final_state_atomic() {
      local v_host="$1"
      local v_owner_repo="$2"
      local v_expected_tag_outer_oid="$3"
      local v_rel_db_id="$4"
      local v_rel_node_id="$5"
      local v_apk_db_id="$6"
      local v_apk_node_id="$7"
      local v_sha_db_id="$8"
      local v_sha_node_id="$9"

      local v_owner="${v_owner_repo%%/*}"
      local v_repo_name="${v_owner_repo#*/}"
      if [[ -z "$v_host" || -z "$v_owner" || -z "$v_repo_name" || \
            "${v_owner}/${v_repo_name}" != "$v_owner_repo" || \
            "$v_repo_name" == */* ]]; then
        echo "警告（发版终态联合复核）：目标仓库标识无效 (${v_host:-missing}/${v_owner_repo:-missing})，无法执行原子 GraphQL 联合核查！" >&2
        return 1
      fi
      if [[ ! "$v_expected_tag_outer_oid" =~ ^[0-9a-fA-F]{40}$ ]]; then
        echo "警告（发版终态联合复核）：缺少有效的期望标签外层对象 OID (${v_expected_tag_outer_oid:-missing})！" >&2
        return 1
      fi
      if [[ ! "$v_rel_db_id" =~ ^[0-9]+$ ]]; then
        echo "警告（发版终态联合复核）：缺少有效的期望 Release 数字 ID (${v_rel_db_id:-missing})！" >&2
        return 1
      fi
      if [[ ! "$v_apk_db_id" =~ ^[0-9]+$ || ! "$v_sha_db_id" =~ ^[0-9]+$ ]]; then
        echo "警告（发版终态联合复核）：缺少有效的自建资产数字 ID (apk=${v_apk_db_id:-missing}, sha=${v_sha_db_id:-missing})！" >&2
        return 1
      fi
      if [[ -z "${v_apk_node_id// /}" || -z "${v_sha_node_id// /}" ]]; then
        echo "警告（发版终态联合复核）：缺少有效的自建资产 GraphQL node_id (apk=${v_apk_node_id:-missing}, sha=${v_sha_node_id:-missing})，拒绝跳过资产身份绑定校验！" >&2
        return 1
      fi
      if [[ ! "$EXPECTED_NEW_APK_SHA256" =~ ^[0-9a-f]{64}$ || ! "$EXPECTED_NEW_SHA_SHA256" =~ ^[0-9a-f]{64}$ ]]; then
        echo "警告（发版终态联合复核）：缺少有效的本地产物 SHA-256 摘要！" >&2
        return 1
      fi
      if [[ ! "$EXPECTED_NEW_APK_SIZE" =~ ^[0-9]+$ || ! "$EXPECTED_NEW_SHA_SIZE" =~ ^[0-9]+$ ]]; then
        echo "警告（发版终态联合复核）：缺少有效的本地产物字节大小 (apk=${EXPECTED_NEW_APK_SIZE:-missing}, sha=${EXPECTED_NEW_SHA_SIZE:-missing})！" >&2
        return 1
      fi

      local graphql_query='query($owner:String!,$name:String!,$tag:String!,$qualifiedTag:String!,$apkName:String!,$shaName:String!){repository(owner:$owner,name:$name){ref(qualifiedName:$qualifiedTag){target{__typename oid ... on Tag{target{__typename oid ... on Tag{target{__typename oid ... on Tag{target{__typename oid ... on Tag{target{__typename oid ... on Tag{target{__typename oid}}}}}}}}}}}} release(tagName:$tag){id databaseId isDraft tagName tagCommit{oid} url apkAssets: releaseAssets(first:10, name:$apkName){totalCount pageInfo{hasNextPage} nodes{id name size digest}} shaAssets: releaseAssets(first:10, name:$shaName){totalCount pageInfo{hasNextPage} nodes{id name size digest}}}}}'

      run_single_atomic_graphql_check() {
        local phase_label="$1"
        local apk_dl_ok="$2"
        local sha_dl_ok="$3"
        local out_summary_var="$4"

        local graphql_resp=""
        local graphql_err_log="${RELEASE_STAGE_DIR}/graphql_verify_err.log"
        : > "$graphql_err_log"
        if ! graphql_resp="$(run_gh api graphql --hostname "$v_host" \
            -f query="$graphql_query" \
            -f owner="$v_owner" \
            -f name="$v_repo_name" \
            -f tag="$TAG_NAME" \
            -f qualifiedTag="refs/tags/${TAG_NAME}" \
            -f apkName="$OUT_APK_NAME" \
            -f shaName="$OUT_SHA_NAME" 2>"$graphql_err_log")"; then
          local gql_err_msg=""
          gql_err_msg="$(cat "$graphql_err_log" 2>/dev/null || true)"
          rm -f "$graphql_err_log"
          echo "警告（${phase_label}）：原子 GraphQL 联合终态核查请求失败：${gql_err_msg} ${graphql_resp}" >&2
          return 1
        fi
        rm -f "$graphql_err_log"

        local parsed_summary=""
        local parse_rc=0
        parsed_summary="$(parse_joint_graphql_verification \
            "$graphql_resp" \
            "$phase_label" \
            "$TAG_NAME" \
            "$BUILD_COMMIT" \
            "$v_expected_tag_outer_oid" \
            "$v_rel_db_id" \
            "$v_rel_node_id" \
            "$OUT_APK_NAME" \
            "$EXPECTED_NEW_APK_SIZE" \
            "$EXPECTED_NEW_APK_SHA256" \
            "$v_apk_node_id" \
            "$apk_dl_ok" \
            "$OUT_SHA_NAME" \
            "$EXPECTED_NEW_SHA_SIZE" \
            "$EXPECTED_NEW_SHA_SHA256" \
            "$v_sha_node_id" \
            "$sha_dl_ok")" || parse_rc=$?
        if [[ "$parse_rc" -ne 0 ]]; then
          return 1
        fi
        printf -v "$out_summary_var" '%s' "$parsed_summary"
        return 0
      }

      download_and_verify_created_asset_by_id() {
        local phase_label="$1"
        local asset_name="$2"
        local asset_db_id="$3"
        local expected_size="$4"
        local expected_sha="$5"

        echo "==> ${phase_label}：GraphQL 未提供资产 ${asset_name} (assetId=${asset_db_id}) 的有效 sha256 digest，正在按资产 ID 下载复核字节大小与内容哈希..." >&2
        local verify_tmp_file=""
        local verify_err_log="${RELEASE_STAGE_DIR}/verify_new_asset_${asset_db_id}.err"
        verify_tmp_file="$(mktemp "${RELEASE_STAGE_DIR}/verify-new-asset-${asset_db_id}.XXXXXX")"
        : > "$verify_err_log"
        if ! run_gh api --hostname "$v_host" \
            -H "Accept: application/octet-stream" \
            "repos/${v_owner_repo}/releases/assets/${asset_db_id}" \
            > "$verify_tmp_file" 2>"$verify_err_log"; then
          local verify_err_msg=""
          verify_err_msg="$(cat "$verify_err_log" 2>/dev/null || true)"
          rm -f "$verify_tmp_file" "$verify_err_log"
          echo "警告（${phase_label}）：按资产 ID (${asset_db_id}) 下载复核 ${asset_name} 失败：${verify_err_msg}" >&2
          return 1
        fi
        rm -f "$verify_err_log"
        if [[ ! -f "$verify_tmp_file" || ! -s "$verify_tmp_file" ]]; then
          rm -f "$verify_tmp_file"
          echo "警告（${phase_label}）：按资产 ID (${asset_db_id}) 下载复核 ${asset_name} 为空，无法确认内容完整性！" >&2
          return 1
        fi
        local downloaded_size=""
        downloaded_size="$(wc -c < "$verify_tmp_file" | tr -d '[:space:]')"
        if [[ ! "$expected_size" =~ ^[0-9]+$ || "$downloaded_size" != "$expected_size" ]]; then
          rm -f "$verify_tmp_file"
          echo "警告（${phase_label}）：按资产 ID (${asset_db_id}) 下载复核 ${asset_name} 字节大小 (${downloaded_size:-missing}) 与上传产物大小 (${expected_size:-missing}) 不一致！" >&2
          return 1
        fi
        local downloaded_sha=""
        downloaded_sha="$(compute_sha256_hex "$verify_tmp_file")"
        rm -f "$verify_tmp_file"
        if [[ "$downloaded_sha" != "$expected_sha" ]]; then
          echo "警告（${phase_label}）：按资产 ID (${asset_db_id}) 下载复核 ${asset_name} 内容 SHA-256 (${downloaded_sha}) 与上传产物 SHA-256 (${expected_sha}) 不一致！" >&2
          return 1
        fi
        echo "==> ${phase_label}：按资产 ID (${asset_db_id}) 下载复核 ${asset_name} 字节大小 (${downloaded_size}) 与 SHA-256 一致 (${downloaded_sha})。" >&2
        return 0
      }

      # Step 1: 复核本地工作区、HEAD、origin URL 及本地/远端标签
      if ! ( verify_release_tag_integrity "发版终态标签核查" "$TAG_NAME" "$BUILD_COMMIT" "true" ); then
        return 1
      fi

      # Step 2: 单请求原子 GraphQL 联合核查（实时标签 ref + Release 身份 + isDraft==false + 资产 node_id、size 与 digest；支持分轮缺失 digest 的有界按 ID 下载复核）
      local apk_dl_done="false"
      local sha_dl_done="false"
      local gql_dl_rounds=0
      local apk_status="" sha_status="" verified_url=""
      while true; do
        local gql_summary=""
        if ! run_single_atomic_graphql_check "发版终态联合复核" "$apk_dl_done" "$sha_dl_done" gql_summary; then
          return 1
        fi
        IFS=$'\t' read -r apk_status sha_status verified_url <<<"$gql_summary"

        if [[ "$apk_status" == "VERIFIED" && "$sha_status" == "VERIFIED" ]]; then
          break
        fi

        local need_apk_dl="false"
        local need_sha_dl="false"
        if [[ "$apk_status" == "NEED_DOWNLOAD" && "$apk_dl_done" != "true" ]]; then
          need_apk_dl="true"
        fi
        if [[ "$sha_status" == "NEED_DOWNLOAD" && "$sha_dl_done" != "true" ]]; then
          need_sha_dl="true"
        fi

        if [[ "$gql_dl_rounds" -ge 2 || ( "$need_apk_dl" != "true" && "$need_sha_dl" != "true" ) ]]; then
          echo "警告（发版终态联合复核）：原子终态核查结果不完整（apk=${apk_status:-missing}, sha=${sha_status:-missing}, url=${verified_url:-missing}）！" >&2
          return 1
        fi

        gql_dl_rounds=$((gql_dl_rounds + 1))
        if [[ "$need_apk_dl" == "true" ]]; then
          download_and_verify_created_asset_by_id "发版终态核查" "$OUT_APK_NAME" "$v_apk_db_id" "$EXPECTED_NEW_APK_SIZE" "$EXPECTED_NEW_APK_SHA256" || return 1
          apk_dl_done="true"
        fi
        if [[ "$need_sha_dl" == "true" ]]; then
          download_and_verify_created_asset_by_id "发版终态核查" "$OUT_SHA_NAME" "$v_sha_db_id" "$EXPECTED_NEW_SHA_SIZE" "$EXPECTED_NEW_SHA_SHA256" || return 1
          sha_dl_done="true"
        fi

        # Step 3（缺 digest 触发按 ID 下载后）：再次执行标签核查 + 终态单请求原子 GraphQL 联合复核，彻底关闭下载窗口！
        if ! ( verify_release_tag_integrity "发版终态标签核查" "$TAG_NAME" "$BUILD_COMMIT" "true" ); then
          return 1
        fi
      done

      if [[ "$apk_status" != "VERIFIED" || "$sha_status" != "VERIFIED" || -z "${verified_url// /}" ]]; then
        echo "警告（发版终态联合复核）：原子终态核查结果不完整（apk=${apk_status:-missing}, sha=${sha_status:-missing}, url=${verified_url:-missing}）！" >&2
        return 1
      fi

      FINAL_RELEASE_URL="$verified_url"
      return 0
    }

    if [[ "$RELEASE_EXISTS" == "true" ]]; then
      echo "==> Release ${TAG_NAME} 已存在且已显式指定 --replace-assets，正在快照 Release 与资产数字 ID 并按 ID 备份已有资产..."
      PRE_RELEASE_IDENTITY="$(parse_release_json "releaseIdentity" "$GH_VIEW_OUTPUT")"
      PRE_RELEASE_DATABASE_ID="$(parse_release_json "releaseDatabaseId" "$GH_VIEW_OUTPUT" 2>/dev/null || true)"
      PRE_RELEASE_NODE_ID="$(parse_release_json "releaseNodeId" "$GH_VIEW_OUTPUT" 2>/dev/null || true)"
      PRE_ASSET_FINGERPRINT="$(parse_release_json "assetFingerprint" "$GH_VIEW_OUTPUT")"
      PRE_RELEASE_UPLOAD_URL="$(parse_release_json "releaseUploadUrl" "$GH_VIEW_OUTPUT" 2>/dev/null || true)"
      PRE_RELEASE_API_URL="$(parse_release_json "releaseApiUrl" "$GH_VIEW_OUTPUT" 2>/dev/null || true)"

      TARGET_GH_HOST=""
      TARGET_GH_OWNER_REPO=""
      if [[ -n "$PINNED_GH_OWNER_REPO" ]]; then
        TARGET_GH_OWNER_REPO="$PINNED_GH_OWNER_REPO"
        TARGET_GH_HOST="${PINNED_GH_HOST:-github.com}"
      else
        DISCOVERED_REPO_INFO="$(parse_release_json "repoFromUrls" "$GH_VIEW_OUTPUT" 2>/dev/null || true)"
        if [[ -n "$DISCOVERED_REPO_INFO" ]]; then
          DISCOVERED_GH_HOST=""
          DISCOVERED_GH_OWNER_REPO=""
          IFS='|' read -r DISCOVERED_GH_HOST DISCOVERED_GH_OWNER_REPO <<<"$DISCOVERED_REPO_INFO"
          if [[ -n "$PINNED_GH_HOST" && -n "$DISCOVERED_GH_HOST" && "$DISCOVERED_GH_HOST" != "$PINNED_GH_HOST" ]]; then
            echo "错误：Release 元数据主机 (${DISCOVERED_GH_HOST}) 与锁定主机 (${PINNED_GH_HOST}) 不一致，已中止替换！" >&2
            exit 1
          fi
          TARGET_GH_HOST="${PINNED_GH_HOST:-$DISCOVERED_GH_HOST}"
          TARGET_GH_OWNER_REPO="$DISCOVERED_GH_OWNER_REPO"
        fi
      fi

      if [[ ! "$PRE_RELEASE_DATABASE_ID" =~ ^[0-9]+$ || -z "$TARGET_GH_OWNER_REPO" || -z "$TARGET_GH_HOST" ]]; then
        echo "错误：无法获取目标 Release 的数字 databaseId (${PRE_RELEASE_DATABASE_ID:-missing}) 或仓库标识 (${TARGET_GH_HOST:-missing}/${TARGET_GH_OWNER_REPO:-missing})，无法严格按 ID 绑定替换，已在修改远端前中止！" >&2
        exit 1
      fi
      if ! validate_release_api_url_if_present "$PRE_RELEASE_API_URL" "$TARGET_GH_HOST" "$TARGET_GH_OWNER_REPO" "$PRE_RELEASE_DATABASE_ID"; then
        exit 1
      fi
      if ! RELEASE_UPLOAD_BASE_URL="$(resolve_and_validate_upload_base_url "$PRE_RELEASE_UPLOAD_URL" "$TARGET_GH_HOST" "$TARGET_GH_OWNER_REPO" "$PRE_RELEASE_DATABASE_ID")"; then
        exit 1
      fi

      PRE_APK_ASSET_DB_ID=""
      PRE_SHA_ASSET_DB_ID=""
      PRE_APK_DIGEST=""
      PRE_SHA_DIGEST=""
      APK_EXISTED_BEFORE=false
      SHA_EXISTED_BEFORE=false
      EXISTING_ASSETS_TO_BACKUP=()
      if release_json_has_asset "$GH_VIEW_OUTPUT" "$OUT_APK_NAME"; then
        APK_EXISTED_BEFORE=true
        PRE_APK_ASSET_DB_ID="$(parse_release_json "assetDatabaseId" "$GH_VIEW_OUTPUT" "$OUT_APK_NAME" 2>/dev/null || true)"
        PRE_APK_DIGEST="$(parse_release_json "assetDigest" "$GH_VIEW_OUTPUT" "$OUT_APK_NAME" 2>/dev/null || true)"
        if [[ ! "$PRE_APK_ASSET_DB_ID" =~ ^[0-9]+$ ]]; then
          echo "错误：无法获取已有资产 ${OUT_APK_NAME} 的数字 databaseId，无法按资产 ID 绑定备份与替换，已在修改远端前中止！" >&2
          exit 1
        fi
        EXISTING_ASSETS_TO_BACKUP+=("$OUT_APK_NAME")
      fi
      if release_json_has_asset "$GH_VIEW_OUTPUT" "$OUT_SHA_NAME"; then
        SHA_EXISTED_BEFORE=true
        PRE_SHA_ASSET_DB_ID="$(parse_release_json "assetDatabaseId" "$GH_VIEW_OUTPUT" "$OUT_SHA_NAME" 2>/dev/null || true)"
        PRE_SHA_DIGEST="$(parse_release_json "assetDigest" "$GH_VIEW_OUTPUT" "$OUT_SHA_NAME" 2>/dev/null || true)"
        if [[ ! "$PRE_SHA_ASSET_DB_ID" =~ ^[0-9]+$ ]]; then
          echo "错误：无法获取已有资产 ${OUT_SHA_NAME} 的数字 databaseId，无法按资产 ID 绑定备份与替换，已在修改远端前中止！" >&2
          exit 1
        fi
        EXISTING_ASSETS_TO_BACKUP+=("$OUT_SHA_NAME")
      fi

      BACKUP_DIR=""
      BACKUP_FILES=()
      BACKUP_APK_SHA256=""
      BACKUP_SHA_SHA256=""
      if [[ ${#EXISTING_ASSETS_TO_BACKUP[@]} -gt 0 ]]; then
        BACKUP_DIR="$PROJECT_ROOT/dist/.release-backup/${TAG_NAME}-$(date +%Y%m%d%H%M%S)-$$"
        mkdir -p "$BACKUP_DIR"
        for asset_name in "${EXISTING_ASSETS_TO_BACKUP[@]}"; do
          local_asset_db_id=""
          local_expected_digest=""
          if [[ "$asset_name" == "$OUT_APK_NAME" ]]; then
            local_asset_db_id="$PRE_APK_ASSET_DB_ID"
            local_expected_digest="$PRE_APK_DIGEST"
          elif [[ "$asset_name" == "$OUT_SHA_NAME" ]]; then
            local_asset_db_id="$PRE_SHA_ASSET_DB_ID"
            local_expected_digest="$PRE_SHA_DIGEST"
          fi
          echo "==> 按验证资产 ID 备份已有 Release 资产：${asset_name} (release=${PRE_RELEASE_DATABASE_ID}, asset=${local_asset_db_id}) -> ${BACKUP_DIR}"
          if ! run_gh api --hostname "$TARGET_GH_HOST" \
              -H "Accept: application/octet-stream" \
              "repos/${TARGET_GH_OWNER_REPO}/releases/assets/${local_asset_db_id}" \
              > "${BACKUP_DIR}/${asset_name}"; then
            rm -f "${BACKUP_DIR}/${asset_name}"
            echo "错误：按资产 ID (${local_asset_db_id}) 备份已有 Release 资产 ${asset_name} 失败，已在修改远端前中止发布！" >&2
            exit 1
          fi
          if [[ ! -f "${BACKUP_DIR}/${asset_name}" || ! -s "${BACKUP_DIR}/${asset_name}" ]]; then
            echo "错误：备份文件 ${BACKUP_DIR}/${asset_name} 未生成或为空，已在修改远端前中止发布！" >&2
            exit 1
          fi
          local_backup_sha256="$(compute_sha256_hex "${BACKUP_DIR}/${asset_name}")"
          if [[ "$local_expected_digest" =~ ^[0-9a-f]{64}$ && "$local_backup_sha256" != "$local_expected_digest" ]]; then
            echo "错误：备份资产 ${asset_name} 的 SHA-256 (${local_backup_sha256}) 与远端快照 digest (${local_expected_digest}) 不一致，已在修改远端前中止发布！" >&2
            exit 1
          fi
          if [[ "$asset_name" == "$OUT_APK_NAME" ]]; then
            BACKUP_APK_SHA256="$local_backup_sha256"
          elif [[ "$asset_name" == "$OUT_SHA_NAME" ]]; then
            BACKUP_SHA_SHA256="$local_backup_sha256"
          fi
          BACKUP_FILES+=("${BACKUP_DIR}/${asset_name}")
        done
      fi

      # ---- 备份完成后、修改远端 Release 前最终完整性与身份漂移复检 ----
      verify_release_tag_integrity "备份后上传前最终复检" "$TAG_NAME" "$BUILD_COMMIT" "true"
      inspect_github_release "备份后上传前最终复检" "$TAG_NAME" "$BUILD_COMMIT"
      if [[ "$RELEASE_EXISTS" != "true" ]]; then
        echo "错误（备份后上传前最终复检）：Release ${TAG_NAME} 在备份期间状态变化（已不存在），已中止上传！" >&2
        exit 1
      fi
      POST_RELEASE_IDENTITY="$(parse_release_json "releaseIdentity" "$GH_VIEW_OUTPUT")"
      POST_RELEASE_DATABASE_ID="$(parse_release_json "releaseDatabaseId" "$GH_VIEW_OUTPUT" 2>/dev/null || true)"
      POST_ASSET_FINGERPRINT="$(parse_release_json "assetFingerprint" "$GH_VIEW_OUTPUT")"
      if [[ "$POST_RELEASE_IDENTITY" != "$PRE_RELEASE_IDENTITY" || "$POST_RELEASE_DATABASE_ID" != "$PRE_RELEASE_DATABASE_ID" ]]; then
        echo "错误（备份后上传前最终复检）：Release ${TAG_NAME} 对象身份在备份期间发生漂移（${PRE_RELEASE_IDENTITY} -> ${POST_RELEASE_IDENTITY}），已中止覆盖上传！" >&2
        exit 1
      fi
      if [[ "$POST_ASSET_FINGERPRINT" != "$PRE_ASSET_FINGERPRINT" ]]; then
        echo "错误（备份后上传前最终复检）：Release ${TAG_NAME} 资产列表或资产 ID/元数据在备份期间发生漂移，已中止覆盖上传！" >&2
        exit 1
      fi
      verify_staged_sha256 "上传前最终复检" "$STAGED_APK" "$STAGED_SHA"

      # ---- 严格按验证过的 Release ID 与 Asset ID 执行先删旧资产、再定向上传新资产 ----
      # 每个既有资产的删除状态显式建模为 4 态：
      #   NOT_ATTEMPTED | CONFIRMED_DELETED | CONFIRMED_NOT_DELETED | UNKNOWN
      # 任何非 404 的 DELETE 失败（如服务端已删除但网络中断丢响应）一律标记为 UNKNOWN，
      # 严禁假设“远端未变更”而跳过回滚核查！
      APK_DELETE_STATE="NOT_ATTEMPTED"
      SHA_DELETE_STATE="NOT_ATTEMPTED"
      APK_PRE_DELETE_REFUSED=false
      SHA_PRE_DELETE_REFUSED=false
      CREATED_APK_ASSET_DB_ID=""
      CREATED_APK_ASSET_NODE_ID=""
      CREATED_SHA_ASSET_DB_ID=""
      CREATED_SHA_ASSET_NODE_ID=""
      UPLOAD_ATTEMPTED_APK=false
      UPLOAD_ATTEMPTED_SHA=false
      UPLOAD_FAILED=false

      if [[ "$APK_EXISTED_BEFORE" == "true" ]]; then
        echo "==> 按验证资产 ID 删除旧资产 ${OUT_APK_NAME} (assetId=${PRE_APK_ASSET_DB_ID})..."
        DEL_PRE_OUTPUT=""
        if DEL_PRE_OUTPUT="$(run_gh api -X DELETE --hostname "$TARGET_GH_HOST" "repos/${TARGET_GH_OWNER_REPO}/releases/assets/${PRE_APK_ASSET_DB_ID}" 2>&1)"; then
          APK_DELETE_STATE="CONFIRMED_DELETED"
        elif grep -Eiq 'HTTP 404|404 Not Found|"status"[[:space:]]*:[[:space:]]*"?404"?' <<<"$DEL_PRE_OUTPUT"; then
          APK_DELETE_STATE="CONFIRMED_NOT_DELETED"
          APK_PRE_DELETE_REFUSED=true
          UPLOAD_FAILED=true
          echo "错误：按资产 ID (${PRE_APK_ASSET_DB_ID}) 删除旧资产 ${OUT_APK_NAME} 返回 404（已被并发发布者替换或删除），已立即停止上传：${DEL_PRE_OUTPUT}" >&2
        else
          APK_DELETE_STATE="UNKNOWN"
          UPLOAD_FAILED=true
          echo "错误：按资产 ID (${PRE_APK_ASSET_DB_ID}) 删除旧资产 ${OUT_APK_NAME} 结果未知（服务端可能已生效但响应丢失），已停止上传并进入远端状态核查回滚：${DEL_PRE_OUTPUT}" >&2
        fi
      fi

      if [[ "$UPLOAD_FAILED" != "true" && "$SHA_EXISTED_BEFORE" == "true" ]]; then
        echo "==> 按验证资产 ID 删除旧资产 ${OUT_SHA_NAME} (assetId=${PRE_SHA_ASSET_DB_ID})..."
        DEL_PRE_OUTPUT=""
        if DEL_PRE_OUTPUT="$(run_gh api -X DELETE --hostname "$TARGET_GH_HOST" "repos/${TARGET_GH_OWNER_REPO}/releases/assets/${PRE_SHA_ASSET_DB_ID}" 2>&1)"; then
          SHA_DELETE_STATE="CONFIRMED_DELETED"
        elif grep -Eiq 'HTTP 404|404 Not Found|"status"[[:space:]]*:[[:space:]]*"?404"?' <<<"$DEL_PRE_OUTPUT"; then
          SHA_DELETE_STATE="CONFIRMED_NOT_DELETED"
          SHA_PRE_DELETE_REFUSED=true
          UPLOAD_FAILED=true
          echo "错误：按资产 ID (${PRE_SHA_ASSET_DB_ID}) 删除旧资产 ${OUT_SHA_NAME} 返回 404（已被并发发布者替换或删除），已立即停止上传：${DEL_PRE_OUTPUT}" >&2
        else
          SHA_DELETE_STATE="UNKNOWN"
          UPLOAD_FAILED=true
          echo "错误：按资产 ID (${PRE_SHA_ASSET_DB_ID}) 删除旧资产 ${OUT_SHA_NAME} 结果未知（服务端可能已生效但响应丢失），已停止上传并进入远端状态核查回滚：${DEL_PRE_OUTPUT}" >&2
        fi
      fi

      ENCODED_APK_NAME="$(url_encode_query_value "$OUT_APK_NAME")"
      ENCODED_SHA_NAME="$(url_encode_query_value "$OUT_SHA_NAME")"
      UPLOAD_ERR_LOG="${RELEASE_STAGE_DIR}/upload_err.log"

      if [[ "$UPLOAD_FAILED" != "true" ]]; then
        UPLOAD_ATTEMPTED_APK=true
        echo "==> 定向上传新资产 ${OUT_APK_NAME} 至 Release ID ${PRE_RELEASE_DATABASE_ID}..."
        APK_UPLOAD_RESP=""
        : > "$UPLOAD_ERR_LOG"
        if APK_UPLOAD_RESP="$(run_gh api -X POST --hostname "$TARGET_GH_HOST" \
            -H "Content-Type: application/octet-stream" \
            --input "$STAGED_APK" \
            "${RELEASE_UPLOAD_BASE_URL}?name=${ENCODED_APK_NAME}" 2>"$UPLOAD_ERR_LOG")"; then
          CREATED_APK_ASSET_DB_ID="$(parse_uploaded_asset_id "$APK_UPLOAD_RESP" 2>/dev/null || true)"
          if [[ ! "$CREATED_APK_ASSET_DB_ID" =~ ^[0-9]+$ ]]; then
            UPLOAD_FAILED=true
            CREATED_APK_ASSET_DB_ID=""
            CREATED_APK_ASSET_NODE_ID=""
            echo "错误：上传 ${OUT_APK_NAME} 后未能从响应 JSON 解析出新建资产的数字 ID，已中止并进入安全回滚检查！" >&2
          elif ! CREATED_APK_ASSET_NODE_ID="$(resolve_uploaded_asset_node_id "$TARGET_GH_HOST" "$TARGET_GH_OWNER_REPO" "$OUT_APK_NAME" "$CREATED_APK_ASSET_DB_ID" "$APK_UPLOAD_RESP")"; then
            UPLOAD_FAILED=true
            CREATED_APK_ASSET_NODE_ID=""
            echo "错误：上传 ${OUT_APK_NAME} (assetId=${CREATED_APK_ASSET_DB_ID}) 后未能解析或回查到资产 node_id，已中止并进入安全回滚检查！" >&2
          else
            echo "==> 已创建新资产 ${OUT_APK_NAME} (assetId=${CREATED_APK_ASSET_DB_ID}, nodeId=${CREATED_APK_ASSET_NODE_ID})"
          fi
        else
          UPLOAD_FAILED=true
          echo "错误：上传 ${OUT_APK_NAME} 至 Release ID ${PRE_RELEASE_DATABASE_ID} 失败：$(cat "$UPLOAD_ERR_LOG" 2>/dev/null || true) ${APK_UPLOAD_RESP}" >&2
        fi
      fi

      if [[ "$UPLOAD_FAILED" != "true" ]]; then
        UPLOAD_ATTEMPTED_SHA=true
        echo "==> 定向上传新资产 ${OUT_SHA_NAME} 至 Release ID ${PRE_RELEASE_DATABASE_ID}..."
        SHA_UPLOAD_RESP=""
        : > "$UPLOAD_ERR_LOG"
        if SHA_UPLOAD_RESP="$(run_gh api -X POST --hostname "$TARGET_GH_HOST" \
            -H "Content-Type: application/octet-stream" \
            --input "$STAGED_SHA" \
            "${RELEASE_UPLOAD_BASE_URL}?name=${ENCODED_SHA_NAME}" 2>"$UPLOAD_ERR_LOG")"; then
          CREATED_SHA_ASSET_DB_ID="$(parse_uploaded_asset_id "$SHA_UPLOAD_RESP" 2>/dev/null || true)"
          if [[ ! "$CREATED_SHA_ASSET_DB_ID" =~ ^[0-9]+$ ]]; then
            UPLOAD_FAILED=true
            CREATED_SHA_ASSET_DB_ID=""
            CREATED_SHA_ASSET_NODE_ID=""
            echo "错误：上传 ${OUT_SHA_NAME} 后未能从响应 JSON 解析出新建资产的数字 ID，已中止并进入安全回滚检查！" >&2
          elif ! CREATED_SHA_ASSET_NODE_ID="$(resolve_uploaded_asset_node_id "$TARGET_GH_HOST" "$TARGET_GH_OWNER_REPO" "$OUT_SHA_NAME" "$CREATED_SHA_ASSET_DB_ID" "$SHA_UPLOAD_RESP")"; then
            UPLOAD_FAILED=true
            CREATED_SHA_ASSET_NODE_ID=""
            echo "错误：上传 ${OUT_SHA_NAME} (assetId=${CREATED_SHA_ASSET_DB_ID}) 后未能解析或回查到资产 node_id，已中止并进入安全回滚检查！" >&2
          else
            echo "==> 已创建新资产 ${OUT_SHA_NAME} (assetId=${CREATED_SHA_ASSET_DB_ID}, nodeId=${CREATED_SHA_ASSET_NODE_ID})"
          fi
        else
          UPLOAD_FAILED=true
          echo "错误：上传 ${OUT_SHA_NAME} 至 Release ID ${PRE_RELEASE_DATABASE_ID} 失败：$(cat "$UPLOAD_ERR_LOG" 2>/dev/null || true) ${SHA_UPLOAD_RESP}" >&2
        fi
      fi

      query_verified_release_json() {
        local phase_label="$1"
        local out_var_name="$2"
        local view_out=""
        if ! view_out="$(run_gh release view "$TAG_NAME" --json id,databaseId,tagName,targetCommitish,assets,apiUrl,uploadUrl,url,isDraft,isPrerelease ${GH_REPO_ARGS[@]+"${GH_REPO_ARGS[@]}"} 2>&1)"; then
          echo "警告（${phase_label}）：查询 Release ${TAG_NAME} (releaseId=${PRE_RELEASE_DATABASE_ID}) 状态失败，无法确认远端资产状态：${view_out}" >&2
          return 1
        fi
        local cur_identity cur_db_id cur_is_draft
        if [[ "$FLAVOR" == tv ]] && [[ "$(parse_release_json isPrerelease "$view_out")" != true ]]; then
          echo "警告（${phase_label}）：电视版预发布状态已变更或无法确认" >&2
          return 1
        fi
        cur_identity="$(parse_release_json "releaseIdentity" "$view_out" 2>/dev/null || true)"
        cur_db_id="$(parse_release_json "releaseDatabaseId" "$view_out" 2>/dev/null || true)"
        cur_is_draft="$(parse_release_json "isDraft" "$view_out" 2>/dev/null || echo "unknown")"
        if [[ -z "$cur_identity" || "$cur_identity" != "$PRE_RELEASE_IDENTITY" || "$cur_db_id" != "$PRE_RELEASE_DATABASE_ID" || "$cur_is_draft" != "false" ]]; then
          echo "警告（${phase_label}）：Release ${TAG_NAME} 对象身份或发布状态已变更（${PRE_RELEASE_IDENTITY} -> ${cur_identity:-unknown}, isDraft=${cur_is_draft}），禁止触碰非原始已发布 Release 对象，请手动核查恢复！" >&2
          return 1
        fi
        printf -v "$out_var_name" '%s' "$view_out"
        return 0
      }

      if [[ "$UPLOAD_FAILED" == "true" ]]; then
        echo "错误：替换上传 Release ${TAG_NAME} (releaseId=${PRE_RELEASE_DATABASE_ID}) 资产失败！正在严格按已记录的 Release ID 与自建 Asset ID 执行状态核查与安全回滚..." >&2

        rollback_replace_assets() {
          ROLLBACK_HAD_ERROR=false
          ROLLBACK_VERIFIED=false
          RESTORED_APK_ASSET_DB_ID=""
          RESTORED_SHA_ASSET_DB_ID=""

          if [[ "$APK_PRE_DELETE_REFUSED" == "true" || "$SHA_PRE_DELETE_REFUSED" == "true" ]]; then
            ROLLBACK_HAD_ERROR=true
          fi

          if [[ "$APK_DELETE_STATE" == "NOT_ATTEMPTED" && "$SHA_DELETE_STATE" == "NOT_ATTEMPTED" && \
                "$UPLOAD_ATTEMPTED_APK" != "true" && "$UPLOAD_ATTEMPTED_SHA" != "true" && \
                -z "$CREATED_APK_ASSET_DB_ID" && -z "$CREATED_SHA_ASSET_DB_ID" ]]; then
            ROLLBACK_HAD_ERROR=true
            echo "==> 本次运行尚未尝试修改远端 Release ${PRE_RELEASE_DATABASE_ID} 任何资产，无需远端回滚。" >&2
            return 0
          fi

          reconcile_unknown_delete_state() {
            local asset_name="$1"
            local pre_asset_id="$2"
            local state_var_name="$3"
            local release_json="$4"

            local cur_state="${!state_var_name}"
            [[ "$cur_state" != "UNKNOWN" ]] && return 0

            if parse_release_json "hasAssetByDatabaseId" "$release_json" "$pre_asset_id" >/dev/null 2>&1; then
              local cur_id_for_name cur_name_count
              cur_id_for_name="$(parse_release_json "assetDatabaseId" "$release_json" "$asset_name" 2>/dev/null || true)"
              cur_name_count="$(parse_release_json "assetCountByName" "$release_json" "$asset_name" 2>/dev/null || echo 0)"
              if [[ "$cur_id_for_name" == "$pre_asset_id" && "$cur_name_count" == "1" ]]; then
                printf -v "$state_var_name" '%s' "CONFIRMED_NOT_DELETED"
                echo "==> 状态核查确认：旧资产 ${asset_name} (assetId=${pre_asset_id}) 仍完整保留在 Release ${PRE_RELEASE_DATABASE_ID} 上，无需恢复。" >&2
              else
                ROLLBACK_HAD_ERROR=true
                echo "警告：状态核查发现旧资产 ID ${pre_asset_id} 仍存在但名称归属异常（${asset_name}），已标记待人工核查！" >&2
              fi
            elif release_json_has_asset "$release_json" "$asset_name"; then
              ROLLBACK_HAD_ERROR=true
              echo "警告：状态核查发现旧资产 ${asset_name} (原 assetId=${pre_asset_id}) 已不存在，但同名位置已被其他资产占用（可能由并发发布者写入），严禁覆盖，已标记待人工核查！" >&2
            else
              printf -v "$state_var_name" '%s' "CONFIRMED_DELETED"
              echo "==> 状态核查确认：旧资产 ${asset_name} (assetId=${pre_asset_id}) 已在服务端被删除且文件名未被占用，将按验证备份定向恢复至 Release ${PRE_RELEASE_DATABASE_ID}。" >&2
            fi
          }

          # 1. 查询验证后的 PRE_RELEASE_DATABASE_ID 当前资产状态并核查所有 UNKNOWN 删除状态
          local cur_gh_view_output=""
          if ! query_verified_release_json "回滚前状态核查" cur_gh_view_output; then
            ROLLBACK_HAD_ERROR=true
            return 0
          fi

          reconcile_unknown_delete_state "$OUT_APK_NAME" "$PRE_APK_ASSET_DB_ID" APK_DELETE_STATE "$cur_gh_view_output"
          reconcile_unknown_delete_state "$OUT_SHA_NAME" "$PRE_SHA_ASSET_DB_ID" SHA_DELETE_STATE "$cur_gh_view_output"

          # 2. 仅按本次上传响应返回的确切自建数字资产 ID 删除我们自己创建的资产（严禁按文件名或 SHA-256 digest 猜测删除）
          # 自建资产的删除清理状态显式建模为：
          #   NOT_NEEDED | CONFIRMED_REMOVED | UNKNOWN | STILL_PRESENT | SLOT_OCCUPIED
          # 任何非 404 的 DELETE 失败（如服务端已删除但连接中断丢响应）先标记为 UNKNOWN，
          # 由后续针对 PRE_RELEASE_DATABASE_ID 的 Release 状态复检精确裁决！
          local removed_our_apk=true
          local removed_our_sha=true
          local deleted_any_created=false
          local CREATED_APK_CLEANUP_STATE="NOT_NEEDED"
          local CREATED_SHA_CLEANUP_STATE="NOT_NEEDED"

          cleanup_created_asset_by_id() {
            local asset_name="$1"
            local created_id="$2"
            local cleanup_state_var="$3"
            local removed_var="$4"

            [[ ! "$created_id" =~ ^[0-9]+$ ]] && return 0

            printf -v "$removed_var" '%s' "false"
            deleted_any_created=true
            echo "==> 按自建资产 ID (${created_id}) 删除本次新创建的资产：${asset_name}" >&2
            local del_created_out=""
            if del_created_out="$(run_gh api -X DELETE --hostname "$TARGET_GH_HOST" "repos/${TARGET_GH_OWNER_REPO}/releases/assets/${created_id}" 2>&1)"; then
              printf -v "$cleanup_state_var" '%s' "CONFIRMED_REMOVED"
              printf -v "$removed_var" '%s' "true"
              echo "==> 已按资产 ID (${created_id}) 删除自建资产：${asset_name}" >&2
            elif grep -Eiq 'not found|no asset|HTTP 404|"status"[[:space:]]*:[[:space:]]*"?404"?' <<<"$del_created_out"; then
              printf -v "$cleanup_state_var" '%s' "CONFIRMED_REMOVED"
              printf -v "$removed_var" '%s' "true"
              echo "==> 自建资产 ${asset_name} (assetId=${created_id}) 已不存在，无需删除。" >&2
            else
              printf -v "$cleanup_state_var" '%s' "UNKNOWN"
              echo "警告：按资产 ID (${created_id}) 删除自建资产 ${asset_name} 结果未知（服务端可能已删除但响应丢失），将在恢复备份前向 Release ${PRE_RELEASE_DATABASE_ID} 重新核查：${del_created_out}" >&2
            fi
          }

          cleanup_created_asset_by_id "$OUT_APK_NAME" "$CREATED_APK_ASSET_DB_ID" CREATED_APK_CLEANUP_STATE removed_our_apk
          cleanup_created_asset_by_id "$OUT_SHA_NAME" "$CREATED_SHA_ASSET_DB_ID" CREATED_SHA_CLEANUP_STATE removed_our_sha

          # 3. 若刚清理过自建资产，则恢复备份前再次查询确认 PRE_RELEASE_DATABASE_ID 身份、核查 UNKNOWN 清理状态及槽位占位情况
          local post_del_gh_view_output="$cur_gh_view_output"
          if [[ "$deleted_any_created" == "true" ]]; then
            if ! query_verified_release_json "恢复备份前复检" post_del_gh_view_output; then
              if [[ "$CREATED_APK_CLEANUP_STATE" == "UNKNOWN" && "$CREATED_APK_ASSET_DB_ID" =~ ^[0-9]+$ ]]; then
                echo "手动删除命令：gh api -X DELETE --hostname ${TARGET_GH_HOST} repos/${TARGET_GH_OWNER_REPO}/releases/assets/${CREATED_APK_ASSET_DB_ID}" >&2
              fi
              if [[ "$CREATED_SHA_CLEANUP_STATE" == "UNKNOWN" && "$CREATED_SHA_ASSET_DB_ID" =~ ^[0-9]+$ ]]; then
                echo "手动删除命令：gh api -X DELETE --hostname ${TARGET_GH_HOST} repos/${TARGET_GH_OWNER_REPO}/releases/assets/${CREATED_SHA_ASSET_DB_ID}" >&2
              fi
              ROLLBACK_HAD_ERROR=true
              return 0
            fi
          fi

          reconcile_created_asset_cleanup_state() {
            local asset_name="$1"
            local created_id="$2"
            local cleanup_state_var="$3"
            local removed_var="$4"
            local release_json="$5"

            local cur_state="${!cleanup_state_var}"
            [[ "$cur_state" != "UNKNOWN" ]] && return 0

            if parse_release_json "hasAssetByDatabaseId" "$release_json" "$created_id" >/dev/null 2>&1; then
              printf -v "$cleanup_state_var" '%s' "STILL_PRESENT"
              printf -v "$removed_var" '%s' "false"
              ROLLBACK_HAD_ERROR=true
              echo "警告：状态核查确认自建资产 ${asset_name} (assetId=${created_id}) 仍残留在 Release ${PRE_RELEASE_DATABASE_ID} 上，无法自动恢复备份，已标记待人工核查！" >&2
              echo "手动删除命令：gh api -X DELETE --hostname ${TARGET_GH_HOST} repos/${TARGET_GH_OWNER_REPO}/releases/assets/${created_id}" >&2
            else
              local cur_name_count
              cur_name_count="$(parse_release_json "assetCountByName" "$release_json" "$asset_name" 2>/dev/null || echo -1)"
              if [[ "$cur_name_count" == "0" ]] && ! release_json_has_asset "$release_json" "$asset_name"; then
                printf -v "$cleanup_state_var" '%s' "CONFIRMED_REMOVED"
                printf -v "$removed_var" '%s' "true"
                echo "==> 状态核查确认：自建资产 ${asset_name} (assetId=${created_id}) 已在服务端被删除且文件名槽位空闲，继续按验证备份定向恢复至 Release ${PRE_RELEASE_DATABASE_ID}。" >&2
              else
                printf -v "$cleanup_state_var" '%s' "SLOT_OCCUPIED"
                printf -v "$removed_var" '%s' "false"
                ROLLBACK_HAD_ERROR=true
                echo "警告：状态核查发现自建资产 ${asset_name} (assetId=${created_id}) 已不存在，但同名槽位已被其他资产占用（count=${cur_name_count}），严禁覆盖，已标记待人工核查！" >&2
              fi
            fi
          }

          reconcile_created_asset_cleanup_state "$OUT_APK_NAME" "$CREATED_APK_ASSET_DB_ID" CREATED_APK_CLEANUP_STATE removed_our_apk "$post_del_gh_view_output"
          reconcile_created_asset_cleanup_state "$OUT_SHA_NAME" "$CREATED_SHA_ASSET_DB_ID" CREATED_SHA_CLEANUP_STATE removed_our_sha "$post_del_gh_view_output"

          restore_backup_asset_by_release_id() {
            local asset_name="$1"
            local encoded_name="$2"
            local existed_before="$3"
            local delete_state="$4"
            local removed_our="$5"
            local created_id="$6"
            local expected_backup_sha="$7"
            local expected_pre_digest="$8"
            local restored_id_var_name="$9"

            if [[ "$existed_before" == "true" && "$delete_state" == "CONFIRMED_DELETED" ]]; then
              if [[ "$removed_our" != "true" ]]; then
                ROLLBACK_HAD_ERROR=true
                echo "警告：自建资产 ${asset_name} (assetId=${created_id}) 未能清理，跳过恢复备份。" >&2
                return 0
              fi
              if release_json_has_asset "$post_del_gh_view_output" "$asset_name"; then
                ROLLBACK_HAD_ERROR=true
                echo "警告：Release ${PRE_RELEASE_DATABASE_ID} 上已存在第三方或未记录归属的资产 ${asset_name}，严禁覆盖或删除，跳过自动恢复，请手动核查！" >&2
                return 0
              fi
              local backup_path="${BACKUP_DIR}/${asset_name}"
              if [[ ! -f "$backup_path" || ! -s "$backup_path" ]]; then
                ROLLBACK_HAD_ERROR=true
                echo "警告：本地备份文件 ${backup_path} 缺失或为空，无法自动恢复！" >&2
                return 0
              fi
              local cur_backup_sha
              cur_backup_sha="$(compute_sha256_hex "$backup_path")"
              if [[ -z "$expected_backup_sha" || "$cur_backup_sha" != "$expected_backup_sha" ]]; then
                ROLLBACK_HAD_ERROR=true
                echo "警告：本地备份文件 ${backup_path} 的 SHA-256 (${cur_backup_sha}) 与备份时快照 (${expected_backup_sha:-empty}) 不一致，拒绝上传被篡改备份！" >&2
                return 0
              fi
              if [[ "$expected_pre_digest" =~ ^[0-9a-f]{64}$ && "$cur_backup_sha" != "$expected_pre_digest" ]]; then
                ROLLBACK_HAD_ERROR=true
                echo "警告：本地备份文件 ${backup_path} 的 SHA-256 (${cur_backup_sha}) 与远端旧资产 digest (${expected_pre_digest}) 不一致，拒绝恢复！" >&2
                return 0
              fi
              echo "==> 正在按 Release ID (${PRE_RELEASE_DATABASE_ID}) 定向恢复旧版备份资产：${asset_name}" >&2
              local restore_out=""
              local restore_err_log="${RELEASE_STAGE_DIR}/restore_err.log"
              : > "$restore_err_log"
              if restore_out="$(run_gh api -X POST --hostname "$TARGET_GH_HOST" \
                  -H "Content-Type: application/octet-stream" \
                  --input "$backup_path" \
                  "${RELEASE_UPLOAD_BASE_URL}?name=${encoded_name}" 2>"$restore_err_log")"; then
                local restored_id=""
                restored_id="$(parse_uploaded_asset_id "$restore_out" 2>/dev/null || true)"
                if [[ ! "$restored_id" =~ ^[0-9]+$ ]]; then
                  ROLLBACK_HAD_ERROR=true
                  echo "警告：恢复旧版备份资产 ${asset_name} 后未能解析出新建资产的数字 ID，待人工核查！" >&2
                else
                  printf -v "$restored_id_var_name" '%s' "$restored_id"
                  echo "==> 已定向恢复旧版备份资产至 Release ID ${PRE_RELEASE_DATABASE_ID}：${asset_name} (assetId=${restored_id})" >&2
                fi
              else
                ROLLBACK_HAD_ERROR=true
                echo "警告：定向恢复旧版备份资产 ${asset_name} 至 Release ID ${PRE_RELEASE_DATABASE_ID} 失败：$(cat "$restore_err_log" 2>/dev/null || true) ${restore_out}" >&2
              fi
            elif [[ "$existed_before" != "true" && -z "$created_id" ]] && release_json_has_asset "$post_del_gh_view_output" "$asset_name"; then
              ROLLBACK_HAD_ERROR=true
              echo "警告：Release ${PRE_RELEASE_DATABASE_ID} 上存在新增同名资产 ${asset_name}，但本次上传未记录其自建资产 ID（严禁按文件名或 SHA-256 digest 猜测删除并发发布者的资产），已跳过自动删除，请手动核查！" >&2
            fi
          }

          restore_backup_asset_by_release_id \
            "$OUT_APK_NAME" "$ENCODED_APK_NAME" \
            "$APK_EXISTED_BEFORE" "$APK_DELETE_STATE" "$removed_our_apk" \
            "$CREATED_APK_ASSET_DB_ID" "$BACKUP_APK_SHA256" "$PRE_APK_DIGEST" \
            RESTORED_APK_ASSET_DB_ID

          restore_backup_asset_by_release_id \
            "$OUT_SHA_NAME" "$ENCODED_SHA_NAME" \
            "$SHA_EXISTED_BEFORE" "$SHA_DELETE_STATE" "$removed_our_sha" \
            "$CREATED_SHA_ASSET_DB_ID" "$BACKUP_SHA_SHA256" "$PRE_SHA_DIGEST" \
            RESTORED_SHA_ASSET_DB_ID

          # 4. 回滚后最终状态复核：必须再次查询 PRE_RELEASE_DATABASE_ID 并对每个期望资产完成密码学 SHA-256 校验（缺失 sha256 digest 时按资产 ID 下载校验）
          if [[ "$ROLLBACK_HAD_ERROR" == "true" || "$APK_DELETE_STATE" == "UNKNOWN" || "$SHA_DELETE_STATE" == "UNKNOWN" || "$CREATED_APK_CLEANUP_STATE" == "UNKNOWN" || "$CREATED_SHA_CLEANUP_STATE" == "UNKNOWN" ]]; then
            return 0
          fi

          local final_gh_view_output=""
          if ! query_verified_release_json "回滚后最终状态复核" final_gh_view_output; then
            ROLLBACK_HAD_ERROR=true
            return 0
          fi

          if [[ "$CREATED_APK_ASSET_DB_ID" =~ ^[0-9]+$ ]] && \
             parse_release_json "hasAssetByDatabaseId" "$final_gh_view_output" "$CREATED_APK_ASSET_DB_ID" >/dev/null 2>&1; then
            ROLLBACK_HAD_ERROR=true
            echo "警告（回滚后最终状态复核）：自建孤儿资产 ${OUT_APK_NAME} (assetId=${CREATED_APK_ASSET_DB_ID}) 仍残留在 Release ${PRE_RELEASE_DATABASE_ID} 上！" >&2
            return 0
          fi
          if [[ "$CREATED_SHA_ASSET_DB_ID" =~ ^[0-9]+$ ]] && \
             parse_release_json "hasAssetByDatabaseId" "$final_gh_view_output" "$CREATED_SHA_ASSET_DB_ID" >/dev/null 2>&1; then
            ROLLBACK_HAD_ERROR=true
            echo "警告（回滚后最终状态复核）：自建孤儿资产 ${OUT_SHA_NAME} (assetId=${CREATED_SHA_ASSET_DB_ID}) 仍残留在 Release ${PRE_RELEASE_DATABASE_ID} 上！" >&2
            return 0
          fi

          local FINAL_VERIFY_DID_DOWNLOAD=false

          verify_final_asset_slot() {
            local asset_name="$1"
            local existed_before="$2"
            local delete_state="$3"
            local pre_asset_id="$4"
            local restored_asset_id="$5"
            local expected_backup_sha="$6"

            if [[ "$existed_before" == "true" ]]; then
              local expected_id=""
              if [[ "$delete_state" == "CONFIRMED_DELETED" ]]; then
                expected_id="$restored_asset_id"
              else
                expected_id="$pre_asset_id"
              fi
              if [[ ! "$expected_id" =~ ^[0-9]+$ ]]; then
                echo "警告（回滚后最终状态复核）：资产 ${asset_name} 缺少期望的数字资产 ID，无法确认回滚完成！" >&2
                return 1
              fi
              if [[ ! "$expected_backup_sha" =~ ^[0-9a-f]{64}$ ]]; then
                echo "警告（回滚后最终状态复核）：资产 ${asset_name} 缺少有效的本地备份 SHA-256 摘要，无法确认回滚完成！" >&2
                return 1
              fi
              local final_count final_id final_digest
              final_count="$(parse_release_json "assetCountByName" "$final_gh_view_output" "$asset_name" 2>/dev/null || echo 0)"
              final_id="$(parse_release_json "assetDatabaseId" "$final_gh_view_output" "$asset_name" 2>/dev/null || true)"
              final_digest="$(parse_release_json "assetDigestByDatabaseId" "$final_gh_view_output" "$expected_id" 2>/dev/null || true)"
              if [[ "$final_count" != "1" || "$final_id" != "$expected_id" ]]; then
                echo "警告（回滚后最终状态复核）：资产 ${asset_name} 当前状态不匹配（count=${final_count}, actualId=${final_id:-missing}, expectedId=${expected_id}）！" >&2
                return 1
              fi
              if [[ "$final_digest" =~ ^[0-9a-f]{64}$ ]]; then
                if [[ "$final_digest" != "$expected_backup_sha" ]]; then
                  echo "警告（回滚后最终状态复核）：资产 ${asset_name} (assetId=${final_id}) 远端 sha256 digest (${final_digest}) 与备份 SHA-256 (${expected_backup_sha}) 不一致！" >&2
                  return 1
                fi
              else
                FINAL_VERIFY_DID_DOWNLOAD=true
                echo "==> 回滚后最终状态复核：Release 元数据未提供资产 ${asset_name} (assetId=${final_id}) 的有效 sha256 digest，正在按资产 ID 下载复核内容哈希..." >&2
                local verify_tmp_file=""
                local verify_err_log="${RELEASE_STAGE_DIR}/verify_asset_${final_id}.err"
                verify_tmp_file="$(mktemp "${RELEASE_STAGE_DIR}/verify-asset-${final_id}.XXXXXX")"
                : > "$verify_err_log"
                if ! run_gh api --hostname "$TARGET_GH_HOST" \
                    -H "Accept: application/octet-stream" \
                    "repos/${TARGET_GH_OWNER_REPO}/releases/assets/${final_id}" \
                    > "$verify_tmp_file" 2>"$verify_err_log"; then
                  local verify_err_msg=""
                  verify_err_msg="$(cat "$verify_err_log" 2>/dev/null || true)"
                  rm -f "$verify_tmp_file" "$verify_err_log"
                  echo "警告（回滚后最终状态复核）：按资产 ID (${final_id}) 下载复核 ${asset_name} 失败：${verify_err_msg}" >&2
                  return 1
                fi
                rm -f "$verify_err_log"
                if [[ ! -f "$verify_tmp_file" || ! -s "$verify_tmp_file" ]]; then
                  rm -f "$verify_tmp_file"
                  echo "警告（回滚后最终状态复核）：按资产 ID (${final_id}) 下载复核 ${asset_name} 为空，无法确认内容完整性！" >&2
                  return 1
                fi
                local downloaded_sha=""
                downloaded_sha="$(compute_sha256_hex "$verify_tmp_file")"
                rm -f "$verify_tmp_file"
                if [[ "$downloaded_sha" != "$expected_backup_sha" ]]; then
                  echo "警告（回滚后最终状态复核）：按资产 ID (${final_id}) 下载复核 ${asset_name} 内容 SHA-256 (${downloaded_sha}) 与备份 SHA-256 (${expected_backup_sha}) 不一致！" >&2
                  return 1
                fi
                echo "==> 回滚后最终状态复核：按资产 ID (${final_id}) 下载复核 ${asset_name} SHA-256 一致 (${downloaded_sha})。" >&2
              fi
            else
              if release_json_has_asset "$final_gh_view_output" "$asset_name"; then
                echo "警告（回滚后最终状态复核）：上传前不存在的资产 ${asset_name} 仍出现在 Release ${PRE_RELEASE_DATABASE_ID} 上！" >&2
                return 1
              fi
            fi
            return 0
          }

          if ! verify_final_asset_slot "$OUT_APK_NAME" "$APK_EXISTED_BEFORE" "$APK_DELETE_STATE" \
                "$PRE_APK_ASSET_DB_ID" "$RESTORED_APK_ASSET_DB_ID" "$BACKUP_APK_SHA256"; then
            ROLLBACK_HAD_ERROR=true
            return 0
          fi
          if ! verify_final_asset_slot "$OUT_SHA_NAME" "$SHA_EXISTED_BEFORE" "$SHA_DELETE_STATE" \
                "$PRE_SHA_ASSET_DB_ID" "$RESTORED_SHA_ASSET_DB_ID" "$BACKUP_SHA_SHA256"; then
            ROLLBACK_HAD_ERROR=true
            return 0
          fi

          if [[ "$FINAL_VERIFY_DID_DOWNLOAD" == "true" ]]; then
            local post_dl_gh_view_output=""
            if ! query_verified_release_json "回滚后终态槽位复核" post_dl_gh_view_output; then
              ROLLBACK_HAD_ERROR=true
              return 0
            fi
            if [[ "$CREATED_APK_ASSET_DB_ID" =~ ^[0-9]+$ ]] && \
               parse_release_json "hasAssetByDatabaseId" "$post_dl_gh_view_output" "$CREATED_APK_ASSET_DB_ID" >/dev/null 2>&1; then
              ROLLBACK_HAD_ERROR=true
              echo "警告（回滚后终态槽位复核）：自建孤儿资产 ${OUT_APK_NAME} (assetId=${CREATED_APK_ASSET_DB_ID}) 仍残留在 Release ${PRE_RELEASE_DATABASE_ID} 上！" >&2
              return 0
            fi
            if [[ "$CREATED_SHA_ASSET_DB_ID" =~ ^[0-9]+$ ]] && \
               parse_release_json "hasAssetByDatabaseId" "$post_dl_gh_view_output" "$CREATED_SHA_ASSET_DB_ID" >/dev/null 2>&1; then
              ROLLBACK_HAD_ERROR=true
              echo "警告（回滚后终态槽位复核）：自建孤儿资产 ${OUT_SHA_NAME} (assetId=${CREATED_SHA_ASSET_DB_ID}) 仍残留在 Release ${PRE_RELEASE_DATABASE_ID} 上！" >&2
              return 0
            fi

            verify_post_download_rollback_slot() {
              local asset_name="$1"
              local existed_before="$2"
              local delete_state="$3"
              local pre_asset_id="$4"
              local restored_asset_id="$5"
              local expected_backup_sha="$6"

              if [[ "$existed_before" == "true" ]]; then
                local expected_id=""
                if [[ "$delete_state" == "CONFIRMED_DELETED" ]]; then
                  expected_id="$restored_asset_id"
                else
                  expected_id="$pre_asset_id"
                fi
                local post_count post_id post_digest
                post_count="$(parse_release_json "assetCountByName" "$post_dl_gh_view_output" "$asset_name" 2>/dev/null || echo 0)"
                post_id="$(parse_release_json "assetDatabaseId" "$post_dl_gh_view_output" "$asset_name" 2>/dev/null || true)"
                post_digest="$(parse_release_json "assetDigestByDatabaseId" "$post_dl_gh_view_output" "$expected_id" 2>/dev/null || true)"
                if [[ "$post_count" != "1" || "$post_id" != "$expected_id" ]]; then
                  echo "警告（回滚后终态槽位复核）：资产 ${asset_name} 在下载复核后槽位发生漂移或丢失（count=${post_count}, actualId=${post_id:-missing}, expectedId=${expected_id}）！" >&2
                  return 1
                fi
                if [[ "$post_digest" =~ ^[0-9a-f]{64}$ && "$post_digest" != "$expected_backup_sha" ]]; then
                  echo "警告（回滚后终态槽位复核）：资产 ${asset_name} (assetId=${post_id}) 远端 sha256 digest (${post_digest}) 与备份 SHA-256 (${expected_backup_sha}) 不一致！" >&2
                  return 1
                fi
              else
                if release_json_has_asset "$post_dl_gh_view_output" "$asset_name"; then
                  echo "警告（回滚后终态槽位复核）：上传前不存在的资产 ${asset_name} 在下载复核后仍出现在 Release ${PRE_RELEASE_DATABASE_ID} 上！" >&2
                  return 1
                fi
              fi
              return 0
            }

            if ! verify_post_download_rollback_slot "$OUT_APK_NAME" "$APK_EXISTED_BEFORE" "$APK_DELETE_STATE" \
                  "$PRE_APK_ASSET_DB_ID" "$RESTORED_APK_ASSET_DB_ID" "$BACKUP_APK_SHA256"; then
              ROLLBACK_HAD_ERROR=true
              return 0
            fi
            if ! verify_post_download_rollback_slot "$OUT_SHA_NAME" "$SHA_EXISTED_BEFORE" "$SHA_DELETE_STATE" \
                  "$PRE_SHA_ASSET_DB_ID" "$RESTORED_SHA_ASSET_DB_ID" "$BACKUP_SHA_SHA256"; then
              ROLLBACK_HAD_ERROR=true
              return 0
            fi
          fi

          ROLLBACK_VERIFIED=true
        }

        ROLLBACK_HAD_ERROR=false
        ROLLBACK_VERIFIED=false
        rollback_replace_assets

        if [[ ${#BACKUP_FILES[@]} -gt 0 ]]; then
          echo "手动恢复指引（请先核实 Release ${TAG_NAME} 仍对应 Release ID ${PRE_RELEASE_DATABASE_ID}，本地备份保留于 ${BACKUP_DIR}）：" >&2
          for bf in "${BACKUP_FILES[@]}"; do
            local_bf_name="$(basename "$bf")"
            local_bf_encoded="$(url_encode_query_value "$local_bf_name")"
            echo "  gh api -X POST --hostname ${TARGET_GH_HOST} -H 'Content-Type: application/octet-stream' --input '${bf}' '${RELEASE_UPLOAD_BASE_URL}?name=${local_bf_encoded}'" >&2
          done
        fi
        if [[ "$ROLLBACK_VERIFIED" == "true" ]]; then
          echo "回滚完成：已按 Release ID (${PRE_RELEASE_DATABASE_ID}) 与自建 Asset ID 复核最终资产集合与上传前一致（本地备份保留于：${BACKUP_DIR:-无}）。" >&2
        else
          echo "警告：回滚状态待人工核查！部分或全部回滚/复核步骤跳过或失败，请按上述命令核查并手动恢复（备份路径：${BACKUP_DIR:-无}）。" >&2
        fi
        exit 1
      fi

      # ---- 上传成功后、删除本地备份与宣告完成前的单请求原子 GraphQL 终态联合核查 ----
      if ! verify_release_final_state_atomic \
          "$TARGET_GH_HOST" "$TARGET_GH_OWNER_REPO" \
          "$LOCKED_TAG_OUTER_OID" \
          "$PRE_RELEASE_DATABASE_ID" "$PRE_RELEASE_NODE_ID" \
          "$CREATED_APK_ASSET_DB_ID" "$CREATED_APK_ASSET_NODE_ID" \
          "$CREATED_SHA_ASSET_DB_ID" "$CREATED_SHA_ASSET_NODE_ID"; then
        if [[ ${#BACKUP_FILES[@]} -gt 0 ]]; then
          echo "手动核查与恢复指引（请先核实 Release ${TAG_NAME} 仍对应 Release ID ${PRE_RELEASE_DATABASE_ID}，本地备份完整保留于 ${BACKUP_DIR}）：" >&2
          for bf in "${BACKUP_FILES[@]}"; do
            local_bf_name="$(basename "$bf")"
            local_bf_encoded="$(url_encode_query_value "$local_bf_name")"
            echo "  gh api -X POST --hostname ${TARGET_GH_HOST} -H 'Content-Type: application/octet-stream' --input '${bf}' '${RELEASE_UPLOAD_BASE_URL}?name=${local_bf_encoded}'" >&2
          done
        fi
        echo "警告：发版终态核查失败，待人工核查！Release ${TAG_NAME} (releaseId=${PRE_RELEASE_DATABASE_ID}) 终态资产状态异常或未通过完整性复核（本地备份保留于：${BACKUP_DIR:-无}）。" >&2
        exit 1
      fi

      if [[ -n "$BACKUP_DIR" && -d "$BACKUP_DIR" ]]; then
        rm -rf "$BACKUP_DIR"
        rmdir "$PROJECT_ROOT/dist/.release-backup" 2>/dev/null || true
      fi
    else
      CREATE_NOTES_FILE=""
      if [[ -n "$NOTES_FILE" && -f "$NOTES_FILE" ]]; then
        CREATE_NOTES_FILE="$NOTES_FILE"
      else
        EXTRACTED_NOTES="$(extract_changelog_notes "$RAW_VER" || true)"
        if [[ -n "${EXTRACTED_NOTES// /}" ]]; then
          TEMP_NOTES="$(mktemp)"
          printf "%s\n" "$EXTRACTED_NOTES" > "$TEMP_NOTES"
          CREATE_NOTES_FILE="$TEMP_NOTES"
        fi
      fi

      verify_staged_sha256 "创建 Release 前最终复检" "$STAGED_APK" "$STAGED_SHA"
      verify_release_tag_integrity "创建 Release 前标签核查" "$TAG_NAME" "$BUILD_COMMIT" "true"

      CREATE_GH_HOST=""
      CREATE_GH_OWNER_REPO=""
      if [[ -n "$PINNED_GH_OWNER_REPO" ]]; then
        CREATE_GH_OWNER_REPO="$PINNED_GH_OWNER_REPO"
        CREATE_GH_HOST="${PINNED_GH_HOST:-github.com}"
      else
        REPO_VIEW_JSON=""
        if ! REPO_VIEW_JSON="$(run_gh repo view --json nameWithOwner,url ${GH_REPO_ARGS[@]+"${GH_REPO_ARGS[@]}"} 2>&1)"; then
          echo "错误：无法解析目标 GitHub 仓库（origin 非远程托管地址且未配置 GH_REPO），已中止创建 Release：${REPO_VIEW_JSON}" >&2
          exit 1
        fi
        DISCOVERED_REPO_INFO="$(parse_repo_view_json "$REPO_VIEW_JSON" 2>/dev/null || true)"
        if [[ -z "$DISCOVERED_REPO_INFO" ]]; then
          echo "错误：解析目标 GitHub 仓库信息失败，无法安全通过 REST API 创建 Release！" >&2
          exit 1
        fi
        DISCOVERED_GH_HOST=""
        DISCOVERED_GH_OWNER_REPO=""
        IFS='|' read -r DISCOVERED_GH_HOST DISCOVERED_GH_OWNER_REPO <<<"$DISCOVERED_REPO_INFO"
        if [[ -n "$PINNED_GH_HOST" && -n "$DISCOVERED_GH_HOST" && "$DISCOVERED_GH_HOST" != "$PINNED_GH_HOST" ]]; then
          echo "错误：仓库元数据主机 (${DISCOVERED_GH_HOST}) 与锁定主机 (${PINNED_GH_HOST}) 不一致，已中止创建 Release！" >&2
          exit 1
        fi
        CREATE_GH_HOST="${PINNED_GH_HOST:-${DISCOVERED_GH_HOST:-github.com}}"
        CREATE_GH_OWNER_REPO="$DISCOVERED_GH_OWNER_REPO"
      fi

      if [[ -z "$CREATE_GH_HOST" || -z "$CREATE_GH_OWNER_REPO" ]]; then
        echo "错误：无法确定创建 Release 的目标主机与仓库 (${CREATE_GH_HOST:-missing}/${CREATE_GH_OWNER_REPO:-missing})，已中止发布！" >&2
        exit 1
      fi

      CREATE_PAYLOAD_FILE="${RELEASE_STAGE_DIR}/create_release_payload.json"
      if ! build_create_release_payload_json \
          "$CREATE_PAYLOAD_FILE" \
          "$TAG_NAME" \
          "$BUILD_COMMIT" \
          "PureStream ${TAG_NAME}" \
          "$IS_PRERELEASE" \
          "$CREATE_NOTES_FILE" \
          "true"; then
        echo "错误：构造创建草稿 Release ${TAG_NAME} 的 JSON 请求体失败！" >&2
        exit 1
      fi

      [[ -n "$TEMP_NOTES" && -f "$TEMP_NOTES" ]] && rm -f "$TEMP_NOTES"
      TEMP_NOTES=""

      echo "==> 正在通过 GitHub REST API 先创建草稿 Release ${TAG_NAME}（上传并核验全部资产后再发布）..."
      CREATE_RELEASE_RESP=""
      CREATE_ERR_LOG="${RELEASE_STAGE_DIR}/create_release_err.log"
      : > "$CREATE_ERR_LOG"
      if ! CREATE_RELEASE_RESP="$(run_gh api -X POST --hostname "$CREATE_GH_HOST" \
          -H "Accept: application/vnd.github+json" \
          "repos/${CREATE_GH_OWNER_REPO}/releases" \
          --input "$CREATE_PAYLOAD_FILE" 2>"$CREATE_ERR_LOG")"; then
        echo "错误：通过 GitHub REST API 创建草稿 Release ${TAG_NAME} 失败：$(cat "$CREATE_ERR_LOG" 2>/dev/null || true) ${CREATE_RELEASE_RESP}" >&2
        exit 1
      fi

      CREATED_RELEASE_DB_ID="$(parse_created_release_json "databaseId" "$CREATE_RELEASE_RESP" 2>/dev/null || true)"
      CREATED_RELEASE_NODE_ID="$(parse_created_release_json "nodeId" "$CREATE_RELEASE_RESP" 2>/dev/null || true)"
      CREATED_RELEASE_IS_DRAFT="$(parse_created_release_json "isDraft" "$CREATE_RELEASE_RESP" 2>/dev/null || echo "unknown")"
      CREATED_RELEASE_TAG_NAME="$(parse_created_release_json "tagName" "$CREATE_RELEASE_RESP" 2>/dev/null || true)"
      CREATED_RELEASE_TARGET_COMMITISH="$(parse_created_release_json "targetCommitish" "$CREATE_RELEASE_RESP" 2>/dev/null || true)"
      CREATED_RELEASE_RAW_UPLOAD_URL="$(parse_created_release_json "uploadUrl" "$CREATE_RELEASE_RESP" 2>/dev/null || true)"
      CREATED_RELEASE_API_URL="$(parse_created_release_json "apiUrl" "$CREATE_RELEASE_RESP" 2>/dev/null || true)"
      CREATED_RELEASE_HTML_URL="$(parse_created_release_json "releaseUrl" "$CREATE_RELEASE_RESP" 2>/dev/null || true)"

      if [[ ! "$CREATED_RELEASE_DB_ID" =~ ^[0-9]+$ || -z "$CREATED_RELEASE_NODE_ID" ]]; then
        echo "错误：创建草稿 Release ${TAG_NAME} 响应缺少有效的数字 databaseId (${CREATED_RELEASE_DB_ID:-missing}) 或 node_id (${CREATED_RELEASE_NODE_ID:-missing})，已中止上传！" >&2
        exit 1
      fi

      report_failed_draft_release_for_manual_check() {
        local reason="$1"
        echo "==> ${reason}：GitHub REST DELETE 接口不支持 If-Draft 原子前置条件，禁止自动删除远端 Release；正在执行只读状态核查 (releaseId=${CREATED_RELEASE_DB_ID}, nodeId=${CREATED_RELEASE_NODE_ID})..." >&2
        local inspect_resp=""
        local inspect_err_log="${RELEASE_STAGE_DIR}/inspect_failed_draft_err.log"
        : > "$inspect_err_log"
        if inspect_resp="$(run_gh api --hostname "$CREATE_GH_HOST" \
            -H "Accept: application/vnd.github+json" \
            "repos/${CREATE_GH_OWNER_REPO}/releases/${CREATED_RELEASE_DB_ID}" 2>"$inspect_err_log")"; then
          rm -f "$inspect_err_log"
          local live_db_id live_node_id live_is_draft live_tag_name live_url
          live_db_id="$(parse_created_release_json "databaseId" "$inspect_resp" 2>/dev/null || true)"
          live_node_id="$(parse_created_release_json "nodeId" "$inspect_resp" 2>/dev/null || true)"
          live_is_draft="$(parse_created_release_json "isDraft" "$inspect_resp" 2>/dev/null || echo "unknown")"
          live_tag_name="$(parse_created_release_json "tagName" "$inspect_resp" 2>/dev/null || true)"
          live_url="$(parse_created_release_json "releaseUrl" "$inspect_resp" 2>/dev/null || true)"

          if [[ "$live_db_id" != "$CREATED_RELEASE_DB_ID" || "$live_node_id" != "$CREATED_RELEASE_NODE_ID" ]]; then
            echo "警告 [UNKNOWN]：只读核查发现远端 Release 对象身份与本次草稿不一致（expected: databaseId=${CREATED_RELEASE_DB_ID}, nodeId=${CREATED_RELEASE_NODE_ID}; live: databaseId=${live_db_id:-unknown}, nodeId=${live_node_id:-unknown}, tagName=${live_tag_name:-<missing>}, draft=${live_is_draft}），已安全保留远端对象且未执行 DELETE！" >&2
            echo "手动核查命令：gh api --hostname ${CREATE_GH_HOST} repos/${CREATE_GH_OWNER_REPO}/releases/${CREATED_RELEASE_DB_ID}" >&2
          elif [[ "$live_tag_name" != "$TAG_NAME" ]]; then
            echo "严重警告 [UNKNOWN]：只读核查发现远端 Release 标签缺失或漂移（tag_drift: expectedTag=${TAG_NAME}, liveTag=${live_tag_name:-<missing>}, draft=${live_is_draft}），已安全保留远端对象且未执行自动 DELETE，请立即人工核查（严禁盲目删除）：" >&2
            echo "  databaseId=${live_db_id} | nodeId=${live_node_id} | expectedTag=${TAG_NAME} | liveTag=${live_tag_name:-<missing>} | draft=${live_is_draft} | url=${live_url:-unknown}" >&2
            echo "  人工核查命令：gh api --hostname ${CREATE_GH_HOST} repos/${CREATE_GH_OWNER_REPO}/releases/${CREATED_RELEASE_DB_ID}" >&2
          elif [[ "$live_is_draft" == "false" ]]; then
            echo "严重警告：检测到 Release 已被并发发布（draft=false），严禁自动删除已发布的 Release！" >&2
            echo "  databaseId=${live_db_id} | nodeId=${live_node_id} | tagName=${live_tag_name} | draft=false | url=${live_url:-unknown}" >&2
            echo "请立即人工核查该已发布 Release 及其资产完整性（严禁盲目删除）：" >&2
            echo "  gh api --hostname ${CREATE_GH_HOST} repos/${CREATE_GH_OWNER_REPO}/releases/${CREATED_RELEASE_DB_ID}" >&2
          elif [[ "$live_is_draft" == "true" ]]; then
            echo "==> 只读核查确认远端对象仍为私有未发布草稿（draft=true，不对外公开可见），已安全保留草稿且未执行自动 DELETE：" >&2
            echo "  databaseId=${live_db_id} | nodeId=${live_node_id} | tagName=${live_tag_name} | draft=true" >&2
            echo "如需人工清理该未发布草稿，请在确认其仍为 draft=true 后手动执行：" >&2
            echo "  gh api -X DELETE --hostname ${CREATE_GH_HOST} repos/${CREATE_GH_OWNER_REPO}/releases/${CREATED_RELEASE_DB_ID}" >&2
          else
            echo "警告 [UNKNOWN]：只读核查无法确认远端 Release 的草稿状态（databaseId=${live_db_id:-unknown}, nodeId=${live_node_id:-unknown}, tagName=${live_tag_name:-<missing>}, draft=${live_is_draft}），已安全保留远端对象且未执行 DELETE！" >&2
            echo "手动核查命令：gh api --hostname ${CREATE_GH_HOST} repos/${CREATE_GH_OWNER_REPO}/releases/${CREATED_RELEASE_DB_ID}" >&2
          fi
        else
          local inspect_err_msg=""
          inspect_err_msg="$(cat "$inspect_err_log" 2>/dev/null || true)"
          rm -f "$inspect_err_log"
          echo "警告 [UNKNOWN]：只读核查远端 Release 状态失败（databaseId=${CREATED_RELEASE_DB_ID}, nodeId=${CREATED_RELEASE_NODE_ID}）：${inspect_err_msg} ${inspect_resp}" >&2
          echo "已安全保留远端对象且未执行自动 DELETE，请手动核查：" >&2
          echo "  gh api --hostname ${CREATE_GH_HOST} repos/${CREATE_GH_OWNER_REPO}/releases/${CREATED_RELEASE_DB_ID}" >&2
        fi
      }

      if [[ "$CREATED_RELEASE_IS_DRAFT" != "true" ]]; then
        echo "错误：创建的 Release ${TAG_NAME} (releaseId=${CREATED_RELEASE_DB_ID}) 不是草稿状态（draft=${CREATED_RELEASE_IS_DRAFT}），已拒绝在未完成草稿资产核验前上传资产！" >&2
        report_failed_draft_release_for_manual_check "创建草稿 Release 响应非草稿态"
        exit 1
      fi

      if [[ "$CREATED_RELEASE_TAG_NAME" != "$TAG_NAME" ]]; then
        echo "错误：创建的草稿 Release (releaseId=${CREATED_RELEASE_DB_ID}) 标签 (${CREATED_RELEASE_TAG_NAME:-missing}) 与目标标签 (${TAG_NAME}) 不一致，已中止上传！" >&2
        report_failed_draft_release_for_manual_check "草稿 Release 标签校验失败"
        exit 1
      fi
      if [[ "$CREATED_RELEASE_TARGET_COMMITISH" =~ ^[0-9a-fA-F]{40}$ ]]; then
        CREATED_TC_LC="$(printf '%s' "$CREATED_RELEASE_TARGET_COMMITISH" | tr '[:upper:]' '[:lower:]')"
        BUILD_COMMIT_LC="$(printf '%s' "$BUILD_COMMIT" | tr '[:upper:]' '[:lower:]')"
        if [[ "$CREATED_TC_LC" != "$BUILD_COMMIT_LC" ]]; then
          echo "错误：创建的草稿 Release ${TAG_NAME} (releaseId=${CREATED_RELEASE_DB_ID}) target_commitish (${CREATED_RELEASE_TARGET_COMMITISH}) 与构建锁定提交 (${BUILD_COMMIT}) 不一致！" >&2
          report_failed_draft_release_for_manual_check "草稿 Release target_commitish 校验失败"
          exit 1
        fi
      fi
      if [[ -z "$CREATED_RELEASE_RAW_UPLOAD_URL" ]]; then
        echo "错误：创建的草稿 Release ${TAG_NAME} (releaseId=${CREATED_RELEASE_DB_ID}) 响应缺少 upload_url，无法按 Release ID 绑定上传资产！" >&2
        report_failed_draft_release_for_manual_check "草稿 Release 缺少 upload_url"
        exit 1
      fi
      if ! validate_release_api_url_if_present "$CREATED_RELEASE_API_URL" "$CREATE_GH_HOST" "$CREATE_GH_OWNER_REPO" "$CREATED_RELEASE_DB_ID"; then
        report_failed_draft_release_for_manual_check "草稿 Release apiUrl 校验失败"
        exit 1
      fi
      if ! CREATED_UPLOAD_BASE_URL="$(resolve_and_validate_upload_base_url "$CREATED_RELEASE_RAW_UPLOAD_URL" "$CREATE_GH_HOST" "$CREATE_GH_OWNER_REPO" "$CREATED_RELEASE_DB_ID")"; then
        report_failed_draft_release_for_manual_check "草稿 Release uploadUrl 校验失败"
        exit 1
      fi

      echo "==> 已创建草稿 Release ${TAG_NAME} (releaseId=${CREATED_RELEASE_DB_ID}, nodeId=${CREATED_RELEASE_NODE_ID})"

      ENCODED_APK_NAME="$(url_encode_query_value "$OUT_APK_NAME")"
      ENCODED_SHA_NAME="$(url_encode_query_value "$OUT_SHA_NAME")"
      CREATE_UPLOAD_ERR_LOG="${RELEASE_STAGE_DIR}/create_upload_err.log"
      CREATED_APK_ASSET_DB_ID=""
      CREATED_APK_ASSET_NODE_ID=""
      CREATED_SHA_ASSET_DB_ID=""
      CREATED_SHA_ASSET_NODE_ID=""

      echo "==> 定向上传资产 ${OUT_APK_NAME} 至草稿 Release ID ${CREATED_RELEASE_DB_ID}..."
      APK_UPLOAD_RESP=""
      : > "$CREATE_UPLOAD_ERR_LOG"
      if ! APK_UPLOAD_RESP="$(run_gh api -X POST --hostname "$CREATE_GH_HOST" \
          -H "Content-Type: application/octet-stream" \
          --input "$STAGED_APK" \
          "${CREATED_UPLOAD_BASE_URL}?name=${ENCODED_APK_NAME}" 2>"$CREATE_UPLOAD_ERR_LOG")"; then
        echo "错误：向草稿 Release ID ${CREATED_RELEASE_DB_ID} 上传 ${OUT_APK_NAME} 失败：$(cat "$CREATE_UPLOAD_ERR_LOG" 2>/dev/null || true) ${APK_UPLOAD_RESP}" >&2
        report_failed_draft_release_for_manual_check "草稿 APK 上传失败"
        exit 1
      fi
      CREATED_APK_ASSET_DB_ID="$(parse_uploaded_asset_id "$APK_UPLOAD_RESP" 2>/dev/null || true)"
      if [[ ! "$CREATED_APK_ASSET_DB_ID" =~ ^[0-9]+$ ]]; then
        echo "错误：向草稿 Release ID ${CREATED_RELEASE_DB_ID} 上传 ${OUT_APK_NAME} 后未能解析新建资产数字 ID！" >&2
        report_failed_draft_release_for_manual_check "草稿 APK 资产 ID 解析失败"
        exit 1
      fi
      if ! CREATED_APK_ASSET_NODE_ID="$(resolve_uploaded_asset_node_id "$CREATE_GH_HOST" "$CREATE_GH_OWNER_REPO" "$OUT_APK_NAME" "$CREATED_APK_ASSET_DB_ID" "$APK_UPLOAD_RESP")"; then
        echo "错误：向草稿 Release ID ${CREATED_RELEASE_DB_ID} 上传 ${OUT_APK_NAME} (assetId=${CREATED_APK_ASSET_DB_ID}) 后未能解析或回查到资产 node_id，已中止发布！" >&2
        report_failed_draft_release_for_manual_check "草稿 APK 资产 node_id 绑定失败"
        exit 1
      fi
      echo "==> 已上传草稿资产 ${OUT_APK_NAME} (assetId=${CREATED_APK_ASSET_DB_ID}, nodeId=${CREATED_APK_ASSET_NODE_ID})"

      echo "==> 定向上传资产 ${OUT_SHA_NAME} 至草稿 Release ID ${CREATED_RELEASE_DB_ID}..."
      SHA_UPLOAD_RESP=""
      : > "$CREATE_UPLOAD_ERR_LOG"
      if ! SHA_UPLOAD_RESP="$(run_gh api -X POST --hostname "$CREATE_GH_HOST" \
          -H "Content-Type: application/octet-stream" \
          --input "$STAGED_SHA" \
          "${CREATED_UPLOAD_BASE_URL}?name=${ENCODED_SHA_NAME}" 2>"$CREATE_UPLOAD_ERR_LOG")"; then
        echo "错误：向草稿 Release ID ${CREATED_RELEASE_DB_ID} 上传 ${OUT_SHA_NAME} 失败（已上传草稿 APK assetId=${CREATED_APK_ASSET_DB_ID}）：$(cat "$CREATE_UPLOAD_ERR_LOG" 2>/dev/null || true) ${SHA_UPLOAD_RESP}" >&2
        report_failed_draft_release_for_manual_check "草稿 SHA-256 上传失败"
        exit 1
      fi
      CREATED_SHA_ASSET_DB_ID="$(parse_uploaded_asset_id "$SHA_UPLOAD_RESP" 2>/dev/null || true)"
      if [[ ! "$CREATED_SHA_ASSET_DB_ID" =~ ^[0-9]+$ ]]; then
        echo "错误：向草稿 Release ID ${CREATED_RELEASE_DB_ID} 上传 ${OUT_SHA_NAME} 后未能解析新建资产数字 ID！" >&2
        report_failed_draft_release_for_manual_check "草稿 SHA-256 资产 ID 解析失败"
        exit 1
      fi
      if ! CREATED_SHA_ASSET_NODE_ID="$(resolve_uploaded_asset_node_id "$CREATE_GH_HOST" "$CREATE_GH_OWNER_REPO" "$OUT_SHA_NAME" "$CREATED_SHA_ASSET_DB_ID" "$SHA_UPLOAD_RESP")"; then
        echo "错误：向草稿 Release ID ${CREATED_RELEASE_DB_ID} 上传 ${OUT_SHA_NAME} (assetId=${CREATED_SHA_ASSET_DB_ID}) 后未能解析或回查到资产 node_id，已中止发布！" >&2
        report_failed_draft_release_for_manual_check "草稿 SHA-256 资产 node_id 绑定失败"
        exit 1
      fi
      echo "==> 已上传草稿资产 ${OUT_SHA_NAME} (assetId=${CREATED_SHA_ASSET_DB_ID}, nodeId=${CREATED_SHA_ASSET_NODE_ID})"

      DRAFT_APK_VERIFIED_BY_DOWNLOAD="false"
      DRAFT_SHA_VERIFIED_BY_DOWNLOAD="false"

      # ---- 发布前草稿核验（严格先查本地/远端标签，再紧贴 PATCH {"draft":false} 执行最终草稿 GET 资产核验）----
      verify_draft_release_before_publish() {
        local draft_get_err_log="${RELEASE_STAGE_DIR}/draft_get_err.log"

        # 1. FIRST 核查本地与远端标签完整性（严禁在最终草稿 GET 与 PATCH {"draft":false} 之间插入 git ls-remote！）
        if ! ( verify_release_tag_integrity "发布草稿 Release 前标签核查" "$TAG_NAME" "$BUILD_COMMIT" "true" ); then
          return 1
        fi

        query_and_check_draft_once() {
          local phase_label="$1"
          local apk_dl_ok="$2"
          local sha_dl_ok="$3"
          local out_status_var="$4"

          local draft_resp=""
          : > "$draft_get_err_log"
          if ! draft_resp="$(run_gh api --hostname "$CREATE_GH_HOST" \
              -H "Accept: application/vnd.github+json" \
              "repos/${CREATE_GH_OWNER_REPO}/releases/${CREATED_RELEASE_DB_ID}" 2>"$draft_get_err_log")"; then
            local err_msg=""
            err_msg="$(cat "$draft_get_err_log" 2>/dev/null || true)"
            rm -f "$draft_get_err_log"
            echo "警告（${phase_label}）：按 Release ID (${CREATED_RELEASE_DB_ID}) 查询草稿 Release 状态失败：${err_msg} ${draft_resp}" >&2
            return 1
          fi
          rm -f "$draft_get_err_log"

          local parsed=""
          if ! parsed="$(verify_draft_release_rest_json \
              "$draft_resp" \
              "$phase_label" \
              "$TAG_NAME" \
              "$CREATED_RELEASE_DB_ID" \
              "$CREATED_RELEASE_NODE_ID" \
              "$OUT_APK_NAME" \
              "$CREATED_APK_ASSET_DB_ID" \
              "$CREATED_APK_ASSET_NODE_ID" \
              "$EXPECTED_NEW_APK_SIZE" \
              "$EXPECTED_NEW_APK_SHA256" \
              "$apk_dl_ok" \
              "$OUT_SHA_NAME" \
              "$CREATED_SHA_ASSET_DB_ID" \
              "$CREATED_SHA_ASSET_NODE_ID" \
              "$EXPECTED_NEW_SHA_SIZE" \
              "$EXPECTED_NEW_SHA_SHA256" \
              "$sha_dl_ok")"; then
            return 1
          fi
          local verified_draft_url=""
          verified_draft_url="$(parse_created_release_json "releaseUrl" "$draft_resp" 2>/dev/null || true)"
          if [[ -n "${verified_draft_url// /}" && ! "$verified_draft_url" =~ [[:space:]] ]]; then
            CREATED_RELEASE_HTML_URL="$verified_draft_url"
          fi
          printf -v "$out_status_var" '%s' "$parsed"
          return 0
        }

        download_and_verify_draft_asset_by_id() {
          local asset_name="$1"
          local asset_db_id="$2"
          local expected_size="$3"
          local expected_sha="$4"

          echo "==> 发布前草稿核验：草稿元数据未提供资产 ${asset_name} (assetId=${asset_db_id}) 的有效 sha256 digest，正在按资产 ID 下载复核字节大小与内容哈希..." >&2
          local verify_tmp_file=""
          local verify_err_log="${RELEASE_STAGE_DIR}/verify_draft_asset_${asset_db_id}.err"
          verify_tmp_file="$(mktemp "${RELEASE_STAGE_DIR}/verify-draft-asset-${asset_db_id}.XXXXXX")"
          : > "$verify_err_log"
          if ! run_gh api --hostname "$CREATE_GH_HOST" \
              -H "Accept: application/octet-stream" \
              "repos/${CREATE_GH_OWNER_REPO}/releases/assets/${asset_db_id}" \
              > "$verify_tmp_file" 2>"$verify_err_log"; then
            local verify_err_msg=""
            verify_err_msg="$(cat "$verify_err_log" 2>/dev/null || true)"
            rm -f "$verify_tmp_file" "$verify_err_log"
            echo "警告（发布前草稿核验）：按资产 ID (${asset_db_id}) 下载复核草稿资产 ${asset_name} 失败：${verify_err_msg}" >&2
            return 1
          fi
          rm -f "$verify_err_log"
          if [[ ! -f "$verify_tmp_file" || ! -s "$verify_tmp_file" ]]; then
            rm -f "$verify_tmp_file"
            echo "警告（发布前草稿核验）：按资产 ID (${asset_db_id}) 下载复核草稿资产 ${asset_name} 为空！" >&2
            return 1
          fi
          local downloaded_size=""
          downloaded_size="$(wc -c < "$verify_tmp_file" | tr -d '[:space:]')"
          if [[ ! "$expected_size" =~ ^[0-9]+$ || "$downloaded_size" != "$expected_size" ]]; then
            rm -f "$verify_tmp_file"
            echo "警告（发布前草稿核验）：按资产 ID (${asset_db_id}) 下载复核草稿资产 ${asset_name} 字节大小 (${downloaded_size:-missing}) 与上传产物大小 (${expected_size:-missing}) 不一致！" >&2
            return 1
          fi
          local downloaded_sha=""
          downloaded_sha="$(compute_sha256_hex "$verify_tmp_file")"
          rm -f "$verify_tmp_file"
          if [[ "$downloaded_sha" != "$expected_sha" ]]; then
            echo "警告（发布前草稿核验）：按资产 ID (${asset_db_id}) 下载复核草稿资产 ${asset_name} SHA-256 (${downloaded_sha}) 与上传产物 SHA-256 (${expected_sha}) 不一致！" >&2
            return 1
          fi
          echo "==> 发布前草稿核验：按资产 ID (${asset_db_id}) 下载复核草稿资产 ${asset_name} 字节大小 (${downloaded_size}) 与 SHA-256 一致 (${downloaded_sha})。" >&2
          return 0
        }

        # 2. THEN 执行草稿 Release 资产 GET 核查（支持分轮缺失 digest 的有界按 ID 下载复核，至多 2 轮下载）
        local apk_dl_done="$DRAFT_APK_VERIFIED_BY_DOWNLOAD"
        local sha_dl_done="$DRAFT_SHA_VERIFIED_BY_DOWNLOAD"
        local draft_dl_rounds=0
        local draft_apk_st="" draft_sha_st=""
        local draft_phase_label="发布前草稿核验"
        while true; do
          local draft_summary=""
          if ! query_and_check_draft_once "$draft_phase_label" "$apk_dl_done" "$sha_dl_done" draft_summary; then
            return 1
          fi
          IFS=$'\t' read -r draft_apk_st draft_sha_st <<<"$draft_summary"

          if [[ "$draft_apk_st" == "VERIFIED" && "$draft_sha_st" == "VERIFIED" ]]; then
            break
          fi

          local need_apk_dl="false"
          local need_sha_dl="false"
          if [[ "$draft_apk_st" == "NEED_DOWNLOAD" && "$apk_dl_done" != "true" ]]; then
            need_apk_dl="true"
          fi
          if [[ "$draft_sha_st" == "NEED_DOWNLOAD" && "$sha_dl_done" != "true" ]]; then
            need_sha_dl="true"
          fi

          if [[ "$draft_dl_rounds" -ge 2 || ( "$need_apk_dl" != "true" && "$need_sha_dl" != "true" ) ]]; then
            echo "警告（发布前草稿核验）：草稿资产核验结果不完整（apk=${draft_apk_st:-missing}, sha=${draft_sha_st:-missing}）！" >&2
            return 1
          fi

          draft_dl_rounds=$((draft_dl_rounds + 1))
          if [[ "$need_apk_dl" == "true" ]]; then
            download_and_verify_draft_asset_by_id "$OUT_APK_NAME" "$CREATED_APK_ASSET_DB_ID" "$EXPECTED_NEW_APK_SIZE" "$EXPECTED_NEW_APK_SHA256" || return 1
            apk_dl_done="true"
            DRAFT_APK_VERIFIED_BY_DOWNLOAD="true"
          fi
          if [[ "$need_sha_dl" == "true" ]]; then
            download_and_verify_draft_asset_by_id "$OUT_SHA_NAME" "$CREATED_SHA_ASSET_DB_ID" "$EXPECTED_NEW_SHA_SIZE" "$EXPECTED_NEW_SHA_SHA256" || return 1
            sha_dl_done="true"
            DRAFT_SHA_VERIFIED_BY_DOWNLOAD="true"
          fi
          # 下载复核后先复查标签，再执行紧贴 PATCH 的最终草稿 GET 复核
          if ! ( verify_release_tag_integrity "发布草稿 Release 前标签核查" "$TAG_NAME" "$BUILD_COMMIT" "true" ); then
            return 1
          fi
          draft_phase_label="发布前草稿复核"
        done
        return 0
      }

      # ---- 默认草稿终态单请求原子 GraphQL 联合核查 + 实时标签与外层 OID 复核 ----
      verify_draft_release_final_state_atomic() {
        local v_host="$1"
        local v_owner_repo="$2"
        local v_expected_tag_outer_oid="$3"
        local v_rel_db_id="$4"
        local v_rel_node_id="$5"
        local v_apk_db_id="$6"
        local v_apk_node_id="$7"
        local v_sha_db_id="$8"
        local v_sha_node_id="$9"

        local v_owner="${v_owner_repo%%/*}"
        local v_repo_name="${v_owner_repo#*/}"
        if [[ -z "$v_host" || -z "$v_owner" || -z "$v_repo_name" || \
              "${v_owner}/${v_repo_name}" != "$v_owner_repo" || \
              "$v_repo_name" == */* ]]; then
          echo "警告（草稿终态原子核查）：目标仓库标识无效 (${v_host:-missing}/${v_owner_repo:-missing})！" >&2
          return 1
        fi
        if [[ ! "$v_expected_tag_outer_oid" =~ ^[0-9a-fA-F]{40}$ ]]; then
          echo "警告（草稿终态原子核查）：缺少有效的期望标签外层对象 OID (${v_expected_tag_outer_oid:-missing})！" >&2
          return 1
        fi
        if [[ ! "$v_rel_db_id" =~ ^[0-9]+$ || -z "${v_rel_node_id// /}" ]]; then
          echo "警告（草稿终态原子核查）：缺少有效的草稿 Release 身份标识 (databaseId=${v_rel_db_id:-missing}, nodeId=${v_rel_node_id:-missing})！" >&2
          return 1
        fi
        if [[ ! "$v_apk_db_id" =~ ^[0-9]+$ || ! "$v_sha_db_id" =~ ^[0-9]+$ || \
              -z "${v_apk_node_id// /}" || -z "${v_sha_node_id// /}" ]]; then
          echo "警告（草稿终态原子核查）：缺少有效的草稿资产绑定标识！" >&2
          return 1
        fi

        # Step 1: 在最终草稿资产 REST 读取完成后，立即复核本地与远端 origin 标签及外层 OID（关闭 GET 前后的标签删除/漂移窗口）
        if ! ( verify_release_tag_integrity "草稿终态标签复核" "$TAG_NAME" "$BUILD_COMMIT" "true" ); then
          return 1
        fi

        local draft_graphql_query='query($owner:String!,$name:String!,$qualifiedTag:String!,$releaseNodeId:ID!,$apkName:String!,$shaName:String!){repository(owner:$owner,name:$name){ref(qualifiedName:$qualifiedTag){target{__typename oid ... on Tag{target{__typename oid ... on Tag{target{__typename oid ... on Tag{target{__typename oid ... on Tag{target{__typename oid ... on Tag{target{__typename oid}}}}}}}}}}}}} node(id:$releaseNodeId){__typename ... on Release{id databaseId isDraft tagName url apkAssets: releaseAssets(first:10, name:$apkName){totalCount pageInfo{hasNextPage} nodes{id name size digest}} shaAssets: releaseAssets(first:10, name:$shaName){totalCount pageInfo{hasNextPage} nodes{id name size digest}}}}}'

        run_single_atomic_draft_graphql_check() {
          local phase_label="$1"
          local apk_dl_ok="$2"
          local sha_dl_ok="$3"
          local out_var="$4"

          local gql_resp=""
          local gql_rc=0
          local gql_err_log="${RELEASE_STAGE_DIR}/draft_graphql_verify_err.log"
          : > "$gql_err_log"
          gql_resp="$(run_gh api graphql --hostname "$v_host" \
              -f query="$draft_graphql_query" \
              -f owner="$v_owner" \
              -f name="$v_repo_name" \
              -f qualifiedTag="refs/tags/${TAG_NAME}" \
              -f releaseNodeId="$v_rel_node_id" \
              -f apkName="$OUT_APK_NAME" \
              -f shaName="$OUT_SHA_NAME" 2>"$gql_err_log")" || gql_rc=$?
          local err_msg=""
          err_msg="$(cat "$gql_err_log" 2>/dev/null || true)"
          rm -f "$gql_err_log"
          if [[ "$gql_rc" -ne 0 && -z "${gql_resp//[[:space:]]/}" ]]; then
            echo "警告（${phase_label}）：原子 GraphQL 草稿联合核查请求失败：${err_msg}" >&2
            return 1
          fi

          local parsed_out=""
          if ! parsed_out="$(parse_joint_draft_graphql_verification \
              "$gql_resp" \
              "$phase_label" \
              "$TAG_NAME" \
              "$BUILD_COMMIT" \
              "$v_expected_tag_outer_oid" \
              "$v_rel_db_id" \
              "$v_rel_node_id" \
              "$OUT_APK_NAME" \
              "$EXPECTED_NEW_APK_SIZE" \
              "$EXPECTED_NEW_APK_SHA256" \
              "$v_apk_node_id" \
              "$apk_dl_ok" \
              "$OUT_SHA_NAME" \
              "$EXPECTED_NEW_SHA_SIZE" \
              "$EXPECTED_NEW_SHA_SHA256" \
              "$v_sha_node_id" \
              "$sha_dl_ok" \
              "$gql_rc")"; then
            if [[ "$gql_rc" -ne 0 && -n "${err_msg//[[:space:]]/}" ]]; then
              echo "警告（${phase_label}）：原子 GraphQL 草稿联合核查请求退出码=${gql_rc}：${err_msg}" >&2
            fi
            return 1
          fi
          printf -v "$out_var" '%s' "$parsed_out"
          return 0
        }

        download_and_verify_draft_final_asset_by_id() {
          local asset_name="$1"
          local asset_db_id="$2"
          local expected_size="$3"
          local expected_sha="$4"

          echo "==> 草稿终态原子核查：远端元数据未提供资产 ${asset_name} (assetId=${asset_db_id}) 的有效 sha256 digest，正在按资产 ID 下载复核字节大小与内容哈希..." >&2
          local verify_tmp_file=""
          local verify_err_log="${RELEASE_STAGE_DIR}/verify_draft_final_asset_${asset_db_id}.err"
          verify_tmp_file="$(mktemp "${RELEASE_STAGE_DIR}/verify-draft-final-asset-${asset_db_id}.XXXXXX")"
          : > "$verify_err_log"
          if ! run_gh api --hostname "$v_host" \
              -H "Accept: application/octet-stream" \
              "repos/${v_owner_repo}/releases/assets/${asset_db_id}" \
              > "$verify_tmp_file" 2>"$verify_err_log"; then
            local verify_err_msg=""
            verify_err_msg="$(cat "$verify_err_log" 2>/dev/null || true)"
            rm -f "$verify_tmp_file" "$verify_err_log"
            echo "警告（草稿终态原子核查）：按资产 ID (${asset_db_id}) 下载复核草稿资产 ${asset_name} 失败：${verify_err_msg}" >&2
            return 1
          fi
          rm -f "$verify_err_log"
          if [[ ! -f "$verify_tmp_file" || ! -s "$verify_tmp_file" ]]; then
            rm -f "$verify_tmp_file"
            echo "警告（草稿终态原子核查）：按资产 ID (${asset_db_id}) 下载复核草稿资产 ${asset_name} 为空！" >&2
            return 1
          fi
          local downloaded_size=""
          downloaded_size="$(wc -c < "$verify_tmp_file" | tr -d '[:space:]')"
          if [[ ! "$expected_size" =~ ^[0-9]+$ || "$downloaded_size" != "$expected_size" ]]; then
            rm -f "$verify_tmp_file"
            echo "警告（草稿终态原子核查）：按资产 ID (${asset_db_id}) 下载复核草稿资产 ${asset_name} 字节大小 (${downloaded_size:-missing}) 与上传产物大小 (${expected_size:-missing}) 不一致！" >&2
            return 1
          fi
          local downloaded_sha=""
          downloaded_sha="$(compute_sha256_hex "$verify_tmp_file")"
          rm -f "$verify_tmp_file"
          if [[ "$downloaded_sha" != "$expected_sha" ]]; then
            echo "警告（草稿终态原子核查）：按资产 ID (${asset_db_id}) 下载复核草稿资产 ${asset_name} SHA-256 (${downloaded_sha}) 与上传产物 SHA-256 (${expected_sha}) 不一致！" >&2
            return 1
          fi
          echo "==> 草稿终态原子核查：按资产 ID (${asset_db_id}) 下载复核草稿资产 ${asset_name} 字节大小 (${downloaded_size}) 与 SHA-256 一致 (${downloaded_sha})。" >&2
          return 0
        }

        verify_draft_rest_fallback_after_hidden_node() {
          local fb_apk_dl_ok="$1"
          local fb_sha_dl_ok="$2"

          echo "==> 草稿终态原子核查：远端标签 ref 外层 OID 与提交剥离已通过 GraphQL 验证，服务端对草稿隐藏 node(id:...)；正在回退复核 REST 草稿状态并再次复核实时标签..." >&2
          local fb_dl_rounds=0
          local fb_apk_st="" fb_sha_st=""
          local fallback_resp=""
          local fallback_err_log="${RELEASE_STAGE_DIR}/draft_fallback_get_err.log"
          while true; do
            : > "$fallback_err_log"
            if ! fallback_resp="$(run_gh api --hostname "$v_host" \
                -H "Accept: application/vnd.github+json" \
                "repos/${v_owner_repo}/releases/${v_rel_db_id}" 2>"$fallback_err_log")"; then
              local fb_err=""
              fb_err="$(cat "$fallback_err_log" 2>/dev/null || true)"
              rm -f "$fallback_err_log"
              if [[ "$fb_dl_rounds" -eq 0 ]]; then
                echo "警告（草稿终态回退复核）：按 Release ID (${v_rel_db_id}) 回退查询草稿 Release 失败：${fb_err} ${fallback_resp}" >&2
              else
                echo "警告（草稿终态回退复核）：按 ID 下载复核后重查草稿 Release (${v_rel_db_id}) 失败：${fb_err} ${fallback_resp}" >&2
              fi
              return 1
            fi
            rm -f "$fallback_err_log"

            local fb_parsed=""
            if ! fb_parsed="$(verify_draft_release_rest_json \
                "$fallback_resp" \
                "草稿终态回退复核" \
                "$TAG_NAME" \
                "$v_rel_db_id" \
                "$v_rel_node_id" \
                "$OUT_APK_NAME" \
                "$v_apk_db_id" \
                "$v_apk_node_id" \
                "$EXPECTED_NEW_APK_SIZE" \
                "$EXPECTED_NEW_APK_SHA256" \
                "$fb_apk_dl_ok" \
                "$OUT_SHA_NAME" \
                "$v_sha_db_id" \
                "$v_sha_node_id" \
                "$EXPECTED_NEW_SHA_SIZE" \
                "$EXPECTED_NEW_SHA_SHA256" \
                "$fb_sha_dl_ok")"; then
              return 1
            fi
            IFS=$'\t' read -r fb_apk_st fb_sha_st <<<"$fb_parsed"

            if [[ "$fb_apk_st" == "VERIFIED" && "$fb_sha_st" == "VERIFIED" ]]; then
              break
            fi

            local need_apk_dl="false"
            local need_sha_dl="false"
            if [[ "$fb_apk_st" == "NEED_DOWNLOAD" && "$fb_apk_dl_ok" != "true" ]]; then
              need_apk_dl="true"
            fi
            if [[ "$fb_sha_st" == "NEED_DOWNLOAD" && "$fb_sha_dl_ok" != "true" ]]; then
              need_sha_dl="true"
            fi

            if [[ "$fb_dl_rounds" -ge 2 || ( "$need_apk_dl" != "true" && "$need_sha_dl" != "true" ) ]]; then
              echo "警告（草稿终态回退复核）：REST 回退复核未能确认草稿双资产完整性（apk=${fb_apk_st:-missing}, sha=${fb_sha_st:-missing}）！" >&2
              return 1
            fi

            fb_dl_rounds=$((fb_dl_rounds + 1))
            if [[ "$need_apk_dl" == "true" ]]; then
              download_and_verify_draft_final_asset_by_id "$OUT_APK_NAME" "$v_apk_db_id" "$EXPECTED_NEW_APK_SIZE" "$EXPECTED_NEW_APK_SHA256" || return 1
              fb_apk_dl_ok="true"
              DRAFT_APK_VERIFIED_BY_DOWNLOAD="true"
            fi
            if [[ "$need_sha_dl" == "true" ]]; then
              download_and_verify_draft_final_asset_by_id "$OUT_SHA_NAME" "$v_sha_db_id" "$EXPECTED_NEW_SHA_SIZE" "$EXPECTED_NEW_SHA_SHA256" || return 1
              fb_sha_dl_ok="true"
              DRAFT_SHA_VERIFIED_BY_DOWNLOAD="true"
            fi
          done

          local fb_url=""
          fb_url="$(parse_created_release_json "releaseUrl" "$fallback_resp" 2>/dev/null || true)"
          if [[ -n "${fb_url// /}" && ! "$fb_url" =~ [[:space:]] ]]; then
            CREATED_RELEASE_HTML_URL="$fb_url"
          fi
          if ! ( verify_release_tag_integrity "草稿终态标签复核" "$TAG_NAME" "$BUILD_COMMIT" "true" ); then
            return 1
          fi
          return 0
        }

        # Step 2: 单请求原子 GraphQL 联合核查（repository.ref 外层 OID + Commit 剥离 + node(id: $releaseNodeId) 草稿与双资产；支持分轮缺失 digest 的有界按 ID 下载复核）
        local apk_dl_done="$DRAFT_APK_VERIFIED_BY_DOWNLOAD"
        local sha_dl_done="$DRAFT_SHA_VERIFIED_BY_DOWNLOAD"
        local gql_dl_rounds=0
        local gql_mode="" apk_st="" sha_st="" gql_url=""
        while true; do
          local draft_gql_out=""
          if ! run_single_atomic_draft_graphql_check \
              "草稿终态原子核查" \
              "$apk_dl_done" \
              "$sha_dl_done" \
              draft_gql_out; then
            return 1
          fi

          IFS=$'\t' read -r gql_mode apk_st sha_st gql_url <<<"$draft_gql_out"

          if [[ "$gql_mode" == "DRAFT_NODE_HIDDEN" ]]; then
            verify_draft_rest_fallback_after_hidden_node "$apk_dl_done" "$sha_dl_done"
            return $?
          fi

          if [[ "$gql_mode" != "VERIFIED_NODE" ]]; then
            echo "警告（草稿终态原子核查）：未识别的草稿 GraphQL 核查状态 (${gql_mode:-empty})！" >&2
            return 1
          fi

          if [[ "$apk_st" == "VERIFIED" && "$sha_st" == "VERIFIED" ]]; then
            break
          fi

          local need_apk_dl="false"
          local need_sha_dl="false"
          if [[ "$apk_st" == "NEED_DOWNLOAD" && "$apk_dl_done" != "true" ]]; then
            need_apk_dl="true"
          fi
          if [[ "$sha_st" == "NEED_DOWNLOAD" && "$sha_dl_done" != "true" ]]; then
            need_sha_dl="true"
          fi

          if [[ "$gql_dl_rounds" -ge 2 || ( "$need_apk_dl" != "true" && "$need_sha_dl" != "true" ) ]]; then
            echo "警告（草稿终态原子核查）：原子草稿联合核查结果不完整（apk=${apk_st:-missing}, sha=${sha_st:-missing}, url=${gql_url:-missing}）！" >&2
            return 1
          fi

          gql_dl_rounds=$((gql_dl_rounds + 1))
          if [[ "$need_apk_dl" == "true" ]]; then
            download_and_verify_draft_final_asset_by_id "$OUT_APK_NAME" "$v_apk_db_id" "$EXPECTED_NEW_APK_SIZE" "$EXPECTED_NEW_APK_SHA256" || return 1
            apk_dl_done="true"
            DRAFT_APK_VERIFIED_BY_DOWNLOAD="true"
          fi
          if [[ "$need_sha_dl" == "true" ]]; then
            download_and_verify_draft_final_asset_by_id "$OUT_SHA_NAME" "$v_sha_db_id" "$EXPECTED_NEW_SHA_SIZE" "$EXPECTED_NEW_SHA_SHA256" || return 1
            sha_dl_done="true"
            DRAFT_SHA_VERIFIED_BY_DOWNLOAD="true"
          fi
          if ! ( verify_release_tag_integrity "草稿终态标签复核" "$TAG_NAME" "$BUILD_COMMIT" "true" ); then
            return 1
          fi
        done

        if [[ "$apk_st" != "VERIFIED" || "$sha_st" != "VERIFIED" || -z "${gql_url// /}" ]]; then
          echo "警告（草稿终态原子核查）：原子草稿联合核查结果不完整（apk=${apk_st:-missing}, sha=${sha_st:-missing}, url=${gql_url:-missing}）！" >&2
          return 1
        fi
        CREATED_RELEASE_HTML_URL="$gql_url"

        # Step 3: 终态本地与远端 origin 标签复核
        if ! ( verify_release_tag_integrity "草稿终态标签复核" "$TAG_NAME" "$BUILD_COMMIT" "true" ); then
          return 1
        fi
        return 0
      }

      echo "==> 正在按 Release ID (${CREATED_RELEASE_DB_ID}) 执行发布前标签与草稿资产完整性核验..."
      if ! verify_draft_release_before_publish; then
        echo "错误：发布前草稿 Release ${TAG_NAME} (releaseId=${CREATED_RELEASE_DB_ID}) 核验未通过，已在公开前中止发布！" >&2
        report_failed_draft_release_for_manual_check "发布前草稿核验失败"
        exit 1
      fi

      if [[ "$PUBLISH_DRAFT" != "true" || "$CONFIRM_EXCLUSIVE_WRITER" != "true" ]]; then
        if ! verify_draft_release_final_state_atomic \
            "$CREATE_GH_HOST" "$CREATE_GH_OWNER_REPO" \
            "$LOCKED_TAG_OUTER_OID" \
            "$CREATED_RELEASE_DB_ID" "$CREATED_RELEASE_NODE_ID" \
            "$CREATED_APK_ASSET_DB_ID" "$CREATED_APK_ASSET_NODE_ID" \
            "$CREATED_SHA_ASSET_DB_ID" "$CREATED_SHA_ASSET_NODE_ID"; then
          echo "错误：草稿终态标签或原子联合核查未通过（tagName=${TAG_NAME}, expectedTagOuterOid=${LOCKED_TAG_OUTER_OID}, releaseId=${CREATED_RELEASE_DB_ID}），远端标签可能已删除/漂移或草稿状态异常，拒绝宣告草稿核验完成！" >&2
          report_failed_draft_release_for_manual_check "草稿终态核查失败"
          exit 1
        fi
        if [[ -z "${CREATED_RELEASE_HTML_URL// /}" ]] || [[ "$CREATED_RELEASE_HTML_URL" =~ [[:space:]] ]]; then
          echo "错误：已核验草稿 Release ${TAG_NAME} (releaseId=${CREATED_RELEASE_DB_ID}) 未获取到有效 html_url！" >&2
          report_failed_draft_release_for_manual_check "草稿 Release 缺少有效 html_url"
          exit 1
        fi
        FINAL_RELEASE_URL="${CREATED_RELEASE_HTML_URL}"
        echo "==> 已完成私有草稿 Release 核验并安全停止自动公开（draft=true）："
        echo "  draft=true | databaseId=${CREATED_RELEASE_DB_ID} | nodeId=${CREATED_RELEASE_NODE_ID} | tagName=${TAG_NAME} | tagOuterOid=${LOCKED_TAG_OUTER_OID}"
        echo "  html_url=${CREATED_RELEASE_HTML_URL}"
        echo "  verified apk: ${OUT_APK_NAME} (assetId=${CREATED_APK_ASSET_DB_ID}, nodeId=${CREATED_APK_ASSET_NODE_ID}, sha256=${EXPECTED_NEW_APK_SHA256})"
        echo "  verified sha256: ${OUT_SHA_NAME} (assetId=${CREATED_SHA_ASSET_DB_ID}, nodeId=${CREATED_SHA_ASSET_NODE_ID}, sha256=${EXPECTED_NEW_SHA_SHA256})"
        echo "说明：GitHub REST PATCH /releases/{id} 不具备针对未协同外部写入方的资产集合原子前置条件，且已公开的不可变 Release（Immutable Releases）无法在公开后补齐或修复缺失资产；默认不发送 PATCH {\"draft\":false} 自动公开。"
        echo "后续人工公开方式（二选一）："
        echo "  1) 在 GitHub Web UI 中复核草稿资产后点击 Publish release：${CREATED_RELEASE_HTML_URL}"
        echo "  2) 仅当确认对当前仓库具备单写入方排他控制时，手动公开或通过显式参数自动公开："
        echo "     - 手动公开当前草稿：gh api -X PATCH --hostname ${CREATE_GH_HOST} -H 'Accept: application/vnd.github+json' repos/${CREATE_GH_OWNER_REPO}/releases/${CREATED_RELEASE_DB_ID} -F draft=false"
        echo "     - 新标签显式授权自动公开：./scripts/local-ci.sh release ${TAG_NAME} --publish --confirm-exclusive-writer"
      else
        PUBLISH_PAYLOAD_FILE="${RELEASE_STAGE_DIR}/publish_release_payload.json"
        printf '{"draft":false}\n' > "$PUBLISH_PAYLOAD_FILE"

        # ---- 紧贴最终草稿 GET 之后立即发布精确绑定的草稿 Release（PATCH {"draft": false}）----
        report_current_publish_live_state() {
          local post_publish_reason="$1"
          report_post_publish_live_state_for_manual_check \
            "$CREATE_GH_HOST" \
            "$CREATE_GH_OWNER_REPO" \
            "$CREATED_RELEASE_DB_ID" \
            "$CREATED_RELEASE_NODE_ID" \
            "$TAG_NAME" \
            "$OUT_APK_NAME" "$CREATED_APK_ASSET_DB_ID" "$CREATED_APK_ASSET_NODE_ID" "$EXPECTED_NEW_APK_SIZE" "$EXPECTED_NEW_APK_SHA256" \
            "$OUT_SHA_NAME" "$CREATED_SHA_ASSET_DB_ID" "$CREATED_SHA_ASSET_NODE_ID" "$EXPECTED_NEW_SHA_SIZE" "$EXPECTED_NEW_SHA_SHA256" \
            "$post_publish_reason"
        }

        echo "==> 草稿资产核验通过且已显式确认单写入方排他控制（--publish --confirm-exclusive-writer），正在发布 Release ${TAG_NAME} (releaseId=${CREATED_RELEASE_DB_ID}, nodeId=${CREATED_RELEASE_NODE_ID})..."
        PUBLISH_RELEASE_RESP=""
        PUBLISH_ERR_LOG="${RELEASE_STAGE_DIR}/publish_release_err.log"
        : > "$PUBLISH_ERR_LOG"
        if ! PUBLISH_RELEASE_RESP="$(run_gh api -X PATCH --hostname "$CREATE_GH_HOST" \
            -H "Accept: application/vnd.github+json" \
            "repos/${CREATE_GH_OWNER_REPO}/releases/${CREATED_RELEASE_DB_ID}" \
            --input "$PUBLISH_PAYLOAD_FILE" 2>"$PUBLISH_ERR_LOG")"; then
          echo "错误：发布草稿 Release ${TAG_NAME} (releaseId=${CREATED_RELEASE_DB_ID}) 失败：$(cat "$PUBLISH_ERR_LOG" 2>/dev/null || true) ${PUBLISH_RELEASE_RESP}" >&2
          report_current_publish_live_state "发布草稿 Release (PATCH) 失败或响应丢失"
          exit 1
        fi

        PUBLISHED_RELEASE_DB_ID="$(parse_created_release_json "databaseId" "$PUBLISH_RELEASE_RESP" 2>/dev/null || true)"
        PUBLISHED_RELEASE_NODE_ID="$(parse_created_release_json "nodeId" "$PUBLISH_RELEASE_RESP" 2>/dev/null || true)"
        PUBLISHED_RELEASE_IS_DRAFT="$(parse_created_release_json "isDraft" "$PUBLISH_RELEASE_RESP" 2>/dev/null || echo "unknown")"
        PUBLISHED_RELEASE_TAG_NAME="$(parse_created_release_json "tagName" "$PUBLISH_RELEASE_RESP" 2>/dev/null || true)"
        PUBLISHED_RELEASE_HTML_URL="$(parse_created_release_json "releaseUrl" "$PUBLISH_RELEASE_RESP" 2>/dev/null || true)"

        if [[ "$PUBLISHED_RELEASE_DB_ID" != "$CREATED_RELEASE_DB_ID" || "$PUBLISHED_RELEASE_NODE_ID" != "$CREATED_RELEASE_NODE_ID" ]]; then
          echo "错误：发布 Release ${TAG_NAME} 响应对象身份不匹配（databaseId: ${CREATED_RELEASE_DB_ID} -> ${PUBLISHED_RELEASE_DB_ID:-missing}, node_id: ${CREATED_RELEASE_NODE_ID} -> ${PUBLISHED_RELEASE_NODE_ID:-missing}）！" >&2
          report_current_publish_live_state "发布 Release (PATCH) 响应对象身份不匹配"
          exit 1
        fi
        if [[ "$PUBLISHED_RELEASE_IS_DRAFT" != "false" ]]; then
          echo "错误：发布 Release ${TAG_NAME} (releaseId=${CREATED_RELEASE_DB_ID}) 后状态仍非已发布（draft=${PUBLISHED_RELEASE_IS_DRAFT}）！" >&2
          report_current_publish_live_state "发布 Release (PATCH) 响应 draft 状态异常"
          exit 1
        fi
        if [[ "$PUBLISHED_RELEASE_TAG_NAME" != "$TAG_NAME" ]]; then
          echo "错误：发布 Release (releaseId=${CREATED_RELEASE_DB_ID}) 响应标签 (${PUBLISHED_RELEASE_TAG_NAME:-missing}) 与目标标签 (${TAG_NAME}) 不一致！" >&2
          report_current_publish_live_state "发布 Release (PATCH) 响应标签不匹配"
          exit 1
        fi
        if [[ -z "${PUBLISHED_RELEASE_HTML_URL// /}" ]] || [[ "$PUBLISHED_RELEASE_HTML_URL" =~ [[:space:]] ]]; then
          echo "错误：发布 Release ${TAG_NAME} (releaseId=${CREATED_RELEASE_DB_ID}) 未获取到有效 Release URL！" >&2
          report_current_publish_live_state "发布 Release (PATCH) 响应缺少有效 html_url"
          exit 1
        fi
        if ! verify_published_release_patch_assets_if_present \
            "$PUBLISH_RELEASE_RESP" \
            "发布草稿 Release 响应核验" \
            "$TAG_NAME" \
            "$CREATED_RELEASE_DB_ID" \
            "$OUT_APK_NAME" \
            "$CREATED_APK_ASSET_DB_ID" \
            "$CREATED_APK_ASSET_NODE_ID" \
            "$EXPECTED_NEW_APK_SIZE" \
            "$EXPECTED_NEW_APK_SHA256" \
            "$OUT_SHA_NAME" \
            "$CREATED_SHA_ASSET_DB_ID" \
            "$CREATED_SHA_ASSET_NODE_ID" \
            "$EXPECTED_NEW_SHA_SIZE" \
            "$EXPECTED_NEW_SHA_SHA256"; then
          echo "错误：发布 Release ${TAG_NAME} (releaseId=${CREATED_RELEASE_DB_ID}) 的 PATCH 响应中已绑定资产校验失败！" >&2
          report_current_publish_live_state "发布 Release (PATCH) 响应资产完整性核验失败"
          exit 1
        fi

        # ---- 单请求原子 GraphQL 联合终态核查（与 --replace-assets 共用同一严格验证器）----
        if ! verify_release_final_state_atomic \
            "$CREATE_GH_HOST" "$CREATE_GH_OWNER_REPO" \
            "$LOCKED_TAG_OUTER_OID" \
            "$CREATED_RELEASE_DB_ID" "$CREATED_RELEASE_NODE_ID" \
            "$CREATED_APK_ASSET_DB_ID" "$CREATED_APK_ASSET_NODE_ID" \
            "$CREATED_SHA_ASSET_DB_ID" "$CREATED_SHA_ASSET_NODE_ID"; then
          echo "错误：创建并发布 Release ${TAG_NAME} (releaseId=${CREATED_RELEASE_DB_ID}) 后原子 GraphQL 联合终态核查失败！" >&2
          report_current_publish_live_state "发版终态原子 GraphQL 联合核查失败"
          exit 1
        fi
      fi
    fi

    if [[ -z "${FINAL_RELEASE_URL// /}" ]] || [[ "$FINAL_RELEASE_URL" =~ [[:space:]] ]]; then
      echo "错误：未能确认最终 Release URL，已拒绝宣告发版完成，请手动核查远端 Release 状态！" >&2
      exit 1
    fi
    if [[ "$RELEASE_EXISTS" != "true" && ( "$PUBLISH_DRAFT" != "true" || "$CONFIRM_EXCLUSIVE_WRITER" != "true" ) ]]; then
      echo "==> 本机草稿发版完成（draft=true，未自动公开）：${FINAL_RELEASE_URL}"
    else
      echo "==> 本机发版完成：${FINAL_RELEASE_URL}"
    fi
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
