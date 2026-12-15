import java.io.File;
import java.math.BigInteger;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.Comparator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.swing.JFileChooser;
import javax.swing.filechooser.FileFilter;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import javax.swing.JOptionPane;

import com.ptc.cipjava.jxthrowable;
import com.ptc.pfc.pfcBase.ActionListener;
import com.ptc.pfc.pfcCommand.CommandAccess;
import com.ptc.pfc.pfcCommand.DefaultUICommandAccessListener;
import com.ptc.pfc.pfcCommand.DefaultUICommandActionListener;
import com.ptc.pfc.pfcCommand.UICommand;
import com.ptc.pfc.pfcCommand.UICommandBracketListener;
import com.ptc.pfc.pfcExceptions.XCancelProEAction;
import com.ptc.pfc.pfcGlobal.pfcGlobal;
import com.ptc.pfc.pfcModel.Dependencies;
import com.ptc.pfc.pfcModel.Dependency;
import com.ptc.pfc.pfcModel.Model;
import com.ptc.pfc.pfcModel.ModelDescriptor;
import com.ptc.pfc.pfcModel.pfcModel;
import com.ptc.pfc.pfcModel.Models;
import com.ptc.pfc.pfcModel2D.Model2D;
import com.ptc.pfc.pfcObject.Child;
import com.ptc.pfc.pfcObject.Parent;
import com.ptc.pfc.pfcSession.Session;
import com.ptc.pfc.pfcWindow.Window;
import com.ptc.pfc.pfcComponentFeat.ComponentFeat;
import com.ptc.pfc.pfcFeature.Feature;
import com.ptc.pfc.pfcFeature.Features;
import com.ptc.pfc.pfcFeature.FeatureStatus;
import com.ptc.pfc.pfcFeature.FeatureType;
import com.ptc.pfc.pfcSolid.Solid;

public class NexusJLink {
    private static Session session;
    private static NexusApiClient api;
    private static final List<CommandGuardRegistration> commandGuards =
        new ArrayList<CommandGuardRegistration>();
    private static final List<ActionListener> mutationGuards =
        new ArrayList<ActionListener>();
    private static final Set<String> registeredGuardNames =
        new LinkedHashSet<String>();
    private static final Set<String> localDraftModels =
        new LinkedHashSet<String>();
    private static final Map<String, Integer> modelRegenerationDepth =
        new LinkedHashMap<String, Integer>();
    private static final ThreadLocal<Set<String>> authorizedEditModels =
        new ThreadLocal<Set<String>>();
    private static Map<String, Object> selectedWorkspace;
    private static boolean connected;
    private static boolean localExportActive;
    private static boolean masterModeEnabled;
    private static int masterModeUserId;
    private static int masterModeProjectId;
    private static final ThreadLocal<Model> delegatedSavingModel = new ThreadLocal<Model>();

    static boolean isDelegatedSave(Model model) {
        Model saving = delegatedSavingModel.get();
        if (model == null || saving == null) return false;
        if (model == saving) return true;
        String key = modelGuardKey(saving);
        return key.length() > 0 && key.equals(modelGuardKey(model));
    }

    static boolean isDelegatedSaveActive() {
        return delegatedSavingModel.get() != null;
    }

    public static void start() {
        try {
            session = pfcGlobal.GetProESession();
            api = new NexusApiClient();
            installMenu();
            System.out.println("Nexus PDM J-Link started.");
        } catch (Throwable error) {
            showError(error);
        }
    }

    public static void stop() {
        for (CommandGuardRegistration registration : commandGuards) {
            try {
                registration.command.RemoveActionListener(registration.listener);
            } catch (Throwable ignored) {
            }
        }
        commandGuards.clear();
        for (ActionListener listener : mutationGuards) {
            try {
                session.RemoveActionListener(listener);
            } catch (Throwable ignored) {
            }
        }
        mutationGuards.clear();
        registeredGuardNames.clear();
        localDraftModels.clear();
        synchronized (modelRegenerationDepth) {
            modelRegenerationDepth.clear();
        }
        authorizedEditModels.remove();
        delegatedSavingModel.remove();
        selectedWorkspace = null;
        connected = false;
        clearMasterMode();
        localExportActive = false;
        NexusCreoPaths.releaseAliases();
        api = null;
        session = null;
    }

    private static void installCommandGuards() throws jxthrowable {
        addCommandGuard("ProCmdModelSave", "save");
        addCommandGuard("ProCmdModelRename", "rename");
        String[] editCommands = new String[] {
            "ProCmdModelEdit",
            "ProCmdModelModify",
            "ProCmdFeatEdit",
            "ProCmdFeatEditDef",
            "ProCmdFeatRedefine",
            "ProCmdFeatDelete",
            "ProCmdEditDelete",
            "ProCmdFeatSuppress",
            "ProCmdFeatResume",
            "ProCmdDdim",
            "ProCmdEditDim",
            // Creo 3.0 commands captured from the actual ribbon/tree workflows.
            "ProCmdDynEdit",
            "ProCmdEditValueDim",
            "mod_dim_emb",
            "mod_partdim_emb",
            "ProCmdL05Edit",
            "ProCmdL05Edit@PopupMenuTree",
            "ProCmdL05EditFeat",
            "ProCmdEditNoAutoRegen@PopupMenuTree",
            "ProCmdRedefine",
            "ProCmdRedefine@PopupMenuTree",
            "ProCmdEditProperties",
            "ProCmdEditProperties@PopupMenuTree",
            "ProCmdEditOneByOne",
            "ProCmdFtExtrude",
            "ProCmdFtHole",
            "ProCmdFtRevolve",
            "ProCmdFtSweep",
            "ProCmdFtBlend",
            "ProCmdFtRound",
            "ProCmdFtChamfer",
            "ProCmdFtDraft",
            "ProCmdFtPattern",
            "ProCmdFtMirror",
            "ProCmdFtShell",
            "ProCmdFtRib",
            "ProCmdDatumAxis",
            "ProCmdDatumCsys",
            "ProCmdDatumPlane",
            "ProCmdDatumPointGeneral",
            "ProCmdDatumSketCurve",
            "ProCmdSketDimension",
            "ProCmdEditChainSpline",
            "ProCmdEditCorner",
            "ProCmdEditDelSeg",
            "ProCmdEditMirror",
            "ProCmdEditTransRotScale",
            "ProCmdCompAssem",
            "ProCmdCompEditPlacement",
            "ProCmdCompConstr",
            "ProCmdCompRedefine",
            "ProCmdCompPackage",
            "ProCmdCompReplace",
            "ProCmdCompDelete",
            "ProCmdSuppressFeat",
            "ProCmdSuppress@PopupMenuTree",
            "ProCmdResume@PopupMenuTree",
            "ProCmdDelete@PopupMenuTree",
            "ProCmdEditPaste",
            "ProCmdModelParams",
            "ProCmdParamEdit",
            "ProCmdRelations",
            // Drawing dimensions, notes, symbols, views, and sheet edits.
            "ProCmdDwgCrStdNewRefDim",
            "ProCmdDtlInsFreeNote",
            "ProCmdDwgCreate3DDatum",
            "ProCmdDwgCreateBallon",
            "ProCmdDwgCreateSurfFin",
            "ProCmdDwgCrGtolMakeTarg",
            "ProCmdDwgCrGtolSpecTol",
            "ProCmdDwgCrSnapLine",
            "ProCmdDwgCrSymInstCust",
            "ProCmdDwgDraftGroup",
            "ProCmdDwgViewAux",
            "ProCmdDwgViewDet",
            "ProCmdDwgViewGen",
            "ProCmdDwgViewProj",
            "ProCmdDwgCrStdDim",
            "ProCmdDwgCreateDim",
            "ProCmdDwgModDim",
            "ProCmdDwgMoveDim",
            "ProCmdDwgCreateNote",
            "ProCmdDwgEditNote",
            "ProCmdDwgModNote",
            "ProCmdDwgCreateSymbol",
            "ProCmdDwgEditSymbol",
            "ProCmdDwgCrGeneralView",
            "ProCmdDwgViewProperties",
            "ProCmdDwgMoveView",
            "ProCmdDwgDeleteView",
            "ProCmdDwgDelete",
            "ProCmdDwgEditValue",
            "ProCmdDwgParams",
            "ProCmdDwgFormat",
            "ProCmdDwgSheetSetup",
            "ProCmdCreateNote",
            "ProCmdEditNote",
            "ProCmdAnnotationEdit",
            "PH.L.PIM_Addpb.l0",
            "PH.pop_constr_offset",
            "psh_delete1"
        };
        for (String commandName : editCommands) {
            addEditCommandGuard(commandName);
        }
    }

    private static void installMutationGuards() throws jxthrowable {
        if (!mutationGuards.isEmpty()) return;
        ActionListener[] listeners = new ActionListener[] {
            new NexusModelMutationGuard(),
            new NexusFeatureMutationGuard(),
            new NexusSolidMutationGuard(),
            new NexusSessionMutationGuard()
        };
        for (int index = 0; index < listeners.length; index++) {
            try {
                session.AddActionListener(listeners[index]);
                mutationGuards.add(listeners[index]);
            } catch (Throwable error) {
                System.out.println(
                    "Nexus PDM mutation guard unavailable: "
                        + listeners[index].getClass().getName() + " - " + error
                );
            }
        }
        System.out.println(
            "Nexus PDM session-wide mutation guards registered: "
                + mutationGuards.size()
        );
    }

    static void refreshCommandProtection() {
        if (!connected || localExportActive || session == null || api == null) return;
        try {
            installCommandGuards();
        } catch (Throwable error) {
            System.out.println("Nexus PDM command protection refresh failed: " + error);
        }
    }

    static boolean isLocalExportActive() {
        return localExportActive;
    }

    private static void addCommandGuard(String commandName, String action) throws jxthrowable {
        if (registeredGuardNames.contains(commandName)) {
            return;
        }
        UICommand command = session.UIGetCommand(commandName);
        if (command == null) {
            System.out.println("Nexus PDM save guard unavailable for Creo command: " + commandName);
            return;
        }
        NexusSaveGuard listener = new NexusSaveGuard(session, api, action);
        command.AddActionListener(listener);
        commandGuards.add(new CommandGuardRegistration(command, listener));
        registeredGuardNames.add(commandName);
        System.out.println("Nexus PDM save guard registered: " + commandName);
    }

    private static void addEditCommandGuard(String commandName) throws jxthrowable {
        if (registeredGuardNames.contains(commandName)) {
            return;
        }
        UICommand command = session.UIGetCommand(commandName);
        if (command == null) {
            System.out.println("Nexus PDM edit guard unavailable for Creo command: " + commandName);
            return;
        }
        NexusEditGuard listener = new NexusEditGuard();
        command.AddActionListener(listener);
        commandGuards.add(new CommandGuardRegistration(command, listener));
        registeredGuardNames.add(commandName);
        System.out.println("Nexus PDM edit guard registered: " + commandName);
    }

    private static void installMenu() throws jxthrowable {
        session.UIAddMenu("NexusPDM", "Applications", "nexus_jlink.txt", null);
        addCommand("NexusPDM.Connect", "NexusConnect", "NexusConnectHelp", new CommandAction() {
            public void run() throws Exception { connect(); }
        });
        addSessionFlag("Connected", "NexusConnected", true, false);
        addSessionFlag("Disconnected", "NexusDisconnected", false, false);
        addSessionFlag("MasterModeOn", "NexusMasterModeOn", true, true);
        addSessionFlag("MasterModeOff", "NexusMasterModeOff", false, true);
        UICommand disconnectCommand = addCommand("NexusPDM.Disconnect", "NexusDisconnect", "NexusDisconnectHelp", new CommandAction() {
            public void run() { disconnect(); }
        });
        disconnectCommand.AddActionListener(new DefaultUICommandAccessListener() {
            public CommandAccess OnCommandAccess(boolean allowed) {
                return connected ? CommandAccess.ACCESS_AVAILABLE : CommandAccess.ACCESS_UNAVAILABLE;
            }
        });
        addCommand("NexusPDM.MasterMode", "NexusMasterMode", "NexusMasterModeHelp", new CommandAction() {
            public void run() throws Exception { toggleMasterMode(); }
        });
        addCommand("NexusPDM.Workspace", "NexusWorkspace", "NexusWorkspaceHelp", new CommandAction() {
            public void run() throws Exception { chooseWorkspace(); }
        });
        addCommand("NexusPDM.Retrieve", "NexusRetrieve", "NexusRetrieveHelp", new CommandAction() {
            public void run() throws Exception { retrieve(); }
        });
        addCommand("NexusPDM.PendingCommits", "NexusPendingCommits", "NexusPendingCommitsHelp", new CommandAction() {
            public void run() throws Exception { openPendingCommits(); }
        });
        addCommand("NexusPDM.Status", "NexusStatus", "NexusStatusHelp", new CommandAction() {
            public void run() throws Exception { showStatus(); }
        });
        addCommand("NexusPDM.WorkspaceStatus", "NexusWorkspaceStatus", "NexusWorkspaceStatusHelp", new CommandAction() {
            public void run() throws Exception { showWorkspaceStatus(); }
        });
        addCommand("NexusPDM.History", "NexusHistory", "NexusHistoryHelp", new CommandAction() {
            public void run() throws Exception { showHistory(); }
        });
        addCommand("NexusPDM.Checkout", "NexusCheckout", "NexusCheckoutHelp", new CommandAction() {
            public void run() throws Exception { checkout(); }
        });
        addCommand("NexusPDM.Checkin", "NexusCheckin", "NexusCheckinHelp", new CommandAction() {
            public void run() throws Exception { checkin(); }
        });
        addCommand("NexusPDM.Undo", "NexusUndo", "NexusUndoHelp", new CommandAction() {
            public void run() throws Exception { undoCheckout(); }
        });
        addCommand("NexusPDM.Revise", "NexusRevise", "NexusReviseHelp", new CommandAction() {
            public void run() throws Exception { reviseCurrent(); }
        });
        addCommand("NexusPDM.Release", "NexusRelease", "NexusReleaseHelp", new CommandAction() {
            public void run() throws Exception { releaseCurrent(); }
        });
        addCommand("NexusPDM.Deliverables", "NexusDeliverables", "NexusDeliverablesHelp", new CommandAction() {
            public void run() throws Exception {
                localExportActive = true;
                try { NexusDeliverableExporter.open(session); }
                finally { localExportActive = false; }
            }
        });
        addCommand("NexusPDM.ExportSettings", "NexusExportSettings", "NexusExportSettingsHelp", new CommandAction() {
            public void run() throws Exception { NexusDeliverableExporter.openSettings(session); }
        });
        addCommand("NexusPDM.CheckDrawing", "NexusCheckDrawing", "NexusCheckDrawingHelp", new CommandAction() {
            public void run() throws Exception {
                Model model = requireCurrentModel();
                if (!(model instanceof Model2D)) {
                    throw new IllegalStateException("Activate a Creo drawing before running Check Drawing.");
                }
                NexusDrawingCheck.run((Model2D) model, connected ? api : null);
            }
        });
        addCommand("NexusPDM.DrawingCheckSettings", "NexusDrawingCheckSettings", "NexusDrawingCheckSettingsHelp", new CommandAction() {
            public void run() throws Exception {
                Model model = currentOrActiveModel();
                NexusDrawingCheckSettings.open(session, model instanceof Model2D ? (Model2D) model : null, connected ? api : null);
            }
        });
        addCommand("NexusPDM.DrawingValidation", "NexusDrawingValidation", "NexusDrawingValidationHelp", new CommandAction() {
            public void run() throws Exception {
                Model model = requireCurrentModel();
                if (!(model instanceof Model2D)) {
                    throw new IllegalStateException("Activate a Creo drawing before opening Drawing Validation.");
                }
                NexusDrawingValidation.open(session, (Model2D) model, connected ? api : null);
            }
        });
        addCommand("NexusPDM.Ballooning", "NexusBallooning", "NexusBallooningHelp", new CommandAction() {
            public void run() throws Exception { NexusBallooningService.open(session); }
        });
        addCommand("NexusPDM.OpenDrawings", "NexusOpenDrawings", "NexusOpenDrawingsHelp", new CommandAction() {
            public void run() throws Exception { openAllDrawings(); }
        });
    }

    private static void addSessionFlag(String commandName, String labelKey, final boolean on, final boolean master)
            throws jxthrowable {
        UICommand command = session.UICreateCommand("NexusPDM." + commandName,
            new CommandListener(new CommandAction() {
                public void run() throws Exception { showConnectionStatus(); }
            }, false));
        command.AddActionListener(new DefaultUICommandAccessListener() {
            public CommandAccess OnCommandAccess(boolean allowed) {
                boolean active = master ? connected && masterModeEnabled : connected;
                return active == on ? CommandAccess.ACCESS_AVAILABLE : CommandAccess.ACCESS_INVISIBLE;
            }
        });
        command.Designate("nexus_jlink.txt", labelKey, "NexusSessionStatusHelp", "NexusSessionStatusHelp");
        session.UIAddButton(command, "NexusPDM", null, labelKey, "NexusSessionStatusHelp", "nexus_jlink.txt");
    }

    private static UICommand addCommand(
        String commandName, String labelKey, String helpKey, CommandAction action
    ) throws jxthrowable {
        boolean connectionRequired = !"NexusPDM.Connect".equals(commandName)
            && !"NexusPDM.ExportSettings".equals(commandName)
            && !"NexusPDM.Disconnect".equals(commandName)
            && !"NexusPDM.CheckDrawing".equals(commandName)
            && !"NexusPDM.DrawingCheckSettings".equals(commandName)
            && !"NexusPDM.DrawingValidation".equals(commandName)
            && !"NexusPDM.Deliverables".equals(commandName)
            && !"NexusPDM.Ballooning".equals(commandName)
            && !"NexusPDM.OpenDrawings".equals(commandName);
        UICommand command = session.UICreateCommand(commandName, new CommandListener(action, connectionRequired));
        // Open Selected Drawings intentionally has no custom icon yet.
        // SetIcon throws XToolkitNotFound when the requested image is absent
        // from Creo's configured text/resource directories. Leaving the icon
        // unset makes Creo display the command label instead.
        if (!"NexusPDM.OpenDrawings".equals(commandName)
            && !"NexusPDM.Disconnect".equals(commandName)
            && !"NexusPDM.PendingCommits".equals(commandName)
            && !"NexusPDM.ExportSettings".equals(commandName)
            && !"NexusPDM.CheckDrawing".equals(commandName)
            && !"NexusPDM.DrawingCheckSettings".equals(commandName)
            && !"NexusPDM.DrawingValidation".equals(commandName)
            && !"NexusPDM.MasterMode".equals(commandName)
            && !"NexusPDM.Ballooning".equals(commandName)) {
            String iconName = commandName.substring("NexusPDM.".length());
            command.SetIcon("nexus_" + iconName.toLowerCase() + ".png");
        }
        command.Designate("nexus_jlink.txt", labelKey, helpKey, helpKey);
        session.UIAddButton(
            command, "NexusPDM", null, labelKey, helpKey, "nexus_jlink.txt"
        );
        return command;
    }

    private static void connect() throws Exception {
        Map<String, Object> context = verifyContext();
        activeMasterMode(context);
        connected = true;
        installMutationGuards();
        installCommandGuards();
        showConnectionStatus(context);
    }

    private static void showConnectionStatus() throws Exception {
        if (!connected) {
            showConnectionStatus(null);
            return;
        }
        showConnectionStatus(requireContext());
    }

    private static void showConnectionStatus(Map<String, Object> context) {
        if (context == null) {
            NexusDialogs.info("Nexus connection: Disconnected\nMaster Mode: OFF", "Nexus Session");
            return;
        }
        Map<String, Object> user = MiniJson.object(context.get("user"));
        Map<String, Object> project = MiniJson.object(context.get("project"));
        String workspaceText = selectedWorkspace == null
            ? "Not selected"
            : MiniJson.text(selectedWorkspace, "name") + "\n" + MiniJson.text(selectedWorkspace, "path");
        NexusDialogs.info(
            "Nexus connection: Connected\nMaster Mode: " + (masterModeEnabled ? "ON" : "OFF")
                + "\n\nUser: " + MiniJson.text(user, "username")
                + "\nProduct: " + projectLabel(project)
                + "\nWorkspace: " + workspaceText,
            "Nexus PDM"
        );
    }

    private static void disconnect() {
        clearConnection();
        showConnectionStatus(null);
    }

    private static void clearConnection() {
        connected = false;
        clearMasterMode();
        selectedWorkspace = null;
        localDraftModels.clear();
    }

    static boolean isConnected() {
        return connected;
    }

    private static void toggleMasterMode() throws Exception {
        boolean enable = !masterModeEnabled;
        setMasterMode(enable);
        NexusDialogs.info(enable
            ? "Master Mode is ON. You can edit and save CAD opened outside Nexus workspaces.\n\nReview check-in warnings and choose whether to proceed."
            : "Master Mode is OFF. Normal edit and save protection is active.", "Nexus Master Mode");
    }

    private static void clearMasterMode() {
        masterModeEnabled = false;
        masterModeUserId = 0;
        masterModeProjectId = 0;
        authorizedEditModels.remove();
    }

