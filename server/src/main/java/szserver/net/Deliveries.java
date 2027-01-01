package szserver.net;

import com.google.gson.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import szserver.inventory.*;
import szserver.world.World;

/**
 * Deliveries through the snowstorm: a courier beside the New Year tree hands out packs that explode when the time is up,
 * a Frost Fighter out in the snow takes them. Every card can be taken once a day.
 * Places and texts: resource newyear/deliveries.json; state: {@code <data>/deliveries.json}.
 */
final class Deliveries {
    static final int REACH=8;
    static final int COLOUR=0x4A9BE0;
    static final String BOARD="delivery:";
    /** Backpack place of the worn things. */
    static final Inventory.Address BACK=new Inventory.Address(0,3,0);
    /** Pack items by delivery time in seconds (backpacks.json, extreme_tradepack). */
    private static final int[][] PACKS={{180,31918},{270,31921},{300,31919},{330,31922},{420,31920},{570,31923}};
    private static final Set<Integer> PACK_IDS=Set.of(31918,31919,31920,31921,31922,31923);
    /** Blocks a second a loaded player makes on the way, detours included. OURS, fits the times seen in the game. */
    private static final double PACE=3.4;
    /** Small and large crates of a base, the rest are huge: the numbers of the 2027 season for the Roadside and the Bar, the north like the Bar. */
    private static final Map<String,int[]> CRATES=Map.of("garage",new int[]{0,3},"foton2",new int[]{0,3});
    /** Cards of a day, {money, reputation, deposit}, short ways first: numbers of the 2027 season. */
    static final long[][] ROADSIDE={{3000,7,2000},{3000,7,2000},{3000,8,2000},{3000,8,2000},{7500,9,3000},{7500,9,3000},{7500,9,3000},{7500,9,3000}},
        NORTH={{4500,3,3000},{4500,5,3000},{6000,5,4500},{6000,6,3000},{7500,7,4500},{9000,8,9000},{9750,10,4500},{9750,12,4500},{10500,10,9000},{12000,13,9000}},
        BAR={{4500,3,4500},{4500,5,3000},{4500,5,3000},{6000,5,4500},{6000,6,3000},{7500,7,4500},{9000,4,9000},{9000,8,9000},{9750,12,4500},{10500,5,9000},{10500,10,9000},{12000,13,9000}};
    static long[][] cards(String base){return switch(base){case "garage","foton2"->ROADSIDE;case "rostok"->BAR;default->NORTH;};}
    /** Crate items by distance: 5, 9 and 15 gifts of each size. */
    private static final int SMALL=31915,LARGE=31916,HUGE=31917;

    /** seen = a receiver of the live season, exact = stands at exactly this height (indoors). */
    record Drop(World.Vec at,String place,boolean seen,boolean exact){}
    /** A courier: base, place beside the tree and where the base stands in the open world. */
    private record Giver(String base,World.Vec at,double x,double z){}
    record Offer(UUID id,String base,int number,Drop drop,double distance,int pack,int seconds,int crate,long money,int points,long deposit){}
    /** back = what the player wore before, it returns to its place afterwards. busy = being handed over, told = session that shows it. */
    static final class Run{final Offer offer;final long until;final ItemStack back;boolean busy;int shown=-1;Object told;Run(Offer offer,long until,ItemStack back){this.offer=offer;this.until=until;this.back=back;}}

    /** Places seen in the 2027 season; at the Village School (foton2) and the Frontier (duty) nobody has shown him yet: beside the snowman, as in the other bases. */
    private static final List<Giver> GIVERS=List.of(
        new Giver("rostok",new World.Vec(-1594.8,65.1,-5020.6),-4429,1178),new Giver("garage",new World.Vec(7308.9,65,-3154),-3796,3419),new Giver("foton2",new World.Vec(6952.4,76,-3204.6),-4384,3134),
        new Giver("merc",new World.Vec(4802.5,69,-4812.9),-10019,1404),new Giver("duty",new World.Vec(5172.9,71,-4826.3),-7609,1271),
        new Giver("freedom",new World.Vec(4683.5,75.6,-4476),-9895,3111),new Giver("covenant",new World.Vec(5088.5,70,-4453.35),-7578,3133));
    private final Map<String,List<Drop>> drops=new LinkedHashMap<>();private final Map<String,String> talk=new HashMap<>();
    private final Path file;private final Map<UUID,Set<String>> taken=new HashMap<>();private long day=-1;private boolean dirty;
    final List<LivingWorld.TraderSpot> spots=new ArrayList<>();private final List<Drop> receivers=new ArrayList<>();
    long accepted,delivered,exploded;String error="";

