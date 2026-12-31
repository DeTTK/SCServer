package szserver.client;

import com.google.gson.*;
import java.io.IOException;
import szserver.inventory.CatalogDefinitions;
import szserver.util.GameResources;
import szserver.util.ItemResources;
import szserver.util.Json;
import java.nio.file.*;
import java.util.*;

/** Live native serializers, not Python ports. All calls on the command worker. */
public final class GameItems implements AutoCloseable {
    public ClientStateAdapter.DropPolicy dropPolicy(szserver.inventory.ItemStack stack)throws Exception{
        JsonObject definition=definitions.getAsJsonObject(Integer.toString(stack.id()));
        boolean resourceAllowsDrop=(!definition.has("can_drop_manually")||definition.get("can_drop_manually").getAsBoolean())
            &&(!definition.has("bind_state")||!Set.of("no_drop","non_drop").contains(definition.get("bind_state").getAsString().toLowerCase(Locale.ROOT)));
        byte[] raw=szserver.net.InventoryPackets.stack(stack);
        return adapter.dropPolicy(stack.id(),Arrays.copyOfRange(raw,1,raw.length),resourceAllowsDrop);
    }
    /** What happens to an item in the backpack when its owner dies: it stays, lies there for everybody, goes into the lost backpack or is gone. */
    public enum Fate{KEPT,LOOSE,PACKED,GONE}
    public Fate fate(szserver.inventory.ItemStack stack)throws Exception{
        var row=definitions.getAsJsonObject(Integer.toString(stack.id()));
        if(row!=null&&row.has("type")&&row.get("type").getAsString().equals("key_holder"))return Fate.KEPT; // keys in a holder are safe
        byte[] raw=szserver.net.InventoryPackets.stack(stack);
        return fate(adapter.binding(stack.id(),Arrays.copyOfRange(raw,1,raw.length)),row!=null&&row.has("bind_state")?row.get("bind_state").getAsString().toLowerCase(Locale.ROOT):"none");
    }
    /** own = binding of this very stack or null, resource = "bind_state" of the item. */
    public static Fate fate(String own,String resource){
        boolean material=resource.equals("personal_drop_on_get");
        if(own!=null)return switch(own){
            case "NONE"->Fate.LOOSE;
            case "DUPSA"->material?Fate.PACKED:Fate.LOOSE;
            case "PERSONAL_DROP","PERSONAL_DROP_ON_GET"->Fate.PACKED;
            default->Fate.KEPT;
        };
        return material?Fate.PACKED:switch(resource){case "none","dupsa"->Fate.LOOSE;case "remove_on_death"->Fate.GONE;default->Fate.KEPT;};
    }
    public boolean bindsOnUse(szserver.inventory.ItemStack stack)throws Exception{
        byte[] raw=szserver.net.InventoryPackets.stack(stack);
        return adapter.bindsOnUse(stack.id(),Arrays.copyOfRange(raw,1,raw.length));
    }
    private final Map<Integer,byte[]> factoryDefaults=new HashMap<>();
    private final Set<String> verified=new HashSet<>();
    private final Map<String,String> codecFailures=new TreeMap<>();
    private final ClientStateAdapter adapter;
    private final JsonObject registry,intrinsicDefinitions;
    private final Path runtime;
    public GameItems(Path runtime,Path registryPath)throws Exception{
        this(runtime,registryPath,null);
    }
    public GameItems(Path runtime,Path registryPath,Path manifestPath)throws Exception{
        this(runtime,registryPath,manifestPath,null);
    }
    public GameItems(Path runtime,Path registryPath,Path manifestPath,Path installedWeights)throws Exception{
        this.runtime=runtime.toRealPath();
        if(manifestPath!=null){
            JsonObject manifest=JsonParser.parseString(RuntimeFiles.readString(manifestPath)).getAsJsonObject();
            for(var entry:manifest.getAsJsonObject("classes_sha256").entrySet()){
                String name=entry.getKey();if(!name.matches("[0-9]+"))throw new IllegalArgumentException("invalid_runtime_manifest_class");
                String hash=HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(RuntimeFiles.read(runtime.resolve("classes").resolve(name+".class"))));
                if(!hash.equals(entry.getValue().getAsString()))throw new IllegalStateException("client_runtime_release_changed:"+name);
            }
        }
        NativeBlockItemsRelease.verifyRuntime(runtime);
        NativeDeveloperItemsRelease.verifyRuntime(runtime);
        NativeStorageLayoutRelease.verifyRuntime(runtime);
        NativeInventoryCatalogRelease.verifyRuntime(runtime);
        adapter=new ClientStateAdapter(runtime);adapter.warmBlockItems();adapter.warmDeveloperItems();
        adapter.loadBaseWeights(installedWeights);
        intrinsicDefinitions=adapter.intrinsicDefinitions();
        Path configRoot=ItemResources.root(registryPath);
        if(GameResources.mounted(configRoot))ItemResources.registerIntrinsic(configRoot,intrinsicDefinitions);
        registry=adapter.itemCodecs(registryPath.resolveSibling("../fixtures/item-definitions.json").normalize());
        for(var entry:registry.entrySet()){JsonObject row=entry.getValue().getAsJsonObject();int id=Integer.parseInt(entry.getKey());if(row.has("state"))adapter.registerStateful(id,row.get("state").getAsString());else adapter.registerStateless(id);}
        // Verify each installed state serializer before the server listens.
        // A failed codec is explicitly unavailable, never substituted with a guessed state.
        for(var entry:registry.entrySet()){
            var row=entry.getValue().getAsJsonObject();
            if(!row.has("state"))continue;
            String kind=row.get("state").getAsString();
            if(verified.contains(kind))continue;
            try{
                byte[] state=adapter.registeredDefault(Integer.parseInt(entry.getKey()),kind);
                if(!Arrays.equals(state,adapter.roundTrip(kind,state)))throw new IOException("state_roundtrip");
                verified.add(kind);
                codecFailures.remove(kind);
            }catch(Exception error){codecFailures.put(kind,Objects.toString(error.getMessage(),error.getClass().getSimpleName()));}
        }
    }
    public Map<String,String> codecFailures(){return Map.copyOf(codecFailures);}
    private JsonObject definitions;
    private final Map<Integer,ClientStateAdapter.FactoryMetadata> inventoryFacts=new HashMap<>();
    private boolean itemResourcesMounted;
    public szserver.inventory.LootboxCatalog lootboxes(Path root,szserver.inventory.ItemCatalog catalog)throws Exception{
        if(!itemResourcesMounted)throw new IllegalStateException("item_configs_xeon_not_mounted");
        Map<String,Integer> aliases=new HashMap<>();
        Set<String> ambiguous=new HashSet<>();
        for(var entry:definitions.entrySet()){
            var row=entry.getValue().getAsJsonObject();
            if(!row.has("unlocalized_name"))continue;
            String name=row.get("unlocalized_name").getAsString();
            if(aliases.putIfAbsent(name,Integer.parseInt(entry.getKey()))!=null)ambiguous.add(name);
        }
        aliases.keySet().removeAll(ambiguous);
        return new szserver.inventory.LootboxCatalog(catalog,
                adapter.lootTables(root.resolve("resources/configs"),catalog,aliases));
    }
    public record MedicineStages(long startMillis,long activeMillis,long endMillis,Map<String,Float> stats,String key,boolean stopOnFullHealth){
        public static final MedicineStages NONE=new MedicineStages(0,0,0,Map.of(),null,false);
        public MedicineStages{stats=Map.copyOf(stats);}
    }
    public record MedicineRules(long useMillis,float instantStamina,boolean persistent,int food,float saturation,int calories,int drunkTicks,float toxicity,boolean quickEligible,int quickRank,MedicineStages stages,boolean active){
        public MedicineRules(long useMillis,float instantStamina,boolean persistent,int food,float saturation,int calories,int drunkTicks,float toxicity,boolean quickEligible,int quickRank){this(useMillis,instantStamina,persistent,food,saturation,calories,drunkTicks,toxicity,quickEligible,quickRank,MedicineStages.NONE,false);}
    }
    public record Medicine(int id,String group,int priority,boolean fast,int fastPriority,double duration,double cooldown,float instant,Map<String,Float> stats,MedicineRules rules){
        public Medicine(int id,String group,int priority,boolean fast,int fastPriority,double duration,double cooldown,float instant,Map<String,Float> stats){this(id,group,priority,fast,fastPriority,duration,cooldown,instant,stats,new MedicineRules(0,0,false,0,0,0,0,0,fast,fastPriority));}
        public Medicine activeUse(){var stage=rules.stages();return new Medicine(id,group,priority,false,fastPriority,stage.activeMillis()/1000d,cooldown,0,stage.stats(),new MedicineRules(rules.useMillis(),0,false,0,0,0,0,0,false,rules.quickRank(),stage,true));}
        public String cooldownKey(){return group==null?"item/"+id:group;}
    }
    public record QuickBinding(int item,String label,UUID identity){}
    public record QuickSlots(byte[] state,byte[] frame,Map<Integer,QuickBinding> bindings){
        public QuickSlots{state=state.clone();frame=frame.clone();bindings=Map.copyOf(bindings);}
        @Override public byte[] state(){return state.clone();}@Override public byte[] frame(){return frame.clone();}
    }
    public ClientStateAdapter.QuickBindRequest quickBindRequest(byte[] raw)throws Exception{return adapter.quickBindRequest(raw);}
    public int quickUseRequest(byte[] raw)throws Exception{return adapter.quickUseRequest(raw);}
    public QuickSlots quickSlots(byte[] raw)throws Exception{return adapter.quickSlots(raw);}
    public QuickSlots quickBind(byte[] raw,int slot,szserver.inventory.ItemStack source,String label)throws Exception{byte[] wire=source==null?null:szserver.net.InventoryPackets.stack(source);return adapter.quickBind(raw,slot,wire==null?null:Arrays.copyOfRange(wire,1,wire.length),label);}
    public szserver.inventory.Inventory.Address quickSelect(byte[] raw,int slot,Map<szserver.inventory.Inventory.Address,szserver.inventory.ItemStack> candidates)throws Exception{return adapter.quickSelect(raw,slot,candidates);}
    public record MedicineEffect(int id,long until,Medicine medicine){}
    private final Map<Integer,Medicine> medicines=new HashMap<>();private Set<Integer> firearmFactories=Set.of();
    public Map<Integer,List<List<szserver.net.MeleeProfile>>> meleeProfiles()throws Exception{return adapter.meleeProfiles();}
    public boolean firearm(int id){return firearmFactories.contains(id);}
    private final Map<Integer,szserver.inventory.ExplosiveProfile> explosives=new HashMap<>();
    private final Map<Integer,szserver.inventory.ExplosiveProfile> mineBlasts=new HashMap<>();
    public szserver.inventory.ExplosiveProfile mineBlast(int item){return mineBlasts.get(item);}
    public Map<Integer,szserver.inventory.ExplosiveProfile> explosives(){return Map.copyOf(explosives);}
    private Map<String,Integer> statOrdinals=Map.of();
    public Map<Integer,Medicine> medicines(){return Map.copyOf(medicines);}
    public boolean medicineAllowed(int id,String mode,String location)throws Exception{return adapter.medicineAllowed(id,mode,location);}
    public ClientStateAdapter.MedicineRequest medicineRequest(byte[] body)throws Exception{return adapter.medicineRequest(body);}
    public Map<String,Float> medicineStats(Collection<Map<String,Float>> banks)throws Exception{return adapter.medicineStats(banks);}
    public byte[] medicineEffects(List<Integer> removed,Collection<MedicineEffect> added,Set<Integer> suppressed,long now)throws Exception{return adapter.medicineEffects(removed,added,suppressed,now);}
    public Map<String,Integer> statOrdinals(){return statOrdinals;}
    public String upgradeTag()throws Exception{return adapter.upgradeTag();}
    public void warmGameplay(Path definitionsPath,Path artifactSettings)throws Exception{
        NativeMedicineRelease.verify(runtime);
        if(definitions!=null)throw new IllegalStateException("gameplay_already_warmed");
        Path fixtures=definitionsPath.getParent().toRealPath();JsonObject manifest=JsonParser.parseString(RuntimeFiles.readString(fixtures.resolve("native-gameplay-manifest.json"))).getAsJsonObject();
        for(var entry:manifest.getAsJsonObject("classes_sha256").entrySet()){
            if(!entry.getKey().matches("[0-9]+"))throw new IllegalArgumentException("native_gameplay_manifest_class");verifyDigest(runtime.resolve("classes").resolve(entry.getKey()+".class"),entry.getValue().getAsString());
        }
        for(var entry:manifest.getAsJsonObject("files_sha256").entrySet()){
            if(Set.of("item-definitions.json","artifact-settings.json","native-item-names.json","native-resource-stack-defaults.json",
                    "native-builtin-definitions.json","native-legacy-block-item-definitions.json",
                    "native-resources/assets/bundle/artefact_properties_blocklist.json","native-resources/assets/stalker/upgrade.json").contains(entry.getKey()))continue;
            Path file=fixtures.resolve(entry.getKey()).toRealPath();if(!file.startsWith(fixtures))throw new IllegalArgumentException("native_gameplay_manifest_path");verifyDigest(file,entry.getValue().getAsString());
        }
        ItemResources.registerIntrinsic(ItemResources.root(definitionsPath),intrinsicDefinitions);
        NativeStorageLayoutRelease.verifyFile(fixtures.resolve("native-storage-layout.json"));
        JsonObject catalog=szserver.inventory.CatalogDefinitions.read(definitionsPath);Map<Integer,String> armors=new TreeMap<>();Map<String,Integer> names=new TreeMap<>();
        itemResourcesMounted=GameResources.mounted(ItemResources.root(definitionsPath));
        var installedRows=ItemResources.definitions(ItemResources.root(definitionsPath));
        adapter.loadItemWeights(installedRows);
        registry.keySet().retainAll(catalog.keySet());
        List<Integer> archiveDefaults=registerArchiveResources(catalog,names);
        names=ItemResources.names(installedRows);
        for(var entry:catalog.entrySet()){
            JsonObject item=entry.getValue().getAsJsonObject();String type=item.get("type").getAsString();
            int id=Integer.parseInt(entry.getKey());
            if(type.equals("armor"))armors.put(id,item.toString());
        }
        // Real gun factories read animation metadata and collision boxes while
        // preparing pure inventory rules. These roots are shipped with the server.
        Path configRoot=szserver.util.ItemResources.root(definitionsPath);
        for(Path extra:List.of(configRoot,configRoot.resolveSibling("boxes")))
            if(szserver.util.GameResources.exists(extra))adapter.resources(extra);
        if(itemResourcesMounted)adapter.warmWeaponModules();
        adapter.warmItemNames(names);adapter.warmArmor(armors);
        adapter.warmArmorUpgrades(configRoot,armors);
        adapter.warmArtifactSettings(configRoot);definitions=catalog;
        LauncherPackets.verifyManifest(fixtures.getParent(),runtime,"native-weapon-modules.json");LauncherPackets.verifyManifest(fixtures.getParent(),runtime,"native-weapon-jamming.json");
        Map<Integer,String> moduleClasses=new HashMap<>(),moduleDefs=new HashMap<>();for(var entry:registry.entrySet())if(entry.getValue().getAsJsonObject().has("definition")){int id=Integer.parseInt(entry.getKey());if(catalog.has(entry.getKey())){moduleClasses.put(id,entry.getValue().getAsJsonObject().get("definition").getAsString());moduleDefs.put(id,catalog.get(entry.getKey()).toString());}}
        Map<Integer,String> resourceDeclarations=new HashMap<>();
        if(itemResourcesMounted){
            for(var entry:installedRows.entrySet())
                resourceDeclarations.put(Integer.parseInt(entry.getKey()),entry.getValue().toString());
        }
        adapter.warmCosmetics(moduleClasses,moduleDefs,resourceDeclarations);
        adapter.moduleDefinitions(moduleClasses,moduleDefs);
        for(int id:archiveDefaults){
            JsonObject row=registry.getAsJsonObject(Integer.toString(id));
            String kind=row.get("state").getAsString();
            byte[] state=adapter.nativeItemDefault(id,kind);
            if(!Arrays.equals(state,adapter.roundTrip(kind,state)))throw new IllegalStateException("archive_item_default_state:"+id);
            verified.add(kind);
            codecFailures.remove(kind);
            factoryDefaults.put(id,state);
        }
        firearmFactories=adapter.firearmFactories();
        medicines.clear();medicines.putAll(adapter.warmMedicines());statOrdinals=adapter.statOrdinals();for(var entry:catalog.entrySet()){
            JsonObject item=entry.getValue().getAsJsonObject();int id=Integer.parseInt(entry.getKey());
            if(item.has("behaviour")&&"claymore".equals(item.get("behaviour").getAsString())&&item.has("explosive_props"))
                mineBlasts.put(id,adapter.explosive(id,item.get("explosive_props").toString()));
            if(item.get("type").getAsString().equals("extreme_tradepack")&&item.has("explosive_props"))
                mineBlasts.put(id,adapter.explosive(id,item.get("explosive_props").toString()));
            if(item.get("type").getAsString().equals("grenade"))explosives.put(id,adapter.explosive(id,(item.has("explosive_props")?item.getAsJsonObject("explosive_props"):item).toString()));

        }
    }
    private static boolean boltFactory(JsonObject row) {
        if(row==null||!row.has("definition"))return false;
        String type=row.get("definition").getAsString();
        return type.equals(NativeBoltFactory.BOLT_CLASS)||type.equals(NativeBoltFactory.GEM_CLASS);
    }

    private static boolean archiveFactory(JsonObject row) {
        return boltFactory(row) || row!=null && row.has("definition")
                && (NativeMedicines.resourceType(row.get("definition").getAsString())
                    ||row.get("definition").getAsString().equals(ClientStateAdapter.WEAPON_MODULE_FACTORY)
                    ||NativeItemSlots.equipmentState(row.get("definition").getAsString())!=null);
    }

    private List<Integer> registerArchiveResources(JsonObject catalog,Map<String,Integer> names)throws Exception {
        var archiveDefaults=new ArrayList<Integer>();
        for(var entry:catalog.entrySet()){
            var definition=entry.getValue().getAsJsonObject();
            if(!ItemResources.hasDynamicRegistration(definition))continue;
            String key=entry.getKey();
            int id=Integer.parseInt(key);
            String kind=definition.get("type").getAsString();
            String type=switch(kind){
                case "weapon_module" -> ClientStateAdapter.WEAPON_MODULE_FACTORY;
                case "bolt" -> NativeBoltFactory.BOLT_CLASS;
                case "bolt_gem" -> NativeBoltFactory.GEM_CLASS;
                default -> {
                    String equipment=NativeItemSlots.equipmentFactory(kind);
                    yield equipment==null?NativeMedicines.factoryClass(kind):equipment;
                }
            };
            String expectedState=kind.equals("weapon_module")?"623024217":NativeItemSlots.equipmentState(type);
            if(expectedState==null&&kind.equals("bolt"))expectedState="556314267";
            if(expectedState==null&&kind.equals("bolt_gem"))expectedState="907717666";
            if(registry.has(key)){
                var current=registry.getAsJsonObject(key);
                String currentState=current.has("state")?current.get("state").getAsString():null;
                if(!archiveFactory(current)||!current.get("definition").getAsString().equals(type)
                        ||expectedState!=null&&!expectedState.equals(currentState))
                    throw new java.io.IOException("item_resource_state_conflict:"+id);
            }else{
                var row=new JsonObject();
                row.addProperty("definition",type);
                if(expectedState==null)adapter.registerStateless(id);
                else{
                    adapter.registerStateful(id,expectedState);
                    row.addProperty("state",expectedState);
                }
                registry.add(key,row);
            }
            if(expectedState!=null){
                archiveDefaults.add(id);
            }
            if(!definition.has("unlocalized_name"))continue;
            String name=definition.get("unlocalized_name").getAsString();
            Integer previous=names.putIfAbsent(name,id);
            if(previous!=null&&previous!=id)throw new java.io.IOException("item_resource_duplicate_name:"+name);
        }
        return archiveDefaults;
    }

    private static float number(JsonObject item,String key,float fallback){float value=item.has(key)?item.get(key).getAsFloat():fallback;if(!Float.isFinite(value))throw new IllegalArgumentException("resource_number_nonfinite:"+key);return value;}
    private static void verifyDigest(Path file,String expected)throws Exception{String actual=HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(RuntimeFiles.read(file)));if(!actual.equals(expected))throw new java.io.IOException("native_gameplay_release_changed:"+file.getFileName());}
    public Map<String,Float> artifactStats(szserver.inventory.ItemStack artifact)throws Exception{
        byte[] wire=szserver.net.InventoryPackets.stack(artifact);return adapter.artifactStats(Arrays.copyOfRange(wire,1,wire.length));
    }
    public record EquipmentStats(Map<String,Float> total,Map<String,Float> artifacts){}
    /** Command-worker authoring for NPCs, using the same native armor/artifact calculators as players. */
    public szserver.world.ActorEquipment actorEquipment(Path root,List<Integer> worn,Integer held,boolean encumbered,JsonObject dress)throws Exception{
        if(definitions==null)warmGameplay(root.resolve("fixtures/item-definitions.json"),root.resolve("fixtures/artifact-settings.json"));
        if(worn.size()>2)throw new IllegalArgumentException("actor_equipment_slots");List<szserver.inventory.ItemStack> equipment=new ArrayList<>();Set<String> slots=new HashSet<>();Map<Integer,szserver.inventory.ItemStack> roots=new TreeMap<>();
        for(int id:worn){JsonObject definition=definitions.getAsJsonObject(Integer.toString(id));if(definition==null)throw new IllegalArgumentException("actor_equipment_item");String type=definition.get("type").getAsString();if(!Set.of("armor","backpack","container","tradepack","extreme_tradepack").contains(type)||!slots.add(type.equals("armor")?"armor":"backpack"))throw new IllegalArgumentException("actor_equipment_slot");var stack=createStack(id,1,0,dress!=null&&type.equals("armor")?SuitLook.of(dress).tags():new JsonObject());equipment.add(stack);roots.put(type.equals("armor")?1:3,stack);}
        var weapon=held==null?null:createStack(held,1,0,new JsonObject());if(weapon!=null)roots.put(6,weapon);
        var hand=held==null?null:definitions.getAsJsonObject(Integer.toString(held));boolean prop=hand!=null&&"custom".equals(hand.get("type").getAsString()); // bottle, cards ...: shown, but nothing to shoot with
        Map<Integer,byte[]> visual=new TreeMap<>();for(int container=0;container<12;container++){var stack=roots.get(container);visual.put(55+container,stack==null?null:appearance(stack));}
        visual.put(89,new byte[]{0,0});visual.put(91,new byte[]{0});visual.put(127,new byte[]{(byte)(weapon==null?0:1)});
        visual.put(124,weapon==null?null:new byte[]{0,6,0,0});
        UUID identity=weapon==null?null:identity(weapon);
        visual.put(125,identity==null?null:java.nio.ByteBuffer.allocate(16).putLong(identity.getMostSignificantBits()).putLong(identity.getLeastSignificantBits()).array());
        visual.put(126,weapon==null?null:szserver.net.InventoryPackets.stack(weapon));
        var profile=szserver.world.ActorEquipment.stats(equipmentSummary(equipment).total(),encumbered,prop?null:weapon);
        return new szserver.world.ActorEquipment(profile.movement(),profile.energyCapacity(),profile.held(),szserver.world.ActorPresentation.prepared(roots,visual),profile.stats());
    }
    /** Startup worker migration: derive the missing bank from existing immutable roots, no fresh item IDs. */
    public Map<String,Float> actorStats(Path root,szserver.world.ActorPresentation presentation){
        try{if(presentation.roots().isEmpty())return Map.of();if(definitions==null)warmGameplay(root.resolve("fixtures/item-definitions.json"),root.resolve("fixtures/artifact-settings.json"));
            var worn=new ArrayList<szserver.inventory.ItemStack>();for(var e:presentation.roots().entrySet())if(e.getKey()==1||e.getKey()==3)worn.add(szserver.inventory.ItemStack.read(JsonParser.parseString(e.getValue()).getAsJsonObject()));
            return szserver.world.ActorEquipment.checkedStats(equipmentStats(worn));
        }catch(Exception failure){throw new IllegalStateException("actor_legacy_stats_prepare",failure);}
    }
    public Map<String,Float> equipmentStats(Collection<szserver.inventory.ItemStack> equipment)throws Exception{return equipmentSummary(equipment).total();}
    public EquipmentStats equipmentSummary(Collection<szserver.inventory.ItemStack> equipment)throws Exception{
        if(definitions==null)throw new IllegalStateException("gameplay_not_warmed");Map<String,Float> stats=new TreeMap<>(),artifactTotal=new TreeMap<>();
        for(var item:equipment){
            byte[] wire=szserver.net.InventoryPackets.stack(item);var nativeBanks=adapter.containerStats(Arrays.copyOfRange(wire,1,wire.length));mergeStats(stats,nativeBanks.total());mergeStats(artifactTotal,nativeBanks.artifacts());

        }return new EquipmentStats(Map.copyOf(stats),Map.copyOf(artifactTotal));
    }
    private static void mergeStats(Map<String,Float> into,Map<String,Float> from){from.forEach((key,value)->into.merge(key,value,(a,b)->szserver.inventory.StatValues.add(key,a,b)));}
    public ClientStateAdapter.FactoryMetadataExport exportFactoryMetadata()throws Exception{return adapter.exportFactoryMetadata();}
    public int verifiedCodecs(){return verified.size();}
    public int size(){return registry.size();}
    public boolean hasItemFactory(int id){return registry.has(Integer.toString(id));}
    /** The native common appearance is sufficient only without a factory-specific codec. */
    public boolean hasAppearanceCodec(int id)throws Exception {
        JsonObject row=registry.getAsJsonObject(Integer.toString(id));
        if(row==null||!row.has("definition"))throw new IllegalArgumentException("appearance_factory_missing:"+id);
        return adapter.hasAppearanceCodec(row.get("definition").getAsString());
    }
    public byte[] appearance(szserver.inventory.ItemStack stack)throws Exception {
        JsonObject row=registry.getAsJsonObject(Integer.toString(stack.id()));
        byte[] result;
        if(row.has("state")&&Set.of("1535556086","259689215").contains(row.get("state").getAsString())){
            byte[] raw=szserver.net.InventoryPackets.stack(stack);result=adapter.firearmAppearance(Arrays.copyOfRange(raw,1,raw.length));
        }else if(row.has("state")&&Set.of("1865555906","1176431411","1782792945","810393443","1490492938").contains(row.get("state").getAsString())){
            byte[] raw=szserver.net.InventoryPackets.stack(stack);result=adapter.cosmeticAppearance(row.get("state").getAsString(),Arrays.copyOfRange(raw,1,raw.length));
        }else if(hasAppearanceCodec(stack.id())){
            byte[] raw=szserver.net.InventoryPackets.stack(stack);
            result=adapter.nativeAppearance(Arrays.copyOfRange(raw,1,raw.length));
        }
        else result=java.nio.ByteBuffer.allocate(7).putInt(stack.id()).array();
        int mask=stack.equipmentMask();result[4]=(byte)((mask&(1<<8))!=0?1:0);result[5]=(byte)((mask&(1<<9))!=0?1:0);result[6]=(byte)((mask&(1<<11))!=0?1:0);return result;
    }
    public szserver.inventory.WeaponProfile weaponProfile(szserver.inventory.ItemStack item)throws Exception{if(item==null)return null;byte[] raw=szserver.net.InventoryPackets.stack(item);return adapter.weaponProfile(Arrays.copyOfRange(raw,1,raw.length));}
    public ClientStateAdapter.WeaponMagazineRules weaponMagazineRules(szserver.inventory.ItemStack item)throws Exception{
        byte[] raw=szserver.net.InventoryPackets.stack(item);
        return adapter.weaponMagazineRules(Arrays.copyOfRange(raw,1,raw.length));
    }
    public byte[] magazine(byte[] state,int ammo,int rounds)throws Exception{return adapter.magazine(state,ammo,rounds);}
    public ClientStateAdapter.Magazine inspectMagazine(byte[] state)throws Exception{return adapter.inspectMagazine(state);}
    private String stateKind(szserver.inventory.ItemStack item){return registry.getAsJsonObject(Integer.toString(item.id())).get("state").getAsString();}
    public UUID identity(szserver.inventory.ItemStack item)throws Exception{return item.state().length==0?new UUID(0,0):adapter.identity(stateKind(item),item.state());}
    public boolean isHandOverride(int item)throws Exception{return adapter.isHandOverride(item);}
    public szserver.inventory.ItemStack preserveIdentity(szserver.inventory.ItemStack original,szserver.inventory.ItemStack edited)throws Exception{
        if(original.id()!=edited.id())throw new IllegalArgumentException("editor_item_factory_changed");
        if(original.state().length==0)return edited;
        UUID identity=identity(original);return edited.state(adapter.withIdentity(stateKind(original),edited.state(),identity));
    }
    public ClientStateAdapter.Magazine inspectMagazine(szserver.inventory.ItemStack item)throws Exception{return adapter.inspectMagazine(stateKind(item),item.state());}
    public byte[] magazine(szserver.inventory.ItemStack item,int ammo,int rounds)throws Exception{return adapter.magazine(stateKind(item),item.state(),ammo,rounds);}
    public boolean fullReloadAmmunition(int ammo)throws Exception{return adapter.fullReloadAmmunition(ammo);}
    public szserver.inventory.StreamWeapon streamWeapon(int item,int ammo)throws Exception{return adapter.streamWeapon(item,ammo);}
    public byte[] resizeLoadedMagazine(szserver.inventory.ItemStack item,int rounds)throws Exception{
        return adapter.resizeLoadedMagazine(stateKind(item),item.state(),rounds);
    }
    public record UnloadedWeapon(szserver.inventory.ItemStack weapon,szserver.inventory.ItemStack ammo){}
    public UnloadedWeapon unloadWeapon(szserver.inventory.ItemStack item)throws Exception{
        if(!firearm(item.id())||item.count()!=1)throw new IllegalArgumentException("weapon_unload_target");
        var unloaded=adapter.unloadMagazine(stateKind(item),item.state());
        var ammo=readStack(unloaded.ammunition());
        var rules=weaponMagazineRules(item);
        if(rules==null||!rules.ammunition().contains(ammo.id())||ammo.count()>rules.capacity())
            throw new IllegalArgumentException("weapon_unload_ammunition");
        return new UnloadedWeapon(item.state(unloaded.state()),ammo);
    }
    public record Jamming(boolean jammed,double duration){}
    public Jamming jamming(szserver.inventory.ItemStack item)throws Exception{return new Jamming(adapter.jammed(stateKind(item),item.state()),adapter.unjammingDuration(item.id()));}
    public szserver.inventory.ItemStack jamming(szserver.inventory.ItemStack item,boolean value)throws Exception{return item.state(adapter.jamming(stateKind(item),item.state(),value));}
    public record Launcher(int factory,UUID identity,int ammo,int rounds,int remembered,List<Integer> ammunition,double reload,double cooldown,byte[] emptyState){
        public Launcher{ammunition=List.copyOf(ammunition);emptyState=emptyState.clone();}
        @Override public byte[] emptyState(){return emptyState.clone();}
    }
    public Launcher inspectLauncher(szserver.inventory.ItemStack item)throws Exception{
        var info=adapter.inspectLauncher(stateKind(item),item.state());if(info==null)return null;
        JsonObject p=definitions.getAsJsonObject(Integer.toString(info.factory()));if(p==null||!p.get("type").getAsString().equals("launcher"))throw new IllegalArgumentException("launcher_factory_type");
        List<Integer> ammunition=new ArrayList<>();for(JsonElement id:p.getAsJsonArray("grenades_id"))ammunition.add(id.getAsInt());
        if(info.rounds()<0||info.rounds()>1||info.rounds()>0&&!ammunition.contains(info.ammo()))throw new IllegalArgumentException("launcher_ammunition_state");
        double reload=number(p,"reload",35)/20.,cooldown=number(p,"cooldown",5)/20.;if(reload<=0||reload>120||cooldown<0||cooldown>120)throw new IllegalArgumentException("launcher_timing");
        return new Launcher(info.factory(),info.identity(),info.ammo(),info.rounds(),info.remembered(),ammunition,reload,cooldown,adapter.launcherMagazine(stateKind(item),item.state(),0,false));
    }
    public byte[] launcherMagazine(szserver.inventory.ItemStack item,int ammo,boolean loaded)throws Exception{return adapter.launcherMagazine(stateKind(item),item.state(),ammo,loaded);}
    public szserver.inventory.ItemStack launcherCharge(szserver.inventory.ItemStack item)throws Exception{return readStack(adapter.launcherCharge(stateKind(item),item.state()));}
    public byte[] launcherMagazine(szserver.inventory.ItemStack item,szserver.inventory.ItemStack charge)throws Exception{
        if(charge.count()!=1)throw new IllegalArgumentException("launcher_charge_count");byte[] wire=szserver.net.InventoryPackets.stack(charge);
        return adapter.launcherMagazine(stateKind(item),item.state(),Arrays.copyOfRange(wire,1,wire.length));
    }
    public void registerStateless(int id)throws Exception{adapter.registerStateless(id);}
    public szserver.inventory.ItemStack readStack(byte[] raw)throws Exception{
        return validateStack(adapter.readStack(raw));
    }
    /** Offline migration boundary; ordinary packets still use the strict decoder. */
    public szserver.inventory.ItemStack migrateLegacyStack(byte[] raw)throws Exception{return validateStack(adapter.migrateLegacyStack(raw));}
    /** Explicit offline repair of a duplicated outer UUID; attachments and all other state stay intact. */
    public szserver.inventory.ItemStack legacyRootIdentity(szserver.inventory.ItemStack item,UUID identity)throws Exception{return item.state(adapter.withIdentity(stateKind(item),item.state(),identity));}
    /** Bound and validate one genuine native stack before the following scene attributes. Worker only. */
    public int stackPrefixLength(byte[] window)throws Exception{int length=adapter.stackPrefixLength(window);readStack(Arrays.copyOf(window,length));return length;}
    public boolean acceptsEquipment(int container,szserver.inventory.ItemStack item)throws Exception{
        byte[] wire=szserver.net.InventoryPackets.stack(item);
        return adapter.acceptsEquipment(container,Arrays.copyOfRange(wire,1,wire.length));
    }
    public byte[] stackConfig(byte[] raw)throws Exception{return adapter.stackConfig(raw);}
    public record ModuleEdit(szserver.inventory.ItemStack weapon,szserver.inventory.ItemStack removed) {}
    public record SkinEdit(szserver.inventory.ItemStack item,String previous) {}
    public SkinEdit skin(szserver.inventory.ItemStack item,String name)throws Exception{
        JsonObject row=registry.getAsJsonObject(Integer.toString(item.id()));if(!row.has("state"))throw new IllegalArgumentException("skin_target_state");
        var edit=adapter.skin(row.get("state").getAsString(),item.state(),name);return new SkinEdit(item.state(edit.state()),edit.previous());
    }
    public record CosmeticEdit(szserver.inventory.ItemStack item,szserver.inventory.ItemStack removed,boolean unchanged){}
    public CosmeticEdit nativeSkin(szserver.inventory.ItemStack item,szserver.inventory.ItemStack source)throws Exception{
        String kind=stateKind(item);var edit=adapter.nativeSkin(kind,item.state(),item.id(),source==null?0:source.id());return new CosmeticEdit(item.state(edit.state()),edit.previous()==0?null:createStack(edit.previous(),1,0,new JsonObject()),edit.unchanged());
    }
    public ModuleEdit paint(szserver.inventory.ItemStack item,int slot,szserver.inventory.ItemStack source,int selection)throws Exception{
        JsonObject row=registry.getAsJsonObject(Integer.toString(item.id()));if(!row.has("state"))throw new IllegalArgumentException("paint_target_state");
        szserver.inventory.ItemStack paint=source==null&&selection>0?createStack(selection,1,0,new JsonObject()):source;
        byte[] raw=paint==null?null:szserver.net.InventoryPackets.stack(paint.count(1)),target=szserver.net.InventoryPackets.stack(item);var edit=adapter.nativePaint(row.get("state").getAsString(),Arrays.copyOfRange(target,1,target.length),slot,raw==null?null:Arrays.copyOfRange(raw,1,raw.length),source==null&&selection>0);
        return new ModuleEdit(item.state(edit.state()),edit.previous()==null||edit.builtin()?null:readStack(edit.previous()));
    }
    public String artifactResearchTag()throws Exception{return adapter.artifactResearchTag();}
    public ModuleEdit socket(szserver.inventory.ItemStack parent,int slot,szserver.inventory.ItemStack artifact)throws Exception{
        if(parent.count()!=1||artifact!=null&&artifact.count()!=1)throw new IllegalArgumentException("artifact_socket_count");return nativeSlot(parent,artifact,slot,false);
    }
    public Map<Integer,szserver.net.GrenadeUse.Rules> warmBolts()throws Exception{
        if(!itemResourcesMounted)throw new java.io.IOException("bolt_configs_xeon_not_mounted");
        return adapter.warmBolts();
    }
    public BoltProjectile boltProjectile(szserver.inventory.ItemStack item,double vx,double vz,float yaw,float pitch)throws Exception{
        byte[] stack=szserver.net.InventoryPackets.stack(item);
        return adapter.boltProjectile(Arrays.copyOfRange(stack,1,stack.length),vx,vz,yaw,pitch);
    }
    public ModuleEdit bolt(szserver.inventory.ItemStack parent,szserver.inventory.ItemStack source)throws Exception{if(parent.count()!=1)throw new IllegalArgumentException("bolt_target_count");return nativeSlot(parent,source==null?null:source.count(1),0,true);}
    private ModuleEdit nativeSlot(szserver.inventory.ItemStack parent,szserver.inventory.ItemStack source,int slot,boolean bolt)throws Exception{
        byte[] p=szserver.net.InventoryPackets.stack(parent),a=source==null?null:szserver.net.InventoryPackets.stack(source);var edit=adapter.nativeSlot(stateKind(parent),Arrays.copyOfRange(p,1,p.length),a==null?null:Arrays.copyOfRange(a,1,a.length),slot,bolt);return new ModuleEdit(parent.state(edit.state()),edit.previous()==null?null:readStack(edit.previous()));
    }
    public szserver.inventory.ItemStack initializeBuiltins(szserver.inventory.ItemStack weapon)throws Exception{
        JsonObject row=registry.getAsJsonObject(Integer.toString(weapon.id()));if(row==null||!row.has("state"))return weapon;String kind=row.get("state").getAsString();
        if(!firearm(weapon.id())||!Set.of("1535556086","259689215").contains(kind))return geometry(weapon);
        byte[] state=adapter.initialModules(weapon.id(),kind,weapon.state());return geometry(Arrays.equals(state,weapon.state())?weapon:weapon.state(state));
    }
    public ClientStateAdapter.ItemSlotRequest itemSlotRequest(boolean bolt,byte[] raw)throws Exception{return adapter.itemSlotRequest(bolt,raw);}
    public ClientStateAdapter.InventoryPoint inventoryPoint(byte[] body)throws Exception{return adapter.inventoryPoint(body);}
    public szserver.inventory.ItemStack moduleCharge(szserver.inventory.ItemStack module)throws Exception{byte[] charge=adapter.moduleCharge(stateKind(module),module.state());return charge==null?null:readStack(charge);}
    public record ModuleBatch(szserver.inventory.ItemStack weapon,List<szserver.inventory.ItemStack> removed){}
    public List<ClientStateAdapter.ModuleInfo> modules(szserver.inventory.ItemStack weapon)throws Exception{return adapter.modules(stateKind(weapon),weapon.state());}
    public ModuleEdit module(szserver.inventory.ItemStack weapon,int slot,szserver.inventory.ItemStack source,int selection)throws Exception{
        var batch=moduleBatch(weapon,slot,source,selection);if(batch.removed().size()>1)throw new IllegalArgumentException("module_multiple_removals");return new ModuleEdit(batch.weapon(),batch.removed().isEmpty()?null:batch.removed().get(0));
    }
    public ClientStateAdapter.WeaponModuleRequest weaponModuleRequest(byte[] body)throws Exception{
        return adapter.weaponModuleRequest(body);
    }
    public ModuleBatch weaponModule(szserver.inventory.ItemStack weapon,szserver.inventory.ItemStack source)throws Exception{
        if(weapon.count()!=1||source!=null&&source.count()!=1)throw new IllegalArgumentException("weapon_module_stack_count");
        String kind=stateKind(weapon);
        byte[] gun=szserver.net.InventoryPackets.stack(weapon);
        byte[] module=source==null?null:szserver.net.InventoryPackets.stack(source);
        var edit=adapter.weaponModule(Arrays.copyOfRange(gun,1,gun.length),kind,
                module==null?null:Arrays.copyOfRange(module,1,module.length));
        return new ModuleBatch(geometry(weapon.state(edit.state())),
                edit.previous()==null?List.of():List.of(readStack(edit.previous())));
    }
    public ModuleBatch moduleBatch(szserver.inventory.ItemStack weapon,int slot,szserver.inventory.ItemStack source,int selection)throws Exception{
        JsonObject definition=registry.getAsJsonObject(Integer.toString(weapon.id()));String kind=definition.get("state").getAsString();if(!Set.of("1535556086","259689215").contains(kind))throw new IllegalArgumentException("module_target_not_firearm");
        szserver.inventory.ItemStack attached=source;
        if(source==null&&selection>0){if(!adapter.defaultModule(weapon.id(),selection))throw new IllegalArgumentException("module_not_builtin");attached=createStack(selection,1,0,new JsonObject());}
        if(attached!=null){JsonObject row=registry.getAsJsonObject(Integer.toString(attached.id()));if(row==null||!row.has("state")||!Set.of("1806321611","342965638","743110253").contains(row.get("state").getAsString()))throw new IllegalArgumentException("attachment_not_weapon_module");attached=attached.count(1);if(source==null)attached=attached.state(adapter.selectableModule(row.get("state").getAsString(),attached.state()));}
        byte[] gunWire=szserver.net.InventoryPackets.stack(weapon),wire=attached==null?null:szserver.net.InventoryPackets.stack(attached);
        var result=adapter.nativeModule(Arrays.copyOfRange(gunWire,1,gunWire.length),kind,slot,wire==null?null:Arrays.copyOfRange(wire,1,wire.length));
        List<szserver.inventory.ItemStack> removed=new ArrayList<>();for(byte[] raw:result.removed())removed.add(readStack(raw));return new ModuleBatch(geometry(weapon.state(result.state())),List.copyOf(removed));
    }
    public szserver.inventory.ItemStack createStack(int id,int count,int metadata,JsonObject tags)throws Exception{
        szserver.inventory.ItemStack original;
        String discoveryFailure=codecFailures.get("archive:"+id);
        if(discoveryFailure!=null)throw new IOException("item_factory_unavailable:"+id+":"+discoveryFailure);
        boolean nativeFactory=itemResourcesMounted&&adapter.hasHeadlessArchiveFactory(id);
        if(nativeFactory){
            // Seed stock built-in attachments before accepting explicit firearm changes.
            byte[] edits=tags.isEmpty()||firearm(id)?null:NativeTypedNbt.encode(tags);
            original=validateStack(adapter.createNativeStack(id,count,metadata,edits),true);
            if(firearm(id))original=initializeBuiltins(original);
            if(edits!=null) return copyForGrant(original);
        }else{
            original=inventoryFacts(new szserver.inventory.ItemStack(id,count,metadata,create(id,new JsonObject())));
        }
        if(!tags.isEmpty()){
            byte[] wire=szserver.net.InventoryPackets.stack(original);
            original=validateStack(adapter.applyTags(Arrays.copyOfRange(wire,1,wire.length),NativeTypedNbt.encode(tags)),nativeFactory);
        }
        return nativeFactory?copyForGrant(original):original;
    }
    public record Detector(szserver.inventory.ItemStack stack,float range,boolean active){}
    public record Load(float carried,float limit,float factor){
        public Load effective(boolean disabled){
            return disabled?new Load(carried,999_999f,1f):this;
        }
    }
    public Load weight(szserver.inventory.Inventory inventory,float bonus)throws Exception{
        float total=0;
        for(var entry:inventory.items().entrySet()){
            if(!entry.getKey().inBackpack())continue;
            byte[] wire=szserver.net.InventoryPackets.stack(entry.getValue());
            total+=adapter.itemWeight(Arrays.copyOfRange(wire,1,wire.length));
        }
        return adapter.weight(total,bonus);
    }
    public byte[] profileTag(szserver.inventory.ItemStack stack)throws Exception{
        byte[] wire=szserver.net.InventoryPackets.stack(stack);
        return adapter.profileTag(Arrays.copyOfRange(wire,1,wire.length));
    }
    /** Item tags as plain values, and an edit that adds or replaces tags and keeps the item's UUID. */
    public Map<String,Object> tags(szserver.inventory.ItemStack stack)throws Exception{return stack.tagged()?ItemNbt.tagsOf(ItemNbt.read(profileTag(stack))):Map.of();}
    public szserver.inventory.ItemStack tagged(szserver.inventory.ItemStack stack,JsonObject tags)throws Exception{
        byte[] wire=szserver.net.InventoryPackets.stack(stack);
        return validateStack(adapter.applyTags(Arrays.copyOfRange(wire,1,wire.length),NativeTypedNbt.encode(tags)),true);
    }
    public szserver.inventory.ItemStack artefactBonuses(szserver.inventory.ItemStack stack)throws Exception{
        byte[] wire=szserver.net.InventoryPackets.stack(stack);return validateStack(adapter.artefactBonuses(Arrays.copyOfRange(wire,1,wire.length)),true);
    }
    /** Whole saved item {id, Count, Damage, tag} including items inside it. */
    public Map<String,Object> configTree(szserver.inventory.ItemStack stack)throws Exception{
        byte[] wire=szserver.net.InventoryPackets.stack(stack);
        try(var in=new java.util.zip.GZIPInputStream(new java.io.ByteArrayInputStream(stackConfig(Arrays.copyOfRange(wire,1,wire.length))))){return ItemNbt.read(in.readAllBytes());}
    }
    public szserver.inventory.ItemStack fromConfigTree(Map<String,Object> tree)throws Exception{
        var out=new java.io.ByteArrayOutputStream();try(var gzip=new java.util.zip.GZIPOutputStream(out)){gzip.write(ItemNbt.write(tree));}return readConfig(out.toByteArray());
    }
    public JsonElement lobbyStack(szserver.inventory.ItemStack stack)throws Exception{
        byte[] wire=szserver.net.InventoryPackets.stack(stack);
        return JsonParser.parseString(adapter.lobbyStack(Arrays.copyOfRange(wire,1,wire.length)));
    }
    public Detector detector(szserver.inventory.ItemStack input,Boolean enabled,double seconds)throws Exception{
        byte[] wire=szserver.net.InventoryPackets.stack(input);
        var result=adapter.detector(Arrays.copyOfRange(wire,1,wire.length),enabled,seconds);
        return new Detector(enabled==null?input:validateStack(result.stack(),true),result.range(),result.active());
    }
    public szserver.inventory.ItemStack wearDetector(szserver.inventory.ItemStack input,double cost)throws Exception{
        byte[] wire=szserver.net.InventoryPackets.stack(input);return validateStack(adapter.wearDetector(Arrays.copyOfRange(wire,1,wire.length),cost),true);
    }
    public szserver.inventory.ItemStack readEditedStack(byte[] raw)throws Exception{return validateStack(adapter.readEditedStack(raw),true);}
    public szserver.inventory.ItemStack readConfig(byte[] raw)throws Exception{return validateStack(adapter.readConfig(raw),true);}
    /** Granting a saved configuration creates fresh outer and attached identities. Editing does not. */
    public szserver.inventory.ItemStack copyForGrant(szserver.inventory.ItemStack template)throws Exception{
        if(!template.stateful())return template;
        return template.state(adapter.freshTreeIdentity(stateKind(template),template.state()));
    }
    private szserver.inventory.ItemStack validateStack(ClientStateAdapter.Stack decoded)throws Exception{
        return validateStack(decoded,false);
    }
    private szserver.inventory.ItemStack validateStack(ClientStateAdapter.Stack decoded,boolean factoryRoundTrip)throws Exception{
        JsonElement definition=registry.get(Integer.toString(decoded.id()));if(definition==null)throw new IllegalArgumentException("unknown_item_id");JsonObject row=definition.getAsJsonObject();
        String expected=row.has("state")?row.get("state").getAsString():null;
        if(!Objects.equals(expected,decoded.kind()))throw new IllegalArgumentException("item_state_factory_mismatch");
        if(expected!=null&&!verified.contains(expected)){
            // Contextual states do not always have a serializable empty default.
            // Their first valid complete round trip is verified under the original factory.
            if(!factoryRoundTrip||!itemResourcesMounted||!adapter.hasHeadlessArchiveFactory(decoded.id()))
                throw new IllegalArgumentException("state_codec_not_verified");
            verified.add(expected);
            codecFailures.remove(expected);
        }
        return inventoryFacts(new szserver.inventory.ItemStack(decoded.id(),decoded.count(),decoded.metadata(),decoded.state(),decoded.properties(),decoded.equipmentMask()));
    }
    /** Journal the native creation-time facts, with no changes to the client wire format. */
    private szserver.inventory.ItemStack inventoryFacts(szserver.inventory.ItemStack item)throws Exception{
        var facts=inventoryFacts(item.id());
        if(facts!=null)item=item.inventoryFacts(facts.width(),facts.height(),facts.limit());
        return geometry(item);
    }
    private ClientStateAdapter.FactoryMetadata inventoryFacts(int id)throws Exception{
        if(!itemResourcesMounted||!adapter.hasHeadlessArchiveFactory(id))return null;
        var facts=inventoryFacts.get(id);
        if(facts==null){
            facts=adapter.factoryMetadata(id);
            if(facts.width()<1||facts.width()>256||facts.height()<1||facts.height()>256||facts.limit()<1)
                throw new IllegalStateException("native_inventory_facts:"+id);
            inventoryFacts.put(id,facts);
        }
        return facts;
    }
    public szserver.inventory.ItemStack geometry(szserver.inventory.ItemStack item)throws Exception{
        if(definitions==null||!definitions.has(Integer.toString(item.id())))return item;
        JsonObject definition=definitions.getAsJsonObject(Integer.toString(item.id()));
        if(!definition.get("type").getAsString().equals("weapon"))return item;
        String kind=stateKind(item);if(!Set.of("1535556086","259689215").contains(kind))return item;
        byte[] wire=szserver.net.InventoryPackets.stack(item);int[] size=adapter.weaponGeometry(Arrays.copyOfRange(wire,1,wire.length));return item.geometry(size[0],size[1]);
    }
    public int stackLimit(int id)throws Exception{
        var facts=inventoryFacts(id);
        if(facts!=null)return facts.limit();
        JsonElement row=registry.get(Integer.toString(id));if(row==null)throw new IllegalArgumentException("unknown_item_id");
        return row.getAsJsonObject().has("state")?1:64;
    }
    public byte[] create(int id,JsonObject tags)throws Exception{
        JsonElement definition=registry.get(Integer.toString(id));
        if(definition==null)throw new IllegalArgumentException("unknown_item_id");
        JsonObject row=definition.getAsJsonObject();
        if(!row.has("state")){if(tags.size()!=0)throw new IllegalArgumentException("item_has_no_extended_state");return new byte[0];}
        String kind=row.get("state").getAsString();
        if(!verified.contains(kind))throw new IllegalArgumentException("state_codec_not_verified:"+kind);
        byte[] state=factoryDefaults.get(id);
        if(state==null&&adapter.hasHeadlessArchiveFactory(id)){
            state=adapter.nativeItemDefault(id,kind);
            if(!Arrays.equals(state,adapter.roundTrip(kind,state)))
                throw new IllegalStateException("archive_item_default_state:"+id);
            factoryDefaults.put(id,state);
        }
        if(state==null)state=adapter.registeredDefault(id,kind);
        // Each new item and its nested modules receive fresh identities.
        if(firearm(id)&&Set.of("1535556086","259689215").contains(kind))state=adapter.initialModules(id,kind,state);
        state=adapter.freshTreeIdentity(kind,state);
        if(!tags.isEmpty())return createStack(id,1,0,tags).state();
        if(!Arrays.equals(state,adapter.roundTrip(kind,state)))throw new IllegalStateException("native_codec_roundtrip_failed");
        return state;
    }
    public ClientStateAdapter.CorpseView verifyCorpseSnapshot(byte[] body)throws Exception{return adapter.verifyCorpseSnapshot(body);}
    public void verifyInventorySnapshot(byte[] body)throws Exception{adapter.verifyInventorySnapshot(body);}
    public void verifyInventoryPoint(byte[] body)throws Exception{adapter.verifyInventoryPoint(body);}
    public void verifyPlayerFrame(String kind,byte[] body)throws Exception{adapter.verifyPlayerFrame(kind,body);}
    @Override public void close()throws Exception{adapter.close();}
}
