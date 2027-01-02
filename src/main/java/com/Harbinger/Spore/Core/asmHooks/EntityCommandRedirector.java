package com.Harbinger.Spore.Core.asmHooks;

import com.Harbinger.Spore.Core.SConfig;
import com.Harbinger.Spore.Core.agents.JVMTIPointerUtil;
import com.Harbinger.Spore.Core.utils.BytecodeUtil;
import com.Harbinger.Spore.Core.utils.ClassReflectionUtil;
import com.Harbinger.Spore.Core.utils.ClassUtil;
import com.Harbinger.Spore.Core.utils.HotSpotMethodRedirectSupport;
import com.Harbinger.Spore.Core.utils.LogUtil;
import com.mojang.brigadier.context.CommandContext;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.arguments.EntityArgument;
import net.minecraft.commands.arguments.GameProfileArgument;
import net.minecraft.commands.arguments.MessageArgument;
import net.minecraft.commands.arguments.ScoreHolderArgument;
import net.minecraft.commands.arguments.selector.EntitySelector;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.network.chat.contents.EntityDataSource;
import net.minecraft.network.chat.contents.ScoreContents;
import net.minecraft.network.chat.contents.SelectorContents;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.AbortableIterationConsumer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.entity.EntityAccess;
import net.minecraft.world.level.entity.EntityTypeTest;
import net.minecraft.world.level.entity.LevelEntityGetterAdapter;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.fml.loading.FMLEnvironment;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.stream.Stream;

/**
 * Idempotent, fault-isolated coordinator that redirects all vanilla/Forge methods involving
 * {@code LevelEntityGetter.*} and {@code EntitySelector.*} (43 methods across 13 classes) via
 * HotSpot {@code Method*} entry-pointer dual trampolines to clean {@code Unsafe.defineClass0}-remapped
 * copies of {@link EntityCommand} and {@link EntityCommandAbortableAdapter} (defined under Spore's
 * DRx+VEH {@code ClassFileParser} bypass).
 *
 * <p>Every method redirect is completely independent: a failure to resolve or patch one target
 * method is logged once and never aborts or blocks any other target method.
 */
public final class EntityCommandRedirector {
    public static final String TARGET_CLASS_NAME =
            "net.minecraftforge.server.command.EntityCommand$EntityListCommand";
    public static final String REPLACEMENT_CLASS_NAME =
            "com.Harbinger.Spore.Core.asmHooks.EntityCommand";
    public static final String ABORTABLE_ADAPTER_CLASS_NAME =
            "com.Harbinger.Spore.Core.asmHooks.EntityCommandAbortableAdapter";

    private static final String CLIENT_LEVEL_CLASS_NAME =
            "net.minecraft.client.multiplayer.ClientLevel";
    private static final String LEVEL_CLASS_NAME =
            "net.minecraft.world.level.Level";
    private static final String SERVER_LEVEL_CLASS_NAME =
            "net.minecraft.server.level.ServerLevel";
    private static final String GETTER_ADAPTER_CLASS_NAME =
            "net.minecraft.world.level.entity.LevelEntityGetterAdapter";
    private static final String ENTITY_SELECTOR_CLASS_NAME =
            "net.minecraft.commands.arguments.selector.EntitySelector";
    private static final String ENTITY_ARGUMENT_CLASS_NAME =
            "net.minecraft.commands.arguments.EntityArgument";
    private static final String MESSAGE_PART_CLASS_NAME =
            "net.minecraft.commands.arguments.MessageArgument$Part";
    private static final String SCORE_HOLDER_SELECTOR_CLASS_NAME =
            "net.minecraft.commands.arguments.ScoreHolderArgument$SelectorResult";
    private static final String GAME_PROFILE_SELECTOR_CLASS_NAME =
            "net.minecraft.commands.arguments.GameProfileArgument$SelectorResult";
    private static final String ENTITY_DATA_SOURCE_CLASS_NAME =
            "net.minecraft.network.chat.contents.EntityDataSource";
    private static final String SCORE_CONTENTS_CLASS_NAME =
            "net.minecraft.network.chat.contents.ScoreContents";
    private static final String SELECTOR_CONTENTS_CLASS_NAME =
            "net.minecraft.network.chat.contents.SelectorContents";

    private static final String SPEC_ID_ENTITY_LIST_EXECUTE = "EntityListCommand.execute";

    public static final class CallerResetSpec {
        private final String ownerClassName; // null means same owner as targetClassName
        private final String[] exactNames;
        private final String namePrefix;

        private CallerResetSpec(String ownerClassName, String[] exactNames, String namePrefix) {
            this.ownerClassName = ownerClassName;
            this.exactNames = exactNames;
            this.namePrefix = namePrefix;
        }

        public static CallerResetSpec sameOwnerExact(String... names) {
            return new CallerResetSpec(null, names, null);
        }

        public static CallerResetSpec sameOwnerPrefix(String prefix) {
            return new CallerResetSpec(null, null, prefix);
        }

        public static CallerResetSpec otherOwnerExact(String ownerClassName, String... names) {
            return new CallerResetSpec(ownerClassName, names, null);
        }

        public static CallerResetSpec otherOwnerPrefix(String ownerClassName, String prefix) {
            return new CallerResetSpec(ownerClassName, null, prefix);
        }
    }

