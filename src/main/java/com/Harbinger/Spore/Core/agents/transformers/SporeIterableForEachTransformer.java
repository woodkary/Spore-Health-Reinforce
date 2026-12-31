package com.Harbinger.Spore.Core.agents.transformers;

import com.Harbinger.Spore.Core.agents.IJVNTIPointer;
import com.Harbinger.Spore.Core.agents.JVMTIPointerUtil;
import com.Harbinger.Spore.Core.asmHooks.SporeIterableForEachHook;
import com.Harbinger.Spore.Core.utils.ClassUtil;
import com.Harbinger.Spore.Core.utils.LogUtil;
import com.Harbinger.Spore.Core.utils.SporeClassFilter;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

import java.io.InputStream;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Pure-JDK / pure-ASM {@link SelfTransformer} installed on native {@code java.dll} IAT
 * {@code JVM_DefineClassWithSource} and {@code JVM_LookupDefineClass} hooks.
 *
 * <p>Rewrites {@code INVOKEINTERFACE}/{@code INVOKEVIRTUAL} call sites of
 * {@code Iterable.forEach(Consumer)} (and statically proven {@code Iterable} subtypes) into
 * {@code INVOKESTATIC SporeIterableForEachHook.forEach(Iterable, Consumer)} without ever loading
 * Minecraft classes or recomputing frames.
 */
public final class SporeIterableForEachTransformer implements SelfTransformer {
    public static final String HOOK_OWNER = "com/Harbinger/Spore/Core/asmHooks/SporeIterableForEachHook";
    public static final String HOOK_PACKAGE = "com.Harbinger.Spore.Core.asmHooks";
    public static final String HOOK_RESOURCE = HOOK_OWNER + ".class";
    public static final String HOOK_METHOD = "forEach";
    public static final String HOOK_DESC = "(Ljava/lang/Iterable;Ljava/util/function/Consumer;)V";
    public static final String TARGET_METHOD = "forEach";
    public static final String TARGET_DESC = "(Ljava/util/function/Consumer;)V";
    private static final String ITERABLE_INTERNAL = "java/lang/Iterable";
    private static final String MODULE_CLASS_LOADER_NAME = "cpw.mods.cl.ModuleClassLoader";
    private static final int MAX_ITERABLE_CACHE_PER_LOADER = 4096;
    private static final int MAX_HIERARCHY_DEPTH = 24;

    private static final Set<String> KNOWN_ITERABLE_OWNERS = Set.of(
            "java/lang/Iterable",
            "java/util/Collection",
            "java/util/List",
            "java/util/Set",
            "java/util/SortedSet",
            "java/util/NavigableSet",
            "java/util/Queue",
            "java/util/Deque",
            "java/util/AbstractCollection",
            "java/util/AbstractList",
            "java/util/AbstractSequentialList",
            "java/util/AbstractSet",
            "java/util/AbstractQueue",
            "java/util/ArrayList",
            "java/util/LinkedList",
            "java/util/Vector",
            "java/util/Stack",
            "java/util/HashSet",
            "java/util/LinkedHashSet",
            "java/util/TreeSet",
            "java/util/EnumSet",
            "java/util/ArrayDeque",
            "java/util/PriorityQueue",
            "java/util/concurrent/CopyOnWriteArrayList",
            "java/util/concurrent/CopyOnWriteArraySet",
            "java/util/concurrent/ConcurrentLinkedQueue",
            "java/util/concurrent/ConcurrentLinkedDeque",
            "java/util/concurrent/LinkedBlockingQueue",
            "java/util/concurrent/ArrayBlockingQueue",
            "java/util/concurrent/ConcurrentSkipListSet",
            "java/util/concurrent/ConcurrentHashMap$KeySetView",
            "com/google/common/collect/ImmutableCollection",
            "com/google/common/collect/ImmutableList",
            "com/google/common/collect/ImmutableSet",
            "it/unimi/dsi/fastutil/objects/ObjectIterable",
            "it/unimi/dsi/fastutil/objects/ObjectCollection",
            "it/unimi/dsi/fastutil/objects/ObjectList",
            "it/unimi/dsi/fastutil/objects/ObjectSet",
            "it/unimi/dsi/fastutil/objects/ObjectArrayList",
            "it/unimi/dsi/fastutil/objects/ObjectOpenHashSet",
            "it/unimi/dsi/fastutil/objects/ReferenceOpenHashSet",
            "it/unimi/dsi/fastutil/ints/IntIterable",
            "it/unimi/dsi/fastutil/longs/LongIterable",
            "net/minecraft/util/ClassInstanceMultiMap",
            "net/minecraft/core/NonNullList"
    );

