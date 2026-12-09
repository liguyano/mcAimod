package com.liguyano.mcaimod.client;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/** Validates a bounded, freely ordered sequence of supported game actions. */
public final class KurumiTaskPlanner {
    /** Maximum block depth for both source and structured-script validation (root is depth 0). */
    static final int MAX_SCRIPT_NESTING = 16;
    public record Step(String action, String itemId, int quantity, Integer x, Integer y, Integer z, String target) {}
    public record BreakCondition(String source, String itemId, int count) {}
    public record Plan(List<Step> steps, int quantity, int takeQuantity, int loopCount,
                       List<BreakCondition> breakConditions) {}
    /** A restricted pseudocode AST; it is data, never evaluated as Java/Python code. */
    public record Condition(String source, String itemId, String operator, int count) {}
    public record Statement(String op, Step step, Condition condition, List<Statement> body,
                            List<Statement> otherwise) {}
    public record Program(List<Statement> statements) {}
    /** The one assignment allowlist for commands with structured action results. */
    public static boolean assignableAction(String method) {
        return java.util.Set.of("goto", "move", "look", "look_at", "interact", "use_item",
                "hold_use_item", "equip_main_hand", "equip_armor", "put_item", "take_item",
                "place_block", "break_block", "search_chests", "take_from_memory", "take_from_nearby_chests", "craft",
                "stop", "sleep_in_bed", "tpa_request", "tpa_accept", "tpa_request_to",
                "craft_open", "chest_open", "chest_put_all", "chest_take_all",
                "take_all_items", "drop_all", "drop_item_all", "drop", "pickup",
                "pickup_all", "pickup_item_all", "chest_take", "chest_put",
                "chest_put_item_all", "store_by_category", "sort_inventory", "repair_nearby", "repair_craters", "repair_structures", "collect_and_store", "farm", "chain_on", "chain_off",
                "fish", "stop_fishing", "come", "follow", "mine", "attack", "attack_mob",
                "attack_player", "chest_target", "close_container", "auto_swim_on", "auto_swim_off", "auto_swim_status", "scan_villagers", "villager_trade", "trade_for", "sell_all").contains(method);
    }
    private static final List<String> SUPPORTED = List.of(
            "EQUIP_MAIN_HAND", "EQUIP_ARMOR", "GOTO", "CHEST_TAKE", "CHEST_PUT",
            "CHEST_PUT_ITEM_ALL", "PICKUP_ITEM_ALL", "MINE",
            "ATTACK_MOB", "ATTACK_PLAYER");

