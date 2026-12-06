package com.Harbinger.Spore.Core.entityStorages.retransform;

import com.Harbinger.Spore.Core.entityStorages.GameTickerUtil;
import net.minecraft.server.MinecraftServer;
import net.minecraftforge.fml.loading.FMLEnvironment;
import net.minecraftforge.api.distmarker.Dist;
import java.util.function.BiConsumer;

/** Common-side dispatch never has a client class in its linkage. */
public final class EntityStorageGameTickAction implements BiConsumer<Object, Boolean> {
    @Override public void accept(Object receiver, Boolean client) {
        if (client) {
            if (FMLEnvironment.dist == Dist.CLIENT) GameTickerUtil.INSTANCE.tickClient(receiver);
        } else if (receiver instanceof MinecraftServer server) {
            GameTickerUtil.INSTANCE.tickServer(server);
        }
    }
}
