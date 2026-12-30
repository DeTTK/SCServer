package szserver.net;

import java.util.*;

/** Bases are green zones: nobody can be attacked there, nor for a short time after passing its border. */
final class GreenZone {
    /** Seconds of protection after leaving a base or arriving in one, as in the live game (December 2026). It ends at once when the player attacks. */
    static final int SECONDS=20;
    private static final String MESSAGE="base_protection",LEFT="bundle.screen_centered_message.invulnerability_left",LOST="bundle.screen_centered_message.invulnerability_has_been_lost";
    private static final Set<String> ATTACKS=Set.of("bullet","melee","mob","explosion","player","burn");
    /** An area of the client's region list. */
    record Area(String id,double[] xs,double[] zs){
        static Area circle(String id,double x,double z,double radius){
            int n=24;double[] xs=new double[n],zs=new double[n];for(int i=0;i<n;i++){xs[i]=x+radius*Math.cos(2*Math.PI*i/n);zs[i]=z+radius*Math.sin(2*Math.PI*i/n);}return new Area(id,xs,zs);
        }
    }
    private GreenZone(){}
    /** PacketFCRegions: where fighting is off, the client shows that it is a safe zone and keeps the weapons silent. */
    static byte[] regions(List<Area> areas){
        return Wire.dynamic("323752763",Wire.bytes(out->{
            out.writeInt(areas.size());
            for(var a:areas){
                out.writeBoolean(true);out.writeInt(1);out.writeInt(a.xs().length);for(int i=0;i<a.xs().length;i++){out.writeDouble(a.xs()[i]);out.writeDouble(a.zs()[i]);}
                out.writeDouble(-64);out.writeDouble(320);out.writeUTF(a.id());
                out.writeBoolean(true);out.writeUTF("pvp");out.writeBoolean(false);
                out.writeBoolean(true);out.writeUTF("weaponRestricted");out.writeBoolean(true);
                out.writeBoolean(false);
            }
            out.writeUTF("__global__");out.writeBoolean(false);
        }));
    }
    static boolean attack(DeathSource cause){return cause!=null&&ATTACKS.contains(cause.key());}
    /** Whole seconds left, 0 = over. */
    static int left(long until,long now){return until<=now?0:(int)((until-now+999)/1000);}
    static byte[] counter(int seconds){
        return centre(ZoneBannerPackets.TIMER,30,out->{
            out.writeByte(1);out.writeByte(-1);out.writeUTF(LEFT);
            out.writeInt(1);out.writeBoolean(false);out.writeUTF(Integer.toString(seconds));
            out.writeInt(1);out.writeInt(0);out.writeUTF("timeLeft");
        });
    }
    static byte[] over(){return ZoneBannerPackets.centre(MESSAGE,ZoneBannerPackets.TIMER,CrucialWire.Text.key(LOST),1,50);}
    private interface Body{void write(java.io.DataOutput out)throws java.io.IOException;}
    private static byte[] centre(int type,int ticks,Body text){
        return Wire.dynamic("414671441",Wire.bytes(out->{out.writeUTF(MESSAGE);out.writeInt(type);text.write(out);out.writeInt(1);out.writeInt(ticks);out.writeInt(0);out.writeBoolean(false);out.writeFloat(.5f);}));
    }
}