    private static final Set<String> KNOWN_NON_ITERABLE_OWNERS = Set.of(
            "java/lang/Object",
            "java/util/Map",
            "java/util/HashMap",
            "java/util/LinkedHashMap",
            "java/util/TreeMap",
            "java/util/concurrent/ConcurrentHashMap",
            "java/util/stream/Stream",
            "java/util/stream/BaseStream",
            "java/util/stream/IntStream",
            "java/util/stream/LongStream",
            "java/util/stream/DoubleStream",
            "java/util/Spliterator",
            "java/util/Optional",
            "net/minecraft/world/level/entity/EntityTickList"
    );

    private static final String[] SKIPPED_PREFIXES = {
            "java/", "javax/", "jdk/", "sun/", "com/sun/", "com/ibm/",
            "org/objectweb/asm/", "org/spongepowered/", "cpw/mods/",
            "org/apache/", "org/slf4j/", "com/google/", "io/netty/",
            "it/unimi/", "org/lwjgl/", "org/joml/", "org/jetbrains/",
            "org/openjdk/", "org/antlr/", "com/electronwill/",
            "joptsimple/", "net/minecrell/", "net/jodah/",
            "com/llamalad7/mixinextras/",
            // Forge bootstrap / service-layer modules that do not read the game/spore module.
            "net/minecraftforge/fml/",
            "net/minecraftforge/forgespi/",
            "net/minecraftforge/eventbus/",
            "net/minecraftforge/accesstransformer/",
            "net/minecraftforge/coremod/",
            "net/minecraftforge/jarjar/",
            "net/minecraftforge/logging/",
            "net/minecraftforge/srgutils/",
            "net/minecraftforge/versions/",
            "net/minecraftforge/unsafe/"
    };

    public static final SporeIterableForEachTransformer INSTANCE = new SporeIterableForEachTransformer();

    private static volatile boolean installedInCurrentLoader;
    private static volatile Class<?> cachedLauncherClass;
    private static volatile boolean launcherReflectionUnavailable;

    private final Map<ClassLoader, Boolean> hookResourceCache =
            Collections.synchronizedMap(new WeakHashMap<>());
    private final Map<ClassLoader, Boolean> moduleLoaderCache =
            Collections.synchronizedMap(new WeakHashMap<>());
    private final Map<ClassLoader, ConcurrentHashMap<String, Boolean>> packageReadabilityCache =
            Collections.synchronizedMap(new WeakHashMap<>());
    private final Map<ClassLoader, ConcurrentHashMap<String, Boolean>> iterableOwnerCache =
            Collections.synchronizedMap(new WeakHashMap<>());

    public SporeIterableForEachTransformer() {
    }

    /**
     * Idempotently attaches this ClassLoader's {@link SporeIterableForEachHook} to the
     * process-wide shared filter holder and ensures {@link #INSTANCE} is registered on the
     * native DefineClass IAT hook ({@code JVM_DefineClassWithSource} / {@code JVM_LookupDefineClass}).
     */
    public static boolean ensureInstalled() {
        try {
            SporeIterableForEachHook.attachFilterHolder(
                    JVMTIPointerUtil.getOrCreateSharedIterableFilterHolder());
        } catch (Throwable failure) {
            LogUtil.errorf("Failed to attach shared iterable filter holder: %s", failure.getMessage());
        }
        if (installedInCurrentLoader) {
            return true;
        }
        synchronized (SporeIterableForEachTransformer.class) {
            if (installedInCurrentLoader) {
                return true;
            }
            try {
                IJVNTIPointer pointer = JVMTIPointerUtil.newInstance();
                if (pointer == null || !pointer.hasExactClassReferences()) {
                    return false;
                }
                boolean ok = pointer.addDefineClassTransformer(
                        SporeIterableForEachTransformer.class,
                        INSTANCE,
                        TARGET_METHOD
                );
                if (ok) {
                    installedInCurrentLoader = true;
                }
                return ok;
            } catch (Throwable failure) {
                LogUtil.errorf("Failed to install SporeIterableForEachTransformer: %s", failure.getMessage());
                return false;
            }
        }
    }

