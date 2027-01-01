package szserver.net;

import com.google.gson.*;
import szserver.inventory.ItemStack;
import szserver.util.GameResources;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Trader windows. Stock comes from {@code assets/customnpcs/trader/traders/<id>.json}, prices from {@code prices.json}
 * through {@link Economy}. Only rouble groups are offered.
 *
 * S2C 899 (539952017) open {i32 entity; VendorSession; i32 window}
 * C2S 113 buy {i32 n; n * (i32 offerIndex, i32 count); UTF token; i16 window; i16 seq}
 * C2S 557 sell {UTF token; i16 window; i16 seq}
 * C2S 1038 reset cart {}
 * S2C 831 (1355571668) limit counters
 * C2S 785 -> S2C 1524 (811671987): purchase token, request 63 -> response 15, request 64 -> response 110
 */
public final class Traders {
    public static final int OPEN_USE=1989,RPC=785,BUY=113,SELL=557,RESET=1038;
    public static final int WINDOW=41;
    private static final int MAX_SELL=450,MAX_BUY=900;

    /** {@code count} units of {@code item} for {@code price} roubles. */
    public record Offer(int item,int count,long price,String name,int row,Terms terms,List<String> locks){ // locks = text keys of what the player lacks, empty = for sale
        public Offer(int item,int count,long price,String name){this(item,count,price,name,0);}
        public Offer(int item,int count,long price,String name,int row){this(item,count,price,name,row,Terms.NONE,List.of());}}
    /** Conditions of the group an offer stands in; fixed = "noDiscounts". */
    record Terms(Reputation.Access access,boolean fixed){static final Terms NONE=new Terms(null,false);}
    /** alliance = required player alliance from accessRules {"type":"player_alliance","alliance_id":...} (null = anyone); allies = the factions on its side as well. */
    public record Stock(String id,int type,List<Offer> sold,List<Offer> bought,String alliance,List<Barter> barters,List<Reputation.Discount> cheaper,List<Reputation.Discount> dearer,boolean allies){
        public Stock(String id,int type,List<Offer> sold,List<Offer> bought,String alliance,List<Barter> barters){this(id,type,sold,bought,alliance,barters,List.of(),List.of(),false);}
        public Stock(String id,int type,List<Offer> sold,List<Offer> bought,String alliance,List<Barter> barters,List<Reputation.Discount> cheaper,List<Reputation.Discount> dearer){this(id,type,sold,bought,alliance,barters,cheaper,dearer,false);}
        /** Whether the trader deals with a player of this faction. */
        boolean serves(String faction){return alliance==null||playerFaction(alliance).equals(faction)||allies&&!NoticeBoards.side(faction).isEmpty()&&NoticeBoards.side(faction).equals(NoticeBoards.side(playerFaction(alliance)));}
        boolean empty(){return sold.isEmpty()&&bought.isEmpty()&&barters.isEmpty();}}
    /** The hub equipment traders have one config per side: the one for this player. */
    static String forSide(String trader,String faction){
        if(trader==null||!trader.startsWith("trader_rostok_")&&!trader.startsWith("trader_sever_")||!trader.endsWith("_stalker")&&!trader.endsWith("_bandit"))return trader;
        String side=NoticeBoards.side(faction);return side.isEmpty()?trader:trader.substring(0,trader.lastIndexOf('_')+1)+side;
    }
    /** The stock as one player gets it. level = 1-based level by faction id. */
    static Stock view(Stock all,java.util.function.ToIntFunction<String> level,String faction){
        double less=Reputation.best(all.cheaper(),level,faction),more=Reputation.best(all.dearer(),level,faction);
        var sold=new ArrayList<Offer>();var at=new HashMap<Long,Integer>();
        for(var o:all.sold()){
            var locks=o.terms().access()==null?List.<String>of():o.terms().access().missing(level,faction);
            var mine=new Offer(o.item(),o.count(),o.terms().fixed()?o.price():Math.max(1,(long)Math.ceil(o.price()*(1-less)-1e-9)),o.name(),o.row(),o.terms(),locks);
            long key=o.item()*100_000L+o.count();Integer old=at.get(key);
            if(old==null){at.put(key,sold.size());sold.add(mine);}else if(!sold.get(old).locks().isEmpty()&&locks.isEmpty())sold.set(old,mine);
        }
        var bought=new ArrayList<Offer>();var seen=new HashSet<Integer>();
        for(var o:all.bought())if((o.terms().access()==null||o.terms().access().allows(level,faction))&&seen.add(o.item()))
            bought.add(o.terms().fixed()?o:new Offer(o.item(),o.count(),(long)Math.floor(o.price()*(1+more)+1e-9),o.name(),o.row(),o.terms(),List.of()));
        return new Stock(all.id(),all.type(),List.copyOf(sold),List.copyOf(bought),all.alliance(),all.barters(),all.cheaper(),all.dearer(),all.allies());
    }
    /** One barter alternative: items (int[]{item, count}) plus a price in a currency. */
    public record BarterOffer(List<int[]> items,String currency,long cost,int index){ // index = position in the client's offer list
        public BarterOffer(List<int[]> items,String currency,long cost){this(items,currency,cost,0);}}
    /** One recipe from customnpcs/trader/barters/<trader>.json. id = index in the registry. */
    public record Barter(int id,String trader,String group,int row,int result,int resultCount,List<BarterOffer> offers,boolean canChange,int maxBuy,int entry,String tree,Reputation.Access access){ // entry = raw JSON index, tree = barter tree id or null
        public Barter(int id,String trader,String group,int row,int result,int resultCount,List<BarterOffer> offers,boolean canChange,int maxBuy,int entry,String tree){this(id,trader,group,row,result,resultCount,offers,canChange,maxBuy,entry,tree,null);}
        public Barter(int id,String trader,String group,int row,int result,int resultCount,List<BarterOffer> offers,boolean canChange,int maxBuy){this(id,trader,group,row,result,resultCount,offers,canChange,maxBuy,0,null,null);}}
    /** Barter tree header of a barters/*.json file. rules = {alliance id, "ally" or ""}. */
    public record TreeTrader(String id,String tree,int order,int priority,String settlement,List<String[]> rules){
        boolean visibleTo(String faction){return admits(rules,faction);}
    }
    /** rules = {alliance id, "ally" or ""}; all of them must fit. */
    static boolean admits(List<String[]> rules,String faction){for(String[] r:rules){String own=playerFaction(r[0]);if(!own.equals(faction)&&!(r[1].equals("ally")&&allied(own,faction)))return false;}return true;}
    /** bundle/alliances.json: stalkers with duty and freedom, bandits with merc and covenant. */
    static boolean allied(String own,String faction){return switch(own){case "stalker"->"duty".equals(faction)||"freedom".equals(faction);case "bandit"->"merc".equals(faction)||"covenant".equals(faction);default->false;};}
    private volatile Map<String,Path> barterFiles;private volatile Map<String,TreeTrader> treeTraders=Map.of();
    /** Files are keyed by their inner "id", which differs from the file name (trader_sever_duty.json = trader_duty). */
    private synchronized Map<String,Path> barterFiles(){
        if(barterFiles!=null)return barterFiles;
        var files=new HashMap<String,Path>();var trees=new TreeMap<String,TreeTrader>();
        try(var walk=GameResources.walk(configs.resolve("assets/customnpcs/trader/barters"))){
            for(Path file:walk.filter(GameResources::isFile).filter(p->p.getFileName().toString().endsWith(".json")).toList())try{
                var root=Economy.parseJson5(GameResources.readString(file));String name=file.getFileName().toString(),id=text(root,"id");if(id==null)id=name.substring(0,name.length()-5);
                files.put(id,file);
                if(!root.has("useBarterTree")||!root.get("useBarterTree").getAsBoolean())continue;
                var rules=new ArrayList<String[]>();
                if(root.has("barterTreeVisibiltyRules"))for(var r:root.getAsJsonArray("barterTreeVisibiltyRules")){var o=r.getAsJsonObject();
                    if("player_alliance".equals(text(o,"type")))rules.add(new String[]{text(o,"alliance_id"),"ally".equals(text(o,"relation"))?"ally":""});}
                String tree=text(root,"barterTreeId"),settlement=text(root,"barterTreeSettlement");
                trees.put(id,new TreeTrader(id,tree==null?BarterTreePackets.DEFAULT_TREE:tree,(int)number(root,"barterTreeOrder",0),(int)number(root,"barterTreePriority",-1),settlement==null?"":settlement,List.copyOf(rules)));
            }catch(Exception error){lastError="barter file "+file.getFileName()+": "+error;}
        }catch(Exception error){lastError="barter files: "+error;}
        treeTraders=trees;return barterFiles=files;
    }
    public TreeTrader treeTrader(String id){barterFiles();return id==null?null:treeTraders.get(id);}
    public int treeTraderCount(){barterFiles();return treeTraders.size();}
    public boolean isTree(String id){barterFiles();return treeTraders.values().stream().anyMatch(t->t.tree().equals(id));}
    /** Traders shown in a tree. The one the player talks to replaces the one in its column (forcedTrader in 1035). */
    public List<TreeTrader> treeFor(String tree,String faction,String talking){
        barterFiles();var out=new ArrayList<TreeTrader>();for(var t:treeTraders.values())if(t.tree().equals(tree)&&t.visibleTo(faction))out.add(t);
        var own=treeTraders.get(talking==null?"":talking);if(own!=null&&own.tree().equals(tree)){out.removeIf(t->t.order()==own.order());out.add(own);}
        return out;
    }
    /** Recipe of a tree node (C2S 2001), or null when it is not available. */
    public Barter treeBarter(BarterTreePackets.Go go){
        if(treeTrader(go.traderId())==null)return null;
        for(var b:stock(go.traderId()).barters())if(b.group().equals(go.group())&&b.entry()==go.barterIndex())return b;
        return null;
    }
    /** Barter currencies -> wallet attribute id. */
    public static final Map<String,Integer> BARTER_CURRENCIES=Map.of("money",387,"sleeves",389);
    public static final int BARTER_WINDOW=42;
    /** Set by the boot self-check of 1936. */
    public static volatile boolean bartersEnabled;
    private final List<Barter> barterRegistry=new java.util.concurrent.CopyOnWriteArrayList<>();
    public Barter barter(int id){return id>=0&&id<barterRegistry.size()?barterRegistry.get(id):null;}
    private final Map<Integer,PersonalLimits.Limit> limits=new ConcurrentHashMap<>();private final Set<Integer> temporary=ConcurrentHashMap.newKeySet();
    /** null = as often as the player likes. */
    PersonalLimits.Limit limit(Barter b){return limits.get(b.id());}
    private synchronized List<Barter> barters(String trader){
        var out=new ArrayList<Barter>();Path file=barterFiles().get(trader);if(file==null)return out;var treeInfo=treeTraders.get(trader);String tree=treeInfo==null?null:treeInfo.tree();
        JsonObject root;try{root=Economy.parseJson5(GameResources.readString(file));}catch(Exception error){lastError="barters "+trader+": "+error.getClass().getSimpleName();return out;}
        if(!root.has("groups")||!root.get("groups").isJsonObject())return out;
        int groupIndex=-1;
        for(var group:root.getAsJsonObject("groups").entrySet()){
            if(!group.getValue().isJsonObject())continue;groupIndex++;var g=group.getValue().getAsJsonObject();
            if(!g.has("entries")||!g.get("entries").isJsonArray())continue;String groupCurrency=text(g,"currency");var access=Reputation.access(g.get("accessRules"));
            int entry=-1;
            for(var cell:g.getAsJsonArray("entries")){
                entry++;if(!cell.isJsonObject()||out.size()>=400)continue;var e=cell.getAsJsonObject();
                if(!e.has("result")||!e.get("result").isJsonObject())continue;var r=e.getAsJsonObject("result");
                Integer result=economy.resolveItem(text(r,"id"));if(result==null)continue;
                int resultCount=r.has("stackSize")?Math.max(1,r.get("stackSize").getAsInt()):1;
                var offers=new ArrayList<BarterOffer>();
                if(e.has("completeOffers")&&e.get("completeOffers").isJsonArray()){
                    int i=0;for(var o:e.getAsJsonArray("completeOffers")){if(o.isJsonObject()){var oo=o.getAsJsonObject();
                        addOffer(offers,i,oo.get("requiredItems"),text(oo,"currency")!=null?text(oo,"currency"):groupCurrency,(long)number(oo,"cost",0));}i++;}
                }else{ // as in the client: a flat item list is one offer, no items = price only
                    var list=e.has("offers")&&e.get("offers").isJsonArray()?e.getAsJsonArray("offers"):new JsonArray();
                    if(list.size()==0||!list.get(0).isJsonArray()){var one=new JsonArray();one.add(list);list=one;}
                    for(int i=0;i<list.size();i++)addOffer(offers,i,list.get(i),pick(e.get("currency"),i,groupCurrency),(long)pickNumber(e.get("cost"),i));
                }
                if(offers.isEmpty())continue;
                boolean change=e.has("canChangeBuyAmount")&&e.get("canChangeBuyAmount").getAsBoolean();
                int max=e.has("maxBuyAmount")?Math.max(1,Math.min(999,e.get("maxBuyAmount").getAsInt())):99;
                var b=new Barter(barterRegistry.size(),trader,group.getKey(),groupIndex,result,resultCount,List.copyOf(offers),change,max,entry,tree,access);
                if(e.has("areTempItemsAllowed")&&e.get("areTempItemsAllowed").getAsBoolean())temporary.add(b.id());
                if(e.has("personalLimit")&&text(e,"limitKey")!=null)limits.put(b.id(),new PersonalLimits.Limit(text(e,"limitKey"),e.get("personalLimit").getAsInt()));
                barterRegistry.add(b);out.add(b);
            }
        }
        return out;
    }
    private void addOffer(List<BarterOffer> out,int index,JsonElement items,String currency,long cost){
        if(currency==null)currency="money";if(!BARTER_CURRENCIES.containsKey(currency)||items==null||!items.isJsonArray()||cost<0)return;
        var req=new ArrayList<int[]>();
        for(var it:items.getAsJsonArray()){if(!it.isJsonObject())return;var o=it.getAsJsonObject();Integer item=economy.resolveItem(text(o,"id"));if(item==null)return;
            int count=o.has("stackSize")?Math.max(1,Math.min(100000,o.get("stackSize").getAsInt())):1;req.add(new int[]{item,count});}
        if(!req.isEmpty()||cost>0)out.add(new BarterOffer(List.copyOf(req),currency,cost,index));
    }
    private static String pick(JsonElement e,int i,String fallback){if(e==null||e.isJsonNull())return fallback;if(e.isJsonArray()){var a=e.getAsJsonArray();return a.size()==0?fallback:a.get(Math.min(i,a.size()-1)).getAsString();}return e.getAsString();}
    private static double pickNumber(JsonElement e,int i){if(e==null||e.isJsonNull())return 0;if(e.isJsonArray()){var a=e.getAsJsonArray();return a.size()==0?0:a.get(Math.min(i,a.size()-1)).getAsDouble();}return e.getAsDouble();}
    /** Config alliance ids (plural) -> player faction ids (Factions.normalize). */
    public static String playerFaction(String alliance){return alliance==null?null:switch(alliance){case "stalkers"->"stalker";case "bandits"->"bandit";default->alliance;};}
    public static String allianceName(String alliance){return switch(alliance==null?"":alliance){case "stalkers"->"Сталкеры";case "bandits"->"Бандиты";case "duty"->"Рубеж";case "freedom"->"Заря";case "merc"->"Наёмники";case "covenant"->"Завет";default->String.valueOf(alliance);};}
    /** Trader ids of customnpcs/trader/traders, sorted. */
    public List<String> ids(){
        var out=new TreeSet<String>();Path dir=configs.resolve("assets/customnpcs/trader/traders");
        try(var files=GameResources.walk(dir)){files.filter(GameResources::isFile).forEach(p->{String n=p.getFileName().toString();if(n.endsWith(".json"))out.add(n.substring(0,n.length()-5));});}
        catch(Exception error){lastError="ids: "+error.getClass().getSimpleName();}
        return List.copyOf(out);
    }
    public record Window(int entity,String botId,Stock stock,long openedAt){}

