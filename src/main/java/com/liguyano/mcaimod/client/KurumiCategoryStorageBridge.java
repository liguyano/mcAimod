package com.liguyano.mcaimod.client;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.common.NeoForge;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Category-based storage organizer. LLM only starts a task; scanning, pathing,
 * category matching, depositing and verification are handled locally.
 */
public final class KurumiCategoryStorageBridge {
    private enum Phase { NAVIGATE, WAIT_MENU, WAIT_TRANSFER, WAIT_CLOSE }
    private static final int HORIZONTAL_RADIUS = 48;
    private static final int VERTICAL_RADIUS = 24;
    private static final int MAX_CONTAINERS = 64;
    private static final long TASK_TIMEOUT = 600_000L;
    private static final long PHASE_TIMEOUT = 45_000L;

    private static final class ItemTask {
        final String itemId;
        final String category;
        final int requested;
        int remaining;
        int stored;
        ItemTask(String itemId, String category, int requested) {
            this.itemId = itemId; this.category = category;
            this.requested = requested; this.remaining = requested;
        }
    }

    private static boolean busy;
    private static Phase phase;
    private static List<BlockPos> containers = List.of();
    private static List<ItemTask> items = List.of();
    private static int itemIndex, containerIndex;
    private static BlockPos current, stand;
    private static long startedAt, phaseStartedAt;
    private static int inventoryBefore, transferExpected;
    private static boolean transferCallAccepted;
    private static String pendingSkipReason = "";
    private static int containersChecked, containersUsed;
    private static final JsonArray itemReports = new JsonArray();
    private static final JsonArray containerReports = new JsonArray();
    private static String lastResult = "{\"status\":\"not_started\"}";
    private static boolean lastSucceeded;

    public static void install() { NeoForge.EVENT_BUS.addListener(KurumiCategoryStorageBridge::tick); }
    public static boolean busy() { return busy; }
    public static boolean lastSucceeded() { return lastSucceeded; }
    public static String status() { return lastResult; }

