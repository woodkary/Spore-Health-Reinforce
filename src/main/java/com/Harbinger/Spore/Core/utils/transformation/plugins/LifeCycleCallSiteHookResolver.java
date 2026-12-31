package com.Harbinger.Spore.Core.utils.transformation.plugins;

import com.Harbinger.Spore.Core.utils.SporeClassFilter;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Handle;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.InvokeDynamicInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;

import java.io.InputStream;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayDeque;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

public final class LifeCycleCallSiteHookResolver {
    private static final String LIVING_ENTITY_INTERNAL = "net/minecraft/world/entity/LivingEntity";
    private static final String ENTITY_INTERNAL = "net/minecraft/world/entity/Entity";
    private static final String LIVING_ENTITY_DESC = "Lnet/minecraft/world/entity/LivingEntity;";
    public static final String LAMBDA_ADAPTER_OWNER =
            "com/Harbinger/Spore/Core/asmHooks/LifeCycleCallSiteLambdaAdapter";
    public static final String HEALTH_OBJECT_HOOK_DESC =
            "(" + LIVING_ENTITY_DESC + "Ljava/lang/Object;Ljava/lang/Class;)Ljava/lang/Object;";
    public static final String DISCOVERED_OBJECT_HEALTH_HOOK_DESC =
            "(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Class;)Ljava/lang/Object;";

    private static final LifeCycleCallSiteHookSpec HEALTH_FLOAT =
            new LifeCycleCallSiteHookSpec("getHeealth", "(" + LIVING_ENTITY_DESC + "F)F");
    private static final LifeCycleCallSiteHookSpec HEALTH_DOUBLE =
            new LifeCycleCallSiteHookSpec("getHeealth", "(" + LIVING_ENTITY_DESC + "D)D");
    private static final LifeCycleCallSiteHookSpec MAX_HEALTH_FLOAT =
            new LifeCycleCallSiteHookSpec("getMaaxxHeaaltsh", "(" + LIVING_ENTITY_DESC + "F)F");
    private static final LifeCycleCallSiteHookSpec MAX_HEALTH_DOUBLE =
            new LifeCycleCallSiteHookSpec("getMaaxxHeaaltsh", "(" + LIVING_ENTITY_DESC + "D)D");
    private static final LifeCycleCallSiteHookSpec DEAD_OR_DYING =
            new LifeCycleCallSiteHookSpec("isDeeadfOrDyaging", "(" + LIVING_ENTITY_DESC + "Z)Z");
    private static final LifeCycleCallSiteHookSpec ALIVE =
            new LifeCycleCallSiteHookSpec("isAlliive", "(" + LIVING_ENTITY_DESC + "Z)Z");

    private static final LifeCycleCallSiteHookSpec HEALTH_FLOAT_OBJECT =
            new LifeCycleCallSiteHookSpec("getHeealth", "(FLjava/lang/Object;)F", null, false, true, -1);
    private static final LifeCycleCallSiteHookSpec HEALTH_DOUBLE_OBJECT =
            new LifeCycleCallSiteHookSpec("getHeealth", "(DLjava/lang/Object;)D", null, false, true, -1);
    private static final LifeCycleCallSiteHookSpec MAX_HEALTH_FLOAT_OBJECT =
            new LifeCycleCallSiteHookSpec("getMaaxxHeaaltsh", "(FLjava/lang/Object;)F", null, false, true, -1);
    private static final LifeCycleCallSiteHookSpec MAX_HEALTH_DOUBLE_OBJECT =
            new LifeCycleCallSiteHookSpec("getMaaxxHeaaltsh", "(DLjava/lang/Object;)D", null, false, true, -1);
    private static final LifeCycleCallSiteHookSpec DEAD_OR_DYING_OBJECT =
            new LifeCycleCallSiteHookSpec("isDeeadfOrDyaging", "(ZLjava/lang/Object;)Z", null, false, true, -1);
    private static final LifeCycleCallSiteHookSpec ALIVE_OBJECT =
            new LifeCycleCallSiteHookSpec("isAlliive", "(ZLjava/lang/Object;)Z", null, false, true, -1);

    private static final Set<String> EXACT_STATIC_WRAPPER_NAMES = Set.of(
            "getHealth", "m_21223_",
            "getMaxHealth", "m_21233_",
            "isAlive", "m_6084_",
            "isDeadOrDying", "m_21224_"
    );

    private static final int KIND_HEALTH = 1;
    private static final int KIND_MAX_HEALTH = 2;
    private static final int KIND_ALIVE = 3;
    private static final int KIND_DEAD_OR_DYING = 4;

    private static final Set<String> EXACT_VALUE_TYPES = Set.of(
            "java/lang/Float",
            "java/lang/Double",
            "java/util/OptionalDouble",
            "java/math/BigDecimal"
    );

    private static final Set<String> RUNTIME_POLYMORPHIC_TYPES = Set.of(
            "java/lang/Object",
            "java/lang/Number",
            "java/util/Optional"
    );

    private static final Set<String> KNOWN_WRAPPABLE_INTERFACES = Set.of(
            "java/util/function/Supplier",
            "java/util/function/DoubleSupplier",
            "java/util/function/Function",
            "java/util/function/BiFunction",
            "java/util/function/UnaryOperator",
            "java/util/function/BinaryOperator",
            "java/util/function/DoubleUnaryOperator",
            "java/util/function/DoubleBinaryOperator",
            "java/util/function/ToDoubleFunction",
            "java/util/function/ToDoubleBiFunction",
            "java/util/concurrent/Callable",
            "it/unimi/dsi/fastutil/floats/FloatSupplier",
            "it/unimi/dsi/fastutil/floats/FloatUnaryOperator",
            "it/unimi/dsi/fastutil/floats/FloatBinaryOperator",
            "it/unimi/dsi/fastutil/objects/Object2FloatFunction",
            "it/unimi/dsi/fastutil/objects/Object2DoubleFunction"
    );

