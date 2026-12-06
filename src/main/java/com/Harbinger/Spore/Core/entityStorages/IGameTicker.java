package com.Harbinger.Spore.Core.entityStorages;

import net.minecraft.server.MinecraftServer;

public interface IGameTicker {
    void replaceServer(MinecraftServer server);
    void replaceClient(Object mc);

    void replaceServer();

    void replaceClient();

    void tickServer(MinecraftServer server);
    void tickClient(Object client);
}
