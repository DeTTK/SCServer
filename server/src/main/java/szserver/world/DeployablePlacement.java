package szserver.world;

import com.google.gson.JsonObject;
import java.util.List;

/** Stock deployable preview ray (1118020966) and fortification collision policy (1792292307). */
final class DeployablePlacement {
    private static final World.Vec DOWN = new World.Vec(0,-1,0);
    private final CurrentSceneCollision.View view;
    private final BlockShapes.Voxels voxels;
    private final java.util.ArrayList<SceneCollision.Shape> modeller=new java.util.ArrayList<>();
    private final JsonObject rules;
    private final List<World.SceneCombatChunk> chunks;
    private final CurrentSceneCollision catalog;

    DeployablePlacement(CurrentSceneCollision.View view, JsonObject rules,List<World.SceneCombatChunk> chunks,CurrentSceneCollision catalog,boolean includeModeller) {
        this.chunks=chunks;
        this.catalog=catalog;
        this.view=view;
        this.rules=rules;
        if(includeModeller)for(var chunk:chunks){
            chunk.base().forEach((id,entry)->{if(!chunk.edits().containsKey(id))addModeller(entry);});
            chunk.edits().values().forEach(this::addModeller);
        }
        var cursor=view.blocks().cursor();
        voxels=new BlockShapes.Voxels(){
            public int voxel(World.Block p)throws InterruptedException{return cursor.nativeVoxel(p);}
            public TilePayload.Tile tile(World.Block p)throws InterruptedException{return cursor.tile(p);}
        };
    }

    private void addModeller(ScenePayload.Entry entry){
        if(entry==null)return;
        for(var occurrence:entry.occurrences()){
            var object=occurrence.object();var def=catalog.definition(object.asset());
            if(def==null||!"modeller_mesh".equals(object.behaviour(def.behaviour())))continue;
            var shape=object.modellerPlacementShape();if(shape!=null)modeller.add(shape);
        }
    }

    static double number(JsonObject rules,String key,double fallback){
        double value=rules.has(key)?rules.get(key).getAsDouble():fallback;
        if(!Double.isFinite(value))throw new IllegalArgumentException("invalid_placement_config:"+key);
        return value;
    }
    private boolean flag(String key){return rules.has(key)&&rules.get(key).getAsBoolean();}
    private static World.Vec offset(World.Vec p,World.Vec d,double t){
        return new World.Vec(p.x()+d.x()*t,p.y()+d.y()*t,p.z()+d.z()*t);
    }
    private record Hit(double distance,boolean top,boolean modeller){
        Hit(double distance,boolean top){this(distance,top,false);}
    }
    private Hit trace(World.Vec p,World.Vec d,double reach)throws InterruptedException{
        var scene=view.contact(p,d,reach,true);
        Hit best=scene==null||hasItem(scene)?null:new Hit(scene.distance(),scene.top());
        for(var shape:modeller){
            double limit=best==null?reach:best.distance();
            if(SceneCollision.ray(p,d,shape.bounds(),limit)==null)continue;
            Double t=shape.hitDistance(p,d,limit);
            if(t!=null)best=new Hit(t,shape.topFace(p,d,t),true);
        }
        var visited=new java.util.HashSet<World.Block>();
        for(var voxel:SceneCollision.voxels(p,d,reach)){
            for(int below=0;below<=BlockShapes.LOWER_HALO;below++){
                var cell=new World.Block(voxel.x(),voxel.y()-below,voxel.z());
                if(cell.y()<0||cell.y()>255||!visited.add(cell))continue;
                for(var b:boxes(cell)){
                    Double t=SceneCollision.ray(p,d,b,best==null?reach:best.distance());
                    if(t!=null)best=new Hit(t,d.y()<0&&Math.abs(p.y()+d.y()*t-b.yy())<1e-7);
                }
            }
        }
        return best;
    }
    // Stock 708530773.do returns the terrain hit when the first scene hit has a placer item.
    private boolean hasItem(CurrentSceneCollision.View.Contact hit){
        for(var chunk:chunks)if(chunk.x()==hit.x()&&chunk.z()==hit.z()){
            var entry=chunk.edits().containsKey(hit.id())?chunk.edits().get(hit.id()):chunk.base().get(hit.id());
            if(entry==null)return false;
            var def=catalog.definition(entry.object().asset());
            return def!=null&&def.definition().has("item_id");
        }
        return false;
    }

    private List<SceneCollision.Box> boxes(World.Block p)throws InterruptedException{
        int packed=voxels.voxel(p);
        var cells=BlockShapes.cells(packed,BlockShapes.tileShape(packed)?voxels.tile(p):null,p,voxels);
        var result=new java.util.ArrayList<SceneCollision.Box>(cells.length);
        for(var b:cells)result.add(new SceneCollision.Box(p.x()+b[0],p.y()+b[1],p.z()+b[2],p.x()+b[3],p.y()+b[4],p.z()+b[5]));
        return result;
    }

