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
        System.out.println("Dialogue tests passed");
    }
}
