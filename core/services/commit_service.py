#!/usr/bin/env python3
import os
import re
import tempfile
from datetime import datetime
import uuid
import json
import hashlib
from dataclasses import asdict
from core.repositories.commit_repository import CommitRepository
from core.repositories.bom_repository import BomRepository
from core.repositories.bom_revision_repository import BomRevisionRepository
from core.repositories.lock_repository import LockRepository
from core.repositories.permission_repository import PermissionRepository
from core.repositories.user_repository import UserRepository
from core.repositories.signature_repository import SignatureRepository
from core.services.user_service import UserService
from core.services.base_service import BaseService
from core.services.project_service import ProjectService
from core.session_manager import SessionManager
from core.performance_recorder import timed
from core.services.permission_decorators import require_permission
from core.services.issue_service import IssueService
from core.services.traceability_service import TraceabilityService
from core.services.part_file_service import PartFileService
from core.services.pdm_service import PdmService
from core.services.commit_snapshot_service import CommitSnapshotService

from utils import (
    is_creo_file,
    get_version_number,
    ensure_dir_exists,
    long_path,
    safe_copy2,
    safe_exists,
    safe_getsize,
    safe_isdir,
    safe_listdir,
    safe_open,
    safe_remove,
    safe_rmtree,
    shared_temp_file,
)
class PendingCommitConflict(ValueError):
    """A check-in needs an explicit decision about existing Pending files."""

    def __init__(self, filename: str, replacement_blocked_reason: str = ""):
        self.filename = filename
        self.replacement_blocked_reason = replacement_blocked_reason
        super().__init__(f"Pending commit already contains {filename}. Choose Replace or Skip.")


