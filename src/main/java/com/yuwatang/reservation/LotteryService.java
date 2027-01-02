package com.yuwatang.reservation;

import java.security.SecureRandom;
import java.time.LocalDate;
import java.util.*;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import static com.yuwatang.reservation.Data.*;

/**
 * Event check-in and prize draw. Winners are always decided here, never in a browser.
 * Weights, rules, pools and reserved people are returned only to accounts holding lottery:rules.
 */
@Service
class LotteryService {
    static final String READ = "lottery:read", WRITE = "lottery:write", RULES = "lottery:rules";
    static final int MAX_PEOPLE = 3000, MAX_AVATAR_CHARS = 200_000;
    static final Set<String> MATCHES = Set.of("TAG", "DEPT", "LABEL", "HIRED_AFTER");
    static final Set<String> EFFECTS = Set.of("ONLY_PRIZES", "EXCLUDE_PRIZES", "WEIGHT");
    final Data d;
    final SecureRandom random = new SecureRandom();
    LotteryService(Data d) { this.d = d; }

    static void allowed(Admin actor, String... permissions) {
        AdminService.hq(actor);
        actor.require(READ);
        for (String permission : permissions) actor.require(permission);
    }
    static boolean seesRules(Admin actor) { return actor.permissions().contains(RULES); }

    // ---------- Events ----------
    static Map<String,Object> defaultConfig() {
        var config = new LinkedHashMap<String,Object>();
        config.put("subtitle", ""); config.put("notice", ""); config.put("promotion", "");
        config.put("signInOpen", false); config.put("requireSignIn", true);
        config.put("oneWinEach", true); config.put("showWinners", true);
        return config;
    }
    Map<String,Object> event(String id, boolean lock) {
        return d.one("SELECT * FROM lottery_event WHERE id=?" + (lock ? " FOR UPDATE" : ""), id);
    }
    Map<String,Object> eventByScene(String scene) { return eventByScene(scene, false); }
    /** Writers lock with their first statement so later reads cannot come from an older snapshot. */
    private Map<String,Object> eventByScene(String scene, boolean lock) {
        var rows = d.rows("SELECT * FROM lottery_event WHERE scene=? AND enabled=TRUE" + (lock ? " FOR UPDATE" : ""), scene);
        if (rows.isEmpty()) throw error(404, "活动不存在或已结束，请重新扫描现场二维码。");
        return rows.get(0);
    }
    Map<String,Object> config(Map<String,Object> event) {
        var config = defaultConfig();
        config.putAll(d.object(event.get("configJson")));
        return config;
    }
    List<Map<String,Object>> events(Admin actor) {
        allowed(actor);
        return d.rows("SELECT id,scene,title,enabled,created_at FROM lottery_event ORDER BY created_at DESC");
    }
    @Transactional public Map<String,Object> create(Admin actor, Map<String,Object> input) {
        allowed(actor, WRITE);
        String id = id(), title = text(input, "title", 1, 80);
        byte[] bytes = new byte[8]; random.nextBytes(bytes);
        // The scene is carried by the printed code and is the only way to reach the event.
        String scene = "e" + HexFormat.of().formatHex(bytes), now = now();
        d.update("INSERT INTO lottery_event VALUES(?,?,?,?,?,?,?,?,?,?)", id, scene, title, true, 0, 0,
            d.stringify(defaultConfig()), "[]", now, now);
        d.audit(actor, null, "lottery.create", id, "新建抽奖活动：" + title);
        return detail(actor, id);
    }
    @Transactional public Map<String,Object> save(Admin actor, String id, Map<String,Object> input) {
        allowed(actor, WRITE);
        var event = event(id, true);
        revision(input, event);
        var config = config(event);
        for (String key : List.of("subtitle", "promotion")) if (input.containsKey(key)) config.put(key, text(input, key, 0, 200));
        if (input.containsKey("notice")) config.put("notice", text(input, "notice", 0, 2000));
        for (String key : List.of("signInOpen", "requireSignIn", "oneWinEach", "showWinners"))
            if (input.containsKey(key)) config.put(key, flag(input, key));
        String title = input.containsKey("title") ? text(input, "title", 1, 80) : str(event, "title");
        boolean enabled = input.containsKey("enabled") ? flag(input, "enabled") : bool(event, "enabled");
        d.update("UPDATE lottery_event SET title=?,enabled=?,config_json=?,revision=revision+1,updated_at=? WHERE id=?",
            title, enabled, d.stringify(config), now(), id);
        d.audit(actor, null, "lottery.save", id, "保存活动设置");
        return detail(actor, id);
    }
    static void revision(Map<String,Object> input, Map<String,Object> event) {
        if (integer(input, "revision", -1) != integer(event, "revision", 0))
            throw error(409, "活动设置已被其他人修改，请重新加载后再保存。");
    }
    static boolean flag(Map<String,Object> input, String key) {
        if (!(input.get(key) instanceof Boolean value)) throw error(400, "开关格式不正确：" + key);
        return value;
    }

