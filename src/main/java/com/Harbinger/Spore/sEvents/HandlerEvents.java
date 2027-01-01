package com.Harbinger.Spore.sEvents;

import com.Harbinger.Spore.Client.HiddenScreens;
import com.Harbinger.Spore.Compat.srps.SRPJudge;
import com.Harbinger.Spore.Core.*;
import com.Harbinger.Spore.Core.asmHooks.EntityHeealuthManager;
import com.Harbinger.Spore.Core.asmHooks.MinecraftScreenHook;
import com.Harbinger.Spore.Core.asmHooks.MobGetTargetHook;
import com.Harbinger.Spore.Core.asmHooks.SporeEntityHeeaafastthManager;
import com.Harbinger.Spore.Core.utils.*;
import com.Harbinger.Spore.Core.utils.effects.SporeEffectsUtil;
import com.Harbinger.Spore.Core.utils.entityCollection.EntityCollectionCleaner;
import com.Harbinger.Spore.Core.utils.inventory.InventoryClasses;
import com.Harbinger.Spore.Core.utils.simpleRemoval.SimpleRemoveUtil;
import com.Harbinger.Spore.Damage.SdamageTypes;
import com.Harbinger.Spore.Effect.SetAblazeChances;
import com.Harbinger.Spore.ExtremelySusThings.*;
import com.Harbinger.Spore.ExtremelySusThings.Package.SongInitializingPacket;
import com.Harbinger.Spore.SBlockEntities.CDUBlockEntity;
import com.Harbinger.Spore.SBlockEntities.LivingStructureBlocks;
import com.Harbinger.Spore.Sentities.AI.TargetSameModGoal;
import com.Harbinger.Spore.Sentities.ArmorPersentageBypass;
import com.Harbinger.Spore.Sentities.BaseEntities.*;
import com.Harbinger.Spore.Sentities.BasicInfected.InfectedDrowned;
import com.Harbinger.Spore.Sentities.Calamities.*;
import com.Harbinger.Spore.Sentities.ChunkLoaderMob;
import com.Harbinger.Spore.Sentities.EvolvedInfected.Naiad;
import com.Harbinger.Spore.Sentities.EvolvedInfected.Protector;
import com.Harbinger.Spore.Sentities.EvolvedInfected.Scamper;
import com.Harbinger.Spore.Sentities.HitboxesForParts;
import com.Harbinger.Spore.Sentities.Matriarch.Matriarch;
import com.Harbinger.Spore.Sentities.Organoids.*;
import com.Harbinger.Spore.Sentities.Projectile.*;
import com.Harbinger.Spore.Sentities.Signal;
import com.Harbinger.Spore.Sentities.Utility.*;
import com.Harbinger.Spore.Sitems.BaseWeapons.*;
import com.Harbinger.Spore.Sitems.Guns.AbstractSporeGun;
import com.Harbinger.Spore.Sitems.PCI;
import com.Harbinger.Spore.Sitems.SporeHorseArmor;
import com.Harbinger.Spore.Spore;
import com.Harbinger.Spore.network.ClearInventoryPacket;
import com.Harbinger.Spore.network.HealthDataPacket;
import com.Harbinger.Spore.network.HealthPacketHandler;
import com.Harbinger.Spore.network.ResetRenderRequest;
import com.Harbinger.Spore.network.ResetRenderRequestHandler;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.BoolArgumentType;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.arguments.EntityArgument;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.players.PlayerList;
import net.minecraft.sounds.SoundSource;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.EntityTypeTags;
import net.minecraft.tags.TagKey;
import net.minecraft.util.Mth;
import net.minecraft.util.RandomSource;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.effect.MobEffect;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.*;
import net.minecraft.world.entity.ai.goal.AvoidEntityGoal;
import net.minecraft.world.entity.ai.goal.Goal;
import net.minecraft.world.entity.ai.goal.WrappedGoal;
import net.minecraft.world.entity.ai.goal.target.NearestAttackableTargetGoal;
import net.minecraft.world.entity.animal.horse.AbstractHorse;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.entity.projectile.Projectile;
import net.minecraft.world.entity.projectile.Snowball;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.enchantment.EnchantmentHelper;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.EntityHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraftforge.client.event.ScreenEvent;
import net.minecraftforge.common.util.FakePlayerFactory;
import net.minecraftforge.event.RegisterCommandsEvent;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.event.entity.*;
import net.minecraftforge.event.entity.EntityEvent;
import net.minecraftforge.event.entity.living.*;
import net.minecraftforge.event.entity.player.*;
import net.minecraftforge.event.level.ChunkEvent;
import net.minecraftforge.event.level.LevelEvent;
import net.minecraftforge.event.server.ServerStoppingEvent;
import net.minecraftforge.eventbus.api.Event;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.registries.ForgeRegistries;
import net.minecraftforge.registries.RegistryObject;

import java.util.*;
import java.util.function.Consumer;

@Mod.EventBusSubscriber(modid = Spore.MODID)
public class HandlerEvents {
    private static int tickCounter = 0;
    private static final int CHECK_INTERVAL = 1200; // 60 seconds
    private static int val;
    private static final Consumer<Player> setPlayerAlive=EntityHeealuthManager.INSTANCE;
    @SubscribeEvent
    public static void onServerTick(TickEvent.ServerTickEvent event) {
        if (event.phase == TickEvent.Phase.END) {
            ChunkLoaderHelper.tick();
        }
        if (event.phase != TickEvent.Phase.END) return;
        tickCounter++;
        if (tickCounter >= CHECK_INTERVAL) {
            MinecraftServer server = event.getServer();
            if (server != null && !SConfig.SERVER.dissableDespawnSystem.get()) {
                for (ServerLevel level : server.getAllLevels()) {
                    cleanUpMobs(level);
                }
            }
            tickCounter = 0;
        }
        int i = 20 * 60 * SConfig.SERVER.time_song_trigger.get();
        val++;
        if (val % i == 0){
            if (!SConfig.SERVER.ambient_song.get() || SConfig.SERVER.disable_system.get()){
                val = 0;
                return;
            }
            PlayerList players = event.getServer().getPlayerList();
            if (players.getPlayers().isEmpty()){
                return;
            }else {
                for (Player player : players.getPlayers()){
                    if (player instanceof ServerPlayer serverPlayer){
                        boolean postProto = !SporeSavedData.getHiveminds().isEmpty();
                        boolean matriarch = !MatriarchDataStorage.MATRIARCH_LIST.isEmpty();
                        SporePacketHandler.sendToClient(new SongInitializingPacket(-1,false,matriarch ? 2 : postProto ? 1 : 0),serverPlayer);
                    }
                }
            }
            val = 0;
        }
    }

    private static void cleanUpMobs(ServerLevel level) {
        List<Infected> infected = new ArrayList<>();
        List<Projectile> projectileExcess = new ArrayList<>();
        List<EvolvedInfected> evolved = new ArrayList<>();
        List<Hyper> hyper = new ArrayList<>();
        List<Organoid> organoid = new ArrayList<>();
        List<ScentEntity> scent = new ArrayList<>();
        List<Fungoid> fungoid = new ArrayList<>();

        for (Entity entity : level.getAllEntities()) {
            if (!SConfig.SERVER.despawn_blacklist.get().contains(entity.getEncodeId()) &&
                    !entity.hasCustomName()) {

                if (entity instanceof Organoid o) organoid.add(o);
                else if (entity instanceof EvolvedInfected e) evolved.add(e);
                else if (entity instanceof Hyper h) hyper.add(h);
                else if (entity instanceof ScentEntity s) scent.add(s);
                else if (entity instanceof Infected i) infected.add(i);
                else if (entity instanceof Fungoid i) fungoid.add(i);
                else if (entity instanceof AcidBall i) projectileExcess.add(i);
                else if (entity instanceof BileProjectile i) projectileExcess.add(i);
                else if (entity instanceof StingerProjectile i) projectileExcess.add(i);
                else if (entity instanceof Vomit i) projectileExcess.add(i);
                else if (entity instanceof FleshBomb i) projectileExcess.add(i);
                else if (entity instanceof VomitUsurperBall i) projectileExcess.add(i);

            }
        }

        despawnExcess(level, infected, SConfig.SERVER.max_infected_cap.get());
        despawnExcess(level, evolved, SConfig.SERVER.max_evolved_cap.get());
        despawnExcess(level, hyper, SConfig.SERVER.max_hyper_cap.get());
        despawnExcess(level, organoid, SConfig.SERVER.max_organoid_cap.get());
        despawnExcess(level, scent, SConfig.SERVER.max_scent_cap.get());
        despawnExcess(level, fungoid, SConfig.SERVER.max_fungoid_cap.get());
        despawnExcess(level, projectileExcess, 100);
    }

