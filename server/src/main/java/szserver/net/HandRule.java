package szserver.net;

import java.util.UUID;
import java.util.function.IntFunction;
import java.util.function.IntPredicate;
import szserver.client.HandPackets;

/** The hand to change to when the client names the gun it uses. */
final class HandRule{
    /** The container of that gun, or -1 when nothing has to change. */
    static int follow(UUID gun,int hand,boolean holstered,IntFunction<UUID> equipped){
        for(int container:new int[]{HandPackets.PRIMARY,HandPackets.SECONDARY})
            if(gun.equals(equipped.apply(container)))return container==hand&&!holstered?-1:container;
        return -1;
    }
    /** The client fires, so it holds a gun: the container to change to, or -1. */
    static int shooting(int hand,boolean holstered,IntPredicate carried){
        if(hand==HandPackets.PRIMARY||hand==HandPackets.SECONDARY)return holstered?hand:-1;
        return carried.test(HandPackets.PRIMARY)?HandPackets.PRIMARY:carried.test(HandPackets.SECONDARY)?HandPackets.SECONDARY:-1;
    }
    private HandRule(){}
}
