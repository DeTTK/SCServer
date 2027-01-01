package szserver.world;

import szserver.util.Workers;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.*;
import java.util.*;

/** Bounded asynchronous map queries; owner work is limited to a shallow read-view capture. */
public final class MapObstructionAccess implements AutoCloseable,ActorMaps,ProjectileMaps {
    public record Authorization(BlockReadView captured){public void checkCurrent(){captured.checkCurrent();}}
    private final WorldLoop world;private final SceneCollisionCatalog catalog;private final CurrentSceneCollision current;
    private final ThreadPoolExecutor worker=Workers.pool("map-obstruction",1,16);private volatile Map<String,Object> metrics=Map.of("queries",0L,"failed",0L);private long queries,failed;
    private volatile boolean closed;private final java.util.Set<CompletableFuture<?>> pending=ConcurrentHashMap.newKeySet();
    private final ThreadPoolExecutor navigation=Workers.pool("actor-navigation",1,8);
    private static final long ROUTE_NANOS=750_000_000L,PURSUIT_NANOS=300_000_000L,QUEUE_NANOS=1_000_000_000L,SEGMENT_NANOS=150_000_000L;
    private static final int ROUTES=8,WANDER_ROUTES=2;private static final double SEGMENT=8;private static final double[] AREA={1,.6,.35};
    private final java.util.concurrent.atomic.AtomicInteger routesOpen=new java.util.concurrent.atomic.AtomicInteger();private final java.util.concurrent.atomic.AtomicLong routeBusy=new java.util.concurrent.atomic.AtomicLong();
    private final java.util.concurrent.atomic.AtomicLong routeRequests=new java.util.concurrent.atomic.AtomicLong(),routeCompleted=new java.util.concurrent.atomic.AtomicLong(),routeExpired=new java.util.concurrent.atomic.AtomicLong(),routeCancelled=new java.util.concurrent.atomic.AtomicLong(),routeBudgeted=new java.util.concurrent.atomic.AtomicLong(),routeFailed=new java.util.concurrent.atomic.AtomicLong();
    /** Pursuit and wandering have different goals and success rates, so they are counted apart. */
    private static final class RouteCount {
        private final java.util.concurrent.atomic.AtomicLong ready=new java.util.concurrent.atomic.AtomicLong(),empty=new java.util.concurrent.atomic.AtomicLong(),failed=new java.util.concurrent.atomic.AtomicLong(),nanos=new java.util.concurrent.atomic.AtomicLong();
        void done(String status,long work){(status.equals("ready")?ready:status.equals("empty")?empty:failed).incrementAndGet();nanos.addAndGet(work);}
        Map<String,Object> metrics(){long total=ready.get()+empty.get()+failed.get();return Map.of("ready",ready.get(),"empty",empty.get(),"failed",failed.get(),"averageMs",total==0?0:nanos.get()/1e6/total);}
    }
    private final RouteCount pursuitRoutes=new RouteCount(),wanderRoutes=new RouteCount();
    private volatile Map<String,Object> lastRoute=Map.of();private volatile boolean routePrepared;private volatile double routePrepareMs;
    private CompletableFuture<Void> preparation;
    private final java.util.concurrent.atomic.AtomicLong actorBytes=new java.util.concurrent.atomic.AtomicLong();private final long actorByteLimit,npcByteLimit;
    private volatile ActorMotion motion; public void actorMotion(ActorMotion value){motion=value;}
    private ActorMotion routeMotion;private ActorPathValidator routeValidator;
    private void prepareRouteValidator(){ActorMotion value=motion;if(routeMotion!=value){closeRouteValidator();long at=System.nanoTime();routeValidator=value.pathValidator();routeMotion=value;routePrepareMs=(System.nanoTime()-at)/1e6;routePrepared=true;}}
    @Override public synchronized CompletableFuture<Void> prepareNavigation(boolean nativeController){
        if(!nativeController)return CompletableFuture.completedFuture(null);
        if(preparation!=null)return preparation.copy();preparation=new CompletableFuture<>();
        try{navigation.execute(()->{try{if(closed)throw new IllegalStateException("map_obstruction_stopped");prepareRouteValidator();preparation.complete(null);}catch(Throwable error){preparation.completeExceptionally(error);}});}
        catch(RejectedExecutionException full){preparation.completeExceptionally(full);}return preparation.copy();
    }
    private final java.util.concurrent.atomic.AtomicLong projectileBytes=new java.util.concurrent.atomic.AtomicLong();
    public record AnomalyQuery(List<AnomalyZone> zones,Authorization authorization){public AnomalyQuery{zones=List.copyOf(zones);}}
    public CompletableFuture<AnomalyQuery> anomalies(List<SceneCollision.Box> areas){
        var input=List.copyOf(areas);if(input.size()>256)throw new IllegalArgumentException("anomaly_query_targets");
        var result=world.submit(World::blockReadView).thenApplyAsync(captured->{try{
            if(closed)throw new IllegalStateException("map_obstruction_stopped");
            var view=current.capture(catalog==null?CollisionTree.empty():catalog.current(captured.nativeBase()),captured);var zones=new LinkedHashMap<UUID,AnomalyZone>();
            for(var area:input){for(var source:view.anomalies(area))zones.computeIfAbsent(source.source().identity(),id->current.anomaly(source));if(zones.size()>8192)throw new IllegalArgumentException("anomaly_query_capacity");}
            captured.checkCurrent();return new AnomalyQuery(new ArrayList<>(zones.values()),new Authorization(captured));
        }catch(Exception error){throw new CompletionException(error);}},worker);
        pending.add(result);result.whenComplete((v,e)->pending.remove(result));return result;
    }
    /** Infection volumes near a player. */
    public CompletableFuture<List<HazardZone>> hazards(SceneCollision.Box area){
        var result=world.submit(World::blockReadView).thenApplyAsync(captured->{try{
            if(closed)throw new IllegalStateException("map_obstruction_stopped");
            var view=current.capture(catalog==null?CollisionTree.empty():catalog.current(captured.nativeBase()),captured);
            var zones=new ArrayList<HazardZone>();for(var source:view.hazards(area))zones.add(current.hazard(source));return List.copyOf(zones);
        }catch(Exception error){throw new CompletionException(error);}},worker);
        pending.add(result);result.whenComplete((v,e)->pending.remove(result));return result;
    }
    private record ActorSource(BlockReadView blocks,ActorScene scene){}
    private CompletableFuture<ActorSource> actorSource(SceneCollision.Box area){
        return localSource(area,true);
    }
    private CompletableFuture<ActorSource> localSource(SceneCollision.Box area,boolean actor){
        CompletableFuture<ActorSource> result=new CompletableFuture<>();pending.add(result);result.whenComplete((value,error)->pending.remove(result));
        if(closed){result.completeExceptionally(new IllegalStateException("map_obstruction_stopped"));return result;}
        world.submit(World::blockReadView).thenApplyAsync(captured->{
            if(closed)throw new CompletionException(new IllegalStateException("map_obstruction_stopped"));queries++;
            try{var view=current.capture(catalog==null?CollisionTree.empty():catalog.current(captured.nativeBase()),captured);ActorScene scene=view.actors(area);try{if(actor&&motion!=null)scene.prepareMotion(motion);}catch(RuntimeException error){scene.close();throw error;}long bytes=scene.retainedBytes();var retained=actor?actorBytes:projectileBytes;if(retained.addAndGet(bytes)>(actor?npcByteLimit:actorByteLimit)){retained.addAndGet(-bytes);scene.close();throw new IllegalArgumentException(actor?"actor_scene_memory_limit":"projectile_scene_memory_limit");}scene.releaseWith(()->retained.addAndGet(-bytes));return new ActorSource(captured,scene);}
            catch(Exception error){failed++;throw new CompletionException(error);}
            finally{metrics=Map.of("queries",queries,"failed",failed,"current",current.metrics());}
        },worker).whenComplete((value,error)->{if(error==null){if(!result.complete(value))value.scene().close();}else result.completeExceptionally(error);});return result;
    }
    @Override public CompletableFuture<ActorScene> actorScene(World.Vec p){
        return actorSource(new SceneCollision.Box(p.x()-8,p.y()-6,p.z()-8,p.x()+8,p.y()+8,p.z()+8)).thenApply(ActorSource::scene);
    }
    @Override public CompletableFuture<ActorScene> projectileScene(World.Vec p){
        return localSource(new SceneCollision.Box(p.x()-14,p.y()-14,p.z()-14,p.x()+14,p.y()+14,p.z()+14),false).thenApply(ActorSource::scene);
    }
    @Override public CompletableFuture<ItemCollisionScene> itemScene(World.Vec p){
        var area=new SceneCollision.Box(p.x()-4,p.y()-6,p.z()-4,p.x()+4,p.y()+6,p.z()+4);
        CompletableFuture<ItemCollisionScene> result=new CompletableFuture<>();
        localSource(area,false).whenComplete((source,captureError)->{
            if(captureError!=null){result.completeExceptionally(captureError);return;}
            try{worker.execute(()->{ActorScene terrainScene=null;
            try{
                List<World.Block> positions=new ArrayList<>();for(int y=Math.max(0,(int)Math.floor(area.y())-BlockShapes.LOWER_HALO);y<Math.min(256,(int)Math.ceil(area.yy()));y++)for(int z=(int)Math.floor(area.z());z<(int)Math.ceil(area.zz());z++)for(int x=(int)Math.floor(area.x());x<(int)Math.ceil(area.xx());x++)positions.add(new World.Block(x,y,z));
                var values=source.blocks().read(positions);List<ActorGeometry> cells=new ArrayList<>();double[] identity={1,0,0,0,1,0,0,0,1};
                double[][][] shapes=new double[positions.size()][][];for(int n=0;n<shapes.length;n++)shapes[n]=BlockShapes.cells(values.voxels()[n],values.tiles()[n]);
                int wide=(int)Math.ceil(area.xx())-(int)Math.floor(area.x()),layer=wide*((int)Math.ceil(area.zz())-(int)Math.floor(area.z()));
                for(int n=0;n<positions.size();n++){if(buried(shapes,n,wide,layer))continue;var at=positions.get(n);for(double[] cell:shapes[n]){if(cells.size()>=ActorScene.MAX_CELLS)throw new IllegalArgumentException("world_item_collision_capacity");cells.add(new ActorGeometry(new SceneCollision.Box(cell[0],cell[1],cell[2],cell[3],cell[4],cell[5]),identity,new World.Vec(at.x(),at.y(),at.z())));}}
                source.blocks().checkCurrent();terrainScene=new ActorScene(area,cells,source.blocks()::checkCurrent);long bytes=terrainScene.retainedBytes();
                if(projectileBytes.addAndGet(bytes)>actorByteLimit){projectileBytes.addAndGet(-bytes);throw new IllegalArgumentException("world_item_geometry_memory_limit");}
                terrainScene.releaseWith(()->projectileBytes.addAndGet(-bytes));var view=new ItemCollisionScene(source.scene(),terrainScene);if(!result.complete(view))view.close();
            }catch(Exception error){source.scene().close();if(terrainScene!=null)terrainScene.close();result.completeExceptionally(error);}
            });}catch(RejectedExecutionException full){source.scene().close();result.completeExceptionally(full);}
        });return result;
    }
    /** Full blocks on all six sides: nothing can touch this one. The outside of the area counts as full. */
    private static boolean buried(double[][][] shapes,int n,int wide,int layer){
        int x=n%wide,row=n%layer/wide,rows=layer/wide;
        return (x==0||full(shapes[n-1]))&&(x==wide-1||full(shapes[n+1]))&&(row==0||full(shapes[n-wide]))&&(row==rows-1||full(shapes[n+wide]))
            &&(n<layer||full(shapes[n-layer]))&&(n+layer>=shapes.length||full(shapes[n+layer]));
    }
    private static boolean full(double[][] shape){
        for(double[] b:shape)if(b[0]<=0&&b[1]<=0&&b[2]<=0&&b[3]>=1&&b[4]>=1&&b[5]>=1)return true;
        return false;
    }
    @Override public CompletableFuture<ActorNavigation.Path> actorPath(World.Vec from,World.Vec to){
        return actorPath(from,to,false,ActorPose.STAND);
    }
    @Override public CompletableFuture<ActorNavigation.Path> actorFollowPath(World.Vec from,World.Vec to){return actorPath(from,to,true,ActorPose.STAND);}
    @Override public CompletableFuture<ActorNavigation.Path> actorPath(World.Vec from,World.Vec to,ActorPose pose){return actorPath(from,to,false,pose);}
    @Override public CompletableFuture<ActorNavigation.Path> actorFollowPath(World.Vec from,World.Vec to,ActorPose pose){return actorPath(from,to,true,pose);}
    @Override public CompletableFuture<ActorNavigation.Path> actorNativePath(World.Vec from,World.Vec to,ActorPose pose,boolean partial,ActorControllerState state){return actorPath(from,to,partial,pose,state);}
    private CompletableFuture<ActorNavigation.Path> actorPath(World.Vec from,World.Vec to,boolean partial,ActorPose pose){
        return actorPath(from,to,partial,pose,null);
    }
    private CompletableFuture<ActorNavigation.Path> actorPath(World.Vec from,World.Vec to,boolean partial,ActorPose pose,ActorControllerState state){
        long requested=System.nanoTime();
        // One worker plans for everybody. Whoever comes late asks again a few ticks later,
        // and actors that only wander leave the places to those in pursuit.
        if(routesOpen.incrementAndGet()>(partial?ROUTES:WANDER_ROUTES)){routesOpen.decrementAndGet();routeBusy.incrementAndGet();return CompletableFuture.failedFuture(new IllegalStateException("actor_route_busy"));}
        routeRequests.incrementAndGet();
        CompletableFuture<ActorNavigation.Path> result=new CompletableFuture<>();pending.add(result);result.whenComplete((value,error)->{pending.remove(result);routesOpen.decrementAndGet();});
        CompletableFuture<ActorSource> captured;try{captured=routeSource(from,to,0);}catch(RuntimeException refused){captured=CompletableFuture.failedFuture(refused);} // the place must be given back
        captured.whenComplete((source,error)->{
            if(error!=null){routeFailed.incrementAndGet();lastRoute=Map.of("status","failed: "+error);result.completeExceptionally(error);return;}
            if(result.isDone()||closed){source.scene().close();return;}
            long queued=System.nanoTime();
            try{navigation.execute(()->{
                long started=System.nanoTime();String status="failed";int points=0;
                try{
                    if(result.isDone()||closed){status="cancelled";routeCancelled.incrementAndGet();return;}
                    if(started-queued>QUEUE_NANOS){status="queue_expired";routeExpired.incrementAndGet();throw new IllegalArgumentException("actor_route_queue_expired");}
                    // Factory setup belongs to startup; keep a lazy fallback for embedded worlds.
                    source.blocks().handoff();
                    if(state!=null)prepareRouteValidator();
                    try(var budget=NavigationBudget.begin(partial?PURSUIT_NANOS:ROUTE_NANOS,()->result.isDone()||closed)){
                        var path=validatedRoute(source,from,to,partial,pose,state);points=path.points().size();
                        status=points==0?"empty":"ready";routeCompleted.incrementAndGet();result.complete(path);
                    }
                }catch(NavigationBudget.Exhausted exhausted){status=exhausted.cancelled()?"cancelled":"time_budget";if(exhausted.cancelled())routeCancelled.incrementAndGet();else routeBudgeted.incrementAndGet();result.completeExceptionally(exhausted);}
                catch(Throwable failure){if(!status.equals("queue_expired"))routeFailed.incrementAndGet();status+=": "+failure+(failure.getStackTrace().length>0?" at "+failure.getStackTrace()[0]:"")+(failure.getCause()==null?"":" cause "+failure.getCause());result.completeExceptionally(failure);}
                finally{source.scene().close();(partial?pursuitRoutes:wanderRoutes).done(status,System.nanoTime()-started);lastRoute=Map.of("status",status,"points",points,"captureMs",(queued-requested)/1e6,"queueMs",(started-queued)/1e6,"workMs",(System.nanoTime()-started)/1e6);}
            });}catch(RejectedExecutionException full){source.scene().close();routeFailed.incrementAndGet();result.completeExceptionally(full);}
        });return result;
    }
    private ActorNavigation.Path validatedRoute(ActorSource source,World.Vec from,World.Vec to,boolean partial,ActorPose pose,ActorControllerState state)throws Exception{
        if(state==null)return ActorNavigation.find(source.blocks(),source.scene(),from,to,partial,pose);
        var start=routeValidator.start(state);ActorPose initial=start.locomotion()==7?ActorPose.PRONE:pose;
        var rejected=knownRejections(from);
        // Pursuit needs a fresh executable next segment, rather than proving a long
        // route to a player who has already moved. The owner still sees the real goal.
        var planner=new ActorNavigation(source.blocks(),source.scene());ActorNavigation.Path nearest=null;long started=System.nanoTime();
        boolean attached=start.locomotion()==2||start.locomotion()==4||start.locomotion()==5||start.locomotion()==12;
        ActorPathValidator.Blocked last=null;
        try{for(int attempt=0;attempt<16;attempt++){
            NavigationBudget.check();if(nearest!=null&&System.nanoTime()-started>SEGMENT_NANOS)break;
            var candidate=planner.route(from,to,partial,initial,rejected,true,start.yaw(),attached,start);
            if(partial)candidate=nextSegment(candidate,planner,to);
            try{return routeValidator.validate(candidate,state,source.scene());}
            catch(ActorPathValidator.Blocked blocked){
                last=blocked;if(Boolean.getBoolean("szserver.debugNativeRoutes"))System.err.println("Native route rejected "+attempt+": "+blocked.getMessage());
                if(partial&&nearer(blocked.walked(),nearest))nearest=blocked.walked();
                if(!rejected.add(blocked.edge()))break;
                if(!blocked.edge().isFirst()){refused.put(blocked.edge(),System.nanoTime()+REFUSED_NANOS);if(refused.size()>4096)refused.remove(refused.keySet().iterator().next());}
            }
        }}catch(NavigationBudget.Exhausted exhausted){if(nearest==null||exhausted.cancelled())throw exhausted;}
        // No complete way was executable: use the checked part that leads closest to the goal.
        if(nearest!=null)return nearest;
        if(last!=null)throw last;throw new IllegalStateException("native_route_attempt_budget");
    }
    /** Steps the game's controller refused a moment ago. The next actor, or the next request, need not try them again. */
    private final Map<ActorNavigation.Edge,Long> refused=new java.util.LinkedHashMap<>(); // navigation worker only
    private static final long REFUSED_NANOS=30_000_000_000L;
    private java.util.Set<ActorNavigation.Edge> knownRejections(World.Vec from){
        long now=System.nanoTime();refused.values().removeIf(until->until-now<0);
        var near=new java.util.HashSet<ActorNavigation.Edge>();for(var e:refused.keySet())if(Math.abs(e.x()-from.x())<70&&Math.abs(e.z()-from.z())<70)near.add(e);return near;
    }
    /** A checked beginning helps only if it ends at least half a block closer than the start and the best one so far. */
    static boolean nearer(ActorNavigation.Path walked,ActorNavigation.Path nearest){
        if(walked==null||walked.points().isEmpty())return false;
        double reached=away(walked.points().get(walked.points().size()-1),walked.goal());
        return reached<away(walked.from(),walked.goal())-.5&&(nearest==null||reached<away(nearest.points().get(nearest.points().size()-1),nearest.goal()));
    }
    private static double away(World.Vec a,World.Vec b){return Math.hypot(Math.hypot(a.x()-b.x(),a.z()-b.z()),a.y()-b.y());}
    /** Captures the surroundings needed for this goal; densely built places get a smaller area. */
    private CompletableFuture<ActorSource> routeSource(World.Vec from,World.Vec to,int attempt){
        double side=Math.max(36,Math.min(66,Math.max(Math.abs(to.x()-from.x()),Math.abs(to.z()-from.z()))+24))*AREA[attempt],high=32*AREA[attempt];
        double low=Math.max(from.y()-48,Math.min(from.y(),to.y())),top=Math.min(from.y()+48,Math.max(from.y(),to.y()));
        var area=new SceneCollision.Box(Math.max(-MapBounds.HORIZONTAL,from.x()-side),Math.max(0,low-high),Math.max(-MapBounds.HORIZONTAL,from.z()-side),Math.min(MapBounds.HORIZONTAL,from.x()+side),Math.min(257,top+high),Math.min(MapBounds.HORIZONTAL,from.z()+side));
        return actorSource(area).handle((source,error)->{
            if(error==null)return CompletableFuture.completedFuture(source);
            var cause=error;while(cause instanceof CompletionException&&cause.getCause()!=null)cause=cause.getCause();
            return attempt+1<AREA.length&&"actor_scene_capacity".equals(cause.getMessage())?routeSource(from,to,attempt+1):CompletableFuture.<ActorSource>failedFuture(cause);
        }).thenCompose(value->value);
    }
    static ActorNavigation.Path nextSegment(ActorNavigation.Path route){
        double distance=0;int count=0;World.Vec previous=route.from();
        for(var point:route.points()){
            distance+=Math.hypot(Math.hypot(point.x()-previous.x(),point.z()-previous.z()),point.y()-previous.y());
            count++;previous=point;
            // Keep every transition atomic. Never substitute a point in the middle of a cable.
            if(distance>=SEGMENT&&route.actions().get(count-1).isEmpty())break;
        }
        return route.first(count);
    }
    /** The segment ends as soon as the rest is open ground: plain running is faster than planning. */
    static ActorNavigation.Path nextSegment(ActorNavigation.Path route,ActorNavigation planner,World.Vec goal)throws InterruptedException{
        var segment=nextSegment(route);double distance=0;World.Vec previous=route.from();int count=segment.points().size();
        for(int n=0;n<count;n++){
            var point=segment.points().get(n);distance+=Math.hypot(point.x()-previous.x(),point.z()-previous.z());previous=point;
            if((distance>=3||n==count-1)&&segment.poses().get(n)==ActorPose.STAND&&segment.actions().get(n).isEmpty()&&planner.straight(point,goal))return segment.first(n+1).open(true);
        }
        return segment;
    }
    private void closeRouteValidator(){if(routeValidator!=null)try{routeValidator.close();}catch(Exception error){throw new IllegalStateException("native_route_validator_close",error);}finally{routeValidator=null;routeMotion=null;}}
    public record Ray(World.Vec origin,World.Vec end){}
    public record HordeSpawns(World.Vec player,java.util.List<World.Vec> positions,Authorization authorization){
        public HordeSpawns{positions=java.util.List.copyOf(positions);}
    }
    /** No terrain IO or ray walking on the game owner. Unknown or visible positions are rejected. */
    public CompletableFuture<HordeSpawns> hordeSpawns(World.Vec player,double eyeHeight,long seed,int count){
        if(count<1||count>3)throw new IllegalArgumentException("horde_spawn_batch");
        return ambientSpawns(player,eyeHeight,18,34,-1,seed,count);
    }
    /** The place itself, then outwards in steps of a quarter block. */
    static List<double[]> standingOffsets(double radius){return standingOffsets(radius,.25);}
    static List<double[]> standingOffsets(double radius,double step){
        var out=new java.util.ArrayList<double[]>();int n=(int)Math.floor(radius/step);
        for(int x=-n;x<=n;x++)for(int z=-n;z<=n;z++)if(Math.hypot(x,z)*step<=radius)out.add(new double[]{x*step,z*step});
        out.sort(java.util.Comparator.comparingDouble(o->Math.hypot(o[0],o[1])));return out;
    }
    /** Standable points around a place, same storey first, then nearest; empty = no floor. */
    public CompletableFuture<HordeSpawns> standing(World.Vec center){return standing(center,2.5,.25);}
    public CompletableFuture<HordeSpawns> standing(World.Vec center,double radius,double step){
        double reach=radius+2.5;
        var future=world.submit(World::blockReadView).thenApplyAsync(captured->{
            if(closed)throw new IllegalStateException("map_obstruction_stopped");
            try(var scope=NavigationBudget.begin(750_000_000L,()->closed)){
                var view=current.capture(catalog==null?CollisionTree.empty():catalog.current(captured.nativeBase()),captured);
                var area=new SceneCollision.Box(center.x()-reach,Math.max(0,center.y()-13),center.z()-reach,center.x()+reach,Math.min(257,center.y()+10),center.z()+reach);
                var found=new java.util.ArrayList<World.Vec>();var other=new java.util.ArrayList<World.Vec>();
                try(var scene=view.actors(area)){
                    for(double[] offset:standingOffsets(radius,step)){
                        NavigationBudget.check();World.Vec point=ActorNavigation.spawnFloor(captured,scene,center.x()+offset[0],center.y(),center.z()+offset[1]);if(point==null)continue;
                        if(Math.abs(point.y()-center.y())<=1.3){found.add(point);if(found.size()>=24)break;}
                        else if(other.size()<8)other.add(point);
                    }
                }
                captured.checkCurrent();found.addAll(other);return new HordeSpawns(center,found,new Authorization(captured));
            }catch(InterruptedException error){Thread.currentThread().interrupt();throw new CompletionException(error);}
            catch(java.io.IOException error){throw new CompletionException(error);}
        },worker);
        pending.add(future);future.whenComplete((v,e)->pending.remove(future));return future;
    }
    /**
     * Standable floor points around a centre. visibility -1: hidden from the centre's eye (ambush), +1: torso in clear sight
     * (same room), 0: any. Runs off the game owner.
     */
    public CompletableFuture<HordeSpawns> ambientSpawns(World.Vec center,double eyeHeight,double minRadius,double maxRadius,int visibility,long seed,int count){
        if(count<1||count>8)throw new IllegalArgumentException("ambient_spawn_batch");
        if(!(minRadius>=0&&maxRadius>minRadius&&maxRadius<=48))throw new IllegalArgumentException("ambient_spawn_radius");
        double reach=maxRadius+3;
        var future=world.submit(World::blockReadView).thenApplyAsync(captured->{
            if(closed)throw new IllegalStateException("map_obstruction_stopped");
            var positions=new java.util.ArrayList<World.Vec>();
            try(var scope=NavigationBudget.begin(750_000_000L,()->closed)){
                var view=current.capture(catalog==null?CollisionTree.empty():catalog.current(captured.nativeBase()),captured);
                var area=new SceneCollision.Box(center.x()-reach,Math.max(0,center.y()-13),center.z()-reach,center.x()+reach,Math.min(257,center.y()+10),center.z()+reach);
                try(var scene=view.actors(area)){
                    var map=new MapObstruction(view);var random=new java.util.SplittableRandom(seed);
                    var eye=new World.Vec(center.x(),center.y()+eyeHeight,center.z());
                    for(int attempt=0;attempt<16*count+32&&positions.size()<count;attempt++){
                        NavigationBudget.check();double angle=random.nextDouble()*Math.PI*2,radius=random.nextDouble(minRadius,maxRadius);
                        double x=Math.floor(center.x()+Math.cos(angle)*radius)+.5,z=Math.floor(center.z()+Math.sin(angle)*radius)+.5;
                        World.Vec point=ActorNavigation.spawnFloor(captured,scene,x,center.y(),z);
                        if(point==null||positions.stream().anyMatch(p->Math.hypot(p.x()-point.x(),p.z()-point.z())<2))continue;
                        if(visibility<0){
                            boolean hidden=true;
                            // Head, torso and shoulders must all be behind physical cover, even behind the camera.
                            for(double[] offset:new double[][]{{0,.2,0},{0,1,0},{0,1.7,0},{.3,1.2,0},{-.3,1.2,0},{0,1.2,.3},{0,1.2,-.3}}){
                                if(clear(map,eye,point,offset,true)){hidden=false;break;}
                            }
                            if(!hidden)continue;
                        }else if(visibility>0&&!clear(map,eye,point,new double[]{0,1.2,0},false))continue;
                        positions.add(point);
                    }
                }
                captured.checkCurrent();return new HordeSpawns(center,positions,new Authorization(captured));
            }catch(InterruptedException error){Thread.currentThread().interrupt();throw new CompletionException(error);}
            catch(java.io.IOException error){throw new CompletionException(error);}
        },worker);
        pending.add(future);future.whenComplete((v,e)->pending.remove(future));return future;
    }
    /** unknownIsClear = true treats unloaded space as visible. */
    private static boolean clear(MapObstruction map,World.Vec eye,World.Vec point,double[] offset,boolean unknownIsClear)throws InterruptedException{
        double dx=point.x()+offset[0]-eye.x(),dy=point.y()+offset[1]-eye.y(),dz=point.z()+offset[2]-eye.z(),distance=Math.sqrt(dx*dx+dy*dy+dz*dz);
        if(distance<1e-6)return true;
        var hit=map.ray(eye,new World.Vec(dx/distance,dy/distance,dz/distance),distance);
        return hit==MapObstruction.Hit.CLEAR||(unknownIsClear&&hit==MapObstruction.Hit.UNKNOWN);
    }
    public record Visibility(Authorization authorization,java.util.List<Boolean> clear){public Visibility{clear=java.util.List.copyOf(clear);}}
    /** One current native scene for a bounded explosion wave; no cube approximation or owner-thread IO. */
    public CompletableFuture<Visibility> visibleRays(java.util.List<Ray> rays){
        var input=java.util.List.copyOf(rays);if(input.size()>4096)throw new IllegalArgumentException("explosion_targets_limit");
        CompletableFuture<Visibility> result=new CompletableFuture<>();pending.add(result);result.whenComplete((value,error)->pending.remove(result));
        if(closed){result.completeExceptionally(new IllegalStateException("map_obstruction_stopped"));return result;}
        world.submit(World::blockReadView).thenApplyAsync(captured->{
            if(closed)throw new CompletionException(new IllegalStateException("map_obstruction_stopped"));queries++;
            try{var map=new MapObstruction(current.capture(catalog==null?CollisionTree.empty():catalog.current(captured.nativeBase()),captured));var clear=new java.util.ArrayList<Boolean>(input.size());
                for(Ray r:input){double x=r.end.x()-r.origin.x(),y=r.end.y()-r.origin.y(),z=r.end.z()-r.origin.z(),d=Math.hypot(Math.hypot(x,y),z);clear.add(d<.0001||map.ray(r.origin,new World.Vec(x/d,y/d,z/d),d)==MapObstruction.Hit.CLEAR);}
                map.checkCurrent();return new Visibility(new Authorization(captured),clear);
            }catch(InterruptedException interrupted){Thread.currentThread().interrupt();failed++;throw new CompletionException(interrupted);}
            catch(Exception error){failed++;throw new CompletionException(error);}
            finally{metrics=Map.of("queries",queries,"failed",failed,"current",current.metrics());}
        },worker).whenComplete((value,error)->{if(error==null)result.complete(value);else result.completeExceptionally(error instanceof CompletionException&&error.getCause()!=null?error.getCause():error);});return result;
    }
    public record SceneHit(CurrentSceneCollision.View.Contact contact,Authorization authorization){}
    public CompletableFuture<SceneHit> sceneHit(World.Vec from,World.Vec end){
        return world.submit(w->new BlastScene(w.blockReadView(),w.sceneCombatChunks(end,2))).thenApplyAsync(batch->{
            try{
                var captured=batch.blocks();
                double x=end.x()-from.x(),y=end.y()-from.y(),z=end.z()-from.z(),distance=Math.hypot(Math.hypot(x,y),z);
                if(closed||distance<.001||distance>1024)return null;
                var direction=new World.Vec(x/distance,y/distance,z/distance);
                var view=current.capture(catalog==null?CollisionTree.empty():catalog.current(captured.nativeBase()),captured);
                var contact=view.contact(from,direction,distance);
                // Mines have a native hitbox but no movement collision. The client reports the impact endpoint.
                for(var chunk:batch.chunks()){
                    var objects=new LinkedHashMap<>(chunk.base());objects.putAll(chunk.edits());
                    for(var entry:objects.values()){
                        if(entry==null)continue;
                        var object=entry.object();
                        if(Math.abs(object.x()-end.x())>2||Math.abs(object.z()-end.z())>2)continue;
                        var shape=current.mineShotShape(object);
                        if(shape==null)continue;
                        var near=shape.hitDistance(from,direction,distance);
                        if(near!=null&&(contact==null||near<contact.distance()))
                            contact=new CurrentSceneCollision.View.Contact((int)Math.floor(object.x()/16),(int)Math.floor(object.z()/16),object.identity(),near);
                    }
                }
                if(contact==null)return null;
                if(contact.distance()>.02&&new MapObstruction(view).ray(from,direction,contact.distance()-.02)!=MapObstruction.Hit.CLEAR)return null;
                return new SceneHit(contact,new Authorization(captured));
            }catch(InterruptedException stopped){Thread.currentThread().interrupt();throw new CompletionException(stopped);}
            catch(IOException error){throw new CompletionException(error);}
        },worker);
    }
    private record BlastScene(BlockReadView blocks,List<World.SceneCombatChunk> chunks){}
    private record BlastTarget(UUID id,World.Vec point,double distance){}
    public CompletableFuture<List<SceneHit>> sceneBlast(World.Vec center,double range){
        double radius=Math.min(64,range);
        return world.submit(w->new BlastScene(w.blockReadView(),w.sceneCombatChunks(center,radius))).thenApplyAsync(batch->{
            try{
                var captured=batch.blocks();
                var view=current.capture(catalog==null?CollisionTree.empty():catalog.current(captured.nativeBase()),captured);
                var map=new MapObstruction(view);
                var targets=new LinkedHashMap<UUID,BlastTarget>();
                for(var chunk:batch.chunks()){
                    var objects=new LinkedHashMap<>(chunk.base());objects.putAll(chunk.edits());
                    for(var entry:objects.values()){
                        if(entry==null)continue;
                        var object=entry.object();
                        if(!current.damageable(object.asset()))continue;
                        var point=new World.Vec(object.x(),object.y()+.35,object.z());
                        double d=Math.hypot(Math.hypot(point.x()-center.x(),point.y()-center.y()),point.z()-center.z());
                        if(d>.001&&d<=radius)targets.putIfAbsent(object.identity(),new BlastTarget(object.identity(),point,d));
                    }
                }
                List<SceneHit> hits=new ArrayList<>();
                for(var target:targets.values().stream().sorted(Comparator.comparingDouble(BlastTarget::distance)).limit(64).toList()){
                    var p=target.point();double d=target.distance();
                    var dir=new World.Vec((p.x()-center.x())/d,(p.y()-center.y())/d,(p.z()-center.z())/d);
                    var hit=view.contact(center,dir,d);
                    if(hit!=null&&hit.id().equals(target.id())&&(hit.distance()<=.02
                        ||map.ray(center,dir,hit.distance()-.02)==MapObstruction.Hit.CLEAR))
                        hits.add(new SceneHit(hit,new Authorization(captured)));
                }
                view.checkCurrent();
                return List.copyOf(hits);
            }catch(InterruptedException stopped){Thread.currentThread().interrupt();throw new CompletionException(stopped);}
            catch(IOException error){throw new CompletionException(error);}
        },worker);
    }
    public record Visible(Authorization authorization,int index){}
    /** One capture and one bounded worker query for all claimed melee targets, nearest first. */
    public CompletableFuture<Visible> nearestVisible(java.util.List<Ray> rays){
        var input=java.util.List.copyOf(rays);if(input.size()>16)throw new IllegalArgumentException("melee_targets_limit");
        CompletableFuture<Visible> result=new CompletableFuture<>();pending.add(result);result.whenComplete((value,error)->pending.remove(result));
        if(closed){result.completeExceptionally(new IllegalStateException("map_obstruction_stopped"));return result;}
        world.submit(World::blockReadView).thenApplyAsync(captured->{
            if(closed)throw new CompletionException(new IllegalStateException("map_obstruction_stopped"));queries++;
            try{var map=new MapObstruction(current.capture(catalog==null?CollisionTree.empty():catalog.current(captured.nativeBase()),captured));int visible=-1;
                for(int i=0;i<input.size();i++){Ray r=input.get(i);double x=r.end.x()-r.origin.x(),y=r.end.y()-r.origin.y(),z=r.end.z()-r.origin.z();double d=Math.hypot(Math.hypot(x,y),z);
                    if(d>=.0001&&map.ray(r.origin,new World.Vec(x/d,y/d,z/d),d)==MapObstruction.Hit.CLEAR){visible=i;break;}}
                map.checkCurrent();return new Visible(new Authorization(captured),visible);
            }catch(InterruptedException interrupted){Thread.currentThread().interrupt();failed++;throw new CompletionException(interrupted);}
            catch(Exception error){failed++;throw new CompletionException(error);}
            finally{metrics=Map.of("queries",queries,"failed",failed,"current",current.metrics());}
        },worker).whenComplete((value,error)->{if(error==null)result.complete(value);else result.completeExceptionally(error instanceof CompletionException&&error.getCause()!=null?error.getCause():error);});return result;
    }
    public MapObstructionAccess(WorldLoop world,Terrain terrain,Path boxes,long baseBytes,long editedBytes){
        this(world,terrain,boxes,baseBytes,editedBytes,terrain instanceof RegionTerrain region?region.collisionDefinitions():Map.of());
    }
    public MapObstructionAccess(WorldLoop world,Terrain terrain,Path boxes,long baseBytes,long editedBytes,Map<String,SceneRegistry.Definition> definitions){
        this.world=java.util.Objects.requireNonNull(world);motion=world.actorMotion();actorByteLimit=Math.max(65536,Math.min(32L*1024*1024,editedBytes));npcByteLimit=actorByteLimit==32L*1024*1024?4*actorByteLimit:actorByteLimit; /* a base full of NPCs needs about 0.8 MB each */ current=new CurrentSceneCollision(definitions,new CollisionBoxes(boxes,motion),editedBytes);
        new CollisionTree.Builder(editedBytes);catalog=terrain instanceof RegionTerrain region?region.collisionCatalog(boxes,baseBytes,motion):null;
    }
    public record Placement(World.Vec position,Authorization authorization){
        public void checkCurrent(){if(authorization!=null)authorization.checkCurrent();}
    }
    public CompletableFuture<Placement> barricadePlacement(World.Vec eye,World.Vec direction,double eyeHeight,double yaw,String asset){
        var definition=current.definition(asset);
        if(definition==null||!szserver.client.BarricadePlacementPackets.supportsPlacement(definition.definition()))return CompletableFuture.failedFuture(new IllegalArgumentException("Неизвестный объект установки"));
        var rules=definition.definition();
        // Packet 976 carries only an inventory address. Reconstruct the position,
        // but accept the native client preview for buildables. Mines retain their own checks.
        boolean confirmed=switch(rules.get("place_policy").getAsString()){
            case "fortification","tournament_fortification","tournament_camp","tournament_halt" -> true;
            default -> false;
        };
        double radius=confirmed?0:DeployablePlacement.number(rules,"fortification_distance",0);
        double reach=DeployablePlacement.number(rules,"place_range",4.5);
        if(radius<0||radius>256||reach<=0||reach>1024)return CompletableFuture.failedFuture(new IllegalArgumentException("invalid_placement_range"));
        return world.submit(w->new BlastScene(w.blockReadView(),w.sceneCombatChunks(eye,(confirmed?16:radius)+reach+1))).thenApplyAsync(batch->{
            try{
                if(closed)throw new IllegalStateException("map_obstruction_stopped");
                var captured=batch.blocks();
                var view=current.capture(catalog==null?CollisionTree.empty():catalog.current(captured.nativeBase()),captured);
                var policy=new DeployablePlacement(view,rules,batch.chunks(),current,confirmed);
                var position=policy.target(eye,direction,eyeHeight,confirmed);
                if(confirmed)return new Placement(position,null);
                policy.fortification(position);
                policy.clearance(position,yaw,current.placementBoxes(definition),motion);
                view.checkCurrent();
                return new Placement(position,new Authorization(captured));
            }catch(InterruptedException stopped){Thread.currentThread().interrupt();throw new CompletionException(stopped);}
            catch(IOException error){throw new CompletionException(error);}
        },worker);
    }
    public CompletableFuture<Authorization> placement(World.Vec operator,World.Vec position){
        CompletableFuture<Authorization> result=new CompletableFuture<>();pending.add(result);result.whenComplete((value,error)->pending.remove(result));
        if(closed){result.completeExceptionally(new IllegalStateException("map_obstruction_stopped"));return result;}
        world.submit(World::blockReadView).thenApplyAsync(captured->{
            if(closed)throw new CompletionException(new IllegalStateException("map_obstruction_stopped"));
            queries++;try{var view=current.capture(catalog==null?CollisionTree.empty():catalog.current(captured.nativeBase()),captured);FpvPlacement.validate(new MapObstruction(view),operator,position);return new Authorization(captured);}
            catch(InterruptedException interrupted){Thread.currentThread().interrupt();failed++;throw new CompletionException(interrupted);}
            catch(Exception error){failed++;throw new CompletionException(error);}
            finally{metrics=Map.of("queries",queries,"failed",failed,"current",current.metrics());}
        },worker).whenComplete((value,error)->{if(error==null)result.complete(value);else result.completeExceptionally(error instanceof CompletionException&&error.getCause()!=null?error.getCause():error);});return result;
    }
    public boolean healthy(){return !closed&&(catalog==null||catalog.healthy());}
    public boolean ready(){return healthy()&&(catalog==null||catalog.ready());}
    public Map<String,Object> metrics(){var view=new java.util.LinkedHashMap<String,Object>(Map.of("healthy",healthy(),"ready",ready(),"queries",metrics,"base",catalog==null?Map.of("ready",true,"shapes",0):catalog.metrics(),"queued",worker.getQueue().size(),"navigationQueued",navigation.getQueue().size(),"actorGeometryBytes",actorBytes.get(),"actorGeometryByteLimit",npcByteLimit,"projectileGeometryBytes",projectileBytes.get(),"projectileGeometryByteLimit",actorByteLimit));view.put("navigation",Map.of("prepared",routePrepared,"prepareMs",routePrepareMs,"requests",routeRequests.get(),"completed",routeCompleted.get(),"expired",routeExpired.get(),"cancelled",routeCancelled.get(),"timeLimited",routeBudgeted.get(),"failed",routeFailed.get(),"workBudgetMs",ROUTE_NANOS/1_000_000,"last",lastRoute));view.put("navigationPursuit",pursuitRoutes.metrics());view.put("navigationWander",wanderRoutes.metrics());view.put("navigationBusy",routeBusy.get());return view;}
    @Override public void close()throws InterruptedException{closed=true;for(var result:pending)result.completeExceptionally(new IllegalStateException("map_obstruction_stopped"));try{Workers.stop(navigation);}finally{try{closeRouteValidator();}finally{try{Workers.stop(worker);}finally{if(catalog!=null)catalog.close();}}}}
}
