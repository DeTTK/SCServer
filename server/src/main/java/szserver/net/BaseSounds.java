package szserver.net;

import com.google.gson.*;
import szserver.util.GameResources;
import szserver.world.World;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.*;

/**
 * Ambient sound of the bases.
 * 1. Sound points: groups of stalker/sound_events.json, played by the client at the points of PacketFCSoundGroupPlayersSync.
 *    A sync replaces all points of a chunk, so the map's own points (MapSounds) are repeated and missing ones are added.
 * 2. Barks: one voice file on one NPC (PacketFCPlayNpcBark), from the voice packs in customnpcs/music.
 * 3. Radios (PacketFCSoundData): position and station; the client plays the programme. "rock1_radio" follows the clock,
 *    the stations of sounds_locations.json pick songs at random.
 */
final class BaseSounds {
    static final String POINTS_CLASS="139419071",SUBTITLE_CLASS="1110279880",BARK_CLASS="425158198",RADIO_CLASS="48114434";
    record Point(String group,double x,double y,double z){}
    /** trader = trader config id or null, base = name of its base or null. */
    record Speaker(String id,int entity,double x,double y,double z,String trader,String base,String name){}
    /** range in blocks, volume 0..1. Receivers of one station with touching ranges play in sync. */
    record Radio(String station,double x,double y,double z,float range,float volume){}
    /** base-sounds.json "radio". bases = station per base name ("" = silent). */
    private record RadioRules(boolean enabled,String station,float range,float volume,double baseRadius,Map<String,String> bases,List<World.Vec> places){}
    /** y = NaN when only the map position is known. */
    record Place(String name,double x,double y,double z){}
    private static final class View{int radios;final Map<Long,Integer> sent=new HashMap<>();final Map<String,Long> greeted=new HashMap<>();long since,quietUntil;}
    /** Blocks around the player in which sound points are kept in the client; the loudest groups reach 50 blocks. */
    private static final double NEAR=72,FAR=88;
    private static final String VOICES="customnpcs/music/steven/sounds/npc/";
    static final List<String> PACKS=List.of("stalker","bandits","dolg","freedom","mercenary","zavet"),FIGHT_PACKS=List.of("stalker","bandits","dolg","freedom","mercenary","zavet","military","monolit","zivcas");
    /** Newer recordings of the northern factions. */
    private static final Map<String,String> NORTH=Map.of("dolg","rubezh","freedom","zarya","mercenary","mercenary","zavet","zavet","zivcas","zivcas");
    private static final List<String> FIGHT_KINDS=List.of("fight_idle_spoted","fight_idle_fire","fight_idle_reloading","fight_idle_hit","fight_idle_under_attack","fight_idle_allydeath","search_enemy","after_fight_relax");
    private static final String DEFAULTS="""
        {
          "voices": {"enabled": true, "volume": 1.0, "pauseMinSeconds": 25, "pauseMaxSeconds": 70, "distance": 18, "greetDistance": 4},
          "points": {"enabled": true, "traders": true, "loudspeakers": true, "places": []},
          "radio": {"enabled": true, "station": "rock1_radio", "range": 24, "volume": 1.0, "baseRadius": 120, "bases": {}, "places": []}
        }
        """;
    private final Path file;private final Map<String,Integer> groups=new LinkedHashMap<>();private final Map<String,List<String>> phrases=new HashMap<>();private final Map<Object,View> views=new IdentityHashMap<>();
    private final Map<String,Long> nextTalk=new HashMap<>();private Map<Long,List<Point>> chunks=Map.of();private final java.util.concurrent.CompletableFuture<szserver.world.MapSounds> captured;private szserver.world.MapSounds real;private int kept;private List<?> traderSource,baseSource;private List<Point> places=List.of();
    private boolean voices=true,points=true,traderPoints=true,loudspeakers=true;private float volume=1;private long pauseMin=25_000,pauseMax=70_000;private double distance=18,greet=4;
    private RadioRules radio;private List<Radio> radios=List.of();private int radioVersion=1;private final Set<String> stations=new TreeSet<>();private final List<Place> inside=new ArrayList<>();private List<String> silent=List.of();
    private final BarScenes scenes=BarScenes.load();private long next,barks,greetings,syncs;private String error="",last="";boolean enabled=true;

