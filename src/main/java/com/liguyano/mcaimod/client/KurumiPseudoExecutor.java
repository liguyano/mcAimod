package com.liguyano.mcaimod.client;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import net.minecraft.client.Minecraft;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.common.NeoForge;

/** Tick-driven interpreter for a bounded, declarative pseudocode AST. */
public final class KurumiPseudoExecutor {
    private static final long TIMEOUT = 1_200_000L;
    private static final int MAX_ITERATIONS = 20;
    private static final int MAX_ACTIONS = 200;
    private static final class Frame {
        final List<KurumiTaskPlanner.Statement> statements;
        final KurumiTaskPlanner.Statement loop;
        final String forVariable;
        final com.google.gson.JsonArray forItems;
        final int forEnd, forStep;
        int forValue;
        int index;
        int iterations;
        String functionName;
        String returnVariable;
        java.util.Map<String, com.google.gson.JsonElement> callerVariables;
        Frame(List<KurumiTaskPlanner.Statement> statements, KurumiTaskPlanner.Statement loop) {
            this.statements = statements;
            this.loop = loop;
            this.forVariable = null;
            this.forItems = null;
            this.forEnd = 0;
            this.forStep = 0;
        }
        Frame(KurumiTaskPlanner.Statement loop, int start, int end, int step) {
            this.statements = loop.body();
            this.loop = loop;
            this.forVariable = loop.step().target();
            this.forItems = null;
            this.forValue = start;
            this.forEnd = end;
            this.forStep = step;
            this.iterations = 1;
        }
        Frame(KurumiTaskPlanner.Statement loop, com.google.gson.JsonArray items) {
            this.statements = loop.body();
            this.loop = loop;
            this.forVariable = loop.step().target();
            this.forItems = items.deepCopy();
            this.forEnd = items.size();
            this.forStep = 1;
            this.forValue = 0;
            this.iterations = 1;
        }
    }
    private static final Deque<Frame> frames = new ArrayDeque<>();
    private static final java.util.Map<String, KurumiTaskPlanner.Statement> functions = new java.util.HashMap<>();
    private static long started;
    private static long runSequence, activeRunId, finishedRunId;
    private static boolean finishedRunSucceeded;
    private static String finishedRunReport = "";
    private static boolean finishedRunObserved;
    private static long finishedRunVisionId;
    private static long awaitingVisionId;
    private static final StringBuilder observations = new StringBuilder();
    private static int observationCount;
    public static long activeRunId() { return activeRunId; }
    public static long finishedRunId() { return finishedRunId; }
    public static boolean finishedRunSucceeded() { return finishedRunSucceeded; }
    public static String finishedRunReport() { return finishedRunReport; }
    public static boolean finishedRunObserved() { return finishedRunObserved; }
    public static long finishedRunVisionId() { return finishedRunVisionId; }

    private static void observe(String category, String value) {
        if (observationCount >= 18 || observations.length() >= 32000) return;
        String safe = value == null ? "(null)" : value.replace('\r', ' ').replace('\n', ' ');
        if (safe.length() > 32000 - observations.length())
            safe = safe.substring(0, Math.max(0, 32000 - observations.length()))
                    + "[观察过大：后续数据必须缩小范围重新查询]";
        observations.append(category).append(": ").append(safe).append('\n');
        observationCount++;
    }
    private static void finishRun(boolean success, String reason) {
        if (!running || activeRunId == 0) return;
        finishedRunId = activeRunId;
        finishedRunSucceeded = success;
        String report = "结果：" + reason + "; 成功=" + success + "; 动作数=" + actions
                + "; 观察与结果：\n" + observations;
        finishedRunReport = report.length() > 48000
                ? report.substring(0, 48000) + "\n[报告过大，后续内容需重新分批查询]" : report;
    }
    private static boolean running;
    private static boolean awaitingAction;
    private static boolean awaitingBlockBreak;
    private static boolean awaitingChestSearch;
    private static boolean awaitingCategoryStorage;
    private static boolean awaitingRepair;
    private static boolean awaitingChest;
    private static boolean awaitingCome;
    private static boolean awaitingBed;
    private static boolean awaitingItemUse;
    private static boolean awaitingContainerTransfer;
    private static boolean awaitingExternal;
    private static boolean awaitingVillagerTrade;
    private static boolean awaitingPickup;
    private static boolean awaitingCraft;
    private static boolean awaitingMenu;
    private static boolean awaitingChestMenu;
    private static long menuStarted;
    private static long externalStarted;
    private static String comeTarget;
    private static boolean comeFollowing;
    private static long comeStarted;
    private static long sleepUntil;
    private static KurumiTaskPlanner.Condition pendingCondition;
    private static KurumiTaskPlanner.Statement pendingStatement;
    private static int actions;
    private static int publicMessages;
    private static long lastPublicMessageAt;
    private static boolean lastResultSuccess;
    private static boolean assignedResult;
    /** Deferred result variable for a script action awaiting postflight verification. */
    private static String pendingActionVariable;
    private static final java.util.Map<String, com.google.gson.JsonElement> variables = new java.util.HashMap<>();
    private static final int MAX_VARIABLE_BYTES = 2_000_000;

    public static String variablesSnapshot() {
        return new com.google.gson.Gson().toJson(variables);
    }
    public static void clearVariables() { variables.clear(); }
    private static void checkMemory(String name, com.google.gson.JsonElement value) {
        int total = name.length() + value.toString().length();
        for (var e : variables.entrySet()) if (!e.getKey().equals(name))
            total += e.getKey().length() + e.getValue().toString().length();
        if (total > MAX_VARIABLE_BYTES) throw new IllegalArgumentException("脚本变量总内存预算超出2MB");
    }

    private static void assignActionResult(String name, boolean success, boolean completed, String message) {
        if (name == null) return;
        com.google.gson.JsonObject result = new com.google.gson.JsonObject();
        result.addProperty("success", success);
        result.addProperty("completed", completed);
        String userMessage = message == null ? "" : message;
        try {
            com.google.gson.JsonElement parsed = com.google.gson.JsonParser.parseString(userMessage);
            if (parsed.isJsonObject()) {
                com.google.gson.JsonObject data = parsed.getAsJsonObject();
                result.add("data", data.deepCopy());
                for (var entry : data.entrySet()) {
                    if (!result.has(entry.getKey()))
                        result.add(entry.getKey(), entry.getValue().deepCopy());
                }
                if (data.has("summary") && data.get("summary").isJsonPrimitive())
                    userMessage = data.get("summary").getAsString();
            }
        } catch (com.google.gson.JsonParseException ignored) {
            // Most actions return plain text; keep their original message unchanged.
        }
        result.addProperty("message", userMessage);
        variables.put(name, result);
        KurumiWebMonitor.log("动作结果 " + name + " = " + result);
        observe("动作结果 " + name, result.toString());
    }
    private static void finishPendingAction(boolean succeeded, String message) {
        if (pendingActionVariable == null) return;
        assignActionResult(pendingActionVariable, succeeded, succeeded, message);
        pendingActionVariable = null;
    }

    private static void requireArgumentCount(String method,
            java.util.List<com.google.gson.JsonElement> args, int count) {
        if (args.size() != count)
            throw new IllegalArgumentException(method + " 需要 " + count + " 个参数");
    }