    private static final Set<String> DIRECT_BLACKLISTED_INTERFACES = Set.of(
            "java/io/Serializable",
            "java/lang/Comparable",
            "java/lang/Cloneable",
            "java/lang/CharSequence",
            "java/lang/AutoCloseable",
            "java/io/Closeable",
            "java/lang/Runnable",
            "java/lang/Appendable",
            "java/lang/constant/Constable",
            "java/lang/constant/ConstantDesc",
            "java/util/Comparator",
            "java/util/EventListener",
            "java/util/RandomAccess",
            "java/util/function/Consumer",
            "java/util/function/BiConsumer",
            "java/util/function/Predicate",
            "java/util/function/BiPredicate",
            "java/util/function/IntSupplier",
            "java/util/function/LongSupplier",
            "java/util/function/BooleanSupplier",
            "java/util/function/IntFunction",
            "java/util/function/LongFunction",
            "java/util/function/DoubleFunction",
            "java/util/function/IntUnaryOperator",
            "java/util/function/LongUnaryOperator",
            "java/util/function/IntBinaryOperator",
            "java/util/function/LongBinaryOperator",
            "java/util/function/ToIntFunction",
            "java/util/function/ToLongFunction"
    );

    private static final Set<String> HIERARCHY_BLACKLISTED_INTERFACES = Set.of(
            "java/util/Collection",
            "java/util/List",
            "java/util/Set",
            "java/util/Queue",
            "java/util/Deque",
            "java/util/Map",
            "java/util/Map$Entry",
            "java/util/Iterator",
            "java/util/ListIterator",
            "java/lang/Iterable",
            "java/util/Spliterator",
            "java/util/stream/BaseStream",
            "java/util/stream/Stream",
            "java/util/concurrent/Future",
            "java/util/concurrent/CompletionStage",
            "net/minecraft/network/chat/Component",
            "net/minecraft/util/FormattedCharSequence",
            "net/minecraft/world/level/entity/EntityAccess",
            "net/minecraft/world/Container",
            "net/minecraft/world/MenuProvider",
            "net/minecraft/world/Nameable",
            "net/minecraftforge/common/capabilities/ICapabilityProvider"
    );

    private static final Set<String> NON_WRAPPABLE_CONCRETE_TYPES = Set.of(
            "java/lang/String",
            "java/lang/Boolean",
            "java/lang/Integer",
            "java/lang/Long",
            "java/lang/Short",
            "java/lang/Byte",
            "java/lang/Character",
            "java/lang/Void",
            "java/lang/Class",
            "java/lang/Throwable",
            "java/lang/Exception",
            "java/lang/RuntimeException",
            "java/lang/Enum",
            "java/lang/Thread",
            "java/util/UUID",
            "java/util/OptionalInt",
            "java/util/OptionalLong",
            "java/math/BigInteger"
    );

    private static final Map<String, InterfaceInspectResult> INTERFACE_INSPECT_CACHE = new ConcurrentHashMap<>();
    private static final InterfaceInspectResult UNREADABLE =
            new InterfaceInspectResult(false, false, false, false, List.of());

    private LifeCycleCallSiteHookResolver() {
    }

    static LifeCycleCallSiteHookSpec resolve(String methodName, String methodDescriptor) {
        return resolve(null, methodName, methodDescriptor, null);
    }

    static LifeCycleCallSiteHookSpec resolve(String callerInternalName,
                                             String methodName,
                                             String methodDescriptor,
                                             ClassLoader fallbackLoader) {
        if (methodName == null || methodDescriptor == null) {
            return null;
        }

        Type returnType;
        try {
            returnType = Type.getReturnType(methodDescriptor);
        } catch (IllegalArgumentException ignored) {
            return null;
        }

        int sort = returnType.getSort();
        if (sort == Type.BOOLEAN) {
            if (nameLooksLikeIsDeadOrDying(methodName)) {
                return DEAD_OR_DYING;
            }
            if (nameLooksLikeIsAlive(methodName)) {
                return ALIVE;
            }
            return null;
        }

        if (sort == Type.FLOAT || sort == Type.DOUBLE) {
            if (nameLooksLikeMaxHealth(methodName)) {
                return sort == Type.FLOAT ? MAX_HEALTH_FLOAT : MAX_HEALTH_DOUBLE;
            }
            if (nameLooksLikeHealth(methodName)) {
                return sort == Type.FLOAT ? HEALTH_FLOAT : HEALTH_DOUBLE;
            }
            return null;
        }

        if ((sort == Type.OBJECT || sort == Type.ARRAY)
                && !nameLooksLikeMaxHealth(methodName)
                && nameLooksLikeHealth(methodName)
                && isStrictlyWrappableReturnType(returnType, callerInternalName, fallbackLoader)) {
            boolean needsCheckCast = !"java/lang/Object".equals(returnType.getInternalName());
            return new LifeCycleCallSiteHookSpec(
                    "getHeealth",
                    HEALTH_OBJECT_HOOK_DESC,
                    returnType,
                    needsCheckCast
            );
        }
        return null;
    }

    /**
     * Full call-site resolver shared by {@code SporeLifeCycleCallSitePlugin} (BEFORE & AFTER)
     * and hidden-class call-site transformers.
     */
    public static LifeCycleCallSiteHookSpec resolveCallSite(String callerInternalName,
                                                            MethodInsnNode call,
                                                            ClassLoader fallbackLoader) {
        if (call == null || call.owner == null || call.name == null || call.desc == null) {
            return null;
        }
        int opcode = call.getOpcode();
        if (opcode == Opcodes.INVOKESTATIC) {
            return resolveStaticCallSite(callerInternalName, call.owner, call.name, call.desc, fallbackLoader);
        }
        if (opcode != Opcodes.INVOKEVIRTUAL
                && opcode != Opcodes.INVOKEINTERFACE
                && opcode != Opcodes.INVOKESPECIAL) {
            return null;
        }

        LifeCycleCallSiteHookSpec base = resolve(callerInternalName, call.name, call.desc, fallbackLoader);
        if (base == null) {
            return null;
        }

        // 1) LivingEntity or subclass: exact strongly-typed (LivingEntity, result) hook.
        if (SuperNameCache.INSTANCE.isSameOrSubclass(call.owner, LIVING_ENTITY_INTERNAL)) {
            return base;
        }

        // 2) Entity (or non-LivingEntity Entity subclass) calling isAlive() / isDeadOrDying():
        //    Entity declares isAlive() (m_6084_), so callers typed as Entity previously missed wrapping.
        if (("isAlliive".equals(base.hookMethodName()) || "isDeeadfOrDyaging".equals(base.hookMethodName()))
                && SuperNameCache.INSTANCE.isSameOrSubclass(call.owner, ENTITY_INTERNAL)) {
            return toResultFirstObjectSpec(base, -1);
        }

        // 3) Custom non-framework interface declaring a 0-arg primitive health/lifecycle query.
        if (opcode == Opcodes.INVOKEINTERFACE
                && base.declaredReturnType() == null
                && !SporeClassFilter.isOwnInternalName(call.owner)
                && !isExcludedFrameworkType(call.owner)
                && !isDirectlyBlacklistedInterface(call.owner)
                && !isJdkInternalName(call.owner)
                && Type.getArgumentTypes(call.desc).length == 0) {
            return toResultFirstObjectSpec(base, -1);
        }

        return null;
    }

