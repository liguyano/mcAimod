package com.liguyano.mcaimod.client;

import com.google.gson.JsonObject;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.HashSet;
import java.util.Locale;

/** Compact discovery catalog for the Kurumi DSL. Detailed examples stay task-scoped. */
public final class KurumiToolRegistry {
    private record Entry(String signature, String category, String description) {}
    private static final Map<String, Entry> ENTRIES = new LinkedHashMap<>();

    private static void add(String signature, String category, String description) {
        String name = signature.substring(0, signature.indexOf('('));
        ENTRIES.put(name, new Entry(signature, category, description));
    }
    static {
        add("scan_nearby_entities()", "entity", "扫描附近实体，按距离排序，包含 uuid 与坐标");
        add("scan_villagers()", "entity", "扫描附近村民，返回 UUID、职业、等级、坐标和距离；必须先扫描再选择目标");
        add("villager_trade([profession])", "entity", "可选输入职业（如 librarian/图书管理员），自动前往32格内最近的该职业村民；不输入职业则前往最近村民；只读查看交易");
        add("trade_for(item[,quantity])", "entity", "在附近32格范围按距离逐个检查村民交易，找到结果物品匹配且材料足够的报价后自动购买；数量默认1，最大64");
        add("sell_all(item)", "entity", "在当前位置扫描32格内村民并按距离逐个出售指定物品换绿宝石；如果主人指定了交易所等地点，先读取对应已保存地点并前往，再调用本函数。只接受支付绿宝石的收购报价；返回实际出售数量、获得绿宝石、剩余数量及检查村民数");
        add("get_position()", "move", "获取当前位置");
        add("get_player_status()", "observe", "获取血量饥饿等");
        add("get_environment()", "observe", "周围环境");
        add("get_inventory()", "inventory", "精简读取背包物品 ID 和数量");
        add("scan_nearby_blocks()", "observe", "扫描方块");
        add("scan_dropped_items()", "inventory", "扫描掉落物");
        add("inspect_container()", "container", "精简查看容器非空槽（仅容器物品，不含玩家背包）");
        add("inspect_container_full()", "container", "完整查看所有槽位，包括空槽及玩家背包槽位");
        add("inspect_slot(index)", "container", "指定槽位详细信息（包括附魔耐久）");
        add("find_container_items(item_id)", "container", "已打开容器按物品 ID 查询全部匹配槽位及总数，附附魔耐久");
        add("get_distance(kind,target)", "move", "查询目标距离");
        add("find_nearest_block(block_id)", "observe", "查找最近方块");
        add("search_all_block(block_id)", "harvest", "搜索已加载区域的方块坐标");
        add("check_inventory(item_id)", "inventory", "查询背包数量");
        add("check_inventory_item(item_id)", "inventory", "查询背包数量");
        add("check_inventory_count(item_id)", "inventory", "查询背包数量");
        add("get_crafting_recipe(item_id)", "craft", "查询服务器同步配方");
        add("craft(item_id,quantity)", "craft", "检查背包材料；不足时返回缺料数据，充足时自动寻找工作台并制作");
        add("get_skill(skill_name)", "memory", "读取技能说明");
        add("get_fishing_status()", "fish", "钓鱼状态");
        add("goto(x,y,z)", "move", "目标附近寻路并验证结果");
        add("move(direction,blocks)", "move", "相对位移");
        add("come(player_name)", "move", "来到玩家附近");
        add("follow(player_name)", "move", "持续跟随玩家");
        add("stop()", "move", "停止动作");
        add("look(yaw,pitch)", "move", "调整视角");
        add("look_at(target_id) / look_at(x,y,z)", "move", "看向目标");
        add("interact(target_id[,uuid])", "entity", "近距离实体或方块交互");
        add("use_item(item_id)", "inventory", "持续使用物品");
        add("hold_use_item(item_id,seconds)", "inventory", "长按使用");
        add("equip_main_hand(item_id)", "inventory", "装备主手");
        add("close_container()", "container", "关闭当前容器");
        add("chest_target(x,y,z) / chest_target()", "container", "锁定或清除箱子目标");
        add("chest_open()", "container", "打开箱子");
        add("chest_put_item_all(item_id)", "container", "存入背包指定全部物品");
        add("chest_take_all()", "container", "取出箱子全部物品");
        add("chest_put_all()", "container", "放入全部背包物品");
        add("store_by_category(item_id[,quantity])", "container", "按物品类别存入附近同类箱子；同类不同物品可混放，数量省略表示该物品全部存入");
        add("sort_inventory()", "container", "自动整理背包全部物品，按类别分箱；同类不同物品可放同一个箱子");
        add("repair_nearby([radius])", "world", "自动检测并修补附近浅坑和简单建筑缺块；默认半径8格，4到12格");
        add("repair_craters([radius])", "world", "只检测并填补附近露天浅坑，使用背包现有地形材料");
        add("repair_structures([radius])", "world", "只修补附近建筑墙壁、屋顶和地板的明显单方块缺口");
        add("take_all_items()", "container", "取出当前菜单可取的物品");
        add("put_item(item_id,count[,slot])", "craft", "将物品放到菜单指定槽位");
        add("take_item(item_id,count)", "craft", "取出菜单指定物品");
        add("craft_open()", "craft", "打开工作台");
        add("mine(block_id)", "harvest", "Baritone 搜索挖掘");
        add("break_block(block_id,x,y,z) / break_block(x,y,z)", "harvest", "破坏单个邻近方块");
        add("chain_on()", "harvest", "启动连锁破坏");
        add("chain_off()", "harvest", "关闭连锁破坏");
        add("pickup_all()", "harvest", "对初始范围内掉落物逐个寻路拾取；禁止放置方块/垫脚；自动识别完成并汇报拾取结果");
        add("pickup_item_all(item_id)", "harvest", "对初始范围内指定掉落物逐个寻路拾取；禁止放置方块/垫脚；自动识别完成并汇报拾取结果");
        add("farm(radius)", "harvest", "种植收获指令");
        add("fish()", "fish", "开始持续钓鱼");
        add("stop_fishing()", "fish", "停止钓鱼");
        add("sleep_in_bed()", "move", "与床交互睡觉");
        add("sleep(seconds)", "move", "等待一段时间");
        add("auto_swim_on()", "move", "打开自动浮水（默认）；头部浸水时持续尝试上浮");
        add("auto_swim_off()", "move", "关闭自动浮水，允许主动下潜；注意氧气");
        add("auto_swim_status()", "move", "查看自动浮水开关状态");
        add("attack(target_id_or_player)", "combat", "攻击目标");
        add("tpa_request()", "move", "传送请求");
        add("search_chests(item_id)", "container", "搜索附近箱子物品");
        add("get_chest_search_result()", "container", "箱子搜索报告");
        add("remember_block(name,x,y,z)", "memory", "保存地点");
        add("forget_block(name)", "memory", "删除本服务器当前维度的一条方块坐标记忆");
        add("delete_waypoint(name)", "memory", "按完整名称删除一个 JourneyMap 路径点；同名多个时拒绝");
        add("request_delete_death_waypoints()", "memory", "申请批量删除 JourneyMap 死亡点；必须由主人在聊天中亲自确认，模型不可确认");
        add("get_remembered_block(name)", "memory", "读取地点");
        add("list_remembered_blocks()", "memory", "列出地点");
        add("get_remembered_block_at(index)", "memory", "指定记忆索引");
        add("take_from_memory(name,item_id,count)", "container", "从记忆箱子取物");
        add("take_from_nearby_chests(item_id,quantity) / take_from_nearby_chests(x,y,z,item_id,quantity)", "container", "未指定地点时用两参数形式，原地搜索附近箱子；明确指定地点或坐标时先前往该地点，再以该地点为中心搜索箱子，使用五参数形式。搜索半径为水平48格、垂直上下各24格，可搜索不同楼层；仅检查已加载区块，最多处理最近64个箱子；取物数量为任意正整数，不受单组64个限制，实际取得数量受背包空间和箱内库存限制");
        add("observe(value1,value2,...)", "observe", "一次交还最多7项观察结果给模型；可混合至多一张 screenshot() 截图；单参数兼容旧用法");
        add("talk(message)", "observe", "向公屏发言");
    }

