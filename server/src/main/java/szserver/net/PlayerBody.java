package szserver.net;

import java.util.List;

/** Hit zones of a person in the present posture. The same rule for the shots of every client. */
final class PlayerBody {
    /** The numbers of ShotPackets.Report. */
    static final int BODY=1,HEAD=2,LIMB=3;
    record Hit(double distance,int zone){}
    /** Box in blocks: forward, up, to the side. */
    record Part(int zone,double[] low,double[] high){}
    static Part part(int zone,double back,double front,double bottom,double top,double inner,double outer){return new Part(zone,new double[]{back,bottom,inner},new double[]{front,top,outer});}
    /** gloomycore/colliders/steve/collider_medium. */
    private static final List<Part> STANDING=List.of(
        part(HEAD,-.24,.24,1.5,2.02,-.21,.21),part(BODY,-.3,.31,.75,1.5,-.25,.25),
        part(LIMB,-.16,.18,.75,1.56,-.5,-.25),part(LIMB,-.16,.18,.75,1.56,.25,.5),part(LIMB,-.22,.16,0,.75,-.26,.26));
    private static final List<Part> CROUCHING=List.of(
        part(HEAD,-.2,.3,1.03,1.5,-.24,.24),part(BODY,-.25,.2,.5,1.03,-.22,.22),
        part(LIMB,-.2,.3,.45,1,-.42,-.22),part(LIMB,-.2,.3,.45,1,.22,.42),part(LIMB,-.3,.35,0,.5,-.28,.28));
    /** The head is at the position of the player, the rest behind it. */
    private static final List<Part> LYING=List.of(
        part(HEAD,-.28,.28,.05,.62,-.24,.24),part(BODY,-1,-.28,0,.42,-.24,.24),
        part(LIMB,-.7,-.1,0,.4,-.5,-.24),part(LIMB,-.7,-.1,0,.4,.24,.5),part(LIMB,-1.8,-1,0,.35,-.3,.3));
    private PlayerBody(){}

    private static List<Part> parts(int posture){return playerscale.NativeDimensions.height(posture)<1?LYING:playerscale.NativeDimensions.height(posture)<1.8f||posture==11?CROUCHING:STANDING;}
    /** First part on the ray, null = passes by. */
    static Hit hit(double[] origin,double[] direction,double[] feet,float yaw,int posture,float scale,double grow,double max){return trace(parts(posture),origin,direction,feet,yaw,scale,grow,max);}
    static Hit trace(List<Part> parts,double[] origin,double[] direction,double[] feet,float yaw,float scale,double grow,double max){
        double turn=Math.toRadians(yaw),fx=-Math.sin(turn),fz=Math.cos(turn),x=origin[0]-feet[0],z=origin[2]-feet[2];
        double[] from={x*fx+z*fz,origin[1]-feet[1],x*fz-z*fx},way={direction[0]*fx+direction[2]*fz,direction[1],direction[0]*fz-direction[2]*fx};
        Hit best=null;
        for(var part:parts){
            double[] low=part.low().clone(),high=part.high().clone();for(int i=0;i<3;i++){low[i]=low[i]*scale-grow;high[i]=high[i]*scale+grow;}
            double at=GameServer.rayBox(from,way,low,high,best==null?max:best.distance());
            if(at>=0&&(best==null||at<best.distance()))best=new Hit(at,part.zone());
        }
        return best;
    }
}
