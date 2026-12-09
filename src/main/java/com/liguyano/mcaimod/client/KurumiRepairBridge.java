package com.liguyano.mcaimod.client;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.common.NeoForge;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Local repair assistant for small terrain craters and obvious one-block
 * structural holes in fitted cuboids. It never breaks blocks and never places scaffolding.
 */
public final class KurumiRepairBridge {
    private enum Mode { BOTH, TERRAIN, STRUCTURES }
    private enum Phase { NAVIGATE, EQUIP, PLACE }
    private record RepairTarget(BlockPos pos, String itemId, String kind) {}
    private record Surface(int y, String itemId) {}
    private record Support(BlockPos pos, Direction face) {}

    private static final int DEFAULT_RADIUS = 8;
    private static final int MAX_RADIUS = 12;
    private static final int MAX_TARGETS = 48;
    private static final long TASK_TIMEOUT_MS = 300_000L;
    private static final long PHASE_TIMEOUT_MS = 35_000L;

    private static boolean busy;
    private static Phase phase;
    private static List<RepairTarget> targets = List.of();
    private static int index, repaired, failed, alreadyFixed;
    private static BlockPos current, stand;
    private static String currentItem = "";
    private static long startedAt, phaseStartedAt;
    private static final Map<String, Integer> missingMaterials = new HashMap<>();
    private static String lastReport = "{\"status\":\"not_started\"}";
    private static boolean lastSucceeded;

    public static void install() { NeoForge.EVENT_BUS.addListener(KurumiRepairBridge::tick); }
    public static boolean busy() { return busy; }
    public static boolean lastSucceeded() { return lastSucceeded; }
    public static String status() { return lastReport; }

    public static BaritoneBridge.Result repairNearby(Integer radius) {
        return start(Mode.BOTH, radius);
    }

    public static BaritoneBridge.Result repairCraters(Integer radius) {
        return start(Mode.TERRAIN, radius);
    }

    public static BaritoneBridge.Result repairStructures(Integer radius) {
        return start(Mode.STRUCTURES, radius);
    }

    private static BaritoneBridge.Result start(Mode mode, Integer requestedRadius) {
        Minecraft mc = Minecraft.getInstance();
        if (busy || KurumiBlockBreakingBridge.busy() || KurumiCategoryStorageBridge.busy()
                || KurumiChestBridge.busy() || KurumiChestSearch.busy() || KurumiPickupBridge.busy())
            return new BaritoneBridge.Result(false, "已有移动、容器或修复任务正在执行");
        if (mc.player == null || mc.level == null || mc.gameMode == null)
            return new BaritoneBridge.Result(false, "尚未进入世界");
        if (mc.player.containerMenu != mc.player.inventoryMenu)
            return new BaritoneBridge.Result(false, "请先关闭当前容器");
        int radius = requestedRadius == null ? DEFAULT_RADIUS : requestedRadius;
        if (radius < 4 || radius > MAX_RADIUS)
            return new BaritoneBridge.Result(false, "修复半径只能是4到12格");

        Map<String, Integer> available = inventoryCounts();
        List<RepairTarget> detected = new ArrayList<>();
        Set<BlockPos> seen = new HashSet<>();
        BlockPos center = mc.player.blockPosition();
        if (mode == Mode.BOTH || mode == Mode.TERRAIN)
            detectTerrainCrater(mc, center, radius, detected, seen);
        if (mode == Mode.BOTH || mode == Mode.STRUCTURES)
            detectStructuralHoles(mc, center, radius, detected, seen);

        detected.sort(Comparator.comparingInt((RepairTarget t) -> t.pos().getY())
                .thenComparingDouble(t -> t.pos().distSqr(center)));
        List<RepairTarget> executable = new ArrayList<>();
        missingMaterials.clear();
        for (RepairTarget target : detected) {
            int count = available.getOrDefault(target.itemId(), 0);
            if (count <= 0) {
                missingMaterials.merge(target.itemId(), 1, Integer::sum);
                continue;
            }
            available.put(target.itemId(), count - 1);
            executable.add(target);
            if (executable.size() >= MAX_TARGETS) break;
        }

        index = 0;
        repaired = 0;
        failed = 0;
        alreadyFixed = 0;
        targets = List.copyOf(executable);
        startedAt = System.currentTimeMillis();
        lastSucceeded = false;
        if (targets.isEmpty()) {
            lastSucceeded = detected.isEmpty() || missingMaterials.isEmpty();
            lastReport = report(detected.isEmpty() ? "no_damage" : "missing_materials",
                    detected.size()).toString();
            return new BaritoneBridge.Result(true, lastReport);
        }
        busy = true;
        phase = null;
        lastReport = report("running", detected.size()).toString();
        beginNext();
        return new BaritoneBridge.Result(true, "已识别 " + detected.size() + " 个疑似缺损位置，其中 "
                + targets.size() + " 个有背包材料可修复；开始自动修补");
    }