    private static void setMasterMode(boolean enabled) throws Exception {
        clearMasterMode();
        if (!enabled) return;
        Map<String, Object> context = requireContext();
        Map<String, Object> user = MiniJson.object(context.get("user"));
        if (!MiniJson.bool(user, "can_delegate_checkin")) {
            throw new IllegalStateException("Only Master/Admin in the active project can enable Master Mode.");
        }
        masterModeUserId = MiniJson.integer(user, "id");
        masterModeProjectId = MiniJson.integer(MiniJson.object(context.get("project")), "id");
        masterModeEnabled = masterModeUserId > 0 && masterModeProjectId > 0;
    }

    static boolean masterModeAllowsLocalEdit(Model model) {
        if (!masterModeEnabled || !connected || api == null || model == null
            || isPendingReviewModel(model)) return false;
        try {
            Map<String, Object> context = api.getContext();
            if (!activeMasterMode(context)) return false;
            String originText = model.GetOrigin();
            if (originText == null || !new File(originText).isAbsolute()) return false;
            File origin = NexusCreoPaths.canonicalFile(originText);
            String workspacePath = MiniJson.text(selectedWorkspace, "path");
            if (workspacePath.length() > 0) {
                String root = NexusCreoPaths.canonicalFile(workspacePath).getPath().toLowerCase(java.util.Locale.ROOT);
                String path = origin.getPath().toLowerCase(java.util.Locale.ROOT);
                if (path.equals(root) || path.startsWith(root + File.separator)) return false;
            }
            File directory = origin.isDirectory() ? origin : origin.getParentFile();
            while (directory != null) {
                if (new File(directory, ".creovcs-workspace.json").isFile()) return false;
                directory = directory.getParentFile();
            }
            return true;
        } catch (Exception error) {
            return false;
        }
    }

    private static boolean activeMasterMode(Map<String, Object> context) {
        if (!masterModeEnabled) return false;
        Map<String, Object> user = MiniJson.object(context.get("user"));
        boolean allowed = MiniJson.bool(context, "logged_in") && MiniJson.bool(user, "can_delegate_checkin")
            && MiniJson.integer(user, "id") == masterModeUserId
            && MiniJson.integer(MiniJson.object(context.get("project")), "id") == masterModeProjectId;
        if (!allowed) clearMasterMode();
        return allowed;
    }

    private static Map<String, Object> requireContext() throws Exception {
        if (!connected) throw new IllegalStateException("Use Connect to Active Project before using Nexus commands.");
        Map<String, Object> context;
        try {
            context = verifyContext();
        } catch (Exception error) {
            clearConnection();
            throw error;
        }
        activeMasterMode(context);
        return context;
    }

    private static Map<String, Object> verifyContext() throws Exception {
        Map<String, Object> context = api.getContext();
        if (!MiniJson.bool(context, "logged_in")) {
            throw new IllegalStateException("Sign in to Nexus before using the Creo integration.");
        }
        if (!(context.get("project") instanceof Map)) {
            throw new IllegalStateException("Select a product and version in Nexus first.");
        }
        return context;
    }

    static Map<String, Object> resolveCadForModel(Model model) throws Exception {
        if (api == null || model == null) {
            return new LinkedHashMap<String, Object>();
        }
        String workspaceId = selectedWorkspace == null
            ? ""
            : MiniJson.text(selectedWorkspace, "id");
        Map<String, Object> status = api.resolveCad(logicalModelFileName(model), workspaceId);
        if (isPendingReviewModel(model)) {
            status.put("can_modify", Boolean.FALSE);
            status.put("can_checkin", Boolean.FALSE);
            status.put("read_only_reason", "Pending review copy");
        }
        return status;
    }

    private static String projectLabel(Map<String, Object> project) {
        String number = MiniJson.text(project, "product_number");
        String name = MiniJson.text(project, "name");
        String version = MiniJson.text(project, "version_label");
        String label = number.length() > 0 ? number + " - " + name : name;
        return version.length() > 0 ? label + " / " + version : label;
    }

    private static boolean isCadNameManaged(
        String fileName, Map<String, Object> workspace
    ) throws Exception {
        Map<String, Object> status = api.resolveCad(
            fileName, MiniJson.text(workspace, "id")
        );
        return MiniJson.bool(status, "managed");
    }

    private static boolean registerUnmanagedWorkspaceModel(
        Model current, Map<String, Object> workspace
    ) throws Exception {
        String currentName = logicalModelFileName(current);
        Map<String, Object> workspaceState = loadWorkspaceState(
            MiniJson.text(workspace, "id")
        );
        List<Object> localFiles = MiniJson.array(workspaceState.get("local_files"));
        Map<String, Object> source = findUnmappedWorkspaceFile(localFiles, currentName);
        if (source == null || !loadedModelMatchesWorkspaceFile(
            current, MiniJson.text(source, "path")
        )) {
            throw new IllegalStateException(
                "This CAD file is not an unmapped file in the selected Nexus workspace. "
                    + "Only files physically present in that workspace can be registered here."
            );
        }
        List<Map<String, Object>> files = new ArrayList<Map<String, Object>>();
        List<String> ownerNames = new ArrayList<String>();
        if (current instanceof Model2D) {
            Models references = ((Model2D) current).ListModels();
            if (references != null) {
                for (int index = 0; index < references.getarraysize(); index++) {
                    Model reference = references.get(index);
                    String name = logicalModelFileName(reference);
                    String lower = name.toLowerCase();
                    if ((lower.endsWith(".prt") || lower.endsWith(".asm"))
                        && !ownerNames.contains(name)) ownerNames.add(name);
                }
            }
            if (ownerNames.size() != 1) {
                throw new IllegalStateException(
                    "A new drawing must reference exactly one PRT or ASM model before it can be registered."
                );
            }
            String ownerName = ownerNames.get(0);
            if (!isCadNameManaged(ownerName, workspace)) {
                Map<String, Object> ownerSource = findUnmappedWorkspaceFile(
                    localFiles, ownerName
                );
                Model ownerModel = findSessionModel(ownerName);
                if (ownerSource == null || ownerModel == null
                    || !loadedModelMatchesWorkspaceFile(
                        ownerModel, MiniJson.text(ownerSource, "path")
                    )) {
                    throw new IllegalStateException(
                        "The drawing's unregistered model " + ownerName
                            + " must also be present and loaded from this Nexus workspace."
                    );
                }
                files.add(registrationFile(ownerSource));
            }
        }
        Map<String, Object> currentFile = registrationFile(source);
        if (!ownerNames.isEmpty()) currentFile.put("drawing_models", ownerNames);
        files.add(currentFile);
        StringBuilder prompt = new StringBuilder();
        prompt.append("Nexus will register and check out these new native CAD files in the selected workspace:\n\n");
        for (Map<String, Object> file : files) {
            prompt.append("  ").append(MiniJson.text(file, "filename")).append("\n");
        }
        prompt.append("\nContinue?");
        if (!NexusDialogs.confirm(
            prompt.toString(), "Register New CAD", JOptionPane.QUESTION_MESSAGE
        )) return false;
        api.registerNewCad(MiniJson.text(workspace, "id"), files);
        return true;
    }

    private static Map<String, Object> findUnmappedWorkspaceFile(
        List<Object> localFiles, String wantedName
    ) {
        for (Object value : localFiles) {
            Map<String, Object> local = MiniJson.object(value);
            if ("UNMAPPED".equalsIgnoreCase(MiniJson.text(local, "status"))
                && logicalCreoFileName(MiniJson.text(local, "logical_file_name"))
                    .equalsIgnoreCase(logicalCreoFileName(wantedName))) {
                return local;
            }
        }
        return null;
    }

    private static Map<String, Object> registrationFile(Map<String, Object> local) {
        Map<String, Object> file = new LinkedHashMap<String, Object>();
        file.put("filename", MiniJson.text(local, "filename"));
        file.put("path", MiniJson.text(local, "path"));
        return file;
    }

    private static Model findSessionModel(String wantedName) throws Exception {
        Models models = session.ListModels();
        if (models == null) return null;
        for (int index = 0; index < models.getarraysize(); index++) {
            Model model = models.get(index);
            if (model != null && logicalModelFileName(model)
                .equalsIgnoreCase(logicalCreoFileName(wantedName))) return model;
        }
        return null;
    }

    private static Map<String, Object> chooseWorkspace() throws Exception {
        requireContext();
        installCommandGuards();
        String previousWorkspaceId = selectedWorkspace == null
            ? ""
            : MiniJson.text(selectedWorkspace, "id");
        List<Object> raw = api.listWorkspaces();
        List<WorkspaceChoice> choices = new ArrayList<WorkspaceChoice>();
        for (Object item : raw) {
            choices.add(new WorkspaceChoice(MiniJson.object(item)));
        }
        choices.add(new WorkspaceChoice(null));
        Object selected = NexusDialogs.choose(
            "Select the local CAD workspace used by this Creo session:",
            "Nexus CAD Workspace",
            choices.toArray(),
            choices.get(0)
        );
        if (!(selected instanceof WorkspaceChoice)) {
            return selectedWorkspace;
        }
        WorkspaceChoice choice = (WorkspaceChoice) selected;
        if (choice.workspace == null) {
            String name = NexusDialogs.input(
                "Workspace name:", "Create Nexus CAD Workspace"
            );
            if (name == null || name.trim().length() == 0) {
                return selectedWorkspace;
            }
            selectedWorkspace = api.createWorkspace(name.trim());
        } else {
            selectedWorkspace = choice.workspace;
        }
        if (!previousWorkspaceId.equalsIgnoreCase(MiniJson.text(selectedWorkspace, "id"))) {
            localDraftModels.clear();
        }
        NexusCreoPaths.changeDirectory(session, MiniJson.text(selectedWorkspace, "path"));
        NexusDialogs.info(
            "Creo working directory:\n" + MiniJson.text(selectedWorkspace, "path"),
            "Nexus CAD Workspace"
        );
        return selectedWorkspace;
    }

    private static Map<String, Object> requireWorkspace() throws Exception {
        requireContext();
        if (selectedWorkspace == null) {
            chooseWorkspace();
        }
        if (selectedWorkspace == null) {
            throw new IllegalStateException("Select a Nexus CAD workspace first.");
        }
        return selectedWorkspace;
    }

    private static void retrieve() throws Exception {
        Map<String, Object> workspace = requireWorkspace();
        installCommandGuards();
        Map<String, Object> status = chooseProjectCadDocument("Retrieve from Nexus");
        if (status == null) {
            return;
        }
        requireManaged(status);
        int cadId = MiniJson.integer(status, "id");
        String workspaceId = MiniJson.text(workspace, "id");
        String action = MiniJson.text(status, "_nexus_retrieve_action");
        Map<String, Object> result;
        if ("DRAWING".equals(action)) {
            int drawingId = MiniJson.integer(status, "_nexus_selected_drawing_id");
            String modelName = MiniJson.text(status, "file_name");
            String drawingName = selectedDrawingName(status, drawingId);
            String modelKey = logicalCreoFileName(modelName).toLowerCase();
            LoadedModelInfo loaded = loadedCreoModels().get(modelKey);
            boolean modelReplaced = false;
            if (loaded != null) {
                String drawingAction = NexusDialogs.chooseRetrieveDrawingAction(
                    modelName, drawingName
                );
                if ("Cancel".equals(drawingAction)) return;
                if ("Replace Model + Drawing".equals(drawingAction)) {
                    ensureReloadIsSafe(loaded.model, workspace, false);
                    eraseForReload(loaded.model);
                    Map<String, Object> modelResult = api.retrieve(cadId, workspaceId, NexusDrawingFormats.loaded(session));
                    displayManagedResult(modelResult);
                    modelReplaced = true;
                }
                result = api.retrieveDrawing(cadId, drawingId, workspaceId, NexusDrawingFormats.loaded(session));
            } else {
                Map<String, Object> modelResult = api.retrieve(cadId, workspaceId, NexusDrawingFormats.loaded(session));
                displayManagedResult(modelResult);
                result = api.retrieveDrawing(cadId, drawingId, workspaceId, NexusDrawingFormats.loaded(session));
            }
            displayManagedResult(result);
            NexusDialogs.info(
                drawingName + " was retrieved. "
                    + (loaded == null ? "The model package was retrieved as well."
                        : modelReplaced ? "The selected model was replaced."
                            : "The selected model was kept loaded."),
                "Nexus Retrieve"
            );
            return;
        }
        result = api.retrieve(cadId, workspaceId, NexusDrawingFormats.loaded(session));
        displayManagedResult(result);
        Map<String, Object> refreshed = MiniJson.object(result.get("cad"));
        String mode = MiniJson.bool(refreshed, "can_modify") ? "editable" : "read-only";
        NexusDialogs.info(
            MiniJson.text(refreshed, "file_name") + " was retrieved " + mode + ".",
            "Nexus Retrieve"
        );
    }

    private static String selectedDrawingName(
        Map<String, Object> cad, int drawingId
    ) {
        for (Object raw : MiniJson.array(cad.get("related_drawings"))) {
            Map<String, Object> drawing = MiniJson.object(raw);
            if (MiniJson.integer(drawing, "id") == drawingId) {
                String name = MiniJson.text(drawing, "file_name");
                return name.length() == 0 ? MiniJson.text(drawing, "name") : name;
            }
        }
        return "Related drawing";
    }

    private static void openPendingCommits() throws Exception {
        List<Object> commits = api.pendingCommits();
        if (commits.isEmpty()) {
            NexusDialogs.info("This project has no Pending commits.", "Nexus Pending Commits");
            return;
        }
        NexusDialogs.PendingCommitSelection selection = NexusDialogs.choosePendingCommit(commits);
        if (selection == null) return;
        Map<String, Object> workspace = requireWorkspace();
        Map<String, Object> result;
        try {
            result = api.openPendingCommit(selection.commit, selection.files, MiniJson.text(workspace, "id"),
                NexusDrawingFormats.loaded(session));
        } catch (NexusApiException error) {
            if ("route_not_found".equals(error.getCode())) {
                throw new IllegalStateException(
                    "The running Nexus desktop app uses an older Creo bridge. Close and reopen Nexus, "
                        + "then use Connect to Active Project in Creo before opening Pending Commits."
                );
            }
            throw error;
        }
        File workspaceRoot = new File(MiniJson.text(workspace, "path")).getCanonicalFile();
        File reviewDirectory = new File(MiniJson.text(result, "directory")).getCanonicalFile();
        if (reviewDirectory.equals(workspaceRoot) || !reviewDirectory.toPath().startsWith(workspaceRoot.toPath())) {
            throw new IllegalStateException(
                "Nexus returned a review folder outside the selected local workspace. Reselect the workspace and try again."
                    + "\n\nSelected workspace: " + workspaceRoot + "\nReview folder: " + reviewDirectory
            );
        }
        String directory = reviewDirectory.getPath();
        Set<String> packageNames = new LinkedHashSet<String>();
        for (Object raw : MiniJson.array(result.get("files"))) {
            String filename = MiniJson.text(MiniJson.object(raw), "filename");
            packageNames.add(logicalCreoFileName(filename).toLowerCase(java.util.Locale.ROOT));
        }
        Set<String> conflicts = new LinkedHashSet<String>();
        Models loaded = session.ListModels();
        if (loaded != null) {
            for (int index = 0; index < loaded.getarraysize(); index++) {
                Model model = loaded.get(index);
                if (model == null) continue;
                String name = delegatedModelFileName(model).toLowerCase(java.util.Locale.ROOT);
                if (packageNames.contains(name)) conflicts.add(name);
            }
        }
        if (!conflicts.isEmpty()) {
            throw new IllegalStateException(
                "Creo already has copies of " + join(conflicts, ", ")
                + " in session. Save any work and erase those copies before opening the review."
            );
        }

        List<String> roots = new ArrayList<String>();
        List<String> drawings = new ArrayList<String>();
        for (Object raw : MiniJson.array(result.get("root_files"))) {
            String filename = String.valueOf(raw);
            if (logicalCreoFileName(filename).toLowerCase(java.util.Locale.ROOT).endsWith(".drw")) {
                drawings.add(filename);
            } else {
                roots.add(filename);
            }
        }
        roots.addAll(drawings);
        List<String> formatWarnings = NexusDrawingFormats.prepare(session, result, workspaceRoot);
        String previousDirectory = session.GetCurrentDirectory();
        List<Model> opened = new ArrayList<Model>();
        try {
            NexusCreoPaths.changeDirectory(session, directory);
            for (String filename : roots) {
                ModelDescriptor descriptor = pfcModel.ModelDescriptor_CreateFromFileName(
                    logicalCreoFileName(filename)
                );
                Matcher iteration = Pattern.compile("\\.(\\d+)$").matcher(filename);
                if (iteration.find()) descriptor.SetFileVersion(Integer.valueOf(iteration.group(1)));
                Model model = session.RetrieveModel(descriptor);
                if (model == null || !modelIsInsideWorkspace(model, directory)) {
                    throw new IllegalStateException("Creo did not load the review copy of " + filename + ".");
                }
                Map<String, LoadedModelInfo> dependencies = new LinkedHashMap<String, LoadedModelInfo>();
                walkLoadedModels(dependencies, model, "review", new LinkedHashSet<String>());
                for (LoadedModelInfo dependency : dependencies.values()) {
                    if (NexusDrawingFormats.isFormat(safeFileName(dependency.model))) continue;
                    if (!modelIsInsideWorkspace(delegatedGenericModel(dependency.model), directory)) {
                        throw new IllegalStateException(
                            "Creo resolved " + dependency.model.GetFileName()
                            + " outside the review package. Erase the external copy and reopen the review."
                        );
                    }
                }
                opened.add(model);
            }
            NexusDrawingFormats.complete(session, api, workspace, result, formatWarnings);
        } finally {
            NexusCreoPaths.changeDirectory(session, previousDirectory);
        }
        installCommandGuards();
        for (Model model : opened) activateModel(model);
    }

