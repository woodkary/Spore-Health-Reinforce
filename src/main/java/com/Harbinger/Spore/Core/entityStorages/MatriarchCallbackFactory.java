package com.Harbinger.Spore.Core.entityStorages;

import com.Harbinger.Spore.Core.utils.BytecodeUtil;
import com.Harbinger.Spore.Core.utils.LogUtil;
import com.Harbinger.Spore.Core.utils.MethodHandleUtil;
import com.Harbinger.Spore.Sentities.Matriarch.Matriarch;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.level.entity.*;

public final class MatriarchCallbackFactory implements ICallbackFactory {
    public static final ICallbackFactory INSTANCE=BytecodeUtil.createHiddenSingletonInstance(
            ICallbackFactory.class,
            MatriarchCallbackFactory.class
    );
    @Override
    public EntityInLevelCallback newInstance(Matriarch matriarch, EntityInLevelCallback callback){
        if(matriarch.level instanceof ServerLevel sl&&callback instanceof PersistentEntitySectionManager.Callback sCallback){
            return server(matriarch,sl,sCallback);
        }else if(matriarch.level instanceof ClientLevel client&&callback instanceof TransientEntitySectionManager.Callback cCallback){
            return client(matriarch,client,cCallback);
        }
        return MatriarchEntityInLevelCallback.newInstance(matriarch,callback);
    }
    private <T extends EntityAccess> EntityInLevelCallback server(T entity,ServerLevel level,PersistentEntitySectionManager<T>.Callback callback){
        MatriarchServerEntityCallback.constructor=MethodHandleUtil.INSTANCE.ensureConstructor(
                null,
                MatriarchServerEntityCallback.callbackClass,
                MatriarchServerEntityCallback.class,
                PersistentEntitySectionManager.class,
                EntityAccess.class,
                long.class,
                EntitySection.class
        );
        if(MatriarchServerEntityCallback.constructor!=null){
            try{
                return (EntityInLevelCallback) MatriarchServerEntityCallback.constructor.invoke(level.entityManager,entity,callback.currentSectionKey,callback.currentSection);
            } catch (Throwable e) {
                LogUtil.errorf("failed to new ServerEntityCallback,%s",e.getMessage());
            }
        }
        return new MatriarchServerEntityCallback<>((PersistentEntitySectionManager<T>)level.entityManager,entity,callback.currentSectionKey,callback.currentSection);
    }
    private <T extends EntityAccess> EntityInLevelCallback client(T entity, ClientLevel level, TransientEntitySectionManager<T>.Callback callback){
        MatriarchClientEntityCallback.constructor=MethodHandleUtil.INSTANCE.ensureConstructor(
                MatriarchClientEntityCallback.constructor,
                MatriarchClientEntityCallback.callbackClass,
                MatriarchClientEntityCallback.class,
                TransientEntitySectionManager.class,
                EntityAccess.class,
                long.class,
                EntitySection.class
        );
        if(MatriarchClientEntityCallback.constructor!=null){
            try{
                return (EntityInLevelCallback) MatriarchClientEntityCallback.constructor.invoke(level.entityStorage,entity,callback.currentSectionKey,callback.currentSection);
            }catch (Throwable e) {
                LogUtil.errorf("failed to new ClientEntityCallback,%s",e.getMessage());
            }
        }
        return new MatriarchClientEntityCallback<>((TransientEntitySectionManager<T>)level.entityStorage,entity,callback.currentSectionKey,callback.currentSection);
    }
}
