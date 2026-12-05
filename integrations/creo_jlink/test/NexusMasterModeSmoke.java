import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.LinkedHashMap;
import java.util.Map;

import com.ptc.pfc.pfcModel.Model;

public final class NexusMasterModeSmoke {
    private NexusMasterModeSmoke() { }

    private static final class Api extends NexusApiClient {
        private int userId = 7;
        private int projectId = 9;
        private boolean privileged = true;
        private boolean offline;
        private String workspacePath;

        public Map<String, Object> resolveCad(String filename, String workspaceId) {
            Map<String, Object> status = new LinkedHashMap<String, Object>();
            status.put("managed", Boolean.TRUE);
            status.put("can_modify", Boolean.TRUE);
            status.put("workspace_path", workspacePath);
            return status;
        }

        public Map<String, Object> getContext() throws Exception {
            if (offline) throw new Exception("Bridge disconnected");
            Map<String, Object> user = new LinkedHashMap<String, Object>();
            user.put("id", Integer.valueOf(userId));
            user.put("can_delegate_checkin", Boolean.valueOf(privileged));
            Map<String, Object> project = new LinkedHashMap<String, Object>();
            project.put("id", Integer.valueOf(projectId));
            Map<String, Object> context = new LinkedHashMap<String, Object>();
            context.put("logged_in", Boolean.TRUE);
            context.put("user", user);
            context.put("project", project);
            return context;
        }
    }

    private static void field(String name, Object value) throws Exception {
        Field field = NexusJLink.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(null, value);
    }

    private static void enable(boolean enabled) throws Exception {
        Method method = NexusJLink.class.getDeclaredMethod("setMasterMode", Boolean.TYPE);
        method.setAccessible(true);
        method.invoke(null, Boolean.valueOf(enabled));
    }

    private static Model model(final File origin) {
        return (Model) Proxy.newProxyInstance(Model.class.getClassLoader(), new Class<?>[] {Model.class},
            new InvocationHandler() {
                public Object invoke(Object instance, Method method, Object[] args) {
                    if ("GetOrigin".equals(method.getName())) return origin.getAbsolutePath();
                    if ("GetFileName".equals(method.getName())) return "sample.prt";
                    if ("GetGenericName".equals(method.getName())) return "";
                    return null;
                }
            });
    }

    private static void expect(boolean actual, boolean expected, String detail) {
        if (actual != expected) throw new IllegalStateException(detail);
    }

    public static void main(String[] args) throws Exception {
        File root = new File(args[0]);
        File workspace = new File(root, "workspace");
        File otherWorkspace = new File(root, "other-workspace");
        Api api = new Api();
        api.workspacePath = workspace.getAbsolutePath();
        field("api", api);
        field("connected", Boolean.TRUE);
        Map<String, Object> selected = new LinkedHashMap<String, Object>();
        selected.put("path", workspace.getAbsolutePath());
        field("selectedWorkspace", selected);
        Model external = model(new File(root, "external/sample.prt.1"));
        expect(NexusJLink.masterModeAllowsLocalEdit(external), false, "Master Mode must start off");
        enable(true);
        expect(NexusJLink.masterModeAllowsLocalEdit(external), true, "Master cannot edit external file");
        expect(NexusJLink.resolveModelConflict(external, false), true, "External edit still opens conflicts");
        // The save guard must use the same mode authorization, without opening dialogs.
        Method enforce = NexusSaveGuard.class.getDeclaredMethod("enforce", Model.class);
        enforce.setAccessible(true);
        enforce.invoke(new NexusSaveGuard(null, api, "save"), external);
        expect(NexusJLink.masterModeAllowsLocalEdit(model(new File(workspace, "sample.prt.1"))), false,
            "Master Mode must not bypass selected workspace protection");
        expect(NexusJLink.masterModeAllowsLocalEdit(model(new File(otherWorkspace, "child/sample.prt.1"))), false,
            "Master Mode must not bypass another managed workspace");
        enable(false);
        expect(NexusJLink.masterModeAllowsLocalEdit(external), false, "Disabling mode must restore protection");
        try {
            NexusJLink.resolveModelConflict(external, false);
            throw new AssertionError("External managed edit was allowed with Master Mode OFF");
        } catch (IllegalStateException expected) {
            if (!expected.getMessage().contains("Master Mode")) throw expected;
        }
        api.privileged = false;
        try {
            enable(true);
            throw new IllegalStateException("Designer enabled Master Mode");
        } catch (InvocationTargetException expected) {
            if (!(expected.getCause() instanceof IllegalStateException)) throw expected;
        }
        api.privileged = true;
        enable(true);
        api.userId = 8;
        expect(NexusJLink.masterModeAllowsLocalEdit(external), false, "User change retained Master Mode");
        api.userId = 7;
        expect(NexusJLink.masterModeAllowsLocalEdit(external), false, "Mode reactivated without an explicit toggle");
        enable(true);
        api.projectId = 10;
        expect(NexusJLink.masterModeAllowsLocalEdit(external), false, "Project change retained Master Mode");
        api.projectId = 9;
        enable(true);
        api.privileged = false;
        expect(NexusJLink.masterModeAllowsLocalEdit(external), false, "Permission revocation retained Master Mode");
        api.privileged = true;
        enable(true);
        api.offline = true;
        expect(NexusJLink.masterModeAllowsLocalEdit(external), false, "Disconnected bridge authorized Master Mode");
        api.offline = false;
        expect(NexusJLink.masterModeAllowsLocalEdit(external), false, "Reconnect silently reactivated mode");
        System.out.println("MASTER_MODE_OK");
    }
}
