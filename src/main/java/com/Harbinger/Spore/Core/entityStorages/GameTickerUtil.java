package com.Harbinger.Spore.Core.entityStorages;

import com.Harbinger.Spore.Core.entityStorages.clientSide.SporeGameTickerClient;
import com.Harbinger.Spore.Core.entityStorages.serverSide.*;
import com.Harbinger.Spore.Core.utils.BytecodeUtil;
import com.Harbinger.Spore.Core.utils.KlassPointerUtil;
import net.minecraft.gametest.framework.GameTestServer;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.dedicated.DedicatedServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.world.level.entity.PersistentEntitySectionManager;
import net.minecraftforge.fml.loading.FMLEnvironment;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.server.ServerLifecycleHooks;

public final class GameTickerUtil implements IGameTicker {
    public static IGameTicker INSTANCE= BytecodeUtil.createHiddenSingletonInstance(IGameTicker.class,GameTickerUtil.class);
    public void replaceServer(MinecraftServer server) {
        Class<? extends MinecraftServer> serverClass = null;
        if(server.getClass() == DedicatedServer.class){
            serverClass= SporeDedicatedServer.CLASS;
        }else if(server.getClass() == GameTestServer.class){
            serverClass= SporeGameTestServer.CLASS;
        }else if(FMLEnvironment.dist == Dist.CLIENT) {
            new SporeGameTickerClient().replaceIntegratedServer(server);
        }

        if(serverClass!=null){
            KlassPointerUtil.INSTANCE.replaceClass(server,serverClass,"",0,0.0f);
        }
    }
    public void replaceClient(Object mc){
        if (FMLEnvironment.dist == Dist.CLIENT) new SporeGameTickerClient().replaceClient(mc);
    }
    @Override
    public void replaceServer(){
        MinecraftServer server = ServerLifecycleHooks.getCurrentServer();
        if (server == null && FMLEnvironment.dist == Dist.CLIENT) server = new SporeGameTickerClient().currentServer();
        if(server!=null){
            replaceServer(server);
        }
    }
    @Override
    public void replaceClient(){
        if (FMLEnvironment.dist == Dist.CLIENT) new SporeGameTickerClient().replaceClient();
    }
    @Override
    public void tickServer(MinecraftServer server) {
        for (ServerLevel level : server.getAllLevels()) {
            if(level.getClass() == ServerLevel.class) {
                KlassPointerUtil.INSTANCE.replaceClass(level, SporeServerLevel.levelClass, "", 0, 0.0f);
            }
            if(level.entityManager.getClass() == PersistentEntitySectionManager.class) {
                KlassPointerUtil.INSTANCE.replaceClass(level.entityManager, SporePersistentEntitySectionManager.managerClass, "", 0, 0.0f);
            }
            if(level.getChunkSource().chunkMap.getClass() == ChunkMap.class) {
                KlassPointerUtil.INSTANCE.replaceClass(level.getChunkSource().chunkMap, SporeChunkMap.chunkMapClass, "", 0, 0.0f);
            }
        }
    }

    @Override
    public void tickClient(Object client) {
        if (FMLEnvironment.dist == Dist.CLIENT) new SporeGameTickerClient().tickClient(client);
    }
}
