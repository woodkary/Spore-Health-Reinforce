package com.Harbinger.Spore.Core.asmHooks;

import com.Harbinger.Spore.Core.entityStorages.retransform.EntityStorageHooks;
import com.Harbinger.Spore.Core.utils.ClassReflectionUtil;
import com.Harbinger.Spore.Core.utils.ClassUtil;
import com.Harbinger.Spore.Core.utils.simpleRemoval.SimpleRemoveUtil;
import com.google.common.collect.Iterables;
import com.google.common.collect.Lists;
import com.google.common.collect.Maps;
import com.mojang.authlib.GameProfile;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import com.mojang.brigadier.exceptions.DynamicCommandExceptionType;
import com.mojang.brigadier.exceptions.SimpleCommandExceptionType;
import it.unimi.dsi.fastutil.objects.Object2IntMap;
import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import net.minecraft.CrashReport;
import net.minecraft.advancements.critereon.MinMaxBounds;
import net.minecraft.advancements.critereon.NbtPredicate;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.arguments.EntityArgument;
import net.minecraft.commands.arguments.GameProfileArgument;
import net.minecraft.commands.arguments.MessageArgument;
import net.minecraft.commands.arguments.ScoreHolderArgument;
import net.minecraft.commands.arguments.selector.EntitySelector;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.ComponentUtils;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.network.chat.contents.EntityDataSource;
import net.minecraft.network.chat.contents.ScoreContents;
import net.minecraft.network.chat.contents.SelectorContents;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.AbortableIterationConsumer;
import net.minecraft.util.CsvOutput;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.MobCategory;
import net.minecraft.world.flag.FeatureFlagSet;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.NaturalSpawner;
import net.minecraft.world.level.block.entity.TickingBlockEntity;
import net.minecraft.world.level.entity.EntityAccess;
import net.minecraft.world.level.entity.EntityLookup;
import net.minecraft.world.level.entity.EntitySectionStorage;
import net.minecraft.world.level.entity.EntityTypeTest;
import net.minecraft.world.level.entity.LevelEntityGetter;
import net.minecraft.world.level.entity.LevelEntityGetterAdapter;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.minecraftforge.common.ForgeHooks;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.entity.PartEntity;
import net.minecraftforge.event.entity.EntityJoinLevelEvent;
import net.minecraftforge.registries.ForgeRegistries;
import org.apache.commons.lang3.tuple.MutablePair;
import org.apache.commons.lang3.tuple.Pair;
import org.jetbrains.annotations.NotNull;

import java.io.IOException;
import java.io.Writer;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.stream.Stream;

/**
 * Single-class, zero-lambda, zero-inner-class, dedicated-server-safe static hook hub for HotSpot
 * {@code Method*} dual-trampoline redirections covering {@code EntityCommand$EntityListCommand},
 * {@code LevelEntityGetterAdapter}, {@code Level}, {@code ServerLevel}, {@code ClientLevel},
 * {@code EntitySelector}, {@code EntityArgument}, and all vanilla command/chat selector callers.
 *
 * <p>Loaded via {@code Unsafe.defineClass0} under DRx+VEH {@code ClassFileParser} bypass so external
 * parser hooks never rewrite call sites inside this class, and intentionally avoids
 * {@code Iterable.forEach}, lambdas, inner classes, and direct {@code ClientLevel} class symbols.
 */
@SuppressWarnings({"rawtypes", "unchecked"})
public final class EntityCommand implements Supplier<Component>, Function, Comparator<Object>, Consumer<Object>, Predicate<Object> {
    private static final int MODE_SUPPLIER = 0;
    private static final int MODE_INVALID_DIM_FN = 1;
    private static final int MODE_ENTITY_DISPLAY_NAME_FN = 2;
    private static final int MODE_LEVEL_ENTITY_CONSUMER = 3;
    private static final int MODE_SELECTOR_PREDICATE = 4;

    private static final String ABORTABLE_ADAPTER_CLASS_NAME =
            "com.Harbinger.Spore.Core.asmHooks.EntityCommandAbortableAdapter";

    private static final EntityCommand HELPER = new EntityCommand(MODE_INVALID_DIM_FN, null, null, null, null, null, null, null);
    private static final EntityCommand DISPLAY_NAME_FN = new EntityCommand(MODE_ENTITY_DISPLAY_NAME_FN, null, null, null, null, null, null, null);

    private static final SimpleCommandExceptionType INVALID_FILTER =
            new SimpleCommandExceptionType(Component.translatable("commands.forge.entity.list.invalid"));
    private static final DynamicCommandExceptionType INVALID_DIMENSION =
            new DynamicCommandExceptionType(HELPER);
    private static final SimpleCommandExceptionType NO_ENTITIES =
            new SimpleCommandExceptionType(Component.translatable("commands.forge.entity.list.none"));

    private static volatile IEntityCommandAbortableFactory abortableFactory;

    // Cached dual-name (MCP + SRG) reflective handles for private/protected vanilla members.
    private static volatile Method cachedLevelGetEntitiesMethod;
    private static volatile Field cachedLevelBlockEntityTickersField;
    private static volatile Method cachedChunkMapDumpChunksMethod;
    private static volatile Field cachedSelectorMaxResultsField;
    private static volatile Field cachedSelectorPredicateField;
    private static volatile Field cachedSelectorRangeField;
    private static volatile Field cachedSelectorPositionField;
    private static volatile Field cachedSelectorAabbField;
    private static volatile Field cachedSelectorOrderField;
    private static volatile Field cachedSelectorPlayerNameField;
    private static volatile Field cachedSelectorEntityUuidField;
    private static volatile Field cachedSelectorTypeField;
    private static volatile Field cachedScoreHolderSelectorField;
    private static volatile Field cachedGameProfileSelectorField;

    private final int mode;
    private final Component component;
    private final Entity exceptEntity;
    private final Predicate entityPredicate;
    private final List targetList;
    private final AABB filterAabb;
    private final MinMaxBounds.Doubles filterRange;
    private final Vec3 filterOrigin;

    private EntityCommand(Component component) {
        this(MODE_SUPPLIER, component, null, null, null, null, null, null);
    }

    private EntityCommand(Entity exceptEntity, Predicate entityPredicate, List targetList) {
        this(MODE_LEVEL_ENTITY_CONSUMER, null, exceptEntity, entityPredicate, targetList, null, null, null);
    }

    private EntityCommand(Predicate entityPredicate, AABB filterAabb, MinMaxBounds.Doubles filterRange, Vec3 filterOrigin) {
        this(MODE_SELECTOR_PREDICATE, null, null, entityPredicate, null, filterAabb, filterRange, filterOrigin);
    }

    private EntityCommand(int mode,
                          Component component,
                          Entity exceptEntity,
                          Predicate entityPredicate,
                          List targetList,
                          AABB filterAabb,
                          MinMaxBounds.Doubles filterRange,
                          Vec3 filterOrigin) {
        this.mode = mode;
        this.component = component;
        this.exceptEntity = exceptEntity;
        this.entityPredicate = entityPredicate;
        this.targetList = targetList;
        this.filterAabb = filterAabb;
        this.filterRange = filterRange;
        this.filterOrigin = filterOrigin;
    }

