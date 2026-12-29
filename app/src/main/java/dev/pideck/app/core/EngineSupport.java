package dev.pideck.app.core;

/** ISA requirements shared by the catalog and the final native launch check. */
public final class EngineSupport {
    private EngineSupport() {}

    /** Empty means the device meets the minimum ISA for this bundled engine. */
    public static String unsupportedEngine(String flavor) {
        if (TarkhRuntime.FLAVOR.equals(flavor) || "prism".equals(flavor) || "nanbeige42".equals(flavor)) {
            return CpuProfile.missingDotFp16();
        }
        return "";
    }
}