    private static LifeCycleCallSiteHookSpec resolveStaticCallSite(String callerInternalName,
                                                                   String owner,
                                                                   String name,
                                                                   String desc,
                                                                   ClassLoader fallbackLoader) {
        if (SporeClassFilter.isOwnInternalName(owner)
                || isJdkInternalName(owner)
                || isExcludedStaticOwner(owner)) {
            return null;
        }
        Type[] args;
        try {
            args = Type.getArgumentTypes(desc);
        } catch (IllegalArgumentException ignored) {
            return null;
        }
        if (args.length == 0) {
            return null;
        }

        LifeCycleCallSiteHookSpec base = resolve(callerInternalName, name, desc, fallbackLoader);
        if (base == null) {
            return null;
        }

        // Case A: Single-argument Object wrapper such as EntityEraser's MethodUtil.getHealth/isAlive/getMaxHealth(Object).
        if (args.length == 1
                && args[0].getSort() == Type.OBJECT
                && "java/lang/Object".equals(args[0].getInternalName())
                && (EXACT_STATIC_WRAPPER_NAMES.contains(name)
                || owner.startsWith("net/apphhzp/eraser_re_service/"))) {
            return toResultFirstObjectSpec(base, 0);
        }

        // Case B: Static helper whose parameter list explicitly contains a LivingEntity or Entity (for alive/dead).
        int livingIndex = -1;
        int entityIndex = -1;
        for (int i = 0; i < args.length; i++) {
            if (args[i].getSort() != Type.OBJECT) {
                continue;
            }
            String internal = args[i].getInternalName();
            if (SuperNameCache.INSTANCE.isSameOrSubclass(internal, LIVING_ENTITY_INTERNAL)) {
                if (livingIndex >= 0) {
                    return null; // ambiguous multiple LivingEntity parameters
                }
                livingIndex = i;
            } else if (SuperNameCache.INSTANCE.isSameOrSubclass(internal, ENTITY_INTERNAL)) {
                if (entityIndex < 0) {
                    entityIndex = i;
                }
            }
        }
        if (livingIndex >= 0) {
            return toResultFirstObjectSpec(base, livingIndex);
        }
        if (entityIndex >= 0
                && (EXACT_STATIC_WRAPPER_NAMES.contains(name)
                || "isAlliive".equals(base.hookMethodName())
                || "isDeeadfOrDyaging".equals(base.hookMethodName()))) {
            return toResultFirstObjectSpec(base, entityIndex);
        }
        return null;
    }

    private static boolean isExcludedStaticOwner(String owner) {
        return owner.startsWith("org/objectweb/")
                || owner.startsWith("org/spongepowered/")
                || SporeClassFilter.isStrictCpwModsPackage(owner)
                || owner.startsWith("it/unimi/")
                || owner.startsWith("com/google/")
                || owner.startsWith("org/apache/")
                || owner.startsWith("org/slf4j/")
                || owner.startsWith("io/netty/")
                || owner.startsWith("org/lwjgl/")
                || owner.startsWith("org/joml/")
                || SporeClassFilter.isStrictMinecraftPackage(owner)
                || SporeClassFilter.isStrictForgePackage(owner)
                || owner.startsWith("com/mojang/");
    }

    private static LifeCycleCallSiteHookSpec toResultFirstObjectSpec(LifeCycleCallSiteHookSpec base,
                                                                     int entityArgIndex) {
        if (base == HEALTH_FLOAT) {
            return entityArgIndex < 0 ? HEALTH_FLOAT_OBJECT
                    : new LifeCycleCallSiteHookSpec("getHeealth", "(FLjava/lang/Object;)F", null, false, true, entityArgIndex);
        }
        if (base == HEALTH_DOUBLE) {
            return entityArgIndex < 0 ? HEALTH_DOUBLE_OBJECT
                    : new LifeCycleCallSiteHookSpec("getHeealth", "(DLjava/lang/Object;)D", null, false, true, entityArgIndex);
        }
        if (base == MAX_HEALTH_FLOAT) {
            return entityArgIndex < 0 ? MAX_HEALTH_FLOAT_OBJECT
                    : new LifeCycleCallSiteHookSpec("getMaaxxHeaaltsh", "(FLjava/lang/Object;)F", null, false, true, entityArgIndex);
        }
        if (base == MAX_HEALTH_DOUBLE) {
            return entityArgIndex < 0 ? MAX_HEALTH_DOUBLE_OBJECT
                    : new LifeCycleCallSiteHookSpec("getMaaxxHeaaltsh", "(DLjava/lang/Object;)D", null, false, true, entityArgIndex);
        }
        if (base == ALIVE) {
            return entityArgIndex < 0 ? ALIVE_OBJECT
                    : new LifeCycleCallSiteHookSpec("isAlliive", "(ZLjava/lang/Object;)Z", null, false, true, entityArgIndex);
        }
        if (base == DEAD_OR_DYING) {
            return entityArgIndex < 0 ? DEAD_OR_DYING_OBJECT
                    : new LifeCycleCallSiteHookSpec("isDeeadfOrDyaging", "(ZLjava/lang/Object;)Z", null, false, true, entityArgIndex);
        }
        if (base.declaredReturnType() != null && "getHeealth".equals(base.hookMethodName())) {
            return new LifeCycleCallSiteHookSpec(
                    "getHeealth",
                    DISCOVERED_OBJECT_HEALTH_HOOK_DESC,
                    base.declaredReturnType(),
                    base.needsCheckCast(),
                    true,
                    entityArgIndex
            );
        }
        return null;
    }

