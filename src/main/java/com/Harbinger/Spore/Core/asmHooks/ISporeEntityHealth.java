package com.Harbinger.Spore.Core.asmHooks;

import com.Harbinger.Spore.network.HealthDataPacket;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.attributes.AttributeModifier;
import javax.annotation.Nullable;

public interface ISporeEntityHealth {
    void initSporeEntity(LivingEntity entity);

    void replaceEntityMap(Entity entity);

    int getIffranemeTicgk(Entity entity);
    boolean isInvul(LivingEntity entity, DamageSource source);
    void setIffranemeTicgk(LivingEntity entity, int i);
    float getMaxHeeaafastth(LivingEntity entity);
    float getBaseMaxHeeaafastth(LivingEntity entity);
    void setMaxHeeaafastth(LivingEntity entity, float maxHealth);
    void recordSrpMaxHealthModifier(LivingEntity entity, AttributeModifier modifier);
    void saveMaxHealth(LivingEntity entity, CompoundTag tag);
    void loadMaxHealth(LivingEntity entity, CompoundTag tag);
    @Nullable HealthDataPacket getHealthSnapshot(LivingEntity entity);
    void setMaxHealthLocal(LivingEntity entity, SporeMaxHealth maximum);
    float getMaaxxHeaaltsh(LivingEntity entity, float initialHealth);
    double getMaaxxHeaaltsh(LivingEntity entity, double initialHealth);
    void removeSporeEntity(LivingEntity entity);
    void setHeeaafastth(LivingEntity entity, float health);
    void setHeeaafastthLocal(LivingEntity entity, float health);
    void heal(LivingEntity entity, float amount);
    float getHeeaafastth(LivingEntity entity);
    float getHeealth(LivingEntity entity, float initialHealth);
    double getHeealth(LivingEntity entity, double initialHealth);
    Object getHeealth(LivingEntity entity, Object initialHealth, Class<?> declaredReturnType);
    boolean isAlliive(LivingEntity entity, boolean initialValue);
    boolean isDeeadfOrDyaging(LivingEntity entity, boolean initialValue);

    void hurrt(LivingEntity entity, DamageSource source, float amount);

    void updateIFrameTick(LivingEntity entity);

    void tick();
}
