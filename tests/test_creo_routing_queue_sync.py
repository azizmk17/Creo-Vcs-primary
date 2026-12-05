"""Exercise the real window's event polling without importing the Qt application."""
import ast
from pathlib import Path
from types import SimpleNamespace
import unittest
from unittest.mock import Mock


def event_window_type():
    path = Path(__file__).resolve().parents[1] / "main3.py"
    tree = ast.parse(path.read_text(encoding="utf-8"))
    names = {"_poll_project_events", "_apply_project_events", "_event_ints"}
    methods = [node for owner in tree.body if isinstance(owner, ast.ClassDef)
               for node in owner.body if isinstance(node, ast.FunctionDef) and node.name in names]
    for method in methods:
        method.decorator_list = [node for node in method.decorator_list
                                 if isinstance(node, ast.Name) and node.id == "staticmethod"]
    assert len(methods) == len(names)
    harness = ast.ClassDef(name="EventWindow", bases=[], keywords=[], body=methods, decorator_list=[])
    module = ast.fix_missing_locations(ast.Module(body=[harness], type_ignores=[]))
    namespace = {}
    exec(compile(module, str(path), "exec"), namespace)
    return namespace["EventWindow"]


class CreoRoutingQueueSyncTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.window_type = event_window_type()

    def setUp(self):
        self.window = self.window_type()
        self.window.session = SimpleNamespace(user_id=7, project_id=9)
        self.window._sync_poll_in_progress = False
        self.window._sync_last_event_id = 0
        self.window.project_event_repo = Mock()
        self.window.commit_page = SimpleNamespace(load_pending_commits=Mock(), load_commit_history=Mock())
        self.window.bom_page = SimpleNamespace(_refresh_pdm_context_rows=Mock())
        self.window.statusBar = Mock()
        self.events = []
        self.window.project_event_repo.list_after.side_effect = lambda cursor, _project, **kw: [
            event for event in self.events if event["id"] > cursor]

    def event(self, *, actor=7, kind="commit.staged_from_creo"):
        self.events.append({"id": len(self.events) + 1, "actor_user_id": actor, "event_type": kind,
                            "payload": {"item_ids": [11], "cad_document_ids": [21],
                                        "source": "CREO_JLINK_DELEGATED"}})

    def test_same_user_jlink_checkin_refreshes_routing_queue_and_history(self):
        self.event()
        self.window._poll_project_events()
        self.window.commit_page.load_pending_commits.assert_called_once()
        self.window.commit_page.load_commit_history.assert_called_once()
        self.window.bom_page._refresh_pdm_context_rows.assert_called_once_with(
            item_ids=[11], cad_ids=[21], refresh_cad_branches=True)
        self.assertEqual(1, self.window._sync_last_event_id)
        self.assertFalse(self.window._sync_poll_in_progress)

    def test_poll_does_not_repeat_already_applied_checkin(self):
        self.event()
        self.window._poll_project_events()
        self.window._poll_project_events()
        self.window.commit_page.load_pending_commits.assert_called_once()

    def test_other_user_and_ordinary_jlink_staging_still_refresh(self):
        for actor in (8, 0):
            self.event(actor=actor)
        self.window._poll_project_events()
        self.window.commit_page.load_pending_commits.assert_called_once()

    def test_ordinary_same_user_desktop_commit_is_not_refreshed_twice(self):
        self.event(kind="commit.created")
        self.window._poll_project_events()
        self.window.commit_page.load_pending_commits.assert_not_called()
        self.assertEqual(1, self.window._sync_last_event_id)


if __name__ == "__main__":
    unittest.main()
