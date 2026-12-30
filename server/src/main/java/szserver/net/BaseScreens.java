package szserver.net;

import com.google.gson.*;
import java.io.IOException;
import java.nio.file.Path;
import java.util.*;
import szserver.util.GameResources;

/**
 * Base screen (request PacketCFRequestOpenSettlement {UTF id}, answer PacketOpenSettlement) and traders on the PDA map
 * (PacketFCNpcSync). Bases come from assets/stalker/settlements.json, people from the living world. Same bytes in both clients.
 */
final class BaseScreens {
    static final int REQUEST=1560;
    /** Outside the range of entity ids, so a marker never follows an entity. */
    private static final int MARKER=1_900_000,PLAYER=2_000_000;private static final double RADIUS=150;
    private record Base(String id,String title,float[] centre,float[] rotation,float[] translation,List<BarterTreePackets.LevelPerks> perks){}
    private final Map<String,Base> bases=new LinkedHashMap<>();private String error="";private long shown,markers,unknown;

    BaseScreens(Path configs){
        try{
            JsonObject root=Economy.parseJson5(GameResources.readString(configs.resolve("assets/stalker/settlements.json"))).getAsJsonObject("settlements");
            for(var e:root.entrySet()){
                JsonObject o=e.getValue().getAsJsonObject();float[] centre=floats(o,"viewCenter",3);if(centre[0]==0&&centre[2]==0)continue; // no position
                var perks=new TreeMap<Integer,BarterTreePackets.LevelPerks>();
                if(o.has("levels")&&o.get("levels").isJsonObject())for(var l:o.getAsJsonObject("levels").entrySet()){
                    int level=Integer.parseInt(l.getKey());JsonObject row=l.getValue().getAsJsonObject();var list=new ArrayList<BarterTreePackets.Perk>();
                    if(row.has("perks"))for(var p:row.getAsJsonArray("perks")){var a=p.getAsJsonArray();if(a.size()>=3)list.add(new BarterTreePackets.Perk(BarterTreePackets.Text.key(a.get(1).getAsString()),a.get(0).getAsString(),a.get(2).getAsString()));}
                    perks.put(level,new BarterTreePackets.LevelPerks(null,row.has("unlocalizedDesc")?BarterTreePackets.Text.key(row.get("unlocalizedDesc").getAsString()):null,level-1,List.copyOf(list)));
                }
                bases.put(e.getKey(),new Base(e.getKey(),o.has("unlocalizedTitle")?o.get("unlocalizedTitle").getAsString():"settlement.id."+e.getKey()+".title",centre,floats(o,"cameraRotation",2),floats(o,"cameraTranslation",3),List.copyOf(perks.values())));
            }
        }catch(IOException|RuntimeException unreadable){error=unreadable.getClass().getSimpleName()+": "+unreadable.getMessage();}
    }
    private static float[] floats(JsonObject o,String key,int n){float[] v=new float[n];if(o.has(key)){var a=o.getAsJsonArray(key);for(int i=0;i<n&&i<a.size();i++)v[i]=a.get(i).getAsFloat();}return v;}
    /** Faction id of a base (client texts cnps.faction.<id>.name), plain stalker elsewhere. */
    String faction(double x,double z){String id=at(x,z);return id==null?"stalkery":faction(id);}
    /** Id of the base at a place, or null. */
    String at(double x,double z){
        Base near=null;double best=RADIUS;for(var b:bases.values()){double d=Math.hypot(x-b.centre()[0],z-b.centre()[2]);if(d<best){best=d;near=b;}}
        return near==null?null:near.id();
    }
    static final String NEUTRAL="frendli";
    /** Text of cnps.faction.<id>.name; the client shows the profile's DisplayFaction as is. */
    static String factionTitle(String faction){return switch(faction){
        case NEUTRAL->"Нейтрал";
        case "settlement_bandits_lodochnaya","settlement_bandits_foton2"->"Бандит";
        case "settlement_rostok","settlement_wnorth","settlement_sever"->"Нейтральный";
        case "settlement_merc"->"Наемник";case "settlement_duty"->"«Рубежник»";case "settlement_freedom"->"«Зорька»";case "settlement_covenant"->"«Заветовец»";
        default->"Сталкер";};}
    static String faction(String settlement){return switch(settlement){
        case "csky","garage"->"settlement_stalkers_"+settlement;case "lodochnaya","foton2"->"settlement_bandits_"+settlement;
        case "rostok","wnorth","sever","merc","duty","freedom","covenant"->"settlement_"+settlement;default->"stalkery";};}
    /** Icon id of the client's map atlas. */
    static String icon(String trader){var service=Services.of(trader);if(service!=null)return service.icon;return trader.startsWith("supplier_")?"supplier":trader.startsWith("buyer_")?"trader":trader.startsWith("signal_")?"trader_signal":"barter";}

