"""Check the default and preview package file lists and contents."""

import json
import sys
import tarfile
from pathlib import Path


ROOT = Path(__file__).resolve().parents[1]
DEFAULT = {
    "vis-runtime.json": "vis-runtime.json",
    **{
        name: f"src/{name}"
        for name in (
            "worker.clj",
            "vis.clj",
            "bb.edn",
            "package_tool.clj",
            "extension_worker.clj",
            "extension_bindings.clj",
            "extension_sdk.bb",
        )
    },
    "extension_ui.bb": "generated/extension_ui.bb",
}
PREVIEW = {
    **DEFAULT,
    "vis-runtime.json": "vis-runtime-session-preview.json",
    **{
        name: f"src/{name}"
        for name in (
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
    "session_ui.bb": "generated/session_ui.bb",
    **{f"session/{name}.txt": f"session/{name}.txt" for name in ("core", "capabilities", "tool")},
}


def check_descriptors():
    default = json.loads((ROOT / DEFAULT["vis-runtime.json"]).read_text())
    preview = json.loads((ROOT / PREVIEW["vis-runtime.json"]).read_text())
    assert default["roles"] == ["extension"]
    assert preview["roles"] == ["extension", "session"]
    assert preview["version"] != default["version"]
    for role in ("package", "extension"):
        assert preview["commands"][role] == default["commands"][role]
    assert preview["platforms"] == {
        **default["platforms"],
        "windows-x64": {**default["platforms"]["windows-x64"], "unavailable": ["session"]},
    }
    assert "session" not in preview["platforms"]["windows-x64"]["commands"]
    assert preview["sandbox"]["network"] == {**default["sandbox"]["network"], "session": "policy"}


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
    check_descriptors()
    platform, default, preview = sys.argv[1:]
    executable = "bb.exe" if platform == "windows-x64" else "bb"
    check(default, DEFAULT, executable)
    check(preview, PREVIEW, executable)
