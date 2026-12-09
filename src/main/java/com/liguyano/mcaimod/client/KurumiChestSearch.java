package com.liguyano.mcaimod.client;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraft.core.registries.BuiltInRegistries;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.fml.loading.FMLPaths;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/** Stateful chest search and remembered-block retrieval. All contents come from opened server menus. */
public final class KurumiChestSearch {
    private enum Phase { NAVIGATE, OPEN, WAIT_MENU, WAIT_TRANSFER }
    private static final long LIMIT = 285_000L;
    private static final int MAX_CHESTS = 64;
    private static final int SEARCH_HORIZONTAL_RADIUS = 48;
    private static final int SEARCH_VERTICAL_RADIUS = 24;
    private static List<BlockPos> pending = List.of();
    private static int index;
    private static BlockPos current;
    private static BlockPos stand;
    private static Phase phase;
    private static long started, phaseStarted;
    private static String item;
    private static int amount;
    private static boolean taking;
    private static boolean takingNearby;
    private static int taken;
    private static int transferExpected;
    private static int inventoryBefore;
    private static boolean busy;
    private static String lastResult = "{\"status\":\"not_checked\"}";
    private static boolean lastSucceeded;

    public static void install() { NeoForge.EVENT_BUS.addListener(KurumiChestSearch::tick); }
    public static boolean busy() { return busy; }
    public static boolean lastSucceeded() { return lastSucceeded; }
    public static String status() { return lastResult; }
    public static void cancel() {
        if (busy) {
            BaritoneBridge.stop();
            closeMenu();
        }
        busy=false; current=null; pending=List.of(); phase=null;
        lastSucceeded=false;
        takingNearby=false;
        taking=false;
        taken=0;
    }
    private static Minecraft mc() { return Minecraft.getInstance(); }
    private static boolean validId(String value) {
        return value != null && value.matches("[a-z0-9_.-]+:[a-z0-9_./-]{1,128}");
    }
    private static String scope() {
        Minecraft mc=mc();
        String server = mc.getCurrentServer()==null ? "singleplayer" : mc.getCurrentServer().ip;
        String world = mc.level.dimension().toString();
        return (server+"|"+world).replaceAll("[^a-zA-Z0-9_.|:-]","_");
    }
    private static Path file() { return FMLPaths.CONFIGDIR.get().resolve("mcaimod-block-memory.json"); }
    private static JsonObject load() {
        try {
            if (Files.exists(file())) return JsonParser.parseString(Files.readString(file())).getAsJsonObject();
        } catch (Exception ignored) {}
        return new JsonObject();
    }
    private static void save(JsonObject root) {
        try { Files.writeString(file(),root.toString(),StandardCharsets.UTF_8); }
        catch (Exception e) { KurumiWebMonitor.log("方块记忆保存失败："+e.getMessage()); }
    }
    private static JsonObject entries(JsonObject root) {
        String key=scope();
        if (!root.has(key) || !root.get(key).isJsonObject()) root.add(key,new JsonObject());
        return root.getAsJsonObject(key);
    }
    private static String key(String name) {
        if (name==null || !name.matches("[A-Za-z0-9_\\u4e00-\\u9fa5-]{1,32}"))
            throw new IllegalArgumentException("方块记忆名称只能为1到32个字符");
        return name;
    }
    public static JsonObject remember(String name, BlockPos pos, String type) {
        JsonObject root=load(), names=entries(root), e=new JsonObject();
        e.addProperty("x",pos.getX());e.addProperty("y",pos.getY());e.addProperty("z",pos.getZ());
        e.addProperty("block_id",type);
        names.add(key(name),e);save(root);
        JsonObject result=new JsonObject();
        result.addProperty("saved",true);result.addProperty("name",name);
        result.add("position",e.deepCopy());
        return result;
    }
    public static JsonObject get(String name) {
        JsonObject result=new JsonObject();
        JsonObject root=load(), names=entries(root);
        if (!names.has(key(name))) {result.addProperty("found",false);return result;}
        result.addProperty("found",true);result.addProperty("name",name);
        JsonObject e=names.getAsJsonObject(name);
        for (String field : new String[]{"x","y","z","block_id"}) result.add(field,e.get(field).deepCopy());
        return result;
    }
    /** Delete one named block memory in the current server and dimension. */
    public static JsonObject forget(String name) {
        if (mc().level == null) throw new IllegalArgumentException("未进入世界");
        JsonObject root = load();
        JsonObject names = entries(root);
        boolean found = names.remove(key(name)) != null;
        if (found) save(root);
        JsonObject result = new JsonObject();
        result.addProperty("deleted", found);
        result.addProperty("name", name);
        return result;
    }
    /** Compact, grounded memory context for AI prompts; full entries remain queryable at runtime. */
    public static String contextForModel() {
        Minecraft mc=mc();
        if (mc.player==null || mc.level==null) return "方块记忆：世界尚未加载。";
        try {
            JsonObject snapshot=listBlocks();
            JsonArray blocks=snapshot.getAsJsonArray("blocks");
            if (blocks.isEmpty()) return "当前服务器和维度没有已保存的方块记忆。";
            StringBuilder out=new StringBuilder("当前服务器及维度永久方块记忆（仅历史记录，使用前确认方块仍存在）：");
            int limit=Math.min(blocks.size(),30);
            for (int i=0;i<limit;i++) {
                JsonObject entry=blocks.get(i).getAsJsonObject();
                out.append(entry.get("name").getAsString()).append(" [")
                        .append(entry.get("block_id").getAsString()).append("] (")
                        .append(entry.get("x").getAsInt()).append(",")
                        .append(entry.get("y").getAsInt()).append(",")
                        .append(entry.get("z").getAsInt()).append("); ");
            }
            if(blocks.size()>limit)
                out.append("另有").append(blocks.size()-limit)
                        .append("条未展示，可使用 list_remembered_blocks() 或 get_remembered_block(名称) 查询。");
            return out.toString();
        } catch(RuntimeException e) {
            return "方块记忆读取失败；不要猜测已保存的坐标。";
        }
    }

