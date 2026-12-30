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
    /** Buttons that did nothing in build 96c7a884 because their numbers were missing. */
    private static void numbers()throws Exception{
        var later=new HashMap<Integer,Integer>();var taken=new HashSet<Integer>();
        try(var in=new java.io.BufferedReader(new java.io.InputStreamReader(LaterBuildTests.class.getResourceAsStream("rust-dialect-1ae411a6.txt"),StandardCharsets.UTF_8))){
            for(String line;(line=in.readLine())!=null;){String[] p=line.split("\t");if(p.length<4||!p[0].matches("\\d+"))continue;
                later.put(Integer.parseInt(p[0]),Integer.parseInt(p[3]));check(taken.add(Integer.parseInt(p[3])),"number used twice: "+line);}
        }
        for(var row:Map.of(352,1283,383,183,536,165,584,1158,843,347,1037,296,1286,427,1425,549).entrySet())check(row.getValue().equals(later.get(row.getKey())),"number of "+row.getKey());
    }
    /** The scan starts with a request in Rust; the scanner packets carry the UUID of the scanner. */
    private static void scan(List<RustDialect> all)throws Exception{
        UUID sak=new UUID(7,8);byte[] request=Wire.bytes(o->{o.writeInt(77);o.writeShort(0);o.writeLong(7);o.writeLong(8);o.writeInt(1);});
        for(int i=0;i<2;i++){
            var d=all.get(i);var peer=new RustDialect.Peer();ByteBuffer.wrap(request).putShort(4,(short)(i==0?96:84));
            var in=d.incoming(5,Wire.concat(name("exbo.stalcraft.engine.network.packet.defaults.PacketCFRequest"),request),peer);check(in.id()==576&&in.body().length==20,"scan request "+i);
            var out=ByteBuffer.wrap(d.scanAnswer(peer,sak,3));Wire.varint(out);Wire.varint(out);check(out.getInt()==77&&out.getShort()==(i==0?32:12)&&out.get()==0&&out.getLong()==7&&out.getLong()==8&&out.getInt()==3,"answer "+i);
            check(d.scanAnswer(peer,sak,3)==null,"one answer per request");
            if(i==1){
                ByteBuffer.wrap(request).putInt(0,78).putShort(4,(short)51);check(d.incoming(5,Wire.concat(name("exbo.stalcraft.engine.network.packet.defaults.PacketCFRequest"),request),peer).id()==2032,"search request");
                var found=ByteBuffer.wrap(d.scanAnswer(peer,null,3));Wire.varint(found);Wire.varint(found);check(found.getInt()==78&&found.getShort()==90&&found.getShort()==0x0101&&!found.hasRemaining(),"answer to a search");
            }
            check(d.outgoing(SignalPackets.scanning(true),peer).length==0,"no scanner chosen");peer.scanner=sak;check(d.outgoing(SignalPackets.scanning(true),peer).length>=20,"with the scanner");
            // a personal scanner in the hands: the owner's name must not be taken for the next attribute
            var item=new szserver.inventory.ItemStack(10500,1,0,HexFormat.of().parseHex("00000000"+"01"+"00".repeat(15)+"07"+"0101"),HexFormat.of().parseHex("01050004346f7274"));
            RustOutgoing.scanner=n->n==10500;
            String hand=HexFormat.of().formatHex(d.outgoing(GamePackets.attributes(1,1,szserver.client.HandPackets.attributes(6,false,new szserver.client.HandPackets.HeldOverride(new szserver.inventory.Inventory.Address(1,0,11),new UUID(1,2),item))),peer));
            RustOutgoing.scanner=n->false;
            check(hand.endsWith("00000000"+"000000000001000000"+"00".repeat(15)+"07"+"0101"+"01050004346f7274"+"00800001"),"held scanner with an owner: "+hand);
            // state: scanner, state, seconds, entries, radius, lamp, item; entry: id, texts, type
            var found=List.of(new SignalPackets.Signal(new UUID(1,2),List.of(),2,true,"x"));
            int state=size(d.outgoing(SignalPackets.state(0,List.of(),0,-1,1,10500),peer)),one=size(d.outgoing(SignalPackets.state(0,found,0,-1,1,10500),peer));
            check(state==(i==0?44:45),"state of build "+i+": "+state);check(one-state==(i==0?16+4+1+3+1:16+4+4+1+3+1),"entry of build "+i+": "+(one-state));
        }
    }
    private static int size(byte[] frame)throws Exception{var b=ByteBuffer.wrap(frame);Wire.varint(b);Wire.varint(b);return b.remaining();}
    private static byte[] name(String real){return Wire.bytes(o->o.writeUTF(real));}
    public static void main(String[] args)throws Exception{
        scan(RustDialect.loadAll());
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
        numbers();System.out.println("LaterBuildTests PASS");
    }
}