    public static BaritoneBridge.Result storeByCategory(String itemId, Integer quantity) {
        if (itemId == null || !itemId.matches("[a-z0-9_.-]+:[a-z0-9_./-]{1,128}"))
            return new BaritoneBridge.Result(false, "物品ID无效");
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null || mc.level == null || mc.gameMode == null)
            return new BaritoneBridge.Result(false, "尚未进入世界");
        int available = inventoryCount(itemId);
        if (available <= 0) return new BaritoneBridge.Result(false, "背包中没有 " + itemId);
        if (quantity != null && (quantity < 1 || quantity > 2304))
            return new BaritoneBridge.Result(false, "数量必须为1到2304");
        int wanted = quantity == null ? available : Math.min(quantity, available);
        return start(List.of(new ItemTask(itemId, categoryOf(itemId), wanted)));
    }

    public static BaritoneBridge.Result sortInventory() {
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null || mc.level == null || mc.gameMode == null)
            return new BaritoneBridge.Result(false, "尚未进入世界");
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (int i = 0; i < 36; i++) {
            var stack = mc.player.getInventory().getItem(i);
            if (stack.isEmpty()) continue;
            String id = BuiltInRegistries.ITEM.getKey(stack.getItem()).toString();
            counts.merge(id, stack.getCount(), Integer::sum);
        }
        if (counts.isEmpty()) return new BaritoneBridge.Result(false, "背包没有可整理的物品");
        List<ItemTask> tasks = new ArrayList<>();
        counts.entrySet().stream()
                .sorted(Comparator.comparing((Map.Entry<String,Integer> e) -> categoryOf(e.getKey()))
                        .thenComparing(Map.Entry::getKey))
                .forEach(e -> tasks.add(new ItemTask(e.getKey(), categoryOf(e.getKey()), e.getValue())));
        return start(tasks);
    }

    private static BaritoneBridge.Result start(List<ItemTask> tasks) {
        if (busy || KurumiChestBridge.busy() || KurumiChestSearch.busy())
            return new BaritoneBridge.Result(false, "已有容器操作或分类存放任务正在执行");
        Minecraft mc = Minecraft.getInstance();
        if (mc.player.containerMenu != mc.player.inventoryMenu)
            return new BaritoneBridge.Result(false, "请先关闭当前容器");
        BlockPos center = mc.player.blockPosition();
        List<BlockPos> found = new ArrayList<>();
        for (BlockPos pos : BlockPos.betweenClosed(
                center.offset(-HORIZONTAL_RADIUS, -VERTICAL_RADIUS, -HORIZONTAL_RADIUS),
                center.offset(HORIZONTAL_RADIUS, VERTICAL_RADIUS, HORIZONTAL_RADIUS))) {
            if (!mc.level.hasChunkAt(pos) || !KurumiContainerSupport.isSupportedStorage(mc.level.getBlockState(pos)))
                continue;
            // Ender chests are private player storage, not shared category shelves.
            if (KurumiContainerSupport.kind(mc.level.getBlockState(pos)) == KurumiContainerSupport.Kind.ENDER_CHEST)
                continue;
            found.add(pos.immutable());
        }
        found.sort(Comparator.comparingDouble(pos -> pos.distSqr(center)));
        if (found.size() > MAX_CONTAINERS)
            found = new ArrayList<>(found.subList(0, MAX_CONTAINERS));
        if (found.isEmpty()) return new BaritoneBridge.Result(false, "附近48格内没有已加载的普通箱子、铜箱子或放置的潜影盒");

        items = tasks;
        containers = found;
        itemIndex = 0; containerIndex = 0;
        containersChecked = 0; containersUsed = 0;
        while (itemReports.size() > 0) itemReports.remove(itemReports.size() - 1);
        while (containerReports.size() > 0) containerReports.remove(containerReports.size() - 1);
        startedAt = System.currentTimeMillis();
        lastSucceeded = false;
        busy = true;
        lastResult = report("running").toString();
        beginNextItem();
        return new BaritoneBridge.Result(true, "已开始分类存放 " + tasks.size()
                + " 种物品；发现 " + found.size() + " 个候选容器，按类别自动匹配");
    }

    private static void beginNextItem() {
        if (!busy) return;
        if (itemIndex >= items.size()) { finish(); return; }
        ItemTask task = items.get(itemIndex);
        task.remaining = Math.min(task.remaining, inventoryCount(task.itemId));
        if (task.remaining <= 0) {\n            JsonObject entry = new JsonObject();\n            entry.addProperty("item_id", task.itemId); entry.addProperty("category", task.category);\n            entry.addProperty("requested", task.requested); entry.addProperty("stored", task.stored);\n            entry.addProperty("remaining", Math.max(0, task.requested - task.stored));\n            itemReports.add(entry);\n            itemIndex++; containerIndex = 0; beginNextItem(); return;\n        }
        containerIndex = 0;
        beginNextContainer();
    }

    private static void beginNextContainer() {
        if (!busy) return;
        ItemTask task = items.get(itemIndex);
        if (task.remaining <= 0) {
            JsonObject entry = new JsonObject();
            entry.addProperty("item_id", task.itemId);
            entry.addProperty("category", task.category);
            entry.addProperty("requested", task.requested);
            entry.addProperty("stored", task.stored);
            entry.addProperty("remaining", Math.max(0, task.requested - task.stored));
            itemReports.add(entry);
            itemIndex++;
            beginNextItem();
            return;
        }
        if (containerIndex >= containers.size()) {
            JsonObject entry = new JsonObject();
            entry.addProperty("item_id", task.itemId);
            entry.addProperty("category", task.category);
            entry.addProperty("requested", task.requested);
            entry.addProperty("stored", task.stored);
            entry.addProperty("remaining", Math.max(0, task.requested - task.stored));
            itemReports.add(entry);
            itemIndex++;
            beginNextItem();
            return;
        }

        Minecraft mc = Minecraft.getInstance();
        current = containers.get(containerIndex);
        if (!mc.level.hasChunkAt(current) || !KurumiContainerSupport.isSupportedStorage(mc.level.getBlockState(current))) {
            skipContainer("容器方块已不存在"); return;
        }
        stand = accessible(current);
        if (stand == null) { skipContainer("箱子附近没有安全站立位置"); return; }
        if (mc.player.getEyePosition().distanceToSqr(Vec3.atCenterOf(current)) <= 4.5 * 4.5) {
            openCurrent();
        } else {
            BaritoneBridge.Result nav = BaritoneBridge.gotoCoordinates(stand.getX(), stand.getY(), stand.getZ());
            if (!nav.success()) { skipContainer("寻路未启动：" + nav.message()); return; }
            phase = Phase.NAVIGATE;
            phaseStartedAt = System.currentTimeMillis();
        }
    }

    private static void openCurrent() {
        Minecraft mc = Minecraft.getInstance();
        if (mc.player.containerMenu != mc.player.inventoryMenu) mc.player.closeContainer();
        KurumiChestBridge.target(current.getX(), current.getY(), current.getZ());
        BaritoneBridge.Result opened = KurumiChestBridge.open();
        if (!opened.success()) { skipContainer("无法打开容器：" + opened.message()); return; }
        phase = Phase.WAIT_MENU;
        phaseStartedAt = System.currentTimeMillis();
    }

    private static void skipContainer(String reason) {
        BaritoneBridge.stop();
        Minecraft mc = Minecraft.getInstance();
        if (mc.player != null && KurumiContainerSupport.isStorageMenu(mc, mc.player.containerMenu)) {
            mc.player.closeContainer();
            pendingSkipReason = reason;
            phase = Phase.WAIT_CLOSE;
            phaseStartedAt = System.currentTimeMillis();
            return;
        }
        JsonObject entry = new JsonObject();
        entry.addProperty("x", current.getX()); entry.addProperty("y", current.getY()); entry.addProperty("z", current.getZ());
        entry.addProperty("status", "skipped"); entry.addProperty("reason", reason);
        containerReports.add(entry);
        containerIndex++;
        beginNextContainer();
    }

    private static void tick(ClientTickEvent.Post event) {
        if (!busy) return;
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null || mc.level == null || mc.gameMode == null) { finishWithError("玩家已离开世界"); return; }
        long now = System.currentTimeMillis();
        if (now - startedAt > TASK_TIMEOUT) { finishWithError("分类存放总超时"); return; }
        if (phase != null && now - phaseStartedAt > PHASE_TIMEOUT) { skipContainer("寻路或容器交互超时"); return; }

        switch (phase == null ? Phase.NAVIGATE : phase) {
            case NAVIGATE -> {
                if (mc.player.getEyePosition().distanceToSqr(Vec3.atCenterOf(current)) <= 4.5 * 4.5) {
                    BaritoneBridge.stop();
                    openCurrent();
                }
            }
            case WAIT_MENU -> {
                if (!KurumiContainerSupport.isStorageMenu(mc, mc.player.containerMenu)
                        || !(mc.player.containerMenu instanceof AbstractContainerMenu menu)) return;
                containersChecked++;
                String wantedCategory = items.get(itemIndex).category;
                boolean hasAny = false;
                boolean compatible = true;
                int occupied = 0;
                for (int slot = 0; slot < KurumiContainerSupport.storageSlotCount(menu); slot++) {
                    var stack = menu.getSlot(slot).getItem();
                    if (stack.isEmpty()) continue;
                    occupied++;
                    hasAny = true;
                    String existingCategory = categoryOf(BuiltInRegistries.ITEM.getKey(stack.getItem()).toString());
                    if (!wantedCategory.equals(existingCategory)) { compatible = false; break; }
                }
                if (!compatible) {
                    mc.player.closeContainer();
                    pendingSkipReason = "已有其他类别物品，保持分类隔离";
                    phase = Phase.WAIT_CLOSE;
                    phaseStartedAt = now;
                    return;
                }
                ItemTask task = items.get(itemIndex);
                int before = inventoryCount(task.itemId);
                int expected = Math.min(64, Math.min(task.remaining, before));
                if (expected <= 0) {
                    mc.player.closeContainer();
                    beginNextItem();
                    return;
                }
                inventoryBefore = before;
                transferExpected = expected;
                BaritoneBridge.Result transfer = KurumiChestBridge.put(task.itemId, expected);
                transferCallAccepted = transfer.success();
                if (!transferCallAccepted) {
                    if (KurumiContainerSupport.isStorageMenu(mc, mc.player.containerMenu)) mc.player.closeContainer();
                    pendingSkipReason = "存放未被接受：" + transfer.message();
                    phase = Phase.WAIT_CLOSE;
                    phaseStartedAt = now;
                    return;
                }
                JsonObject container = new JsonObject();
                container.addProperty("x", current.getX()); container.addProperty("y", current.getY()); container.addProperty("z", current.getZ());
                container.addProperty("category", wantedCategory);
                container.addProperty("occupied_before", occupied);
                container.addProperty("status", "transfer_pending");
                containerReports.add(container);
                phase = Phase.WAIT_TRANSFER;
                phaseStartedAt = now;
            }
            case WAIT_CLOSE -> {
                if (mc.player.containerMenu == mc.player.inventoryMenu) {
                    skipContainer(pendingSkipReason);
                    pendingSkipReason = "";
                } else if (now - phaseStartedAt > 5000L) {
                    finishWithError("关闭上一个容器超时");
                }
            }
            case WAIT_TRANSFER -> {
                ItemTask task = items.get(itemIndex);
                int delta = Math.max(0, inventoryBefore - inventoryCount(task.itemId));
                if (delta >= transferExpected || now - phaseStartedAt >= 2500L) {
                    int moved = Math.min(transferExpected, delta);
                    task.stored += moved;
                    task.remaining = Math.max(0, task.remaining - moved);
                    if (moved > 0) {
                        containersUsed++;
                        if (containerReports.size() > 0) {
                            JsonObject last = containerReports.get(containerReports.size() - 1).getAsJsonObject();
                            last.addProperty("status", "stored");
                            last.addProperty("item_id", task.itemId);
                            last.addProperty("moved", moved);
                        }
                    } else if (containerReports.size() > 0) {
                        containerReports.get(containerReports.size() - 1).getAsJsonObject().addProperty("status", "no_space_or_rejected");
                    }
                    if (KurumiContainerSupport.isStorageMenu(mc, mc.player.containerMenu)) mc.player.closeContainer();
                    if (task.remaining <= 0) {
                        JsonObject entry = new JsonObject();
                        entry.addProperty("item_id", task.itemId); entry.addProperty("category", task.category);
                        entry.addProperty("requested", task.requested); entry.addProperty("stored", task.stored);
                        entry.addProperty("remaining", Math.max(0, task.requested - task.stored));
                        itemReports.add(entry);
                        itemIndex++;
                        beginNextItem();
                    } else if (moved >= transferExpected) {
                        // Keep trying this same category-compatible container until it fills.
                        phase = null;
                        beginNextContainerSame();
                    } else {
                        containerIndex++;
                        phase = null;
                        beginNextContainer();
                    }
                }
            }
        }
    }

    private static void beginNextContainerSame() {
        // Reopen the same container; if no further space remains, the transfer will move to the next one.
        phase = null;
        beginNextContainer();
    }

    private static BlockPos accessible(BlockPos box) {
        Minecraft mc = Minecraft.getInstance();
        BlockPos best = null;
        double bestDistance = Double.POSITIVE_INFINITY;
        for (Direction side : Direction.Plane.HORIZONTAL) {
            for (int dy = -1; dy <= 1; dy++) {
                BlockPos pos = box.relative(side).offset(0, dy, 0);
                if (!mc.level.hasChunkAt(pos) || !mc.level.hasChunkAt(pos.above()) || !mc.level.hasChunkAt(pos.below())) continue;
                if (!mc.level.getBlockState(pos).getCollisionShape(mc.level, pos).isEmpty()
                        || !mc.level.getBlockState(pos.above()).getCollisionShape(mc.level, pos.above()).isEmpty()
                        || mc.level.getBlockState(pos.below()).getCollisionShape(mc.level, pos.below()).isEmpty()) continue;
                double distance = pos.distSqr(mc.player.blockPosition());
                if (distance < bestDistance) { bestDistance = distance; best = pos.immutable(); }
            }
        }
        return best;
    }

    private static int inventoryCount(String itemId) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null) return 0;
        int count = 0;
        for (int i = 0; i < 36; i++) {
            var stack = mc.player.getInventory().getItem(i);
            if (!stack.isEmpty() && itemId.equals(BuiltInRegistries.ITEM.getKey(stack.getItem()).toString()))
                count += stack.getCount();
        }
        return count;
    }

    private static String categoryOf(String itemId) {
        String p = itemId.substring(itemId.indexOf(':') + 1).toLowerCase(Locale.ROOT);
        if (p.endsWith("_helmet") || p.endsWith("_chestplate") || p.endsWith("_leggings")
                || p.endsWith("_boots") || p.equals("elytra") || p.equals("turtle_helmet"))
            return "armor";
        if (p.endsWith("_sword") || p.equals("bow") || p.equals("crossbow") || p.equals("trident")
                || p.equals("mace") || p.equals("wind_charge") || p.equals("arrow") || p.equals("spectral_arrow"))
            return "weapons";
        if (p.endsWith("_pickaxe") || p.endsWith("_axe") || p.endsWith("_shovel") || p.endsWith("_hoe")
                || p.equals("shears") || p.equals("fishing_rod") || p.equals("flint_and_steel")
                || p.equals("brush") || p.equals("spyglass"))
            return "tools";
        boolean woodenFamily = p.startsWith("oak_") || p.startsWith("spruce_") || p.startsWith("birch_")
                || p.startsWith("jungle_") || p.startsWith("acacia_") || p.startsWith("dark_oak_")
                || p.startsWith("mangrove_") || p.startsWith("cherry_") || p.startsWith("pale_oak_")
                || p.startsWith("bamboo_");
        if (p.endsWith("_log") || p.endsWith("_wood") || p.endsWith("_planks") || p.endsWith("_sapling")
                || p.endsWith("_leaves") || p.equals("stick") || p.equals("bamboo") || p.equals("bamboo_block")
                || p.equals("mangrove_roots") || p.equals("rooted_dirt")
                || woodenFamily && (p.endsWith("_stairs") || p.endsWith("_slab") || p.endsWith("_fence")
                || p.endsWith("_fence_gate") || p.endsWith("_door") || p.endsWith("_trapdoor")
                || p.endsWith("_button") || p.endsWith("_pressure_plate") || p.endsWith("_sign")
                || p.endsWith("_hanging_sign") || p.endsWith("_boat") || p.endsWith("_chest_boat")))
            return "wood";
        if (p.equals("redstone") || p.equals("repeater") || p.equals("comparator") || p.equals("piston")
                || p.equals("sticky_piston") || p.equals("observer") || p.equals("hopper")
                || p.equals("dispenser") || p.equals("dropper") || p.equals("lever") || p.equals("redstone_torch")
                || p.equals("target") || p.equals("daylight_detector")) return "redstone";
        if (p.endsWith("_ore") || p.endsWith("_ingot") || p.startsWith("raw_") || p.endsWith("_nugget")
                || p.equals("diamond") || p.equals("emerald") || p.equals("coal") || p.equals("charcoal")
                || p.equals("lapis_lazuli") || p.equals("redstone") || p.equals("quartz")
                || p.equals("amethyst_shard") || p.equals("ancient_debris") || p.equals("netherite_scrap")\n                || p.equals("iron_block") || p.equals("gold_block") || p.equals("diamond_block")\n                || p.equals("emerald_block") || p.equals("copper_block") || p.equals("lapis_block")\n                || p.equals("redstone_block") || p.equals("netherite_block")
                || p.equals("flint") || p.equals("clay_ball"))
            return "minerals";
        if (p.contains("seed") || p.equals("wheat") || p.equals("carrot") || p.equals("potato")
                || p.equals("beetroot") || p.equals("sugar_cane") || p.equals("cactus")
                || p.equals("pumpkin") || p.equals("melon_slice") || p.equals("nether_wart")
                || p.equals("bone_meal") || p.equals("hay_block"))
            return "farming";
        if (p.equals("rotten_flesh") || p.equals("bone") || p.equals("string") || p.equals("spider_eye")
                || p.equals("gunpowder") || p.equals("ender_pearl") || p.equals("blaze_rod")
                || p.equals("ghast_tear") || p.equals("slime_ball") || p.equals("phantom_membrane")
                || p.equals("magma_cream") || p.equals("leather") || p.equals("feather")
                || p.equals("rabbit_hide") || p.equals("prismarine_shard") || p.equals("prismarine_crystals"))
            return "mob_drops";
        if (p.endsWith("_stairs") || p.endsWith("_slab") || p.endsWith("_wall") || p.endsWith("_fence")
                || p.endsWith("_door") || p.endsWith("_trapdoor") || p.endsWith("_button")
                || p.endsWith("_pressure_plate") || p.endsWith("_glass") || p.endsWith("_wool")
                || p.endsWith("_concrete") || p.endsWith("_terracotta") || p.endsWith("_bricks")
                || p.endsWith("_stone") || p.equals("stone") || p.equals("cobblestone") || p.equals("dirt")
                || p.equals("sand") || p.equals("gravel") || p.equals("glass") || p.equals("brick")\n                || p.equals("deepslate") || p.equals("netherrack") || p.equals("basalt")\n                || p.equals("end_stone") || p.equals("obsidian") || p.equals("moss_block"))
            return "building";
        if (p.equals("bread") || p.equals("cooked_chicken") || p.equals("cooked_beef") || p.equals("cooked_porkchop")
                || p.equals("cooked_mutton") || p.equals("cooked_rabbit") || p.equals("cooked_cod")
                || p.equals("cooked_salmon") || p.equals("baked_potato") || p.equals("apple")
                || p.equals("golden_apple") || p.equals("carrot") || p.equals("potato") || p.equals("beetroot_soup")
                || p.equals("pumpkin_pie") || p.equals("cookie") || p.equals("melon_slice"))
            return "food";
        return "misc";
    }

    private static JsonObject report(String status) {
        JsonObject out = new JsonObject();
        out.addProperty("status", status);
        out.addProperty("items_processed", itemIndex);
        out.addProperty("items_total", items.size());
        out.addProperty("containers_discovered", containers.size());
        out.addProperty("containers_checked", containersChecked);
        out.addProperty("containers_used", containersUsed);
        out.add("items", itemReports.deepCopy());
        out.add("containers", containerReports.deepCopy());
        return out;
    }

    private static void finish() {
        BaritoneBridge.stop();
        KurumiChestBridge.clearTarget();
        busy = false; phase = null; current = null; stand = null;
        boolean allStored = true;
        for (ItemTask item : items) if (item.stored < item.requested) allStored = false;
        lastSucceeded = allStored;
        lastResult = report(allStored ? "completed" : "partial").toString();
        KurumiWebMonitor.log("分类存放任务完成：" + lastResult);
    }

    private static void finishWithError(String message) {
        BaritoneBridge.stop();
        Minecraft mc = Minecraft.getInstance();
        if (mc.player != null && KurumiContainerSupport.isStorageMenu(mc, mc.player.containerMenu))
            mc.player.closeContainer();
        KurumiChestBridge.clearTarget();
        busy = false; phase = null;
        lastSucceeded = false;
        JsonObject out = report("error");
        out.addProperty("message", message);
        lastResult = out.toString();
        KurumiWebMonitor.log("分类存放任务失败：" + lastResult);
    }

    public static void cancel() {
        if (busy) {
            BaritoneBridge.stop();
            Minecraft mc = Minecraft.getInstance();
            if (mc.player != null && KurumiContainerSupport.isStorageMenu(mc, mc.player.containerMenu))
                mc.player.closeContainer();
        }
        KurumiChestBridge.clearTarget();
        busy = false;
        phase = null;
        current = null;
        stand = null;
        containers = List.of();
        items = List.of();
    }

    private KurumiCategoryStorageBridge() {}
}
