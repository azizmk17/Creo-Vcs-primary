from core.models.commit_model import Commit
from datetime import datetime
from config import DB_NAME
from core.repositories.permission_repository import PermissionRepository
import sqlite3
from contextlib import nullcontext

class CommitRepository:
    def __init__(self, db_name=DB_NAME):
        self.db_name = db_name
        self._ensure_schema()

    def get_conn(self):
        conn = sqlite3.connect(self.db_name)
        conn.row_factory = sqlite3.Row
        return conn

    def _ensure_schema(self):
        with self.get_conn() as conn:
            cur = conn.cursor()

            def has_column(table_name: str, column_name: str) -> bool:
                try:
                    cols = [r[1] for r in cur.execute(f"PRAGMA table_info({table_name})").fetchall()]
                    return column_name in cols
                except Exception:
                    return False

            def table_exists(table_name: str) -> bool:
                try:
                    return cur.execute(
                        "SELECT 1 FROM sqlite_master WHERE type='table' AND name=?",
                        (table_name,),
                    ).fetchone() is not None
                except Exception:
                    return False

            def repair_interrupted_nullable_rebuild() -> None:
                stale_tables = (
                    "commits_part_id_not_null_backup",
                    "commits_nullable_rebuild",
                )
                if not table_exists("commits"):
                    for table_name in stale_tables:
                        if table_exists(table_name):
                            cur.execute(f"ALTER TABLE {table_name} RENAME TO commits")
                            return
                if table_exists("commits_nullable_rebuild"):
                    cur.execute("DROP TABLE IF EXISTS commits_nullable_rebuild")

            def cleanup_stale_nullable_rebuild_tables() -> None:
                for table_name in (
                    "commits_part_id_not_null_backup",
                    "commits_nullable_rebuild",
                ):
                    if table_exists(table_name):
                        cur.execute(f"DROP TABLE IF EXISTS {table_name}")

            def repair_backup_commit_foreign_keys() -> None:
                stale_name = "commits_part_id_not_null_backup"
                rows = cur.execute(
                    """
                    SELECT name,sql FROM sqlite_master
                    WHERE type='table' AND sql LIKE ?
                    ORDER BY name
                    """,
                    (f"%{stale_name}%",),
                ).fetchall()
                for row in rows:
                    table_name = str(row["name"] if hasattr(row, "keys") else row[0])
                    create_sql = str(row["sql"] if hasattr(row, "keys") else row[1])
                    if table_name == "commits":
                        continue
                    temp_table = f"{table_name}_fk_rebuild"
                    cur.execute(f"DROP TABLE IF EXISTS {temp_table}")
                    repaired_sql = (
                        create_sql
                        .replace(f'"{stale_name}"', "commits")
                        .replace(stale_name, "commits")
                    )
                    repaired_sql = repaired_sql.replace(
                        f"CREATE TABLE {table_name}",
                        f"CREATE TABLE {temp_table}",
                        1,
                    ).replace(
                        f'CREATE TABLE "{table_name}"',
                        f'CREATE TABLE "{temp_table}"',
                        1,
                    )
                    cur.execute(repaired_sql)
                    columns = [
                        str(col[1])
                        for col in cur.execute(f"PRAGMA table_info({table_name})").fetchall()
                    ]
                    if columns:
                        column_csv = ", ".join(columns)
                        cur.execute(
                            f"INSERT INTO {temp_table} ({column_csv}) "
                            f"SELECT {column_csv} FROM {table_name}"
                        )
                    cur.execute(f"DROP TABLE {table_name}")
                    cur.execute(f"ALTER TABLE {temp_table} RENAME TO {table_name}")

            def make_commits_part_id_nullable() -> None:
                columns = cur.execute("PRAGMA table_info(commits)").fetchall()
                part_column = next((col for col in columns if col[1] == "part_id"), None)
                if part_column is None or not int(part_column[3] or 0):
                    return
                temp_table = "commits_nullable_rebuild"
                cur.execute(f"DROP TABLE IF EXISTS {temp_table}")
                column_defs = []
                column_names = []
                for col in columns:
                    name = str(col[1])
                    column_names.append(name)
                    col_type = str(col[2] or "TEXT")
                    if int(col[5] or 0):
                        if name == "id":
                            column_defs.append("id INTEGER PRIMARY KEY AUTOINCREMENT")
                        else:
                            column_defs.append(f"{name} {col_type} PRIMARY KEY")
                        continue
                    definition = f"{name} {col_type}"
                    if name != "part_id" and int(col[3] or 0):
                        definition += " NOT NULL"
                    default_value = col[4]
                    if default_value is not None:
                        definition += f" DEFAULT {default_value}"
                    column_defs.append(definition)
                cur.execute(f"CREATE TABLE {temp_table} ({', '.join(column_defs)})")
                column_csv = ", ".join(column_names)
                cur.execute(
                    f"INSERT INTO {temp_table} ({column_csv}) SELECT {column_csv} FROM commits"
                )
                cur.execute("DROP TABLE commits")
                cur.execute(f"ALTER TABLE {temp_table} RENAME TO commits")

            repair_interrupted_nullable_rebuild()
            repair_backup_commit_foreign_keys()
            cleanup_stale_nullable_rebuild_tables()

            try:
                if not has_column("commits", "step_compare_enabled"):
                    cur.execute("ALTER TABLE commits ADD COLUMN step_compare_enabled INTEGER DEFAULT 0")
                if not has_column("commits", "step_file_path"):
                    cur.execute("ALTER TABLE commits ADD COLUMN step_file_path TEXT")
                if not has_column("commits", "step_prev_file_path"):
                    cur.execute("ALTER TABLE commits ADD COLUMN step_prev_file_path TEXT")
                if not has_column("commits", "step_diff_path"):
                    cur.execute("ALTER TABLE commits ADD COLUMN step_diff_path TEXT")
                if not has_column("commits", "step_diff_summary"):
                    cur.execute("ALTER TABLE commits ADD COLUMN step_diff_summary TEXT")
                if not has_column("commits", "step_diff_status"):
                    cur.execute("ALTER TABLE commits ADD COLUMN step_diff_status TEXT")
                if not has_column("commits", "step_error"):
                    cur.execute("ALTER TABLE commits ADD COLUMN step_error TEXT")
                if not has_column("commits", "step_face_map_path"):
                    cur.execute("ALTER TABLE commits ADD COLUMN step_face_map_path TEXT")
                if not has_column("commits", "object_iteration_id"):
                    cur.execute("ALTER TABLE commits ADD COLUMN object_iteration_id INTEGER")
                if not has_column("commits", "cad_document_id"):
                    cur.execute("ALTER TABLE commits ADD COLUMN cad_document_id INTEGER")
                if not has_column("commits", "creo_file_version"):
                    cur.execute("ALTER TABLE commits ADD COLUMN creo_file_version INTEGER")
                cur.execute(
                    """
                    UPDATE commits
                    SET creo_file_version=CAST(substr(filename, length(base_file_name) + 2) AS INTEGER)
                    WHERE creo_file_version IS NULL
                      AND base_file_name IS NOT NULL
                      AND filename LIKE base_file_name || '.%'
                      AND substr(filename, length(base_file_name) + 2) GLOB '[0-9]*'
                    """
                )
            except Exception:
                pass

            try:
                make_commits_part_id_nullable()
            except Exception:
                pass

            try:
                cur.execute("CREATE INDEX IF NOT EXISTS idx_commits_step_part_project ON commits(part_id, project_id)")
                cur.execute("CREATE INDEX IF NOT EXISTS idx_commits_cad_document ON commits(cad_document_id, project_id)")
            except Exception:
                pass
            cur.execute("""
                CREATE TABLE IF NOT EXISTS cad_review_rounds (
                    project_id INTEGER NOT NULL,
                    commit_id TEXT NOT NULL,
                    review_id TEXT NOT NULL,
                    previous_commit_id TEXT,
                    round_number INTEGER NOT NULL DEFAULT 1,
                    validated_snapshot_sha256 TEXT,
                    PRIMARY KEY(project_id, commit_id),
                    UNIQUE(project_id, previous_commit_id)
                )
            """)
            cur.execute("""
                CREATE INDEX IF NOT EXISTS idx_cad_review_rounds_review
                ON cad_review_rounds(project_id, review_id, round_number)
            """)

            conn.commit()
    # -------------------------------
    # CREATE / INSERT
    # -------------------------------
    def insert(
        self,
        part_id,
        part_type,
        filename,
        filepath,
        base_file_name,
        designer,
        committer,
        message,
        signature,
        project_id,
        title,
        commit_id,
        step_compare_enabled=0,
        step_file_path=None,
        step_prev_file_path=None,
        step_diff_path=None,
        step_diff_summary=None,
        step_diff_status=None,
        step_error=None,
        step_face_map_path=None,
        object_iteration_id=None,
        cad_document_id=None,
        creo_file_version=None,
        nexus_branch_id=None,
    ) -> int:
        with self.get_conn() as conn:
            conn.execute("BEGIN IMMEDIATE")
            if conn.execute("""
                SELECT 1 FROM commits WHERE project_id=? AND commit_id=?
                  AND (status<>'Pending' OR designer<>?) LIMIT 1
            """, (int(project_id), str(commit_id), int(designer))).fetchone():
                raise ValueError("The submission left the Pending queue. Create a new revision for further changes.")
            cur = conn.cursor()
            cur.execute("""
                INSERT INTO commits (
                    part_id, type, filename, file_path, base_file_name, designer, message,
                    committed_by, status, committed_at, signature, project_id, title, commit_id,
                    step_compare_enabled, step_file_path, step_prev_file_path, step_diff_path,
                    step_diff_summary, step_diff_status, step_error, step_face_map_path,
                    object_iteration_id, cad_document_id, creo_file_version, nexus_branch_id
                )
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """, (
                part_id,
                part_type,
                filename,
                filepath,
                base_file_name,
                designer,
                message,
                committer,
                'Pending',
                datetime.now(),
                signature,
                project_id,
                title,
                commit_id,
                int(bool(step_compare_enabled)),
                step_file_path,
                step_prev_file_path,
                step_diff_path,
                step_diff_summary,
                step_diff_status,
                step_error,
                step_face_map_path,
                object_iteration_id,
                cad_document_id,
                creo_file_version,
                nexus_branch_id,
            ))
            return cur.lastrowid

    def find_approved_step_baseline(self, part_id, project_id, base_file_name,
                                    nexus_branch_id, exclude_commit_id):
        """Find the newest accessible approved STEP on the exact Nexus branch.

        NULL branch IDs identify Master. Cross-version fallback uses the CAD
        base name within the same project family, never a different branch.
        """
        from utils import safe_isfile

        with self.get_conn() as conn:
            columns = {r[1] for r in conn.execute("PRAGMA table_info(projects)")}
            project = conn.execute("SELECT * FROM projects WHERE id=?", (int(project_id),)).fetchone()
            if project is None:
                return None
            family = int(project["root_project_id"] or project_id) if "root_project_id" in columns else int(project_id)
            family_condition = "COALESCE(p.root_project_id, p.id) = ?" if "root_project_id" in columns else "p.id = ?"
            rows = conn.execute(f"""
                SELECT c.* FROM commits c JOIN projects p ON p.id = c.project_id
                WHERE {family_condition}
                  AND ((c.project_id = ? AND c.part_id = ?)
                       OR (c.project_id <> ? AND trim(COALESCE(c.base_file_name,'')) <> ''
                           AND lower(trim(c.base_file_name)) = lower(trim(?))))
                  AND lower(trim(COALESCE(c.status,''))) = 'approved'
                  AND COALESCE(NULLIF(trim(c.nexus_branch_id),''),'') = COALESCE(NULLIF(trim(?),''),'')
                  AND COALESCE(c.commit_id,'') <> ?
                  AND trim(COALESCE(c.step_file_path,'')) <> ''
                ORDER BY COALESCE(NULLIF(c.merged_at,''), c.committed_at) DESC, c.id DESC
            """, (family, int(project_id), int(part_id), int(project_id),
                  str(base_file_name or ''), nexus_branch_id, str(exclude_commit_id))).fetchall()
            for row in rows:
                if safe_isfile(row["step_file_path"]):
                    return self._row_to_commit(row)
        return None

    def get_latest_step_commit_for_part(self, part_id: int, project_id: int, exclude_commit_id: str | None = None):
        with self.get_conn() as conn:
            cur = conn.cursor()
            if exclude_commit_id:
                cur.execute(
                    """
                    SELECT *
                    FROM commits
                    WHERE part_id = ?
                      AND project_id = ?
                      AND step_file_path IS NOT NULL
                      AND TRIM(step_file_path) <> ''
                      AND commit_id <> ?
                    ORDER BY id DESC
                    LIMIT 1
                    """,
                    (int(part_id), int(project_id), str(exclude_commit_id)),
                )
            else:
                cur.execute(
                    """
                    SELECT *
                    FROM commits
                    WHERE part_id = ?
                      AND project_id = ?
                      AND step_file_path IS NOT NULL
                      AND TRIM(step_file_path) <> ''
                    ORDER BY id DESC
                    LIMIT 1
                    """,
                    (int(part_id), int(project_id)),
                )
            row = cur.fetchone()
            return self._row_to_commit(row) if row else None

    def get_latest_step_commit_for_base_name_family(
        self,
        base_file_name: str,
        project_id: int,
        exclude_commit_id: str | None = None,
        exclude_project_id: int | None = None,
    ):
        """Find the newest STEP commit for this CAD identity across project versions.

        Project versions have different BOM row IDs, so STEP baselines cannot be
        found by part_id alone.  The Creo base filename is copied with the part
        and remains the stable identity for this lookup within a project family.
        """
        with self.get_conn() as conn:
            cur = conn.cursor()

            try:
                cols = [r[1] for r in conn.execute("PRAGMA table_info(projects)").fetchall()]
            except Exception:
                cols = []

            params = []
            if "root_project_id" in cols:
                try:
                    row = conn.execute(
                        "SELECT root_project_id, id FROM projects WHERE id = ?",
                        (int(project_id),),
                    ).fetchone()
                    root_project_id = int(row[0]) if row and row[0] is not None else int(project_id)
                except Exception:
                    root_project_id = int(project_id)

                sql = """
                    SELECT c.*
                    FROM commits c
                    JOIN projects p ON p.id = c.project_id
                    WHERE p.root_project_id = ?
                      AND lower(trim(c.base_file_name)) = lower(trim(?))
                      AND c.step_file_path IS NOT NULL
                      AND TRIM(c.step_file_path) <> ''
                """
                params = [int(root_project_id), str(base_file_name)]
            else:
                sql = """
                    SELECT c.*
                    FROM commits c
                    WHERE c.project_id = ?
                      AND lower(trim(c.base_file_name)) = lower(trim(?))
                      AND c.step_file_path IS NOT NULL
                      AND TRIM(c.step_file_path) <> ''
                """
                params = [int(project_id), str(base_file_name)]

            if exclude_commit_id:
                sql += " AND c.commit_id <> ?"
                params.append(str(exclude_commit_id))
            if exclude_project_id is not None:
                sql += " AND c.project_id <> ?"
                params.append(int(exclude_project_id))

            sql += " ORDER BY c.committed_at DESC, c.id DESC LIMIT 1"
            cur.execute(sql, tuple(params))
            row = cur.fetchone()
            return self._row_to_commit(row) if row else None
        
    
    def get_by_status(self, status: str, project_id: int):
        with self.get_conn() as conn:
            cur = conn.cursor()
            cur.execute("""
                SELECT c.*, u.username 
                FROM commits c
                JOIN users u ON c.designer = u.id
                WHERE c.status = ? AND c.project_id=?
            """, (status,project_id,))
            rows = cur.fetchall()
            return [self._row_to_commit(r) for r in rows]

    def get_working_directory_commit_records(self, project_id: int):
        """Read exact Creo submission identities without joining on the user."""
        from contextlib import closing
        with closing(self.get_conn()) as conn:
            columns = {row[1] for row in conn.execute("PRAGMA table_info(commits)")}
            branch = "nexus_branch_id" if "nexus_branch_id" in columns else "NULL AS nexus_branch_id"
            rows = conn.execute(f"""
                SELECT filename, base_file_name, approved_version, status, commit_id, {branch}
                FROM commits WHERE project_id=?
                  AND lower(COALESCE(status,'')) NOT IN ('rejected','withdrawn','branched')
            """, (int(project_id),)).fetchall()
            return [dict(row) for row in rows]
    
    def get_pending_and_validated(self, project_id: int):
        with self.get_conn() as conn:
            cur = conn.cursor()
            queue_condition = self._review_queue_condition(conn)
            cur.execute(f"""
                SELECT c.*, u.username 
                FROM commits c
                JOIN users u ON c.designer = u.id
                WHERE ({queue_condition}) AND c.project_id=?
            """, (project_id,))
            rows = cur.fetchall()
            return [self._row_to_commit(r) for r in rows]

    def get_pending_and_validated_for_family(self, project_id: int):
        """Return routing queue submissions across all versions in the same project family.

        If the projects table doesn't support root_project_id, falls back to the single project.
        """
        with self.get_conn() as conn:
            try:
                cols = [r[1] for r in conn.execute("PRAGMA table_info(projects)").fetchall()]
            except Exception:
                cols = []
            if "root_project_id" not in cols:
                return self.get_pending_and_validated(int(project_id))

            try:
                cur = conn.cursor()
                cur.execute("SELECT root_project_id FROM projects WHERE id = ?", (int(project_id),))
                row = cur.fetchone()
                root_project_id = int(row[0]) if row and row[0] is not None else int(project_id)
            except Exception:
                root_project_id = int(project_id)

            cur = conn.cursor()
            queue_condition = self._review_queue_condition(conn)
            cur.execute(
                f"""
                SELECT c.*, u.username
                FROM commits c
                JOIN users u ON c.designer = u.id
                JOIN projects p ON p.id = c.project_id
                WHERE p.root_project_id = ?
                  AND ({queue_condition})
                ORDER BY c.committed_at DESC
                """,
                (int(root_project_id),),
            )
            rows = cur.fetchall()
            return [self._row_to_commit(r) for r in rows]

    @staticmethod
    def _review_queue_condition(conn):
        active = "c.status IN ('Pending', 'Validated', 'Changes Requested')"
        if conn.execute("""
            SELECT 1 FROM sqlite_master WHERE type='table' AND name='cad_submission_approvals'
        """).fetchone():
            active += """ OR (c.status='Approved' AND EXISTS (
                SELECT 1 FROM cad_submission_approvals a
                WHERE a.project_id=c.project_id AND a.commit_id=c.commit_id
                  AND a.rowid=(SELECT MAX(latest.rowid) FROM cad_submission_approvals latest
                               WHERE latest.project_id=c.project_id AND latest.commit_id=c.commit_id)
                  AND a.status NOT IN ('COMPLETED','REJECTED','WITHDRAWN')
            )"""
            if conn.execute("""
                SELECT 1 FROM sqlite_master WHERE type='table' AND name='cad_submission_lifecycle_events'
            """).fetchone():
                active += """ AND NOT EXISTS (
                SELECT 1 FROM cad_submission_lifecycle_events e
                WHERE e.project_id=c.project_id AND e.commit_id=c.commit_id AND e.to_status='Queue Dismissed'
                )"""
            active += ")"
        return active

    def approval_needs_retry(self, project_id, commit_id):
        with self.get_conn() as conn:
            row = conn.execute("""
                SELECT status FROM cad_submission_approvals WHERE project_id=? AND commit_id=?
                ORDER BY rowid DESC LIMIT 1
            """, (int(project_id), str(commit_id))).fetchone()
            return bool(row and row[0] not in {"COMPLETED", "REJECTED", "WITHDRAWN"})
        
    def get_pending_commit_by_base_filename(self, base_file_name: str, project_id: int) -> Commit:
        with self.get_conn() as conn:
            cur = conn.cursor()
            cur.execute(
                "SELECT * FROM commits WHERE lower(base_file_name)=lower(?) AND status='Pending' AND project_id=?",
                (base_file_name, project_id),
            )
            row = cur.fetchone()
            if row:
                return self._row_to_commit(row)
            return None

    def get_pending_rows_by_base_filename(
        self, base_file_name: str, project_id: int
    ) -> list[dict]:
        """Return every Item-history row for one file in a pending commit."""
        with self.get_conn() as conn:
            rows = conn.execute(
                """
                SELECT c.*, u.username AS designer_name
                FROM commits c
                LEFT JOIN users u ON u.id=c.designer
                WHERE lower(c.base_file_name)=lower(?)
                  AND c.status='Pending' AND c.project_id=?
                ORDER BY c.id
                """,
                (str(base_file_name), int(project_id)),
            ).fetchall()
            return [dict(row) for row in rows]

    def delete_replaced_pending_rows(
        self,
        replacements: dict,
        project_id: int,
        *,
        exclude_row_ids=None,
        connection=None,
    ) -> list[dict]:
        """Delete replaced pending rows while preserving newly inserted rows."""
        excluded = {
            int(value) for value in (exclude_row_ids or []) if value is not None
        }
        with (self.get_conn() if connection is None else nullcontext(connection)) as conn:
            if connection is None:
                conn.execute("BEGIN IMMEDIATE")
            removed = []
            for filename, expected in replacements.items():
                rows = conn.execute("""
                    SELECT c.*, u.username AS designer_name
                    FROM commits c LEFT JOIN users u ON u.id=c.designer
                    WHERE lower(c.base_file_name)=lower(?) AND c.status='Pending' AND c.project_id=?
                    ORDER BY c.id
                """, (filename, int(project_id))).fetchall()
                previous = [dict(row) for row in rows if int(row["id"]) not in excluded]
                if {int(row["id"]) for row in previous} != expected:
                    raise ValueError(f"The pending copy of {filename} changed. Review the check-in again.")
                removed.extend(previous)
            if removed:
                placeholders = ",".join("?" for _ in removed)
                removed_ids = tuple(int(row["id"]) for row in removed)
                # Traceability rows reference the physical commit row. Remove
                # children first so the next foreign-key-enabled repository
                # transaction does not encounter orphaned links.
                for sql in (
                    f"DELETE FROM commit_step_diffs WHERE commit_id IN ({placeholders})",
                    f"DELETE FROM commit_file_links WHERE commit_row_id IN ({placeholders})",
                ):
                    try:
                        conn.execute(sql, removed_ids)
                    except sqlite3.OperationalError:
                        pass
                conn.execute(
                    f"DELETE FROM commits WHERE id IN ({placeholders})",
                    removed_ids,
                )
                for commit_id in sorted({str(row["commit_id"]) for row in removed}):
                    still_used = conn.execute(
                        "SELECT 1 FROM commits WHERE commit_id=? AND project_id=? LIMIT 1",
                        (commit_id, int(project_id)),
                    ).fetchone()
                    if still_used:
                        continue
                    try:
                        conn.execute(
                            "DELETE FROM issue_commit_links WHERE commit_id=?",
                            (commit_id,),
                        )
                    except Exception:
                        pass
                    try:
                        conn.execute(
                            """
                            DELETE FROM commit_file_links
                            WHERE commit_group_id IN (
                                SELECT id FROM commit_groups
                                WHERE commit_id=? AND project_id=?
                            )
                            """,
                            (commit_id, int(project_id)),
                        )
                        conn.execute(
                            "DELETE FROM commit_groups WHERE commit_id=? AND project_id=?",
                            (commit_id, int(project_id)),
                        )
                    except Exception:
                        pass
                if connection is None:
                    conn.commit()
            return removed

    def hard_delete_rows(self, row_ids) -> int:
        normalized = sorted({int(value) for value in (row_ids or []) if value is not None})
        if not normalized:
            return 0
        with self.get_conn() as conn:
            placeholders = ",".join("?" for _ in normalized)
            params = tuple(normalized)
            for sql in (
                f"DELETE FROM commit_step_diffs WHERE commit_id IN ({placeholders})",
                f"DELETE FROM commit_file_links WHERE commit_row_id IN ({placeholders})",
            ):
                try:
                    conn.execute(sql, params)
                except sqlite3.OperationalError:
                    pass
            cur = conn.execute(
                f"DELETE FROM commits WHERE id IN ({placeholders})",
                params,
            )
            conn.commit()
            return int(cur.rowcount or 0)
    
    def is_duplicate_commit(self, base_file_name: str, project_id: int) -> bool:
        with self.get_conn() as conn:
            cur = conn.cursor()
            cur.execute(
                "SELECT COUNT(*) FROM commits WHERE lower(base_file_name)=lower(?) AND status='Pending' AND project_id=?",
                (base_file_name, project_id),
            )
            count = cur.fetchone()[0]
            return count > 0
        
    def get_all_commits(self, project_id: int):
        with self.get_conn() as conn:
            cur = conn.cursor()
            cur.execute("SELECT * FROM commits WHERE project_id=? ORDER BY committed_at DESC", (project_id,))
            rows = cur.fetchall()
            return [self._row_to_commit(r) for r in rows]

    def get_all_commits_for_root(self, root_project_id: int):
        """Return commits across all projects in a version family (by projects.root_project_id).

        Falls back to direct project_id filtering if the projects table does not support root_project_id.
        """
        with self.get_conn() as conn:
            # Detect support
            try:
                cols = [r[1] for r in conn.execute("PRAGMA table_info(projects)").fetchall()]
            except Exception:
                cols = []
            if "root_project_id" not in cols:
                return self.get_all_commits(int(root_project_id))

            cur = conn.cursor()
            cur.execute(
                """
                SELECT c.*
                FROM commits c
                JOIN projects p ON p.id = c.project_id
                WHERE p.root_project_id = ?
                ORDER BY c.committed_at DESC
                """,
                (int(root_project_id),),
            )
            rows = cur.fetchall()
            return [self._row_to_commit(r) for r in rows]

    def get_commit_history_page(
        self, project_id: int, *, limit: int = 20, offset: int = 0,
        search: str = "", status: str = "all", include_summary: bool = False,
        root_family: bool = False,
    ) -> dict:
        """Fetch a bounded commit-history page and optional aggregate counts."""
        project_id = int(project_id)
        limit = min(100, max(1, int(limit)))
        offset = max(0, int(offset))
        search = str(search or "").strip().lower()
        status = str(status or "all").strip().lower()

        with self.get_conn() as conn:
            has_root_column = False
            if root_family:
                try:
                    has_root_column = any(
                        str(row[1]) == "root_project_id"
                        for row in conn.execute("PRAGMA table_info(projects)").fetchall()
                    )
                except Exception:
                    has_root_column = False

            from_sql = "FROM commits c"
            base_where = []
            base_params = []
            if root_family and has_root_column:
                from_sql += " JOIN projects p ON p.id=c.project_id"
                base_where.append("p.root_project_id=?")
                base_params.append(project_id)
            else:
                base_where.append("c.project_id=?")
                base_params.append(project_id)

            page_from = (
                from_sql
                + " LEFT JOIN users designer ON designer.id=c.designer"
                + " LEFT JOIN users checker ON checker.id=c.checked_by"
            )
            where = list(base_where)
            params = list(base_params)
            if status and status != "all":
                where.append("lower(COALESCE(c.status,''))=?")
                params.append(status)
            if search:
                escaped = search.replace("!", "!!").replace("%", "!%").replace("_", "!_")
                pattern = f"%{escaped}%"
                search_columns = (
                    "c.status", "c.filename", "c.committed_at", "designer.username",
                    "checker.username", "c.message", "c.commit_id", "c.title",
                )
                where.append(
                    "(" + " OR ".join(
                        f"lower(COALESCE({column},'')) LIKE ? ESCAPE '!'"
                        for column in search_columns
                    ) + ")"
                )
                params.extend([pattern] * len(search_columns))
            where_sql = " AND ".join(where)

            total = int(conn.execute(
                f"SELECT COUNT(*) {page_from} WHERE {where_sql}", tuple(params)
            ).fetchone()[0] or 0)
            rows = conn.execute(
                f"""SELECT c.*, designer.username AS designer_username,
                           checker.username AS checker_username
                    {page_from}
                    WHERE {where_sql}
                    ORDER BY c.committed_at DESC, c.id DESC
                    LIMIT ? OFFSET ?""",
                (*params, limit, offset),
            ).fetchall()

            summary = None
            if include_summary:
                grouped = conn.execute(
                    f"""SELECT lower(COALESCE(c.status,'')) AS status, COUNT(*) AS count,
                               SUM(CASE WHEN trim(COALESCE(c.step_diff_status,''))<>'' THEN 1 ELSE 0 END) AS step_count
                        {from_sql}
                        WHERE {' AND '.join(base_where)}
                        GROUP BY lower(COALESCE(c.status,''))""",
                    tuple(base_params),
                ).fetchall()
                summary = {"total": 0, "pending": 0, "validated": 0, "step": 0}
                for row in grouped:
                    count = int(row["count"] or 0)
                    summary["total"] += count
                    if str(row["status"] or "") == "pending":
                        summary["pending"] += count
                    if str(row["status"] or "") == "validated":
                        summary["validated"] += count
                    summary["step"] += int(row["step_count"] or 0)

        return {
            "rows": [dict(row) for row in rows],
            "total": total,
            "summary": summary,
        }

    def get_rows_by_commit_id(self, commit_id: str, project_id: int | None = None) -> list[dict]:
        """Return all file rows for a logical commit id with manager-facing joins."""
        with self.get_conn() as conn:
            params = [str(commit_id)]
            project_clause = ""
            if project_id is not None:
                project_clause = " AND c.project_id = ?"
                params.append(int(project_id))
            rows = conn.execute(
                f"""
                SELECT
                    c.*,
                    designer.username AS designer_name,
                    committer.username AS committed_by_name,
                    checker.username AS checked_by_name,
                    merger.username AS merged_by_name,
                    b.name AS part_name,
                    b.aes_number,
                    b.part_number,
                    b.drawing_number,
                    b.revision AS part_revision,
                    b.lifecycle_state AS part_lifecycle_state,
                    p.name AS project_name,
                    p.version_label AS project_version_label,
                    p.root_project_id
                FROM commits c
                LEFT JOIN users designer ON designer.id=c.designer
                LEFT JOIN users committer ON committer.id=c.committed_by
                LEFT JOIN users checker ON checker.id=c.checked_by
                LEFT JOIN users merger ON merger.id=c.merged_by
                LEFT JOIN bom b ON b.id=c.part_id
                LEFT JOIN projects p ON p.id=c.project_id
                WHERE c.commit_id = ? {project_clause}
                ORDER BY c.id
                """,
                tuple(params),
            ).fetchall()
            return [dict(r) for r in rows]
    
    #retur true if the filename exists in the commit table
    def is_filename_exist(self, filename, project_id):
        with self.get_conn() as conn:
            cur = conn.cursor()
            cur.execute("SELECT COUNT(*) FROM commits WHERE filename=? AND status='Approved' AND project_id=?", (filename,project_id,))
            count = cur.fetchone()[0]
            return count > 0

    
    def get_commit_by_id(self, id: int, project_id: int) -> Commit:
        with self.get_conn() as conn:
            cur = conn.cursor()
            cur.execute("SELECT * FROM commits WHERE id=? AND project_id=?", (id,project_id,))
            row = cur.fetchone()
            if row:
                return self._row_to_commit(row)
            return None
    
    def get_commit_by_commitid(self, id: int, project_id: int) -> Commit:
        with self.get_conn() as conn:
            cur = conn.cursor()
            cur.execute("SELECT * FROM commits WHERE id=? AND project_id=?", (id,project_id,))
            row = cur.fetchone()
            if row:
                return self._row_to_commit(row)
            return None

    def _row_to_commit(self, row: sqlite3.Row) -> Commit:
        """Convert a sqlite3.Row into a Commit dataclass, filtering unexpected columns.

        This avoids passing database-specific column names that don't match the
        Commit constructor.
        """
        if row is None:
            return None
        data = dict(row)
        # Fields expected by Commit dataclass
        keys = [
            'id',
            'commit_id',
            'title',
            'project_id',
            'part_id',
            'type',
            'filename',
            'file_path',
            'base_file_name',
            'designer',
            'message',
            'committed_by',
            'checked_by',
            'status',
            'approved_version',
            'last_snapshot',
            'committed_at',
            'merged_at',
            'signature',
            'username',
            'step_compare_enabled',
            'step_file_path',
            'step_prev_file_path',
            'step_diff_path',
            'step_diff_summary',
            'step_diff_status',
            'step_error',
            'step_face_map_path',
            'object_iteration_id',
            'cad_document_id',
            'creo_file_version',
        ]
        filtered = {k: data.get(k) for k in keys}
        return Commit(**filtered)
    
    def delete(self, commit_id: int, project_id: int):
        """Mark a commit group as reverted. Kept for legacy callers."""
        with self.get_conn() as conn:
            cur = conn.cursor()
            cur.execute(
                "UPDATE commits SET status = 'Reverted' WHERE commit_id = ? AND project_id = ?",
                (commit_id, project_id)
            )
            conn.commit()
            return cur.rowcount > 0

    def hard_delete_by_commit_id(self, commit_id: str, project_id: int):
        with self.get_conn() as conn:
            cur = conn.cursor()
            for sql, params in (
                ("DELETE FROM issue_commit_links WHERE commit_id = ?", (str(commit_id),)),
                ("DELETE FROM commit_step_diffs WHERE commit_id IN (SELECT id FROM commits WHERE commit_id = ? AND project_id = ?)", (str(commit_id), int(project_id))),
                ("DELETE FROM commit_file_links WHERE commit_group_id IN (SELECT id FROM commit_groups WHERE commit_id = ? AND project_id = ?)", (str(commit_id), int(project_id))),
                ("DELETE FROM commit_groups WHERE commit_id = ? AND project_id = ?", (str(commit_id), int(project_id))),
            ):
                try:
                    cur.execute(sql, params)
                except Exception:
                    pass
            cur.execute(
                "DELETE FROM commits WHERE commit_id = ? AND project_id = ?",
                (str(commit_id), int(project_id)),
            )
            conn.commit()
            return cur.rowcount


    def update_snapshot(self, filename, last_snapshot_id, project_id):
        with self.get_conn() as conn:
            cur = conn.cursor()
            cur.execute("""
                UPDATE commits
                SET last_snapshot=?
                WHERE filename=? AND project_id = ?
            """, (
                last_snapshot_id, filename, project_id,
            ))

    def is_validated_master_commit(self, commit_id, project_id):
        from contextlib import closing
        with closing(self.get_conn()) as conn:
            rows = conn.execute("SELECT status FROM commits WHERE commit_id=? AND project_id=?",
                                (str(commit_id), int(project_id))).fetchall()
            return bool(rows) and all(str(row["status"] or "").casefold() in {"approved", "validated"}
                                      for row in rows)

    def mark_integrated_under_development(self, commit_id, project_id, actor_user_id, expected_row_ids, published_files=None, *, connection=None):
        """Remove a whole published group from review without granting validation."""
        with (self.get_conn() if connection is None else nullcontext(connection)) as conn:
            if connection is None:
                conn.execute("BEGIN IMMEDIATE")
            rows = conn.execute(
                "SELECT id,status FROM commits WHERE commit_id=? AND project_id=? ORDER BY id",
                (str(commit_id), int(project_id)),
            ).fetchall()
            if (not rows or {int(row["id"]) for row in rows} != {int(value) for value in expected_row_ids}
                    or any(str(row["status"]).casefold() != "pending" for row in rows)):
                raise ValueError("The Pending submission changed during publication; refresh and retry.")
            conn.execute(
                "UPDATE commits SET status='Integrated' WHERE commit_id=? AND project_id=?",
                (str(commit_id), int(project_id)),
            )
            for item in published_files or []:
                filename = item["published_filename"]
                field = "drawing" if ".drw." in filename.lower() else "filename"
                for part_id in item.get("part_ids") or []:
                    if part_id is not None:
                        conn.execute(f"UPDATE bom SET {field}=? WHERE id=? AND project_id=?",
                                     (filename, int(part_id), int(project_id)))
                if item.get("cad_document_id"):
                    conn.execute("UPDATE cad_documents SET latest_creo_file_name=?,latest_creo_file_version=? "
                                 "WHERE id=? AND project_id=?",
                                 (filename, int(filename.rsplit('.', 1)[-1]) if filename.rsplit('.', 1)[-1].isdigit() else 0,
                                  item["cad_document_id"], int(project_id)))
            conn.execute("""
                INSERT INTO cad_submission_lifecycle_events(
                    project_id,commit_id,actor_user_id,from_status,to_status,reason
                ) VALUES(?,?,?,'Pending','Integrated',?)
            """, (int(project_id), str(commit_id), int(actor_user_id),
                  "Pushed to master without validation; Under development"))
        return True

    def validate(self, commit_id, checker, project_id, *, snapshot_sha256=None, expected_row_ids=None):
        with self.get_conn() as conn:
            conn.execute("BEGIN IMMEDIATE")
            columns = "id,status,designer,nexus_branch_id" if snapshot_sha256 is not None else "status"
            rows = conn.execute(f"""
                SELECT {columns} FROM commits WHERE commit_id=? AND project_id=?
            """, (str(commit_id), int(project_id))).fetchall()
            if not rows:
                return False
            statuses = {str(row["status"] or "").strip() for row in rows}
            if statuses not in ({"Pending"}, {"Integrated"}):
                raise ValueError("Only a complete Pending submission or an Integrated submission can be validated.")
            from_status = next(iter(statuses))
            if from_status == "Pending" and snapshot_sha256 is not None:
                if expected_row_ids != {int(row["id"]) for row in rows}:
                    raise ValueError("The submission files changed during review. Reopen the review.")
                if (any(row["designer"] == int(checker) and not row["nexus_branch_id"] for row in rows)
                        and not PermissionRepository(self.db_name).user_has_permission(checker, "merge", project_id)):
                    raise PermissionError("A different reviewer must validate a Master submission.")
                latest = conn.execute("""
                    SELECT manifest_sha256 FROM cad_commit_snapshots
                    WHERE project_id=? AND commit_id=? ORDER BY generation DESC LIMIT 1
                """, (int(project_id), str(commit_id))).fetchone()
                if not latest or latest["manifest_sha256"] != snapshot_sha256:
                    raise ValueError("The submission snapshot changed during review. Reopen the review.")
                missing = self._missing_review_files(conn, project_id, commit_id)
                if missing:
                    raise ValueError("Include the remaining files from the returned review: " + ", ".join(missing))
                conn.execute("""
                    INSERT INTO cad_review_rounds(project_id,commit_id,review_id,validated_snapshot_sha256)
                    VALUES(?,?,?,?)
                    ON CONFLICT(project_id,commit_id) DO UPDATE SET validated_snapshot_sha256=excluded.validated_snapshot_sha256
                """, (int(project_id), str(commit_id), str(commit_id), snapshot_sha256))
            cur = conn.execute("""
                UPDATE commits SET status='Validated',checked_by=?
                WHERE commit_id=? AND project_id=? AND status=?
            """, (int(checker), str(commit_id), int(project_id), from_status))
            if cur.rowcount != len(rows):
                raise ValueError("The submission changed while validation was being processed; refresh and retry.")
            return True

    @staticmethod
    def _missing_review_files(conn, project_id, commit_id):
        return [str(row[0]) for row in conn.execute("""
            SELECT DISTINCT lower(COALESCE(NULLIF(old.base_file_name,''), old.filename))
            FROM cad_review_rounds r JOIN commits old
              ON old.project_id=r.project_id AND old.commit_id=r.previous_commit_id
            WHERE r.project_id=? AND r.commit_id=? AND NOT EXISTS (
                SELECT 1 FROM commits new WHERE new.project_id=r.project_id AND new.commit_id=r.commit_id
                  AND (new.cad_document_id=old.cad_document_id
                       OR ((new.cad_document_id IS NULL OR old.cad_document_id IS NULL)
                           AND lower(COALESCE(NULLIF(new.base_file_name,''),new.filename))=
                               lower(COALESCE(NULLIF(old.base_file_name,''),old.filename))))
            )
            ORDER BY 1
        """, (int(project_id), str(commit_id))).fetchall()]

    def review_rework_for_files(self, project_id, designer_id, base_names=(), cad_document_ids=()):
        cad_ids = {int(value) for value in cad_document_ids}
        if not base_names and not cad_ids:
            return None
        with self.get_conn() as conn:
            names = {str(name).casefold() for name in base_names}
            rows = conn.execute("""
                SELECT DISTINCT c.commit_id, c.cad_document_id, lower(c.base_file_name) AS base_name,
                       c.status, r.commit_id AS correction_id,
                       (SELECT MIN(new.status) FROM commits new
                        WHERE new.project_id=r.project_id AND new.commit_id=r.commit_id) AS correction_status
                FROM commits c LEFT JOIN cad_review_rounds r
                  ON r.project_id=c.project_id AND r.previous_commit_id=c.commit_id
                WHERE c.project_id=? AND c.designer=?
                  AND c.status IN ('Changes Requested','Superseded')
            """, (int(project_id), int(designer_id))).fetchall()
        candidates = {
            row["commit_id"]: dict(row) for row in rows
            if (row["base_name"] in names or row["cad_document_id"] in cad_ids) and (
                row["status"] == "Changes Requested"
                or row["correction_status"] in {"Pending", "Validated"}
            )
        }
        # In a later return the latest correction supersedes its own predecessor.
        for row in list(candidates.values()):
            if row["correction_id"] in candidates:
                candidates.pop(row["commit_id"], None)
        if len(candidates) > 1:
            raise ValueError("The selected files belong to different returned reviews. Submit each review separately.")
        return next(iter(candidates.values()), None)

    def return_submission_to_development(self, project_id, commit_id, reviewer, reason, expected_snapshot=None):
        reason = str(reason or "").strip()
        if not reason:
            raise ValueError("Enter a comment explaining what the designer should fix.")
        key = (int(project_id), str(commit_id))
        with self.get_conn() as conn:
            conn.execute("BEGIN IMMEDIATE")
            rows = conn.execute("""
                SELECT status,designer,nexus_branch_id FROM commits WHERE project_id=? AND commit_id=?
            """, key).fetchall()
            statuses = {row["status"] for row in rows}
            if statuses not in ({"Pending"}, {"Validated"}) or any(row["nexus_branch_id"] for row in rows):
                raise ValueError("Only a complete Master submission in review can be returned.")
            if any(row["designer"] == int(reviewer) for row in rows):
                raise PermissionError("Only a reviewer can return this submission to the designer.")
            if expected_snapshot is not None:
                latest = conn.execute("""
                    SELECT manifest_sha256 FROM cad_commit_snapshots
                    WHERE project_id=? AND commit_id=? ORDER BY generation DESC LIMIT 1
                """, key).fetchone()
                if not latest or latest[0] != expected_snapshot:
                    raise ValueError("The submission changed. Reopen the review before returning it.")
            if self._missing_review_files(conn, project_id, commit_id):
                raise ValueError("The designer is still assembling this correction. It can be returned after all its files are submitted.")
            if conn.execute("""
                SELECT 1 FROM cad_submission_approvals WHERE project_id=? AND commit_id=?
                  AND status NOT IN ('REJECTED','WITHDRAWN')
            """, key).fetchone():
                raise ValueError("Master approval has already started. Resume that approval before changing this submission.")
            status = next(iter(statuses))
            conn.execute("""
                INSERT OR IGNORE INTO cad_review_rounds(project_id,commit_id,review_id) VALUES(?,?,?)
            """, (*key, str(commit_id)))
            conn.execute("""
                UPDATE commits SET status='Changes Requested',checked_by=NULL WHERE project_id=? AND commit_id=?
            """, key)
            conn.execute("""
                UPDATE cad_review_rounds SET validated_snapshot_sha256=NULL WHERE project_id=? AND commit_id=?
            """, key)
            conn.execute("""
                INSERT INTO cad_submission_lifecycle_events
                    (project_id,commit_id,actor_user_id,from_status,to_status,reason)
                VALUES(?,?,?,?,'Changes Requested',?)
            """, (*key, int(reviewer), status, reason[:2000]))
        return {"project_id": key[0], "commit_id": key[1], "designer_id": rows[0]["designer"],
                "from_status": status, "status": "Changes Requested", "reason": reason[:2000]}

    def link_review_resubmission(self, project_id, previous_id, commit_id, designer_id, actor_id):
        with self.get_conn() as conn:
            conn.execute("BEGIN IMMEDIATE")
            previous = conn.execute("""
                SELECT review_id,round_number FROM cad_review_rounds
                WHERE project_id=? AND commit_id=?
            """, (int(project_id), str(previous_id))).fetchone()
            for logical_id, expected in ((previous_id, "Changes Requested"), (commit_id, "Pending")):
                rows = conn.execute("""
                    SELECT status,designer,nexus_branch_id FROM commits WHERE project_id=? AND commit_id=?
                """, (int(project_id), str(logical_id))).fetchall()
                if not rows or any(
                    row["status"] != expected or row["designer"] != int(designer_id) or row["nexus_branch_id"]
                    for row in rows
                ):
                    raise ValueError("The returned review changed or the correction is routed to a branch. Refresh and retry.")
            if not previous:
                raise ValueError("The returned review was not found.")
            conn.execute("""
                INSERT INTO cad_review_rounds(project_id,commit_id,review_id,previous_commit_id,round_number)
                VALUES(?,?,?,?,?)
            """, (int(project_id), str(commit_id), previous["review_id"], str(previous_id), previous["round_number"] + 1))
            conn.execute("""
                UPDATE commits SET status='Superseded' WHERE project_id=? AND commit_id=?
            """, (int(project_id), str(previous_id)))
            if conn.execute("""
                SELECT 1 FROM sqlite_master WHERE type='table' AND name='issue_commit_links'
            """).fetchone():
                conn.execute("""
                    INSERT OR IGNORE INTO issue_commit_links
                        (issue_id, commit_id, resolution_comment, linked_by, relation_type)
                    SELECT l.issue_id, ?, l.resolution_comment, ?, l.relation_type
                    FROM issue_commit_links l JOIN issues i ON i.id=l.issue_id
                    WHERE l.commit_id=? AND i.project_id=? AND COALESCE(i.archived,0)=0
                """, (str(commit_id), int(actor_id), str(previous_id), int(project_id)))
            conn.execute("""
                INSERT INTO cad_submission_lifecycle_events
                    (project_id,commit_id,actor_user_id,from_status,to_status,reason)
                VALUES(?,?,?,'Changes Requested','Superseded',?)
            """, (int(project_id), str(previous_id), int(actor_id), f"Resubmitted as {commit_id}"))

    def has_review_predecessor(self, project_id, commit_ids):
        ids = {str(value) for value in commit_ids if value}
        if not ids:
            return False
        with self.get_conn() as conn:
            return any(row[0] in ids for row in conn.execute("""
                SELECT commit_id FROM cad_review_rounds WHERE project_id=? AND previous_commit_id IS NOT NULL
            """, (int(project_id),)))

    def get_review_rounds(self, project_id, commit_id):
        with self.get_conn() as conn:
            rows = conn.execute("""
                SELECT r.commit_id,r.review_id,r.round_number,r.previous_commit_id,
                       (SELECT c.status FROM commits c WHERE c.project_id=r.project_id
                        AND c.commit_id=r.commit_id LIMIT 1) AS status,
                       (SELECT reason FROM cad_submission_lifecycle_events e
                        WHERE e.project_id=r.project_id AND e.commit_id=r.commit_id
                          AND e.to_status='Changes Requested' ORDER BY e.id DESC LIMIT 1) AS reviewer_comment
                FROM cad_review_rounds r
                WHERE r.project_id=? AND r.review_id=(
                    SELECT review_id FROM cad_review_rounds WHERE project_id=? AND commit_id=?
                )
                ORDER BY r.round_number
            """, (int(project_id), int(project_id), str(commit_id))).fetchall()
            return [dict(row) for row in rows], self._missing_review_files(conn, project_id, commit_id)

    def withdraw_cad_submission(self, commit_id, project_id, actor_user_id, reason=""):
        """Withdraw a submitter-owned Pending/Validated group without deleting its files."""
        return self._close_cad_submission(commit_id, project_id, actor_user_id, reason, "Withdrawn")

    def revert_cad_submission(self, commit_id, project_id, actor_user_id, reason=""):
        """End review of an unpublished submission as Master or Admin."""
        if not PermissionRepository(self.db_name).user_has_permission(actor_user_id, "merge", project_id):
            raise PermissionError("Only Master or Admin can revert a project submission.")
        return self._close_cad_submission(commit_id, project_id, actor_user_id, reason, "Reverted")

    def _close_cad_submission(self, commit_id, project_id, actor_user_id, reason, status):
        logical_id = str(commit_id or "").strip()
        project_id = int(project_id)
        actor_user_id = int(actor_user_id)
        if not logical_id:
            raise ValueError("Submission ID is required.")

        with self.get_conn() as conn:
            conn.execute("BEGIN IMMEDIATE")
            rows = conn.execute("""
                SELECT id,designer,status FROM commits
                WHERE commit_id=? AND project_id=? ORDER BY id
            """, (logical_id, project_id)).fetchall()
            if not rows:
                raise ValueError("The CAD submission was not found in this project.")
            if status == "Withdrawn" and any(int(row["designer"] or 0) != actor_user_id for row in rows):
                raise PermissionError("Only the original submitter can withdraw this CAD submission.")
            statuses = {str(row["status"] or "").strip() for row in rows}
            if len(statuses) != 1 or next(iter(statuses)).casefold() not in {"pending", "validated"}:
                raise ValueError("Only a Pending or Validated submission can be closed before approval.")
            from_status = next(iter(statuses))

            journal = conn.execute("""
                SELECT approval_id,status FROM cad_submission_approvals
                WHERE project_id=? AND commit_id=? ORDER BY rowid DESC LIMIT 1
            """, (project_id, logical_id)).fetchone()
            if journal and str(journal["status"] or "").upper() not in {"REJECTED", "WITHDRAWN"}:
                raise ValueError("Master approval has already started. Resume the push before closing this submission.")

            cur = conn.execute("""
                UPDATE commits SET status=?
                WHERE commit_id=? AND project_id=? AND status=?
            """, (status, logical_id, project_id, from_status))
            if cur.rowcount != len(rows):
                raise ValueError("The submission changed while withdrawal was being processed; refresh and retry.")

            conn.execute("""
                INSERT INTO cad_submission_lifecycle_events(
                    project_id,commit_id,actor_user_id,from_status,to_status,reason
                ) VALUES(?,?,?,?,?,?)
            """, (project_id, logical_id, actor_user_id, from_status, status, str(reason or "")[:2000]))

            if journal:
                conn.execute("""
                    UPDATE cad_submission_approvals
                    SET status='WITHDRAWN',updated_at=datetime('now'),last_error=NULL
                    WHERE approval_id=? AND status!='COMPLETED'
                """, (str(journal["approval_id"]),))
                conn.execute("""
                    INSERT OR IGNORE INTO cad_submission_approval_events(
                        approval_id,project_id,commit_id,actor_user_id,
                        from_status,to_status
                    ) VALUES(?,?,?,?,?,'WITHDRAWN')
                """, (str(journal["approval_id"]), project_id, logical_id,
                      actor_user_id, str(journal["status"] or "PREPARING")))

        return {"commit_id": logical_id, "project_id": project_id,
                "from_status": from_status, "status": status,
                "row_count": len(rows)}

    def dismiss_approved_queue_entry(self, commit_id, project_id, actor_user_id):
        if not PermissionRepository(self.db_name).user_has_permission(actor_user_id, "merge", project_id):
            raise PermissionError("Only Master or Admin can remove an approved entry from the Routing Queue.")
        with self.get_conn() as conn:
            conn.execute("BEGIN IMMEDIATE")
            identity = (int(project_id), str(commit_id))
            statuses = {row[0] for row in conn.execute(
                "SELECT DISTINCT status FROM commits WHERE project_id=? AND commit_id=?", identity,
            )}
            approval = conn.execute("""
                SELECT status FROM cad_submission_approvals
                WHERE project_id=? AND commit_id=? ORDER BY rowid DESC LIMIT 1
            """, identity).fetchone()
            if statuses != {"Approved"} or approval is None or approval[0] in {"COMPLETED", "REJECTED", "WITHDRAWN"}:
                raise ValueError("There is no interrupted approved entry to remove from the queue.")
            conn.execute("""
                INSERT INTO cad_submission_lifecycle_events(
                    project_id,commit_id,actor_user_id,from_status,to_status,reason
                )
                SELECT ?,?,?,'Approved','Queue Dismissed','Removed from the Routing Queue by a project approver.'
                WHERE NOT EXISTS (
                    SELECT 1 FROM cad_submission_lifecycle_events
                    WHERE project_id=? AND commit_id=? AND to_status='Queue Dismissed'
                )
            """, (*identity, int(actor_user_id), *identity))
        return {"commit_id": identity[1], "project_id": identity[0], "status": "Approved"}

    def reject_cad_submission(self, commit_id, project_id, actor_user_id, reason):
        """Reject a validated submission as a different reviewer, preserving submitted files."""
        logical_id = str(commit_id or "").strip()
        project_id = int(project_id)
        actor_user_id = int(actor_user_id)
        reason = str(reason or "").strip()
        if not logical_id:
            raise ValueError("Submission ID is required.")
        if not reason:
            raise ValueError("A rejection reason is required.")

        with self.get_conn() as conn:
            conn.execute("BEGIN IMMEDIATE")
            rows = conn.execute("""
                SELECT id,designer,status FROM commits
                WHERE commit_id=? AND project_id=? ORDER BY id
            """, (logical_id, project_id)).fetchall()
            if not rows:
                raise ValueError("The CAD submission was not found in this project.")
            if any(int(row["designer"] or 0) == actor_user_id for row in rows):
                raise PermissionError("A submitter cannot reject their own CAD submission.")
            statuses = {str(row["status"] or "").strip() for row in rows}
            if len(statuses) != 1 or next(iter(statuses)).casefold() != "validated":
                raise ValueError("Only a complete Validated submission can be rejected.")

            journal = conn.execute("""
                SELECT approval_id,status FROM cad_submission_approvals
                WHERE project_id=? AND commit_id=? ORDER BY rowid DESC LIMIT 1
            """, (project_id, logical_id)).fetchone()
            if journal and str(journal["status"] or "").upper() == "COMPLETED":
                raise ValueError("An approved submission cannot be rejected.")

            cur = conn.execute("""
                UPDATE commits SET status='Rejected'
                WHERE commit_id=? AND project_id=? AND status=?
            """, (logical_id, project_id, next(iter(statuses))))
            if cur.rowcount != len(rows):
                raise ValueError("The submission changed while rejection was being processed; refresh and retry.")
            conn.execute("""
                INSERT INTO cad_submission_lifecycle_events(
                    project_id,commit_id,actor_user_id,from_status,to_status,reason
                ) VALUES(?,?,?,'Validated','Rejected',?)
            """, (project_id, logical_id, actor_user_id, reason[:2000]))

            if journal:
                conn.execute("""
                    UPDATE cad_submission_approvals
                    SET status='REJECTED',updated_at=datetime('now'),last_error=?
                    WHERE approval_id=? AND status!='COMPLETED'
                """, (reason[:2000], str(journal["approval_id"])))
                conn.execute("""
                    INSERT OR IGNORE INTO cad_submission_approval_events(
                        approval_id,project_id,commit_id,actor_user_id,
                        from_status,to_status
                    ) VALUES(?,?,?,?,?,'REJECTED')
                """, (str(journal["approval_id"]), project_id, logical_id,
                      actor_user_id, str(journal["status"] or "PREPARING")))

        return {"commit_id": logical_id, "project_id": project_id,
                "from_status": "Validated", "status": "Rejected",
                "reason": reason, "row_count": len(rows)}

    def get_submission_lifecycle_events(self, commit_id, project_id=None):
        params = [str(commit_id)]
        project_clause = ""
        if project_id is not None:
            project_clause = " AND project_id=?"
            params.append(int(project_id))
        with self.get_conn() as conn:
            rows = conn.execute(f"""
                SELECT * FROM cad_submission_lifecycle_events
                WHERE commit_id=?{project_clause} ORDER BY id
            """, tuple(params)).fetchall()
        return [dict(row) for row in rows]

    def get_forced_integrated_base_names(self, project_id: int):
        """Return base_file_name list for files that were force-integrated (status='Integrated')."""
        with self.get_conn() as conn:
            cur = conn.cursor()
            try:
                cur.execute(
                    "SELECT base_file_name FROM commits WHERE status='Integrated' AND project_id=?",
                    (int(project_id),),
                )
                return [r[0] for r in cur.fetchall() if r and r[0]]
            except Exception:
                return []
            
    def get_forced_integrated_filenames(self, project_id: int):
        """Return filename list for files that were force-integrated (status='Integrated')."""
        with self.get_conn() as conn:
            cur = conn.cursor()
            try:
                cur.execute(
                    "SELECT filename FROM commits WHERE status='Integrated' AND project_id=?",
                    (int(project_id),),
                )
                return [r[0] for r in cur.fetchall() if r and r[0]]
            except Exception:
                return []

    def is_forced_integrated(self, base_file_name: str, project_id: int) -> bool:
        with self.get_conn() as conn:
            cur = conn.cursor()
            cur.execute(
                "SELECT COUNT(*) FROM commits WHERE status='Integrated' AND base_file_name=? AND project_id=?",
                (base_file_name, int(project_id)),
            )
            return (cur.fetchone()[0] or 0) > 0
        
    def is_forced_integrated_filename(self, filename: str, project_id: int) -> bool:
        """Check if the exact filename (with version) is already force integrated."""
        with self.get_conn() as conn:
            cur = conn.cursor()
            cur.execute(
                "SELECT COUNT(*) FROM commits WHERE status='Integrated' AND filename=? AND project_id=?",
                (filename, int(project_id)),
            )
            return (cur.fetchone()[0] or 0) > 0

    def insert_forced_integrated(
        self,
        part_id,
        part_type,
        filename,
        filepath,
        base_file_name,
        designer,
        committer,
        message,
        signature,
        project_id,
        title,
        commit_id,
    ) -> int:
        """Insert a special row with status='Integrated' to allow a working-dir file without committing."""
        with self.get_conn() as conn:
            cur = conn.cursor()
            cur.execute(
                """
                INSERT INTO commits (part_id, type, filename, file_path, base_file_name, designer, message, committed_by, status, committed_at, signature, project_id, title, commit_id)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                (
                    part_id,
                    part_type,
                    filename,
                    filepath,
                    base_file_name,
                    designer,
                    message,
                    committer,
                    'Integrated',
                    datetime.now(),
                    signature,
                    project_id,
                    title,
                    commit_id,
                ),
            )
            conn.commit()
            return cur.lastrowid