    private static void detectTerrainCrater(Minecraft mc, BlockPos center, int radius,
            List<RepairTarget> out, Set<BlockPos> seen) {
        for (int x = center.getX() - radius; x <= center.getX() + radius; x++) {
            for (int z = center.getZ() - radius; z <= center.getZ() + radius; z++) {
                Surface surface = surfaceAt(mc, x, z, center.getY());
                if (surface == null) continue;
                int[] heights = new int[4];
                String[] materials = new String[4];
                int higher = 0;
                int n = 0;
                for (Direction direction : Direction.Plane.HORIZONTAL) {
                    Surface neighbor = surfaceAt(mc, x + direction.getStepX(),
                            z + direction.getStepZ(), center.getY());
                    if (neighbor == null) continue;
                    heights[n] = neighbor.y();
                    materials[n] = neighbor.itemId();
                    if (neighbor.y() > surface.y()) higher++;
                    n++;
                }
                if (n < 4 || higher < 3) continue;
                int[] sortedHeights = heights.clone();
                java.util.Arrays.sort(sortedHeights, 0, n);
                int rimY = sortedHeights[n / 2];
                int consistentRim = 0;
                for (int h : heights) if (h >= rimY && h <= rimY + 1) consistentRim++;
                if (consistentRim < 3) continue;
                int depth = rimY - surface.y();
                if (depth < 1 || depth > 3) continue;

                String[] rimMaterials = new String[n];
                int rimMaterialCount = 0;
                for (int i = 0; i < n; i++) if (heights[i] >= rimY) rimMaterials[rimMaterialCount++] = materials[i];
                String topMaterial = mostCommon(rimMaterials, rimMaterialCount);
                if (topMaterial == null) continue;
                boolean clearColumn = true;
                for (int y = surface.y() + 1; y <= rimY; y++) {
                    BlockPos target = new BlockPos(x, y, z);
                    if (!mc.level.hasChunkAt(target) || !mc.level.getBlockState(target).isAir()
                            || !mc.level.canSeeSky(new BlockPos(x, rimY + 1, z))) {
                        clearColumn = false;
                        break;
                    }
                }
                if (!clearColumn) continue;
                for (int y = surface.y() + 1; y <= rimY; y++) {
                    BlockPos target = new BlockPos(x, y, z).immutable();
                    if (seen.add(target)) out.add(new RepairTarget(target, topMaterial, "terrain_crater"));
                }
            }
        }
    }

    private static Surface surfaceAt(Minecraft mc, int x, int z, int centerY) {
        for (int y = Math.min(mc.level.getMaxY() - 1, centerY + 8);
                y >= Math.max(mc.level.getMinY(), centerY - 8); y--) {
            BlockPos pos = new BlockPos(x, y, z);
            if (!mc.level.hasChunkAt(pos) || !mc.level.hasChunkAt(pos.above())) continue;
            var state = mc.level.getBlockState(pos);
            if (!isTerrainMaterial(blockId(state)) || !mc.level.getBlockState(pos.above()).isAir()) continue;
            if (!mc.level.canSeeSky(pos.above())) continue;
            return new Surface(y, itemIdForBlock(state));
        }
        return null;
    }

