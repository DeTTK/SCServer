package szserver.net;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.*;

/**
 * Weather and emission packets for the Rust client, in Rust layout and with Rust packet numbers. Write them as raw frames:
 * occurrence types 100 and 114 do not exist in the kit. The emission and snowstorm states differ from the kit
 * only in the type number (34 / 31, kit 37 / 84). Unknown weather names give an empty plan.
 */
public final class RustWeather {
    private RustWeather(){}

    // Rust packet numbers (kit number, name)
    public static final int OCCURRENCE=389;             // 1495 PacketFCOccurrenceData
    public static final int WORLD_MODIFIER=1511;        // 981 PacketFCWorldModifier
    public static final int LOCAL_EJECTION=1256;        // 525 PacketFCStartClientEjectionWithDuration
    public static final int LOCAL_EJECTION_ENDLESS=2098;// 166 PacketFCStartClientEjectionEndlessStorm
    public static final int LOCAL_EJECTION_STOP=1857;   // 444 PacketFCStopClientEjection
    public static final int UPDATE_TIME=1280;           // 1219 PacketFC4UpdateTime
    public static final int REGION_OVERRIDE=1967;       // 1279 PacketWeatherRegionOverride
    public static final int REGION_OVERRIDES=1479;      // 2068 PacketFCApplyWeatherRegionOverrides

    public static final int KIND_EJECTION=0,KIND_SNOWSTORM=1,KIND_ELECTRIC_STORM=2,KIND_WORLD_TIMELINE=3;
    private static final int TYPE_EJECTION=34,TYPE_EJECTION_KIT=37,TYPE_SNOWSTORM=31,TYPE_ELECTRIC_STORM=114,TYPE_WORLD_TIMELINE=100;

    /** Emission stages, order of ejection.json. The client advances them itself. */
    public static final int PREPARATION=0,STARTING=1,STORM=2,DEADLINE=3,ENDING=4;
    /** Snowstorm: 20 s / 30 min / 20 s. Electric storm: 30 s / 30 min / 30 s. */
    public static final int PHASE_PREPARATION=0,PHASE_ACTIVE=1,PHASE_ENDING=2;

    /** Must be shorter than the client's 30 minute storm. */
    public static final long STORM_REFRESH_MILLIS=20*60_000L;

    public record Packet(int rustId,byte[] body){}
    /**
     * @param packets     frames, in order
     * @param needsWinter send PacketFCLocationInfo with the winter flag first
     * @param day         day number for the following updateTime frames, -1 = natural day
     * @param refresh     send the join plan again after this many ms, 0 = never
     * @param shown       phenomenon the client shows, may differ from the request
     */
    public record Plan(List<Packet> packets,boolean needsWinter,long day,long refresh,String shown){
        static final Plan NONE=new Plan(List.of(),false,-1,0,"");
    }

    // weather commands

