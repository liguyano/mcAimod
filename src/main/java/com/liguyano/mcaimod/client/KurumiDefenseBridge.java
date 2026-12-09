package com.liguyano.mcaimod.client;

import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.monster.Enemy;
import net.minecraft.world.item.AxeItem;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.BowItem;
import net.minecraft.world.item.CrossbowItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.TridentItem;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import java.util.ArrayList;
import java.util.List;

/** Owner-configured safe-place return, emergency shelter, and bounded fallback flee. */
public final class KurumiDefenseBridge {
    private enum Mode { IDLE, RETURNING, EQUIPPING, BUILDING, SAFE_WAIT, FLEEING, FLEE_WAIT }
    private static final double SAFE_RETURN_RADIUS = 128.0;
    private static final double SAFE_RETURN_VERTICAL = 32.0;
    private static final long CLEAR_CONFIRM_MS = 4_000L;
    private static final long FLEE_RETRY_MS = 8_000L;
    private static final long PLACE_CONFIRM_MS = 1_500L;

    private static Mode mode = Mode.IDLE;
    private static boolean askedForSafePlace;
    private static long clearSince, lastMoveAt, pendingAt, equipStarted;
    private static List<BlockPos> buildTargets = List.of();
    private static int buildIndex;
    private static BlockPos pendingPos;
    private static String blockItemId = "", blockId = "";
    private static int previousHotbar = -1, swappedInventorySlot = -1, swappedHotbarSlot = -1;
    private static String threatName = "";

    public static boolean active() { return mode != Mode.IDLE; }

    /** Called by the owner's chat command. Saves the owner's current position in this dimension. */
    public static boolean handleOwnerMessage(String message) {
        if (message == null) return false;
        String body = message.strip().replaceFirst("(?i)^kurumi[，,：: ]*", "").strip();
        boolean save = List.of("把这里设为安全地点", "把这里设置为安全地点", "记住这里为安全地点",
                "将这里设为安全地点", "将这里设置为安全地点", "把当前位置设为安全地点",
                "记住这个位置为安全地点", "这里作为安全地点", "设为安全地点").contains(body);
        boolean clear = List.of("删除安全地点", "清除安全地点", "忘记安全地点").contains(body);
        if (!save && !clear) return false;
        Minecraft mc = Minecraft.getInstance();
        if (clear) {
            boolean deleted = KurumiSafeLocationStore.clear();
            askedForSafePlace = false;
            KurumiSpeech.say(deleted ? "ご主人さま、安全地点の記憶を消しました。" : "安全地点の記憶を削除できませんでした。");
            return true;
        }
        if (mc.level == null || mc.getConnection() == null) {
            KurumiSpeech.say("主人~，现在还无法读取安全地点，请稍后再试。");
            return true;
        }
        net.minecraft.world.entity.player.Player owner = null;
        for (var player : mc.level.players()) {
            if ("SekaiSaionji".equalsIgnoreCase(player.getGameProfile().name())) {
                owner = player;
                break;
            }
        }
        if (owner == null) {
            KurumiSpeech.say("主人~，我现在看不到您，暂时无法记录安全地点。");
            return true;
        }
        var location = new KurumiSafeLocationStore.Location(
                mc.level.dimension().identifier().toString(),
                owner.getBlockX(), owner.getBlockY(), owner.getBlockZ());
        if (KurumiSafeLocationStore.save(location)) {
            askedForSafePlace = false;
            KurumiSpeech.say("记住啦，主人~！安全地点已记录在 (" + location.x() + ", "
                    + location.y() + ", " + location.z() + ")。以后遇到危险，我会优先往这里撤退！");
            KurumiWebMonitor.log("主人设置安全地点：" + location);
        } else {
            KurumiSpeech.say("主人~，安全地点保存失败了，请检查配置目录权限。");
        }
        return true;
    }

