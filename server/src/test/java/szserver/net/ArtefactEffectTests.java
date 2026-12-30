package szserver.net;

import java.nio.ByteBuffer;
import java.util.*;

/** Totals of artefacts, medicine and contamination reach the player: stamina, speed, reactions, stopping power. */
public final class ArtefactEffectTests {
    private static void near(String what,double expected,double actual){if(Math.abs(expected-actual)>1e-3)throw new AssertionError(what+": expected "+expected+", got "+actual);}
    private static void check(String what,boolean ok){if(!ok)throw new AssertionError(what);}
    public static void main(String[] args){
        byte[] template=new byte[PlayerMovementConfiguration.BYTES];var t=ByteBuffer.wrap(template);t.putFloat(14,1);t.putFloat(28,1);
        var plain=ByteBuffer.wrap(PlayerMovementConfiguration.project(template,Map.of(),1));
        near("no bonus: recovery",0,plain.getFloat(10));near("no bonus: use",1,plain.getFloat(14));near("no bonus: speed",1,plain.getFloat(28));
        var worn=ByteBuffer.wrap(PlayerMovementConfiguration.project(template,Map.of("stamina_regeneration_bonus",3.33f,"secondary_speed_modifier",-20f,"speed_modifier",1.1f,"sprint_speed_modifier",1.5f,"stamina_consume_modifier",-25f),1.2f));
        near("recovery for the client",3.33,worn.getFloat(10));near("use of stamina",.75,worn.getFloat(14));near("slower by contamination",.8,worn.getFloat(28));
        near("speed",1.011,worn.getFloat(1));near("size of the bar",1.2,worn.getFloat(6));near("running",.015,worn.getFloat(24));
        near("never backwards",0,ByteBuffer.wrap(PlayerMovementConfiguration.project(template,Map.of("secondary_speed_modifier",-150f),1)).getFloat(28));

        var stamina=new StaminaRules(.1f,.08f,.04f,-.05f,.02f);
        near("standing",.1,stamina.step(0,1,0,Map.of(),1));near("one bracelet",.1666,stamina.step(0,1,0,Map.of("stamina_regeneration_bonus",3.33f),1));
        near("contamination stops the recovery, no drain",.5,stamina.step(.5f,1,0,Map.of("stamina_regeneration_bonus",-20f),1));
        near("running is not changed by the recovery",.45,stamina.step(.5f,1,5,Map.of("stamina_regeneration_bonus",10f),1));

        var stats=Map.of("reaction_to_burn",3f,"reaction_to_tear",-2f,"health_bonus",10f);var reactions=new Reactions();
        check("other damage",!reactions.hit("ELECTROSHOCK",stats,1000)&&!reactions.hit("",stats,1000)&&reactions.add(stats,1000)==stats);
        check("first burn",reactions.hit("BURN",stats,1000));check("second burn only makes it longer",!reactions.hit("BURN",stats,5000));
        near("vitality",13,reactions.add(stats,6000).get("health_bonus"));near("recovery",3,reactions.add(stats,6000).get("stamina_regeneration_bonus"));
        check("two kinds",reactions.hit("TEAR",stats,6000));near("they add up",11,reactions.add(stats,6000).get("health_bonus"));
        check("still running",!reactions.ended(24_999));check("burn ends",reactions.ended(25_000));near("only the other one",8,reactions.add(stats,25_500).get("health_bonus"));
        check("kinds of damage",Reactions.channel(DeathSource.FIRE).equals("BURN")&&Reactions.channel(DeathSource.MELEE).equals("TEAR")&&Reactions.channel(DeathSource.mob("dog")).equals("TEAR")&&Reactions.channel(DeathSource.BULLET).isEmpty()&&Reactions.channel(null).isEmpty());

        var none=Map.<String,Float>of();var rules=new SicknessRules(List.of(
            new SicknessRules.Profile("STOPPING","stp",0,"stopping_accumulation","stopping_protection","stopping_dmg_factor",List.of(0f,12.86f),List.of(0f,0f,0f),0,.03f,200,20,25,1,List.of(none,Map.of("secondary_speed_modifier",-5f),Map.of("secondary_speed_modifier",-10f))),
            new SicknessRules.Profile("PSYCHO","psy",1,"psycho_accumulation","psycho_protection","psycho_dmg_factor",List.of(0f),List.of(0f,0f),.5f,0,100000,20,0,1,List.of(none,none))));
        var empty=rules.empty("STOPPING");
        near("30 damage, 40 stopping power",12,rules.stop(empty,none,12).power());near("laceration 100",6,rules.stop(empty,Map.of("tear_dmg_factor",100f),12).power());
        near("stability 50",6,rules.stop(empty,Map.of("stopping_protection",50f),12).power());near("at most",200,rules.stop(new SicknessRules.State(195,20,25),none,50).power());
        var hit=rules.stop(empty,none,20);near("slower",-10,rules.stats(Map.of("STOPPING",hit)).get("secondary_speed_modifier"));
        for(int i=0;i<26;i++)hit=rules.step("STOPPING",hit,none,0).after();near("over after 1.25 s",0,hit.power());
        near("own dose in a zone the suit blocks still goes down",9.77,rules.step("PSYCHO",new SicknessRules.State(10,20,0),Map.of("psycho_protection",200f,"psycho_accumulation",.27f),5,1,true).after().power());
        near("own dose in a zone that gets through",12.77,rules.step("PSYCHO",new SicknessRules.State(10,20,0),Map.of("psycho_protection",50f,"psycho_accumulation",.27f),5,1,true).after().power());
        var gun=com.google.gson.JsonParser.parseString("{\"stopping_power\":30}").getAsJsonObject();var shell=com.google.gson.JsonParser.parseString("{\"num_bullets\":8,\"stopping_power\":10}").getAsJsonObject();
        near("one pellet",40,MutantDamage.stopping(gun,shell));
        double[] weights={4096,1024,256,64,16,4};var random=new Random(5);
        for(var zone:Artefacts.ZONE.entrySet()){int[] seen=new int[6];for(int i=0;i<20000;i++)seen[Artefacts.quality(weights,zone.getValue(),5,random)]++;
            for(int q=0;q<6;q++)check(zone.getKey()+" quality "+q,(zone.getValue()[q+1]==0)==(seen[q]==0)||q==5);}
        int[] far=new int[6];for(int i=0;i<200000;i++)far[Artefacts.quality(weights,Artefacts.ZONE.get("zaton"),5,random)]++;check("legendary in the far north",far[5]>500&&far[5]<950&&far[0]>140000);
        for(int i=0;i<2000;i++)check("limit of the settings",Artefacts.quality(weights,Artefacts.ZONE.get("zaton"),2,random)<=2);
        System.out.println("PASS artefact effects: stamina recovery, slow-down, reactions, stopping power, blocked zones; quality per location");
    }
}