    /** configs = game config archive, assets = folder with customnpcs/ (null = no voices), captured = sound points of the map. */
    BaseSounds(Path data,Path configs,Path assets,java.util.concurrent.CompletableFuture<szserver.world.MapSounds> captured){
        this.captured=captured;
        file=data.resolve("base-sounds.json");
        try{int n=0;for(String name:Economy.parseJson5(GameResources.readString(configs.resolve("assets/stalker/sound_events.json"))).keySet())groups.put(name,n++);}
        catch(Exception missing){error="sound_events.json: "+missing;}
        try{for(var g:Economy.parseJson5(GameResources.readString(configs.resolve("assets/stalkersounds/sounds_locations.json"))).getAsJsonArray("groups"))stations.add(g.getAsJsonObject().get("name").getAsString());
            for(var w:Economy.parseJson5(GameResources.readString(configs.resolve("assets/bundle/radio/global/global_radio.json"))).getAsJsonArray("waves"))stations.add(w.getAsJsonObject().get("id").getAsString());}
        catch(Exception missing){error+=" stations: "+missing;}
        try{for(var e:Economy.parseJson5(GameResources.readString(configs.resolve("assets/stalker/settlements.json"))).getAsJsonObject("settlements").entrySet()){
            var c=e.getValue().getAsJsonObject().getAsJsonArray("viewCenter");if(c==null||c.get(0).getAsDouble()==0&&c.get(2).getAsDouble()==0)continue;
            inside.add(new Place(e.getKey(),c.get(0).getAsDouble(),c.get(1).getAsDouble()+2,c.get(2).getAsDouble()));}}
        catch(Exception missing){error+=" settlements: "+missing;}
        if(assets!=null)for(String pack:PACKS)for(String kind:List.of("idle","meet_hello"))try(var list=Files.list(assets.resolve(VOICES+pack+"/"+kind))){
            phrases.put(pack+"/"+kind,list.map(p->p.getFileName().toString()).filter(f->f.endsWith(".ogg")).sorted().map(f->"customnpcs:"+(VOICES.substring("customnpcs/music/".length())+pack+"/"+kind+"/").replace('/','.')+f.substring(0,f.length()-4)).toList());
        }catch(java.io.IOException|java.io.UncheckedIOException missing){error+=" "+pack+"/"+kind+" missing";}
        if(assets!=null)for(String pack:FIGHT_PACKS){
            if(!PACKS.contains(pack))lines(assets,pack,pack,"idle");
            for(String kind:FIGHT_KINDS){lines(assets,pack,pack,kind);if(NORTH.containsKey(pack))lines(assets,pack,"14 new npc/"+NORTH.get(pack)+"/01 common",kind);}
        }
        if(assets!=null)for(String kind:List.of("agressive","attack","hit","death","idle"))lines(assets,"zombie","zombie",kind);
        reload();
    }
    /** Adds the recordings of one folder; not every voice has all kinds. */
    private void lines(Path assets,String pack,String folder,String kind){
        Path from=assets.resolve(VOICES+folder+"/"+kind);if(!Files.isDirectory(from))return;
        try(var list=Files.list(from)){var all=new ArrayList<>(phrases.getOrDefault(pack+"/"+kind,List.of()));
            list.map(p->p.getFileName().toString()).filter(f->f.endsWith(".ogg")).sorted().forEach(f->all.add("customnpcs:"+(VOICES.substring("customnpcs/music/".length())+folder+"/"+kind+"/").replace('/','.')+f.substring(0,f.length()-4)));
            phrases.put(pack+"/"+kind,List.copyOf(all));
        }catch(java.io.IOException|java.io.UncheckedIOException broken){error+=" "+folder+"/"+kind;}
    }
    String reload(){
        try{
            if(!Files.isRegularFile(file))Files.writeString(file,DEFAULTS);
            read(Economy.parseJson5(Files.readString(file)));
            traderSource=null;return "Звуки баз: точек "+places.size()+", фраз "+phrases.values().stream().mapToInt(List::size).sum()+".";
        }catch(Exception invalid){
            if(places.isEmpty())read(JsonParser.parseString(DEFAULTS).getAsJsonObject());error="base-sounds.json: "+invalid.getMessage();return "Ошибка в base-sounds.json: "+invalid.getMessage();
        }
    }
    private void read(JsonObject root){
        var v=root.getAsJsonObject("voices");var p=root.getAsJsonObject("points");var list=new ArrayList<Point>();
        for(var e:p.getAsJsonArray("places")){var o=e.getAsJsonObject();String group=o.get("group").getAsString();if(!groups.isEmpty()&&!groups.containsKey(group))throw new IllegalArgumentException("unknown sound group "+group);
            list.add(new Point(group,o.get("x").getAsDouble(),o.get("y").getAsDouble(),o.get("z").getAsDouble()));}
        double min=v.get("pauseMinSeconds").getAsDouble(),max=v.get("pauseMaxSeconds").getAsDouble(),loud=v.get("volume").getAsDouble();
        if(!(min>=5&&max>=min&&max<=3600))throw new IllegalArgumentException("pause 5..3600 s");if(!(loud>=0&&loud<=5))throw new IllegalArgumentException("volume 0..5");
        voices=v.get("enabled").getAsBoolean();volume=(float)loud;pauseMin=(long)(min*1000);pauseMax=(long)(max*1000);distance=v.get("distance").getAsDouble();greet=v.get("greetDistance").getAsDouble();
        var rules=radioRules(root);points=p.get("enabled").getAsBoolean();traderPoints=p.get("traders").getAsBoolean();loudspeakers=p.get("loudspeakers").getAsBoolean();places=List.copyOf(list);radio=rules;
    }
    private RadioRules radioRules(JsonObject root){
        var r=root.getAsJsonObject("radio");if(r==null)r=JsonParser.parseString(DEFAULTS).getAsJsonObject().getAsJsonObject("radio"); // file without a radio section
        String station=r.get("station").getAsString();double range=r.get("range").getAsDouble(),loud=r.get("volume").getAsDouble();var bases=new LinkedHashMap<String,String>();
        for(var e:r.getAsJsonObject("bases").entrySet())bases.put(e.getKey(),e.getValue().getAsString());
        var named=new ArrayList<>(bases.values());named.add(station);for(String n:named)if(!n.isEmpty()&&!stations.isEmpty()&&!stations.contains(n))throw new IllegalArgumentException("unknown radio station "+n+" (known: "+String.join(", ",stations)+")");
        if(!(range>=4&&range<=64))throw new IllegalArgumentException("radio range 4..64");if(!(loud>=0&&loud<=1))throw new IllegalArgumentException("radio volume 0..1");
        var own=new ArrayList<World.Vec>();if(r.has("places"))for(var e:r.getAsJsonArray("places")){var o=e.getAsJsonObject();own.add(new World.Vec(o.get("x").getAsDouble(),o.get("y").getAsDouble(),o.get("z").getAsDouble()));}
        return new RadioRules(r.get("enabled").getAsBoolean(),station,(float)range,(float)loud,r.get("baseRadius").getAsDouble(),bases,List.copyOf(own));
    }
    /**
     * Radio props of a base, one per room. Without one: its three nearest loudspeakers, then two trader counters, then its centre.
     * silent = bases without any of these.
     */
    static List<Radio> receivers(List<szserver.world.MapSounds.Radio> placed,List<Place> bases,List<World.Vec> counters,String station,float range,float volume,double baseRadius,Map<String,String> other,List<String> silent){
        var out=new ArrayList<Radio>();var served=new HashSet<Place>();
        for(var r:placed){if(r.speaker())continue;Place at=null;double best=baseRadius;for(var b:bases){double d=Math.hypot(b.x()-r.x(),b.z()-r.z());if(d<=baseRadius)served.add(b);if(d<=best){best=d;at=b;}}
            if(at==null)continue;String plays=other.getOrDefault(at.name(),station);if(!plays.isEmpty())out.add(new Radio(plays,r.x(),r.y(),r.z(),range,volume));}
        spaced(out);
        for(var b:bases){if(served.contains(b))continue;String plays=other.getOrDefault(b.name(),station);if(plays.isEmpty())continue;
            var from=new ArrayList<World.Vec>();for(var r:placed)if(r.speaker())from.add(new World.Vec(r.x(),r.y(),r.z()));from.removeIf(v->far(b,v,baseRadius));int most=3;
            if(from.isEmpty()){most=2;for(var v:counters)if(!far(b,v,60))from.add(new World.Vec(v.x(),v.y()+1.5,v.z()));}
            if(from.isEmpty()&&!Double.isNaN(b.y()))from.add(new World.Vec(b.x(),b.y(),b.z()));
            if(from.isEmpty()){silent.add(b.name()+" "+Math.round(b.x())+"/"+Math.round(b.z()));continue;}
            from.sort(Comparator.comparingDouble(v->Math.hypot(v.x()-b.x(),v.z()-b.z())));
            for(var v:from.subList(0,Math.min(most,from.size())))if(out.stream().noneMatch(o->Math.hypot(o.x()-v.x(),o.z()-v.z())<3))out.add(new Radio(plays,v.x(),v.y(),v.z(),range,volume));}
        return out;
    }
    /** One radio at a time: of those within hearing of each other only the most central one keeps playing. */
    private static void spaced(List<Radio> all){
        var left=new ArrayList<>(all);left.sort(Comparator.<Radio>comparingLong(r->-all.stream().filter(o->apart(o,r)<r.range()).count()).thenComparingDouble(r->all.stream().mapToDouble(o->apart(o,r)).filter(d->d<r.range()).sum()));
        var kept=new ArrayList<Radio>();for(var r:left)if(kept.stream().noneMatch(o->apart(o,r)<r.range()))kept.add(r);all.retainAll(kept);
    }
    private static double apart(Radio a,Radio b){return Math.sqrt((a.x()-b.x())*(a.x()-b.x())+(a.y()-b.y())*(a.y()-b.y())+(a.z()-b.z())*(a.z()-b.z()));}
    private static boolean far(Place b,World.Vec v,double radius){return Math.hypot(b.x()-v.x(),b.z()-v.z())>radius;}
    /** Base locations players are teleported into (viewCenter of settlements.json), not the open-world copies. */
    private List<Place> headquarters(List<LivingWorld.Base> bases){
        if(inside.isEmpty())return bases.stream().map(b->new Place(b.name(),b.center().x(),b.center().y()+2,b.center().z())).toList();
        return inside.stream().map(p->bases.stream().filter(b->Math.hypot(b.center().x()-p.x(),b.center().z()-p.z())<=80).findFirst().map(b->new Place(b.name(),b.center().x(),b.center().y()+2,b.center().z())).orElse(p)).toList();
    }
    static byte[] radios(List<Radio> list){return Wire.dynamic(RADIO_CLASS,Wire.bytes(o->{o.writeInt(list.size());for(var r:list){o.writeFloat((float)r.x());o.writeFloat((float)r.y());o.writeFloat((float)r.z());o.writeUTF(r.station());o.writeFloat(r.range());o.writeFloat(r.volume());}}));}

