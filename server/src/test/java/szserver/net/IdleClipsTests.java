package szserver.net;

import com.google.gson.JsonParser;
import java.util.*;

public final class IdleClipsTests {
    private static void check(boolean value,String message){if(!value)throw new AssertionError(message);}
    public static void main(String[] args){
        var two=IdleClips.list("npc_sanitar_base_anim:idle_unarmed|npc_sanitar_base_anim:idle_talking");
        var first=IdleClips.next(two,null,0,0);check(first.index()==0,"first clip");
        check(IdleClips.next(two,first,0,(long)28e9)==null,"cut short");
        var second=IdleClips.next(two,first,0,(long)30e9);check(second.index()==1,"second clip");
        check(IdleClips.next(two,second,0,second.until()).index()==0,"starts again");
        check(IdleClips.next(two,null,1,0).index()==1,"neighbours in step");
        var one=IdleClips.list("npc_sanitar_base_anim:guard_leader");check(IdleClips.next(one,IdleClips.next(one,null,5,0),5,Long.MAX_VALUE-1)==null,"single clip sent twice");
        for(String wrong:List.of("npc_sanitar_base_anim:nothing","|"))try{IdleClips.checked(wrong);throw new AssertionError("accepted "+wrong);}catch(IllegalArgumentException expected){}

        var people=JsonParser.parseString(LivingWorld.DEFAULTS).getAsJsonObject().getAsJsonArray("traders");
        for(var e:people){var p=e.getAsJsonObject();check(p.has("yaw"),"no direction: "+p);
            for(String key:List.of("pose","idle"))if(p.has(key))IdleClips.checked(p.get(key).getAsString());}
        // a world made by an older version
        var old=people.get(1).getAsJsonObject().deepCopy();for(String key:List.of("yaw","idle","weapon"))old.remove(key);
        LivingWorld.refresh(old);check(old.get("yaw").equals(people.get(1).getAsJsonObject().get("yaw")),"old world without directions");
        var own=old.deepCopy();own.remove("idle");own.addProperty("yaw",12);LivingWorld.refresh(own);check(own.get("yaw").getAsInt()==12&&!own.has("idle"),"own settings changed");
        // clothes: every look can be worn, an old world gets the present ones, a quest giver also his place
        for(var e:people){var p=e.getAsJsonObject();if(p.has("look")){var look=szserver.client.SuitLook.of(p.getAsJsonObject("look"));check(look.equals(szserver.client.SuitLook.of(look.json())),"look "+p);}}
        java.util.function.Function<String,com.google.gson.JsonObject> person=name->{for(var e:people)if(e.getAsJsonObject().get("name").getAsString().equals(name))return e.getAsJsonObject().deepCopy();throw new AssertionError(name);};
        var suit=person.apply("Созонка");var plain=suit.deepCopy();for(String key:List.of("yaw","idle","look"))plain.remove(key);plain.addProperty("armor",25167);LivingWorld.refresh(plain);
        check(plain.get("armor").equals(suit.get("armor"))&&plain.get("look").equals(suit.get("look")),"old world, old clothes");
        var table=person.apply("Монгол");table.addProperty("armor",25578);table.addProperty("x",-1347);table.addProperty("y",64.1);table.addProperty("z",-5282.1);var own2=table.deepCopy();own2.addProperty("x",-1340.5);
        LivingWorld.refresh(table);LivingWorld.refresh(own2);check(table.equals(person.apply("Монгол"))&&own2.get("x").getAsDouble()==-1340.5,"off the table, but nobody moved by hand");
        var camp=new com.google.gson.JsonObject();camp.addProperty("trader","buyer_yasli");camp.addProperty("x",4696.5);camp.addProperty("z",-4314.5);var valley=camp.deepCopy();valley.addProperty("x",6949.4);
        check(LivingWorld.gone(camp)&&!LivingWorld.gone(valley),"nobody at the technical spawn point");
        var giver=person.apply("Толстяк");var before=giver.deepCopy();for(String key:List.of("yaw","pose"))before.remove(key);before.addProperty("x",-1597.5);before.addProperty("z",-5033.5);LivingWorld.refresh(before);
        check(before.get("x").equals(giver.get("x"))&&before.get("pose").equals(giver.get("pose")),"quest giver stays in the old place");
        var faction=szserver.client.SuitLook.of(JsonParser.parseString("{\"faction\":\"duty\"}").getAsJsonObject());check(faction.motif()==19594&&faction.style()==0&&faction.paint().isEmpty(),"faction colours need the badge");
        for(String wrong:List.of("{\"paint\":\"A b\"}","{\"colour\":1}","{\"style\":99999}"))try{szserver.client.SuitLook.of(JsonParser.parseString(wrong).getAsJsonObject());throw new AssertionError("accepted "+wrong);}catch(IllegalArgumentException expected){}
        System.out.println("idle clips ok");
    }
}
