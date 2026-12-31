package com.Harbinger.Spore.Core.entityStorages.retransform;

import com.mojang.brigadier.exceptions.CommandSyntaxException;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.objects.ObjectIterator;
import net.minecraft.util.AbortableIterationConsumer;
import net.minecraft.util.ClassInstanceMultiMap;
import net.minecraft.world.level.entity.EntityAccess;
import net.minecraft.world.level.entity.EntitySection;
import net.minecraft.world.level.entity.LevelEntityGetter;

import java.util.*;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.stream.Stream;

/** Stable linkage for injected methods. No client-only types occur in this API. */
public interface IEntityStorageHooks {
    void prewarm();
    boolean shouldFilter(Object value);
    boolean shouldRejectEntityAccess(Object value);
    boolean shouldFilterConsumed(Object value);
    boolean shouldFilterEntityElement(Object value);
    boolean shouldRejectMultiMapElement(Object storage, Object value);
    Object filterEntityResult(Object value);
    Object entityForRemoval(Object lookup, int id);
    Object entityForRemovalFromLevel(Object level, int id);
    <T> Iterable<T> filterIterable(Iterable<T> source);
    <T> List<T> filterList(List<T> source);
    <T> List<T> filterSelectorList(List<T> source);
    <T> Collection<T> filterCollection(Collection<T> source);
    <T> Collection<T> filterSelectorCollection(Collection<T> source);
    <T> Collection<T> filterRequiredEntities(Collection<T> source) throws CommandSyntaxException;
    <T> Collection<T> filterRequiredPlayers(Collection<T> source) throws CommandSyntaxException;
    Object filterRequiredSingleEntity(Object entity) throws CommandSyntaxException;
    Object filterRequiredSinglePlayer(Object player) throws CommandSyntaxException;
    <T> Stream<T> filterStream(Stream<T> source);
    <T> Consumer<T> filterConsumer(Consumer<T> consumer);
    <T> Consumer<T> wrapConsumer(Consumer<T> consumer);
    <T> Consumer<T> filterEntityConsumer(Consumer<T> consumer);
    void forEachFiltered(Iterable<?> iterable, Consumer<Object> action);
    <T> AbortableIterationConsumer<T> filterAbortableConsumer(AbortableIterationConsumer<T> consumer);
    <T> AbortableIterationConsumer<T> wrapAbortableConsumer(AbortableIterationConsumer<T> consumer);
    <T> Predicate<T> filterPredicate(Predicate<T> predicate);
    boolean addVisible(Collection<Object> collection, Object value);
    <T> Iterator<T> filterIterator(Iterator<T> source);
    <T> ObjectIterator<T> filterObjectIterator(ObjectIterator<T> source);
    int visibleMapCount(Map<?, ?> map);
    int visibleIterableCount(Iterable<?> source);
    int entityLookupVisibleCount(Object lookup);
    int entityLookupVisibleCount(Object lookup, int original);
    int multiMapVisibleSize(Object storage, int original);
    int sectionVisibleSize(Object section, int original);
    <T> Collection<T> filterMultiMapCollection(Object storage, Collection<T> source);
    <T> List<T> filterMultiMapList(Object storage, List<T> source);
    <T> Iterator<T> filterMultiMapIterator(Object storage, Iterator<T> source);
    ClassInstanceMultiMap<?> normalizeClassInstanceMultiMap(ClassInstanceMultiMap<?> storage);
    EntitySection<?> normalizeSection(EntitySection<?> section);
    EntitySection<?> normalizeSectionInMap(Long2ObjectMap<?> sections, long key, EntitySection<?> section);
    EntitySection<?> normalizeSectionResult(Object storage, long key, EntitySection<?> section);
    void normalizeEntitySectionObject(Object section);
    <T> Stream<T> protectSectionStream(Stream<T> stream);
    void normalizeEntityLookup(Object lookup);
    void normalizeSectionStorage(Object storage);
    void normalizePersistentManager(Object manager);
    void normalizeTransientManager(Object manager);
    void normalizeChunkMap(Object chunkMap);
    void normalizeTickList(Object tickList);
    void normalizeServerLevel(Object level);
    void normalizeClientLevel(Object level);
    LevelEntityGetter<?> wrapGetterFromAdapter(LevelEntityGetter<?> owner, Object adapter);
    LevelEntityGetter<?> wrapPersistentGetter(LevelEntityGetter<?> owner, Object manager);
    LevelEntityGetter<?> wrapTransientGetter(LevelEntityGetter<?> owner, Object manager);
    LevelEntityGetter<?> wrapServerLevelGetter(LevelEntityGetter<?> owner, Object level);
    LevelEntityGetter<?> wrapClientLevelGetter(LevelEntityGetter<?> owner, Object level);
    void tickEventBus();
    void enterTick(Object receiver, boolean client);
    void exitTick(Object receiver, boolean client);
    void enterServerTick(Object receiver);
    void exitServerTick(Object receiver);
    void enterClientTick(Object receiver);
    void exitClientTick(Object receiver);

    Object entityGetterGetHook(Object entity, int id);

    Object entityGetterGetHook(Object entity, UUID id);

    Iterable<?> entityGetterGetAllHook(Iterable<?> entities);

    List<?> entityGetterGetAllHook(List<?> entities);
}
