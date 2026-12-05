package gamecompat;

import com.google.gson.*;
import java.lang.reflect.*;
import java.lang.ref.WeakReference;
import java.util.*;
import java.util.concurrent.*;
import static gamecompat.JigglePhysics.*;

/** Binds downloaded presets to the actual model selected by the native armor renderer. */
public final class ArmorJiggle {
    private static final String ARMOR = "stalker:models/armor/";
    private static final Map<String,String> bindings = new ConcurrentHashMap<>();
    private static final Map<String,Optional<Profile>> profiles = new ConcurrentHashMap<>();
    private static final Map<Object,Simulation> simulations = Collections.synchronizedMap(new WeakHashMap<>());
    private static final Set<String> warnings = ConcurrentHashMap.newKeySet();
    private static final boolean QA = Boolean.getBoolean("sz.jiggle.qa");

    private ArmorJiggle() {}

    public static void registerArmor(JsonObject config) {
        if (config==null) return;
        registerModel(config);
        if (config.has("type") && "armor_style".equals(config.get("type").getAsString())
                && config.has("applicable_items") && config.get("applicable_items").isJsonObject()) {
            for (var entry:config.getAsJsonObject("applicable_items").entrySet())
                if (entry.getValue().isJsonObject()) registerModel(entry.getValue().getAsJsonObject());
        }
    }

    private static void registerModel(JsonObject config) {
        if (!config.has("model") || !config.has("jiggle_config")) return;
        var model=config.get("model");
        var preset=config.get("jiggle_config");
        if (!string(model) || !string(preset)) return;
        String modelKey=resource(model.getAsString());
        String profile=resource(preset.getAsString());
        if (modelKey.startsWith(ARMOR) && profile.endsWith(".jiggle.json")) {
            bindings.put(modelKey.replaceFirst("\\.mcs[ab]$", ""),profile);
            if (QA) System.err.println("[Armor jiggle] bound " + modelKey + " -> " + profile);
        }
    }

    private static boolean string(JsonElement e) { return e.isJsonPrimitive() && e.getAsJsonPrimitive().isString(); }

    private static String resource(String path) {
        if (path.startsWith("/assets/stalker/models/armor/")) return ARMOR+path.substring("/assets/stalker/models/armor/".length());
        return path.indexOf(':')>=0 ? path : ARMOR+path;
    }

    public static void bind(Object provider,Object renderer) {
        if (bindings.isEmpty()) return;
        try {
            var n=Native.ABI;
            Object armor=n.armor.invoke(renderer);
            if (armor==null) return;
            Object model=n.model.invoke(armor);
            if (model==null) return;
            String name=resource(n.resource.get(model).toString()).replaceFirst("\\.mcs[ab]$", "");
            String preset=bindings.get(name);
            if (preset==null) return;
            var config=profiles.computeIfAbsent(preset,path->readProfile(n,path));
            config.ifPresent(value->simulations.put(provider,new Simulation(value,n.owner(renderer),preset)));
        } catch (ReflectiveOperationException | LinkageError | RuntimeException error) { warn("bind",error); }
    }

    private static Optional<Profile> readProfile(Native n,String path) {
        try {
            var json=(JsonElement)n.read.invoke(null,n.location.newInstance(path.substring(0,path.length()-".json".length())));
            return json==null?Optional.empty():Optional.of(JigglePhysics.read(json.getAsJsonObject()));
        } catch (ReflectiveOperationException | RuntimeException error) { warn(path,error); return Optional.empty(); }
    }

    public static void apply(Object provider,Object animation,Object pose) {
        if (simulations.isEmpty()) return;
        var simulation=simulations.get(provider);
        if (simulation==null) return;
        try { simulation.apply(animation,pose); }
        catch (ReflectiveOperationException | RuntimeException error) {
            simulations.remove(provider);
            warn(simulation.name,error);
        }
    }

    private static void warn(String key,Throwable failure) {
        if (warnings.size()<32 && warnings.add(key))
            System.err.println("[Armor jiggle] " + key + ": " + failure);
    }

