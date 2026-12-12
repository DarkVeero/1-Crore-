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

Roman Urdu + English search (owner order 12 Dec 2026 — "agr koi
roman mn likhy jesy v kisi language mn to aajy"): every entry also
carries a hand-built Roman name (NAME_ROMAN, imported as
titleEn/questionEn so the scorer's question-word signal works for
Roman queries too) and Roman/English keywords — the name's words
with spelling variants, plus a fazilat vocabulary map
(FAZILAT_VOCAB: Urdu word -> Roman + English) applied to the words
that actually occur in each entry's name/fazilat/riwayat. Keywords
only; the stored texts stay byte-exact.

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


# Hand-built Roman-Urdu name for every entry (owner order 12 Dec
# 2026) — the spelling a Pakistani user would type. Imported as
# titleEn/questionEn (LocalDataSync.parseDuroodArray) so a Roman
# query hits the scorer's question-word signal exactly like an Urdu
# query hits nameUr; the words also become keywords below.
NAME_ROMAN = {
    "durood_001": "Istighfar-e-Qurb-e-Nabvi",
    "durood_002": "Istighfar-e-Qurb-e-Nabvi",
    "durood_003": "Salat-ul-Khattabiya",
    "durood_004": "Salat-ul-Kamaliya ala Khairil Bariya",
    "durood_005": "Salat-ul-Jibraeeliya Ahmad bin Idrees",
    "durood_006": "Durood-e-Azeemiya Salat-ul-Azeemiya Ahmad bin Idrees",
    "durood_007": "Salat-ul-Unmoozajiya",
    "durood_008": "Assalatu Wassalamu Alaika Ya Sayyidi Ya Rasoolallah",
    "durood_009": "Assalatu Wassalamu Alaika Ya Sayyidi Ya Rasoolallah Ya Habeeballah",
    "durood_010": "Be Misal Durood Sharif Durood-e-Jamia",
    "durood_011": "Jazallahu Anna Muhammadan Ma Huwa Ahluhu",
    "durood_012": "Sheikh Shukri al-Lahfi ka Durood Sharif",
    "durood_013": "Ghaus-ul-Azam ki Munajat ka Amal",
    "durood_014": "Durood-e-Asrar",
    "durood_015": "Durood Ism-e-Azam",
    "durood_016": "Durood-e-Fatih Salat-ul-Fatih Imam Tijani",
    "durood_017": "Durood-e-Taskheer",
    "durood_018": "Durood Hajat Barari",
    "durood_019": "Durood Husn-e-Khatima",
    "durood_020": "Durood-e-Husoori",
    "durood_021": "Durood-e-Husoori Qasida Burda",
    "durood_022": "Durood-e-Ziyarat",
    "durood_023": "Durood Ziyarat-e-Nabvi",
    "durood_024": "Durood Syedna Ibn Mashish",
    "durood_025": "Durood Sharif",
    "durood_026": "Durood-e-Shifa",
    "durood_027": "Durood-e-Shifa Sagheer",
    "durood_028": "Durood Noor-ul-Anam fil Manam",
    "durood_029": "Durood Noor-ul-Anam fil Manam",
    "durood_030": "Durood Noor-ul-Anam fil Manam",
    "durood_031": "Durood-e-Kashf",
    "durood_032": "Durood-e-Kamaliya",
    "durood_033": "Durood-e-Rifai",
    "durood_034": "Durood-e-Rifai",
    "durood_035": "Durood-e-Ziyarat wa Wilayat",
    "durood_036": "Durood Ziyarat-e-Mustafa",
    "durood_037": "Durood Fath Bab-e-Rehmat",
    "durood_038": "Durood-e-Matbooliya",
    "durood_039": "Durood-e-Murabbiya",
    "durood_040": "Durood Noor-e-Jamal wa Kamal",
    "durood_041": "Durood-e-Nooriya",
    "durood_042": "Raat ke Waqt ka Wird wa Dua",
    "durood_043": "Ziyarat Sarkar Do Alam",
    "durood_044": "Ziyarat Sarkar Do Alam",
    "durood_045": "Ziyarat Sarkar Do Alam",
    "durood_046": "Ziyarat-e-Sarkar Do Alam",
    "durood_047": "Ziyarat-e-Sarkar Do Alam",
    "durood_048": "Ziyarat-e-Sarkar Do Alam",
    "durood_049": "Ziyarat Sarkar Do Alam ka Wazifa",
    "durood_050": "Ziyarat-e-Sarkar Do Alam",
    "durood_051": "Ziyarat-e-Sarkar Do Alam",
    "durood_052": "Ziyarat Sarkar Do Alam ke liye Durood Sharif ka Wazifa",
    "durood_053": "Sarkar Do Alam se Mulaqat ke liye Durood Sharif ka Wazifa",
    "durood_054": "Syeda Fatima Khatoon-e-Jannat ka Makhsoos Durood",
    "durood_055": "Saeen Tawakkul Shah Anbalvi ka Irshad",
    "durood_056": "Saeen Tawakkul Shah Anbalvi ka Irshad",
    "durood_057": "Shab-e-Jumma Durood Sharif Parhte Guzaren",
    "durood_058": "Salat-ul-Aliyyil Qadr",
    "durood_059": "Salat-ur-Ruya",
    "durood_060": "Salat Noor-uz-Zati Durood Noor-uz-Zati",
    "durood_061": "Salat-ul-Fuyuz",
    "durood_062": "Salat-un-Najiya",
    "durood_063": "Sallallahu Alaihi Wa Aalihi Wasallam",
    "durood_064": "Alam-e-Bedari mein Deedar-e-Pak ke liye Durood Sharif",
    "durood_065": "Alam-e-Bedari mein Deedar-e-Pak ke liye Durood Sharif",
    "durood_066": "Ghaus-e-Zaman Syed Abdul Aziz Dabbagh",
    "durood_067": "Lateefa-e-Qalb ke liye Durood Sharif",
    "durood_068": "Mehboob-e-Khuda",
    "durood_069": "Maqam-e-Wilayat ke liye Durood Sharif ka Wazifa",
    "durood_070": "Sheikh Shamsuddin Muhammad al-Hanafi ash-Shazli ka Durood Sharif",
    "durood_071": "Muhammadun Basharun la kal Bashar Yaqoot",
    "durood_072": "Mukammal Durood Sharif Durood-e-Kamil",
    "durood_073": "Nabi Kareem ki Mohabbat ke liye Durood Sharif",
    "durood_074": "Nabi Kareem ki Mohabbat ke liye Durood Sharif",
    "durood_075": "Nabi Kareem ki Ziyarat ke liye Durood Sharif",
    "durood_076": "Nabi Kareem ki Ziyarat ke liye Dua",
    "durood_077": "Pasandeeda Durood",
    "durood_078": "Har Mushkil se Nijat ka Wazifa",
    "durood_079": "Aah Woh Alam Ke Aankhein Band Aur Lab Par Durood",
    "durood_080": "Iflas Ghurbat Tangdasti ke liye Durood Pak",
    "durood_081": "Attafakkur wal Itibar fis Salat alan Nabi al-Mukhtar",
    "durood_082": "Assalatu Wassalamu Alaika Ya Sayyidi Ya Rasoolallah",
    "durood_083": "Assalatu Wassalamu Alaika Ya Sayyidi Ya Rasoolallah",
    "durood_084": "Assalatu Wassalamu Alaika Ya Sayyidi Ya Rasoolallah",
    "durood_085": "Assalatu Wassalamu Alaika Ya Sayyidi Ya Rasoolallah",
    "durood_086": "Jashn-e-Aamad-e-Rasoolullah",
    "durood_087": "Durood o Salam ki Pabandi karne wale",
    "durood_088": "Sheikh Muhammad Abu al-Mawahib Shazli ka Irshad",
    "durood_089": "Abdullah bin Abi Hamza ka Irshad",
    "durood_090": "Sheikh Si Hami ka Irshad",
    "durood_091": "Khuda ki Qasam Durood Sharif Buzurg Tareen Rasta Wasil Billah",
    "durood_092": "Khuda ki Qasam Durood Sharif Buzurg Tareen Rasta Wasil Billah",
    "durood_093": "Durood Ibn Mashish",
    "durood_094": "Durood Ibn Mashish",
    "durood_095": "Durood Sharif",
    "durood_096": "Durood Sharif",
    "durood_097": "Durood Sharif",
    "durood_098": "Durood Sharif",
    "durood_099": "Durood Sharif Buzurg Tareen Rasta Wasil Billah",
    "durood_100": "Durood Sharif Parhne ka Tareeqa",
    "durood_101": "Durood Sharif ka Maqam",
    "durood_102": "Durood Sharif ka Maqam",
    "durood_103": "Durood Sharif ko Lazim Pakarna",
    "durood_104": "Durood Sharif ki Fazilat",
    "durood_105": "Durood Sharif ki Fazilat",
    "durood_106": "Durood Sharif ki Fazilat",
    "durood_107": "Durood Sharif ki Kasrat",
    "durood_108": "Durood Sharif ki Kasrat Karen",
    "durood_109": "Durood Sharif ki Kasrat Karen",
    "durood_110": "Durood Sharif ki Kasrat Karen",
    "durood_111": "Durood Sharif ki Kasrat Kijiye",
    "durood_112": "Durood Sharif ki Kasrat Kijiye",
    "durood_113": "Durood Sharif ki Kasrat Har Pareshani ka Hal",
    "durood_114": "Durood o Salam ki Pabandi",
    "durood_115": "Durood-e-Yaqootiya",
    "durood_116": "Durood-e-Yaqootiya",
    "durood_117": "Ziyarat Sarkar Do Alam Imam Yusuf Nabhani",
    "durood_118": "Sarkar Do Alam Malik-e-Konain Mehboob-e-Khuda",
    "durood_119": "Sheikh Jamaluddin Muhammad Abu al-Mawahib Shazli ka Irshad",
    "durood_120": "Imam Yusuf bin Ismail Nabhani ka Irshad",
    "durood_121": "Sheikh Ahmad bin Sabit Maghribi",
    "durood_122": "Sheikh Muhammad Jafar Makki Sirhindi",
    "durood_123": "Ghaus-e-Akbar Sheikh Abul Abbas Ahmad at-Tijani Shazli ka Irshad",
    "durood_124": "Qutb-ul-Aqtab Imam Ali al-Jamal Shazli",
    "durood_125": "Qutb-e-Rabbani Imam Abdul Wahhab Sharani ka Irshad",
    "durood_126": "Mehboob-e-Khuda",
    "durood_127": "Mehboob-e-Khuda",
    "durood_128": "Muhammad Sulaiman Jazuli",
    "durood_129": "Maqam-e-Husoori",
    "durood_130": "Muhammadur Rasoolullah",
    "durood_131": "Allah ki taraf jane wale Darwaze",
    "durood_132": "Nabi Aakhir-uz-Zaman",
    "durood_133": "Poora Durood o Salam Likhna",
    "durood_134": "Chamk Tujh se Paate Hain Sab Paane Wale",
    "durood_135": "Kon Deta Hai Dene ko Munh Chahiye Dene Wala Sacha Hamara Nabi",
    "durood_136": "Har Namaz ke baad Hizb-ul-Bahr Sharif",
}

# Roman spelling variants a user might type for the same word.
# (normalizeToken already collapses most vowel variants; these cover
# the ones whose consonant skeleton differs, e.g. ziyarat/ziarat.)
ROMAN_VARIANTS = {
    "durood": ["darood", "durud"],
    "salat": ["salaat", "salah"],
    "ziyarat": ["ziarat"],
    "sharif": ["shareef"],
    "fazilat": ["fazeelat"],
    "husoori": ["hazuri", "huzuri"],
    "azeemiya": ["azimiya"],
    "najiya": ["najia"],
    "fatih": ["fateh", "faatih"],
    "shifa": ["shifaa"],
    "khatima": ["khatmah"],
    "mohabbat": ["muhabbat"],
    "mehboob": ["mahboob"],
    "rasool": ["rasul"],
    "nabvi": ["nabawi"],
    "wazifa": ["wazeefa"],
    "qalb": ["dil"],
    "khwab": ["khawab"],
    "jumma": ["juma"],
    "yaqootiya": ["yaqutiya"],
    "matbooliya": ["matbuliya"],
    "murabbiya": ["murabiya"],
    "khattabiya": ["khatabia"],
    "kamaliya": ["kamalia"],
    "nooriya": ["nuriya"],
    "rifai": ["rafaai"],
    "ruya": ["rooya"],
    "fuyuz": ["fuyooz"],
    "unmoozajiya": ["anmoozajiya"],
    "jibraeeliya": ["jibrailiya"],
    "taskheer": ["taskhir"],
    "sagheer": ["saghir"],
    "lateefa": ["latifa"],
    "pasandeeda": ["pasandida"],
    "tareeqa": ["tariqa"],
    "hizb": ["hizbul"],
}

# Fazilat vocabulary: Urdu word -> Roman + English keywords. Built
# from the words that actually occur in the 136 entries'
# name/fazilat/riwayat (scanned 12 Dec 2026: خواب 45, زیارت 51,
# محبت 22, رات 20, ہزار 23, نماز 13, دیدار 10, نور 10, قلب 8,
# جمعہ 5, حاجت 5, لاکھ 6, قیامت 3, شفاعت 2, رزق 1 ...). A word
# only adds its keywords to entries whose text really contains it.
FAZILAT_VOCAB = {
    "خواب": ["khwab", "khawab", "dream"],
    "زیارت": ["ziyarat", "ziarat", "visitation"],
    "فضیلت": ["fazilat", "fazeelat", "virtue"],
    "حاجت": ["hajat", "need"],
    "شفا": ["shifa", "healing", "cure"],
    "شفاء": ["shifa", "healing", "cure"],
    "رزق": ["rizq", "sustenance"],
    "مغفرت": ["maghfirat", "forgiveness"],
    "قیامت": ["qayamat", "qiyamat", "judgement"],
    "شفاعت": ["shafaat", "intercession"],
    "نور": ["noor", "light"],
    "قلب": ["qalb", "dil", "heart"],
    "دل": ["dil", "heart"],
    "جمعہ": ["jumma", "juma", "friday"],
    "رات": ["raat", "night"],
    "صبح": ["subah", "morning"],
    "شام": ["sham", "evening"],
    "ہزار": ["hazar", "thousand"],
    "لاکھ": ["lakh", "lac"],
    "کروڑ": ["crore", "karor"],
    "مشکل": ["mushkil", "difficulty"],
    "پریشانی": ["pareshani", "trouble", "worry"],
    "گناہ": ["gunah", "sin"],
    "رحمت": ["rehmat", "mercy"],
    "برکت": ["barkat", "blessing"],
    "ثواب": ["sawab", "reward"],
    "جنت": ["jannat", "paradise", "heaven"],
    "قبر": ["qabar", "grave"],
    "بیماری": ["bimari", "illness", "disease"],
    "درد": ["dard", "pain"],
    "محبت": ["mohabbat", "muhabbat", "love"],
    "عشق": ["ishq", "love"],
    "قرب": ["qurb", "closeness"],
    "دیدار": ["deedar", "didar"],
    "بیداری": ["bedari"],
    "مرتبہ": ["martaba", "times"],
    "بار": ["baar", "times"],
    "روزانہ": ["rozana", "daily"],
    "نماز": ["namaz", "prayer"],
    "فجر": ["fajar", "fajr"],
    "مغرب": ["maghrib"],
    "عشاء": ["isha"],
    # NOTE: وضو (wazu) deliberately absent — "wazu ka tareeqa" is a
    # starter Q&A query; a durood whose fazilat mentions wazu must
    # not hijack it (verified in simulation 12 Dec 2026).
    "مدینہ": ["madina", "madinah"],
    "مکہ": ["makka", "makkah"],
    "روضہ": ["roza", "rauza"],
    "روح": ["rooh", "soul"],
    "فرشتہ": ["farishta", "angel"],
    "ولی": ["wali", "saint"],
    "غوث": ["ghaus", "ghous"],
    "قطب": ["qutb"],
    "دعا": ["dua", "supplication"],
    "قبول": ["qabool", "qubool", "accepted"],
    "حاضری": ["hazri", "presence"],
    "حضوری": ["husoori", "hazuri", "presence"],
    "مجلس": ["majlis", "gathering"],
    "بارگاہ": ["bargah"],
    "نبوی": ["nabvi", "nabawi"],
    "مصطفی": ["mustafa"],
    "مصطفیٰ": ["mustafa"],
    "حبیب": ["habeeb", "habib", "beloved"],
    "محبوب": ["mehboob", "mahboob", "beloved"],
    "سرکار": ["sarkar"],
    "غربت": ["ghurbat", "poverty"],
    "افلاس": ["iflas", "poverty"],
    "تنگدستی": ["tangdasti", "poverty"],
    "حفاظت": ["hifazat", "protection"],
    "کامیابی": ["kamyabi", "success"],
    "ذکر": ["zikr", "dhikr", "remembrance"],
    "مقام": ["maqam", "station"],
    "عمل": ["amal"],
    "وظیفہ": ["wazifa", "wazeefa"],
    "ورد": ["wird"],
    "سلام": ["salam", "salaam"],
    "کثرت": ["kasrat", "abundance"],
    "پابندی": ["pabandi"],
    "نجات": ["nijat", "salvation"],
    "خاتمہ": ["khatima"],
    "حسن": ["husn", "beauty"],
    "اسرار": ["asrar", "secrets"],
    "کشف": ["kashf"],
    "فتح": ["fath", "victory"],
    "تسخیر": ["taskheer"],
    "ولایت": ["wilayat"],
    "ملاقات": ["mulaqat", "meeting"],
    "شیخ": ["sheikh", "shaikh"],
    "امام": ["imam"],
    "سیدنا": ["syedna", "sayyiduna"],
    "حضرت": ["hazrat"],
    "شاذلی": ["shazli"],
    "التیجانی": ["tijani"],
    "تیجانی": ["tijani"],
    "نبہانی": ["nabhani"],
    "دباغ": ["dabbagh"],
    "جزولی": ["jazuli"],
    "مشیش": ["mashish"],
    "احمد": ["ahmad"],
    "محمد": ["muhammad", "mohammad"],
    "یوسف": ["yusuf"],
    "عبداللہ": ["abdullah"],
    "اعظم": ["azam"],
    "اسم": ["ism"],
    "یاقوتیہ": ["yaqootiya", "yaqutiya"],
    "الفاتح": ["fatih", "fateh"],
    "فاتح": ["fatih", "fateh"],
    "عظیمیہ": ["azeemiya", "azimiya"],
    "ناجیہ": ["najiya", "najia"],
}


def roman_keywords_for(entry):
    """Roman-Urdu + English keywords: generic words, the Roman
    name's words (+ spelling variants), and fazilat vocabulary for
    the Urdu words this entry's text actually contains."""
    kw = ["durood", "darood", "salat", "salaat",
          "fazilat", "fazeelat", "virtue", "blessings"]
    name_roman = NAME_ROMAN[entry["id"]]
    for tok in tokens(name_roman):
        kw.append(tok)
        kw += ROMAN_VARIANTS.get(tok, [])
    text_words = set()
    for field in ("nameUr", "fazilatUr", "riwayatUr"):
        text_words.update(tokens(entry.get(field) or "", min_len=2))
    for urdu_word, roman_words in FAZILAT_VOCAB.items():
        if DIACRITICS.sub("", urdu_word) in text_words:
            kw += roman_words
    return kw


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
    # Roman Urdu + English (owner order 12 Dec 2026).
    kw += roman_keywords_for(entry)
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
    assert set(ids) == set(NAME_ROMAN), (
        f"NAME_ROMAN mismatch: missing {set(ids) - set(NAME_ROMAN)}, "
        f"extra {set(NAME_ROMAN) - set(ids)}")

    out_entries = []
    for e in entries:
        kw = keywords_for(e)
        out_entries.append({
            "id": e["id"],
            "nameUr": e["nameUr"],
            # Roman-Urdu name (search + English-mode card title).
            "nameRoman": NAME_ROMAN[e["id"]],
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
