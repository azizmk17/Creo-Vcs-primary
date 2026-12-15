import tempfile
import unittest
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import Mock

from core.integrations.creo_bridge import BridgeApiError, CreoBridgeController
from utils import ensure_dir_exists, safe_open


class DelegatedCheckinTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.source = self.root / "bracket.prt.3"
        self.source.write_bytes(b"#UGC:2 PART test content")
        self.designer = SimpleNamespace(id=8, username="designer")
        self.session = SimpleNamespace(user_id=7, project_id=9, username="master")
        self.documents = {1: {"id": 1, "project_id": 9, "file_name": "bracket.prt",
                              "category": "COMPONENT", "checked_out_by": None}}
        self.repo = Mock()
        self.repo.list_cad_members.return_value = []
        self.repo.list_checkout_target_item_ids.return_value = []
        self.repo.list_cad_checkout_item_ids.return_value = []
        self.repo.get_cad_document_by_file.side_effect = lambda project, name: next(
            (dict(row) for row in self.documents.values()
             if row["project_id"] == project and row["file_name"] == name), None)
        self.repo.get_cad_document.side_effect = lambda cad_id: dict(self.documents[cad_id])
        self.bom = Mock()
        self.bom.bom_repo.get_by_id.side_effect = lambda item_id: SimpleNamespace(name="Machine Frame")
        self.bom.checkout_pdm_cad_document.side_effect = self.checkout
        self.item_locks = {}
        self.bom.lock_repo.get_by_part.side_effect = self.item_locks.get
        self.bom.checkout_part.side_effect = lambda item_id, **kw: self.item_locks.update({
            item_id: SimpleNamespace(user_id=kw["as_user_id"])})
        self.service = Mock()
        self.service.commit_repository.get_pending_rows_by_base_filename.return_value = []
        self.service.user_service.get_user_by_username.return_value = self.designer
        self.service.user_service.get_all_users.return_value = [self.designer]
        self.service.commit_file.return_value = {"commit_id": "pending-1"}
        self.permission = Mock()
        self.permission.user_has_permission.return_value = True
        self.controller = CreoBridgeController(
            session=self.session,
            project_service=SimpleNamespace(get_project_by_id=lambda _: {
                "id": 9, "working_directory": str(self.root / "project")},
                get_users_for_project=lambda _: [{"id": 8, "username": "designer"}]),
            permission_repo=self.permission,
            bom_service_factory=lambda: self.bom,
            pdm_service_factory=lambda: SimpleNamespace(repo=self.repo),
            commit_service_factory=lambda: self.service,
        )
        self.body = {"designer": "designer", "paths": [str(self.source)], "note": "Fix bracket"}

    def checkout(self, cad_id, *, as_user_id, explicit_item_checkout, checkout_related_drawings=False):
        self.documents[cad_id]["checked_out_by"] = as_user_id

    def submit(self):
        return self.controller.dispatch("POST", "/api/v1/checkin/delegated", {}, self.body)

    def assert_blocked(self, code):
        with self.assertRaises(BridgeApiError) as caught:
            self.submit()
        self.assertEqual(code, caught.exception.code)
        self.bom.checkout_pdm_cad_document.assert_not_called()
        self.service.commit_file.assert_not_called()

    def test_external_file_checks_out_as_designer_and_audits_actual_actor(self):
        result = self.submit()
        self.assertFalse(result["checkin"]["finalized"])
        self.bom.checkout_pdm_cad_document.assert_called_once_with(
            1, as_user_id=8, explicit_item_checkout=True, checkout_related_drawings=False)
        args, kwargs = self.service.commit_file.call_args
        self.assertEqual([str(self.source.resolve())], args[1])
        self.assertEqual("designer", args[2])
        self.assertNotIn("workspace_expectations", kwargs)
        self.assertEqual(7, self.service.emit_project_event.call_args.kwargs["actor_user_id"])
        self.assertEqual(7, self.session.user_id)

    def test_designer_list_contains_only_assigned_project_users(self):
        self.service.user_service.get_all_users.return_value = [
            self.designer, SimpleNamespace(id=99, username="global-admin")]
        result = self.controller.delegated_designers()
        self.assertEqual([{"id": 8, "username": "designer"}], result["designers"])
        self.service.user_service.get_all_users.assert_not_called()

    def test_unassigned_user_is_rejected_even_with_commit_permission(self):
        self.controller.project_service.get_users_for_project = lambda _: []
        self.assert_blocked("invalid_designer")

    def test_project_assignment_is_rechecked_after_review(self):
        self.controller.delegated_checkin(self.body, plan_only=True)
        self.controller.project_service.get_users_for_project = lambda _: []
        self.assert_blocked("invalid_designer")

    def test_existing_designer_checkout_is_preserved(self):
        self.documents[1].update(checked_out_by=8, checkout_workspace_id="elsewhere")
        self.submit()
        self.bom.checkout_pdm_cad_document.assert_not_called()
        self.service.commit_file.assert_called_once()

    def test_master_mode_reviews_pending_duplicates_before_acquiring_checkout(self):
        self.body["master_mode"] = True
        self.service.commit_repository.get_pending_rows_by_base_filename.return_value = [
            {"id": 21, "designer": 8, "commit_id": "existing-pending"},
        ]
        self.service.pending_replacement_reason.return_value = ""
        plan = self.controller.delegated_checkin(self.body, plan_only=True)
        self.assertEqual([{"file_name": "bracket.prt", "reason": "", "row_ids": [21]}], plan["pending_duplicates"])
        self.assert_blocked("pending_file_conflict")
        self.body["pending_replacements"] = {"bracket.prt": [21]}
        self.submit()
        self.assertEqual({"bracket.prt": [21]}, self.service.commit_file.call_args.kwargs["pending_replacements"])
        self.assertEqual("existing-pending", self.service.commit_file.call_args.kwargs["target_commit_id"])

    def test_non_master_cannot_submit_or_list_designers(self):
        self.permission.user_has_permission.side_effect = lambda _user, permission, _project: permission != "merge"
        self.assert_blocked("permission_denied")
        with self.assertRaises(BridgeApiError):
            self.controller.dispatch("GET", "/api/v1/checkin/designers", {}, {})
        for phase in ("plan", "checkout"):
            with self.assertRaises(BridgeApiError) as caught:
                self.controller.dispatch("POST", "/api/v1/checkin/delegated/" + phase, {}, self.body)
            self.assertEqual("permission_denied", caught.exception.code)

    def test_designer_must_have_project_commit_permission(self):
        self.permission.user_has_permission.side_effect = lambda user, _permission, _project: user != 8
        self.assert_blocked("invalid_designer")

    def test_other_owner_cannot_be_overridden(self):
        self.documents[1]["checked_out_by"] = 10
        self.assert_blocked("not_checkout_owner")

    def test_wrong_project_filename_cannot_be_submitted(self):
        self.documents[1]["project_id"] = 10
        self.assert_blocked("cad_not_found")

    def test_disguised_native_file_cannot_be_submitted(self):
        self.source.write_bytes(b"not Creo")
        self.assert_blocked("invalid_cad_file")

    def test_unversioned_file_is_rejected_before_creating_checkout(self):
        source = self.root / "bracket.prt"
        source.write_bytes(self.source.read_bytes())
        self.body["paths"] = [str(source)]
        self.assert_blocked("invalid_cad_file")

    def test_entire_selection_is_validated_before_acquiring_any_checkout(self):
        missing = self.root / "unknown.prt.1"
        missing.write_bytes(self.source.read_bytes())
        self.body["paths"].append(str(missing))
        self.assert_blocked("cad_not_found")

    def test_released_file_cannot_be_submitted(self):
        self.documents[1]["lifecycle_state"] = "RELEASED"
        self.assert_blocked("lifecycle_conflict")

    def test_duplicate_iterations_cannot_be_selected_together(self):
        second = self.root / "bracket.prt.4"
        second.write_bytes(self.source.read_bytes())
        self.body["paths"].append(str(second))
        self.assert_blocked("duplicate_identity")

    def add_drawing(self):
        drawing = self.root / "layout.drw.1"
        drawing.write_bytes(b"#UGC:2 DRAWING test")
        self.documents[2] = {"id": 2, "project_id": 9, "file_name": "layout.drw",
                             "category": "DRAWING", "drawing_owner_cad_document_id": 1,
                             "checked_out_by": None}
        self.body["paths"] = [str(drawing)]
        return drawing

    def test_drawing_automatically_includes_saved_bound_model(self):
        drawing = self.add_drawing()
        self.submit()
        paths = self.service.commit_file.call_args.args[1]
        self.assertEqual({str(drawing.resolve()), str(self.source.resolve())}, set(paths))
        self.assertEqual([1, 2], [call.args[0] for call in self.bom.checkout_pdm_cad_document.call_args_list])

    def test_missing_bound_model_blocks_before_checkout(self):
        self.add_drawing()
        self.source.unlink()
        self.assert_blocked("dependency_source_required")

    def test_missing_drawing_model_can_be_omitted_after_review(self):
        drawing = self.add_drawing()
        self.source.unlink()
        self.body["review_dependency_warnings"] = True
        plan = self.controller.delegated_checkin(self.body, plan_only=True)
        self.assertIn("bracket.prt", plan["dependency_warnings"][0])
        self.assert_blocked("dependency_review_required")

        self.body["accepted_dependency_warnings"] = plan["dependency_warnings"]
        self.submit()
        self.assertEqual([str(drawing.resolve())], self.service.commit_file.call_args.args[1])
        self.assertEqual([2], self.service.commit_file.call_args.kwargs["drawings_with_reviewed_model_omission"])
        self.assertEqual([2], [call.args[0] for call in self.bom.checkout_pdm_cad_document.call_args_list])

    def test_skip_keeps_related_drawing_model_out_of_commit_without_a_warning(self):
        drawing = self.add_drawing()
        self.body.update(review_dependency_warnings=True, explicit_skipped_file_names=["bracket.prt"],
                         available_paths=[str(self.source)])
        plan = self.controller.delegated_checkin(self.body, plan_only=True)
        self.assertEqual([], plan["dependency_warnings"])
        self.submit()
        self.assertEqual([str(drawing.resolve())], self.service.commit_file.call_args.args[1])

    def test_session_source_can_resolve_dependency_in_another_directory(self):
        drawing = self.add_drawing()
        folder = self.root / "models"
        folder.mkdir()
        moved = folder / self.source.name
        self.source.rename(moved)
        self.body["available_paths"] = [str(moved)]
        self.submit()
        self.assertEqual({str(drawing.resolve()), str(moved.resolve())}, set(self.service.commit_file.call_args.args[1]))

    def test_nested_assembly_dependencies_and_cycles_are_added_once(self):
        self.add_drawing()
        assembly = self.root / "machine.asm.2"
        assembly.write_bytes(b"#UGC:2 ASSEMBLY test")
        self.documents[3] = {"id": 3, "project_id": 9, "file_name": "machine.asm",
                             "category": "ASSEMBLY", "checked_out_by": None}
        self.documents[2]["drawing_owner_cad_document_id"] = 3
        self.repo.list_cad_members.side_effect = lambda cad_id: [{"child_cad_document_id": 1}] if cad_id == 3 else []
        self.body["dependencies"] = {"bracket.prt": ["machine.asm"]}
        self.submit()
        self.assertEqual(3, len(self.service.commit_file.call_args.args[1]))

    def test_live_session_dependencies_are_included_and_unselected_files_are_omitted(self):
        self.add_drawing()
        other = self.root / "other.prt.1"
        other.write_bytes(self.source.read_bytes())
        self.documents[3] = {"id": 3, "project_id": 9, "file_name": "other.prt",
                             "category": "COMPONENT", "checked_out_by": None}
        self.body["paths"] = [str(self.source)]
        self.body["available_paths"] = [str(other)]
        self.submit()
        self.assertEqual([str(self.source.resolve())], self.service.commit_file.call_args.args[1])
        self.service.commit_file.reset_mock()
        self.body["dependencies"] = {"bracket.prt": ["other.prt"]}
        self.submit()
        self.assertEqual({str(self.source.resolve()), str(other.resolve())}, set(self.service.commit_file.call_args.args[1]))

    def test_blocked_automatic_dependency_prevents_all_checkouts(self):
        self.add_drawing()
        self.documents[1]["checked_out_by"] = 99
        self.assert_blocked("not_checkout_owner")

    def test_plan_is_read_only_and_checkout_phase_does_not_stage(self):
        self.add_drawing()
        plan = self.controller.dispatch("POST", "/api/v1/checkin/delegated/plan", {}, self.body)
        self.assertEqual([1, 2], plan["cad_document_ids"])
        self.bom.checkout_pdm_cad_document.assert_not_called()
        self.service.commit_file.assert_not_called()
        self.body["expected_cad_document_ids"] = plan["cad_document_ids"]
        self.controller.dispatch("POST", "/api/v1/checkin/delegated/checkout", {}, self.body)
        self.assertEqual(8, self.documents[1]["checked_out_by"])
        self.assertEqual(8, self.documents[2]["checked_out_by"])
        self.service.commit_file.assert_not_called()

    def test_dependency_changes_after_review_are_blocked(self):
        self.add_drawing()
        self.body["expected_cad_document_ids"] = [2]
        self.assert_blocked("dependencies_changed")

    def test_unknown_live_dependency_blocks_before_checkout(self):
        self.body["dependencies"] = {"bracket.prt": ["missing.prt"]}
        self.assert_blocked("dependency_source_required")

    def test_master_mode_can_submit_assembly_without_unmanaged_cover(self):
        assembly = self.root / "machine.asm.2"
        assembly.write_bytes(b"#UGC:2 ASSEMBLY test")
        cover = self.root / "cover.prt.1"
        cover.write_bytes(self.source.read_bytes())
        self.documents[2] = {"id": 2, "project_id": 9, "file_name": "machine.asm",
                             "category": "ASSEMBLY", "checked_out_by": None}
        self.body.update(paths=[str(assembly)], master_mode=True,
                         dependencies={"machine.asm": ["cover.prt", "bracket.prt"]})

        plan = self.controller.delegated_checkin(self.body, plan_only=True)
        self.assertEqual([2], plan["cad_document_ids"])
        self.assertEqual([str(assembly.resolve())], plan["paths"])
        self.assertTrue(any("cover.prt has no managed CAD Document" in warning
                            for warning in plan["master_warnings"]))
        self.assert_blocked("master_checkin_review_required")

        self.body.update(expected_cad_document_ids=plan["cad_document_ids"],
                         accepted_master_warnings=plan["master_warnings"])
        self.controller.delegated_checkin(self.body, checkout_only=True)
        self.body["paths"] = plan["paths"]
        self.submit()

        self.bom.checkout_pdm_cad_document.assert_called_once_with(
            2, as_user_id=8, explicit_item_checkout=True, checkout_related_drawings=False)
        self.assertEqual([str(assembly.resolve())], self.service.commit_file.call_args.args[1])

    def test_master_mode_warns_about_unloaded_registered_component_in_checkout_and_stage(self):
        assembly = self.root / "new_asm.asm.7"
        assembly.write_bytes(b"#UGC:2 ASSEMBLY test")
        self.documents[2] = {"id": 2, "project_id": 9, "file_name": "new_asm.asm",
                             "category": "ASSEMBLY", "checked_out_by": None}
        self.documents[3] = {"id": 3, "project_id": 9, "file_name": "test.prt",
                             "category": "COMPONENT", "checked_out_by": 99}
        self.repo.list_cad_members.side_effect = lambda cad_id: [{"child_cad_document_id": 3}] if cad_id == 2 else []
        self.body.update(paths=[str(assembly)], master_mode=True)

        plan = self.controller.delegated_checkin(self.body, plan_only=True)
        self.assertTrue(plan["master_mode_active"])
        self.assertEqual([2], plan["cad_document_ids"])
        self.assertEqual(["new_asm.asm: Dependency test.prt was not selected and will be excluded."],
                         plan["master_warnings"])
        self.body.update(accepted_master_warnings=plan["master_warnings"],
                         expected_cad_document_ids=plan["cad_document_ids"])

        self.controller.delegated_checkin(self.body, checkout_only=True)
        self.submit()

        self.bom.checkout_pdm_cad_document.assert_called_once_with(
            2, as_user_id=8, explicit_item_checkout=True, checkout_related_drawings=False)
        self.assertEqual([str(assembly.resolve())], self.service.commit_file.call_args.args[1])

    def test_cross_project_assembly_dependency_is_blocked(self):
        self.documents[1]["category"] = "ASSEMBLY"
        self.documents[2] = {"id": 2, "project_id": 99, "file_name": "foreign.prt"}
        self.repo.list_cad_members.return_value = [{"child_cad_document_id": 2}]
        self.assert_blocked("wrong_project")

    def test_bound_model_uses_highest_saved_iteration_when_not_in_session(self):
        self.add_drawing()
        newest = self.root / "bracket.prt.10"
        newest.write_bytes(self.source.read_bytes())
        self.submit()
        self.assertIn(str(newest.resolve()), self.service.commit_file.call_args.args[1])
        self.assertNotIn(str(self.source.resolve()), self.service.commit_file.call_args.args[1])

    def test_skipped_dependency_is_neither_committed_nor_checked_out(self):
        self.add_drawing()
        self.body["paths"] = [str(self.source)]
        self.body["dependencies"] = {"bracket.prt": ["layout.drw"]}
        self.body["skipped_file_names"] = ["LAYOUT.DRW"]
        self.submit()
        self.assertEqual([str(self.source.resolve())], self.service.commit_file.call_args.args[1])
        self.bom.checkout_pdm_cad_document.assert_called_once_with(1, as_user_id=8, explicit_item_checkout=True, checkout_related_drawings=False)

    def test_master_mode_warns_only_about_dependencies_the_script_excludes(self):
        self.body.update(
            master_mode=True,
            dependencies={"bracket.prt": ["explicit.prt", "automatic.prt"]},
            skipped_file_names=["explicit.prt", "automatic.prt"],
            explicit_skipped_file_names=["explicit.prt"],
        )
        plan = self.controller.delegated_checkin(self.body, plan_only=True)
        self.assertEqual([1], plan["cad_document_ids"])
        self.assertEqual(1, len(plan["master_warnings"]))
        self.assertIn("automatic.prt", plan["master_warnings"][0])

    def test_skipped_drawing_owner_blocks_instead_of_overriding_skip(self):
        self.add_drawing()
        self.body["skipped_file_names"] = ["bracket.prt"]
        self.assert_blocked("drawing_model_required")

    def test_missing_source_for_skipped_dependency_does_not_block(self):
        self.body["dependencies"] = {"bracket.prt": ["missing.prt"]}
        self.body["skipped_file_names"] = ["missing.prt"]
        self.submit()
        self.service.commit_file.assert_called_once()

    def test_selected_and_skipped_same_file_is_rejected(self):
        self.body["skipped_file_names"] = ["bracket.prt"]
        self.assert_blocked("selected_and_skipped")

    def test_missing_item_checkout_is_reported_by_plan_and_requires_consent(self):
        self.repo.list_checkout_target_item_ids.return_value = [11]
        plan = self.controller.dispatch("POST", "/api/v1/checkin/delegated/plan", {}, self.body)
        self.assertEqual([{"item_id": 11, "item_name": "Machine Frame", "cad_file_names": ["bracket.prt"]}], plan["missing_item_checkouts"])
        self.assert_blocked("item_checkout_required")
        self.bom.checkout_part.assert_not_called()

    def test_confirmed_item_checkout_uses_designer_and_is_verified(self):
        self.repo.list_checkout_target_item_ids.return_value = [11]
        self.body["checkout_item_ids"] = [11]
        self.submit()
        self.bom.checkout_part.assert_called_once_with(11, as_user_id=8, exact_item=True, checkout_origin="ITEM")
        self.assertEqual(8, self.item_locks[11].user_id)
        self.service.commit_file.assert_called_once()

    def test_item_owned_by_another_user_blocks_even_with_consent(self):
        self.repo.list_checkout_target_item_ids.return_value = [11]
        self.item_locks[11] = SimpleNamespace(user_id=9)
        self.body["checkout_item_ids"] = [11]
        self.assert_blocked("item_checkout_conflict")
        self.bom.checkout_part.assert_not_called()

    def test_existing_designer_item_checkout_is_preserved(self):
        self.repo.list_cad_checkout_item_ids.return_value = [11]
        self.item_locks[11] = SimpleNamespace(user_id=8)
        self.submit()
        self.bom.checkout_part.assert_not_called()

    def test_item_is_checked_even_when_cad_is_already_checked_out(self):
        self.documents[1]["checked_out_by"] = 8
        self.repo.list_checkout_target_item_ids.return_value = [11]
        self.assert_blocked("item_checkout_required")

    def test_unsuccessful_item_checkout_blocks_staging(self):
        self.repo.list_checkout_target_item_ids.return_value = [11]
        self.body["checkout_item_ids"] = [11]
        self.bom.checkout_part.side_effect = None
        with self.assertRaises(BridgeApiError) as caught:
            self.submit()
        self.assertEqual("item_checkout_required", caught.exception.code)
        self.service.commit_file.assert_not_called()

    def test_staging_failure_keeps_explicit_checkout_for_retry(self):
        self.service.commit_file.side_effect = ValueError("Pending conflict")
        with self.assertRaisesRegex(ValueError, "Pending conflict"):
            self.submit()
        self.assertEqual(8, self.documents[1]["checked_out_by"])
        self.bom.undo_checkout_pdm_cad_document.assert_not_called()
        self.service.emit_project_event.assert_not_called()

    def test_generated_step_is_associated_with_the_native_cad_items(self):
        output = self.root / "bracket.step"
        output.write_bytes(b"ISO-10303-21; END-ISO-10303-21;")
        self.service._item_ids_for_cad_commit.return_value = [11, 12]
        self.body["generated_outputs"] = [{"cad_document_id": 1, "file_type": "STEP", "path": str(output), "revision": "M2"}]
        self.submit()
        attachments = self.service.commit_file.call_args.kwargs["engineering_attachments"]
        self.assertEqual([11, 12], [row["part_id"] for row in attachments])
        self.assertTrue(all(row["file_role"] == "exported_step" for row in attachments))
        self.assertTrue(all(row["cad_document_id"] == 1 for row in attachments))
        self.assertTrue(all(row["revision"] == "M2" and row["preserve_filename"] for row in attachments))

    def test_long_saved_cad_and_generated_output_reach_commit_staging(self):
        deep = Path(*(["engineering-folder-" + "x" * 52] * 4))
        source = self.root / "workspace" / deep / self.source.name
        output = self.root / "generated" / deep / "bracket.step"
        for path, contents in ((source, b"#UGC:2 PART test content"), (output, b"ISO-10303-21;")):
            ensure_dir_exists(path.parent)
            with safe_open(path, "wb") as stream:
                stream.write(contents)
        self.service._item_ids_for_cad_commit.return_value = [11]
        self.body["paths"] = [str(source)]
        self.body["generated_outputs"] = [{"cad_document_id": 1, "file_type": "STEP", "path": str(output)}]
        self.submit()
        args, kwargs = self.service.commit_file.call_args
        self.assertEqual([source.resolve()], [Path(path) for path in args[1]])
        self.assertEqual(output.resolve(), Path(kwargs["engineering_attachments"][0]["source_path"]))

    def test_generated_drawing_pdf_is_attached_using_drawing_item_mapping(self):
        self.add_drawing()
        output = self.root / "layout.pdf"
        output.write_bytes(b"%PDF-1.7 test")
        self.service._item_ids_for_cad_commit.side_effect = lambda document: [22] if document["id"] == 2 else [11]
        self.body["generated_outputs"] = [{"cad_document_id": 2, "file_type": "PDF", "path": str(output)}]
        self.submit()
        attachments = self.service.commit_file.call_args.kwargs["engineering_attachments"]
        self.assertEqual(22, attachments[0]["part_id"])
        self.assertEqual("exported_pdf", attachments[0]["file_role"])

    def test_outputs_for_skipped_or_unselected_cad_are_rejected(self):
        self.body["generated_outputs"] = [{"cad_document_id": 2, "file_type": "STEP", "path": "unknown.step"}]
        self.assert_blocked("output_not_selected")

    def test_missing_generated_output_blocks_before_staging_or_checkout(self):
        self.body["generated_outputs"] = [{"cad_document_id": 1, "file_type": "STEP", "path": str(self.root / "missing.step")}]
        self.assert_blocked("invalid_output_file")

    def test_pdf_cannot_be_attached_as_a_part_export(self):
        output = self.root / "wrong.pdf"
        output.write_bytes(b"%PDF-1.7 test")
        self.body["generated_outputs"] = [{"cad_document_id": 1, "file_type": "PDF", "path": str(output)}]
        self.assert_blocked("invalid_output_owner")

    def test_output_targets_preserve_native_only_cad_without_item_associations(self):
        self.service._item_ids_for_cad_commit.return_value = []
        result = self.controller.dispatch("POST", "/api/v1/checkin/output-targets", {}, {"cad_document_ids": [1]})
        self.assertEqual([], result["cad_document_ids"])
        self.assertEqual([1], result["unassociated_cad_document_ids"])
        self.service.commit_file.assert_not_called()


if __name__ == "__main__":
    unittest.main()
