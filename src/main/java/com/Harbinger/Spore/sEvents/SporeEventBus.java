package com.Harbinger.Spore.sEvents;

import com.Harbinger.Spore.Core.asmHooks.EntityHeealuthManager;
import com.Harbinger.Spore.Core.asmHooks.SporeEntityHeeaafastthManager;
import com.Harbinger.Spore.Core.entityStorages.SporeEntitySectionStorage;
import com.Harbinger.Spore.Core.utils.*;
import com.Harbinger.Spore.Core.utils.effects.SporeEffectsUtil;
import com.Harbinger.Spore.Core.utils.invulCheck.EntityInvulCheckTaskManager;
import com.Harbinger.Spore.Core.utils.simpleRemoval.SimpleRemoveUtil;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.entity.EntityAccess;
import net.minecraft.world.level.entity.PersistentEntitySectionManager;
import net.minecraft.world.level.entity.TransientEntitySectionManager;
import net.minecraftforge.client.event.*;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.event.entity.EntityEvent;
import net.minecraftforge.event.entity.living.MobEffectEvent;
import net.minecraftforge.event.entity.player.ItemTooltipEvent;
import net.minecraftforge.event.entity.player.PlayerEvent;
import net.minecraftforge.eventbus.BusBuilderImpl;
import net.minecraftforge.eventbus.ClassLoaderFactory;
import net.minecraftforge.eventbus.EventBus;
import net.minecraftforge.eventbus.IEventListenerFactory;
import net.minecraftforge.eventbus.api.*;
import net.minecraftforge.fml.ModList;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

