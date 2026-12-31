package com.Harbinger.Spore.Core.utils.transformation;

import com.Harbinger.Spore.Core.utils.ClassUtil;
import com.Harbinger.Spore.Core.utils.LogUtil;
import com.Harbinger.Spore.Core.utils.SporeClassFilter;

import java.lang.module.Configuration;
import java.lang.module.ModuleReference;
import java.lang.module.ResolvedModule;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.nio.file.FileSystem;
import java.nio.file.Path;
import java.nio.file.spi.FileSystemProvider;
import java.util.Collection;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Detects and repairs stream-layer tampering on ModLauncher's {@code UnionFileSystem.provider}
 * (e.g., hidden {@code EntityEraserUFSP} wrappers) and {@link ResolvedModule}'s
 * {@link ModuleReference} (e.g., hidden {@code EntityEraserModuleRef} wrappers).
 *
 * <p>Zero Minecraft class linkage: safe to invoke in MC-BOOTSTRAP ({@code SporeEarlyTransformation})
 * and during {@code SporeTransformationBootStrap}.
 */
public final class SporeFileSystemIntegrityGuard {
    private static final String UNION_FS_CLASS = "cpw.mods.niofs.union.UnionFileSystem";
    private static final String UNION_FSP_CLASS = "cpw.mods.niofs.union.UnionFileSystemProvider";
    private static final String LAUNCHER_CLASS = "cpw.mods.modlauncher.Launcher";

    private SporeFileSystemIntegrityGuard() {
    }

    /**
     * Best-effort scan across installed {@code UnionFileSystemProvider} instances and
     * ModLauncher's {@code ModuleLayerHandler.completedLayers}. Never throws.
     *
     * @return total number of tampered providers/module-references restored
     */
    public static int scanAndRestoreAll() {
        int restored = 0;
        Set<Object> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        try {
            List<FileSystemProvider> providers = FileSystemProvider.installedProviders();
            if (providers != null) {
                for (FileSystemProvider provider : providers) {
                    if (provider == null) {
                        continue;
                    }
                    String name = provider.getClass().getName();
                    if (UNION_FSP_CLASS.equals(name) || isSubclassOfNamed(provider.getClass(), UNION_FSP_CLASS)) {
                        restored += scanUnionFileSystemProvider(provider, visited);
                    }
                }
            }
        } catch (Throwable ignored) {
        }

        try {
            restored += scanModLauncherLayers(visited);
        } catch (Throwable ignored) {
        }

        if (restored > 0) {
            LogUtil.logf("SporeFileSystemIntegrityGuard restored %d tampered UnionFS/ModuleReference entries", restored);
        }
        return restored;
    }

    private static int scanUnionFileSystemProvider(Object provider, Set<Object> visited) {
        int restored = 0;
        if (provider == null || !visited.add(provider)) {
            return 0;
        }
        Object fsMap = readFieldInHierarchy(provider, "fileSystems");
        if (fsMap instanceof Map<?, ?> map) {
            for (Object value : map.values()) {
                if (value != null && visited.add(value)) {
                    if (restoreUnionFileSystemProvider(value)) {
                        restored++;
                    }
                }
            }
        }
        return restored;
    }

    private static int scanModLauncherLayers(Set<Object> visited) {
        int restored = 0;
        Class<?> launcherClass;
        try {
            launcherClass = Class.forName(LAUNCHER_CLASS, false, SporeFileSystemIntegrityGuard.class.getClassLoader());
        } catch (Throwable ignored) {
            return 0;
        }
        Object launcher = readStaticField(launcherClass, "INSTANCE");
        if (launcher == null) {
            return 0;
        }
        Object layerHandler = readFieldInHierarchy(launcher, "moduleLayerHandler");
        if (layerHandler == null) {
            return 0;
        }
        Object completedLayers = readFieldInHierarchy(layerHandler, "completedLayers");
        if (!(completedLayers instanceof Map<?, ?> layersMap)) {
            return 0;
        }
        for (Object layerInfo : layersMap.values()) {
            if (layerInfo == null) {
                continue;
            }
            Configuration config = findConfiguration(layerInfo);
            if (config == null || !visited.add(config)) {
                continue;
            }
            Collection<ResolvedModule> modules = config.modules();
            if (modules == null) {
                continue;
            }
            for (ResolvedModule resolved : modules) {
                if (resolved == null) {
                    continue;
                }
                if (restoreModuleReference(resolved)) {
                    restored++;
                }
                restored += inspectModuleReferenceFileSystem(resolved.reference(), visited);
            }
        }
        return restored;
    }