    /** Admin: adds a sound group, or removes the nearest one within 15 blocks. The previous file is kept as .bak. */
    String add(String group,double x,double y,double z){
        if(!groups.containsKey(group)){var like=groups.keySet().stream().filter(g->g.contains(group)).limit(12).toList();return "Нет группы «"+group+"»."+(like.isEmpty()?"":" Похожие: "+String.join(", ",like));}
        return change(list->{var o=new JsonObject();o.addProperty("group",group);o.addProperty("x",Math.round(x*10)/10.0);o.addProperty("y",Math.round(y*10)/10.0);o.addProperty("z",Math.round(z*10)/10.0);list.add(o);return "Звук "+group+" поставлен здесь.";});
    }
    String remove(double x,double z){
        return change(list->{int found=-1;double best=15;for(int i=0;i<list.size();i++){var o=list.get(i).getAsJsonObject();double d=Math.hypot(o.get("x").getAsDouble()-x,o.get("z").getAsDouble()-z);if(d<best){best=d;found=i;}}
            return found<0?null:"Убран звук "+list.remove(found).getAsJsonObject().get("group").getAsString()+".";});
    }
    private String change(Function<JsonArray,String> edit){
        try{var root=Economy.parseJson5(Files.readString(file));String reply=edit.apply(root.getAsJsonObject("points").getAsJsonArray("places"));if(reply==null)return "Рядом (15 м) нет звука из списка.";
            Files.copy(file,file.resolveSibling(file.getFileName()+".bak"),StandardCopyOption.REPLACE_EXISTING);Files.writeString(file,new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create().toJson(root));reload();return reply;
        }catch(Exception failed){return "Ошибка: "+failed.getMessage();}
    }
    /** Sound groups of the places within 40 blocks, nearest first. */
    String near(double x,double z){
        var list=chunks.values().stream().flatMap(List::stream).filter(p->Math.hypot(p.x()-x,p.z()-z)<40).sorted(Comparator.comparingDouble(p->Math.hypot(p.x()-x,p.z()-z))).limit(10).map(p->p.group()+" "+Math.round(Math.hypot(p.x()-x,p.z()-z))+" м").toList();
        var near=radios.stream().min(Comparator.comparingDouble(r->Math.hypot(r.x()-x,r.z()-z))).map(r->" Радио «"+r.station()+"»: "+Math.round(Math.hypot(r.x()-x,r.z()-z))+" м.").orElse("");
        return (list.isEmpty()?"Рядом нет звуков.":"Звуки рядом: "+String.join(", ",list)+".")+near;
    }
    void disable(String why){enabled=false;error=why;}

