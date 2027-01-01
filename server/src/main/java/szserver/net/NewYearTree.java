package szserver.net;

import com.google.gson.*;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.Callable;
import java.util.function.Consumer;
import szserver.inventory.ItemStack;
import szserver.net.NewYearPackets.Mode;
import szserver.net.NewYearPackets.Tile;
import szserver.util.GameResources;
import szserver.util.ItemResources;

/**
 * New Year tree of a character: toys, snowman, lottery, calendar and their rewards. Levels, prices and prizes come from the game's
 * configs (stalker/newyeartree.json, item list, shuffle bags). State: {@code <data>/new-year-tree.json}.
 * All calls come from the server's own thread.
 */
final class NewYearTree implements AutoCloseable {
    /** viewer = a player's session. */
    interface Host {
        boolean rust(Object viewer);
        UUID character(Object viewer);
        String name(Object viewer);
        /** null = not in the world. */
        double[] position(Object viewer);
        /** The ground around a point for the screen of the Java client, null = still loading. last: whatever is there. */
        default byte[] scene(double x,double z,boolean last){return new byte[4];}
        void send(Object viewer,byte[] frames);
        /** Attributes of the player itself. */
        void attributes(Object viewer,Map<Integer,byte[]> values);
        /** Item id -> number in the backpack. */
        Map<Integer,Integer> backpack(Object viewer);
        /** Takes all of these from the backpack or nothing. */
        void take(Object viewer,Map<Integer,Integer> items,Runnable done,Consumer<String> failed);
        /** Gives all of these or nothing: to the personal storage or the backpack, by mail if there is no room. */
        void give(Object viewer,List<LootTables.Drop> items,boolean storage,String why,Runnable done,Consumer<String> failed);
        long balance(Object viewer,String currency);
        /** false = not enough, nothing is taken. */
        boolean spend(Object viewer,String currency,long amount);
        void earn(Object viewer,String currency,long amount);
        void showBalance(Object viewer,String currency);
        /** One draw from a shuffle bag; state holds what is left in the bags. */
        List<LootTables.Drop> bag(String name,JsonObject state,Random random);
        long now();
        Random random();
    }

    private record Level(int cases,int daily,List<String> unlocks){}
    private record Step(int fed,LootTables.Drop reward){}
    private record Weighted(LootTables.Drop drop,double weight){}
    /** max is not included; rest = fills the remaining tiles; last = opening all of these ends the map. */
    private record Colour(int min,int max,boolean rest,boolean last,String bag){}
    private record Lottery(long cost,List<Colour> colours){}
    private record Base(String id,double x,double z){}
    private record Reward(boolean storage,String why,List<LootTables.Drop> items){}
    private record Opening(int seq,long until){}
    private record Scene(int seq,Base base,long until){}

    private static final class Board {
        /** Colour of every tile, null = the next request makes a new map. */
        byte[] tiles;final TreeMap<Integer,LootTables.Drop> open=new TreeMap<>();int closed;
    }
    private static final class Tree {
        String name="";final int[] slots=new int[NewYearPackets.SLOTS];
        final Map<Integer,Integer> toys=new TreeMap<>(),waiting=new TreeMap<>();final Set<String> sets=new TreeSet<>();
        /** levels = paid levels, 0 = none yet; steps = passed rows of the carrot list. */
        int fed,best,bonus,levels,steps;
        Mode mode=Mode.NORMAL;final Map<Mode,Board> boards=new EnumMap<>(Mode.class);JsonObject bags=new JsonObject();
        final TreeMap<Integer,Integer> days=new TreeMap<>();final Set<Integer> weeks=new TreeSet<>();final Set<String> drops=new LinkedHashSet<>();
        /** Rewards not handed out yet. A claim is marked and its reward put here in one step, so a second request finds it taken. */
        final ArrayDeque<Reward> owed=new ArrayDeque<>();
        boolean giving;long retryAt;
        int level(){return Math.max(0,levels-1);}
    }

    /** The clients count calendar days with the time zone the server sends with its clock, see EnvironmentPackets. */
    private static final ZoneId ZONE=ZoneId.of("UTC");
    private static final int MOST=1_000_000_000,PILE=10_000;
    private static final Gson GSON=new GsonBuilder().disableHtmlEscaping().create();

    private final Host host;private final Path file;
    // rules
    private NewYearScore score;private final Map<Integer,NewYearScore.Toy> toys=new HashMap<>();private final Map<String,Set<Integer>> sets=new TreeMap<>();
    private final Map<String,List<List<Weighted>>> gifts=new HashMap<>();private final Map<Integer,Integer> caviar=new HashMap<>();
    private final List<Level> levels=new ArrayList<>();private final List<Step> steps=new ArrayList<>();private LootTables.Drop box;
    private String snowflakes,coal;private int perCoal,width,height;private int[] leagues={};private final Map<Mode,Lottery> lotteries=new EnumMap<>(Mode.class);
    private LocalDateTime start,end;private final List<LootTables.Drop> weeks=new ArrayList<>();private final Map<String,Long> missed=new LinkedHashMap<>();
    private final Map<String,LootTables.Drop> drops=new LinkedHashMap<>();private final List<Base> bases=new ArrayList<>();private final Map<String,Integer> currencies;
    // state
    private final Map<UUID,Tree> trees=new HashMap<>();private final Map<Object,Opening> openings=new HashMap<>();private final Map<Object,Scene> scenes=new HashMap<>();
    private boolean on,dirty;private long lastSave;private int opened,tiles,days,delivered,malformed;private String error="";private final Set<String> unknown=new TreeSet<>();