    // ---------- Reading for headquarters ----------
    Map<String,Object> detail(Admin actor, String id) {
        allowed(actor);
        boolean rules = seesRules(actor);
        var event = event(id, false);
        var out = new LinkedHashMap<String,Object>();
        for (String key : List.of("id", "scene", "title", "enabled", "revision", "updatedAt")) out.put(key, event.get(key));
        out.put("config", config(event));
        var people = d.rows("SELECT p.*,CASE WHEN a.participant_id IS NULL THEN FALSE ELSE TRUE END has_avatar"
            + " FROM lottery_participant p LEFT JOIN lottery_avatar a ON a.participant_id=p.id"
            + " WHERE p.event_id=? ORDER BY p.dept,p.label,p.name", id);
        for (var person : people) {
            person.remove("eventId");
            person.put("signed", person.get("signedAt") != null);
            person.put("wechatBound", person.remove("customerId") != null);
            person.put("tags", tags(person.get("tags")));
            if (!rules) for (String hidden : List.of("weight", "tags", "hireDate")) person.remove(hidden);
        }
        out.put("participants", people);
        out.put("prizes", prizes(id, rules));
        out.put("winners", winners(id, true));
        out.put("walkins", d.rows("SELECT id,name,dept,status,created_at FROM lottery_walkin WHERE event_id=? ORDER BY created_at", id));
        out.put("canConfigureRules", rules);
        if (rules) out.put("rules", rulesJson(event));
        return out;
    }
    List<Map<String,Object>> prizes(String eventId, boolean rules) {
        var prizes = d.rows("SELECT p.*,(SELECT COUNT(*) FROM lottery_win w WHERE w.prize_id=p.id AND w.voided=FALSE) drawn"
            + " FROM lottery_prize p WHERE p.event_id=? ORDER BY p.sort_order,p.code", eventId);
        for (var prize : prizes) {
            prize.remove("eventId");
            Object rule = prize.remove("ruleJson");
            prize.put("remaining", Math.max(0, integer(prize, "total", 0) - integer(prize, "drawn", 0)));
            if (rules) prize.put("rule", d.object(rule));
        }
        return prizes;
    }
    List<Map<String,Object>> winners(String eventId, boolean includeVoided) {
        return d.rows("SELECT w.id,w.prize_id,w.participant_id,w.draw_id,w.voided,w.created_at,p.name,p.dept,p.label,p.nick,"
            + "CASE WHEN a.participant_id IS NULL THEN FALSE ELSE TRUE END has_avatar"
            + " FROM lottery_win w JOIN lottery_participant p ON p.id=w.participant_id"
            + " LEFT JOIN lottery_avatar a ON a.participant_id=p.id WHERE w.event_id=?"
            + (includeVoided ? "" : " AND w.voided=FALSE") + " ORDER BY w.created_at,w.position_no", eventId);
    }
    /** Small response polled by the big screen; deliberately contains no rule or eligibility information. */
    Map<String,Object> stage(Admin actor, String id) {
        allowed(actor);
        var event = event(id, false);
        return Map.of("title", event.get("title"), "signed", signed(id), "total", total(id), "recent", recent(id, 40),
            "prizes", prizes(id, false), "winners", winners(id, false));
    }
    int signed(String id) { return d.count("SELECT COUNT(*) FROM lottery_participant WHERE event_id=? AND enabled=TRUE AND signed_at IS NOT NULL", id); }
    int total(String id) { return d.count("SELECT COUNT(*) FROM lottery_participant WHERE event_id=? AND enabled=TRUE", id); }
    List<Map<String,Object>> recent(String id, int limit) {
        return d.rows("SELECT p.id,p.name,p.dept,p.label,p.signed_at,p.sign_seq,CASE WHEN a.participant_id IS NULL THEN FALSE ELSE TRUE END has_avatar"
            + " FROM lottery_participant p LEFT JOIN lottery_avatar a ON a.participant_id=p.id"
            + " WHERE p.event_id=? AND p.enabled=TRUE AND p.signed_at IS NOT NULL ORDER BY p.sign_seq DESC LIMIT ?", id, limit);
    }