    /**
     * Start of a weather, or its current state for a joining player.
     * @param weather  EnvironmentCommands.Weather.wireName()
     * @param winter   winter flag of the last PacketFCLocationInfo
     * @param seasonal the region uses an AUTUMN South / RNorth / WNorth schedule
     * @param hour     time of day 0..24
     * @param now      wall clock in ms
     * @param endsAt   wall clock end of the weather
     * @param joining  skip the slow start
     */
    public static Plan start(String weather,boolean winter,boolean seasonal,double hour,long now,long endsAt,boolean joining){
        String name=weather==null?"":weather.trim().toLowerCase(Locale.ROOT);
        long left=Math.max(1000,endsAt-now);
        switch(name){
            case "ejection","psy_ejection":
                // Runs STARTING..ENDING scaled to the given time and ends by itself.
                return new Plan(List.of(new Packet(LOCAL_EJECTION,localEjection(left/1000f))),false,-1,0,"Ejection");
            case "snow":
                return storm(KIND_SNOWSTORM,true,now,left,joining,"Snowstorm");
            case "electric_storm":
                return winter?storm(KIND_SNOWSTORM,true,now,left,joining,"Snowstorm"):storm(KIND_ELECTRIC_STORM,false,now,left,joining,"ElectricStorm");
            case "storm":
                if(winter)return storm(KIND_SNOWSTORM,true,now,left,joining,"Snowstorm");
                return new Plan(List.of(new Packet(OCCURRENCE,occurrence(KIND_WORLD_TIMELINE,stormTimeline(now)))),false,-1,0,"Storm");
            default:
        }
        if(!winter&&seasonal){
            long day=name.equals("thunder")?day(THUNDER_DAYS,hour):name.equals("light_rain")||name.equals("drizzle")?day(LIGHT_RAIN_DAYS,hour):-1;
            if(day>0)return new Plan(List.of(new Packet(UPDATE_TIME,updateTime(now,hour,day,false))),false,day,0,name.equals("thunder")?"Thunderstorm":"LightRain");
        }
        String id=modifierFor(name,winter);
        if(id==null)return Plan.NONE;
        return new Plan(List.of(new Packet(WORLD_MODIFIER,worldModifier(id,true))),false,-1,0,MODIFIERS.get(id));
    }
    private static Plan storm(int kind,boolean winter,long now,long left,boolean joining,String shown){
        byte[] state=phased(kind,joining?PHASE_ACTIVE:PHASE_PREPARATION,now,now);
        return new Plan(List.of(new Packet(OCCURRENCE,occurrence(kind,state))),winter,-1,left>STORM_REFRESH_MILLIS?STORM_REFRESH_MILLIS:0,shown);
    }
    /** Renews a storm longer than 30 minutes. */
    public static Plan refresh(String weather,boolean winter,boolean seasonal,double hour,long now,long endsAt){return start(weather,winter,seasonal,hour,now,endsAt,true);}
    /** Ends a weather; send before the next one starts. */
    public static Plan stop(String weather,boolean winter,long now){
        String name=weather==null?"":weather.trim().toLowerCase(Locale.ROOT);
        var out=new ArrayList<Packet>();
        switch(name){
            case "ejection","psy_ejection" -> out.add(new Packet(LOCAL_EJECTION_STOP,new byte[0]));
            case "snow" -> out.add(new Packet(OCCURRENCE,occurrence(KIND_SNOWSTORM,phased(KIND_SNOWSTORM,PHASE_ENDING,now,now))));
            case "electric_storm","storm" -> {
                if(winter)out.add(new Packet(OCCURRENCE,occurrence(KIND_SNOWSTORM,phased(KIND_SNOWSTORM,PHASE_ENDING,now,now))));
                else if(name.equals("storm"))out.add(new Packet(OCCURRENCE,occurrence(KIND_WORLD_TIMELINE,noTimeline())));
                else out.add(new Packet(OCCURRENCE,occurrence(KIND_ELECTRIC_STORM,phased(KIND_ELECTRIC_STORM,PHASE_ENDING,now,now))));
            }
            // Removing an unset modifier is a no-op; the season may have changed in between.
            default -> {for(String id:new LinkedHashSet<>(Arrays.asList(modifierFor(name,winter),modifierFor(name,!winter))))if(id!=null)out.add(new Packet(WORLD_MODIFIER,worldModifier(id,false)));}
        }
        return new Plan(List.copyOf(out),false,-1,0,"");
    }

    /** Modifier id (stalker/modifiers) -> its phenomenon. */
    public static final Map<String,String> MODIFIERS=Map.of(
        "dmz2026_weather_normal","ClearWeather",
        "ops_hospital_weather_normal","Cloudy",
        "frontline_weather_normal","CloudyRainy",
        "frontline_weather_fire","LightFog",
        "frontline_weather_fog","ThickFog",
        "ops_hospital_weather_rain","DrizzlingRain",
        "frontline_weather_rain","HeavyRain",
        "dmz2026_weather_rainfall","Downpour");
    /**
     * Closest modifier. Winter has no Cloudy, LightRain, HeavyRain, Thunderstorm, Storm, ElectricStorm; the other
     * seasons no DrizzlingRain, Downpour, Snowstorm. Drizzling and Downpour are snowfall in winter.
     */
    public static String modifierFor(String weather,boolean winter){
        if(weather==null)return null;
        return switch(weather.trim().toLowerCase(Locale.ROOT)){
            case "clear" -> winter?"dmz2026_weather_normal":"ops_hospital_weather_normal"; // many regions have no sky for ClearWeather
            case "cloudy" -> winter?"frontline_weather_normal":"ops_hospital_weather_normal";
            case "cloudy_rainy" -> "frontline_weather_normal";
            case "light_fog" -> "frontline_weather_fire";
            case "fog" -> "frontline_weather_fog";
            case "rain","downpour","thunder" -> winter?"dmz2026_weather_rainfall":"frontline_weather_rain";
            case "light_rain","drizzle" -> winter?"ops_hospital_weather_rain":"frontline_weather_rain";
            default -> null;
        };
    }

