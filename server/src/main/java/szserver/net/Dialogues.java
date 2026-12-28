package szserver.net;

import com.google.gson.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Dialog texts of the base NPCs: greetings by faction, rumours, reputation, answers.
 * Resource dialogues.json, or &lt;world data&gt;/dialogues.json when that file exists.
 * Lines under "game" and lines with a "key" take their text from the installed game.
 */
final class Dialogues {
    /** voice = {bank, event, template} of a dialog recording, or null; narrator = shown as narrator text. */
    record Line(String text,String sound,long ms,boolean narrator,String[] voice){
        String shown(){return narrator?narrated(text):text;}
    }
    record Answer(String question,String text){}
    /** One page of a conversation: what is said and the answers. to = page id, "trade", "barter" or "leave". */
    record Reply(String text,String to){}
    record Talk(String text,List<Reply> replies){}
    /** Pages of one NPC by id, "start" first. x, z tell people of the same name in two bases apart; only = player factions it is meant for, empty = all. */
    record Conversation(String name,double x,double z,Set<String> only,Map<String,Talk> pages){}
    record Recording(String bank,String event,String stage){}
    record Person(String trader,double x,double z,String role,String base,String faction,List<Line> own,List<Recording> recordings){}
    private final Map<String,Map<String,List<Line>>> pools=new HashMap<>();private final Map<String,TreeMap<Integer,String>> reputation=new HashMap<>();
    private final Map<String,List<Answer>> answers=new HashMap<>();private final List<String> excuses=new ArrayList<>();private final List<Person> people=new ArrayList<>();
    private final List<Conversation> conversations=new ArrayList<>();private String error="",source="",talksError="";private int fromGame;