    public static final class RedirectSpec {
        private final String id;
        private final String targetClassName;
        private final String mcpName;
        private final String srgName;
        private final boolean targetStatic;
        private final Class<?>[] targetParamTypes;
        private final Class<?> returnType;
        private final String hookMethodName;
        private final Class<?> hookReceiverType; // null when targetStatic == true
        private final boolean clientOnly;
        private final boolean clientRelevant;
        private final CallerResetSpec[] callerResets;

        private RedirectSpec(String id,
                             String targetClassName,
                             String mcpName,
                             String srgName,
                             boolean targetStatic,
                             Class<?>[] targetParamTypes,
                             Class<?> returnType,
                             String hookMethodName,
                             Class<?> hookReceiverType,
                             boolean clientOnly,
                             boolean clientRelevant,
                             CallerResetSpec... callerResets) {
            this.id = id;
            this.targetClassName = targetClassName;
            this.mcpName = mcpName;
            this.srgName = srgName;
            this.targetStatic = targetStatic;
            this.targetParamTypes = targetParamTypes;
            this.returnType = returnType;
            this.hookMethodName = hookMethodName;
            this.hookReceiverType = hookReceiverType;
            this.clientOnly = clientOnly;
            this.clientRelevant = clientRelevant;
            this.callerResets = callerResets != null ? callerResets : new CallerResetSpec[0];
        }

        public String id() { return id; }
        public String targetClassName() { return targetClassName; }
        public String mcpName() { return mcpName; }
        public String srgName() { return srgName; }
        public boolean targetStatic() { return targetStatic; }
        public Class<?>[] targetParamTypes() { return targetParamTypes.clone(); }
        public Class<?> returnType() { return returnType; }
        public String hookMethodName() { return hookMethodName; }
        public Class<?> hookReceiverType() { return hookReceiverType; }
        public boolean clientOnly() { return clientOnly; }
        public boolean clientRelevant() { return clientRelevant; }

        public Class<?>[] hookParamTypes() {
            if (targetStatic) {
                return targetParamTypes.clone();
            }
            Class<?>[] params = new Class<?>[targetParamTypes.length + 1];
            params[0] = hookReceiverType;
            System.arraycopy(targetParamTypes, 0, params, 1, targetParamTypes.length);
            return params;
        }
    }

    public static final class RedirectReport {
        private final int attempted;
        private final int succeeded;
        private final int failed;
        private final int skipped;
        private final Map<String, String> failures;

        public RedirectReport(int attempted, int succeeded, int failed, int skipped, Map<String, String> failures) {
            this.attempted = attempted;
            this.succeeded = succeeded;
            this.failed = failed;
            this.skipped = skipped;
            this.failures = Collections.unmodifiableMap(new LinkedHashMap<>(failures));
        }

        public int attempted() { return attempted; }
        public int succeeded() { return succeeded; }
        public int failed() { return failed; }
        public int skipped() { return skipped; }
        public Map<String, String> failures() { return failures; }
    }

    private static final List<RedirectSpec> SPECS = buildSpecs();

    private static final Object INIT_LOCK = new Object();
    private static volatile Class<?> cleanAbortableAdapterClass;
    private static volatile Class<?> cleanEntityCommandClass;
    private static final ConcurrentHashMap<String, Method> REDIRECTED_TARGETS = new ConcurrentHashMap<>();
    private static final Set<String> LOGGED_FAILURES = ConcurrentHashMap.newKeySet();

    private EntityCommandRedirector() {
    }

