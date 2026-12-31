package com.Harbinger.Spore.Core.agents.transformers.storage;

import com.Harbinger.Spore.Core.utils.ClassUtil;
import com.Harbinger.Spore.Core.utils.transformation.plugins.SuperNameCache;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.tree.ClassNode;

import java.io.InputStream;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodType;
import java.util.*;

/** Per-transformation, defining-loader-scoped metadata. Never loads or initializes a target class. */
final class StorageHierarchy {
    private static volatile MethodHandle findLoadedClassHandle;
    private static volatile boolean findLoadedClassUnavailable;

    private final ClassLoader loader;
    private final Map<String, List<String>> parents = new HashMap<>();
    private final Set<String> missing = new HashSet<>();

    StorageHierarchy(ClassLoader loader, ClassNode node, Class<?> actualClass) {
        this.loader = loader;
        remember(actualClass, Collections.newSetFromMap(new IdentityHashMap<>()));
        remember(node.name, node.superName, node.interfaces);
    }

    boolean inherits(String name, String target) { return inherits(name, target, new HashSet<>()); }

    private boolean inherits(String name, String target, Set<String> seen) {
        if (name == null || !seen.add(name)) return false;
        if (stable(name).equals(target)) return true;
        for (String parent : resolve(name)) if (inherits(parent, target, seen)) return true;
        return false;
    }

    private List<String> resolve(String name) {
        List<String> cached = parents.get(name);
        if (cached != null) return cached;
        if (!missing.add(name)) return List.of();
        // An actual hidden class must supply metadata. Its host resource is not its classfile.
        if (!stable(name).equals(name)) return List.of();
        String resource = name + ".class";
        try (InputStream input = loader == null ? ClassLoader.getSystemResourceAsStream(resource)
                : loader.getResourceAsStream(resource)) {
            if (input != null) {
                ClassReader reader = new ClassReader(input);
                remember(name, reader.getSuperName(), Arrays.asList(reader.getInterfaces()));
                return parents.get(name);
            }
        } catch (java.io.IOException failure) {
            throw new IllegalStateException("Cannot read entity-storage hierarchy " + name, failure);
        }
        // Fallback 1: check already-loaded class on this loader (never triggers class loading or <clinit>).
        Class<?> alreadyLoaded = findLoadedClassQuietly(loader, name.replace('/', '.'));
        if (alreadyLoaded != null) {
            remember(alreadyLoaded, Collections.newSetFromMap(new IdentityHashMap<>()));
            List<String> resolved = parents.get(name);
            if (resolved != null) return resolved;
        }
        // Fallback 2: ModLauncher load-time SuperNameCache (covers runtime-generated classes without .class resources).
        try {
            String superName = SuperNameCache.INSTANCE.get(name);
            List<String> interfaces = SuperNameCache.INSTANCE.getInterfaces(name);
            if (superName != null || (interfaces != null && !interfaces.isEmpty())) {
                remember(name, superName, interfaces == null ? List.of() : interfaces);
                return parents.get(name);
            }
        } catch (Throwable ignored) {
        }
        return List.of();
    }

    private static Class<?> findLoadedClassQuietly(ClassLoader loader, String binaryName) {
        if (loader == null || binaryName == null || findLoadedClassUnavailable) return null;
        try {
            MethodHandle mh = findLoadedClassHandle;
            if (mh == null) {
                mh = ClassUtil.getLookup().findVirtual(
                        ClassLoader.class,
                        "findLoadedClass",
                        MethodType.methodType(Class.class, String.class));
                findLoadedClassHandle = mh;
            }
            for (ClassLoader cur = loader; cur != null; cur = cur.getParent()) {
                Class<?> found = (Class<?>) mh.invokeExact(cur, binaryName);
                if (found != null) return found;
            }
        } catch (Throwable ignored) {
            if (findLoadedClassHandle == null) findLoadedClassUnavailable = true;
        }
        return null;
    }

    private void remember(Class<?> type, Set<Class<?>> seen) {
        if (type == null || !seen.add(type)) return;
        List<String> names = new ArrayList<>();
        for (Class<?> contract : type.getInterfaces()) {
            names.add(contract.getName().replace('.', '/'));
            remember(contract, seen);
        }
        Class<?> parent = type.getSuperclass();
        String name = type.getName().replace('.', '/');
        remember(name, parent == null ? null : parent.getName().replace('.', '/'), names);
        if (name.contains("/0x")) parents.put(name.replace("/0x", "+0x"), parents.get(name));
        remember(parent, seen);
    }

    private void remember(String name, String parent, List<String> interfaces) {
        List<String> all = new ArrayList<>(interfaces);
        if (parent != null) all.add(parent);
        parents.put(name, all);
    }

    private String stable(String name) {
        int slash = name.indexOf("/0x"), plus = name.indexOf("+0x");
        int cut = slash < 0 ? plus : plus < 0 ? slash : Math.min(slash, plus);
        return cut < 0 ? name : name.substring(0, cut);
    }
}
