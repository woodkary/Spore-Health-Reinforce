package com.Harbinger.Spore.Core.utils.entityCollection;

import net.minecraft.world.entity.Entity;
import net.minecraftforge.event.TickEvent;

import java.util.Collection;
import java.util.function.Consumer;

public interface IEntityCollectionCleaner extends Runnable, Consumer<TickEvent.ServerTickEvent> {
    void requestClean(Collection<? extends Entity> entities);
    boolean isRunning();
    boolean isPending();
    void reset();
}
