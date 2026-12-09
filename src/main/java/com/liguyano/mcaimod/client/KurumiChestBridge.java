package com.liguyano.mcaimod.client;

import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.common.NeoForge;
import java.util.ArrayList;
import java.util.List;

/** Nearby vanilla chest interaction, followed by bounded item transfer after server opens the menu. */
public final class KurumiChestBridge {
    private record Pending(String itemId, int quantity, long startedAt) {}
    private static Pending pending;
    private static BlockPos selectedChest;
    private static BlockPos lastOpenedChest;
    private static long lastOpenedAt;
    private static int lastOpenedContainerId = -1;
    public static BlockPos selectedChest() { return selectedChest; }
    public static BaritoneBridge.Result clearTarget() {
        selectedChest = null;
        return new BaritoneBridge.Result(true, "已恢复自动选择附近箱子");
    }

    /** Pin subsequent chest commands to one exact block rather than the nearest chest. */
    public static BaritoneBridge.Result target(int x, int y, int z) {
        if (y < -64 || y > 320 || Math.abs((long)x) > 30000000 || Math.abs((long)z) > 30000000)
            return new BaritoneBridge.Result(false, "箱子坐标无效");
        selectedChest = new BlockPos(x, y, z);
        return new BaritoneBridge.Result(true, "箱子目标已设为 " + x + "," + y + "," + z);
    }

    private static final String ALL_ITEMS = "*";
    private static final String TAKE_ALL = "take:*";
    private static final String TAKE_ITEM_PREFIX = "take:";
    private static final String ALL_OF_ITEM_PREFIX = "all:";

    public static void install() {
        NeoForge.EVENT_BUS.addListener(KurumiChestBridge::onTick);
    }

    public static boolean busy() { return pending != null; }

    public static void cancel() { pending = null; }

    /** Only a single nearby chest is safe to select automatically. */
    static BlockPos uniqueCandidate(List<BlockPos> candidates) {
        return candidates.size() == 1 ? candidates.get(0) : null;
    }

    /** The first server ChestMenu may arrive before the client tick binds its container id. */
    static boolean matchesOpenedChest(BlockPos selected, BlockPos opened, int boundMenuId,
                                      int actualMenuId, long openedAt, long now) {
        return selected != null && selected.equals(opened)
                && (boundMenuId == actualMenuId
                    || boundMenuId == -1 && now >= openedAt && now - openedAt <= 5000L);
    }

    private static boolean isLoadedChest(Minecraft mc, BlockPos pos) {
        return mc.level.hasChunkAt(pos)
                && KurumiContainerSupport.isSupportedStorage(mc.level.getBlockState(pos));
    }

    public static BaritoneBridge.Result open() { return interact(null, 0); }

    public static BaritoneBridge.Result put(String itemId, int quantity) {
        if (itemId == null || !itemId.matches("[a-z0-9_.-]+:[a-z0-9_./-]{1,128}")
                || quantity < 1 || quantity > 64)
            return new BaritoneBridge.Result(false, "物品ID或数量不合法（每次1至64个）");
        return interact(itemId, quantity);
    }

    public static BaritoneBridge.Result putAll() { return interact(ALL_ITEMS, 0); }

    public static BaritoneBridge.Result takeAll() { return interact(TAKE_ALL, 0); }

    public static BaritoneBridge.Result takeItem(String itemId, int quantity) {
        if (itemId == null || !itemId.matches("[a-z0-9_.-]+:[a-z0-9_./-]{1,128}")
                || quantity < 1 || quantity > 64)
            return new BaritoneBridge.Result(false, "取物品 ID 或数量不合法");
        return interact(TAKE_ITEM_PREFIX + itemId, quantity);
    }

    public static BaritoneBridge.Result putItemAll(String itemId) {
        if (itemId == null || !itemId.matches("[a-z0-9_.-]+:[a-z0-9_./-]{1,128}"))
            return new BaritoneBridge.Result(false, "物品ID不合法");
        return interact(ALL_OF_ITEM_PREFIX + itemId, 0);
    }

