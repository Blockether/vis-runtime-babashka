"""Check the runtime package file list and contents."""

import json
import sys
import tarfile
from pathlib import Path


ROOT = Path(__file__).resolve().parents[1]
FILES = {
    "vis-runtime.json": "vis-runtime.json",
    **{
        name: f"src/{name}"
        for name in (
            "vis.clj",
            "bb.edn",
            "package_tool.clj",
            "extension_worker.clj",
            "extension_bindings.clj",
            "extension_sdk.bb",
            "session_worker.clj",
            "session_eval.clj",
            "session_sdk.clj",
            "session_checkpoint.clj",
            "session_services.clj",
            "session_tasks.clj",
            "session_views.clj",
            "session_coordination.clj",
            "session_transfer.clj",
            "session_migration.clj",
            "legacy_blake2b.clj",
        )
    },
    "extension_ui.bb": "generated/extension_ui.bb",
    "session_ui.bb": "generated/session_ui.bb",
    **{f"session/{name}.txt": f"session/{name}.txt" for name in ("core", "capabilities", "tool")},
}


def check_descriptor():
    descriptor = json.loads((ROOT / FILES["vis-runtime.json"]).read_text())
    assert descriptor["roles"] == ["extension", "session"]
    assert "session" in descriptor["commands"]
    windows = descriptor["platforms"]["windows-x64"]
    assert windows["unavailable"] == ["session"]
    assert set(windows["commands"]) == {"package", "extension"}


def check(archive, files, executable):
    with tarfile.open(archive, "r:gz") as package:
        names = package.getnames()
        assert sorted(names) == sorted([*files, executable, "LICENSE"]), names
        assert all(member.isfile() for member in package.getmembers()), names
        assert package.getmember(executable).mode & 0o111, executable
        for name, path in files.items():
            with package.extractfile(name) as contents:
                assert contents.read() == (ROOT / path).read_bytes(), name


if __name__ == "__main__":
    check_descriptor()
    platform, archive = sys.argv[1:]
    executable = "bb.exe" if platform == "windows-x64" else "bb"
    check(archive, FILES, executable)
