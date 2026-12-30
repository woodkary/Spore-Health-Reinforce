package com.Harbinger.Spore.Core.utils;

import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;

public interface IHeasdalthUtil {
    void setHeeaatth(LivingEntity entity, float health);
    void setHeeaatth(LivingEntity entity, float health, boolean hard);
    void setHeeaatth(LivingEntity entity, float health, boolean hard, boolean invokeAll);
    void hardSetHeeathtuthWithoutSync(LivingEntity entity, float health, boolean invokeAll);

    boolean isHealthProxy(Object value);

    Object unwrapHealthProxy(Object value);

    boolean invokeAllHurtMethods(LivingEntity entity, DamageSource damageSource, float amount, float currentHealth);
    void die(LivingEntity target, DamageSource source);
    void dieLocal(LivingEntity target, DamageSource source);

    void createUnmodifiableEntityData(Entity entity);

    void createUnmodifiableEntityDataLocal(Entity entity);

    void genericDie(LivingEntity target, DamageSource source);
    float setHealthAdjuster(LivingEntity entity, float health);
}
