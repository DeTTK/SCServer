package szserver.net;

import szserver.world.World.Vec;

public final class FallRescueTests {
    public static void main(String[] args){
        var rescue=new FallRescue();var spawn=new Vec(1,60,1);long second=1_000_000_000L;
        check(rescue.check(new Vec(5,-21,5),0,spawn).equals(spawn),"no place known: the spawn point");
        check(rescue.check(new Vec(9,70,9),second,spawn)==null&&rescue.check(new Vec(10,70,9),2*second,spawn)==null,"walking is left alone");
        check(rescue.check(new Vec(10,60,9),3*second,spawn)==null&&rescue.check(new Vec(10,20,9),4*second,spawn)==null,"a fall inside the world too");
        check(rescue.check(new Vec(10,-25,9),4*second+1,spawn).equals(new Vec(10,70,9)),"back to where the player stood");
        check(rescue.check(new Vec(10,-25,9),4*second+2,spawn).equals(spawn),"the same place is not tried twice");
        System.out.println("falling out of the world: 5 PASS");
    }
    private static void check(boolean ok,String what){if(!ok)throw new AssertionError(what);}
}