    /**
     * Resolves {@code LambdaMetafactory} method references targeting {@code LivingEntity}/{@code Entity}
     * lifecycle methods (e.g., {@code LivingEntity::getHealth}, {@code Entity::isAlive}).
     */
    public static LambdaWrapSpec resolveLambdaWrap(InvokeDynamicInsnNode indy) {
        if (indy == null || indy.bsm == null || indy.bsmArgs == null || indy.bsmArgs.length < 2) {
            return null;
        }
        if (!"java/lang/invoke/LambdaMetafactory".equals(indy.bsm.getOwner())) {
            return null;
        }
        if (!(indy.bsmArgs[1] instanceof Handle targetHandle)) {
            return null;
        }
        int tag = targetHandle.getTag();
        if (tag != Opcodes.H_INVOKEVIRTUAL
                && tag != Opcodes.H_INVOKEINTERFACE
                && tag != Opcodes.H_INVOKESPECIAL
                && tag != Opcodes.H_INVOKESTATIC) {
            return null;
        }
        String targetOwner = targetHandle.getOwner();
        String targetName = targetHandle.getName();
        String targetDesc = targetHandle.getDesc();
        if (targetOwner == null || targetName == null || targetDesc == null) {
            return null;
        }
        int kind = tag == Opcodes.H_INVOKESTATIC
                ? classifyStaticLambdaTargetKind(targetOwner, targetName, targetDesc)
                : classifyLambdaTargetKind(targetOwner, targetName, targetDesc);
        if (kind == 0) {
            return null;
        }

        Type[] captureArgs;
        Type functionalReturn;
        try {
            captureArgs = Type.getArgumentTypes(indy.desc);
            functionalReturn = Type.getReturnType(indy.desc);
        } catch (IllegalArgumentException ignored) {
            return null;
        }
        if (functionalReturn.getSort() != Type.OBJECT) {
            return null;
        }
        String functionalInternal = functionalReturn.getInternalName();

        if (captureArgs.length == 0) {
            if ("java/util/function/Function".equals(functionalInternal)) {
                return new LambdaWrapSpec("wrapFunction",
                        "(Ljava/util/function/Function;I)Ljava/util/function/Function;", kind, false);
            }
            if ("java/util/function/Predicate".equals(functionalInternal)
                    && (kind == KIND_ALIVE || kind == KIND_DEAD_OR_DYING)) {
                return new LambdaWrapSpec("wrapPredicate",
                        "(Ljava/util/function/Predicate;I)Ljava/util/function/Predicate;", kind, false);
            }
            if ("java/util/function/ToDoubleFunction".equals(functionalInternal)
                    && (kind == KIND_HEALTH || kind == KIND_MAX_HEALTH)) {
                return new LambdaWrapSpec("wrapToDoubleFunction",
                        "(Ljava/util/function/ToDoubleFunction;I)Ljava/util/function/ToDoubleFunction;", kind, false);
            }
            return null;
        }

        if (captureArgs.length == 1
                && captureArgs[0].getSort() == Type.OBJECT
                && SuperNameCache.INSTANCE.isSameOrSubclass(captureArgs[0].getInternalName(), ENTITY_INTERNAL)) {
            if ("java/util/function/Supplier".equals(functionalInternal)) {
                return new LambdaWrapSpec("wrapBoundSupplier",
                        "(Ljava/lang/Object;Ljava/util/function/Supplier;I)Ljava/util/function/Supplier;", kind, true);
            }
            if ("java/util/function/DoubleSupplier".equals(functionalInternal)
                    && (kind == KIND_HEALTH || kind == KIND_MAX_HEALTH)) {
                return new LambdaWrapSpec("wrapBoundDoubleSupplier",
                        "(Ljava/lang/Object;Ljava/util/function/DoubleSupplier;I)Ljava/util/function/DoubleSupplier;", kind, true);
            }
            if ("java/util/function/BooleanSupplier".equals(functionalInternal)
                    && (kind == KIND_ALIVE || kind == KIND_DEAD_OR_DYING)) {
                return new LambdaWrapSpec("wrapBoundBooleanSupplier",
                        "(Ljava/lang/Object;Ljava/util/function/BooleanSupplier;I)Ljava/util/function/BooleanSupplier;", kind, true);
            }
        }
        return null;
    }

    private static int classifyLambdaTargetKind(String owner, String name, String desc) {
        Type ret;
        try {
            if (Type.getArgumentTypes(desc).length != 0) {
                return 0;
            }
            ret = Type.getReturnType(desc);
        } catch (IllegalArgumentException ignored) {
            return 0;
        }
        boolean isLiving = SuperNameCache.INSTANCE.isSameOrSubclass(owner, LIVING_ENTITY_INTERNAL);
        boolean isEntity = isLiving || SuperNameCache.INSTANCE.isSameOrSubclass(owner, ENTITY_INTERNAL);
        if (!isEntity) {
            return 0;
        }
        int sort = ret.getSort();
        if (sort == Type.BOOLEAN) {
            if (nameLooksLikeIsDeadOrDying(name)) {
                return KIND_DEAD_OR_DYING;
            }
            if (nameLooksLikeIsAlive(name)) {
                return KIND_ALIVE;
            }
            return 0;
        }
        if (!isLiving) {
            return 0;
        }
        if (sort == Type.FLOAT || sort == Type.DOUBLE) {
            if (nameLooksLikeMaxHealth(name)) {
                return KIND_MAX_HEALTH;
            }
            if (nameLooksLikeHealth(name)) {
                return KIND_HEALTH;
            }
        }
        return 0;
    }

