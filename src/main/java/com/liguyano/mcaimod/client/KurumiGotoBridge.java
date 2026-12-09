package com.liguyano.mcaimod.client;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;

/** Bounded navigation to a usable position near the original requested coordinate. */
final class KurumiGotoBridge {
    private static final long STALL_MS = 10_000L;
    private static final long IDLE_MS = 5_000L;
    private static final int MAX_ATTEMPTS = 6;
    private static BlockPos target, candidate;
    private static final Set<BlockPos> tried = new HashSet<>();
    private static long progressAt, idleAt, attemptAt;
    private static double px, py, pz;
    private static String message = "";
    private static boolean active, success;
    static boolean busy() { return active; }
    static boolean succeeded() { return success; }
    static String message() { return message; }

    static BaritoneBridge.Result start(int x, int y, int z) {
        cancel();
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null || mc.level == null)
            return new BaritoneBridge.Result(false, "尚未进入世界");
        target = new BlockPos(x,y,z);
        tried.clear();
        success = false;
        active = true;
        message = "";
        if (arrived(mc)) { finish(true, "已经位于目标附近"); return new BaritoneBridge.Result(true,message); }
        chooseNext(mc, "开始寻路");
        return new BaritoneBridge.Result(active || success, message);
    }

    private static boolean arrived(Minecraft mc) {
        double dx = mc.player.getX() - (target.getX()+0.5);
        double dy = mc.player.getY() - target.getY();
        double dz = mc.player.getZ() - (target.getZ()+0.5);
        return dx*dx+dz*dz <= 9.0 && Math.abs(dy) <= 1.5;
    }

    private static boolean standable(Minecraft mc, BlockPos p) {
        if (p.getY() <= mc.level.getMinY() || p.getY()+1 >= mc.level.getMaxY()
                || !mc.level.getWorldBorder().isWithinBounds(p)
                || !mc.level.hasChunkAt(p) || !mc.level.hasChunkAt(p.above()) || !mc.level.hasChunkAt(p.below())) return false;
        return mc.level.getBlockState(p).getCollisionShape(mc.level,p).isEmpty()
                && mc.level.getBlockState(p.above()).getCollisionShape(mc.level,p.above()).isEmpty()
                && mc.level.getBlockState(p).getFluidState().isEmpty()
                && mc.level.getBlockState(p.above()).getFluidState().isEmpty()
                && mc.level.getBlockState(p.below()).isFaceSturdy(mc.level,p.below(),Direction.UP);
    }

    private static List<BlockPos> candidates(Minecraft mc) {
        List<BlockPos> out = new ArrayList<>();
        if (!mc.level.hasChunkAt(target)) {
            if (!tried.contains(target)) out.add(target);
            return out;
        }
        for (int dy=-1;dy<=1;dy++) for (int dx=-3;dx<=3;dx++) for (int dz=-3;dz<=3;dz++) {
            if (dx*dx+dz*dz>9) continue;
            BlockPos p=target.offset(dx,dy,dz);
            if (!tried.contains(p) && standable(mc,p)) out.add(p);
        }
        out.sort(Comparator.comparingDouble((BlockPos p)->p.distSqr(target)*3.0
                +p.distSqr(mc.player.blockPosition())*0.05));
        return out;
    }

    private static void chooseNext(Minecraft mc, String reason) {
        BaritoneBridge.stop();
        while (tried.size()<MAX_ATTEMPTS) {
            var options=candidates(mc);
            if (options.isEmpty()) break;
            candidate=options.get(0);
            tried.add(candidate);
            var result=BaritoneBridge.gotoCoordinatesNoPlace(candidate.getX(),candidate.getY(),candidate.getZ());
            if (!result.success()) { message=result.message(); continue; }
            attemptAt=progressAt=System.currentTimeMillis();
            idleAt=0;
            px=mc.player.getX();py=mc.player.getY();pz=mc.player.getZ();
            message=reason+"；目标 "+target.toShortString()+"；候选 "+candidate.toShortString()+"（"+tried.size()+"/"+MAX_ATTEMPTS+"）";
            KurumiWebMonitor.log(message);
            return;
        }
        finish(false,reason+"；没有更多可用站立位置；已尝试 "+tried.size()+" 个；目标 "+target.toShortString()+"；当前位置 "+mc.player.blockPosition().toShortString());
    }

    static void tick() {
        if (!active) return;
        Minecraft mc=Minecraft.getInstance();
        if (mc.player==null || mc.level==null) { finish(false,"已离开世界"); return; }
        if (arrived(mc)) { finish(true,"已抵达目标附近："+target.toShortString()); return; }
        long now=System.currentTimeMillis();
        double dx=mc.player.getX()-px,dy=mc.player.getY()-py,dz=mc.player.getZ()-pz;
        if (dx*dx+dy*dy+dz*dz>=0.25) {
            px=mc.player.getX();py=mc.player.getY();pz=mc.player.getZ();progressAt=now;
        }
        if (BaritoneBridge.isPathing()) idleAt=0;
        else if (idleAt==0) idleAt=now;
        if (now-attemptAt>=STALL_MS && now-progressAt>=STALL_MS)
            chooseNext(mc,"连续10秒没有移动进展，切换候选位置");
        else if (now-attemptAt>=STALL_MS && idleAt!=0 && now-idleAt>=IDLE_MS)
            chooseNext(mc,"Baritone已停止寻路但尚未抵达，切换候选位置");
    }
    private static void finish(boolean ok,String reason) {
        active=false; success=ok; message=reason;
        BaritoneBridge.stop();
        KurumiWebMonitor.log(reason);
    }
    static void cancel() {
        if (active) BaritoneBridge.stop();
        active=false;success=false;target=null;candidate=null;tried.clear();
    }
    private KurumiGotoBridge() {}
}
