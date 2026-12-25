#!/usr/bin/env python3
"""Add Qasida Burda Shareef to the durood data file (durood-v7).

Owner order 25 Dec 2026: Qasida Burda asal mein add karo as
auto-download file, taake app khultay hi downloading/progress bar
test ho aur Qasida Durood Collection mein milay. Ek entry, 10 fasl,
161 sher, Arabic full airaab, Urdu tarjuma nahi.

Source SIRF Dawat-e-Islami:
- Ash'aar full airaab ke saath DI Urdu kitab "Qaseeda Burda Shareef
  say Rohani Ilaj" (Maktaba-tul-Madina) ke aakhri hisse se, jahan
  poora Qasida numbered hai (bookslibrary/ur/.../page-4..7).
- Cross-check DI Arabic sharh "Aseedat-ush-Shuhda Sharh Qaseedat-il-
  Burda" (Maktaba-tul-Madina Karachi) ki fehrist se: wahan 160 sher
  numbered 1..161 hain lekin sher 121 fehrist mein chhoota hua hai
  (120 ke baad seedha 122). Kitab ke andar safha 257 par sher 121
  heading (١٢١) ke saath maujood hai: tamdi-llayali wa la yadroona
  iddataha, ma lam takun min layali-l-ashhuril-hurum — sharh bhi
  usi ki hai. Is liye kul 161 sher, numbering kitab ke andar wali.
- Pehla sher sharh safha 40, aakhri (161) safha 299.

Usage: python3 scripts/add-qasida-burda.py
Reads local-data/durood-v6.json.gz, writes durood-v7.json.gz and
updates local-data/manifest.json (durood entry only).
"""
import gzip
import hashlib
import html
import json
import re
import urllib.request
from pathlib import Path

REPO = Path(__file__).resolve().parent.parent
BASE = ("https://www.dawateislami.net/bookslibrary/ur/"
        "qaseeda-burda-shareef-say-rohani-ilaj/page-")
HAWALA = ("قصیدہ بردہ شریف، عصيدة الشهدة شرح قصيدة البردة، "
          "مکتبۃ المدینہ باب المدینہ کراچی، صفحہ 40 تا 299")
# Fasl boundaries (sher numbers, kitab ki numbering): counts
# 12+16+30+13+16+17+13+22+12+10 = 161.
FASL = [
    ("اَلْفَصْلُ الْأَوَّلُ", 1, 12),
    ("اَلْفَصْلُ الثَّانِي", 13, 28),
    ("اَلْفَصْلُ الثَّالِثُ", 29, 58),
    ("اَلْفَصْلُ الرَّابِعُ", 59, 71),
    ("اَلْفَصْلُ الْخَامِسُ", 72, 87),
    ("اَلْفَصْلُ السَّادِسُ", 88, 104),
    ("اَلْفَصْلُ السَّابِعُ", 105, 117),
    ("اَلْفَصْلُ الثَّامِنُ", 118, 139),
    ("اَلْفَصْلُ التَّاسِعُ", 140, 151),
    ("اَلْفَصْلُ الْعَاشِرُ", 152, 161),
]
# DI digital text ke chand spacing artifacts, sharh fehrist se
# confirm karke theek kiye gaye.
FIXES = [
    ("أ َمِنْ", "أَمِنْ"),          # sher 1
    ("للَوْلاَ", "لَوْلاَ"),        # sher 5
    ("مُعْجِزَة ً", "مُعْجِزَةً"),  # sher 139
    ("وَفِي َسلَمِ", "وَفِي سَلَمِ"),  # sher 144
]


