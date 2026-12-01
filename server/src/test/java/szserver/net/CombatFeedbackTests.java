package szserver.net;

import com.google.gson.JsonObject;
import java.io.*;
import java.nio.ByteBuffer;
import java.util.UUID;

public final class CombatFeedbackTests {
    private static void check(boolean ok){if(!ok)throw new AssertionError();}
    private static DataInputStream payload(byte[] frame,int id)throws IOException{
        var b=ByteBuffer.wrap(frame);
        int size=Wire.varint(b);
        check(size==2*b.remaining()&&Wire.varint(b)==id);
        return new DataInputStream(new ByteArrayInputStream(frame,b.position(),b.remaining()));
    }
    private static void death(DeathSource cause,String attacker,int category,String key)throws Exception{
        String name="Игрок";
        var data=payload(GamePackets.death(cause,name,attacker,"bandits",new double[3]),5);
        check(data.readUTF().equals("1695366012"));
        data.skipNBytes(29);
        check(data.readUnsignedByte()==1&&data.readUnsignedByte()==255&&data.readUTF().equals(key));
        boolean mob=cause.equals(DeathSource.ZOMBIE);
        int count=attacker!=null||mob?2:1;
        check(data.readInt()==count&&!data.readBoolean()&&data.readUTF().equals(name));
        if(count==2)check(!data.readBoolean()&&data.readUTF().equals(mob?"Зомби":attacker));
        check(data.readInt()==count&&data.readInt()==0&&data.readUTF().equals("entityName"));
        if(count==2)check(data.readInt()==1&&data.readUTF().equals("attackerName"));
        check(data.readUTF().equals(cause.key()));
        check(data.readUTF().equals(attacker==null?"":"bandits")&&data.readInt()==category&&data.readBoolean());
        data.skipNBytes(20);check(data.available()==0);
    }
    public static void main(String[] args)throws Exception{
        death(DeathSource.NATURAL,null,3,"death.attack.generic.subject");
        death(new DeathSource("electra",5),null,5,"death.attack.electra.subject");
        death(DeathSource.BULLET,"Соперник",0,"death.attack.bullet.subject.attacker");
        death(DeathSource.EXPLOSION,null,3,"death.attack.explosion.subject");
        death(DeathSource.ZOMBIE,null,2,"death.attack.mob.subject.attacker");
        death(DeathSource.sickness("TOXIC"),null,3,"death.attack.toxicity.subject");
        var marker=payload(GamePackets.objectHit(),131);
        check(marker.readBoolean()&&!marker.readBoolean()&&marker.readFloat()==0&&marker.readFloat()==0);
        for(int i=0;i<4;i++)check(!marker.readBoolean());
        check(marker.readBoolean()&&marker.readFloat()==0&&marker.readFloat()==0&&marker.readInt()==10);
        check(!marker.readBoolean()&&!marker.readBoolean()&&marker.available()==0);
        var death=UUID.randomUUID();var report=new DeathSource.Report(DeathSource.MELEE,"Игрок","bandits");
        var state=new JsonObject();check(DeathSource.Report.restore(state,death).equals(DeathSource.Report.UNKNOWN));
        state.add(DeathSource.Report.FIELD,report.save(death));
        check(DeathSource.Report.restore(state,death).equals(report));
        check(DeathSource.Report.restore(state,UUID.randomUUID()).equals(DeathSource.Report.UNKNOWN));
        System.out.println("PASS death cause, localization arguments, killer category, life-scoped recovery and object hitmarker wire");
    }
}
