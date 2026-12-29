"""Check the unsigned Strata IPA against the app, manifest and generated feed."""
import hashlib
import json
import os
from pathlib import Path
import plistlib
import stat
import sys
import zipfile


def require(condition, message):
    if not condition:
        raise ValueError(message)


def verify(app, build, repository):
    package = build / "Strata.ipa"
    manifest = json.loads((build / "ios-build-manifest.json").read_text(encoding="utf-8"))
    source = json.loads((build / "source.json").read_text(encoding="utf-8"))
    require(package.stat().st_size == manifest["ipa_size"], "IPA size mismatch")
    require(hashlib.sha256(package.read_bytes()).hexdigest() == manifest["ipa_sha256"],
            "IPA checksum mismatch")
    prefix = "Payload/Strata.app/"
    files = {prefix + p.relative_to(app).as_posix(): p for p in app.rglob("*")
             if p.is_symlink() or p.is_file()}
    with zipfile.ZipFile(package) as archive:
        entries = [info for info in archive.infolist() if not info.is_dir()]
        require(len(entries) == len(files) and {i.filename for i in entries} == set(files),
                "extra, missing or duplicate IPA files")
        for info in entries:
            path = files[info.filename]
            mode = info.external_attr >> 16
            require(stat.S_ISLNK(mode) == path.is_symlink(), f"file type mismatch for {info.filename}")
            expected = os.fsencode(os.readlink(path)) if path.is_symlink() else path.read_bytes()
            require(archive.read(info) == expected, f"content mismatch for {info.filename}")
        for name in ("Strata", "Info.plist", "Assets.car", "default.metallib"):
            require(archive.getinfo(prefix + name).file_size > 0, f"empty {name}")
        require(archive.getinfo(prefix + "Strata").external_attr >> 16 & stat.S_IXUSR,
                "missing IPA executable bit")
        plist = plistlib.loads(archive.read(prefix + "Info.plist"))
    bundle = "com.strata.app"
    require(plist["CFBundleIdentifier"] == bundle, "wrong application bundle")
    apps = [item for item in source["apps"] if item["bundleIdentifier"] == bundle]
    require(len(apps) == 1, "expected exactly one Strata feed entry")
    release = apps[0]["versions"][0]
    require(release["size"] == manifest["ipa_size"], "feed size mismatch")
    for key, field, prop in (
        ("version", "version", "CFBundleShortVersionString"),
        ("build", "buildVersion", "CFBundleVersion"),
        ("min_ios_version", "minOSVersion", "MinimumOSVersion"),
    ):
        require(manifest[key] == release[field] == plist[prop], f"{key} mismatch")
    expected_url = f"https://github.com/{repository}/releases/download/v{manifest['version']}/Strata.ipa"
    require(release.get("downloadURL") == expected_url, "feed download URL mismatch")
    return len(files)


if __name__ == "__main__":
    count = verify(Path(sys.argv[1]), Path(sys.argv[2]), sys.argv[3])
    print(f"PASS Strata IPA, {count} files match the release app, manifest and feed verified")
