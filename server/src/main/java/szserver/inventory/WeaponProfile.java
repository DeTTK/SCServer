package szserver.inventory;
import com.google.gson.*;
import java.util.*;

/** Resource combat parameters. No prototype-wide damage, RPM or magazine constants. */
public record WeaponProfile(int capacity,List<Integer> ammunition,double damage,double distantDamage,double range,double falloffStart,double falloffEnd,double rpm,double reload,double tacticalReload,double headMultiplier,double limbMultiplier,List<Double> reloadByRounds,ReloadAnimation reloadAnimation,Traits traits) {
    private static final int MAX_CAPACITY=1_000_000;
    /** Factor of the body part; the weapon's own modifier comes on top. */
    public static final double HEAD=1.25,LIMB=.5;
    public record ReloadTiming(float interrupt,float complete,float visual){
        public ReloadTiming{
            if(!Float.isFinite(interrupt)||!Float.isFinite(complete)||!Float.isFinite(visual)||interrupt<0||complete<0||visual<0)
                throw new IllegalArgumentException("invalid_reload_timing");
        }
        public static ReloadTiming uniform(float seconds){return new ReloadTiming(seconds,seconds,seconds);}
    }
    public record ShellReload(float empty,float tactical,float insertion,float crossing,int threshold,boolean firstIncluded,float modifier){
        ReloadTiming timing(int loaded,int added){
            float time=(loaded==0?empty:tactical)-(firstIncluded?insertion:0)+insertion*added;
            if(loaded<threshold&&loaded+added>threshold)time+=crossing;
            return ReloadTiming.uniform(time*modifier);
        }
    }
    public record ReloadAnimation(ReloadTiming empty,ReloadTiming tactical,ShellReload shells,int soundTimeline){
        ReloadTiming timing(int loaded,int added){
            return shells!=null?shells.timing(loaded,added):loaded==0?empty:tactical;
        }
    }
    /** Fields of the gun's config that change a hit. Piercing in percent; execute = extra share per percent of health the target has lost. */
    public record Traits(String primary,String secondary,double secondaryFactor,double piercing,double headPiercing,double execute,double plateWear,double platePiercing){
        public static final Traits NONE=new Traits("BULLET",null,0,0,0,0,1,1);
        public static Traits of(JsonObject p){
            return new Traits(damageType(p,"primary_damage_type","BULLET"),damageType(p,"secondary_damage_type",null),number(p,"secondary_damage_factor")/100,number(p,"piercing"),number(p,"head_piercing"),number(p,"execute_damage_modifier"),1,1);
        }
        /** Factors of the weapon module against armour plates. */
        public Traits plates(double wear,double piercing){return new Traits(primary,secondary,secondaryFactor,this.piercing,headPiercing,execute,wear,piercing);}
    }
    private static String damageType(JsonObject p,String key,String fallback){
        if(!p.has(key)||!p.get(key).isJsonPrimitive())return fallback;String type=p.get(key).getAsString().toUpperCase(Locale.ROOT);
        return type.isEmpty()?fallback:type.equals("FROST")?"FREEZE":type;
    }
    private static double number(JsonObject p,String key){
        if(!p.has(key)||!p.get(key).isJsonPrimitive())return 0;
        try{double v=p.get(key).getAsDouble();return Double.isFinite(v)?v:0;}catch(NumberFormatException text){return 0;}
    }
    public WeaponProfile(int capacity,List<Integer> ammunition,double damage,double distantDamage,double range,double falloffStart,double falloffEnd,double rpm,double reload,double tacticalReload,double headMultiplier,double limbMultiplier,List<Double> reloadByRounds,ReloadAnimation reloadAnimation){this(capacity,ammunition,damage,distantDamage,range,falloffStart,falloffEnd,rpm,reload,tacticalReload,headMultiplier,limbMultiplier,reloadByRounds,reloadAnimation,Traits.NONE);}
    public WeaponProfile traits(Traits changed){return new WeaponProfile(capacity,ammunition,damage,distantDamage,range,falloffStart,falloffEnd,rpm,reload,tacticalReload,headMultiplier,limbMultiplier,reloadByRounds,reloadAnimation,changed);}
    public WeaponProfile(int capacity,List<Integer> ammunition,double damage,double distantDamage,double range,double falloffStart,double falloffEnd,double rpm,double reload,double tacticalReload,double headMultiplier){this(capacity,ammunition,damage,distantDamage,range,falloffStart,falloffEnd,rpm,reload,tacticalReload,headMultiplier,List.of());}
    public WeaponProfile(int capacity,List<Integer> ammunition,double damage,double distantDamage,double range,double falloffStart,double falloffEnd,double rpm,double reload,double tacticalReload,double headMultiplier,List<Double> reloadByRounds){this(capacity,ammunition,damage,distantDamage,range,falloffStart,falloffEnd,rpm,reload,tacticalReload,headMultiplier,LIMB,reloadByRounds,null);}
    public double reloadDuration(int rounds){if(rounds<0||rounds>capacity)throw new IllegalArgumentException("magazine_rounds");return reloadByRounds.isEmpty()?(rounds==0?reload:tacticalReload):reloadByRounds.get(rounds);}
    public ReloadTiming reloadTiming(int rounds,int added){
        if(rounds<0||added<=0||rounds+added>capacity)throw new IllegalArgumentException("reload_ammunition_count");
        return reloadAnimation==null?ReloadTiming.uniform((float)reloadDuration(rounds)):reloadAnimation.timing(rounds,added);
    }
    public int reloadSoundTimeline(){return reloadAnimation==null?-2:reloadAnimation.soundTimeline();}
    public WeaponProfile{Objects.requireNonNull(traits);ammunition=List.copyOf(ammunition);reloadByRounds=List.copyOf(reloadByRounds);if(!reloadByRounds.isEmpty()&&(reloadByRounds.size()!=capacity+1||reloadByRounds.stream().anyMatch(v->!Double.isFinite(v)||v<0)))throw new IllegalArgumentException("invalid_reload_timeline");if(ammunition.isEmpty()||ammunition.stream().anyMatch(id->id<1||id>65535)||java.util.stream.DoubleStream.of(damage,distantDamage,range,falloffStart,falloffEnd,rpm,reload,tacticalReload,headMultiplier,limbMultiplier).anyMatch(v->!Double.isFinite(v))||capacity<1||capacity>MAX_CAPACITY||damage<=0||damage>1_000_000||distantDamage<0||distantDamage>1_000_000||rpm<=0||rpm>6000||range<=0||range>1024||reload<0||tacticalReload<0||headMultiplier<0||limbMultiplier<0)throw new IllegalArgumentException("invalid_weapon_profile");}
    private static double value(JsonObject p,String name,double fallback){return p.has(name)?p.get(name).getAsDouble():fallback;}
    public static WeaponProfile from(JsonObject p){
        if(!p.has("clip_size")||!p.has("bullets_id"))return null;JsonElement bullets=p.get("bullets_id");List<Integer> ammo=new ArrayList<>();if(bullets.isJsonArray())for(JsonElement id:bullets.getAsJsonArray())ammo.add(id.getAsInt());else if(bullets.isJsonPrimitive())ammo.add(bullets.getAsInt());if(ammo.isEmpty())return null;
        int capacity=p.get("clip_size").getAsInt();double damage=value(p,"damage",0),range=value(p,"max_distance",120),rpm=value(p,"rate_of_fire",0),reload=value(p,"reload_time",3);
        double distant=value(p,"damage_distant",damage),start=value(p,"damage_decrease_start",0),end=value(p,"damage_decrease_end",range),tactical=value(p,"reload_time_tactical",reload),head=HEAD*value(p,"head_damage_modifier",1),limb=LIMB*value(p,"limbs_damage_modifier",1);
        // The authored admin Gauss deals 30000 damage. Keep bounded finite
        // resource validation without rejecting a legitimate equipped weapon.
        return new WeaponProfile(capacity,List.copyOf(ammo),damage,distant,range,start,end,rpm,reload,tactical,head,limb,List.of(),null,Traits.of(p));
    }
    public double damageAt(double distance){double fraction=Math.max(0,Math.min(1,(distance-falloffStart)/Math.max(.001,falloffEnd-falloffStart)));return damage+fraction*(distantDamage-damage);}
    public WeaponProfile withMagazine(JsonObject p){if(!p.has("type")||!p.get("type").getAsString().equals("magazine"))return this;int size=(int)value(p,"clip_size",capacity);if(p.has("additive_clip")&&p.get("additive_clip").getAsBoolean())size+=capacity;if(size<1||size>1000)throw new IllegalArgumentException("invalid_magazine_capacity");return new WeaponProfile(size,ammunition,damage,distantDamage,range,falloffStart,falloffEnd,rpm,value(p,"reload_time",reload),value(p,"reload_time_tactical",tacticalReload),headMultiplier,limbMultiplier,List.of(),null,traits);}
    /** Part of the damage a bullet resistance lets through; piercing of gun and round are added up. */
    private double resisted(boolean head,double resistance,JsonObject bullet){
        double piercing=Math.max(-100,Math.min(100,number(bullet,"piercing")+traits.piercing()+(head?traits.headPiercing():0)));
        return 100/(100+Math.max(-95,Math.max(-95,resistance)*(1-piercing/100)));
    }
    public double bulletDamage(double distance,boolean head,JsonObject armor,JsonObject bullet){return bulletDamage(distance,head,Map.of("bullet_dmg_factor",(float)value(armor,"bullet_dmg_factor",0)),bullet);}
    /** One hit: the bullet itself, then the second damage kind of round and gun (fire, electricity, tear ...) with its own protection. */
    public double bulletDamage(double distance,boolean head,Map<String,Float> targetStats,JsonObject bullet){
        double raw=damageAt(distance)*(head?headMultiplier:1);
        double part=Math.max(0,1+number(bullet,"damage")/100)*(traits.primary().equals("BULLET")?resisted(head,targetStats.getOrDefault("bullet_dmg_factor",0f),bullet):against(traits.primary(),targetStats));
        String second=damageType(bullet,"secondary_damage_type",null);if(second!=null)part+=number(bullet,"secondary_damage_factor")/100*against(second,targetStats);
        if(traits.secondary()!=null)part+=traits.secondaryFactor()*against(traits.secondary(),targetStats);
        return raw*part*CombatModifiers.received(targetStats);
    }
    private static double against(String type,Map<String,Float> stats){return szserver.net.BlastRules.factor(type,stats);}
    /** Factor for a target with this share of its health left. */
    public double execute(double health,double maximum){return traits.execute()==0||maximum<=0?1:1+traits.execute()*100*Math.max(0,Math.min(1,1-health/maximum));}
    public double bulletDamage(double distance,boolean head,Map<String,Float> attackerStats,Map<String,Float> targetStats,JsonObject bullet){return bulletDamage(distance,head,targetStats,bullet)*Math.max(0,1+attackerStats.getOrDefault("damage_bonus",0f)/100.);}
}
