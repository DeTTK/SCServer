package szserver.world;

import java.util.*;

/** Stable attack positions. Only steer the native mover, never change an actor's position. */
final class MeleeApproach {
    Slot slot;
    private World.Vec blockedAt;
    private int blocked;
    private long checkedUntil;

    // Avoid a cliff or wall for this target position. Recheck when the target moves.
    boolean check(long tick){return slot!=null&&slot.index()<8&&tick>=checkedUntil;}
    void checked(World.Vec player,long tick,boolean clear){
        checkedUntil=tick+5;
        if(!clear){blockedAt=player;blocked|=1<<slot.index();}
    }
    private int blocked(World.Vec target){
        if(blockedAt!=null&&(Math.hypot(target.x()-blockedAt.x(),target.z()-blockedAt.z())>.5||Math.abs(target.y()-blockedAt.y())>.5)){
            blocked=0;blockedAt=null;checkedUntil=0;
        }
        return blocked;
    }
    record Slot(int index,double dx,double dz,double radius){
        World.Vec around(World.Vec p){return new World.Vec(p.x()+dx,p.y(),p.z()+dz);}
    }

    private static Slot inner(int index,double radius){double direction=index*Math.PI/4;return new Slot(index,Math.cos(direction)*radius,Math.sin(direction)*radius,radius);}

    static void assign(List<World.Entity> actors,Map<UUID,World.Vec> players){
        Map<UUID,List<World.Entity>> groups=null;
        for(var e:actors){
            if(e.melee==null)continue;
            if(e.follow==null||e.health<=0){e.melee=null;continue;}
            if(!players.containsKey(e.follow.character())){e.melee.slot=null;continue;}
            if(groups==null)groups=new HashMap<>();
            groups.computeIfAbsent(e.follow.character(),id->new ArrayList<>()).add(e);
        }
        if(groups==null)return;
        for(var group:groups.entrySet()){
            var members=group.getValue();
            if(members.size()==1){members.get(0).melee.slot=null;continue;}
            var player=players.get(group.getKey());
            int blocked=0;
            for(var e:members)blocked|=e.melee.blocked(player);
            var used=BitSet.valueOf(new long[]{blocked});
            // Who already stands and strikes keeps the position nearest to its place.
            for(var e:members)if(e.holding&&Math.hypot(e.x-player.x(),e.z-player.z())<=e.follow.distance()+.5){
                int index=(int)Math.round(Math.atan2(e.z-player.z(),e.x-player.x())*4/Math.PI)&7;
                if(e.melee.slot!=null&&e.melee.slot.index()==index||used.get(index))continue;
                for(var other:members)if(other!=e&&other.melee.slot!=null&&other.melee.slot.index()==index&&!other.holding)other.melee.slot=null;
                if(members.stream().noneMatch(o->o!=e&&o.melee.slot!=null&&o.melee.slot.index()==index)){e.melee.slot=inner(index,e.follow.distance()-.25);e.melee.checkedUntil=0;}
            }
            // Retain occupied inner positions when members leave. Waiting attackers
            // can then step forward without reshuffling everyone on each movement.
            for(var e:members)if(e.melee.slot!=null){
                int index=e.melee.slot.index();
                if(index>=8||used.get(index))e.melee.slot=null;
                else used.set(index);
            }
            for(var e:members)if(e.melee.slot==null){
                int start=0,capacity=8;double radius=e.follow.distance()-.25;
                while(used.nextClearBit(start)>=start+capacity){start+=capacity;capacity+=6;radius+=1;}
                double angle=Math.atan2(e.z-player.z(),e.x-player.x());
                int best=-1;double distance=Double.MAX_VALUE;
                for(int i=0;i<capacity;i++){
                    if(used.get(start+i))continue;
                    double delta=Math.abs(Math.IEEEremainder(i*Math.PI*2/capacity-angle,Math.PI*2));
                    if(delta<distance){best=i;distance=delta;}
                }
                double direction=best*Math.PI*2/capacity;
                e.melee.slot=new Slot(start+best,Math.cos(direction)*radius,Math.sin(direction)*radius,radius);
                e.melee.checkedUntil=0;
                used.set(start+best);
            }
        }
    }
}
