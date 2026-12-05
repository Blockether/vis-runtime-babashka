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
            "session_worker.clj",
            "session_eval.clj",
            "session_bindings.clj",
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
    **{
        path.relative_to(ROOT / "src").as_posix(): path.relative_to(ROOT).as_posix()
        for path in (ROOT / "src" / "vis").rglob("*")
        if path.is_file()
    },
}


def check_descriptor():
    descriptor = json.loads((ROOT / FILES["vis-runtime.json"]).read_text())
    assert descriptor["roles"] == ["extension", "session"]
    assert "session" in descriptor["commands"]
    windows = descriptor["platforms"]["windows-x64"]
    assert windows["unavailable"] == ["session"]
    assert set(windows["commands"]) == {"package", "extension"}
    pages = descriptor["docs"]["pages"]
    paths = {page["path"] for page in pages}
    assert len(paths) == len(pages)
    assert paths == {p.relative_to(ROOT).as_posix() for p in (ROOT / "docs" / "manual").glob("*.md")}
    return {path: path for path in paths}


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
    docs = check_descriptor()
    platform, archive = sys.argv[1:]
    executable = "bb.exe" if platform == "windows-x64" else "bb"
    check(archive, FILES | docs, executable)
