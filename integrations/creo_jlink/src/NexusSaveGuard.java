import java.io.File;
import java.io.InputStream;
import java.nio.file.Files;
import java.util.Map;

import com.ptc.cipjava.jxthrowable;
import com.ptc.pfc.pfcCommand.DefaultUICommandBracketListener;
import com.ptc.pfc.pfcExceptions.XCancelProEAction;
import com.ptc.pfc.pfcModel.Model;
import com.ptc.pfc.pfcSession.Session;

public class NexusSaveGuard extends DefaultUICommandBracketListener {
    private final Session session;
    private final NexusApiClient api;
    private final String action;

    public NexusSaveGuard(Session session, NexusApiClient api, String action) {
        this.session = session;
        this.api = api;
        this.action = action;
    }

    public void OnBeforeCommand() throws jxthrowable {
        if (NexusJLink.isLocalExportActive()) return;
        // Programmatic Save may target a dependency while a drawing remains current.
        // Only the synchronous, server-authorized save scope can take this path.
        if ("save".equals(action) && NexusJLink.isDelegatedSaveActive()) return;
        Model model = session.GetCurrentModel();
        if (model == null) {
            model = session.GetActiveModel();
        }
        if (model != null) {
            enforce(model);
        }
    }

    public void OnAfterCommand() throws jxthrowable {
    }

    private void enforce(Model model) throws jxthrowable {
        if (NexusJLink.isPendingReviewModel(model)) {
            NexusDialogs.warningLater(
                "Pending review copies are read-only. Use the Nexus checkout workspace to edit the CAD.",
                "Nexus PDM"
            );
            XCancelProEAction.Throw();
            return;
        }
        if ("save".equals(action) && NexusJLink.isDelegatedSave(model)) return;
        if ("save".equals(action) && NexusJLink.masterModeAllowsLocalEdit(model)) return;
        String fileName = model.GetFileName();
        if (fileName == null || fileName.trim().length() == 0) {
            return;
        }
        if (!NexusJLink.isConnected()) {
            if (isTrackedWorkspaceFile(model, fileName)) {
                NexusDialogs.warningLater("Connect to Nexus before modifying managed CAD.", "Nexus PDM");
                XCancelProEAction.Throw();
            }
            return;
        }

        boolean block = false;
        boolean conflictHandled = false;
        String reason = "";
        try {
            if (NexusJLink.isLocalDraftModel(model)) {
                if ("save".equals(action)) {
                    return;
                }
                block = true;
                reason = "A local draft can be saved locally but cannot rename the managed CAD Document.";
            } else {
                Map<String, Object> status = NexusJLink.resolveCadForModel(model);
                if (!MiniJson.bool(status, "managed")) {
                    if (isTrackedWorkspaceFile(model, fileName)) {
                        block = true;
                        reason = "The file belongs to a Nexus workspace, but the active Nexus project does not match it.";
                    }
                } else if (!MiniJson.bool(status, "can_modify")
                    && !MiniJson.bool(status, "local_edit_intent")) {
                    if ("save".equals(action)) {
                        conflictHandled = true;
                        block = !NexusJLink.resolveModelConflict(model, true);
                        reason = "The Save operation was canceled in Conflict Management.";
                    } else {
                        block = true;
                        reason = MiniJson.text(status, "read_only_reason");
                        String owner = MiniJson.text(status, "checked_out_by_username");
                        if (owner.length() > 0 && "CHECKED_OUT_BY_OTHER".equals(MiniJson.text(status, "checkout_state"))) {
                            reason = "Checked out by " + owner + ".";
                        }
                    }
                } else if (!modelIsInsideWorkspace(model, MiniJson.text(status, "workspace_path"))) {
                    block = true;
                    reason = "Enable Master Mode (Master/Admin) to save an external copy, or open the checked-out copy from its assigned Nexus workspace.";
                } else if (MiniJson.bool(status, "local_edit_intent")) {
                    if ("save".equals(action)) {
                        // Local intent permits local Save only; server check-in remains blocked.
                        return;
                    }
                    block = true;
                    reason = "Local edit intent does not allow renaming a managed CAD Document.";
                }
            }
        } catch (Exception error) {
            if (isTrackedWorkspaceFile(model, fileName)) {
                block = true;
                reason = "Nexus could not verify checkout ownership: " + error.getMessage();
            }
        }

        if (block) {
            if (!conflictHandled) {
                NexusDialogs.warningLater(
                    "Nexus blocked the " + action + " operation for " + fileName + ".\n\n" + reason,
                    "Nexus PDM"
                );
            }
            XCancelProEAction.Throw();
        }
    }

    private boolean modelIsInsideWorkspace(Model model, String workspacePath) {
        if (workspacePath == null || workspacePath.trim().length() == 0) {
            return false;
        }
        File origin = modelOrigin(model);
        if (origin == null) {
            return false;
        }
        try {
            String root = NexusCreoPaths.canonicalFile(workspacePath).getPath();
            String candidate = origin.getPath();
            return candidate.equalsIgnoreCase(root)
                || candidate.toLowerCase().startsWith((root + File.separator).toLowerCase());
        } catch (Exception ignored) {
            return false;
        }
    }

    private static File modelOrigin(Model model) {
        try {
            String value = model == null ? "" : model.GetOrigin();
            if (value == null || value.trim().length() == 0) {
                return null;
            }
            File origin = new File(value.trim());
            if (!origin.isAbsolute()) {
                return null;
            }
            return NexusCreoPaths.canonicalFile(origin.getPath());
        } catch (Throwable ignored) {
            return null;
        }
    }

    static boolean isTrackedWorkspaceFile(Model model, String fileName) {
        File origin = modelOrigin(model);
        File directory = origin;
        if (directory == null) {
            return false;
        }
        if (!Files.isRegularFile(new File(directory, ".creovcs-workspace.json").toPath())) {
            directory = directory.getParentFile();
        }
        if (directory == null) {
            return false;
        }
        File manifest = new File(directory, ".creovcs-workspace.json");
        if (!Files.isRegularFile(manifest.toPath())) {
            return false;
        }
        InputStream input = null;
        try {
            input = Files.newInputStream(manifest.toPath());
            byte[] buffer = new byte[(int) Math.min(Files.size(manifest.toPath()), 1024L * 1024L)];
            int offset = 0;
            while (offset < buffer.length) {
                int count = input.read(buffer, offset, buffer.length - offset);
                if (count < 0) break;
                offset += count;
            }
            Map<String, Object> root = MiniJson.object(
                MiniJson.parse(new String(buffer, 0, offset, "UTF-8"))
            );
            Map<String, Object> entries = MiniJson.object(root.get("entries"));
            String logical = logicalName(fileName);
            for (Object raw : entries.values()) {
                Map<String, Object> entry = MiniJson.object(raw);
                if (logical.equalsIgnoreCase(MiniJson.text(entry, "logical_file_name"))) {
                    return true;
                }
            }
        } catch (Exception ignored) {
            return true;
        } finally {
            if (input != null) {
                try { input.close(); } catch (Exception ignored) { }
            }
        }
        return false;
    }

    private static String logicalName(String fileName) {
        String name = new File(fileName == null ? "" : fileName).getName();
        return name.replaceFirst("(?i)\\.(prt|asm|drw)\\.\\d+$", ".$1");
    }

}
