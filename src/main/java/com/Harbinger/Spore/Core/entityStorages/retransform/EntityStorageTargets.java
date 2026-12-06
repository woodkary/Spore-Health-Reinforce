package com.Harbinger.Spore.Core.entityStorages.retransform;

import com.Harbinger.Spore.Core.utils.SporeClassFilter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;

/** Actual superclass/interface edges, never a name-only guess about a concrete implementation. */
public final class EntityStorageTargets {
    private final List<List<String>> groups = List.of(
            List.of("net.minecraft.util.ClassInstanceMultiMap", "net.minecraft.world.level.entity.EntitySection",
                    "net.minecraft.world.level.entity.EntitySectionStorage", "net.minecraft.world.level.entity.EntityLookup",
                    "net.minecraft.world.level.entity.LevelEntityGetter", "net.minecraft.world.level.entity.EntityTickList"),
            List.of("net.minecraft.world.level.entity.PersistentEntitySectionManager",
                    "net.minecraft.world.level.entity.TransientEntitySectionManager", "net.minecraft.server.level.ChunkMap",
                    "net.minecraft.server.level.ChunkMap$TrackedEntity"),
            List.of("net.minecraft.world.level.Level", "net.minecraft.server.level.ServerLevel",
                    "net.minecraft.client.multiplayer.ClientLevel"),
            List.of("net.minecraft.commands.arguments.selector.EntitySelector"),
            List.of("net.minecraft.server.MinecraftServer", "net.minecraft.client.Minecraft"));

    public void loadAnchors(ClassLoader loader, boolean client) {
        for (List<String> group : groups) for (String name : group) {
            if (!client && name.startsWith("net.minecraft.client.")) continue;
            try { Class.forName(name, false, loader); }
            catch (ClassNotFoundException | LinkageError ignored) { /* A missing side is not an initialized class. */ }
        }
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

    public List<Class<?>> externalHierarchy(Class<?> candidate) {
        List<Class<?>> result = new ArrayList<>();
        if (candidate == null) return result;
        ArrayDeque<Class<?>> pending = new ArrayDeque<>();
        Set<Class<?>> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        pending.add(candidate);
        while (!pending.isEmpty()) {
            Class<?> type = pending.removeFirst();
            if (!seen.add(type)) continue;
            if (eligible(type) && group(type) >= 0) result.add(type);
            // Own wrappers still lead to third-party superclasses and default-method interfaces.
            if (type.getSuperclass() != null) pending.add(type.getSuperclass());
            Collections.addAll(pending, type.getInterfaces());
        }
        return result;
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
