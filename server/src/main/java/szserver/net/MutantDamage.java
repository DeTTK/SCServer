package szserver.net;

import com.google.gson.JsonObject;

/**
 * Damage factor against mutants: 0.9 + 0.5 * stopping power / 100, times "mobs_damage_multiplier" of the weapon and the round
 * (percentage), for knives "mutant_damage_mod" and "npc_damage_mod". Stopping power = weapon + round * pellets.
 */
final class MutantDamage {
    static double bullet(JsonObject weapon,JsonObject round){
        double stopping=value(weapon,"stopping_power",0)+value(round,"stopping_power",0)*Pellets.count(round);
        return Math.max(0,.9+.5*stopping/100)*value(weapon,"mobs_damage_multiplier",1)*Math.max(0,1+value(round,"mobs_damage_multiplier",0)/100);
    }
    /** Stopping power of one bullet or pellet. */
    static double stopping(JsonObject weapon,JsonObject round){return value(weapon,"stopping_power",0)+value(round,"stopping_power",0);}
    static double melee(JsonObject weapon,boolean mutant){return value(weapon,mutant?"mutant_damage_mod":"npc_damage_mod",1);}
    private static double value(JsonObject p,String name,double fallback){
        var v=p==null?null:p.get(name);if(v==null||!v.isJsonPrimitive())return fallback;
        try{double n=v.getAsDouble();return Double.isFinite(n)&&n>=0&&n<=1000?n:fallback;}catch(NumberFormatException text){return fallback;} // "<default>"
    }
    private MutantDamage(){}
}
