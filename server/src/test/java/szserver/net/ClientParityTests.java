package szserver.net;

import java.io.*;
import java.nio.ByteBuffer;
import java.util.*;
import szserver.client.*;

/** What clients without the Java mods get through the game's own packets. */
public final class ClientParityTests {
    private static void check(boolean ok,String what){if(!ok)throw new AssertionError(what);}
    private static byte[] throwCounters(byte[] component)throws IOException{
        var in=ByteBuffer.wrap(component);check(in.get()==1,"component present");int mask=Wire.varint(in);
        check((mask>>19&3)==3,"throw counters are in the mask");int skip=Integer.bitCount(mask&(1<<19)-1);
        in.position(in.position()+skip);return new byte[]{in.get(),in.get()};
    }
    private static void throwing()throws IOException{
        var animation=new PlayerAnimation();var state=animation.snapshot(0,0,0,0,true,30,false);
        check(Arrays.equals(throwCounters(animation.component(state)),new byte[]{0,0}),"nothing thrown yet");
        animation.prepareThrow();check(Arrays.equals(throwCounters(animation.component(state)),new byte[]{1,0}),"arm drawn back");
        animation.finishThrow();byte[] thrown=animation.component(state);check(Arrays.equals(throwCounters(thrown),new byte[]{1,1}),"released");
        check(PlayerAnimationPackets.bodyHeading(thrown,999)==PlayerAnimationPackets.bodyHeading(PlayerAnimationPackets.component(state),999),"heading does not depend on the counters");
    }
    private static void names(){
        var random=new Random(5);
        for(String script:List.of("both","latin","cyrillic","?"))for(String word:List.of("","Кот","fox","x!","Слишкомдлинноеслово","Fox7")){
            var names=(List<?>)NameIdeas.reply(Map.of("count","5","script",script,"word",word),n->false,random).get("names");
            check(names.size()==5&&new HashSet<>(names).size()==5,"five different names "+names);
            for(Object name:names)check(((String)name).matches("[A-Z][A-Za-z]{2,15}|[А-ЯЁ][А-Яа-яЁё]{2,15}"),"name after the rules of the client "+name);
        }
        check(((List<?>)NameIdeas.reply(Map.of("count","много"),n->true,random).get("names")).isEmpty(),"taken names are left out");
        check(((List<?>)NameIdeas.reply(Map.of("count","9999"),n->false,random).get("names")).size()<=20,"at most twenty");
    }
    private static void map()throws IOException{
        var in=new DataInputStream(new ByteArrayInputStream(BaseScreens.players(List.of(new BaseScreens.PlayerMarker(7,"Имя","covenant",1,2,-3)))));
        check(in.readInt()==1&&in.readInt()==2_000_007&&in.readBoolean(),"one entry, no role");
        check(in.readFloat()==1&&in.readFloat()==2&&in.readFloat()==-3,"place");
        check(!in.readBoolean()&&in.readUTF().equals("zavet")&&in.readUTF().equals("Имя"),"sign and name");
        check(in.readInt()==0&&!in.readBoolean()&&in.readBoolean()&&!in.readBoolean()&&in.available()==0,"no texts, no barter, table kept");
    }
    private static void boltHit()throws IOException{
        var at=new szserver.world.World.Vec(1,2,3);
        var quiet=new BoltProjectile(6,100,6,16,.98,.5,.6,true,at,new byte[]{1},List.of(),List.of());
        check(GrenadePackets.boltHit(9,at,quiet).length==0,"no effect, no packet");
        byte[] hit=GrenadePackets.boltHit(9,at,new BoltProjectile(6,100,6,16,.98,.5,.6,true,at,new byte[]{1},List.of("effects:a.efkefc"),List.of("stalker:b")));
        var in=ByteBuffer.wrap(hit);int packets=0;while(in.hasRemaining()){int size=Wire.varint(in)>>>1;in.position(in.position()+size);packets++;}
        check(packets==2,"one effect and one sound, got "+packets);
        check(new String(hit,java.nio.charset.StandardCharsets.UTF_8).contains("effects:a.efkefc"),"effect name");
    }
    private static void showcase()throws IOException{
        byte[] page=Wire.bytes(o->{o.writeInt(3);
            o.writeInt(0);o.writeInt(3);o.writeUTF("ach-ga");o.writeUTF("dea");o.writeUTF("dea");o.writeInt(0);
            o.writeInt(1);o.writeInt(5);for(String a:List.of("a","b","c","d","e"))o.writeUTF(a);o.writeInt(0);
            o.writeInt(2);o.writeInt(0);o.writeInt(0);});
        var kept=RustIncoming.showcase(page);
        check(kept.getAsJsonArray("profilePinnedStats").toString().equals("[\"ach-ga\",\"dea\"]"),"statistics once each "+kept);
        check(kept.getAsJsonArray("profilePinnedAchievements").size()==4,"four achievements at most");
        var empty=RustIncoming.showcase(new byte[4]);check(empty.getAsJsonArray("profilePinnedStats").isEmpty()&&empty.getAsJsonArray("profilePinnedAchievements").isEmpty(),"everything taken off");
        for(byte[] bad:List.of(new byte[]{0,0,0,99},new byte[]{0,0,0,1,0,0,0,7,0,0,0,0,0,0,0,0},new byte[]{0,0,0,1})){boolean refused=false;try{RustIncoming.showcase(bad);}catch(IOException no){refused=true;}check(refused,"broken page is refused");}
    }
    /** Own profile record: the same content in the layout of each Rust build. */
    private static void profile()throws IOException{
        byte[] card={9,8,7};
        byte[] kit=Wire.bytes(o->{o.writeUTF("Имя");o.writeUTF("tag");o.writeInt(1);o.writeUTF("ach");o.writeInt(1);o.writeUTF("dea");
            o.writeUTF("stalkers");o.writeUTF("text");o.writeUTF("");o.writeInt(3);o.writeBoolean(false);for(int i=0;i<7;i++)o.writeBoolean(true);
            o.writeInt(0);o.writeBoolean(true);o.writeUTF("");o.writeUTF("");o.writeUTF("");o.writeBoolean(false);o.writeInt(0);o.writeBoolean(false);o.writeInt(0);o.writeBoolean(false);o.writeInt(card.length);o.write(card);});
        for(boolean later:new boolean[]{false,true}){
            byte[] answer=RustRpc.response(false,MailPackets.reply(21,76,kit),later);check(answer!=null,"the client gets an answer");
            var in=Wire.input(answer);check(in.readInt()==21,"same request number");in.readShort();check(in.readUTF().equals("Имя")&&in.readUTF().equals("tag")&&in.readInt()==0,"head");
            if(!later)bars(in);
            check(in.readUTF().equals("stalkers")&&in.readUTF().equals("text")&&in.readUTF().isEmpty()&&in.readInt()==3&&!in.readBoolean(),"side and texts");
            for(int i=0;i<7;i++)check(in.readBoolean(),"nothing worn");check(in.readInt()==0&&in.readBoolean(),"date");
            for(int i=0;i<3;i++)check(in.readUTF().isEmpty(),"text");in.readBoolean();check(in.readInt()==0,"statistics");in.readBoolean();in.readBoolean();check(in.readInt()==0,"achievements");in.readBoolean();
            if(later)bars(in);
            check(Arrays.equals(in.readNBytes(in.readInt()),card),"card");check(in.available()==(later?16:4),"tail");
        }
    }
    private static void bars(DataInputStream in)throws IOException{
        check(in.readInt()==2&&in.readInt()==0&&in.readInt()==1&&in.readUTF().equals("dea")&&in.readInt()==0,"pinned statistic");
        check(in.readInt()==1&&in.readInt()==1&&in.readUTF().equals("ach")&&in.readInt()==0,"pinned achievement");
    }
    public static void main(String[] args)throws Exception{throwing();names();map();boltHit();showcase();profile();System.out.println("ClientParityTests PASS");}
}
