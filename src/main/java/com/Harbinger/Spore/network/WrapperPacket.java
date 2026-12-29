package com.Harbinger.Spore.network;

import com.Harbinger.Spore.Core.utils.LivingEntityHealthLifecycleWrapperUtil;
import net.minecraft.client.Minecraft;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;
import net.minecraftforge.network.NetworkEvent;

import javax.annotation.Nullable;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Supplier;

public final class WrapperPacket {
    public static final int HEALTH_WRAPPER = 0;
    public static final int DEATH_WRAPPER = 1;
    public static final int DEATH_PLAYER_WRAPPER = 2;
    private static final Map<Integer, Consumer<Entity>> operations = Map.of(
            HEALTH_WRAPPER, LivingEntityHealthLifecycleWrapperUtil.INSTANCE::createWrapppperLocal,
            DEATH_WRAPPER, LivingEntityHealthLifecycleWrapperUtil.INSTANCE::createDeathWrapppperLocal
    );
    private static final Consumer<Entity> NO_OP = (entity) -> {};
    private final int entityId;
    private final int option;
    @Nullable
    private final UUID targetPlayerUuid;

    public WrapperPacket(int entityId, int option) {
        this(entityId, option, null);
    }

    public WrapperPacket(int entityId, int option, @Nullable UUID targetPlayerUuid) {
        this.entityId = entityId;
        this.option = option;
        this.targetPlayerUuid = targetPlayerUuid;
    }

    public WrapperPacket(FriendlyByteBuf buf) {
        this.entityId = buf.readInt();
        this.option = buf.readInt();
        this.targetPlayerUuid = buf.readBoolean() ? buf.readUUID() : null;
    }

    public void encode(FriendlyByteBuf buf) {
        buf.writeInt(entityId);
        buf.writeInt(option);
        if (targetPlayerUuid != null) {
            buf.writeBoolean(true);
            buf.writeUUID(targetPlayerUuid);
        } else {
            buf.writeBoolean(false);
        }
    }

    public int getEntityId() {
        return entityId;
    }

    public int getOption() {
        return option;
    }

    @Nullable
    public UUID getTargetPlayerUuid() {
        return targetPlayerUuid;
    }

    public boolean matchesPlayer(@Nullable Player player) {
        if (player == null) {
            return false;
        }
        if (targetPlayerUuid != null) {
            return targetPlayerUuid.equals(player.uuid);
        }
        return player.id == entityId;
    }

    public static void handle(WrapperPacket msg, Supplier<NetworkEvent.Context> ctx) {
        ctx.get().enqueueWork(() -> {
            Minecraft mc = Minecraft.getInstance();
            if (msg.option == DEATH_PLAYER_WRAPPER && mc.player != null) {
                if (msg.matchesPlayer(mc.player)) {
                    LivingEntityHealthLifecycleWrapperUtil.INSTANCE.slayPlayerLocal(mc.player);
                }
                return;
            }
            if (mc.level != null) {
                Entity entity = mc.level.getEntity(msg.entityId);
                if (entity != null) {
                    operations.getOrDefault(msg.option, NO_OP).accept(entity);
                }
            }
        });
        ctx.get().setPacketHandled(true);
    }
}
