package szserver.net;

import szserver.client.GameItems;
import java.util.*;
import java.util.stream.Collectors;
import szserver.world.*;

/** Gifts lying on the ground and the tags of things that fall out on death. */
public final class GiftTests {
    private static int checks;
    private static void check(boolean ok,String name){checks++;if(!ok)throw new AssertionError(name);}

    public static void main(String[] args){
        var pattern=RewardMapFixture.index().all().stream().filter(s->s.record().length>0).findFirst().orElseThrow();
        var places=GroundGifts.read("area\tx\ty\tz\n"+java.util.stream.IntStream.range(0,40).mapToObj(i->"a\t"+i*20+"\t60\t"+(i<20?0:900)).collect(Collectors.joining("\n"))+"\nb\t5000\t60\t0",
            p->p[0]>=5000?null:p[1]<500?"south":"north");
        check(places.size()==40,"places outside every location are left out");
        var first=GroundGifts.split(places,8,true);var second=GroundGifts.split(places,8,false);
        check(first.size()==5&&second.size()==35&&Collections.disjoint(first,second),"two sets never share a place");

        var random=new Random(5);var gifts=new GroundGifts(places,pattern,(at,r)->at.equals("north")?"ny_box4":"ny_box0",.25,20,40,"test");
        long now=1_000_000;var laid=gifts.tick(now,random);
        check(laid.size()==10&&gifts.count()==10&&gifts.wanted("south")==5,"a quarter of the places of a location");
        check(laid.stream().filter(s->s.asset().equals("ny_box4")).count()==5&&laid.stream().allMatch(s->(s.z()>500)==s.asset().equals("ny_box4")),"size by location");
        check(laid.stream().map(LootMapIndex.Spot::id).distinct().count()==10&&laid.stream().allMatch(s->gifts.get(s.id())==s&&gifts.chunk(s.chunk()).contains(s)),"found by id and by chunk");
        check(gifts.tick(now+1000,random).isEmpty(),"nothing more while all lie there");

        var gone=laid.get(0);check(gifts.taken(gone.id(),now,random)&&gifts.get(gone.id())==null&&!gifts.taken(gone.id(),now,random),"taken once");
        check(gifts.tick(now+19*60_000,random).isEmpty(),"not back at once");
        var saved=gifts.save();var again=new GroundGifts(places,pattern,(at,r)->"ny_box1",.25,20,40,"test");again.load(saved);
        check(again.count()==9&&!again.changed()&&again.all().stream().map(LootMapIndex.Spot::id).collect(Collectors.toSet()).equals(gifts.all().stream().map(LootMapIndex.Spot::id).collect(Collectors.toSet())),"the same gifts after a restart");
        check(again.tick(now+19*60_000,random).isEmpty()&&again.tick(now+41*60_000,random).size()==1,"the wait is kept too");
        check(gifts.tick(now+41*60_000,random).size()==1&&gifts.count()==10,"a new one after the wait");
        check(gifts.clear().size()==10&&gifts.count()==0&&gifts.chunk(gone.chunk()).isEmpty(),"end of the event");

        check(GameItems.fate(null,"none")==GameItems.Fate.LOOSE&&GameItems.fate(null,"personal_drop_on_get")==GameItems.Fate.PACKED,"ammunition falls out, materials go into the lost backpack");
        check(GameItems.fate("DUPSA","no_drop")==GameItems.Fate.LOOSE&&GameItems.fate(null,"no_drop")==GameItems.Fate.KEPT,"an artefact or a gift is safe only after a base");
        check(GameItems.fate("PERSONAL","none")==GameItems.Fate.KEPT&&GameItems.fate("PERSONAL_DROP","no_drop")==GameItems.Fate.PACKED&&GameItems.fate("DUPSA","personal_drop_on_get")==GameItems.Fate.PACKED,"personal things stay");
        System.out.println("GiftTests "+checks+" checks");
    }
}