    public static String catalog() {
        StringBuilder result = new StringBuilder("Kurumi 可用工具（签名为伪代码格式；[]表示可选参数；细节可用 get_tool_help(\"工具名\") 查询）：\n");
        for (Entry e : ENTRIES.values()) {
            result.append(e.signature()).append(" — ").append(e.description()).append('\n');
        }
        return result.toString();
    }

    /** Task-focused signatures, with full discovery for unclassified instructions. */
    public static String catalogForRequest(String request) {
        String text = request == null ? "" : request.toLowerCase(Locale.ROOT);
        Set<String> categories = new HashSet<>();
        if (containsAny(text, "尸体", "遗体", "corpse", "实体", "村民", "上船", "交互"))
            categories.addAll(Set.of("entity", "container", "inventory", "move"));
        if (containsAny(text, "箱", "仓库", "容器", "背包", "取出", "放入", "存放"))
            categories.addAll(Set.of("container", "inventory", "move"));
        if (containsAny(text, "砍", "挖", "采", "农", "树", "原木", "矿", "拾取", "收集", "连锁"))
            categories.addAll(Set.of("harvest", "inventory", "move"));
        if (containsAny(text, "合成", "制作", "工作台", "熔炉", "配方", "酿造"))
            categories.addAll(Set.of("craft", "container", "inventory", "move"));
        if (containsAny(text, "走", "来", "跟", "移动", "寻路", "回家", "睡", "床", "去", "come", "follow"))
            categories.add("move");
        if (containsAny(text, "打怪", "打架", "攻击", "怪物", "战斗", "逃跑", "救命"))
            categories.addAll(Set.of("combat", "move", "entity"));
        if (containsAny(text, "钓鱼", "鱼竿", "fish")) categories.addAll(Set.of("fish", "inventory", "move"));
        if (containsAny(text, "潜水", "下潜", "上浮", "浮水", "游泳", "沉下", "swim", "dive")) categories.add("move");
        if (containsAny(text, "记忆", "地图", "地点", "路标", "导航")) categories.addAll(Set.of("memory", "move"));
        if (categories.isEmpty()) return catalog();
        categories.add("observe");
        StringBuilder result = new StringBuilder("Kurumi 当前任务相关工具（未列出工具可通过 get_tool_help 查询）：\n");
        for (Entry entry : ENTRIES.values()) {
            if (categories.contains(entry.category()) || entry.signature().startsWith("stop()")) {
                result.append(entry.signature()).append(" — ").append(entry.description()).append('\n');
            }
        }
        return result.toString();
    }

    private static boolean containsAny(String text, String... keywords) {
        for (String keyword : keywords) if (text.contains(keyword)) return true;
        return false;
    }

    public static JsonObject help(String name) {
        JsonObject out = new JsonObject();
        Entry entry = ENTRIES.get(name);
        out.addProperty("found", entry != null);
        out.addProperty("name", name);
        if (entry != null) {
            out.addProperty("signature", entry.signature());
            out.addProperty("category", entry.category());
            out.addProperty("description", entry.description());
            out.addProperty("notes", "成功受理不代表完成；依 success/completed/message 和再次观察验证。详细流程请参照当前任务工具组说明。");
        }
        return out;
    }
    private KurumiToolRegistry() {}
}
