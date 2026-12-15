import os
from pathlib import Path
from queue import Empty, Queue
import subprocess
from threading import Thread
import unittest
from uuid import uuid4


SCHEMA = Path(__file__).resolve().parents[1] / "java/src/main/resources/db/001_initial.sql"
SLOT = "TIMESTAMPTZ '2026-12-15 15:00:00+00'"


def insert_booking(*, minutes=0, arena=1, client=1):
    return f"""INSERT INTO booking (client_id, game_id, tariff_id, arena_id, start_at,
                                    duration_min, prep_min, players_count, created_at)
               VALUES ({client}, 1, 1, {arena}, {SLOT} + make_interval(mins => {minutes}),
                       60, 10, 2, {SLOT} - interval '3 hours');"""


@unittest.skipUnless(os.environ.get("VR_ARENA_TEST_POSTGRES") == "1", "requires an isolated PostgreSQL test database")
class TestPostgresSchema(unittest.TestCase):
    def setUp(self):
        self.command = [
            os.environ.get("VR_ARENA_PSQL", "psql"), "-X", "-w", "-qAt",
            "--set=ON_ERROR_STOP=1", "--set=VERBOSITY=verbose",
        ]
        self.schema = f"vr_test_{uuid4().hex}"
        self.env = os.environ.copy()
        pg_options = self.env.get("PGOPTIONS", "")
        self.env["PGOPTIONS"] = f"{pg_options} -c search_path={self.schema},public -c timezone=UTC -c statement_timeout=10000".strip()
        self.env["PGCLIENTENCODING"] = "UTF8"
        self.sql(f"CREATE SCHEMA {self.schema};")
        self.addCleanup(self.sql, f"DROP SCHEMA {self.schema} CASCADE;")
        self.sql("BEGIN;\n" + SCHEMA.read_text(encoding="utf-8") + "\nCOMMIT;")
        self.sql(
            f"""INSERT INTO client (full_name, phone, created_at) VALUES ('Тестовый клиент', '100', {SLOT});
                INSERT INTO game (title, min_players, max_players) VALUES ('Тестовая игра', 2, 4);
                INSERT INTO tariff (name, duration_min, price_per_player_kopecks) VALUES ('60 минут', 60, 50000);
                INSERT INTO arena (name, capacity, prep_min) VALUES ('Площадка 1', 4, 10), ('Площадка 2', 4, 10);
                INSERT INTO equipment_set (arena_id, inventory_code, kind) VALUES
                    (1, 'KIT1', 'HEADSET'), (1, 'KIT2', 'HEADSET'), (2, 'KIT3', 'HEADSET');"""
        )

    def sql(self, script, error=None):
        result = subprocess.run(
            self.command, input=script, capture_output=True, encoding="utf-8", env=self.env, timeout=15,
        )
        if error is None:
            self.assertEqual(result.returncode, 0, result.stderr)
        else:
            self.assertNotEqual(result.returncode, 0, result.stdout)
            self.assertIn(error, result.stderr)
        return result.stdout.strip()

    def test_strong_types_and_foreign_key(self):
        self.sql(insert_booking(client=999), "23503")
        self.sql("UPDATE arena SET prep_min = 'не число' WHERE arena_id = 1;", "22P02")
        self.sql("UPDATE equipment_set SET status = 'UNKNOWN' WHERE equipment_id = 1;", "23514")

    def test_overlap_boundary_and_arena_isolation(self):
        self.sql(insert_booking())
        self.sql(insert_booking(minutes=69), "23P01")
        self.sql(insert_booking(minutes=70) + insert_booking(arena=2))
        self.sql(f"UPDATE booking SET start_at = {SLOT} + interval '69 minutes' WHERE arena_id = 1 AND start_at > {SLOT};", "23P01")
        self.assertEqual(self.sql("SELECT count(*) FROM booking;"), "3")

    def test_concurrent_insert_waits_then_conflicts_after_first_commit(self):
        with subprocess.Popen(
            self.command, stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
            encoding="utf-8", env=self.env,
        ) as writer:
            try:
                writer.stdin.write(
                    "BEGIN;\n" + insert_booking() + "\n"
                    f"""INSERT INTO booking_history (booking_id, event_type, changed_at, new_start_at, new_arena_id)
                        VALUES (1, 'CREATED', {SLOT}, {SLOT}, 1);\n"""
                    + "\\echo booking_written\n"
                )
                writer.stdin.flush()
                result = Queue()

                def wait_for_write():
                    lines = []
                    for line in writer.stdout:
                        if line.strip() == "booking_written":
                            result.put((True, ""))
                            return
                        lines.append(line)
                    result.put((False, "".join(lines)))

                Thread(target=wait_for_write, daemon=True).start()
                try:
                    ready, output = result.get(timeout=10)
                except Empty:
                    self.fail("first transaction did not acquire the booking interval")
                self.assertTrue(ready, output)
                self.sql("SET lock_timeout = '300ms'; " + insert_booking(minutes=1), "55P03")
                stdout, _ = writer.communicate("COMMIT;\n", timeout=10)
                self.assertEqual(writer.returncode, 0, stdout)
            finally:
                if writer.poll() is None:
                    writer.kill()
        self.sql(insert_booking(minutes=1), "23P01")
        self.assertEqual(self.sql("SELECT (SELECT count(*) FROM booking), (SELECT count(*) FROM booking_history);"), "1|1")

    def test_reservation_must_share_arena_and_can_be_reassigned_after_cancel(self):
        self.sql(insert_booking() + "INSERT INTO booking_equipment VALUES (1, 1, 1);")
        self.sql("INSERT INTO booking_equipment VALUES (1, 3, 1);", "23503")
        self.sql("UPDATE booking SET status = 'CANCELLED' WHERE booking_id = 1;", "RELEASE_BOOKING_EQUIPMENT_FIRST")
        self.sql(
            "BEGIN; DELETE FROM booking_equipment WHERE booking_id = 1;"
            "UPDATE booking SET status = 'CANCELLED' WHERE booking_id = 1;"
            + insert_booking() + "INSERT INTO booking_equipment VALUES (2, 1, 1); COMMIT;"
        )
        self.assertEqual(self.sql("SELECT booking_id FROM booking_equipment;"), "2")

    def test_failed_reschedule_rolls_back_original_reservation(self):
        self.sql(insert_booking() + insert_booking(minutes=70) + "INSERT INTO booking_equipment VALUES (2, 1, 1);")
        self.sql(
            "BEGIN; DELETE FROM booking_equipment WHERE booking_id = 2;"
            f"UPDATE booking SET start_at = {SLOT} WHERE booking_id = 2; COMMIT;", "23P01",
        )
        self.assertEqual(self.sql("SELECT booking_id FROM booking_equipment;"), "2")
        self.assertEqual(self.sql(f"SELECT start_at = {SLOT} + interval '70 minutes' FROM booking WHERE booking_id = 2;"), "t")

    def test_session_requires_matching_arena_and_complete_issue_set(self):
        self.sql(insert_booking())
        self.sql("INSERT INTO session (booking_id, arena_id) VALUES (1, 2);", "23503")
        session_id = self.sql("INSERT INTO session (booking_id, arena_id) VALUES (1, 1) RETURNING session_id;")
        self.sql("INSERT INTO session (booking_id, arena_id) VALUES (1, 1);", "23505")
        start = f"UPDATE session SET status = 'IN_PROGRESS', started_at = {SLOT} WHERE session_id = {session_id};"
        self.sql(start, "SESSION_START_REQUIRES_ALL_ISSUES")
        self.sql(
            f"INSERT INTO session_equipment (session_id, equipment_id, arena_id, issued_at) VALUES "
            f"({session_id}, 1, 1, {SLOT}), ({session_id}, 2, 1, {SLOT});"
            "UPDATE equipment_set SET status = 'ISSUED' WHERE equipment_id IN (1, 2);" + start
        )
        self.sql("UPDATE booking SET status = 'NO_SHOW' WHERE booking_id = 1;", "BOOKING_HAS_SESSION")

    def test_one_open_issue_and_return_requires_condition(self):
        self.sql(insert_booking() + "INSERT INTO session (booking_id, arena_id) VALUES (1, 1);")
        issue = f"INSERT INTO session_equipment (session_id, equipment_id, arena_id, issued_at) VALUES (1, 1, 1, {SLOT});"
        self.sql(issue)
        self.sql(issue, "23505")
        self.sql(f"UPDATE session_equipment SET returned_at = {SLOT} WHERE issue_id = 1;", "23514")
        self.sql(f"UPDATE session_equipment SET returned_at = {SLOT}, return_condition = 'ok' WHERE issue_id = 1;" + issue)
        self.assertEqual(self.sql("SELECT count(*) FROM session_equipment;"), "2")

    def test_booking_and_history_are_visible_through_new_connection(self):
        self.sql(
            "BEGIN;" + insert_booking()
            + f"""INSERT INTO booking_history (booking_id, event_type, changed_at, new_start_at, new_arena_id)
                   VALUES (1, 'CREATED', {SLOT}, {SLOT}, 1); COMMIT;"""
        )
        self.assertEqual(self.sql("SELECT status, event_type FROM booking JOIN booking_history USING (booking_id);"), "CONFIRMED|CREATED")
