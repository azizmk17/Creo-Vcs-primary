import os
import subprocess
import tempfile
import unittest
from pathlib import Path

from core.integrations.creo_bridge import NexusCreoBridge


ROOT = Path(__file__).resolve().parents[1]
JLINK_ROOT = ROOT / "integrations" / "creo_jlink"
JDK = Path(r"C:\Program Files\Java\jdk1.7.0_80")
JAVA = Path(r"C:\Program Files\Java\jre7\bin\java.exe")


class _JavaSmokeController:
    def dispatch(self, method, path, _query, body):
        if method == "GET" and path == "/api/v1/context":
            return {
                "api_version": 1,
                "logged_in": True,
                "user": {"id": 7, "username": "smoke-user"},
                "project": {"id": 9, "name": "Smoke project", "version_label": "A"},
            }
        if method == "GET" and path == "/api/v1/workspaces":
            return {"workspaces": [{"id": "one", "name": "Existing"}]}
        if method == "POST" and path == "/api/v1/workspaces":
            return {"workspace": {"id": "created", "name": body.get("name")}}
        if method == "POST" and path == "/api/v1/checkin/output-targets":
            return {"cad_document_ids": body["cad_document_ids"], "unassociated_cad_document_ids": []}
        if method == "POST" and path == "/api/v1/cad/1/checkin":
            if body.get("generated_outputs") != [{"cad_document_id": 1, "file_type": "STEP", "path": "C:/exports/model.step"}]:
                raise AssertionError(f"Generated outputs lost: {body}")
            return {"pending_commit": {"commit_id": "outputs-smoke"}}
        if method == "GET" and path == "/api/v1/checkin/designers":
            return {"designers": [{"id": 8, "username": "designer"}]}
        if method == "POST" and path in {"/api/v1/checkin/delegated/plan", "/api/v1/checkin/delegated/checkout"}:
            if body.get("dependencies") != {"layout.drw": ["part.prt"]}:
                raise AssertionError(f"Session dependencies lost: {body}")
            return {"paths": ["C:/session/layout.drw.1", "C:/models/part.prt.3"], "cad_document_ids": [1, 2]}
        if method == "POST" and path == "/api/v1/checkin/delegated":
            if body != {"designer": "designer", "paths": ["C:/external/part.prt.3"], "note": "Changes"}:
                raise AssertionError(f"Unexpected delegated request body: {body}")
            return {"pending_commit": {"commit_id": "delegated-smoke"}}
        raise AssertionError(f"Unexpected smoke-test request: {method} {path}")


@unittest.skipUnless(
    (JDK / "bin" / "javac.exe").is_file() and JAVA.is_file(),
    "The Creo integration Java 7 runtime is not installed.",
)
class CreoJLinkJavaClientTests(unittest.TestCase):
    def test_family_instances_resolve_to_generic_models_and_sources(self):
        pfc = Path(r"C:\Program Files\PTC\Creo 3.0\M020\Common Files\text\java\pfc.jar")
        if not pfc.is_file():
            self.skipTest("The Creo J-Link API is not installed.")
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            classes = root / "classes"
            classes.mkdir()
            (root / "new_asm.asm.3").write_bytes(b"#UGC:2 ASSEMBLY generic")
            (root / "variant.asm.9").write_bytes(b"#UGC:2 ASSEMBLY instance")
            (root / "workspace").mkdir()
            (root / "other-workspace").mkdir()
            (root / "other-workspace" / ".creovcs-workspace.json").write_text("{}")
            sources = [*sorted((JLINK_ROOT / "src").glob("*.java")),
                       JLINK_ROOT / "test" / "NexusFamilySubmissionSmoke.java",
                       JLINK_ROOT / "test" / "NexusMasterModeSmoke.java",
                       JLINK_ROOT / "test" / "NexusExportSettingsSmoke.java"]
            subprocess.run(
                [str(JDK / "bin" / "javac.exe"), "-source", "1.7", "-target", "1.7",
                 "-classpath", str(pfc), "-d", str(classes), *(str(source) for source in sources)],
                check=True, capture_output=True, text=True, timeout=60,
            )
            result = subprocess.run(
                [str(JAVA), "-cp", os.pathsep.join([str(classes), str(pfc)]),
                 "NexusFamilySubmissionSmoke", str(root)],
                check=True, capture_output=True, text=True, timeout=15,
            )
            master_mode = subprocess.run(
                [str(JAVA), "-cp", os.pathsep.join([str(classes), str(pfc)]),
                 "NexusMasterModeSmoke", str(root)],
                check=True, capture_output=True, text=True, timeout=15,
            )
            export_settings = subprocess.run(
                [str(JAVA), "-cp", os.pathsep.join([str(classes), str(pfc)]),
                 "NexusExportSettingsSmoke", str(root)],
                check=True, capture_output=True, text=True, timeout=15,
            )
        self.assertIn("FAMILY_SUBMISSION_OK", result.stdout)
        self.assertIn("MASTER_MODE_OK", master_mode.stdout)
        self.assertIn("EXPORT_SETTINGS_OK", export_settings.stdout)

    def test_mini_json_treats_optional_null_fields_as_empty_values(self):
        with tempfile.TemporaryDirectory() as temporary:
            temporary_path = Path(temporary)
            classes = temporary_path / "classes"
            classes.mkdir()
            sources = [
                JLINK_ROOT / "src" / "MiniJson.java",
                JLINK_ROOT / "test" / "MiniJsonOptionalSmoke.java",
            ]
            subprocess.run(
                [
                    str(JDK / "bin" / "javac.exe"),
                    "-source",
                    "1.7",
                    "-target",
                    "1.7",
                    "-Xlint:all",
                    "-d",
                    str(classes),
                    *(str(source) for source in sources),
                ],
                check=True,
                capture_output=True,
                text=True,
            )
            result = subprocess.run(
                [str(JAVA), "-cp", str(classes), "MiniJsonOptionalSmoke"],
                check=True,
                capture_output=True,
                text=True,
                timeout=15,
            )

        self.assertIn("MINI_JSON_OPTIONAL_OK", result.stdout)

    def test_java_7_client_calls_authenticated_bridge_get_and_post(self):
        with tempfile.TemporaryDirectory() as temporary:
            temporary_path = Path(temporary)
            connection_file = temporary_path / "bridge.json"
            classes = temporary_path / "classes"
            classes.mkdir()
            sources = [
                JLINK_ROOT / "src" / "MiniJson.java",
                JLINK_ROOT / "src" / "NexusApiException.java",
                JLINK_ROOT / "src" / "NexusApiClient.java",
                JLINK_ROOT / "test" / "NexusApiClientSmoke.java",
            ]
            subprocess.run(
                [
                    str(JDK / "bin" / "javac.exe"),
                    "-source",
                    "1.7",
                    "-target",
                    "1.7",
                    "-Xlint:all",
                    "-d",
                    str(classes),
                    *(str(source) for source in sources),
                ],
                check=True,
                capture_output=True,
                text=True,
            )

            bridge = NexusCreoBridge(
                controller=_JavaSmokeController(),
                port=0,
                connection_file=connection_file,
            )
            bridge.start()
            self.addCleanup(bridge.stop)
            environment = dict(os.environ)
            environment["NEXUS_CREO_BRIDGE_FILE"] = str(connection_file)
            result = subprocess.run(
                [str(JAVA), "-cp", str(classes), "NexusApiClientSmoke"],
                check=True,
                capture_output=True,
                text=True,
                env=environment,
                timeout=15,
            )

        self.assertIn("JAVA_BRIDGE_SMOKE_OK", result.stdout)


if __name__ == "__main__":
    unittest.main()
