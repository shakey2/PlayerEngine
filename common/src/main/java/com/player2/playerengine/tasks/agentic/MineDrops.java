package com.player2.playerengine.tasks.agentic;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.mojang.serialization.JsonOps;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.function.Function;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.TagKey;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.storage.loot.LootTable;

/** What a block can leave behind when it is mined, whatever the tool: iron ore gives raw iron or, with Silk Touch, itself. */
public final class MineDrops {
    private static final int MAX_TABLES_DEEP = 3;

    private MineDrops() {}

    /** The items that the block's loot table names. A block without one counts as its own drop. */
    public static Set<Item> of(ServerLevel level, Block block) {
        Set<Item> items = new LinkedHashSet<>();
        MinecraftServer server = level == null ? null : level.getServer();
        if (server != null) {
            try {
                items.addAll(namedIn(table(server, block.getLootTable().location()), id -> table(server, id)));
            } catch (RuntimeException unreadable) {
                items.clear();
            }
        }
        if (items.isEmpty() && block.asItem() != Items.AIR) items.add(block.asItem());
        return items;
    }

    /** The items in a loot table's JSON. {@code tables} gives the tables it refers to. */
    static Set<Item> namedIn(JsonElement table, Function<ResourceLocation, JsonElement> tables) {
        Set<Item> items = new LinkedHashSet<>();
        addTable(table, tables, items, 0);
        return items;
    }

    private static void addTable(JsonElement table, Function<ResourceLocation, JsonElement> tables, Set<Item> items, int depth) {
        if (table == null || !table.isJsonObject() || depth > MAX_TABLES_DEEP) return;
        for (JsonElement pool : array(table.getAsJsonObject(), "pools")) {
            addEntries(array(pool.getAsJsonObject(), "entries"), tables, items, depth);
        }
    }

    private static void addEntries(JsonArray entries, Function<ResourceLocation, JsonElement> tables, Set<Item> items, int depth) {
        for (JsonElement element : entries) {
            JsonObject entry = element.getAsJsonObject();
            addEntries(array(entry, "children"), tables, items, depth);
            String type = text(entry, "type");
            if (type == null) continue;
            String name = text(entry, "name");
            switch (type.startsWith("minecraft:") ? type.substring("minecraft:".length()) : type) {
                case "item" -> BuiltInRegistries.ITEM.getOptional(ResourceLocation.tryParse(name)).ifPresent(items::add);
                case "tag" -> BuiltInRegistries.ITEM.getTagOrEmpty(TagKey.create(Registries.ITEM, ResourceLocation.tryParse(name)))
                        .forEach(item -> items.add(item.value()));
                case "loot_table" -> {
                    // 1.21 calls it "value", and it can be a whole table.
                    JsonElement value = entry.has("value") ? entry.get("value") : entry.get("name");
                    addTable(value != null && value.isJsonPrimitive()
                            ? tables.apply(ResourceLocation.tryParse(value.getAsString())) : value, tables, items, depth + 1);
                }
                default -> { }
            }
        }
    }

    private static JsonArray array(JsonObject object, String name) {
        return object.has(name) && object.get(name).isJsonArray() ? object.getAsJsonArray(name) : new JsonArray();
    }

    private static String text(JsonObject object, String name) {
        return object.has(name) && object.get(name).isJsonPrimitive() ? object.get(name).getAsString() : null;
    }

    private static JsonElement table(MinecraftServer server, ResourceLocation id) {
        LootTable table = server.reloadableRegistries().getLootTable(ResourceKey.create(Registries.LOOT_TABLE, id));
        var ops = server.reloadableRegistries().get().createSerializationContext(JsonOps.INSTANCE);
        return LootTable.DIRECT_CODEC.encodeStart(ops, table).resultOrPartial(problem -> {}).orElse(null);
    }
}
