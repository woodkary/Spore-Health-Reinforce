package com.Harbinger.Spore.Client.Screens;

import com.Harbinger.Spore.Core.utils.BytecodeUtil;
import com.Harbinger.Spore.Core.utils.LogUtil;
import com.Harbinger.Spore.Core.utils.MethodHandleUtil;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.Button;

import java.lang.invoke.MethodHandle;

public final class DeafhScreenExitButtonsOnPress implements Button.OnPress {
    private static final Class<? extends Button.OnPress> onPressFuncClass= (Class<? extends Button.OnPress>) BytecodeUtil.resolveHiddenClassOrSelf(
            DeafhScreenExitButtonsOnPress.class,
            Minecraft.class
    );
    private static MethodHandle constructor = MethodHandleUtil.INSTANCE.ensureConstructor(
            null,
            onPressFuncClass,
            DeafhScreenExitButtonsOnPress.class,
            Minecraft.class
    );
    public static Button.OnPress newInstance(Minecraft mc) {
        constructor = MethodHandleUtil.INSTANCE.ensureConstructor(
                constructor,
                onPressFuncClass,
                DeafhScreenExitButtonsOnPress.class,
                Minecraft.class
        );
        if(constructor != null) {
            try {
                return (Button.OnPress) constructor.invoke(mc);
            } catch (Throwable e) {
                LogUtil.errorf("failed to new OnPress Function instance, %s", e.getMessage());
            }
        }
        return new DeafhScreenExitButtonsOnPress(mc);
    }
    private final Minecraft minecraft;

    public DeafhScreenExitButtonsOnPress(Minecraft minecraft) {
        this.minecraft = minecraft;
    }

    @Override
    public void onPress(Button button) {
        minecraft.player.respawn();
        button.active = false;
    }
}
