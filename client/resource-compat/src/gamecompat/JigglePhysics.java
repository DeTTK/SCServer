package gamecompat;

import com.google.gson.*;
import java.util.*;

/** Pose-space secondary motion. Each rendered armor provider owns its own fixed-step simulation. */
final class JigglePhysics {
    record Vec(double x, double y, double z) {
        static final Vec ZERO = new Vec(0, 0, 0);
        Vec plus(Vec b) { return new Vec(x+b.x, y+b.y, z+b.z); }
        Vec minus(Vec b) { return plus(b.times(-1)); }
        Vec times(double f) { return new Vec(x*f, y*f, z*f); }
        Vec divided(Vec b) { return new Vec(x/b.x, y/b.y, z/b.z); }
        Vec scaled(Vec b) { return new Vec(x*b.x, y*b.y, z*b.z); }
        Vec cross(Vec b) { return new Vec(y*b.z-z*b.y, z*b.x-x*b.z, x*b.y-y*b.x); }
        double dot(Vec b) { return x*b.x+y*b.y+z*b.z; }
        double length() { return Math.sqrt(dot(this)); }
        Vec normalized() { double n = length(); return n > 1e-8 ? times(1/n) : ZERO; }
        Vec mix(Vec b, double f) { return plus(b.minus(this).times(f)); }
    }

    record Quat(double x, double y, double z, double w) {
        static final Quat IDENTITY = new Quat(0, 0, 0, 1);
        Quat inverse() { return new Quat(-x,-y,-z,w); }
        Quat times(Quat b) {
            return new Quat(w*b.x+x*b.w+y*b.z-z*b.y, w*b.y-x*b.z+y*b.w+z*b.x,
                w*b.z+x*b.y-y*b.x+z*b.w, w*b.w-x*b.x-y*b.y-z*b.z);
        }
        Vec act(Vec v) {
            Vec a = new Vec(x,y,z), t = a.cross(v).times(2);
            return v.plus(t.times(w)).plus(a.cross(t));
        }
        Quat normalized() {
            double length = Math.sqrt(x*x+y*y+z*z+w*w);
            return length > 1e-8 && Double.isFinite(length) ? new Quat(x/length,y/length,z/length,w/length) : IDENTITY;
        }
        static Quat between(Vec a, Vec b) {
            a = a.normalized(); b = b.normalized();
            double dot = a.dot(b);
            Vec axis = a.cross(b);
            if (dot < -0.99999) {
                axis = a.cross(Math.abs(a.x) < 0.8 ? new Vec(1,0,0) : new Vec(0,1,0)).normalized();
                return new Quat(axis.x,axis.y,axis.z,0);
            }
            return new Quat(axis.x,axis.y,axis.z,1+dot).normalized();
        }
        static Quat euler(Vec a) {
            double x=Math.sin(a.x/2), y=Math.sin(a.y/2), z=Math.sin(a.z/2);
            double cx=Math.cos(a.x/2), cy=Math.cos(a.y/2), cz=Math.cos(a.z/2);
            return new Quat(x,0,0,cx).times(new Quat(0,y,0,cy)).times(new Quat(0,0,z,cz));
        }
        Vec angles() {
            return new Vec(Math.atan2(2*(w*x-y*z),1-2*(x*x+y*y)),
                Math.asin(clamp(2*(w*y+z*x),-1,1)), Math.atan2(2*(w*z-x*y),1-2*(y*y+z*z)));
        }
        Quat approach(Quat target, double maxAngle) {
            double dot=x*target.x+y*target.y+z*target.z+w*target.w;
            double sign=dot<0?-1:1;
            double angle=2*Math.acos(clamp(Math.abs(dot),0,1));
            if(angle<=maxAngle) return target;
            double f=maxAngle/angle;
            return new Quat(x+(target.x*sign-x)*f,y+(target.y*sign-y)*f,
                z+(target.z*sign-z)*f,w+(target.w*sign-w)*f).normalized();
        }
        Quat weighted(double f) {
            double sign = w < 0 ? -1 : 1;
            return new Quat(x*f*sign,y*f*sign,z*f*sign,1+(w*sign-1)*f).normalized();
        }
    }

