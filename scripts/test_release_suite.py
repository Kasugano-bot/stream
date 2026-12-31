"""Exercise release transitions offline, including interrupted uploads and concurrent writes."""
import importlib.util
import json
from pathlib import Path
from tempfile import TemporaryDirectory
from unittest import TestCase, main, mock
import zipfile

spec = importlib.util.spec_from_file_location("suite", Path(__file__).with_name("release-suite.py"))
suite = importlib.util.module_from_spec(spec)
spec.loader.exec_module(suite)
TAG = "v1.5.0"
COMMIT = "a" * 40


class Fixture(suite.GitHub):
    def __init__(self, files, folder):
        super().__init__("owner/repository", TAG, COMMIT, files, "notes", folder)
        self.remote = None
        self.downloads = []
        self.changed = False
        self.uploaded = []
        self.abort_at = -1
        self.external = None
        self.make_public = 0

    def preflight(self, publishing):
        return [self.remote] if self.remote else []

    def ensure_refs(self):
        self.check_refs()

    def check_refs(self):
        suite.require(not self.changed, "remote head moved")

    def api(self, endpoint, method="GET", payload=None, path=None):
        if method == "POST" and path is None:
            self.remote = dict(payload, id=123, node_id="release", assets=[])
            return self.remote
        if method == "POST":
            if len(self.uploaded) == self.abort_at:
                raise ConnectionError("interrupted")
            self.uploaded.append(path.name)
            index = len(self.uploaded)
            record = dict(id=index, node_id=f"node{index}", name=path.name,
                          size=path.stat().st_size, state="uploaded", digest="sha256:" + suite.sha(path))
            self.remote["assets"].append(record)
            return record
        if method == "PATCH":
            self.make_public += 1
            self.remote.update(payload)
            return self.remote
        if "/assets?" in endpoint:
            return self.remote["assets"]
        return self.remote

    def download(self):
        self.downloads.append((self.remote["draft"], len(self.pinned)))
        if self.external:
            self.external(self)


