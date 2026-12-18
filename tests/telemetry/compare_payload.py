#!/usr/bin/env python3
"""Verify the native+weight identity needed to carry over engine QA to a UI-only candidate."""
import argparse
import hashlib
import json
from pathlib import Path
from zipfile import ZipFile

p = argparse.ArgumentParser(description=__doc__)
p.add_argument("frozen", type=Path, help="already-tested APK for an ABI")
p.add_argument("candidate", type=Path, help="new APK for the same ABI")
a = p.parse_args()

def digest(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()

def index(path):
    files = {}
    with ZipFile(path) as apk:
        if len(set(apk.namelist())) != len(apk.namelist()):
            raise SystemExit(f"duplicate APK ZIP entry: {path}")
        for file in apk.namelist():
            if file.startswith(("lib/", "assets/models/")) and not file.endswith("/"):
                with apk.open(file) as stream:
                    files[file] = hashlib.file_digest(stream, "sha256").hexdigest()
        if not any(x.startswith("lib/") for x in files) or not any(x.startswith("assets/models/") for x in files):
            raise SystemExit(f"missing native library or bundled graph assets: {path}")
        dex = {}
        for file in apk.namelist():
            if "/" not in file and file.startswith("classes") and file.endswith(".dex"):
                with apk.open(file) as stream:
                    dex[file] = hashlib.file_digest(stream, "sha256").hexdigest()
    return files, dex

frozen, olddex = index(a.frozen)
candidate, newdex = index(a.candidate)
only_old = sorted(frozen.keys() - candidate.keys())
only_new = sorted(candidate.keys() - frozen.keys())
changed = sorted(x for x in frozen.keys() & candidate.keys() if frozen[x] != candidate[x])
identical = not (only_old or only_new or changed)
print(json.dumps({
    "frozen_apk_sha256": digest(a.frozen),
    "candidate_apk_sha256": digest(a.candidate),
    "native_and_models_identical": identical,
    "different_by_hash": changed,
    "missing_in_candidate": only_old,
    "new_in_candidate": only_new,
    "dex_changed": olddex != newdex,
    "frozen_entries": frozen,
    "candidate_entries": candidate,
}, ensure_ascii=False, indent=2))
raise SystemExit(0 if identical else 1)
