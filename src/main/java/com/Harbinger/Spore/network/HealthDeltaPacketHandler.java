package com.Harbinger.Spore.network;

import com.Harbinger.Spore.Spore;
import net.minecraft.resources.ResourceLocation;
import net.minecraftforge.network.NetworkDirection;
import net.minecraftforge.network.NetworkRegistry;
import net.minecraftforge.network.PacketDistributor;
import net.minecraftforge.network.simple.SimpleChannel;
import net.minecraftforge.server.ServerLifecycleHooks;

public class HealthDeltaPacketHandler {
    private static volatile SimpleChannel entityHealthDeltaChannel;
    private static boolean registered;

    private static SimpleChannel getOrCreateChannel() {
        SimpleChannel current = entityHealthDeltaChannel;
        if (current == null) {
            synchronized (HealthDeltaPacketHandler.class) {
                current = entityHealthDeltaChannel;
                if (current == null) {
                    current = NetworkRegistry.ChannelBuilder
                            .named(new ResourceLocation(Spore.MODID, "healthdelta"))
                            .serverAcceptedVersions((version) -> true)
                            .clientAcceptedVersions((version) -> true)
                            .networkProtocolVersion(() -> "1.0")
                            .simpleChannel();
                    entityHealthDeltaChannel = current;
                }
            }
        }
        return current;
    }

    public static synchronized void register() {
        if (registered) {
            return;
        }
        getOrCreateChannel().messageBuilder(HealthDeltaPacket.class, ChannelIdHandler.getChannelId(), NetworkDirection.PLAY_TO_CLIENT).encoder(HealthDeltaPacket::encode).decoder(HealthDeltaPacket::new).consumerMainThread(HealthDeltaPacket::handle).add();
        registered = true;
    }
    public static void sendToClient(HealthDeltaPacket msg) {
        if (!Thread.currentThread().getName().contains("Render") && ServerLifecycleHooks.getCurrentServer() != null) {
            getOrCreateChannel().send(PacketDistributor.ALL.noArg(), msg);
        }
    }
}
