package szserver.net;

import com.google.gson.JsonParser;
import szserver.world.*;
import java.util.*;
import java.util.concurrent.CompletableFuture;

/** Hostile people: noticing, bursts, reload, search and way home, friends, camps and their markers. */
public final class FighterTests {
    private static void check(boolean ok,String what){if(!ok)throw new AssertionError(what);}
    private static final long SECOND=1_000_000_000L;
    private static World.View at(String id,double x,double z,float yaw){
        return new World.View(id,"bot",x,64,z,0,0,0,true,"idle",0,null,1,100,0,0,null,0,false,false,1,0,0,0,0,0,List.of(),yaw,null,false,null,null,Map.of(),List.of());
    }
    /** Yaw 0 looks to +z. */
    private static final class Field implements Fighters.Host{
        final Fighters fighters;final Map<String,World.View> men=new LinkedHashMap<>();final Map<String,Integer> group=new HashMap<>();final Map<String,World.Vec> goals=new HashMap<>();final List<Fighters.Cry> cries=new ArrayList<>();final Set<String> aiming=new HashSet<>();
        double x,z;boolean wall,friend,present=true,down,deaf;double room=1;long now=SECOND;final UUID player=UUID.randomUUID();final List<Fighters.Shot> shots=new ArrayList<>();final List<Double> times=new ArrayList<>();boolean calm;
        final Fighters.Gun gun;
        Field(Fighters.Gun gun,int count)throws Exception{this.gun=gun;try(var in=Fighters.class.getResourceAsStream("fighters.json")){fighters=new Fighters(JsonParser.parseString(new String(in.readAllBytes(),"UTF-8")).getAsJsonObject(),new Random(7));}
            for(int i=0;i<count;i++){men.put("m"+i,at("m"+i,i*3,0,0));group.put("m"+i,1);}}
        List<Fighters.Man> list(){return men.values().stream().map(v->new Fighters.Man(v,new World.Vec(Integer.parseInt(v.id().substring(1))*3,64,0),group.get(v.id()),"bandits",gun,calm)).toList();}
        Fighters.Target target(){return new Fighters.Target(player,new World.Vec(x,64,z),1.65,false,false,down,1);}
        /** Everybody walks 5 blocks a second. */
        void run(double seconds){
            for(int i=0;i<seconds*20;i++){now+=SECOND/20;
                for(var e:new ArrayList<>(goals.entrySet())){var v=men.get(e.getKey());if(v==null)continue;double dx=e.getValue().x()-v.x(),dz=e.getValue().z()-v.z(),d=Math.hypot(dx,dz),step=Math.min(d,.25);if(d>.01)men.put(v.id(),at(v.id(),v.x()+dx/d*step,v.z()+dz/d*step,v.yaw()));}
                for(var s:fighters.advance(list(),present?List.of(target()):List.of(),this,now)){shots.add(s);times.add(now/1e9);}}
        }
        String mode(String id){return fighters.fighting(id)?"fight":fighters.busy(id)?"home":"idle";}
        public boolean enemy(String faction,UUID id){return !friend;}
        public void run(String id,World.Vec to){goals.put(id,to);}
        public void walk(String id,World.Vec to){goals.put(id,to);}
        public void look(String id,World.Vec to){var v=men.get(id);if(v==null||to==null||deaf)return;double turn=Math.IEEEremainder(Math.toDegrees(Math.atan2(v.x()-to.x(),to.z()-v.z()))-v.yaw(),360);men.put(id,at(id,v.x(),v.z(),(float)(v.yaw()+Math.max(-15,Math.min(15,turn)))));}
        public void aim(String id,boolean on){if(on)aiming.add(id);else aiming.remove(id);}
        public CompletableFuture<List<Boolean>> sight(List<MapObstructionAccess.Ray> rays){return CompletableFuture.completedFuture(rays.stream().map(r->!wall).toList());}
        public void cry(Fighters.Man man,Fighters.Cry cry){cries.add(cry);}
        public double room(UUID id){return room;}
    }
    private static final Fighters.Gun RIFLE=new Fighters.Gun(1,600,30,2.5,120,1,false),SHOTGUN=new Fighters.Gun(2,120,6,3,40,8,false),SNIPER=new Fighters.Gun(3,40,5,3,300,1,true);

