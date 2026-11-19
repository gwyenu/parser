package opendota.spike;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import skadistats.clarity.model.Entity;
import skadistats.clarity.processor.entities.*;
import skadistats.clarity.processor.reader.*;
import skadistats.clarity.processor.runner.*;
import skadistats.clarity.source.MappedFileSource;
import skadistats.clarity.wire.shared.common.proto.CommonNetworkBaseTypes.CNETMsg_Tick;
import skadistats.clarity.wire.shared.demo.proto.Demo.CDemoFileInfo;

/** Independent interval reader. Does not invoke Parse or change production output. */
@UsesEntities
public final class UnitStateBackfill {
    private final PrintWriter out;
    private final Map<Integer,String> labels = new TreeMap<>();
    private final Map<Integer,Observation> last = new TreeMap<>();
    private final Map<String,Opening> active = new TreeMap<>();
    private final Set<Integer> observedSlots = new TreeSet<>();
    private final Map<Integer,Integer> heroIds = new TreeMap<>();
    private final Path directory;
    private int serverTick, build, gameVersion;
    private double tickMillis;
    private double lastTime = Double.NEGATIVE_INFINITY;
    private long rows, missing;
    private boolean ended;
    private record Observation(int handle,long mask,double time) {}
    private record Opening(int slot,int handle,int bit,double time,boolean missing) {}
    private UnitStateBackfill(Path directory,Path enumFile)throws IOException {
        this.directory=directory;Files.createDirectories(directory);
        out=new PrintWriter(Files.newBufferedWriter(directory.resolve("intervals.csv")));
        out.println("hero_slot,entity_handle,bit,state_name,start_s,end_s,start_missing,end_missing");
        for(String line:Files.readAllLines(enumFile))if(!line.isBlank()&&!line.startsWith("#")) {
            var fields=line.split("\t");labels.put(Integer.parseInt(fields[0]),fields[1]);
        }
    }
    private static Object property(Entity entity,String name){return entity!=null&&entity.hasProperty(name)?entity.getProperty(name):null;}
    @OnMessage(CNETMsg_Tick.class) public void tickMessage(CNETMsg_Tick tick){serverTick=tick.getTick();}
    @OnMessage(CDemoFileInfo.class) public void info(CDemoFileInfo info)throws IOException{Files.writeString(directory.resolve("file-info.txt"),info.toString());}
    private void close(Opening o,double time,boolean missingEnd){
        if(time<o.time())throw new IllegalStateException("Interval time regression");
        out.printf(Locale.ROOT,"%d,%d,%d,%s,%.6f,%.6f,%s,%s%n",o.slot(),o.handle(),o.bit(),labels.getOrDefault(o.bit(),"UNKNOWN_BIT_"+o.bit()),o.time(),time,o.missing(),missingEnd);rows++;
    }
    private void lose(int slot){
        var before=last.remove(slot);if(before==null)return;
        for(int bit=0;bit<Long.SIZE;bit++){var o=active.remove(slot+":"+bit);if(o!=null)close(o,before.time(),true);}
    }
    @OnTickEnd public void tick(Context ctx,boolean synthetic){
        if(synthetic||ended)return;
        build=ctx.getBuildNumber();gameVersion=ctx.getGameVersion();tickMillis=ctx.getMillisPerTick();
        var entities=ctx.getProcessor(Entities.class);
        var rules=entities.stream().filter(skadistats.clarity.processor.entities.Entities.byDtName("CDOTAGamerulesProxy")).findFirst().orElse(null);var players=entities.stream().filter(skadistats.clarity.processor.entities.Entities.byDtName("CDOTA_PlayerResource")).findFirst().orElse(null);
        Number start=(Number)property(rules,"m_pGameRules.m_flGameStartTime");
        if(start==null||start.doubleValue()<=0||players==null)return;
        Number gameTime=(Number)property(rules,"m_pGameRules.m_fGameTime");
        double time;
        if(gameTime!=null)time=gameTime.doubleValue()-start.doubleValue();
        else {
            boolean paused=Boolean.TRUE.equals(property(rules,"m_pGameRules.m_bGamePaused"));
            Number pauseStart=(Number)property(rules,"m_pGameRules.m_nPauseStartTick"),pausedTicks=(Number)property(rules,"m_pGameRules.m_nTotalPausedTicks");
            if(pausedTicks==null||paused&&pauseStart==null)throw new IllegalStateException("Missing replay clock");
            time=((paused?pauseStart.intValue():serverTick)-pausedTicks.intValue())*ctx.getMillisPerTick()/1000.0-start.doubleValue();
        }
        if(time<0)return;
        if(time+0.000001<lastTime)throw new IllegalStateException("Replay clock regression");
        lastTime=time;
        Number state=(Number)property(rules,"m_pGameRules.m_nGameState");
        if(state!=null&&state.intValue()>=6){for(var slot:List.copyOf(last.keySet()))lose(slot);ended=true;return;}
        // The production canonical slot is the ordinal of valid team players in resource-index order.
        var indices=new TreeSet<Integer>();var paths=players.getState().fieldPathIterator();
        while(paths.hasNext()){var fp=paths.next();String name=players.getNameForFieldPath(fp);if(name.endsWith(".m_hSelectedHero"))indices.add(Integer.parseInt(name.split("\\.")[1]));}
        int slot=0;
        for(int index:indices){
            Number team=(Number)property(players,"m_vecPlayerData."+String.format(Locale.ROOT,"%04d",index)+".m_iPlayerTeam");
            if(team==null||(team.intValue()!=2&&team.intValue()!=3))continue;
            int current=slot++;
            Number heroId=(Number)property(players,"m_vecPlayerTeamData."+String.format(Locale.ROOT,"%04d",index)+".m_nSelectedHeroID");
            if(heroId==null)throw new IllegalStateException("Missing selected hero identity");
            Integer previousHero=heroIds.put(current,heroId.intValue());
            if(previousHero!=null&&previousHero!=heroId.intValue())throw new IllegalStateException("Selected hero changed");
            Number handle=(Number)property(players,"m_vecPlayerTeamData."+String.format(Locale.ROOT,"%04d",index)+".m_hSelectedHero");
            var hero=handle==null?null:entities.getByHandle(handle.intValue());
            Number mask=hero==null||!hero.isActive()?null:(Number)property(hero,"m_nUnitState64");
            if(mask==null){missing++;lose(current);continue;}
            var before=last.get(current);
            if(before!=null&&before.handle()!=hero.getHandle()){lose(current);before=null;}
            long old=before==null?0:before.mask(),value=mask.longValue();
            for(int bit=0;bit<Long.SIZE;bit++){
                String key=current+":"+bit;long flag=1L<<bit;
                if((old&flag)!=0&&(value&flag)==0){var opening=active.remove(key);if(opening!=null)close(opening,time,false);}
                if((value&flag)!=0&&(old&flag)==0)active.put(key,new Opening(current,hero.getHandle(),bit,time,before==null));
            }
            last.put(current,new Observation(hero.getHandle(),value,time));observedSlots.add(current);
        }
        if(slot!=10)throw new IllegalStateException("Expected ten selected team heroes, observed "+slot);
    }
    public static void main(String[] args)throws Exception{
        if(args.length!=3)throw new IllegalArgumentException("Usage: replay.dem output-directory enum.tsv");
        var reader=new UnitStateBackfill(Path.of(args[1]),Path.of(args[2]));
        try(var source=new MappedFileSource(args[0])){new SimpleRunner(source).runWith(reader);}
        for(var slot:List.copyOf(reader.last.keySet()))reader.lose(slot);
        reader.out.close();
        var roster=new StringBuilder("hero_slot,hero_id\n");reader.heroIds.forEach((slot,id)->roster.append(slot).append(',').append(id).append('\n'));
        Files.writeString(reader.directory.resolve("roster.csv"),roster.toString());
        if(reader.observedSlots.size()!=10)throw new IllegalStateException("Incomplete hero roster");
        Files.writeString(reader.directory.resolve("summary.json"),"{\"rows\":"+reader.rows+",\"heroSlots\":"+reader.observedSlots.size()+",\"missingObservations\":"+reader.missing+",\"gameEndObserved\":"+reader.ended+",\"build\":"+reader.build+",\"gameVersion\":"+reader.gameVersion+",\"tickMillis\":"+reader.tickMillis+"}\n");
        System.out.println("intervals="+reader.rows+" heroes="+reader.observedSlots.size());
    }
}
