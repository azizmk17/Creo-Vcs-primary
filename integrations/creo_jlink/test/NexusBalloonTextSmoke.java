public final class NexusBalloonTextSmoke {
    private NexusBalloonTextSmoke() { }

    public static void main(String[] args) {
        String diameter = NexusDrawingExtractor.normalizeDiameterSymbol("(\001n\00211.6)\nWIRE DIA");
        if (!"(\u230011.6)\nWIRE DIA".equals(diameter)) throw new AssertionError(diameter);
        String text = NexusDrawingExtractor.normalizeDiameterSymbol("nominal ^An^B1.4");
        if (!"nominal \u23001.4".equals(text)) throw new AssertionError(text);
    }
}
