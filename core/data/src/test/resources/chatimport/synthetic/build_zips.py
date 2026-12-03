#!/usr/bin/env python3
"""Builds the synthetic export zips from the readable trees next to this script.

Everything here is invented for Locus's tests (no real export, no personal data). The trees follow
the structure of current exports as public sources describe it (docs/design/import-chats.md):

- chatgpt-2026-11/        -> chatgpt-2026-11.zip: one zip, conversations sharded, with the viewer,
                             manifest, sidecar files and an attachment blob.
- claude-2026-11/<cat>/   -> claude-2026-11-download/<cat>.zip: Claude's per-category zips, plus the
                             manifest the email link downloads.

JSON is minified as the vendors ship it: ChatGPT compact UTF-8, Claude on one line with every
non-ASCII character escaped. Entries are sorted and dated alike, so a rebuild is byte-for-byte the
same. ExportFixturesTest checks the zips still match the trees. Run: python3 build_zips.py
"""
import json
import shutil
import zipfile
from pathlib import Path

HERE = Path(__file__).resolve().parent
STAMP = (2026, 11, 20, 10, 0, 0)


def payload(path: Path, ascii_only: bool) -> bytes:
    if path.suffix != ".json":
        return path.read_bytes()
    data = json.loads(path.read_text(encoding="utf-8"))
    return json.dumps(data, ensure_ascii=ascii_only, separators=(",", ":")).encode("utf-8")


def build(tree: Path, out: Path, ascii_only: bool) -> None:
    with zipfile.ZipFile(out, "w", zipfile.ZIP_DEFLATED) as z:
        for path in sorted(p for p in tree.rglob("*") if p.is_file()):
            info = zipfile.ZipInfo(path.relative_to(tree).as_posix(), STAMP)
            info.compress_type = zipfile.ZIP_DEFLATED
            info.external_attr = 0o644 << 16
            z.writestr(info, payload(path, ascii_only))


def main() -> None:
    build(HERE / "chatgpt-2026-11", HERE / "chatgpt-2026-11.zip", ascii_only=False)
    claude = HERE / "claude-2026-11"
    download = HERE / "claude-2026-11-download"
    download.mkdir(exist_ok=True)
    for category in sorted(p for p in claude.iterdir() if p.is_dir()):
        build(category, download / f"{category.name}.zip", ascii_only=True)
    for manifest in claude.glob("manifest-*.json"):
        shutil.copyfile(manifest, download / manifest.name)


if __name__ == "__main__":
    main()
