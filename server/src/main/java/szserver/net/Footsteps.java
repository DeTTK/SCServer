package szserver.net;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import szserver.util.GameResources;

/** Steps, jumps and changes of pose of everybody near a player. A client plays these sounds for its own player only. */
final class Footsteps {
    /** The client plays a sound up to this distance. */
    static final double RANGE=16;
    /** Speed in blocks per second and seconds between two steps, from im_sounds.json. */
    private static final double[][] WALK={{0,.53},{1.2,.53},{4.18,.37},{7.5,.33}},SPRINT={{7.5,.33},{12,.32}};
    /** Not in the data of the client: our own values for monsters. */
    private static final double[][] PAWS={{0,.6},{2,.5},{6,.32}};
    private static final float PAWS_VOLUME=.3f,CROUCHED=.3f;
    private static final Set<String> PAWS_FLOORS=Set.of("cloth","concrete","default","grass","gravel","inwater","metal","sand","snow","stone","water","wood");
    static final int STANDING=0,CROUCHING=1,LADDER=5,AIR=6,LYING=7,DOWN=9;

    /** key: the same object or id every time. listener: a player hears nothing of himself. */
    record Walker(Object key,boolean monster,double x,double y,double z,int pose,boolean ground,boolean sprint){}
    interface Floor {
        /** Blocks as id << 4 | state: at the feet, the one below and the next one. */
        CompletableFuture<int[]> at(int x,int y,int z);
    }
    interface Ears { void hear(Walker walker,byte[] frame); }

    private static final class Track {
        double x,y,z,speed,lift;long since,next,nextRepeat;int pose=-1;long cell=Long.MIN_VALUE;volatile String floor="default";
    }
    private final Map<Integer,String> materials=new HashMap<>();private final Map<String,Float> volumes=new HashMap<>();
    private final Map<Object,Track> tracks=new HashMap<>();private final Floor floor;private long steps,poses;private String error="";

    Footsteps(Path configs,Floor floor){
        this.floor=floor;
        try{read(Economy.parseJson5(GameResources.readString(configs.resolve("assets/stalker/sound_material.json"))).getAsJsonObject("entityEffects"));}
        catch(Exception missing){error=String.valueOf(missing.getMessage());}
    }
    private void read(JsonObject effects){
        for(var e:effects.entrySet()){
            var o=e.getValue().getAsJsonObject();String name=o.has("stepSoundName")?o.get("stepSoundName").getAsString():"";int cut=name.indexOf(":step.");if(cut<0)continue;
            String sound=name.substring(cut+6);volumes.put(sound,o.has("stepSoundVolume")?o.get("stepSoundVolume").getAsFloat():.1f);
            for(var id:o.has("blockIds")?o.getAsJsonArray("blockIds"):new JsonArray()){
                String[] part=id.getAsString().trim().split(":");
                try{materials.put(part.length>1?Integer.parseInt(part[0])<<4|Integer.parseInt(part[1])&15:-Integer.parseInt(part[0])-1,sound);}catch(NumberFormatException skipped){}
            }
        }
    }
    /** Sound of a block, null = nothing special. */
    private String material(int block){String exact=materials.get(block);return exact!=null?exact:materials.get(-(block>>>4)-1);}
    /** Air has no sound of its own, so the search goes on below it. */
    private String material(int[] blocks){
        if(blocks[0]>>>4==8||blocks[0]>>>4==9)return "inwater";
        for(int block:blocks){if(block>>>4==0)continue;String found=material(block);if(found!=null)return found;}
        return "default";
    }

