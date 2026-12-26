package szserver.net;

import com.google.gson.*;import java.nio.file.*;import java.util.*;import szserver.util.GameResources;import szserver.world.World;

/** First choice of a faction. The client reopens the window until the server closes it. */
final class FactionChoice {
    static final String OPEN_CLASS="839697581",CLOSE_CLASS="146749740";
    static final Set<String> SIDES=Set.of("stalker","bandit");
    /** PacketFCOpenFactionSelectionGui {nullable UTF; bool choose faction; bool choose subfaction}. */
    static byte[] open(){return Wire.dynamic(OPEN_CLASS,Wire.bytes(o->{o.writeBoolean(true);o.writeBoolean(true);o.writeBoolean(false);}));}
    static byte[] close(){return Wire.dynamic(CLOSE_CLASS,new byte[0]);}

    private final Map<String,World.Vec> starts=new HashMap<>();
    /** Start places: allianceSelectionActions[].positionOnSelection in bundle/alliances.json. */
    FactionChoice(Path configs){
        try{for(var e:Economy.parseJson5(GameResources.readString(configs.resolve("assets/bundle/alliances.json"))).getAsJsonArray("alliances")){
            var o=e.getAsJsonObject();if(!o.has("selection_config")||!o.getAsJsonObject("selection_config").has("allianceSelectionActions"))continue;
            for(var a:o.getAsJsonObject("selection_config").getAsJsonArray("allianceSelectionActions")){var place=a.getAsJsonObject().getAsJsonObject("positionOnSelection");if(place==null)continue;
                var p=place.getAsJsonArray("pos");starts.putIfAbsent(o.get("id").getAsString(),new World.Vec(p.get(0).getAsDouble(),p.get(1).getAsDouble(),p.get(2).getAsDouble()));}}}
        catch(Exception missing){System.err.println("[factions] start places: "+missing);}
    }
    World.Vec start(String faction){return starts.get(Factions.nativeName(faction));}
    Map<String,World.Vec> starts(){return Map.copyOf(starts);}
}
