package szserver.net;

import java.nio.ByteBuffer;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.CompletableFuture;

public final class FootstepsTests {
    private static void check(boolean ok){if(!ok)throw new AssertionError();}
    private record Heard(double at,String name,int x,float volume){}
    private static Heard read(double at,byte[] frame){
        try{
            var in=ByteBuffer.wrap(frame);Wire.varint(in);check(Wire.varint(in)==5);var data=Wire.input(Arrays.copyOfRange(frame,in.position(),frame.length));check(data.readUTF().equals("14199761"));
            String name=data.readUTF();int x=data.readInt();data.readInt();data.readInt();float volume=data.readFloat();check(data.readByte()==63&&data.available()==0);return new Heard(at,name,x,volume);
        }catch(java.io.IOException broken){throw new AssertionError(broken);}
    }
    private static Path data()throws Exception{
        Path root=Files.createTempDirectory("steps");Path file=root.resolve("assets/stalker/sound_material.json");Files.createDirectories(file.getParent());
        Files.writeString(file,"""
            {"breakables":{},"entityEffects":{ // floors
              "default":{"blockIds":[],"stepSoundName":"stalcraft:step.default","stepSoundVolume":0.1},
              "wood":{"blockIds":["5","17:2"],"stepSoundName":"stalcraft:step.wood","stepSoundVolume":0.1},
              "snow":{"blockIds":["80"],"stepSoundName":"stalcraft:step.snow","stepSoundVolume":1}}}
            """);
        return root;
    }
    /** Walks along x for some seconds, 20 passes a second, and returns what was heard. */
    private static List<Heard> walk(Footsteps steps,double speed,double seconds,boolean monster,int pose,boolean ground){
        var out=new ArrayList<Heard>();long[] now={1_000_000_000L};
        for(int i=0;i<seconds*20;i++){
            double time=i/20.0;steps.tick(List.of(new Footsteps.Walker("a",monster,time*speed,65,0,pose,ground,false)),(w,frame)->out.add(read(time,frame)),now[0]);now[0]+=50_000_000L;
        }
        return out;
    }
    public static void main(String[] args)throws Exception{
        var item=com.google.gson.JsonParser.parseString("{sound:\"inv_medkit.ogg\"}").getAsJsonObject();
        if(!"stalker:inv_medkit".equals(Footsteps.item(item))||Footsteps.item(new com.google.gson.JsonObject())!=null)throw new AssertionError("healing sound");
        Path root=data();int[] floor={5<<4};
        Footsteps.Floor wood=(x,y,z)->CompletableFuture.completedFuture(new int[]{0,floor[0],0});
        var heard=walk(new Footsteps(root,wood),4.18,10,false,Footsteps.STANDING,true);
        check(heard.size()>=22&&heard.size()<=28);check(heard.stream().allMatch(h->h.name().equals("stalcraft:step.wood")&&h.volume()==.1f));check(heard.get(3).x()>heard.get(0).x());
        floor[0]=17<<4|2;check(walk(new Footsteps(root,wood),2,3,false,0,true).get(0).name().endsWith(".wood"));
        floor[0]=17<<4|1;check(walk(new Footsteps(root,wood),2,3,false,0,true).get(0).name().endsWith(".default"));
        floor[0]=80<<4;check(walk(new Footsteps(root,wood),2,3,false,0,true).get(0).volume()==1f);
        // nobody hears somebody who stands, falls or lies still
        check(walk(new Footsteps(root,wood),0,5,false,0,true).isEmpty());check(walk(new Footsteps(root,wood),4,5,false,Footsteps.AIR,false).isEmpty());check(walk(new Footsteps(root,wood),0,5,false,Footsteps.LYING,true).isEmpty());
        var crawl=walk(new Footsteps(root,wood),1,6,false,Footsteps.LYING,true);check(crawl.size()>=6&&crawl.size()<=8&&crawl.get(0).name().equals("stalcraft:im.prone"));
        floor[0]=5<<4;check(walk(new Footsteps(root,wood),2,5,false,Footsteps.CROUCHING,true).stream().allMatch(h->Math.abs(h.volume()-.03f)<1e-6));
        check(walk(new Footsteps(root,wood),5,4,true,0,true).stream().allMatch(h->h.name().equals("stalcraft:stepmobs.wood")));
        // water, ground that is not loaded, no data
        check(walk(new Footsteps(root,(x,y,z)->CompletableFuture.completedFuture(new int[]{9<<4,1,1})),2,3,false,0,true).get(0).name().endsWith(".inwater"));
        check(walk(new Footsteps(root,(x,y,z)->CompletableFuture.failedFuture(new IllegalStateException())),2,3,false,0,true).get(0).name().endsWith(".default"));
        check(!walk(new Footsteps(root.resolve("none"),wood),2,3,false,0,true).isEmpty());
        check(Footsteps.change(0,6).endsWith("stand_to_jump")&&Footsteps.change(6,0).endsWith("jump_to_stand")&&Footsteps.change(1,0).endsWith("crouch_to_stand")&&Footsteps.change(0,7).endsWith("stand_to_prone")&&Footsteps.change(7,1).endsWith("prone_to_stand")&&Footsteps.change(0,9)==null);
        // a teleport is no step
        var steps=new Footsteps(root,wood);var out=new ArrayList<Heard>();long now=1;for(int i=0;i<40;i++){double x=i<20?0:5000;steps.tick(List.of(new Footsteps.Walker("a",false,x,65,0,0,true,false)),(w,f)->out.add(read(0,f)),now);now+=50_000_000L;}
        check(out.isEmpty());steps.tick(List.of(),(w,f)->{},now);check(steps.status().get("walkers").equals(0));
        System.out.println("PASS steps of other people: floor, speed, pose, monsters");
    }
}
