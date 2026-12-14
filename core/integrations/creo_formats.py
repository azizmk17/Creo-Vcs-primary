"""Shared Creo format files and the format references of exact drawing contents."""

import json
import os
from pathlib import Path
import re

from core.services.commit_snapshot_service import _digest
from utils import ensure_dir_exists, long_path, safe_copy2, safe_isdir, safe_isfile, safe_listdir, safe_open, shared_temp_file


_FORMAT = re.compile(r'([^<>:"/\\|?*\x00-\x1f]+\.frm)(?:\.(\d+))?', re.IGNORECASE)


def format_name(value):
    name = str(value or "").strip()
    return name if _FORMAT.fullmatch(name) else None


def _format_key(name):
    return _FORMAT.fullmatch(name).group(1).casefold()


def _find_format(directory, name, *, any_version=False):
    if not safe_isdir(directory):
        return None
    wanted = _FORMAT.fullmatch(name)
    matches = []
    for filename in safe_listdir(directory):
        path = directory / filename
        match = _FORMAT.fullmatch(filename)
        if match and match.group(1).casefold() == wanted.group(1).casefold() and safe_isfile(path):
            if path.name.casefold() == name.casefold() and wanted.group(2):
                return path
            matches.append((int(match.group(2) or 0), path))
    if matches and (any_version or not wanted.group(2)):
        return max(matches, key=lambda candidate: (candidate[0], candidate[1].name.casefold()))[1]
    return None


def _atomic_write(destination, write, *, replace=True):
    ensure_dir_exists(destination.parent)
    fd, temporary = shared_temp_file(destination.parent)
    os.close(fd)
    try:
        write(Path(long_path(temporary)))
        if replace:
            os.replace(long_path(temporary), long_path(destination))
        elif os.name == "nt":
            os.rename(long_path(temporary), long_path(destination))
        else:
            os.link(temporary, destination)
    finally:
        Path(long_path(temporary)).unlink(missing_ok=True)


class CreoFormatLibrary:
    def __init__(self, db_name):
        self.root = Path(db_name).resolve().parent / "creo-formats"
        self.files = self.root / "files"

    def remember(self, drawing, references):
        digest = _digest(drawing)
        index = self._index(digest)
        try:
            with safe_open(index, encoding="utf-8") as stream:
                previous = json.load(stream)
        except FileNotFoundError:
            previous = []
        names = {}
        for reference in references:
            name = format_name(reference.get("name"))
            if not name:
                raise ValueError("Invalid Creo drawing format name.")
            source_text = str(reference.get("source") or "")
            if source_text:
                source = Path(source_text).resolve()
                source_name = format_name(source.name)
                if source_name and _format_key(source_name) == _format_key(name) and safe_isfile(source):
                    if _FORMAT.fullmatch(name).group(2) and name.casefold() != source_name.casefold():
                        source = None
                    if source is not None:
                        name = self._import_format(source).name
            if not _FORMAT.fullmatch(name).group(2):
                recorded = [value for value in previous if format_name(value) and _format_key(value) == _format_key(name)]
                if recorded:
                    for value in recorded:
                        names[value.casefold()] = value
                    continue
            names[name.casefold()] = name
        payload = json.dumps(sorted(names.values(), key=str.casefold), ensure_ascii=False)
        _atomic_write(index, lambda path: path.write_text(payload, encoding="utf-8"))
        return digest

    def _index(self, digest):
        return self.root / "drawings" / f"{digest}.json"

    def _import_format(self, source):
        # Keep each native iteration under its original filename. A case-only
        # spelling difference must identify the same library file on Windows.
        destination = self.files / source.name.casefold()
        if not safe_isfile(destination):
            try:
                _atomic_write(destination, lambda path: safe_copy2(source, path), replace=False)
                return destination
            except FileExistsError:
                pass
        if not os.path.samefile(long_path(source), long_path(destination)) and _digest(source) != _digest(destination):
            raise ValueError(
                f"The shared library already contains different contents for {source.name}. "
                "Save a new Creo format iteration to register it."
            )
        return destination

    def materialize(self, digest, directory, *, loaded=(), source_dirs=()):
        try:
            with safe_open(self._index(digest), encoding="utf-8") as stream:
                names = json.load(stream)
        except FileNotFoundError:
            return {"format_metadata_known": False, "format_paths": [], "missing_formats": []}
        directory = Path(directory)
        in_session = {_format_key(name) for value in loaded if (name := format_name(value))}
        paths = {}
        missing = []
        for raw_name in names:
            name = format_name(raw_name)
            if not name or _format_key(name) in in_session:
                continue
            local = _find_format(directory, name, any_version=True)
            if local is None:
                source = _find_format(self.files, name)
                if source is None:
                    for source_dir in source_dirs:
                        if not source_dir:
                            continue
                        source = _find_format(Path(source_dir), name)
                        if source is not None:
                            source = self._import_format(source)
                            break
                if source is None:
                    missing.append(name)
                    continue
                local = directory / source.name
                try:
                    _atomic_write(local, lambda path: safe_copy2(source, path), replace=False)
                except FileExistsError:
                    pass
            paths[_format_key(name)] = str(local)
        return {"format_metadata_known": True, "format_paths": list(paths.values()), "missing_formats": missing}
