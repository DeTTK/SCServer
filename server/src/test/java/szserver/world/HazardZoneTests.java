package szserver.world;

import java.util.*;

/** Falloff, layers and bounds of the infection volumes. */
public final class HazardZoneTests {
    private static HazardZone zone(String kind,double radius,double factor,SceneCollision.Box box,HazardZone.Layer... layers){
        return new HazardZone(new UUID(1,2),"test",kind,kind.isEmpty(),10,radius,factor,List.of(layers),SceneCollision.feedbackShape(new UUID(1,2),List.of(box)),box);
    }
    private static void near(String what,double expected,double actual){if(Math.abs(expected-actual)>1e-4)throw new AssertionError(what+": expected "+expected+", got "+actual);}
    public static void main(String[] args){
        var cube=new SceneCollision.Box(-5,-5,-5,5,5,5);var full=new HazardZone.Layer(3,1,1,1);
        var hard=zone("rad",0,1,cube,full);near("solid box inside",10,hard.reading(4.9,0,0).strength());near("solid box outside",0,hard.reading(5.1,0,0).strength());
        if(hard.reading(0,0,0).level()!=3)throw new AssertionError("level");
        // Inner 75% is full strength, halfway through the rim is half strength.
        var soft=zone("rad",0,.75,cube,full);near("core",10,soft.reading(3.7,0,0).strength());near("rim",5,soft.reading(4.375,0,0).strength());near("rim edge",0,soft.reading(5,0,0).strength());
        var ball=zone("bio",5,.5,cube,full);near("ball core",10,ball.reading(2.4,0,0).strength());near("ball rim",5,ball.reading(3.75,0,0).strength());near("ball corner",0,ball.reading(4,4,0).strength());
        var solid=zone("bio",5,1,cube,full);near("solid ball",10,solid.reading(4.9,0,0).strength());near("solid ball outside",0,solid.reading(3.6,3.6,0).strength());
        // Inner 70% constant 1.0, outer 30% from 0.25 at the border to 0.75.
        var layered=zone("psy",5,1,cube,new HazardZone.Layer(2,.7,.9f,.9f),new HazardZone.Layer(1,.3,.25f,.75f));
        near("inner layer",9,layered.reading(3,0,0).strength());near("outer layer middle",5,layered.reading(4.25,0,0).strength());
        if(layered.reading(3,0,0).level()!=2||layered.reading(4.25,0,0).level()!=1)throw new AssertionError("layer levels");
        var boxed=zone("psy",0,1,cube,new HazardZone.Layer(2,.7,.9f,.9f),new HazardZone.Layer(1,.3,.25f,.75f));
        near("box inner layer",9,boxed.reading(3,0,0).strength());near("box outer layer",5,boxed.reading(4.25,0,0).strength());near("box centre",9,boxed.reading(0,0,0).strength());
        if(!zone("",0,1,cube,full).protection())throw new AssertionError("a volume without a kind is a protection pocket");
        if(!HazardZone.supported("contamination")||!HazardZone.supported("sickness")||HazardZone.supported("electra"))throw new AssertionError("behaviours");
        System.out.println("PASS placed infection volumes: box and sphere falloff, layers, levels, protection pockets");
    }
}