    public static void install() { NeoForge.EVENT_BUS.addListener(KurumiPseudoExecutor::tick); }
    public static boolean busy() { return running; }
    public static void cancel() {
        KurumiScreenshotBridge.reset();
        awaitingVisionId = 0;
        if (comeFollowing) BaritoneBridge.stop();
        comeFollowing = false;
        comeTarget = null;
        if (running) {
            // Keep a specific interpreter error when cancel() performs cleanup.
            if (finishedRunId != activeRunId)
                finishRun(false, "任务取消或执行失败");
            KurumiWebMonitor.state("已取消");
        }
        running = false;
        awaitingAction = false;
        awaitingBlockBreak = false;
        awaitingChest = false;
        awaitingCome = false;
        if (awaitingBed) KurumiBedShortcut.cancel();
        awaitingBed = false;
        if (awaitingItemUse) KurumiItemUseBridge.cancel();
        awaitingItemUse = false;
        if (awaitingContainerTransfer) KurumiInteractionBridge.cancel();
        awaitingContainerTransfer = false;
        sleepUntil = 0;
        awaitingExternal = false;
        awaitingVillagerTrade = false;
        awaitingPickup = false;
        KurumiVillagerTradeBridge.cancel();
        KurumiPickupBridge.cancel();
        awaitingCraft = false;
        awaitingMenu = false;
        awaitingChestMenu = false;
        frames.clear();
        functions.clear();
        KurumiBlockBreakingBridge.cancel();
        KurumiChestSearch.cancel();
        KurumiTakeAllBridge.cancel();
        awaitingChestSearch = false;
        awaitingCategoryStorage = false;
        awaitingRepair = false;
        KurumiRepairBridge.cancel();
        KurumiCategoryStorageBridge.cancel();
        awaitingBlockBreak = false;
        variables.clear();
        pendingActionVariable = null;
        KurumiChestInspector.cancel();
        KurumiPlanExecutor.cancel();
    }
    private static void failAndCancel(String reason) {
        KurumiWebMonitor.log(reason);
        finishRun(false, reason);
        cancel();
    }
    private static void say(String msg) {
        var mc = Minecraft.getInstance();
        if (mc.getConnection() != null) mc.getConnection().sendChat(msg);
    }
    public static String status() {
        return running ? "脚本执行中：动作 " + actions + "/" + MAX_ACTIONS
                + "，嵌套层级 " + frames.size() : "没有脚本任务";
    }
    public static BaritoneBridge.Result start(KurumiTaskPlanner.Program program) {
        return start(program, false);
    }
    public static BaritoneBridge.Result start(KurumiTaskPlanner.Program program, boolean preserveVariables) {
        if (running || KurumiPlanExecutor.busy() || KurumiLongTaskBridge.busy()
                || KurumiChestCraftTask.busy())
            return new BaritoneBridge.Result(false, "已有任务正在执行");
        if (program == null || program.statements().isEmpty())
            return new BaritoneBridge.Result(false, "脚本为空");
        frames.clear();
        functions.clear();
        for (var statement : program.statements()) {
            if ("DEF".equals(statement.op()) && functions.putIfAbsent(statement.step().target(), statement) != null)
                return new BaritoneBridge.Result(false, "函数定义名称重复");
        }
        activeRunId = ++runSequence;
        finishedRunObserved = false;
        finishedRunVisionId = 0;
        awaitingVisionId = 0;
        observations.setLength(0);
        observationCount = 0;
        frames.push(new Frame(program.statements(), null));
        started = System.currentTimeMillis();
        actions = 0;
        publicMessages = 0;
        lastPublicMessageAt = 0;
        lastResultSuccess = false;
        assignedResult = false;
        if (!preserveVariables) variables.clear();
        pendingActionVariable = null;
        awaitingAction = false;
        awaitingChest = false;
        awaitingCome = false;
        awaitingBed = false;
        awaitingItemUse = false;
        awaitingContainerTransfer = false;
        awaitingExternal = false;
        awaitingMenu = false;
        awaitingChestMenu = false;
        awaitingChestSearch = false;
        awaitingRepair = false;
        pendingCondition = null;
        pendingStatement = null;
        running = true;
        KurumiWebMonitor.begin(program);
        return new BaritoneBridge.Result(true, "已开始执行受控脚本任务");
    }
    private static boolean matches(int actual, KurumiTaskPlanner.Condition c) {
        return switch (c.operator()) {
            case "LT" -> actual < c.count();
            case "LE" -> actual <= c.count();
            case "EQ" -> actual == c.count();
            case "GE" -> actual >= c.count();
            case "GT" -> actual > c.count();
            case "NE" -> actual != c.count();
            default -> false;
        };
    }
    private static void finishFunction(Frame function, com.google.gson.JsonElement result) {
        while (!frames.isEmpty()) {
            Frame popped = frames.pop();
            if (popped == function) break;
        }
        variables.clear();
        variables.putAll(function.callerVariables);
        if (function.returnVariable != null && !function.returnVariable.isEmpty()) {
            checkMemory(function.returnVariable, result);
            variables.put(function.returnVariable, result.deepCopy());
            observe("函数返回 " + function.returnVariable, result.toString());
        }
        if (!frames.isEmpty()) frames.peek().index++;
    }
    private static Frame enclosingFunction() {
        for (Frame f : frames) if (f.functionName != null) return f;
        return null;
    }
    private static void restoreFunctionScopesOnPause() {
        for (Frame frame : frames) {
            if (frame.functionName == null) continue;
            variables.clear();
            variables.putAll(frame.callerVariables);
        }
    }
    private static void callFunction(KurumiTaskPlanner.Statement stmt, Frame caller) {
        String name = stmt.step().action();
        KurumiTaskPlanner.Statement definition = functions.get(name);
        if (definition == null) throw new IllegalArgumentException("没有定义函数: " + name);
        for (Frame frame : frames) if (name.equals(frame.functionName))
            throw new IllegalArgumentException("禁止函数递归: " + name);
        String parameters = definition.step().itemId();
        String[] names = parameters.isEmpty() ? new String[0] : parameters.split(",");
        var args = KurumiExpressions.arguments(stmt.step().itemId(), variables);
        if (args.size() != names.length) throw new IllegalArgumentException(name + " 参数数量应为 " + names.length);
        var saved = new java.util.HashMap<>(variables);
        Frame called = new Frame(definition.body(), null);
        called.functionName = name;
        called.returnVariable = stmt.step().target();
        called.callerVariables = saved;
        for (int i = 0; i < names.length; i++) variables.put(names[i], args.get(i).deepCopy());
        frames.push(called);
    }
    private static void completeCondition(boolean result) {
        KurumiTaskPlanner.Statement stmt = pendingStatement;
        Frame frame = frames.peek();
        pendingStatement = null;
        pendingCondition = null;
        awaitingChest = false;
        awaitingCome = false;
        if (frame == null || stmt == null) { cancel(); return; }
        if ("IF".equals(stmt.op()) || "EXPR_IF".equals(stmt.op())) {
            frame.index++;
            List<KurumiTaskPlanner.Statement> branch = result ? stmt.body() : stmt.otherwise();
            if (!branch.isEmpty()) frames.push(new Frame(branch, null));
        } else if ("WHILE".equals(stmt.op()) || "EXPR_WHILE".equals(stmt.op())) {
            if (!result) { frame.index++; return; }
            if (++frame.iterations > MAX_ITERATIONS) {
                say("脚本循环达到每个 WHILE 最多 " + MAX_ITERATIONS + " 次的限制");
                cancel();
                return;
            }
            frames.push(new Frame(stmt.body(), stmt));
        }
    }
    private static void tick(ClientTickEvent.Post event) {
        if (!running) return;
        if (KurumiSurvivalBridge.eating()) return;
        var mc = Minecraft.getInstance();
        if (mc.player == null || mc.getConnection() == null) { cancel(); return; }
        if (System.currentTimeMillis() - started > TIMEOUT) {
            say("脚本超过20分钟，已停止");
            cancel();
            return;
        }
        if (awaitingVisionId != 0) {
            int state = KurumiScreenshotBridge.status(awaitingVisionId);
            if (state == 0) return;
            if (state < 0) {
                KurumiWebMonitor.log("截图失败或等待超时");
                cancel();
                return;
            }
            finishedRunVisionId = awaitingVisionId;
            awaitingVisionId = 0;
            observe("AI视觉观察", "已获取当前游戏截图；图像将通过单独的多模态消息传输");
            restoreFunctionScopesOnPause();
            finishedRunObserved = true;
            finishRun(true, "observe(image) 主动交还截图给 AI");
            running = false;
            frames.clear();
            KurumiWebMonitor.state("等待 AI 分析截图");
            return;
        }
        if (sleepUntil > 0) {
            if (System.currentTimeMillis() < sleepUntil) return;
            sleepUntil = 0;
            KurumiWebMonitor.log("sleep(): 等待结束，继续执行");
        }
        if (awaitingContainerTransfer) {
            if (KurumiInteractionBridge.busy()) return;
            awaitingContainerTransfer = false;
            BaritoneBridge.Result transfer = KurumiInteractionBridge.lastTransfer();
            lastResultSuccess = transfer.success();
            finishPendingAction(transfer.success(), transfer.message());
            KurumiWebMonitor.log("put_item 完成校验：" + transfer.message());
            if (!transfer.success() && !assignedResult) cancel();
            return;
        }
        if (awaitingItemUse) {
            if (KurumiItemUseBridge.busy()) return;
            awaitingItemUse = false;
            lastResultSuccess = KurumiItemUseBridge.lastSucceeded();
            finishPendingAction(lastResultSuccess,
                    lastResultSuccess ? "物品已使用，客户端观察到消耗" : "物品使用没有在时限内完成");
            KurumiWebMonitor.log("use_item(): " + (lastResultSuccess ? "使用成功" : "使用失败或超时"));
            if (!lastResultSuccess && !assignedResult) cancel();
            return;
        }
        if (awaitingMenu) {
            boolean menuReady = awaitingChestMenu
                    ? mc.player.containerMenu instanceof net.minecraft.world.inventory.ChestMenu
                    : mc.player.containerMenu != mc.player.inventoryMenu;
            if (menuReady) {
                awaitingMenu = false;
                awaitingChestMenu = false;
                lastResultSuccess = true;
                finishPendingAction(true, "已由客户端确认容器菜单打开");
                KurumiWebMonitor.log("容器菜单已打开并验证，不必发送完整槽位给 AI");
            } else if (System.currentTimeMillis() - menuStarted > 5000L) {
                awaitingMenu = false;
                awaitingChestMenu = false;
                finishPendingAction(false, "等待容器界面超时");
                KurumiWebMonitor.log("等待容器界面超时");
                lastResultSuccess = false;
                if (!assignedResult) cancel();
            }
            return;
        }
        if (awaitingExternal) {
            if (KurumiVillagerTradeBridge.busy() || KurumiLongTaskBridge.busy() || KurumiAutoCraftBridge.busy()
                    || KurumiTakeAllBridge.busy()
                    || KurumiChestBridge.busy() || KurumiCategoryStorageBridge.busy() || KurumiRepairBridge.busy() || KurumiPickupBridge.busy()) {
                long timeout = (KurumiLongTaskBridge.busy() || KurumiVillagerTradeBridge.busy())
                        ? 300000L : (KurumiCategoryStorageBridge.busy() || KurumiRepairBridge.busy()) ? 600000L
                        : KurumiPickupBridge.busy() ? 150000L : 90000L;
                if (System.currentTimeMillis() - externalStarted > timeout) {
                    KurumiWebMonitor.log("异步操作等待超时，停止脚本");
                    cancel();
                }
                return;
            }
            awaitingExternal = false;
            if (awaitingVillagerTrade) {
                awaitingVillagerTrade = false;
                String tradeReport = KurumiVillagerTradeBridge.lastReport();
                lastResultSuccess = KurumiVillagerTradeBridge.lastSucceeded();
                observe("村民交易/自动购买结果", tradeReport);
                finishPendingAction(lastResultSuccess, tradeReport);
                if (!lastResultSuccess && !assignedResult) cancel();
            } else if (awaitingRepair) {
                awaitingRepair = false;
                String repairReport = KurumiRepairBridge.status();
                lastResultSuccess = KurumiRepairBridge.lastSucceeded();
                observe("附近环境修复结果", repairReport);
                finishPendingAction(lastResultSuccess, repairReport);
            } else if (awaitingCategoryStorage) {
                awaitingCategoryStorage = false;
                String storageReport = KurumiCategoryStorageBridge.status();
                lastResultSuccess = KurumiCategoryStorageBridge.lastSucceeded();
                observe("分类存放任务结果", storageReport);
                finishPendingAction(lastResultSuccess, storageReport);
            } else if (awaitingPickup) {
                awaitingPickup = false;
                String pickupReport = KurumiPickupBridge.lastReport();
                lastResultSuccess = KurumiPickupBridge.lastSucceeded();
                observe("掉落物拾取结果", pickupReport);
                finishPendingAction(lastResultSuccess, pickupReport);
                if (!lastResultSuccess && !assignedResult) cancel();
            } else if (awaitingCraft) {
                awaitingCraft = false;
                String craftStatus = KurumiAutoCraftBridge.status();
                observe("合成任务结果", craftStatus);
                lastResultSuccess = KurumiAutoCraftBridge.lastSucceeded();
                finishPendingAction(lastResultSuccess, craftStatus);
            } else if (pendingActionVariable != null) {
                assignActionResult(pendingActionVariable, true, false,
                        "异步操作已停止，最终效果需要重新查询确认");
                pendingActionVariable = null;
            }
            KurumiWebMonitor.log("异步操作已结束；结果已记录，必要时由 AI 根据结果继续决策");
            return;
        }
        if (awaitingBed) {
            if (KurumiBedShortcut.busy()) return;
            awaitingBed = false;
            lastResultSuccess = KurumiBedShortcut.lastInteractionAccepted();
            finishPendingAction(lastResultSuccess,
                    lastResultSuccess ? "已尝试床交互，未校验实际睡眠" : "床交互未被接受");
            KurumiWebMonitor.log("sleep_in_bed(): "
                    + (lastResultSuccess ? "床交互已经执行，本次动作完成，不再校验睡眠" : "未成功交互床"));
            if (!lastResultSuccess && !assignedResult) {
                say("未能与床交互，停止后续脚本");
                cancel();
            }
            return;
        }
        if (awaitingCome) {
            var target = mc.level == null ? java.util.Optional.<net.minecraft.world.entity.player.Player>empty()
                    : mc.level.players().stream()
                    .filter(p -> comeTarget != null && comeTarget.equalsIgnoreCase(p.getName().getString()))
                    .findFirst();
            if (target.isPresent() && mc.player.distanceToSqr(target.get()) <= 9.0) {
                BaritoneBridge.stop();
                comeFollowing = false;
                awaitingCome = false;
                lastResultSuccess = true;
                KurumiWebMonitor.log("come(): 已靠近 " + comeTarget + "，自动取消 follow");
                say("主人~ 我已经过来啦！");
                KurumiWebMonitor.log("talk: 主人~ 我已经过来啦！");
            } else if (System.currentTimeMillis() - comeStarted > 90000L) {
                BaritoneBridge.stop();
                comeFollowing = false;
                awaitingCome = false;
                lastResultSuccess = false;
                KurumiWebMonitor.log("come(): 跟随90秒未能抵达，已停止");
                if (!assignedResult) { say("未能靠近目标玩家，已停止后续动作"); cancel(); }
            }
            return;
        }
        if (awaitingChestSearch) {
            if (KurumiChestSearch.busy()) return;
            awaitingChestSearch = false;
            lastResultSuccess = KurumiChestSearch.lastSucceeded();
            KurumiWebMonitor.log("箱子任务结果：" + KurumiChestSearch.status());
            observe("箱子任务", KurumiChestSearch.status());
            boolean assigned = pendingActionVariable != null;
            finishPendingAction(lastResultSuccess, KurumiChestSearch.status());
            if (!lastResultSuccess && !assigned) {
                // The structured result is handed back to the model so it can explain
                // partial collection, missing quantity, or skipped chests naturally.
                finishRun(true, "箱子任务已结束，结果已交还 AI");
                running = false;
                frames.clear();
            }
            return;
        }
        if (awaitingBlockBreak) {
            if (KurumiBlockBreakingBridge.busy()) return;
            awaitingBlockBreak = false;
            lastResultSuccess = KurumiBlockBreakingBridge.lastSucceeded();
            KurumiWebMonitor.log("破坏方块验证：" + lastResultSuccess);
            observe("破坏方块", String.valueOf(lastResultSuccess));
            boolean assigned = pendingActionVariable != null;
            finishPendingAction(lastResultSuccess, "方块破坏验证：" + lastResultSuccess);
            if (!lastResultSuccess && !assigned) {
                say("破坏方块失败，已停止");
                cancel();
            }
            return;
        }
        if (awaitingAction) {
            if (KurumiPlanExecutor.busy()) return;
            awaitingAction = false;
            lastResultSuccess = KurumiPlanExecutor.lastSucceeded();
            KurumiWebMonitor.log("动作结束，验证结果：" + lastResultSuccess);
            observe("异步动作完成", String.valueOf(lastResultSuccess));
            boolean assigned = pendingActionVariable != null;
            finishPendingAction(lastResultSuccess, "动作完成验证：" + lastResultSuccess);
            if (!lastResultSuccess && !assignedResult && !assigned) {
                say("脚本动作失败，已停止");
                cancel();
            }
            return;
        }
        if (awaitingChest) {
            if (KurumiChestInspector.busy()) return;
            int count = KurumiChestInspector.observedCount(pendingCondition.itemId());
            if (count < 0) {
                say("箱子条件检查失败，已停止");
                cancel();
                return;
            }
            KurumiWebMonitor.log("箱子数量检查：" + count);
            completeCondition(matches(count, pendingCondition));
            return;
        }
        if (frames.isEmpty()) {
            finishRun(true, "脚本全部完成");
            running = false;
            KurumiWebMonitor.state("当前脚本阶段完成，等待 AI 决策");
            return;
        }
        Frame frame = frames.peek();
        if (frame.index >= frame.statements.size()) {
            if (frame.functionName != null) {
                finishFunction(frame, com.google.gson.JsonNull.INSTANCE);
                return;
            }
            if (frame.forVariable != null) {
                if (frame.forItems != null) {
                    int next = frame.forValue + 1;
                    if (next < frame.forEnd) {
                        if (++frame.iterations > 100) {
                            KurumiWebMonitor.log("for 遍历超过100次，脚本已停止");
                            cancel();
                            return;
                        }
                        frame.forValue = next;
                        variables.put(frame.forVariable, frame.forItems.get(next).deepCopy());
                        frame.index = 0;
                        return;
                    }
                    frames.pop();
                    if (!frames.isEmpty()) frames.peek().index++;
                    return;
                }
                long next = (long) frame.forValue + frame.forStep;
                if ((frame.forStep > 0 && next < frame.forEnd)
                        || (frame.forStep < 0 && next > frame.forEnd)) {
                    if (++frame.iterations > 100) {
                        KurumiWebMonitor.log("for 循环超过100次，脚本已停止");
                        cancel();
                        return;
                    }
                    frame.forValue = (int) next;
                    variables.put(frame.forVariable, new com.google.gson.JsonPrimitive(frame.forValue));
                    frame.index = 0;
                    return;
                }
                frames.pop();
                if (!frames.isEmpty()) frames.peek().index++;
                return;
            }
            frames.pop();
            return;
        }
        var stmt = frame.statements.get(frame.index);
        if (KurumiFishingBridge.busy() && ("ACTION".equals(stmt.op())
                || "ACTION_RESULT".equals(stmt.op()) || "FARM".equals(stmt.op())
                || "FARM_RESULT".equals(stmt.op())
                || ("EXPR_CALL".equals(stmt.op())
                    && !java.util.Set.of("talk", "observe", "sleep", "fish", "stop_fishing")
                            .contains(stmt.step().action()))
                || "EXPR_ACTION_ASSIGN".equals(stmt.op()))) {
            KurumiWebMonitor.log("钓鱼仍在进行，请先 stop_fishing() 再执行其他世界操作");
            finishRun(false, "钓鱼与其他世界操作冲突，请先 stop_fishing()");
            running = false;
            frames.clear();
            return;
        }
        KurumiWebMonitor.step(stmt, actions, frame.iterations, lastResultSuccess);
        switch (stmt.op()) {
            case "DEF" -> frame.index++;
            case "FOR_EACH" -> {
                try {
                    var value = KurumiExpressions.evaluate(stmt.step().itemId(), variables);
                    var items = KurumiToolResults.array(value);
                    if (items == null) throw new IllegalArgumentException("遍历目标必须是列表");
                    if (items.size() > 100) throw new IllegalArgumentException("列表最多遍历100项");
                    if (items.size() == 0) frame.index++;
                    else {
                        variables.put(stmt.step().target(), items.get(0).deepCopy());
                        frames.push(new Frame(stmt, items));
                    }
                } catch (RuntimeException ex) {
                    KurumiWebMonitor.log("for 列表遍历失败：" + ex.getMessage());
                    cancel();
                }
            }
            case "CALL_FUNCTION" -> {
                try {
                    callFunction(stmt, frame);
                } catch (RuntimeException ex) {
                    KurumiWebMonitor.log("自定义函数调用失败：" + ex.getMessage());
                    cancel();
                }
            }
            case "FOR_EXPR" -> {
                try {
                    var parts = KurumiExpressions.arguments(stmt.step().itemId(), variables);
                    if (parts.size() < 1 || parts.size() > 3)
                        throw new IllegalArgumentException("range 参数必须为1到3个");
                    int start = parts.size() == 1 ? 0 : parts.get(0).getAsInt();
                    int end = parts.size() == 1 ? parts.get(0).getAsInt() : parts.get(1).getAsInt();
                    int step = parts.size() == 3 ? parts.get(2).getAsInt() : 1;
                    if (step == 0 || Math.abs((long) start) > 100_000 || Math.abs((long) end) > 100_000
                            || Math.abs((long) step) > 100_000)
                        throw new IllegalArgumentException("range 参数超出限制");
                    long count = step > 0 ? Math.max(0, ((long) end - start + step - 1) / step)
                            : Math.max(0, ((long) start - end - step - 1) / -(long) step);
                    if (count > 100) throw new IllegalArgumentException("range 最多循环100次");
                    if (count == 0) frame.index++;
                    else {
                        variables.put(stmt.step().target(), new com.google.gson.JsonPrimitive(start));
                        frames.push(new Frame(stmt, start, end, step));
                    }
                } catch (RuntimeException ex) {
                    KurumiWebMonitor.log("for range 表达式失败：" + ex.getMessage());
                    cancel();
                }
            }
            case "FOR" -> {
                String[] range = stmt.step().itemId().split(",", -1);
                int start = Integer.parseInt(range[0]);
                int end = Integer.parseInt(range[1]);
                int step = Integer.parseInt(range[2]);
                if ((step > 0 && start >= end) || (step < 0 && start <= end)) {
                    frame.index++;
                } else {
                    variables.put(stmt.step().target(), new com.google.gson.JsonPrimitive(start));
                    frames.push(new Frame(stmt, start, end, step));
                }
            }
            case "EXPR_EVAL" -> {
                try {
                    KurumiExpressions.evaluate(stmt.step().itemId(), variables);
                    frame.index++;
                } catch (RuntimeException ex) {
                    KurumiWebMonitor.log("查询调用失败：" + ex.getMessage());
                    cancel();
                }
            }
            case "EXPR_ASSIGN" -> {
                try {
                    String name = stmt.step().target();
                    var value = KurumiExpressions.evaluate(stmt.step().itemId(), variables);
                    if (value.toString().length() > 262144)
                        throw new IllegalArgumentException("单个变量超过256KB，需要分批读取");
                    checkMemory(name, value);
                    variables.put(name, value.deepCopy());
                    String summary = value.toString();
                    KurumiWebMonitor.log("赋值 " + name + " = "
                            + summary.substring(0, Math.min(400, summary.length())));
                    observe("变量 " + name, summary.length() <= 200 ? summary
                            : "已保存结构化数据（" + summary.length() + "字符），使用 observe(" + name + ") 发送完整结果");
                    frame.index++;
                } catch (RuntimeException ex) {
                    failAndCancel("变量赋值失败：" + ex.getMessage());
                }
            }
            case "EXPR_IF", "EXPR_WHILE" -> {
                try {
                    boolean yes = KurumiExpressions.truth(
                            KurumiExpressions.evaluate(stmt.step().itemId(), variables));
                    pendingStatement = stmt;
                    completeCondition(yes);
                } catch (RuntimeException ex) {
                    failAndCancel("条件表达式失败：" + ex.getMessage());
                }
            }
            case "EXPR_CALL", "EXPR_ACTION_ASSIGN" -> {
                boolean assign = "EXPR_ACTION_ASSIGN".equals(stmt.op());
                String resultVariable = assign ? stmt.step().target() : null;
                try {
                    String name = stmt.step().action();
                    if ("observe".equals(name)) {
                        var batch = KurumiObserveBatch.prepare(stmt.step().itemId(), variables);
                        if (batch.screenshotId() != 0
                                && KurumiScreenshotBridge.status(batch.screenshotId()) < 0)
                                throw new IllegalArgumentException("截图已过期或不可用，请重新截图");
                        int required = 0;
                        for (var entry : batch.values())
                            required += entry.value().length() + entry.label().length() + 10;
                        if (observationCount + batch.values().size() + (batch.screenshotId() != 0 ? 1 : 0) > 18
                                || observations.length() + required + 160 > 32000)
                            throw new IllegalArgumentException("批量观察结果超出容量，请减少参数或缩小查询范围");
                        for (var entry : batch.values()) {
                            observe("AI观察 " + entry.label(), entry.value());
                        }
                        if (batch.screenshotId() != 0) {
                            awaitingVisionId = batch.screenshotId();
                            return;
                        }
                        restoreFunctionScopesOnPause();
                        finishedRunObserved = true;
                        finishRun(true, "observe() 已批量交还 " + batch.values().size() + " 项观察给 AI");
                        running = false;
                        frames.clear();
                        KurumiWebMonitor.state("等待 AI 分析观察结果");
                        return;
                    }
                    var args = KurumiExpressions.arguments(stmt.step().itemId(), variables);
                    if ("talk".equals(name)) {
                        if (args.size()!=1 && args.size()!=2) throw new IllegalArgumentException("talk 需要文本和可选情绪参数");
                        long now = System.currentTimeMillis();
                        if (publicMessages >= 12) throw new IllegalArgumentException("talk 次数超限");
                        if (now - lastPublicMessageAt < 2000) return;
                        String msg = KurumiExpressions.text(args.get(0));
                        if (msg.isBlank() || msg.startsWith("/") || msg.contains("\n"))
                            throw new IllegalArgumentException("消息内容不合法");
                        if (msg.length() > 120) msg=msg.substring(0,108)+"...(已截断)";
                        String emotion = args.size()==2 ? KurumiExpressions.text(args.get(1)) : null;
                        if (emotion != null) KurumiEmotion.caption(emotion);
                        KurumiSpeech.say(msg, emotion);
                        KurumiWebMonitor.log("talk(表达式): " + msg);
                        observe("talk", msg);
                        publicMessages++;
                        lastPublicMessageAt = now;
                        frame.index++;
                        return;
                    }
                    if ("sleep".equals(name)) {
                        if (args.size()!=1) throw new IllegalArgumentException("sleep 需要一个参数");
                        int secs = KurumiExpressions.integer(args.get(0));
                        if (secs < 1 || secs > 120) throw new IllegalArgumentException("sleep 仅支持1到120秒");
                        sleepUntil = System.currentTimeMillis() + secs * 1000L;
                        frame.index++;
                        return;
                    }
                    if ("fish".equals(name) || "stop_fishing".equals(name)) {
                        if (!args.isEmpty()) throw new IllegalArgumentException(name + " 不接受参数");
                        if (++actions > MAX_ACTIONS) throw new IllegalArgumentException("动作次数达到上限");
                        BaritoneBridge.Result fishing = "fish".equals(name)
                                ? KurumiFishingBridge.start() : KurumiFishingBridge.stop();
                        lastResultSuccess = fishing.success();
                        observe("钓鱼动作 " + name, fishing.message());
                        KurumiWebMonitor.log("钓鱼指令 " + name + "：" + fishing.message());
                        if (assign) assignActionResult(resultVariable, fishing.success(), false, fishing.message());
                        frame.index++;
                        if (!fishing.success() && !assign) {
                            finishRun(false, fishing.message());
                            running = false;
                            frames.clear();
                        }
                        return;
                    }
                    if (++actions > MAX_ACTIONS) throw new IllegalArgumentException("动作次数达到上限");
                    BaritoneBridge.Result outcome;
                    if ("craft".equals(name)) {
                        requireArgumentCount(name, args, 2);
                        String itemId = KurumiExpressions.text(args.get(0));
                        int quantity = KurumiExpressions.integer(args.get(1));
                        outcome = KurumiAutoCraftBridge.craft(itemId, quantity);
                        if (outcome.success() && KurumiAutoCraftBridge.busy()) {
                            awaitingExternal = true;
                            awaitingCraft = true;
                            externalStarted = System.currentTimeMillis();
                        }
                    } else if ("auto_swim_on".equals(name) || "auto_swim_off".equals(name)) {
                        requireArgumentCount(name, args, 0);
                        outcome = KurumiWaterSurvivalBridge.setEnabled("auto_swim_on".equals(name));
                    } else if ("auto_swim_status".equals(name)) {
                        requireArgumentCount(name, args, 0);
                        outcome = KurumiWaterSurvivalBridge.status();
                    } else if ("chest_target".equals(name)) {
                        if (args.isEmpty()) outcome = KurumiChestBridge.clearTarget();
                        else {
                        requireArgumentCount(name, args, 3);
                        outcome = KurumiChestBridge.target(KurumiExpressions.integer(args.get(0)),
                                KurumiExpressions.integer(args.get(1)), KurumiExpressions.integer(args.get(2)));
                        }
                    } else if ("close_container".equals(name)) {
                        requireArgumentCount(name, args, 0);
                        if (mc.player.containerMenu == mc.player.inventoryMenu)
                            outcome = new BaritoneBridge.Result(true, "已处于背包界面");
                        else {
                            mc.player.closeContainer();
                            outcome = new BaritoneBridge.Result(true, "已请求关闭容器");
                        }
                    } else if ("goto".equals(name)) {
                        if (args.size()!=3) throw new IllegalArgumentException("goto 需要3个坐标");
                        int x=KurumiExpressions.integer(args.get(0));
                        int y=KurumiExpressions.integer(args.get(1));
                        int z=KurumiExpressions.integer(args.get(2));
                        if (y < -64 || y > 320 || Math.abs((long)x)>30000000 || Math.abs((long)z)>30000000)
                            throw new IllegalArgumentException("坐标超出世界范围");
                        var destination = new net.minecraft.core.BlockPos(x,y,z);
                        outcome = null;
                        // If the coordinate is an occupied block, walk beside it instead of into it.
                        if (mc.level != null && mc.level.hasChunkAt(destination)
                                && !mc.level.getBlockState(destination)
                                        .getCollisionShape(mc.level,destination).isEmpty()) {
                            net.minecraft.core.BlockPos nearest=null;
                            double best=Double.POSITIVE_INFINITY;
                            for (var direction : net.minecraft.core.Direction.Plane.HORIZONTAL) {
                                var pos=destination.relative(direction);
                                if (!mc.level.hasChunkAt(pos) || !mc.level.hasChunkAt(pos.above())
                                        || !mc.level.hasChunkAt(pos.below())) continue;
                                if (!mc.level.getBlockState(pos).getCollisionShape(mc.level,pos).isEmpty()
                                        || !mc.level.getBlockState(pos.above()).getCollisionShape(mc.level,pos.above()).isEmpty()
                                        || mc.level.getBlockState(pos.below()).getCollisionShape(mc.level,pos.below()).isEmpty())
                                    continue;
                                double distance=pos.distSqr(mc.player.blockPosition());
                                if (distance<best) {best=distance;nearest=pos;}
                            }
                            if (nearest == null) {
                                outcome = new BaritoneBridge.Result(false, "目标周围没有可站立位置");
                            } else destination=nearest;
                        }
                        if (outcome == null) {
                        var step=new KurumiTaskPlanner.Step("GOTO","",1,destination.getX(),
                                destination.getY(),destination.getZ(),"");
                        var plan=new KurumiTaskPlanner.Plan(List.of(step),1,1,1,List.of());
                        outcome=KurumiPlanExecutor.start(plan);
                        if (outcome.success()) awaitingAction=true;
                        }
                    } else if ("look".equals(name)) {
                        if (args.size()!=2) throw new IllegalArgumentException("look 需要 yaw 和 pitch 两个角度");
                        outcome=KurumiLookBridge.look(args.get(0).getAsDouble(),args.get(1).getAsDouble());
                    } else if ("look_at".equals(name)) {
                        if (args.size()==1) {
                            outcome=KurumiLookBridge.lookAtId(KurumiExpressions.text(args.get(0)));
                        } else if (args.size()==3) {
                            // User-facing XYZ denotes a block position; look at its center.
                            outcome=KurumiLookBridge.lookAt(
                                    KurumiExpressions.integer(args.get(0))+0.5,
                                    KurumiExpressions.integer(args.get(1))+0.5,
                                    KurumiExpressions.integer(args.get(2))+0.5);
                        } else throw new IllegalArgumentException("look_at 需要方块/实体ID或三个整数坐标");
                    } else if ("move".equals(name)) {
                        if (args.size()!=2) throw new IllegalArgumentException("move 需要两个参数");
                        String direction=KurumiExpressions.text(args.get(0));
                        int blocks=KurumiExpressions.integer(args.get(1));
                        if (!java.util.Set.of("forward","back","left","right").contains(direction)
                                || blocks < 1 || blocks > 16) throw new IllegalArgumentException("move 参数无效");
                        outcome=BaritoneBridge.moveRelative(direction,blocks);
                    } else if ("interact".equals(name) || "use_item".equals(name)
                            || "hold_use_item".equals(name) || "equip_main_hand".equals(name)) {
                        if ("hold_use_item".equals(name)) {
                            if (args.size()!=2) throw new IllegalArgumentException("hold_use_item 需要物品ID和持续秒数");
                            String item=KurumiExpressions.text(args.get(0));
                            if (!item.matches("[a-z0-9_.-]+:[a-z0-9_./-]{1,128}"))
                                throw new IllegalArgumentException("物品ID无效");
                            outcome=KurumiItemUseBridge.hold(item, KurumiExpressions.integer(args.get(1)));
                            if (outcome.success()) awaitingItemUse=true;
                        } else {
                            if (args.size()!=1 && !("interact".equals(name) && args.size()==2))
                                throw new IllegalArgumentException("指令参数错误；interact 可传实体ID和UUID");
                            String id=KurumiExpressions.text(args.get(0));
                            if (!id.matches("[a-z0-9_.-]+:[a-z0-9_./-]{1,128}"))
                                throw new IllegalArgumentException("方块或物品ID无效");
                            outcome="interact".equals(name) ? KurumiInteractionBridge.interact(id,
                                    args.size()==2 ? KurumiExpressions.text(args.get(1)) : null)
                                    : "use_item".equals(name) ? KurumiItemUseBridge.use(id)
                                    : KurumiEquipBridge.mainHand(id);
                            if (outcome.success() && "use_item".equals(name)) awaitingItemUse = true;
                        }
                    } else if ("scan_villagers".equals(name)) {
                        requireArgumentCount(name, args, 0);
                        outcome = KurumiVillagerTradeBridge.scanNearby();
                        if (outcome.success()) {
                            lastResultSuccess = true;
                            observe("附近村民身份列表", outcome.message());
                        }
                    } else if ("villager_trade".equals(name)) {
                        if (args.size() > 1)
                            throw new IllegalArgumentException("villager_trade 最多接受一个职业参数；不填则选择最近村民");
                        String profession = args.isEmpty() ? "" : KurumiExpressions.text(args.get(0));
                        outcome = KurumiVillagerTradeBridge.start(profession);
                        if (outcome.success() && KurumiVillagerTradeBridge.busy()) {
                            awaitingVillagerTrade = true;
                            awaitingExternal = true;
                            externalStarted = System.currentTimeMillis();
                        } else if (outcome.success()) {
                            lastResultSuccess = KurumiVillagerTradeBridge.lastSucceeded();
                            observe("村民交易列表（只读）", KurumiVillagerTradeBridge.lastReport());
                        }
                    } else if ("trade_for".equals(name)) {
                        if (args.isEmpty() || args.size() > 2)
                            throw new IllegalArgumentException("trade_for 需要目标物品名称或ID，可选第二个参数为目标数量");
                        String itemQuery = KurumiExpressions.text(args.get(0));
                        int quantity = args.size() == 2 ? KurumiExpressions.integer(args.get(1)) : 1;
                        outcome = KurumiVillagerTradeBridge.tradeFor(itemQuery, quantity);
                        if (outcome.success() && KurumiVillagerTradeBridge.busy()) {
                            awaitingVillagerTrade = true;
                            awaitingExternal = true;
                            externalStarted = System.currentTimeMillis();
                        } else if (outcome.success()) {
                            lastResultSuccess = KurumiVillagerTradeBridge.lastSucceeded();
                            observe("自动村民交易结果", KurumiVillagerTradeBridge.lastReport());
                        }
                    } else if ("sell_all".equals(name)) {
                        requireArgumentCount(name, args, 1);
                        String itemQuery = KurumiExpressions.text(args.get(0));
                        outcome = KurumiVillagerTradeBridge.sellAll(itemQuery);
                        if (outcome.success() && KurumiVillagerTradeBridge.busy()) {
                            awaitingVillagerTrade = true;
                            awaitingExternal = true;
                            externalStarted = System.currentTimeMillis();
                        } else if (outcome.success()) {
                            lastResultSuccess = KurumiVillagerTradeBridge.lastSucceeded();
                            observe("村民自动出售结果", KurumiVillagerTradeBridge.lastReport());
                        }
                    } else if ("put_item".equals(name) || "take_item".equals(name)) {
                        if ("put_item".equals(name)) {
                            if (args.size() != 2 && args.size() != 3)
                                throw new IllegalArgumentException("put_item 需要物品ID、数量及可选的槽位");
                            outcome = KurumiInteractionBridge.putItem(
                                    KurumiExpressions.text(args.get(0)),
                                    KurumiExpressions.integer(args.get(1)),
                                    args.size() == 3 ? KurumiExpressions.text(args.get(2)) : "auto");
                        } else {
                            if (args.size() != 1 && args.size() != 2)
                                throw new IllegalArgumentException("take_item 需要物品ID及可选数量（省略表示全部）");
                            outcome = args.size() == 1
                                    ? KurumiInteractionBridge.takeItemAll(KurumiExpressions.text(args.get(0)))
                                    : KurumiInteractionBridge.takeItem(
                                            KurumiExpressions.text(args.get(0)),
                                            KurumiExpressions.integer(args.get(1)));
                        }
                    } else if (KurumiTaskPlanner.assignableAction(name)
                            && !java.util.Set.of("search_chests", "take_from_memory",
                                    "break_block", "place_block").contains(name)) {
                        // Remaining game commands use the same structured result contract as
                        // movement and inventory transfers, including formerly fixed syntax.
                        outcome = switch (name) {
                            case "stop" -> {
                                requireArgumentCount(name, args, 0);
                                yield BaritoneBridge.stop();
                            }
                            case "sleep_in_bed" -> {
                                requireArgumentCount(name, args, 0);
                                BaritoneBridge.Result result = KurumiBedShortcut.start();
                                if (result.success() && KurumiBedShortcut.busy()) awaitingBed = true;
                                yield result;
                            }
                            case "tpa_request", "tpa_accept" -> {
                                requireArgumentCount(name, args, 0);
                                yield "tpa_request".equals(name) ? KurumiTpaBridge.request()
                                        : KurumiTpaBridge.accept();
                            }
                            case "tpa_request_to" -> {
                                requireArgumentCount(name, args, 1);
                                yield KurumiTpaBridge.requestTo(KurumiExpressions.text(args.get(0)));
                            }
                            case "craft_open", "chest_open" -> {
                                requireArgumentCount(name, args, 0);
                                yield "craft_open".equals(name)
                                        ? KurumiCraftingBridge.open() : KurumiChestBridge.open();
                            }
                            case "chest_put_all", "chest_take_all", "take_all_items" -> {
                                requireArgumentCount(name, args, 0);
                                yield "chest_put_all".equals(name) ? KurumiChestBridge.putAll()
                                        : "chest_take_all".equals(name) ? KurumiChestBridge.takeAll()
                                        : KurumiTakeAllBridge.start();
                            }
                            case "drop_all", "pickup_all" -> {
                                requireArgumentCount(name, args, 0);
                                yield "drop_all".equals(name) ? KurumiDropBridge.dropAll()
                                        : KurumiPickupBridge.pickupAll(null);
                            }
                            case "drop_item_all", "pickup_item_all", "chest_put_item_all" -> {
                                requireArgumentCount(name, args, 1);
                                String item = KurumiExpressions.text(args.get(0));
                                yield "drop_item_all".equals(name) ? KurumiDropBridge.dropItemAll(item)
                                        : "pickup_item_all".equals(name) ? KurumiPickupBridge.pickupAll(item)
                                        : KurumiChestBridge.putItemAll(item);
                            }
                            case "drop", "pickup", "chest_put", "chest_take", "collect_and_store" -> {
                                requireArgumentCount(name, args, 2);
                                String item = KurumiExpressions.text(args.get(0));
                                int quantity = KurumiExpressions.integer(args.get(1));
                                yield switch (name) {
                                    case "drop" -> KurumiDropBridge.drop(item, quantity);
                                    case "pickup" -> KurumiPickupBridge.pickup(item, quantity);
                                    case "chest_put" -> KurumiChestBridge.put(item, quantity);
                                    case "chest_take" -> KurumiChestBridge.takeItem(item, quantity);
                                    default -> KurumiLongTaskBridge.collectAndStore(item, quantity);
                                };
                            }
                            case "farm" -> {
                                requireArgumentCount(name, args, 1);
                                int radius = KurumiExpressions.integer(args.get(0));
                                if (radius < 4 || radius > 32) throw new IllegalArgumentException("farm 半径只能4到32");
                                yield BaritoneBridge.farm(radius);
                            }
                            case "chain_on", "chain_off" -> {
                                requireArgumentCount(name, args, 0);
                                yield KurumiChainBridge.setEnabled("chain_on".equals(name));
                            }
                            case "equip_armor" -> {
                                requireArgumentCount(name, args, 1);
                                yield KurumiEquipBridge.armor(KurumiExpressions.text(args.get(0)));
                            }
                            case "come", "follow", "mine", "attack", "attack_mob", "attack_player" -> {
                                requireArgumentCount(name, args, 1);
                                String target = KurumiExpressions.text(args.get(0));
                                yield switch (name) {
                                    case "come" -> BaritoneBridge.comeToPlayer(target);
                                    case "follow" -> BaritoneBridge.followPlayer(target);
                                    case "mine" -> BaritoneBridge.mineBlock(target);
                                    case "attack_mob" -> KurumiCombatBridge.attackMob(target);
                                    case "attack_player" -> KurumiCombatBridge.attackPlayer(target);
                                    default -> target.contains(":") ? KurumiCombatBridge.attackMob(target)
                                            : KurumiCombatBridge.attackPlayer(target);
                                };
                            }
                            default -> throw new IllegalArgumentException("动作不在白名单: " + name);
                        };
                        if (outcome.success()) {
                            if ("craft_open".equals(name) || "chest_open".equals(name)) {
                                awaitingMenu = true;
                                awaitingChestMenu = "chest_open".equals(name);
                                menuStarted = System.currentTimeMillis();
                            }
                            if (KurumiLongTaskBridge.busy() || KurumiAutoCraftBridge.busy()
                                    || KurumiTakeAllBridge.busy() || KurumiVillagerTradeBridge.busy() || KurumiChestBridge.busy()
                                    || KurumiPickupBridge.busy()) {
                                awaitingExternal = true;
                                awaitingPickup = KurumiPickupBridge.busy();
                                externalStarted = System.currentTimeMillis();
                            }
                        }
                    } else if ("repair_nearby".equals(name) || "repair_craters".equals(name)
                            || "repair_structures".equals(name)) {
                        if (args.size() > 1) throw new IllegalArgumentException(name + " 只接受可选半径");
                        Integer radius = args.isEmpty() ? null : KurumiExpressions.integer(args.get(0));
                        outcome = "repair_nearby".equals(name) ? KurumiRepairBridge.repairNearby(radius)
                                : "repair_craters".equals(name) ? KurumiRepairBridge.repairCraters(radius)
                                : KurumiRepairBridge.repairStructures(radius);
                        if (outcome.success() && KurumiRepairBridge.busy()) {
                            awaitingRepair = true;
                            awaitingExternal = true;
                            externalStarted = System.currentTimeMillis();
                        } else if (outcome.success()) {
                            lastResultSuccess = KurumiRepairBridge.lastSucceeded();
                            observe("附近环境修复结果", KurumiRepairBridge.status());
                        }
                    } else if ("store_by_category".equals(name)) {
                        if (args.size() < 1 || args.size() > 2)
                            throw new IllegalArgumentException("store_by_category 需要物品ID和可选数量");
                        String itemId = KurumiExpressions.text(args.get(0));
                        Integer quantity = args.size() == 2 ? KurumiExpressions.integer(args.get(1)) : null;
                        outcome = KurumiCategoryStorageBridge.storeByCategory(itemId, quantity);
                        if (outcome.success() && KurumiCategoryStorageBridge.busy()) {
                            awaitingCategoryStorage = true;
                            awaitingExternal = true;
                            externalStarted = System.currentTimeMillis();
                        } else if (outcome.success()) {
                            lastResultSuccess = KurumiCategoryStorageBridge.lastSucceeded();
                            observe("分类存放结果", KurumiCategoryStorageBridge.status());
                        }
                    } else if ("sort_inventory".equals(name)) {
                        requireArgumentCount(name, args, 0);
                        outcome = KurumiCategoryStorageBridge.sortInventory();
                        if (outcome.success() && KurumiCategoryStorageBridge.busy()) {
                            awaitingCategoryStorage = true;
                            awaitingExternal = true;
                            externalStarted = System.currentTimeMillis();
                        } else if (outcome.success()) {
                            lastResultSuccess = KurumiCategoryStorageBridge.lastSucceeded();
                            observe("背包分类整理结果", KurumiCategoryStorageBridge.status());
                        }
                    } else if ("take_from_nearby_chests".equals(name)) {
                        if (args.size() == 2) {
                            var player = Minecraft.getInstance().player;
                            if (player == null) {
                                outcome = new BaritoneBridge.Result(false, "尚未进入游戏");
                            } else {
                                var center = player.blockPosition();
                                outcome = KurumiChestSearch.takeNearby(center.getX(), center.getY(), center.getZ(),
                                        KurumiExpressions.text(args.get(0)),
                                        KurumiExpressions.integer(args.get(1)));
                            }
                        } else if (args.size() == 5) {
                            outcome = KurumiChestSearch.takeNearby(
                                    KurumiExpressions.integer(args.get(0)),
                                    KurumiExpressions.integer(args.get(1)),
                                    KurumiExpressions.integer(args.get(2)),
                                    KurumiExpressions.text(args.get(3)),
                                    KurumiExpressions.integer(args.get(4)));
                        } else {
                            throw new IllegalArgumentException("take_from_nearby_chests 支持物品ID与数量，或坐标加物品ID与数量");
                        }
                        if (outcome.success()) awaitingChestSearch = true;
                    } else if ("search_chests".equals(name)) {
                        if (args.size()!=1) throw new IllegalArgumentException("search_chests 需要一个物品ID");
                        outcome=KurumiChestSearch.search(KurumiExpressions.text(args.get(0)));
                        if(outcome.success()) awaitingChestSearch=true;
                    } else if ("take_from_memory".equals(name)) {
                        if(args.size()!=3) throw new IllegalArgumentException("take_from_memory 需要记忆名称、物品ID、数量");
                        outcome=KurumiChestSearch.take(KurumiExpressions.text(args.get(0)),
                                KurumiExpressions.text(args.get(1)),KurumiExpressions.integer(args.get(2)));
                        if(outcome.success()) awaitingChestSearch=true;
                    } else if ("break_block".equals(name)) {
                        if (args.size()!=1 && args.size()!=3 && args.size()!=4)
                            throw new IllegalArgumentException("break_block 支持方块ID、坐标或ID加坐标");
                        String id = (args.size()==1 || args.size()==4)
                                ? KurumiExpressions.text(args.get(0)) : null;
                        if (id != null && !id.matches("[a-z0-9_.-]+:[a-z0-9_./-]{1,128}"))
                            throw new IllegalArgumentException("方块ID无效");
                        int offset = args.size()==4 ? 1 : 0;
                        Integer bx = args.size()==1 ? null : KurumiExpressions.integer(args.get(offset));
                        Integer by = args.size()==1 ? null : KurumiExpressions.integer(args.get(offset+1));
                        Integer bz = args.size()==1 ? null : KurumiExpressions.integer(args.get(offset+2));
                        outcome=KurumiBlockBreakingBridge.start(id,bx,by,bz);
                        if (outcome.success()) awaitingBlockBreak=true;
                    } else if ("place_block".equals(name)) {
                        if (args.size()!=1 && args.size()!=4)
                            throw new IllegalArgumentException("place_block 需要1或4个参数");
                        String id=KurumiExpressions.text(args.get(0));
                        if (!id.matches("[a-z0-9_.-]+:[a-z0-9_./-]{1,128}"))
                            throw new IllegalArgumentException("物品ID无效");
                        outcome=KurumiBlockPlacementBridge.place(id,
                                args.size()==4 ? KurumiExpressions.integer(args.get(1)) : null,
                                args.size()==4 ? KurumiExpressions.integer(args.get(2)) : null,
                                args.size()==4 ? KurumiExpressions.integer(args.get(3)) : null);
                    } else throw new IllegalArgumentException("函数不在动作白名单");
                    if ("put_item".equals(name) && outcome.success() && KurumiInteractionBridge.busy())
                        awaitingContainerTransfer = true;
                    KurumiWebMonitor.log(name + "(变量): " + outcome.message());
                    observe("动作 " + name, outcome.success() + "; " + outcome.message());
                    lastResultSuccess=outcome.success();
                    if (assign) {
                        if (outcome.success() && (awaitingAction || awaitingBlockBreak || awaitingChestSearch
                                || awaitingItemUse || awaitingContainerTransfer || awaitingBed || awaitingMenu || awaitingExternal)) {
                            pendingActionVariable = resultVariable;
                        } else {
                            // For move()/place_block()/interact()/put_item()/take_item() the bridge only confirms that
                            // a command was accepted, not the final server-side world state.
                            boolean complete = java.util.Set.of("equip_main_hand", "look", "look_at").contains(name)
                                    && outcome.success();
                            assignActionResult(resultVariable, outcome.success(), complete, outcome.message());
                        }
                    } else if (!outcome.success()) { cancel(); return; }
                    frame.index++;
                } catch (RuntimeException ex) {
                    failAndCancel("变量参数执行失败：" + ex.getMessage());
                }
            }
            case "SLEEP" -> {
                sleepUntil = System.currentTimeMillis() + stmt.step().quantity() * 1000L;
                frame.index++;
                KurumiWebMonitor.log("sleep(): 等待 " + stmt.step().quantity() + " 秒");
            }
            case "FARM", "FARM_RESULT" -> {
                if (++actions > MAX_ACTIONS) { cancel(); return; }
                var result = BaritoneBridge.farm(stmt.step().quantity());
                KurumiWebMonitor.log("已请求启动 farm，命令接受：" + result.success());
                lastResultSuccess = result.success();
                assignedResult = "FARM_RESULT".equals(stmt.op());
                frame.index++;
                if (!result.success() && !assignedResult) {
                    say("无法启动种田：" + result.message());
                    cancel();
                }
                // farm is an ongoing Baritone command; success means accepted, not harvested.
            }
            case "OBSERVE_TALK" -> {
                long now = System.currentTimeMillis();
                if (publicMessages >= 12) {
                    say("查询消息次数达到上限，任务已停止");
                    cancel();
                    return;
                }
                if (now - lastPublicMessageAt < 2000) return;
                String observation = KurumiToolbox.observe(stmt.step().target());
                String message = observation;
                if (message.length() > 120)
                    message = message.substring(0, 108) + "...(已截断)";
                if (message.isBlank() || message.startsWith("/")) {
                    cancel();
                    return;
                }
                KurumiSpeech.say(message);
                KurumiWebMonitor.log("talk(observe): " + observation);
                observe("工具查询 " + stmt.step().target(), observation);
                publicMessages++;
                lastPublicMessageAt = now;
                frame.index++;
            }
            case "TALK" -> {
                // Send ordinary player chat to the server, not a local notice or command.
                // Rate-limit scripted public messages to avoid flooding multiplayer chat.
                long now = System.currentTimeMillis();
                if (publicMessages >= 12) {
                    say("脚本 talk 次数超过上限，任务已停止");
                    cancel();
                    return;
                }
                if (now - lastPublicMessageAt < 2000) return;
                String message = stmt.step().target();
                if (message == null || message.isBlank() || message.length() > 120
                        || message.startsWith("/") || message.indexOf('\n') >= 0) {
                    cancel();
                    return;
                }
                mc.getConnection().sendChat(message);
                KurumiVoiceManager.speak(message);
                KurumiWebMonitor.log("talk: " + message);
                observe("talk", message);
                publicMessages++;
                lastPublicMessageAt = now;
                frame.index++;
            }
            case "ACTION", "ACTION_RESULT" -> {
                if (java.util.Set.of("STOP", "TPA_REQUEST", "TPA_ACCEPT", "TPA_REQUEST_TO",
                        "CRAFT_OPEN", "CHEST_OPEN", "SLEEP_IN_BED", "CHEST_PUT_ALL", "CHEST_TAKE_ALL", "TAKE_ALL_ITEMS", "DROP_ALL",
                        "DROP_ITEM_ALL", "DROP", "PICKUP", "PICKUP_ALL",
                        "CHEST_TAKE", "CHEST_PUT", "COLLECT_AND_STORE").contains(stmt.step().action())) {
                    if (++actions > MAX_ACTIONS) { cancel(); return; }
                    var step = stmt.step();
                    BaritoneBridge.Result result = switch (step.action()) {
                        case "STOP" -> BaritoneBridge.stop();
                        case "SLEEP_IN_BED" -> KurumiBedShortcut.start();
                        case "TPA_REQUEST" -> KurumiTpaBridge.request();
                        case "TPA_ACCEPT" -> KurumiTpaBridge.accept();
                        case "TPA_REQUEST_TO" -> KurumiTpaBridge.requestTo(step.target());
                        case "CRAFT_OPEN" -> KurumiCraftingBridge.open();
                        case "CHEST_OPEN" -> KurumiChestBridge.open();
                        case "CHEST_PUT_ALL" -> KurumiChestBridge.putAll();
                        case "CHEST_TAKE_ALL" -> KurumiChestBridge.takeAll();
                        case "TAKE_ALL_ITEMS" -> KurumiTakeAllBridge.start();
                        case "DROP_ALL" -> KurumiDropBridge.dropAll();
                        case "DROP_ITEM_ALL" -> KurumiDropBridge.dropItemAll(step.itemId());
                        case "DROP" -> KurumiDropBridge.drop(step.itemId(), step.quantity());
                        case "PICKUP" -> KurumiPickupBridge.pickup(step.itemId(), step.quantity());
                        case "PICKUP_ALL" -> KurumiPickupBridge.pickupAll(null);
                        case "CHEST_TAKE" -> KurumiChestBridge.takeItem(step.itemId(), step.quantity());
                        case "CHEST_PUT" -> KurumiChestBridge.put(step.itemId(), step.quantity());
                        case "COLLECT_AND_STORE" -> KurumiLongTaskBridge.collectAndStore(step.itemId(), step.quantity());
                        default -> new BaritoneBridge.Result(false, "不支持的指令");
                    };
                    lastResultSuccess = result.success();
                    assignedResult = "ACTION_RESULT".equals(stmt.op());
                    KurumiWebMonitor.log(step.action() + ": " + result.message());
                    frame.index++;
                    if (!result.success() && !assignedResult) { cancel(); return; }
                    if (result.success() && "SLEEP_IN_BED".equals(step.action())) awaitingBed = true;
                    if (result.success() && ("CRAFT_OPEN".equals(step.action())
                            || "CHEST_OPEN".equals(step.action()))) {
                        awaitingMenu = true;
                        awaitingChestMenu = "CHEST_OPEN".equals(step.action());
                        menuStarted = System.currentTimeMillis();
                    }
                    if (result.success() && (KurumiLongTaskBridge.busy() || KurumiAutoCraftBridge.busy()
                            || KurumiTakeAllBridge.busy()
                            || KurumiChestBridge.busy() || KurumiPickupBridge.busy())) {
                        awaitingExternal = true;
                        awaitingPickup = KurumiPickupBridge.busy();
                        externalStarted = System.currentTimeMillis();
                    }
                    return;
                }
                if ("PLACE_BLOCK".equals(stmt.step().action()) || "INTERACT".equals(stmt.step().action()) || "PUT_ITEM".equals(stmt.step().action()) || "TAKE_ITEM".equals(stmt.step().action())) {
                    if (++actions > MAX_ACTIONS) { cancel(); return; }
                    var step = stmt.step();
                    var result = "PLACE_BLOCK".equals(step.action())
                            ? KurumiBlockPlacementBridge.place(step.itemId(), step.x(), step.y(), step.z())
                            : "INTERACT".equals(step.action())
                            ? KurumiInteractionBridge.interact(step.itemId())
                            : "TAKE_ITEM".equals(step.action())
                            ? (step.quantity() == 0 ? KurumiInteractionBridge.takeItemAll(step.itemId()) : KurumiInteractionBridge.takeItem(step.itemId(), step.quantity()))
                            : KurumiInteractionBridge.putItem(step.itemId(), step.quantity(), step.target());
                    lastResultSuccess = result.success();
                    assignedResult = "ACTION_RESULT".equals(stmt.op());
                    KurumiWebMonitor.log(step.action() + ": " + result.message());
                    frame.index++;
                    if (!result.success() && !assignedResult) { cancel(); return; }
                    if (result.success() && "INTERACT".equals(step.action())
                            && (step.itemId().endsWith("_chest") || step.itemId().endsWith("_shulker_box")
                                    || step.itemId().equals("minecraft:chest")
                                    || step.itemId().equals("minecraft:trapped_chest")
                                    || step.itemId().equals("minecraft:crafting_table")
                                    || step.itemId().endsWith("_furnace")
                                    || step.itemId().equals("minecraft:smoker")
                                    || step.itemId().equals("minecraft:blast_furnace")
                                    || step.itemId().equals("minecraft:barrel")
                                    || step.itemId().equals("minecraft:hopper"))) {
                        awaitingMenu = true;
                        menuStarted = System.currentTimeMillis();
                    }
                    return;
                }
                if ("MOVE".equals(stmt.step().action())) {
                    if (++actions > MAX_ACTIONS) { cancel(); return; }
                    var step = stmt.step();
                    var result = BaritoneBridge.moveRelative(step.target(), step.quantity());
                    lastResultSuccess = result.success();
                    assignedResult = "ACTION_RESULT".equals(stmt.op());
                    KurumiWebMonitor.log("MOVE: " + result.message());
                    frame.index++;
                    if (!result.success() && !assignedResult) cancel();
                    return;
                }
                if ("GOTO_NAMED".equals(stmt.step().action())) {
                    if (++actions > MAX_ACTIONS) { cancel(); return; }
                    var result = KurumiLocationMemory.gotoNamed(stmt.step().target());
                    lastResultSuccess = result.success();
                    assignedResult = "ACTION_RESULT".equals(stmt.op());
                    KurumiWebMonitor.log("goto(地点)：" + result.message());
                    frame.index++;
                    if (!result.success() && !assignedResult) cancel();
                    return;
                }
                if ("CHAIN_ON".equals(stmt.step().action()) || "CHAIN_OFF".equals(stmt.step().action())) {
                    if (++actions > MAX_ACTIONS) { cancel(); return; }
                    var result = KurumiChainBridge.setEnabled("CHAIN_ON".equals(stmt.step().action()));
                    lastResultSuccess = result.success();
                    assignedResult = "ACTION_RESULT".equals(stmt.op());
                    KurumiWebMonitor.log(stmt.step().action() + ": " + result.message());
                    frame.index++;
                    if (!result.success() && !assignedResult) cancel();
                    return;
                }
                if ("COME".equals(stmt.step().action()) || "FOLLOW".equals(stmt.step().action())) {
                    if (++actions > MAX_ACTIONS) { cancel(); return; }
                    boolean oneShotCome = "COME".equals(stmt.step().action());
                    var result = BaritoneBridge.followPlayer(stmt.step().target());
                    lastResultSuccess = result.success();
                    assignedResult = "ACTION_RESULT".equals(stmt.op());
                    KurumiWebMonitor.log(stmt.step().action() + " 命令：" + result.message());
                    frame.index++;
                    if (!result.success() && !assignedResult) { cancel(); return; }
                    if (result.success() && oneShotCome) {
                        comeTarget = KurumiPlayerResolver.resolve(stmt.step().target(),
                                KurumiPlayerDirectory.onlineNames()).name();
                        comeStarted = System.currentTimeMillis();
                        comeFollowing = true;
                        awaitingCome = true;
                        KurumiWebMonitor.log("come(): follow " + comeTarget + "，靠近3格后自动停止");
                    }
                    return;
                }
                if (++actions > MAX_ACTIONS) {
                    say("脚本动作数量达到安全上限");
                    cancel();
                    return;
                }
                var plan = new KurumiTaskPlanner.Plan(List.of(stmt.step()), 1, 1, 1, List.of());
                var result = KurumiPlanExecutor.start(plan);
                if (!result.success()) {
                    say("脚本动作启动失败：" + result.message());
                    cancel();
                    return;
                }
                KurumiWebMonitor.log("启动动作：" + stmt.step().action());
                frame.index++;
                assignedResult = "ACTION_RESULT".equals(stmt.op());
                awaitingAction = true;
            }
            case "IF", "WHILE" -> {
                pendingStatement = stmt;
                pendingCondition = stmt.condition();
                if ("result".equals(pendingCondition.source())) {
                    completeCondition(matches(lastResultSuccess ? 1 : 0, pendingCondition));
                } else if ("distance".equals(pendingCondition.source())) {
                    try {
                        String observation = KurumiToolbox.observe(
                                "get_distance:" + pendingCondition.itemId());
                        var data = com.google.gson.JsonParser.parseString(observation).getAsJsonObject();
                        if (!data.has("found") || !data.get("found").getAsBoolean()
                                || !data.has("distance")) {
                            KurumiWebMonitor.log("距离条件检查失败或目标不在搜索范围：" + observation);
                            say("未找到目标，无法判断距离条件，脚本已停止");
                            cancel();
                            return;
                        }
                        double distance = data.get("distance").getAsDouble();
                        boolean satisfied = switch (pendingCondition.operator()) {
                            case "LT" -> distance < pendingCondition.count();
                            case "LE" -> distance <= pendingCondition.count();
                            case "EQ" -> distance == pendingCondition.count();
                            case "GE" -> distance >= pendingCondition.count();
                            case "GT" -> distance > pendingCondition.count();
                            case "NE" -> distance != pendingCondition.count();
                            default -> false;
                        };
                        KurumiWebMonitor.log("距离检查：" + pendingCondition.itemId()
                                + " = " + distance + " 格");
                        completeCondition(satisfied);
                    } catch (RuntimeException ex) {
                        KurumiWebMonitor.log("距离检查出错：" + ex.getMessage());
                        cancel();
                    }
                } else if ("inventory".equals(pendingCondition.source())) {
                    completeCondition(matches(KurumiTaskChecks.inventoryCount(pendingCondition.itemId()),
                            pendingCondition));
                } else {
                    String result = KurumiChestInspector.check(pendingCondition.itemId());
                    if (result.contains("error")) {
                        say("箱子条件检查无法启动：" + result);
                        cancel();
                    } else awaitingChest = true;
                }
            }
            case "RETURN" -> {
                try {
                    Frame function = enclosingFunction();
                    if (function != null) {
                        String expression = stmt.step().itemId();
                        var value = expression.isEmpty() ? com.google.gson.JsonNull.INSTANCE
                                : KurumiExpressions.evaluate(expression, variables);
                        finishFunction(function, value);
                    } else {
                        finishRun(true, "脚本主动 RETURN");
                        running = false;
                        frames.clear();
                        KurumiWebMonitor.state("当前脚本 RETURN，等待 AI 决策");
                    }
                } catch (RuntimeException ex) {
                    KurumiWebMonitor.log("函数返回失败：" + ex.getMessage());
                    cancel();
                }
            }
            case "RAISE" -> {
                String detail;
                try {
                    detail = KurumiExpressions.text(KurumiExpressions.evaluate(stmt.step().itemId(), variables));
                } catch (RuntimeException ex) {
                    detail = "异常原因求值失败：" + ex.getMessage();
                }
                detail = detail.replace('\n', ' ').replace('\r', ' ');
                if (detail.length() > 240) detail = detail.substring(0, 240);
                String reason = "脚本第 " + stmt.step().target() + " 行主动抛出异常：" + detail;
                KurumiWebMonitor.log(reason);
                finishRun(false, reason);
                running = false;
                frames.clear();
                functions.clear();
                KurumiWebMonitor.state("脚本异常，等待 AI 根据失败原因重新规划");
            }
            case "BREAK" -> {
                Frame target = null;
                for (Frame f : frames) {
                    if (f.loop != null) { target = f; break; }
                }
                if (target == null) {
                    say("BREAK 只能在循环内使用");
                    cancel();
                    return;
                }
                while (!frames.isEmpty()) {
                    Frame popped = frames.pop();
                    if (popped == target) break;
                }
                if (!frames.isEmpty()) frames.peek().index++;
            }
            case "CONTINUE" -> {
                Frame target = null;
                for (Frame f : frames) {
                    if (f.loop != null) { target = f; break; }
                }
                if (target == null) { cancel(); return; }
                while (!frames.isEmpty() && frames.peek() != target) frames.pop();
                if (target.forVariable != null) {
                    target.index = target.statements.size();
                } else {
                    frames.pop(); // The parent WHILE condition is re-evaluated next tick.
                }
            }
            default -> cancel();
        }
    }
    private KurumiPseudoExecutor() {}
}
