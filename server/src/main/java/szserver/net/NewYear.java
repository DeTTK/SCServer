package szserver.net;

import com.google.gson.*;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.function.Function;
import java.util.random.RandomGenerator;
import szserver.world.LootMapIndex;

/**
 * New Year event: gift boxes on the ground, gifts in the reward boxes of dens, on bodies and in dig spots, and supply boxes
 * that lie around while a snowstorm runs. What lies where is kept in <data>/new-year.json.
 */
final class NewYear {
    /** What appeared and what has to go on the clients. */
    record Change(List<LootMapIndex.Spot> added,List<LootMapIndex.Spot> removed){}
    private static final double SHARE=.25,MIN_MINUTES=20,MAX_MINUTES=40;
    /** Every eighth place is for the supplies of a storm. */
    private static final int SUPPLY_PLACE=8;
    final NyRewards rewards;private final GroundGifts gifts,supplies;private final Function<double[],String> location,area;
    private static final Change NOTHING=new Change(List.of(),List.of());
    private final Path file;private long nextTick,savedAt,picked,supplied;private final boolean event;private boolean storm;private String error="";

    /** event = gifts are given; without it only the supplies of the storms. */
    NewYear(boolean event,LootTables tables,LootMapIndex index,Function<double[],String> location,Function<double[],String> area,Path file)throws IOException{
        this.event=event;this.location=location;this.area=area;this.file=file;rewards=new NyRewards(tables);
        var pattern=GroundGifts.pattern(index);if(pattern==null)throw new IOException("no pattern for gift boxes in this map");
        var places=GroundGifts.read(NyRewards.resource("gift-spots.tsv"),location);
        gifts=new GroundGifts(GroundGifts.split(places,SUPPLY_PLACE,false),pattern,rewards::groundGift,SHARE,MIN_MINUTES,MAX_MINUTES,"new-year-gift");
        supplies=new GroundGifts(GroundGifts.split(places,SUPPLY_PLACE,true),pattern,(at,random)->rewards.supplyBox(at),SHARE,MIN_MINUTES,MAX_MINUTES,"storm-supplies");
        if(Files.exists(file))try{
            var o=JsonParser.parseString(Files.readString(file,StandardCharsets.UTF_8)).getAsJsonObject();gifts.load(o.getAsJsonObject("gifts"));supplies.load(o.getAsJsonObject("supplies"));
        }catch(IOException|RuntimeException bad){error="new-year.json: "+bad.getMessage();}
    }
    LootMapIndex.Spot get(UUID id){var s=gifts.get(id);return s==null?supplies.get(id):s;}
    List<LootMapIndex.Spot> chunk(long key){
        var a=gifts.chunk(key);var b=supplies.chunk(key);if(b.isEmpty())return a;if(a.isEmpty())return b;var all=new ArrayList<>(a);all.addAll(b);return all;
    }
    List<LootTables.Drop> open(LootMapIndex.Spot spot,RandomGenerator random){return rewards.pickup(spot.asset(),random);}
    List<LootMapIndex.Spot> all(){var all=new ArrayList<>(gifts.all());all.addAll(supplies.all());return all;}
    void taken(UUID id,long now,RandomGenerator random){if(gifts.taken(id,now,random))picked++;else if(supplies.taken(id,now,random))supplied++;}

    List<LootTables.Drop> den(WorldCamps.Den den,int kills,RandomGenerator random){
        if(!event)return List.of();var at=new double[]{den.at().x(),den.at().z()};return rewards.den(location.apply(at),area.apply(at),den,kills,storm,random);
    }
    List<LootTables.Drop> roll(double x,double z,NyRewards.Source source,RandomGenerator random){
        if(!event)return List.of();var at=new double[]{x,z};return rewards.roll(rewards.table(location.apply(at),area.apply(at),source),random);
    }

    /** Once a second. */
    Change tick(long now,boolean storm,RandomGenerator random){
        if(now<nextTick)return NOTHING;nextTick=now+1000;
        this.storm=storm;var added=new ArrayList<LootMapIndex.Spot>();var removed=new ArrayList<LootMapIndex.Spot>();
        if(event)added.addAll(gifts.tick(now,random));else if(gifts.count()>0)removed.addAll(gifts.clear());
        if(storm)added.addAll(supplies.tick(now,random));else if(supplies.count()>0)removed.addAll(supplies.clear());
        if((gifts.changed()||supplies.changed())&&now>savedAt+10_000){savedAt=now;save();}
        return new Change(added,removed);
    }
    void save(){
        var o=new JsonObject();o.add("gifts",gifts.save());o.add("supplies",supplies.save());
        try{Path next=file.resolveSibling(file.getFileName()+".tmp");Files.writeString(next,o.toString(),StandardCharsets.UTF_8);Files.move(next,file,StandardCopyOption.REPLACE_EXISTING);}
        catch(IOException failure){error="save: "+failure.getMessage();}
    }
    Map<String,Object> status(){return new TreeMap<>(Map.of("event",event,"gifts",gifts.count(),"supplies",supplies.count(),"picked",picked,"suppliesPicked",supplied,"error",error));}
}
