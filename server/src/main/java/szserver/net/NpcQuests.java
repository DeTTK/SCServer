package szserver.net;

import com.google.gson.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

/**
 * Quests given by NPCs in a dialog; board tasks are in Contracts. Steps are done in order, a quest may need earlier ones
 * and is done once, or again after "repeatHours". Data: resource npc-quests.json or &lt;world data&gt;/npc-quests.json;
 * progress in npc-quests-state.json.
 */
final class NpcQuests implements AutoCloseable {
    /** talk: speak to npc; kill: count of target (several with |), in location if given; fetch: have count of item;
     * deliver: bring count of item to npc; visit: reach at; spots: visit count of the points, each once. */
    record Step(String kind,String text,String target,String item,String npc,String location,int count,World at,double radius,List<World> points){
        boolean items(){return kind.equals("fetch")||kind.equals("deliver");}
        boolean hits(String species,String kind){for(String t:target.split("\\|"))if(t.equals(kind)||t.equals(species))return true;return false;}
        /** Ends in a dialog with npc. */
        boolean spoken(){return kind.equals("talk")||kind.equals("deliver");}
    }
    record World(double x,double y,double z){}
    record Def(String id,String title,String giver,String base,String faction,List<String> after,String text,String done,List<Step> steps,long money,Map<String,Integer> items,double repeatHours){}
    static final class Active{final String id;int step,progress;final long since;final Set<Integer> used=new TreeSet<>();Active(String id,int step,int progress,long since){this.id=id;this.step=step;this.progress=progress;this.since=since;}}
    private static final class Log{final Map<String,Active> active=new LinkedHashMap<>();final Map<String,Long> done=new LinkedHashMap<>();}
    static final Set<String> KINDS=Set.of("talk","kill","fetch","deliver","visit","spots");
    private final Map<String,Def> defs=new LinkedHashMap<>();private final Path state;private final Map<UUID,Log> logs=new HashMap<>();private boolean dirty;private long saved;private String error="",source="";

    NpcQuests(Path override,Path state){
        this.state=state;
        try{
            JsonArray list;
            if(override!=null&&Files.exists(override)){source="file";list=quests(JsonParser.parseString(Files.readString(override)));}
            else try(var in=NpcQuests.class.getResourceAsStream("npc-quests.json")){source="built in";if(in==null)throw new IOException("resource missing");list=quests(JsonParser.parseReader(new InputStreamReader(in,StandardCharsets.UTF_8)));}
            for(var e:list){var d=def(e.getAsJsonObject());if(defs.put(d.id(),d)!=null)throw new IllegalArgumentException("quest twice: "+d.id());}
            for(var d:defs.values())for(String before:d.after())if(!defs.containsKey(before))throw new IllegalArgumentException(d.id()+": unknown quest "+before);
        }catch(IOException|RuntimeException broken){defs.clear();error=Objects.toString(broken.getMessage(),broken.getClass().getSimpleName());}
        load();
    }
    private static JsonArray quests(JsonElement root){return root.isJsonArray()?root.getAsJsonArray():root.getAsJsonObject().getAsJsonArray("quests");}
    private static World world(JsonArray a){return new World(a.get(0).getAsDouble(),a.get(1).getAsDouble(),a.get(2).getAsDouble());}
    private static String string(JsonObject o,String key){return o.has(key)&&!o.get(key).isJsonNull()?o.get(key).getAsString():"";}
    private static Def def(JsonObject o){
        String id=string(o,"id"),giver=string(o,"giver");if(!id.matches("[a-z0-9_]{1,64}")||giver.isEmpty())throw new IllegalArgumentException("quest needs id and giver: "+id);
        var steps=new ArrayList<Step>();for(var e:o.getAsJsonArray("steps")){var s=e.getAsJsonObject();String kind=string(s,"kind");
            var at=s.has("at")?s.getAsJsonArray("at"):null;var points=new ArrayList<World>();if(s.has("points"))for(var p:s.getAsJsonArray("points"))points.add(world(p.getAsJsonArray()));var step=new Step(kind,string(s,"text"),string(s,"target"),string(s,"item"),string(s,"npc"),string(s,"location"),s.has("count")?s.get("count").getAsInt():1,at==null?null:world(at),s.has("radius")?s.get("radius").getAsDouble():kind.equals("spots")?2.5:15,List.copyOf(points));
            if(!KINDS.contains(kind)||step.count()<1||kind.equals("kill")&&step.target().isEmpty()||step.items()&&step.item().isEmpty()||step.spoken()&&step.npc().isEmpty()||kind.equals("visit")&&at==null||kind.equals("spots")&&points.size()<step.count())throw new IllegalArgumentException(id+": step "+(steps.size()+1)+" "+kind);
            steps.add(step);}
        if(steps.isEmpty())throw new IllegalArgumentException(id+": no steps");
        if(!steps.get(steps.size()-1).spoken())steps.add(new Step("talk","Рассказать обо всём: "+giver,"","",giver,"",1,null,0,List.of())); // the giver hands over the reward
        var after=new ArrayList<String>();if(o.has("after"))for(var a:o.getAsJsonArray("after"))after.add(a.getAsString());
        var items=new LinkedHashMap<String,Integer>();long money=0;if(o.has("reward")){var r=o.getAsJsonObject("reward");if(r.has("money"))money=r.get("money").getAsLong();if(r.has("items"))for(var e:r.getAsJsonArray("items"))items.merge(e.getAsJsonObject().get("id").getAsString(),e.getAsJsonObject().get("count").getAsInt(),Integer::sum);}
        return new Def(id,string(o,"title"),giver,string(o,"base"),string(o,"faction"),List.copyOf(after),string(o,"text"),string(o,"done"),List.copyOf(steps),money,Collections.unmodifiableMap(items),o.has("repeatHours")?o.get("repeatHours").getAsDouble():0);
    }
    boolean ready(){return error.isEmpty()&&!defs.isEmpty();}
    Collection<Def> all(){return defs.values();}
    Def def(String id){return defs.get(id);}
    /** Outside the range of contract ids (10,000 to 1,010,000). */
    static int questId(String id){return 2_000_000+Math.floorMod(id.hashCode(),1_000_000);}