    public static void setAbortableFactory(IEntityCommandAbortableFactory factory) {
        abortableFactory = factory;
    }

    private static IEntityCommandAbortableFactory getAbortableFactory() {
        IEntityCommandAbortableFactory factory = abortableFactory;
        if (factory != null) {
            return factory;
        }
        try {
            Class<?> cls = Class.forName(ABORTABLE_ADAPTER_CLASS_NAME, true, EntityCommand.class.getClassLoader());
            IEntityCommandAbortableFactory created =
                    (IEntityCommandAbortableFactory) cls.getDeclaredConstructor().newInstance();
            abortableFactory = created;
            return created;
        } catch (Throwable t) {
            throw new IllegalStateException("Cannot initialize EntityCommandAbortableAdapter", t);
        }
    }

    @Override
    public Component get() {
        return component;
    }

    @Override
    public Object apply(Object arg) {
        if (mode == MODE_ENTITY_DISPLAY_NAME_FN) {
            return ((Entity) arg).getDisplayName();
        }
        return Component.translatable("commands.forge.entity.list.invalidworld", new Object[]{arg});
    }

    @Override
    public void accept(Object entityObj) {
        if (mode != MODE_LEVEL_ENTITY_CONSUMER || !(entityObj instanceof Entity entity)) {
            return;
        }
        if (isFiltered(entity)) {
            return;
        }
        if (entity != exceptEntity && (entityPredicate == null || entityPredicate.test(entity))) {
            targetList.add(entity);
        }
    }

    @Override
    public boolean test(Object entityObj) {
        if (mode != MODE_SELECTOR_PREDICATE || !(entityObj instanceof Entity entity)) {
            return false;
        }
        if (isFiltered(entity)) {
            return false;
        }
        if (entityPredicate != null && !entityPredicate.test(entity)) {
            return false;
        }
        if (filterAabb != null && !filterAabb.intersects(entity.getBoundingBox())) {
            return false;
        }
        if (filterRange != null && !filterRange.isAny() && !filterRange.matchesSqr(entity.distanceToSqr(filterOrigin))) {
            return false;
        }
        return true;
    }

    @Override
    public int compare(Object o1, Object o2) {
        if (o1 instanceof Pair<?, ?> a && o2 instanceof Pair<?, ?> b) {
            int av = (Integer) a.getRight();
            int bv = (Integer) b.getRight();
            return av == bv
                    ? String.valueOf(a.getKey()).compareTo(String.valueOf(b.getKey()))
                    : Integer.compare(bv, av);
        }
        if (o1 instanceof Object2IntMap.Entry<?> a && o2 instanceof Object2IntMap.Entry<?> b) {
            return Integer.compare(b.getIntValue(), a.getIntValue());
        }
        if (o1 instanceof Map.Entry<?, ?> a && o2 instanceof Map.Entry<?, ?> b) {
            int av = (Integer) a.getValue();
            int bv = (Integer) b.getValue();
            return av == bv
                    ? String.valueOf(a.getKey()).compareTo(String.valueOf(b.getKey()))
                    : Integer.compare(bv, av);
        }
        return 0;
    }

    // =========================================================================
    // 0. Forge EntityCommand$EntityListCommand
    // =========================================================================

    public static int execute(CommandSourceStack sender, String filter, ResourceKey<Level> dim) throws CommandSyntaxException {
        String cleanFilter = filter.replace("?", ".?").replace("*", ".*?");
        Set<ResourceLocation> names = new HashSet<>();
        for (ResourceLocation n : ForgeRegistries.ENTITY_TYPES.getKeys()) {
            if (n != null && n.toString().matches(cleanFilter)) {
                names.add(n);
            }
        }
        if (names.isEmpty()) {
            throw INVALID_FILTER.create();
        } else {
            ServerLevel level = sender.getServer().getLevel(dim);
            if (level == null) {
                throw INVALID_DIMENSION.create(dim);
            } else {
                Map<ResourceLocation, MutablePair<Integer, Map<ChunkPos, Integer>>> list = Maps.newHashMap();
                for (Object o : EntityStorageHooks.INSTANCE.entityGetterGetAllHook(level.getEntities().getAll())) {
                    if (!(o instanceof Entity ex) || isFiltered(ex)) {
                        continue;
                    }
                    ResourceLocation entityKey = ForgeRegistries.ENTITY_TYPES.getKey(ex.getType());
                    MutablePair<Integer, Map<ChunkPos, Integer>> info = list.get(entityKey);
                    if (info == null) {
                        info = MutablePair.of(0, Maps.newHashMap());
                        list.put(entityKey, info);
                    }
                    ChunkPos chunk = new ChunkPos(ex.blockPosition());
                    info.left = info.left + 1;
                    info.right.put(chunk, info.right.getOrDefault(chunk, 0) + 1);
                }
                if (names.size() != 1) {
                    List<Pair<ResourceLocation, Integer>> info = getPairs(list, names);
                    if (info.isEmpty()) {
                        throw NO_ENTITIES.create();
                    } else {
                        int totalCount = 0;
                        for (Pair<ResourceLocation, Integer> pair : info) {
                            totalCount += pair.getRight();
                        }
                        sender.sendSuccess(
                                new EntityCommand(Component.translatable("commands.forge.entity.list.multiple.header", new Object[]{totalCount})),
                                false
                        );
                        for (Pair<ResourceLocation, Integer> ex : info) {
                            sender.sendSuccess(
                                    new EntityCommand(Component.literal("  " + ex.getValue() + ": " + ex.getKey())),
                                    false
                            );
                        }
                        return info.size();
                    }
                } else {
                    ResourceLocation name = names.iterator().next();
                    Pair<Integer, Map<ChunkPos, Integer>> info = list.get(name);
                    if (info == null) {
                        throw NO_ENTITIES.create();
                    } else {
                        sender.sendSuccess(
                                new EntityCommand(Component.translatable("commands.forge.entity.list.single.header", name, info.getLeft())),
                                false
                        );
                        List<Map.Entry<ChunkPos, Integer>> toSort = new ArrayList<>(info.getRight().entrySet());
                        toSort.sort(HELPER);
                        long limit = 10L;

                        for (Map.Entry<ChunkPos, Integer> e : toSort) {
                            if (limit-- == 0L) {
                                break;
                            }

                            sender.sendSuccess(
                                    new EntityCommand(Component.literal("  " + e.getValue() + ": " + e.getKey().x + ", " + e.getKey().z)),
                                    false
                            );
                        }

                        return toSort.size();
                    }
                }
            }
        }
    }

    // =========================================================================
    // 1. LevelEntityGetterAdapter (6 instance methods)
    // =========================================================================