    private final Economy economy;private final Path configs;
    private final Map<String,Stock> cache=new ConcurrentHashMap<>();
    private volatile String lastError="";

    public Traders(Economy economy,Path configs){this.economy=economy;this.configs=configs;}

    public void clear(){cache.clear();barterFiles=null;}
    public String lastError(){return lastError;}

    /** Rouble stock of a trader, cached; throws IllegalArgumentException for an unknown id. */
    public Stock stock(String id){
        Stock cached=cache.get(id);if(cached!=null)return cached;
        if(!id.matches("[a-z0-9_]{1,64}"))throw new IllegalArgumentException("trader id");if(Services.of(id)!=null)throw new IllegalArgumentException("Не торговец: "+id);
        JsonObject root;
        try{root=Economy.parseJson5(GameResources.readString(configs.resolve("assets/customnpcs/trader/traders/"+id+".json")));}
        catch(Exception error){lastError=id+": "+error.getClass().getSimpleName();throw new IllegalArgumentException("Нет такого торговца в конфигах: "+id);}
        String declared=root.has("type")&&root.get("type").isJsonPrimitive()?root.get("type").getAsString():"";
        int type=switch(declared){case "buyer"->1;case "supplier"->3;case "trader"->2;default->id.startsWith("buyer_")?1:id.startsWith("supplier_")?3:2;};
        double sellFactor=number(root,"soldToPlayerPriceFactor",1),buyFactor=number(root,"boughtFromPlayerPriceFactor",1);
        var sold=new ArrayList<Offer>();var bought=new ArrayList<Offer>();
        Set<String> seenSold=new HashSet<>(),seenBought=new HashSet<>();
        for(var entry:entries(root.get("soldToPlayer"))){
            if(sold.size()>=MAX_SELL)break;
            Integer item=economy.resolveItem(entry.name());if(item==null||!seenSold.add(item+"x"+entry.stack()+"@"+System.identityHashCode(entry.terms())))continue;
            Double unit=economy.unitBuy(item);if(unit==null)continue;
            long price=Math.max(1,(long)Math.ceil(unit*entry.stack()*sellFactor-1e-9));
            sold.add(new Offer(item,entry.stack(),price,entry.name(),entry.row(),entry.terms(),List.of()));
        }
        for(var entry:entries(root.get("boughtFromPlayer"))){
            if(bought.size()>=MAX_BUY)break;
            Integer item=economy.resolveItem(entry.name());if(item==null||!seenBought.add(item+"@"+System.identityHashCode(entry.terms())))continue;
            Double unit=economy.unitSell(item);if(unit==null)continue;
            long price=(long)Math.floor(unit*buyFactor+1e-9);if(price<1)continue;
            bought.add(new Offer(item,1,price,entry.name(),entry.row(),entry.terms(),List.of()));
        }
        String alliance=null;boolean allies=false;
        if(root.has("accessRules")&&root.get("accessRules").isJsonArray())for(var rule:root.getAsJsonArray("accessRules"))
            if(rule.isJsonObject()&&"player_alliance".equals(text(rule.getAsJsonObject(),"type"))){alliance=text(rule.getAsJsonObject(),"alliance_id");allies="ally".equals(text(rule.getAsJsonObject(),"relation"));}
        var stock=new Stock(id,type,List.copyOf(sold),List.copyOf(bought),alliance,List.copyOf(barters(id)),Reputation.discounts(root.get("soldToPlayerDiscounts")),Reputation.discounts(root.get("boughtFromPlayerDiscounts")),allies);cache.put(id,stock);return stock;
    }

