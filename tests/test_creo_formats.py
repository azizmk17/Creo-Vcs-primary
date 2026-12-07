from pathlib import Path
from tempfile import TemporaryDirectory
import unittest

from core.integrations.creo_formats import CreoFormatLibrary


class CreoFormatLibraryTests(unittest.TestCase):
    def test_retrieves_formats_for_exact_drawing_and_reuses_local_or_loaded_copies(self):
        with TemporaryDirectory() as directory:
            root = Path(directory)
            library = CreoFormatLibrary(root / "creo_vcs.db")
            local = root / "workspace"
            local.mkdir()
            drawing = root / "assembly.drw.3"
            drawing.write_bytes(b"#UGC:2 DRAWING assembly")
            older_format = root / "a3.frm.2"
            older_format.write_bytes(b"older format")
            latest_format = root / "a3.frm.3"
            latest_format.write_bytes(b"newer format")
            second_format = root / "a4.frm.1"
            second_format.write_bytes(b"other sheet format")

            older = library.remember(drawing, [
                {"name": "a3.frm.2", "source": str(older_format)},
                {"name": "a4.frm.1", "source": str(second_format)},
            ])
            drawing.write_bytes(b"#UGC:2 DRAWING another iteration")
            latest = library.remember(drawing, [{"name": "a3.frm.3", "source": str(latest_format)}])
            older_format.unlink()
            second_format.unlink()
            latest_format.unlink()

            result = library.materialize(older, local, loaded=["A4.FRM"])
            self.assertEqual([str(local / "a3.frm.2")], result["format_paths"])
            self.assertEqual(b"older format", (local / "a3.frm.2").read_bytes())
            self.assertEqual([], result["missing_formats"])
            self.assertFalse((local / "a4.frm.1").exists())

            result = library.materialize(latest, local)
            self.assertEqual([str(local / "a3.frm.2")], result["format_paths"])
            self.assertFalse((local / "a3.frm.3").exists())

    def test_reports_missing_format_without_guessing_another_iteration(self):
        with TemporaryDirectory() as directory:
            root = Path(directory)
            library = CreoFormatLibrary(root / "creo_vcs.db")
            drawing = root / "layout.drw.1"
            drawing.write_bytes(b"#UGC:2 DRAWING layout")
            wrong_format = root / "a3.frm.1"
            wrong_format.write_bytes(b"wrong iteration")
            local = root / "workspace"
            local.mkdir()

            digest = library.remember(drawing, [{"name": "a3.frm.2"}])
            result = library.materialize(digest, local, source_dirs=[root])
            self.assertEqual([], result["format_paths"])
            self.assertEqual(["a3.frm.2"], result["missing_formats"])
