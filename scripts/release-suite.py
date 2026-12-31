"""Build, stage and publish all PureStream clients. Enter via scripts/local-ci.sh.

The release is pinned to one Git commit, an annotated tag and a complete set of
verified assets. Never delete a public release or mutate an existing asset. Any
uncertain write stops here. A subsequent explicit --resume-draft reconciles
actual remote state before attempting any missing upload.
"""
from __future__ import annotations

import argparse
import fcntl
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile
from urllib.parse import quote
import zipfile

ROOT = Path(__file__).resolve().parents[1]
DIST = ROOT / "dist"
ENTRY = "./scripts/local-ci.sh"
DEFAULT = "Kasugano-bot/stream"
RECEIPT = DIST / ".suite-ci.json"
SLUG = re.compile(r"[a-zA-Z0-9][a-zA-Z0-9_.-]{0,99}/[a-zA-Z0-9][a-zA-Z0-9_.-]{0,99}")
SEMVER = re.compile(r"v(?:0|[1-9][0-9]*)\.(?:0|[1-9][0-9]*)\.(?:0|[1-9][0-9]*)")


class Failure(Exception):
    pass


def require(condition, message):
    if not condition:
        raise Failure(message)


def run(*args, **opts):
    return subprocess.run(args, cwd=ROOT, check=True, **opts)


def out(*args):
    return run(*args, stdout=subprocess.PIPE, text=True).stdout.strip()


def git(*args):
    return out("git", *args)


def sha(path):
    digest = hashlib.sha256()
    with path.open("rb") as fp:
        for data in iter(lambda: fp.read(1024 * 1024), b""):
            digest.update(data)
    return digest.hexdigest()


def version(source):
    def one(pattern):
        matches = re.findall(pattern, source, re.MULTILINE)
        require(len(matches) == 1, "无法确认唯一版本配置")
        return matches[0]

    name = one(r'^\s*versionName\s*=.*?\?:\s*"([^"]+)"\s*$')
    code = one(r'^\s*versionCode\s*=.*?\?:\s*(\d+)\s*$')
    tag = "v" + name
    require(SEMVER.fullmatch(tag) and 0 < int(code) <= 2_100_000_000, "只接受稳定版 vX.Y.Z 及有效版本码")
    require(name == one(r'^val tvVersionName = "([^"]+)"$') and code == one(r"^val tvVersionCode = (\d+)$"),
            "手机与电视版本必须一致")
    return tag, code


def products(tag):
    return [f"PureStream-{tag}-universal-release.apk", f"PureStream-{tag}-tv-release.apk",
            f"PureStream-{tag}-macos-arm64.zip"]


def manifest(folder, tag):
    require(not folder.is_symlink(), "产物目录不能是符号链接")
    results = {}
    for name in products(tag):
        binary, checksum = folder / name, folder / (name + ".sha256")
        for path in (binary, checksum):
            require(path.is_file() and not path.is_symlink() and path.stat().st_size > 0,
                    f"缺少产物或文件类型错误 {path.name}")
            results[path.name] = {"size": path.stat().st_size, "sha256": sha(path)}
        require(checksum.read_text().rstrip("\n") == results[name]["sha256"] + "  " + name,
                f"校验文件与产物不一致 {name}")
        require(zipfile.is_zipfile(binary), f"文件格式无效 {name}")
    return results


def changelog(tag, source):
    heading = rf"^## \[{re.escape(tag[1:])}\][^\n]*\n"
    matches = list(re.finditer(heading, source, re.MULTILINE))
    require(len(matches) == 1, f"CHANGELOG.md 需要唯一的 {tag} 章节")
    text = re.split(r"^## \[", source[matches[0].end():], maxsplit=1, flags=re.MULTILINE)[0].strip()
    if text.endswith("\n---"):
        text = text[:-4].strip()
    require(text, "版本说明为空")
    return text


def clean_head(expected=None):
    head = git("rev-parse", "--verify", "HEAD^{commit}")
    require(not expected or expected == head, "构建期间提交已改变")
    require(not git("status", "--porcelain", "--untracked-files=normal"), "发版前需要干净的工作树")
    return head