    private static <T extends Entity> void despawnExcess(ServerLevel level, List<T> entities, int cap) {
        if (entities.size() <= cap) return;
        int toRemove = entities.size() - cap;
        int despawns = 0;
        List<ServerPlayer> players = level.getPlayers(p -> true);

        if (players.isEmpty()) {
            for (int i = 0; i < toRemove; i++) {
                T entity = entities.get(i);
                entity.discard();
                despawns++;
            }
        } else {
            Map<T, Double> nearestPlayerDistances = new IdentityHashMap<>(entities.size());
            for (T entity : entities) {
                double nearestDistance = Double.MAX_VALUE;
                for (ServerPlayer player : players) {
                    nearestDistance = Math.min(nearestDistance, entity.distanceToSqr(player));
                }
                nearestPlayerDistances.put(entity, nearestDistance);
            }
            entities.sort(Comparator.comparingDouble(nearestPlayerDistances::get).reversed());
            for (int i = 0; i < toRemove; i++) {
                T entity = entities.get(i);
                entity.discard();
                despawns++;
            }
        }
        List<Proto> protos = SporeSavedData.getHiveminds();
        for (Proto proto : protos){
            if (proto.getDormant()){
                proto.addBiomass(despawns);
            }
        }
    }
    @SubscribeEvent
    public static void onWorldLoad(LevelEvent.Load event) {
        if (event.getLevel() instanceof ServerLevel level) {
            MatriarchDataStorage.getDataLocation(level);
            SporeSavedData data = SporeSavedData.get(level);
            for (ChunkLoadRequest request : data.getRequests()) {
                if (request.isExpired() || !request.getDimensionKey().equals(level.dimension())) {
                    data.removeRequest(request.getRequestID());
                    continue;
                }
                if (ChunkLoaderHelper.containsRequest(request.getRequestID())) {
                    continue;
                }
                ChunkLoaderHelper.ACTIVE_REQUESTS.put(request.getRequestID(), request);
                for (ChunkPos pos : request.getChunkPositionsToLoad()) {
                    ChunkLoaderHelper.forceChunk(level, pos);
                }
            }
        }
    }

    @SubscribeEvent
    public static void onChunkLoad(ChunkEvent.Load event) {
        if (!(event.getLevel() instanceof ServerLevel level)){
            return;
        }
        MatriarchDataStorage dataStorage = MatriarchDataStorage.getDataLocation(level);
        if (!dataStorage.getGlobalCull()){
            return;
        }
        if (level.isClientSide()) return;
        ChunkPos chunkPos = event.getChunk().getPos();
        int minX = chunkPos.getMinBlockX();
        int minZ = chunkPos.getMinBlockZ();
        int maxX = minX + 15;
        int maxZ = minZ + 15;

        AABB box = new AABB(
                minX, level.getMinBuildHeight(), minZ,
                maxX + 1, level.getMaxBuildHeight(), maxZ + 1
        );
        List<UtilityEntity> entities = event.getLevel().getEntitiesOfClass(UtilityEntity.class,box);
        for (UtilityEntity entity : entities){
            if (entity.hasCustomName()){
                continue;
            }
            if (Math.random() < 0.1 && entity instanceof Infected){
                level.setBlock(entity.getOnPos().above(), Sblocks.REMAINS.get().defaultBlockState(),3);
            }
            entity.remove(Entity.RemovalReason.DISCARDED);
        }
    }

    @SubscribeEvent
    public static void onServerStopping(ServerStoppingEvent event) {
        EntityCollectionCleaner.INSTANCE.reset();
        ChunkLoaderHelper.clearRuntimeRequests();
        SporeSavedData.clearRuntimeEntityReferences();
    }

    @SubscribeEvent
    public static void onStartTracking(PlayerEvent.StartTracking event) {
        if (event.getEntity() instanceof ServerPlayer player && event.getTarget() instanceof LivingEntity entity
                && SporeJudge.isSporeEntity(entity)) {
            HealthDataPacket snapshot = SporeEntityHeeaafastthManager.INSTANCE.getHealthSnapshot(entity);
            if (snapshot != null) {
                HealthPacketHandler.sendToPlayer(player, snapshot);
            }
        }
    }

    @SubscribeEvent
    public static void onLivingSpawned(EntityJoinLevelEvent event) {
        if (event != null && event.getEntity() != null) {
            if (event.getEntity() instanceof Protector protector && event.getLevel() instanceof ServerLevel){
                SporeSavedData.addProtector(protector);
            }
            if (event.getEntity() instanceof Proto proto && event.getLevel() instanceof ServerLevel){
                SporeSavedData.addProto(proto);
            }
            if(event.getLevel() instanceof ServerLevel&&
                    event.getEntity() instanceof Mob mob&&
                    MobGetTargetHook.INSTANCE.isSelfTarrget(mob) &&
                    findGoal(mob, TargetSameModGoal.class)==null){
                mob.targetSelector.addGoal(0, new TargetSameModGoal(mob));
            }
            if (event.getEntity() instanceof PathfinderMob mob){

                for (String string : SConfig.SERVER.attack.get()){
                    if (string.endsWith(":")){
                        String[] mod = string.split(":");
                        String[] iterations = mob.getEncodeId().split(":");
                        if (Objects.equals(mod[0], iterations[0])){
                            mob.targetSelector.addGoal(3, new NearestAttackableTargetGoal<>(mob, Infected.class, false));
                            mob.targetSelector.addGoal(3, new NearestAttackableTargetGoal<>(mob, Calamity.class, false));
                            mob.targetSelector.addGoal(3, new NearestAttackableTargetGoal<>(mob, Organoid.class, false));
                        }
                    }else{
                        if (SConfig.SERVER.attack.get().contains(mob.getEncodeId())){
                            mob.targetSelector.addGoal(3, new NearestAttackableTargetGoal<>(mob, Infected.class, false));
                            mob.targetSelector.addGoal(3, new NearestAttackableTargetGoal<>(mob, Calamity.class, false));
                            mob.targetSelector.addGoal(3, new NearestAttackableTargetGoal<>(mob, Organoid.class, false));
                        }
                    }
                }
                for (String string : SConfig.SERVER.flee.get()){
                    if (string.endsWith(":")){
                        String[] mod = string.split(":");
                        String[] iterations = mob.getEncodeId().split(":");
                        if (Objects.equals(mod[0], iterations[0])){
                            mob.goalSelector.addGoal(4, new AvoidEntityGoal<>(mob, Infected.class, 6.0F, 1.0D, 0.9D));
                            mob.goalSelector.addGoal(4, new AvoidEntityGoal<>(mob, UtilityEntity.class, 8.0F, 1.0D, 0.9D));
                        }
                    }else{
                        if (SConfig.SERVER.flee.get().contains(mob.getEncodeId())){
                            mob.goalSelector.addGoal(4, new AvoidEntityGoal<>(mob, Infected.class, 6.0F, 1.0D, 0.9D));
                            mob.goalSelector.addGoal(4, new AvoidEntityGoal<>(mob, UtilityEntity.class, 8.0F, 1.0D, 0.9D));

                        }
                    }
                }
            }
        }
    }

    private static boolean forceKillEntity(Entity entity, Player player) {
        if (entity == null) {
            return false;
        }
        if (entity instanceof LivingEntity livingEntity) {
            if (SporeJudge.isSporeEntity(livingEntity)) {
                SporeEntityHeeaafastthManager.INSTANCE.setHeeaafastth(livingEntity, 0.0f);
                if (livingEntity instanceof IFakeDataHealthEntity fake) {
                    fake.setDefault0HllealthDelta(0.0f);
                    livingEntity.entityData.set(LivingEntity.DATA_HEALTH_ID, 0.0f);
                }
                return EntityHeealuthManager.INSTANCE.rawGetHeaaltsh(livingEntity) <= 0.0f;
            }
            DamageSource source = livingEntity.damageSources().cactus();
            EntityHeealuthManager.INSTANCE.hurt(livingEntity, Float.POSITIVE_INFINITY, source);
            EntityHeealuthManager.INSTANCE.killEntity(livingEntity, source);
            return EntityHeealuthManager.INSTANCE.rawGetHeaaltsh(livingEntity) <= 0.0f;
        }

        entity.remove(Entity.RemovalReason.DISCARDED);
        return entity.isRemoved();
    }

    private static int clearServerPlayerInventory(ServerPlayer player) {
        int removed = InventoryClasses.clearInventoryAndProtections(player);
        if (removed < 0) {
            return -1;
        }
        if (player.connection != null) {
            SporePacketHandler.sendToClient(new ClearInventoryPacket(player.getUUID()), player);
            if (player.inventoryMenu != null) {
                if (player.level() != null && player.level().getServer() != null) {
                    player.inventoryMenu.slotsChanged(player.getInventory());
                }
                player.inventoryMenu.broadcastFullState();
            }
            if (player.containerMenu != null && player.containerMenu != player.inventoryMenu) {
                player.containerMenu.broadcastFullState();
            }
        }
        return removed;
    }

