"""Check the runtime package file list and contents."""

import json
import sys
import tarfile
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
FILES = {
    "LICENSE": "LICENSE",
    "vis-tests.json": "vis-tests.json",
    "vis-runtime.json": "vis-runtime.json",
    **{
        name: f"src/{name}"
        for name in (
            "vis.clj",
            "bb.edn",
            "package_tool.clj",
            "extension_worker.clj",
            "extension_bindings.clj",
            "session_peer.clj",
            "session_context.clj",
            "session_wire.clj",
            "session_tools.clj",
            "session_eval.clj",
            "session_data.clj",
            "session_state.clj",
            "session_results.clj",
        )
    },
    **{
        path.relative_to(ROOT / "src").as_posix(): path.relative_to(ROOT).as_posix()
        for path in (ROOT / "src" / "vis").rglob("*")
        if path.is_file()
    },
}


def check_descriptor():
    descriptor = json.loads((ROOT / FILES["vis-runtime.json"]).read_text())
    assert descriptor["descriptor_version"] == 3
    assert "protocol_version" not in descriptor
    assert descriptor["roles"] == ["extension", "session"]
    assert descriptor["protocols"] == {"session": 2, "extension": 1}
    assert descriptor["interpreter"] == {"token": "bb", "min_version": "1.12.214", "version_prefix": "babashka v"}
    assert "session" in descriptor["platforms"]["windows-arm64"]["unavailable"]
    assert descriptor["session"]["presentation"]["guides"]["project"]["separator"] == "/"
    probes = json.loads((ROOT / "vis-tests.json").read_text())
    assert "expand-home" in probes["home"]
    version, *archives = (ROOT / "release.lock").read_text().splitlines()
    for row in archives:
        tag, suffix, digest = row.split()
        artifact = probes["archives"][tag]
        assert artifact["url"].endswith(f"/v{version.split()[0]}/babashka-{version.split()[0]}-{suffix}")
        assert artifact["sha256"] == digest
    assert all(command[0] == "${bb}" for command in descriptor["commands"].values())
    assert descriptor["commands"]["session"] == [
        "${bb}",
        "--config",
        "${runtime_dir}/bb.edn",
        "--classpath",
        "${runtime_dir}",
        "${runtime_dir}/session_peer.clj",
    ]
    windows = descriptor.get("platforms", {}).get("windows-x64", {})
    assert "session" not in windows.get("unavailable", [])
    assert windows.get("commands", {}).get("session", descriptor["commands"]["session"]) == descriptor["commands"]["session"]
    pages = descriptor["docs"]["pages"]
    paths = {page["path"] for page in pages}
    assert len(paths) == len(pages)
    assert paths == {p.relative_to(ROOT).as_posix() for p in (ROOT / "docs" / "manual").glob("*.md")}
    return {path: path for path in paths}


def check(archive, files):
    with tarfile.open(archive, "r:gz") as package:
        names = package.getnames()
        assert not {"bb", "bb.exe"}.intersection(Path(name).name for name in names), names
        assert sorted(names) == sorted(files), names
        assert all(member.isfile() for member in package.getmembers()), names
        for name, path in files.items():
            with package.extractfile(name) as contents:
                assert contents.read() == (ROOT / path).read_bytes(), name


if __name__ == "__main__":
    docs = check_descriptor()
    check(sys.argv[1], FILES | docs)