def origin(repo):
    require(SLUG.fullmatch(repo), "无效的目标仓库")
    valid = set()
    for base in ("https://github.com/", "git@github.com:", "ssh://git@github.com/"):
        valid.update((base + repo, base + repo + ".git"))
    for extra in ([], ["--push"]):
        urls = git("remote", "get-url", "--all", *extra, "origin").splitlines()
        require(len(urls) == 1 and urls[0] in valid, "origin 读写地址必须唯一指向指定 GitHub 仓库")
    for key in ("remote.origin.mirror", "remote.origin.receivepack"):
        value = subprocess.run(["git", "config", "--get", key], cwd=ROOT, capture_output=True)
        require(value.returncode == 1, f"不允许自定义 {key}")


def apk_signer(report, *, legacy):
    # Build Tools 37 prints "V3.0 Signer:" where older tools use "Signer #1".
    # Never confuse the public key fingerprint or SourceStamp with the certificate.
    for scheme in ((1, 2, 3) if legacy else (3,)):
        require(re.search(rf"^Verified using v{scheme} scheme .*: true$", report, re.MULTILINE),
                f"缺少 APK V{scheme} 签名")
    require("CN=Android Debug" not in report, "不允许 Android 调试签名")
    require(re.findall(r"^Number of signers: (\d+)$", report, re.MULTILINE) == ["1"], "只接受单一签名者")
    identities = re.findall(r"^(?:Signer #1|V3\.0 Signer:) certificate SHA-256 digest: ([0-9a-fA-F]{64})$",
                            report, re.MULTILINE)
    require(len(identities) == 1, "无法确定唯一的 APK 证书指纹")
    return identities[0].lower()


def local_checks(tag, code, folder):
    """Revalidate immutable staged bytes immediately before upload."""
    env = os.environ.copy()
    sdk = Path(env.get("ANDROID_HOME") or env.get("ANDROID_SDK_ROOT") or Path.home() / "Library/Android/sdk")
    java = Path("/opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home")
    if java.is_dir():
        env.setdefault("JAVA_HOME", str(java))
    tools = re.search(r'buildToolsVersion = "([^"]+)"', (ROOT / "app/build.gradle.kts").read_text()).group(1)
    tools = sdk / "build-tools" / tools
    signers = []
    for suffix, name in zip(("", ".tv"), products(tag)[:2]):
        path = folder / name
        expected = f"package: name='io.github.kasuganobot.stream{suffix}' versionCode='{code}' versionName='{tag[1:]}'"
        require(out(tools / "aapt", "dump", "badging", path).startswith(expected), "APK 包名或版本不一致")
        run(tools / "zipalign", "-c", "-P", "16", "4", path)
        report = run(tools / "apksigner", "verify", "--verbose", "--print-certs", path,
                     env=env, stdout=subprocess.PIPE, text=True).stdout
        signers.append(apk_signer(report, legacy=bool(suffix)))
    require(signers[0] == signers[1], "两个 Android 版本使用了不同签名")
    with tempfile.TemporaryDirectory(prefix="verify-", dir=folder) as directory:
        package = folder / products(tag)[-1]
        with zipfile.ZipFile(package) as archive:
            for member in archive.namelist():
                require(member.startswith(("PureStream.app/", "__MACOSX/")) and ".." not in member.split("/"),
                        "macOS 安装包目录不正确")
        run("ditto", "-x", "-k", package, directory)
        app = Path(directory) / "PureStream.app"
        exe = app / "Contents/MacOS/PureStream"
        run("codesign", "--verify", "--strict", "--deep", app)
        require(out("lipo", "-archs", exe) == "arm64", "macOS 包必须仅包含 arm64")
        plist = app / "Contents/Info.plist"
        for key, value in (("CFBundleShortVersionString", tag[1:]), ("CFBundleVersion", code),
                           ("CFBundleIdentifier", "io.github.kasuganobot.stream")):
            require(out("plutil", "-extract", key, "raw", plist) == value, "Mac 应用版本或标识错误")
        run(exe, "--check-bundle", tag[1:])