    static boolean isPendingReviewModel(Model model) {
        if (model == null) return false;
        try {
            String origin = model.GetOrigin();
            if (origin == null || !new File(origin).isAbsolute()) return false;
            if (!NexusCreoPaths.originalPath(origin).toString().toLowerCase(java.util.Locale.ROOT)
                .contains("nexus-creo-pending-reviews")) return false;
            File path = NexusCreoPaths.canonicalFile(origin);
            for (; path != null; path = path.getParentFile()) {
                File parent = path.getParentFile();
                if (parent != null && path.getName().toLowerCase(java.util.Locale.ROOT).startsWith("review-")
                    && "nexus-creo-pending-reviews".equalsIgnoreCase(parent.getName())) return true;
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    private static void requireNotPendingReviewModel(Model model) {
        if (isPendingReviewModel(model)) {
            throw new IllegalStateException("This is a read-only Pending review copy. Open the CAD from its Nexus checkout workspace to edit it.");
        }
    }

    private static Map<String, Object> chooseProjectCadDocument(String title) throws Exception {
        List<Object> raw;
        try {
            raw = api.listCadDocuments();
        } catch (NexusApiException error) {
            if ("route_not_found".equals(error.getCode())) {
                throw new IllegalStateException(
                    "The running Nexus bridge does not include the CAD Document list route yet.\n\n"
                        + "Close and restart the Nexus desktop app, then reconnect Creo to the project."
                );
            }
            throw error;
        }
        List<Map<String, Object>> choices = new ArrayList<Map<String, Object>>();
        for (Object item : raw) {
            Map<String, Object> cad = MiniJson.object(item);
            if (MiniJson.bool(cad, "managed")
                && !"DRAWING".equalsIgnoreCase(MiniJson.text(cad, "category"))) {
                choices.add(cad);
            }
        }
        if (choices.isEmpty()) {
            throw new IllegalStateException(
                "The active Nexus project has no managed part or assembly CAD Documents to retrieve."
            );
        }
        return NexusDialogs.chooseCadDocument(
            title,
            "Select a CAD Document from the active Nexus project:",
            choices
        );
    }

    private static void showStatus() throws Exception {
        Map<String, Object> status = resolveCurrentModel();
        boolean masterLocalEdit = masterModeAllowsLocalEdit(currentOrActiveModel());
        String owner = MiniJson.text(status, "checked_out_by_username");
        String ownerLine = owner.length() == 0 ? "" : "\nOwner: " + owner;
        NexusDialogs.info(
            "CAD: " + MiniJson.text(status, "number")
                + "\nFile: " + MiniJson.text(status, "file_name")
                + "\nRevision: " + MiniJson.text(status, "revision") + "." + MiniJson.text(status, "iteration")
                + "\nLifecycle: " + MiniJson.text(status, "lifecycle_state")
                + "\nState: " + MiniJson.text(status, "checkout_state")
                + ownerLine
                + "\nWorkspace: " + MiniJson.text(status, "checkout_workspace_name")
                + "\nMaster Mode: " + (masterModeEnabled ? "ON" : "OFF")
                + "\nEditable here: " + (masterLocalEdit ? "Yes (local Master Mode)"
                    : MiniJson.bool(status, "can_modify") ? "Yes" : "No"),
            "Nexus CAD Status"
        );
    }

    private static void showWorkspaceStatus() throws Exception {
        Map<String, Object> workspace = requireWorkspace();
        Map<String, Object> state = loadWorkspaceState(MiniJson.text(workspace, "id"));
        List<Object> localFiles = MiniJson.array(state.get("local_files"));
        List<Object> checkouts = MiniJson.array(state.get("cad_documents"));
        List<String> lines = new ArrayList<String>();
        lines.add("Workspace: " + MiniJson.text(workspace, "name"));
        lines.add("Path: " + MiniJson.text(workspace, "path"));
        lines.add("Local Creo files: " + localFiles.size());
        lines.add("Active Nexus checkouts: " + checkouts.size());
        lines.add("");
        for (Object raw : localFiles) {
            Map<String, Object> file = MiniJson.object(raw);
            lines.add(MiniJson.text(file, "filename") + " - "
                + MiniJson.text(file, "status") + " - "
                + MiniJson.text(file, "detail"));
        }
        NexusDialogs.info(joinList(lines, "\n"), "Nexus Workspace Status");
    }

    private static void showHistory() throws Exception {
        Map<String, Object> status = resolveCurrentModel();
        Map<String, Object> result = api.cadHistory(MiniJson.integer(status, "id"));
        List<Object> history = MiniJson.array(result.get("history"));
        List<String> lines = new ArrayList<String>();
        lines.add("CAD: " + MiniJson.text(status, "file_name"));
        lines.add("Current revision: " + MiniJson.text(status, "revision") + "."
            + MiniJson.integer(status, "iteration"));
        lines.add("");
        for (Object raw : history) {
            Map<String, Object> entry = MiniJson.object(raw);
            String action = MiniJson.text(entry, "action");
            String timestamp = MiniJson.text(entry, "created_at");
            String user = MiniJson.text(entry, "username");
            if (user.length() == 0) user = MiniJson.text(entry, "user_id");
            String note = MiniJson.text(entry, "note");
            String workspaceName = MiniJson.text(entry, "workspace_name");
            String line = timestamp + "  " + action;
            if (user.length() > 0) line += "  by " + user;
            if (workspaceName.length() > 0) line += "  [" + workspaceName + "]";
            if (note.length() > 0) line += "\n  " + note;
            lines.add(line);
        }
        if (history.isEmpty()) lines.add("No checkout history is recorded.");
        NexusDialogs.info(joinList(lines, "\n"), "Nexus CAD History");
    }

    private static void reviseCurrent() throws Exception {
        requireNotPendingReviewModel(currentOrActiveModel());
        Map<String, Object> status = resolveCurrentModel();
        if (MiniJson.bool(status, "can_modify")) {
            throw new IllegalStateException(
                "Undo or check in the active checkout before creating a new CAD revision."
            );
        }
        boolean confirmed = NexusDialogs.confirm(
            "Create the next CAD revision for " + MiniJson.text(status, "file_name") + "?",
            "Nexus CAD Revision",
            JOptionPane.QUESTION_MESSAGE
        );
        if (!confirmed) return;
        Map<String, Object> result = api.revise(MiniJson.integer(status, "id"));
        Map<String, Object> revised = MiniJson.object(result.get("cad"));
        NexusDialogs.info(
            "New CAD revision created: " + MiniJson.text(revised, "revision") + "."
                + MiniJson.integer(revised, "iteration")
                + "\nCheck it out before editing.",
            "Nexus CAD Revision"
        );
    }

    private static void releaseCurrent() throws Exception {
        requireNotPendingReviewModel(currentOrActiveModel());
        Map<String, Object> status = resolveCurrentModel();
        if (MiniJson.text(status, "checkout_state").length() > 0
            && !"CHECKED_IN".equals(MiniJson.text(status, "checkout_state"))) {
            throw new IllegalStateException(
                "Check in or undo the active checkout before releasing this CAD Document."
            );
        }
        boolean confirmed = NexusDialogs.confirm(
            "Release " + MiniJson.text(status, "file_name") + " at revision "
                + MiniJson.text(status, "revision") + "." + MiniJson.integer(status, "iteration") + "?",
            "Nexus Release CAD",
            JOptionPane.QUESTION_MESSAGE
        );
        if (!confirmed) return;
        Map<String, Object> result = api.release(MiniJson.integer(status, "id"));
        Map<String, Object> released = MiniJson.object(result.get("cad"));
        NexusDialogs.info(
            "CAD Document released at revision " + MiniJson.text(released, "revision")
                + "." + MiniJson.integer(released, "iteration") + ".",
            "Nexus Release CAD"
        );
    }

    private static NexusDialogs.ConflictItem conflictItem(Map<String, Object> conflict) {
        List<Object> rawActions = MiniJson.array(conflict.get("actions"));
        String[] actionCodes = new String[rawActions.size()];
        String[] actionLabels = new String[rawActions.size()];
        for (int index = 0; index < rawActions.size(); index++) {
            Map<String, Object> action = MiniJson.object(rawActions.get(index));
            actionCodes[index] = MiniJson.text(action, "code");
            actionLabels[index] = MiniJson.text(action, "label");
        }
        List<String> context = new ArrayList<String>();
        String owner = MiniJson.text(conflict, "owner");
        String workspace = MiniJson.text(conflict, "workspace");
        String revision = MiniJson.text(conflict, "revision");
        int iteration = MiniJson.integer(conflict, "iteration");
        if (owner.length() > 0) context.add("Owner: " + owner);
        if (workspace.length() > 0) context.add("Workspace: " + workspace);
        if (revision.length() > 0 || iteration > 0) {
            context.add("Revision: " + revision + "." + iteration);
        }
        return new NexusDialogs.ConflictItem(
            MiniJson.text(conflict, "id"),
            MiniJson.text(conflict, "object"),
            MiniJson.text(conflict, "description"),
            MiniJson.text(conflict, "name"),
            joinList(context, " | "),
            MiniJson.text(conflict, "severity"),
            actionCodes,
            actionLabels,
            MiniJson.text(conflict, "default_action")
        );
    }

    private static NexusDialogs.ConflictResult showConflicts(
        List<Object> conflicts, String title
    ) {
        NexusDialogs.ConflictItem[] items =
            new NexusDialogs.ConflictItem[conflicts.size()];
        for (int index = 0; index < conflicts.size(); index++) {
            items[index] = conflictItem(MiniJson.object(conflicts.get(index)));
        }
        return NexusDialogs.conflicts(title, items);
    }

    private static String chooseEditConflictAction(
        Map<String, Object> status, String title
    ) {
        List<Object> conflicts = MiniJson.array(status.get("edit_conflicts"));
        if (conflicts.isEmpty()) return "CANCEL";
        NexusDialogs.ConflictResult resolution = showConflicts(conflicts, title);
        if (resolution == null) return "CANCEL";
        Map<String, Object> conflict = MiniJson.object(conflicts.get(0));
        return resolution.actionFor(MiniJson.text(conflict, "id"));
    }

    private static boolean applyEditConflictAction(
        String action,
        Map<String, Object> status,
        Model model,
        boolean preserveLocalChanges
    ) throws Exception {
        if ("CONTINUE_LOCALLY".equals(action)) {
            Map<String, Object> workspace = requireWorkspace();
            if (!modelMatchesWorkspace(
                model,
                MiniJson.text(workspace, "path"),
                MiniJson.text(status, "file_name")
            )) {
                throw new IllegalStateException(
                    "Open the CAD Document from its selected Nexus workspace before continuing locally."
                );
            }
            api.setEditIntent(
                MiniJson.integer(status, "id"),
                MiniJson.text(workspace, "id"),
                preserveLocalChanges
                    ? "Creo detected a local modification before checkout."
                    : "User chose to continue locally."
            );
            markLocalDraft(model);
            return true;
        }
        if ("CHECKOUT_NOW".equals(action) || "REVISE_AND_CHECKOUT".equals(action)) {
            Map<String, Object> workspace = requireWorkspace();
            boolean retained = checkoutCurrentModel(
                status,
                model,
                workspace,
                preserveLocalChanges,
                false,
                "REVISE_AND_CHECKOUT".equals(action)
            );
            return retained;
        }
        return false;
    }

    static boolean beginEditCommand() throws Exception {
        if (localExportActive) return true;
        Model model = currentOrActiveModel();
        if (!resolveModelConflict(model, false)) return false;
        if (model != null) {
            Set<String> authorized = authorizedEditModels.get();
            if (authorized == null) {
                authorized = new LinkedHashSet<String>();
                authorizedEditModels.set(authorized);
            }
            authorized.add(modelGuardKey(model));
        }
        return true;
    }

    static void endEditCommand() {
        authorizedEditModels.remove();
    }

    static boolean beginBalloonEdit(Model drawing) throws Exception {
        requireNotPendingReviewModel(drawing);
        return connected ? beginEditCommand() : resolveModelConflict(drawing, false);
    }

    static void beginModelRegeneration(Model model) {
        String key = modelGuardKey(model);
        if (key.length() == 0) return;
        synchronized (modelRegenerationDepth) {
            Integer depth = modelRegenerationDepth.get(key);
            modelRegenerationDepth.put(key, Integer.valueOf(
                depth == null ? 1 : depth.intValue() + 1
            ));
        }
    }

    static void endModelRegeneration(Model model) {
        String key = modelGuardKey(model);
        if (key.length() == 0) return;
        synchronized (modelRegenerationDepth) {
            Integer depth = modelRegenerationDepth.get(key);
            if (depth == null || depth.intValue() <= 1) {
                modelRegenerationDepth.remove(key);
            } else {
                modelRegenerationDepth.put(key, Integer.valueOf(depth.intValue() - 1));
            }
        }
    }

    private static boolean isModelRegenerating(Model model) {
        String key = modelGuardKey(model);
        if (key.length() == 0) return false;
        synchronized (modelRegenerationDepth) {
            return modelRegenerationDepth.containsKey(key);
        }
    }

    private static boolean isAuthorizedEditCommand(Model model) {
        if (isDelegatedSave(model)) return true;
        Set<String> authorized = authorizedEditModels.get();
        return authorized != null && authorized.contains(modelGuardKey(model));
    }

    private static String modelGuardKey(Model model) {
        if (model == null) return "";
        try {
            String fileName = logicalCreoFileName(model.GetFileName()).toLowerCase();
            String origin = model.GetOrigin();
            String path = origin == null || !new File(origin).isAbsolute() ? ""
                : NexusCreoPaths.originalPath(origin).toString().toLowerCase(java.util.Locale.ROOT);
            return path + "|" + fileName;
        } catch (Throwable ignored) {
            return "";
        }
    }

    static void requireModelEdit(Model model, String operation) throws jxthrowable {
        if (localExportActive) return;
        try {
            // The edit command checks authorization once; regeneration is not a user edit.
            if (isAuthorizedEditCommand(model) || isModelRegenerating(model)) return;
            boolean preserveLocalChanges = false;
            try {
                preserveLocalChanges = model != null && model.GetIsModified();
            } catch (Throwable ignored) {
            }
            if (resolveModelConflict(model, preserveLocalChanges)) return;
            XCancelProEAction.Throw();
        } catch (jxthrowable error) {
            throw error;
        } catch (Throwable error) {
            String detail = error.getMessage() == null
                ? String.valueOf(error)
                : error.getMessage();
            NexusDialogs.error(
                "Nexus could not authorize " + operation + ".\n\n" + detail,
                "Nexus Edit Conflict"
            );
            XCancelProEAction.Throw();
        }
    }

    static Model modelForChild(Child child) {
        if (child == null) return currentOrActiveModel();
        try {
            Parent parent = child.GetDBParent();
            for (int depth = 0; parent != null && depth < 12; depth++) {
                if (parent instanceof Model) return (Model) parent;
                if (!(parent instanceof Child)) break;
                parent = ((Child) parent).GetDBParent();
            }
        } catch (Throwable ignored) {
        }
        return currentOrActiveModel();
    }

    static boolean resolveModelConflict(Model model, boolean preserveLocalChanges)
        throws Exception {
        requireNotPendingReviewModel(model);
        if (model == null || api == null) return true;
        if (!connected) {
            if (NexusSaveGuard.isTrackedWorkspaceFile(model, model.GetFileName())) {
                throw new IllegalStateException("Connect to Nexus before modifying managed CAD.");
            }
            return true;
        }
        if (masterModeAllowsLocalEdit(model)) return true;
        if (isLocalDraftModel(model)) return true;
        Map<String, Object> status = resolveCadForModel(model);
        if (!MiniJson.bool(status, "managed")) return true;
        String assignedWorkspace = MiniJson.text(status, "workspace_path");
        if (assignedWorkspace.length() == 0) assignedWorkspace = MiniJson.text(selectedWorkspace, "path");
        if (!modelIsInsideWorkspace(model, assignedWorkspace)) {
            throw new IllegalStateException("Enable Master Mode (Master/Admin) to modify this external copy, or open the CAD Document from its Nexus workspace.");
        }
        if (MiniJson.bool(status, "can_modify")) return true;
        if (MiniJson.bool(status, "local_edit_intent")
            && selectedWorkspace != null
            && modelMatchesWorkspace(
                model,
                MiniJson.text(selectedWorkspace, "path"),
                MiniJson.text(status, "file_name")
            )) {
            markLocalDraft(model);
            return true;
        }
        return applyEditConflictAction(
            chooseEditConflictAction(status, "Conflicts"),
            status,
            model,
            preserveLocalChanges
        );
    }

    private static void checkout() throws Exception {
        Map<String, Object> workspace = requireWorkspace();
        installCommandGuards();
        Model current = requireCurrentModel();
        requireNotPendingReviewModel(current);
        Map<String, Object> status = resolveCadForModel(current);
        if (!MiniJson.bool(status, "managed")) {
            if (!registerUnmanagedWorkspaceModel(current, workspace)) return;
            activateModel(current);
            NexusDialogs.info(
                "The new CAD file was registered and checked out in the selected Nexus workspace.",
                "Nexus Check Out"
            );
            return;
        }
        requireManaged(status);
        boolean currentIsWorkspaceModel = modelMatchesWorkspace(
            current,
            MiniJson.text(workspace, "path"),
            MiniJson.text(status, "file_name")
        );
        if (MiniJson.bool(status, "can_modify")) {
            String checkoutWorkspaceId = MiniJson.text(status, "checkout_workspace_id");
            if (!MiniJson.text(workspace, "id").equalsIgnoreCase(checkoutWorkspaceId)) {
                throw new IllegalStateException(
                    "This CAD Document is already checked out in workspace "
                        + MiniJson.text(status, "checkout_workspace_name")
                        + ". Select that CAD workspace before reopening it."
                );
            }
            if (currentIsWorkspaceModel) {
                activateModel(current);
            } else {
                ensureReloadIsSafe(current, workspace, false);
                Map<String, Object> existing = api.retrieve(
                    MiniJson.integer(status, "id"), MiniJson.text(workspace, "id"), NexusDrawingFormats.loaded(session)
                );
                eraseForReload(current);
                displayManagedResult(existing);
            }
            NexusDialogs.info(
                "The existing checkout was reopened from its Nexus CAD workspace.",
                "Nexus Check Out"
            );
            return;
        }
        if ("CHECKED_OUT_BY_OTHER".equals(MiniJson.text(status, "checkout_state"))) {
            String action = chooseEditConflictAction(status, "Conflicts");
            if ("CONTINUE_LOCALLY".equals(action)) {
                applyEditConflictAction(action, status, current, false);
                NexusDialogs.info(
                    "Local edit intent is active. Nexus check-in remains blocked until "
                        + "you obtain the checkout.",
                    "Nexus Conflict Management"
                );
            }
            return;
        }
        boolean preserveLocalChanges = MiniJson.bool(status, "local_edit_intent");
        if (preserveLocalChanges) {
            boolean adopt = NexusDialogs.confirm(
                "A local edit intent is active. Adopt the local changes into the Nexus checkout?",
                "Nexus Check Out",
                JOptionPane.QUESTION_MESSAGE
            );
            if (!adopt) return;
        }
        ensureReloadIsSafe(current, workspace, preserveLocalChanges);
        boolean reviseReleased = false;
        if ("RELEASED".equals(MiniJson.text(status, "lifecycle_state"))) {
            String action = chooseEditConflictAction(status, "Conflicts");
            if ("CONTINUE_LOCALLY".equals(action)) {
                applyEditConflictAction(action, status, current, false);
                NexusDialogs.info(
                    "Local edit intent is active. Nexus check-in remains blocked until "
                        + "the released CAD Document is revised and checked out.",
                    "Nexus Conflict Management"
                );
                return;
            }
            if (!"REVISE_AND_CHECKOUT".equals(action)) return;
            reviseReleased = true;
        }

        Map<String, Object> result = null;
        String itemRevision = null;
        boolean itemRevisionPrompted = false;
        while (result == null) {
            try {
                result = api.checkout(
                    MiniJson.integer(status, "id"),
                    MiniJson.text(workspace, "id"),
                    reviseReleased,
                    itemRevision,
                    preserveLocalChanges,
                    NexusDrawingFormats.loaded(session)
                );
            } catch (NexusApiException error) {
                if ("cad_revision_required".equals(error.getCode()) && !reviseReleased) {
                    boolean confirmed = NexusDialogs.confirm(
                        error.getMessage() + "\n\nContinue and revise the affected CAD Documents?",
                        "Nexus CAD Revision",
                        JOptionPane.QUESTION_MESSAGE
                    );
                    if (!confirmed) return;
                    reviseReleased = true;
                    continue;
                }
                if ("item_revision_required".equals(error.getCode()) && !itemRevisionPrompted) {
                    itemRevisionPrompted = true;
                    String revision = NexusDialogs.input(
                        "An associated Item is Released. Enter its next revision (for example B):",
                        "Nexus Item Revision"
                    );
                    if (revision == null || revision.trim().length() == 0) return;
                    itemRevision = revision.trim();
                    continue;
                }
                throw error;
            }
        }

        if (currentIsWorkspaceModel) {
            localDraftModels.remove(localDraftKey(current));
            activateModel(current);
        } else {
            eraseForReload(current);
            displayManagedResult(result);
        }
        NexusDialogs.info(
            "CAD checkout completed. The managed workspace copy is now editable.",
            "Nexus Check Out"
        );
    }

    private static boolean checkoutCurrentModel(
        Map<String, Object> status,
        Model current,
        Map<String, Object> workspace,
        boolean preserveLocalChanges,
        boolean notify,
        boolean reviseReleasedConfirmed
    ) throws Exception {
        if ("CHECKED_OUT_BY_OTHER".equals(MiniJson.text(status, "checkout_state"))) {
            throw new IllegalStateException(
                "This CAD Document is checked out by "
                    + (MiniJson.text(status, "checked_out_by_username").length() == 0
                        ? "another Nexus user"
                        : MiniJson.text(status, "checked_out_by_username")) + "."
            );
        }
        boolean retained = modelMatchesWorkspace(
            current,
            MiniJson.text(workspace, "path"),
            MiniJson.text(status, "file_name")
        );
        if (!retained) {
            throw new IllegalStateException(
                "Conflict Management will not replace or close the active Creo model. "
                    + "Open its managed copy from the selected Nexus workspace, then retry."
            );
        }
        boolean reviseReleased = reviseReleasedConfirmed;
        if ("RELEASED".equals(MiniJson.text(status, "lifecycle_state"))
            && !reviseReleased) {
            boolean confirmed = NexusDialogs.confirm(
                "This CAD Document is Released. Create its next CAD revision and check it out?",
                "Nexus Check Out",
                JOptionPane.QUESTION_MESSAGE
            );
            if (!confirmed) return false;
            reviseReleased = true;
        }
        Map<String, Object> result = null;
        String itemRevision = null;
        boolean itemRevisionPrompted = false;
        while (result == null) {
            try {
                result = api.checkout(
                    MiniJson.integer(status, "id"),
                    MiniJson.text(workspace, "id"),
                    reviseReleased,
                    itemRevision,
                    preserveLocalChanges,
                    NexusDrawingFormats.loaded(session)
                );
            } catch (NexusApiException error) {
                if ("cad_revision_required".equals(error.getCode()) && !reviseReleased) {
                    boolean confirmed = NexusDialogs.confirm(
                        error.getMessage() + "\n\nContinue and revise the affected CAD Documents?",
                        "Nexus CAD Revision",
                        JOptionPane.QUESTION_MESSAGE
                    );
                    if (!confirmed) return false;
                    reviseReleased = true;
                    continue;
                }
                if ("item_revision_required".equals(error.getCode()) && !itemRevisionPrompted) {
                    itemRevisionPrompted = true;
                    String revision = NexusDialogs.input(
                        "An associated Item is Released. Enter its next revision (for example B):",
                        "Nexus Item Revision"
                    );
                    if (revision == null || revision.trim().length() == 0) return false;
                    itemRevision = revision.trim();
                    continue;
                }
                throw error;
            }
        }
        localDraftModels.remove(localDraftKey(current));
        // Conflict resolution must never erase, retrieve, display, activate, or
        // switch models. The original Creo command continues in the same window.
        if (notify) {
            NexusDialogs.info(
                "CAD checkout completed. The managed workspace copy is now editable.",
                "Nexus Check Out"
            );
        }
        return true;
    }

    private static void checkin() throws Exception {
        Map<String, Object> context = api.getContext();
        boolean wasMasterMode = masterModeEnabled;
        boolean masterMode = activeMasterMode(context);
        if (wasMasterMode && !masterMode) {
            NexusDialogs.warning("The Nexus login or project changed. Enable Master Mode for the current project before retrying.",
                "Nexus Check In");
            return;
        }
        if (MiniJson.bool(MiniJson.object(context.get("user")), "can_delegate_checkin")) {
            String normal = "Check in workspace files";
            String delegated = "Submit session files as a designer (Master/Admin)";
            String title = masterMode ? "Nexus Check In - Master Mode" : "Nexus Check In";
            Object mode = NexusDialogs.choose("Choose the check-in workflow:", title,
                new Object[] {normal, delegated}, masterMode ? delegated : normal);
            if (mode == null) return;
            if (delegated.equals(mode)) {
                delegatedCheckin(masterMode);
                return;
            }
        }
        Map<String, Object> workspace = requireWorkspace();
        List<CheckinChoice> choices = checkinChoices(workspace);
        if (choices.isEmpty()) {
            NexusDialogs.info(
                "No managed CAD Documents are available for check-in in this workspace.",
                "Nexus Check In"
            );
            return;
        }
        Object[] labels = new Object[choices.size()];
        boolean[] selected = new boolean[choices.size()];
        for (int index = 0; index < choices.size(); index++) {
            CheckinChoice choice = choices.get(index);
            labels[index] = choice.checklistItem();
            selected[index] = choice.defaultSelected();
        }
        NexusDialogs.ChecklistResult selection = NexusDialogs.checklist(
            "Workspace: " + MiniJson.text(workspace, "name")
                + "    Select parts, assemblies, and drawings to check in:",
            "Nexus Check In",
            labels,
            selected,
            "Check-in comment:"
        );
        if (selection == null) return;
        String note = selection.note.trim();
        if (note.length() == 0) return;
        if (selection.selectedIndexes.length == 0) {
            NexusDialogs.info("No CAD Documents were selected.", "Nexus Check In");
            return;
        }

        Map<Integer, CheckinChoice> allChoices =
            new LinkedHashMap<Integer, CheckinChoice>();
        for (CheckinChoice choice : choices) {
            int cadId = MiniJson.integer(choice.status, "id");
            if (cadId > 0) allChoices.put(Integer.valueOf(cadId), choice);
        }
        Map<Integer, CheckinChoice> selectedChoices =
            new LinkedHashMap<Integer, CheckinChoice>();
        Set<Integer> skippedCadIds = new LinkedHashSet<Integer>(allChoices.keySet());
        Set<String> skippedFileNames = new LinkedHashSet<String>();
        Set<Integer> explicitSkippedCadIds = new LinkedHashSet<Integer>();
        Set<String> explicitSkippedNames = new LinkedHashSet<String>();
        Set<String> skippedUnmanagedNames = new LinkedHashSet<String>();
        for (Integer index : selection.skippedIndexes) {
            CheckinChoice choice = choices.get(index.intValue());
            String name = choice.fileName().toLowerCase(java.util.Locale.ROOT);
            explicitSkippedNames.add(name);
            int cadId = MiniJson.integer(choice.status, "id");
            if (cadId > 0) explicitSkippedCadIds.add(Integer.valueOf(cadId));
            else skippedUnmanagedNames.add(name);
        }
        for (CheckinChoice choice : choices) skippedFileNames.add(choice.fileName().toLowerCase(java.util.Locale.ROOT));
        List<CheckinChoice> selectedNewCandidates = new ArrayList<CheckinChoice>();
        for (int index = 0; index < selection.selectedIndexes.length; index++) {
            CheckinChoice choice = choices.get(selection.selectedIndexes[index]);
            skippedFileNames.remove(choice.fileName().toLowerCase(java.util.Locale.ROOT));
            if (choice.isNewCadCandidate()) {
                selectedNewCandidates.add(choice);
                continue;
            }
            int cadId = MiniJson.integer(choice.status, "id");
            if (cadId > 0) {
                selectedChoices.put(Integer.valueOf(cadId), choice);
                skippedCadIds.remove(Integer.valueOf(cadId));
            }
        }
        if (selectedChoices.isEmpty() && selectedNewCandidates.isEmpty()) {
            NexusDialogs.info("No CAD Documents were selected.", "Nexus Check In");
            return;
        }
        List<String> structureWarnings = new ArrayList<String>();
        Map<String, Object> creoMetadata = captureCreoStructure(
            selectedNewCandidates, selectedChoices, structureWarnings, explicitSkippedNames, skippedUnmanagedNames
        );
        if (creoMetadata == null) return;
        Map<String, Object> detectedDrawingModels = MiniJson.object(
            creoMetadata.get("drawing_models_by_file")
        );
        boolean addedDrawingOwner = false;
        for (CheckinChoice drawing : new ArrayList<CheckinChoice>(selectedNewCandidates)) {
            Object rawNames = detectedDrawingModels.get(drawing.fileName().toLowerCase());
            List<Object> ownerNames = MiniJson.array(rawNames);
            if (!isDrawingChoice(drawing) || ownerNames.size() != 1) continue;
            String ownerName = String.valueOf(ownerNames.get(0));
            boolean alreadySelected = false;
            for (CheckinChoice selectedChoice : selectedNewCandidates) {
                if (selectedChoice.fileName().equalsIgnoreCase(ownerName)) {
                    alreadySelected = true;
                    break;
                }
            }
            if (alreadySelected || isCadNameManaged(ownerName, workspace)) continue;
            if (skippedFileNames.contains(ownerName.toLowerCase(java.util.Locale.ROOT))) {
                throw new IllegalStateException("The new drawing's model was marked Skip. Select that model explicitly or skip the drawing too.");
            }
            CheckinChoice ownerCandidate = null;
            for (CheckinChoice choice : choices) {
                if (choice.isNewCadCandidate()
                    && choice.fileName().equalsIgnoreCase(ownerName)
                    && choice.localFile != null
                    && choice.loaded != null
                    && loadedModelMatchesWorkspaceFile(
                        choice.loaded.model, MiniJson.text(choice.localFile, "path")
                    )) {
                    ownerCandidate = choice;
                    break;
                }
            }
            if (ownerCandidate == null) {
                throw new IllegalStateException(
                    "The new drawing references unregistered model " + ownerName
                        + ", but that model is not an unmapped file in the selected Nexus workspace."
                );
            }
            selectedNewCandidates.add(ownerCandidate);
            addedDrawingOwner = true;
        }
        if (addedDrawingOwner) {
            if (structureWarnings != null) structureWarnings.clear();
            creoMetadata = captureCreoStructure(selectedNewCandidates, selectedChoices, structureWarnings,
                explicitSkippedNames, skippedUnmanagedNames);
            if (creoMetadata == null) return;
        }
        if (!selectedNewCandidates.isEmpty()) {
            StringBuilder prompt = new StringBuilder();
            prompt.append("Nexus will create CAD Document records and check out these new Creo files before staging them in Pending:\n\n");
            List<Map<String, Object>> files = new ArrayList<Map<String, Object>>();
            for (CheckinChoice choice : selectedNewCandidates) {
                Map<String, Object> file = new LinkedHashMap<String, Object>();
                file.put("filename", MiniJson.text(choice.localFile, "filename"));
                file.put("path", MiniJson.text(choice.localFile, "path"));
                Map<String, Object> drawingModels = MiniJson.object(
                    creoMetadata.get("drawing_models_by_file")
                );
                Object related = drawingModels.get(choice.fileName().toLowerCase());
                if (related instanceof List) file.put("drawing_models", related);
                files.add(file);
                prompt.append("  ").append(choice.fileName()).append("\n");
            }
            prompt.append("\nThe CAD files stay in this workspace. Continue?");
            if (!NexusDialogs.confirm(
                prompt.toString(), "Register New CAD Documents", JOptionPane.QUESTION_MESSAGE
            )) return;
            Map<String, Object> registration = api.registerNewCad(
                MiniJson.text(workspace, "id"), files
            );
            List<Object> registered = MiniJson.array(registration.get("registered"));
            if (registered.size() != selectedNewCandidates.size()) {
                throw new IllegalStateException("Nexus did not register every selected new CAD model.");
            }
            for (int index = 0; index < registered.size(); index++) {
                CheckinChoice choice = selectedNewCandidates.get(index);
                Map<String, Object> row = MiniJson.object(registered.get(index));
                choice.status = MiniJson.object(row.get("cad"));
                choice.localFile = MiniJson.object(row.get("local_file"));
                choice.workspaceCheckout = true;
                int cadId = MiniJson.integer(choice.status, "id");
                if (cadId <= 0) {
                    throw new IllegalStateException("Nexus registered a new CAD model without an identity.");
                }
                selectedChoices.put(Integer.valueOf(cadId), choice);
                allChoices.put(Integer.valueOf(cadId), choice);
            }
        }
        Map<Integer, String> duplicateActions = new LinkedHashMap<Integer, String>();
        Map<String, String> resolvedConflictActions =
            new LinkedHashMap<String, String>();
        List<String> skipped = new ArrayList<String>();
        Map<String, Object> plan = new LinkedHashMap<String, Object>();
        for (int pass = 0; pass < 8; pass++) {
            List<Integer> selectedCadIds =
                new ArrayList<Integer>(selectedChoices.keySet());
            plan = api.checkinPlan(selectedCadIds, MiniJson.text(workspace, "id"), masterMode,
                new ArrayList<Integer>(explicitSkippedCadIds));
            List<Object> planConflicts = MiniJson.array(plan.get("pdm_conflicts"));
            List<Object> unresolved = new ArrayList<Object>();
            for (Object value : planConflicts) {
                Map<String, Object> conflict = MiniJson.object(value);
                if (!resolvedConflictActions.containsKey(MiniJson.text(conflict, "id"))) {
                    unresolved.add(conflict);
                }
            }
            if (unresolved.isEmpty()) break;
            NexusDialogs.ConflictResult resolution = showConflicts(unresolved, "Conflicts");
            if (resolution == null) return;
            boolean selectionChanged = false;
            for (Object value : unresolved) {
                Map<String, Object> conflict = MiniJson.object(value);
                String conflictId = MiniJson.text(conflict, "id");
                String action = resolution.actionFor(conflictId);
                resolvedConflictActions.put(conflictId, action);
                int cadId = MiniJson.integer(conflict, "cad_document_id");
                CheckinChoice choice = selectedChoices.get(Integer.valueOf(cadId));
                if ("CANCEL".equals(action) || action.length() == 0) return;
                if ("SKIP_OBJECT".equals(action)) {
                    selectedChoices.remove(Integer.valueOf(cadId));
                    skippedCadIds.add(Integer.valueOf(cadId));
                    explicitSkippedCadIds.add(Integer.valueOf(cadId));
                    resolvedConflictActions.clear();
                    selectionChanged = true;
                    if (choice != null && !skipped.contains(choice.fileName())) {
                        skipped.add(choice.fileName());
                    }
                    continue;
                }
                if ("REPLACE_PENDING".equals(action)) {
                    duplicateActions.put(Integer.valueOf(cadId), "replace");
                    continue;
                }
                if ("ADD_REQUIRED_OBJECTS".equals(action)) {
                    for (Object related : MiniJson.array(
                        conflict.get("related_cad_document_ids")
                    )) {
                        int relatedId = jsonInteger(related);
                        if (skippedCadIds.contains(Integer.valueOf(relatedId))) {
                            throw new IllegalStateException("A required CAD Document was marked Skip. Select it explicitly or skip the dependent CAD Document too.");
                        }
                        CheckinChoice relatedChoice = allChoices.get(
                            Integer.valueOf(relatedId)
                        );
                        if (relatedChoice == null
                            || !MiniJson.bool(relatedChoice.status, "can_checkin")) {
                            throw new IllegalStateException(
                                "A required modified dependency is not eligible for check-in: "
                                    + relatedId
                            );
                        }
                        if (!selectedChoices.containsKey(Integer.valueOf(relatedId))) {
                            selectedChoices.put(Integer.valueOf(relatedId), relatedChoice);
                            selectionChanged = true;
                        }
                    }
                    continue;
                }
                if ("CHECKOUT_REQUIRED_MODEL".equals(action)) {
                    List<Object> relatedIds = MiniJson.array(
                        conflict.get("related_cad_document_ids")
                    );
                    if (relatedIds.isEmpty()) {
                        throw new IllegalStateException(
                            "Nexus did not identify the drawing's related CAD model."
                        );
                    }
                    int relatedId = jsonInteger(relatedIds.get(0));
                    if (skippedCadIds.contains(Integer.valueOf(relatedId))) {
                        throw new IllegalStateException("The drawing's model was marked Skip. Select the model explicitly or skip the drawing too.");
                    }
                    CheckinChoice relatedChoice = allChoices.get(Integer.valueOf(relatedId));
                    if (relatedChoice == null || relatedChoice.localFile == null) {
                        throw new IllegalStateException(
                            "The related model is not present in this Nexus workspace. Retrieve it before checking in the drawing."
                        );
                    }
                    api.checkout(relatedId, MiniJson.text(workspace, "id"), false, null, false, NexusDrawingFormats.loaded(session));
                    relatedChoice.status = api.cadStatus(relatedId);
                    Map<String, Object> refreshed = loadWorkspaceState(
                        MiniJson.text(workspace, "id")
                    );
                    for (Object localValue : MiniJson.array(refreshed.get("local_files"))) {
                        Map<String, Object> local = MiniJson.object(localValue);
                        if (MiniJson.integer(local, "cad_document_id") == relatedId) {
                            relatedChoice.localFile = local;
                            break;
                        }
                    }
                    relatedChoice.workspaceCheckout = true;
                    selectedChoices.put(Integer.valueOf(relatedId), relatedChoice);
                    resolvedConflictActions.clear();
                    selectionChanged = true;
                    continue;
                }
                throw new IllegalStateException(
                    "Unsupported check-in conflict action: " + action
                );
            }
            if (!selectionChanged) break;
        }
        if (selectedChoices.isEmpty()) {
            NexusDialogs.info(
                "No CAD Documents remain selected after conflict resolution.",
                "Nexus Check In"
            );
            return;
        }

        List<Object> pendingCommits = MiniJson.array(plan.get("pending_commits"));
        Object returnedReview = plan.get("review_rework");
        String returnedCommitId = returnedReview instanceof Map
            ? MiniJson.text(MiniJson.object(returnedReview), "commit_id") : "";
        String targetCommitId = "";
        if (returnedCommitId.length() == 0 && !pendingCommits.isEmpty()) {
            Object[] pendingOptions = new Object[pendingCommits.size() + 1];
            pendingOptions[0] = "Create a new pending commit";
            for (int index = 0; index < pendingCommits.size(); index++) {
                Map<String, Object> pending = MiniJson.object(pendingCommits.get(index));
                pendingOptions[index + 1] = "Add to: "
                    + MiniJson.text(pending, "title")
                    + " [" + MiniJson.text(pending, "commit_id") + "]";
            }
            Object selectedPending = NexusDialogs.choose(
                "You already have a Pending commit. Add these models to it or create a new commit:",
                "Nexus Pending Commit",
                pendingOptions,
                pendingOptions[1]
            );
            if (selectedPending == null) return;
            for (int index = 1; index < pendingOptions.length; index++) {
                if (pendingOptions[index].equals(selectedPending)) {
                    targetCommitId = MiniJson.text(
                        MiniJson.object(pendingCommits.get(index - 1)), "commit_id"
                    );
                    break;
                }
            }
        }

        List<String> masterWarnings = new ArrayList<String>();
        if (structureWarnings != null) masterWarnings.addAll(structureWarnings);
        List<Integer> checkoutItemIds = masterMode ? new ArrayList<Integer>() : null;
        List<Object> missingItems = MiniJson.array(plan.get("missing_item_checkouts"));
        if (masterMode && !missingItems.isEmpty()) {
            String username = MiniJson.text(MiniJson.object(context.get("user")), "username");
            masterWarnings.add(describeMissingItemCheckouts(missingItems, username, checkoutItemIds));
        }
        Map<Integer, List<String>> acceptedWarningsByCad = new LinkedHashMap<Integer, List<String>>();
        for (Object value : MiniJson.array(plan.get("master_warnings"))) {
            Map<String, Object> warning = MiniJson.object(value);
            Integer cadId = Integer.valueOf(MiniJson.integer(warning, "cad_document_id"));
            if (!selectedChoices.containsKey(cadId)) continue;
            if (!Boolean.FALSE.equals(warning.get("show_warning"))) {
                masterWarnings.add(MiniJson.text(warning, "file_name") + ": " + MiniJson.text(warning, "description"));
            }
            List<String> accepted = acceptedWarningsByCad.get(cadId);
            if (accepted == null) {
                accepted = new ArrayList<String>();
                acceptedWarningsByCad.put(cadId, accepted);
            }
            accepted.add(MiniJson.text(warning, "id"));
        }
        Map<Integer, List<String>> dependencyWarningsByCad = new LinkedHashMap<Integer, List<String>>();
        for (Object value : MiniJson.array(plan.get("dependency_warnings"))) {
            Map<String, Object> warning = MiniJson.object(value);
            Integer cadId = Integer.valueOf(MiniJson.integer(warning, "cad_document_id"));
            if (!selectedChoices.containsKey(cadId)) continue;
            if (!Boolean.FALSE.equals(warning.get("show_warning"))) {
                masterWarnings.add(MiniJson.text(warning, "file_name") + ": " + MiniJson.text(warning, "description"));
            }
            List<String> accepted = dependencyWarningsByCad.get(cadId);
            if (accepted == null) {
                accepted = new ArrayList<String>();
                dependencyWarningsByCad.put(cadId, accepted);
            }
            accepted.add(MiniJson.text(warning, "id"));
        }
        List<Object> reviewedDependencies = new ArrayList<Object>();
        boolean stageStructure = true;
        Map<String, Object> reviewSnapshot = filterCreoStructure(
            creoMetadata, selectedNewCandidates, selectedChoices
        );
        Map<String, Object> reviewStructure = MiniJson.object(reviewSnapshot.get("structure"));
        if (!MiniJson.array(reviewStructure.get("members")).isEmpty()
            || !MiniJson.array(reviewStructure.get("drawings")).isEmpty()
            || !MiniJson.array(reviewStructure.get("complete_assemblies")).isEmpty()) {
            try {
                Map<String, Object> review = api.reviewCadStructure(
                    new ArrayList<Integer>(selectedChoices.keySet()), reviewStructure
                );
                reviewedDependencies = MiniJson.array(review.get("dependencies"));
                if (!confirmStructureReview(review)) return;
            } catch (NexusApiException error) {
                if (!"cad_structure_conflict".equals(error.getCode())) throw error;
                stageStructure = false;
                masterWarnings.add("CAD relationships could not be reviewed: " + error.getMessage()
                    + "\nProceeding stages the CAD files and keeps the current Nexus relationships.");
            }
        }

        List<CheckinChoice> stagingChoices = new ArrayList<CheckinChoice>();
        for (CheckinChoice choice : selectedChoices.values()) {
            if (!isDrawingChoice(choice)) stagingChoices.add(choice);
        }
        for (CheckinChoice choice : selectedChoices.values()) {
            if (isDrawingChoice(choice)) stagingChoices.add(choice);
        }
        List<Integer> checkinBatch = new ArrayList<Integer>(selectedChoices.keySet());
        Map<Integer, Model> outputModels = new LinkedHashMap<Integer, Model>();
        for (CheckinChoice choice : stagingChoices) {
            Integer cadId = Integer.valueOf(MiniJson.integer(choice.status, "id"));
            try {
                Model model = choice.loaded == null ? loadCheckinOutputModel(MiniJson.text(choice.localFile, "path")) : choice.loaded.model;
                outputModels.put(cadId, model);
            } catch (Exception error) {
                if (!dependencyWarningsByCad.containsKey(cadId)) throw error;
                masterWarnings.add(choice.fileName() + ": Creo could not load the file for export. The saved CAD can still be staged. " + error);
            }
        }
        if (!masterWarnings.isEmpty() && !NexusDialogs.confirmCheckinWarnings(
            "Review the warnings for the selected CAD. Proceeding stages the files for normal approval.",
            masterWarnings, masterMode)) return;
        if (masterMode && !activeMasterMode(api.getContext())) return;
        for (Model model : outputModels.values()) {
            if (model.GetIsModified()) saveCheckinModel(model, new File(MiniJson.text(workspace, "path")), false);
        }
        List<Map<String, Object>> generatedOutputs = confirmCheckinOutputs(outputModels, masterMode,
            !dependencyWarningsByCad.isEmpty() || !structureWarnings.isEmpty() || !stageStructure);
        if (generatedOutputs == null) return;
        if (masterMode && !activeMasterMode(api.getContext())) return;
        List<String> formatWarnings = new ArrayList<String>();
        Map<String, Object> drawingFormats = collectDrawingFormats(outputModels, formatWarnings);
        List<String> staged = new ArrayList<String>();
        List<Integer> stagedCadIds = new ArrayList<Integer>();
        Map<Integer, CheckinChoice> stagedChoices = new LinkedHashMap<Integer, CheckinChoice>();
        for (CheckinChoice choice : stagingChoices) {
            if (!MiniJson.bool(choice.status, "can_checkin")) {
                String reason = MiniJson.text(choice.status, "read_only_reason");
                throw new IllegalStateException(
                    choice.fileName() + " cannot be checked in."
                        + (reason.length() == 0 ? "" : "\n" + reason)
                );
            }
            int cadId = MiniJson.integer(choice.status, "id");
            String duplicateAction = duplicateActions.containsKey(Integer.valueOf(cadId))
                ? duplicateActions.get(Integer.valueOf(cadId))
                : "error";
            List<Map<String, Object>> cadOutputs = new ArrayList<Map<String, Object>>();
            for (Map<String, Object> output : generatedOutputs) {
                if (MiniJson.integer(output, "cad_document_id") == cadId) cadOutputs.add(output);
            }
            Map<String, Object> result = api.checkinWithOutputs(
                cadId,
                MiniJson.text(choice.status, "checkout_workspace_id"),
                "",
                note,
                targetCommitId,
                duplicateAction,
                checkinBatch,
                cadOutputs,
                acceptedWarningsByCad.get(Integer.valueOf(cadId)),
                checkoutItemIds,
                drawingFormats,
                dependencyWarningsByCad.get(Integer.valueOf(cadId))
            );
            addFormatWarnings(result, formatWarnings);
            Map<String, Object> pending = MiniJson.object(result.get("pending_commit"));
            if (targetCommitId.length() == 0) {
                targetCommitId = MiniJson.text(pending, "commit_id");
            }
            boolean wasSkipped = false;
            for (Object skippedFile : MiniJson.array(pending.get("skipped_files"))) {
                if (choice.fileName().equalsIgnoreCase(String.valueOf(skippedFile))) {
                    wasSkipped = true;
                    break;
                }
            }
            if (wasSkipped) {
                if (!skipped.contains(choice.fileName())) skipped.add(choice.fileName());
            } else {
                staged.add(choice.fileName());
                stagedCadIds.add(Integer.valueOf(cadId));
                stagedChoices.put(Integer.valueOf(cadId), choice);
            }
        }
        String skippedText = skipped.isEmpty()
            ? ""
            : "\n\nSkipped:\n" + joinList(skipped, "\n");
        if (staged.isEmpty()) {
            NexusDialogs.info(
                "No CAD files were staged." + skippedText,
                "Nexus Check In"
            );
            return;
        }
        String structureNotice = "";
        if (stageStructure && targetCommitId.length() > 0 && creoMetadata != null) {
            Map<String, Object> stagedStructure = filterCreoStructure(
                creoMetadata, selectedNewCandidates, stagedChoices
            );
            Map<String, Object> structure = MiniJson.object(stagedStructure.get("structure"));
            structure.put("dependency_baselines", reviewedDependencies);
            if (!MiniJson.array(structure.get("members")).isEmpty()
                || !MiniJson.array(structure.get("drawings")).isEmpty()
                || !MiniJson.array(structure.get("complete_assemblies")).isEmpty()) {
                Map<String, Object> structureResult = api.stageCadStructure(
                    targetCommitId, stagedCadIds, structure
                );
                if (MiniJson.bool(structureResult, "staged")) {
                    structureNotice = "\nCreo assembly and drawing relationships are attached to this Pending commit and will be applied after approval.";
                }
            }
        }
        NexusDialogs.info(
            "CAD files staged in Pending commit " + targetCommitId + ":\n"
                + joinList(staged, "\n") + skippedText
                + (returnedCommitId.length() == 0 ? "" : "\n\nThis correction is linked to the returned review for " + returnedCommitId + ".")
                + "\n\nThe CAD and associated Item checkouts remain active until approval and merge."
                + structureNotice + formatWarningText(formatWarnings),
            "Nexus Check In"
        );
    }

    private static boolean isDrawingChoice(CheckinChoice choice) {
        String category = MiniJson.text(choice.status, "category");
        return "DRAWING".equalsIgnoreCase(category)
            || choice.fileName().toLowerCase().endsWith(".drw");
    }

    private static void delegatedCheckin(boolean masterMode) throws Exception {
        List<Object> users = api.delegatedDesigners();
        if (users.isEmpty()) {
            NexusDialogs.info("No designers have commit permission in this project.", "Nexus Check In");
            return;
        }
        Object[] names = new Object[users.size()];
        for (int index = 0; index < users.size(); index++) {
            names[index] = MiniJson.text(MiniJson.object(users.get(index)), "username");
        }
        Object designer = NexusDialogs.choose("Check out and commit on behalf of:",
            "Nexus Check In", names, names[0]);
        if (designer == null) return;
        Map<String, LoadedModelInfo> loaded = loadedCreoModels();
        Models sessionModels = session.ListModels();
        if (sessionModels != null) {
            for (int index = 0; index < sessionModels.getarraysize(); index++) {
                addLoadedModel(loaded, sessionModels.get(index), "loaded session");
            }
        }
        Map<String, LoadedModelInfo> submissionModels = new LinkedHashMap<String, LoadedModelInfo>();
        for (LoadedModelInfo info : loaded.values()) {
            if (isPendingReviewModel(info.model)) continue;
            Model generic = delegatedGenericModel(info.model);
            if (isPendingReviewModel(generic)) continue;
            String name = delegatedModelFileName(generic).toLowerCase(java.util.Locale.ROOT);
            String instance = logicalCreoFileName(info.model.GetFileName());
            String context = name.equalsIgnoreCase(instance) ? info.source
                : info.source + " | Generic for " + instance;
            if (!submissionModels.containsKey(name)) {
                submissionModels.put(name, new LoadedModelInfo(generic, context));
            }
        }
        loaded = submissionModels;
        List<LoadedModelInfo> rows = new ArrayList<LoadedModelInfo>();
        List<Object> labels = new ArrayList<Object>();
        List<String> availablePaths = new ArrayList<String>();
        Map<String, Object> dependencies = new LinkedHashMap<String, Object>();
        int designerId = 0;
        for (Object raw : users) {
            Map<String, Object> user = MiniJson.object(raw);
            if (String.valueOf(designer).equals(MiniJson.text(user, "username"))) designerId = MiniJson.integer(user, "id");
        }
        for (LoadedModelInfo info : loaded.values()) {
            String name = delegatedModelFileName(info.model).toLowerCase(java.util.Locale.ROOT);
            if (!isNewModelFile(name)) continue;
            File source = delegatedModelSource(info.model);
            Map<String, Object> status = api.resolveCad(name);
            String lifecycle = MiniJson.text(status, "lifecycle_state");
            int owner = MiniJson.integer(status, "checked_out_by");
            boolean eligible = source != null && MiniJson.bool(status, "managed")
                && (owner == 0 || owner == designerId)
                && !"RELEASED".equalsIgnoreCase(lifecycle) && !"OBSOLETE".equalsIgnoreCase(lifecycle);
            String description = source == null ? "Save this model to disk before check-in."
                : !MiniJson.bool(status, "managed") ? "No managed CAD identity in the active project."
                : owner != 0 && owner != designerId ? "Checked out by another designer."
                : !eligible ? "Revise or resolve the lifecycle before check-in."
                : "Save and submit as " + designer + "; CAD marked Skip will not be included.";
            String revision = MiniJson.text(status, "revision");
            labels.add(new NexusDialogs.ChecklistItem(name + "    Rev " + revision + "." + MiniJson.integer(status, "iteration"),
                description, !eligible ? NexusDialogs.ChecklistItem.BLOCKED
                    : info.modified() ? NexusDialogs.ChecklistItem.MODIFIED : NexusDialogs.ChecklistItem.READY,
                eligible, description, info.source + " | " + (source == null ? "No saved file" : source.getPath())));
            rows.add(info);
            if (source != null) availablePaths.add(source.getPath());
            dependencies.put(name, delegatedModelDependencies(info.model));
        }
        if (rows.isEmpty()) {
            NexusDialogs.info("Open Creo models or drawings before checking in session files.", "Nexus Check In");
            return;
        }
        boolean[] defaults = new boolean[rows.size()];
        NexusDialogs.ChecklistResult selection = NexusDialogs.checklist(
            "Session files    Designer: " + designer + "    Select files to check in. Skip excludes a file even when it is a dependency.",
            masterMode ? "Nexus Check In - Master Mode" : "Nexus Check In",
            labels.toArray(), defaults, "Check-in comment:");
        if (selection == null || selection.selectedIndexes.length == 0 || selection.note.trim().length() == 0) return;
        List<String> paths = new ArrayList<String>();
        Set<Integer> selectedRows = new LinkedHashSet<Integer>();
        for (int index : selection.selectedIndexes) {
            selectedRows.add(Integer.valueOf(index));
            paths.add(delegatedModelSource(rows.get(index).model).getPath());
        }
        Set<String> skippedNames = new LinkedHashSet<String>();
        for (int index = 0; index < rows.size(); index++) {
            if (!selectedRows.contains(Integer.valueOf(index))) skippedNames.add(delegatedModelFileName(rows.get(index).model));
        }
        Set<String> explicitSkippedNames = new LinkedHashSet<String>();
        for (Integer index : selection.skippedIndexes) {
            explicitSkippedNames.add(delegatedModelFileName(rows.get(index.intValue()).model).toLowerCase(java.util.Locale.ROOT));
        }
        Map<String, Object> body = new LinkedHashMap<String, Object>();
        body.put("designer", String.valueOf(designer));
        body.put("note", selection.note.trim());
        body.put("paths", paths);
        body.put("available_paths", availablePaths);
        body.put("dependencies", dependencies);
        body.put("master_mode", Boolean.valueOf(masterMode));
        body.put("review_dependency_warnings", Boolean.TRUE);
        body.put("explicit_skipped_file_names", new ArrayList<String>(explicitSkippedNames));
        Set<String> localWarnings = new LinkedHashSet<String>();
        Map<String, Object> plan = planDelegatedCheckin(body, paths, dependencies, skippedNames,
            explicitSkippedNames, masterMode, localWarnings);
        if (masterMode) {
            Map<String, Object> replacements = new LinkedHashMap<String, Object>();
            while (!MiniJson.array(plan.get("pending_duplicates")).isEmpty()) {
                for (Object raw : MiniJson.array(plan.get("pending_duplicates"))) {
                    Map<String, Object> duplicate = MiniJson.object(raw);
                    String name = MiniJson.text(duplicate, "file_name").toLowerCase(java.util.Locale.ROOT);
                    String reason = MiniJson.text(duplicate, "reason");
                    Object[] actions = reason.isEmpty()
                        ? new String[] {"Ignore", "Replace", "Cancel"}
                        : new String[] {"Ignore", "Cancel"};
                    Object choice = NexusDialogs.choose(name + " already has a pending copy."
                        + (reason.isEmpty() ? "" : "\n\n" + reason),
                        "Pending CAD Copy", actions, "Ignore");
                    if ("Replace".equals(choice)) {
                        replacements.put(name, duplicate.get("row_ids"));
                    } else if ("Ignore".equals(choice)) {
                        skippedNames.add(name);
                        explicitSkippedNames.add(name);
                        replacements.remove(name);
                    } else return;
                }
                List<String> remaining = new ArrayList<String>();
                for (String path : paths) {
                    String name = logicalCreoFileName(path).toLowerCase(java.util.Locale.ROOT);
                    if (!explicitSkippedNames.contains(name)) remaining.add(path);
                }
                paths = remaining;
                if (paths.isEmpty()) {
                    NexusDialogs.info("All selected CAD files were ignored.", "Nexus Check In");
                    return;
                }
                body.put("paths", paths);
                body.put("pending_replacements", replacements);
                body.put("explicit_skipped_file_names", new ArrayList<String>(explicitSkippedNames));
                localWarnings.clear();
                plan = planDelegatedCheckin(body, paths, dependencies, skippedNames,
                    explicitSkippedNames, true, localWarnings);
            }
        }
        List<String> masterWarnings = new ArrayList<String>();
        List<Object> acceptedWarnings = MiniJson.array(plan.get("master_warnings"));
        List<Object> acceptedDependencyWarnings = MiniJson.array(plan.get("dependency_warnings"));
        for (Object warning : acceptedDependencyWarnings) masterWarnings.add(String.valueOf(warning));
        for (Object warning : acceptedWarnings) masterWarnings.add(String.valueOf(warning));
        if (masterMode && !MiniJson.bool(plan, "master_mode_active") && acceptedWarnings.isEmpty()) {
            masterWarnings.addAll(localWarnings);
        }
        List<Object> missingItems = MiniJson.array(plan.get("missing_item_checkouts"));
        if (!missingItems.isEmpty()) {
            List<Integer> itemIds = new ArrayList<Integer>();
            String message = describeMissingItemCheckouts(missingItems, String.valueOf(designer), itemIds);
            if (masterMode) masterWarnings.add(message);
            else if (!NexusDialogs.confirm(message, "Check Out Items Now", JOptionPane.QUESTION_MESSAGE)) return;
            body.put("checkout_item_ids", itemIds);
        }
        body.put("expected_cad_document_ids", plan.get("cad_document_ids"));
        StringBuilder summary = new StringBuilder("Designer: " + designer + "\n\nFiles to save and submit:\n");
        for (Object raw : MiniJson.array(plan.get("paths"))) {
            String path = String.valueOf(raw);
            summary.append(paths.contains(path) ? "Selected: " : "Required dependency: ").append(path).append("\n");
        }
        summary.append("\nNexus will acquire missing CAD and Item checkouts, save modified session models, and stage one Pending commit.");
        summary.append("\nIf saving or staging fails, acquired checkouts remain available for correction and retry.");
        if (!masterWarnings.isEmpty()) {
            if (!NexusDialogs.confirmCheckinWarnings(summary.toString(), masterWarnings, masterMode)) return;
        } else if (!NexusDialogs.confirmScrollable(summary.toString(), "Review Required Dependencies", JOptionPane.QUESTION_MESSAGE)) return;
        body.put("accepted_master_warnings", acceptedWarnings);
        body.put("accepted_dependency_warnings", acceptedDependencyWarnings);
        if (masterMode && !activeMasterMode(api.getContext())) return;
        Map<String, Object> checkedOut = api.delegatedSessionCheckin("checkout", body);
        List<String> finalPaths = new ArrayList<String>();
        List<Object> savingOrder = new ArrayList<Object>();
        for (Object raw : MiniJson.array(checkedOut.get("paths"))) {
            if (!logicalCreoFileName(new File(String.valueOf(raw)).getName()).toLowerCase(java.util.Locale.ROOT).endsWith(".drw")) savingOrder.add(raw);
        }
        for (Object raw : MiniJson.array(checkedOut.get("paths"))) {
            if (logicalCreoFileName(new File(String.valueOf(raw)).getName()).toLowerCase(java.util.Locale.ROOT).endsWith(".drw")) savingOrder.add(raw);
        }
        for (Object raw : savingOrder) {
            File file = NexusCreoPaths.canonicalFile(String.valueOf(raw));
            String name = logicalCreoFileName(file.getName()).toLowerCase(java.util.Locale.ROOT);
            LoadedModelInfo info = loaded.get(name);
            if (info != null && info.modified()) {
                delegatedSavingModel.set(info.model);
                try {
                    saveCheckinModel(info.model, file.getParentFile(), true);
                } finally {
                    delegatedSavingModel.remove();
                }
                file = latestCheckinSource(file.getParentFile(), name);
                if (file == null) throw new IllegalStateException("Creo did not save " + name);
            }
            finalPaths.add(file.getPath());
            if (info != null) dependencies.put(name, delegatedModelDependencies(info.model));
        }
        // Saved Creo models may have advanced their numeric file suffix.
        body.put("paths", finalPaths);
        body.put("available_paths", finalPaths);
        Map<String, Object> refreshed = planDelegatedCheckin(body, finalPaths, dependencies, skippedNames,
            explicitSkippedNames, masterMode, localWarnings);
        if (!MiniJson.array(refreshed.get("pending_duplicates")).isEmpty()) {
            throw new IllegalStateException("A pending copy changed while Creo was saving. Reopen Check In to review it.");
        }
        List<Object> currentWarnings = MiniJson.array(refreshed.get("master_warnings"));
        List<Object> currentDependencyWarnings = MiniJson.array(refreshed.get("dependency_warnings"));
        Set<String> newWarnings = new LinkedHashSet<String>();
        for (Object warning : currentWarnings) newWarnings.add(String.valueOf(warning));
        for (Object warning : currentDependencyWarnings) newWarnings.add(String.valueOf(warning));
        if (masterMode && !MiniJson.bool(refreshed, "master_mode_active") && currentWarnings.isEmpty()) {
            newWarnings.addAll(localWarnings);
        }
        newWarnings.removeAll(masterWarnings);
        if (!newWarnings.isEmpty() && !NexusDialogs.confirmCheckinWarnings(
            "Creo reported these additional warnings after saving. Proceed with the reviewed CAD files?",
            new ArrayList<String>(newWarnings), masterMode)) return;
        body.put("accepted_master_warnings", currentWarnings);
        body.put("accepted_dependency_warnings", currentDependencyWarnings);
        Map<Integer, Model> outputModels = new LinkedHashMap<Integer, Model>();
        for (String path : finalPaths) {
            String name = logicalCreoFileName(new File(path).getName()).toLowerCase(java.util.Locale.ROOT);
            LoadedModelInfo info = loaded.get(name);
            Model model = info == null ? loadCheckinOutputModel(path) : info.model;
            outputModels.put(Integer.valueOf(MiniJson.integer(api.resolveCad(name), "id")), model);
        }
        List<Map<String, Object>> outputs = confirmCheckinOutputs(outputModels, masterMode,
            !currentDependencyWarnings.isEmpty()
                || !MiniJson.array(refreshed.get("drawings_with_omitted_models")).isEmpty());
        if (outputs == null) return;
        if (masterMode && !activeMasterMode(api.getContext())) return;
        body.put("generated_outputs", outputs);
        List<String> formatWarnings = new ArrayList<String>();
        body.put("drawing_formats", collectDrawingFormats(outputModels, formatWarnings));
        Map<String, Object> result = api.delegatedSessionCheckin("", body);
        addFormatWarnings(result, formatWarnings);
        NexusDialogs.info("Files staged as " + designer + " in Pending commit "
            + MiniJson.text(MiniJson.object(result.get("pending_commit")), "commit_id")
            + ". Approval and merge are still required." + formatWarningText(formatWarnings), "Nexus Check In");
    }

    private static Map<String, Object> planDelegatedCheckin(Map<String, Object> body, List<String> paths,
        Map<String, Object> dependencies, Set<String> skipped, Set<String> explicitSkips,
        boolean masterMode, Set<String> warnings) throws Exception {
        Set<String> selectedNames = new LinkedHashSet<String>();
        for (String path : paths) selectedNames.add(logicalCreoFileName(path).toLowerCase(java.util.Locale.ROOT));
        Set<String> drawingModels = new LinkedHashSet<String>();
        boolean hasDrawings = false;
        if (masterMode) {
            // Send explicit exclusions too, so a bridge from an older Nexus build
            // can leave out unselected components even if it ignores master_mode.
            for (String name : selectedNames) {
                if (name.endsWith(".drw")) {
                    hasDrawings = true;
                    for (Object reference : MiniJson.array(dependencies.get(name))) drawingModels.add(String.valueOf(reference));
                }
            }
            for (String name : selectedNames) {
                if (!name.endsWith(".asm")) continue;
                for (Object reference : MiniJson.array(dependencies.get(name))) {
                    String child = String.valueOf(reference);
                    if (!selectedNames.contains(child) && !drawingModels.contains(child)) {
                        skipped.add(child);
                        if (!explicitSkips.contains(child)) {
                            warnings.add(name + ": " + child + " is outside the check-in selection and will be excluded.");
                        }
                    }
                }
            }
        }
        Pattern missingComponent = Pattern.compile(
            "^Load or save required dependency (.+) for (.+\\.asm) in the Creo session\\.$",
            Pattern.CASE_INSENSITIVE
        );
        while (true) {
            body.put("skipped_file_names", new ArrayList<String>(skipped));
            try {
                Map<String, Object> plan = api.delegatedSessionCheckin("plan", body);
                if (!masterMode || hasDrawings || MiniJson.bool(plan, "master_mode_active")) return plan;
                boolean retry = false;
                for (Object candidate : MiniJson.array(plan.get("paths"))) {
                    String name = logicalCreoFileName(String.valueOf(candidate)).toLowerCase(java.util.Locale.ROOT);
                    if (selectedNames.contains(name)) continue;
                    if (skipped.size() >= 500 || !skipped.add(name)) {
                        throw new IllegalStateException("The Nexus bridge added unselected CAD " + name + " to the check-in.");
                    }
                    warnings.add(name + " is outside the check-in selection and will be excluded.");
                    retry = true;
                }
                if (!retry) return plan;
            } catch (NexusApiException error) {
                if (!masterMode || !"dependency_source_required".equals(error.getCode())) throw error;
                Matcher missing = missingComponent.matcher(error.getMessage());
                if (!missing.matches()) throw error;
                String child = logicalCreoFileName(missing.group(1)).toLowerCase(java.util.Locale.ROOT);
                if (!isNewModelFile(child) || selectedNames.contains(child) || drawingModels.contains(child)
                    || skipped.size() >= 500 || !skipped.add(child)) throw error;
                warnings.add(missing.group(2) + ": " + child + " is missing from the Creo session and will be excluded.");
            }
        }
    }

    private static Map<String, Object> collectDrawingFormats(Map<Integer, Model> models, List<String> warnings) {
        Map<String, Object> formats = new LinkedHashMap<String, Object>();
        for (Model model : models.values()) {
            if (!(model instanceof Model2D)) continue;
            String name = logicalCreoFileName(safeFileName(model)).toLowerCase(java.util.Locale.ROOT);
            try {
                formats.put(name, NexusDrawingFormats.references(session, (Model2D) model));
            } catch (Exception error) {
                warnings.add(name + ": " + error.toString());
            }
        }
        return formats;
    }

    private static void addFormatWarnings(Map<String, Object> result, List<String> warnings) {
        for (Object warning : MiniJson.array(result.get("format_warnings"))) warnings.add(String.valueOf(warning));
    }

    private static String formatWarningText(List<String> warnings) {
        return warnings.isEmpty() ? "" : "\n\nDrawing formats could not be recorded:\n" + joinList(warnings, "\n");
    }

    private static String describeMissingItemCheckouts(List<Object> missingItems, String designer, List<Integer> itemIds) {
        StringBuilder message = new StringBuilder("Proceeding checks out these Items as " + designer + ":\n");
        for (Object raw : missingItems) {
            Map<String, Object> item = MiniJson.object(raw);
            itemIds.add(Integer.valueOf(MiniJson.integer(item, "item_id")));
            String itemName = MiniJson.text(item, "item_name");
            message.append(itemName.length() == 0 ? "Unnamed Item" : itemName)
                .append(" - ").append(MiniJson.array(item.get("cad_file_names"))).append("\n");
        }
        return message.toString();
    }

    private static Model loadCheckinOutputModel(String sourcePath) throws Exception {
        if (sourcePath == null || sourcePath.length() == 0) throw new IllegalStateException("No saved CAD source is available for output export.");
        File source = NexusCreoPaths.canonicalFile(sourcePath);
        ModelDescriptor descriptor = pfcModel.ModelDescriptor_CreateFromFileName(logicalCreoFileName(source.getName()));
        Model model = session.GetModelFromDescr(descriptor);
        if (model == null) {
            String previous = session.GetCurrentDirectory();
            try {
                NexusCreoPaths.changeDirectory(session, source.getParent());
                model = session.RetrieveModel(descriptor);
            } finally { NexusCreoPaths.changeDirectory(session, previous); }
        }
        if (model == null || !modelIsInsideWorkspace(model, source.getParent())) {
            throw new IllegalStateException("Open the selected CAD source before exporting its outputs: " + sourcePath);
        }
        return model;
    }

    private static List<Map<String, Object>> confirmCheckinOutputs(Map<Integer, Model> models, boolean masterMode,
        boolean dependencyIssues) throws Exception {
        if (models.isEmpty()) return Collections.emptyList();
        Map<String, Object> targets = api.checkinOutputTargets(new ArrayList<Integer>(models.keySet()));
        Set<Integer> attachable = new LinkedHashSet<Integer>();
        for (Object value : MiniJson.array(targets.get("cad_document_ids"))) attachable.add(Integer.valueOf(jsonInteger(value)));
        List<String> unassociated = new ArrayList<String>();
        for (Object value : MiniJson.array(targets.get("unassociated_cad_document_ids"))) {
            Model model = models.get(Integer.valueOf(jsonInteger(value)));
            if (model != null) unassociated.add(logicalModelFileName(model));
        }
        List<String> warnings = masterMode || dependencyIssues ? new ArrayList<String>() : null;
        if (!unassociated.isEmpty()) {
            String message = "These CAD Documents have no associated Item for attaching PDF/STEP outputs:\n\n"
                + joinList(unassociated, "\n");
            if (masterMode) warnings.add(message);
            else NexusDialogs.info(message + "\n\nTheir native CAD files will be checked in.", "Check-in Outputs");
        }
        List<Map<String, Object>> outputs;
        localExportActive = true;
        try {
            outputs = NexusDeliverableExporter.exportForCheckin(session, models, attachable, warnings);
        } catch (Exception error) {
            if (warnings == null) throw error;
            warnings.add("Creo could not prepare PDF/STEP attachments: " + error.toString());
            outputs = new ArrayList<Map<String, Object>>();
        } finally {
            localExportActive = false;
        }
        if (warnings != null && !warnings.isEmpty() && !NexusDialogs.confirmCheckinWarnings(
            "Proceed with native CAD and the attachments that were generated successfully?", warnings, masterMode)) return null;
        return outputs;
    }

    static String checkinOutputIdentity(Model model) throws Exception {
        return delegatedModelFileName(delegatedGenericModel(model));
    }

    private static File delegatedModelSource(Model model) throws Exception {
        String origin = model.GetOrigin();
        if (origin == null || origin.trim().length() == 0) return null;
        if (!new File(origin).isAbsolute()) return null;
        File originFile = NexusCreoPaths.canonicalFile(origin);
        String name = delegatedModelFileName(model);
        if (Files.isRegularFile(originFile.toPath()) && originFile.getName().matches("(?i).*\\.(prt|asm|drw)\\.[0-9]+$")
            && name.equalsIgnoreCase(logicalCreoFileName(originFile.getName()))) return originFile;
        File directory = Files.isDirectory(originFile.toPath()) ? originFile : originFile.getParentFile();
        return latestCheckinSource(directory, name);
    }

    private static File latestCheckinSource(File directory, String name) throws Exception {
        if (directory == null || !Files.isDirectory(directory.toPath())) return null;
        File best = null;
        BigInteger version = BigInteger.valueOf(-1);
        try (DirectoryStream<Path> files = Files.newDirectoryStream(directory.toPath())) {
            for (Path candidate : files) {
                String fileName = candidate.getFileName().toString();
                if (!fileName.matches("(?i).*\\.(prt|asm|drw)\\.[0-9]+$")
                    || !name.equalsIgnoreCase(logicalCreoFileName(fileName)) || !Files.isRegularFile(candidate)) continue;
                BigInteger current = new BigInteger(fileName.substring(fileName.lastIndexOf('.') + 1));
                if (current.compareTo(version) > 0) {
                    version = current;
                    best = candidate.toRealPath().toFile();
                }
            }
        }
        return best;
    }

    private static void saveCheckinModel(Model model, File directory, boolean saveInSourceDirectory) throws Exception {
        boolean shortPath = NexusCreoPaths.needsAlias(directory);
        if (!shortPath && !saveInSourceDirectory) {
            model.Save();
            return;
        }
        String previousDirectory = session.GetCurrentDirectory();
        String previousStoreBack = null;
        Exception failure = null;
        try {
            NexusCreoPaths.changeDirectory(session, directory.getPath());
            if (shortPath && NexusCreoPaths.isLongNativePath(model.GetOrigin())) {
                // Save through the alias to the same source directory, even if Creo remembers a long origin.
                try { previousStoreBack = session.GetConfigOption("override_store_back"); }
                catch (com.ptc.pfc.pfcExceptions.XToolkitNotFound unset) { previousStoreBack = "no"; }
                if (previousStoreBack == null || previousStoreBack.isEmpty()) previousStoreBack = "no";
                session.SetConfigOption("override_store_back", "yes");
            }
            model.Save();
        } catch (Exception error) {
            failure = error;
            throw new IllegalStateException("Creo could not save " + safeFileName(model) + " in " + directory + ": " + error, error);
        } finally {
            try {
                try {
                    if (previousStoreBack != null) session.SetConfigOption("override_store_back", previousStoreBack);
                } finally { NexusCreoPaths.changeDirectory(session, previousDirectory); }
            } catch (Exception restoreError) {
                if (failure != null) failure.addSuppressed(restoreError);
                else throw restoreError;
            }
        }
    }

    private static List<String> delegatedModelDependencies(Model model) throws Exception {
        Set<String> names = new LinkedHashSet<String>();
        Dependencies dependencies = model.ListDependencies();
        if (dependencies != null) for (int index = 0; index < dependencies.getarraysize(); index++) {
            Dependency dependency = dependencies.get(index);
            if (dependency == null || dependency.GetDepModel() == null) continue;
            ModelDescriptor descriptor = dependency.GetDepModel();
            Model child = null;
            try { child = session.GetModelFromDescr(descriptor); }
            catch (com.ptc.pfc.pfcExceptions.XToolkitNotFound unloaded) { }
            String name = (child == null
                ? delegatedDescriptorFileName(descriptor)
                : delegatedModelFileName(delegatedGenericModel(child))).toLowerCase(java.util.Locale.ROOT);
            if (isNewModelFile(name)) names.add(name);
        }
        if (model instanceof Model2D) {
            Models references = ((Model2D) model).ListModels();
            if (references != null) for (int index = 0; index < references.getarraysize(); index++) {
                String name = delegatedModelFileName(delegatedGenericModel(references.get(index))).toLowerCase(java.util.Locale.ROOT);
                if (isNewModelFile(name)) names.add(name);
            }
        }
        return new ArrayList<String>(names);
    }

    static String delegatedModelFileName(Model model) throws Exception {
        String raw = model.GetFileName();
        String instance = logicalCreoFileName(raw);
        String generic = genericFamilyFileName(model, raw, instance);
        return generic.length() == 0 ? instance : generic;
    }

    private static String delegatedDescriptorFileName(ModelDescriptor descriptor) throws Exception {
        String raw = descriptor.GetFileName();
        String instance = logicalCreoFileName(raw);
        String generic = descriptor.GetGenericName();
        if (generic == null || generic.trim().length() == 0) {
            int start = raw == null ? -1 : raw.lastIndexOf('<');
            int end = raw == null ? -1 : raw.lastIndexOf('>');
            generic = start >= 0 && end > start ? raw.substring(start + 1, end) : "";
        }
        if (generic.trim().length() == 0) return instance;
        String extension = instance.replaceFirst("(?i)^.*(\\.(?:prt|asm|drw))$", "$1");
        if (extension.equals(instance)) return instance;
        return logicalCreoFileName(generic.toLowerCase(java.util.Locale.ROOT).endsWith(extension.toLowerCase(java.util.Locale.ROOT))
            ? generic : generic + extension);
    }

    private static Model delegatedGenericModel(Model model) throws Exception {
        Model current = model;
        Set<String> visited = new LinkedHashSet<String>();
        while (current instanceof Solid) {
            String instance = logicalCreoFileName(current.GetFileName());
            if (!visited.add(instance.toLowerCase(java.util.Locale.ROOT))) {
                throw new IllegalStateException("Cyclic Creo family-table parents for " + instance);
            }
            String target = delegatedModelFileName(current);
            if (target.equalsIgnoreCase(instance)) return current;
            Model parent = null;
            try {
                com.ptc.pfc.pfcFamily.FamilyMember familyParent = ((Solid) current).GetParent();
                if (familyParent instanceof Model) parent = (Model) familyParent;
            } catch (jxthrowable ignored) {
                // Some maintenance releases expose only the generic descriptor.
            }
            if (parent == null) {
                ModelDescriptor descriptor = ((Solid) current).GetTopGenericInfo();
                if (descriptor != null) parent = session.GetModelFromDescr(descriptor);
            }
            if (parent == null) {
                throw new IllegalStateException("Creo did not expose the generic model " + target
                    + " for family instance " + instance + ". Load the generic model and retry.");
            }
            current = parent;
        }
        return current;
    }

    private static List<CheckinChoice> checkinChoices(Map<String, Object> workspace)
        throws Exception {
        List<CheckinChoice> choices = new ArrayList<CheckinChoice>();
        Map<Integer, CheckinChoice> byId = new LinkedHashMap<Integer, CheckinChoice>();
        Map<String, Object> workspaceState = loadWorkspaceState(MiniJson.text(workspace, "id"));
        List<Object> localRows = MiniJson.array(workspaceState.get("local_files"));
        for (Object item : localRows) {
            Map<String, Object> local = MiniJson.object(item);
            int cadId = MiniJson.integer(local, "cad_document_id");
            Map<String, Object> status = MiniJson.object(item);
            if (cadId > 0) {
                try {
                    status = api.cadStatus(cadId);
                } catch (Exception ignored) {
                    status = new LinkedHashMap<String, Object>();
                }
            } else if ("UNMAPPED".equalsIgnoreCase(MiniJson.text(local, "status"))
                && isNewModelFile(MiniJson.text(local, "logical_file_name"))) {
                status = new LinkedHashMap<String, Object>(local);
                status.put("file_name", MiniJson.text(local, "logical_file_name"));
                String extensionName = MiniJson.text(local, "logical_file_name").toLowerCase();
                status.put("category", extensionName.endsWith(".asm") ? "ASSEMBLY"
                    : extensionName.endsWith(".drw") ? "DRAWING" : "COMPONENT");
                status.put("new_candidate", Boolean.TRUE);
            }
            CheckinChoice choice = new CheckinChoice(status);
            choice.localFile = local;
            choices.add(choice);
            if (cadId > 0) {
                byId.put(Integer.valueOf(cadId), choice);
            }
        }

        List<Object> workspaceRows = MiniJson.array(workspaceState.get("cad_documents"));
        for (Object item : workspaceRows) {
            Map<String, Object> status = MiniJson.object(item);
            if (!MiniJson.bool(status, "managed")) continue;
            Integer id = Integer.valueOf(MiniJson.integer(status, "id"));
            CheckinChoice choice = byId.get(id);
            if (choice == null) {
                choice = new CheckinChoice(status);
                choices.add(choice);
                byId.put(id, choice);
            } else {
                choice.status = status;
            }
            choice.workspaceCheckout = true;
        }

        Map<String, LoadedModelInfo> loaded = loadedCreoModels();
        Models sessionModels = session.ListModels();
        for (LoadedModelInfo info : loaded.values()) {
            Map<String, Object> status;
            try {
                status = resolveCadForModel(info.model);
            } catch (Exception ignored) {
                continue;
            }
            if (!MiniJson.bool(status, "managed")) {
                String modelName = "";
                try {
                    modelName = logicalModelFileName(info.model).toLowerCase();
                } catch (Exception ignored) {
                }
                for (CheckinChoice choice : choices) {
                    if (choice.isNewCadCandidate()
                        && choice.fileName().toLowerCase().equals(modelName)
                        && loadedModelMatchesWorkspaceFile(
                            info.model, MiniJson.text(choice.localFile, "path")
                        )) {
                        choice.loaded = info;
                        break;
                    }
                }
                continue;
            }
            Integer id = Integer.valueOf(MiniJson.integer(status, "id"));
            CheckinChoice choice = byId.get(id);
            if (choice == null) {
                choice = new CheckinChoice(status);
                choices.add(choice);
                byId.put(id, choice);
            } else {
                choice.status = status;
            }
            choice.loaded = info;
        }
        if (sessionModels != null) {
            for (CheckinChoice choice : choices) {
                if (!choice.isNewCadCandidate()) continue;
                String wanted = logicalCreoFileName(choice.fileName()).toLowerCase();
                for (int index = 0; index < sessionModels.getarraysize(); index++) {
                    Model model = sessionModels.get(index);
                    if (model != null
                        && wanted.equalsIgnoreCase(logicalModelFileName(model))
                        && loadedModelMatchesWorkspaceFile(
                            model, MiniJson.text(choice.localFile, "path")
                        )) {
                        choice.loaded = new LoadedModelInfo(model, "loaded session");
                        break;
                    }
                }
            }
        }
        return choices;
    }

    private static boolean isNewModelFile(String filename) {
        String value = String.valueOf(filename == null ? "" : filename).toLowerCase();
        return value.endsWith(".prt") || value.matches(".*\\.prt\\.\\d+$")
            || value.endsWith(".asm") || value.matches(".*\\.asm\\.\\d+$")
            || value.endsWith(".drw") || value.matches(".*\\.drw\\.\\d+$");
    }

    private static Map<String, Object> captureCreoStructure(
        List<CheckinChoice> candidates,
        Map<Integer, CheckinChoice> selectedChoices,
        List<String> warnings, Set<String> explicitSkips, Set<String> skippedUnmanaged
    ) throws Exception {
        Set<String> selectedNames = new LinkedHashSet<String>();
        Set<String> newCandidateNames = new LinkedHashSet<String>();
        Map<String, String> selectedPaths = new LinkedHashMap<String, String>();
        for (CheckinChoice choice : candidates) {
            String name = logicalCreoFileName(choice.fileName()).toLowerCase();
            selectedNames.add(name);
            newCandidateNames.add(name);
            selectedPaths.put(name, MiniJson.text(choice.localFile, "path"));
        }
        for (CheckinChoice choice : selectedChoices.values()) {
            String name = logicalCreoFileName(choice.fileName()).toLowerCase();
            selectedNames.add(name);
            selectedPaths.put(name, MiniJson.text(choice.localFile, "path"));
        }
        Models sessionModels = session.ListModels();
        Map<String, Model> modelsByName = new LinkedHashMap<String, Model>();
        if (sessionModels != null) {
            for (int index = 0; index < sessionModels.getarraysize(); index++) {
                Model model = sessionModels.get(index);
                if (model == null) continue;
                String name = logicalModelFileName(model).toLowerCase();
                if (name.length() > 0) modelsByName.put(name, model);
            }
        }
        for (String name : newCandidateNames) {
            Model model = modelsByName.get(name);
            String targetPath = selectedPaths.get(name);

            if (model == null) {
                throw new IllegalStateException(
                    "Model missing from Nexus session lookup: " + name
                    + "\nSession model names: " + modelsByName.keySet()
                );
            }

            if (!loadedModelMatchesWorkspaceFile(model, targetPath)) {
                String origin;
                try {
                    origin = model.GetOrigin();
                } catch (Exception error) {
                    origin = "<unavailable: " + error.toString() + ">";
                }

                throw new IllegalStateException(
                    "Model found, but workspace file matching failed."
                    + "\nModel: " + name
                    + "\nModel origin: " + origin
                    + "\nExpected workspace file: " + targetPath
                );
            }
        }

        List<Object> members = new ArrayList<Object>();
        List<Object> drawings = new ArrayList<Object>();
        List<Object> completeAssemblies = new ArrayList<Object>();
        Set<String> componentChildren = new LinkedHashSet<String>();
        Map<String, Object> drawingModelsByFile = new LinkedHashMap<String, Object>();
        if (sessionModels != null) {
            for (int index = 0; index < sessionModels.getarraysize(); index++) {
                Model model = sessionModels.get(index);
                if (model == null) continue;
                String fileName = logicalModelFileName(model).toLowerCase();
                if (fileName.endsWith(".asm")) {
                    boolean familyTableInstance = isFamilyTableInstance(model);
                    if (familyTableInstance
                        && !hasSeparateFamilyInstanceIdentity(model, fileName)) {
                        if (model instanceof Solid) {
                            Features instanceFeatures = ((Solid) model).ListFeaturesByType(
                                Boolean.FALSE, FeatureType.FEATTYPE_COMPONENT
                            );
                            if (instanceFeatures != null) {
                                for (int featureIndex = 0;
                                     featureIndex < instanceFeatures.getarraysize();
                                     featureIndex++) {
                                    ComponentFeat component = (ComponentFeat)
                                        instanceFeatures.get(featureIndex);
                                    componentChildren.add(logicalCreoFileName(
                                        component.GetModelDescr().GetFileName()
                                    ).toLowerCase());
                                }
                            }
                        }
                        continue;
                    }
                    if (!(model instanceof Solid)) {
                        if (selectedNames.contains(fileName)
                            && selectedPaths.containsKey(fileName)
                            && loadedModelMatchesWorkspaceFile(model, selectedPaths.get(fileName))) {
                            reportStructureWarning(warnings, "Creo did not expose assembly features for " + fileName);
                        }
                        continue;
                    }
                    Features features = ((Solid) model).ListFeaturesByType(
                        Boolean.FALSE, FeatureType.FEATTYPE_COMPONENT
                    );
                    boolean selectedAssembly = selectedNames.contains(fileName);
                    boolean workspaceAssembly = selectedPaths.containsKey(fileName)
                        && loadedModelMatchesWorkspaceFile(model, selectedPaths.get(fileName));
                    boolean workspaceDirectory = modelInSelectedWorkspaceDirectory(model, selectedPaths);
                    if (features == null) {
                        if (selectedAssembly && workspaceAssembly) {
                            reportStructureWarning(warnings, "Creo did not return a complete component list for " + fileName);
                        }
                        continue;
                    }
                    List<Object> assemblyMembers = new ArrayList<Object>();
                    boolean complete = true;
                    for (int featureIndex = 0; featureIndex < features.getarraysize(); featureIndex++) {
                        Feature feature = features.get(featureIndex);
                        ComponentFeat component = (ComponentFeat) feature;
                        ModelDescriptor componentDescriptor = null;
                        try { componentDescriptor = component.GetModelDescr(); }
                        catch (com.ptc.pfc.pfcExceptions.XToolkitNotFound unavailable) { }
                        if (componentDescriptor == null) {
                            if (selectedAssembly && workspaceAssembly) {
                                reportStructureWarning(warnings, "Creo could not identify a component in " + fileName);
                                complete = false;
                            }
                            continue;
                        }
                        String childName = logicalCreoFileName(
                            componentDescriptor.GetFileName()
                        ).toLowerCase();
                        if ((!selectedAssembly || !workspaceAssembly)
                            && (!selectedNames.contains(childName) || !workspaceDirectory)) continue;
                        int featureStatus = feature.GetStatus().getValue();
                        if (featureStatus != FeatureStatus._FEAT_ACTIVE
                            && familyTableInstance
                            && (featureStatus == FeatureStatus._FEAT_FAMILY_TABLE_SUPPRESSED
                                || featureStatus == FeatureStatus._FEAT_SUPPRESSED)) {
                            continue;
                        }
                        if (featureStatus != FeatureStatus._FEAT_ACTIVE) {
                            if (warnings == null || !explicitSkips.contains(childName)) {
                                reportStructureWarning(warnings, "Inactive or suppressed assembly component: " + fileName + " / " + childName);
                            }
                            complete = false;
                            continue;
                        }
                        if (warnings != null && skippedUnmanaged.contains(childName)) {
                            complete = false;
                            continue;
                        }
                        Map<String, Object> edge = new LinkedHashMap<String, Object>();
                        edge.put("parent_file_name", fileName);
                        edge.put("child_file_name", childName);
                        edge.put("feature_id", Integer.valueOf(feature.GetId()));
                        edge.put("status", "ACTIVE");
                        assemblyMembers.add(edge);
                        componentChildren.add(childName);
                    }
                    if (!complete) continue;
                    members.addAll(assemblyMembers);
                    if (selectedAssembly && workspaceAssembly) {
                        completeAssemblies.add(fileName);
                    }
                } else if (fileName.endsWith(".drw") && model instanceof Model2D) {
                    Models references = ((Model2D) model).ListModels();
                    List<Object> names = new ArrayList<Object>();
                    if (references != null) {
                        for (int refIndex = 0; refIndex < references.getarraysize(); refIndex++) {
                            Model reference = references.get(refIndex);
                            String modelName = logicalModelFileName(reference).toLowerCase();
                            if (!modelName.endsWith(".prt") && !modelName.endsWith(".asm")) continue;
                            if (!names.contains(modelName)) names.add(modelName);
                            if (selectedNames.contains(fileName) || selectedNames.contains(modelName)) {
                                Map<String, Object> relation = new LinkedHashMap<String, Object>();
                                relation.put("drawing_file_name", fileName);
                                relation.put("model_file_name", modelName);
                                drawings.add(relation);
                            }
                        }
                    }
                    if (newCandidateNames.contains(fileName)) {
                        drawingModelsByFile.put(fileName, names);
                        if (names.size() != 1) {
                            throw new IllegalStateException(
                                "A new drawing must reference exactly one PRT or ASM model before check-in: "
                                    + fileName
                            );
                        }
                    }
                }
            }
        }
        List<String> unplacedParts = new ArrayList<String>();
        for (String name : newCandidateNames) {
            if (name.endsWith(".prt") && !componentChildren.contains(name)) {
                unplacedParts.add(name);
            }
        }
        if (!unplacedParts.isEmpty() && !NexusDialogs.confirm(
            "Creo found no loaded parent assembly for these new part(s):\n\n"
                + joinList(unplacedParts, "\n")
                + "\n\nThey will be registered as top-level CAD Documents. "
                + "If they belong under an assembly, open that assembly in this session and try again.",
            "Confirm Top-Level CAD Documents", JOptionPane.WARNING_MESSAGE
        )) {
            return null;
        }
        Map<String, Object> structure = new LinkedHashMap<String, Object>();
        structure.put("schema", Integer.valueOf(1));
        structure.put("members", members);
        structure.put("drawings", drawings);
        structure.put("complete_assemblies", completeAssemblies);
        Map<String, Object> result = new LinkedHashMap<String, Object>();
        result.put("structure", structure);
        result.put("drawing_models_by_file", drawingModelsByFile);
        return result;
    }

    private static void reportStructureWarning(List<String> warnings, String message) {
        if (warnings == null) throw new IllegalStateException(message);
        warnings.add(message + "\nProceeding keeps the current Nexus relationships for this assembly.");
    }

    private static boolean confirmStructureReview(Map<String, Object> review) {
        List<String> lines = new ArrayList<String>();
        lines.add("Nexus will use these approved CAD dependencies and relationship changes:");
        List<Object> dependencies = MiniJson.array(review.get("dependencies"));
        if (!dependencies.isEmpty()) {
            lines.add("");
            lines.add("Unchanged dependencies (pinned at approval):");
            for (Object value : dependencies) {
                Map<String, Object> dependency = MiniJson.object(value);
                String hash = MiniJson.text(dependency, "sha256");
                String line = "  " + MiniJson.text(dependency, "file_name") + "  Rev "
                    + MiniJson.text(dependency, "revision") + "."
                    + MiniJson.integer(dependency, "iteration");
                lines.add(line);
                if (hash.length() > 0) lines.add("    SHA-256: " + hash);
            }
        }
        List<Object> changes = MiniJson.array(review.get("changes"));
        lines.add("");
        lines.add("Assembly relationship changes:");
        if (changes.isEmpty()) {
            lines.add("  No assembly link changes");
        } else {
            for (Object value : changes) {
                Map<String, Object> change = MiniJson.object(value);
                lines.add("  " + MiniJson.text(change, "action") + "  "
                    + MiniJson.text(change, "parent_file_name") + " -> "
                    + MiniJson.text(change, "child_file_name") + "  ("
                    + MiniJson.integer(change, "before_quantity") + " to "
                    + MiniJson.integer(change, "after_quantity") + ")");
            }
        }
        List<Object> drawings = MiniJson.array(review.get("drawings"));
        if (!drawings.isEmpty()) {
            lines.add("");
            lines.add("Drawing references:");
            for (Object value : drawings) {
                Map<String, Object> relation = MiniJson.object(value);
                String owner = MiniJson.text(relation, "current_owner_file_name");
                if (owner.length() == 0) owner = "unbound";
                lines.add("  " + MiniJson.text(relation, "drawing_file_name") + " -> "
                    + MiniJson.text(relation, "model_file_name") + "  Rev "
                    + MiniJson.text(relation, "model_revision") + "."
                    + MiniJson.integer(relation, "model_iteration") + "  (current owner: "
                    + owner + ")");
            }
        }
        lines.add("");
        lines.add("CAD relationships will be published only after this Pending commit is approved.");
        return NexusDialogs.confirmScrollable(
            joinList(lines, "\n"), "Review Creo Structure", JOptionPane.QUESTION_MESSAGE
        );
    }

    private static Map<String, Object> filterCreoStructure(
        Map<String, Object> metadata, List<CheckinChoice> candidates,
        Map<Integer, CheckinChoice> selectedChoices
    ) {
        Set<String> candidateNames = new LinkedHashSet<String>();
        Set<String> selectedNames = new LinkedHashSet<String>();
        for (CheckinChoice choice : candidates) {
            String name = logicalCreoFileName(choice.fileName()).toLowerCase();
            candidateNames.add(name);
            if (selectedChoices.containsValue(choice)) selectedNames.add(name);
        }
        for (CheckinChoice choice : selectedChoices.values()) {
            selectedNames.add(logicalCreoFileName(choice.fileName()).toLowerCase());
        }
        Map<String, Object> source = MiniJson.object(metadata.get("structure"));
        Map<String, Object> filtered = new LinkedHashMap<String, Object>();
        filtered.put("schema", Integer.valueOf(1));
        List<Object> members = new ArrayList<Object>();
        for (Object value : MiniJson.array(source.get("members"))) {
            Map<String, Object> edge = MiniJson.object(value);
            String parent = MiniJson.text(edge, "parent_file_name").toLowerCase();
            String child = MiniJson.text(edge, "child_file_name").toLowerCase();
            if ((candidateNames.contains(parent) && !selectedNames.contains(parent))
                || (candidateNames.contains(child) && !selectedNames.contains(child))) continue;
            members.add(edge);
        }
        List<Object> drawings = new ArrayList<Object>();
        for (Object value : MiniJson.array(source.get("drawings"))) {
            Map<String, Object> relation = MiniJson.object(value);
            String drawing = MiniJson.text(relation, "drawing_file_name").toLowerCase();
            String model = MiniJson.text(relation, "model_file_name").toLowerCase();
            if ((candidateNames.contains(drawing) && !selectedNames.contains(drawing))
                || (candidateNames.contains(model) && !selectedNames.contains(model))) continue;
            drawings.add(relation);
        }
        filtered.put("members", members);
        filtered.put("drawings", drawings);
        List<Object> completeAssemblies = new ArrayList<Object>();
        for (Object value : MiniJson.array(source.get("complete_assemblies"))) {
            String name = String.valueOf(value).toLowerCase();
            if (selectedNames.contains(name)) completeAssemblies.add(value);
        }
        filtered.put("complete_assemblies", completeAssemblies);
        Map<String, Object> result = new LinkedHashMap<String, Object>();
        result.put("structure", filtered);
        return result;
    }

    private static boolean loadedModelMatchesWorkspaceFile(
            Model model, String path) {

        if (model == null || path == null
                || path.trim().length() == 0) return false;

        try {
            String originText = model.GetOrigin();
            if (originText == null
                    || originText.trim().length() == 0) return false;

            File origin = NexusCreoPaths.canonicalFile(originText);
            File expected = NexusCreoPaths.canonicalFile(path);

            return origin.equals(expected);
        } catch (Exception error) {
            return false;
        }
    }

    private static boolean modelInSelectedWorkspaceDirectory(
            Model model, Map<String, String> selectedPaths) {

        if (model == null || selectedPaths == null
                || selectedPaths.isEmpty()) return false;

        try {
            String originText = model.GetOrigin();
            if (originText == null
                    || originText.trim().length() == 0) return false;

            File originDirectory =
                NexusCreoPaths.canonicalFile(originText).getParentFile();

            if (originDirectory == null) return false;

            for (String path : selectedPaths.values()) {
                if (path == null || path.trim().length() == 0) continue;

                File expectedDirectory =
                    NexusCreoPaths.canonicalFile(path).getParentFile();

                if (originDirectory.equals(expectedDirectory)) return true;
            }
        } catch (Exception error) {
            return false;
        }

        return false;
    }

    private static Map<String, Object> loadWorkspaceState(String workspaceId)
        throws Exception {
        try {
            return api.listWorkspaceState(workspaceId);
        } catch (NexusApiException error) {
            if ("route_not_found".equals(error.getCode())) {
                throw new IllegalStateException(
                    "The running Nexus bridge does not include workspace status yet.\n\n"
                        + "Close and restart the Nexus desktop app, then reconnect Creo to the project."
                );
            }
            throw error;
        }
    }

    private static Map<String, LoadedModelInfo> loadedCreoModels() {
        Map<String, LoadedModelInfo> loaded = new LinkedHashMap<String, LoadedModelInfo>();
        Model current = currentOrActiveModel();
        if (current == null) {
            return loaded;
        }
        walkLoadedModels(loaded, current, "current", new LinkedHashSet<String>());
        return loaded;
    }

    private static void walkLoadedModels(
        Map<String, LoadedModelInfo> loaded,
        Model model,
        String source,
        Set<String> visiting
    ) {
        if (model == null) return;
        String key = "";
        try { key = logicalModelFileName(model).toLowerCase(); }
        catch (Throwable ignored) { }
        if (key.length() == 0 || !visiting.add(key)) return;
        addLoadedModel(loaded, model, source);
        try {
            Dependencies dependencies = model.ListDependencies();
            if (dependencies != null) {
                for (int index = 0; index < dependencies.getarraysize(); index++) {
                    Dependency dependency = dependencies.get(index);
                    if (dependency == null || dependency.GetDepModel() == null) continue;
                    Model child = session.GetModelFromDescr(dependency.GetDepModel());
                    if (child != null) {
                        walkLoadedModels(loaded, child, "loaded child", visiting);
                    }
                }
            }
        } catch (Throwable ignored) {
        } finally {
            visiting.remove(key);
        }
    }

    private static void addLoadedModel(
        Map<String, LoadedModelInfo> loaded,
        Model model,
        String source
    ) {
        try {
            String key = logicalModelFileName(model).toLowerCase();
            if (key.length() > 0 && !loaded.containsKey(key)) {
                loaded.put(key, new LoadedModelInfo(model, source));
            }
        } catch (Throwable ignored) {
        }
    }

    private static void undoCheckout() throws Exception {
        Model current = requireCurrentModel();
        requireNotPendingReviewModel(current);
        Map<String, Object> status = resolveCadForModel(current);
        requireManaged(status);
        if (!MiniJson.bool(status, "can_modify")) {
            throw new IllegalStateException("The current user does not own this CAD checkout.");
        }
        boolean confirmed = NexusDialogs.confirm(
            "Undo the Nexus checkout? Unsaved in-session changes will be discarded.\n"
                + "Local files will be retained read-only.",
            "Nexus Undo Checkout",
            JOptionPane.WARNING_MESSAGE
        );
        if (!confirmed) return;
        api.undoCheckout(MiniJson.integer(status, "id"), "Undo checkout from Creo");
        try {
            current.EraseWithDependencies();
        } catch (Throwable ignored) {
            try { current.Erase(); } catch (Throwable ignoredAgain) { }
        }
        NexusDialogs.info(
            "Checkout was undone. The retained workspace files are read-only.",
            "Nexus Undo Checkout"
        );
    }

    private static Map<String, Object> resolveCurrentModel() throws Exception {
        installCommandGuards();
        Model model = requireCurrentModel();
        Map<String, Object> status = resolveCadForModel(model);
        requireManaged(status);
        return status;
    }

    private static Model requireCurrentModel() throws Exception {
        Model model = currentOrActiveModel();
        if (model == null) {
            throw new IllegalStateException("Open or retrieve a Creo model first.");
        }
        return model;
    }

    private static Model currentOrActiveModel() {
        try {
            Model current = session.GetCurrentModel();
            if (current != null) return current;
        } catch (Throwable ignored) {
        }
        try {
            return session.GetActiveModel();
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static void eraseForReload(Model model) {
        try {
            model.EraseWithDependencies();
        } catch (Throwable ignored) {
            try { model.Erase(); } catch (Throwable ignoredAgain) { }
        }
    }

    private static void ensureReloadIsSafe(
        Model root,
        Map<String, Object> workspace,
        boolean preserveLocalChanges
    ) throws Exception {
        Set<String> modified = new LinkedHashSet<String>();
        Map<String, Object> workspaceState = null;
        try {
            workspaceState = loadWorkspaceState(MiniJson.text(workspace, "id"));
        } catch (Exception ignored) {
            // Fall back to Creo's in-memory flag if the bridge cannot be queried.
        }
        if (!preserveLocalChanges && modelNeedsReloadProtection(root, workspaceState)) {
            modified.add(root.GetFileName());
        }
        for (LoadedModelInfo loaded : loadedCreoModels().values()) {
            if (loaded.model != root
                && modelNeedsReloadProtection(loaded.model, workspaceState)) {
                modified.add(loaded.model.GetFileName());
            }
        }
        if (!modified.isEmpty()) {
            throw new IllegalStateException(
                "Save or discard these modified models before checkout reloads the assembly:\n"
                    + join(modified, "\n")
            );
        }
    }

    private static boolean modelNeedsReloadProtection(
        Model model,
        Map<String, Object> workspaceState
    ) {
        if (model == null) return false;
        if (workspaceState == null) {
            try { return model.GetIsModified(); }
            catch (Throwable ignored) { return false; }
        }
        String logical = logicalModelFileName(model);
        for (Object raw : MiniJson.array(workspaceState.get("local_files"))) {
            Map<String, Object> file = MiniJson.object(raw);
            String candidate = MiniJson.text(file, "logical_file_name");
            if (logical.equalsIgnoreCase(candidate)) {
                // Creo can report a model dirty after loading dependencies even
                // when the workspace bytes still match the Nexus baseline.
                return MiniJson.bool(file, "modified");
            }
        }
        try { return model.GetIsModified(); }
        catch (Throwable ignored) { return false; }
    }

    private static String safeFileName(Model model) {
        try { return model == null ? "" : model.GetFileName(); }
        catch (Throwable ignored) { return ""; }
    }

    private static int jsonInteger(Object value) {
        if (value instanceof Number) return ((Number) value).intValue();
        String text = value == null ? "" : String.valueOf(value).trim();
        if (text.length() == 0 || "null".equalsIgnoreCase(text)) return 0;
        return Integer.parseInt(text);
    }

    private static String join(Set<String> values, String separator) {
        StringBuilder result = new StringBuilder();
        for (String value : values) {
            if (result.length() > 0) result.append(separator);
            result.append(value);
        }
        return result.toString();
    }

    private static String joinList(List<String> values, String separator) {
        StringBuilder result = new StringBuilder();
        for (String value : values) {
            if (result.length() > 0) result.append(separator);
            result.append(value);
        }
        return result.toString();
    }

    private static void requireManaged(Map<String, Object> status) {
        if (!MiniJson.bool(status, "managed")) {
            throw new IllegalStateException(
                "The current Creo file is not registered as a CAD Document in the active Nexus project."
            );
        }
    }

    private static Model displayManagedResult(Map<String, Object> result) throws Exception {
        Map<String, Object> workspace = MiniJson.object(result.get("workspace"));
        String workspacePath = MiniJson.text(workspace, "path");
        String rootPath = MiniJson.text(result, "root_path");
        if (workspacePath.length() == 0 || rootPath.length() == 0) {
            throw new IllegalStateException("Nexus did not return a managed Creo file path.");
        }
        String previousWorkspaceId = selectedWorkspace == null
            ? ""
            : MiniJson.text(selectedWorkspace, "id");
        selectedWorkspace = workspace;
        if (!previousWorkspaceId.equalsIgnoreCase(MiniJson.text(workspace, "id"))) {
            localDraftModels.clear();
        }
        NexusCreoPaths.changeDirectory(session, workspacePath);
        List<String> formatWarnings = NexusDrawingFormats.prepare(session, result, new File(workspacePath));
        String logicalFileName = logicalCreoFileName(new File(rootPath).getName());
        ModelDescriptor descriptor = pfcModel.ModelDescriptor_CreateFromFileName(
            logicalFileName
        );
        Model model = session.RetrieveModel(descriptor);
        if (model == null) {
            throw new IllegalStateException("Creo could not retrieve " + rootPath + ".");
        }
        // Creo can expose feature and ribbon commands only after the first model
        // is retrieved. Retry registration at that point before the user edits.
        installCommandGuards();
        String origin = model.GetOrigin();
        if (origin != null && new File(origin).isAbsolute()) {
            String expectedRoot = NexusCreoPaths.canonicalFile(workspacePath).getPath();
            String actualOrigin = NexusCreoPaths.canonicalFile(origin).getPath();
            if (!(actualOrigin.equalsIgnoreCase(expectedRoot)
                || actualOrigin.toLowerCase().startsWith(
                    (expectedRoot + File.separator).toLowerCase()
                ))) {
                throw new IllegalStateException(
                    "Creo retained another in-session copy of " + model.GetFileName()
                        + ". Erase that model, then retrieve it again from Nexus."
                );
            }
        }
        Map<String, Object> status = MiniJson.object(result.get("cad"));
        if (MiniJson.bool(status, "local_edit_intent")) {
            markLocalDraft(model);
        } else {
            localDraftModels.remove(localDraftKey(model));
        }
        activateModel(model);
        NexusDrawingFormats.complete(session, api, workspace, result, formatWarnings);
        return model;
    }

    private static boolean modelMatchesWorkspace(
        Model model,
        String workspacePath,
        String logicalFileName
    ) {
        if (model == null || !modelIsInsideWorkspace(model, workspacePath)) {
            return false;
        }
        return logicalModelFileName(model).equalsIgnoreCase(
            logicalCreoFileName(logicalFileName)
        );
    }

    private static boolean modelIsInsideWorkspace(Model model, String workspacePath) {
        if (model == null || workspacePath == null || workspacePath.trim().length() == 0) {
            return false;
        }
        try {
            String origin = model.GetOrigin();
            if (origin == null || origin.trim().length() == 0) return false;
            String root = NexusCreoPaths.canonicalFile(workspacePath).getPath();
            String candidate = NexusCreoPaths.canonicalFile(origin).getPath();
            return candidate.equalsIgnoreCase(root)
                || candidate.toLowerCase().startsWith((root + File.separator).toLowerCase());
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * Loads user-selected Creo drawings sequentially into the active Creo session
     * without creating drawing windows.
     *
     * Only versioned drawing files matching <name>.drw.<integer> are shown.
     * For each logical drawing name, only the numerically highest iteration
     * present directly in the selected directory is offered for selection.
     *
     * The selected iteration is explicitly assigned to ModelDescriptor using
     * SetFileVersion(), rather than relying on Creo to infer the latest version.
     * Models are retrieved but not displayed or erased, so they remain in session
     * memory without consuming additional Creo drawing windows.
     */
    private static void openAllDrawings() throws Exception {
        // 1. Ask the user for the directory to scan.
        JFileChooser directoryChooser = new JFileChooser();
        directoryChooser.setDialogTitle("Select Drawings Directory");
        directoryChooser.setFileSelectionMode(JFileChooser.DIRECTORIES_ONLY);
        directoryChooser.setAcceptAllFileFilterUsed(false);

        int directoryResult = directoryChooser.showOpenDialog(null);
        if (directoryResult != JFileChooser.APPROVE_OPTION) {
            return;
        }

        File directory = directoryChooser.getSelectedFile();
        if (directory == null || !directory.isDirectory()) {
            throw new IllegalStateException("The selected drawings directory is invalid.");
        }

        // 2. Scan this directory only; do not recurse into subdirectories.
        File[] directoryFiles = directory.listFiles();
        if (directoryFiles == null) {
            throw new IllegalStateException(
                "Cannot read the selected directory:\n" + directory.getAbsolutePath()
            );
        }

        Pattern versionPattern = Pattern.compile("(?i)^(.+\\.drw)\\.(\\d+)$");
        Map<String, File> latestFiles = new LinkedHashMap<String, File>();
        Map<String, BigInteger> latestIterations =
            new LinkedHashMap<String, BigInteger>();

        for (File file : directoryFiles) {
            if (!file.isFile()) {
                continue;
            }

            Matcher matcher = versionPattern.matcher(file.getName());
            if (!matcher.matches()) {
                continue;
            }

            String logicalDrawingName = matcher.group(1).toLowerCase(
                java.util.Locale.ENGLISH
            );
            BigInteger iteration = new BigInteger(matcher.group(2));
            BigInteger previousIteration = latestIterations.get(logicalDrawingName);

            if (previousIteration == null
                || iteration.compareTo(previousIteration) > 0) {
                latestIterations.put(logicalDrawingName, iteration);
                latestFiles.put(logicalDrawingName, file);
            }
        }

        if (latestFiles.isEmpty()) {
            NexusDialogs.info(
                "No versioned Creo drawings were found in the selected directory.\n\n"
                    + "Expected filename format: DrawingName.drw.N",
                "Nexus - Open Selected Drawings"
            );
            return;
        }

        // Build a canonical-path allow-list for the latest iterations only.
        final Set<String> latestPaths = new LinkedHashSet<String>();
        List<File> latestDrawingFiles =
            new ArrayList<File>(latestFiles.values());

        for (File file : latestDrawingFiles) {
            latestPaths.add(file.getCanonicalPath().toLowerCase(
                java.util.Locale.ENGLISH
            ));
        }

        // 3. Show a multi-select file chooser containing latest iterations only.
        JFileChooser fileChooser = new JFileChooser();
        fileChooser.setDialogTitle("Select Latest Creo Drawings to Open");
        fileChooser.setCurrentDirectory(directory);
        fileChooser.setFileSelectionMode(JFileChooser.FILES_ONLY);
        fileChooser.setMultiSelectionEnabled(true);
        fileChooser.setAcceptAllFileFilterUsed(false);
        fileChooser.setApproveButtonText("Open Selected Drawings");
        fileChooser.setFileFilter(new FileFilter() {
            public boolean accept(File file) {
                if (file.isDirectory()) {
                    return true;
                }
                try {
                    String canonicalPath = file.getCanonicalPath().toLowerCase(
                        java.util.Locale.ENGLISH
                    );
                    return latestPaths.contains(canonicalPath);
                } catch (Exception ignored) {
                    return false;
                }
            }

            public String getDescription() {
                return "Latest Creo drawing iterations (*.drw.N)";
            }
        });

        int fileResult = fileChooser.showOpenDialog(null);
        if (fileResult != JFileChooser.APPROVE_OPTION) {
            return;
        }

        File[] selectedFiles = fileChooser.getSelectedFiles();
        if (selectedFiles == null || selectedFiles.length == 0) {
            File selectedFile = fileChooser.getSelectedFile();
            if (selectedFile != null) {
                selectedFiles = new File[] { selectedFile };
            }
        }

        if (selectedFiles == null || selectedFiles.length == 0) {
            return;
        }

        // Validate selection against the allow-list and sort for predictable order.
        List<File> drawings = new ArrayList<File>();
        for (File file : selectedFiles) {
            if (file == null || !file.isFile()) {
                continue;
            }
            String canonicalPath = file.getCanonicalPath().toLowerCase(
                java.util.Locale.ENGLISH
            );
            if (latestPaths.contains(canonicalPath)) {
                drawings.add(file);
            }
        }

        if (drawings.isEmpty()) {
            NexusDialogs.info(
                "No valid latest drawing iterations were selected.",
                "Nexus - Open Selected Drawings"
            );
            return;
        }

        Collections.sort(drawings, new Comparator<File>() {
            public int compare(File first, File second) {
                return first.getName().compareToIgnoreCase(second.getName());
            }
        });

        // 4. Confirm the selected files before changing Creo's working directory.
        StringBuilder confirmation = new StringBuilder();
        confirmation.append("Selected drawings: ").append(drawings.size());
        confirmation.append("\n\n");
        for (File drawing : drawings) {
            confirmation.append(" - ").append(drawing.getName()).append("\n");
        }
        confirmation.append("\nLoading mode: sequential into Creo session.");
        confirmation.append("\nNo drawing windows will be created; loaded models remain in session.");

        if (!NexusDialogs.confirm(
            confirmation.toString(),
            "Nexus - Open Selected Drawings",
            JOptionPane.QUESTION_MESSAGE
        )) {
            return;
        }

        // Preserve the selected Nexus workspace directory, if one exists.
        String workspacePath = selectedWorkspace == null
            ? null
            : MiniJson.text(selectedWorkspace, "path");

        // Keep Java references while the command runs. Creo also retains each
        // successfully retrieved model in its session until it is explicitly erased.
        List<Model> retainedDrawings = new ArrayList<Model>();
        int loadedCount = 0;
        int failedCount = 0;
        List<String> failures = new ArrayList<String>();
        List<String> loadedNames = new ArrayList<String>();

        try {
            // RetrieveModel() uses Creo's standard directory. Set the selected
            // directory first, and set the exact file iteration on each descriptor.
            NexusCreoPaths.changeDirectory(session, directory.getAbsolutePath());

            for (File drawingFile : drawings) {
                String drawingName = drawingFile.getName();

                try {
                    Matcher selectedMatcher = versionPattern.matcher(drawingName);
                    if (!selectedMatcher.matches()) {
                        throw new IllegalStateException(
                            "The selected file does not have a valid .drw.N iteration suffix."
                        );
                    }

                    String logicalName = selectedMatcher.group(1);
                    BigInteger iterationValue = new BigInteger(selectedMatcher.group(2));
                    if (iterationValue.compareTo(BigInteger.valueOf(Integer.MAX_VALUE)) > 0) {
                        throw new IllegalStateException(
                            "Creo J-Link file iteration exceeds the supported integer range: "
                                + iterationValue.toString()
                        );
                    }
                    int iteration = iterationValue.intValue();

                    // Creo cannot keep two iterations of the same logical model
                    // loaded simultaneously. Do not erase or replace a model that
                    // was already present in the user's session.
                    Model alreadyLoaded = findSessionModel(logicalName);
                    if (alreadyLoaded != null) {
                        throw new IllegalStateException(
                            "A model with this logical name is already loaded in Creo: "
                                + logicalName
                                + ". Close it manually before loading this selected iteration."
                        );
                    }

                    ModelDescriptor descriptor =
                        pfcModel.ModelDescriptor_CreateFromFileName(logicalName);
                    descriptor.SetFileVersion(Integer.valueOf(iteration));

                    // Retrieve the exact selected iteration into the Creo session.
                    // IMPORTANT: Do not call Display(), CreateModelWindow(),
                    // Window.Close(), or Model.Erase() here. RetrieveModel loads
                    // the model into session memory without creating a drawing window.
                    Model drawingModel = session.RetrieveModel(descriptor);
                    if (drawingModel == null) {
                        throw new IllegalStateException(
                            "Creo could not retrieve iteration " + iteration
                                + " of " + logicalName + "."
                        );
                    }

                    // Retain the model reference and leave the model loaded in Creo.
                    retainedDrawings.add(drawingModel);
                    loadedCount++;
                    loadedNames.add(drawingName);

                    System.out.println(
                        "Nexus: Loaded drawing into Creo session (no window): "
                            + drawingName + " (iteration " + iteration + ")."
                    );

                } catch (Throwable error) {
                    failedCount++;
                    String message = error.getMessage();
                    if (message == null || message.trim().length() == 0) {
                        message = error.toString();
                    }
                    failures.add(drawingName + " - " + message);

                    System.out.println(
                        "Nexus: Failed to load drawing " + drawingName + ": " + message
                    );
                }
            }

        } finally {
            if (workspacePath != null && workspacePath.trim().length() > 0) {
                try {
                    NexusCreoPaths.changeDirectory(session, workspacePath);
                } catch (Throwable restoreError) {
                    System.out.println(
                        "Nexus: Could not restore workspace directory: "
                            + restoreError.getMessage()
                    );
                }
            }
        }

        // Report session loading results. All successfully retrieved drawings
        // remain loaded in Creo; no drawing windows were created.
        StringBuilder report = new StringBuilder();
        report.append("Drawing session loading completed.\n\n");
        report.append("Selected: ").append(drawings.size());
        report.append("\nLoaded into Creo session: ").append(loadedCount);
        report.append("\nFailed: ").append(failedCount);
        report.append("\nAdditional drawing windows created: 0");
        report.append("\nModels erased: 0");

        if (!loadedNames.isEmpty()) {
            report.append("\n\nLoaded drawings:");
            for (String loadedName : loadedNames) {
                report.append("\n- ").append(loadedName);
            }
        }

        if (!failures.isEmpty()) {
            report.append("\n\nFailed drawings:");
            for (String failure : failures) {
                report.append("\n- ").append(failure);
            }
        }

        NexusDialogs.info(
            report.toString(),
            "Nexus - Open Selected Drawings"
        );
    }

    private static void activateModel(Model model) throws Exception {
        if (model == null) {
            throw new IllegalStateException("Creo returned an empty model.");
        }
        model.Display();
        Window window = session.GetModelWindow(model);
        if (window == null) {
            window = session.CreateModelWindow(model);
        }
        if (window != null) {
            window.Activate();
            session.SetCurrentWindow(window);
            window.Refresh();
        }
        session.FlushCurrentWindow();
    }

    static String logicalCreoFileName(String fileName) {
        String name = fileName == null ? "" : new File(fileName).getName();
        name = name.replaceFirst("(?i)\\.(prt|asm|drw)\\.\\d+$", ".$1");
        return name.replaceFirst(
            "(?i)^([^<>]+)<[^<>]+>(\\.(?:prt|asm|drw))$", "$1$2"
        );
    }

    private static String logicalModelFileName(Model model) {
        if (model == null) return "";
        String rawFileName;
        try {
            rawFileName = model.GetFileName();
        } catch (Throwable ignored) {
            return "";
        }
        String instanceFileName = logicalCreoFileName(rawFileName);
        String genericFileName = genericFamilyFileName(model, rawFileName, instanceFileName);
        if (genericFileName.length() == 0) return instanceFileName;

        Map<String, Object> workspace = selectedWorkspace;
        String workspaceId = MiniJson.text(workspace, "id");
        if (workspaceId.length() == 0 || api == null) return instanceFileName;
        try {
            if (MiniJson.bool(api.resolveCad(instanceFileName, workspaceId), "managed")) {
                return instanceFileName;
            }
            Map<String, Object> state = loadWorkspaceState(workspaceId);
            if (findUnmappedWorkspaceFile(
                MiniJson.array(state.get("local_files")), instanceFileName
            ) != null) return instanceFileName;
            if (MiniJson.bool(api.resolveCad(genericFileName, workspaceId), "managed")) {
                return genericFileName;
            }
            if (findUnmappedWorkspaceFile(
                MiniJson.array(state.get("local_files")), genericFileName
            ) != null) return genericFileName;
        } catch (Exception ignored) {
        }
        return instanceFileName;
    }

    private static String genericFamilyFileName(Model model, String rawFileName,
                                                  String instanceFileName) {
        String genericName = "";
        try {
            String value = model.GetGenericName();
            genericName = value == null ? "" : value.trim();
        } catch (Throwable ignored) {
        }
        int genericStart = rawFileName == null ? -1 : rawFileName.lastIndexOf('<');
        int genericEnd = rawFileName == null ? -1 : rawFileName.lastIndexOf('>');
        if (genericName.length() == 0 && genericStart >= 0 && genericEnd > genericStart) {
            genericName = rawFileName.substring(genericStart + 1, genericEnd).trim();
        }
        if (genericName.length() == 0) return "";

        String extension = instanceFileName.replaceFirst(
            "(?i)^.*(\\.(?:prt|asm|drw))$", "$1"
        );
        if (extension.equals(instanceFileName)) return instanceFileName;
        String genericFileName = genericName;
        if (!genericFileName.toLowerCase().endsWith(extension.toLowerCase())) {
            genericFileName += extension;
        }
        return logicalCreoFileName(genericFileName);
    }

    private static boolean isFamilyTableInstance(Model model) {
        if (model == null) return false;
        try {
            String raw = model.GetFileName();
            return genericFamilyFileName(
                model, raw, logicalCreoFileName(raw)
            ).length() > 0;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean hasSeparateFamilyInstanceIdentity(
        Model model, String selectedName
    ) {
        if (model == null) return false;
        try {
            String raw = model.GetFileName();
            return logicalCreoFileName(raw).equalsIgnoreCase(selectedName);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static String localDraftKey(Model model) {
        if (model == null || selectedWorkspace == null) return "";
        String workspaceId = MiniJson.text(selectedWorkspace, "id").toLowerCase();
        String fileName = logicalModelFileName(model).toLowerCase();
        if (workspaceId.length() == 0 || fileName.length() == 0) return "";
        return workspaceId + "|" + fileName;
    }

    static boolean isLocalDraftModel(Model model) {
        String key = localDraftKey(model);
        if (key.length() == 0 || !localDraftModels.contains(key)) return false;
        return modelMatchesWorkspace(
            model,
            MiniJson.text(selectedWorkspace, "path"),
            safeFileName(model)
        );
    }

    private static void markLocalDraft(Model model) {
        String key = localDraftKey(model);
        if (key.length() > 0) localDraftModels.add(key);
    }

    private static void showError(Throwable error) {
        String message = error == null ? "Unknown error" : error.getMessage();
        if (message == null || message.trim().length() == 0) {
            message = String.valueOf(error);
        }
        if (error instanceof NexusApiException) {
            String code = ((NexusApiException) error).getCode();
            if (code.length() > 0) message = message + "\n\nCode: " + code;
        }
        NexusDialogs.error(message, "Nexus PDM");
    }

    private interface CommandAction {
        void run() throws Exception;
    }

    private static class CommandGuardRegistration {
        final UICommand command;
        final UICommandBracketListener listener;

        CommandGuardRegistration(UICommand command, UICommandBracketListener listener) {
            this.command = command;
            this.listener = listener;
        }
    }

    private static final class CommandListener extends DefaultUICommandActionListener {
        private final CommandAction action;
        private final boolean connectionRequired;

        private CommandListener(CommandAction action, boolean connectionRequired) {
            this.action = action;
            this.connectionRequired = connectionRequired;
        }

        public void OnCommand() {
            try {
                if (connectionRequired && !connected)
                    throw new IllegalStateException("Use Connect to Active Project before using Nexus commands.");
                action.run();
            } catch (Throwable error) {
                showError(error);
            }
        }
    }

    private static final class WorkspaceChoice {
        private final Map<String, Object> workspace;

        private WorkspaceChoice(Map<String, Object> workspace) {
            this.workspace = workspace;
        }

        public String toString() {
            if (workspace == null) return "<Create new workspace...>";
            String name = MiniJson.text(workspace, "name");
            String path = MiniJson.text(workspace, "path");
            return name + (path.length() == 0 ? "" : "  [" + path + "]");
        }
    }

    private static final class LoadedModelInfo {
        private final Model model;
        private final String source;

        private LoadedModelInfo(Model model, String source) {
            this.model = model;
            this.source = source;
        }

        private boolean modified() {
            try {
                return model.GetIsModified();
            } catch (Throwable ignored) {
                return false;
            }
        }
    }

    private static final class CheckinChoice {
        private Map<String, Object> status;
        private Map<String, Object> localFile;
        private boolean workspaceCheckout;
        private LoadedModelInfo loaded;

        private CheckinChoice(Map<String, Object> status) {
            this.status = status;
        }

        private String fileName() {
            String name = MiniJson.text(status, "file_name");
            if (name.length() == 0 && localFile != null) {
                name = MiniJson.text(localFile, "logical_file_name");
            }
            if (name.length() == 0 && localFile != null) {
                name = MiniJson.text(localFile, "filename");
            }
            return name;
        }

        private boolean defaultSelected() {
            if (isNewCadCandidate()) return false;
            return MiniJson.bool(status, "can_checkin")
                && (
                    (loaded != null && ("current".equals(loaded.source) || loaded.modified()))
                    || (localFile != null && MiniJson.bool(localFile, "selectable"))
                );
        }

        private boolean modified() {
            if (isNewCadCandidate()) return true;
            if (loaded != null && loaded.modified()) return true;
            if (localFile == null) return false;
            if (MiniJson.bool(localFile, "modified")) return true;
            String localStatus = MiniJson.text(localFile, "status").toLowerCase();
            return localStatus.indexOf("modified") >= 0
                || localStatus.indexOf("changed") >= 0;
        }

        private NexusDialogs.ChecklistItem checklistItem() {
            String name = fileName();
            if (name.length() == 0) name = MiniJson.text(status, "number");
            boolean drawing = isDrawingChoice(this);
            String revision = MiniJson.text(status, "revision");
            int iteration = MiniJson.integer(status, "iteration");
            String primary = drawing ? name + "    [DRAWING]" : name;
            if (revision.length() > 0 || iteration > 0) {
                primary += "    Rev " + revision + "." + iteration;
            }

            boolean newCandidate = isNewCadCandidate();
            boolean selectable = newCandidate || MiniJson.bool(status, "can_checkin");
            boolean changed = modified();
            String state = !selectable
                ? NexusDialogs.ChecklistItem.BLOCKED
                : changed
                    ? NexusDialogs.ChecklistItem.MODIFIED
                    : NexusDialogs.ChecklistItem.READY;
            List<String> context = new ArrayList<String>();
            if (loaded != null) {
                context.add("current".equals(loaded.source) ? "Current model" : "Loaded child");
            } else {
                context.add("Not loaded");
            }
            if (workspaceCheckout) context.add("Workspace checkout");
            else if (localFile != null) context.add("Workspace file");
            if (drawing) context.add("Creo drawing");
            if (newCandidate) context.add("New CAD Document");

            String reason = MiniJson.text(status, "read_only_reason");
            if (reason.length() == 0 && localFile != null) {
                reason = MiniJson.text(localFile, "detail");
            }
            String description = !selectable
                ? reason.length() > 0 ? reason : "This CAD Document cannot be checked in."
                : newCandidate
                    ? drawing
                        ? "New native Creo drawing. Nexus will register and check it out before staging."
                        : "New native Creo model. Nexus will register and check it out before staging."
                : drawing
                    ? "Creo drawing ready to check in. Nexus will include its related model when required."
                : changed
                    ? "The CAD Document has local modifications and is ready to check in."
                    : "The checked-out CAD Document is ready to check in.";
            String visibleDescription = description.length() > 92
                ? description.substring(0, 89) + "..."
                : description;
            return new NexusDialogs.ChecklistItem(
                primary,
                visibleDescription,
                state,
                selectable,
                description,
                joinList(context, " | ")
            );
        }

        public String toString() {
            String label = fileName();
            if (label.length() == 0) {
                label = MiniJson.text(status, "number");
            }
            String revision = MiniJson.text(status, "revision");
            int iteration = MiniJson.integer(status, "iteration");
            if (revision.length() > 0 || iteration > 0) {
                label = label + "  Rev " + revision + "." + iteration;
            }
            List<String> tags = new ArrayList<String>();
            if (localFile != null) tags.add("local workspace");
            if (workspaceCheckout) tags.add("workspace checkout");
            if (loaded != null) {
                tags.add(loaded.source);
                if (loaded.modified()) tags.add("modified");
            } else {
                tags.add("not loaded");
            }
            if (localFile != null) {
                String statusText = MiniJson.text(localFile, "status");
                if (statusText.length() > 0) tags.add(statusText);
            }
            if (!MiniJson.bool(status, "can_checkin")) tags.add("read-only");
            label = label + "  [" + joinList(tags, ", ") + "]";
            String reason = MiniJson.text(status, "read_only_reason");
            if (reason.length() == 0 && localFile != null) {
                reason = MiniJson.text(localFile, "detail");
            }
            if (!MiniJson.bool(status, "can_checkin") && reason.length() > 0) {
                label = label + " - " + reason;
            }
            return label;
        }

        private boolean isNewCadCandidate() {
            return MiniJson.bool(status, "new_candidate");
        }
    }
}
