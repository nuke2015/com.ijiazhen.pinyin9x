#!/usr/bin/env python3
# [邻接词归转热词-2026-09-25] 意图：批量读取 pinyin_dict.db 邻接词，把有意义部分转为热词，超过6字丢弃

import argparse
import sqlite3
import time
from pathlib import Path

LETTER_TO_DIGIT = [0] * 26
for d, group in enumerate(["", "", "abc", "def", "ghi", "jkl", "mno", "pqrs", "tuv", "wxyz"]):
    for ch in group:
        LETTER_TO_DIGIT[ord(ch) - ord("a")] = d

MAX_LEN = 6
DEFAULT_DB = Path(__file__).resolve().parents[1] / "app" / "src" / "main" / "assets" / "pinyin_dict.db"


def is_all_chinese(s: str) -> bool:
    if not s:
        return False
    return all(0x4E00 <= ord(ch) <= 0x9FFF for ch in s)


def ensure_columns(cur: sqlite3.Cursor) -> None:
    cols = {row[1] for row in cur.execute("PRAGMA table_info(phrases)")}
    if "source" not in cols:
        cur.execute("ALTER TABLE phrases ADD COLUMN source TEXT NOT NULL DEFAULT 'system'")
    if "updated_at" not in cols:
        cur.execute("ALTER TABLE phrases ADD COLUMN updated_at INTEGER NOT NULL DEFAULT 0")


def load_phrase_set(cur: sqlite3.Cursor) -> set:
    return {row[0] for row in cur.execute("SELECT phrase FROM phrases")}


def load_pinyin_map(cur: sqlite3.Cursor) -> dict:
    mapping = {}
    for hanzi, pinyin in cur.execute(
        "SELECT hanzi, pinyin FROM chars ORDER BY freq DESC"
    ):
        if hanzi and hanzi not in mapping:
            mapping[hanzi] = pinyin
    return mapping


def to_digit_seq(text: str, pinyin_map: dict) -> str:
    digits = []
    for ch in text:
        py = pinyin_map.get(ch)
        if not py:
            return ""
        for c in py:
            idx = ord(c) - ord("a")
            if idx < 0 or idx >= 26:
                return ""
            digits.append(str(LETTER_TO_DIGIT[idx]))
    return "".join(digits)


def segment_for_hot_words(text: str, phrase_set: set) -> list:
    result = []
    if not text:
        return result
    pos = 0
    unknown = []
    n = len(text)
    while pos < n:
        matched_len = 0
        upper = min(MAX_LEN, n - pos)
        for length in range(2, upper + 1):
            sub = text[pos : pos + length]
            if sub in phrase_set:
                matched_len = length
                break
        if matched_len > 0:
            matched = text[pos : pos + matched_len]
            if len(unknown) == 1:
                merged = unknown[0] + matched
                result.append(merged if len(merged) <= MAX_LEN else matched)
            else:
                blob = "".join(unknown)
                if 2 <= len(blob) <= MAX_LEN:
                    result.append(blob)
                result.append(matched)
            unknown = []
            pos += matched_len
        else:
            unknown.append(text[pos])
            pos += 1
    blob = "".join(unknown)
    if 2 <= len(blob) <= MAX_LEN:
        result.append(blob)
    elif len(unknown) == 1 and result:
        last = result[-1]
        if len(last) + 1 <= MAX_LEN:
            result[-1] = last + unknown[0]
    return result


def collect_units(context: str, next_word: str, phrase_set: set) -> list:
    units = []
    for part in (context, next_word):
        if not part or not is_all_chinese(part):
            continue
        if 2 <= len(part) <= MAX_LEN:
            units.append(part)
        elif len(part) > MAX_LEN:
            for sub in segment_for_hot_words(part, phrase_set):
                if 2 <= len(sub) <= MAX_LEN and is_all_chinese(sub):
                    units.append(sub)
    combo = (context or "") + (next_word or "")
    if 2 <= len(combo) <= MAX_LEN and is_all_chinese(combo):
        units.append(combo)
    seen = []
    used = set()
    for w in units:
        if w not in used:
            used.add(w)
            seen.append(w)
    return seen


