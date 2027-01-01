package szserver.net;

import szserver.client.ClientPackets;

/** Native locomotion owns body geometry; custom animation names are presentation only. */
public final class PlayerPosture {
    private static final int CROUCH=1,LYING=7,DOWN=9,SITTING=11;
    /** Ticks before the client accepts the next change between lying and standing. */
    private static final int PAUSE=16;
    private int locomotion,previous,changedAt=-PAUSE,fast;
    private boolean sampled,crouching;
    public int locomotion(){return locomotion;}
    public int previous(){return previous;}
    public void input(ClientPackets.Input input){input(input,input.ground(),0);}
    public void input(ClientPackets.Input input,boolean ground,double speed){
        if(input.motion().snapshot()){
            int next=input.locomotion(),prior=input.previous();
            set(next,prior);sampled=true;
        }else if(input.controlsPresent()){
            var actions=input.locomotionActions();
            int next=actions.contains("zipline")?12:actions.contains("sit")||locomotion==SITTING&&!actions.contains("sit_destruct")?SITTING:
                locomotion==12&&!actions.contains("zipline_destruct")&&!actions.contains("spawn-barrier-stop")?12:
                keys(input,ground,speed);
            int prior=sampled?(next==locomotion?previous:locomotion):next;set(next,prior);sampled=true;
        }
    }
    /** Without a snapshot only key presses arrive: lying and crouching last until the next press, as in the client's own states. */
    private int keys(ClientPackets.Input input,boolean ground,double speed){
        boolean jump=input.flag(1),crouch=input.flag(2),held=input.flag(3),lie=input.flag(4),toggles=input.flag(7),ready=input.tick()-changedAt>=PAUSE;
        if(locomotion==DOWN)return DOWN;
        if(input.flag(5))return 10;
        if(locomotion==LYING){
            fast=speed>3?fast+1:0;
            if(fast<10&&!(ready&&(jump||crouch||lie)))return LYING;
            changedAt=input.tick();crouching=fast<10&&!jump&&held;return crouching?CROUCH:0;
        }
        if(lie&&ready&&ground){changedAt=input.tick();crouching=false;fast=0;return LYING;}
        if(!toggles)crouching=held;else if(crouch||jump&&locomotion==CROUCH)crouching=!crouching;
        return jump||!ground?6:crouching?CROUCH:0;
    }
    public void set(int locomotion,int previous){
        height(locomotion);height(previous);this.locomotion=locomotion;this.previous=previous;
    }
    public void reset(){set(0,0);sampled=crouching=false;changedAt=-PAUSE;}
    public static double height(int locomotion){
        if(locomotion<0||locomotion>12)throw new IllegalArgumentException("player_locomotion_invalid");
        return switch(locomotion){case 1->1.25;case 7,9->.55;default->1.8;};
    }
    public static double[] eye(double[] position,int locomotion){
        return new double[]{position[0],position[1]+height(locomotion)-.18,position[2]};
    }
    public static double[] closestPoint(double[] eye,double[] position,int locomotion){
        return new double[]{Math.max(position[0]-.3,Math.min(position[0]+.3,eye[0])),
            Math.max(position[1],Math.min(position[1]+height(locomotion),eye[1])),
            Math.max(position[2]-.3,Math.min(position[2]+.3,eye[2]))};
    }
    public static double[] closestPoint(double[] eye,szserver.world.SceneCollision.Box body){return new double[]{Math.max(body.x(),Math.min(body.xx(),eye[0])),Math.max(body.y(),Math.min(body.yy(),eye[1])),Math.max(body.z(),Math.min(body.zz(),eye[2]))};}
    /** Where the crosshair touches the body: the nearest point of a low animal is far off the view. Null when it is not aimed at. */
    static double[] aimedPoint(double[] eye,szserver.world.SceneCollision.Box body,double[] forward,double reach){
        double t=GameServer.rayBox(eye,forward,new double[]{body.x(),body.y(),body.z()},new double[]{body.xx(),body.yy(),body.zz()},reach);if(t<0||t>reach)return null;
        t=Math.max(.05,t);return new double[]{eye[0]+forward[0]*t,eye[1]+forward[1]*t,eye[2]+forward[2]*t};
    }
    /** Nearest reachable segment in the attack arc; an invalid near segment must not hide another. */
    public static double[] meleePoint(double[] eye,java.util.List<szserver.world.SceneCollision.Box> parts,double[] forward,MeleeProfile profile){
        double nearest=Double.POSITIVE_INFINITY;double[] result=null;
        for(var part:parts){double[] point=aimedPoint(eye,part,forward,profile.reach());if(point==null)point=closestPoint(eye,part);double distance=meleeDistance(eye,point,forward,profile);if(distance>=0&&distance<nearest){nearest=distance;result=point;}}
        return result;
    }
    public static double meleeDistance(double[] eye,double[] point,double[] forward,MeleeProfile profile){
        double squared=0;for(int i=0;i<3;i++)squared+=(point[i]-eye[i])*(point[i]-eye[i]);
        double distance=Math.sqrt(squared);if(distance<.0001||distance>profile.reach())return -1;
        double facing=0;for(int i=0;i<3;i++)facing+=forward[i]*(point[i]-eye[i])/distance;
        return facing<Math.cos(profile.angle())?-1:distance;
    }
}
