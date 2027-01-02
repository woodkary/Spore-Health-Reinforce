package com.Harbinger.Spore.network;

import com.Harbinger.Spore.Client.ClearInventoryClient;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.fml.DistExecutor;
import net.minecraftforge.network.NetworkEvent;

import javax.annotation.Nullable;
import java.util.UUID;
import java.util.function.Supplier;

public record ClearInventoryPacket(@Nullable UUID targetPlayerUuid) {
    public ClearInventoryPacket(FriendlyByteBuf buffer) {
        this(buffer.readBoolean() ? buffer.readUUID() : null);
    }

    public void encode(FriendlyByteBuf buffer) {
        if (targetPlayerUuid != null) {
            buffer.writeBoolean(true);
            buffer.writeUUID(targetPlayerUuid);
        } else {
            buffer.writeBoolean(false);
        }
    }

    public static void handle(ClearInventoryPacket message, Supplier<NetworkEvent.Context> context) {
        DistExecutor.unsafeRunWhenOn(Dist.CLIENT, () -> () -> ClearInventoryClient.handle(message));
        context.get().setPacketHandled(true);
    }
}