    // emission

    /** Running emission: at the start and for joining players. Repeats are harmless. */
    public static byte[] emission(int stage,long stageStart,long start,UUID session){
        if(stage<PREPARATION||stage>ENDING)return emissionIdle(start);
        return occurrence(KIND_EJECTION,ejection(stage,stageStart,start,session,false,true));
    }
    /** No emission. The map shows the time since lastEnd. */
    public static byte[] emissionIdle(long lastEnd){return occurrence(KIND_EJECTION,ejection(-1,lastEnd,-1,null,false,true));}
    /**
     * Fixes a ClientPackets.ejection body: shows shelters, marks an unset next start absent, sets the change time of an
     * idle state to lastEnd. Other bodies are returned unchanged.
     */
    public static byte[] repairEmission(byte[] body,long lastEnd){
        try{
            ByteBuffer in=ByteBuffer.wrap(body);
            if(in.getInt()!=1||in.getInt()!=KIND_EJECTION)return body;
            int type=in.getShort()&65535;if(type!=TYPE_EJECTION&&type!=TYPE_EJECTION_KIT)return body;
            int stage=in.get()==0?in.getInt():-1;long changed=in.getLong();int changedNanos=in.getInt();
            long start=0;int startNanos=0;boolean started=in.get()==0;if(started){start=in.getLong();startNanos=in.getInt();}
            float modifier=in.getFloat();UUID session=in.get()==0?new UUID(in.getLong(),in.getLong()):null;
            boolean endless=in.get()!=0;in.get();
            if(in.get()==0)in.position(in.position()+12);
            in.get();in.getInt();
            if(in.get()!=1||in.hasRemaining())return body;
            byte[] state=ejection(stage,stage<0?lastEnd:changed*1000+changedNanos/1_000_000,started?start*1000+startNanos/1_000_000:-1,session,endless,true);
            ByteBuffer.wrap(state).putShort(0,(short)type).putFloat(2+(stage<0?1:5)+12+(started?13:1),modifier);
            return occurrence(KIND_EJECTION,state);
        }catch(RuntimeException malformed){return body;}
    }
    /** {type; ?i32 stage; instant change; ?instant scheduled start; f32 time modifier; ?UUID session;
     * bool endless; bool can show shelters; ?instant next; bool random start; i32 key}. */
    private static byte[] ejection(int stage,long changed,long start,UUID session,boolean endless,boolean shelters){
        return write(o->{
            o.writeShort(TYPE_EJECTION);
            if(stage<0)o.writeByte(1);else{o.writeByte(0);o.writeInt(stage);}
            instant(o,changed);
            if(start<0)o.writeByte(1);else{o.writeByte(0);instant(o,start);}
            o.writeFloat(1f);
            if(session==null)o.writeByte(1);else{o.writeByte(0);o.writeLong(session.getMostSignificantBits());o.writeLong(session.getLeastSignificantBits());}
            o.writeBoolean(endless);o.writeBoolean(shelters);
            o.writeByte(1);o.writeBoolean(false);o.writeInt(0);
        });
    }

    // single bodies