class SuiteTests(TestCase):
    def setUp(self):
        self.directory = TemporaryDirectory()
        self.addCleanup(self.directory.cleanup)
        self.folder = Path(self.directory.name)
        self.names = suite.products(TAG)
        for name in self.names:
            path = self.folder / name
            with zipfile.ZipFile(path, "w") as archive:
                archive.writestr("fixture", name)
            (self.folder / (name + ".sha256")).write_text(suite.sha(path) + "  " + name + "\n")
        self.files = suite.manifest(self.folder, TAG)
        self.gh = Fixture(self.files, self.folder)

    def test_three_distinct_products(self):
        self.assertEqual(len(self.files), 6)
        self.assertTrue(self.names[-1].endswith("-macos-arm64.zip"))
        self.assertEqual(sum(n.endswith(".apk") for n in self.names), 2)
        self.assertEqual(sum(n.endswith(".sha256") for n in self.files), 3)

    def test_apksigner_37_and_legacy(self):
        report = "".join(f"Verified using v{n} scheme (test): true\n" for n in (1, 2, 3))
        report += "Number of signers: 1\nV3.0 Signer: certificate SHA-256 digest: " + "B0" * 32
        report += "\nV3.0 Signer: public key SHA-256 digest: " + "c" * 64 + "\n"
        for style in (report, report.replace("V3.0 Signer:", "Signer #1")):
            self.assertEqual(suite.apk_signer(style, legacy=True), "b0" * 32)
        for bad in [report + report, report.replace("signers: 1", "signers: 2"),
                    report.replace("certificate", "public key"), report + "CN=Android Debug",
                    report.replace("v3 scheme", "v3.1 scheme"), report.replace("v1 scheme", "v9 scheme")]:
            with self.assertRaises(suite.Failure):
                suite.apk_signer(bad, legacy=True)
        self.assertEqual(suite.apk_signer(report.replace("v1 scheme", "v9 scheme"), legacy=False), "b0" * 32)

    def test_backup_cross_check(self):
        fixture = suite.ROOT / "app/src/test/resources/macos-v2.json"
        android = self.folder / "Android.json"
        returned = self.folder / "Swift.json"
        value = json.loads(fixture.read_text())
        value["exportedAtEpochMs"] += 555
        value["followGroups"][0]["id"] = "new-id"
        android.write_text(json.dumps(value))
        returned.write_text(json.dumps(value))
        suite.cross_check_backup(android, returned, fixture)
        value["followGroups"][0]["id"] = "changed"
        returned.write_text(json.dumps(value))
        with self.assertRaises(suite.Failure):
            suite.cross_check_backup(android, returned, fixture)
        value["followGroups"][0]["id"] = "new-id"
        value["followedRooms"][0]["roomId"] = "changed"
        returned.write_text(json.dumps(value))
        with self.assertRaises(suite.Failure):
            suite.cross_check_backup(android, returned, fixture)

    def test_bad_checksum(self):
        for name in self.names:
            path = self.folder / (name + ".sha256")
            original = path.read_text()
            path.write_text("0" * 64 + "  " + name)
            with self.assertRaises(suite.Failure):
                suite.manifest(self.folder, TAG)
            path.write_text(original)

    def test_missing_product(self):
        for name in self.names:
            path = self.folder / name
            saved = path.read_bytes()
            path.unlink()
            with self.assertRaises(suite.Failure):
                suite.manifest(self.folder, TAG)
            path.write_bytes(saved)

    def test_version_and_changelog(self):
        source = (suite.ROOT / "app/build.gradle.kts").read_text()
        tag, code = suite.version(source)
        self.assertTrue(suite.SEMVER.fullmatch(tag))
        self.assertTrue(int(code) > 152)
        with self.assertRaises(suite.Failure):
            suite.version(source.replace("val tvVersionCode = " + code, "val tvVersionCode = 152"))
        with self.assertRaises(suite.Failure):
            suite.version(source.replace('val tvVersionName = "', 'val tvVersionName = "1.0.'))
        notes = f"# Changelog\n## [{tag[1:]}] - date\n说明\n---\n## [old]\nold"
        self.assertEqual(suite.changelog(tag, notes), "说明")
        with self.assertRaises(suite.Failure):
            suite.changelog(tag, notes + "\n" + notes)

    def test_origin_pins_owner_and_repository(self):
        with mock.patch.object(suite, "git", return_value="https://github.com/other/stream.git"):
            with self.assertRaises(suite.Failure):
                suite.origin(suite.DEFAULT)
        with mock.patch.object(suite, "git", return_value="https://github.com/Kasugano-bot/stream.git\nother"):
            with self.assertRaises(suite.Failure):
                suite.origin(suite.DEFAULT)

    def test_publication_verifies_before_and_after(self):
        self.gh.publish(None, True)
        self.assertEqual(self.gh.downloads, [(True, 6), (False, 6)])
        self.assertFalse(self.gh.remote["draft"])
        self.assertEqual(self.gh.make_public, 1)
        with self.assertRaises(suite.Failure):
            self.gh.publish(None, True)
        with self.assertRaises(suite.Failure):
            self.gh.publish(123, True)
        self.assertEqual(self.gh.make_public, 1)

    def test_resume_only_missing_assets(self):
        self.gh.abort_at = 3
        with self.assertRaises(ConnectionError):
            self.gh.publish(None, True)
        self.assertTrue(self.gh.remote["draft"])
        self.assertEqual(len(self.gh.uploaded), 3)
        self.gh.abort_at = -1
        with self.assertRaises(suite.Failure):
            self.gh.publish(99, True)
        self.gh.publish(123, True)
        self.assertEqual(len(self.gh.uploaded), 6)
        self.assertEqual(len(set(self.gh.uploaded)), 6)

    def test_draft_only_then_publish(self):
        self.gh.publish(None, False)
        self.assertEqual(self.gh.make_public, 0)
        self.assertEqual(self.gh.downloads, [(True, 6)])
        self.gh.publish(123, True)
        self.assertEqual(self.gh.make_public, 1)
        self.assertEqual(len(self.gh.uploaded), 6)

    def test_refuse_mutation_before_publication(self):
        mutations = [
            lambda g: g.remote["assets"].pop(),
            lambda g: g.remote["assets"].append(g.remote["assets"][0]),
            lambda g: g.remote["assets"][0].update(state="starter"),
            lambda g: g.remote["assets"][0].update(id=800),
            lambda g: g.remote["assets"][0].update(node_id="wrong"),
            lambda g: g.remote["assets"][0].update(digest="sha256:" + "f"*64),
            lambda g: g.remote["assets"][0].pop("digest"),
            lambda g: g.remote["assets"][0].update(size=1),
            lambda g: g.remote.update(target_commitish="main"),
            lambda g: g.remote.update(tag_name="v9.0.0"),
            lambda g: g.remote.update(id=789),
            lambda g: setattr(g, "changed", True),
        ]
        for change in mutations:
            github = Fixture(self.files, self.folder)
            github.external = change
            with self.assertRaises(suite.Failure):
                github.publish(None, True)
            self.assertEqual(github.make_public, 0)

    def test_skip_requires_unchanged_receipt(self):
        receipt = self.folder / "receipt.json"
        with mock.patch.object(suite, "DIST", self.folder), mock.patch.object(suite, "RECEIPT", receipt):
            receipt.write_text(suite.json.dumps(dict(commit=COMMIT, tag=TAG, code="153", files=self.files, schema=1)))
            self.assertEqual(suite.verify_receipt(COMMIT, TAG, "153"), self.files)
            with self.assertRaises(suite.Failure):
                suite.verify_receipt("b"*40, TAG, "153")
            with self.assertRaises(suite.Failure):
                suite.verify_receipt(COMMIT, TAG, "154")
            (self.folder / self.names[-1]).write_bytes(b"corrupt")
            with self.assertRaises(suite.Failure):
                suite.verify_receipt(COMMIT, TAG, "153")


if __name__ == "__main__":
    main(buffer=True)