    /** Trader config id -> sound group of its role. */
    static String traderGroup(String trader){var service=Services.of(trader);if(service!=null)return service.voice;return trader.startsWith("supplier_")?"npc_seller_sounds":trader.startsWith("buyer_")?"npc_picker_sounds":"npc_gunmerchant_sounds";}
    /** Voice pack by trader id, then by the name of the base. */
    static String pack(String trader,String base){
        if(base!=null&&base.startsWith("voice:"))return base.substring(6);
        if(trader!=null){if(trader.endsWith("_duty"))return "dolg";if(trader.endsWith("_freedom"))return "freedom";if(trader.endsWith("_merc"))return "mercenary";if(trader.endsWith("_covenant"))return "zavet";if(trader.endsWith("_bandit"))return "bandits";}
        String b=base==null?"":base;return b.startsWith("Frontier")?"dolg":b.startsWith("Rise")||b.startsWith("Dawn")?"freedom":b.startsWith("Mercenary")?"mercenary":b.startsWith("Covenant")?"zavet":b.contains("Bandit")?"bandits":"stalker";
    }
    /** Loudspeaker group of a faction base, or null. */
    static String propaganda(String base){return switch(pack(null,base)){case "dolg"->"propaganda_frontier_activate_60";case "freedom"->"propaganda_rise_activate_60";case "mercenary"->"propaganda_merc_activate_60";case "zavet"->"propaganda_zavet_activate_60";default->null;};}

