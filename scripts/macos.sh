#!/usr/bin/env bash
# Invoked by local-ci.sh. CLT alone is sufficient, including on the release mini.
set -euo pipefail
cd "$(dirname "$0")/.."
action=${1:?missing action}
shift
[[ $(uname -s) == Darwin ]] || { echo 'macOS 构建需要在 Mac 上运行' >&2; exit 2; }
build=macos/.build
mkdir -p "$build" dist
version=$(sed -n 's/.*versionName *= *.*?: *"\([^"]*\)".*/\1/p' app/build.gradle.kts | head -1)
number=$(sed -n 's/^[[:space:]]*versionCode *= *.*?: *\([0-9][0-9]*\) *$/\1/p' app/build.gradle.kts | head -1)
[[ "$version" =~ ^[0-9]+\.[0-9]+\.[0-9]+$ && "$number" =~ ^[1-9][0-9]*$ ]]
sources=(macos/Sources/*/*.swift)
options=(-parse-as-library -swift-version 6 -module-name PureStream -sdk "$(xcrun --sdk macosx --show-sdk-path)" -Xlinker -dead_strip)
host=$(uname -m)
test_mac() {
  xcrun swiftc "${options[@]}" -whole-module-optimization -target "$host-apple-macosx14.0" -D TESTING -g "${sources[@]}" macos/Tests/*.swift -o "$build/Tests"
  "$build/Tests" "$@"
}
build_mac() {
  local app="$build/PureStream.app" name="PureStream-v$version-macos-arm64.zip"
  local staging contents
  staging=$(mktemp -d "$build/package.XXXXXX")
  contents="$staging/PureStream.app/Contents"
  mkdir -p "$contents/MacOS" "$contents/Resources" "$staging/PureStream.iconset"
  [[ "$host" == arm64 ]] || { echo "请在 Apple Silicon 上执行构建和运行验证" >&2; exit 2; }
  xcrun swiftc "${options[@]}" -Osize -whole-module-optimization -target arm64-apple-macosx14.0 "${sources[@]}" -o "$contents/MacOS/PureStream"
  strip -x "$contents/MacOS/PureStream"
  [[ "$(lipo -archs "$contents/MacOS/PureStream")" == arm64 ]]
  cp macos/Info.plist "$contents/"
  plutil -replace CFBundleVersion -string "$number" "$contents/Info.plist"
  plutil -replace CFBundleShortVersionString -string "$version" "$contents/Info.plist"
  plutil -lint "$contents/Info.plist"
  swift macos/Tools/AppIcon.swift "$staging/PureStream.iconset"
  iconutil -c icns "$staging/PureStream.iconset" -o "$contents/Resources/PureStream.icns"
  xcrun swiftc -O -parse-as-library macos/Sources/Core/{Binary,Models,JSON}.swift macos/Tools/PackRegions.swift -o "$staging/PackRegions"
  "$staging/PackRegions" app/src/phone/assets/regions.psip "$contents/Resources/regions.psip"
  cp app/src/phone/assets/ip2region-LICENSE.txt "$contents/Resources/"
  cp LICENSE "$contents/Resources/"
  local identity=${PURESTREAM_MAC_IDENTITY:--}
  if [[ "$identity" == - ]]; then
    echo 'macOS 本地 ad hoc 签名，未进行 Apple Developer ID 签名和公证'
    codesign --force --sign - "$staging/PureStream.app"
  else
    codesign --force --timestamp --options runtime --sign "$identity" "$staging/PureStream.app"
    if [[ -n ${PURESTREAM_NOTARY_PROFILE:-} ]]; then
      ditto -c -k --keepParent "$staging/PureStream.app" "$staging/submit.zip"
      xcrun notarytool submit "$staging/submit.zip" --keychain-profile "$PURESTREAM_NOTARY_PROFILE" --wait
      xcrun stapler staple "$staging/PureStream.app"
      xcrun stapler validate "$staging/PureStream.app"
    fi
  fi
  codesign --verify --deep --strict --verbose=2 "$staging/PureStream.app"
  ditto -c -k --keepParent "$staging/PureStream.app" "$staging/$name"
  ditto -x -k "$staging/$name" "$staging/check"
  codesign --verify --deep --strict "$staging/check/PureStream.app"
  "$staging/check/PureStream.app/Contents/MacOS/PureStream" --check-bundle "$version"
  if [[ -e "$app" ]]; then mv "$app" "$staging/previous.app"; fi
  mv "$staging/PureStream.app" "$app"
  mv "$staging/$name" "dist/$name"
  (cd dist && shasum -a 256 "$name" > "$name.sha256" && shasum -a 256 -c "$name.sha256" && ls -lh "$name")
  rm -rf -- "$staging"
}
case "$action" in
  compare-ui|profile)
    xcrun swiftc "${options[@]}" -Osize -whole-module-optimization -target "$host-apple-macosx14.0" -D TESTING "${sources[@]}" macos/Tests/*.swift -o "$build/Measure"
    if [[ $action == profile ]]; then
      if [[ ${1:-} == --fixture ]]; then
        shift
        exec python3 macos/Tests/stream_fixture.py --optimized "$@"
      fi
      exec "$build/Measure" resources "$@"
    fi
    exec python3 macos/Benchmarks/ui.py "$build/Measure" "$@" ;;
  compare) exec python3 macos/Benchmarks/compare.py ;;
  test) test_mac "$@" ;;
  lint) xcrun swiftc "${options[@]}" -typecheck -warnings-as-errors -target "$host-apple-macosx14.0" "${sources[@]}" ;;
  ci) test_mac; build_mac ;;
  build) build_mac ;;
  *) echo '使用 ./scripts/local-ci.sh {lint|test|build|ci} --macos' >&2; exit 2 ;;
esac
