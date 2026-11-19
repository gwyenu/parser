package opendota;

import com.google.gson.Gson;
import skadistats.clarity.protobuf.GeneratedMessage;
import skadistats.clarity.io.Util;
import skadistats.clarity.model.DTClass;
import skadistats.clarity.model.Entity;
import skadistats.clarity.model.FieldPath;
import skadistats.clarity.model.StringTable;
import skadistats.clarity.model.s2.Field;
import skadistats.clarity.model.s2.S2DTClass;
import skadistats.clarity.model.s2.field.PolymorphicPointerField;
import skadistats.clarity.processor.entities.Entities;
import skadistats.clarity.processor.entities.OnEntityCreated;
import skadistats.clarity.processor.entities.OnEntityDeleted;
import skadistats.clarity.processor.entities.OnEntityEntered;
import skadistats.clarity.processor.entities.UsesEntities;
import skadistats.clarity.processor.gameevents.OnCombatLogEntry;
import skadistats.clarity.processor.reader.OnMessage;
import skadistats.clarity.processor.reader.OnTickStart;
import skadistats.clarity.processor.runner.Context;
import skadistats.clarity.processor.runner.SimpleRunner;
import skadistats.clarity.model.CombatLogEntry;
import skadistats.clarity.processor.stringtables.StringTables;
import skadistats.clarity.processor.stringtables.UsesStringTable;
import skadistats.clarity.source.InputStreamSource;
import skadistats.clarity.wire.shared.common.proto.CommonNetworkBaseTypes.CNETMsg_Tick;
import skadistats.clarity.processor.reader.OnTickEnd;
import skadistats.clarity.wire.shared.demo.proto.Demo.CDemoFileInfo;
import skadistats.clarity.wire.shared.demo.proto.Demo.CDemoFileHeader;
import skadistats.clarity.wire.dota.common.proto.DOTAUserMessages.CDOTAUserMsg_ChatEvent;
import skadistats.clarity.wire.dota.common.proto.DOTAUserMessages.CDOTAUserMsg_ChatMessage;
import skadistats.clarity.wire.dota.common.proto.DOTAUserMessages.CDOTAUserMsg_ChatWheel;
import skadistats.clarity.wire.dota.common.proto.DOTAUserMessages.CDOTAUserMsg_LocationPing;
import skadistats.clarity.wire.dota.common.proto.DOTAUserMessages.CDOTAUserMsg_SpectatorPlayerUnitOrders;
import skadistats.clarity.wire.dota.common.proto.DOTACombatLog.DOTA_COMBATLOG_TYPES;
import skadistats.clarity.wire.dota.s2.proto.DOTAS2GcMessagesCommon.CMsgDOTAMatch;
import skadistats.clarity.wire.shared.s1.proto.S1UserMessages.CUserMsg_SayText2;
import skadistats.clarity.wire.shared.s2.proto.S2UserMessages.CUserMessageSayText2;

import java.util.*;
import java.util.function.Predicate;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.UncheckedIOException;
import java.io.Writer;
import java.io.BufferedWriter;
import java.io.BufferedOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.stream.Collectors;

import opendota.combatlogvisitors.TrackVisitor;
import opendota.combatlogvisitors.GreevilsGreedVisitor;
import opendota.combatlogvisitors.TrackVisitor.TrackStatus;
import opendota.processors.warding.OnWardExpired;
import opendota.processors.warding.OnWardKilled;
import opendota.processors.warding.OnWardPlaced;

public class Parse {

    record VisibilityPair(Boolean radiant, Boolean dire) {
    }

    static VisibilityPair normalizeVisibilityPair(
            boolean hasRadiant,
            boolean radiant,
            boolean hasDire,
            boolean dire) {
        if (!hasRadiant && !hasDire) {
            return new VisibilityPair(null, null);
        }
        return new VisibilityPair(radiant, dire);
    }

    /**
     * 无下划线变体 → 下划线规范形式。Valve 的 combat log 在不同事件里
     * 用两种格式（camelCase vs snake_case），例如 "npc_dota_hero_spiritbreaker"
     * vs "npc_dota_hero_spirit_breaker"。本表保证 NDJSON 输出统一为下划线形式。
     *
     * 11 项来自真实数据 grep（2026-06），涵盖当前所有受影响英雄。
     * 如果 Valve 未来加新英雄且存在双形式，需在此表新增条目。
     */
    private static final Map<String, String> HERO_NAME_FIX = Map.ofEntries(
        Map.entry("npc_dota_hero_bountyhunter",      "npc_dota_hero_bounty_hunter"),
        Map.entry("npc_dota_hero_doombringer",       "npc_dota_hero_doom_bringer"),
        Map.entry("npc_dota_hero_emberspirit",       "npc_dota_hero_ember_spirit"),
        Map.entry("npc_dota_hero_facelessvoid",      "npc_dota_hero_faceless_void"),
        Map.entry("npc_dota_hero_keeperofthelight",  "npc_dota_hero_keeper_of_the_light"),
        Map.entry("npc_dota_hero_lonedruid",         "npc_dota_hero_lone_druid"),
        Map.entry("npc_dota_hero_monkeyking",        "npc_dota_hero_monkey_king"),
        Map.entry("npc_dota_hero_skeletonking",      "npc_dota_hero_skeleton_king"),
        Map.entry("npc_dota_hero_spiritbreaker",      "npc_dota_hero_spirit_breaker"),
        Map.entry("npc_dota_hero_stormspirit",       "npc_dota_hero_storm_spirit"),
        Map.entry("npc_dota_hero_witchdoctor",       "npc_dota_hero_witch_doctor")
    );

    private static String normalizeHeroName(String name) {
        if (name == null) return null;
        return HERO_NAME_FIX.getOrDefault(name, name);
    }

    private static final String SINGLETON_CLASSES =
            "CDOTAGamerulesProxy|CDOTA_PlayerResource|CDOTA_DataDire|CDOTA_DataRadiant";

    private static final Predicate<DTClass> ENTITY_FILTER = dt -> {
        String n = dt.getDtName();
        return switch (n) {
            case "CDOTAGamerulesProxy",
                 "CDOTA_PlayerResource",
                 "CDOTA_DataDire",
                 "CDOTA_DataRadiant",
                 "CDOTAWearableItem",
                 "CDOTA_Item",
                 "CDOTAPlayer",
                 "CDOTAPlayerController",
                 "CDOTABaseAbility",
                 "CDOTA_NPC_Observer_Ward",
                 "CDOTA_NPC_Observer_Ward_TrueSight" -> true;
            default -> n.startsWith("CDOTA_Unit_Hero_")
                    || n.startsWith("CDOTA_Item_")
                    || n.startsWith("CDOTA_Ability_");
        };
    };

    private Float getPreciseLocation (Integer cell, Float vec) {
      return (cell*128.0f+vec)/128;
    }

    private class Ability {
        String id;
        Integer abilityLevel;

    }

    private class UnknownItemFoundException extends RuntimeException {
        public UnknownItemFoundException(String message) {
            super(message);
        }
    }

    private class UnknownAbilityFoundException extends RuntimeException {
        public UnknownAbilityFoundException(String message) {
            super(message);
        }
    }

    float INTERVAL = 1;
    float nextInterval = 0;
    Integer time = 0;
    /**
     * 本 tick 开始时按游戏规则算出的秒。time 还会被同一 tick 里的战斗日志改写，而 tick 结束时各监听器
     * 谁先执行由 clarity 决定、换 JVM 会变；按 tick 采样的输出用它，结果才不随运行环境变化。
     */
    Integer tickTime = 0;
    int numPlayers = 10;
    int[] validIndices = new int[numPlayers];
    boolean init = false;
    int gameStartTime = 0;
    /** Observed GAME_STATE=6; retained for legacy non-fact parser work only. */
    boolean postGame = false;
    boolean epilogue = false;
    private Gson g = new Gson();
    HashMap<String, Integer> name_to_slot = new HashMap<String, Integer>();
    HashMap<String, HashMap<String, Integer>> abilities_tracking = new HashMap<>();
    boolean abilitiesTrackingEmpty = true;
    HashMap<String, String[]> combatLogNamesByUnit = new HashMap<>();
    List<Ability> abilities;
    HashMap<Integer, Integer> slot_to_playerslot = new HashMap<Integer, Integer>();
    HashMap<Long, Integer> steamid_to_playerslot = new HashMap<Long, Integer>();
    HashMap<Integer, Integer> cosmeticsMap = new HashMap<Integer, Integer>();
    HashMap<Integer, Integer> dotaplusxpMap = new HashMap<Integer, Integer>(); // playerslot, xp
    HashMap<Integer, Integer> ward_ehandle_to_slot = new HashMap<Integer, Integer>();
    /**
     * A player order precedes its successful DOTA_COMBATLOG_ABILITY event by a
     * few replay ticks. Keep only a short producer-side correlation window:
     * stale, multi-player, or multi-unit candidates remain unattributed.
     */
    private static final float ABILITY_ORDER_CORRELATION_WINDOW_MILLIS = 500.0f;
    /** A targeted order can complete after walking into cast range. */
    private static final float TARGETED_ORDER_CORRELATION_WINDOW_MILLIS = 10_000.0f;
    private static final int MAX_PENDING_ORDERS_PER_ABILITY = 32;
    private static final String UNIT_ORDER_CORRELATED = "UNIT_ORDER_CORRELATED";
    private static final float CONTROLLED_UNIT_OWNER_OBSERVATION_WINDOW_MILLIS = 30_000.0f;
    private final Map<String, ArrayDeque<PendingAbilityOrder>> pendingAbilityOrders =
        new HashMap<>();
    private final ControlledUnitOwnerTracker controlledUnitOwnerTracker =
        new ControlledUnitOwnerTracker();

    private record PendingAbilityOrder(
        int tick,
        Integer sequence,
        int slot,
        int unitEntityIndex,
        String unitRaw,
        String abilityKey,
        int orderType,
        Integer targetEntityIndex,
        String targetRaw,
        Float positionX,
        Float positionY,
        Float positionZ) {
    }

    InputStream is = null;
    OutputStream os = null;
    Writer ndjsonWriter = null;
    private GreevilsGreedVisitor greevilsGreedVisitor;
    private TrackVisitor trackVisitor;
    private ArrayList<Boolean> isPlayerStartingItemsWritten;
    int pingCount = 0;
    private ArrayList<Entry> logBuffer = new ArrayList<Entry>();
    int serverTick = 0;
    private static final int STREAM_BUFFER_BYTES = 1024 * 1024;
    private static final int NDJSON_CHAR_BUFFER_BYTES = 64 * 1024;
    private long ndjsonWriteNanos = 0L;
    private long ndjsonLineCount = 0L;

    // Draft stage variable
    boolean[] draftOrderProcessed = new boolean[24];
    int order = 1;
    boolean isDraftStartTimeProcessed = false; // flag to know if draft start time is already handled

    boolean isDotaPlusProcessed = false;
    boolean isFinalPlayerSnapshotEmitted = false;
    /** Raw replay clock of the exact Ancient destruction event. */
    Integer ancientDestructionTime = null;
    boolean ancientAnchorFromBuildingKill = false;
    /** Last complete PlayerResource frame observed at an integer game second. */
    List<Entry> latestPlayerResourceFrame = List.of();
    Integer latestPlayerResourceFrameTime = null;
    /** Best complete frame inside [Ancient destruction, Ancient destruction + 1]. */
    List<Entry> finalPlayerSnapshotCandidate = List.of();
    Integer finalPlayerSnapshotCandidateTime = null;
    /** Latest per-slot hero inventory (0-5 inventory, 6-8 backpack, 9-14 stash, 15 TP, 16 neutral),
     *  refreshed each interval; emitted as final_item events at ancient destruction. */
    Map<Integer, List<Item>> latestHeroInventory = new HashMap<>();
    /** Last emitted inventory signature per slot; INVENTORY_SNAPSHOT only emits on change. */
    Map<Integer, String> lastInventorySnapshotSignatures = new HashMap<>();

    // Variables to track pause timings
    boolean wasPaused = false;
    int pauseStartTime = 0;
    int pauseStartGameTime = 0;

    boolean doBlob = false;
    List<Entry> finalList = new ArrayList<Entry>();