    Deliveries(Path file)throws Exception{
        this.file=file;
        JsonObject root;try(var in=Deliveries.class.getResourceAsStream("newyear/deliveries.json")){if(in==null)throw new java.io.FileNotFoundException("newyear/deliveries.json");root=JsonParser.parseString(new String(in.readAllBytes(),StandardCharsets.UTF_8)).getAsJsonObject();}
        for(var t:root.getAsJsonObject("talk").entrySet())talk.put(t.getKey(),t.getValue().getAsString());
        var seen=new HashMap<String,List<Drop>>();
        for(var row:root.getAsJsonArray("seen")){var p=row.getAsJsonArray();var d=new Drop(at(p),p.get(3).getAsString(),true,p.get(5).getAsInt()==1);for(var base:p.get(4).getAsJsonArray())seen.computeIfAbsent(base.getAsString(),k->new ArrayList<>()).add(d);}
        for(var g:GIVERS){
            var list=new ArrayList<>(seen.getOrDefault(g.base(),List.of()));for(var row:root.getAsJsonObject("drops").getAsJsonArray(g.base())){var p=row.getAsJsonArray();list.add(new Drop(at(p),p.get(3).getAsString(),false,false));}
            if(list.size()<8)throw new IllegalArgumentException("deliveries: "+g.base());drops.put(g.base(),List.copyOf(list));
            // The stage of the Bar and the mound of the Covenant are meshes the server has no floor for: he stands at exactly this height.
            spots.add(new LivingWorld.TraderSpot("Нарт",Services.DELIVERY.id,g.at(),"relaxed",25444,0,Set.of("rostok","covenant").contains(g.base())?"":null,null));
        }
        var people=new LinkedHashSet<Drop>();for(var list:drops.values())people.addAll(list);
        for(var d:people){receivers.add(d);spots.add(new LivingWorld.TraderSpot("Морозоборец",Services.RECEIVER.id,d.at(),"relaxed_heavy",25309,0,d.exact()?"":null,null));}
        load();
    }
    private static World.Vec at(JsonArray p){return new World.Vec(p.get(0).getAsDouble(),p.get(1).getAsDouble(),p.get(2).getAsDouble());}
    String say(String key){return talk.getOrDefault(key,"");}
    static boolean pack(ItemStack stack){return stack!=null&&PACK_IDS.contains(stack.id());}
    /** Base whose courier stands at this place, or null. */
    String base(double x,double z){for(var g:GIVERS)if(Math.hypot(g.at().x()-x,g.at().z()-z)<REACH)return g.base();return null;}
    Drop receiver(double x,double z){for(var d:receivers)if(Math.hypot(d.at().x()-x,d.at().z()-z)<REACH)return d;return null;}
    /** Frost Fighter of this number, null = a courier. */
    Drop receiver(int spot){return spot<GIVERS.size()?null:receivers.get(spot-GIVERS.size());}

    /** Days change at 05:00 Moscow time, like the daily tasks. */
    static long day(long now){return Math.floorDiv(now-7_200_000L,86_400_000L);}
    static long nextDay(long now){return (day(now)+1)*86_400_000L+7_200_000L;}
    /** The cards of a base for today, the same for everybody: the receivers of the live season always, the rest changes; short of places = one gets two packs. */
    List<Offer> offers(String base,long now){
        Giver from=null;for(var g:GIVERS)if(g.base().equals(base))from=g;var out=new ArrayList<Offer>();if(from==null)return out;var home=from;
        var all=drops.get(base);var others=new ArrayList<>(all.stream().filter(d->!d.seen()).toList());long day=day(now);var random=new Random(day*31+base.hashCode());Collections.shuffle(others,random);
        var list=new ArrayList<>(all.stream().filter(Drop::seen).toList());list.addAll(others);long[][] cards=cards(base);
        for(int i=0;list.size()<cards.length;i++)list.add(list.get(i));list.subList(cards.length,list.size()).clear();
        java.util.function.ToDoubleFunction<Drop> far=d->Math.hypot(d.at().x()-home.x(),d.at().z()-home.z());
        list.sort(Comparator.comparingDouble(far));int[] crates=CRATES.getOrDefault(base,new int[]{2,1});
        var numbers=new ArrayList<Integer>();for(int i=0;i<list.size();i++)numbers.add(i);Collections.shuffle(numbers,random);
        for(int i=0;i<list.size();i++){
            var d=list.get(i);double away=far.applyAsDouble(d);int[] pack=PACKS[PACKS.length-1];for(var p:PACKS)if(p[0]>=away/PACE){pack=p;break;}
            int number=numbers.get(i);
            out.add(new Offer(ContractPackets.slotId(BOARD+base+":"+day,number),base,number,d,away,pack[1],pack[0],i<crates[0]?SMALL:i<crates[0]+crates[1]?LARGE:HUGE,cards[i][0],(int)cards[i][1],cards[i][2]));
        }
        out.sort(Comparator.comparingInt(Offer::number));return out;
    }
    private void turn(long now){long today=day(now);if(today==day)return;day=today;if(!taken.isEmpty()){taken.clear();dirty=true;}}
    boolean used(UUID player,Offer o,long now){turn(now);return taken.getOrDefault(player,Set.of()).contains(key(o));}
    void use(UUID player,Offer o,long now){turn(now);taken.computeIfAbsent(player,k->new TreeSet<>()).add(key(o));dirty=true;save();}
    private static String key(Offer o){return o.base()+":"+o.number();}
    Offer offer(String base,UUID id,long now){for(var o:offers(base,now))if(o.id().equals(id))return o;return null;}

