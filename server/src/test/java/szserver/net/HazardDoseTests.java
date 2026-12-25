package szserver.net;

import java.nio.file.*;
import java.util.*;

/** Zone level against protection, strongest zone wins, no passive decrease while a zone gets through. */
public final class HazardDoseTests {
    private static void near(String what,double expected,double actual){if(Math.abs(expected-actual)>1e-3)throw new AssertionError(what+": expected "+expected+", got "+actual);}
    public static void main(String[] args)throws Exception{
        var profile=new SicknessRules.Profile("RADIATION","rad",0,"radiation_accumulation","radiation_protection","radiation_dmg_factor",List.of(0f,200f,500f),List.of(0f,0f,1f,1f),.5f,0,100000,20,0,1,List.of(Map.of(),Map.of(),Map.of(),Map.of()));
        var rules=new SicknessRules(List.of(profile));var empty=rules.empty("RADIATION");
        near("unprotected",5,rules.step("RADIATION",empty,Map.of(),5,1,true).after().power());
        near("old callers keep the decrease",4.5,rules.step("RADIATION",empty,Map.of(),5).after().power());
        near("100 protection stops level 1",0,rules.step("RADIATION",empty,Map.of("radiation_protection",100f),5,1,true).after().power());
        near("100 protection halves level 2",12.5,rules.step("RADIATION",empty,Map.of("radiation_protection",100f),25,2,true).after().power());
        near("blocked zone still decays",9.5,rules.step("RADIATION",new SicknessRules.State(10,20,0),Map.of("radiation_protection",300f),125,3,true).after().power());
        Path data=Files.createTempDirectory(Path.of(args[0]),"hazard");var hazards=new Hazards(data,data.resolve("no-configs"));
        if(!hazards.enabled()||!hazards.doses(List.of(),null,0,0,0).isEmpty())throw new AssertionError("no zones, no dose");
        hazards.set(false,2);if(new Hazards(data,data).enabled()||new Hazards(data,data).factor()!=2)throw new AssertionError("settings are kept");
        var gun=com.google.gson.JsonParser.parseString("{\"mobs_damage_multiplier\":2.5,\"stopping_power\":\"<default>\"}").getAsJsonObject();var shell=com.google.gson.JsonParser.parseString("{\"mobs_damage_multiplier\":50,\"stopping_power\":40}").getAsJsonObject();
        near("mutant multiplier",2.5*1.5*1.1,MutantDamage.bullet(gun,shell));near("plain round",1.15,MutantDamage.bullet(new com.google.gson.JsonObject(),com.google.gson.JsonParser.parseString("{\"stopping_power\":50}").getAsJsonObject()));near("knife",1,MutantDamage.melee(gun,true));
        var buckshot=com.google.gson.JsonParser.parseString("{\"num_bullets\":8,\"spread\":50,\"stopping_power\":8.75}").getAsJsonObject();var barrel=com.google.gson.JsonParser.parseString("{\"spread\":0.4,\"hip_spread\":2.75}").getAsJsonObject();
        near("pellets",8,Pellets.count(buckshot));near("one bullet",1,Pellets.count(gun));near("aimed cone",Math.toRadians(.6),Pellets.halfAngle(barrel,buckshot,true));near("hip cone",Math.toRadians(4.125),Pellets.halfAngle(barrel,buckshot,false));near("buckshot against mutants",1.25,MutantDamage.bullet(barrel,buckshot));
        for(double[] aim:new double[][]{{1,0,0},{0,1,0},{0,-1,0},{.6,.48,.64}}){double cone=Math.toRadians(4.125),widest=0;var rays=Pellets.directions(aim,cone,32,7);near("middle pellet",1,rays[0][0]*aim[0]+rays[0][1]*aim[1]+rays[0][2]*aim[2]);
            for(var d:rays){near("unit",1,Math.sqrt(d[0]*d[0]+d[1]*d[1]+d[2]*d[2]));double angle=Math.acos(Math.min(1,d[0]*aim[0]+d[1]*aim[1]+d[2]*aim[2]));widest=Math.max(widest,angle);if(angle>cone+1e-6)throw new AssertionError("pellet outside the cone "+angle);}if(widest<cone*.7)throw new AssertionError("pellets do not spread "+widest);}
        System.out.println("PASS infection dose: level penetration, hold while exposed, saved settings; mutant damage factors; shotgun pellets");
    }
}