    public static EntityAccess adapterGetById(LevelEntityGetterAdapter<?> self, int id) {
        if (self == null || SimpleRemoveUtil.INSTANCE.checkIsRemovedAndUpdate(id)) {
            return null;
        }
        EntityLookup<?> lookup = self.visibleEntities;
        if (lookup == null) {
            return null;
        }
        EntityAccess raw = lookup.byId != null ? (EntityAccess) lookup.byId.get(id) : lookup.getEntity(id);
        Object filtered = EntityStorageHooks.INSTANCE.entityGetterGetHook(raw, id);
        if (filtered instanceof EntityAccess access && !isFiltered(access)) {
            return access;
        }
        return null;
    }

    public static EntityAccess adapterGetByUuid(LevelEntityGetterAdapter<?> self, UUID uuid) {
        if (self == null || uuid == null || SimpleRemoveUtil.INSTANCE.checkIsRemovedAndUpdate(uuid)) {
            return null;
        }
        EntityLookup<?> lookup = self.visibleEntities;
        if (lookup == null) {
            return null;
        }
        EntityAccess raw = lookup.byUuid != null ? (EntityAccess) lookup.byUuid.get(uuid) : lookup.getEntity(uuid);
        Object filtered = EntityStorageHooks.INSTANCE.entityGetterGetHook(raw, uuid);
        if (filtered instanceof EntityAccess access && !isFiltered(access)) {
            return access;
        }
        return null;
    }

    public static Iterable adapterGetAll(LevelEntityGetterAdapter<?> self) {
        if (self == null) {
            return Collections.emptyList();
        }
        EntityLookup<?> lookup = self.visibleEntities;
        if (lookup == null) {
            return Collections.emptyList();
        }
        Iterable<?> raw = lookup.byId != null
                ? Iterables.unmodifiableIterable(lookup.byId.values())
                : lookup.getAllEntities();
        return EntityStorageHooks.INSTANCE.entityGetterGetAllHook(raw);
    }

    public static void adapterGetByType(LevelEntityGetterAdapter<?> self,
                                        EntityTypeTest typeTest,
                                        AbortableIterationConsumer consumer) {
        if (self == null || typeTest == null || consumer == null) {
            return;
        }
        EntityLookup<?> lookup = self.visibleEntities;
        if (lookup == null) {
            return;
        }
        Iterable<?> raw = lookup.byId != null ? lookup.byId.values() : lookup.getAllEntities();
        Iterable<?> visible = EntityStorageHooks.INSTANCE.entityGetterGetAllHook(raw);
        for (Object elem : visible) {
            if (isFiltered(elem)) {
                continue;
            }
            Object casted = typeTest.tryCast(elem);
            if (casted != null && !isFiltered(casted)) {
                AbortableIterationConsumer.Continuation cont = consumer.accept(casted);
                if (cont != null && cont.shouldAbort()) {
                    return;
                }
            }
        }
    }

    public static void adapterGetByAabb(LevelEntityGetterAdapter<?> self, AABB aabb, Consumer consumer) {
        if (self == null || aabb == null || consumer == null) {
            return;
        }
        EntitySectionStorage<?> sections = self.sectionStorage;
        if (sections == null) {
            return;
        }
        Consumer<Object> filteredConsumer = EntityStorageHooks.INSTANCE.filterConsumer(consumer);
        AbortableIterationConsumer<Object> bridge = getAbortableFactory().forConsumerBridge(filteredConsumer);
        sections.getEntities(aabb, (AbortableIterationConsumer) bridge);
    }

    public static void adapterGetByTypeAabb(LevelEntityGetterAdapter<?> self,
                                            EntityTypeTest typeTest,
                                            AABB aabb,
                                            AbortableIterationConsumer consumer) {
        if (self == null || typeTest == null || aabb == null || consumer == null) {
            return;
        }
        EntitySectionStorage<?> sections = self.sectionStorage;
        if (sections == null) {
            return;
        }
        AbortableIterationConsumer<Object> filtered = EntityStorageHooks.INSTANCE.filterAbortableConsumer(consumer);
        AbortableIterationConsumer<Object> wrapped = getAbortableFactory().forFilterOnly(filtered);
        sections.getEntities(typeTest, aabb, (AbortableIterationConsumer) wrapped);
    }

    // =========================================================================
    // 2. Level (4 instance methods)
    // =========================================================================

    public static List levelGetEntitiesByEntity(Level self, Entity except, AABB aabb, Predicate predicate) {
        self.getProfiler().incrementCounter("getEntities");
        List<Entity> list = Lists.newArrayList();
        LevelEntityGetter<Entity> getter = getLevelEntityGetter(self);
        if (getter != null) {
            getter.get(aabb, (Consumer) new EntityCommand(except, predicate, list));
        }
        for (PartEntity<?> p : self.getPartEntities()) {
            if (p == null || isFiltered(p)) {
                continue;
            }
            if (p != except && p.getBoundingBox().intersects(aabb) && (predicate == null || predicate.test(p))) {
                list.add(p);
            }
        }
        return list;
    }

    public static List levelGetEntitiesByTypeAabb(Level self, EntityTypeTest typeTest, AABB aabb, Predicate predicate) {
        List<Object> list = Lists.newArrayList();
        levelGetEntitiesByTypeAabbLimit(self, typeTest, aabb, predicate, list, Integer.MAX_VALUE);
        return list;
    }

    public static void levelGetEntitiesByTypeAabbList(Level self,
                                                      EntityTypeTest typeTest,
                                                      AABB aabb,
                                                      Predicate predicate,
                                                      List out) {
        levelGetEntitiesByTypeAabbLimit(self, typeTest, aabb, predicate, out, Integer.MAX_VALUE);
    }

    public static void levelGetEntitiesByTypeAabbLimit(Level self,
                                                       EntityTypeTest typeTest,
                                                       AABB aabb,
                                                       Predicate predicate,
                                                       List out,
                                                       int limit) {
        self.getProfiler().incrementCounter("getEntities");
        LevelEntityGetter<Entity> getter = getLevelEntityGetter(self);
        if (getter != null) {
            AbortableIterationConsumer<Object> collector = getAbortableFactory().forQueryCollect(predicate, out, limit);
            getter.get(typeTest, aabb, (AbortableIterationConsumer) collector);
        }
        for (PartEntity<?> p : self.getPartEntities()) {
            if (p == null || isFiltered(p)) {
                continue;
            }
            Object casted = typeTest.tryCast(p);
            if (casted instanceof Entity entity
                    && !isFiltered(entity)
                    && entity.getBoundingBox().intersects(aabb)
                    && (predicate == null || predicate.test(entity))) {
                out.add(entity);
                if (out.size() >= limit) {
                    break;
                }
            }
        }
    }

    // =========================================================================
    // 3. ServerLevel (10 instance methods)
    // =========================================================================

    public static List serverLevelGetEntities(ServerLevel self, EntityTypeTest typeTest, Predicate predicate) {
        List<Object> list = Lists.newArrayList();
        serverLevelGetEntitiesLimit(self, typeTest, predicate, list, Integer.MAX_VALUE);
        return list;
    }

    public static void serverLevelGetEntitiesList(ServerLevel self,
                                                  EntityTypeTest typeTest,
                                                  Predicate predicate,
                                                  List out) {
        serverLevelGetEntitiesLimit(self, typeTest, predicate, out, Integer.MAX_VALUE);
    }