    private static final class Native {
        static final Native ABI=load();
        private static Native load() {
            try { return new Native(); }
            catch (ReflectiveOperationException failure) { throw new ExceptionInInitializerError(failure); }
        }
        private final Class<?> locationType=type("779455578"), entity=type("1217489680"), worldVector=type("153304200");
        private final Constructor<?> location=locationType.getConstructor(String.class);
        private final Method armor=getter(type("1619781176"),"throws",type("1304833431")), model=type("1304833431").getMethod("final"),
            read=type("722574430").getMethod("abstract",locationType), skeleton=type("387875964").getMethod("strictfp"),
            write=type("1118769848").getMethod("final",int.class,float.class,float.class,float.class,float.class),
            translate=type("1118769848").getMethod("public",int.class,float.class,float.class,float.class);
        private final Field resource=type("530507599").getField("finally"), actor=type("1619781176").getField("try"),
            bones=type("1612003613").getField("case"), parent=type("470347082").getField("native"),
            index=type("470347082").getField("const"), name=type("470347082").getField("this"),
            translations=type("1118769848").getField("for"), rotations=type("1118769848").getField("double");
        private final Field[] vector=fields(type("1987590071"),"assert","byte","catch"),
            quaternion=fields(type("600627034"),"public","implements","float","catch");
        private final Method worldPosition=getter(entity,"if",worldVector),
            heading=getter(type("820497227"),"catch",float.class);
        private final Field[] coordinate=fields(worldVector,"case","void","import");

        private Native() throws ReflectiveOperationException {}
        private static Class<?> type(String name)throws ClassNotFoundException {
            return Class.forName(name,false,ArmorJiggle.class.getClassLoader());
        }
        private static Method getter(Class<?> owner,String name,Class<?> result)throws NoSuchMethodException {
            for (var method:owner.getMethods())
                if (method.getName().equals(name) && method.getParameterCount()==0 && method.getReturnType()==result) return method;
            throw new NoSuchMethodException(owner.getName()+"."+name);
        }
        private static Field[] fields(Class<?> owner,String... names)throws NoSuchFieldException {
            var list=new Field[names.length];
            for(int i=0;i<names.length;i++)list[i]=owner.getField(names[i]);
            return list;
        }
        Object owner(Object renderer) {
            try { return actor.get(renderer); }
            catch (IllegalAccessException error) { throw new IllegalStateException(error); }
        }
        Vec position(Object actor)throws ReflectiveOperationException {
            if (!entity.isInstance(actor)) return Vec.ZERO;
            Object world=worldPosition.invoke(actor);
            return new Vec(coordinate[0].getDouble(world),coordinate[1].getDouble(world),coordinate[2].getDouble(world));
        }
        Quat rotationFor(Object actor)throws ReflectiveOperationException {
            if (actor==null || !heading.getDeclaringClass().isInstance(actor)) return Quat.IDENTITY;
            double yaw=Math.toRadians(-(Float)heading.invoke(actor))/2;
            if (!Double.isFinite(yaw)) return Quat.IDENTITY;
            return new Quat(0,Math.sin(yaw),0,Math.cos(yaw));
        }
        Vec vector(Object obj)throws IllegalAccessException {
            return new Vec(vector[0].getFloat(obj),vector[1].getFloat(obj),vector[2].getFloat(obj));
        }
        Quat rotation(Object obj)throws IllegalAccessException {
            return new Quat(quaternion[0].getFloat(obj),quaternion[1].getFloat(obj),
                quaternion[2].getFloat(obj),quaternion[3].getFloat(obj)).normalized();
        }
    }

    private record Joint(Bone bone,Particle particle,int[] colliders) {}
    private record Body(Collider collider,int parent) {}

    private static final class Simulation {
        private final Profile profile;
        private final WeakReference<Object> owner;
        private final String name;
        private WeakReference<Object> skeleton=new WeakReference<>(null);
        private Joint[] active;
        private Body[] bodies;
        private int[] parent, order;
        private Transform[] animated, solved;
        private Contact[] contacts;
        private long lastTime;
        private double accumulator;
        private Vec origin, previousWorld;
        private boolean moved, hasJoints;

        Simulation(Profile profile,Object owner,String name) {
            this.profile=profile;this.owner=new WeakReference<>(owner);this.name=name;
        }

