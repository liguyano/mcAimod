package com.liguyano.mcaimod.client;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.util.List;
import net.minecraft.world.inventory.CraftingMenu;

/** Optional recipe provider boundary. No JEI classes are referenced here. */
final class KurumiJeiSupport {
    interface Provider {
        List<Recipe> lookup(String itemId);
        String transfer(CraftingMenu menu, Recipe recipe);
    }
    record Recipe(String id, int outputCount, JsonArray ingredients, Object handle) {
        JsonObject describe(String itemId) {
            JsonObject info = new JsonObject();
            info.addProperty("recipe_id", id);
            info.addProperty("recipe_type", "minecraft:crafting");
            JsonObject output = new JsonObject();
            output.addProperty("item_id", itemId);
            output.addProperty("count", outputCount);
            info.add("output", output);
            info.add("ingredients", ingredients.deepCopy());
            return info;
        }
    }
    static Provider provider;
    static List<Recipe> lookup(String itemId) {
        try { return provider == null ? List.of() : provider.lookup(itemId); }
        catch (RuntimeException | LinkageError ex) {
            KurumiWebMonitor.log("JEI recipe lookup failed: " + ex);
            return List.of();
        }
    }
    static String transfer(CraftingMenu menu, Recipe recipe) {
        try { return provider == null ? "JEI runtime unavailable" : provider.transfer(menu, recipe); }
        catch (RuntimeException | LinkageError ex) { return "JEI transfer failed: " + ex; }
    }
    private KurumiJeiSupport() {}
}
