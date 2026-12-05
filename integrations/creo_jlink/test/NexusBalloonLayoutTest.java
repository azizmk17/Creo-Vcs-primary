import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** Synthetic smoke/unit checks for numbering and geometric placement. */
public final class NexusBalloonLayoutTest {
    public static void main(String[] args) {
        testNumberingRestartsPerSheetAndOrdersByView();
        testSimpleLayoutAvoidsFixedAndMutualCollisions();
        testCrowdedLayoutReportsUnresolvedConflicts();
        System.out.println("NexusBalloonLayoutTest: all checks passed");
    }

    private static void testNumberingRestartsPerSheetAndOrdersByView() {
        List<NexusBalloonCharacteristic> items = new ArrayList<NexusBalloonCharacteristic>();
        items.add(item("s1b", 1, "B", 1, 4));
        items.add(item("s1a", 1, "A", 3, 8));
        items.add(item("s1c", 1, "A", 2, 8));
        items.add(item("s2a", 2, "A", 1, 1));
        NexusBalloonLayout.numberBySheet(items);
        check("001".equals(find(items, "s1c").balloonNumber), "view group order and left-to-right order");
        check("002".equals(find(items, "s1a").balloonNumber), "second item in view group");
        check("003".equals(find(items, "s1b").balloonNumber), "next view group");
        check("001".equals(find(items, "s2a").balloonNumber), "numbering restarts per sheet");
    }

    private static void testSimpleLayoutAvoidsFixedAndMutualCollisions() {
        List<NexusBalloonCharacteristic> items = Arrays.asList(
            item("a",1,"Front",20,70), item("b",1,"Front",42,70),
            item("c",1,"Top",70,30), item("d",1,"Top",70,55)
        );
        List<NexusBalloonLayout.Rect> occupied = Arrays.asList(
            new NexusBalloonLayout.Rect(19,72,25,75)
        );
        NexusBalloonLayout.Result result = NexusBalloonLayout.layout(
            items, 0, 0, 100, 100, occupied, 2, 3, new NexusBalloonLayout.Weights()
        );
        check(result.conflicts.isEmpty(), "clear layout should have no checked conflicts: " + result.conflicts);
        for (NexusBalloonCharacteristic balloon : items) {
            check(balloon.proposedX >= 2 && balloon.proposedX <= 98, "balloon within sheet x");
            check(balloon.proposedY >= 2 && balloon.proposedY <= 98, "balloon within sheet y");
        }
    }

    private static void testCrowdedLayoutReportsUnresolvedConflicts() {
        List<NexusBalloonCharacteristic> items = Arrays.asList(
            item("a",1,"Front",50,50), item("b",1,"Front",50,50)
        );
        List<NexusBalloonLayout.Rect> occupied = Arrays.asList(
            new NexusBalloonLayout.Rect(0,0,100,100)
        );
        NexusBalloonLayout.Result result = NexusBalloonLayout.layout(
            items, 0, 0, 100, 100, occupied, 4, 2, new NexusBalloonLayout.Weights()
        );
        check(!result.conflicts.isEmpty(), "fully occupied sheet must report unresolved conflicts");
    }

    private static NexusBalloonCharacteristic item(String key, int sheet, String view, double x, double y) {
        return new NexusBalloonCharacteristic(key, sheet, 1, "DIMENSION", "LINEAR", "", view,
            x, y, x-1, y-1, x+1, y+1);
    }
    private static NexusBalloonCharacteristic find(List<NexusBalloonCharacteristic> values, String key) {
        for (NexusBalloonCharacteristic value : values) if (key.equals(value.key)) return value;
        throw new AssertionError("missing " + key);
    }
    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
