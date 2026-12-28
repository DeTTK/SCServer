package szserver.world;

import java.util.*;
import java.util.concurrent.*;

/** Mutants reach a player behind walls, openings and steps, and keep a route while the map around it changes. */
public final class ActorNavigationTests {
    private static void check(boolean ok,String text){if(!ok)throw new AssertionError(text);}
    private static final class Yard implements Terrain {
        final Set<World.Block> walls=new HashSet<>();
        public boolean solid(int x,int y,int z){return y<64||walls.contains(new World.Block(x,y,z));}
        public int voxel(int x,int y,int z){return solid(x,y,z)?1<<4:0;}
        Yard wall(int x,int z,int xx,int zz,int height){for(int bx=x;bx<=xx;bx++)for(int bz=z;bz<=zz;bz++)for(int y=64;y<64+height;y++)walls.add(new World.Block(bx,y,bz));return this;}
        Yard open(int x,int y,int z){walls.remove(new World.Block(x,y,z));return this;}
        ActorNavigation planner(double side){
            var area=new SceneCollision.Box(-side,0,-side,side,257,side);
            return new ActorNavigation(new BlockReadView(this,new BlockOverlays(MapLimits.DEFAULT).capture(),List.of()),new ActorScene(area,List.of(),()->{}));
        }
    }
    private static ActorNavigation.Path pursue(ActorNavigation planner,World.Vec from,World.Vec to,Set<ActorNavigation.Edge> rejected)throws Exception{
        return planner.route(from,to,true,ActorPose.STAND,rejected,true,0,false,null);
    }
    private static World.Vec end(ActorNavigation.Path path){return path.points().get(path.points().size()-1);}
    private static double gap(World.Vec a,World.Vec b){return Math.hypot(a.x()-b.x(),a.z()-b.z());}

    private static void routes()throws Exception{
        var from=new World.Vec(-6.5,64,.5);var to=new World.Vec(6.5,64,.5);
        var planner=new Yard().planner(40);
        check(planner.straight(from,to),"open ground needs no route");
        check(gap(end(pursue(planner,from,to,Set.of())),to)<.31,"open ground");

        var wall=new Yard().wall(0,-9,0,9,6);planner=wall.planner(40);
        check(!planner.straight(from,to),"a wall is not open ground");
        var around=pursue(planner,from,to,Set.of());
        check(gap(end(around),to)<.31&&around.points().stream().anyMatch(p->Math.abs(p.z())>9),"the way leads around the wall");

        wall.open(0,65,3).open(0,66,3);var window=pursue(wall.planner(40),from,to,Set.of());
        check(gap(end(window),to)<.31&&window.points().stream().anyMatch(p->p.x()==.5&&p.y()==65&&p.z()==3.5),"through the window opening, one block above the ground");

        // A rejected opening is not tried again; a rejected first edge counts for the actor, not only for its cell.
        var edges=new HashSet<ActorNavigation.Edge>();var last=window.from();
        for(var p:window.points()){if(p.x()==.5)for(var pose:ActorPose.values()){edges.add(ActorNavigation.Edge.of(last,p,pose));}last=p;}
        var other=pursue(wall.planner(40),from,to,edges);check(gap(end(other),to)<.31&&!other.points().equals(window.points()),"another way after the rejection");
        var aside=new World.Vec(-6.7,64,.4);var first=pursue(new Yard().planner(40),aside,to,Set.of()).points().get(0);
        var next=pursue(new Yard().planner(40),aside,to,Set.of(ActorNavigation.Edge.of(aside,first,ActorPose.STAND).first())).points().get(0);
        check(!next.equals(first),"the rejected first step is avoided");

        var closed=new Yard().wall(3,-3,9,3,5);for(int x=4;x<=8;x++)for(int z=-2;z<=2;z++)for(int y=64;y<69;y++)closed.open(x,y,z);
        long started=System.nanoTime();var near=pursue(closed.planner(40),from,to,Set.of());
        check(!near.points().isEmpty()&&gap(end(near),to)<5,"an unreachable player is approached");
        check(System.nanoTime()-started<3_000_000_000L,"an unreachable player does not hold the worker");

        var small=wall(new Yard()).planner(16);check(pursue(small,from,to,Set.of()).points().stream().allMatch(p->Math.abs(p.x())<=14&&Math.abs(p.z())<=14),"no route through places whose objects are unknown");
    }
    private static Yard wall(Yard yard){return yard.wall(0,-20,0,20,6);}