    private static int classifyStaticLambdaTargetKind(String owner, String name, String desc) {
        if (SporeClassFilter.isOwnInternalName(owner)
                || isJdkInternalName(owner)
                || isExcludedStaticOwner(owner)) {
            return 0;
        }
        Type[] args;
        Type ret;
        try {
            args = Type.getArgumentTypes(desc);
            ret = Type.getReturnType(desc);
        } catch (IllegalArgumentException ignored) {
            return 0;
        }
        if (args.length != 1 || args[0].getSort() != Type.OBJECT) {
            return 0;
        }
        String argInternal = args[0].getInternalName();
        boolean isLiving = SuperNameCache.INSTANCE.isSameOrSubclass(argInternal, LIVING_ENTITY_INTERNAL);
        boolean isEntity = isLiving || SuperNameCache.INSTANCE.isSameOrSubclass(argInternal, ENTITY_INTERNAL);
        boolean isObjectWrapper = "java/lang/Object".equals(argInternal)
                && (EXACT_STATIC_WRAPPER_NAMES.contains(name) || owner.startsWith("net/apphhzp/eraser_re_service/"));
        if (!isEntity && !isObjectWrapper) {
            return 0;
        }
        int sort = ret.getSort();
        if (sort == Type.BOOLEAN) {
            if (nameLooksLikeIsDeadOrDying(name)) {
                return KIND_DEAD_OR_DYING;
            }
            if (nameLooksLikeIsAlive(name)) {
                return KIND_ALIVE;
            }
            return 0;
        }
        if (sort == Type.FLOAT || sort == Type.DOUBLE) {
            if (nameLooksLikeMaxHealth(name)) {
                return KIND_MAX_HEALTH;
            }
            if (nameLooksLikeHealth(name)) {
                return KIND_HEALTH;
            }
        }
        return 0;
    }

    public record LambdaWrapSpec(String adapterMethodName,
                                 String adapterMethodDesc,
                                 int kind,
                                 boolean boundEntityCapture) {
    }

    /**
     * Strict call-site check (used by {@code SporeLifeCycleCallSitePlugin}): only approves if the
     * return type is statically confirmed to be processed/wrapped by {@code EntityHeealuthManager}
     * rather than falling through to returning the initial value unchanged.
     */
    public static boolean isStrictlyWrappableReturnType(Type returnType,
                                                        String callerInternalName,
                                                        ClassLoader fallbackLoader) {
        return isWrappableReturnType(returnType, callerInternalName, null, fallbackLoader, true);
    }

    /**
     * Callee-side bytecode check (used on {@code LivingEntity} subclasses and discovered lifecycle
     * helpers): permits everything in strict mode plus runtime-polymorphic containers
     * ({@code Object}, {@code Number}, {@code Optional} and their arrays) while rejecting concrete
     * non-health classes, sealed/blacklisted/non-health interfaces, and self-returning methods.
     */
    public static boolean isCalleeWrappableReturnType(Type returnType,
                                                      String ownerInternalName,
                                                      ClassLoader fallbackLoader) {
        return isWrappableReturnType(returnType, ownerInternalName, ownerInternalName, fallbackLoader, false);
    }

    /**
     * Reflection-based callee-side check (used by {@code LivingEntityHealthLifecycleWrapperUtil}
     * when live {@link Class} objects are already available, including dynamically defined types).
     */
    public static boolean isRuntimeCalleeWrappableReturnType(Class<?> returnType, Class<?> declaringOwner) {
        return isRuntimeCalleeWrappableReturnType(returnType, declaringOwner, declaringOwner);
    }

    public static boolean isRuntimeCalleeWrappableReturnType(Class<?> returnType,
                                                             Class<?> declaringOwner,
                                                             Class<?> accessOwner) {
        if (returnType == null || returnType.isPrimitive()) {
            return false;
        }
        if (returnType.isArray()) {
            Class<?> elem = returnType;
            while (elem.isArray()) {
                elem = elem.getComponentType();
            }
            if (elem == float.class || elem == double.class) {
                return true;
            }
            if (elem.isPrimitive()) {
                return false;
            }
            return isRuntimeCalleeWrappableReturnType(elem, declaringOwner, accessOwner);
        }
        if (declaringOwner != null && returnType == declaringOwner) {
            return false;
        }
        String internalName = returnType.getName().replace('.', '/');
        if (EXACT_VALUE_TYPES.contains(internalName) || RUNTIME_POLYMORPHIC_TYPES.contains(internalName)) {
            return true;
        }
        if (NON_WRAPPABLE_CONCRETE_TYPES.contains(internalName) || isExcludedFrameworkType(internalName)) {
            return false;
        }
        if (!isRuntimeProxyableHealthInterface(returnType)) {
            return false;
        }
        if (!Modifier.isPublic(returnType.getModifiers())) {
            String accessInternal = accessOwner == null ? null : accessOwner.getName().replace('.', '/');
            if (!samePackage(accessInternal, internalName)) {
                return false;
            }
        }
        return true;
    }

    /**
     * Runtime single-source-of-truth check used by {@code EntityHeealuthManager} to decide
     * whether a live interface {@link Class} may safely be wrapped with a health {@code Proxy}.
     */
    public static boolean isRuntimeProxyableHealthInterface(Class<?> iface) {
        if (iface == null || !iface.isInterface() || iface.isAnnotation() || iface.isSealed()) {
            return false;
        }
        String internalName = iface.getName().replace('.', '/');
        if (KNOWN_WRAPPABLE_INTERFACES.contains(internalName)) {
            return true;
        }
        if (isDirectlyBlacklistedInterface(internalName) || isExcludedFrameworkType(internalName)) {
            return false;
        }
        if (hasBlacklistedRuntimeSuperInterface(iface)) {
            return false;
        }
        return hasHealthCapableRuntimeMethod(iface);
    }

    public static boolean isNonWrappableConcreteRuntimeClass(Class<?> clazz) {
        if (clazz == null || clazz.isInterface()) {
            return false;
        }
        if (clazz.isEnum() || clazz.isPrimitive()) {
            return true;
        }
        String internalName = clazz.getName().replace('.', '/');
        return NON_WRAPPABLE_CONCRETE_TYPES.contains(internalName)
                || isExcludedFrameworkType(internalName)
                || internalName.startsWith("java/lang/");
    }

