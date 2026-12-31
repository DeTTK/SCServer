package szserver.net;

import com.google.gson.*;
import java.io.DataInputStream;
import java.nio.ByteBuffer;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.function.Consumer;
import szserver.net.NewYearPackets.Mode;

public final class NewYearTreeTests {
    private static final int BIG=101,TINSEL=102,GARLAND=103,SMALL=104,OTHER=105,CASE=200,CARROT=201,PACK=202,GIFT=203,GREY=204,RED=205,GOLD=206,CAVIAR=207,DROP=210;
    private static final String RULES="""
        {"snowman":{"feedCurrency":"snowflake_27","snowmanScoreForRewardMapToken":10,"carrotProgression":[{"minProgress":0},{"minProgress":10,"reward":{"id":"carrot_1","stackSize":1,"tag":{"item_end_time":{"type":"long","value":5}}}},{"minProgress":500,"reward":{"id":"carrot_1","stackSize":2}}]},
         "calendar":{"start_date":"2026-12-09T00:00:00","end_date":"2027-01-13T09:00:00","reset_time":"05:00:00","week_rewards":{"week_1":{"final_reward_id":"pack_1","final_reward_amount":1}},"skipped_claim_cost":{"money":100,"winter_27":5},
          "bonus_drop":[{"drop_id":"drop1","stack_data":{"id":210,"stackSize":25000}},{"drop_id":"drop2","stack_data":{"id":210,"stackSize":25000}},{"drop_id":"drop3","stack_data":{"id":210,"stackSize":25000}},{"drop_id":"lost","stack_data":{"id":"no_such_item","stackSize":1}}]},
         "rewardMap":{"rollCurrency":"ny27-reward-token","width":3,"height":2,
          "normal":{"rollCost":1,"tiles":[{"amount":"fill","shufflebagId":"grey"},{"amount":[1,3],"shufflebagId":"red"},{"amount":2,"shufflebagId":"gold","isMapRefreshOnClear":true}]},
          "turbo":{"rollCost":10,"tiles":[{"amount":"fill","shufflebagId":"grey"},{"amount":[1,3],"shufflebagId":"red"},{"amount":2,"shufflebagId":"gold","isMapRefreshOnClear":true}]}},
         "tree_case":{"id":"case_1","tag":{"personal_on_get":{"type":"byte","value":1}}},
         "levels":[{"min_points":0,"case_amount":2,"calendar_case_amount":1},{"min_points":150,"case_amount":5,"calendar_case_amount":2,"unlocks":["snowman"]},{"min_points":1000,"calendar_case_amount":3,"unlocks":["rudolf"]}],
         "toy_sets":{"A":{"upgrade":{},"completion_loot":[[{"stack":{"id":203,"stackSize":3,"tag":{"item_end_time":{"type":"long","value":5},"personal_on_get":{"type":"byte","value":1}}},"weight":1}]]},"B":{"upgrade":{}}},
         "leagues":[{},{},{}],"tree_positions":[{"settlement_id":"csky","tree_position":[7321,64,-2499]},{"settlement_id":"rostok","tree_position":[-1592,65,-5011]}]}
        """;
    private static final String CURRENCIES="""
        [ // in this order
         {"type":"currency_type","currency_id":"parts"},{"type":"currency_type","currency_id":"sleeves"},{"type":"currency_type","currency_id":"winter_27"},{"type":"currency_type","currency_id":"ny27-reward-token"},{"type":"currency_type","currency_id":"snowflake_27"}]
        """;
    private static JsonObject items(){
        return JsonParser.parseString("""
            {"101":{"type":"newyear/main_toy","toy_set":"A","toy_score":100},"102":{"type":"newyear/tinsel","toy_set":"A","toy_score_for_set_count_1":10,"toy_score_for_set_count_4":50},
             "103":{"type":"newyear/garland","toy_set":"A","toy_score_mul_for_set_count_1":1.5},"104":{"type":"newyear/generic_toy","toy_set":"A","toy_score":50},"105":{"type":"newyear/generic_toy","toy_set":"B","toy_score":10},
             "200":{"unlocalized_name":"case_1"},"201":{"unlocalized_name":"carrot_1"},"202":{"unlocalized_name":"pack_1"},"203":{},"204":{},"205":{},"206":{},"207":{"type":"newyear/tree_score_token","amount":1},"210":{}}
            """).getAsJsonObject();
    }

