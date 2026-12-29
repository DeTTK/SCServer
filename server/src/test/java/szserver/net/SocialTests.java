package szserver.net;

import java.nio.file.*;
import java.util.*;

/** Friends and party actions. */
public final class SocialTests {
    private static int checks;
    private static void check(boolean ok,String what){checks++;if(!ok)throw new AssertionError(what);}
    private interface Act {void run()throws Exception;}
    private static void refused(Act act,String what)throws Exception{try{act.run();}catch(IllegalArgumentException expected){checks++;return;}throw new AssertionError(what);}

    public static void main(String[] args)throws Exception{
        friends(Path.of(args[0]).resolve("friends.json"));party();
        System.out.println("social: "+checks+" checks");
    }
    private static void friends(Path file)throws Exception{
        UUID a=new UUID(1,1),b=new UUID(1,2),c=new UUID(1,3);
        try(var f=new Friends(file)){
            f.seen(a,"Anna","stalkers",5000);f.seen(b,"Boris","bandits",6000);f.seen(c,"Cyril","duty",7000);
            check(b.equals(f.find("boris")),"names ignore the case");
            check(!f.add(a,b)&&f.asked(a,b)&&f.incoming(b).equals(List.of(a)),"request waits");
            check(f.rows(a,id->false).get(0).relation()==FriendPackets.Relation.REQUESTED&&f.rows(b,id->false).get(0).relation()==FriendPackets.Relation.REQUESTER,"both see the request");
            refused(()->f.add(a,a),"own name");refused(()->f.answer(a,b,true),"nobody asked");
            check(f.answer(b,a,true)&&f.of(a).contains(b)&&f.of(b).contains(a)&&f.incoming(b).isEmpty(),"friends on both sides");
            refused(()->f.add(b,a),"already friends");
            check(f.rows(a,b::equals).get(0).seen()==0&&f.rows(a,id->false).get(0).seen()==6000,"online or last visit");
            f.add(c,a);check(!f.answer(a,c,false)&&f.of(a).size()==1&&f.incoming(a).isEmpty(),"refused");
            f.add(a,c);check(f.add(c,a),"asking back accepts");
            f.remove(c,a);check(f.of(a).equals(Set.of(b))&&f.of(c).isEmpty(),"removed on both sides");
            f.add(c,b);f.remove(c,b);check(f.incoming(b).isEmpty(),"own request taken back");f.remove(a,c);
            f.add(c,b);
        }
        try(var f=new Friends(file)){
            check(f.of(a).equals(Set.of(b))&&f.asked(c,b)&&f.person(a).name().equals("Anna"),"saved");
            UUID again=new UUID(1,4);f.seen(again,"Anna","merc",9000);
            check(again.equals(f.find("Anna"))&&f.of(b).isEmpty(),"a new character with an old name has no friends");
        }
        byte[] row=FriendPackets.list(List.of(new FriendPackets.Row("Anna","stalkers",FriendPackets.Relation.FRIEND,1500)));var in=Wire.input(row);
        check(in.readInt()==1&&in.readUTF().equals("Anna")&&in.readUTF().equals("stalkers")&&in.readInt()==2&&!in.readBoolean()&&in.readLong()==1&&in.readInt()==500_000_000&&in.readInt()==0&&in.available()==0,"list body");
    }
    private static PlayerSquads.Player player(String name){return new PlayerSquads.Player(UUID.randomUUID(),name);}
    private static void party()throws Exception{
        var squads=new PlayerSquads();var a=player("A");var b=player("B");var c=player("C");
        squads.accept(b,squads.invite(a,b,1),2);
        check(squads.suggest(b,c).equals(a),"the leader decides");refused(()->squads.invite(b,c,3),"members cannot invite");
        check(squads.askToJoin(c,b,3).equals(a),"the leader is asked");refused(()->squads.answerJoin(b,c,true,4),"only the leader answers");
        squads.answerJoin(a,c,false,4);check(squads.id(c.session())==null,"join refused");refused(()->squads.answerJoin(a,c,true,4),"answered once");
        squads.askToJoin(c,a,5);refused(()->squads.answerJoin(a,c,true,5+60_000_000_000L),"question too old");
        squads.askToJoin(c,a,6);squads.answerJoin(a,c,true,7);check(squads.members(a).size()==3,"joined");
        squads.addWaypoint(b,"Точка",1,2,3);int point=squads.waypoints(c.session()).get(0).id();
        squads.removeWaypoint(c,point);check(squads.waypoints(a.session()).size()==1,"not C's waypoint");squads.removeWaypoint(a,point);check(squads.waypoints(b.session()).isEmpty(),"the leader may remove it");
        for(int i=0;i<30;i++)squads.addWaypoint(a,"p"+i,i,0,0);check(squads.waypoints(b.session()).size()==20&&squads.waypoints(b.session()).get(19).title().equals("p29"),"the oldest waypoint goes");
        refused(()->squads.dissolve(b),"only the leader dissolves");
        check(squads.dissolve(a).size()==3&&squads.id(a.session())==null&&squads.id(b.session())==null&&squads.waypoints(c.session()).isEmpty(),"dissolved");
    }
}
