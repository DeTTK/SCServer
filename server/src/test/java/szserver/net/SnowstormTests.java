package szserver.net;

import java.nio.file.Files;
import java.nio.file.Path;

public final class SnowstormTests {
    public static void main(String[] args)throws Exception{
        Path root=Files.createTempDirectory("snowstorm"),config=root.resolve("assets/bundle/snowstorm/snowstorm.json"),file=root.resolve("data/events.json");
        Files.createDirectories(config.getParent());Files.createDirectories(file.getParent());
        Files.writeString(config,"""
            {"delay_after_ejection":["PT3M","PT3M"],"delay_before_ejection":["PT3M","PT3M"],"delay_between_snowstorm":["PT70M","PT70M"],
             "preparation_phase_duration":"PT20S","active_phase_duration":"PT30M","ending_phase_duration":"PT20S","notification_start_time_offset":"PT2M",
             "active_locations":["bar","svalka","north_mines","north_maze_d_c"],"start_alerts":[{}],"end_alerts":[{},{}],
             "locations":{"<ALL>":{"applied_sickness":"frs","applied_sickness_per_second":20,"applied_sickness_limit":50,"light_threshold_for_sickness":10},
              "bar":{"applied_sickness":"frs","applied_sickness_per_second":20,"applied_sickness_limit":100,"light_threshold_for_sickness":10},
              "svalka":{"extends":"bar","applied_sickness_per_second":10},"north_mines":{"applied_sickness":"frs","applied_sickness_per_second":60,"applied_sickness_limit":501,"light_threshold_for_sickness":12}}}
            """);
        Files.writeString(file,"{\"emission\":{\"enabled\":true}}");
        long minute=60_000L,january=1_768_000_000_000L,july=1_783_000_000_000L;
        var storm=new Snowstorm(file,root);storm.load(january,0);
        check(storm.error.isEmpty()&&storm.winterNow(january)&&!storm.winterNow(july)&&storm.nextStart==january+3*minute&&storm.lastEnd==january-70*minute);
        check(Files.readString(file).contains("\"emission\"")&&Files.readString(file).contains("\"snowstorm\""));
        check(!storm.notice(january)&&storm.notice(january+minute)&&!storm.notice(january+minute+1));
        check(!storm.due(january+3*minute-1,0)&&storm.due(january+3*minute,0));
        check(storm.coldAt("bar")==null);
        long at=january+3*minute;storm.begin(at);
        check(storm.phase()==Snowstorm.Phase.PREPARATION&&storm.coldAt("bar")==null&&!storm.advance(at+19_999,0)&&storm.advance(at+20_000,0));
        check(storm.coldAt("svalka").perSecond()==10&&storm.coldAt("svalka").limit()==100&&storm.coldAt("mines").limit()==501&&storm.coldAt("maze").limit()==50&&storm.coldAt("limansk")==null&&storm.coldAt(null)==null);
        check(Snowstorm.dose(storm.coldAt("bar"),0)==1&&Snowstorm.dose(storm.coldAt("bar"),100)<.001f&&Snowstorm.dose(storm.coldAt("bar"),102)==0);
        long done=at+30*minute+40_000;
        check(storm.advance(done-20_000,0)&&storm.phase()==Snowstorm.Phase.ENDING&&storm.advance(done,0)&&!storm.active()&&storm.lastEnd==done&&storm.nextStart==done+70*minute);
        // No storm that would run into the emission; the next one is planned after it.
        storm.emissionEnded(done,done+30*minute);check(storm.nextStart==0&&!storm.scheduled(done));
        storm.emissionEnded(done,done+150*minute);check(storm.nextStart==done+3*minute);
        // Nobody played when it came due: announce first. An emission moved forward cancels it.
        check(!storm.due(done+90*minute,done+150*minute)&&storm.nextStart==done+92*minute&&storm.notice(done+90*minute)&&storm.due(done+92*minute,done+150*minute));
        check(!storm.due(done+92*minute,done+100*minute)&&storm.nextStart==0);
        storm.winter="off";storm.save();var again=new Snowstorm(file,root);again.load(january,0);check(!again.winterNow(january)&&!again.scheduled(january));
        again.setNext(january+minute);check(again.scheduled(january));
        Path broken=root.resolve("broken.json");Files.writeString(broken,"{broken");var bad=new Snowstorm(broken,root);bad.load(january,0);
        check(!bad.enabled&&!bad.error.isEmpty()&&Files.readString(broken).equals("{broken"));
        System.out.println("PASS snowstorm phases, schedule around emissions, cold per location");
    }
    private static void check(boolean value){if(!value)throw new AssertionError();}
}