    /** items = ItemResources.definitions(configs). */
    NewYearTree(Path configs,Callable<JsonObject> items,Path file,Host host){
        this.host=host;this.file=file;Map<String,Integer> numbers=Map.of();
        try{
            var definitions=items.call();var names=ItemResources.names(definitions);
            rules(Economy.parseJson5(GameResources.readString(configs.resolve("assets/stalker/newyeartree.json"))),definitions,names);
            numbers=currencies(configs);on=true;
        }catch(Exception missing){error="rules: "+missing;}
        currencies=numbers;
        if(on&&!currencies.keySet().containsAll(List.of(snowflakes,coal))){on=false;error="rules: no attribute for "+snowflakes+" and "+coal;}
        try{if(Files.exists(file))for(var e:JsonParser.parseString(Files.readString(file)).getAsJsonObject().entrySet())trees.put(UUID.fromString(e.getKey()),read(e.getValue().getAsJsonObject()));}
        catch(IOException|RuntimeException broken){
            error="state: "+broken;try{Files.copy(file,file.resolveSibling(file.getFileName()+".broken"),StandardCopyOption.REPLACE_EXISTING);}catch(IOException ignored){}}
    }
    boolean on(){return on;}

    // ---- rules ----
    /** Player attribute (kit number) of every currency: 387 = money, then the file in its own order. The game can change it with an update. */
    static Map<String,Integer> currencies(Path configs)throws IOException{
        var rows=Economy.parseJson5("{\"rows\":"+GameResources.readString(configs.resolve("assets/currency/items/currency.json"))+"}").getAsJsonArray("rows");
        var out=new LinkedHashMap<String,Integer>();out.put("money",387);
        for(var e:rows)if(e.isJsonObject()&&e.getAsJsonObject().has("currency_id"))out.putIfAbsent(e.getAsJsonObject().get("currency_id").getAsString(),387+out.size());
        for(var known:Traders.BARTER_CURRENCIES.entrySet())if(!known.getValue().equals(out.get(known.getKey())))throw new IOException("currency order: "+known.getKey()+" = "+out.get(known.getKey()));
        return out;
    }
    Integer attribute(String currency){return currencies.get(currency);}

    private void rules(JsonObject o,JsonObject definitions,Map<String,Integer> names){
        score=new NewYearScore(o);
        for(var e:definitions.entrySet()){
            var row=e.getValue().getAsJsonObject();int id=Integer.parseInt(e.getKey());
            if(row.has("toy_set")){var toy=NewYearScore.toy(ItemResources.resolved(row,definitions));if(toy!=null){toys.put(id,toy);sets.computeIfAbsent(toy.set(),k->new TreeSet<>()).add(id);}}
            else if(row.has("type")&&row.get("type").getAsString().equals("newyear/tree_score_token"))caviar.put(id,row.get("amount").getAsInt());
        }
        if(toys.isEmpty())throw new IllegalArgumentException("no toys in the item list");
        for(var e:o.getAsJsonObject("toy_sets").entrySet()){
            var loot=e.getValue().getAsJsonObject().get("completion_loot");if(loot==null||!loot.isJsonArray())continue;var groups=new ArrayList<List<Weighted>>();gifts.put(e.getKey(),groups);
            for(var g:loot.getAsJsonArray()){var group=new ArrayList<Weighted>();groups.add(group);for(var r:g.getAsJsonArray()){var row=r.getAsJsonObject();var d=drop(row.getAsJsonObject("stack"),definitions,names);
                if(d!=null)group.add(new Weighted(d,row.has("weight")?row.get("weight").getAsDouble():1));}}
        }
        var one=o.getAsJsonObject("tree_case").deepCopy();one.addProperty("stackSize",1);box=drop(one,definitions,names);if(box==null)throw new IllegalArgumentException("tree_case");
        for(var e:o.getAsJsonArray("levels")){var row=e.getAsJsonObject();var unlocks=new ArrayList<String>();if(row.has("unlocks"))row.getAsJsonArray("unlocks").forEach(u->unlocks.add(u.getAsString()));
            levels.add(new Level(number(row,"case_amount",0),number(row,"calendar_case_amount",0),List.copyOf(unlocks)));}
        var snowman=o.getAsJsonObject("snowman");snowflakes=snowman.get("feedCurrency").getAsString();perCoal=Math.max(1,number(snowman,"snowmanScoreForRewardMapToken",10));
        for(var e:snowman.getAsJsonArray("carrotProgression")){var row=e.getAsJsonObject();steps.add(new Step(row.get("minProgress").getAsInt(),row.has("reward")?drop(row.getAsJsonObject("reward"),definitions,names):null));}
        var map=o.getAsJsonObject("rewardMap");coal=map.get("rollCurrency").getAsString();width=map.get("width").getAsInt();height=map.get("height").getAsInt();if(width<1||height<1||width*height>1024)throw new IllegalArgumentException("rewardMap size");
        for(Mode mode:Mode.values()){
            var side=map.getAsJsonObject(mode.name().toLowerCase(Locale.ROOT));var colours=new ArrayList<Colour>();
            for(var e:side.getAsJsonArray("tiles")){var row=e.getAsJsonObject();var amount=row.get("amount");boolean last=row.has("isMapRefreshOnClear")&&row.get("isMapRefreshOnClear").getAsBoolean();String bag=row.get("shufflebagId").getAsString();
                if(amount.isJsonArray())colours.add(new Colour(amount.getAsJsonArray().get(0).getAsInt(),amount.getAsJsonArray().get(1).getAsInt(),false,last,bag));
                else if(amount.getAsJsonPrimitive().isNumber())colours.add(new Colour(amount.getAsInt(),amount.getAsInt()+1,false,last,bag));
                else colours.add(new Colour(0,1,true,last,bag));}
            lotteries.put(mode,new Lottery(side.get("rollCost").getAsLong(),List.copyOf(colours)));
        }
        var calendar=o.getAsJsonObject("calendar");
        start=LocalDateTime.parse(calendar.get("start_date").getAsString()).toLocalDate().atTime(LocalTime.parse(calendar.get("reset_time").getAsString()));end=LocalDateTime.parse(calendar.get("end_date").getAsString());
        var gift=calendar.getAsJsonObject("week_rewards");
        for(int w=1;gift.has("week_"+w);w++){var row=gift.getAsJsonObject("week_"+w);var stack=new JsonObject();stack.add("id",row.get("final_reward_id"));stack.add("stackSize",row.get("final_reward_amount"));weeks.add(drop(stack,definitions,names));}
        for(var e:calendar.getAsJsonObject("skipped_claim_cost").entrySet())missed.put(e.getKey(),e.getValue().getAsLong());
        for(var e:calendar.getAsJsonArray("bonus_drop")){var row=e.getAsJsonObject();var d=drop(row.getAsJsonObject("stack_data"),definitions,names);if(d!=null)drops.put(row.get("drop_id").getAsString(),d);}
        for(var e:o.getAsJsonArray("tree_positions")){var row=e.getAsJsonObject();var at=row.getAsJsonArray("tree_position");bases.add(new Base(row.get("settlement_id").getAsString(),at.get(0).getAsDouble(),at.get(2).getAsDouble()));}
        leagues=leagueStarts(o);
    }
    private static int number(JsonObject o,String key,int otherwise){return o.has(key)&&o.get(key).isJsonPrimitive()?o.get(key).getAsInt():otherwise;}
    /** {id, stackSize, itemDamage, tag}; without the date on which the item would vanish. null = no such item. */
    private LootTables.Drop drop(JsonObject stack,JsonObject definitions,Map<String,Integer> names){
        String name=stack.get("id").getAsString();Integer item=name.matches("\\d{1,5}")?Integer.valueOf(name):names.get(name);
        if(item==null||!definitions.has(item.toString())){unknown.add(name);return null;}
        return clean(new LootTables.Drop(item,Math.max(1,number(stack,"stackSize",1)),number(stack,"itemDamage",0),stack.has("tag")&&stack.get("tag").isJsonObject()?stack.getAsJsonObject("tag"):null));
    }
    private static LootTables.Drop clean(LootTables.Drop d){
        if(d.tags()==null)return d;var tags=d.tags().deepCopy();tags.remove("item_end_time");
        return new LootTables.Drop(d.item(),d.count(),d.metadata(),tags.isEmpty()?null:tags);
    }

