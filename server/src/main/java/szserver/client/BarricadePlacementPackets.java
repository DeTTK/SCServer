package szserver.client;

import szserver.inventory.Inventory;
import szserver.net.Wire;
import java.io.IOException;

/** Native 729345514 contains a nullable stock inventory address. */
public final class BarricadePlacementPackets {
    public static final int ID=976;
    public static final String TYPE="729345514";
    private BarricadePlacementPackets(){}

    public static boolean supportsPolicy(String policy){
        return "fortification".equals(policy)||"tournament_fortification".equals(policy);
    }

    public static Inventory.Address read(byte[] body)throws IOException{
        if(body.length!=5||body[0]!=1)throw new IOException("scene_placement_address");
        var in=Wire.input(body);
        in.readUnsignedByte();
        return new Inventory.Address(in.readUnsignedByte(),in.readUnsignedByte(),in.readUnsignedShort());
    }
}