    World.Vec target(World.Vec eye,World.Vec look,double eyeHeight,boolean clientConfirmed)throws InterruptedException{
        double reach=number(rules,"place_range",4.5);
        if(reach<=0||reach>1024)throw new IllegalArgumentException("invalid_placement_range");
        double y=Math.min(look.y(),flag("place_by_look")?-eyeHeight/(reach*.9):-.75);
        double length=Math.sqrt(look.x()*look.x()+y*y+look.z()*look.z());
        var d=new World.Vec(look.x()/length,y/length,look.z()/length);
        World.Vec start=eye,axis=d;
        Hit hit=trace(start,axis,reach);
        if(hit==null){
            start=offset(eye,d,reach);axis=DOWN;hit=trace(start,axis,10);
        }
        if(hit==null && clientConfirmed)return new World.Vec(start.x(),Math.max(0,Math.min(256,eye.y()-eyeHeight)),start.z());
        if(hit==null)throw new IllegalArgumentException("Наведитесь на площадку для установки");
        var point=offset(start,axis,hit.distance());
        if(clientConfirmed&&hit.modeller()&&!hit.top()&&axis!=DOWN){
            // Keep the anchor on the near side and settle it on the floor if present.
            double inset=Math.max(.01,number(rules,"additional_place_radius",.25));
            point=offset(start,axis,Math.max(0,hit.distance()-inset));
            var floor=trace(point,DOWN,10);
            return floor==null?point:offset(point,DOWN,floor.distance());
        }
        if(flag("place_force_ground")){
            start=offset(point,d,-number(rules,"additional_place_radius",.25));
            hit=trace(start,DOWN,10);
            if(hit==null && clientConfirmed)return point;
            if(hit==null)throw new IllegalArgumentException("Под объектом нет поверхности");
            point=offset(start,DOWN,hit.distance());
        }
        if(!clientConfirmed&&!hit.top())throw new IllegalArgumentException("Устанавливать можно только на верхнюю поверхность");
        return new World.Vec((float)point.x(),(float)point.y(),(float)point.z());
    }

    void clearance(World.Vec point,double yaw,List<SceneCollision.Box> shape,ActorMotion motion)throws InterruptedException{
        var matrix=szserver.client.BarricadePlacementPackets.transform((float)point.x(),(float)point.y(),(float)point.z(),yaw,rules);
        double[] rotation={matrix[0],0,matrix[8],0,1,0,matrix[2],0,matrix[10]};
        for(var box:shape){
            var cell=new ActorGeometry(box,rotation,point);
            var area=cell.bounds();
            var scene=view.actors(area);
            for(var obstacle:scene.descriptors(area,new ActorScene.Budget(100000))){
                if(motion.placementOverlap(cell.descriptor,obstacle))throw new IllegalArgumentException("Место занято другим объектом");
            }
            // Native policy starts one block above the lower face so terrain supporting the object remains valid.
            for(int x=(int)Math.floor(area.x());x<=(int)Math.floor(area.xx());x++)
                for(int y=Math.max(0,(int)Math.floor(area.y())+1);y<=Math.min(255,(int)Math.floor(area.yy()));y++)
                    for(int z=(int)Math.floor(area.z());z<=(int)Math.floor(area.zz());z++)
                        for(var block:boxes(new World.Block(x,y,z)))
                            if(area.xx()>block.x()&&area.x()<block.xx()&&area.yy()>block.y()&&area.y()<block.yy()&&area.zz()>block.z()&&area.z()<block.zz())throw new IllegalArgumentException("Место занято блоком");
        }
    }

    void fortification(World.Vec point){
        if(!"fortification".equals(rules.get("place_policy").getAsString()))return;
        double radius=number(rules,"fortification_distance",0);
        var allowed=rules.getAsJsonArray("fortified_objects");
        if(allowed!=null)for(var chunk:chunks){
            var entries=new java.util.HashMap<>(chunk.base());entries.putAll(chunk.edits());
            for(var entry:entries.values())if(entry!=null)for(var occurrence:entry.occurrences()){
                var object=occurrence.object();
                double dx=object.x()-point.x(),dy=object.y()-point.y(),dz=object.z()-point.z();
                if(dx*dx+dy*dy+dz*dz>radius*radius||!allowed.contains(new com.google.gson.JsonPrimitive(object.asset())))continue;
                var definition=catalog.definition(object.asset());
                if(definition!=null&&"airdrop".equals(object.behaviour(definition.behaviour()))
                        &&!szserver.client.SceneAttributes.landedAirdrop(object))continue;
                return;
            }
        }
        throw new IllegalArgumentException("Рядом нет подходящего объекта для укрепления");
    }
}
