package szserver.net;

import java.nio.file.*;
import java.util.*;
import szserver.world.World;

/** Sound points, NPC voices and radios of the bases. */
public final class BaseSoundTests {
    private static void check(boolean ok,String what){if(!ok)throw new AssertionError(what);}
    private record Sent(String type,byte[] body){}
    private static Sent open(byte[] frame){try{var in=java.nio.ByteBuffer.wrap(frame);Wire.varint(in);Wire.varint(in);var data=Wire.input(Arrays.copyOfRange(frame,in.position(),frame.length));return new Sent(data.readUTF(),data.readAllBytes());}catch(Exception e){throw new IllegalStateException(e);}}
    private static LivingWorld.Base base(String name,double x,double y,double z){return new LivingWorld.Base(name,new World.Vec(x,y,z),0,10,120,new int[0],new int[0]);}
    public static void main(String[] args)throws Exception{
        Path root=Files.createTempDirectory(Path.of(args[0]),"sounds"),assets=root.resolve("assets");
        for(String pack:BaseSounds.PACKS)for(String kind:List.of("idle","meet_hello")){Path dir=Files.createDirectories(assets.resolve("customnpcs/music/steven/sounds/npc/"+pack+"/"+kind));Files.writeString(dir.resolve(kind+"_7.ogg"),"");Files.writeString(dir.resolve("notes.txt"),"");}
        // group number = position in the file
        var groups=new LinkedHashMap<String,Integer>();for(int i=0;i<300;i++)groups.put("g"+i,i);
        var body=open(BaseSounds.sync(-100,-315,new byte[4],List.of(new BaseSounds.Point("g3",-1599.5,67.9,-5038.5),new BaseSounds.Point("g299",-1584.01,300,-5025)),groups));var in=Wire.input(body.body());
        check(body.type().equals(BaseSounds.POINTS_CLASS)&&in.readInt()==-100&&in.readInt()==-315&&in.readInt()==2,"chunk header");
        check(in.readUnsignedByte()==8&&in.readUnsignedByte()==67&&in.readUnsignedByte()==24&&in.readUnsignedByte()==3,"first point");
        check(in.readUnsignedByte()==255&&in.readUnsignedByte()==255&&in.readUnsignedByte()==240&&in.readUnsignedByte()==(299&127|128)&&in.readUnsignedByte()==2&&in.available()==0,"second point, two-byte number");
        in=Wire.input(open(BaseSounds.bark(9,"customnpcs:a",.5f,1)).body());check(in.readInt()==9&&in.readUTF().equals("customnpcs:a")&&in.readFloat()==.5f&&in.readInt()==1&&!in.readBoolean()&&in.available()==0,"bark");
        check(BaseSounds.traderGroup("supplier_rostok").equals("npc_seller_sounds")&&BaseSounds.traderGroup("buyer_merc").equals("npc_picker_sounds")&&BaseSounds.traderGroup("trader_csky").equals("npc_gunmerchant_sounds"),"roles");
        check(BaseSounds.pack("buyer_duty","Bar").equals("dolg")&&BaseSounds.pack(null,"Dawn Outpost").equals("freedom")&&BaseSounds.pack(null,"Kordon Bandits").equals("bandits")&&BaseSounds.pack(null,"").equals("stalker"),"voice packs");
        check("propaganda_merc_activate_60".equals(BaseSounds.propaganda("Mercenary Base"))&&BaseSounds.propaganda("Bar")==null,"loudspeakers");

        // without a group list there are no points, voices still work; defaults are written and read back
        var sounds=new BaseSounds(root,root.resolve("no-configs"),assets,java.util.concurrent.CompletableFuture.completedFuture(szserver.world.MapSounds.of(Map.of())));check(Files.isRegularFile(root.resolve("base-sounds.json")),"defaults written");check((int)sounds.status().get("phrases")==12,"voice files "+sounds.status());
        Object me=new Object(),other=new Object();double[] at={0,0,0},far={500,0,0};var sent=new ArrayList<Sent>();var speakers=new ArrayList<BaseSounds.Speaker>();long[] now={0};
        speakers.add(new BaseSounds.Speaker("a",1,8,0,0,null,"Bar"));speakers.add(new BaseSounds.Speaker("b",2,9,0,0,null,"Rise Base"));
        Runnable tick=()->{int before=sent.size();sounds.tick(List.of(me,other),v->v==me?at:far,List.of(),List.of(),()->speakers,(v,s)->true,(v,f)->{check(v==me,"nobody far away hears it");sent.add(open(f));},now[0]+=1000);check(sent.size()-before<=1,"one voice at a time");};
        for(int i=0;i<600;i++)tick.run();int talk=sent.size();check(talk>=12&&talk<=60,"600 s, two NPCs with pauses of 25-70 s: "+talk);
        for(var s:sent){var d=Wire.input(s.body());int e=d.readInt();String name=d.readUTF();check(s.type().equals(BaseSounds.BARK_CLASS)&&name.equals("customnpcs:steven.sounds.npc."+(e==1?"stalker":"freedom")+".idle.idle_7"),"idle line "+name);}
        sent.clear();speakers.clear();tick.run();sounds.talk(new BaseSounds.Speaker("t",5,1,0,0,"trader_merc","Mercenary Base"),me,(v,f)->sent.add(open(f)),now[0]);sounds.talk(new BaseSounds.Speaker("t",5,1,0,0,"trader_merc","Mercenary Base"),me,(v,f)->sent.add(open(f)),now[0]);
        check(sent.size()==1,"a trader greets once, not at every key press");var d=Wire.input(sent.get(0).body());d.readInt();check(d.readUTF().equals("customnpcs:steven.sounds.npc.mercenary.meet_hello.meet_hello_7"),"greeting");
        Files.writeString(root.resolve("base-sounds.json"),"{broken");check(sounds.reload().startsWith("Ошибка"),"a broken file is reported");
        // the map's own points are repeated in every packet of their chunk
        var real=szserver.world.MapSounds.of(Map.of(szserver.world.MapSounds.key(-100,-315),new byte[]{0,0,0,2,8,67,24,3,16,66,32,(byte)(299&127|128),2}));
        check(real.points(szserver.world.MapSounds.key(-100,-315)).equals(List.of(new szserver.world.MapSounds.Point(3,-1599.5,67,-5038.5),new szserver.world.MapSounds.Point(299,-1599,66,-5038))),"captured points");
        check(real.near(Set.of(3),-1602,-5036,6)&&!real.near(Set.of(3),-1620,-5036,6)&&!real.near(Set.of(4),-1602,-5036,6)&&real.raw(5).length==4,"near a captured voice");
        in=Wire.input(open(BaseSounds.sync(-100,-315,real.raw(szserver.world.MapSounds.key(-100,-315)),List.of(new BaseSounds.Point("g5",-1600,66,-5040)),groups)).body());in.readInt();in.readInt();check(in.readInt()==3&&in.available()==13,"captured and own points in one packet");
        // the receivers of a base get its station, a silent base none; packet {x, y, z, station, range, volume}
        var placed=List.of(new szserver.world.MapSounds.Radio("Radio_5861",-1590,66,-5030),new szserver.world.MapSounds.Radio("Radio_5861",4776,73,-4817),new szserver.world.MapSounds.Radio("Radio_5861",5150,72,-4830),new szserver.world.MapSounds.Radio("Radio_5861",0,60,0),new szserver.world.MapSounds.Radio("safezone_radio",-8620,85,2249));
        var bases=List.of(base("Bar",-1599.5,65,-5038.5),base("Mercenary Base",4780,70,-4820),base("Frontier Base",5160,72,-4820));
        var places=bases.stream().map(b->new BaseSounds.Place(b.name(),b.center().x(),b.center().y(),b.center().z())).toList();
        var playing=BaseSounds.receivers(placed,places,List.of(),"rock1_radio",18,.6f,120,Map.of("Mercenary Base","sssr_radio","Frontier Base",""),new ArrayList<>());
        check(playing.stream().map(r->r.station()+Math.round(r.x())).toList().equals(List.of("rock1_radio-1590","sssr_radio4776","rock1_radio-8620")),"receivers "+playing);
        body=open(BaseSounds.radios(playing));in=Wire.input(body.body());check(body.type().equals(BaseSounds.RADIO_CLASS)&&in.readInt()==3&&in.readFloat()==-1590&&in.readFloat()==66&&in.readFloat()==-5030&&in.readUTF().equals("rock1_radio")&&in.readFloat()==18&&in.readFloat()==.6f,"radio packet");
        // a base without a radio: its wall loudspeakers, else the counters of its traders, else its middle; a loudspeaker beside a real radio stays quiet
        var walls=List.of(new szserver.world.MapSounds.Radio("Radio_5861",10,60,0),new szserver.world.MapSounds.Radio("Megafon_nastennyi_5901",14,63,0),new szserver.world.MapSounds.Radio("Megafon_nastennyi_5901",1005,64,0));var quiet=new ArrayList<String>();
        var everywhere=BaseSounds.receivers(walls,List.of(new BaseSounds.Place("a",0,62,0),new BaseSounds.Place("b",1000,Double.NaN,0),new BaseSounds.Place("c",2000,62,0),new BaseSounds.Place("d",3000,80,0),new BaseSounds.Place("e",4000,Double.NaN,0)),List.of(new World.Vec(2010,70,0)),"rock1_radio",24,1,120,Map.of(),quiet);
        check(everywhere.stream().map(r->Math.round(r.x())+"/"+r.y()).toList().equals(List.of("10/60.0","1005/64.0","2010/71.5","3000/80.0"))&&quiet.equals(List.of("e 4000/0")),"every base plays: "+everywhere+" "+quiet);
        // the list is sent once, and an empty one after the radios are switched off
        Path home=Files.createDirectories(root.resolve("radio"));var tuned=new BaseSounds(home,root.resolve("no-configs"),assets,java.util.concurrent.CompletableFuture.completedFuture(szserver.world.MapSounds.of(Map.of(),placed)));
        var lists=new ArrayList<Sent>();long[] clock={0};var none=List.<LivingWorld.TraderSpot>of();Runnable listen=()->{for(int i=0;i<10;i++)tuned.tick(List.of(me),v->at,none,bases,List::of,(v,s)->true,(v,f)->{var m=open(f);if(m.type().equals(BaseSounds.RADIO_CLASS))lists.add(m);},clock[0]+=1000);};
        listen.run();check(lists.size()==1&&Wire.input(lists.get(0).body()).readInt()==4,"radio list sent once: "+lists.size()+" "+tuned.status());
        Path file=home.resolve("base-sounds.json");Files.writeString(file,Files.readString(file).replace("\"radio\": {\"enabled\": true","\"radio\": {\"enabled\": false"));tuned.reload();listen.run();check(lists.size()==2&&Wire.input(lists.get(1).body()).readInt()==0,"radios off: "+lists.size());
        System.out.println("PASS base sounds: points, numbering, voices, radios");
    }
}
