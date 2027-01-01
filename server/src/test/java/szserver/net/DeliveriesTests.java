package szserver.net;

import java.nio.file.*;
import java.util.*;
import szserver.inventory.*;

/** Storm deliveries, the gift thief and exchanges limited per person. */
public final class DeliveriesTests {
    private static int checks;
    private static void check(boolean ok,String name){checks++;if(!ok)throw new AssertionError(name);}
    private static Inventory.Address bag(int n){return new Inventory.Address(1,0,n);}

    public static void main(String[] args)throws Exception{
        Path dir=Files.createTempDirectory("deliveries-");
        try{
            long now=1_798_600_000_000L;UUID me=UUID.randomUUID();visitors(dir,me,now);
            if(DeliveriesTests.class.getResource("newyear/deliveries.json")==null){System.out.println("DeliveriesTests "+checks+" checks, no delivery places in this build");return;}
            var d=new Deliveries(dir.resolve("deliveries.json"));
            for(String base:List.of("rostok","garage","foton2","merc","duty","freedom","covenant")){
                var cards=d.offers(base,now);int many=Deliveries.cards(base).length;check(cards.size()==many&&cards.stream().map(Deliveries.Offer::number).distinct().count()==many,base+" cards");check(cards.equals(d.offers(base,now)),"the same cards all day");
                int[] sizes=new int[3];for(var o:cards){sizes[o.crate()-31915]++;check(o.seconds()>=180&&o.distance()<2800&&o.money()>=3000&&o.deposit()>=2000,base+" card "+o);}
                check(base.equals("garage")||base.equals("foton2")?Arrays.equals(sizes,new int[]{0,3,5}):Arrays.equals(sizes,new int[]{2,1,many-3}),base+" crates "+Arrays.toString(sizes));
                var nearest=cards.stream().min(Comparator.comparingDouble(Deliveries.Offer::distance)).get();check(nearest.crate()==(sizes[0]>0?31915:31916),"the shortest way has the smallest crate");
                var board=ContractPackets.readList(d.window(base,me,0,null,null,now));check(board.slots().size()==many&&board.id().startsWith(Deliveries.BOARD),"window of "+base);
            }
            for(int day=0;day<5;day++)check(d.offers("rostok",now+day*86_400_000L).stream().filter(o->o.drop().seen()).map(Deliveries.Offer::drop).distinct().count()==4,"known receivers every day");
            check(d.base(-1594,-5020).equals("rostok")&&d.base(0,0)==null,"courier");
            var first=d.offers("rostok",now).get(0);check(d.offer("rostok",first.id(),now).equals(first)&&d.offer("garage",first.id(),now)==null,"card by id");
            check(d.receiver(first.drop().at().x(),first.drop().at().z())==first.drop(),"receiver");
            d.use(me,first,now);check(d.used(me,first,now),"once a day");
            var again=new Deliveries(dir.resolve("deliveries.json"));check(again.error.isEmpty(),again.error);
            check(!d.used(me,first,Deliveries.nextDay(now)+1),"a new day");
            check(Deliveries.day(Deliveries.nextDay(now))==Deliveries.day(now)+1&&Math.floorMod(Deliveries.nextDay(now),86_400_000L)==7_200_000L,"05:00 in Moscow");

            Path file=dir.resolve("definitions.json");Files.writeString(file,"{\"1\":{\"type\":\"backpack\",\"slot_size\":\"1x1\",\"stack_size\":1},\"31918\":{\"type\":\"backpack\",\"slot_size\":\"1x1\",\"stack_size\":1},\"2\":{\"type\":\"misc\",\"slot_size\":\"1x1\",\"stack_size\":10}}");
            var catalog=TestCatalog.current(file);var worn=new ItemStack(1,1,0,new byte[]{4}).geometry(1,1);var pack=new ItemStack(31918,1,0,new byte[0]).geometry(1,1);
            var mine=new Inventory(catalog).give(new ItemStack(2,3,0,new byte[0])).after();mine=mine.replace(Map.of(Deliveries.BACK,worn),0).after();
            var loaded=mine.replace(Deliveries.load(mine,pack),0).after();check(Deliveries.pack(loaded.at(Deliveries.BACK)),"the pack is on the back");
            check(loaded.items().values().stream().anyMatch(i->i.id()==1),"the backpack is kept");
            var back=loaded.replace(Deliveries.unload(loaded,worn),0).after();check(back.at(Deliveries.BACK)!=null&&back.at(Deliveries.BACK).id()==1&&back.items().size()==mine.items().size(),"the backpack is on again");
            System.out.println("DeliveriesTests "+checks+" checks");
        }finally{try(var all=Files.walk(dir)){for(var p:all.sorted(Comparator.reverseOrder()).toList())Files.deleteIfExists(p);}}
    }
    private static void visitors(Path dir,UUID me,long now)throws Exception{
        var g=new Grinch(new Random(7));g.tick(now);check(count(g)==2,"one on the dump, one at the forge");
        int at=here(g);g.next(now);check(count(g)==2&&here(g)!=at,"he moves on");
        int seen=0;for(long t=now;t<now+6*3_600_000L;t+=30_000){g.tick(t);int c=count(g);check(c<=2,"one per location");seen+=c;}
        check(seen>720&&seen<1440,"he is away for a while "+seen);check(g.describe(now).size()==2,"places");

        var limits=new PersonalLimits(dir.resolve("limits.json"));var one=new PersonalLimits.Limit("ny27_sweater",1);
        check(limits.left(me,null)==Integer.MAX_VALUE&&limits.left(me,one)==1,"open");limits.use(me,one,1);
        var read=new PersonalLimits(dir.resolve("limits.json"));check(read.error().isEmpty()&&read.left(me,one)==0&&read.left(UUID.randomUUID(),one)==1,"kept per person");
    }
    private static int count(Grinch g){int n=0;for(int i=0;i<g.spots.size();i++)if(g.here(i))n++;return n;}
    private static int here(Grinch g){for(int i=0;i<g.spots.size();i++)if(g.here(i))return i;return -1;}
}