def cross_check_backup(android, swift, reference):
    """Compare fresh output with the exact backup imported by the Kotlin tests."""
    produced, returned, fixture = [json.loads(path.read_text()) for path in (android, swift, reference)]
    require(produced["followGroups"][0]["id"] and
            produced["followGroups"][0]["id"] == returned["followGroups"][0]["id"], "分组 ID 未能往返保留")
    # The Kotlin seed creates a fresh UUID. Group membership and every other
    # user preference must still match the values actually read by Android.
    for data in (returned, fixture):
        require(data["exportedAtEpochMs"] > 0 and len(data["followGroups"]) == 1, "备份缺少导出时间或示例分组")
        del data["exportedAtEpochMs"]
        del data["followGroups"][0]["id"]
    require(returned == fixture, "Swift 回传内容与 Android 导入用例不一致")


def ci(tag, code, require_clean):
    head = clean_head() if require_clean else git("rev-parse", "HEAD")
    clean = not git("status", "--porcelain", "--untracked-files=normal")
    RECEIPT.unlink(missing_ok=True)
    run("python3", "scripts/test_release_suite.py")
    run(ENTRY, "lint", "--macos")
    env = dict(os.environ, PURESTREAM_SUITE_CI="1")
    run(ENTRY, "ci", tag, env=env)
    run(ENTRY, "ci", tag, "--tv", env=env)
    run(ENTRY, "ci", "--macos")
    for flavor in ("Phone", "Tv"):
        android = ROOT / f"app/build/interop/test{flavor}DebugUnitTest/Android.json"
        require(android.is_file(), f"缺少 Android {flavor} 端导出的跨端测试备份")
        output = ROOT / f"macos/.build/from-{flavor}.json"
        run("macos/.build/Tests", "interop", android, output)
        cross_check_backup(android, output, ROOT / "app/src/test/resources/macos-v2.json")
        print(f"已核对 {flavor} → Mac → Android 备份的全部数据字段")
    files = manifest(DIST, tag)
    formal = bool(os.environ.get("KEYSTORE_PATH") or (ROOT / "keystore.properties").is_file())
    if formal:
        local_checks(tag, code, DIST)
    if clean and formal:
        clean_head(head)
        record = {"commit": head, "tag": tag, "code": code, "files": files, "schema": 1}
        temp = DIST / ".suite-ci.tmp"
        temp.write_text(json.dumps(record, sort_keys=True, indent=2) + "\n")
        temp.replace(RECEIPT)
    elif require_clean:
        raise Failure("缺少正式 Android 签名或代码有未提交更改")
    else:
        print("本次可供本地开发使用，发布前需在干净提交上使用正式签名重新执行 ci --all")
    print(f"已核验 {len(files)//2} 个客户端及其 SHA-256")


def verify_receipt(head, tag, code):
    require(RECEIPT.is_file() and not RECEIPT.is_symlink(), "没有可复用的完整三端 CI 记录")
    checks = manifest(DIST, tag)
    require(json.loads(RECEIPT.read_text()) == {"commit": head, "tag": tag, "code": code,
                                               "files": checks, "schema": 1},
            "当前提交、版本或文件与上次 CI 结果不同，请重新执行 ci --all")
    return checks


def check_assets(assets, expected, *, complete, pinned=None):
    seen = {}
    ids = set()
    nodes = set()
    for item in assets:
        name = item.get("name")
        identity = (item.get("id"), item.get("node_id"))
        require(name in expected and name not in seen, f"发现额外或重复资产 {name}")
        require(type(identity[0]) is int and identity[0] > 0 and isinstance(identity[1], str) and identity[1],
                f"资产标识无效 {name}")
        require(identity[0] not in ids and identity[1] not in nodes, f"资产标识重复 {name}")
        require(item.get("state") == "uploaded" and item.get("size") == expected[name]["size"], f"资产大小或状态错误 {name}")
        require(item.get("digest") == "sha256:" + expected[name]["sha256"], f"远端摘要缺失或错误 {name}")
        if pinned and name in pinned:
            require(identity == pinned[name], f"远端资产被更换 {name}")
        seen[name] = identity
        ids.add(identity[0])
        nodes.add(identity[1])
    if complete:
        require(seen.keys() == expected.keys(), "缺少部分客户端或校验文件，禁止公开")
    if pinned:
        require(set(pinned) <= set(seen), "远端资产被移除")
    return seen


