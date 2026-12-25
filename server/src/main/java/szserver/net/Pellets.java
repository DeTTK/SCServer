package szserver.net;

import com.google.gson.JsonObject;
import java.util.Random;

/**
 * Shotgun rounds. The client sends one shot per trigger pull; damage, stopping power and piercing are per pellet ("num_bullets").
 * Half angle of the cone in degrees = weapon "spread" (aimed) or "hip_spread" times the round's "spread" percentage.
 * Pellets are spread evenly over the circle, the first one in the middle.
 */
final class Pellets {
    static int count(JsonObject round){return (int)Math.max(1,Math.min(32,value(round,"num_bullets",1)));}
    static double halfAngle(JsonObject weapon,JsonObject round,boolean aiming){
        double degrees=aiming?value(weapon,"spread",1):value(weapon,"hip_spread",5);
        return Math.toRadians(Math.max(0,Math.min(20,degrees*Math.max(0,1+value(round,"spread",0)/100))));
    }
    static double[][] directions(double[] dir,double halfAngle,int count,long seed){
        double[] side=Math.abs(dir[1])<.9?new double[]{-dir[2],0,dir[0]}:new double[]{1,0,0};
        double dot=side[0]*dir[0]+side[1]*dir[1]+side[2]*dir[2];for(int i=0;i<3;i++)side[i]-=dot*dir[i];
        double length=Math.sqrt(side[0]*side[0]+side[1]*side[1]+side[2]*side[2]);for(int i=0;i<3;i++)side[i]/=length;
        double[] up={dir[1]*side[2]-dir[2]*side[1],dir[2]*side[0]-dir[0]*side[2],dir[0]*side[1]-dir[1]*side[0]};
        double[][] out=new double[count][];out[0]=dir.clone();Random random=new Random(seed);
        for(int n=1;n<count;n++){
            double off=Math.tan(halfAngle)*Math.sqrt(random.nextDouble()),turn=random.nextDouble()*2*Math.PI,a=off*Math.cos(turn),b=off*Math.sin(turn);
            double[] d=new double[3];for(int i=0;i<3;i++)d[i]=dir[i]+side[i]*a+up[i]*b;
            double size=Math.sqrt(d[0]*d[0]+d[1]*d[1]+d[2]*d[2]);for(int i=0;i<3;i++)d[i]/=size;out[n]=d;
        }
        return out;
    }
    private static double value(JsonObject p,String name,double fallback){
        var v=p==null?null:p.get(name);if(v==null||!v.isJsonPrimitive())return fallback;
        try{double n=v.getAsDouble();return Double.isFinite(n)?n:fallback;}catch(NumberFormatException text){return fallback;}
    }
    private Pellets(){}
}
