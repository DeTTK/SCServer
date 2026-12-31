package szserver.net;

import com.google.gson.JsonParser;
import java.nio.file.*;
import java.util.*;
import szserver.inventory.*;
import szserver.world.World;

public final class GameRuleTests {
    private static int checks;
    private static void check(boolean ok,String what){checks++;if(!ok)throw new AssertionError(what);}
    private static boolean near(double a,double b){return Math.abs(a-b)<1e-3;}
    public static void main(String[] args)throws Exception{
        artefacts();selling(Path.of(args[0]));mechanics();health();damage();savePoints(Path.of(args[0]).resolve("save-points"));digging();
        System.out.println("GameRuleTests: "+checks+" checks passed");
    }
    private static void artefacts(){
        long now=1_800_000_000_000L,hour=3_600_000L;Map<String,Object> plain=Map.of();
        check(ItemCare.artefactPrice(1000,plain,now)==1000,"plain artefact");
        check(ItemCare.artefactPrice(1000,Map.of("spawn_time",now-hour),now)==1300,"fresh");
        check(ItemCare.artefactPrice(1000,Map.of("spawn_time",now-5*hour),now)==1100,"less than twelve hours old");
        check(ItemCare.artefactPrice(1000,Map.of("spawn_time",now-13*hour),now)==1000,"old");
        check(ItemCare.artefactPrice(1000,Map.of(ServicePackets.QUALITY,2),now)==2250,"quality");
        check(ItemCare.artefactPrice(1000,Map.of(ServicePackets.POTENTIAL,5),now)==1500,"potential");
        check(ItemCare.artefactPrice(1000,Map.of(ServicePackets.MAX_LOST,.25),now)==750,"worn out");
        check(ItemCare.artefactPrice(1000,Map.of(ServicePackets.RESEARCHED,-2.),now)==500&&ItemCare.artefactPrice(1000,Map.of(ServicePackets.RESEARCHED,9.),now)==1500,"researched properties");
        check(ItemCare.artefactPrice(1000,Map.of(ServicePackets.QUALITY,6,ServicePackets.POTENTIAL,15,"spawn_time",now),now)==20_000,"price cap");
        check(ItemCare.artefactPrice(1000,Map.of("art_type",1,ServicePackets.QUALITY,6),now)==1,"marked artefact");
    }
    private static void selling(Path dir)throws Exception{
        Path items=Files.createTempDirectory(dir,"rules").resolve("items.json");
        Files.writeString(items,"{\"1\":{\"type\":\"artefakt\"},\"2\":{\"type\":\"armor\",\"rank\":\"VETERAN\"},\"3\":{\"type\":\"armor\"}}");
        var catalog=TestCatalog.current(items);var care=new ItemCare(catalog,items.resolveSibling("care.json"));
        check(care.accepts(null,2,Map.of())&&care.accepts("VETERAN",2,Map.of())&&!care.accepts("STALKER",2,Map.of())&&care.accepts("STALKER",3,Map.of()),"rank limit of a mechanic");
        check(!care.accepts(null,2,Map.of(ServicePackets.LOST,.9,ServicePackets.MAX_LOST,.86))&&care.accepts(null,2,Map.of(ServicePackets.LOST,.9,ServicePackets.MAX_LOST,.85)),"15 percent of the maximum left");
        var one=new Inventory.Address(1,0,0);var two=new Inventory.Address(1,0,1);
        var good=new ItemStack(1,1,0,new byte[]{1});var poor=new ItemStack(1,1,0,new byte[]{2});
        var inv=Inventory.restore(catalog,Map.of(one,good,two,poor),1);
        var refs=List.of(new VendorCart.Ref(one,good,1),new VendorCart.Ref(two,poor,1));
        var sale=TradePlans.sell(inv,refs,List.of(new Traders.Offer(1,1,100,"artefacts")),i->true,(stack,base)->stack.state()[0]==1?base*3:base/2);
        check(sale.payment()==350,"every piece has its own price");
        check(TradePlans.sell(inv,refs,List.of(new Traders.Offer(1,1,100,"artefacts")),i->true).payment()==200,"plain goods");
        var empty=TradePlans.sell(inv,refs,List.of(new Traders.Offer(1,1,100,"artefacts")),i->true,(stack,base)->stack.state()[0]==1?base:0);
        check(empty.payment()==100&&empty.plan().after().at(two)!=null,"a worthless thing is not taken");
    }
    private static void mechanics(){
        check("STALKER".equals(ItemCare.mechanicRank("csky"))&&"STALKER".equals(ItemCare.mechanicRank("lodochnaya")),"swamp mechanics");
        check("VETERAN".equals(ItemCare.mechanicRank("garage"))&&"VETERAN".equals(ItemCare.mechanicRank("foton2")),"roadside mechanics");
        check(ItemCare.mechanicRank("rostok")==null&&ItemCare.mechanicRank(null)==null,"no limit elsewhere");
    }
    private static void health(){
        var rules=new HealthRules(1,5,.2f);Map<String,Float> strong=Map.of("health_bonus",50f);
        check(near(HealthRules.instant(50,Map.of(),20),70)&&near(HealthRules.instant(50,strong,20),80),"healing in percent of the maximum");
        check(near(rules.step(50,100,Map.of(),60,1),52.5)&&near(rules.step(50,150,strong,60,1),53.75),"regeneration in percent of the maximum");
        check(near(rules.step(50,100,Map.of("heal_efficiency",100f),60,1),52.5),"healing bonus leaves regeneration alone");
        check(near(rules.step(50,100,Map.of("heal_efficiency",100f,"artefakt_heal",2f),60,1),56.5),"healing bonus on healing");
        for(String kind:List.of("RADIATION","THERMAL","BIOLOGICAL","PSYCHO","FROST"))check(DeathSource.sickness(kind).contamination(),kind);
        for(String kind:List.of("TOXIC","BLEEDING","COMBUSTION"))check(!DeathSource.sickness(kind).contamination(),kind);
        check(!DeathSource.BULLET.contamination(),"bullet");
        check(Overload.of(83.2f,100)==Overload.LIGHT&&Overload.of(91.7f,100)==Overload.HARD,"overload levels");
    }
    private static void damage(){
        var gun=WeaponProfile.from(JsonParser.parseString("{\"clip_size\":30,\"bullets_id\":1,\"damage\":10,\"rate_of_fire\":600,\"head_damage_modifier\":1.12,\"limbs_damage_modifier\":1.6}").getAsJsonObject());
        check(near(gun.headMultiplier(),1.4)&&near(gun.limbMultiplier(),.8),"factor of the body part and of the weapon");
    }
    private static void savePoints(Path configs)throws Exception{
        Path file=configs.resolve("assets/bundle/savepoints.json");Files.createDirectories(file.getParent());
        Files.writeString(file,"[{\"id\":\"fallback_stalkers\",\"rules\":[{\"type\":\"player_alliance\",\"alliance_id\":\"stalkers\",\"relation\":\"ally\"}],\"respawn_position\":{\"pos\":[1,2,3]},\"area_region\":\"a\"},"
            +"{\"id\":\"savepoint_merc\",\"rules\":[{\"type\":\"player_alliance\",\"alliance_id\":\"merc\"}],\"respawn_position\":{\"pos\":[4,5,6]},\"area_region\":\"b\"},"
            +"{\"id\":\"savepoint_rostok\",\"rules\":[],\"respawn_position\":{\"pos\":[7,8,9]},\"area_region\":\"c\"},{\"id\":\"savepoint_quest\",\"respawn_position\":{\"pos\":[0,0,0]}}]");
        var points=new SavePoints(configs);check(points.error().isEmpty()&&points.size()==3,"bases only "+points.error());
        check(new World.Vec(1,2,3).equals(points.of("csky","stalker"))&&points.of("csky","duty")!=null&&points.of("csky","bandit")==null,"allies");
        check(points.of("merc","merc")!=null&&points.of("merc","bandit")==null,"own faction only");
        check(points.of("rostok","bandit")!=null&&points.of("quest","bandit")==null&&points.of("nowhere","stalker")==null,"open to all, unknown");
    }
    private static void digging(){
        check(LootTables.scanRadius(10052,true)==30&&LootTables.scanRadius(10051,true)==8&&LootTables.scanRadius(10050,true)==10&&LootTables.scanRadius(10050,false)==25&&LootTables.metalDetector(10053)&&!LootTables.metalDetector(10054),"detector radius");
        check(LivingWorld.patrolDistance(true)==125&&LivingWorld.patrolDistance(false)==100,"patrol distance");
    }
}