    public Parse(InputStream input, OutputStream output, boolean blob) throws IOException {
        long parseStartedNanos = System.nanoTime();
        greevilsGreedVisitor = new GreevilsGreedVisitor(name_to_slot);
        trackVisitor = new TrackVisitor();

        is = input;
        // HttpExchange otherwise turns every NDJSON line into a separate socket
        // write. A bounded buffer preserves streaming/backpressure while cutting
        // tens of thousands of tiny writes per replay.
        os = new BufferedOutputStream(output, STREAM_BUFFER_BYTES);
        doBlob = blob;
        if (!doBlob) {
            // Serialize directly into the response stream. Building a String and
            // then a byte[] for every line adds two large temporary allocations
            // across a typical 170k-line replay.
            ndjsonWriter = new BufferedWriter(
                new OutputStreamWriter(os, StandardCharsets.UTF_8),
                NDJSON_CHAR_BUFFER_BYTES);
        }
        isPlayerStartingItemsWritten = new ArrayList<>(Arrays.asList(new Boolean[numPlayers]));
        Collections.fill(isPlayerStartingItemsWritten, Boolean.FALSE);
        long runnerStartedNanos = System.nanoTime();
        SimpleRunner runner = new SimpleRunner(new InputStreamSource(is));
        // 上游默认按 ENTITY_FILTER 只留英雄/物品/技能/守卫等实体；我们的信使、小兵、指令归属和镜头坐标依赖其余实体，所以默认关闭。
        if ("true".equals(System.getProperty("opendota.entityFilter"))) {
            runner.withEntityFilter(ENTITY_FILTER);
        }
        runner.runWith(this);
        long runnerFinishedNanos = System.nanoTime();
        // A replay may end at the Ancient second. In that case there is no
        // later tick to flush the valid same-second frame, so flush once after
        // parsing before serializing the final NDJSON list.
        flushFinalPlayerSnapshots();
        for (Entry e : unitStates.finish()) output(e);
        if (doBlob) {
            if (!epilogue) {
                throw new RuntimeException("no epilogue");
            }
            os.write(g.toJson(new CreateParsedDataBlob().createParsedDataBlob(this.finalList))
                .getBytes(StandardCharsets.UTF_8));
        } else {
            ndjsonWriter.flush();
        }
        os.flush();
        long parseFinishedNanos = System.nanoTime();
        if (!doBlob) {
            long runnerNanos = runnerFinishedNanos - runnerStartedNanos;
            long nonOutputRunnerNanos = Math.max(0L, runnerNanos - ndjsonWriteNanos);
            System.err.format(
                "parse-profile: totalMs=%d runnerMs=%d ndjsonWriteMs=%d "
                    + "nonOutputRunnerMs=%d lines=%d%n",
                nanosToMillis(parseFinishedNanos - parseStartedNanos),
                nanosToMillis(runnerNanos),
                nanosToMillis(ndjsonWriteNanos),
                nanosToMillis(nonOutputRunnerNanos),
                ndjsonLineCount);
        }
    }

    private static long nanosToMillis(long nanos) {
        return java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(nanos);
    }

    public void output(Entry e) {
        if (!epilogue && gameStartTime == 0 && logBuffer != null) {
            logBuffer.add(e);
        } else {
            e.time -= gameStartTime;
            if (e.fine_time != null) e.fine_time -= gameStartTime;
            if (doBlob) {
                finalList.add(e);
            } else {
                long writeStartedNanos = System.nanoTime();
                try {
                    g.toJson(e, ndjsonWriter);
                    ndjsonWriter.write('\n');
                } catch (IOException ex) {
                    throw new UncheckedIOException("failed to stream parser NDJSON", ex);
                } finally {
                    ndjsonWriteNanos += System.nanoTime() - writeStartedNanos;
                    ndjsonLineCount++;
                }
            }
        }
    }

    public void flushLogBuffer() {
        if (logBuffer == null) {
            return;
        }
        for (Entry e : logBuffer) {
            output(e);
        }
        logBuffer = null;
    }

    // @OnMessage(GeneratedMessage.class)
    public void onMessage(Context ctx, GeneratedMessage message) {
        System.err.println(message.getClass().getName());
        System.out.println(message.toString());
    }

    /*
     * @OnMessage(DotaUserMessages.CDOTAUserMsg_SpectatorPlayerClick.class)
     * public void onSpectatorPlayerClick(Context ctx,
     * DotaUserMessages.CDOTAUserMsg_SpectatorPlayerClick message){
     * Entry entry = new Entry(time);
     * entry.type = "clicks";
     * //need to get the entity by index
     * entry.key = String.valueOf(message.getOrderType());
     * 
     * Entity e =
     * ctx.getProcessor(Entities.class).getByIndex(message.getEntindex());
     * entry.x = getEntityProperty(e, "m_iCursor.0000", null);
     * entry.y = getEntityProperty(e, "m_iCursor.0001", null);
     * entry.slot = getEntityProperty(e, "m_iPlayerID", null);
     * //theres also target_index
     * output(entry);
     * }
     */

    @OnMessage(CMsgDOTAMatch.class)
    public void onDotaMatch(Context ctx, CMsgDOTAMatch message) {
        // TODO could use this for match overview data for uploads
        // System.err.println(message);
    }

    public Integer getPlayerSlotFromEntity(Context ctx, Entity e) {
        if (e == null)
            return null;
        Integer slot = getEntityProperty(e, "m_nPlayerID", null);
        // Sentry wards still use pre 7.31 property for storing new ID
        if (slot == null) {
            slot = getEntityProperty(e, "m_iPlayerID", null);
        }
        if (slot == null) {
            slot = getEntityProperty(e, "m_iPlayerOwnerID", null);
        }
        if (slot != null) {
            slot /= 2;
        }
        return slot;
    }

    @UsesStringTable("EntityNames")
    @UsesEntities
    @OnMessage(CDOTAUserMsg_SpectatorPlayerUnitOrders.class)
    public void onSpectatorPlayerUnitOrders(Context ctx, CDOTAUserMsg_SpectatorPlayerUnitOrders message) {
        Entry entry = new Entry(time);
        entry.type = "actions";
        // the entindex points to a CDOTAPlayer. This is probably the player that gave
        // the order.
        Entity e = ctx.getProcessor(Entities.class).getByIndex(message.getEntindex());
        entry.slot = getPlayerSlotFromEntity(ctx, e);
        // Integer handle = (Integer)getEntityProperty(e, "m_hAssignedHero", null);
        // Entity h = ctx.getProcessor(Entities.class).getByHandle(handle);
        // System.err.println(h.getDtClass().getDtName());
        // break actions into types?
        entry.key = String.valueOf(message.getOrderType());
        rememberObservedUnitControllers(ctx, message, entry.slot);
        rememberPendingAbilityOrder(ctx, message, entry.slot);
        // System.err.println(message);
        output(entry);
        outputIntentOrder(ctx, message, e);
    }

    // ---------- 意图层（G2 阶段 9 T9.10）：每条玩家指令带镜头、光标；每 0.5 秒每人一行镜头 ----------
    static final int INTENT_CAMERA_TICKS = 15;   // 0.5 秒（30 tick/秒）
    int lastIntentCameraTick = -1_000_000;

    /** 亚秒级时间，口径同 time：暂停中用暂停开始 tick，减去累计暂停 tick。 */
    private Float intentTime(Entities entities) {
        Entity grp = entities.stream().filter(skadistats.clarity.processor.entities.Entities.byDtName("CDOTAGamerulesProxy")).findFirst().orElse(null);
        if (grp == null) return null;
        Boolean paused = getEntityProperty(grp, "m_pGameRules.m_bGamePaused", null);
        Integer pauseStart = getEntityProperty(grp, "m_pGameRules.m_nPauseStartTick", null);
        Integer pausedTicks = getEntityProperty(grp, "m_pGameRules.m_nTotalPausedTicks", null);
        int tick = Boolean.TRUE.equals(paused) && pauseStart != null ? pauseStart : serverTick;
        return (tick - (pausedTicks == null ? 0 : pausedTicks)) / 30f;
    }

    private static Float worldX(Parse p, Entity e) { return worldAxis(p, e, "X"); }
    private static Float worldY(Parse p, Entity e) { return worldAxis(p, e, "Y"); }
    private static Float worldAxis(Parse p, Entity e, String axis) {
        if (e == null) return null;
        Integer cell = p.getEntityProperty(e, "CBodyComponent.m_cell" + axis, null);
        Float vec = p.getEntityProperty(e, "CBodyComponent.m_vec" + axis, null);
        return cell == null || vec == null ? null : (cell - 128) * 128 + vec;
    }

    /** 真人玩家控制器：玩家 ID 为偶数 0–18；奇数是观战/转播。 */
    private Integer intentPlayerSlot(Entity controller) {
        Integer id = getEntityProperty(controller, "m_nPlayerID", null);
        if (id == null) id = getEntityProperty(controller, "m_iPlayerID", null);
        return id == null || id < 0 || id % 2 != 0 || id > 18 ? null : id / 2;
    }

    private Entity handleEntity(Entities entities, Integer handle) {
        return handle == null ? null : getEntityByIndex(entities, handle & 0x3FFF);
    }

    private static String dtName(Entity e) { return e == null ? null : e.getDtClass().getDtName(); }

    private void outputIntentOrder(Context ctx, CDOTAUserMsg_SpectatorPlayerUnitOrders message, Entity controller) {
        Entities entities = ctx.getProcessor(Entities.class);
        Integer slot = intentPlayerSlot(controller);
        if (slot == null && message.getUnitsCount() > 0) {
            slot = intentPlayerSlot(getEntityByIndex(entities, message.getUnits(0)));
        }
        Float t = intentTime(entities);
        if (slot == null || t == null) return;
        Entry entry = new Entry(time);
        entry.type = "intent_order";
        entry.slot = slot;
        entry.fine_time = t;
        entry.order_type = message.getOrderType();
        entry.order_queue = message.getQueue();
        if (message.getUnitsCount() > 0) entry.order_unit = dtName(getEntityByIndex(entities, message.getUnits(0)));
        if (message.hasTargetIndex() && message.getTargetIndex() >= 0) {
            Entity target = getEntityByIndex(entities, message.getTargetIndex());
            entry.order_target = dtName(target);
            entry.order_target_slot = intentPlayerSlot(target);
        }
        if (message.hasAbilityId() && message.getAbilityId() >= 0) {
            entry.order_ability = dtName(getEntityByIndex(entities, message.getAbilityId()));
        }
        if (message.hasPosition()) {
            entry.order_x = message.getPosition().getX();
            entry.order_y = message.getPosition().getY();
        }
        Entity pawn = handleEntity(entities, getEntityProperty(controller, "m_hPawn", null));
        entry.cam_x = worldX(this, pawn);
        entry.cam_y = worldY(this, pawn);
        entry.cursor_x = getEntityProperty(controller, "m_iCursor.0000", null);
        entry.cursor_y = getEntityProperty(controller, "m_iCursor.0001", null);
        output(entry);
    }

    @UsesEntities
    @OnTickEnd
    public void onIntentCameraTick(Context ctx, boolean synthetic) {
        Entities entities = ctx.getProcessor(Entities.class);
        Float t = intentTime(entities);
        if (t == null) return;
        int gameTick = Math.round(t * 30);
        if (gameTick - lastIntentCameraTick < INTENT_CAMERA_TICKS && gameTick >= lastIntentCameraTick) return;
        lastIntentCameraTick = gameTick;
        Iterator<Entity> controllers = entities.stream().filter(skadistats.clarity.processor.entities.Entities.byDtName("CDOTAPlayerController")).iterator();
        while (controllers.hasNext()) {
            Entity c = controllers.next();
            Integer slot = intentPlayerSlot(c);
            if (slot == null) continue;
            Entity pawn = handleEntity(entities, getEntityProperty(c, "m_hPawn", null));
            Entity hero = handleEntity(entities, getEntityProperty(c, "m_hAssignedHero", null));
            Entry entry = new Entry(tickTime);
            entry.type = "intent_camera";
            entry.slot = slot;
            entry.fine_time = t;
            entry.cam_x = worldX(this, pawn);
            entry.cam_y = worldY(this, pawn);
            entry.hero_x = worldX(this, hero);
            entry.hero_y = worldY(this, hero);
            entry.cursor_x = getEntityProperty(c, "m_iCursor.0000", null);
            entry.cursor_y = getEntityProperty(c, "m_iCursor.0001", null);
            output(entry);
        }
    }