    private static void segments()throws Exception{
        var from=new World.Vec(-6.5,64,.5);var to=new World.Vec(6.5,64,.5);
        var planner=new Yard().wall(0,-9,0,9,6).planner(40);var route=pursue(planner,from,to,Set.of());
        var segment=MapObstructionAccess.nextSegment(route,planner,to);
        check(!segment.open()&&segment.points().size()<route.points().size(),"behind the wall the next segment follows");
        planner=new Yard().wall(0,-2,0,2,6).planner(40);var at=from;int segments=0;
        do{segment=MapObstructionAccess.nextSegment(pursue(planner,at,to,Set.of()),planner,to);at=end(segment);}while(++segments<4&&!segment.open());
        check(segment.open()&&planner.straight(at,to)&&gap(at,to)>2,"past the wall plain running continues");
        check(!MapObstructionAccess.nearer(null,null)&&!MapObstructionAccess.nearer(route.first(0),null)&&MapObstructionAccess.nearer(route.first(4),null)
            &&!MapObstructionAccess.nearer(route.first(4),route.first(6))&&MapObstructionAccess.nearer(route.first(6),route.first(4)),"the checked beginning that leads closest is kept");
    }

    /** A walking player loads and unloads chunks all the time; only the chunks of the route count. */
    private static void captures()throws Exception{
        Terrain flat=Terrain.flat(64);var reads=new ResidentMapReads<Terrain.EditChunk>(16);
        var key=new ResidentChunks.Key(0,0);reads.publish(Map.of(key,new ResidentMapReads.Chunk<>(1,flat.editChunk(0,0))));
        var capture=reads.capture();var chunk=capture.chunk(0,0);capture.checkCurrent();
        for(int n=1;n<50;n++){reads.publish(Map.of(new ResidentChunks.Key(n,0),new ResidentMapReads.Chunk<>(1,flat.editChunk(n,0))));if(n>3)reads.unload(new ResidentChunks.Key(n-3,0));capture.checkCurrent();}
        check(capture.chunk(0,0)==chunk,"unrelated chunks do not matter");
        var pool=Executors.newSingleThreadExecutor();
        try{
            var stop=new java.util.concurrent.atomic.AtomicBoolean();
            var scan=pool.submit(()->{var own=reads.capture();own.chunk(0,0);int checks=0;while(!stop.get()){own.checkCurrent();checks++;}return checks;});
            long until=System.nanoTime()+300_000_000L;for(int n=100;System.nanoTime()<until;n=n==199?100:n+1)reads.publish(Map.of(new ResidentChunks.Key(n,0),new ResidentMapReads.Chunk<>(1,flat.editChunk(n,0))));
            stop.set(true);check(scan.get()>0,"a route survives chunks being loaded meanwhile");
        }finally{pool.shutdownNow();}
        reads.publish(Map.of(key,new ResidentMapReads.Chunk<>(2,flat.editChunk(0,0))));
        boolean stale=false;try{capture.checkCurrent();}catch(IllegalArgumentException changed){stale=changed.getMessage().equals("resident_map_read_stale");}
        check(stale,"a changed chunk of the route still ends it");
    }

