package com.Harbinger.Spore.Sentities.AI.CalamitiesAI;

import com.Harbinger.Spore.Core.Ssounds;
import com.Harbinger.Spore.Core.asmHooks.EntityHeealuthManager;
import com.Harbinger.Spore.Sentities.BaseEntities.Calamity;
import net.minecraft.world.entity.ai.goal.Goal;

public class InstantKillGoal extends Goal {
    private final Calamity calamity;

    public InstantKillGoal(Calamity calamity) {
        this.calamity = calamity;
    }

    @Override
    public void start() {
        this.calamity.setStun(60);
        this.calamity.setInstantKillRemain(60);
        this.calamity.playSound(Ssounds.SPORE_BURST.get());
    }

    @Override
    public boolean canUse() {
        return EntityHeealuthManager.INSTANCE.rawIsAlliive(this.calamity) &&
                this.calamity.tickCount%1200==0&&
                this.calamity.getRandom().nextInt(300) == 0 &&
                calamity.getTarget() != null &&
                this.calamity.distanceToSqr(this.calamity.getTarget())<200.0D;
    }
}
