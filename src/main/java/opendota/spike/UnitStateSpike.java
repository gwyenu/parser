package opendota.spike;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import skadistats.clarity.model.*;
import skadistats.clarity.processor.entities.*;
import skadistats.clarity.processor.gameevents.OnCombatLogEntry;
import skadistats.clarity.processor.reader.*;
import skadistats.clarity.processor.runner.*;
import skadistats.clarity.source.MappedFileSource;
import skadistats.clarity.wire.shared.common.proto.CommonNetworkBaseTypes.CNETMsg_Tick;
import skadistats.clarity.wire.shared.demo.proto.Demo.CDemoFileHeader;
import skadistats.clarity.wire.shared.demo.proto.Demo.CDemoFileInfo;

/** Isolated replay experiment. Never calls the production parser or a database. */
@UsesEntities
public class UnitStateSpike {
    private final Path output;
    private final PrintWriter events;
    private final PrintWriter combat;
    private final Map<Integer, String> labels = new TreeMap<>();
    private final Map<Integer, Long> previous = new HashMap<>();
    private final Set<String> dumped = new HashSet<>();
    private int serverTick;
    private long ticks, syntheticTicks, changes, activeChanges, observations, missing;
    private double start;
    private double end = Double.NaN;
    private double tickMillis;
    private int build, version;
    private String stateProperty;

    UnitStateSpike(Path output, Path enumFile) throws IOException {
        this.output = output;
        Files.createDirectories(output);
        events = new PrintWriter(Files.newBufferedWriter(output.resolve("state-changes.csv")));
        events.println("tick,server_tick,game_seconds,time,player,hero,handle,property,mask_hex,added_bits,removed_bits,kind,game_state,added_names,removed_names");
        combat = new PrintWriter(Files.newBufferedWriter(output.resolve("combat-log.csv")));
        combat.println("tick,absolute_seconds,game_seconds,time,type,attacker,target,inflictor,target_hero,target_illusion,value,stun_duration");
        for (String line : Files.readAllLines(enumFile)) {
            if (line.isBlank() || line.startsWith("#")) continue;
            String[] fields = line.split("\t");
            labels.put(Integer.parseInt(fields[0]), fields[1]);
        }
    }

    @OnMessage(CNETMsg_Tick.class)
    public void serverTick(CNETMsg_Tick message) { serverTick = message.getTick(); }

    @OnMessage(CDemoFileHeader.class)
    public void header(CDemoFileHeader message) throws IOException {
        Files.writeString(output.resolve("header.txt"), message.toString());
    }

    @OnMessage(CDemoFileInfo.class)
    public void info(CDemoFileInfo message) throws IOException {
        Files.writeString(output.resolve("file-info.txt"), message.toString());
    }

    @OnCombatLogEntry
    public void combat(Context ctx, CombatLogEntry entry) {
        // Keep raw events for independent time/source comparison; no modifier-name classification.
        if (start <= 0) return;
        double time = entry.getTimestamp() - start;
        combat.printf(Locale.ROOT, "%d,%.6f,%.6f,%s,%s,%s,%s,%s,%s,%s,%d,%.6f%n",
                ctx.getTick(), (double) entry.getTimestamp(), time, clock(time), entry.getType(),
                entry.getAttackerName(), entry.getTargetName(), entry.getInflictorName(),
                entry.isTargetHero(), entry.isTargetIllusion(), entry.getValue(), (double) entry.getStunDuration());
    }

    private Object property(Entity e, String name) {
        return e != null && e.hasProperty(name) ? e.getProperty(name) : null;
    }

    private void dump(Entity e) throws IOException {
        if (!dumped.add(e.getDtClass().getDtName())) return;
        try (PrintWriter w = new PrintWriter(Files.newBufferedWriter(output.resolve(e.getDtClass().getDtName() + ".properties.tsv")))) {
            w.println("property\tschema_type\tjava_type\tfirst_value");
            var it = e.getState().fieldPathIterator();
            while (it.hasNext()) {
                var fp = it.next();
                String name = e.getDtClass().getNameForFieldPath(fp);
                Object value = e.getPropertyForFieldPath(fp);
                w.printf("%s\t%s\t%s\t%s%n", name, e.getDtClass().s2().getTypeForFieldPath(fp.s2()),
                        value == null ? "null" : value.getClass().getName(), value);
                if (name.toLowerCase(Locale.ROOT).contains("unitstate")) {
                    System.out.println(e.getDtClass().getDtName() + " " + name + " " + value);
                    if (value instanceof Long) stateProperty = name;
                }
            }
            var serializer = e.getDtClass().s2().getSerializer();
            for (int i = 0; i < serializer.getFieldCount(); i++) {
                w.printf("SCHEMA:%s\t%s\t\t%n", serializer.getFieldName(i), serializer.getField(i).getType());
            }
        }
    }

    private static String bits(long mask) {
        StringJoiner result = new StringJoiner("|");
        for (int i = 0; i < Long.SIZE; i++) if ((mask & (1L << i)) != 0) result.add(Integer.toString(i));
        return result.toString();
    }