    record Limits(boolean x, boolean y, boolean z, Vec min, Vec max) {
        static final Limits NONE = new Limits(false,false,false,Vec.ZERO,Vec.ZERO);
        Vec clip(Vec v) {
            return new Vec(x?clamp(v.x,min.x,max.x):v.x, y?clamp(v.y,min.y,max.y):v.y,
                z?clamp(v.z,min.z,max.z):v.z);
        }
    }
    record Bone(String name, Vec ray, Quat rest, double elastic, double drag, double gravity, double blend,
                double inertia, double friction, Limits limits, List<String> colliders) {}
    record Collider(String parent, Quat rest, Vec center, Quat rotation, Vec radii) {}
    record Profile(double step, Vec gravity, List<Bone> bones, Map<String,Collider> colliders) {}

    static Profile read(JsonObject config) {
        if (!"jiggle_physics".equals(config.get("format").getAsString()) || config.get("version").getAsInt() != 3)
            throw new IllegalArgumentException("Expected jiggle physics v3");
        var engine=config.getAsJsonObject("engine");
        var geometry=engine.getAsJsonObject("bones");
        var declared=config.getAsJsonObject("bones");
        var colliders=new LinkedHashMap<String,Collider>();
        double scale=number(engine.getAsJsonObject("armature"),"scale",1,0.0001,10);
        var collision=config.getAsJsonObject("colliders");
        if (declared.size()>128 || collision!=null && collision.size()>64) throw new IllegalArgumentException("Jiggle profile too large");
        if (collision!=null) for (var entry:collision.entrySet()) {
            var c=entry.getValue().getAsJsonObject();
            if (!"ellipsoid".equals(c.get("type").getAsString())) continue;
            var radii=vec(c.getAsJsonArray("radii")).times(scale);
            if (Math.min(radii.x,Math.min(radii.y,radii.z))<1e-5) continue;
            String parent=c.get("parentBone").getAsString();
            if (!geometry.has(parent)) continue;
            colliders.put(entry.getKey(), new Collider(parent,rest(geometry.getAsJsonObject(parent)),
                vec(c.getAsJsonArray("position")).times(scale), Quat.euler(vec(c.getAsJsonArray("rotation"))), radii));
        }
        var bones=new ArrayList<Bone>();
        for (var entry:declared.entrySet()) {
            var body=entry.getValue().getAsJsonObject();
            if (!geometry.has(entry.getKey())) continue;
            var g=geometry.getAsJsonObject(entry.getKey());
            var rest=rest(g);
            var ray=rest.inverse().act(vec(g.getAsJsonArray("tail")).minus(vec(g.getAsJsonArray("head"))));
            if (ray.length()<1e-4 || ray.length()>4) continue;
            var p=body.getAsJsonObject("physics");
            var includes=new ArrayList<String>();
            var names=body.getAsJsonArray("colliders");
            if (names!=null) for (var c:names) if (colliders.containsKey(c.getAsString()) && !includes.contains(c.getAsString()))
                includes.add(c.getAsString());
            bones.add(new Bone(entry.getKey(),ray,rest,number(p,"angleElasticity",0.5,0,1),number(p,"airDrag",0.02,0,1),
                number(p,"gravityFactor",1,-20,20),number(p,"blend",1,0,1),number(p,"inertiaLimit",0,0,100),
                number(p,"friction",0,0,1),limits(body.getAsJsonObject("rotationLimits")),List.copyOf(includes)));
        }
        return new Profile(1/number(engine,"fps",60,20,180),vec(engine.getAsJsonArray("gravity")),
            List.copyOf(bones),Collections.unmodifiableMap(colliders));
    }

    private static Quat rest(JsonObject geometry) {
        var raw=geometry.getAsJsonArray("rotation");
        return new Quat(value(raw,0),value(raw,1),value(raw,2),value(raw,3)).normalized();
    }

