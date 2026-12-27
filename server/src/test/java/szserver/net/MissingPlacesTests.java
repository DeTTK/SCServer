package szserver.net;

import szserver.world.World.Vec;

public final class MissingPlacesTests {
    public static void main(String[] args){
        double[][] doors={{-4386,3112.75,6943.5,-3214.5},{-4417,3122.5,6913.5,-3206.5},{-4352,3136.5,6975.5,-3192.5},{-4416.25,3175,6914.5,-3154.5},{-4351.75,3175,6975.5,-3153.5},
            {-4382,3187,6946.5,-3143.5},{-4835.5,2603,7333.5,-2849.5},{-4857.25,2618.5,7313.5,-2835.5},{-4814.75,2608.569,7352.5,-2845.5},{-4848.422,2641.359,7320.5,-2813.5}};
        for(var d:doors){
            var in=MissingPlaces.enter(new Vec(d[0],77.25,d[1]),new Vec(d[2],74,d[3]));
            check(in!=null&&Math.hypot(in.x()-d[2],in.z()-d[3])<9,"near the place the door names: "+in);
            check(MissingPlaces.exit(in)==null,"nobody is sent out again on arrival: "+in);
            double sx=d[0]<-4600?12176:11328,sz=d[0]<-4600?-5456:-6336,doorX=d[0]+sx,doorZ=d[1]+sz;
            check(in.equals(MissingPlaces.enter(new Vec(doorX,77.25,doorZ),new Vec(d[2],74,d[3]))),"the same door of the copy leads in as well");
            var out=MissingPlaces.exit(new Vec(doorX+(in.x()-doorX)*.5,in.y(),doorZ+(in.z()-doorZ)*.5));
            check(out!=null&&Math.hypot(out.x()-d[0],out.z()-d[1])<2&&MissingPlaces.exit(out)==null,"walking up to the door leads out: "+out);
            check(Math.signum(Math.round(out.x()-d[0]))==-Math.signum(Math.round(in.x()-doorX))&&Math.signum(Math.round(out.z()-d[1]))==-Math.signum(Math.round(in.z()-doorZ)),"on the other side of the door: "+out);
        }
        check(MissingPlaces.enter(new Vec(-4386,77,3112.75),new Vec(3072,60,-3584))==null,"other places are left alone");
        check(MissingPlaces.above(new Vec(6942.5,75,-3174.5)).y()==77&&MissingPlaces.above(new Vec(0,5,0)).y()==5,"arrival on the floor");
        System.out.println("doors of the copied bases: 52 PASS");
    }
    private static void check(boolean ok,String what){if(!ok)throw new AssertionError(what);}
}