    // ---------- Participants ----------
    static List<String> tags(Object value) {
        return Arrays.stream(Objects.toString(value, "").split("[,，]")).map(String::trim).filter(s -> !s.isEmpty()).distinct().toList();
    }
    static String tagText(Map<String,Object> row) {
        Object value = row.get("tags");
        String text = String.join(",", value instanceof Collection<?> c ? tags(c.stream().map(String::valueOf).collect(Collectors.joining(","))) : tags(value));
        if (text.length() > 300) throw error(400, "标签过长。");
        return text;
    }
    static String date(Map<String,Object> row) {
        String value = str(row, "hireDate").trim();
        return value.isEmpty() ? "" : LocalDate.parse(value).toString();
    }
    static int weight(Object value) {
        int weight;
        try { weight = Integer.parseInt(String.valueOf(value)); }
        catch (NumberFormatException e) { throw error(400, "概率权重必须是整数。"); }
        if (weight < 0 || weight > LotteryRules.MAX_WEIGHT) throw error(400, "概率权重需在 0 至 " + LotteryRules.MAX_WEIGHT + " 之间，100 为正常。");
        return weight;
    }
    static void rulePermission(Admin actor, Map<String,Object> row) {
        if (row.containsKey("weight") || row.containsKey("tags") || row.containsKey("hireDate")) actor.require(RULES);
    }
    @Transactional public Map<String,Object> saveParticipant(Admin actor, String eventId, Map<String,Object> input) {
        allowed(actor, WRITE);
        event(eventId, true);
        upsert(actor, eventId, input, str(input, "id"));
        d.audit(actor, null, "lottery.participant", eventId, "保存参与人员资料");
        return detail(actor, eventId);
    }
    /** Fields missing from the input keep their stored value, so a names-only list never resets probabilities. */
    private String upsert(Admin actor, String eventId, Map<String,Object> input, String id) {
        rulePermission(actor, input);
        String name = text(input, "name", 1, 80), dept = text(input, "dept", 1, 80);
        Map<String,Object> old = null;
        if (!id.isEmpty()) old = d.one("SELECT * FROM lottery_participant WHERE id=? AND event_id=?", id, eventId);
        else {
            var found = d.rows("SELECT * FROM lottery_participant WHERE event_id=? AND dept=? AND name=?", eventId, dept, name);
            if (!found.isEmpty()) old = found.get(0);
        }
        var row = new LinkedHashMap<String,Object>(old == null
            ? Map.of("alias", "", "label", "", "nick", "", "tags", "", "hireDate", "", "drawable", true, "enabled", true, "weight", LotteryRules.NORMAL_WEIGHT)
            : old);
        for (String key : List.of("alias", "nick")) if (input.containsKey(key)) row.put(key, text(input, key, 0, 80));
        if (input.containsKey("label")) row.put("label", text(input, "label", 0, 40));
        if (input.containsKey("tags")) row.put("tags", tagText(input));
        if (input.containsKey("hireDate")) row.put("hireDate", date(input));
        if (input.containsKey("weight")) row.put("weight", weight(input.get("weight")));
        for (String key : List.of("drawable", "enabled")) if (input.containsKey(key)) row.put(key, flag(input, key));
        Object[] values = {dept, name, row.get("alias"), row.get("label"), row.get("nick"), row.get("tags"), row.get("hireDate"),
            row.get("drawable"), row.get("enabled"), row.get("weight")};
        String target;
        if (old == null) {
            if (d.count("SELECT COUNT(*) FROM lottery_participant WHERE event_id=?", eventId) >= MAX_PEOPLE) throw error(400, "单个活动最多 " + MAX_PEOPLE + " 人。");
            target = id();
            var args = new ArrayList<Object>(List.of(target, eventId));
            args.addAll(Arrays.asList(values));
            d.update("INSERT INTO lottery_participant(id,event_id,dept,name,alias,label,nick,tags,hire_date,drawable,enabled,weight,sign_seq,sign_method)"
                + " VALUES(?,?,?,?,?,?,?,?,?,?,?,?,0,'')", args.toArray());
        } else {
            target = str(old, "id");
            var args = new ArrayList<Object>(Arrays.asList(values));
            args.add(target);
            d.update("UPDATE lottery_participant SET dept=?,name=?,alias=?,label=?,nick=?,tags=?,hire_date=?,drawable=?,enabled=?,weight=? WHERE id=?", args.toArray());
        }
        if (input.containsKey("avatar")) saveAvatar(target, str(input, "avatar"));
        return target;
    }
    private void saveAvatar(String participantId, String dataUrl) {
        d.update("DELETE FROM lottery_avatar WHERE participant_id=?", participantId);
        if (dataUrl.isEmpty()) return;
        var match = java.util.regex.Pattern.compile("data:(image/(?:jpeg|png|webp));base64,([A-Za-z0-9+/=]+)").matcher(dataUrl);
        if (dataUrl.length() > MAX_AVATAR_CHARS || !match.matches()) throw error(400, "头像需为 150KB 以内的 JPG、PNG 或 WebP 图片。");
        d.update("INSERT INTO lottery_avatar VALUES(?,?,?)", participantId, match.group(1), match.group(2));
    }
    /**
     * Imports people, prizes and rules together. People match on department and name; sign-in records are preserved.
     * disableMissing hides people who are not in this list, without deleting their history.
     */
    @Transactional(timeout = 60) public Map<String,Object> importData(Admin actor, String eventId, Map<String,Object> input) {
        allowed(actor, WRITE);
        var event = event(eventId, true);
        var people = list(input, "participants", MAX_PEOPLE);
        var ids = new LinkedHashMap<String,String>();
        for (var person : people) {
            String key = text(person, "dept", 1, 80) + "|" + text(person, "name", 1, 80);
            if (ids.containsKey(key)) throw error(400, "名单中有重复人员：" + key.replace('|', ' '));
            ids.put(key, upsert(actor, eventId, person, ""));
        }
        int disabled = 0;
        if (Boolean.TRUE.equals(input.get("disableMissing"))) {
            if (people.isEmpty()) throw error(400, "名单为空，不能停用其他人员。");
            var keep = new HashSet<>(ids.values());
            for (var row : d.rows("SELECT id FROM lottery_participant WHERE event_id=? AND enabled=TRUE", eventId))
                if (!keep.contains(str(row, "id"))) disabled += d.update("UPDATE lottery_participant SET enabled=FALSE WHERE id=?", row.get("id"));
        }
        for (var row : d.rows("SELECT id,dept,name FROM lottery_participant WHERE event_id=?", eventId))
            ids.putIfAbsent(str(row, "dept") + "|" + str(row, "name"), str(row, "id"));
        var prizes = list(input, "prizes", 100);
        int order = 0;
        for (var prize : prizes) {
            prize.putIfAbsent("sortOrder", ++order);
            if (prize.containsKey("rule")) {
                var rule = d.object(prize.get("rule"));
                var resolved = new LinkedHashMap<String,Object>();
                for (String key : List.of("pool", "reserved")) resolved.put(key, d.strings(rule.get(key)).stream().map(who -> {
                    String found = ids.get(who);
                    if (found == null) throw error(400, "奖项规则中的人员不在名单里：" + who.replace('|', ' '));
                    return found;
                }).toList());
                prize.put("rule", resolved);
            }
            upsertPrize(actor, eventId, prize);
        }
        if (input.containsKey("rules")) {
            actor.require(RULES);
            d.update("UPDATE lottery_event SET rules_json=? WHERE id=?", d.stringify(normalizeRules(eventId, input.get("rules"))), eventId);
        }
        d.update("UPDATE lottery_event SET revision=revision+1,updated_at=? WHERE id=?", now(), eventId);
        d.audit(actor, null, "lottery.import", eventId, "导入名单 " + people.size() + " 人、奖项 " + prizes.size() + " 项；停用 " + disabled + " 人");
        return detail(actor, str(event, "id"));
    }
    private List<Map<String,Object>> list(Map<String,Object> input, String key, int max) {
        Object value = input.get(key);
        if (value == null) return List.of();
        if (!(value instanceof List<?> rows) || rows.size() > max) throw error(400, "导入内容格式不正确：" + key);
        return rows.stream().map(row -> { Map<String,Object> copy = new LinkedHashMap<>(d.object(row)); return copy; }).toList();
    }