    /** One player with a backpack, a purse and a list of what arrived. */
    private static final class Player implements NewYearTree.Host {
        final UUID id=UUID.randomUUID();boolean rust;final Map<Integer,Integer> backpack=new TreeMap<>();final Map<String,Long> purse=new TreeMap<>();final Map<Integer,Integer> storage=new TreeMap<>(),got=new TreeMap<>();
        final List<LootTables.Drop> drops=new ArrayList<>();final List<byte[]> frames=new ArrayList<>();final Map<Integer,byte[]> attributes=new TreeMap<>();
        String refuse;boolean hold,changed;final List<Runnable> held=new ArrayList<>();int draws;long now=at(2026,12,30,12);final Random random=new Random(5);Runnable beforeGive=()->{};
        public boolean rust(Object v){return rust;}public UUID character(Object v){return id;}public String name(Object v){return "Player";}public double[] position(Object v){return new double[]{7000,65,-2400};}
        public void send(Object v,byte[] f){frames.add(f);}public void attributes(Object v,Map<Integer,byte[]> values){attributes.putAll(values);}public Map<Integer,Integer> backpack(Object v){return new TreeMap<>(backpack);}
        public void take(Object v,Map<Integer,Integer> items,Runnable done,Consumer<String> failed){
            if(refuse!=null){failed.accept(refuse);return;}for(var e:items.entrySet())if(backpack.getOrDefault(e.getKey(),0)<e.getValue()){failed.accept("missing");return;}
            items.forEach((item,n)->{int left=backpack.get(item)-n;if(left==0)backpack.remove(item);else backpack.put(item,left);});if(hold)held.add(done);else done.run();}
        public void give(Object v,List<LootTables.Drop> items,boolean toStorage,String why,Runnable done,Consumer<String> failed){
            if(refuse!=null){failed.accept(refuse);return;}beforeGive.run();
            Runnable arrive=()->{for(var d:items){check(d.count()<=10_000);drops.add(d);(toStorage?storage:got).merge(d.item(),d.count(),Integer::sum);}done.run();};if(hold)held.add(arrive);else arrive.run();}
        public long balance(Object v,String c){return purse.getOrDefault(c,0L);}public boolean spend(Object v,String c,long n){if(balance(v,c)<n)return false;purse.merge(c,-n,Long::sum);return true;}
        public void earn(Object v,String c,long n){purse.merge(c,n,Long::sum);}public void showBalance(Object v,String c){}
        public List<LootTables.Drop> bag(String name,JsonObject state,Random r){
            if(changed&&!state.isEmpty())throw new IllegalArgumentException("shufflebag_definition_changed");draws++;int item=switch(name){case "grey"->GREY;case "red"->RED;default->GOLD;};state.addProperty(name,state.has(name)?state.get(name).getAsInt()+1:1);
            var tags=JsonParser.parseString("{\"item_end_time\":{\"type\":\"long\",\"value\":5}}").getAsJsonObject();return List.of(new LootTables.Drop(item,1,0,tags));}
        public long now(){return now;}public Random random(){return random;}
        /** Only the Java client gets the ground from the server. */
        byte[] scene=new byte[4];public byte[] scene(double x,double z,boolean last){return last&&scene==null?new byte[]{0,0,0,0}:scene;}

        /** Body of the last frame of this class. */
        byte[] last(String type)throws Exception{for(int i=frames.size();i-->0;){byte[] b=body(frames.get(i),type);if(b!=null)return b;}return null;}
        int count(String type)throws Exception{int n=0;for(byte[] f:frames)if(body(f,type)!=null)n++;return n;}
        /** Reads an answer and checks its number and type. */
        DataInputStream reply(String type,int seq,int kind)throws Exception{var in=Wire.input(last(type));check(in.readInt()==seq&&in.readShort()==kind);return in;}
    }
    private static byte[] body(byte[] frame,String type)throws Exception{
        var in=ByteBuffer.wrap(frame);Wire.varint(in);check(Wire.varint(in)==5);var data=Wire.input(Arrays.copyOfRange(frame,in.position(),frame.length));return data.readUTF().equals(type)?data.readAllBytes():null;
    }
    private static long at(int year,int month,int day,int hour){return LocalDateTime.of(year,month,day,hour,0).toInstant(ZoneOffset.UTC).toEpochMilli();}
    private static byte[] ask(int seq,int type,int... values){return NewYearPackets.reply(seq,type,Wire.bytes(o->{for(int v:values)o.writeInt(v);}));}
    private static byte[] askDay(int seq,String currency,int day,boolean rust){return NewYearPackets.reply(seq,NewYearPackets.CLAIM_DAY,Wire.bytes(o->{o.writeBoolean(currency==null);if(currency!=null)o.writeUTF(currency);o.writeInt(day);if(!rust)o.writeInt(6);}));}
    private static byte[] hang(int slot,int item){return Wire.bytes(o->{o.writeInt(slot);o.writeInt(item);});}
    private static final String CF=NewYearPackets.CF_REPLY,CB=NewYearPackets.CB_REPLY;

    private static Path root;private static int folders;
    private static Path file(){return root.resolve("data"+ ++folders+"/new-year-tree.json");}
    private static NewYearTree make(Path file,Player p){return new NewYearTree(root,NewYearTreeTests::items,file,p);}
    private static void ticks(NewYearTree tree,Player p,int n){for(int i=0;i<n;i++){p.now+=1100;tree.tick(List.of(p),p.now);}}
    private static JsonObject saved(Path file,Player p)throws Exception{return JsonParser.parseString(Files.readString(file)).getAsJsonObject().getAsJsonObject(p.id.toString());}

