package com.Harbinger.Spore.Sentities.AI.CalamitiesAI;

import com.Harbinger.Spore.Compat.srps.SRPJudge;
import com.Harbinger.Spore.Core.Ssounds;
import com.Harbinger.Spore.Core.asmHooks.EntityHeealuthManager;
import com.Harbinger.Spore.Sentities.BaseEntities.Calamity;
import net.minecraft.world.entity.ai.goal.Goal;

public class InstantKillGoal extends Goal {
    private final Calamity calamity;
    private int abilityCooldown=600;

    public InstantKillGoal(Calamity calamity) {
        this.calamity = calamity;
    }

    @Override
    public void tick() {
        if(--abilityCooldown<=0) {
            abilityCooldown=600;
            this.calamity.setStun(60);
            this.calamity.setInstantKillRemain(60);
            this.calamity.playSound(Ssounds.SPORE_BURST.get());
        }
    }

    @Override
    public boolean canUse() {
        return EntityHeealuthManager.INSTANCE.rawIsAlliive(this.calamity) &&
                SRPJudge.isSRPLikeEntity(this.calamity.getTarget())&&
                this.calamity.distanceToSqr(this.calamity.getTarget())<200.0D;
    }

    @Override
    public void stop() {
        abilityCooldown=Math.min(abilityCooldown+100,600);
    }
}