    static byte[] bark(int entity,String sound,float volume,int priority){return Wire.dynamic(BARK_CLASS,Wire.bytes(o->{o.writeInt(entity);o.writeUTF(sound);o.writeFloat(volume);o.writeInt(priority);o.writeBoolean(false);}));}
    /** All points of one chunk: captured (i32 n + points) and added. x, z in 1/16 block within the chunk, y in blocks. */
    static byte[] sync(int cx,int cz,byte[] captured,List<Point> list,Map<String,Integer> groups){return Wire.dynamic(POINTS_CLASS,Wire.bytes(o->{
        o.writeInt(cx);o.writeInt(cz);o.writeInt(java.nio.ByteBuffer.wrap(captured).getInt()+list.size());o.write(captured,4,captured.length-4);
        for(var p:list){o.writeByte((int)Math.floor((p.x()-cx*16)*16));o.writeByte(Math.max(0,Math.min(255,(int)Math.floor(p.y()))));o.writeByte((int)Math.floor((p.z()-cz*16)*16));
            int id=groups.get(p.group());while(id>127){o.writeByte(id&127|128);id>>=7;}o.writeByte(id);}
    }));}
    List<byte[]> samples(){return List.of(bark(5,"customnpcs:steven.sounds.npc.stalker.idle.idle_1",1,0),sync(-100,-315,new byte[]{0,0,0,1,8,67,24,3},List.of(new Point("a",-1599.5,67,-5038.5),new Point("b",-1590,66,-5026)),Map.of("a",3,"b",300)),radios(List.of(new Radio("rock1_radio",-1591.5,74.1,-5058.4,18,.6f))),GamePackets.locationNames("BSCPCRAFT"));}

