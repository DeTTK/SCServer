package szserver.client;
import com.google.gson.JsonObject;

import java.io.*;
import java.lang.reflect.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;

/** Small compatibility boundary around the installed, unmodified client classes.
 * Not a sandbox: unknown client code must be reviewed before adding adapters.
 * Server calls are confined to one command worker; concurrent native use is unverified.
 */
public final class ClientStateAdapter implements AutoCloseable {
    public record DropPolicy(boolean allowed,String pickupOwner){
        // An NPC consumes an item quoted in its stock. no_drop applies to ground
        // drops and player transfers, including artifacts sold to the native buyer.
        public boolean canSellToNpc(String seller) {
            return pickupOwner == null || pickupOwner.equals(seller);
        }
    }
    /** Decode the complete stack with its resource factory installed for the native binding rules. */
    DropPolicy dropPolicy(int id,byte[] raw,boolean resourceAllowsDrop)throws Exception{
        if(hasHeadlessArchiveFactory(id)){
            cosmetics.factory(id);
            return cosmetics.bound(List.of(id),()->nativeDropPolicy(raw,resourceAllowsDrop));
        }
        return nativeDropPolicy(raw,resourceAllowsDrop);
    }
    /** Name of the client's binding kind of this stack ("PERSONAL_DROP", "DUPSA", ...); null = nothing of its own. */
    String binding(int id,byte[] raw)throws Exception{
        if(hasHeadlessArchiveFactory(id)){
            cosmetics.factory(id);
            return cosmetics.bound(List.of(id),()->nativeBinding(raw));
        }
        return nativeBinding(raw);
    }
    private String nativeBinding(byte[] raw)throws Exception{
        Object stack=nativeStack(raw),rule=((List<?>)loader.loadClass("1391289645").getField("finally").get(null)).get(0);
        Method resolve=loader.loadClass("298994518").getMethod("goto",stack.getClass(),loader.loadClass("200241649"),loader.loadClass("949164803"),boolean.class);
        return resolve.invoke(rule,stack,null,null,false) instanceof Enum<?> kind?kind.name():null;
    }
    /** The item has no owner yet and gets one as soon as it is worn: the rule behind the client's question. */
    boolean bindsOnUse(int id,byte[] raw)throws Exception{
        if(hasHeadlessArchiveFactory(id)){
            cosmetics.factory(id);
            return cosmetics.bound(List.of(id),()->nativeBindsOnUse(raw));
        }
        return nativeBindsOnUse(raw);
    }
    private boolean nativeBindsOnUse(byte[] raw)throws Exception{
        Object stack=nativeStack(raw);
        return (boolean)NativeMethods.staticMethod(loader.loadClass("1391289645"),"new",boolean.class,
            stack.getClass(),loader.loadClass("200241649"),boolean.class).invoke(null,stack,null,true);
    }
    private Object nativeStack(byte[] raw)throws Exception{
        BoundedNativeInput input=new BoundedNativeInput(raw);
        Object stack=Class.forName("211097523",true,loader).getConstructor(DataInput.class).newInstance(input);
        if(input.available()!=0)throw new IOException("native_stack_trailing");
        return stack;
    }
    private DropPolicy nativeDropPolicy(byte[] raw,boolean resourceAllowsDrop)throws Exception{
        Class<?> type=Class.forName("211097523",true,loader),bindings=Class.forName("1391289645",true,loader);
        Object stack=nativeStack(raw);
        String owner=(String)bindings.getMethod("implements",type).invoke(null,stack);
        if(owner!=null)return new DropPolicy(false,owner);
        Class<?> rule=Class.forName("298994518",true,loader);
        Method resolve=rule.getMethod("goto",type,Class.forName("200241649",true,loader),Class.forName("949164803",true,loader),boolean.class);
        for(Object candidate:(List<?>)bindings.getField("finally").get(null)){
            String ruleId=candidate.getClass().getName();
            if(ruleId.equals("555438324"))continue; // Original realm-wide drop switch.
            Object binding=resolve.invoke(candidate,stack,null,null,false);
            if(binding==null)continue;
            String kind=((Enum<?>)binding).name();
            // The first native rule reads instance NBT. Explicit NONE (non_personal)
            // takes precedence over the resource defaults; other restrictions still apply.
            boolean explicitlyUnbound=ruleId.equals("533123470")&&kind.equals("NONE");
            boolean allowed=!Set.of("NON_DROP","PERSONAL_UNTIL").contains(kind)
                &&(explicitlyUnbound||resourceAllowsDrop);
            return new DropPolicy(allowed,null);
        }
        return new DropPolicy(resourceAllowsDrop,null);
    }
    private record Codec(Constructor<?> constructor, Method read, Method write,
                         Method exportNbt, Method importNbt) {}
    private static final class NativeLoader extends URLClassLoader {
        private URL weightResource;
        @Override public URL findResource(String name){
            if(name.equals("assets/stalker/weight.txt")&&weightResource!=null)return weightResource;
            return super.findResource(name);
        }
        NativeLoader(URL[] urls){super(urls,ClassLoader.getPlatformClassLoader());}
        // JNI compression belongs to the host: two isolated copies cannot own the same native library.
        @Override protected Class<?> loadClass(String name,boolean resolve)throws ClassNotFoundException{
            if(name.startsWith("com.github.luben.zstd."))return Class.forName(name,false,ClientStateAdapter.class.getClassLoader());
            return super.loadClass(name,resolve);
        }
        Class<?> define(String name,byte[] bytes){return defineClass(name,bytes,0,bytes.length);}
        void resources(Path directory)throws IOException{addURL(szserver.util.GameResources.url(directory));}
        @Override public void close()throws IOException {
            // The HTTP callbacks can log. Close the transport before the logger and classpath.
            try (Closeable classes=super::close; Closeable logger=this::closeLogger) {
                closeHttp();
            }
        }
        private void closeHttp()throws IOException {
            // The client singleton owns a cached pool with non-daemon workers and a 60s idle timeout.
            // Look up only the request task and singleton already used by this isolated loader.
            // Reading a static field on an unused client would initialize it during shutdown.
            Class<?> http=findLoadedClass("546173413");
            if(http==null || findLoadedClass("513056152")==null)return;
            try {
                closeHttpTransport((ExecutorService)http.getField("else").get(null),
                                   (Closeable)http.getField("instanceof").get(null));
            }catch(ReflectiveOperationException | ClassCastException e){
                throw new IOException("native_http_shutdown",e);
            }
        }
        private void closeLogger()throws IOException {
            // Native logging owns a JVM shutdown hook. Stop its worker while this classpath is open.
            try {
                Class<?> registry=findLoadedClass("org.tinylog.provider.ProviderRegistry");
                if(registry!=null){Object provider=registry.getMethod("getLoggingProvider").invoke(null);Class.forName("org.tinylog.provider.LoggingProvider",false,this).getMethod("shutdown").invoke(provider);}
            }catch(ReflectiveOperationException failure){if(failure.getCause() instanceof InterruptedException)Thread.currentThread().interrupt();throw new IOException("native_logging_shutdown",failure);}
        }
    }
    static void closeHttpTransport(ExecutorService workers,Closeable client)throws IOException {
        workers.shutdown();
        try {
            client.close();
            workers.awaitTermination(1,TimeUnit.SECONDS);
        }catch(InterruptedException e){
            Thread.currentThread().interrupt();
        }finally{
            if(!workers.isTerminated())workers.shutdownNow();
        }
    }
    private final NativeLoader loader;
    private final Path runtime;
    private final Map<String,Constructor<?>> factories=new HashMap<>();
    private final Class<?> compound;
    private final Map<String, Codec> codecs = new ConcurrentHashMap<>();
    public void resources(Path root)throws IOException{loader.resources(root);}

