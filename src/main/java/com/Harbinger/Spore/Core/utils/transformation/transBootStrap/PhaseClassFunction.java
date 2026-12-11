package com.Harbinger.Spore.Core.utils.transformation.transBootStrap;

import cpw.mods.modlauncher.serviceapi.ILaunchPluginService;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

final class PhaseClassFunction implements Function<ILaunchPluginService.Phase, List<Class<?>>> {
    static final Function<ILaunchPluginService.Phase, List<Class<?>>> INSTANCE=new PhaseClassFunction();
    @Override
    public List<Class<?>> apply(ILaunchPluginService.Phase phase) {
        return new ArrayList<>();
    }
}