    public static void main(String[] args)throws Exception{
        var f=new Field(RIFLE,3);f.z=-30;f.run(4);check(f.shots.isEmpty()&&f.mode("m0").equals("idle"),"nobody looks backwards");
        f.z=30;double seen=f.now/1e9;f.run(.6);check(f.mode("m0").equals("fight")&&f.mode("m2").equals("fight")&&f.aiming.size()==3,"one sees him, the whole camp knows");check(f.shots.isEmpty(),"a second before the first shot");
        f.run(12);check(f.times.get(0)-seen>=1&&f.times.get(0)-seen<2.5,"first shot after "+(f.times.get(0)-seen));check(f.cries.get(0)==Fighters.Cry.SPOTTED&&f.cries.stream().filter(c->c==Fighters.Cry.SPOTTED).count()==1,"one shout "+f.cries);
        int bursts=0;double last=-9;for(int i=0;i<f.shots.size();i++)if(f.shots.get(i).man().id().equals("m0")){double t=f.times.get(i);if(t-last>.9)bursts++;last=t;}
        long own=f.shots.stream().filter(s->s.man().id().equals("m0")).count();check(bursts>=3&&own>=bursts*3L-3&&own<=bursts*6L,"bursts of 3 to 6: "+own+" in "+bursts);
        long hits=f.shots.stream().filter(Fighters.Shot::hit).count();check(hits>0&&hits<f.shots.size(),"some hit, some miss "+hits+"/"+f.shots.size());
        for(var s:f.shots){double[] a=s.from(),b=s.to();double t=((f.x-a[0])*(b[0]-a[0])+(f.z-a[2])*(b[2]-a[2]))/(Math.pow(b[0]-a[0],2)+Math.pow(b[2]-a[2],2)),off=Math.hypot(a[0]+(b[0]-a[0])*t-f.x,a[2]+(b[2]-a[2])*t-f.z);check(s.hit()?off<.01:off>.35,"the line goes where the bullet goes "+off);}
        f.run(30);check(f.fighters.reload("m0")!=null&&f.fighters.reload("m0").count()>=1,"30 rounds, then a reload");

        f.wall=true;int before=f.shots.size();f.run(2.5);check(f.shots.size()==before||f.times.get(before)<f.now/1e9-1.8,"no fire through walls");double x=f.men.get("m0").z();f.x=60;f.run(6);
        check(f.men.get("m0").z()>x+15&&f.men.get("m0").x()<20,"they go to the last seen place, not to the player");check(f.cries.contains(Fighters.Cry.SEARCH),"search shout");
        f.run(60);check(f.mode("m0").equals("idle")&&Math.abs(f.men.get("m0").z())<2.1&&f.aiming.isEmpty(),"back home after a while "+f.men.get("m0").z());

        f=new Field(RIFLE,2);f.z=20;f.friend=true;f.run(5);check(f.shots.isEmpty()&&f.mode("m0").equals("idle"),"friends are left alone");f.friend=false;f.calm=true;f.run(5);check(f.shots.isEmpty(),"calm ones too");
        f=new Field(RIFLE,2);f.z=-60;f.fighters.hurt("m0",f.target(),f.list(),f,f.now);f.run(.2);check(f.mode("m0").equals("fight")&&f.mode("m1").equals("fight"),"a shot from behind wakes both");
        f=new Field(RIFLE,2);f.z=-60;f.fighters.call(1,f.target(),f.list(),f,f.now);f.run(.2);check(f.mode("m0").equals("fight")&&f.mode("m1").equals("fight")&&f.player.equals(f.fighters.target("m0")),"armed zombies join the ones that bite");
        var dead=f.fighters.gear("zombies");check(dead.voice().equals("zombie")&&dead.machineGuns().length>0&&Arrays.equals(dead.guns(Fighters.MACHINE_GUN,0),dead.machineGuns())&&Arrays.equals(dead.guns("rifle",0),dead.weapons()),"guns of the zombies");check(f.fighters.gear(StormEvents.FROST).armor().length==1,"Frost Fighters");
        f=new Field(RIFLE,2);f.fighters.guards=true;f.z=-25;f.run(4);check(f.mode("m0").equals("fight")&&!f.shots.isEmpty(),"guards look behind them too");f.z=-2;f.wall=true;int close=f.shots.size();f.run(6);check(f.shots.size()>close,"and lose nobody who stands beside them");
        f=new Field(RIFLE,1);f.z=-20;f.deaf=true;f.fighters.hurt("m0",f.target(),f.list(),f,f.now);f.run(4);check(f.shots.isEmpty(),"nobody fires over his shoulder");f.deaf=false;f.run(2);check(!f.shots.isEmpty(),"he turns first");
        f=new Field(RIFLE,1);f.goals.put("m0",new World.Vec(40,64,0));f.z=20;f.run(3);double stopped=f.men.get("m0").x();f.run(2);check(!f.shots.isEmpty()&&f.men.get("m0").x()==stopped,"a stroll ends with the fight");
        f=new Field(RIFLE,1);f.z=20;f.room=0;f.run(20);check(!f.shots.isEmpty()&&f.shots.stream().noneMatch(Fighters.Shot::hit),"the limit of damage per second turns hits into misses");
        f=new Field(RIFLE,1);f.z=20;f.run(3);f.down=true;f.run(1);int lying=f.shots.size();f.run(6);check(f.shots.size()==lying,"nobody fires at a wounded man 20 blocks away");
        f=new Field(RIFLE,1);f.z=20;f.run(3);f.present=false;f.run(3);check(!f.mode("m0").equals("fight"),"no target, no fight");
        f=new Field(SHOTGUN,1);f.z=40;f.run(9);check(f.men.get("m0").z()>18&&!f.shots.isEmpty(),"a shotgun comes close first");
        f=new Field(RIFLE,1);f.z=80;f.run(4);check(f.shots.isEmpty(),"80 blocks are too far for a rifle");f=new Field(SNIPER,1);f.z=80;f.run(6);check(!f.shots.isEmpty()&&Math.abs(f.men.get("m0").z())<.1,"not for a sniper, he stays");
        f=new Field(RIFLE,1);f.z=40;f.run(1);for(int i=0;i<40;i++){f.z+=5;f.run(1);}check(f.men.get("m0").z()<115,"nobody chases a player across the map "+f.men.get("m0").z());
        var r=f.fighters.rules;check(Fighters.chance(r,RIFLE,10,9,false,false,false)>Fighters.chance(r,RIFLE,50,9,false,false,false)&&Fighters.chance(r,RIFLE,10,0,false,false,false)<Fighters.chance(r,RIFLE,10,9,false,false,false)
            &&Fighters.chance(r,RIFLE,10,9,true,false,false)<Fighters.chance(r,RIFLE,10,9,false,false,false),"far, first and running shots are worse");
        for(String side:WorldCamps.FACTIONS){var g=f.fighters.gear(side);check(g!=null&&!g.title().isBlank()&&g.armor().length>0&&BaseSounds.FIGHT_PACKS.contains(g.voice()),"gear and voice of "+side);}

        var duty=f.fighters.gear("duty");f.fighters.resistance=item->item-25000;f.fighters.rank=item->item==duty.weapons()[0]?5:1;
        int weight=0;for(int step=1;step<=WorldLoot.STEPS;step++){int sum=java.util.Arrays.stream(f.fighters.suits(duty,"",1,step)).sum()/f.fighters.suits(duty,"",1,step).length;check(sum>=weight&&f.fighters.suits(duty,"",1,step).length>=3,"heavier suits to the north "+step);weight=sum;}
        check(java.util.Arrays.stream(f.fighters.guns(duty,"",1,5)).anyMatch(g->g==duty.weapons()[0])&&f.fighters.suits(duty,"officer",0,1)==duty.officerArmor(),"best guns in the north, officers keep their suit");
        for(String side:List.of("stalkers","bandits","duty","monolith")){var g=f.fighters.gear(side);f.fighters.rank=item->item==g.snipers()[0]?2:4;check(f.fighters.guns(g,"sniper",0,1).length==1&&f.fighters.guns(g,"sniper",0,1)[0]==g.snipers()[0]&&f.fighters.guns(g,"sniper",0,7)[0]==g.snipers()[1],"snipers too "+side);}
        check(Fighters.skill(1)<Fighters.skill(5)&&Fighters.skill(5)<Fighters.skill(WorldLoot.STEPS)&&LivingWorld.toughness("boar",5)*100>=425&&LivingWorld.toughness("boar",5)*100<=700,"a northern boar as in the live game");
        for(String side:WorldCamps.FACTIONS)check(szserver.client.NpcFaces.valid(szserver.client.NpcFaces.fighter("m0",side))&&szserver.client.NpcFaces.fighter("m0",side).equals(szserver.client.NpcFaces.fighter("m0",side)),"head of "+side);
        check(szserver.client.NpcFaces.resident("Монгол","1:1").equals("unique_mongol"),"story characters have their own head");

        var camps=new WorldCamps(JsonParser.parseString("""
            {"densEnabled":true,"patrolsEnabled":false,"fighterCampsPerMap":2,"dens":[
             {"id":"a","name":"Стоянка","kind":"fighter","faction":"duty","type":"sniper","at":[1,2,3],"count":[2,3],"map":"north-zone"},{"id":"b","name":"Логово","kind":"mutant","species":"dog","at":[1,2,3],"count":[3,3],"map":"north-zone"}],"patrols":[],"roads":{}}""").getAsJsonObject());var den=camps.dens.get(0);check(den.kind()==WorldCamps.Kind.FIGHTER&&den.species().equals("duty")&&den.post().equals("sniper")&&WorldCamps.type(den).equals("fighter:duty:sniper"),"camp line "+den);
        check(camps.quota(9,true)==2&&camps.quota(1,true)==1&&camps.quota(9,false)==camps.quota(9),"own number of camps per area");
        try{new WorldCamps(JsonParser.parseString("{\"dens\":[{\"id\":\"a\",\"name\":\"x\",\"kind\":\"fighter\",\"faction\":\"nobody\",\"at\":[1,2,3],\"count\":[1,1]}],\"patrols\":[],\"roads\":{}}").getAsJsonObject());throw new AssertionError("unknown faction");}catch(IllegalArgumentException expected){}

        // road patrols
        var walks=new WorldCamps(JsonParser.parseString("""
            {"dens":[],"patrols":[{"id":"p","name":"Патруль","kind":"fighter","faction":"typhoon","posts":["","machine gun"],"roads":["r"],"count":[2,3],"interval":[30,50],"walk":[150,200],"perPlayer":2,"perParty":3},
             {"id":"z","name":"z","kind":"zombie","roads":["r"],"count":[1,1],"intervalSeconds":100}],
             "roads":{"r":{"nodes":[[0,1,0],[10,1,0],[20,1,0],[20,1,10],[90,1,0]],"edges":[[0,1],[1,2],[2,3]]}}}""").getAsJsonObject());var road=walks.roads.get("r");var p=walks.patrols.get(0);
        check(p.faction().equals("typhoon")&&p.posts().contains(Fighters.MACHINE_GUN)&&p.interval()[1]==50&&p.walk()[0]==150&&p.perPlayer()==2&&p.perParty()==3&&walks.patrols.get(1).interval()[0]==80&&walks.patrols.get(1).perParty()==1,"patrol line "+p);
        check(WorldCamps.nearest(road,new World.Vec(11,1,4),50)==1&&WorldCamps.nearest(road,new World.Vec(500,1,0),50)==-1&&WorldCamps.nearest(road,new World.Vec(90,1,0),50)==-1,"a player beside the road");
        check(WorldCamps.way(WorldCamps.towards(road,0),3).equals(List.of(2,1,0))&&WorldCamps.way(WorldCamps.towards(road,0),0).isEmpty()&&WorldCamps.towards(road,0)[4]==-1,"the shortest way along the road");
        try{new WorldCamps(JsonParser.parseString("{\"dens\":[],\"patrols\":[{\"id\":\"p\",\"name\":\"p\",\"kind\":\"fighter\",\"faction\":\"nobody\",\"roads\":[],\"count\":[1,1]}],\"roads\":{}}").getAsJsonObject());throw new AssertionError("unknown faction of a patrol");}catch(IllegalArgumentException expected){}
        var typhoon=f.fighters.gear("typhoon");check(typhoon.guns(Fighters.MACHINE_GUN,1)==typhoon.machineGuns()&&typhoon.machineGuns().length>0&&f.fighters.gear("monolith").machineGuns().length>0,"machine gunners of the patrols");
        var sides=new AreaRelations(List.of(new AreaRelations.Alliance("stalkers","stalkers",java.util.Set.of("duty","freedom")),new AreaRelations.Alliance("duty","stalkers",java.util.Set.of("stalkers","freedom")),new AreaRelations.Alliance("freedom","stalkers",java.util.Set.of("stalkers","duty"))));
        check(sides.friendly("duty","freedom",false)&&!sides.friendly("duty","freedom",true)&&sides.friendly("duty","duty",true)&&!sides.friendly("stalkers","stalkers",true),"in the north only the own faction is friendly");
        System.out.println("hostile people PASS");
    }
}