    // ---- packets ----
    /** Request to the game (466). false = not one of these. */
    boolean request(Object viewer,byte[] body){
        if(!on||body.length<6)return false;
        try{
            var r=NewYearPackets.request(body);
            switch(r.type()){
                case NewYearPackets.OWN_TREE->open(viewer,new Opening(r.seq(),host.now()+1000));
                case NewYearPackets.INVEST->merge(viewer,r.seq());
                case NewYearPackets.EQUIP->hangSet(viewer,r.seq(),NewYearPackets.equip(r));
                case NewYearPackets.FEED->feed(viewer,r.seq());
                case NewYearPackets.MAP->map(viewer,r.seq(),NewYearPackets.map(r));
                case NewYearPackets.OPEN_TILE->openTile(viewer,r.seq(),NewYearPackets.openTile(r));
                case NewYearPackets.CALENDAR->calendar(viewer,r.seq(),NewYearPackets.R_CALENDAR);
                case NewYearPackets.CLAIM_DAY->{claimDay(viewer,NewYearPackets.claimDay(r,host.rust(viewer)));calendar(viewer,r.seq(),NewYearPackets.R_CLAIM_DAY);}
                case NewYearPackets.CLAIM_WEEK->{claimWeek(viewer,NewYearPackets.number(r));calendar(viewer,r.seq(),NewYearPackets.R_CLAIM_WEEK);}
                case NewYearPackets.GRANT_CASES->answer(viewer,NewYearPackets.noCases(r.seq()));
                default->{return false;}
            }
        }catch(IOException broken){malformed++;error="request: "+broken.getMessage();}
        return true;
    }
    /** Request to the account service (785). Leaders, friends and postcards are empty. */
    /** Points where each league starts, in the order of the file. The top leagues go by rank; here they start with the highest league that has points. */
    private static int[] leagueStarts(JsonObject o){
        if(!o.has("leagues"))return new int[0];
        var rows=o.getAsJsonArray("leagues");var out=new int[rows.size()];int top=0;
        for(int i=0;i<out.length;i++){var row=rows.get(i).getAsJsonObject();out[i]=row.has("threshold_score")?row.get("threshold_score").getAsInt():-1;top=Math.max(top,out[i]);}
        for(int i=0;i<out.length;i++)if(out[i]<0)out[i]=top;
        return out;
    }
    boolean account(Object viewer,byte[] body){
        if(!on||body.length<6)return false;
        try{
            var r=NewYearPackets.request(body);int seq=r.seq();boolean rust=host.rust(viewer);
            byte[] out=switch(r.type()){
                case NewYearPackets.CB_TREE->NewYearPackets.foreignTree(seq,player(NewYearPackets.name(r)),false,0,0,rust);
                case NewYearPackets.CB_PROFILE->{String name=NewYearPackets.name(r);var t=named(name);var p=player(name);yield NewYearPackets.profile(seq,-1,Math.max(1,trees.size()),t==null?0:t.level(),NewYearScore.carrot(p.snowman()),p.score(),rust);}
                case NewYearPackets.CB_FRIENDS->NewYearPackets.friends(seq,List.of(),rust);
                case NewYearPackets.CB_BOARD->NewYearPackets.board(seq,leaders(),player(host.name(viewer)),Math.max(1,trees.size()),Instant.ofEpochMilli(host.now()),0,leagues,rust);
                case NewYearPackets.CB_GRANTS_BOARD->{var none=new NewYearPackets.Grade(-1,host.name(viewer),0);yield NewYearPackets.grantsBoard(seq,List.of(),List.of(),none,none,Instant.ofEpochMilli(host.now()),rust);}
                case NewYearPackets.CB_GRANTS_TOTAL->NewYearPackets.number(seq,NewYearPackets.R_GRANTS_TOTAL,0);
                case NewYearPackets.CB_POSITION->NewYearPackets.number(seq,NewYearPackets.R_POSITION,player(NewYearPackets.name(r)).place());
                case NewYearPackets.CB_PLAYERS->NewYearPackets.number(seq,NewYearPackets.R_PLAYERS,Math.max(1,trees.size()));
                default->null;
            };
            if(out==null)return false;host.send(viewer,Wire.dynamic(NewYearPackets.CB_REPLY,out));
        }catch(IOException broken){malformed++;error="request: "+broken.getMessage();}
        return true;
    }
    /** Packets without an answer. */
    boolean packet(Object viewer,int id,byte[] body){
        if(!on||id!=NewYearPackets.ATTACH&&id!=NewYearPackets.VIEW_CLOSED&&id!=NewYearPackets.MAP_DONE&&id!=NewYearPackets.RECAP_SEEN)return false;
        try{
            if(id==NewYearPackets.ATTACH){int[] r=NewYearPackets.attach(body);hang(viewer,r[0],r[1]);}
            else if(id==NewYearPackets.VIEW_CLOSED)showInWorld(viewer,tree(viewer));
            // MAP_DONE needs nothing: a finished map is replaced by the next request for it.
        }catch(IOException broken){malformed++;error="packet "+id+": "+broken.getMessage();}
        return true;
    }
    private void answer(Object viewer,byte[] reply){host.send(viewer,Wire.dynamic(NewYearPackets.CF_REPLY,reply));}
    private Tree tree(Object viewer){
        var t=trees.computeIfAbsent(host.character(viewer),k->new Tree());String name=host.name(viewer);
        if(name!=null&&!name.equals(t.name)){t.name=name;dirty=true;}return t;
    }

