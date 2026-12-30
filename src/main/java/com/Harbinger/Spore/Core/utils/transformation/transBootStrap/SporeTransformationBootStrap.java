package com.Harbinger.Spore.Core.utils.transformation.transBootStrap;

import com.Harbinger.Spore.Core.utils.BytecodeUtil;
import com.Harbinger.Spore.Core.utils.ClassUtil;
import com.Harbinger.Spore.Core.utils.KlassPointerUtil;
import com.Harbinger.Spore.Core.utils.LogUtil;
import com.Harbinger.Spore.Core.utils.transformation.SporeFileSystemIntegrityGuard;
import com.Harbinger.Spore.Core.utils.transformation.pluginMap.SporePluginHashMap;
import com.Harbinger.Spore.Core.utils.transformation.plugins.SporePluginPackageHost;
import cpw.mods.modlauncher.*;
import cpw.mods.modlauncher.api.NamedPath;
import cpw.mods.modlauncher.serviceapi.ILaunchPluginService;
import net.minecraftforge.fml.loading.ModDirTransformerDiscoverer;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.ClassNode;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.module.Configuration;
import java.lang.module.ResolvedModule;
import java.lang.reflect.Constructor;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.function.Consumer;
import java.util.function.Function;

public final class SporeTransformationBootStrap implements ITransformationBootStrap, Consumer<Object> {
    private static final String BOOTSTRAP_OWNER =
            "com/Harbinger/Spore/Core/utils/transformation/transBootStrap/SporeTransformationBootStrap";
    private static final String BOOTSTRAP_INTERFACE =
            "com/Harbinger/Spore/Core/utils/transformation/transBootStrap/ITransformationBootStrap";
    private static final String LAUNCH_PLUGIN_HANDLER_INTERNAL = "cpw/mods/modlauncher/LaunchPluginHandler";
    private static final String OPTIONAL_DESC = "Ljava/util/Optional;";
    private static final String ENUM_MAP_DESC = "Ljava/util/EnumMap;";
    public static final ITransformationBootStrap INSTANCE=new SporeTransformationBootStrap();
    private final Map<String, ILaunchPluginService> protectedPluginsMap;
    private final Map<ILaunchPluginService.Phase, List<ILaunchPluginService>> protectedPhaseMap;
    private final Map<String,Class<?>> protectedPluginsClasses;
    private final Class<?> classLoaderClass;
    public SporeTransformationBootStrap() {
        SporeFileSystemIntegrityGuard.scanAndRestoreAll();
        Map<String, ILaunchPluginService> t1=new HashMap<>();
        Map<ILaunchPluginService.Phase, List<ILaunchPluginService>> t2=new HashMap<>();
        Map<String,Class<?>> t3=new HashMap<>();
        // 受保护隐藏插件：每个类仅定义和实例化一次，可同时注册到 BEFORE 和 AFTER 两个阶段
        registerHiddenPlugin(t1, t2, t3,
                EnumSet.of(ILaunchPluginService.Phase.BEFORE, ILaunchPluginService.Phase.AFTER),
                "com.Harbinger.Spore.Core.utils.transformation.plugins.SporeLifeCycleCallSitePlugin");
        registerHiddenPlugin(t1, t2, t3,
                EnumSet.of(ILaunchPluginService.Phase.BEFORE),
                "com.Harbinger.Spore.Core.utils.transformation.plugins.SporeMinecraftScreenFieldPlugin");
        registerHiddenPlugin(t1, t2, t3,
                EnumSet.of(ILaunchPluginService.Phase.AFTER),
                "com.Harbinger.Spore.Core.utils.transformation.plugins.SporeMobGetTargetCallSitePlugin");
        registerHiddenPlugin(t1, t2, t3,
                EnumSet.of(ILaunchPluginService.Phase.BEFORE),
                "com.Harbinger.Spore.Core.utils.transformation.plugins.SporeSRPSetHealthCallSitePlugin");
        registerHiddenPlugin(t1, t2, t3,
                EnumSet.of(ILaunchPluginService.Phase.BEFORE),
                "com.Harbinger.Spore.Core.utils.transformation.plugins.SporeMinecraftForgeEventBusPlugin");
        registerHiddenPlugin(t1, t2, t3,
                EnumSet.of(ILaunchPluginService.Phase.AFTER),
                "com.Harbinger.Spore.Core.utils.transformation.plugins.SporeLevelEntityGetterCallSitePlugin");
        protectedPluginsMap=Map.copyOf(t1);
        Map<ILaunchPluginService.Phase, List<ILaunchPluginService>> t2_5=new HashMap<>();
        for (Map.Entry<ILaunchPluginService.Phase, List<ILaunchPluginService>> entry : t2.entrySet()) {
            t2_5.put(entry.getKey(),List.copyOf(entry.getValue()));
        }
        protectedPhaseMap=Map.copyOf(t2_5);
        protectedPluginsClasses=Map.copyOf(t3);

        classLoaderClass=BytecodeUtil.resolveHiddenClassByName("com.Harbinger.Spore.Core.utils.transformation.transBootStrap.SporeTransformingClassLoader",
                TransformStore.class,LaunchPluginHandler.class, ModuleLayerHandler.class);
    }
    @Override
    public Map<ILaunchPluginService.Phase, List<ILaunchPluginService>> protectedPhaseMap() {
        return protectedPhaseMap;
    }
    private Map<ILaunchPluginService.Phase,List<Class<?>>> resolveHiddenPlugins(){
        return Map.of();
    }

