"""Named, machine-local CAD workspaces used for Creo checkouts.

The shared database owns checkout state.  This service owns only local workspace
registration, the exact baseline copied to disk, and change discovery.  A
workspace is intentionally independent from a project; each manifest entry
stores its own project and CAD Document identity.
"""

from __future__ import annotations

import hashlib
import json
import os
import re
import shutil
import socket
import sqlite3
import stat
import tempfile
import uuid
from contextlib import closing
from datetime import datetime, timezone
from pathlib import Path

from config import DB_NAME
from core.services.pdm_service import PdmService
from core.services.project_service import ProjectService
from core.session_manager import SessionManager
from core.integrations.creo_file_validation import is_native_creo_file
from core.integrations.creo_formats import CreoFormatLibrary
from utils import ensure_dir_exists, long_path, safe_copy2, safe_exists, safe_isdir, safe_isfile, safe_listdir, safe_open, safe_remove


_MANIFEST_NAME = ".creovcs-workspace.json"
_REGISTRY_NAME = "registry.json"
_CREO_RE = re.compile(r"^(.*\.(?:prt|asm|drw))\.(\d+)$", re.IGNORECASE)
_CREO_UNVERSIONED_RE = re.compile(r"^(.*\.(?:prt|asm|drw))$", re.IGNORECASE)


def _utc_now() -> str:
    return datetime.now(timezone.utc).isoformat(timespec="seconds")