    // ---- tree ----
    /** Toys and caviar in the backpack go into the tree when it is opened. */
    private void open(Object viewer,Opening request){
        var t=tree(viewer);var found=new TreeMap<Integer,Integer>();
        host.backpack(viewer).forEach((item,n)->{if(toys.containsKey(item)||caviar.containsKey(item))found.put(item,n);});
        if(found.isEmpty()){show(viewer,t,request.seq());return;}
        host.take(viewer,found,()->{
            found.forEach((item,n)->{Integer points=caviar.get(item);if(points==null)add(t.waiting,item,n);else t.bonus=sum(t.bonus,(long)points*n);});
            save(host.now());settle(viewer,t);show(viewer,t,request.seq());
        },busy->{if(host.now()<request.until())openings.put(viewer,request);else show(viewer,t,request.seq());});
    }
    private static int sum(long a,long b){return (int)Math.min(MOST,a+b);}
    private static void add(Map<Integer,Integer> toys,int item,int n){toys.put(item,sum(toys.getOrDefault(item,0),n));}
    private void show(Object viewer,Tree t,int seq){show(viewer,t,new Scene(seq,base(host.position(viewer)),host.now()+6000));}
    private void show(Object viewer,Tree t,Scene request){
        byte[] scene=null;boolean rust=host.rust(viewer);var base=request.base();
        if(!rust&&(scene=host.scene(base.x(),base.z(),host.now()>=request.until()))==null){scenes.put(viewer,request);return;}
        opened++;
        answer(viewer,NewYearPackets.ownTree(request.seq(),new NewYearPackets.Tree(t.slots.clone(),content(t),List.copyOf(t.sets),t.fed,t.best,t.bonus,List.of(),base.id(),NewYearPackets.Grants.NONE),scene,rust));
        attributes(viewer,t);host.showBalance(viewer,snowflakes);host.showBalance(viewer,coal);
    }
    private static NewYearPackets.Toys content(Tree t){return new NewYearPackets.Toys(new TreeMap<>(t.toys),new TreeMap<>(t.waiting));}
    /** The scene is drawn at the nearest base with a tree. */
    private Base base(double[] at){
        Base best=bases.stream().filter(b->b.id().equals("rostok")).findFirst().orElse(new Base("rostok",-1599.5,-5039.5));double near=Double.MAX_VALUE;
        if(at!=null)for(var b:bases){double d=Math.hypot(b.x()-at[0],b.z()-at[2]);if(d<near){near=d;best=b;}}
        return best;
    }
    private void merge(Object viewer,int seq){
        var t=tree(viewer);
        if(!t.waiting.isEmpty()){t.waiting.forEach((item,n)->add(t.toys,item,n));t.waiting.clear();dirty=true;}
        answer(viewer,NewYearPackets.invested(seq,content(t)));settle(viewer,t);
    }
    /** item 0 = take off. Wrong requests change nothing. */
    private void hang(Object viewer,int slot,int item){
        var t=tree(viewer);
        if(item!=0){if(!fits(t,slot,item))return;for(int other:t.slots)if(other==item)return;}
        if(t.slots[slot]==item)return;t.slots[slot]=item;dirty=true;settle(viewer,t);
    }
    private boolean fits(Tree t,int slot,int item){return t.toys.containsKey(item)&&toys.containsKey(item)&&toys.get(item).kind()==NewYearScore.place(slot);}
    /** Hangs all owned toys of the list: free places first, then those of toys outside the list. */
    private void hangSet(Object viewer,int seq,int[] items){
        var t=tree(viewer);var wanted=new LinkedHashSet<Integer>();for(int item:items)if(t.toys.containsKey(item)&&toys.containsKey(item))wanted.add(item);
        int[] now=t.slots.clone();for(int i=0;i<now.length;i++)if(wanted.contains(now[i]))now[i]=0;
        for(int item:wanted){
            int place=-1;for(int i=0;i<now.length;i++)if(fits(t,i,item)&&(now[i]==0||place<0&&!wanted.contains(now[i]))){place=i;if(now[i]==0)break;}
            if(place>=0)now[place]=item;
        }
        if(!Arrays.equals(now,t.slots)){System.arraycopy(now,0,t.slots,0,now.length);dirty=true;settle(viewer,t);}
        answer(viewer,NewYearPackets.equipped(seq,t.slots.clone(),List.copyOf(t.sets)));
    }
    private static int[] pairs(Tree t){int[] out=new int[NewYearPackets.SLOTS*2];for(int i=0;i<t.slots.length;i++)if(t.slots[i]!=0){out[2*i]=t.slots[i];out[2*i+1]=Math.max(1,t.toys.getOrDefault(t.slots[i],1));}return out;}
    private int points(Tree t){return score.rustTotal(0,t.fed,t.best,t.bonus);}