    private Map<ILaunchPluginService.Phase,List<Class<?>>> resolveHiddenPlugins(ILaunchPluginService.Phase p1, String n1) {
        Map<ILaunchPluginService.Phase,List<Class<?>>> pluginClasses = new HashMap<>();
        Class<?> clazz=resolveHiddenPlugin(n1);
        if (clazz != null) {
            pluginClasses.computeIfAbsent(p1,PhaseClassFunction.INSTANCE).add(clazz);
        }
        return pluginClasses;
    }
    private Map<ILaunchPluginService.Phase,List<Class<?>>> resolveHiddenPlugins(ILaunchPluginService.Phase p1,String n1,ILaunchPluginService.Phase p2,String n2) {
        Map<ILaunchPluginService.Phase,List<Class<?>>> pluginClasses = new HashMap<>();
        Class<?> clazz=resolveHiddenPlugin(n1);
        if (clazz != null) {
            pluginClasses.computeIfAbsent(p1,PhaseClassFunction.INSTANCE).add(clazz);
        }
        clazz=resolveHiddenPlugin(n2);
        if (clazz != null) {
            pluginClasses.computeIfAbsent(p2,PhaseClassFunction.INSTANCE).add(clazz);
        }
        return pluginClasses;
    }
    private Map<ILaunchPluginService.Phase,List<Class<?>>> resolveHiddenPlugins(ILaunchPluginService.Phase p1, String n1,
                                                                                ILaunchPluginService.Phase p2,String n2,
                                                                                ILaunchPluginService.Phase p3,String n3) {
        Map<ILaunchPluginService.Phase,List<Class<?>>> pluginClasses = new HashMap<>();
        Class<?> clazz=resolveHiddenPlugin(n1);
        if (clazz != null) {
            pluginClasses.computeIfAbsent(p1,PhaseClassFunction.INSTANCE).add(clazz);
        }
        clazz=resolveHiddenPlugin(n2);
        if (clazz != null) {
            pluginClasses.computeIfAbsent(p2,PhaseClassFunction.INSTANCE).add(clazz);
        }
        clazz=resolveHiddenPlugin(n3);
        if (clazz != null) {
            pluginClasses.computeIfAbsent(p3,PhaseClassFunction.INSTANCE).add(clazz);
        }
        return pluginClasses;
    }
    private Map<ILaunchPluginService.Phase,List<Class<?>>> resolveHiddenPlugins(ILaunchPluginService.Phase p1, String n1,
                                                                                ILaunchPluginService.Phase p2,String n2,
                                                                                ILaunchPluginService.Phase p3,String n3,
                                                                                ILaunchPluginService.Phase p4,String n4) {
        Map<ILaunchPluginService.Phase,List<Class<?>>> pluginClasses = new HashMap<>();
        Class<?> clazz=resolveHiddenPlugin(n1);
        if (clazz != null) {
            pluginClasses.computeIfAbsent(p1,PhaseClassFunction.INSTANCE).add(clazz);
        }
        clazz=resolveHiddenPlugin(n2);
        if (clazz != null) {
            pluginClasses.computeIfAbsent(p2,PhaseClassFunction.INSTANCE).add(clazz);
        }
        clazz=resolveHiddenPlugin(n3);
        if (clazz != null) {
            pluginClasses.computeIfAbsent(p3,PhaseClassFunction.INSTANCE).add(clazz);
        }
        clazz=resolveHiddenPlugin(n4);
        if (clazz != null) {
            pluginClasses.computeIfAbsent(p4,PhaseClassFunction.INSTANCE).add(clazz);
        }
        return pluginClasses;
    }
    private Map<ILaunchPluginService.Phase,List<Class<?>>> resolveHiddenPlugins(ILaunchPluginService.Phase p1, String n1,
                                                                                ILaunchPluginService.Phase p2,String n2,
                                                                                ILaunchPluginService.Phase p3,String n3,
                                                                                ILaunchPluginService.Phase p4,String n4,
                                                                                ILaunchPluginService.Phase p5,String n5) {
        Map<ILaunchPluginService.Phase,List<Class<?>>> pluginClasses = new HashMap<>();
        Class<?> clazz=resolveHiddenPlugin(n1);
        if (clazz != null) {
            pluginClasses.computeIfAbsent(p1,PhaseClassFunction.INSTANCE).add(clazz);
        }
        clazz=resolveHiddenPlugin(n2);
        if (clazz != null) {
            pluginClasses.computeIfAbsent(p2,PhaseClassFunction.INSTANCE).add(clazz);
        }
        clazz=resolveHiddenPlugin(n3);
        if (clazz != null) {
            pluginClasses.computeIfAbsent(p3,PhaseClassFunction.INSTANCE).add(clazz);
        }
        clazz=resolveHiddenPlugin(n4);
        if (clazz != null) {
            pluginClasses.computeIfAbsent(p4,PhaseClassFunction.INSTANCE).add(clazz);
        }
        clazz=resolveHiddenPlugin(n5);
        if (clazz != null) {
            pluginClasses.computeIfAbsent(p5,PhaseClassFunction.INSTANCE).add(clazz);
        }
        return pluginClasses;
    }
    private Map<ILaunchPluginService.Phase,List<Class<?>>> resolveHiddenPlugins(ILaunchPluginService.Phase p1, String n1,
                                                                                ILaunchPluginService.Phase p2,String n2,
                                                                                ILaunchPluginService.Phase p3,String n3,
                                                                                ILaunchPluginService.Phase p4,String n4,
                                                                                ILaunchPluginService.Phase p5,String n5,
                                                                                ILaunchPluginService.Phase p6,String n6) {
        Map<ILaunchPluginService.Phase,List<Class<?>>> pluginClasses = new HashMap<>();
        Class<?> clazz=resolveHiddenPlugin(n1);
        if (clazz != null) {
            pluginClasses.computeIfAbsent(p1,PhaseClassFunction.INSTANCE).add(clazz);
        }
        clazz=resolveHiddenPlugin(n2);
        if (clazz != null) {
            pluginClasses.computeIfAbsent(p2,PhaseClassFunction.INSTANCE).add(clazz);
        }
        clazz=resolveHiddenPlugin(n3);
        if (clazz != null) {
            pluginClasses.computeIfAbsent(p3,PhaseClassFunction.INSTANCE).add(clazz);
        }
        clazz=resolveHiddenPlugin(n4);
        if (clazz != null) {
            pluginClasses.computeIfAbsent(p4,PhaseClassFunction.INSTANCE).add(clazz);
        }
        clazz=resolveHiddenPlugin(n5);
        if (clazz != null) {
            pluginClasses.computeIfAbsent(p5,PhaseClassFunction.INSTANCE).add(clazz);
        }
        clazz=resolveHiddenPlugin(n6);
        if (clazz != null) {
            pluginClasses.computeIfAbsent(p6,PhaseClassFunction.INSTANCE).add(clazz);
        }
        return pluginClasses;
    }
    private Map<ILaunchPluginService.Phase,List<Class<?>>> resolveHiddenPlugins(Map<ILaunchPluginService.Phase,List<String>> maps) {
        Map<ILaunchPluginService.Phase,List<Class<?>>> pluginClasses = new HashMap<>();
        for (Map.Entry<ILaunchPluginService.Phase, List<String>> entry : maps.entrySet()) {
            for (String name : entry.getValue()) {
                Class<?> clazz=resolveHiddenPlugin(name);
                if(clazz==null) continue;
                pluginClasses.computeIfAbsent(entry.getKey(),PhaseClassFunction.INSTANCE).add(clazz);
            }

        }
        return pluginClasses;
    }
    private void registerHiddenPlugin(Map<String, ILaunchPluginService> pluginsByName,
                                      Map<ILaunchPluginService.Phase, List<ILaunchPluginService>> pluginsByPhase,
                                      Map<String, Class<?>> pluginClassesByName,
                                      EnumSet<ILaunchPluginService.Phase> phases,
                                      String className) {
        if (phases == null || phases.isEmpty() || className == null || className.isEmpty()) {
            return;
        }
        Class<?> pluginClass = resolveHiddenPlugin(className);
        if (pluginClass == null) {
            return;
        }
        ILaunchPluginService plugin = instantiateHiddenPlugin(pluginClass);
        if (plugin == null) {
            return;
        }
        pluginsByName.put(plugin.name(), plugin);
        pluginClassesByName.put(plugin.name(), pluginClass);
        for (ILaunchPluginService.Phase phase : phases) {
            List<ILaunchPluginService> list = pluginsByPhase.computeIfAbsent(phase, this);
            if (!list.contains(plugin)) {
                list.add(plugin);
            }
        }
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private ILaunchPluginService instantiateHiddenPlugin(Class<?> pluginClass) {
        Constructor constructor = null;
        try {
            constructor = pluginClass.getDeclaredConstructor();
        } catch (NoSuchMethodException e) {
            LogUtil.errorf("failed to find constructor for class %s", pluginClass.getName());
        }
        if (constructor != null && ClassUtil._new((Class) pluginClass, constructor) instanceof ILaunchPluginService plugin) {
            return plugin;
        }
        MethodHandles.Lookup lookup = ClassUtil.getLookup();
        if (lookup == null) {
            return null;
        }
        try {
            MethodType ctorType = MethodType.methodType(void.class);
            MethodHandle handleCtor = lookup.findConstructor(pluginClass, ctorType);
            Object instance = handleCtor.invoke();
            if (instance instanceof ILaunchPluginService plugin) {
                return plugin;
            }
        } catch (Throwable t) {
            LogUtil.error("failed to instantiate class by lookup, fallback to reflection.");
        }
        return null;
    }

    private Class<?> resolveHiddenPlugin(String className) {
        try {
            byte[] bytes = BytecodeUtil.loadClassBytesJarFirst(className);
            return ClassUtil.deffineneHiddenClazz(SporePluginPackageHost.class, bytes, true);
        } catch (Throwable throwable) {
            LogUtil.errorf("failed to define hidden launch plugin %s, %s", className, throwable.getMessage());
            return null;
        }
    }
    private void replaceTransformingClassLoader(){
        if(classLoaderClass==null){
            return;
        }
        Launcher launcher = Launcher.INSTANCE;
        if (launcher == null) {
            return;
        }
        Object cl = ClassUtil.getFieldValue(Launcher.class, launcher, "classLoader");
        if(!(cl instanceof TransformingClassLoader classLoader)||classLoader.getClass()==classLoaderClass){
            return;
        }
        KlassPointerUtil.INSTANCE.replaceClass(classLoader,classLoaderClass,"",0,0.0f);
        LogUtil.logf("replaced TransformingClassLoader with class %s.",classLoaderClass.getName());
    }
    private boolean containsAllProtectedPlugins(Map<String, ILaunchPluginService> map){
        if(map==null||map.isEmpty()){
            return false;
        }
        int count=0;
        //对于是我自己的key的值，必须保证它们的类型一致
        for (Map.Entry<String, ILaunchPluginService> entry : map.entrySet()) {
            String pluginName = entry.getKey();
            //先筛选出我自己的那些key
            if(!protectedPluginsMap.containsKey(pluginName)){
                continue;
            }
            //判断此时的value是不是我想要的类型
            ILaunchPluginService plugin = entry.getValue();
            if(plugin==null){
                continue;
            }
            Class<?> originalClass=protectedPluginsClasses.get(pluginName);
            if(plugin.getClass()!=originalClass){
                continue;
            }
            count++;
        }
        return count==protectedPluginsMap.size();
    }
    @Override
    public Map<String, ILaunchPluginService> protectedPluginsMap(){
        return protectedPluginsMap;
    }
    @Override
    public void initPluginsMap(LaunchPluginHandler handler) {
        Map<String, ILaunchPluginService> plugins =
                (Map<String, ILaunchPluginService>) ClassUtil.getFieldValue(LaunchPluginHandler.class,handler, "plugins");
        if(plugins!=null&&!containsAllProtectedPlugins(plugins)){
            SporePluginHashMap newMap=new SporePluginHashMap(
                    protectedPluginsMap,
                    this,
                    protectedPluginsMap);
            newMap.tryPutMinecraftPlugins(plugins);

            for (Map.Entry<String, ILaunchPluginService> entry : newMap.entrySet()) {
                String key = entry.getKey();
                ILaunchPluginService value = entry.getValue();
                Class<?> originalClass=protectedPluginsClasses.get(key);
                if(value.getClass()!=originalClass){
                    KlassPointerUtil.INSTANCE.replaceClass(value,originalClass,null,0,0.0f);
                }
            }

            newMap.putAll(plugins);
            newMap.putAll(protectedPluginsMap);

            ClassUtil.setFieldValue(LaunchPluginHandler.class,"plugins",handler, newMap);
        }
        //除了初始化Map，还要替换ClassLoader，并校验/恢复 UnionFS 与 ModuleReference
        SporeFileSystemIntegrityGuard.scanAndRestoreAll();
        replaceTransformingClassLoader();
    }
    @Override
    public void handleComputeReturn(EnumMap<ILaunchPluginService.Phase, List<ILaunchPluginService>> res,
                                    Type className, boolean isEmpty, String reason){
        for (ILaunchPluginService.Phase phase : ILaunchPluginService.Phase.values()) {
            List<ILaunchPluginService> phasePlugins = new ArrayList<>();
            for (ILaunchPluginService plugin : protectedPhaseMap.getOrDefault(phase, List.of())) {
                if (plugin.handlesClass(className, isEmpty, reason).contains(phase)) {
                    phasePlugins.add(plugin);
                }
            }
            boolean isBefore = phase == ILaunchPluginService.Phase.BEFORE;
            // BEFORE 固定在最前，AFTER 固定在最后；仅加入当前类和 reason 接受的插件。
            List<ILaunchPluginService> newPhasePluginsInRes =
                    isBefore ? new ArrayList<>(phasePlugins) : new ArrayList<>();
            List<ILaunchPluginService> oldPhasePluginsInRes = res.get(phase);
            if(oldPhasePluginsInRes!=null&&!oldPhasePluginsInRes.isEmpty()){
                for (ILaunchPluginService oldInRes : oldPhasePluginsInRes) {
                    if(oldInRes != null&&
                            !(oldInRes.name()==null||protectedPluginsMap.containsKey(oldInRes.name()))&&
                            !protectedPluginsMap.containsValue(oldInRes)){
                        newPhasePluginsInRes.add(oldInRes);
                    }
                }
            }
            if(!isBefore){
                newPhasePluginsInRes.addAll(phasePlugins);
            }

            // 清理旧列表中的受保护实例和同名副本后，空阶段不参与调度。
            if (newPhasePluginsInRes.isEmpty()) {
                res.remove(phase);
            } else {
                res.put(phase, newPhasePluginsInRes);
            }
        }
    }
    @Override
    public Optional<ILaunchPluginService> handleGetReturn(LaunchPluginHandler handler, String name, Optional<ILaunchPluginService> initialValue){
        Set<String> keys=protectedPluginsMap.keySet();
        if(keys.contains(name)&&initialValue.isEmpty()){
            return Optional.of(protectedPluginsMap.get(name));
        }
        return initialValue;
    }
    private boolean exclude(Object target){
        return false;
    }
    @Override
    public boolean test(Object o) {
        return exclude(o);
    }
    private String getJarPath(Class<?> clazz) {
        String file = clazz.getProtectionDomain().getCodeSource().getLocation().getPath();
        if (!file.isEmpty()) {
            if (file.startsWith("union:")) {
                file = file.substring(6);
            }

            if (file.startsWith("/")) {
                file = file.substring(1);
            }

            file = file.substring(0, file.lastIndexOf(".jar") + 4);
            file = file.replaceAll("/", "\\\\");
        }

        return URLDecoder.decode(file, StandardCharsets.UTF_8);
    }
    //将自己从转换插件列表中移除
    @Override
    public void coexistenceCoreAndMod() {
        List<NamedPath> found = (List)ClassUtil.getFieldValue(ModDirTransformerDiscoverer.class, "found");
        if(found==null){
            return;
        }
        //found.removeIf((namedPath) -> getJarPath(SporeTransformationBootStrap.class).equals(namedPath.paths()[0].toString()));
        Iterator<NamedPath> iterator = found.iterator();
        while(iterator.hasNext()){
            NamedPath path = iterator.next();
            if(getJarPath(SporeTransformationBootStrap.class).equals(path.paths()[0].toString())){
                iterator.remove();
            }
        }

        ((EnumMap)ClassUtil.getFieldValue(ClassUtil.getFieldValue(Launcher.class,Launcher.INSTANCE, "moduleLayerHandler"), "completedLayers")).values().forEach(this);
    }
    private void iterateLayerInfo(Object layerInfo){
        ModuleLayer layer = (ModuleLayer)ClassUtil.getFieldValue(layerInfo, "layer");
        if(layer==null){
            return;
        }
        for (Module module : layer.modules()) {
            if (module.getName().equals(SporeTransformationBootStrap.class.getModule().getName())) {
                Set<ResolvedModule> modules = new HashSet<>((Collection<ResolvedModule>)ClassUtil.getFieldValue(Configuration.class,layer.configuration(), "modules"));
                Map<String, ResolvedModule> nameToModule = new HashMap<>((Map<String, ResolvedModule>)ClassUtil.getFieldValue(Configuration.class,layer.configuration(), "nameToModule"));
                modules.remove(nameToModule.remove(SporeTransformationBootStrap.class.getModule().getName()));
                ClassUtil.setFieldValue(Configuration.class,"modules",layer.configuration(), modules);
                ClassUtil.setFieldValue(Configuration.class,"nameToModule",layer.configuration(), nameToModule);
            }
        }
    }
    @Override
    public void accept(Object o) {
        iterateLayerInfo(o);
    }
    @Override
    public void wrapLaunchPluginHandler(LaunchPluginHandler handler){
        Class<?> handlerClass=handler.getClass();
        if(!handlerClass.getName().contains("SporeHandlerWrapper")&&handlerClass!=SporeLaunchPluginHandler.class){
            ClassLoader classLoader = SporeTransformationBootStrap.class.getClassLoader();
            ClassNode cn=new ClassNode();
            defineHandlerSubClass(cn, handlerClass);
            ClassWriter cw = new ClassWriter(3);
            cn.accept(cw);
            byte[] bytes = cw.toByteArray();
            Class<?> oldClass=handlerClass;
            handlerClass=ClassUtil.deffineneClazz(classLoader, cn.name.replace('/', '.'), bytes);
            if(handlerClass!=null) {
                KlassPointerUtil.INSTANCE.replaceClass(handler, handlerClass,"",0,0.0f);
                LogUtil.logf("[Spore CoreMod] SporeHandlerWrapper class for old handlerClass %s generated and loaded.",oldClass.getName());
                return;
            }
            LogUtil.logf("[Spore CoreMod]: Failed to generate SporeHandlerWrapper class,try to use my handler");
            Launcher launcher = Launcher.INSTANCE;
            if (launcher == null) {
                return;
            }
            LaunchPluginHandler spored = sporeLaunchPluginHandler(handler);
            ClassUtil.setFieldValue(Launcher.class,"launchPlugins",launcher, spored);
            Object cl = ClassUtil.getFieldValue(Launcher.class, launcher, "classLoader");
            if(!(cl instanceof TransformingClassLoader transClassLoader) ){
                return;
            }
            Object ct = ClassUtil.getFieldValue(TransformingClassLoader.class, transClassLoader, "classTransformer");
            if(!(ct instanceof ClassTransformer classTransformer)){
                return;
            }
            ClassUtil.setFieldValue(ClassTransformer.class,"pluginHandler",classTransformer,spored);
        }
    }
    private LaunchPluginHandler sporeLaunchPluginHandler(LaunchPluginHandler delegate){
        if (delegate.getClass() == SporeLaunchPluginHandler.class) {
            return delegate;
        }
        Launcher launcher = Launcher.INSTANCE;
        if (launcher == null) {
            return delegate;
        }
        if(!(ClassUtil.getFieldValue(Launcher.class,launcher,"moduleLayerHandler") instanceof ModuleLayerHandler moduleLayerHandler)){
            return delegate;
        }
        return new SporeLaunchPluginHandler(moduleLayerHandler,delegate);
    }

    private void defineHandlerSubClass(ClassNode node, Class<?> handlerClass) {
        String superName = Type.getInternalName(handlerClass);
        String wrapperName =
                "com/Harbinger/Spore/Core/utils/transformation/transBootStrap/SporeHandlerWrapper";
        node.visit(
                Opcodes.V17,
                Opcodes.ACC_PUBLIC | Opcodes.ACC_FINAL | Opcodes.ACC_SUPER,
                wrapperName,
                null,
                superName,
                null
        );
        node.visitSource(".dynamic", null);
        emitGetWrapper(node, superName);
        emitComputeTransformerSetWrapper(node, superName);
        node.visitEnd();
    }

    private void emitGetWrapper(ClassNode node, String superName) {
        String descriptor = "(Ljava/lang/String;)" + OPTIONAL_DESC;
        MethodVisitor method = node.visitMethod(Opcodes.ACC_PUBLIC, "get", descriptor, null, null);
        method.visitCode();
        emitInitPluginsMap(method);
        method.visitVarInsn(Opcodes.ALOAD, 0);
        method.visitVarInsn(Opcodes.ALOAD, 1);
        method.visitMethodInsn(Opcodes.INVOKESPECIAL, superName, "get", descriptor, false);
        method.visitVarInsn(Opcodes.ASTORE, 2);
        method.visitFieldInsn(
                Opcodes.GETSTATIC,
                BOOTSTRAP_OWNER,
                "INSTANCE",
                "L" + BOOTSTRAP_INTERFACE + ";"
        );
        method.visitVarInsn(Opcodes.ALOAD, 0);
        method.visitVarInsn(Opcodes.ALOAD, 1);
        method.visitVarInsn(Opcodes.ALOAD, 2);
        method.visitMethodInsn(
                Opcodes.INVOKEINTERFACE,
                BOOTSTRAP_INTERFACE,
                "handleGetReturn",
                "(L" + LAUNCH_PLUGIN_HANDLER_INTERNAL + ";Ljava/lang/String;"
                        + OPTIONAL_DESC + ")" + OPTIONAL_DESC,
                true
        );
        method.visitInsn(Opcodes.ARETURN);
        method.visitMaxs(0, 0);
        method.visitEnd();
    }

    private void emitComputeTransformerSetWrapper(ClassNode node, String superName) {
        String descriptor = "(Lorg/objectweb/asm/Type;ZLjava/lang/String;"
                + "Lcpw/mods/modlauncher/TransformerAuditTrail;)" + ENUM_MAP_DESC;
        MethodVisitor method = node.visitMethod(
                Opcodes.ACC_PUBLIC,
                "computeLaunchPluginTransformerSet",
                descriptor,
                null,
                null
        );
        method.visitCode();
        emitInitPluginsMap(method);
        method.visitVarInsn(Opcodes.ALOAD, 0);
        method.visitVarInsn(Opcodes.ALOAD, 1);
        method.visitVarInsn(Opcodes.ILOAD, 2);
        method.visitVarInsn(Opcodes.ALOAD, 3);
        method.visitVarInsn(Opcodes.ALOAD, 4);
        method.visitMethodInsn(
                Opcodes.INVOKESPECIAL,
                superName,
                "computeLaunchPluginTransformerSet",
                descriptor,
                false
        );
        method.visitVarInsn(Opcodes.ASTORE, 5);
        method.visitFieldInsn(
                Opcodes.GETSTATIC,
                BOOTSTRAP_OWNER,
                "INSTANCE",
                "L" + BOOTSTRAP_INTERFACE + ";"
        );
        method.visitVarInsn(Opcodes.ALOAD, 5);
        method.visitVarInsn(Opcodes.ALOAD, 1);
        method.visitVarInsn(Opcodes.ILOAD, 2);
        method.visitVarInsn(Opcodes.ALOAD, 3);
        method.visitMethodInsn(
                Opcodes.INVOKEINTERFACE,
                BOOTSTRAP_INTERFACE,
                "handleComputeReturn",
                "(" + ENUM_MAP_DESC + "Lorg/objectweb/asm/Type;ZLjava/lang/String;)V",
                true
        );
        method.visitVarInsn(Opcodes.ALOAD, 5);
        method.visitInsn(Opcodes.ARETURN);
        method.visitMaxs(0, 0);
        method.visitEnd();
    }

    private void emitInitPluginsMap(MethodVisitor method) {
        method.visitFieldInsn(
                Opcodes.GETSTATIC,
                BOOTSTRAP_OWNER,
                "INSTANCE",
                "L" + BOOTSTRAP_INTERFACE + ";"
        );
        method.visitVarInsn(Opcodes.ALOAD, 0);
        method.visitMethodInsn(
                Opcodes.INVOKEINTERFACE,
                BOOTSTRAP_INTERFACE,
                "initPluginsMap",
                "(L" + LAUNCH_PLUGIN_HANDLER_INTERNAL + ";)V",
                true
        );
    }

    @Override
    public List<ILaunchPluginService> apply(ILaunchPluginService.Phase phase) {
        return new ArrayList<>();
    }
}