    public static Optional<Plan> parse(JsonObject object) {
        try {
            if (!object.has("steps") || !object.get("steps").isJsonArray()) return Optional.empty();
            JsonArray raw = object.getAsJsonArray("steps");
            if (raw.size() < 1 || raw.size() > 8) return Optional.empty();
            int defaultQuantity = object.has("quantity") ? object.get("quantity").getAsInt() : 1;
            int takeQuantity = object.has("take_quantity") ? object.get("take_quantity").getAsInt() : defaultQuantity;
            if (defaultQuantity < 1 || defaultQuantity > 64 || takeQuantity < 1 || takeQuantity > 64)
                return Optional.empty();
            int loopCount = object.has("loop_count") ? object.get("loop_count").getAsInt() : 1;
            if (loopCount < 1 || loopCount > 20) return Optional.empty();
            List<BreakCondition> conditions = new ArrayList<>();
            if (object.has("break_conditions")) {
                if (!object.get("break_conditions").isJsonArray()) return Optional.empty();
                JsonArray checks = object.getAsJsonArray("break_conditions");
                if (checks.size() > 4) return Optional.empty();
                for (JsonElement element : checks) {
                    if (!element.isJsonObject()) return Optional.empty();
                    JsonObject check = element.getAsJsonObject();
                    String source = check.get("source").getAsString();
                    String id = check.get("item_id").getAsString();
                    int count = check.get("count").getAsInt();
                    if (!List.of("inventory", "chest", "result").contains(source)
                            || (!"result".equals(source) && !id.matches("[a-z0-9_.-]+:[a-z0-9_./-]{1,128}"))
                            || count < 1 || count > 2304) return Optional.empty();
                    conditions.add(new BreakCondition(source, id, count));
                }
            }
            List<Step> steps = new ArrayList<>();
            for (JsonElement element : raw) {
                if (!element.isJsonObject()) return Optional.empty();
                JsonObject step = element.getAsJsonObject();
                String action = step.get("action").getAsString();
                if (!SUPPORTED.contains(action)) return Optional.empty();
                String item = step.has("item_id") ? step.get("item_id").getAsString() : "";
                int qty = step.has("quantity") ? step.get("quantity").getAsInt()
                        : action.equals("CHEST_TAKE") ? takeQuantity : defaultQuantity;
                if (qty < 1 || qty > 64) return Optional.empty();
                Integer x = null, y = null, z = null;
                String target = step.has("target") ? step.get("target").getAsString() : "";
                if (action.equals("ATTACK_PLAYER")) {
                    if (!target.matches("[A-Za-z0-9_]{3,16}") || "SekaiSaionji".equals(target)) return Optional.empty();
                } else if (action.equals("ATTACK_MOB")) {
                    if (!step.has("entity_id")) return Optional.empty();
                    target = step.get("entity_id").getAsString();
                    if (!target.matches("[a-z0-9_.-]+:[a-z0-9_./-]{1,128}")) return Optional.empty();
                }
                if (action.equals("GOTO")) {
                    x = step.get("x").getAsInt();
                    y = step.get("y").getAsInt();
                    z = step.get("z").getAsInt();
                    if (y < -64 || y > 320 || Math.abs((long)x) > 30000000
                            || Math.abs((long)z) > 30000000) return Optional.empty();
                } else if (!action.startsWith("ATTACK_")) {
                    if (!item.matches("[a-z0-9_.-]+:[a-z0-9_./-]{1,128}")) return Optional.empty();
                    if (action.equals("MINE") && !List.of("minecraft:oak_log", "minecraft:spruce_log",
                            "minecraft:birch_log", "minecraft:jungle_log", "minecraft:acacia_log",
                            "minecraft:dark_oak_log", "minecraft:mangrove_log", "minecraft:cherry_log",
                            "minecraft:pale_oak_log", "minecraft:crimson_stem", "minecraft:warped_stem")
                            .contains(item)) return Optional.empty();
                }
                steps.add(new Step(action, item, qty, x, y, z, target));
            }
            return Optional.of(new Plan(List.copyOf(steps), defaultQuantity, takeQuantity, loopCount, List.copyOf(conditions)));
        } catch (RuntimeException e) { return Optional.empty(); }
    }

    public static Optional<Program> parseProgram(JsonObject object) {
        try {
            if (!object.has("program") || !object.get("program").isJsonArray()) return Optional.empty();
            int[] budget = {0};
            List<Statement> statements = parseStatements(object.getAsJsonArray("program"), 0, budget);
            return statements.isEmpty() ? Optional.empty() : Optional.of(new Program(statements));
        } catch (RuntimeException ex) { return Optional.empty(); }
    }

