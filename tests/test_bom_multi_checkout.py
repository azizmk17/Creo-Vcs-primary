import ast
import os
import re
from pathlib import Path
from types import SimpleNamespace
import unittest
from unittest.mock import Mock


def checkout_page_type():
    source = Path(__file__).resolve().parents[1] / "pages" / "bom_page.py"
    tree = ast.parse(source.read_text(encoding="utf-8"))
    page = next(node for node in tree.body if isinstance(node, ast.ClassDef) and node.name == "BomPage")
    names = {"_tree_checkout_targets", "_run_tree_checkout_action", "_sync_action_ribbon_menus",
             "_sync_visual_action_states", "checkout_part", "checkin_part", "undo_checkout"}
    methods = [node for node in page.body if isinstance(node, ast.FunctionDef) and node.name in names]
    for method in methods:
        method.decorator_list = []
    module = ast.fix_missing_locations(ast.Module(body=[ast.ClassDef(
        name="Page", bases=[], keywords=[], body=methods, decorator_list=[])], type_ignores=[]))
    messages = Mock(Yes=1, Cancel=2)
    file_dialog, input_dialog = Mock(), Mock()
    namespace = {"PDM_OBJECT_KIND_ROLE": "kind", "PDM_CAD_DOCUMENT_ID_ROLE": "cad_id",
                 "PDM_CAD_PAYLOAD_ROLE": "payload", "PDM_OBJECT_ITEM": "ITEM", "PDM_OBJECT_CAD": "CAD",
                 "Qt": SimpleNamespace(UserRole="item_id"), "QMessageBox": messages,
                 "QFileDialog": file_dialog, "QInputDialog": input_dialog, "os": os, "re": re}
    exec(compile(module, str(source), "exec"), namespace)
    return namespace["Page"], messages, file_dialog, input_dialog


class Row:
    def __init__(self, kind="CAD", value=1, **flags):
        self.values = {"kind": kind, "cad_id" if kind == "CAD" else "item_id": value, "payload": {"file_name": f"{value}.prt"}}
        self.flags = flags

    def data(self, column, role):
        return self.values.get(role)


class BomMultiCheckoutTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.page_type, cls.messages, cls.file_dialog, cls.input_dialog = checkout_page_type()

    def setUp(self):
        self.page = self.page_type()
        self.rows = []
        self.tree = SimpleNamespace(selectedItems=lambda: list(self.rows))
        self.page._current_pdm_tree = lambda: self.tree
        self.page._is_folder_tree_item = lambda row: row.flags.get("folder", False)
        self.page._is_lazy_placeholder = lambda row: row.flags.get("placeholder", False)
        self.calls = []
        self.page.bom_service = service = Mock()
        self.page._nexus_checkout_service = Mock(return_value=Mock(active_branch_map=Mock(return_value={})))
        self.page._refresh_pdm_context_rows = Mock()
        service.pdm_service.repo.get_cad_document.side_effect = lambda value: {"file_name": f"{value}.prt"}
        service.pdm_service.repo.list_related_drawings.return_value = []
        service.pdm_service.checkout_target_item_ids.return_value = []
        service.checked_out_cad_for_item.return_value = []
        service.get_part_details.return_value = {}
        service.list_item_cad_associations.return_value = []
        self.page._select_checked_rows_dialog = Mock(return_value=[20])
        for name in ("checkout_pdm_cad_document", "checkin_pdm_cad_document", "undo_checkout_pdm_cad_document",
                     "checkout_item", "checkin_item_data", "undo_item_checkout"):
            getattr(service, name).side_effect = lambda value, *args, operation=name, **kwargs: (
                self.calls.append((operation, value)) or {})
        self.messages.reset_mock()
        self.messages.question.return_value = self.messages.Yes
        self.file_dialog.reset_mock()
        self.input_dialog.reset_mock()
        self.input_dialog.getMultiLineText.return_value = ("Shared comment", True)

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
        def finish(value, path, note, **kwargs):
            self.calls.append(("cad", value))
            self.rows.clear()
        self.file_dialog.getOpenFileNames.return_value = (["20.prt.1", "21.prt.1"], "")
        self.page.bom_service.checkin_pdm_cad_document.side_effect = finish
        self.assertTrue(self.page._run_tree_checkout_action("checkin"))
        self.assertEqual([("cad", 20), ("cad", 21), ("checkin_item_data", 10)], self.calls)
        self.input_dialog.getMultiLineText.assert_called_once()
        self.file_dialog.getOpenFileNames.assert_called_once()
        self.page.bom_service.checkin_item_data.assert_called_once_with(10, "Shared comment")
        self.page._refresh_pdm_context_rows.assert_called_once()

    def test_checkout_reserves_selected_items_before_cad(self):
        self.rows[:] = [Row(value=20), Row("ITEM", 10)]
        self.page._run_tree_checkout_action("checkout")
        self.assertEqual([("checkout_item", 10), ("checkout_pdm_cad_document", 20)], self.calls)
        self.page._select_checked_rows_dialog.assert_called_once()
        self.messages.question.assert_not_called()

    def test_item_checkout_picker_lists_shared_cad_once_and_reserves_only_checked_cad(self):
        self.rows[:] = [Row("ITEM", 10), Row("ITEM", 11)]
        owner = {"id": 20, "file_name": "20.prt", "association_type": "OWNER"}
        image = {"id": 21, "file_name": "21.prt", "association_type": "IMAGE"}
        self.page.bom_service.list_item_cad_associations.side_effect = [[owner], [owner, image]]
        self.page._select_checked_rows_dialog.return_value = [21]
        self.page._run_tree_checkout_action("checkout")
        review = self.page._select_checked_rows_dialog.call_args
        self.assertEqual([owner, image], review.args[2])
        self.assertEqual({20}, review.kwargs["checked_ids"])
        self.assertEqual([("checkout_item", 10), ("checkout_item", 11), ("checkout_pdm_cad_document", 21)], self.calls)
        self.messages.question.assert_not_called()

    def test_cancel_cad_picker_leaves_all_checkouts_untouched(self):
        self.rows[:] = [Row("ITEM", 10), Row("ITEM", 11)]
        self.page.bom_service.list_item_cad_associations.return_value = [{"id": 20, "file_name": "20.prt"}]
        self.page._select_checked_rows_dialog.return_value = None
        self.page._run_tree_checkout_action("checkout")
        self.assertEqual([], self.calls)
        self.page._refresh_pdm_context_rows.assert_not_called()

    def test_undo_finishes_selected_cad_before_item_cleanup(self):
        self.rows[:] = [Row("ITEM", 10), Row(value=20)]
        self.page._run_tree_checkout_action("undo")
        self.assertEqual([("undo_checkout_pdm_cad_document", 20), ("undo_item_checkout", 10)], self.calls)
        self.messages.question.assert_called_once()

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
        self.page.bom_service.checkout_pdm_cad_document.side_effect = [ValueError("Permission denied"), {}]
        self.page._run_tree_checkout_action("checkout")
        self.assertEqual(2, self.page.bom_service.checkout_pdm_cad_document.call_count)
        self.messages.warning.assert_called_once()

    def action_controls(self, permissions):
        self.page.perm = SimpleNamespace(can=lambda permission: permission in permissions)
        class Button:
            def __init__(self):
                self.enabled = False
            def setEnabled(self, enabled):
                self.enabled = bool(enabled)
            def isEnabled(self):
                return self.enabled
        buttons = [Button(), Button(), Button()]
        for name, button in zip(("checkout_part_btn", "checkin_part_btn", "undo_checkout_btn"), buttons):
            setattr(self.page, name, button)
        menu, actions = Button(), [Button(), Button(), Button()]
        self.page._action_ribbon_menu_bindings = [(menu, list(zip(actions, buttons)))]
        return buttons, menu, actions

    def test_designer_multiselection_enables_buttons_and_ribbon_menu(self):
        self.rows[:] = [Row("ITEM", 1), Row("ITEM", 2)]
        buttons, menu, actions = self.action_controls({"commit"})
        self.page._sync_action_ribbon_menus()
        self.assertTrue(all(button.isEnabled() for button in buttons))
        self.assertTrue(menu.isEnabled())
        self.assertTrue(all(action.isEnabled() for action in actions))

    def test_batch_state_is_restored_after_single_row_details_disable_buttons(self):
        self.rows[:] = [Row("ITEM", 1), Row("ITEM", 2)]
        buttons, menu, _actions = self.action_controls({"commit"})
        def details(_mode):
            for button in buttons:
                button.setEnabled(False)
            raise RuntimeError("Details not ready")
        self.page._pdm_scope_path_for_mode = details
        self.page._sync_visual_action_states()
        self.assertTrue(all(button.isEnabled() for button in buttons))
        self.assertTrue(menu.isEnabled())

    def test_view_only_user_does_not_gain_batch_permissions(self):
        self.rows[:] = [Row("ITEM", 1), Row("ITEM", 2)]
        buttons, menu, actions = self.action_controls(set())
        self.page._sync_action_ribbon_menus()
        self.assertFalse(any(button.isEnabled() for button in buttons))
        self.assertFalse(menu.isEnabled())
        self.assertFalse(any(action.isEnabled() for action in actions))

    def test_mixed_cad_and_item_selection_keeps_batch_controls_available(self):
        self.rows[:] = [Row("ITEM", 1), Row("CAD", 2)]
        buttons, _menu, _actions = self.action_controls({"manage_parts"})
        self.page._sync_action_ribbon_menus()
        self.assertTrue(all(button.isEnabled() for button in buttons))


if __name__ == "__main__":
    unittest.main()
