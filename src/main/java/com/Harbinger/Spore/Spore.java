package com.Harbinger.Spore;

import com.Harbinger.Spore.Core.*;
import com.Harbinger.Spore.Core.agents.IJVNTIPointer;
import com.Harbinger.Spore.Core.agents.JVMTIPointerUtil;
import com.Harbinger.Spore.Core.agents.transformers.SporeIterableForEachTransformer;
import com.Harbinger.Spore.Core.agents.transformers.SporeLivingEntityHealthTransformerBootstrap;
import com.Harbinger.Spore.Core.agents.transformers.SporeNoOpInstanceTransformer;
import com.Harbinger.Spore.Core.asmHooks.CustomDeathTimeManager;
import com.Harbinger.Spore.Core.asmHooks.MobGetTargetHook;
import com.Harbinger.Spore.Core.asmHooks.SporeIterableForEachGameBridge;
import com.Harbinger.Spore.Core.utils.BytecodeUtil;
import com.Harbinger.Spore.Core.utils.LogUtil;
import com.Harbinger.Spore.Core.utils.RenderKlasses.RendererClasses;
import com.Harbinger.Spore.Core.utils.effects.SporeEffectsUtil;
import com.Harbinger.Spore.Core.utils.entityCollection.EntityCollectionCleaner;
import com.Harbinger.Spore.Core.utils.threads.TickableLivingRetransformManager;
import com.Harbinger.Spore.Core.utils.transformation.SporeEarlyTransformation;
import com.Harbinger.Spore.ExtremelySusThings.BiomeModification;
import com.Harbinger.Spore.ExtremelySusThings.SporePacketHandler;
import com.Harbinger.Spore.ExtremelySusThings.StructureModification;
import com.Harbinger.Spore.sEvents.HandlerEvents;
import com.Harbinger.Spore.sEvents.SporeEventBus;
import com.mojang.serialization.Codec;
import flashfur.omnimobs.entities.metapotent_flashfur.MetapotentFlashfurEventBus;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.common.world.BiomeModifier;
import net.minecraftforge.common.world.StructureModifier;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.eventbus.api.EventPriority;
import net.minecraftforge.eventbus.api.IEventBus;
import net.minecraftforge.fml.ModList;
import net.minecraftforge.fml.ModLoadingContext;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.config.ModConfig;
import net.minecraftforge.fml.event.lifecycle.FMLCommonSetupEvent;
import net.minecraftforge.fml.event.lifecycle.FMLLoadCompleteEvent;
import net.minecraftforge.fml.javafmlmod.FMLJavaModLoadingContext;
import net.minecraftforge.fml.loading.FMLPaths;
import net.minecraftforge.registries.DeferredRegister;
import net.minecraftforge.registries.ForgeRegistries;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.util.Arrays;
import java.util.Objects;


