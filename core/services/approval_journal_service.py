"""Durable state for resumable, all-or-nothing CAD submission approval."""

import json
import sqlite3
import uuid
from contextlib import contextmanager, nullcontext


_PHASES = {
    "PREPARING": 0,
    "FILES_READY": 1,
    "STRUCTURE_APPLIED": 2,
    "RECORDS_FINALIZED": 3,
    "CHECKINS_COMPLETED": 4,
    "COMPLETED": 5,
}


def _canonical(value):
    return json.dumps(value, sort_keys=True, separators=(",", ":"), ensure_ascii=True)


class ApprovalJournalService:
    def __init__(self, db_name):
        self.db_name = db_name

    @contextmanager
    def _connection(self):
        conn = sqlite3.connect(self.db_name)
        conn.row_factory = sqlite3.Row
        try:
            with conn:
                yield conn
        finally:
            conn.close()

    def get(self, project_id, commit_id, snapshot_sha256):
        with self._connection() as conn:
            row = conn.execute("""
                SELECT * FROM cad_submission_approvals
                WHERE project_id=? AND commit_id=? AND snapshot_sha256=?
            """, (int(project_id), str(commit_id), str(snapshot_sha256))).fetchone()
        return dict(row) if row else None

    def latest(self, project_id, commit_id):
        with self._connection() as conn:
            row = conn.execute("""
                SELECT * FROM cad_submission_approvals
                WHERE project_id=? AND commit_id=?
                ORDER BY rowid DESC LIMIT 1
            """, (int(project_id), str(commit_id))).fetchone()
        return dict(row) if row else None

    def get_by_id(self, approval_id):
        with self._connection() as conn:
            row = conn.execute(
                "SELECT * FROM cad_submission_approvals WHERE approval_id=?",
                (str(approval_id),),
            ).fetchone()
        return dict(row) if row else None

    def begin(self, project_id, commit_id, snapshot_sha256, approver_id,
              message, merge_id=None, *, require_validated=False):
        """Create one approval identity, or return its existing retry record."""
        approval_id = uuid.uuid4().hex
        stable_merge_id = merge_id or f"merge_{uuid.uuid4().hex[:12]}"
        with self._connection() as conn:
            conn.execute("BEGIN IMMEDIATE")
            if require_validated:
                statuses = {row[0] for row in conn.execute("""
                    SELECT DISTINCT status FROM commits WHERE project_id=? AND commit_id=?
                """, (int(project_id), str(commit_id)))}
                if statuses != {"Validated"}:
                    raise ValueError("The submission changed or was returned before Master approval started.")
                review = conn.execute("""
                    SELECT validated_snapshot_sha256 FROM cad_review_rounds WHERE project_id=? AND commit_id=?
                """, (int(project_id), str(commit_id))).fetchone()
                if review and review[0] != str(snapshot_sha256):
                    raise ValueError("Master can publish only the snapshot approved by the validator.")
            row = conn.execute("""
                SELECT * FROM cad_submission_approvals
                WHERE project_id=? AND commit_id=? AND snapshot_sha256=?
            """, (int(project_id), str(commit_id), str(snapshot_sha256))).fetchone()
            if row:
                return dict(row)
            conn.execute("""
                INSERT INTO cad_submission_approvals(
                    approval_id,project_id,commit_id,snapshot_sha256,
                    approver_id,merge_id,message,status
                ) VALUES(?,?,?,?,?,?,?,'PREPARING')
            """, (approval_id, int(project_id), str(commit_id),
                  str(snapshot_sha256), int(approver_id), stable_merge_id,
                  str(message or "")))
            conn.execute("""
                INSERT INTO cad_submission_approval_events(
                    approval_id,project_id,commit_id,actor_user_id,
                    from_status,to_status
                ) VALUES(?,?,?,?,?,?)
            """, (approval_id, int(project_id), str(commit_id),
                  int(approver_id), "NONE", "PREPARING"))
            return dict(conn.execute(
                "SELECT * FROM cad_submission_approvals WHERE approval_id=?",
                (approval_id,),
            ).fetchone())

    def save_plan(self, approval_id, plan):
        encoded = _canonical(plan)
        with self._connection() as conn:
            conn.execute("BEGIN IMMEDIATE")
            row = conn.execute(
                "SELECT plan_json FROM cad_submission_approvals WHERE approval_id=?",
                (str(approval_id),),
            ).fetchone()
            if not row:
                raise ValueError("Approval journal entry was not found.")
            current = str(row["plan_json"] or "{}")
            if current not in {"", "{}", encoded}:
                raise ValueError("The saved approval plan differs from this retry.")
            conn.execute("""
                UPDATE cad_submission_approvals
                SET plan_json=?,last_error=NULL,updated_at=datetime('now')
                WHERE approval_id=?
            """, (encoded, str(approval_id)))
        return json.loads(encoded)

    def set_message_if_empty(self, approval_id, message):
        value = str(message or "").strip()
        if not value:
            raise ValueError("Approval message is required.")
        with self._connection() as conn:
            conn.execute("BEGIN IMMEDIATE")
            row = conn.execute(
                "SELECT message FROM cad_submission_approvals WHERE approval_id=?",
                (str(approval_id),),
            ).fetchone()
            if not row:
                raise ValueError("Approval journal entry was not found.")
            current = str(row["message"] or "").strip()
            if not current:
                conn.execute("""
                    UPDATE cad_submission_approvals
                    SET message=?,updated_at=datetime('now')
                    WHERE approval_id=? AND trim(message)=''
                """, (value, str(approval_id)))
                return value
            return current

    def plan(self, record):
        try:
            value = json.loads(record.get("plan_json") or "{}")
        except (TypeError, ValueError, json.JSONDecodeError):
            raise ValueError("The saved approval plan is invalid.")
        if not isinstance(value, dict):
            raise ValueError("The saved approval plan is invalid.")
        return value

    def advance(self, approval_id, status, *, conn=None):
        if status not in _PHASES:
            raise ValueError("Unknown approval journal state.")
        if conn is None:
            context = self._connection()
        else:
            context = nullcontext(conn)
        with context as active_conn:
            if conn is None:
                active_conn.execute("BEGIN IMMEDIATE")
            row = active_conn.execute(
                "SELECT project_id,commit_id,approver_id,status FROM cad_submission_approvals WHERE approval_id=?",
                (str(approval_id),),
            ).fetchone()
            if not row:
                raise ValueError("Approval journal entry was not found.")
            current = str(row["status"] or "PREPARING")
            if current in {"WITHDRAWN", "REJECTED"}:
                return current
            if _PHASES.get(current, -1) > _PHASES[status]:
                return current
            if current == status:
                return current
            active_conn.execute("""
                UPDATE cad_submission_approvals
                SET status=?,last_error=NULL,updated_at=datetime('now'),
                    completed_at=CASE WHEN ?='COMPLETED' THEN datetime('now') ELSE completed_at END
                WHERE approval_id=?
            """, (status, status, str(approval_id)))
            active_conn.execute("""
                INSERT INTO cad_submission_approval_events(
                    approval_id,project_id,commit_id,actor_user_id,
                    from_status,to_status
                ) VALUES(?,?,?,?,?,?)
            """, (str(approval_id), int(row["project_id"]), str(row["commit_id"]),
                  int(row["approver_id"]), current, status))
        return status

    def events(self, approval_id):
        with self._connection() as conn:
            rows = conn.execute("""
                SELECT * FROM cad_submission_approval_events
                WHERE approval_id=? ORDER BY id
            """, (str(approval_id),)).fetchall()
        return [dict(row) for row in rows]

    def record_error(self, approval_id, error):
        with self._connection() as conn:
            conn.execute("""
                UPDATE cad_submission_approvals
                SET last_error=?,updated_at=datetime('now')
                WHERE approval_id=?
            """, (str(error)[:2000], str(approval_id)))

