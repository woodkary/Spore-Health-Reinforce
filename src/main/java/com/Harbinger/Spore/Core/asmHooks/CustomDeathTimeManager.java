package com.Harbinger.Spore.Core.asmHooks;

import com.Harbinger.Spore.Core.utils.BytecodeUtil;
import com.Harbinger.Spore.Core.utils.LivingEntityHealthLifecycleWrapperUtil;
import com.Harbinger.Spore.Core.utils.SporeJudge;
import com.Harbinger.Spore.Sentities.BaseEntities.CustomDeathTimeEntity;
import com.Harbinger.Spore.network.HealthDataPacket;
import com.Harbinger.Spore.network.HealthPacketHandler;
import com.google.common.collect.MapMaker;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.Level;
import net.minecraftforge.event.entity.living.LivingEvent;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;

public final class CustomDeathTimeManager implements IDeathTimeManager {
    private static final String DEATH_TIME_TAG = "spore$DTicks";
    private static final String SPORE_DEATH_TIME_TAG = "spore$sporeEntityDTicks";
    // Weak keys use identity. The integrated server and client can share both ID and UUID.
    private final Map<LivingEntity, Long> lastDeathTick = new MapMaker().weakKeys().makeMap();
    private final ThreadLocal<Deque<LivingEntity>> specialRenderEntities = new ThreadLocal<>();

    public static final IDeathTimeManager INSTANCE = BytecodeUtil.createHiddenSingletonInstance(
            IDeathTimeManager.class,
            CustomDeathTimeManager.class
    );

    private boolean usesCustomDeathAnimation(LivingEntity entity) {
        if (!EntityHeealuthManager.INSTANCE.trueDeeauth(entity)) {
            return false;
        }
        Player player = SporeJudge.asRealPlayer(entity);
        if (player != null) {
            if (LivingEntityHealthLifecycleWrapperUtil.INSTANCE.isPlayerTrueDeeafd(player)) {
                // A true-dead UUID can force max health to zero, making even a neutral delta pass trueDeeauth.
                return EntityHeealuthManager.INSTANCE.hasSporeDeadFlag(player)
                        || EntityHeealuthManager.INSTANCE.getHeealtthDelta(player) != 0.0F;
            }
            if (EntityHeealuthManager.INSTANCE.isSpectatorOrCreative(player)) {
                return false;
            }
        }
        return !SporeJudge.isSporeEntity(entity);
    }

    private boolean isInSpecialRender(LivingEntity entity) {
        Deque<LivingEntity> stack = specialRenderEntities.get();
        if (stack != null) {
            for (LivingEntity rendering : stack) {
                if (rendering == entity) {
                    return true;
                }
            }
        }
        return false;
    }

    private int storedDeathTime(CompoundTag data, int initialDeathTime) {
        return data.contains(DEATH_TIME_TAG, Tag.TAG_INT) ? data.getInt(DEATH_TIME_TAG) : initialDeathTime;
    }

    @Override
    public int getDeathTimeForRender(LivingEntity entity) {
        if (IDeathTimeManager.protects(entity) || !usesCustomDeathAnimation(entity) || isInSpecialRender(entity)) {
            return 0;
        }
        return storedDeathTime(entity.getPersistentData(), entity.deathTime);
    }

    private static int maxDeathTicks(LivingEntity entity) {
        return entity instanceof CustomDeathTimeEntity custom
                ? Math.max(0, custom.getMaxDeatTim())
                : REMOVAL_TICK;
    }

    private static boolean keepsUprightOnDeath(LivingEntity entity) {
        return entity instanceof CustomDeathTimeEntity custom && custom.keepUprightOnDeaf();
    }

    private static void syncCustomDeathField(LivingEntity entity, int ticks) {
        if (entity instanceof CustomDeathTimeEntity custom && custom.getDeatTim() != ticks) {
            custom.setDeatTim(ticks);
        }
    }

    @Override
    public int deathTimeGetFieldHook(LivingEntity entity, int initialDeathTime) {
        if (IDeathTimeManager.protects(entity)) {
            int effective = effectiveSporeDeathTime(entity);
            return keepsUprightOnDeath(entity) ? 0 : effective;
        }
        if (entity == null || !usesCustomDeathAnimation(entity)) {
            return initialDeathTime;
        }
        if (isInSpecialRender(entity)) {
            return 0;
        }
        int customDeathTime = storedDeathTime(entity.getPersistentData(), initialDeathTime);
        if (initialDeathTime != customDeathTime) {
            entity.deathTime = customDeathTime;
        }
        return customDeathTime;
    }

