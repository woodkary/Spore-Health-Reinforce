package com.Harbinger.Spore.Core.utils;

import java.util.Locale;
import java.util.Set;

public final class SporeClassFilter {
    // These lowercase binary prefixes are inlined in the early Unsafe transformer.
    public static final String SPORE_PACKAGE_LOWER = "com.harbinger.spore.";
    public static final String SPORESRP_PACKAGE = "com.maha_fish.sporesrp.";
    private static final String SPORESRP_INTERNAL = SPORESRP_PACKAGE.replace('.', '/');

    private static final String MINECRAFT_PREFIX = "net.minecraft.";
    private static final String CPW_MODS_PREFIX = "cpw.mods.";
    private static final String FORGE_PREFIX = "net.minecraftforge.";

    private static final Set<String> MINECRAFT_SUBPACKAGES = Set.of(
            "advancements", "client", "commands", "core", "data", "gametest", "locale",
            "nbt", "network", "obfuscate", "realms", "recipebook", "resources", "server",
            "sounds", "stats", "tags", "util", "world"
    );

    private static final Set<String> CPW_MODS_SUBPACKAGES = Set.of(
            "bootstraplauncher", "cl", "jarhandling", "modlauncher", "niofs", "util"
    );

    // Exhaustive Minecraft 1.20.1 Forge (47.x) runtime level-1 subpackages + dev/runtime srgutils.
    private static final Set<String> FORGE_SUBPACKAGES = Set.of(
            "accesstransformer", "api", "client", "common", "coremod", "data", "energy", "entity",
            "event", "eventbus", "fluids", "fml", "forge", "forgespi", "gametest", "internal",
            "items", "jarjar", "logging", "network", "registries", "resource", "server",
            "srgutils", "versions"
    );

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
     * or {@code net/minecraftforge/*} (such as {@code EraserPersistentEntitySectionManager},
     * {@code EraserTransientEntitySectionManager}, or hidden {@code LivingEntity} subclasses) MUST
     * be inspected rather than skipped as vanilla/Forge.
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
            if (internal.startsWith("net/minecraft/") || internal.startsWith("net/minecraftforge/")) {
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
        String binary = normalizeBinaryName(name);
        if (binary == null || binary.isEmpty()) {
            return false;
        }
        String lower = binary.toLowerCase(Locale.ROOT);
        if (lower.startsWith(SPORE_PACKAGE_LOWER) || lower.startsWith(SPORESRP_PACKAGE)) {
            return false;
        }
        if (isVanillaOrFrameworkPure(binary) || isWhiteListedModPure(binary)) {
            return false;
        }
        return true;
    }

    public static boolean isStrictMinecraftPackage(String name) {
        String binary = normalizeBinaryName(name);
        return matchesSubpackage(binary, MINECRAFT_PREFIX, MINECRAFT_SUBPACKAGES, true);
    }

    public static boolean isStrictCpwModsPackage(String name) {
        String binary = normalizeBinaryName(name);
        return matchesSubpackage(binary, CPW_MODS_PREFIX, CPW_MODS_SUBPACKAGES, false);
    }

    public static boolean isStrictForgePackage(String name) {
        String binary = normalizeBinaryName(name);
        return matchesSubpackage(binary, FORGE_PREFIX, FORGE_SUBPACKAGES, false);
    }

    public static boolean isVanillaOrFrameworkPure(String name) {
        String n = normalizeBinaryName(name);
        if (n == null || n.isEmpty()) {
            return false;
        }
        if (n.startsWith(MINECRAFT_PREFIX)) {
            return matchesSubpackage(n, MINECRAFT_PREFIX, MINECRAFT_SUBPACKAGES, true);
        }
        if (n.startsWith(CPW_MODS_PREFIX)) {
            return matchesSubpackage(n, CPW_MODS_PREFIX, CPW_MODS_SUBPACKAGES, false);
        }
        if (n.startsWith(FORGE_PREFIX)) {
            return matchesSubpackage(n, FORGE_PREFIX, FORGE_SUBPACKAGES, false);
        }
        return startsWithAny(n,
                "com.electronwill.", "com.google.", "com.mojang.", "com.sun.",
                "io.netty.", "it.unimi.", "java.", "javax.", "jdk.", "joptsimple.",
                "net.minecrell.", "org.antlr.", "org.apache.",
                "org.lwjgl.", "org.joml.", "org.objectweb.", "org.openjdk.",
                "org.slf4j.", "org.spongepowered.", "sun.");
    }

    public static boolean isWhiteListedModPure(String name) {
        String n = normalizeBinaryName(name);
        if (n == null || n.isEmpty()) {
            return false;
        }
        return startsWithAny(n,
                "com.llamalad7.mixinextras.", "me.jellysquid.mods.sodium.", "net.irisshaders.iris.",
                "net.irisshaders.batchedentityrendering.", "dev.tr7zw.entityculling.",
                "net.raphimc.immediatelyfast.", "malte0811.ferritecore.", "software.bernie.geckolib.",
                "com.supermartijn642.fusion.", "com.supermartijn642.core.", "dev.architectury.",
                "top.theillusivec4.caelus.", "com.github.alexthe666.citadel.", "top.theillusivec4.curios.",
                "virtuoel.pehkui.", "dev.kosmx.playerAnim.", "optifine.", "net.optifine.",
                "mezz.jei.", "fi.dy.masa.tweakeroo", "oshi.", "io.github.flemmli97.mobbattle.");
    }

    private static String normalizeBinaryName(String name) {
        if (name == null || name.isEmpty()) {
            return null;
        }
        String candidate = name;
        int lambdaIdx = candidate.indexOf("$$Lambda$");
        if (lambdaIdx < 0) {
            lambdaIdx = candidate.indexOf("$$Lambda/");
        }
        if (lambdaIdx >= 0) {
            int hexSlash = candidate.indexOf("/0x", lambdaIdx);
            if (hexSlash >= 0) {
                candidate = candidate.substring(0, hexSlash);
            } else {
                int hexPlus = candidate.indexOf("+0x", lambdaIdx);
                if (hexPlus >= 0) {
                    candidate = candidate.substring(0, hexPlus);
                }
            }
        }
        return candidate.indexOf('/') >= 0 ? candidate.replace('/', '.') : candidate;
    }

    private static boolean matchesSubpackage(String binaryName,
                                             String rootPrefix,
                                             Set<String> allowedSubpackages,
                                             boolean allowRootDirectClass) {
        if (binaryName == null || !binaryName.startsWith(rootPrefix)) {
            return false;
        }
        int prefixLen = rootPrefix.length();
        if (binaryName.length() <= prefixLen) {
            return false;
        }
        int nextDot = binaryName.indexOf('.', prefixLen);
        if (nextDot < 0) {
            return allowRootDirectClass;
        }
        if (nextDot == prefixLen || nextDot + 1 >= binaryName.length()) {
            return false;
        }
        String firstSegment = binaryName.substring(prefixLen, nextDot);
        return allowedSubpackages.contains(firstSegment);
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
