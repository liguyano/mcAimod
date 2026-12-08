package com.liguyano.mcaimod.client;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import net.minecraft.client.Minecraft;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.protocol.game.ServerboundSelectTradePacket;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.inventory.MerchantMenu;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.trading.MerchantOffer;
import net.minecraft.world.phys.EntityHitResult;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.common.NeoForge;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/**
 * Villager inspection and target-item trading.
 * The trade_for action searches nearby villagers in distance order and executes
 * only an offer whose result matches the requested item.
 */
public final class KurumiVillagerTradeBridge {
    private enum Phase { IDLE, NAVIGATING, WAITING_FOR_MENU, WAITING_FOR_RESULT, WAITING_FOR_TRADE }

    private static Phase phase = Phase.IDLE;
    private static UUID targetId;
    private static long phaseStarted;
    private static boolean lastSucceeded;
    private static String lastReport = "{\"success\":false,\"message\":\"尚未查看村民交易\"}";

    private static boolean purchaseMode;
    private static boolean sellingMode;
    private static int soldCount;
    private static int expectedInputCount;
    private static int emeraldsAtSellStart;
    private static String requestedItem = "";
    private static int requestedCount = 1;
    private static int obtainedCount;
    private static int candidateIndex;
    private static final List<UUID> candidates = new ArrayList<>();
    private static int selectedOfferIndex = -1;
    private static int usesBeforeTrade;
    private static int expectedOutputCount;
    private static int inventoryCountBefore;
    private static int skippedNoFunds;
    private static int skippedOutOfStock;
    private static int emeraldsAvailable;
    private static int emeraldsMissing;
    private static boolean emeraldShortageDetected;
    private static int inspectedVillagers;
    private static String lastSkipReason = "";
    private static String selectedVillagerProfession = "";
    private static String selectedVillagerPosition = "";
    private static String selectedVillagerUuid = "";
    private static String completedTradeDescription = "";

    private KurumiVillagerTradeBridge() {}

    public static void install() {
        NeoForge.EVENT_BUS.addListener(KurumiVillagerTradeBridge::tick);
    }

    public static boolean busy() { return phase != Phase.IDLE; }
    public static boolean lastSucceeded() { return lastSucceeded; }
    public static String lastReport() { return lastReport; }

    public static void cancel() {
        Minecraft mc = Minecraft.getInstance();
        if (phase == Phase.NAVIGATING) BaritoneBridge.stop();
        if (purchaseMode && mc.player != null && mc.player.containerMenu instanceof MerchantMenu)
            mc.player.closeContainer();
        resetTask();
    }

    private static void resetTask() {
        phase = Phase.IDLE;
        targetId = null;
        purchaseMode = false;
        sellingMode = false;
        soldCount = 0;
        expectedInputCount = 0;
        emeraldsAtSellStart = 0;
        requestedItem = "";
        requestedCount = 1;
        obtainedCount = 0;
        candidateIndex = 0;
        candidates.clear();
        selectedOfferIndex = -1;
        selectedVillagerProfession = "";
        selectedVillagerPosition = "";
        selectedVillagerUuid = "";
        completedTradeDescription = "";
    }

