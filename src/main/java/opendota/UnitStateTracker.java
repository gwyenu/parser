package opendota;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import skadistats.clarity.model.Entity;
import skadistats.clarity.processor.entities.Entities;
import skadistats.clarity.processor.runner.Context;

/**
 * 英雄引擎状态区间（无敌、魔免、眩晕……）：每 tick 读选定英雄的 m_nUnitState64，按位开闭区间。
 * 口径与 spike/UnitStateBackfill（已入库的回填）逐字一致：时钟、槽位、实例切换、观测缺口、赛后截止都相同。
 * 区间先攒在内存里，整局正常结束才输出；中途出现时钟倒退、选手不是 10 人等异常，整局不输出这类行（宁缺）。
 */
final class UnitStateTracker {
    static final String ENUM_RESOURCE = "/unit-state/modifierstate-6932.h";
    /** 位号 → 状态名，取自固定版本的公开引擎枚举，不手写。 */
    static final Map<Integer, String> LABELS = new TreeMap<>();
    /** 与回填脚本同口径的枚举指纹：逐行 “位号\t名字\n” 的 SHA-256。 */
    static final String ENUM_SHA256;

    static {
        String text;
        try (InputStream in = UnitStateTracker.class.getResourceAsStream(ENUM_RESOURCE)) {
            if (in == null) throw new IllegalStateException("missing " + ENUM_RESOURCE);
            text = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        StringBuilder tsv = new StringBuilder();
        Matcher m = Pattern.compile("\\b(MODIFIER_STATE_[A-Z0-9_]+)\\s*=\\s*(\\d+)").matcher(text);
        while (m.find()) {
            int bit = Integer.parseInt(m.group(2));
            if (bit < 64) {
                tsv.append(bit).append('\t').append(m.group(1)).append('\n');
                LABELS.put(bit, m.group(1));
            }
        }
        if (LABELS.isEmpty()) throw new IllegalStateException("no modifierstate enum entries");
        ENUM_SHA256 = sha256(tsv.toString());
    }

    /** PlayerResource 选手数组的下标上限（引擎 MAX_PLAYERS）；属性名按下标预先拼好，每 tick 直接取。 */
    static final int MAX_PLAYER_INDEX = 64;
    private static final String[] HERO_HANDLE = new String[MAX_PLAYER_INDEX];
    private static final String[] HERO_ID = new String[MAX_PLAYER_INDEX];
    private static final String[] TEAM = new String[MAX_PLAYER_INDEX];

    static {
        for (int i = 0; i < MAX_PLAYER_INDEX; i++) {
            String i4 = String.format(Locale.ROOT, "%04d", i);
            HERO_HANDLE[i] = "m_vecPlayerTeamData." + i4 + ".m_hSelectedHero";
            HERO_ID[i] = "m_vecPlayerTeamData." + i4 + ".m_nSelectedHeroID";
            TEAM[i] = "m_vecPlayerData." + i4 + ".m_iPlayerTeam";
        }
    }

    private record Observation(int handle, long mask, double time) {}
    private record Opening(int slot, int handle, int bit, double time, boolean missing) {}

    private final Map<Integer, Observation> last = new TreeMap<>();
    private final Map<String, Opening> active = new TreeMap<>();
    private final Set<Integer> observedSlots = new TreeSet<>();
    private final Map<Integer, Integer> heroIds = new TreeMap<>();
    private final List<Entry> rows = new ArrayList<>();
    private double lastTime = Double.NEGATIVE_INFINITY;
    private boolean ended;
    private String failure;

    private static Object property(Entity entity, String name) {
        return entity != null && entity.hasProperty(name) ? entity.getProperty(name) : null;
    }

    private void close(Opening o, double time, boolean missingEnd) {
        if (time < o.time()) throw new IllegalStateException("Interval time regression");
        Entry e = new Entry();
        e.type = "unit_state";
        e.slot = o.slot();
        e.unit_state_bit = o.bit();
        e.unit_state_name = LABELS.getOrDefault(o.bit(), "UNKNOWN_BIT_" + o.bit());
        e.unit_state_start = String.format(Locale.ROOT, "%.6f", o.time());
        e.unit_state_end = String.format(Locale.ROOT, "%.6f", time);
        e.unit_state_start_missing = o.missing();
        e.unit_state_end_missing = missingEnd;
        e.unit_state_handle = o.handle();
        e.unit_state_enum_sha256 = ENUM_SHA256;
        rows.add(e);
    }

    private void lose(int slot) {
        Observation before = last.remove(slot);
        if (before == null) return;
        for (int bit = 0; bit < Long.SIZE; bit++) {
            Opening o = active.remove(slot + ":" + bit);
            if (o != null) close(o, before.time(), true);
        }
    }

    void tick(Context ctx, boolean synthetic, int serverTick) {
        if (synthetic || ended || failure != null) return;
        try {
            observe(ctx, serverTick);
        } catch (RuntimeException e) {
            failure = String.valueOf(e.getMessage());
        }
    }

    private Entity rulesEntity, playersEntity;

    /** 单例实体按类名找一次后记住；实体失效（被删或换了类）才重新找。 */
    private static Entity singleton(Entities entities, Entity cached, String dtName) {
        if (cached != null && cached.isActive() && dtName.equals(cached.getDtClass().getDtName())) return cached;
        return entities.stream().filter(Entities.byDtName(dtName)).findFirst().orElse(null);
    }

    private void observe(Context ctx, int serverTick) {
        Entities entities = ctx.getProcessor(Entities.class);
        Entity rules = rulesEntity = singleton(entities, rulesEntity, "CDOTAGamerulesProxy");
        Entity players = playersEntity = singleton(entities, playersEntity, "CDOTA_PlayerResource");
        Number start = (Number) property(rules, "m_pGameRules.m_flGameStartTime");
        if (start == null || start.doubleValue() <= 0 || players == null) return;
        Number gameTime = (Number) property(rules, "m_pGameRules.m_fGameTime");
        double time;
        if (gameTime != null) time = gameTime.doubleValue() - start.doubleValue();
        else {
            boolean paused = Boolean.TRUE.equals(property(rules, "m_pGameRules.m_bGamePaused"));
            Number pauseStart = (Number) property(rules, "m_pGameRules.m_nPauseStartTick");
            Number pausedTicks = (Number) property(rules, "m_pGameRules.m_nTotalPausedTicks");
            if (pausedTicks == null || paused && pauseStart == null) throw new IllegalStateException("Missing replay clock");
            time = ((paused ? pauseStart.intValue() : serverTick) - pausedTicks.intValue()) * ctx.getMillisPerTick() / 1000.0 - start.doubleValue();
        }
        if (time < 0) return;
        if (time + 0.000001 < lastTime) throw new IllegalStateException("Replay clock regression");
        lastTime = time;
        Number state = (Number) property(rules, "m_pGameRules.m_nGameState");
        if (state != null && state.intValue() >= 6) {
            for (int slot : List.copyOf(last.keySet())) lose(slot);
            ended = true;
            return;
        }
        // 正式解析的槽位：PlayerResource 下标顺序里有效队伍玩家的序号。
        // 选手数组连续存放，从 0 往上取到第一个缺的下标为止。
        List<Integer> indices = new ArrayList<>();
        for (int i = 0; i < MAX_PLAYER_INDEX && property(players, HERO_HANDLE[i]) != null; i++) indices.add(i);
        int slot = 0;
        for (int index : indices) {
            Number team = (Number) property(players, TEAM[index]);
            if (team == null || (team.intValue() != 2 && team.intValue() != 3)) continue;
            int current = slot++;
            Number heroId = (Number) property(players, HERO_ID[index]);
            if (heroId == null) throw new IllegalStateException("Missing selected hero identity");
            Integer previousHero = heroIds.put(current, heroId.intValue());
            if (previousHero != null && previousHero != heroId.intValue()) throw new IllegalStateException("Selected hero changed");
            Number handle = (Number) property(players, HERO_HANDLE[index]);
            Entity hero = handle == null ? null : entities.getByHandle(handle.intValue());
            Number mask = hero == null || !hero.isActive() ? null : (Number) property(hero, "m_nUnitState64");
            if (mask == null) {
                lose(current);
                continue;
            }
            Observation before = last.get(current);
            if (before != null && before.handle() != hero.getHandle()) {
                lose(current);
                before = null;
            }
            long old = before == null ? 0 : before.mask(), value = mask.longValue();
            long changed = old ^ value;
            for (int bit = 0; changed != 0 && bit < Long.SIZE; bit++) {
                long flag = 1L << bit;
                if ((changed & flag) == 0) continue;
                String key = current + ":" + bit;
                if ((old & flag) != 0) {
                    Opening opening = active.remove(key);
                    if (opening != null) close(opening, time, false);
                } else {
                    active.put(key, new Opening(current, hero.getHandle(), bit, time, before == null));
                }
            }
            last.put(current, new Observation(hero.getHandle(), value, time));
            observedSlots.add(current);
        }
        if (slot != 10) throw new IllegalStateException("Expected ten selected team heroes, observed " + slot);
    }

    /** 录像读完：收尾仍开着的区间。成功返回全部行；失败返回空并在 stderr 说明原因。 */
    List<Entry> finish() {
        if (failure == null) {
            try {
                for (int slot : List.copyOf(last.keySet())) lose(slot);
                if (observedSlots.size() != 10) failure = "Incomplete hero roster";
            } catch (RuntimeException e) {
                failure = String.valueOf(e.getMessage());
            }
        }
        if (failure != null) {
            System.err.println("unit-state: skipped (" + failure + ")");
            return List.of();
        }
        return rows;
    }

    private static String sha256(String s) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8));
            StringBuilder b = new StringBuilder();
            for (byte x : d) b.append(String.format("%02x", x));
            return b.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
