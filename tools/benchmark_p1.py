"""Host SQLite read baseline. Synthetic data, warm projection, no UI or Room overhead."""

import json
import sqlite3
from pathlib import Path
from statistics import median
from time import perf_counter_ns


def measure(db, sql, probe=None):
    samples = []
    for _ in range(12):
        start = perf_counter_ns()
        # Include the bounded density check in the new daily path.
        query = sql if probe is None or db.execute(probe[0]).fetchone()[0] else probe[1]
        rows = db.execute(query).fetchall()
        samples.append((perf_counter_ns() - start) / 1e6)
    return rows, median(samples[1:])


def benchmark(db, size):
    schema = next((Path(__file__).resolve().parents[1] / "app/schemas").glob("*/10.json"))
    for entity in json.loads(schema.read_text(encoding="utf8"))["database"]["entities"]:
        name = entity["tableName"]
        if name not in ("measurement_sessions", "session_notes", "daily_bp_summary"):
            continue
        for statement in [entity, *entity["indices"]]:
            db.execute(statement["createSql"].replace("${TABLE_NAME}", name))
    db.executemany(
        """INSERT INTO measurement_sessions
        (id, measuredAt, scene, note, avgSystolic, avgDiastolic, avgPulse, category,
         highRiskAlertTriggered, createdAt, updatedAt)
        VALUES (?, ?, '', ?, ?, 80, 70, 'NORMAL', 0, 0, 0)""",
        ((f"session-{i:08d}", (i * 365 // size) * 86400000 + i // 3,
          "walk" if i % 10 == 0 else None, 110 + i % 31) for i in range(size)),
    )
    db.execute("""INSERT INTO session_notes SELECT id, measuredAt, avgSystolic, avgDiastolic,
                  note, symptomNote, factorNote FROM measurement_sessions WHERE note IS NOT NULL""")
    # Fill the entire exported row width. Only the count and systolic sum are checked here.
    fields = {"epochDay": "measuredAt/86400000", "sessionCount": "count(*)",
              "sumSystolic": "sum(avgSystolic)", "highestSessionId": "max(id)",
              "lowestSessionId": "min(id)"}
    columns = [fields.get(row[1], "'NORMAL'" if row[2] == "TEXT" else "100")
               for row in db.execute("PRAGMA table_info(daily_bp_summary)")]
    db.execute("INSERT INTO daily_bp_summary SELECT " + ",".join(columns) +
               " FROM measurement_sessions GROUP BY measuredAt/86400000")
    common = " FROM measurement_sessions WHERE measuredAt >= 0 AND measuredAt < 31536000000"
    raw = "SELECT id, measuredAt, avgSystolic, avgDiastolic, avgPulse, category, highRiskAlertTriggered"
    history = (raw + ", COALESCE(timePeriod,scene), note" +
               common.replace("31536000000", "2592000000") + " ORDER BY measuredAt DESC,id ASC")
    notes = """SELECT * FROM session_notes WHERE COALESCE(note,'') LIKE '%walk%'
               OR COALESCE(symptomNote,'') LIKE '%walk%' OR COALESCE(factorNote,'') LIKE '%walk%'
               ORDER BY measuredAt DESC,sessionId ASC"""
    daily = "SELECT * FROM daily_bp_summary WHERE epochDay BETWEEN 0 AND 364 ORDER BY epochDay"
    for label, before, after in (
        ("daily", raw + common + " ORDER BY measuredAt ASC,id DESC", daily),
        ("history", history, history + " LIMIT 50"),
        ("notes", notes, notes + " LIMIT 51"),
    ):
        old, old_ms = measure(db, before)
        probe = ("SELECT EXISTS(SELECT 1" + common + " LIMIT 1 OFFSET 100)", before)
        new, new_ms = measure(db, after, probe if label == "daily" else None)
        if label == "daily" and size > 100:
            assert sum(r[1] for r in new) == size
            assert sum(r[2] for r in new) == sum(r[2] for r in old)
        elif label == "daily":
            assert old == new
        else:
            assert new == old[:50 if label == "history" else 51]
        print(f"{size:6} {label:7} {len(old):6} -> {len(new):3} rows "
              f"{old_ms:8.3f} -> {new_ms:6.3f} ms")


if __name__ == "__main__":
    print("SQLite", sqlite3.sqlite_version, "11 timed runs, median, cached data")
    for count in (100, 5000, 50000, 100000):
        connection = sqlite3.connect(":memory:")
        try:
            benchmark(connection, count)
        finally:
            connection.close()
