package szserver.net;

import com.google.gson.*;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import szserver.util.ItemResources;

/**
 * Server side of the admin item menu, a separate window that uses the admin HTTP API: item table, key events, and per character
 * 84 creative slots with five saved sets. Slots hold native stack bytes (InventoryPackets.stack) and never touch the backpack.
 */
final class AdminMenu {
    static final int SLOTS=CreativeGrantSlots.CAPACITY,HOTBAR=14,SETS=5;
    /** GLFW code of the key I, as reported in the movement packet. */
    static final int KEY=73;
    private final Path file,configs;private final Map<UUID,byte[][]> current=new HashMap<>();private final Map<UUID,Map<Integer,byte[][]>> saved=new HashMap<>();
    private volatile JsonArray items;private String loadError="";
    /** What one menu window waits for. seq counts every event, opened the menu key, bar Shift+Alt, hot the developer keys. */
    private static final class Watch{long seq,opened,bar,hot,polled;String keys="",player="";Set<UUID> characters=Set.of();final List<CompletableFuture<Object>> waiters=new ArrayList<>();
        Map<String,Object> event(){return Map.of("seq",seq,"opened",opened,"bar",bar,"hot",hot,"keys",keys,"player",player);}
        boolean alive(){return polled!=0&&System.nanoTime()-polled<6_000_000_000L;}}
    /** By login; a window without a login hears every player. */
    private final Map<String,Watch> watches=new HashMap<>();private final java.util.function.Function<String,Set<UUID>> characters;
    private static final ScheduledExecutorService CLOCK=Executors.newSingleThreadScheduledExecutor(r->{Thread t=new Thread(r,"admin-menu-poll");t.setDaemon(true);return t;});

    AdminMenu(Path file,Path configs,java.util.function.Function<String,Set<UUID>> characters){
        this.file=file;this.configs=configs;this.characters=characters;
        if(Files.isRegularFile(file))try{
            for(var e:JsonParser.parseString(Files.readString(file,StandardCharsets.UTF_8)).getAsJsonObject().entrySet()){
                UUID id=UUID.fromString(e.getKey());JsonObject row=e.getValue().getAsJsonObject();current.put(id,read(row.getAsJsonObject("slots")));
                var sets=new TreeMap<Integer,byte[][]>();for(var s:row.getAsJsonObject("sets").entrySet())sets.put(Integer.parseInt(s.getKey()),read(s.getValue().getAsJsonObject()));saved.put(id,sets);
            }
        }catch(IOException|RuntimeException unreadable){loadError=String.valueOf(unreadable.getMessage());}
    }

    // item table
    /** [{i id, t type, n unlocalized name, x texture, b background texture, s stack size}], sorted by id, read once. */
    JsonArray items()throws IOException{
        JsonArray ready=items;if(ready!=null)return ready;
        JsonObject all=ItemResources.definitions(configs);var rows=new TreeMap<Integer,JsonObject>();
        for(var e:all.entrySet()){
            int id;try{id=Integer.parseInt(e.getKey());}catch(NumberFormatException other){continue;}
            if(!e.getValue().isJsonObject())continue;JsonObject d=e.getValue().getAsJsonObject(),row=new JsonObject();
            row.addProperty("i",id);copy(all,d,"type",row,"t");copy(all,d,"unlocalized_name",row,"n");
            String texture=inherited(all,d,"item_texture");if(texture==null)texture=inherited(all,d,"icon");if(texture!=null)row.addProperty("x",texture);
            String back=inherited(all,d,"background_texture");if(back!=null)row.addProperty("b",back);
            String stack=inherited(all,d,"stack_size");if(stack!=null)row.addProperty("s",stack);
            String named=inherited(all,d,"name");if(named!=null)row.addProperty("m",named); // language key of the definition
            JsonElement parent=d.has("extends_item")&&d.get("extends_item").isJsonPrimitive()?all.get(d.get("extends_item").getAsString()):null; // last resort: name of the parent item
            if(parent!=null&&parent.isJsonObject()&&parent.getAsJsonObject().has("unlocalized_name"))row.addProperty("p",parent.getAsJsonObject().get("unlocalized_name").getAsString());
            rows.put(id,row);
        }
        var out=new JsonArray();rows.values().forEach(out::add);items=out;return out;
    }
    private static void copy(JsonObject all,JsonObject d,String key,JsonObject row,String name){String v=inherited(all,d,key);if(v!=null)row.addProperty(name,v);}
    /** Value of the definition or of the item it extends. */
    private static String inherited(JsonObject all,JsonObject d,String key){
        for(int depth=0;d!=null&&depth<8;depth++){
            if(d.has(key)&&d.get(key).isJsonPrimitive())return d.get(key).getAsString();
            if(key.equals("unlocalized_name")||!d.has("extends_item")||!d.get("extends_item").isJsonPrimitive())return null;
            JsonElement parent=all.get(d.get("extends_item").getAsString());d=parent!=null&&parent.isJsonObject()?parent.getAsJsonObject():null;
        }
        return null;
    }