    private String names(long mask) {
        StringJoiner result = new StringJoiner("|");
        for (int i = 0; i < Long.SIZE; i++) if ((mask & (1L << i)) != 0)
            result.add(labels.getOrDefault(i, "UNKNOWN_BIT_" + i));
        return result.toString();
    }

    private static String clock(double seconds) {
        String sign = seconds < 0 ? "-" : "";
        long millis = Math.round(Math.abs(seconds) * 1000);
        return String.format(Locale.ROOT, "%s%02d:%02d.%03d", sign, millis / 60000, millis / 1000 % 60, millis % 1000);
    }

    @OnTickEnd
    public void tick(Context ctx, boolean synthetic) throws IOException {
        if (synthetic) { syntheticTicks++; return; }
        ticks++;
        tickMillis = ctx.getMillisPerTick();
        build = ctx.getBuildNumber();
        version = ctx.getGameVersion();
        Entities entities = ctx.getProcessor(Entities.class);
        Entity rules = entities.getByDtName("CDOTAGamerulesProxy");
        Entity players = entities.getByDtName("CDOTA_PlayerResource");
        Number gameStart = (Number) property(rules, "m_pGameRules.m_flGameStartTime");
        if (gameStart == null || gameStart.doubleValue() <= 0 || players == null) return;
        start = gameStart.doubleValue();
        int gameState = ((Number) property(rules, "m_pGameRules.m_nGameState")).intValue();
        Number gameTime = (Number) property(rules, "m_pGameRules.m_fGameTime");
        double time;
        if (gameTime != null) time = gameTime.doubleValue() - start;
        else {
            boolean paused = Boolean.TRUE.equals(property(rules, "m_pGameRules.m_bGamePaused"));
            Number pauseStart = (Number) property(rules, "m_pGameRules.m_nPauseStartTick");
            Number totalPaused = (Number) property(rules, "m_pGameRules.m_nTotalPausedTicks");
            if (totalPaused == null || paused && pauseStart == null) throw new IllegalStateException("Missing replay clock");
            time = ((paused ? pauseStart.intValue() : serverTick) - totalPaused.intValue()) * ctx.getMillisPerTick() / 1000.0 - start;
        }
        if (gameState >= 6 && Double.isNaN(end)) end = time;
        var serializer = players.getDtClass().s2();
        var paths = players.getState().fieldPathIterator();
        while (paths.hasNext()) {
            var fp = paths.next();
            String name = serializer.getNameForFieldPath(fp);
            if (!name.endsWith(".m_hSelectedHero")) continue;
            int player = Integer.parseInt(name.split("\\.")[1]);
            Number handleValue = players.getPropertyForFieldPath(fp);
            Entity hero = entities.getByHandle(handleValue.intValue());
            if (hero == null || !hero.isActive()) { missing++; continue; }
            dump(hero);
            Number maskValue = stateProperty == null ? null : (Number) property(hero, stateProperty);
            if (maskValue == null) { missing++; continue; }
            observations++;
            long mask = maskValue.longValue();
            Long old = previous.put(hero.getHandle(), mask);
            if (old == null || old != mask) {
                long before = old == null ? 0 : old;
                events.printf(Locale.ROOT, "%d,%d,%.6f,%s,%d,%s,%d,%s,%016x,%s,%s,%s,%d,%s,%s%n", ctx.getTick(), serverTick,
                        time, clock(time), player, hero.getDtClass().getDtName(), hero.getHandle(), stateProperty,
                        mask, bits(mask & ~before), bits(before & ~mask), old == null ? "initial" : "change", gameState,
                        names(mask & ~before), names(before & ~mask));
                if (old != null) { changes++; if (gameState == 5) activeChanges++; }
            }
        }
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 3) throw new IllegalArgumentException("Usage: UnitStateSpike replay.dem output-directory enum.tsv");
        long begin = System.nanoTime();
        var spike = new UnitStateSpike(Path.of(args[1]), Path.of(args[2]));
        try (var source = new MappedFileSource(args[0])) {
            var runner = new SimpleRunner(source);
            runner.runWith(spike);
            spike.events.close();
            spike.combat.close();
            String stats = String.format(Locale.ROOT,
                    "elapsed_seconds=%.3f%nticks=%d%nsynthetic_ticks=%d%nobservations=%d%nchanges=%d%nactive_changes=%d%nmissing=%d%ngame_start=%.6f%ngame_end=%.6f%nclasses=%d%ntick_millis=%.9f%nbuild=%d%ngame_version=%d%n",
                    (System.nanoTime() - begin) / 1e9, spike.ticks, spike.syntheticTicks, spike.observations, spike.changes,
                    spike.activeChanges, spike.missing, spike.start, spike.end, spike.dumped.size(), spike.tickMillis, spike.build, spike.version);
            Files.writeString(spike.output.resolve("summary.txt"), stats);
            System.out.print(stats);
        }
    }
}
