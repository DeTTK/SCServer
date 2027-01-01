package szserver.client;

import com.google.gson.JsonObject;
import szserver.world.SceneObject;
import szserver.world.SceneRegistry;
import java.util.LinkedHashMap;

/** Native living-scene health tags and authored break states. */
public final class SceneDamage {
    public enum Kind { BULLET, MELEE, EXPLOSION, BURN, TRIGGER }
    public record Result(boolean changed, SceneObject object) {}
    private SceneDamage(){}

    public static double projectileMultiplier(JsonObject weapon,JsonObject ammunition,java.util.Map<String,Float> stats){
        return Math.max(0,number(weapon,"go_damage_modifier",1))*Math.max(0,number(ammunition,"go_damage_modifier",1))
            *Math.max(0,1+stats.getOrDefault("object_bullet_dmg_factor",0f)/100d);
    }

    public static Result apply(SceneObject object, SceneRegistry.Definition definition, Kind kind, double amount){
        return apply(object,definition,kind,amount,System.currentTimeMillis());
    }

    public static Result apply(SceneObject object, SceneRegistry.Definition definition, Kind kind, double amount, long now){
        if(definition==null||!Double.isFinite(amount)||amount<=0)return new Result(false,object);
        JsonObject config=definition.definition();
        String behavior=object.behaviour(definition.behaviour());
        if(behavior.equals("claymore")&&(kind==Kind.TRIGGER||kind==Kind.BULLET))return new Result(true,null);
        if(kind==Kind.TRIGGER&&BarricadePlacementPackets.burner(config))return new Result(true,null);
        if(kind==Kind.TRIGGER)return new Result(false,object);
        double configuredMax=number(config,"max_health",0);
        if(configuredMax<=0||config.has("disable_damage")&&config.get("disable_damage").getAsBoolean()
            ||!SceneAttributes.reviewedBehavior(behavior))return new Result(false,object);
        var root=SceneNbt.read(object.configuration());
        var values=new LinkedHashMap<>(root.values());
        boolean incident=behavior.equals("incident/spider");
        String health=incident?"Health":"health";
        double storedMaximum=tag(values.get("maxHealth"),configuredMax);
        double maximum=storedMaximum>0?storedMaximum:configuredMax;
        // The native factory emits 0/0 before its first world tick. A real broken object keeps its positive limit.
        double before=storedMaximum<=0?maximum:Math.max(0,Math.min(maximum,tag(values.get(health),maximum)));
        if(before==0)return updatePhase(object,object,definition,behavior,now);
        String resistance=switch(kind){case BULLET->"bullet_dmg_factor";case MELEE->"tear_dmg_factor";case EXPLOSION->"explosion_dmg_factor";case BURN->"burn_dmg_factor";case TRIGGER->throw new AssertionError();};
        double armor=number(config,resistance,0);
        if(kind==Kind.BULLET)armor+=number(config,"object_bullet_dmg_factor",0);
        double after=Math.max(0,before-amount*100/(100+Math.max(-95,armor)));
        if(behavior.equals("shooting_dummy")&&after==0)after=maximum;
        if(after==0&&stateAtHealth(config,0)==null)return new Result(true,null);
        values.put(health,SceneNbt.number(5,(float)after));
        if(!incident)values.put("maxHealth",SceneNbt.number(5,(float)maximum));
        SceneObject changed=SceneAttributes.configuredBody(object,SceneNbt.write(new SceneNbt.Root(root.name(),values)),behavior);
        return updatePhase(object,changed,definition,behavior,now);
    }

    private static Result updatePhase(SceneObject original, SceneObject changed, SceneRegistry.Definition definition, String behavior, long now){
        var config=definition.definition();
        if (behavior.equals("health_state_destructible") && config.has("state_by_health")) {
            String fallback=config.has("default_state") ? config.get("default_state").getAsString() : "";
            String next=healthState(changed,definition);
            if (!next.equals(SceneAttributes.objectState(changed,behavior,fallback))) {
                byte[] state=SceneAttributes.interactionState(changed,behavior,next,now);
                changed=SceneAttributes.configured(changed,state,behavior);
            }
        }
        return new Result(!changed.equals(original),changed);
    }

    /** Resolve the configured phase for collision, rendering and scene replication. */
    public static String healthState(SceneObject object,SceneRegistry.Definition definition){
        var config=definition.definition();
        var values=SceneNbt.read(object.configuration()).values();
        double configuredMax=number(config,"max_health",0);
        double storedMax=tag(values.get("maxHealth"),configuredMax);
        double percent=storedMax<=0?100:100*tag(values.get("health"),storedMax)/storedMax;
        String state=stateAtHealth(config,percent);
        return state!=null?state:config.has("default_state")?config.get("default_state").getAsString():"";
    }

    private static String stateAtHealth(JsonObject config,double percent){
        if(!config.has("state_by_health")||!config.get("state_by_health").isJsonObject())return null;
        double best=Double.POSITIVE_INFINITY;
        String state=null;
        for(var row:config.getAsJsonObject("state_by_health").entrySet()){
            double threshold=Double.parseDouble(row.getKey());
            if(percent<=threshold&&threshold<best){best=threshold;state=row.getValue().getAsString();}
        }
        return state;
    }

    private static double tag(SceneNbt.Tag tag,double fallback){
        return tag!=null&&tag.value() instanceof Number number&&Double.isFinite(number.doubleValue())?number.doubleValue():fallback;
    }
    private static double number(JsonObject json,String key,double fallback){
        if(!json.has(key)||!json.get(key).isJsonPrimitive()||!json.getAsJsonPrimitive(key).isNumber())return fallback;
        double value=json.get(key).getAsDouble();
        return Double.isFinite(value)?value:fallback;
    }
}
