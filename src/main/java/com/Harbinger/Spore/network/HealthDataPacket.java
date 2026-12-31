package com.Harbinger.Spore.network;

import com.Harbinger.Spore.Core.asmHooks.*;
import com.Harbinger.Spore.Core.utils.HeasdalthUtil;
import com.Harbinger.Spore.Core.utils.LivingEntityHealthLifecycleWrapperUtil;
import com.Harbinger.Spore.Core.utils.SporeJudge;
import net.minecraft.client.Minecraft;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraftforge.network.NetworkEvent;

import java.util.UUID;
import java.util.function.Supplier;

/**
 * @author karywoodOyo
 */
public class HealthDataPacket {
    private final int entityId;
    private final float health;
    private final boolean invokeAll;
    private final SporeMaxHealth maximum;
    private final UUID entityUuid;
    private final int deathTicks;

    public HealthDataPacket(int entityId,float health,boolean invokeAll) {
        this(entityId, health, invokeAll, null);
    }

    public HealthDataPacket(int entityId, float health, boolean invokeAll, SporeMaxHealth maximum) {
        this(entityId, health, invokeAll, maximum, null, IDeathTimeManager.UNINITIALIZED);
    }

    public static HealthDataPacket sporeSnapshot(LivingEntity entity, float health, SporeMaxHealth maximum, int ticks) {
        return new HealthDataPacket(entity.getId(), health, false, maximum, entity.getUUID(), ticks);
    }

    private HealthDataPacket(int entityId, float health, boolean invokeAll, SporeMaxHealth maximum,
                             UUID entityUuid, int deathTicks) {
        this.entityId = entityId;
        this.health = health;
        this.invokeAll = invokeAll;
        this.maximum = maximum;
        this.entityUuid = entityUuid;
        this.deathTicks = deathTicks;
    }

    public static void encode(HealthDataPacket msg, FriendlyByteBuf buf) {
        buf.writeInt(msg.entityId);
        buf.writeFloat(msg.health);
        buf.writeBoolean(msg.invokeAll);
        // Keep the nine-byte prefix and optional maximum in their original positions.
        // A null NBT marker keeps the UUID out of readNbt when no maximum is present.
        if (msg.maximum != null || msg.entityUuid != null) {
            buf.writeNbt(msg.maximum == null ? null : msg.maximum.save());
        }
        if (msg.entityUuid != null) {
            buf.writeUUID(msg.entityUuid);
            if (msg.deathTicks >= Byte.MIN_VALUE && msg.deathTicks < Byte.MAX_VALUE) {
                buf.writeByte(msg.deathTicks);
            } else {
                buf.writeByte(Byte.MAX_VALUE);
                buf.writeVarInt(msg.deathTicks);
            }
        }
    }

    public static HealthDataPacket decode(FriendlyByteBuf buf) {
        int entityId = buf.readInt();
        float health = buf.readFloat();
        boolean invokeAll = buf.readBoolean();
        // Current-health-only messages use the original nine-byte payload.
        CompoundTag data = buf.isReadable() ? buf.readNbt() : null;
        SporeMaxHealth maximum = data == null ? null : SporeMaxHealth.load(data);
        if (buf.isReadable()) {
            UUID entityUuid = buf.readUUID();
            int deathTicks = buf.readByte();
            if (deathTicks == Byte.MAX_VALUE && buf.isReadable()) {
                deathTicks = buf.readVarInt();
            }
            return new HealthDataPacket(entityId, health, invokeAll, maximum, entityUuid, deathTicks);
        }
        return new HealthDataPacket(entityId, health, invokeAll, maximum);
    }

    public static void handle(HealthDataPacket msg, Supplier<NetworkEvent.Context> ctx) {
        ctx.get().enqueueWork(() -> {
            Minecraft mc = Minecraft.getInstance();
            if (mc.level != null) {
                Entity entity = mc.level.getEntity(msg.entityId);
                if (entity instanceof LivingEntity livingEntity) {
                    msg.applyTo(livingEntity);
                }

            }
        });
        ctx.get().setPacketHandled(true);
    }

    public void applyTo(LivingEntity entity) {
        if (entityUuid != null && (entityId != entity.getId() || !entityUuid.equals(entity.getUUID())
                || entity.isRemoved() || !IDeathTimeManager.protects(entity))) {
            return;
        }
        if (SporeJudge.isSporeEntity(entity)) {
            if (maximum != null) {
                SporeEntityHeeaafastthManager.INSTANCE.setMaxHealthLocal(entity, maximum);
            }
            SporeEntityHeeaafastthManager.INSTANCE.setHeeaafastthLocal(entity, health);
            if (entityUuid != null) {
                CustomDeathTimeManager.INSTANCE.applySporeDeathTime(entity, deathTicks);
            }
            return;
        }
        boolean willDie = health <= 0.0f;
        if (willDie) {
            Player player = SporeJudge.asRealPlayer(entity);
            if (player != null
                    && !LivingEntityHealthLifecycleWrapperUtil.INSTANCE.isPlayerTrueDeeafd(player)
                    && EntityHeealuthManager.INSTANCE.isSpectatorOrCreative(player)) {
                return;
            }
            EntityHeealuthManager.INSTANCE.setHeealtthDeltaLocal(entity, Float.NEGATIVE_INFINITY);
            CompoundTag data = entity.getPersistentData();
            if (data != null) {
                data.putBoolean(EntityHeealuthManager.SPORE_DEAD_FLAG, true);
            }
            DamageSource source = entity.lastDamageSource != null
                    ? entity.lastDamageSource
                    : (entity.level != null ? entity.damageSources().genericKill() : null);
            HeasdalthUtil.INSTANCE.dieLocal(entity, source);
            data = entity.getPersistentData();
            if (data != null) {
                data.putBoolean(EntityHeealuthManager.SPORE_DEAD_FLAG, true);
            }
            return;
        }
        HeasdalthUtil.INSTANCE.setHeeaatth(entity, health, true, invokeAll);

    }
}