class CommitService(BaseService):
    def __init__(self):
        super().__init__()
        self.commit_repository = CommitRepository()
        self.bom_repo = BomRepository()
        self.revision_repo = BomRevisionRepository()
        self.lock_repo = LockRepository()
        self.signature_repo = SignatureRepository()
        self.user_service = UserService(UserRepository())
        self.project_service = ProjectService()
        self.issue_service = IssueService()
        self.traceability_service = TraceabilityService()
        self.part_file_service = PartFileService()
        self.pdm_service = PdmService()
        self.snapshot_service = CommitSnapshotService(self.commit_repository.db_name)

        self.session = SessionManager()

    def _object_iteration_id(self, part_id: int):
        try:
            context = self.revision_repo.get_current_context(int(part_id))
            value = context.get("current_iteration_id")
            return int(value) if value is not None else None
        except Exception:
            return None

    def _commit_history_item_ids(self, item: dict) -> list[int | None]:
        """Return Item ids that must receive this CAD commit in history.

        A managed CAD Document can legitimately be associated to several EBOM
        Items: family-table style Items, drawing-specific deliverables, image
        representations, etc.  The physical CAD check-in is still one operation,
        but every associated Item must get a commit/history row so its details,
        approved CAD version, and object-iteration checks do not look stale.
        """
        result: list[int] = []
        seen: set[int] = set()

        def add(value):
            if value is None:
                return
            try:
                normalized = int(value)
            except Exception:
                return
            if normalized in seen:
                return
            seen.add(normalized)
            result.append(normalized)

        # Keep the canonical/OWNER Item first for legacy callers that still use
        # the first row as the representative row of the logical commit.
        add(item.get("part_id"))
        for value in item.get("part_ids") or []:
            add(value)

        return result or [None]

    def _canonical_part_root(self, value: str) -> str:
        base = os.path.basename(value or "")
        return (base.split(".")[0] if base else "").strip().lower()

    @staticmethod
    def _sha256(path: str) -> str:
        digest = hashlib.sha256()
        with safe_open(path, "rb") as handle:
            for block in iter(lambda: handle.read(1024 * 1024), b""):
                digest.update(block)
        return digest.hexdigest()

    def _clean_creo_file_name(self, filename: str) -> str:
        name = os.path.basename(str(filename or "").replace("\\", "/")).strip()
        match = re.match(r"^(.*\.(?:asm|prt|drw))\.\d+$", name, flags=re.IGNORECASE)
        return match.group(1) if match else name

    def _cad_category_for_file(self, filename: str) -> str:
        clean_file = self._clean_creo_file_name(filename)
        extension = os.path.splitext(clean_file)[1].casefold()
        if extension == ".asm":
            return "ASSEMBLY"
        if extension == ".prt":
            return "COMPONENT"
        if extension == ".drw":
            return "DRAWING"
        return "OTHER"

    def _active_associations_for_cad(self, cad_document_id: int) -> list[dict]:
        repo = self.pdm_service.repo
        list_method = getattr(repo, "list_active_associations_for_cad", None)
        if callable(list_method):
            return list(list_method(int(cad_document_id)) or [])
        # Compatibility with repositories created before shared CAD
        # associations were introduced.
        association = repo.get_active_association_for_cad(int(cad_document_id))
        return [association] if association else []

    def _item_ids_for_cad_commit(self, cad_document: dict) -> list[int]:
        """Return all Items affected by this CAD commit.

        A model commit affects every Item explicitly associated to that model.
        A drawing commit affects only Items explicitly associated to the DRW;
        an old unassigned DRW falls back to the OWNER of its model.
        """
        associations = self._active_associations_for_cad(int(cad_document["id"]))
        direct_ids = {
            int(association["item_id"])
            for association in associations
            if association.get("item_id") is not None
        }
        if direct_ids:
            return sorted(direct_ids)

        owner_id = cad_document.get("drawing_owner_cad_document_id")
        if owner_id is None:
            return []
        owner_associations = self._active_associations_for_cad(int(owner_id))
        owner_ids = {
            int(association["item_id"])
            for association in owner_associations
            if association.get("item_id") is not None
            and str(association.get("association_type") or "").upper() == "OWNER"
        }
        return sorted(owner_ids)

    def _item_id_for_cad_commit(self, cad_document: dict) -> int | None:
        item_ids = self._item_ids_for_cad_commit(cad_document)
        if not item_ids:
            return None

        # Keep one canonical legacy part_id on the commit row.  OWNER-first
        # ordering is provided by the repository; the complete affected set is
        # retained separately in the commit plan and refresh result.
        associations = self._active_associations_for_cad(int(cad_document["id"]))
        for association in associations:
            if (
                str(association.get("association_type") or "").upper() == "OWNER"
                and association.get("item_id") is not None
            ):
                return int(association["item_id"])
        return int(item_ids[0])

    def _cad_document_label(self, cad_document: dict | None, fallback: str = "CAD Document") -> str:
        if not cad_document:
            return fallback
        return (
            cad_document.get("file_name")
            or cad_document.get("name")
            or fallback
        )

    def has_published_cad(self, document, project_id: int) -> bool:
        if not document or int(document.get("project_id") or 0) != int(project_id):
            return False
        iteration = self.pdm_service.repo.get_current_cad_iteration(int(document["id"])) or {}
        logical_name = str(document.get("file_name") or "").casefold()
        project = self.project_service.get_project_by_id(int(project_id)) or {}
        directory = str(project.get("working_directory") or "")
        primary = str(iteration.get("primary_path") or "").strip()
        path = primary if primary.casefold() != logical_name else ""
        path = path or str(document.get("latest_creo_file_name") or "").strip() or primary
        if not path or self._clean_creo_file_name(path).casefold() != logical_name:
            return False
        if not os.path.isabs(path):
            if not directory:
                return False
            path = os.path.join(directory, path)
        return safe_exists(path) and not safe_isdir(path)

    def _ensure_drawing_checkout_from_owner(
        self,
        cad_document: dict,
        designer_id: int,
        staged_filename: str,
    ) -> dict:
        """Allow a managed DRW commit when its owning PRT/ASM is already checked out."""
        label = self._cad_document_label(cad_document, staged_filename)
        checkout_owner = cad_document.get("checked_out_by")
        if checkout_owner is not None:
            return cad_document

        owner_id = cad_document.get("drawing_owner_cad_document_id")
        owner_document = (
            self.pdm_service.repo.get_cad_document(int(owner_id))
            if owner_id is not None else None
        )
        owner_label = self._cad_document_label(owner_document, "owning model")
        owner_checkout = owner_document.get("checked_out_by") if owner_document else None
        if owner_checkout is None:
            raise ValueError(
                f"Commit blocked: drawing CAD Document {label} is not checked out, "
                f"and its owning model {owner_label} is not checked out."
            )
        if int(owner_checkout) != int(designer_id):
            raise ValueError(
                f"Commit blocked: drawing CAD Document {label} is not checked out, "
                f"and its owning model {owner_label} is checked out by another user."
            )
        try:
            return self.pdm_service.repo.checkout_cad_document(
                int(cad_document["id"]), int(designer_id)
            )
        except Exception as exc:
            raise ValueError(
                f"Commit blocked: drawing CAD Document {label} could not be checked out "
                f"from the owning model checkout: {exc}"
            )

    def _step_summary(self, diff_obj) -> dict:
        return {
            "added_count": len(getattr(diff_obj, "added_surfaces", []) or []),
            "removed_count": len(getattr(diff_obj, "removed_surfaces", []) or []),
            "modified_count": len(getattr(diff_obj, "modified_surfaces", []) or []),
            "volume_before": float(getattr(diff_obj, "volume_before", 0.0) or 0.0),
            "volume_after": float(getattr(diff_obj, "volume_after", 0.0) or 0.0),
            "volume_delta": float(getattr(diff_obj, "volume_delta", 0.0) or 0.0),
        }

    @staticmethod
    def _build_face_map(model) -> list[dict]:
        """Build a face-index → fingerprint lookup table from a parsed model.

        Each entry: {index, fingerprint, base_fingerprint, surface_type, area, center}
        The list order matches the OCC TopExp_Explorer face iteration order,
        so face_map[i] corresponds to the i-th face in the STEP file.
        """
        from tools.CAD.step_diff_engine.geometry_fingerprint import fingerprint_face
        face_map = []
        for face in model.faces:
            fp = fingerprint_face(face)
            face_map.append({
                "index": face.index,
                "fingerprint": fp.fingerprint,
                "base_fingerprint": fp.base_fingerprint,
                "surface_type": face.surface_type,
                "area": round(face.area, 6),
                "center": list(face.center),
            })
        return face_map

    def _process_step_compare(
        self,
        *,
        commit_dir: str,
        part_id: int,
        commit_id: str,
        current_step_source_path: str,
        current_commit_label: str,
        previous_commit_hint: str = "prev",
        previous_step_path: str | None = None,
        metadata: dict | None = None,
    ) -> dict:
        from tools.CAD.step_diff_engine.step_parser import parse_step_file
        from tools.CAD.step_diff_engine.diff_engine import compare_models
        from tools.CAD.step_diff_engine.database import JsonDiffDatabase

        if not current_step_source_path or not safe_exists(current_step_source_path):
            raise ValueError("STEP file path is invalid or missing.")

        step_store_dir = os.path.join(commit_dir, "_step_artifacts")
        ensure_dir_exists(step_store_dir)

        step_ext = os.path.splitext(current_step_source_path)[1] or ".step"
        copied_step_path = os.path.join(step_store_dir, f"{part_id}_{commit_id}{step_ext}")
        safe_copy2(current_step_source_path, copied_step_path)

        if not previous_step_path or not safe_exists(previous_step_path):
            # BASELINE — no previous STEP to compare, but still build face map
            try:
                baseline_model = parse_step_file(copied_step_path, commit_id=current_commit_label)
                face_map = self._build_face_map(baseline_model)
                face_map_path = os.path.join(step_store_dir, f"{part_id}_{commit_id}_face_map.json")
                with safe_open(face_map_path, "w", encoding="utf-8") as fh:
                    json.dump(face_map, fh, indent=2)
            except Exception:
                face_map_path = None

            return {
                "step_compare_enabled": 1,
                "step_file_path": copied_step_path,
                "step_prev_file_path": previous_step_path,
                "step_diff_path": None,
                "step_diff_summary": json.dumps({"mode": "baseline", "compared_against_commit_id": None}),
                "step_diff_status": "BASELINE",
                "step_error": None,
                "step_face_map_path": face_map_path,
            }

        model_a = parse_step_file(previous_step_path, commit_id=previous_commit_hint)
        model_b = parse_step_file(copied_step_path, commit_id=current_commit_label)
        diff = compare_models(model_a, model_b)

        diff_dir = os.path.join(step_store_dir, "diffs")
        ensure_dir_exists(diff_dir)
        diff_path = os.path.join(diff_dir, f"{part_id}_{commit_id}.json")
        with safe_open(diff_path, "w", encoding="utf-8") as handle:
            json.dump(asdict(diff), handle, indent=2)

        # Save face map for the current model (model_b)
        try:
            face_map = self._build_face_map(model_b)
            face_map_path = os.path.join(step_store_dir, f"{part_id}_{commit_id}_face_map.json")
            with safe_open(face_map_path, "w", encoding="utf-8") as fh:
                json.dump(face_map, fh, indent=2)
        except Exception:
            face_map_path = None

        db = JsonDiffDatabase()
        db.append_comparison(
            model_a=model_a,
            model_b=model_b,
            diff=diff,
            metadata=metadata or {},
        )

        return {
            "step_compare_enabled": 1,
            "step_file_path": copied_step_path,
            "step_prev_file_path": previous_step_path,
            "step_diff_path": diff_path,
            "step_diff_summary": json.dumps(
                {
                    **self._step_summary(diff),
                    "compared_against_commit_id": previous_commit_hint if previous_commit_hint and previous_commit_hint != "prev" else None,
                }
            ),
            "step_diff_status": "COMPARED",
            "step_error": None,
            "step_face_map_path": face_map_path,
        }

    def _safe_attachment_name(self, name: str) -> str:
        cleaned = "".join(ch if ch.isalnum() or ch in "._- ()" else "_" for ch in os.path.basename(name or ""))
        return cleaned or f"attachment_{uuid.uuid4().hex[:8]}"

    def _assert_master_submissions_mutable(self, commit_ids):
        """Keep a published Pending snapshot and its source rows traceable."""
        from core.services.master_work_service import MasterWorkService

        project = self.project_service.get_project_by_id(int(self.session.project_id)) or {}
        manifest = MasterWorkService.read_manifest(project.get("working_directory"))
        published = {str(record.get("source_commit_id") or "")
                     for record in (manifest.get("files") or {}).values()}
        if published.intersection(str(value) for value in commit_ids if value):
            raise ValueError(
                "This submission is already in master. Withdraw it from review and create "
                "a new commit for further changes; published snapshots cannot be replaced or extended."
            )

    def pending_replacement_reason(self, base_file_name, pending_rows, designer_id, *, rework=False):
        if rework or self.commit_repository.has_review_predecessor(
            int(self.session.project_id), [row.get("commit_id") for row in pending_rows],
        ):
            return f"{base_file_name} is already submitted for review. Withdraw it before replacing it."
        if any(int(row.get("designer") or 0) != int(designer_id) for row in pending_rows):
            return f"The pending copy of {base_file_name} belongs to another designer."
        try:
            self._assert_master_submissions_mutable(row.get("commit_id") for row in pending_rows)
        except ValueError as error:
            return str(error)
        return ""

    def _branch_checkout_context_for_file(self, filepath, filename, item_ids):
        """Authorize a CAD file from this user's active, checked-out Nexus workspace."""
        from core.services.nexus_history_service import NexusHistoryService

        user_id = int(self.session.user_id or 0)
        project_id = int(self.session.project_id or 0)
        if not user_id or not project_id:
            return None
        service = NexusHistoryService(
            self.commit_repository.db_name, user_id=user_id, project_id=project_id
        )
        active = service.active_branch_map(item_ids)
        leased = []
        for item_id in item_ids or []:
            branch = active.get(int(item_id))
            if not branch:
                continue
            checkout = service.branch_checkout_for_item(
                int(item_id), branch_id=branch["branch_id"]
            )
            if checkout:
                leased.append((int(item_id), branch, checkout))
        if not leased:
            return None

        owner_leases = [row for row in leased if int(row[2]["user_id"]) == user_id]
        if not owner_leases:
            owner = str(leased[0][2].get("checked_out_by") or "another user")
            raise ValueError(
                f"Commit blocked: this Item's Nexus branch workspace is checked out by {owner}."
            )
        branch_ids = {str(row[1]["branch_id"]) for row in owner_leases}
        if len(branch_ids) != 1:
            raise ValueError("Commit blocked: staged CAD files span multiple active Nexus branches.")
        branch_id = next(iter(branch_ids))
        workspace_paths = {os.path.realpath(str(row[2]["workspace_path"])) for row in owner_leases}
        if len(workspace_paths) != 1:
            raise ValueError("Commit blocked: branch checkout workspace paths do not match.")
        workspace = next(iter(workspace_paths))
        expected_name = self._clean_creo_file_name(filename).casefold()
        staged_name = self._clean_creo_file_name(os.path.basename(str(filepath))).casefold()
        if expected_name != staged_name:
            raise ValueError("Commit blocked: the staged CAD filename does not match the managed CAD document.")
        if any(str(row[1].get("state") or "") != "Active" for row in owner_leases):
            raise ValueError("Commit blocked: resume the Nexus branch before committing to it.")
        return {"branch_id": branch_id, "workspace_path": workspace,
                "item_ids": {row[0] for row in owner_leases}}

    def _normalize_engineering_attachments(self, engineering_attachments) -> list[dict]:
        if not engineering_attachments:
            return []
        rows = []
        if isinstance(engineering_attachments, dict):
            iterable = []
            for part_id, items in engineering_attachments.items():
                for item in items or []:
                    data = dict(item or {})
                    data.setdefault("part_id", part_id)
                    iterable.append(data)
        else:
            iterable = engineering_attachments or []
        for item in iterable:
            try:
                part_id = int(item.get("part_id"))
            except Exception:
                continue
            source_path = item.get("source_path") or item.get("path")
            file_type = str(item.get("file_type") or "").strip().upper()
            if not source_path or not file_type:
                continue
            rows.append({
                "part_id": part_id,
                "cad_document_id": item.get("cad_document_id"),
                "preserve_filename": bool(item.get("preserve_filename", False)),
                "file_type": file_type,
                "file_role": item.get("file_role") or item.get("role") or (
                    "exported_pdf" if file_type == "PDF"
                    else "exported_step" if file_type == "STEP"
                    else "validation_doc"
                ),
                "source_path": source_path,
                "filename": item.get("filename") or os.path.basename(source_path),
                "note": item.get("note") or "",
                "revision": item.get("revision") or "",
                "display_name": item.get("display_name") or f"{file_type} attachment",
                "description": item.get("description") or "Attached from Commit page",
            })
        return rows

    def _write_engineering_attachment_manifest(
        self,
        commit_user_dir: str,
        attachments: list[dict],
        allowed_part_ids: set[int],
        commit_id: str,
    ) -> list[dict]:
        if not attachments:
            return []

        root_dir = os.path.join(commit_user_dir, "_engineering_attachments")
        manifest_rows = []
        seen = set()
        for item in attachments:
            part_id = int(item["part_id"])
            if part_id not in allowed_part_ids:
                continue
            source_path = item["source_path"]
            if not source_path or not safe_exists(source_path):
                raise ValueError(f"Commit blocked: engineering attachment is missing: {os.path.basename(source_path or '')}")
            file_type = str(item["file_type"] or "").strip().upper()
            dedupe_key = (part_id, file_type, os.path.abspath(source_path).lower())
            if dedupe_key in seen:
                continue
            seen.add(dedupe_key)

            part_dir = os.path.join(root_dir, f"part_{part_id}")
            ensure_dir_exists(part_dir)
            if item.get("preserve_filename"):
                safe_name = str(item.get("filename") or os.path.basename(source_path))
                if (safe_name in {"", ".", ".."} or safe_name != os.path.basename(safe_name)
                        or any(ch in '<>:"/\\|?*' or ord(ch) < 32 for ch in safe_name)):
                    raise ValueError("Invalid generated output filename.")
            else:
                safe_name = self._safe_attachment_name(item.get("filename") or source_path)
            dest_name = uuid.uuid4().hex[:16] + os.path.splitext(safe_name)[1][:12]
            dest_path = os.path.join(part_dir, dest_name)
            safe_copy2(source_path, dest_path)
            manifest_rows.append({
                "commit_id": commit_id,
                "cad_document_id": item.get("cad_document_id"),
                "preserve_filename": bool(item.get("preserve_filename", False)),
                "part_id": part_id,
                "file_type": file_type,
                "file_role": item.get("file_role") or "other",
                "filename": safe_name,
                "stored_rel_path": os.path.relpath(dest_path, commit_user_dir),
                "sha256": self._sha256(dest_path),
                "size_bytes": safe_getsize(dest_path),
                "note": item.get("note") or "",
                "revision": item.get("revision") or "",
                "display_name": item.get("display_name") or f"{file_type} attachment",
                "description": item.get("description") or f"Attached during commit {commit_id}",
            })

        if manifest_rows:
            ensure_dir_exists(root_dir)
            manifest_path = os.path.join(root_dir, "manifest.json")
            if safe_exists(manifest_path):
                with safe_open(manifest_path, "r", encoding="utf-8") as handle:
                    previous = json.load(handle)
                if str(previous.get("commit_id") or "") != str(commit_id):
                    raise ValueError("Engineering outputs belong to a different commit.")
                key = lambda row: (int(row["part_id"]), row.get("cad_document_id"), row["file_type"], row["file_role"], str(row["filename"]).casefold())
                replaced = {key(row) for row in manifest_rows}
                manifest_rows = [row for row in previous.get("attachments", []) if key(row) not in replaced] + manifest_rows
            with safe_open(manifest_path, "w", encoding="utf-8") as handle:
                json.dump({"commit_id": commit_id, "attachments": manifest_rows}, handle, indent=2)
        return manifest_rows

    @require_permission("commit")
    @timed("commit.checkin")
    def commit_file(
        self,
        commit_dir,
        uncommitted_parts,
        designer,
        message,
        title,
        step_compare_enabled: bool = False,
        step_file_path: str | None = None,
        resolved_issue_ids=None,
        resolved_issue_relation_type: str = "solves",
        jira_key: str | None = None,
        jira_url: str | None = None,
        engineering_attachments=None,
        workspace_expectations=None,
        target_commit_id: str | None = None,
        duplicate_action: str = "error",
        review_batch_cad_ids=(),
        allow_published_drawing_model: bool = False,
        pending_replacements=None,
        drawings_with_reviewed_model_omission=(),
    ):
        if allow_published_drawing_model and not PermissionRepository().user_has_permission(
            int(self.session.user_id or 0), "merge", int(self.session.project_id)
        ):
            raise PermissionError("Only Master/Admin can submit a drawing against its published model.")
        designer_user = self.user_service.get_user_by_username(designer)
        if not designer_user:
            raise ValueError("Unknown designer user")
        designer_id = designer_user.id

        rework = self.commit_repository.review_rework_for_files(
            int(self.session.project_id), designer_id,
            {self._clean_creo_file_name(path) for path in (uncommitted_parts or [])},
            cad_document_ids=review_batch_cad_ids,
        )
        target_rows = []
        requested_commit_id = str(target_commit_id or "").strip()
        previous_review_commit = None
        if rework:
            if int(designer_id) != int(self.user_id) and not PermissionRepository().user_has_permission(
                int(self.user_id), "merge", int(self.session.project_id),
            ):
                raise PermissionError("Only the assigned designer or a Master can resubmit this review.")
            correction_id = str(rework.get("correction_id") or "")
            if correction_id:
                if rework["correction_status"] != "Pending":
                    raise ValueError("The corrected submission is already validated. Ask a reviewer to return it before submitting another correction.")
                if requested_commit_id and requested_commit_id != correction_id:
                    raise ValueError(f"Add these files to correction {correction_id} for the returned review.")
                requested_commit_id = correction_id
            else:
                previous_review_commit = rework["commit_id"]
                if requested_commit_id and requested_commit_id != previous_review_commit:
                    raise ValueError("Create a new correction for the returned review rather than adding these files to another submission.")
                requested_commit_id = ""
        if requested_commit_id:
            target_rows = self.commit_repository.get_rows_by_commit_id(
                requested_commit_id, int(self.session.project_id)
            )
            if not target_rows:
                raise ValueError("The selected pending commit no longer exists.")
            first_target = target_rows[0]
            if any(str(row.get("status") or "").lower() != "pending" for row in target_rows):
                raise ValueError("Only a Pending commit can receive additional Creo files.")
            if any(int(row.get("designer") or 0) != int(designer_id) for row in target_rows):
                raise ValueError("Files can only be added to your own pending commit.")
            self._assert_master_submissions_mutable([requested_commit_id])
            commit_id = requested_commit_id
            title = str(first_target.get("title") or title).strip()
        else:
            commit_id = f"commit_{uuid.uuid4().hex[:8]}"

        duplicate_action = str(duplicate_action or "error").strip().lower()
        if duplicate_action not in {"error", "replace", "skip"}:
            raise ValueError("Invalid pending-file conflict action.")
        confirmed_replacements = {name.casefold(): set(row_ids)
                                  for name, row_ids in (pending_replacements or {}).items()}
        replaced_file_rows = {}

        if not uncommitted_parts:
            raise ValueError("No files staged for commit.")

        user_dir = os.path.join(commit_dir, designer)
        commit_user_dir = os.path.join(user_dir, f"{title}_{commit_id}")
        commit_plan = []
        skipped_files = []
        expected_by_path = {
            os.path.normcase(os.path.abspath(str(item.get("path") or ""))): dict(item)
            for item in (workspace_expectations or [])
            if item.get("path")
        }

        # Phase 1: preflight every file before creating commit artifacts.
        for filepath in uncommitted_parts:
            print(f"Processing file: {filepath}")
            filename = os.path.basename(filepath)
            clean_filename = self._clean_creo_file_name(filename)

            if not safe_exists(filepath):
                raise ValueError(f"Commit blocked: source file is missing: {filename}")

            workspace_expected = expected_by_path.get(
                os.path.normcase(os.path.abspath(str(filepath)))
            )
            if workspace_expected:
                expected_hash = str(workspace_expected.get("sha256") or "").strip()
                if expected_hash and self._sha256(filepath).casefold() != expected_hash.casefold():
                    raise ValueError(
                        f"Commit blocked: {filename} changed after workspace staging. "
                        "Review the workspace and stage it again."
                    )

            if not is_creo_file(filename):
                raise ValueError(f"Error: {filename} is not a valid Creo file")

            base_stem = os.path.splitext(clean_filename)[0]
            base_f_name = clean_filename
            category = self._cad_category_for_file(filename)
            file_extension = os.path.splitext(clean_filename)[1].lstrip(".").lower()
            creo_file_version = get_version_number(filename)
            print(f"Base file name: {base_f_name}, Extension: {file_extension}")
            confirmed_rows = confirmed_replacements.get(base_f_name.casefold())
            if confirmed_rows is not None or self.commit_repository.is_duplicate_commit(base_f_name, self.session.project_id):
                pending_rows = self.commit_repository.get_pending_rows_by_base_filename(
                    base_f_name, int(self.session.project_id)
                )
                current_row_ids = {int(row["id"]) for row in pending_rows}
                if confirmed_rows is not None and current_row_ids != confirmed_rows:
                    raise ValueError(f"The pending copy of {base_f_name} changed. Review the check-in again.")
                if duplicate_action == "skip":
                    skipped_files.append(filename)
                    continue
                blocked_reason = self.pending_replacement_reason(base_f_name, pending_rows, designer_id, rework=rework)
                if duplicate_action != "replace" and confirmed_rows is None:
                    raise PendingCommitConflict(base_f_name, blocked_reason)
                if blocked_reason:
                    raise ValueError(blocked_reason)
                replaced_file_rows[base_f_name] = current_row_ids

            part_type = "Drw" if category == "DRAWING" else "Cad"
            cad_document = self.pdm_service.repo.get_cad_document_by_file(
                int(self.session.project_id), clean_filename
            )
            if not cad_document:
                dependency_owner = self.bom_repo.get_dependency_owner(
                    int(self.session.project_id), base_f_name
                ) or self.bom_repo.get_dependency_owner(
                    int(self.session.project_id), base_stem
                )
                if dependency_owner:
                    owner_label = (
                        dependency_owner.get("part_number")
                        or dependency_owner.get("aes_number")
                        or dependency_owner.get("name")
                        or dependency_owner.get("owner_bom_id")
                    )
                    raise ValueError(
                        f"Commit blocked: {filename} is an owned CAD dependency of supplier package "
                        f"{owner_label}. Commit the owning assembly when its controlled CAD changes; "
                        "this dependency does not require an individual BOM commit."
                    )
                raise ValueError(f"cad_register_required:{filename}")

            expected_baseline_hash = str(
                (workspace_expected or {}).get("baseline_sha256") or ""
            ).strip().casefold()
            current_iteration = self.pdm_service.repo.get_current_cad_iteration(
                int(cad_document["id"])
            ) or {}
            approved_hash = str(current_iteration.get("sha256") or "").strip().casefold()

            if workspace_expected:
                expected_cad_id = workspace_expected.get("cad_document_id")
                if (
                    expected_cad_id is not None
                    and int(cad_document["id"]) != int(expected_cad_id)
                ):
                    raise ValueError(
                        f"Commit blocked: {filename} no longer resolves to the CAD Document "
                        "selected from the workspace."
                    )
                expected_workspace_id = str(
                    workspace_expected.get("workspace_id") or ""
                ).strip()
                if expected_workspace_id and str(
                    cad_document.get("checkout_workspace_id") or ""
                ).strip() != expected_workspace_id:
                    raise ValueError(
                        f"Commit blocked: {filename} is no longer checked out in the "
                        "workspace from which it was staged."
                    )
                baseline_revision = workspace_expected.get("baseline_cad_revision")
                baseline_iteration = workspace_expected.get("baseline_cad_iteration")
                if baseline_revision is not None and str(baseline_revision) != str(
                    cad_document.get("revision") or ""
                ):
                    raise ValueError(
                        f"Commit blocked: {filename} was retrieved from CAD revision "
                        f"{baseline_revision}, but the current approved revision is "
                        f"{cad_document.get('revision') or 'unknown'}. Retrieve the latest copy."
                    )
                if baseline_iteration is not None and int(baseline_iteration) != int(
                    cad_document.get("iteration") or 0
                ):
                    raise ValueError(
                        f"Commit blocked: {filename} was retrieved from CAD iteration "
                        f"{baseline_iteration}, but the current approved iteration is "
                        f"{cad_document.get('iteration') or 'unknown'}. Retrieve the latest copy."
                    )
                if expected_baseline_hash:
                    if approved_hash and approved_hash != expected_baseline_hash:
                        raise ValueError(
                            f"Commit blocked: the approved bytes for {filename} no longer "
                            "match the retrieved workspace baseline. Retrieve the latest copy."
                        )

            document_category = str(cad_document.get("category") or "").upper()
            if category == "DRAWING" and document_category != "DRAWING":
                raise ValueError(
                    f"Commit blocked: {filename} is staged as a drawing, but the managed CAD Document is {document_category or 'unclassified'}."
                )
            if category in {"ASSEMBLY", "COMPONENT"} and document_category == "DRAWING":
                raise ValueError(
                    f"Commit blocked: {filename} is staged as a model, but the managed CAD Document is a drawing."
                )
            if category == "DRAWING" and cad_document.get("drawing_owner_cad_document_id") is None:
                raise ValueError(
                    f"Commit blocked: drawing {filename} is managed but is not bound to an owning PRT/ASM CAD Document."
                )

            part_ids = self._item_ids_for_cad_commit(cad_document)
            branch_context = self._branch_checkout_context_for_file(
                filepath, clean_filename, part_ids
            )
            if branch_context and int(designer_id) != int(self.session.user_id or 0):
                raise ValueError(
                    "Commit blocked: a Nexus branch workspace commit must be attributed to its checkout owner."
                )
            if category == "DRAWING" and not branch_context:
                cad_document = self._ensure_drawing_checkout_from_owner(
                    cad_document,
                    int(designer_id),
                    filename,
                )
            checkout_owner = cad_document.get("checked_out_by")
            label = self._cad_document_label(cad_document, filename)
            if not branch_context and checkout_owner is None:
                raise ValueError(
                    f"Commit blocked: CAD Document {label} is not checked out. "
                    "Check out the CAD Document, then commit the file."
                )
            if not branch_context and int(checkout_owner) != int(designer_id):
                raise ValueError(
                    f"Commit blocked: CAD Document {label} is checked out by another user."
                )

            part_id = self._item_id_for_cad_commit(cad_document)
            commit_plan.append({
                "filepath": filepath,
                "filename": filename,
                "dest_path": os.path.join(commit_user_dir, filename),
                "base_f_name": base_f_name,
                "part_type": part_type,
                "part_id": part_id,
                "part_ids": part_ids,
                "cad_document_id": int(cad_document["id"]),
                "nexus_branch_id": branch_context.get("branch_id") if branch_context else None,
                "drawing_owner_cad_document_id": (
                    int(cad_document["drawing_owner_cad_document_id"])
                    if cad_document.get("drawing_owner_cad_document_id") is not None
                    else None
                ),
                "creo_file_version": creo_file_version,
                "baseline": {
                    "revision": str(
                        (workspace_expected or {}).get("baseline_cad_revision")
                        or cad_document.get("revision") or ""
                    ),
                    "iteration": int(
                        (workspace_expected or {}).get("baseline_cad_iteration")
                        or cad_document.get("iteration") or 0
                    ),
                    "sha256": approved_hash or None,
                    "workspace_sha256": expected_baseline_hash or None,
                },
            })

        branch_targets = {str(item["nexus_branch_id"]) for item in commit_plan
                          if item.get("nexus_branch_id")}
        if branch_targets and (len(branch_targets) != 1 or any(
                not item.get("nexus_branch_id") for item in commit_plan)):
            raise ValueError(
                "Commit blocked: branch workspace files cannot be mixed with Master checkout files "
                "or files from another branch."
            )

        planned_cad_ids = {
            int(row["cad_document_id"])
            for row in commit_plan
            if row.get("cad_document_id") is not None
        }
        reviewed_drawing_ids = set(drawings_with_reviewed_model_omission)
        for row in commit_plan:
            owner_id = row.get("drawing_owner_cad_document_id")
            if owner_id is None or int(owner_id) in planned_cad_ids:
                continue
            owner_document = self.pdm_service.repo.get_cad_document(int(owner_id))
            if (row["cad_document_id"] in reviewed_drawing_ids and owner_document
                    and int(owner_document.get("project_id") or 0) == int(self.session.project_id)
                    and os.path.splitext(self._clean_creo_file_name(owner_document.get("file_name") or ""))[1].lower()
                    in {".prt", ".asm"}):
                continue
            owner_file_name = self._clean_creo_file_name(
                str((owner_document or {}).get("file_name") or "")
            )
            owner_is_in_target = False
            if requested_commit_id and owner_file_name:
                pending_rows = self.commit_repository.get_pending_rows_by_base_filename(
                    owner_file_name, int(self.session.project_id)
                )
                owner_is_in_target = any(
                    str(pending.get("commit_id") or "") == str(requested_commit_id)
                    for pending in pending_rows
                )
            if not owner_is_in_target and not (
                allow_published_drawing_model
                and not row.get("nexus_branch_id")
                and self.has_published_cad(owner_document, int(self.session.project_id))
            ):
                drawing_label = str(row.get("base_f_name") or row.get("filename") or "drawing")
                model_label = owner_file_name or self._cad_document_label(
                    owner_document, "related model"
                )
                raise ValueError(
                    f"Commit blocked: drawing {drawing_label} cannot be checked in "
                    f"without its related model {model_label} in the same Pending commit."
                )

        if not commit_plan:
            return {
                "commit_id": requested_commit_id or None,
                "title": title if requested_commit_id else "",
                "appended": bool(requested_commit_id),
                "staged_files": [],
                "skipped_files": skipped_files,
                "affected_part_ids": [],
                "affected_cad_document_ids": [],
            }

        delayed_attachments = self._normalize_engineering_attachments(engineering_attachments)
        step_attachment_by_part = {}
        if bool(step_compare_enabled):
            for attachment in delayed_attachments:
                file_type = str(attachment.get("file_type") or "").strip().upper()
                role = str(attachment.get("file_role") or "").strip()
                if file_type != "STEP" and role != "exported_step":
                    continue
                part_id = int(attachment.get("part_id") or 0)
                if part_id in step_attachment_by_part:
                    raise ValueError(
                        "Commit blocked: multiple STEP files are attached to the same BOM item. "
                        "Keep one STEP per affected item before running comparison."
                    )
                step_attachment_by_part[part_id] = attachment

        inserted_any = False
        inserted_row_ids = []
        destination_backups = {}
        output_manifest = os.path.join(commit_user_dir, "_engineering_attachments", "manifest.json")
        previous_output_manifest = None
        if safe_exists(output_manifest):
            with safe_open(output_manifest, "rb") as handle:
                previous_output_manifest = handle.read()
        try:
            ensure_dir_exists(commit_user_dir)

            # Phase 2: copy/process all files. No DB rows are visible until every staged file succeeds.
            for item in commit_plan:
                if safe_exists(item["dest_path"]):
                    fd, backup = shared_temp_file(commit_user_dir, prefix=".nexus-pending-backup-")
                    os.close(fd)
                    destination_backups[item["dest_path"]] = (True, backup)
                    try:
                        safe_copy2(item["dest_path"], backup)
                    except Exception:
                        try:
                            safe_remove(backup)
                        except OSError:
                            pass
                        destination_backups[item["dest_path"]] = (True, None)
                        raise
                else:
                    destination_backups[item["dest_path"]] = (False, None)
                safe_copy2(item["filepath"], item["dest_path"])
                print(f"Committed {item['filename']} for approval.")
                print(f"File copied to {item['dest_path']}")

                step_meta = {
                    "step_compare_enabled": 0,
                    "step_file_path": None,
                    "step_prev_file_path": None,
                    "step_diff_path": None,
                    "step_diff_summary": None,
                    "step_diff_status": None,
                    "step_error": None,
                    "step_face_map_path": None,
                }
                step_source_path = step_file_path
                if (
                    bool(step_compare_enabled)
                    and item["part_type"] == "Cad"
                    and item.get("part_id") is not None
                ):
                    step_source_path = (step_attachment_by_part.get(int(item["part_id"])) or {}).get("source_path")
                if (
                    bool(step_compare_enabled)
                    and item["part_type"] == "Cad"
                    and item.get("part_id") is not None
                    and step_source_path
                ):
                    try:
                        previous_step_commit = self.commit_repository.find_approved_step_baseline(
                            int(item["part_id"]),
                            int(self.session.project_id),
                            item.get("base_f_name"),
                            item.get("nexus_branch_id"),
                            str(commit_id),
                        )
                        previous_commit_hint = getattr(previous_step_commit, "commit_id", None) or "prev"
                        previous_step_path = getattr(previous_step_commit, "step_file_path", None)
                        step_meta = self._process_step_compare(
                            commit_dir=commit_dir,
                            part_id=int(item["part_id"]),
                            commit_id=str(commit_id),
                            current_step_source_path=step_source_path,
                            current_commit_label=str(commit_id),
                            previous_commit_hint=previous_commit_hint,
                            previous_step_path=previous_step_path,
                            metadata={
                                "project_id": self.session.project_id,
                                "part_id": int(item["part_id"]),
                                "cad_document_id": int(item["cad_document_id"]),
                                "base_file_name": item["base_f_name"],
                                "filename": item["filename"],
                                "commit_id": str(commit_id),
                                "title": title,
                                "designer_id": designer_id,
                            },
                        )
                    except Exception as e:
                        raise ValueError(f"STEP compare failed for {item['filename']}: {str(e)}")
                item["step_meta"] = step_meta

            compared_step_part_ids = {
                int(item["part_id"])
                for item in commit_plan
                if (item.get("step_meta") or {}).get("step_compare_enabled")
            }
            if compared_step_part_ids:
                delayed_attachments = [
                    attachment for attachment in delayed_attachments
                    if not (
                        int(attachment.get("part_id") or 0) in compared_step_part_ids
                        and (
                            str(attachment.get("file_type") or "").strip().upper() == "STEP"
                            or str(attachment.get("file_role") or "").strip() == "exported_step"
                        )
                    )
                ]
            for item in commit_plan:
                step_meta = item.get("step_meta") or {}
                step_path = step_meta.get("step_file_path")
                if (
                    step_meta.get("step_compare_enabled")
                    and item["part_type"] == "Cad"
                    and step_path
                    and safe_exists(step_path)
                ):
                    delayed_attachments.append({
                        "part_id": int(item["part_id"]),
                        "file_type": "STEP",
                        "file_role": "exported_step",
                        "source_path": step_path,
                        "note": "compared",
                        "revision": "",
                        "display_name": f"{item['base_f_name']} STEP",
                        "description": f"STEP captured during commit {commit_id}",
                    })

            self._write_engineering_attachment_manifest(
                commit_user_dir,
                delayed_attachments,
                {
                    int(part_id)
                    for item in commit_plan
                    for part_id in (item.get("part_ids") or [])
                },
                commit_id,
            )

            # Phase 3: persist all rows and traceability links.
            for item in commit_plan:
                step_meta = item.get("step_meta") or {}
                for history_part_id in self._commit_history_item_ids(item):
                    signature = self.signature_repo.add_signature(
                        "commit", designer_id, message
                    )
                    inserted_row_ids.append(self.commit_repository.insert(
                        history_part_id,
                        item["part_type"],
                        item["filename"],
                        item["filepath"],
                        item["base_f_name"],
                        designer_id,
                        self.user_id,
                        message,
                        signature,
                        self.session.project_id,
                        title,
                        commit_id,
                        step_compare_enabled=step_meta.get("step_compare_enabled", 0),
                        step_file_path=step_meta.get("step_file_path"),
                        step_prev_file_path=step_meta.get("step_prev_file_path"),
                        step_diff_path=step_meta.get("step_diff_path"),
                        step_diff_summary=step_meta.get("step_diff_summary"),
                        step_diff_status=step_meta.get("step_diff_status"),
                        step_error=step_meta.get("step_error"),
                        step_face_map_path=step_meta.get("step_face_map_path"),
                        object_iteration_id=(
                            self._object_iteration_id(history_part_id)
                            if history_part_id is not None else None
                        ),
                        cad_document_id=item.get("cad_document_id"),
                        creo_file_version=item.get("creo_file_version"),
                        nexus_branch_id=item.get("nexus_branch_id"),
                    ))
                    inserted_any = True

            self.traceability_service.repo.backfill_commit_groups()
            baselines = {
                int(item["cad_document_id"]): item["baseline"]
                for item in commit_plan
                if item.get("cad_document_id") is not None
            }
            if resolved_issue_ids:
                self.issue_service.link_to_commit_with_relation(
                    resolved_issue_ids,
                    commit_id,
                    relation_type=resolved_issue_relation_type,
                    note=message,
                )
                if (jira_key or jira_url):
                    for issue_id in resolved_issue_ids:
                        self.traceability_service.link_jira(issue_id, jira_key or "", jira_url or "")

            replaced_rows = []

            def replace_rows(connection):
                replaced_rows.extend(self.commit_repository.delete_replaced_pending_rows(
                    replaced_file_rows, int(self.session.project_id),
                    exclude_row_ids=inserted_row_ids, connection=connection,
                ))

            replacement_options = {}
            if replaced_file_rows:
                replacement_options = {
                    "replaced_row_ids": {row_id for ids in replaced_file_rows.values() for row_id in ids},
                    "replace_rows": replace_rows,
                }
            self.snapshot_service.seal_pending_commit(
                commit_dir, int(self.session.project_id), commit_id, int(self.user_id),
                baseline_by_cad_id=baselines, **replacement_options,
            )
            if replaced_rows:
                retained_paths = {
                    os.path.normcase(os.path.abspath(item["dest_path"]))
                    for item in commit_plan
                }
                for old_row in replaced_rows:
                    old_dir = os.path.join(
                        commit_dir,
                        str(old_row.get("designer_name") or designer),
                        f"{old_row.get('title') or ''}_{old_row.get('commit_id') or ''}",
                    )
                    old_path = os.path.join(old_dir, str(old_row.get("filename") or ""))
                    if (
                        os.path.normcase(os.path.abspath(old_path)) not in retained_paths
                        and safe_exists(old_path)
                    ):
                        try:
                            safe_remove(old_path)
                        except OSError:
                            pass
                    try:
                        old_commit_id = str(old_row.get("commit_id") or "")
                        old_commit_rows = self.commit_repository.get_rows_by_commit_id(
                            old_commit_id, int(self.session.project_id)
                        )
                        if safe_isdir(old_dir) and not old_commit_rows:
                            safe_rmtree(old_dir)
                        elif safe_isdir(old_dir) and not safe_listdir(old_dir):
                            os.rmdir(long_path(old_dir))
                    except OSError:
                        pass

            if previous_review_commit:
                self.commit_repository.link_review_resubmission(
                    self.session.project_id, previous_review_commit, commit_id, designer_id, self.user_id,
                )

            for _existed, backup in destination_backups.values():
                if backup and safe_exists(backup):
                    try:
                        safe_remove(backup)
                    except OSError:
                        pass
        except Exception as e:
            if requested_commit_id:
                if previous_output_manifest is not None:
                    with safe_open(output_manifest, "wb") as handle:
                        handle.write(previous_output_manifest)
                elif safe_exists(output_manifest):
                    safe_remove(output_manifest)
            if inserted_any and requested_commit_id:
                try:
                    self.commit_repository.hard_delete_rows(inserted_row_ids)
                except Exception:
                    pass
            elif inserted_any:
                try:
                    self.commit_repository.hard_delete_by_commit_id(commit_id, self.session.project_id)
                except Exception:
                    pass
            for destination, (existed, backup) in destination_backups.items():
                try:
                    if backup and safe_exists(backup):
                        os.replace(long_path(backup), long_path(destination))
                    elif not existed and safe_exists(destination):
                        safe_remove(destination)
                except OSError:
                    pass
            if not requested_commit_id:
                try:
                    if safe_isdir(commit_user_dir):
                        safe_rmtree(commit_user_dir)
                except Exception:
                    pass
            msg = str(e)
            if msg.startswith(("cad404:", "drw404:", "cad_register_required:", "Error:", "Commit blocked:", "STEP compare failed")):
                raise ValueError(msg)
            raise ValueError(f"Commit failed: {msg}")
        affected_part_ids = sorted({
            int(part_id)
            for item in commit_plan
            for part_id in self._commit_history_item_ids(item)
            if part_id is not None
        })
        affected_cad_ids = sorted({
            int(item["cad_document_id"])
            for item in commit_plan
            if item.get("cad_document_id") is not None
        })
        self.emit_project_event(
            "commit.created",
            entity_type="COMMIT",
            entity_id=commit_id,
            payload={
                "commit_id": commit_id,
                "item_ids": affected_part_ids,
                "cad_document_ids": affected_cad_ids,
                "status": "Pending",
                "resubmitted_from": previous_review_commit,
            },
        )
        return {
            "commit_id": commit_id,
            "title": title,
            "appended": bool(requested_commit_id),
            "staged_files": [item["filename"] for item in commit_plan],
            "skipped_files": skipped_files,
            "affected_part_ids": affected_part_ids,
            "affected_cad_document_ids": affected_cad_ids,
            "resubmitted_from": previous_review_commit,
        }

    @require_permission("merge")
    def push_unvalidated_to_master(self, commit_id: str) -> dict:
        raise ValueError("A validator must validate the submission before it can be pushed to Master.")

    @require_permission("commit")
    @timed("commit.push_branch")
    def push_commit_to_nexus_branch(self, commit_id: str, branch_id: str) -> dict:
        """Route a Pending/Validated submission into an isolated Nexus branch."""
        from core.services.nexus_history_service import NexusHistoryService

        project_id = int(self.session.project_id)
        logical_id = str(commit_id or "").strip()
        if self.commit_repository.has_review_predecessor(int(self.session.project_id), [logical_id]):
            raise ValueError("A correction for a returned Master review must go through that review.")
        rows = self.commit_repository.get_rows_by_commit_id(logical_id, project_id)
        if not rows or any(int(row.get("project_id") or 0) != project_id for row in rows):
            raise ValueError("The commit was not found in the active project.")
        if any(str(row.get("status") or "").casefold() not in {"pending", "validated"} for row in rows):
            raise ValueError("Only a complete Pending or Validated commit can be pushed to a branch.")
        bound_branches = {str(row.get("nexus_branch_id") or "").strip()
                          for row in rows if str(row.get("nexus_branch_id") or "").strip()}
        if bound_branches and bound_branches != {str(branch_id)}:
            raise ValueError("This commit was created from a checked-out Nexus branch and can only be pushed back to that branch.")
        project = self.project_service.get_project_by_id(project_id) or {}
        working = str(project.get("working_directory") or "")
        if not working:
            raise ValueError("A project working directory is required to push a commit to a branch.")
        commits_root = os.path.realpath(os.path.join(working, "commits"))
        snapshots = self.snapshot_service.verify_pending_snapshot(
            commits_root, project_id, logical_id, rows
        )
        files, seen = [], set()
        for row in rows:
            filename = os.path.basename(str(row.get("filename") or ""))
            key = filename.casefold()
            if not filename or key in seen:
                continue
            seen.add(key)
            snapshot = snapshots.get(key)
            if not snapshot:
                raise ValueError("A commit file is missing from its sealed snapshot: " + filename)
            source = os.path.realpath(os.path.join(commits_root, snapshot["path"]))
            if os.path.commonpath((commits_root, source)) != commits_root:
                raise ValueError("A commit file is outside the sealed submission store.")
            files.append({"filename": filename, "path": source, "sha256": snapshot["sha256"]})
        if not files:
            raise ValueError("The commit does not contain files to push to a branch.")
        branch_service = NexusHistoryService(
            self.commit_repository.db_name, user_id=int(self.session.user_id), project_id=project_id
        )
        branch = branch_service.branch_details(branch_id)
        note = str(rows[0].get("title") or "Commit").strip()
        message = str(rows[0].get("message") or "").strip()
        if message:
            note += " · " + message
        snapshot_id = branch_service.check_in_from_commit(
            branch_id, branch["head_snapshot_id"], note, files, logical_id
        )
        affected_ids = sorted({int(row["part_id"]) for row in rows if row.get("part_id") is not None})
        affected_cad_ids = sorted({int(row["cad_document_id"]) for row in rows
                                   if row.get("cad_document_id") is not None})
        result = {"commit_id": logical_id, "branch_id": str(branch_id),
                  "branch_snapshot_id": snapshot_id, "item_ids": affected_ids,
                  "cad_document_ids": affected_cad_ids, "status": "Branched"}
        self.emit_project_event(
            "commit.pushed_to_branch", entity_type="COMMIT", entity_id=logical_id,
            payload=result, project_id=project_id,
        )
        return result

    def pending_commit_choices(self, user_id: int | None = None) -> list[dict]:
        """Return the current user's persisted Pending commit groups."""
        actor_id = int(user_id if user_id is not None else self.user_id)
        rows = self.commit_repository.get_by_status(
            "Pending", int(self.session.project_id)
        )
        grouped = {}
        for row in rows:
            if int(getattr(row, "designer", 0) or 0) != actor_id:
                continue
            commit_id = str(getattr(row, "commit_id", "") or "")
            group = grouped.setdefault(commit_id, {
                "commit_id": commit_id,
                "title": str(getattr(row, "title", "") or ""),
                "message": str(getattr(row, "message", "") or ""),
                "committed_at": str(getattr(row, "committed_at", "") or ""),
                "files": [],
            })
            filename = str(getattr(row, "filename", "") or "")
            if filename and filename not in group["files"]:
                group["files"].append(filename)
        return sorted(
            grouped.values(),
            key=lambda row: row.get("committed_at") or "",
            reverse=True,
        )

    @require_permission("commit")
    def withdraw_cad_submission(self, commit_id: str, reason: str = "") -> dict:
        """Withdraw the current user's CAD submission before approval; retain its files and locks."""
        result = self.commit_repository.withdraw_cad_submission(
            commit_id,
            int(self.session.project_id),
            int(self.session.user_id),
            reason,
        )
        self.emit_project_event(
            "cad.submission_withdrawn",
            entity_type="CAD_SUBMISSION",
            entity_id=result["commit_id"],
            project_id=result["project_id"],
            payload={
                "commit_id": result["commit_id"],
                "from_status": result["from_status"],
                "status": result["status"],
            },
        )
        return result

    @require_permission("merge")
    def revert_cad_submission(self, commit_id: str) -> dict:
        result = self.commit_repository.revert_cad_submission(
            commit_id, int(self.session.project_id), int(self.session.user_id),
            "Reverted from Workflow Review.",
        )
        self.emit_project_event(
            "cad.submission_reverted", entity_type="CAD_SUBMISSION",
            entity_id=result["commit_id"], project_id=result["project_id"], payload=result,
        )
        return result

    @require_permission("merge")
    def dismiss_approved_queue_entry(self, commit_id: str) -> dict:
        result = self.commit_repository.dismiss_approved_queue_entry(
            commit_id, int(self.session.project_id), int(self.session.user_id),
        )
        self.emit_project_event(
            "cad.approval_queue_dismissed", entity_type="CAD_SUBMISSION",
            entity_id=result["commit_id"], project_id=result["project_id"], payload=result,
        )
        return result

    @require_permission("merge")
    def reject_cad_submission(self, commit_id: str, reason: str) -> dict:
        """Reject a validated CAD submission with an audited reviewer reason."""
        result = self.commit_repository.reject_cad_submission(
            commit_id,
            int(self.session.project_id),
            int(self.session.user_id),
            reason,
        )
        self.emit_project_event(
            "cad.submission_rejected",
            entity_type="CAD_SUBMISSION",
            entity_id=result["commit_id"],
            project_id=result["project_id"],
            payload={
                "commit_id": result["commit_id"],
                "from_status": result["from_status"],
                "status": result["status"],
                "reason": result["reason"],
            },
        )
        return result

    @require_permission("validate")
    def return_submission_to_development(self, commit_id: str, reason: str, expected_snapshot=None) -> dict:
        result = self.commit_repository.return_submission_to_development(
            self.session.project_id, commit_id, self.session.user_id, reason, expected_snapshot,
        )
        self.emit_project_event(
            "commit.changes_requested", entity_type="COMMIT", entity_id=commit_id,
            project_id=result["project_id"], payload=result,
        )
        return result

    def prepare_cad_review_copy(self, commit_id: str, project_id: int, expected_snapshot=None) -> str:
        rows = self.commit_repository.get_rows_by_commit_id(str(commit_id), int(project_id))
        if not rows:
            raise ValueError("The selected submission could not be found.")
        project = self.project_service.get_project_by_id(int(project_id)) or {}
        working = project.get("working_directory")
        if not working:
            raise ValueError("The submission's project working directory is unavailable.")
        root = os.path.realpath(os.path.join(working, "commits"))
        snapshot = self.snapshot_service.verify_pending_snapshot(
            root, project_id, commit_id, rows, check_current=False,
        )
        if expected_snapshot is not None and snapshot["_snapshot_sha256"] != expected_snapshot:
            raise ValueError("A newer snapshot is available. Reopen the review to see its files.")
        folder = tempfile.mkdtemp(prefix="nexus-cad-review-")
        try:
            for filename in dict.fromkeys(os.path.basename(str(row["filename"])) for row in rows):
                record = snapshot[filename.casefold()]
                dest = os.path.join(folder, filename)
                safe_copy2(os.path.join(root, record["path"]), dest)
                if self._sha256(dest) != record["sha256"]:
                    raise ValueError("Could not make a verified review copy of " + filename)
        except Exception:
            safe_rmtree(folder)
            raise
        return folder


    def get_commit_history (self):
        project_id = self.session.project_id
        root_project_id = None
        try:
            proj = self.project_service.get_project_by_id(project_id) if project_id else None
            if isinstance(proj, dict):
                root_project_id = proj.get("root_project_id") or proj.get("id")
        except Exception:
            root_project_id = None

        if root_project_id:
            commits = self.commit_repository.get_all_commits_for_root(int(root_project_id))
        else:
            commits = self.commit_repository.get_all_commits(project_id)
        history = []
        for c in commits:
            designer = self.user_service.get_user_by_id(c.designer)
            checker = self.user_service.get_user_by_id(c.checked_by)
            compared_against_commit_id = None
            try:
                summary_obj = json.loads(c.step_diff_summary) if c.step_diff_summary else {}
                if isinstance(summary_obj, dict):
                    compared_against_commit_id = summary_obj.get("compared_against_commit_id")
            except Exception:
                compared_against_commit_id = None
            history.append({
                "id": c.id,
                "status": c.status,
                "filename": c.filename,
                "title": c.title,
                "project_id": c.project_id,
                "part_id": c.part_id,
                "cad_document_id": c.cad_document_id,
                "creo_file_version": c.creo_file_version,
                "type": c.type,
                "date": c.committed_at,
                "designed_by": designer.username if designer else "Unknown",
                "checked_by": checker.username if checker else "Unknown",
                "message": c.message,
                "commit_id": c.commit_id,
                "step_diff_status": c.step_diff_status,
                "step_diff_path": c.step_diff_path,
                "step_file_path": c.step_file_path,
                "step_prev_file_path": c.step_prev_file_path,
                "step_diff_summary": c.step_diff_summary,
                "compared_against_commit_id": compared_against_commit_id,
            })
        return history

    def get_commit_history_page(
        self, *, limit: int = 20, offset: int = 0,
        search: str = "", status: str = "all", include_summary: bool = False,
    ) -> dict:
        """Return one bounded page of history without hydrating the full log."""
        project_id = self.session.project_id
        if not project_id:
            return {"rows": [], "total": 0, "summary": None}

        root_project_id = None
        try:
            project = self.project_service.get_project_by_id(project_id)
            if isinstance(project, dict):
                root_project_id = project.get("root_project_id") or project.get("id")
        except Exception:
            root_project_id = None

        page = self.commit_repository.get_commit_history_page(
            int(root_project_id or project_id),
            limit=limit,
            offset=offset,
            search=search,
            status=status,
            include_summary=include_summary,
            root_family=bool(root_project_id),
        )
        history = []
        for row in page.get("rows") or []:
            compared_against_commit_id = None
            try:
                summary_obj = json.loads(row.get("step_diff_summary") or "{}")
                if isinstance(summary_obj, dict):
                    compared_against_commit_id = summary_obj.get("compared_against_commit_id")
            except Exception:
                pass
            history.append({
                "id": row.get("id"),
                "status": row.get("status"),
                "filename": row.get("filename"),
                "title": row.get("title"),
                "project_id": row.get("project_id"),
                "part_id": row.get("part_id"),
                "cad_document_id": row.get("cad_document_id"),
                "creo_file_version": row.get("creo_file_version"),
                "type": row.get("type"),
                "date": row.get("committed_at"),
                "designed_by": row.get("designer_username") or "Unknown",
                "checked_by": row.get("checker_username") or "Unknown",
                "message": row.get("message"),
                "commit_id": row.get("commit_id"),
                "step_diff_status": row.get("step_diff_status"),
                "step_diff_path": row.get("step_diff_path"),
                "step_file_path": row.get("step_file_path"),
                "step_prev_file_path": row.get("step_prev_file_path"),
                "step_diff_summary": row.get("step_diff_summary"),
                "compared_against_commit_id": compared_against_commit_id,
            })
        page["rows"] = history
        page["has_more"] = int(offset) + len(history) < int(page.get("total") or 0)
        page["next_offset"] = int(offset) + len(history)
        return page
    
    def get_pending_commits(self, own_only=False):
        all_commits = self.commit_repository.get_by_status("Pending", self.session.project_id)
        if own_only:
            commits = [c for c in all_commits if int(c.designer) == self.user_id]
        else:
            commits = all_commits

        commits_list = []
        for c in commits:
            designer = self.user_service.get_user_by_id(c.designer)
            checker = self.user_service.get_user_by_id(c.checked_by)
            commits_list.append({
                "id": c.id,
                "status": c.status,
                "filename": c.filename,
                "cad_document_id": c.cad_document_id,
                "creo_file_version": c.creo_file_version,
                "date": c.committed_at,
                "designed_by": designer.username if designer else "Unknown",
                "checked_by": checker.username if checker else "Unknown",
                "message": c.message
            })
        return commits_list
    
    def get_pending_commits_grouped(self, project_id, user_id=None, is_designer=False):
        all_commits = self.commit_repository.get_pending_and_validated_for_family(project_id)
       
        if is_designer:
            try:
                user_id_int = int(user_id) if user_id is not None else None
            except Exception:
                user_id_int = None
            if user_id_int is not None:
                def _designer_id(x):
                    try:
                        return int(getattr(x, "designer", None))
                    except Exception:
                        return None

                all_commits = [c for c in all_commits if _designer_id(c) == user_id_int]
        
        grouped = {}
        seen_files_by_group = {}
        project_directories = {}

        def commit_directory(commit):
            commit_project_id = getattr(commit, "project_id", None)
            if commit_project_id not in project_directories:
                try:
                    project = self.project_service.get_project_by_id(int(commit_project_id)) or {}
                    project_directories[commit_project_id] = str(
                        project.get("working_directory") or ""
                    ).strip()
                except Exception:
                    project_directories[commit_project_id] = ""
            working_dir = project_directories.get(commit_project_id) or ""
            username = str(getattr(commit, "username", "") or "").strip()
            title = str(getattr(commit, "title", "") or "").strip()
            logical_id = str(getattr(commit, "commit_id", "") or "").strip()
            if not working_dir or not username or not title or not logical_id:
                return ""
            return os.path.normpath(
                os.path.join(working_dir, "commits", username, f"{title}_{logical_id}")
            )

        for c in all_commits:
            key = (c.project_id, c.designer, c.commit_id)
            if key not in grouped:
                grouped[key] = {
                    "designer": c.designer,
                    "status": c.status,
                    "username": c.username,
                    "commit_id": c.commit_id,
                    "project_id": getattr(c, "project_id", None),
                    "title": c.title,
                    "date": c.committed_at,
                    "commit_dir": commit_directory(c),
                    "parts": [],
                    "related_issues": self.issue_service.issues_for_commit(c.commit_id),
                }
                seen_files_by_group[key] = set()
            file_label = str(getattr(c, "filename", "") or "")
            file_key = file_label.lower()
            if file_label and file_key not in seen_files_by_group.setdefault(key, set()):
                grouped[key]["parts"].append(file_label)
                seen_files_by_group[key].add(file_key)
        return list(grouped.values())

    def get_commit_group_details(self, commit_id: str, project_id: int | None = None) -> dict:
        rows = self.commit_repository.get_rows_by_commit_id(
            str(commit_id),
            int(project_id) if project_id is not None else None,
        )
        if not rows and project_id is not None:
            rows = self.commit_repository.get_rows_by_commit_id(str(commit_id))
        if not rows:
            return {"commit_id": str(commit_id), "files": [], "issues": []}

        first = rows[0]
        status_order = {
            "Superseded": 9, "Changes Requested": 8,
            "Withdrawn": 7, "Rejected": 6, "Reverted": 5,
            "Approved": 4, "Validated": 3, "Pending": 2, "Integrated": 1,
        }
        statuses = [str(r.get("status") or "") for r in rows]
        group_status = max(statuses, key=lambda s: status_order.get(s, 0)) if statuses else ""
        issues = self.issue_service.issues_for_commit(str(commit_id))
        for issue in issues:
            try:
                jira_links = self.issue_service.jira_links(int(issue.get("id")))
            except Exception:
                jira_links = []
            issue["jira_links"] = jira_links
            primary_jira = next((link for link in jira_links if link.get("jira_url")), jira_links[0] if jira_links else {})
            issue["jira_key"] = primary_jira.get("jira_key") or ""
            issue["jira_url"] = primary_jira.get("jira_url") or ""
        engineering_files = self.traceability_service.engineering_files_for_commit(str(commit_id))
        for item in engineering_files:
            self._resolve_engineering_file_path(item)
        validation_docs = self.traceability_service.validation_docs_for_commit(str(commit_id))
        for item in validation_docs:
            path = item.get("stored_path") or ""
            item["source_path"] = path
            item["exists"] = bool(path and safe_exists(path))
        if not engineering_files and not validation_docs:
            pending_items = self._pending_commit_attachments_for_commit(rows, str(commit_id))
            engineering_files = [
                item for item in pending_items
                if item.get("file_role") in {"exported_pdf", "exported_step"}
            ]
            validation_docs = [
                item for item in pending_items
                if item.get("file_role") not in {"exported_pdf", "exported_step"}
            ]
        review_project_id = int(first["project_id"])
        lifecycle_events = self.commit_repository.get_submission_lifecycle_events(str(commit_id), review_project_id)
        review_rounds, missing_review_files = self.commit_repository.get_review_rounds(review_project_id, commit_id)
        snapshot_sha256 = None
        if group_status in {"Pending", "Validated"}:
            try:
                snapshot_sha256 = self.snapshot_service.snapshot_identity(review_project_id, commit_id)
            except ValueError:
                pass
        return {
            "commit_id": str(commit_id),
            "title": first.get("title") or "",
            "message": first.get("message") or "",
            "status": group_status,
            "project_id": first.get("project_id"),
            "project_name": first.get("project_name") or "",
            "project_version_label": first.get("project_version_label") or "",
            "root_project_id": first.get("root_project_id"),
            "author": first.get("committed_by_name") or first.get("designer_name") or "",
            "designer": first.get("designer_name") or "",
            "checker": first.get("checked_by_name") or "",
            "committed_at": first.get("committed_at") or "",
            "merged_by": first.get("merged_by_name") or "",
            "merged_at": first.get("merged_at") or "",
            "merge_id": first.get("merge_id") or "",
            "merge_message": first.get("merge_message") or "",
            "approved_version": first.get("approved_version") or "",
            "pr_path": first.get("pr_path") or "",
            "signature": first.get("signature") or "",
            "last_snapshot": first.get("last_snapshot"),
            "snapshotted_in": first.get("snapshotted_in") or "",
            "files": rows,
            "issues": issues,
            "engineering_files": engineering_files,
            "validation_docs": validation_docs,
            "lifecycle_events": lifecycle_events,
            "review_rounds": review_rounds,
            "missing_review_files": missing_review_files,
            "review_snapshot_sha256": snapshot_sha256,
            "approval_needs_retry": group_status == "Approved"
            and self.commit_repository.approval_needs_retry(review_project_id, commit_id),
        }

    def _resolve_engineering_file_path(self, item: dict):
        if item.get("source_path"):
            item["exists"] = bool(safe_exists(item.get("source_path")))
            return
        version_id = item.get("resolved_version_id") or item.get("part_file_version_id")
        path = ""
        if version_id:
            try:
                version = self.part_file_service.repo.get_version_by_id(int(version_id))
                path = self.part_file_service.resolve_version_path(version) if version else ""
            except Exception:
                path = ""
        item["source_path"] = path
        item["exists"] = bool(path and safe_exists(path))

    def _pending_commit_attachments_for_commit(self, rows: list[dict], commit_id: str) -> list[dict]:
        if not rows:
            return []
        first = rows[0]
        title = first.get("title") or ""
        designer = first.get("designer_name") or first.get("committed_by_name") or ""
        project_id = first.get("project_id") or self.session.project_id
        if not title or not designer:
            return []
        try:
            project = self.project_service.get_project_by_id(int(project_id)) if project_id else None
            working_dir = (project or {}).get("working_directory", "") or ""
        except Exception:
            working_dir = ""
        if not working_dir:
            return []
        commit_folder_names = [f"{title}_{commit_id}"]
        safe_title = re.sub(r'[<>:"/\\|?*]', '_', title)
        if safe_title != title:
            commit_folder_names.append(f"{safe_title}_{commit_id}")
        manifest_path = ""
        for folder_name in commit_folder_names:
            candidate = os.path.join(
                working_dir,
                "commits",
                designer,
                folder_name,
                "_engineering_attachments",
                "manifest.json",
            )
            if safe_exists(candidate):
                manifest_path = candidate
                break
        if not safe_exists(manifest_path):
            return []
        try:
            with safe_open(manifest_path, "r", encoding="utf-8") as handle:
                manifest = json.load(handle) or {}
        except Exception:
            return []
        base_dir = os.path.dirname(os.path.dirname(manifest_path))
        result = []
        for idx, item in enumerate(manifest.get("attachments") or [], start=1):
            source_path = os.path.join(base_dir, item.get("stored_rel_path") or "")
            row = dict(item)
            row.update({
                "id": f"pending-{idx}",
                "commit_id": commit_id,
                "file_role": item.get("file_role") or "other",
                "original_filename": item.get("filename"),
                "stored_path": source_path,
                "source_path": source_path,
                "exists": bool(source_path and safe_exists(source_path)),
                "pending": True,
            })
            result.append(row)
        return result

    
    @require_permission("validate")
    @timed("commit.validate")
    def validate_commit(self, commit_id: int, project_id: int = None,
                        confirmed_issue_ids=None, rejected_issue_ids=None, validation_comment="",
                        expected_snapshot_sha256=None):
        effective_project_id = int(project_id) if project_id is not None else int(self.session.project_id)
        if effective_project_id != int(self.session.project_id):
            raise PermissionError("Switch to the submission's project version before validating.")
        rows = self.commit_repository.get_rows_by_commit_id(str(commit_id), effective_project_id)
        options = {}
        if rows and all(row.get("status") == "Pending" for row in rows):
            project = self.project_service.get_project_by_id(effective_project_id) or {}
            working = project.get("working_directory")
            if not working:
                raise ValueError("The submission's project working directory is unavailable.")
            snapshot = self.snapshot_service.verify_pending_snapshot(
                os.path.join(working, "commits"), effective_project_id, str(commit_id), rows,
            )
            digest = snapshot["_snapshot_sha256"]
            if expected_snapshot_sha256 is not None and expected_snapshot_sha256 != digest:
                raise ValueError("A newer snapshot is available. Reopen the review before validating.")
            options = {"snapshot_sha256": digest, "expected_row_ids": {int(row["id"]) for row in rows}}
        result = self.commit_repository.validate(
            commit_id,
            self.session.user_id,
            effective_project_id, **options,
        )
        if not result:
            raise ValueError("The Pending submission was not found; refresh and retry.")
        self.issue_service.validate_commit_issues(
            str(commit_id), confirmed_issue_ids or [], rejected_issue_ids or [], validation_comment
        )
        self.emit_project_event(
            "commit.validated",
            entity_type="COMMIT",
            entity_id=str(commit_id),
            payload={"commit_id": str(commit_id), "status": "Validated"},
            project_id=effective_project_id,
        )
        return result