    public static void serverLevelGetEntitiesLimit(ServerLevel self,
                                                   EntityTypeTest typeTest,
                                                   Predicate predicate,
                                                   List out,
                                                   int limit) {
        LevelEntityGetter<Entity> getter = self.getEntities();
        if (getter != null) {
            AbortableIterationConsumer<Object> collector = getAbortableFactory().forQueryCollect(predicate, out, limit);
            getter.get(typeTest, (AbortableIterationConsumer) collector);
        }
    }

    public static Iterable serverLevelGetAllEntities(ServerLevel self) {
        LevelEntityGetter<Entity> getter = self.getEntities();
        Iterable<?> raw = getter != null ? getter.getAll() : Collections.emptyList();
        return EntityStorageHooks.INSTANCE.entityGetterGetAllHook(raw);
    }

    public static Entity serverLevelGetEntityById(ServerLevel self, int id) {
        if (self == null || SimpleRemoveUtil.INSTANCE.checkIsRemovedAndUpdate(id)) {
            return null;
        }
        LevelEntityGetter<Entity> getter = self.getEntities();
        Object raw = getter != null ? getter.get(id) : null;
        Object filtered = EntityStorageHooks.INSTANCE.entityGetterGetHook(raw, id);
        return (filtered instanceof Entity e && !isFiltered(e)) ? e : null;
    }

    public static Entity serverLevelGetEntityByUuid(ServerLevel self, UUID uuid) {
        if (self == null || uuid == null || SimpleRemoveUtil.INSTANCE.checkIsRemovedAndUpdate(uuid)) {
            return null;
        }
        LevelEntityGetter<Entity> getter = self.getEntities();
        Object raw = getter != null ? getter.get(uuid) : null;
        Object filtered = EntityStorageHooks.INSTANCE.entityGetterGetHook(raw, uuid);
        return (filtered instanceof Entity e && !isFiltered(e)) ? e : null;
    }

    public static Entity serverLevelGetEntityOrPart(ServerLevel self, int id) {
        if (self == null || SimpleRemoveUtil.INSTANCE.checkIsRemovedAndUpdate(id)) {
            return null;
        }
        Entity entity = serverLevelGetEntityById(self, id);
        if (entity != null) {
            return entity;
        }
        Entity part = self.dragonParts.get(id);
        if (part == null) {
            return null;
        }
        Object filtered = EntityStorageHooks.INSTANCE.entityGetterGetHook(part, id);
        return (filtered instanceof Entity e && !isFiltered(e)) ? e : null;
    }

    public static void serverLevelAddPlayer(ServerLevel self, ServerPlayer player) {
        if (MinecraftForge.EVENT_BUS.post(new EntityJoinLevelEvent(player, self))) {
            return;
        }
        Entity entity = serverLevelGetEntityByUuid(self, player.getUUID());
        if (entity != null) {
            ServerLevel.LOGGER.warn("Force-added player with duplicate UUID {}", (Object) player.getUUID().toString());
            entity.unRide();
            if (entity instanceof ServerPlayer duplicate) {
                self.removePlayerImmediately(duplicate, Entity.RemovalReason.DISCARDED);
            }
        }
        self.entityManager.addNewEntityWithoutEvent(player);
        player.onAddedToWorld();
    }

    public static String serverLevelGetWatchdogStats(ServerLevel self) {
        Iterable<?> entities = EntityStorageHooks.INSTANCE.entityGetterGetAllHook(
                self.entityManager.getEntityGetter().getAll());
        String entityTypes = formatTopEntityTypeCounts(entities);
        List<TickingBlockEntity> blockTickers = getBlockEntityTickers(self);
        String blockEntityTypes = formatTopBlockEntityTypeCounts(blockTickers);
        return String.format(
                Locale.ROOT,
                "players: %s, entities: %s [%s], block_entities: %d [%s], block_ticks: %d, fluid_ticks: %d, chunk_source: %s",
                self.players().size(),
                self.entityManager.gatherStats(),
                entityTypes,
                blockTickers.size(),
                blockEntityTypes,
                self.getBlockTicks().count(),
                self.getFluidTicks().count(),
                self.gatherChunkSourceStats()
        );
    }

    public static void serverLevelSaveDebugReport(ServerLevel self, Path path) throws IOException {
        ChunkMap chunkmap = self.getChunkSource().chunkMap;
        List<TickingBlockEntity> blockTickers = getBlockEntityTickers(self);

        try (Writer writer = Files.newBufferedWriter(path.resolve("stats.txt"))) {
            writer.write(String.format(Locale.ROOT, "spawning_chunks: %d\n",
                    chunkmap.getDistanceManager().getNaturalSpawnChunkCount()));
            NaturalSpawner.SpawnState spawnState = self.getChunkSource().getLastSpawnState();
            if (spawnState != null) {
                for (Object2IntMap.Entry<MobCategory> entry : spawnState.getMobCategoryCounts().object2IntEntrySet()) {
                    writer.write(String.format(Locale.ROOT, "spawn_count.%s: %d\n",
                            entry.getKey().getName(), entry.getIntValue()));
                }
            }
            writer.write(String.format(Locale.ROOT, "entities: %s\n", self.entityManager.gatherStats()));
            writer.write(String.format(Locale.ROOT, "block_entity_tickers: %d\n", blockTickers.size()));
            writer.write(String.format(Locale.ROOT, "block_ticks: %d\n", self.getBlockTicks().count()));
            writer.write(String.format(Locale.ROOT, "fluid_ticks: %d\n", self.getFluidTicks().count()));
            writer.write("distance_manager: " + chunkmap.getDistanceManager().getDebugStatus() + "\n");
            writer.write(String.format(Locale.ROOT, "pending_tasks: %d\n", self.getChunkSource().getPendingTasksCount()));
        }

        CrashReport crashreport = new CrashReport("Level dump", new Exception("dummy"));
        self.fillReportDetails(crashreport);

        try (Writer writer3 = Files.newBufferedWriter(path.resolve("example_crash.txt"))) {
            writer3.write(crashreport.getFriendlyReport());
        }

        try (Writer writer4 = Files.newBufferedWriter(path.resolve("chunks.csv"))) {
            invokeChunkMapDumpChunks(chunkmap, writer4);
        }

        try (Writer writer5 = Files.newBufferedWriter(path.resolve("entity_chunks.csv"))) {
            self.entityManager.dumpSections(writer5);
        }

        try (Writer writer1 = Files.newBufferedWriter(path.resolve("entities.csv"))) {
            dumpFilteredEntitiesCsv(writer1, EntityStorageHooks.INSTANCE.entityGetterGetAllHook(self.getEntities().getAll()));
        }

        try (Writer writer2 = Files.newBufferedWriter(path.resolve("block_entities.csv"))) {
            dumpBlockEntityTickersCsv(writer2, blockTickers);
        }
    }

    // =========================================================================
    // 4. ClientLevel (3 instance methods; Level first param avoids ClientLevel linkage)
    // =========================================================================

