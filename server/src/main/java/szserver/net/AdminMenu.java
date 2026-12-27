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
    /** sequence counts every event, opened only the menu key. */
    private long sequence,opened,bar,lastPoll;private long hot;private String hotKeys="";private String eventPlayer="";private record Waiter(long after,CompletableFuture<Object> reply,long deadline){}
    private final List<Waiter> waiters=new ArrayList<>();
    private static final ScheduledExecutorService CLOCK=Executors.newSingleThreadScheduledExecutor(r->{Thread t=new Thread(r,"admin-menu-poll");t.setDaemon(true);return t;});

    AdminMenu(Path file,Path configs){
        this.file=file;this.configs=configs;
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
    /** Menu key pressed. false = no menu window has polled lately. Owner thread only. */
    synchronized boolean open(String player){
        opened++;changed(player);
        return System.nanoTime()-lastPoll<6_000_000_000L&&lastPoll!=0;
    }
    /** Shift+Alt: menu bar. */
    synchronized boolean openBar(String player){bar++;changed(player);return System.nanoTime()-lastPoll<6_000_000_000L&&lastPoll!=0;}
    /** Key with held modifiers in developer mode, e.g. "341+67" (GLFW codes). */
    synchronized void hotkey(String player,String keys){hot++;hotKeys=keys;changed(player);}
    /** Mode, slots or the selected hotbar slot changed. */
    synchronized void changed(String player){sequence++;eventPlayer=player;for(var w:waiters)w.reply().complete(event());waiters.clear();}
    private Map<String,Object> event(){return Map.of("seq",sequence,"opened",opened,"bar",bar,"hot",hot,"keys",hotKeys,"player",eventPlayer);}
    /** Long poll: answers when there is an event after `after`, at the latest after 2.4 s (HTTP limit 3 s). */
    synchronized CompletableFuture<Object> events(long after){
        lastPoll=System.nanoTime();if(after<0||after>sequence||waiters.size()>8)return CompletableFuture.completedFuture(event());
        if(after<sequence)return CompletableFuture.completedFuture(event());
        var reply=new CompletableFuture<Object>();var w=new Waiter(after,reply,0);waiters.add(w);
        CLOCK.schedule(()->{synchronized(this){if(waiters.remove(w))reply.complete(event());}},2400,TimeUnit.MILLISECONDS);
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
    Map<String,Object> metrics(){return Map.of("opened",opened,"events",sequence,"characters",current.size(),"error",loadError);}
}