    private static int executeClearInventoryCommand(CommandSourceStack source, Collection<ServerPlayer> targets) {
        int clearedPlayers = 0;
        int totalRemovedItems = 0;
        for (ServerPlayer target : targets) {
            int removed = clearServerPlayerInventory(target);
            if (removed >= 0) {
                clearedPlayers++;
                totalRemovedItems += removed;
            }
        }
        int finalClearedPlayers = clearedPlayers;
        int finalTotalPlayers = targets.size();
        int finalRemovedItems = totalRemovedItems;
        source.sendSuccess(
                () -> Component.literal("clear_inventory 执行完成: 已清空 " + finalClearedPlayers + "/" + finalTotalPlayers + " 名玩家，共移除 " + finalRemovedItems + " 个物品"),
                true
        );
        return finalClearedPlayers;
    }

    @SubscribeEvent
    public static void Command(RegisterCommandsEvent event){
        CommandDispatcher<CommandSourceStack> dispatcher = event.getDispatcher();
        dispatcher.register(Commands.literal(Spore.MODID+":force_kill")
                .requires(source -> source.hasPermission(2))
                .then(Commands.argument("targets", EntityArgument.entities())
                        .executes(ctx -> {
                            Collection<? extends Entity> targets = new ArrayList<>(EntityArgument.getEntities(ctx, "targets"));
                            Player player = ctx.getSource().getEntity() instanceof Player p ? p : null;
                            targets.remove(player);
                            int killed = 0;
                            for (Entity entity : targets) {
                                if (forceKillEntity(entity, player)) {
                                    killed++;
                                }
                            }
                            int total = targets.size();
                            int finalKilled = killed;
                            ctx.getSource().sendSuccess(
                                    () -> Component.literal("force_kill 执行完成: " + finalKilled + "/" + total),
                                    true
                            );
                            return killed;
                        }))
        );
        dispatcher.register(Commands.literal(Spore.MODID+":force_remove")
                .requires(source -> source.hasPermission(2))
                .then(Commands.argument("targets", EntityArgument.entities())
                        .executes(ctx -> {
                            Collection<? extends Entity> targets = new ArrayList<>(EntityArgument.getEntities(ctx, "targets"));
                            Player player = ctx.getSource().getEntity() instanceof Player p ? p : null;
                            targets.remove(player);
                            int removed = 0;
                            for (Entity entity : targets) {
                                if (SimpleRemoveUtil.INSTANCE.remove(entity, Entity.RemovalReason.CHANGED_DIMENSION)) {
                                    BossEventUtil.INSTANCE.disableBossEvent(entity);
                                    removed++;
                                }
                            }
                            int total = targets.size();
                            int finalRemoved = removed;
                            ctx.getSource().sendSuccess(
                                    () -> Component.literal("force_remove 执行完成: " + finalRemoved + "/" + total),
                                    true
                            );
                            return removed;
                        }))
        );
        dispatcher.register(Commands.literal(Spore.MODID+":force_remove_all")
                .requires(source -> source.hasPermission(2))
                .executes(ctx -> {
                    Collection<? extends Entity> targets = SimpleRemoveUtil.INSTANCE.getAllEntities(ctx.getSource().getLevel(), SporeJudge::isRealPlayer);
                    int removed = 0;
                    for (Entity entity : targets) {
                        if (SimpleRemoveUtil.INSTANCE.remove(entity, Entity.RemovalReason.CHANGED_DIMENSION)) {
                            BossEventUtil.INSTANCE.disableBossEvent(entity);
                            removed++;
                        }
                    }
                    int total = targets.size();
                    int finalRemoved = removed;
                    ctx.getSource().sendSuccess(
                            () -> Component.literal("force_remove_all 执行完成: " + finalRemoved + "/" + total),
                            true
                    );
                    ResetRenderRequestHandler.sendToClient(new ResetRenderRequest());
                    return removed;
                })
        );
        dispatcher.register(Commands.literal(Spore.MODID + ":clear_inventory")
                .requires(source -> source.hasPermission(2))
                .executes(ctx -> executeClearInventoryCommand(
                        ctx.getSource(),
                        Collections.singleton(ctx.getSource().getPlayerOrException())
                ))
                .then(Commands.argument("targets", EntityArgument.players())
                        .executes(ctx -> executeClearInventoryCommand(
                                ctx.getSource(),
                                EntityArgument.getPlayers(ctx, "targets")
                        )))
        );
        dispatcher.register(Commands.literal(Spore.MODID+":enable_light")
                .requires(source -> source.hasPermission(2))
                .then(Commands.argument("light", BoolArgumentType.bool())
                        .executes(ctx -> {
                            boolean value = BoolArgumentType.getBool(ctx, "light");
                            SporeSavedData.get(ctx.getSource().getLevel()).setCasingLightAllowed(value);
                            ctx.getSource().sendSuccess(
                                    () -> Component.literal("proto casing light has " + (value ? "enabled" : "disabled") + "."),
                                    true
                            );
                            return 1;
                        }))
        );
        dispatcher.register(Commands.literal(Spore.MODID+":set_target_self_entities")
                .requires(source -> source.hasPermission(2))
                .then(Commands.argument("targets", EntityArgument.entities())
                        .executes(ctx -> {
                            Collection<? extends Entity> targets = new ArrayList<>(EntityArgument.getEntities(ctx, "targets"));
                            int count = 0;
                            for (Entity entity : targets) {
                                if (entity instanceof Mob mob&&
                                        !SporeJudge.isSporeEntity(mob)) {
                                    boolean isFirstRegister=false;
                                    if(!MobGetTargetHook.INSTANCE.isSelfTarrget(mob)){
                                        isFirstRegister=true;
                                        MobGetTargetHook.INSTANCE.putSelfTarrget(mob);
                                    }
                                    if(isFirstRegister||findGoal(mob, TargetSameModGoal.class)==null){
                                        mob.targetSelector.addGoal(0,new TargetSameModGoal(mob));
                                    }
                                    count++;
                                }
                            }
                            return count;
                        }))
        );
        dispatcher.register(Commands.literal(Spore.MODID+":set_area")
                .executes(arguments -> {
                    ServerLevel world = arguments.getSource().getLevel();
                    int x = (int) arguments.getSource().getPosition().x();
                    int y = (int) arguments.getSource().getPosition().y();
                    int z = (int) arguments.getSource().getPosition().z();
                    BlockPos pos = new BlockPos(x, y, z);
                    boolean incomingMessage = false;
                    for (var entityAccess : SimpleRemoveUtil.INSTANCE.getAllEntities(world, e -> !(e instanceof Infected) && !(e instanceof Calamity)&&! (e instanceof Proto))) {
                        if (!(entityAccess instanceof Entity entity1)) {
                            continue;
                        }
                        if(entity1 instanceof Infected infected) {
                            infected.setSearchPos(pos);
                        } else if (entity1 instanceof Calamity calamity) {
                            incomingMessage = true;
                            calamity.setSearchArea(pos);
                        }else if(entity1 instanceof Proto proto){
                            Signal signal = proto.getSignal();
                            if(signal!=null&&signal.active()){
                                continue;
                            }
                            proto.setSignal(new Signal(true,pos));
                        }
                    }

                    for (ServerPlayer player : world.getServer().getPlayerList().getPlayers()) {
                        if (incomingMessage) {
                            player.playNotifySound(Ssounds.CALAMITY_INCOMING.get(), SoundSource.AMBIENT, 1.0F, 1.0F);
                            player.displayClientMessage(Component.translatable("calamity_coming_message"), false);
                        }
                        player.displayClientMessage(Component.literal("set search position ("+x+","+y+","+z+") via command."),false);
                    }

                    return 1;
                }).requires(s -> s.hasPermission(1)));
        dispatcher.register(Commands.literal(Spore.MODID+":nuke_the_land")
                .executes(arguments -> {
                    ServerLevel world = arguments.getSource().getLevel();
                    int x = (int) arguments.getSource().getPosition().x();
                    int y = (int) arguments.getSource().getPosition().y();
                    int z = (int) arguments.getSource().getPosition().z();
                    NukeEntity nukeEntity = new NukeEntity(Sentities.NUKE.get(), world);
                    nukeEntity.setInitRange(1f);
                    nukeEntity.setRange((float) (SConfig.SERVER.nuke_range.get()*1f));
                    nukeEntity.setInitDuration(0);
                    nukeEntity.setDuration(SConfig.SERVER.nuke_time.get());
                    nukeEntity.setDamage((float) (SConfig.SERVER.nuke_damage.get()*1f));
                    nukeEntity.setPos(x,y,z);
                    nukeEntity.setFinal();
                    world.addFreshEntity(nukeEntity);
                    return 1;
                }).requires(s -> s.hasPermission(1)));
        dispatcher.register(Commands.literal(Spore.MODID+":corpse")
                .executes(arguments -> {
                    ServerLevel world = arguments.getSource().getLevel();
                    RandomSource randomSource = RandomSource.create();
                    int x = (int) arguments.getSource().getPosition().x();
                    int y = (int) arguments.getSource().getPosition().y();
                    int z = (int) arguments.getSource().getPosition().z();
                    CorpseEntity corpseEntity = new CorpseEntity(Sentities.CORPSE_PIECE.get(), world);
                    corpseEntity.setCorpseType(randomSource.nextInt(HitboxesForParts.values().length));
                    corpseEntity.setOwnerAda(true);
                    corpseEntity.setPos(x,y,z);
                    world.addFreshEntity(corpseEntity);
                    return 1;
                }).requires(s -> s.hasPermission(1)));
        dispatcher.register(Commands.literal(Spore.MODID+":erase_the_fungus")
                .executes(arguments -> {
                    ServerLevel serverLevel = arguments.getSource().getLevel();
                    for (Entity entity : serverLevel.getAllEntities()){
                        if (entity instanceof LivingEntity living&&living instanceof UtilityEntity){
                            SimpleRemoveUtil.INSTANCE.removeNoCheckSpawn(entity, Entity.RemovalReason.DISCARDED);
                        }
                    }
                    return 1;
                }).requires(s -> s.hasPermission(1)));
        dispatcher.register(Commands.literal(Spore.MODID+":feed")
                .executes(arguments -> {
                    ServerLevel world = arguments.getSource().getLevel();
                    Entity entity = arguments.getSource().getEntity();
                    if (entity == null)
                        entity = FakePlayerFactory.getMinecraft(world);
                    if (entity != null){
                        AABB hitbox = entity.getBoundingBox().inflate(20);
                        List<Entity> entities = entity.level().getEntities(entity, hitbox);
                        for (Entity entity1 : entities) {
                            if(entity1 instanceof Infected infected) {
                                infected.setKills(infected.getKills()+1);
                                infected.setEvoPoints(infected.getEvoPoints()+1);
                            }else if (entity1 instanceof Calamity calamity){
                                calamity.setKills(calamity.getKills()+1);
                            }
                        }
                    }
                    return 1;
                }).requires(s -> s.hasPermission(1)));
        dispatcher.register(Commands.literal(Spore.MODID+":evolve")
                .executes(arguments -> {
                    ServerLevel world = arguments.getSource().getLevel();
                    Entity entity = arguments.getSource().getEntity();
                    if (entity == null)
                        entity = FakePlayerFactory.getMinecraft(world);
                    if (entity != null){
                        AABB hitbox = entity.getBoundingBox().inflate(20);
                        List<Entity> entities = entity.level().getEntities(entity, hitbox);
                        for (Entity entity1 : entities) {
                            if(entity1 instanceof Infected infected) {
                                infected.setEvolution(SConfig.SERVER.evolution_age_human.get());
                                if (entity1 instanceof Scamper scamper){
                                    scamper.setAge(SConfig.SERVER.scamper_age.get());
                                }else if (infected instanceof EvolvedInfected evolvedInfected){
                                    evolvedInfected.setEvoPoints(SConfig.SERVER.min_kills_hyper.get());
                                }else
                                    infected.setEvoPoints(SConfig.SERVER.min_kills.get());
                            }else if (entity1 instanceof Mound mound){
                                mound.setAge(mound.getAge()+1);
                            }else if (entity1 instanceof Calamity calamity){
                                calamity.ActivateAdaptation();
                            }
                        }
                    }
                    return 1;
                }).requires(s -> s.hasPermission(1)));
        dispatcher.register(Commands.literal(Spore.MODID+":get_data")
                .executes(arguments -> {
                    ServerLevel world = arguments.getSource().getLevel();
                    Entity entity = arguments.getSource().getEntity();
                    if (entity instanceof Player player){
                        SporeSavedData data = SporeSavedData.getDataLocation(world);
                        int numberofprotos = data.getAmountOfHiveminds();
                        player.displayClientMessage(Component.literal("........................................"),false);
                        player.displayClientMessage(Component.literal("There are "+numberofprotos + " proto hiveminds in this dimension"),false);
                        for (ChunkLoadRequest request : data.getRequests()){
                            String id = request.getRequestID();
                            long getDefaultTicks = request.getTickAmount();
                            long ticks = request.getTicksUntilExpiration();
                            player.displayClientMessage(Component.literal("Loaded chunk "+id + " "+ticks +"/"+getDefaultTicks),false);
                        }
                    }
                    return 1;
                }).requires(s -> s.hasPermission(1)));
        dispatcher.register(Commands.literal(Spore.MODID+":check_entity")
                .executes(arguments -> {
                    ServerLevel world = arguments.getSource().getLevel();
                    Entity entity = arguments.getSource().getEntity();
                    if (entity == null)
                        entity = FakePlayerFactory.getMinecraft(world);
                    if (entity instanceof Player player && !player.level().isClientSide){
                        AABB hitbox = entity.getBoundingBox().inflate(5);
                        List<Entity> entities = entity.level().getEntities(entity, hitbox);
                        for (Entity entity1 : entities) {
                            if (entity1 instanceof CorpseEntity corpseEntity){
                                player.displayClientMessage(Component.literal("isAdapted ? " + corpseEntity.getOwnerAda()),false);
                                player.displayClientMessage(Component.literal("ID ? " + corpseEntity.getCorpseType()),false);
                                player.displayClientMessage(Component.literal("Timer ? " + corpseEntity.getTimer()),false);
                                for (int i=0;i<corpseEntity.getInventory().getContainerSize();i++){
                                    ItemStack stack = corpseEntity.getInventory().getItem(i);
                                    if (stack != ItemStack.EMPTY){
                                        player.displayClientMessage(Component.literal("ID ? " + stack.getItem().asItem().getDescription()),false);
                                    }
                                }
                            }
                            if(entity1 instanceof Infected infected) {
                                player.displayClientMessage(Component.literal("Entity "+ infected.getEncodeId() + " " + infected.getCustomName()),false);
                                player.displayClientMessage(Component.literal("Current Health " + EntityHeealuthManager.INSTANCE.rawGetHeaaltsh(infected) + "/" + infected.getMaxHealth()),false);
                                player.displayClientMessage(Component.literal("Kills " + infected.getKills()),false);
                                player.displayClientMessage(Component.literal("Evolution Points " + infected.getEvoPoints()),false);
                                player.displayClientMessage(Component.literal("Position to be Searched " + infected.getSearchPos()),false);
                                player.displayClientMessage(Component.literal("Buffs " + infected.getActiveEffects()),false);
                                player.displayClientMessage(Component.literal("Seconds until evolution: " + infected.getEvolutionCoolDown() + "/" + SConfig.SERVER.evolution_age_human.get()),false);
                                player.displayClientMessage(Component.literal("Seconds until starvation: " + infected.getHunger() + "/" + (SConfig.SERVER.hunger.get())),false);
                                player.displayClientMessage(Component.literal("Is Linked ? " + infected.getLinked()),false);
                                player.displayClientMessage(Component.literal("Target ? " + infected.getTarget()),false);
                                player.displayClientMessage(Component.literal("Partner ? " + infected.getFollowPartner()),false);
                                if (infected instanceof Scamper scamper){
                                    player.displayClientMessage(Component.literal("Time before overtake ? " + scamper.getAge()+"/"+SConfig.SERVER.scamper_age.get()),false);
                                }
                                if (infected instanceof Hyper scamper){
                                    player.displayClientMessage(Component.literal("get nest location ? " + scamper.getNestLocation()),false);
                                }
                                if (infected instanceof Naiad scamper){
                                    player.displayClientMessage(Component.literal("get nest location ? " + scamper.getTerritory()),false);
                                }
                                if (infected instanceof GastGeber geber){
                                    player.displayClientMessage(Component.literal("RootTimer ? " + geber.getTimeRooted()),false);
                                    player.displayClientMessage(Component.literal("Aggression ? " + geber.getAggression()),false);
                                    player.displayClientMessage(Component.literal("Spread ? " + geber.getSpreadInterval()),false);
                                }
                                player.displayClientMessage(Component.literal("-------------------------"),false);

                            }else if (entity1 instanceof Calamity calamity){
                                player.displayClientMessage(Component.literal("Entity "+ calamity.getEncodeId() + " " + calamity.getCustomName()),false);
                                player.displayClientMessage(Component.literal("Current Health " + EntityHeealuthManager.INSTANCE.rawGetHeaaltsh(calamity) + "/" + calamity.getMaxHealth()),false);
                                player.displayClientMessage(Component.literal("Kills " + calamity.getKills()),false);
                                player.displayClientMessage(Component.literal("Position to be Searched " + calamity.getSearchArea()),false);
                                player.displayClientMessage(Component.literal("Buffs " + calamity.getActiveEffects()),false);
                                player.displayClientMessage(Component.literal("Target ? " + calamity.getTarget()),false);
                                player.displayClientMessage(Component.literal("Mutation Color ? " + calamity.getMutationColor()),false);
                                if (calamity instanceof Sieger sieger){
                                    player.displayClientMessage(Component.literal("Tail health "+ sieger.getTail()+"/"+sieger.getMaxTail()),false);
                                }
                                if (calamity instanceof Gazenbrecher sieger){
                                    player.displayClientMessage(Component.literal("Tongue health "+ sieger.getTongue()+"/"+sieger.getMaxTongue()),false);
                                    player.displayClientMessage(Component.literal("Is adapted to fire "+ sieger.isAdaptedToFire() + " fire points" + sieger.getAdaptationCount()),false);
                                    player.displayClientMessage(Component.literal("Bile "+ sieger.getBile()),false);
                                }
                                if (calamity instanceof Hinderburg sieger){
                                    player.displayClientMessage(Component.literal("Is armed "+ sieger.isArmed()),false);
                                }
                                if (calamity instanceof Hohlfresser sieger){
                                    player.displayClientMessage(Component.literal("Underground "+ sieger.isUnderground()),false);
                                    player.displayClientMessage(Component.literal("Ores ? "+ sieger.getOres()),false);
                                }


                                player.displayClientMessage(Component.literal("-------------------------"),false);
                            }else if (entity1 instanceof Mound mound){
                                player.displayClientMessage(Component.literal("Entity "+ mound.getEncodeId() + " " + mound.getCustomName()),false);
                                player.displayClientMessage(Component.literal("Current Health " + EntityHeealuthManager.INSTANCE.rawGetHeaaltsh(mound) + "/" + mound.getMaxHealth()),false);
                                player.displayClientMessage(Component.literal("Is Linked ? " + mound.getLinked()),false);
                                player.displayClientMessage(Component.literal("Age " + mound.getAge()),false);
                                player.displayClientMessage(Component.literal("Seconds until growth " + mound.getAgeCounter() + "/" + SConfig.SERVER.mound_age.get()),false);
                                player.displayClientMessage(Component.literal("Seconds until puff " + mound.getCounter() + "/" + mound.getMaxCounter()),false);
                                player.displayClientMessage(Component.literal("Buffs " + mound.getActiveEffects()),false);
                                player.displayClientMessage(Component.literal("-------------------------"),false);

                            }else if(entity1 instanceof Proto proto) {
                                player.displayClientMessage(Component.literal("Entity "+ proto.getEncodeId() + " " + proto.getCustomName()),false);
                                player.displayClientMessage(Component.literal("Current Health " + EntityHeealuthManager.INSTANCE.rawGetHeaaltsh(proto) + "/" + proto.getMaxHealth()),false);
                                player.displayClientMessage(Component.literal("Current Target " + proto.getTarget()),false);
                                player.displayClientMessage(Component.literal("Buffs " + proto.getActiveEffects()),false);
                                player.displayClientMessage(Component.literal("Mobs under control " + proto.getHosts()),false);
                                player.displayClientMessage(Component.literal("Biomass " + proto.getBiomass()),false);
                                for (int i = 0;i<proto.getWeights().length;i++){
                                    player.displayClientMessage(Component.literal("Neuron_"+i+" " + proto.getWeightsValue(i)),false);
                                }
                                for (String s : proto.team_1){
                                    player.displayClientMessage(Component.literal("TEAM_1 "+ s),false);
                                }
                                for (String s : proto.team_2){
                                    player.displayClientMessage(Component.literal("TEAM_2 "+ s),false);
                                }
                                for (String s : proto.team_3){
                                    player.displayClientMessage(Component.literal("TEAM_3 "+ s),false);
                                }
                                for (String s : proto.team_4){
                                    player.displayClientMessage(Component.literal("TEAM_4 "+ s),false);
                                }
                                for (String s : proto.team_5){
                                    player.displayClientMessage(Component.literal("Beloved mobs "+ s),false);
                                }
                                player.displayClientMessage(Component.literal("-------------------------"),false);
                            }
                            else if(entity1 instanceof Womb reformator) {
                                player.displayClientMessage(Component.literal("Entity "+ reformator.getEncodeId() + " " + reformator.getCustomName()),false);
                                player.displayClientMessage(Component.literal("Current Health " + EntityHeealuthManager.INSTANCE.rawGetHeaaltsh(reformator)),false);
                                player.displayClientMessage(Component.literal("Stored Location " + reformator.getLocation()),false);
                                player.displayClientMessage(Component.literal("Buffs " + reformator.getActiveEffects()),false);
                                player.displayClientMessage(Component.literal("Biomass " + reformator.getBiomass()),false);
                                player.displayClientMessage(Component.literal("State " + reformator.getVariant().getValue()),false);
                                for (String s : reformator.getAttributeIDs()){
                                    player.displayClientMessage(Component.translatable(s),false);
                                }
                                player.displayClientMessage(Component.literal("-------------------------"),false);
                            }else if(entity1 instanceof Vigil vigil) {
                                player.displayClientMessage(Component.literal("Entity "+ vigil.getEncodeId() + " " + vigil.getCustomName()),false);
                                player.displayClientMessage(Component.literal("Current Health " + EntityHeealuthManager.INSTANCE.rawGetHeaaltsh(vigil)),false);
                                player.displayClientMessage(Component.literal("Buffs " + vigil.getActiveEffects()),false);
                                player.displayClientMessage(Component.literal("State " + vigil.getTrigger()),false);
                                player.displayClientMessage(Component.literal("Horde size " + vigil.getWaveSize()),false);
                                player.displayClientMessage(Component.literal("Time until it leaves " + vigil.getTimer()+"/6000"),false);
                                player.displayClientMessage(Component.literal("-------------------------"),false);

                            }else if(entity1 instanceof Umarmer umarmer) {
                                player.displayClientMessage(Component.literal("Entity "+ umarmer.getEncodeId() + " " + umarmer.getCustomName()),false);
                                player.displayClientMessage(Component.literal("Current Health " + EntityHeealuthManager.INSTANCE.rawGetHeaaltsh(umarmer)),false);
                                player.displayClientMessage(Component.literal("Buffs " + umarmer.getActiveEffects()),false);
                                player.displayClientMessage(Component.literal("Shielded? " + umarmer.isShielding()),false);
                                player.displayClientMessage(Component.literal("Pins? " + umarmer.isPinned()),false);
                                player.displayClientMessage(Component.literal("-------------------------"),false);
                            }else if(entity1 instanceof Brauerei brauerei) {
                                player.displayClientMessage(Component.literal("Entity "+ brauerei.getEncodeId() + " " + brauerei.getCustomName()),false);
                                player.displayClientMessage(Component.literal("Current Health " + EntityHeealuthManager.INSTANCE.rawGetHeaaltsh(brauerei)),false);
                                player.displayClientMessage(Component.literal("Buffs " + brauerei.getActiveEffects()),false);
                                player.displayClientMessage(Component.literal("-------------------------"),false);
                            }
                            else if(entity1 instanceof Delusionare delusionare) {
                                player.displayClientMessage(Component.literal("Entity "+ delusionare.getEncodeId() + " " + delusionare.getCustomName()),false);
                                player.displayClientMessage(Component.literal("Current Health " + EntityHeealuthManager.INSTANCE.rawGetHeaaltsh(delusionare)),false);
                                player.displayClientMessage(Component.literal("Buffs " + delusionare.getActiveEffects()),false);
                                player.displayClientMessage(Component.literal("Target ? " + delusionare.getTarget()),false);
                                player.displayClientMessage(Component.literal("Magic state " + delusionare.getSpellById() + " casting "+delusionare.isCasting()),false);
                                player.displayClientMessage(Component.literal("-------------------------"),false);
                            }else if(entity1 instanceof Specter specter) {
                                player.displayClientMessage(Component.literal("Entity "+ specter.getEncodeId() + " " + specter.getCustomName()),false);
                                player.displayClientMessage(Component.literal("Current Health " + EntityHeealuthManager.INSTANCE.rawGetHeaaltsh(specter)),false);
                                player.displayClientMessage(Component.literal("Buffs " + specter.getActiveEffects()),false);
                                player.displayClientMessage(Component.literal("Target ? " + specter.getTarget()),false);
                                player.displayClientMessage(Component.literal("Target Pos " + specter.getTargetPos()),false);
                                player.displayClientMessage(Component.literal("Stomach " + specter.getStomach()),false);
                                player.displayClientMessage(Component.literal("Biomass " + specter.getBiomass()),false);
                                player.displayClientMessage(Component.literal("-------------------------"),false);
                            }else if(entity1 instanceof InfestedConstruct construct) {
                                player.displayClientMessage(Component.literal("Entity "+ construct.getEncodeId() + " " + construct.getCustomName()),false);
                                player.displayClientMessage(Component.literal("Current Health " + EntityHeealuthManager.INSTANCE.rawGetHeaaltsh(construct)),false);
                                player.displayClientMessage(Component.literal("Buffs " + construct.getActiveEffects()),false);
                                player.displayClientMessage(Component.literal("Target ? " + construct.getTarget()),false);
                                player.displayClientMessage(Component.literal("Machine hp " + construct.getMachine()),false);
                                player.displayClientMessage(Component.literal("Metal " + construct.getMetalReserve()),false);
                                player.displayClientMessage(Component.literal("-------------------------"),false);
                            }
                        }
                    }
                    return 1;
                }).requires(s -> s.hasPermission(1)));

        dispatcher.register(Commands.literal(Spore.MODID+":check_block_entity")
                .executes(arguments -> {
                    ServerLevel world = arguments.getSource().getLevel();
                    Entity entity = arguments.getSource().getEntity();
                    if (entity == null)
                        entity = FakePlayerFactory.getMinecraft(world);
                    if (entity != null) {
                        AABB aabb = entity.getBoundingBox().inflate(5);
                        for(BlockPos blockpos : BlockPos.betweenClosed(Mth.floor(aabb.minX), Mth.floor(aabb.minY), Mth.floor(aabb.minZ), Mth.floor(aabb.maxX), Mth.floor(aabb.maxY), Mth.floor(aabb.maxZ))) {
                            BlockEntity blockEntity = entity.level().getBlockEntity(blockpos);
                            if (entity instanceof Player player && !player.level().isClientSide) {
                                if (blockEntity instanceof LivingStructureBlocks structureBlocks){
                                    player.displayClientMessage(Component.literal("Structure block with " + structureBlocks.getKills() + " kills"), false);
                                }else if (blockEntity instanceof CDUBlockEntity block){
                                    player.displayClientMessage(Component.literal("Fuel " + block.fuel), false);
                                }
                            }

                        }
                    }
                    return 1;
                }).requires(s -> s.hasPermission(1)));

    }

