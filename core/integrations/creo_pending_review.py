"""Retrieve Creo review packages into the selected local CAD workspace."""

from collections import defaultdict, deque
from pathlib import Path
import re
import stat
import tempfile

from core.services.cad_workspace_service import CadWorkspaceService
from core.integrations.creo_formats import CreoFormatLibrary
from core.services.commit_snapshot_service import _digest
from core.services.master_work_service import MasterWorkService
from utils import safe_copy2, safe_rmtree


_NATIVE_NAME = re.compile(r'[^<>:"/\\|?*\x00-\x1f]+\.(?:prt|asm|drw)(?:\.\d+)?', re.IGNORECASE)
_REVIEW_DIRECTORY = "nexus-creo-pending-reviews"


def is_pending_review_path(path):
    candidate = Path(path).resolve()
    return any(
        directory.name.casefold().startswith("review-")
        and directory.parent.name.casefold() == _REVIEW_DIRECTORY
        for directory in (candidate, *candidate.parents)
    )


def _logical_name(filename):
    return CadWorkspaceService.logical_name(str(filename or "")).casefold()


def materialize_pending_review(
    working_directory, project_id, commit_id, rows, selected, snapshots, pdm_repo, db_name, *,
    workspace_path, loaded_formats=(),
):
    """Copy selected submitted CAD and its dependency closure from the two authoritative stores."""
    master = Path(working_directory).resolve()
    commits = master / "commits"
    snapshot = snapshots.verify_pending_snapshot(
        commits, project_id, commit_id, rows, check_current=False, include_structure=True,
    )
    submitted = {}
    for row in rows:
        filename = str(row.get("filename") or "")
        if not _NATIVE_NAME.fullmatch(filename):
            raise ValueError("The submission contains an invalid Creo filename.")
        logical = _logical_name(filename)
        previous = submitted.setdefault(logical, filename)
        if previous.casefold() != filename.casefold():
            raise ValueError(f"The submission has multiple iterations of {logical}. Creo can open only one.")
    roots = []
    for filename in selected:
        name = _logical_name(filename)
        if name not in submitted or submitted[name].casefold() != filename.casefold():
            raise ValueError(f"{filename} is not part of this submission. Reopen the Pending Commits list.")
        if name not in roots:
            roots.append(name)

    structure = snapshot["_structure"]
    staged_dependencies = defaultdict(set)
    staged_drawings = set()
    complete_assemblies = {_logical_name(name) for name in structure.get("complete_assemblies", [])}
    for member in structure.get("members", []):
        staged_dependencies[_logical_name(member["parent_file_name"])].add(_logical_name(member["child_file_name"]))
    for relation in structure.get("drawings", []):
        drawing = _logical_name(relation["drawing_file_name"])
        staged_dependencies[drawing].add(_logical_name(relation["model_file_name"]))
        staged_drawings.add(drawing)

    manifest = MasterWorkService.read_manifest(master, db_name=db_name)
    master_records = manifest.get("files") or {}
    legacy_master = None
    files = {}
    pending = deque(roots)
    while pending:
        name = pending.popleft()
        if name in files:
            continue
        if not _NATIVE_NAME.fullmatch(name):
            raise ValueError(f"Invalid CAD dependency name: {name}")
        document = pdm_repo.get_cad_document_by_file(project_id, name)
        if name in submitted:
            filename = submitted[name]
            record = snapshot[filename.casefold()]
            files[name] = (filename, commits / record["path"], record["sha256"], "commit")
        else:
            master_record = master_records.get(name)
            if master_record is None:
                published_name = str((document or {}).get("latest_creo_file_name") or "")
                if _NATIVE_NAME.fullmatch(published_name) and _logical_name(published_name) == name:
                    master_record = {"path": published_name}
                else:
                    if legacy_master is None:
                        legacy_master = MasterWorkService.latest_native_files(master)
                    fallback = legacy_master.get(name)
                    if not fallback:
                        raise FileNotFoundError(f"Required dependency {name} is missing from Master.")
                    master_record = {"path": fallback[1]}
            source = MasterWorkService.native_path(master, master_record)
            if _logical_name(source.name) != name or not source.is_file():
                raise FileNotFoundError(f"The published Master dependency {name} is missing.")
            files[name] = (source.name, source, master_record.get("sha256"), "master")

        # A complete Creo snapshot replaces the corresponding Master relationship set.
        references = set(staged_dependencies[name]) if name in submitted else set()
        if name in submitted and (name in complete_assemblies or name in staged_drawings):
            pending.extend(sorted(references))
            continue
        if document and name.endswith(".asm"):
            for member in pdm_repo.list_cad_members(int(document["id"])):
                child = pdm_repo.get_cad_document(int(member["child_cad_document_id"]))
                if not child or int(child["project_id"]) != project_id:
                    raise ValueError(f"A dependency of {name} is missing from the active project.")
                references.add(_logical_name(child["file_name"]))
        elif document and name.endswith(".drw"):
            owner_id = document.get("drawing_owner_cad_document_id")
            if owner_id:
                owner = pdm_repo.get_cad_document(int(owner_id))
                if not owner or int(owner["project_id"]) != project_id:
                    raise ValueError(f"The bound model for {name} is missing from the active project.")
                references.add(_logical_name(owner["file_name"]))
        pending.extend(sorted(references))

    workspace = Path(workspace_path).resolve()
    if not workspace.is_dir():
        raise ValueError("The selected local CAD workspace is unavailable.")
    root = workspace / _REVIEW_DIRECTORY
    root.mkdir(exist_ok=True)
    if root.resolve() != root:
        raise ValueError("The Pending review directory must be inside the selected local workspace.")
    folder = Path(tempfile.mkdtemp(prefix="review-", dir=root))
    library = CreoFormatLibrary(db_name)
    try:
        package = []
        for filename, source, digest, source_type in files.values():
            destination = folder / filename
            safe_copy2(source, destination)
            if digest and _digest(destination) != digest:
                raise ValueError(f"{filename} changed while preparing the review copy.")
            destination.chmod(stat.S_IREAD)
            row = {"filename": filename, "path": str(destination), "source": source_type}
            if _logical_name(filename).endswith(".drw"):
                try:
                    row.update(library.materialize(digest or _digest(destination), workspace,
                                                   loaded=loaded_formats, source_dirs=(source.parent, master)))
                except (OSError, ValueError) as error:
                    row["format_warning"] = f"{filename}: {error}"
            package.append(row)
    except Exception:
        for path in folder.iterdir():
            path.chmod(stat.S_IREAD | stat.S_IWRITE)
        safe_rmtree(folder)
        raise
    return {
        "directory": str(folder),
        "files": package,
        "root_files": [files[name][0] for name in roots],
    }
