package szserver.world;

import java.util.*;

/** Worker A*: actor clearance, fractional native floors, headroom and swept edges. */
public final class ActorNavigation {
    /** Discrete planner edge rejected by execution, including same-cell posture transitions. */
    public record Edge(int x,int y,int z,int xx,int yy,int zz,ActorPose pose,int heading,int nextHeading,UUID object){
        public Edge(int x,int y,int z,int xx,int yy,int zz,ActorPose pose,int heading,int nextHeading){this(x,y,z,xx,yy,zz,pose,heading,nextHeading,null);}
        /** The first step from the exact place of one actor says nothing about others in the same cell. */
        public Edge first(){return heading<0?new Edge(x,y,z,xx,yy,zz,pose,FIRST,nextHeading,object):this;}
        boolean isFirst(){return heading==FIRST;}
        private static final int FIRST=-2;
        public Edge zipline(UUID identity){return new Edge(x,y,z,xx,yy,zz,pose,heading,nextHeading,identity);}
        public static Edge of(World.Vec from,World.Vec to,ActorPose pose){return of(from,to,pose,-1,-1);}
        public static Edge of(World.Vec from,World.Vec to,ActorPose pose,int heading,int nextHeading){return new Edge((int)Math.floor(from.x()),(int)Math.round(from.y()*1000),(int)Math.floor(from.z()),(int)Math.floor(to.x()),(int)Math.round(to.y()*1000),(int)Math.floor(to.z()),pose,heading,nextHeading);}
    }
    public record Path(List<World.Vec> points,World.Vec from,World.Vec goal,BlockReadView source,List<ActorPose> poses,List<Float> headings,float initialYaw,boolean controllerVerified,List<Optional<ActorZipline.Route>> actions,boolean open){
        public Path{points=List.copyOf(points);poses=List.copyOf(poses);headings=List.copyOf(headings);actions=List.copyOf(actions);if(actions.size()!=points.size())throw new IllegalArgumentException("actor_path_action_count");if(points.size()!=poses.size()||headings.size()!=points.size()||!Float.isFinite(initialYaw)||headings.stream().anyMatch(h->!Float.isFinite(h)))throw new IllegalArgumentException("actor_path_pose_count");}
        public Path(List<World.Vec> points,World.Vec from,World.Vec goal,BlockReadView source,List<ActorPose> poses,List<Float> headings,float initialYaw,boolean verified,List<Optional<ActorZipline.Route>> actions){this(points,from,goal,source,poses,headings,initialYaw,verified,actions,false);}
        public Path(List<World.Vec> points,World.Vec from,World.Vec goal,BlockReadView source,List<ActorPose> poses,List<Float> headings,float initialYaw,boolean verified){this(points,from,goal,source,poses,headings,initialYaw,verified,Collections.nCopies(points.size(),Optional.empty()));}
        public Path(List<World.Vec> points,World.Vec from,World.Vec goal,BlockReadView source,List<ActorPose> poses,boolean verified){this(points,from,goal,source,poses,defaultHeadings(from,points),0,verified);}
        public Path(List<World.Vec> points,World.Vec from,World.Vec goal,BlockReadView source,List<ActorPose> poses){this(points,from,goal,source,poses,false);}
        public Path(List<World.Vec> points,World.Vec from,World.Vec goal,BlockReadView source){this(points,from,goal,source,Collections.nCopies(points.size(),ActorPose.STAND));}
        public void checkCurrent(){source.checkCurrent();}
        /** The first waypoints only. */
        Path first(int count){return count==points.size()?this:new Path(points.subList(0,count),from,goal,source,poses.subList(0,count),headings.subList(0,count),initialYaw,controllerVerified,actions.subList(0,count),false);}
        /** From the last waypoint the actor can simply run straight at its goal. */
        Path open(boolean value){return value==open?this:new Path(points,from,goal,source,poses,headings,initialYaw,controllerVerified,actions,value);}
    }
    private static List<Float> defaultHeadings(World.Vec from,List<World.Vec> points){var headings=new ArrayList<Float>();float yaw=0;for(var p:points){if(Math.hypot(p.x()-from.x(),p.z()-from.z())>1e-8)yaw=(float)Math.toDegrees(Math.atan2(from.x()-p.x(),p.z()-from.z()));headings.add(yaw);from=p;}return List.copyOf(headings);}
    public static int facing(float yaw){return Math.floorMod((int)Math.floor(yaw/45d+.5),8);}
    private record Key(int x,int y,int z,ActorPose pose,int heading){}
    private record Node(Key key,World.Vec point,int heading,int cost,int score,ActorZipline.Route action,boolean special){Node(Key key,World.Vec point,int heading,int cost,int score){this(key,point,heading,cost,score,null,false);}}
    private static final int[][] DIRECTIONS={{1,0},{-1,0},{0,1},{0,-1},{1,1},{1,-1},{-1,1},{-1,-1}};
    private ActorPose pose=ActorPose.STAND;
    // A jump lifts the feet 1.3 blocks and the pull up another 1.4. Down, a ledge may be deeper.
    private static final double CLIMB=2.75;
    private double rise=1.001,drop=1.001;private boolean nativeRouting;private Key first;private List<Edge> failedRises=List.of();
    private final Map<ActorZipline.Route,List<World.Vec>> cableLandingCache=new HashMap<>();
    // One captured search only: exact coordinates/posture/envelope, including
    // negative floor results. No quantization or cache across map publications.
    private record Clearance(World.Vec point,ActorPose pose){}
    private record Floor(double x,double y,double z,ActorPose pose,double rise,double drop){}
    private final Map<Clearance,Boolean> clearanceCache=new HashMap<>();
    private final Map<Floor,World.Vec> floorCache=new HashMap<>();
    private final BlockReadView source;private final BlockReadView.Cursor cursor;private final ActorScene scene;
    // The clock (NavigationBudget, 750 ms) limits a route. This count only stops a search that runs without one.
    private final ActorScene.Budget budget=new ActorScene.Budget(200_000_000);
    long partialNanos=150_000_000L;int visited; // of the last search
    private static final int NODES=6144,GEOMETRIC_NODES=512;
    // Climbing, crouching and crawling are examined after the walking ways up to three cells longer.
    private static final int SPECIAL_DELAY=30;
    /** One captured search area; several routes with different rejected edges share its caches. */
    ActorNavigation(BlockReadView source,ActorScene scene){this.source=source;this.scene=scene;cursor=source.cursor();}
    /** Each captured block is read and shaped once. */
    private static final class Column {final BlockReadView.ResidentChunk chunk;final double[][][][] sections=new double[16][][][];Column(BlockReadView.ResidentChunk chunk){this.chunk=chunk;}}
    private final Map<Long,Column> columns=new HashMap<>();private long columnKey=Long.MIN_VALUE;private Column column;
    private Column column(int x,int z)throws InterruptedException{
        long key=((long)(x>>4)<<32)^((z>>4)&0xffffffffL);
        if(column==null||key!=columnKey){column=columns.get(key);if(column==null){column=new Column(cursor.pin(x>>4,z>>4));columns.put(key,column);}columnKey=key;}
        return column;
    }
    private static int cell(int x,int y,int z){return y<<8|(z&15)<<4|x&15;}
    private final BlockShapes.Voxels shapeWorld=new BlockShapes.Voxels(){
        public int voxel(World.Block p)throws InterruptedException{budget.use();return p.y()<0||p.y()>255?0:column(p.x(),p.z()).chunk.voxel(cell(p.x(),p.y(),p.z()));}
        public TilePayload.Tile tile(World.Block p)throws InterruptedException{return p.y()<0||p.y()>255?null:column(p.x(),p.z()).chunk.tile(cell(p.x(),p.y(),p.z()));}
    };
    private static final double[][] NO_SHAPE={};
    private double[][] shape(int x,int y,int z)throws InterruptedException{
        budget.use();if(y<0||y>255)return NO_SHAPE;
        var column=column(x,z);var section=column.sections[y>>4];if(section==null)section=column.sections[y>>4]=new double[4096][][];
        int at=(y&15)<<8|(z&15)<<4|x&15;var known=section[at];if(known!=null)return known;
        var block=new World.Block(x,y,z);int packed=shapeWorld.voxel(block);
        return section[at]=BlockShapes.cells(packed,BlockShapes.tileShape(packed)?shapeWorld.tile(block):null,block,shapeWorld);
    }
    /** Worker-only spawn support using the same shaped blocks and scene volumes as navigation. */
    static World.Vec spawnFloor(BlockReadView source,ActorScene scene,double x,double y,double z)throws InterruptedException{
        ActorNavigation query=new ActorNavigation(source,scene);query.rise=5;query.drop=10;
        World.Vec point=query.floor(x,y,z);
        if(point==null||!scene.contacts(ActorPose.STAND.body(point.x(),point.y(),point.z()),query.budget).isEmpty())return null;
        return point;
    }
    private boolean occupied(World.Vec p)throws InterruptedException{
        return p.y()<0||physical(p);
    }
    private boolean physical(World.Vec p)throws InterruptedException{
        budget.use();var key=new Clearance(p,pose);var known=clearanceCache.get(key);if(known!=null)return known;
        boolean result=physicalUncached(p);if(clearanceCache.size()<65536)clearanceCache.put(key,result);return result;
    }
    private boolean physicalUncached(World.Vec p)throws InterruptedException{
        var body=pose.body(p.x(),p.y(),p.z());
        for(int x=(int)Math.floor(p.x()-ActorPose.RADIUS+1e-8);x<=(int)Math.floor(p.x()+ActorPose.RADIUS-1e-8);x++)for(int y=(int)Math.floor(p.y()+1e-8)-BlockShapes.LOWER_HALO;y<=(int)Math.floor(p.y()+pose.height()-1e-8);y++)for(int z=(int)Math.floor(p.z()-ActorPose.RADIUS+1e-8);z<=(int)Math.floor(p.z()+ActorPose.RADIUS-1e-8);z++){
            var cells=shape(x,y,z);if(cells.length>0&&BlockShapes.overlaps(cells,x,y,z,body))return true;
        }return scene.overlaps(body,budget);
    }
    /** Highest block surface below the feet of a free body, or NaN. */
    private double surface(double x,double top,double z,double low)throws InterruptedException{
        double best=Double.NaN;
        for(int bx=(int)Math.floor(x-ActorPose.RADIUS+1e-8);bx<=(int)Math.floor(x+ActorPose.RADIUS-1e-8);bx++)for(int bz=(int)Math.floor(z-ActorPose.RADIUS+1e-8);bz<=(int)Math.floor(z+ActorPose.RADIUS-1e-8);bz++)
            for(int by=(int)Math.floor(top+1e-8);by>=(int)Math.floor(low)-BlockShapes.LOWER_HALO&&(Double.isNaN(best)||by+1+BlockShapes.LOWER_HALO>best);by--)
                for(double[] b:shape(bx,by,bz))if(by+b[4]<=top+1e-8&&by+b[4]>=low-1e-8&&!(best>=by+b[4])
                    &&x+ActorPose.RADIUS>bx+b[0]+1e-8&&x-ActorPose.RADIUS<bx+b[3]-1e-8&&z+ActorPose.RADIUS>bz+b[2]+1e-8&&z-ActorPose.RADIUS<bz+b[5]-1e-8)best=by+b[4];
        return best;
    }
    private ActorLadderGuide.Contact ladder(World.Vec p)throws InterruptedException{
        var block=ActorLadders.routeContact(shapeWorld,null,p,budget);return block!=null?block:nativeRouting?scene.ladderContact(p,budget,1.25):null;
    }
    private World.Vec floor(double x,double y,double z)throws InterruptedException{
        budget.use();var key=new Floor(x,y,z,pose,rise,drop);if(floorCache.containsKey(key))return floorCache.get(key);
        var result=floorUncached(x,y,z);if(floorCache.size()<32768)floorCache.put(key,result);return result;
    }
    private World.Vec floorUncached(double x,double y,double z)throws InterruptedException{
        double top=y;while(occupied(new World.Vec(x,top,z))){top+=.25;if(top>254||top>y+rise)return null;}
        double lowest=y-drop,delta=lowest-top;
        double height=top+scene.sweep(pose.body(x,top,z),1,delta,budget),block=surface(x,top,z,lowest);if(block>height)height=block;
        var bottom=new World.Vec(x,height,z);
        if(bottom.y()<0||bottom.y()>254||bottom.y()>y+rise||bottom.y()<y-drop||!physical(new World.Vec(x,bottom.y()-.02,z))){
            var ladder=ladder(new World.Vec(x,y,z));if(ladder==null)return null;var anchored=ladder.anchor(y);return occupied(anchored)?null:anchored;
        }return bottom;
    }
    private World.Vec ledgeFloor(double x,double y,double z)throws InterruptedException{
        // Candidate volume only: original 1309397527 expands the body search by 2.5 vertically.
        // The complete native controller, rather than this envelope, admits the traversal.
        double oldRise=rise,oldDrop=drop;rise=CLIMB;drop=ActorPose.STAND.height()+2.5+.001;
        try{return floor(x,y,z);}finally{rise=oldRise;drop=oldDrop;}
    }
    private World.Vec climb(World.Vec from,double dy)throws InterruptedException{
        var ladder=ladder(from);if(ladder==null)return null;var p=ladder.anchor(from.y()+dy);if(p.y()<0||p.y()>254)return null;
        for(int n=0;n<=5;n++){var step=ladder.anchor(from.y()+dy*n/5d);var contact=ladder(step);if(contact==null||Math.hypot(contact.anchor().x()-ladder.anchor().x(),contact.anchor().z()-ladder.anchor().z())>.01||occupied(step))return null;}
        if(Math.abs(scene.sweep(pose.body(ladder.anchor().x(),from.y(),ladder.anchor().z()),1,dy,budget)-dy)>1e-7)return null;return p;
    }
    private boolean edge(World.Vec a,World.Vec b)throws InterruptedException{
        // A supported landing one metre above a ladder is not a walking edge.
        // Finish the explicit vertical segment before attempting the lateral exit.
        if(Math.abs(a.y()-b.y())>.12&&(ladder(a)!=null||ladder(b)!=null))return false;
        double y=Math.max(a.y(),b.y());if(b.y()-a.y()>ActorPose.STEP+1e-4&&!headroom(a,b))return false;
        return edgeAt(a,b,y)||edgeAt(a,b,y+ActorPose.STEP);
    }
    /** The actor walks against the obstacle and rises there: no ceiling or ledge may hang over that place. */
    private boolean headroom(World.Vec a,World.Vec b)throws InterruptedException{
        double feet=a.y()+.02,x=a.x(),z=a.z(),distance=Math.hypot(b.x()-a.x(),b.z()-a.z());
        for(double way=.05;way<distance;way+=.05){
            double nx=a.x()+(b.x()-a.x())*way/distance,nz=a.z()+(b.z()-a.z())*way/distance;
            if(occupied(new World.Vec(nx,feet,nz)))break;x=nx;z=nz;
        }
        for(double y=a.y()+.25;y<b.y();y+=.25)if(occupied(new World.Vec(x,y,z)))return false;
        return !occupied(new World.Vec(x,b.y()+.02,z));
    }
    private boolean edgeAt(World.Vec a,World.Vec b,double y)throws InterruptedException{
        World.Vec high=new World.Vec(a.x(),y,a.z());if(occupied(high))return false;
        double rise=y-a.y();if(rise>0&&Math.abs(scene.sweep(pose.body(a.x(),a.y(),a.z()),1,rise,budget)-rise)>1e-7)return false;
        double dx=b.x()-a.x(),dz=b.z()-a.z();
        if(Math.abs(scene.sweep(pose.body(a.x(),y,a.z()),0,dx,budget)-dx)>1e-7||Math.abs(scene.sweep(pose.body(b.x(),y,a.z()),2,dz,budget)-dz)>1e-7)return false;
        if(dx!=0&&dz!=0&&(occupied(new World.Vec(b.x(),y,a.z()))||occupied(new World.Vec(a.x(),y,b.z()))))return false;
        for(int n=1;n<=5;n++)if(occupied(new World.Vec(a.x()+(b.x()-a.x())*n/5,y,a.z()+(b.z()-a.z())*n/5)))return false;return true;
    }
    private static Key key(World.Vec p,ActorPose pose,int heading){return new Key((int)Math.floor(p.x()),(int)Math.round(p.y()*1000),(int)Math.floor(p.z()),pose,pose==ActorPose.PRONE?heading:-1);}
    public static Path find(BlockReadView source,ActorScene scene,World.Vec from,World.Vec to)throws InterruptedException{
        return find(source,scene,from,to,false);
    }
    /** Follow can advance along a safe partial route if the target is beyond this bounded search. */
    public static Path find(BlockReadView source,ActorScene scene,World.Vec from,World.Vec to,boolean partial)throws InterruptedException{return find(source,scene,from,to,partial,ActorPose.STAND);}
    public static Path find(BlockReadView source,ActorScene scene,World.Vec from,World.Vec to,boolean partial,ActorPose initialPose)throws InterruptedException{
        return find(source,scene,from,to,partial,initialPose,Set.of());
    }
    public static Path find(BlockReadView source,ActorScene scene,World.Vec from,World.Vec to,boolean partial,ActorPose initialPose,Set<Edge> rejected)throws InterruptedException{
        return find(source,scene,from,to,partial,initialPose,rejected,false,0);
    }
    /** PRONE is an optimistic primary-segment candidate; only native execution can certify its whole body. */
    public static Path find(BlockReadView source,ActorScene scene,World.Vec from,World.Vec to,boolean partial,ActorPose initialPose,Set<Edge> rejected,boolean allowProne,float initialYaw)throws InterruptedException{
        return find(source,scene,from,to,partial,initialPose,rejected,allowProne,initialYaw,false);
    }
    public static Path find(BlockReadView source,ActorScene scene,World.Vec from,World.Vec to,boolean partial,ActorPose initialPose,Set<Edge> rejected,boolean allowProne,float initialYaw,boolean attached)throws InterruptedException{
        return find(source,scene,from,to,partial,initialPose,rejected,allowProne,initialYaw,attached,null);
    }
    public static Path find(BlockReadView source,ActorScene scene,World.Vec from,World.Vec to,boolean partial,ActorPose initialPose,Set<Edge> rejected,boolean allowProne,float initialYaw,boolean attached,ActorPathValidator.Start riding)throws InterruptedException{
        SceneCollision.worker();return new ActorNavigation(source,scene).route(from,to,partial,initialPose,rejected,allowProne,initialYaw,attached,riding);
    }
    Path route(World.Vec from,World.Vec to,boolean partial,ActorPose initialPose,Set<Edge> rejected,boolean allowProne,float initialYaw,boolean attached,ActorPathValidator.Start riding)throws InterruptedException{
        SceneCollision.worker();source.checkCurrent();scene.checkCurrent();if(!partial&&Math.abs(from.x()-to.x())+Math.abs(from.z()-to.z())>64)return new Path(List.of(),from,to,source);
        if(initialPose==ActorPose.PRONE&&!allowProne)throw new IllegalArgumentException("native_prone_planner_required");
        pose=initialPose;nativeRouting=allowProne;boolean placed=attached||!allowProne;
        World.Vec start=attached?from:placed?floor(Math.floor(from.x())+.5,from.y(),Math.floor(from.z())+.5):from;
        if(start==null)start=floor(from.x(),from.y(),from.z());if(start==null)return new Path(List.of(),from,to,source);
        failedRises=rejected.stream().filter(e->e.yy()-e.y()>500).toList();long until=partial?System.nanoTime()+partialNanos:Long.MAX_VALUE;
        PriorityQueue<Node> open=new PriorityQueue<>(Comparator.comparingInt(Node::score).thenComparing(Comparator.comparingInt(Node::cost).reversed()));Map<Key,Integer> costs=new HashMap<>();Map<Key,Node> parents=new HashMap<>();int initialHeading=facing(initialYaw);first=placed?key(start,initialPose,initialHeading):new Key((int)Math.floor(from.x()),Integer.MIN_VALUE,(int)Math.floor(from.z()),initialPose,initialHeading);open.add(new Node(first,start,initialHeading,0,0));costs.put(first,0);Node end=null,best=null;World.Vec finalPoint=null;visited=0;int limit=allowProne?NODES:GEOMETRIC_NODES;
        double bestDistance=Math.abs(start.x()-to.x())+Math.abs(start.z()-to.z())+Math.abs(start.y()-to.y());
        while(!open.isEmpty()&&visited++<limit&&((visited&15)!=0||System.nanoTime()-until<0)){
            source.checkCurrent();if(Thread.currentThread().isInterrupted())throw new InterruptedException("actor_navigation_stopped");Node node=open.remove();if(node.cost()!=costs.getOrDefault(node.key(),Integer.MAX_VALUE))continue;pose=node.key().pose();
            if(node.special()){special(open,costs,parents,node,to,rejected);continue;}
            if(!placed&&node.key().equals(first)){begin(open,costs,parents,node,to,rejected);continue;}
            double distance=Math.abs(node.point().x()-to.x())+Math.abs(node.point().z()-to.z())+Math.abs(node.point().y()-to.y());if(distance<bestDistance){best=node;bestDistance=distance;}
            if(partial&&Math.hypot(from.x()-to.x(),from.z()-to.z())>64&&Math.hypot(node.point().x()-from.x(),node.point().z()-from.z())>=32){end=node;break;}
            boolean atGoal=node.key().x()==(int)Math.floor(to.x())&&node.key().z()==(int)Math.floor(to.z())&&Math.abs(node.point().y()-to.y())<(partial?1.1:.6);
            boolean exit=allowProne&&(pose!=ActorPose.STAND&&clear(node.point(),ActorPose.STAND)&&!rejected.contains(edge(node,node.point(),ActorPose.STAND,node.heading()))||pose==ActorPose.PRONE&&clear(node.point(),ActorPose.CROUCH)&&!rejected.contains(edge(node,node.point(),ActorPose.CROUCH,node.heading())));
            if(atGoal&&!exit){
                var landing=floor(to.x(),node.point().y(),to.z());
                if(landing!=null&&Math.abs(landing.y()-to.y())<(partial?1.1:.6)&&Math.hypot(landing.x()-to.x(),landing.z()-to.z())<.31&&edge(node.point(),landing)&&!rejected.contains(edge(node,landing,pose,node.heading()))){end=node;finalPoint=landing;break;}
                if(partial){end=node;break;} // same cell, close enough
            }
            if(allowProne&&pose==ActorPose.STAND){
                boolean resume=node.key().equals(first)&&riding!=null&&riding.zipline()!=null;
                for(var cable:scene.ziplines()){
                    budget.use();var trips=resume?Objects.equals(cable.identity(),riding.zipline())?Collections.singletonList(cable.route(riding.direction())):List.<ActorZipline.Route>of():cable.departures(node.point());
                    for(var trip:trips)if(trip!=null)for(var landing:cableLandings(trip))if(Math.hypot(landing.x()-node.point().x(),landing.z()-node.point().z())+Math.abs(landing.y()-node.point().y())>.5)offerZipline(open,costs,parents,node,landing,trip,to,rejected);
                }
                if(resume)continue;
            }
            if(pose!=ActorPose.STAND&&clear(node.point(),ActorPose.STAND))poseEdge(open,costs,parents,node,to,ActorPose.STAND,node.heading(),rejected);
            if(pose==ActorPose.PRONE){
                if(clear(node.point(),ActorPose.CROUCH))poseEdge(open,costs,parents,node,to,ActorPose.CROUCH,node.heading(),rejected);
                for(int turn:new int[]{-1,1})poseEdge(open,costs,parents,node,to,ActorPose.PRONE,Math.floorMod(node.heading()+turn,8),rejected);
            }else for(int dy:new int[]{1,-1}){
                World.Vec next=climb(node.point(),dy);if(next!=null)offer(open,costs,parents,node,next,pose,node.heading(),20,to,rejected);
            }
            boolean blocked=false;
            for(var direction:DIRECTIONS){
                double x=node.point().x()+direction[0],z=node.point().z()+direction[1];if(!inside(x,node.point().y(),z))continue;
                int heading=facing((float)Math.toDegrees(Math.atan2(-direction[0],direction[1])));World.Vec next=floor(x,node.point().y(),z);
                // Replanning an attached actor starts at its exact native height.
                // Metre steps retain that fractional offset and can miss every
                // lateral exit. Offer the neighbouring landing's height as a
                // vertical ladder segment; the native oracle still executes it.
                if(next!=null&&pose!=ActorPose.PRONE){
                    double dy=next.y()-node.point().y();
                    if(Math.abs(dy)>.12&&Math.abs(dy)<=1.001){
                        World.Vec aligned=climb(node.point(),dy);
                        if(aligned!=null)offer(open,costs,parents,node,aligned,pose,node.heading(),Math.max(1,(int)Math.ceil(Math.abs(dy)*20)),to,rejected);
                    }
                }
                if(!walkable(node.point(),next)){blocked=true;continue;}
                int cost=(direction[0]!=0&&direction[1]!=0?14:10)+(pose==ActorPose.CROUCH?2:pose==ActorPose.PRONE?5:0)+(int)Math.round(Math.abs(next.y()-node.point().y())*20);
                offer(open,costs,parents,node,next,pose,heading,cost,to,rejected);
            }
            if(blocked&&pose!=ActorPose.PRONE)open.add(new Node(node.key(),node.point(),node.heading(),node.cost(),node.score()+SPECIAL_DELAY,null,true));
        }
        if(end==null&&partial)end=best;var points=new ArrayList<World.Vec>();var poses=new ArrayList<ActorPose>();var headings=new ArrayList<Float>();var actions=new ArrayList<Optional<ActorZipline.Route>>();
        for(Node back=end;back!=null&&!back.key().equals(first);back=parents.get(back.key())){points.add(back.point());poses.add(back.key().pose());headings.add(back.heading()*45f);actions.add(Optional.ofNullable(back.action()));}
        Collections.reverse(points);Collections.reverse(poses);Collections.reverse(headings);Collections.reverse(actions);
        if(finalPoint!=null&&(Math.hypot(finalPoint.x()-end.point().x(),finalPoint.z()-end.point().z())>1e-4||Math.abs(finalPoint.y()-end.point().y())>1e-4)){
            float yaw=(float)Math.toDegrees(Math.atan2(end.point().x()-finalPoint.x(),finalPoint.z()-end.point().z()));if(end.key().pose()==ActorPose.PRONE)yaw=facing(yaw)*45f;
            points.add(finalPoint);poses.add(end.key().pose());headings.add(yaw);actions.add(Optional.empty());
        }
        if(placed&&!points.isEmpty()&&start.y()<from.y()-.12){points.add(0,start);poses.add(0,initialPose);headings.add(0,initialYaw);actions.add(0,Optional.empty());}
        source.checkCurrent();return new Path(points,from,to,source,poses,headings,initialYaw,false,actions);
    }
    /** Scene objects are known only inside the captured area. */
    private boolean inside(double x,double y,double z){
        var area=scene.area();return x>=area.x()+2&&x<=area.xx()-2&&z>=area.z()+2&&z<=area.zz()-2&&(area.y()<=0||y>=area.y()+5)&&y<=area.yy()-7;
    }
    /** Whether plain running in a straight line, stepping but not jumping, leads from one place to the other. */
    boolean straight(World.Vec from,World.Vec to)throws InterruptedException{
        pose=ActorPose.STAND;double dx=to.x()-from.x(),dz=to.z()-from.z(),distance=Math.hypot(dx,dz);
        int steps=Math.max(1,(int)Math.ceil(distance/.5));var at=from;
        for(int n=1;n<=steps;n++){
            double x=from.x()+dx*n/steps,z=from.z()+dz*n/steps;if(!inside(x,at.y(),z))return false;
            var next=floor(x,at.y(),z);if(next==null||next.y()-at.y()>ActorPose.STEP+1e-4||!edge(at,next))return false;at=next;
        }
        return Math.abs(at.y()-to.y())<1.1;
    }
    /** First steps from the place where the actor really stands, often pressed against the obstacle that stopped it. */
    private void begin(PriorityQueue<Node> open,Map<Key,Integer> costs,Map<Key,Node> parents,Node root,World.Vec to,Set<Edge> rejected)throws InterruptedException{
        var from=root.point();var standing=pose;boolean free=!occupied(from);double cx=Math.floor(from.x())+.5,cz=Math.floor(from.z())+.5;
        for(int x=-1;x<=1;x++)for(int z=-1;z<=1;z++)for(var next:standing==ActorPose.STAND?new ActorPose[]{ActorPose.STAND,ActorPose.CROUCH}:new ActorPose[]{standing}){
            pose=next;var point=floor(cx+x,from.y(),cz+z);if(point==null)continue;
            double dx=point.x()-from.x(),dz=point.z()-from.z(),away=Math.hypot(dx,dz);boolean known=free&&edge(from,point);
            // Touching a wall, no geometric answer is possible: the native check decides about the nearest places.
            if(!known&&away>1.2)continue;
            int heading=away<1e-6?root.heading():facing((float)Math.toDegrees(Math.atan2(-dx,dz)));
            offer(open,costs,parents,root,point,next,heading,(int)Math.round(away*10+Math.abs(point.y()-from.y())*20)+(known?0:25)+(next==standing?0:30),to,rejected);
            if(next==standing)break;
        }
        pose=standing;
    }
    private boolean walkable(World.Vec from,World.Vec next)throws InterruptedException{
        return next!=null&&(pose!=ActorPose.PRONE||Math.abs(next.y()-from.y())<=ActorPose.STEP)&&edge(from,next);
    }
    /** Ways out of a cell with a blocked side: crouching, crawling, ledges up to the native climbing height. */
    private void special(PriorityQueue<Node> open,Map<Key,Integer> costs,Map<Key,Node> parents,Node node,World.Vec to,Set<Edge> rejected)throws InterruptedException{
        boolean needsCrouch=false,needsProne=false;ActorPose current=pose;
        for(var direction:DIRECTIONS){
            double x=node.point().x()+direction[0],z=node.point().z()+direction[1];if(!inside(x,node.point().y(),z))continue;
            if(walkable(node.point(),floor(x,node.point().y(),z)))continue;
            boolean lower=false;
            if(current==ActorPose.STAND){pose=ActorPose.CROUCH;lower=walkable(node.point(),floor(x,node.point().y(),z));needsCrouch|=lower;}
            if(nativeRouting&&!lower&&!needsProne){pose=ActorPose.PRONE;var crawl=floor(x,node.point().y(),z);needsProne=crawl!=null&&edge(node.point(),crawl);}
            pose=current;
            if(nativeRouting){var landing=ledgeFloor(x,node.point().y(),z);if(landing!=null&&Math.abs(landing.y()-node.point().y())>1.001&&(current==ActorPose.STAND||landing.y()<node.point().y())&&edge(node.point(),landing))offer(open,costs,parents,node,landing,current,facing((float)Math.toDegrees(Math.atan2(-direction[0],direction[1]))),22+(int)Math.round(Math.abs(landing.y()-node.point().y())*20),to,rejected);}
        }
        if(needsCrouch)poseEdge(open,costs,parents,node,to,ActorPose.CROUCH,node.heading(),rejected);
        if(needsProne&&clear(node.point(),ActorPose.PRONE))for(int heading=0;heading<8;heading++)poseEdge(open,costs,parents,node,to,ActorPose.PRONE,heading,rejected);
    }
    private List<World.Vec> cableLandings(ActorZipline.Route route)throws InterruptedException{
        // Candidate geometry only. The original handler supplies the release point;
        // its lateral ejection and the complete subsequent landing run in the oracle.
        var cached=cableLandingCache.get(route);if(cached!=null)return cached;
        var from=route.release();var result=new LinkedHashSet<World.Vec>();
        var center=ledgeFloor(from.x(),from.y(),from.z());if(center!=null)result.add(center);
        if(route.vertical())for(int radius:new int[]{1,3})for(var direction:DIRECTIONS){
            var landing=ledgeFloor(Math.floor(from.x())+.5+direction[0]*radius,from.y(),Math.floor(from.z())+.5+direction[1]*radius);
            if(landing!=null)result.add(landing);
        }
        var values=List.copyOf(result);cableLandingCache.put(route,values);return values;
    }
    private boolean clear(World.Vec point,ActorPose wanted)throws InterruptedException{ActorPose previous=pose;pose=wanted;try{return !occupied(point);}finally{pose=previous;}}
    private Edge edge(Node from,World.Vec to,ActorPose pose,int heading){boolean oriented=from.key().pose()==ActorPose.PRONE||pose==ActorPose.PRONE;var edge=Edge.of(from.point(),to,pose,oriented?from.heading():-1,oriented?heading:-1);return from.key().equals(first)?edge.first():edge;}
    private static int heuristic(Key point,World.Vec goal){int x=Math.abs(point.x()-(int)Math.floor(goal.x())),z=Math.abs(point.z()-(int)Math.floor(goal.z()));return 10*Math.max(x,z)+4*Math.min(x,z)+(int)Math.floor(20*Math.abs(point.y()/1000d-goal.y()));}
    private void offer(PriorityQueue<Node> open,Map<Key,Integer> costs,Map<Key,Node> parents,Node node,World.Vec point,ActorPose pose,int heading,int increment,World.Vec goal,Set<Edge> rejected){
        if(rejected.contains(edge(node,point,pose,heading)))return;Key next=key(point,pose,heading);int cost=node.cost()+increment+(failedRises.isEmpty()?0:afterFailures(node.point(),point));if(cost>=costs.getOrDefault(next,Integer.MAX_VALUE))return;costs.put(next,cost);parents.put(next,node);open.add(new Node(next,point,heading,cost,cost+heuristic(next,goal)));
    }
    /** Where one jump failed, the same wall beside it mostly stops the next one too: prefer other ways. */
    private int afterFailures(World.Vec from,World.Vec to){
        double up=to.y()-from.y();if(up<=ActorPose.STEP)return 0;int cost=0;
        for(var e:failedRises)if(up>(e.yy()-e.y())/1000d-.05&&Math.abs(e.x()+.5-from.x())<=6&&Math.abs(e.z()+.5-from.z())<=6)cost+=30;
        return Math.min(cost,300);
    }
    private void offerZipline(PriorityQueue<Node> open,Map<Key,Integer> costs,Map<Key,Node> parents,Node node,World.Vec point,ActorZipline.Route route,World.Vec goal,Set<Edge> rejected){
        var ride=Edge.of(node.point(),point,ActorPose.STAND).zipline(route.object());if(rejected.contains(node.key().equals(first)?ride.first():ride))return;
        Key next=key(point,ActorPose.STAND,facing(route.yaw()));int increment=20+(int)Math.ceil(6*Math.sqrt(Math.pow(point.x()-node.point().x(),2)+Math.pow(point.y()-node.point().y(),2)+Math.pow(point.z()-node.point().z(),2)));int cost=node.cost()+increment;
        if(cost>=costs.getOrDefault(next,Integer.MAX_VALUE))return;costs.put(next,cost);parents.put(next,node);open.add(new Node(next,point,facing(route.yaw()),cost,cost+heuristic(next,goal),route,false));
    }
    private void poseEdge(PriorityQueue<Node> open,Map<Key,Integer> costs,Map<Key,Node> parents,Node node,World.Vec to,ActorPose pose,int heading,Set<Edge> rejected){int turn=Math.abs(heading-node.heading());turn=Math.min(turn,8-turn);offer(open,costs,parents,node,node.point(),pose,heading,(node.key().pose()==pose?1:4)+turn,to,rejected);}
}