    private static long key(int x,int z){return (long)x<<32|z&0xffffffffL;}
    private void rebuild(List<LivingWorld.TraderSpot> traders,List<LivingWorld.Base> bases){
        if(traders==traderSource&&bases==baseSource)return;traderSource=traders;baseSource=bases;var all=new ArrayList<Point>();
        var quiet=new ArrayList<String>();var playing=new ArrayList<Radio>();
        if(radio.enabled()){playing.addAll(receivers(real.radios(),headquarters(bases),traders.stream().map(LivingWorld.TraderSpot::at).toList(),radio.station(),radio.range(),radio.volume(),radio.baseRadius(),radio.bases(),quiet));
            for(var v:radio.places())playing.add(new Radio(radio.station(),v.x(),v.y(),v.z(),radio.range(),radio.volume()));}
        radios=List.copyOf(playing);silent=List.copyOf(quiet);radioVersion++;
        var roles=new HashSet<Integer>();var speakers=new HashSet<Integer>();
        for(var g:groups.entrySet())if(g.getKey().startsWith("npc_"))roles.add(g.getValue());else if(g.getKey().startsWith("propaganda_")||g.getKey().startsWith("speaker_"))speakers.add(g.getValue());kept=0;
        if(points){all.addAll(places);
            if(traderPoints)for(var t:traders)if(real.near(roles,t.at().x(),t.at().z(),6))kept++;else if(!traderGroup(t.trader()).isEmpty())all.add(new Point(traderGroup(t.trader()),t.at().x(),t.at().y()+1,t.at().z()));
            if(loudspeakers)for(var b:bases){String group=propaganda(b.name());if(group!=null&&real.near(speakers,b.center().x(),b.center().z(),80))kept++;else if(group!=null)all.add(new Point(group,b.center().x(),b.center().y()+4,b.center().z()));}}
        var out=new HashMap<Long,List<Point>>();for(var p:all)if(groups.containsKey(p.group()))out.computeIfAbsent(key((int)Math.floor(p.x()/16),(int)Math.floor(p.z()/16)),k->new ArrayList<>()).add(p);chunks=out;
    }
    void left(Object viewer){views.remove(viewer);}
    /** A shout in a fight, heard by the players in range; null = this voice has no such line. */
    byte[] shout(int entity,String pack,String... kinds){
        List<String> list=List.of();for(String kind:kinds)if(list.isEmpty())list=phrases.getOrDefault(pack+"/"+kind,List.of());return !enabled||!voices||list.isEmpty()?null:bark(entity,list.get(ThreadLocalRandom.current().nextInt(list.size())),volume,2);
    }