    /** All remembered blocks in this server and dimension; nothing is assumed to still exist. */
    public static JsonObject listBlocks() {
        JsonObject output=new JsonObject();
        JsonArray blocks=new JsonArray();
        JsonObject entries=entries(load());
        java.util.List<String> names=new ArrayList<>(entries.keySet());
        java.util.Collections.sort(names);
        for (String name:names) {
            JsonObject saved=entries.getAsJsonObject(name);
            if (!saved.has("x") || !saved.has("y") || !saved.has("z") || !saved.has("block_id"))
                continue;
            JsonObject block=saved.deepCopy();
            block.addProperty("name",name);
            blocks.add(block);
        }
        output.addProperty("count",blocks.size());
        output.add("blocks",blocks);
        return output;
    }

    /** Zero-based indexing makes traversal possible without array subscripts in the DSL. */
    public static JsonObject blockAt(int index) {
        JsonArray blocks=listBlocks().getAsJsonArray("blocks");
        if (index<0 || index>=blocks.size()) {
            JsonObject absent=new JsonObject();
            absent.addProperty("found",false);
            return absent;
        }
        JsonObject found=blocks.get(index).getAsJsonObject().deepCopy();
        found.addProperty("found",true);
        return found;
    }

    public static JsonObject rememberAt(String name,int x,int y,int z) {
        Minecraft mc=mc();
        if (mc.player==null || mc.level==null) throw new IllegalArgumentException("未进入世界");
        BlockPos pos=new BlockPos(x,y,z);
        if (!mc.level.hasChunkAt(pos)) throw new IllegalArgumentException("目标区块未加载");
        return remember(name,pos,BuiltInRegistries.BLOCK.getKey(mc.level.getBlockState(pos).getBlock()).toString());
    }
    private static BlockPos accessible(BlockPos box) {
        Minecraft mc=mc();
        BlockPos best=null;
        double distance=Double.POSITIVE_INFINITY;
        for (Direction side:Direction.Plane.HORIZONTAL) {
            for (int dy=-1; dy<=1; dy++) {
                BlockPos p=box.relative(side).offset(0,dy,0);
                if (!mc.level.hasChunkAt(p) || !mc.level.hasChunkAt(p.above()) || !mc.level.hasChunkAt(p.below())) continue;
                if (!mc.level.getBlockState(p).getCollisionShape(mc.level,p).isEmpty()
                        || !mc.level.getBlockState(p.above()).getCollisionShape(mc.level,p.above()).isEmpty()
                        || mc.level.getBlockState(p.below()).getCollisionShape(mc.level,p.below()).isEmpty()) continue;
                double d=p.distSqr(mc.player.blockPosition());
                if (d<distance) { distance=d;best=p.immutable(); }
            }
        }
        return best;
    }
    public static BaritoneBridge.Result search(String itemId) {
        Minecraft mc=mc();
        if (!validId(itemId)) return new BaritoneBridge.Result(false,"物品ID无效");
        if (busy) return new BaritoneBridge.Result(false,"已有箱子搜索/取物任务");
        if (mc.player==null || mc.level==null || mc.gameMode==null)
            return new BaritoneBridge.Result(false,"尚未进入世界");
        if (mc.player.containerMenu!=mc.player.inventoryMenu)
            return new BaritoneBridge.Result(false,"请先关闭容器");
        BlockPos center=mc.player.blockPosition();
        List<BlockPos> found=new ArrayList<>();
        for(BlockPos p:BlockPos.betweenClosed(center.offset(-SEARCH_HORIZONTAL_RADIUS,-SEARCH_VERTICAL_RADIUS,-SEARCH_HORIZONTAL_RADIUS),center.offset(SEARCH_HORIZONTAL_RADIUS,SEARCH_VERTICAL_RADIUS,SEARCH_HORIZONTAL_RADIUS))) {
            if (mc.level.hasChunkAt(p) && KurumiContainerSupport.isSupportedStorage(mc.level.getBlockState(p)))
                found.add(p.immutable());
        }
        found.sort(Comparator.comparingDouble(p->p.distSqr(center)));
        if (found.size()>MAX_CHESTS) found=new ArrayList<>(found.subList(0,MAX_CHESTS));
        if (found.isEmpty()) return new BaritoneBridge.Result(false,"附近已加载区域没有支持的原版容器（普通/铜箱子、末影箱、潜影盒）");
        pending=found;index=0;checked=0;total=0;item=itemId;amount=0;taking=false;takingNearby=false;taken=0;busy=true;
        started=System.currentTimeMillis();lastSucceeded=false;
        resultRoot=new JsonObject();results=new JsonArray();
        resultRoot.addProperty("item_id",itemId);
        resultRoot.addProperty("chests_discovered",found.size());
        resultRoot.addProperty("chests_checked",0);
        resultRoot.addProperty("total_count",0);
        resultRoot.add("chests",results);
        resultRoot.addProperty("status","pending");
        lastResult=resultRoot.toString();
        next();
        return new BaritoneBridge.Result(true,"已开始检查 "+found.size()+" 个附近箱子；不取出物品");
    }
    private static JsonObject resultRoot;
    private static JsonArray results;
    private static int checked,total;
    /** Search loaded ordinary chests around an explicit anchor and withdraw only the requested quantity. */
    public static BaritoneBridge.Result takeNearby(int x, int y, int z, String itemId, int quantity) {
        Minecraft mc=mc();
        if (!validId(itemId) || quantity<1 || quantity>64)
            return new BaritoneBridge.Result(false,"物品ID无效或数量必须为1到64");
        if (busy) return new BaritoneBridge.Result(false,"已有箱子搜索/取物任务");
        if (mc.player==null || mc.level==null || mc.gameMode==null
                || mc.player.containerMenu!=mc.player.inventoryMenu)
            return new BaritoneBridge.Result(false,"请进入世界并先关闭其他容器");
        if (y < -64 || y > 320 || Math.abs((long)x)>30_000_000L || Math.abs((long)z)>30_000_000L)
            return new BaritoneBridge.Result(false,"搜索中心坐标无效");
        BlockPos center=new BlockPos(x,y,z);
        List<BlockPos> found=new ArrayList<>();
        for (BlockPos pos : BlockPos.betweenClosed(center.offset(-24,-6,-24),center.offset(24,6,24))) {
            if (mc.level.hasChunkAt(pos) && KurumiContainerSupport.isSupportedStorage(mc.level.getBlockState(pos)))
                found.add(pos.immutable());
        }
        found.sort(Comparator.comparingDouble(pos -> pos.distSqr(center)));
        if (found.size()>MAX_CHESTS) found=new ArrayList<>(found.subList(0,MAX_CHESTS));
        if (found.isEmpty()) {
            JsonObject out=new JsonObject();
            out.addProperty("status","no_chests_found");
            out.addProperty("item_id",itemId);
            out.addProperty("requested",quantity);
            out.addProperty("acquired",0);
            out.addProperty("missing",quantity);
            lastResult=out.toString();
            lastSucceeded=false;
            return new BaritoneBridge.Result(true,lastResult);
        }
        pending=found;index=0;checked=0;total=0;item=itemId;amount=quantity;
        taking=true;takingNearby=true;taken=0;transferExpected=0;busy=true;
        started=System.currentTimeMillis();lastSucceeded=false;
        resultRoot=new JsonObject();results=new JsonArray();
        resultRoot.addProperty("status","pending");
        resultRoot.addProperty("operation","take_from_nearby_chests");
        resultRoot.addProperty("item_id",itemId);
        resultRoot.addProperty("requested",quantity);
        resultRoot.addProperty("acquired",0);
        resultRoot.addProperty("chests_discovered",found.size());
        resultRoot.addProperty("chests_checked",0);
        resultRoot.add("chests",results);
        lastResult=resultRoot.toString();
        next();
        return new BaritoneBridge.Result(true,"已开始在坐标 "+x+","+y+","+z+" 附近检查 "+found.size()+" 个箱子");
    }

