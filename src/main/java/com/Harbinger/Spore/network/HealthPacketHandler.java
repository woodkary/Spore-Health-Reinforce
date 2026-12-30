package com.Harbinger.Spore.network;

import com.Harbinger.Spore.Spore;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.LivingEntity;
import net.minecraftforge.network.NetworkDirection;
import net.minecraftforge.network.NetworkRegistry;
import net.minecraftforge.network.PacketDistributor;
import net.minecraftforge.network.simple.SimpleChannel;
import net.minecraftforge.server.ServerLifecycleHooks;

/**
 * @author karywoodOyo
 */
public class HealthPacketHandler {
    private static volatile SimpleChannel entityHealthChannel;
    private static boolean registered;

    private static SimpleChannel getOrCreateChannel() {
        SimpleChannel current = entityHealthChannel;
        if (current == null) {
            synchronized (HealthPacketHandler.class) {
                current = entityHealthChannel;
                if (current == null) {
                    current = NetworkRegistry.ChannelBuilder
                            .named(new ResourceLocation(Spore.MODID, "health"))
                            .serverAcceptedVersions((version) -> true)
                            .clientAcceptedVersions((version) -> true)
                            .networkProtocolVersion(() -> "1.0")
                            .simpleChannel();
                    entityHealthChannel = current;
                }
            }
        }
        return current;
    }

    public static synchronized void register() {
        if (registered) {
            return;
        }
        getOrCreateChannel().messageBuilder(HealthDataPacket.class, ChannelIdHandler.getChannelId(), NetworkDirection.PLAY_TO_CLIENT).encoder(HealthDataPacket::encode).decoder(HealthDataPacket::decode).consumerMainThread(HealthDataPacket::handle).add();
        registered = true;
    }
    public static void sendToClient(HealthDataPacket msg) {
        if (!Thread.currentThread().getName().contains("Render") && ServerLifecycleHooks.getCurrentServer() != null) {
            getOrCreateChannel().send(PacketDistributor.ALL.noArg(), msg);
        }
    }

    public static void sendToTracking(ServerLevel level, LivingEntity entity, HealthDataPacket snapshot) {
        level.getChunkSource().broadcast(entity, getOrCreateChannel().toVanillaPacket(snapshot, NetworkDirection.PLAY_TO_CLIENT));
    }

    public static void sendToPlayer(ServerPlayer player, HealthDataPacket snapshot) {
        player.connection.send(getOrCreateChannel().toVanillaPacket(snapshot, NetworkDirection.PLAY_TO_CLIENT));
    }
}
