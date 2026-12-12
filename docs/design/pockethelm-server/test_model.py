"""Executable design examples for a single session, not the production service."""
import json
import sqlite3
import subprocess
import sys
import tempfile
import unittest
from concurrent.futures import ThreadPoolExecutor
from contextlib import closing
from pathlib import Path
from threading import Barrier


class Conflict(Exception):
    pass


class DesignTests(unittest.TestCase):
    def setUp(self):
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.db = Path(folder.name) / "model.sqlite"
        self.reader = sqlite3.connect(self.db)
        self.addCleanup(self.reader.close)
        self.reader.executescript("""
            PRAGMA journal_mode=WAL;
            CREATE TABLE state(rev INTEGER, turn TEXT, seq INTEGER, body TEXT);
            INSERT INTO state VALUES(12,'T',40,'a');
            CREATE TABLE queue(id TEXT PRIMARY KEY, body TEXT, status TEXT);
            INSERT INTO queue VALUES('A','first','waiting'),('B','second','waiting');
            CREATE TABLE operations(id TEXT PRIMARY KEY, payload TEXT, rev INTEGER);
            CREATE TABLE events(seq INTEGER PRIMARY KEY, kind TEXT, body TEXT);
        """)

    def mutate(self, op, action, rev=12, turn="T", text=None):
        """Competing commands for item B. BEGIN IMMEDIATE serializes writers."""
        payload = json.dumps([action, rev, turn, text])
        with closing(sqlite3.connect(self.db)) as db, db:
            db.execute("BEGIN IMMEDIATE")
            old = db.execute("SELECT payload,rev FROM operations WHERE id=?", (op,)).fetchone()
            if old:
                if old[0] != payload:
                    raise Conflict("id reused")
                return old[1]
            head = db.execute("SELECT rev,turn FROM state").fetchone()
            body, status = db.execute("SELECT body,status FROM queue WHERE id='B'").fetchone()
            if head != (rev, turn) or status != "waiting":
                raise Conflict("stale or claimed")
            if action == "edit":
                body = text
            elif action == "promote":
                status = "reserved"
            else:
                raise ValueError(action)
            db.execute("UPDATE queue SET body=?,status=? WHERE id='B'", (body, status))
            db.execute("UPDATE state SET rev=rev+1,seq=seq+1")
            db.execute("INSERT INTO events SELECT seq,?,? FROM state", (action, body))
            db.execute("INSERT INTO operations VALUES(?,?,?)", (op, payload, rev + 1))
            return rev + 1

    def test_racing_edit_and_promote(self):
        start = Barrier(2)

        def submit(action):
            start.wait()
            try:
                self.mutate(action, action, text="changed" if action == "edit" else None)
                return action
            except Conflict:
                return None

        with ThreadPoolExecutor(max_workers=2) as pool:
            winners = [x for x in pool.map(submit, ("edit", "promote")) if x]
        self.assertEqual(len(winners), 1)
        expected = ("changed", "waiting") if winners == ["edit"] else ("second", "reserved")
        self.assertEqual(self.reader.execute("SELECT body,status FROM queue ORDER BY id").fetchall(),
                         [("first", "waiting"), expected])
        self.assertEqual(self.reader.execute("SELECT kind,body FROM events").fetchall(),
                         [(winners[0], expected[0])])

    def test_stale_turn_or_queue_never_claims(self):
        self.mutate("edit", "edit", text="changed")
        for rev, turn in [(12, "T"), (13, "other")]:
            with self.assertRaises(Conflict):
                self.mutate("old", "promote", rev, turn)
        self.mutate("fresh", "promote", 13)
        self.assertEqual(self.reader.execute("SELECT body FROM events WHERE kind='promote'").fetchall(),
                         [("changed",)])

    def test_receipt_lost_after_commit(self):
        self.mutate("op", "promote")
        self.assertEqual(self.mutate("op", "promote"), 13)
        with self.assertRaises(Conflict):
            self.mutate("op", "edit", text="different")
        self.assertEqual(self.reader.execute("SELECT count(*) FROM events").fetchone(), (1,))

    def test_failure_before_commit(self):
        self.reader.executescript("""
            CREATE TRIGGER fail BEFORE INSERT ON operations
            BEGIN SELECT RAISE(ABORT,'commit interrupted'); END;
        """)
        with self.assertRaises(sqlite3.IntegrityError):
            self.mutate("op", "promote")
        self.assertEqual(self.reader.execute("SELECT rev,seq FROM state").fetchone(), (12, 40))
        self.assertEqual(self.reader.execute("SELECT status FROM queue WHERE id='B'").fetchone(), ("waiting",))
        self.assertEqual(self.reader.execute("SELECT count(*) FROM events").fetchone(), (0,))

    def test_worker_exits_after_dispatch_before_receipt(self):
        self.mutate("op", "promote")
        # A separate process commits before emitting the simulated engine write.
        worker = """
import os, sqlite3, sys
db = sqlite3.connect(sys.argv[1])
with db:
    claimed = db.execute("UPDATE queue SET status='dispatching' WHERE id='B' AND status='reserved'")
    if claimed.rowcount != 1:
        sys.exit(0)
    db.execute("UPDATE state SET seq=seq+1")
    db.execute("INSERT INTO events SELECT seq,'dispatching','B' FROM state")
print('engine write', flush=True)
os._exit(42)
"""
        def run_worker():
            return subprocess.run([sys.executable, "-c", worker, str(self.db)],
                                  capture_output=True, text=True, timeout=10)

        first = run_worker()
        self.assertEqual((first.returncode, first.stdout), (42, "engine write\n"))
        with self.reader as db:
            db.execute("UPDATE queue SET status='unknown' WHERE status='dispatching'")
            db.execute("UPDATE state SET seq=seq+1")
            db.execute("INSERT INTO events SELECT seq,'unknown','B' FROM state")
        restart = run_worker()
        self.assertEqual((restart.returncode, restart.stdout), (0, ""))
        with self.assertRaises(Conflict):
            self.mutate("retry", "promote", 13)
        self.assertEqual(self.reader.execute("SELECT kind FROM events ORDER BY seq").fetchall(),
                         [("promote",), ("dispatching",), ("unknown",)])

    def test_same_turn_update_during_snapshot(self):
        self.reader.execute("BEGIN")
        cursor, = self.reader.execute("SELECT seq FROM state").fetchone()
        with closing(sqlite3.connect(self.db)) as writer, writer:
            writer.execute("UPDATE state SET seq=seq+1,body='abc'")
            writer.execute("INSERT INTO events SELECT seq,'replace',body FROM state")
        self.assertEqual(self.reader.execute("SELECT turn,body FROM state").fetchone(), ("T", "a"))
        self.reader.commit()
        events = self.reader.execute("SELECT seq,body FROM events WHERE seq>? ORDER BY seq", (cursor,)).fetchall()
        self.assertEqual(events, [(cursor + 1, "abc")])
        self.assertEqual(self.reader.execute("SELECT seq,body FROM state").fetchone(), events[-1])


if __name__ == "__main__":
    unittest.main()