    public static Iterable clientLevelEntitiesForRendering(Level self) {
        if (self == null) {
            return Collections.emptyList();
        }
        LevelEntityGetter<Entity> getter = getLevelEntityGetter(self);
        Iterable<?> raw = getter != null ? getter.getAll() : Collections.emptyList();
        return EntityStorageHooks.INSTANCE.entityGetterGetAllHook(raw);
    }

    public static Entity clientLevelGetEntityById(Level self, int id) {
        if (self == null || SimpleRemoveUtil.INSTANCE.checkIsRemovedAndUpdate(id)) {
            return null;
        }
        LevelEntityGetter<Entity> getter = getLevelEntityGetter(self);
        Object raw = getter != null ? getter.get(id) : null;
        Object filtered = EntityStorageHooks.INSTANCE.entityGetterGetHook(raw, id);
        return (filtered instanceof Entity e && !isFiltered(e)) ? e : null;
    }

    public static void clientLevelRemoveEntity(Level self, int id, Entity.RemovalReason reason) {
        if (self == null) {
            return;
        }
        // Removal path MUST perform a raw lookup so already-marked entities still run setRemoved/onClientRemoval.
        Object raw = EntityStorageHooks.INSTANCE.entityForRemovalFromLevel(self, id);
        if (raw == null) {
            LevelEntityGetter<Entity> getter = getLevelEntityGetter(self);
            if (getter != null) {
                raw = getter.get(id);
            }
        }
        if (raw instanceof Entity entity) {
            entity.setRemoved(reason);
            entity.onClientRemoval();
        }
    }

    // =========================================================================
    // 5. EntitySelector (6 instance methods + 1 static method)
    // =========================================================================

    public static List selectorFindEntities(EntitySelector self, CommandSourceStack source) throws CommandSyntaxException {
        List raw = selectorFindEntitiesRaw(self, source);
        List filtered = EntityStorageHooks.INSTANCE.filterSelectorList(raw);
        FeatureFlagSet enabled = source.enabledFeatures();
        List<Entity> out = new ArrayList<>(filtered.size());
        for (Object o : filtered) {
            if (o instanceof Entity entity && !isFiltered(entity) && entity.getType().isEnabled(enabled)) {
                out.add(entity);
            }
        }
        return List.copyOf(out);
    }

    public static List selectorFindEntitiesRaw(EntitySelector self, CommandSourceStack source) throws CommandSyntaxException {
        selectorCheckPermissions(self, source);
        if (!self.includesEntities()) {
            return selectorFindPlayers(self, source);
        }
        String playerName = readSelectorPlayerName(self);
        if (playerName != null) {
            ServerPlayer sp = source.getServer().getPlayerList().getPlayerByName(playerName);
            return (sp == null || isFiltered(sp)) ? Collections.emptyList() : Lists.newArrayList(sp);
        }
        UUID entityUuid = readSelectorEntityUuid(self);
        if (entityUuid != null) {
            if (SimpleRemoveUtil.INSTANCE.checkIsRemovedAndUpdate(entityUuid)) {
                return Collections.emptyList();
            }
            for (ServerLevel serverLevel : source.getServer().getAllLevels()) {
                Entity entity = serverLevelGetEntityByUuid(serverLevel, entityUuid);
                if (entity != null && !isFiltered(entity)) {
                    return Lists.newArrayList(entity);
                }
            }
            return Collections.emptyList();
        }
        Vec3 pos = readSelectorPosition(self).apply(source.getPosition());
        Predicate<Entity> predicate = buildSelectorPredicate(self, pos);
        if (self.isSelfSelector()) {
            Entity srcEntity = source.getEntity();
            return (srcEntity != null && !isFiltered(srcEntity) && predicate.test(srcEntity))
                    ? Lists.newArrayList(srcEntity)
                    : Collections.emptyList();
        }
        List<Entity> list = Lists.newArrayList();
        if (self.isWorldLimited()) {
            selectorAddEntities(self, list, source.getLevel(), pos, predicate);
        } else {
            for (ServerLevel serverLevel : source.getServer().getAllLevels()) {
                selectorAddEntities(self, list, serverLevel, pos, predicate);
            }
        }
        List visible = filterEntityListStrict(list);
        return filterEntityListStrict(selectorSortAndLimit(self, pos, visible));
    }

    public static void selectorAddEntities(EntitySelector self,
                                           List list,
                                           ServerLevel level,
                                           Vec3 pos,
                                           Predicate predicate) {
        int limit = readSelectorResultLimit(self);
        if (list.size() < limit) {
            EntityTypeTest type = readSelectorType(self);
            AABB aabb = readSelectorAabb(self);
            if (aabb != null) {
                levelGetEntitiesByTypeAabbLimit(level, type, aabb.move(pos), predicate, list, limit);
            } else {
                serverLevelGetEntitiesLimit(level, type, predicate, list, limit);
            }
        }
    }

    public static Entity selectorFindSingleEntity(EntitySelector self, CommandSourceStack source) throws CommandSyntaxException {
        selectorCheckPermissions(self, source);
        List list = filterEntityListStrict(selectorFindEntities(self, source));
        if (list.isEmpty()) {
            throw EntityArgument.NO_ENTITIES_FOUND.create();
        }
        if (list.size() > 1) {
            throw EntityArgument.ERROR_NOT_SINGLE_ENTITY.create();
        }
        Object checked = EntityStorageHooks.INSTANCE.filterRequiredSingleEntity(list.get(0));
        if (!(checked instanceof Entity entity) || isFiltered(entity)) {
            throw EntityArgument.NO_ENTITIES_FOUND.create();
        }
        return entity;
    }

    public static List selectorFindPlayers(EntitySelector self, CommandSourceStack source) throws CommandSyntaxException {
        selectorCheckPermissions(self, source);
        String playerName = readSelectorPlayerName(self);
        if (playerName != null) {
            ServerPlayer sp = source.getServer().getPlayerList().getPlayerByName(playerName);
            return (sp == null || isFiltered(sp)) ? Collections.emptyList() : Lists.newArrayList(sp);
        }
        UUID entityUuid = readSelectorEntityUuid(self);
        if (entityUuid != null) {
            if (SimpleRemoveUtil.INSTANCE.checkIsRemovedAndUpdate(entityUuid)) {
                return Collections.emptyList();
            }
            ServerPlayer sp = source.getServer().getPlayerList().getPlayer(entityUuid);
            return (sp == null || isFiltered(sp)) ? Collections.emptyList() : Lists.newArrayList(sp);
        }
        Vec3 pos = readSelectorPosition(self).apply(source.getPosition());
        Predicate<Entity> predicate = buildSelectorPredicate(self, pos);
        if (self.isSelfSelector()) {
            if (source.getEntity() instanceof ServerPlayer sp && !isFiltered(sp) && predicate.test(sp)) {
                return Lists.newArrayList(sp);
            }
            return Collections.emptyList();
        }
        int limit = readSelectorResultLimit(self);
        List<ServerPlayer> list = Lists.newArrayList();
        if (self.isWorldLimited()) {
            for (ServerPlayer sp : source.getLevel().players()) {
                if (sp != null && !isFiltered(sp) && predicate.test(sp)) {
                    list.add(sp);
                    if (list.size() >= limit) {
                        break;
                    }
                }
            }
        } else {
            for (ServerPlayer sp : source.getServer().getPlayerList().getPlayers()) {
                if (sp != null && !isFiltered(sp) && predicate.test(sp)) {
                    list.add(sp);
                    if (list.size() >= limit) {
                        return filterEntityListStrict(list);
                    }
                }
            }
        }
        List visible = filterEntityListStrict(list);
        return filterEntityListStrict(selectorSortAndLimit(self, pos, visible));
    }

