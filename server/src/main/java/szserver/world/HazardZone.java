package szserver.world;

import com.google.gson.*;
import szserver.client.SceneNbt;
import java.util.*;

/**
 * A placed infection volume (behaviour "contamination" or "sickness"). strength() uses the client's falloff.
 * Built on a worker, safe to read on ticks.
 */
public record HazardZone(UUID id,String asset,String kind,boolean protection,float power,double radius,double factor,List<Layer> layers,
                         SceneCollision.Shape shape,SceneCollision.Box box) {
    /** depth = share of the volume, from the middle outwards. */
    public record Layer(int level,double depth,float min,float max){float at(double f){return (float)(min+(max-min)*f);}}
    public record Reading(float strength,int level){}
    private static final Reading NONE=new Reading(0,0);
    public HazardZone{layers=List.copyOf(layers);Objects.requireNonNull(shape);Objects.requireNonNull(box);}
    public static boolean supported(String behaviour){return behaviour.equals("contamination")||behaviour.equals("sickness");}
    /** Excludes volumes of the "inside" mode, of quest steps and of unused activation modes. */
    static boolean active(SceneRegistry.Definition definition,SceneObject object){
        var activation=object.activation();
        return object.feedbackActive()&&activation.mode()==0&&!activation.condition().startsWith("quest/")&&!text(definition.definition(),"location_type_matcher").equals("inside")
            &&text(definition.definition(),"location_matcher").isEmpty()&&!(definition.definition().has("disable_sickness_accumulation")&&definition.definition().get("disable_sickness_accumulation").getAsBoolean());
    }
    private static boolean modern(SceneRegistry.Definition d){return d.behaviour().equals("sickness");}
    private static double radius(SceneRegistry.Definition d){return number(d.definition(),modern(d)?"radius":"effect_radius",0);}
    /** A sphere is stored as its bounding cube. Null when the asset has no box. */
    static SceneCollision.Shape shape(SceneRegistry.Definition d,SceneObject o,List<SceneCollision.Box> asset){
        double r=radius(d);if(r>0)asset=List.of(new SceneCollision.Box(-r,-r,-r,r,r,r));
        return asset.isEmpty()?null:SceneCollision.shape(o,asset.subList(0,1));
    }
    static HazardZone from(ActorSceneObject source,SceneCollision.Shape shape){
        var d=source.definition();var o=source.source();var j=d.definition();var root=SceneNbt.read(o.configuration()).values();double r=radius(d);var box=shape.assetBoxes().get(0);
        if(!modern(d)){
            String kind=text(j,"effect_id");double factor=number(root,"DistanceFactor",number(j,"default_damage_reduction_factor",1));
            return new HazardZone(o.identity(),o.asset(),kind,kind.isEmpty(),(float)number(j,"effect_power",1),r,clamp(factor),List.of(new Layer((int)number(j,"effect_level",1),1,1,1)),shape,box);
        }
        @SuppressWarnings("unchecked") var c=root.get("configuration")!=null&&root.get("configuration").value() instanceof Map<?,?> m?(Map<String,SceneNbt.Tag>)m:Map.<String,SceneNbt.Tag>of();
        String kind=c.get("sickness_type")!=null&&c.get("sickness_type").value() instanceof String s?s:"";var layers=new ArrayList<Layer>();
        if(c.get("layers_list")!=null&&c.get("layers_list").value() instanceof SceneNbt.ListValue list)for(var tag:list.values())if(tag.value() instanceof Map<?,?> m){
            @SuppressWarnings("unchecked") var l=(Map<String,SceneNbt.Tag>)m;layers.add(new Layer((int)number(l,"level",1),number(l,"depth",1),(float)number(l,"min_power",1),(float)number(l,"max_power",1)));}
        if(layers.isEmpty())layers.add(new Layer(1,1,1,1));
        return new HazardZone(o.identity(),o.asset(),kind,kind.isEmpty(),(float)number(c,"power",1),r,1,layers,shape,box);
    }
    public Reading reading(double x,double y,double z){
        var b=shape.bounds();if(x<b.x()||x>b.xx()||y<b.y()||y>b.yy()||z<b.z()||z>b.zz())return NONE;
        var p=shape.local(x,y,z);return layered()?layers(p):old(p);
    }
    private boolean layered(){return layers.size()>1||layers.get(0).min()!=1||layers.get(0).max()!=1;}
    /** Full strength inside volume*factor, then linear to zero at the border. */
    private Reading old(World.Vec p){
        double share;
        if(radius>0){double d=Math.sqrt(p.x()*p.x()+p.y()*p.y()+p.z()*p.z()),inner=radius*factor;share=d<=inner?1:d>=radius?0:1-(d-inner)/(radius-inner);}
        else{double inner=distance(p,factor),outer=distance(p,1);share=inner<=0?1:outer>=0?0:1-inner/(Math.abs(outer)+inner);}
        return share<=0?NONE:new Reading((float)(power*clamp(share)),layers.get(0).level());
    }
    private Reading layers(World.Vec p){
        double before=0,d=radius>0?Math.sqrt(p.x()*p.x()+p.y()*p.y()+p.z()*p.z()):0;
        for(var layer:layers){
            double after=before+layer.depth();
            if(radius>0){if(d<=radius*after)return new Reading(power*layer.at(clamp((radius*after-d)/(radius*after-radius*before))),layer.level());}
            else{double outer=distance(p,after);if(outer<0){double inner=Math.max(0,distance(p,before));return new Reading(power*layer.at(clamp(1-inner/(Math.abs(outer)+inner))),layer.level());}}
            before=after;
        }
        return NONE;
    }
    /** Signed distance to the box scaled by share, negative inside. */
    private double distance(World.Vec p,double share){
        double x=Math.abs(p.x()-(box.x()+box.xx())/2)-(box.xx()-box.x())/2*share,y=Math.abs(p.y()-(box.y()+box.yy())/2)-(box.yy()-box.y())/2*share,z=Math.abs(p.z()-(box.z()+box.zz())/2)-(box.zz()-box.z())/2*share;
        double ox=Math.max(x,0),oy=Math.max(y,0),oz=Math.max(z,0);return Math.sqrt(ox*ox+oy*oy+oz*oz)+Math.min(Math.max(x,Math.max(y,z)),0);
    }
    private static double clamp(double v){return Math.max(0,Math.min(1,v));}
    private static String text(JsonObject j,String key){var v=j.get(key);return v!=null&&v.isJsonPrimitive()?v.getAsString():"";}
    private static double number(JsonObject j,String key,double fallback){var v=j.get(key);return finite(v!=null&&v.isJsonPrimitive()&&v.getAsJsonPrimitive().isNumber()?v.getAsDouble():fallback,key);}
    private static double number(Map<String,SceneNbt.Tag> m,String key,double fallback){var v=m.get(key);return finite(v!=null&&v.value() instanceof Number n?n.doubleValue():fallback,key);}
    private static double finite(double v,String key){if(!Double.isFinite(v)||v<0||v>100000)throw new IllegalArgumentException("hazard_"+key);return v;}
}
