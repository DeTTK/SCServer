package szserver.net;

import com.google.gson.*;
import szserver.util.GameResources;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Drop tables per location. Locations are the weather region polygons (assets/effects/weather/regions/Base, "vertices" = world x/z),
 * tables are assets/customitems/loot/we_<loc>_loot.json ("<prefix>_mob" for mutants, "<prefix>_npc" for humans and zombies).
 * A table is a list of roll groups, each a weighted list; an entry without "stack" = nothing.
 * Count = stackSize + rand(stackSizeVariance).
 */
final class WorldLoot {
    record Drop(int item,int count){}
    private record Entry(String id,int size,int variance,double weight){}
    private record Area(String location,String file,String prefix,double[] xs,double[] zs,double minX,double maxX,double minZ,double maxZ){}
    /** Region path under Base/ -> {location label, loot file, table prefix}. */
    private static final String[][] AREAS={
        {"[SOUTH]/Bolota","Болота","we_bolota_loot","bolota"},{"[SOUTH]/Roadside Core","Кордон","we_kordon_loot","kordon"},
        {"[SOUTH]/Roadside Upper","Кордон","we_kordon_loot","kordon"},{"[SOUTH]/Agrocomplex","Агропром","we_agroprom_loot","agroprom"},
        {"[SOUTH]/Svalka","Свалка","we_svalka_loot","svalka"},{"[SOUTH]/Willow","Тёмная долина","we_td_loot","td"},
        {"[SOUTH]/Bar","Бар","we_bar_loot","bar"},{"[SOUTH]/Les","Лес","we_les_loot","les"},{"[SOUTH]/Yama","Яма","we_yama_loot","yama"},
        {"[SOUTH]/MG","МГ","we_mg_loot","mg"},{"[SOUTH]/Graveyard","Северные болота","we_nbolota_loot","nbolota"},
        {"[SOUTH]/Polesskoe","Армейские склады","we_armsklad_loot","armsklad"},{"[SOUTH]/Polesskoe Transit","Армейские склады","we_armsklad_loot","armsklad"},
        {"[SOUTH]/PD","ПД","we_pd_loot","pd"},{"[SOUTH]/PD Transit","ПД","we_pd_loot","pd"},
        {"[WILD NORTH]/RLS","РЛС","we_zaton_loot","zaton"},{"[WILD NORTH]/Rad Forest","Рыжий лес","we_zaton_loot","zaton"},
        {"[WILD NORTH]/Rad Forest Transit","Рыжий лес","we_zaton_loot","zaton"},{"[WILD NORTH]/Yanov","Янов","we_zaton_loot","zaton"},
        {"[WILD NORTH]/Gorge","Ущелье","we_zaton_loot","zaton"},{"[WILD NORTH]/Gorge Transit","Ущелье","we_zaton_loot","zaton"},
        {"[WILD NORTH]/Backwater","Затон","we_zaton_loot","zaton"},
        {"[RADIAL NORTH]/RL Mines","Рудники","we_north_mines_loot","mines"},{"[RADIAL NORTH]/RL Serpentine","Серпантин","we_north_mines_loot","mines"},
        {"[RADIAL NORTH]/RL Institute","Институт","we_north_mines_loot","mines"},{"[RADIAL NORTH]/RL Detour","Опасные рудники","we_north_hazard_loot","hazard"},
        {"[RADIAL NORTH]/Radial Forge","Кузня","we_north_forge_loot","forge"},{"[RADIAL NORTH]/RR Inflow","Приток","we_north_inflow_loot","inflow"},
        {"[RADIAL NORTH]/RR Barrier","Барьер","we_north_inflow_loot","inflow"},{"[RADIAL NORTH]/RR Templarsh","Приток","we_north_inflow_loot","inflow"},
        {"[RADIAL NORTH]/RR Reflection","Опасный приток","we_north_hazard_loot","hazard"},
        {"[RADIAL NORTH] Labyrinth","Лабиринт","we_north_maze_loot","maze"},{"[RADIAL NORTH] Limansk","Лиманск","we_limansk_loot","limansk"}};
    private final Path configs;private final Economy economy;
    private final List<Area> areas=new ArrayList<>();private final Map<String,List<List<Entry>>> tables=new HashMap<>();
    private String error="";private int missingRegions;long drops,rolls;String last="";
    WorldLoot(Path configs,Economy economy){this.configs=configs;this.economy=economy;load();}
    synchronized void load(){
        areas.clear();tables.clear();missingRegions=0;error="";var files=new HashSet<String>();
        for(String[] a:AREAS){
            try{JsonObject r=Economy.parseJson5(GameResources.readString(configs.resolve("assets/effects/weather/regions/Base/"+a[0]+".json")));
                var v=r.getAsJsonArray("vertices");double[] xs=new double[v.size()],zs=new double[v.size()];
                double minX=1e18,maxX=-1e18,minZ=1e18,maxZ=-1e18;
                for(int i=0;i<v.size();i++){var p=v.get(i).getAsJsonObject();xs[i]=p.get("x").getAsDouble();zs[i]=p.get("y").getAsDouble();
                    minX=Math.min(minX,xs[i]);maxX=Math.max(maxX,xs[i]);minZ=Math.min(minZ,zs[i]);maxZ=Math.max(maxZ,zs[i]);}
                if(v.size()>=3){areas.add(new Area(a[1],a[2],a[3],xs,zs,minX,maxX,minZ,maxZ));files.add(a[2]);}
            }catch(Exception e){missingRegions++;}
        }
        files.add(PARTS);
        for(String f:files){
            try{JsonObject root=Economy.parseJson5(GameResources.readString(configs.resolve("assets/customitems/loot/"+f+".json")));
                for(var t:root.entrySet()){if(!t.getValue().isJsonArray())continue;var groups=new ArrayList<List<Entry>>();
                    for(var g:t.getValue().getAsJsonArray()){if(!g.isJsonArray())continue;var list=new ArrayList<Entry>();
                        for(var e:g.getAsJsonArray()){if(!e.isJsonObject())continue;var o=e.getAsJsonObject();double w=o.has("weight")?o.get("weight").getAsDouble():1;
                            if(o.has("stack")&&o.get("stack").isJsonObject()){var st=o.getAsJsonObject("stack");
                                list.add(new Entry(st.get("id").getAsString(),st.has("stackSize")?st.get("stackSize").getAsInt():1,st.has("stackSizeVariance")?st.get("stackSizeVariance").getAsInt():0,w));}
                            else list.add(new Entry(null,0,0,w));}
                        if(!list.isEmpty())groups.add(list);}
                    tables.put(f+"/"+t.getKey(),groups);}
            }catch(Exception e){error=f+": "+e.getClass().getSimpleName();}
        }
    }
    /** Location at (x,z) or null. */
    synchronized Area areaAt(double x,double z){
        for(Area a:areas){if(x<a.minX||x>a.maxX||z<a.minZ||z>a.maxZ)continue;boolean in=false;
            for(int i=0,j=a.xs.length-1;i<a.xs.length;j=i++)if((a.zs[i]>z)!=(a.zs[j]>z)&&x<(a.xs[j]-a.xs[i])*(z-a.zs[i])/(a.zs[j]-a.zs[i])+a.xs[i])in=!in;
            if(in)return a;}
        return null;
    }
    /** Location key ("nbolota", "maze", ...) or null. */
    String locationKey(double x,double z){Area a=areaAt(x,z);return a==null?null:a.prefix();}
    String locationName(double x,double z){Area a=areaAt(x,z);return a==null?null:a.location();}
    /** Parts of northern mutants: tables north_low|mid|high_<species>_parts. */
    private static final String PARTS="mutant_loot";
    static String tier(String prefix){return switch(prefix){case "zaton"->"low";case "mines","inflow"->"mid";case "forge","hazard","maze","limansk"->"high";default->null;};}
    /** kind "mob" or "npc", species of a mutant or null. Empty outside every location. */
    synchronized List<Drop> roll(double x,double z,String kind,String species){
        Area a=areaAt(x,z);if(a==null)return List.of();var groups=new ArrayList<>(tables.getOrDefault(a.file()+"/"+a.prefix()+"_"+kind,List.of()));
        if(species!=null&&tier(a.prefix())!=null)groups.addAll(tables.getOrDefault(PARTS+"/north_"+tier(a.prefix())+"_"+species+"_parts",List.of()));if(groups.isEmpty())return List.of();
        rolls++;var out=new ArrayList<Drop>();var random=ThreadLocalRandom.current();
        for(var g:groups){double total=0;for(var e:g)total+=e.weight();double pick=random.nextDouble()*total;
            for(var e:g){pick-=e.weight();if(pick>0)continue;if(e.id()!=null){Integer item=economy.resolveItem(e.id());
                    int count=e.size()+(e.variance()>0?random.nextInt(e.variance()):0);if(item!=null&&count>0)out.add(new Drop(item,count));}break;}}
        if(!out.isEmpty()){drops+=out.size();last=a.location()+" "+kind+" "+out.size();}
        return out;
    }
    /** Most frequent items of the table, for the reward line of a marker. */
    synchronized List<Integer> rewards(double x,double z,String kind,int limit){
        Area a=areaAt(x,z);if(a==null)return List.of();var groups=tables.get(a.file()+"/"+a.prefix()+"_"+kind);if(groups==null)return List.of();var weight=new LinkedHashMap<Integer,Double>();
        for(var g:groups){double total=0;for(var e:g)total+=e.weight();for(var e:g)if(e.id()!=null){Integer item=economy.resolveItem(e.id());if(item!=null&&total>0)weight.merge(item,e.weight()/total,Double::sum);}}
        return weight.entrySet().stream().sorted(Map.Entry.<Integer,Double>comparingByValue().reversed()).limit(limit).map(Map.Entry::getKey).toList();
    }
    /** Admin: tables at (x,z). */
    synchronized String describe(double x,double z){
        Area a=areaAt(x,z);if(a==null)return "Здесь нет таблиц трофеев (база, карман или неизвестная зона).";
        var sb=new StringBuilder("Локация: "+a.location()+" ("+a.file()+")");
        for(String kind:List.of("mob","npc")){var g=tables.get(a.file()+"/"+a.prefix()+"_"+kind);sb.append("\n").append(kind.equals("mob")?"Мутанты: ":"Люди/зомби: ");
            if(g==null){sb.append("нет");continue;}
            for(var group:g)for(var e:group)if(e.id()!=null){double t=0;for(var x2:group)t+=x2.weight();sb.append(e.id()).append(" ").append(String.format(Locale.ROOT,"%.2f%%",100*e.weight()/t)).append("  ");}}
        return sb.toString();
    }
    synchronized Map<String,Object> status(){return Map.of("areas",areas.size(),"missingRegions",missingRegions,"tables",tables.size(),"rolls",rolls,"drops",drops,"last",last,"error",error);}
}
