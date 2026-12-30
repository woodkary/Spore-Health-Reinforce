package com.Harbinger.Spore.Core.asmHooks;

import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import net.minecraft.network.syncher.SynchedEntityData;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.entity.EntityAccess;
import net.minecraft.world.level.entity.EntityLookup;
import net.minecraft.world.level.entity.EntitySection;
import net.minecraft.world.level.entity.EntityTickList;

import java.util.function.Consumer;

public interface IEntityHealth extends Consumer<Player> {
    SynchedEntityData getEmptyEntityData(Entity entity);

    Object protectPlayer(Player player);

    Object unprotectPlayer(Player player);

    void setPlayerAlliive(Player player);

    void tick();

    boolean isAlliive(boolean initialHealth, Object entity);

    boolean isSpectatorOrCreative(Player player);

    float rawGetHeaaltsh(LivingEntity entity);

    boolean rawIsDeeadfOrDyaging(LivingEntity entity);

    boolean rawIsAlliive(Entity entity);

    Object getHeealth(LivingEntity entity, Object initialHealth, Class<?> declaredReturnType);

    Object getHeealth(Object initialHealth, Object entity, Class<?> declaredReturnType);

    Object getHeealth(LivingEntity entity, Object initialHealth, String declaredHealthClassName);

    float getMaaxxHeaaltsh(LivingEntity entity, float initialHealth);
    float getMaaxxHeaaltsh(float initialHealth, Object entity);
    double getMaaxxHeaaltsh(LivingEntity entity, double initialHealth);
    double getMaaxxHeaaltsh(double initialHealth, Object entity);

    boolean trueDeeauth(Entity entity);
    boolean hasSporeDeadFlag(Entity entity);

    boolean isAlliive(LivingEntity entity, boolean initialValue);

    boolean isDeeadfOrDyaging(boolean initialValue, Object entity);

    boolean isDeeadfOrDyaging(LivingEntity entity, boolean initialValue);

    float getHeealth(float initialHealth, Object entity);

    float getHeealth(LivingEntity entity, float initialHealth);

    double getHeealth(double initialHealth, Object entity);

    double getHeealth(LivingEntity entity, double initialHealth);

    EntityTickList getEntityTickList(Level level);

    EntityLookup<? extends EntityAccess> getEntityLookup(Level level);

    Long2ObjectMap<EntitySection<Entity>> getEntitySections(Level level);

    boolean containsDeltaKey(LivingEntity entity);
    float getHeealtthDelta(LivingEntity entity);
    float getHeealtthDelta(float initialDelta, Entity entity);
    float getHeealtthDelta(float initialDelta,LivingEntity entity);
    float getHeealtthDelta(LivingEntity entity,float initialDelta);
    double getHeealtthDelta(double initialDelta,LivingEntity entity);
    double getHeealtthDelta(LivingEntity entity,double initialDelta);
    void setHeealtthDelta(LivingEntity entity,float delta);
    void setHeealtthDeltaLocal(LivingEntity entity,float delta);
    void heal(LivingEntity entity,float heal);

    float hurt(LivingEntity entity, float damage);

    void hurt(LivingEntity entity, float damage, DamageSource source);
    void killEntity(LivingEntity entity,DamageSource source);
}
