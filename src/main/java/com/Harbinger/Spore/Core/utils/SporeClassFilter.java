package com.Harbinger.Spore.Core.utils;

import java.util.Locale;

public final class SporeClassFilter {
    // These lowercase binary prefixes are inlined in the early Unsafe transformer.
    public static final String SPORE_PACKAGE_LOWER = "com.harbinger.spore.";
    public static final String SPORESRP_PACKAGE = "com.maha_fish.sporesrp.";
    private static final String SPORESRP_INTERNAL = SPORESRP_PACKAGE.replace('.', '/');

    private SporeClassFilter() {
    }

    public static boolean isOwnInternalName(String name) {
        return name != null && (name.startsWith("com/Harbinger/Spore/") || name.startsWith(SPORESRP_INTERNAL));
    }

    /**
     * Pure-JDK check determining whether a dynamically defined class (e.g. via
     * {@code ClassLoader.defineClass0} / {@code Lookup.defineHiddenClass}) should be inspected by
     * Spore's hidden-define transformation pipeline.
     *
     * <p>Unlike normal class loading, non-lambda hidden classes injected into {@code net/minecraft/*}
     * (such as {@code EraserPersistentEntitySectionManager}, {@code EraserTransientEntitySectionManager},
     * or hidden {@code LivingEntity} subclasses) MUST be inspected rather than skipped as vanilla.
     */
    public static boolean isInspectableHiddenDefineName(String name) {
        if (name == null || name.isEmpty()) {
            return false;
        }
        String internal = name.replace('.', '/');
        if (isOwnInternalName(internal)) {
            return false;
        }
        if (internal.startsWith("java/") || internal.startsWith("javax/")
                || internal.startsWith("jdk/") || internal.startsWith("sun/")
                || internal.startsWith("com/sun/")
                || internal.startsWith("org/objectweb/asm/")
                || internal.startsWith("org/spongepowered/")
                || internal.startsWith("cpw/mods/modlauncher/")) {
            return false;
        }
        if (!isBadModNamePure(internal)) {
            if (internal.startsWith("net/minecraft/")) {
                return !internal.contains("$$Lambda$") && !internal.contains("$$Lambda/");
            }
            return false;
        }
        return true;
    }

    /**
     * Pure-JDK (zero Minecraft linkage) check matching non-Spore, non-vanilla, non-whitelisted mod classes.
     * Shared by early transformers ({@code SporeUnsafePutTransformer}, {@code SporeHiddenDefineHookTransformer},
     * and early {@code defineClass0} interception) so MC-BOOTSTRAP never links {@code StackTraceUtil}.
     */
    public static boolean isBadModNamePure(String name) {
        if (name == null || name.isEmpty()) {
            return false;
        }
        String binary = name.replace('/', '.');
        String lower = binary.toLowerCase(Locale.ROOT);
        if (lower.startsWith(SPORE_PACKAGE_LOWER) || lower.startsWith(SPORESRP_PACKAGE)) {
            return false;
        }
        if (isVanillaOrFrameworkPure(binary) || isWhiteListedModPure(binary)) {
            return false;
        }
        return true;
    }

    private static boolean isVanillaOrFrameworkPure(String n) {
        if (n.startsWith("net.minecraft.")) {
            String s = n.substring(14);
            return !s.contains(".") || startsWithAny(s,
                    "advancements", "client", "commands", "core", "data", "gametest", "locale",
                    "nbt", "network", "obfuscate", "realms", "recipebook", "resources", "server",
                    "sounds", "stats", "tags", "util", "world");
        }
        if (n.startsWith("cpw.mods.")) {
            String s = n.substring(9);
            return !s.contains(".") || startsWithAny(s,
                    "cl", "jarhandling", "niofs", "util", "modlauncher", "bootstraplauncher");
        }
        return startsWithAny(n,
                "com.electronwill.", "com.google.", "com.mojang.", "com.sun.", "cpw.mods.",
                "io.netty.", "it.unimi.", "java.", "javax.", "jdk.", "joptsimple.",
                "net.minecraftforge.", "net.minecrell.", "org.antlr.", "org.apache.",
                "org.lwjgl.", "org.joml.", "org.objectweb.", "org.openjdk.",
                "org.slf4j.", "org.spongepowered.", "sun.");
    }

    private static boolean isWhiteListedModPure(String n) {
        return startsWithAny(n,
                "com.llamalad7.mixinextras.", "me.jellysquid.mods.sodium.", "net.irisshaders.iris.",
                "net.irisshaders.batchedentityrendering.", "dev.tr7zw.entityculling.",
                "net.raphimc.immediatelyfast.", "malte0811.ferritecore.", "software.bernie.geckolib.",
                "com.supermartijn642.fusion.", "com.supermartijn642.core.", "dev.architectury.",
                "top.theillusivec4.caelus.", "com.github.alexthe666.citadel.", "top.theillusivec4.curios.",
                "virtuoel.pehkui.", "dev.kosmx.playerAnim.", "optifine.", "net.optifine.",
                "mezz.jei.", "fi.dy.masa.tweakeroo", "oshi.", "io.github.flemmli97.mobbattle.");
    }

    private static boolean startsWithAny(String n, String... prefixes) {
        for (String p : prefixes) {
            if (n.startsWith(p)) {
                return true;
            }
        }
        return false;
    }
}