    /** {i32 rows; i32 kind; state; u8 1 = no second state}. Kinds not listed keep their state. */
    public static byte[] occurrence(int kind,byte[] state){return write(o->{o.writeInt(1);o.writeInt(kind);o.write(state);o.writeByte(1);});}
    /** Snowstorm {type; ?i32 phase; instant change; ?instant start; ?UUID session; ?instant next}
        Electric storm {type; ?i32 phase; instant change; ?instant start; ?instant scheduled; ?i64 log id; bool auto start} */
    private static byte[] phased(int kind,int phase,long changed,long start){
        return write(o->{
            boolean electric=kind==KIND_ELECTRIC_STORM;
            o.writeShort(electric?TYPE_ELECTRIC_STORM:TYPE_SNOWSTORM);
            if(phase<0)o.writeByte(1);else{o.writeByte(0);o.writeInt(phase);}
            instant(o,changed);
            if(start<0)o.writeByte(1);else{o.writeByte(0);instant(o,start);}
            o.writeByte(1);o.writeByte(1);
            if(electric)o.writeBoolean(false);
        });
    }
    public static byte[] snowstormIdle(long lastEnd){return occurrence(KIND_SNOWSTORM,phased(KIND_SNOWSTORM,-1,lastEnd,-1));}
    /**
     * World timeline "forge_explosion" held at 11:30, where only the weather "Storm" is active (10:00..55:00, next event 12:46).
     * {type; ?UTF id; ?instant start; i64 duration ms; ?UUID session; f32 time scale; i32 position epoch}
     */
    private static byte[] stormTimeline(long now){
        float scale=1e-4f;long position=690_000;
        return write(o->{
            o.writeShort(TYPE_WORLD_TIMELINE);o.writeByte(0);o.writeUTF("forge_explosion");o.writeByte(0);instant(o,now-(long)(position/(double)scale));
            o.writeLong(3_600_000);o.writeByte(1);o.writeFloat(scale);o.writeInt(0);
        });
    }
    private static byte[] noTimeline(){return write(o->{o.writeShort(TYPE_WORLD_TIMELINE);o.writeByte(1);o.writeByte(1);o.writeLong(0);o.writeByte(1);o.writeFloat(1f);o.writeInt(0);});}
    /** {UTF modifier id; bool active}. */
    public static byte[] worldModifier(String id,boolean active){return write(o->{o.writeUTF(id==null?"":id);o.writeBoolean(active);});}
    /** {f32 seconds > 0}: client-side emission of this length, without shelters. */
    public static byte[] localEjection(float seconds){float valid=Float.isFinite(seconds)&&seconds>=1?Math.min(seconds,86_400):1;return write(o->o.writeFloat(valid));}
    /** {UUID region; bool active}. Ids are in assets/effects/weather/regions. */
    public static byte[] regionOverride(UUID region,boolean active){return write(o->{o.writeLong(region==null?0:region.getMostSignificantBits());o.writeLong(region==null?0:region.getLeastSignificantBits());o.writeBoolean(active);});}
    /** {i32 n; n x {UTF region name; bool active}}. */
    public static byte[] regionOverrides(Map<String,Boolean> regions){
        Map<String,Boolean> all=regions==null?Map.of():regions;
        return write(o->{o.writeInt(all.size());for(var e:all.entrySet()){o.writeUTF(e.getKey()==null?"":e.getKey());o.writeBoolean(Boolean.TRUE.equals(e.getValue()));}});
    }

    // day counter

    /**
     * PacketFC4UpdateTime {i64 age; i64 day ticks}. Weather schedules are seeded by the day number, so a constant day
     * repeats the same weather. hour 0..24, day >= 1; stopped = time stands still.
     */
    public static byte[] updateTime(long now,double hour,long day,boolean stopped){
        double h=Double.isFinite(hour)?hour-24*Math.floor(hour/24):12;long d=Math.max(1,Math.min(day,Integer.MAX_VALUE-1));
        long ticks=(long)Math.ceil((d+h/24)*160_000-140_000/3d);
        return ByteBuffer.allocate(16).putLong(now/50).putLong(stopped?-ticks:ticks).array();
    }
    /** Day number that grows with every game day (8000 s). solarDays = whole days of the server's solar clock. */
    public static long naturalDay(long solarDays){return 1+Math.floorMod(solarDays,1_000_000L);}
    /**
     * {from hour, to hour, day}: days on which the AUTUMN South, RNorth and WNorth schedules hold the phenomenon
     * for the whole span. Depends on the client's weather configs.
     */
    static final double[][] THUNDER_DAYS={{9.5,11.5,842},{11.5,16,2320},{16,20,14502},{20,23.5,21021}};
    static final double[][] LIGHT_RAIN_DAYS={{0,7,22184773},{7,11,229609},{11,12.5,268801},{12.5,14.5,45548},{15,17,235932},{17,19,83634},{19,22.5,14975},{22.5,24,22184772}};
    /** Day for this hour, or -1. Query it for every clock frame. */
    static long day(double[][] spans,double hour){for(double[] s:spans)if(hour>=s[0]&&hour<s[1])return (long)s[2];return -1;}

    private interface Body{void write(DataOutputStream out)throws IOException;}
    private static byte[] write(Body body){
        var bytes=new ByteArrayOutputStream();
        try(var out=new DataOutputStream(bytes)){body.write(out);}catch(IOException impossible){return new byte[0];} // text above 64 KiB
        return bytes.toByteArray();
    }
    /** java.time.Instant on the wire: i64 seconds, i32 nanoseconds. */
    private static void instant(DataOutputStream out,long millis)throws IOException{out.writeLong(Math.floorDiv(millis,1000L));out.writeInt((int)Math.floorMod(millis,1000L)*1_000_000);}
}
