#!/usr/bin/env python3
"""Library file publish karo (Files system, 25 Dec 2026).

Owner order: koi bhi file add karne se pehle khud achi tarah
check karo. Ye script publish se pehle har entry check karta hai:
id unique, sawal/jawab khaali nahi, hawala (reference) lazmi,
category Durood nahi, size hadd ke andar. Check fail ho to kuch
publish nahi hota.

Usage:
  python3 scripts/publish-library-file.py \
      --id namaz-qa --title "Namaz Sawalat" \
      --description "Namaz ke sawalat/jawabat" \
      --input entries.json [--important]

entries.json: list of Q&A objects (starter qa wala format) ya
{"qa": [...]}. Naya version khud banta hai (purana version + 1);
purana version maujood ho to chhota delta file bhi banta hai
(sirf badlay hue sawalat + hataye gaye ids) taake user ka update
download chhota ho. Manifest (local-data/manifest.json) ki
"library" list update ho jati hai — git push ke baad file bina
app update sab phones par show hogi, notification ke saath.
"""
import argparse
import gzip
import hashlib
import json
import re
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
LOCAL_DATA = ROOT / "local-data"
LIBRARY_DIR = LOCAL_DATA / "library"
MANIFEST = LOCAL_DATA / "manifest.json"
RAW_BASE = "https://raw.githubusercontent.com/DarkVeero/1-Crore-/main/local-data"
MAX_FILE_BYTES = 16 * 1024 * 1024
ID_PATTERN = re.compile(r"^[a-z0-9][a-z0-9_-]{0,63}$")


def fail(msg):
    print(f"CHECK FAIL: {msg}")
    print("Kuch publish nahi hua.")
    sys.exit(1)


def load_entries(path):
    data = json.loads(Path(path).read_text(encoding="utf-8"))
    entries = data.get("qa") if isinstance(data, dict) else data
    if not isinstance(entries, list) or not entries:
        fail("entries list khaali hai")
    return entries


def check_entries(entries):
    seen = set()
    for i, e in enumerate(entries):
        if not isinstance(e, dict):
            fail(f"entry {i} object nahi hai")
        eid = str(e.get("id", "")).strip()
        if not eid or len(eid) > 256:
            fail(f"entry {i} ki id ghalat hai")
        if eid in seen:
            fail(f"duplicate id: {eid}")
        seen.add(eid)
        if not str(e.get("question", "")).strip() and not str(e.get("title", "")).strip():
            fail(f"{eid}: sawal/title khaali hai")
        if not str(e.get("answer", "")).strip():
            fail(f"{eid}: jawab khaali hai")
        if len(str(e.get("answer", ""))) > 32768:
            fail(f"{eid}: jawab hadd se bara hai")
        # Hawala lazmi — bina hawala koi entry publish nahi hogi.
        if not str(e.get("reference", "")).strip():
            fail(f"{eid}: hawala (reference) khaali hai — pehle hawala likho")
        if str(e.get("category", "")).strip().lower() == "durood":
            fail(f"{eid}: Durood category library file mein nahi jati")
    return entries


def write_gz(path, payload):
    raw = json.dumps(payload, ensure_ascii=False, separators=(",", ":")).encode("utf-8")
    gz = gzip.compress(raw, compresslevel=9, mtime=0)
    if len(gz) > MAX_FILE_BYTES:
        fail(f"file hadd se bari hai: {len(gz)} bytes")
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_bytes(gz)
    return len(gz), hashlib.sha256(gz).hexdigest()


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--id", required=True)
    ap.add_argument("--title", required=True)
    ap.add_argument("--description", default="")
    ap.add_argument("--input", required=True)
    ap.add_argument("--important", action="store_true",
                    help="bari ghalti fix — user ko wazeh important update message jayega")
    args = ap.parse_args()

    if not ID_PATTERN.match(args.id) or args.id == "starter":
        fail("id sirf chhoti english, number, - ya _ ho sakta hai (starter reserved hai)")
    if not args.title.strip() or len(args.title) > 120:
        fail("title khaali ya bohat lamba hai")

    entries = check_entries(load_entries(args.input))
    print(f"Check pass: {len(entries)} entries, sab ke hawala maujood, duplicate koi nahi.")

    manifest = json.loads(MANIFEST.read_text(encoding="utf-8"))
    library = manifest.get("library", [])
    existing = next((f for f in library if f.get("id") == args.id), None)
    old_version = existing["version"] if existing else 0
    new_version = old_version + 1

    payload = {"kind": "library", "fileId": args.id, "version": new_version, "qa": entries}
    file_path = LIBRARY_DIR / f"{args.id}-v{new_version}.json.gz"
    size, sha = write_gz(file_path, payload)

    entry = {
        "id": args.id,
        "title": args.title.strip(),
        "description": args.description.strip()[:240],
        "version": new_version,
        "url": f"{RAW_BASE}/library/{file_path.name}",
        "sha256": sha,
        "bytes": size,
        "entries": len(entries),
        "important": bool(args.important),
    }

    # Delta: purana version maujood ho to sirf badla hissa.
    if existing and old_version > 0:
        old_path = LIBRARY_DIR / f"{args.id}-v{old_version}.json.gz"
        if old_path.exists():
            old_entries = json.loads(gzip.open(old_path, "rt", encoding="utf-8").read())["qa"]
            old_by_id = {e["id"]: e for e in old_entries}
            new_by_id = {e["id"]: e for e in entries}
            upserts = [e for eid, e in new_by_id.items() if old_by_id.get(eid) != e]
            deletes = [eid for eid in old_by_id if eid not in new_by_id]
            delta_payload = {
                "kind": "delta",
                "fileId": args.id,
                "fromVersion": old_version,
                "toVersion": new_version,
                "upserts": upserts,
                "deletes": deletes,
            }
            delta_path = LIBRARY_DIR / f"{args.id}-v{old_version}-to-v{new_version}.delta.json.gz"
            d_size, d_sha = write_gz(delta_path, delta_payload)
            entry["delta"] = {
                "fromVersion": old_version,
                "url": f"{RAW_BASE}/library/{delta_path.name}",
                "sha256": d_sha,
                "bytes": d_size,
            }
            print(f"Delta bana: {len(upserts)} badlay hue, {len(deletes)} hataye gaye, "
                  f"{d_size} bytes (poori file {size} bytes).")

    if existing:
        library[library.index(existing)] = entry
    else:
        library.append(entry)
    manifest["library"] = library
    MANIFEST.write_text(json.dumps(manifest, ensure_ascii=False, indent=2) + "\n",
                        encoding="utf-8")
    print(f"Publish tayyar: {args.id} v{new_version}, {len(entries)} entries, {size} bytes.")
    print("Ab git commit + push karo — push ke baad file sab phones par show hogi.")


if __name__ == "__main__":
    main()