        private void rebuild(Native n,Object current)throws ReflectiveOperationException {
            var bones=(Object[])n.bones.get(current);
            if (bones.length>1024) throw new IllegalArgumentException("Unexpected armor skeleton length");
            parent=new int[bones.length];
            active=new Joint[bones.length];
            animated=new Transform[bones.length];
            solved=new Transform[bones.length];
            var indices=new HashMap<String,Integer>();
            for(int i=0;i<bones.length;i++){
                Object up=n.parent.get(bones[i]);
                parent[i]=up==null?-1:n.index.getInt(up);
                indices.put((String)n.name.get(bones[i]),i);
            }
            order=new int[bones.length];
            int length=0;
            var ready=new boolean[bones.length];
            while(length<bones.length) {
                int start=length;
                for(int i=0;i<bones.length;i++) if(!ready[i] && (parent[i]<0 || ready[parent[i]])){
                    order[length++]=i;ready[i]=true;
                }
                if (start==length) throw new IllegalArgumentException("Cyclic armor skeleton");
            }

            var colliderIndices=new HashMap<String,Integer>();
            var colliders=new ArrayList<Body>();
            profile.colliders().forEach((key,collider)->{
                Integer joint=indices.get(collider.parent());
                if (joint!=null) {
                    colliderIndices.put(key,colliders.size());
                    colliders.add(new Body(collider,joint));
                }
            });
            bodies=colliders.toArray(Body[]::new);
            contacts=new Contact[bodies.length];
            int matched=0;
            for(var bone:profile.bones()){
                var index=indices.get(bone.name());
                if(index==null) continue;
                int[] targets=bone.colliders().stream().map(colliderIndices::get).filter(Objects::nonNull).mapToInt(Integer::intValue).toArray();
                active[index]=new Joint(bone,new Particle(),targets);
                matched++;
            }
            hasJoints=matched>0;
            if (QA) System.err.println("[Armor jiggle] attached " + name + " bones=" + matched + " colliders=" + bodies.length);
            skeleton=new WeakReference<>(current);
            lastTime=0;
        }

        synchronized void apply(Object animation,Object pose)throws ReflectiveOperationException {
            Native n=Native.ABI;
            Object sk=n.skeleton.invoke(animation);
            if (sk!=skeleton.get()) rebuild(n,sk);
            if (!hasJoints) return;
            var positions=(Object[])n.translations.get(pose);
            var rotations=(Object[])n.rotations.get(pose);
            if(positions.length!=parent.length || rotations.length!=parent.length) return;
            long time=System.nanoTime();
            Object actor=owner.get();
            Vec world=n.position(actor);
            Quat heading=n.rotationFor(actor);
            if (!Double.isFinite(world.length())) return;
            boolean reset=lastTime==0 || time-lastTime>250_000_000L || world.minus(previousWorld).length()>4;
            if (reset) {
                accumulator=0;
                origin=world;
            } else {
                accumulator+=Math.min(0.08,(time-lastTime)*1e-9);
            }
            lastTime=time;
            previousWorld=world;
            int steps=Math.min(8,(int)(accumulator/profile.step()));
            accumulator-=steps*profile.step();
            Vec root=world.minus(origin);
            // Rebase occasionally. The next pose starts from animation after a teleport or inactive period.
            if (root.length()>64) {
                origin=world;
                root=Vec.ZERO;
                reset=true;
            }
            // Native pose translations already contain model-space bone heads.
            for(int i:order){
                Vec absolute=root.plus(heading.act(n.vector(positions[i])));
                animated[i]=new Transform(absolute,heading.times(n.rotation(rotations[i])));
            }
            for(int i=0;i<bodies.length;i++){
                Body body=bodies[i];
                var parentPose=animated[body.parent];
                var collider=body.collider;
                var orientation=parentPose.rotation().times(collider.rest());
                contacts[i]=new Contact(parentPose.position().plus(orientation.act(collider.center())),
                    orientation.times(collider.rotation()),collider.radii());
            }
            Quat toModel=heading.inverse();
            for(int i:order){
                int up=parent[i];
                Transform base=animated[i];
                Transform inherited=up<0 || solved[up]==animated[up] ? base : base.inherit(animated[up],solved[up]);
                var joint=active[i];
                Transform result=inherited;
                if(joint!=null){
                    var bone=joint.bone;
                    var particle=joint.particle;
                    var basis=inherited.rotation().times(bone.rest());
                    if(reset) particle.reset(inherited.position().plus(basis.act(bone.ray())));
                    for(int j=0;j<steps;j++)
                        particle.step(bone,inherited.position(),basis,profile.gravity(),profile.step(),contacts,joint.colliders);
                    Quat delta=particle.rotation(bone);
                    if(Math.abs(delta.w())<1-1e-10)
                        result=new Transform(inherited.position(),basis.times(delta).times(bone.rest().inverse()).normalized());
                    if(QA && !moved && Math.abs(delta.w())<0.99999){
                        moved=true;
                        System.err.println("[Armor jiggle] moving " + name + " bone=" + bone.name());
                    }
                }
                solved[i]=result;
                if(result==base) continue;
                Vec translation=toModel.act(result.position().minus(root));
                Quat rotation=toModel.times(result.rotation()).normalized();
                if(result.position()!=base.position())
                    n.translate.invoke(pose,i,(float)translation.x(),(float)translation.y(),(float)translation.z());
                n.write.invoke(pose,i,(float)rotation.x(),(float)rotation.y(),(float)rotation.z(),(float)rotation.w());
            }
        }
    }
}
