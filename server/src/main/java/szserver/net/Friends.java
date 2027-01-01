package szserver.net;

import com.google.gson.*;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.function.Predicate;

/** Friends and open friend requests of the characters: {@code <data>/friends.json}. */
final class Friends implements AutoCloseable {
    static final int LIMIT=100; // the client's own limit
    /** seen = wall ms of the last visit. */
    record Person(String name,String alliance,long seen){}
    private static final Gson GSON=new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();
    private final Path file;
    private final Map<UUID,Person> people=Collections.synchronizedMap(new LinkedHashMap<>()); // the character menu reads it too
    private final Map<UUID,Set<UUID>> friends=new HashMap<>(),requests=new LinkedHashMap<>(); // requests: who asked -> whom
    private boolean dirty;private long lastSave;private String error="";

    Friends(Path file){
        this.file=file;
        try{if(Files.exists(file)){
            var root=JsonParser.parseString(Files.readString(file)).getAsJsonObject();
            for(var e:root.getAsJsonObject("people").entrySet())people.put(UUID.fromString(e.getKey()),GSON.fromJson(e.getValue(),Person.class));
            for(var pair:root.getAsJsonArray("friends"))link(id(pair,0),id(pair,1));
            for(var pair:root.getAsJsonArray("requests"))requests.computeIfAbsent(id(pair,0),k->new LinkedHashSet<>()).add(id(pair,1));
        }}catch(IOException|RuntimeException broken){
            error="state: "+broken;try{Files.copy(file,file.resolveSibling(file.getFileName()+".broken"),StandardCopyOption.REPLACE_EXISTING);}catch(IOException ignored){}
        }
    }
    private static UUID id(JsonElement pair,int at){return UUID.fromString(pair.getAsJsonArray().get(at).getAsString());}
    private void link(UUID a,UUID b){friends.computeIfAbsent(a,k->new LinkedHashSet<>()).add(b);friends.computeIfAbsent(b,k->new LinkedHashSet<>()).add(a);}

    /** Names are unique: an older character of the same name was deleted. */
    void seen(UUID id,String name,String alliance,long now){
        UUID old=find(name);if(old!=null&&!old.equals(id)){for(UUID friend:of(old))remove(old,friend);requests.remove(old);for(UUID from:incoming(old))withdraw(from,old);people.remove(old);}
        people.put(id,new Person(name,alliance,now));dirty=true;
    }
    Person person(UUID id){return people.get(id);}
    UUID find(String name){for(var e:people.entrySet())if(e.getValue().name().equalsIgnoreCase(name.trim()))return e.getKey();return null;}
    Set<UUID> of(UUID me){return Set.copyOf(friends.getOrDefault(me,Set.of()));}
    boolean asked(UUID from,UUID to){return requests.getOrDefault(from,Set.of()).contains(to);}
    /** Players whose request this character has not answered yet. */
    List<UUID> incoming(UUID me){return requests.entrySet().stream().filter(e->e.getValue().contains(me)).map(Map.Entry::getKey).toList();}

    List<FriendPackets.Row> rows(UUID me,Predicate<UUID> online){
        var rows=new ArrayList<FriendPackets.Row>();
        for(UUID id:friends.getOrDefault(me,Set.of()))row(rows,id,FriendPackets.Relation.FRIEND,online);
        for(UUID id:incoming(me))row(rows,id,FriendPackets.Relation.REQUESTER,online);
        for(UUID id:requests.getOrDefault(me,Set.of()))row(rows,id,FriendPackets.Relation.REQUESTED,online);
        return rows;
    }
    private void row(List<FriendPackets.Row> rows,UUID id,FriendPackets.Relation relation,Predicate<UUID> online){
        var row=row(id,relation,online);if(row!=null)rows.add(row);
    }
    FriendPackets.Row row(UUID id,FriendPackets.Relation relation,Predicate<UUID> online){
        Person person=people.get(id);return person==null?null:new FriendPackets.Row(person.name(),person.alliance(),relation,online.test(id)?0:Math.max(1,person.seen()));
    }

    /** Returns true when both are friends now, false when the other one has to answer first. */
    boolean add(UUID me,UUID other){
        if(me.equals(other))throw new IllegalArgumentException("Нельзя добавить в друзья самого себя.");
        if(friends.getOrDefault(me,Set.of()).contains(other))throw new IllegalArgumentException("Игрок уже у вас в друзьях.");
        if(asked(other,me))return answer(me,other,true);
        if(friends.getOrDefault(me,Set.of()).size()+requests.getOrDefault(me,Set.of()).size()>=LIMIT)throw new IllegalArgumentException("Список друзей заполнен.");
        requests.computeIfAbsent(me,k->new LinkedHashSet<>()).add(other);dirty=true;return false;
    }
    boolean answer(UUID me,UUID from,boolean accepted){
        if(!asked(from,me))throw new IllegalArgumentException("Этой заявки уже нет.");
        if(accepted&&friends.getOrDefault(me,Set.of()).size()>=LIMIT)throw new IllegalArgumentException("Список друзей заполнен.");
        withdraw(from,me);withdraw(me,from);if(accepted)link(me,from);return accepted;
    }
    /** Ends a friendship or takes back an own request. */
    void remove(UUID me,UUID other){
        withdraw(me,other);
        unlink(me,other);unlink(other,me);dirty=true;
    }
    private void unlink(UUID a,UUID b){var own=friends.get(a);if(own!=null)own.remove(b);}
    private void withdraw(UUID from,UUID to){var own=requests.get(from);if(own!=null&&own.remove(to)){if(own.isEmpty())requests.remove(from);}dirty=true;}

    void tick(long now){if(dirty&&now-lastSave>3000)save(now);}
    private void save(long now){
        lastSave=now;var root=new JsonObject();var who=new JsonObject();people.forEach((id,person)->who.add(id.toString(),GSON.toJsonTree(person)));root.add("people",who);
        var pairs=new JsonArray();friends.forEach((a,all)->{for(UUID b:all)if(a.compareTo(b)<0)pairs.add(pair(a,b));});root.add("friends",pairs);
        var open=new JsonArray();requests.forEach((a,all)->{for(UUID b:all)open.add(pair(a,b));});root.add("requests",open);
        try{Path next=file.resolveSibling(file.getFileName()+".tmp");Files.write(next,GSON.toJson(root).getBytes(StandardCharsets.UTF_8));Files.move(next,file,StandardCopyOption.REPLACE_EXISTING);dirty=false;}
        catch(IOException failed){error="save: "+failed;}
    }
    private static JsonArray pair(UUID a,UUID b){var pair=new JsonArray();pair.add(a.toString());pair.add(b.toString());return pair;}
    @Override public void close(){if(dirty)save(System.currentTimeMillis());}
    Map<String,Object> status(){return Map.of("people",people.size(),"friendships",friends.values().stream().mapToInt(Set::size).sum()/2,"requests",requests.values().stream().mapToInt(Set::size).sum(),"error",error);}
}
