package szserver.net;

import java.nio.file.*;
import java.util.*;

/** NPC quests: order of steps, progress, offers, restart. */
public final class NpcQuestTests {
    private static void check(boolean ok,String what){if(!ok)throw new AssertionError(what);}
    private static final String DATA="""
        {"quests":[
         {"id":"rats","title":"Крысы","giver":"Стиглиц","steps":[{"kind":"kill","target":"dog|tushkan","count":2,"location":"Бар"},{"kind":"fetch","item":"bolt","count":3},{"kind":"deliver","npc":"Шифр","item":"bolt","count":3},{"kind":"visit","at":[10,60,10],"radius":5},{"kind":"spots","count":2,"points":[[0,60,0],[1,60,0],[50,60,0]]}],"reward":{"money":1000,"items":[{"id":"medkit","count":2}]}},
         {"id":"second","title":"Дальше","giver":"Стиглиц","after":["rats"],"steps":[{"kind":"talk","npc":"Шифр"}]},
         {"id":"side","title":"Для своих","giver":"Стиглиц","faction":"merc","repeatHours":1,"steps":[{"kind":"talk","npc":"Стиглиц"}]}]}
        """;
    public static void main(String[] args)throws Exception{
        Path dir=Files.createTempDirectory("npc-quests"),data=dir.resolve("quests.json"),state=dir.resolve("state.json");
        try{
            Files.writeString(data,DATA);UUID ch=UUID.randomUUID();long now=1_000_000_000L;
            try(var q=new NpcQuests(data,state)){
                check(q.ready(),"data: "+q.status());
                check(q.def("rats").steps().size()==6&&q.def("rats").steps().get(5).npc().equals("Стиглиц"),"a quest ends with its giver");
                check(q.def("second").steps().size()==1&&q.def("side").steps().size()==1,"no second last step");
                check(ids(q.offers(ch,"стиглиц","stalker",now)).equals(List.of("rats")),"offers for a stalker");
                check(ids(q.offers(ch,"Стиглиц","merc",now)).equals(List.of("rats","side")),"offers for a mercenary");
                check(q.offers(ch,"Шифр","merc",now).isEmpty()&&!q.take(ch,"second","merc",now)&&!q.take(ch,"side","stalker",now),"what is not offered cannot be taken");
                check(q.take(ch,"rats","stalker",now)&&!q.take(ch,"rats","stalker",now),"taken once");
                check(q.kill(ch,"boar","mutant",Set.of("Бар")).isEmpty()&&q.kill(ch,"tushkan","mutant",Set.of("Свалка")).isEmpty(),"wrong animal or wrong place");
                var a=q.kill(ch,"tushkan","mutant",Set.of("Бар")).get(0);check(a.progress==1,"first kill");
            }
            try(var q=new NpcQuests(data,state)){
                var a=q.active(ch).get(0);check(a.step==0&&a.progress==1,"kept over a restart");
                q.kill(ch,"tushkan","mutant",Set.of("Бар"));check(a.progress==2&&q.kill(ch,"tushkan","mutant",Set.of("Бар")).isEmpty(),"no kill beyond the number");
                check(!q.advance(ch,"rats",1,now)&&a.step==0,"a late call for another step does nothing");
                check(!q.advance(ch,"rats",0,now)&&a.step==1&&a.progress==0,"second step");
                check(q.waiting(ch,"Шифр").isEmpty(),"nobody waits while searching");q.advance(ch,"rats",1,now);
                check(q.waiting(ch,"Шифр").size()==1&&q.waiting(ch,"Стиглиц").isEmpty(),"goods go to the other NPC");q.advance(ch,"rats",2,now);
                check(q.reached(ch,30,60,10).isEmpty()&&q.reached(ch,10,200,10).isEmpty()&&q.reached(ch,12,61,9).size()==1,"place");q.advance(ch,"rats",3,now);
                check(q.gathered(ch,100,60,0).isEmpty()&&q.gathered(ch,.5,61,0).size()==1&&a.progress==1&&q.open(a,49,0).get(0).x()==50,"first spot");q.close();
                try(var again=new NpcQuests(data,state)){check(again.active(ch).get(0).used.equals(Set.of(0)),"used spots are kept");}
                check(q.gathered(ch,.5,61,0).size()==1&&a.progress==2&&q.gathered(ch,50,60,0).isEmpty(),"every spot once, no more than asked");q.advance(ch,"rats",4,now);
                check(q.waiting(ch,"Стиглиц").size()==1&&q.advance(ch,"rats",5,now)&&q.active(ch).isEmpty(),"finished");
                check(ids(q.offers(ch,"Стиглиц","stalker",now)).equals(List.of("second")),"the next one opens, the first does not come back");
                check(q.take(ch,"side","merc",now)&&q.advance(ch,"side",0,now)&&ids(q.offers(ch,"Стиглиц","merc",now+3_599_000)).equals(List.of("second"))&&ids(q.offers(ch,"Стиглиц","merc",now+3_600_000)).equals(List.of("second","side")),"repeats after an hour");
                check(q.take(ch,"second","merc",now)&&q.drop(ch,"second")&&!q.drop(ch,"second"),"dropped");
            }
            for(String bad:List.of("{\"id\":\"x\",\"giver\":\"А\",\"steps\":[]}","{\"id\":\"x\",\"giver\":\"А\",\"steps\":[{\"kind\":\"dance\"}]}","{\"id\":\"x\",\"giver\":\"А\",\"after\":[\"nothing\"],\"steps\":[{\"kind\":\"talk\",\"npc\":\"Б\"}]}")){
                Files.writeString(data,"{\"quests\":["+bad+"]}");try(var q=new NpcQuests(data,null)){check(!q.ready(),"accepted: "+bad);}}
        }finally{try(var files=Files.list(dir)){for(Path p:files.toList())Files.delete(p);}Files.delete(dir);}
        System.out.println("PASS npc quests");
    }
    private static List<String> ids(List<NpcQuests.Def> list){return list.stream().map(NpcQuests.Def::id).toList();}
}