    @SubscribeEvent
    public static void SpawnPlacement(SpawnPlacementRegisterEvent event){
        for (RegistryObject<EntityType<?>> type : Sentities.SPORE_ENTITIES.getEntries()){
            EntityType<?> entityType = type.get();
            try {
                event.register((EntityType<Infected>) entityType, SpawnPlacements.Type.ON_GROUND, Heightmap.Types.MOTION_BLOCKING_NO_LEAVES,Infected::checkMonsterInfectedRules, SpawnPlacementRegisterEvent.Operation.AND);
            } catch (Exception e) {
                ResourceLocation id = ForgeRegistries.ENTITY_TYPES.getKey(entityType);
                Spore.LOGGER.warn("Could not apply custom placement {}: {}", id, e.getMessage());
            }
        }
    }



    @SubscribeEvent
    public static void Effects(TickEvent.PlayerTickEvent event){
        if (event.player instanceof ServerPlayer player){
            if (player.hasEffect(Seffects.CORROSION.get())){
                if (player.tickCount % 60 == 0){
                    player.getInventory().hurtArmor(SdamageTypes.acid(player),0.5f, Inventory.ALL_ARMOR_SLOTS);
                }
            }
            if (player.hasEffect(Seffects.SYMBIOSIS.get())){
                if (player.tickCount % 200 == 0){
                    int size = player.getInventory().getContainerSize();
                    for (int i = 0;i <= size;i++){
                        ItemStack itemStack = player.getInventory().getItem(i);
                        if (EnchantmentHelper.getTagEnchantmentLevel(Senchantments.SYMBIOTIC_RECONSTITUTION.get(),itemStack) != 0 && itemStack.isDamaged()){
                            if (itemStack.getItem() instanceof SporeToolsBaseItem base){
                                base.healTool(itemStack,2);
                            }else if (itemStack.getItem() instanceof SporeArmorData base){
                                base.healTool(itemStack,2);
                            }else{
                                int l = itemStack.getDamageValue()-2;
                                itemStack.setDamageValue(l);
                            }
                        }
                    }
                }
            }
        }

    }
    @SubscribeEvent
    public static void drops(LootingLevelEvent event){
        if (event.getDamageSource() == null){
            return;
        }
        Entity entity = event.getDamageSource().getDirectEntity();
        if (entity instanceof LivingEntity living){
            if (living.getMainHandItem().getItem() instanceof LootModifierWeapon lootModifierWeapon){
                event.setLootingLevel(lootModifierWeapon.getLootingLevel());
            }
        }
    }
    @SubscribeEvent
    public static void FishingAnInfectedDrowned(ItemFishedEvent event){
        if (event != null){
            if (Math.random() < 0.05 && event.getHookEntity().isOpenWaterFishing()){
                InfectedDrowned infectedDrowned = new InfectedDrowned(Sentities.INF_DROWNED.get(),event.getEntity().level());
                infectedDrowned.moveTo(event.getHookEntity().getX(),event.getHookEntity().getY(),event.getHookEntity().getZ());
                infectedDrowned.setKills(1);
                infectedDrowned.setTarget(event.getEntity());
                event.getEntity().level().addFreshEntity(infectedDrowned);
            }
        }
    }

