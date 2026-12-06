import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import Mock

from core.services.commit_service import CommitService
from core.services.merge_service import MergeService


class CreoOutputManifestTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.service = object.__new__(CommitService)
        self.destination = self.root / "pending"

    def stage(self, name, contents, kind, cad_id, *, preserve=False, revision=""):
        source = self.root / name
        source.write_bytes(contents)
        rows = self.service._normalize_engineering_attachments([{
            "part_id": 11, "cad_document_id": cad_id, "file_type": kind, "path": str(source),
            "preserve_filename": preserve, "revision": revision}])
        self.service._write_engineering_attachment_manifest(str(self.destination), rows, {11}, "creo-commit")

    def manifest(self):
        return json.loads((self.destination / "_engineering_attachments" / "manifest.json").read_text())["attachments"]

    def test_batch_append_preserves_pdf_and_step_outputs_as_frozen_copies(self):
        self.stage("drawing.pdf", b"%PDF-1.7 geometry", "PDF", 2)
        self.stage("model.step", b"ISO-10303-21; geometry", "STEP", 1)
        (self.root / "drawing.pdf").write_bytes(b"local file changed")
        rows = self.manifest()
        self.assertEqual({"PDF", "STEP"}, {row["file_type"] for row in rows})
        pdf = next(row for row in rows if row["file_type"] == "PDF")
        self.assertEqual(b"%PDF-1.7 geometry", (self.destination / pdf["stored_rel_path"]).read_bytes())

    def test_same_filename_for_distinct_drawings_does_not_drop_an_attachment(self):
        self.stage("drawing.pdf", b"first drawing", "PDF", 2)
        self.stage("drawing.pdf", b"second drawing", "PDF", 3)
        self.assertEqual(2, len(self.manifest()))

    def test_replacing_one_output_preserves_other_outputs(self):
        self.stage("drawing.pdf", b"old drawing", "PDF", 2)
        self.stage("model.step", b"model", "STEP", 1)
        self.stage("drawing.pdf", b"new drawing", "PDF", 2)
        rows = self.manifest()
        self.assertEqual(2, len(rows))
        pdf = next(row for row in rows if row["file_type"] == "PDF")
        self.assertEqual(b"new drawing", (self.destination / pdf["stored_rel_path"]).read_bytes())

    def test_missing_output_does_not_replace_existing_manifest(self):
        self.stage("drawing.pdf", b"drawing", "PDF", 2)
        before = self.manifest()
        with self.assertRaisesRegex(ValueError, "attachment is missing"):
            self.service._write_engineering_attachment_manifest(str(self.destination), [{
                "part_id": 11, "file_type": "STEP", "source_path": str(self.root / "missing.step")}], {11}, "creo-commit")
        self.assertEqual(before, self.manifest())

    def test_generated_filename_and_creo_revision_survive_staging_and_vaulting(self):
        self.stage("Original+Drawing.pdf", b"%PDF test", "PDF", 2, preserve=True, revision="D3")
        row = self.manifest()[0]
        self.assertEqual("Original+Drawing.pdf", row["filename"])
        self.assertEqual("D3", row["revision"])
        merge = object.__new__(MergeService)
        merge.traceability_service = Mock()
        merge.traceability_service.linked_issue_ids_for_commit.return_value = []
        merge._project_version_label = lambda _: "A"
        merge._copy_with_legacy_engineering_name = Mock()
        merge.part_file_service = Mock()
        merge.managed_file_service = Mock()
        stored = {}
        def capture(**kwargs):
            stored.update(kwargs)
            stored["bytes"] = Path(kwargs["source_path"]).read_bytes()
            return 41, 42
        merge.part_file_service.upsert_part_file_version.side_effect = capture
        merge._process_commit_attachments(str(self.destination), "creo-commit", 9)
        self.assertEqual("Original+Drawing.pdf", Path(stored["source_path"]).name)
        self.assertEqual("D3", stored["revision"])
        self.assertEqual(b"%PDF test", stored["bytes"])
        merge._copy_with_legacy_engineering_name.assert_not_called()


if __name__ == "__main__":
    unittest.main()
