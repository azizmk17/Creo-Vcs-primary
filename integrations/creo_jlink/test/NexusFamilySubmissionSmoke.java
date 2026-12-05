import java.io.File;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.LinkedHashMap;
import java.util.Map;

import com.ptc.pfc.pfcModel.Model;
import com.ptc.pfc.pfcModel.ModelDescriptor;
import com.ptc.pfc.pfcSolid.Solid;
import com.ptc.pfc.pfcSession.Session;

/** Exercises family identity and actual parent-model selection without a Creo process. */
public final class NexusFamilySubmissionSmoke {
    private NexusFamilySubmissionSmoke() { }

    private static Object proxy(Class<?> type, final Map<String, Object> values) {
        return Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type}, new InvocationHandler() {
            public Object invoke(Object instance, Method method, Object[] args) {
                if ("hashCode".equals(method.getName())) return Integer.valueOf(System.identityHashCode(instance));
                if ("equals".equals(method.getName())) return Boolean.valueOf(instance == args[0]);
                return values.get(method.getName());
            }
        });
    }

    private static Solid solid(String filename, String generic, Model parent, String origin) {
        Map<String, Object> values = new LinkedHashMap<String, Object>();
        values.put("GetFileName", filename);
        values.put("GetGenericName", generic);
        values.put("GetParent", parent);
        values.put("GetOrigin", origin);
        return (Solid) proxy(Solid.class, values);
    }

    private static Object call(String name, Class<?> type, Object value) throws Exception {
        Method method = NexusJLink.class.getDeclaredMethod(name, type);
        method.setAccessible(true);
        return method.invoke(null, value);
    }

    private static void expect(Object actual, Object expected) {
        if (!expected.equals(actual)) throw new IllegalStateException("Expected " + expected + ", got " + actual);
    }

    public static void main(String[] args) throws Exception {
        String folder = args[0];
        Solid generic = solid("new_asm.asm", "", null, folder);
        Solid instance = solid("NEW_ASM_10A<NEW_ASM>.ASM", "", generic, folder);
        expect(call("delegatedModelFileName", Model.class, instance), "NEW_ASM.ASM");
        if (call("delegatedGenericModel", Model.class, instance) != generic) {
            throw new IllegalStateException("The instance was selected instead of its actual generic model.");
        }
        Solid nested = solid("variant.asm", "NEW_ASM_10A.ASM", instance, folder);
        if (call("delegatedGenericModel", Model.class, nested) != generic) {
            throw new IllegalStateException("Nested family did not resolve to the top generic.");
        }
        expect(call("delegatedModelFileName", Model.class, solid("part_a.PRT", "PART", null, folder)), "PART.PRT");
        expect(call("delegatedModelFileName", Model.class, solid("ordinary.asm", "", null, folder)), "ordinary.asm");
        // An instance file must never be returned as the generic's source.
        Solid instanceOrigin = solid("variant.asm", "new_asm", generic,
            new File(folder, "variant.asm.9").getCanonicalPath());
        expect(call("delegatedModelSource", Model.class, instanceOrigin),
            new File(folder, "new_asm.asm.3").getCanonicalFile());
        Map<String, Object> descriptor = new LinkedHashMap<String, Object>();
        descriptor.put("GetFileName", "NEW_ASM_10A<NEW_ASM>.ASM");
        descriptor.put("GetGenericName", "");
        expect(call("delegatedDescriptorFileName", ModelDescriptor.class, proxy(ModelDescriptor.class, descriptor)), "NEW_ASM.ASM");
        descriptor.put("GetFileName", "variant.prt");
        descriptor.put("GetGenericName", "generic_part.prt");
        expect(call("delegatedDescriptorFileName", ModelDescriptor.class, proxy(ModelDescriptor.class, descriptor)), "generic_part.prt");
        // Maintenance-release fallback: parent is exposed as a descriptor only.
        Map<String, Object> fallback = new LinkedHashMap<String, Object>();
        fallback.put("GetFileName", "variant.asm");
        fallback.put("GetGenericName", "new_asm");
        fallback.put("GetTopGenericInfo", proxy(ModelDescriptor.class, descriptor));
        Map<String, Object> sessionValues = new LinkedHashMap<String, Object>();
        sessionValues.put("GetModelFromDescr", generic);
        java.lang.reflect.Field session = NexusJLink.class.getDeclaredField("session");
        session.setAccessible(true);
        Object previousSession = session.get(null);
        try {
            session.set(null, proxy(Session.class, sessionValues));
            if (call("delegatedGenericModel", Model.class, proxy(Solid.class, fallback)) != generic) {
                throw new IllegalStateException("Generic descriptor did not resolve to the parent session model.");
            }
        } finally {
            session.set(null, previousSession);
        }
        System.out.println("FAMILY_SUBMISSION_OK");
    }
}
