package szserver.net;

import szserver.world.World;
import java.util.*;

/** Mini-game attack timing. Native controllers still own movement and body geometry. */
public final class HordeCombat {
    public static final MeleeProfile ATTACK=new MeleeProfile(.35,1.2,1.9,Math.PI,12,0);
    /** Living world. Seconds between two bites = length of the attack animation in the game files. The damage is our choice:
        the order follows mobScoreFactors of the game's own events, rats and bloodsuckers bite harder than there. */
    private static final MeleeProfile ZOMBIE=bite(1.2,20);
    private static final Map<String,MeleeProfile> BITES=Map.of("tushkan",bite(1.4,18),"dog",bite(1.2,20),"flesh",bite(1.75,28),
        "snork",bite(1.55,32),"boar",bite(2,42),"krovosos",bite(2.3,65));
    private static MeleeProfile bite(double seconds,float damage){return new MeleeProfile(ATTACK.delay(),seconds,ATTACK.reach(),ATTACK.angle(),damage,0);}
    static MeleeProfile bite(String actor){var mob=szserver.client.MobVisuals.species(actor);return mob==null?ZOMBIE:BITES.get(mob.key());}
    public MeleeProfile profile(String actor){return horde?ATTACK:bite(actor);}
    public record Target(UUID id,World.Vec position,int locomotion,long life){}
    public record Strike(World.View actor,Target target,long sequence){}
    private record Key(String id,long incarnation){}
    private static final class State {long ready,next,sequence;int swing;long life;UUID target;}
    private final Map<Key,State> states=new HashMap<>();private long swings,strikes;
    private final java.util.function.Predicate<String> owns;private final boolean horde;
    public HordeCombat(){owns=ZombieHorde::owns;horde=true;}
    /** Also used by LivingWorld for its hostile actors. */
    public HordeCombat(java.util.function.Predicate<String> owns){this.owns=Objects.requireNonNull(owns);horde=false;}
    public static boolean reaches(World.View actor,Target target){
        double[] point=PlayerPosture.closestPoint(new double[]{actor.x(),actor.y()+1,actor.z()},new double[]{target.position().x(),target.position().y(),target.position().z()},target.locomotion());
        double dx=point[0]-actor.x(),dy=point[1]-(actor.y()+1),dz=point[2]-actor.z();return dx*dx+dy*dy+dz*dz<=ATTACK.reach()*ATTACK.reach();
    }
    public List<Strike> advance(UUID owner,List<World.View> actors,List<Target> targets,long now){
        Target fixed=owner==null?null:targets.stream().filter(t->t.id().equals(owner)).findFirst().orElse(null);Set<Key> live=new HashSet<>();List<Strike> out=new ArrayList<>();
        for(var actor:actors)if(owns.test(actor.id())&&actor.health()>0){
            Key key=new Key(actor.id(),actor.incarnation());live.add(key);State s=states.computeIfAbsent(key,k->new State());
            // owner == null: keep the committed target while it is in reach, otherwise strike the nearest one.
            Target target=owner!=null?fixed:nearest(actor,targets,s);
            if(target==null||!reaches(actor,target)){s.ready=0;continue;}
            if(s.ready!=0){
                if(!target.id().equals(s.target)||target.life()!=s.life){s.ready=0;continue;}
                if(now>=s.ready){s.ready=0;strikes++;out.add(new Strike(actor,target,s.sequence));}continue;
            }
            if(now>=s.next){s.ready=now+350_000_000L;s.next=now+Math.round(profile(actor.id()).cooldown()*1e9);s.target=target.id();s.life=target.life();s.sequence++;s.swing=(s.swing+1)&255;swings++;}
        }
        states.keySet().retainAll(live);return List.copyOf(out);
    }
    private static Target nearest(World.View actor,List<Target> targets,State s){
        if(s.target!=null)for(var t:targets)if(t.id().equals(s.target)&&t.life()==s.life&&reaches(actor,t))return t;
        Target best=null;double bestDistance=Double.MAX_VALUE;
        for(var t:targets){if(!reaches(actor,t))continue;double d=Math.hypot(Math.hypot(t.position().x()-actor.x(),t.position().z()-actor.z()),t.position().y()-actor.y());if(d<bestDistance){bestDistance=d;best=t;}}
        return best;
    }
    public int swing(World.View actor){var state=states.get(new Key(actor.id(),actor.incarnation()));return state==null?0:state.swing;}
    public Map<String,Object> metrics(){return Map.of("tracked",states.size(),"swings",swings,"strikes",strikes,"damage",ATTACK.damage(),"reach",ATTACK.reach(),"cooldownSeconds",ATTACK.cooldown());}
}
