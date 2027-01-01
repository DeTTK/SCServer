package szserver.net;

import java.nio.file.Path;
import java.time.Duration;
import java.util.*;
import szserver.client.*;
import szserver.inventory.ItemStack;
import szserver.util.GameResources;

/** Severe injury before death: the player crawls with full health until somebody lifts him, an injector is used or the time runs out. */
final class Knockdown {
    /** stalker/revive.json; times in milliseconds. */
    record Rules(long cooldown,long lift,long death,double liftedHealth,double enemyRange,long helpTime,long helpReload,long itemTime){
        static final Rules DEFAULT=new Rules(600_000,5_000,150_000,.5,10,30_000,30_000,4_000);
        static Rules load(Path configs){
            try{
                var o=Economy.parseJson5(GameResources.readString(configs.resolve("assets/stalker/revive.json")));
                return new Rules(time(o,"reviveCooldown",DEFAULT.cooldown),time(o,"reviveTime",DEFAULT.lift),time(o,"deathTime",DEFAULT.death),
                    o.has("assistedRevivePostHealth")?Math.max(.01,Math.min(1,o.get("assistedRevivePostHealth").getAsDouble())):DEFAULT.liftedHealth,
                    o.has("aiKnockedOutAttackRange")?o.get("aiKnockedOutAttackRange").getAsDouble():DEFAULT.enemyRange,
                    time(o,"helpRequestWorkTime",DEFAULT.helpTime),time(o,"helpRequestReloadTime",DEFAULT.helpReload),time(o,"reviveItemButtonUsageTime",DEFAULT.itemTime));
            }catch(Exception unreadable){return DEFAULT;}
        }
        private static long time(com.google.gson.JsonObject o,String key,long other){return o.has(key)?Math.max(1,Duration.parse(o.get(key).getAsString()).toMillis()):other;}
    }
    /** What brought him down; the same death report is used when nobody helps. */
    record Blow(DeathSource cause,String name,String faction,UUID attacker){}

    static final double REACH=3.5;
    /** KNOCKDOWN of the client; he is still lying (7) when it ends. */
    static final int POSTURE=9;
    /** The helper's client stops by itself when its own 5 seconds are over, a little before or after ours. */
    private static final long EARLY=400;
    private final Rules rules;
    private Blow blow;private long at,upAt,readyAt,helpUntil,helpReadyAt,liftAt,itemAt;private UUID lifter;private String lifterName;
    Knockdown(Rules rules){this.rules=rules;}

    long liftedAt(){return upAt;}
    void restoreCooldown(long liftedAt,long now){
        if(liftedAt>0&&now-liftedAt<rules.cooldown())up(Math.min(liftedAt,now));
    }
    boolean down(){return blow!=null;}
    Blow blow(){return blow;}
    UUID lifter(){return lifter;}
    /** Only once in ten minutes; a visit to a base or a death ends the wait. */
    boolean possible(DeathSource cause,boolean head,long now){return blow==null&&!head&&cause!=null&&!cause.fatal()&&now>=readyAt;}
    /** True when there was a wait to end. */
    boolean rested(){if(blow!=null||upAt==0)return false;upAt=readyAt=0;return true;}
    void fall(Blow by,long now){blow=Objects.requireNonNull(by);at=now;helpUntil=0;helpReadyAt=0;drop();itemAt=0;}
    boolean over(long now){return blow!=null&&now>=at+rules.death();}
    long deathAt(){return at+rules.death();}

    boolean lift(UUID who,String name,long now){if(blow==null||lifter!=null||itemAt!=0)return false;lifter=who;lifterName=name;liftAt=now;return true;}
    boolean lifted(long now){return lifter!=null&&!over(now)&&now>=liftAt+rules.lift();}
    /** The helper let go: true when that was at the end and counts as done. */
    boolean released(long now){return lifter!=null&&!over(now)&&now>=liftAt+rules.lift()-EARLY;}
    void drop(){lifter=null;lifterName=null;liftAt=0;}

    boolean item(long now){if(blow==null||itemAt!=0||lifter!=null)return false;itemAt=now;return true;}
    boolean itemStop(){boolean used=itemAt!=0;itemAt=0;return used;}
    boolean itemReady(long now){return itemAt!=0&&now>=itemAt+rules.itemTime()-EARLY;}