    /** Runs with a plain walker instead of the game's controller: the world decides where it goes. */
    private static final class Walker implements ActorControllerEngine {
        final Yard yard;Walker(Yard yard){this.yard=yard;}
        public Session create(String id,long incarnation,World.Vec spawn){return new Session(){
            World.Vec at=spawn;float yaw;
            boolean free(double x,double y,double z){var body=ActorPose.STAND.body(x,y,z);for(var b:yard.walls)if(BlockShapes.overlaps(1<<4,b.x(),b.y(),b.z(),body))return false;return true;}
            public Frame frame(){return new Frame(at,new World.Vec(0,0,0),yaw,0,0,true,false,0,0,ActorJump.State.initial(),List.of(ActorPose.STAND.body(at.x(),at.y(),at.z())));}
            public Frame step(Input input,float seconds,ActorWorldAccess access){
                yaw=input.yaw();if(input.gait()!=ActorLocomotion.Gait.NONE){
                    double x=at.x()-Math.sin(Math.toRadians(yaw))*.2,z=at.z()+Math.cos(Math.toRadians(yaw))*.2;
                    if(free(x,at.y(),at.z()))at=new World.Vec(x,at.y(),at.z());if(free(at.x(),at.y(),z))at=new World.Vec(at.x(),at.y(),z);
                    if(input.jump()&&!free(x,at.y(),z)&&free(x,at.y()+1,z))at=new World.Vec(x,at.y()+1,z);
                }return frame();
            }
            public ActorControllerState capture(){return new ActorControllerState(1,id,incarnation,0,0,"AAAA");}
        };}
        public Session restore(ActorControllerState saved){throw new UnsupportedOperationException();}
        public Session migrate(ActorRuntime legacy){throw new UnsupportedOperationException();}
        public void endBootstrapAction(){}
        public void finishBootstrap(){}
    }
    private static void pursuit()throws Exception{
        // The pursuer stands in a long nook that opens away from the player.
        chase(new Yard().wall(0,-3,0,3,6).wall(-14,-3,0,-3,6).wall(-14,3,0,3,6),new World.Vec(4.5,64,.5),new World.Vec(-1.5,64,.5));
        // Two surround a player on a low platform: the last step needs a jump, which plain running never makes.
        chase(new Yard().wall(4,-9,14,9,1),new World.Vec(5.9,65,.5),new World.Vec(-1.5,64,.5),new World.Vec(-1.5,64,2.5));
    }
    private static void chase(Yard yard,World.Vec at,World.Vec... starts)throws Exception{
        int[] requests={0};
        var world=new World(yard);world.actorControllers(new Walker(yard));
        world.actorMaps(new ActorMaps(){
            public CompletableFuture<ActorScene> actorScene(World.Vec p){return CompletableFuture.completedFuture(new ActorScene(new SceneCollision.Box(p.x()-8,p.y()-6,p.z()-8,p.x()+8,p.y()+8,p.z()+8),List.of(),()->{}));}
            public CompletableFuture<ActorNavigation.Path> actorPath(World.Vec from,World.Vec to){throw new UnsupportedOperationException();}
            public CompletableFuture<ActorNavigation.Path> actorNativePath(World.Vec from,World.Vec to,ActorPose pose,boolean partial,ActorControllerState state){
                try{
                    requests[0]++;var planner=yard.planner(40);var path=MapObstructionAccess.nextSegment(planner.route(from,to,partial,pose,Set.of(),true,0,false,null),planner,to);
                    return CompletableFuture.completedFuture(new ActorNavigation.Path(path.points(),path.from(),path.goal(),path.source(),path.poses(),path.headings(),path.initialYaw(),true,path.actions(),path.open()));
                }catch(Exception error){return CompletableFuture.failedFuture(error);}
            }
        });
        var player=UUID.randomUUID();var nearest=new HashMap<String,Double>();world.players(Map.of(player,at));
        for(var start:starts){String id=UUID.randomUUID().toString();nearest.put(id,99d);world.spawnTransient(id,"NPC",start);world.pursue(id,new World.Follow(player,1.6));}
        for(int tick=0;tick<600&&Collections.max(nearest.values())>1.7;tick++){
            world.step();for(var v:world.snapshot().entities())if(nearest.containsKey(v.id())&&Math.abs(v.y()-at.y())<.5)nearest.merge(v.id(),gap(new World.Vec(v.x(),v.y(),v.z()),at),Math::min);
        }
        check(Collections.max(nearest.values())<=1.7,"every pursuer reaches the player, nearest "+nearest.values());
        check(requests[0]<=12*starts.length,"without asking for a route all the time: "+requests[0]);
    }
    public static void main(String[] args)throws Exception{
        BlockShapes.prepare();routes();segments();captures();pursuit();
        System.out.println("PASS actor navigation");
    }
}