    private static BaritoneBridge.Result interact(String itemId, int quantity) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null || mc.level == null || mc.gameMode == null)
            return new BaritoneBridge.Result(false, "当前不在游戏世界");
        if (pending != null)
            return new BaritoneBridge.Result(false, "上一项箱子操作尚未完成");
        if (selectedChest != null && KurumiContainerSupport.isStorageMenu(mc, mc.player.containerMenu) && (mc.player.containerMenu instanceof AbstractContainerMenu menu)
                && !matchesOpenedChest(selectedChest, lastOpenedChest, lastOpenedContainerId,
                        menu.containerId, lastOpenedAt, System.currentTimeMillis())) {
            mc.player.closeContainer();
            KurumiWebMonitor.log("当前打开的箱子与指定目标无法匹配，已自动关闭旧容器并准备重开目标箱子");
            if (mc.player.containerMenu != mc.player.inventoryMenu)
                return new BaritoneBridge.Result(false, "旧容器尚未关闭，稍后重试开箱");
        } else if (KurumiContainerSupport.isStorageMenu(mc, mc.player.containerMenu)
                && mc.player.containerMenu instanceof AbstractContainerMenu menu
                && lastOpenedContainerId == -1 && lastOpenedChest != null) {
            lastOpenedContainerId = menu.containerId;
        }
        if (itemId != null && !ALL_ITEMS.equals(itemId) && !TAKE_ALL.equals(itemId) && !itemId.startsWith(TAKE_ITEM_PREFIX)) {
            String matchId = itemId.startsWith(ALL_OF_ITEM_PREFIX) ? itemId.substring(ALL_OF_ITEM_PREFIX.length()) : itemId;
            int count = 0;
            for (int i = 0; i < 36; i++) {
                var stack = mc.player.getInventory().getItem(i);
                if (!stack.isEmpty() && matchId.equals(BuiltInRegistries.ITEM.getKey(stack.getItem()).toString()))
                    count += stack.getCount();
            }
            if (count < quantity || itemId.startsWith(ALL_OF_ITEM_PREFIX) && count == 0)
                return new BaritoneBridge.Result(false, "背包中 " + itemId + " 数量不足，需要" + quantity + "个，现有" + count + "个");
        }
        if (KurumiContainerSupport.isStorageMenu(mc, mc.player.containerMenu)) {
            if (itemId == null) return new BaritoneBridge.Result(true, "箱子界面已打开");
            BaritoneBridge.Result outcome = transfer(itemId, quantity);
            // Keep the menu open for all-item deposits so the caller can verify the
            // server-updated inventory before closing it. An immediate close can race
            // with shift-click acknowledgements and another chest_open() request.
            if (!itemId.startsWith(ALL_OF_ITEM_PREFIX)) mc.player.closeContainer();
            return outcome;
        }
        if (mc.player.containerMenu != mc.player.inventoryMenu)
            return new BaritoneBridge.Result(false, "请先关闭其他容器界面");
        BlockPos nearest = null;
        double best = 6.0 * 6.0;
        BlockPos origin = mc.player.blockPosition();
        for (BlockPos pos : BlockPos.betweenClosed(origin.offset(-6, -3, -6), origin.offset(6, 3, 6))) {
            if (!mc.level.hasChunkAt(pos) || !(KurumiContainerSupport.isSupportedStorage(mc.level.getBlockState(pos))))
                continue;
            double distance = mc.player.getEyePosition().distanceToSqr(Vec3.atCenterOf(pos));
            if (distance < best) {
                best = distance;
                nearest = pos.immutable();
            }
        }
        if (selectedChest != null) {
            BlockPos pinned = selectedChest;
            if (!isLoadedChest(mc, pinned)) {
                List<BlockPos> candidates = new ArrayList<>();
                for (BlockPos nearby : BlockPos.betweenClosed(pinned.offset(-2, -2, -2),
                        pinned.offset(2, 2, 2))) {
                    if (isLoadedChest(mc, nearby)) candidates.add(nearby.immutable());
                }
                BlockPos corrected = uniqueCandidate(candidates);
                if (corrected == null) {
                    if (candidates.isEmpty())
                        return new BaritoneBridge.Result(false, "目标 " + pinned + " 周围2格没有找到已加载的普通箱子");
                    return new BaritoneBridge.Result(false, "目标 " + pinned
                            + " 周围2格找到多个箱子，无法安全自动选择，请指定准确坐标：" + candidates);
                }
                selectedChest = corrected;
                pinned = corrected;
                KurumiWebMonitor.log("箱子坐标容错：已将目标自动修正为 " + corrected);
            }
            if (mc.player.getEyePosition().distanceToSqr(Vec3.atCenterOf(pinned)) >= 6.0 * 6.0)
                return new BaritoneBridge.Result(false, "指定箱子超出交互距离，请先走近：" + pinned);
            nearest = pinned;
        }
        if (nearest == null)
            return new BaritoneBridge.Result(false, "交互范围内找不到支持的原版容器，请先走近箱子");
        var result = mc.gameMode.useItemOn(mc.player, InteractionHand.MAIN_HAND,
                new BlockHitResult(Vec3.atCenterOf(nearest), Direction.UP, nearest, false));
        if (!result.consumesAction())
            return new BaritoneBridge.Result(false, "无法打开箱子，可能被阻挡或服务器拒绝");
        lastOpenedChest = nearest;
        lastOpenedAt = System.currentTimeMillis();
        lastOpenedContainerId = -1;
        if (itemId != null)
            pending = new Pending(itemId, quantity, System.currentTimeMillis());
        String containerName = KurumiContainerSupport.displayName(KurumiContainerSupport.kind(mc.level.getBlockState(nearest)));
        return new BaritoneBridge.Result(true, itemId == null ? "已发送打开"+containerName+"的请求" : TAKE_ALL.equals(itemId) ? "正在打开箱子，等待服务器同步后取出物品" : "正在打开箱子，等待服务器同步后放入物品");
    }

    private static void onTick(ClientTickEvent.Post event) {
        Minecraft mc = Minecraft.getInstance();
        if (lastOpenedChest != null) {
            if (mc.player == null || (mc.player.containerMenu == mc.player.inventoryMenu
                    && lastOpenedContainerId != -1)
                    || System.currentTimeMillis() - lastOpenedAt > 10_000) {
                lastOpenedChest = null;
                lastOpenedContainerId = -1;
            } else if (KurumiContainerSupport.isStorageMenu(mc, mc.player.containerMenu) && mc.player.containerMenu instanceof AbstractContainerMenu menu) {
                if (lastOpenedContainerId == -1) lastOpenedContainerId = menu.containerId;
                else if (lastOpenedContainerId != menu.containerId) lastOpenedChest = null;
            }
        }
        Pending task = pending;
        if (task == null) return;
        if (mc.player == null || mc.getConnection() == null) { pending = null; return; }
        if (KurumiContainerSupport.isStorageMenu(mc, mc.player.containerMenu)) {
            pending = null;
            BaritoneBridge.Result result = transfer(task.itemId(), task.quantity());
            if (!task.itemId().startsWith(ALL_OF_ITEM_PREFIX)) mc.player.closeContainer();
            mc.getConnection().sendChat("[Kurumi] " + (result.success() ? result.message() : "抱歉，操作失败：" + result.message()));
        } else if (System.currentTimeMillis() - task.startedAt() > 5000) {
            pending = null;
            mc.getConnection().sendChat("[Kurumi] 抱歉，操作失败：等待箱子打开超时");
        }
    }

    private static BaritoneBridge.Result transfer(String itemId, int quantity) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null || mc.gameMode == null || !KurumiContainerSupport.isStorageMenu(mc, mc.player.containerMenu)
                || !(mc.player.containerMenu instanceof AbstractContainerMenu menu))
            return new BaritoneBridge.Result(false, "箱子界面尚未打开");
        int chestSlots = KurumiContainerSupport.storageSlotCount(menu);
        if (itemId.startsWith(TAKE_ITEM_PREFIX) && !TAKE_ALL.equals(itemId)) {
            String wanted = itemId.substring(TAKE_ITEM_PREFIX.length());
            int remaining = quantity;
            int moved = 0;
            for (int slot = 0; slot < chestSlots && remaining > 0; slot++) {
                var stack = menu.getSlot(slot).getItem();
                if (stack.isEmpty() || !wanted.equals(BuiltInRegistries.ITEM.getKey(stack.getItem()).toString())) continue;
                int before = stack.getCount();
                if (before <= remaining) {
                    mc.gameMode.handleContainerInput(menu.containerId, slot, 0, ContainerInput.QUICK_MOVE, mc.player);
                    int delta = Math.max(0, before - menu.getSlot(slot).getItem().getCount());
                    moved += delta;
                    remaining -= delta;
                } else {
                    // Split a stack by taking it on the cursor and placing only the requested count
                    // into an empty player inventory slot.
                    int dst = -1;
                    for (int i = chestSlots; i < chestSlots + 36; i++) {
                        if (menu.getSlot(i).getItem().isEmpty()) { dst = i; break; }
                    }
                    if (dst < 0) break;
                    mc.gameMode.handleContainerInput(menu.containerId, slot, 0, ContainerInput.PICKUP, mc.player);
                    for (int i = 0; i < remaining; i++)
                        mc.gameMode.handleContainerInput(menu.containerId, dst, 1, ContainerInput.PICKUP, mc.player);
                    mc.gameMode.handleContainerInput(menu.containerId, slot, 0, ContainerInput.PICKUP, mc.player);
                    moved += remaining;
                    remaining = 0;
                }
            }
            return moved == 0 ? new BaritoneBridge.Result(false, "箱子没有可取出的指定物品或背包已满")
                    : new BaritoneBridge.Result(true, "已尝试取出 " + wanted + " × " + moved
                    + "（等待服务器背包同步确认）");
        }
        if (TAKE_ALL.equals(itemId)) {
            int stacks = 0;
            int remainingStacks = 0;
            for (int slot = 0; slot < chestSlots; slot++) {
                var stack = menu.getSlot(slot).getItem();
                if (stack.isEmpty()) continue;
                mc.gameMode.handleContainerInput(menu.containerId, slot, 0,
                        ContainerInput.QUICK_MOVE, mc.player);
                if (menu.getSlot(slot).getItem().isEmpty()) stacks++;
                else remainingStacks++;
            }
            if (stacks == 0)
                return new BaritoneBridge.Result(false, remainingStacks > 0
                        ? "背包空间不足，物品仍留在箱子里" : "箱子中没有可取出的物品");
            return new BaritoneBridge.Result(true, "已尝试取出 " + stacks + " 组物品"
                    + (remainingStacks > 0 ? "；仍有 " + remainingStacks + " 组留在箱子里" : "")
                    + "（以服务器同步结果为准）");
        }
        if (ALL_ITEMS.equals(itemId) || itemId.startsWith(ALL_OF_ITEM_PREFIX)) {
            String matchId = itemId.startsWith(ALL_OF_ITEM_PREFIX) ? itemId.substring(ALL_OF_ITEM_PREFIX.length()) : null;
            int stacks = 0;
            for (int slot = chestSlots; slot < chestSlots + 36; slot++) {
                var stack = menu.getSlot(slot).getItem();
                if (stack.isEmpty() || matchId != null && !matchId.equals(BuiltInRegistries.ITEM.getKey(stack.getItem()).toString())) continue;
                mc.gameMode.handleContainerInput(menu.containerId, slot, 0,
                        ContainerInput.QUICK_MOVE, mc.player);
                stacks++;
            }
            return stacks == 0
                    ? new BaritoneBridge.Result(false, "背包主物品栏和快捷栏为空")
                    : new BaritoneBridge.Result(true, "已尝试将 " + stacks
                            + " 组物品快速放入箱子（不含盔甲、副手；以服务器同步为准）");
        }
        int remaining = quantity;
        int sent = 0;
        for (int slot = chestSlots; slot < chestSlots + 36 && remaining > 0; slot++) {
            var stack = menu.getSlot(slot).getItem();
            if (stack.isEmpty() || !itemId.equals(BuiltInRegistries.ITEM.getKey(stack.getItem()).toString()))
                continue;
            int count = stack.getCount();
            if (count <= remaining) {
                // Shift-click performs vanilla stacking: existing matching stacks are filled first.
                // Never right-click every item into separately selected destination slots.
                mc.gameMode.handleContainerInput(menu.containerId, slot, 0, ContainerInput.QUICK_MOVE, mc.player);
                int left = menu.getSlot(slot).getItem().getCount();
                int moved = Math.max(0, count - left);
                remaining -= moved;
                sent += moved;
            } else {
                // Partial stack: reserve one empty chest slot and keep the destination fixed.
                // Using a different destination for each click caused fragmented 1-2 item stacks.
                int dst = -1;
                for (int i = 0; i < chestSlots; i++) {
                    if (menu.getSlot(i).getItem().isEmpty()) { dst = i; break; }
                }
                if (dst < 0) break;
                mc.gameMode.handleContainerInput(menu.containerId, slot, 0, ContainerInput.PICKUP, mc.player);
                for (int i = 0; i < remaining; i++)
                    mc.gameMode.handleContainerInput(menu.containerId, dst, 1, ContainerInput.PICKUP, mc.player);
                mc.gameMode.handleContainerInput(menu.containerId, slot, 0, ContainerInput.PICKUP, mc.player);
                sent += remaining;
                remaining = 0;
            }
        }
        return sent == 0 ? new BaritoneBridge.Result(false, "箱子空间不足，或物品无法转移")
                : new BaritoneBridge.Result(true, "已尝试向箱子放入 " + itemId + " × " + sent
                        + (remaining > 0 ? "；剩余" + remaining + "个未放入" : "")
                        + "（以服务器同步结果为准）");
    }

    private KurumiChestBridge() {}
}
