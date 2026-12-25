package com.Harbinger.Spore.Sentities.BaseEntities;

public interface CustomDeathTimeEntity {
    int getDeatTim();
    void setDeatTim(int deathTime);

    default int getMaxDeatTim() {
        return 20;
    }

    default boolean keepUprightOnDeaf() {
        return false;
    }
}
