"""Authenticated localhost bridge used by the Creo J-Link client.

The Java client never opens the Nexus SQLite database. Every mutating request
is routed through the same domain services used by the desktop application so
checkout ownership, lifecycle, Item coordination, and audit rules remain
centralized in Nexus.
"""

from __future__ import annotations

import copy
import hmac
import json
import logging
import os
import re
import secrets
import socket
import tempfile
import threading
import time
from datetime import datetime, timezone
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import parse_qs, urlparse

from config import DB_NAME
from core.repositories.bom_children_repository import BomChildrenRepository
from core.repositories.bom_repository import BomRepository
from core.repositories.lock_repository import LockRepository
from core.repositories.permission_repository import PermissionRepository
from core.repositories.signature_repository import SignatureRepository
from core.integrations.creo_file_validation import is_native_creo_file
from core.integrations.creo_pending_review import is_pending_review_path, materialize_pending_review
from core.integrations.creo_formats import CreoFormatLibrary
from core.services.bom_service import BomService
from core.services.cad_workspace_service import CadWorkspaceService
from core.services.commit_service import CommitService
from core.services.pdm_service import PdmService
from core.services.project_service import ProjectService
from core.session_manager import SessionManager
from utils import is_creo_file, long_path, safe_isdir, safe_isfile, safe_listdir


API_VERSION = 1
MAX_REQUEST_BYTES = 1024 * 1024
STATUS_CACHE_MAX_AGE_SECONDS = max(
    1.0, float(os.environ.get("NEXUS_CREO_STATUS_CACHE_SECONDS", "30"))
)
_CAD_VERSION_RE = re.compile(r"\.(?:prt|asm|drw)\.(\d+)$", re.IGNORECASE)
logger = logging.getLogger(__name__)


def _utc_now() -> str:
    return datetime.now(timezone.utc).isoformat(timespec="seconds")


class BridgeApiError(Exception):
    def __init__(self, status: int, code: str, message: str, details=None):
        super().__init__(message)
        self.status = int(status)
        self.code = str(code)
        self.message = str(message)
        self.details = details