def upsert_hotword(cur: sqlite3.Cursor, digit_seq: str, phrase: str, now: int, exists: bool) -> None:
    if exists:
        cur.execute(
            "UPDATE phrases SET freq=freq+50, source='user', updated_at=? "
            "WHERE digit_seq=? AND phrase=?",
            (now, digit_seq, phrase),
        )
        if cur.rowcount == 0:
            cur.execute(
                "UPDATE phrases SET freq=freq+50, source='user', updated_at=? WHERE phrase=?",
                (now, phrase),
            )
    else:
        cur.execute(
            "INSERT OR IGNORE INTO phrases (digit_seq, phrase, freq, source, updated_at) "
            "VALUES (?, ?, ?, 'user', ?)",
            (digit_seq, phrase, 300, now),
        )


def convert(db_path: Path) -> None:
    conn = sqlite3.connect(str(db_path))
    cur = conn.cursor()
    ensure_columns(cur)
    phrase_set = load_phrase_set(cur)
    pinyin_map = load_pinyin_map(cur)
    now = int(time.time())

    deleted_adj = cur.execute(
        "DELETE FROM ngram_adjacency WHERE length(context) > ? OR length(next_word) > ?",
        (MAX_LEN, MAX_LEN),
    ).rowcount
    deleted_hot = cur.execute(
        "DELETE FROM phrases WHERE source='user' AND length(phrase) > ?",
        (MAX_LEN,),
    ).rowcount

    rows = cur.execute("SELECT context, next_word FROM ngram_adjacency").fetchall()
    added = 0
    boosted = 0
    skipped = 0
    for context, next_word in rows:
        units = collect_units(context, next_word, phrase_set)
        if not units:
            skipped += 1
            continue
        for w in units:
            if len(w) > MAX_LEN or not is_all_chinese(w):
                continue
            digit_seq = to_digit_seq(w, pinyin_map)
            if not digit_seq:
                continue
            exists = w in phrase_set
            upsert_hotword(cur, digit_seq, w, now, exists)
            if exists:
                boosted += 1
            else:
                added += 1
                phrase_set.add(w)

    conn.commit()
    user_count = cur.execute("SELECT COUNT(*) FROM phrases WHERE source='user'").fetchone()[0]
    adj_count = cur.execute("SELECT COUNT(*) FROM ngram_adjacency").fetchone()[0]
    conn.close()

    print(f"db: {db_path}")
    print(f"deleted adjacency >{MAX_LEN}: {deleted_adj}")
    print(f"deleted user hotwords >{MAX_LEN}: {deleted_hot}")
    print(f"adjacency rows scanned: {len(rows)}")
    print(f"hotwords added: {added}")
    print(f"hotwords boosted: {boosted}")
    print(f"adjacency skipped: {skipped}")
    print(f"user hotwords total: {user_count}")
    print(f"adjacency remaining: {adj_count}")


def demo_segment(db_path: Path, text: str) -> None:
    conn = sqlite3.connect(str(db_path))
    cur = conn.cursor()
    phrase_set = load_phrase_set(cur)
    words = segment_for_hot_words(text, phrase_set)
    combos = []
    for i in range(len(words)):
        combo = words[i]
        for j in range(i + 1, len(words)):
            combo += words[j]
            if len(combo) > MAX_LEN:
                break
            combos.append(combo)
    conn.close()
    print("input:", text)
    print("words:", words)
    print("combos:", combos)


def main() -> None:
    parser = argparse.ArgumentParser(description="将邻接词有意义部分批量转为热词")
    parser.add_argument("--db", default=str(DEFAULT_DB), help="pinyin_dict.db 路径")
    parser.add_argument("--demo", default="", help="仅演示分词，不写库")
    args = parser.parse_args()
    db_path = Path(args.db)
    if not db_path.exists():
        raise SystemExit(f"数据库不存在: {db_path}")
    if args.demo:
        demo_segment(db_path, args.demo)
        return
    convert(db_path)


if __name__ == "__main__":
    main()