    public static boolean isDirectlyBlacklistedInterface(String internalName) {
        return internalName == null
                || DIRECT_BLACKLISTED_INTERFACES.contains(internalName)
                || HIERARCHY_BLACKLISTED_INTERFACES.contains(internalName);
    }

    public static boolean isHierarchyBlacklistedInterface(String internalName) {
        return internalName != null && HIERARCHY_BLACKLISTED_INTERFACES.contains(internalName);
    }

    public static boolean nameLooksLikeHealth(String name) {
        if (name == null) {
            return false;
        }
        if ("haveDiexv".equals(name)) {
            return true;
        }
        String normalized = name.toLowerCase(Locale.ROOT);
        return (normalized.contains("heal") && !normalized.contains("max"))
                || "m_21223_".equals(name)
                || "gethp".equals(normalized)
                || "getcurrenthp".equals(normalized)
                || normalized.endsWith("entityhp")
                || normalized.endsWith("mobhp")
                || normalized.endsWith("bosshp");
    }

    public static boolean nameLooksLikeMaxHealth(String name) {
        if (name == null) {
            return false;
        }
        if ("haveBigDiexv".equals(name)) {
            return true;
        }
        String normalized = name.toLowerCase(Locale.ROOT);
        return (normalized.contains("max") && normalized.contains("heal"))
                || "m_21233_".equals(name)
                || "getmaxhp".equals(normalized)
                || normalized.endsWith("maxhp");
    }

    public static boolean nameLooksLikeIsDeadOrDying(String name) {
        if (name == null) {
            return false;
        }
        String normalized = name.toLowerCase(Locale.ROOT);
        return normalized.contains("dead")
                || normalized.contains("die") && !normalized.contains("hasdiexvdream")
                || normalized.contains("death")
                || normalized.contains("dying")
                || normalized.contains("away")
                || normalized.contains("died")
                || (normalized.contains("kill") && !normalized.contains("skill"))
                || normalized.contains("weak")
                || normalized.contains("oshimai") || normalized.contains("jisatsu")
                || (normalized.contains("end")
                && !normalized.contains("render")
                && !normalized.contains("legend"))
                || "m_21224_".equals(name);
    }

    public static boolean nameLooksLikeIsAlive(String name) {
        if (name == null) {
            return false;
        }
        String normalized = name.toLowerCase(Locale.ROOT);
        return normalized.contains("alive")
                || normalized.contains("living")
                || "m_6084_".equals(name);
    }

    private static boolean isWrappableReturnType(Type returnType,
                                                 String callerInternalName,
                                                 String ownerInternalName,
                                                 ClassLoader fallbackLoader,
                                                 boolean strictCallSite) {
        if (returnType == null) {
            return false;
        }
        int sort = returnType.getSort();
        if (sort == Type.ARRAY) {
            Type elem = returnType.getElementType();
            int elemSort = elem.getSort();
            if (elemSort == Type.FLOAT || elemSort == Type.DOUBLE) {
                return true;
            }
            if (elemSort != Type.OBJECT) {
                return false;
            }
            return isWrappableObjectInternalName(
                    elem.getInternalName(), callerInternalName, ownerInternalName, fallbackLoader, strictCallSite
            );
        }
        if (sort == Type.OBJECT) {
            return isWrappableObjectInternalName(
                    returnType.getInternalName(), callerInternalName, ownerInternalName, fallbackLoader, strictCallSite
            );
        }
        return false;
    }

    private static boolean isWrappableObjectInternalName(String internalName,
                                                         String callerInternalName,
                                                         String ownerInternalName,
                                                         ClassLoader fallbackLoader,
                                                         boolean strictCallSite) {
        if (internalName == null || internalName.isEmpty()) {
            return false;
        }
        if (ownerInternalName != null && ownerInternalName.equals(internalName)) {
            return false;
        }
        if (EXACT_VALUE_TYPES.contains(internalName)) {
            return true;
        }
        if (RUNTIME_POLYMORPHIC_TYPES.contains(internalName)) {
            return !strictCallSite;
        }
        if (KNOWN_WRAPPABLE_INTERFACES.contains(internalName)) {
            return true;
        }
        if (NON_WRAPPABLE_CONCRETE_TYPES.contains(internalName)
                || isDirectlyBlacklistedInterface(internalName)
                || isExcludedFrameworkType(internalName)) {
            return false;
        }

        InterfaceInspectResult info = inspectInterfaceHierarchy(internalName, fallbackLoader);
        if (!info.proxyableInterface()) {
            return false;
        }
        if (!info.isPublic() && !samePackage(callerInternalName, internalName)) {
            return false;
        }
        return true;
    }

    private static boolean isExcludedFrameworkType(String internalName) {
        return SporeClassFilter.isStrictMinecraftPackage(internalName)
                || SporeClassFilter.isStrictForgePackage(internalName)
                || internalName.startsWith("com/mojang/")
                || internalName.startsWith("org/lwjgl/")
                || internalName.startsWith("org/joml/")
                || internalName.startsWith("java/lang/constant/")
                || internalName.startsWith("java/lang/reflect/")
                || internalName.startsWith("java/lang/invoke/")
                || internalName.startsWith("java/lang/annotation/")
                || internalName.startsWith("java/nio/")
                || internalName.startsWith("java/io/")
                || internalName.startsWith("java/net/")
                || internalName.startsWith("java/time/")
                || internalName.startsWith("java/security/")
                || internalName.startsWith("java/sql/")
                || internalName.startsWith("javax/")
                || internalName.startsWith("jdk/")
                || internalName.startsWith("sun/")
                || internalName.startsWith("com/sun/");
    }

    private static boolean samePackage(String firstInternalName, String secondInternalName) {
        if (firstInternalName == null || secondInternalName == null) {
            return false;
        }
        int firstSlash = firstInternalName.lastIndexOf('/');
        int secondSlash = secondInternalName.lastIndexOf('/');
        if (firstSlash != secondSlash) {
            return false;
        }
        if (firstSlash < 0) {
            return true;
        }
        return firstInternalName.regionMatches(0, secondInternalName, 0, firstSlash);
    }

