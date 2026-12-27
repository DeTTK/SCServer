package szserver.net;

import szserver.world.World.Vec;
import java.util.List;

/**
 * Doors of the two bases that szserver.world.BaseCopies makes. The building has no handles on the inside, so there is no way out by hand:
 * whoever walks up to a door from the inside is let out to the open world.
 */
final class MissingPlaces {
    /** A door of the building in the open world and the direction inwards. */
    private record Door(double x,double z,double inX,double inZ){
        boolean before(double px,double pz){double dx=px-x,dz=pz-z,depth=dx*inX+dz*inZ;return depth>.1&&depth<1.15&&Math.abs(dx*inZ-dz*inX)<.9;}
        Vec at(double metres,double y){return new Vec(x+inX*metres,y,z+inZ*metres);}
    }
    /** Box of the copy (x, z), the way to it from the open world, the height of its ground floor. */
    private record Base(double x1,double x2,double z1,double z2,double dx,double dz,double floor,List<Door> doors){boolean holds(Vec p){return p.x()>=x1&&p.x()<=x2&&p.z()>=z1&&p.z()<=z2;}}
    private static final double STEP=1.7;
    private static final List<Base> BASES=List.of(
        new Base(6864,7024,-3264,-3104,11328,-6336,77,List.of(new Door(-4386,3112.75,0,1),new Door(-4417,3122.5,1,0),new Door(-4352,3136.5,-1,0),
            new Door(-4416.25,3175,1,0),new Door(-4351.75,3175,-1,0),new Door(-4382,3187,0,-1))),
        new Base(7280,7408,-2896,-2768,12176,-5456,80,List.of(new Door(-4835.5,2603,0,1),new Door(-4857.25,2618.5,1,0),new Door(-4814.75,2608.57,-1,0),new Door(-4848.42,2641.36,0,-1))));
    private MissingPlaces(){}
    /** Where the door at this place really lets the player in; null = not a door of these bases. */
    static Vec enter(Vec door,Vec target){
        for(var b:BASES)if(b.holds(target))for(var d:b.doors())if(Math.hypot(d.x()-door.x(),d.z()-door.z())<1||Math.hypot(d.x()+b.dx()-door.x(),d.z()+b.dz()-door.z())<1){var in=d.at(STEP,b.floor());return new Vec(in.x()+b.dx(),in.y(),in.z()+b.dz());}
        return null;
    }
    /** Outside of the door the player is walking up to from the inside; null = none. */
    static Vec exit(Vec player){
        for(var b:BASES)if(b.holds(player)&&Math.abs(player.y()-b.floor())<2)for(var d:b.doors())if(d.before(player.x()-b.dx(),player.z()-b.dz()))return d.at(-STEP,b.floor());
        return null;
    }
    /** The game's own points in these bases lie below the floor of the copy. */
    static Vec above(Vec target){for(var b:BASES)if(b.holds(target)&&target.y()<b.floor())return new Vec(target.x(),b.floor(),target.z());return target;}
}
