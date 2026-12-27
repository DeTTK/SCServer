package szserver.net;

import java.nio.file.*;
import java.util.*;

public final class DialogueTests {
    private static void check(boolean ok,String what){if(!ok)throw new AssertionError(what);}
    public static void main(String[] args)throws Exception{
        var d=new Dialogues(null);check(d.ready(),"resource "+d.status());
        for(String side:List.of("stalkers","bandits","duty","freedom","covenant","merc"))for(String pool:List.of("greeting","thanks","refusal","stranger")){var l=d.any(pool,side);check(l!=null&&!l.text().isBlank(),pool+" "+side);}
        var boar=d.person("service_repairman",7309,-3164);check(boar.role().equals("mechanic")&&boar.base().equals("garage")&&!d.answers(boar).isEmpty(),"mechanic of the fire station "+boar.role()+" "+boar.base());
        var courier=d.person("service_postman",0,0);check(courier.role().equals("courier")&&courier.base().isEmpty()&&d.rumours(courier).isEmpty()&&d.rumour(courier,new HashSet<>())==null&&d.reputation(courier,7)==null&&!d.excuse().isBlank(),"unknown place");
        check(d.person("buyer_merc",0,0).faction().equals("merc")&&d.person("trader_rostok_bandit",0,0).faction().equals("bandits")&&d.person("signal_trader",0,0).role().equals("signals"),"guesses from the id");
        var heard=new HashSet<String>();var all=d.rumours(boar);for(int i=0;i<all.size();i++)check(heard.size()==i&&d.rumour(boar,heard)!=null,"no rumour twice");check(d.rumour(boar,heard)!=null&&heard.size()==1,"starts over");
        check(!d.reputation(boar,1).equals(d.reputation(boar,5))&&d.reputation(boar,99).equals(d.reputation(boar,5)),"reputation levels");
        check(Dialogues.narrated("a\nb").equals("s/a\ns/b"),"narrator lines");
        for(var list:List.of("supplier_rostok","buyer_rostok","trader_garage","service_researcher","service_auctioneer","service_postman","service_contracts"))for(var a:d.answers(d.person(list,0,0)))check(!a.question().isBlank()&&a.text().length()<2000,"answers "+list);
        // a recording in the dialog packet: named tags in the root compound
        byte[] plain=DialogPackets.dialogNbt(new DialogPackets.Dialog(5,"","t","",List.of())),spoken=DialogPackets.dialogNbt(new DialogPackets.Dialog(5,"","t","",List.of(),new String[]{"tutorial_3","event:/tutorial_3/all_persons/gans_obshhee","raw"}));
        check(spoken.length-plain.length==110,"voice entry "+(spoken.length-plain.length));
        Path file=Files.createTempDirectory("dialogues").resolve("dialogues.json");Files.writeString(file,"{");check(!new Dialogues(file).ready()&&new Dialogues(file).any("greeting","merc")==null,"broken file is reported");
        // texts of the installed game: found ones replace ours, missing ones leave ours
        Path game=Files.createTempDirectory("game").resolve("ru.lang");Files.writeString(game,"a.hello=\u00a7cHi\\nthere\nb=other\nc.level = Known\n");
        var texts=GameTexts.read(List.of(game),Set.of("a.hello","c.level","none"));check(texts.equals(Map.of("a.hello","Hi\nthere","c.level","Known")),"game texts "+texts);
        check(GameTexts.spoken("\ufeff1\r\n00:00:01,000 --> 00:00:02,000\r\nOne\r\ntwo\r\n\r\n2\r\n00:00:03,000 --> 00:00:04,000\r\nthree\r\n").equals("One two three"),"subtitle file");
        var mix=com.google.gson.JsonParser.parseString("{\"greeting\":{\"merc\":[{\"text\":\"x\"}],\"duty\":[{\"text\":\"y\"}]},\"reputation\":{\"csky\":[{\"level\":1,\"text\":\"z\"}]},\"excuses\":[\"e\"],\"npcs\":[{\"own\":[{\"key\":\"none\"},{\"key\":\"a.hello\",\"ms\":5}]}],\"game\":{\"greeting\":{\"merc\":[{\"key\":\"a.hello\"},{\"key\":\"none\"}],\"duty\":[{\"key\":\"none\"}]},\"reputation\":{\"csky\":[{\"level\":2,\"key\":\"c.level\"}]},\"excuses\":[{\"key\":\"none\"}]}}").getAsJsonObject();
        check(Dialogues.gameTexts(mix,texts)==3&&mix.getAsJsonObject("greeting").toString().equals("{\"merc\":[{\"text\":\"Hi\\nthere\"}],\"duty\":[{\"text\":\"y\"}]}")&&mix.getAsJsonObject("reputation").getAsJsonArray("csky").size()==2&&mix.getAsJsonArray("excuses").toString().equals("[\"e\"]")&&mix.getAsJsonArray("npcs").get(0).getAsJsonObject().getAsJsonArray("own").toString().equals("[{\"ms\":5,\"text\":\"Hi\\nthere\"}]"),"merged "+mix);
        // conversations: pages, factions, the nearest of two people with one name, broken files
        String talk="[{\"name\":\"A\",\"x\":0,\"z\":0,\"pages\":{\"start\":{\"text\":\"near\",\"replies\":[[\"q\",\"p\"],[\"bye\",\"leave\"]]},\"p\":{\"text\":\"t\",\"replies\":[[\"back\",\"start\"]]}}},{\"name\":\"A\",\"x\":50,\"z\":0,\"only\":[\"merc\"],\"pages\":{\"start\":{\"text\":\"far\",\"replies\":[[\"bye\",\"leave\"]]}}}]";
        Path world=Files.createTempDirectory("talks");Files.writeString(world.resolve("talks.json"),talk);var t=new Dialogues(world.resolve("dialogues.json"));
        check(t.ready()&&t.conversation("A",45,0,"merc").pages().get("start").text().equals("far")&&t.conversation("A",45,0,"duty").pages().get("start").text().equals("near")&&t.conversation("A",45,0,null).pages().get("start").text().equals("far"),"conversation by place and faction");
        check(t.conversation("B",0,0,null)==null&&t.conversation("A",500,0,null)==null,"nobody there");
        for(String bad:List.of("[{\"name\":\"A\",\"x\":0,\"z\":0,\"pages\":{\"start\":{\"text\":\"t\",\"replies\":[[\"q\",\"nowhere\"]]}}}]","[{\"name\":\"A\",\"x\":0,\"z\":0,\"pages\":{\"p\":{\"text\":\"t\",\"replies\":[[\"q\",\"leave\"]]}}}]"))
            try{Dialogues.conversations(com.google.gson.JsonParser.parseString(bad).getAsJsonArray());check(false,"accepted "+bad);}catch(IllegalArgumentException expected){}
        // hub traders: one config per side
        check(Traders.forSide("trader_rostok_stalker","merc").equals("trader_rostok_bandit")&&Traders.forSide("trader_sever_bandit","duty").equals("trader_sever_stalker")&&Traders.forSide("trader_garage","merc").equals("trader_garage")&&Traders.forSide("trader_rostok_stalker","").equals("trader_rostok_stalker"),"trader of the side");
        var ally=new Traders.Stock("t",0,List.of(),List.of(),"bandits",List.of(),List.of(),List.of(),true);var own=new Traders.Stock("t",0,List.of(),List.of(),"merc",List.of());
        check(ally.serves("merc")&&ally.serves("bandit")&&!ally.serves("duty")&&own.serves("merc")&&!own.serves("bandit")&&ally.empty(),"who a trader serves");
        System.out.println("Dialogue tests passed");
    }
}