    private void rememberObservedUnitControllers(
            Context ctx,
            CDOTAUserMsg_SpectatorPlayerUnitOrders message,
            Integer playerSlot) {
        if (playerSlot == null || playerSlot < 0 || playerSlot >= numPlayers
                || message.getUnitsCount() < 1) {
            return;
        }
        Entities entities = ctx.getProcessor(Entities.class);
        for (int unitIndex = 0; unitIndex < message.getUnitsCount(); unitIndex++) {
            int entityIndex = message.getUnits(unitIndex);
            String unitRaw = normalizeHeroName(getEntityName(
                ctx, getEntityByIndex(entities, entityIndex)));
            controlledUnitOwnerTracker.observe(
                ctx.getTick(), playerSlot, entityIndex, unitRaw);
        }
    }

    /**
     * Preserve exact player/unit/ability provenance from the replay order
     * message. An order is only a candidate here: it becomes a successful cast
     * fact later, when the combat log emits the same ability.
     */
    private void rememberPendingAbilityOrder(
            Context ctx,
            CDOTAUserMsg_SpectatorPlayerUnitOrders message,
            Integer playerSlot) {
        if (playerSlot == null || playerSlot < 0 || playerSlot >= numPlayers
                || !message.hasAbilityId() || message.getAbilityId() < 0
                || message.getUnitsCount() < 1) {
            return;
        }

        Entities entities = ctx.getProcessor(Entities.class);
        Entity abilityEntity = getEntityByIndex(entities, message.getAbilityId());
        String abilityKey = getEntityName(ctx, abilityEntity);
        if (abilityKey == null || abilityKey.isBlank()) {
            return;
        }

        Integer targetEntityIndex =
            message.hasTargetIndex() && message.getTargetIndex() >= 0
                ? message.getTargetIndex()
                : null;
        String targetRaw = targetEntityIndex == null
            ? null
            : normalizeHeroName(getEntityName(
                ctx, getEntityByIndex(entities, targetEntityIndex)));
        Float positionX = null;
        Float positionY = null;
        Float positionZ = null;
        if (message.hasPosition()) {
            var position = message.getPosition();
            positionX = position.hasX() ? position.getX() : null;
            positionY = position.hasY() ? position.getY() : null;
            positionZ = position.hasZ() ? position.getZ() : null;
        }

        ArrayDeque<PendingAbilityOrder> queue =
            pendingAbilityOrders.computeIfAbsent(abilityKey, ignored -> new ArrayDeque<>());
        for (int unitIndex = 0; unitIndex < message.getUnitsCount(); unitIndex++) {
            int entityIndex = message.getUnits(unitIndex);
            String unitRaw = normalizeHeroName(getEntityName(
                ctx, getEntityByIndex(entities, entityIndex)));
            if (unitRaw == null || unitRaw.isBlank()) continue;
            queue.addLast(new PendingAbilityOrder(
                ctx.getTick(),
                message.hasSequenceNumber() ? message.getSequenceNumber() : null,
                playerSlot,
                entityIndex,
                unitRaw,
                abilityKey,
                message.getOrderType(),
                targetEntityIndex,
                targetRaw,
                positionX,
                positionY,
                positionZ));
        }
        while (queue.size() > MAX_PENDING_ORDERS_PER_ABILITY) {
            queue.removeFirst();
        }
    }

    @OnMessage(CDOTAUserMsg_LocationPing.class)
    public void onPlayerPing(Context ctx, CDOTAUserMsg_LocationPing message) {
        pingCount += 1;
        if (pingCount > 10000) {
            return;
        }

        Entry entry = new Entry(time);
        entry.type = "pings";
        entry.slot = message.getPlayerId();
        /*
         * System.err.println(message);
         * player_id: 7
         * location_ping {
         * x: 5871
         * y: 6508
         * target: -1
         * direct_ping: false
         * type: 0
         * }
         */
        // we could get the ping coordinates/type if we cared
        // entry.key = String.valueOf(message.getOrderType());
        output(entry);
    }

    @OnMessage(CDOTAUserMsg_ChatEvent.class)
    public void onChatEvent(Context ctx, CDOTAUserMsg_ChatEvent message) {
        Integer player1 = message.getPlayerid1();
        Integer player2 = message.getPlayerid2();
        Integer value = message.getValue();
        String type = String.valueOf(message.getType());
        Entry entry = new Entry(time);
        entry.type = type;
        entry.player1 = player1;
        entry.player2 = player2;
        entry.value = value;
        output(entry);
    }

    // New chat event
    @OnMessage(CDOTAUserMsg_ChatMessage.class)
    public void onAllChatMessage(Context ctx, CDOTAUserMsg_ChatMessage message) {
        int type = message.getChannelType();
        Entry entry = new Entry(time);
        entry.slot = message.getSourcePlayerId();
        entry.type = (type == 11) ? "chat" : String.valueOf(type);
        entry.key = message.getMessageText();
        output(entry);
    }

    @OnMessage(CDOTAUserMsg_ChatWheel.class)
    public void onChatWheel(Context ctx, CDOTAUserMsg_ChatWheel message) {
        Entry entry = new Entry(time);
        entry.type = "chatwheel";
        entry.slot = message.getPlayerId();
        entry.key = String.valueOf(message.getChatMessageId());
        output(entry);
    }

    @OnMessage(CUserMsg_SayText2.class)
    public void onAllChatS1(Context ctx, CUserMsg_SayText2 message) {
        Entry entry = new Entry(time);
        entry.unit = String.valueOf(message.getPrefix());
        entry.key = String.valueOf(message.getText());
        entry.type = "chat";
        output(entry);
    }

    @OnMessage(CUserMessageSayText2.class)
    public void onAllChatS2(Context ctx, CUserMessageSayText2 message) {
        Entry entry = new Entry(time);
        entry.unit = String.valueOf(message.getParam1());
        entry.key = String.valueOf(message.getParam2());
        Entity e = ctx.getProcessor(Entities.class).getByIndex(message.getEntityindex());
        entry.slot = getPlayerSlotFromEntity(ctx, e);
        entry.type = "chat";
        output(entry);
    }

    @OnMessage(CDemoFileHeader.class)
    public void onFileHeader(Context ctx, CDemoFileHeader message) {
        // ADR 0004: emit file_header event so backend can route capability tags by patch version
        Entry headerEntry = new Entry();
        headerEntry.type = "file_header";
        if (message.hasGameDirectory()) {
            headerEntry.game_directory = message.getGameDirectory();
            // game_directory looks like "/opt/srcds/dota/dota_v6788/dota"
            // extract the v_num for patch lookup
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("dota_v(\\d+)")
                    .matcher(message.getGameDirectory());
            if (m.find()) {
                try {
                    headerEntry.v_num = Integer.parseInt(m.group(1));
                } catch (NumberFormatException ignored) {
                }
            }
        }
        if (message.hasBuildNum()) headerEntry.build_num = message.getBuildNum();
        if (message.hasDemoVersionGuid()) headerEntry.demo_version_guid = message.getDemoVersionGuid();
        if (message.hasNetworkProtocol()) headerEntry.network_protocol = message.getNetworkProtocol();
        if (message.hasMapName()) headerEntry.map_name = message.getMapName();
        output(headerEntry);
    }

    @OnMessage(CDemoFileInfo.class)
    public void onFileInfo(Context ctx, CDemoFileInfo message) {
        Entry cosmeticsEntry = new Entry();
        cosmeticsEntry.type = "cosmetics";
        cosmeticsEntry.key = new Gson().toJson(cosmeticsMap);
        output(cosmeticsEntry);

        // Dota plus hero levels
        Entry dotaPlusEntry = new Entry();
        dotaPlusEntry.type = "dotaplus";
        dotaPlusEntry.key = new Gson().toJson(dotaplusxpMap);
        output(dotaPlusEntry);

        // emit epilogue event to mark finish
        Entry epilogueEntry = new Entry();
        epilogueEntry.type = "epilogue";
        epilogueEntry.key = new Gson().toJson(message);
        output(epilogueEntry);
        epilogue = true;
        // Some replays don't have a game start time and we never flush, so just do it now
        flushLogBuffer();
    }

    // assists_log reads the assist and death counters on every tick, not once a
    // second with the intervals: an assist is credited on the exact tick the death
    // it belongs to is counted, which is what lets the two be paired
    private Integer[] lastAssists = new Integer[numPlayers];
    private Integer[] lastDeaths = new Integer[numPlayers];

    // read on every tick, so the field paths are resolved once per player
    private FieldPath[] assistsPaths;
    private FieldPath[] deathsPaths;

    private void trackAssistCounters(Context ctx, Entity pr) {
        if (assistsPaths == null) {
            assistsPaths = new FieldPath[numPlayers];
            deathsPaths = new FieldPath[numPlayers];
            for (int i = 0; i < numPlayers; i++) {
                assistsPaths[i] = fieldPath(pr, indexedName("m_vecPlayerTeamData.%i.m_iAssists", validIndices[i]));
                deathsPaths[i] = fieldPath(pr, indexedName("m_vecPlayerTeamData.%i.m_iDeaths", validIndices[i]));
            }
        }
        for (int i = 0; i < numPlayers; i++) {
            try {
                Integer assists = assistsPaths[i] == null ? null : pr.getPropertyForFieldPath(assistsPaths[i]);
                Integer deaths = deathsPaths[i] == null ? null : pr.getPropertyForFieldPath(deathsPaths[i]);
                emitCounterIncrease("assist_tick", i, assists, lastAssists, ctx.getTick());
                emitCounterIncrease("death_tick", i, deaths, lastDeaths, ctx.getTick());
            } catch (Exception e) {
                // a player index the resource doesn't carry
            }
        }
    }

    private void emitCounterIncrease(String type, int slot, Integer value, Integer[] last, int tick) {
        if (value == null) {
            return;
        }
        Integer prev = last[slot];
        last[slot] = value;
        if (prev != null && value > prev) {
            Entry entry = new Entry(time);
            entry.type = type;
            entry.slot = slot;
            entry.value = value - prev;
            entry.tick = tick;
            output(entry);
        }
    }

    // the players the game lists on a hero death, as slots. Not the full assist
    // credit (it can leave assisters out), but everyone on it other than the
    // killer did get the assist, which settles two deaths on the same tick
    private List<Integer> assistSlots(CombatLogEntry cle) {
        try {
            List<Integer> slots = new ArrayList<>();
            for (Object id : cle.getAssistPlayers()) {
                int playerId = ((Number) id).intValue();
                for (int i = 0; i < numPlayers; i++) {
                    if (validIndices[i] == playerId) {
                        slots.add(i);
                    }
                }
            }
            return slots.isEmpty() ? null : slots;
        } catch (Exception e) {
            // older replays don't carry the list
            return null;
        }
    }

