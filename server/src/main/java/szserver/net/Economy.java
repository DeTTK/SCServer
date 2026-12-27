package szserver.net;

import com.google.gson.*;
import szserver.util.GameResources;
import szserver.util.ItemResources;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Rouble balances in the player snapshot, trader prices from the game configs, kill rewards.
 * Balances also feed the character {@code money} field through {@link LocalAccounts#moneySource}.
 */
public final class Economy {
    private final Map<UUID,Long> balances=new ConcurrentHashMap<>();
    private final Map<Integer,Double> buy=new HashMap<>();      // item id -> unit price when buying (ammo is fractional per round)
    private final Map<Integer,Double> sell=new HashMap<>();     // item id -> unit price when selling
    private volatile java.util.function.BiConsumer<UUID,Long> listener=(id,value)->{};
    /** Called after every balance change. */
    public void onChange(java.util.function.BiConsumer<UUID,Long> listener){this.listener=Objects.requireNonNull(listener);}
    private final Map<String,Integer> nameToId=new HashMap<>(); // unlocalized_name -> item id
    /** command_item id -> config "commands" (string or list), e.g. "gif @p 12740 30". */
    private final Map<Integer,List<String>> commandItems=new HashMap<>();
    /** Other currencies: currency id -> character -> amount. */
    private final Map<String,Map<UUID,Long>> wallets=new ConcurrentHashMap<>();
    private long startingBalance=5000;
    private long rewardMutant=500,rewardZombie=150,rewardStalker=0;
    private final Set<UUID> dirty = new LinkedHashSet<>();
    private boolean configDirty;
    private volatile boolean pricesLoaded;
    private volatile String priceError="";
    public Economy(Path configs){
        try{loadPrices(configs);pricesLoaded=true;}catch(Exception error){priceError=error.getClass().getSimpleName()+(error.getMessage()==null?"":": "+error.getMessage());System.err.println("[Economy] prices unavailable: "+priceError);}
    }

    // balances
    public long balance(UUID id){return id==null?0:balances.getOrDefault(id,startingBalance);}
    public long earn(UUID id,long amount){if(id==null||amount<=0)return balance(id);long value=Math.addExact(balance(id),amount);balances.put(id,value);dirty.add(id);listener.accept(id,value);return value;}
    public boolean spend(UUID id,long amount){if(id==null||amount<0)return false;long value=balance(id);if(value<amount)return false;balances.put(id,value-amount);dirty.add(id);listener.accept(id,value-amount);return true;}
    public void set(UUID id,long amount){if(id==null)return;balances.put(id,Math.max(0,amount));dirty.add(id);listener.accept(id,Math.max(0,amount));}

    // prices
    /** Cost of {@code count} units, rounded up; null when not sold for roubles. */
    public Long buyCost(int id,long count){Double unit=buy.get(id);return unit==null?null:Math.max(1,(long)Math.ceil(unit*count-1e-9));}
    /** Payment for {@code count} units, rounded down; null when not bought for roubles. */
    public List<String> commands(int id){return commandItems.get(id);}
    public long wallet(UUID id,String currency){if(id==null)return 0;var w=wallets.get(currency);Long v=w==null?null:w.get(id);return v==null?0:v;}
    public long earnCurrency(UUID id,String currency,long amount){if(id==null||amount<=0)return wallet(id,currency);long v=wallets.computeIfAbsent(currency,k->new ConcurrentHashMap<>()).merge(id,amount,Math::addExact);dirty.add(id);return v;}
    public boolean spendCurrency(UUID id,String currency,long amount){if(id==null||amount<0)return false;var w=wallets.computeIfAbsent(currency,k->new ConcurrentHashMap<>());synchronized(w){long v=w.getOrDefault(id,0L);if(v<amount)return false;w.put(id,v-amount);}dirty.add(id);return true;}
    /** Non-zero wallet balances, sorted by currency id. */
    public Map<String,Long> wallets(UUID id){var out=new TreeMap<String,Long>();wallets.forEach((c,w)->{Long v=w.get(id);if(v!=null&&v>0)out.put(c,v);});return out;}
    public Long sellValue(int id,long count){Double unit=sell.get(id);return unit==null?null:(long)Math.floor(unit*count+1e-9);}
    public Double unitBuy(int id){return buy.get(id);}
    public Double unitSell(int id){return sell.get(id);}
    Map<String,Integer> itemIds(){return Collections.unmodifiableMap(nameToId);}
    public long killReward(String kind){return kind==null?0:switch(kind){case "mutant"->rewardMutant;case "zombie"->rewardZombie;case "stalker"->rewardStalker;default->0;};}
    /** Accepts a numeric item id (1..65535) or an unlocalized_name. */
    public Integer resolveItem(String token){
        if(token==null)return null;token=token.trim();if(token.isEmpty())return null;
        if(token.matches("\\d{1,5}")){int id=Integer.parseInt(token);return id>=1&&id<=65535?id:null;}
        return nameToId.get(token);
    }
    /** Russian name if the language files are available, else the config name. */
    public String itemName(int id){for(var entry:nameToId.entrySet())if(entry.getValue()==id)return TITLES.getOrDefault(entry.getKey(),entry.getKey());return String.valueOf(id);}
    private static final Map<String,String> TITLES=new java.util.concurrent.ConcurrentHashMap<>();
    /** assets = folder with stalker/lang and gloomycore/lang. */
    /** archive = <game>/modassets/assets/bundle/configs.xeon. */
    public static void texts(Path archive){Path bundle=archive.toAbsolutePath().getParent(),assets=bundle==null?null:bundle.getParent();
        if(assets!=null&&Files.isDirectory(assets.resolve("customnpcs/music")))System.setProperty("szserver.gameAssets",assets.toString());
        if(assets!=null)for(String part:List.of("gloomycore","stalker")){Path file=assets.resolve(part+"/lang/ru.lang");if(!Files.isRegularFile(file))continue;
            try(var lines=Files.newBufferedReader(file,java.nio.charset.StandardCharsets.UTF_8)){for(String line;(line=lines.readLine())!=null;){int cut=line.indexOf(".name=");
                if(line.startsWith("item.")&&cut>5&&cut+6<line.length())TITLES.put(line.substring(5,cut),line.substring(cut+6).replaceAll("\u00a7.","").trim());}}
            catch(IOException unreadable){System.err.println("item_texts "+file+": "+unreadable.getMessage());}}
    }

    private void loadPrices(Path configs)throws IOException{
        JsonObject definitions=ItemResources.definitions(configs);
        Set<Integer> skins=new HashSet<>();for(var row:definitions.entrySet())if(row.getValue().isJsonObject()&&row.getValue().getAsJsonObject().has("type")&&row.getValue().getAsJsonObject().get("type").getAsString().matches("(armor|weapon|melee|backpack)_(style|motif)"))skins.add(Integer.parseInt(row.getKey()));
        RustOutgoing.skin=skins::contains;
        nameToId.putAll(ItemResources.names(definitions)); // ambiguous names are dropped
        for(var entry:definitions.entrySet()){
            if(!entry.getValue().isJsonObject())continue;JsonObject row=entry.getValue().getAsJsonObject();
            if(!row.has("commands")||!"command_item".equals(row.has("type")?row.get("type").getAsString():""))continue;
            List<String> list=new ArrayList<>();JsonElement c=row.get("commands");
            if(c.isJsonArray()){for(JsonElement x:c.getAsJsonArray())if(x.isJsonPrimitive())list.add(x.getAsString());}else if(c.isJsonPrimitive())list.add(c.getAsString());
            try{if(!list.isEmpty())commandItems.put(Integer.parseInt(entry.getKey()),List.copyOf(list));}catch(NumberFormatException ignored){}
        }
        JsonObject prices=parseJson5(GameResources.readString(configs.resolve("assets/customnpcs/trader/prices.json")));
        if(prices.has("soldToPlayer"))index(prices.getAsJsonObject("soldToPlayer"),buy);
        if(prices.has("boughtFromPlayer"))index(prices.getAsJsonObject("boughtFromPlayer"),sell);
    }
    private void index(JsonObject section,Map<Integer,Double> out){
        if(section==null||!section.has("money"))return;
        for(var entry:section.getAsJsonObject("money").entrySet()){
            Integer id=nameToId.get(entry.getKey());if(id==null)continue;
            try{double price=entry.getValue().getAsDouble();if(price>0&&Double.isFinite(price))out.put(id,price);}catch(RuntimeException ignored){}
        }
    }
    /** Trader files are JSON5: strips comments and trailing commas. */
    static JsonObject parseJson5(String raw){
        String withoutBlocks=raw.replaceAll("(?s)/\\*.*?\\*/","");
        StringBuilder clean=new StringBuilder();
        for(String line:withoutBlocks.split("\n",-1)){int cut=lineComment(line);clean.append(cut<0?line:line.substring(0,cut)).append('\n');}
        return JsonParser.parseString(clean.toString().replaceAll(",(\\s*[\\]}])","$1")).getAsJsonObject();
    }
    private static int lineComment(String line){boolean quoted=false;for(int i=0;i+1<line.length();i++){char ch=line.charAt(i);if(ch=='"'&&(i==0||line.charAt(i-1)!='\\'))quoted=!quoted;else if(!quoted&&ch=='/'&&line.charAt(i+1)=='/')return i;}return -1;}

    public String reload(Path configs){
        buy.clear();sell.clear();nameToId.clear();commandItems.clear();
        try{loadPrices(configs);pricesLoaded=true;priceError="";}catch(Exception error){pricesLoaded=false;priceError=error.getClass().getSimpleName();}
        return "Экономика: товаров на покупку "+buy.size()+", на продажу "+sell.size()+(priceError.isEmpty()?"":" ("+priceError+")");
    }

    // A wallet row is replaced in the same commit as the letter or inventory plan.
    void drainChanges(JsonObject changes) {
        if (configDirty) {
            var config = new JsonObject();
            config.addProperty("startingBalance", startingBalance);
            var kills = new JsonObject();
            kills.addProperty("mutant", rewardMutant);
            kills.addProperty("zombie", rewardZombie);
            kills.addProperty("stalker", rewardStalker);
            config.add("kills", kills);
            changes.add("economy", config);
            configDirty = false;
        }
        for (var id : dirty) {
            var row = new JsonObject();
            row.addProperty("balance", balance(id));
            var other = new JsonObject();
            wallets(id).forEach(other::addProperty);
            row.add("wallets", other);
            changes.add("wallet:" + id, row);
        }
        dirty.clear();
    }

    private static long amount(JsonElement e) {
        if (e == null || !e.isJsonPrimitive() || !e.getAsJsonPrimitive().isNumber())
            throw new IllegalArgumentException("wallet_number_expected");
        long value = e.getAsBigDecimal().longValueExact();
        if (value < 0) throw new IllegalArgumentException("negative_wallet_amount");
        return value;
    }
    private void configure(JsonObject config) {
        if (config.has("startingBalance")) startingBalance = amount(config.get("startingBalance"));
        if (config.has("kills")) {
            var kills = config.getAsJsonObject("kills");
            if (kills.has("mutant")) rewardMutant = amount(kills.get("mutant"));
            if (kills.has("zombie")) rewardZombie = amount(kills.get("zombie"));
            if (kills.has("stalker")) rewardStalker = amount(kills.get("stalker"));
        }
    }

    void restore(Path legacy, Map<String, JsonObject> rows) {
        if (!rows.isEmpty()) {
            configure(Objects.requireNonNull(rows.get("economy"), "missing_economy"));
            rows.forEach((key, row) -> {
                if (!key.startsWith("wallet:")) return;
                UUID id = UUID.fromString(key.substring(7));
                balances.put(id, amount(row.get("balance")));
                row.getAsJsonObject("wallets").entrySet().forEach(e ->
                    wallets.computeIfAbsent(e.getKey(), k -> new ConcurrentHashMap<>()).put(id, amount(e.getValue())));
            });
            return;
        }
        configDirty = true;
        MarketFiles.importLegacy(legacy, root -> {
            if (root.has("config")) configure(root.getAsJsonObject("config"));
            for (var entry : root.getAsJsonObject("balances").entrySet()) {
                var id = UUID.fromString(entry.getKey());
                balances.put(id, amount(entry.getValue()));
                dirty.add(id);
            }
            if (root.has("wallets")) for (var currency : root.getAsJsonObject("wallets").entrySet()) {
                var w = wallets.computeIfAbsent(currency.getKey(), k -> new ConcurrentHashMap<>());
                for (var entry : currency.getValue().getAsJsonObject().entrySet()) {
                    var id = UUID.fromString(entry.getKey());
                    w.put(id, amount(entry.getValue()));
                    dirty.add(id);
                }
            }
        });
    }

    public Map<String,Object> status(){
        return Map.of("accounts",balances.size(),"pricedBuy",buy.size(),"pricedSell",sell.size(),"commandItems",commandItems.size(),"wallets",wallets.keySet().stream().sorted().toList(),
            "startingBalance",startingBalance,"pricesLoaded",pricesLoaded,"priceError",priceError,
            "kills",Map.of("mutant",rewardMutant,"zombie",rewardZombie,"stalker",rewardStalker));
    }
}