    public static ServerPlayer selectorFindSinglePlayer(EntitySelector self, CommandSourceStack source) throws CommandSyntaxException {
        selectorCheckPermissions(self, source);
        List list = filterEntityListStrict(selectorFindPlayers(self, source));
        if (list.size() != 1) {
            throw EntityArgument.NO_PLAYERS_FOUND.create();
        }
        Object checked = EntityStorageHooks.INSTANCE.filterRequiredSinglePlayer(list.get(0));
        if (!(checked instanceof ServerPlayer player) || isFiltered(player)) {
            throw EntityArgument.NO_PLAYERS_FOUND.create();
        }
        return player;
    }

    public static Component selectorJoinNames(List entities) {
        List filtered = filterEntityListStrict(entities);
        return ComponentUtils.formatList(filtered, (Function) DISPLAY_NAME_FN);
    }

    // =========================================================================
    // 6. EntityArgument (6 static methods)
    // =========================================================================

    public static Entity argGetEntity(CommandContext ctx, String name) throws CommandSyntaxException {
        EntitySelector selector = (EntitySelector) ctx.getArgument(name, EntitySelector.class);
        return selectorFindSingleEntity(selector, (CommandSourceStack) ctx.getSource());
    }

    public static Collection argGetOptionalEntities(CommandContext ctx, String name) throws CommandSyntaxException {
        EntitySelector selector = (EntitySelector) ctx.getArgument(name, EntitySelector.class);
        return filterEntityListStrict(selectorFindEntities(selector, (CommandSourceStack) ctx.getSource()));
    }

    public static Collection argGetEntities(CommandContext ctx, String name) throws CommandSyntaxException {
        Collection collection = argGetOptionalEntities(ctx, name);
        return EntityStorageHooks.INSTANCE.filterRequiredEntities(collection);
    }

    public static Collection argGetOptionalPlayers(CommandContext ctx, String name) throws CommandSyntaxException {
        EntitySelector selector = (EntitySelector) ctx.getArgument(name, EntitySelector.class);
        return filterEntityListStrict(selectorFindPlayers(selector, (CommandSourceStack) ctx.getSource()));
    }

    public static ServerPlayer argGetPlayer(CommandContext ctx, String name) throws CommandSyntaxException {
        EntitySelector selector = (EntitySelector) ctx.getArgument(name, EntitySelector.class);
        return selectorFindSinglePlayer(selector, (CommandSourceStack) ctx.getSource());
    }

    public static Collection argGetPlayers(CommandContext ctx, String name) throws CommandSyntaxException {
        EntitySelector selector = (EntitySelector) ctx.getArgument(name, EntitySelector.class);
        List list = filterEntityListStrict(selectorFindPlayers(selector, (CommandSourceStack) ctx.getSource()));
        return EntityStorageHooks.INSTANCE.filterRequiredPlayers(list);
    }

    // =========================================================================
    // 7. Vanilla Command & Chat Component Selector Callers (6 instance methods)
    // =========================================================================

    public static Component messagePartToComponent(MessageArgument.Part self, CommandSourceStack source) throws CommandSyntaxException {
        EntitySelector selector = self.getSelector();
        List list = selector != null ? selectorFindEntities(selector, source) : Collections.emptyList();
        return selectorJoinNames(list);
    }

    public static Collection scoreHolderGetNames(ScoreHolderArgument.SelectorResult self,
                                                 CommandSourceStack source,
                                                 Supplier wildcard) throws CommandSyntaxException {
        EntitySelector selector = readScoreHolderSelector(self);
        List list = selector != null ? filterEntityListStrict(selectorFindEntities(selector, source)) : Collections.emptyList();
        if (list.isEmpty()) {
            throw EntityArgument.NO_ENTITIES_FOUND.create();
        }
        List<String> names = Lists.newArrayList();
        for (Object o : list) {
            if (o instanceof Entity entity && !isFiltered(entity)) {
                names.add(entity.getScoreboardName());
            }
        }
        if (names.isEmpty()) {
            throw EntityArgument.NO_ENTITIES_FOUND.create();
        }
        return names;
    }

    public static Collection gameProfileGetNames(GameProfileArgument.SelectorResult self,
                                                 CommandSourceStack source) throws CommandSyntaxException {
        EntitySelector selector = readGameProfileSelector(self);
        List list = selector != null ? filterEntityListStrict(selectorFindPlayers(selector, source)) : Collections.emptyList();
        if (list.isEmpty()) {
            throw EntityArgument.NO_PLAYERS_FOUND.create();
        }
        List<GameProfile> profiles = Lists.newArrayList();
        for (Object o : list) {
            if (o instanceof ServerPlayer player && !isFiltered(player)) {
                profiles.add(player.getGameProfile());
            }
        }
        if (profiles.isEmpty()) {
            throw EntityArgument.NO_PLAYERS_FOUND.create();
        }
        return profiles;
    }

    public static Stream entityDataSourceGetData(EntityDataSource self, CommandSourceStack source) throws CommandSyntaxException {
        EntitySelector selector = self.compiledSelector();
        if (selector == null) {
            return Stream.empty();
        }
        List list = filterEntityListStrict(selectorFindEntities(selector, source));
        List<CompoundTag> tags = new ArrayList<>(list.size());
        for (Object o : list) {
            if (o instanceof Entity entity && !isFiltered(entity)) {
                tags.add(NbtPredicate.getEntityTagToCompare(entity));
            }
        }
        return tags.stream();
    }

    public static String scoreContentsFindTargetName(ScoreContents self, CommandSourceStack source) throws CommandSyntaxException {
        EntitySelector selector = self.getSelector();
        if (selector != null) {
            List list = filterEntityListStrict(selectorFindEntities(selector, source));
            if (!list.isEmpty()) {
                if (list.size() != 1) {
                    throw EntityArgument.ERROR_NOT_SINGLE_ENTITY.create();
                }
                return ((Entity) list.get(0)).getScoreboardName();
            }
        }
        return self.getName();
    }

    public static MutableComponent selectorContentsResolve(SelectorContents self,
                                                           CommandSourceStack source,
                                                           Entity entity,
                                                           int recursionDepth) throws CommandSyntaxException {
        EntitySelector selector = self.getSelector();
        if (source != null && selector != null) {
            Optional<? extends Component> sep =
                    ComponentUtils.updateForEntity(source, self.getSeparator(), entity, recursionDepth);
            List list = filterEntityListStrict(selectorFindEntities(selector, source));
            return ComponentUtils.formatList(list, sep, (Function) DISPLAY_NAME_FN);
        }
        return Component.empty();
    }

