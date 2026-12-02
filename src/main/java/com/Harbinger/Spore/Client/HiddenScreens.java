package com.Harbinger.Spore.Client;

import com.Harbinger.Spore.Core.utils.BytecodeUtil;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

public final class HiddenScreens {
    public static final Screen DEATH_SCREEN = BytecodeUtil.createInstanceByName(
            "com.Harbinger.Spore.Client.Screens.SporeDeafhScreen",
            new Class<?>[]{Component.class,boolean.class},
            Component.literal("idk what to type here."),false
    );
}
