"""Offline fixtures for the unsigned iOS archive gate, no Apple SDK needed."""
import hashlib
import json
from pathlib import Path
import plistlib
import tempfile
import unittest
import zipfile

from verify_ipa import verify


class PackageTest(unittest.TestCase):
    def setUp(self):
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.build = Path(folder.name)
        self.app = self.build / "Strata.app"
        self.app.mkdir()
        (self.app / "Info.plist").write_bytes(plistlib.dumps({
            "CFBundleIdentifier": "com.strata.app", "CFBundleShortVersionString": "1.2.3",
            "CFBundleVersion": "4", "MinimumOSVersion": "16.0",
        }, fmt=plistlib.FMT_BINARY))
        for name in ("Strata", "Assets.car", "default.metallib"):
            (self.app / name).write_bytes(b"fixture")

    def verify_package(self):
        return verify(self.app, self.build, "fixture/strata")

    def package(self, *, stale=False, executable=True, feed_build="4", bad_hash=False,
                download_version="1.2.3"):
        package = self.build / "Strata.ipa"
        with zipfile.ZipFile(package, "w") as archive:
            for path in self.app.iterdir():
                info = zipfile.ZipInfo("Payload/Strata.app/" + path.name)
                info.create_system = 3
                info.external_attr = (0o100755 if executable else 0o100644) << 16
                archive.writestr(info, path.read_bytes())
            if stale:
                archive.writestr("Payload/Old.app/Info.plist", b"old")
        size = package.stat().st_size
        digest = hashlib.sha256(package.read_bytes()).hexdigest()
        manifest = {"ipa_size": size, "ipa_sha256": "bad" if bad_hash else digest,
                    "version": "1.2.3", "build": "4", "min_ios_version": "16.0"}
        release = {"size": size, "version": "1.2.3", "buildVersion": feed_build, "minOSVersion": "16.0"}
        release["downloadURL"] = f"https://github.com/fixture/strata/releases/download/v{download_version}/Strata.ipa"
        feed = {"apps": [{"bundleIdentifier": "com.strata.app", "versions": [release]}]}
        for name, data in (("ios-build-manifest.json", manifest), ("source.json", feed)):
            (self.build / name).write_text(json.dumps(data), encoding="utf-8")

    def test_valid_archive(self):
        self.package()
        self.assertEqual(self.verify_package(), 4)

    def test_rejects_stale_files_even_with_matching_checksum(self):
        self.package(stale=True)
        with self.assertRaisesRegex(ValueError, "extra"):
            self.verify_package()

    def test_rejects_changed_app(self):
        self.package()
        (self.app / "Assets.car").write_bytes(b"new")
        with self.assertRaisesRegex(ValueError, "content mismatch"):
            self.verify_package()

    def test_rejects_missing_executable_bit(self):
        self.package(executable=False)
        with self.assertRaisesRegex(ValueError, "executable bit"):
            self.verify_package()

    def test_rejects_wrong_feed_version(self):
        self.package(feed_build="3")
        with self.assertRaisesRegex(ValueError, "build mismatch"):
            self.verify_package()

    def test_rejects_previous_download(self):
        self.package(download_version="1.2.2")
        with self.assertRaisesRegex(ValueError, "download URL"):
            self.verify_package()

    def test_rejects_wrong_checksum(self):
        self.package(bad_hash=True)
        with self.assertRaisesRegex(ValueError, "checksum"):
            self.verify_package()


if __name__ == "__main__":
    unittest.main()
