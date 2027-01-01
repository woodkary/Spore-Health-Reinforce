package com.Harbinger.Spore.Core.agents.transformers.storage;

import com.Harbinger.Spore.Core.agents.transformers.SporeFrameClassWriter;
import com.Harbinger.Spore.Core.utils.SporeClassFilter;
import org.objectweb.asm.*;
import org.objectweb.asm.tree.*;
import org.objectweb.asm.tree.analysis.*;

import java.util.*;

/**
 * Method-body-only patches shared by the independently hidden role transformers.
 * Nothing here installs a service, visits game objects, loads a target, or requests retransformation.
 * A failed patch propagates to the aggregate's attempt record; it can never become a no-match success.
 */
public abstract class AbstractSporeEntityStorageTransformer implements ISporeEntityStorageTransformer, Opcodes {
    private final StorageRole role;
    private final String hooks = "com/Harbinger/Spore/Core/entityStorages/retransform/IEntityStorageHooks";
    private final String entry = "com/Harbinger/Spore/Core/entityStorages/retransform/EntityStorageHooks";
    private final String entity = "Lnet/minecraft/world/entity/Entity;";
    private final String access = "Lnet/minecraft/world/level/entity/EntityAccess;";
    private final String typeTest = "Lnet/minecraft/world/level/entity/EntityTypeTest;";
    private final String aabb = "Lnet/minecraft/world/phys/AABB;";
    private final String abortable = "Lnet/minecraft/util/AbortableIterationConsumer;";
    private final String continuation = "Lnet/minecraft/util/AbortableIterationConsumer$Continuation;";
    private final String getter = "Lnet/minecraft/world/level/entity/LevelEntityGetter;";
    private final String section = "Lnet/minecraft/world/level/entity/EntitySection;";
    private final String consumer = "Ljava/util/function/Consumer;";
    private final String predicate = "Ljava/util/function/Predicate;";
    private final String list = "Ljava/util/List;";
    private final String stream = "Ljava/util/stream/Stream;";
    private final String iterable = "Ljava/lang/Iterable;";

    protected AbstractSporeEntityStorageTransformer(StorageRole role) { this.role = Objects.requireNonNull(role); }

    @Override public final String targetInternalName() { return role.target(); }
    @Override public final String responsibility() { return role.name(); }
    @Override public final byte[] transformClassByte(ClassLoader loader, String className, byte[] bytes) {
        return transform(loader, className, bytes, null).bytes();
    }

