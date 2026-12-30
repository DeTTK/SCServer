package szserver.net;

import com.google.gson.JsonObject;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.Map;

/** Points of a New Year tree, the same sums as in the game (class 708689087). Values come from the item list and from stalker/newyeartree.json. */
final class NewYearScore {
    enum Kind {GENERIC,GARLAND,TINSEL,MAIN}
    /** score: for GENERIC and MAIN. bySet: value from this many hanging items of the set on, for TINSEL (points) and GARLAND (factor). */
    record Toy(String set,Kind kind,float score,Map<Integer,Float> bySet){}
    /** How fast merging pays less: limit = upgrade_bonus_limit, factor = diminishing_factor. */
    record Curve(float limit,float factor){}
    private static final Curve USUAL=new Curve(30,1);
    private final Map<String,Map<Kind,Curve>> curves=new HashMap<>();
    private final int[] levels;private final float snowmanFactor;

    NewYearScore(JsonObject config){
        for(var e:config.getAsJsonObject("toy_sets").entrySet()){
            var row=e.getValue().getAsJsonObject().getAsJsonObject("upgrade");var kinds=new EnumMap<Kind,Curve>(Kind.class);curves.put(e.getKey(),kinds);if(row==null)continue;
            for(var u:row.entrySet()){var c=u.getValue().getAsJsonObject();kinds.put(Kind.valueOf(u.getKey().toUpperCase(java.util.Locale.ROOT)),new Curve(c.get("upgrade_bonus_limit").getAsFloat(),c.get("diminishing_factor").getAsFloat()));}
        }
        var rows=config.getAsJsonArray("levels");levels=new int[rows.size()];for(int i=0;i<levels.length;i++)levels[i]=rows.get(i).getAsJsonObject().get("min_points").getAsInt();
        var factor=config.getAsJsonObject("snowman").get("snowmanToScoreFactor");snowmanFactor=factor==null?1:factor.getAsFloat();
    }
    /** Item row of type newyear/generic_toy, garland, tinsel or main_toy; null for anything else. */
    static Toy toy(JsonObject item){
        var type=item.get("type");if(type==null||!type.isJsonPrimitive())return null;
        Kind kind=switch(type.getAsString()){case "newyear/generic_toy"->Kind.GENERIC;case "newyear/garland"->Kind.GARLAND;case "newyear/tinsel"->Kind.TINSEL;case "newyear/main_toy"->Kind.MAIN;default->null;};
        if(kind==null)return null;
        String key=kind==Kind.GARLAND?"toy_score_mul_for_set_count_":"toy_score_for_set_count_";var bySet=new HashMap<Integer,Float>();
        for(var e:item.entrySet())if(e.getKey().startsWith(key))bySet.put(Integer.parseInt(e.getKey().substring(key.length())),e.getValue().getAsFloat());
        return new Toy(item.get("toy_set").getAsString(),kind,item.has("toy_score")?item.get("toy_score").getAsFloat():0,bySet);
    }
    /** Toys put into one item -> its level; one toy is level 0, every next level needs twice as many. */
    static int level(int invested){return 31-Integer.numberOfLeadingZeros(invested);}
    /** Kind of toy that fits this place of the tree. */
    static Kind place(int slot){return slot==0?Kind.MAIN:slot<4?Kind.TINSEL:slot<6?Kind.GARLAND:Kind.GENERIC;}

    float bonus(String set,Kind kind,int level){
        var c=curves.getOrDefault(set,Map.of()).getOrDefault(kind,USUAL);double last=1/Math.pow(c.limit+1f,c.factor);float sum=0;
        for(int i=1;i<=level;i++)sum+=(float)((1/Math.pow(Math.min(c.limit-1f,i)+1f,c.factor)-last)/(1-last));
        return sum;
    }
    /** pairs: {item, toys put into it} x 14, as in the packets. */
    int toys(int[] pairs,Map<Integer,Toy> toys){
        var count=new HashMap<String,Integer>();
        for(int i=0;i<pairs.length;i+=2){var t=toys.get(pairs[i]);if(t!=null)count.merge(t.set,1,Integer::sum);}
        int sum=0;float factor=0;
        for(int i=0;i<pairs.length;i+=2){
            var t=toys.get(pairs[i]);if(t==null)continue;float b=bonus(t.set,t.kind,level(pairs[i+1])),best=t.kind==Kind.GARLAND?1:0;
            if(t.kind==Kind.GARLAND||t.kind==Kind.TINSEL)for(var e:t.bySet.entrySet())if(e.getKey()<=count.get(t.set))best=Math.max(best,e.getValue());
            if(t.kind==Kind.GARLAND)factor+=best+best*b-1;else{float v=t.kind==Kind.TINSEL?best:t.score;sum+=(int)(v+v*b);}
        }
        return (int)((float)sum*(factor+1));
    }
    int snowman(int fed){return Math.round(fed*snowmanFactor);}
    /** What the Java client shows. */
    int kitTotal(int toys,int fed){return toys+snowman(fed);}
    /** What the Rust client shows: best = highest toy points so far, bonus = extra event points (black caviar). */
    int rustTotal(int toys,int fed,int best,int bonus){return Math.max(toys,best)+snowman(fed)+bonus;}
    /** Level from 0. */
    int treeLevel(int points){int at=0;for(int i=0;i<levels.length;i++)if(levels[i]<=points)at=i;return at;}
    /** Length in centimetres as the snowman screen writes it. */
    static float carrot(int fed){return 10+(float)Math.sqrt(fed*.055f);}
}