    // ---------- Prizes and rules ----------
    @Transactional public Map<String,Object> savePrize(Admin actor, String eventId, Map<String,Object> input) {
        allowed(actor, WRITE);
        event(eventId, true);
        upsertPrize(actor, eventId, input);
        d.audit(actor, null, "lottery.prize", eventId, "保存奖项：" + str(input, "name"));
        return detail(actor, eventId);
    }
    private void upsertPrize(Admin actor, String eventId, Map<String,Object> input) {
        String code = text(input, "code", 1, 40), name = text(input, "name", 1, 80), round = text(input, "roundName", 0, 80), image = text(input, "image", 0, 300);
        if (!code.matches("[A-Za-z0-9_-]+")) throw error(400, "奖项编号只能使用字母、数字、横线和下划线。");
        if (!image.isEmpty() && !image.matches("/(media|uploads)/[^\\s\\\\]+")) throw error(400, "奖品图片请从素材库选择。");
        int total = integer(input, "total", 0), batch = integer(input, "batch", 1), order = integer(input, "sortOrder", 0);
        if (total < 1 || total > 1000 || batch < 1 || batch > 50) throw error(400, "奖品份数需为 1 至 1000，每次抽取需为 1 至 50 名。");
        boolean enabled = !input.containsKey("enabled") || flag(input, "enabled");
        var found = d.rows("SELECT * FROM lottery_prize WHERE event_id=? AND code=?", eventId, code);
        String rule = found.isEmpty() ? "{}" : str(found.get(0), "ruleJson");
        if (input.containsKey("rule")) { actor.require(RULES); rule = d.stringify(normalizePrizeRule(eventId, d.object(input.get("rule")))); }
        if (found.isEmpty()) {
            d.update("INSERT INTO lottery_prize VALUES(?,?,?,?,?,?,?,?,?,?,?)", id(), eventId, code, name, round, image, total, batch, order, enabled, rule);
            return;
        }
        String id = str(found.get(0), "id");
        int drawn = d.count("SELECT COUNT(*) FROM lottery_win WHERE prize_id=? AND voided=FALSE", id);
        if (total < drawn) throw error(409, "“" + name + "”已抽出 " + drawn + " 名，份数不能更少。");
        d.update("UPDATE lottery_prize SET name=?,round_name=?,image=?,total=?,batch=?,sort_order=?,enabled=?,rule_json=? WHERE id=?",
            name, round, image, total, batch, order, enabled, rule, id);
    }
    @Transactional public Map<String,Object> deletePrize(Admin actor, String eventId, String prizeId) {
        allowed(actor, WRITE);
        var event = event(eventId, true);
        var prize = d.one("SELECT * FROM lottery_prize WHERE id=? AND event_id=?", prizeId, eventId);
        if (d.count("SELECT COUNT(*) FROM lottery_draw WHERE prize_id=?", prizeId) > 0) throw error(409, "该奖项已有抽奖记录，可停用，不能删除。");
        for (var rule : rulesJson(event)) if (d.strings(rule.get("prizes")).contains(str(prize, "code")))
            throw error(409, "该奖项仍被抽奖设置引用，请先调整设置。");
        d.update("DELETE FROM lottery_prize WHERE id=?", prizeId);
        d.audit(actor, null, "lottery.prize-delete", eventId, "删除奖项：" + str(prize, "name"));
        return detail(actor, eventId);
    }
    private Map<String,Object> normalizePrizeRule(String eventId, Map<String,Object> input) {
        Set<String> known = d.rows("SELECT id FROM lottery_participant WHERE event_id=?", eventId).stream().map(p -> str(p, "id")).collect(Collectors.toSet());
        var out = new LinkedHashMap<String,Object>();
        for (String key : List.of("pool", "reserved")) {
            var ids = d.strings(input.get(key)).stream().distinct().toList();
            if (!known.containsAll(ids)) throw error(400, "奖项规则包含不在名单中的人员，请重新选择。");
            out.put(key, ids);
        }
        return out;
    }
    List<Map<String,Object>> rulesJson(Map<String,Object> event) {
        return list(Map.of("rules", d.object("{\"rules\":" + str(event, "rulesJson") + "}").get("rules")), "rules", 50);
    }
    private List<Map<String,Object>> normalizeRules(String eventId, Object value) {
        var rules = list(Collections.singletonMap("rules", value), "rules", 50);
        Set<String> codes = d.rows("SELECT code FROM lottery_prize WHERE event_id=?", eventId).stream().map(p -> str(p, "code")).collect(Collectors.toSet());
        var out = new ArrayList<Map<String,Object>>();
        for (var rule : rules) {
            var row = new LinkedHashMap<String,Object>();
            String match = str(rule, "match"), effect = str(rule, "effect"), matched = text(rule, "value", 1, 80);
            if (!MATCHES.contains(match) || !EFFECTS.contains(effect)) throw error(400, "请选择有效的规则条件和限制方式。");
            if (match.equals("HIRED_AFTER")) matched = LocalDate.parse(matched).toString();
            var prizes = d.strings(rule.get("prizes")).stream().distinct().toList();
            if (!codes.containsAll(prizes)) throw error(400, "规则引用了不存在的奖项。");
            if (!effect.equals("WEIGHT") && prizes.isEmpty()) throw error(400, "请为规则选择至少一个奖项。");
            int percent = integer(rule, "percent", 100);
            if (percent < 0 || percent > 1000) throw error(400, "概率倍数需在 0% 至 1000% 之间。");
            row.put("id", str(rule, "id").isBlank() ? id() : text(rule, "id", 1, 64));
            row.put("name", text(rule, "name", 1, 80));
            row.put("enabled", flag(rule, "enabled"));
            row.put("match", match); row.put("value", matched);
            row.put("matchBlank", Boolean.TRUE.equals(rule.get("matchBlank")));
            row.put("effect", effect); row.put("prizes", prizes); row.put("percent", percent);
            out.add(row);
        }
        return out;
    }
    /** Saves conditions, per-person weights and per-prize pools in one step. */
    @Transactional public Map<String,Object> saveRules(Admin actor, String eventId, Map<String,Object> input) {
        allowed(actor, RULES);
        var event = event(eventId, true);
        revision(input, event);
        if (input.containsKey("weights")) for (var entry : d.object(input.get("weights")).entrySet())
            if (d.update("UPDATE lottery_participant SET weight=? WHERE id=? AND event_id=?", weight(entry.getValue()), entry.getKey(), eventId) != 1
                && d.count("SELECT COUNT(*) FROM lottery_participant WHERE id=? AND event_id=?", entry.getKey(), eventId) != 1) throw error(400, "概率设置包含不在名单中的人员。");
        if (input.containsKey("prizeRules")) for (var entry : d.object(input.get("prizeRules")).entrySet()) {
            d.one("SELECT id FROM lottery_prize WHERE id=? AND event_id=?", entry.getKey(), eventId);
            d.update("UPDATE lottery_prize SET rule_json=? WHERE id=?", d.stringify(normalizePrizeRule(eventId, d.object(entry.getValue()))), entry.getKey());
        }
        String rules = input.containsKey("rules") ? d.stringify(normalizeRules(eventId, input.get("rules"))) : str(event, "rulesJson");
        d.update("UPDATE lottery_event SET rules_json=?,revision=revision+1,updated_at=? WHERE id=?", rules, now(), eventId);
        // Audit readers may not hold lottery:rules; never write names or values here.
        d.audit(actor, null, "lottery.settings", eventId, "更新抽奖设置");
        return detail(actor, eventId);
    }