    // Fit axis-aligned cuboids to the integer voxel grid. A roof component
    // supplies X/Z bounds; four perpendicular walls supply the height.
    private record FaceFit(int area, int solid, String material, int votes) {
        boolean credible() {
            return material != null && solid * 100 >= area * 60 && votes * 100 >= solid * 65;
        }
        boolean strong() { return credible() && solid * 100 >= area * 80; }
    }

    private static boolean planeBlock(Minecraft mc, BlockPos p) {
        if (!mc.level.hasChunkAt(p)) return false;
        var state = mc.level.getBlockState(p);
        String id = blockId(state);
        if (!(isStructuralMaterial(id) || id.equals("minecraft:cobblestone")
                || id.equals("minecraft:stone") || id.equals("minecraft:glass"))) return false;
        // Only full cubes; directional blocks, fences, stairs and slabs are not reconstructed.
        if (!state.getFluidState().isEmpty() || !state.getProperties().isEmpty()) return false;
        for (Direction d : Direction.values())
            if (!state.isFaceSturdy(mc.level, p, d)) return false;
        return true;
    }

    private static List<BlockPos> face(int axis, int fixed, int u0, int u1, int v0, int v1) {
        List<BlockPos> cells = new ArrayList<>();
        for (int u = u0; u <= u1; u++) for (int v = v0; v <= v1; v++)
            cells.add(axis == 0 ? new BlockPos(fixed, v, u)
                    : axis == 1 ? new BlockPos(u, fixed, v) : new BlockPos(u, v, fixed));
        return cells;
    }

    private static FaceFit fitFace(Minecraft mc, List<BlockPos> cells) {
        Map<String, Integer> counts = new HashMap<>();
        int solid = 0;
        for (BlockPos p : cells) {
            if (!mc.level.hasChunkAt(p)) return new FaceFit(cells.size(), 0, null, 0);
            if (planeBlock(mc, p)) {
                solid++;
                counts.merge(itemIdForBlock(mc.level.getBlockState(p)), 1, Integer::sum);
            }
        }
        var best = counts.entrySet().stream().max(Map.Entry.comparingByValue()).orElse(null);
        return new FaceFit(cells.size(), solid, best == null ? null : best.getKey(),
                best == null ? 0 : best.getValue());
    }

    private static boolean protectedOpening(Minecraft mc, BlockPos p) {
        for (Direction d : Direction.values()) {
            BlockPos n = p.relative(d);
            if (!mc.level.hasChunkAt(n)) return true;
            String id = blockId(mc.level.getBlockState(n));
            if (id.contains("door") || id.contains("glass") || id.contains("window")
                    || id.contains("fence") || id.contains("gate")) return true;
        }
        return false;
    }

    private static void addPlaneDamage(Minecraft mc, List<BlockPos> cells, FaceFit fit,
            boolean roof, int bottom, List<RepairTarget> out, Set<BlockPos> seen) {
        Set<BlockPos> air = new HashSet<>();
        for (BlockPos p : cells)
            if (mc.level.hasChunkAt(p) && mc.level.getBlockState(p).isAir()) air.add(p);
        // Group missing voxels on this face. Preserve likely door/window openings.
        while (!air.isEmpty()) {
            BlockPos seed = air.iterator().next();
            List<BlockPos> hole = new ArrayList<>();
            hole.add(seed);
            air.remove(seed);
            boolean protectedHole = false;
            int minX = seed.getX(), maxX = minX, minY = seed.getY(), maxY = minY;
            int minZ = seed.getZ(), maxZ = minZ;
            for (int i = 0; i < hole.size(); i++) {
                BlockPos p = hole.get(i);
                minX = Math.min(minX, p.getX()); maxX = Math.max(maxX, p.getX());
                minY = Math.min(minY, p.getY()); maxY = Math.max(maxY, p.getY());
                minZ = Math.min(minZ, p.getZ()); maxZ = Math.max(maxZ, p.getZ());
                if (protectedOpening(mc, p) || (!roof && p.getY() == bottom)) protectedHole = true;
                for (Direction d : Direction.values()) {
                    BlockPos n = p.relative(d);
                    if (air.remove(n)) hole.add(n);
                }
            }
            int rectangle = (maxX-minX+1)*(maxY-minY+1)*(maxZ-minZ+1);
            // Rectangular wall apertures up to 3x3 could be intentional windows.
            if (protectedHole || (!roof && rectangle == hole.size()
                    && maxY-minY < 3 && Math.max(maxX-minX, maxZ-minZ) < 3)) continue;
            if (hole.size() > MAX_TARGETS) continue;
            for (BlockPos p : hole)
                if (seen.add(p)) out.add(new RepairTarget(p, fit.material(), "cuboid_plane_hole"));
        }
    }

