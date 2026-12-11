package com.Harbinger.Spore.Core.utils.transformation.transBootStrap;

import com.Harbinger.Spore.Core.utils.ClassUtil;
import com.Harbinger.Spore.Core.utils.transformation.pluginMap.SporePluginHashMap;
import cpw.mods.modlauncher.LaunchPluginHandler;
import cpw.mods.modlauncher.ModuleLayerHandler;
import cpw.mods.modlauncher.TransformerAuditTrail;
import cpw.mods.modlauncher.serviceapi.ILaunchPluginService;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.apache.logging.log4j.Marker;
import org.apache.logging.log4j.MarkerManager;
import org.objectweb.asm.Type;

import java.util.*;

public final class SporeLaunchPluginHandler extends LaunchPluginHandler {
    private final Logger LOGGER = LogManager.getLogger();
    private final Marker MODLAUNCHER = MarkerManager.getMarker("MODLAUNCHER");
    private final Marker LAUNCHPLUGIN=MarkerManager.getMarker("LAUNCHPLUGIN").addParents(MODLAUNCHER);
    private final Map<String, ILaunchPluginService> plugins1;
    private final Map<String, ILaunchPluginService> protectedPluginsMap = SporeTransformationBootStrap.INSTANCE.protectedPluginsMap();
    private final Map<ILaunchPluginService.Phase, List<ILaunchPluginService>> protectedPhaseMap=SporeTransformationBootStrap.INSTANCE.protectedPhaseMap();

    public SporeLaunchPluginHandler(ModuleLayerHandler layerHandler,LaunchPluginHandler delegate) {
        super(layerHandler);
        Object pluginsObj =
                ClassUtil.getFieldValue(LaunchPluginHandler.class,delegate, "plugins");
        if(!(pluginsObj instanceof Map plugins)){
            this.plugins1 = protectedPluginsMap;
            return;
        }
        this.plugins1=new SporePluginHashMap(
                plugins,
                SporeTransformationBootStrap.INSTANCE,
                protectedPluginsMap);
        ClassUtil.setFieldValue(LaunchPluginHandler.class,"plugins",this,plugins1);
    }
    @Override
    public Optional<ILaunchPluginService> get(String name) {
        ClassUtil.setFieldValue(LaunchPluginHandler.class,"plugins",this,plugins1);
        Set<String> keys=protectedPluginsMap.keySet();
        if(keys.contains(name)){
            return Optional.of(protectedPluginsMap.get(name));
        }
        return Optional.ofNullable(this.plugins1.get(name));
    }
    @Override
    public EnumMap<ILaunchPluginService.Phase, List<ILaunchPluginService>> computeLaunchPluginTransformerSet(Type className, boolean isEmpty, String reason, TransformerAuditTrail auditTrail) {
        ClassUtil.setFieldValue(LaunchPluginHandler.class,"plugins",this,plugins1);
        Set<ILaunchPluginService> uniqueValues = new HashSet<>();
        EnumMap<ILaunchPluginService.Phase, List<ILaunchPluginService>> phaseObjectEnumMap = new EnumMap<>(ILaunchPluginService.Phase.class);
        List<ILaunchPluginService> beforePlugins = protectedPhaseMap.get(ILaunchPluginService.Phase.BEFORE);
        if (beforePlugins != null && !beforePlugins.isEmpty()) {
            phaseObjectEnumMap.computeIfAbsent(ILaunchPluginService.Phase.BEFORE, SporeTransformationBootStrap.INSTANCE).addAll(beforePlugins);
        }
        for(Map.Entry<String,ILaunchPluginService> entry: this.plugins1.entrySet()) {
            String key = entry.getKey();
            ILaunchPluginService plugin=entry.getValue();
            if (plugin == null
                    || (key != null && protectedPluginsMap.containsKey(key))
                    || protectedPluginsMap.containsValue(plugin)
                    || (plugin.name() != null && protectedPluginsMap.containsKey(plugin.name()))) {
                continue;
            }
            for(ILaunchPluginService.Phase ph : plugin.handlesClass(className, isEmpty, reason)) {
                (phaseObjectEnumMap.computeIfAbsent(ph, (e) -> new ArrayList<>())).add(plugin);
                if (uniqueValues.add(plugin)) {
                    plugin.customAuditConsumer(className.getClassName(), (strings) -> auditTrail.addPluginCustomAuditTrail(className.getClassName(), plugin, strings));
                }
            }
        }
        List<ILaunchPluginService> afterPlugins = protectedPhaseMap.get(ILaunchPluginService.Phase.AFTER);
        if (afterPlugins != null && !afterPlugins.isEmpty()) {
            phaseObjectEnumMap.computeIfAbsent(ILaunchPluginService.Phase.AFTER, SporeTransformationBootStrap.INSTANCE).addAll(afterPlugins);
        }

        LOGGER.debug(LAUNCHPLUGIN, "LaunchPluginService {}", () -> phaseObjectEnumMap);
        return phaseObjectEnumMap;
    }
}