    // menu key
    /** Menu key pressed. false = no menu window of this player has polled lately. Owner thread only. */
    boolean open(UUID character,String player){return tell(character,player,w->w.opened++);}
    /** Shift+Alt: menu bar. */
    boolean openBar(UUID character,String player){return tell(character,player,w->w.bar++);}
    /** Key with held modifiers in developer mode, e.g. "341+67" (GLFW codes). */
    void hotkey(UUID character,String player,String keys){tell(character,player,w->{w.hot++;w.keys=keys;});}
    /** Mode, slots or the selected hotbar slot changed. */
    void changed(UUID character,String player){tell(character,player,w->{});}
    private synchronized boolean tell(UUID character,String player,java.util.function.Consumer<Watch> change){
        boolean heard=false;
        for(var e:watches.entrySet())if(e.getKey().isEmpty()||e.getValue().characters.contains(character)){
            Watch w=e.getValue();w.seq++;w.player=player;change.accept(w);for(var reply:w.waiters)reply.complete(w.event());w.waiters.clear();heard|=w.alive();
        }
        return heard;
    }
    /** Long poll: answers when there is an event after `after`, at the latest after 2.4 s (HTTP limit 3 s). */
    CompletableFuture<Object> events(long after,String login){
        var mine=login.isEmpty()?Set.<UUID>of():characters.apply(login); // here and not on a key press: the game thread must not wait for account data
        return poll(after,login,mine);
    }
    private synchronized CompletableFuture<Object> poll(long after,String login,Set<UUID> mine){
        if(!watches.containsKey(login)){watches.values().removeIf(w->!w.alive()&&w.waiters.isEmpty());if(watches.size()>=8)throw new IllegalArgumentException("menu_windows");}
        Watch w=watches.computeIfAbsent(login,k->new Watch());w.polled=System.nanoTime();w.characters=mine;
        if(after!=w.seq||w.waiters.size()>8)return CompletableFuture.completedFuture(w.event());
        var reply=new CompletableFuture<Object>();w.waiters.add(reply);
        CLOCK.schedule(()->{synchronized(this){if(w.waiters.remove(reply))reply.complete(w.event());}},2400,TimeUnit.MILLISECONDS);
        return reply;
    }

    // slots and sets
    byte[][] slots(UUID character){return current.computeIfAbsent(character,k->new byte[SLOTS][]);}
    Set<Integer> sets(UUID character){return saved.getOrDefault(character,Map.of()).keySet();}
    void save(UUID character,int set){check(set);saved.computeIfAbsent(character,k->new TreeMap<>()).put(set,slots(character).clone());store();}
    void remove(UUID character,int set){check(set);var sets=saved.get(character);if(sets!=null&&sets.remove(set)!=null)store();}
    byte[][] set(UUID character,int set){check(set);var sets=saved.get(character);byte[][] rows=sets==null?null:sets.get(set);if(rows==null)throw new IllegalArgumentException("menu_set_empty");return rows.clone();}
    private static void check(int set){if(set<0||set>=SETS)throw new IllegalArgumentException("menu_set");}
    /** {bool present=1; u16 id; i32 count; u16 metadata; bool state; ...}; only this start is checked. */
    static byte[] stack(String base64,int count){
        byte[] raw=Base64.getDecoder().decode(base64);if(raw.length<11||raw.length>8192||raw[0]!=1)throw new IllegalArgumentException("menu_stack");
        if(count<1||count>65535)throw new IllegalArgumentException("menu_stack_count");
        java.nio.ByteBuffer.wrap(raw).putInt(3,count);return raw;
    }
    static Map<String,Object> view(int slot,byte[] raw){var b=java.nio.ByteBuffer.wrap(raw);return Map.of("slot",slot,"id",b.getShort(1)&65535,"count",b.getInt(3),"raw",Base64.getEncoder().encodeToString(raw));}
    void store(){
        var root=new JsonObject();var ids=new TreeSet<UUID>(current.keySet());ids.addAll(saved.keySet());
        for(UUID id:ids){
            var row=new JsonObject();row.add("slots",write(slots(id)));var sets=new JsonObject();saved.getOrDefault(id,Map.of()).forEach((n,rows)->sets.add(String.valueOf(n),write(rows)));row.add("sets",sets);root.add(id.toString(),row);
        }
        try{Path next=file.resolveSibling(file.getFileName()+".tmp");Files.writeString(next,root.toString(),StandardCharsets.UTF_8);Files.move(next,file,StandardCopyOption.REPLACE_EXISTING,StandardCopyOption.ATOMIC_MOVE);loadError="";}
        catch(IOException error){loadError="save: "+error.getMessage();}
    }
    private static JsonObject write(byte[][] rows){var o=new JsonObject();for(int i=0;i<rows.length;i++)if(rows[i]!=null)o.addProperty(String.valueOf(i),Base64.getEncoder().encodeToString(rows[i]));return o;}
    private static byte[][] read(JsonObject o){byte[][] rows=new byte[SLOTS][];for(var e:o.entrySet()){int slot=Integer.parseInt(e.getKey());if(slot>=0&&slot<SLOTS)rows[slot]=Base64.getDecoder().decode(e.getValue().getAsString());}return rows;}
    synchronized Map<String,Object> metrics(){return Map.of("windows",watches.values().stream().filter(Watch::alive).count(),"opened",watches.values().stream().mapToLong(w->w.opened).sum(),"characters",current.size(),"error",loadError);}
}
