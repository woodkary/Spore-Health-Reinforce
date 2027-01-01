package com.Harbinger.Spore.Core.agents.transformers.storage;

public enum StorageRole {
    MULTI_MAP("net/minecraft/util/ClassInstanceMultiMap"),
    SECTION("net/minecraft/world/level/entity/EntitySection"),
    SECTION_STORAGE("net/minecraft/world/level/entity/EntitySectionStorage"),
    LOOKUP("net/minecraft/world/level/entity/EntityLookup"),
    GETTER("net/minecraft/world/level/entity/LevelEntityGetter"),
    TICK_LIST("net/minecraft/world/level/entity/EntityTickList"),
    PERSISTENT_MANAGER("net/minecraft/world/level/entity/PersistentEntitySectionManager"),
    TRANSIENT_MANAGER("net/minecraft/world/level/entity/TransientEntitySectionManager"),
    CHUNK_MAP("net/minecraft/server/level/ChunkMap"),
    TRACKED_ENTITY("net/minecraft/server/level/ChunkMap$TrackedEntity"),
    LEVEL("net/minecraft/world/level/Level"),
    SERVER_LEVEL("net/minecraft/server/level/ServerLevel"),
    CLIENT_LEVEL("net/minecraft/client/multiplayer/ClientLevel"),
    SELECTOR("net/minecraft/commands/arguments/selector/EntitySelector"),
    ENTITY_ARGUMENT("net/minecraft/commands/arguments/EntityArgument"),
    MESSAGE_ARGUMENT_PART("net/minecraft/commands/arguments/MessageArgument$Part"),
    SCORE_HOLDER_SELECTOR_RESULT("net/minecraft/commands/arguments/ScoreHolderArgument$SelectorResult"),
    GAME_PROFILE_SELECTOR_RESULT("net/minecraft/commands/arguments/GameProfileArgument$SelectorResult"),
    ENTITY_DATA_SOURCE("net/minecraft/network/chat/contents/EntityDataSource"),
    SCORE_CONTENTS("net/minecraft/network/chat/contents/ScoreContents"),
    SELECTOR_CONTENTS("net/minecraft/network/chat/contents/SelectorContents"),
    ENTITY_LIST_COMMAND("net/minecraftforge/server/command/EntityCommand$EntityListCommand"),
    EXTERNAL_GETTER(""),
    SERVER("net/minecraft/server/MinecraftServer"),
    CLIENT("net/minecraft/client/Minecraft");

    private final String target;
    StorageRole(String target) { this.target = target; }
    public String target() { return target; }
}
