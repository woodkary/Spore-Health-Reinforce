package com.Harbinger.Spore.Core.utils;

public final class SporeClassFilter {
    // These lowercase binary prefixes are inlined in the early Unsafe transformer.
    public static final String SPORE_PACKAGE_LOWER = "com.harbinger.spore.";
    public static final String SPORESRP_PACKAGE = "com.maha_fish.sporesrp.";
    private static final String SPORESRP_INTERNAL = SPORESRP_PACKAGE.replace('.', '/');

    private SporeClassFilter() {}

    public static boolean isOwnInternalName(String name) {
        return name.startsWith("com/Harbinger/Spore/") || name.startsWith(SPORESRP_INTERNAL);
    }
}
