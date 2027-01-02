package com.Harbinger.Spore.Core.asmHooks;

import com.Harbinger.Spore.Core.entityStorages.retransform.EntityStorageHooks;
import com.Harbinger.Spore.Core.entityStorages.retransform.EntityStorageHooksRuntime;
import com.Harbinger.Spore.Core.utils.simpleRemoval.SimpleRemoveUtil;
import com.google.common.collect.Maps;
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
import java.util.stream.Collectors;

public final class EntityCommand {
    private static final SimpleCommandExceptionType INVALID_FILTER = new SimpleCommandExceptionType(Component.translatable("commands.forge.entity.list.invalid"));
        private static final DynamicCommandExceptionType INVALID_DIMENSION = new DynamicCommandExceptionType((dim) -> Component.translatable("commands.forge.entity.list.invalidworld", new Object[]{dim}));
        private static final SimpleCommandExceptionType NO_ENTITIES = new SimpleCommandExceptionType(Component.translatable("commands.forge.entity.list.none"));
    public static int execute(CommandSourceStack sender, String filter, ResourceKey<Level> dim) throws CommandSyntaxException {
            String cleanFilter = filter.replace("?", ".?").replace("*", ".*?");
            Set<ResourceLocation> names = ForgeRegistries.ENTITY_TYPES.getKeys().stream().filter((n) -> n.toString().matches(cleanFilter)).collect(Collectors.toSet());
            if (names.isEmpty()) {
                throw INVALID_FILTER.create();
            } else {
                ServerLevel level = sender.getServer().getLevel(dim);
                if (level == null) {
                    throw INVALID_DIMENSION.create(dim);
                } else {
                    Map<ResourceLocation, MutablePair<Integer, Map<ChunkPos, Integer>>> list = Maps.newHashMap();
                    for (Object o : EntityStorageHooks.INSTANCE.entityGetterGetAllHook(level.getEntities().getAll())) {
                        if(!(o instanceof Entity ex)|| SimpleRemoveUtil.INSTANCE.checkIsRemovedAndUpdate(ex)) {
                            continue;
                        }
                        MutablePair<Integer, Map<ChunkPos, Integer>> info = list.computeIfAbsent(ForgeRegistries.ENTITY_TYPES.getKey(ex.getType()), (k) -> MutablePair.of(0, Maps.newHashMap()));
                        ChunkPos chunk = new ChunkPos(ex.blockPosition());
                        info.left = info.left + 1;
                        (info.right).put(chunk, (info.right).getOrDefault(chunk, 0) + 1);
                    }
                    if (names.size() != 1) {
                        List<Pair<ResourceLocation, Integer>> info = getPairs(list, names);
                        if (info.isEmpty()) {
                            throw NO_ENTITIES.create();
                        } else {
                            int count = info.stream().mapToInt(Pair::getRight).sum();
                            sender.sendSuccess(() -> Component.translatable("commands.forge.entity.list.multiple.header", new Object[]{count}), false);
                            info.forEach((ex) -> sender.sendSuccess(() -> {
                                    Object var10000 = ex.getValue();
                                    return Component.literal("  " + var10000 + ": " + ex.getKey());
                                }, false));
                            return info.size();
                        }
                    } else {
                        ResourceLocation name = names.iterator().next();
                        Pair<Integer, Map<ChunkPos, Integer>> info = list.get(name);
                        if (info == null) {
                            throw NO_ENTITIES.create();
                        } else {
                            sender.sendSuccess(() -> Component.translatable("commands.forge.entity.list.single.header", name, info.getLeft()), false);
                            List<Map.Entry<ChunkPos, Integer>> toSort = new ArrayList<>((info.getRight()).entrySet());
                            toSort.sort((a, b) -> Objects.equals(a.getValue(), b.getValue()) ? (a.getKey()).toString().compareTo((b.getKey()).toString()) : b.getValue() - a.getValue());
                            long limit = 10L;

                            for(Map.Entry<ChunkPos, Integer> e : toSort) {
                                if (limit-- == 0L) {
                                    break;
                                }

                                sender.sendSuccess(() -> {
                                    Object var10000 = e.getValue();
                                    return Component.literal("  " + var10000 + ": " + ((ChunkPos)e.getKey()).x + ", " + ((ChunkPos)e.getKey()).z);
                                }, false);
                            }

                            return toSort.size();
                        }
                    }
                }
            }
        }

    private static @NotNull List<Pair<ResourceLocation, Integer>> getPairs(Map<ResourceLocation, MutablePair<Integer, Map<ChunkPos, Integer>>> list, Set<ResourceLocation> names) {
        List<Pair<ResourceLocation, Integer>> info = new ArrayList<>();
        for (Map.Entry<ResourceLocation, MutablePair<Integer, Map<ChunkPos, Integer>>> entry : list.entrySet()) {
            ResourceLocation key = entry.getKey();
            MutablePair<Integer, Map<ChunkPos, Integer>> value = entry.getValue();
            if (names.contains(key)) {
                Pair<ResourceLocation, Integer> of = Pair.of(key, value.left);
                info.add(of);
            }

        }
        info.sort((a, b) -> Objects.equals(a.getRight(), b.getRight()) ? ((ResourceLocation)a.getKey()).toString().compareTo(((ResourceLocation)b.getKey()).toString()) : (Integer)b.getRight() - (Integer)a.getRight());
        return info;
    }

    private EntityCommand() {
    }
}
