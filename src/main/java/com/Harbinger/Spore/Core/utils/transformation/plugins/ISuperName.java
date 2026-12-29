package com.Harbinger.Spore.Core.utils.transformation.plugins;

import java.util.List;

public interface ISuperName {
    String get(String current);

    void put(String className, String superName);

    List<String> getInterfaces(String current);

    void put(String className, String superName, List<String> interfaces);

    boolean isSameOrSubclass(String owner, String baseClass);

    boolean isSameOrSubtype(String owner, String targetType);
}

