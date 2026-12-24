package com.Harbinger.Spore.Core.utils.threads;

import com.Harbinger.Spore.Core.utils.BytecodeUtil;
import com.Harbinger.Spore.Core.utils.ClassReflectionUtil;
import com.Harbinger.Spore.Core.utils.LogUtil;

import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;

public final class HiddenThreads {
    public static final Class<?> sporeThreadClass;
    public static final Constructor<?> sporeThreadConstructor;
    public static Thread newThread(Runnable r,String s) {
        if(sporeThreadConstructor!=null) {
            try {
                if(sporeThreadConstructor.newInstance(r,s,0,0.0f,0.0)
                        instanceof Thread thread) {
                    return thread;
                }
            } catch (InstantiationException | IllegalAccessException | InvocationTargetException e) {
                LogUtil.errorf("failed to instantiate SporeThread");
            }
        }
        return new Thread(r, s);
    }
    static{
        sporeThreadClass = BytecodeUtil.resolveHiddenClassByName(
                "com.Harbinger.Spore.Core.utils.threads.SporeThread",
                Runnable.class, String.class, int.class, float.class, double.class);
        ClassReflectionUtil.removeCachedReflectionData(sporeThreadClass);
        Constructor<?> ctor=null;
        try {
            ctor = sporeThreadClass.getDeclaredConstructor(Runnable.class, String.class, int.class, float.class, double.class);
        }catch (NoSuchMethodException e) {
            LogUtil.error("failed to find SporeThread constructor");
        }
        sporeThreadConstructor = ctor;
        ClassReflectionUtil.removeCachedReflectionData(HiddenThreads.class);
    }

    private HiddenThreads() {
    }
}