    // ---------- Drawing ----------
    record Pool(List<LotteryRules.Person> people, List<LotteryRules.Prize> prizes, LotteryRules.Settings settings,
                Set<String> winners, Map<String,Set<String>> blocked, Map<String,Map<String,Object>> prizeRows) {
        LotteryRules.Prize prize(String id) { return prizes.stream().filter(p -> p.id().equals(id)).findFirst().orElseThrow(() -> error(404, "奖项不存在。")); }
        Map<String,Long> eligible(LotteryRules.Prize prize) {
            return LotteryRules.eligible(prize, prizes, people, settings, winners, blocked.getOrDefault(prize.id(), Set.of()));
        }
    }
    private Pool pool(Map<String,Object> event, boolean assumeSigned) {
        String eventId = str(event, "id");
        var config = config(event);
        var people = d.rows("SELECT * FROM lottery_participant WHERE event_id=? AND enabled=TRUE ORDER BY id", eventId).stream().map(p ->
            new LotteryRules.Person(str(p, "id"), str(p, "dept"), str(p, "label"), Set.copyOf(tags(p.get("tags"))), str(p, "hireDate"),
                bool(p, "drawable"), assumeSigned || p.get("signedAt") != null, integer(p, "weight", 0))).toList();
        Set<String> winners = new HashSet<>();
        Map<String,Set<String>> blocked = new HashMap<>();
        for (var win : d.rows("SELECT prize_id,participant_id,voided FROM lottery_win WHERE event_id=?", eventId)) {
            // Nobody receives the same prize twice, and a voided winner is not redrawn for that prize.
            blocked.computeIfAbsent(str(win, "prizeId"), k -> new HashSet<>()).add(str(win, "participantId"));
            if (!bool(win, "voided")) winners.add(str(win, "participantId"));
        }
        var prizeRows = new LinkedHashMap<String,Map<String,Object>>();
        var prizes = new ArrayList<LotteryRules.Prize>();
        for (var row : prizes(eventId, true)) {
            if (!bool(row, "enabled")) continue;
            String id = str(row, "id");
            var rule = d.object(row.get("rule"));
            var gone = blocked.getOrDefault(id, Set.of());
            prizeRows.put(id, row);
            prizes.add(new LotteryRules.Prize(id, str(row, "code"), integer(row, "remaining", 0), Set.copyOf(d.strings(rule.get("pool"))),
                d.strings(rule.get("reserved")).stream().filter(p -> !gone.contains(p)).toList()));
        }
        var rules = rulesJson(event).stream().map(r -> new LotteryRules.Rule(bool(r, "enabled"), str(r, "match"), str(r, "value"),
            bool(r, "matchBlank"), str(r, "effect"), Set.copyOf(d.strings(r.get("prizes"))), integer(r, "percent", 100))).toList();
        return new Pool(people, prizes, new LotteryRules.Settings(bool(config, "requireSignIn"), bool(config, "oneWinEach"), rules), winners, blocked, prizeRows);
    }
    /** The event row lock serializes draws; requestId makes a retried request return the original winners. */
    @Transactional public Map<String,Object> draw(Admin actor, String eventId, Map<String,Object> input) {
        allowed(actor, WRITE);
        String requestId = text(input, "requestId", 8, 80), prizeId = text(input, "prizeId", 1, 64);
        var event = event(eventId, true);
        var previous = d.rows("SELECT * FROM lottery_draw WHERE event_id=? AND request_id=?", eventId, requestId);
        if (!previous.isEmpty()) {
            if (!prizeId.equals(str(previous.get(0), "prizeId"))) throw error(409, "抽奖请求标识已用于其他奖项，请重新操作。");
            return result(eventId, str(previous.get(0), "id"));
        }
        if (!bool(event, "enabled")) throw error(409, "活动已停用。");
        var pool = pool(event, false);
        var prize = pool.prize(prizeId);
        if (prize.remaining() <= 0) throw error(409, "本奖项已抽完。");
        int count = Math.min(prize.remaining(), input.containsKey("count") ? integer(input, "count", 1) : integer(pool.prizeRows().get(prizeId), "batch", 1));
        if (count < 1 || count > 50) throw error(400, "每次抽取需为 1 至 50 名。");
        var chosen = LotteryRules.choose(pool.eligible(prize), prize.reserved(), count, random);
        if (chosen.isEmpty()) throw error(409, bool(config(event), "requireSignIn") && signed(eventId) == 0 ? "还没有人签到，请先开放签到。" : "目前没有可以参加本轮抽奖的人员。");
        String drawId = id(), now = now();
        d.update("INSERT INTO lottery_draw VALUES(?,?,?,?,?,?)", drawId, eventId, prizeId, requestId, actor.name(), now);
        for (int i = 0; i < chosen.size(); i++)
            d.update("INSERT INTO lottery_win VALUES(?,?,?,?,?,?,?,?)", id(), eventId, prizeId, chosen.get(i), drawId, i, false, now);
        d.audit(actor, null, "lottery.draw", prizeId, "抽取“" + str(pool.prizeRows().get(prizeId), "name") + "”" + chosen.size() + " 名");
        return result(eventId, drawId);
    }
    private Map<String,Object> result(String eventId, String drawId) {
        return Map.of("drawId", drawId, "winners", winners(eventId, true).stream().filter(w -> drawId.equals(str(w, "drawId"))).toList(), "prizes", prizes(eventId, false));
    }
    @Transactional public Map<String,Object> voidWin(Admin actor, String eventId, String winId) {
        allowed(actor, WRITE);
        event(eventId, true);
        var win = d.one("SELECT * FROM lottery_win WHERE id=? AND event_id=?", winId, eventId);
        if (d.update("UPDATE lottery_win SET voided=TRUE WHERE id=? AND voided=FALSE", winId) == 1)
            d.audit(actor, null, "lottery.void", str(win, "prizeId"), "作废一条中奖记录，名额退回");
        return detail(actor, eventId);
    }
    /** Runs complete draws in memory with everyone present. Nothing is saved. */
    Map<String,Object> simulate(Admin actor, String eventId, int rounds) {
        allowed(actor, RULES);
        if (rounds < 1 || rounds > 500) throw error(400, "试抽次数需在 1 至 500 之间。");
        var base = pool(event(eventId, false), true);
        var wins = new HashMap<String,Integer>();
        var filled = new HashMap<String,Integer>();
        var eligibleNow = new HashMap<String,Integer>();
        for (var prize : base.prizes()) eligibleNow.put(prize.id(), base.eligible(prize).size());
        var fast = new SplittableRandom();
        for (int round = 0; round < rounds; round++) {
            var winners = new HashSet<>(base.winners());
            var prizes = new ArrayList<>(base.prizes());
            for (int i = 0; i < prizes.size(); i++) {
                var prize = prizes.get(i);
                var people = LotteryRules.eligible(prize, prizes, base.people(), base.settings(), winners, base.blocked().getOrDefault(prize.id(), Set.of()));
                var chosen = LotteryRules.choose(people, prize.reserved(), prize.remaining(), fast);
                for (String id : chosen) { winners.add(id); wins.merge(id, 1, Integer::sum); }
                filled.merge(prize.id(), chosen.size(), Integer::sum);
                prizes.set(i, new LotteryRules.Prize(prize.id(), prize.code(), 0, prize.pool(), prize.reserved()));
            }
        }
        var prizeRows = base.prizes().stream().map(p -> Map.<String,Object>of("id", p.id(), "remaining", p.remaining(), "eligible", eligibleNow.get(p.id()),
            "averageFilled", Math.round(filled.getOrDefault(p.id(), 0) * 10.0 / rounds) / 10.0)).toList();
        var chances = new LinkedHashMap<String,Object>();
        for (var person : base.people()) chances.put(person.id(), Math.round(wins.getOrDefault(person.id(), 0) * 1000.0 / rounds) / 10.0);
        return Map.of("rounds", rounds, "prizes", prizeRows, "chances", chances);
    }
    /** Clears rehearsal data. Sign-in is kept unless scope is ALL. */
    @Transactional public Map<String,Object> reset(Admin actor, String eventId, Map<String,Object> input) {
        allowed(actor, WRITE);
        String scope = str(input, "scope");
        if (!Set.of("WINS", "ALL").contains(scope) || !"清空".equals(str(input, "confirm"))) throw error(400, "请输入“清空”确认操作。");
        event(eventId, true);
        int wins = d.update("DELETE FROM lottery_win WHERE event_id=?", eventId), signed = 0;
        d.update("DELETE FROM lottery_draw WHERE event_id=?", eventId);
        if (scope.equals("ALL")) {
            signed = d.update("UPDATE lottery_participant SET signed_at=NULL,customer_id=NULL,sign_seq=0,sign_method='' WHERE event_id=? AND signed_at IS NOT NULL", eventId);
            d.update("DELETE FROM lottery_walkin WHERE event_id=?", eventId);
        }
        d.audit(actor, null, "lottery.reset", eventId, "清空中奖记录 " + wins + " 条、签到 " + signed + " 人");
        return detail(actor, eventId);
    }

