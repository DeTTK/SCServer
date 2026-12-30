package szserver.client;

import szserver.inventory.Inventory;
import szserver.net.Wire;
import java.io.IOException;

/** Native 729345514 contains a nullable stock inventory address. */
public final class BarricadePlacementPackets {
    public static final int ID=976;
    public static final String TYPE="729345514";
    private BarricadePlacementPackets(){}

    /** Resolve the placed scene asset from the held item's XEON factory declaration. */
    public static String placementAsset(String type, com.google.gson.JsonObject config){
        String key=switch(type){
            case "game_object" -> "object_id";
            case "tournament_camp_item","tournament_halt_item" -> "game_object";
            default -> null;
        };
        var field=key==null?null:config.get(key);
        if(field==null||!field.isJsonPrimitive()||!field.getAsJsonPrimitive().isString())return null;
        String asset=field.getAsString();
        return asset.isBlank()?null:asset;
    }

    public static boolean supportsPlacement(com.google.gson.JsonObject config){
        if(!config.has("place_policy"))return false;
        String policy=config.get("place_policy").getAsString();
        if("claymore".equals(policy))return burner(config)||config.has("behaviour")&&"claymore".equals(config.get("behaviour").getAsString());
        if ("tournament_camp".equals(policy) || "tournament_halt".equals(policy))
            return config.has("behaviour") && policy.equals(config.get("behaviour").getAsString());
        return "fortification".equals(policy)||"tournament_fortification".equals(policy);
    }

    /** The burner of the snowstorm: placed like a mine, warms for a while and is gone. */
    public static boolean burner(com.google.gson.JsonObject config){
        return config.has("burn_time_sec")&&config.has("behaviour")&&"effect_area".equals(config.get("behaviour").getAsString());
    }

    /** Column-major matrix from the original placement factory, 1147325029.short. */
    public static float[] transform(float x,float y,float z,double playerYaw,com.google.gson.JsonObject config){
        double offset=config.has("additional_place_yaw")?config.get("additional_place_yaw").getAsDouble():0;
        double angle=Math.toRadians(-(playerYaw+offset));
        float cos=(float)Math.cos(angle),sin=(float)Math.sin(angle);
        return new float[]{cos,0,-sin,0,0,1,0,0,sin,0,cos,0,x,y,z,1};
    }

    public static Inventory.Address read(byte[] body)throws IOException{
        if(body.length!=5||body[0]!=1)throw new IOException("scene_placement_address");
        var in=Wire.input(body);
        in.readUnsignedByte();
        return new Inventory.Address(in.readUnsignedByte(),in.readUnsignedByte(),in.readUnsignedShort());
    }
}