    /** Body of PacketOpenSettlement, or null for an unknown base. inside = the player is in that base. */
    byte[] screen(String id,List<LivingWorld.TraderSpot> traders,double[] player,java.util.function.Predicate<String> barters,Reputation.Base standing,int points)throws IOException{
        Base b=bases.get(id);if(b==null){unknown++;return null;}var people=new ArrayList<BarterTreePackets.Npc>();
        for(var t:traders){
            if(Math.hypot(t.at().x()-b.centre()[0],t.at().z()-b.centre()[2])>RADIUS)continue;
            people.add(new BarterTreePackets.Npc((float)t.at().x(),(float)t.at().y(),(float)t.at().z(),t.name(),Services.role(t.trader()),icon(t.trader()),true,0,null,barters.test(t.trader()),t.trader()));
        }
        boolean inside=Math.hypot(player[0]-b.centre()[0],player[2]-b.centre()[2])<=RADIUS;shown++;
        return BarterTreePackets.settlementScreen(new BarterTreePackets.Settlement(id,BarterTreePackets.Text.key(b.title()),standing==null?0:Reputation.levelAt(standing,points)-1,inside,b.centre(),b.rotation(),b.translation(),points,people,standing==null?b.perks():levels(b,standing)),null);
    }
    /** The window reads the list by level, from level 1 on: name, text, points the level starts at, perks. */
    private static List<BarterTreePackets.LevelPerks> levels(Base b,Reputation.Base standing){
        var out=new ArrayList<BarterTreePackets.LevelPerks>();
        for(int i=0;i<standing.max();i++){int n=i;var row=b.perks().stream().filter(l->l.level()==n).findFirst().orElse(null);
            out.add(new BarterTreePackets.LevelPerks(BarterTreePackets.Text.key(Reputation.levelKey(standing,i+1)),row==null||row.desc()==null?new BarterTreePackets.Text("",false):row.desc(),standing.levels()[i],row==null?List.of():row.perks()));}
        return out;
    }
    /** Body of PacketFCNpcSync with every trader; the last flag clears the client's table first. */
    byte[] markers(List<LivingWorld.TraderSpot> traders,java.util.function.Predicate<String> barters){
        markers++;
        return Wire.bytes(o->{
            o.writeInt(traders.size());int n=0;
            for(var t:traders){
                boolean barter=barters.test(t.trader());
                o.writeInt(MARKER+n++);o.writeBoolean(false);o.writeUTF(Services.role(t.trader()));o.writeFloat((float)t.at().x());o.writeFloat((float)t.at().y());o.writeFloat((float)t.at().z());
                o.writeBoolean(false);o.writeUTF(icon(t.trader()));o.writeUTF(t.name());o.writeInt(0);o.writeBoolean(barter);o.writeBoolean(!barter);if(barter)o.writeUTF(BarterTreePackets.DEFAULT_TREE);
            }
            o.writeBoolean(true);
        });
    }
    record PlayerMarker(int entity,String name,String faction,int x,int y,int z){}
    /** Other players in the same table, with the sign of their faction. Nothing is cleared. */
    static byte[] players(List<PlayerMarker> players){
        return Wire.bytes(o->{
            o.writeInt(players.size());
            for(var p:players){
                o.writeInt(PLAYER+p.entity());o.writeBoolean(true);o.writeFloat(p.x());o.writeFloat(p.y());o.writeFloat(p.z());
                o.writeBoolean(false);o.writeUTF(p.faction().equals("covenant")?"zavet":p.faction());o.writeUTF(p.name());o.writeInt(0);o.writeBoolean(false);o.writeBoolean(true);
            }
            o.writeBoolean(false);
        });
    }
    Map<String,Object> metrics(){return Map.of("bases",bases.size(),"shown",shown,"unknown",unknown,"markerPackets",markers,"error",error);}
    Set<String> ids(){return bases.keySet();}
}
