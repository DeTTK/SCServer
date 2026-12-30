package szserver.world;

import java.util.*;
import szserver.net.Wire;

/** A signal cache next to a single native den box and an upright template. */
public final class RewardMapFixture {
    private RewardMapFixture(){}
    public static final UUID SIGNAL=new UUID(0,1),BOX=new UUID(0,2),SAFE=new UUID(0,3);
    private static LootMapIndex.Spot spot(UUID id,String asset,float x){
        byte[] record=Wire.bytes(out->{
            out.writeShort(1);out.writeInt(0);out.writeByte(4);out.writeInt(1);
            out.writeLong(id.getMostSignificantBits());out.writeLong(id.getLeastSignificantBits());
            for(float f:new float[]{1,0,0,0,1,0,0,0,1,x,0,0})out.writeFloat(f);
            out.writeByte(0);out.writeByte(0);out.writeByte(0);out.write(new byte[]{10,0,0,0,0,0,0,0});
        });
        return new LootMapIndex.Spot(id,asset,id.equals(SAFE)?"keys/lootable_safe":"personal_drop",x,0,0,0,0,"",false,"",record);
    }
    /** One hiding place that somebody had emptied when the map was captured. */
    public static LootMapIndex looted(){
        return new LootMapIndex(List.of(new LootMapIndex.Spot(BOX,"looting_tainiki_bag","lootable",2,0,2,0,0,"empty",true,"",new byte[0])));
    }
    /** Buried stashes at these x positions, ids 10, 11, ... */
    public static LootMapIndex buried(String preset,double... at){
        var spots=new java.util.ArrayList<LootMapIndex.Spot>();
        for(double x:at)spots.add(new LootMapIndex.Spot(new UUID(0,10+spots.size()),"base_prikop","mineable_object",(float)x,0,0,(int)Math.floor(x/16),0,"",false,preset,new byte[0]));
        spots.add(spot(BOX,"mob_lair_loot",400));return new LootMapIndex(spots);
    }
    public static LootMapIndex index(){
        return new LootMapIndex(List.of(spot(SIGNAL,"north_advanced_faction_signal",0),spot(BOX,"dog_lair_loot",2),spot(SAFE,"test_safe",1)));
    }
}