class CreoBridgeController:
    """Translate bridge requests into existing Nexus domain-service calls."""

    def __init__(
        self,
        *,
        session=None,
        project_service=None,
        permission_repo=None,
        bom_service_factory=None,
        workspace_service_factory=None,
        pdm_service_factory=None,
        commit_service_factory=None,
    ) -> None:
        self.session = session or SessionManager()
        self.project_service = project_service or ProjectService()
        self.permission_repo = permission_repo or PermissionRepository()
        self._bom_service_factory = bom_service_factory or self._build_bom_service
        self._workspace_service_factory = (
            workspace_service_factory or CadWorkspaceService
        )
        self._pdm_service_factory = pdm_service_factory or PdmService
        self._commit_service_factory = commit_service_factory or CommitService
        self._operation_lock = threading.RLock()
        self._service_lock = threading.RLock()
        self._workspace_service_instance = None
        self._pdm_service_instance = None
        self._status_cache_lock = threading.RLock()
        self._status_cache = {}

    @staticmethod
    def _build_bom_service() -> BomService:
        return BomService(
            BomRepository(),
            BomChildrenRepository(),
            LockRepository(),
            SignatureRepository(),
        )

    def dispatch(self, method: str, path: str, query: dict, body: dict):
        method = str(method or "").upper()
        path = "/" + str(path or "").strip("/")
        if method == "GET":
            return self._dispatch(method, path, query, body)
        self._clear_status_cache()
        try:
            return self._dispatch(method, path, query, body)
        finally:
            self._clear_status_cache()

    def _dispatch(self, method: str, path: str, query: dict, body: dict):
        if method == "GET" and path == "/api/v1/context":
            return self.context()
        if method == "GET" and path == "/api/v1/projects":
            return self.projects()
        if method == "GET" and path == "/api/v1/workspaces":
            self._require_session()
            return {"workspaces": self._workspace_service().list_workspaces()}
        if method == "POST" and path == "/api/v1/workspaces":
            self._require_session()
            workspace = self._workspace_service().create_workspace(
                str(body.get("name") or ""), str(body.get("description") or "")
            )
            return {"workspace": workspace}
        workspace_match = re.fullmatch(r"/api/v1/workspaces/([^/]+)/checkouts", path)
        if method == "GET" and workspace_match:
            return self.workspace_checkouts(workspace_match.group(1))
        if method == "GET" and path == "/api/v1/cad":
            return self.project_cad_documents()
        drawing_check = re.fullmatch(r"/api/v1/cad/(\d+)/drawing-check-reference", path)
        if method == "GET" and drawing_check:
            return self.drawing_check_reference(int(drawing_check.group(1)))
        if method == "GET" and path == "/api/v1/commits/pending":
            return self.pending_commits()
        if method == "POST" and path in {"/api/v1/commits/pending/retrieve", "/api/v1/commits/pending/open"}:
            return self.open_pending_commit(body)
        if method == "POST" and path == "/api/v1/checkin/plan":
            return self.checkin_plan(body)
        if method == "POST" and path == "/api/v1/checkin/output-targets":
            self._require_commit_permission()
            service = self._commit_service()
            eligible, unassociated = [], []
            for cad_id in body.get("cad_document_ids") or []:
                _user, _project, _row, document = self._document(int(cad_id))
                target = eligible if service._item_ids_for_cad_commit(document) else unassociated
                target.append(int(cad_id))
            return {"cad_document_ids": eligible, "unassociated_cad_document_ids": unassociated}
        if method == "GET" and path == "/api/v1/checkin/designers":
            return self.delegated_designers()
        if method == "POST" and path == "/api/v1/checkin/delegated":
            return self.delegated_checkin(body)
        if method == "POST" and path == "/api/v1/checkin/delegated/plan":
            return self.delegated_checkin(body, plan_only=True)
        if method == "POST" and path == "/api/v1/checkin/delegated/checkout":
            return self.delegated_checkin(body, checkout_only=True)
        if method == "POST" and path == "/api/v1/cad/register-new":
            return self.register_new_cad(body)
        if method == "POST" and path == "/api/v1/cad/structure/stage":
            return self.stage_cad_structure(body)
        if method == "POST" and path == "/api/v1/cad/structure/review":
            return self.review_cad_structure(body)
        if method == "POST" and path == "/api/v1/drawing-formats/sync":
            return self.sync_drawing_formats(body)
        if method == "GET" and path == "/api/v1/cad/resolve":
            values = query.get("file_name") or []
            file_name = values[0] if values else ""
            workspace_values = query.get("workspace_id") or []
            workspace_id = workspace_values[0] if workspace_values else ""
            return self.resolve_cad(file_name, workspace_id)

        match = re.fullmatch(
            r"/api/v1/cad/(\d+)(?:/(retrieve|checkout|checkin|undo|recover|history|revise|release|intent))?",
            path,
        )
        if match:
            cad_document_id = int(match.group(1))
            action = match.group(2)
            if method == "GET" and action is None:
                return {"cad": self.cad_status(cad_document_id)}
            if method == "POST" and action == "retrieve":
                return self.retrieve(cad_document_id, body)
            if method == "POST" and action == "checkout":
                return self.checkout(cad_document_id, body)
            if method == "POST" and action == "checkin":
                return self.checkin(cad_document_id, body)
            if method == "POST" and action == "undo":
                return self.undo_checkout(cad_document_id, body)
            if method == "POST" and action == "recover":
                return self.recover_checkout(cad_document_id, body)
            if method == "GET" and action == "history":
                return self.cad_history(cad_document_id)
            if method == "POST" and action == "revise":
                return self.revise(cad_document_id)
            if method == "POST" and action == "release":
                return self.release(cad_document_id)
            if method == "POST" and action == "intent":
                return self.edit_intent(cad_document_id, body)

        raise BridgeApiError(404, "route_not_found", "The bridge route was not found.")

    def _workspace_service(self) -> CadWorkspaceService:
        with self._service_lock:
            if self._workspace_service_instance is None:
                self._workspace_service_instance = self._workspace_service_factory()
            return self._workspace_service_instance

    def _pdm_service(self) -> PdmService:
        with self._service_lock:
            if self._pdm_service_instance is None:
                self._pdm_service_instance = self._pdm_service_factory()
            return self._pdm_service_instance

    def _clear_status_cache(self) -> None:
        with self._status_cache_lock:
            self._status_cache.clear()

    @staticmethod
    def _path_signature(path) -> tuple[int, int] | None:
        try:
            stat = os.stat(long_path(path))
        except (OSError, TypeError, ValueError):
            return None
        modified_ns = getattr(stat, "st_mtime_ns", int(stat.st_mtime * 1_000_000_000))
        return int(modified_ns), int(stat.st_size)

    def _status_source_signature(self, workspace_id: str) -> tuple:
        repo = getattr(self._pdm_service(), "repo", None)
        signature_provider = getattr(repo, "status_cache_signature", None)
        if callable(signature_provider):
            database = signature_provider()
        else:
            database_path = getattr(repo, "db_name", DB_NAME)
            database = self._path_signature(database_path)
        workspace = None
        service = self._workspace_service()
        signature = getattr(service, "metadata_signature", None)
        if workspace_id and callable(signature):
            try:
                workspace = signature(workspace_id)
            except (OSError, TypeError, ValueError):
                workspace = None
        return database, workspace

    def _bom_service(self) -> BomService:
        return self._bom_service_factory()

    def _commit_service(self) -> CommitService:
        return self._commit_service_factory()

    def _require_session(self) -> int:
        user_id = getattr(self.session, "user_id", None)
        if user_id is None:
            raise BridgeApiError(
                401, "login_required", "Sign in to Nexus before connecting Creo."
            )
        return int(user_id)

    def _require_project(self) -> tuple[int, int, dict]:
        user_id = self._require_session()
        project_id = getattr(self.session, "project_id", None)
        if project_id is None:
            raise BridgeApiError(
                409,
                "project_required",
                "Select a product and version in Nexus before using Creo.",
            )
        project = self.project_service.get_project_by_id(int(project_id)) or {}
        if not project:
            raise BridgeApiError(404, "project_not_found", "The active Nexus project was not found.")
        return user_id, int(project_id), dict(project)

    def _require_commit_permission(self) -> tuple[int, int, dict]:
        user_id, project_id, project = self._require_project()
        if not self.permission_repo.user_has_permission(
            user_id, "commit", project_id
        ):
            raise BridgeApiError(
                403,
                "permission_denied",
                "The current Nexus user cannot modify CAD in this project.",
            )
        return user_id, project_id, project

    def context(self) -> dict:
        logged_in = getattr(self.session, "user_id", None) is not None
        result = {
            "api_version": API_VERSION,
            "logged_in": bool(logged_in),
            "user": None,
            "project": None,
        }
        if not logged_in:
            return result
        result["user"] = {
            "id": int(self.session.user_id),
            "username": str(getattr(self.session, "username", "") or ""),
            "is_admin": bool(getattr(self.session, "is_admin", False)),
            "can_delegate_checkin": bool(
                getattr(self.session, "project_id", None) is not None
                and self.permission_repo.user_has_permission(
                    int(self.session.user_id), "merge", int(self.session.project_id)
                )
            ),
        }
        project_id = getattr(self.session, "project_id", None)
        if project_id is not None:
            project = self.project_service.get_project_by_id(int(project_id)) or {}
            if project:
                result["project"] = self._project_payload(project)
        return result

    def projects(self) -> dict:
        user_id = self._require_session()
        projects = self.project_service.get_projects_for_user(user_id) or []
        return {"projects": [self._project_payload(row) for row in projects]}

    @staticmethod
    def _project_payload(project: dict) -> dict:
        return {
            "id": int(project["id"]),
            "name": str(project.get("name") or ""),
            "product_number": str(project.get("product_number") or ""),
            "version_label": str(project.get("version_label") or ""),
            "working_directory": str(project.get("working_directory") or ""),
            "root_project_id": project.get("root_project_id"),
        }

    def _document(self, cad_document_id: int) -> tuple[int, int, dict, dict]:
        user_id, project_id, project = self._require_project()
        document = self._pdm_service().repo.get_cad_document(int(cad_document_id)) or {}
        if not document:
            raise BridgeApiError(404, "cad_not_found", "The CAD Document was not found.")
        if int(document.get("project_id") or 0) != project_id:
            raise BridgeApiError(
                409,
                "wrong_project",
                "The CAD Document does not belong to the active Nexus project.",
            )
        return user_id, project_id, project, dict(document)

    def _workspace(self, workspace_id: str) -> tuple[CadWorkspaceService, dict]:
        value = str(workspace_id or "").strip().lower()
        if not value:
            raise BridgeApiError(400, "workspace_required", "Select a Nexus CAD workspace.")
        service = self._workspace_service()
        workspace = service.get_workspace(value)
        if not workspace or not workspace.get("available"):
            raise BridgeApiError(
                404,
                "workspace_not_found",
                "The selected CAD workspace is not available for the current user on this machine.",
            )
        workspace_machine = str(workspace.get("machine_id") or "").strip()
        if workspace_machine and workspace_machine.casefold() != str(
            service.machine_id
        ).strip().casefold():
            raise BridgeApiError(
                409,
                "workspace_machine_mismatch",
                "The selected CAD workspace belongs to another machine.",
            )
        return service, workspace

    def _checkout_workspace_record(self, document: dict):
        """Return the service and registry row for a document's checkout workspace."""
        workspace_id = str(document.get("checkout_workspace_id") or "").strip().lower()
        service = self._workspace_service()
        if not workspace_id:
            return service, None
        try:
            return service, service.get_workspace(workspace_id)
        except Exception:
            # A malformed or removed legacy workspace identifier is stale state,
            # not a reason to make the CAD document permanently uncheckable.
            return service, None

    def _has_stale_owned_checkout(self, document: dict, user_id: int) -> bool:
        """Detect an owner's checkout whose managed workspace no longer exists."""
        owner = document.get("checked_out_by")
        if owner is None or int(owner) != int(user_id):
            return False
        _service, workspace = self._checkout_workspace_record(document)
        return not workspace or not workspace.get("available")

    def _recover_stale_owned_checkout(
        self, document: dict, user_id: int, *, note: str
    ) -> bool:
        """Release only a current user's checkout stranded by a missing workspace."""
        if not self._has_stale_owned_checkout(document, user_id):
            return False
        self._bom_service().undo_checkout_pdm_cad_document(
            int(document["id"]), note
        )
        return True

    @staticmethod
    def _workspace_conflict_message(document: dict) -> str:
        workspace_name = str(document.get("checkout_workspace_name") or "").strip()
        workspace_id = str(document.get("checkout_workspace_id") or "").strip()
        label = workspace_name or workspace_id or "an unmanaged workspace"
        return (
            "This CAD Document is checked out by you in another workspace "
            f"({label}). Undo the CAD checkout in that workspace before using it here."
        )

    def _status_payload(
        self, document: dict, *, local_workspace_id: str | None = None
    ) -> dict:
        user_id = self._require_session()
        owner = document.get("checked_out_by")
        owner_id = int(owner) if owner is not None else None
        workspace_id = str(document.get("checkout_workspace_id") or "").strip().lower()
        workspace_machine = str(
            document.get("checkout_workspace_machine_id") or ""
        ).strip()
        local_machine = socket.gethostname().strip() or "unknown-machine"
        workspace = None
        edit_intent = None
        intent_workspace_id = str(local_workspace_id or workspace_id).strip().lower()
        intent_workspace = None
        workspace_service = self._workspace_service()
        if workspace_id:
            try:
                workspace = workspace_service.get_workspace(workspace_id)
            except Exception:
                workspace = None
        if intent_workspace_id:
            try:
                intent_workspace = (
                    workspace
                    if intent_workspace_id == workspace_id
                    else workspace_service.get_workspace(intent_workspace_id)
                )
                if intent_workspace and hasattr(workspace_service, "get_edit_intent"):
                    edit_intent = workspace_service.get_edit_intent(
                        intent_workspace_id, int(document["id"])
                    )
            except Exception:
                intent_workspace = None
        checkout_workspace_available = bool(workspace and workspace.get("available"))
        checkout_recovery_available = bool(
            owner_id == user_id and not checkout_workspace_available
        )
        owned_here = bool(
            owner_id == user_id
            and workspace_id
            and workspace
            and workspace.get("available")
            and (not workspace_machine or workspace_machine.casefold() == local_machine.casefold())
        )
        if owner_id is None:
            checkout_state = "CHECKED_IN"
        elif owner_id == user_id:
            checkout_state = "CHECKED_OUT_BY_ME"
        else:
            checkout_state = "CHECKED_OUT_BY_OTHER"
        lifecycle = str(document.get("lifecycle_state") or "WIP").upper()
        can_commit = self.permission_repo.user_has_permission(
            user_id, "commit", int(document.get("project_id") or 0)
        )
        reason = ""
        if checkout_state == "CHECKED_OUT_BY_OTHER":
            reason = "Checked out by another Nexus user."
        elif checkout_state == "CHECKED_IN":
            reason = "Check out this CAD Document before saving changes."
        elif not workspace_id:
            reason = "The checkout is not assigned to a managed CAD workspace."
        elif not owned_here:
            reason = "The checkout belongs to another workspace or machine."
        elif not can_commit:
            reason = "The current Nexus user no longer has permission to modify CAD."
        payload = {
            "managed": True,
            "id": int(document["id"]),
            "project_id": int(document.get("project_id") or 0),
            "number": str(document.get("number") or ""),
            "name": str(document.get("name") or ""),
            "file_name": str(document.get("file_name") or ""),
            "latest_creo_file_name": str(document.get("latest_creo_file_name") or ""),
            "category": str(document.get("category") or ""),
            "revision": str(document.get("revision") or ""),
            "iteration": int(document.get("iteration") or 0),
            "lifecycle_state": lifecycle,
            "checkout_state": checkout_state,
            "checked_out_by": owner_id,
            "checked_out_by_username": str(
                document.get("checked_out_by_username") or ""
            ),
            "checkout_workspace_id": workspace_id or None,
            "checkout_workspace_name": str(
                document.get("checkout_workspace_name") or ""
            ),
            "checkout_workspace_machine_id": workspace_machine or None,
            "checkout_workspace_available": checkout_workspace_available,
            "checkout_recovery_available": checkout_recovery_available,
            "workspace_path": str(
                (workspace or intent_workspace or {}).get("path") or ""
            ) or None,
            "local_edit_intent": bool(edit_intent),
            "local_edit_intent_at": (
                str((edit_intent or {}).get("created_at") or "") or None
            ),
            "server_save_blocked": bool(edit_intent and not owned_here),
            "can_checkout": bool(
                can_commit and owner_id is None and lifecycle not in {"RELEASED", "OBSOLETE"}
            ),
            "can_modify": bool(can_commit and owned_here),
            "can_checkin": bool(can_commit and owned_here),
            "read_only_reason": reason,
        }
        payload["edit_conflicts"] = self._edit_conflicts(payload)
        return payload

    @staticmethod
    def _conflict_action(code: str, label: str) -> dict:
        return {"code": str(code), "label": str(label)}

    def _cad_conflict(
        self,
        document: dict,
        *,
        code: str,
        description: str,
        actions: list[dict],
        default_action: str,
        severity: str = "OVERRIDABLE",
        related_cad_document_ids=None,
    ) -> dict:
        cad_id = int(document.get("id") or 0)
        file_name = str(document.get("file_name") or "").strip()
        number = str(document.get("number") or "").strip()
        return {
            "id": f"{str(code).lower()}:{cad_id}",
            "code": str(code),
            "cad_document_id": cad_id,
            "object": file_name or number or str(cad_id),
            "name": str(document.get("name") or "").strip(),
            "number": number,
            "file_name": file_name,
            "revision": str(document.get("revision") or ""),
            "iteration": int(document.get("iteration") or 0),
            "description": str(description),
            "severity": str(severity),
            "overridable": str(severity).upper() == "OVERRIDABLE",
            "actions": list(actions or []),
            "default_action": str(default_action or "CANCEL"),
            "owner": str(document.get("checked_out_by_username") or ""),
            "workspace": str(document.get("checkout_workspace_name") or ""),
            "related_cad_document_ids": [
                int(value) for value in (related_cad_document_ids or [])
            ],
        }

    def _edit_conflicts(self, status: dict) -> list[dict]:
        if status.get("can_modify") or status.get("local_edit_intent"):
            return []
        readonly = self._conflict_action("MAKE_READ_ONLY", "Make Read-only")
        cancel = self._conflict_action("CANCEL", "Cancel")
        continue_local = self._conflict_action(
            "CONTINUE_LOCALLY", "Continue Locally"
        )
        checkout_state = str(status.get("checkout_state") or "")
        lifecycle = str(status.get("lifecycle_state") or "WIP").upper()
        if checkout_state == "CHECKED_OUT_BY_OTHER":
            owner = str(status.get("checked_out_by_username") or "another Nexus user")
            return [self._cad_conflict(
                status,
                code="CHECKED_OUT_BY_OTHER",
                description=(
                    f"The object is checked out by {owner}. Local changes can be kept, "
                    "but Nexus check-in remains blocked until you obtain the checkout."
                ),
                actions=[continue_local, readonly, cancel],
                default_action="MAKE_READ_ONLY",
            )]
        if checkout_state == "CHECKED_OUT_BY_ME":
            return [self._cad_conflict(
                status,
                code="OTHER_WORKSPACE",
                description=(
                    "The object is checked out by you in another workspace or machine. "
                    "Open the owning workspace before making managed changes."
                ),
                actions=[readonly, cancel],
                default_action="MAKE_READ_ONLY",
                severity="BLOCKING",
            )]
        if lifecycle == "RELEASED":
            return [self._cad_conflict(
                status,
                code="REVISION_REQUIRED",
                description=(
                    "The object is released and read-only. Create a new revision and "
                    "check it out before making managed changes."
                ),
                actions=[
                    self._conflict_action(
                        "REVISE_AND_CHECKOUT", "Revise and Check Out Now"
                    ),
                    continue_local,
                    readonly,
                    cancel,
                ],
                default_action="REVISE_AND_CHECKOUT",
            )]
        if lifecycle == "OBSOLETE":
            return [self._cad_conflict(
                status,
                code="OBSOLETE_OBJECT",
                description=(
                    "The object is obsolete. It cannot be checked out or checked in, "
                    "but a local-only modification may be kept."
                ),
                actions=[continue_local, readonly, cancel],
                default_action="MAKE_READ_ONLY",
            )]
        if not status.get("can_checkout"):
            return [self._cad_conflict(
                status,
                code="MODIFY_PERMISSION_REQUIRED",
                description=(
                    "The current Nexus user cannot check out this object. A local-only "
                    "change may be kept, but Nexus check-in remains blocked."
                ),
                actions=[continue_local, readonly, cancel],
                default_action="MAKE_READ_ONLY",
            )]
        return [self._cad_conflict(
            status,
            code="NOT_CHECKED_OUT",
            description="The object is read-only because it is not checked out.",
            actions=[
                self._conflict_action("CHECKOUT_NOW", "Check Out Now"),
                continue_local,
                readonly,
                cancel,
            ],
            default_action="CHECKOUT_NOW",
        )]

    @staticmethod
    def _workspace_manifest_entries(workspace_service, workspace_id: str) -> dict:
        loader = getattr(workspace_service, "load_manifest", None)
        if not callable(loader):
            return {}
        try:
            manifest = loader(str(workspace_id), required=False) or {}
        except (TypeError, ValueError):
            try:
                manifest = loader(str(workspace_id)) or {}
            except Exception:
                return {}
        return {
            int(key): dict(value or {})
            for key, value in (manifest.get("entries") or {}).items()
            if str(key).isdigit()
        }

    @staticmethod
    def _drawing_model_id(document: dict) -> int | None:
        if str(document.get("category") or "").upper() != "DRAWING":
            return None
        value = document.get("drawing_owner_cad_document_id")
        try:
            model_id = int(value)
        except (TypeError, ValueError):
            return None
        return model_id if model_id > 0 else None

    def _require_drawing_model_in_checkin_batch(
        self,
        document: dict,
        body: dict,
        user_id: int,
        workspace: dict,
        workspace_service,
        allow_published_model: bool = False,
        allow_omitted_model: bool = False,
    ) -> int | None:
        if str(document.get("category") or "").upper() != "DRAWING":
            return None
        model_id = self._drawing_model_id(document)
        if model_id is None:
            raise BridgeApiError(
                409,
                "drawing_model_not_bound",
                "The drawing cannot be checked in because it is not bound to a PRT or ASM CAD Document.",
            )
        batch_ids = set()
        for value in body.get("batch_cad_document_ids") or []:
            try:
                parsed = int(value)
            except (TypeError, ValueError):
                continue
            if parsed > 0:
                batch_ids.add(parsed)
        model = self._pdm_service().repo.get_cad_document(model_id) or {}
        if (model_id not in batch_ids and allow_omitted_model
                and int(model.get("project_id") or 0) == int(document["project_id"])
                and Path(str(model.get("file_name") or "")).suffix.casefold() in {".prt", ".asm"}):
            return model_id
        if model_id not in batch_ids and allow_published_model and self._has_published_drawing_model(document, model):
            return model_id
        if model_id not in batch_ids:
            raise BridgeApiError(
                409,
                "drawing_model_required",
                "A drawing cannot be checked in without its related PRT or ASM in the same check-in batch.",
                {"related_cad_document_id": model_id},
            )
        model_extension = Path(
            str(model.get("file_name") or "")
        ).suffix.casefold()
        if model_extension not in {".prt", ".asm"}:
            raise BridgeApiError(
                409,
                "drawing_model_not_bound",
                "A drawing must be related to a PRT or ASM CAD Document.",
                {"related_cad_document_id": model_id},
            )
        if not model or not self._checked_out_in_workspace(
            model, int(user_id), workspace, workspace_service
        ):
            raise BridgeApiError(
                409,
                "drawing_model_not_checkin_eligible",
                "The drawing's related model must be checked out by you in the same workspace.",
                {"related_cad_document_id": model_id},
            )
        return model_id

    def _has_published_drawing_model(self, drawing, model):
        return (
            Path(str(model.get("file_name") or "")).suffix.casefold() in {".prt", ".asm"}
            and self._commit_service().has_published_cad(model, int(drawing["project_id"]))
        )

    def _master_checkin_requested(self, body, user_id, project_id):
        if body.get("master_mode") is not True:
            return False
        if not self.permission_repo.user_has_permission(user_id, "merge", project_id):
            raise BridgeApiError(403, "permission_denied", "Only Master/Admin can proceed with Master Mode warnings.")
        return True

    def _workspace_baseline_changed(self, entry, document):
        if not entry:
            return False
        if (str(entry.get("baseline_cad_revision") or "") != str(document.get("revision") or "")
                or int(entry.get("baseline_cad_iteration") or 0) != int(document.get("iteration") or 0)):
            return True
        expected_hash = str(entry.get("baseline_sha256") or "").strip().casefold()
        if not expected_hash:
            return False
        approved = self._pdm_service().repo.get_current_cad_iteration(int(document["id"])) or {}
        approved_hash = str(approved.get("sha256") or "").strip().casefold()
        return bool(approved_hash and approved_hash != expected_hash)

    def _checkin_preflight_conflicts(
        self,
        cad_document_ids,
        workspace_service,
        workspace: dict,
        user_id: int,
        project_id: int,
        master_mode: bool = False,
        explicit_skips=(),
        review_dependencies: bool = False,
    ) -> list[dict]:
        selected_ids = set()
        for value in cad_document_ids or []:
            try:
                parsed = int(value)
            except (TypeError, ValueError):
                continue
            if parsed > 0:
                selected_ids.add(parsed)
        workspace_id = str(workspace.get("id") or "")
        entries = self._workspace_manifest_entries(workspace_service, workspace_id)
        try:
            local_rows = workspace_service.scan_workspace(
                workspace_id, int(project_id), int(user_id)
            )
        except Exception:
            local_rows = []
        local_by_id = {
            int(row.get("cad_document_id")): dict(row)
            for row in local_rows or []
            if row.get("cad_document_id") is not None
        }
        conflicts = []
        skip = self._conflict_action("SKIP_OBJECT", "Skip Object")
        cancel = self._conflict_action("CANCEL", "Cancel")
        for cad_id in sorted(selected_ids):
            document = self._pdm_service().repo.get_cad_document(int(cad_id)) or {}
            if not document:
                continue
            status = self._status_payload(document, local_workspace_id=workspace_id)
            if not status.get("can_checkin"):
                conflicts.append(self._cad_conflict(
                    status,
                    code="CHECKIN_NOT_ALLOWED",
                    description=(
                        str(status.get("read_only_reason") or "")
                        or "This object cannot be checked in from the selected workspace."
                    ),
                    actions=[skip, cancel],
                    default_action="CANCEL",
                    severity="BLOCKING",
                ))
                continue
            entry = entries.get(cad_id) or {}
            if not entry or cad_id not in local_by_id:
                conflicts.append(self._cad_conflict(
                    status,
                    code="WORKSPACE_CONTENT_MISSING",
                    description=(
                        "The managed workspace entry or its local Creo content is missing. "
                        "Retrieve the CAD Document into this workspace before check-in."
                    ),
                    actions=[skip, cancel],
                    default_action="CANCEL",
                    severity="BLOCKING",
                ))
                continue
            if self._workspace_baseline_changed(entry, document):
                conflicts.append(self._cad_conflict(
                    status,
                    code="OUT_OF_DATE",
                    description=(
                        "The server revision or iteration is newer than the workspace "
                        "baseline. Update the managed copy before check-in."
                    ),
                    actions=[skip, cancel],
                    default_action="CANCEL",
                    severity="BLOCKING",
                ))
                if not master_mode:
                    continue
            if str(document.get("category") or "").upper() == "DRAWING":
                drawing_model_id = self._drawing_model_id(document)
                if drawing_model_id is None:
                    conflicts.append(self._cad_conflict(
                        status,
                        code="DRAWING_MODEL_NOT_BOUND",
                        description=(
                            "The drawing is not bound to a PRT or ASM CAD Document. "
                            "Bind the related model before check-in."
                        ),
                        actions=[skip, cancel],
                        default_action="CANCEL",
                        severity="BLOCKING",
                    ))
                    continue
                if drawing_model_id not in selected_ids:
                    model = self._pdm_service().repo.get_cad_document(
                        drawing_model_id
                    ) or {}
                    model_status = (
                        self._status_payload(model, local_workspace_id=workspace_id)
                        if model else {}
                    )
                    can_add_model = bool(
                        drawing_model_id in entries
                        and drawing_model_id in local_by_id
                        and model_status.get("can_checkin")
                    )
                    can_checkout_model = bool(
                        drawing_model_id in local_by_id
                        and model_status.get("can_checkout")
                    )
                    actions = [skip, cancel]
                    default_action = "CANCEL"
                    severity = "BLOCKING"
                    description = (
                        "This drawing cannot be checked in without its related PRT or "
                        "ASM in the same check-in batch."
                    )
                    if can_add_model:
                        actions.insert(0, self._conflict_action(
                            "ADD_REQUIRED_OBJECTS", "Add Related Model"
                        ))
                        default_action = "ADD_REQUIRED_OBJECTS"
                        severity = "OVERRIDABLE"
                    elif can_checkout_model:
                        actions.insert(0, self._conflict_action(
                            "CHECKOUT_REQUIRED_MODEL", "Check Out Related Model"
                        ))
                        default_action = "CHECKOUT_REQUIRED_MODEL"
                        severity = "OVERRIDABLE"
                        description += (
                            " Check out the related model in this workspace to continue."
                        )
                    else:
                        description += (
                            " Retrieve and check out the related model in this workspace first."
                        )
                    conflicts.append(self._cad_conflict(
                        status,
                        code="DRAWING_MODEL_NOT_SELECTED",
                        description=description,
                        actions=actions,
                        default_action=default_action,
                        severity=severity,
                        related_cad_document_ids=[drawing_model_id],
                    ))
                    if not review_dependencies and (not master_mode or not self._has_published_drawing_model(document, model)):
                        continue
            dependency_ids = set(self._cad_dependency_ids(cad_id))
            drawing_owner_id = self._drawing_model_id(document)
            if drawing_owner_id is not None and (not review_dependencies or drawing_owner_id in selected_ids):
                dependency_ids.add(drawing_owner_id)
            if master_mode or review_dependencies:
                dependency_ids.difference_update(explicit_skips)
            missing = sorted({
                int(dependency_id)
                for dependency_id in dependency_ids
                if (int(dependency_id) not in entries or (review_dependencies and int(dependency_id) not in local_by_id))
                and (not master_mode or int(dependency_id) not in selected_ids)
            })
            if missing:
                conflicts.append(self._cad_conflict(
                    status,
                    code="MISSING_REQUIRED_DEPENDENCY",
                    description=(
                        "One or more required CAD dependencies are missing from this "
                        "workspace. Retrieve the complete managed structure before check-in."
                    ),
                    actions=[skip, cancel],
                    default_action="CANCEL",
                    severity="BLOCKING",
                    related_cad_document_ids=missing,
                ))
                if not master_mode and not review_dependencies:
                    continue
            modified_not_selected = []
            for dependency_id in sorted(dependency_ids):
                dependency_id = int(dependency_id)
                row = local_by_id.get(dependency_id) or {}
                dependency = self._pdm_service().repo.get_cad_document(dependency_id) or {}
                if (
                    dependency_id not in selected_ids
                    and bool(row.get("modified"))
                    and self._checked_out_in_workspace(
                        dependency, int(user_id), workspace, workspace_service
                    )
                ):
                    modified_not_selected.append(dependency_id)
            if modified_not_selected:
                conflicts.append(self._cad_conflict(
                    status,
                    code="MODIFIED_DEPENDENCY_NOT_SELECTED",
                    description=(
                        "Modified checked-out dependencies are not selected. Add them to "
                        "the check-in set or skip this parent object."
                    ),
                    actions=[
                        self._conflict_action(
                            "ADD_REQUIRED_OBJECTS", "Add Required Objects"
                        ),
                        skip,
                        cancel,
                    ],
                    default_action="ADD_REQUIRED_OBJECTS",
                    related_cad_document_ids=modified_not_selected,
                ))
        return conflicts

    @staticmethod
    def _checked_out_in_workspace(
        document: dict,
        user_id: int,
        workspace: dict,
        workspace_service: CadWorkspaceService,
    ) -> bool:
        owner = document.get("checked_out_by")
        checkout_workspace = str(
            document.get("checkout_workspace_id") or ""
        ).strip()
        checkout_machine = str(
            document.get("checkout_workspace_machine_id") or ""
        ).strip()
        return bool(
            owner is not None
            and int(owner) == int(user_id)
            and checkout_workspace
            and checkout_workspace.casefold()
            == str(workspace.get("id") or "").strip().casefold()
            and (
                not checkout_machine
                or checkout_machine.casefold()
                == str(workspace_service.machine_id).strip().casefold()
            )
        )

    def drawing_check_reference(self, cad_document_id: int) -> dict:
        user_id, project_id, _project, document = self._document(cad_document_id)
        if str(document.get("category") or "").upper() != "DRAWING":
            raise BridgeApiError(400, "drawing_required", "A managed drawing is required.")
        item_ids = self._commit_service()._item_ids_for_cad_commit(document)
        if len(item_ids) != 1:
            reason = ("The drawing is linked to multiple Nexus Items." if item_ids
                      else "The drawing has no linked Nexus Item.")
            return {"values": {}, "reason": reason}
        service = self._bom_service()
        part = service.bom_repo.get_by_id(item_ids[0])
        if part is None or int(part.project_id or 0) != project_id:
            return {"values": {}, "reason": "The linked Item is unavailable in the active project."}
        drawing_rev = service.part_file_repo.active_pdf_revisions_for_parts(item_ids).get(item_ids[0])
        owner_id = self._drawing_model_id(document)
        owner = self._pdm_service().repo.get_cad_document(owner_id) if owner_id else None
        bound_model = ""
        if owner and int(owner.get("project_id") or 0) == project_id:
            bound_model = str(owner.get("file_name") or "")
        fields = {
            "ITEM_NAME": part.name,
            "ITEM_NUMBER": part.part_number,
            "DRAWING_NUMBER": part.drawing_number,
            "AES_NUMBER": part.aes_number,
            "CAD_REV": part.cad_revision,
            "DRW_REV": drawing_rev,
            "ITEM_REV": part.revision,
            "MATERIAL": part.material,
            "WEIGHT": part.weight,
            "ITEM_TYPE": part.item_type,
            "ITEM_VIEW": part.item_view,
            "DEFAULT_UNIT": part.default_unit,
            "PROCUREMENT_SOURCE": part.procurement_source,
            "ASSEMBLY_MODE": part.assembly_mode,
            "CLASSIFICATION": part.classification,
            "LIFECYCLE_STATE": part.lifecycle_state,
            "STATUS": part.status,
            "NOTES": part.notes,
        }
        return {
            "user_id": user_id,
            "project_id": project_id,
            "item_id": part.id,
            "item_name": str(part.name or part.part_number or ""),
            "bound_model": bound_model,
            "values": {key: "" if value is None else str(value) for key, value in fields.items()},
        }

    def pending_commits(self) -> dict:
        user_id, project_id, _project = self._require_project()
        repository = self._commit_service().commit_repository
        groups = {}
        for row in repository.get_by_status("Pending", project_id):
            commit_id = str(row.commit_id or "")
            if not commit_id:
                continue
            owner_id = int(row.designer or 0)
            group = groups.setdefault(commit_id, {
                "commit_id": commit_id,
                "project_id": project_id,
                "title": str(row.title or ""),
                "message": str(row.message or ""),
                "owner": str(row.username or ""),
                "created": str(row.committed_at or ""),
                "read_only": owner_id != user_id,
                "files": [],
            })
            if row.filename and row.filename not in group["files"]:
                group["files"].append(row.filename)
        return {"commits": sorted(groups.values(), key=lambda row: row["created"], reverse=True)}

    def open_pending_commit(self, body: dict) -> dict:
        with self._operation_lock:
            user_id, project_id, project = self._require_project()
            requested_project_id = body.get("project_id")
            matches_project = (
                type(requested_project_id) in (int, float) and requested_project_id == project_id
            ) or (
                isinstance(requested_project_id, str) and requested_project_id.strip() == str(project_id)
            )
            if not matches_project:
                raise BridgeApiError(409, "project_changed", "The active project changed. Reopen Pending Commits.")
            _workspace_service, workspace = self._workspace(body.get("workspace_id"))
            commit_id = str(body.get("commit_id") or "").strip()
            files = body.get("files")
            if not isinstance(files, list) or not files or any(not isinstance(name, str) for name in files):
                raise BridgeApiError(400, "files_required", "Select one or more submitted CAD files.")
            service = self._commit_service()
            rows = service.commit_repository.get_rows_by_commit_id(commit_id, project_id)
            if not rows or any(row.get("status") != "Pending" for row in rows):
                raise BridgeApiError(409, "commit_changed", "This submission is no longer Pending. Reopen the list.")
            working = str(project.get("working_directory") or "").strip()
            if not safe_isdir(working):
                raise BridgeApiError(409, "project_directory_required", "The active project's Master directory is unavailable.")
            package = materialize_pending_review(
                working, project_id, commit_id, rows, files,
                service.snapshot_service, self._pdm_service().repo, service.commit_repository.db_name,
                workspace_path=workspace["path"], loaded_formats=self._loaded_formats(body),
            )
            return {
                **package, "commit_id": commit_id,
                "owner": str(rows[0].get("designer_name") or ""),
                "read_only": int(rows[0].get("designer") or 0) != user_id,
            }

    def _cad_dependency_ids(self, root_cad_document_id: int) -> list[int]:
        """Return each recursive managed assembly member once, parent first."""
        repo = self._pdm_service().repo
        root_id = int(root_cad_document_id)
        seen = {root_id}
        pending = [root_id]
        dependencies = []
        while pending:
            parent_id = pending.pop(0)
            for member in repo.list_cad_members(parent_id) or []:
                child_id = int(member["child_cad_document_id"])
                if child_id in seen:
                    continue
                seen.add(child_id)
                dependencies.append(child_id)
                pending.append(child_id)
        return dependencies

    def _materialize_cad_package(
        self,
        workspace_service: CadWorkspaceService,
        workspace: dict,
        root_cad_document_id: int,
        user_id: int,
        *,
        include_related_drawings: bool,
        include_dependencies: bool,
        preserve_local_changes: bool = False,
        loaded_formats=(),
    ) -> tuple[list[dict], list[int]]:
        """Copy a root model and its controlled dependency closure safely."""
        pdm = self._pdm_service()
        document_ids = [int(root_cad_document_id)]
        if include_dependencies:
            document_ids.extend(self._cad_dependency_ids(root_cad_document_id))

        materialized = []
        materialized_ids = set()
        dependency_ids = document_ids[1:]
        expected_project_id = None
        for document_id in document_ids:
            if document_id in materialized_ids:
                continue
            document = pdm.repo.get_cad_document(document_id) or {}
            if not document:
                raise BridgeApiError(
                    404,
                    "cad_dependency_not_found",
                    f"CAD dependency {document_id} was not found.",
                )
            document_project_id = int(document.get("project_id") or 0)
            if expected_project_id is None:
                expected_project_id = document_project_id
            elif document_project_id != expected_project_id:
                raise BridgeApiError(
                    409,
                    "cross_project_dependency",
                    "A CAD assembly dependency belongs to another Nexus project.",
                    {"cad_document_id": document_id},
                )
            editable = self._checked_out_in_workspace(
                document, user_id, workspace, workspace_service
            )
            copied = workspace_service.materialize_cad_document_package(
                workspace["id"],
                document_id,
                preserve_existing=False,
                preserve_local_changes=(
                    bool(preserve_local_changes)
                    and document_id == int(root_cad_document_id)
                ),
                include_related_drawings=(
                    include_related_drawings
                    and document_id == int(root_cad_document_id)
                ),
                editable=editable,
                loaded_formats=loaded_formats,
            )
            for row in copied:
                copied_id = int(row["cad_document_id"])
                if copied_id not in materialized_ids:
                    materialized.append(row)
                    materialized_ids.add(copied_id)
        return materialized, dependency_ids

    def resolve_cad(self, file_name: str, workspace_id: str = "") -> dict:
        user_id = self._require_session()
        project_id = getattr(self.session, "project_id", None)
        if project_id is None:
            raise BridgeApiError(
                409,
                "project_required",
                "Select a product and version in Nexus before using Creo.",
            )
        project_id = int(project_id)
        clean_name = CadWorkspaceService.logical_name(str(file_name or ""))
        if not clean_name:
            raise BridgeApiError(400, "file_name_required", "A Creo file name is required.")
        clean_workspace_id = str(workspace_id or "").strip().lower()
        cache_key = (
            int(user_id),
            project_id,
            clean_workspace_id,
            clean_name.casefold(),
        )
        signature = self._status_source_signature(clean_workspace_id)
        now = time.monotonic()
        with self._status_cache_lock:
            cached = self._status_cache.get(cache_key)
            if (
                cached
                and cached["signature"] == signature
                and now - float(cached["created_at"]) <= STATUS_CACHE_MAX_AGE_SECONDS
            ):
                return copy.deepcopy(cached["payload"])

        def load_payload() -> dict:
            self._require_project()
            document = self._pdm_service().repo.get_cad_document_by_file(
                project_id, clean_name
            )
            if not document:
                return {"cad": {"managed": False, "file_name": clean_name}}
            return {"cad": self._status_payload(
                dict(document), local_workspace_id=clean_workspace_id
            )}

        payload = load_payload()
        final_signature = self._status_source_signature(clean_workspace_id)
        if final_signature != signature:
            signature = final_signature
            payload = load_payload()
            final_signature = self._status_source_signature(clean_workspace_id)
        if final_signature == signature:
            with self._status_cache_lock:
                self._status_cache[cache_key] = {
                    "created_at": time.monotonic(),
                    "signature": final_signature,
                    "payload": copy.deepcopy(payload),
                }
        return payload

    def cad_status(self, cad_document_id: int) -> dict:
        _user_id, _project_id, _project, document = self._document(cad_document_id)
        return self._status_payload(document)

    def cad_history(self, cad_document_id: int) -> dict:
        """Return the append-only checkout history for a project CAD Document."""
        _user_id, _project_id, _project, document = self._document(cad_document_id)
        history = self._pdm_service().cad_checkout_history(int(cad_document_id))
        return {
            "cad": self._status_payload(document),
            "history": [dict(row) for row in history or []],
        }

    def revise(self, cad_document_id: int) -> dict:
        """Create the next CAD revision only when no working copy is active."""
        with self._operation_lock:
            self._require_commit_permission()
            _user_id, _project_id, _project, document = self._document(cad_document_id)
            if document.get("checked_out_by") is not None:
                raise BridgeApiError(
                    409,
                    "checkout_active",
                    "Check in or undo the active CAD checkout before creating a revision.",
                )
            result = self._bom_service().revise_pdm_cad_document(int(cad_document_id))
            return {"revision": result, "cad": self.cad_status(cad_document_id)}

    def release(self, cad_document_id: int) -> dict:
        """Promote a checked-in CAD Document through the Nexus lifecycle."""
        with self._operation_lock:
            self._require_commit_permission()
            _user_id, _project_id, _project, document = self._document(cad_document_id)
            if document.get("checked_out_by") is not None:
                raise BridgeApiError(
                    409,
                    "checkout_active",
                    "Check in or undo the active CAD checkout before releasing it.",
                )
            result = self._bom_service().release_pdm_cad_document(int(cad_document_id))
            return {"release": result, "cad": self.cad_status(cad_document_id)}

    def project_cad_documents(self) -> dict:
        _user_id, project_id, _project = self._require_project()
        rows = self._pdm_service().list_cad_documents(
            int(project_id),
            include_related_drawings=True,
            include_legacy_fallback=True,
        )
        documents = []
        for row in rows or []:
            payload = self._status_payload(dict(row))
            payload["related_drawings"] = [
                {
                    "id": int(drawing["id"]),
                    "file_name": str(drawing.get("file_name") or ""),
                    "name": str(drawing.get("name") or ""),
                    "number": str(drawing.get("number") or ""),
                    "revision": str(drawing.get("revision") or ""),
                    "iteration": int(drawing.get("iteration") or 0),
                    "lifecycle_state": str(drawing.get("lifecycle_state") or ""),
                    "checked_out_by_username": str(
                        drawing.get("checked_out_by_username") or ""
                    ),
                }
                for drawing in (row.get("related_drawings") or [])
                if str(drawing.get("category") or "").upper() == "DRAWING"
                and drawing.get("id") is not None
            ]
            documents.append(payload)
        documents.sort(
            key=lambda row: (
                str(row.get("category") or ""),
                str(row.get("file_name") or "").casefold(),
                int(row.get("id") or 0),
            )
        )
        return {"cad_documents": documents}

    def workspace_checkouts(self, workspace_id: str) -> dict:
        user_id, project_id, _project = self._require_project()
        workspace_service, workspace = self._workspace(workspace_id)
        rows = self._pdm_service().repo.list_checked_out_cad_by_workspace(
            str(workspace["id"])
        )
        documents = [
            self._status_payload(dict(row))
            for row in rows or []
            if int(row.get("project_id") or 0) == int(project_id)
        ]
        return {
            "workspace": workspace,
            "cad_documents": documents,
            "local_files": workspace_service.scan_workspace(
                str(workspace["id"]), int(project_id), int(user_id)
            ),
        }

    def retrieve(self, cad_document_id: int, body: dict) -> dict:
        with self._operation_lock:
            user_id, _project_id, _project, document = self._document(cad_document_id)
            workspace_service, workspace = self._workspace(body.get("workspace_id"))
            drawing_id = body.get("drawing_id")
            if drawing_id not in (None, ""):
                drawing_id = int(drawing_id)
                if str(document.get("category") or "").upper() == "DRAWING":
                    raise BridgeApiError(
                        400, "drawing_owner_required",
                        "Select the related model when retrieving a drawing.",
                    )
                related_drawings = self._pdm_service().repo.list_related_drawings(
                    int(cad_document_id)
                ) or []
                drawing = next((
                    row for row in related_drawings
                    if int(row.get("id") or 0) == drawing_id
                ), None)
                if drawing is None:
                    raise BridgeApiError(
                        409, "drawing_not_related",
                        "The selected drawing is no longer related to this CAD model.",
                        {"cad_document_id": int(cad_document_id), "drawing_id": drawing_id},
                    )
                editable = self._checked_out_in_workspace(
                    drawing, user_id, workspace, workspace_service
                )
                files = workspace_service.materialize_cad_document_package(
                    str(workspace["id"]),
                    drawing_id,
                    preserve_existing=True,
                    include_related_drawings=False,
                    editable=editable,
                    loaded_formats=self._loaded_formats(body),
                )
                return {
                    "workspace": workspace,
                    "files": files,
                    "root_path": files[0]["path"] if files else None,
                    "dependency_document_ids": [],
                    "cad": self.cad_status(drawing_id),
                    "retrieved_for_cad": self.cad_status(cad_document_id),
                }
            owner = document.get("checked_out_by")
            checked_out_here = self._checked_out_in_workspace(
                document, user_id, workspace, workspace_service
            )
            if owner is not None and int(owner) == user_id and not checked_out_here:
                if not self._recover_stale_owned_checkout(
                    document,
                    user_id,
                    note="Recovered stale checkout before Creo retrieve",
                ):
                    raise BridgeApiError(
                        409,
                        "workspace_conflict",
                        self._workspace_conflict_message(document),
                    )
            files, dependency_ids = self._materialize_cad_package(
                workspace_service,
                workspace,
                int(cad_document_id),
                user_id,
                include_related_drawings=bool(body.get("include_drawings", True)),
                include_dependencies=bool(body.get("include_dependencies", True)),
                loaded_formats=self._loaded_formats(body),
            )
            return {
                "workspace": workspace,
                "files": files,
                "root_path": files[0]["path"] if files else None,
                "dependency_document_ids": dependency_ids,
                "cad": self.cad_status(cad_document_id),
            }

    def checkout(self, cad_document_id: int, body: dict) -> dict:
        with self._operation_lock:
            _user_id, _project_id, _project = self._require_commit_permission()
            _uid, _pid, _project_row, document = self._document(cad_document_id)
            workspace_service, workspace = self._workspace(body.get("workspace_id"))
            self._recover_stale_owned_checkout(
                document,
                int(_user_id),
                note="Recovered stale checkout before Creo checkout",
            )
            bom_service = self._bom_service()
            revision_candidates = [document]
            if str(document.get("category") or "").upper() != "DRAWING":
                revision_candidates.extend(
                    self._pdm_service().repo.list_related_drawings(
                        int(cad_document_id)
                    )
                    or []
                )
            released_documents = [
                row
                for row in revision_candidates
                if str(row.get("lifecycle_state") or "").upper() == "RELEASED"
            ]
            if released_documents and not bool(body.get("revise_released")):
                labels = ", ".join(
                    str(row.get("file_name") or row.get("number") or row["id"])
                    for row in released_documents
                )
                raise BridgeApiError(
                    409,
                    "cad_revision_required",
                    "Create the next CAD revision before checkout for: " + labels,
                    {"cad_document_ids": [int(row["id"]) for row in released_documents]},
                )
            revised_documents = [
                bom_service.revise_pdm_cad_document(int(row["id"]))
                for row in released_documents
            ]

            descriptor = workspace_service.checkout_descriptor(workspace["id"])
            revision_codes = body.get("released_item_revision_codes") or {}
            revision_codes = {
                int(key): str(value or "") for key, value in revision_codes.items()
            }
            checked_out = False
            try:
                result = bom_service.checkout_pdm_cad_document(
                    int(cad_document_id),
                    released_item_revision_code=(
                        str(body.get("released_item_revision_code") or "").strip() or None
                    ),
                    released_item_revision_codes=revision_codes,
                    explicit_item_checkout=True,
                    **descriptor,
                )
                checked_out = True
                files, dependency_ids = self._materialize_cad_package(
                    workspace_service,
                    workspace,
                    int(cad_document_id),
                    int(_user_id),
                    include_related_drawings=bool(body.get("include_drawings", True)),
                    include_dependencies=bool(body.get("include_dependencies", True)),
                    preserve_local_changes=bool(body.get("preserve_local_changes", False)),
                    loaded_formats=self._loaded_formats(body),
                )
            except Exception:
                if checked_out:
                    try:
                        bom_service.undo_checkout_pdm_cad_document(
                            int(cad_document_id), "Creo workspace materialization failed"
                        )
                    except Exception:
                        pass
                raise
            return {
                "checkout": result,
                "revised": revised_documents[0] if revised_documents else None,
                "revised_documents": revised_documents,
                "workspace": workspace,
                "files": files,
                "root_path": files[0]["path"] if files else None,
                "dependency_document_ids": dependency_ids,
                "cad": self.cad_status(cad_document_id),
            }

    def _workspace_source_path(
        self,
        workspace_service: CadWorkspaceService,
        workspace: dict,
        document: dict,
        requested_path: str,
    ) -> Path:
        workspace_root = Path(str(workspace["path"])).resolve()
        if requested_path:
            candidate = Path(str(requested_path)).expanduser().resolve()
            try:
                candidate.relative_to(workspace_root)
            except ValueError:
                raise BridgeApiError(
                    400,
                    "invalid_source_path",
                    "The check-in file must be inside the checkout workspace.",
                )
            candidates = [candidate]
        else:
            logical = workspace_service.logical_name(document.get("file_name") or "").casefold()
            candidates = [
                path for path in (workspace_root / name for name in safe_listdir(workspace_root))
                if safe_isfile(path)
                and workspace_service.logical_name(path.name).casefold() == logical
                and (
                    _CAD_VERSION_RE.search(path.name)
                    or re.search(r"\.(?:prt|asm|drw)$", path.name, re.IGNORECASE)
                )
            ]

            def creo_version(path: Path) -> int:
                match = _CAD_VERSION_RE.search(path.name)
                return int(match.group(1)) if match else 0

            candidates.sort(
                key=lambda path: (
                    creo_version(path),
                    path.name.casefold(),
                ),
                reverse=True,
            )
        if not candidates or not safe_isfile(candidates[0]):
            raise BridgeApiError(404, "source_not_found", "No saved Creo file was found for check-in.")
        candidate = candidates[0]
        if is_pending_review_path(candidate):
            raise BridgeApiError(409, "review_copy", "Pending review copies cannot be checked in. Use the CAD checkout file.")
        expected = workspace_service.logical_name(document.get("file_name") or "").casefold()
        if workspace_service.logical_name(candidate.name).casefold() != expected:
            raise BridgeApiError(
                400,
                "wrong_source_file",
                "The selected file does not match the checked-out CAD Document.",
            )
        return candidate

    def register_new_cad(self, body: dict) -> dict:
        """Register and check out a new native model selected from this workspace."""
        with self._operation_lock:
            user_id, project_id, _project = self._require_commit_permission()
            workspace_service, workspace = self._workspace(body.get("workspace_id"))
            files = body.get("files")
            if not isinstance(files, list):
                files = [body]
            if not files or len(files) > 50:
                raise BridgeApiError(
                    400,
                    "new_cad_source_required",
                    "Select between one and 50 new PRT/ASM/DRW files.",
                )
            workspace_root = Path(str(workspace["path"])).resolve()
            scanned = workspace_service.scan_workspace(
                str(workspace["id"]), int(project_id), int(user_id)
            )
            pdm_service = self._pdm_service()
            prepared = []
            seen_names = set()
            for item in files:
                if not isinstance(item, dict):
                    raise BridgeApiError(
                        400, "invalid_new_cad_file", "Invalid new CAD selection."
                    )
                requested_name = Path(
                    str(item.get("filename") or "").replace("\\", "/")
                ).name.strip()
                requested_path = str(item.get("path") or "").strip()
                if not requested_name or not requested_path:
                    raise BridgeApiError(
                        400, "new_cad_source_required",
                        "Choose new PRT/ASM files from this workspace.",
                    )
                original_path = Path(requested_path).expanduser()
                if original_path.is_symlink():
                    raise BridgeApiError(
                        400, "invalid_source_path",
                        "Symbolic links cannot be registered as new CAD files.",
                    )
                source = original_path.resolve()
                if source.parent != workspace_root or source.name != requested_name:
                    raise BridgeApiError(
                        400, "invalid_source_path",
                        "New CAD files must be selected directly from this Nexus workspace.",
                    )
                if not safe_isfile(source):
                    raise BridgeApiError(404, "source_not_found", "A selected new CAD file is unavailable.")
                logical_name = workspace_service.logical_name(source.name)
                extension = Path(logical_name).suffix.casefold()
                if extension not in {".prt", ".asm", ".drw"}:
                    raise BridgeApiError(
                        400, "unsupported_new_cad_type",
                        "Only new native PRT, ASM, and DRW documents can be registered from Creo check-in.",
                    )
                candidate = next((row for row in scanned
                                  if str(row.get("path") or "")
                                  and Path(row["path"]).resolve() == source
                                  and row.get("cad_document_id") is None), None)
                if not candidate:
                    raise BridgeApiError(
                        409, "new_cad_candidate_changed",
                        "A selected file is no longer an unregistered workspace candidate. Refresh the check-in list.",
                    )
                if candidate.get("status") == "INVALID_NATIVE_FILE" or not is_native_creo_file(
                    source, extension
                ):
                    raise BridgeApiError(
                        400, "invalid_native_creo_file",
                        f"{source.name} does not have a valid Creo native header for its extension.",
                    )
                clean_name = workspace_service.logical_name(source.name)
                key = clean_name.casefold()
                if key in seen_names:
                    raise BridgeApiError(409, "duplicate_new_cad_selection", f"{clean_name} was selected more than once.")
                seen_names.add(key)
                existing = pdm_service.repo.get_cad_document_by_file(int(project_id), clean_name)
                if existing:
                    raise BridgeApiError(
                        409, "cad_already_registered",
                        f"{clean_name} already exists in Nexus. Retrieve or check out that CAD Document instead of registering a second one.",
                        {"cad_document_id": int(existing["id"])},
                    )
                drawing_models = []
                if extension == ".drw":
                    raw_models = item.get("drawing_models")
                    if not isinstance(raw_models, list):
                        raw_models = []
                    drawing_models = sorted({
                        workspace_service.logical_name(str(value)).casefold()
                        for value in raw_models if str(value or "").strip()
                    })
                    if len(drawing_models) != 1:
                        raise BridgeApiError(
                            409, "drawing_primary_model_required",
                            f"{clean_name} must reference exactly one PRT or ASM before it can be registered.",
                        )
                prepared.append({
                    "candidate": candidate,
                    "source": source,
                    "clean_name": clean_name,
                    "extension": extension,
                    "drawing_models": drawing_models,
                })

            created = []
            bom_service = self._bom_service()
            try:
                prepared_by_name = {item["clean_name"].casefold(): item for item in prepared}
                creation_order = sorted(prepared, key=lambda item: item["extension"] == ".drw")
                for item in creation_order:
                    owner_id = None
                    if item["extension"] == ".drw":
                        owner_name = item["drawing_models"][0]
                        owner_item = prepared_by_name.get(owner_name)
                        owner_id = owner_item.get("cad_id") if owner_item else None
                        if owner_item and owner_item["extension"] not in {".prt", ".asm"}:
                            raise BridgeApiError(
                                409, "drawing_model_invalid",
                                f"{owner_name} is not a PRT or ASM CAD model.",
                            )
                        if owner_id is None:
                            owner = pdm_service.repo.get_cad_document_by_file(
                                int(project_id), owner_name
                            )
                            if owner and Path(
                                str(owner.get("file_name") or "")
                            ).suffix.casefold() not in {".prt", ".asm"}:
                                raise BridgeApiError(
                                    409, "drawing_model_invalid",
                                    f"{owner_name} is not a PRT or ASM CAD model.",
                                )
                            owner_id = int(owner["id"]) if owner else None
                        if owner_id is None:
                            raise BridgeApiError(
                                409, "drawing_model_required",
                                f"Register or select the related model {owner_name} with {item['clean_name']}.",
                            )
                    cad_id = pdm_service.create_cad_document(
                        int(project_id),
                        number=item["clean_name"],
                        name=Path(item["clean_name"]).stem,
                        file_name=item["clean_name"],
                        category=(
                            "ASSEMBLY" if item["extension"] == ".asm"
                            else "DRAWING" if item["extension"] == ".drw"
                            else "COMPONENT"
                        ),
                        authoring_application="CREO",
                        document_type="CAD_DOCUMENT",
                        drawing_owner_cad_document_id=owner_id,
                    )
                    created.append({"id": int(cad_id), "checked_out": False})
                    bom_service.checkout_pdm_cad_document(
                        int(cad_id),
                        explicit_item_checkout=True,
                        **workspace_service.checkout_descriptor(str(workspace["id"])),
                    )
                    created[-1]["checked_out"] = True
                    item["cad_id"] = int(cad_id)
                    item["local_entry"] = workspace_service.materialize_cad_document(
                        str(workspace["id"]),
                        int(cad_id),
                        preserve_existing=True,
                        source_path=item["source"],
                        editable=True,
                    )
            except Exception:
                for created_item in reversed(created):
                    if created_item["checked_out"]:
                        try:
                            bom_service.undo_checkout_pdm_cad_document(
                                created_item["id"],
                                "Rollback failed new Creo CAD registration",
                            )
                        except Exception:
                            logger.exception(
                                "Could not release failed new CAD checkout %s",
                                created_item["id"],
                            )
                    try:
                        workspace_service.release_cad_document(
                            str(workspace["id"]), created_item["id"]
                        )
                    except Exception:
                        logger.exception(
                            "Could not remove failed new CAD workspace entry %s",
                            created_item["id"],
                        )
                    try:
                        pdm_service.delete_cad_document(created_item["id"])
                    except Exception:
                        logger.exception(
                            "Could not remove failed new CAD registration %s",
                            created_item["id"],
                        )
                raise
            registered = []
            for item in prepared:
                document = pdm_service.repo.get_cad_document(item["cad_id"]) or {}
                registered.append({
                    "cad": self._status_payload(
                        document, local_workspace_id=str(workspace["id"])
                    ),
                    "local_file": {
                        **item["candidate"],
                        "cad_document_id": item["cad_id"],
                        "status": "READY",
                        "selectable": True,
                        "detail": "New CAD Document registered and checked out for this workspace.",
                        "manifest_entry": item["local_entry"],
                    },
                })
            return {"registered": registered}

    def stage_cad_structure(self, body: dict) -> dict:
        """Attach synchronous Creo relationship metadata to its Pending commit."""
        with self._operation_lock:
            user_id, project_id, _project = self._require_commit_permission()
            commit_id = str(body.get("commit_id") or "").strip()
            required_ids = []
            commit_service = self._commit_service()
            for value in body.get("cad_document_ids") or []:
                try:
                    cad_id = int(value)
                except (TypeError, ValueError):
                    continue
                if cad_id > 0 and cad_id not in required_ids:
                    required_ids.append(cad_id)
            if not commit_id or not required_ids:
                raise BridgeApiError(
                    400, "cad_structure_commit_required",
                    "A Pending commit and its CAD Documents are required to stage Creo structure metadata.",
                )
            for cad_id in required_ids:
                document = self._pdm_service().repo.get_cad_document(cad_id) or {}
                if int(document.get("project_id") or 0) != int(project_id):
                    raise BridgeApiError(404, "cad_not_found", "A selected CAD Document is not in this project.")
                filename = commit_service._clean_creo_file_name(
                    str(document.get("file_name") or "")
                )
                rows = commit_service.commit_repository.get_pending_rows_by_base_filename(
                    filename, int(project_id)
                )
                if not any(str(row.get("commit_id") or "") == commit_id for row in rows or []):
                    raise BridgeApiError(
                        409, "cad_not_in_pending_commit",
                        f"{filename} is not staged in Pending commit {commit_id}.",
                    )
            try:
                from core.services.cad_structure_sync_service import CadStructureSyncService
                service = CadStructureSyncService(self._pdm_service().db_name)
                result = service.stage_pending_commit(
                    commit_id, int(project_id), int(user_id), required_ids,
                    body.get("structure"),
                )
                from core.services.commit_snapshot_service import CommitSnapshotService
                CommitSnapshotService(self._pdm_service().db_name).record_pending_structure(
                    int(project_id), commit_id, int(user_id)
                )
            except (ValueError, PermissionError) as exc:
                raise BridgeApiError(409, "cad_structure_conflict", str(exc)) from exc
            return result

    def review_cad_structure(self, body: dict) -> dict:
        """Return the approved dependency versions and relationship diff for Creo review."""
        with self._operation_lock:
            user_id, project_id, _project = self._require_commit_permission()
            cad_ids = []
            for value in body.get("cad_document_ids") or []:
                try:
                    cad_id = int(value)
                except (TypeError, ValueError):
                    continue
                if cad_id > 0 and cad_id not in cad_ids:
                    cad_ids.append(cad_id)
            if not cad_ids:
                raise BridgeApiError(
                    400, "cad_structure_documents_required",
                    "Select CAD Documents before reviewing Creo structure changes.",
                )
            try:
                from core.services.cad_structure_sync_service import CadStructureSyncService
                return CadStructureSyncService(self._pdm_service().db_name).review_pending_structure(
                    int(project_id), int(user_id), cad_ids, body.get("structure")
                )
            except (ValueError, PermissionError) as exc:
                raise BridgeApiError(409, "cad_structure_conflict", str(exc)) from exc

    def _require_delegated_checkin(self):
        actor_id, project_id, project = self._require_commit_permission()
        if not self.permission_repo.user_has_permission(actor_id, "merge", project_id):
            raise BridgeApiError(
                403, "permission_denied", "Only Master/Admin can submit CAD on behalf of another user."
            )
        return actor_id, project_id, project

    def delegated_designers(self) -> dict:
        _actor_id, project_id, _project = self._require_delegated_checkin()
        users = self.project_service.get_users_for_project(project_id) or []
        return {"designers": [
            {"id": int(user["id"]), "username": str(user["username"])}
            for user in users
            if self.permission_repo.user_has_permission(int(user["id"]), "commit", project_id)
        ]}

    def _expand_delegated_sources(self, paths: list, body: dict, project_id: int, master_warnings=None,
                                  dependency_warnings=None) -> list[str]:
        """Resolve drawing owners and recursive managed/session dependencies before staging."""
        repo = self._pdm_service().repo
        master_mode = master_warnings is not None
        available = {}
        ambiguous = set()
        pending = [Path(str(raw)).expanduser().resolve() for raw in paths]
        requested_names = {CadWorkspaceService.logical_name(source.name).casefold() for source in pending}
        available_paths = body.get("available_paths") or []
        if not isinstance(available_paths, list) or len(available_paths) > 500:
            raise BridgeApiError(400, "invalid_sources", "Supply at most 500 session source paths.")
        for raw in [*paths, *available_paths]:
            source = Path(str(raw)).expanduser().resolve()
            if is_pending_review_path(source):
                if raw in paths:
                    raise BridgeApiError(409, "review_copy", "Pending review copies cannot be checked in. Use the checkout workspace.")
                continue
            logical = CadWorkspaceService.logical_name(source.name).casefold()
            previous = available.get(logical)
            if previous is not None and previous != source:
                if (not master_mode and dependency_warnings is None) or logical in requested_names:
                    raise BridgeApiError(409, "duplicate_identity", f"Multiple source copies were supplied for {logical}.")
                ambiguous.add(logical)
            available[logical] = source
        live_dependencies = body.get("dependencies") or {}
        if not isinstance(live_dependencies, dict):
            raise BridgeApiError(400, "invalid_dependencies", "Session dependencies must be a file-name mapping.")
        skipped_names = body.get("skipped_file_names") or []
        if not isinstance(skipped_names, list) or len(skipped_names) > 500:
            raise BridgeApiError(400, "invalid_skipped_files", "Supply at most 500 skipped CAD file names.")
        skipped = {CadWorkspaceService.logical_name(str(name)).casefold() for name in skipped_names}
        explicit_names = body.get("explicit_skipped_file_names", skipped_names)
        if not isinstance(explicit_names, list) or len(explicit_names) > 500:
            raise BridgeApiError(400, "invalid_skipped_files", "Supply at most 500 explicitly skipped CAD file names.")
        explicit_skips = {CadWorkspaceService.logical_name(str(name)).casefold() for name in explicit_names}
        skipped.update(explicit_skips)
        selected = []
        seen = set()
        omitted_dependencies = set()
        while pending:
            source = pending.pop(0)
            logical = CadWorkspaceService.logical_name(source.name).casefold()
            if logical in skipped:
                raise BridgeApiError(409, "selected_and_skipped", f"{logical} is marked Skip. Select it explicitly before submitting it.")
            if logical in seen:
                continue
            seen.add(logical)
            if len(seen) > 500:
                raise BridgeApiError(400, "too_many_dependencies", "The submission exceeds 500 CAD Documents.")
            selected.append(str(source))
            document = repo.get_cad_document_by_file(project_id, logical)
            if not document:
                raise BridgeApiError(409, "cad_not_found", f"No managed CAD Document in the active project matches {logical}.")
            required = live_dependencies.get(logical) or []
            if not isinstance(required, list):
                raise BridgeApiError(400, "invalid_dependencies", f"Dependencies for {logical} must be a list.")
            required = list(required)
            drawing_model_name = None
            if str(document.get("category") or "").upper() == "DRAWING":
                owner_id = document.get("drawing_owner_cad_document_id")
                owner = repo.get_cad_document(int(owner_id)) if owner_id else None
                if not owner:
                    raise BridgeApiError(409, "drawing_model_required", f"{logical} has no valid bound PRT/ASM.")
                if int(owner.get("project_id") or 0) != project_id:
                    raise BridgeApiError(409, "wrong_project", "A drawing owner belongs to another project.")
                drawing_model_name = CadWorkspaceService.logical_name(str(owner.get("file_name") or "")).casefold()
                required.append(drawing_model_name)
            if str(document.get("category") or "").upper() == "ASSEMBLY":
                for member in repo.list_cad_members(int(document["id"])) or []:
                    child = repo.get_cad_document(int(member["child_cad_document_id"])) or {}
                    if int(child.get("project_id") or 0) != project_id:
                        if dependency_warnings is not None:
                            name = CadWorkspaceService.logical_name(str(child.get("file_name") or "")).casefold()
                            if name not in explicit_skips:
                                label = name or "A linked component"
                                dependency_warnings.add(f"{logical}: {label} is unavailable in this project and will be excluded.")
                            continue
                        if master_mode:
                            name = child.get("file_name")
                            if name:
                                omitted_dependencies.add((logical, CadWorkspaceService.logical_name(str(name)).casefold()))
                            else:
                                master_warnings.add(f"{logical}: A linked CAD dependency could not be identified and will be excluded.")
                            continue
                        raise BridgeApiError(409, "wrong_project", f"A dependency of {logical} is missing or belongs to another project.")
                    required.append(str(child.get("file_name") or ""))
            for name in required:
                name = CadWorkspaceService.logical_name(str(name)).casefold()
                if dependency_warnings is not None:
                    if name and name not in requested_names and name not in explicit_skips and name != drawing_model_name:
                        dependency_warnings.add(f"{logical}: Dependency {name} is outside the selection and will be excluded.")
                    continue
                if name in seen or (master_mode and name in requested_names):
                    continue
                if master_mode and (name in skipped or name != drawing_model_name):
                    omitted_dependencies.add((logical, name))
                    continue
                if name in skipped:
                    continue
                if name in ambiguous:
                    raise BridgeApiError(409, "duplicate_identity", f"Multiple source copies were supplied for {name}.")
                candidate = available.get(name)
                if candidate is None:
                    # A saved drawing/model supplied by an older client may still
                    # have its required model alongside it, outside a workspace.
                    matches = [entry for entry in (source.parent / filename for filename in safe_listdir(source.parent))
                               if safe_isfile(entry) and is_creo_file(entry.name)
                               and CadWorkspaceService.logical_name(entry.name).casefold() == name]
                    if matches:
                        candidate = max(matches, key=lambda entry: int(entry.suffix[1:]))
                        available[name] = candidate
                if candidate is None:
                    dependency = repo.get_cad_document_by_file(project_id, name)
                    if master_mode and self._commit_service().has_published_cad(dependency, project_id):
                        master_warnings.add(f"{logical}: Dependency {name} is missing from the session. Its published copy will be used.")
                        continue
                    raise BridgeApiError(409, "dependency_source_required",
                                         f"Load or save required dependency {name} for {logical} in the Creo session.")
                pending.append(candidate)
        for parent, name in sorted(omitted_dependencies):
            if name in seen or name in explicit_skips:
                continue
            if not repo.get_cad_document_by_file(project_id, name):
                reason = "has no managed CAD Document in this project"
            else:
                reason = "was not selected"
            master_warnings.add(f"{parent}: Dependency {name} {reason} and will be excluded.")
        return selected

    def _cad_item_checkouts(self, prepared, designer_id: int, bom) -> list[dict]:
        repo = self._pdm_service().repo
        items = {}
        for _source, document in prepared:
            cad_id = int(document["id"])
            item_ids = set(repo.list_checkout_target_item_ids(cad_id) or [])
            item_ids.update(repo.list_cad_checkout_item_ids(cad_id) or [])
            for item_id in item_ids:
                items.setdefault(int(item_id), []).append(str(document.get("file_name") or cad_id))
        missing = []
        for item_id, cad_names in sorted(items.items()):
            item = bom.bom_repo.get_by_id(item_id)
            item_name = str(getattr(item, "name", "") or "").strip() or "Unnamed Item"
            lock = bom.lock_repo.get_by_part(item_id)
            if lock and int(lock.user_id) != designer_id:
                raise BridgeApiError(409, "item_checkout_conflict",
                                     f"Item '{item_name}' for {', '.join(cad_names)} is checked out by another user. "
                                     "It must be checked out by the selected designer before committing.")
            if not lock:
                missing.append({"item_id": item_id, "item_name": item_name, "cad_file_names": cad_names})
        return missing

    @staticmethod
    def _loaded_formats(body):
        loaded = body.get("loaded_formats")
        return loaded[:500] if isinstance(loaded, list) else ()

    @staticmethod
    def _checked_format_references(references):
        if not isinstance(references, list) or len(references) > 500 or not all(
            isinstance(reference, dict) for reference in references
        ):
            raise ValueError("Invalid Creo drawing format references.")
        return references

    def sync_drawing_formats(self, body):
        """Learn a legacy drawing's sheet formats from Creo's local workspace copy."""
        with self._operation_lock:
            _user_id, _project_id, project = self._require_project()
            _workspace_service, workspace = self._workspace(body.get("workspace_id"))
            root = Path(workspace["path"]).resolve()
            drawing = Path(str(body.get("drawing_path") or "")).resolve()
            if not drawing.is_relative_to(root) or not is_native_creo_file(drawing, "drw"):
                raise BridgeApiError(400, "invalid_format_drawing", "Select a drawing retrieved in the local Nexus workspace.")
            library = CreoFormatLibrary(self._pdm_service().repo.db_name)
            try:
                digest = library.remember(drawing, self._checked_format_references(body.get("formats")))
                return library.materialize(digest, root, loaded=self._loaded_formats(body),
                                           source_dirs=(drawing.parent, project.get("working_directory")))
            except (OSError, ValueError) as error:
                raise BridgeApiError(409, "drawing_format_unavailable", str(error)) from error

    def _remember_checkin_formats(self, body, prepared):
        formats = body.get("drawing_formats")
        if not isinstance(formats, dict):
            return []
        warnings = []
        for source, document in prepared:
            name = str(document.get("file_name") or "").casefold()
            if name.endswith(".drw") and name in formats:
                try:
                    library = CreoFormatLibrary(self._pdm_service().repo.db_name)
                    library.remember(source, self._checked_format_references(formats[name]))
                except (OSError, ValueError) as error:
                    warnings.append(f"{name}: {error}")
        return warnings

    def _checkin_outputs(self, body, documents, service):
        """Associate generated outputs through the same Item mapping as Commit."""
        outputs = body.get("generated_outputs") or []
        if not isinstance(outputs, list) or len(outputs) > 1000:
            raise BridgeApiError(400, "invalid_outputs", "Invalid generated output list.")
        documents = {int(document["id"]): document for document in documents}
        attachments = []
        for output in outputs:
            cad_id = int(output.get("cad_document_id") or 0)
            document = documents.get(cad_id)
            if not document:
                raise BridgeApiError(409, "output_not_selected", "Generated outputs must belong to selected CAD Documents.")
            kind = str(output.get("file_type") or "").upper()
            path = Path(str(output.get("path") or "")).expanduser().resolve()
            extension = path.suffix.casefold()
            if (kind not in {"PDF", "STEP"} or not safe_isfile(path)
                    or (kind == "PDF" and extension != ".pdf")
                    or (kind == "STEP" and extension not in {".step", ".stp"})):
                raise BridgeApiError(400, "invalid_output_file", "A generated PDF/STEP file is missing or invalid.")
            if kind == "PDF" and str(document.get("category") or "").upper() != "DRAWING":
                raise BridgeApiError(400, "invalid_output_owner", "PDF output must belong to a selected drawing.")
            item_ids = service._item_ids_for_cad_commit(document)
            if not item_ids:
                raise BridgeApiError(409, "output_item_required", f"Associate {document.get('file_name')} with an Item before attaching generated outputs.")
            for item_id in item_ids:
                attachments.append({"part_id": int(item_id), "file_type": kind,
                                    "cad_document_id": cad_id,
                                    "revision": str(output.get("revision") or "").strip(),
                                    "preserve_filename": True,
                                    "file_role": "exported_pdf" if kind == "PDF" else "exported_step",
                                    "source_path": str(path), "filename": path.name,
                                    "description": "Generated from Creo during check-in"})
        return attachments

    def delegated_checkin(self, body: dict, *, plan_only=False, checkout_only=False) -> dict:
        """Stage external saved CAD as a designer, retaining the authenticated actor."""
        with self._operation_lock:
            actor_id, project_id, project = self._require_delegated_checkin()
            master_mode = self._master_checkin_requested(body, actor_id, project_id)
            master_warnings = set()
            dependency_warnings = set() if body.get("review_dependency_warnings") is True else None
            service = self._commit_service()
            designer = service.user_service.get_user_by_username(str(body.get("designer") or ""))
            if not designer or not self.permission_repo.user_has_permission(
                int(designer.id), "commit", project_id
            ) or int(designer.id) not in {
                int(user["id"]) for user in (self.project_service.get_users_for_project(project_id) or [])
            }:
                raise BridgeApiError(400, "invalid_designer", "Select a user assigned to this project with commit permission.")
            note = str(body.get("note") or "").strip()
            if not note:
                raise BridgeApiError(400, "note_required", "A check-in comment is required.")
            paths = body.get("paths")
            if not isinstance(paths, list) or not 1 <= len(paths) <= 500:
                raise BridgeApiError(400, "sources_required", "Select between one and 500 saved Creo files.")
            paths = self._expand_delegated_sources(paths, body, project_id, master_warnings if master_mode else None,
                                                   dependency_warnings)
            explicit_skips = {
                CadWorkspaceService.logical_name(str(name)).casefold()
                for name in body.get("explicit_skipped_file_names", body.get("skipped_file_names") or [])
            }
            working_directory = str(project.get("working_directory") or "").strip()
            if not working_directory:
                raise BridgeApiError(409, "project_directory_required", "The active Nexus project has no working directory.")
            prepared = []
            seen = set()
            uses_published_drawing_model = False
            drawings_with_omitted_models = []
            duplicates = []
            replacement_commits = set()
            replacements = body.get("pending_replacements") or {}
            if not isinstance(replacements, dict) or any(
                not isinstance(ids, list) or not ids or not all(type(value) is int and value > 0 for value in ids)
                for ids in replacements.values()
            ):
                raise BridgeApiError(400, "invalid_pending_replacements", "Review the pending copies again.")
            repo = self._pdm_service().repo
            for raw_path in paths:
                source = Path(str(raw_path)).expanduser().resolve()
                if not is_creo_file(source.name):
                    raise BridgeApiError(
                        400, "invalid_cad_file",
                        f"Select a saved versioned Creo file such as part.prt.1: {source.name}",
                    )
                logical = CadWorkspaceService.logical_name(source.name)
                extension = Path(logical).suffix.lstrip(".").casefold()
                if not safe_isfile(source) or not is_native_creo_file(source, extension):
                    raise BridgeApiError(400, "invalid_cad_file", f"Not a saved native Creo file: {source.name}")
                document = repo.get_cad_document_by_file(project_id, logical)
                if not document:
                    raise BridgeApiError(409, "cad_not_found", f"No managed CAD Document in the active project matches {source.name}.")
                cad_id = int(document["id"])
                if cad_id in seen:
                    raise BridgeApiError(409, "duplicate_identity", f"Select only one copy of {logical}.")
                seen.add(cad_id)
                if master_mode:
                    pending_rows = service.commit_repository.get_pending_rows_by_base_filename(logical, project_id)
                    if pending_rows:
                        row_ids = [int(row["id"]) for row in pending_rows]
                        if sorted(replacements.get(logical.casefold(), [])) != sorted(row_ids):
                            duplicates.append({
                                "file_name": logical, "row_ids": row_ids,
                                "reason": service.pending_replacement_reason(logical, pending_rows, int(designer.id)),
                            })
                            continue
                        replacement_commits.update(str(row.get("commit_id") or "") for row in pending_rows)
                if str(document.get("lifecycle_state") or "WIP").upper() in {"RELEASED", "OBSOLETE"}:
                    raise BridgeApiError(409, "lifecycle_conflict", f"{logical} must be editable before submission.")
                owner = document.get("checked_out_by")
                if owner is not None and int(owner) != int(designer.id):
                    raise BridgeApiError(409, "not_checkout_owner", f"{logical} is checked out by a different designer.")
                prepared.append((source, document))
            if duplicates:
                if plan_only:
                    return {"master_mode_active": True, "pending_duplicates": duplicates}
                raise BridgeApiError(409, "pending_file_conflict", "A pending copy changed. Review the check-in again.")
            for source, document in prepared:
                if str(document.get("category") or "").upper() == "DRAWING":
                    owner_id = int(document.get("drawing_owner_cad_document_id") or 0)
                    if owner_id not in seen:
                        model = repo.get_cad_document(owner_id) or {}
                        if (dependency_warnings is not None
                                and Path(str(model.get("file_name") or "")).suffix.casefold() in {".prt", ".asm"}):
                            drawings_with_omitted_models.append(int(document["id"]))
                            if CadWorkspaceService.logical_name(model["file_name"]).casefold() not in explicit_skips:
                                dependency_warnings.add(f"{source.name}: Related model {model['file_name']} will be excluded.")
                            continue
                        if not master_mode or not self._has_published_drawing_model(document, model):
                            raise BridgeApiError(409, "drawing_model_required",
                                                 f"The bound PRT/ASM for {source.name} was not selected. "
                                                 "Select the model explicitly or skip the drawing too. Skipped CAD will not be committed.")
                        uses_published_drawing_model = True
                        if CadWorkspaceService.logical_name(model["file_name"]).casefold() not in explicit_skips:
                            master_warnings.add(f"{document['file_name']}: The drawing will use its published model {model['file_name']}.")
            attachments = self._checkin_outputs(body, [document for _source, document in prepared], service)
            bom = self._bom_service()
            missing_items = self._cad_item_checkouts(prepared, int(designer.id), bom)
            plan = {"paths": [str(source) for source, _document in prepared],
                    "cad_document_ids": sorted(seen), "designer": str(designer.username),
                    "missing_item_checkouts": missing_items,
                    "master_mode_active": master_mode,
                    "master_warnings": sorted(master_warnings),
                    "dependency_warnings": sorted(dependency_warnings or ()),
                    "drawings_with_omitted_models": drawings_with_omitted_models}
            expected_ids = body.get("expected_cad_document_ids")
            if expected_ids is not None and sorted(int(value) for value in expected_ids) != sorted(seen):
                raise BridgeApiError(409, "dependencies_changed", "The dependency set changed after review. Review the session selection again.")
            if plan_only:
                return plan
            accepted_dependencies = body.get("accepted_dependency_warnings") or []
            if dependency_warnings and (
                not isinstance(accepted_dependencies, list)
                or any(not isinstance(value, str) for value in accepted_dependencies)
                or dependency_warnings.difference(accepted_dependencies)
            ):
                raise BridgeApiError(409, "dependency_review_required", "Review the dependency warnings to proceed with check-in.")
            accepted = body.get("accepted_master_warnings") or []
            if master_warnings and (
                not isinstance(accepted, list) or any(not isinstance(value, str) for value in accepted)
                or master_warnings.difference(accepted)
            ):
                raise BridgeApiError(409, "master_checkin_review_required",
                                     "Review and accept the current Master Mode warnings before checking in.")
            confirmed_items = {int(value) for value in (body.get("checkout_item_ids") or [])}
            if any(row["item_id"] not in confirmed_items for row in missing_items):
                raise BridgeApiError(409, "item_checkout_required",
                                     "Check out the related Items now under the selected designer before committing.",
                                     {"missing_item_checkouts": missing_items})
            for row in missing_items:
                bom.checkout_part(row["item_id"], as_user_id=int(designer.id), exact_item=True, checkout_origin="ITEM")
            # Model checkout coordinates its drawings and Items. Re-read each row
            # because an earlier model may already have checked out its drawing.
            for source, document in sorted(prepared, key=lambda item: str(item[1].get("category") or "").upper() == "DRAWING"):
                current = repo.get_cad_document(int(document["id"])) or {}
                if current.get("checked_out_by") is None:
                    bom.checkout_pdm_cad_document(
                        int(document["id"]), as_user_id=int(designer.id), explicit_item_checkout=True,
                        checkout_related_drawings=False,
                    )
            if self._cad_item_checkouts(prepared, int(designer.id), bom):
                raise BridgeApiError(409, "item_checkout_required", "Related Item checkout could not be verified. Check out the Items now before committing.")
            if checkout_only:
                return plan
            format_warnings = self._remember_checkin_formats(body, prepared)
            target_commit_id = str(body.get("target_commit_id") or "").strip() or None
            if target_commit_id is None and len(replacement_commits) == 1:
                target_commit_id = next(iter(replacement_commits)) or None
            result = service.commit_file(
                os.path.join(working_directory, "commits"),
                [str(source) for source, _document in prepared],
                str(designer.username), note,
                datetime.now().strftime("Creo check-in %Y-%m-%d %H%M%S"),
                target_commit_id=target_commit_id,
                duplicate_action=str(body.get("duplicate_action") or "error"),
                engineering_attachments=attachments,
                allow_published_drawing_model=uses_published_drawing_model,
                pending_replacements=replacements if master_mode else None,
                drawings_with_reviewed_model_omission=drawings_with_omitted_models,
            )
            service.emit_project_event(
                "commit.staged_from_creo", entity_type="COMMIT", entity_id=result.get("commit_id"),
                actor_user_id=actor_id,
                payload={"commit_id": result.get("commit_id"), "designer_id": int(designer.id),
                         "item_ids": result.get("affected_part_ids") or [],
                         "cad_document_ids": sorted(seen), "status": "Pending", "source": "CREO_JLINK_DELEGATED",
                         "accepted_master_warnings": sorted(master_warnings),
                         "dependency_warnings": sorted(dependency_warnings or ())},
            )
            return {"pending_commit": result, "checkin": {"staged": True, "finalized": False},
                    "format_warnings": format_warnings}

    def checkin(self, cad_document_id: int, body: dict) -> dict:
        with self._operation_lock:
            user_id, project_id, project = self._require_commit_permission()
            accepted = body.get("accepted_master_warnings") or []
            master_mode = self._master_checkin_requested(body, user_id, project_id)
            if not isinstance(accepted, list) or len(accepted) > 8 or any(not isinstance(value, str) for value in accepted):
                raise BridgeApiError(400, "invalid_master_warnings", "Invalid Master Mode warning selection.")
            if not master_mode:
                accepted = []
            allow_published_model = f"drawing_model_not_selected:{cad_document_id}" in accepted
            dependency_warnings = body.get("accepted_dependency_warnings") or []
            if not isinstance(dependency_warnings, list) or any(not isinstance(value, str) for value in dependency_warnings):
                raise BridgeApiError(400, "invalid_dependency_warnings", "Invalid dependency warning selection.")
            allow_omitted_model = f"drawing_model_not_selected:{cad_document_id}" in dependency_warnings
            _uid, _pid, _project_row, document = self._document(cad_document_id)
            if document.get("checked_out_by") is None or int(document["checked_out_by"]) != user_id:
                raise BridgeApiError(
                    409,
                    "not_checkout_owner",
                    "Only the user who checked out this CAD Document can check it in.",
                )
            workspace_id = str(document.get("checkout_workspace_id") or "")
            workspace_service, workspace = self._workspace(workspace_id)
            requested_workspace = str(body.get("workspace_id") or workspace_id)
            if requested_workspace.lower() != workspace_id.lower():
                raise BridgeApiError(
                    409,
                    "workspace_conflict",
                    "The check-in request does not match the checkout workspace.",
                )
            self._require_drawing_model_in_checkin_batch(
                document,
                body,
                int(user_id),
                workspace,
                workspace_service,
                allow_published_model=allow_published_model,
                allow_omitted_model=allow_omitted_model,
            )
            manifest_entries = self._workspace_manifest_entries(
                workspace_service, str(workspace["id"])
            )
            manifest_entry = manifest_entries.get(int(cad_document_id)) or {}
            accept_old_baseline = f"out_of_date:{cad_document_id}" in accepted
            if self._workspace_baseline_changed(manifest_entry, document) and not accept_old_baseline:
                raise BridgeApiError(
                    409,
                    "out_of_date",
                    "The server CAD version is newer than this workspace baseline. "
                    "Update the managed copy before check-in.",
                )
            note = str(body.get("note") or "").strip()
            if not note:
                raise BridgeApiError(400, "note_required", "A check-in comment is required.")
            source = self._workspace_source_path(
                workspace_service,
                workspace,
                document,
                str(body.get("path") or "").strip(),
            )
            bom = self._bom_service()
            prepared = [(source, document)]
            missing_items = self._cad_item_checkouts(prepared, int(user_id), bom)
            if missing_items and master_mode:
                confirmed_items = body.get("checkout_item_ids") or []
                if isinstance(confirmed_items, list) and all(
                    row["item_id"] in confirmed_items for row in missing_items
                ):
                    for row in missing_items:
                        bom.checkout_part(row["item_id"], as_user_id=int(user_id), exact_item=True, checkout_origin="ITEM")
                    missing_items = self._cad_item_checkouts(prepared, int(user_id), bom)
            if missing_items:
                raise BridgeApiError(409, "item_checkout_required",
                                     "Check out the related Items now under your user before committing.",
                                     {"missing_item_checkouts": missing_items})
            working_directory = str(project.get("working_directory") or "").strip()
            if not working_directory:
                raise BridgeApiError(
                    409,
                    "project_directory_required",
                    "The active Nexus project has no working directory.",
                )
            commit_service = self._commit_service()
            attachments = self._checkin_outputs(body, [document], commit_service)
            user = commit_service.user_service.get_user_by_id(int(user_id))
            designer = str(getattr(user, "username", "") or "").strip()
            if not designer:
                raise BridgeApiError(404, "user_not_found", "The Nexus user was not found.")
            target_commit_id = str(body.get("target_commit_id") or "").strip()
            duplicate_action = str(body.get("duplicate_action") or "error").strip().lower()
            title = datetime.now().strftime("Creo check-in %Y-%m-%d %H%M%S")
            format_warnings = self._remember_checkin_formats(body, prepared)
            try:
                result = commit_service.commit_file(
                    os.path.join(working_directory, "commits"),
                    [str(source)],
                    designer,
                    note,
                    title,
                    workspace_expectations=[{
                        "path": str(source),
                        "workspace_id": str(workspace["id"]),
                        "cad_document_id": int(cad_document_id),
                        "baseline_sha256": None if accept_old_baseline else manifest_entry.get("baseline_sha256"),
                        "baseline_cad_revision": None if accept_old_baseline else manifest_entry.get("baseline_cad_revision"),
                        "baseline_cad_iteration": None if accept_old_baseline else manifest_entry.get("baseline_cad_iteration"),
                    }],
                    target_commit_id=target_commit_id or None,
                    duplicate_action=duplicate_action,
                    engineering_attachments=attachments,
                    review_batch_cad_ids=body.get("batch_cad_document_ids") or (),
                    allow_published_drawing_model=allow_published_model,
                    drawings_with_reviewed_model_omission=[cad_document_id] if allow_omitted_model else (),
                )
            except ValueError as exc:
                message = str(exc)
                if "Choose Replace or Skip" in message:
                    raise BridgeApiError(409, "pending_file_conflict", message)
                raise
            commit_service.emit_project_event(
                "commit.staged_from_creo",
                entity_type="COMMIT",
                entity_id=result.get("commit_id"),
                actor_user_id=0,
                payload={
                    "commit_id": result.get("commit_id"),
                    "item_ids": result.get("affected_part_ids") or [],
                    "cad_document_ids": result.get("affected_cad_document_ids") or [],
                    "status": "Pending",
                    "source": "CREO_JLINK",
                    "accepted_master_warnings": accepted,
                    "accepted_dependency_warnings": dependency_warnings,
                },
            )
            return {
                "checkin": {
                    "staged": True,
                    "finalized": False,
                    "message": "The CAD file is staged in a Pending commit.",
                },
                "pending_commit": result,
                "format_warnings": format_warnings,
                "source_path": str(source),
                "cad": self.cad_status(cad_document_id),
            }

    def checkin_plan(self, body: dict) -> dict:
        """Describe pending-group and duplicate choices before a Creo batch."""
        user_id, project_id, _project = self._require_commit_permission()
        master_mode = self._master_checkin_requested(body, user_id, project_id)
        commit_service = self._commit_service()
        review_dependencies = body.get("review_dependency_warnings") is True
        skipped_cad_ids = body.get("skipped_cad_document_ids") or []
        explicit_skips = {
            cad_id for cad_id in skipped_cad_ids if type(cad_id) is int and cad_id > 0
        } if isinstance(skipped_cad_ids, list) else set()
        requested_ids = []
        for value in body.get("cad_document_ids") or []:
            try:
                cad_document_id = int(value)
            except (TypeError, ValueError):
                continue
            if cad_document_id > 0 and cad_document_id not in requested_ids:
                requested_ids.append(cad_document_id)
        workspace_id = str(body.get("workspace_id") or "").strip()
        if not workspace_id and requested_ids:
            document = self._pdm_service().repo.get_cad_document(requested_ids[0]) or {}
            workspace_id = str(document.get("checkout_workspace_id") or "").strip()
        pdm_conflicts = []
        if workspace_id:
            workspace_service, workspace = self._workspace(workspace_id)
            pdm_conflicts = self._checkin_preflight_conflicts(
                requested_ids,
                workspace_service,
                workspace,
                int(user_id),
                int(project_id),
                master_mode=master_mode,
                explicit_skips=explicit_skips,
                review_dependencies=review_dependencies,
            )
        dependency_warnings = []
        if review_dependencies:
            remaining = []
            repo = self._pdm_service().repo
            descriptions = {
                "DRAWING_MODEL_NOT_SELECTED": "The related PRT/ASM is outside the selection. Proceeding stages the drawing only.",
                "MISSING_REQUIRED_DEPENDENCY": "Required dependencies are missing from the workspace and will be excluded.",
                "MODIFIED_DEPENDENCY_NOT_SELECTED": "Modified dependencies are outside the selection and will be excluded.",
            }
            for conflict in pdm_conflicts:
                code = conflict["code"]
                if code not in descriptions:
                    remaining.append(conflict)
                    continue
                related = conflict["related_cad_document_ids"]
                if code == "DRAWING_MODEL_NOT_SELECTED":
                    model = repo.get_cad_document(related[0]) or {}
                    if (int(model.get("project_id") or 0) != project_id
                            or Path(str(model.get("file_name") or "")).suffix.casefold() not in {".prt", ".asm"}):
                        remaining.append(conflict)
                        continue
                visible = [value for value in related if value not in explicit_skips]
                names = ", ".join(str((repo.get_cad_document(value) or {}).get("file_name") or "Unknown CAD")
                                  for value in visible)
                dependency_warnings.append({**conflict,
                    "description": descriptions[code] + (f" ({names})" if names else ""),
                    "severity": "WARNING", "show_warning": bool(visible)})
            pdm_conflicts = remaining
        master_warnings = []
        if master_mode:
            remaining = []
            warning_messages = {
                "OUT_OF_DATE": "The workspace baseline is older than the current approved content. Proceeding uses your workspace copy.",
                "DRAWING_MODEL_NOT_SELECTED": "The drawing will use its published model. The unselected model will be excluded from this commit.",
                "MISSING_REQUIRED_DEPENDENCY": "Some dependencies are absent from this workspace and will be excluded.",
                "MODIFIED_DEPENDENCY_NOT_SELECTED": "Modified dependencies outside the check-in selection will be excluded.",
            }
            repo = self._pdm_service().repo
            for conflict in pdm_conflicts:
                code = conflict["code"]
                if code not in warning_messages:
                    remaining.append(conflict)
                    continue
                dependencies = [repo.get_cad_document(value) for value in conflict["related_cad_document_ids"]]
                if code == "DRAWING_MODEL_NOT_SELECTED":
                    model = dependencies[0] or {}
                    if not (
                        Path(str(model.get("file_name") or "")).suffix.casefold() in {".prt", ".asm"}
                        and commit_service.has_published_cad(model, project_id)
                    ):
                        remaining.append(conflict)
                        continue
                names = ", ".join(str((dep or {}).get("file_name") or "Unknown CAD") for dep in dependencies)
                message = warning_messages[code] + (f" ({names})" if names else "")
                show_warning = code != "DRAWING_MODEL_NOT_SELECTED" or not (
                    set(conflict["related_cad_document_ids"]) <= explicit_skips
                )
                master_warnings.append({**conflict, "description": message, "show_warning": show_warning})
            pdm_conflicts = remaining
        conflicts = []
        prepared = []
        seen = set()
        for cad_document_id in requested_ids:
            if cad_document_id in seen:
                continue
            seen.add(cad_document_id)
            _uid, _pid, _row, document = self._document(cad_document_id)
            if master_mode:
                prepared.append((None, document))
            clean_name = commit_service._clean_creo_file_name(
                str(document.get("file_name") or "")
            )
            pending = commit_service.commit_repository.get_pending_commit_by_base_filename(
                clean_name, int(project_id)
            )
            if pending:
                pending_user_id = int(getattr(pending, "designer", 0) or 0)
                pending_conflict = {
                    "cad_document_id": cad_document_id,
                    "file_name": clean_name,
                    "commit_id": str(getattr(pending, "commit_id", "") or ""),
                    "title": str(getattr(pending, "title", "") or ""),
                    "replace_allowed": pending_user_id == int(user_id),
                    "owner": str(getattr(pending, "username", "") or ""),
                }
                conflicts.append(pending_conflict)
                pending_actions = [
                    self._conflict_action("SKIP_OBJECT", "Ignore" if master_mode else "Skip Object"),
                    self._conflict_action("CANCEL", "Cancel"),
                ]
                default_action = "SKIP_OBJECT"
                if pending_conflict["replace_allowed"]:
                    pending_actions.insert(
                        0,
                        self._conflict_action(
                            "REPLACE_PENDING", "Replace" if master_mode else "Replace Pending Copy"
                        ),
                    )
                    if not master_mode:
                        default_action = "REPLACE_PENDING"
                document = self._pdm_service().repo.get_cad_document(cad_document_id) or {}
                pdm_conflicts.append(self._cad_conflict(
                    document,
                    code="PENDING_FILE_CONFLICT",
                    description=(
                        f'{clean_name} is already in Pending commit "'
                        f'{pending_conflict["title"]}".'
                    ),
                    actions=pending_actions,
                    default_action=default_action,
                ))
        return {
            "pending_commits": commit_service.pending_commit_choices(int(user_id)),
            "review_rework": commit_service.commit_repository.review_rework_for_files(
                project_id, user_id, cad_document_ids=requested_ids,
            ) or {},
            "conflicts": conflicts,
            "pdm_conflicts": pdm_conflicts,
            "master_warnings": master_warnings,
            "dependency_warnings": dependency_warnings,
            "missing_item_checkouts": self._cad_item_checkouts(prepared, int(user_id), self._bom_service()) if prepared else [],
            "event": {
                "type": "CHECKIN_PREFLIGHT",
                "status": "CONFLICTS" if pdm_conflicts else "READY",
                "workspace_id": workspace_id or None,
                "affected_cad_document_ids": requested_ids,
                "created_at": _utc_now(),
            },
        }

    def undo_checkout(self, cad_document_id: int, body: dict) -> dict:
        with self._operation_lock:
            user_id, _project_id, _project = self._require_commit_permission()
            _uid, _pid, _project_row, document = self._document(cad_document_id)
            owner = document.get("checked_out_by")
            if owner is None or int(owner) != user_id:
                raise BridgeApiError(
                    409,
                    "not_checkout_owner",
                    "Only the user who checked out this CAD Document can undo its checkout.",
                )
            note = str(body.get("note") or "Creo undo checkout").strip()
            result = self._bom_service().undo_checkout_pdm_cad_document(
                int(cad_document_id), note
            )
            return {
                "undo": result,
                "cad": self.cad_status(cad_document_id),
                "local_files_retained": True,
            }

    def recover_checkout(self, cad_document_id: int, body: dict) -> dict:
        """Recover an owner checkout after its managed workspace was deleted."""
        with self._operation_lock:
            user_id, _project_id, _project = self._require_commit_permission()
            _uid, _pid, _project_row, document = self._document(cad_document_id)
            owner = document.get("checked_out_by")
            if owner is None or int(owner) != user_id:
                raise BridgeApiError(
                    409,
                    "not_checkout_owner",
                    "Only the user who owns this CAD checkout can recover it.",
                )
            if not self._has_stale_owned_checkout(document, user_id):
                raise BridgeApiError(
                    409,
                    "workspace_still_available",
                    self._workspace_conflict_message(document),
                )
            result = self._bom_service().undo_checkout_pdm_cad_document(
                int(cad_document_id),
                str(body.get("note") or "Recovered checkout after workspace deletion").strip(),
            )
            return {
                "recovery": result,
                "cad": self.cad_status(cad_document_id),
                "local_files_retained": False,
            }

    def edit_intent(self, cad_document_id: int, body: dict) -> dict:
        """Make the local copy editable without granting a server checkout."""
        with self._operation_lock:
            user_id, _project_id, _project = self._require_project()
            _uid, _pid, _project_row, document = self._document(cad_document_id)
            workspace_service, workspace = self._workspace(body.get("workspace_id"))
            if self._checked_out_in_workspace(
                document, user_id, workspace, workspace_service
            ):
                return {
                    "intent": {
                        "enabled": False,
                        "reason": "CAD Document is already checked out by this user.",
                    },
                    "cad": self._status_payload(
                        document, local_workspace_id=str(workspace["id"])
                    ),
                }
            if (
                document.get("checked_out_by") is not None
                and int(document["checked_out_by"]) == user_id
            ):
                if self._recover_stale_owned_checkout(
                    document,
                    user_id,
                    note="Recovered stale checkout before local edit intent",
                ):
                    _uid, _pid, _project_row, document = self._document(cad_document_id)
                else:
                    raise BridgeApiError(
                        409,
                        "workspace_conflict",
                        self._workspace_conflict_message(document),
                    )
            intent = workspace_service.set_edit_intent(
                workspace["id"],
                int(cad_document_id),
                int(user_id),
                str(body.get("reason") or "User chose to continue locally."),
            )
            return {
                "intent": intent,
                "cad": self._status_payload(
                    document, local_workspace_id=str(workspace["id"])
                ),
            }


