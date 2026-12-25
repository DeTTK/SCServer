package szserver.net;

import com.google.gson.*;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

/**
 * Contracts of the notice boards ({@link NoticeBoards}). Names, titles and pictures are those of the game, objectives and
 * rewards come from {@code <data>/contract-boards.json}. Daily tasks change at 05:00 Moscow time, weekly ones on Wednesday.
 * A refused or finished task leaves its place empty until then; an accepted one survives the change. Rewards come by mail.
 *
 * <p>Kinds: {@code kill} (target = species key, zombie, mutant or stalker), {@code den} (clear dens), {@code fetch} (items,
 * handed in at the board), {@code tasks} (finish daily tasks). {@code area} limits a contract to {@link WorldLoot} locations.
 *
 * <p>{@code <data>/contracts.json}: contracts taken from traders, no longer offered but can still be finished.
 * Progress is in {@code <data>/contracts-state.json}.
 */
final class Contracts implements AutoCloseable {
    /** place = settlement, real = the game's contract id, picture = its card, items = reward besides money,
        drop = chance that the target carries the item. */
    record Posting(String place,String real,String titleKey,boolean weekly,String picture,Map<String,Integer> items,List<String> area,String side,String carrier,double drop){}
    record Def(String id,String name,String title,String kind,String target,int count,long reward,List<String> givers,String text,Posting posting){
        /** All kinds with a counter; fetch contracts are paid in items. */
        boolean kill(){return !kind.equals("fetch");}
        boolean board(){return posting!=null;}
        boolean here(String location){return posting==null||posting.area.isEmpty()||location!=null&&posting.area.contains(location);}
    }
    static final class Active{
        final String id,giver,giverName;int progress;final long accepted;final int slot;
        Active(String id,String giver,String giverName,int progress,long accepted){this(id,giver,giverName,progress,accepted,-1);}
        Active(String id,String giver,String giverName,int progress,long accepted,int slot){this.id=id;this.giver=giver;this.giverName=giverName;this.progress=progress;this.accepted=accepted;this.slot=slot;}
    }
    record Progress(Def def,Active active,boolean completed){}
    /** One place on a board. active = taken, else def = on offer, else empty. until = next change of the place. */
    record Place(UUID id,int number,boolean weekly,Def def,Active active,long until){}

    static final int WEEKLY=100;private static final long HOUR=3_600_000L,DAY=24*HOUR;
    private final Path configFile,boardFile,stateFile;
    private volatile Map<String,Def> defs=Map.of();
    private int maxActive=6,dailyPlaces=6,weeklyPlaces=1;
    private final Map<UUID,Map<String,Long>> closed=new HashMap<>();
    private final Map<UUID,List<Active>> active=new HashMap<>();
    private final Map<UUID,Integer> completedCount=new HashMap<>();
    private boolean dirty;private long lastSave;private String error="";
    private long accepted,completed,abandoned;

    Contracts(Path configFile,Path stateFile){
        this.configFile=configFile;this.stateFile=stateFile;boardFile=configFile.resolveSibling("contract-boards.json");
        try{reload();}catch(RuntimeException e){error=String.valueOf(e.getMessage());}
        loadState();
    }

    // config
    synchronized String reload(){
        try{
            if(!Files.isRegularFile(boardFile)){Files.createDirectories(boardFile.getParent());Files.writeString(boardFile,DEFAULT_BOARDS,StandardCharsets.UTF_8);}
            var out=new LinkedHashMap<String,Def>();
            if(Files.isRegularFile(configFile))for(JsonElement e:read(configFile).getAsJsonArray("contracts"))add(out,def(e.getAsJsonObject(),null));
            JsonObject root=read(boardFile);int places=integer(root,"dailyPlaces",6),weekly=integer(root,"weeklyPlaces",1),limit=integer(root,"maxActive",6);
            if(places<0||places>20||weekly<0||weekly>5||limit<1||limit>20)throw new IllegalArgumentException("contract_board_numbers");
            for(JsonElement e:root.getAsJsonArray("contracts")){var o=e.getAsJsonObject();if(!o.has("boards")||o.getAsJsonArray("boards").isEmpty())throw new IllegalArgumentException("contract_without_board:"+o.get("id"));
                for(JsonElement place:o.getAsJsonArray("boards"))add(out,def(o,place.getAsString()));}
            defs=Collections.unmodifiableMap(out);dailyPlaces=places;weeklyPlaces=weekly;maxActive=limit;error="";
            return "Контрактов на досках: "+out.values().stream().filter(Def::board).count();
        }catch(IOException|RuntimeException e){error=String.valueOf(e.getMessage());throw new IllegalStateException("contracts_config: "+error,e);}
    }
    private static JsonObject read(Path file)throws IOException{return JsonParser.parseString(Files.readString(file,StandardCharsets.UTF_8)).getAsJsonObject();}
    private static void add(Map<String,Def> out,Def d){if(out.put(d.id,d)!=null)throw new IllegalArgumentException("contract_duplicate:"+d.id);}
    private static String string(JsonObject o,String key,String fallback){return o.has(key)?o.get(key).getAsString():fallback;}
    private static List<String> strings(JsonObject o,String key){var out=new ArrayList<String>();if(o.has(key))for(JsonElement e:o.getAsJsonArray(key))out.add(e.getAsString());return List.copyOf(out);}
    private static Def def(JsonObject c,String place){
        String real=c.get("id").getAsString(),id=place==null?real:place+"/"+real,kind=string(c,"kind","kill"),target=c.has("target")?c.get("target").getAsString():"";
        if(!List.of("kill","fetch","den","tasks").contains(kind)||place==null&&!List.of("kill","fetch").contains(kind))throw new IllegalArgumentException("contract_kind_unknown:"+id);
        int count=c.get("count").getAsInt();long reward=c.get("reward").getAsLong();
        if(count<1||count>1000||reward<0)throw new IllegalArgumentException("contract_bad_numbers:"+id);
        if(kind.equals("fetch")?target.isEmpty():!kind.equals("tasks")&&targetName(target,2)==null)throw new IllegalArgumentException("contract_target_unknown:"+id+":"+target);
        Posting posting=null;
        if(place!=null){
            if(NoticeBoards.of(place)==null)throw new IllegalArgumentException("contract_board_unknown:"+id);
            var items=new LinkedHashMap<String,Integer>();if(c.has("items"))for(var e:c.getAsJsonObject("items").entrySet()){int n=e.getValue().getAsInt();if(n<1||n>1000)throw new IllegalArgumentException("contract_bad_numbers:"+id);items.put(e.getKey(),n);}
            String carrier=string(c,"carrier","");double drop=c.has("drop")?c.get("drop").getAsDouble():0;
            if(!(drop>=0&&drop<=1)||!carrier.isEmpty()&&targetName(carrier,2)==null)throw new IllegalArgumentException("contract_carrier:"+id);
            posting=new Posting(place,real,string(c,"titleId",real),c.has("weekly")&&c.get("weekly").getAsBoolean(),string(c,"picture",picture(kind,target)),Collections.unmodifiableMap(items),strings(c,"area"),string(c,"side",""),carrier,drop);
        }
        return new Def(id,string(c,"name",kind.equals("fetch")?"Заказ на предметы":"Заказ на убийство"),string(c,"title",real),kind,target,count,reward,strings(c,"givers"),string(c,"text",""),posting);
    }
    /** Images in stalker:textures/gui/contract. */
    private static String picture(String kind,String target){return "contract_image_"+switch(kind){case "kill"->"week_npc";case "fetch"->"week_2";case "tasks"->"week_1";default->target.equals("zombie")?"zombie":"mob";};}
    private static int integer(JsonObject o,String key,int fallback){return o.has(key)?o.get(key).getAsInt():fallback;}

