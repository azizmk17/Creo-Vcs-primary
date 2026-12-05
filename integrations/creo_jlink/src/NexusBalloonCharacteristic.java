/** Normalized, Creo-independent inspection characteristic and proposal. */
public final class NexusBalloonCharacteristic {
    public final String key;
    public final int sheetNumber;
    public final int itemId;
    public final String itemType;
    public final String characteristicType;
    public final String dimensionText;
    public final String viewName;
    public final double anchorX;
    public final double anchorY;
    public final double minX;
    public final double minY;
    public final double maxX;
    public final double maxY;
    public String balloonNumber;
    public double proposedX;
    public double proposedY;
    public String reviewStatus = "PROPOSED";

    public NexusBalloonCharacteristic(
        String key, int sheetNumber, int itemId, String itemType,
        String characteristicType, String dimensionText, String viewName,
        double anchorX, double anchorY,
        double minX, double minY, double maxX, double maxY
    ) {
        if (key == null || key.length() == 0) throw new IllegalArgumentException("key is required");
        if (sheetNumber < 1) throw new IllegalArgumentException("sheetNumber must be positive");
        if (minX > maxX || minY > maxY) throw new IllegalArgumentException("invalid characteristic bounds");
        this.key = key;
        this.sheetNumber = sheetNumber;
        this.itemId = itemId;
        this.itemType = safe(itemType);
        this.characteristicType = safe(characteristicType);
        this.dimensionText = safe(dimensionText);
        this.viewName = safe(viewName);
        this.anchorX = anchorX;
        this.anchorY = anchorY;
        this.minX = minX;
        this.minY = minY;
        this.maxX = maxX;
        this.maxY = maxY;
    }

    private static String safe(String value) { return value == null ? "" : value; }
}
