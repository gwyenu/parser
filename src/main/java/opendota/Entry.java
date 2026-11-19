package opendota;

import java.util.List;

public class Entry implements Cloneable {
    public Integer time = 0;
    public String type;
    /** Contract marker for a PlayerResource snapshot in the Ancient finalization window. */
    public String snapshot_source;
    /** Explicit provenance for final snapshot total-earned-gold. */
    public String gold_source;
    /** Scoreboard-equivalent GPM derived from total-earned-gold and Ancient time. */
    public Integer gold_per_min;
    public String gpm_source;
    public Integer gpm_duration_seconds;
    public Integer team;
    public String unit;
    /** 官方实体名（EntityNames 表），和战斗日志 attackername 等同一写法；unit 是引擎类名，只用来分种类。 */
    public String unit_name;
    public String key;
    public Integer value;
    public Float floatValue;
    public Boolean booleanValue;
    public Integer slot;
    public Integer player_slot;
    // chat event fields
    public Integer player1;
    public Integer player2;
    // combat log fields
    public String attackername;
    public String targetname;
    public String sourcename;
    public String targetsourcename;
    public Boolean attackerhero;
    public Boolean targethero;
    public Boolean attackerillusion;
    public Boolean targetillusion;
    public Integer attackerteam;
    public Integer targetteam;
    public Boolean inflictor_is_stolen_ability;
    // 动作瞬间物理施法者是否被天辉/夜魇看见（仅 DOTA_COMBATLOG_ABILITY / DOTA_COMBATLOG_ITEM 写入）
    // visibility block 两侧均无 presence 时为 null/null；任一侧有 presence 时两侧都写入，
    // 另一侧由协议 getter 的默认 false 表示。
    public Boolean visible_radiant;
    public Boolean visible_dire;
    /**
     * Exact player attribution for a successful combat-log ability event.
     * Populated only when the same replay tick stream contains a matching
     * SpectatorPlayerUnitOrders cast from one unambiguous player/unit.
     */
    public Integer actor_slot;
    /** UNIT_ORDER_CORRELATED or RECENT_UNIQUE_UNIT_CONTROLLER. */
    public String actor_slot_resolution;
    public Integer actor_unit_entity_index;
    public String actor_unit_raw;
    public Integer actor_order_type;
    public Integer actor_order_target_entity_index;
    public String actor_order_target_raw;
    /** Raw world-space cast position from SpectatorPlayerUnitOrders, when present. */
    public Float actor_order_position_x;
    public Float actor_order_position_y;
    public Float actor_order_position_z;
    public Integer actor_order_tick;
    public Integer actor_order_sequence;
    // ---- 意图层（G2 阶段 9 T9.10）：玩家指令和镜头 ----
    /** 亚秒级比赛时间（秒），与 time 同口径：(服务器 tick − 累计暂停 tick)/30 − gameStartTime。 */
    public Float fine_time;
    /** intent_order：指令类型（DOTA_UNIT_ORDER 数值）、第一个受令单位 / 目标 / 技能的实体类名、目标所属玩家槽、落点、是否排队。 */
    public Integer order_type;
    public String order_unit;
    public String order_target;
    public Integer order_target_slot;
    public String order_ability;
    /** 上面三个的官方实体名（npc_dota_hero_zuus、npc_dota_creep_badguys_melee、zuus_arc_lightning、item_blink），和战斗日志同一写法。 */
    public String order_unit_name;
    public String order_target_name;
    public String order_ability_name;
    public Float order_x;
    public Float order_y;
    public Boolean order_queue;
    /** intent_order / intent_camera：下令或采样那一刻的镜头（PlayerPawn 世界坐标）、屏幕光标原始值；intent_camera 另带英雄世界坐标。 */
    public Float cam_x;
    public Float cam_y;
    public Integer cursor_x;
    public Integer cursor_y;
    public Float hero_x;
    public Float hero_y;
    // ---- 单位状态（T10.3 后续）：英雄引擎状态位区间，口径同 spike/UnitStateBackfill ----
    /** unit_state：状态位号、名字（固定版本公开枚举）、起止比赛秒（六位小数文本）、起止是否因观测缺口、英雄实体句柄、枚举指纹。 */
    public Integer unit_state_bit;
    public String unit_state_name;
    public String unit_state_start;
    public String unit_state_end;
    public Boolean unit_state_start_missing;
    public Boolean unit_state_end_missing;
    public Integer unit_state_handle;
    public String unit_state_enum_sha256;
    public Integer abilitylevel;
    public String inflictor;
    public Integer gold_reason;
    public Integer xp_reason;
    public String valuename;
    // public Float stun_duration;
    // public Float slow_duration;
    // entity fields
    public Integer gold;
    public Integer tower_damage;
    public Integer lh;
    public Integer xp;
    public Float x;
    public Float y;
    public Float z;
    public Float stuns;
    public Integer hero_id;
    public Integer variant;
    public Integer facet_hero_id;
    public transient List<Item> hero_inventory;
    /**
     * INVENTORY_SNAPSHOT 的完整 0-16 槽位快照。只在物品/槽位/充能变化时输出，
     * 不随每秒 interval 重复，供任意比赛时刻回看真实背包。
     */
    public List<Item> inventory_items;
    /**
     * 当前 interval 中仍在物品冷却的条目。item_cooldowns_complete=true 表示
     * parser 已完整检查该英雄当前背包；数组缺少某物品时，该秒物品冷却为 0。
     */
    public static class ItemCooldownEntry {
        public Integer slot;
        public String name;
        public Float remaining;
    }
    public Boolean item_cooldowns_complete;
    public List<ItemCooldownEntry> item_cooldowns;
    public Integer itemslot;
    public Integer charges;
    public Integer secondary_charges;
    public Integer life_state;
    public Integer level;
    public Integer kills;
    public Integer deaths;
    public Integer assists;
    public Integer denies;
    public Boolean entityleft;
    public Integer ehandle;
    public Boolean isNeutralActiveDrop;
    public Boolean isNeutralPassiveDrop;
    public Integer obs_placed;
    public Integer sen_placed;
    public Integer creeps_stacked;
    public Integer camps_stacked;
    public Integer rune_pickups;
    public Boolean repicked;
    public Boolean randomed;
    public Boolean pred_vict;
    public Float stun_duration;
    public Float slow_duration;
    public Boolean tracked_death;
    public Integer greevils_greed_stack;
    public String tracked_sourcename;
    public Integer firstblood_claimed;
    public Float teamfight_participation;
    public Integer towers_killed;
    public Integer roshans_killed;
    public Integer observers_placed;
    public Integer draft_order;
    public Boolean pick;
    public Integer draft_active_team;
    public Integer draft_extime0;
    public Integer draft_extime1;
    public Integer networth;
    public Integer hero_damage;
    public Integer stage;
    public Boolean posData;
    public Boolean max;
    public Boolean interval;
    public String event;
    public Integer killer;
    public Boolean smoke;
    // assists_log fields
    public Boolean ambiguous;
    public Integer tick;
    public List<Integer> assist_slots;
    // deaths_log fields
    public Integer gold_lost;
    public Integer gold_fed;
    public Boolean gold_fed_shared;
    public Integer time_dead;

    // ===== Deep fact fields (added 2026-06-17, ADR 0004) =====
    // file_header event fields
    public String game_directory;
    public Integer build_num;
    public String demo_version_guid;
    public Integer network_protocol;
    public String map_name;
    public Integer v_num;

    // interval event extended fields
    public Integer hp;
    public Integer max_hp;
    public Integer mp;
    public Integer max_mp;
    public Integer reliable_gold;
    public Integer unreliable_gold;
    public Float facing;
    /**
     * 技能冷却条目 — 自描述，带技能名，不再依赖槽位映射
     */
    public static class AbilityCooldownEntry {
        public String name;       // e.g. "magnataur_skewer"
        public Float remaining;   // 剩余冷却秒数，0=可用
    }

    public List<AbilityCooldownEntry> ability_cooldowns;
    public List<String> active_modifiers;

    // role-queue 排位前在游戏内勾选的位置 (m_eLaneSelectionFlags)
    // 1=pos1 / 2=pos3 / 4=mid / 8=pos4 / 16=pos5
    public Integer lane_selection_flags;

    public Entry() {
    }

    public Entry(Integer time) {
        this.time = time;
    }

    @Override
    protected Object clone() throws CloneNotSupportedException {
        return super.clone();
    }
}