    Def def(String id){return defs.get(id);}
    /** Stable quest id for the PDA. */
    static int questId(String contractId){return 10_000+Math.floorMod(contractId.hashCode(),1_000_000);}
    synchronized Active activeByQuest(UUID ch,int questId){for(Active a:active.getOrDefault(ch,List.of()))if(questId(a.id)==questId)return a;return null;}
    synchronized int indexOf(UUID ch,String id){var l=active.getOrDefault(ch,List.of());for(int i=0;i<l.size();i++)if(l.get(i).id.equals(id))return i;return -1;}
    /** Admin PDA button "complete": sets the objective to done. */
    synchronized boolean forceComplete(UUID ch,String id){for(Active a:active.getOrDefault(ch,List.of())){Def d=defs.get(a.id);if(a.id.equals(id)&&d!=null&&d.kill()){a.progress=d.count;dirty=true;return true;}}return false;}
    int maxActive(){return maxActive;}

    // queries
    synchronized List<Active> active(UUID ch){return List.copyOf(active.getOrDefault(ch,List.of()));}
    /** Start of a period: daily 05:00 Moscow time (02:00 UTC), weekly on Wednesday. */
    private static long shift(boolean weekly){return 2*HOUR+(weekly?6*DAY:0);} // 1 January 1970 was a Thursday
    private static long period(long now,boolean weekly){return Math.floorDiv(now-shift(weekly),weekly?7*DAY:DAY);}
    static long change(long now,boolean weekly){return (period(now,weekly)+1)*(weekly?7*DAY:DAY)+shift(weekly);}
    /** Board as this character sees it. side = "stalker", "bandit" or "" (all). */
    synchronized List<Place> board(UUID ch,String place,String side,long now){
        var out=new ArrayList<Place>();var mine=active.getOrDefault(ch,List.of());var shut=closed.getOrDefault(ch,Map.of());var used=new HashSet<String>();for(Active a:mine)used.add(a.id);
        for(boolean weekly:new boolean[]{false,true}){
            int size=weekly?weeklyPlaces:dailyPlaces;long period=period(now,weekly),until=change(now,weekly);
            var pool=new ArrayList<Def>();for(Def d:defs.values())if(d.board()&&d.posting.weekly==weekly&&d.posting.place.equals(place)&&(side.isEmpty()||d.posting.side.isEmpty()||d.posting.side.equals(side)))pool.add(d);
            pool.sort(Comparator.comparingLong(d->mix(d.id.hashCode()*31L+period*1_000_003L)));
            for(int i=0;i<size;i++){
                int number=weekly?WEEKLY+i:i;UUID id=ContractPackets.slotId(place,number);Active taken=null;for(Active a:mine)if(a.slot==number&&a.giver.equals("board:"+place)&&defs.containsKey(a.id))taken=a;
                if(taken!=null){out.add(new Place(id,number,weekly,defs.get(taken.id),taken,until));continue;}
                long shutUntil=shut.getOrDefault(place+":"+number,0L);if(shutUntil>now){out.add(new Place(id,number,weekly,null,null,Math.min(shutUntil,until)));continue;}
                // the task of the day; one that is already taken is replaced by a spare
                Def d=i<pool.size()?pool.get(i):null;if(d!=null&&used.contains(d.id)){d=null;for(int j=size;j<pool.size()&&d==null;j++)if(!used.contains(pool.get(j).id))d=pool.get(j);}
                if(d==null)continue;used.add(d.id);out.add(new Place(id,number,weekly,d,null,until));
            }
        }
        return out;
    }
    /** Takes the task of that place. @return null on success, else the reason for the player. */
    synchronized String take(UUID ch,String place,String side,UUID slot,long now){
        for(Place p:board(ch,place,side,now))if(p.id.equals(slot)){
            if(p.active!=null)return "Это задание уже у тебя.";if(p.def==null)return "Это место на доске пустует до обновления.";
            var list=active.computeIfAbsent(ch,k->new ArrayList<>());if(list.size()>=maxActive)return tooMany();
            list.add(new Active(p.def.id,"board:"+place,"Доска объявлений",0,now,p.number));accepted++;dirty=true;return null;}
        return "Задание больше не доступно.";
    }
    String tooMany(){return "Одновременно можно вести не больше "+maxActive+" заданий.";}
    /** Refuses an offer or cancels a taken task. @return the cancelled task or null. */
    synchronized Active refuse(UUID ch,String place,String side,UUID slot,long now){
        for(Place p:board(ch,place,side,now))if(p.id.equals(slot)){if(p.active!=null)return remove(ch,p.active,now);if(p.def!=null){close(ch,place,p.number,now);abandoned++;}return null;}
        return null;
    }
    private void close(UUID ch,String place,int number,long now){var m=closed.computeIfAbsent(ch,k->new HashMap<>());m.values().removeIf(t->t<=now);m.put(place+":"+number,change(now,number>=WEEKLY));dirty=true;}
    private Active remove(UUID ch,Active a,long now){active.get(ch).remove(a);if(a.giver.startsWith("board:"))close(ch,a.giver.substring(6),a.slot,now);abandoned++;dirty=true;return a;}
    /** Finished kill contracts of this giver; fetch contracts are checked by the caller. */
    synchronized List<Active> readyKills(UUID ch,String trader){
        List<Active> out=new ArrayList<>();
        for(Active a:active.getOrDefault(ch,List.of())){Def d=defs.get(a.id);if(d!=null&&d.kill()&&a.giver.equals(trader)&&a.progress>=d.count)out.add(a);}
        return out;
    }
    synchronized List<Active> fetches(UUID ch,String trader){
        List<Active> out=new ArrayList<>();
        for(Active a:active.getOrDefault(ch,List.of())){Def d=defs.get(a.id);if(d!=null&&!d.kill()&&a.giver.equals(trader))out.add(a);}
        return out;
    }

