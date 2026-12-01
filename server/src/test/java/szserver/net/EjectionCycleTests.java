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
        check(!cycle.active()&&cycle.damage(0)==0);
        cycle.start(100);
        check(!cycle.advance(1099)&&cycle.damage(1099)==0);
        check(cycle.advance(1100)&&cycle.phase().name().equals("STORM"));
        check(cycle.damage(2100)==4f&&cycle.damage(2101)==0);
        check(cycle.sheltered(new double[]{2,5,2},"stalkers"));
        check(!cycle.sheltered(new double[]{2,5,2},"bandits"));
        check(cycle.sheltered(new double[]{10,0,15},"bandits"));
        check(!cycle.sheltered(new double[]{15,11,15},"stalkers"));
        check(cycle.advance(4100)&&!cycle.active()&&cycle.damage(5100)==0);
        cycle.start(6000);check(cycle.advance(16000)&&!cycle.active());
        System.out.println("PASS ejection phase boundaries, delayed ticks, damage and faction shelters");
    }
    private static void check(boolean value){if(!value)throw new AssertionError();}
}
