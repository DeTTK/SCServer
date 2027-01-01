package szserver.net;

import com.google.gson.*;
import java.nio.file.Path;
import java.util.*;
import java.util.function.*;
import szserver.net.CrucialWire.Text;
import szserver.util.GameResources;

/**
 * Shows the living world to the player: markers for active dens on the PDA map, the event panel with the kill count
 * inside a den, and the safe-zone banner at a base.
 */
final class WorldEvents {
    /** hostile = false: friendly camp without goal and counter. fight: somebody fights there now. panel = own event panel for a player at this place. */
    record Site(String id,double x,double y,double z,String type,boolean hostile,int killed,int total,boolean fight,Function<szserver.world.World.Vec,WorldEventPackets.Panel> panel){
        Site(String id,double x,double y,double z,String type,boolean hostile,int killed,int total,boolean fight){this(id,x,y,z,type,hostile,killed,total,fight,null);}
        UUID uuid(){return UUID.nameUUIDFromBytes(("den:"+id).getBytes(java.nio.charset.StandardCharsets.UTF_8));}
    }
    /** Text key of the base at this point, null outside the bases. */
    String base(double x,double z){for(var zone:zones)if(zone.contains(x,z))return zone.title();return null;}
    private record Zone(String id,String base,String title,String owner,double[] xs,double[] zs,double cx,double cz,double radius){
        boolean contains(double x,double z){
            if(xs==null)return Math.hypot(x-cx,z-cz)<=radius;boolean in=false;
            for(int i=0,j=xs.length-1;i<xs.length;j=i++)if((zs[i]>z)!=(zs[j]>z)&&x<(xs[j]-xs[i])*(z-zs[i])/(zs[j]-zs[i])+xs[i])in=!in;return in;
        }
    }
    private static final class View{final Map<UUID,WorldEventPackets.Marker> shown=new HashMap<>();String panel="";String zone="";double x,z;Boolean base;long baseAt;}
    private static final String GOAL="we.abstract_camp_mutant.goal";
    /** Colour of the client's text for waypoint_event_mutant. */
    private static final int HOSTILE=0xA54542,STORM=0x4FC3E8;
    /** Distance in blocks up to which the client shows a den. */
    static int range(String type){return type.startsWith("storm:")?450:type.equals("krovosos")?450:300;}
    /** Markers of a neighbouring location are sent from this distance; must be larger than every range. */
    private static final double SIGHT=500;
    /** Safe-zone polygon -> base whose name is shown. */
    private static final Map<String,String> AREA_BASE=Map.ofEntries(Map.entry("ataman_stalker","csky"),Map.entry("boat_station_bandit","lodochnaya"),Map.entry("atp_stalker","garage"),Map.entry("foton_bandit","foton2"),
        Map.entry("savezone_td","td"),Map.entry("savezone_agro","agro"),Map.entry("bar_stalker","rostok"),Map.entry("bar_bandit","rostok"));
    private final Map<Object,View> views=new IdentityHashMap<>();private final List<Zone> zones=new ArrayList<>();private final WorldLoot loot;private final Map<String,WorldEventPackets.Marker> cache=new HashMap<>();
    private long next,markers,removed,panels,banners;private String error="";boolean enabled=true;

