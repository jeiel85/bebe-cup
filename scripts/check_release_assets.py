"""Checks the GitHub release assets that installed apps download (public contract).

    python3 scripts/check_release_assets.py [--repo owner/name]

1. The face-ID model (FaceIdModelStore: URL, SIZE_BYTES, SHA256) still downloads
   with exactly the pinned size and SHA-256. If the `face-id-model-v1` asset is
   deleted or replaced, every new 아이 얼굴 구분 download fails in the app.
2. `releases/latest` is an app release, not the model's prerelease, and its
   update.json is there: the GitHub build's updater reads
   releases/latest/download/update.json (GithubUpdateManifest.latestUrl).

Run weekly and on changes by .github/workflows/release-assets.yml.
Uses GITHUB_TOKEN for the API call when set.
"""
from __future__ import annotations

import argparse
import hashlib
import json
import os
import re
import sys
import urllib.request
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
MODEL_STORE = ROOT / "app/src/main/java/com/bebecup/app/ai/faceid/FaceIdModelStore.kt"
MODEL_TAG = "face-id-model-v1"
USER_AGENT = "bebecup-release-asset-check"


def pinned_model(source: str) -> dict:
    """URL, size and SHA-256 pinned in FaceIdModelStore.kt (the values the app checks)."""

    def const(name: str, pattern: str) -> str:
        match = re.search(rf"const val {name} = {pattern}", source)
        if not match:
            raise ValueError(f"FaceIdModelStore.kt: {name} not found")
        return match.group(1)

    file_name = const("FILE_NAME", r'"([^"]+)"')
    url = const("URL", r'"([^"]+)"').replace("$FILE_NAME", file_name)
    size = int(const("SIZE_BYTES", r"([0-9_]+)L").replace("_", ""))
    sha256 = const("SHA256", r'"([0-9a-f]{64})"')
    return {"url": url, "size": size, "sha256": sha256}


def _open(url: str, token: str | None = None):
    request = urllib.request.Request(url, headers={"User-Agent": USER_AGENT})
    if token:
        request.add_header("Authorization", f"Bearer {token}")
    return urllib.request.urlopen(request, timeout=60)


def check_model(pinned: dict) -> list[str]:
    digest = hashlib.sha256()
    size = 0
    with _open(pinned["url"]) as response:
        while chunk := response.read(1 << 16):
            size += len(chunk)
            digest.update(chunk)
            if size > pinned["size"]:
                break
    problems = []
    if size != pinned["size"]:
        problems.append(f"model size {size} != pinned {pinned['size']} ({pinned['url']})")
    elif digest.hexdigest() != pinned["sha256"]:
        problems.append(f"model SHA-256 {digest.hexdigest()} != pinned {pinned['sha256']}")
    return problems


def check_latest(repo: str, token: str | None) -> list[str]:
    with _open(f"https://api.github.com/repos/{repo}/releases/latest", token) as response:
        latest = json.load(response)
    tag = latest.get("tag_name", "")
    problems = []
    if tag == MODEL_TAG or latest.get("prerelease"):
        problems.append(f"releases/latest is {tag!r}; the GitHub updater needs an app release there")
    names = {asset.get("name") for asset in latest.get("assets", [])}
    if "update.json" not in names:
        problems.append(f"releases/latest ({tag}) has no update.json; the GitHub build cannot see new versions")
    return problems


def main(argv: list[str]) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--repo", default=os.environ.get("GITHUB_REPOSITORY", "jeiel85/bebecup-android"))
    args = parser.parse_args(argv)
    pinned = pinned_model(MODEL_STORE.read_text(encoding="utf-8"))
    problems = check_model(pinned) + check_latest(args.repo, os.environ.get("GITHUB_TOKEN"))
    for problem in problems:
        print(f"::error::{problem}")
    if not problems:
        print(f"ok: {pinned['url']} ({pinned['size']} bytes, SHA-256 matches); releases/latest has update.json")
    return 1 if problems else 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
