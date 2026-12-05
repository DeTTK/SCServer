package gamecompat;

import java.util.List;
import static gamecompat.JigglePhysics.*;

public final class JigglePhysicsTest {
    public static void main(String[] args) {
        modelSpaceInheritance();
        continuousSwing();
        System.out.println("PASS model-space jiggle inheritance, neutral pose, and bounded swing");
    }

    private static void modelSpaceInheritance() {
        var parent=new Transform(new Vec(1,2,-3),Quat.IDENTITY);
        var child=new Transform(new Vec(1,2,-3.3),Quat.IDENTITY);
        check(child.inherit(parent,parent).position().minus(child.position()).length()<1e-10,
            "The bind pose already contains absolute bone positions");
        var turn=Quat.euler(new Vec(Math.PI/2,0,0));
        var moved=new Transform(new Vec(2,2,-3),turn);
        var result=child.inherit(parent,moved);
        check(result.position().minus(new Vec(2,2.3,-3)).length()<1e-10,
            "The child must inherit only the parent's change");
        check(Math.abs(result.position().minus(moved.position()).length()-0.3)<1e-10,
            "Secondary motion must preserve the distance between native joints");
    }

    private static void continuousSwing() {
        var ray=new Vec(0,0.12,0);
        var bone=new Bone("test",ray,Quat.IDENTITY,0.4,0.1,1,1,0,0.3,Limits.NONE,List.of());
        var particle=new Particle();
        var contacts=new Contact[]{new Contact(new Vec(0,0.12,0),Quat.IDENTITY,new Vec(0.06,0.08,0.05))};
        particle.reset(ray);
        particle.step(bone,Vec.ZERO,Quat.IDENTITY,Vec.ZERO,1.0/60,contacts,new int[]{0});
        check(particle.rotation(bone).equals(Quat.IDENTITY),"A resting intersection must not kick the joint");
        Quat previous=Quat.IDENTITY;
        boolean moved=false;
        for(int i=1;i<=180;i++){
            double t=i/60.0;
            Vec head=new Vec(Math.sin(t*7)*0.14,0,Math.sin(t*3)*0.08);
            particle.step(bone,head,Quat.IDENTITY,new Vec(0,-9.81,0),1.0/60,contacts,new int[]{0});
            Quat next=particle.rotation(bone);
            Quat difference=previous.inverse().times(next);
            double angle=2*Math.acos(Math.min(1,Math.abs(difference.w())));
            check(Double.isFinite(angle) && angle<=0.18,"A collider must not produce an angular jump");
            moved|=Math.abs(next.w())<0.999;
            previous=next;
        }
        check(moved,"An animated bone must react to a moving anchor");
    }

    private static void check(boolean condition,String message) {
        if(!condition) throw new AssertionError(message);
    }
}
