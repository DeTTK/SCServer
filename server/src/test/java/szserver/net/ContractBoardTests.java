package szserver.net;

import java.nio.file.*;
import java.util.*;

/** Tasks of the notice boards. */
public final class ContractBoardTests {
    private static void check(boolean ok,String what){if(!ok)throw new AssertionError(what);}
    private static final long HOUR=3_600_000L,DAY=24*HOUR;
    public static void main(String[] args)throws Exception{
        ContractPackets.main(new String[0]);
        // boards change at 05:00 Moscow time, weekly ones on Wednesday
        long friday=java.time.Instant.parse("2026-12-25T12:00:00Z").toEpochMilli();
        check(Contracts.change(friday,false)==java.time.Instant.parse("2026-12-26T02:00:00Z").toEpochMilli(),"daily change");
        check(Contracts.change(java.time.Instant.parse("2026-12-25T01:59:59Z").toEpochMilli(),false)==java.time.Instant.parse("2026-12-25T02:00:00Z").toEpochMilli(),"just before the change");
        check(Contracts.change(friday,true)==java.time.Instant.parse("2026-12-30T02:00:00Z").toEpochMilli(),"weekly change is a Wednesday");

        Path dir=Files.createTempDirectory("boards");var c=new Contracts(dir.resolve("contracts.json"),dir.resolve("contracts-state.json"));
        check("".equals(c.status().get("error"))&&!Files.exists(dir.resolve("contracts.json"))&&Files.exists(dir.resolve("contract-boards.json")),"defaults "+c.status());
        check((long)c.status().get("onBoards")>60,"tasks on boards");
        UUID me=new UUID(1,2),other=new UUID(3,4);
        for(var b:NoticeBoards.all()){
            check(NoticeBoards.of(b.place())==b&&NoticeBoards.of(b.object())==b&&NoticeBoards.near(b.at().x()+3,b.at().z(),8)==b,"board "+b.place());
            var places=c.board(me,b.place(),"stalker",friday);check(places.size()>=6&&places.stream().allMatch(p->p.def()!=null&&p.active()==null&&p.until()>friday),"offers "+b.place()+" "+places.size());
            check(places.stream().map(p->p.def().id()).distinct().count()==places.size()&&places.stream().map(Contracts.Place::id).distinct().count()==places.size(),"no task twice "+b.place());
            byte[] body=NoticeBoards.window(b,3,places,false,"",p->"цель",p->null,name->7);var back=ContractPackets.readList(body);
            check(back.id().equals("board:"+b.place())&&back.level()==3&&back.slots().size()==places.size()&&back.slots().get(0).status()==ContractPackets.AVAILABLE&&back.slots().get(0).contract().reward().fixed().size()>=2,"window "+b.place());
            check(NoticeBoards.window(b,3,places,true,"занято",p->"цель",p->null,name->-1).length>100,"full window");
        }
        check(NoticeBoards.of("csky")==null&&!NoticeBoards.reach(null,new double[]{0,0,0})&&NoticeBoards.reach(NoticeBoards.of("merc"),new double[]{4788.8,69,-4821.4})&&!NoticeBoards.reach(NoticeBoards.of("merc"),new double[]{4788.8,69,-4810}),"reach");
        check(c.board(me,"rostok","bandit",friday).stream().noneMatch(p->p.def().posting().side().equals("stalker")),"side tasks");
        check(c.board(me,"garage","",friday).stream().map(p->p.def().id()).toList().equals(c.board(other,"garage","",friday+HOUR).stream().map(p->p.def().id()).toList()),"same offers all day");

        // accept, change of the day, cancel, empty place
        var first=c.board(me,"garage","",friday).get(0);check(c.take(me,"garage","",first.id(),friday)==null&&c.take(me,"garage","",first.id(),friday)!=null&&c.take(me,"garage","",new UUID(9,9),friday)!=null,"take once");
        var again=c.board(me,"garage","",friday+3*DAY).get(0);check(again.active()!=null&&again.def().id().equals(first.def().id()),"taken task survives the change");
        check(c.board(me,"garage","",friday+3*DAY).stream().map(p->p.def().id()).distinct().count()==c.board(me,"garage","",friday+3*DAY).size(),"no copy of the taken one on offer");
        var second=c.board(me,"garage","",friday).get(1);check(c.refuse(me,"garage","",second.id(),friday)==null&&c.board(me,"garage","",friday+HOUR).get(1).def()==null&&c.take(me,"garage","",second.id(),friday)!=null,"refused place stays empty");
        check(c.board(me,"garage","",friday+DAY).get(1).def()!=null&&c.board(other,"garage","",friday).get(1).def()!=null,"until the change, and only for this character");
        check(c.refuse(me,"garage","",first.id(),friday)!=null&&c.active(me).isEmpty()&&c.board(me,"garage","",friday).get(0).def()==null,"cancel");
        int taken=0;for(var b:NoticeBoards.all())for(var p:c.board(other,b.place(),"",friday))if(c.take(other,b.place(),"",p.id(),friday)==null)taken++;check(taken==c.maxActive(),"limit "+taken);

        // progress: kills by kind and place, dens, daily tasks, carried items
        Files.writeString(dir.resolve("small.json"),"");UUID hunter=new UUID(5,6);
        Files.writeString(dir.resolve("contract-boards.json"),"""
            {"dailyPlaces":4,"weeklyPlaces":1,"maxActive":5,"contracts":[
             {"id":"a","boards":["merc"],"kind":"kill","target":"boar","count":2,"reward":10,"area":["Янов"]},
             {"id":"b","boards":["merc"],"kind":"den","target":"zombie","count":1,"reward":10,"items":{"31006":3}},
             {"id":"c","boards":["merc"],"kind":"fetch","target":"misc.dead_eye","count":2,"reward":10,"carrier":"zombie","drop":1},
             {"id":"d","boards":["merc"],"kind":"kill","target":"mutant","count":1,"reward":10},
             {"id":"w","boards":["merc"],"kind":"tasks","count":2,"reward":10,"weekly":true}]}""");
        c.reload();for(var p:c.board(hunter,"merc","",friday))check(c.take(hunter,"merc","",p.id(),friday)==null,"take "+p.def().id());check(c.active(hunter).size()==5,"all taken");
        check(c.onKill(hunter,"boar","mutant","Затон").size()==1&&c.onKill(hunter,"boar","mutant","Янов").size()==1&&c.onKill(hunter,null,"zombie","Янов").isEmpty(),"location and kind");
        var done=c.onKill(hunter,"boar","mutant","Янов");check(done.size()==1&&done.get(0).completed()&&c.onKill(hunter,"boar","mutant","Янов").isEmpty(),"finished ones stop counting");
        check(c.onDen(hunter,"dog","mutant",null).isEmpty()&&c.onDen(hunter,null,"zombie",null).get(0).completed(),"den");
        check(c.carried(hunter,null,"zombie",new Random()).equals(List.of("misc.dead_eye"))&&c.carried(hunter,"dog","mutant",new Random()).isEmpty()&&c.fetches(hunter,"board:merc").size()==1,"carried items");
        check(c.finish(hunter,"merc/a")&&!c.finish(hunter,"merc/a")&&c.onTask(hunter).get(0).active().progress==1&&c.completedBy(hunter)==1,"paid once");
        long now=System.currentTimeMillis();var after=new Contracts(dir.resolve("contracts.json"),dir.resolve("contracts-state.json"));
        var patch = new com.google.gson.JsonObject();
        c.drainChanges(patch);
        var rows = new java.util.HashMap<String,com.google.gson.JsonObject>();
        patch.entrySet().forEach(e -> rows.put(e.getKey(),e.getValue().getAsJsonObject()));
        after.restore(rows);
        check(after.active(hunter).size()==4&&after.active(hunter).stream().allMatch(a->a.slot>=0)&&after.board(hunter,"merc","",now).stream().filter(p->p.def()==null).count()==1,"state survives a restart");

        // contracts from traders can still be finished; bad files are rejected
        Files.writeString(dir.resolve("contracts.json"),"{\"maxActive\":3,\"offersPerTrader\":3,\"contracts\":[{\"id\":\"old\",\"title\":\"Шавки\",\"kind\":\"kill\",\"target\":\"dog\",\"count\":6,\"reward\":3000}]}");
        check(c.reload().contains("5")&&c.def("old")!=null&&!c.def("old").board()&&Contracts.objective(c.def("old"),2,null).equals("Убить шавок: 2/6"),"old contracts");
        for(String bad:List.of("{\"contracts\":[{\"id\":\"x\",\"boards\":[\"csky\"],\"target\":\"dog\",\"count\":1,\"reward\":1}]}","{\"contracts\":[{\"id\":\"x\",\"boards\":[\"merc\"],\"target\":\"dragon\",\"count\":1,\"reward\":1}]}","{\"contracts\":[{\"id\":\"x\",\"target\":\"dog\",\"count\":1,\"reward\":1}]}")){
            Files.writeString(dir.resolve("contract-boards.json"),bad);try{c.reload();check(false,"accepted "+bad);}catch(IllegalStateException expected){}}
        check(c.def("merc/b")!=null,"a bad file keeps the old tasks");

        // tracked side quest: an attribute the kit does not have, alone and merged with others
        for(var values:List.of(Map.of(10000+RustEntities.ACTIVE_SIDE_QUEST,QuestPackets.activeQuestValue(0x2e173)),Map.of(3,new byte[]{66,0,0,0},10000+RustEntities.ACTIVE_SIDE_QUEST,QuestPackets.activeQuestValue(0x2e173)))){
            String kit=new String(GamePackets.attributes(7,0,values),java.nio.charset.StandardCharsets.ISO_8859_1);byte[] body=kit.substring(kit.indexOf("456314467")+9).getBytes(java.nio.charset.StandardCharsets.ISO_8859_1);
            check(java.util.HexFormat.of().formatHex(RustEntities.entityUpdateBatch(body,RustEntities.FIRST)).contains("009e000002e173"),"side quest attribute "+values.keySet());}
        System.out.println("Contract board tests passed");
    }
}