    // =========================================================================
    // Shared Filtering & Reflection Helpers (zero lambda, zero forEach)
    // =========================================================================

    private static boolean isFiltered(Object value) {
        if (value == null) {
            return true;
        }
        if (EntityStorageHooks.INSTANCE.shouldFilterConsumed(value)) {
            return true;
        }
        if (SimpleRemoveUtil.INSTANCE.checkIsRemovedAndUpdate(value)) {
            return true;
        }
        if (value instanceof PartEntity<?> part) {
            Entity parent = part.getParent();
            if (parent != null
                    && (EntityStorageHooks.INSTANCE.shouldFilterConsumed(parent)
                    || SimpleRemoveUtil.INSTANCE.checkIsRemovedAndUpdate(parent))) {
                return true;
            }
        }
        return false;
    }

    private static List filterEntityListStrict(List source) {
        if (source == null || source.isEmpty()) {
            return new ArrayList<>();
        }
        List stage1 = EntityStorageHooks.INSTANCE.filterSelectorList(source);
        List out = new ArrayList<>(stage1.size());
        for (Object o : stage1) {
            if (!isFiltered(o)) {
                out.add(o);
            }
        }
        return out;
    }

    private static LevelEntityGetter<Entity> getLevelEntityGetter(Level level) {
        if (level == null) {
            return null;
        }
        if (level instanceof ServerLevel sl) {
            return sl.getEntities();
        }
        Method m = cachedLevelGetEntitiesMethod;
        if (m == null) {
            m = findDeclaredMethod(Level.class, new Class<?>[0], "getEntities", "m_142646_");
            if (m != null) {
                m.setAccessible(true);
                cachedLevelGetEntitiesMethod = m;
            }
        }
        if (m == null) {
            return null;
        }
        try {
            return (LevelEntityGetter<Entity>) m.invoke(level);
        } catch (InvocationTargetException ite) {
            Throwable cause = ite.getCause();
            if (cause instanceof RuntimeException re) throw re;
            if (cause instanceof Error err) throw err;
            throw new RuntimeException(cause);
        } catch (Throwable t) {
            throw new RuntimeException(t);
        }
    }

    private static List<TickingBlockEntity> getBlockEntityTickers(Level level) {
        Field f = cachedLevelBlockEntityTickersField;
        if (f == null) {
            f = findDeclaredField(Level.class, "blockEntityTickers", "f_151512_");
            if (f != null) {
                cachedLevelBlockEntityTickersField = f;
            }
        }
        if (f != null) {
            Object val = ClassUtil.getFieldValue(f, level);
            if (val instanceof List<?> list) {
                return (List<TickingBlockEntity>) list;
            }
        }
        return Collections.emptyList();
    }

    private static void invokeChunkMapDumpChunks(ChunkMap chunkMap, Writer writer) throws IOException {
        Method m = cachedChunkMapDumpChunksMethod;
        if (m == null) {
            m = findDeclaredMethod(ChunkMap.class, new Class<?>[]{Writer.class}, "dumpChunks", "m_140274_");
            if (m != null) {
                m.setAccessible(true);
                cachedChunkMapDumpChunksMethod = m;
            }
        }
        if (m == null) {
            return;
        }
        try {
            m.invoke(chunkMap, writer);
        } catch (InvocationTargetException ite) {
            Throwable cause = ite.getCause();
            if (cause instanceof IOException ioe) throw ioe;
            if (cause instanceof RuntimeException re) throw re;
            if (cause instanceof Error err) throw err;
            throw new IOException(cause);
        } catch (Throwable t) {
            throw new IOException(t);
        }
    }

    private static void dumpFilteredEntitiesCsv(Writer writer, Iterable<?> entities) throws IOException {
        CsvOutput csv = CsvOutput.builder()
                .addColumn("x")
                .addColumn("y")
                .addColumn("z")
                .addColumn("uuid")
                .addColumn("type")
                .addColumn("alive")
                .addColumn("display_name")
                .addColumn("custom_name")
                .build(writer);
        if (entities == null) {
            return;
        }
        for (Object o : entities) {
            if (!(o instanceof Entity entity) || isFiltered(entity)) {
                continue;
            }
            Component customName = entity.getCustomName();
            Component displayName = entity.getDisplayName();
            csv.writeRow(
                    entity.getX(),
                    entity.getY(),
                    entity.getZ(),
                    entity.getUUID(),
                    BuiltInRegistries.ENTITY_TYPE.getKey(entity.getType()),
                    entity.isAlive(),
                    displayName.getString(),
                    customName != null ? customName.getString() : null
            );
        }
    }

    private static void dumpBlockEntityTickersCsv(Writer writer, List<TickingBlockEntity> tickers) throws IOException {
        CsvOutput csv = CsvOutput.builder()
                .addColumn("x")
                .addColumn("y")
                .addColumn("z")
                .addColumn("type")
                .build(writer);
        for (TickingBlockEntity ticker : tickers) {
            BlockPos pos = ticker.getPos();
            csv.writeRow(pos.getX(), pos.getY(), pos.getZ(), ticker.getType());
        }
    }

    private static String formatTopEntityTypeCounts(Iterable<?> entities) {
        try {
            Object2IntOpenHashMap<String> counts = new Object2IntOpenHashMap<>();
            if (entities != null) {
                for (Object o : entities) {
                    if (!(o instanceof Entity e) || isFiltered(e)) {
                        continue;
                    }
                    ResourceLocation key = BuiltInRegistries.ENTITY_TYPE.getKey(e.getType());
                    counts.addTo(String.valueOf(key), 1);
                }
            }
            return formatTop5Counts(counts);
        } catch (Exception ignored) {
            return "";
        }
    }

    private static String formatTopBlockEntityTypeCounts(List<TickingBlockEntity> tickers) {
        try {
            Object2IntOpenHashMap<String> counts = new Object2IntOpenHashMap<>();
            for (TickingBlockEntity ticker : tickers) {
                if (ticker != null) {
                    counts.addTo(ticker.getType(), 1);
                }
            }
            return formatTop5Counts(counts);
        } catch (Exception ignored) {
            return "";
        }
    }

    private static String formatTop5Counts(Object2IntOpenHashMap<String> counts) {
        List<Object2IntMap.Entry<String>> entries = new ArrayList<>(counts.object2IntEntrySet());
        entries.sort(HELPER);
        StringBuilder sb = new StringBuilder();
        int limit = Math.min(5, entries.size());
        for (int i = 0; i < limit; i++) {
            Object2IntMap.Entry<String> entry = entries.get(i);
            if (i > 0) {
                sb.append(',');
            }
            sb.append(entry.getKey()).append(':').append(entry.getIntValue());
        }
        return sb.toString();
    }

    private static void selectorCheckPermissions(EntitySelector self, CommandSourceStack source) throws CommandSyntaxException {
        if (self.usesSelector() && !ForgeHooks.canUseEntitySelectors(source)) {
            throw EntityArgument.ERROR_SELECTORS_NOT_ALLOWED.create();
        }
    }