    private static Configuration findConfiguration(Object layerInfo) {
        if (layerInfo instanceof Configuration config) {
            return config;
        }
        Object direct = readFieldInHierarchy(layerInfo, "configuration");
        if (direct instanceof Configuration config) {
            return config;
        }
        for (Class<?> c = layerInfo.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
            for (Field f : c.getDeclaredFields()) {
                if (Modifier.isStatic(f.getModifiers())) {
                    continue;
                }
                if (Configuration.class.isAssignableFrom(f.getType())) {
                    Object val = ClassUtil.getFieldValue(f, layerInfo);
                    if (val instanceof Configuration config) {
                        return config;
                    }
                }
            }
        }
        return null;
    }

    private static int inspectModuleReferenceFileSystem(ModuleReference ref, Set<Object> visited) {
        if (ref == null || !visited.add(ref)) {
            return 0;
        }
        int restored = 0;
        Object jar = readFieldInHierarchy(ref, "jar");
        if (jar == null) {
            return 0;
        }
        Object mdp = readFieldInHierarchy(jar, "moduleDataProvider");
        Object rootPath = readFieldInHierarchy(jar, "rootPath");
        if (rootPath instanceof Path p) {
            FileSystem fs = p.getFileSystem();
            if (fs != null && visited.add(fs) && restoreUnionFileSystemProvider(fs)) {
                restored++;
            }
        }
        if (mdp != null) {
            Object fs = readFieldInHierarchy(mdp, "fs");
            if (fs != null && visited.add(fs) && restoreUnionFileSystemProvider(fs)) {
                restored++;
            }
        }
        Object fs = readFieldInHierarchy(jar, "fs");
        if (fs != null && visited.add(fs) && restoreUnionFileSystemProvider(fs)) {
            restored++;
        }
        return restored;
    }

    /**
     * Checks a {@code UnionFileSystem} (or compatible wrapper object holding a {@code provider} field)
     * and restores its {@code provider} field if replaced by a subclass/hidden wrapper that retains
     * the original {@code UnionFileSystemProvider}.
     */
    public static boolean restoreUnionFileSystemProvider(Object unionFileSystem) {
        if (unionFileSystem == null) {
            return false;
        }
        Field providerField = findFieldInHierarchy(unionFileSystem.getClass(), "provider");
        if (providerField == null) {
            return false;
        }
        Object currentProvider = ClassUtil.getFieldValue(providerField, unionFileSystem);
        if (currentProvider == null) {
            return false;
        }
        Class<?> providerClass = currentProvider.getClass();
        String expectedBase = UNION_FSP_CLASS;
        if (expectedBase.equals(providerClass.getName())) {
            return false;
        }
        if (!isSuspiciousProviderWrapper(providerClass)) {
            return false;
        }
        Object original = findWrappedDelegate(currentProvider, providerField.getType(), expectedBase,
                Collections.newSetFromMap(new IdentityHashMap<>()), 0);
        if (original == null || original == currentProvider) {
            return false;
        }
        ClassUtil.setFieldValue(providerField, unionFileSystem, original);
        return ClassUtil.getFieldValue(providerField, unionFileSystem) == original;
    }

    /**
     * Checks a {@link ResolvedModule} (or compatible wrapper holding a {@code mref} / {@code ModuleReference} field)
     * and restores its underlying {@link ModuleReference} if wrapped by a hidden or external proxy class.
     */
    public static boolean restoreModuleReference(Object resolvedModule) {
        if (resolvedModule == null) {
            return false;
        }
        Field mrefField = findFieldInHierarchy(resolvedModule.getClass(), "mref");
        if (mrefField == null) {
            mrefField = findFieldByType(resolvedModule.getClass(), ModuleReference.class);
        }
        if (mrefField == null) {
            return false;
        }
        Object currentRef = ClassUtil.getFieldValue(mrefField, resolvedModule);
        if (!(currentRef instanceof ModuleReference)) {
            return false;
        }
        Class<?> refClass = currentRef.getClass();
        if (!isSuspiciousModuleRefWrapper(refClass)) {
            return false;
        }
        Object original = findWrappedModuleReference(currentRef,
                Collections.newSetFromMap(new IdentityHashMap<>()), 0);
        if (!(original instanceof ModuleReference) || original == currentRef) {
            return false;
        }
        ClassUtil.setFieldValue(mrefField, resolvedModule, original);
        return ClassUtil.getFieldValue(mrefField, resolvedModule) == original;
    }