    WorldEvents(Path configs,WorldLoot loot){
        this.loot=loot;
        try{
            for(var e:Economy.parseJson5(GameResources.readString(configs.resolve("assets/stalker/protected_areas.json"))).getAsJsonArray("areas")){
                var o=e.getAsJsonObject();var p=o.getAsJsonArray("polygon");double[] xs=new double[p.size()],zs=new double[p.size()];
                for(int i=0;i<xs.length;i++){xs[i]=p.get(i).getAsJsonArray().get(0).getAsDouble();zs[i]=p.get(i).getAsJsonArray().get(1).getAsDouble();}
                String id=o.get("id").getAsString(),owner=o.getAsJsonArray("rules").get(0).getAsJsonObject().get("alliance_id").getAsString(),base=AREA_BASE.get(id);if(base==null)base=owner;
                zones.add(new Zone(id,base,"settlement.id."+base+".title",owner,xs,zs,0,0,0));
            }
            for(var e:Economy.parseJson5(GameResources.readString(configs.resolve("assets/stalker/settlements.json"))).getAsJsonObject("settlements").entrySet()){ // base copies outside the open map have no polygon
                var o=e.getValue().getAsJsonObject();if(!o.has("viewCenter"))continue;var c=o.getAsJsonArray("viewCenter");double x=c.get(0).getAsDouble(),z=c.get(2).getAsDouble();if(x==0&&z==0)continue;
                String owner=o.has("allianceId")&&!o.get("allianceId").isJsonNull()?o.get("allianceId").getAsString():"all";
                zones.add(new Zone("base:"+e.getKey(),e.getKey(),o.has("unlocalizedTitle")?o.get("unlocalizedTitle").getAsString():"settlement.id."+e.getKey()+".title",ZoneBannerPackets.OWNERS.contains(owner)?owner:"all",null,null,x,z,70));
            }
        }catch(Exception unreadable){error=unreadable.getClass().getSimpleName()+": "+unreadable.getMessage();}
    }
    /** WorldCamps type -> client text and icon. */
    private static final Map<String,String> FACTION=Map.of("stalkers","stalker","bandits","bandit","merc","mercenary","monolith","monolit");
    private static final Map<String,String[]> STORMS=Map.of("storm:zombie",new String[]{"pda.waypoint.we.abstract_camp_zombie.title","zombies","we.abstract_camp_mutant.goal"},"storm:boss",new String[]{"pda.waypoint.we.ny24_strong_mob.title","boss_mutant_1","we.abstract_camp_mutant.goal"},
        "storm:rescue",new String[]{"pda.waypoint.we.ny25_rescue.title","rescue","we.abstract_rescue_ny25.goal"},"storm:heater",new String[]{"pda.waypoint.we.ny25_rescue_extractor.title","thermal_station","we.ny25_rescue_extractor.goal"},"storm:ice",new String[]{"pda.waypoint.we.ny_flex_node_electra.title","crystal","we.flex_node.goal"});
    static String title(String type){if(STORMS.containsKey(type))return STORMS.get(type)[0];if(!type.startsWith("fighter:"))return den(type);
        String[] t=type.split(":",3);String side=FACTION.getOrDefault(t[1],t[1]),post=t[2],brief=switch(t[1]){case "merc"->"merc";case "covenant"->"coven";default->t[1];};
        return "pda.waypoint.we."+(t[1].equals("monolith")?post.equals("base")?"shopot_base":"shopot_camp":switch(post){case "sniper"->"sniper_"+side;case "sapper"->"sapper_"+side;case "force"->"force_group_"+side;case "lab"->"science_camp_"+side;
            case "outpost"->"north_house_"+brief;case "officer"->"officer_"+t[1];case "arthunters"->"art_hunters";case "large"->"abstract_camp_"+side+"_large";default->"abstract_camp_"+side;})+".title";}
    /** Does the waypoint text of a reward box suit this den? Boxes of the map are named after their own event. */
    static boolean named(String box,WorldCamps.Den den){
        if(box.isEmpty()||den.kind()==WorldCamps.Kind.MUTANT)return true;if(den.kind()==WorldCamps.Kind.ZOMBIE)return box.contains("zombie");
        String side=FACTION.getOrDefault(den.species(),den.species());return box.contains(side)||switch(den.species()){case "monolith"->box.contains("shopot");case "merc"->box.contains("_merc");case "covenant"->box.contains("_coven");case "zivcas"->box.contains("art_hunters")||box.contains("field_lab");default->false;};
    }
    private static String den(String type){return "pda.waypoint.we.abstract_camp_"+switch(type){case "ZOMBIE"->"zombie";case "STALKER"->"stalker";default->type;}+".title";}
    private static String icon(String type){return STORMS.containsKey(type)?STORMS.get(type)[1]:type.startsWith("fighter:")?switch(type.split(":")[1]){case "bandits"->"camp_bandits";case "stalkers"->"camp_stalkers";case "military"->"camp_military";default->"camp";}:switch(type){case "ZOMBIE"->"zombies";case "STALKER"->"camp_stalkers";case "krovosos"->"krovosos";default->"mutant";};}
    /** (player, location key) -> base that profits, or null; (player, base) -> banner with the reputation bar, or null. */
    BiFunction<Object,String,String> credit=(player,location)->null;BiFunction<Object,String,byte[]> standing=(player,base)->null;
    /** (player, faction) -> friends: their camp has no goal. */
    BiPredicate<Object,String> friend=(player,faction)->false;
    private static String goal(String type){return STORMS.containsKey(type)?STORMS.get(type)[2]:type.startsWith("fighter:")?"we.abstract_camp_human.goal":GOAL;}
    private Site seen(Site s,Object viewer){return !s.type().startsWith("fighter:")||!friend.test(viewer,s.type().split(":")[1])?s:new Site(s.id(),s.x(),s.y(),s.z(),s.type(),false,s.killed(),s.total(),s.fight(),s.panel());}
    private WorldEventPackets.Marker marker(Site s,Object viewer){
        String base=s.hostile()&&loot!=null?credit.apply(viewer,loot.locationKey(s.x(),s.z())):null;
        return cache.computeIfAbsent(s.id()+":"+s.type()+":"+s.fight()+":"+s.hostile()+":"+base,k->{
            String at=loot==null?null:loot.locationKey(s.x(),s.z());var rewards=!s.hostile()||loot==null?List.<Integer>of():loot.rewards(s.x(),s.z(),s.type().equals("ZOMBIE")||s.type().equals("storm:zombie")||s.type().startsWith("fighter:")?"npc":"mob",4);
            return new WorldEventPackets.Marker(s.uuid(),s.x(),s.y(),s.z(),icon(s.type()),s.type().startsWith("storm:")?STORM:s.hostile()?HOSTILE:0xFFFFFF,0xFFFFFF,s.type().equals("storm:ice")?StormEvents.AREA:0,s.type().startsWith("storm:")?STORM:0xFFFFFF,Text.key(title(s.type())),null,range(s.type()),s.hostile(),s.fight(),rewards,s.hostile()?Text.key(goal(s.type())):null,s.hostile()&&at!=null?WorldLoot.label(at):-1,base==null?null:Text.key("settlement.id."+base+".title"));
        });
    }
    private final Map<String,String> siteZones=new HashMap<>();
    /** Markers of the own location and those in sight behind its border. */
    private boolean concerns(Site s,double[] p,String here){
        if(loot==null||Math.hypot(s.x()-p[0],s.z()-p[2])<=SIGHT)return true;
        return here!=null&&here.equals(siteZones.computeIfAbsent(s.id(),k->Objects.toString(loot.locationName(s.x(),s.z()),"")));
    }
    /** One frame of every kind, for the self-check. */
    List<byte[]> samples(){
        var site=new Site("check",1,2,3,"dog",true,1,4,true);var with=new WorldEventPackets.Marker(site.uuid(),1,2,3,"mutant",0xFFFFFF,0xFFFFFF,0,0xFFFFFF,Text.key(title("dog")),null,150,true,false,List.of(1),Text.key(GOAL),2,Text.key("settlement.id.csky.title"));
        return List.of(WorldEventPackets.clearMarkers(),WorldEventPackets.marker(with),WorldEventPackets.removeMarker(site.uuid()),panel(site),WorldEventPackets.clearStatus(),WorldEventPackets.enemyMark(5,1_800_000_000_250L),ZoneBannerPackets.camp(Text.key("settlement.id.rostok.title"),"all"),
            ZoneBannerPackets.settlement(Text.key("settlement.id.rostok.title"),Text.key("cnps.faction.settlement_rostok.relation.0"),"all",0,10,100),
            ZoneBannerPackets.progress(Text.key("settlement.id.rostok.title"),10,45,Text.key("cnps.faction.settlement_rostok.relation.0"),0,Text.key("cnps.faction.settlement_rostok.relation.1"),50,true,300),
            LootPackets.open(BarterTreePackets.Text.key("go.personal_drop_case.name"),LootPackets.COLUMNS,3,LootPackets.WINDOW,1_800_000_000_000L));
    }
    private static byte[] panel(Site s,WorldEventPackets.Panel own){return own==null?panel(s):WorldEventPackets.panel(s.uuid(),s.id(),own);}
    private static byte[] panel(Site s){return WorldEventPackets.panel(s.uuid(),s.id(),WorldEventPackets.Panel.wave(Text.key(title(s.type())),Text.key(goal(s.type())),s.killed(),s.total(),null));}