    @Override
    public final StorageTransformResult transform(ClassLoader loader, String className, byte[] bytes, Class<?> actualClass) {
        if (bytes == null || bytes.length == 0 || excluded(className)) return new StorageTransformResult(null, 0, 0);
        ClassNode owner = new ClassNode();
        ClassReader reader = new ClassReader(bytes);
        reader.accept(owner, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        if (excluded(owner.name)) return new StorageTransformResult(null, 0, 0);
        StorageHierarchy hierarchy = new StorageHierarchy(loader, owner, actualClass);
        if (role != StorageRole.EXTERNAL_GETTER && !hierarchy.inherits(owner.name, role.target())) {
            return new StorageTransformResult(null, 0, 0);
        }
        owner = new ClassNode();
        reader.accept(owner, ClassReader.EXPAND_FRAMES);
        StorageQueryPlan queryPlan = queryPlan(owner);
        int patched = 0, confirmed = 0;
        for (int index = 0; index < owner.methods.size(); index++) {
            MethodNode original = owner.methods.get(index);
            if ((original.access & (ACC_ABSTRACT | ACC_NATIVE)) != 0) continue;
            String marker = "SPORE_ENTITY_STORAGE_" + role.name() + "_V2:" + original.name + original.desc;
            if (role != StorageRole.EXTERNAL_GETTER && containsMarker(original, marker)) {
                confirmed++;
                continue;
            }
            MethodNode candidate = cloneMethod(original);
            boolean changed;
            try {
                if (role == StorageRole.EXTERNAL_GETTER) {
                    int[] counts = patchExternalCalls(candidate, hierarchy);
                    changed = counts[0] > 0;
                    confirmed += counts[1];
                } else {
                    changed = patch(owner, candidate, hierarchy, queryPlan);
                }
            } catch (Throwable failure) {
                throw new IllegalStateException("Entity storage " + role + " patch failed: " + owner.name
                        + "." + original.name + original.desc, failure);
            }
            if (!changed) continue;
            if (role != StorageRole.EXTERNAL_GETTER) candidate.instructions.insert(marker(marker));
            // Do not expose a partly edited MethodNode to subsequent roles or a retry.
            owner.methods.set(index, candidate);
            patched++;
        }
        if (patched == 0) return new StorageTransformResult(null, 0, confirmed);
        ClassWriter writer = new SporeFrameClassWriter(loader, owner,
                ClassWriter.COMPUTE_FRAMES | ClassWriter.COMPUTE_MAXS, actualClass);
        owner.accept(writer);
        return new StorageTransformResult(writer.toByteArray(), patched, confirmed);
    }

    private boolean excluded(String name) {
        if (name == null) return false;
        String internal = name.replace('.', '/');
        return SporeClassFilter.isOwnInternalName(internal) || internal.startsWith("[")
                || internal.startsWith("java/") || internal.startsWith("javax/") || internal.startsWith("jdk/")
                || internal.startsWith("sun/") || internal.startsWith("com/sun/");
    }

    private MethodNode cloneMethod(MethodNode method) {
        MethodNode copy = new MethodNode(ASM9, method.access, method.name, method.desc, method.signature,
                method.exceptions.toArray(String[]::new));
        method.accept(copy);
        int locals = (method.access & ACC_STATIC) == 0 ? 1 : 0;
        for (Type argument : Type.getArgumentTypes(method.desc)) locals += argument.getSize();
        copy.maxLocals = Math.max(copy.maxLocals, locals);
        return copy;
    }

    private boolean patch(ClassNode owner, MethodNode method, StorageHierarchy hierarchy, StorageQueryPlan queryPlan) throws AnalyzerException {
        boolean queryHost = queryPlan != null && queryPlan.isHost(method);
        if ((method.access & ACC_STATIC) != 0 && !queryHost
                && role != StorageRole.ENTITY_LIST_COMMAND
                && role != StorageRole.ENTITY_ARGUMENT
                && role != StorageRole.SELECTOR) return false;
        return switch (role) {
            case MULTI_MAP -> patchMultiMap(method);
            case SECTION -> patchSection(method);
            case SECTION_STORAGE -> patchSectionStorage(method, hierarchy);
            case LOOKUP -> patchLookup(method, hierarchy);
            case GETTER -> patchGetter(method, hierarchy);
            case TICK_LIST -> patchTickList(method);
            case PERSISTENT_MANAGER -> patchPersistent(method);
            case TRANSIENT_MANAGER -> patchTransient(method);
            case CHUNK_MAP -> patchChunkMap(method, hierarchy);
            case TRACKED_ENTITY -> patchTracked(method);
            case LEVEL -> patchLevel(owner, method, hierarchy, queryHost, queryPlan);
            case SERVER_LEVEL -> patchServerLevel(owner, method, hierarchy, queryHost, queryPlan);
            case CLIENT_LEVEL -> patchClientLevel(method, hierarchy);
            case SELECTOR -> patchSelector(owner, method, hierarchy);
            case ENTITY_ARGUMENT -> patchEntityArgument(method, hierarchy);
            case MESSAGE_ARGUMENT_PART -> patchMessageArgumentPart(method, hierarchy);
            case SCORE_HOLDER_SELECTOR_RESULT -> patchScoreHolderSelectorResult(owner, method, hierarchy);
            case GAME_PROFILE_SELECTOR_RESULT -> patchGameProfileSelectorResult(owner, method, hierarchy);
            case ENTITY_DATA_SOURCE -> patchEntityDataSource(owner, method, hierarchy);
            case SCORE_CONTENTS -> patchScoreContents(owner, method, hierarchy);
            case SELECTOR_CONTENTS -> patchSelectorContents(method);
            case ENTITY_LIST_COMMAND -> patchEntityListCommand(method, hierarchy);
            case SERVER -> matches(method, "(Ljava/util/function/BooleanSupplier;)V", "tickServer", "m_5705_")
                    && tickScope(method, false);
            case CLIENT -> matches(method, "()V", "tick", "m_91398_") && tickScope(method, true);
            case EXTERNAL_GETTER -> false;
        };
    }

    private boolean patchMultiMap(MethodNode method) {
        if (matches(method, "(Ljava/lang/Object;)Z", "add", "contains")) {
            InsnList prefix = new InsnList();
            prefix.add(new VarInsnNode(ALOAD, 0));
            prefix.add(new VarInsnNode(ALOAD, argumentLocal(method, 0)));
            prefix.add(hook(method, "shouldRejectMultiMapElement", "(Ljava/lang/Object;Ljava/lang/Object;)Z"));
            guardResult(prefix, Type.BOOLEAN_TYPE);
            method.instructions.insert(prefix);
            return true;
        }
        if (matches(method, "(Ljava/lang/Class;)Ljava/util/Collection;", "find", "m_13533_"))
            return receiverReturns(method, "filterMultiMapCollection", "Ljava/util/Collection;");
        if (matches(method, "()Ljava/util/List;", "getAllInstances", "m_13532_"))
            return receiverReturns(method, "filterMultiMapList", list);
        if (matches(method, "()Ljava/util/Iterator;", "iterator"))
            return receiverReturns(method, "filterMultiMapIterator", "Ljava/util/Iterator;");
        if (matches(method, "()I", "size")) return countReturns(method, "multiMapVisibleSize");
        return false;
    }

    private boolean patchSection(MethodNode method) {
        if ("<init>".equals(method.name)) return constructorNormalize(method, "normalizeEntitySectionObject");
        if (matches(method, "(" + access + ")V", "add", "m_188346_"))
            return guarded(method, "normalizeEntitySectionObject", 0, "shouldRejectEntityAccess");
        if (matches(method, "(" + aabb + abortable + ")" + continuation, "getEntities", "m_260830_"))
            return consumerPrefix(method, "normalizeEntitySectionObject", 1, true);
        if (matches(method, "(" + typeTest + aabb + abortable + ")" + continuation, "getEntities", "m_188348_"))
            return consumerPrefix(method, "normalizeEntitySectionObject", 2, true);
        if (matches(method, "()" + stream, "getEntities", "m_156845_"))
            return filterReturns(method, "filterStream", "(" + stream + ")" + stream, null);
        if (matches(method, "()I", "size", "m_156849_")) return countReturns(method, "sectionVisibleSize");
        return false;
    }

    private boolean patchSectionStorage(MethodNode method, StorageHierarchy hierarchy) {
        if ("<init>".equals(method.name)) return constructorNormalize(method, "normalizeSectionStorage");
        if (matchesCovariant(method, hierarchy, "(J)", StorageRole.SECTION.target(),
                "createSection", "m_156901_", "getSection", "m_156895_", "getOrCreateSection", "m_156893_")) {
            Type resultType = Type.getReturnType(method.desc);
            int result = allocate(method, resultType);
            for (AbstractInsnNode instruction : method.instructions.toArray()) if (instruction.getOpcode() == ARETURN) {
                InsnList suffix = new InsnList();
                suffix.add(new VarInsnNode(ASTORE, result));
                suffix.add(new VarInsnNode(ALOAD, 0));
                suffix.add(new VarInsnNode(LLOAD, argumentLocal(method, 0)));
                suffix.add(new VarInsnNode(ALOAD, result));
                suffix.add(hook(method, "normalizeSectionResult", "(Ljava/lang/Object;J" + section + ")" + section));
                suffix.add(new TypeInsnNode(CHECKCAST, resultType.getInternalName()));
                method.instructions.insertBefore(instruction, suffix);
            }
            return true;
        }
        if (matches(method, "(J)" + stream, "getExistingSectionsInChunk", "m_156888_"))
            return filterReturns(method, "protectSectionStream", "(" + stream + ")" + stream, null);
        if (matches(method, "(" + aabb + abortable + ")V", "getEntities", "m_261111_"))
            return consumerPrefix(method, "normalizeSectionStorage", 1, true);
        if (matches(method, "(" + typeTest + aabb + abortable + ")V", "getEntities", "m_261191_"))
            return consumerPrefix(method, "normalizeSectionStorage", 2, true);
        if (matches(method, "(" + aabb + abortable + ")V", "forEachAccessibleNonEmptySection", "m_188362_"))
            return normalizePrefix(method, "normalizeSectionStorage");
        return false;
    }

    private boolean patchLookup(MethodNode method, StorageHierarchy hierarchy) {
        if ("<init>".equals(method.name)) return constructorNormalize(method, "normalizeEntityLookup");
        if (matches(method, "(" + access + ")V", "add", "m_156814_"))
            return guarded(method, "normalizeEntityLookup", 0, "shouldRejectEntityAccess");
        if (matchesCovariant(method, hierarchy, "(I)", Type.getType(access).getInternalName(), "getEntity", "m_156812_")
                || matchesCovariant(method, hierarchy, "(Ljava/util/UUID;)", Type.getType(access).getInternalName(), "getEntity", "m_156819_")) {
            guarded(method, "normalizeEntityLookup", 0, "shouldFilter");
            filterReturns(method, "filterEntityResult", "(Ljava/lang/Object;)Ljava/lang/Object;", Type.getReturnType(method.desc).getInternalName());
            return true;
        }
        if (matches(method, "()" + iterable, "getAllEntities", "m_156811_")) {
            normalizePrefix(method, "normalizeEntityLookup");
            return filterReturns(method, "filterIterable", "(" + iterable + ")" + iterable, null);
        }
        if (matches(method, "(" + typeTest + abortable + ")V", "getEntities", "m_260822_"))
            return consumerPrefix(method, "normalizeEntityLookup", 1, true);
        if (matches(method, "()I", "count", "m_156821_")) {
            normalizePrefix(method, "normalizeEntityLookup");
            return countReturns(method, "entityLookupVisibleCount");
        }
        return false; // Removal and unloading are deliberately left to the original body.
    }

    private boolean patchGetter(MethodNode method, StorageHierarchy hierarchy) {
        if (isEntityLookup(method.name, method.desc, hierarchy)) {
            guarded(method, null, 0, "shouldFilter");
            filterReturns(method, "filterEntityResult", "(Ljava/lang/Object;)Ljava/lang/Object;", Type.getReturnType(method.desc).getInternalName());
            return true;
        }
        if (matches(method, "()" + iterable, "getAll", "m_142273_"))
            return filterReturns(method, "filterIterable", "(" + iterable + ")" + iterable, null);
        if (matches(method, "()" + list, "getAll", "m_142273_"))
            return filterReturns(method, "filterList", "(" + list + ")" + list, null);
        if (matches(method, "()Ljava/util/Collection;", "getAll", "m_142273_"))
            return filterReturns(method, "filterCollection", "(Ljava/util/Collection;)Ljava/util/Collection;", null);
        if (matches(method, "(" + typeTest + abortable + ")V", "get", "m_142690_"))
            return consumerPrefix(method, null, 1, true);
        if (matches(method, "(" + aabb + consumer + ")V", "get", "m_142232_"))
            return consumerPrefix(method, null, 1, false);
        if (matches(method, "(" + typeTest + aabb + abortable + ")V", "get", "m_142137_"))
            return consumerPrefix(method, null, 2, true);
        return false;
    }

    private boolean patchTickList(MethodNode method) {
        if ("<init>".equals(method.name)) return constructorNormalize(method, "normalizeTickList");
        if (matches(method, "(" + entity + ")V", "add", "m_156908_")
                || matches(method, "(" + entity + ")Z", "contains", "m_156914_"))
            return guarded(method, "normalizeTickList", 0, "shouldRejectEntityAccess");
        if (matches(method, "(" + consumer + ")V", "forEach", "m_156910_"))
            return consumerPrefix(method, "normalizeTickList", 0, false);
        return false;
    }

    private boolean patchPersistent(MethodNode method) {
        String normalize = "normalizePersistentManager";
        if ("<init>".equals(method.name)) return constructorNormalize(method, normalize);
        if (matches(method, "(" + access + ")Z", "addEntityUuid", "m_157557_", "addNewEntity", "m_157533_", "addNewEntityWithoutEvent")
                || matches(method, "(" + access + "Z)Z", "addEntity", "m_157538_", "addEntityWithoutEvent")
                || matches(method, "(" + access + ")V", "startTicking", "m_157564_", "startTracking", "m_157575_"))
            return guarded(method, normalize, 0, "shouldRejectEntityAccess");
        if (matches(method, "(Ljava/util/UUID;)Z", "isLoaded", "m_157550_"))
            return guarded(method, normalize, 0, "shouldFilter");
        if (matches(method, "()" + getter, "getEntityGetter", "m_157567_"))
            return getterReturns(method, normalize, "wrapPersistentGetter");
        if (matches(method, "()V", "tick", "m_157506_", "processPendingLoads", "m_157582_"))
            return normalizePrefix(method, normalize);
        if (matches(method, "(" + stream + ")V", "addLegacyChunkEntities", "m_157552_", "addWorldGenChunkEntities", "m_157559_")) {
            InsnList prefix = normalization(method, normalize);
            wrapArgument(prefix, method, 0, "filterStream", "(" + stream + ")" + stream);
            method.instructions.insert(prefix);
            return true;
        }
        return false;
    }

    private boolean patchTransient(MethodNode method) {
        if ("<init>".equals(method.name)) return constructorNormalize(method, "normalizeTransientManager");
        if (matches(method, "(" + access + ")V", "addEntity", "m_157653_"))
            return guarded(method, "normalizeTransientManager", 0, "shouldRejectEntityAccess");
        if (matches(method, "()" + getter, "getEntityGetter", "m_157645_"))
            return getterReturns(method, "normalizeTransientManager", "wrapTransientGetter");
        if (matches(method, "(Lnet/minecraft/world/level/ChunkPos;)V", "startTicking", "m_157651_"))
            return normalizePrefix(method, "normalizeTransientManager");
        return false;
    }

    private boolean patchChunkMap(MethodNode method, StorageHierarchy hierarchy) {
        if ("<init>".equals(method.name)) return constructorNormalize(method, "normalizeChunkMap");
        if (matches(method, "(" + entity + ")V", "addEntity", "m_140199_")
                || matches(method, "(" + entity + "Lnet/minecraft/network/protocol/Packet;)V", "broadcast", "m_140201_", "broadcastAndSend", "m_140333_"))
            return guarded(method, "normalizeChunkMap", 0, "shouldRejectEntityAccess");
        if (matches(method, "(Lnet/minecraft/server/level/ServerPlayer;)V", "move", "m_140184_")
                || matches(method, "()V", "tick", "m_140421_")
                || matches(method, "(Lnet/minecraft/server/level/ServerPlayer;Lorg/apache/commons/lang3/mutable/MutableObject;Lnet/minecraft/world/level/chunk/LevelChunk;)V", "playerLoadedChunk", "m_183760_")) {
            normalizePrefix(method, "normalizeChunkMap");
            // Filter at the tracked-entity operation, not by pre-reading its source iterator.
            // This retains Iterator.remove's last-returned-element contract and cleanup calls.
            guardTrackedCalls(method, hierarchy);
            return true;
        }
        return false;
    }

    private boolean patchTracked(MethodNode method) {
        if (matches(method, "(Lnet/minecraft/network/protocol/Packet;)V", "broadcast", "m_140489_", "broadcastAndSend", "m_140499_")
                || matches(method, "(Lnet/minecraft/server/level/ServerPlayer;)V", "updatePlayer", "m_140497_")
                || matches(method, "(" + list + ")V", "updatePlayers", "m_140487_")) {
            InsnList prefix = new InsnList();
            prefix.add(new VarInsnNode(ALOAD, 0));
            prefix.add(hook(method, "shouldFilter", "(Ljava/lang/Object;)Z"));
            guardResult(prefix, Type.VOID_TYPE);
            method.instructions.insert(prefix);
            return true;
        }
        return false;
    }

    private boolean patchSelector(ClassNode owner, MethodNode method, StorageHierarchy hierarchy) throws AnalyzerException {
        if ((method.access & ACC_STATIC) != 0) {
            if (matches(method, "(" + list + ")Lnet/minecraft/network/chat/Component;", "joinNames", "m_175103_")) {
                InsnList prefix = new InsnList();
                wrapArgument(prefix, method, 0, "filterSelectorList", "(" + list + ")" + list);
                method.instructions.insert(prefix);
                return true;
            }
            return false;
        }
        String sourceStack = "(Lnet/minecraft/commands/CommandSourceStack;)";
        if (matches(method, sourceStack + list,
                "findEntities", "m_121160_",
                "findEntitiesRaw", "m_245733_",
                "findPlayers", "m_121166_")) {
            return SporeEntitySelectorListReturnPatch.forSelectorList().apply(method);
        }
        if (matchesCovariant(method, hierarchy, sourceStack, Type.getType(entity).getInternalName(),
                "findSingleEntity", "m_121139_")) {
            filterSelectorLocalListBeforeConsumers(owner, method, hierarchy,
                    List.of("NO_ENTITIES_FOUND", "f_91439_", "ERROR_NOT_SINGLE_ENTITY", "f_91436_"),
                    true, null);
            return SporeEntitySelectorListReturnPatch.forRequiredSingleEntity(
                    Type.getReturnType(method.desc).getInternalName()).apply(method);
        }
        if (matchesCovariant(method, hierarchy, sourceStack, "net/minecraft/server/level/ServerPlayer",
                "findSinglePlayer", "m_121163_")) {
            filterSelectorLocalListBeforeConsumers(owner, method, hierarchy,
                    List.of("NO_PLAYERS_FOUND", "f_91440_"),
                    true, null);
            return SporeEntitySelectorListReturnPatch.forRequiredSinglePlayer(
                    Type.getReturnType(method.desc).getInternalName()).apply(method);
        }
        return false;
    }

    private boolean patchMessageArgumentPart(MethodNode method, StorageHierarchy hierarchy) {
        if (!matchesCovariant(method, hierarchy, "(Lnet/minecraft/commands/CommandSourceStack;)",
                "net/minecraft/network/chat/Component", "toComponent", "m_96860_")) {
            return false;
        }
        boolean changed = false;
        String joinDesc = "(" + list + ")Lnet/minecraft/network/chat/Component;";
        for (AbstractInsnNode instruction : method.instructions.toArray()) {
            if (!(instruction instanceof MethodInsnNode call) || call.getOpcode() != INVOKESTATIC) continue;
            if (!StorageRole.SELECTOR.target().equals(call.owner)
                    && !hierarchy.inherits(call.owner, StorageRole.SELECTOR.target())) continue;
            if (!joinDesc.equals(call.desc) || (!"joinNames".equals(call.name) && !"m_175103_".equals(call.name))) {
                continue;
            }
            method.instructions.insertBefore(call, hook(method, "filterSelectorList", "(" + list + ")" + list));
            changed = true;
        }
        return changed;
    }

    private boolean patchScoreHolderSelectorResult(ClassNode owner, MethodNode method, StorageHierarchy hierarchy) throws AnalyzerException {
        if (!matches(method, "(Lnet/minecraft/commands/CommandSourceStack;Ljava/util/function/Supplier;)Ljava/util/Collection;",
                "getNames", "m_6582_")) {
            return false;
        }
        return filterSelectorLocalListBeforeConsumers(owner, method, hierarchy,
                List.of("NO_ENTITIES_FOUND", "f_91439_"),
                false,
                new String[]{"net/minecraft/world/entity/Entity", "getScoreboardName", "m_6302_", "()Ljava/lang/String;"});
    }

    private boolean patchGameProfileSelectorResult(ClassNode owner, MethodNode method, StorageHierarchy hierarchy) throws AnalyzerException {
        if (!matches(method, "(Lnet/minecraft/commands/CommandSourceStack;)Ljava/util/Collection;",
                "getNames", "m_6474_")) {
            return false;
        }
        return filterSelectorLocalListBeforeConsumers(owner, method, hierarchy,
                List.of("NO_PLAYERS_FOUND", "f_91440_"),
                false,
                new String[]{"net/minecraft/server/level/ServerPlayer", "getGameProfile", "m_36316_", "()Lcom/mojang/authlib/GameProfile;"});
    }

    private boolean patchEntityDataSource(ClassNode owner, MethodNode method, StorageHierarchy hierarchy) throws AnalyzerException {
        if (!matches(method, "(Lnet/minecraft/commands/CommandSourceStack;)" + stream, "getData", "m_213601_")) {
            return false;
        }
        AbstractInsnNode[] instructions = method.instructions.toArray();
        Frame<SourceValue>[] frames = new Analyzer<>(new SourceInterpreter()).analyze(owner.name, method);
        Map<AbstractInsnNode, Integer> indexMap = instructionIndexMap(instructions);
        Set<MethodInsnNode> mapCalls = Collections.newSetFromMap(new IdentityHashMap<>());
        for (int index = 0; index < instructions.length; index++) {
            if (instructions[index].getOpcode() != ARETURN || frames[index] == null || frames[index].getStackSize() < 1) {
                continue;
            }
            for (AbstractInsnNode producer : traceValueProducers(
                    frames[index].getStack(frames[index].getStackSize() - 1).insns, frames, indexMap)) {
                if (producer instanceof MethodInsnNode call
                        && call.getOpcode() != INVOKESTATIC
                        && "map".equals(call.name)
                        && "(Ljava/util/function/Function;)Ljava/util/stream/Stream;".equals(call.desc)
                        && ("java/util/stream/Stream".equals(call.owner)
                        || hierarchy.inherits(call.owner, "java/util/stream/Stream"))) {
                    mapCalls.add(call);
                }
            }
        }
        Set<MethodInsnNode> streamCalls = Collections.newSetFromMap(new IdentityHashMap<>());
        for (MethodInsnNode mapCall : mapCalls) {
            Integer mapIndex = indexMap.get(mapCall);
            if (mapIndex == null || frames[mapIndex] == null || frames[mapIndex].getStackSize() < 2) continue;
            SourceValue receiver = frames[mapIndex].getStack(frames[mapIndex].getStackSize() - 2);
            for (AbstractInsnNode producer : traceValueProducers(receiver.insns, frames, indexMap)) {
                if (producer instanceof MethodInsnNode call
                        && call.getOpcode() != INVOKESTATIC
                        && "stream".equals(call.name)
                        && "()Ljava/util/stream/Stream;".equals(call.desc)
                        && ("java/util/List".equals(call.owner)
                        || "java/util/Collection".equals(call.owner)
                        || hierarchy.inherits(call.owner, "java/util/Collection"))) {
                    streamCalls.add(call);
                }
            }
        }
        boolean changed = false;
        for (MethodInsnNode streamCall : streamCalls) {
            if ("java/util/List".equals(streamCall.owner)) {
                method.instructions.insertBefore(streamCall, hook(method, "filterSelectorList", "(" + list + ")" + list));
            } else if ("java/util/Collection".equals(streamCall.owner)) {
                method.instructions.insertBefore(streamCall, hook(method, "filterSelectorCollection",
                        "(Ljava/util/Collection;)Ljava/util/Collection;"));
            } else {
                method.instructions.insert(streamCall, hook(method, "filterStream", "(" + stream + ")" + stream));
            }
            changed = true;
        }
        return changed;
    }

    private boolean patchScoreContents(ClassNode owner, MethodNode method, StorageHierarchy hierarchy) throws AnalyzerException {
        if (!matches(method, "(Lnet/minecraft/commands/CommandSourceStack;)Ljava/lang/String;",
                "findTargetName", "m_237441_")) {
            return false;
        }
        return filterSelectorLocalListBeforeConsumers(owner, method, hierarchy,
                List.of("ERROR_NOT_SINGLE_ENTITY", "f_91436_"),
                false,
                new String[]{"net/minecraft/world/entity/Entity", "getScoreboardName", "m_6302_", "()Ljava/lang/String;"});
    }

    private boolean patchSelectorContents(MethodNode method) {
        if (!matches(method,
                "(Lnet/minecraft/commands/CommandSourceStack;Lnet/minecraft/world/entity/Entity;I)Lnet/minecraft/network/chat/MutableComponent;",
                "resolve", "m_213698_")) {
            return false;
        }
        boolean changed = false;
        String format3 = "(Ljava/util/Collection;Ljava/util/Optional;Ljava/util/function/Function;)Lnet/minecraft/network/chat/MutableComponent;";
        String format2 = "(Ljava/util/Collection;Ljava/util/function/Function;)Lnet/minecraft/network/chat/Component;";
        for (AbstractInsnNode instruction : method.instructions.toArray()) {
            if (!(instruction instanceof MethodInsnNode call) || call.getOpcode() != INVOKESTATIC) continue;
            if (!"net/minecraft/network/chat/ComponentUtils".equals(call.owner)) continue;
            boolean match3 = format3.equals(call.desc) && ("formatList".equals(call.name) || "m_178429_".equals(call.name));
            boolean match2 = format2.equals(call.desc) && ("formatList".equals(call.name) || "m_178440_".equals(call.name));
            if (!match3 && !match2) continue;
            Type[] args = Type.getArgumentTypes(call.desc);
            int[] locals = allocateArguments(method, args);
            InsnList prefix = new InsnList();
            storeArguments(prefix, args, locals);
            prefix.add(new VarInsnNode(ALOAD, locals[0]));
            prefix.add(hook(method, "filterSelectorCollection", "(Ljava/util/Collection;)Ljava/util/Collection;"));
            for (int index = 1; index < args.length; index++) {
                prefix.add(new VarInsnNode(args[index].getOpcode(ILOAD), locals[index]));
            }
            method.instructions.insertBefore(call, prefix);
            changed = true;
        }
        return changed;
    }

    /**
     * Filters selector result lists at post-inline consumer boundaries (after any load-time
     * {@code @InvokeRedirect(unwrap = true)} block exits into the caller's original local store),
     * preserving downstream empty/single-entity exception checks and iteration semantics.
     */
    private boolean filterSelectorLocalListBeforeConsumers(ClassNode owner,
                                                           MethodNode method,
                                                           StorageHierarchy hierarchy,
                                                           List<String> entityArgumentExceptionFields,
                                                           boolean matchListGetToReturn,
                                                           String[] itemConsumerCallSpec) throws AnalyzerException {
        AbstractInsnNode[] instructions = method.instructions.toArray();
        Frame<SourceValue>[] frames = new Analyzer<>(new SourceInterpreter()).analyze(owner.name, method);
        Map<AbstractInsnNode, Integer> indexMap = instructionIndexMap(instructions);
        Set<MethodInsnNode> consumerListCalls = Collections.newSetFromMap(new IdentityHashMap<>());

        for (int index = 0; index < instructions.length; index++) {
            AbstractInsnNode insn = instructions[index];
            Frame<SourceValue> frame = frames[index];
            if (frame == null) continue;

            if (insn instanceof MethodInsnNode call && call.getOpcode() != INVOKESTATIC) {
                if (isCollectionLikeOwner(call.owner, hierarchy)
                        && (("isEmpty".equals(call.name) && "()Z".equals(call.desc))
                        || ("size".equals(call.name) && "()I".equals(call.desc)))
                        && guardsEntityArgumentException(call, entityArgumentExceptionFields)) {
                    consumerListCalls.add(call);
                }
                if (itemConsumerCallSpec != null
                        && itemConsumerCallSpec[3].equals(call.desc)
                        && (itemConsumerCallSpec[1].equals(call.name) || itemConsumerCallSpec[2].equals(call.name))
                        && (itemConsumerCallSpec[0].equals(call.owner) || hierarchy.inherits(call.owner, itemConsumerCallSpec[0]))) {
                    int argCount = Type.getArgumentTypes(call.desc).length;
                    if (frame.getStackSize() >= 1 + argCount) {
                        SourceValue receiver = frame.getStack(frame.getStackSize() - 1 - argCount);
                        collectElementProducerListCalls(receiver.insns, frames, indexMap, hierarchy, consumerListCalls);
                    }
                }
            } else if (matchListGetToReturn && insn.getOpcode() == ARETURN && frame.getStackSize() >= 1) {
                collectElementProducerListCalls(frame.getStack(frame.getStackSize() - 1).insns,
                        frames, indexMap, hierarchy, consumerListCalls);
            }
        }

        if (consumerListCalls.isEmpty()) {
            return false;
        }

        Map<VarInsnNode, Integer> storesToPatch = new IdentityHashMap<>();
        Map<MethodInsnNode, Integer> directCallsToPatch = new IdentityHashMap<>();
        for (MethodInsnNode consumerCall : consumerListCalls) {
            Integer callIdx = indexMap.get(consumerCall);
            if (callIdx == null || frames[callIdx] == null) continue;
            int argCount = Type.getArgumentTypes(consumerCall.desc).length;
            if (frames[callIdx].getStackSize() < 1 + argCount) continue;
            int rank = selectorCollectionHookRank(consumerCall.owner);
            if (rank == 0) continue;
            SourceValue receiver = frames[callIdx].getStack(frames[callIdx].getStackSize() - 1 - argCount);
            Set<VarInsnNode> stores = collectReachingLocalStores(receiver.insns, frames, indexMap);
            if (!stores.isEmpty()) {
                for (VarInsnNode store : stores) {
                    storesToPatch.merge(store, rank, Math::max);
                }
            } else if (argCount == 0) {
                directCallsToPatch.merge(consumerCall, rank, Math::max);
            }
        }

        boolean changed = false;
        for (Map.Entry<VarInsnNode, Integer> entryItem : storesToPatch.entrySet()) {
            VarInsnNode store = entryItem.getKey();
            InsnList filter = new InsnList();
            filter.add(new VarInsnNode(ALOAD, store.var));
            filter.add(selectorCollectionFilterHook(method, entryItem.getValue()));
            filter.add(new VarInsnNode(ASTORE, store.var));
            method.instructions.insert(store, filter);
            changed = true;
        }
        for (Map.Entry<MethodInsnNode, Integer> directEntry : directCallsToPatch.entrySet()) {
            method.instructions.insertBefore(directEntry.getKey(),
                    selectorCollectionFilterHook(method, directEntry.getValue()));
            changed = true;
        }
        return changed;
    }

    private int selectorCollectionHookRank(String owner) {
        if ("java/util/List".equals(owner)) return 3;
        if ("java/util/Collection".equals(owner)) return 2;
        if ("java/lang/Iterable".equals(owner)) return 1;
        return 0;
    }

    private InsnList selectorCollectionFilterHook(MethodNode method, int rank) {
        if (rank == 3) {
            return hook(method, "filterSelectorList", "(" + list + ")" + list);
        }
        if (rank == 2) {
            return hook(method, "filterSelectorCollection", "(Ljava/util/Collection;)Ljava/util/Collection;");
        }
        return hook(method, "filterIterable", "(" + iterable + ")" + iterable);
    }

    private void collectElementProducerListCalls(Set<AbstractInsnNode> seeds,
                                                 Frame<SourceValue>[] frames,
                                                 Map<AbstractInsnNode, Integer> indexMap,
                                                 StorageHierarchy hierarchy,
                                                 Set<MethodInsnNode> out) {
        for (AbstractInsnNode producer : traceValueProducers(seeds, frames, indexMap)) {
            if (!(producer instanceof MethodInsnNode call) || call.getOpcode() == INVOKESTATIC) continue;
            if ("get".equals(call.name) && "(I)Ljava/lang/Object;".equals(call.desc)
                    && ("java/util/List".equals(call.owner) || hierarchy.inherits(call.owner, "java/util/List"))) {
                out.add(call);
            } else if ("next".equals(call.name) && "()Ljava/lang/Object;".equals(call.desc)
                    && ("java/util/Iterator".equals(call.owner) || hierarchy.inherits(call.owner, "java/util/Iterator"))) {
                Integer nextIdx = indexMap.get(call);
                if (nextIdx == null || frames[nextIdx] == null || frames[nextIdx].getStackSize() < 1) continue;
                SourceValue iterReceiver = frames[nextIdx].getStack(frames[nextIdx].getStackSize() - 1);
                for (AbstractInsnNode iterProducer : traceValueProducers(iterReceiver.insns, frames, indexMap)) {
                    if (iterProducer instanceof MethodInsnNode iterCall
                            && iterCall.getOpcode() != INVOKESTATIC
                            && "iterator".equals(iterCall.name)
                            && "()Ljava/util/Iterator;".equals(iterCall.desc)
                            && isCollectionLikeOwner(iterCall.owner, hierarchy)) {
                        out.add(iterCall);
                    }
                }
            }
        }
    }

    private boolean isCollectionLikeOwner(String owner, StorageHierarchy hierarchy) {
        return "java/util/List".equals(owner)
                || "java/util/Collection".equals(owner)
                || "java/lang/Iterable".equals(owner)
                || hierarchy.inherits(owner, "java/util/Collection");
    }

    private boolean guardsEntityArgumentException(MethodInsnNode call, List<String> fieldNames) {
        if (fieldNames == null || fieldNames.isEmpty()) return false;
        AbstractInsnNode cursor = nextRealInsn(call);
        for (int steps = 0; cursor != null && steps < 6; steps++) {
            if (isEntityArgumentExceptionGetStatic(cursor, fieldNames)) return true;
            if (cursor instanceof JumpInsnNode jump) {
                AbstractInsnNode target = nextRealInsn(jump.label);
                for (int branchSteps = 0; target != null && branchSteps < 5; branchSteps++) {
                    if (isEntityArgumentExceptionGetStatic(target, fieldNames)) return true;
                    int op = target.getOpcode();
                    if (op == ATHROW || op == GOTO || (op >= IRETURN && op <= RETURN)) break;
                    target = nextRealInsn(target);
                }
            }
            int opcode = cursor.getOpcode();
            if (opcode == ATHROW || opcode == GOTO || (opcode >= IRETURN && opcode <= RETURN)) break;
            cursor = nextRealInsn(cursor);
        }
        return false;
    }

    private boolean isEntityArgumentExceptionGetStatic(AbstractInsnNode insn, List<String> fieldNames) {
        return insn instanceof FieldInsnNode field
                && field.getOpcode() == GETSTATIC
                && StorageRole.ENTITY_ARGUMENT.target().equals(field.owner)
                && fieldNames.contains(field.name);
    }

    private Map<AbstractInsnNode, Integer> instructionIndexMap(AbstractInsnNode[] instructions) {
        Map<AbstractInsnNode, Integer> map = new IdentityHashMap<>(instructions.length);
        for (int index = 0; index < instructions.length; index++) {
            map.put(instructions[index], index);
        }
        return map;
    }

    private Set<AbstractInsnNode> traceValueProducers(Set<AbstractInsnNode> seeds,
                                                      Frame<SourceValue>[] frames,
                                                      Map<AbstractInsnNode, Integer> indexMap) {
        Set<AbstractInsnNode> producers = Collections.newSetFromMap(new IdentityHashMap<>());
        Set<AbstractInsnNode> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        ArrayDeque<AbstractInsnNode> queue = new ArrayDeque<>(seeds);
        while (!queue.isEmpty()) {
            AbstractInsnNode insn = queue.removeFirst();
            if (insn == null || !visited.add(insn)) continue;
            int opcode = insn.getOpcode();
            Integer idx = indexMap.get(insn);
            Frame<SourceValue> frame = idx == null ? null : frames[idx];
            if (insn instanceof VarInsnNode load && opcode == ALOAD) {
                if (frame != null && load.var < frame.getLocals()) {
                    queue.addAll(frame.getLocal(load.var).insns);
                }
            } else if (insn instanceof VarInsnNode store && opcode == ASTORE) {
                if (frame != null && frame.getStackSize() >= 1) {
                    queue.addAll(frame.getStack(frame.getStackSize() - 1).insns);
                }
            } else if (opcode == CHECKCAST || opcode == DUP) {
                if (frame != null && frame.getStackSize() >= 1) {
                    queue.addAll(frame.getStack(frame.getStackSize() - 1).insns);
                }
            } else {
                producers.add(insn);
            }
        }
        return producers;
    }

    private Set<VarInsnNode> collectReachingLocalStores(Set<AbstractInsnNode> seeds,
                                                        Frame<SourceValue>[] frames,
                                                        Map<AbstractInsnNode, Integer> indexMap) {
        Set<VarInsnNode> stores = Collections.newSetFromMap(new IdentityHashMap<>());
        Set<AbstractInsnNode> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        ArrayDeque<AbstractInsnNode> queue = new ArrayDeque<>(seeds);
        while (!queue.isEmpty()) {
            AbstractInsnNode insn = queue.removeFirst();
            if (insn == null || !visited.add(insn)) continue;
            int opcode = insn.getOpcode();
            Integer idx = indexMap.get(insn);
            Frame<SourceValue> frame = idx == null ? null : frames[idx];
            if (insn instanceof VarInsnNode load && opcode == ALOAD) {
                if (frame != null && load.var < frame.getLocals()) {
                    for (AbstractInsnNode def : frame.getLocal(load.var).insns) {
                        if (def instanceof VarInsnNode store && store.getOpcode() == ASTORE) {
                            stores.add(store);
                        }
                    }
                }
            } else if (opcode == CHECKCAST || opcode == DUP) {
                if (frame != null && frame.getStackSize() >= 1) {
                    queue.addAll(frame.getStack(frame.getStackSize() - 1).insns);
                }
            }
        }
        return stores;
    }

    private boolean patchEntityArgument(MethodNode method, StorageHierarchy hierarchy) {
        String cmdCtxArgs = "(Lcom/mojang/brigadier/context/CommandContext;Ljava/lang/String;)";
        if (matches(method, cmdCtxArgs + "Ljava/util/Collection;",
                "getOptionalEntities", "m_91467_",
                "getOptionalPlayers", "m_91471_")) {
            return SporeEntitySelectorListReturnPatch.forSelectorCollection().apply(method);
        }
        if (matches(method, cmdCtxArgs + "Ljava/util/Collection;",
                "getEntities", "m_91461_")) {
            return SporeEntitySelectorListReturnPatch.forRequiredEntities().apply(method);
        }
        if (matches(method, cmdCtxArgs + "Ljava/util/Collection;",
                "getPlayers", "m_91477_")) {
            return SporeEntitySelectorListReturnPatch.forRequiredPlayers().apply(method);
        }
        if (matchesCovariant(method, hierarchy, cmdCtxArgs, Type.getType(entity).getInternalName(),
                "getEntity", "m_91452_")) {
            return SporeEntitySelectorListReturnPatch.forRequiredSingleEntity(
                    Type.getReturnType(method.desc).getInternalName()).apply(method);
        }
        if (matchesCovariant(method, hierarchy, cmdCtxArgs, "net/minecraft/server/level/ServerPlayer",
                "getPlayer", "m_91474_")) {
            return SporeEntitySelectorListReturnPatch.forRequiredSinglePlayer(
                    Type.getReturnType(method.desc).getInternalName()).apply(method);
        }
        return false;
    }

    private boolean levelQuery(MethodNode method) {
        return matches(method, "(" + entity + aabb + predicate + ")" + list, "getEntities", "m_6249_")
                || matches(method, "(" + typeTest + aabb + predicate + ")" + list, "getEntities", "m_142425_")
                || matches(method, "(" + typeTest + aabb + predicate + list + ")V", "getEntities", "m_261153_")
                || matches(method, "(" + typeTest + aabb + predicate + list + "I)V", "getEntities", "m_260826_");
    }

    private boolean serverQuery(MethodNode method) {
        return matches(method, "(" + typeTest + predicate + ")" + list, "getEntities", "m_143280_")
                || matches(method, "(" + typeTest + predicate + list + ")V", "getEntities", "m_260813_")
                || matches(method, "(" + typeTest + predicate + list + "I)V", "getEntities", "m_261178_");
    }

    private StorageQueryPlan queryPlan(ClassNode owner) {
        if (role != StorageRole.LEVEL && role != StorageRole.SERVER_LEVEL) return null;
        List<MethodNode> queries = new ArrayList<>();
        for (MethodNode method : owner.methods) {
            if ((method.access & (ACC_ABSTRACT | ACC_NATIVE)) == 0
                    && (role == StorageRole.LEVEL ? levelQuery(method) : serverQuery(method))) queries.add(method);
        }
        return new StorageQueryPlan(owner, queries);
    }

    private boolean patchLevel(ClassNode owner, MethodNode method, StorageHierarchy hierarchy, boolean queryHost, StorageQueryPlan queryPlan) throws AnalyzerException {
        if (!queryHost && !levelQuery(method)) return false;
        boolean changed = replaceEntityListAdds(owner, method, hierarchy, queryPlan);
        if (!queryHost) {
            InsnList prefix = new InsnList();
            wrapArgument(prefix, method, 2, "filterPredicate", "(" + predicate + ")" + predicate);
            method.instructions.insert(prefix);
            if (Type.getReturnType(method.desc).getDescriptor().equals(list))
                filterReturns(method, "filterList", "(" + list + ")" + list, null);
            changed = true;
        }
        return changed;
    }

    private boolean patchServerLevel(ClassNode owner, MethodNode method, StorageHierarchy hierarchy, boolean queryHost, StorageQueryPlan queryPlan) throws AnalyzerException {
        String normalize = "normalizeServerLevel";
        if (queryHost || serverQuery(method)) {
            boolean changed = replaceEntityListAdds(owner, method, hierarchy, queryPlan);
            if (!queryHost) {
                InsnList prefix = normalization(method, normalize);
                wrapArgument(prefix, method, 1, "filterPredicate", "(" + predicate + ")" + predicate);
                method.instructions.insert(prefix);
                if (Type.getReturnType(method.desc).getDescriptor().equals(list))
                    filterReturns(method, "filterList", "(" + list + ")" + list, null);
                changed = true;
            }
            return changed;
        }
        if (matches(method, "()" + iterable, "getAllEntities", "m_8583_")) {
            normalizePrefix(method, normalize);
            return filterReturns(method, "filterIterable", "(" + iterable + ")" + iterable, null);
        }
        if (matchesCovariant(method, hierarchy, "(I)", Type.getType(entity).getInternalName(), "getEntity", "m_6815_", "getEntityOrPart", "m_143317_")
                || matchesCovariant(method, hierarchy, "(Ljava/util/UUID;)", Type.getType(entity).getInternalName(), "getEntity", "m_8791_")) {
            guarded(method, normalize, 0, "shouldFilter");
            filterReturns(method, "filterEntityResult", "(Ljava/lang/Object;)Ljava/lang/Object;", Type.getReturnType(method.desc).getInternalName());
            return true;
        }
        if (matches(method, "()Ljava/util/Collection;", "getPartEntities"))
            return filterReturns(method, "filterCollection", "(Ljava/util/Collection;)Ljava/util/Collection;", null);
        if (matches(method, "()" + getter, "getEntities", "m_142646_"))
            return getterReturns(method, normalize, "wrapServerLevelGetter");
        if (matches(method, "(" + entity + ")Z", "addFreshEntity", "m_7967_", "addEntity", "m_8872_", "addWithUUID", "m_8847_", "tryAddFreshEntityWithPassengers", "m_8860_")
                || matches(method, "(" + entity + ")V", "tickNonPassenger", "m_8647_", "addDuringTeleport", "m_143334_"))
            return guarded(method, normalize, 0, "shouldRejectEntityAccess");
        if (matches(method, "(" + entity + entity + ")V", "tickPassenger", "m_8662_")) {
            InsnList prefix = normalization(method, normalize);
            guardArgument(prefix, method, 0, "shouldRejectEntityAccess");
            guardArgument(prefix, method, 1, "shouldRejectEntityAccess");
            method.instructions.insert(prefix);
            return true;
        }
        if (matches(method, "(Ljava/util/function/BooleanSupplier;)V", "tick", "m_8793_")) {
            InsnList prefix = normalization(method, normalize);
            prefix.add(hook(method, "tickEventBus", "()V"));
            method.instructions.insert(prefix);
            wrapTickConsumers(method, hierarchy);
            return true;
        }
        return false;
    }

    private boolean patchClientLevel(MethodNode method, StorageHierarchy hierarchy) {
        String normalize = "normalizeClientLevel";
        if (matches(method, "(ILnet/minecraft/world/entity/Entity$RemovalReason;)V", "removeEntity", "m_171642_"))
            return clientRemovalLookup(method, hierarchy);
        if (matchesCovariant(method, hierarchy, "(I)", Type.getType(entity).getInternalName(), "getEntity", "m_6815_")) {
            guarded(method, normalize, 0, "shouldFilter");
            filterReturns(method, "filterEntityResult", "(Ljava/lang/Object;)Ljava/lang/Object;", Type.getReturnType(method.desc).getInternalName());
            return true;
        }
        if (matches(method, "()" + iterable, "entitiesForRendering", "m_104735_")) {
            normalizePrefix(method, normalize);
            return filterReturns(method, "filterIterable", "(" + iterable + ")" + iterable, null);
        }
        if (matches(method, "()Ljava/util/Collection;", "getPartEntities"))
            return filterReturns(method, "filterCollection", "(Ljava/util/Collection;)Ljava/util/Collection;", null);
        if (matches(method, "()" + getter, "getEntities", "m_142646_"))
            return getterReturns(method, normalize, "wrapClientLevelGetter");
        if (matches(method, "(" + entity + ")V", "tickNonPassenger", "m_104639_"))
            return guarded(method, normalize, 0, "shouldRejectEntityAccess");
        if (matches(method, "(" + entity + entity + ")V", "tickPassenger", "m_104641_")) {
            InsnList prefix = normalization(method, normalize);
            guardArgument(prefix, method, 0, "shouldRejectEntityAccess");
            guardArgument(prefix, method, 1, "shouldRejectEntityAccess");
            method.instructions.insert(prefix);
            return true;
        }
        if (matches(method, "(I" + entity + ")V", "putNonPlayerEntity", "m_104627_", "addEntity", "m_104739_")) {
            InsnList prefix = normalization(method, normalize);
            guardArgument(prefix, method, 0, "shouldFilter");
            guardArgument(prefix, method, 1, "shouldRejectEntityAccess");
            method.instructions.insert(prefix);
            return true;
        }
        if (matches(method, "()V", "tickEntities", "m_104804_")) {
            normalizePrefix(method, normalize);
            wrapTickConsumers(method, hierarchy);
            return true;
        }
        if (matches(method, "(Ljava/util/function/BooleanSupplier;)V", "tick", "m_104726_")) {
            InsnList prefix = normalization(method, normalize);
            prefix.add(hook(method, "tickEventBus", "()V"));
            method.instructions.insert(prefix);
            return true;
        }
        return false;
    }

    private boolean clientRemovalLookup(MethodNode method, StorageHierarchy hierarchy) {
        boolean changed = false;
        for (AbstractInsnNode instruction : method.instructions.toArray()) {
            if (!(instruction instanceof MethodInsnNode call) || call.getOpcode() == INVOKESTATIC
                    || !call.desc.startsWith("(I)") || !isEntityLookup(call.name, call.desc, hierarchy)
                    || !hierarchy.inherits(call.owner, StorageRole.GETTER.target())) continue;
            // If SporeLevelEntityGetterCallSitePlugin wrapped this call at load time, strip the
            // load-time entityGetterGetHook wrapper so entityForRemovalFromLevel owns removal lookup.
            stripCallSitePluginGetWrapper(method.instructions, call, "(Ljava/lang/Object;I)Ljava/lang/Object;");
            int id = allocate(method, Type.INT_TYPE);
            InsnList replacement = new InsnList();
            replacement.add(new VarInsnNode(ISTORE, id));
            replacement.add(new MethodInsnNode(INVOKESTATIC, "java/util/Objects", "requireNonNull",
                    "(Ljava/lang/Object;)Ljava/lang/Object;", false));
            replacement.add(new InsnNode(POP)); // Preserve the original getter expression's side effects.
            replacement.add(new VarInsnNode(ALOAD, 0));
            replacement.add(new VarInsnNode(ILOAD, id));
            replacement.add(hook(method, "entityForRemovalFromLevel", "(Ljava/lang/Object;I)Ljava/lang/Object;"));
            replacement.add(new TypeInsnNode(CHECKCAST, Type.getReturnType(call.desc).getInternalName()));
            method.instructions.insertBefore(call, replacement);
            method.instructions.remove(call);
            changed = true;
        }
        return changed;
    }

    private boolean replaceEntityListAdds(ClassNode owner, MethodNode method, StorageHierarchy hierarchy, StorageQueryPlan queryPlan) throws AnalyzerException {
        // Only result-list identities and their lambda captures are protected. A diagnostic list
        // stays untouched even when it happens to contain an Entity rather than a String.
        Set<AbstractInsnNode> resultAdds = queryPlan.resultAdds(owner.name, method);
        AbstractInsnNode[] instructions = method.instructions.toArray();
        boolean changed = false;
        for (int index = 0; index < instructions.length; index++) {
            if (!(instructions[index] instanceof MethodInsnNode call)
                    || !resultAdds.contains(call)
                    || !"add".equals(call.name) || !"(Ljava/lang/Object;)Z".equals(call.desc)
                    || !("java/util/List".equals(call.owner) || "java/util/Collection".equals(call.owner)
                    || hierarchy.inherits(call.owner, "java/util/List"))) continue;
            method.instructions.insertBefore(call, hook(method, "addVisible", "(Ljava/util/Collection;Ljava/lang/Object;)Z"));
            method.instructions.remove(call);
            changed = true;
        }
        return changed;
    }

    private void wrapTickConsumers(MethodNode method, StorageHierarchy hierarchy) {
        for (AbstractInsnNode instruction : method.instructions.toArray()) {
            if (instruction instanceof MethodInsnNode call && call.desc.equals("(" + consumer + ")V")
                    && (call.name.equals("forEach") || call.name.equals("m_156910_"))
                    && hierarchy.inherits(call.owner, StorageRole.TICK_LIST.target())) {
                method.instructions.insertBefore(call, hook(method, "filterConsumer", "(" + consumer + ")" + consumer));
            }
        }
    }

    private boolean patchEntityListCommand(MethodNode method, StorageHierarchy hierarchy) {
        if ("<init>".equals(method.name) || "<clinit>".equals(method.name)) return false;
        boolean changed = false;
        String forEachHookDesc = "(" + iterable + consumer + ")V";
        for (AbstractInsnNode instruction : method.instructions.toArray()) {
            if (!(instruction instanceof MethodInsnNode call)) continue;
            int opcode = call.getOpcode();
            boolean isIterableForEach = (opcode == INVOKEINTERFACE || opcode == INVOKEVIRTUAL)
                    && "forEach".equals(call.name)
                    && call.desc.equals("(" + consumer + ")V")
                    && ("java/lang/Iterable".equals(call.owner) || hierarchy.inherits(call.owner, "java/lang/Iterable"));
            boolean isEarlyHookForEach = opcode == INVOKESTATIC
                    && "com/Harbinger/Spore/Core/asmHooks/SporeIterableForEachHook".equals(call.owner)
                    && "forEach".equals(call.name)
                    && forEachHookDesc.equals(call.desc);
            if (!isIterableForEach && !isEarlyHookForEach) continue;
            method.instructions.insertBefore(call, hook(method, "forEachFiltered", forEachHookDesc));
            method.instructions.remove(call);
            changed = true;
        }
        // Anti-CPV-inline guard: if an external load-time redirect (e.g. CPV IterableMixin unwrap=true)
        // already inlined Iterable.forEach before retransform, guard every single-Entity void callback/lambda
        // entry (such as lambda$execute$8(Map, Entity)) directly at HEAD.
        if (Type.getReturnType(method.desc).getSort() == Type.VOID) {
            Type[] argTypes = Type.getArgumentTypes(method.desc);
            int entityArgIndex = -1;
            int entityArgCount = 0;
            for (int index = 0; index < argTypes.length; index++) {
                if (argTypes[index].getSort() == Type.OBJECT
                        && hierarchy.inherits(argTypes[index].getInternalName(), "net/minecraft/world/entity/Entity")) {
                    entityArgIndex = index;
                    entityArgCount++;
                }
            }
            if (entityArgCount == 1) {
                InsnList prefix = new InsnList();
                guardArgument(prefix, method, entityArgIndex, "shouldFilterEntityElement");
                method.instructions.insert(prefix);
                changed = true;
            }
        }
        return changed;
    }

    private void guardTrackedCalls(MethodNode method, StorageHierarchy hierarchy) {
        for (AbstractInsnNode instruction : method.instructions.toArray()) {
            if (!(instruction instanceof MethodInsnNode call) || call.getOpcode() == INVOKESTATIC
                    || !hierarchy.inherits(call.owner, StorageRole.TRACKED_ENTITY.target())) continue;
            boolean guarded = (call.name.equals("updatePlayer") || call.name.equals("m_140497_"))
                    && call.desc.equals("(Lnet/minecraft/server/level/ServerPlayer;)V")
                    || (call.name.equals("updatePlayers") || call.name.equals("m_140487_")) && call.desc.equals("(" + list + ")V")
                    || (call.name.equals("broadcast") || call.name.equals("m_140489_") || call.name.equals("broadcastAndSend") || call.name.equals("m_140499_"))
                    && call.desc.equals("(Lnet/minecraft/network/protocol/Packet;)V");
            if (!guarded) continue;
            Type[] arguments = Type.getArgumentTypes(call.desc);
            int[] locals = allocateArguments(method, arguments);
            int receiver = allocate(method, Type.getType(Object.class));
            LabelNode skip = new LabelNode();
            InsnList prefix = new InsnList();
            storeArguments(prefix, arguments, locals);
            prefix.add(new VarInsnNode(ASTORE, receiver));
            prefix.add(new VarInsnNode(ALOAD, receiver));
            prefix.add(hook(method, "shouldFilter", "(Ljava/lang/Object;)Z"));
            prefix.add(new JumpInsnNode(IFNE, skip));
            prefix.add(new VarInsnNode(ALOAD, receiver));
            loadArguments(prefix, arguments, locals);
            method.instructions.insertBefore(call, prefix);
            method.instructions.insert(call, skip);
        }
    }

    private int[] patchExternalCalls(MethodNode method, StorageHierarchy hierarchy) {
        int patched = 0, confirmed = 0;
        for (AbstractInsnNode instruction : method.instructions.toArray()) {
            if (!(instruction instanceof MethodInsnNode call)) continue;
            int opcode = call.getOpcode();
            if (opcode == INVOKESTATIC) continue;
            boolean isGetterInvoke = (opcode == INVOKEINTERFACE && call.itf)
                    || (opcode == INVOKEVIRTUAL && !call.itf)
                    || opcode == INVOKESPECIAL;
            if (!isGetterInvoke) continue;
            String wrapper = externalWrapper(call, hierarchy);
            if (wrapper == null || !hierarchy.inherits(call.owner, StorageRole.GETTER.target())) continue;

            if (wrapper.equals("entityGetterGetInt") || wrapper.equals("entityGetterGetUuid")) {
                boolean isInt = wrapper.equals("entityGetterGetInt");
                String hookDesc = isInt ? "(Ljava/lang/Object;I)Ljava/lang/Object;"
                        : "(Ljava/lang/Object;Ljava/util/UUID;)Ljava/lang/Object;";
                String marker = "SPORE_EXTERNAL_GETTER_V3:" + wrapper + ":" + call.name + call.desc;
                String legacyMarker = "SPORE_EXTERNAL_GETTER_V2:filterEntityResult:" + call.name + call.desc;
                if (nearMarker(call, marker, true)
                        || nearMarker(call, legacyMarker, true)
                        || isWrappedByCallSitePlugin(call, "entityGetterGetHook", hookDesc)) {
                    confirmed++;
                    continue;
                }
                // Spill the int/UUID key into a fresh local before the invocation so stack depth and
                // exception handlers remain unaffected, then invoke entityGetterGetHook(result, key).
                Type keyType = isInt ? Type.INT_TYPE : Type.getType("Ljava/util/UUID;");
                int keyLocal = allocate(method, keyType);
                int resultLocal = allocate(method, Type.getType(Object.class));
                InsnList before = new InsnList();
                before.add(new InsnNode(DUP));
                before.add(new VarInsnNode(keyType.getOpcode(ISTORE), keyLocal));
                method.instructions.insertBefore(call, before);

                InsnList after = marker(marker);
                after.add(new VarInsnNode(ASTORE, resultLocal));
                after.add(new FieldInsnNode(GETSTATIC, entry, "INSTANCE", "L" + hooks + ";"));
                after.add(new VarInsnNode(ALOAD, resultLocal));
                after.add(new VarInsnNode(keyType.getOpcode(ILOAD), keyLocal));
                after.add(new MethodInsnNode(INVOKEINTERFACE, hooks, "entityGetterGetHook", hookDesc, true));
                after.add(new TypeInsnNode(CHECKCAST, Type.getReturnType(call.desc).getInternalName()));
                method.instructions.insert(call, after);
                patched++;
                continue;
            }

            if (wrapper.equals("entityGetterGetAllHook")) {
                String hookDesc = "(" + iterable + ")" + iterable;
                String marker = "SPORE_EXTERNAL_GETTER_V3:entityGetterGetAllHook:" + call.name + call.desc;
                String legacyMarker = "SPORE_EXTERNAL_GETTER_V2:filterIterable:" + call.name + call.desc;
                if (nearMarker(call, marker, true)
                        || nearMarker(call, legacyMarker, true)
                        || isWrappedByCallSitePlugin(call, "entityGetterGetAllHook", hookDesc)) {
                    confirmed++;
                    continue;
                }
                InsnList after = marker(marker);
                after.add(hook(method, "entityGetterGetAllHook", hookDesc));
                method.instructions.insert(call, after);
                patched++;
                continue;
            }

            boolean result = wrapper.equals("filterEntityResult") || wrapper.equals("filterIterable")
                    || wrapper.equals("filterList") || wrapper.equals("filterCollection");
            String marker = "SPORE_EXTERNAL_GETTER_V2:" + wrapper + ":" + call.name + call.desc;
            if (nearMarker(call, marker, result)) { confirmed++; continue; }
            InsnList patch = marker(marker);
            String descriptor;
            if (wrapper.equals("filterEntityResult")) descriptor = "(Ljava/lang/Object;)Ljava/lang/Object;";
            else if (wrapper.equals("filterIterable")) descriptor = "(" + iterable + ")" + iterable;
            else if (wrapper.equals("filterList")) descriptor = "(" + list + ")" + list;
            else if (wrapper.equals("filterCollection")) descriptor = "(Ljava/util/Collection;)Ljava/util/Collection;";
            else if (wrapper.equals("filterConsumer")) descriptor = "(" + consumer + ")" + consumer;
            else descriptor = "(" + abortable + ")" + abortable;
            patch.add(hook(method, wrapper, descriptor));
            if (wrapper.equals("filterEntityResult")) patch.add(new TypeInsnNode(CHECKCAST, Type.getReturnType(call.desc).getInternalName()));
            if (result) method.instructions.insert(call, patch); else method.instructions.insertBefore(call, patch);
            patched++;
        }
        return new int[]{patched, confirmed};
    }

    private boolean isWrappedByCallSitePlugin(MethodInsnNode call, String hookName, String hookDesc) {
        AbstractInsnNode cursor = call.getNext();
        for (int distance = 0; cursor != null && distance < 14; distance++) {
            if (cursor instanceof JumpInsnNode || cursor instanceof LabelNode) break;
            if (cursor instanceof MethodInsnNode invocation) {
                return hooks.equals(invocation.owner)
                        && hookName.equals(invocation.name)
                        && hookDesc.equals(invocation.desc);
            }
            cursor = cursor.getNext();
        }
        return false;
    }

    private void stripCallSitePluginGetWrapper(InsnList instructions, MethodInsnNode call, String hookDesc) {
        AbstractInsnNode prev = previousRealInsn(call);
        if (prev == null || prev.getOpcode() != DUP_X1) return;
        AbstractInsnNode swap = nextRealInsn(call);
        if (swap == null || swap.getOpcode() != SWAP) return;
        AbstractInsnNode field = nextRealInsn(swap);
        if (!(field instanceof FieldInsnNode fi) || fi.getOpcode() != GETSTATIC || !entry.equals(fi.owner)) return;
        AbstractInsnNode dup = nextRealInsn(field);
        if (dup == null || dup.getOpcode() != DUP_X2) return;
        AbstractInsnNode pop = nextRealInsn(dup);
        if (pop == null || pop.getOpcode() != POP) return;
        AbstractInsnNode hookCall = nextRealInsn(pop);
        if (!(hookCall instanceof MethodInsnNode mi) || mi.getOpcode() != INVOKEINTERFACE
                || !hooks.equals(mi.owner) || !"entityGetterGetHook".equals(mi.name) || !hookDesc.equals(mi.desc)) return;
        AbstractInsnNode cast = nextRealInsn(hookCall);
        if (!(cast instanceof TypeInsnNode ti) || ti.getOpcode() != CHECKCAST) return;
        instructions.remove(prev);
        instructions.remove(swap);
        instructions.remove(field);
        instructions.remove(dup);
        instructions.remove(pop);
        instructions.remove(hookCall);
        instructions.remove(cast);
    }

    private AbstractInsnNode previousRealInsn(AbstractInsnNode insn) {
        AbstractInsnNode p = insn == null ? null : insn.getPrevious();
        while (p != null && p.getOpcode() < 0) p = p.getPrevious();
        return p;
    }

    private AbstractInsnNode nextRealInsn(AbstractInsnNode insn) {
        AbstractInsnNode n = insn == null ? null : insn.getNext();
        while (n != null && n.getOpcode() < 0) n = n.getNext();
        return n;
    }

    private boolean isEntityLookup(String name, String descriptor, StorageHierarchy hierarchy) {
        Type[] args = Type.getArgumentTypes(descriptor);
        Type result = Type.getReturnType(descriptor);
        if (args.length != 1 || result.getSort() != Type.OBJECT) return false;
        boolean key = args[0].equals(Type.INT_TYPE) && (name.equals("get") || name.equals("m_142597_"))
                || args[0].getDescriptor().equals("Ljava/util/UUID;") && (name.equals("get") || name.equals("m_142694_"));
        return key && hierarchy.inherits(result.getInternalName(), "net/minecraft/world/level/entity/EntityAccess");
    }

    private String externalWrapper(MethodInsnNode call, StorageHierarchy hierarchy) {
        if (isEntityLookup(call.name, call.desc, hierarchy)) {
            return call.desc.startsWith("(I)") ? "entityGetterGetInt" : "entityGetterGetUuid";
        }
        if ((call.name.equals("getAll") || call.name.equals("m_142273_")) && call.desc.equals("()" + iterable))
            return "entityGetterGetAllHook";
        if ((call.name.equals("getAll") || call.name.equals("m_142273_")) && call.desc.equals("()" + list))
            return "filterList";
        if ((call.name.equals("getAll") || call.name.equals("m_142273_")) && call.desc.equals("()Ljava/util/Collection;"))
            return "filterCollection";
        if ((call.name.equals("get") || call.name.equals("m_142232_")) && call.desc.equals("(" + aabb + consumer + ")V"))
            return "filterConsumer";
        if ((call.name.equals("get") || call.name.equals("m_142690_")) && call.desc.equals("(" + typeTest + abortable + ")V")
                || (call.name.equals("get") || call.name.equals("m_142137_")) && call.desc.equals("(" + typeTest + aabb + abortable + ")V"))
            return "filterAbortableConsumer";
        return null;
    }

    /** Used to limit the first loaded-external-caller pass to actual getter call sites. */
    public final boolean hasExternalGetterCalls(ClassLoader loader, byte[] bytes, Class<?> actualClass) {
        ClassNode node = new ClassNode();
        new ClassReader(bytes).accept(node, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        if (excluded(node.name)) return false;
        StorageHierarchy hierarchy = new StorageHierarchy(loader, node, actualClass);
        for (MethodNode method : node.methods) for (AbstractInsnNode instruction : method.instructions.toArray())
            if (instruction instanceof MethodInsnNode call && externalWrapper(call, hierarchy) != null
                    && hierarchy.inherits(call.owner, StorageRole.GETTER.target())) return true;
        return false;
    }

    private boolean nearMarker(AbstractInsnNode call, String marker, boolean after) {
        AbstractInsnNode cursor = after ? call.getNext() : call.getPrevious();
        for (int distance = 0; cursor != null && distance < 12; distance++) {
            if (cursor instanceof LdcInsnNode constant && marker.equals(constant.cst)) return true;
            if (cursor instanceof JumpInsnNode || cursor instanceof LabelNode) break;
            if (cursor instanceof MethodInsnNode invocation && !hooks.equals(invocation.owner)) break;
            cursor = after ? cursor.getNext() : cursor.getPrevious();
        }
        return false;
    }

    private boolean matches(MethodNode method, String descriptor, String... names) {
        if (!descriptor.equals(method.desc)) return false;
        for (String name : names) if (name.equals(method.name)) return true;
        return false;
    }

    /** Match a declared API's argument shape while accepting only proven covariant reference returns. */
    private boolean matchesCovariant(MethodNode method, StorageHierarchy hierarchy, String parameters,
                                     String resultBase, String... names) {
        if (!method.desc.startsWith(parameters)) return false;
        boolean named = false;
        for (String name : names) if (name.equals(method.name)) { named = true; break; }
        Type result = Type.getReturnType(method.desc);
        return named && result.getSort() == Type.OBJECT && hierarchy.inherits(result.getInternalName(), resultBase);
    }

    private int argumentLocal(MethodNode method, int argument) {
        Type[] arguments = Type.getArgumentTypes(method.desc);
        int local = (method.access & ACC_STATIC) == 0 ? 1 : 0;
        for (int index = 0; index < argument; index++) local += arguments[index].getSize();
        return local;
    }

    private int allocate(MethodNode method, Type type) {
        int local = method.maxLocals;
        method.maxLocals += type.getSize();
        return local;
    }

    private int[] allocateArguments(MethodNode method, Type[] types) {
        int[] locals = new int[types.length];
        for (int index = 0; index < types.length; index++) locals[index] = allocate(method, types[index]);
        return locals;
    }

    private void storeArguments(InsnList instructions, Type[] types, int[] locals) {
        for (int index = types.length - 1; index >= 0; index--)
            instructions.add(new VarInsnNode(types[index].getOpcode(ISTORE), locals[index]));
    }

    private void loadArguments(InsnList instructions, Type[] types, int[] locals) {
        for (int index = 0; index < types.length; index++)
            instructions.add(new VarInsnNode(types[index].getOpcode(ILOAD), locals[index]));
    }

    /**
     * Takes arguments already on the stack and invokes an instance hook. Spilling keeps operands
     * beneath the arguments intact, including two-slot values, and avoids a fragile opcode swap.
     */
    private InsnList hook(MethodNode method, String name, String descriptor) {
        Type[] arguments = Type.getArgumentTypes(descriptor);
        int[] locals = allocateArguments(method, arguments);
        InsnList instructions = new InsnList();
        storeArguments(instructions, arguments, locals);
        instructions.add(new FieldInsnNode(GETSTATIC, entry, "INSTANCE", "L" + hooks + ";"));
        loadArguments(instructions, arguments, locals);
        instructions.add(new MethodInsnNode(INVOKEINTERFACE, hooks, name, descriptor, true));
        return instructions;
    }

    private InsnList normalization(MethodNode method, String name) {
        InsnList prefix = new InsnList();
        if (name != null) {
            prefix.add(new VarInsnNode(ALOAD, 0));
            prefix.add(hook(method, name, "(Ljava/lang/Object;)V"));
        }
        return prefix;
    }

    private boolean normalizePrefix(MethodNode method, String name) {
        method.instructions.insert(normalization(method, name));
        return true;
    }

    private boolean constructorNormalize(MethodNode method, String name) {
        boolean changed = false;
        for (AbstractInsnNode instruction : method.instructions.toArray()) if (instruction.getOpcode() == RETURN) {
            method.instructions.insertBefore(instruction, normalization(method, name));
            changed = true;
        }
        return changed;
    }

    private boolean guarded(MethodNode method, String normalize, int argument, String predicate) {
        InsnList prefix = normalization(method, normalize);
        guardArgument(prefix, method, argument, predicate);
        method.instructions.insert(prefix);
        return true;
    }

    private void guardArgument(InsnList instructions, MethodNode method, int index, String predicate) {
        Type type = Type.getArgumentTypes(method.desc)[index];
        instructions.add(new VarInsnNode(type.getOpcode(ILOAD), argumentLocal(method, index)));
        if (type.getSort() == Type.INT) instructions.add(new MethodInsnNode(INVOKESTATIC, "java/lang/Integer", "valueOf", "(I)Ljava/lang/Integer;", false));
        else if (type.getSort() != Type.OBJECT && type.getSort() != Type.ARRAY)
            throw new IllegalArgumentException("Unsupported entity key type " + type);
        instructions.add(hook(method, predicate, "(Ljava/lang/Object;)Z"));
        guardResult(instructions, Type.getReturnType(method.desc));
    }

    private void guardResult(InsnList instructions, Type result) {
        LabelNode accepted = new LabelNode();
        instructions.add(new JumpInsnNode(IFEQ, accepted));
        switch (result.getSort()) {
            case Type.VOID -> instructions.add(new InsnNode(RETURN));
            case Type.BOOLEAN, Type.BYTE, Type.CHAR, Type.SHORT, Type.INT -> {
                instructions.add(new InsnNode(ICONST_0)); instructions.add(new InsnNode(IRETURN));
            }
            case Type.OBJECT, Type.ARRAY -> {
                instructions.add(new InsnNode(ACONST_NULL)); instructions.add(new InsnNode(ARETURN));
            }
            default -> throw new IllegalArgumentException("Unsupported entity guard return " + result);
        }
        instructions.add(accepted);
    }

    private void wrapArgument(InsnList prefix, MethodNode method, int index, String hookName, String descriptor) {
        int local = argumentLocal(method, index);
        Type type = Type.getArgumentTypes(method.desc)[index];
        prefix.add(new VarInsnNode(type.getOpcode(ILOAD), local));
        prefix.add(hook(method, hookName, descriptor));
        prefix.add(new VarInsnNode(type.getOpcode(ISTORE), local));
    }

    private boolean consumerPrefix(MethodNode method, String normalize, int index, boolean isAbortable) {
        InsnList prefix = normalization(method, normalize);
        String type = isAbortable ? abortable : consumer;
        wrapArgument(prefix, method, index, isAbortable ? "filterAbortableConsumer" : "filterConsumer", "(" + type + ")" + type);
        method.instructions.insert(prefix);
        return true;
    }

    private boolean filterReturns(MethodNode method, String hookName, String descriptor, String cast) {
        boolean changed = false;
        for (AbstractInsnNode instruction : method.instructions.toArray()) if (instruction.getOpcode() == ARETURN) {
            InsnList suffix = hook(method, hookName, descriptor);
            if (cast != null) suffix.add(new TypeInsnNode(CHECKCAST, cast));
            method.instructions.insertBefore(instruction, suffix);
            changed = true;
        }
        return changed;
    }

    private boolean receiverReturns(MethodNode method, String hookName, String returnType) {
        boolean changed = false;
        int resultLocal = allocate(method, Type.getType(returnType));
        for (AbstractInsnNode instruction : method.instructions.toArray()) if (instruction.getOpcode() == ARETURN) {
            InsnList suffix = new InsnList();
            suffix.add(new VarInsnNode(ASTORE, resultLocal));
            suffix.add(new VarInsnNode(ALOAD, 0));
            suffix.add(new VarInsnNode(ALOAD, resultLocal));
            suffix.add(hook(method, hookName, "(Ljava/lang/Object;" + returnType + ")" + returnType));
            method.instructions.insertBefore(instruction, suffix);
            changed = true;
        }
        return changed;
    }

    private boolean countReturns(MethodNode method, String hookName) {
        boolean changed = false;
        int resultLocal = allocate(method, Type.INT_TYPE);
        for (AbstractInsnNode instruction : method.instructions.toArray()) if (instruction.getOpcode() == IRETURN) {
            InsnList suffix = new InsnList();
            suffix.add(new VarInsnNode(ISTORE, resultLocal));
            suffix.add(new VarInsnNode(ALOAD, 0));
            suffix.add(new VarInsnNode(ILOAD, resultLocal));
            suffix.add(hook(method, hookName, "(Ljava/lang/Object;I)I"));
            method.instructions.insertBefore(instruction, suffix);
            changed = true;
        }
        return changed;
    }

    private boolean getterReturns(MethodNode method, String normalize, String wrapper) {
        normalizePrefix(method, normalize);
        for (AbstractInsnNode instruction : method.instructions.toArray()) if (instruction.getOpcode() == ARETURN) {
            InsnList suffix = new InsnList();
            suffix.add(new VarInsnNode(ALOAD, 0));
            suffix.add(hook(method, wrapper, "(" + getter + "Ljava/lang/Object;)" + getter));
            method.instructions.insertBefore(instruction, suffix);
        }
        return true;
    }

    private boolean tickScope(MethodNode method, boolean client) {
        LabelNode start = new LabelNode(), end = new LabelNode(), exceptionalExit = new LabelNode();
        int throwable = allocate(method, Type.getType(Throwable.class));
        InsnList prefix = tickCall(method, "enterTick", client);
        prefix.add(start);
        method.instructions.insert(prefix);
        InsnList normalExits = new InsnList();
        for (AbstractInsnNode instruction : method.instructions.toArray()) if (instruction.getOpcode() == RETURN) {
            // RETURN discards the operand stack. A cancellable Mixin at an INVOKE can leave
            // that invocation's arguments on it, unlike an ordinary empty-stack return.
            // Give each return its own epilogue so unrelated stack shapes never merge.
            LabelNode normalExit = new LabelNode();
            method.instructions.set(instruction, new JumpInsnNode(GOTO, normalExit));
            normalExits.add(normalExit);
            normalExits.add(tickCall(method, "exitTick", client));
            normalExits.add(new InsnNode(RETURN));
        }
        method.instructions.add(end);
        // Cleanup stays outside both the original handlers and our catch-all. An exit hook
        // failure must neither enter a game handler nor cause a second exitTick invocation.
        method.instructions.add(normalExits);
        method.instructions.add(exceptionalExit);
        method.instructions.add(new VarInsnNode(ASTORE, throwable));
        method.instructions.add(tickCall(method, "exitTick", client));
        method.instructions.add(new VarInsnNode(ALOAD, throwable));
        method.instructions.add(new InsnNode(ATHROW));
        // Append after existing catches so the original handlers still see their exceptions first.
        method.tryCatchBlocks.add(new TryCatchBlockNode(start, end, exceptionalExit, null));
        return true;
    }

    private InsnList tickCall(MethodNode method, String hookName, boolean client) {
        InsnList instructions = new InsnList();
        instructions.add(new VarInsnNode(ALOAD, 0));
        instructions.add(new InsnNode(client ? ICONST_1 : ICONST_0));
        instructions.add(hook(method, hookName, "(Ljava/lang/Object;Z)V"));
        return instructions;
    }

    private boolean containsMarker(MethodNode method, String value) {
        for (AbstractInsnNode instruction : method.instructions.toArray())
            if (instruction instanceof LdcInsnNode constant && value.equals(constant.cst)) return true;
        return false;
    }

    private InsnList marker(String value) {
        InsnList instructions = new InsnList();
        instructions.add(new LdcInsnNode(value));
        instructions.add(new InsnNode(POP));
        return instructions;
    }
}