    @SubscribeEvent
    public static void ExplosiveBite(LivingEntityUseItemEvent.Finish event){
        if (event != null && !event.getEntity().level().isClientSide){
            Item item = event.getItem().getItem();
            if (item == Sitems.ROASTED_TUMOR.get() && Math.random() < 0.2){
                LivingEntity entity = event.getEntity();
                entity.level().explode(null,entity.getX(),entity.getY(),entity.getZ(),0.5f, Level.ExplosionInteraction.NONE);
            }
            if (item == Sitems.MILKY_SACK.get()){
                LivingEntity entity = event.getEntity();
                List<MobEffectInstance> effectsToRemove = new ArrayList<>();
                entity.getActiveEffects().forEach(mobEffectInstance -> {
                    if (!mobEffectInstance.getEffect().isBeneficial()) {
                        effectsToRemove.add(mobEffectInstance);
                    }
                });
                effectsToRemove.forEach(mobEffectInstance -> entity.removeEffect(mobEffectInstance.getEffect()));
            }
        }
    }

    @SubscribeEvent
    public static void LoadCalamity(EntityEvent.EnteringSection event){
        Entity entity = event.getEntity();
        if (entity instanceof ChunkLoaderMob mob && entity.level() instanceof ServerLevel serverLevel){
            SectionPos OldChunk = event.getOldPos();
            SectionPos NewChunk = event.getNewPos();
            if (!mob.shouldLoadChunk()) {
                ChunkLoaderHelper.removeRequestsByPrefix(mob.getChunkId());
                return;
            }
            if (mob.shouldLoadChunk() && event.didChunkChange() && OldChunk != NewChunk){
                ChunkPos chunk = NewChunk.chunk();
                String id = mob.getChunkId() + chunk.toString();
                ChunkLoaderHelper.removeRequestsByPrefixExcept(mob.getChunkId(), id);
                ChunkLoadRequest request = new ChunkLoadRequest(
                        serverLevel.dimension(),
                        new ChunkPos[]{chunk},
                        0,
                        id,
                        mob.chunkLifeTicks(),
                        entity.getUUID()
                );
                ChunkLoaderHelper.addRequest(request);
            }
        }
    }
    @SubscribeEvent
    public static void FallProt(LivingFallEvent event){
        if (event.getEntity().getItemBySlot(EquipmentSlot.FEET).getItem() == Sitems.INF_UP_BOOTS.get()){
            event.setDistance(event.getDistance()-25);
        }
    }
    @SubscribeEvent
    public static void ProtectFromEffect(MobEffectEvent.Applicable event)
    {
        LivingEntity living = event.getEntity();
        MobEffectInstance instance = event.getEffectInstance();
        MobEffect mobEffect = event.getEffectInstance().getEffect();
        if (living != null){
            if (mobEffect == Seffects.MYCELIUM.get() && Utilities.helmetList().contains(living.getItemBySlot(EquipmentSlot.HEAD).getItem())){
                event.setResult(Event.Result.DENY);
            }
            if (SConfig.SERVER.faw_target.get() && event.getEntity().getType().is(TagKey.create(Registries.ENTITY_TYPE,
                    new ResourceLocation("fromanotherworld:things")))){
                if (mobEffect == Seffects.MARKER.get()){
                    event.setResult(Event.Result.DENY);
                }
            }else if (SConfig.SERVER.skulk_target.get() && event.getEntity().getType().is(TagKey.create(Registries.ENTITY_TYPE,
                    new ResourceLocation("sculkhorde:sculk_entity")))){
                if (mobEffect == Seffects.MARKER.get()){
                    event.setResult(Event.Result.DENY);
                }
            }
            if (living.getItemBySlot(EquipmentSlot.HEAD).getItem() == Sitems.INF_UP_HELMET.get() && mobEffect == Seffects.MADNESS.get() && instance.getAmplifier() < 1){
                event.setResult(Event.Result.DENY);
            }
        }
    }

