package com.Harbinger.Spore.Core.asmHooks;

import com.Harbinger.Spore.Core.entityStorages.retransform.EntityStorageHooks;
import com.Harbinger.Spore.Core.utils.simpleRemoval.SimpleRemoveUtil;
import com.google.common.collect.Maps;
import com.mojang.brigadier.Message;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import com.mojang.brigadier.exceptions.DynamicCommandExceptionType;
import com.mojang.brigadier.exceptions.SimpleCommandExceptionType;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraftforge.registries.ForgeRegistries;
import org.apache.commons.lang3.tuple.MutablePair;
import org.apache.commons.lang3.tuple.Pair;
import org.jetbrains.annotations.NotNull;

import java.util.*;
import java.util.function.Function;
import java.util.function.Supplier;

public final class EntityCommand implements Supplier<Component>, Function<Object, Message>, Comparator<Object> {
    private static final EntityCommand HELPER = new EntityCommand(null);
    private static final SimpleCommandExceptionType INVALID_FILTER =
            new SimpleCommandExceptionType(Component.translatable("commands.forge.entity.list.invalid"));
    private static final DynamicCommandExceptionType INVALID_DIMENSION =
            new DynamicCommandExceptionType(HELPER);
    private static final SimpleCommandExceptionType NO_ENTITIES =
            new SimpleCommandExceptionType(Component.translatable("commands.forge.entity.list.none"));

    private final Component component;

    private EntityCommand(Component component) {
        this.component = component;
    }

    @Override
    public Component get() {
        return component;
    }

    @Override
    public Message apply(Object dim) {
        return Component.translatable("commands.forge.entity.list.invalidworld", new Object[]{dim});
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
        if (o1 instanceof Map.Entry<?, ?> a && o2 instanceof Map.Entry<?, ?> b) {
            int av = (Integer) a.getValue();
            int bv = (Integer) b.getValue();
            return av == bv
                    ? String.valueOf(a.getKey()).compareTo(String.valueOf(b.getKey()))
                    : Integer.compare(bv, av);
        }
        return 0;
    }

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
                    if (!(o instanceof Entity ex) || SimpleRemoveUtil.INSTANCE.checkIsRemovedAndUpdate(ex)) {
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
