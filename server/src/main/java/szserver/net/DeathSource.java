package szserver.net;

import java.io.DataOutput;
import java.io.IOException;
import java.util.Locale;
import java.util.UUID;
import com.google.gson.JsonObject;
import szserver.world.AnomalyZone;

/** Keys from death.attack.* in the native localization. The same key selects the death tip. by = the monster that did it. */
record DeathSource(String key,int category,boolean fatal,String by) {
    /** Kills at once, without a severe injury first (handbook pvp/tyazheloe-ranenie.md). */
    private static final java.util.Set<String> FATAL=java.util.Set.of("generic","ejection","blackhole","zastoy","artefakt",
        "radiation","thermal","biological","psycho","frost","toxicity","bleeding","abnormal","goner","world_border");
    private DeathSource(String key,int category,String by){this(key,category,FATAL.contains(key),by);}
    private DeathSource(String key,int category){this(key,category,null);}
    private DeathSource(String key){this(key,3);} // native OTHER

    static final DeathSource NATURAL=new DeathSource("generic"), MINE=new DeathSource("explosion"),
        EXPLOSION=MINE, MELEE=new DeathSource("melee"), BULLET=new DeathSource("bullet"),
        FIRE=new DeathSource("burn"), EJECTION=new DeathSource("ejection"), SUICIDE=NATURAL,
        ZOMBIE=mob("Зомби"), ARTEFACT=new DeathSource("artefakt"), BORDER=new DeathSource("world_border"),
        VEHICLE=new DeathSource("player"); // no vehicle-specific stock translation

    static DeathSource mob(String name){return new DeathSource("mob",2,name);}
    static DeathSource shotBy(String name){return new DeathSource("bullet",3,name);}
    /** Bleeding to death after the bite of a monster. */
    DeathSource after(String monster){return monster==null||!key.equals("bleeding")?this:new DeathSource(key,category,fatal,monster);}

    /** The same cause when it kills at once: "lethal shot" weapons, the centre of an explosion. */
    DeathSource lethal(boolean yes){return !yes||fatal?this:new DeathSource(key,category,true,by);}

    static DeathSource anomaly(AnomalyZone zone){
        return anomaly(zone.kind(),zone.deathMessage());
    }

    static DeathSource anomaly(String behaviour,String configured){
        if(!configured.isBlank())return new DeathSource(configured,5);
        return new DeathSource(switch(behaviour){
            case "tramp" -> "trampoline";
            case "funnel" -> "blackhole";
            case "stasis" -> "zastoy";
            case "electra","tesla","carousel","steam","lighter","puh","circus","mirror" -> behaviour;
            default -> "anomaly";
        },5); // native GAMEOBJECT
    }

    /** Damage of a contamination does not interrupt regeneration. */
    boolean contamination(){return switch(key){case "radiation","thermal","biological","psycho","frost"->true;default->false;};}
    static DeathSource sickness(String kind){
        return new DeathSource(switch(kind){
            case "TOXIC" -> "toxicity";
            case "STOPPING" -> "generic";
            case "RADIATION","THERMAL","BIOLOGICAL","PSYCHO","ABNORMAL","BLEEDING","FROST","COMBUSTION","GONER" -> kind.toLowerCase(Locale.ROOT);
            default -> "generic";
        });
    }

    /** The last death belongs to the same life as the persisted revival receipt. */
    record Report(DeathSource cause,String attacker,String faction){
        static final String FIELD="lastDeath";
        static final Report UNKNOWN=new Report(NATURAL,null,"");

        JsonObject save(UUID death){
            var row=new JsonObject();
            row.addProperty("death",death.toString());row.addProperty("cause",cause.key());
            row.addProperty("category",cause.category());row.addProperty("faction",faction);
            if(attacker!=null)row.addProperty("attacker",attacker);if(cause.by()!=null)row.addProperty("monster",cause.by());
            return row;
        }

        static Report restore(JsonObject gameplay,UUID death){
            if(death==null||!gameplay.has(FIELD))return UNKNOWN;
            var row=gameplay.getAsJsonObject(FIELD);
            if(!death.toString().equals(row.get("death").getAsString()))return UNKNOWN;
            return new Report(new DeathSource(row.get("cause").getAsString(),row.get("category").getAsInt(),row.has("monster")?row.get("monster").getAsString():null),
                row.has("attacker")?row.get("attacker").getAsString():null,row.get("faction").getAsString());
        }

        byte[] packet(String victim,double[] pos){return GamePackets.death(cause,victim,attacker,faction,pos);}
    }

    void writeSubject(DataOutput out,String victim,String killer)throws IOException{
        String attacker=by!=null?by:killer;
        out.writeByte(1); // TRANSLATION
        out.writeByte(255); // default text style
        out.writeUTF("death.attack."+key+".subject"+(attacker==null?"":".attacker"));
        int count=attacker==null?1:2;
        out.writeInt(count);
        out.writeBoolean(false);out.writeUTF(victim);
        if(attacker!=null){out.writeBoolean(false);out.writeUTF(attacker);}
        out.writeInt(count);
        out.writeInt(0);out.writeUTF("entityName");
        if(attacker!=null){out.writeInt(1);out.writeUTF("attackerName");}
    }
}