    boolean help(long now){if(blow==null||now<helpReadyAt)return false;helpUntil=now+rules.helpTime();helpReadyAt=helpUntil+rules.helpReload();return true;}
    /** Back on his feet. */
    void up(long now){blow=null;drop();itemAt=0;helpUntil=0;upAt=now;readyAt=now+rules.cooldown();}
    /** True when the clients have something to forget. */
    boolean dead(){boolean any=blow!=null||upAt!=0;blow=null;drop();itemAt=0;helpUntil=0;upAt=readyAt=0;return any;}

    // client values: attributes of the player, null = not set
    private static final int KNOCKED=175,LIFTER=177,LIFT_TIME=178,LIFT_AT=179,AT=180,HELP=181,ITEM_AT=182,ITEM_USED=183,ITEM=184,ITEMS=185,UP_AT=186;
    Map<Integer,byte[]> attributes(){
        var a=new TreeMap<Integer,byte[]>();boolean down=blow!=null;
        a.put(KNOCKED,flag(down));a.put(AT,down?time(at):null);
        a.put(LIFTER,lifter==null?null:Wire.bytes(o->o.writeUTF(lifterName)));a.put(LIFT_TIME,lifter==null?null:time(rules.lift()));a.put(LIFT_AT,lifter==null?null:time(liftAt));
        a.put(HELP,helpUntil==0?null:time(helpUntil));a.put(ITEM_AT,itemAt==0?null:time(itemAt));a.put(ITEM_USED,flag(itemAt!=0));a.put(UP_AT,upAt==0?null:time(upAt));
        return a;
    }
    /** Items of the type revive_item with the part of the health they give back. */
    static Map<Integer,Double> items(Path configs){
        var items=new TreeMap<Integer,Double>();
        try{for(var e:szserver.util.ItemResources.definitions(configs).entrySet()){
            var o=e.getValue().getAsJsonObject();if(!o.has("type")||!o.get("type").getAsString().equals("revive_item"))continue;
            items.put(Integer.parseInt(e.getKey()),o.has("selfRevivePostHealth")?o.get("selfRevivePostHealth").getAsDouble():.25);
        }}catch(Exception unreadable){System.err.println("[knockdown] "+unreadable);}
        return items;
    }
    /** The injector that would be used and how many there are; only the player himself needs it. */
    static Map<Integer,byte[]> items(int item,int count){
        var a=new TreeMap<Integer,byte[]>();
        a.put(ITEM,count<=0?null:InventoryPackets.stack(new ItemStack(item,1,0,new byte[0])));a.put(ITEMS,Wire.bytes(o->o.writeInt(Math.max(0,count))));
        return a;
    }
    private static byte[] flag(boolean v){return new byte[]{(byte)(v?1:0)};}
    private static byte[] time(long millis){return Wire.bytes(o->o.writeLong(millis));}
    /** The moment of death = countdown on the player's screen. */
    byte[] countdown(){return Wire.dynamic("470456261",Wire.bytes(o->CrucialWire.instant(o,deathAt())));}

    // requests of the client: {class, kit id}
    static final int HELP_ID=453,STOP_ID=580,GIVE_UP_ID=799,LIFT_ID=1342,ITEM_START_ID=1729,ITEM_USE_ID=1866,ITEM_STOP_ID=2046,SEARCH_ID=2076,UNLOAD_ID=1549;
    static final Map<String,Integer> REQUESTS=Map.of("1191655616",HELP_ID,"1440139235",STOP_ID,"831546769",GIVE_UP_ID,"1230459661",LIFT_ID,"1935296053",ITEM_START_ID,
        "793462204",ITEM_USE_ID,"1707420857",ITEM_STOP_ID,"1203313822",SEARCH_ID,"1308317870",UNLOAD_ID);
    static boolean request(int id){return REQUESTS.containsValue(id);}
    /** Not possible while down: shooting, reloading, grenades, items, doors, talking, trading. */
    private static final Set<Integer> REFUSED=Set.of(271,280,973,1070,1628,1635,WorldItemPackets.PICKUP_ID,WorldItemPackets.DROP_ID,PortalPackets.INTERACT_ID,
        UnderbarrelPackets.ID,LauncherPackets.ID,DialogPackets.OPTION_ID,Traders.OPEN_USE,Traders.BUY,Traders.SELL);
    static boolean refused(int id){return REFUSED.contains(id);}
}
