package com.Harbinger.Spore.Core.entityStorages;

import net.minecraft.world.level.entity.EntityAccess;
import net.minecraft.world.level.entity.EntityLookup;
import net.minecraft.world.level.entity.EntitySectionStorage;
import net.minecraft.world.level.entity.LevelEntityGetter;

/** Stable identity for ordinary and hidden getter wrappers. */
public interface ISporeEntityGetter<T extends EntityAccess> {
    LevelEntityGetter<T> sporeOwner();
    EntityLookup<T> sporeLookup();
    EntitySectionStorage<T> sporeSections();
    void sporeRebind(EntityLookup<T> lookup, EntitySectionStorage<T> sections);
}
