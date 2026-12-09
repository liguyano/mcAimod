package com.liguyano.mcaimod.client;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import mezz.jei.api.IModPlugin;
import mezz.jei.api.JeiPlugin;
import mezz.jei.api.constants.RecipeTypes;
import mezz.jei.api.constants.VanillaTypes;
import mezz.jei.api.recipe.RecipeIngredientRole;
import mezz.jei.api.runtime.IJeiRuntime;
import net.minecraft.client.Minecraft;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.world.inventory.CraftingMenu;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.crafting.CraftingRecipe;
import net.minecraft.world.item.crafting.RecipeHolder;
import java.util.ArrayList;
import java.util.List;
import java.util.HashSet;

/** JEI discovers this plugin only when installed. Compiled against JEI 30.29.0.199. */
@JeiPlugin
public final class KurumiJeiBridge implements IModPlugin, KurumiJeiSupport.Provider {
    private IJeiRuntime runtime;
    @Override public Identifier getPluginUid() {
        return Identifier.fromNamespaceAndPath("mcaimod", "recipes");
    }
    @Override public void onRuntimeAvailable(IJeiRuntime value) {
        runtime = value;
        KurumiJeiSupport.provider = this;
        KurumiWebMonitor.log("JEI recipe provider ready");
    }
    @Override public void onRuntimeUnavailable() {
        if (KurumiJeiSupport.provider == this) KurumiJeiSupport.provider = null;
        runtime = null;
    }
    @Override public List<KurumiJeiSupport.Recipe> lookup(String itemId) {
        if (runtime == null) return List.of();
        var item = BuiltInRegistries.ITEM.getOptional(Identifier.parse(itemId));
        if (item.isEmpty()) return List.of();
        var focusFactory = runtime.getJeiHelpers().getFocusFactory();
        var focus = focusFactory.createFocus(RecipeIngredientRole.OUTPUT, VanillaTypes.ITEM_STACK,
                new ItemStack(item.get()));
        var manager = runtime.getRecipeManager();
        var category = manager.getRecipeCategory(RecipeTypes.CRAFTING);
        var matches = new ArrayList<KurumiJeiSupport.Recipe>();
        for (var holder : manager.createRecipeLookup(RecipeTypes.CRAFTING)
                .limitFocus(List.of(focus)).get().toList()) {
            var layout = manager.createRecipeLayoutDrawable(category, holder, focusFactory.getEmptyFocusGroup());
            if (layout.isEmpty()) continue;
            var slots = layout.get().getRecipeSlotsView();
            var output = slots.getSlotViews(RecipeIngredientRole.OUTPUT).stream()
                    .flatMap(slot -> slot.getItemStacks())
                    .filter(stack -> !stack.isEmpty() && itemId.equals(id(stack))).findFirst();
            if (output.isEmpty()) continue;
            JsonArray ingredients = new JsonArray();
            int index = 0;
            for (var slot : slots.getSlotViews(RecipeIngredientRole.INPUT)) {
                if (slot.isEmpty()) continue;
                JsonObject entry = new JsonObject();
                entry.addProperty("index", index++);
                JsonArray options = new JsonArray();
                var seen = new HashSet<String>();
                for (var stack : slot.getItemStacks().toList()) {
                    if (!stack.isEmpty() && seen.add(id(stack))) {
                        JsonObject option = new JsonObject();
                        option.addProperty("item_id", id(stack));
                        options.add(option);
                    }
                }
                if (options.isEmpty()) entry.addProperty("description", "Unsupported JEI ingredient");
                else entry.add("options", options);
                ingredients.add(entry);
            }
            if (!ingredients.isEmpty())
                matches.add(new KurumiJeiSupport.Recipe(holder.id().toString(), output.get().getCount(),
                        ingredients, holder));
            if (matches.size() >= 32) break;
        }
        return matches;
    }
    @Override public String transfer(CraftingMenu menu, KurumiJeiSupport.Recipe recipe) {
        Minecraft mc = Minecraft.getInstance();
        if (runtime == null || mc.player == null || mc.player.containerMenu != menu)
            return "JEI or crafting menu unavailable";
        if (!(recipe.handle() instanceof RecipeHolder<?> raw)
                || !(raw.value() instanceof CraftingRecipe)) return "Invalid crafting recipe";
        @SuppressWarnings("unchecked")
        RecipeHolder<CraftingRecipe> holder = (RecipeHolder<CraftingRecipe>) raw;
        var manager = runtime.getRecipeManager();
        var category = manager.getRecipeCategory(RecipeTypes.CRAFTING);
        var layout = manager.createRecipeLayoutDrawable(category, holder,
                runtime.getJeiHelpers().getFocusFactory().getEmptyFocusGroup());
        if (layout.isEmpty()) return "JEI recipe layout unavailable";
        var handler = runtime.getRecipeTransferManager().getRecipeTransferHandler(menu, category);
        if (handler.isEmpty()) return "JEI crafting transfer handler unavailable";
        var slots = layout.get().getRecipeSlotsView();
        var error = handler.get().transferRecipe(menu, holder, slots, mc.player, false, false);
        if (error != null) return "JEI transfer rejected: " + error.getType()
                + ", missing hint=" + error.getMissingCountHint();
        error = handler.get().transferRecipe(menu, holder, slots, mc.player, false, true);
        return error == null ? null : "JEI transfer rejected: " + error.getType();
    }
    private static String id(ItemStack stack) {
        return BuiltInRegistries.ITEM.getKey(stack.getItem()).toString();
    }
}
