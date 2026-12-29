package com.Harbinger.Spore.Core.utils.transformation.plugins;

import org.objectweb.asm.ClassReader;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

public final class SuperNameCache implements ISuperName {
    public static final ISuperName INSTANCE = new SuperNameCache();
    private final Map<String, String> superNameCache = new ConcurrentHashMap<>();
    private final Map<String, List<String>> interfacesCache = new ConcurrentHashMap<>();

    @Override
    public String get(String current) {
        return current == null ? null : superNameCache.get(current);
    }

    @Override
    public void put(String className, String superName) {
        if (className != null && superName != null) {
            superNameCache.put(className, superName);
        }
    }

    @Override
    public List<String> getInterfaces(String current) {
        return current == null ? null : interfacesCache.get(current);
    }

    @Override
    public void put(String className, String superName, List<String> interfaces) {
        if (className == null) {
            return;
        }
        if (superName != null) {
            superNameCache.put(className, superName);
        }
        if (interfaces != null) {
            interfacesCache.put(className, copyInterfaces(interfaces));
        }
    }

    static boolean isSameOrSubclass(String owner, String baseClass) {
        if (owner == null || baseClass == null) {
            return false;
        }
        if (baseClass.equals(owner)) {
            return true;
        }
        if (owner.isEmpty() || owner.charAt(0) == '[') {
            return false;
        }
        Set<String> visited = new HashSet<>();
        while (owner != null && !"java/lang/Object".equals(owner) && visited.add(owner)) {
            String parent = INSTANCE.get(owner);
            if (parent == null) {
                parent = readHierarchy(owner);
            }
            if (baseClass.equals(parent)) {
                return true;
            }
            owner = parent;
        }
        return false;
    }

    static boolean isSameOrSubtype(String owner, String targetType) {
        if (owner == null || targetType == null) {
            return false;
        }
        if (targetType.equals(owner)) {
            return true;
        }
        if (owner.isEmpty() || owner.charAt(0) == '[' || "java/lang/Object".equals(owner)) {
            return false;
        }
        boolean targetIsJdk = isJdkInternal(targetType);
        if (!targetIsJdk && isJdkInternal(owner)) {
            return false;
        }

        ArrayDeque<String> pending = new ArrayDeque<>();
        Set<String> visited = new HashSet<>();
        pending.add(owner);
        visited.add(owner);
        while (!pending.isEmpty()) {
            String current = pending.removeFirst();
            if ("java/lang/Object".equals(current)) {
                continue;
            }
            if (!targetIsJdk && isJdkInternal(current)) {
                continue;
            }
            String parent = INSTANCE.get(current);
            List<String> interfaces = INSTANCE.getInterfaces(current);
            if (parent == null || interfaces == null) {
                readHierarchy(current);
                if (parent == null) {
                    parent = INSTANCE.get(current);
                }
                if (interfaces == null) {
                    interfaces = INSTANCE.getInterfaces(current);
                }
            }
            if (parent != null) {
                if (targetType.equals(parent)) {
                    return true;
                }
                if (!"java/lang/Object".equals(parent) && visited.add(parent)) {
                    pending.addLast(parent);
                }
            }
            if (interfaces != null) {
                for (int i = 0; i < interfaces.size(); i++) {
                    String iface = interfaces.get(i);
                    if (iface == null) {
                        continue;
                    }
                    if (targetType.equals(iface)) {
                        return true;
                    }
                    if (visited.add(iface)) {
                        pending.addLast(iface);
                    }
                }
            }
        }
        return false;
    }

    private static List<String> copyInterfaces(List<String> interfaces) {
        if (interfaces.isEmpty()) {
            return List.of();
        }
        List<String> copy = new ArrayList<>(interfaces.size());
        for (int i = 0; i < interfaces.size(); i++) {
            String iface = interfaces.get(i);
            if (iface != null && !iface.isEmpty()) {
                copy.add(iface);
            }
        }
        return copy.isEmpty() ? List.of() : List.copyOf(copy);
    }

    private static boolean isJdkInternal(String internalName) {
        return internalName.startsWith("java/")
                || internalName.startsWith("javax/")
                || internalName.startsWith("jdk/")
                || internalName.startsWith("sun/")
                || internalName.startsWith("com/sun/");
    }

    private static String readHierarchy(String owner) {
        try (InputStream stream = openClassResource(owner + ".class")) {
            if (stream == null) {
                return null;
            }
            ClassReader reader = new ClassReader(stream);
            if (!owner.equals(reader.getClassName())) {
                return null;
            }
            String parent = reader.getSuperName();
            String[] rawInterfaces = reader.getInterfaces();
            List<String> interfaces = rawInterfaces == null || rawInterfaces.length == 0
                    ? List.of()
                    : Arrays.asList(rawInterfaces);
            INSTANCE.put(owner, parent, interfaces);
            return parent;
        } catch (IOException | RuntimeException | LinkageError ignored) {
            return null;
        }
    }

    private static InputStream openClassResource(String name) {
        ClassLoader context = Thread.currentThread().getContextClassLoader();
        InputStream stream = context == null ? null : context.getResourceAsStream(name);
        ClassLoader defining = SuperNameCache.class.getClassLoader();
        if (stream == null && defining != null && defining != context) {
            stream = defining.getResourceAsStream(name);
        }
        return stream != null ? stream : ClassLoader.getSystemResourceAsStream(name);
    }

    private SuperNameCache() {
    }
}