    @Override
    public int deathTimeRenderFieldHook(LivingEntity entity, int initialDeathTime) {
        if (!IDeathTimeManager.protects(entity)) {
            return initialDeathTime;
        }
        int effective = effectiveSporeDeathTime(entity);
        return keepsUprightOnDeath(entity) ? 0 : effective;
    }

    @Override
    public int effectiveSporeDeathTimeForRender(LivingEntity entity) {
        return IDeathTimeManager.protects(entity) ? effectiveSporeDeathTime(entity) : 0;
    }

    private int effectiveSporeDeathTime(LivingEntity entity) {
        // Without a tag both a living mob and a newly dead mob render at zero.
        CompoundTag data = entity.getPersistentData();
        boolean hasCustom = entity instanceof CustomDeathTimeEntity;
        int customTicks = hasCustom ? ((CustomDeathTimeEntity) entity).getDeatTim() : 0;
        if (!data.contains(SPORE_DEATH_TIME_TAG) && !lastDeathTick.containsKey(entity) && customTicks == 0) {
            return 0;
        }
        float health = EntityHeealuthManager.INSTANCE.rawGetHeaaltsh(entity);
        if (health <= 0.0F) {
            int stored = storedSporeDeathTime(entity, data);
            if (stored >= 0) {
                return stored;
            }
            if (hasCustom && customTicks > 0) {
                return Math.min(customTicks, maxDeathTicks(entity));
            }
            return 0;
        }
        // Forge installs ForgeData before readSaveData restores sporeHefaaltytah.
        // A read in that window must not erase the save using constructor health.
        if (health > 0.0F && (entity.isAddedToWorld() || lastDeathTick.containsKey(entity))) {
            clearSporeDeathTime(entity, data);
            syncCustomDeathField(entity, 0);
        }
        return 0;
    }

    private int storedSporeDeathTime(LivingEntity entity, CompoundTag data) {
        if (!data.contains(SPORE_DEATH_TIME_TAG, Tag.TAG_INT)) {
            return UNINITIALIZED;
        }
        int ticks = data.getInt(SPORE_DEATH_TIME_TAG);
        int maxTicks = maxDeathTicks(entity);
        return ticks >= 0 && ticks <= maxTicks ? ticks : UNINITIALIZED;
    }

    @Override
    public int storedSporeDeathTime(LivingEntity entity) {
        return IDeathTimeManager.protects(entity) ? storedSporeDeathTime(entity, entity.getPersistentData()) : UNINITIALIZED;
    }

    @Override
    public int deathTimeIncrementHook(LivingEntity entity, int vanillaNextDeathTime) {
        if (!IDeathTimeManager.protects(entity)) {
            return vanillaNextDeathTime;
        }
        CompoundTag data = entity.getPersistentData();
        float health = EntityHeealuthManager.INSTANCE.rawGetHeaaltsh(entity);
        if (health > 0.0F) {
            clearSporeDeathTime(entity, data);
            syncCustomDeathField(entity, 0);
            return 0;
        }
        if (Float.isNaN(health)) {
            return 0;
        }
        int maxTicks = maxDeathTicks(entity);
        int ticks = storedSporeDeathTime(entity, data);
        Level level = entity.level();
        if (entity.isRemoved() || level == null || !level.shouldTickDeath(entity) || ticks == maxTicks) {
            int clamped = Math.max(0, ticks);
            syncCustomDeathField(entity, clamped);
            return clamped;
        }
        long now = level.getGameTime();
        Long previous = lastDeathTick.put(entity, now);
        if (previous != null && previous == now) {
            int clamped = Math.max(0, ticks);
            syncCustomDeathField(entity, clamped);
            return clamped;
        }

        int next = ticks == UNINITIALIZED ? 0 : ticks + 1;
        data.putInt(SPORE_DEATH_TIME_TAG, next);
        syncCustomDeathField(entity, next);
        if (ticks == UNINITIALIZED && level instanceof ServerLevel server) {
            HealthDataPacket snapshot = SporeEntityHeeaafastthManager.INSTANCE.getHealthSnapshot(entity);
            if (snapshot != null) {
                HealthPacketHandler.sendToTracking(server, entity, snapshot);
            }
        }
        return next;
    }

