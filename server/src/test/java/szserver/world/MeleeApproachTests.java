package szserver.world;

import java.util.*;

public final class MeleeApproachTests {
    private static void check(boolean ok,String message){if(!ok)throw new AssertionError(message);}
    private static World.Entity actor(int i,UUID target){
        var e=new World.Entity("pursuer-"+i,"BOT",new World.Vec(8,1,1),i+1);
        e.follow=new World.Follow(target,1.6);e.melee=new MeleeApproach();return e;
    }
    private static void spacing(List<World.Entity> group,World.Vec player){
        Set<Integer> slots=new HashSet<>();
        for(var e:group){
            check(e.melee.slot!=null&&slots.add(e.melee.slot.index()),"duplicate approach position");
            var point=e.melee.slot.around(player);
            if(e.melee.slot.index()<8)check(Math.hypot(point.x()-player.x(),point.z()-player.z())<1.6,"outside strike range");
            for(var other:group)if(other!=e){
                var p=other.melee.slot.around(player);
                check(Math.hypot(point.x()-p.x(),point.z()-p.z())>.8,"attackers overlapping");
            }
        }
    }
    public static void main(String[] args){
        var first=UUID.randomUUID();var second=UUID.randomUUID();var at=new World.Vec(.5,1,.5);
        var actors=new ArrayList<World.Entity>();var players=Map.of(first,at,second,new World.Vec(40,1,15));
        var regular=actor(20,first);regular.melee=null;
        var solo=actor(21,second);actors.add(regular);actors.add(solo);
        for(int i=0;i<6;i++)actors.add(actor(i,first));
        MeleeApproach.assign(actors,players);
        check(regular.melee==null&&solo.melee.slot==null,"ordinary or isolated follow changed");
        var group=actors.subList(2,8);spacing(group,at);
        var stable=group.stream().map(e->e.melee.slot.index()).toList();
        MeleeApproach.assign(actors,Map.of(first,new World.Vec(2,1,-1)));
        check(stable.equals(group.stream().map(e->e.melee.slot.index()).toList()),"moving target reassigned attackers");
        var rejected=group.get(0).melee;
        int blocked=rejected.slot.index();rejected.checked(at,10,false);
        MeleeApproach.assign(actors,players);spacing(group,at);
        check(group.stream().noneMatch(e->e.melee.slot.index()==blocked),"blocked approach retained");
        for(int i=6;i<18;i++)actors.add(actor(i,first));
        MeleeApproach.assign(actors,players);spacing(actors.subList(2,20),at);
        for(int i=2;i<10;i++)actors.get(i).health=0;
        MeleeApproach.assign(actors,players);spacing(actors.subList(10,20),at);
        check(actors.stream().filter(e->e.melee!=null&&e.melee.slot!=null&&e.melee.slot.index()<8).count()==8,"vacant attack spots");
        for(int i=10;i<19;i++)actors.get(i).follow=null;
        MeleeApproach.assign(actors,players);
        check(actors.stream().allMatch(e->e.melee==null||e.melee.slot==null),"old target kept positions");
        // Who already strikes stays where it stands, the others leave this place free.
        var standing=actor(30,first);standing.x=at.x()+1.5;standing.z=at.z();standing.holding=true;
        var coming=actor(31,first);coming.x=at.x()+6;coming.z=at.z();
        var pair=new ArrayList<>(List.of(coming,standing));
        MeleeApproach.assign(pair,players);spacing(pair,at);
        check(standing.melee.slot.index()==0&&coming.melee.slot.index()!=0,"striking attacker lost its place");
        standing.x=at.x();standing.z=at.z()+1.5;MeleeApproach.assign(pair,players);spacing(pair,at);
        check(standing.melee.slot.index()==2,"place does not follow the player");
        System.out.println("PASS grouped melee approach, separation, target movement, casualties and ordinary follow");
    }
}
