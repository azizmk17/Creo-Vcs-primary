import java.util.List;
import java.util.Map;
import java.util.Arrays;
import java.util.LinkedHashMap;

public final class NexusApiClientSmoke {
    private NexusApiClientSmoke() {
    }

    public static void main(String[] args) throws Exception {
        NexusApiClient api = new NexusApiClient();
        Map<String, Object> context = api.getContext();
        if (!MiniJson.bool(context, "logged_in")) {
            throw new IllegalStateException("Expected a logged-in smoke-test context.");
        }
        Map<String, Object> user = MiniJson.object(context.get("user"));
        if (!"smoke-user".equals(MiniJson.text(user, "username"))) {
            throw new IllegalStateException("Unexpected context response.");
        }

        List<Object> workspaces = api.listWorkspaces();
        if (workspaces.size() != 1) {
            throw new IllegalStateException("Expected one smoke-test workspace.");
        }
        Map<String, Object> created = api.createWorkspace("Created from Java 7");
        if (!"Created from Java 7".equals(MiniJson.text(created, "name"))) {
            throw new IllegalStateException("POST request body was not preserved.");
        }

        List<Object> designers = api.delegatedDesigners();
        if (designers.size() != 1
            || !"designer".equals(MiniJson.text(MiniJson.object(designers.get(0)), "username"))) {
            throw new IllegalStateException("Unexpected designer list.");
        }
        Map<String, Object> delegated = api.delegatedCheckin(
            "designer", Arrays.asList("C:/external/part.prt.3"), "Changes");
        if (!"delegated-smoke".equals(MiniJson.text(
            MiniJson.object(delegated.get("pending_commit")), "commit_id"))) {
            throw new IllegalStateException("Unexpected delegated check-in response.");
        }
        Map<String, Object> body = new LinkedHashMap<String, Object>();
        Map<String, Object> dependencies = new LinkedHashMap<String, Object>();
        dependencies.put("layout.drw", Arrays.asList("part.prt"));
        body.put("dependencies", dependencies);
        body.put("paths", Arrays.asList("C:/session/layout.drw.1"));
        body.put("available_paths", Arrays.asList("C:/models/part.prt.3"));
        for (String phase : Arrays.asList("plan", "checkout")) {
            Map<String, Object> plan = api.delegatedSessionCheckin(phase, body);
            if (MiniJson.array(plan.get("paths")).size() != 2) {
                throw new IllegalStateException("Required dependency missing in " + phase);
            }
        }
        Map<String, Object> targets = api.checkinOutputTargets(Arrays.asList(Integer.valueOf(1)));
        if (MiniJson.array(targets.get("cad_document_ids")).size() != 1) throw new IllegalStateException("Output association targets lost");
        Map<String, Object> output = new LinkedHashMap<String, Object>();
        output.put("cad_document_id", Integer.valueOf(1));
        output.put("file_type", "STEP");
        output.put("path", "C:/exports/model.step");
        Map<String, Object> attached = api.checkinWithOutputs(1, "workspace", "", "Changes", "", "error",
            Arrays.asList(Integer.valueOf(1)), Arrays.asList(output));
        if (!"outputs-smoke".equals(MiniJson.text(MiniJson.object(attached.get("pending_commit")), "commit_id"))) {
            throw new IllegalStateException("Output check-in failed");
        }
        System.out.println("JAVA_BRIDGE_SMOKE_OK");
    }
}
