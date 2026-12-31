package com.Harbinger.Spore.Core.entityStorages.retransform;

import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.entity.EntityLookup;
import net.minecraft.world.level.entity.EntitySectionStorage;
import net.minecraft.world.level.entity.EntityTickList;
import net.minecraft.world.level.entity.LevelEntityGetter;
import net.minecraft.world.level.entity.PersistentEntitySectionManager;
import net.minecraft.world.level.entity.TransientEntitySectionManager;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;

/** Direct read-only snapshots of explicit runtime entity-storage instance paths. */
public final class EntityStorageSnapshotCollector {
    private final EntityStorageTargets targets = new EntityStorageTargets();
    private final EntityStorageFields fields = new EntityStorageFields();

    public synchronized Set<Class<?>> capture(Object root, boolean client) {
        Set<Class<?>> classes = Collections.newSetFromMap(new IdentityHashMap<>());
        if (client) collectClient(root, classes);
        else if (root instanceof MinecraftServer server) collectServer(server, classes);
        return classes;
    }

    private void collectClient(Object client, Set<Class<?>> classes) {
        Class<?> minecraft = loadClientClass("net.minecraft.client.Minecraft");
        if (minecraft == null || !minecraft.isInstance(client)) return;
        targets.addInstanceClassChain(client, minecraft, classes);
        Class<?> clientLevel = loadClientClass("net.minecraft.client.multiplayer.ClientLevel");
        Object level = read(minecraft, client, "f_91073_", "level");
        if (clientLevel == null || !clientLevel.isInstance(level)) return;
        targets.addInstanceClassChain(level, Level.class, classes);
        targets.addInstanceClassChain(read(clientLevel, level, "f_171630_", "tickingEntities"), EntityTickList.class, classes);
        Object manager = read(clientLevel, level, "f_171631_", "entityStorage");
        targets.addInstanceClassChain(manager, TransientEntitySectionManager.class, classes);
        if (manager instanceof TransientEntitySectionManager<?>) {
            targets.addInstanceClassChain(read(TransientEntitySectionManager.class, manager, "f_157637_", "entityStorage"), EntityLookup.class, classes);
            targets.addInstanceClassChain(read(TransientEntitySectionManager.class, manager, "f_157638_", "sectionStorage"), EntitySectionStorage.class, classes);
            targets.addInstanceClassChain(read(TransientEntitySectionManager.class, manager, "f_157640_", "entityGetter"), LevelEntityGetter.class, classes);
        }
    }

    private void collectServer(MinecraftServer server, Set<Class<?>> classes) {
        targets.addInstanceClassChain(server, MinecraftServer.class, classes);
        List<ServerLevel> snapshot = snapshotServerLevels(server);
        for (ServerLevel level : snapshot) {
            try {
                collectServerLevel(level, classes);
            } catch (Throwable ignored) {
                // Read-only background scan tolerates concurrent level lifecycle changes.
            }
        }
    }

    private List<ServerLevel> snapshotServerLevels(MinecraftServer server) {
        List<ServerLevel> best = List.of();
        for (int attempt = 0; attempt < 2; attempt++) {
            List<ServerLevel> levels = new ArrayList<>();
            try {
                Iterable<ServerLevel> allLevels = server.getAllLevels();
                if (allLevels != null) {
                    for (ServerLevel level : allLevels) {
                        if (level != null) levels.add(level);
                    }
                }
                return levels;
            } catch (Throwable ignored) {
                if (levels.size() > best.size()) best = levels;
            }
        }
        return best;
    }

    private void collectServerLevel(ServerLevel level, Set<Class<?>> classes) {
        if (level == null) return;
        targets.addInstanceClassChain(level, Level.class, classes);
        targets.addInstanceClassChain(read(ServerLevel.class, level, "f_143243_", "entityTickList"), EntityTickList.class, classes);
        Object manager = read(ServerLevel.class, level, "f_143244_", "entityManager");
        targets.addInstanceClassChain(manager, PersistentEntitySectionManager.class, classes);
        if (manager instanceof PersistentEntitySectionManager<?>) {
            targets.addInstanceClassChain(read(PersistentEntitySectionManager.class, manager, "f_157494_", "visibleEntityStorage"), EntityLookup.class, classes);
            targets.addInstanceClassChain(read(PersistentEntitySectionManager.class, manager, "f_157495_", "sectionStorage"), EntitySectionStorage.class, classes);
            targets.addInstanceClassChain(read(PersistentEntitySectionManager.class, manager, "f_157496_", "entityGetter"), LevelEntityGetter.class, classes);
        }
        Object chunkSource = read(ServerLevel.class, level, "f_8547_", "chunkSource");
        if (chunkSource instanceof ServerChunkCache) {
            targets.addInstanceClassChain(read(ServerChunkCache.class, chunkSource, "f_8325_", "chunkMap"), ChunkMap.class, classes);
        }
    }

    public boolean hasClientWorld(Object client) {
        try {
            Class<?> minecraft = loadClientClass("net.minecraft.client.Minecraft");
            return minecraft != null && minecraft.isInstance(client) && read(minecraft, client, "f_91073_", "level") != null;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private Class<?> loadClientClass(String name) {
        try { return Class.forName(name, false, getClass().getClassLoader()); }
        catch (ClassNotFoundException | LinkageError ignored) { return null; }
    }

    private Object read(Class<?> owner, Object receiver, String... names) {
        try { return fields.read(owner, receiver, names); }
        catch (Throwable ignored) { return null; }
    }
}
