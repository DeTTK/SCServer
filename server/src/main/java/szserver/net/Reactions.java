package szserver.net;

import java.util.*;

/**
 * "Reaction" of artefacts and medicine (handbook stats/dopolnitelnye-effekty.md): damage of one kind gives its value to vitality and
 * stamina recovery for 20 seconds; different kinds add up.
 */
final class Reactions {
    private static final long LASTS=20_000;
    private static final Map<String,String> KEYS=Map.of("BURN","reaction_to_burn","CHEMICAL_BURN","reaction_to_chemical_burn",
        "ELECTROSHOCK","reaction_to_electroshock","TEAR","reaction_to_tear");
    private final Map<String,Long> until=new HashMap<>();

    /** The kind of damage behind a cause of death; anomalies know their own kind. */
    static String channel(DeathSource cause){
        return cause==null?"":switch(cause.key()){case "burn"->"BURN";case "mob","melee"->"TEAR";default->"";};
    }
    /** @return true when the totals change */
    boolean hit(String channel,Map<String,Float> stats,long now){
        String key=KEYS.get(channel);if(key==null||stats.getOrDefault(key,0f)==0)return false;
        Long before=until.put(key,now+LASTS);return before==null||before<=now;
    }
    boolean ended(long now){return until.values().removeIf(end->end<=now);}
    void clear(){until.clear();}
    Map<String,Float> add(Map<String,Float> stats,long now){
        float sum=0;for(var e:until.entrySet())if(e.getValue()>now)sum+=stats.getOrDefault(e.getKey(),0f);
        if(sum==0)return stats;
        var all=new TreeMap<>(stats);all.merge("health_bonus",sum,Float::sum);all.merge("stamina_regeneration_bonus",sum,Float::sum);return Map.copyOf(all);
    }
}