    Dialogues(Path override){
        try{
            JsonObject o;
            if(override!=null&&Files.exists(override)){source="file";o=JsonParser.parseString(Files.readString(override)).getAsJsonObject();}
            else try(var in=Dialogues.class.getResourceAsStream("dialogues.json")){if(in==null)throw new IOException("resource missing");source="built in";o=JsonParser.parseReader(new InputStreamReader(in,StandardCharsets.UTF_8)).getAsJsonObject();}
            fromGame=gameTexts(o,GameTexts.read(names(o,new HashSet<>())));
            for(String pool:List.of("greeting","thanks","refusal","stranger","rumours")){var map=new HashMap<String,List<Line>>();for(var e:o.getAsJsonObject(pool).entrySet())map.put(e.getKey(),lines(e.getValue().getAsJsonArray()));pools.put(pool,map);}
            for(var e:o.getAsJsonObject("reputation").entrySet()){var levels=new TreeMap<Integer,String>();for(var x:e.getValue().getAsJsonArray())levels.put(x.getAsJsonObject().get("level").getAsInt(),x.getAsJsonObject().get("text").getAsString());reputation.put(e.getKey(),levels);}
            for(var e:o.getAsJsonObject("answers").entrySet()){var list=new ArrayList<Answer>();for(var x:e.getValue().getAsJsonArray())list.add(new Answer(x.getAsJsonObject().get("question").getAsString(),x.getAsJsonObject().get("text").getAsString()));answers.put(e.getKey(),List.copyOf(list));}
            for(var x:o.getAsJsonArray("excuses"))excuses.add(x.getAsString());
            for(var x:o.getAsJsonArray("npcs")){var n=x.getAsJsonObject();var voices=new ArrayList<Recording>();if(n.has("voice"))for(var v:n.getAsJsonArray("voice")){var a=v.getAsJsonArray();voices.add(new Recording(a.get(0).getAsString(),a.get(1).getAsString(),a.get(2).getAsString()));}
                people.add(new Person(n.get("trader").getAsString(),n.get("x").getAsDouble(),n.get("z").getAsDouble(),n.get("role").getAsString(),n.get("base").getAsString(),n.get("faction").getAsString(),n.has("own")?lines(n.getAsJsonArray("own")):List.of(),List.copyOf(voices)));}
        }catch(IOException|RuntimeException e){error=Objects.toString(e.getMessage(),e.getClass().getSimpleName());}
        try{ // talks.json is optional: beside the world's dialogues.json or built in
            JsonArray list;Path file=override==null?null:override.resolveSibling("talks.json");
            if(file!=null&&Files.exists(file))list=JsonParser.parseString(Files.readString(file)).getAsJsonArray();
            else try(var in=Dialogues.class.getResourceAsStream("talks.json")){list=in==null?new JsonArray():JsonParser.parseReader(new InputStreamReader(in,StandardCharsets.UTF_8)).getAsJsonArray();}
            conversations.addAll(conversations(list));
        }catch(IOException|RuntimeException e){talksError=Objects.toString(e.getMessage(),e.getClass().getSimpleName());}
    }
    private static Set<String> names(JsonElement e,Set<String> out){
        if(e.isJsonArray())for(var x:e.getAsJsonArray())names(x,out);
        else if(e.isJsonObject())for(var x:e.getAsJsonObject().entrySet()){if(x.getKey().equals("key")&&x.getValue().isJsonPrimitive())out.add(x.getValue().getAsString());else names(x.getValue(),out);}
        return out;
    }
    /** Puts the texts in. A list of the game replaces ours when it has at least one text; reputation and answers add to ours. */
    static int gameTexts(JsonObject o,Map<String,String> texts){
        int used=0;
        for(var n:o.getAsJsonArray("npcs")){var person=n.getAsJsonObject();if(person.has("own")){var own=known(person.getAsJsonArray("own"),texts);person.add("own",own);used+=own.size();}}
        var game=o.getAsJsonObject("game");if(game==null)return used;
        for(var part:game.entrySet()){
            if(part.getKey().equals("excuses")){var plain=new JsonArray();for(var x:known(part.getValue().getAsJsonArray(),texts))plain.add(x.getAsJsonObject().get("text"));if(!plain.isEmpty())o.add("excuses",plain);used+=plain.size();continue;}
            boolean adds=Set.of("reputation","answers").contains(part.getKey());var ours=o.getAsJsonObject(part.getKey());
            for(var list:part.getValue().getAsJsonObject().entrySet()){
                var found=known(list.getValue().getAsJsonArray(),texts);if(found.isEmpty())continue;used+=found.size();
                if(adds&&ours.has(list.getKey()))ours.getAsJsonArray(list.getKey()).addAll(found);else ours.add(list.getKey(),found);
            }
        }
        return used;
    }
    private static JsonArray known(JsonArray lines,Map<String,String> texts){
        var out=new JsonArray();
        for(var x:lines){var o=x.getAsJsonObject();if(o.has("key")){String text=texts.get(o.get("key").getAsString());if(text==null)continue;o=o.deepCopy();o.remove("key");o.addProperty("text",text);}out.add(o);}
        return out;
    }
    static List<Conversation> conversations(JsonArray list){
        var out=new ArrayList<Conversation>();
        for(var x:list){
            var o=x.getAsJsonObject();String name=o.get("name").getAsString();var pages=new HashMap<String,Talk>();
            for(var e:o.getAsJsonObject("pages").entrySet()){
                var p=e.getValue().getAsJsonObject();var replies=new ArrayList<Reply>();
                for(var r:p.getAsJsonArray("replies")){var a=r.getAsJsonArray();replies.add(new Reply(a.get(0).getAsString(),a.get(1).getAsString()));}
                if(replies.isEmpty()||replies.size()>6)throw new IllegalArgumentException(name+": "+e.getKey()+" needs 1 to 6 answers");
                pages.put(e.getKey(),new Talk(p.get("text").getAsString(),List.copyOf(replies)));
            }
            if(!pages.containsKey("start"))throw new IllegalArgumentException(name+": no start page");
            for(var p:pages.values())for(var r:p.replies())if(!Set.of("trade","barter","leave").contains(r.to())&&!pages.containsKey(r.to()))throw new IllegalArgumentException(name+": no page "+r.to());
            var only=new HashSet<String>();if(o.has("only"))for(var f:o.getAsJsonArray("only"))only.add(f.getAsString());
            out.add(new Conversation(name,o.get("x").getAsDouble(),o.get("z").getAsDouble(),Set.copyOf(only),Map.copyOf(pages)));
        }
        return out;
    }
    /** The conversation this NPC has with a player of the faction (null = any), or null. The nearest one counts, so people of the same name keep apart. */
    Conversation conversation(String name,double x,double z,String faction){
        Conversation best=null;double near=60;
        for(var c:conversations){double d=Math.hypot(c.x()-x,c.z()-z);if(d<=near&&c.name().equals(name)&&(faction==null||c.only().isEmpty()||c.only().contains(faction))){best=c;near=d;}}
        return best;
    }
    private static List<Line> lines(JsonArray a){
        var out=new ArrayList<Line>();for(var x:a){var o=x.getAsJsonObject();String[] voice=null;
            if(o.has("voice")){var v=o.getAsJsonArray("voice");voice=new String[]{v.get(0).getAsString(),v.get(1).getAsString(),v.get(2).getAsString()};}
            out.add(new Line(o.get("text").getAsString(),o.has("sound")?o.get("sound").getAsString():null,o.has("ms")?o.get("ms").getAsLong():0,o.has("narrator")&&o.get("narrator").getAsBoolean(),voice));}
        return List.copyOf(out);
    }
    boolean ready(){return error.isEmpty();}
    /** Nearest entry with this trader id, else a default from the id. */
    Person person(String trader,double x,double z){
        Person best=null;double near=60;for(var p:people)if(p.trader().equals(trader)){double d=Math.hypot(p.x()-x,p.z()-z);if(d<near){near=d;best=p;}}
        if(best!=null)return best;
        String id=trader==null?"":trader,role=id.startsWith("supplier_")?"supplier":id.startsWith("buyer_")?"buyer":id.startsWith("signal")?"signals":switch(id){case "service_repairman"->"mechanic";case "service_researcher"->"researcher";case "service_auctioneer"->"auctioneer";case "service_postman"->"courier";case "service_contracts"->"contracts";case "service_quest"->"";default->"equipment";};
        String faction="stalkers";for(String f:List.of("bandit","duty","freedom","covenant","merc"))if(id.endsWith(f))faction=f.equals("bandit")?"bandits":f;
        return new Person(id,x,z,role,"",faction,List.of(),List.of());
    }
    Line any(String pool,String key){var list=pools.getOrDefault(pool,Map.of()).getOrDefault(key,List.of());return list.isEmpty()?null:list.get(ThreadLocalRandom.current().nextInt(list.size()));}
    List<Answer> answers(Person p){return answers.getOrDefault(p.role(),List.of());}
    String excuse(){return excuses.isEmpty()?null:excuses.get(ThreadLocalRandom.current().nextInt(excuses.size()));}
    /** Reputation text for this level, 1 = unknown. */
    String reputation(Person p,int level){var levels=reputation.get(p.base());if(levels==null||levels.isEmpty())return null;var e=levels.floorEntry(Math.max(1,level));return (e==null?levels.firstEntry():e).getValue();}
    /** Rumours of an NPC, then those of its base. */
    List<Line> rumours(Person p){var out=new ArrayList<Line>(p.own());out.addAll(pools.getOrDefault("rumours",Map.of()).getOrDefault(p.base(),List.of()));return out;}
    /** A rumour the player has not heard yet; starts over at the end. */
    Line rumour(Person p,Set<String> heard){
        var all=rumours(p);if(all.isEmpty())return null;var fresh=new ArrayList<Line>();for(var l:all)if(!heard.contains(l.text()))fresh.add(l);
        if(fresh.isEmpty()){for(var l:all)heard.remove(l.text());fresh.addAll(all);}
        var l=fresh.get(ThreadLocalRandom.current().nextInt(fresh.size()));heard.add(l.text());return l;
    }
    /** The client shows lines that begin with s/ in a narrator box. */
    static String narrated(String text){return "s/"+text.replace("\n","\ns/");}
    Map<String,Object> status(){return Map.of("fromGame",fromGame,"error",error,"source",source,"people",people.size(),"conversations",conversations.size(),"talksError",talksError,"recordings",people.stream().mapToInt(p->p.recordings().size()).sum(),"rumours",pools.getOrDefault("rumours",Map.of()).values().stream().mapToInt(List::size).sum(),"excuses",excuses.size());}
}