    static ContractPackets.Text place(Drop d){return ContractPackets.Text.key(d.place().equals("bar_factory")?"location.bar.name":"delivery.abstract_"+d.place()+".name");}
    static ContractPackets.Contract card(Offer o){
        var at=o.drop().at();
        return new ContractPackets.Contract("extreme_delivery_"+o.base()+"_"+o.number(),place(o.drop()),new ContractPackets.Category(ContractPackets.Text.key("general.backpack.class.abnormal"),COLOUR,ContractPackets.GREY,null,null),
            new ContractPackets.Cost(ContractPackets.Text.key("contract.gui.delivery.deposit"),"money",o.deposit(),null),new float[]{(float)at.x(),(float)at.y(),(float)at.z()},location(o.drop().place()),null,
            ContractPackets.Reward.of(ContractPackets.Line.item(o.crate(),1),ContractPackets.Line.money(o.money()),ContractPackets.Line.reputation(o.points(),o.base())),COLOUR);
    }
    /** Loading picture of a place. */
    private static String location(String place){return place.startsWith("north_")?place.equals("north_serpentinte")?"north_serpentine":place:place.substring(0,place.indexOf('_'));}
    /** The contract window. closed = why no card can be taken now, null = open. */
    byte[] window(String base,UUID player,int level,Run run,ContractPackets.Text closed,long now){
        var slots=new ArrayList<ContractPackets.Slot>();long next=nextDay(now);
        for(var o:offers(base,now)){
            if(run!=null&&run.offer.id().equals(o.id()))slots.add(ContractPackets.Slot.taken(o.id(),o.number(),card(o),next));
            else if(used(player,o,now))slots.add(ContractPackets.Slot.cooldown(o.id(),o.number(),next));
            else slots.add(closed!=null?ContractPackets.Slot.blocked(o.id(),o.number(),card(o),next,closed):ContractPackets.Slot.open(o.id(),o.number(),card(o),next));
        }
        return ContractPackets.list(new ContractPackets.Board(BOARD+base,ContractPackets.Text.key("settlement.id."+base+".title"),level,ContractPackets.sorted(slots,false),ContractPackets.DELIVERY_TITLE,ContractPackets.DELIVERY_ICON,ContractPackets.BUTTON_ACCEPT));
    }

    /** Couriers of the bases, for the map icons. */
    List<LivingWorld.TraderSpot> couriers(){return spots.subList(0,GIVERS.size());}
    /** Puts the pack on the back; what was there goes into the backpack grid. */
    static Map<Inventory.Address,ItemStack> load(Inventory mine,ItemStack pack){
        var out=new LinkedHashMap<Inventory.Address,ItemStack>();var worn=mine.at(BACK);
        if(worn!=null)out.putAll(mine.replace(Collections.singletonMap(BACK,null),0).after().give(worn).changes());
        out.put(BACK,pack);return out;
    }
    /** Takes every pack away and puts the former backpack on again. */
    static Map<Inventory.Address,ItemStack> unload(Inventory mine,ItemStack back){
        var out=new LinkedHashMap<Inventory.Address,ItemStack>();
        for(var e:mine.items().entrySet())if(pack(e.getValue()))out.put(e.getKey(),null);
        if(back!=null&&(mine.at(BACK)==null||pack(mine.at(BACK))))for(var e:mine.items().entrySet())
            if(e.getKey().inBackpack()&&(e.getValue()==back||back.mergeable(e.getValue()))){out.put(e.getKey(),null);out.put(BACK,e.getValue());break;}
        return out;
    }

    private void load(){
        day=day(System.currentTimeMillis());
        try{
            if(!Files.exists(file))return;var o=JsonParser.parseString(Files.readString(file)).getAsJsonObject();if(o.get("day").getAsLong()!=day)return;
            for(var e:o.getAsJsonObject("taken").entrySet()){var set=new TreeSet<String>();for(var v:e.getValue().getAsJsonArray())set.add(v.getAsString());taken.put(UUID.fromString(e.getKey()),set);}
        }catch(Exception bad){error="deliveries.json: "+bad.getMessage();}
    }
    void save(){
        if(!dirty)return;dirty=false;
        try{
            var o=new JsonObject();o.addProperty("day",day);var t=new JsonObject();taken.forEach((k,v)->{var a=new JsonArray();v.forEach(a::add);t.add(k.toString(),a);});o.add("taken",t);
            Path tmp=file.resolveSibling(file.getFileName()+".tmp");Files.writeString(tmp,o.toString());Files.move(tmp,file,StandardCopyOption.REPLACE_EXISTING);
        }catch(java.io.IOException bad){error="deliveries.json: "+bad.getMessage();}
    }
    Map<String,Object> status(){return Map.of("couriers",GIVERS.size(),"receivers",receivers.size(),"accepted",accepted,"delivered",delivered,"exploded",exploded,"error",error);}
}
