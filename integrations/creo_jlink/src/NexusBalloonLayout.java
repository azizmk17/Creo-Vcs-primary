import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Deterministic synthetic-layout optimizer, independent of Creo J-Link. */
public final class NexusBalloonLayout {
    private NexusBalloonLayout() { }

    public static final class Rect {
        public final double minX, minY, maxX, maxY;
        public Rect(double minX, double minY, double maxX, double maxY) {
            if (minX > maxX || minY > maxY) throw new IllegalArgumentException("invalid rectangle");
            this.minX = minX; this.minY = minY; this.maxX = maxX; this.maxY = maxY;
        }
    }

    public static final class Weights {
        public double collision = 100000.0;
        public double distance = 1.0;
        public double leaderCrossing = 250.0;
        public double alignment = 0.15;
        public double boundary = 100000.0;
    }

    public static final class Result {
        public final List<String> conflicts = new ArrayList<String>();
        public double score;
    }

    private static final int ABOVE_LEFT = 0, ABOVE_RIGHT = 1, BELOW_LEFT = 2,
        BELOW_RIGHT = 3, LEFT = 4, RIGHT = 5;

    /** Assigns stable per-sheet numbers; view groups are ordered by name and top-to-bottom. */
    public static void numberBySheet(List<NexusBalloonCharacteristic> items) {
        List<NexusBalloonCharacteristic> sorted = new ArrayList<NexusBalloonCharacteristic>(items);
        Collections.sort(sorted, new Comparator<NexusBalloonCharacteristic>() {
            public int compare(NexusBalloonCharacteristic a, NexusBalloonCharacteristic b) {
                if (a.sheetNumber != b.sheetNumber) return a.sheetNumber < b.sheetNumber ? -1 : 1;
                int view = a.viewName.compareToIgnoreCase(b.viewName);
                if (view != 0) return view;
                if (a.anchorY != b.anchorY) return a.anchorY > b.anchorY ? -1 : 1;
                if (a.anchorX != b.anchorX) return a.anchorX < b.anchorX ? -1 : 1;
                return a.key.compareTo(b.key);
            }
        });
        int currentSheet = -1, number = 0;
        for (NexusBalloonCharacteristic item : sorted) {
            if (item.sheetNumber != currentSheet) { currentSheet = item.sheetNumber; number = 1; }
            item.balloonNumber = number < 1000
                ? String.format(java.util.Locale.ENGLISH, "%03d", Integer.valueOf(number))
                : Integer.toString(number);
            number++;
        }
    }

    /** Places all items against sheet bounds and fixed occupied annotation areas. */
    public static Result layout(
        List<NexusBalloonCharacteristic> items, double sheetMinX, double sheetMinY,
        double sheetMaxX, double sheetMaxY, List<Rect> occupied, double balloonRadius,
        double gap, Weights weights
    ) {
        if (sheetMinX >= sheetMaxX || sheetMinY >= sheetMaxY || balloonRadius <= 0 || gap < 0)
            throw new IllegalArgumentException("invalid sheet or balloon dimensions");
        if (weights == null) weights = new Weights();
        final double r = balloonRadius;
        final double step = r + gap;
        final List<Rect> fixed = occupied == null ? new ArrayList<Rect>() : occupied;
        Result result = new Result();

        // Difficult items first: fewer candidates fit around a large/crowded feature.
        List<NexusBalloonCharacteristic> order = new ArrayList<NexusBalloonCharacteristic>(items);
        Collections.sort(order, new Comparator<NexusBalloonCharacteristic>() {
            public int compare(NexusBalloonCharacteristic a, NexusBalloonCharacteristic b) {
                double aa = (a.maxX-a.minX)*(a.maxY-a.minY);
                double ba = (b.maxX-b.minX)*(b.maxY-b.minY);
                if (aa != ba) return aa > ba ? -1 : 1;
                return a.key.compareTo(b.key);
            }
        });
        for (NexusBalloonCharacteristic item : order) {
            double[][] c = candidates(item, step);
            int best = 0;
            double bestScore = Double.POSITIVE_INFINITY;
            for (int k = 0; k < c.length; k++) {
                double score = localScore(item, c[k][0], c[k][1], items, fixed, r,
                    sheetMinX, sheetMinY, sheetMaxX, sheetMaxY, weights, false);
                if (score < bestScore) { best = k; bestScore = score; }
            }
            item.proposedX = c[best][0]; item.proposedY = c[best][1];
        }

        // Coordinate descent optimizes the arrangement as a whole, not just insertion order.
        for (int pass = 0; pass < 8; pass++) {
            boolean changed = false;
            for (NexusBalloonCharacteristic item : order) {
                double[][] c = candidates(item, step);
                double bestX = item.proposedX, bestY = item.proposedY;
                double bestScore = localScore(item, bestX, bestY, items, fixed, r,
                    sheetMinX, sheetMinY, sheetMaxX, sheetMaxY, weights, true);
                for (int k = 0; k < c.length; k++) {
                    double score = localScore(item, c[k][0], c[k][1], items, fixed, r,
                        sheetMinX, sheetMinY, sheetMaxX, sheetMaxY, weights, true);
                    if (score < bestScore - 1e-9) {
                        bestScore = score; bestX = c[k][0]; bestY = c[k][1];
                    }
                }
                if (bestX != item.proposedX || bestY != item.proposedY) changed = true;
                item.proposedX = bestX; item.proposedY = bestY;
            }
            if (!changed) break;
        }

        Set<String> reported = new HashSet<String>();
        for (int i = 0; i < items.size(); i++) {
            NexusBalloonCharacteristic a = items.get(i);
            double score = localScore(a, a.proposedX, a.proposedY, items, fixed, r,
                sheetMinX, sheetMinY, sheetMaxX, sheetMaxY, weights, true);
            result.score += score;
            if (score >= weights.collision || score >= weights.boundary) {
                String message = "Unresolved placement conflict for " + a.key;
                if (reported.add(message)) result.conflicts.add(message);
            }
            for (int j = i + 1; j < items.size(); j++) {
                NexusBalloonCharacteristic b = items.get(j);
                if (overlap(a.proposedX-r,a.proposedY-r,a.proposedX+r,a.proposedY+r,
                    b.proposedX-r,b.proposedY-r,b.proposedX+r,b.proposedY+r)) {
                    String message = "Balloon overlap: " + a.key + " / " + b.key;
                    if (reported.add(message)) result.conflicts.add(message);
                }
            }
        }
        return result;
    }