    private Log log(UUID ch){return logs.computeIfAbsent(ch,k->new Log());}
    private static boolean same(String a,String b){return a.equalsIgnoreCase(b);}
    private boolean finished(Log log,Def d,long now){Long at=log.done.get(d.id());return at!=null&&(d.repeatHours()<=0||now-at<d.repeatHours()*3_600_000);}
    /** Quests this NPC offers now. faction "" in a quest = everybody. */
    synchronized List<Def> offers(UUID ch,String npc,String faction,long now){
        var log=log(ch);var out=new ArrayList<Def>();
        for(var d:defs.values())if(same(d.giver(),npc)&&!log.active.containsKey(d.id())&&!finished(log,d,now)&&(d.faction().isEmpty()||d.faction().equals(faction))&&log.done.keySet().containsAll(d.after()))out.add(d);
        return out;
    }
    synchronized boolean take(UUID ch,String id,String faction,long now){
        var d=defs.get(id);if(d==null||offers(ch,d.giver(),faction,now).stream().noneMatch(o->o==d))return false;
        log(ch).active.put(id,new Active(id,0,0,now));dirty=true;return true;
    }
    synchronized List<Active> active(UUID ch){return List.copyOf(log(ch).active.values());}
    Step step(Active a){var d=defs.get(a.id);return d==null||a.step>=d.steps().size()?null:d.steps().get(a.step);}
    /** Quests whose current step is a dialog with this NPC. */
    synchronized List<Active> waiting(UUID ch,String npc){var out=new ArrayList<Active>();for(var a:log(ch).active.values()){var s=step(a);if(s!=null&&s.spoken()&&same(s.npc(),npc))out.add(a);}return out;}
    /** Completes a step; true when it was the last one. */
    synchronized boolean advance(UUID ch,String id,int step,long now){
        var log=log(ch);var a=log.active.get(id);if(a==null||a.step!=step)return false;dirty=true;a.step++;a.progress=0;a.used.clear();
        if(a.step<defs.get(id).steps().size())return false;log.active.remove(id);log.done.put(id,now);return true;
    }
    /** Quests advanced by this kill. */
    synchronized List<Active> kill(UUID ch,String species,String kind,Set<String> places){
        var out=new ArrayList<Active>();
        for(var a:log(ch).active.values()){var s=step(a);if(s==null||!s.kind().equals("kill")||a.progress>=s.count()||!s.hits(species,kind)||!s.location().isEmpty()&&places.stream().noneMatch(p->same(p,s.location())))continue;
            a.progress++;dirty=true;out.add(a);}
        return out;
    }
    /** Quests whose place the player has reached. */
    synchronized List<Active> reached(UUID ch,double x,double y,double z){
        var out=new ArrayList<Active>();for(var a:log(ch).active.values()){var s=step(a);if(s!=null&&s.kind().equals("visit")&&Math.hypot(s.at().x()-x,s.at().z()-z)<=s.radius()&&Math.abs(s.at().y()-y)<=Math.max(12,s.radius()))out.add(a);}return out;
    }
    private static boolean near(World p,double x,double y,double z,double radius){return Math.hypot(p.x()-x,p.z()-z)<=radius&&Math.abs(p.y()-y)<=4;}
    /** Quests advanced by a spot at this position. */
    synchronized List<Active> gathered(UUID ch,double x,double y,double z){
        var out=new ArrayList<Active>();for(var a:log(ch).active.values()){var s=step(a);if(s==null||!s.kind().equals("spots")||a.progress>=s.count())continue;
            for(int i=0;i<s.points().size();i++)if(near(s.points().get(i),x,y,z,s.radius())&&a.used.add(i)){a.progress++;dirty=true;out.add(a);break;}}
        return out;
    }
    /** Open spots, nearest first. */
    synchronized List<World> open(Active a,double x,double z){var s=step(a);var out=new ArrayList<World>();if(s!=null)for(int i=0;i<s.points().size();i++)if(!a.used.contains(i))out.add(s.points().get(i));out.sort(Comparator.comparingDouble(p->Math.hypot(p.x()-x,p.z()-z)));return out;}
    synchronized boolean drop(UUID ch,String id){boolean gone=log(ch).active.remove(id)!=null;dirty|=gone;return gone;}

