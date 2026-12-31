package com.Harbinger.Spore.Core.utils;

/**
 * Pure-data protected internal package prefixes shared by {@code InstrumentationImplTransformUtil},
 * {@code SporeEarlyTransformation}, {@code SporeMixinPlugin}, {@code LookupDefineClassGuard},
 * and native {@code jvmti_filter.c}.
 *
 * <p>Bootstrap discipline: this class MUST remain completely side-effect free (no hidden-class
 * bootstrap, no logging, no native bridge loading, no {@code ClassUtil}/{@code BytecodeUtil}
 * references) so early installation code can read the prefix list before any Spore core class
 * runs its static initializer.
 */
public final class SporeProtectedPrefixes {
    public static final String SPORE_PACKAGE_PREFIX = "com/Harbinger/Spore/";
    public static final String LIVING_ENTITY_INTERNAL = "net/minecraft/world/entity/LivingEntity";

    // Slash-separated prefixes baked into InstrumentationImpl.transform and passed identically to
    // native jvmti_filter.c. Rebuild/restart after editing.
    private static final String[] PACKAGE_PREFIXES = {
            SPORE_PACKAGE_PREFIX,
            LIVING_ENTITY_INTERNAL,
            "java/",
            "javax/",
            "jdk/",
            "sun/",
            "com/sun/",
            "com/ibm/",
            "org/objectweb/asm/",
            "org/spongepowered/",
            "cpw/mods/modlauncher/",
            "org/openjdk/"
    };

    private SporeProtectedPrefixes() {
    }

    public static String[] copy() {
        return PACKAGE_PREFIXES.clone();
    }
}