    private static List<Statement> parseStatements(JsonArray array, int depth, int[] budget) {
        if (depth > MAX_SCRIPT_NESTING || array.size() > 200) throw new IllegalArgumentException("nesting");
        List<Statement> statements = new ArrayList<>();
        for (JsonElement el : array) {
            if (++budget[0] > 200 || !el.isJsonObject()) throw new IllegalArgumentException("budget");
            JsonObject node = el.getAsJsonObject();
            String op = node.get("op").getAsString();
            if ("DEF".equals(op)) {
                String name = node.get("name").getAsString();
                String params = node.get("params").getAsString();
                if (!name.matches("[a-z][a-z0-9_]{0,23}") || params.length() > 200)
                    throw new IllegalArgumentException("invalid function definition");
                List<Statement> body = parseStatements(node.getAsJsonArray("body"), depth + 1, budget);
                if (body.isEmpty()) throw new IllegalArgumentException("empty function");
                statements.add(new Statement(op, new Step(op, params, 1, null, null, null, name),
                        null, body, List.of()));
            } else if ("CALL_FUNCTION".equals(op)) {
                String name = node.get("name").getAsString();
                String method = node.get("method").getAsString();
                String args = node.get("expression").getAsString();
                if (!name.matches("|[a-z][a-z0-9_]{0,23}")
                        || !method.matches("[a-z][a-z0-9_]{0,23}") || args.length() > 500)
                    throw new IllegalArgumentException("invalid function call");
                statements.add(new Statement(op, new Step(method, args, 1, null, null, null, name),
                        null, List.of(), List.of()));
            } else if ("FOR".equals(op) || "FOR_EXPR".equals(op)) {
                String name = node.get("name").getAsString();
                int start = node.get("start").getAsInt();
                int end = node.get("end").getAsInt();
                int step = node.get("step").getAsInt();
                if (!name.matches("[a-z][a-z0-9_]{0,23}") || step == 0
                        || Math.abs((long) start) > 100_000 || Math.abs((long) end) > 100_000
                        || Math.abs((long) step) > 100_000)
                    throw new IllegalArgumentException("invalid range");
                long count = step > 0 ? Math.max(0, ((long) end - start + step - 1) / step)
                        : Math.max(0, ((long) start - end - step - 1) / -(long) step);
                if ("FOR".equals(op) && count > 100) throw new IllegalArgumentException("range budget exceeded");
                List<Statement> body = parseStatements(node.getAsJsonArray("body"), depth + 1, budget);
                statements.add(new Statement(op, new Step(op, "FOR_EXPR".equals(op)
                        ? node.get("expression").getAsString() : start + "," + end + "," + step,
                        1, null, null, null, name), null, body, List.of()));
            } else if ("FOR_EACH".equals(op)) {
                String name = node.get("name").getAsString();
                String expression = node.get("expression").getAsString();
                if (!name.matches("[a-z][a-z0-9_]{0,23}")
                        || !expression.matches("[a-z][a-z0-9_]{0,23}(?:\\.[a-z][a-z0-9_]{0,23})*")
                        || expression.length() > 500)
                    throw new IllegalArgumentException("invalid iterable");
                List<Statement> body = parseStatements(node.getAsJsonArray("body"), depth + 1, budget);
                statements.add(new Statement(op, new Step(op, expression, 1,
                        null, null, null, name), null, body, List.of()));
            } else if ("IF".equals(op) || "WHILE".equals(op)) {
                Condition condition = parseCondition(node.getAsJsonObject("condition"));
                List<Statement> body = parseStatements(node.getAsJsonArray("body"), depth + 1, budget);
                List<Statement> otherwise = "IF".equals(op) && node.has("else")
                        ? parseStatements(node.getAsJsonArray("else"), depth + 1, budget) : List.of();
                statements.add(new Statement(op, null, condition, body, otherwise));
            } else if ("CHAIN".equals(op)) {
                String action = node.get("enabled").getAsBoolean() ? "CHAIN_ON" : "CHAIN_OFF";
                statements.add(new Statement("ACTION", new Step(action, "", 1, null, null, null, ""), null, List.of(), List.of()));
            } else if ("FARM".equals(op) || "FARM_RESULT".equals(op)) {
                int radius = node.get("radius").getAsInt();
                if (radius < 4 || radius > 32) throw new IllegalArgumentException("farm radius");
                statements.add(new Statement(op, new Step("FARM", "", radius, null, null, null, ""),
                        null, List.of(), List.of()));
            } else if ("EXPR_ASSIGN".equals(op)) {
                String name = node.get("name").getAsString();
                String expression = node.get("expression").getAsString();
                if (!name.matches("[a-z][a-z0-9_]{0,23}") || expression.length() > 500)
                    throw new IllegalArgumentException("invalid variable assignment");
                statements.add(new Statement(op, new Step(op, expression, 1,
                        null, null, null, name), null, List.of(), List.of()));
            } else if ("EXPR_IF".equals(op) || "EXPR_WHILE".equals(op)) {
                String expression = node.get("expression").getAsString();
                if (expression.length() > 500) throw new IllegalArgumentException("condition too long");
                List<Statement> body = parseStatements(node.getAsJsonArray("body"), depth + 1, budget);
                List<Statement> other = "EXPR_IF".equals(op) && node.has("else")
                        ? parseStatements(node.getAsJsonArray("else"), depth + 1, budget) : List.of();
                statements.add(new Statement(op, new Step(op, expression, 1,
                        null, null, null, ""), null, body, other));
            } else if ("EXPR_ACTION_ASSIGN".equals(op)) {
                String name = node.get("name").getAsString();
                String method = node.get("method").getAsString();
                String args = node.get("expression").getAsString();
                if (!name.matches("[a-z][a-z0-9_]{0,23}")
                        || !assignableAction(method)
                        || args.length() > 500)
                    throw new IllegalArgumentException("invalid assigned action");
                statements.add(new Statement(op, new Step(method, args, 1,
                        null, null, null, name), null, List.of(), List.of()));
            } else if ("EXPR_EVAL".equals(op)) {
                String expression = node.get("expression").getAsString();
                if (expression.length() > 500) throw new IllegalArgumentException("invalid query expression");
                statements.add(new Statement(op, new Step(op, expression, 1,
                        null, null, null, ""), null, List.of(), List.of()));
            } else if ("EXPR_CALL".equals(op)) {
                String method = node.get("method").getAsString();
                String args = node.get("expression").getAsString();
                if (!java.util.Set.of("goto", "talk", "observe", "fish", "stop_fishing", "sleep", "move", "look", "look_at", "interact", "use_item", "hold_use_item",
                        "equip_main_hand", "place_block", "break_block", "repair_nearby", "repair_craters", "repair_structures", "store_by_category", "sort_inventory", "take_from_nearby_chests", "search_chests", "take_from_memory", "chest_target", "close_container", "put_item", "take_item", "auto_swim_on", "auto_swim_off", "auto_swim_status", "scan_villagers", "villager_trade", "trade_for", "sell_all").contains(method) || args.length() > 500)
                    throw new IllegalArgumentException("invalid dynamic call");
                statements.add(new Statement(op, new Step(method, args, 1,
                        null, null, null, ""), null, List.of(), List.of()));
            } else if ("SLEEP".equals(op)) {
                int seconds = node.get("seconds").getAsInt();
                if (seconds < 1 || seconds > 120) throw new IllegalArgumentException("sleep seconds");
                statements.add(new Statement(op, new Step("SLEEP", "", seconds, null, null, null, ""),
                        null, List.of(), List.of()));
            } else if ("OBSERVE_TALK".equals(op)) {
                String tool = node.get("tool").getAsString();
                if (tool.length() > 180 || !(java.util.Set.of("get_position", "get_player_status", "get_environment",
                        "scan_nearby_entities", "scan_nearby_blocks", "scan_dropped_items",
                        "get_inventory", "inspect_container").contains(tool)
                        || tool.matches("(get_distance:(block|entity|item):[a-z0-9_.-]+:[a-z0-9_./-]{1,128}|get_distance:player:[A-Za-z0-9_]{1,16})")
                        || tool.matches("(find_nearest_block|check_inventory_item|check_inventory_count|get_crafting_recipe|check_nearby_chest|get_nearby_chest_result):[a-z0-9_.-]+:[a-z0-9_./-]{1,128}")
                        || tool.matches("inspect_slot:(?:0|[1-9][0-9]{0,2})")
                        || tool.matches("check_position:-?\\d{1,8}:-?\\d{1,4}:-?\\d{1,8}:\\d{1,2}")))
                    throw new IllegalArgumentException("invalid observation");
                statements.add(new Statement(op, new Step("OBSERVE_TALK", "", 1, null, null, null, tool),
                        null, List.of(), List.of()));
            } else if ("TALK".equals(op)) {
                String message = node.get("message").getAsString();
                if (message.isBlank() || message.length() > 120
                        || message.indexOf('\n') >= 0 || message.indexOf('\r') >= 0
                        || message.startsWith("/")) throw new IllegalArgumentException("invalid talk");
                statements.add(new Statement(op, new Step("TALK", "", 1, null, null, null, message),
                        null, List.of(), List.of()));
            } else if ("RETURN".equals(op)) {
                String expression = node.has("expression") ? node.get("expression").getAsString() : "";
                if (expression.length() > 500) throw new IllegalArgumentException("return too long");
                statements.add(new Statement(op, new Step(op, expression, 1, null, null, null, ""),
                        null, List.of(), List.of()));
            } else if ("RAISE".equals(op)) {
                String expression = node.get("expression").getAsString();
                if (!KurumiScriptParser.safeRaiseExpression(expression))
                    throw new IllegalArgumentException("invalid raise expression");
                int sourceLine = node.get("line").getAsInt();
                if (sourceLine < 1 || sourceLine > 8192) throw new IllegalArgumentException("invalid source line");
                statements.add(new Statement(op, new Step(op, expression, 1, null, null, null,
                        Integer.toString(sourceLine)), null, List.of(), List.of()));
            } else if ("BREAK".equals(op)) {
                statements.add(new Statement(op, null, null, List.of(), List.of()));
            } else if ("CONTINUE".equals(op)) {
                statements.add(new Statement(op, null, null, List.of(), List.of()));
            } else if ("ACTION".equals(op) || "ACTION_RESULT".equals(op)) {
                JsonObject stepNode = node.getAsJsonObject("step");
                String special = stepNode.get("action").getAsString();
                if ("PLACE_BLOCK".equals(special)) {
                    String id = stepNode.get("item_id").getAsString();
                    if (!id.matches("[a-z0-9_.-]+:[a-z0-9_./-]{1,128}"))
                        throw new IllegalArgumentException("invalid block item");
                    boolean hasCoords = stepNode.has("x") || stepNode.has("y") || stepNode.has("z");
                    Integer x = null, y = null, z = null;
                    if (hasCoords) {
                        if (!stepNode.has("x") || !stepNode.has("y") || !stepNode.has("z"))
                            throw new IllegalArgumentException("partial coordinates");
                        x = stepNode.get("x").getAsInt();
                        y = stepNode.get("y").getAsInt();
                        z = stepNode.get("z").getAsInt();
                        if (y < -64 || y > 320 || Math.abs((long)x) > 30000000 || Math.abs((long)z) > 30000000)
                            throw new IllegalArgumentException("invalid coordinates");
                    }
                    statements.add(new Statement(op,
                            new Step("PLACE_BLOCK", id, 1, x, y, z, ""), null, List.of(), List.of()));
                    if (node.has("line")) KurumiWebMonitor.registerLine(
                            statements.get(statements.size() - 1), node.get("line").getAsInt());
                    continue;
                }
                if ("MOVE".equals(special)) {
                    String direction = stepNode.get("target").getAsString();
                    int distance = stepNode.get("quantity").getAsInt();
                    if (!java.util.Set.of("forward", "back", "left", "right").contains(direction)
                            || distance < 1 || distance > 16)
                        throw new IllegalArgumentException("invalid relative movement");
                    statements.add(new Statement(op,
                            new Step("MOVE", "", distance, null, null, null, direction),
                            null, List.of(), List.of()));
                    if (node.has("line")) KurumiWebMonitor.registerLine(
                            statements.get(statements.size() - 1), node.get("line").getAsInt());
                    continue;
                }
                // Script-only actions use their own validated parameters; the legacy
                // EXECUTE_PLAN validator intentionally does not accept these actions.
                if (java.util.Set.of("COLLECT_AND_STORE", "STOP", "SLEEP_IN_BED", "TPA_REQUEST", "TPA_ACCEPT",
                        "TPA_REQUEST_TO", "CRAFT_OPEN", "CHEST_OPEN", "CHEST_PUT_ALL",
                        "CHEST_TAKE_ALL", "TAKE_ALL_ITEMS", "DROP_ALL", "DROP_ITEM_ALL", "DROP",
                        "PICKUP", "PICKUP_ALL").contains(special)) {
                    String item = stepNode.has("item_id") ? stepNode.get("item_id").getAsString() : "";
                    String target = stepNode.has("target") ? stepNode.get("target").getAsString() : "";
                    int quantity = stepNode.has("quantity") ? stepNode.get("quantity").getAsInt() : 1;
                    boolean needsItem = java.util.Set.of("COLLECT_AND_STORE", "DROP_ITEM_ALL",
                            "DROP", "PICKUP").contains(special);
                    if (needsItem && !item.matches("[a-z0-9_.-]+:[a-z0-9_./-]{1,128}"))
                        throw new IllegalArgumentException("invalid item id");
                    if (java.util.Set.of("COLLECT_AND_STORE", "DROP", "PICKUP").contains(special)
                            && (quantity < 1 || quantity > 64))
                        throw new IllegalArgumentException("invalid quantity");
                    if ("TPA_REQUEST_TO".equals(special)
                            && !target.matches("[A-Za-z0-9_]{3,16}"))
                        throw new IllegalArgumentException("invalid player");
                    statements.add(new Statement(op,
                            new Step(special, item, quantity, null, null, null, target),
                            null, List.of(), List.of()));
                    if (node.has("line"))
                        KurumiWebMonitor.registerLine(statements.get(statements.size() - 1),
                                node.get("line").getAsInt());
                    continue;
                }
                if ("INTERACT".equals(special) || "PUT_ITEM".equals(special) || "TAKE_ITEM".equals(special)) {
                    String item = stepNode.get("item_id").getAsString();
                    int quantity = stepNode.has("quantity") ? stepNode.get("quantity").getAsInt() : 1;
                    String slot = stepNode.has("target") ? stepNode.get("target").getAsString() : "auto";
                    if (!item.matches("[a-z0-9_.-]+:[a-z0-9_./-]{1,128}")
                            || quantity > 64 || (quantity < 1 && !("TAKE_ITEM".equals(special) && quantity == 0))
                            || "PUT_ITEM".equals(special)
                            && !java.util.Set.of("input", "fuel", "auto", "grid_1", "grid_2", "grid_3",
                                    "grid_4", "grid_5", "grid_6", "grid_7", "grid_8", "grid_9").contains(slot))
                        throw new IllegalArgumentException("invalid interaction");
                    statements.add(new Statement(op, new Step(special, item, quantity,
                            null, null, null, slot), null, List.of(), List.of()));
                    if (node.has("line"))
                        KurumiWebMonitor.registerLine(statements.get(statements.size() - 1),
                                node.get("line").getAsInt());
                    continue;
                }
                if ("GOTO_NAMED".equals(special)) {
                    String name = stepNode.get("target").getAsString().strip();
                    if (name.isEmpty() || name.length() > 24)
                        throw new IllegalArgumentException("invalid location name");
                    statements.add(new Statement(op, new Step(special, "", 1, null, null, null, name),
                            null, List.of(), List.of()));
                    if (node.has("line"))
                        KurumiWebMonitor.registerLine(statements.get(statements.size() - 1),
                                node.get("line").getAsInt());
                    continue;
                }
                if ("COME".equals(special) || "FOLLOW".equals(special)) {
                    String target = stepNode.get("target").getAsString();
                    if (!target.matches("[A-Za-z0-9_]{3,16}")) throw new IllegalArgumentException("invalid player");
                    statements.add(new Statement(op, new Step(special, "", 1, null, null, null, target), null, List.of(), List.of()));
                    if (node.has("line")) KurumiWebMonitor.registerLine(statements.get(statements.size() - 1), node.get("line").getAsInt());
                    continue;
                }
                // Script mine() supports any valid block ID. The older structured Plan
                // validator restricts MINE to logs, but that restriction is not
                // appropriate for scripts requesting sand, stone, ores, etc.
                if ("MINE".equals(special)) {
                    String item = stepNode.get("item_id").getAsString();
                    if (!item.matches("[a-z0-9_.-]+:[a-z0-9_./-]{1,128}"))
                        throw new IllegalArgumentException("invalid mine block id");
                    statements.add(new Statement(op,
                            new Step("MINE", item, 1, null, null, null, ""),
                            null, List.of(), List.of()));
                    if (node.has("line"))
                        KurumiWebMonitor.registerLine(statements.get(statements.size() - 1),
                                node.get("line").getAsInt());
                    continue;
                }
                JsonObject single = new JsonObject();
                JsonArray steps = new JsonArray();
                steps.add(node.getAsJsonObject("step"));
                single.add("steps", steps);
                Plan parsed = parse(single).orElseThrow();
                statements.add(new Statement(op, parsed.steps().get(0), null, List.of(), List.of()));
            } else throw new IllegalArgumentException("unsupported op");
            if (node.has("line")) KurumiWebMonitor.registerLine(statements.get(statements.size() - 1), node.get("line").getAsInt());
        }
        return List.copyOf(statements);
    }

    private static Condition parseCondition(JsonObject node) {
        String source = node.get("source").getAsString();
        String id = "result".equals(source) ? "" : node.get("item_id").getAsString();
        String operator = node.get("operator").getAsString();
        int count = "result".equals(source) ? 1 : node.get("count").getAsInt();
        if (!List.of("inventory", "chest", "result", "distance").contains(source)
                || !List.of("LT", "LE", "EQ", "GE", "GT", "NE").contains(operator)
                || (!"result".equals(source) && !"distance".equals(source)
                    && !id.matches("[a-z0-9_.-]+:[a-z0-9_./-]{1,128}"))
                || ("distance".equals(source) && !id.matches("(block|entity|item):[a-z0-9_.-]+:[a-z0-9_./-]{1,128}|player:[A-Za-z0-9_]{1,16}"))
                || count < 0 || count > 2304) throw new IllegalArgumentException("condition");
        return new Condition(source, id, operator, count);
    }

    public static BaritoneBridge.Result execute(Plan plan) {
        return KurumiPlanExecutor.start(plan);
    }

    private KurumiTaskPlanner() {}
}
