package szserver.net;

import java.nio.ByteBuffer;
import java.nio.file.*;
import java.util.*;

/** Markers and event panel of the dens, container states, Rust bodies, bleeding points. */
public final class WorldEventTests {
    private static void check(boolean ok,String what){if(!ok)throw new AssertionError(what);}
    private static String kind(byte[] frame)throws Exception{var in=ByteBuffer.wrap(frame);Wire.varint(in);Wire.varint(in);return Wire.input(Arrays.copyOfRange(frame,in.position(),frame.length)).readUTF();}
    private static byte[] body(byte[] frame)throws Exception{var in=ByteBuffer.wrap(frame);Wire.varint(in);Wire.varint(in);var data=Wire.input(Arrays.copyOfRange(frame,in.position(),frame.length));data.readUTF();return data.readAllBytes();}
    public static void main(String[] args)throws Exception{
        var events=new WorldEvents(Files.createTempDirectory(Path.of(args[0]),"events").resolve("no-configs"),null);var sent=new ArrayList<String>();double[] at={0,0,0};Object me=new Object();var sites=new ArrayList<WorldEvents.Site>();
        final String MARKER="455095104",REMOVE="122778958",CLEAR="1546428723",PANEL="45808668",NO_PANEL="1497051897",GREEN="323752763";long[] now={0};
        Runnable tick=()->{sent.clear();events.tick(List.of(me),v->at,()->sites,75,(v,f)->{try{sent.add(kind(f));}catch(Exception e){throw new IllegalStateException(e);}},now[0]+=1000);};
        sites.add(new WorldEvents.Site("far",500,0,0,"dog",true,0,0,false));sites.add(new WorldEvents.Site("near",20,0,0,"boar",true,0,3,false));sites.add(new WorldEvents.Site("camp",10,0,0,"STALKER",false,0,2,false));
        tick.run();check(sent.equals(List.of(CLEAR,NO_PANEL,GREEN,MARKER,MARKER,MARKER,PANEL)),"join "+sent);tick.run();check(sent.isEmpty(),"nothing new, nothing sent "+sent);
        sites.set(1,new WorldEvents.Site("near",20,0,0,"boar",true,1,3,false));tick.run();check(sent.equals(List.of(PANEL)),"a kill "+sent);
        sites.set(1,new WorldEvents.Site("near",20,0,0,"boar",true,1,3,true));tick.run();check(sent.equals(List.of(MARKER)),"a fight changes the marker "+sent);tick.run();check(sent.isEmpty(),"once "+sent);
        sites.remove(1);tick.run();check(sent.equals(List.of(REMOVE,NO_PANEL)),"cleared, the friendly camp has no panel "+sent);
        at[0]=5000;tick.run();check(sent.equals(List.of(CLEAR,NO_PANEL,GREEN,MARKER,MARKER)),"another part of the world "+sent);
       events.tick(List.of(),v->at,()->sites,75,(v,f)->{throw new AssertionError("nobody there");},now[0]+=1000);

        for(byte[] frame:events.samples()){byte[] kit=body(frame);String type=kind(frame);
            if(type.equals(MARKER)){byte[] rust=CrucialRust.convert("PacketWorldEventMarker",kit,null);check(rust!=null&&rust.length==kit.length+7,"marker: two presence bytes, a number and an absent text more");
                var r=ByteBuffer.wrap(rust);r.position(29);byte[] icon=new byte[r.getShort()&65535];r.get(icon);check(new String(icon).equals("mutant")&&r.get()==0&&r.getInt()>>>24==255,"icon name, visible colour");}
            if(type.equals(PANEL)){byte[] rust=CrucialRust.convert("PacketFCWorldEventStatus",kit,null);int name=16+2+(ByteBuffer.wrap(kit).getShort(16)&65535);check(rust!=null&&rust.length==kit.length&&ByteBuffer.wrap(kit).getShort(name)==45&&ByteBuffer.wrap(rust).getShort(name)==84,"panel type number");}}

        byte[] skin=HexFormat.of().parseHex("014314000000010000"+"01"+"01"+"16b4edf040644e8396fa7e6ec94dfb90"+"010100");check(Arrays.equals(RustOutgoing.stack(skin),skin),"other items with one byte of state do not change");RustOutgoing.skin=id->id==0x4314;byte[] worn=RustOutgoing.stack(skin);RustOutgoing.skin=id->false; // style item: own flag, then the shared tail
        check(worn.length==skin.length+5&&Arrays.equals(Arrays.copyOf(worn,11),Arrays.copyOf(skin,11))&&Arrays.equals(Arrays.copyOfRange(worn,11,16),new byte[5])&&Arrays.equals(Arrays.copyOfRange(worn,16,worn.length),Arrays.copyOfRange(skin,11,skin.length)),"a skin has five bytes more for the Rust client");
        String own="00000000"+"00"+"00112233445566778899aabbccddeeff",tail="bf2cdc0240644e8396fa7e6ec94dfb90"+"0101";byte[] sak=HexFormat.of().parseHex("012904000000010000"+"01"+own+tail+"00");
        RustOutgoing.scanner=id->id==0x2904;byte[] scan=RustOutgoing.stack(sak);RustOutgoing.scanner=id->false;check(Arrays.equals(scan,HexFormat.of().parseHex("012904000000010000"+"01"+"00000000"+"000000000001000000"+tail+"00")),"the owner of a scanner is not sent, the new fields are empty");
        // artefact with two bonuses next to a scanner: both have to change
        String art="012BC000000001000001"+"3f800000"+"00"+"00000001"+"3f800000"+"00000002"+"%08x"+"%08x"+"0000000000000000"+"01"+"0000000000000000"+"0000000000000000"+"01"+"00000000"+"01"+"00000000"+"01"+"01"+tail+"00";
        byte[] pair=HexFormat.of().parseHex("0000000001"+String.format(art,14,60)+"00000000"),both=RustOutgoing.convert("PacketFCInventorySetStack",pair);
        check(Arrays.equals(both,HexFormat.of().parseHex("0000000001"+String.format(art,14,63)+"00000000")),"bonus numbers of an artefact");

        int big=0x5A2C3E70;byte[] lid=body(LootPackets.event(big,"chest_open")),shortLid=RustOutgoing.convert("PacketXFCGameObjectEvent",lid),flag=RustOutgoing.convert("PacketXFCGameObjectsUpdateBehaviour",body(LootPackets.lootableEmpty(big,false)));
        var number=ByteBuffer.wrap(shortLid);int small=Wire.varint(number);check(small<1<<28&&number.position()==4&&shortLid.length==lid.length-1&&ByteBuffer.wrap(flag).getInt()==small&&small==RustChunks.sceneId(big)&&RustChunks.sceneId(big+1)!=small&&RustChunks.sceneId(77)==77,"short numbers for placed objects, the same in every packet");
        for(var kind:Map.of("dog",300f,"ZOMBIE",300f,"krovosos",450f).entrySet()){ // the last but one field is the visible distance
            var mark=WorldEventPackets.markerBody(new WorldEventPackets.Marker(new UUID(1,2),1,2,3,"mutant",0,0,0,0,null,null,WorldEvents.range(kind.getKey()),true,false,List.of(),null,-1,null));
            check(java.nio.ByteBuffer.wrap(mark).getFloat(mark.length-5)==kind.getValue(),"mark distance of "+kind.getKey());
        }
        byte[] kit=body(LootPackets.objectStates(7,List.of(new LootPackets.ObjectState(0x40000001,"closed",5),new LootPackets.ObjectState(0x40000002,"empty",6)))),rust=RustChunks.attributeUpdate(kit);
        check(kit.length==rust.length,"same size");int changed=0;for(int i=0;i<kit.length;i++)if(kit[i]!=rust[i])changed++;check(changed>=2&&changed<=12,"only the attribute numbers and the object numbers differ: "+changed);
        try{RustChunks.attributeUpdate(Arrays.copyOf(kit,kit.length-1));throw new AssertionError("a cut body is refused");}catch(RuntimeException expected){}

        // Item on the ground (attribute 8): property 31 stays, 40 becomes 41.
        byte[] item=Wire.bytes(o->{o.writeBoolean(true);o.writeShort(11250);o.writeInt(1);o.writeShort(0);o.writeBoolean(false);o.writeByte(2);o.writeByte(31);o.writeByte(1);o.writeByte(40);o.write(new byte[16]);});
        byte[] attributes=Wire.bytes(o->{Wire.varint(o,1);o.writeShort(8);o.writeBoolean(false);o.write(item);});
        byte[] ground=RustEntities.spawnGeneric(Wire.bytes(o->{o.writeByte(1);o.write(new byte[18]);o.writeByte(0);Wire.varint(o,attributes.length);o.write(attributes);o.writeByte(0);}),RustEntities.FIRST);
        check(ground!=null&&ground[ground.length-1-19]==31&&ground[ground.length-1-17]==41,"item on the ground");

        var bleeding=new SicknessRules.Profile("BLEEDING","bld",5,"bleeding_accumulation","bleeding_protection","bleeding_dmg_factor",List.of(0f,300f,500f,1000f),List.of(0f,0f,1f,1.5f,2f),.5f,0,1500,20,0,20,List.of(Map.of(),Map.of(),Map.of(),Map.of(),Map.of()));
        var rules=new SicknessRules(List.of(bleeding));var none=rules.empty("BLEEDING");
        check(rules.wound("BLEEDING",none,Map.of(),10).power()==200&&rules.wound("BLEEDING",none,Map.of("bleeding_protection",50f),10).power()==100&&rules.wound("BLEEDING",none,Map.of("bleeding_protection",120f),10).power()==0,"20 points per point of damage, less protection");
        check(rules.wound("BLEEDING",new SicknessRules.State(1400,5,0),Map.of(),10).equals(new SicknessRules.State(1500,5,0)),"at most 1500, the damage clock keeps running");
        var empty=Files.createTempDirectory(Path.of(args[0]),"dens");var defaults=WorldCamps.load(empty.resolve("camps.json"));var dens=defaults.dens;
        var transferring=new ZombieHorde.Target(UUID.randomUUID(),new szserver.world.World.Vec(8,20,45),1.6,true,true);
        var dead=new ZombieHorde.Target(UUID.randomUUID(),transferring.position(),1.6,false);
        var ready=new ZombieHorde.Target(UUID.randomUUID(),transferring.position(),1.6,true);
        check(transferring.alive()&&!transferring.targetable()&&!dead.alive()&&!dead.targetable()&&ready.targetable(),
            "a loading player keeps the area active but is not a combat target");
        check(defaults.patrols.stream().anyMatch(WorldCamps.Patrol::afterEmission),"missing emission patrols");
        for(var patrol:defaults.patrols){
            check(patrol.roads().stream().allMatch(id->defaults.roads.containsKey(id)),"absent patrol road");
            if(!patrol.afterEmission())continue;
            var window=new LivingWorld.PatrolWindow();
            var plain=new WorldCamps.Patrol("plain","plain",patrol.kind(),patrol.roads(),1,1,1,new int[0],new int[0],false);
            long sec=1_000_000_000L, end=sec*3;
            window.update(false,sec);
            check(!window.allows(patrol,sec)&&window.allows(plain,sec),"idle world");
            window.update(true,sec+1);
            check(!window.allows(patrol,sec+1)&&window.allows(plain,sec+1),"during emission");
            window.update(false,end);
            window.update(false,end+1);
            check(window.allows(patrol,end)&&window.allows(patrol,end+600*sec-1),"ten-minute patrol window");
            check(!window.allows(patrol,end+600*sec)&&window.allows(plain,end+600*sec),"expiry includes late spawns");
            window.update(true,end+601*sec);window.update(false,end+602*sec);
            check(window.allows(patrol,end+603*sec),"next patrol window opens");
            window.update(true,end+604*sec);
            check(!window.allows(patrol,end+604*sec),"new emission cancels old patrols");
        }
        for(String type:List.of("dog","boar","flesh","snork","krovosos","tushkan","ZOMBIE"))check(dens.stream().filter(d->WorldCamps.type(d).equals(type)).count()>=10,"dens of a new world: "+type);
        Files.writeString(empty.resolve("camps.json"),"{\"dens\":[],\"patrols\":[],\"roads\":{}}");check(WorldCamps.load(empty.resolve("camps.json")).dens.isEmpty(),"the file of the world wins");
        System.out.println("PASS world events on the map, Rust marker and object state bodies, bleeding points");
    }
}