    private static boolean isSuspiciousProviderWrapper(Class<?> providerClass) {
        if (providerClass == null) {
            return false;
        }
        String name = providerClass.getName();
        if (providerClass.isHidden() || name.contains("/0x") || name.contains("+0x")) {
            return true;
        }
        if (isSubclassOfNamed(providerClass, UNION_FSP_CLASS) && !UNION_FSP_CLASS.equals(name)) {
            return true;
        }
        return !(name.startsWith("java.") || name.startsWith("jdk.") || name.startsWith("sun.")
                || name.startsWith("cpw.mods.niofs.") || name.startsWith("com.Harbinger.Spore."));
    }

    private static boolean isSuspiciousModuleRefWrapper(Class<?> refClass) {
        if (refClass == null) {
            return false;
        }
        String name = refClass.getName();
        if (refClass.isHidden() || name.contains("/0x") || name.contains("+0x")) {
            return true;
        }
        return !(name.startsWith("java.")
                || name.startsWith("jdk.")
                || name.startsWith("sun.")
                || SporeClassFilter.isStrictCpwModsPackage(name)
                || SporeClassFilter.isStrictForgePackage(name)
                || name.startsWith("com.Harbinger.Spore."));
    }

    private static Object findWrappedDelegate(Object wrapper,
                                              Class<?> expectedType,
                                              String preferredExactClassName,
                                              Set<Object> seen,
                                              int depth) {
        if (wrapper == null || depth > 4 || !seen.add(wrapper)) {
            return null;
        }
        Object fallback = null;
        for (Class<?> c = wrapper.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
            for (Field f : c.getDeclaredFields()) {
                if (Modifier.isStatic(f.getModifiers())) {
                    continue;
                }
                if (!expectedType.isAssignableFrom(f.getType()) && !f.getType().isAssignableFrom(expectedType)) {
                    continue;
                }
                Object val = ClassUtil.getFieldValue(f, wrapper);
                if (val == null || val == wrapper || !expectedType.isInstance(val)) {
                    continue;
                }
                Class<?> vc = val.getClass();
                if (preferredExactClassName != null && preferredExactClassName.equals(vc.getName())) {
                    return val;
                }
                if (!isSuspiciousProviderWrapper(vc)) {
                    if (fallback == null) {
                        fallback = val;
                    }
                } else {
                    Object nested = findWrappedDelegate(val, expectedType, preferredExactClassName, seen, depth + 1);
                    if (nested != null) {
                        return nested;
                    }
                }
            }
        }
        return fallback;
    }

    private static Object findWrappedModuleReference(Object wrapper, Set<Object> seen, int depth) {
        if (wrapper == null || depth > 4 || !seen.add(wrapper)) {
            return null;
        }
        Object fallback = null;
        for (Class<?> c = wrapper.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
            for (Field f : c.getDeclaredFields()) {
                if (Modifier.isStatic(f.getModifiers())) {
                    continue;
                }
                Object val = ClassUtil.getFieldValue(f, wrapper);
                if (!(val instanceof ModuleReference) || val == wrapper) {
                    continue;
                }
                Class<?> vc = val.getClass();
                if (!isSuspiciousModuleRefWrapper(vc)) {
                    return val;
                }
                Object nested = findWrappedModuleReference(val, seen, depth + 1);
                if (nested != null) {
                    return nested;
                }
                if (fallback == null) {
                    fallback = val;
                }
            }
        }
        return fallback;
    }

    private static boolean isSubclassOfNamed(Class<?> clazz, String targetName) {
        for (Class<?> c = clazz; c != null && c != Object.class; c = c.getSuperclass()) {
            if (targetName.equals(c.getName())) {
                return true;
            }
        }
        return false;
    }

    private static Field findFieldInHierarchy(Class<?> clazz, String fieldName) {
        for (Class<?> c = clazz; c != null && c != Object.class; c = c.getSuperclass()) {
            try {
                return c.getDeclaredField(fieldName);
            } catch (NoSuchFieldException ignored) {
            }
        }
        return null;
    }

    private static Field findFieldByType(Class<?> clazz, Class<?> type) {
        for (Class<?> c = clazz; c != null && c != Object.class; c = c.getSuperclass()) {
            for (Field f : c.getDeclaredFields()) {
                if (!Modifier.isStatic(f.getModifiers()) && type.isAssignableFrom(f.getType())) {
                    return f;
                }
            }
        }
        return null;
    }

    private static Object readFieldInHierarchy(Object target, String fieldName) {
        if (target == null) {
            return null;
        }
        Field f = findFieldInHierarchy(target.getClass(), fieldName);
        return f == null ? null : ClassUtil.getFieldValue(f, target);
    }

    private static Object readStaticField(Class<?> clazz, String fieldName) {
        Field f = findFieldInHierarchy(clazz, fieldName);
        return f == null ? null : ClassUtil.getFieldValue(f, (Object) null);
    }
}
