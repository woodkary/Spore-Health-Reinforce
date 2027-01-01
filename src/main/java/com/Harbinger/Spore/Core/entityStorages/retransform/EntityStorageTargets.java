package com.Harbinger.Spore.Core.entityStorages.retransform;

import com.Harbinger.Spore.Core.utils.SporeClassFilter;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;

/** Initial-sweep matching and the separate, instance-bound runtime superclass chain. */
public final class EntityStorageTargets {
    public static final String ENTITY_SELECTOR_NAME = "net.minecraft.commands.arguments.selector.EntitySelector";
    public static final String ENTITY_ARGUMENT_NAME = "net.minecraft.commands.arguments.EntityArgument";
    public static final String MESSAGE_ARGUMENT_PART_NAME = "net.minecraft.commands.arguments.MessageArgument$Part";
    public static final String SCORE_HOLDER_SELECTOR_RESULT_NAME = "net.minecraft.commands.arguments.ScoreHolderArgument$SelectorResult";
    public static final String GAME_PROFILE_SELECTOR_RESULT_NAME = "net.minecraft.commands.arguments.GameProfileArgument$SelectorResult";
    public static final String ENTITY_DATA_SOURCE_NAME = "net.minecraft.network.chat.contents.EntityDataSource";
    public static final String SCORE_CONTENTS_NAME = "net.minecraft.network.chat.contents.ScoreContents";
    public static final String SELECTOR_CONTENTS_NAME = "net.minecraft.network.chat.contents.SelectorContents";
    public static final String ENTITY_LIST_COMMAND_NAME = "net.minecraftforge.server.command.EntityCommand$EntityListCommand";

    private static final List<String> COMMAND_ANCHOR_NAMES = List.of(
            ENTITY_SELECTOR_NAME,
            ENTITY_ARGUMENT_NAME,
            MESSAGE_ARGUMENT_PART_NAME,
            SCORE_HOLDER_SELECTOR_RESULT_NAME,
            GAME_PROFILE_SELECTOR_RESULT_NAME,
            ENTITY_DATA_SOURCE_NAME,
            SCORE_CONTENTS_NAME,
            SELECTOR_CONTENTS_NAME,
            ENTITY_LIST_COMMAND_NAME);

    private static final List<String> SELECTOR_SUBCLASS_BASE_NAMES = List.of(
            ENTITY_SELECTOR_NAME,
            ENTITY_ARGUMENT_NAME,
            MESSAGE_ARGUMENT_PART_NAME,
            SCORE_HOLDER_SELECTOR_RESULT_NAME,
            GAME_PROFILE_SELECTOR_RESULT_NAME,
            SCORE_CONTENTS_NAME,
            SELECTOR_CONTENTS_NAME);

    private final List<List<String>> groups = List.of(
            List.of("net.minecraft.util.ClassInstanceMultiMap", "net.minecraft.world.level.entity.EntitySection",
                    "net.minecraft.world.level.entity.EntitySectionStorage", "net.minecraft.world.level.entity.EntityLookup",
                    "net.minecraft.world.level.entity.LevelEntityGetter",
                    "net.minecraft.world.level.entity.LevelEntityGetterAdapter",
                    "net.minecraft.world.level.entity.EntityTickList"),
            List.of("net.minecraft.world.level.entity.PersistentEntitySectionManager",
                    "net.minecraft.world.level.entity.TransientEntitySectionManager", "net.minecraft.server.level.ChunkMap",
                    "net.minecraft.server.level.ChunkMap$TrackedEntity"),
            List.of("net.minecraft.world.level.Level", "net.minecraft.server.level.ServerLevel",
                    "net.minecraft.client.multiplayer.ClientLevel"),
            COMMAND_ANCHOR_NAMES,
            List.of("net.minecraft.server.MinecraftServer", "net.minecraft.client.Minecraft"));

    public static List<String> commandAnchorNames() {
        return COMMAND_ANCHOR_NAMES;
    }

    public static List<String> selectorSubclassBaseNames() {
        return SELECTOR_SUBCLASS_BASE_NAMES;
    }

    public void loadAnchors(ClassLoader loader, boolean client) {
        for (List<String> group : groups) for (String name : group) {
            if (!client && name.startsWith("net.minecraft.client.")) continue;
            try { Class.forName(name, false, loader); }
            catch (ClassNotFoundException | LinkageError ignored) { /* A missing side is not an initialized class. */ }
        }
    }

    public List<Class<?>> resolveAnchorClasses(ClassLoader loader, boolean client) {
        List<Class<?>> resolved = new java.util.ArrayList<>();
        for (List<String> group : groups) for (String name : group) {
            if (!client && name.startsWith("net.minecraft.client.")) continue;
            try {
                resolved.add(Class.forName(name, false, loader));
            } catch (ClassNotFoundException | LinkageError ignored) {
            }
        }
        return resolved;
    }

    public int group(Class<?> candidate) {
        if (candidate == null || candidate.isArray() || candidate.isPrimitive()) return -1;
        ArrayDeque<Class<?>> pending = new ArrayDeque<>();
        Set<Class<?>> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        pending.add(candidate);
        while (!pending.isEmpty()) {
            Class<?> type = pending.removeFirst();
            if (!seen.add(type)) continue;
            for (int i = 0; i < groups.size(); i++) if (groups.get(i).contains(type.getName())) return i;
            if (type.getSuperclass() != null) pending.add(type.getSuperclass());
            Collections.addAll(pending, type.getInterfaces());
        }
        return -1;
    }

    public void addInstanceClassChain(Object instance, Class<?> targetBase, Set<Class<?>> candidates) {
        if (instance == null || targetBase == null || !targetBase.isInstance(instance)) return;
        for (Class<?> type = instance.getClass(); type != null && type != Object.class; type = type.getSuperclass()) {
            if (!type.isInterface() && !type.isArray()
                    && !SporeClassFilter.isOwnInternalName(type.getName().replace('.', '/'))) {
                candidates.add(type);
            }
            // An own implementation is skipped, but does not hide its external superclass.
            if (type == targetBase) break;
        }
    }

    public boolean eligible(Class<?> type) {
        if (type == null || type.isArray() || type.isPrimitive() || type.getClassLoader() == null) return false;
        String name = type.getName().replace('.', '/');
        return !SporeClassFilter.isOwnInternalName(name) && !name.startsWith("java/")
                && !name.startsWith("javax/") && !name.startsWith("jdk/") && !name.startsWith("sun/")
                && !name.startsWith("com/sun/") && !name.startsWith("org/objectweb/asm/")
                && !name.startsWith("org/spongepowered/asm/");
    }
}
