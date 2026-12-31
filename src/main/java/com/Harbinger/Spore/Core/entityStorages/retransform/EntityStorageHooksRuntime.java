package com.Harbinger.Spore.Core.entityStorages.retransform;

import com.Harbinger.Spore.Core.entityStorages.*;
import com.Harbinger.Spore.Core.utils.LogUtil;
import com.Harbinger.Spore.Core.utils.simpleRemoval.SimpleRemoveUtil;
import com.Harbinger.Spore.sEvents.SporeEventBus;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import it.unimi.dsi.fastutil.ints.Int2ObjectMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.objects.ObjectIterator;
import net.minecraft.commands.arguments.EntityArgument;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.AbortableIterationConsumer;
import net.minecraft.util.ClassInstanceMultiMap;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.entity.*;

import java.util.*;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.stream.Stream;

/** Hidden implementation. Construction initializes data only; no self singleton or worker. */
@SuppressWarnings({"rawtypes", "unchecked"})
public final class EntityStorageHooksRuntime implements IEntityStorageHooks {
    private final Predicate<Object> removed;
    private final BiConsumer<Object, Boolean> ticker;
    private final EntityStorageTickScopes ticks;
    private final EntityStorageFields fields;

    public EntityStorageHooksRuntime() {
        this(new EntityStorageRemovalPredicate(), new EntityStorageGameTickAction());
    }

    /** Also permits isolated behavior verification without booting a game or native agent. */
    public EntityStorageHooksRuntime(Predicate<Object> removed, BiConsumer<Object, Boolean> ticker) {
        this.removed = Objects.requireNonNull(removed);
        this.ticker = Objects.requireNonNull(ticker);
        this.ticks = new EntityStorageTickScopes();
        this.fields = new EntityStorageFields();
    }

    @Override public void prewarm() {
        // Run before registering/retransforming: none of this resolution belongs in a hidden-flag window.
        Objects.requireNonNull(com.Harbinger.Spore.Core.utils.simpleRemoval.SimpleRemoveUtil.INSTANCE);
        Objects.requireNonNull(GameTickerUtil.INSTANCE);
        Class<?>[] dependencies = {
                SporeEntityByIdMap.class, SporeEntityByUuidMap.class, SporeKnownUuidsHashSet.class,
                SporeTrackedEntityMap.class, SporeEntityGetter.class, SporeEntityCallback.class,
                SporeEntitySection.class, ProtectedClassInstanceMultiMap.class,
                EntityStorageFields.class, EntityStorageTickScopes.class, EntityStorageGameTickAction.class,
                EntityStorageViews.VisiblePredicate.class, EntityStorageViews.FilteringConsumer.class,
                EntityStorageViews.EntityFilteringConsumer.class,
                EntityStorageViews.FilteringAbortableConsumer.class, EntityStorageViews.FilteringIterable.class,
                EntityStorageViews.FilteringIterator.class, EntityStorageViews.FilteringObjectIterator.class,
                EntityStorageViews.VisibleList.class, EntityStorageViews.VisibleCollection.class,
                EntityStorageViews.CollectionIterator.class, EntityStorageViews.SectionNormalizer.class
        };
        for (Class<?> dependency : dependencies) {
            try {
                Class.forName(dependency.getName(), true, dependency.getClassLoader());
            } catch (ClassNotFoundException impossible) {
                throw new IllegalStateException("Entity storage dependency could not be prepared", impossible);
            }
        }
    }

    @Override public boolean shouldFilter(Object value) { return value != null && removed.test(value); }

    @Override public boolean shouldRejectEntityAccess(Object value) {
        if (shouldFilter(value)) return true;
        return value instanceof EntityAccess entity
                && (shouldFilter(entity.getUUID()) || shouldFilter(Integer.valueOf(entity.getId())));
    }

    @Override public boolean shouldFilterConsumed(Object value) {
        return value == null || value instanceof Entity entity && entity.isRemoved()
                || shouldRejectEntityAccess(value);
    }

