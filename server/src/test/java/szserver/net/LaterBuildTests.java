package szserver.net;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.*;
import szserver.net.CrucialWire.Text;

/** Packet tables of both Rust builds; entity packets of the later one, read back like its client does. */
public final class LaterBuildTests {
    private static final UUID FIRST=UUID.fromString("4827f9eb-000d-4ab0-8c86-d46eef35fd22"),SECOND=UUID.fromString("e74604e8-5f8d-4eb5-856c-f5482f17479e");
    private static void check(boolean ok,String what){if(!ok)throw new AssertionError(what);}
    private static int rol8(int v,int n){v&=255;return (v<<n|v>>>8-n)&255;}
    private static ByteBuffer body(byte[] stream,int id)throws Exception{var in=ByteBuffer.wrap(stream);Wire.varint(in);int got=Wire.varint(in);check(got==id,"packet number "+got+", expected "+id);return in.slice();}
    public static void main(String[] args)throws Exception{
        var all=RustDialect.loadAll();check(all.size()==2&&all.get(0).matches(FIRST)&&all.get(1).matches(SECOND)&&!all.get(0).matches(SECOND),"two builds, the first one first");
        RustDialect later=all.get(1);var peer=new RustDialect.Peer();

        double[] at={-3567.5,73.25,3130.75};
        var in=body(later.outgoing(GamePackets.spawn(4242,"Name",at,90,-30),peer),565);byte[] name=new byte[in.getShort()];in.get(name);check(new String(name,StandardCharsets.UTF_8).equals("Name"),"name");
        int x=in.getInt()-0xe35973d0,id=in.getInt()^0x5c1aa995,z=in.getInt()-0x81784fc7,yaw=rol8(in.get(),5)^0x41,pitch=rol8(in.get(),4)^0x09,y=in.getInt()^0x109ad5ab;
        check(id==4242&&x==(int)Math.floor(at[0]*32)&&y==(int)Math.floor(at[1]*32)&&z==(int)Math.floor(at[2]*32),"spawn place "+x+" "+y+" "+z+" of "+id);
        check((yaw&255)==64&&Math.abs((byte)pitch*360/256.0+30)<1.5,"spawn direction "+yaw+" "+(byte)pitch);

        for(int tick:new int[]{0,1,123456,-7}){
            in=body(later.outgoing(GamePackets.attributes(tick,77,Map.of(387,Wire.bytes(o->o.writeLong(29890)))),peer),1921);
            check((in.get()&255)==0xa0,"batch kind");int length=Wire.varint(in);check(((in.getInt()+0x02a74053)^0x7cb2f735)+0xa3b479c8==tick,"time stamp "+tick);check(length==in.remaining(),"batch length");
            check(in.get()==0x61&&in.getInt()-0x26e6dfc3==77,"record of entity 77");int size=Wire.varint(in);check((in.get()&255)-3==2&&size==in.remaining(),"attributes only");
            byte[] rest=new byte[size];in.get(rest);check(ByteBuffer.wrap(rest,size-8,8).getLong()==29890,"value");
        }

        for(byte[] frame:new byte[][]{WorldEventPackets.task(new UUID(1,2),"test",Text.of("a"),List.of(Text.of("b"))),WorldEventPackets.panel(new UUID(1,2),"test",WorldEventPackets.Panel.wave(Text.of("a"),Text.of("b"),1,3,null))}){
            boolean panel=frame.length!=WorldEventPackets.task(new UUID(1,2),"test",Text.of("a"),List.of(Text.of("b"))).length;
            in=body(later.outgoing(frame,peer),341);in.position(16);in.position(in.position()+2+in.getShort(in.position()));check(in.getShort()==(panel?13:32),"status type of the "+(panel?"panel":"task"));
        }
        System.out.println("LaterBuildTests PASS");
    }
}
