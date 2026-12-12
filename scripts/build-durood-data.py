#!/usr/bin/env python3
"""Build local-data/durood-v1.json.gz from the extracted poster entries.

Owner order 12 Dec 2026: the 136 Durood Pak posters go INSIDE the
existing Ask section (no new section), as a SECOND data file
(<= 5 MB) beside the starter file, which stays unchanged.

Source: ~/workspace/durood-posters/extracted/durood-entries.json
(136 entries, triple-verified against the posters; mistakes fixed).
The Arabic text is copied byte-exact — this script only adds search
keywords (name / fazilat / riwayat / unvoweled Arabic tokens) so the
existing Ask keyword search finds each durood. It never edits the
durood, fazilat, riwayat or hawala text.

Usage: python3 scripts/build-durood-data.py [version]
Writes local-data/durood-v{version}.json.gz and prints the manifest
entry (url/sha256/bytes/entries) to paste into local-data/manifest.json.
"""
import gzip
import hashlib
import json
import re
import sys
from pathlib import Path

REPO = Path(__file__).resolve().parent.parent
SOURCE = Path.home() / "workspace/durood-posters/extracted/durood-entries.json"

# Arabic vowel marks (airaab) + tatweel: stripped from KEYWORDS only,
# so a plain unvoweled query matches. The stored arabicText keeps
# every mark exactly as extracted.
DIACRITICS = re.compile(r"[ً-ٰٟۖ-ۭـ]")
TOKEN_SPLIT = re.compile(r"[^\w]+", re.UNICODE)

URDU_STOPWORDS = {
    "کیا", "ہے", "ہیں", "کا", "کی", "کے", "کو", "سے", "میں", "اور", "یا",
    "یہ", "وہ", "تو", "بھی", "نہیں", "مجھے", "میرا", "میری", "کچھ",
    "کون", "کونسا", "کیسا", "کتنا", "نے", "پر", "کر", "ہو", "گا", "گی",
    "گے", "تھا", "تھی", "ان", "اس", "جو", "کہ", "ایک", "ہر", "جب", "تب",
    "لیے", "ساتھ", "بعد", "پھر", "اگر", "مگر", "اپنے", "اپنی", "اپنا",
    "ہوتا", "ہوتی", "ہوتے", "رہا", "رہی", "جائے", "کرے", "کریں", "دیا",
    "لیا", "گیا", "آپ", "ہم", "تم", "وہی", "یہی", "بہت", "زیادہ", "کم",
}


def tokens(text, min_len=2):
    if not text:
        return []
    plain = DIACRITICS.sub("", text)
    return [t for t in TOKEN_SPLIT.split(plain.lower()) if len(t) >= min_len]


def content_tokens(text, cap):
    seen, out = set(), []
    for tok in tokens(text, min_len=3):
        if tok in URDU_STOPWORDS or tok.isdigit() or tok in seen:
            continue
        seen.add(tok)
        out.append(tok)
        if len(out) >= cap:
            break
    return out


def normalize_latin(token):
    # Mirror QaRepository.normalizeToken: strip vowels (+ trailing y)
    # for Latin tokens so Roman Urdu spelling variants meet.
    if not re.fullmatch(r"[a-z0-9\- ]+", token):
        return token
    stripped = re.sub(r"[aeiou]", "", token)
    if stripped.endswith("y"):
        stripped = stripped[:-1]
    return stripped if len(stripped) >= 2 else token


def keywords_for(entry):
    kw = []
    # Generic words every durood answers to.
    kw += ["درود", "durood", "darood", "صلوٰة", "salat", "salaat"]
    # The durood's own name: full phrase (unvoweled) + its words.
    name_plain = DIACRITICS.sub("", entry["nameUr"]).strip()
    if name_plain:
        kw.append(name_plain.lower())
    kw += tokens(entry["nameUr"])
    # Fazilat + riwayat words, so a virtue keyword finds the durood.
    kw += content_tokens(entry.get("fazilatUr"), cap=40)
    kw += content_tokens(entry.get("riwayatUr"), cap=15)
    # Unvoweled Arabic words, so typing part of the durood finds it.
    kw += content_tokens(entry.get("arabicText"), cap=30)
    # Dedupe, keep order.
    seen, out = set(), []
    for k in kw:
        k = k.strip().lower()
        if k and k not in seen:
            seen.add(k)
            out.append(k)
    return out


def main():
    version = int(sys.argv[1]) if len(sys.argv) > 1 else 1
    entries = json.loads(SOURCE.read_text(encoding="utf-8"))
    assert len(entries) == 136, f"expected 136 entries, got {len(entries)}"
    ids = [e["id"] for e in entries]
    assert len(set(ids)) == len(ids), "duplicate ids in source"

    out_entries = []
    for e in entries:
        kw = keywords_for(e)
        out_entries.append({
            "id": e["id"],
            "nameUr": e["nameUr"],
            # Byte-exact from the verified extraction (null = the
            # poster carries fazilat only, no durood formula).
            "arabicText": e.get("arabicText"),
            "fazilatUr": e.get("fazilatUr", ""),
            "riwayatUr": e.get("riwayatUr", ""),
            "hawalaUr": e.get("hawalaUr", ""),
            "keywords": kw,
            "keywordsNorm": sorted({normalize_latin(k) for k in kw}),
        })

    payload = {"version": version, "kind": "durood", "durood": out_entries}
    raw = json.dumps(payload, ensure_ascii=False, separators=(",", ":")).encode("utf-8")
    gz = gzip.compress(raw, compresslevel=9, mtime=0)
    out_path = REPO / "local-data" / f"durood-v{version}.json.gz"
    out_path.write_bytes(gz)
    sha = hashlib.sha256(gz).hexdigest()
    print(f"{out_path.name}: {len(gz)} bytes gz ({len(raw)} raw), sha256 {sha}")
    print(json.dumps({
        "durood": {
            "url": f"https://raw.githubusercontent.com/DarkVeero/1-Crore-/main/local-data/durood-v{version}.json.gz",
            "sha256": sha,
            "bytes": len(gz),
            "version": version,
            "entries": {"durood": len(out_entries)},
        }
    }, indent=2))


if __name__ == "__main__":
    main()