    // ---------- Check-in ----------
    /** Requires the event row lock: it orders the sequence and prevents double binding. */
    private void sign(String eventId, String participantId, String customer, String method) {
        int seq = integer(d.one("SELECT sign_seq FROM lottery_event WHERE id=?", eventId), "signSeq", 0) + 1;
        d.update("UPDATE lottery_event SET sign_seq=? WHERE id=?", seq, eventId);
        d.update("UPDATE lottery_participant SET signed_at=?,sign_seq=?,sign_method=?,customer_id=? WHERE id=?", now(), seq, method, customer, participantId);
    }
    @Transactional public Map<String,Object> adminSign(Admin actor, String eventId, String participantId, boolean signed) {
        allowed(actor, WRITE);
        event(eventId, true);
        var person = d.one("SELECT * FROM lottery_participant WHERE id=? AND event_id=?", participantId, eventId);
        if (signed && person.get("signedAt") == null) sign(eventId, participantId, null, "ADMIN");
        if (!signed) d.update("UPDATE lottery_participant SET signed_at=NULL,customer_id=NULL,sign_seq=0,sign_method='' WHERE id=?", participantId);
        d.audit(actor, null, "lottery.sign", eventId, signed ? "后台代签到" : "撤销签到");
        return detail(actor, eventId);
    }
    /** Links a walk-in to a listed person (participantId) or dismisses the entry (blank). */
    @Transactional public Map<String,Object> resolveWalkin(Admin actor, String eventId, String walkinId, String participantId) {
        allowed(actor, WRITE);
        event(eventId, true);
        var walkin = d.one("SELECT * FROM lottery_walkin WHERE id=? AND event_id=?", walkinId, eventId);
        if (!participantId.isEmpty()) {
            var person = d.one("SELECT * FROM lottery_participant WHERE id=? AND event_id=? AND enabled=TRUE", participantId, eventId);
            if (person.get("signedAt") != null) throw error(409, "该人员已经签到，请核对后再处理。");
            sign(eventId, participantId, str(walkin, "customerId"), "MATCHED");
        }
        d.update("UPDATE lottery_walkin SET status=? WHERE id=?", participantId.isEmpty() ? "DISMISSED" : "MATCHED", walkinId);
        d.audit(actor, null, "lottery.walkin", eventId, participantId.isEmpty() ? "忽略名单外登记" : "名单外登记已对应到参会人员");
        return detail(actor, eventId);
    }

