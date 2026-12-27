package szserver.net;

import java.nio.file.Files;
import java.nio.file.Path;

public final class EjectionCycleTests {
    public static void main(String[] args)throws Exception{
        Path root=Files.createTempDirectory("ejection-cycle");
        Path config=root.resolve("assets/bundle/ejection/ejection.json");
        Files.createDirectories(config.getParent());
        Files.writeString(config,"""
            {"locations":{"<ALL>":{"storm_damage_min":2,"storm_damage_max":8}},
             "states":[{"name":"PREPARATION","duration":"PT1S"},{"name":"STORM","duration":"PT3S"}],
             "shelters":[{"cuboids":[[5,7,5,0,3,0]],"factions":["stalkers"]},
             {"polygons":[{"min_y":0,"max_y":10,"bounds":[[10,10],"20 10","20 20",[10,20]]}]}]}
            """);
        var cycle=new EjectionCycle(root);
        var old=new EmissionSchedule(root.resolve("old/events.json"));
        old.load(cycle,100,false);
        check(!old.enabled && old.error.isEmpty());
        old.load(cycle,200,true);
        check(!old.enabled);
        check(!old.scheduled() && !old.due(Long.MAX_VALUE));
        old.setNext(60_200);
        check(!old.enabled && !old.due(60_199) && old.due(60_200));
        var restarted=new EmissionSchedule(root.resolve("old/events.json"));
        restarted.load(cycle,60_300,false);
        check(restarted.due(60_300) && !restarted.enabled);
        restarted.started();
        restarted.load(cycle,60_400,false);
        check(!restarted.scheduled());
        restarted.setNext(70_000);
        restarted.automatic(false,60_500);
        check(!restarted.due(70_001));
        restarted.automatic(true,70_001);
        check(restarted.scheduled() && !restarted.due(70_001));
        restarted.setNext(80_000);
        restarted.started();
        restarted.scheduleAfter(cycle,81_000);
        check(restarted.scheduled() && !restarted.due(81_000));
        var fresh=new EmissionSchedule(root.resolve("new/events.json"));
        fresh.load(cycle,100,true);
        check(fresh.enabled && fresh.nextStart==1_200_100L);
        fresh.load(cycle,200,false);
        check(fresh.enabled && fresh.nextStart==1_200_100L);
        var broken=root.resolve("broken.json");
        Files.writeString(broken,"{broken");
        var bad=new EmissionSchedule(broken);
        bad.load(cycle,100,true);
        check(!bad.enabled && !bad.error.isEmpty() && Files.readString(broken).equals("{broken"));
        check(!cycle.active()&&cycle.damage(0)==0);
        cycle.start(100);
        check(!cycle.advance(1099)&&cycle.damage(1099)==0);
        check(cycle.advance(1100)&&cycle.phase().name().equals("STORM"));
        check(cycle.damage(2100)==4f&&cycle.damage(2101)==0);
        check(cycle.sheltered(new double[]{2,5,2}));
        check(!cycle.sheltered(new double[]{6,5,2}));
        check(cycle.sheltered(new double[]{10,0,15}));
        check(!cycle.sheltered(new double[]{15,11,15}));
        check(cycle.advance(4100)&&!cycle.active()&&cycle.damage(5100)==0);
        cycle.start(6000);check(cycle.advance(16000)&&!cycle.active());
        System.out.println("PASS ejection phase boundaries, delayed ticks, damage and configured shelter geometry");
    }
    private static void check(boolean value){if(!value)throw new AssertionError();}
}