    private static InterfaceInspectResult inspectInterfaceHierarchy(String internalName, ClassLoader fallbackLoader) {
        InterfaceInspectResult cached = INTERFACE_INSPECT_CACHE.get(internalName);
        if (cached != null) {
            return cached;
        }
        InterfaceInspectResult direct = readSingleInterface(internalName, fallbackLoader);
        if (!direct.isInterface() || direct.rejected()) {
            if (direct != UNREADABLE) {
                INTERFACE_INSPECT_CACHE.put(internalName, direct);
            }
            return direct;
        }

        boolean hasHealthMethod = direct.hasDirectHealthMethod();
        boolean blacklistedHierarchy = false;
        ArrayDeque<String> queue = new ArrayDeque<>(direct.superInterfaces());
        Set<String> visited = new HashSet<>();
        visited.add(internalName);
        while (!queue.isEmpty()) {
            String superIface = queue.removeFirst();
            if (superIface == null || !visited.add(superIface)) {
                continue;
            }
            if (HIERARCHY_BLACKLISTED_INTERFACES.contains(superIface) || isExcludedFrameworkType(superIface)) {
                blacklistedHierarchy = true;
                break;
            }
            if (KNOWN_WRAPPABLE_INTERFACES.contains(superIface)) {
                hasHealthMethod = true;
                continue;
            }
            InterfaceInspectResult superInfo = readSingleInterface(superIface, fallbackLoader);
            if (!superInfo.isInterface()) {
                continue;
            }
            if (superInfo.hasDirectHealthMethod()) {
                hasHealthMethod = true;
            }
            for (String next : superInfo.superInterfaces()) {
                if (next != null && !visited.contains(next)) {
                    queue.addLast(next);
                }
            }
        }

        InterfaceInspectResult resolved = new InterfaceInspectResult(
                true,
                direct.isPublic(),
                blacklistedHierarchy,
                !blacklistedHierarchy && hasHealthMethod,
                direct.superInterfaces()
        );
        INTERFACE_INSPECT_CACHE.put(internalName, resolved);
        return resolved;
    }

    private static InterfaceInspectResult readSingleInterface(String internalName, ClassLoader fallbackLoader) {
        return readSingleInterface(internalName, fallbackLoader, 0);
    }

