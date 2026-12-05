import com.ptc.cipjava.jxthrowable;
import com.ptc.pfc.pfcModel.Model;
import com.ptc.pfc.pfcModel2D.Model2D;
import com.ptc.pfc.pfcSession.Session;

/** Read-only entry point. Symbol creation is intentionally a later verified phase. */
public final class NexusBallooningService {
    private NexusBallooningService() { }

    public static void open(Session session) throws jxthrowable {
        if (session == null) throw new IllegalArgumentException("Creo Session is required");
        Model active = session.GetCurrentModel();
        if (!(active instanceof Model2D)) {
            NexusDialogs.warning("Open a Creo drawing before starting Ballooning Analysis.",
                "Nexus Ballooning");
            return;
        }
        NexusDrawingExtractor.Report report = NexusDrawingExtractor.extract((Model2D) active);
        NexusBalloonReviewDialog.show(report);
    }
}