    @OnCombatLogEntry
    public void onCombatLogEntry(Context ctx, CombatLogEntry cle) {
        try {
            time = Math.round(cle.getTimestamp());
            // create a new entry
            Entry combatLogEntry = new Entry(time);
            combatLogEntry.type = cle.getType().name();
            // translate the fields using string tables if necessary (get*Name methods)
            combatLogEntry.attackername = normalizeHeroName(cle.getAttackerName());
            combatLogEntry.targetname = normalizeHeroName(cle.getTargetName());
            combatLogEntry.sourcename = normalizeHeroName(cle.getDamageSourceName());
            combatLogEntry.targetsourcename = normalizeHeroName(cle.getTargetSourceName());
            combatLogEntry.inflictor = cle.getInflictorName();
            combatLogEntry.attackerhero = cle.isAttackerHero();
            if (cle.getType() == DOTA_COMBATLOG_TYPES.DOTA_COMBATLOG_DEATH && cle.isTargetHero()) {
                combatLogEntry.tick = ctx.getTick();
                combatLogEntry.assist_slots = assistSlots(cle);
            }
            combatLogEntry.targethero = cle.isTargetHero();
            combatLogEntry.attackerillusion = cle.isAttackerIllusion();
            combatLogEntry.targetillusion = cle.isTargetIllusion();
            if (cle.hasAttackerTeam()) {
                combatLogEntry.attackerteam = cle.getAttackerTeam();
            }
            if (cle.hasTargetTeam()) {
                combatLogEntry.targetteam = cle.getTargetTeam();
            }
            if (cle.hasInflictorIsStolenAbility()) {
                combatLogEntry.inflictor_is_stolen_ability =
                    cle.isInflictorIsStolenAbility();
            }
            if (cle.getType() == DOTA_COMBATLOG_TYPES.DOTA_COMBATLOG_ABILITY
                    || cle.getType() == DOTA_COMBATLOG_TYPES.DOTA_COMBATLOG_ITEM) {
                boolean exactOrderObserved =
                    attachUnitOrderActorProvenance(ctx, combatLogEntry);
                if (ControlledUnitOwnerTracker.shouldResolveFallback(
                        exactOrderObserved)) {
                    attachRecentUniqueController(ctx, combatLogEntry);
                }
                // visibility 是成对编码的 block：任一侧有 presence 时，同时写出两侧。
                VisibilityPair visibility = normalizeVisibilityPair(
                        cle.hasVisibleRadiant(),
                        cle.isVisibleRadiant(),
                        cle.hasVisibleDire(),
                        cle.isVisibleDire());
                combatLogEntry.visible_radiant = visibility.radiant();
                combatLogEntry.visible_dire = visibility.dire();
            }
            combatLogEntry.value = cle.getValue();
            float stunDuration = cle.getStunDuration();
            if (stunDuration > 0) {
                combatLogEntry.stun_duration = stunDuration;
            }
            float slowDuration = cle.getSlowDuration();
            if (slowDuration > 0) {
                combatLogEntry.slow_duration = slowDuration;
            }
            // value may be out of bounds in string table, we can only get valuename if a
            // purchase (type 11)
            if (cle.getType() == DOTA_COMBATLOG_TYPES.DOTA_COMBATLOG_PURCHASE) {
                combatLogEntry.valuename = cle.getValueName();
            } else if (cle.getType() == DOTA_COMBATLOG_TYPES.DOTA_COMBATLOG_GOLD) {
                combatLogEntry.gold_reason = cle.getGoldReason();
            } else if (cle.getType() == DOTA_COMBATLOG_TYPES.DOTA_COMBATLOG_XP) {
                combatLogEntry.xp_reason = cle.getXpReason();
            }

            combatLogEntry.greevils_greed_stack = greevilsGreedVisitor.visit(time, cle);
            TrackStatus trackStatus = trackVisitor.visit(time, cle);
            if (trackStatus != null) {
                combatLogEntry.tracked_death = trackStatus.tracked;
                combatLogEntry.tracked_sourcename = trackStatus.inflictor;
            }
            observeAncientDestruction(combatLogEntry);
            if (combatLogEntry.type.equals("DOTA_COMBATLOG_GAME_STATE") && combatLogEntry.value == 6) {
                postGame = true;
            }
            if (combatLogEntry.type.equals("DOTA_COMBATLOG_GAME_STATE") && combatLogEntry.value == 5) {
                // See alternative gameStartTime from grp
                if (gameStartTime == 0) {
                    gameStartTime = combatLogEntry.time;
                    flushLogBuffer();
                }
            }
            if (cle.getType().ordinal() <= 19) {
                output(combatLogEntry);
            }
        } catch (Exception e) {
            System.err.println(e);
            System.err.println(cle);
        }
    }

    @OnEntityEntered
    public void onEntityEntered(Context ctx, Entity e) {
        String entityName = e.getDtClass().getDtName();

        if (entityName.equals("CDOTAWearableItem")) {
            Integer accountId = getEntityProperty(e, "m_iAccountID", null);
            Integer itemDefinitionIndex = getEntityProperty(e, "m_iItemDefinitionIndex", null);
            // System.err.format("%s,%s\n", accountId, itemDefinitionIndex);
            if (accountId > 0) {
                // Get the owner (a hero entity)
                Long accountId64 = 76561197960265728L + accountId;
                Integer playerSlot = steamid_to_playerslot.get(accountId64);
                cosmeticsMap.put(itemDefinitionIndex, playerSlot);
            }
        } else if (entityName.startsWith("CDOTA_Item_Tier") && entityName.endsWith("Token")) {
            Entry entry = new Entry(time);
            entry.type = "neutral_token";
            entry.slot = getPlayerSlotFromEntity(ctx, e);
            entry.key = entityName.substring("CDOTA_Item_".length()); // Tier1Token
            output(entry);
        } else if (entityName.startsWith("CDOTA_Item_")) {
            Boolean isNeutralActiveDrop = getEntityProperty(e, "m_bIsNeutralActiveDrop", null);
            Boolean isNeutralPassiveDrop = getEntityProperty(e, "m_bIsNeutralPassiveDrop", null);
            Integer neutralDropTeam = getEntityProperty(e, "m_nNeutralDropTeam", null);
            if ((neutralDropTeam != null && neutralDropTeam != 0) && ((isNeutralActiveDrop != null && isNeutralActiveDrop) || (isNeutralPassiveDrop != null && isNeutralPassiveDrop == true))) {
                Entry entry = new Entry(time);
                entry.type = "neutral_item_history";
                entry.slot = getPlayerSlotFromEntity(ctx, e);
                entry.key = entityName.substring("CDOTA_Item_".length());
                entry.isNeutralActiveDrop = isNeutralActiveDrop;
                entry.isNeutralPassiveDrop = isNeutralPassiveDrop;
                // System.out.println(new Gson().toJson(entry));
                output(entry);
            }
        }
    }

    @OnMessage(CNETMsg_Tick.class)
    public void onMessage(CNETMsg_Tick message) {
        serverTick = message.getTick();
    }

    /** 英雄引擎状态区间，整局读完后一次输出（见 UnitStateTracker）。 */
    final UnitStateTracker unitStates = new UnitStateTracker();

    @UsesEntities
    @OnTickEnd
    public void onUnitStateTick(Context ctx, boolean synthetic) {
        unitStates.tick(ctx, synthetic, serverTick);
    }