    /** Records the best points and puts all rewards that are due now on the list. */
    private void settle(Object viewer,Tree t){
        boolean rust=host.rust(viewer);t.best=Math.max(t.best,score.toys(pairs(t),toys));
        for(var set:sets.entrySet())if(!t.sets.contains(set.getKey())&&t.toys.keySet().containsAll(set.getValue())){
            t.sets.add(set.getKey());dirty=true;var gift=new ArrayList<LootTables.Drop>();
            for(var group:gifts.getOrDefault(set.getKey(),List.of())){var d=pick(group);if(d!=null)gift.add(d);}
            if(gift.isEmpty())continue;owe(t,false,"Подарок за полный набор игрушек",gift);host.send(viewer,Wire.dynamic(NewYearPackets.SET_REWARD,NewYearPackets.setReward(set.getKey(),amounts(gift))));
        }
        int points=points(t),reached=points>0||!t.toys.isEmpty()?score.treeLevel(points)+1:0;
        if(reached>t.levels){
            int before=t.level(),cases=0;var unlocks=new ArrayList<Integer>();
            for(;t.levels<reached;t.levels++){var row=levels.get(t.levels);cases+=row.cases();for(String u:row.unlocks())switch(u){case "snowman"->unlocks.add(NewYearPackets.U_SNOWMAN);case "rudolf"->unlocks.add(NewYearPackets.U_RUDOLF);case "tree_case_shop"->unlocks.add(NewYearPackets.U_CASE_SHOP);default->{}}}
            dirty=true;var gift=cases==0?List.<LootTables.Drop>of():List.of(box(cases));owe(t,true,"Новый уровень Ёлочки",gift);
            host.send(viewer,Wire.dynamic(NewYearPackets.LEVEL_REWARD,NewYearPackets.levelReward(before,t.level(),amounts(gift),unlocks,rust)));attributes(viewer,t);
        }
        for(;t.steps<steps.size()&&steps.get(t.steps).fed()<=t.fed;t.steps++){dirty=true;var d=steps.get(t.steps).reward();if(d!=null)owe(t,true,"Награда за морковку снеговика",List.of(d));}
    }
    private LootTables.Drop box(int count){return new LootTables.Drop(box.item(),count,box.metadata(),box.tags());}
    private LootTables.Drop pick(List<Weighted> rows){
        double all=0;for(var r:rows)all+=r.weight();double at=host.random().nextDouble()*all;
        for(var r:rows)if((at-=r.weight())<0)return r.drop();return rows.isEmpty()?null:rows.get(rows.size()-1).drop();
    }
    private static Map<Integer,Integer> amounts(List<LootTables.Drop> drops){var out=new LinkedHashMap<Integer,Integer>();for(var d:drops)out.merge(d.item(),d.count(),Integer::sum);return out;}
    private void attributes(Object viewer,Tree t){
        host.attributes(viewer,Map.of(NewYearPackets.A_MAX_LEVEL,number(t.level()),NewYearPackets.A_MAP_NORMAL,number(closed(t,Mode.NORMAL)),NewYearPackets.A_MAP_TURBO,number(closed(t,Mode.TURBO)),
            NewYearPackets.A_MAP_MODE,Wire.bytes(o->o.writeShort(t.mode.ordinal()))));
    }
    private static int closed(Tree t,Mode mode){var b=t.boards.get(mode);return b==null?0:b.closed;}
    private static byte[] number(int value){return Wire.bytes(o->o.writeInt(value));}
    /** Own tree and snowman on the object "newyeartree". */
    private void showInWorld(Object viewer,Tree t){host.send(viewer,Wire.dynamic(NewYearPackets.SELF_SYNC,NewYearPackets.selfSync(t.slots,t.fed,0)));}