    private static int inventoryCount(String itemId) {
        Minecraft mc=mc();
        if (mc.player==null) return 0;
        int count=0;
        for (int i=0;i<mc.player.getInventory().getContainerSize();i++) {
            var stack=mc.player.getInventory().getItem(i);
            if (!stack.isEmpty() && itemId.equals(BuiltInRegistries.ITEM.getKey(stack.getItem()).toString()))
                count+=stack.getCount();
        }
        return count;
    }

    private static void updateCollectionResult(String status) {
        if (resultRoot==null) resultRoot=new JsonObject();
        resultRoot.addProperty("status",status);
        resultRoot.addProperty("requested",amount);
        resultRoot.addProperty("acquired",taken);
        resultRoot.addProperty("missing",Math.max(0,amount-taken));
        resultRoot.addProperty("chests_checked",checked);
        resultRoot.addProperty("total_count",total);
        lastResult=resultRoot.toString();
    }


    private static void next() {
        if (!busy) return;
        if (takingNearby && (taken>=amount || index>=pending.size())) {
            updateCollectionResult(taken>=amount ? "completed" : "insufficient_items");
            finish(taken>=amount);return;
        }
        if (!taking && index>=pending.size()) {
            resultRoot.addProperty("status","completed");
            resultRoot.addProperty("chests_checked",checked);
            resultRoot.addProperty("total_count",total);
            lastResult=resultRoot.toString();
            finish(true);return;
        }
        current=(taking && !takingNearby)?current:pending.get(index);
        if (!mc().level.hasChunkAt(current) || !(KurumiContainerSupport.isSupportedStorage(mc().level.getBlockState(current)))) {
            failChest("箱子已消失或区块未加载");return;
        }
        stand=accessible(current);
        if (stand==null) { failChest("附近没有可站立位置");return; }
        if (mc().player.getEyePosition().distanceToSqr(Vec3.atCenterOf(current))<=4.5*4.5) {
            phase=Phase.OPEN;
        } else {
            var navigation=BaritoneBridge.gotoCoordinates(stand.getX(),stand.getY(),stand.getZ());
            if (!navigation.success()) {failChest(navigation.message());return;}
            phase=Phase.NAVIGATE;
        }
        phaseStarted=System.currentTimeMillis();
    }
    private static void failChest(String reason) {
        KurumiWebMonitor.log("箱子搜索："+current+"，"+reason);
        if (takingNearby) {
            JsonObject skipped=new JsonObject();
            skipped.addProperty("x",current.getX());skipped.addProperty("y",current.getY());skipped.addProperty("z",current.getZ());
            skipped.addProperty("status","skipped");skipped.addProperty("error",reason);
            results.add(skipped);index++;next();return;
        }
        if (taking) {lastResult="{\"status\":\"error\",\"message\":\""+reason+"\"}";finish(false);return;}
        addResult(-1,reason);
        index++;
        next();
    }
    private static void addResult(int count,String error) {
        JsonObject e=new JsonObject();
        e.addProperty("x",current.getX());e.addProperty("y",current.getY());e.addProperty("z",current.getZ());
        e.addProperty("count",count);
        e.addProperty("container_type",KurumiContainerSupport.kind(mc().level.getBlockState(current)).name().toLowerCase(java.util.Locale.ROOT));
        e.addProperty("container_name",KurumiContainerSupport.displayName(KurumiContainerSupport.kind(mc().level.getBlockState(current))));
        e.addProperty("status",error==null?"observed":"error");
        if(error!=null)e.addProperty("error",error);
        if(error==null) {
            checked++;total+=count;
            String memoryName="container_"+KurumiContainerSupport.kind(mc().level.getBlockState(current)).name().toLowerCase(java.util.Locale.ROOT)+"_"+(index+1);
            e.addProperty("memory_name",memoryName);
            remember(memoryName,current,BuiltInRegistries.BLOCK.getKey(mc().level.getBlockState(current).getBlock()).toString());
        }
        results.add(e);
        resultRoot.addProperty("chests_checked",checked);
        resultRoot.addProperty("total_count",total);
        lastResult=resultRoot.toString();
    }
    private static void finish(boolean ok) {
        BaritoneBridge.stop();
        closeMenu();
        busy=false;lastSucceeded=ok;phase=null;current=null;pending=List.of();
        takingNearby=false;
        KurumiWebMonitor.log("箱子任务："+lastResult);
    }
    private static void closeMenu() {
        Minecraft mc=mc();
        if (mc.player!=null && KurumiContainerSupport.isStorageMenu(mc, mc.player.containerMenu))
            mc.player.closeContainer();
    }
    public static BaritoneBridge.Result take(String name,String itemId,int count) {
        Minecraft mc=mc();
        if (busy) return new BaritoneBridge.Result(false,"已有箱子任务");
        if (!validId(itemId) || count<1 || count>64)
            return new BaritoneBridge.Result(false,"物品ID无效或数量不在1到64");
        if(mc.player==null || mc.level==null || mc.gameMode==null || mc.player.containerMenu!=mc.player.inventoryMenu)
            return new BaritoneBridge.Result(false,"请进入游戏并关闭其他容器");
        JsonObject memory;
        try {memory=get(name);}catch(Exception e){return new BaritoneBridge.Result(false,e.getMessage());}
        if (!memory.get("found").getAsBoolean()) return new BaritoneBridge.Result(false,"没有这条方块记忆");
        BlockPos p=new BlockPos(memory.get("x").getAsInt(),memory.get("y").getAsInt(),memory.get("z").getAsInt());
        if(!mc.level.hasChunkAt(p)) return new BaritoneBridge.Result(false,"记忆中的箱子区块尚未加载，无法安全核实");
        if(!(KurumiContainerSupport.isSupportedStorage(mc.level.getBlockState(p))))
            return new BaritoneBridge.Result(false,"记忆坐标不是箱子，拒绝从其他箱子取物");
        item=itemId;amount=count;taking=true;takingNearby=false;taken=0;busy=true;current=p;started=System.currentTimeMillis();
        lastSucceeded=false;lastResult="{\"status\":\"pending\",\"operation\":\"take_from_memory\"}";
        next();
        return new BaritoneBridge.Result(true,"已定位记忆中的箱子 "+name+"，准备取出 "+itemId+" x"+count);
    }
    private static void tick(ClientTickEvent.Post ignored) {
        if(!busy)return;
        Minecraft mc=mc();
        if(mc.player==null || mc.level==null || mc.gameMode==null){cancel();return;}
        if(System.currentTimeMillis()-started>LIMIT){lastResult="{\"status\":\"error\",\"message\":\"任务总超时\"}";finish(false);return;}
        if(System.currentTimeMillis()-phaseStarted>45_000){failChest("导航或打开箱子超时");return;}
        switch(phase) {
            case NAVIGATE -> {
                if(mc.player.getEyePosition().distanceToSqr(Vec3.atCenterOf(current))<=4.5*4.5) {
                    BaritoneBridge.stop();
                    phase=Phase.OPEN;phaseStarted=System.currentTimeMillis();
                }
            }
            case OPEN -> {
                if(!mc.level.hasChunkAt(current) || !(KurumiContainerSupport.isSupportedStorage(mc.level.getBlockState(current)))){
                    failChest("原位置不再是箱子");return;
                }
                if(mc.player.getEyePosition().distanceToSqr(Vec3.atCenterOf(current))>4.5*4.5){failChest("未走到箱子附近");return;}
                var r=mc.gameMode.useItemOn(mc.player,InteractionHand.MAIN_HAND,
                        new BlockHitResult(Vec3.atCenterOf(current),Direction.UP,current,false));
                if(!r.consumesAction()){failChest("打开箱子被拒绝");return;}
                phase=Phase.WAIT_MENU;phaseStarted=System.currentTimeMillis();
            }
            case WAIT_MENU -> {
                if(!(KurumiContainerSupport.isStorageMenu(mc, mc.player.containerMenu) && (mc.player.containerMenu instanceof AbstractContainerMenu menu))) {
                    if(System.currentTimeMillis()-phaseStarted>5000)failChest("服务器未同步箱子菜单");
                    return;
                }
                int inChest=0;
                for(int i=0;i<KurumiContainerSupport.storageSlotCount(menu);i++){
                    var stack=menu.getSlot(i).getItem();
                    if(!stack.isEmpty() && item.equals(BuiltInRegistries.ITEM.getKey(stack.getItem()).toString()))
                        inChest+=stack.getCount();
                }
                if(takingNearby){
                    checked++;
                    total+=inChest;
                    if(inChest<=0){
                        mc.player.closeContainer();index++;next();return;
                    }
                    int needed=amount-taken;
                    transferExpected=Math.min(inChest,needed);
                    inventoryBefore=inventoryCount(item);
                    BaritoneBridge.Result transfer=KurumiChestBridge.takeItem(item,transferExpected);
                    if(!transfer.success()){
                        JsonObject skipped=new JsonObject();
                        skipped.addProperty("x",current.getX());skipped.addProperty("y",current.getY());skipped.addProperty("z",current.getZ());
                        skipped.addProperty("status","transfer_rejected");skipped.addProperty("message",transfer.message());
                        results.add(skipped);
                        mc.player.closeContainer();index++;next();return;
                    }
                    JsonObject chestResult=new JsonObject();
                    chestResult.addProperty("x",current.getX());chestResult.addProperty("y",current.getY());chestResult.addProperty("z",current.getZ());
                    chestResult.addProperty("status","transfer_pending");chestResult.addProperty("available",inChest);
                    chestResult.addProperty("requested",transferExpected);
                    results.add(chestResult);
                    phase=Phase.WAIT_TRANSFER;phaseStarted=System.currentTimeMillis();
                    return;
                }
                if(taking){
                    if(inChest<amount){lastResult="{\"status\":\"error\",\"message\":\"记忆箱子中物品不足\"}";finish(false);return;}
                    var result=KurumiChestBridge.takeItem(item,amount);
                    JsonObject output=new JsonObject();output.addProperty("status",result.success()?"take_requested":"error");
                    output.addProperty("item_id",item);output.addProperty("quantity",amount);
                    output.addProperty("message",result.message());lastResult=output.toString();
                    finish(result.success());return;
                }
                addResult(inChest,null);
                mc.player.closeContainer();
                index++;next();
            }
            case WAIT_TRANSFER -> {
                int delta=Math.max(0,inventoryCount(item)-inventoryBefore);
                if(delta>=transferExpected){
                    taken+=transferExpected;
                    if(results.size()>0) results.get(results.size()-1).getAsJsonObject().addProperty("status","taken");
                    resultRoot.addProperty("acquired",taken);
                    lastResult=resultRoot.toString();
                    index++;next();return;
                }
                if(System.currentTimeMillis()-phaseStarted>6000){
                    taken+=Math.min(delta,transferExpected);
                    if(results.size()>0) {
                        results.get(results.size()-1).getAsJsonObject().addProperty("status",delta>0?"partially_taken":"transfer_unconfirmed");
                        results.get(results.size()-1).getAsJsonObject().addProperty("actual_delta",delta);
                    }
                    if(KurumiContainerSupport.isStorageMenu(mc, mc.player.containerMenu)) mc.player.closeContainer();
                    index++;next();
                }
            }
        }
    }
    private KurumiChestSearch() {}
}