    /** Inside a base there is nothing to fight, so no camps are shown there. */
    boolean sheltered(double x,double z){
        for(var zone:zones)if(zone.id().startsWith("base:")&&zone.contains(x,z))return true;return false;
    }
    private byte[] greenZones;
    private byte[] greenZones(){
        if(greenZones==null){var all=new ArrayList<GreenZone.Area>();for(var z:zones)all.add(z.xs()==null?GreenZone.Area.circle(z.id(),z.cx(),z.cz(),z.radius()):new GreenZone.Area(z.id(),z.xs(),z.zs()));greenZones=GreenZone.regions(all);}
        return greenZones;
    }
    /** (player, inside a base): the client offers the storage and "delete" only there. */
    BiConsumer<Object,Boolean> base=(player,inside)->{};
    void left(Object viewer){views.remove(viewer);}
    void tick(Collection<?> players,Function<Object,double[]> position,Supplier<List<Site>> sites,double radius,BiConsumer<Object,byte[]> send,long now){
        if(!enabled||now<next)return;next=now+1000;views.keySet().removeIf(v->!players.contains(v));if(players.isEmpty())return;var all=sites.get();
        for(Object viewer:players){
            double[] p=position.apply(viewer);if(p==null)continue;var view=views.get(viewer);
            if(view==null||Math.hypot(p[0]-view.x,p[2]-view.z)>300){ // joined or changed location: the client starts over
                String zone=view==null?"":view.zone;view=new View();view.zone=zone;views.put(viewer,view);send.accept(viewer,WorldEventPackets.clearMarkers());send.accept(viewer,WorldEventPackets.clearStatus());send.accept(viewer,greenZones());
            }
            view.x=p[0];view.z=p[2];var gone=new HashSet<>(view.shown.keySet());Site here=null;double best=radius;
            String location=loot==null?null:loot.locationName(p[0],p[2]);
            for(var site:sheltered(p[0],p[2])?List.<Site>of():all){if(!concerns(site,p,location))continue;var s=seen(site,viewer);
                gone.remove(s.uuid());var m=marker(s,viewer);if(!m.equals(view.shown.put(s.uuid(),m))){markers++;send.accept(viewer,WorldEventPackets.marker(m));}
                double d=Math.hypot(s.x()-p[0],s.z()-p[2]);if(s.hostile()&&(s.total()>0||s.panel()!=null)&&d<best&&Math.abs(s.y()-p[1])<=40){best=d;here=s;}
            }
            for(UUID id:gone){view.shown.remove(id);removed++;send.accept(viewer,WorldEventPackets.removeMarker(id));}
            var own=here==null||here.panel()==null?null:here.panel().apply(new szserver.world.World.Vec(p[0],p[1],p[2]));
            String state=here==null?"":here.id()+":"+(own!=null?own:here.killed()+"/"+here.total());
            if(!state.equals(view.panel)){view.panel=state;panels++;send.accept(viewer,here==null?WorldEventPackets.clearStatus():panel(here,own));}
            Zone in=null;for(var z:zones)if(z.contains(p[0],p[2])){in=z;break;}
            boolean inside=in!=null;if(view.base==null||view.base!=inside||now>=view.baseAt){view.base=inside;view.baseAt=now+15_000;base.accept(viewer,inside);}
            String zone=in==null?"":in.title();if(!zone.equals(view.zone)){view.zone=zone;if(in!=null){banners++;byte[] banner=standing.apply(viewer,in.base());send.accept(viewer,banner!=null?banner:ZoneBannerPackets.camp(Text.key(in.title()),in.owner()));}}
        }
    }
    void disable(String why){enabled=false;error=why;}
    Map<String,Object> status(){return Map.of("enabled",enabled,"zones",zones.size(),"markers",markers,"removed",removed,"panels",panels,"banners",banners,"error",error);}
}
