package szserver.net;

import com.google.gson.*;
import java.util.*;

public final class ArmourPlatesTests {
    private static int checks;
    private static void check(boolean ok,String what){checks++;if(!ok)throw new AssertionError(what);}
    private static void near(String what,double expected,double actual){checks++;if(!(Math.abs(expected-actual)<=1e-6))throw new AssertionError(what+": expected "+expected+", got "+actual);}
    private static JsonObject json(String text){return JsonParser.parseString(text).getAsJsonObject();}
    private static final JsonObject NONE=new JsonObject(),CERAMIC=json("{\"type\":\"armor_plate\",\"item_id\":11913,\"armor\":120,\"damage_absorb_factor\":80,\"fragility\":0,\"armor_type\":\"bullet\"}");
    public static void main(String[] args)throws Exception{
        reading();shares();wear();breaking();suits();tags();
        System.out.println("ArmourPlatesTests: "+checks+" checks passed");
    }
    private static void reading(){
        var p=ArmourPlates.plate(CERAMIC,.25);near("points",120,p.armour());near("share",.8,p.absorb());near("points left",90,p.left());near("tag",.25,p.lost());check(!p.broken(),"works");
        near("whole points only",157,ArmourPlates.plate(json("{\"type\":\"armor_plate\",\"armor\":157.5}"),0).armour());
        near("usual share",.2,ArmourPlates.plate(json("{\"type\":\"armor_plate\",\"armor\":10}"),0).absorb());
        check(ArmourPlates.plate(CERAMIC,1).broken()&&ArmourPlates.plate(CERAMIC,7).broken()&&ArmourPlates.plate(CERAMIC,-1).left()==120,"tag out of range");
        check(ArmourPlates.plate(json("{\"type\":\"armor\",\"armor\":10}"),0)==null&&ArmourPlates.plate(null,0)==null&&ArmourPlates.plate(json("{\"type\":\"armor_plate\"}"),0)==null,"no plate");
        check(ArmourPlates.switchTime(CERAMIC)==2000&&ArmourPlates.switchTime(json("{\"switch_cooldown_ms\":500}"))==500,"time to put it in");
    }
    private static void shares(){
        var plate=ArmourPlates.plate(CERAMIC,0);
        var hit=ArmourPlates.absorb(50,plate,NONE,NONE);near("absorbed",40,hit.absorbed());near("rest",10,hit.damage());near("durability",80,hit.plate().left());near("factor",.2,hit.through());check(!hit.broken(),"holds");
        near("10 % penetration: 80 becomes 72",36,ArmourPlates.absorb(50,plate,json("{\"penetrating\":10}"),NONE).absorbed());
        near("negative penetration: 80 becomes 96",48,ArmourPlates.absorb(50,plate,json("{\"penetrating\":-20}"),NONE).absorbed());
        near("never more than the shot",0,ArmourPlates.absorb(50,plate,json("{\"penetrating\":-50}"),NONE).damage());
        near("gun and round are added",50*.8*.15,ArmourPlates.absorb(50,plate,json("{\"penetrating\":10}"),json("{\"plate_penetrating\":75}")).absorbed());
        var through=ArmourPlates.absorb(50,plate,json("{\"penetrating\":100}"),NONE);check(through.absorbed()==0&&through.damage()==50&&through.plate().left()==120&&!through.broken(),"full penetration leaves the plate alone");
        near("bonus of a module",50*.8*.7,ArmourPlates.absorb(50,plate,ArmourPlates.shot(NONE,NONE).bonus(30,0)).absorbed());
    }
    private static void wear(){
        var plate=ArmourPlates.plate(CERAMIC,0);
        near("round, percent",120-40*.75,ArmourPlates.absorb(50,plate,json("{\"armor_plate_damage\":-25}"),NONE).plate().left());
        near("gun, factor",120-40*1.5,ArmourPlates.absorb(50,plate,NONE,json("{\"armor_plate_damage\":1.5}")).plate().left());
        near("both",120-40*2.5,ArmourPlates.absorb(50,plate,json("{\"armor_plate_damage\":100}"),json("{\"armor_plate_damage\":1.5}")).plate().left());
        near("module",120-40*.27292,ArmourPlates.absorb(50,plate,ArmourPlates.shot(NONE,NONE).bonus(0,-72.708)).plate().left());
        near("never repaired by a shot",120,ArmourPlates.absorb(50,plate,ArmourPlates.shot(NONE,NONE).bonus(0,-300)).plate().left());
        near("text instead of a number",80,ArmourPlates.absorb(50,plate,json("{\"armor_plate_damage\":\"<default>\"}"),json("{\"armor_plate_damage\":\"<default>\"}")).plate().left());
        // The sum of pellets costs the same as pellet by pellet.
        var one=plate;double sum=0;for(int i=0;i<8;i++){var h=ArmourPlates.absorb(10,one,NONE,NONE);one=h.plate();sum+=h.damage();}var all=ArmourPlates.absorb(80,plate,NONE,NONE);near("pellets, durability",all.plate().left(),one.left());near("pellets, damage",all.damage(),sum);
    }
    private static void breaking(){
        var last=ArmourPlates.plate(CERAMIC,.9);
        var hit=ArmourPlates.absorb(50,last,NONE,NONE);near("takes what is left",12,hit.absorbed());near("the rest goes on",38,hit.damage());check(hit.broken()&&hit.plate().broken()&&hit.plate().lost()==1,"broken");
        var after=ArmourPlates.absorb(50,hit.plate(),NONE,NONE);check(after.damage()==50&&after.absorbed()==0&&!after.broken(),"a broken plate does nothing");
        var heavy=ArmourPlates.absorb(100,ArmourPlates.plate(CERAMIC,0),NONE,json("{\"armor_plate_damage\":100}"));near("still holds this shot",20,heavy.damage());check(heavy.broken(),"heavy gun");
        check(ArmourPlates.absorb(50,null,NONE,NONE).through()==1&&ArmourPlates.absorb(0,last,NONE,NONE).through()==1&&ArmourPlates.absorb(Double.NaN,last,NONE,NONE).damage()==0,"nothing to do");
        double damage=0;int shots=0;for(var p=ArmourPlates.plate(CERAMIC,0);!p.broken();shots++){var h=ArmourPlates.absorb(40,p,NONE,NONE);p=h.plate();damage+=h.absorbed();}check(shots==4&&Math.abs(damage-120)<1e-9,"a plate takes its durability in damage");
    }
    private static void suits(){
        var suit=json("{\"type\":\"armor\",\"plate_slots\":1}");
        check(ArmourPlates.slots(suit)==1&&ArmourPlates.slots(CERAMIC)==0&&ArmourPlates.slots(json("{\"type\":\"armor\"}"))==0&&ArmourPlates.slots(json("{\"type\":\"armor\",\"plate_slots\":99}"))==16,"slots");
        check(ArmourPlates.fits(suit,CERAMIC,0)&&!ArmourPlates.fits(suit,CERAMIC,1)&&!ArmourPlates.fits(suit,CERAMIC,-1)&&!ArmourPlates.fits(suit,suit,0)&&!ArmourPlates.fits(null,CERAMIC,0),"fits");
        check(ArmourPlates.fits(json("{\"type\":\"armor\",\"plate_slots\":1,\"compatible_plates\":[1,11913]}"),CERAMIC,0)&&!ArmourPlates.fits(json("{\"type\":\"armor\",\"plate_slots\":1,\"compatible_plates\":[1]}"),CERAMIC,0),"list of plates");
    }
    private static Map<String,Object> item(int id){var m=new LinkedHashMap<String,Object>();m.put("id",(short)id);return m;}
    private static void tags()throws Exception{
        var suit=item(11001);var plate=item(11913);check(ArmourPlates.installed(suit,0)==null&&ArmourPlates.put(suit,null,0)==null&&!suit.containsKey("tag"),"empty suit stays as it is");
        check(ArmourPlates.put(suit,plate,0)==null&&ArmourPlates.installed(suit,0)==plate&&ArmourPlates.id(plate)==11913,"put in");
        near("new",0,ArmourPlates.lost(plate));ArmourPlates.lost(plate,.4);near("worn",.4,ArmourPlates.lost(ArmourPlates.installed(suit,0)));
        var other=item(11904);check(ArmourPlates.put(suit,other,0)==plate&&ArmourPlates.installed(suit,0)==other,"exchange gives the old one back");
        check(ArmourPlates.put(suit,null,0)==other&&ArmourPlates.installed(suit,0)==null&&!((Map<?,?>)suit.get("tag")).containsKey("attach"),"taken out");
        @SuppressWarnings("unchecked") var tag=(Map<String,Object>)suit.get("tag");tag.put("attach",new LinkedHashMap<>(Map.of("style",item(5))));ArmourPlates.put(suit,plate,0);ArmourPlates.put(suit,null,0);check(((Map<?,?>)tag.get("attach")).size()==1,"skins stay");
        try{ArmourPlates.put(suit,plate,16);check(false,"slot number");}catch(IllegalArgumentException expected){checks++;}
        check(ArmourPlates.id(item(40000))==40000,"high item numbers");
    }
}
