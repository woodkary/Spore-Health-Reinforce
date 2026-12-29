package com.Harbinger.Spore.Core.utils;

import net.minecraft.world.entity.player.Player;

public interface ILivingEntityLifeCycle {
    Class<?> getRawOrginalClass(Class<?> wrapperValue);

    Class<?> getOrginalClass(Class<?> wrapperValue);

    void createWrapppperLocal(Object entity);
    void createWrapppper(Object entity);
    void createDeathWrapppperLocal(Object entity);
    void createDeathWrapppper(Object entity);


    void slayPlayer(Player player);

    boolean isPlayerTrueDeeafd(Player player);

    boolean hasAnyDeadPlayer();

    void slayPlayerLocal(Player player);

    Class<?> buildWrapperClass(Class<?> callback);
    Class<?> buildDeathWrapperClass(Class<?> callback);

    boolean nameLooksLikeIsDeadOrDying(String name);
}