public final class SporeEventBus implements ISporeEventBus,IEventBusInvokeDispatcher,IEventExceptionHandler {
    private static final ISporeEventBus INSTANCE;
    private static final Field instanceField;
    private static Class<? extends ISporeEventBus> eventBusClass=null;
    private static ISporeEventBus init(){
        return init(MinecraftForge.EVENT_BUS);
    }
    private static ISporeEventBus init(IEventBus eventBus) {
        Class<? extends ISporeEventBus>[] clazz=new Class[1];
        ISporeEventBus evb= BytecodeUtil.createHiddenSingletonInstance(
                clazz,
                ISporeEventBus.class,
                SporeEventBus.class,
                new Class<?>[]{IEventBus.class},
                eventBus
        );
        if(clazz[0]!=null){
            eventBusClass=clazz[0];
        }
        return evb;
    }
    private static ISporeEventBus resetEventBusClass(){
        ClassReflectionUtil.removeCachedReflectionData(SporeEventBus.class);
        if(eventBusClass!=null){
            ClassReflectionUtil.removeCachedReflectionData(eventBusClass);
        }
        Class<? extends ISporeEventBus> currentInstanceClass = INSTANCE.getClass();
        if(eventBusClass!=null&&currentInstanceClass==eventBusClass){
            return INSTANCE;
        }
        //先尝试替换成父类，再尝试new新实例
        if(!tryKlassPointer(currentInstanceClass)&&
                instanceField!=null){
            ClassUtil.setFieldValue(instanceField,(Object)null,init(INSTANCE));
        }
        return INSTANCE;
    }
    private static boolean tryKlassPointer(Class<? extends ISporeEventBus> currentInstanceClass){
        if(eventBusClass==null||!eventBusClass.isAssignableFrom(currentInstanceClass)){
            return false;
        }
        //如果被替换为没新字段子类，才可能重新设为父类
        for (Field field : ClassReflectionUtil.getDeclaredFields(currentInstanceClass)) {
            if(!Modifier.isStatic(field.getModifiers())){
                return false;
            }
        }
        KlassPointerUtil.INSTANCE.replaceClass(INSTANCE, eventBusClass,"",0,0.0f);
        return true;
    }
    public static ISporeEventBus tick(){
        return resetEventBusClass().tickMinecraftForgeEventBus();
    }
    //假装的EventBus的字段
    private boolean trackPhases;
    private EnumSet<EventPriority> phasesToTrack;
    private ConcurrentHashMap<Object, List<IEventListener>> listeners;
    private int busID;
    private IEventExceptionHandler exceptionHandler;
    private volatile boolean shutdown;
    private Class<?> baseType;
    private boolean checkTypesOnDispatch;
    private IEventListenerFactory factory;
    //自己的额外委托字段
    private final IEventBus delegate;
    public SporeEventBus(IEventBus delegate) {
        this.delegate = delegate;
        if(delegate instanceof EventBus eventBus){
            copyAllFakeFieldFromEventBus(eventBus);
        }else{
            copyAllFakeFieldFromEventBus(delegate);
        }

        this.phasesToTrack =
                resolvePhasesToTrack(delegate, this.trackPhases);
    }
    private void copyAllFakeFieldFromEventBus(EventBus eventBus){
        if(ClassUtil.getFieldValue(EventBus.class,eventBus,"trackPhases") instanceof Boolean trackPhases){
            this.trackPhases=trackPhases;
        }else{
            this.trackPhases=true;
        }
        if(ClassUtil.getFieldValue(EventBus.class,eventBus,"listeners") instanceof ConcurrentHashMap<?,?> listeners){
            this.listeners= new ConcurrentHashMap(listeners);
        }else{
            this.listeners=new ConcurrentHashMap<>();
        }
        if(ClassUtil.getFieldValue(EventBus.class,eventBus,"busID") instanceof Integer busID){
            this.busID= busID;
        }else{
            this.busID=0;
        }
        if(ClassUtil.getFieldValue(EventBus.class,eventBus,"exceptionHandler") instanceof IEventExceptionHandler exceptionHandler){
            this.exceptionHandler= exceptionHandler;
        }else{
            this.exceptionHandler=this;
        }
        if(ClassUtil.getFieldValue(EventBus.class,eventBus,"shutdown") instanceof Boolean shutdown){
            this.shutdown= shutdown;
        }else{
            this.shutdown=false;
        }
        if(ClassUtil.getFieldValue(EventBus.class,eventBus,"baseType") instanceof Class<?> baseType){
            this.baseType= baseType;
        }else{
            this.baseType=Event.class;
        }
        if(ClassUtil.getFieldValue(EventBus.class,eventBus,"checkTypesOnDispatch") instanceof Boolean checkTypesOnDispatch){
            this.checkTypesOnDispatch= checkTypesOnDispatch;
        }else{
            this.checkTypesOnDispatch=Boolean.parseBoolean(System.getProperty("eventbus.checkTypesOnDispatch", "false"));;
        }
        if(ClassUtil.getFieldValue(EventBus.class,eventBus,"factory") instanceof IEventListenerFactory factory){
            this.factory= factory;
        }else{
            this.factory=new ClassLoaderFactory();
        }
    }
    private void copyAllFakeFieldFromEventBus(IEventBus eventBus){
        if(ClassUtil.getFieldValueFromHierarchy(eventBus,"trackPhases") instanceof Boolean trackPhases){
            this.trackPhases=trackPhases;
        }else{
            this.trackPhases=true;
        }

        if(ClassUtil.getFieldValueFromHierarchy(eventBus,"listeners") instanceof ConcurrentHashMap<?,?> listeners){
            this.listeners= new ConcurrentHashMap(listeners);
        }else{
            this.listeners=new ConcurrentHashMap<>();
        }
        if(ClassUtil.getFieldValueFromHierarchy(eventBus,"busID") instanceof Integer busID){
            this.busID= busID;
        }else{
            this.busID=0;
        }
        if(ClassUtil.getFieldValueFromHierarchy(eventBus,"exceptionHandler") instanceof IEventExceptionHandler exceptionHandler){
            this.exceptionHandler= exceptionHandler;
        }else{
            this.exceptionHandler=this;
        }
        if(ClassUtil.getFieldValueFromHierarchy(eventBus,"shutdown") instanceof Boolean shutdown){
            this.shutdown= shutdown;
        }else{
            this.shutdown=false;
        }
        if(ClassUtil.getFieldValueFromHierarchy(eventBus,"baseType") instanceof Class<?> baseType){
            this.baseType= baseType;
        }else{
            this.baseType=Event.class;
        }
        if(ClassUtil.getFieldValueFromHierarchy(eventBus,"checkTypesOnDispatch") instanceof Boolean checkTypesOnDispatch){
            this.checkTypesOnDispatch= checkTypesOnDispatch;
        }else{
            this.checkTypesOnDispatch=Boolean.parseBoolean(System.getProperty("eventbus.checkTypesOnDispatch", "false"));;
        }
        if(ClassUtil.getFieldValueFromHierarchy(eventBus,"factory") instanceof IEventListenerFactory factory){
            this.factory= factory;
        }else{
            this.factory=new ClassLoaderFactory();
        }
    }
    private Field findPhasesToTrackField(
            IEventBus eventBus) {

        if (eventBus == null) {
            return null;
        }

        Class<?> type = eventBus instanceof EventBus
                ? EventBus.class
                : eventBus.getClass();

        while (type != null) {
            try {
                for (Field field :
                        ClassReflectionUtil.getDeclaredFields(type)) {

                    if (!"phasesToTrack".equals(field.getName())) {
                        continue;
                    }

                    if (Modifier.isStatic(field.getModifiers())) {
                        continue;
                    }

                    if (!EnumSet.class.isAssignableFrom(field.getType())) {
                        continue;
                    }

                    return field;
                }
            } catch (RuntimeException failure) {
                LogUtil.errorf(
                        "failed to enumerate EventBus fields in %s, %s",
                        type.getName(),
                        failure.getMessage()
                );
                return null;
            }

            type = type.getSuperclass();
        }

        return null;
    }
    private EnumSet<EventPriority> resolvePhasesToTrack(
            IEventBus eventBus,
            boolean trackPhases) {

        if (!trackPhases) {
            return EnumSet.noneOf(EventPriority.class);
        }

        Field field = findPhasesToTrackField(eventBus);

        if (field != null) {
            try {
                if (!field.trySetAccessible()) {
                    return EnumSet.allOf(EventPriority.class);
                }

                Object value = field.get(eventBus);

                if (value instanceof EnumSet<?> source) {
                    EnumSet<EventPriority> result =
                            EnumSet.noneOf(EventPriority.class);

                    for (Object phase : source) {
                        if (!(phase instanceof EventPriority priority)) {
                            return EnumSet.allOf(EventPriority.class);
                        }

                        result.add(priority);
                    }

                    return result;
                }
            } catch (IllegalAccessException | RuntimeException failure) {
                LogUtil.errorf(
                        "failed to read phasesToTrack, %s",
                        failure.getMessage()
                );
            }
        }

        return EnumSet.allOf(EventPriority.class);
    }
    @Override
    public ISporeEventBus tickMinecraftForgeEventBus() {
        if(MinecraftForge.EVENT_BUS.getClass()!=eventBusClass){
            MinecraftForge.EVENT_BUS=this;
        }
        return this;
    }