    // changes
    /** Removes and counts a finished contract; the caller pays. Saved at once so that a reward is not paid twice. */
    synchronized boolean finish(UUID ch,String id){
        List<Active> list=active.get(ch);if(list==null)return false;Active done=null;for(Active a:list)if(a.id.equals(id))done=a;if(done==null)return false;
        list.remove(done);if(done.giver.startsWith("board:"))close(ch,done.giver.substring(6),done.slot,System.currentTimeMillis());
        completedCount.merge(ch,1,Integer::sum);completed++;save();return true;
    }
    synchronized Active abandon(UUID ch,int index){
        List<Active> list=active.get(ch);if(list==null||index<0||index>=list.size())return null;return remove(ch,list.get(index),System.currentTimeMillis());
    }
    /** species = mob species or null; kind = mutant, zombie or stalker; location = {@link WorldLoot} name or null. */
    synchronized List<Progress> onKill(UUID ch,String species,String kind,String location){return kind==null?List.of():advance(ch,d->d.kind.equals("kill")&&d.here(location)&&matches(d.target,species,kind));}
    /** A den was cleared near the character. */
    synchronized List<Progress> onDen(UUID ch,String species,String kind,String location){return advance(ch,d->d.kind.equals("den")&&d.here(location)&&matches(d.target,species,kind));}
    /** A daily task has been finished. */
    synchronized List<Progress> onTask(UUID ch){return advance(ch,d->d.kind.equals("tasks"));}
    private static boolean matches(String target,String species,String kind){return target.equals(kind)||species!=null&&target.equals(species);}
    private List<Progress> advance(UUID ch,java.util.function.Predicate<Def> counts){
        List<Progress> out=new ArrayList<>();
        for(Active a:active.getOrDefault(ch,List.of())){Def d=defs.get(a.id);if(d==null||!d.kill()||a.progress>=d.count||!counts.test(d))continue;a.progress++;dirty=true;out.add(new Progress(d,a,a.progress>=d.count));}
        return out;
    }
    /** Items the killed creature carries for fetch contracts. */
    synchronized List<String> carried(UUID ch,String species,String kind,Random random){
        var out=new ArrayList<String>();for(Active a:active.getOrDefault(ch,List.of())){Def d=defs.get(a.id);if(d!=null&&d.kind.equals("fetch")&&d.board()&&!d.posting.carrier.isEmpty()&&matches(d.posting.carrier,species,kind)&&random.nextDouble()<d.posting.drop)out.add(d.target);}
        return out;
    }
    synchronized int completedBy(UUID ch){return completedCount.getOrDefault(ch,0);}

    // texts
    /** Russian target names: form 0 = nominative plural, 2 = genitive plural. */
    static String targetName(String target,int form){
        String[] f=switch(target){
            case "dog"->new String[]{"шавки","шавок","шавок"}; // names used in the game
            case "boar"->new String[]{"кабаны","кабанов","кабанов"};
            case "flesh"->new String[]{"хрюши","хрюш","хрюш"};
            case "tushkan"->new String[]{"крысы","крыс","крыс"};
            case "krovosos"->new String[]{"упыри","упырей","упырей"};
            case "snork"->new String[]{"шныри","шнырей","шнырей"};
            case "zombie"->new String[]{"зомби","зомби","зомби"};
            case "mutant"->new String[]{"мутанты","мутантов","мутантов"};
            case "stalker"->new String[]{"сталкеры","сталкеров","сталкеров"};
            default->null;};
        return f==null?null:f[Math.max(0,Math.min(2,form))];
    }
    static String objective(Def d,int progress,String itemName){
        String n=": "+Math.min(progress,d.count)+"/"+d.count;
        if(d.kind.equals("tasks"))return "Выполнить ежедневные задания"+n;
        if(d.kind.equals("den"))return (d.target.equals("zombie")?"Зачистить лагеря зомби":"Зачистить логова "+targetName(d.target,2))+n;
        if(d.kill())return "Убить "+targetName(d.target,2)+n;
        return "Принести "+(itemName==null?d.target:itemName)+": "+d.count+" шт.";
    }
    /** Stable per character and contract, so progress toasts replace each other. */
    static UUID toastId(UUID ch,String id){return UUID.nameUUIDFromBytes(("contract:"+ch+":"+id).getBytes(StandardCharsets.UTF_8));}

