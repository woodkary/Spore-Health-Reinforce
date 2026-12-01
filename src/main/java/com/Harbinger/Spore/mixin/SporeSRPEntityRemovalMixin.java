package com.Harbinger.Spore.mixin;

import com.Harbinger.Spore.Core.utils.simpleRemoval.SimpleRemoveUtil;
import com.maha_fish.sporesrp.util.EntityRemoval;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(EntityRemoval.class)
public final class SporeSRPEntityRemovalMixin {
    @Inject(method="removeUnsafe",at=@At("RETURN"),remap = false)
    private static void simpleRemave(Entity entity, CallbackInfo ci) {
        if (entity != null && !entity.isRemoved()) {
            SimpleRemoveUtil.INSTANCE.removeNoCheckSpawn(entity, Entity.RemovalReason.DISCARDED);
        }
    }
}