    private static void detectStructuralHoles(Minecraft mc, BlockPos center, int radius,
            List<RepairTarget> out, Set<BlockPos> seen) {
        int x0 = center.getX()-radius, x1 = center.getX()+radius;
        int z0 = center.getZ()-radius, z1 = center.getZ()+radius;
        int y0 = Math.max(mc.level.getMinY(), center.getY()-6);
        int y1 = Math.min(mc.level.getMaxY()-1, center.getY()+6);
        for (int y = y0+3; y <= y1; y++) {
            Set<BlockPos> unvisited = new HashSet<>();
            for (int x=x0; x<=x1; x++) for (int z=z0; z<=z1; z++) {
                BlockPos p = new BlockPos(x,y,z);
                if (planeBlock(mc,p)) unvisited.add(p);
            }
            while (!unvisited.isEmpty()) {
                BlockPos seed = unvisited.iterator().next();
                List<BlockPos> component = new ArrayList<>();
                component.add(seed); unvisited.remove(seed);
                int a=seed.getX(), b=a, c=seed.getZ(), d=c;
                for (int i=0; i<component.size(); i++) {
                    BlockPos p=component.get(i);
                    a=Math.min(a,p.getX()); b=Math.max(b,p.getX());
                    c=Math.min(c,p.getZ()); d=Math.max(d,p.getZ());
                    for (Direction dir : Direction.Plane.HORIZONTAL) {
                        BlockPos n=p.relative(dir);
                        if (unvisited.remove(n)) component.add(n);
                    }
                }
                // A clipped or tiny footprint is not sufficient evidence of a house.
                if (b-a<3 || d-c<3 || a==x0 || b==x1 || c==z0 || d==z1) continue;
                List<BlockPos> roof=face(1,y,a,b,c,d);
                FaceFit rf=fitFace(mc,roof);
                if (!rf.credible()) continue;
                List<List<BlockPos>> bestWalls=null;
                List<FaceFit> bestFits=null;
                int bestBottom=0;
                double bestScore=-1;
                for (int bottom=Math.max(y0,y-7); bottom<=y-3; bottom++) {
                    List<List<BlockPos>> walls=List.of(
                            face(0,a,c,d,bottom,y-1), face(0,b,c,d,bottom,y-1),
                            face(2,c,a,b,bottom,y-1), face(2,d,a,b,bottom,y-1));
                    List<FaceFit> fits=walls.stream().map(w->fitFace(mc,w)).toList();
                    if (fits.stream().anyMatch(f->!f.credible())
                            || fits.stream().filter(FaceFit::strong).count()<3) continue;
                    int interior=0, empty=0, foundation=0;
                    for (int x=a+1;x<b;x++) for(int z=c+1;z<d;z++) {
                        BlockPos floor=new BlockPos(x,bottom-1,z);
                        if (mc.level.hasChunkAt(floor) && mc.level.getBlockState(floor)
                                .isFaceSturdy(mc.level,floor,Direction.UP)) foundation++;
                        for(int yy=bottom;yy<y;yy++) {
                            BlockPos p=new BlockPos(x,yy,z);
                            interior++;
                            if(mc.level.hasChunkAt(p)&&mc.level.getBlockState(p).isAir()) empty++;
                        }
                    }
                    if(empty*100<interior*70 || foundation*100<(b-a-1)*(d-c-1)*65) continue;
                    double score=fits.stream().mapToDouble(f->(double)f.solid()/f.area()).sum();
                    if(score>bestScore){bestScore=score;bestWalls=walls;bestFits=fits;bestBottom=bottom;}
                }
                if(bestWalls==null) continue;
                addPlaneDamage(mc,roof,rf,true,bestBottom,out,seen);
                for(int i=0;i<4;i++) addPlaneDamage(mc,bestWalls.get(i),bestFits.get(i),false,bestBottom,out,seen);
            }
        }
    }