    @Override public boolean shouldFilterEntityElement(Object value) {
        if (value == null) return false;
        if (!EntityStorageRecursionGuard.enter(EntityStorageRecursionGuard.Phase.ENTITY_ELEMENT_FILTER)) {
            return false;
        }
        try {
            if (value instanceof Entity entity) {
                return shouldFilter(entity);
            }
            if (value instanceof ChunkMap.TrackedEntity tracked) {
                return shouldFilter(tracked);
            }
            return false;
        } catch (Throwable ignored) {
            return false;
        } finally {
            EntityStorageRecursionGuard.exit(EntityStorageRecursionGuard.Phase.ENTITY_ELEMENT_FILTER);
        }
    }

    @Override public boolean shouldRejectMultiMapElement(Object storage, Object value) {
        return isEntityMultiMap(storage) && shouldRejectEntityAccess(value);
    }

    @Override public Object filterEntityResult(Object value) {
        return value == null || shouldFilterConsumed(value) ? null : value;
    }

    @Override public Object entityForRemoval(Object value, int id) {
        if (!(value instanceof EntityLookup<?> lookup)) return null;
        return lookup.byId instanceof ISporeEntityIndex index ? index.sporeRawGet(id) : lookup.byId.get(id);
    }

    @Override public Object entityForRemovalFromLevel(Object value, int id) {
        if (value instanceof ServerLevel level) return entityForRemoval(level.entityManager.visibleEntityStorage, id);
        Object manager = clientManager(value);
        return manager instanceof TransientEntitySectionManager<?> transientManager
                ? entityForRemoval(transientManager.entityStorage, id) : null;
    }

    @Override public <T> Iterable<T> filterIterable(Iterable<T> source) {
        if (source == null || source instanceof EntityStorageViews.FilteringIterable<?>) return source;
        if (source instanceof List<T> list) return filterList(list);
        if (source instanceof Collection<T> collection) return new EntityStorageViews.VisibleCollection<>(this, collection);
        return new EntityStorageViews.FilteringIterable<>(this, source);
    }

    @Override public <T> List<T> filterList(List<T> source) {
        return source == null || source instanceof EntityStorageViews.VisibleList<?> ? source
                : new EntityStorageViews.VisibleList<>(this, source);
    }

    @Override public <T> List<T> filterSelectorList(List<T> source) {
        if (source == null || source.isEmpty()) {
            return new ArrayList<>();
        }
        List<T> filtered = new ArrayList<>(source.size());
        for (T value : source) {
            if (!shouldFilterConsumed(value)) {
                filtered.add(value);
            }
        }
        return filtered;
    }

    @Override public <T> Collection<T> filterCollection(Collection<T> source) {
        if (source == null || source instanceof EntityStorageViews.VisibleCollection<?>) return source;
        if (source instanceof List<T> list) return filterList(list);
        return new EntityStorageViews.VisibleCollection<>(this, source);
    }

    @Override public <T> Collection<T> filterSelectorCollection(Collection<T> source) {
        if (source == null || source.isEmpty()) {
            return new ArrayList<>();
        }
        List<T> filtered = new ArrayList<>(source.size());
        for (T value : source) {
            if (!shouldFilterConsumed(value)) {
                filtered.add(value);
            }
        }
        return filtered;
    }

    @Override public <T> Collection<T> filterRequiredEntities(Collection<T> source) throws CommandSyntaxException {
        Collection<T> filtered = filterSelectorCollection(source);
        if (filtered.isEmpty()) {
            throw EntityArgument.NO_ENTITIES_FOUND.create();
        }
        return filtered;
    }

    @Override public <T> Collection<T> filterRequiredPlayers(Collection<T> source) throws CommandSyntaxException {
        Collection<T> filtered = filterSelectorCollection(source);
        if (filtered.isEmpty()) {
            throw EntityArgument.NO_PLAYERS_FOUND.create();
        }
        return filtered;
    }

