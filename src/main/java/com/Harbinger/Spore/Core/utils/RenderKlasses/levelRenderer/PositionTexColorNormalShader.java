package com.Harbinger.Spore.Core.utils.RenderKlasses.levelRenderer;

import com.Harbinger.Spore.Core.utils.BytecodeUtil;
import com.Harbinger.Spore.Core.utils.ClassReflectionUtil;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.ShaderInstance;

import java.util.function.Supplier;

final class PositionTexColorNormalShader implements Supplier<ShaderInstance> {
    static final Class<? extends Supplier<ShaderInstance>> CLASS;
    static final Supplier<ShaderInstance> INSTANCE;
    @Override
    public ShaderInstance get() {
        return GameRenderer.getPositionTexColorNormalShader();
    }
    static{
        Class<? extends Supplier<ShaderInstance>>[] c=new Class[1];
        INSTANCE= BytecodeUtil.createHiddenSingletonInstance(
                c,
                Supplier.class,
                PositionTexColorNormalShader.class,
                new Class<?>[0]
        );
        CLASS=c[0]!=null?c[0]:PositionTexColorNormalShader.class;
        ClassReflectionUtil.removeCachedReflectionData(CLASS);
        ClassReflectionUtil.removeCachedReflectionData(PositionTexColorNormalShader.class);
    }
}