    private static boolean isTerrainMaterial(String id) {
        String path = id.substring(id.indexOf(':') + 1);
        return path.equals("grass_block") || path.equals("dirt") || path.equals("coarse_dirt")
                || path.equals("rooted_dirt") || path.equals("podzol") || path.equals("mycelium")
                || path.equals("mud") || path.equals("clay") || path.equals("sand")
                || path.equals("red_sand") || path.equals("gravel") || path.equals("stone")
                || path.equals("cobblestone") || path.equals("andesite") || path.equals("diorite")
                || path.equals("granite") || path.equals("tuff") || path.equals("deepslate")
                || path.equals("netherrack") || path.equals("basalt") || path.equals("end_stone");
    }

    private static boolean isStructuralMaterial(String id) {
        String path = id.substring(id.indexOf(':') + 1);
        if (isTerrainMaterial(id)) return false;
        return path.endsWith("_planks") || path.endsWith("_log") || path.endsWith("_wood")
                || path.endsWith("_bricks") || path.endsWith("_brick") || path.endsWith("_glass")
                || path.endsWith("_wool") || path.endsWith("_concrete") || path.endsWith("_terracotta")
                || path.endsWith("_quartz_block") || path.endsWith("_purpur_block")
                || path.endsWith("_nether_bricks") || path.endsWith("_end_stone_bricks")
                || path.endsWith("_copper_block") || path.endsWith("_iron_block")
                || path.endsWith("_gold_block") || path.endsWith("_tiles")
                || path.endsWith("_slab") || path.endsWith("_stairs") || path.endsWith("_wall")
                || path.endsWith("_fence") || path.equals("cobblestone") || path.equals("glass")
                || path.equals("bricks") || path.equals("stone_bricks") || path.equals("deepslate_bricks")
                || path.equals("deepslate_tiles") || path.equals("polished_blackstone_bricks");
    }

    private static String blockId(net.minecraft.world.level.block.state.BlockState state) {
        return BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString();
    }

    private static String itemIdForBlock(net.minecraft.world.level.block.state.BlockState state) {
        var item = state.getBlock().asItem();
        return BuiltInRegistries.ITEM.getKey(item).toString();
    }

    private static String mostCommon(String[] values, int count) {
        Map<String, Integer> counts = new HashMap<>();
        for (int i = 0; i < count; i++) if (values[i] != null) counts.merge(values[i], 1, Integer::sum);
        return counts.entrySet().stream().max(Map.Entry.comparingByValue())
                .map(Map.Entry::getKey).orElse(null);
    }

    private static Map<String, Integer> inventoryCounts() {
        Minecraft mc = Minecraft.getInstance();
        Map<String, Integer> counts = new HashMap<>();
        if (mc.player == null) return counts;
        for (int i = 0; i < 36; i++) {
            var stack = mc.player.getInventory().getItem(i);
            if (!stack.isEmpty())
                counts.merge(BuiltInRegistries.ITEM.getKey(stack.getItem()).toString(), stack.getCount(), Integer::sum);
        }
        return counts;
    }

    private static int inventoryCount(String itemId) {
        return inventoryCounts().getOrDefault(itemId, 0);
    }