class _BridgeRequestHandler(BaseHTTPRequestHandler):
    server_version = "NexusCreoBridge/1"
    protocol_version = "HTTP/1.1"

    def do_GET(self):
        self._handle("GET")

    def do_POST(self):
        self._handle("POST")

    def do_OPTIONS(self):
        self._send_json(204, None)

    def log_message(self, _format, *_args):
        return

    def _handle(self, method: str) -> None:
        parsed = urlparse(self.path)
        if method == "GET" and parsed.path == "/api/v1/health":
            self._send_json(
                200,
                {
                    "ok": True,
                    "data": {
                        "service": "nexus-creo-bridge",
                        "api_version": API_VERSION,
                    },
                },
            )
            return
        if not self._authorized():
            self._send_error_payload(401, "invalid_token", "The Nexus bridge token is invalid.")
            return
        try:
            body = self._read_body() if method == "POST" else {}
            controller = getattr(self.server, "bridge_controller")
            data = controller.dispatch(
                method, parsed.path, parse_qs(parsed.query, keep_blank_values=True), body
            )
            self._send_json(200, {"ok": True, "data": data})
        except BridgeApiError as exc:
            self._send_error_payload(exc.status, exc.code, exc.message, exc.details)
        except PermissionError as exc:
            self._send_error_payload(403, "permission_denied", str(exc))
        except ValueError as exc:
            message = str(exc)
            lowered = message.casefold()
            if "another user" in lowered or "checked out by" in lowered:
                status, code = 409, "checkout_conflict"
            elif "released" in lowered and "revision" in lowered:
                status, code = 409, "item_revision_required"
            else:
                status, code = 400, "validation_error"
            self._send_error_payload(status, code, message)
        except FileNotFoundError as exc:
            self._send_error_payload(404, "file_not_found", str(exc))
        except Exception:
            logger.exception("Unhandled Nexus Creo bridge request failure")
            self._send_error_payload(
                500,
                "internal_error",
                "Nexus could not complete the Creo request. Review the Nexus diagnostics.",
            )

    def _authorized(self) -> bool:
        expected = str(getattr(self.server, "bridge_token", ""))
        provided = str(self.headers.get("X-Nexus-Token") or "")
        return bool(expected and hmac.compare_digest(expected, provided))

    def _read_body(self) -> dict:
        raw_length = self.headers.get("Content-Length") or "0"
        try:
            length = int(raw_length)
        except ValueError:
            raise BridgeApiError(400, "invalid_length", "Invalid request length.")
        if length < 0 or length > MAX_REQUEST_BYTES:
            raise BridgeApiError(413, "request_too_large", "The request body is too large.")
        raw = self.rfile.read(length) if length else b"{}"
        try:
            value = json.loads(raw.decode("utf-8"))
        except (UnicodeDecodeError, ValueError):
            raise BridgeApiError(400, "invalid_json", "The request body is not valid JSON.")
        if not isinstance(value, dict):
            raise BridgeApiError(400, "invalid_json", "The request body must be a JSON object.")
        return value

    def _send_error_payload(self, status: int, code: str, message: str, details=None):
        error = {"code": str(code), "message": str(message)}
        if details is not None:
            error["details"] = details
        self._send_json(int(status), {"ok": False, "error": error})

    def _send_json(self, status: int, payload) -> None:
        raw = b"" if payload is None else json.dumps(
            payload, ensure_ascii=True, default=str, separators=(",", ":")
        ).encode("utf-8")
        self.send_response(int(status))
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(raw)))
        self.send_header("Cache-Control", "no-store")
        self.send_header("Connection", "close")
        self.end_headers()
        if raw:
            self.wfile.write(raw)