    @UsesStringTable("EntityNames")
    @UsesEntities
    @OnTickStart
    public void onTickStart(Context ctx, boolean synthetic) {
        /*
         * Iterator<Entity> cosmetics =
         * ctx.getProcessor(Entities.class).getAllByDtName("CDOTAWearableItem");
         * while ( cosmetics.hasNext() )
         * {
         * Entity e = cosmetics.next();
         * Integer accountId = getEntityProperty(e, "m_iAccountID", null);
         * Integer itemDefinitionIndex = getEntityProperty(e, "m_iItemDefinitionIndex",
         * null);
         * if (itemDefinitionIndex == 7559)
         * {
         * System.err.format("%s,%s\n", accountId, itemDefinitionIndex);
         * }
         * }
         */

        // TODO check engine to decide whether to use s1 or s2 entities
        // ctx.getEngineType()

        // s1 DT_DOTAGameRulesProxy
        Entity grp = gameRulesProxy;
        Entity pr = playerResource;
        Entity dData = dataDire;
        Entity rData = dataRadiant;
        if (pr != null && init) {
            trackAssistCounters(ctx, pr);
        }

        // Create draftStage variable
        Integer draftStage = getEntityProperty(grp, "m_pGameRules.m_nGameState", null);

        if (grp != null) {
            // System.err.println(grp);
            // dota_gamerules_data.m_iGameMode = 22
            // dota_gamerules_data.m_unMatchID64 = 1193091757
            Float oldTime = getEntityProperty(grp, "m_pGameRules.m_fGameTime", null);
            if (oldTime == null) {
                // 7.32e on, need to calculate time manually
                boolean isPaused = getEntityProperty(grp, "m_pGameRules.m_bGamePaused", null);
                int timeTick = isPaused ? getEntityProperty(grp, "m_pGameRules.m_nPauseStartTick", null) : serverTick;
                int pausedTicks = getEntityProperty(grp, "m_pGameRules.m_nTotalPausedTicks", null);
                time = Math.round((float) (timeTick - pausedTicks) / 30);
                tickTime = time;

                // Tracking game pauses
                if (isPaused && !wasPaused) {
                    // Game just got paused
                    pauseStartTime = timeTick;
                    pauseStartGameTime = time;
                    wasPaused = true;
                } else if (!isPaused && wasPaused) {
                    // Game just got unpaused
                    int pauseDuration = Math.round((float) (timeTick - pauseStartTime) / 30);
                    if (pauseDuration > 0) {
                        Entry pauseEntry = new Entry(pauseStartGameTime);
                        pauseEntry.type = "game_paused";
                        pauseEntry.key = "pause_duration";
                        pauseEntry.value = pauseDuration;
                        output(pauseEntry);
                    }
                    wasPaused = false;
                }

            } else {
                time = Math.round(oldTime);
                tickTime = time;
            }
            // alternate to combat log for getting game zero time (looks like this is set at
            // the same time as the game start, so it's not any better for streaming)
            // Some replays don't have the combat log event for some reason so also do this
            // here
            int currGameStartTime = Math.round((float) requireProperty(grp, "m_pGameRules.m_flGameStartTime"));
            if (gameStartTime == 0 && currGameStartTime != 0) {
                gameStartTime = currGameStartTime;
                flushLogBuffer();
            }
            if (draftStage == 2) {

                // determine the time the draftings start
                if (!isDraftStartTimeProcessed) {
                    Long iPlayerIDsInControl = getEntityProperty(grp, "m_pGameRules.m_iPlayerIDsInControl", null);
                    boolean isDraftStarted = iPlayerIDsInControl.compareTo(Long.valueOf(0)) != 0;
                    if (isDraftStarted) {
                        Entry draftStartEntry = new Entry(time);
                        draftStartEntry.type = "draft_start";
                        output(draftStartEntry);
                        isDraftStartTimeProcessed = true;
                    }
                }

                // Picks and ban are not in order due to draft change rules changes between
                // patches
                // Need to listen for the picks and ban to change
                int[] draftHeroes = new int[24];
                draftHeroes[0] = getEntityProperty(grp, "m_pGameRules.m_BannedHeroes.0000", null);
                draftHeroes[1] = getEntityProperty(grp, "m_pGameRules.m_BannedHeroes.0001", null);
                draftHeroes[2] = getEntityProperty(grp, "m_pGameRules.m_BannedHeroes.0002", null);
                draftHeroes[3] = getEntityProperty(grp, "m_pGameRules.m_BannedHeroes.0003", null);
                draftHeroes[4] = getEntityProperty(grp, "m_pGameRules.m_BannedHeroes.0004", null);
                draftHeroes[5] = getEntityProperty(grp, "m_pGameRules.m_BannedHeroes.0005", null);
                draftHeroes[6] = getEntityProperty(grp, "m_pGameRules.m_BannedHeroes.0006", null);
                draftHeroes[7] = getEntityProperty(grp, "m_pGameRules.m_BannedHeroes.0007", null);
                draftHeroes[8] = getEntityProperty(grp, "m_pGameRules.m_BannedHeroes.0008", null);
                draftHeroes[9] = getEntityProperty(grp, "m_pGameRules.m_BannedHeroes.0009", null);
                // Apparently Drafts go to 6 bans now, but have returns of null
                draftHeroes[10] = getEntityProperty(grp, "m_pGameRules.m_BannedHeroes.0010", null) == null ? 0
                        : getEntityProperty(grp, "m_pGameRules.m_BannedHeroes.0010", null);
                draftHeroes[11] = getEntityProperty(grp, "m_pGameRules.m_BannedHeroes.0011", null) == null ? 0
                        : getEntityProperty(grp, "m_pGameRules.m_BannedHeroes.0011", null);
                draftHeroes[12] = getEntityProperty(grp, "m_pGameRules.m_BannedHeroes.0012", null) == null ? 0
                        : getEntityProperty(grp, "m_pGameRules.m_BannedHeroes.0012", null);
                draftHeroes[13] = getEntityProperty(grp, "m_pGameRules.m_BannedHeroes.0013", null) == null ? 0
                        : getEntityProperty(grp, "m_pGameRules.m_BannedHeroes.0013", null);
                draftHeroes[14] = getEntityProperty(grp, "m_pGameRules.m_SelectedHeroes.0000", null);
                draftHeroes[15] = getEntityProperty(grp, "m_pGameRules.m_SelectedHeroes.0001", null);
                draftHeroes[16] = getEntityProperty(grp, "m_pGameRules.m_SelectedHeroes.0002", null);
                draftHeroes[17] = getEntityProperty(grp, "m_pGameRules.m_SelectedHeroes.0003", null);
                draftHeroes[18] = getEntityProperty(grp, "m_pGameRules.m_SelectedHeroes.0004", null);
                draftHeroes[19] = getEntityProperty(grp, "m_pGameRules.m_SelectedHeroes.0005", null);
                draftHeroes[20] = getEntityProperty(grp, "m_pGameRules.m_SelectedHeroes.0006", null);
                draftHeroes[21] = getEntityProperty(grp, "m_pGameRules.m_SelectedHeroes.0007", null);
                draftHeroes[22] = getEntityProperty(grp, "m_pGameRules.m_SelectedHeroes.0008", null);
                draftHeroes[23] = getEntityProperty(grp, "m_pGameRules.m_SelectedHeroes.0009", null);
                // Once a pick or ban happens grab the time and extra time remaining for both
                // teams
                for (int i = 0; i < draftHeroes.length; i++) {
                    if (draftHeroes[i] > 0 && draftOrderProcessed[i] == false) {
                        // used to check for new bans and picks
                        draftOrderProcessed[i] = true;
                        Entry draftTimingsEntry = new Entry(time);
                        draftTimingsEntry.type = "draft_timings";
                        draftTimingsEntry.draft_order = order;
                        order = order + 1;
                        draftTimingsEntry.pick = i >= 14;
                        draftTimingsEntry.hero_id = draftHeroes[i];
                        draftTimingsEntry.draft_active_team = getEntityProperty(grp, "m_pGameRules.m_iActiveTeam",
                                null);
                        draftTimingsEntry.draft_extime0 = Math
                                .round((float) getEntityProperty(grp, "m_pGameRules.m_fExtraTimeRemaining.0000", null));
                        draftTimingsEntry.draft_extime1 = Math
                                .round((float) getEntityProperty(grp, "m_pGameRules.m_fExtraTimeRemaining.0001", null));
                        output(draftTimingsEntry);
                    }
                }
            }
            // initialize nextInterval value
            if (nextInterval == 0) {
                nextInterval = time;
            }
        }
        if (pr != null) {
            // Radiant coach shows up in vecPlayerTeamData as position 5
            // all the remaining dire entities are offset by 1 and so we miss reading the
            // last one and don't get data for the first dire player
            // coaches appear to be on team 1, radiant is 2 and dire is 3?
            // construct an array of valid indices to get vecPlayerTeamData from
            if (!init) {
                int added = 0;
                int i = 0;
                boolean hasWaitingForDraftPlayers = false;
                ArrayList<Entry> playerEntries = new ArrayList<Entry>();
                // according to @Decoud Valve seems to have fixed this issue and players should
                // be in first 10 slots again
                // sanity check of i to prevent infinite loop when <10 players?
                while (added < numPlayers && i < 30) {
                    try {
                        // check each m_vecPlayerData to ensure the player's team is radiant or dire
                        int playerTeam = getEntityProperty(pr, "m_vecPlayerData.%i.m_iPlayerTeam", i);
                        int teamSlot = getEntityProperty(pr, "m_vecPlayerTeamData.%i.m_iTeamSlot", i);
                        Long steamid = getEntityProperty(pr, "m_vecPlayerData.%i.m_iPlayerSteamID", i);
                        // System.err.format("%s %s %s: %s\n", i, playerTeam, teamSlot, steamid);
                        if (playerTeam == 2 || playerTeam == 3) {
                            // output the player_slot based on team and teamslot
                            Entry entry = new Entry(time);
                            entry.type = "player_slot";
                            entry.key = String.valueOf(added);
                            entry.value = (playerTeam == 2 ? 0 : 128) + teamSlot;
                            // role-queue 排队前在游戏内勾选的位置 (1=pos1 / 2=pos3 / 4=mid / 8=pos4 / 16=pos5)
                            entry.lane_selection_flags = getEntityProperty(pr, "m_vecPlayerTeamData.%i.m_eLaneSelectionFlags", i);
                            playerEntries.add(entry);
                            // add it to validIndices, add 1 to added
                            validIndices[added] = i;
                            added += 1;
                            slot_to_playerslot.put(added, entry.value);
                            steamid_to_playerslot.put(steamid, entry.value);
                        } else if (playerTeam == 14) {
                            // 7.33 player waiting to be drafted onto a team
                            hasWaitingForDraftPlayers = true;
                            break;
                        }
                    } catch (Exception e) {
                        // swallow the exception when an unexpected number of players (!=10)
                        // System.err.println(e);
                    }

                    i += 1;
                }
                if (!hasWaitingForDraftPlayers) {
                    for (int j = 0; j < playerEntries.size(); j++) {
                        output(playerEntries.get(j));
                    }
                    init = true;
                }
            }

            if (init && !postGame && time >= nextInterval) {
                // System.err.println(pr);
                for (int i = 0; i < numPlayers; i++) {
                    Integer hero = getEntityProperty(pr, "m_vecPlayerTeamData.%i.m_nSelectedHeroID", validIndices[i]);
                    int handle = getEntityProperty(pr, "m_vecPlayerTeamData.%i.m_hSelectedHero", validIndices[i]);
                    int playerTeam = getEntityProperty(pr, "m_vecPlayerData.%i.m_iPlayerTeam", validIndices[i]);
                    int teamSlot = getEntityProperty(pr, "m_vecPlayerTeamData.%i.m_iTeamSlot", validIndices[i]);

                    // facet/variant format and key location changed in 7.39, leaving this as a fallback
                    Integer variant = getEntityProperty(pr, "m_vecPlayerTeamData.%i.m_nSelectedHeroVariant", validIndices[i]);
                    Integer facet_hero_id = null;

                    // 2 is radiant, 3 is dire, 1 is other?
                    Entity dataTeam = playerTeam == 2 ? rData : dData;

                    Entry entry = new Entry(time);
                    entry.type = "interval";
                    entry.slot = i;
                    entry.repicked = getEntityProperty(pr, "m_vecPlayerTeamData.%i.m_bHasRepicked", validIndices[i]);
                    entry.randomed = getEntityProperty(pr, "m_vecPlayerTeamData.%i.m_bHasRandomed", validIndices[i]);
                    entry.pred_vict = getEntityProperty(pr, "m_vecPlayerTeamData.%i.m_bHasPredictedVictory",
                            validIndices[i]);
                    entry.firstblood_claimed = getEntityProperty(pr, "m_vecPlayerTeamData.%i.m_iFirstBloodClaimed",
                            validIndices[i]);
                    Float participation = getEntityProperty(pr,
                            "m_vecPlayerTeamData.%i.m_flTeamFightParticipation", validIndices[i]);
                    if (participation != null && participation != Float.POSITIVE_INFINITY) {
                        entry.teamfight_participation = participation;
                    }
                    entry.level = getEntityProperty(pr, "m_vecPlayerTeamData.%i.m_iLevel", validIndices[i]);
                    entry.kills = getEntityProperty(pr, "m_vecPlayerTeamData.%i.m_iKills", validIndices[i]);
                    entry.deaths = getEntityProperty(pr, "m_vecPlayerTeamData.%i.m_iDeaths", validIndices[i]);
                    entry.assists = getEntityProperty(pr, "m_vecPlayerTeamData.%i.m_iAssists", validIndices[i]);
                    entry.denies = getEntityProperty(dataTeam, "m_vecDataTeam.%i.m_iDenyCount", teamSlot);
                    entry.obs_placed = getEntityProperty(dataTeam, "m_vecDataTeam.%i.m_iObserverWardsPlaced", teamSlot);
                    entry.sen_placed = getEntityProperty(dataTeam, "m_vecDataTeam.%i.m_iSentryWardsPlaced", teamSlot);
                    entry.creeps_stacked = getEntityProperty(dataTeam, "m_vecDataTeam.%i.m_iCreepsStacked", teamSlot);
                    entry.camps_stacked = getEntityProperty(dataTeam, "m_vecDataTeam.%i.m_iCampsStacked", teamSlot);
                    entry.rune_pickups = getEntityProperty(dataTeam, "m_vecDataTeam.%i.m_iRunePickups", teamSlot);
                    entry.towers_killed = getEntityProperty(dataTeam, "m_vecDataTeam.%i.m_iTowerKills", teamSlot);
                    entry.roshans_killed = getEntityProperty(dataTeam, "m_vecDataTeam.%i.m_iRoshanKills", teamSlot);
                    entry.observers_placed = getEntityProperty(dataTeam, "m_vecDataTeam.%i.m_iObserverWardsPlaced",
                            teamSlot);
                    entry.networth = getEntityProperty(dataTeam, "m_vecDataTeam.%i.m_iNetWorth", teamSlot);
                    // the game's own hero damage counter, used for hero_damage_t instead of
                    // a sum of the combat log
                    Float heroDamage = getEntityProperty(dataTeam, "m_vecDataTeam.%i.m_flHeroDamage", teamSlot);
                    entry.hero_damage = heroDamage == null ? null : Math.round(heroDamage);
                    entry.stage = draftStage;

                    if (teamSlot >= 0) {
                        entry.gold = getEntityProperty(dataTeam, "m_vecDataTeam.%i.m_iTotalEarnedGold", teamSlot);
                        entry.lh = getEntityProperty(dataTeam, "m_vecDataTeam.%i.m_iLastHitCount", teamSlot);
                        entry.xp = getEntityProperty(dataTeam, "m_vecDataTeam.%i.m_iTotalEarnedXP", teamSlot);
                        entry.stuns = getEntityProperty(dataTeam, "m_vecDataTeam.%i.m_fStuns", teamSlot);
                        // the game's own counter, the same number as the scoreboard's tower_damage
                        Float towerDamage = getEntityProperty(dataTeam, "m_vecDataTeam.%i.m_flTowerDamage", teamSlot);
                        entry.tower_damage = towerDamage == null ? null : Math.round(towerDamage);
                    }

                    // TODO: gem, rapier time?
                    // need to dump inventory items for each player and possibly keep track of item
                    // entity handles

                    // get the player's hero entity
                    Entity e = ctx.getProcessor(Entities.class).getByHandle(handle);
                    // get the hero's coordinates
                    if (e != null) {
                        // System.err.println(e);
                        //CBodyComponent.m_cell[XY] * 128 + CBodyComponent.m_vec[XY]
                        Integer cx = getEntityProperty(e, "CBodyComponent.m_cellX", null);
                        Integer cy = getEntityProperty(e, "CBodyComponent.m_cellY", null);

                        Float vx = getEntityProperty(e, "CBodyComponent.m_vecX", null);
                        Float vy = getEntityProperty(e, "CBodyComponent.m_vecY", null);
                        
                        if (cx != null && cy != null) {
                            entry.x = getPreciseLocation(cx,vx);
                            entry.y = getPreciseLocation(cy,vy);
                        }

                        // post-7.39 format for facets is a 128bit number, where last 32 bits represent the variant
                        // and the first 32 bits represent the hero id, which acts as the source for the facet
                        // (same as hero_id in all cases, except ability draft)
                        // 0xHHHH00000000VVVV
                        Long facet_key = getEntityProperty(e, "m_iHeroFacetKey", null);
                        if (facet_key != null) {
                            facet_hero_id = (int) (facet_key >> (4 * 8));
                            variant = (int) (facet_key & 0xFF);
                        }

                        // System.err.format("%s, %s\n", entry.x, entry.y);
                        // get the hero's entity name, ex: CDOTA_Hero_Zuus
                        entry.unit = e.getDtClass().getDtName();
                        entry.hero_id = hero;
                        entry.variant = variant;
                        entry.facet_hero_id = facet_hero_id;
                        entry.life_state = getEntityProperty(e, "m_lifeState", null);

                        // ADR 0004: deep fact fields for JudgmentCard analysis
                        entry.hp = getEntityProperty(e, "m_iHealth", null);
                        entry.max_hp = getEntityProperty(e, "m_iMaxHealth", null);
                        Float curMana = getEntityProperty(e, "m_flMana", null);
                        Float maxMana = getEntityProperty(e, "m_flMaxMana", null);
                        if (curMana != null) entry.mp = Math.round(curMana);
                        if (maxMana != null) entry.max_mp = Math.round(maxMana);
                        // facing: CBodyComponent.m_angRotation 是向量 [pitch, yaw, roll]
                        // 不能走 getFieldPathForName（向量不是分量），直接用 e.getProperty
                        try {
                            Object rotObj = e.getProperty("CBodyComponent.m_angRotation");
                            if (rotObj instanceof List) {
                                List<?> rotList = (List<?>) rotObj;
                                if (rotList.size() > 1 && rotList.get(1) instanceof Number) {
                                    entry.facing = ((Number) rotList.get(1)).floatValue();
                                }
                            } else if (rotObj != null) {
                                // fallback: parse from toString e.g., "[0.0, 45.0, 0.0]"
                                String s = rotObj.toString().replaceAll("[\\[\\]]", "");
                                String[] parts = s.split(",\\s*");
                                if (parts.length > 1) {
                                    entry.facing = Float.parseFloat(parts[1]);
                                }
                            }
                        } catch (Exception ignored) { }
                        // reliable / unreliable gold split — 在 dataTeam 而不是 PlayerResource
                        if (teamSlot >= 0) {
                            Integer reliableGold = getEntityProperty(dataTeam,
                                    "m_vecDataTeam.%i.m_iReliableGold", teamSlot);
                            Integer unreliableGold = getEntityProperty(dataTeam,
                                    "m_vecDataTeam.%i.m_iUnreliableGold", teamSlot);
                            if (reliableGold != null) entry.reliable_gold = reliableGold;
                            if (unreliableGold != null) entry.unreliable_gold = unreliableGold;
                        }
                        // ability cooldowns: 全部技能槽位（含先天/魔晶/A杖）剩余 cd（秒）
                        entry.ability_cooldowns = getAbilityCooldowns(ctx, e);
                        // modifier 时序通过现有 DOTA_COMBATLOG_MODIFIER_ADD/REMOVE combatlog 提供
                        // active_modifiers entity-level 快照延后实施（Source 2 modifier 非 entity）
                        // check if hero has been assigned to entity
                        if (hero > 0) {
                            // get the hero's entity name, ex: CDOTA_Hero_Zuus
                            String[] combatLogNames = combatLogNamesForUnit(e.getDtClass().getDtName());
                            String combatLogName = combatLogNames[0];
                            String combatLogName2 = combatLogNames[1];
                            // System.err.format("%s, %s, %s\n", unit, combatLogName, combatLogName2);
                            // populate for combat log mapping (keep both for safety)
                            name_to_slot.put(combatLogName, entry.slot);
                            name_to_slot.put(combatLogName2, entry.slot);

                            // 合成事件（升级、出门装、开局购买、背包快照）的英雄名：取实体名表里的官方名
                            // （同技能名的取法）。由类名拼的名字和官方不一致：Legion_Commander→legion__commander，
                            // AntiMage→anti_mage（官方 antimage）。取不到时才退回拼的名字。
                            String heroNameNormalized = officialHeroName(ctx, e);
                            if (heroNameNormalized == null) heroNameNormalized = combatLogName2;
                            name_to_slot.put(heroNameNormalized, entry.slot);

                            abilities = getHeroAbilities(ctx, e);
                            HashMap<String, Integer> heroAbilityLevels =
                                    abilities_tracking.computeIfAbsent(combatLogName, k -> new HashMap<>());
                            for (Ability ability : abilities) {
                                // Only push ability updates when the level changes
                                if (heroAbilityLevels.get(ability.id) != ability.abilityLevel
                                        || abilitiesTrackingEmpty) {
                                    Entry abilitiesEntry = new Entry(time);
                                    abilitiesEntry.type = "DOTA_ABILITY_LEVEL";
                                    abilitiesEntry.targetname = heroNameNormalized;
                                    abilitiesEntry.valuename = ability.id;
                                    abilitiesEntry.abilitylevel = ability.abilityLevel;
                                    // We use the combatLogName & the ability id as some ability IDs are the same
                                    heroAbilityLevels.put(ability.id, ability.abilityLevel);
                                    abilitiesTrackingEmpty = false;
                                    output(abilitiesEntry);
                                }
                            }

                            entry.hero_inventory = getHeroInventory(ctx, e);
                            entry.item_cooldowns_complete = true;
                            entry.item_cooldowns = activeItemCooldowns(entry.hero_inventory);
                            latestHeroInventory.put(entry.slot, entry.hero_inventory);
                            emitInventorySnapshotIfChanged(
                                time, entry.slot, hero, heroNameNormalized, entry.hero_inventory);
                            if (time - gameStartTime - 1 == 0) {
                                for (Item item : entry.hero_inventory) {
                                    Entry startingItems = new Entry(time);
                                    startingItems.type = "STARTING_ITEM";
                                    startingItems.targetname = heroNameNormalized;
                                    startingItems.valuename = item.id;
                                    startingItems.slot = entry.slot;
                                    startingItems.value = (entry.slot < 5 ? 0 : 123) + entry.slot;
                                    startingItems.itemslot = item.slot;
                                    startingItems.charges = item.num_charges;
                                    startingItems.secondary_charges = item.num_secondary_charges;
                                    output(startingItems);
                                }
                            }
                            if (!isPlayerStartingItemsWritten.get(entry.slot) && entry.hero_inventory != null) {
                                // Making something similar to DOTA_COMBATLOG_PURCHASE for each item in the
                                // beginning of the game
                                isPlayerStartingItemsWritten.set(entry.slot, true);
                                for (Item item : entry.hero_inventory) {
                                    Entry startingItemsEntry = new Entry(time);
                                    startingItemsEntry.type = "DOTA_COMBATLOG_PURCHASE";
                                    startingItemsEntry.slot = entry.slot;
                                    startingItemsEntry.value = (entry.slot < 5 ? 0 : 123) + entry.slot;
                                    startingItemsEntry.valuename = item.id;
                                    startingItemsEntry.targetname = heroNameNormalized;
                                    startingItemsEntry.charges = item.num_charges;
                                    output(startingItemsEntry);
                                }
                            }
                        }
                    }
                    output(entry);
                }
                nextInterval += INTERVAL;
            }

            // Final K/D/A may come from either the Ancient-destruction second
            // or the immediately following second. Keep the later complete
            // PlayerResource frame when it exists; do not make exact T+1 a
            // requirement. GAME_STATE=6 and the last interval remain only
            // observations and never substitute for this bounded window.
            captureFinalPlayerSnapshotCandidate(pr, rData, dData, time);

            // When the game is over, get dota plus levels
            if (postGame && !isDotaPlusProcessed) {
                for (int i = 0; i < numPlayers; i++) {
                    int xp = getEntityProperty(pr, "m_vecPlayerTeamData.%i.m_unSelectedHeroBadgeXP", i) == null ? 0
                            : getEntityProperty(pr, "m_vecPlayerTeamData.%i.m_unSelectedHeroBadgeXP", i);
                    Long steamid = getEntityProperty(pr, "m_vecPlayerData.%i.m_iPlayerSteamID", i);
                    if (steamid_to_playerslot.containsKey(steamid)) {
                        int playerslot = steamid_to_playerslot.get(steamid);
                        dotaplusxpMap.put(playerslot, xp);
                    }
                }
                isDotaPlusProcessed = true;
            }
        }
    }

