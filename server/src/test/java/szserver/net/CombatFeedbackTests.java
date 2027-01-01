package szserver.net;

import com.google.gson.JsonObject;
import java.io.*;
import java.nio.ByteBuffer;
import java.util.UUID;

public final class CombatFeedbackTests {
    private static void check(boolean ok){if(!ok)throw new AssertionError();}
    private static DataInputStream payload(byte[] frame,int id)throws IOException{
        var b=ByteBuffer.wrap(frame);
        int size=Wire.varint(b);
        check(size==2*b.remaining()&&Wire.varint(b)==id);
        return new DataInputStream(new ByteArrayInputStream(frame,b.position(),b.remaining()));
    }
    private static void death(DeathSource cause,String attacker,int category,String key)throws Exception{
        String name="Игрок";
        var data=payload(GamePackets.death(cause,name,attacker,"bandits",new double[3]),5);
        check(data.readUTF().equals("1695366012"));
        data.skipNBytes(29);
        check(data.readUnsignedByte()==1&&data.readUnsignedByte()==255&&data.readUTF().equals(key));
        boolean mob=cause.by()!=null;
        int count=attacker!=null||mob?2:1;
        check(data.readInt()==count&&!data.readBoolean()&&data.readUTF().equals(name));
        if(count==2)check(!data.readBoolean()&&data.readUTF().equals(mob?cause.by():attacker));
        check(data.readInt()==count&&data.readInt()==0&&data.readUTF().equals("entityName"));
        if(count==2)check(data.readInt()==1&&data.readUTF().equals("attackerName"));
        check(data.readUTF().equals(cause.key()));
        check(data.readUTF().equals(attacker==null?"":"bandits")&&data.readInt()==category&&data.readBoolean());
        data.skipNBytes(20);check(data.available()==0);
    }
    public static void main(String[] args)throws Exception{
        for(var cause:new DeathSource[]{DeathSource.NATURAL,DeathSource.SUICIDE,DeathSource.ARTEFACT,DeathSource.EJECTION,
                DeathSource.EXPLOSION,DeathSource.MINE,DeathSource.MELEE,DeathSource.BULLET,DeathSource.FIRE})
            death(cause,null,3,"death.attack."+cause.key()+".subject");
        for(var cause:new DeathSource[]{DeathSource.BULLET,DeathSource.MELEE,DeathSource.FIRE,DeathSource.MINE,
                DeathSource.EXPLOSION,DeathSource.VEHICLE})
            death(cause,"Соперник",0,"death.attack."+cause.key()+".subject.attacker");
        death(DeathSource.ZOMBIE,null,2,"death.attack.mob.subject.attacker");
        death(DeathSource.mob("Упырь"),null,2,"death.attack.mob.subject.attacker");
        death(DeathSource.sickness("BLEEDING").after("Упырь"),null,3,"death.attack.bleeding.subject.attacker");
        check(DeathSource.sickness("RADIATION").after("Упырь").by()==null);
        var bites=new java.util.TreeMap<Float,String>();
        for(String key:szserver.client.MobVisuals.keys().split(", "))for(int step=1;step<WorldLoot.STEPS;step++)check(LivingWorld.toughness(key,step)<LivingWorld.toughness(key,step+1)&&LivingWorld.force(step)<LivingWorld.force(step+1));
        check(WorldLoot.step("bolota")==1&&WorldLoot.step("inflow")==5&&WorldLoot.step("limansk")==6&&WorldLoot.step("zaton")==WorldLoot.STEPS&&WorldLoot.label("kordon")==0&&WorldLoot.label("inflow")==3&&WorldLoot.label("zaton")==4);
        check(LivingWorld.toughness("tushkan",3)<LivingWorld.toughness("dog",3)&&LivingWorld.toughness("dog",3)<LivingWorld.toughness("boar",3));
        String north=szserver.client.MobVisuals.identity("boar",szserver.client.MobVisuals.look("boar","mines")).toString();
        check(szserver.client.MobVisuals.look(north).equals("tier3")&&szserver.client.MobVisuals.species(north).key().equals("boar"));
        check(WorldLoot.tier("bolota")==1&&WorldLoot.tier("svalka")==1&&WorldLoot.tier("les")==WorldLoot.tier("yama")&&WorldLoot.tier("pd")==2&&WorldLoot.tier("mines")==3);
        check(szserver.client.MobVisuals.look("snork","bolota").equals("bolotny_snork")&&szserver.client.MobVisuals.look("snork","bar").isEmpty()&&szserver.client.MobVisuals.look("krovosos","limansk").equals("limansk"));
        for(String key:szserver.client.MobVisuals.keys().split(", ")){var bite=HordeCombat.bite(szserver.client.MobVisuals.identity(key,"").toString());
            check(bite.damage()>HordeCombat.ATTACK.damage());bites.put((float)(bite.damage()/bite.cooldown()),key);}
        check(bites.size()==6&&bites.lastEntry().getValue().equals("krovosos")&&bites.firstEntry().getValue().equals("tushkan"));

        var anomalyKeys=java.util.Map.ofEntries(
            java.util.Map.entry("tramp","trampoline"),java.util.Map.entry("funnel","blackhole"),
            java.util.Map.entry("stasis","zastoy"),java.util.Map.entry("simple_anomaly","anomaly"),
            java.util.Map.entry("electra","electra"),java.util.Map.entry("tesla","tesla"),
            java.util.Map.entry("carousel","carousel"),java.util.Map.entry("steam","steam"),
            java.util.Map.entry("lighter","lighter"),java.util.Map.entry("puh","puh"),
            java.util.Map.entry("circus","circus"),java.util.Map.entry("mirror","mirror"));
        check(anomalyKeys.keySet().equals(szserver.client.AnomalySettings.BEHAVIORS));
        for(var entry:anomalyKeys.entrySet())
            death(DeathSource.anomaly(entry.getKey(),""),null,5,"death.attack."+entry.getValue()+".subject");
        // An arbitrary asset name must not affect the configured death message.
        var object=BoltAnomalyTests.object(new float[]{1,0,0,0,1,0,0,0,1,0,0,0});
        for(String key:new String[]{"kissel","kissel_2"}){
            var properties=new JsonObject();properties.addProperty("death_message",key);
            var definition=new szserver.world.SceneRegistry.Definition(1,object.asset(),"simple_anomaly","",properties);
            var zone=szserver.world.AnomalyZone.from(new szserver.world.ActorSceneObject(definition,object,
                szserver.world.AnomalyZone.indexBounds(definition,object)));
            death(DeathSource.anomaly(zone),null,5,"death.attack."+key+".subject");
        }
        for(String kind:new String[]{"RADIATION","THERMAL","BIOLOGICAL","PSYCHO","ABNORMAL","BLEEDING","FROST","COMBUSTION","GONER"})
            death(DeathSource.sickness(kind),null,3,"death.attack."+kind.toLowerCase(java.util.Locale.ROOT)+".subject");
        death(DeathSource.sickness("TOXIC"),null,3,"death.attack.toxicity.subject");
        death(DeathSource.sickness("STOPPING"),null,3,"death.attack.generic.subject");
        var marker=payload(GamePackets.objectHit(),131);
        check(marker.readBoolean()&&!marker.readBoolean()&&marker.readFloat()==0&&marker.readFloat()==0);
        for(int i=0;i<4;i++)check(!marker.readBoolean());
        check(marker.readBoolean()&&marker.readFloat()==0&&marker.readFloat()==0&&marker.readInt()==10);
        check(!marker.readBoolean()&&!marker.readBoolean()&&marker.available()==0);
        var death=UUID.randomUUID();var report=new DeathSource.Report(DeathSource.MELEE,"Игрок","bandits");
        var state=new JsonObject();check(DeathSource.Report.restore(state,death).equals(DeathSource.Report.UNKNOWN));
        state.add(DeathSource.Report.FIELD,report.save(death));
        check(DeathSource.Report.restore(state,death).equals(report));
        check(DeathSource.Report.restore(state,UUID.randomUUID()).equals(DeathSource.Report.UNKNOWN));
        report=new DeathSource.Report(DeathSource.mob("Упырь"),null,"");state.add(DeathSource.Report.FIELD,report.save(death));
        check(DeathSource.Report.restore(state,death).equals(report));
        System.out.println("PASS death cause, localization arguments, killer category, life-scoped recovery and object hitmarker wire");
    }
}
