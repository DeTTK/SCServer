package szserver.client;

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
        var seed=NativeSceneDefaults.envelope(wall);
        var damaged=SceneDamage.apply(seed,wall,SceneDamage.Kind.BULLET,100,1);
        assert damaged.changed() && health(damaged.object().configuration())==350;
        var destroyed=SceneDamage.apply(damaged.object(),wall,SceneDamage.Kind.MELEE,400,2);
        assert destroyed.changed() && health(destroyed.object().configuration())==0;
        assert "broken".equals(SceneAttributes.objectState(destroyed.object(),wall.behaviour(),""));
        assert !SceneDamage.apply(destroyed.object(),wall,SceneDamage.Kind.EXPLOSION,100,3).changed();

        var barricade=definition(2,"barricade","tournament_fortification","{\"max_health\":50}");
        var debris=SceneDamage.apply(NativeSceneDefaults.envelope(barricade),barricade,SceneDamage.Kind.EXPLOSION,60,1);
        assert debris.changed() && debris.object()==null;
        var ammunition=JsonParser.parseString("{\"go_damage_modifier\":2.5}").getAsJsonObject();
        assert SceneDamage.projectileMultiplier(JsonParser.parseString("{}").getAsJsonObject(),ammunition,Map.of())==2.5d;

        var smoke=definition(3,"smoke","grenade_aoe_object","{}");
        var campfire=definition(4,"campfire","effect_area","{}");
        var registry=new SceneRegistry.Manifest("test",Map.of(3,smoke,4,campfire),Map.of(), "test");
        var captured=new ScenePayload.Channels(List.of(NativeSceneDefaults.envelope(smoke).record()),true,true,
            List.of(NativeSceneDefaults.envelope(campfire).record(),NativeSceneDefaults.envelope(smoke).record()),new byte[0],new byte[0]);
        var clean=ScenePayload.expireCapturedAreas(captured,registry);
        assert clean.expired()==2 && clean.value().objects().isEmpty() && clean.value().containerObjects().size()==1;
        assert !SceneDamage.apply(NativeSceneDefaults.envelope(campfire),campfire,SceneDamage.Kind.BURN,50,1).changed();

        assert BarricadePlacementPackets.read(new byte[]{1,1,0,0,5}).equals(new Inventory.Address(1,0,5));
        try{
            BarricadePlacementPackets.read(new byte[]{0});
            throw new AssertionError("accepted missing barricade address");
        }catch(java.io.IOException expected){}
        checkMapHits();
        System.out.println("Scene HP, break states, barricade placement ray, obstruction and captured effects verified");
    }
    private static void checkMapHits()throws Exception{
        var root=Files.createTempDirectory("scene-combat-boxes");
        var assets=Files.createDirectory(root.resolve("assets"));
        var box=assets.resolve("wall.aabb");
        var frame=ByteBuffer.allocate(34).order(ByteOrder.LITTLE_ENDIAN);
        frame.put(new byte[]{65,65,66,66}).putInt(1).putShort((short)0);
        for(float value:new float[]{-.5f,0,-.5f,.5f,2,.5f})frame.putFloat(value);
        Files.write(box,frame.array());
        try{
            var wall=definition(1,"wall","living","{\"max_health\":100,\"aabb\":\"wall.aabb\"}");
            var terrain=Terrain.flat(1);
            var world=new World(terrain);
            var id=UUID.randomUUID();
            var object=NativeSceneDefaults.envelope(wall).shifted(id,5,1,5);
            world.scene(0,0,id,new ScenePayload.Entry(true,object));
            try(var loop=new WorldLoop(world);var map=new MapObstructionAccess(loop,terrain,root,1<<20,1<<20,Map.of(wall.name(),wall))){
                loop.start();
                var from=new World.Vec(.5,1.5,5);
                var end=new World.Vec(6,1.5,5);
                var hit=map.sceneHit(from,end).get(5,TimeUnit.SECONDS);
                assert hit!=null && hit.contact().id().equals(id) && hit.contact().distance()==4;
                loop.submit(w->{w.block(new World.Block(2,1,5),1);return null;}).get(5,TimeUnit.SECONDS);
                assert map.sceneHit(from,end).get(5,TimeUnit.SECONDS)==null;
                var placement=map.barricadePlacement(new World.Vec(8.5,3,5.5),new World.Vec(0,-1,0),4)
                    .get(5,TimeUnit.SECONDS);
                assert Math.abs(placement.position().y()-1.04)<.001;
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
