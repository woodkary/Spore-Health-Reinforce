package com.Harbinger.Spore.Core.entityStorages.clientSide;

import com.Harbinger.Spore.Core.entityStorages.serverSide.SporeIntegratedServer;
import com.Harbinger.Spore.Core.utils.KlassPointerUtil;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.entity.TransientEntitySectionManager;

/** Loaded only after a physical-client side check in the common ticker. */
public final class SporeGameTickerClient {
    public void replaceIntegratedServer(MinecraftServer server) {
        if (server.getClass() == IntegratedServer.class) {
            KlassPointerUtil.INSTANCE.replaceClass(server, SporeIntegratedServer.CLASS, "", 0, 0.0f);
        }
    }

    public MinecraftServer currentServer() { return Minecraft.getInstance().getSingleplayerServer(); }
    public void replaceClient() { replaceClient(Minecraft.getInstance()); }
    public void replaceClient(Object receiver) {
        if (receiver instanceof Minecraft client && client.getClass() == Minecraft.class) {
            KlassPointerUtil.INSTANCE.replaceClass(client, SporeMinecraftClient.MINECRAFT_CLASS, "", 0, 0.0f);
        }
    }

    public void tickClient(Object receiver) {
        if (!(receiver instanceof Minecraft client) || client.level == null) return;
        if (client.level.getClass() == ClientLevel.class) {
            KlassPointerUtil.INSTANCE.replaceClass(client.level, SporeClientLevel.clientLevelClass, "", 0, 0.0f);
        }
        if (client.level.entityStorage.getClass() == TransientEntitySectionManager.class) {
            KlassPointerUtil.INSTANCE.replaceClass(client.level.entityStorage,
                    SporeTransientEntitySectionManager.transientEntitySectionManagerClass, "", 0, 0.0f);
        }
    }
}