    public ClientStateAdapter(Path runtime) throws Exception {
        runtime = runtime.toRealPath();this.runtime=runtime;NativeItemRulesRelease.verify(runtime);
        if (!Files.exists(RuntimeFiles.location(runtime.resolve("classes"))))
            throw new IOException("Missing canonical runtime classes: " + runtime);
        // Array call-site guards are tied to reviewed bytecode. Refuse a changed
        // release before using offsets; never weaken a guard on unknown classes.
        for(var entry:Map.of("58006653","fd64415a9bbb69216ee7c3619ccf2968807d55f9bdf8f7d50161fca475b3b600","1046176253","7f85ef4c47654d79b7821d428542f3f745fa67884e90e10a580d1a1c3ebe09cb").entrySet()){
            String digest=HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(RuntimeFiles.read(runtime.resolve("classes").resolve(entry.getKey()+".class"))));
            if(!digest.equals(entry.getValue()))throw new IOException("native_input_guard_release_changed:"+entry.getKey());
        }
        List<URL> urls = new ArrayList<>();
        urls.add(RuntimeFiles.location(runtime.resolve("classes")).toUri().toURL());
        // Promoted native serialization references the installed FPV packet helper.
        // Loading this classpath does not invoke the client launcher.
        urls.add(RuntimeFiles.location(runtime.resolve("bootstrap")).toUri().toURL());
        urls.add(RuntimeFiles.location(runtime.resolve("libs")).toUri().toURL());
        Path dependencies = runtime.resolve("dependencies");
        if (Files.isDirectory(dependencies)) {
            try (var paths = Files.list(dependencies)) {
                for (Path jar : paths.filter(p -> p.toString().endsWith(".jar")).sorted().toList())
                    urls.add(jar.toUri().toURL());
            }
        }
        loader = new NativeLoader(urls.toArray(URL[]::new));
        loader.define(bscp.items.TreeScoreTokenFactory.NAME,bscp.items.TreeScoreTokenFactory.generate());
        loader.define("211097523",NativeItemNbt.unsignedStackMetadata(
                RuntimeFiles.read(runtime.resolve("classes/211097523.class"))));
        compound = Class.forName("98008865", true, loader);
        // The effect enum constructs descriptors from this class while initializing.
        // Initialize the descriptor owner first, as the native client does; entering
        // through the enum instead leaves its KEYS array null in the cyclic initializer.
        Class.forName("964863275", true, loader);
        Class.forName("1924679062", true, loader);
    }

    private Codec codec(String name) throws Exception {
        Codec cached = codecs.get(name);
        if (cached != null) return cached;
        Class<?> type = Class.forName(name, true, loader);
        Codec created = new Codec(type.getConstructor(),
            type.getMethod("extends", DataInput.class),
            type.getMethod("switch", DataOutput.class),
            type.getMethod("import", compound), type.getMethod("enum", compound));
        Codec existing = codecs.putIfAbsent(name, created);
        return existing == null ? created : existing;
    }

    private Object decode(Codec codec, byte[] input) throws Exception {
        Object state = codec.constructor().newInstance();
        BoundedNativeInput guarded=new BoundedNativeInput(input);
        codec.read().invoke(state,guarded);
        if (guarded.available() != 0) throw new IOException("Unconsumed state bytes: " + guarded.available());
        return state;
    }

    private byte[] encode(Codec codec, Object state) throws Exception {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        codec.write().invoke(state, new DataOutputStream(bytes));
        return bytes.toByteArray();
    }

    public byte[] roundTrip(String stateClass, byte[] input) throws Exception {
        Codec codec = codec(stateClass);
        return encode(codec, decode(codec, input));
    }

    public record Stack(int id,int count,int metadata,String kind,byte[] state,byte[] properties,int equipmentMask) {}
    private final Map<Integer,Object> armorFactories=new HashMap<>();
    /** Names are resolved before any factory construction, as in native resource loading. */
    @SuppressWarnings("unchecked")
    public void warmItemNames(Map<String,Integer> definitions)throws Exception{
        warmItemNames(loader,definitions);
    }
    /** Shared genuine name-manager initialization for independent scene factory loaders. */
    @SuppressWarnings("unchecked")
    static void warmItemNames(ClassLoader loader,Map<String,Integer> definitions)throws Exception{
        Class<?> client=Class.forName("498192453",true,loader),base=Class.forName("985191831",true,loader);
        Object manager=client.getField("class").get(client.getField("long").get(null));
        Map<String,Integer> names=(Map<String,Integer>)base.getField("finally").get(manager);
        Map<Integer,String> ids=(Map<Integer,String>)base.getField("package").get(manager);
        for(var entry:definitions.entrySet()){
            Integer existing=names.putIfAbsent(entry.getKey(),entry.getValue());
            if(existing!=null&&!existing.equals(entry.getValue()))throw new IOException("duplicate_native_item_name:"+entry.getKey());
            ids.put(entry.getValue(),entry.getKey());
        }
    }
    /** Reviewed armor stats use the real factory. Headless descriptors omit only trace_model:
     * that renderer collider starts native async asset loading; gameplay collision is separate. */
    public void warmArmor(Map<Integer,String> definitions)throws Exception{
        Class<?> json=Class.forName("com.google.gson.JsonObject",true,loader),resource=Class.forName("1422486348",true,loader),factory=Class.forName("1598274006",true,loader);
        Object[] registry=(Object[])Class.forName("1366800141",true,loader).getField("import").get(null);
        for(var entry:definitions.entrySet()){
            int id=entry.getKey();Object parsed=nativeJson(entry.getValue());json.getMethod("addProperty",String.class,String.class).invoke(parsed,"trace_model","");
            // Default cosmetic IDs are handled by the independently verified appearance
            // adapter. Some historical catalog entries contain unresolved <default> tokens.
            json.getMethod("remove",String.class).invoke(parsed,"default_visuals_id");
            Object previous=registry[id];registry[id]=null;
            try{
                Object descriptor=resource.getConstructor(String.class,json,int.class,String.class,Integer.class,String.class).newInstance("server_armor_"+id,parsed,id,null,null,null);
                armorFactories.put(id,factory.getConstructor(resource).newInstance(descriptor));registry[id]=previous;
            }catch(Exception | LinkageError error){registry[id]=previous;throw new IOException("native_armor_warm_failed:"+id,error);}
        }
    }
    /** Native upgrade configuration and native bonus objects, prepared offline.
     * The normal client's builder enqueues completion onto its renderer thread;
     * here the command owner publishes the same fully prepared map synchronously. */
    public void warmArmorUpgrades(Path resources,Map<Integer,String> definitions)throws Exception{
        loader.resources(resources);Class<?> settings=Class.forName("1238110879",true,loader);Object global=settings.getField("throw").get(null);settings.getMethod("continue").invoke(global);
        Map<Integer,Object> configured=new java.util.concurrent.ConcurrentHashMap<>();
        for(var entry:armorFactories.entrySet()){
            configured.put(entry.getKey(),upgradeTable(entry.getValue(),definitions.get(entry.getKey())));
        }
        settings.getField("final").set(global,configured);upgradeTables=configured;
    }
    private Map<Integer,Object> upgradeTables;
    /** Bonus of every upgrade level of one weapon or armour ("upgraded_..." fields times the share of the level). */
    private Object upgradeTable(Object factory,String definition)throws Exception{
        Class<?> settings=Class.forName("1238110879",true,loader),bonus=Class.forName("1915920510",true,loader),table=Class.forName("418193668",true,loader);
        Object[] levels=(Object[])settings.getField("double").get(settings.getField("throw").get(null));
        Object json=nativeJson(definition);Map<Integer,Object> rows=new HashMap<>();
        Method list=null,name0=null,target0=null;
        for(Method m:factory.getClass().getMethods()){ // overloads differ only in the return type
            if(m.getName().equals("final")&&m.getParameterCount()==0&&m.getReturnType().isArray())list=m;
            if(m.getParameterCount()!=1||m.getReturnType()!=String.class||m.getParameterTypes()[0]!=Enum.class)continue;
            if(m.getName().equals("default"))name0=m;else if(m.getName().equals("if"))target0=m;
        }
        if(list==null||name0==null||target0==null)throw new IOException("upgrade_keys:"+factory.getClass().getName());
        Object[] keys=(Object[])list.invoke(factory);
        for(int level=0;level<levels.length;level++){
            float fraction=levels[level].getClass().getField("break").getFloat(levels[level]);Map<String,Float> values=new LinkedHashMap<>();
            for(Object key:keys){String name=(String)name0.invoke(factory,key),property="upgraded_"+name.toLowerCase(Locale.ROOT);
                Object value=json.getClass().getMethod("get",String.class).invoke(json,property);if(value==null)continue;
                String target=(String)target0.invoke(factory,key);float amount=(Float)value.getClass().getMethod("getAsFloat").invoke(value);values.put(target,amount*fraction/100f);
            }
            rows.put(level,bonus.getConstructor(int.class,Map.class).newInstance(level,values));
        }
        return table.getConstructor(Map.class).newInstance(rows);
    }
    public Map<String,Float> armorStats(byte[] raw)throws Exception{
        Class<?> stackType=Class.forName("211097523",true,loader),stats=Class.forName("964863275",true,loader);
        Object stack=stackType.getConstructor(DataInput.class).newInstance(new BoundedNativeInput(raw));
        Method id=Arrays.stream(stackType.getMethods()).filter(m->m.getName().equals("continue")&&m.getParameterCount()==0&&m.getReturnType()==int.class).findFirst().orElseThrow();
        Object factory=armorFactories.get((Integer)id.invoke(stack));if(factory==null)throw new IOException("armor_factory_not_warmed");
        Method calculation=Arrays.stream(factory.getClass().getMethods()).filter(m->m.getName().equals("for")&&Arrays.equals(m.getParameterTypes(),new Class<?>[]{stackType})&&m.getReturnType()==stats).findFirst().orElseThrow();
        Object[] registry=(Object[])Class.forName("1366800141",true,loader).getField("import").get(null);int itemId=(Integer)id.invoke(stack);Object previous=registry[itemId];
        // The command worker is the sole owner. Limit factory substitution to the
        // calculation; the verified state/appearance serializers retain their registry.
        registry[itemId]=factory;try{return bank(calculation.invoke(factory,stack));}finally{registry[itemId]=previous;}
    }
    public String upgradeTag()throws Exception{return (String)Class.forName("959598215",true,loader).getField("do").get(null);}
    public szserver.inventory.ExplosiveProfile explosive(int item,String definition)throws Exception{
        Class<?> type=Class.forName("843651061",true,loader),json=Class.forName("com.google.gson.JsonObject",true,loader);Object properties=type.getMethod("for",json).invoke(null,nativeJson(definition));
        ByteArrayOutputStream bytes=new ByteArrayOutputStream();type.getMethod("catch",DataOutput.class).invoke(properties,new DataOutputStream(bytes));
        return new szserver.inventory.ExplosiveProfile(item,((Enum<?>)type.getField("catch").get(properties)).name(),type.getField("float").getFloat(properties),type.getField("interface").getFloat(properties),type.getField("if").getFloat(properties),type.getField("strictfp").getFloat(properties),type.getField("short").getBoolean(properties),type.getField("do").getInt(properties),type.getField("this").getBoolean(properties),bytes.toByteArray(),type.getField("boolean").getBoolean(properties));
    }
    private Object nativeJson(String text)throws Exception{
        Object json=Class.forName("com.google.gson.JsonParser",true,loader).getMethod("parseString",String.class).invoke(null,text);
        return json.getClass().getMethod("getAsJsonObject").invoke(json);
    }
    /** Load the original global artifact configuration after mounting the game resources. */
    public void warmArtifactSettings(Path configs)throws Exception{
        Class<?> config=Class.forName("651451239",true,loader);
        Object global=config.getField("instanceof").get(null);
        if(!szserver.util.GameResources.isFile(configs.resolve("assets/stalker/artefacts.json")))
            throw new IOException("Missing assets/stalker/artefacts.json in configs.xeon");
        config.getMethod("this").invoke(global);
    }
    private Map<String,Float> bank(Object stats)throws Exception{
        Class<?> type=Class.forName("964863275",true,loader),effect=Class.forName("1924679062",true,loader);
        Method export=Arrays.stream(type.getMethods()).filter(m->m.getName().equals("float")&&m.getParameterCount()==0&&Map.class.isAssignableFrom(m.getReturnType())).findFirst().orElseThrow();
        Map<String,Float> result=new TreeMap<>();for(var entry:((Map<?,?>)export.invoke(stats)).entrySet()){
            String key=(String)effect.getField("for").get(entry.getKey());
            float value=szserver.inventory.StatValues.fromNative(key,((Number)entry.getValue()).floatValue());
            result.put(key,value);
        }return Map.copyOf(result);
    }
    public Map<String,Float> artifactStats(byte[] raw)throws Exception{return itemSlots.artifact(raw);}
    public Map<String,Float> numericStats(String definition)throws Exception{
        Class<?> stats=Class.forName("964863275",true,loader),json=Class.forName("com.google.gson.JsonObject",true,loader);
        return bank(stats.getMethod("long",json).invoke(null,nativeJson(definition)));
    }
    public Map<String,Integer> statOrdinals()throws Exception{
        Class<?> type=Class.forName("1924679062",true,loader);Map<String,Integer> result=new TreeMap<>();
        for(Object value:type.getEnumConstants())result.put((String)type.getField("for").get(value),((Enum<?>)value).ordinal());return Map.copyOf(result);
    }
    public List<byte[]> artifacts(String kind,byte[] state,int slots)throws Exception{
        if(!Set.of("1176431411","1782792945").contains(kind))return List.of();
        List<byte[]> result=new ArrayList<>();Object decoded=decode(codec(kind),state);Map<?,?> map=(Map<?,?>)decoded.getClass().getField("instanceof").get(decoded);
        Class<?> keyType=Class.forName("830745898",true,loader);Method key=keyType.getMethod("private",int.class);
        for(int index=0;index<slots;index++){Object item=map.get(key.invoke(null,index));if(item==null)continue;ByteArrayOutputStream bytes=new ByteArrayOutputStream();item.getClass().getMethod("switch",DataOutput.class).invoke(item,new DataOutputStream(bytes));result.add(bytes.toByteArray());}return List.copyOf(result);
    }
    public boolean hasAppearanceCodec(String factory)throws Exception {
        return Class.forName("989274007",false,loader).isAssignableFrom(Class.forName(factory,false,loader));
    }
    byte[] nativeAppearance(byte[] raw)throws Exception {
        return itemNbt().inspect(raw,stack->{
            var bytes=new ByteArrayOutputStream();
            loader.loadClass("1160390453").getMethod("long",loader.loadClass("211097523"),DataOutput.class)
                    .invoke(null,stack,new DataOutputStream(bytes));
            return bytes.toByteArray();
        });
    }
    private static void writeAppearanceName(DataOutput out, String name) throws IOException {
        byte[] encoded = name == null ? null : name.getBytes(StandardCharsets.UTF_8);
        // The client reads a signed byte length and uses -1 for an absent cosmetic.
        if (encoded == null || encoded.length > Byte.MAX_VALUE) {
            out.writeByte(-1);
            return;
        }
        out.writeByte(encoded.length);
        out.write(encoded);
    }
    /** Headless boundary for 1745367406.package: native state, slot and property codecs. */
    public byte[] firearmAppearance(byte[] raw)throws Exception {
        Class<?> stackType=Class.forName("211097523",true,loader);
        Object stack=stackType.getConstructor(DataInput.class).newInstance(new BoundedNativeInput(raw));
        Object state=null;Class<?> base=Class.forName("154675812",true,loader);
        for(Method m:stackType.getMethods())if(m.getName().equals("finally")&&m.getParameterCount()==0&&m.getReturnType()==base){state=m.invoke(stack);break;}
        if(state==null||!Class.forName("1535556086",true,loader).isInstance(state))throw new IOException("appearance_not_firearm");
        ByteArrayOutputStream bytes=new ByteArrayOutputStream();DataOutputStream out=new DataOutputStream(bytes);
        Class.forName("1160390453",true,loader).getMethod("long",stackType,DataOutput.class).invoke(null,stack,out);
        String name=(String)state.getClass().getMethod("transient").invoke(state);
        writeAppearanceName(out,name);
        Map<?,?> modules=(Map<?,?>)state.getClass().getMethod("for").invoke(state);if(modules.size()>127)throw new IOException("appearance_module_count");out.writeByte(modules.size());
        Class<?> slotType=Class.forName("1173269411",true,loader);Method slotWriter=Class.forName("1046176253",true,loader).getMethod("while",slotType,DataOutput.class);
        Method itemId=Arrays.stream(stackType.getMethods()).filter(m->m.getName().equals("continue")&&m.getParameterCount()==0&&m.getReturnType()==int.class).findFirst().orElseThrow();
        // The client validates each attachment as it reads it. Native slot ordinals put
        // parent mounts before their dependent slots, unlike the decoded state's map.
        var orderedModules=new ArrayList<>(modules.entrySet());
        orderedModules.sort(Comparator.comparingInt(entry->entry.getKey() instanceof Enum<?> slot?slot.ordinal():-1));
        for(var entry:orderedModules){slotWriter.invoke(null,entry.getKey(),out);out.writeShort((Integer)itemId.invoke(entry.getValue()));}
        Class<?> properties=Class.forName("241793746",true,loader),key=Class.forName("520353426",true,loader);
        Method get=Arrays.stream(stackType.getMethods()).filter(m->m.getName().equals("do")&&Arrays.equals(m.getParameterTypes(),new Class<?>[]{key})&&m.getReturnType()==int.class).findFirst().orElseThrow();out.writeShort(((Number)get.invoke(stack,properties.getField("enum").get(null))).intValue());out.writeShort(((Number)get.invoke(stack,properties.getField("strictfp").get(null))).intValue());
        return bytes.toByteArray();
    }
    /** Native armor/backpack/melee appearance contracts; artifacts stay private. */
    public byte[] cosmeticAppearance(String kind,byte[] raw)throws Exception{
        String reader=switch(kind){case "1865555906"->"double";case "1176431411","1782792945","810393443"->"strictfp";case "1490492938"->"throw";default->throw new IOException("cosmetic_appearance_state");};
        Class<?> stackType=Class.forName("211097523",true,loader),base=Class.forName("154675812",true,loader);Object stack=stackType.getConstructor(DataInput.class).newInstance(new BoundedNativeInput(raw));
        Method stateGetter=Arrays.stream(stackType.getMethods()).filter(m->m.getName().equals("finally")&&m.getParameterCount()==0&&m.getReturnType()==base).findFirst().orElseThrow();Object state=stateGetter.invoke(stack);
        ByteArrayOutputStream bytes=new ByteArrayOutputStream();DataOutputStream out=new DataOutputStream(bytes);Class.forName("1160390453",true,loader).getMethod("long",stackType,DataOutput.class).invoke(null,stack,out);
        Class<?> visual=Class.forName("865153858",true,loader);
        writeAppearanceName(out,(String)visual.getMethod("transient").invoke(state));
        writeAppearanceName(out,(String)visual.getMethod("static").invoke(state));
        if(kind.equals("1865555906")){Class<?> key=Class.forName("520353426",true,loader);Method get=Arrays.stream(stackType.getMethods()).filter(m->m.getName().equals("do")&&Arrays.equals(m.getParameterTypes(),new Class<?>[]{key})&&m.getReturnType()==int.class).findFirst().orElseThrow();out.writeShort((Integer)get.invoke(stack,Class.forName("241793746",true,loader).getField("enum").get(null)));}
        Map<?,?> attachments=(Map<?,?>)state.getClass().getMethod("for").invoke(state);Method id=Arrays.stream(stackType.getMethods()).filter(m->m.getName().equals("continue")&&m.getParameterCount()==0&&m.getReturnType()==int.class).findFirst().orElseThrow();
        for(int slot=0;slot<2;slot++){Object attached=attachments.get(cosmeticKey(kind,slot));out.writeShort(attached==null?0:(Integer)id.invoke(attached));}
        if(kind.equals("1865555906"))out.writeByte(state.getClass().getField("final").getByte(state));return bytes.toByteArray();
    }
    public record Detector(Stack stack,float range,boolean active){}
    void loadBaseWeights(Path installedFile)throws Exception{
        loader.weightResource=installedFile!=null&&Files.isRegularFile(installedFile)
            ?installedFile.toUri().toURL():ClientStateAdapter.class.getResource("/assets/stalker/weight.txt");
        if(loader.weightResource==null)throw new IOException("missing_native_weight_resource");
        loader.loadClass("1962705707").getMethod("case").invoke(null);
    }
    void loadItemWeights(JsonObject declarations)throws Exception{
        Object weights=loader.loadClass("1962705707").getField("throws").get(null);
        var put=weights.getClass().getMethod("switch",int.class,Object.class);
        for(var entry:declarations.entrySet()){
            var row=szserver.util.ItemResources.resolved(entry.getValue().getAsJsonObject(),declarations);
            if(row.has("weight")){
                float weight=row.get("weight").getAsFloat();
                if(!Float.isFinite(weight)||weight<0)throw new IOException("invalid_item_weight:"+entry.getKey());
                put.invoke(weights,Integer.parseInt(entry.getKey()),weight);
            }
        }
    }
    /** The game itself picks the missing bonus properties of an artefact (one each at +5, +10 and +15). */
    Stack artefactBonuses(byte[] wire)throws Exception{
        return itemNbt().edit(wire,item->{
            Object type=NativeMethods.instance(item.getClass(),"interface",loader.loadClass("1366800141")).invoke(item);Class<?> artefact=loader.loadClass("702433834");
            if(artefact.isInstance(type))NativeMethods.instance(artefact,"assert",void.class,item.getClass()).invoke(type,item);
        },this::readStack);
    }
    float itemWeight(byte[] wire)throws Exception{
        return itemNbt().inspect(wire,stack->(Float)NativeMethods.staticMethod(loader.loadClass("1962705707"),"float",float.class,stack.getClass()).invoke(null,stack));
    }
    GameItems.Load weight(float carried,float bonus)throws Exception{
        float limit=loader.loadClass("1962705707").getField("default").getFloat(null)+bonus;
        float factor=(float)NativeMethods.staticMethod(loader.loadClass("249605442"),"native",float.class,float.class,float.class).invoke(null,carried,limit);
        if(!Float.isFinite(carried)||!Float.isFinite(limit)||limit<=0||!Float.isFinite(factor))throw new IllegalArgumentException("invalid_inventory_weight");
        return new GameItems.Load(carried,limit,factor);
    }
    byte[] profileTag(byte[] wire)throws Exception{return itemNbt().profileTag(wire);}
    String lobbyStack(byte[] wire)throws Exception{
        return itemNbt().inspect(wire,stack->{
            Class<?> dto=loader.loadClass("1386193703");
            Object value=dto.getConstructor(loader.loadClass("211097523")).newInstance(stack);
            return (String)NativeMethods.staticMethod(loader.loadClass("283770507"),"native",String.class,dto).invoke(null,value);
        });
    }

    Detector detector(byte[] wire,Boolean enabled,double seconds)throws Exception{
        return itemNbt().inspect(wire,root->{
            Class<?> stack=root.getClass(), detector=loader.loadClass("1875809179"), mount=loader.loadClass("1536296909");
            Method factory=NativeMethods.instance(stack,"interface",loader.loadClass("1366800141"));
            Object item=root,type=factory.invoke(root);
            if(!detector.isInstance(type)){
                Class<?> weapon=loader.loadClass("1745367406");
                if(!weapon.isInstance(type))throw new IllegalArgumentException("detector_not_held");
                Method attachment=NativeMethods.instance(weapon,"if",stack,stack,mount);
                item=null;
                for(Object slot:(Object[])mount.getField("mounts").get(null)){
                    Object candidate=attachment.invoke(type,root,slot);
                    if(candidate!=null&&detector.isInstance(factory.invoke(candidate))){item=candidate;break;}
                }
                if(item==null)throw new IllegalArgumentException("detector_not_held");
                type=factory.invoke(item);
            }
            Object config=NativeMethods.instance(detector,"final",loader.loadClass("1206279969")).invoke(type);
            Class<?> cfg=config.getClass();
            if(!"DISPLAY".equals(((Enum<?>)cfg.getField("strictfp").get(config)).name()))
                throw new IllegalArgumentException("detector_has_no_display");
            Method active=NativeMethods.instance(detector,"protected",boolean.class,stack);
            boolean was=(boolean)active.invoke(type,item);
            if(enabled==null)return new Detector(null,cfg.getField("throws").getFloat(config),was);
            double cost=enabled?(was?seconds*cfg.getField("do").getFloat(config):cfg.getField("import").getFloat(config)):0;
            if(cost>0)NativeMethods.instance(loader.loadClass("1087666945"),"import",void.class,stack,double.class).invoke(type,item,cost);
            Class<?> extended=loader.loadClass("1417479051");
            Object state=NativeMethods.instance(stack,"static",Object.class,Class.class).invoke(item,extended);
            var set=NativeMethods.instance(extended,"default",void.class,boolean.class);
            set.invoke(state,enabled);
            boolean on=(boolean)active.invoke(type,item);
            if(!on)set.invoke(state,false);
            byte[] updated=szserver.net.Wire.bytes(out->NativeMethods.instance(stack,"switch",void.class,DataOutput.class).invoke(root,out));
            return new Detector(readStack(updated),cfg.getField("throws").getFloat(config),on);
        });
    }
    /** Takes this much durability from a detector. */
    Stack wearDetector(byte[] wire,double cost)throws Exception{
        return itemNbt().inspect(wire,root->{
            Class<?> stack=root.getClass();Object type=NativeMethods.instance(stack,"interface",loader.loadClass("1366800141")).invoke(root);
            NativeMethods.instance(loader.loadClass("1087666945"),"import",void.class,stack,double.class).invoke(type,root,cost);
            return readStack(szserver.net.Wire.bytes(out->NativeMethods.instance(stack,"switch",void.class,DataOutput.class).invoke(root,out)));
        });
    }
    private NativeItemNbt itemNbt;
    private NativeItemNbt itemNbt()throws Exception{if(itemNbt==null)itemNbt=new NativeItemNbt(loader,cosmetics);return itemNbt;}
    public Stack applyTags(byte[] raw,byte[] tags)throws Exception{return itemNbt().apply(raw,tags,this::readStack);}
    Stack createNativeStack(int id,int count,int metadata,byte[] tags)throws Exception{
        return itemNbt().create(id,count,metadata,tags,this::readStack);
    }
    private Object equipmentSlots;
    private Method equipmentSlot, acceptsEquipment;
    boolean acceptsEquipment(int container,byte[] raw)throws Exception{
        if(equipmentSlots==null){
            Class<?> group=Class.forName("1559281940",true,loader);
            Class<?> slot=Class.forName("830050478",true,loader);
            equipmentSlot=group.getMethod("final",int.class);
            acceptsEquipment=slot.getMethod("for",int.class,cosmetics.stack);
            // Detached native equipment group runs the factory predicate without a local player or GUI.
            equipmentSlots=group.getConstructor(Class.forName("200241649",true,loader)).newInstance((Object)null);
        }
        Object slot=equipmentSlot.invoke(equipmentSlots,container);
        if(slot==null)throw new IllegalArgumentException("equipment_slot_unknown:"+container);
        return itemNbt().inspect(raw,item->(Boolean)acceptsEquipment.invoke(slot,0,item));
    }
    public byte[] stackConfig(byte[] raw)throws Exception{return itemNbt().config(raw);}
    public Stack readConfig(byte[] raw)throws Exception{return itemNbt().configImport(raw,this::readStack);}
    /** Editor streams may have a different attachment order; semantic stability is mandatory. */
    public Stack readEditedStack(byte[] raw)throws Exception{return itemNbt().stream(raw,this::readStack);}
    /** Decode a complete native stack on the native worker, preserving its property bank. */
    public int stackPrefixLength(byte[] raw)throws Exception{
        if(raw.length<10||raw.length>8192)throw new IOException("native_stack_size");BoundedNativeInput input=new BoundedNativeInput(raw);Object stack=Class.forName("211097523",true,loader).getConstructor(DataInput.class).newInstance(input);int length=raw.length-input.available();byte[] canonical=szserver.net.Wire.bytes(out->stack.getClass().getMethod("switch",DataOutput.class).invoke(stack,out));if(!Arrays.equals(canonical,Arrays.copyOf(raw,length)))throw new IOException("native_stack_roundtrip");return length;
    }
    public Stack readStack(byte[] raw)throws Exception {
        if(raw.length<10||raw.length>8192)throw new IOException("native_stack_size");
        BoundedNativeInput input=new BoundedNativeInput(raw);
        Object stack=Class.forName("211097523",true,loader).getConstructor(DataInput.class).newInstance(input);
        if(input.available()!=0)throw new IOException("native_stack_trailing");
        ByteArrayOutputStream output=new ByteArrayOutputStream();stack.getClass().getMethod("switch",DataOutput.class).invoke(stack,new DataOutputStream(output));byte[] canonical=output.toByteArray();
        if(!Arrays.equals(raw,canonical))throw new IOException("native_stack_roundtrip");
        Object state=null;Class<?> base=Class.forName("154675812",true,loader);
        for(Method method:stack.getClass().getMethods())if(method.getName().equals("finally")&&method.getParameterCount()==0&&method.getReturnType()==base){state=method.invoke(stack);break;}
        String kind=state==null?null:state.getClass().getName();byte[] encoded=state==null?new byte[0]:encode(codec(kind),state);
        DataInputStream header=new DataInputStream(new ByteArrayInputStream(canonical));int id=header.readUnsignedShort(),count=header.readInt(),metadata=header.readUnsignedShort();boolean present=header.readBoolean();
        if(present!=(state!=null)||9+encoded.length>=canonical.length||!Arrays.equals(encoded,Arrays.copyOfRange(canonical,9,9+encoded.length)))throw new IOException("native_stack_state_layout");
        Object root=compound.getConstructor().newInstance();stack.getClass().getMethod("char",compound).invoke(stack,root);Object tag=((Map<?,?>)compound.getField("transient").get(root)).get("tag");int equipmentMask=0;
        if(tag!=null){Map<?,?> fields=(Map<?,?>)compound.getField("transient").get(tag);String[] names={"held_in_special_slot","held_in_special_primary_slot","held_in_override_slot"};int[] slots={8,9,11};for(int n=0;n<names.length;n++){Object flag=fields.get(names[n]);if(flag!=null){ByteArrayOutputStream value=new ByteArrayOutputStream();flag.getClass().getMethod("this",DataOutput.class).invoke(flag,new DataOutputStream(value));byte[] bytes=value.toByteArray();if(bytes.length==1&&bytes[0]!=0)equipmentMask|=1<<slots[n];}}}
        return new Stack(id,count,metadata,kind,encoded,Arrays.copyOfRange(canonical,9+encoded.length,canonical.length),equipmentMask);
    }

    /** Offline legacy import only. The native reader can normalize historical
     * attachment maps and flags; accept its output only after a stable second
     * read with identical complete native NBT (including UUIDs and properties).
     * Network-facing readStack remains byte-strict. Original SQL bodies are archived. */
    public Stack migrateLegacyStack(byte[] raw)throws Exception{
        if(raw.length<10||raw.length>8192)throw new IOException("native_stack_size");
        Class<?> type=Class.forName("211097523",true,loader);
        BoundedNativeInput input=new BoundedNativeInput(raw);Object first=type.getConstructor(DataInput.class).newInstance(input);
        if(input.available()!=0)throw new IOException("native_stack_trailing");
        Object before=compound.getConstructor().newInstance();type.getMethod("char",compound).invoke(first,before);
        byte[] canonical=szserver.net.Wire.bytes(out->type.getMethod("switch",DataOutput.class).invoke(first,out));
        if(!Arrays.equals(Arrays.copyOf(raw,8),Arrays.copyOf(canonical,8)))throw new IOException("legacy_stack_header_changed");
        Stack checked=readStack(canonical);
        Object second=type.getConstructor(DataInput.class).newInstance(new BoundedNativeInput(canonical));
        Object after=compound.getConstructor().newInstance();type.getMethod("char",compound).invoke(second,after);
        if(!before.equals(after))throw new IOException("legacy_stack_semantics_changed");
        return checked;
    }

    /** QA for server-produced snapshots, in the same loader as the real item factories.
     * This is not an exposed decoder for arbitrary incoming compressed inventory. */
    public void verifyInventoryPoint(byte[] body)throws Exception {
        if(body.length<9||body.length>16384)throw new IOException("native_inventory_point_bounds");
        Class<?> type=Class.forName("1090368269",true,loader);Object packet=type.getConstructor().newInstance();
        DataInputStream input=new DataInputStream(new ByteArrayInputStream(body));type.getMethod("extends",DataInput.class).invoke(packet,input);
        if(input.available()!=0)throw new IOException("native_inventory_point_trailing");
    }
    public void verifyInventorySnapshot(byte[] body)throws Exception {
        if(body.length<12||body.length>65536)throw new IOException("native_inventory_fixture_bounds");
        int compressed=java.nio.ByteBuffer.wrap(body).getInt(4);
        if(compressed!=body.length-8)throw new IOException("native_inventory_fixture_size");
        byte[] payload=Arrays.copyOfRange(body,8,body.length);long size=com.github.luben.zstd.Zstd.decompressedSize(payload);
        if(size<3||size>2*1024*1024)throw new IOException("native_inventory_fixture_expansion");
        Class<?> type=Class.forName("998343761",true,loader);Object packet=type.getConstructor().newInstance();
        DataInputStream input=new DataInputStream(new ByteArrayInputStream(body));type.getMethod("extends",DataInput.class).invoke(packet,input);
        if(input.available()!=0)throw new IOException("native_inventory_fixture_trailing");
    }

    public record CorpseView(int source,boolean ragdoll,double[] position,float yaw,float scale,double[] velocity,double[] impulse,double[] wholeImpulse,double[] impact,byte[] armor){}
    private static double[] corpseVector(Object corpse,String field)throws Exception{Object value=corpse.getClass().getField(field).get(corpse);return new double[]{value.getClass().getField("case").getDouble(value),value.getClass().getField("void").getDouble(value),value.getClass().getField("import").getDouble(value)};}
    /** QA decodes native corpse payload fields. No world constructor, renderer, or ragdoll step runs. */
    /** QA uses the same warmed native item registry for hand/equipment replication. */
    public void verifyPlayerFrame(String kind,byte[] body)throws Exception{
        if(body.length<1||body.length>131072)throw new IOException("native_player_frame_bounds");
        String name=switch(kind){case "spawn"->"348227069";case "delta"->"456314467";default->throw new IllegalArgumentException("native_player_frame_kind");};
        Class<?> type=Class.forName(name,true,loader);Object packet=type.getConstructor().newInstance();BoundedNativeInput input=new BoundedNativeInput(body);
        type.getMethod("extends",DataInput.class).invoke(packet,input);if(input.available()!=0)throw new IOException("native_player_frame_trailing");
    }
    public CorpseView verifyCorpseSnapshot(byte[] body)throws Exception{
        if(body.length<22||body.length>9000||body[0]!=30)throw new IOException("native_corpse_fixture_bounds");Class<?> packetType=Class.forName("1510484702",true,loader);Object packet=packetType.getConstructor().newInstance();BoundedNativeInput envelope=new BoundedNativeInput(body);packetType.getMethod("extends",DataInput.class).invoke(packet,envelope);if(envelope.available()!=0)throw new IOException("native_corpse_fixture_trailing");ByteArrayOutputStream encoded=new ByteArrayOutputStream();
        // Native read keeps encoded coordinates; write encodes logical coordinates again.
        // It is intentionally not a byte-preserving read/write codec.
        Class<?> base=packetType.getSuperclass();java.nio.ByteBuffer header=java.nio.ByteBuffer.wrap(body);header.position(1);if(base.getField("continue").getByte(packet)!=header.get()||base.getField("final").getInt(packet)!=header.getInt()||base.getField("double").getInt(packet)!=header.getInt()||base.getField("case").getInt(packet)!=header.getInt()||base.getField("do").getInt(packet)!=header.getInt()||base.getField("void").getByte(packet)!=header.get())throw new IOException("native_corpse_header_changed");
        java.nio.ByteBuffer input=java.nio.ByteBuffer.wrap(body);input.position(19);int size=szserver.net.Wire.varint(input);if(size<1||size!=input.remaining()-2)throw new IOException("native_corpse_payload_size");byte[] payload=new byte[size];input.get(payload);if(!Arrays.equals(payload,(byte[])base.getField("break").get(packet)))throw new IOException("native_corpse_payload_changed");if(input.get()!=0||input.get()!=0)throw new IOException("native_corpse_auxiliary");
        // Allocate only the receiver for a reviewed, pure DataInput method. Constructors
        // install the physics world; QA deliberately does not create such a world.
        Class<?> unsafe=Class.forName("sun.misc.Unsafe");Field singleton=unsafe.getDeclaredField("theUnsafe");singleton.setAccessible(true);Class<?> corpseType=Class.forName("904579751",true,loader),vector=Class.forName("153304200",true,loader);Object corpse=unsafe.getMethod("allocateInstance",Class.class).invoke(singleton.get(null),corpseType);
        for(Field field:corpseType.getFields())if(field.getType()==vector&&!Modifier.isStatic(field.getModifiers())){field.setAccessible(true);field.set(corpse,vector.getConstructor().newInstance());}
        BoundedNativeInput nativeInput=new BoundedNativeInput(payload);corpseType.getMethod("const",DataInput.class).invoke(corpse,nativeInput);if(nativeInput.available()!=0)throw new IOException("native_corpse_payload_trailing");Object armor=corpseType.getField("goto").get(corpse);byte[] armorWire=null;if(armor!=null){encoded.reset();encoded.write(1);armor.getClass().getMethod("switch",DataOutput.class).invoke(armor,new DataOutputStream(encoded));armorWire=encoded.toByteArray();readStack(Arrays.copyOfRange(armorWire,1,armorWire.length));}
        return new CorpseView(corpseType.getField("case").getInt(corpse),Class.forName("544082630",true,loader).getField("transient").getBoolean(corpse),corpseVector(corpse,"implements"),corpseType.getField("continue").getFloat(corpse),corpseType.getField("volatile").getFloat(corpse),corpseVector(corpse,"while"),corpseVector(corpse,"synchronized"),corpseVector(corpse,"else"),corpseVector(corpse,"void"),armorWire);
    }

    public byte[] magazine(byte[] input,int ammo,int rounds)throws Exception{
        return magazine("1535556086",input,ammo,rounds);
    }
    public byte[] magazine(String kind,byte[] input,int ammo,int rounds)throws Exception{
        if(!Set.of("1535556086","259689215").contains(kind))throw new IOException("magazine_state_kind");
        Codec c=codec(kind);Object state=decode(c,input);
        Object stack=null;
        if(rounds>0){
            // Stateless ammunition needs a native factory entry even in headless mode.
            Class<?> factory=Class.forName("1366800141",true,loader);
            Object[] registry=(Object[])factory.getField("import").get(null);
            if(ammo<0||ammo>=registry.length)throw new IllegalArgumentException("ammo_factory_bounds");
            if(registry[ammo]==null)factory.getConstructor(int.class).newInstance(ammo);
            Class<?> type=Class.forName("211097523",true,loader);stack=type.getConstructor(int.class,int.class,int.class).newInstance(ammo,rounds,0);
        }
        state.getClass().getField("void").set(state,stack);
        return encode(c,state);
    }

    public boolean fullReloadAmmunition(int ammo)throws Exception{
        if(!moduleFactoryClasses.containsKey(ammo))return false;
        Class<?> type=Class.forName("657970419",true,loader);
        Object factory=cosmetics.factory(ammo);
        return type.isInstance(factory)&&type.getField("package").getBoolean(factory);
    }
    public szserver.inventory.StreamWeapon streamWeapon(int item,int ammo)throws Exception{
        String definition=moduleFactoryClasses.get(item);
        Class<?> stream=Class.forName("735172966",false,loader);
        if(definition==null||!stream.isAssignableFrom(Class.forName(definition,false,loader)))return null;
        Object gun=moduleFactory(item),fuel=cosmetics.factory(ammo);
        Class<?> type=stream.getSuperclass(),bullet=Class.forName("657970419",false,loader);
        Enum<?> primary=(Enum<?>)type.getField("ap").get(gun),secondary=(Enum<?>)type.getField("bu").get(gun);
        float factor=type.getField("bt").getFloat(gun);
        if(bullet.isInstance(fuel)){
            Enum<?> override=(Enum<?>)bullet.getField("void").get(fuel);
            if(override!=null)secondary=override;
            float ammoFactor=bullet.getField("try").getFloat(fuel);
            if(ammoFactor>0)factor=ammoFactor;
        }
        return new szserver.inventory.StreamWeapon(primary.name(),secondary.name(),factor,
                type.getField("bv").getFloat(gun),type.getField("bw").getInt(gun),
                (long)(1e9*type.getField("bx").getFloat(gun)),type.getField("af").getFloat(gun),
                type.getField("m").getFloat(gun),type.getField("finally").getFloat(gun));
    }
    byte[] resizeLoadedMagazine(String kind,byte[] input,int rounds)throws Exception{
        Codec codec=codec(kind);
        Object state=decode(codec,input);
        Object stack=state.getClass().getField("void").get(state);
        if(stack==null||rounds<=0)throw new IOException("magazine_resize_state");
        stack.getClass().getMethod("finally",int.class).invoke(stack,rounds);
        return encode(codec,state);
    }

    public record Magazine(UUID identity,int ammo,int rounds,int magazineFactory) {}
    record UnloadedMagazine(byte[] state,byte[] ammunition){}
    UnloadedMagazine unloadMagazine(String kind,byte[] input)throws Exception{
        if(!Set.of("1535556086","259689215").contains(kind))throw new IOException("magazine_state_kind");
        Codec codec=codec(kind);
        Object state=decode(codec,input);
        var loaded=state.getClass().getField("void");
        Object ammunition=loaded.get(state);
        if(ammunition==null)throw new IOException("В оружии нет патронов.");
        int ammoId=moduleId(ammunition);
        if(fullReloadAmmunition(ammoId))
            throw new IOException("Из этого магазина нельзя извлечь патроны.");
        byte[] stack=moduleWire(ammunition);
        loaded.set(state,null);
        return new UnloadedMagazine(encode(codec,state),stack);
    }
    public boolean jammed(String kind,byte[] raw)throws Exception{
        if(!Set.of("1535556086","259689215").contains(kind))throw new IOException("jamming_state_kind");
        return Class.forName("1535556086",true,loader).getField("instanceof").getBoolean(decode(codec(kind),raw));
    }
    /** Pure installed state field; preserve every other byte and all nested paid stacks. */
    public byte[] jamming(String kind,byte[] raw,boolean value)throws Exception{
        if(!Set.of("1535556086","259689215").contains(kind))throw new IOException("jamming_state_kind");
        Object state=decode(codec(kind),raw);Class.forName("1535556086",true,loader).getField("instanceof").setBoolean(state,value);return encode(codec(kind),state);
    }
    public double unjammingDuration(int factory)throws Exception{return Class.forName("1745367406",true,loader).getField("dc").getFloat(moduleFactory(factory));}
    public record Launcher(int factory,UUID identity,int ammo,int rounds,int remembered) {}
    private Object launcher(String kind,byte[] raw)throws Exception{
        if(!Set.of("1535556086","259689215").contains(kind))throw new IOException("launcher_state_kind");
        Object gun=decode(codec(kind),raw);Object[] slots=(Object[])Class.forName("1536296909",true,loader).getField("slots").get(null);
        Object attached=((Map<?,?>)gun.getClass().getField("abstract").get(gun)).get(slots[1]);if(attached==null)return null;
        Object state=attached.getClass().getMethod("for",Class.class).invoke(attached,Class.forName("342965638",true,loader));return state==null?null:attached;
    }
    public Launcher inspectLauncher(String kind,byte[] raw)throws Exception{
        Object attached=launcher(kind,raw);if(attached==null)return null;
        Object state=attached.getClass().getMethod("for",Class.class).invoke(attached,Class.forName("342965638",true,loader));
        byte[] header=szserver.net.Wire.bytes(out->attached.getClass().getMethod("switch",DataOutput.class).invoke(attached,out));
        UUID identity=(UUID)Class.forName("154675812",true,loader).getDeclaredField("package").get(state);
        Object charge=state.getClass().getField("finally").get(state);int ammo=0,rounds=0;
        if(charge!=null){byte[] bytes=szserver.net.Wire.bytes(out->charge.getClass().getMethod("switch",DataOutput.class).invoke(charge,out));var in=new DataInputStream(new ByteArrayInputStream(bytes));ammo=in.readUnsignedShort();rounds=in.readInt();}
        return new Launcher(new DataInputStream(new ByteArrayInputStream(header)).readUnsignedShort(),identity,ammo,rounds,state.getClass().getField("for").getInt(state));
    }
    public byte[] launcherCharge(String kind,byte[] raw)throws Exception{
        Object attached=launcher(kind,raw);if(attached==null)throw new IOException("launcher_missing");
        Object state=attached.getClass().getMethod("for",Class.class).invoke(attached,Class.forName("342965638",true,loader));
        Object charge=state.getClass().getField("finally").get(state);if(charge==null)throw new IOException("launcher_charge_empty");
        return szserver.net.Wire.bytes(out->charge.getClass().getMethod("switch",DataOutput.class).invoke(charge,out));
    }
    public byte[] launcherMagazine(String kind,byte[] raw,int ammunition,boolean loaded)throws Exception{
        byte[] charge=loaded?szserver.net.Wire.bytes(out->Class.forName("211097523",true,loader).getMethod("switch",DataOutput.class).invoke(Class.forName("211097523",true,loader).getConstructor(int.class,int.class,int.class).newInstance(ammunition,1,0),out)):null;
        return launcherMagazine(kind,raw,charge);
    }
    public byte[] launcherMagazine(String kind,byte[] raw,byte[] chargeBytes)throws Exception{
        Object gun=decode(codec(kind),raw);Object[] slots=(Object[])Class.forName("1536296909",true,loader).getField("slots").get(null);
        Object attached=((Map<?,?>)gun.getClass().getField("abstract").get(gun)).get(slots[1]);if(attached==null)throw new IOException("launcher_missing");
        Object state=attached.getClass().getMethod("for",Class.class).invoke(attached,Class.forName("342965638",true,loader));if(state==null)throw new IOException("launcher_missing");
        Object charge=chargeBytes==null?null:Class.forName("211097523",true,loader).getConstructor(DataInput.class).newInstance(new BoundedNativeInput(chargeBytes));
        state.getClass().getField("finally").set(state,charge);if(charge!=null)state.getClass().getField("for").setInt(state,new DataInputStream(new ByteArrayInputStream(chargeBytes)).readUnsignedShort());
        return encode(codec(kind),gun);
    }
    public record Attachment(byte[] state,byte[] previous,boolean builtin) {}
    public String artifactResearchTag()throws Exception{return (String)Class.forName("1609149377",true,loader).getField("synchronized").get(null);}
    private NativeBoltFactory bolts;
    public Map<Integer,szserver.net.GrenadeUse.Rules> warmBolts()throws Exception{
        bolts=new NativeBoltFactory(cosmetics,loader::define);
        return bolts.rules();
    }
    public BoltProjectile boltProjectile(byte[] raw,double vx,double vz,float yaw,float pitch)throws Exception{
        return bolts.launch(raw,vx,vz,yaw,pitch);
    }
    static final String WEAPON_MODULE_FACTORY="1389655300";
    public void warmWeaponModules()throws Exception{
        Class.forName("919136324",true,loader);
    }
    private NativeQuickSlots quickSlots;private NativeCosmetics cosmetics;private NativeItemSlots itemSlots;private NativeItemSlotPackets itemSlotPackets;
    private NativeMedicines nativeMedicines;private NativeMedicineEffects medicineEffects;private NativeMedicinePackets medicinePackets;
    public Map<Integer,GameItems.Medicine> warmMedicines()throws Exception{nativeMedicines=new NativeMedicines(cosmetics,this::bank);medicineEffects=new NativeMedicineEffects(cosmetics,this::bank);medicinePackets=new NativeMedicinePackets(cosmetics);return nativeMedicines.profiles();}
    public boolean medicineAllowed(int id,String mode,String location)throws Exception{return nativeMedicines.allowed(id,mode,location);}
    public record MedicineRequest(int owner,int sequence,szserver.inventory.Inventory.Address address){}
    public MedicineRequest medicineRequest(byte[] raw)throws Exception{return medicinePackets.read(raw);}
    public Map<String,Float> medicineStats(Collection<Map<String,Float>> banks)throws Exception{return medicineEffects.aggregate(banks);}
    public byte[] medicineEffects(List<Integer> removed,Collection<GameItems.MedicineEffect> added,Set<Integer> suppressed,long now)throws Exception{return medicineEffects.delta(removed,added,suppressed,now);}
    record FactoryMetadata(int width,int height,int limit){}
    JsonObject itemCodecs(Path definitions)throws Exception{
        return new NativeItemCodecs(runtime,loader).resolve(definitions);
    }

    JsonObject intrinsicDefinitions()throws Exception{
        Object[] table=(Object[])loader.loadClass("1366800141").getField("import").get(null);
        Class<?> stack=loader.loadClass("211097523"), shape=loader.loadClass("61438557");
        var constructor=stack.getConstructor(int.class,int.class,int.class);
        var geometry=NativeMethods.staticMethod(loader.loadClass("1824362651"),"while",shape,stack);
        var weight=NativeMethods.staticMethod(loader.loadClass("1962705707"),"float",float.class,stack);
        var limit=NativeMethods.instance(stack,"finally",int.class);
        JsonObject rows=new JsonObject();
        for(int id=1;id<table.length;id++){
            if(table[id]==null)continue;
            Object item=constructor.newInstance(id,1,0), size=geometry.invoke(null,item);
            JsonObject row=new JsonObject();
            row.addProperty("type","native_builtin");
            row.addProperty("item_id",id);
            row.addProperty("slot_size",shape.getField("try").getInt(size)+"x"+shape.getField("enum").getInt(size));
            row.addProperty("stack_size",(Integer)limit.invoke(item));
            row.addProperty("weight",(Float)weight.invoke(null,item));
            rows.add(Integer.toString(id),row);
        }
        return rows;
    }
    FactoryMetadata factoryMetadata(int id)throws Exception{
        cosmetics.factory(id);
        Class<?> shape=Class.forName("61438557",true,loader);
        Method geometry=NativeMethods.staticMethod(Class.forName("1824362651",true,loader),"while",shape,cosmetics.stack);
        Method limit=NativeMethods.instance(cosmetics.stack,"finally",int.class);
        return cosmetics.bound(List.of(id),()->{
            Object item=cosmetics.stack.getConstructor(int.class,int.class,int.class).newInstance(id,1,0);
            Object size=geometry.invoke(null,item);
            return new FactoryMetadata(shape.getField("try").getInt(size),shape.getField("enum").getInt(size),
                    (Integer)limit.invoke(item));
        });
    }
    public record FactoryMetadataExport(Map<Integer,Map<String,Integer>> rows,Map<Integer,String> errors){}
    public FactoryMetadataExport exportFactoryMetadata()throws Exception{
        Map<Integer,Map<String,Integer>> rows=new TreeMap<>();Map<Integer,String> errors=new TreeMap<>();Class<?> shape=Class.forName("61438557",true,loader);Method geometry=NativeMethods.staticMethod(Class.forName("1824362651",true,loader),"while",shape,cosmetics.stack),limit=NativeMethods.instance(cosmetics.stack,"finally",int.class);
        for(int id:new TreeSet<>(cosmetics.classes.keySet()))try{cosmetics.factory(id);rows.put(id,cosmetics.bound(()->{Object item=cosmetics.stack.getConstructor(int.class,int.class,int.class).newInstance(id,1,0),size=geometry.invoke(null,item);return Map.of("limit",(Integer)limit.invoke(item),"width",shape.getField("try").getInt(size),"height",shape.getField("enum").getInt(size));}));}catch(Exception|LinkageError e){Throwable cause=e;while(cause instanceof InvocationTargetException&&cause.getCause()!=null)cause=cause.getCause();errors.put(id,cause.getClass().getSimpleName());}
        return new FactoryMetadataExport(Map.copyOf(rows),Map.copyOf(errors));
    }
    szserver.inventory.LootboxCatalog.NativeTables lootTables(Path configs,szserver.inventory.ItemCatalog catalog,
            Map<String,Integer> names)throws Exception{
        warmItemNames(names);
        return new NativeLootTables(cosmetics,configs,catalog);
    }
    public Set<Integer> firearmFactories()throws Exception{Set<Integer> ids=new HashSet<>();Class<?> gun=Class.forName("1745367406",true,loader);for(var entry:moduleFactoryClasses.entrySet())if(gun.isAssignableFrom(Class.forName(entry.getValue(),true,loader)))ids.add(entry.getKey());return Set.copyOf(ids);}
    private NativeFactoryRegistrations factoryRegistrations;
    public void warmCosmetics(Map<Integer,String> classes,Map<Integer,String> definitions,
                              Map<Integer,String> resourceDeclarations)throws Exception{
        if(!resourceDeclarations.isEmpty()&&factoryRegistrations==null)
            factoryRegistrations=new NativeFactoryRegistrations(runtime,loader);
        var registrations=resourceDeclarations.isEmpty()?null:factoryRegistrations;
        cosmetics=new NativeCosmetics(loader,definitions,classes,resourceDeclarations,registrations);itemNbt=null;itemSlots=new NativeItemSlots(cosmetics,this::bank);itemSlotPackets=new NativeItemSlotPackets(cosmetics);quickSlots=new NativeQuickSlots(cosmetics);itemNbt();}
    public record QuickBindRequest(int owner,int index,szserver.inventory.Inventory.Address source,String label){}
    public QuickBindRequest quickBindRequest(byte[] raw)throws Exception{return quickSlots.bindRequest(raw);}
    public int quickUseRequest(byte[] raw)throws Exception{return quickSlots.useRequest(raw);}
    public GameItems.QuickSlots quickSlots(byte[] raw)throws Exception{return quickSlots.read(raw);}
    public GameItems.QuickSlots quickBind(byte[] raw,int slot,byte[] source,String label)throws Exception{return quickSlots.bind(raw,slot,source,label);}
    public szserver.inventory.Inventory.Address quickSelect(byte[] raw,int slot,Map<szserver.inventory.Inventory.Address,szserver.inventory.ItemStack> candidates)throws Exception{return quickSlots.select(raw,slot,candidates);}
    public record WeaponModuleRequest(szserver.inventory.Inventory.Address target,szserver.inventory.Inventory.Address source){}
    public WeaponModuleRequest weaponModuleRequest(byte[] body)throws Exception{return itemSlotPackets.weaponModule(body);}
    public record ItemSlotRequest(int owner,int sequence,szserver.inventory.Inventory.Address target,szserver.inventory.Inventory.Address source,int slot){}
    public ItemSlotRequest itemSlotRequest(boolean bolt,byte[] raw)throws Exception{return itemSlotPackets.read(bolt,raw);}
    public record CosmeticSkin(byte[] state,int previous,boolean unchanged){}
    public CosmeticSkin nativeSkin(String kind,byte[] raw,int item,int selected)throws Exception{var change=cosmetics.skin(item,decode(codec(kind),raw),selected);return new CosmeticSkin(encode(codec(kind),change.state()),change.previous(),change.unchanged());}
    public Attachment nativePaint(String kind,byte[] raw,int slot,byte[] attached,boolean virtual)throws Exception{Stack original=readStack(raw);var change=cosmetics.paint(original.id(),decode(codec(kind),original.state()),kind,slot,raw,attached,virtual);return new Attachment(encode(codec(kind),change.state()),change.previous(),change.builtin());}
    public record Visual(byte[] state,String previous) {}
    public Visual skin(String kind,byte[] raw,String name)throws Exception{
        Object state=decode(codec(kind),raw);Class<?> visual=Class.forName("865153858",true,loader);
        if(!visual.isInstance(state))throw new IOException("item_has_no_visual_name");
        if((Boolean)visual.getMethod("abstract").invoke(state))throw new IOException("visual_name_locked");
        String previous=(String)visual.getMethod("transient").invoke(state);visual.getMethod("double",String.class).invoke(state,name);
        return new Visual(encode(codec(kind),state),previous);
    }
    private Object cosmeticKey(String kind,int slot)throws Exception{
        String[] descriptor=switch(kind){case "1535556086","259689215"->new String[]{"catch","1173269411"};case "1865555906"->new String[]{"double","1082342295"};case "1176431411","1782792945","810393443"->new String[]{"strictfp","1143465724"};case "1490492938"->new String[]{"throw","531128727"};default->throw new IOException("paint_target_state");};
        Class<?> result=Class.forName(descriptor[1],true,loader);Method read=Arrays.stream(Class.forName("1046176253",true,loader).getMethods()).filter(m->m.getName().equals(descriptor[0])&&Arrays.equals(m.getParameterTypes(),new Class<?>[]{DataInput.class})&&m.getReturnType()==result).findFirst().orElseThrow();int code=kind.equals("1490492938")?slot:-slot-1;
        return read.invoke(null,new DataInputStream(new ByteArrayInputStream(new byte[]{(byte)code})));
    }
    public Attachment nativeSlot(String kind,byte[] parent,byte[] attached,int slot,boolean bolt)throws Exception{var edit=itemSlots.edit(parent,attached,slot,bolt);Stack changed=readStack(edit.stack());return new Attachment(changed.state(),edit.previous(),false);}
    boolean hasHeadlessArchiveFactory(int id)throws IOException{
        return cosmetics!=null&&cosmetics.hasHeadlessArchiveFactory(id);
    }
    byte[] registeredDefault(int id,String kind)throws Exception{
        Class<?> factory=loader.loadClass("1366800141"), state=loader.loadClass("154675812");
        Object item=((Object[])factory.getField("import").get(null))[id];
        Object value=NativeMethods.instance(factory,"default",state).invoke(item);
        if(value==null||!kind.equals(value.getClass().getName()))throw new IOException("native_default_state:"+id);
        return encode(codec(kind),value);
    }
    byte[] nativeItemDefault(int id,String kind)throws Exception{
        Object value=itemSlots.defaultState(id);
        if(value==null||!value.getClass().getName().equals(kind))
            throw new IOException("native_item_default_kind:"+id+":"+kind);
        return encode(codec(kind),value);
    }
    public GameItems.EquipmentStats containerStats(byte[] raw)throws Exception{return itemSlots.container(raw);}
    public byte[] selectableModule(String kind,byte[] raw)throws Exception{
        Object state=decode(codec(kind),raw);
        // The native customization screen uses DEFAULT for a selectable preset.
        state.getClass().getField("static").setBoolean(state,true);
        return encode(codec(kind),state);
    }
    public Attachment attachment(String kind,byte[] raw,int slot,byte[] attached)throws Exception{
        if(slot<0||slot>=18)throw new IOException("module_slot");Object state=decode(codec(kind),raw);Object[] slots=(Object[])Class.forName("1536296909",true,loader).getField("slots").get(null);Map<Object,Object> modules=(Map<Object,Object>)state.getClass().getField("abstract").get(state);Object key=slots[slot],old=modules.get(key);boolean builtin=false;
        if(old!=null){Class<?> base=Class.forName("154675812",true,loader);Object module=null;for(Method method:old.getClass().getMethods())if(method.getName().equals("finally")&&method.getParameterCount()==0&&method.getReturnType()==base){module=method.invoke(old);break;}if(module!=null){try{if(module.getClass().getField("throw").getBoolean(module))throw new IOException("module_locked");builtin=module.getClass().getField("instanceof").getBoolean(module);}catch(NoSuchFieldException ignored){}}}
        Object replacement=attached==null?null:Class.forName("211097523",true,loader).getConstructor(DataInput.class).newInstance(new BoundedNativeInput(attached));if(replacement==null)modules.remove(key);else modules.put(key,replacement);
        byte[] previous=null;if(old!=null){ByteArrayOutputStream bytes=new ByteArrayOutputStream();old.getClass().getMethod("switch",DataOutput.class).invoke(old,new DataOutputStream(bytes));previous=bytes.toByteArray();}
        return new Attachment(encode(codec(kind),state),previous,builtin);
    }
    private Map<Integer,String> moduleFactoryClasses=Map.of(),moduleDefinitions=Map.of();
    private final Map<Integer,Object> nativeModuleFactories=new HashMap<>();
    public void moduleDefinitions(Map<Integer,String> classes,Map<Integer,String> definitions){moduleFactoryClasses=Map.copyOf(classes);moduleDefinitions=Map.copyOf(definitions);}
    /** Genuine factories are loaded lazily only on the inventory worker, never a network/world owner. */
    private Object moduleFactory(int id)throws Exception{
        Object cached=nativeModuleFactories.get(id);if(cached!=null)return cached;
        if(Set.of("native-game-owner","world-tick").contains(Thread.currentThread().getName()))throw new IOException("native_module_factory_on_owner");
        String name=moduleFactoryClasses.get(id),definition=moduleDefinitions.get(id);if(name==null||definition==null)throw new IOException("module_factory_definition_missing:"+id);
        Class<?> type=Class.forName(name,true,loader),gun=Class.forName("1745367406",true,loader),module=Class.forName("62393481",true,loader);
        if(!gun.isAssignableFrom(type)&&!module.isAssignableFrom(type))throw new IOException("module_factory_kind:"+id);
        Object value=cosmetics.factory(id);
        if(gun.isAssignableFrom(type)&&upgradeTables!=null&&!upgradeTables.containsKey(id))upgradeTables.put(id,upgradeTable(value,definition));
        nativeModuleFactories.put(id,value);return value;
    }
    Object childFactory(int id)throws Exception{String name=moduleFactoryClasses.get(id);if(name==null)throw new IOException("module_factory_definition_missing:"+id);Class<?> type=Class.forName(name,true,loader);if(Class.forName("871813794",true,loader).isAssignableFrom(type)||Class.forName(WEAPON_MODULE_FACTORY,true,loader).isAssignableFrom(type)){Object value=cosmetics.factory(id);nativeModuleFactories.put(id,value);return value;}return moduleFactory(id);}
    /** Original global item registry is always restored, including failed native predicates. */
    private <T> T withModuleFactories(java.util.concurrent.Callable<T> operation)throws Exception{return cosmetics.bound(nativeModuleFactories.keySet(),operation);}
    private Object moduleStack(byte[] raw)throws Exception{return Class.forName("211097523",true,loader).getConstructor(DataInput.class).newInstance(new BoundedNativeInput(raw));}
    private int moduleId(Object stack)throws Exception{return (Integer)Arrays.stream(stack.getClass().getMethods()).filter(method->method.getName().equals("continue")&&method.getParameterCount()==0&&method.getReturnType()==int.class).findFirst().orElseThrow(()->new IOException("native_module_item_id_missing")).invoke(stack);}
    private byte[] moduleWire(Object stack)throws Exception{return szserver.net.Wire.bytes(out->stack.getClass().getMethod("switch",DataOutput.class).invoke(stack,out));}
    private Map<Object,Object> moduleMap(Object stack)throws Exception{
        Object state=stack.getClass().getMethod("for",Class.class).invoke(stack,Class.forName("822754569",true,loader));
        if(state==null)throw new IOException("module_weapon_state");return (Map<Object,Object>)state.getClass().getMethod("for").invoke(state);
    }
    private Object prepareModuleGun(byte[] raw)throws Exception{
        int id=new DataInputStream(new ByteArrayInputStream(raw)).readUnsignedShort();Object factory=moduleFactory(id),stack=moduleStack(raw);
        for(Object child:moduleMap(stack).values())ModuleCosmeticCompatibility.childFactory(this,moduleId(child));
        return stack;
    }
    /** Original inventory footprint, including the currently installed modules. Worker only. */
    public int[] weaponGeometry(byte[] raw)throws Exception{
        Object stack=prepareModuleGun(raw);
        return withModuleFactories(()->{Object size=Class.forName("1824362651",true,loader).getMethod("while",stack.getClass()).invoke(null,stack);return new int[]{size.getClass().getField("try").getInt(size),size.getClass().getField("enum").getInt(size)};});
    }
    boolean isHandOverride(int item)throws Exception{
        Object factory=cosmetics.factory(item);
        Class<?> quick=Class.forName("1979736960",true,loader);
        return quick.isInstance(factory)&&(Boolean)quick.getMethod("do").invoke(factory)
                &&(Boolean)quick.getMethod("float").invoke(factory);
    }
    public record WeaponMagazineRules(int capacity,List<Integer> ammunition){
        public WeaponMagazineRules{ammunition=List.copyOf(ammunition);}
    }
    private static WeaponMagazineRules magazineRules(Class<?> gun,Object factory,Object stack)throws Exception{
        int capacity=(Integer)NativeMethods.instance(gun,"default",int.class,stack.getClass()).invoke(factory,stack);
        int[] ammunition=(int[])NativeMethods.instance(gun,"protected",int[].class,stack.getClass()).invoke(factory,stack);
        return ammunition.length==0?null:new WeaponMagazineRules(capacity,Arrays.stream(ammunition).boxed().toList());
    }
    public WeaponMagazineRules weaponMagazineRules(byte[] raw)throws Exception{
        int id=new DataInputStream(new ByteArrayInputStream(raw)).readUnsignedShort();
        String name=moduleFactoryClasses.get(id);
        Class<?> gun=Class.forName("1745367406",true,loader);
        if(name==null||!gun.isAssignableFrom(Class.forName(name,true,loader)))return null;
        Object stack=prepareModuleGun(raw),factory=moduleFactory(id);
        return withModuleFactories(()->magazineRules(gun,factory,stack));
    }
    /** Prepared on the inventory worker using the actual equipped state and its module factories. */
    public szserver.inventory.WeaponProfile weaponProfile(byte[] raw)throws Exception{
        int id=new DataInputStream(new ByteArrayInputStream(raw)).readUnsignedShort();String name=moduleFactoryClasses.get(id);Class<?> gun=Class.forName("1745367406",true,loader);if(name==null||!gun.isAssignableFrom(Class.forName(name,true,loader)))return null;
        Object value=prepareModuleGun(raw),factory=moduleFactory(id);Class<?> stack=value.getClass(),timing=Class.forName("1042667109",true,loader);Object complete=timing.getField("RELOAD_COMPLETE_DURATION").get(null);
        return withModuleFactories(()->{var magazine=magazineRules(gun,factory,value);if(magazine==null)return null;int capacity=magazine.capacity();
            double reload=(Float)NativeMethods.instance(gun,"synchronized",float.class,stack,timing).invoke(factory,value,complete),tactical=(Float)NativeMethods.instance(gun,"switch",float.class,stack,timing).invoke(factory,value,complete);
            double modifier=(Float)NativeMethods.instance(gun,"continue",float.class,stack).invoke(factory,value);if(!Double.isFinite(modifier)||modifier<=0)throw new IOException("weapon_reload_modifier");
            var animation=reloadAnimation(gun,factory,value,timing,(float)modifier);
            List<Double> reloadByRounds=new ArrayList<>();if(gun.getField("cs").getBoolean(factory)){Class<?> player=Class.forName("200241649",true,loader);Method duration=NativeMethods.instance(gun,"void",float.class,stack,int.class,int.class,timing,player);for(int rounds=0;rounds<=capacity;rounds++)reloadByRounds.add(rounds==capacity?0.0:((Float)duration.invoke(factory,value,rounds,capacity-rounds,complete,null)).doubleValue()*modifier);reload=reloadByRounds.get(0)/modifier;tactical=reloadByRounds.get(Math.min(1,capacity))/modifier;}

            float damage=gun.getField("synchronized").getFloat(factory), distant=gun.getField("throw").getFloat(factory);
            // Factor of the body part times the weapon's modifier, as in the tooltip.
            Class<?> part=Class.forName("1307826956",true,loader);Method partFactor=NativeMethods.instance(gun,"char",float.class,stack,part);
            float head=(Float)partFactor.invoke(factory,value,part.getField("HEAD").get(null)),limb=(Float)partFactor.invoke(factory,value,part.getField("LIMB").get(null));
            // Attachments, upgrade level and weapon module; the round is counted per shot.
            Class<?> stat=Class.forName("1392406414",true,loader);
            Method factor=NativeMethods.instance(gun,"char",float.class,stack,stat);
            damage*=(Float)factor.invoke(factory,value,stat.getField("DAMAGE").get(null));
            distant*=(Float)factor.invoke(factory,value,stat.getField("DAMAGE_DISTANT").get(null));
            return new szserver.inventory.WeaponProfile(capacity,magazine.ammunition(),damage,distant,(Float)NativeMethods.instance(gun,"import",float.class,stack).invoke(factory,value),(Float)NativeMethods.instance(gun,"float",float.class,stack).invoke(factory,value),(Float)NativeMethods.instance(gun,"throws",float.class,stack).invoke(factory,value),(Float)NativeMethods.instance(gun,"private",float.class,stack).invoke(factory,value),reload*modifier,tactical*modifier,head,limb,reloadByRounds,animation,szserver.inventory.WeaponProfile.Traits.of(com.google.gson.JsonParser.parseString(moduleDefinitions.get(id)).getAsJsonObject())
                .plates((Float)factor.invoke(factory,value,stat.getField("ARMOR_PLATE_DAMAGE").get(null)),(Float)factor.invoke(factory,value,stat.getField("PLATE_PENETRATING").get(null))));
        });
    }
    private szserver.inventory.WeaponProfile.ReloadAnimation reloadAnimation(Class<?> gun,Object factory,Object stack,Class<?> mode,float modifier)throws Exception{
        int sound=cosmetics.reloadSoundTimeline(gun,factory,stack);
        if(gun.getField("cs").getBoolean(factory)){
            // Stepwise guns use the per-cartridge timeline and leave magazine animation timings unset.
            var shells=new szserver.inventory.WeaponProfile.ShellReload(
                    gun.getField("az").getFloat(factory),gun.getField("ba").getFloat(factory),
                    gun.getField("bm").getFloat(factory),gun.getField("bo").getFloat(factory),
                    gun.getField("bn").getInt(factory),gun.getField("h").getBoolean(factory),modifier);
            return new szserver.inventory.WeaponProfile.ReloadAnimation(null,null,shells,sound);
        }
        var empty=reloadTiming(gun,factory,stack,mode,modifier,"synchronized");
        var tactical=reloadTiming(gun,factory,stack,mode,modifier,"switch");
        return new szserver.inventory.WeaponProfile.ReloadAnimation(empty,tactical,null,sound);
    }
    private static szserver.inventory.WeaponProfile.ReloadTiming reloadTiming(Class<?> gun,Object factory,Object stack,Class<?> mode,float modifier,String method)throws Exception{
        Method timing=NativeMethods.instance(gun,method,float.class,stack.getClass(),mode);
        return new szserver.inventory.WeaponProfile.ReloadTiming(
                (Float)timing.invoke(factory,stack,mode.getField("RELOAD_INTERRUPT_DURATION").get(null))*modifier,
                (Float)timing.invoke(factory,stack,mode.getField("RELOAD_COMPLETE_DURATION").get(null))*modifier,
                (Float)timing.invoke(factory,stack,mode.getField("RELOAD_VISUAL_DURATION").get(null))*modifier);
    }
    Map<Integer,List<List<szserver.net.MeleeProfile>>> meleeProfiles()throws Exception{
        return NativeMeleeProfiles.read(cosmetics);
    }
    boolean defaultModule(int weapon,int selection)throws Exception{
        Object factory=moduleFactory(weapon);
        Class<?> gun=Class.forName("1745367406",true,loader);
        for(int id:(int[])gun.getField("do").get(factory))if(id==selection)return true;
        return false;
    }
    /** Actual native gun initializer populates resource inbuilt_* slots; caller gives this only to a new item. */
    public byte[] initialModules(int id,String kind,byte[] state)throws Exception{
        Object factory=moduleFactory(id);Class<?> gun=Class.forName("1745367406",true,loader);
        Map<?,?> builtins=(Map<?,?>)gun.getField("n").get(factory);
        int[] selectable=(int[])gun.getField("do").get(factory);
        if(builtins.isEmpty()&&selectable.length==0)return state;
        for(Object value:builtins.values())moduleFactory((Integer)value);
        byte[] raw=szserver.net.Wire.bytes(out->{out.writeShort(id);out.writeInt(1);out.writeShort(0);out.writeBoolean(true);out.write(state);out.writeByte(0);});
        Object stack=prepareModuleGun(raw);Object initialized=withModuleFactories(()->{
            restoreSelectableModules(moduleMap(stack),builtins,selectable);
            Map<Object,Object> existing=new LinkedHashMap<>(moduleMap(stack));Arrays.stream(gun.getMethods()).filter(method->method.getName().equals("try")&&method.getReturnType()==void.class&&Arrays.equals(method.getParameterTypes(),new Class<?>[]{stack.getClass()})).findFirst().orElseThrow(()->new IOException("native_builtin_initializer_missing")).invoke(factory,stack);
            Map<Object,Object> current=moduleMap(stack);current.putAll(existing);for(var entry:current.entrySet())if(!existing.containsKey(entry.getKey())){
                Object nested=entry.getValue().getClass().getMethod("for",Class.class).invoke(entry.getValue(),Class.forName("1806321611",true,loader));freshItemState(nested,0,Collections.newSetFromMap(new IdentityHashMap<>()));
            }
            return stack.getClass().getMethod("for",Class.class).invoke(stack,Class.forName(kind,true,loader));
        });return encode(codec(kind),initialized);
    }
    private Object weaponModuleKey()throws Exception{
        return Class.forName("359912486",true,loader).getField("package").get(null);
    }
    Attachment weaponModule(byte[] weapon,String kind,byte[] source)throws Exception{
        Object stack=prepareModuleGun(weapon),factory=moduleFactory(moduleId(stack)),key=weaponModuleKey();
        Class<?> gun=Class.forName("1745367406",true,loader), stackType=stack.getClass();
        Class<?> base=Class.forName("1366800141",true,loader), keyType=Class.forName("1173269411",true,loader);
        if(!gun.isInstance(factory)||!(boolean)NativeMethods.instance(gun,"static",boolean.class).invoke(factory))
            throw new IOException("weapon_module_slot_disabled");
        Object replacement=source==null?null:moduleStack(source);
        Object candidate=replacement==null?null:childFactory(moduleId(replacement));
        return withModuleFactories(()->{
            Method personalOwner=Class.forName("1391289645",true,loader).getMethod("while",stackType,boolean.class);
            String owner=(String)personalOwner.invoke(null,stack,true);
            if(owner==null)throw new IOException("weapon_module_personalization_required");
            if(replacement!=null){
                String moduleOwner=(String)personalOwner.invoke(null,replacement,true);
                if(moduleOwner!=null&&!owner.equals(moduleOwner))throw new IOException("weapon_module_owner_mismatch");
            }
            if(candidate!=null&&!(boolean)gun.getMethod("interface",stackType,base,keyType)
                    .invoke(factory,stack,candidate,key))throw new IOException("weapon_module_incompatible");
            Method getter=NativeMethods.instance(gun,"continue",stackType,stackType,Object.class);
            Object previous=getter.invoke(factory,stack,key);
            if(previous==null&&replacement==null)throw new IOException("weapon_module_slot_empty");
            NativeMethods.instance(Class.forName("1579742958",true,loader),"public",void.class,
                    stackType,stackType,Object.class).invoke(factory,stack,replacement,key);
            Object installed=getter.invoke(factory,stack,key);
            if((installed==null)!=(replacement==null)||replacement!=null&&!Arrays.equals(moduleWire(installed),source))
                throw new IOException("weapon_module_native_set_rejected");
            Object state=stackType.getMethod("for",Class.class).invoke(stack,Class.forName(kind,true,loader));
            return new Attachment(encode(codec(kind),state),previous==null?null:moduleWire(previous),false);
        });
    }
    public record ModuleChange(byte[] state,List<byte[]> removed){}
    private record NativeModuleChange(Object state,List<Object> removed){}
    /** Native factory/parent-slot/bitset/category rule; all mutations are still tentative until journal publication. */
    public ModuleChange nativeModule(byte[] weapon,String kind,int slot,byte[] attached)throws Exception{
        Object stack=prepareModuleGun(weapon),factory=moduleFactory(moduleId(stack));Class<?> gun=Class.forName("1745367406",true,loader),base=Class.forName("1366800141",true,loader),keyType=Class.forName("1173269411",true,loader),module=Class.forName("62393481",true,loader);
        Method moduleMode=module.getMethod("extends",stack.getClass());
        Method canDetach=moduleMode.getReturnType().getMethod("super");
        Method returnsToBag=moduleMode.getReturnType().getMethod("abstract");
        Object replacement=null,candidate=null;if(attached!=null){int id=new DataInputStream(new ByteArrayInputStream(attached)).readUnsignedShort();candidate=moduleFactory(id);replacement=moduleStack(attached);}
        Object next=replacement,definition=candidate;NativeModuleChange nativeChange=withModuleFactories(()->{
            Object[] slots=(Object[])Class.forName("1536296909",true,loader).getField("slots").get(null);if(slot<0||slot>=slots.length)throw new IOException("module_slot");Object key=slots[slot];Map<Object,Object> map=moduleMap(stack);Object old=map.get(key);
            restoreSelectableModules(map,(Map<?,?>)gun.getField("n").get(factory),(int[])gun.getField("do").get(factory));
            Object oldMode=old==null?null:moduleMode.invoke(null,old);
            if(oldMode!=null&&!(Boolean)canDetach.invoke(oldMode))throw new IOException("module_locked");
            if(next!=null&&!(Boolean)gun.getMethod("interface",stack.getClass(),base,keyType).invoke(factory,stack,definition,key))throw new IOException("module_mount_incompatible");
            List<Object> removed=new ArrayList<>();if(oldMode!=null&&(Boolean)returnsToBag.invoke(oldMode))removed.add(old);Method setter=NativeMethods.instance(Class.forName("1579742958",true,loader),"public",void.class,stack.getClass(),stack.getClass(),Object.class);setter.invoke(factory,stack,next,key);map=moduleMap(stack);Object installed=map.get(key);if((next==null)!=(installed==null)||next!=null&&!Arrays.equals(moduleWire(next),moduleWire(installed)))throw new IOException("module_native_set_rejected");
            for(int pass=0;pass<slots.length;pass++){boolean changed=false;for(Object childKey:slots){Object child=map.get(childKey);if(child==null||childKey==key)continue;Object childFactory=moduleFactory(moduleId(child));
                if(!(Boolean)gun.getMethod("interface",stack.getClass(),base,keyType).invoke(factory,stack,childFactory,childKey)){
                    Object mode=moduleMode.invoke(null,child);if(!(Boolean)canDetach.invoke(mode))throw new IOException("module_locked_dependency");
                    setter.invoke(factory,stack,null,childKey);map=moduleMap(stack);if(map.containsKey(childKey))throw new IOException("module_native_remove_rejected");if((Boolean)returnsToBag.invoke(mode))removed.add(child);changed=true;
                }}if(!changed)break;}
            Object state=stack.getClass().getMethod("for",Class.class).invoke(stack,Class.forName(kind,true,loader));return new NativeModuleChange(state,List.copyOf(removed));
        });List<byte[]> removed=new ArrayList<>();for(Object value:nativeChange.removed())removed.add(moduleWire(value));return new ModuleChange(encode(codec(kind),nativeChange.state()),List.copyOf(removed));
    }
    private void restoreSelectableModules(Map<Object,Object> installed,Map<?,?> fixed,int[] selectable)throws Exception{
        if(selectable.length==0||installed.isEmpty())return;
        Class<?> moduleState=Class.forName("1806321611",true,loader);
        var inbuilt=moduleState.getField("instanceof");
        var defaultChoice=moduleState.getField("static");
        for(var entry:installed.entrySet()){
            Object attachment=entry.getValue();
            Object state=attachment.getClass().getMethod("for",Class.class).invoke(attachment,moduleState);
            if(state==null||!inbuilt.getBoolean(state))continue;
            int id=moduleId(attachment);
            // Earlier builds saved selectable presets as permanent configured parts.
            if(!Objects.equals(fixed.get(entry.getKey()),id)&&Arrays.stream(selectable).anyMatch(choice->choice==id)){
                inbuilt.setBoolean(state,false);
                defaultChoice.setBoolean(state,true);
            }
        }
    }
    public record InventoryPoint(int owner,int sequence,int aggregate,int container,int slot,byte[] stack){}
    /** Genuine native inventory point reader/writer. No client gameplay callback is run. */
    public InventoryPoint inventoryPoint(byte[] body)throws Exception{
        if(body.length<9||body.length>9000)throw new IOException("inventory_point_bounds");Class<?> type=Class.forName("1090368269",true,loader);Object packet=type.getConstructor().newInstance();BoundedNativeInput input=new BoundedNativeInput(body);type.getMethod("extends",DataInput.class).invoke(packet,input);if(input.available()!=0)throw new IOException("inventory_point_trailing");
        if(!Arrays.equals(body,szserver.net.Wire.bytes(out->type.getMethod("switch",DataOutput.class).invoke(packet,out))))throw new IOException("inventory_point_not_canonical");
        Object address=type.getField("static").get(packet),stack=type.getField("break").get(packet);Class<?> parent=Class.forName("1799496656",true,loader);
        return new InventoryPoint(parent.getField("volatile").getInt(packet),parent.getField("this").getInt(packet),address.getClass().getField("short").getInt(address),address.getClass().getField("extends").getInt(address),address.getClass().getField("switch").getInt(address),stack==null?null:moduleWire(stack));
    }
    public byte[] moduleCharge(String kind,byte[] raw)throws Exception{if(!kind.equals("342965638"))throw new IOException("module_charge_kind");Object state=decode(codec(kind),raw),charge=state.getClass().getField("finally").get(state);return charge==null?null:moduleWire(charge);}
    public record ModuleInfo(int slot,int item,boolean builtin,boolean locked){}
    public List<ModuleInfo> modules(String kind,byte[] raw)throws Exception{
        Object state=decode(codec(kind),raw);Object[] slots=(Object[])Class.forName("1536296909",true,loader).getField("slots").get(null);Map<?,?> map=(Map<?,?>)state.getClass().getField("abstract").get(state);List<ModuleInfo> result=new ArrayList<>();Class<?> moduleState=Class.forName("1806321611",true,loader);
        for(int i=0;i<slots.length;i++){Object stack=map.get(slots[i]);if(stack==null)continue;Object child=stack.getClass().getMethod("for",Class.class).invoke(stack,moduleState);result.add(new ModuleInfo(i,moduleId(stack),child!=null&&moduleState.getField("instanceof").getBoolean(child),child!=null&&moduleState.getField("throw").getBoolean(child)));}return List.copyOf(result);
    }
    public void registerStateless(int id)throws Exception {Class<?> factory=Class.forName("1366800141",true,loader);Object[] registry=(Object[])factory.getField("import").get(null);if(id<1||id>=registry.length)throw new IllegalArgumentException("factory_id");if(registry[id]==null)factory.getConstructor(int.class).newInstance(id);}
    /** Native palette initializer, before synthetic headless state registrations.
     * The same canonical constructors are used by the client block bootstrap. */
    public void warmBlockItems()throws Exception{
        Class.forName("1959919792",true,loader);Class.forName("683052146",true,loader);
        Class.forName("1648977992",true,loader).getMethod("throws").invoke(null);
        Class<?> palette=Class.forName("1872807016",true,loader);palette.getMethod("class").invoke(null);palette.getMethod("continue").invoke(null);
    }
    /** Reviewed fixed-ID/native-int constructors; no invented JSON resource contexts. */
    public void warmDeveloperItems()throws Exception{
        Class<?> base=Class.forName("1366800141",true,loader);Object[] table=(Object[])base.getField("import").get(null);
        for(var row:NativeInventoryCatalogRelease.BLOCK_FACTORIES.entrySet()){
            int id=row.getKey();String name=row.getValue();
            if(table[id]==null)Class.forName(name,true,loader).getConstructor(int.class).newInstance(id);
            if(!table[id].getClass().getName().equals(name))throw new IllegalStateException("native_legacy_block_factory_conflict:"+id);
        }
        for(var row:NativeDeveloperItemsRelease.FACTORIES.entrySet()){
            int id=row.getKey();String name=row.getValue();
            if(table[id]==null){Class<?> type=Class.forName(name,true,loader);if(id==15789||id==16504)type.getConstructor().newInstance();else type.getConstructor(int.class).newInstance(id);}
            if(table[id]==null||!table[id].getClass().getName().equals(name))throw new IllegalStateException("native_developer_factory_conflict:"+id);
        }
    }
    /** Lightweight headless factory: the real native state constructor, with no rendering/config load. */
    public void registerStateful(int id,String kind)throws Exception {
        if(!kind.matches("[0-9]+"))throw new IllegalArgumentException("state_class_name");Class<?> base=Class.forName("154675812",true,loader);if(!base.isAssignableFrom(Class.forName(kind,true,loader)))throw new IllegalArgumentException("state_base_class");
        Class<?> nativeFactory=Class.forName("1366800141",true,loader);Object[] registry=(Object[])nativeFactory.getField("import").get(null);if(id<1||id>=registry.length)throw new IOException("native_item_registry_id_out_of_range:"+id);
        if(registry[id]!=null){Method stateFactory=Arrays.stream(nativeFactory.getMethods()).filter(m->m.getName().equals("default")&&m.getParameterCount()==0&&m.getReturnType()==base).findFirst().orElseThrow();Object existing=stateFactory.invoke(registry[id]);if(existing!=null&&existing.getClass().getName().equals(kind)||kind.equals("154675812"))return;throw new IllegalStateException("headless_factory_state_conflict:"+id);}
        Constructor<?> factory=factories.get(kind);if(factory==null){String name="szserver.bridge.StateFactory_"+kind;factory=loader.define(name,factoryBytecode(name.replace('.','/'),kind)).getConstructor(int.class);factories.put(kind,factory);}factory.newInstance(id);
    }
    static byte[] factoryBytecode(String name,String kind)throws IOException {
        return factoryBytecode(name,kind,false);
    }
    /** Scene resource factories use the genuine CLIENT neutral identity, without selecting a mode
     * or importing an invented empty tag that would reset other constructor defaults. */
    static byte[] factoryBytecode(String name,String kind,boolean neutral)throws IOException {
        ByteArrayOutputStream bytes=new ByteArrayOutputStream();DataOutputStream out=new DataOutputStream(bytes);out.writeInt(0xcafebabe);out.writeShort(0);out.writeShort(52);out.writeShort(neutral?26:17);
        utf(out,name);clazz(out,1);utf(out,"1366800141");clazz(out,3);utf(out,"<init>");utf(out,"(I)V");pair(out,12,5,6);pair(out,10,4,7);utf(out,"Code");utf(out,"default");utf(out,"()L154675812;");utf(out,kind);clazz(out,12);utf(out,"()V");pair(out,12,5,14);pair(out,10,13,15);
        if(neutral){utf(out,"154675812");clazz(out,17);utf(out,"package");utf(out,"Ljava/util/UUID;");pair(out,12,19,20);pair(out,9,18,21);utf(out,"switch");pair(out,12,23,20);pair(out,9,18,24);}
        out.writeShort(0x21);out.writeShort(2);out.writeShort(4);out.writeShort(0);out.writeShort(0);out.writeShort(2);
        method(out,5,6,2,new byte[]{0x2a,0x1b,(byte)0xb7,0,8,(byte)0xb1});method(out,10,11,1,neutral?new byte[]{(byte)0xbb,0,13,0x59,(byte)0xb7,0,16,0x59,(byte)0xb2,0,25,(byte)0xb5,0,22,(byte)0xb0}:new byte[]{(byte)0xbb,0,13,0x59,(byte)0xb7,0,16,(byte)0xb0},neutral?3:2);out.writeShort(0);return bytes.toByteArray();
    }
    private static void utf(DataOutputStream out,String value)throws IOException{out.writeByte(1);out.writeUTF(value);}
    private static void clazz(DataOutputStream out,int name)throws IOException{out.writeByte(7);out.writeShort(name);}
    private static void pair(DataOutputStream out,int type,int first,int second)throws IOException{out.writeByte(type);out.writeShort(first);out.writeShort(second);}
    private static void method(DataOutputStream out,int name,int descriptor,int locals,byte[] code)throws IOException{method(out,name,descriptor,locals,code,2);}
    private static void method(DataOutputStream out,int name,int descriptor,int locals,byte[] code,int stack)throws IOException{out.writeShort(1);out.writeShort(name);out.writeShort(descriptor);out.writeShort(1);out.writeShort(9);out.writeInt(12+code.length);out.writeShort(stack);out.writeShort(locals);out.writeInt(code.length);out.write(code);out.writeShort(0);out.writeShort(0);}
    public Magazine inspectMagazine(byte[] input)throws Exception {
        return inspectMagazine("1535556086",input);
    }
    public Magazine inspectMagazine(String kind,byte[] input)throws Exception {
        if(!Set.of("1535556086","259689215").contains(kind))throw new IOException("magazine_state_kind");
        Object state=decode(codec(kind),input);UUID identity=(UUID)Class.forName("154675812",true,loader).getDeclaredField("package").get(state);
        Object stack=state.getClass().getField("void").get(state);int ammo=0,rounds=0;
        if(stack!=null){ByteArrayOutputStream bytes=new ByteArrayOutputStream();stack.getClass().getMethod("switch",DataOutput.class).invoke(stack,new DataOutputStream(bytes));DataInputStream in=new DataInputStream(new ByteArrayInputStream(bytes.toByteArray()));ammo=in.readUnsignedShort();rounds=in.readInt();}
        int magazineFactory=0;Object[] slots=(Object[])Class.forName("1536296909",true,loader).getField("slots").get(null);Object attachment=((Map<?,?>)state.getClass().getField("abstract").get(state)).get(slots[13]);if(attachment!=null){ByteArrayOutputStream bytes=new ByteArrayOutputStream();attachment.getClass().getMethod("switch",DataOutput.class).invoke(attachment,new DataOutputStream(bytes));magazineFactory=new DataInputStream(new ByteArrayInputStream(bytes.toByteArray())).readUnsignedShort();}
        return new Magazine(identity,ammo,rounds,magazineFactory);
    }

    public byte[] freshIdentity(String stateClass, byte[] input) throws Exception {
        Codec codec = codec(stateClass);
        Object state = decode(codec, input);
        Class<?> base = Class.forName("154675812", true, loader);
        if (!base.isInstance(state)) throw new IllegalArgumentException("unsupported_state_identity");
        base.getDeclaredField("package").set(state, UUID.randomUUID());
        return encode(codec, state);
    }
    /** Traverse only native item containment, never arbitrary game/world object graphs. */
    public byte[] freshTreeIdentity(String kind,byte[] input)throws Exception{
        Codec codec=codec(kind);Object state=decode(codec,input);
        freshItemState(state,0,Collections.newSetFromMap(new IdentityHashMap<>()));return encode(codec,state);
    }
    private void freshItemState(Object state,int depth,Set<Object> visited)throws Exception{
        if(state==null||!visited.add(state))return;if(depth>8||visited.size()>128)throw new IOException("grant_nested_item_limit");
        Class<?> base=Class.forName("154675812",true,loader),stack=Class.forName("211097523",true,loader);
        if(!base.isInstance(state))throw new IOException("grant_state_identity");base.getField("package").set(state,UUID.randomUUID());
        for(Field field:state.getClass().getFields())if(!java.lang.reflect.Modifier.isStatic(field.getModifiers())){
            Object value=field.get(state);Collection<?> children=value instanceof Map<?,?> map?map.values():value instanceof Collection<?> list?list:value instanceof Object[] array?Arrays.asList(array):Collections.singleton(value);
            for(Object child:children)if(child!=null&&stack.isInstance(child)){
                Object nested=null;for(Method method:stack.getMethods())if(method.getName().equals("finally")&&method.getParameterCount()==0&&method.getReturnType()==base){nested=method.invoke(child);break;}freshItemState(nested,depth+1,visited);
            }
        }
    }
    public UUID identity(String kind,byte[] input)throws Exception{
        Object state=decode(codec(kind),input);Object id=Class.forName("154675812",true,loader).getDeclaredField("package").get(state);return id instanceof UUID value?value:new UUID(0,0);
    }
    public byte[] withIdentity(String kind,byte[] input,UUID identity)throws Exception{
        Codec codec=codec(kind);Object state=decode(codec,input);Class.forName("154675812",true,loader).getDeclaredField("package").set(state,identity);return encode(codec,state);
    }

    public byte[] nbtRoundTrip(String stateClass, byte[] input) throws Exception {
        Codec codec = codec(stateClass);
        Object state = decode(codec, input);
        Object nbt = compound.getConstructor().newInstance();
        codec.exportNbt().invoke(state, nbt);
        codec.importNbt().invoke(state, nbt);
        return encode(codec, state);
    }

    public byte[] setInteger(String stateClass, byte[] input, String key, int value) throws Exception {
        Codec codec = codec(stateClass);
        Object state = decode(codec, input);
        Object nbt = compound.getConstructor().newInstance();
        codec.exportNbt().invoke(state, nbt);
        compound.getMethod("while", String.class, int.class).invoke(nbt, key, value);
        codec.importNbt().invoke(state, nbt);
        return encode(codec, state);
    }

    public int readInteger(String stateClass, byte[] input, String key) throws Exception {
        Codec codec = codec(stateClass);
        Object nbt = compound.getConstructor().newInstance();
        codec.exportNbt().invoke(decode(codec, input), nbt);
        // JVM bytecode permits methods distinguished only by return type.
        // These obfuscated classes use that feature; getMethod is ambiguous.
        Method getter = Arrays.stream(compound.getMethods())
            .filter(m -> m.getName().equals("strictfp") && m.getReturnType() == int.class
                && Arrays.equals(m.getParameterTypes(), new Class<?>[]{String.class}))
            .findFirst().orElseThrow(() -> new NoSuchMethodException("NBT integer getter"));
        return (Integer) getter.invoke(nbt, key);
    }

    @Override public void close() throws IOException { loader.close(); }
}
