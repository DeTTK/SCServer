package szserver.net;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import szserver.util.GameResources;

/**
 * Edge of the playable map: the shapes of assets/bundle/location_borders, for locations without one their weather area.
 * Whoever walks out sees the warning of the game and dies after ten seconds.
 */
final class WorldBorder {
    static final long TIME=10_000_000_000L; // the countdown of the Java client is fixed
    private static final String[] OPEN={"[SOUTH]/Bolota","[SOUTH]/Bar","[WILD NORTH]/RLS","[WILD NORTH]/Rad Forest","[WILD NORTH]/Rad Forest Transit","[WILD NORTH]/Yanov",
        "[WILD NORTH]/Gorge","[WILD NORTH]/Gorge Transit","[WILD NORTH]/Backwater","[RADIAL NORTH]/RL Serpentine","[RADIAL NORTH]/RL Institute","[RADIAL NORTH]/RR Barrier",
        "[RADIAL NORTH]/RR Templarsh","[RADIAL NORTH] Labyrinth","[RADIAL NORTH] Limansk"};
    /** gap: half of the strip to the next location that still counts as inside. */
    record Shape(String location,double[] xs,double[] zs,double gap){
        boolean contains(double x,double z){
            boolean in=false;for(int i=0,j=xs.length-1;i<xs.length;j=i++)if((zs[i]>z)!=(zs[j]>z)&&x<(xs[j]-xs[i])*(z-zs[i])/(zs[j]-zs[i])+xs[i])in=!in;return in;
        }
        double distance(double x,double z){
            double best=Double.MAX_VALUE;
            for(int i=0,j=xs.length-1;i<xs.length;j=i++){double dx=xs[j]-xs[i],dz=zs[j]-zs[i],l=dx*dx+dz*dz,t=l==0?0:Math.max(0,Math.min(1,((x-xs[i])*dx+(z-zs[i])*dz)/l));best=Math.min(best,Math.hypot(xs[i]+t*dx-x,zs[i]+t*dz-z));}
            return best;
        }
    }
    /** What one player sees. inside = has been in a location since the last jump: bases and rooms away from the open map never count. */
    static final class State{private boolean inside,warned;private long since;private double x,z;}
    enum Step{NONE,WARN,CLEAR,DIE}
    private final List<Shape> shapes;private String error="";private long warnings,deaths;

    WorldBorder(List<Shape> shapes){this.shapes=List.copyOf(shapes);}
    WorldBorder(Path configs){
        var found=new ArrayList<Shape>();
        try{
            for(var e:com.google.gson.JsonParser.parseString(GameResources.readString(configs.resolve("assets/bundle/location_borders/location_borders.json"))).getAsJsonArray()){
                var o=e.getAsJsonObject();String name=o.get("locationName").getAsString();if(!name.startsWith("inside_"))continue; // dungeons and the tutorial are separate places
                for(var p:o.getAsJsonArray("polygons"))found.add(shape(name,p.getAsJsonObject().getAsJsonArray("vertices"),"z",20));
            }
            for(String area:OPEN)found.add(shape(area,Economy.parseJson5(GameResources.readString(configs.resolve("assets/effects/weather/regions/Base/"+area+".json"))).getAsJsonArray("vertices"),"y",area.endsWith("Serpentine")?80:20)); // its road to the mines leaves both shapes
        }catch(Exception unreadable){found.clear();String why=unreadable.getClass().getSimpleName()+": "+unreadable.getMessage();error=why.substring(0,Math.min(200,why.length()));}
        shapes=List.copyOf(found);
    }
    private static Shape shape(String name,com.google.gson.JsonArray points,String second,double gap){
        double[] xs=new double[points.size()],zs=new double[xs.length];
        for(int i=0;i<xs.length;i++){var at=points.get(i);xs[i]=at.isJsonArray()?at.getAsJsonArray().get(0).getAsDouble():at.getAsJsonObject().get("x").getAsDouble();zs[i]=at.isJsonArray()?at.getAsJsonArray().get(1).getAsDouble():at.getAsJsonObject().get(second).getAsDouble();}
        return new Shape(name,xs,zs,gap);
    }
    boolean inside(double x,double z){return shapes.stream().anyMatch(s->s.contains(x,z));}
    private boolean strip(double x,double z){
        var near=shapes.stream().filter(s->s.distance(x,z)<100).toList();
        for(var a:near)for(var b:near)if(!a.location().equals(b.location())&&a.distance(x,z)+b.distance(x,z)<a.gap()+b.gap())return true;
        return false;
    }
    /** Called a few times per second. counts = false: dead, on the way to another place, admin mode. */
    Step step(State s,double x,double z,boolean counts,long now){
        if(shapes.isEmpty())return Step.NONE;
        if(Math.hypot(x-s.x,z-s.z)>40)s.inside=false;s.x=x;s.z=z;
        boolean in=inside(x,z);if(in)s.inside=true;
        if(!counts||in||!s.inside||strip(x,z)){boolean clear=s.warned;s.warned=false;return clear?Step.CLEAR:Step.NONE;}
        if(!s.warned){s.warned=true;s.since=now;warnings++;return Step.WARN;}
        if(now-s.since<TIME)return Step.NONE;
        s.warned=false;s.inside=false;deaths++;return Step.DIE;
    }
    static byte[] packet(boolean crossed){return Wire.dynamic("1446523048",Wire.bytes(o->o.writeInt(crossed?2:1)));}
    Map<String,Object> metrics(){return Map.of("shapes",shapes.size(),"warnings",warnings,"deaths",deaths,"error",error);}
}
