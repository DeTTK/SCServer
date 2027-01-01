package szserver.net;

import com.google.gson.*;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.function.*;
import java.util.random.RandomGenerator;
import szserver.world.*;

/**
 * Gifts on the ground. A fixed share of the places of a location holds a gift; when one is taken, another free place of the
 * same location gets a new one after respawnMinutes. The rule is ours, the game files hold no places and no numbers.
 * Keep it beside LootContainers: its own maps only return objects that stand in the Map.
 */
final class GroundGifts {
    record Place(String location,double x,double y,double z){}
    private final List<Place> places;private final Map<String,List<Integer>> byLocation=new TreeMap<>();
    private final LootMapIndex.Spot pattern;private final BiFunction<String,RandomGenerator,String> size;private final double share;private final long minWait,maxWait;private final String salt;
    private final Map<Integer,LootMapIndex.Spot> lying=new HashMap<>();private final Map<UUID,Integer> ids=new HashMap<>();private final Map<Long,List<LootMapIndex.Spot>> chunks=new HashMap<>();
    private final Map<String,PriorityQueue<Long>> waiting=new HashMap<>();private boolean dirty;

    /** size = game object for a location (NyRewards::groundGift or supplyBox), null = nothing there. salt keeps the ids of several sets apart. */
    GroundGifts(List<Place> places,LootMapIndex.Spot pattern,BiFunction<String,RandomGenerator,String> size,double share,double minMinutes,double maxMinutes,String salt){
        this.places=List.copyOf(places);this.pattern=pattern;this.size=size;this.share=share;minWait=(long)(minMinutes*60_000);maxWait=(long)(maxMinutes*60_000);this.salt=salt;
        for(int i=0;i<places.size();i++)byLocation.computeIfAbsent(places.get(i).location(),k->new ArrayList<>()).add(i);
    }
    int count(){return lying.size();}
    /** Any herb of the Map without extras serves as the envelope: same behaviour "collectible", no own settings. */
    static LootMapIndex.Spot pattern(LootMapIndex index){
        LootMapIndex.Spot best=null;
        for(var s:index.all()){
            if(!s.kind().equals("collectible")||s.record().length==0)continue;var p=SceneObject.prefix(s.record());var o=new SceneObject(s.asset(),s.record());
            // 0x6000 = two light values that every herb carries; bit 0 of packed = saved attributes
            if((p.flags()&~0x6000)!=0||p.packed()!=4||o.activation().mode()!=0)continue;
            if(best==null||s.record().length<best.record().length||s.record().length==best.record().length&&s.id().compareTo(best.id())<0)best=s;
        }
        return best;
    }
    /** The object as the client gets it: standing upright, real size, turned by "yaw". */
    static LootMapIndex.Spot object(LootMapIndex.Spot pattern,UUID id,String asset,double x,double y,double z,double yaw){
        var moved=pattern.moved(id,x,y,z);byte[] record=moved.record().clone();var out=ByteBuffer.wrap(record);int at=SceneObject.prefix(record).transformAt();
        float c=(float)Math.cos(yaw),s=(float)Math.sin(yaw);float[] turn={c,0,s,0,1,0,-s,0,c};for(int i=0;i<9;i++)out.putFloat(at+i*4,turn[i]);
        return new LootMapIndex.Spot(id,asset,"collectible",(float)x,(float)y,(float)z,(int)Math.floor(x/16),(int)Math.floor(z/16),"",false,"",record);
    }
    int wanted(String location){return (int)Math.round(byLocation.getOrDefault(location,List.of()).size()*share);}
    LootMapIndex.Spot get(UUID id){var i=ids.get(id);return i==null?null:lying.get(i);}
    List<LootMapIndex.Spot> chunk(long key){return chunks.getOrDefault(key,List.of());}
    Collection<LootMapIndex.Spot> all(){return lying.values();}

