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

verify_and_stage_apk() {
  local version_tag="$1"
  local raw_apk
  raw_apk="$(find "$PROJECT_ROOT/app/build/outputs/apk/release" -maxdepth 2 -name "*.apk" ! -name "*unsigned*" | sort | head -n 1)"
  if [[ -z "$raw_apk" || ! -f "$raw_apk" ]]; then
    echo "错误：未在 app/build/outputs/apk/release 下找到编译产物 APK" >&2
    exit 1
  fi

  mkdir -p "$PROJECT_ROOT/dist"
  local out_name="PureStream-${version_tag}-universal-release.apk"
  local out_apk="$PROJECT_ROOT/dist/${out_name}"
  cp -f "$raw_apk" "$out_apk"
  if command -v sha256sum >/dev/null 2>&1; then
    (cd "$PROJECT_ROOT/dist" && sha256sum "$out_name" > "${out_name}.sha256")
  else
    (cd "$PROJECT_ROOT/dist" && shasum -a 256 "$out_name" > "${out_name}.sha256")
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

  echo "产物已就绪："
  ls -lh "$out_apk" "${out_apk}.sha256"
  cat "${out_apk}.sha256"
}

usage() {
  sed -n '2,18p' "${BASH_SOURCE[0]}" | sed 's/^# \{0,1\}//'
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
    if [[ -n "$(git status --porcelain)" ]]; then
      echo "错误：当前 Git 工作区不干净（存在未提交或未跟踪改动），禁止执行 release！" >&2
      echo "请先提交或清理工作区后再重试。" >&2
      exit 1
    fi

    HEAD_COMMIT="$(git rev-parse HEAD)"

    LOCAL_TAG_EXISTS=false
    LOCAL_TAG_COMMIT=""
    if git rev-parse -q --verify "refs/tags/${TAG_NAME}" >/dev/null 2>&1; then
      LOCAL_TAG_EXISTS=true
      LOCAL_TAG_COMMIT="$(git rev-parse "${TAG_NAME}^{commit}")"
      if [[ "$LOCAL_TAG_COMMIT" != "$HEAD_COMMIT" ]]; then
        echo "错误：本地标签 ${TAG_NAME} 指向提交 ${LOCAL_TAG_COMMIT}，与当前 HEAD (${HEAD_COMMIT}) 不一致！" >&2
        echo "为防止将当前提交的 APK 覆盖到旧版本标签，已中止发布。" >&2
        echo "如需发布新版本，请递增版本号标签；如需重传旧版本资产，请先 checkout 到 ${TAG_NAME} 并显式传入 --replace-assets。" >&2
        exit 1
      fi
    fi

    REMOTE_TAG_EXISTS=false
    REMOTE_TAG_COMMIT=""
    if ! REMOTE_TAG_LINES="$(git ls-remote --tags origin "refs/tags/${TAG_NAME}" "refs/tags/${TAG_NAME}^{}" 2>&1)"; then
      echo "错误：查询远端 origin 标签 ${TAG_NAME} 失败：${REMOTE_TAG_LINES}" >&2
      exit 1
    fi
    if [[ -n "$REMOTE_TAG_LINES" ]]; then
      REMOTE_TAG_EXISTS=true
      REMOTE_TAG_COMMIT="$(printf '%s\n' "$REMOTE_TAG_LINES" | awk -v tag="refs/tags/${TAG_NAME}" '
        $2 == tag "^{}" { peeled = $1 }
        $2 == tag { direct = $1 }
        END { print (peeled != "" ? peeled : direct) }
      ')"
      if [[ -z "$REMOTE_TAG_COMMIT" ]]; then
        echo "错误：无法解析远端 origin 标签 ${TAG_NAME} 指向的提交哈希。" >&2
        exit 1
      fi
      if [[ "$REMOTE_TAG_COMMIT" != "$HEAD_COMMIT" ]]; then
        echo "错误：远端 origin 标签 ${TAG_NAME} 指向提交 ${REMOTE_TAG_COMMIT}，与当前 HEAD (${HEAD_COMMIT}) 不一致！" >&2
        echo "为防止将当前提交的 APK 覆盖到旧版本标签，已中止发布。" >&2
        echo "如需发布新版本，请递增版本号标签；如需重传旧版本资产，请先 checkout 到 ${TAG_NAME} 并显式传入 --replace-assets。" >&2
        exit 1
      fi
      if [[ "$LOCAL_TAG_EXISTS" == "true" && "$LOCAL_TAG_COMMIT" != "$REMOTE_TAG_COMMIT" ]]; then
        echo "错误：本地标签 ${TAG_NAME} (${LOCAL_TAG_COMMIT}) 与远端标签 (${REMOTE_TAG_COMMIT}) 不一致，已中止发布。" >&2
        exit 1
      fi
    fi

    RELEASE_EXISTS=false
    GH_VIEW_OUTPUT=""
    if GH_VIEW_OUTPUT="$(gh release view "$TAG_NAME" --json tagName,assets 2>&1)"; then
      RELEASE_EXISTS=true
    else
      GH_VIEW_EXIT=$?
      if grep -Eiq 'release not found|not found \(HTTP 404\)|HTTP 404' <<<"$GH_VIEW_OUTPUT"; then
        RELEASE_EXISTS=false
      else
        echo "错误：查询 GitHub Release ${TAG_NAME} 状态失败（exit=${GH_VIEW_EXIT}），请检查 gh 登录状态或网络连接：" >&2
        echo "$GH_VIEW_OUTPUT" >&2
        exit 1
      fi
    fi

    if [[ "$RELEASE_EXISTS" == "true" ]]; then
      if [[ "$REPLACE_ASSETS" != "true" ]]; then
        echo "错误：GitHub Release ${TAG_NAME} 已存在，默认禁止覆盖已有发布资产（--clobber）！" >&2
        echo "恢复指引：" >&2
        echo "  1) 若要发布新版本，请递增版本号标签，例如：./scripts/local-ci.sh release vX.Y.Z" >&2
        echo "  2) 若已确认当前 HEAD (${HEAD_COMMIT}) 与 ${TAG_NAME} 标签一致且确需替换该 Release 的资产，请显式追加 --replace-assets" >&2
        exit 1
      fi
      if [[ "$LOCAL_TAG_EXISTS" != "true" || "$LOCAL_TAG_COMMIT" != "$HEAD_COMMIT" || "$REMOTE_TAG_EXISTS" != "true" || "$REMOTE_TAG_COMMIT" != "$HEAD_COMMIT" ]]; then
        echo "错误：即使指定了 --replace-assets，也必须确保本地与远端标签 ${TAG_NAME} 均存在且指向当前 HEAD (${HEAD_COMMIT})。" >&2
        exit 1
      fi
    fi

    if [[ "$SKIP_TESTS" == "true" ]]; then
      ./gradlew assembleRelease "${GRADLE_VER_ARGS[@]}" --no-daemon --stacktrace
    else
      ./gradlew lintRelease testDebugUnitTest assembleRelease "${GRADLE_VER_ARGS[@]}" --no-daemon --stacktrace
    fi

    verify_and_stage_apk "$TAG_NAME"

    OUT_APK="$PROJECT_ROOT/dist/PureStream-${TAG_NAME}-universal-release.apk"
    OUT_SHA="$PROJECT_ROOT/dist/PureStream-${TAG_NAME}-universal-release.apk.sha256"

    # 确保本地与远端存在对应 Git 标签（已指向 HEAD 时跳过重复创建/推送，并兼容 detached HEAD）
    if [[ "$LOCAL_TAG_EXISTS" != "true" ]]; then
      echo "==> 创建本地 Git 标签 ${TAG_NAME}"
      git tag -a "$TAG_NAME" -m "PureStream ${TAG_NAME}"
    fi
    if git symbolic-ref -q HEAD >/dev/null 2>&1; then
      echo "==> 推送当前分支 HEAD 至 origin（远端 GitHub CI 已关闭，不会触发云端构建）"
      git push origin HEAD
    else
      echo "==> 当前处于 detached HEAD (${HEAD_COMMIT})，跳过分支推送"
    fi
    if [[ "$REMOTE_TAG_EXISTS" != "true" ]]; then
      echo "==> 推送标签 ${TAG_NAME} 至 origin"
      git push origin "$TAG_NAME"
    else
      echo "==> 远端标签 ${TAG_NAME} 已指向 ${HEAD_COMMIT}，跳过标签推送"
    fi

    PRERELEASE_FLAG=()
    if [[ "$TAG_NAME" == *-* ]]; then
      PRERELEASE_FLAG+=(--prerelease)
    fi

    if [[ "$RELEASE_EXISTS" == "true" ]]; then
      echo "==> Release ${TAG_NAME} 已存在且已显式指定 --replace-assets，正在使用本机编译产物覆盖上传..."
      gh release upload "$TAG_NAME" "$OUT_APK" "$OUT_SHA" --clobber
    else
      TEMP_NOTES=""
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

      echo "==> 正在从本机创建 GitHub Release ${TAG_NAME} 并上传 APK 与 SHA-256..."
      gh release create "$TAG_NAME" "$OUT_APK" "$OUT_SHA" \
        --title "PureStream ${TAG_NAME}" \
        ${PRERELEASE_FLAG[@]+"${PRERELEASE_FLAG[@]}"} \
        ${NOTES_ARGS[@]+"${NOTES_ARGS[@]}"}

      [[ -n "$TEMP_NOTES" && -f "$TEMP_NOTES" ]] && rm -f "$TEMP_NOTES"
    fi

    echo "==> 本机发版完成：$(gh release view "$TAG_NAME" --json url -q .url)"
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