    private record Entry(String name,int stack,int row,Terms terms){Entry at(int r,Terms t){return new Entry(name,stack,r,t);}}
    private static Terms terms(JsonObject group){return new Terms(Reputation.access(group.get("accessRules")),group.has("noDiscounts")&&group.get("noDiscounts").getAsBoolean());}
    /** Stock layouts: {"groups":[..],"entries":[[{item,group}..]..]} and {group:{currency,entries:[..]}}; rouble groups only. */
    private static List<Entry> entries(JsonElement section){
        var out=new ArrayList<Entry>();if(section==null||!section.isJsonObject())return out;var object=section.getAsJsonObject();
        if(object.has("groups")&&object.has("entries")&&object.get("entries").isJsonArray()){
            var money=new HashMap<String,Terms>();
            for(var g:object.getAsJsonArray("groups"))if(g.isJsonObject()){var group=g.getAsJsonObject();if(currency(group).equals("money")&&group.has("name"))money.put(group.get("name").getAsString(),terms(group));}
            int rowIndex=-1;
            for(var row:object.getAsJsonArray("entries")){rowIndex++; // one JSON row = one grid row (sortOrder)
                var cells=row.isJsonArray()?row.getAsJsonArray():wrap(row);
                for(var cell:cells){
                    if(!cell.isJsonObject())continue;var c=cell.getAsJsonObject();
                    String group=c.has("group")?c.get("group").getAsString():"default";if(!money.containsKey(group))continue;
                    Entry e=entry(c.get("item"));if(e!=null)out.add(e.at(rowIndex,money.get(group)));
                }
            }
            return out;
        }
        int groupIndex=-1;
        for(var group:object.entrySet()){
            if(!group.getValue().isJsonObject())continue;groupIndex++;var g=group.getValue().getAsJsonObject();
            if(!currency(g).equals("money")||!g.has("entries")||!g.get("entries").isJsonArray())continue;
            var terms=terms(g);for(var cell:g.getAsJsonArray("entries")){Entry e=entry(cell);if(e!=null)out.add(e.at(groupIndex,terms));}
        }
        return out;
    }
    private static JsonArray wrap(JsonElement e){var a=new JsonArray();a.add(e);return a;}
    private static String currency(JsonObject group){return group.has("currency")&&group.get("currency").isJsonPrimitive()?group.get("currency").getAsString():"money";}
    private static Entry entry(JsonElement cell){
        if(cell==null||cell.isJsonNull())return null;
        if(cell.isJsonPrimitive())return new Entry(cell.getAsString(),1,0,Terms.NONE);
        if(!cell.isJsonObject())return null;var o=cell.getAsJsonObject();
        if(o.has("item")&&!o.has("id"))return entry(o.get("item"));
        if(!o.has("id"))return null;
        int stack=o.has("stackSize")?Math.max(1,Math.min(10000,o.get("stackSize").getAsInt())):1;
        return new Entry(o.get("id").getAsString(),stack,0,Terms.NONE);
    }
    private static String text(JsonObject o,String key){return o.has(key)&&o.get(key).isJsonPrimitive()?o.get(key).getAsString():null;}
    private static double number(JsonObject o,String key,double fallback){try{return o.has(key)?o.get(key).getAsDouble():fallback;}catch(RuntimeException e){return fallback;}}