    private void observeAncientDestruction(Entry combatLogEntry) {
        if (combatLogEntry.time == null || combatLogEntry.targetname == null) return;
        boolean ancient = "npc_dota_goodguys_fort".equals(combatLogEntry.targetname)
            || "npc_dota_badguys_fort".equals(combatLogEntry.targetname);
        if (!ancient) return;

        boolean buildingKill = "DOTA_COMBATLOG_TEAM_BUILDING_KILL".equals(combatLogEntry.type);
        boolean deathFallback = "DOTA_COMBATLOG_DEATH".equals(combatLogEntry.type);
        if (!buildingKill && !deathFallback) return;

        Integer previousAnchor = ancientDestructionTime;
        if (buildingKill) {
            if (!ancientAnchorFromBuildingKill || ancientDestructionTime == null
                    || combatLogEntry.time < ancientDestructionTime) {
                ancientDestructionTime = combatLogEntry.time;
                ancientAnchorFromBuildingKill = true;
            }
        } else if (!ancientAnchorFromBuildingKill
                && (ancientDestructionTime == null || combatLogEntry.time < ancientDestructionTime)) {
            ancientDestructionTime = combatLogEntry.time;
        }

        if (!Objects.equals(previousAnchor, ancientDestructionTime)) {
            finalPlayerSnapshotCandidate = List.of();
            finalPlayerSnapshotCandidateTime = null;
            promoteLatestFrameIfInsideFinalizationWindow();
            // If another parser tick arrives in the same second, refresh the
            // frame after the Ancient event rather than freezing a pre-event
            // observation that happened to share its integer timestamp.
            latestPlayerResourceFrameTime = null;
        }
    }

    private void captureFinalPlayerSnapshotCandidate(Entity pr, Entity rData, Entity dData, Integer observedTime) {
        if (!init || observedTime == null || isFinalPlayerSnapshotEmitted) return;
        if (latestPlayerResourceFrameTime == null || !latestPlayerResourceFrameTime.equals(observedTime)) {
            latestPlayerResourceFrame = buildCompleteFinalPlayerSnapshots(pr, rData, dData, observedTime);
            latestPlayerResourceFrameTime = observedTime;
        }
        if (ancientDestructionTime == null) return;

        if (FinalizationWindow.isInside(ancientDestructionTime, observedTime)) {
            promoteLatestFrameIfInsideFinalizationWindow();
            if (observedTime == ancientDestructionTime + 1) {
                flushFinalPlayerSnapshots();
            }
        } else if (observedTime > ancientDestructionTime + 1) {
            flushFinalPlayerSnapshots();
        }
    }

    private void promoteLatestFrameIfInsideFinalizationWindow() {
        if (isFinalPlayerSnapshotEmitted || latestPlayerResourceFrameTime == null
                || !FinalizationWindow.isInside(ancientDestructionTime, latestPlayerResourceFrameTime)
                || latestPlayerResourceFrame.isEmpty()
                || !FinalizationWindow.shouldReplace(finalPlayerSnapshotCandidateTime, latestPlayerResourceFrameTime)) {
            return;
        }
        finalPlayerSnapshotCandidate = latestPlayerResourceFrame;
        finalPlayerSnapshotCandidateTime = latestPlayerResourceFrameTime;
    }

    private void flushFinalPlayerSnapshots() {
        if (isFinalPlayerSnapshotEmitted || finalPlayerSnapshotCandidate.isEmpty()) return;
        // ancientDestructionTime is kept on the same absolute clock as combat-log
        // Entry.time before output(). NDJSON (and coach GPM) use game clock after
        // subtracting gameStartTime — the same transform output() applies to times.
        Integer gameClockAncient = toGameClockSeconds(ancientDestructionTime);
        if (gameClockAncient == null || gameClockAncient <= 0) {
            return;
        }
        for (Entry snapshot : finalPlayerSnapshotCandidate) {
            // output() converts Entry.time in place from the absolute replay clock
            // to the horn-relative game clock. Derived final_item entries belong to
            // the same absolute source frame, so retain that stamp before emitting
            // the player snapshot; otherwise output(finalItem) subtracts
            // gameStartTime for a second time.
            int absoluteSnapshotTime = snapshot.time;
            // m_iTotalEarnedGold is the scoreboard counter. Divide by Ancient game
            // clock seconds, not the later PlayerResource tick and not the absolute
            // combat-log stamp that still includes pre-horn offset.
            snapshot.gold_source = FinalizationWindow.GOLD_SOURCE;
            snapshot.gpm_duration_seconds = gameClockAncient;
            snapshot.gpm_source = FinalizationWindow.GPM_SOURCE;
            snapshot.gold_per_min = FinalizationWindow.goldPerMinute(snapshot.gold, gameClockAncient);
            output(snapshot);
            // 终局随身物品：slot 0-5=启用, 6-8=背包备用, 9-16=基地stash
            List<Item> finalInv = latestHeroInventory.get(snapshot.slot);
            if (finalInv != null) {
                for (Item item : finalInv) {
                    if (item == null || item.id == null) continue;
                    Entry finalItem = FinalizationWindow.finalItem(
                        absoluteSnapshotTime, snapshot.slot, snapshot.hero_id, item);
                    output(finalItem);
                }
            }
        }
        isFinalPlayerSnapshotEmitted = true;
    }

    /**
     * Convert an absolute combat/game-rules stamp to the horn-relative clock
     * written into NDJSON. Returns null when game zero is still unknown.
     */
    private Integer toGameClockSeconds(Integer absoluteSeconds) {
        if (absoluteSeconds == null) {
            return null;
        }
        if (gameStartTime == 0) {
            return absoluteSeconds;
        }
        return absoluteSeconds - gameStartTime;
    }

