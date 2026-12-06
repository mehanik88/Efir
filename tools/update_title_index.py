#!/usr/bin/env python3
"""Extend Efir's SQLite title index with Russian Wikipedia and Wikidata."""

import argparse
import datetime as dt
import gzip
import hashlib
import json
import re
import shutil
import sqlite3
import time
import unicodedata
import urllib.error
import urllib.parse
import urllib.request
from pathlib import Path


WIKIPEDIA = "https://ru.wikipedia.org/w/api.php"
WIKIDATA = "https://www.wikidata.org/w/api.php"
AGENT = "Efir title index (https://github.com/mehanik88/Efir)"
TYPES = {
    1: {"Q11424", "Q202866", "Q506240", "Q226730", "Q229390", "Q24862"},
    2: {"Q5398426", "Q5268779", "Q1259759", "Q1366112", "Q581714", "Q21191270"},
}


def api(endpoint, **params):
    params.update(format="json", formatversion=2, maxlag=5)
    request = urllib.request.Request(
        endpoint + "?" + urllib.parse.urlencode(params), headers={"User-Agent": AGENT}
    )
    for attempt in range(4):
        wait = 2 ** attempt
        try:
            time.sleep(0.25)
            with urllib.request.urlopen(request, timeout=30) as response:
                body = json.load(response)
            if "error" not in body:
                return body
            code = body["error"]["code"]
            if code not in {"maxlag", "ratelimited", "readonly"} or attempt == 3:
                raise RuntimeError(f"{endpoint} returned {code}")
        except urllib.error.HTTPError as error:
            if error.code not in {429, 500, 502, 503, 504} or attempt == 3:
                raise
            retry_after = error.headers.get("Retry-After", "")
            if retry_after.isdecimal():
                wait = max(wait, int(retry_after))
        except (urllib.error.URLError, TimeoutError, json.JSONDecodeError):
            if attempt == 3:
                raise
        time.sleep(wait)


def chunks(items, size=50):
    items = sorted(items)
    for start in range(0, len(items), size):
        yield "|".join(map(str, items[start:start + size]))


def category(name, *, include_subcategories):
    params = dict(action="query", list="categorymembers", cmtitle="Категория:" + name,
                  cmlimit="max", cmnamespace="0|14" if include_subcategories else "0")
    while True:
        body = api(WIKIPEDIA, **params)
        yield from body["query"]["categorymembers"]
        if "continue" not in body:
            break
        params.update(body["continue"])


def articles(year, kind):
    roots = (
        [f"Фильмы {year} года", f"Мультфильмы {year} года"]
        if kind == 1 else [f"Телесериалы, запущенные в {year} году"]
    )
    pages, subcategories = set(), set()
    for name in roots:
        for row in category(name, include_subcategories=True):
            if row["ns"] == 0:
                pages.add(row["pageid"])
            elif str(year) in row["title"]:
                subcategories.add(row["title"].split(":", 1)[1])
    for name in sorted(subcategories.difference(roots)):
        pages.update(row["pageid"] for row in category(name, include_subcategories=False))
    for group in chunks(pages):
        body = api(WIKIPEDIA, action="query", prop="pageprops", ppprop="wikibase_item", pageids=group)
        for page in body["query"]["pages"]:
            item = page.get("pageprops", {}).get("wikibase_item")
            if item:
                yield item


def values(claims, prop):
    statements = [row for row in claims.get(prop, []) if row["rank"] != "deprecated"]
    preferred = [row for row in statements if row["rank"] == "preferred"]
    return [row["mainsnak"]["datavalue"]["value"] for row in preferred or statements
            if "datavalue" in row["mainsnak"]]


def external_id(claims, prop, pattern):
    ids = {int(match[1]) for value in values(claims, prop) if (match := re.fullmatch(pattern, value))}
    return next(iter(ids)) if len(ids) == 1 else 0


def normalized(name):
    letters = (ch if unicodedata.category(ch)[0] in "LN" else " "
               for ch in name.lower().replace("ё", "е"))
    return " ".join("".join(letters).split())


def title_rows(entity, kind, category_year):
    claims = entity.get("claims", {})
    if not TYPES[kind].intersection(row["id"] for row in values(claims, "P31")):
        return []
    imdb = external_id(claims, "P345", r"tt([0-9]{7,10})")
    if not imdb:
        return []
    kp = external_id(claims, "P2603", r"([0-9]{1,10})")
    dates = values(claims, "P580") if kind == 2 else []
    if not dates:
        dates = values(claims, "P577")
    years = [int(date["time"][1:5]) for date in dates
             if date["precision"] >= 9 and re.match(r"^\+(18|19|20)[0-9]{2}-", date["time"])]
    year = min(years, default=category_year)
    names = {row["value"] for row in entity.get("labels", {}).values()}
    names.update(row["value"] for rows in entity.get("aliases", {}).values() for row in rows)
    names.update(row["text"] for row in values(claims, "P1476"))
    return [(name, kind, year, imdb, kp) for name in sorted({normalized(name) for name in names} - {""})]


def update(database, years):
    with sqlite3.connect(database) as db:
        for year in years:
            for kind in TYPES:
                ids = set(articles(year, kind))
                before = db.total_changes
                for group in chunks(ids, 25):
                    body = api(WIKIDATA, action="wbgetentities", ids=group, languages="ru|en",
                               props="labels|aliases|claims")
                    for entity in body["entities"].values():
                        rows = title_rows(entity, kind, year)
                        db.executemany("INSERT OR IGNORE INTO titles VALUES (?,?,?,?,?)", rows)
                        if rows and rows[0][4]:
                            db.execute("INSERT OR IGNORE INTO kp_ids VALUES (?,?)", (rows[0][4], rows[0][3]))
                print(f"{year} kind={kind} entities={len(ids)} added={db.total_changes - before}", flush=True)
        if db.execute("PRAGMA user_version").fetchone()[0] != 1:
            db.execute("PRAGMA user_version=1")
        if db.execute("PRAGMA quick_check").fetchone() != ("ok",):
            raise RuntimeError("SQLite integrity check failed")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--seed", type=Path, required=True, help="Existing gzip-compressed SQLite index")
    parser.add_argument("--output", type=Path, required=True, help="Directory for SQLite and its checksum")
    parser.add_argument("--year", type=int, action="append", help="Refresh these years instead of the daily selection")
    args = parser.parse_args()
    today = dt.datetime.now(dt.timezone.utc).date()
    historical = 1888 + today.toordinal() % (today.year - 1889)
    years = args.year or [today.year, today.year - 1, today.year + 1, historical]
    args.output.mkdir(parents=True, exist_ok=True)
    database = args.output / "titles-v1.sqlite"
    with gzip.open(args.seed, "rb") as source, database.open("wb") as target:
        shutil.copyfileobj(source, target)
    update(database, years)
    with database.open("rb") as source:
        revision = hashlib.file_digest(source, "sha256").hexdigest()
        source.seek(0)
        with (args.output / "titles-v1.sqlite.gz").open("wb") as target:
            with gzip.GzipFile(filename="", mode="wb", fileobj=target, mtime=0) as archive:
                shutil.copyfileobj(source, archive)
    (args.output / "titles-v1.sha256").write_text(revision + "\n", encoding="ascii")


if __name__ == "__main__":
    main()