    /** One pass over all walkers that somebody can hear. */
    void tick(Collection<Walker> walkers,Ears ears,long nanos){
        var seen=new HashSet<Object>();
        for(var w:walkers){if(!seen.add(w.key()))continue;walk(w,tracks.computeIfAbsent(w.key(),k->new Track()),ears,nanos);}
        tracks.keySet().retainAll(seen);
    }
    private void walk(Walker w,Track t,Ears ears,long now){
        if(t.since==0||now-t.since>2_000_000_000L){t.since=now;t.x=w.x();t.y=w.y();t.z=w.z();t.speed=t.lift=0;t.pose=w.pose();return;}
        if(now-t.since>=200_000_000L){
            double seconds=(now-t.since)/1e9;t.speed=Math.hypot(w.x()-t.x,w.z()-t.z)/seconds;t.lift=Math.abs(w.y()-t.y)/seconds;
            if(t.speed>25)t.speed=t.lift=0;                       // a teleport
            t.since=now;t.x=w.x();t.y=w.y();t.z=w.z();
        }
        if(!w.monster()&&w.pose()!=t.pose){String change=change(t.pose,w.pose());t.pose=w.pose();t.nextRepeat=now+400_000_000L;if(change!=null){poses++;ears.hear(w,sound(change,w,1));}}
        if(!w.monster()&&(t.pose==LYING||t.pose==DOWN||t.pose==LADDER)){
            if((t.pose==LADDER?t.lift:t.speed)<.1){t.nextRepeat=now+200_000_000L;return;}
            if(now<t.nextRepeat)return;
            t.nextRepeat=now+(t.pose==LYING?750_000_000L:t.pose==DOWN?420_000_000L:500_000_000L);poses++;
            ears.hear(w,sound(t.pose==LADDER?"stalcraft:im.ladder":"stalcraft:im.prone",w,1));return;
        }
        if(!w.ground()||t.speed<.1||!w.monster()&&t.pose!=STANDING&&t.pose!=CROUCHING){t.next=now+150_000_000L;return;}
        look(w,t);if(now<t.next)return;
        steps++;
        if(w.monster()){
            t.next=now+nanos(PAWS,t.speed);ears.hear(w,sound("stalcraft:stepmobs."+(PAWS_FLOORS.contains(t.floor)?t.floor:"default"),w,PAWS_VOLUME));return;
        }
        boolean low=t.pose==CROUCHING;t.next=now+(low?520_000_000L:nanos(w.sprint()?SPRINT:WALK,t.speed));
        ears.hear(w,sound("stalcraft:step."+t.floor,w,volumes.getOrDefault(t.floor,.1f)*(low?CROUCHED:1)));
    }
    private void look(Walker w,Track t){
        int x=(int)Math.floor(w.x()),y=(int)Math.floor(w.y()+.05),z=(int)Math.floor(w.z());long cell=(x&0x3ffffffL)<<38|(z&0x3ffffffL)<<12|y&0xfffL;
        if(cell==t.cell||y<2||y>255)return;
        t.cell=cell;floor.at(x,y,z).whenComplete((blocks,failed)->t.floor=failed!=null||blocks==null?"default":material(blocks));
    }
    static String change(int from,int to){
        boolean up=from==STANDING||from==CROUCHING;
        if(to==AIR)return up?"stalcraft:im.stand_to_jump":null;
        if(from==AIR&&(to==STANDING||to==CROUCHING))return "stalcraft:im.jump_to_stand";
        if(from==STANDING&&to==CROUCHING)return "stalcraft:im.stand_to_crouch";
        if(from==CROUCHING&&to==STANDING)return "stalcraft:im.crouch_to_stand";
        if((up||from==AIR)&&to==LYING)return "stalcraft:im.stand_to_prone";
        if(from==LYING&&(to==STANDING||to==CROUCHING))return "stalcraft:im.prone_to_stand";
        return null;
    }
    static long nanos(double[][] table,double speed){
        double[] a=table[0];
        for(double[] b:table){if(speed<=b[0]){double part=b[0]==a[0]?0:(speed-a[0])/(b[0]-a[0]);return (long)((a[1]+(b[1]-a[1])*part)*1e9);}a=b;}
        return (long)(a[1]*1e9);
    }
    /** PacketFC62LevelSound. */
    static byte[] sound(String name,Walker at,float volume){return sound(name,at.x(),at.y(),at.z(),volume);}
    static byte[] sound(String name,double x,double y,double z,float volume){
        return Wire.dynamic("14199761",Wire.bytes(o->{o.writeUTF(name);o.writeInt((int)Math.round(x*8));o.writeInt((int)Math.round(y*8));o.writeInt((int)Math.round(z*8));o.writeFloat(volume);o.writeByte(63);}));
    }
    /** Sound file of an item ("inv_medkit.ogg") as the name the client knows, null = none. */
    static String item(com.google.gson.JsonObject properties){
        if(properties==null||!properties.has("sound")||!properties.get("sound").isJsonPrimitive())return null;
        String name=properties.get("sound").getAsString().trim();if(name.endsWith(".ogg"))name=name.substring(0,name.length()-4);
        return name.isEmpty()?null:name.contains(":")?name:"stalker:"+name;
    }
    Map<String,Object> status(){return Map.of("floors",materials.size(),"walkers",tracks.size(),"steps",steps,"poses",poses,"error",error);}
}