    @Override
    public byte[] transformClassByte(ClassLoader loader, String className, byte[] classfileBuffer) {
        if (loader == null || classfileBuffer == null || classfileBuffer.length < 16) {
            return null;
        }
        if (className != null && !className.isEmpty()) {
            String normalized = className.indexOf('.') >= 0 ? className.replace('.', '/') : className;
            if (shouldSkipInternalName(normalized)) {
                return null;
            }
        }
        try {
            ClassReader reader = new ClassReader(classfileBuffer);
            String internalName = reader.getClassName();
            if (internalName == null || internalName.isEmpty() || shouldSkipInternalName(internalName)) {
                return null;
            }
            if (!canLinkHook(loader, internalName)) {
                return null;
            }

            String currentSuper = reader.getSuperName();
            String[] currentInterfaces = reader.getInterfaces();
            ScanVisitor scanner = new ScanVisitor(loader, internalName, currentSuper, currentInterfaces);
            reader.accept(scanner, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
            if (!scanner.matched) {
                return null;
            }

            // Stack shape, local slots, and StackMapTable types are unchanged when replacing
            // INVOKEINTERFACE/INVOKEVIRTUAL <Iterable>.forEach(Consumer)V with
            // INVOKESTATIC SporeIterableForEachHook.forEach(Iterable, Consumer)V.
            // Using ClassWriter(reader, 0) avoids COMPUTE_FRAMES and guarantees zero class loading.
            ClassWriter writer = new ClassWriter(reader, 0);
            RewriteVisitor rewriter = new RewriteVisitor(writer, loader, internalName, currentSuper, currentInterfaces);
            reader.accept(rewriter, 0);
            return rewriter.modified ? writer.toByteArray() : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    static boolean shouldSkipInternalName(String internalName) {
        if (internalName == null || internalName.isEmpty()) {
            return true;
        }
        if (SporeClassFilter.isOwnInternalName(internalName)) {
            return true;
        }
        if (internalName.contains("$$Lambda") || internalName.equals("module-info") || internalName.endsWith("/package-info")) {
            return true;
        }
        for (String prefix : SKIPPED_PREFIXES) {
            if (internalName.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    boolean canLinkHook(ClassLoader loader, String internalName) {
        if (loader == null) {
            return false;
        }
        if (isModuleClassLoader(loader)) {
            return canModuleClassLoaderReadHook(loader, internalName);
        }
        return hasHookResource(loader);
    }

    private boolean hasHookResource(ClassLoader loader) {
        if (loader == null) {
            return false;
        }
        Boolean cached = hookResourceCache.get(loader);
        if (cached != null) {
            return cached;
        }
        boolean visible = false;
        try {
            visible = loader.getResource(HOOK_RESOURCE) != null;
        } catch (Throwable ignored) {
        }
        // Only cache true permanently; a ModuleClassLoader may attach game modules slightly later.
        if (visible || !isModuleClassLoader(loader)) {
            hookResourceCache.put(loader, visible);
        }
        return visible;
    }

    private boolean isModuleClassLoader(ClassLoader loader) {
        if (loader == null) {
            return false;
        }
        Boolean cached = moduleLoaderCache.get(loader);
        if (cached != null) {
            return cached;
        }
        boolean result = false;
        for (Class<?> cur = loader.getClass(); cur != null && cur != Object.class; cur = cur.getSuperclass()) {
            if (MODULE_CLASS_LOADER_NAME.equals(cur.getName())) {
                result = true;
                break;
            }
        }
        moduleLoaderCache.put(loader, result);
        return result;
    }

    private boolean canModuleClassLoaderReadHook(ClassLoader loader, String internalName) {
        int slash = internalName.lastIndexOf('/');
        String pkg = slash > 0 ? internalName.substring(0, slash).replace('/', '.') : "";
        ConcurrentHashMap<String, Boolean> perPkg = packageReadabilityCache.computeIfAbsent(
                loader, k -> new ConcurrentHashMap<>());
        Boolean cached = perPkg.get(pkg);
        if (cached != null) {
            return cached;
        }

        List<ModuleLayer> layers = collectKnownModuleLayers();
        if (layers.isEmpty()) {
            return false;
        }

        Module targetModule = null;
        ModuleLayer loaderLayer = null;
        for (ModuleLayer layer : layers) {
            for (Module module : layer.modules()) {
                if (module.getClassLoader() == loader) {
                    loaderLayer = layer;
                    if (!pkg.isEmpty() && module.getPackages().contains(pkg)) {
                        targetModule = module;
                        break;
                    }
                }
            }
            if (targetModule != null) {
                break;
            }
        }

        if (targetModule != null) {
            Module sporeModule = findSporeHookModule(targetModule.getLayer());
            boolean readable = sporeModule != null
                    && targetModule.canRead(sporeModule)
                    && sporeModule.isExported(HOOK_PACKAGE, targetModule)
                    && hasHookResource(sporeModule.getClassLoader());
            if (readable || sporeModule != null) {
                if (perPkg.size() < 2048) {
                    perPkg.put(pkg, readable);
                }
            }
            return readable;
        }

        if (loaderLayer != null) {
            // Dynamically defined class in loader's unnamed module: unnamed modules can read
            // every unconditionally exported package of modules in this layer or parent layers.
            Module sporeModule = findSporeHookModule(loaderLayer);
            return sporeModule != null
                    && sporeModule.isExported(HOOK_PACKAGE)
                    && hasHookResource(sporeModule.getClassLoader());
        }

        // Layer for this ModuleClassLoader has not finished registration yet; fail closed without caching.
        return false;
    }

    private static Module findSporeHookModule(ModuleLayer startLayer) {
        if (startLayer == null) {
            return null;
        }
        ArrayDeque<ModuleLayer> queue = new ArrayDeque<>();
        Set<ModuleLayer> visited = new HashSet<>();
        queue.add(startLayer);
        while (!queue.isEmpty()) {
            ModuleLayer layer = queue.removeFirst();
            if (!visited.add(layer)) {
                continue;
            }
            for (Module module : layer.modules()) {
                if (module.getPackages().contains(HOOK_PACKAGE)) {
                    return module;
                }
            }
            for (ModuleLayer parent : layer.parents()) {
                if (parent != null) {
                    queue.addLast(parent);
                }
            }
        }
        return null;
    }

    private static List<ModuleLayer> collectKnownModuleLayers() {
        List<ModuleLayer> layers = new ArrayList<>();
        if (!launcherReflectionUnavailable) {
            try {
                Class<?> launcherClass = cachedLauncherClass;
                if (launcherClass == null) {
                    launcherClass = Class.forName(
                            "cpw.mods.modlauncher.Launcher", false,
                            SporeIterableForEachTransformer.class.getClassLoader());
                    cachedLauncherClass = launcherClass;
                }
                Object launcher = launcherClass.getField("INSTANCE").get(null);
                if (launcher != null) {
                    boolean populatedViaPublicApi = false;
                    try {
                        Object optMgr = launcherClass.getMethod("findLayerManager").invoke(launcher);
                        if (optMgr instanceof java.util.Optional<?> optional && optional.isPresent()) {
                            Object mgr = optional.get();
                            Class<?> layerEnum = Class.forName(
                                    "cpw.mods.modlauncher.api.IModuleLayerManager$Layer", false,
                                    launcherClass.getClassLoader());
                            Object[] constants = layerEnum.getEnumConstants();
                            if (constants != null) {
                                java.lang.reflect.Method getLayer = mgr.getClass().getMethod("getLayer", layerEnum);
                                for (Object constant : constants) {
                                    Object optLayer = getLayer.invoke(mgr, constant);
                                    if (optLayer instanceof java.util.Optional<?> lo
                                            && lo.isPresent()
                                            && lo.get() instanceof ModuleLayer layer) {
                                        if (!layers.contains(layer)) {
                                            layers.add(layer);
                                        }
                                        populatedViaPublicApi = true;
                                    }
                                }
                            }
                        }
                    } catch (Throwable ignored) {
                    }
                    if (!populatedViaPublicApi) {
                        Object mlh = ClassUtil.getFieldValue(launcherClass, launcher, "moduleLayerHandler");
                        if (mlh != null) {
                            Object completed = ClassUtil.getFieldValue(mlh.getClass(), mlh, "completedLayers");
                            if (completed instanceof Map<?, ?> map) {
                                for (Object info : map.values()) {
                                    if (info == null) {
                                        continue;
                                    }
                                    Object layerObj = ClassUtil.getFieldValue(info.getClass(), info, "layer");
                                    if (layerObj instanceof ModuleLayer layer && !layers.contains(layer)) {
                                        layers.add(layer);
                                    }
                                }
                            }
                        }
                    }
                }
            } catch (ClassNotFoundException unavailable) {
                launcherReflectionUnavailable = true;
            } catch (Throwable ignored) {
            }
        }
        ModuleLayer ownLayer = SporeIterableForEachTransformer.class.getModule().getLayer();
        if (ownLayer != null && !layers.contains(ownLayer)) {
            layers.add(ownLayer);
        }
        ModuleLayer boot = ModuleLayer.boot();
        if (boot != null && !layers.contains(boot)) {
            layers.add(boot);
        }
        return layers;
    }

    boolean isIterableOwner(String owner,
                            ClassLoader loader,
                            String currentClass,
                            String currentSuper,
                            String[] currentInterfaces) {
        if (owner == null || owner.isEmpty() || owner.startsWith("[")) {
            return false;
        }
        if (KNOWN_ITERABLE_OWNERS.contains(owner)) {
            return true;
        }
        if (KNOWN_NON_ITERABLE_OWNERS.contains(owner)) {
            return false;
        }
        boolean isCurrent = owner.equals(currentClass);
        ConcurrentHashMap<String, Boolean> cache = iterableOwnerCache.computeIfAbsent(
                loader, k -> new ConcurrentHashMap<>());
        if (!isCurrent) {
            Boolean cached = cache.get(owner);
            if (cached != null) {
                return cached;
            }
        }

        boolean result = resolveInheritsIterablePureAsm(owner, loader, currentClass, currentSuper, currentInterfaces);
        if (!isCurrent && cache.size() < MAX_ITERABLE_CACHE_PER_LOADER) {
            cache.put(owner, result);
        }
        return result;
    }

    private static boolean resolveInheritsIterablePureAsm(String startOwner,
                                                          ClassLoader loader,
                                                          String currentClass,
                                                          String currentSuper,
                                                          String[] currentInterfaces) {
        ArrayDeque<String> queue = new ArrayDeque<>();
        Set<String> visited = new HashSet<>();
        queue.add(startOwner);
        int steps = 0;

        while (!queue.isEmpty() && steps < MAX_HIERARCHY_DEPTH * 4) {
            String cur = queue.removeFirst();
            if (cur == null || !visited.add(cur)) {
                continue;
            }
            if (ITERABLE_INTERNAL.equals(cur) || KNOWN_ITERABLE_OWNERS.contains(cur)) {
                return true;
            }
            if (KNOWN_NON_ITERABLE_OWNERS.contains(cur)) {
                continue;
            }
            steps++;

            String superName = null;
            String[] interfaces = null;
            if (cur.equals(currentClass)) {
                superName = currentSuper;
                interfaces = currentInterfaces;
            } else {
                String resource = cur + ".class";
                try (InputStream is = openClassResource(loader, resource)) {
                    if (is == null) {
                        continue;
                    }
                    ClassReader cr = new ClassReader(is);
                    superName = cr.getSuperName();
                    interfaces = cr.getInterfaces();
                } catch (Throwable ignored) {
                    continue;
                }
            }

            if (interfaces != null) {
                for (String itf : interfaces) {
                    if (ITERABLE_INTERNAL.equals(itf) || KNOWN_ITERABLE_OWNERS.contains(itf)) {
                        return true;
                    }
                    if (itf != null && !visited.contains(itf)) {
                        queue.addLast(itf);
                    }
                }
            }
            if (superName != null && !"java/lang/Object".equals(superName) && !visited.contains(superName)) {
                queue.addLast(superName);
            }
        }
        return false;
    }

    private static InputStream openClassResource(ClassLoader loader, String resource) {
        if (loader != null) {
            InputStream is = loader.getResourceAsStream(resource);
            if (is != null) {
                return is;
            }
        }
        return ClassLoader.getSystemResourceAsStream(resource);
    }

    private boolean isMatchingForEach(int opcode,
                                      String owner,
                                      String name,
                                      String descriptor,
                                      ClassLoader loader,
                                      String currentClass,
                                      String currentSuper,
                                      String[] currentInterfaces) {
        if (opcode != Opcodes.INVOKEINTERFACE && opcode != Opcodes.INVOKEVIRTUAL) {
            return false;
        }
        if (!TARGET_METHOD.equals(name) || !TARGET_DESC.equals(descriptor)) {
            return false;
        }
        return isIterableOwner(owner, loader, currentClass, currentSuper, currentInterfaces);
    }

    private final class ScanVisitor extends ClassVisitor {
        private final ClassLoader loader;
        private final String currentClass;
        private final String currentSuper;
        private final String[] currentInterfaces;
        boolean matched;

        private ScanVisitor(ClassLoader loader, String currentClass, String currentSuper, String[] currentInterfaces) {
            super(Opcodes.ASM9);
            this.loader = loader;
            this.currentClass = currentClass;
            this.currentSuper = currentSuper;
            this.currentInterfaces = currentInterfaces;
        }

        @Override
        public MethodVisitor visitMethod(int access, String name, String descriptor, String signature, String[] exceptions) {
            if (matched || (access & (Opcodes.ACC_ABSTRACT | Opcodes.ACC_NATIVE)) != 0) {
                return null;
            }
            return new MethodVisitor(Opcodes.ASM9) {
                @Override
                public void visitMethodInsn(int opcode, String owner, String mName, String mDesc, boolean isInterface) {
                    if (!matched && isMatchingForEach(opcode, owner, mName, mDesc,
                            loader, currentClass, currentSuper, currentInterfaces)) {
                        matched = true;
                    }
                }
            };
        }
    }

    private final class RewriteVisitor extends ClassVisitor {
        private final ClassLoader loader;
        private final String currentClass;
        private final String currentSuper;
        private final String[] currentInterfaces;
        boolean modified;

        private RewriteVisitor(ClassVisitor delegate,
                               ClassLoader loader,
                               String currentClass,
                               String currentSuper,
                               String[] currentInterfaces) {
            super(Opcodes.ASM9, delegate);
            this.loader = loader;
            this.currentClass = currentClass;
            this.currentSuper = currentSuper;
            this.currentInterfaces = currentInterfaces;
        }

        @Override
        public MethodVisitor visitMethod(int access, String name, String descriptor, String signature, String[] exceptions) {
            MethodVisitor mv = super.visitMethod(access, name, descriptor, signature, exceptions);
            if (mv == null || (access & (Opcodes.ACC_ABSTRACT | Opcodes.ACC_NATIVE)) != 0) {
                return mv;
            }
            return new MethodVisitor(Opcodes.ASM9, mv) {
                @Override
                public void visitMethodInsn(int opcode, String owner, String mName, String mDesc, boolean isInterface) {
                    if (isMatchingForEach(opcode, owner, mName, mDesc,
                            loader, currentClass, currentSuper, currentInterfaces)) {
                        modified = true;
                        super.visitMethodInsn(Opcodes.INVOKESTATIC, HOOK_OWNER, HOOK_METHOD, HOOK_DESC, false);
                    } else {
                        super.visitMethodInsn(opcode, owner, mName, mDesc, isInterface);
                    }
                }
            };
        }
    }
}