    private static Limits limits(JsonObject l) {
        if (l==null) return Limits.NONE;
        var axis=l.getAsJsonArray("enabledAxes");
        return new Limits(axis.get(0).getAsBoolean(),axis.get(1).getAsBoolean(),axis.get(2).getAsBoolean(),
            vec(l.getAsJsonArray("min")),vec(l.getAsJsonArray("max")));
    }

    private static double number(JsonObject o,String key,double fallback,double min,double max) {
        double n=o!=null && o.has(key)?o.get(key).getAsDouble():fallback;
        if (!Double.isFinite(n)) throw new IllegalArgumentException("Invalid " + key);
        return clamp(n,min,max);
    }
    private static Vec vec(JsonArray a) { return new Vec(value(a,0),value(a,1),value(a,2)); }
    private static double value(JsonArray a,int i) {
        double v=a.get(i).getAsDouble();
        if (!Double.isFinite(v) || Math.abs(v)>1e5) throw new IllegalArgumentException("Invalid jiggle vector");
        return v;
    }
    private static double clamp(double value,double min,double max) { return Math.max(min,Math.min(max,value)); }

    record Contact(Vec center, Quat rotation, Vec radii) {
        Vec project(Vec point) {
            Vec delta=point.minus(center);
            double extent=Math.max(radii.x,Math.max(radii.y,radii.z));
            if (delta.dot(delta)>=extent*extent) return point;
            Vec local=rotation.inverse().act(delta).divided(radii);
            double radius=local.length();
            if (radius>=1) return point;
            return center.plus(rotation.act((radius>1e-6?local.times(1/radius):new Vec(1,0,0)).scaled(radii)));
        }
    }

    record Transform(Vec position, Quat rotation) {
        Transform inherit(Transform baseParent, Transform movedParent) {
            Quat correction=movedParent.rotation.times(baseParent.rotation.inverse());
            return new Transform(movedParent.position.plus(correction.act(position.minus(baseParent.position))),
                correction.times(rotation).normalized());
        }
    }

    static final class Particle {
        private Vec tip, previous;
        private Quat offset=Quat.IDENTITY;
        void reset(Vec target) { tip=previous=target; offset=Quat.IDENTITY; }
        void step(Bone bone, Vec head, Quat pose, Vec gravity, double dt, Contact[] contacts, int[] colliders) {
            Vec ray=pose.act(bone.ray);
            Vec target=head.plus(ray);
            double length=bone.ray.length();
            if (tip==null || tip.minus(target).length()>Math.max(0.75,length*6)) reset(target);
            Vec velocity=tip.minus(previous).times(1-Math.max(0.075,bone.drag));
            if (bone.inertia>0 && velocity.length()>bone.inertia*dt)
                velocity=velocity.normalized().times(bone.inertia*dt);
            Vec next=tip.plus(velocity).plus(target.minus(tip).times(bone.elastic*0.24))
                .plus(gravity.times(bone.gravity*dt*dt));
            Vec swing=next.minus(head);
            if(swing.length()>1e-6) next=head.plus(swing.normalized().times(length));
            boolean contact=false;
            for (int collider:colliders) {
                Vec corrected=contacts[collider].project(next);
                if(corrected==next) continue;
                // A preset can start partially inside an ellipsoid. Correct new penetration
                // without kicking a resting chain out of its authored pose.
                double penetration=corrected.minus(next).length();
                double restPenetration=contacts[collider].project(target).minus(target).length();
                if(penetration<=restPenetration) continue;
                next=next.mix(corrected,Math.min(penetration-restPenetration,length*0.3)/penetration);
                contact=true;
            }
            Vec direction=pose.inverse().act(next.minus(head));
            var delta=direction.length()<1e-8 ? Quat.IDENTITY : Quat.between(bone.ray,direction);
            var constrained=Quat.euler(bone.limits.clip(delta.angles()));
            offset=offset.approach(constrained,dt*10);
            Vec solved=head.plus(pose.act(offset.act(bone.ray)));
            previous=contact?tip.mix(solved,bone.friction):tip;
            tip=solved;
        }
        Quat rotation(Bone bone) { return offset.weighted(bone.blend); }
    }

    private JigglePhysics() {}
}
