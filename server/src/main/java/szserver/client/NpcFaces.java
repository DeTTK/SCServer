package szserver.client;

import java.util.*;

/** Heads of the NPCs: names from stalkerplayer/skin_presets.json of the game. The same person always gets the same one. */
public final class NpcFaces {
    private static final List<String> OPEN=universal(1,2,3,4,5,6,7,8,9,10,11,16,17,18,19,20),MASKED=universal(12,13,14,15),ALL=universal(1,2,3,4,5,6,7,8,9,10,11,12,13,14,15,16,17,18,19,20);
    /** Characters of the story who have a head of their own. */
    private static final Map<String,String> NAMED=Map.ofEntries(own("Беринг","bering"),own("Чацкий","chatsky"),own("Давыдов","davydov"),own("Геллер","geller"),own("Гершель","gershel"),own("Годун","godun"),
        own("Желтуха","jeltuha"),own("Князев","knyazev"),own("Кондор","kondor"),own("Липа","lipa"),own("Митрополит","mitropolit"),own("Монгол","mongol"),own("Мюллер","muller"),own("Оракул","orakul"),
        own("Ромео","romeo"),own("Шаман","shaman"),own("Ворошилов","voroshilov"),own("Зигфрид","zigfrid"),own("Морг","morg"));

    private static Map.Entry<String,String> own(String name,String head){return Map.entry(name,"unique_"+head);}
    private static List<String> universal(int... numbers){var out=new ArrayList<String>();for(int n:numbers)out.add("universal_"+(n<10?"0":"")+n);return List.copyOf(out);}

    public static boolean valid(String head){return head!=null&&head.matches("[a-z0-9_]{3,40}");}
    public static String fighter(String id,String side){return pick(id,switch(side){case "bandits","merc","zivcas"->MASKED;case "scientists"->OPEN;default->ALL;});}
    public static String resident(String name,String place){String own=NAMED.get(name);return own!=null?own:pick(name+place,OPEN);}
    private static String pick(String key,List<String> all){int h=key.hashCode()*0x9E3779B9;return all.get(Math.floorMod(h^(h>>>16),all.size()));}
    private NpcFaces(){}
}