    // persistence
    synchronized void tick(){if(dirty&&System.currentTimeMillis()-lastSave>3000)save();}
    private synchronized void save(){
        JsonObject root=new JsonObject();JsonObject chars=new JsonObject();
        Set<UUID> ids=new TreeSet<>(active.keySet());ids.addAll(completedCount.keySet());ids.addAll(closed.keySet());long now=System.currentTimeMillis();
        for(UUID ch:ids){
            JsonObject c=new JsonObject();JsonArray list=new JsonArray();
            for(Active a:active.getOrDefault(ch,List.of())){JsonObject o=new JsonObject();o.addProperty("id",a.id);o.addProperty("giver",a.giver);o.addProperty("giverName",a.giverName);o.addProperty("progress",a.progress);o.addProperty("accepted",a.accepted);if(a.slot>=0)o.addProperty("slot",a.slot);list.add(o);}
            c.add("active",list);c.addProperty("completed",completedCount.getOrDefault(ch,0));
            JsonObject shut=new JsonObject();closed.getOrDefault(ch,Map.of()).forEach((k,t)->{if(t>now)shut.addProperty(k,t);});if(shut.size()>0)c.add("closed",shut);chars.add(ch.toString(),c);
        }
        root.add("characters",chars);
        try{Path tmp=stateFile.resolveSibling(stateFile.getFileName()+".tmp");Files.createDirectories(stateFile.getParent());
            Files.writeString(tmp,new GsonBuilder().setPrettyPrinting().create().toJson(root),StandardCharsets.UTF_8);
            Files.move(tmp,stateFile,StandardCopyOption.REPLACE_EXISTING,StandardCopyOption.ATOMIC_MOVE);dirty=false;lastSave=System.currentTimeMillis();}
        catch(IOException e){error="save: "+e.getMessage();lastSave=System.currentTimeMillis();}
    }
    private void loadState(){
        if(!Files.isRegularFile(stateFile))return;
        try{JsonObject chars=JsonParser.parseString(Files.readString(stateFile,StandardCharsets.UTF_8)).getAsJsonObject().getAsJsonObject("characters");
            for(var e:chars.entrySet()){UUID ch=UUID.fromString(e.getKey());JsonObject c=e.getValue().getAsJsonObject();List<Active> list=new ArrayList<>();
                for(JsonElement x:c.getAsJsonArray("active")){JsonObject o=x.getAsJsonObject();
                    list.add(new Active(o.get("id").getAsString(),o.get("giver").getAsString(),o.has("giverName")?o.get("giverName").getAsString():"",o.get("progress").getAsInt(),o.get("accepted").getAsLong(),integer(o,"slot",-1)));}
                if(c.has("closed")){var shut=new HashMap<String,Long>();for(var x:c.getAsJsonObject("closed").entrySet())shut.put(x.getKey(),x.getValue().getAsLong());closed.put(ch,shut);}
                if(!list.isEmpty())active.put(ch,list);if(c.has("completed"))completedCount.put(ch,c.get("completed").getAsInt());}
        }catch(IOException|RuntimeException e){error="state: "+e.getMessage();}
    }
    @Override public void close(){synchronized(this){if(dirty)save();}}
    synchronized Map<String,Object> status(){
        int open=0;for(List<Active> l:active.values())open+=l.size();
        var m=new LinkedHashMap<String,Object>();m.put("defined",defs.size());m.put("onBoards",defs.values().stream().filter(Def::board).count());m.put("active",open);m.put("accepted",accepted);
        m.put("completed",completed);m.put("abandoned",abandoned);m.put("maxActive",maxActive);m.put("error",error);return m;
    }
    private static long mix(long z){z+=0x9E3779B97F4A7C15L;z=(z^(z>>>30))*0xBF58476D1CE4E5B9L;z=(z^(z>>>27))*0x94D049BB133111EBL;return z^(z>>>31);}

