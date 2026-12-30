package szserver.net;

import java.util.*;
import java.util.function.Predicate;

/** Free character names for the "suggest a name" button: {count, script, word?} -> {"names":[...]}. */
final class NameIdeas {
    private static final int LIMIT=16;
    private static final String[][] LATIN={
        {"Old","Silent","Grey","Rusty","Lucky","Lone","Black","Wild","Cold","Quick","Blind","Iron","Dusty","Red","Sly"},
        {"Wolf","Raven","Bolt","Fox","Boar","Smith","Hunter","Ghost","Scout","Badger","Hawk","Miner","Pilot","Lynx","Crow"}};
    private static final String[][] CYRILLIC={
        {"Тихий","Серый","Старый","Рыжий","Хитрый","Дикий","Чёрный","Меткий","Шустрый","Ржавый","Хмурый","Ночной"},
        {"Волк","Ворон","Болт","Лис","Кабан","Кузнец","Охотник","Призрак","Барсук","Ястреб","Шахтёр","Лётчик","Филин"}};
    static Map<String,Object> reply(Map<String,String> p,Predicate<String> taken,Random random){
        int count;try{count=Math.max(1,Math.min(20,Integer.parseInt(p.getOrDefault("count","5"))));}catch(NumberFormatException e){count=5;}
        String word=AccountIdentity.strip(p.getOrDefault("word",""));
        // The client's own rules: 3 to 16 letters of one alphabet, the first one a capital, no digits.
        if(!word.matches("\\p{IsLatin}{2,12}|\\p{IsCyrillic}{2,12}"))word="";
        else word=word.substring(0,1).toUpperCase(Locale.ROOT)+word.substring(1);
        return Map.of("names",names(count,p.getOrDefault("script","both"),word,taken,random));
    }
    static List<String> names(int count,String script,String word,Predicate<String> taken,Random random){
        var out=new LinkedHashSet<String>();
        for(int tries=0;out.size()<count&&tries<count*40;tries++){
            boolean cyrillic=script.startsWith("cyr")||!script.startsWith("lat")&&random.nextBoolean();
            if(!word.isEmpty())cyrillic=Character.UnicodeScript.of(word.codePointAt(0))==Character.UnicodeScript.CYRILLIC;
            String[][] words=cyrillic?CYRILLIC:LATIN;
            String name=pick(words[0],random)+(word.isEmpty()?pick(words[1],random):word);
            if(name.length()<=LIMIT&&!taken.test(name))out.add(name);
        }
        return List.copyOf(out);
    }
    private static String pick(String[] words,Random random){return words[random.nextInt(words.length)];}
    private NameIdeas(){}
}