    private static List<RedirectSpec> buildSpecs() {
        List<RedirectSpec> list = new ArrayList<>(43);

        // 0. Forge EntityCommand$EntityListCommand (1)
        list.add(new RedirectSpec(
                SPEC_ID_ENTITY_LIST_EXECUTE,
                TARGET_CLASS_NAME,
                "execute", "execute",
                true,
                new Class<?>[]{CommandSourceStack.class, String.class, ResourceKey.class},
                int.class,
                "execute", null,
                false, false,
                CallerResetSpec.sameOwnerPrefix("lambda$register$")
        ));

        // 1. LevelEntityGetterAdapter (6)
        list.add(new RedirectSpec(
                "LevelEntityGetterAdapter.get(int)",
                GETTER_ADAPTER_CLASS_NAME,
                "get", "m_142597_",
                false,
                new Class<?>[]{int.class},
                EntityAccess.class,
                "adapterGetById", LevelEntityGetterAdapter.class,
                false, true
        ));
        list.add(new RedirectSpec(
                "LevelEntityGetterAdapter.get(UUID)",
                GETTER_ADAPTER_CLASS_NAME,
                "get", "m_142694_",
                false,
                new Class<?>[]{UUID.class},
                EntityAccess.class,
                "adapterGetByUuid", LevelEntityGetterAdapter.class,
                false, true
        ));
        list.add(new RedirectSpec(
                "LevelEntityGetterAdapter.getAll()",
                GETTER_ADAPTER_CLASS_NAME,
                "getAll", "m_142273_",
                false,
                new Class<?>[0],
                Iterable.class,
                "adapterGetAll", LevelEntityGetterAdapter.class,
                false, true
        ));
        list.add(new RedirectSpec(
                "LevelEntityGetterAdapter.get(EntityTypeTest,AbortableIterationConsumer)",
                GETTER_ADAPTER_CLASS_NAME,
                "get", "m_142690_",
                false,
                new Class<?>[]{EntityTypeTest.class, AbortableIterationConsumer.class},
                void.class,
                "adapterGetByType", LevelEntityGetterAdapter.class,
                false, true
        ));
        list.add(new RedirectSpec(
                "LevelEntityGetterAdapter.get(AABB,Consumer)",
                GETTER_ADAPTER_CLASS_NAME,
                "get", "m_142232_",
                false,
                new Class<?>[]{AABB.class, Consumer.class},
                void.class,
                "adapterGetByAabb", LevelEntityGetterAdapter.class,
                false, true
        ));
        list.add(new RedirectSpec(
                "LevelEntityGetterAdapter.get(EntityTypeTest,AABB,AbortableIterationConsumer)",
                GETTER_ADAPTER_CLASS_NAME,
                "get", "m_142137_",
                false,
                new Class<?>[]{EntityTypeTest.class, AABB.class, AbortableIterationConsumer.class},
                void.class,
                "adapterGetByTypeAabb", LevelEntityGetterAdapter.class,
                false, true
        ));

        // 2. Level (4)
        list.add(new RedirectSpec(
                "Level.getEntities(Entity,AABB,Predicate)",
                LEVEL_CLASS_NAME,
                "getEntities", "m_6249_",
                false,
                new Class<?>[]{Entity.class, AABB.class, Predicate.class},
                List.class,
                "levelGetEntitiesByEntity", Level.class,
                false, true
        ));
        list.add(new RedirectSpec(
                "Level.getEntities(EntityTypeTest,AABB,Predicate)",
                LEVEL_CLASS_NAME,
                "getEntities", "m_142425_",
                false,
                new Class<?>[]{EntityTypeTest.class, AABB.class, Predicate.class},
                List.class,
                "levelGetEntitiesByTypeAabb", Level.class,
                false, true
        ));
        list.add(new RedirectSpec(
                "Level.getEntities(EntityTypeTest,AABB,Predicate,List)",
                LEVEL_CLASS_NAME,
                "getEntities", "m_261153_",
                false,
                new Class<?>[]{EntityTypeTest.class, AABB.class, Predicate.class, List.class},
                void.class,
                "levelGetEntitiesByTypeAabbList", Level.class,
                false, true,
                CallerResetSpec.sameOwnerExact("getEntities", "m_142425_")
        ));
        list.add(new RedirectSpec(
                "Level.getEntities(EntityTypeTest,AABB,Predicate,List,int)",
                LEVEL_CLASS_NAME,
                "getEntities", "m_260826_",
                false,
                new Class<?>[]{EntityTypeTest.class, AABB.class, Predicate.class, List.class, int.class},
                void.class,
                "levelGetEntitiesByTypeAabbLimit", Level.class,
                false, true,
                CallerResetSpec.sameOwnerExact("getEntities", "m_261153_", "m_142425_")
        ));

        // 3. ServerLevel (10)
        list.add(new RedirectSpec(
                "ServerLevel.getEntities(EntityTypeTest,Predicate)",
                SERVER_LEVEL_CLASS_NAME,
                "getEntities", "m_143280_",
                false,
                new Class<?>[]{EntityTypeTest.class, Predicate.class},
                List.class,
                "serverLevelGetEntities", ServerLevel.class,
                false, false,
                CallerResetSpec.sameOwnerExact("getDragons", "m_8857_")
        ));
        list.add(new RedirectSpec(
                "ServerLevel.getEntities(EntityTypeTest,Predicate,List)",
                SERVER_LEVEL_CLASS_NAME,
                "getEntities", "m_260813_",
                false,
                new Class<?>[]{EntityTypeTest.class, Predicate.class, List.class},
                void.class,
                "serverLevelGetEntitiesList", ServerLevel.class,
                false, false,
                CallerResetSpec.sameOwnerExact("getEntities", "m_143280_")
        ));
        list.add(new RedirectSpec(
                "ServerLevel.getEntities(EntityTypeTest,Predicate,List,int)",
                SERVER_LEVEL_CLASS_NAME,
                "getEntities", "m_261178_",
                false,
                new Class<?>[]{EntityTypeTest.class, Predicate.class, List.class, int.class},
                void.class,
                "serverLevelGetEntitiesLimit", ServerLevel.class,
                false, false,
                CallerResetSpec.sameOwnerExact("getEntities", "m_260813_", "m_143280_")
        ));
        list.add(new RedirectSpec(
                "ServerLevel.getAllEntities()",
                SERVER_LEVEL_CLASS_NAME,
                "getAllEntities", "m_8583_",
                false,
                new Class<?>[0],
                Iterable.class,
                "serverLevelGetAllEntities", ServerLevel.class,
                false, false
        ));
        list.add(new RedirectSpec(
                "ServerLevel.getEntity(int)",
                SERVER_LEVEL_CLASS_NAME,
                "getEntity", "m_6815_",
                false,
                new Class<?>[]{int.class},
                Entity.class,
                "serverLevelGetEntityById", ServerLevel.class,
                false, false
        ));
        list.add(new RedirectSpec(
                "ServerLevel.getEntity(UUID)",
                SERVER_LEVEL_CLASS_NAME,
                "getEntity", "m_8791_",
                false,
                new Class<?>[]{UUID.class},
                Entity.class,
                "serverLevelGetEntityByUuid", ServerLevel.class,
                false, false
        ));
        list.add(new RedirectSpec(
                "ServerLevel.getEntityOrPart(int)",
                SERVER_LEVEL_CLASS_NAME,
                "getEntityOrPart", "m_143317_",
                false,
                new Class<?>[]{int.class},
                Entity.class,
                "serverLevelGetEntityOrPart", ServerLevel.class,
                false, false
        ));
        list.add(new RedirectSpec(
                "ServerLevel.addPlayer(ServerPlayer)",
                SERVER_LEVEL_CLASS_NAME,
                "addPlayer", "m_8853_",
                false,
                new Class<?>[]{ServerPlayer.class},
                void.class,
                "serverLevelAddPlayer", ServerLevel.class,
                false, false,
                CallerResetSpec.sameOwnerExact(
                        "addDuringCommandTeleport", "m_8622_",
                        "addDuringPortalTeleport", "m_8817_",
                        "addNewPlayer", "m_8834_",
                        "addRespawnedPlayer", "m_8845_"
                )
        ));
        list.add(new RedirectSpec(
                "ServerLevel.getWatchdogStats()",
                SERVER_LEVEL_CLASS_NAME,
                "getWatchdogStats", "m_8590_",
                false,
                new Class<?>[0],
                String.class,
                "serverLevelGetWatchdogStats", ServerLevel.class,
                false, false
        ));
        list.add(new RedirectSpec(
                "ServerLevel.saveDebugReport(Path)",
                SERVER_LEVEL_CLASS_NAME,
                "saveDebugReport", "m_8786_",
                false,
                new Class<?>[]{Path.class},
                void.class,
                "serverLevelSaveDebugReport", ServerLevel.class,
                false, false
        ));

        // 4. ClientLevel (3, client-only; hook receiver typed as Level for dedicated-server safety)
        list.add(new RedirectSpec(
                "ClientLevel.entitiesForRendering()",
                CLIENT_LEVEL_CLASS_NAME,
                "entitiesForRendering", "m_104735_",
                false,
                new Class<?>[0],
                Iterable.class,
                "clientLevelEntitiesForRendering", Level.class,
                true, true
        ));
        list.add(new RedirectSpec(
                "ClientLevel.getEntity(int)",
                CLIENT_LEVEL_CLASS_NAME,
                "getEntity", "m_6815_",
                false,
                new Class<?>[]{int.class},
                Entity.class,
                "clientLevelGetEntityById", Level.class,
                true, true
        ));
        list.add(new RedirectSpec(
                "ClientLevel.removeEntity(int,RemovalReason)",
                CLIENT_LEVEL_CLASS_NAME,
                "removeEntity", "m_171642_",
                false,
                new Class<?>[]{int.class, Entity.RemovalReason.class},
                void.class,
                "clientLevelRemoveEntity", Level.class,
                true, true,
                CallerResetSpec.sameOwnerExact("addEntity", "m_104739_")
        ));

        // 5. EntitySelector (7)
        list.add(new RedirectSpec(
                "EntitySelector.findEntities(CommandSourceStack)",
                ENTITY_SELECTOR_CLASS_NAME,
                "findEntities", "m_121160_",
                false,
                new Class<?>[]{CommandSourceStack.class},
                List.class,
                "selectorFindEntities", EntitySelector.class,
                false, false,
                CallerResetSpec.sameOwnerExact("findSingleEntity", "m_121139_")
        ));
        list.add(new RedirectSpec(
                "EntitySelector.findEntitiesRaw(CommandSourceStack)",
                ENTITY_SELECTOR_CLASS_NAME,
                "findEntitiesRaw", "m_245733_",
                false,
                new Class<?>[]{CommandSourceStack.class},
                List.class,
                "selectorFindEntitiesRaw", EntitySelector.class,
                false, false,
                CallerResetSpec.sameOwnerExact("findEntities", "m_121160_")
        ));
        list.add(new RedirectSpec(
                "EntitySelector.addEntities(List,ServerLevel,Vec3,Predicate)",
                ENTITY_SELECTOR_CLASS_NAME,
                "addEntities", "m_121154_",
                false,
                new Class<?>[]{List.class, ServerLevel.class, Vec3.class, Predicate.class},
                void.class,
                "selectorAddEntities", EntitySelector.class,
                false, false,
                CallerResetSpec.sameOwnerExact("findEntitiesRaw", "m_245733_")
        ));
        list.add(new RedirectSpec(
                "EntitySelector.findSingleEntity(CommandSourceStack)",
                ENTITY_SELECTOR_CLASS_NAME,
                "findSingleEntity", "m_121139_",
                false,
                new Class<?>[]{CommandSourceStack.class},
                Entity.class,
                "selectorFindSingleEntity", EntitySelector.class,
                false, false
        ));
        list.add(new RedirectSpec(
                "EntitySelector.findPlayers(CommandSourceStack)",
                ENTITY_SELECTOR_CLASS_NAME,
                "findPlayers", "m_121166_",
                false,
                new Class<?>[]{CommandSourceStack.class},
                List.class,
                "selectorFindPlayers", EntitySelector.class,
                false, false,
                CallerResetSpec.sameOwnerExact("findSinglePlayer", "m_121163_", "findEntitiesRaw", "m_245733_")
        ));
        list.add(new RedirectSpec(
                "EntitySelector.findSinglePlayer(CommandSourceStack)",
                ENTITY_SELECTOR_CLASS_NAME,
                "findSinglePlayer", "m_121163_",
                false,
                new Class<?>[]{CommandSourceStack.class},
                ServerPlayer.class,
                "selectorFindSinglePlayer", EntitySelector.class,
                false, false
        ));
        list.add(new RedirectSpec(
                "EntitySelector.joinNames(List)",
                ENTITY_SELECTOR_CLASS_NAME,
                "joinNames", "m_175103_",
                true,
                new Class<?>[]{List.class},
                Component.class,
                "selectorJoinNames", null,
                false, false,
                CallerResetSpec.otherOwnerPrefix("net.minecraft.server.commands.BanIpCommands", "lambda$banIp$")
        ));

        // 6. EntityArgument (6 static methods)
        list.add(new RedirectSpec(
                "EntityArgument.getEntity(CommandContext,String)",
                ENTITY_ARGUMENT_CLASS_NAME,
                "getEntity", "m_91452_",
                true,
                new Class<?>[]{CommandContext.class, String.class},
                Entity.class,
                "argGetEntity", null,
                false, false
        ));
        list.add(new RedirectSpec(
                "EntityArgument.getOptionalEntities(CommandContext,String)",
                ENTITY_ARGUMENT_CLASS_NAME,
                "getOptionalEntities", "m_91467_",
                true,
                new Class<?>[]{CommandContext.class, String.class},
                Collection.class,
                "argGetOptionalEntities", null,
                false, false,
                CallerResetSpec.sameOwnerExact("getEntities", "m_91461_")
        ));
        list.add(new RedirectSpec(
                "EntityArgument.getEntities(CommandContext,String)",
                ENTITY_ARGUMENT_CLASS_NAME,
                "getEntities", "m_91461_",
                true,
                new Class<?>[]{CommandContext.class, String.class},
                Collection.class,
                "argGetEntities", null,
                false, false
        ));
        list.add(new RedirectSpec(
                "EntityArgument.getOptionalPlayers(CommandContext,String)",
                ENTITY_ARGUMENT_CLASS_NAME,
                "getOptionalPlayers", "m_91471_",
                true,
                new Class<?>[]{CommandContext.class, String.class},
                Collection.class,
                "argGetOptionalPlayers", null,
                false, false
        ));
        list.add(new RedirectSpec(
                "EntityArgument.getPlayer(CommandContext,String)",
                ENTITY_ARGUMENT_CLASS_NAME,
                "getPlayer", "m_91474_",
                true,
                new Class<?>[]{CommandContext.class, String.class},
                ServerPlayer.class,
                "argGetPlayer", null,
                false, false
        ));
        list.add(new RedirectSpec(
                "EntityArgument.getPlayers(CommandContext,String)",
                ENTITY_ARGUMENT_CLASS_NAME,
                "getPlayers", "m_91477_",
                true,
                new Class<?>[]{CommandContext.class, String.class},
                Collection.class,
                "argGetPlayers", null,
                false, false
        ));

        // 7. Vanilla command & chat component selector callers (6)
        list.add(new RedirectSpec(
                "MessageArgument$Part.toComponent(CommandSourceStack)",
                MESSAGE_PART_CLASS_NAME,
                "toComponent", "m_96860_",
                false,
                new Class<?>[]{CommandSourceStack.class},
                Component.class,
                "messagePartToComponent", MessageArgument.Part.class,
                false, false,
                CallerResetSpec.otherOwnerExact("net.minecraft.commands.arguments.MessageArgument$Message",
                        "toComponent", "m_96849_")
        ));
        list.add(new RedirectSpec(
                "ScoreHolderArgument$SelectorResult.getNames(CommandSourceStack,Supplier)",
                SCORE_HOLDER_SELECTOR_CLASS_NAME,
                "getNames", "m_6582_",
                false,
                new Class<?>[]{CommandSourceStack.class, Supplier.class},
                Collection.class,
                "scoreHolderGetNames", ScoreHolderArgument.SelectorResult.class,
                false, false,
                CallerResetSpec.otherOwnerExact("net.minecraft.commands.arguments.ScoreHolderArgument",
                        "getNames", "m_108226_")
        ));
        list.add(new RedirectSpec(
                "GameProfileArgument$SelectorResult.getNames(CommandSourceStack)",
                GAME_PROFILE_SELECTOR_CLASS_NAME,
                "getNames", "m_6474_",
                false,
                new Class<?>[]{CommandSourceStack.class},
                Collection.class,
                "gameProfileGetNames", GameProfileArgument.SelectorResult.class,
                false, false,
                CallerResetSpec.otherOwnerExact("net.minecraft.commands.arguments.GameProfileArgument",
                        "getGameProfiles", "m_94590_")
        ));
        list.add(new RedirectSpec(
                "EntityDataSource.getData(CommandSourceStack)",
                ENTITY_DATA_SOURCE_CLASS_NAME,
                "getData", "m_213601_",
                false,
                new Class<?>[]{CommandSourceStack.class},
                Stream.class,
                "entityDataSourceGetData", EntityDataSource.class,
                false, false
        ));
        list.add(new RedirectSpec(
                "ScoreContents.findTargetName(CommandSourceStack)",
                SCORE_CONTENTS_CLASS_NAME,
                "findTargetName", "m_237441_",
                false,
                new Class<?>[]{CommandSourceStack.class},
                String.class,
                "scoreContentsFindTargetName", ScoreContents.class,
                false, false,
                CallerResetSpec.sameOwnerExact("resolve", "m_213698_")
        ));
        list.add(new RedirectSpec(
                "SelectorContents.resolve(CommandSourceStack,Entity,int)",
                SELECTOR_CONTENTS_CLASS_NAME,
                "resolve", "m_213698_",
                false,
                new Class<?>[]{CommandSourceStack.class, Entity.class, int.class},
                MutableComponent.class,
                "selectorContentsResolve", SelectorContents.class,
                false, false
        ));

        return Collections.unmodifiableList(list);
    }

