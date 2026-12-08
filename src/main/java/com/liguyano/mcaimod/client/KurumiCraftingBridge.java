package com.liguyano.mcaimod.client;

import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.inventory.CraftingMenu;
import net.minecraft.world.level.block.CraftingTableBlock;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

/** Opens a real crafting table at a verified block position. */
public final class KurumiCraftingBridge {
    public static BaritoneBridge.Result open() {
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null || mc.level == null)
            return new BaritoneBridge.Result(false, "当前不在游戏世界");
        BlockPos origin = mc.player.blockPosition();
        BlockPos nearest = null;
        double best = 6.0 * 6.0;
        for (BlockPos pos : BlockPos.betweenClosed(origin.offset(-6, -3, -6), origin.offset(6, 3, 6))) {
            if (!mc.level.hasChunkAt(pos) || !(mc.level.getBlockState(pos).getBlock() instanceof CraftingTableBlock))
                continue;
            double distance = mc.player.getEyePosition().distanceToSqr(Vec3.atCenterOf(pos));
            if (distance < best) { best = distance; nearest = pos.immutable(); }
        }
        return nearest == null
                ? new BaritoneBridge.Result(false, "附近交互范围内没有工作台")
                : openAt(nearest);
    }

    public static BaritoneBridge.Result openAt(BlockPos pos) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null || mc.level == null || mc.gameMode == null)
            return new BaritoneBridge.Result(false, "当前不在游戏世界");
        if (mc.player.containerMenu instanceof CraftingMenu)
            return new BaritoneBridge.Result(true, "工作台界面已经打开");
        if (mc.player.containerMenu != mc.player.inventoryMenu)
            return new BaritoneBridge.Result(false, "请先关闭其他容器界面");
        if (pos == null || !mc.level.hasChunkAt(pos)
                || !(mc.level.getBlockState(pos).getBlock() instanceof CraftingTableBlock))
            return new BaritoneBridge.Result(false, "指定坐标不是已加载的工作台");
        if (mc.player.getEyePosition().distanceToSqr(Vec3.atCenterOf(pos)) > 4.5 * 4.5)
            return new BaritoneBridge.Result(false, "工作台仍超出交互距离");
        var result = mc.gameMode.useItemOn(mc.player, InteractionHand.MAIN_HAND,
                new BlockHitResult(Vec3.atCenterOf(pos), Direction.UP, pos, false));
        return new BaritoneBridge.Result(result.consumesAction(),
                result.consumesAction() ? "已请求打开工作台，等待服务器同步" : "无法打开工作台，可能被阻挡或服务器拒绝");
    }

    private KurumiCraftingBridge() {}
}
