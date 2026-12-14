"""Compare full-result note searches on the exported Room schemas, on host SQLite."""

import json
from pathlib import Path
import sqlite3
from statistics import median
from time import perf_counter_ns


SCHEMAS = Path(__file__).resolve().parents[1] / "app" / "schemas"


def prepare(version, stride):
    db = sqlite3.connect(":memory:")
    schema = next(SCHEMAS.glob(f"*/{version}.json"))
    for entity in json.loads(schema.read_text(encoding="utf-8"))["database"]["entities"]:
        table = entity["tableName"]
        if table in ("measurement_sessions", "session_notes"):
            for item in [entity, *entity["indices"]]:
                db.execute(item["createSql"].replace("${TABLE_NAME}", table))
    db.executemany(
        """INSERT INTO measurement_sessions
           (id, measuredAt, scene, note, avgSystolic, avgDiastolic, category,
            highRiskAlertTriggered, createdAt, updatedAt)
           VALUES (?, ?, '', ?, 120, 80, 'NORMAL', 0, 0, 0)""",
        ((str(i), i // 3, None if i % stride else ("walk" if i // stride % 2 else "rest"))
         for i in range(50_000)),
    )
    if version == 10:
        db.execute("""INSERT INTO session_notes
                      SELECT id, measuredAt, avgSystolic, avgDiastolic, note, symptomNote, factorNote
                      FROM measurement_sessions WHERE note IS NOT NULL""")
    table, key = ("session_notes", "sessionId") if version == 10 else ("measurement_sessions", "id")
    sql = rf"""SELECT {key}, measuredAt, avgSystolic, avgDiastolic, note, symptomNote, factorNote
              FROM {table}
              WHERE COALESCE(note, '') LIKE :pattern ESCAPE '\'
                 OR COALESCE(symptomNote, '') LIKE :pattern ESCAPE '\'
                 OR COALESCE(factorNote, '') LIKE :pattern ESCAPE '\'
              ORDER BY measuredAt DESC, {key} ASC"""
    if version == 10:
        sql += " LIMIT 2147483647"
    return db, sql


def compare(stride):
    pairs = [prepare(version, stride) for version in (9, 10)]
    try:
        for pattern in ("%walk%", "%missing%"):
            times = [[], []]
            for iteration in range(16):
                results = [None, None]
                for j in (iteration % 2, 1 - iteration % 2):
                    db, sql = pairs[j]
                    start = perf_counter_ns()
                    results[j] = db.execute(sql, {"pattern": pattern}).fetchall()
                    times[j].append((perf_counter_ns() - start) / 1e6)
                if results[0] != results[1]:
                    raise ValueError("Result contents or ordering changed")
            old, new = (median(samples[1:]) for samples in times)
            print(f"{100 / stride:g}% notes {pattern} rows={len(results[0])} "
                  f"v9={old:.3f}ms v10={new:.3f}ms speedup={old / new:.2f}x")
    finally:
        for db, _ in pairs:
            db.close()


if __name__ == "__main__":
    print("SQLite", sqlite3.sqlite_version, "50000 sessions, 15 timed runs, median")
    for stride in (100, 10, 1):
        compare(stride)
