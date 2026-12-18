#!/usr/bin/env python3
"""Add verified Dalail-ul-Khairat sections to the durood data file.

Owner order 18 Dec 2026: Dalail-ul-Khairat poori tartib ke saath,
din ba din. Source SIRF Dawat-e-Islami reader (dawateislami.net
bookslibrary/ur/dalail-ul-kherait). DI digital text mein ibtidai
hisse hain (tariqa, muqaddama, fazl, sifat-ur-rawda, Asma-un-Nabi
201, Salat-ul-Bir); 8 ahzab ka Arabic text DI par sirf scanned PDF
(338 safhaat) mein hai, text layer nahi — OCR/guess banned hai,
is liye ahzab ka text yahan NAHI dala gaya. Jo exact verify hua
woh tartib se alag entries mein hai, har ek favourite ho sakti hai.

Usage: python3 scripts/add-dalail-ul-khairat.py
Reads local-data/durood-v3.json.gz, writes durood-v4.json.gz and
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
BASE = "https://www.dawateislami.net/bookslibrary/ur/dalail-ul-kherait/"
PAGES = [
    "dalail-ul-khairat-ka-taruf",
    "parhnay-ka-tariqa",
    "dalail-ul-khairat-ka-muqaddama",
    "mubarak-naamon-ka-zikar",
]
HAWALA = "دلائل الخیرات، مکتبۃ المدینہ باب المدینہ کراچی"


def fetch_sections():
    sections = {}
    for page in PAGES:
        req = urllib.request.Request(
            BASE + page, headers={"User-Agent": "Mozilla/5.0"})
        raw = urllib.request.urlopen(req, timeout=60).read().decode(
            "utf-8", "ignore")
        parts = re.split(r"<a name='([^']+)'></a>", raw)
        for i in range(1, len(parts) - 1, 2):
            name, body = parts[i], parts[i + 1].split("urdu-category")[0]
            txt = re.sub(r"<br\s*/?>", "\n", body)
            txt = re.sub(r"</(p|div|h1|h2|li)>", "\n", txt)
            txt = html.unescape(re.sub("<[^>]+>", " ", txt))
            txt = re.sub(r"[ \t]+", " ", txt)
            txt = re.sub(r"\n\s*\n+", "\n\n", txt).strip()
            # Drop the duplicated heading line at the top.
            lines = txt.split("\n")
            sections[name] = "\n".join(lines[1:]).strip() if len(lines) > 1 else txt
    return sections


def entry(eid, name_ur, name_roman, arabic, fazilat, extra_kw):
    kw = ["دلائل الخیرات", "dalail", "dalail ul khairat", "hizb", "حزب",
          "durood", "درود"] + extra_kw
    return {
        "id": eid,
        "nameUr": name_ur,
        "nameRoman": name_roman,
        "arabicText": arabic,
        "fazilatUr": fazilat,
        "riwayatUr": "",
        "hawalaUr": HAWALA,
        "keywords": kw,
        "keywordsNorm": sorted(set(kw)),
    }


def main():
    s = fetch_sections()
    need = [
        "Dalail-ul-Khairat-Sharif-ki-tarteeb-aur-parhne-ka-tarika",
        "Muqaddimah",
        "فَصْلٌ فِيْ فَضْلِ الصَّلٰو ةِ عَلَي النَّبِیِّ صَلَّي اللهُ عَلَيْهِ وَسَلَّمَ",
        "فِيْ صِفَةِ رَوْضَةِ الْمُبَارَكَةِ",
        "اَسْمَآءُ النَّبِيِّ صَلَّی اللہُ عَلَیْہِ وَسَلَّم",
        "Salatul-Beer",
    ]
    for k in need:
        assert k in s and len(s[k]) > 100, f"section missing/short: {k}"
    # Triple-check anchors: exact phrases from the DI text.
    assert "آٹھ حصوں" in s[need[0]] and "پیر شریف" in s[need[0]]
    assert "دَ لَآ ئِلِ الْخَيْرَ اتِ" in s[need[1]] or "الْخَيْرَ" in s[need[1]]
    assert "مِائَتَانِ وَ وَاحِدٌ" in s[need[4]]
    assert "صَلٰوۃً دَآئِمَۃً" in s[need[5]]

    new = [
        entry("dalail_tariqa",
              "دلائل الخیرات: ترتیب اور پڑھنے کا طریقہ",
              "Dalail-ul-Khairat Tartib aur Parhne ka Tariqa",
              None, s[need[0]],
              ["peer", "rozana", "daily", "wird", "tartib"]),
        entry("dalail_muqaddama",
              "دلائل الخیرات: مقدمہ",
              "Dalail-ul-Khairat Muqaddama",
              s[need[1]], "", ["muqaddama"]),
        entry("dalail_fazl",
              "دلائل الخیرات: فضل الصلاۃ علی النبی",
              "Dalail-ul-Khairat Fazl-us-Salat",
              None, s[need[2]], ["fazail", "fazilat"]),
        entry("dalail_rawda",
              "دلائل الخیرات: صفت الروضۃ المبارکہ",
              "Dalail-ul-Khairat Sifat-ur-Rawda",
              s[need[3]], "", ["rawda", "roza"]),
        entry("dalail_asma",
              "دلائل الخیرات: اسماء النبی 201",
              "Dalail-ul-Khairat Asma-un-Nabi 201",
              s[need[4]], "", ["asma", "201", "naam"]),
        entry("dalail_salat_bir",
              "دلائل الخیرات: صلوۃ البئر",
              "Dalail-ul-Khairat Salat-ul-Bir",
              s[need[5]], "", ["salat ul bir"]),
    ]
    for e in new:
        total = len(e["arabicText"] or "") + len(e["fazilatUr"])
        assert total < 32768, (e["id"], total)

    src = REPO / "local-data" / "durood-v3.json.gz"
    payload = json.loads(gzip.open(src, "rt", encoding="utf-8").read())
    entries = payload["durood"]
    assert len(entries) == 139, len(entries)
    ids = {e["id"] for e in entries}
    assert not ids & {e["id"] for e in new}, "dalail ids already present"
    entries.extend(new)
    assert len({e["id"] for e in entries}) == len(entries)

    payload = {"version": 4, "kind": "durood", "durood": entries}
    raw = json.dumps(payload, ensure_ascii=False,
                     separators=(",", ":")).encode("utf-8")
    gz = gzip.compress(raw, compresslevel=9, mtime=0)
    out = REPO / "local-data" / "durood-v4.json.gz"
    out.write_bytes(gz)
    sha = hashlib.sha256(gz).hexdigest()

    manifest_path = REPO / "local-data" / "manifest.json"
    manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
    manifest["files"]["durood"] = {
        "url": "https://raw.githubusercontent.com/DarkVeero/1-Crore-/main/local-data/durood-v4.json.gz",
        "sha256": sha,
        "bytes": len(gz),
        "version": 4,
        "entries": {"durood": len(entries)},
    }
    manifest_path.write_text(
        json.dumps(manifest, ensure_ascii=False, indent=2) + "\n",
        encoding="utf-8")
    print(f"durood-v4: {len(entries)} entries, {len(gz)} bytes, sha256 {sha}")
    for e in new:
        print(e["id"], len(e["arabicText"] or ""), len(e["fazilatUr"]))


if __name__ == "__main__":
    main()