    // ---- snowman and lottery ----
    /** Both open with the level that unlocks the snowman. */
    private boolean locked(Tree t){for(int i=0;i<levels.size();i++)if(levels.get(i).unlocks().contains("snowman"))return t.levels<=i;return false;}
    private void feed(Object viewer,int seq){
        var t=tree(viewer);int add=locked(t)?0:(int)Math.min(host.balance(viewer,snowflakes),MOST-t.fed);
        if(add>0&&host.spend(viewer,snowflakes,add)){
            int pieces=(t.fed+add)/perCoal-t.fed/perCoal;t.fed+=add;save(host.now());if(pieces>0)host.earn(viewer,coal,pieces);settle(viewer,t);
        }
        answer(viewer,NewYearPackets.fed(seq,t.fed));
    }
    private Board board(Tree t,Mode mode){return t.boards.computeIfAbsent(mode,k->new Board());}
    private void map(Object viewer,int seq,Mode mode){
        var t=tree(viewer);var out=new ArrayList<Tile>();var b=board(t,mode);
        if(!locked(t)){
            if(b.tiles==null){b.open.clear();b.tiles=mix(lotteries.get(mode).colours());dirty=true;}
            if(t.mode!=mode){t.mode=mode;dirty=true;attributes(viewer,t);}
        }
        for(int i=0;i<width*height;i++){var d=b.tiles==null?null:b.open.get(i);out.add(d==null?new Tile(i%width,i/width,null,0,0):tile(b,i,d));}
        answer(viewer,NewYearPackets.map(seq,width,height,out));
    }
    /** Fixed numbers first, then the random ones, the rest is filled up. */
    private byte[] mix(List<Colour> colours){
        var all=new ArrayList<Byte>();int size=width*height;byte rest=0;
        for(int pass=0;pass<2;pass++)for(int i=0;i<colours.size();i++){
            var c=colours.get(i);if(c.rest()){rest=(byte)i;continue;}boolean fixed=c.max()-c.min()<=1;if(fixed!=(pass==0))continue;
            int n=fixed?c.min():c.min()+host.random().nextInt(c.max()-c.min());for(;n>0&&all.size()<size;n--)all.add((byte)i);
        }
        while(all.size()<size)all.add(rest);Collections.shuffle(all,host.random());
        byte[] out=new byte[size];for(int i=0;i<size;i++)out[i]=all.get(i);return out;
    }
    private Tile tile(Board b,int at,LootTables.Drop d){
        int x=at%width,y=at/width,around=0;if(x>0)around=b.tiles[at-1];if(x<width-1)around=Math.max(around,b.tiles[at+1]);if(y>0)around=Math.max(around,b.tiles[at-width]);if(y<height-1)around=Math.max(around,b.tiles[at+width]);
        return new Tile(x,y,new ItemStack(d.item(),d.count(),d.metadata(),new byte[0]),b.tiles[at],around);
    }
    /** An open tile is only shown again. No coal or no such tile: an empty answer. */
    private void openTile(Object viewer,int seq,NewYearPackets.OpenTile r){
        var t=tree(viewer);var b=board(t,r.mode());var lottery=lotteries.get(r.mode());var out=new ArrayList<Tile>();
        if(!locked(t)&&b.tiles!=null&&r.x()>=0&&r.x()<width&&r.y()>=0&&r.y()<height){
            int at=r.y()*width+r.x();var known=b.open.get(at);
            if(known!=null)out.add(tile(b,at,known));
            else{
                var bags=t.bags.deepCopy();var prize=draw(lottery,b.tiles[at],bags);
                if(prize!=null&&host.spend(viewer,coal,lottery.cost())){
                    t.bags=bags;b.open.put(at,prize);tiles++;owe(t,true,"Приз лотереи снеговика",List.of(prize));out.add(tile(b,at,prize));
                    boolean last=lottery.colours().get(b.tiles[at]).last();for(int i=0;i<b.tiles.length&&last;i++)last=b.open.containsKey(i)||!lottery.colours().get(b.tiles[i]).last();
                    if(last){
                        // The other tiles are only shown; what the player did not win stays in the bags.
                        var shown=bags.deepCopy();for(int i=0;i<b.tiles.length;i++)if(!b.open.containsKey(i)){var d=draw(lottery,b.tiles[i],shown);if(d!=null)out.add(tile(b,i,d));}
                        b.tiles=null;b.open.clear();b.closed++;attributes(viewer,t);
                    }
                    save(host.now());
                }
            }
        }
        answer(viewer,NewYearPackets.opened(seq,out));
    }
    /** null = the bag gives nothing; reported in the status. */
    private LootTables.Drop draw(Lottery lottery,int colour,JsonObject bags){
        String name=lottery.colours().get(colour).bag();
        for(int go=0;go<2;go++)try{for(int i=0;i<8;i++)for(var d:host.bag(name,bags,host.random()))return clean(d);error="bag "+name+" is empty";return null;}
            catch(RuntimeException broken){error="bag "+name+": "+broken.getMessage();for(String old:List.copyOf(bags.keySet()))bags.remove(old);} // an update changed the bags: start with full ones
        return null;
    }

    // ---- calendar ----
    /** Day that is open now, from 0; below 0 before the start. */
    private int today(){return (int)Math.floorDiv(Duration.between(start,LocalDateTime.ofInstant(Instant.ofEpochMilli(host.now()),ZONE)).getSeconds(),86400L);}
    private boolean over(){return !LocalDateTime.ofInstant(Instant.ofEpochMilli(host.now()),ZONE).isBefore(end);}
    private void calendar(Object viewer,int seq,int type){
        var t=tree(viewer);var list=new ArrayList<NewYearPackets.Day>();t.days.forEach((d,level)->list.add(new NewYearPackets.Day(d,level)));
        answer(viewer,NewYearPackets.calendar(seq,type,new NewYearPackets.Calendar(list,List.copyOf(t.weeks),List.copyOf(t.drops))));
    }
    /** Today is free, an earlier day costs. The level in the request is not used, the server knows it. */
    private void claimDay(Object viewer,NewYearPackets.ClaimDay r){
        var t=tree(viewer);int day=r.day(),today=today();if(day<0||day>today||day>=weeks.size()*7||over()||t.days.containsKey(day))return;
        if(day<today){Long cost=r.currency()==null?null:missed.get(r.currency());if(cost==null||!host.spend(viewer,r.currency(),cost))return;}
        t.days.put(day,t.level());days++;var gift=new ArrayList<LootTables.Drop>();int cases=levels.get(t.level()).daily();if(cases>0)gift.add(box(cases));
        var left=drops.keySet().stream().filter(d->!t.drops.contains(d)).toList();if(!left.isEmpty()){String id=left.get(host.random().nextInt(left.size()));t.drops.add(id);gift.add(drops.get(id));}
        owe(t,false,"Ежедневный подарок",gift);save(host.now());host.send(viewer,Wire.dynamic(NewYearPackets.CALENDAR_REWARD,NewYearPackets.calendarReward(day,false,amounts(gift))));
    }
    private void claimWeek(Object viewer,int week){
        var t=tree(viewer);if(week<0||week>=weeks.size()||weeks.get(week)==null||t.weeks.contains(week))return;for(int d=week*7;d<week*7+7;d++)if(!t.days.containsKey(d))return;
        t.weeks.add(week);var gift=List.of(weeks.get(week));owe(t,false,"Недельный подарок",gift);save(host.now());
        host.send(viewer,Wire.dynamic(NewYearPackets.CALENDAR_REWARD,NewYearPackets.calendarReward(week,true,amounts(gift))));
    }