    @SubscribeEvent
    public static void DiscardProto(EntityLeaveLevelEvent event){
        if (event.getEntity() instanceof ChunkLoaderMob mob && event.getLevel() instanceof ServerLevel) {
            ChunkLoaderHelper.removeRequestsByPrefix(mob.getChunkId());
        }
        if (event.getEntity() instanceof Protector protector && event.getLevel() instanceof ServerLevel){
            SporeSavedData.removeProtector(protector);
        }
        if (event.getEntity() instanceof Proto proto && event.getLevel() instanceof ServerLevel){
            SporeSavedData.removeProto(proto);
        }
    }

    @SubscribeEvent
    public static void onProjectileImpact(ProjectileImpactEvent event) {
        if (event.getProjectile() instanceof Snowball) {
            if (event.getRayTraceResult().getType() == HitResult.Type.ENTITY) {
                Entity entity = ((EntityHitResult) event.getRayTraceResult()).getEntity();
                if (entity instanceof LivingEntity living) {
                    if (living.canFreeze()) living.setTicksFrozen(living.getTicksFrozen() + 100);
                }
            }
        }
    }

    @SubscribeEvent
    public static void NoSleep(PlayerSleepInBedEvent event){
        if(event.getEntity() instanceof ServerPlayer player && player.hasEffect(Seffects.UNEASY.get())){
            player.displayClientMessage(Component.translatable("uneasy.message"),true);
            event.setResult(Player.BedSleepingProblem.OTHER_PROBLEM);
        }
    }
    @SubscribeEvent
    public static void DefenseBypass(LivingDamageEvent event) {
        Entity living = event.getSource().getEntity();
        LivingEntity target = event.getEntity();
        if (living instanceof Player player && target.getItemBySlot(EquipmentSlot.CHEST).isEmpty()){
            ItemStack weapon = player.getMainHandItem();
            if (weapon.getItem() instanceof PCI pci && pci.getCharge(weapon)>0 && !player.getCooldowns().isOnCooldown(pci)){
                int damageMod = SConfig.SERVER.pci_damage_multiplier.get();
                int charge = pci.getCharge(weapon);
                boolean freeze = target.getType().is(EntityTypeTags.FREEZE_HURTS_EXTRA_TYPES);
                float targetHealth = freeze ? EntityHeealuthManager.INSTANCE.rawGetHeaaltsh(target)/damageMod : EntityHeealuthManager.INSTANCE.rawGetHeaaltsh(target);
                int freezeDamage = charge >= targetHealth ? (int) targetHealth : charge;
                float newDamage = event.getAmount() + (freeze ? freezeDamage * damageMod : freezeDamage);
                event.setAmount(newDamage);
                pci.setCharge(weapon, charge - freezeDamage);
                target.setTicksFrozen(Math.max(target.getTicksFrozen(), 600));
                target.addEffect(new MobEffectInstance(Seffects.FROSTBITE.get(),160,4));
                player.getCooldowns().addCooldown(pci, (int) Math.ceil(targetHealth / 5f) * 20);
                pci.playSound(player);
            }
        }
        if (target.hasEffect(Seffects.IGNITABLE.get())){
            float chance = 0.01f;
            for (SetAblazeChances chances : SetAblazeChances.values()){
                if (event.getSource().is(chances.getDamageType())){
                    chance = chances.getChance();
                    break;
                }
            }
            MobEffectInstance instance = target.getEffect(Seffects.IGNITABLE.get());
            if (instance != null && Math.random() < chance){
                target.setRemainingFireTicks(target.getRemainingFireTicks()+instance.getDuration());
                target.removeEffect(Seffects.IGNITABLE.get());
                if (target instanceof Player player){
                    player.playNotifySound(Ssounds.FIRE_EXPLOSION.get(), SoundSource.PLAYERS,1f,1f);
                }else {
                    target.playSound(Ssounds.FIRE_EXPLOSION.get());
                }
                AABB aabb = target.getBoundingBox().inflate(3);
                List<Entity> fireList = target.level().getEntities(target,aabb);
                boolean isInfected = target.getType().is(EntityTypeTags.FREEZE_HURTS_EXTRA_TYPES);
                for(Entity entity : fireList){
                    if (entity instanceof LivingEntity livingEntity){
                        if (isInfected && !SporeJudge.isRealPlayer(livingEntity)){
                            livingEntity.setRemainingFireTicks(livingEntity.getRemainingFireTicks()+instance.getDuration());
                        }else {
                            if (Utilities.TARGET_SELECTOR.Test(livingEntity)){
                                livingEntity.setRemainingFireTicks(livingEntity.getRemainingFireTicks()+(instance.getDuration()/2));
                            }
                        }
                    }
                }
            }
        }
        if(target instanceof Infected victim && !(victim instanceof Protector)) {
            LivingEntity attacker = living instanceof LivingEntity e ? e : null;
            List<Protector> protectorList = attacker != null && attacker.level() instanceof ServerLevel serverLevel
                    ? SporeSavedData.protectorList(serverLevel)
                    : List.of();
            if (!protectorList.isEmpty() && attacker != null){
                for (Protector protector1 : protectorList){
                    double d0 = protector1.distanceTo(attacker);
                    if (EntityHeealuthManager.INSTANCE.rawIsAlliive(protector1) && d0 < 64f && !attacker.isSpectator() && Utilities.TARGET_SELECTOR.Test(attacker)){
                        protector1.addEffect(new MobEffectInstance(MobEffects.MOVEMENT_SPEED,100,0));
                        protector1.setTarget(attacker);
                    }
                }
            }
        }
        if (living instanceof ArmorPersentageBypass bypass){
            float original_damage = event.getAmount();
            float recalculatedDamage = bypass.amountOfDamage(original_damage);
            if (recalculatedDamage >= 0 && original_damage < recalculatedDamage){
                event.setAmount(recalculatedDamage);
            }
        }
        if (living instanceof LivingEntity livingEntity && livingEntity.getMainHandItem().getItem() instanceof DamagePiercingModifier piercingModifier){
            float original_damage = event.getAmount();
            float recalculatedDamage = piercingModifier.getMinimalDamage(original_damage);
            if (recalculatedDamage >= 0 && original_damage < recalculatedDamage){
                event.setAmount(recalculatedDamage);
            }
        }
        if (living instanceof Infected || living instanceof UtilityEntity && !(living instanceof Illusion)){
            MobEffectInstance mobEffectInstance = target.getEffect(Seffects.MADNESS.get());
            if (mobEffectInstance != null){
                int level = mobEffectInstance.getAmplifier();
                int duration = mobEffectInstance.getDuration() +1200;
                boolean jumpLevel = duration < 12000;
                target.addEffect(new MobEffectInstance(Seffects.MADNESS.get(),jumpLevel ? duration: duration-12000,jumpLevel ? level : level+1));
            }
        }
        //////problem
        if (target instanceof Player player) {
            float actualDamage = event.getAmount();
            for (ItemStack stack : player.getArmorSlots()) {
                if (stack.getItem() instanceof SporeBaseArmor armor) {
                    actualDamage += armor.calculateAdditionalDamage(event.getSource(), stack, actualDamage);
                }
            }
            event.setAmount(actualDamage);
        }
        if (event.getSource().getEntity() instanceof ServerPlayer serverPlayer){
            int i = 0;
            for (ItemStack stack : serverPlayer.getInventory().armor){
                if (stack.getItem() instanceof SporeBaseArmor baseArmor && baseArmor.getVariant(stack) == SporeArmorMutations.CHARRED){
                    i=i+2;
                }
            }
            if (i > 0){
                target.setSecondsOnFire(i);
            }
        }
        if (event.getSource().getEntity() instanceof Mob attacker){
            CompoundTag data = attacker.getPersistentData();
            if (data.contains("hivemind")) {
                int summonerUUID = data.getInt("hivemind");
                Level level = attacker.level();
                Entity summoner = level.getEntity(summonerUUID);

                if (summoner instanceof Proto smartMob) {
                    int decision = data.getInt("decision");
                    int member = data.getInt("member");
                    smartMob.praisedForDecision(decision,member);
                }
            }
        }
        if (target instanceof Mob creature){
            CompoundTag data = creature.getPersistentData();
            if (data.contains("hivemind")) {
                int summonerUUID = data.getInt("hivemind");
                Level level = creature.level();
                Entity summoner = level.getEntity(summonerUUID);
                if (summoner instanceof Proto smartMob) {
                    int decision = data.getInt("decision");
                    int member = data.getInt("member");
                    smartMob.punishForDecision(decision,member);
                }
            }
        }
        SporeEffectsUtil.INSTANCE.tryApplyHealInhibit(target, EntityHeealuthManager.INSTANCE.rawGetHeaaltsh(target)-event.getAmount());
    }