    private static Predicate<Entity> buildSelectorPredicate(EntitySelector self, Vec3 pos) {
        Predicate base = readSelectorPredicate(self);
        AABB rawAabb = readSelectorAabb(self);
        AABB movedAabb = rawAabb != null ? rawAabb.move(pos) : null;
        MinMaxBounds.Doubles range = readSelectorRange(self);
        return (Predicate) new EntityCommand(base, movedAabb, range, pos);
    }

    private static List selectorSortAndLimit(EntitySelector self, Vec3 pos, List list) {
        if (list.size() > 1) {
            BiConsumer order = readSelectorOrder(self);
            if (order != null) {
                order.accept(pos, list);
            }
        }
        int maxResults = readSelectorMaxResults(self);
        return list.subList(0, Math.min(maxResults, list.size()));
    }

    private static int readSelectorResultLimit(EntitySelector self) {
        BiConsumer order = readSelectorOrder(self);
        return order == EntitySelector.ORDER_ARBITRARY ? readSelectorMaxResults(self) : Integer.MAX_VALUE;
    }

    private static int readSelectorMaxResults(EntitySelector self) {
        Field f = cachedSelectorMaxResultsField;
        if (f == null) {
            f = findDeclaredField(EntitySelector.class, "maxResults", "f_121111_");
            if (f != null) cachedSelectorMaxResultsField = f;
        }
        if (f != null) {
            Object v = ClassUtil.getFieldValue(f, self);
            if (v instanceof Integer i) return i;
        }
        return self.getMaxResults();
    }

    private static Predicate readSelectorPredicate(EntitySelector self) {
        Field f = cachedSelectorPredicateField;
        if (f == null) {
            f = findDeclaredField(EntitySelector.class, "predicate", "f_121114_");
            if (f != null) cachedSelectorPredicateField = f;
        }
        return f != null ? (Predicate) ClassUtil.getFieldValue(f, self) : null;
    }

    private static MinMaxBounds.Doubles readSelectorRange(EntitySelector self) {
        Field f = cachedSelectorRangeField;
        if (f == null) {
            f = findDeclaredField(EntitySelector.class, "range", "f_121115_");
            if (f != null) cachedSelectorRangeField = f;
        }
        return f != null ? (MinMaxBounds.Doubles) ClassUtil.getFieldValue(f, self) : null;
    }

    private static Function<Vec3, Vec3> readSelectorPosition(EntitySelector self) {
        Field f = cachedSelectorPositionField;
        if (f == null) {
            f = findDeclaredField(EntitySelector.class, "position", "f_121116_");
            if (f != null) cachedSelectorPositionField = f;
        }
        return f != null ? (Function<Vec3, Vec3>) ClassUtil.getFieldValue(f, self) : null;
    }

    private static AABB readSelectorAabb(EntitySelector self) {
        Field f = cachedSelectorAabbField;
        if (f == null) {
            f = findDeclaredField(EntitySelector.class, "aabb", "f_121117_");
            if (f != null) cachedSelectorAabbField = f;
        }
        return f != null ? (AABB) ClassUtil.getFieldValue(f, self) : null;
    }

    private static BiConsumer readSelectorOrder(EntitySelector self) {
        Field f = cachedSelectorOrderField;
        if (f == null) {
            f = findDeclaredField(EntitySelector.class, "order", "f_121118_");
            if (f != null) cachedSelectorOrderField = f;
        }
        return f != null ? (BiConsumer) ClassUtil.getFieldValue(f, self) : null;
    }

    private static String readSelectorPlayerName(EntitySelector self) {
        Field f = cachedSelectorPlayerNameField;
        if (f == null) {
            f = findDeclaredField(EntitySelector.class, "playerName", "f_121120_");
            if (f != null) cachedSelectorPlayerNameField = f;
        }
        return f != null ? (String) ClassUtil.getFieldValue(f, self) : null;
    }

    private static UUID readSelectorEntityUuid(EntitySelector self) {
        Field f = cachedSelectorEntityUuidField;
        if (f == null) {
            f = findDeclaredField(EntitySelector.class, "entityUUID", "f_121121_");
            if (f != null) cachedSelectorEntityUuidField = f;
        }
        return f != null ? (UUID) ClassUtil.getFieldValue(f, self) : null;
    }

    private static EntityTypeTest readSelectorType(EntitySelector self) {
        Field f = cachedSelectorTypeField;
        if (f == null) {
            f = findDeclaredField(EntitySelector.class, "type", "f_121122_");
            if (f != null) cachedSelectorTypeField = f;
        }
        return f != null ? (EntityTypeTest) ClassUtil.getFieldValue(f, self) : null;
    }

    private static EntitySelector readScoreHolderSelector(ScoreHolderArgument.SelectorResult self) {
        Field f = cachedScoreHolderSelectorField;
        if (f == null) {
            f = findDeclaredField(ScoreHolderArgument.SelectorResult.class, "selector", "f_108254_");
            if (f != null) cachedScoreHolderSelectorField = f;
        }
        return f != null ? (EntitySelector) ClassUtil.getFieldValue(f, self) : null;
    }

    private static EntitySelector readGameProfileSelector(GameProfileArgument.SelectorResult self) {
        Field f = cachedGameProfileSelectorField;
        if (f == null) {
            f = findDeclaredField(GameProfileArgument.SelectorResult.class, "selector", "f_94603_");
            if (f != null) cachedGameProfileSelectorField = f;
        }
        return f != null ? (EntitySelector) ClassUtil.getFieldValue(f, self) : null;
    }

    private static Field findDeclaredField(Class<?> owner, String... names) {
        for (String name : names) {
            try {
                return ClassReflectionUtil.getDeclaredField(owner, name);
            } catch (NoSuchFieldException ignored) {
            } catch (Throwable ignored) {
                break;
            }
        }
        return null;
    }

    private static Method findDeclaredMethod(Class<?> owner, Class<?>[] params, String... names) {
        Method[] methods = ClassReflectionUtil.getDeclaredMethods(owner);
        for (String name : names) {
            for (Method m : methods) {
                if (name.equals(m.getName()) && Arrays.equals(m.getParameterTypes(), params)) {
                    return m;
                }
            }
        }
        return null;
    }

    private static @NotNull List<Pair<ResourceLocation, Integer>> getPairs(
            Map<ResourceLocation, MutablePair<Integer, Map<ChunkPos, Integer>>> list,
            Set<ResourceLocation> names) {
        List<Pair<ResourceLocation, Integer>> info = new ArrayList<>();
        for (Map.Entry<ResourceLocation, MutablePair<Integer, Map<ChunkPos, Integer>>> entry : list.entrySet()) {
            ResourceLocation key = entry.getKey();
            MutablePair<Integer, Map<ChunkPos, Integer>> value = entry.getValue();
            if (names.contains(key)) {
                Pair<ResourceLocation, Integer> of = Pair.of(key, value.left);
                info.add(of);
            }
        }
        info.sort(HELPER);
        return info;
    }
}