class GitHub:
    def __init__(self, repo, tag, head, files, notes, folder):
        self.repo = repo
        self.route = f"repos/{repo}"
        self.tag = tag
        self.head = head
        self.files = files
        self.notes = notes
        self.folder = folder
        self.title = "PureStream " + tag
        self.rid = None
        self.node = None
        self.pinned = {}
        self.local_tag = None

    def api(self, endpoint, method="GET", payload=None, path=None):
        args = ["gh", "api", "--hostname", "github.com", "--method", method, endpoint]
        kwargs = {}
        if path is not None:
            args.extend(["-H", "Content-Type: application/octet-stream", "--input", str(path)])
        if payload is not None:
            args.extend(["--input", "-"])
            kwargs["input"] = json.dumps(payload).encode()
        return json.loads(run(*args, stdout=subprocess.PIPE, **kwargs).stdout)

    def preflight(self, publishing):
        origin(self.repo)
        require(git("branch", "--show-current") == "main", "请在 main 合流完成后发布")
        clean_head(self.head)
        data = self.api(self.route)
        require(data["full_name"].lower() == self.repo.lower() and data["default_branch"] == "main" and
                data["permissions"].get("push") is True and not data.get("archived"), "仓库身份或发布权限不符")
        if publishing:
            me = self.api("user")["id"]
            people = self.api(self.route + "/collaborators?affiliation=all&per_page=100")
            writers = [p["id"] for p in people if p["permissions"].get("push")]
            require(len(people) < 100 and writers == [me], "未能确认当前账号为唯一写入方，请保留草稿")
        existing = []
        for page in range(1, 101):
            entries = self.api(self.route + f"/releases?per_page=100&page={page}")
            existing += [release for release in entries if release["tag_name"] == self.tag]
            if len(entries) < 100:
                break
        else:
            raise Failure("无法确认所有已有 Release")
        return existing

    def refs(self):
        tag_ref = "refs/tags/" + self.tag
        output = git("ls-remote", "origin", "refs/heads/main", tag_ref, tag_ref + "^{}")
        refs = {ref: oid for oid, ref in (line.split() for line in output.splitlines())}
        return refs.get("refs/heads/main"), refs.get(tag_ref), refs.get(tag_ref + "^{}")

    def ensure_refs(self):
        remote, oid, peeled = self.refs()
        require(remote, "找不到远端主分支")
        run("git", "merge-base", "--is-ancestor", remote, self.head)
        ref = "refs/tags/" + self.tag
        if oid:
            require(peeled == self.head and remote == self.head, "已有远端标签或主干与本次提交不符")
            if not git("tag", "--list", self.tag):
                run("git", "fetch", "--no-tags", "origin", ref + ":" + ref)
        if not git("tag", "--list", self.tag):
            run("git", "tag", "-a", self.tag, "-m", self.title, self.head)
        require(git("cat-file", "-t", ref) == "tag" and git("rev-parse", ref + "^{commit}") == self.head,
                "本地注释标签没有绑定本次提交")
        self.local_tag = git("rev-parse", ref)
        if not oid:
            origin(self.repo)
            clean_head(self.head)
            run("git", "push", "--atomic", "origin", self.head + ":refs/heads/main", ref + ":" + ref)
        self.check_refs()

    def check_refs(self):
        origin(self.repo)
        clean_head(self.head)
        require(self.refs() == (self.head, self.local_tag, self.head), "远端主干或注释标签发生变化")
        ref = self.api(self.route + "/git/ref/tags/" + self.tag)
        require(ref["object"]["type"] == "tag" and ref["object"]["sha"] == self.local_tag, "GitHub 标签对象不符")
        tag = self.api(self.route + "/git/tags/" + self.local_tag)
        require(tag["tag"] == self.tag and tag["object"]["type"] == "commit" and tag["object"]["sha"] == self.head,
                "GitHub 标签没有指向通过 CI 的提交")

    def validate_release(self, body, draft):
        require(body.get("id") == self.rid and body.get("node_id") == self.node and
                body.get("draft") is draft and body.get("prerelease") is False and
                body.get("tag_name") == self.tag and body.get("target_commitish") == self.head and
                body.get("name") == self.title and (body.get("body") or "").replace("\r\n", "\n").strip() == self.notes,
                "Release 身份、提交、说明或可见性发生变化")

    def reconcile(self, draft=True, complete=False):
        route = self.route + f"/releases/{self.rid}"
        release = self.api(route)
        self.validate_release(release, draft)
        current = check_assets(release["assets"], self.files, complete=complete, pinned=self.pinned)
        listed = check_assets(self.api(route + "/assets?per_page=100"), self.files,
                              complete=complete, pinned=self.pinned)
        require(current == listed, "Release 详情与资产列表不一致")
        self.pinned = current
        return release

    def download(self):
        for name, (asset_id, _) in self.pinned.items():
            url = self.route + f"/releases/assets/{asset_id}"
            with tempfile.TemporaryDirectory(prefix="readback-", dir=self.folder) as directory:
                copy = Path(directory) / name
                with copy.open("xb") as fp:
                    run("gh", "api", "--hostname", "github.com", "-H", "Accept: application/octet-stream",
                        url, stdout=fp)
                require(copy.stat().st_size == self.files[name]["size"] and sha(copy) == self.files[name]["sha256"],
                        f"下载复核失败 {name}")
            print(f"已回读 {name}  {self.files[name]['sha256']}", flush=True)

    def publish(self, draft_id, public):
        current = self.preflight(public)
        if draft_id:
            require(len(current) == 1 and current[0]["draft"] is True and current[0]["id"] == draft_id,
                    "不能恢复指定草稿")
        else:
            require(not current, "已有同名 Release，请核查实际状态，禁止重复创建")
        self.ensure_refs()
        if draft_id:
            created = current[0]
        else:
            created = self.api(self.route + "/releases", "POST", {
                "tag_name": self.tag, "name": self.title, "target_commitish": self.head,
                "body": self.notes, "draft": True, "prerelease": False,
            })
        self.rid, self.node = created["id"], created["node_id"]
        require(type(self.rid) is int and self.rid > 0 and self.node, "未获取草稿 ID")
        print(f"已绑定草稿 {self.rid}，中断后请先核对再使用 --resume-draft {self.rid}", flush=True)
        self.validate_release(created, True)
        self.reconcile()
        for name in self.files:
            if name in self.pinned:
                continue
            self.reconcile()
            require(name not in self.pinned, "检测到并发上传，已保留草稿")
            path = self.folder / name
            require(sha(path) == self.files[name]["sha256"], "待上传文件已改变")
            endpoint = f"https://uploads.github.com/{self.route}/releases/{self.rid}/assets?name={quote(name)}"
            uploaded = self.api(endpoint, "POST", path=path)
            require(uploaded["name"] == name, "返回了错误的资产名")
            self.pinned.update(check_assets([uploaded], self.files, complete=False))
            print(f"已上传 {name}", flush=True)
        self.reconcile(complete=True)
        self.download()
        self.check_refs()
        self.reconcile(complete=True)
        if not public:
            print(f"三端草稿已就绪。公开时请使用同一提交并追加 --resume-draft {self.rid} --publish --confirm-exclusive-writer")
            return
        latest = self.preflight(True)
        require(len(latest) == 1 and latest[0]["id"] == self.rid, "发布目标已改变")
        self.check_refs()
        self.reconcile(complete=True)
        print("所有资产已按 ID 回读。正在公开已核验的唯一草稿。", flush=True)
        reply = self.api(self.route + f"/releases/{self.rid}", "PATCH",
                         {"draft": False, "prerelease": False, "make_latest": "true"})
        self.validate_release(reply, False)
        check_assets(reply["assets"], self.files, complete=True, pinned=self.pinned)
        self.check_refs()
        self.reconcile(draft=False, complete=True)
        self.download()
        self.reconcile(draft=False, complete=True)
        for path in ("latest", "tags/" + self.tag):
            remote = self.api(self.route + "/releases/" + path)
            self.validate_release(remote, False)
            check_assets(remote["assets"], self.files, complete=True, pinned=self.pinned)
        print("已公开并重新核验 https://github.com/" + self.repo + "/releases/tag/" + self.tag)


