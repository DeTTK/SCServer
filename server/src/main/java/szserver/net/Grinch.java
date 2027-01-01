package szserver.net;

import java.util.*;
import java.util.random.RandomGenerator;
import szserver.world.World;

/**
 * The gift thief of the New Year event: one at a time on the dump and one at the forge, 10 to 30 minutes at a place, then up to
 * 15 minutes until he shows up at the next one. He takes gifts for clothes and stickers (barters/grinch.json).
 */
final class Grinch {
    static final String NAME="Похититель подарков",TRADER="grinch";
    private static final long MINUTE=60_000;
    /** Places of one location and where he is now: -1 = on the way. */
    private static final class Round{final String name;final int first,count;int at=-1,last=-1;long until;Round(String name,int first,int count){this.name=name;this.first=first;this.count=count;}}
    private static final double[][] DUMP={{-4257.5,74,2218.5},{-3862.5,79,2188.5},{-4329.5,73,2497.5},{-3950.5,87,2620.5}},
        FORGE={{-9175.5,104,1955.5},{-8529.5,97,1976.5},{-8791.5,94,2278.5},{-9086.5,88,2598.5},{-8482.5,80,2641.5}};
    final List<LivingWorld.TraderSpot> spots=new ArrayList<>();private final List<Round> rounds=new ArrayList<>();private final RandomGenerator random;

    Grinch(RandomGenerator random){this.random=random;round("Свалка техники",DUMP);round("Кузня-11",FORGE);}
    private void round(String name,double[][] places){
        rounds.add(new Round(name,spots.size(),places.length));
        for(var p:places)spots.add(new LivingWorld.TraderSpot(NAME,TRADER,new World.Vec(p[0],p[1],p[2]),"relaxed",25141,0,null,null,"players_newyear5"));
    }
    void tick(long now){for(var r:rounds)if(now>=r.until)move(r,now);}
    private void move(Round r,long now){
        if(r.at>=0&&r.until>0){r.last=r.at;r.at=-1;r.until=now+(long)(random.nextDouble()*15*MINUTE);if(r.until>now)return;}
        int next=random.nextInt(r.count);if(next==r.last)next=(next+1+random.nextInt(r.count-1))%r.count;
        r.at=next;r.until=now+(long)((10+random.nextDouble()*20)*MINUTE);
    }
    /** He leaves everywhere and shows up at the next place at once. */
    void next(long now){for(var r:rounds){r.last=r.at>=0?r.at:r.last;r.at=-1;r.until=0;move(r,now);}}
    boolean here(int spot){for(var r:rounds)if(r.at>=0&&r.first+r.at==spot)return true;return false;}
    List<String> describe(long now){
        var out=new ArrayList<String>();for(var r:rounds){long left=Math.max(0,(r.until-now+MINUTE-1)/MINUTE);var at=r.at<0?null:spots.get(r.first+r.at).at();
            out.add(r.name+": "+(at==null?"в пути, ещё до "+left+" мин":"/tp "+Math.round(at.x())+" "+Math.round(at.y())+" "+Math.round(at.z())+" , ещё "+left+" мин"));}
        return out;
    }
}