    private static double[][] candidates(NexusBalloonCharacteristic d, double s) {
        double left = d.minX, right = d.maxX, top = d.maxY, bottom = d.minY;
        double cx = (left + right) / 2.0, cy = (top + bottom) / 2.0;
        return new double[][] {
            {left-s, top+s}, {right+s, top+s}, {left-s, bottom-s},
            {right+s, bottom-s}, {left-s, cy}, {right+s, cy}
        };
    }

    private static double localScore(NexusBalloonCharacteristic item, double x, double y,
        List<NexusBalloonCharacteristic> all, List<Rect> occupied, double r,
        double sx0, double sy0, double sx1, double sy1, Weights w, boolean includeOthers) {
        double score = w.distance * Math.hypot(x-item.anchorX, y-item.anchorY);
        if (x-r < sx0 || y-r < sy0 || x+r > sx1 || y+r > sy1) score += w.boundary;
        for (Rect rect : occupied)
            if (overlap(x-r,y-r,x+r,y+r,rect.minX,rect.minY,rect.maxX,rect.maxY)) score += w.collision;
        for (NexusBalloonCharacteristic other : all) {
            if (other == item) continue;
            if (includeOthers && overlap(x-r,y-r,x+r,y+r,other.proposedX-r,other.proposedY-r,other.proposedX+r,other.proposedY+r))
                score += w.collision;
            if (includeOthers && segmentsCross(item.anchorX,item.anchorY,x,y,other.anchorX,other.anchorY,other.proposedX,other.proposedY))
                score += w.leaderCrossing;
            if (includeOthers && Math.abs(y-other.proposedY) < r*0.35) score += w.alignment * Math.abs(x-other.proposedX);
        }
        // Catch balloon-over-dimension collisions, excluding its own target dimension.
        for (NexusBalloonCharacteristic other : all) {
            if (other != item && overlap(x-r,y-r,x+r,y+r,other.minX,other.minY,other.maxX,other.maxY)) score += w.collision;
        }
        return score;
    }

    private static boolean overlap(double ax0,double ay0,double ax1,double ay1,
        double bx0,double by0,double bx1,double by1) {
        return ax0 < bx1 && ax1 > bx0 && ay0 < by1 && ay1 > by0;
    }

    private static boolean segmentsCross(double ax,double ay,double bx,double by,
        double cx,double cy,double dx,double dy) {
        double a1 = cross(ax,ay,bx,by,cx,cy), a2 = cross(ax,ay,bx,by,dx,dy);
        double b1 = cross(cx,cy,dx,dy,ax,ay), b2 = cross(cx,cy,dx,dy,bx,by);
        return a1*a2 < 0 && b1*b2 < 0;
    }
    private static double cross(double ax,double ay,double bx,double by,double cx,double cy) {
        return (bx-ax)*(cy-ay)-(by-ay)*(cx-ax);
    }
}