    /** Default board tasks. ids, names, titles and pictures are from stalker/lang quest_contract.*. */
    static final String DEFAULT_BOARDS="""
{
  "_comment": "Tasks of the notice boards. boards = settlement ids (garage rostok bar_sever merc duty freedom covenant). kind: kill, den (clear dens), fetch (hand in at the board), tasks (finish daily tasks). items = reward besides roubles. area = locations, side = stalker/bandit. carrier + drop = creature that carries the item for this task. Reload with /contracts reload.",
  "maxActive": 6,
  "dailyPlaces": 6,
  "weeklyPlaces": 1,
  "contracts": [
    {"id":"quest_murder_kordon_1", "boards":["garage"], "kind":"kill", "target":"dog", "count":10, "reward":1350, "items":{"31006":8}, "title":"Шавки", "text":"Шавки подходят к самой базе. Проредите стаю."},
    {"id":"quest_murder_kordon_2", "boards":["garage"], "kind":"kill", "target":"tushkan", "count":12, "reward":1350, "items":{"31006":8}, "title":"Крысы", "text":"Крысы портят припасы. Чем меньше их останется, тем лучше."},
    {"id":"quest_murder_kordon_3", "boards":["garage"], "kind":"kill", "target":"boar", "count":10, "reward":1500, "items":{"31006":9}, "title":"Кабаны", "text":"Кабаны перекрыли тропу, люди не могут пройти."},
    {"id":"quest_murder_kordon_4", "boards":["garage"], "kind":"kill", "target":"flesh", "count":10, "reward":1500, "items":{"31006":9}, "title":"Хрюшки-свинюшки", "text":"Хрюш развелось слишком много. Нужно заняться ими."},
    {"id":"quest_unical_items_kordon_2", "boards":["garage"], "kind":"fetch", "target":"31006", "count":15, "reward":1500, "items":{"31010":9}, "title":"Корешки", "name":"Заказ на редкие предметы", "text":"Нужен корень-вонючка. Его носят на себе мутанты Кордона."},
    {"id":"quest_event_stalker_bar_1", "boards":["garage"], "kind":"den", "target":"dog", "count":1, "reward":1800, "items":{"31011":8}, "title":"Шавки в Лесу", "name":"Заказ на зачистку логова", "area":["Лес"], "text":"Логово шавок в Лесу не даёт покоя поисковым группам."},
    {"id":"quest_event_bandit_bar_2", "boards":["garage"], "kind":"den", "target":"boar", "count":1, "reward":1800, "items":{"31011":8}, "title":"Кабаны в Яме", "name":"Заказ на зачистку логова", "area":["Яма"], "text":"Лежанка кабанов в Яме стоит прямо на маршруте."},
    {"id":"quest_murder_bar_1", "boards":["rostok"], "kind":"kill", "target":"dog", "count":15, "reward":3000, "items":{"31041":9}, "title":"Шавки", "text":"Стаи шавок окружили подходы к Бару."},
    {"id":"quest_murder_bar_2", "boards":["rostok"], "kind":"kill", "target":"boar", "count":12, "reward":3000, "items":{"31041":9}, "title":"Кабаны-хищники", "text":"Эти кабаны сами нападают на людей."},
    {"id":"quest_murder_bar_3", "boards":["rostok"], "kind":"kill", "target":"flesh", "count":15, "reward":3000, "items":{"31041":9}, "title":"Стая хрюш", "text":"Большая стая хрюш бродит у дороги."},
    {"id":"quest_murder_bar_4", "boards":["rostok"], "kind":"kill", "target":"tushkan", "count":18, "reward":3000, "items":{"31041":9}, "title":"Крыски", "text":"Крысы расплодились. Охотники получат свою награду."},
    {"id":"quest_murder_bar_5", "boards":["rostok"], "kind":"kill", "target":"krovosos", "count":6, "reward":4500, "items":{"31051":9}, "title":"Упыри", "text":"Упыри нападают из засады. Работа для опытного сталкера."},
    {"id":"quest_murder_bar_6", "boards":["rostok"], "kind":"kill", "target":"zombie", "count":15, "reward":3500, "items":{"31050":9}, "title":"Зомбированные", "text":"Зомбированных стало больше после выброса. Упокойте их."},
    {"id":"quest_unical_items_bar_4", "boards":["rostok"], "kind":"fetch", "target":"misc.dead_eye", "count":5, "reward":3500, "items":{"31050":9}, "title":"Глаза зомби", "name":"Заказ на редкие предметы", "carrier":"zombie", "drop":0.35, "text":"Учёным нужны глаза зомби. Лишних вопросов лучше не задавать."},
    {"id":"quest_event_stalker_bar_1", "boards":["rostok"], "kind":"den", "target":"dog", "count":1, "reward":4000, "items":{"31041":9}, "title":"Шавки в Лесу", "name":"Заказ на зачистку логова", "area":["Лес"], "side":"stalker", "text":"Найдите и полностью зачистите логово шавок на указанной локации."},
    {"id":"quest_event_stalker_bar_2", "boards":["rostok"], "kind":"den", "target":"boar", "count":1, "reward":4000, "items":{"31041":9}, "title":"Кабаны в Лесу", "name":"Заказ на зачистку логова", "area":["Лес"], "side":"stalker", "text":"Найдите и полностью зачистите лежанку кабанов на указанной локации."},
    {"id":"quest_event_stalker_bar_4", "boards":["rostok"], "kind":"den", "target":"flesh", "count":1, "reward":4000, "items":{"31041":9}, "title":"Хрюши в Лесу", "name":"Заказ на зачистку логова", "area":["Лес"], "side":"stalker", "text":"Найдите и полностью зачистите лежанку хрюш на указанной локации."},
    {"id":"quest_event_stalker_bar_5", "boards":["rostok"], "kind":"den", "target":"krovosos", "count":1, "reward":4000, "items":{"31041":9}, "title":"Упыри в Лесу", "name":"Заказ на зачистку логова", "area":["Лес"], "side":"stalker", "text":"Найдите и полностью зачистите гнездо упырей на указанной локации."},
    {"id":"quest_event_stalker_bar_7", "boards":["rostok"], "kind":"den", "target":"zombie", "count":1, "reward":4000, "items":{"31041":9}, "title":"Зомби в Лесу", "name":"Заказ на зачистку лагеря", "area":["Лес"], "side":"stalker", "text":"Найдите и полностью зачистите лагерь зомби на указанной локации."},
    {"id":"quest_event_stalker_bar_10", "boards":["rostok"], "kind":"den", "target":"tushkan", "count":1, "reward":4000, "items":{"31051":9}, "title":"Крысы в Могильнике", "name":"Заказ на зачистку логова", "area":["Северные болота"], "side":"stalker", "text":"Найдите и полностью зачистите крысиную нору на указанной локации."},
    {"id":"quest_event_stalker_bar_12", "boards":["rostok"], "kind":"den", "target":"krovosos", "count":1, "reward":4000, "items":{"31051":9}, "title":"Упыри в Могильнике", "name":"Заказ на зачистку логова", "area":["Северные болота"], "side":"stalker", "text":"Найдите и полностью зачистите гнездо упырей на указанной локации."},
    {"id":"quest_event_stalker_bar_15", "boards":["rostok"], "kind":"den", "target":"dog", "count":1, "reward":4000, "items":{"31081":9}, "title":"Шавки в Полесском", "name":"Заказ на зачистку логова", "area":["Армейские склады"], "side":"stalker", "text":"Найдите и полностью зачистите логово шавок на указанной локации."},
    {"id":"quest_event_stalker_bar_16", "boards":["rostok"], "kind":"den", "target":"boar", "count":1, "reward":4000, "items":{"31081":9}, "title":"Кабаны в Полесском", "name":"Заказ на зачистку логова", "area":["Армейские склады"], "side":"stalker", "text":"Найдите и полностью зачистите лежанку кабанов на указанной локации."},
    {"id":"quest_event_stalker_bar_17", "boards":["rostok"], "kind":"den", "target":"tushkan", "count":1, "reward":4000, "items":{"31081":9}, "title":"Крысы в Полесском", "name":"Заказ на зачистку логова", "area":["Армейские склады"], "side":"stalker", "text":"Найдите и полностью зачистите крысиную нору на указанной локации."},
    {"id":"quest_event_bandit_bar_1", "boards":["rostok"], "kind":"den", "target":"dog", "count":1, "reward":4000, "items":{"31041":9}, "title":"Шавки в Яме", "name":"Заказ на зачистку логова", "area":["Яма"], "side":"bandit", "text":"Найдите и полностью зачистите логово шавок на указанной локации."},
    {"id":"quest_event_bandit_bar_2", "boards":["rostok"], "kind":"den", "target":"boar", "count":1, "reward":4000, "items":{"31041":9}, "title":"Кабаны в Яме", "name":"Заказ на зачистку логова", "area":["Яма"], "side":"bandit", "text":"Найдите и полностью зачистите лежанку кабанов на указанной локации."},
    {"id":"quest_event_bandit_bar_3", "boards":["rostok"], "kind":"den", "target":"tushkan", "count":1, "reward":4000, "items":{"31041":9}, "title":"Крысы в Яме", "name":"Заказ на зачистку логова", "area":["Яма"], "side":"bandit", "text":"Найдите и полностью зачистите крысиную нору на указанной локации."},
    {"id":"quest_event_bandit_bar_4", "boards":["rostok"], "kind":"den", "target":"flesh", "count":1, "reward":4000, "items":{"31041":9}, "title":"Хрюши в Яме", "name":"Заказ на зачистку логова", "area":["Яма"], "side":"bandit", "text":"Найдите и полностью зачистите лежанку хрюш на указанной локации."},
    {"id":"quest_event_bandit_bar_5", "boards":["rostok"], "kind":"den", "target":"krovosos", "count":1, "reward":4000, "items":{"31041":9}, "title":"Упыри в Яме", "name":"Заказ на зачистку логова", "area":["Яма"], "side":"bandit", "text":"Найдите и полностью зачистите гнездо упырей на указанной локации."},
    {"id":"quest_event_bandit_bar_7", "boards":["rostok"], "kind":"den", "target":"zombie", "count":1, "reward":4000, "items":{"31041":9}, "title":"Зомби в Яме", "name":"Заказ на зачистку лагеря", "area":["Яма"], "side":"bandit", "text":"Найдите и полностью зачистите лагерь зомби на указанной локации."},
    {"id":"quest_event_bandit_bar_10", "boards":["rostok"], "kind":"den", "target":"dog", "count":1, "reward":4000, "items":{"31061":9}, "title":"Шавки в Мертвом городе", "name":"Заказ на зачистку логова", "area":["МГ"], "side":"bandit", "text":"Найдите и полностью зачистите логово шавок на указанной локации."},
    {"id":"quest_event_bandit_bar_12", "boards":["rostok"], "kind":"den", "target":"krovosos", "count":1, "reward":4000, "items":{"31061":9}, "title":"Упыри в Мертвом городе", "name":"Заказ на зачистку логова", "area":["МГ"], "side":"bandit", "text":"Найдите и полностью зачистите гнездо упырей на указанной локации."},
    {"id":"quest_event_bandit_bar_14", "boards":["rostok"], "kind":"den", "target":"zombie", "count":1, "reward":4000, "items":{"31061":9}, "title":"Зомби в Мертвом городе", "name":"Заказ на зачистку лагеря", "area":["МГ"], "side":"bandit", "text":"Найдите и полностью зачистите лагерь зомби на указанной локации."},
    {"id":"quest_event_bandit_bar_16", "boards":["rostok"], "kind":"den", "target":"dog", "count":1, "reward":4000, "items":{"31071":9}, "title":"Шавки на Пути Дураков", "name":"Заказ на зачистку логова", "area":["ПД"], "side":"bandit", "text":"Найдите и полностью зачистите логово шавок на указанной локации."},
    {"id":"quest_event_bandit_bar_17", "boards":["rostok"], "kind":"den", "target":"boar", "count":1, "reward":4000, "items":{"31071":9}, "title":"Кабаны на Пути Дураков", "name":"Заказ на зачистку логова", "area":["ПД"], "side":"bandit", "text":"Найдите и полностью зачистите лежанку кабанов на указанной локации."},
    {"id":"quest_event_bandit_bar_18", "boards":["rostok"], "kind":"den", "target":"flesh", "count":1, "reward":4000, "items":{"31071":9}, "title":"Хрюши на Пути Дураков", "name":"Заказ на зачистку логова", "area":["ПД"], "side":"bandit", "text":"Найдите и полностью зачистите лежанку хрюш на указанной локации."},
    {"id":"quest_event_bandit_bar_19", "boards":["rostok"], "kind":"den", "target":"krovosos", "count":1, "reward":4000, "items":{"31071":9}, "title":"Упыри на Пути Дураков", "name":"Заказ на зачистку логова", "area":["ПД"], "side":"bandit", "text":"Найдите и полностью зачистите гнездо упырей на указанной локации."},
    {"id":"quest_event_bandit_bar_21", "boards":["rostok"], "kind":"den", "target":"zombie", "count":1, "reward":4000, "items":{"31071":9}, "title":"Зомби на Пути Дураков", "name":"Заказ на зачистку лагеря", "area":["ПД"], "side":"bandit", "text":"Найдите и полностью зачистите лагерь зомби на указанной локации."},
    {"id":"quest_weekly_bar_1", "boards":["rostok"], "kind":"tasks", "count":10, "reward":20000, "items":{"31053":3, "31045":3}, "title":"Рабочая неделя у Бондаренко", "name":"Общий заказ", "weekly":true, "picture":"contract_image_bondarenko", "text":"Бондаренко платит тем, кто работает всю неделю: выполняйте ежедневные задания с любых досок."},
    {"id":"quest_murder_sever_1", "boards":["bar_sever"], "kind":"kill", "target":"zombie", "count":20, "reward":7000, "items":{"31090":9}, "title":"Живые мертвецы", "area":["Рудники", "Серпантин", "Институт", "Опасные рудники", "Кузня", "Приток", "Барьер", "Опасный приток", "РЛС", "Рыжий лес", "Янов", "Ущелье", "Затон"], "text":"Заказ на северные локации. Берите больше патронов."},
    {"id":"quest_murder_sever_2", "boards":["bar_sever"], "kind":"kill", "target":"dog", "count":20, "reward":7000, "items":{"31121":9}, "title":"Любечские дворняги", "area":["Лиманск"], "text":"Заказ на северные локации. Берите больше патронов."},
    {"id":"quest_murder_sever_3", "boards":["bar_sever"], "kind":"kill", "target":"boar", "count":15, "reward":7000, "items":{"31091":9}, "title":"Северные кабаны", "area":["Рудники", "Серпантин", "Институт", "Опасные рудники", "Кузня", "Приток", "Барьер", "Опасный приток", "РЛС", "Рыжий лес", "Янов", "Ущелье", "Затон"], "text":"Заказ на северные локации. Берите больше патронов."},
    {"id":"quest_murder_sever_4", "boards":["bar_sever"], "kind":"kill", "target":"boar", "count":15, "reward":7000, "items":{"31121":9}, "title":"Любечские вепри", "area":["Лиманск"], "text":"Заказ на северные локации. Берите больше патронов."},
    {"id":"quest_murder_sever_5", "boards":["bar_sever"], "kind":"kill", "target":"flesh", "count":15, "reward":7000, "items":{"31091":9}, "title":"Дикие свиньи", "area":["Рудники", "Серпантин", "Институт", "Опасные рудники", "Кузня", "Приток", "Барьер", "Опасный приток", "РЛС", "Рыжий лес", "Янов", "Ущелье", "Затон"], "text":"Заказ на северные локации. Берите больше патронов."},
    {"id":"quest_murder_sever_6", "boards":["bar_sever"], "kind":"kill", "target":"zombie", "count":25, "reward":7000, "items":{"31120":9}, "title":"Ходячие мертвецы", "area":["Лиманск"], "text":"Заказ на северные локации. Берите больше патронов."},
    {"id":"quest_murder_sever_13", "boards":["bar_sever"], "kind":"kill", "target":"krovosos", "count":10, "reward":7000, "items":{"31091":9}, "title":"Упыри Севера", "area":["Рудники", "Серпантин", "Институт", "Опасные рудники", "Кузня", "Приток", "Барьер", "Опасный приток", "РЛС", "Рыжий лес", "Янов", "Ущелье", "Затон"], "text":"Заказ на северные локации. Берите больше патронов."},
    {"id":"quest_murder_sever_14", "boards":["bar_sever"], "kind":"kill", "target":"krovosos", "count":10, "reward":7000, "items":{"31121":9}, "title":"Любечские упыри", "area":["Лиманск"], "text":"Заказ на северные локации. Берите больше патронов."},
    {"id":"quest_event_sever_1", "boards":["bar_sever"], "kind":"den", "target":"dog", "count":2, "reward":8000, "items":{"31091":10}, "title":"Шавки на Севере", "name":"Заказ на зачистку лагеря", "area":["Рудники", "Серпантин", "Институт", "Опасные рудники", "Кузня", "Приток", "Барьер", "Опасный приток", "РЛС", "Рыжий лес", "Янов", "Ущелье", "Затон"], "text":"Найдите и полностью зачистите логово шавок на указанной локации."},
    {"id":"quest_event_sever_2", "boards":["bar_sever"], "kind":"den", "target":"boar", "count":2, "reward":8000, "items":{"31091":10}, "title":"Кабаны на Севере", "name":"Заказ на зачистку лагеря", "area":["Рудники", "Серпантин", "Институт", "Опасные рудники", "Кузня", "Приток", "Барьер", "Опасный приток", "РЛС", "Рыжий лес", "Янов", "Ущелье", "Затон"], "text":"Найдите и полностью зачистите лежанку кабанов на указанной локации."},
    {"id":"quest_event_sever_3", "boards":["bar_sever"], "kind":"den", "target":"tushkan", "count":2, "reward":8000, "items":{"31091":10}, "title":"Крысы на Севере", "name":"Заказ на зачистку лагеря", "area":["Рудники", "Серпантин", "Институт", "Опасные рудники", "Кузня", "Приток", "Барьер", "Опасный приток", "РЛС", "Рыжий лес", "Янов", "Ущелье", "Затон"], "text":"Найдите и полностью зачистите крысиную нору на указанной локации."},
    {"id":"quest_event_sever_4", "boards":["bar_sever"], "kind":"den", "target":"flesh", "count":2, "reward":8000, "items":{"31091":10}, "title":"Хрюши на Севере", "name":"Заказ на зачистку лагеря", "area":["Рудники", "Серпантин", "Институт", "Опасные рудники", "Кузня", "Приток", "Барьер", "Опасный приток", "РЛС", "Рыжий лес", "Янов", "Ущелье", "Затон"], "text":"Найдите и полностью зачистите лежанку хрюш на указанной локации."},
    {"id":"quest_event_sever_5", "boards":["bar_sever"], "kind":"den", "target":"krovosos", "count":2, "reward":8000, "items":{"31091":10}, "title":"Упыри на Севере", "name":"Заказ на зачистку лагеря", "area":["Рудники", "Серпантин", "Институт", "Опасные рудники", "Кузня", "Приток", "Барьер", "Опасный приток", "РЛС", "Рыжий лес", "Янов", "Ущелье", "Затон"], "text":"Найдите и полностью зачистите гнездо упырей на указанной локации."},
    {"id":"quest_event_sever_6", "boards":["bar_sever"], "kind":"den", "target":"snork", "count":2, "reward":8000, "items":{"31091":10}, "title":"Шныри на Севере", "name":"Заказ на зачистку лагеря", "area":["Рудники", "Серпантин", "Институт", "Опасные рудники", "Кузня", "Приток", "Барьер", "Опасный приток", "РЛС", "Рыжий лес", "Янов", "Ущелье", "Затон"], "text":"Найдите и полностью зачистите логово шнырей на указанной локации."},
    {"id":"quest_event_sever_7", "boards":["bar_sever"], "kind":"den", "target":"zombie", "count":2, "reward":8000, "items":{"31091":10}, "title":"Зомби на Севере", "name":"Заказ на зачистку лагеря", "area":["Рудники", "Серпантин", "Институт", "Опасные рудники", "Кузня", "Приток", "Барьер", "Опасный приток", "РЛС", "Рыжий лес", "Янов", "Ущелье", "Затон"], "text":"Найдите и полностью зачистите лагерь зомби на указанной локации."},
    {"id":"quest_event_limansk_1", "boards":["bar_sever"], "kind":"den", "target":"dog", "count":2, "reward":9000, "items":{"31121":10}, "title":"Шавки в Любече", "name":"Заказ на зачистку лагеря", "area":["Лиманск"], "text":"Найдите и полностью зачистите логово шавок на указанной локации."},
    {"id":"quest_event_limansk_2", "boards":["bar_sever"], "kind":"den", "target":"boar", "count":2, "reward":9000, "items":{"31121":10}, "title":"Кабаны в Любече", "name":"Заказ на зачистку лагеря", "area":["Лиманск"], "text":"Найдите и полностью зачистите лежанку кабанов на указанной локации."},
    {"id":"quest_event_limansk_5", "boards":["bar_sever"], "kind":"den", "target":"krovosos", "count":2, "reward":9000, "items":{"31121":10}, "title":"Упыри в Любече", "name":"Заказ на зачистку лагеря", "area":["Лиманск"], "text":"Найдите и полностью зачистите гнездо упырей на указанной локации."},
    {"id":"quest_event_limansk_7", "boards":["bar_sever"], "kind":"den", "target":"zombie", "count":2, "reward":9000, "items":{"31121":10}, "title":"Зомби в Любече", "name":"Заказ на зачистку лагеря", "area":["Лиманск"], "text":"Найдите и полностью зачистите лагерь зомби на указанной локации."},
    {"id":"quest_unical_items_sever_1", "boards":["bar_sever"], "kind":"fetch", "target":"misc.flesh_eye_t3", "count":4, "reward":7000, "items":{"31091":9}, "title":"Свиные яблоки", "name":"Заказ на редкие предметы", "carrier":"flesh", "drop":0.35, "text":"Нужны глаза сильных северных хрюш, местные зовут их свиными яблоками."},
    {"id":"quest_weekly_sever_1", "boards":["bar_sever"], "kind":"tasks", "count":12, "reward":40000, "items":{"31098":3, "31099":3}, "title":"Задача Партнера", "name":"Общий заказ", "weekly":true, "text":"Партнёр ценит постоянство: выполняйте ежедневные задания с любых досок."},
    {"id":"wnorth_krovosos_rls", "boards":["merc", "duty", "freedom", "covenant"], "kind":"kill", "target":"krovosos", "count":8, "reward":6000, "items":{"31091":9}, "title":"Охота на упырей", "titleId":"wnorth_krovosos", "name":"Убийство упырей", "area":["РЛС", "Рыжий лес"], "picture":"contract_image_wnorth_krovosos", "text":"Охота на локации РЛС и Рыжий лес."},
    {"id":"wnorth_krovosos_zaton", "boards":["merc", "duty", "freedom", "covenant"], "kind":"kill", "target":"krovosos", "count":8, "reward":6000, "items":{"31091":9}, "title":"Охота на упырей", "titleId":"wnorth_krovosos", "name":"Ликвидация упырей", "area":["Затон", "Ущелье"], "picture":"contract_image_wnorth_krovosos", "text":"Охота на локации Затон."},
    {"id":"wnorth_krovosos_yanov", "boards":["merc", "duty", "freedom", "covenant"], "kind":"kill", "target":"krovosos", "count":8, "reward":6000, "items":{"31091":9}, "title":"Охота на упырей", "titleId":"wnorth_krovosos", "name":"Устранение упырей", "area":["Янов"], "picture":"contract_image_wnorth_krovosos", "text":"Охота на локации Янов."},
    {"id":"wnorth_snork_zaton", "boards":["merc", "duty", "freedom", "covenant"], "kind":"kill", "target":"snork", "count":8, "reward":6000, "items":{"31091":9}, "title":"Охота на шнырей", "titleId":"wnorth_snork", "name":"Уничтожение шнырей", "area":["Затон", "Ущелье"], "picture":"contract_image_wnorth_snork", "text":"Охота на локации Затон."},
    {"id":"wnorth_snork_yanov", "boards":["merc", "duty", "freedom", "covenant"], "kind":"kill", "target":"snork", "count":8, "reward":6000, "items":{"31091":9}, "title":"Охота на шнырей", "titleId":"wnorth_snork", "name":"Убийство шнырей", "area":["Янов"], "picture":"contract_image_wnorth_snork", "text":"Охота на локации Янов."},
    {"id":"wnorth_boar_rls", "boards":["merc", "duty", "freedom", "covenant"], "kind":"kill", "target":"boar", "count":12, "reward":6000, "items":{"31091":9}, "title":"Охота на кабанов", "titleId":"wnorth_boar", "name":"Депопуляция кабанов", "area":["РЛС", "Рыжий лес"], "picture":"contract_image_wnorth_boar", "text":"Охота на локации РЛС и Рыжий лес."},
    {"id":"wnorth_boar_zaton", "boards":["merc", "duty", "freedom", "covenant"], "kind":"kill", "target":"boar", "count":12, "reward":6000, "items":{"31091":9}, "title":"Охота на кабанов", "titleId":"wnorth_boar", "name":"Истребление кабанов", "area":["Затон", "Ущелье"], "picture":"contract_image_wnorth_boar", "text":"Охота на локации Затон."},
    {"id":"wnorth_boar_yanov", "boards":["merc", "duty", "freedom", "covenant"], "kind":"kill", "target":"boar", "count":12, "reward":6000, "items":{"31091":9}, "title":"Охота на кабанов", "titleId":"wnorth_boar", "name":"Убийство кабанов", "area":["Янов"], "picture":"contract_image_wnorth_boar", "text":"Охота на локации Янов."},
    {"id":"wnorth_flesh_zaton", "boards":["merc", "duty", "freedom", "covenant"], "kind":"kill", "target":"flesh", "count":12, "reward":6000, "items":{"31091":9}, "title":"Охота на хрюш", "titleId":"wnorth_flesh", "name":"Депопуляция хрюш", "area":["Затон", "Ущелье"], "picture":"contract_image_wnorth_flesh", "text":"Охота на локации Затон."},
    {"id":"wnorth_flesh_yanov", "boards":["merc", "duty", "freedom", "covenant"], "kind":"kill", "target":"flesh", "count":12, "reward":6000, "items":{"31091":9}, "title":"Охота на хрюш", "titleId":"wnorth_flesh", "name":"Убийство хрюш", "area":["Янов"], "picture":"contract_image_wnorth_flesh", "text":"Охота на локации Янов."},
    {"id":"wnorth_tushkan_rls", "boards":["merc", "duty", "freedom", "covenant"], "kind":"kill", "target":"tushkan", "count":15, "reward":6000, "items":{"31091":9}, "title":"Охота на крыс", "titleId":"wnorth_tushkan", "name":"Истребление крыс", "area":["РЛС", "Рыжий лес"], "picture":"contract_image_wnorth_tushkan", "text":"Охота на локации РЛС и Рыжий лес."},
    {"id":"wnorth_tushkan_yanov", "boards":["merc", "duty", "freedom", "covenant"], "kind":"kill", "target":"tushkan", "count":15, "reward":6000, "items":{"31091":9}, "title":"Охота на крыс", "titleId":"wnorth_tushkan", "name":"Уничтожение крыс", "area":["Янов"], "picture":"contract_image_wnorth_tushkan", "text":"Охота на локации Янов."},
    {"id":"wnorth_zombie_zaton", "boards":["merc", "duty", "freedom", "covenant"], "kind":"kill", "target":"zombie", "count":15, "reward":6000, "items":{"31090":9}, "title":"Нейтрализация зомбированных", "titleId":"wnorth_zombie", "name":"Убийство зомбированных", "area":["Затон", "Ущелье"], "picture":"contract_image_wnorth_shopot_zombie", "text":"Охота на локации Затон."},
    {"id":"quest_weekly_sever_new_1", "boards":["merc", "duty", "freedom", "covenant"], "kind":"tasks", "count":12, "reward":40000, "items":{"31098":3, "31099":3}, "title":"Младший егерь", "titleId":"wnorth_quest_weekly_eger", "name":"Общий заказ", "weekly":true, "picture":"contract_image_wnorth_eger", "text":"Выполняйте ежедневные задания с любых досок."}
  ]
}
""";
}
