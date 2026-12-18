#!/usr/bin/env python3
"""Add Dalail-ul-Khairat 8 ahzab (durood-v5).

Owner order 18 Dec 2026: poori Dalail-ul-Khairat din ba din tartib
se, EK entry, tap par saare hisse neeche khulen (UI grouping in
DuroodCollection.kt). Source SIRF DI scanned kitab
(data2.dawateislami.net .../1835-1.pdf, Maktaba-tul-Madina,
322 PDF pages, printed = PDF-1). Har hizb safha dekh kar
transcribe + triple check, airaab exact, Urdu tarjuma nahi
(kitab mein hai, app mein Arabic wird hai). Text files:
~/workspace/dalail/text/hizb1..8.txt
"""
import gzip, hashlib, json, re
from pathlib import Path

REPO = Path(__file__).resolve().parent.parent
TEXT = Path.home() / "workspace/dalail/text"
HAWALA = "دلائل الخیرات، مکتبۃ المدینہ باب المدینہ کراچی"
DAYS = [
    ("پیر", "Peer"), ("منگل", "Mangal"), ("بدھ", "Budh"),
    ("جمعرات", "Jumerat"), ("جمعہ", "Jumma"), ("ہفتہ", "Hafta"),
    ("اتوار", "Itwar"), ("اگلا پیر", "Agla Peer"),
]
RANGES = [(86,113),(116,142),(144,169),(172,201),(204,238),(240,271),(274,302),(304,317)]

def main():
    src = REPO / "local-data/durood-v4.json.gz"
    payload = json.loads(gzip.open(src, "rt", encoding="utf-8").read())
    entries = payload["durood"]
    assert len(entries) == 145, len(entries)
    ids = {e["id"] for e in entries}
    new = []
    for i in range(1, 9):
        raw = (TEXT / f"hizb{i}.txt").read_text(encoding="utf-8").strip()
        assert "[?]" not in raw, f"hizb{i} uncertain"
        pages = [int(n) for n in re.findall(r"\[printed page (\d+)\]", raw)]
        assert pages == list(range(RANGES[i-1][0], RANGES[i-1][1]+1)), (i, pages[:3], pages[-3:])
        text = re.sub(r"\[printed page (\d+)\]", r"[صفحہ \1]", raw)
        assert len(text) < 32768, (i, len(text))
        day_ur, day_ro = DAYS[i-1]
        kw = ["دلائل الخیرات", "dalail", "dalail ul khairat", "hizb",
              f"hizb {i}", "حزب", day_ro.lower(), "durood", "درود", "wird"]
        eid = f"dalail_hizb{i}"
        assert eid not in ids
        new.append({
            "id": eid,
            "nameUr": f"دلائل الخیرات: حزب {i} ({day_ur})",
            "nameRoman": f"Dalail-ul-Khairat Hizb {i} ({day_ro})",
            "arabicText": text,
            "fazilatUr": "",
            "riwayatUr": "",
            "hawalaUr": f"{HAWALA}، صفحہ {RANGES[i-1][0]} تا {RANGES[i-1][1]}",
            "keywords": kw,
            "keywordsNorm": sorted(set(kw)),
        })
        print(eid, len(text), "chars, pages", pages[0], "-", pages[-1])
    entries.extend(new)
    assert len({e["id"] for e in entries}) == len(entries)
    payload = {"version": 5, "kind": "durood", "durood": entries}
    raw = json.dumps(payload, ensure_ascii=False, separators=(",", ":")).encode()
    gz = gzip.compress(raw, compresslevel=9, mtime=0)
    out = REPO / "local-data/durood-v5.json.gz"
    out.write_bytes(gz)
    sha = hashlib.sha256(gz).hexdigest()
    mp = REPO / "local-data/manifest.json"
    manifest = json.loads(mp.read_text(encoding="utf-8"))
    manifest["files"]["durood"] = {
        "url": "https://raw.githubusercontent.com/DarkVeero/1-Crore-/main/local-data/durood-v5.json.gz",
        "sha256": sha, "bytes": len(gz), "version": 5,
        "entries": {"durood": len(entries)},
    }
    mp.write_text(json.dumps(manifest, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    print(f"durood-v5: {len(entries)} entries, {len(gz)} bytes, sha256 {sha}")

if __name__ == "__main__":
    main()