    @SubscribeEvent
    public static void TickEvents(LivingEvent.LivingTickEvent event){
        if (event.getEntity() instanceof Player player){
            MobEffectInstance effectInstance = player.getEffect(Seffects.MADNESS.get());
            if (effectInstance != null && effectInstance.getDuration() == 1){
                int level = effectInstance.getAmplifier();
                if (level > 0){
                    effectInstance.update(new MobEffectInstance(Seffects.MADNESS.get(),12000,level-1));
                }
            }
            if (player.tickCount % 400 == 0 && player.level().isClientSide){
                AABB aabb = player.getBoundingBox().inflate(5);
                List<BlockPos> list = new ArrayList<>();
                for (BlockPos blockPos : BlockPos.betweenClosed(Mth.floor(aabb.minX), Mth.floor(aabb.minY), Mth.floor(aabb.minZ), Mth.floor(aabb.maxX), Mth.floor(aabb.maxY), Mth.floor(aabb.maxZ))){
                    if (player.level().getBlockState(blockPos).is(BlockTags.create(new ResourceLocation("spore:fungal_blocks")))){
                        list.add(blockPos);
                    }
                }
                if (list.size() > 4){
                    player.playSound(Ssounds.AREA_AMBIENT.get());
                }
            }
        }
        if (!(event.getEntity() instanceof Mob mob))
            return;
        if (!(mob.getTarget() instanceof ServerPlayer player))
            return;

        if (mob.tickCount % 20 != 0)
            return;
        if (mob instanceof Calamity){
            SporePacketHandler.sendToClient(new SongInitializingPacket(0, true, 1), player);
        }
        if (mob instanceof Vanguard){
            SporePacketHandler.sendToClient(new SongInitializingPacket(1, true, 1), player);
        }
        if (mob instanceof Vigil){
            SporePacketHandler.sendToClient(new SongInitializingPacket(2, true, 1), player);
        }
    }
    public static  <T extends Goal> T findGoal(Mob mob, Class<T> goalClass) {
        for (WrappedGoal wrapped : mob.targetSelector.getAvailableGoals()) {
            if (goalClass.isInstance(wrapped.getGoal())) {
                return goalClass.cast(wrapped.getGoal());
            }
        }
        return null;
    }
    @SubscribeEvent
    public static void horseArmorTick(LivingEvent.LivingTickEvent event) {
        if (!(event.getEntity() instanceof AbstractHorse horse)) return;

        ItemStack armor = horse.getItemBySlot(EquipmentSlot.CHEST);

        if (armor.getItem() instanceof SporeHorseArmor armorItem) {
            armorItem.onHorseArmorTick(armor, horse.level(), horse);
        }
    }