class NexusCreoBridge:
    """Own the localhost server and its per-process connection descriptor."""

    def __init__(
        self,
        *,
        controller=None,
        host: str = "127.0.0.1",
        port: int | None = None,
        connection_file: str | os.PathLike | None = None,
    ) -> None:
        self.controller = controller or CreoBridgeController()
        self.host = "127.0.0.1" if host not in {"127.0.0.1", "localhost"} else host
        configured_port = os.environ.get("NEXUS_CREO_BRIDGE_PORT", "").strip()
        self.port = int(port if port is not None else (configured_port or 0))
        self.token = secrets.token_urlsafe(32)
        self.connection_file = Path(
            connection_file or os.environ.get("NEXUS_CREO_BRIDGE_FILE") or self.default_connection_file()
        ).expanduser().resolve()
        self._server: ThreadingHTTPServer | None = None
        self._thread: threading.Thread | None = None

    @staticmethod
    def default_connection_file() -> Path:
        local = os.environ.get("LOCALAPPDATA")
        base = Path(local) if local else Path.home() / "AppData" / "Local"
        return base / "CreoVCS" / "bridge.json"

    @property
    def api_url(self) -> str:
        if self._server is None:
            return ""
        return f"http://127.0.0.1:{int(self._server.server_address[1])}/api/v1"

    def start(self) -> dict:
        if self._server is not None:
            return self.descriptor()
        server = ThreadingHTTPServer((self.host, self.port), _BridgeRequestHandler)
        server.daemon_threads = True
        server.bridge_controller = self.controller
        server.bridge_token = self.token
        self._server = server
        self._thread = threading.Thread(
            target=server.serve_forever,
            name="nexus-creo-bridge",
            daemon=True,
        )
        thread_started = False
        try:
            self._thread.start()
            thread_started = True
            descriptor = self.descriptor()
            self._write_connection_file(descriptor)
            return descriptor
        except Exception:
            self._server = None
            thread = self._thread
            self._thread = None
            if thread_started:
                server.shutdown()
            server.server_close()
            if thread is not None and thread.is_alive():
                thread.join(timeout=2.0)
            raise

    def descriptor(self) -> dict:
        return {
            "api_version": API_VERSION,
            "api_url": self.api_url,
            "token": self.token,
            "pid": os.getpid(),
            "started_at": _utc_now(),
            "connection_file": str(self.connection_file),
        }

    def stop(self) -> None:
        server = self._server
        thread = self._thread
        self._server = None
        self._thread = None
        if server is not None:
            server.shutdown()
            server.server_close()
        if thread is not None and thread.is_alive():
            thread.join(timeout=2.0)
        self._remove_own_connection_file()

    def _write_connection_file(self, descriptor: dict) -> None:
        self.connection_file.parent.mkdir(parents=True, exist_ok=True)
        fd, temporary = tempfile.mkstemp(
            prefix=".bridge.", suffix=".tmp", dir=str(self.connection_file.parent)
        )
        try:
            with os.fdopen(fd, "w", encoding="utf-8") as handle:
                json.dump(descriptor, handle, indent=2, sort_keys=True)
                handle.flush()
                os.fsync(handle.fileno())
            os.replace(temporary, self.connection_file)
        except Exception:
            try:
                os.remove(temporary)
            except OSError:
                pass
            raise

    def _remove_own_connection_file(self) -> None:
        try:
            with open(self.connection_file, "r", encoding="utf-8") as handle:
                current = json.load(handle)
            if hmac.compare_digest(str(current.get("token") or ""), self.token):
                self.connection_file.unlink()
        except (OSError, ValueError, TypeError):
            pass

    def __enter__(self):
        self.start()
        return self

    def __exit__(self, _exc_type, _exc, _traceback):
        self.stop()
