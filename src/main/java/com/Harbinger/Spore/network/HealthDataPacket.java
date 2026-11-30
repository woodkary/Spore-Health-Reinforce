package com.Harbinger.Spore.network;

import com.Harbinger.Spore.Core.asmHooks.SporeEntityHeeaafastthManager;
import com.Harbinger.Spore.Core.asmHooks.SporeMaxHealth;
import com.Harbinger.Spore.Core.utils.HeasdalthUtil;
import com.Harbinger.Spore.Core.utils.SporeJudge;
import net.minecraft.client.Minecraft;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraftforge.network.NetworkEvent;

import java.util.function.Supplier;

/**
 * @author karywoodOyo
 */
public class HealthDataPacket {
    private final int entityId;
    private final float health;
    private final boolean invokeAll;
    private final SporeMaxHealth maximum;

    public HealthDataPacket(int entityId,float health,boolean invokeAll) {
        this(entityId, health, invokeAll, null);
    }

    public HealthDataPacket(int entityId, float health, boolean invokeAll, SporeMaxHealth maximum) {
        this.entityId = entityId;
        this.health = health;
        this.invokeAll = invokeAll;
        this.maximum = maximum;
    }

    // ✅ encode：写入多个实体数据
    public static void encode(HealthDataPacket msg, FriendlyByteBuf buf) {
        buf.writeInt(msg.entityId);
        buf.writeFloat(msg.health);
        buf.writeBoolean(msg.invokeAll);
        if (msg.maximum != null) {
            buf.writeNbt(msg.maximum.save());
        }
    }

    // ✅ decode：读取多个实体数据
    public static HealthDataPacket decode(FriendlyByteBuf buf) {
        int entityId = buf.readInt();
        float health = buf.readFloat();
        boolean invokeAll = buf.readBoolean();
        // Current-health-only messages use the original nine-byte payload.
        CompoundTag data = buf.isReadable() ? buf.readNbt() : null;
        SporeMaxHealth maximum = data == null ? null : SporeMaxHealth.load(data);
        return new HealthDataPacket(entityId, health, invokeAll, maximum);
    }

    // ✅ handle：循环更新客户端实体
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
        if (SporeJudge.isSporeEntity(entity)) {
            if (maximum != null) {
                SporeEntityHeeaafastthManager.INSTANCE.setMaxHealthLocal(entity, maximum);
            }
            SporeEntityHeeaafastthManager.INSTANCE.setHeeaafastthLocal(entity, health);
        } else {
            HeasdalthUtil.INSTANCE.hardSetHeeathtuthWithoutSync(entity, health, invokeAll);
        }
    }
}