def fetch_verses():
    verses = []
    for page in range(4, 8):
        req = urllib.request.Request(
            BASE + str(page), headers={"User-Agent": "Mozilla/5.0"})
        raw = urllib.request.urlopen(req, timeout=60).read().decode(
            "utf-8", "ignore")
        txt = re.sub(r"<script.*?</script>", "", raw, flags=re.S)
        txt = re.sub(r"<style.*?</style>", "", txt, flags=re.S)
        txt = re.sub(r"<br\s*/?>", "\n", txt)
        txt = re.sub(r"</(p|div|li|h\d|tr)>", "\n", txt)
        txt = html.unescape(re.sub("<[^>]+>", " ", txt))
        lines = [re.sub(r"\s+", " ", l).strip()
                 for l in txt.split("\n")]
        lines = [l for l in lines if l]
        start = next(i for i, l in enumerate(lines)
                     if re.match(r"^\d+\.", l))
        end = next((i for i, l in enumerate(lines)
                    if l == "Tools" and i > start), len(lines))
        for line in lines[start:end]:
            # Numbered sher, plus do sher jinka number DI text mein
            # chhoota hai (21 kam hassanat, 44 fansub) — dono mein
            # misra separator hai.
            if re.match(r"^\d+\.", line) or (
                    " - " in line and len(line) < 160
                    and "حضرت" not in line and "٭" not in line):
                verses.append(re.sub(r"^\d+\.\s*", "", line))
    return verses


def arabic_num(n):
    return str(n).translate(str.maketrans("0123456789", "٠١٢٣٤٥٦٧٨٩"))


def main():
    verses = fetch_verses()
    assert len(verses) == 161, len(verses)
    for old, new in FIXES:
        hits = [i for i, v in enumerate(verses) if old in v]
        assert len(hits) == 1, (old, hits)
        verses[hits[0]] = verses[hits[0]].replace(old, new)
    # Sher 121 pakka: tamdi-llayali, 120 aur 122 ke darmiyan.
    assert "تَمْضِي اللَّيَالِي" in verses[120], verses[120]
    assert "وَدُّوْا الْفِرَارَ" in verses[119], verses[119]
    assert "كَأَنَّمَا الدِّيْنُ ضَيْفٌ" in verses[121], verses[121]
    for v in verses:
        assert v.count(" - ") == 1, v

    parts = []
    for title, first, last in FASL:
        parts.append(title)
        for n in range(first, last + 1):
            misra1, misra2 = verses[n - 1].split(" - ")
            parts.append(f"({arabic_num(n)}) {misra1}\n{misra2}")
        parts.append("")
    text = "\n\n".join(parts).strip()
    assert len(text) < 32768, len(text)

    src = REPO / "local-data/durood-v6.json.gz"
    payload = json.loads(gzip.open(src, "rt", encoding="utf-8").read())
    entries = payload["durood"]
    assert len(entries) == 153, len(entries)
    assert "qasida_burda" not in {e["id"] for e in entries}
    kw = ["قصیدہ بردہ", "بردہ شریف", "qasida burda", "burda shareef",
          "busiri", "بوصیری", "durood", "درود", "naat", "نعت",
          "الكواكب الدرية", "kawakib"]
    entries.append({
        "id": "qasida_burda",
        "nameUr": "قصیدہ بردہ شریف",
        "nameRoman": "Qasida Burda Shareef",
        "arabicText": text,
        "fazilatUr": "",
        "riwayatUr": "",
        "hawalaUr": HAWALA,
        "keywords": kw,
        "keywordsNorm": sorted(set(kw)),
    })
    assert len({e["id"] for e in entries}) == len(entries)
    payload = {"version": 7, "kind": "durood", "durood": entries}
    raw = json.dumps(payload, ensure_ascii=False,
                     separators=(",", ":")).encode()
    gz = gzip.compress(raw, compresslevel=9, mtime=0)
    out = REPO / "local-data/durood-v7.json.gz"
    out.write_bytes(gz)
    sha = hashlib.sha256(gz).hexdigest()
    mp = REPO / "local-data/manifest.json"
    manifest = json.loads(mp.read_text(encoding="utf-8"))
    manifest["files"]["durood"] = {
        "url": ("https://raw.githubusercontent.com/DarkVeero/1-Crore-"
                "/main/local-data/durood-v7.json.gz"),
        "sha256": sha, "bytes": len(gz), "version": 7,
        "entries": {"durood": len(entries)},
    }
    mp.write_text(json.dumps(manifest, ensure_ascii=False, indent=2)
                  + "\n", encoding="utf-8")
    print(f"qasida_burda: 161 sher, 10 fasl, {len(text)} chars")
    print(f"durood-v7: {len(entries)} entries, {len(gz)} bytes, "
          f"sha256 {sha}")


if __name__ == "__main__":
    main()
