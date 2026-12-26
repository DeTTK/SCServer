package szserver.net;

import com.google.gson.*;
import java.nio.file.*;
import java.util.*;

public final class ReputationTests {
    private static int checks;
    private static void check(boolean ok,String what){checks++;if(!ok)throw new AssertionError(what);}
    public static void main(String[] args)throws Exception{
        Path dir=Path.of(args[0]),configs=dir.resolve("configs"),at=configs.resolve("assets/stalker");Files.createDirectories(at);
        String level="{\"perks\":[[\"mechanic\",\"x.perk.repair_cost_%d\",\"i\"],[\"researcher\",\"x.perk.research_cost_%d\",\"i\"]]}";
        Files.writeString(at.resolve("settlements.json"),"{\"settlements\":{"
            +"\"csky\":{\"unlocalizedTitle\":\"t\",\"faction\":\"settlement_stalkers_csky\",\"allianceId\":\"stalkers\",\"levels\":{\"2\":{},\"3\":"+level.formatted(2,10)+",\"4\":{},\"5\":"+level.formatted(4,15)+"}},"
            +"\"rostok\":{\"unlocalizedTitle\":\"t\",\"faction\":\"settlement_rostok\",\"levels\":{\"2\":{},\"3\":"+level.formatted(10,30)+",\"4\":{},\"5\":{},\"6\":{},\"7\":{}}},"
            +"\"bar_sever\":{\"unlocalizedTitle\":\"t\",\"faction\":\"settlement_wnorth\",\"levels\":{\"2\":{},\"10\":{}}},\"hangar\":{\"faction\":\"settlement_rostok\"}}}");
        Path rules=dir.resolve("reputation-rules.json"),state=dir.resolve("reputation.json");UUID me=new UUID(1,2),other=new UUID(3,4);
        var r=new Reputation(configs,rules,state);check(r.status().get("error").equals(""),"rules "+r.status());check(r.bases().size()==3,"bases with levels");

        check(r.level(me,"csky")==1&&r.points(me,"csky")==0,"starts at level 1");
        check(r.add(me,"csky",49).after()==1,"49 points");var up=r.add(me,"csky",1);check(up.levelUp()&&up.after()==2,"level 2 at 50");
        check(r.level(me,"rostok")==1&&r.level(other,"csky")==1,"per base and player");
        r.add(me,"csky",1_000_000);check(r.points(me,"csky")==1600&&r.level(me,"csky")==5&&r.add(me,"csky",5)==null,"stops at the highest level");
        check(r.add(me,"hangar",5)==null&&r.add(me,null,5)==null&&r.add(me,"csky",0)==null,"nothing to add");
        check(r.repairDiscount(me)==.04&&r.researchDiscount(me)==.15,"best perk of the base");
        r.set(me,"rostok",400);check(r.level(me,"rostok")==3&&r.repairDiscount(me)==.10&&r.researchDiscount(me)==.30,"best base counts, not the sum");check(r.repairDiscount(other)==0,"others pay in full");

        check("csky".equals(Reputation.baseFor("bolota","stalker"))&&"lodochnaya".equals(Reputation.baseFor("bolota","merc")),"south by side");
        check("rostok".equals(Reputation.baseFor("les","bandit"))&&"duty".equals(Reputation.baseFor("mines","duty"))&&"rostok".equals(Reputation.baseFor("mines","stalker"))&&Reputation.baseFor(null,"duty")==null,"north by faction");
        check(r.den(other,"stalker","bolota").points()==10&&r.den(other,"stalker","yama").points()==18,"farther dens give more");
        check(r.taskPoints("csky",false)==6&&r.taskPoints("csky",true)==30&&r.taskPoints("nowhere",false)==0&&r.questPoints("mission_krovosos_duty")==22,"tasks and quests");
        check(Reputation.levelKey(r.base("csky"),1).endsWith("csky.relation.0")&&Reputation.levelKey(r.base("bar_sever"),1).endsWith("wnorth.relation.1"),"level names");

        var rule="{\"type\":\"requiredFactionLevel\",\"faction\":\"settlement_%s\",\"level\":%d,\"description\":\"%s\",\"index\":\"%s\"}";
        String a=rule.formatted("stalkers_csky",3,"why.a","A"),b=rule.formatted("rostok",7,"why.b","B");
        var all=Reputation.access(JsonParser.parseString("["+a+","+b+"]"));check(all.missing(r.levels(me),"stalker").equals(List.of("why.b"))&&all.missing(r.levels(other),"stalker").size()==2,"list: all rules");
        var any=Reputation.access(JsonParser.parseString("{\"rules\":["+a+","+b+"],\"operator\":\"expression\",\"expression\":\"A|B\"}"));check(any.allows(r.levels(me),"stalker")&&any.missing(r.levels(other),"stalker").equals(List.of("why.a")),"expression |");
        var both=Reputation.access(JsonParser.parseString("{\"rules\":["+a+","+b+"],\"operator\":\"expression\",\"expression\":\"A&B\"}"));check(!both.allows(r.levels(me),"stalker"),"expression &");
        check(Reputation.access(JsonParser.parseString("[]"))==null&&Reputation.access(JsonParser.parseString("[{\"type\":\"quest\"}]"))==null,"other rules do not lock");
        var described=Reputation.access(JsonParser.parseString("[{\"type\":\"requiredFactionLevel\",\"faction\":\"nowhere\",\"level\":2,\"description\":{\"key\":\"k\",\"args\":{\"level\":2}}}]"));check(described.missing(f->0,"stalker").equals(List.of(Reputation.LOW)),"description with values");

        var steps=Reputation.discounts(JsonParser.parseString("[{\"accessRules\":["+a+"],\"amount\":0.1},{\"accessRules\":["+b+"],\"amount\":0.3}]"));
        var locked=new Traders.Terms(Reputation.access(JsonParser.parseString("["+b+"]")),false);var fixed=new Traders.Terms(null,true);
        var stock=new Traders.Stock("t",2,List.of(new Traders.Offer(1,1,1000,"a",0),new Traders.Offer(2,1,1000,"b",0,locked,List.of()),new Traders.Offer(2,1,1500,"b",0),new Traders.Offer(3,1,1000,"c",0,locked,List.of()),new Traders.Offer(4,1,1000,"d",0,fixed,List.of())),
            List.of(new Traders.Offer(5,1,99,"e",0),new Traders.Offer(6,1,100,"f",0,fixed,List.of())),null,List.of(),steps,steps);
        var plain=Traders.view(stock,r.levels(other),"stalker");check(plain.sold().size()==4&&plain.sold().get(0).price()==1000&&plain.bought().get(0).price()==99,"no reputation, full price");
        var mine=Traders.view(stock,r.levels(me),"stalker");check(mine.sold().get(0).price()==900&&mine.sold().get(3).price()==1000,"discount, except fixed prices");
        check(mine.sold().get(1).item()==2&&mine.sold().get(1).price()==1350&&mine.sold().get(1).locks().isEmpty(),"open offer wins over a locked one");
        check(mine.sold().get(2).locks().equals(List.of("why.b")),"locked goods say why");check(mine.bought().get(0).price()==108&&mine.bought().get(1).price()==100,"better price for finds only");
        check(Traders.open(1,mine).length>50,"window");

        r.close();var again=new Reputation(configs,rules,state);check(again.points(me,"csky")==1600&&again.points(other,"csky")==10,"saved");
        Files.writeString(rules,"{\"factor\":2,\"levels\":{\"csky\":[0,10,20,30,40],\"rostok\":[0,5,5]}}");var own=new Reputation(configs,rules,state);
        check(own.level(other,"csky")==2&&own.den(other,"stalker","bolota").points()==20&&own.base("rostok").levels()[1]==100&&!own.status().get("error").equals(""),"own rules, a wrong list is refused");
        Files.writeString(state,"{");var broken=new Reputation(configs,rules,state);check(broken.points(me,"csky")==0&&Files.exists(dir.resolve("reputation.json.broken")),"broken file is kept aside");
        System.out.println("PASS reputation: "+checks+" checks");
    }
}