def execute(args):
    tag, code = version((ROOT / "app/build.gradle.kts").read_text())
    require(args.tag is None or args.tag == tag, f"请求与项目版本不一致，当前为 {tag}")
    require(all((ROOT / value).is_file() for value in [
        "app/src/tv/AndroidManifest.xml", "app/src/phone/AndroidManifest.xml",
        "macos/Info.plist", "macos/Sources/App/Main.swift", "scripts/macos.sh"
    ]), "缺少客户端源码")
    if args.command == "ci":
        ci(tag, code, False)
        return
    require(args.publish == args.confirm_exclusive_writer, "公开发布需要 --publish 和 --confirm-exclusive-writer 同时使用")
    require(args.resume_draft is None or args.resume_draft > 0, "草稿 ID 无效")
    notes = changelog(tag, (ROOT / "CHANGELOG.md").read_text())
    head = clean_head()
    origin(args.repo)
    require(git("branch", "--show-current") == "main", "请先将已测试的功能合流到 main")
    require(shutil.which("gh"), "请在已登录 GitHub CLI 的终端发版")
    require(os.environ.get("KEYSTORE_PATH") or (ROOT / "keystore.properties").is_file(), "缺少 Android 正式签名")
    if not args.skip_tests:
        ci(tag, code, True)
    files = verify_receipt(head, tag, code)
    with tempfile.TemporaryDirectory(prefix="purestream-release-") as directory:
        stage = Path(directory)
        for name in files:
            shutil.copyfile(DIST / name, stage / name)
        require(manifest(stage, tag) == files, "暂存文件与 CI 结果不一致")
        local_checks(tag, code, stage)
        clean_head(head)
        github = GitHub(args.repo, tag, head, files, notes, stage)
        github.publish(args.resume_draft, args.publish)


