package com.Harbinger.Spore.Core.asmHooks;

import com.Harbinger.Spore.Core.agents.JVMTIPointerUtil;
import com.Harbinger.Spore.Core.utils.simpleRemoval.SimpleRemoveUtil;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.world.entity.Entity;

import java.util.function.Predicate;

/**
 * GAME-layer binder connecting {@link SporeIterableForEachHook} to
 * {@link SimpleRemoveUtil#INSTANCE}. Never referenced from SERVICE/BOOTSTRAP code so
 * Minecraft classes are never loaded early.
 */
public final class SporeIterableForEachGameBridge {
    private static final Predicate<Object> ENTITY_FILTER = SporeIterableForEachGameBridge::shouldFilterEntityElement;

    private SporeIterableForEachGameBridge() {
    }

    public static void installEntityFilter() {
        try {
            SporeIterableForEachHook.attachFilterHolder(JVMTIPointerUtil.getOrCreateSharedIterableFilterHolder());
        } catch (Throwable ignored) {
        }
        SporeIterableForEachHook.setEntityFilter(ENTITY_FILTER);
    }

    /**
     * Filters only {@link Entity} and {@link ChunkMap.TrackedEntity} elements via
     * {@link SimpleRemoveUtil#checkIsRemovedAndUpdate}. Plain {@link Integer}, {@link java.util.UUID},
     * {@code null}, and other non-entity elements are never filtered.
     */
    public static boolean shouldFilterEntityElement(Object value) {
        if (value == null) {
            return false;
        }
        if (value instanceof Entity entity) {
            return SimpleRemoveUtil.INSTANCE.checkIsRemovedAndUpdate(entity);
        }
        if (value instanceof ChunkMap.TrackedEntity tracked) {
            return tracked.serverEntity != null && SimpleRemoveUtil.INSTANCE.checkIsRemovedAndUpdate(tracked);
        }
        return false;
    }
}