class CadWorkspaceService:
    """Create, materialize, scan, and safely remove local CAD workspaces."""

    def __init__(
        self,
        root: str | os.PathLike | None = None,
        *,
        pdm_service: PdmService | None = None,
        project_service: ProjectService | None = None,
    ) -> None:
        self.root = Path(root) if root else self.default_root()
        self.root = self.root.expanduser().resolve()
        self.registry_path = self.root / _REGISTRY_NAME
        self.pdm_service = pdm_service or PdmService()
        self.project_service = project_service or ProjectService()
        self.session = SessionManager()
        self.machine_id = socket.gethostname().strip() or "unknown-machine"
        ensure_dir_exists(self.root)

    @staticmethod
    def default_root() -> Path:
        local = os.environ.get("LOCALAPPDATA")
        base = Path(local) if local else Path.home() / "AppData" / "Local"
        return base / "CreoVCS" / "cad-workspaces"

    @staticmethod
    def logical_name(filename: str) -> str:
        name = os.path.basename(str(filename or "").replace("\\", "/")).strip()
        match = _CREO_RE.match(name)
        return match.group(1) if match else name

    @staticmethod
    def _sha256(path: str | os.PathLike) -> str:
        digest = hashlib.sha256()
        with safe_open(path, "rb") as handle:
            for block in iter(lambda: handle.read(1024 * 1024), b""):
                digest.update(block)
        return digest.hexdigest()

    @staticmethod
    def _set_path_editable(path: Path, editable: bool) -> None:
        """Apply the workspace write policy without changing file contents."""
        path = long_path(path)
        current_mode = os.stat(path).st_mode
        if editable:
            os.chmod(path, current_mode | stat.S_IWRITE)
        else:
            os.chmod(
                path,
                current_mode & ~stat.S_IWRITE & ~stat.S_IWGRP & ~stat.S_IWOTH,
            )

    @staticmethod
    def _remove_readonly_and_retry(operation, path, _error) -> None:
        os.chmod(path, os.stat(path).st_mode | stat.S_IWRITE)
        operation(path)

    @staticmethod
    def _read_json(path: Path, default):
        try:
            with safe_open(path, "r", encoding="utf-8") as handle:
                value = json.load(handle)
            return value
        except (OSError, ValueError, TypeError):
            return default

    @staticmethod
    def _write_json(path: Path, value) -> None:
        ensure_dir_exists(path.parent)
        fd, temporary = tempfile.mkstemp(
            prefix=f".{path.name}.", suffix=".tmp", dir=long_path(str(path.parent))
        )
        try:
            with os.fdopen(fd, "w", encoding="utf-8") as handle:
                json.dump(value, handle, indent=2, sort_keys=True)
                handle.flush()
                os.fsync(handle.fileno())
            os.replace(temporary, long_path(path))
        except Exception:
            try:
                safe_remove(temporary)
            except OSError:
                pass
            raise

    def _registry(self) -> dict:
        value = self._read_json(self.registry_path, {"version": 1, "workspaces": []})
        if not isinstance(value, dict):
            value = {"version": 1, "workspaces": []}
        value.setdefault("version", 1)
        value.setdefault("workspaces", [])
        return value

    def _save_registry(self, registry: dict) -> None:
        self._write_json(self.registry_path, registry)

    def workspace_path(self, workspace_id: str) -> Path:
        key = str(workspace_id or "").strip().lower()
        if not re.fullmatch(r"[0-9a-f]{32}", key):
            raise ValueError("The CAD workspace identifier is invalid.")
        path = (self.root / key).resolve()
        if path.parent != self.root:
            raise ValueError("The CAD workspace path is outside the managed root.")
        return path

    def _manifest_path(self, workspace_id: str) -> Path:
        return self.workspace_path(workspace_id) / _MANIFEST_NAME

    def get_workspace(self, workspace_id: str) -> dict | None:
        key = str(workspace_id or "").strip().lower()
        if not re.fullmatch(r"[0-9a-f]{32}", key):
            return None
        registry = self._registry()
        for raw in registry.get("workspaces") or []:
            row = dict(raw or {})
            if str(row.get("id") or "").strip().lower() != key:
                continue
            owner_user_id = row.get("owner_user_id")
            if (
                owner_user_id is not None
                and self.session.user_id is not None
                and int(owner_user_id) != int(self.session.user_id)
            ):
                return None
            path = self.workspace_path(key)
            row.update({
                "id": key,
                "path": str(path),
                "available": safe_isdir(path),
            })
            return row
        return None

    @staticmethod
    def _path_signature(path: Path) -> tuple[int, int] | None:
        try:
            stat = os.stat(long_path(path))
        except OSError:
            return None
        modified_ns = getattr(stat, "st_mtime_ns", int(stat.st_mtime * 1_000_000_000))
        return int(modified_ns), int(stat.st_size)

    def metadata_signature(self, workspace_id: str) -> tuple:
        """Cheap freshness token without parsing the registry or manifest JSON."""
        key = str(workspace_id or "").strip().lower()
        manifest = None
        if re.fullmatch(r"[0-9a-f]{32}", key):
            manifest = self._path_signature(self._manifest_path(key))
        return self._path_signature(self.registry_path), manifest

    def list_workspaces(self) -> list[dict]:
        registry = self._registry()
        rows = []
        for raw in registry.get("workspaces") or []:
            row = dict(raw or {})
            owner_user_id = row.get("owner_user_id")
            if (
                owner_user_id is not None and self.session.user_id is not None
                and int(owner_user_id) != int(self.session.user_id)
            ):
                continue
            workspace_id = str(row.get("id") or "").strip().lower()
            if not re.fullmatch(r"[0-9a-f]{32}", workspace_id):
                continue
            path = self.workspace_path(workspace_id)
            row.update({
                "id": workspace_id,
                "path": str(path),
                "available": safe_isdir(path),
            })
            manifest = self.load_manifest(workspace_id, required=False)
            entries = list((manifest or {}).get("entries", {}).values())
            row["checkout_count"] = len(entries)
            row["project_count"] = len({
                int(entry["project_id"])
                for entry in entries if entry.get("project_id") is not None
            })
            rows.append(row)
        return sorted(
            rows,
            key=lambda item: (
                str(item.get("last_used_at") or ""),
                str(item.get("name") or "").casefold(),
            ),
            reverse=True,
        )

    def create_workspace(self, name: str, description: str = "") -> dict:
        clean_name = " ".join(str(name or "").strip().split())
        if not clean_name:
            raise ValueError("Workspace name is required.")
        if len(clean_name) > 80:
            raise ValueError("Workspace name must contain at most 80 characters.")
        registry = self._registry()
        if any(
            str(row.get("name") or "").casefold() == clean_name.casefold()
            for row in registry.get("workspaces") or []
        ):
            raise ValueError(f'A workspace named "{clean_name}" already exists.')
        workspace_id = uuid.uuid4().hex
        now = _utc_now()
        record = {
            "id": workspace_id,
            "name": clean_name,
            "description": str(description or "").strip(),
            "machine_id": self.machine_id,
            "owner_user_id": int(self.session.user_id)
            if self.session.user_id is not None else None,
            "owner_username": str(self.session.username or ""),
            "created_at": now,
            "last_used_at": now,
        }
        path = self.workspace_path(workspace_id)
        path.mkdir(parents=True, exist_ok=False)
        manifest = {
            "version": 1,
            "workspace_id": workspace_id,
            "name": clean_name,
            "machine_id": self.machine_id,
            "created_at": now,
            "updated_at": now,
            "entries": {},
        }
        try:
            self._write_json(path / _MANIFEST_NAME, manifest)
            registry.setdefault("workspaces", []).append(record)
            self._save_registry(registry)
        except Exception:
            shutil.rmtree(path, ignore_errors=True)
            raise
        return {**record, "path": str(path), "available": True}

    def rename_workspace(self, workspace_id: str, name: str) -> dict:
        clean_name = " ".join(str(name or "").strip().split())
        if not clean_name:
            raise ValueError("Workspace name is required.")
        registry = self._registry()
        key = str(workspace_id).lower()
        rows = registry.get("workspaces") or []
        if any(
            str(row.get("id") or "").lower() != key
            and str(row.get("name") or "").casefold() == clean_name.casefold()
            for row in rows
        ):
            raise ValueError(f'A workspace named "{clean_name}" already exists.')
        target = next((row for row in rows if str(row.get("id") or "").lower() == key), None)
        if target is None:
            raise ValueError("The CAD workspace was not found.")
        target["name"] = clean_name
        target["last_used_at"] = _utc_now()
        manifest = self.load_manifest(key)
        manifest["name"] = clean_name
        manifest["updated_at"] = _utc_now()
        self._write_json(self._manifest_path(key), manifest)
        self._save_registry(registry)
        return self.get_workspace(key)

    def touch_workspace(self, workspace_id: str) -> None:
        registry = self._registry()
        key = str(workspace_id).lower()
        for row in registry.get("workspaces") or []:
            if str(row.get("id") or "").lower() == key:
                row["last_used_at"] = _utc_now()
                self._save_registry(registry)
                return

    def load_manifest(self, workspace_id: str, *, required: bool = True) -> dict:
        path = self._manifest_path(workspace_id)
        manifest = self._read_json(path, None)
        if not isinstance(manifest, dict):
            if required:
                raise ValueError("The CAD workspace manifest is missing or damaged.")
            return {}
        if str(manifest.get("workspace_id") or "").lower() != str(workspace_id).lower():
            if required:
                raise ValueError("The CAD workspace marker does not match its registry entry.")
            return {}
        manifest.setdefault("entries", {})
        return manifest

    def _save_manifest(self, workspace_id: str, manifest: dict) -> None:
        manifest["updated_at"] = _utc_now()
        self._write_json(self._manifest_path(workspace_id), manifest)
        self.touch_workspace(workspace_id)

    def checkout_descriptor(self, workspace_id: str) -> dict:
        workspace = self.get_workspace(workspace_id)
        if not workspace or not workspace.get("available"):
            raise ValueError("The selected CAD workspace is not available on this machine.")
        self.load_manifest(workspace_id)
        return {
            "workspace_id": workspace["id"],
            "workspace_name": workspace["name"],
            "workspace_machine_id": self.machine_id,
        }

    def _project(self, project_id: int) -> dict:
        project = self.project_service.get_project_by_id(int(project_id)) or {}
        if not project:
            raise ValueError("The CAD Document project was not found.")
        return project

    def _candidate_source_paths(self, document: dict) -> list[Path]:
        project = self._project(int(document["project_id"]))
        working_dir = Path(str(project.get("working_directory") or "")).expanduser()
        iteration = self.pdm_service.repo.get_current_cad_iteration(int(document["id"])) or {}
        values = [
            iteration.get("primary_path"),
            document.get("latest_creo_file_name"),
            document.get("file_name"),
        ]
        candidates = []
        for value in values:
            text = str(value or "").strip()
            if not text:
                continue
            path = Path(text).expanduser()
            if not path.is_absolute():
                path = working_dir / path
            try:
                normalized = path.resolve()
            except OSError:
                normalized = path.absolute()
            if normalized not in candidates:
                candidates.append(normalized)
        logical = self.logical_name(str(document.get("file_name") or "")).casefold()
        if safe_isdir(working_dir) and logical:
            versioned = []
            try:
                for filename in safe_listdir(working_dir):
                    path = working_dir / filename
                    match = _CREO_RE.match(filename)
                    if match and match.group(1).casefold() == logical and safe_isfile(path):
                        versioned.append((int(match.group(2)), path.resolve()))
            except OSError:
                pass
            for _version, path in sorted(versioned, reverse=True):
                if path not in candidates:
                    candidates.append(path)
        return candidates

    def resolve_controlled_source(self, document: dict) -> Path:
        for path in self._candidate_source_paths(document):
            if safe_isfile(path):
                return path
        label = document.get("latest_creo_file_name") or document.get("file_name") or document.get("id")
        raise ValueError(f"The controlled CAD file could not be found for {label}.")

    def materialize_cad_document(
        self,
        workspace_id: str,
        cad_document_id: int,
        *,
        preserve_existing: bool = False,
        preserve_local_changes: bool = False,
        source_path: str | os.PathLike | None = None,
        editable: bool = True,
        loaded_formats=(),
    ) -> dict:
        workspace = self.get_workspace(workspace_id)
        if not workspace or not workspace.get("available"):
            raise ValueError("The selected CAD workspace is not available.")
        document = self.pdm_service.repo.get_cad_document(int(cad_document_id))
        if not document:
            raise ValueError("The CAD Document was not found.")
        manifest = self.load_manifest(workspace_id)
        logical = self.logical_name(document.get("file_name") or "")
        logical_key = logical.casefold()
        for raw in manifest.get("entries", {}).values():
            if (
                str(raw.get("logical_file_name") or "").casefold() == logical_key
                and int(raw.get("cad_document_id") or 0) != int(cad_document_id)
            ):
                raise ValueError(
                    f"{logical} already identifies another CAD Document in workspace "
                    f"{workspace['name']}. Choose another workspace."
                )

        path = self.workspace_path(workspace_id)
        existing = [
            child for child in path.iterdir()
            if child.is_file() and self.logical_name(child.name).casefold() == logical_key
            and _CREO_RE.match(child.name)
        ]
        existing_entry = (manifest.get("entries") or {}).get(str(int(cad_document_id)))
        if existing and not existing_entry and not preserve_existing:
            raise ValueError(
                f"Workspace {workspace['name']} already contains unmanaged iterations of "
                f"{logical}. Review that workspace or choose another one."
            )

        preserve_local_file = bool(
            preserve_local_changes and existing_entry and existing
        )
        if preserve_local_file:
            # Keep the user's local edit while retaining the controlled source
            # as the new checkout baseline for later change detection.
            source = self.resolve_controlled_source(document)
            destination = max(
                existing,
                key=lambda candidate: (
                    int(_CREO_RE.match(candidate.name).group(2))
                    if _CREO_RE.match(candidate.name) else 0,
                    candidate.name.casefold(),
                ),
            ).resolve()
        elif source_path:
            source = Path(source_path).expanduser().resolve()
        elif preserve_existing and existing:
            def _version_key(candidate: Path) -> tuple[int, str]:
                match = _CREO_RE.match(candidate.name)
                version = int(match.group(2)) if match else 0
                return version, candidate.name.casefold()
            source = max(existing, key=_version_key).resolve()
        else:
            source = self.resolve_controlled_source(document)
        if not safe_isfile(source):
            raise ValueError("The controlled CAD source file does not exist.")
        baseline_hash = self._sha256(source)
        reused_existing_file = False
        if not preserve_local_file and existing_entry and not source_path:
            def _version_key(candidate: Path) -> tuple[int, str]:
                match = _CREO_RE.match(candidate.name)
                version = int(match.group(2)) if match else 0
                return version, candidate.name.casefold()

            newest_existing = max(existing, key=_version_key) if existing else None
            preferred_name = str(existing_entry.get("baseline_file_name") or "")
            matching_files = [
                candidate for candidate in existing
                if self._sha256(candidate).casefold() == baseline_hash.casefold()
            ]
            if newest_existing in matching_files:
                destination = next(
                    (candidate for candidate in matching_files
                     if candidate.name.casefold() == preferred_name.casefold()),
                    newest_existing,
                ).resolve()
                reused_existing_file = True
        if not preserve_local_file and not reused_existing_file:
            destination = path / source.name
        if safe_exists(destination):
            if (
                self._sha256(destination) != baseline_hash
                and not preserve_existing
                and not preserve_local_file
            ):
                raise ValueError(
                    f"{destination.name} already exists with different content in the workspace."
                )
        else:
            safe_copy2(source, destination)
        self._set_path_editable(destination, bool(editable))

        entry = {
            "cad_document_id": int(cad_document_id),
            "project_id": int(document["project_id"]),
            "logical_file_name": logical,
            "baseline_file_name": destination.name,
            "baseline_sha256": baseline_hash,
            "baseline_cad_revision": str(document.get("revision") or ""),
            "baseline_cad_iteration": int(document.get("iteration") or 0),
            "checkout_user_id": int(document["checked_out_by"])
            if document.get("checked_out_by") is not None else None,
            "editable": bool(editable),
            # When checkout is started from the staging dialog, the source is
            # already the user's workspace file.  The local file should remain
            # stageable immediately after checkout even if it equals the newly
            # recorded baseline hash.
            "stage_ready_after_checkout": bool(source_path or preserve_local_file),
            "materialized_at": _utc_now(),
        }
        manifest.setdefault("entries", {})[str(int(cad_document_id))] = entry
        self._save_manifest(workspace_id, manifest)
        formats = {}
        if logical_key.endswith(".drw"):
            try:
                formats = CreoFormatLibrary(getattr(self.pdm_service, "db_name", DB_NAME)).materialize(
                    self._sha256(destination) if preserve_local_file else baseline_hash,
                    path, loaded=loaded_formats, source_dirs=(source.parent,),
                )
            except (OSError, ValueError) as error:
                formats = {"format_warning": f"{destination.name}: {error}"}
        return {
            **entry,
            **formats,
            "workspace_id": workspace_id,
            "workspace_name": workspace["name"],
            "workspace_path": str(path),
            "path": str(destination),
        }

    def materialize_cad_document_package(
        self,
        workspace_id: str,
        cad_document_id: int,
        *,
        preserve_existing: bool = False,
        preserve_local_changes: bool = False,
        source_path: str | os.PathLike | None = None,
        include_related_drawings: bool = True,
        editable: bool = True,
        loaded_formats=(),
    ) -> list[dict]:
        """Materialize a model CAD Document and its related DRW documents."""
        primary = self.materialize_cad_document(
            workspace_id,
            int(cad_document_id),
            preserve_existing=preserve_existing,
            preserve_local_changes=preserve_local_changes,
            source_path=source_path,
            editable=editable,
            loaded_formats=loaded_formats,
        )
        materialized = [primary]
        if not include_related_drawings:
            return materialized
        document = self.pdm_service.repo.get_cad_document(int(cad_document_id)) or {}
        if str(document.get("category") or "").upper() == "DRAWING":
            return materialized
        for drawing in self.pdm_service.repo.list_related_drawings(int(cad_document_id)) or []:
            materialized.append(
                self.materialize_cad_document(
                    workspace_id,
                    int(drawing["id"]),
                    preserve_existing=True,
                    editable=editable,
                    loaded_formats=loaded_formats,
                )
            )
        return materialized

    def reconcile_cad_document(self, workspace_id: str, cad_document_id: int) -> dict:
        """Archive local Creo iterations, then refresh the workspace from approved CAD."""
        workspace = self.get_workspace(workspace_id)
        if not workspace or not workspace.get("available"):
            raise ValueError("The selected CAD workspace is not available.")
        document = self.pdm_service.repo.get_cad_document(int(cad_document_id))
        if not document:
            raise ValueError("The CAD Document was not found.")
        manifest = self.load_manifest(workspace_id)
        entry_key = str(int(cad_document_id))
        entry = (manifest.get("entries") or {}).get(entry_key) or {}
        logical = self.logical_name(document.get("file_name") or "")
        logical_key = logical.casefold()
        workspace_path = self.workspace_path(workspace_id)
        if document.get("checked_out_by") is not None:
            owner_workspace = str(document.get("checkout_workspace_id") or "").casefold()
            owner_machine = str(document.get("checkout_workspace_machine_id") or "").casefold()
            if owner_workspace != str(workspace_id).casefold() or owner_machine != self.machine_id.casefold():
                raise ValueError(
                    "This CAD Document is actively checked out in another workspace. "
                    "Wait for that checkout to finish before reconciling this copy."
                )
            raise ValueError(
                "Undo or check in this workspace's active CAD checkout before reconciling."
            )

        candidates = sorted(
            (
                child for child in workspace_path.iterdir()
                if child.is_file() and not child.is_symlink()
                and self.logical_name(child.name).casefold() == logical_key
                and (_CREO_RE.match(child.name) or _CREO_UNVERSIONED_RE.match(child.name))
            ),
            key=lambda child: child.name.casefold(),
        )
        source = self.resolve_controlled_source(document)
        source_hash = self._sha256(source)
        token = datetime.now(timezone.utc).strftime("%Y%m%dT%H%M%S%fZ") + "-" + uuid.uuid4().hex[:8]
        archive_dir = workspace_path / ".nexus-drafts" / str(int(cad_document_id)) / token
        archive_dir.mkdir(parents=True, exist_ok=False)
        archived_files = []
        staged_source = workspace_path / f".nexus-refresh-{uuid.uuid4().hex}.tmp"
        installed = False
        try:
            for candidate in candidates:
                archived = archive_dir / candidate.name
                shutil.copy2(candidate, archived)
                digest = self._sha256(archived)
                if digest != self._sha256(candidate):
                    raise ValueError(f"Could not preserve the local draft file {candidate.name}.")
                archived_files.append({
                    "name": candidate.name,
                    "path": archived.relative_to(workspace_path).as_posix(),
                    "sha256": digest,
                })

            shutil.copy2(source, staged_source)
            if self._sha256(staged_source) != source_hash:
                raise ValueError("The approved CAD file changed while reconciliation was running.")
            destination = workspace_path / source.name
            for candidate in candidates:
                if candidate.resolve() != destination.resolve():
                    candidate.unlink()
            os.replace(staged_source, destination)
            installed = True
            self._set_path_editable(destination, False)

            history = list(entry.get("draft_history") or [])
            history.append({
                "captured_at": _utc_now(),
                "archive_directory": archive_dir.relative_to(workspace_path).as_posix(),
                "files": archived_files,
            })
            entry.update({
                "cad_document_id": int(cad_document_id),
                "project_id": int(document["project_id"]),
                "logical_file_name": logical,
                "baseline_file_name": source.name,
                "baseline_sha256": source_hash,
                "baseline_cad_revision": str(document.get("revision") or ""),
                "baseline_cad_iteration": int(document.get("iteration") or 0),
                "checkout_user_id": None,
                "editable": False,
                "stage_ready_after_checkout": False,
                "draft_history": history,
                "reconciled_at": _utc_now(),
            })
            entry.pop("edit_intent", None)
            manifest.setdefault("entries", {})[entry_key] = entry
            self._save_manifest(workspace_id, manifest)
        except Exception:
            if staged_source.exists():
                staged_source.unlink()
            if installed:
                try:
                    destination.unlink()
                except OSError:
                    pass
            for item in archived_files:
                original = workspace_path / item["name"]
                archived = workspace_path / item["path"]
                if archived.is_file() and not original.exists():
                    try:
                        shutil.copy2(archived, original)
                    except OSError:
                        pass
            shutil.rmtree(archive_dir, ignore_errors=True)
            raise

        return {
            "cad_document_id": int(cad_document_id),
            "workspace_id": str(workspace_id),
            "path": str(destination),
            "baseline_cad_revision": entry["baseline_cad_revision"],
            "baseline_cad_iteration": entry["baseline_cad_iteration"],
            "baseline_sha256": source_hash,
            "archived_draft_files": archived_files,
            "archive_directory": str(archive_dir),
        }

    def set_document_files_editable(
        self, workspace_id: str, cad_document_id: int, editable: bool
    ) -> list[str]:
        """Change write access for every local Creo iteration of one document."""
        manifest = self.load_manifest(str(workspace_id))
        entry = (manifest.get("entries") or {}).get(str(int(cad_document_id)))
        if not entry:
            return []
        logical_key = str(entry.get("logical_file_name") or "").casefold()
        changed = []
        for child in self.workspace_path(str(workspace_id)).iterdir():
            if (
                child.is_file()
                and _CREO_RE.match(child.name)
                and self.logical_name(child.name).casefold() == logical_key
            ):
                self._set_path_editable(child, bool(editable))
                changed.append(str(child))
        entry["editable"] = bool(editable)
        self._save_manifest(str(workspace_id), manifest)
        return changed

    def set_edit_intent(
        self,
        workspace_id: str,
        cad_document_id: int,
        user_id: int,
        reason: str = "",
    ) -> dict:
        """Make a local workspace copy editable without granting server checkout."""
        manifest = self.load_manifest(str(workspace_id))
        key = str(int(cad_document_id))
        entry = (manifest.get("entries") or {}).get(key)
        if not entry:
            raise ValueError(
                "The CAD Document is not materialized in the selected Nexus workspace."
            )
        intent = {
            "enabled": True,
            "user_id": int(user_id),
            "reason": str(reason or "").strip(),
            "created_at": _utc_now(),
        }
        entry["edit_intent"] = intent
        entry["editable"] = True
        logical_key = str(entry.get("logical_file_name") or "").casefold()
        changed = []
        try:
            for child in self.workspace_path(str(workspace_id)).iterdir():
                if (
                    child.is_file()
                    and self.logical_name(child.name).casefold() == logical_key
                    and (_CREO_RE.match(child.name) or _CREO_UNVERSIONED_RE.match(child.name))
                ):
                    self._set_path_editable(child, True)
                    changed.append(str(child))
        except OSError as exc:
            raise ValueError(f"Could not make the local CAD copy editable: {exc}")
        manifest["entries"][key] = entry
        self._save_manifest(str(workspace_id), manifest)
        return {**intent, "cad_document_id": int(cad_document_id), "files": changed}

    def get_edit_intent(self, workspace_id: str, cad_document_id: int) -> dict | None:
        try:
            manifest = self.load_manifest(str(workspace_id), required=False)
        except ValueError:
            return None
        entry = (manifest.get("entries") or {}).get(str(int(cad_document_id)))
        intent = (entry or {}).get("edit_intent") if entry else None
        return dict(intent) if isinstance(intent, dict) and intent.get("enabled") else None

    def release_cad_document(self, workspace_id: str | None, cad_document_id: int) -> None:
        if not workspace_id:
            return
        try:
            manifest = self.load_manifest(str(workspace_id))
        except ValueError:
            return
        entries = manifest.setdefault("entries", {})
        entry = entries.get(str(int(cad_document_id)))
        if entry is not None:
            logical_key = str(entry.get("logical_file_name") or "").casefold()
            try:
                for child in self.workspace_path(str(workspace_id)).iterdir():
                    if (
                        child.is_file()
                        and _CREO_RE.match(child.name)
                        and self.logical_name(child.name).casefold() == logical_key
                    ):
                        self._set_path_editable(child, False)
            except OSError:
                pass
            entries.pop(str(int(cad_document_id)), None)
            self._save_manifest(str(workspace_id), manifest)

    def release_approved_cad_document(
        self, workspace_id: str | None, cad_document_id: int
    ) -> None:
        """Retain the local checked-in bytes as the next retrieve baseline."""
        if not workspace_id:
            return
        try:
            manifest = self.load_manifest(str(workspace_id))
            workspace = self.get_workspace(str(workspace_id))
            document = self.pdm_service.repo.get_cad_document(int(cad_document_id))
        except (OSError, ValueError, TypeError):
            return
        if not workspace or not document:
            self.release_cad_document(workspace_id, cad_document_id)
            return

        entry_key = str(int(cad_document_id))
        entry = (manifest.get("entries") or {}).get(entry_key)
        if not entry:
            return
        logical_key = str(entry.get("logical_file_name") or "").casefold()
        path = self.workspace_path(str(workspace_id))
        candidates = sorted(
            (
                child for child in path.iterdir()
                if child.is_file() and _CREO_RE.match(child.name)
                and self.logical_name(child.name).casefold() == logical_key
            ),
            key=lambda candidate: (
                int(_CREO_RE.match(candidate.name).group(2)),
                candidate.name.casefold(),
            ),
        )
        try:
            source = self.resolve_controlled_source(document)
            approved_hash = self._sha256(source)
        except (OSError, ValueError):
            self.release_cad_document(workspace_id, cad_document_id)
            return

        for candidate in candidates:
            self._set_path_editable(candidate, False)
        if not candidates or self._sha256(candidates[-1]).casefold() != approved_hash.casefold():
            # Keep the old baseline so workspace status reports it as stale;
            # never claim different local bytes are the approved version.
            entry["editable"] = False
            entry["stage_ready_after_checkout"] = False
            entry.pop("edit_intent", None)
            self._save_manifest(str(workspace_id), manifest)
            return

        entry.update({
            "cad_document_id": int(cad_document_id),
            "project_id": int(document["project_id"]),
            "logical_file_name": self.logical_name(document.get("file_name") or ""),
            "baseline_file_name": candidates[-1].name,
            "baseline_sha256": approved_hash,
            "baseline_cad_revision": str(document.get("revision") or ""),
            "baseline_cad_iteration": int(document.get("iteration") or 0),
            "checkout_user_id": None,
            "editable": False,
            "stage_ready_after_checkout": False,
            "approved_at": _utc_now(),
        })
        entry.pop("edit_intent", None)
        manifest.setdefault("entries", {})[entry_key] = entry
        self._save_manifest(str(workspace_id), manifest)

    def process_pending_approval_releases(
        self, db_name: str, *, approval_key: str | None = None,
        project_id: int | None = None, limit: int = 100
    ) -> dict:
        """Retry durable workspace cleanup on the machine that owns each workspace."""
        completed = 0
        failed = []
        batch_size = max(1, int(limit))
        while True:
            with closing(sqlite3.connect(db_name, timeout=10)) as conn:
                conn.row_factory = sqlite3.Row
                params = [str(self.machine_id)]
                approval_clause = ""
                project_clause = ""
                if approval_key is not None:
                    approval_clause = "AND approval_key=?"
                    params.append(str(approval_key))
                if project_id is not None:
                    project_clause = "AND project_id=?"
                    params.append(int(project_id))
                params.append(batch_size)
                rows = conn.execute(
                    f"""
                    SELECT id,workspace_id,cad_document_id
                    FROM cad_workspace_release_queue
                    WHERE completed_at IS NULL AND machine_id=? {approval_clause} {project_clause}
                    ORDER BY id LIMIT ?
                    """,
                    tuple(params),
                ).fetchall()
            if not rows:
                break

            batch_failed = []
            for row in rows:
                try:
                    self.release_approved_cad_document(
                        str(row["workspace_id"]), int(row["cad_document_id"])
                    )
                    with closing(sqlite3.connect(db_name, timeout=10)) as conn, conn:
                        conn.execute(
                            """
                            UPDATE cad_workspace_release_queue
                            SET completed_at=datetime('now'),last_error=NULL
                            WHERE id=? AND completed_at IS NULL
                            """,
                            (int(row["id"]),),
                        )
                    completed += 1
                except Exception as exc:
                    with closing(sqlite3.connect(db_name, timeout=10)) as conn, conn:
                        conn.execute(
                            "UPDATE cad_workspace_release_queue SET last_error=? WHERE id=?",
                            (str(exc)[:2000], int(row["id"])),
                        )
                    failed.append(int(row["id"]))
                    batch_failed.append(int(row["id"]))
            if batch_failed or len(rows) < batch_size:
                break
        return {"completed": completed, "failed_ids": failed}

    def scan_workspace(self, workspace_id: str, project_id: int, user_id: int) -> list[dict]:
        workspace = self.get_workspace(workspace_id)
        if not workspace or not workspace.get("available"):
            raise ValueError("The selected CAD workspace is not available.")
        manifest = self.load_manifest(workspace_id)
        path = self.workspace_path(workspace_id)
        grouped: dict[str, list[tuple[int, Path]]] = {}
        with os.scandir(long_path(path)) as files:
            for entry in files:
                if not entry.is_file(follow_symlinks=False):
                    continue
                match = _CREO_RE.match(entry.name)
                if match:
                    grouped.setdefault(match.group(1).casefold(), []).append(
                        (int(match.group(2)), path / entry.name)
                    )
                    continue
                # Show unversioned workspace files as UNMAPPED during check-in.
                unversioned = _CREO_UNVERSIONED_RE.match(entry.name)
                if unversioned:
                    grouped.setdefault(unversioned.group(1).casefold(), []).append(
                        (0, path / entry.name)
                    )

        entries_by_logical = {
            str(entry.get("logical_file_name") or "").casefold(): dict(entry)
            for entry in (manifest.get("entries") or {}).values()
        }
        rows = []
        for logical_key, versions in sorted(grouped.items()):
            _version, candidate = max(versions, key=lambda value: (value[0], value[1].name.casefold()))
            entry = entries_by_logical.get(logical_key, {})
            document = None
            if entry.get("cad_document_id") is not None:
                document = self.pdm_service.repo.get_cad_document(int(entry["cad_document_id"]))
            if document is None:
                document = self.pdm_service.repo.get_cad_document_by_file(int(project_id), candidate.name)
            candidate_hash = self._sha256(candidate)
            baseline_hash = str(entry.get("baseline_sha256") or "")
            modified = bool(not baseline_hash or candidate_hash.casefold() != baseline_hash.casefold())
            status = "UNMAPPED"
            detail = "No managed CAD Document matches this file in the active project."
            selectable = False
            if document:
                document_project = int(document.get("project_id") or 0)
                owner = document.get("checked_out_by")
                baseline_revision = str(entry.get("baseline_cad_revision") or "")
                baseline_iteration = int(entry.get("baseline_cad_iteration") or 0)
                if document_project != int(project_id):
                    status, detail = "OTHER_PROJECT", "This CAD Document belongs to another project."
                elif entry and (
                    baseline_revision != str(document.get("revision") or "")
                    or baseline_iteration != int(document.get("iteration") or 0)
                ):
                    status, detail = (
                        "OUT_OF_DATE",
                        "The approved CAD revision or iteration changed after retrieval. "
                        "Update this workspace copy before check-in.",
                    )
                elif owner is None:
                    status, detail = "NOT_CHECKED_OUT", "Check out this CAD Document before staging it."
                elif int(owner) != int(user_id):
                    status, detail = "CHECKED_OUT_BY_OTHER", "This CAD Document is checked out by another user."
                elif entry.get("stage_ready_after_checkout"):
                    status, detail, selectable = (
                        "READY",
                        "Checked out from this workspace and ready to stage.",
                        True,
                    )
                elif not modified:
                    status, detail = "UNCHANGED", "The latest local content matches the checkout baseline."
                else:
                    status, detail, selectable = "READY", "Modified and ready to stage.", True
                if entry.get("edit_intent") and owner is not None and int(owner) != int(user_id):
                    detail = (
                        "Local edit intent is active; Nexus server check-in remains blocked "
                        "until this CAD Document is checked out by you."
                    )
            elif not is_native_creo_file(candidate, Path(self.logical_name(candidate.name)).suffix):
                status = "INVALID_NATIVE_FILE"
                detail = "This file has a Creo extension but does not have a matching native Creo file header."
            rows.append({
                "workspace_id": workspace_id,
                "workspace_name": workspace["name"],
                "cad_document_id": int(document["id"]) if document else None,
                "project_id": int(document.get("project_id") or 0) if document else None,
                "logical_file_name": self.logical_name(candidate.name),
                "filename": candidate.name,
                "path": str(candidate),
                "candidate_sha256": candidate_hash,
                "baseline_file_name": entry.get("baseline_file_name"),
                "baseline_sha256": baseline_hash or None,
                "baseline_cad_revision": entry.get("baseline_cad_revision"),
                "baseline_cad_iteration": entry.get("baseline_cad_iteration"),
                "modified": modified,
                "status": status,
                "detail": detail,
                "selectable": selectable,
                "edit_intent": bool(entry.get("edit_intent")),
                "server_save_blocked": bool(entry.get("edit_intent")),
            })
        return rows

    def delete_workspace(self, workspace_id: str, *, force: bool = False) -> None:
        workspace = self.get_workspace(workspace_id)
        if not workspace:
            raise ValueError("The CAD workspace was not found.")
        active = self.pdm_service.repo.list_checked_out_cad_by_workspace(str(workspace_id))
        if active:
            labels = ", ".join(str(row.get("file_name") or row.get("id")) for row in active[:4])
            raise ValueError(
                f"Workspace {workspace['name']} still owns active CAD checkouts: {labels}. "
                "Check in or undo those CAD Documents first."
            )
        path = self.workspace_path(workspace_id)
        manifest = self.load_manifest(workspace_id)
        unknown = [child for child in path.iterdir() if child.name != _MANIFEST_NAME]
        if (manifest.get("entries") or unknown) and not force:
            raise ValueError(
                "The workspace still contains CAD or other files. Use confirmed force deletion "
                "only after preserving any work you need."
            )
        # Re-resolve and re-check containment immediately before recursive deletion.
        resolved = path.resolve()
        if resolved.parent != self.root or resolved == self.root:
            raise ValueError("Refusing to delete an unsafe workspace path.")
        marker = self.load_manifest(workspace_id)
        if str(marker.get("workspace_id") or "").lower() != str(workspace_id).lower():
            raise ValueError("Refusing to delete a workspace with an invalid marker.")
        shutil.rmtree(resolved, onerror=self._remove_readonly_and_retry)
        registry = self._registry()
        registry["workspaces"] = [
            row for row in registry.get("workspaces") or []
            if str(row.get("id") or "").lower() != str(workspace_id).lower()
        ]
        self._save_registry(registry)
