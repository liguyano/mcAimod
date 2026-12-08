package com.liguyano.mcaimod.client;

import net.minecraft.client.Minecraft;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.entity.item.ItemEntity;
import java.util.Comparator;
import java.util.HashSet;
import java.util.Set;
import java.util.HashMap;
import java.util.Map;
import net.minecraft.world.phys.AABB;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.common.NeoForge;

/** Find an actually loaded dropped item and navigate to it for vanilla pickup. */
public final class KurumiPickupBridge {
    private static String activeFilter;
    private static long startedAt;
    private static int ticks;
    private static final long PICKUP_LIMIT_MS = 120_000L;
    private static final long PATH_START_GRACE_MS = 3_000L;
    private static final long PATH_END_PICKUP_GRACE_MS = 2_500L;
    private static final long STUCK_LIMIT_MS = 5_000L;
    private static final double MIN_PROGRESS_SQUARED = 0.25;
    private static final Set<Integer> skippedTargets = new HashSet<>();
    private static int lastTargetId = -1;
    private static long lastProgressAt;
    private static double bestDistanceSquared;
    private static long lastPathCommandAt;
    private static long pathEndedAt;
    private static double originX, originY, originZ;
    private static final Map<String, Integer> initialDroppedCounts = new HashMap<>();
    private static final Map<String, Integer> initialInventoryCounts = new HashMap<>();
    private static int skippedCount;
    private static String lastReport = "";
    private static boolean lastSucceeded;

    public static void install() {
        NeoForge.EVENT_BUS.addListener(KurumiPickupBridge::onTick);
    }

    public static boolean busy() { return activeFilter != null; }
    public static String lastReport() { return lastReport; }
    public static boolean lastSucceeded() { return lastSucceeded; }

    public static void cancel() {
        boolean wasActive = activeFilter != null;
        activeFilter = null;
        lastTargetId = -1;
        skippedTargets.clear();
        lastProgressAt = 0;
        bestDistanceSquared = Double.POSITIVE_INFINITY;
        lastPathCommandAt = 0;
        pathEndedAt = 0;
        initialDroppedCounts.clear();
        initialInventoryCounts.clear();
        if (wasActive) BaritoneBridge.stop();
    }