    // ---------- Mini program ----------
    Map<String,Object> publicView(String scene) {
        var event = eventByScene(scene);
        var config = config(event);
        String id = str(event, "id");
        var out = new LinkedHashMap<String,Object>();
        out.put("title", event.get("title"));
        for (String key : List.of("subtitle", "notice", "promotion", "signInOpen", "showWinners")) out.put(key, config.get(key));
        out.put("signed", signed(id)); out.put("total", total(id));
        out.put("prizes", d.rows("SELECT id,name,round_name,image,total,(SELECT COUNT(*) FROM lottery_win w WHERE w.prize_id=p.id AND w.voided=FALSE) drawn"
            + " FROM lottery_prize p WHERE p.event_id=? AND p.enabled=TRUE ORDER BY p.sort_order,p.code", id));
        out.put("winners", bool(config, "showWinners") ? winners(id, false).stream().map(w -> {
            var row = new LinkedHashMap<String,Object>();
            for (String key : List.of("id", "prizeId", "name", "dept", "label")) row.put(key, w.get(key));
            return row;
        }).toList() : List.of());
        return out;
    }
    static Map<String,Object> publicPerson(Map<String,Object> row) {
        var out = new LinkedHashMap<String,Object>();
        for (String key : List.of("id", "name", "dept", "label")) out.put(key, row.get(key));
        out.put("signed", row.get("signedAt") != null);
        return out;
    }
    Map<String,Object> mine(String scene, String customer) {
        String id = str(eventByScene(scene), "id");
        var out = new LinkedHashMap<String,Object>();
        var rows = d.rows("SELECT * FROM lottery_participant WHERE event_id=? AND customer_id=? AND enabled=TRUE", id, customer);
        out.put("person", rows.isEmpty() ? null : publicPerson(rows.get(0)));
        out.put("wins", rows.isEmpty() ? List.of() : d.rows("SELECT w.id,z.name,z.round_name,z.image,w.created_at FROM lottery_win w JOIN lottery_prize z ON z.id=w.prize_id"
            + " WHERE w.participant_id=? AND w.voided=FALSE ORDER BY w.created_at", rows.get(0).get("id")));
        out.put("walkin", d.count("SELECT COUNT(*) FROM lottery_walkin WHERE event_id=? AND customer_id=? AND status='PENDING'", id, customer) > 0);
        return out;
    }
    Map<String,Object> find(String scene, String dept, String query) {
        var event = eventByScene(scene);
        if (!bool(config(event), "signInOpen")) throw error(409, "签到尚未开放或已结束。");
        String id = str(event, "id"), q = query.trim();
        if (q.length() > 20) q = q.substring(0, 20);
        List<Map<String,Object>> rows = List.of();
        if (!q.isEmpty()) {
            String like = "%" + q.replace("!", "!!").replace("%", "!%").replace("_", "!_") + "%";
            rows = d.rows("SELECT * FROM lottery_participant WHERE event_id=? AND enabled=TRUE AND (name LIKE ? ESCAPE '!' OR alias LIKE ? ESCAPE '!') ORDER BY dept,label,name LIMIT 60", id, like, like);
        } else if (!dept.isBlank()) rows = d.rows("SELECT * FROM lottery_participant WHERE event_id=? AND enabled=TRUE AND dept=? ORDER BY label,name LIMIT 200", id, dept);
        return Map.of("depts", d.rows("SELECT DISTINCT dept FROM lottery_participant WHERE event_id=? AND enabled=TRUE ORDER BY dept", id).stream().map(r -> r.get("dept")).toList(),
            "items", rows.stream().map(LotteryService::publicPerson).toList());
    }
    @Transactional public Map<String,Object> customerSign(String scene, String customer, String participantId) {
        var event = eventByScene(scene, true);
        String id = str(event, "id");
        if (!bool(config(event), "signInOpen")) throw error(409, "签到尚未开放或已结束。");
        if (participantId.isBlank()) return autoSign(scene, customer, id);
        var found = d.rows("SELECT * FROM lottery_participant WHERE id=? AND event_id=? AND enabled=TRUE", participantId, id);
        if (found.isEmpty()) throw error(404, "名单中没有找到该人员，请重新选择。");
        var person = found.get(0);
        if (customer.equals(str(person, "customerId"))) return mine(scene, customer);
        if (d.count("SELECT COUNT(*) FROM lottery_participant WHERE event_id=? AND customer_id=?", id, customer) > 0) throw error(409, customer.startsWith("h5-") ? "这部手机已签到，每部手机只能为一人签到。" : "您的微信已签到，每个微信只能为一人签到。");
        if (person.get("signedAt") != null) {
            // A person signed in at the desk may link their own WeChat later; a linked one cannot be taken over.
            if (!str(person, "customerId").isEmpty()) throw error(409, "这个名字已由其他人签到，请联系现场工作人员。");
            d.update("UPDATE lottery_participant SET customer_id=? WHERE id=?", customer, participantId);
        } else sign(id, participantId, customer, "SCAN");
        d.update("DELETE FROM lottery_walkin WHERE event_id=? AND customer_id=? AND status='PENDING'", id, customer);
        return mine(scene, customer);
    }