    // packets
    /** S2C 332 (880197079) {i32 n; n * (i32 entity, bool friendly)}. Trader NPCs are hostile to the client
     * (red crosshair, no interaction) unless listed here. */
    public static byte[] friendly(int entity){return availability(java.util.Map.of(entity,true));}
    public static byte[] availability(java.util.Map<Integer,Boolean> npcs){
        return Wire.dynamic("880197079",Wire.bytes(out->{out.writeInt(npcs.size());for(var e:npcs.entrySet()){out.writeInt(e.getKey());out.writeBoolean(e.getValue());}}));
    }
    /** S2C 165 (1510143044) {UUID npc; bool techObject; bool talkable; bool flag}. talkable enables the "talk" prompt,
     * whose key sends C2S 1583 {i32 entity}. */
    public static byte[] talkable(java.util.UUID npc){
        return Wire.dynamic("1510143044",Wire.bytes(out->{out.writeLong(npc.getMostSignificantBits());out.writeLong(npc.getLeastSignificantBits());out.writeBoolean(false);out.writeBoolean(true);out.writeBoolean(false);}));
    }
    /** S2C 899, bound to an NPC entity. */
    public static byte[] open(int entity,Stock stock){return open(entity,stock,b->List.of());}
    /** locks: text keys of what the player lacks for a recipe. */
    static byte[] open(int entity,Stock stock,java.util.function.Function<Barter,List<String>> locks){
        return Wire.dynamic("539952017",Wire.bytes(out->{out.writeInt(entity);session(out,stock,locks);out.writeInt(WINDOW);}));
    }
    private static void session(DataOutputStream out,Stock stock,java.util.function.Function<Barter,List<String>> locks)throws IOException{
        out.writeUTF(stock.id());out.writeInt(stock.type());
        out.writeInt(stock.sold().size());
        for(int i=0;i<stock.sold().size();i++){Offer o=stock.sold().get(i);
            out.write(InventoryPackets.stack(new ItemStack(o.item(),o.count(),0,new byte[0])));
            out.writeUTF("money");out.writeInt((int)Math.min(Integer.MAX_VALUE,o.price()));out.writeUTF("s"+i);
            CrucialWire.texts(out,o.locks().stream().map(CrucialWire.Text::key).toList()); // any line = greyed out, shown as the reason
            out.writeBoolean(true);     // no limit
            out.writeInt(o.row());out.writeBoolean(false); // sortOrder: same value = same grid row
            exchange(out);
        }
        out.writeInt(stock.bought().size());
        for(int i=0;i<stock.bought().size();i++){Offer o=stock.bought().get(i);
            out.write(InventoryPackets.stack(new ItemStack(o.item(),1,0,new byte[0])));
            out.writeUTF("money");out.writeInt((int)Math.min(Integer.MAX_VALUE,o.price()));out.writeInt(o.row()); // sortOrder
            out.writeBoolean(true);     // no limit
            out.writeUTF("b"+i);exchange(out);
        }
        var links=bartersEnabled?stock.barters():List.<Barter>of();
        out.writeInt(links.size()); // barter links: stack, id, key, 0 texts, no limit, sortOrder
        var currencies=new LinkedHashSet<String>();currencies.add("money");
        for(Barter b:links){
            out.write(InventoryPackets.stack(new ItemStack(b.result(),b.resultCount(),0,new byte[0])));
            out.writeInt(b.id());out.writeUTF("x"+b.id());CrucialWire.texts(out,locks.apply(b).stream().map(CrucialWire.Text::key).toList());out.writeBoolean(true);out.writeInt(1000+b.row());
            for(var o:b.offers())currencies.add(o.currency());
        }
        out.writeInt(0);                // limit counters
        out.writeBoolean(false);
        out.writeBoolean(false);exchange(out);                       // exchange method present
        out.writeBoolean(false);out.writeInt(currencies.size());for(String c:currencies)out.writeUTF(c); // currency set present
        out.writeBoolean(false);
    }
    private static void exchange(DataOutputStream out)throws IOException{out.writeUTF("money");out.writeBoolean(true);}
    /** S2C 1936 (1272069765): barter window of one recipe. */
    public static byte[] openBarter(Barter b,int variant,String title,Extra extra){return Wire.dynamic("1272069765",barterBody(b,variant,title,extra));}
    /** temporary = items with an end date count too; used = how often the player has made a limited exchange. */
    public record Extra(boolean temporary,PersonalLimits.Limit limit,int used){static final Extra NONE=new Extra(false,null,0);}
    Extra extra(Barter b,int used){return new Extra(temporary.contains(b.id()),limits.get(b.id()),used);}
    /** S2C 340: new count of a limited exchange in the open window. */
    public static byte[] limitUsed(int used){return Wire.dynamic("987380726",Wire.bytes(o->o.writeInt(used)));}
    public static byte[] barterBody(Barter b,int variant,String title,Extra extra){
        return Wire.bytes(o->{
            o.writeBoolean(b.canChange());o.writeInt(b.maxBuy());o.writeBoolean(false);
            o.writeInt(b.offers().size());
            for(var of:b.offers()){o.writeInt(of.items().size());for(int[] r:of.items()){o.writeInt(r[0]);o.writeInt(r[1]);o.writeInt(0);o.writeInt(-1);}o.writeUTF(of.currency());o.writeLong(of.cost());}
            o.writeBoolean(extra.temporary());o.writeBoolean(false);o.writeInt(b.row());
            o.writeInt(b.result());o.writeInt(b.resultCount());o.writeInt(0);o.writeInt(-1);o.writeUTF(b.group());
            var limit=extra.limit();o.writeUTF(limit==null?String.valueOf(b.result()):limit.key());limitNone(o);o.writeInt(limit==null?0:limit.most());limitNone(o);o.writeInt(0);
            o.writeInt(b.id());o.writeInt(variant);o.writeInt(extra.used());
            o.writeBoolean(true);o.writeInt(0);o.writeBoolean(false); // no limit, no texts, recipe not taken
            if(b.tree()==null)o.writeBoolean(true);else{o.writeBoolean(false);o.writeUTF(b.tree());}if(title==null)o.writeBoolean(true);else{o.writeBoolean(false);o.writeUTF(title);}
            o.writeInt(0);o.writeInt(BARTER_WINDOW);});
    }
    private static void limitNone(DataOutputStream o)throws IOException{o.writeInt(0);o.writeBoolean(true);o.writeBoolean(true);o.writeBoolean(true);o.writeBoolean(true);}
    /** C2S 1125 {i32 barterId; i32 variant; nullable UTF context}. */
    public static int[] barterRequest(byte[] body)throws IOException{var in=Wire.input(body);int id=in.readInt(),v=in.readInt();if(!in.readBoolean())in.readUTF();return new int[]{id,v};}
    /** C2S 1640 {i32 amount; bool useTradePoints; UTF token} -> amount. */
    public static int barterExchange(byte[] body)throws IOException{var in=Wire.input(body);int amount=in.readInt();in.readBoolean();in.readUTF();return amount;}
    /** S2C 831 without counters; makes the client refresh the open window. */
    public static byte[] refresh(){return Wire.dynamic("1355571668",Wire.bytes(out->out.writeInt(0)));}

