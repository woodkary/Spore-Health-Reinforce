package com.Harbinger.Spore.network;

import com.Harbinger.Spore.Spore;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerPlayer;
import net.minecraftforge.network.NetworkDirection;
import net.minecraftforge.network.NetworkRegistry;
import net.minecraftforge.network.PacketDistributor;
import net.minecraftforge.network.simple.SimpleChannel;
import net.minecraftforge.server.ServerLifecycleHooks;

public class WrapperPacketHandler {
    private static volatile SimpleChannel wrapperPacketChannel;
    private static boolean registered;

    private static SimpleChannel getOrCreateChannel() {
        SimpleChannel current = wrapperPacketChannel;
        if (current == null) {
            synchronized (WrapperPacketHandler.class) {
                current = wrapperPacketChannel;
                if (current == null) {
                    current = NetworkRegistry.ChannelBuilder
                            .named(new ResourceLocation(Spore.MODID, "wrapper"))
                            .serverAcceptedVersions((version) -> true)
                            .clientAcceptedVersions((version) -> true)
                            .networkProtocolVersion(() -> "1.0")
                            .simpleChannel();
                    wrapperPacketChannel = current;
                }
            }
        }
        return current;
    }

    public static synchronized void register() {
        if (registered) {
            return;
        }
        getOrCreateChannel().messageBuilder(WrapperPacket.class, ChannelIdHandler.getChannelId(), NetworkDirection.PLAY_TO_CLIENT)
                .encoder(WrapperPacket::encode)
                .decoder(WrapperPacket::new)
                .consumerMainThread(WrapperPacket::handle)
                .add();
        registered = true;
    }

    public static void sendToClient(WrapperPacket msg) {
        if (!Thread.currentThread().getName().contains("Render") && ServerLifecycleHooks.getCurrentServer() != null) {
            getOrCreateChannel().send(PacketDistributor.ALL.noArg(), msg);
        }
    }

    public static void sendToPlayer(ServerPlayer player, WrapperPacket msg) {
        if (player == null || player.connection == null) {
            return;
        }
        getOrCreateChannel().send(PacketDistributor.PLAYER.with(() -> player), msg);
    }
}
