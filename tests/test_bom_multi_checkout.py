import ast
from pathlib import Path
from types import SimpleNamespace
import unittest
from unittest.mock import Mock


def checkout_page_type():
    source = Path(__file__).resolve().parents[1] / "pages" / "bom_page.py"
    tree = ast.parse(source.read_text(encoding="utf-8"))
    page = next(node for node in tree.body if isinstance(node, ast.ClassDef) and node.name == "BomPage")
    names = {"_tree_checkout_targets", "_run_tree_checkout_action", "checkout_part", "checkin_part", "undo_checkout"}
    methods = [node for node in page.body if isinstance(node, ast.FunctionDef) and node.name in names]
    for method in methods:
        method.decorator_list = []
    module = ast.fix_missing_locations(ast.Module(body=[ast.ClassDef(
        name="Page", bases=[], keywords=[], body=methods, decorator_list=[])], type_ignores=[]))
    messages = Mock()
    namespace = {"PDM_OBJECT_KIND_ROLE": "kind", "PDM_CAD_DOCUMENT_ID_ROLE": "cad_id",
                 "PDM_CAD_PAYLOAD_ROLE": "payload", "PDM_OBJECT_ITEM": "ITEM", "PDM_OBJECT_CAD": "CAD",
                 "Qt": SimpleNamespace(UserRole="item_id"), "QMessageBox": messages}
    exec(compile(module, str(source), "exec"), namespace)
    return namespace["Page"], messages


class Row:
    def __init__(self, kind="CAD", value=1, **flags):
        self.values = {"kind": kind, "cad_id" if kind == "CAD" else "item_id": value, "payload": {"name": str(value)}}
        self.flags = flags

    def data(self, column, role):
        return self.values.get(role)


class BomMultiCheckoutTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.page_type, cls.messages = checkout_page_type()

    def setUp(self):
        self.page = self.page_type()
        self.rows = []
        self.tree = SimpleNamespace(selectedItems=lambda: list(self.rows))
        self.page._current_pdm_tree = lambda: self.tree
        self.page._is_folder_tree_item = lambda row: row.flags.get("folder", False)
        self.page._is_lazy_placeholder = lambda row: row.flags.get("placeholder", False)
        self.calls = []
        for name in ("_checkout_pdm_cad_document", "_checkin_pdm_cad_document", "_undo_pdm_cad_checkout",
                     "checkout_part", "checkin_part", "undo_checkout"):
            setattr(self.page, name, Mock(side_effect=lambda value, *args, action=name: self.calls.append((action, value))))
        self.messages.reset_mock()

    def test_targets_deduplicate_occurrences_without_merging_item_and_cad_identity(self):
        self.rows[:] = [Row(value=1), Row(value=1), Row("ITEM", 1), Row(value=2, folder=True),
                        Row(value=3, placeholder=True)]
        self.assertEqual([("CAD", 1), ("ITEM", 1)], [(kind, value) for kind, value, _ in self.page._tree_checkout_targets()])

    def test_context_menu_retains_original_multiselection(self):
        self.rows[:] = [Row(value=1)]
        self.tree._context_menu_selection = [self.rows[0], Row(value=2)]
        self.assertEqual(2, len(self.page._tree_checkout_targets(self.tree)))
        self.assertEqual(1, len(self.page._tree_checkout_targets()))

    def test_checkin_finishes_cad_before_item_and_survives_tree_refresh(self):
        self.rows[:] = [Row("ITEM", 10), Row(value=20), Row(value=21)]
        def finish(value, payload):
            self.calls.append(("cad", value))
            self.rows.clear()
        self.page._checkin_pdm_cad_document.side_effect = finish
        self.assertTrue(self.page._run_tree_checkout_action("checkin"))
        self.assertEqual([("cad", 20), ("cad", 21), ("checkin_part", 10)], self.calls)

    def test_checkout_reserves_selected_items_before_cad(self):
        self.rows[:] = [Row(value=20), Row("ITEM", 10)]
        self.page._run_tree_checkout_action("checkout")
        self.assertEqual([("checkout_part", 10), ("_checkout_pdm_cad_document", 20)], self.calls)

    def test_undo_finishes_selected_cad_before_item_cleanup(self):
        self.rows[:] = [Row("ITEM", 10), Row(value=20)]
        self.page._run_tree_checkout_action("undo")
        self.assertEqual([("_undo_pdm_cad_checkout", 20), ("undo_checkout", 10)], self.calls)

    def test_single_selection_uses_existing_single_object_flow(self):
        self.rows[:] = [Row(value=1)]
        self.assertFalse(self.page._run_tree_checkout_action("checkout"))
        self.assertEqual([], self.calls)

    def test_toolbar_actions_dispatch_multiselection_before_current_row(self):
        self.page._run_tree_checkout_action = Mock(return_value=True)
        for method, action in (("checkout_part", "checkout"), ("checkin_part", "checkin"), ("undo_checkout", "undo")):
            getattr(self.page_type, method)(self.page, False)
            self.page._run_tree_checkout_action.assert_called_with(action)

    def test_unexpected_object_failure_does_not_drop_remaining_selection(self):
        self.rows[:] = [Row(value=1), Row(value=2)]
        self.page._checkout_pdm_cad_document.side_effect = [ValueError("Permission denied"), None]
        self.page._run_tree_checkout_action("checkout")
        self.assertEqual(2, self.page._checkout_pdm_cad_document.call_count)
        self.messages.warning.assert_called_once()


if __name__ == "__main__":
    unittest.main()