    synchronized void tick(){if(dirty&&System.currentTimeMillis()-saved>3000)save();}
    private void save(){
        dirty=false;saved=System.currentTimeMillis();if(state==null)return;var root=new JsonObject();
        for(var e:logs.entrySet()){var o=new JsonObject();var active=new JsonArray();for(var a:e.getValue().active.values()){var x=new JsonObject();x.addProperty("id",a.id);x.addProperty("step",a.step);x.addProperty("progress",a.progress);x.addProperty("since",a.since);if(!a.used.isEmpty()){var used=new JsonArray();a.used.forEach(used::add);x.add("used",used);}active.add(x);}
            var done=new JsonObject();e.getValue().done.forEach(done::addProperty);o.add("active",active);o.add("done",done);root.add(e.getKey().toString(),o);}
        try{Path tmp=state.resolveSibling(state.getFileName()+".tmp");Files.writeString(tmp,new GsonBuilder().setPrettyPrinting().create().toJson(root));Files.move(tmp,state,StandardCopyOption.REPLACE_EXISTING);}catch(IOException failed){error="save: "+failed.getMessage();dirty=true;}
    }
    private void load(){
        if(state==null||!Files.exists(state))return;
        try{for(var e:JsonParser.parseString(Files.readString(state)).getAsJsonObject().entrySet()){var log=log(UUID.fromString(e.getKey()));var o=e.getValue().getAsJsonObject();
            for(var x:o.getAsJsonArray("active")){var a=x.getAsJsonObject();String id=a.get("id").getAsString();var d=defs.get(id);int step=a.get("step").getAsInt();if(d!=null&&step<d.steps().size()){var back=new Active(id,step,a.get("progress").getAsInt(),a.get("since").getAsLong());if(a.has("used"))for(var i:a.getAsJsonArray("used"))back.used.add(i.getAsInt());log.active.put(id,back);}}
            for(var x:o.getAsJsonObject("done").entrySet())log.done.put(x.getKey(),x.getValue().getAsLong());}
        }catch(IOException|RuntimeException broken){error="state: "+broken.getMessage();try{Files.copy(state,state.resolveSibling(state.getFileName()+".broken"),StandardCopyOption.REPLACE_EXISTING);}catch(IOException ignored){}}
    }
    @Override public synchronized void close(){if(dirty)save();}
    synchronized Map<String,Object> status(){return Map.of("quests",defs.size(),"source",source,"players",logs.size(),"active",logs.values().stream().mapToInt(l->l.active.size()).sum(),"done",logs.values().stream().mapToInt(l->l.done.size()).sum(),"error",error);}
}