    public static BaritoneBridge.Result pickupAll(String itemId) {
        if (itemId != null && !itemId.matches("[a-z0-9_.-]+:[a-z0-9_./-]{1,128}"))
            return new BaritoneBridge.Result(false, "物品ID不合法");
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null || mc.level == null)
            return new BaritoneBridge.Result(false, "尚未进入游戏");
        if (activeFilter != null) return new BaritoneBridge.Result(false, "上一项拾取任务仍在执行");
        var found = nearby(mc, itemId);
        if (found.isEmpty())
            return new BaritoneBridge.Result(false, "附近48格内没有符合条件的掉落物");
        activeFilter = itemId == null ? "*" : itemId;
        startedAt = System.currentTimeMillis();
        ticks = 0;
        lastTargetId = -1;
        skippedTargets.clear();
        lastProgressAt = startedAt;
        bestDistanceSquared = Double.POSITIVE_INFINITY;
        lastPathCommandAt = 0;
        pathEndedAt = 0;
        skippedCount = 0;
        lastReport = "";
        lastSucceeded = false;
        originX = mc.player.getX();
        originY = mc.player.getY();
        originZ = mc.player.getZ();
        initialDroppedCounts.clear();
        initialInventoryCounts.clear();
        for (ItemEntity entity : found) {
            String id = BuiltInRegistries.ITEM.getKey(entity.getItem().getItem()).toString();
            initialDroppedCounts.merge(id, entity.getItem().getCount(), Integer::sum);
        }
        for (String id : initialDroppedCounts.keySet())
            initialInventoryCounts.put(id, countInventoryItem(mc, id));
        return new BaritoneBridge.Result(true, "开始逐个寻路拾取附近掉落物；已禁止放置方块，不会垫脚搭桥，最多执行120秒");
    }

    public static boolean hasNearby(String itemId) {
        Minecraft mc = Minecraft.getInstance();
        return mc.player != null && mc.level != null && !nearby(mc, itemId).isEmpty();
    }

    private static java.util.List<ItemEntity> nearby(Minecraft mc, String filter) {
        return nearbyInBox(mc, mc.player.getBoundingBox().inflate(48), filter);
    }

    private static java.util.List<ItemEntity> nearbyFromStart(Minecraft mc, String filter) {
        AABB area = new AABB(originX - 48, originY - 48, originZ - 48,
                originX + 48, originY + 48, originZ + 48);
        return nearbyInBox(mc, area, filter);
    }

    private static java.util.List<ItemEntity> nearbyInBox(Minecraft mc, AABB area, String filter) {
        return mc.level.getEntities(mc.player, area, entity -> entity instanceof ItemEntity).stream()
                .map(entity -> (ItemEntity) entity)
                .filter(entity -> !entity.getItem().isEmpty()
                        && (filter == null || "*".equals(filter)
                        || filter.equals(BuiltInRegistries.ITEM.getKey(entity.getItem().getItem()).toString())))
                .sorted(Comparator.comparingDouble(entity -> entity.distanceToSqr(mc.player)))
                .toList();
    }

    private static int countInventoryItem(Minecraft mc, String itemId) {
        if (mc.player == null) return 0;
        int count = 0;
        for (var stack : mc.player.getInventory().getNonEquipmentItems()) {
            if (!stack.isEmpty()
                    && itemId.equals(BuiltInRegistries.ITEM.getKey(stack.getItem()).toString()))
                count += stack.getCount();
        }
        return count;
    }

    private static void finish(Minecraft mc, String message) {
        int picked = 0;
        for (var entry : initialDroppedCounts.entrySet()) {
            int before = initialInventoryCounts.getOrDefault(entry.getKey(), 0);
            int after = countInventoryItem(mc, entry.getKey());
            picked += Math.min(entry.getValue(), Math.max(0, after - before));
        }
        int remaining = mc.level == null ? 0 : nearbyFromStart(mc, activeFilter).stream()
                .mapToInt(entity -> entity.getItem().getCount()).sum();
        int initialTotal = initialDroppedCounts.values().stream().mapToInt(Integer::intValue).sum();
        lastSucceeded = remaining == 0 && picked >= initialTotal;
        lastReport = message + "；开始时扫描到 " + initialTotal + " 个物品；本次实际拾取约 " + picked
                + " 个；仍在原始扫描区域内的掉落物 " + remaining + " 个；因无法接近或寻路结束未拾取而跳过 "
                + skippedCount + " 个目标。";
        KurumiWebMonitor.log("pickup_item_all: " + lastReport);
        cancel();
    }

    private static void onTick(ClientTickEvent.Post event) {
        if (activeFilter == null) return;
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null || mc.level == null || mc.getConnection() == null) {
            cancel();
            return;
        }
        if (++ticks % 20 != 1) return;
        long now = System.currentTimeMillis();
        if (now - startedAt >= PICKUP_LIMIT_MS) {
            finish(mc, "本轮拾取达到120秒安全时限，任务结束。");
            return;
        }
        var targets = nearbyFromStart(mc, activeFilter).stream()
                .filter(target -> !skippedTargets.contains(target.getId()))
                .toList();
        if (targets.isEmpty()) {
            finish(mc, skippedTargets.isEmpty()
                    ? "原始扫描范围内已没有剩余符合条件的掉落物，拾取完成。"
                    : "已检查完原始扫描范围内的掉落物，剩余不可接近目标已跳过，拾取任务结束。");
            return;
        }
        ItemEntity target = targets.get(0);
        int targetId = target.getId();
        double distance = target.distanceToSqr(mc.player);
        boolean newTarget = targetId != lastTargetId;
        if (newTarget) {
            lastTargetId = targetId;
            bestDistanceSquared = distance;
            lastProgressAt = now;
        } else if (distance + MIN_PROGRESS_SQUARED < bestDistanceSquared) {
            bestDistanceSquared = distance;
            lastProgressAt = now;
        } else if (now - lastProgressAt >= STUCK_LIMIT_MS) {
            skippedTargets.add(targetId);
            skippedCount++;
            lastTargetId = -1;
            pathEndedAt = 0;
            KurumiWebMonitor.log("pickup_item_all: 5秒没有接近掉落物，跳过实体 " + targetId);
            BaritoneBridge.stop();
            return;
        }
        if (newTarget || ticks % 100 == 1) {
            var result = BaritoneBridge.gotoCoordinatesNoPlace(target.getBlockX(), target.getBlockY(), target.getBlockZ());
            if (!result.success()) {
                skippedTargets.add(targetId);
                skippedCount++;
                lastTargetId = -1;
                pathEndedAt = 0;
                KurumiWebMonitor.log("pickup_item_all: 寻路失败，跳过实体 " + targetId + ": " + result.message());
                return;
            }
            lastPathCommandAt = now;
            pathEndedAt = 0;
        }
        if (lastPathCommandAt > 0 && now - lastPathCommandAt >= PATH_START_GRACE_MS
                && !BaritoneBridge.isPathing()) {
            if (pathEndedAt == 0) pathEndedAt = now;
            else if (now - pathEndedAt >= PATH_END_PICKUP_GRACE_MS
                    && target.isAlive() && target.distanceToSqr(mc.player) > 2.25) {
                skippedTargets.add(targetId);
                skippedCount++;
                lastTargetId = -1;
                lastPathCommandAt = 0;
                pathEndedAt = 0;
                KurumiWebMonitor.log("pickup_item_all: Baritone 已结束寻路但物品仍未拾取，跳过实体 " + targetId);
                BaritoneBridge.stop();
            }
        }
    }

    public static BaritoneBridge.Result pickup(String itemId, int quantity) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null || mc.level == null)
            return new BaritoneBridge.Result(false, "尚未进入游戏");
        if (itemId == null || !itemId.matches("[a-z0-9_.-]+:[a-z0-9_./-]{1,128}")
                || quantity < 1 || quantity > 64)
            return new BaritoneBridge.Result(false, "拾取物品名称或数量无效");
        var matches = mc.level.getEntities(mc.player, mc.player.getBoundingBox().inflate(48),
                entity -> entity instanceof ItemEntity).stream()
                .map(entity -> (ItemEntity) entity)
                .filter(entity -> !entity.getItem().isEmpty()
                        && itemId.equals(BuiltInRegistries.ITEM.getKey(entity.getItem().getItem()).toString()))
                .sorted(Comparator.comparingDouble(entity -> entity.distanceToSqr(mc.player)))
                .toList();
        if (matches.isEmpty())
            return new BaritoneBridge.Result(false, "附近48格内没有发现掉落的 " + itemId);
        int visible = matches.stream().mapToInt(entity -> entity.getItem().getCount()).sum();
        if (visible < quantity)
            return new BaritoneBridge.Result(false, "附近只看到 " + visible + " 个 " + itemId + "，少于请求的 " + quantity + " 个");
        ItemEntity target = matches.get(0);
        BaritoneBridge.Result result = BaritoneBridge.gotoCoordinatesNoPlace(target.getBlockX(),
                target.getBlockY(), target.getBlockZ());
        if (!result.success()) return result;
        return new BaritoneBridge.Result(true, "正在前往最近的 " + itemId
                + " 掉落位置（" + target.getBlockX() + ", " + target.getBlockY() + ", "
                + target.getBlockZ() + "）；尚未确认拾取完成");
    }
    private KurumiPickupBridge() {}
}