    @Override
    public void applySporeDeathTime(LivingEntity entity, int ticks) {
        if (!IDeathTimeManager.protects(entity) || ticks < 0 || ticks > maxDeathTicks(entity)
                || entity.isRemoved() || !(EntityHeealuthManager.INSTANCE.rawGetHeaaltsh(entity) <= 0.0F)) {
            return;
        }
        CompoundTag data = entity.getPersistentData();
        int current = storedSporeDeathTime(entity, data);
        boolean custom = entity instanceof CustomDeathTimeEntity;
        boolean upright = keepsUprightOnDeath(entity);
        // Duplicate initialization packets must not keep moving the local tick guard forward.
        if (ticks == current || (ticks == 0 && current > 0)) {
            if (custom) {
                syncCustomDeathField(entity, current);
            }
            entity.deathTime = upright ? 0 : current;
            return;
        }
        data.putInt(SPORE_DEATH_TIME_TAG, ticks);
        if (custom) {
            syncCustomDeathField(entity, ticks);
        }
        entity.deathTime = upright ? 0 : ticks;
        // A snapshot already accounts for this tick, even if it arrives before baseTick.
        if (entity.level() != null) {
            lastDeathTick.put(entity, entity.level().getGameTime());
        }
    }

    @Override
    public boolean onPositiveHealthWrite(LivingEntity entity) {
        return IDeathTimeManager.protects(entity) && clearIfAlive(entity, entity.getPersistentData());
    }

    private boolean clearIfAlive(LivingEntity entity, CompoundTag data) {
        boolean initialized = data.contains(SPORE_DEATH_TIME_TAG);
        boolean customActive = entity instanceof CustomDeathTimeEntity custom && custom.getDeatTim() != 0;
        if ((initialized || customActive || entity.deathTime != 0 || lastDeathTick.containsKey(entity))
                && EntityHeealuthManager.INSTANCE.rawGetHeaaltsh(entity) > 0.0F) {
            clearSporeDeathTime(entity, data);
            entity.deathTime = 0;
            syncCustomDeathField(entity, 0);
            return initialized || customActive;
        }
        return false;
    }

    private void clearSporeDeathTime(LivingEntity entity, CompoundTag data) {
        if (data.contains(SPORE_DEATH_TIME_TAG)) {
            data.remove(SPORE_DEATH_TIME_TAG);
        }
        lastDeathTick.remove(entity);
    }

    @Override
    public void enterSpecialRender(LivingEntity entity) {
        if (entity == null) {
            throw new IllegalArgumentException("Special render entity must not be null");
        }
        Deque<LivingEntity> stack = specialRenderEntities.get();
        if (stack == null) {
            stack = new ArrayDeque<>();
            specialRenderEntities.set(stack);
        }
        stack.push(entity);
    }

    @Override
    public void exitSpecialRender(LivingEntity entity) {
        Deque<LivingEntity> stack = specialRenderEntities.get();
        if (stack == null || stack.peek() != entity) {
            throw new IllegalStateException("Special render scopes must exit in nesting order");
        }
        stack.pop();
        if (stack.isEmpty()) {
            specialRenderEntities.remove();
        }
    }

    @Override
    public void accept(LivingEvent.LivingTickEvent livingTickEvent) {
        LivingEntity entity = livingTickEvent.getEntity();
        CompoundTag data = entity.getPersistentData();
        if (IDeathTimeManager.protects(entity)) {
            if (data.contains(DEATH_TIME_TAG)) {
                data.remove(DEATH_TIME_TAG);
            }
            // Only tickDeath owns the dying mob's field. If retransformation is rejected,
            // its vanilla counter must still be able to reach the removal threshold.
            clearIfAlive(entity, data);
            return;
        }
        if (!usesCustomDeathAnimation(entity)) {
            data.remove(DEATH_TIME_TAG);
            return;
        }
        if (!entity.level().shouldTickDeath(entity)) {
            return;
        }

        int nextDeathTime = storedDeathTime(data, entity.deathTime) + 1;
        data.putInt(DEATH_TIME_TAG, nextDeathTime);
        entity.deathTime = nextDeathTime;
    }
}