    /** C2S 785 purchase token; returns the 1524 reply, or null for other request types. */
    public static byte[] rpc(byte[] body,String player)throws IOException{
        var in=Wire.input(body);if(in.available()<6)return null;int sequence=in.readInt();int type=in.readUnsignedShort();
        if(type==63)return Wire.dynamic("811671987",Wire.bytes(out->{out.writeInt(sequence);out.writeShort(15);out.writeBoolean(true);out.writeBoolean(true);out.writeBoolean(true);}));
        if(type==64)return Wire.dynamic("811671987",Wire.bytes(out->{out.writeInt(sequence);out.writeShort(110);out.writeBoolean(false);out.writeUTF("local");out.writeUTF(player);out.writeInt(0);}));
        return null;
    }
    public record Purchase(List<int[]> lines,int window,int sequence){}
    /** C2S 113, lines {offerIndex, count}. */
    public static Purchase purchase(byte[] body)throws IOException{
        var in=Wire.input(body);int n=in.readInt();if(n<0||n>256)throw new IOException("vendor_cart_size");
        var lines=new ArrayList<int[]>();for(int i=0;i<n;i++){int index=in.readInt(),count=in.readInt();if(count<1||count>10000)throw new IOException("vendor_cart_count");lines.add(new int[]{index,count});}
        in.readUTF();int window=in.readShort(),sequence=in.readShort();
        return new Purchase(List.copyOf(lines),window,sequence);
    }
    public record Ticket(int window,int sequence){}
    /** C2S 557 and other token + window packets. */
    public static Ticket ticket(byte[] body)throws IOException{var in=Wire.input(body);in.readUTF();return new Ticket(in.readShort(),in.readShort());}
}
