package com.Harbinger.Spore.Sitems.BaseWeapons;

import com.Harbinger.Spore.Core.utils.BytecodeUtil;
import net.minecraft.world.item.ItemCooldowns;
import net.minecraftforge.client.extensions.common.IClientItemExtensions;

public interface IBlockableSwordItem {
    IClientItemExtensions INSTANCE = BytecodeUtil.createInstanceByName(
            "com.Harbinger.Spore.Core.utils.itemExtention.SporeTestItemExtension",
            new Class<?>[0]
    );
}
