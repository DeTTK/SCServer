package szserver.net;

import java.io.*;
import java.util.List;

public final class GreenZoneTests {
    private static void check(boolean ok,String what){if(!ok)throw new AssertionError(what);}
    private static DataInputStream body(byte[] frame,String type)throws IOException{
        var in=new DataInputStream(new ByteArrayInputStream(Wire.readFrame(new ByteArrayInputStream(frame))));
        check(in.readByte()==5&&in.readUTF().equals(type),"packet "+type);return in;
    }
    public static void main(String[] args)throws Exception{
        check(GreenZone.left(15_000,0)==15&&GreenZone.left(15_000,14_001)==1&&GreenZone.left(15_000,15_000)==0&&GreenZone.left(0,5)==0,"seconds left");
        check(GreenZone.attack(DeathSource.BULLET)&&GreenZone.attack(DeathSource.MELEE)&&GreenZone.attack(DeathSource.mob("x"))&&GreenZone.attack(DeathSource.EXPLOSION),"attacks");
        check(!GreenZone.attack(DeathSource.EJECTION)&&!GreenZone.attack(DeathSource.BORDER)&&!GreenZone.attack(DeathSource.SUICIDE)&&!GreenZone.attack(null),"the zone itself still hurts");
        var in=body(GreenZone.regions(List.of(GreenZone.Area.circle("base",10,20,5))),"323752763");
        check(in.readInt()==1&&in.readBoolean()&&in.readInt()==1,"one polygon");int n=in.readInt();
        for(int i=0;i<n;i++)check(Math.abs(Math.hypot(in.readDouble()-10,in.readDouble()-20)-5)<1e-9,"corner "+i);
        check(in.readDouble()<0&&in.readDouble()>255&&in.readUTF().equals("base"),"height and name");
        check(in.readBoolean()&&in.readUTF().equals("pvp")&&!in.readBoolean(),"no fighting");
        check(in.readBoolean()&&in.readUTF().equals("weaponRestricted")&&in.readBoolean()&&!in.readBoolean(),"no shooting");
        in.readUTF();check(!in.readBoolean()&&in.read()<0,"world without rules");
        in=body(GreenZone.counter(7),"414671441");in.readUTF();check(in.readInt()==ZoneBannerPackets.TIMER&&in.readByte()==1&&in.readByte()==-1,"text key");
        in.readUTF();check(in.readInt()==1&&!in.readBoolean()&&in.readUTF().equals("7")&&in.readInt()==1&&in.readInt()==0&&in.readUTF().equals("timeLeft"),"seconds in the text");
        System.out.println("GreenZoneTests OK");
    }
}