    /** Call once a second. Returns the gifts that have just appeared. */
    List<LootMapIndex.Spot> tick(long now,RandomGenerator random){
        var fresh=new ArrayList<LootMapIndex.Spot>();
        for(var e:byLocation.entrySet()){
            var queue=waiting.computeIfAbsent(e.getKey(),k->new PriorityQueue<>());int missing=wanted(e.getKey())-(int)e.getValue().stream().filter(lying::containsKey).count()-queue.size();
            while(!queue.isEmpty()&&queue.peek()<=now){queue.poll();missing++;}
            if(missing<=0)continue;var free=new ArrayList<Integer>();for(int i:e.getValue())if(!lying.containsKey(i))free.add(i);
            for(;missing>0&&!free.isEmpty();missing--){String asset=size.apply(e.getKey(),random);if(asset==null)break;int i=free.remove(random.nextInt(free.size()));fresh.add(put(i,asset,random.nextDouble()*Math.PI*2));}
        }
        return fresh;
    }
    private LootMapIndex.Spot put(int place,String asset,double yaw){
        var p=places.get(place);UUID id=UUID.nameUUIDFromBytes((salt+":"+place+":"+asset).getBytes(StandardCharsets.UTF_8));var spot=object(pattern,id,asset,p.x(),p.y(),p.z(),yaw);
        lying.put(place,spot);ids.put(id,place);chunks.computeIfAbsent(spot.chunk(),k->new ArrayList<>()).add(spot);dirty=true;return spot;
    }
    /** After the contents have reached the backpack. Send LootPackets.kill to everybody who sees the chunk. */
    boolean taken(UUID id,long now,RandomGenerator random){
        Integer place=ids.remove(id);if(place==null)return false;var spot=lying.remove(place);var row=chunks.get(spot.chunk());row.remove(spot);if(row.isEmpty())chunks.remove(spot.chunk());
        waiting.computeIfAbsent(places.get(place).location(),k->new PriorityQueue<>()).add(now+random.nextLong(minWait,maxWait+1));dirty=true;return true;
    }
    /** End of the event or of the storm. Returns what has to be taken away on the clients. */
    List<LootMapIndex.Spot> clear(){var gone=List.copyOf(lying.values());lying.clear();ids.clear();chunks.clear();waiting.clear();dirty=true;return gone;}

    boolean changed(){return dirty;}
    JsonObject save(){
        var o=new JsonObject();var g=new JsonObject();lying.forEach((i,s)->g.addProperty(places.get(i).location()+" "+places.get(i).x()+" "+places.get(i).z(),s.asset()));o.add("lying",g);
        var w=new JsonObject();waiting.forEach((k,q)->{var a=new JsonArray();q.forEach(a::add);w.add(k,a);});o.add("waiting",w);dirty=false;return o;
    }
    /** Places that no longer exist are skipped. */
    void load(JsonObject o){
        var byName=new HashMap<String,Integer>();for(int i=0;i<places.size();i++)byName.put(places.get(i).location()+" "+places.get(i).x()+" "+places.get(i).z(),i);
        for(var e:o.getAsJsonObject("lying").entrySet()){Integer i=byName.get(e.getKey());if(i!=null&&!lying.containsKey(i))put(i,e.getValue().getAsString(),(i*2.399)%(Math.PI*2));}
        for(var e:o.getAsJsonObject("waiting").entrySet())if(byLocation.containsKey(e.getKey()))for(var t:e.getValue().getAsJsonArray())waiting.computeIfAbsent(e.getKey(),k->new PriorityQueue<>()).add(t.getAsLong());
        dirty=false;
    }
    /** Every nth place is kept for the supply boxes of a storm, the others are for gifts, so the two never share a place. */
    static List<Place> split(List<Place> all,int nth,boolean supplies){var out=new ArrayList<Place>();for(int i=0;i<all.size();i++)if((i%nth==0)==supplies)out.add(all.get(i));return out;}
    /** gift-spots.txt: area, x, y, z, next to. location = WorldLoot.locationKey of the point. */
    static List<Place> read(String table,Function<double[],String> location){
        var out=new ArrayList<Place>();for(String line:table.lines().toList()){var p=line.split("\t");if(p.length<4||p[0].equals("area"))continue;
            double x=Double.parseDouble(p[1]),y=Double.parseDouble(p[2]),z=Double.parseDouble(p[3]);String at=location.apply(new double[]{x,z});if(at!=null)out.add(new Place(at,x,y,z));}
        return out;
    }
}