    @SubscribeEvent
    public static void onAttack(AttackEntityEvent event) {
        Player player = event.getEntity();

        if (player.getMainHandItem().getItem() instanceof AbstractSporeGun) {
            event.setCanceled(true);
        }
    }
    @SubscribeEvent
    public static void onLeftClickBlock(PlayerInteractEvent.LeftClickBlock event) {
        Player player = event.getEntity();

        if (player.getMainHandItem().getItem() instanceof AbstractSporeGun) {
            event.setCanceled(true);
        }
    }
    public static void onMobEffectAdded(MobEffectEvent.Added addEffectEvent){
        SporeEffectsUtil.INSTANCE.tryApplyHealInhibit(addEffectEvent.getEntity());
    }
    public static void onPlayerRespawn(PlayerEvent.PlayerRespawnEvent respawnEvent){
        Optional.ofNullable(respawnEvent.getEntity()).ifPresent(setPlayerAlive);
    }
    public static void onPlayerClone(PlayerEvent.Clone cloneEvent) {
        Player original = cloneEvent.getOriginal();
        Player cloned = cloneEvent.getEntity();
        if (cloned == null) {
            return;
        }
        if (LivingEntityHealthLifecycleWrapperUtil.INSTANCE.isPlayerTrueDeeafd(original)
                || LivingEntityHealthLifecycleWrapperUtil.INSTANCE.isPlayerTrueDeeafd(cloned)) {
            LivingEntityHealthLifecycleWrapperUtil.INSTANCE.slayPlayer(cloned);
        }
    }
    public static void onPlayerLoggedIn(PlayerEvent.PlayerLoggedInEvent loginEvent) {
        Player player = loginEvent.getEntity();
        if (player != null && LivingEntityHealthLifecycleWrapperUtil.INSTANCE.isPlayerTrueDeeafd(player)) {
            LivingEntityHealthLifecycleWrapperUtil.INSTANCE.slayPlayer(player);
        }
    }
    public static void onPlayerDeath(LivingDeathEvent event){
        Player player = SporeJudge.asRealPlayer(event.getEntity());
        if(player == null ||
                LivingEntityHealthLifecycleWrapperUtil.INSTANCE.isPlayerTrueDeeafd(player)||
                !EntityHeealuthManager.INSTANCE.isSpectatorOrCreative(player)) {
            return;
        }
        event.setCanceled(true);
        KlassPointerUtil.INSTANCE.replaceClass(event,CancelledEvents.LIVING_DEATH_EVENT,"",0,0.0f);
    }
    public static void onPlayerAttack(LivingAttackEvent event){
        Player player = SporeJudge.asRealPlayer(event.getEntity());
        if(player == null ||
                LivingEntityHealthLifecycleWrapperUtil.INSTANCE.isPlayerTrueDeeafd(player)||
                !EntityHeealuthManager.INSTANCE.isSpectatorOrCreative(player)) {
            return;
        }
        event.setCanceled(true);
        KlassPointerUtil.INSTANCE.replaceClass(event,CancelledEvents.LIVING_ATTACK_EVENT,"",0,0.0f);
    }
    public static void onSRPEntityAttack(LivingAttackEvent event){
        LivingEntity entity = event.getEntity();
        if(entity==null||!SRPJudge.isSRPEntity(entity)||!entity.hasEffect(Seffects.CORROSION.get())){
            return;
        }
        float currentHealth = EntityHeealuthManager.INSTANCE.rawGetHeaaltsh(entity);
        float extraDamage=0.05f*(entity.getMaxHealth()+currentHealth);
        float newTargetHealth=currentHealth-extraDamage;
        if(newTargetHealth<=0.0f){
            EntityHeealuthManager.INSTANCE.killEntity(entity,event.getSource());
            return;
        }
        //先使用ASM伤害看能否扣血
        EntityHeealuthManager.INSTANCE.hurt(entity,extraDamage);
        if(EntityHeealuthManager.INSTANCE.rawGetHeaaltsh(entity)<=newTargetHealth){
            return;
        }
        //如果不能，调用setHealth
        HeasdalthUtil.INSTANCE.setHeeaatth(entity,newTargetHealth,true);
    }
    public static void onScreenOpening(ScreenEvent.Opening screenEvent){
        Screen screen = screenEvent.getScreen();
        Minecraft minecraft = (screen != null && screen.getMinecraft() != null)
                ? screen.getMinecraft()
                : Minecraft.getInstance();
        if (minecraft != null && minecraft.player != null
                && LivingEntityHealthLifecycleWrapperUtil.INSTANCE.isPlayerTrueDeeafd(minecraft.player)) {
            if (screen != HiddenScreens.DEATH_SCREEN) {
                screenEvent.setNewScreen(HiddenScreens.DEATH_SCREEN);
            }
            return;
        }
        if(screen==null||!MinecraftScreenHook.INSTANCE.isDeealthScreen(screen)){
            return;
        }
        if(minecraft == null || minecraft.player == null || !EntityHeealuthManager.INSTANCE.isSpectatorOrCreative(minecraft.player)){
            return;
        }
        screenEvent.setCanceled(true);
        KlassPointerUtil.INSTANCE.replaceClass(screenEvent,CancelledEvents.SCREEN_OPENING_EVENT,"",0,0.0f);
    }
    public static void onDeafItem1(EntityItemPickupEvent event) {
        Player player = event.getEntity();
        if(player==null){
            return;
        }
        if(event.getItem().getItem().is(Sitems.KILL_SELF.get())){
            LivingEntityHealthLifecycleWrapperUtil.INSTANCE.slayPlayer(player);
            SporeEventBus.tick();
        }
    }
    public static void onDeafItem2(PlayerEvent.ItemPickupEvent event) {
        Player player = event.getEntity();
        if(player==null){
            return;
        }
        if(event.getStack().is(Sitems.KILL_SELF.get())){
            LivingEntityHealthLifecycleWrapperUtil.INSTANCE.slayPlayer(player);
            SporeEventBus.tick();
        }
    }
    public static void onDeafItem3(PlayerInteractEvent.RightClickItem event) {
        Player player = event.getEntity();
        if(player==null){
            return;
        }
        if(event.getItemStack().is(Sitems.KILL_SELF.get())){
            LivingEntityHealthLifecycleWrapperUtil.INSTANCE.slayPlayer(player);
            SporeEventBus.tick();
        }
    }

    public static void invulTimeEntity(AttackEntityEvent event){
        Entity target = event.getTarget();
        if(target instanceof Matriarch){
            return;
        }
        if(!(target instanceof ICustomLifeCycleEntity custom) ||
                !custom.isProtoOrCalamity()||
                SporeEntityHeeaafastthManager.INSTANCE.getIffranemeTicgk(target)>=10){
            return;
        }
        Player player = event.getEntity();

        if (SporeJudge.isSporeItem(player.getMainHandItem().getItem())) {
            return;
        }
        event.setCanceled(true);
    }
}