    /**
     * Resolve the signed-in WeChat identity without asking the guest to choose a store or
     * type their name. The account/profile and recent reservation snapshots are the only
     * identity clues used. A unique match is signed immediately; an ambiguous or missing
     * match becomes a staff-review walk-in so the guest still completes the check-in action.
     */
    private Map<String,Object> autoSign(String scene, String customer, String eventId) {
        var already = d.rows("SELECT * FROM lottery_participant WHERE event_id=? AND customer_id=? AND enabled=TRUE", eventId, customer);
        if (!already.isEmpty()) return mine(scene, customer);
        var clues = customerClues(customer);
        var candidates = autoCandidates(eventId, clues);
        if (candidates.size() != 1) {
            queueWalkin(eventId, customer, str(clues, "name"), str(clues, "dept"));
            return mine(scene, customer);
        }
        var person = candidates.get(0);
        if (person.get("signedAt") != null) {
            if (!str(person, "customerId").isEmpty() && !customer.equals(str(person, "customerId")))
                throw error(409, "系统找到的名单已被其他微信签到，请联系现场工作人员。");
            d.update("UPDATE lottery_participant SET customer_id=? WHERE id=?", customer, person.get("id"));
        } else sign(eventId, str(person, "id"), customer, "AUTO");
        d.update("DELETE FROM lottery_walkin WHERE event_id=? AND customer_id=? AND status='PENDING'", eventId, customer);
        return mine(scene, customer);
    }

    /** Collect identity hints already known by the reservation account. */
    private Map<String,Object> customerClues(String customer) {
        var names = new LinkedHashSet<String>();
        var depts = new LinkedHashSet<String>();
        var accounts = d.rows("SELECT a.display_name,p.name profile_name,s.name store_name"
            + " FROM customer_account a LEFT JOIN customer_profile p ON p.id=a.customer_profile_id"
            + " LEFT JOIN store s ON s.id=p.original_store_id WHERE a.identity_id=?", customer);
        for (var row : accounts) {
            addClue(names, str(row, "displayName"));
            addClue(names, str(row, "profileName"));
            addClue(depts, str(row, "storeName"));
        }
        // A reservation keeps the name and store snapshots even before profile/phone setup.
        for (var row : d.rows("SELECT a.customer_name,s.name store_name FROM appointment a"
            + " LEFT JOIN store s ON s.id=a.store_id WHERE a.customer_id=? ORDER BY a.created_at DESC LIMIT 5", customer)) {
            addClue(names, str(row, "customerName"));
            addClue(depts, str(row, "storeName"));
        }
        String name = names.stream().findFirst().orElse("微信用户");
        String dept = depts.stream().findFirst().orElse("待核对");
        return Map.of("names", names, "depts", depts, "name", name, "dept", dept);
    }

    private static void addClue(Set<String> clues, String value) {
        String text = value == null ? "" : value.trim();
        if (!text.isEmpty() && !"微信用户".equals(text) && !"访客".equals(text)) clues.add(text);
    }

    private List<Map<String,Object>> autoCandidates(String eventId, Map<String,Object> clues) {
        var names = d.strings(clues.get("names"));
        if (names.isEmpty()) return List.of();
        String marks = String.join(",", Collections.nCopies(names.size(), "?"));
        var args = new ArrayList<Object>();
        args.add(eventId); args.addAll(names); args.addAll(names); args.addAll(names);
        var rows = d.rows("SELECT * FROM lottery_participant WHERE event_id=? AND enabled=TRUE"
            + " AND (name IN (" + marks + ") OR alias IN (" + marks + ") OR nick IN (" + marks + "))"
            + " ORDER BY dept,label,name", args.toArray());
        var exact = rows.stream().filter(row -> names.contains(str(row, "name"))
            || names.contains(str(row, "alias")) || names.contains(str(row, "nick")))
            .collect(Collectors.toMap(row -> str(row, "id"), row -> row, (left, right) -> left, LinkedHashMap::new));
        var depts = new HashSet<>(d.strings(clues.get("depts")));
        if (!depts.isEmpty()) {
            var sameDept = exact.values().stream().filter(row -> depts.contains(str(row, "dept"))).toList();
            if (!sameDept.isEmpty()) return sameDept;
        }
        return new ArrayList<>(exact.values());
    }

    private void queueWalkin(String eventId, String customer, String name, String dept) {
        String safeName = name == null || name.isBlank() ? "微信用户" : name.trim();
        String safeDept = dept == null || dept.isBlank() ? "待核对" : dept.trim();
        if (d.update("UPDATE lottery_walkin SET name=?,dept=?,status='PENDING' WHERE event_id=? AND customer_id=?",
            safeName, safeDept, eventId, customer) == 0) {
            if (d.count("SELECT COUNT(*) FROM lottery_walkin WHERE event_id=?", eventId) >= 1000)
                throw error(409, "登记人数较多，请联系现场工作人员。");
            d.update("INSERT INTO lottery_walkin VALUES(?,?,?,?,?,?,?)", id(), eventId, customer, safeName, safeDept, "PENDING", now());
        }
    }
    @Transactional public Map<String,Object> register(String scene, String customer, Map<String,Object> input) {
        var event = eventByScene(scene, true);
        String id = str(event, "id"), name = text(input, "name", 1, 20), dept = text(input, "dept", 0, 40);
        if (!bool(config(event), "signInOpen")) throw error(409, "签到尚未开放或已结束。");
        if (d.count("SELECT COUNT(*) FROM lottery_participant WHERE event_id=? AND customer_id=?", id, customer) > 0) throw error(409, "您已完成签到，无需重复登记。");
        if (d.update("UPDATE lottery_walkin SET name=?,dept=?,status='PENDING' WHERE event_id=? AND customer_id=?", name, dept, id, customer) == 0) {
            if (d.count("SELECT COUNT(*) FROM lottery_walkin WHERE event_id=?", id) >= 1000) throw error(409, "登记人数较多，请联系现场工作人员。");
            d.update("INSERT INTO lottery_walkin VALUES(?,?,?,?,?,?,?)", id(), id, customer, name, dept, "PENDING", now());
        }
        return mine(scene, customer);
    }
}
