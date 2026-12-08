package com.liguyano.mcaimod.client;

import net.minecraft.client.Minecraft;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.monster.Enemy;
import net.minecraft.world.item.ItemStack;

/** Model-free response to hunger, nearby hostile mobs, and attacks. Runs on the client tick thread. */
public final class KurumiSurvivalBridge {
    private static int tickCount, threatScanTicks, previousFood = 20, previousSlot, swappedSlot = -1;
    private static float previousHealth = -1;
    private static boolean eating, awaitingEquip, wasUsing;
    private static final KurumiSurvivalPolicy.HungerNotice hungerNotice = new KurumiSurvivalPolicy.HungerNotice();
    private static int equipTicks;
    private static boolean warnedNoFood;
    private static String foodId;
    private static long eatingStarted;

    private KurumiSurvivalBridge() {}

    public static boolean eating() { return eating; }

    record ThreatPosition(String name, double x, double z, double distanceSquared) {}

    /** Returns the nearest loaded hostile mob within the requested horizontal radius. */
    static ThreatPosition nearestHostile(double radius) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null || mc.level == null || radius <= 0) return null;
        var bounds = mc.player.getBoundingBox().inflate(radius, Math.max(4.0, radius * 0.5), radius);
        Mob nearest = null;
        double best = radius * radius;
        for (Mob mob : mc.level.getEntitiesOfClass(Mob.class, bounds,
                entity -> entity.isAlive() && entity instanceof Enemy)) {
            double distance = mc.player.distanceToSqr(mob);
            if (distance <= best) { best = distance; nearest = mob; }
        }
        return nearest == null ? null : new ThreatPosition(nearest.getName().getString(),
                nearest.getX(), nearest.getZ(), best);
    }

    public static void reset() {
        BaritoneBridge.resumeAfterFood();
        eating = false;
        hungerNotice.reset();
        awaitingEquip = false;
        foodId = null;
        warnedNoFood = false;
        swappedSlot = -1;
        previousHealth = -1;
        previousFood = 20;
        tickCount = 0;
        threatScanTicks = 0;
    }

    private static void talk(String message) {
        var mc = Minecraft.getInstance();
        KurumiWebMonitor.log("生存中断: " + message);
        if (mc.getConnection() != null) KurumiSpeech.say(message);
    }

    public static void tick(boolean enabled) {
        Minecraft mc = Minecraft.getInstance();
        if (!enabled || mc.player == null || mc.gameMode == null || mc.level == null) {
            if (eating) KurumiItemUseBridge.cancel();
            reset();
            return;
        }
        float health = mc.player.getHealth();
        // Compare actual health loss, rather than hurtTime (which lasts multiple ticks).
        if (previousHealth >= 0 && health < previousHealth) {
            var attacker = mc.player.getLastHurtByMob();
            // LastHurtByMob is often null for projectiles, players, environmental
            // damage, and on some multiplayer servers. Never require it to flee.
            double attackerX = mc.player.getX() - Math.cos(Math.toRadians(mc.player.getYRot())) * 2;
            double attackerZ = mc.player.getZ() - Math.sin(Math.toRadians(mc.player.getYRot())) * 2;
            if (attacker != null && attacker.isAlive()) {
                attackerX = attacker.getX();
                attackerZ = attacker.getZ();
            }
            KurumiWebMonitor.log("生存检测：血量 " + previousHealth + " -> " + health
                    + "；攻击者=" + (attacker == null ? "未知" : attacker.getName().getString()));
            if (eating) finishEating(false);
            previousHealth = health;
            KurumiClientController.onSurvivalAttack(attackerX, attackerZ);
            return;
        }
        previousHealth = health;
        // Threat detection is local and model-free. It runs before hunger/eating work,
        // so a nearby hostile can interrupt a non-combat activity without waiting for damage.
        if (++threatScanTicks % 5 == 0 && !KurumiClientController.isFleeing()) {
            ThreatPosition threat = nearestHostile(KurumiSurvivalPolicy.PROACTIVE_FLEE_RADIUS);
            if (threat != null && KurumiSurvivalPolicy.shouldFleeFromThreat(threat.distanceSquared())) {
                KurumiWebMonitor.log("生存预警：发现附近敌对生物 " + threat.name()
                        + "，距离约 " + String.format(java.util.Locale.ROOT, "%.1f",
                        Math.sqrt(threat.distanceSquared())) + " 格；提前撤退");
                if (eating) finishEating(false);
                KurumiClientController.onSurvivalThreat(threat.x(), threat.z(), threat.name());
                return;
            }
        }
        if (eating) { tickEating(); return; }
        if (++tickCount % 10 != 0 || KurumiItemUseBridge.busy()
                || mc.player.containerMenu != mc.player.inventoryMenu || mc.player.isUsingItem()) return;
        int level = mc.player.getFoodData().getFoodLevel();
        previousFood = level;
        hungerNotice.updateFoodLevel(level);
        if (!KurumiSurvivalPolicy.needsFood(level, mc.player.getFoodData().needsFood(), false)) return;
        int slot = -1;
        int bestNutrition = -1;
        for (int i = 0; i < 36; i++) {
            ItemStack item = mc.player.getInventory().getItem(i);
            var food = item.get(DataComponents.FOOD);
            if (food != null && food.nutrition() > bestNutrition) {
                slot = i;
                bestNutrition = food.nutrition();
            }
        }
        if (slot == -1) {
            if (!warnedNoFood) {
                warnedNoFood = true;
                talk("ご主人さま〜、おなかぺこぺこですぅ……食べ物がありませんっ！");
            }
            return;
        }
        // Food is available again: allow one fresh warning if it later runs out.
        warnedNoFood = false;
        BaritoneBridge.pauseForFood();
        foodId = BuiltInRegistries.ITEM.getKey(mc.player.getInventory().getItem(slot).getItem()).toString();
        previousSlot = mc.player.getInventory().getSelectedSlot();
        swappedSlot = slot >= 9 ? slot : -1;
        if (slot >= 9) {
            mc.gameMode.handleContainerInput(mc.player.inventoryMenu.containerId,
                    slot, previousSlot, ContainerInput.SWAP, mc.player);
        } else mc.player.getInventory().setSelectedSlot(slot);
        eating = true;
        awaitingEquip = true;
        equipTicks = 2;
        wasUsing = false;
        eatingStarted = System.currentTimeMillis();
        if (hungerNotice.firstWarning())
            talk("ご主人さま、ちょっとごはんを食べますねっ。すぐ戻ります♪");
    }

    private static void tickEating() {
        var mc = Minecraft.getInstance();
        if (mc.player == null) { reset(); return; }
        if (System.currentTimeMillis() - eatingStarted > 12_000) { finishEating(false); return; }
        if (awaitingEquip) {
            if (--equipTicks > 0) return;
            awaitingEquip = false;
            var result = KurumiItemUseBridge.use(foodId);
            if (!result.success()) finishEating(false);
            return;
        }
        if (KurumiItemUseBridge.busy()) {
            if (mc.player.isUsingItem()) wasUsing = true;
            return;
        }
        finishEating(KurumiItemUseBridge.lastSucceeded() || mc.player.getFoodData().getFoodLevel() > previousFood);
    }

    private static void finishEating(boolean success) {
        var mc = Minecraft.getInstance();
        if (KurumiItemUseBridge.busy()) KurumiItemUseBridge.cancel();
        if (mc.player != null && mc.gameMode != null) {
            if (swappedSlot >= 9 && mc.player.containerMenu == mc.player.inventoryMenu)
                mc.gameMode.handleContainerInput(mc.player.inventoryMenu.containerId,
                        swappedSlot, previousSlot, ContainerInput.SWAP, mc.player);
            mc.player.getInventory().setSelectedSlot(previousSlot);
        }
        eating = false;
        awaitingEquip = false;
        swappedSlot = -1;
        foodId = null;
        tickCount = 0;
        BaritoneBridge.resumeAfterFood();
        KurumiWebMonitor.log(success ? "生存进食完成，继续先前任务" : "生存进食未成功，恢复先前任务");
    }
}