    public static void start(double threatX, double threatZ, String name) {
        cancel();
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null || mc.level == null) return;
        threatName = name == null ? "未知敌对生物" : name;
        var safe = KurumiSafeLocationStore.load();
        if (safe == null || !safe.dimension().equals(mc.level.dimension().identifier().toString())) {
            promptSafePlace();
        } else {
            double dx = mc.player.getX() - (safe.x() + 0.5);
            double dz = mc.player.getZ() - (safe.z() + 0.5);
            double dy = mc.player.getY() - safe.y();
            double distance = Math.sqrt(dx * dx + dz * dz);
            if (distance <= SAFE_RETURN_RADIUS && Math.abs(dy) <= SAFE_RETURN_VERTICAL) {
                BaritoneBridge.Result result = KurumiGotoBridge.start(safe.x(), safe.y(), safe.z());
                if (result.success()) {
                    mode = KurumiGotoBridge.busy() ? Mode.RETURNING : Mode.SAFE_WAIT;
                    lastMoveAt = System.currentTimeMillis();
                    KurumiWebMonitor.log("生存防御：安全地点在 " + String.format(java.util.Locale.ROOT, "%.1f", distance)
                            + " 格内，优先返回主人设置的安全地点；" + result.message());
                    speak("主人~，我记得安全地点！先回那里躲一躲。");
                    return;
                }
                KurumiWebMonitor.log("生存防御：无法开始返回安全地点，改用应急方案：" + result.message());
            }
        }
        if (!hasWeapon(mc)) {
            if (beginShelter(mc)) {
                speak("主人~，安全地点有点远，而且我没有武器！先用方块搭个小堡垒保护自己。");
                return;
            }
            speak("主人~，我没有武器，也没有足够的完整方块搭掩体，只能先尽量逃离怪物！");
        } else {
            speak("主人~，安全地点暂时无法到达，我先拉开和怪物的距离！");
        }
        beginFlee(mc, threatX, threatZ);
    }

    private static void promptSafePlace() {
        if (askedForSafePlace) return;
        askedForSafePlace = true;
        speak("主人~，我还没有记住安全地点。请带我到您认为安全的地方，然后在聊天里说“把这里设为安全地点”，我就会记住啦！");
    }

    private static void speak(String message) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.getConnection() != null) KurumiSpeech.say(message, "fear");
    }

    private static boolean hasWeapon(Minecraft mc) {
        if (mc.player == null) return false;
        for (int i = 0; i < 36; i++) {
            ItemStack stack = mc.player.getInventory().getItem(i);
            if (stack.isEmpty()) continue;
            var item = stack.getItem();
            String path = BuiltInRegistries.ITEM.getKey(item).getPath();
            if (path.endsWith("_sword") || item instanceof AxeItem || item instanceof BowItem
                    || item instanceof CrossbowItem || item instanceof TridentItem) return true;
        }
        return false;
    }

    private static void beginFlee(Minecraft mc, double threatX, double threatZ) {
        int[] target = KurumiSurvivalPolicy.fleeTarget(mc.player.getX(), mc.player.getZ(), threatX, threatZ);
        var result = KurumiGotoBridge.start(target[0], mc.player.blockPosition().getY(), target[1]);
        mode = KurumiGotoBridge.busy() ? Mode.FLEEING : Mode.FLEE_WAIT;
        lastMoveAt = System.currentTimeMillis();
        KurumiWebMonitor.log("生存防御：执行远离敌对生物的撤离路线；" + result.message());
    }

    private static boolean beginShelter(Minecraft mc) {
        if (mc.player == null || mc.level == null || mc.gameMode == null
                || mc.player.containerMenu != mc.player.inventoryMenu) return false;
        BlockPos center = mc.player.blockPosition();
        List<BlockPos> full = layout(center, true);
        List<BlockPos> compact = layout(center, false);
        List<BlockPos> fullMissing = missingTargets(mc, full);
        List<BlockPos> compactMissing = missingTargets(mc, compact);
        if (allCovered(mc, full) || allCovered(mc, compact)) {
            mode = Mode.SAFE_WAIT;
            return true;
        }
        int selectedSlot = -1;
        boolean useFull = false;
        for (int i = 0; i < 36; i++) {
            ItemStack stack = mc.player.getInventory().getItem(i);
            if (stack.isEmpty() || !(stack.getItem() instanceof BlockItem)) continue;
            if (!safeBuildingBlock(mc, (BlockItem) stack.getItem(), center)) continue;
            if (stack.getCount() >= fullMissing.size() && !fullMissing.isEmpty()) {
                selectedSlot = i;
                useFull = true;
                break;
            }
            if (selectedSlot < 0 && stack.getCount() >= compactMissing.size() && !compactMissing.isEmpty())
                selectedSlot = i;
        }
        if (selectedSlot < 0) return false;
        List<BlockPos> chosen = useFull ? fullMissing : compactMissing;
        if (chosen.isEmpty()) {
            mode = Mode.SAFE_WAIT;
            return true;
        }
        previousHotbar = mc.player.getInventory().getSelectedSlot();
        ItemStack sourceStack = mc.player.getInventory().getItem(selectedSlot);
        if (sourceStack.isEmpty() || !(sourceStack.getItem() instanceof BlockItem)) return false;
        blockItemId = BuiltInRegistries.ITEM.getKey(sourceStack.getItem()).toString();
        blockId = BuiltInRegistries.BLOCK.getKey(((BlockItem) sourceStack.getItem()).getBlock()).toString();
        buildTargets = List.copyOf(chosen);
        buildIndex = 0;
        pendingPos = null;
        pendingAt = 0;
        if (selectedSlot >= 9) {
            if (mc.player.containerMenu != mc.player.inventoryMenu) return false;
            swappedInventorySlot = selectedSlot;
            swappedHotbarSlot = previousHotbar;
            mc.gameMode.handleContainerInput(mc.player.inventoryMenu.containerId,
                    selectedSlot, previousHotbar, net.minecraft.world.inventory.ContainerInput.SWAP, mc.player);
            equipStarted = System.currentTimeMillis();
            mode = Mode.EQUIPPING;
        } else {
            mc.player.getInventory().setSelectedSlot(selectedSlot);
            mode = Mode.BUILDING;
        }
        KurumiWebMonitor.log("生存防御：选择 " + blockItemId + " 搭建临时掩体，待放置 " + buildTargets.size() + " 格");
        return true;
    }

    private static boolean safeBuildingBlock(Minecraft mc, BlockItem item, BlockPos sample) {
        String id = BuiltInRegistries.ITEM.getKey(item).getPath();
        if (id.contains("sand") || id.contains("gravel") || id.contains("concrete_powder")
                || id.equals("tnt") || id.contains("anvil") || id.contains("scaffolding")
                || id.contains("powder_snow") || id.contains("slime") || id.contains("honey")) return false;
        var state = item.getBlock().defaultBlockState();
        if (!state.getFluidState().isEmpty()) return false;
        for (Direction direction : Direction.values()) {
            if (!state.isFaceSturdy(mc.level, sample, direction)) return false;
        }
        return true;
    }

    private static List<BlockPos> layout(BlockPos center, boolean full) {
        List<BlockPos> result = new ArrayList<>();
        if (full) {
            for (int y = 0; y <= 1; y++)
                for (int dx = -1; dx <= 1; dx++)
                    for (int dz = -1; dz <= 1; dz++)
                        if (Math.max(Math.abs(dx), Math.abs(dz)) == 1)
                            result.add(center.offset(dx, y, dz).immutable());
            // Place roof perimeter first, then the center tile supported from a side.
            for (int dx = -1; dx <= 1; dx++)
                for (int dz = -1; dz <= 1; dz++)
                    if (Math.max(Math.abs(dx), Math.abs(dz)) == 1)
                        result.add(center.offset(dx, 2, dz).immutable());
            result.add(center.above(2).immutable());
        } else {
            int[][] sides = {{1,0},{-1,0},{0,1},{0,-1}};
            for (int y = 0; y <= 1; y++)
                for (int[] side : sides) result.add(center.offset(side[0], y, side[1]).immutable());
            for (int[] side : sides) result.add(center.offset(side[0], 2, side[1]).immutable());
            result.add(center.above(2).immutable());
        }
        return result;
    }

    private static boolean allCovered(Minecraft mc, List<BlockPos> layout) {
        for (BlockPos pos : layout) {
            if (!mc.level.hasChunkAt(pos) || !isFullCube(mc, mc.level.getBlockState(pos), pos)) return false;
        }
        return true;
    }

    private static List<BlockPos> missingTargets(Minecraft mc, List<BlockPos> layout) {
        List<BlockPos> missing = new ArrayList<>();
        for (BlockPos pos : layout) {
            if (!mc.level.hasChunkAt(pos)) return List.of();
            var state = mc.level.getBlockState(pos);
            if (state.canBeReplaced()) missing.add(pos);
            else if (!isFullCube(mc, state, pos)) return List.of();
        }
        return missing;
    }

    private static boolean isFullCube(Minecraft mc, net.minecraft.world.level.block.state.BlockState state, BlockPos pos) {
        if (state.isAir() || !state.getFluidState().isEmpty()) return false;
        for (Direction direction : Direction.values())
            if (!state.isFaceSturdy(mc.level, pos, direction)) return false;
        return true;
    }

    private static void tickEquip(Minecraft mc) {
        if (blockItemId.equals(BuiltInRegistries.ITEM.getKey(mc.player.getMainHandItem().getItem()).toString())) {
            mode = Mode.BUILDING;
            return;
        }
        if (System.currentTimeMillis() - equipStarted > 4_000L)
            failShelter("从背包交换方块到主手后，4秒内未收到服务器同步");
    }

    private static void tickBuild(Minecraft mc) {
        if (mc.player == null || mc.level == null || mc.gameMode == null) { failShelter("玩家状态不可用"); return; }
        if (pendingPos != null) {
            if (blockId.equals(BuiltInRegistries.BLOCK.getKey(mc.level.getBlockState(pendingPos).getBlock()).toString())) {
                buildIndex++;
                pendingPos = null;
            } else if (System.currentTimeMillis() - pendingAt > PLACE_CONFIRM_MS) {
                failShelter("服务器未确认在 " + pendingPos.toShortString() + " 放置方块");
                return;
            } else return;
        }
        while (buildIndex < buildTargets.size()) {
            BlockPos target = buildTargets.get(buildIndex);
            if (!mc.level.hasChunkAt(target)) { failShelter("掩体目标区块未加载"); return; }
            var state = mc.level.getBlockState(target);
            if (!state.canBeReplaced()) {
                if (isFullCube(mc, state, target)) { buildIndex++; continue; }
                failShelter("掩体位置被非完整方块占据：" + target.toShortString());
                return;
            }
            if (mc.player.getBoundingBox().intersects(new AABB(target))) {
                failShelter("掩体位置与玩家碰撞：" + target.toShortString());
                return;
            }
            BlockPos support = null;
            Direction face = null;
            for (Direction direction : Direction.values()) {
                BlockPos candidate = target.relative(direction);
                if (!mc.level.hasChunkAt(candidate)) continue;
                if (mc.level.getBlockState(candidate).isFaceSturdy(mc.level, candidate, direction.getOpposite())) {
                    support = candidate;
                    face = direction.getOpposite();
                    break;
                }
            }
            if (support == null) { failShelter("找不到放置支撑面：" + target.toShortString()); return; }
            Vec3 hit = Vec3.atCenterOf(support).add(face.getStepX() * 0.5,
                    face.getStepY() * 0.5, face.getStepZ() * 0.5);
            if (mc.player.getEyePosition().distanceToSqr(hit) > 4.5 * 4.5) {
                failShelter("掩体位置超出放置距离：" + target.toShortString());
                return;
            }
            ItemStack held = mc.player.getMainHandItem();
            if (held.isEmpty() || !(held.getItem() instanceof BlockItem)
                    || !blockItemId.equals(BuiltInRegistries.ITEM.getKey(held.getItem()).toString())) {
                failShelter("主手方块发生变化");
                return;
            }
            var result = mc.gameMode.useItemOn(mc.player, InteractionHand.MAIN_HAND,
                    new BlockHitResult(hit, face, support, false));
            if (!result.consumesAction()) { failShelter("服务器未接受放置请求：" + target.toShortString()); return; }
            pendingPos = target;
            pendingAt = System.currentTimeMillis();
            return;
        }
        mode = Mode.SAFE_WAIT;
        clearSince = 0;
        KurumiWebMonitor.log("生存防御：临时掩体已完成，共确认放置 " + buildIndex + " 格方块");
        speak("暂时安全啦！我会先躲在这里，等怪物离开再出来。");
    }

    private static void failShelter(String reason) {
        KurumiWebMonitor.log("生存防御：掩体搭建中止：" + reason);
        restoreEquipment();
        Minecraft mc = Minecraft.getInstance();
        if (mc.player != null) {
            var threat = KurumiSurvivalBridge.nearestHostile(KurumiSurvivalPolicy.FLEE_CLEAR_RADIUS);
            if (threat != null) beginFlee(mc, threat.x(), threat.z());
            else mode = Mode.SAFE_WAIT;
        } else mode = Mode.IDLE;
    }

    private static void restoreEquipment() {
        Minecraft mc = Minecraft.getInstance();
        if (mc.player != null && mc.gameMode != null) {
            if (swappedInventorySlot >= 9 && mc.player.containerMenu == mc.player.inventoryMenu) {
                mc.gameMode.handleContainerInput(mc.player.inventoryMenu.containerId,
                        swappedInventorySlot, swappedHotbarSlot, net.minecraft.world.inventory.ContainerInput.SWAP, mc.player);
            }
            if (previousHotbar >= 0) mc.player.getInventory().setSelectedSlot(previousHotbar);
        }
        previousHotbar = -1;
        swappedInventorySlot = -1;
        swappedHotbarSlot = -1;
    }

    private static void tickFlee(Minecraft mc) {
        KurumiGotoBridge.tick();
        if (KurumiGotoBridge.busy()) return;
        if (KurumiGotoBridge.succeeded()) {
            mode = Mode.FLEE_WAIT;
            lastMoveAt = System.currentTimeMillis();
            return;
        }
        var threat = KurumiSurvivalBridge.nearestHostile(KurumiSurvivalPolicy.FLEE_CLEAR_RADIUS);
        if (threat != null) beginFlee(mc, threat.x(), threat.z());
        else mode = Mode.SAFE_WAIT;
    }

    public static void tick() {
        if (!active()) return;
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null || mc.level == null || mc.gameMode == null) { cancel(); return; }
        long now = System.currentTimeMillis();
        var threat = KurumiSurvivalBridge.nearestHostile(KurumiSurvivalPolicy.FLEE_CLEAR_RADIUS);
        if (threat == null) {
            if (clearSince == 0) clearSince = now;
        } else clearSince = 0;

        switch (mode) {
            case RETURNING -> {
                KurumiGotoBridge.tick();
                if (!KurumiGotoBridge.busy()) {
                    if (KurumiGotoBridge.succeeded()) {
                        mode = Mode.SAFE_WAIT;
                        clearSince = threat == null ? now : 0;
                        speak("我到安全地点啦！先在这里躲一会儿。");
                    } else {
                        KurumiWebMonitor.log("生存防御：返回安全地点失败：" + KurumiGotoBridge.message());
                        if (!hasWeapon(mc) && beginShelter(mc)) return;
                        if (threat != null) beginFlee(mc, threat.x(), threat.z());
                        else mode = Mode.SAFE_WAIT;
                    }
                }
            }
            case EQUIPPING -> tickEquip(mc);\n            case BUILDING -> tickBuild(mc);
            case FLEEING -> tickFlee(mc);
            case FLEE_WAIT -> {
                if (threat != null && now - lastMoveAt >= FLEE_RETRY_MS) beginFlee(mc, threat.x(), threat.z());
            }
            case SAFE_WAIT -> { /* Stay at the owner's safe place or inside the temporary shelter. */ }
            default -> { }
        }

        if (mode == Mode.SAFE_WAIT && clearSince != 0 && now - clearSince >= CLEAR_CONFIRM_MS) {
            finish();
        }
    }

    private static void finish() {
        KurumiGotoBridge.cancel();
        BaritoneBridge.stop();
        restoreEquipment();
        mode = Mode.IDLE;
        clearSince = 0;
        buildTargets = List.of();
        pendingPos = null;
        KurumiWebMonitor.log("生存防御结束：附近敌对生物已连续4秒不在警戒范围内");
        speak("ご主人さまっ！ 周囲の危険が遠ざかりましたっ。");
    }

    public static void cancel() {
        KurumiGotoBridge.cancel();
        if (mode == Mode.BUILDING || mode == Mode.EQUIPPING || mode == Mode.RETURNING || mode == Mode.FLEEING) BaritoneBridge.stop();
        restoreEquipment();
        mode = Mode.IDLE;
        clearSince = 0;
        buildTargets = List.of();
        pendingPos = null;
        blockItemId = "";
        blockId = "";
    }

    private KurumiDefenseBridge() {}
}
