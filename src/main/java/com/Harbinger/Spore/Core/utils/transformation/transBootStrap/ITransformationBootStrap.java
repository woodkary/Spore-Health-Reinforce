package com.Harbinger.Spore.Core.utils.transformation.transBootStrap;

import cpw.mods.modlauncher.LaunchPluginHandler;
import cpw.mods.modlauncher.serviceapi.ILaunchPluginService;
import org.objectweb.asm.Type;

import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import java.util.function.Predicate;

public interface ITransformationBootStrap extends Predicate<Object>, Function<ILaunchPluginService.Phase,List<ILaunchPluginService>> {
    Map<ILaunchPluginService.Phase, List<ILaunchPluginService>> protectedPhaseMap();

    Map<String, ILaunchPluginService> protectedPluginsMap();

    void initPluginsMap(LaunchPluginHandler handler);

    void handleComputeReturn(
            EnumMap<ILaunchPluginService.Phase, List<ILaunchPluginService>> res,
            Type className,
            boolean isEmpty,
            String reason
    );

    Optional<ILaunchPluginService> handleGetReturn(LaunchPluginHandler handler, String name, Optional<ILaunchPluginService> initialValue);

    void coexistenceCoreAndMod();

    void wrapLaunchPluginHandler(LaunchPluginHandler handler);
}