    private List<Entry> buildCompleteFinalPlayerSnapshots(Entity pr, Entity rData, Entity dData, int snapshotTime) {
        List<Entry> snapshots = new ArrayList<>(numPlayers);
        for (int i = 0; i < numPlayers; i++) {
            int index = validIndices[i];
            Integer playerTeam = getEntityProperty(pr, "m_vecPlayerData.%i.m_iPlayerTeam", index);
            Integer teamSlot = getEntityProperty(pr, "m_vecPlayerTeamData.%i.m_iTeamSlot", index);
            Entity dataTeam = playerTeam != null && playerTeam == 2 ? rData : dData;

            Entry snapshot = new Entry(snapshotTime);
            snapshot.type = FinalizationWindow.SNAPSHOT_TYPE;
            snapshot.snapshot_source = FinalizationWindow.SNAPSHOT_SOURCE;
            snapshot.slot = i;
            snapshot.hero_id = getEntityProperty(pr, "m_vecPlayerTeamData.%i.m_nSelectedHeroID", index);
            snapshot.level = getEntityProperty(pr, "m_vecPlayerTeamData.%i.m_iLevel", index);
            snapshot.kills = getEntityProperty(pr, "m_vecPlayerTeamData.%i.m_iKills", index);
            snapshot.deaths = getEntityProperty(pr, "m_vecPlayerTeamData.%i.m_iDeaths", index);
            snapshot.assists = getEntityProperty(pr, "m_vecPlayerTeamData.%i.m_iAssists", index);
            if (dataTeam != null && teamSlot != null && teamSlot >= 0) {
                snapshot.networth = getEntityProperty(dataTeam, "m_vecDataTeam.%i.m_iNetWorth", teamSlot);
                snapshot.gold = getEntityProperty(dataTeam, "m_vecDataTeam.%i.m_iTotalEarnedGold", teamSlot);
                snapshot.lh = getEntityProperty(dataTeam, "m_vecDataTeam.%i.m_iLastHitCount", teamSlot);
            }
            if (!isCompleteFinalPlayerSnapshot(snapshot)) return List.of();
            snapshots.add(snapshot);
        }
        return snapshots;
    }

    private boolean isCompleteFinalPlayerSnapshot(Entry snapshot) {
        return snapshot.slot != null && snapshot.hero_id != null && snapshot.level != null
            && snapshot.kills != null && snapshot.deaths != null && snapshot.assists != null
            && snapshot.networth != null && snapshot.gold != null && snapshot.lh != null;
    }

    private List<Item> getHeroInventory(Context ctx, Entity eHero) {
        List<Item> inventoryList = new ArrayList<>(17);

        for (int i = 0; i < 17; i++) {
            try {
                Item item = getHeroItem(ctx, eHero, i);
                if (item != null) {
                    inventoryList.add(item);
                }
            } catch (Exception e) {
                // System.err.println(e);
            }
        }

        return inventoryList;
    }

    private void emitInventorySnapshotIfChanged(
            int snapshotTime,
            int slot,
            Integer heroId,
            String heroName,
            List<Item> inventory) {
        String signature = inventorySignature(inventory);
        if (Objects.equals(lastInventorySnapshotSignatures.get(slot), signature)) return;

        Entry snapshot = new Entry(snapshotTime);
        snapshot.type = "INVENTORY_SNAPSHOT";
        snapshot.slot = slot;
        snapshot.hero_id = heroId;
        snapshot.targetname = heroName;
        snapshot.inventory_items = inventory == null ? List.of() : List.copyOf(inventory);
        output(snapshot);
        lastInventorySnapshotSignatures.put(slot, signature);
    }

    private String inventorySignature(List<Item> inventory) {
        if (inventory == null || inventory.isEmpty()) return "[]";
        return inventory.stream()
            .sorted(Comparator.comparing(
                item -> item.slot,
                Comparator.nullsLast(Integer::compareTo)))
            .map(item -> String.join(":",
                Objects.toString(item.slot, ""),
                Objects.toString(item.id, ""),
                Objects.toString(item.num_charges, ""),
                Objects.toString(item.num_secondary_charges, "")))
            .collect(Collectors.joining("|"));
    }

    private List<Entry.ItemCooldownEntry> activeItemCooldowns(List<Item> inventory) {
        if (inventory == null || inventory.isEmpty()) return List.of();
        return inventory.stream()
            .filter(item -> item.cooldown_remaining != null && item.cooldown_remaining > 0.001f)
            .sorted(Comparator.comparing(
                item -> item.slot,
                Comparator.nullsLast(Integer::compareTo)))
            .map(item -> {
                Entry.ItemCooldownEntry cooldown = new Entry.ItemCooldownEntry();
                cooldown.slot = item.slot;
                cooldown.name = item.id;
                cooldown.remaining = item.cooldown_remaining;
                return cooldown;
            })
            .toList();
    }

    private List<Ability> getHeroAbilities(Context ctx, Entity eHero) {
        List<Ability> abilityList = new ArrayList<>(32);
        for (int i = 0; i < 32; i++) {
            try {
                Ability ability = getHeroAbilities(ctx, eHero, i);
                if (ability != null) {
                    abilityList.add(ability);
                }
            } catch (Exception e) {
                // System.err.println(e);
            }
        }
        return abilityList;
    }

    /**
     * 全部英雄技能槽位（含先天/魔晶/A杖）剩余冷却时间。
     * 输出对象数组，每个元素含 name + remaining，不再依赖槽位映射。
     * 修复 7.37+ 英雄因先天技能挤占低位槽导致终极技能被截断的问题。
     */
    private List<Entry.AbilityCooldownEntry> getAbilityCooldowns(Context ctx, Entity eHero) {
        List<Entry.AbilityCooldownEntry> cds = new ArrayList<>();
        StringTable stEntityNames = ctx.getProcessor(StringTables.class).forName("EntityNames");
        Entities entities = ctx.getProcessor(Entities.class);
        for (int i = 0; i < 24; i++) {
            try {
                Integer hAbility;
                if (eHero.hasProperty("m_hAbilities." + Util.arrayIdxToString(i))) {
                    hAbility = eHero.getProperty("m_hAbilities." + Util.arrayIdxToString(i));
                } else if (eHero.hasProperty("m_vecAbilities." + Util.arrayIdxToString(i))) {
                    hAbility = eHero.getProperty("m_vecAbilities." + Util.arrayIdxToString(i));
                } else {
                    continue;
                }
                if (hAbility == null || hAbility == 0xFFFFFF) {
                    continue;
                }
                Entity eAbility = entities.getByHandle(hAbility);
                if (eAbility == null) continue;

                // 技能名
                Integer nameIdx = getAbilityEntityStringTableIndex(eAbility);
                if (nameIdx == null) continue;
                String abilityName = stEntityNames.getNameByIndex(nameIdx);
                if (abilityName == null) continue;

                // 冷却
                Float cd = getEntityProperty(eAbility, "m_fCooldown", null);

                Entry.AbilityCooldownEntry entry = new Entry.AbilityCooldownEntry();
                entry.name = abilityName;
                entry.remaining = cd != null ? cd : 0f;
                cds.add(entry);
            } catch (Exception e) {
                // ignore
            }
        }
        return cds;
    }

    /**
     * ADR 0004: 当前生效的 modifier 名称列表（buff/debuff 快照）
     *
     * 实施推迟：Source 2 引擎里 modifier 不作为独立 entity 存在，需要监听
     * hero 的 m_PendingModifiers/m_ActiveModifiers 字段变化或解析
     * DOTA_COMBATLOG_MODIFIER_ADD/REMOVE combat log。
     *
     * 当前 fallback：直接用现有 combatlog 提供的粗粒度 buff 时序事件。
     */
    @SuppressWarnings("unused")
    private List<String> getActiveModifiers(Context ctx, Entity eHero) {
        return new ArrayList<>();
    }

    /**
     * Uses "EntityNames" string table and Entities processor
     * 
     * @param ctx   Context
     * @param eHero Hero entity
     * @param idx   0-5 - inventory, 6-8 - backpack, 9-16 - stash
     * @return {@code null} - empty slot. Throws @{@link UnknownItemFoundException}
     *         if item information can't be extracted
     */
    private Item getHeroItem(Context ctx, Entity eHero, int idx) throws UnknownItemFoundException {
        StringTable stEntityNames = ctx.getProcessor(StringTables.class).forName("EntityNames");
        Entities entities = ctx.getProcessor(Entities.class);

        Integer hItem = requireProperty(eHero, indexedName("m_hItems.%i", idx));
        if (hItem == 0xFFFFFF) {
            return null;
        }
        Entity eItem = entities.getByHandle(hItem);
        if (eItem == null) {
            throw new UnknownItemFoundException(String.format("Can't find item by its handle (%d)", hItem));
        }
        Integer itemNameIdx = getAbilityEntityStringTableIndex(eItem);
        if (itemNameIdx == null) {
            throw new UnknownItemFoundException("Can't read item name string table index from entity");
        }
        String itemName = stEntityNames.getNameByIndex(itemNameIdx);
        if (itemName == null) {
            throw new UnknownItemFoundException("Can't get item name from EntityName string table");
        }

        Item item = new Item();
        item.id = itemName;
        item.slot = idx;
        int numCharges = requireProperty(eItem, "m_iCurrentCharges");
        // 0 也是确定的战时状态，不能省略成 JSON 缺失并在下游落成 NULL。
        // 是否为充能型物品由物品机制字典解释；快照只忠实保存实体属性。
        item.num_charges = numCharges;
        int numSecondaryCharges = requireProperty(eItem, "m_iSecondaryCharges");
        item.num_secondary_charges = numSecondaryCharges;
        item.cooldown_remaining = getEntityProperty(eItem, "m_fCooldown", null);
        return item;
    }

    /**
     * Uses "EntityNames" string table and Entities processor
     * 
     * @param ctx   Context
     * @param eHero Hero entity
     * @param idx   0-31 = Hero abilities including talents and special event items
     * @return {@code null} - empty slot. Throws @{@link UnknownItemFoundException}
     *         if item information can't be extracted
     */
    private Ability getHeroAbilities(Context ctx, Entity eHero, int idx) throws UnknownAbilityFoundException {
        StringTable stEntityNames = ctx.getProcessor(StringTables.class).forName("EntityNames");
        Entities entities = ctx.getProcessor(Entities.class);

        Integer hAbility;
        FieldPath abilityFp = fieldPath(eHero, indexedName("m_hAbilities.%i", idx));
        if (abilityFp == null) {
            abilityFp = fieldPath(eHero, indexedName("m_vecAbilities.%i", idx));
        }
        if (abilityFp != null) {
            hAbility = eHero.getPropertyForFieldPath(abilityFp);
        } else {
            hAbility = 0xFFFFFF;
        }
        
        if (hAbility == 0xFFFFFF) {
            return null;
        }
        
        Entity eAbility = entities.getByHandle(hAbility);
        if (eAbility == null) {
            throw new UnknownAbilityFoundException(String.format("Can't find ability by its handle (%d)", hAbility));
        }
        Integer stringTableIdx = getAbilityEntityStringTableIndex(eAbility);
        if (stringTableIdx == null) {
            throw new UnknownAbilityFoundException("Can't read ability name string table index from entity");
        }
        String abilityName = stEntityNames.getNameByIndex(stringTableIdx);
        if (abilityName == null) {
            throw new UnknownAbilityFoundException("Can't get ability name from EntityName string table");
        }

        Ability ability = new Ability();
        ability.id = abilityName;
        ability.abilityLevel = requireProperty(eAbility, "m_iLevel");

        return ability;
    }

    /** 英雄实体在 EntityNames 表里的名字（npc_dota_hero_xxx），取不到返回 null。 */
    private String officialHeroName(Context ctx, Entity e) {
        try {
            Integer idx = getAbilityEntityStringTableIndex(e);
            StringTable st = ctx.getProcessor(StringTables.class).forName("EntityNames");
            String n = idx == null || st == null ? null : st.getNameByIndex(idx);
            return n != null && n.startsWith("npc_dota_hero_") ? n : null;
        } catch (RuntimeException ex) {
            return null;
        }
    }

    private Integer getAbilityEntityStringTableIndex(Entity e) {
        Integer idx = getEntityProperty(e, "m_pEntity.m_nameStringTableIndex", null);
        if (idx == null) {
            return getEntityProperty(e, "m_pEntity.m_nameStringableIndex", null);
        }
        return idx;
    }