    public static void main(String[] args)throws Exception{
        root=Files.createTempDirectory("new-year-tree");Files.createDirectories(root.resolve("assets/stalker"));Files.createDirectories(root.resolve("assets/currency/items"));
        Files.writeString(root.resolve("assets/stalker/newyeartree.json"),RULES);Files.writeString(root.resolve("assets/currency/items/currency.json"),CURRENCIES);
        off();opening();toys();snowman();lottery();calendar();rewards();account();broken();command();
        System.out.println("PASS New Year tree: toys, levels, snowman, lottery, calendar, rewards paid once, saving");
    }

    private static void off()throws Exception{
        check(NewYearTree.currencies(root).equals(Map.of("money",387,"parts",388,"sleeves",389,"winter_27",390,"ny27-reward-token",391,"snowflake_27",392)));
        var p=new Player();Path empty=Files.createTempDirectory("no-event"),file=file();Files.createDirectories(file.getParent());Files.writeString(file,"{}");
        var tree=new NewYearTree(empty,NewYearTreeTests::items,file,p);
        check(!tree.on()&&!tree.request(p,ask(1,NewYearPackets.OWN_TREE))&&!tree.account(p,ask(1,NewYearPackets.CB_BOARD))&&!tree.packet(p,NewYearPackets.VIEW_CLOSED,new byte[0])&&p.frames.isEmpty());
        tree.joined(p);tree.tick(List.of(p),p.now);tree.close();check(tree.status().get("on").equals(false)&&tree.status().get("error").toString().startsWith("rules: ")&&Files.readString(file).equals("{}")&&tree.command(p).contains("выключена"));
        // Another order of the currencies would send balances to the wrong attributes.
        Path moved=Files.createTempDirectory("moved");Files.createDirectories(moved.resolve("assets/stalker"));Files.createDirectories(moved.resolve("assets/currency/items"));Files.writeString(moved.resolve("assets/stalker/newyeartree.json"),RULES);
        Files.writeString(moved.resolve("assets/currency/items/currency.json"),CURRENCIES.replace("\"parts\"","\"x\"").replace("\"sleeves\"","\"parts\""));check(!new NewYearTree(moved,NewYearTreeTests::items,file(),p).on()&&!new NewYearTree(root,()->{throw new java.io.IOException("item_configs_xeon_not_mounted");},file(),p).on());
    }
    private static void opening()throws Exception{
        var p=new Player();var tree=make(file(),p);check(tree.on()&&tree.status().get("unknownItems").equals(List.of("no_such_item"))&&!tree.request(p,ask(1,63)));
        check(tree.request(p,ask(7,NewYearPackets.OWN_TREE)));p.reply(CF,7,NewYearPackets.R_OWN_TREE);int java=p.last(CF).length;
        p.rust=true;tree.request(p,ask(8,NewYearPackets.OWN_TREE));check(p.last(CF).length==java);p.rust=false; // 8 bytes of numbers instead of an empty scene
        // The answer waits for the ground, but not for ever.
        p.scene=null;int before=p.count(CF);tree.request(p,ask(20,NewYearPackets.OWN_TREE));tree.tick(List.of(p),p.now);check(p.count(CF)==before);
        p.scene=new byte[]{0,0,0,1,9};tree.tick(List.of(p),p.now);p.reply(CF,20,NewYearPackets.R_OWN_TREE);check(p.last(CF).length==java+1);
        p.scene=null;tree.request(p,ask(21,NewYearPackets.OWN_TREE));p.now+=6000;tree.tick(List.of(p),p.now);p.reply(CF,21,NewYearPackets.R_OWN_TREE);check(p.last(CF).length==java);p.scene=new byte[4];
        // Toys leave the backpack once, also with a second request while they are on the way.
        p.backpack.putAll(Map.of(SMALL,3,GREY,4,CAVIAR,30));p.hold=true;tree.request(p,ask(9,NewYearPackets.OWN_TREE));tree.request(p,ask(10,NewYearPackets.OWN_TREE));p.reply(CF,10,NewYearPackets.R_OWN_TREE);
        check(p.held.size()==1&&p.backpack.equals(Map.of(GREY,4)));p.held.remove(0).run();p.hold=false;p.reply(CF,9,NewYearPackets.R_OWN_TREE);
        tree.request(p,ask(11,NewYearPackets.INVEST));var in=p.reply(CF,11,NewYearPackets.R_INVEST);check(in.readByte()==1&&in.readInt()==SMALL&&in.readInt()==3&&in.readByte()==0&&in.available()==0);
        tree.request(p,ask(12,NewYearPackets.INVEST));in=p.reply(CF,12,NewYearPackets.R_INVEST);check(in.readByte()==1&&in.readInt()==SMALL&&in.readInt()==3);
        // A busy backpack: tried again for a second, then the tree opens without the toys.
        p.backpack.put(OTHER,1);p.refuse="inventory_busy";int answers=p.count(CF);tree.request(p,ask(13,NewYearPackets.OWN_TREE));tree.tick(List.of(p),p.now);check(p.count(CF)==answers);
        p.refuse=null;tree.tick(List.of(p),p.now);p.reply(CF,13,NewYearPackets.R_OWN_TREE);check(!p.backpack.containsKey(OTHER)&&p.count(CF)==answers+1);
        p.backpack.put(OTHER,1);p.refuse="inventory_busy";tree.request(p,ask(14,NewYearPackets.OWN_TREE));p.now+=1500;tree.tick(List.of(p),p.now);p.reply(CF,14,NewYearPackets.R_OWN_TREE);check(p.backpack.containsKey(OTHER));
        // Whoever left gets no answer.
        tree.request(p,ask(15,NewYearPackets.OWN_TREE));answers=p.count(CF);tree.tick(List.of(),p.now);p.refuse=null;tree.tick(List.of(p),p.now);check(p.count(CF)==answers);
    }
    private static void toys()throws Exception{
        var p=new Player();Path file=file();var tree=make(file,p);
        tree.packet(p,NewYearPackets.ATTACH,hang(0,BIG));check(slots(tree,p)[0]==0); // not owned
        p.backpack.putAll(Map.of(BIG,1,TINSEL,1,GARLAND,1));tree.request(p,ask(1,NewYearPackets.OWN_TREE));tree.packet(p,NewYearPackets.ATTACH,hang(0,BIG));check(slots(tree,p)[0]==0); // not merged
        tree.request(p,ask(2,NewYearPackets.INVEST));check(p.count(NewYearPackets.LEVEL_REWARD)==1&&p.count(NewYearPackets.SET_REWARD)==0);ticks(tree,p,3);check(p.storage.equals(Map.of(CASE,2)));
        tree.packet(p,NewYearPackets.ATTACH,hang(5,BIG));tree.packet(p,NewYearPackets.ATTACH,hang(0,GARLAND));check(Arrays.stream(slots(tree,p)).allMatch(i->i==0)); // wrong places
        tree.packet(p,NewYearPackets.ATTACH,hang(0,BIG));tree.packet(p,NewYearPackets.ATTACH,hang(1,TINSEL));tree.packet(p,NewYearPackets.ATTACH,hang(2,TINSEL));check(slots(tree,p)[0]==BIG&&slots(tree,p)[1]==TINSEL&&slots(tree,p)[2]==0); // no toy twice
        check(best(tree,p,file)==110&&p.count(NewYearPackets.LEVEL_REWARD)==1);
        // The last toy of the set: the gift comes once, the level after hanging all of it.
        p.backpack.put(SMALL,4);tree.request(p,ask(3,NewYearPackets.OWN_TREE));tree.request(p,ask(4,NewYearPackets.INVEST));tree.request(p,ask(5,NewYearPackets.INVEST));check(p.count(NewYearPackets.SET_REWARD)==1);ticks(tree,p,4);check(p.got.equals(Map.of(GIFT,3)));
        var gift=p.drops.stream().filter(d->d.item()==GIFT).findFirst().get();check(gift.tags().has("personal_on_get")&&!gift.tags().has("item_end_time"));
        tree.request(p,ask(6,NewYearPackets.EQUIP,4,BIG,TINSEL,GARLAND,SMALL,OTHER));check(malformed(tree)==1); // more values than announced
        tree.request(p,ask(6,NewYearPackets.EQUIP,5,BIG,TINSEL,GARLAND,SMALL,OTHER));p.reply(CF,6,NewYearPackets.R_EQUIP);int[] s=slots(tree,p);check(s[0]==BIG&&s[1]==TINSEL&&s[4]==GARLAND&&s[6]==SMALL&&Arrays.stream(s).filter(i->i!=0).count()==4);
        // (100 + 50 + 50 x (1 + two merges)) x 1.5; the exact curve is checked against the client elsewhere.
        int full=best(tree,p,file);check(full>300&&p.count(NewYearPackets.LEVEL_REWARD)==2);ticks(tree,p,2);check(p.storage.equals(Map.of(CASE,7))&&number(p.attributes.get(NewYearPackets.A_MAX_LEVEL))==1);
        // Taking toys off keeps the points and pays nothing again.
        tree.packet(p,NewYearPackets.ATTACH,hang(0,0));tree.packet(p,NewYearPackets.ATTACH,hang(0,BIG));check(best(tree,p,file)==full&&p.count(NewYearPackets.LEVEL_REWARD)==2);
        tree.packet(p,NewYearPackets.VIEW_CLOSED,Wire.bytes(o->{o.writeInt(0);o.writeBoolean(false);o.writeBoolean(false);}));check(Wire.input(p.last(NewYearPackets.SELF_SYNC)).readInt()==NewYearPackets.SLOTS);
        // The same after a restart.
        tree.close();var before=saved(file,p);var again=make(file,p);again.request(p,ask(9,NewYearPackets.INVEST));again.request(p,ask(9,NewYearPackets.EQUIP,1,BIG));again.packet(p,NewYearPackets.ATTACH,hang(13,SMALL));ticks(again,p,3);again.close();
        check(saved(file,p).equals(before)&&p.storage.equals(Map.of(CASE,7))&&p.got.equals(Map.of(GIFT,3)));
    }
    private static void snowman()throws Exception{
        var p=new Player();Path file=file();var tree=make(file,p);p.purse.put("snowflake_27",38L);
        tree.request(p,ask(1,NewYearPackets.FEED));check(p.reply(CF,1,NewYearPackets.R_FEED).readInt()==0&&p.purse.get("snowflake_27")==38); // still locked
        tree.command(p,"points","150");tree.request(p,ask(2,NewYearPackets.FEED));check(p.reply(CF,2,NewYearPackets.R_FEED).readInt()==38&&p.purse.get("snowflake_27")==0&&p.purse.get("ny27-reward-token")==3);
        tree.request(p,ask(3,NewYearPackets.FEED));check(p.reply(CF,3,NewYearPackets.R_FEED).readInt()==38&&p.purse.get("ny27-reward-token")==3);
        p.purse.put("snowflake_27",2L);tree.request(p,ask(4,NewYearPackets.FEED));check(p.reply(CF,4,NewYearPackets.R_FEED).readInt()==40&&p.purse.get("ny27-reward-token")==4); // the rest of ten is kept
        ticks(tree,p,4);check(p.storage.equals(Map.of(CASE,7,CARROT,1))&&p.drops.stream().allMatch(d->d.tags()==null||!d.tags().has("item_end_time")));
        p.purse.put("snowflake_27",5_000_000_000L);tree.request(p,ask(5,NewYearPackets.FEED));check(p.reply(CF,5,NewYearPackets.R_FEED).readInt()==1_000_000_000);tree.request(p,ask(6,NewYearPackets.FEED));check(p.reply(CF,6,NewYearPackets.R_FEED).readInt()==1_000_000_000);
        ticks(tree,p,3);check(p.storage.get(CARROT)==3);
    }
    private static void lottery()throws Exception{
        var p=new Player();Path file=file();var tree=make(file,p);int coal=20;p.purse.put("ny27-reward-token",(long)coal);
        tree.request(p,ask(1,NewYearPackets.MAP,0));tree.request(p,ask(2,NewYearPackets.OPEN_TILE,0,0,0));check(p.reply(CF,2,NewYearPackets.R_OPEN_TILE).readInt()==0&&p.purse.get("ny27-reward-token")==coal); // still locked
        tree.command(p,"points","150");ticks(tree,p,2);p.storage.clear();p.drops.clear();
        tree.request(p,ask(3,NewYearPackets.OPEN_TILE,0,0,0));check(p.reply(CF,3,NewYearPackets.R_OPEN_TILE).readInt()==0); // no map asked for yet
        tree.request(p,ask(4,NewYearPackets.MAP,0));var in=p.reply(CF,4,NewYearPackets.R_MAP);check(in.readInt()==3&&in.readInt()==2&&in.readInt()==6);for(int i=0;i<6;i++)check(in.readByte()==0);check(in.readInt()==6&&in.skip(6)==6&&in.readInt()==6);for(int i=0;i<6;i++)check(in.readByte()==0);
        tree.tick(List.of(p),p.now+=1100);byte[] tiles=new Gson().fromJson(saved(file,p).getAsJsonObject("maps").getAsJsonObject("NORMAL").get("tiles"),byte[].class);int gold=0,red=0;for(byte b:tiles){if(b==2)gold++;if(b==1)red++;}check(tiles.length==6&&gold==2&&red>=1&&red<=2);
        for(int[] wrong:new int[][]{{0,3,0},{0,0,2},{0,-1,0},{0,0,Integer.MAX_VALUE},{1,0,0}}){tree.request(p,ask(5,NewYearPackets.OPEN_TILE,wrong));check(p.reply(CF,5,NewYearPackets.R_OPEN_TILE).readInt()==0);}check(p.purse.get("ny27-reward-token")==coal&&p.draws==0);
        tree.request(p,ask(5,NewYearPackets.OPEN_TILE,2,0,0));check(malformed(tree)==1);
        // Grey and red first. The same tile again shows the same prize and costs nothing.
        for(int i=0;i<6;i++)if(tiles[i]!=2)for(int twice=0;twice<2;twice++){
            tree.request(p,ask(6,NewYearPackets.OPEN_TILE,0,i%3,i/3));in=p.reply(CF,6,NewYearPackets.R_OPEN_TILE);check(in.readInt()==1&&in.readInt()==i%3&&in.readInt()==i/3&&in.readBoolean()&&in.readUnsignedShort()==(tiles[i]==1?RED:GREY));if(twice==0)coal--;check(p.purse.get("ny27-reward-token")==coal);
        }
        ticks(tree,p,8);check(p.storage.equals(Map.of(GREY,4-red,RED,red))&&p.drops.stream().allMatch(d->d.tags()==null));
        // The map survives a restart.
        tree.close();tree=make(file,p);tree.request(p,ask(7,NewYearPackets.MAP,0));in=p.reply(CF,7,NewYearPackets.R_MAP);in.skip(12);for(int i=0;i<6;i++)check(in.readByte()==(tiles[i]==2?0:tiles[i]));
        var golden=new ArrayList<Integer>();for(int i=0;i<6;i++)if(tiles[i]==2)golden.add(i);
        p.purse.put("ny27-reward-token",0L);tree.request(p,ask(8,NewYearPackets.OPEN_TILE,0,golden.get(0)%3,golden.get(0)/3));check(p.reply(CF,8,NewYearPackets.R_OPEN_TILE).readInt()==0); // no coal
        p.purse.put("ny27-reward-token",2L);for(int i:golden)tree.request(p,ask(9,NewYearPackets.OPEN_TILE,0,i%3,i/3));check(p.purse.get("ny27-reward-token")==0&&number(p.attributes.get(NewYearPackets.A_MAP_NORMAL))==1);
        ticks(tree,p,3);check(p.storage.equals(Map.of(GREY,4-red,RED,red,GOLD,2)));
        // Finished: no tile left to open, the next request brings a new map. In turbo the last yellow tile shows the closed ones, unpaid.
        p.purse.put("ny27-reward-token",20L);tree.request(p,ask(10,NewYearPackets.OPEN_TILE,0,golden.get(0)%3,golden.get(0)/3));check(p.reply(CF,10,NewYearPackets.R_OPEN_TILE).readInt()==0);
        tree.packet(p,NewYearPackets.MAP_DONE,new byte[]{0,0,0,0});tree.request(p,ask(11,NewYearPackets.MAP,1));check(p.attributes.get(NewYearPackets.A_MAP_MODE)[1]==1);tree.close();
        tiles=new Gson().fromJson(saved(file,p).getAsJsonObject("maps").getAsJsonObject("TURBO").get("tiles"),byte[].class);int bags=saved(file,p).getAsJsonObject("bags").entrySet().stream().mapToInt(e->e.getValue().getAsInt()).sum();check(bags==6);
        for(int i=0;i<6;i++)if(tiles[i]==2)tree.request(p,ask(12,NewYearPackets.OPEN_TILE,1,i%3,i/3));in=p.reply(CF,12,NewYearPackets.R_OPEN_TILE);check(in.readInt()==5&&p.purse.get("ny27-reward-token")==0&&number(p.attributes.get(NewYearPackets.A_MAP_TURBO))==1);
        ticks(tree,p,4);check(p.storage.equals(Map.of(GREY,4-red,RED,red,GOLD,4)));tree.close();check(saved(file,p).getAsJsonObject("bags").entrySet().stream().mapToInt(e->e.getValue().getAsInt()).sum()==8);
        // An update of the game changed the bags: they start full again.
        tree.request(p,ask(13,NewYearPackets.MAP,0));p.changed=true;p.purse.put("ny27-reward-token",1L);tree.request(p,ask(14,NewYearPackets.OPEN_TILE,0,0,0));check(p.reply(CF,14,NewYearPackets.R_OPEN_TILE).readInt()==1&&p.purse.get("ny27-reward-token")==0);tree.close();check(saved(file,p).getAsJsonObject("bags").size()==1);
        check(saved(file,p).getAsJsonObject("maps").getAsJsonObject("NORMAL").has("tiles"));
    }
    private static void calendar()throws Exception{
        var p=new Player();Path file=file();var tree=make(file,p);p.now=at(2026,12,9,4);
        tree.request(p,askDay(1,null,0,false));check(p.reply(CF,1,NewYearPackets.R_CLAIM_DAY).readInt()==0); // opens at 05:00
        p.now=at(2026,12,9,5);for(int i=0;i<2;i++)tree.request(p,askDay(2,null,0,false));var in=p.reply(CF,2,NewYearPackets.R_CLAIM_DAY);check(in.readInt()==1&&in.readInt()==0&&in.readInt()==0&&in.readInt()==0&&in.readInt()==1&&in.readUTF().startsWith("drop"));
        ticks(tree,p,3);check(p.got.equals(Map.of(CASE,1,DROP,25_000))&&p.count(NewYearPackets.CALENDAR_REWARD)==1); // piles of at most 10000
        tree.request(p,askDay(3,null,1,false));tree.request(p,askDay(3,null,-1,false));tree.request(p,askDay(3,null,7,false));check(p.reply(CF,3,NewYearPackets.R_CLAIM_DAY).readInt()==1); // tomorrow, before the start, after the end
        p.now=at(2026,12,15,12);p.rust=true;p.purse.putAll(Map.of("money",250L,"winter_27",5L,"parts",500L));
        tree.request(p,askDay(4,null,1,true));tree.request(p,askDay(4,"parts",1,true));check(p.reply(CF,4,NewYearPackets.R_CLAIM_DAY).readInt()==1); // a missed day has its price
        tree.request(p,ask(4,NewYearPackets.CLAIM_WEEK,0));check(p.reply(CF,4,NewYearPackets.R_CLAIM_WEEK).readInt()==1);
        for(int day=1;day<5;day++)for(int i=0;i<2;i++)tree.request(p,askDay(5,"money",day,true));check(p.reply(CF,5,NewYearPackets.R_CLAIM_DAY).readInt()==3&&p.purse.get("money")==50);
        tree.request(p,askDay(6,"winter_27",3,true));tree.request(p,askDay(6,"winter_27",4,true));check(p.purse.get("winter_27")==0&&p.reply(CF,6,NewYearPackets.R_CLAIM_DAY).readInt()==4);
        p.purse.put("money",200L);tree.request(p,askDay(7,"money",4,true));tree.request(p,askDay(7,"money",5,true));tree.request(p,askDay(7,"money",6,true));check(p.purse.get("money")==0&&p.reply(CF,7,NewYearPackets.R_CLAIM_DAY).readInt()==7); // today is free
        for(int i=0;i<2;i++)tree.request(p,ask(8,NewYearPackets.CLAIM_WEEK,0));tree.request(p,ask(8,NewYearPackets.CLAIM_WEEK,1));tree.request(p,ask(8,NewYearPackets.CLAIM_WEEK,-1));
        ticks(tree,p,12);check(p.got.equals(Map.of(CASE,7,DROP,75_000,PACK,1))); // each drop once
        p.now=at(2027,1,13,9);var late=new Player();late.now=p.now;var other=make(file(),late);other.request(late,askDay(1,null,6,false));check(late.reply(CF,1,NewYearPackets.R_CLAIM_DAY).readInt()==0);
        tree.close();tree=make(file,p);tree.request(p,ask(9,NewYearPackets.CALENDAR));check(p.reply(CF,9,NewYearPackets.R_CALENDAR).readInt()==7);
    }
    private static void rewards()throws Exception{
        var p=new Player();Path file=file();var tree=make(file,p);p.now=at(2026,12,9,12);
        p.hold=true;tree.request(p,askDay(1,null,0,false));check(saved(file,p).getAsJsonArray("owed").size()==1); // on disk with the claim
        p.beforeGive=()->{try{check(saved(file,p).getAsJsonArray("owed").size()>=1);}catch(Exception e){throw new AssertionError(e);}};
        ticks(tree,p,5);check(p.held.size()==1&&p.got.isEmpty());p.held.remove(0).run();ticks(tree,p,5);check(p.held.isEmpty()&&p.got.get(CASE)==1&&saved(file,p).getAsJsonArray("owed").isEmpty());p.hold=false;
        // Refused rewards wait, one that never works does not block the others. Stopping the server keeps them.
        p.refuse="inventory_busy";tree.command(p,"points","1");tree.command(p,"points","200");ticks(tree,p,3);check(p.storage.isEmpty());p.refuse="item_factory_unavailable";ticks(tree,p,3);check(tree.status().get("owed").equals(2)&&tree.status().get("error").toString().contains("item_factory"));
        tree.close();p.refuse=null;tree=make(file,p);check(tree.status().get("owed").equals(2));ticks(tree,p,4);check(p.storage.equals(Map.of(CASE,7))&&tree.status().get("owed").equals(0));
        tree.close();tree=make(file,p);ticks(tree,p,4);check(p.storage.equals(Map.of(CASE,7)));
        // No reward goes out while the state cannot be written.
        var q=new Player();q.now=at(2026,12,9,12);Path blocked=root.resolve("blocked");Files.writeString(blocked,"a file, not a folder");var stuck=make(blocked.resolve("tree.json"),q);stuck.request(q,askDay(1,null,0,false));ticks(stuck,q,20);check(q.got.isEmpty()&&stuck.status().get("error").toString().startsWith("save: "));
    }
    private static void account()throws Exception{
        var p=new Player();var tree=make(file(),p);tree.command(p,"points","40");int[][] types={{NewYearPackets.CB_FRIENDS,NewYearPackets.R_FRIENDS,4},{NewYearPackets.CB_GRANTS_TOTAL,NewYearPackets.R_GRANTS_TOTAL,4},{NewYearPackets.CB_PLAYERS,NewYearPackets.R_PLAYERS,4}};
        for(boolean rust:new boolean[]{false,true}){p.rust=rust;
            for(int[] t:types){check(tree.account(p,NewYearPackets.reply(3,t[0],rust?new byte[]{0}:new byte[0])));check(p.reply(CB,3,t[1]).available()==t[2]);}
            tree.account(p,named(NewYearPackets.CB_POSITION,"Player",rust));check(p.reply(CB,4,NewYearPackets.R_POSITION).readInt()==1);tree.account(p,named(NewYearPackets.CB_POSITION,"Somebody",rust));check(p.reply(CB,4,NewYearPackets.R_POSITION).readInt()==-1);
            tree.account(p,named(NewYearPackets.CB_PROFILE,"player",rust));var in=p.reply(CB,4,NewYearPackets.R_PROFILE);check(in.readInt()==-1&&in.readInt()==1&&in.readInt()==0&&in.readFloat()==10&&(rust?in.readInt()==40&&in.available()==0:in.available()==0));
            tree.account(p,named(NewYearPackets.CB_TREE,"Somebody",rust));check(p.reply(CB,4,NewYearPackets.R_TREE).readUTF().equals("Somebody"));
            tree.account(p,NewYearPackets.reply(5,NewYearPackets.CB_BOARD,new byte[0]));in=p.reply(CB,5,NewYearPackets.R_BOARD);check(in.readInt()==1&&in.readInt()==1&&in.readUTF().equals("Player")&&in.readInt()==40);
            tree.account(p,NewYearPackets.reply(6,NewYearPackets.CB_GRANTS_BOARD,new byte[0]));check(p.reply(CB,6,NewYearPackets.R_GRANTS_BOARD).readInt()==0);
        }
        check(!tree.account(p,NewYearPackets.reply(6,12,new byte[0])));
    }
    private static byte[] named(int type,String name,boolean rust){return NewYearPackets.reply(4,type,Wire.bytes(o->{o.writeUTF(name);if(rust)o.writeByte(0);}));}
    private static void broken()throws Exception{
        var p=new Player();Path file=file();Files.createDirectories(file.getParent());Files.writeString(file,"{broken");var tree=make(file,p);check(tree.on()&&tree.status().get("error").toString().startsWith("state: ")&&Files.readString(file.resolveSibling("new-year-tree.json.broken")).equals("{broken"));
        for(int type:new int[]{NewYearPackets.EQUIP,NewYearPackets.MAP,NewYearPackets.OPEN_TILE,NewYearPackets.CLAIM_DAY,NewYearPackets.CLAIM_WEEK})check(tree.request(p,NewYearPackets.reply(1,type,new byte[0]))&&tree.request(p,ask(1,type,-5,-5,-5,-5,-5,-5)));
        check(tree.request(p,ask(1,NewYearPackets.EQUIP,Integer.MAX_VALUE))&&tree.packet(p,NewYearPackets.ATTACH,hang(14,BIG))&&tree.packet(p,NewYearPackets.ATTACH,hang(-1,BIG))&&tree.packet(p,NewYearPackets.ATTACH,new byte[3])&&tree.packet(p,NewYearPackets.VIEW_CLOSED,new byte[2])&&!tree.packet(p,308,new byte[0])&&!tree.request(p,new byte[5]));
        check(malformed(tree)==14&&p.storage.isEmpty()&&p.got.isEmpty());
        // A map of another size is replaced.
        tree.command(p,"points","150");tree.request(p,ask(1,NewYearPackets.MAP,0));tree.close();Files.writeString(file,Files.readString(file).replaceFirst("\"tiles\":\\[\\d,","\"tiles\":["));tree=make(file,p);tree.request(p,ask(1,NewYearPackets.MAP,0));check(p.reply(CF,1,NewYearPackets.R_MAP).readInt()==3&&tree.status().get("error").equals(""));
    }
    private static void command()throws Exception{
        var p=new Player();var tree=make(file(),p);check(tree.command(p).startsWith("Ёлочка: уровень 1 из 3")&&new String(p.last("56596781"),java.nio.charset.StandardCharsets.UTF_8).contains("newyear://tree")&&tree.command(p,"toys").startsWith("Не хватает")&&tree.command(p,"toys","z").equals("Наборы: A B")&&tree.command(p,"snow","x").startsWith("Не хватает")&&tree.command(p,"coal","0").startsWith("Не хватает")&&tree.command(p,"help").startsWith("/tree"));
        tree.command(p,"toys","a","2");tree.command(p,"snow","25");tree.command(p,"coal","3");check(p.purse.get("snowflake_27")==25&&p.purse.get("ny27-reward-token")==3);tree.request(p,ask(1,NewYearPackets.INVEST));check(p.reply(CF,1,NewYearPackets.R_INVEST).readByte()==4);
        check(tree.command(p,"reset").contains("пуста"));tree.request(p,ask(2,NewYearPackets.INVEST));check(p.reply(CF,2,NewYearPackets.R_INVEST).readByte()==0);
    }

    private static int malformed(NewYearTree tree){return (Integer)tree.status().get("malformed");}
    private static int number(byte[] value)throws Exception{return Wire.input(value).readInt();}
    private static int best(NewYearTree tree,Player p,Path file)throws Exception{tree.close();return saved(file,p).get("best").getAsInt();}
    private static int[] slots(NewYearTree tree,Player p)throws Exception{tree.packet(p,NewYearPackets.VIEW_CLOSED,Wire.bytes(o->{o.writeInt(0);o.writeBoolean(false);o.writeBoolean(false);}));var in=Wire.input(p.last(NewYearPackets.SELF_SYNC));int[] out=new int[in.readInt()];for(int i=0;i<out.length;i++)out[i]=in.readInt();return out;}
    private static void check(boolean value){if(!value)throw new AssertionError();}
}