    @Override
    public void addSelfListener() {
        MinecraftForge.EVENT_BUS.addListener(EventPriority.HIGHEST,this);
    }

    @Override
    public void register(Object o) {
        delegate.register(o);
    }

    @Override
    public <T extends Event> void addListener(Consumer<T> consumer) {
        delegate.addListener(consumer);
    }

    @Override
    public <T extends Event> void addListener(EventPriority eventPriority, Consumer<T> consumer) {
        delegate.addListener(eventPriority,consumer);
    }

    @Override
    public <T extends Event> void addListener(EventPriority eventPriority, boolean b, Consumer<T> consumer) {
        delegate.addListener(eventPriority,b,consumer);
    }

    @Override
    public <T extends Event> void addListener(EventPriority eventPriority, boolean b, Class<T> aClass, Consumer<T> consumer) {
        delegate.addListener(eventPriority,b,aClass,consumer);
    }

    @Override
    public <T extends GenericEvent<? extends F>, F> void addGenericListener(Class<F> aClass, Consumer<T> consumer) {
        delegate.addGenericListener(aClass,consumer);
    }

    @Override
    public <T extends GenericEvent<? extends F>, F> void addGenericListener(Class<F> aClass, EventPriority eventPriority, Consumer<T> consumer) {
        delegate.addGenericListener(aClass,eventPriority,consumer);
    }

    @Override
    public <T extends GenericEvent<? extends F>, F> void addGenericListener(Class<F> aClass, EventPriority eventPriority, boolean b, Consumer<T> consumer) {
        delegate.addGenericListener(aClass,eventPriority,b,consumer);
    }

    @Override
    public <T extends GenericEvent<? extends F>, F> void addGenericListener(Class<F> aClass, EventPriority eventPriority, boolean b, Class<T> aClass1, Consumer<T> consumer) {
        delegate.addGenericListener(aClass,eventPriority,b,aClass1,consumer);
    }

    @Override
    public void unregister(Object o) {
        delegate.unregister(o);
    }

