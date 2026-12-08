package com.liguyano.mcaimod.client;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import net.minecraft.client.Minecraft;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.inventory.MerchantMenu;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.phys.EntityHitResult;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.common.NeoForge;

import java.util.UUID;
import java.util.Comparator;
import java.util.List;

/** Identify nearby villagers by UUID, then inspect only the explicitly selected villager. */
public final class KurumiVillagerTradeBridge {
    private enum Phase { IDLE, NAVIGATING, WAITING_FOR_MENU }
    private static Phase phase = Phase.IDLE;
    private static UUID targetId;
    private static long phaseStarted;
    private static boolean lastSucceeded;
    private static String lastReport = "{\"success\":false,\"message\":\"尚未查看村民交易\"}";

    private KurumiVillagerTradeBridge() {}

    public static void install() {
        NeoForge.EVENT_BUS.addListener(KurumiVillagerTradeBridge::tick);
    }

    public static boolean busy() { return phase != Phase.IDLE; }
    public static boolean lastSucceeded() { return lastSucceeded; }
    public static String lastReport() { return lastReport; }

    public static void cancel() {
        if (phase == Phase.NAVIGATING) BaritoneBridge.stop();
        phase = Phase.IDLE;
        targetId = null;
    }

    /** Return nearby villagers with stable UUIDs so the model can ask the player which one to inspect. */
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
        report.addProperty("note", "UUID 是本次世界中识别村民的唯一标识；先让玩家确认目标，再使用该 UUID 查看交易");
        String json = report.toString();
        KurumiWebMonitor.log("村民扫描：" + villagers.size() + " 位，已返回职业、坐标和 UUID");
        return new BaritoneBridge.Result(true, json);
    }

    /**
     * Inspect the nearest villager matching an optional profession filter.
     * Empty/null profession intentionally means the nearest villager of any profession.
     */
    public static BaritoneBridge.Result start(String professionFilter) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null || mc.level == null || mc.gameMode == null)
            return new BaritoneBridge.Result(false, "尚未进入游戏");
        if (busy()) return new BaritoneBridge.Result(false, "正在查看另一位村民的交易");

        String requestedProfession = normalizeProfession(professionFilter);
        Villager selected = null;
        double bestDistance = 32.0 * 32.0;
        for (Villager villager : mc.level.getEntitiesOfClass(Villager.class,
                mc.player.getBoundingBox().inflate(32.0), entity -> entity.isAlive())) {
            String professionId = BuiltInRegistries.VILLAGER_PROFESSION
                    .getKey(villager.getVillagerData().profession().value()).getPath().toLowerCase(java.util.Locale.ROOT);
            if (!requestedProfession.isEmpty()
                    && !professionMatches(requestedProfession, professionId)) continue;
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
            else return new BaritoneBridge.Result(false, "请先关闭当前容器，再查看村民交易");
        }

        targetId = selected.getUUID();
        var move = BaritoneBridge.gotoCoordinates(
                selected.getBlockX(), selected.getBlockY(), selected.getBlockZ());
        if (!move.success()) {
            targetId = null;
            return new BaritoneBridge.Result(false, "无法前往目标村民：" + move.message());
        }
        phase = Phase.NAVIGATING;
        phaseStarted = System.currentTimeMillis();
        lastSucceeded = false;
        lastReport = "{\"success\":false,\"message\":\"正在前往目标村民\"}";
        String professionId = BuiltInRegistries.VILLAGER_PROFESSION
                .getKey(selected.getVillagerData().profession().value()).toString();
        String targetName = selected.hasCustomName() ? selected.getCustomName().getString() : "村民";
        KurumiWebMonitor.log("村民交易：目标=" + targetName + "，职业=" + professionId
                + "，坐标=" + selected.blockPosition() + "，距离="
                + String.format(java.util.Locale.ROOT, "%.1f", Math.sqrt(bestDistance)) + "格");
        return new BaritoneBridge.Result(true, "已选择最近的目标村民：" + professionId
                + "，坐标=" + selected.blockPosition() + "，正在前往并查看交易");
    }

    private static String normalizeProfession(String input) {
        if (input == null || input.isBlank()) return "";
        String value = input.strip().toLowerCase(java.util.Locale.ROOT);
        if (value.startsWith("minecraft:")) value = value.substring("minecraft:".length());
        return switch (value) {
            case "图书管理员", "图书管理员村民", "bibliotekar" -> "librarian";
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

    private static boolean professionMatches(String requested, String actual) {
        return requested.equals(actual);
    }

    private static void tick(ClientTickEvent.Post event) {
        if (phase == Phase.IDLE) return;
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null || mc.level == null || mc.gameMode == null) {
            fail("玩家已离开世界");
            return;
        }
        if (System.currentTimeMillis() - phaseStarted > 90_000L) {
            fail(phase == Phase.NAVIGATING ? "前往村民超时" : "等待村民交易界面超时");
            return;
        }
        if (phase == Phase.NAVIGATING) {
            var entity = mc.level.getEntity(targetId);
            if (!(entity instanceof Villager villager) || !villager.isAlive()) {
                fail("目标村民已离开或不再可用");
                return;
            }
            if (mc.player.distanceToSqr(villager) > 4.0 * 4.0) return;
            BaritoneBridge.stop();
            var interaction = mc.gameMode.interact(mc.player, villager,
                    new EntityHitResult(villager), InteractionHand.MAIN_HAND);
            if (!interaction.consumesAction()) {
                fail("已到达村民附近，但村民没有接受交互");
                return;
            }
            phase = Phase.WAITING_FOR_MENU;
            phaseStarted = System.currentTimeMillis();
            KurumiWebMonitor.log("村民交易：已交互，等待交易界面同步");
            return;
        }
        if (mc.player.containerMenu instanceof MerchantMenu menu) {
            BaritoneBridge.stop();
            BaritoneBridge.Result result = readOffers(menu);
            lastSucceeded = result.success();
            lastReport = result.message();
            phase = Phase.IDLE;
            targetId = null;
            KurumiWebMonitor.log("村民交易查看完成：" + lastReport);
        }
    }

    private static BaritoneBridge.Result readOffers(MerchantMenu menu) {
        JsonObject report = new JsonObject();
        report.addProperty("success", true);
        report.addProperty("merchant", "村民");
        JsonArray offers = new JsonArray();
        var list = menu.getOffers();
        for (int i = 0; i < list.size(); i++) {
            var offer = list.get(i);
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
        String json = report.toString();
        return new BaritoneBridge.Result(true, json);
    }

    private static JsonObject stackDetails(ItemStack stack) {
        JsonObject item = new JsonObject();
        item.addProperty("item_id", BuiltInRegistries.ITEM.getKey(stack.getItem()).toString());
        item.addProperty("name", stack.getHoverName().getString());
        item.addProperty("count", stack.getCount());
        return item;
    }

    private static void fail(String reason) {
        if (phase == Phase.NAVIGATING) BaritoneBridge.stop();
        lastSucceeded = false;
        JsonObject report = new JsonObject();
        report.addProperty("success", false);
        report.addProperty("message", reason);
        lastReport = report.toString();
        KurumiWebMonitor.log("村民交易查看失败：" + reason);
        phase = Phase.IDLE;
        targetId = null;
    }
}