    private static void beginNext() {
        if (!busy) return;
        if (index >= targets.size()) { finish(); return; }
        Minecraft mc = Minecraft.getInstance();
        RepairTarget target = targets.get(index);
        current = target.pos();
        currentItem = target.itemId();
        if (mc.player == null || mc.level == null || !mc.level.hasChunkAt(current)) {
            failed++;
            index++;
            beginNext();
            return;
        }
        if (!mc.level.getBlockState(current).isAir()) {
            alreadyFixed++;
            index++;
            beginNext();
            return;
        }
        if (inventoryCount(currentItem) <= 0) {
            missingMaterials.merge(currentItem, 1, Integer::sum);
            index++;
            beginNext();
            return;
        }
        if (mc.player.getEyePosition().distanceToSqr(Vec3.atCenterOf(current)) <= 4.5 * 4.5
                && findSupport(mc, current) != null) {
            equipAndPlace();
            return;
        }
        stand = findStand(mc, current);
        if (stand == null) {
            failed++;
            index++;
            beginNext();
            return;
        }
        BaritoneBridge.Result navigation = BaritoneBridge.gotoCoordinatesNoPlace(
                stand.getX(), stand.getY(), stand.getZ());
        if (!navigation.success()) {
            failed++;
            index++;
            beginNext();
            return;
        }
        phase = Phase.NAVIGATE;
        phaseStartedAt = System.currentTimeMillis();
    }

    private static BlockPos findStand(Minecraft mc, BlockPos target) {
        BlockPos best = null;
        double bestDistance = Double.POSITIVE_INFINITY;
        for (Direction direction : Direction.Plane.HORIZONTAL) {
            for (int dy = -1; dy <= 1; dy++) {
                BlockPos pos = target.relative(direction).offset(0, dy, 0);
                if (!mc.level.hasChunkAt(pos) || !mc.level.hasChunkAt(pos.above())
                        || !mc.level.hasChunkAt(pos.below())) continue;
                if (!mc.level.getBlockState(pos).getCollisionShape(mc.level, pos).isEmpty()
                        || !mc.level.getBlockState(pos.above()).getCollisionShape(mc.level, pos.above()).isEmpty()
                        || !mc.level.getBlockState(pos.below()).isFaceSturdy(mc.level, pos.below(), Direction.UP))
                    continue;
                double distance = pos.distSqr(mc.player.blockPosition());
                if (distance < bestDistance) { bestDistance = distance; best = pos.immutable(); }
            }
        }
        return best;
    }

    private static Support findSupport(Minecraft mc, BlockPos target) {
        for (Direction supportDirection : Direction.values()) {
            BlockPos support = target.relative(supportDirection);
            if (!mc.level.hasChunkAt(support)) continue;
            Direction face = supportDirection.getOpposite();
            if (mc.level.getBlockState(support).isFaceSturdy(mc.level, support, face))
                return new Support(support, face);
        }
        return null;
    }

    private static void equipAndPlace() {
        BaritoneBridge.stop();
        BaritoneBridge.Result equip = KurumiEquipBridge.mainHand(currentItem);
        if (!equip.success()) {
            failed++;
            index++;
            phase = null;
            beginNext();
            return;
        }
        phase = Phase.EQUIP;
        phaseStartedAt = System.currentTimeMillis();
    }