    /** Return nearby villagers with stable UUIDs and identity information. */
    public static BaritoneBridge.Result scanNearby() {
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null || mc.level == null)
            return new BaritoneBridge.Result(false, "尚未进入游戏");
        List<Villager> villagers = mc.level.getEntitiesOfClass(Villager.class,
                mc.player.getBoundingBox().inflate(32.0), entity -> entity.isAlive());
        villagers.sort(Comparator.comparingDouble((Villager villager) -> mc.player.distanceToSqr(villager)));
        JsonObject report = new JsonObject();
        report.addProperty("success", true);
        report.addProperty("scan_radius", 32);
        report.addProperty("villager_count", villagers.size());
        JsonArray entries = new JsonArray();
        for (int i = 0; i < villagers.size(); i++) {
            Villager villager = villagers.get(i);
            JsonObject entry = new JsonObject();
            entry.addProperty("index", i + 1);
            entry.addProperty("uuid", villager.getUUID().toString());
            entry.addProperty("name", villager.hasCustomName()
                    ? villager.getCustomName().getString() : "村民");
            String professionId = BuiltInRegistries.VILLAGER_PROFESSION
                    .getKey(villager.getVillagerData().profession().value()).toString();
            entry.addProperty("profession_id", professionId);
            entry.addProperty("profession", professionId);
            entry.addProperty("level", villager.getVillagerData().level());
            entry.addProperty("x", villager.getBlockX());
            entry.addProperty("y", villager.getBlockY());
            entry.addProperty("z", villager.getBlockZ());
            entry.addProperty("distance", Math.round(mc.player.distanceTo(villager) * 10.0) / 10.0);
            entries.add(entry);
        }
        report.add("villagers", entries);
        report.addProperty("note", "UUID 是本次世界中识别村民的唯一标识");
        return new BaritoneBridge.Result(true, report.toString());
    }

    /** Inspect the nearest villager matching an optional profession filter. */
    public static BaritoneBridge.Result start(String professionFilter) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null || mc.level == null || mc.gameMode == null)
            return new BaritoneBridge.Result(false, "尚未进入游戏");
        if (busy()) return new BaritoneBridge.Result(false, "正在执行村民交易任务");

        String requestedProfession = normalizeProfession(professionFilter);
        Villager selected = null;
        double bestDistance = 32.0 * 32.0;
        for (Villager villager : mc.level.getEntitiesOfClass(Villager.class,
                mc.player.getBoundingBox().inflate(32.0), entity -> entity.isAlive())) {
            String professionId = BuiltInRegistries.VILLAGER_PROFESSION
                    .getKey(villager.getVillagerData().profession().value()).getPath().toLowerCase(Locale.ROOT);
            if (!requestedProfession.isEmpty() && !requestedProfession.equals(professionId)) continue;
            double distance = mc.player.distanceToSqr(villager);
            if (distance < bestDistance) {
                bestDistance = distance;
                selected = villager;
            }
        }
        if (selected == null) {
            String reason = requestedProfession.isEmpty()
                    ? "32格范围内没有已加载的村民"
                    : "32格范围内没有职业为 " + professionFilter + " 的已加载村民";
            return new BaritoneBridge.Result(false, reason);
        }
        if (mc.player.containerMenu != mc.player.inventoryMenu) {
            if (mc.player.containerMenu instanceof MerchantMenu) mc.player.closeContainer();
            else return new BaritoneBridge.Result(false, "请先关闭当前容器，再查看指定村民交易");
        }
        targetId = selected.getUUID();
        var move = BaritoneBridge.gotoCoordinates(selected.getBlockX(), selected.getBlockY(), selected.getBlockZ());
        if (!move.success()) {
            targetId = null;
            return new BaritoneBridge.Result(false, "无法前往目标村民：" + move.message());
        }
        phase = Phase.NAVIGATING;
        phaseStarted = System.currentTimeMillis();
        lastSucceeded = false;
        lastReport = "{\"success\":false,\"message\":\"正在前往目标村民\"}";
        KurumiWebMonitor.log("村民交易查看：目标职业="
                + BuiltInRegistries.VILLAGER_PROFESSION.getKey(selected.getVillagerData().profession().value())
                + "，坐标=" + selected.blockPosition());
        return new BaritoneBridge.Result(true, "已选择最近的目标村民，正在前往并查看交易");
    }

    /**
     * Search nearby villagers one by one and buy the requested result item.
     * Quantity means desired number of output items; omitted quantity defaults to one.
     */
    public static BaritoneBridge.Result tradeFor(String itemQuery, int quantity) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null || mc.level == null || mc.gameMode == null)
            return new BaritoneBridge.Result(false, "尚未进入游戏");
        if (busy()) return new BaritoneBridge.Result(false, "正在执行村民交易任务");
        if (itemQuery == null || itemQuery.isBlank() || itemQuery.length() > 128)
            return new BaritoneBridge.Result(false, "请提供要购买的物品名称或物品 ID");
        if (quantity < 1 || quantity > 64)
            return new BaritoneBridge.Result(false, "目标数量必须在1到64之间");
        if (!mc.player.containerMenu.getCarried().isEmpty())
            return new BaritoneBridge.Result(false, "鼠标光标上拿着物品，请先放回背包");
        if (mc.player.containerMenu != mc.player.inventoryMenu) {
            if (mc.player.containerMenu instanceof MerchantMenu) mc.player.closeContainer();
            else return new BaritoneBridge.Result(false, "请先关闭当前容器，再开始自动交易");
        }

        requestedItem = itemQuery.strip();
        requestedCount = quantity;
        obtainedCount = 0;
        purchaseMode = true;
        candidateIndex = 0;
        candidates.clear();
        skippedNoFunds = 0;
        skippedOutOfStock = 0;
        emeraldsAvailable = countInventoryItem(mc, "minecraft:emerald");
        emeraldsMissing = 0;
        emeraldShortageDetected = false;
        inspectedVillagers = 0;
        lastSkipReason = "";
        lastSucceeded = false;

        List<Villager> villagers = mc.level.getEntitiesOfClass(Villager.class,
                mc.player.getBoundingBox().inflate(32.0), entity -> entity.isAlive());
        villagers.sort(Comparator.comparingDouble((Villager villager) -> mc.player.distanceToSqr(villager)));
        for (Villager villager : villagers)
            if (mc.player.distanceToSqr(villager) <= 32.0 * 32.0)
                candidates.add(villager.getUUID());
        if (candidates.isEmpty()) {
            resetTask();
            return new BaritoneBridge.Result(false, "32格范围内没有已加载的村民");
        }

        lastReport = "{\"success\":false,\"message\":\"正在搜索村民交易\"}";
        KurumiWebMonitor.log("自动交易搜索：目标物品=" + requestedItem + "，目标数量=" + requestedCount
                + "，附近村民=" + candidates.size());
        if (!navigateNextVillager(mc)) {
            String reason = lastReport;
            resetTask();
            return new BaritoneBridge.Result(false, reason);
        }
        return new BaritoneBridge.Result(true, "已启动自动交易搜索：目标=" + requestedItem
                + "，目标数量=" + requestedCount + "，将按距离逐个检查附近村民");
    }

    /**
     * Sell every available stack of the requested item for emeralds.
     * Visits nearby villagers nearest-first, exhausting each matching offer
     * while the offer has stock and the player still has the sale item.
     */
    public static BaritoneBridge.Result sellAll(String itemQuery) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null || mc.level == null || mc.gameMode == null)
            return new BaritoneBridge.Result(false, "尚未进入游戏");
        if (busy()) return new BaritoneBridge.Result(false, "正在执行村民交易任务");
        if (itemQuery == null || itemQuery.isBlank() || itemQuery.length() > 128)
            return new BaritoneBridge.Result(false, "请提供要出售的物品名称或物品 ID");
        if (!mc.player.containerMenu.getCarried().isEmpty())
            return new BaritoneBridge.Result(false, "鼠标光标上拿着物品，请先放回背包");
        if (mc.player.containerMenu != mc.player.inventoryMenu) {
            if (mc.player.containerMenu instanceof MerchantMenu) mc.player.closeContainer();
            else return new BaritoneBridge.Result(false, "请先关闭当前容器，再开始出售");
        }

        requestedItem = itemQuery.strip();
        requestedCount = 0; // Sell-all mode is bounded by current inventory and merchant stock.
        obtainedCount = 0;
        soldCount = 0;
        expectedInputCount = 0;
        purchaseMode = false;
        sellingMode = true;
        emeraldsAtSellStart = countInventoryItem(mc, "minecraft:emerald");
        candidateIndex = 0;
        candidates.clear();
        skippedNoFunds = 0;
        skippedOutOfStock = 0;
        inspectedVillagers = 0;
        lastSkipReason = "";
        lastSucceeded = false;

        int available = countInventoryByQuery(mc, requestedItem);
        if (available <= 0) {
            resetTask();
            return new BaritoneBridge.Result(false, "背包里没有可出售的 " + requestedItem);
        }

        List<Villager> villagers = mc.level.getEntitiesOfClass(Villager.class,
                mc.player.getBoundingBox().inflate(32.0), entity -> entity.isAlive());
        villagers.sort(Comparator.comparingDouble((Villager villager) -> mc.player.distanceToSqr(villager)));
        for (Villager villager : villagers)
            if (mc.player.distanceToSqr(villager) <= 32.0 * 32.0)
                candidates.add(villager.getUUID());
        if (candidates.isEmpty()) {
            resetTask();
            return new BaritoneBridge.Result(false, "32格范围内没有已加载的村民");
        }

        lastReport = "{\"success\":false,\"message\":\"正在寻找收购报价\"}";
        KurumiWebMonitor.log("村民自动出售：物品=" + requestedItem + "，背包数量=" + available
                + "，附近村民=" + candidates.size());
        if (!navigateNextVillager(mc)) {
            String reason = lastReport;
            resetTask();
            return new BaritoneBridge.Result(false, reason);
        }
        return new BaritoneBridge.Result(true, "已启动自动出售：" + requestedItem
                + "，将逐个检查附近村民，直到物品售完或没有可用收购报价");
    }

    private static boolean navigateNextVillager(Minecraft mc) {
        BaritoneBridge.stop();
        if (mc.player != null && mc.player.containerMenu instanceof MerchantMenu)
            mc.player.closeContainer();
        while (candidateIndex < candidates.size()) {
            UUID nextId = candidates.get(candidateIndex++);
            var entity = mc.level == null ? null : mc.level.getEntity(nextId);
            if (!(entity instanceof Villager villager) || !villager.isAlive()) continue;
            targetId = nextId;
            selectedVillagerUuid = villager.getUUID().toString();
            selectedVillagerProfession = BuiltInRegistries.VILLAGER_PROFESSION
                    .getKey(villager.getVillagerData().profession().value()).toString();
            selectedVillagerPosition = villager.blockPosition().toShortString();
            var move = BaritoneBridge.gotoCoordinates(villager.getBlockX(), villager.getBlockY(), villager.getBlockZ());
            if (!move.success()) {
                lastSkipReason = "无法前往村民 " + villager.blockPosition() + "：" + move.message();
                continue;
            }
            phase = Phase.NAVIGATING;
            phaseStarted = System.currentTimeMillis();
            KurumiWebMonitor.log("自动交易：前往第 " + candidateIndex + "/" + candidates.size()
                    + " 位村民，职业=" + BuiltInRegistries.VILLAGER_PROFESSION
                    .getKey(villager.getVillagerData().profession().value()) + "，坐标=" + villager.blockPosition());
            return true;
        }
        if (sellingMode) {
            finishSale(soldCount > 0, "已检查附近 " + inspectedVillagers
                    + " 位村民；没有更多可用的绿宝石收购报价");
        } else {
            finishPurchase(false, "检查完附近 " + inspectedVillagers + " 位村民，均未完成目标交易");
        }
        return false;
    }

    private static void tick(ClientTickEvent.Post event) {
        if (phase == Phase.IDLE) return;
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null || mc.level == null || mc.gameMode == null) {
            fail("玩家已离开世界");
            return;
        }

        long phaseTimeout = phase == Phase.NAVIGATING ? 45_000L
                : phase == Phase.WAITING_FOR_TRADE || phase == Phase.WAITING_FOR_RESULT ? 8_000L : 12_000L;
        if (System.currentTimeMillis() - phaseStarted > phaseTimeout) {
            if ((purchaseMode || sellingMode) && (phase == Phase.NAVIGATING || phase == Phase.WAITING_FOR_MENU
                    || phase == Phase.WAITING_FOR_RESULT)) {
                lastSkipReason = "某位村民寻路或交易菜单响应超时";
                if (!navigateNextVillager(mc)) return;
                return;
            }
            fail(phase == Phase.NAVIGATING ? "前往村民超时" : "等待村民交易界面或服务器确认超时");
            return;
        }

        if (phase == Phase.NAVIGATING) {
            var entity = mc.level.getEntity(targetId);
            if (!(entity instanceof Villager villager) || !villager.isAlive()) {
                if (purchaseMode || sellingMode) { lastSkipReason = "目标村民已离开或卸载"; navigateNextVillager(mc); }
                else fail("目标村民已离开或不再可用");
                return;
            }
            if (mc.player.distanceToSqr(villager) > 4.0 * 4.0) return;
            BaritoneBridge.stop();
            var interaction = mc.gameMode.interact(mc.player, villager,
                    new EntityHitResult(villager), InteractionHand.MAIN_HAND);
            if (!interaction.consumesAction()) {
                if (purchaseMode || sellingMode) { lastSkipReason = "村民没有接受交互"; navigateNextVillager(mc); }
                else fail("已到达村民附近，但村民没有接受交互");
                return;
            }
            phase = Phase.WAITING_FOR_MENU;
            phaseStarted = System.currentTimeMillis();
            return;
        }

        if (phase == Phase.WAITING_FOR_MENU && mc.player.containerMenu instanceof MerchantMenu menu) {
            inspectedVillagers++;
            if (purchaseMode) inspectForTargetItem(mc, menu);
            else if (sellingMode) inspectForSaleItem(mc, menu);
            else {
                BaritoneBridge.Result result = readOffers(menu);
                lastSucceeded = result.success();
                lastReport = result.message();
                phase = Phase.IDLE;
                targetId = null;
                KurumiWebMonitor.log("村民交易查看完成：" + lastReport);
            }
            return;
        }

        if (phase == Phase.WAITING_FOR_RESULT && mc.player.containerMenu instanceof MerchantMenu menu) {
            ItemStack result = menu.getSlot(2).getItem();
            if (!result.isEmpty() && (sellingMode
                    ? itemMatches(result, "minecraft:emerald")
                    : itemMatches(result, requestedItem))) {
                expectedOutputCount = result.getCount();
                usesBeforeTrade = menu.getOffers().get(selectedOfferIndex).getUses();
                if (sellingMode) {
                    if (countMatchingTradeInputs(menu, requestedItem) <= 0) {
                        fail("交易输入栏中没有放入指定出售物品，已停止以避免误交易");
                        return;
                    }
                    expectedInputCount = countSaleCostPerTrade(
                            menu.getOffers().get(selectedOfferIndex), requestedItem);
                    if (expectedInputCount <= 0) {
                        fail("无法从当前报价确认每次实际消耗的出售物品数量，已停止以避免错误统计");
                        return;
                    }
                }
                mc.gameMode.handleContainerInput(menu.containerId, 2, 0, ContainerInput.QUICK_MOVE, mc.player);
                phase = Phase.WAITING_FOR_TRADE;
                phaseStarted = System.currentTimeMillis();
                KurumiWebMonitor.log("自动交易：已对匹配报价发送领取请求，等待服务器确认");
            }
            return;
        }

        if (phase == Phase.WAITING_FOR_TRADE) {
            if (!(mc.player.containerMenu instanceof MerchantMenu menu)) {
                fail("交易界面意外关闭，无法确认交易是否完成；为避免重复消费已停止");
                return;
            }
            if (selectedOfferIndex >= menu.getOffers().size()) {
                fail("交易报价列表发生变化，无法确认交易结果");
                return;
            }
            MerchantOffer offer = menu.getOffers().get(selectedOfferIndex);
            int currentInventoryCount = countInventoryByQuery(mc, requestedItem);
            if (offer.getUses() > usesBeforeTrade || (!sellingMode && currentInventoryCount > inventoryCountBefore)) {
                if (sellingMode) {
                    soldCount += expectedInputCount;
                    KurumiWebMonitor.log("自动出售：服务器已确认出售，累计出售 " + soldCount
                            + "，获得绿宝石 " + (countInventoryItem(mc, "minecraft:emerald") - emeraldsAtSellStart));
                    if (countSaleItemAvailable(mc, menu, requestedItem) <= 0) {
                        finishSale(true, "背包中的 " + requestedItem + " 已售完");
                        return;
                    }
                    if (!offer.isOutOfStock() && hasRequiredSaleItems(mc, menu, offer)
                            && hasInventorySpace(mc, offer.getResult())) {
                        beginSelectedOffer(mc, menu, selectedOfferIndex);
                        return;
                    }
                    if (tryNextSaleOffer(mc, menu, selectedOfferIndex + 1)) return;
                    lastSkipReason = "该村民已无可继续使用的收购报价";
                    navigateNextVillager(mc);
                    return;
                }

                obtainedCount += Math.max(expectedOutputCount, currentInventoryCount - inventoryCountBefore);
                KurumiWebMonitor.log("自动交易：服务器已确认交易，累计获得 " + obtainedCount + "/" + requestedCount);
                if (obtainedCount >= requestedCount) {
                    finishPurchase(true, "交易成功，获得 " + requestedItem + " × " + obtainedCount);
                    return;
                }
                if (!offer.isOutOfStock() && hasRequiredItems(mc, offer)
                        && hasInventorySpace(mc, offer.getResult())) {
                    beginSelectedOffer(mc, menu, selectedOfferIndex);
                    return;
                }
                if (tryNextMatchingOffer(mc, menu, selectedOfferIndex + 1)) return;
                lastSkipReason = "该村民的目标交易已无法继续（材料不足、缺货或背包空间不足）";
                navigateNextVillager(mc);
                return;
            }
            return;
        }
    }

    private static void inspectForTargetItem(Minecraft mc, MerchantMenu menu) {
        for (int i = 0; i < menu.getOffers().size(); i++) {
            MerchantOffer offer = menu.getOffers().get(i);
            if (!itemMatches(offer.getResult(), requestedItem)) continue;
            if (offer.isOutOfStock()) { skippedOutOfStock++; continue; }
            if (!hasRequiredItems(mc, offer)) {
                skippedNoFunds++;
                recordMissingMaterials(mc, offer);
                continue;
            }
            if (!hasInventorySpace(mc, offer.getResult())) {
                lastSkipReason = "背包没有足够空间放入目标物品";
                continue;
            }
            beginSelectedOffer(mc, menu, i);
            return;
        }
        lastSkipReason = "该村民没有可执行的目标物品交易";
        navigateNextVillager(mc);
    }

    private static void inspectForSaleItem(Minecraft mc, MerchantMenu menu) {
        for (int i = 0; i < menu.getOffers().size(); i++) {
            MerchantOffer offer = menu.getOffers().get(i);
            if (!itemMatches(offer.getResult(), "minecraft:emerald")) continue;
            if (!offerBuysItem(offer, requestedItem)) continue;
            if (offer.isOutOfStock()) { skippedOutOfStock++; continue; }
            if (!hasRequiredSaleItems(mc, menu, offer)) { skippedNoFunds++; continue; }
            if (!hasInventorySpace(mc, offer.getResult())) {
                lastSkipReason = "背包没有足够空间接收绿宝石";
                continue;
            }
            beginSelectedOffer(mc, menu, i);
            return;
        }
        lastSkipReason = "该村民没有收购 " + requestedItem + " 并支付绿宝石的可用报价";
        navigateNextVillager(mc);
    }

    private static boolean tryNextSaleOffer(Minecraft mc, MerchantMenu menu, int startIndex) {
        for (int i = startIndex; i < menu.getOffers().size(); i++) {
            MerchantOffer offer = menu.getOffers().get(i);
            if (!itemMatches(offer.getResult(), "minecraft:emerald")
                    || !offerBuysItem(offer, requestedItem) || offer.isOutOfStock()
                    || !hasRequiredSaleItems(mc, menu, offer)
                    || !hasInventorySpace(mc, offer.getResult())) continue;
            beginSelectedOffer(mc, menu, i);
            return true;
        }
        return false;
    }

    private static boolean offerBuysItem(MerchantOffer offer, String query) {
        return itemMatches(offer.getCostA(), query)
                || (!offer.getCostB().isEmpty() && itemMatches(offer.getCostB(), query));
    }

    private static int countMatchingTradeInputs(MerchantMenu menu, String query) {
        int count = 0;
        for (int slotIndex : new int[]{0, 1}) {
            ItemStack stack = menu.getSlot(slotIndex).getItem();
            if (!stack.isEmpty() && itemMatches(stack, query)) count += stack.getCount();
        }
        return count;
    }

    /** Number of requested sale items consumed by one execution of this offer. */
    private static int countSaleCostPerTrade(MerchantOffer offer, String query) {
        int count = 0;
        if (itemMatches(offer.getCostA(), query)) count += offer.getCostA().getCount();
        if (!offer.getCostB().isEmpty() && itemMatches(offer.getCostB(), query))
            count += offer.getCostB().getCount();
        return count;
    }

    private static int countSaleItemAvailable(Minecraft mc, MerchantMenu menu, String query) {
        return countInventoryByQuery(mc, query) + countMatchingTradeInputs(menu, query);
    }

    private static boolean tryNextMatchingOffer(Minecraft mc, MerchantMenu menu, int startIndex) {
        for (int i = startIndex; i < menu.getOffers().size(); i++) {
            MerchantOffer offer = menu.getOffers().get(i);
            if (!itemMatches(offer.getResult(), requestedItem) || offer.isOutOfStock()) continue;
            if (!hasRequiredItems(mc, offer)) {
                skippedNoFunds++;
                recordMissingMaterials(mc, offer);
                continue;
            }
            if (!hasInventorySpace(mc, offer.getResult())) continue;
            beginSelectedOffer(mc, menu, i);
            return true;
        }
        return false;
    }

    private static void beginSelectedOffer(Minecraft mc, MerchantMenu menu, int offerIndex) {
        MerchantOffer offer = menu.getOffers().get(offerIndex);
        if (mc.getConnection() == null) {
            fail("网络连接不可用，无法选择村民交易");
            return;
        }
        selectedOfferIndex = offerIndex;
        usesBeforeTrade = offer.getUses();
        expectedOutputCount = offer.getResult().getCount();
        inventoryCountBefore = countInventoryByQuery(mc, requestedItem);
        menu.setSelectionHint(offerIndex);
        menu.tryMoveItems(offerIndex);
        mc.getConnection().send(new ServerboundSelectTradePacket(offerIndex));
        phase = Phase.WAITING_FOR_RESULT;
        phaseStarted = System.currentTimeMillis();
        completedTradeDescription = stackLabel(offer.getResult()) + "；成本="
                + stackLabel(offer.getCostA())
                + (offer.getCostB().isEmpty() ? "" : " + " + stackLabel(offer.getCostB()));
        KurumiWebMonitor.log("自动交易：选择第 " + (offerIndex + 1) + " 项报价，"
                + completedTradeDescription);
    }

    private static boolean hasRequiredSaleItems(Minecraft mc, MerchantMenu menu, MerchantOffer offer) {
        ItemStack costA = offer.getCostA();
        ItemStack costB = offer.getCostB();
        int availableA = countInventory(mc, costA) + countMatchingTradeInputs(menu,
                BuiltInRegistries.ITEM.getKey(costA.getItem()).toString());
        if (costB.isEmpty()) return availableA >= costA.getCount();
        if (ItemStack.isSameItemSameComponents(costA, costB))
            return availableA >= costA.getCount() + costB.getCount();
        int availableB = countInventory(mc, costB) + countMatchingTradeInputs(menu,
                BuiltInRegistries.ITEM.getKey(costB.getItem()).toString());
        return availableA >= costA.getCount() && availableB >= costB.getCount();
    }

    private static boolean hasRequiredItems(Minecraft mc, MerchantOffer offer) {
        ItemStack costA = offer.getCostA();
        ItemStack costB = offer.getCostB();
        if (costB.isEmpty()) return countInventory(mc, costA) >= costA.getCount();
        if (ItemStack.isSameItemSameComponents(costA, costB))
            return countInventory(mc, costA) >= costA.getCount() + costB.getCount();
        return countInventory(mc, costA) >= costA.getCount()
                && countInventory(mc, costB) >= costB.getCount();
    }

    private static void recordMissingMaterials(Minecraft mc, MerchantOffer offer) {
        recordShortage(mc, offer.getCostA());
        if (!offer.getCostB().isEmpty()) recordShortage(mc, offer.getCostB());
    }

    private static void recordShortage(Minecraft mc, ItemStack cost) {
        if (cost.isEmpty()) return;
        int available = countInventory(mc, cost);
        int missing = Math.max(0, cost.getCount() - available);
        if (missing <= 0) return;
        String itemId = BuiltInRegistries.ITEM.getKey(cost.getItem()).toString();
        if ("minecraft:emerald".equals(itemId)) {
            emeraldShortageDetected = true;
            emeraldsMissing = Math.max(emeraldsMissing, missing);
        }
    }

    private static int countInventoryItem(Minecraft mc, String itemId) {
        if (mc.player == null) return 0;
        int count = 0;
        for (ItemStack stack : mc.player.getInventory().getNonEquipmentItems()) {
            if (!stack.isEmpty()
                    && itemId.equals(BuiltInRegistries.ITEM.getKey(stack.getItem()).toString()))
                count += stack.getCount();
        }
        return count;
    }

    private static int countInventory(Minecraft mc, ItemStack target) {
        if (target.isEmpty() || mc.player == null) return 0;
        int count = 0;
        for (ItemStack stack : mc.player.getInventory().getNonEquipmentItems()) {
            if (!stack.isEmpty() && ItemStack.isSameItemSameComponents(stack, target))
                count += stack.getCount();
        }
        return count;
    }

    private static int countInventoryByQuery(Minecraft mc, String query) {
        if (mc.player == null) return 0;
        int count = 0;
        for (ItemStack stack : mc.player.getInventory().getNonEquipmentItems())
            if (!stack.isEmpty() && itemMatches(stack, query)) count += stack.getCount();
        return count;
    }

    private static boolean hasInventorySpace(Minecraft mc, ItemStack result) {
        if (mc.player == null || result.isEmpty()) return false;
        int room = 0;
        for (ItemStack stack : mc.player.getInventory().getNonEquipmentItems()) {
            if (stack.isEmpty()) room += result.getMaxStackSize();
            else if (ItemStack.isSameItemSameComponents(stack, result))
                room += Math.max(0, stack.getMaxStackSize() - stack.getCount());
        }
        return room >= result.getCount();
    }

    private static boolean itemMatches(ItemStack stack, String query) {
        if (stack == null || stack.isEmpty() || query == null || query.isBlank()) return false;
        String value = query.strip().toLowerCase(Locale.ROOT);
        if (value.startsWith("minecraft:")) value = value.substring("minecraft:".length());
        String id = BuiltInRegistries.ITEM.getKey(stack.getItem()).toString().toLowerCase(Locale.ROOT);
        String path = BuiltInRegistries.ITEM.getKey(stack.getItem()).getPath().toLowerCase(Locale.ROOT);
        String display = stack.getHoverName().getString().toLowerCase(Locale.ROOT);
        return id.equals("minecraft:" + value) || id.equals(value) || path.equals(value)
                || display.equals(value) || display.contains(value);
    }

    private static String stackLabel(ItemStack stack) {
        if (stack.isEmpty()) return "无";
        return stack.getHoverName().getString() + " ×" + stack.getCount();
    }

    private static String normalizeProfession(String input) {
        if (input == null || input.isBlank()) return "";
        String value = input.strip().toLowerCase(Locale.ROOT);
        if (value.startsWith("minecraft:")) value = value.substring("minecraft:".length());
        return switch (value) {
            case "图书管理员", "图书管理员村民" -> "librarian";
            case "盔甲匠", "盔甲商", "护甲匠" -> "armorer";
            case "屠夫" -> "butcher";
            case "制图师", "地图师" -> "cartographer";
            case "牧师", "神父" -> "cleric";
            case "农民", "农夫" -> "farmer";
            case "渔夫" -> "fisherman";
            case "制箭师", "箭匠" -> "fletcher";
            case "皮匠", "皮革匠" -> "leatherworker";
            case "石匠" -> "mason";
            case "牧羊人", "牧羊师" -> "shepherd";
            case "工具匠", "工具铁匠" -> "toolsmith";
            case "武器匠", "武器铁匠" -> "weaponsmith";
            case "傻子村民", "傻瓜村民" -> "nitwit";
            case "无职业", "失业村民" -> "none";
            default -> value;
        };
    }

    private static BaritoneBridge.Result readOffers(MerchantMenu menu) {
        JsonObject report = new JsonObject();
        report.addProperty("success", true);
        report.addProperty("merchant", "村民");
        JsonArray offers = new JsonArray();
        var list = menu.getOffers();
        for (int i = 0; i < list.size(); i++) {
            MerchantOffer offer = list.get(i);
            JsonObject item = new JsonObject();
            item.addProperty("index", i + 1);
            item.add("cost_a", stackDetails(offer.getCostA()));
            item.add("base_cost_a", stackDetails(offer.getBaseCostA()));
            ItemStack costB = offer.getCostB();
            if (!costB.isEmpty()) item.add("cost_b", stackDetails(costB));
            item.add("result", stackDetails(offer.getResult()));
            item.addProperty("uses", offer.getUses());
            item.addProperty("max_uses", offer.getMaxUses());
            item.addProperty("out_of_stock", offer.isOutOfStock());
            offers.add(item);
        }
        report.addProperty("offer_count", offers.size());
        report.add("offers", offers);
        report.addProperty("note", "仅读取交易信息，没有执行任何交易，也没有消耗物品");
        return new BaritoneBridge.Result(true, report.toString());
    }

    private static JsonObject stackDetails(ItemStack stack) {
        JsonObject item = new JsonObject();
        item.addProperty("item_id", BuiltInRegistries.ITEM.getKey(stack.getItem()).toString());
        item.addProperty("name", stack.getHoverName().getString());
        item.addProperty("count", stack.getCount());
        return item;
    }

    private static void finishSale(boolean success, String summary) {
        Minecraft mc = Minecraft.getInstance();
        int remainingItems = mc.player == null ? 0 : countInventoryByQuery(mc, requestedItem);
        if (mc.player != null && mc.player.containerMenu instanceof MerchantMenu menu) {
            remainingItems += countMatchingTradeInputs(menu, requestedItem);
            mc.player.closeContainer();
        }
        BaritoneBridge.stop();
        int emeraldsNow = countInventoryItem(mc, "minecraft:emerald");
        JsonObject report = new JsonObject();
        report.addProperty("success", success);
        report.addProperty("mode", "sell_all_for_emeralds");
        report.addProperty("sold_item", requestedItem);
        report.addProperty("sold_count", soldCount);
        report.addProperty("emeralds_at_start", emeraldsAtSellStart);
        report.addProperty("emeralds_now", emeraldsNow);
        report.addProperty("emeralds_earned", Math.max(0, emeraldsNow - emeraldsAtSellStart));
        report.addProperty("remaining_item_count", remainingItems);
        report.addProperty("villagers_inspected", inspectedVillagers);
        report.addProperty("villagers_total", candidates.size());
        report.addProperty("skipped_out_of_stock", skippedOutOfStock);
        report.addProperty("summary", summary);
        if (!lastSkipReason.isBlank()) report.addProperty("last_skip_reason", lastSkipReason);
        lastSucceeded = success;
        lastReport = report.toString();
        KurumiWebMonitor.log("村民自动出售完成：" + lastReport);
        resetTask();
    }

    private static void finishPurchase(boolean success, String summary) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.player != null && mc.player.containerMenu instanceof MerchantMenu)
            mc.player.closeContainer();
        BaritoneBridge.stop();
        JsonObject report = new JsonObject();
        report.addProperty("success", success);
        report.addProperty("target_item", requestedItem);
        report.addProperty("requested_count", requestedCount);
        report.addProperty("obtained_count", obtainedCount);
        report.addProperty("villagers_inspected", inspectedVillagers);
        if (!selectedVillagerUuid.isBlank()) report.addProperty("trader_uuid", selectedVillagerUuid);
        if (!selectedVillagerProfession.isBlank()) report.addProperty("trader_profession", selectedVillagerProfession);
        if (!selectedVillagerPosition.isBlank()) report.addProperty("trader_position", selectedVillagerPosition);
        if (!completedTradeDescription.isBlank()) report.addProperty("trade", completedTradeDescription);
        report.addProperty("villagers_total", candidates.size());
        report.addProperty("skipped_no_funds", skippedNoFunds);
        report.addProperty("skipped_out_of_stock", skippedOutOfStock);
        report.addProperty("emeralds_available_at_start", emeraldsAvailable);
        report.addProperty("emerald_shortage_detected", emeraldShortageDetected);
        if (emeraldShortageDetected) report.addProperty("emeralds_missing_for_matching_offer", emeraldsMissing);
        report.addProperty("summary", summary);
        if (!lastSkipReason.isBlank()) report.addProperty("last_skip_reason", lastSkipReason);
        lastSucceeded = success;
        lastReport = report.toString();
        KurumiWebMonitor.log("自动交易完成：" + lastReport);
        resetTask();
    }

    private static void fail(String reason) {
        if (phase == Phase.NAVIGATING) BaritoneBridge.stop();
        if (sellingMode) {
            finishSale(false, reason + "；已出售 " + soldCount + " 个 " + requestedItem);
            return;
        }
        if (purchaseMode) {
            finishPurchase(false, reason + "；已获得 " + obtainedCount + "/" + requestedCount);
            return;
        }
        lastSucceeded = false;
        JsonObject report = new JsonObject();
        report.addProperty("success", false);
        report.addProperty("message", reason);
        lastReport = report.toString();
        KurumiWebMonitor.log("村民交易查看失败：" + reason);
        resetTask();
    }
}