    @Override public Object filterRequiredSingleEntity(Object entity) throws CommandSyntaxException {
        if (entity == null || shouldFilterConsumed(entity)) {
            throw EntityArgument.NO_ENTITIES_FOUND.create();
        }
        return entity;
    }

    @Override public Object filterRequiredSinglePlayer(Object player) throws CommandSyntaxException {
        if (player == null || shouldFilterConsumed(player)) {
            throw EntityArgument.NO_PLAYERS_FOUND.create();
        }
        return player;
    }

    @Override public <T> Stream<T> filterStream(Stream<T> source) {
        return source == null ? null : source.filter(new EntityStorageViews.VisiblePredicate<>(this, null));
    }

    @Override public <T> Consumer<T> filterConsumer(Consumer<T> consumer) {
        return consumer == null || consumer instanceof EntityStorageViews.FilteringConsumer<?> ? consumer
                : new EntityStorageViews.FilteringConsumer<>(this, consumer);
    }

    @Override public <T> Consumer<T> wrapConsumer(Consumer<T> consumer) { return filterConsumer(consumer); }

    @Override public <T> Consumer<T> filterEntityConsumer(Consumer<T> consumer) {
        return consumer == null || consumer instanceof EntityStorageViews.EntityFilteringConsumer<?> ? consumer
                : new EntityStorageViews.EntityFilteringConsumer<>(this, consumer);
    }

    @Override public void forEachFiltered(Iterable<?> iterable, Consumer<Object> action) {
        Objects.requireNonNull(iterable);
        Objects.requireNonNull(action);
        iterable.forEach(filterEntityConsumer(action));
    }

    @Override public <T> AbortableIterationConsumer<T> filterAbortableConsumer(AbortableIterationConsumer<T> consumer) {
        return consumer == null || consumer instanceof EntityStorageViews.FilteringAbortableConsumer<?> ? consumer
                : new EntityStorageViews.FilteringAbortableConsumer<>(this, consumer);
    }

    @Override public <T> AbortableIterationConsumer<T> wrapAbortableConsumer(AbortableIterationConsumer<T> consumer) {
        return filterAbortableConsumer(consumer);
    }

    @Override public <T> Predicate<T> filterPredicate(Predicate<T> predicate) {
        return predicate == null || predicate instanceof EntityStorageViews.VisiblePredicate<?> ? predicate
                : new EntityStorageViews.VisiblePredicate<>(this, predicate);
    }

    @Override public boolean addVisible(Collection<Object> collection, Object value) {
        return !shouldFilterConsumed(value) && collection.add(value);
    }

    @Override public <T> Iterator<T> filterIterator(Iterator<T> source) {
        return source == null || source instanceof EntityStorageViews.FilteringIterator<?> ? source
                : new EntityStorageViews.FilteringIterator<>(this, source);
    }

    @Override public <T> ObjectIterator<T> filterObjectIterator(ObjectIterator<T> source) {
        return source == null || source instanceof EntityStorageViews.FilteringObjectIterator<?> ? source
                : new EntityStorageViews.FilteringObjectIterator<>(this, source);
    }