    private static void placeCurrent() {
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null || mc.level == null || mc.gameMode == null
                || !mc.level.hasChunkAt(current)) { skipCurrent(); return; }
        var held = mc.player.getMainHandItem();
        if (held.isEmpty() || !(held.getItem() instanceof BlockItem)
                || !currentItem.equals(BuiltInRegistries.ITEM.getKey(held.getItem()).toString())) {
            if (System.currentTimeMillis() - phaseStartedAt > 5_000L) skipCurrent();
            return;
        }
        if (!mc.level.getBlockState(current).isAir()) {
            alreadyFixed++;
            nextCurrent();
            return;
        }
        if (mc.player.getBoundingBox().intersects(new AABB(current))) { skipCurrent(); return; }
        Support support = findSupport(mc, current);
        if (support == null) { skipCurrent(); return; }
        Vec3 hit = Vec3.atCenterOf(support.pos()).add(
                support.face().getStepX() * 0.5,
                support.face().getStepY() * 0.5,
                support.face().getStepZ() * 0.5);
        if (mc.player.getEyePosition().distanceToSqr(hit) > 4.5 * 4.5) { skipCurrent(); return; }
        var result = mc.gameMode.useItemOn(mc.player, InteractionHand.MAIN_HAND,
                new BlockHitResult(hit, support.face(), support.pos(), false));
        if (!result.consumesAction()) { skipCurrent(); return; }
        phase = Phase.PLACE;
        phaseStartedAt = System.currentTimeMillis();
    }

    private static void tick(ClientTickEvent.Post event) {
        if (!busy) return;
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null || mc.level == null || mc.gameMode == null) {
            finishWithError("玩家已离开世界");
            return;
        }
        long now = System.currentTimeMillis();
        if (now - startedAt > TASK_TIMEOUT_MS) {
            finishWithError("修复任务总超时");
            return;
        }
        if (phase != null && now - phaseStartedAt > PHASE_TIMEOUT_MS) {
            failed++;
            index++;
            phase = null;
            beginNext();
            return;
        }
        if (phase == null) return;
        switch (phase) {
            case NAVIGATE -> {
                if (!mc.level.hasChunkAt(current) || !mc.level.getBlockState(current).isAir()) {
                    BaritoneBridge.stop();
                    alreadyFixed++;
                    nextCurrent();
                } else if (mc.player.getEyePosition().distanceToSqr(Vec3.atCenterOf(current)) <= 4.5 * 4.5
                        && findSupport(mc, current) != null) {
                    equipAndPlace();
                }
            }
            case EQUIP -> {
                if (!mc.level.getBlockState(current).isAir()) {
                    alreadyFixed++;
                    nextCurrent();
                } else if (!mc.player.getMainHandItem().isEmpty()
                        && currentItem.equals(BuiltInRegistries.ITEM.getKey(
                                mc.player.getMainHandItem().getItem()).toString())) {
                    placeCurrent();
                }
            }
            case PLACE -> {
                if (currentItem.equals(blockId(mc.level.getBlockState(current)))) {
                    repaired++;
                    nextCurrent();
                } else if (!mc.level.getBlockState(current).isAir()) {
                    failed++;
                    nextCurrent();
                } else if (now - phaseStartedAt > 8_000L) {
                    failed++;
                    nextCurrent();
                }
            }
        }
    }

    private static void skipCurrent() { failed++; nextCurrent(); }

    private static void nextCurrent() {
        index++;
        phase = null;
        current = null;
        stand = null;
        beginNext();
    }

    private static void finish() {
        BaritoneBridge.stop();
        busy = false;
        phase = null;
        current = null;
        stand = null;
        lastSucceeded = failed == 0 && missingMaterials.isEmpty();
        lastReport = report(lastSucceeded ? "completed" : "partial", targets.size()).toString();
        KurumiWebMonitor.log("附近修复任务结束：" + lastReport);
    }

    private static void finishWithError(String message) {
        BaritoneBridge.stop();
        busy = false;
        phase = null;
        lastSucceeded = false;
        JsonObject out = report("error", targets.size());
        out.addProperty("message", message);
        lastReport = out.toString();
        KurumiWebMonitor.log("附近修复任务失败：" + lastReport);
    }

    private static JsonObject report(String status, int detected) {
        JsonObject out = new JsonObject();
        out.addProperty("status", status);
        out.addProperty("detected", detected);
        out.addProperty("repaired", repaired);
        out.addProperty("already_fixed", alreadyFixed);
        out.addProperty("failed", failed);
        out.addProperty("pending", Math.max(0, targets.size() - index));
        JsonObject missing = new JsonObject();
        for (var entry : missingMaterials.entrySet()) missing.addProperty(entry.getKey(), entry.getValue());
        out.add("missing_materials", missing);
        return out;
    }

    public static void cancel() {
        if (busy) BaritoneBridge.stop();
        busy = false;
        phase = null;
        targets = List.of();
        current = null;
        stand = null;
    }

    private KurumiRepairBridge() {}
}
