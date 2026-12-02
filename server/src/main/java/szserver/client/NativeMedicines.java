package szserver.client;

import java.lang.reflect.*;
import java.time.Duration;
import java.util.*;

/** Reads genuine medicine factories and calls the original quick-use predicates/comparator. */
final class NativeMedicines {
    private static final String MEDICINE = "1305711328";
    private static final String ANIMATED = "1321132729";
    static String factoryClass(String type){return switch(type){case "medicine"->MEDICINE;case "medicine_animated"->ANIMATED;default->throw new IllegalArgumentException("not_medicine:"+type);};}
    static boolean resourceType(String factory){return MEDICINE.equals(factory)||ANIMATED.equals(factory);}
    interface Export {Map<String,Float> read(Object bank)throws Exception;}
    private final NativeItemFactories host;
    private final Class<?> medicine,location;
    private final Method mode,locationMatches;
    private final Map<Integer,Object> factories=new HashMap<>();
    private final Map<Integer,GameItems.Medicine> profiles=new TreeMap<>();
    NativeMedicines(NativeItemFactories host,Export export)throws Exception{
        this.host=host;medicine=host.type(MEDICINE);location=host.type("1380341640");mode=NativeMethods.instance(medicine,"case",boolean.class,String.class);
        locationMatches=NativeMethods.instance(host.type("782505764"),"class",boolean.class,location);
        Class<?> quick=host.type("272027518");Method eligible=NativeMethods.staticMethod(quick,"char",boolean.class,host.stack),compare=NativeMethods.staticMethod(quick,"try",int.class,host.stack,host.stack);
        Map<Integer,Object> stacks=new HashMap<>();for(var e:new TreeMap<>(host.classes).entrySet())if(medicine.isAssignableFrom(host.type(e.getValue())))factories.put(e.getKey(),host.factory(e.getKey()));
        host.bound(()->{
            for(int id:new TreeSet<>(factories.keySet()))stacks.put(id,host.stack.getConstructor(int.class,int.class,int.class).newInstance(id,1,0));
            List<Integer> ordered=new ArrayList<>(stacks.keySet());ordered.sort((a,b)->{try{return (Integer)compare.invoke(null,stacks.get(a),stacks.get(b));}catch(ReflectiveOperationException failure){throw new IllegalStateException("native_medicine_compare",failure);}});
            int rank=0;Integer previous=null;for(int id:ordered){if(previous!=null&&(Integer)compare.invoke(null,stacks.get(previous),stacks.get(id))!=0)rank++;previous=id;Object f=factories.get(id);
                GameItems.MedicineStages stages=GameItems.MedicineStages.NONE;Class<?> animated=host.type(ANIMATED);if(animated.isInstance(f))stages=new GameItems.MedicineStages(((Duration)animated.getField("public").get(f)).toMillis(),((Duration)animated.getField("enum").get(f)).toMillis(),((Duration)animated.getField("else").get(f)).toMillis(),export.read(animated.getField("private").get(f)),(String)NativeMethods.instance(animated,"case",String.class).invoke(f),animated.getField("finally").getBoolean(f));
                var rules=new GameItems.MedicineRules(((Duration)host.type("1632946731").getField("final").get(f)).toMillis(),medicine.getField("import").getFloat(f),medicine.getField("extends").getBoolean(f),medicine.getField("else").getInt(f),medicine.getField("abstract").getFloat(f),medicine.getField("static").getInt(f),medicine.getField("break").getInt(f),medicine.getField("for").getFloat(f),(Boolean)eligible.invoke(null,stacks.get(id)),rank,stages,false);
                profiles.put(id,new GameItems.Medicine(id,(String)medicine.getField("short").get(f),medicine.getField("strictfp").getByte(f),medicine.getField("protected").getBoolean(f),medicine.getField("throws").getInt(f),medicine.getField("const").getInt(f)/20d,medicine.getField("synchronized").getInt(f)/20d,medicine.getField("finally").getFloat(f),export.read(medicine.getField("return").get(f)),rules));
            }return null;
        });
    }
    /** Independent actor loaders use the same constructors; only medicine ancestry is needed there. */
    static NativeMedicines load(ClassLoader loader,java.nio.file.Path definitions,java.nio.file.Path registry,Export export)throws Exception{
        var catalog=szserver.util.ItemResources.definitions(szserver.util.ItemResources.root(definitions));
        ClientStateAdapter.warmItemNames(loader,szserver.util.ItemResources.names(catalog));
        Map<Integer,String> kinds=new HashMap<>(),rows=new HashMap<>();
        for(var entry:catalog.entrySet()){
            var row=entry.getValue().getAsJsonObject();
            String kind=row.get("type").getAsString();
            if(!kind.equals("medicine")&&!kind.equals("medicine_animated"))continue;
            int id=Integer.parseInt(entry.getKey());
            kinds.put(id,factoryClass(kind));
            rows.put(id,szserver.util.ItemResources.resolved(row,catalog).toString());
        }
        return new NativeMedicines(new NativeItemFactories(loader,rows,kinds),export);
    }
    Map<Integer,GameItems.Medicine> profiles(){return Map.copyOf(profiles);}
    /** These predicates only read immutable warmed factory fields; no registry mutation or cold factory work. */
    boolean allowed(int id,String gameMode,String locationType)throws Exception{
        Object f=factories.get(id);if(f==null)return false;if(!(Boolean)mode.invoke(f,gameMode))return false;
        Object matcher=medicine.getField("byte").get(f);if(matcher==null)return true;
        Object kind=Enum.valueOf((Class)location,locationType);return (Boolean)locationMatches.invoke(matcher,kind);
    }
}