    /** heard = the viewer sees that NPC. Runs once a second. */
    void tick(Collection<?> players,Function<Object,double[]> position,List<LivingWorld.TraderSpot> traders,List<LivingWorld.Base> bases,Supplier<List<Speaker>> speakers,BiPredicate<Object,Speaker> heard,BiConsumer<Object,byte[]> send,long now){
        if(!enabled||now<next)return;next=now+1000;views.keySet().removeIf(v->!players.contains(v));if(players.isEmpty())return;
        if(real==null&&captured.isDone()){try{real=captured.join();}catch(RuntimeException unreadable){error="map: "+unreadable.getMessage();real=szserver.world.MapSounds.of(Map.of());}}
        if(real!=null)rebuild(traders,bases);
        for(Object player:players){var view=views.computeIfAbsent(player,k->{var v=new View();v.since=now;return v;});double[] at=position.apply(player);if(at==null||now-view.since<3000)continue;
            if(real!=null&&view.radios!=radioVersion){if(view.radios!=0||!radios.isEmpty())send.accept(player,radios(radios));view.radios=radioVersion;} // the packet replaces the whole list
            var keys=new HashSet<>(chunks.keySet());keys.addAll(view.sent.keySet());
            for(long k:keys){int cx=(int)(k>>32),cz=(int)k;double d=Math.hypot(cx*16+8-at[0],cz*16+8-at[2]);
                if(d>FAR){view.sent.remove(k);continue;}if(d>NEAR)continue;
                var list=chunks.getOrDefault(k,List.of());if(Objects.equals(view.sent.get(k),list.hashCode()))continue;
                send.accept(player,sync(cx,cz,real.raw(k),list,groups));view.sent.put(k,list.hashCode());syncs++;}
        }
        if(!voices||phrases.isEmpty())return;var all=speakers.get();
        ToDoubleBiFunction<Object,Speaker> away=(player,s)->{double[] at=position.apply(player);return at==null||!heard.test(player,s)?Double.MAX_VALUE:Math.hypot(Math.hypot(at[0]-s.x(),at[2]-s.z()),at[1]-s.y());};
        long step=scenes.tick(all,away,players,(player,length)->{var view=views.get(player);if(view!=null)view.quietUntil=now+length;},send,volume,now,pauseMin,pauseMax);
        if(step>now&&step<next)next=step;var random=ThreadLocalRandom.current();var alive=new HashSet<String>();
        for(var s:all){alive.add(s.id());var near=new ArrayList<Object>();Object newcomer=null;boolean quiet=true;
            for(Object player:players){double[] at=position.apply(player);if(at==null||!heard.test(player,s))continue;double d=Math.hypot(Math.hypot(at[0]-s.x(),at[2]-s.z()),at[1]-s.y());if(d>distance*1.6)continue;
                near.add(player);var view=views.get(player);if(view.quietUntil>now)quiet=false;
                if(d<=greet&&s.trader()==null&&!s.base().startsWith("voice:")&&view.greeted.getOrDefault(s.id(),0L)<now)newcomer=player;}
            if(near.isEmpty()){nextTalk.remove(s.id());continue;}
            String pack=pack(s.trader(),s.base());
            if(newcomer!=null){views.get(newcomer).greeted.put(s.id(),now+300_000);if(random.nextInt(3)>0&&say(s,pack,"meet_hello",1,near,send,now,2500))greetings++;continue;}
            if(s.trader()!=null&&traderPoints&&points)continue; // traders with a sound point need no barks
            Long due=nextTalk.get(s.id());if(due==null){nextTalk.put(s.id(),now+random.nextLong(2000,pauseMax));continue;}
            if(now<due||!quiet||scenes.actor(s))continue;
            if(scenes.solo(s,near,away,(player,length)->views.get(player).quietUntil=now+length,send,volume)){nextTalk.put(s.id(),now+random.nextLong(pauseMin,pauseMax+1));barks++;continue;}if(say(s,pack,"idle",0,near,send,now,7000))barks++;
        }
        nextTalk.keySet().retainAll(alive);
    }
    void talk(Speaker s,Object player,BiConsumer<Object,byte[]> send,long now){
        scenes.interrupt(s,now+pauseMax);
        var view=views.get(player);if(!enabled||!voices||view==null||view.greeted.getOrDefault(s.id(),0L)>now)return;
        view.greeted.put(s.id(),now+30_000);if(say(s,pack(s.trader(),s.base()),"meet_hello",1,List.of(player),send,now,2500))greetings++;
    }
    /** Plays the given line of an NPC. */
    void line(Speaker s,Object player,String sound,long length,BiConsumer<Object,byte[]> send,long now){
        var view=views.get(player);if(!enabled||!voices||view==null||sound==null)return;last=sound;greetings++;
        scenes.interrupt(s,now+pauseMax);view.greeted.put(s.id(),now+30_000);view.quietUntil=now+length;nextTalk.put(s.id(),now+length+pauseMin);send.accept(player,bark(s.entity(),sound,volume,1));
    }
    private boolean say(Speaker s,String pack,String kind,int priority,List<Object> to,BiConsumer<Object,byte[]> send,long now,long length){
        var list=phrases.getOrDefault(pack+"/"+kind,List.of());if(list.isEmpty())return false;var random=ThreadLocalRandom.current();last=list.get(random.nextInt(list.size()));
        byte[] frame=bark(s.entity(),last,volume,priority);for(Object player:to){send.accept(player,frame);views.get(player).quietUntil=now+length;}
        nextTalk.put(s.id(),now+random.nextLong(pauseMin,pauseMax+1));return true;
    }
    Map<String,Object> status(){return Map.ofEntries(Map.entry("enabled",enabled),Map.entry("scenes",scenes.status()),Map.entry("groups",groups.size()),Map.entry("phrases",phrases.values().stream().mapToInt(List::size).sum()),Map.entry("pointChunks",chunks.size()),Map.entry("radios",radios.size()),Map.entry("radiosOnMap",real==null?-1:real.radios().size()),Map.entry("basesWithoutRadio",silent),Map.entry("mapChunks",real==null?-1:real.size()),Map.entry("voicedByMap",kept),Map.entry("syncs",syncs),Map.entry("barks",barks),Map.entry("greetings",greetings),Map.entry("last",last),Map.entry("error",error));}
}
