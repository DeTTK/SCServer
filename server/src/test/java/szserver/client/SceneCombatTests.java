package szserver.client;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import szserver.inventory.Inventory;
import szserver.world.*;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

public final class SceneCombatTests {
    public static void main(String[] args)throws Exception{
        var wall=definition(1,"wall","health_state_destructible","{\"max_health\":400,\"bullet_dmg_factor\":100,\"state_by_health\":{\"100\":\"intact\",\"0\":\"broken\"}}");
        var seed=SceneAttributes.configuredBody(NativeSceneDefaults.envelope(wall),
            SceneNbt.write(new SceneNbt.Root("",Map.of("health",SceneNbt.number(5,0f),"maxHealth",SceneNbt.number(5,0f)))),
            wall.behaviour());
        var damaged=SceneDamage.apply(seed,wall,SceneDamage.Kind.BULLET,100);
        assert damaged.changed() && health(damaged.object().configuration())==350;
        var destroyed=SceneDamage.apply(damaged.object(),wall,SceneDamage.Kind.MELEE,400);
        assert destroyed.changed() && health(destroyed.object().configuration())==0;
        assert "broken".equals(SceneDamage.healthState(destroyed.object(),wall));
        assert !SceneDamage.apply(destroyed.object(),wall,SceneDamage.Kind.EXPLOSION,100).changed();

        var phased=definition(1,"wall","health_state_destructible","{\"max_health\":100,\"default_state\":\"full_wall\",\"state_by_health\":{\"25\":\"stage3\",\"75\":\"stage1\",\"0\":\"final\",\"50\":\"stage2\"}}");
        var current=seed;
        long tick=100;
        for(String expected:List.of("stage1","stage2","stage3","final")){
            current=SceneDamage.apply(current,phased,SceneDamage.Kind.MELEE,25,++tick).object();
            assert expected.equals(SceneAttributes.objectState(current,phased.behaviour(),"full_wall"));
            assert SceneAttributes.objectStateTime(current,phased.behaviour())==tick;
        }

        var stale=SceneAttributes.configured(current,SceneAttributes.interactionState(current,phased.behaviour(),"full_wall",100),phased.behaviour());
        var repaired=SceneDamage.apply(stale,phased,SceneDamage.Kind.BULLET,5,110);
        assert repaired.changed() && "final".equals(SceneAttributes.objectState(repaired.object(),phased.behaviour(),"full_wall"));
        assert !SceneDamage.apply(repaired.object(),phased,SceneDamage.Kind.BULLET,5,111).changed();
        var barricade=definition(2,"barricade","tournament_fortification","{\"max_health\":50}");
        var debris=SceneDamage.apply(NativeSceneDefaults.envelope(barricade),barricade,SceneDamage.Kind.EXPLOSION,60);
        assert debris.changed() && debris.object()==null;
        var mine=definition(5,"mine","claymore","{}");
        for(var kind:List.of(SceneDamage.Kind.BULLET,SceneDamage.Kind.TRIGGER)){
            var removed=SceneDamage.apply(NativeSceneDefaults.envelope(mine),mine,kind,1);
            assert removed.changed() && removed.object()==null;
        }
        assert !SceneDamage.apply(seed,wall,SceneDamage.Kind.TRIGGER,1).changed();
        var ammunition=JsonParser.parseString("{\"go_damage_modifier\":2.5}").getAsJsonObject();
        assert SceneDamage.projectileMultiplier(JsonParser.parseString("{}").getAsJsonObject(),ammunition,Map.of())==2.5d;

        var smoke=definition(3,"smoke","grenade_aoe_object","{}");
        var campfire=definition(4,"campfire","effect_area","{}");
        var registry=new SceneRegistry.Manifest("test",Map.of(3,smoke,4,campfire),Map.of(), "test");
        var captured=new ScenePayload.Channels(List.of(NativeSceneDefaults.envelope(smoke).record()),true,true,
            List.of(NativeSceneDefaults.envelope(campfire).record(),NativeSceneDefaults.envelope(smoke).record()),new byte[0],new byte[0]);
        var clean=ScenePayload.expireCapturedAreas(captured,registry);
        assert clean.expired()==2 && clean.value().objects().isEmpty() && clean.value().containerObjects().size()==1;
        assert !SceneDamage.apply(NativeSceneDefaults.envelope(campfire),campfire,SceneDamage.Kind.BURN,50).changed();

        var rotation=BarricadePlacementPackets.transform(8,3,7,90,new JsonObject());
        assert rotation[2]==1 && rotation[8]==-1 && rotation[12]==8 && rotation[14]==7;
        assert BarricadePlacementPackets.read(new byte[]{1,1,0,0,5}).equals(new Inventory.Address(1,0,5));
        try{
            BarricadePlacementPackets.read(new byte[]{0});
            throw new AssertionError("accepted missing barricade address");
        }catch(java.io.IOException expected){}
        assert BarricadePlacementPackets.supportsPlacement(JsonParser.parseString("{\"place_policy\":\"claymore\",\"behaviour\":\"claymore\"}").getAsJsonObject());
        assert !BarricadePlacementPackets.supportsPlacement(JsonParser.parseString("{\"place_policy\":\"claymore\",\"behaviour\":\"explosive\"}").getAsJsonObject());
        var placer=new JsonObject();placer.addProperty("game_object","configured_scene_asset");
        for(String factory:List.of("tournament_camp_item","tournament_halt_item"))
            assert "configured_scene_asset".equals(BarricadePlacementPackets.placementAsset(factory,placer));
        assert BarricadePlacementPackets.placementAsset("acc",placer)==null;
        assert BarricadePlacementPackets.placementAsset("game_object",placer)==null;
        placer.addProperty("object_id","wall");
        assert "wall".equals(BarricadePlacementPackets.placementAsset("game_object",placer));
        for(String policy:List.of("tournament_camp","tournament_halt")){
            var config=new JsonObject();config.addProperty("place_policy",policy);
            config.addProperty("behaviour",policy);
            assert BarricadePlacementPackets.supportsPlacement(config);
            config.addProperty("behaviour","tournament_supplies");
            assert !BarricadePlacementPackets.supportsPlacement(config);
        }
        checkMapHits();
        System.out.println("Scene HP, break states, barricade placement ray, obstruction and captured effects verified");
    }
    private static void checkMapHits()throws Exception{
        var root=Files.createTempDirectory("scene-combat-boxes");
        var assets=Files.createDirectory(root.resolve("assets"));
        var box=assets.resolve("wall.aabb");
        var frame=ByteBuffer.allocate(38).order(ByteOrder.LITTLE_ENDIAN);
        frame.put(new byte[]{65,65,66,66}).putInt(1).putShort((short)4).put(new byte[]{102,117,108,108});
        for(float value:new float[]{-.5f,0,-.5f,.5f,2,.5f})frame.putFloat(value);
        Files.write(box,frame.array());
        try{
            var wall=definition(1,"wall","health_state_destructible","""
                {"max_health":100,"aabb":"wall.aabb","default_state":"full","state_by_health":{"0":"broken"},
                 "state.full.collision_enable":["full"],"state.broken.collision_enable":[]}
                """);
            var terrain=Terrain.flat(1);
            var world=new World(terrain);
            var id=UUID.randomUUID();
            var object=NativeSceneDefaults.envelope(wall).shifted(id,5,1,5);
            world.scene(0,0,id,new ScenePayload.Entry(true,object));
            try(var loop=new WorldLoop(world);var map=new MapObstructionAccess(loop,terrain,root,1<<20,1<<20,Map.of("sr_model_live",definition(4,"sr_model_live","modeller_mesh","{}"),wall.name(),wall,"fort",definition(3,"fort","fortification","{\"place_policy\":\"fortification\",\"fortification_distance\":4,\"fortified_objects\":[\"wall\"]}"),"deployable",definition(2,"deployable","tournament_fortification","{\"place_policy\":\"tournament_fortification\"}")))){
                loop.start();
                var from=new World.Vec(.5,1.5,5);
                var end=new World.Vec(6,1.5,5);
                var hit=map.sceneHit(from,end).get(5,TimeUnit.SECONDS);
                assert hit!=null && hit.contact().id().equals(id) && hit.contact().distance()==4;
                loop.submit(w->{w.block(new World.Block(2,1,5),1);return null;}).get(5,TimeUnit.SECONDS);
                assert map.sceneHit(from,end).get(5,TimeUnit.SECONDS)==null;
                var broken=SceneDamage.apply(object,wall,SceneDamage.Kind.MELEE,120).object();
                loop.submit(w->{w.block(new World.Block(2,1,5),0);w.scene(0,0,id,new ScenePayload.Entry(true,broken));return null;})
                    .get(5,TimeUnit.SECONDS);
                assert map.sceneHit(from,end).get(5,TimeUnit.SECONDS)==null;
                var placement=map.barricadePlacement(new World.Vec(8.5,3,5.5),new World.Vec(0,-1,0),1.6,0,"deployable")
                    .get(5,TimeUnit.SECONDS);
                assert Math.abs(placement.position().y()-1)<.001;
                var eye=new World.Vec(8.5,2.5,5.5);
                var horizontal=map.barricadePlacement(eye,new World.Vec(1,0,0),1.5,0,"deployable").get();
                assert Math.abs(horizontal.position().x()-10.5)<.0001 && horizontal.position().y()==1;
                // The native preview searches below its endpoint even without place_force_ground.
                var ledge=map.barricadePlacement(new World.Vec(8.5,8,5.5),new World.Vec(1,0,0),1.5,0,"deployable").get();
                assert Math.abs(ledge.position().x()-12.1)<.0001 && ledge.position().y()==1;
                var fort=map.barricadePlacement(new World.Vec(5.5,3,7),new World.Vec(0,-1,0),1.5,0,"fort").get();
                assert fort.position().y()==1;
                assert map.barricadePlacement(new World.Vec(25,3,7),new World.Vec(0,-1,0),1.5,0,"fort").get().position()!=null;
                // A side obstruction close to the cursor does not invalidate a free upper face.
                loop.submit(w->{w.block(new World.Block(10,1,6),1);return null;}).get();
                var sr=definition(4,"sr_model_live","modeller_mesh","{}");
                byte[] header=NativeSceneDefaults.envelope(sr).record();var layout=SceneObject.prefix(header);
                var mesh=ByteBuffer.allocate(28).put((byte)1).putShort((short)5).put((byte)0).putFloat(4)
                    .putShort((short)1);
                for(int v:new int[]{0,0,-8192,2048,24575,8192})mesh.putShort((short)v);
                mesh.putShort((short)0).putShort((short)0);
                var raw=szserver.net.Wire.concat(java.util.Arrays.copyOf(header,layout.behaviourAt()),
                    java.util.Arrays.copyOf(mesh.array(),mesh.position()),new byte[4]);
                var srId=UUID.randomUUID();
                var srWall=new SceneObject(sr.name(),raw).shifted(srId,9.5f,1,5.5f);
                loop.submit(w->{w.scene(0,0,srId,new ScenePayload.Entry(true,srWall));return null;}).get();
                var blocked=map.barricadePlacement(eye,new World.Vec(1,0,0),1.5,0,"deployable").get().position();
                assert blocked.x()>eye.x()&&blocked.x()<9.5&&Math.abs(blocked.y()-1)<.001:blocked;
                raw[layout.transformAt()+49]=2;
                var ghost=new SceneObject(sr.name(),raw).shifted(srId,9.5f,1,5.5f);
                loop.submit(w->{w.scene(0,0,srId,new ScenePayload.Entry(true,ghost));return null;}).get();
                assert map.barricadePlacement(eye,new World.Vec(1,0,0),1.5,0,"deployable").get().position().x()>9.5;
                var beside=map.barricadePlacement(new World.Vec(10.5,3,5.9),new World.Vec(0,-1,0),1.5,0,"deployable").get();
                assert beside.position().y()==1;
                assert map.barricadePlacement(new World.Vec(10.5,1.8,5.9),new World.Vec(0,0,1),1.5,0,"deployable").get().position()!=null;
                assert map.barricadePlacement(new World.Vec(8.5,30,5.5),new World.Vec(1,0,0),1.5,0,"deployable").get().position()!=null;

            }
        }finally{
            Files.deleteIfExists(box);
            Files.deleteIfExists(assets);
            Files.deleteIfExists(root);
        }
    }
    private static SceneRegistry.Definition definition(int id,String asset,String behaviour,String config){
        return new SceneRegistry.Definition(id,asset,behaviour,"",JsonParser.parseString(config).getAsJsonObject());
    }
    private static float health(byte[] body){
        return ((Number)SceneNbt.read(body).values().get("health").value()).floatValue();
    }
}
