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
public final class WorldLoot {
    record Drop(int item,int count){}
    private record Entry(String id,int size,int variance,double weight){}
    /** Name of each region of AREAS in the client's language file: location.<name>.name. */
    private static final Map<String,String> TITLES=Map.ofEntries(Map.entry("Roadside Core","kordon"),Map.entry("Roadside Upper","kordon"),Map.entry("Agrocomplex","agroprom"),Map.entry("Willow","td"),Map.entry("Yama","yantar"),
        Map.entry("Graveyard","nbolota"),Map.entry("Polesskoe","armsklad"),Map.entry("Polesskoe Transit","armsklad"),Map.entry("PD Transit","pd"),Map.entry("Rad Forest","rls"),Map.entry("Rad Forest Transit","rls"),
        Map.entry("Gorge","ushelie"),Map.entry("Gorge Transit","ushelie"),Map.entry("Backwater","zaton"),Map.entry("RL Mines","north_mines"),Map.entry("RL Serpentine","north_serpentine"),Map.entry("RL Institute","north_institute"),
        Map.entry("RL Detour","north_hazard_mines"),Map.entry("Radial Forge","north_forge"),Map.entry("RR Inflow","north_inflow"),Map.entry("RR Barrier","north_barrier"),Map.entry("RR Templarsh","north_hrop"),
        Map.entry("RR Reflection","north_hazard_inflow"),Map.entry("Labyrinth","north_maze"));
    private record Area(String title,String location,String file,String prefix,double[] xs,double[] zs,double minX,double maxX,double minZ,double maxZ){}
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
    private String error="";private int missingRegions;private long parts;
    WorldLoot(Path configs,Economy economy){this.configs=configs;this.economy=economy;load();}
    synchronized void load(){
        areas.clear();tables.clear();missingRegions=0;error="";var files=new HashSet<String>();
        for(String[] a:AREAS){
            try{JsonObject r=Economy.parseJson5(GameResources.readString(configs.resolve("assets/effects/weather/regions/Base/"+a[0]+".json")));
                var v=r.getAsJsonArray("vertices");double[] xs=new double[v.size()],zs=new double[v.size()];
                double minX=1e18,maxX=-1e18,minZ=1e18,maxZ=-1e18;
                for(int i=0;i<v.size();i++){var p=v.get(i).getAsJsonObject();xs[i]=p.get("x").getAsDouble();zs[i]=p.get("y").getAsDouble();
                    minX=Math.min(minX,xs[i]);maxX=Math.max(maxX,xs[i]);minZ=Math.min(minZ,zs[i]);maxZ=Math.max(maxZ,zs[i]);}
                if(v.size()>=3){areas.add(new Area(title(a[0]),a[1],a[2],a[3],xs,zs,minX,maxX,minZ,maxZ));files.add(a[2]);}
            }catch(Exception e){missingRegions++;}
        }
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
    /** Gaps between the regions of the game count as the location next to them, up to this distance. */
    private static final double GAP=100;
    /** Location at (x,z) or null. */
    synchronized Area areaAt(double x,double z){
        for(Area a:areas){if(x<a.minX||x>a.maxX||z<a.minZ||z>a.maxZ)continue;boolean in=false;
            for(int i=0,j=a.xs.length-1;i<a.xs.length;j=i++)if((a.zs[i]>z)!=(a.zs[j]>z)&&x<(a.xs[j]-a.xs[i])*(z-a.zs[i])/(a.zs[j]-a.zs[i])+a.xs[i])in=!in;
            if(in)return a;}
        Area next=null;double best=GAP;
        for(Area a:areas){if(x<a.minX-best||x>a.maxX+best||z<a.minZ-best||z>a.maxZ+best)continue;
            for(int i=0,j=a.xs.length-1;i<a.xs.length;j=i++){double d=java.awt.geom.Line2D.ptSegDist(a.xs[j],a.zs[j],a.xs[i],a.zs[i],x,z);if(d<best){best=d;next=a;}}}
        return next;
    }
    /** Location key ("nbolota", "maze", ...) or null. */
    String locationKey(double x,double z){Area a=areaAt(x,z);return a==null?null:a.prefix();}
    String locationName(double x,double z){Area a=areaAt(x,z);return a==null?null:a.location();}
    /** Text key of the place, null outside all regions. */
    String titleKey(double x,double z){Area a=areaAt(x,z);return a==null?null:a.title();}
    private static String title(String region){String name=region.substring(region.indexOf(']')+2);return "location."+TITLES.getOrDefault(name,name.toLowerCase(Locale.ROOT))+".name";}
    static final int STEPS=7;
    /**
     * Order of the locations. 1 to 5: what their creatures drop in the game (brt.bolota, kordon, les, pd, sever) and what it costs.
     * Beyond that the game's handbook goes on: dangerous locations, the Labyrinth and Limansk (6), then the Wild North (7).
     */
    static int step(String prefix){return prefix==null?3:switch(prefix){case "bolota"->1;case "kordon","agroprom","svalka","td"->2;case "bar","les","yama"->3;case "mines","inflow","forge"->5;case "hazard","maze","limansk"->6;case "zaton"->7;default->4;};}
    /** Difficulty label of the client, 0 low to 4 high. The live game shows "above average" (3) for Приток. */
    static int label(String prefix){return Math.max(0,Math.min(4,step(prefix)-2));}
    /** Kind of the creatures and of their parts: t1 the first locations, t2 the later ones, t3 the north. */
    public static int tier(String prefix){return switch(step(prefix)){case 1,2->1;case 3,4->2;default->3;};}
    private static final Map<String,String> PARTS=Map.of("dog","dog_tail","boar","boar_hoof","flesh","flesh_eye","snork","snork_hand","krovosos","krovosos_tentacles","tushkan","tushkan_head");
    /** Rare parts, only in the north. */
    private static final Map<String,String> RARE=Map.of("boar","boar_tusk_t1","snork","snork_leg_t1","krovosos","krovosos_sack_t1");
    private static final List<String> ZOMBIE=List.of("dead_eye","dead_eye","dead_bladder","dead_hypophysis");
    /** Part of a dead creature: species of a mutant, null = zombie. */
    Integer part(double x,double z,String species,java.util.random.RandomGenerator random){
        int tier=tier(locationKey(x,z));String name=species==null?ZOMBIE.get(random.nextInt(ZOMBIE.size())):PARTS.containsKey(species)?PARTS.get(species)+"_t"+tier:null;
        if(tier==3&&species!=null&&RARE.containsKey(species)&&random.nextInt(5)==0)name=RARE.get(species);
        Integer item=name==null?null:economy.resolveItem("misc."+name);if(item!=null)parts++;return item;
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
    synchronized Map<String,Object> status(){return Map.of("areas",areas.size(),"missingRegions",missingRegions,"tables",tables.size(),"parts",parts,"error",error);}
}