    // ---- rewards ----
    private void owe(Tree t,boolean storage,String why,List<LootTables.Drop> gift){
        var piles=new ArrayList<LootTables.Drop>();for(var d:gift)for(int left=d.count();left>0;left-=PILE)piles.add(new LootTables.Drop(d.item(),Math.min(left,PILE),d.metadata(),d.tags()));
        if(!piles.isEmpty()){t.owed.add(new Reward(storage,why,List.copyOf(piles)));dirty=true;}
    }
    /** One at a time. The claim is on disk before its reward goes out; the entry leaves the list when the items have arrived. */
    private void deliver(Object viewer,Tree t,long now){
        var r=t.owed.peek();if(r==null||t.giving||now<t.retryAt)return;
        if(dirty)save(now);if(dirty){t.retryAt=now+5000;return;}
        t.giving=true;
        host.give(viewer,r.items(),r.storage(),r.why(),()->{t.giving=false;t.owed.remove(r);delivered++;save(host.now());},
            failed->{t.giving=false;t.retryAt=host.now()+1000;if(!failed.equals("inventory_busy")){error="reward: "+failed;t.owed.remove(r);t.owed.add(r);}});
    }

    /** At the end of joining the world. */
    void joined(Object viewer){
        var t=on?trees.get(host.character(viewer)):null;if(t!=null){attributes(viewer,t);showInWorld(viewer,t);}
        if(on){host.showBalance(viewer,snowflakes);host.showBalance(viewer,coal);}
    }
    void tick(Collection<?> viewers,long now){
        if(!on)return;
        if(!openings.isEmpty()){var again=new HashMap<>(openings);openings.clear();again.forEach((viewer,request)->{if(viewers.contains(viewer))open(viewer,request);});}
        if(!scenes.isEmpty()){var again=new HashMap<>(scenes);scenes.clear();again.forEach((viewer,request)->{if(viewers.contains(viewer))show(viewer,tree(viewer),request);});}
        for(Object viewer:viewers){var t=trees.get(host.character(viewer));if(t!=null)deliver(viewer,t,now);}
        if(dirty&&now-lastSave>1000)save(now);
    }

    // ---- /tree ----
    /** Admin command, words behind it. */
    String command(Object viewer,String... words){
        if(!on)return "Ёлочка выключена: "+error;
        var t=tree(viewer);String word=words.length==0?"":words[0];
        try{
            switch(word){
                case ""->{}
                case "toys"->{String set=words[1].toUpperCase(Locale.ROOT);var items=sets.get(set);if(items==null)return "Наборы: "+String.join(" ",sets.keySet());int n=words.length>2?amount(words[2]):1;for(int item:items)add(t.waiting,item,n);dirty=true;return "Набор "+set+" ×"+n+" ждёт в Ёлочке. Откройте её заново.";}
                case "snow"->host.earn(viewer,snowflakes,amount(words[1]));
                case "coal"->host.earn(viewer,coal,amount(words[1]));
                case "points"->{t.bonus=sum(t.bonus,amount(words[1]));dirty=true;settle(viewer,t);}
                case "reset"->{if(t.giving)return "Награда ещё в пути, повторите через секунду.";trees.remove(host.character(viewer));dirty=true;t=tree(viewer);attributes(viewer,t);showInWorld(viewer,t);return "Ёлочка пуста. Откройте её заново.";}
                default->{return "/tree [toys <набор> [число] | snow <число> | coal <число> | points <число> | reset]";}
            }
        }catch(IndexOutOfBoundsException|IllegalArgumentException wrong){return "Не хватает числа или набора: /tree "+word;}
        host.send(viewer,NewYearPackets.invitation(host.now()));
        return "Ёлочка: уровень "+(t.level()+1)+" из "+levels.size()+", очков "+points(t)+", разных игрушек "+t.toys.size()+" из "+toys.size()+", наборов "+t.sets.size()+" из "+sets.size()+
            "\nСнеговик: "+t.fed+", снежинок "+host.balance(viewer,snowflakes)+", угольков "+host.balance(viewer,coal)+", лотерей закрыто "+(closed(t,Mode.NORMAL)+closed(t,Mode.TURBO))+
            "\nКалендарь: сегодня день "+(today()+1)+(over()?" (событие окончено)":"")+", открыто "+t.days.size()+". Наград в пути: "+t.owed.size();
    }
    private static int amount(String word){int n=Integer.parseInt(word);if(n<1||n>1_000_000)throw new IllegalArgumentException("amount");return n;}

    // ---- looking up other trees ----
    private Tree named(String name){for(var t:trees.values())if(t.name.equalsIgnoreCase(name))return t;return null;}
    private NewYearPackets.Player player(String name){
        var t=named(name);if(t==null)return new NewYearPackets.Player(-1,name,new int[NewYearPackets.SLOTS*2],0,0,0,0);
        int at=ranking().indexOf(t);return row(at<0?-1:at+1,t);
    }
    private NewYearPackets.Player row(int place,Tree t){return new NewYearPackets.Player(place,t.name,pairs(t),t.fed,points(t),t.best,t.bonus);}
    /** Trees of this world with points, best first. Places count from 1. */
    private List<Tree> ranking(){return trees.values().stream().filter(t->!t.name.isEmpty()&&points(t)>0).sorted(Comparator.comparingInt((Tree t)->points(t)).reversed().thenComparing(t->t.name)).limit(1000).toList();}
    private List<NewYearPackets.Player> leaders(){var ranking=ranking();var rows=new ArrayList<NewYearPackets.Player>();for(int i=0;i<ranking.size();i++)rows.add(row(i+1,ranking.get(i)));return rows;}

