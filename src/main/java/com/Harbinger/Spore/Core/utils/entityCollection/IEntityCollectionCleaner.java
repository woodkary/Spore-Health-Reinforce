package com.Harbinger.Spore.Core.utils.entityCollection;

import net.minecraft.world.entity.Entity;
import net.minecraftforge.event.TickEvent;

import java.util.Collection;
import java.util.function.Consumer;

public interface IEntityCollectionCleaner extends Runnable, Consumer<TickEvent.ServerTickEvent> {
    int CLEAR_COLLECTIONS = 1;
    int CLEAR_REFERENCES = 2;
    int CLEAR_BOTH = CLEAR_COLLECTIONS | CLEAR_REFERENCES;

    default void requestClean(Collection<? extends Entity> entities) {
        requestClean(entities, CLEAR_COLLECTIONS);
    }

    void requestClean(Collection<? extends Entity> entities, int mode);
    boolean isRunning();
    boolean isPending();
    void reset();
}