    private Entity getEntityByIndex(Entities entities, int entityIndex) {
        // Source 2 entity indices are 14-bit. Guard malformed/-1 order fields
        // before calling ClientFrame#getEntity, which does not bounds-check.
        if (entityIndex < 0 || entityIndex >= 0x4000) {
            return null;
        }
        return entities.getByIndex(entityIndex);
    }

    private String getEntityName(Context ctx, Entity entity) {
        if (entity == null) {
            return null;
        }
        Integer nameIndex = getAbilityEntityStringTableIndex(entity);
        if (nameIndex == null || nameIndex < 0) {
            return null;
        }
        StringTable names = ctx.getProcessor(StringTables.class).forName("EntityNames");
        if (names == null || !names.hasIndex(nameIndex)) {
            return null;
        }
        return names.getNameByIndex(nameIndex);
    }

    private boolean attachUnitOrderActorProvenance(Context ctx, Entry combatLogEntry) {
        String abilityKey = combatLogEntry.inflictor;
        String combatActorRaw = combatLogEntry.attackername;
        if (abilityKey == null || abilityKey.isBlank()
                || combatActorRaw == null || combatActorRaw.isBlank()) {
            return false;
        }

        ArrayDeque<PendingAbilityOrder> queue = pendingAbilityOrders.get(abilityKey);
        if (queue == null || queue.isEmpty()) {
            return false;
        }

        int combatTick = ctx.getTick();
        int maxTickGap = Math.max(1,
            (int) Math.ceil(TARGETED_ORDER_CORRELATION_WINDOW_MILLIS
                / ctx.getMillisPerTick()));
        int oldestAcceptedTick = combatTick - maxTickGap;
        while (!queue.isEmpty() && queue.peekFirst().tick() < oldestAcceptedTick) {
            queue.removeFirst();
        }
        if (queue.isEmpty()) {
            pendingAbilityOrders.remove(abilityKey);
            return false;
        }

        List<PendingAbilityOrder> candidates = queue.stream()
            .filter(order -> order.tick() <= combatTick)
            .filter(order -> actorNamesCompatible(combatActorRaw, order.unitRaw()))
            .filter(order -> {
                int tickGap = combatTick - order.tick();
                int shortGap = Math.max(1,
                    (int) Math.ceil(ABILITY_ORDER_CORRELATION_WINDOW_MILLIS
                        / ctx.getMillisPerTick()));
                if (tickGap <= shortGap) return true;
                String combatTargetRaw = combatLogEntry.targetname;
                return combatTargetRaw != null && !combatTargetRaw.isBlank()
                    && combatTargetRaw.equals(order.targetRaw());
            })
            .toList();
        if (candidates.isEmpty()) {
            return false;
        }

        long distinctSlots = candidates.stream()
            .map(PendingAbilityOrder::slot)
            .distinct()
            .count();
        long distinctUnits = candidates.stream()
            .map(order -> order.slot() + ":" + order.unitEntityIndex())
            .distinct()
            .count();
        if (distinctSlots != 1 || distinctUnits != 1) {
            return false;
        }

        PendingAbilityOrder matched = candidates.stream()
            .max(Comparator
                .comparingInt(PendingAbilityOrder::tick)
                .thenComparingInt(order ->
                    order.sequence() == null ? Integer.MIN_VALUE : order.sequence()))
            .orElse(null);
        if (matched == null) {
            return false;
        }

        combatLogEntry.actor_slot = matched.slot();
        combatLogEntry.actor_slot_resolution = UNIT_ORDER_CORRELATED;
        combatLogEntry.actor_unit_entity_index = matched.unitEntityIndex();
        combatLogEntry.actor_unit_raw = matched.unitRaw();
        combatLogEntry.actor_order_type = matched.orderType();
        combatLogEntry.actor_order_target_entity_index = matched.targetEntityIndex();
        combatLogEntry.actor_order_target_raw = matched.targetRaw();
        combatLogEntry.actor_order_position_x = matched.positionX();
        combatLogEntry.actor_order_position_y = matched.positionY();
        combatLogEntry.actor_order_position_z = matched.positionZ();
        combatLogEntry.actor_order_tick = matched.tick();
        combatLogEntry.actor_order_sequence = matched.sequence();

        // One successful combat event consumes the preceding input attempts for
        // that player/unit. Orders from other actors are retained for their own
        // event or allowed to expire, although cross-actor ambiguity above
        // intentionally prevents guessing.
        queue.removeIf(order ->
            order.tick() <= matched.tick()
                && order.slot() == matched.slot()
                && order.unitEntityIndex() == matched.unitEntityIndex());
        if (queue.isEmpty()) {
            pendingAbilityOrders.remove(abilityKey);
        }
        return true;
    }

    private void attachRecentUniqueController(
            Context ctx, Entry combatLogEntry) {
        int maxTickGap = Math.max(1,
            (int) Math.ceil(CONTROLLED_UNIT_OWNER_OBSERVATION_WINDOW_MILLIS
                / ctx.getMillisPerTick()));
        ControlledUnitOwnerTracker.Resolution resolution =
            controlledUnitOwnerTracker.resolve(
                ctx.getTick(), maxTickGap, combatLogEntry.attackername);
        if (resolution == null) return;
        combatLogEntry.actor_slot = resolution.ownerSlot();
        combatLogEntry.actor_slot_resolution = resolution.resolution();
        combatLogEntry.actor_unit_entity_index = resolution.entityIndex();
        combatLogEntry.actor_unit_raw = resolution.physicalEntityRaw();
    }

    private boolean actorNamesCompatible(String combatActorRaw, String orderedUnitRaw) {
        return ControlledUnitOwnerTracker.actorNamesCompatible(
            combatActorRaw, orderedUnitRaw);
    }

    private final Object fpAbsent = new Object();
    private final IdentityHashMap<DTClass, HashMap<String, Object>> fpCache = new IdentityHashMap<>();

    // Resolved field paths per DT class id. A miss is remembered only if it can't turn
    // into a hit later: S2 resolution depends on the entity state solely where the name
    // runs through a polymorphic pointer, whose serializer can change.
    private static final class ClassFieldPaths {
        final HashMap<String, FieldPath> hits = new HashMap<>();
        final HashSet<String> misses = new HashSet<>();
    }

    private ClassFieldPaths[] fieldPathsByClassId = new ClassFieldPaths[1024];
    private final HashMap<String, String[]> indexedNames = new HashMap<>();

    private FieldPath fieldPath(Entity e, String property) {
        int classId = e.getDtClass().getClassId();
        if (classId >= fieldPathsByClassId.length) {
            fieldPathsByClassId = Arrays.copyOf(fieldPathsByClassId, Math.max(classId + 1, fieldPathsByClassId.length * 2));
        }
        ClassFieldPaths cache = fieldPathsByClassId[classId];
        if (cache == null) {
            cache = new ClassFieldPaths();
            fieldPathsByClassId[classId] = cache;
        }
        FieldPath fp = cache.hits.get(property);
        if (fp != null || cache.misses.contains(property)) {
            return fp;
        }
        fp = e.getFieldPathForName(property);
        if (fp != null) {
            cache.hits.put(property, fp);
        } else if (isPermanentMiss(e.getDtClass(), property)) {
            cache.misses.add(property);
        }
        return fp;
    }

    private static boolean isPermanentMiss(DTClass dtClass, String property) {
        Field field = ((S2DTClass) dtClass).getField();
        for (String segment : property.split("\\.")) {
            if (field instanceof PolymorphicPointerField) {
                return false;
            }
            Integer idx = field.getChildIndex(null, segment);
            if (idx == null) {
                return true;
            }
            field = field.getChild(null, idx);
            if (field == null) {
                return true;
            }
        }
        return false;
    }

    private String indexedName(String template, int idx) {
        if (idx < 0 || idx >= 64) {
            return template.replace("%i", Util.arrayIdxToString(idx));
        }
        String[] names = indexedNames.get(template);
        if (names == null) {
            names = new String[64];
            indexedNames.put(template, names);
        }
        String name = names[idx];
        if (name == null) {
            name = template.replace("%i", Util.arrayIdxToString(idx));
            names[idx] = name;
        }
        return name;
    }

    private <T> T requireProperty(Entity e, String property) {
        FieldPath fp = fieldPath(e, property);
        if (fp == null) {
            throw new IllegalArgumentException(String.format("property %s not found on entity of class %s", property, e.getDtClass().getDtName()));
        }
        return e.getPropertyForFieldPath(fp);
    }

    public <T> T getEntityProperty(Entity e, String property, Integer idx) {
        try {
            if (e == null) {
                return null;
            }
            if (idx != null) {
                property = indexedName(property, idx);
            }
            FieldPath fp = fieldPath(e, property);
            if (fp == null) {
                return null;
            }
            return e.getPropertyForFieldPath(fp);
        } catch (Exception ex) {
            return null;
        }
    }

    private String[] combatLogNamesForUnit(String unit) {
        String[] names = combatLogNamesByUnit.get(unit);
        if (names == null) {
            // grab the end of the name, lowercase it
            String ending = unit.substring("CDOTA_Unit_Hero_".length());
            // valve is bad at consistency and the combat log name could involve replacing
            // camelCase with _ or not!
            // double map it so we can look up both cases
            // don't include final underscore in the second name since the first letter is always
            // capitalized and will be converted to underscore
            names = new String[] {
                    "npc_dota_hero_" + ending.toLowerCase(),
                    "npc_dota_hero" + ending.replaceAll("([A-Z])", "_$1").toLowerCase()
            };
            combatLogNamesByUnit.put(unit, names);
        }
        return names;
    }

    private Entity gameRulesProxy;
    private Entity playerResource;
    private Entity dataDire;
    private Entity dataRadiant;

    @OnEntityCreated(classPattern = SINGLETON_CLASSES)
    public void onSingletonCreated(Context ctx, Entity e) {
        switch (e.getDtClass().getDtName()) {
            case "CDOTAGamerulesProxy" -> gameRulesProxy = e;
            case "CDOTA_PlayerResource" -> playerResource = e;
            case "CDOTA_DataDire" -> dataDire = e;
            case "CDOTA_DataRadiant" -> dataRadiant = e;
        }
    }

    @OnEntityDeleted(classPattern = SINGLETON_CLASSES)
    public void onSingletonDeleted(Context ctx, Entity e) {
        if (gameRulesProxy == e) gameRulesProxy = null;
        if (playerResource == e) playerResource = null;
        if (dataDire == e) dataDire = null;
        if (dataRadiant == e) dataRadiant = null;
    }

    @OnWardKilled
    public void onWardKilled(Context ctx, Entity e, String killerHeroName) {
        Entry wardEntry = buildWardEntry(ctx, e);
        wardEntry.attackername = killerHeroName;
        output(wardEntry);
    }

    @OnWardExpired
    @OnWardPlaced
    public void onWardExistenceChanged(Context ctx, Entity e) {
        output(buildWardEntry(ctx, e));
    }

    private Entry buildWardEntry(Context ctx, Entity e) {
        Entry entry = new Entry(time);
        boolean isObserver = !e.getDtClass().getDtName().contains("TrueSight");

        Integer cx = getEntityProperty(e, "CBodyComponent.m_cellX", null);
        Integer cy = getEntityProperty(e, "CBodyComponent.m_cellY", null);
        Integer cz = getEntityProperty(e, "CBodyComponent.m_cellZ", null);

        Float vx = getEntityProperty(e, "CBodyComponent.m_vecX", null);
        Float vy = getEntityProperty(e, "CBodyComponent.m_vecY", null);
        Float vz = getEntityProperty(e, "CBodyComponent.m_vecZ", null);

        Integer life_state = getEntityProperty(e, "m_lifeState", null);

        if (cx != null && cy != null && cz != null) {
            entry.x = getPreciseLocation(cx,vx);
            entry.y = getPreciseLocation(cy,vy);
            entry.z = getPreciseLocation(cz,vz);
        }

        entry.type = isObserver ? "obs" : "sen";
        entry.entityleft = life_state == 1;
        entry.ehandle = e.getHandle();

        if (entry.entityleft) {
            entry.type += "_left";
        }

        Integer owner = getEntityProperty(e, "m_hOwnerEntity", null);
        Entity ownerEntity = ctx.getProcessor(Entities.class).getByHandle(owner);
        entry.slot = getPlayerSlotFromEntity(ctx, ownerEntity);

        return entry;
    }

}
