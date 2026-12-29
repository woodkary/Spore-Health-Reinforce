package com.Harbinger.Spore.Sitems.BaseWeapons;

import com.Harbinger.Spore.Core.utils.ClassReflectionUtil;
import com.Harbinger.Spore.Core.utils.ItemCooldownUtils;
import com.Harbinger.Spore.Core.utils.unremovableCollections.ISporeEntry;
import com.Harbinger.Spore.Core.utils.unremovableCollections.ISporeIterator;
import com.Harbinger.Spore.Core.utils.unremovableCollections.ISporeMap;
import com.Harbinger.Spore.Core.utils.unremovableCollections.SporeMapProxy;
import net.minecraft.network.protocol.game.ClientboundCooldownPacket;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Mth;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ServerItemCooldowns;

import java.util.HashMap;
import java.util.Map;

public final class ProtectedServerItemCooldowns extends ServerItemCooldowns implements ISporeItemCooldowns {
    private final ISporeMap<Item, CooldownInstance> cooldowns1= SporeMapProxy.newInstance(new HashMap<>());

    public ProtectedServerItemCooldowns(ServerPlayer p_43067_) {
        super(p_43067_);
    }

    @Override
    public boolean isOnCooldown(Item item) {
        return !(item instanceof IBlockableSwordItem) && this.getCooldownPercent(item, 0.0F) > 0.0F;
    }

    @Override
    public float getCooldownPercent(Item p_41522_, float p_41523_) {
        return p_41522_ instanceof IBlockableSwordItem?0.0f:superGetCooldownPercent(p_41522_, p_41523_);
    }
    private float superGetCooldownPercent(Item p_41522_, float p_41523_) {
        CooldownInstance $$2 = cooldowns1.get(p_41522_);
        if ($$2 != null) {
            float $$3 = (float)($$2.endTime - $$2.startTime);
            float $$4 = (float)$$2.endTime - ((float)this.tickCount + p_41523_);
            return Mth.clamp($$4 / $$3, 0.0F, 1.0F);
        } else {
            return 0.0F;
        }
    }

    @Override
    public void tick() {
        ++this.tickCount;
        if(++this.tickCount%200==0){
            ClassReflectionUtil.removeCachedReflectionData(ItemCooldownUtils.SERVER_ITEM_COOLDOWN_CLASS);
            ClassReflectionUtil.removeCachedReflectionData(ItemCooldownUtils.class);
        }
        if (!cooldowns1.isEmpty()) {
            ISporeIterator<Map.Entry<Item, CooldownInstance>> $$0 = (ISporeIterator<Map.Entry<Item, CooldownInstance>>) cooldowns1.entrySet().iterator();

            while($$0.hasNext()) {
                ISporeEntry<Item, CooldownInstance> $$1 = (ISporeEntry<Item, CooldownInstance>) $$0.next();
                if (($$1.getValue()).endTime <= this.tickCount) {
                    $$0.actualRemove();
                    this.onCooldownEnded($$1.getKey());
                }
            }
        }
    }

    @Override
    public void addCooldown(Item p_41525_, int p_41526_) {
        if(p_41525_ instanceof IBlockableSwordItem){
            return;
        }
        superAddCooldown(p_41525_, p_41526_);
    }
    private void superAddCooldown(Item p_41525_, int p_41526_) {
        cooldowns1.actualPut(p_41525_, new CooldownInstance(this.tickCount, this.tickCount + p_41526_));
        this.onCooldownStarted(p_41525_, p_41526_);
    }

    @Override
    public void removeCooldown(Item p_41528_) {
        superRemoveCooldown(p_41528_);
    }
    private void superRemoveCooldown(Item p_41528_) {
        cooldowns1.actualRemove(p_41528_);
        this.onCooldownEnded(p_41528_);
    }

    @Override
    public void onCooldownStarted(Item p_41529_, int p_41530_) {
        player.connection.send(new ClientboundCooldownPacket(p_41529_, p_41530_));
    }

    @Override
    public void onCooldownEnded(Item p_41531_) {
        player.connection.send(new ClientboundCooldownPacket(p_41531_, 0));
    }
}