    @Override
    public boolean post(Event event) {
        return this.post(event,this);
    }
    private boolean sporeSRPBlockDeafPlayerEvent(Player player){
        return player!=null&&
                ModList.get().isLoaded("sporesrp")&&
                EntityHeealuthManager.INSTANCE.rawIsDeeadfOrDyaging(player);
    }
    @Override
    public boolean post(Event event, IEventBusInvokeDispatcher wrapper) {
        if(event instanceof EntityEvent entityEvent&&!(entityEvent instanceof ItemTooltipEvent)&&entityEvent.getEntity()!=null&&SimpleRemoveUtil.INSTANCE.checkIsRemovedAndUpdate(entityEvent.getEntity())){
            return true;
        }
        if(event instanceof PlayerEvent playerEvent&& LivingEntityHealthLifecycleWrapperUtil.INSTANCE.isPlayerTrueDeeafd(playerEvent.getEntity())){
            LivingEntityHealthLifecycleWrapperUtil.INSTANCE.slayPlayer(playerEvent.getEntity());
            return true;
        }
        if(event instanceof TickEvent.ClientTickEvent||event instanceof ScreenEvent) {
            Player player = Minecraft.getInstance().player;
            if(sporeSRPBlockDeafPlayerEvent(player)){
                return false;
            }
        }
        if(event instanceof TickEvent.PlayerTickEvent e2){
            Player player = e2.player;
            if(sporeSRPBlockDeafPlayerEvent(player)){
                return false;
            }
        }
        if(event instanceof MobEffectEvent.Applicable applicable){
            MobEffectInstance effectInstance = applicable.getEffectInstance();
            if(SporeEffectsUtil.INSTANCE.checkEffect(applicable.getEffectInstance())) {
                //禁止原版的addEffect，执行自己的
                applicable.setResult(Event.Result.DENY);
                SporeEffectsUtil.INSTANCE.forceAddEffect(applicable.getEntity(), effectInstance, null);
                return true;
            }
        }
        if(event instanceof MobEffectEvent.Remove removeEffect) {
            MobEffectInstance effectInstance = removeEffect.getEffectInstance();
            if (SporeEffectsUtil.INSTANCE.checkEffect(effectInstance)) {
                //禁止移除禁疗效果
                if (!(removeEffect.getEntity() instanceof Player player &&
                        EntityHeealuthManager.INSTANCE.isSpectatorOrCreative(player))) {
                    return true;
                }
                //允许创造玩家移除效果，checkEffect已经保证了effectInstance不为Null
                SporeEffectsUtil.INSTANCE.removeEffect(player,effectInstance.getEffect());
            }
        }
        if(SimpleRemoveUtil.INSTANCE.renderCleared()&&(
                event instanceof RenderLevelStageEvent||
                event instanceof RenderGuiEvent ||
                event instanceof RenderGuiOverlayEvent ||
                event instanceof ScreenEvent
                )){
            return false;
        }
        return delegate.post(event, wrapper);
    }

    @Override
    public void shutdown() {

    }

    @Override
    public void start() {
        delegate.start();
    }

    @Override
    public void invoke(IEventListener listener, Event event) {
        try {
            listener.invoke(event);
        }catch (Throwable ignored){}
    }

    @Override
    public void accept(TickEvent tickEvent) {
        if(!(tickEvent instanceof TickEvent.ClientTickEvent)&&!(tickEvent instanceof TickEvent.ServerTickEvent)){
            return;
        }
        SporeEntityHeeaafastthManager.INSTANCE.tick();
        EntityHeealuthManager.INSTANCE.tick();
        if(tickEvent instanceof TickEvent.ServerTickEvent serverTickEvent){
            SimpleRemoveUtil.INSTANCE.tickServer();
            for (ServerLevel level : serverTickEvent.getServer().getAllLevels()) {
                PersistentEntitySectionManager<? extends EntityAccess> manager=level.entityManager;
                if(manager.sectionStorage.getClass()==SporeEntitySectionStorage.entitySectionStorageClass) {
                    continue;
                }
                KlassPointerUtil.INSTANCE.replaceClass(manager.sectionStorage, SporeEntitySectionStorage.entitySectionStorageClass, "", 0, 0.0f);
            }
            if(serverTickEvent.phase==TickEvent.ServerTickEvent.Phase.START){
                EntityInvulCheckTaskManager.INSTANCE.preServerTick();
                return;
            }
            EntityInvulCheckTaskManager.INSTANCE.postServerTick();
            return;
        }
        SimpleRemoveUtil.INSTANCE.tickClient();
        ClientLevel level=Minecraft.getInstance().level;
        if(level==null){
            return;
        }
        TransientEntitySectionManager<? extends EntityAccess> manager = level.entityStorage;
        if(manager.sectionStorage.getClass()==SporeEntitySectionStorage.entitySectionStorageClass) {
            return;
        }
        KlassPointerUtil.INSTANCE.replaceClass(manager.sectionStorage, SporeEntitySectionStorage.entitySectionStorageClass,"",0,0.0f);
    }

    @Override
    public void handleException(IEventBus iEventBus, Event event, IEventListener[] iEventListeners, int i, Throwable throwable) {

    }
    static{
        ClassReflectionUtil.removeCachedReflectionData(SporeEventBus.class);
        Field instanceField1;
        INSTANCE=init();
        if(eventBusClass!=null){
            ClassReflectionUtil.removeCachedReflectionData(eventBusClass);
        }
        try {
            instanceField1 =ClassReflectionUtil.getDeclaredField(SporeEventBus.class,"INSTANCE");
        } catch (NoSuchFieldException e) {
            instanceField1 =null;
        }
        instanceField = instanceField1;
    }
}