    @Override public int visibleMapCount(Map<?, ?> map) {
        int count = 0;
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            if (!shouldFilter(entry.getKey()) && !shouldFilterConsumed(entry.getValue())) ++count;
        }
        return count;
    }

    @Override public int visibleIterableCount(Iterable<?> source) {
        int count = 0;
        for (Object value : source) if (!shouldFilterConsumed(value)) ++count;
        return count;
    }

    @Override public int entityLookupVisibleCount(Object lookup) {
        return lookup instanceof EntityLookup<?> storage ? visibleMapCount(storage.byUuid) : 0;
    }

    @Override public int entityLookupVisibleCount(Object lookup, int original) {
        return lookup instanceof EntityLookup<?> ? entityLookupVisibleCount(lookup) : original;
    }

    @Override public int multiMapVisibleSize(Object storage, int original) {
        return isEntityMultiMap(storage) ? visibleIterableCount(((ClassInstanceMultiMap<?>) storage).allInstances) : original;
    }

    @Override public int sectionVisibleSize(Object section, int original) {
        return section instanceof EntitySection<?> storage ? multiMapVisibleSize(storage.storage, original) : original;
    }

    @Override public <T> Collection<T> filterMultiMapCollection(Object storage, Collection<T> source) {
        return !isEntityMultiMap(storage) || source == null || source instanceof EntityStorageViews.VisibleCollection<?> ? source
                : new EntityStorageViews.VisibleCollection<>(this, source);
    }

    @Override public <T> List<T> filterMultiMapList(Object storage, List<T> source) {
        return isEntityMultiMap(storage) ? filterList(source) : source;
    }

    @Override public <T> Iterator<T> filterMultiMapIterator(Object storage, Iterator<T> source) {
        return isEntityMultiMap(storage) ? filterIterator(source) : source;
    }

    private boolean isEntityMultiMap(Object storage) {
        return storage instanceof ClassInstanceMultiMap<?> map && EntityAccess.class.isAssignableFrom(map.baseClass);
    }

    @Override public ClassInstanceMultiMap<?> normalizeClassInstanceMultiMap(ClassInstanceMultiMap<?> storage) {
        observe(storage);
        // Keep custom receivers and their overridden semantics. Shared backing lists keep old views valid.
        if (storage == null || storage.getClass() != ClassInstanceMultiMap.class || !isEntityMultiMap(storage)) return storage;
        return new ProtectedClassInstanceMultiMap((ClassInstanceMultiMap) storage);
    }

    @Override public EntitySection<?> normalizeSection(EntitySection<?> section) {
        normalizeEntitySectionObject(section);
        return section;
    }

    @Override public void normalizeEntitySectionObject(Object value) {
        observe(value);
        if (value instanceof EntitySection<?> section) {
            section.storage = (ClassInstanceMultiMap) normalizeClassInstanceMultiMap(section.storage);
        }
    }

    @Override public EntitySection<?> normalizeSectionInMap(Long2ObjectMap<?> sections, long key, EntitySection<?> section) {
        // Never substitute a section identity: callbacks and the section map must agree.
        return normalizeSection(section);
    }

    @Override public EntitySection<?> normalizeSectionResult(Object storage, long key, EntitySection<?> section) {
        observe(storage);
        return normalizeSection(section);
    }

    @Override public <T> Stream<T> protectSectionStream(Stream<T> stream) {
        return stream == null ? null : stream.peek(new EntityStorageViews.SectionNormalizer<>(this));
    }

    @Override public void normalizeEntityLookup(Object value) {
        observe(value);
        if (!(value instanceof EntityLookup<?> lookup)) return;
        if (!(lookup.byId instanceof ISporeEntityStorage)) lookup.byId = SporeEntityByIdMap.newInstance((Int2ObjectMap) lookup.byId);
        if (!(lookup.byUuid instanceof ISporeEntityStorage)) lookup.byUuid = SporeEntityByUuidMap.newInstance((Map) lookup.byUuid);
        observe(lookup.byId);
        observe(lookup.byUuid);
    }

    @Override public void normalizeSectionStorage(Object storage) {
        // Deep objects are visited under the game-thread collector's budget, never on every API call.
        observe(storage);
    }

    @Override public void normalizePersistentManager(Object value) {
        observe(value);
        if (!(value instanceof PersistentEntitySectionManager<?> manager)) return;
        if (!(manager.knownUuids instanceof ISporeEntityStorage)) manager.knownUuids = SporeKnownUuidsHashSet.newInstance(manager.knownUuids);
        if (!(manager.callbacks instanceof SporeLevelCallback<?>)) manager.callbacks = SporeEntityCallback.newInstance((LevelCallback) manager.callbacks);
        normalizeEntityLookup(manager.visibleEntityStorage);
        normalizeSectionStorage(manager.sectionStorage);
        manager.entityGetter = (LevelEntityGetter) wrapGetter(manager.entityGetter, manager.visibleEntityStorage, manager.sectionStorage);
        observe(manager.callbacks);
        observe(manager.knownUuids);
    }

    @Override public void normalizeTransientManager(Object value) {
        observe(value);
        if (!(value instanceof TransientEntitySectionManager<?> manager)) return;
        if (!(manager.callbacks instanceof SporeLevelCallback<?>)) manager.callbacks = SporeEntityCallback.newInstance((LevelCallback) manager.callbacks);
        normalizeEntityLookup(manager.entityStorage);
        normalizeSectionStorage(manager.sectionStorage);
        manager.entityGetter = (LevelEntityGetter) wrapGetter(manager.entityGetter, manager.entityStorage, manager.sectionStorage);
        observe(manager.callbacks);
    }

    @Override public void normalizeChunkMap(Object value) {
        observe(value);
        if (value instanceof ChunkMap chunkMap && !(chunkMap.entityMap instanceof ISporeEntityStorage)) {
            chunkMap.entityMap = SporeTrackedEntityMap.newInstance(chunkMap.entityMap);
            observe(chunkMap.entityMap);
        }
    }

    @Override public void normalizeTickList(Object value) {
        observe(value);
        if (!(value instanceof EntityTickList tickList)) return;
        // EntityTickList swaps active/passive while iterating; changing either would break its protocol.
        if (fields.read(EntityTickList.class, tickList, "iterated", "f_156905_") != null) return;
        normalizeTickMap(tickList, "active", "f_156903_");
        normalizeTickMap(tickList, "passive", "f_156904_");
    }

    private void normalizeTickMap(EntityTickList tickList, String named, String srg) {
        Object value = fields.read(EntityTickList.class, tickList, named, srg);
        if (value instanceof Int2ObjectMap<?> map && !(value instanceof ISporeEntityStorage)) {
            fields.write(EntityTickList.class, tickList, SporeEntityByIdMap.newInstance((Int2ObjectMap) map), named, srg);
        }
    }

    @Override public void normalizeServerLevel(Object value) {
        observe(value);
        if (value instanceof ServerLevel level) {
            normalizePersistentManager(level.entityManager);
            normalizeTickList(level.entityTickList);
            normalizeChunkMap(level.getChunkSource().chunkMap);
        }
    }

    @Override public void normalizeClientLevel(Object value) {
        observe(value);
        // Resolve the declaring class from the receiver hierarchy, without linking a client class.
        Object manager = clientManager(value);
        normalizeTransientManager(manager);
    }

    private Object clientManager(Object value) {
        for (Class<?> type = value == null ? null : value.getClass(); type != null; type = type.getSuperclass()) {
            if (type.getName().equals("net.minecraft.client.multiplayer.ClientLevel")) {
                normalizeTickList(fields.read(type, value, "tickingEntities", "f_171630_"));
                return fields.read(type, value, "entityStorage", "f_171631_");
            }
        }
        return null;
    }

    @Override public LevelEntityGetter<?> wrapPersistentGetter(LevelEntityGetter<?> owner, Object value) {
        normalizePersistentManager(value);
        if (value instanceof PersistentEntitySectionManager<?> manager) {
            LevelEntityGetter<?> result = wrapGetter(owner, manager.visibleEntityStorage, manager.sectionStorage);
            manager.entityGetter = (LevelEntityGetter) result;
            return result;
        }
        return owner;
    }

    @Override public LevelEntityGetter<?> wrapTransientGetter(LevelEntityGetter<?> owner, Object value) {
        normalizeTransientManager(value);
        if (value instanceof TransientEntitySectionManager<?> manager) {
            LevelEntityGetter<?> result = wrapGetter(owner, manager.entityStorage, manager.sectionStorage);
            manager.entityGetter = (LevelEntityGetter) result;
            return result;
        }
        return owner;
    }

    @Override public LevelEntityGetter<?> wrapServerLevelGetter(LevelEntityGetter<?> owner, Object level) {
        return level instanceof ServerLevel server ? wrapPersistentGetter(owner, server.entityManager) : owner;
    }

    @Override public LevelEntityGetter<?> wrapClientLevelGetter(LevelEntityGetter<?> owner, Object level) {
        return wrapTransientGetter(owner, clientManager(level));
    }

    @Override public LevelEntityGetter<?> wrapGetterFromAdapter(LevelEntityGetter<?> owner, Object adapter) {
        if (!(adapter instanceof LevelEntityGetterAdapter<?>)) return owner;
        EntityLookup<?> lookup = (EntityLookup<?>) fields.read(LevelEntityGetterAdapter.class, adapter, "visibleEntities", "f_156940_");
        EntitySectionStorage<?> sections = (EntitySectionStorage<?>) fields.read(LevelEntityGetterAdapter.class, adapter, "sectionStorage", "f_156941_");
        normalizeEntityLookup(lookup);
        return wrapGetter(owner, lookup, sections);
    }

    private LevelEntityGetter<?> wrapGetter(LevelEntityGetter<?> owner, EntityLookup<?> lookup, EntitySectionStorage<?> sections) {
        if (owner == null) return null;
        observe(owner);
        if (owner instanceof ISporeEntityGetter wrapper) {
            wrapper.sporeRebind(lookup, sections);
            observe(wrapper.sporeOwner());
            return owner;
        }
        if (owner instanceof LevelEntityGetterAdapter<?>) {
            fields.write(LevelEntityGetterAdapter.class, owner, lookup, "visibleEntities", "f_156940_");
            fields.write(LevelEntityGetterAdapter.class, owner, sections, "sectionStorage", "f_156941_");
        }
        LevelEntityGetter<?> result = SporeEntityGetter.newInstance((LevelEntityGetter) owner, (EntityLookup) lookup, (EntitySectionStorage) sections);
        observe(result);
        return result;
    }

    private void observe(Object value) {
        if (value != null) EntityStorageRetransformUtil.INSTANCE.observe(value);
    }

    @Override public void tickEventBus() { SporeEventBus.tick(); }

    @Override public void enterTick(Object receiver, boolean client) {
        if (ticks.enter(receiver, client)) {
            try {
                ticker.accept(receiver, client);
            } catch (RuntimeException | Error failure) {
                ticks.exit(receiver, client);
                throw failure;
            }
        }
    }

    @Override public void exitTick(Object receiver, boolean client) { ticks.exit(receiver, client); }
    @Override public void enterServerTick(Object receiver) { enterTick(receiver, false); }
    @Override public void exitServerTick(Object receiver) { exitTick(receiver, false); }
    @Override public void enterClientTick(Object receiver) { enterTick(receiver, true); }
    @Override public void exitClientTick(Object receiver) { exitTick(receiver, true); }


    @Override
    public Object entityGetterGetHook(Object entity, int id){
        if (SimpleRemoveUtil.INSTANCE.checkIsRemovedAndUpdate(id)) {
            return null;
        }
        try{
            return filterEntityResult(entity);
        }catch (Throwable t) {
            LogUtil.errorf("failed to hook EntityGetter get method(id), %s", t.getMessage());
        }
        return entity;
    }
    @Override
    public Object entityGetterGetHook(Object entity, UUID uuid){
        if (SimpleRemoveUtil.INSTANCE.checkIsRemovedAndUpdate(uuid)) {
            return null;
        }
        try{
            return filterEntityResult(entity);
        }catch (Throwable t) {
            LogUtil.errorf("failed to hook EntityGetter get method(uuid), %s", t.getMessage());
        }
        return entity;
    }
    @Override
    public Iterable<?> entityGetterGetAllHook(Iterable<?> entities){
        try {
            return filterIterable(entities);
        } catch (Throwable t) {
            LogUtil.errorf("failed to hook EntityGetter getAll method, %s", t.getMessage());
        }
        return entities;
    }
    @Override
    public List<?> entityGetterGetAllHook(List<?> entities){
        try {
            return filterList(entities);
        } catch (Throwable t) {
            LogUtil.errorf("failed to hook EntityGetter getAll method, %s", t.getMessage());
        }
        return entities;
    }
}