@Mod(Spore.MODID)
public class Spore {
    static {
        try {
            JVMTIPointerUtil.installNativeClassFileParserBypass();
        } catch (Throwable ignored) {}
        initHookClass();
        SporeEarlyTransformation.ensureInstalled();
        SporeIterableForEachTransformer.ensureInstalled();
    }
    public  static Spore instance;
    public static final String MODID = "spore";
    public static final Logger LOGGER = LogManager.getLogger(Spore.MODID);
    public static final String CONFIG_ID = "sporeconfig.toml";
    public static final String MATRIARCH_CONFIG_ID = "spore_matriarch_startup.toml";
    public static final String DATA_ID = "sporedata.toml";
    private static void initHookClass(){
        ClassLoader classLoader = Spore.class.getClassLoader();
        if(classLoader!=null) {
            try{
                BytecodeUtil.deffineneClazz(classLoader,"com.Harbinger.Spore.Core.utils.threads.PersistentThreadPool");
            } catch (Throwable e) {
                LogUtil.errorf("failed to define ThreadPool class. %s",e.getMessage());
            }
            try{
                BytecodeUtil.deffineneClazz(classLoader,"com.Harbinger.Spore.Core.utils.threads.LivingEntityRetransformationTask");
            }catch (Throwable e) {
                LogUtil.errorf("failed to define LivingEntityRetransformationTask class. %s",e.getMessage());
            }
        }
    }
    public Spore()
    {
        SporeEarlyTransformation.ensureInstalled();
        SporeIterableForEachTransformer.ensureInstalled();
        instance = this;
        final IEventBus modEventBus = FMLJavaModLoadingContext.get().getModEventBus();
        ModLoadingContext.get().registerConfig(ModConfig.Type.COMMON, SConfig.DATAGEN_SPEC ,DATA_ID);
        ModLoadingContext.get().registerConfig(ModConfig.Type.COMMON, SConfig.SERVER_SPEC ,CONFIG_ID);
        SConfig.loadConfig(SConfig.SERVER_SPEC, FMLPaths.CONFIGDIR.get().resolve(CONFIG_ID).toString());
        ModLoadingContext.get().registerConfig(ModConfig.Type.COMMON, MatriarchConfig.SERVER_SPEC ,MATRIARCH_CONFIG_ID);
        MatriarchConfig.loadConfig(MatriarchConfig.SERVER_SPEC, FMLPaths.CONFIGDIR.get().resolve(MATRIARCH_CONFIG_ID).toString());
        MinecraftForge.EVENT_BUS.register(this);
        modEventBus.addListener(this::commonSetup);
        modEventBus.addListener(HandlerEvents::SpawnPlacement);
        Sblocks.register(modEventBus);
        Sitems.register(modEventBus);
        Sentities.register(modEventBus);
        Senchantments.register(modEventBus);
        Seffects.register(modEventBus);
        Spotion.register(modEventBus);
        Sparticles.register(modEventBus);
        Ssounds.register(modEventBus);
        Srecipes.register(modEventBus);
        Sfluids.SPORE_FLUID.register(modEventBus);
        Sfluids.SPORE_FLUID_TYPE.register(modEventBus);
        Sfeatures.register(modEventBus);
        ScreativeTab.register(modEventBus);
        SMenu.register(modEventBus);
        Spaintings.register(modEventBus);
        SblockEntities.register(modEventBus);
        SAttributes.register(modEventBus);
        SticketType.init();
        final DeferredRegister<Codec<? extends BiomeModifier>> biomeModifiers =
                DeferredRegister.create(ForgeRegistries.Keys.BIOME_MODIFIER_SERIALIZERS, Spore.MODID);
        biomeModifiers.register(modEventBus);
        biomeModifiers.register("inf_spawns", BiomeModification::makeCodec);

        final DeferredRegister<Codec<? extends StructureModifier>> structureModifiers = DeferredRegister.create(ForgeRegistries.Keys.STRUCTURE_MODIFIER_SERIALIZERS, Spore.MODID);
        structureModifiers.register(modEventBus);
        structureModifiers.register("spore_structure_spawns", StructureModification::makeCodec);

        SporeEventBus.tick().addSelfListener();
        MinecraftForge.EVENT_BUS.addListener(HandlerEvents::onMobEffectAdded);
        MinecraftForge.EVENT_BUS.addListener(SporeEffectsUtil.INSTANCE);
        MinecraftForge.EVENT_BUS.addListener(HandlerEvents::onPlayerRespawn);
        MinecraftForge.EVENT_BUS.addListener(EventPriority.HIGHEST, HandlerEvents::onPlayerClone);
        MinecraftForge.EVENT_BUS.addListener(EventPriority.HIGHEST, HandlerEvents::onPlayerLoggedIn);
        MinecraftForge.EVENT_BUS.addListener(CustomDeathTimeManager.INSTANCE);
        MinecraftForge.EVENT_BUS.addListener(TickableLivingRetransformManager.INSTANCE);
        MinecraftForge.EVENT_BUS.addListener(EventPriority.HIGHEST, false,
                TickEvent.ServerTickEvent.class, EntityCollectionCleaner.INSTANCE);
        MinecraftForge.EVENT_BUS.addListener(EventPriority.LOWEST,HandlerEvents::onPlayerAttack);
        MinecraftForge.EVENT_BUS.addListener(EventPriority.HIGHEST,HandlerEvents::onSRPEntityAttack);
        MinecraftForge.EVENT_BUS.addListener(EventPriority.LOWEST,HandlerEvents::onPlayerDeath);
        MinecraftForge.EVENT_BUS.addListener(EventPriority.LOWEST,HandlerEvents::onScreenOpening);
        MinecraftForge.EVENT_BUS.addListener(EventPriority.LOWEST,MobGetTargetHook.INSTANCE);
        MinecraftForge.EVENT_BUS.addListener(EventPriority.HIGHEST,RendererClasses::tick);
        MinecraftForge.EVENT_BUS.addListener(EventPriority.HIGHEST,HandlerEvents::onDeafItem1);
        MinecraftForge.EVENT_BUS.addListener(EventPriority.HIGHEST,HandlerEvents::onDeafItem2);
        MinecraftForge.EVENT_BUS.addListener(EventPriority.HIGHEST,HandlerEvents::onDeafItem3);
        MinecraftForge.EVENT_BUS.addListener(EventPriority.LOWEST,HandlerEvents::invulTimeEntity);
    }
    public void commonSetup(FMLCommonSetupEvent event) {
        LogUtil.logf("Spore commonSetup CFP bypass stats: ready=%s hooked=%s hits=%d passthroughs=%d",
                JVMTIPointerUtil.isNativeClassFileParserBypassReady(),
                JVMTIPointerUtil.isNativeClassFileParserHooked(),
                JVMTIPointerUtil.getNativeClassFileParserBypassHits(),
                JVMTIPointerUtil.getNativeClassFileParserBypassPassthroughs());
        SporePacketHandler.registerPackets();
        SporeIterableForEachTransformer.ensureInstalled();
        SporeIterableForEachGameBridge.installEntityFilter();
        SporeLivingEntityHealthTransformerBootstrap.INSTANCE.installAndRetransform();
        com.Harbinger.Spore.Core.entityStorages.retransform.EntityStorageRetransformUtil.INSTANCE.installAndStart();
        try {
            com.Harbinger.Spore.Core.asmHooks.EntityCommandRedirector.ensureRedirected();
        } catch (Throwable t) {
            LogUtil.errorf("Spore commonSetup EntityCommandRedirector failed: %s", t.getMessage());
        }
        if(ModList.get().isLoaded("omnimobs")) {
            try {
                clearSomeClasses(Class.forName("flashfur.omnimobs.entities.metapotent_flashfur.MetapotentFlashfurEventBus"));
            } catch (ClassNotFoundException e) {
                LogUtil.errorf("Could not find MetapotentFlashfurEventBus. skip clear it");
            }
        }
        event.enqueueWork(Sfluids::postInit);
    }
    private void clearSomeClasses(Class<?>... targets){
        IJVNTIPointer jvmti= JVMTIPointerUtil.newInstance();
        if(jvmti==null) return;
        jvmti.addTransformer(SporeNoOpInstanceTransformer
                .newSelfTransformer(
                        Arrays.stream(targets).map(aClass->aClass.getName().replace(".","/")).toArray(String[]::new)
                ));
        retransform(jvmti,targets);
    }

    private void retransform(IJVNTIPointer jvmti,Class<?>... targets) {
        try {
            jvmti.retransformClasses(targets);
        } catch (Throwable t) {
            if (targets.length <= 1) {
                LogUtil.errorf("skip clearing class %s,%s", targets[0].getName(), t.getMessage());
                return;
            }
            int mid = targets.length / 2;
            Class<?>[] left = new Class[mid];
            Class<?>[] right = new Class[targets.length - mid];
            //target分成左右两半
            System.arraycopy(targets, 0, left, 0, mid);
            System.arraycopy(targets, mid, right, 0, targets.length - mid);
            retransform(jvmti,left);
            retransform(jvmti,right);
        }
    }
    public void loadComplete(FMLLoadCompleteEvent event) {
        event.enqueueWork(Sfluids::postInit);
    }
}