    // ---- file ----
    private void save(long now){
        lastSave=now;var root=new JsonObject();trees.forEach((id,t)->root.add(id.toString(),write(t)));
        try{
            Files.createDirectories(file.toAbsolutePath().getParent());Path next=file.resolveSibling(file.getFileName()+".tmp");Files.write(next,GSON.toJson(root).getBytes(StandardCharsets.UTF_8));
            try{Files.move(next,file,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);}catch(AtomicMoveNotSupportedException other){Files.move(next,file,StandardCopyOption.REPLACE_EXISTING);}
            dirty=false;
        }catch(IOException failed){dirty=true;error="save: "+failed;}
    }
    @Override public void close(){if(dirty)save(host.now());}
    private static JsonObject write(Tree t){
        var o=new JsonObject();o.addProperty("name",t.name);o.add("slots",GSON.toJsonTree(t.slots));o.add("toys",GSON.toJsonTree(t.toys));o.add("waiting",GSON.toJsonTree(t.waiting));o.add("sets",GSON.toJsonTree(t.sets));
        o.addProperty("snowman",t.fed);o.addProperty("best",t.best);o.addProperty("bonus",t.bonus);o.addProperty("levels",t.levels);o.addProperty("carrot",t.steps);o.addProperty("mode",t.mode.name());
        var maps=new JsonObject();o.add("maps",maps);
        t.boards.forEach((mode,b)->{var m=new JsonObject();maps.add(mode.name(),m);m.addProperty("closed",b.closed);if(b.tiles==null)return;m.add("tiles",GSON.toJsonTree(b.tiles));var open=new JsonObject();m.add("open",open);b.open.forEach((at,d)->open.add(at.toString(),write(d)));});
        o.add("bags",t.bags);o.add("days",GSON.toJsonTree(t.days));o.add("weeks",GSON.toJsonTree(t.weeks));o.add("drops",GSON.toJsonTree(t.drops));
        var owed=new JsonArray();o.add("owed",owed);for(var r:t.owed){var row=new JsonObject();owed.add(row);row.addProperty("storage",r.storage());row.addProperty("why",r.why());var items=new JsonArray();row.add("items",items);for(var d:r.items())items.add(write(d));}
        return o;
    }
    private static JsonObject write(LootTables.Drop d){var o=new JsonObject();o.addProperty("id",d.item());o.addProperty("count",d.count());if(d.metadata()!=0)o.addProperty("metadata",d.metadata());if(d.tags()!=null)o.add("tags",d.tags());return o;}
    private static LootTables.Drop readDrop(JsonElement e){var o=e.getAsJsonObject();return new LootTables.Drop(o.get("id").getAsInt(),o.get("count").getAsInt(),number(o,"metadata",0),o.has("tags")?o.getAsJsonObject("tags"):null);}
    private Tree read(JsonObject o){
        var t=new Tree();t.name=o.get("name").getAsString();int[] slots=GSON.fromJson(o.get("slots"),int[].class);System.arraycopy(slots,0,t.slots,0,Math.min(slots.length,t.slots.length));
        for(var e:o.getAsJsonObject("toys").entrySet())t.toys.put(Integer.valueOf(e.getKey()),e.getValue().getAsInt());for(var e:o.getAsJsonObject("waiting").entrySet())t.waiting.put(Integer.valueOf(e.getKey()),e.getValue().getAsInt());
        o.getAsJsonArray("sets").forEach(e->t.sets.add(e.getAsString()));t.fed=o.get("snowman").getAsInt();t.best=o.get("best").getAsInt();t.bonus=o.get("bonus").getAsInt();t.levels=on?Math.min(levels.size(),o.get("levels").getAsInt()):o.get("levels").getAsInt();t.steps=o.get("carrot").getAsInt();t.mode=Mode.valueOf(o.get("mode").getAsString());
        for(var e:o.getAsJsonObject("maps").entrySet()){
            var b=board(t,Mode.valueOf(e.getKey()));var m=e.getValue().getAsJsonObject();b.closed=m.get("closed").getAsInt();if(!m.has("tiles"))continue;byte[] saved=GSON.fromJson(m.get("tiles"),byte[].class);
            if(on&&(saved.length!=width*height||!known(saved,lotteries.get(Mode.valueOf(e.getKey())).colours().size())))continue; // another map size after an update: a new map
            b.tiles=saved;for(var d:m.getAsJsonObject("open").entrySet())b.open.put(Integer.valueOf(d.getKey()),readDrop(d.getValue()));
        }
        t.bags=o.getAsJsonObject("bags");for(var e:o.getAsJsonObject("days").entrySet())t.days.put(Integer.valueOf(e.getKey()),e.getValue().getAsInt());o.getAsJsonArray("weeks").forEach(e->t.weeks.add(e.getAsInt()));o.getAsJsonArray("drops").forEach(e->t.drops.add(e.getAsString()));
        for(var e:o.getAsJsonArray("owed")){var row=e.getAsJsonObject();var items=new ArrayList<LootTables.Drop>();row.getAsJsonArray("items").forEach(d->items.add(readDrop(d)));t.owed.add(new Reward(row.get("storage").getAsBoolean(),row.get("why").getAsString(),List.copyOf(items)));}
        return t;
    }
    private static boolean known(byte[] tiles,int colours){for(byte b:tiles)if(b<0||b>=colours)return false;return true;}

    Map<String,Object> status(){
        var m=new TreeMap<String,Object>();m.put("on",on);m.put("error",error);m.put("unknownItems",List.copyOf(unknown));m.put("toys",toys.size());m.put("trees",trees.size());m.put("opened",opened);m.put("tiles",tiles);m.put("days",days);
        m.put("delivered",delivered);m.put("owed",trees.values().stream().mapToInt(t->t.owed.size()).sum());m.put("malformed",malformed);if(on)m.put("today",today()+1);return m;
    }
}