    public static List<RedirectSpec> getSpecs() {
        return SPECS;
    }

    public static boolean isRedirectConfigEnabled() {
        try {
            if (SConfig.DATAGEN_SPEC != null && SConfig.DATAGEN_SPEC.isLoaded()) {
                return Boolean.TRUE.equals(SConfig.DATAGEN.entity_list_command_method_redirect.get());
            }
        } catch (Throwable ignored) {
        }
        return true;
    }

    private static boolean isPhysicalClient() {
        try {
            return FMLEnvironment.dist == Dist.CLIENT;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * Idempotently ensures all common/server method redirects (and client-only redirects when on
     * physical client) are installed. Each method is redirected independently so one failure never
     * prevents any other method from being redirected.
     */
    public static boolean ensureRedirected() {
        RedirectReport report = ensureAllRedirected(isPhysicalClient());
        return report.succeeded() > 0;
    }

    /**
     * Idempotently ensures client-relevant method redirects ({@code ClientLevel}, {@code Level},
     * and {@code LevelEntityGetterAdapter}) are installed. Safe to call from {@code FMLClientSetupEvent}
     * and client-side {@code EntityRemover.releaseUsing}.
     */
    public static boolean ensureClientRedirected() {
        RedirectReport report = runSpecs(true, true);
        return report.succeeded() > 0;
    }

    /**
     * Runs all configured redirect specs independently and returns a per-method summary report.
     */
    public static RedirectReport ensureAllRedirected(boolean includeClient) {
        return runSpecs(includeClient, false);
    }

    private static RedirectReport runSpecs(boolean includeClient, boolean clientRelevantOnly) {
        if (!isRedirectConfigEnabled()) {
            return new RedirectReport(0, 0, 0, SPECS.size(), Collections.emptyMap());
        }
        if (!HotSpotMethodRedirectSupport.INSTANCE.isAvailable()) {
            logFailureOnce("support-unavailable",
                    "HotSpotMethodRedirectSupport unavailable: "
                            + HotSpotMethodRedirectSupport.INSTANCE.getUnavailableReason());
            return new RedirectReport(0, 0, 0, SPECS.size(),
                    Collections.singletonMap("support", HotSpotMethodRedirectSupport.INSTANCE.getUnavailableReason()));
        }

        Class<?> cleanHooks = ensureCleanEntityCommandClass();
        if (cleanHooks == null) {
            logFailureOnce("clean-hooks-unavailable",
                    "Could not prepare clean EntityCommand replacement class");
            return new RedirectReport(0, 0, 0, SPECS.size(),
                    Collections.singletonMap("cleanHooks", "Failed to prepare clean EntityCommand class"));
        }

        Map<String, Class<?>> resolvedClasses = new HashMap<>();
        Map<String, String> failures = new LinkedHashMap<>();
        int attempted = 0;
        int succeeded = 0;
        int failed = 0;
        int skipped = 0;

        for (RedirectSpec spec : SPECS) {
            if (clientRelevantOnly && !spec.clientRelevant()) {
                skipped++;
                continue;
            }
            if (spec.clientOnly() && !includeClient) {
                skipped++;
                continue;
            }
            attempted++;
            try {
                Class<?> targetClass = resolveClassCached(spec.targetClassName(), resolvedClasses);
                if (targetClass == null) {
                    String reason = "Target class not resolvable: " + spec.targetClassName();
                    failures.put(spec.id(), reason);
                    logFailureOnce(spec.id(), spec.id() + " -> " + reason);
                    failed++;
                    continue;
                }
                String failure = redirectSingleSpec(spec, targetClass, cleanHooks, resolvedClasses);
                if (failure == null) {
                    succeeded++;
                } else {
                    failures.put(spec.id(), failure);
                    logFailureOnce(spec.id(), spec.id() + " -> " + failure);
                    failed++;
                }
            } catch (Throwable t) {
                String reason = t.getClass().getSimpleName() + ": " + t.getMessage();
                failures.put(spec.id(), reason);
                logFailureOnce(spec.id(), spec.id() + " threw " + reason);
                failed++;
            }
        }

        return new RedirectReport(attempted, succeeded, failed, skipped, failures);
    }

    /**
     * Backwards-compatible targeted helper redirecting {@code targetListCommandClass.execute} to
     * Spore's clean {@link EntityCommand#execute} copy.
     */
    public static boolean ensureRedirectedForClass(Class<?> targetListCommandClass) {
        if (targetListCommandClass == null || !isRedirectConfigEnabled()) {
            return false;
        }
        if (!HotSpotMethodRedirectSupport.INSTANCE.isAvailable()) {
            logFailureOnce("support-unavailable",
                    "HotSpotMethodRedirectSupport unavailable: "
                            + HotSpotMethodRedirectSupport.INSTANCE.getUnavailableReason());
            return false;
        }
        Class<?> cleanHooks = ensureCleanEntityCommandClass();
        if (cleanHooks == null) {
            logFailureOnce("clean-hooks-unavailable",
                    "Could not prepare clean EntityCommand replacement class");
            return false;
        }
        RedirectSpec executeSpec = SPECS.get(0);
        String failure = redirectSingleSpec(executeSpec, targetListCommandClass, cleanHooks, new HashMap<>());
        if (failure != null) {
            logFailureOnce(executeSpec.id(), executeSpec.id() + " -> " + failure);
            return false;
        }
        return true;
    }

    /**
     * Redirects a single spec against an explicit target class (useful for isolated tests and custom loaders).
     */
    public static boolean ensureSpecRedirectedForClass(String specId, Class<?> targetClass) {
        if (specId == null || targetClass == null || !isRedirectConfigEnabled()) {
            return false;
        }
        if (!HotSpotMethodRedirectSupport.INSTANCE.isAvailable()) {
            return false;
        }
        RedirectSpec matched = null;
        for (RedirectSpec spec : SPECS) {
            if (specId.equals(spec.id())) {
                matched = spec;
                break;
            }
        }
        if (matched == null) {
            return false;
        }
        Class<?> cleanHooks = ensureCleanEntityCommandClass();
        if (cleanHooks == null) {
            return false;
        }
        return redirectSingleSpec(matched, targetClass, cleanHooks, new HashMap<>()) == null;
    }

    private static String redirectSingleSpec(RedirectSpec spec,
                                             Class<?> targetClass,
                                             Class<?> cleanHooksClass,
                                             Map<String, Class<?>> resolvedClasses) {
        Method newMethod = findHookMethod(cleanHooksClass, spec);
        if (newMethod == null) {
            return "Hook method not found: " + cleanHooksClass.getName() + "#" + spec.hookMethodName();
        }
        Method oldMethod = findTargetMethod(targetClass, spec);
        if (oldMethod == null) {
            return "Target method not found on " + targetClass.getName()
                    + " (" + spec.mcpName() + "/" + spec.srgName() + ")";
        }
        List<Method> callersToReset = resolveCallerMethods(spec, targetClass, oldMethod, resolvedClasses);
        boolean ok = HotSpotMethodRedirectSupport.INSTANCE.redirectMethod(oldMethod, newMethod, callersToReset);
        if (!ok) {
            return "HotSpotMethodRedirectSupport.redirectMethod returned false for "
                    + targetClass.getName() + "#" + oldMethod.getName();
        }
        REDIRECTED_TARGETS.put(spec.id(), oldMethod);
        LOGGED_FAILURES.remove(spec.id());
        return null;
    }

    public static boolean isRedirected() {
        Method executeTarget = REDIRECTED_TARGETS.get(SPEC_ID_ENTITY_LIST_EXECUTE);
        if (executeTarget != null && HotSpotMethodRedirectSupport.INSTANCE.isMethodRedirected(executeTarget)) {
            return true;
        }
        for (Method m : REDIRECTED_TARGETS.values()) {
            if (m != null && HotSpotMethodRedirectSupport.INSTANCE.isMethodRedirected(m)) {
                return true;
            }
        }
        return false;
    }

    public static boolean isSpecRedirected(String specId) {
        if (specId == null) {
            return false;
        }
        Method target = REDIRECTED_TARGETS.get(specId);
        return target != null && HotSpotMethodRedirectSupport.INSTANCE.isMethodRedirected(target);
    }

    public static int getRedirectedCount() {
        int count = 0;
        for (Method m : REDIRECTED_TARGETS.values()) {
            if (m != null && HotSpotMethodRedirectSupport.INSTANCE.isMethodRedirected(m)) {
                count++;
            }
        }
        return count;
    }

    public static Class<?> getCleanEntityCommandClass() {
        return cleanEntityCommandClass;
    }

    public static Class<?> getCleanAbortableAdapterClass() {
        return cleanAbortableAdapterClass;
    }

    public static Class<?> ensureCleanEntityCommandClass() {
        Class<?> cached = cleanEntityCommandClass;
        if (cached != null) {
            return cached;
        }
        synchronized (INIT_LOCK) {
            if (cleanEntityCommandClass != null) {
                return cleanEntityCommandClass;
            }
            // Arm native ClassFileParser DRx+VEH bypass before defining our clean copies.
            try {
                JVMTIPointerUtil.installNativeClassFileParserBypass();
            } catch (Throwable ignored) {
            }

            Class<?> cleanAdapter = defineCleanCopy(ABORTABLE_ADAPTER_CLASS_NAME);
            if (cleanAdapter == null) {
                cleanAdapter = EntityCommandAbortableAdapter.class;
            }
            cleanAbortableAdapterClass = cleanAdapter;

            IEntityCommandAbortableFactory factory = null;
            try {
                Object inst = cleanAdapter.getDeclaredConstructor().newInstance();
                if (inst instanceof IEntityCommandAbortableFactory f) {
                    factory = f;
                }
            } catch (Throwable t) {
                LogUtil.errorf("EntityCommandRedirector: cannot instantiate clean abortable adapter %s: %s",
                        cleanAdapter.getName(), t.getMessage());
            }

            Class<?> cleanCmd = defineCleanCopy(REPLACEMENT_CLASS_NAME);
            if (cleanCmd == null) {
                cleanCmd = EntityCommand.class;
            }

            if (factory != null) {
                try {
                    Method setter = cleanCmd.getMethod("setAbortableFactory", IEntityCommandAbortableFactory.class);
                    setter.invoke(null, factory);
                } catch (Throwable t) {
                    LogUtil.errorf("EntityCommandRedirector: cannot wire clean abortable factory into %s: %s",
                            cleanCmd.getName(), t.getMessage());
                }
            }

            cleanEntityCommandClass = cleanCmd;
            return cleanCmd;
        }
    }

    private static Class<?> defineCleanCopy(String binaryClassName) {
        byte[] rawBytes = null;
        try {
            rawBytes = BytecodeUtil.loadClassBytesJarFirst(binaryClassName);
        } catch (Throwable ignored) {
        }
        if (rawBytes == null || rawBytes.length == 0) {
            try {
                rawBytes = BytecodeUtil.loadClassBytes(binaryClassName);
            } catch (Throwable ignored) {
            }
        }
        if (rawBytes == null || rawBytes.length == 0) {
            return null;
        }
        ClassLoader loader = EntityCommandRedirector.class.getClassLoader();
        Class<?> copy = ClassUtil.defineFallbackCopyClass(loader, EntityCommandRedirector.class, rawBytes, true);
        if (copy != null) {
            LogUtil.logf("EntityCommandRedirector prepared clean copy for %s: %s (fallbackCopy=%s)",
                    binaryClassName, copy.getName(), ClassUtil.isFallbackHiddenCopy(copy));
        }
        return copy;
    }

    private static Class<?> resolveClassCached(String binaryName, Map<String, Class<?>> cache) {
        if (cache.containsKey(binaryName)) {
            return cache.get(binaryName);
        }
        Class<?> resolved = resolveClass(binaryName);
        cache.put(binaryName, resolved);
        return resolved;
    }

    private static Class<?> resolveClass(String binaryName) {
        ClassLoader[] candidates = new ClassLoader[]{
                ServerLevel.class.getClassLoader(),
                EntityCommandRedirector.class.getClassLoader(),
                Thread.currentThread().getContextClassLoader()
        };
        for (ClassLoader cl : candidates) {
            if (cl == null) {
                continue;
            }
            try {
                return Class.forName(binaryName, false, cl);
            } catch (Throwable ignored) {
            }
        }
        try {
            return Class.forName(binaryName);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Method findTargetMethod(Class<?> owner, RedirectSpec spec) {
        Method[] declared = ClassReflectionUtil.getDeclaredMethods(owner);
        Class<?>[] expectedParams = spec.targetParamTypes;
        for (Method m : declared) {
            String name = m.getName();
            if (!spec.mcpName.equals(name) && !spec.srgName.equals(name)) {
                continue;
            }
            if (m.isBridge() || m.isSynthetic()) {
                continue;
            }
            if (Modifier.isStatic(m.getModifiers()) != spec.targetStatic) {
                continue;
            }
            if (m.getReturnType() != spec.returnType) {
                continue;
            }
            if (Arrays.equals(m.getParameterTypes(), expectedParams)) {
                return m;
            }
        }
        return null;
    }

    private static Method findHookMethod(Class<?> hooksOwner, RedirectSpec spec) {
        Method[] declared = ClassReflectionUtil.getDeclaredMethods(hooksOwner);
        Class<?>[] expectedParams = spec.hookParamTypes();
        for (Method m : declared) {
            if (!spec.hookMethodName.equals(m.getName())) {
                continue;
            }
            if (!Modifier.isStatic(m.getModifiers())) {
                continue;
            }
            if (m.getReturnType() != spec.returnType) {
                continue;
            }
            if (Arrays.equals(m.getParameterTypes(), expectedParams)) {
                return m;
            }
        }
        return null;
    }

    private static List<Method> resolveCallerMethods(RedirectSpec spec,
                                                     Class<?> targetClass,
                                                     Method oldMethod,
                                                     Map<String, Class<?>> resolvedClasses) {
        if (spec.callerResets.length == 0) {
            return Collections.emptyList();
        }
        List<Method> callers = new ArrayList<>();
        for (CallerResetSpec resetSpec : spec.callerResets) {
            try {
                Class<?> owner = resetSpec.ownerClassName == null
                        ? targetClass
                        : resolveClassCached(resetSpec.ownerClassName, resolvedClasses);
                if (owner == null) {
                    continue;
                }
                Method[] declared = ClassReflectionUtil.getDeclaredMethods(owner);
                for (Method m : declared) {
                    if (m.equals(oldMethod)
                            || Modifier.isAbstract(m.getModifiers())
                            || Modifier.isNative(m.getModifiers())
                            || HotSpotMethodRedirectSupport.INSTANCE.isMethodRedirected(m)) {
                        continue;
                    }
                    String name = m.getName();
                    if (name == null) {
                        continue;
                    }
                    if (resetSpec.namePrefix != null && name.startsWith(resetSpec.namePrefix)) {
                        callers.add(m);
                        continue;
                    }
                    if (resetSpec.exactNames != null) {
                        for (String exact : resetSpec.exactNames) {
                            if (exact.equals(name)) {
                                callers.add(m);
                                break;
                            }
                        }
                    }
                }
            } catch (Throwable ignored) {
                // Caller reset is strictly best-effort and must never fail the redirect itself.
            }
        }
        return callers;
    }

    private static void logFailureOnce(String key, String msg) {
        if (LOGGED_FAILURES.add(key)) {
            LogUtil.error("EntityCommandRedirector: " + msg);
        }
    }
}
