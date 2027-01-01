package szserver.net;

import com.google.gson.*;
import szserver.util.GameResources;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;

final class EjectionCycle {
    record Phase(String name,long millis,float minDamage,float maxDamage,int alerts){}
    record Shelter(double bottom,double top,double[] x,double[] z){
        boolean contains(double[] p){
            if(p[1]<bottom||p[1]>top)return false;
            boolean inside=false;
            for(int i=0,j=x.length-1;i<x.length;j=i++){
                double dx=x[j]-x[i],dz=z[j]-z[i],px=p[0]-x[i],pz=p[2]-z[i];
                if(dx*pz==dz*px && px*(px-dx)<=0 && pz*(pz-dz)<=0)return true;
                if((z[i]>p[2])!=(z[j]>p[2])&&p[0]<x[i]+dx*pz/dz)inside=!inside;
            }
            return inside;
        }
    }
    /** Place with its own damage: the ground around its shelters, damage as min and max per phase. */
    record Place(double minX,double maxX,double minZ,double maxZ,List<float[]> damage){boolean contains(double[] p){return p[0]>=minX&&p[0]<=maxX&&p[2]>=minZ&&p[2]<=maxZ;}}
    private static final double AROUND=100;
    final List<Phase> phases;
    final List<Place> places;
    final List<Shelter> shelters;
    /** Gap between emissions (time_gap) and alert delay range in seconds. */
    final long gapMinMillis,gapMaxMillis;final int alertDelayMin,alertDelayMax;
    UUID id;
    long start,phaseStart,nextDamage;
    int index=-1;
    EjectionCycle(Path configs)throws Exception{
        var config=JsonParser.parseString(GameResources.readString(configs.resolve("assets/bundle/ejection/ejection.json"))).getAsJsonObject();
        var area=config.getAsJsonObject("locations").getAsJsonObject("<ALL>");
        var stages=new ArrayList<Phase>();
        for(var element:config.getAsJsonArray("states")){
            var stage=element.getAsJsonObject();String name=stage.get("name").getAsString();
            String key=name.toLowerCase(Locale.ROOT)+"_damage_";
            long millis=Duration.parse(stage.get("duration").getAsString()).toMillis();
            if(millis<=0)throw new IllegalArgumentException("invalid_ejection_duration");
            int alerts=stage.has("alerts")&&stage.get("alerts").isJsonArray()?stage.getAsJsonArray("alerts").size():0;
            stages.add(new Phase(name,millis,area.has(key+"min")?area.get(key+"min").getAsFloat():0,area.has(key+"max")?area.get(key+"max").getAsFloat():0,alerts));
        }
        phases=List.copyOf(stages);if(phases.isEmpty())throw new IllegalArgumentException("empty_ejection_cycle");
        long gapMin=150*60_000L,gapMax=240*60_000L;
        try{String[] gap=config.get("time_gap").getAsString().split("\\.\\.");gapMin=Duration.parse(gap[0].trim()).toMillis();gapMax=Duration.parse(gap[gap.length-1].trim()).toMillis();}catch(RuntimeException ignored){}
        gapMinMillis=Math.max(60_000L,Math.min(gapMin,gapMax));gapMaxMillis=Math.max(gapMinMillis,gapMax);
        int delayMin=5,delayMax=10;
        try{var delay=config.getAsJsonArray("alerts_publication_delay_seconds");delayMin=delay.get(0).getAsInt();delayMax=delay.get(delay.size()-1).getAsInt();}catch(RuntimeException ignored){
            try{var delay=config.getAsJsonArray("states").get(0).getAsJsonObject().getAsJsonArray("alerts_publication_delay_seconds");delayMin=delay.get(0).getAsInt();delayMax=delay.get(delay.size()-1).getAsInt();}catch(RuntimeException ignored2){}}
        alertDelayMin=Math.max(0,Math.min(delayMin,delayMax));alertDelayMax=Math.max(alertDelayMin,delayMax);
        var list=new ArrayList<Shelter>();var sites=new ArrayList<String>();
        for(var element:config.getAsJsonArray("shelters")){
            var site=element.getAsJsonObject();String id=site.has("id")?site.get("id").getAsString():"";
            if(site.has("cuboids"))for(var entry:site.getAsJsonArray("cuboids")){
                var box=entry.getAsJsonArray();double[] coords=new double[6];for(int i=0;i<6;i++)coords[i]=box.get(i).getAsDouble();
                list.add(new Shelter(Math.min(coords[1],coords[4]),Math.max(coords[1],coords[4]),
                    new double[]{coords[0],coords[3],coords[3],coords[0]},new double[]{coords[2],coords[2],coords[5],coords[5]}));sites.add(id);
            }
            if(site.has("polygons"))for(var entry:site.getAsJsonArray("polygons")){
                var polygon=entry.getAsJsonObject();var bounds=polygon.getAsJsonArray("bounds");
                double[] x=new double[bounds.size()],z=new double[bounds.size()];
                for(int i=0;i<bounds.size();i++){
                    var point=bounds.get(i); if(point.isJsonArray()){var pair=point.getAsJsonArray();x[i]=pair.get(0).getAsDouble();z[i]=pair.get(1).getAsDouble();continue;}
                    String[] pair=point.getAsString().trim().split("\\s+");
                    x[i]=Double.parseDouble(pair[0]);z[i]=Double.parseDouble(pair[1]);
                }
                list.add(new Shelter(polygon.get("min_y").getAsDouble(),polygon.get("max_y").getAsDouble(),x,z));sites.add(id);
            }
        }
        shelters=List.copyOf(list);
        places=places(config,list,sites);
    }
    /** Locations whose damage differs from "<ALL>" (the open part of the bases). A shelter belongs to one by its id: "atamans_hq_1" to "atamans_hq". */
    private List<Place> places(JsonObject config,List<Shelter> list,List<String> sites){
        var out=new ArrayList<Place>();
        for(var entry:config.getAsJsonObject("locations").entrySet()){
            String id=entry.getKey();var area=entry.getValue().getAsJsonObject();var damage=new ArrayList<float[]>();boolean own=false;
            for(var phase:phases){
                String key=phase.name().toLowerCase(Locale.ROOT)+"_damage_";
                float[] range={area.has(key+"min")?area.get(key+"min").getAsFloat():phase.minDamage(),area.has(key+"max")?area.get(key+"max").getAsFloat():phase.maxDamage()};
                own|=range[0]!=phase.minDamage()||range[1]!=phase.maxDamage();damage.add(range);
            }
            if(!own)continue;
            double minX=Double.MAX_VALUE,maxX=-Double.MAX_VALUE,minZ=Double.MAX_VALUE,maxZ=-Double.MAX_VALUE;
            for(int i=0;i<list.size();i++)if(sites.get(i).equals(id)||sites.get(i).startsWith(id+"_")){
                for(double x:list.get(i).x()){minX=Math.min(minX,x);maxX=Math.max(maxX,x);}
                for(double z:list.get(i).z()){minZ=Math.min(minZ,z);maxZ=Math.max(maxZ,z);}
            }
            if(minX<=maxX)out.add(new Place(minX-AROUND,maxX+AROUND,minZ-AROUND,maxZ+AROUND,List.copyOf(damage)));
        }
        return List.copyOf(out);
    }
    void start(long now){if(active())throw new IllegalArgumentException("Выброс уже идёт");id=UUID.randomUUID();start=phaseStart=now;nextDamage=now;index=0;}
    boolean active(){return index>=0;}
    /** Admin: ends the running emission. */
    void stop(){index=-1;}
    long totalMillis(){return phases.stream().mapToLong(Phase::millis).sum();}
    Phase phase(){return phases.get(index);}
    boolean advance(long now){
        int previous=index;
        while(active()&&now-phaseStart>=phase().millis()){
            phaseStart+=phase().millis();if(++index==phases.size())index=-1;
        }
        return previous!=index;
    }
    float damage(long now){
        if(!active()||now<nextDamage)return 0;
        nextDamage=now+1000;
        return amount(phase().minDamage(),phase().maxDamage(),now);
    }
    /** Damage of this second at a place. */
    float damage(long now,double[] pos){
        for(var place:places)if(place.contains(pos)){float[] own=place.damage().get(index);return amount(own[0],own[1],now);}
        return amount(phase().minDamage(),phase().maxDamage(),now);
    }
    private float amount(float min,float max,long now){return min+(max-min)*Math.max(0f,Math.min(1f,(float)(now-phaseStart)/phase().millis()));}
    // A configured shelter protects anyone physically inside it on the local server.
    boolean sheltered(double[] pos){return shelters.stream().anyMatch(s->s.contains(pos));}
}
