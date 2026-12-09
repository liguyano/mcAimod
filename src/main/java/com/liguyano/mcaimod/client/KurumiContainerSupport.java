package com.liguyano.mcaimod.client;

import net.minecraft.client.Minecraft;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.core.registries.BuiltInRegistries;

/** Whitelist of vanilla storage blocks supported by Kurumi's container routines. */
final class KurumiContainerSupport {
    enum Kind { CHEST, COPPER_CHEST, ENDER_CHEST, SHULKER_BOX, OTHER }

    static Kind kind(BlockState state) {
        var key = BuiltInRegistries.BLOCK.getKey(state.getBlock());
        if (key == null || !"minecraft".equals(key.getNamespace())) return Kind.OTHER;
        String id = key.getPath();
        if (id.equals("ender_chest")) return Kind.ENDER_CHEST;
        if (id.equals("shulker_box") || id.endsWith("_shulker_box")) return Kind.SHULKER_BOX;
        if (id.equals("copper_chest") || id.equals("exposed_copper_chest")
                || id.equals("weathered_copper_chest") || id.equals("oxidized_copper_chest")
                || id.equals("waxed_copper_chest") || id.equals("waxed_exposed_copper_chest")
                || id.equals("waxed_weathered_copper_chest") || id.equals("waxed_oxidized_copper_chest"))
            return Kind.COPPER_CHEST;
        if (id.equals("chest") || id.equals("trapped_chest")) return Kind.CHEST;
        return Kind.OTHER;
    }
    static boolean isSupportedStorage(BlockState state) { return kind(state) != Kind.OTHER; }
    static String displayName(Kind kind) {
        return switch (kind) {
            case CHEST -> "普通箱子";
            case COPPER_CHEST -> "铜箱子";
            case ENDER_CHEST -> "末影箱";
            case SHULKER_BOX -> "潜影盒";
            default -> "未知容器";
        };
    }
    static boolean isStorageMenu(Minecraft mc, AbstractContainerMenu menu) {
        return mc.player != null && menu != null && menu != mc.player.inventoryMenu
                && menu.slots.size() > 36;
    }
    static int storageSlotCount(AbstractContainerMenu menu) {
        return Math.max(0, menu.slots.size() - 36);
    }
    private KurumiContainerSupport() {}
}
