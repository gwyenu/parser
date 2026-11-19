# T005 isolated unit-state experiment

> 2026-11-19 升级 clarity 5.0.1 时移除了 `UnitStateSpike.java`（实验已结束，接口不兼容）。需要复现时从 parser 提交 376d5f5 取回并按 clarity 4 编译。

`UnitStateSpike` uses Clarity 4.0.1 directly. It never invokes `opendota.Parse`, a service, a model, or a database. Production entry points and output formats are unchanged.

Run from the platform root with Java 21:

```sh
JAVA_HOME="$HOME/.sdkman/candidates/java/21.0.11-homebrew" mvn -o -q -f parser/pom.xml compile -Dmaven.test.skip=true
python3 parser/src/main/java/opendota/spike/generate_enum.py \
  parser/src/main/java/opendota/spike/sources/modifierstate-6932.h /tmp/t005-enum.tsv
"$HOME/.sdkman/candidates/java/21.0.11-homebrew/bin/java" -Xmx2g \
  -cp parser/target/classes:parser/target/stats-0.2.0.jar \
  opendota.spike.UnitStateSpike /absolute/replay.dem /new/output/directory /tmp/t005-enum.tsv
python3 parser/src/main/java/opendota/spike/summarize_spike.py /new/output/directory --windows 1600-1700 1960-2020
```

The classpath above uses the existing shaded JAR for dependencies; it does not call its production main. If it is unavailable, obtain the dependency classpath via Maven's `dependency:build-classpath` and use `target/classes` plus that classpath. Do not start or rebuild production services for this experiment. Choose a fresh output directory: the runner writes CSVs there.

The source enum snapshot is from the public engine schema mirror:

- Repository: https://github.com/SteamTracking/GameTracking-Dota2
- Commit: `a7122b414f20d0766e4273dbf7b4eab5611c842a` (2026-09-12).
- Path: `DumpSource2/schemas/client/modifierstate.h`.
- Corresponding `game/dota/steam.inf`: client/server version 6932, version date Sep 11 2026; the development replay identifies itself as `dota_v6932`.
- SHA-256: `13f49f63ad3ac738c21ae86430e513aabd905d93340d6c2f6d0b2bd771a20cae`.

`generate_enum.py` reads the numeric enum automatically; the runner does not contain a modifier/hero/item mapping. Enum values are bit **indices**, not masks. Unmapped bits are named `UNKNOWN_BIT_n`.

The runner enumerates selected-hero handles in `CDOTA_PlayerResource`, dumps available hero property paths and all top-level network schema fields, then reads the observed 64-bit unit-state property at tick end. Synthetic ticks contain no new state and produce no additional observations. State changes use unsigned hexadecimal text to preserve all 64 bits even though Java exposes a signed `Long`. `initial` rows are observations at the first sampled time, not proven state-onset events. Full output includes post-game changes, with `game_state` retained to distinguish them.

The profiler extracts user-supplied half-open windows, writes carry-in observations separately, reconstructs state-bit intervals with censoring flags, and reports integrity statistics on the real replay output. It does not classify modifier names or infer causality. It is an offline data-inspection utility, not an automated test suite.

Limits: replay network sampling can miss changes that begin and end between snapshots; a unit-state mask does not identify who applied the state or why it ended. There is no generic CHANNELING or ETHEREAL bit in this enum. DEBUFF_IMMUNE and MAGIC_IMMUNE are distinct states. See the T005 bridge output README for exact evidence and comparisons.
