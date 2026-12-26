package szserver.net;

import szserver.world.World.Vec;

/** Brings a player back who fell out of the world: to the last place where the player stood, else to the spawn point. */
final class FallRescue {
    static final double BOTTOM=-20;
    private Vec seen,firm;private long seenAt;
    /** The place to bring the player to, or null when all is well. Call it on every tick. */
    Vec check(Vec position,long now,Vec spawn){
        if(position.y()<BOTTOM){var back=firm==null?spawn:firm;firm=null;seen=null;return back;}
        if(seen!=null&&now-seenAt<1_000_000_000L)return null;
        if(seen!=null&&position.y()>0&&Math.abs(position.y()-seen.y())<.05)firm=position;
        seen=position;seenAt=now;return null;
    }
}
