package szserver.net;

import java.io.*;
import java.nio.ByteBuffer;
import java.util.*;
import szserver.client.*;

/** What clients without the Java mods get through the game's own packets. */
public final class ClientParityTests {
    private static void check(boolean ok,String what){if(!ok)throw new AssertionError(what);}
    private static byte[] throwCounters(byte[] component)throws IOException{
        var in=ByteBuffer.wrap(component);check(in.get()==1,"component present");int mask=Wire.varint(in);
        check((mask>>19&3)==3,"throw counters are in the mask");int skip=Integer.bitCount(mask&(1<<19)-1);
        in.position(in.position()+skip);return new byte[]{in.get(),in.get()};
    }
    private static void throwing()throws IOException{
        var animation=new PlayerAnimation();var state=animation.snapshot(0,0,0,0,true,30,false);
        check(Arrays.equals(throwCounters(animation.component(state)),new byte[]{0,0}),"nothing thrown yet");
        animation.prepareThrow();check(Arrays.equals(throwCounters(animation.component(state)),new byte[]{1,0}),"arm drawn back");
        animation.finishThrow();byte[] thrown=animation.component(state);check(Arrays.equals(throwCounters(thrown),new byte[]{1,1}),"released");
        check(PlayerAnimationPackets.bodyHeading(thrown,999)==PlayerAnimationPackets.bodyHeading(PlayerAnimationPackets.component(state),999),"heading does not depend on the counters");
    }
    /** Hit zones without a report of the client: the same for every client. */
    private static void bodies(){
        double[] feet={10,60,20},west={1,0,0};
        check(zone(new double[]{0,61.7,20},west,feet,0,0)==PlayerBody.HEAD,"head of a standing player");
        check(zone(new double[]{0,61.1,20},west,feet,90,0)==PlayerBody.BODY,"chest from the front");
        check(zone(new double[]{0,61.1,20.3},west,feet,90,0)==PlayerBody.LIMB,"arm from the front");
        check(zone(new double[]{0,60.4,20},west,feet,90,0)==PlayerBody.LIMB,"leg");
        check(zone(new double[]{0,61.7,20},west,feet,0,1)==0,"above a crouching player");
        check(zone(new double[]{0,61.25,20},west,feet,0,1)==PlayerBody.HEAD,"head of a crouching player");
        check(zone(new double[]{0,61,20},west,feet,0,7)==0,"above a lying player");
        check(zone(new double[]{0,60.3,20},west,feet,0,7)==PlayerBody.HEAD,"head of a lying player, seen from the side");
        check(zone(new double[]{0,60.2,19.4},west,feet,0,7)==PlayerBody.LIMB||zone(new double[]{0,60.2,19.25},west,feet,0,7)==PlayerBody.BODY,"body behind the head");
        check(zone(new double[]{0,60.2,18.5},west,feet,0,7)==PlayerBody.LIMB,"legs behind the body");
        check(zone(new double[]{0,60.2,21},west,feet,0,7)==0,"nothing in front of the head");
        check(zone(new double[]{0,61.1,21.2},west,feet,90,0)==0,"1.2 m beside the player");
        // A dog at the same place, looking along +z: head in front, chest, over it, beside it.
        check(mutant("dog",60.9,20.6)==PlayerBody.HEAD&&mutant("dog",60.6,19.9)==PlayerBody.BODY&&mutant("dog",61.2,20.6)==0&&mutant("dog",60.6,21.2)==0,"zones of a dog");
        check(mutant("boar",60.8,20.9)==PlayerBody.BODY,"a boar has no head zone, as in the client");
        for(String key:szserver.client.MobVisuals.keys().split(", "))check(mutant(key,60.5,20)!=0||mutant(key,60.9,20)!=0,"body of "+key);
    }
    private static int mutant(String key,double y,double z){var hit=MobBody.hit(key,new double[]{0,y,z},new double[]{-1,0,0},new double[]{-10,60,20},0,.05,100);return hit==null?0:hit.zone();}
    private static int zone(double[] from,double[] way,double[] feet,float yaw,int posture){var hit=PlayerBody.hit(from,way,feet,yaw,posture,1,0,100);return hit==null?0:hit.zone();}
    /** The numbers the client shows for the AKS-74U. */
    private static void distances(){
        var gun=szserver.inventory.WeaponProfile.from(com.google.gson.JsonParser.parseString("{clip_size:30,bullets_id:1,rate_of_fire:650,damage:17.7,damage_distant:12.8,damage_decrease_start:17,damage_decrease_end:71,max_distance:120,head_damage_modifier:1.12,limbs_damage_modifier:1.6}").getAsJsonObject());
        var none=new com.google.gson.JsonObject();Map<String,Float> bare=Map.of(),suit=Map.of("bullet_dmg_factor",150f);
        near(17.7,gun.bulletDamage(10,false,bare,bare,none));near(15.25,gun.bulletDamage(44,false,bare,bare,none));near(12.8,gun.bulletDamage(100,false,bare,bare,none));
        near(1.4,gun.headMultiplier());near(.8,gun.limbMultiplier());near(17.7*1.4,gun.bulletDamage(10,true,bare,bare,none));
        near(17.7/2.5,gun.bulletDamage(10,false,bare,suit,none));
    }
    private static void near(double expected,double actual){check(Math.abs(expected-actual)<.001,expected+" expected, got "+actual);}
    private static void sitting()throws IOException{
        var animation=new PlayerAnimation();animation.sit(new PlayerAnimationPackets.Seat(90,"LRB_1",true));
        check(seat(animation.component(animation.snapshot(0,0,0,0,true,30,false)))==null,"no seat while standing");
        check("90.0 LRB_1 true false".equals(seat(animation.component(animation.snapshot(11,0,0,0,true,30,false)))),"seat of the bench");
        animation.reset();check(seat(animation.component(animation.snapshot(11,0,0,0,true,30,false)))==null,"forgotten");
    }
    /** Bit 26 behind the single bytes. */
    private static String seat(byte[] component)throws IOException{
        var in=ByteBuffer.wrap(component);in.get();int mask=Wire.varint(in);check((mask>>26&1)==1&&(mask>>22&1)==0,"seat is in the mask");in.position(in.position()+Integer.bitCount(mask&(1<<26)-1));
        if(in.get()==0)return null;float yaw=in.getFloat();byte[] type=new byte[in.getShort()];in.get(type);return yaw+" "+new String(type)+" "+(in.get()!=0)+" "+(in.get()!=0);
    }
    private static void names(){
        var random=new Random(5);
        for(String script:List.of("both","latin","cyrillic","?"))for(String word:List.of("","Кот","fox","x!","Слишкомдлинноеслово","Fox7")){
            var names=(List<?>)NameIdeas.reply(Map.of("count","5","script",script,"word",word),n->false,random).get("names");
            check(names.size()==5&&new HashSet<>(names).size()==5,"five different names "+names);
            for(Object name:names)check(((String)name).matches("[A-Z][A-Za-z]{2,15}|[А-ЯЁ][А-Яа-яЁё]{2,15}"),"name after the rules of the client "+name);
        }
        check(((List<?>)NameIdeas.reply(Map.of("count","много"),n->true,random).get("names")).isEmpty(),"taken names are left out");
        check(((List<?>)NameIdeas.reply(Map.of("count","9999"),n->false,random).get("names")).size()<=20,"at most twenty");
    }
    private static void map()throws IOException{
        var in=new DataInputStream(new ByteArrayInputStream(BaseScreens.players(List.of(new BaseScreens.PlayerMarker(7,"Имя","covenant",1,2,-3)))));
        check(in.readInt()==1&&in.readInt()==2_000_007&&in.readBoolean(),"one entry, no role");
        check(in.readFloat()==1&&in.readFloat()==2&&in.readFloat()==-3,"place");
        check(!in.readBoolean()&&in.readUTF().equals("zavet")&&in.readUTF().equals("Имя"),"sign and name");
        check(in.readInt()==0&&!in.readBoolean()&&in.readBoolean()&&!in.readBoolean()&&in.available()==0,"no texts, no barter, table kept");
    }
    private static void boltHit()throws IOException{
        var at=new szserver.world.World.Vec(1,2,3);
        var quiet=new BoltProjectile(6,100,6,16,.98,.5,.6,true,at,new byte[]{1},List.of(),List.of());
        check(GrenadePackets.boltHit(9,at,quiet).length==0,"no effect, no packet");
        byte[] hit=GrenadePackets.boltHit(9,at,new BoltProjectile(6,100,6,16,.98,.5,.6,true,at,new byte[]{1},List.of("effects:a.efkefc"),List.of("stalker:b")));
        var in=ByteBuffer.wrap(hit);int packets=0;while(in.hasRemaining()){int size=Wire.varint(in)>>>1;in.position(in.position()+size);packets++;}
        check(packets==2,"one effect and one sound, got "+packets);
        check(new String(hit,java.nio.charset.StandardCharsets.UTF_8).contains("effects:a.efkefc"),"effect name");
    }
    private static void showcase()throws IOException{
        byte[] page=Wire.bytes(o->{o.writeInt(3);
            o.writeInt(0);o.writeInt(3);o.writeUTF("ach-ga");o.writeUTF("dea");o.writeUTF("dea");o.writeInt(0);
            o.writeInt(1);o.writeInt(5);for(String a:List.of("a","b","c","d","e"))o.writeUTF(a);o.writeInt(0);
            o.writeInt(2);o.writeInt(0);o.writeInt(0);});
        var kept=RustIncoming.showcase(page);
        check(kept.getAsJsonArray("profilePinnedStats").toString().equals("[\"ach-ga\",\"dea\"]"),"statistics once each "+kept);
        check(kept.getAsJsonArray("profilePinnedAchievements").size()==4,"four achievements at most");
        var empty=RustIncoming.showcase(new byte[4]);check(empty.getAsJsonArray("profilePinnedStats").isEmpty()&&empty.getAsJsonArray("profilePinnedAchievements").isEmpty(),"everything taken off");
        for(byte[] bad:List.of(new byte[]{0,0,0,99},new byte[]{0,0,0,1,0,0,0,7,0,0,0,0,0,0,0,0},new byte[]{0,0,0,1})){boolean refused=false;try{RustIncoming.showcase(bad);}catch(IOException no){refused=true;}check(refused,"broken page is refused");}
    }
    /** Own profile record: the same content in the layout of each Rust build. */
    private static void profile()throws IOException{
        byte[] card={9,8,7};
        byte[] kit=Wire.bytes(o->{o.writeUTF("Имя");o.writeUTF("tag");o.writeInt(1);o.writeUTF("ach");o.writeInt(1);o.writeUTF("dea");
            o.writeUTF("stalkers");o.writeUTF("text");o.writeUTF("");o.writeInt(3);o.writeBoolean(false);for(int i=0;i<7;i++)o.writeBoolean(true);
            o.writeInt(0);o.writeBoolean(true);o.writeUTF("");o.writeUTF("");o.writeUTF("");o.writeBoolean(false);o.writeInt(0);o.writeBoolean(false);o.writeInt(0);o.writeBoolean(false);o.writeInt(card.length);o.write(card);});
        for(boolean later:new boolean[]{false,true}){
            byte[] answer=RustRpc.response(false,MailPackets.reply(21,76,kit),later);check(answer!=null,"the client gets an answer");
            var in=Wire.input(answer);check(in.readInt()==21,"same request number");in.readShort();check(in.readUTF().equals("Имя")&&in.readUTF().equals("tag")&&in.readInt()==0,"head");
            if(!later)bars(in);
            check(in.readUTF().equals("stalkers")&&in.readUTF().equals("text")&&in.readUTF().isEmpty()&&in.readInt()==3&&!in.readBoolean(),"side and texts");
            for(int i=0;i<7;i++)check(in.readBoolean(),"nothing worn");check(in.readInt()==0&&in.readBoolean(),"date");
            for(int i=0;i<3;i++)check(in.readUTF().isEmpty(),"text");in.readBoolean();check(in.readInt()==0,"statistics");in.readBoolean();in.readBoolean();check(in.readInt()==0,"achievements");in.readBoolean();
            if(later)bars(in);
            check(Arrays.equals(in.readNBytes(in.readInt()),card),"card");check(in.available()==(later?16:4),"tail");
        }
    }
    private static void bars(DataInputStream in)throws IOException{
        check(in.readInt()==2&&in.readInt()==0&&in.readInt()==1&&in.readUTF().equals("dea")&&in.readInt()==0,"pinned statistic");
        check(in.readInt()==1&&in.readInt()==1&&in.readUTF().equals("ach")&&in.readInt()==0,"pinned achievement");
    }
    /** Day number of the Java client = whole part of (world time + 46666.67) / 160000, of the Rust client = naturalDay. */
    /** Java sends the change of an own attribute by name, Rust by number; both have the same body. */
    private static void ownAttributes(){
        if(szserver.client.GameplayPacketAliases.registered("509412964")!=GameServer.OWN_ATTRIBUTE)throw new AssertionError("own attribute name");
        byte[] on={0,(byte)206,0,0,0,2,0,1},off={0,(byte)206,0,0,0,2,0,0},gone={0,(byte)206,0,0,0,1,1};
        if(!Boolean.TRUE.equals(GameServer.ownSwitch(on,206))||!Boolean.FALSE.equals(GameServer.ownSwitch(off,206)))throw new AssertionError("own attribute value");
        if(GameServer.ownSwitch(on,201)!=null||GameServer.ownSwitch(gone,206)!=null)throw new AssertionError("own attribute id");
    }
    private static void weatherDay(){
        for(long ticks:new long[]{0,500,17900,18100,23999,24000,41900,42100,1_000_007}){
            var clock=new szserver.persistence.EnvironmentClock(ticks,1000,0,1);long java=(long)((clock.clientTicks(1000)+szserver.persistence.EnvironmentClock.NATIVE_DAY_OFFSET)/szserver.persistence.EnvironmentClock.NATIVE_DAY_TICKS);
            check(java==RustWeather.naturalDay(Math.floorDiv(ticks+6000,24000L)),"one weather for both clients at "+ticks+": "+java);
        }
    }
    public static void main(String[] args)throws Exception{ownAttributes();weatherDay();throwing();bodies();distances();sitting();names();map();boltHit();showcase();profile();System.out.println("ClientParityTests PASS");}
}