    private static InterfaceInspectResult readSingleInterface(String internalName,
                                                              ClassLoader fallbackLoader,
                                                              int depth) {
        try (InputStream stream = openClassResource(internalName + ".class", fallbackLoader)) {
            if (stream == null) {
                return UNREADABLE;
            }
            ClassReader reader = new ClassReader(stream);
            ClassNode node = new ClassNode();
            reader.accept(node, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
            boolean isInterface = (node.access & Opcodes.ACC_INTERFACE) != 0
                    && (node.access & Opcodes.ACC_ANNOTATION) == 0;
            boolean isPublic = (node.access & Opcodes.ACC_PUBLIC) != 0;
            boolean isSealed = node.permittedSubclasses != null && !node.permittedSubclasses.isEmpty();
            boolean hasHealthMethod = false;
            if (isInterface && !isSealed && node.methods != null) {
                for (MethodNode method : node.methods) {
                    if (method == null || method.desc == null) {
                        continue;
                    }
                    if ((method.access & (Opcodes.ACC_STATIC | Opcodes.ACC_PRIVATE | Opcodes.ACC_SYNTHETIC | Opcodes.ACC_BRIDGE)) != 0) {
                        continue;
                    }
                    if (isPotentiallyHealthProducingMethod(internalName, method.name, method.desc, fallbackLoader, depth)) {
                        hasHealthMethod = true;
                        break;
                    }
                }
            }
            List<String> supers = node.interfaces == null || node.interfaces.isEmpty()
                    ? List.of()
                    : List.copyOf(node.interfaces);
            return new InterfaceInspectResult(isInterface, isPublic, isSealed, hasHealthMethod, supers);
        } catch (Throwable ignored) {
            return UNREADABLE;
        }
    }

    private static boolean isPotentiallyHealthProducingMethod(String ownerInternalName,
                                                              String methodName,
                                                              String methodDesc,
                                                              ClassLoader fallbackLoader,
                                                              int depth) {
        Type ret;
        try {
            ret = Type.getReturnType(methodDesc);
        } catch (IllegalArgumentException ignored) {
            return false;
        }
        return isPotentiallyHealthProducingType(ownerInternalName, methodName, ret, fallbackLoader, depth);
    }

    private static boolean isPotentiallyHealthProducingType(String ownerInternalName,
                                                            String methodName,
                                                            Type ret,
                                                            ClassLoader fallbackLoader,
                                                            int depth) {
        int sort = ret.getSort();
        if (sort == Type.FLOAT || sort == Type.DOUBLE) {
            return true;
        }
        if (sort == Type.ARRAY) {
            Type elem = ret.getElementType();
            int elemSort = elem.getSort();
            if (elemSort == Type.FLOAT || elemSort == Type.DOUBLE) {
                return true;
            }
            if (elemSort != Type.OBJECT) {
                return false;
            }
            return isPotentiallyHealthProducingObjectName(ownerInternalName, methodName, elem.getInternalName(), fallbackLoader, depth);
        }
        if (sort == Type.OBJECT) {
            return isPotentiallyHealthProducingObjectName(ownerInternalName, methodName, ret.getInternalName(), fallbackLoader, depth);
        }
        return false;
    }

    private static boolean isPotentiallyHealthProducingObjectName(String ownerInternalName,
                                                                  String methodName,
                                                                  String internalName,
                                                                  ClassLoader fallbackLoader,
                                                                  int depth) {
        if (internalName == null || internalName.isEmpty()) {
            return false;
        }
        if (EXACT_VALUE_TYPES.contains(internalName) || KNOWN_WRAPPABLE_INTERFACES.contains(internalName)) {
            return true;
        }
        if (RUNTIME_POLYMORPHIC_TYPES.contains(internalName)) {
            return !isJdkInternalName(ownerInternalName) && isHealthOrValueGetterName(methodName);
        }
        if (NON_WRAPPABLE_CONCRETE_TYPES.contains(internalName)
                || isDirectlyBlacklistedInterface(internalName)
                || isExcludedFrameworkType(internalName)
                || depth >= 2) {
            return false;
        }
        InterfaceInspectResult nested = readSingleInterface(internalName, fallbackLoader, depth + 1);
        return nested.isInterface() && !nested.rejected() && nested.hasDirectHealthMethod();
    }

    private static boolean isPotentiallyHealthProducingRuntimeType(String ownerInternalName,
                                                                   String methodName,
                                                                   Class<?> returnType,
                                                                   int depth) {
        if (returnType == null) {
            return false;
        }
        if (returnType == float.class || returnType == double.class) {
            return true;
        }
        if (returnType.isPrimitive()) {
            return false;
        }
        if (returnType.isArray()) {
            Class<?> elem = returnType;
            while (elem.isArray()) {
                elem = elem.getComponentType();
            }
            return isPotentiallyHealthProducingRuntimeType(ownerInternalName, methodName, elem, depth);
        }
        String internalName = returnType.getName().replace('.', '/');
        if (EXACT_VALUE_TYPES.contains(internalName) || KNOWN_WRAPPABLE_INTERFACES.contains(internalName)) {
            return true;
        }
        if (RUNTIME_POLYMORPHIC_TYPES.contains(internalName)) {
            return !isJdkInternalName(ownerInternalName) && isHealthOrValueGetterName(methodName);
        }
        if (NON_WRAPPABLE_CONCRETE_TYPES.contains(internalName)
                || isDirectlyBlacklistedInterface(internalName)
                || isExcludedFrameworkType(internalName)
                || depth >= 2) {
            return false;
        }
        if (!returnType.isInterface() || returnType.isAnnotation() || returnType.isSealed()) {
            return false;
        }
        return !hasBlacklistedRuntimeSuperInterface(returnType) && hasHealthCapableRuntimeMethod(returnType, depth + 1);
    }

    private static boolean isJdkInternalName(String internalName) {
        return internalName != null && (internalName.startsWith("java/")
                || internalName.startsWith("javax/")
                || internalName.startsWith("jdk/")
                || internalName.startsWith("sun/")
                || internalName.startsWith("com/sun/"));
    }

    private static boolean isHealthOrValueGetterName(String methodName) {
        if (methodName == null || methodName.isEmpty()) {
            return false;
        }
        if (nameLooksLikeHealth(methodName)) {
            return true;
        }
        String lower = methodName.toLowerCase(Locale.ROOT);
        return lower.contains("hp")
                || "get".equals(lower)
                || lower.startsWith("getas")
                || "value".equals(lower)
                || "getvalue".equals(lower)
                || "apply".equals(lower)
                || "call".equals(lower)
                || "invoke".equals(lower)
                || "read".equals(lower)
                || "current".equals(lower)
                || "amount".equals(lower);
    }

    private static boolean hasBlacklistedRuntimeSuperInterface(Class<?> iface) {
        ArrayDeque<Class<?>> queue = new ArrayDeque<>();
        Set<Class<?>> visited = new HashSet<>();
        for (Class<?> parent : iface.getInterfaces()) {
            queue.addLast(parent);
        }
        while (!queue.isEmpty()) {
            Class<?> current = queue.removeFirst();
            if (current == null || !visited.add(current)) {
                continue;
            }
            String internalName = current.getName().replace('.', '/');
            if (HIERARCHY_BLACKLISTED_INTERFACES.contains(internalName) || isExcludedFrameworkType(internalName)) {
                return true;
            }
            for (Class<?> parent : current.getInterfaces()) {
                if (parent != null && !visited.contains(parent)) {
                    queue.addLast(parent);
                }
            }
        }
        return false;
    }

    private static boolean hasHealthCapableRuntimeMethod(Class<?> iface) {
        return hasHealthCapableRuntimeMethod(iface, 0);
    }

    private static boolean hasHealthCapableRuntimeMethod(Class<?> iface, int depth) {
        String ownerInternalName = iface.getName().replace('.', '/');
        try {
            Method[] methods = iface.getMethods();
            for (Method method : methods) {
                if (method.getDeclaringClass() == Object.class) {
                    continue;
                }
                int mod = method.getModifiers();
                if (Modifier.isStatic(mod) || Modifier.isPrivate(mod) || method.isBridge() || method.isSynthetic()) {
                    continue;
                }
                if (isPotentiallyHealthProducingRuntimeType(ownerInternalName, method.getName(), method.getReturnType(), depth)) {
                    return true;
                }
            }
            // Package-private interfaces or default methods may only appear in getDeclaredMethods.
            for (Method method : iface.getDeclaredMethods()) {
                int mod = method.getModifiers();
                if (Modifier.isStatic(mod) || Modifier.isPrivate(mod) || method.isBridge() || method.isSynthetic()) {
                    continue;
                }
                if (isPotentiallyHealthProducingRuntimeType(ownerInternalName, method.getName(), method.getReturnType(), depth)) {
                    return true;
                }
            }
        } catch (Throwable ignored) {
            return false;
        }
        return false;
    }

    private static InputStream openClassResource(String resourceName, ClassLoader fallbackLoader) {
        if (fallbackLoader != null) {
            InputStream stream = fallbackLoader.getResourceAsStream(resourceName);
            if (stream != null) {
                return stream;
            }
        }
        ClassLoader contextLoader = Thread.currentThread().getContextClassLoader();
        if (contextLoader != null && contextLoader != fallbackLoader) {
            InputStream stream = contextLoader.getResourceAsStream(resourceName);
            if (stream != null) {
                return stream;
            }
        }
        ClassLoader definingLoader = LifeCycleCallSiteHookResolver.class.getClassLoader();
        if (definingLoader != null && definingLoader != fallbackLoader && definingLoader != contextLoader) {
            InputStream stream = definingLoader.getResourceAsStream(resourceName);
            if (stream != null) {
                return stream;
            }
        }
        return ClassLoader.getSystemResourceAsStream(resourceName);
    }

    public record InterfaceInspectResult(boolean isInterface,
                                         boolean isPublic,
                                         boolean rejected,
                                         boolean hasDirectHealthMethod,
                                         List<String> superInterfaces) {
        boolean proxyableInterface() {
            return isInterface && !rejected && hasDirectHealthMethod;
        }
    }
}