def main():
    parser = argparse.ArgumentParser(prog=ENTRY, description="PureStream 三端构建与发版")
    commands = parser.add_subparsers(dest="command", required=True)
    build = commands.add_parser("ci", help="对应 local-ci.sh ci --all")
    build.add_argument("tag", nargs="?")
    release = commands.add_parser("release")
    release.add_argument("tag")
    release.add_argument("--repo", default=DEFAULT)
    release.add_argument("--skip-tests", action="store_true", help="仅接受相同提交和文件的完整 CI 记录")
    release.add_argument("--resume-draft", type=int, help="按 ID 恢复本次发布的已有草稿，不替换已有资产")
    release.add_argument("--publish", action="store_true")
    release.add_argument("--confirm-exclusive-writer", action="store_true")
    args = parser.parse_args()
    common = Path(git("rev-parse", "--git-common-dir"))
    with (common / "purestream-suite.lock").open("a") as guard:
        fcntl.flock(guard, fcntl.LOCK_EX | fcntl.LOCK_NB)
        DIST.mkdir(exist_ok=True)
        require(not DIST.is_symlink(), "dist 不能指向其他目录")
        execute(args)


if __name__ == "__main__":
    try:
        main()
    except (Failure, OSError, ValueError, KeyError, subprocess.CalledProcessError) as error:
        sys.exit(f"三端任务已停止，未自动重试写操作。请核对当前分支、标签和草稿状态。\n{error}")
