package szserver.net;

import com.google.gson.*;
import szserver.world.MapObstructionAccess;
import szserver.world.World;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.random.RandomGenerator;

/**
 * Hostile people. They stand in their camp until one of them notices an enemy, then the whole group fires at him. Who loses
 * sight of him walks straight to the place where he was last seen. Far from the camp they give up and go home.
 * Gear and numbers: resource fighters.json, or the same file in the world data.
 */
final class Fighters {
    private static final long MS=1_000_000L,SECOND=1000*MS;
    private static final double EYE=1.55;
    record Gear(String title,String voice,int[] armor,int[] officerArmor,int[] sniperArmor,int[] weapons,int[] shotguns,int[] snipers,int[] machineGuns){
        int[] suit(String post,int place){return post.equals("officer")&&place==0&&officerArmor.length>0?officerArmor:post.equals("sniper")&&sniperArmor.length>0?sniperArmor:armor;}
        int[] guns(String post,int place){return post.equals(MACHINE_GUN)&&machineGuns.length>0?machineGuns:post.equals("sniper")&&snipers.length>0?snipers:place%4==3&&shotguns.length>0?shotguns:weapons;}
    }
    /** Delays in seconds, distances in blocks. */
    record Rules(double eyeRange,double sniperRange,double field,double hearing,double callRange,double notice,double steady,double accuracy,double movingAccuracy,
                 double damage,double oneShot,double headShare,int burstMin,int burstMax,double pauseMin,double pauseMax,double lost,double giveUp,double leash,double damageLimit){
        static Rules read(JsonObject o){
            return new Rules(n(o,"eyeRange",45),n(o,"sniperEyeRange",90),n(o,"fieldOfView",120),n(o,"hearing",10),n(o,"callRange",32),n(o,"noticeSeconds",1),n(o,"steadySeconds",3),
                n(o,"accuracy",.5),n(o,"movingAccuracy",.8),n(o,"damage",.8),n(o,"oneShotLimit",.5),n(o,"headShare",.05),(int)n(o,"burstMin",3),(int)n(o,"burstMax",6),n(o,"pauseMinSeconds",1),n(o,"pauseMaxSeconds",3),
                n(o,"lostSeconds",3),n(o,"giveUpSeconds",18),n(o,"leash",100),n(o,"damageLimitPerSecond",.35));
        }
        Rules{if(eyeRange<5||eyeRange>200||sniperRange<5||sniperRange>300||burstMin<1||burstMax<burstMin||pauseMin<0||pauseMax<=pauseMin||leash<10||damage<0||accuracy<0||accuracy>1||damageLimit<=0)throw new IllegalArgumentException("fighters.json rules");}
        private static double n(JsonObject o,String key,double other){double v=o!=null&&o.has(key)?o.get(key).getAsDouble():other;if(!Double.isFinite(v))throw new IllegalArgumentException(key);return v;}
    }
    /** What the held weapon can do; pellets = bullets per shot. */
    record Gun(int item,double rpm,int magazine,double reload,double range,int pellets,boolean sniper){}
    record Man(World.View view,World.Vec home,int group,String faction,Gun gun,boolean calm,double skill){
        Man(World.View view,World.Vec home,int group,String faction,Gun gun,boolean calm){this(view,home,group,faction,gun,calm,1);}
        String id(){return view.id();}
    }
    record Target(UUID id,World.Vec at,double eye,boolean running,boolean low,boolean down,long life){}
    record Shot(Man man,Target target,boolean hit,boolean head,double[] from,double[] to){}
    enum Cry{SPOTTED,FIRE,RELOAD,HIT,ALLY_DEAD,SEARCH,CALM}
    interface Host{
        boolean enemy(String faction,UUID player);
        void run(String id,World.Vec to);void walk(String id,World.Vec to);void look(String id,World.Vec at);void aim(String id,boolean on);
        CompletableFuture<List<Boolean>> sight(List<MapObstructionAccess.Ray> rays);
        void cry(Man man,Cry cry);
        /** Share of full health this player may still lose to bullets of NPCs in this second. */
        double room(UUID player);
    }
    static final String MACHINE_GUN="machine gun";
    enum Mode{IDLE,FIGHT,SEARCH,HOME}
    private static final class Mind{
        Mode mode=Mode.IDLE;UUID target;World.Vec seen;long seenAt,groupSeenAt,firstSight,fireAt,reloadUntil,nextMove,nextCry,since;int burst,rounds=-1,reloads;boolean aiming,running,wary;float pitch;double reload;
    }
    private record Question(String id,UUID target,World.Vec at){}
    private final Map<String,Mind> minds=new HashMap<>();private final Map<Integer,Long> spoke=new HashMap<>();private final Map<String,Gear> gear;final Rules rules;private final RandomGenerator random;
    private CompletableFuture<List<Boolean>> answer;private List<Question> asked=List.of();private long nextSight;private int turn;
    private long shots,hits,bursts,reloads,questions,failed,alarms,pushes,returns;

    Fighters(JsonObject root,RandomGenerator random){
        this.random=random;rules=Rules.read(root.getAsJsonObject("rules"));var all=new LinkedHashMap<String,Gear>();
        for(var e:root.getAsJsonObject("gear").entrySet()){var g=e.getValue().getAsJsonObject();int[] weapons=ids(g,"weapons");if(weapons.length==0)throw new IllegalArgumentException("fighters.json: no weapons for "+e.getKey());
            all.put(e.getKey(),new Gear(g.get("title").getAsString(),g.has("voice")?g.get("voice").getAsString():"",ids(g,"armor"),ids(g,"officerArmor"),ids(g,"sniperArmor"),weapons,ids(g,"shotguns"),ids(g,"snipers"),ids(g,"machineGuns")));}
        gear=Collections.unmodifiableMap(all);
    }
    static Fighters load(Path data)throws java.io.IOException{
        Path own=data.resolve("fighters.json");
        if(Files.isRegularFile(own))try{return new Fighters(JsonParser.parseString(Files.readString(own,StandardCharsets.UTF_8)).getAsJsonObject(),new Random());}
            catch(RuntimeException broken){System.err.println("[fighters] "+own+": "+broken.getMessage());}
        try(var in=Fighters.class.getResourceAsStream("fighters.json")){
            if(in==null)throw new java.io.IOException("fighters.json missing");
            return new Fighters(JsonParser.parseString(new String(in.readAllBytes(),StandardCharsets.UTF_8)).getAsJsonObject(),new Random());
        }
    }
    private static int[] ids(JsonObject o,String key){if(!o.has(key))return new int[0];var a=o.getAsJsonArray(key);int[] r=new int[a.size()];for(int i=0;i<r.length;i++)r[i]=a.get(i).getAsInt();return r;}
    Gear gear(String faction){return gear.get(faction);}

    // Stronger to the north: place = WorldLoot.step, 1 (swamps) to 7 (Wild North).
    /** Bullet resistance a man should have there. Seen in the live game: about 250 in the north. */
    private static final double[] RESISTANCE={35,60,110,170,230,255,280},SKILL={.75,.9,1,1.1,1.25,1.35,1.45};
    java.util.function.IntToDoubleFunction resistance=item->0,rank=item->0;
    static double skill(int step){return SKILL[step-1];}
    int[] suits(Gear g,String post,int place,int step){
        int[] own=g.suit(post,place);if(own!=g.armor())return own;
        return nearest(step<5?own:java.util.stream.IntStream.concat(Arrays.stream(own),Arrays.stream(g.officerArmor())).distinct().toArray(),resistance,RESISTANCE[step-1]);
    }
    /** Ranks 1 (lockpick) to 5 (master). */
    int[] guns(Gear g,String post,int place,int step){return nearest(g.guns(post,place),rank,Math.min(5,step));}
    /** The three items whose value is nearest to the wanted one, more if they are equal. Of two items the nearer one. */
    static int[] nearest(int[] items,java.util.function.IntToDoubleFunction value,double wanted){
        int keep=items.length==2?1:3;if(items.length<=keep)return items;double[] off=Arrays.stream(items).mapToDouble(i->Math.abs(value.applyAsDouble(i)-wanted)).sorted().toArray();
        return Arrays.stream(items).filter(i->Math.abs(value.applyAsDouble(i)-wanted)<=off[keep-1]).toArray();
    }
    Set<String> factions(){return gear.keySet();}

    /** One game step. men = the living ones, targets = players who can be attacked. */
    List<Shot> advance(List<Man> men,List<Target> targets,Host host,long now){
        var alive=new HashSet<String>();for(var m:men)alive.add(m.id());minds.keySet().retainAll(alive);
        if(men.isEmpty()){answer=null;spoke.clear();return List.of();}
        hear(men,targets,host,now);var out=new ArrayList<Shot>();
        for(var man:men){
            var mind=minds.computeIfAbsent(man.id(),k->new Mind());if(mind.rounds<0)mind.rounds=man.gun().magazine();
            if(mind.mode==Mode.IDLE)continue;
            if(guards)turnTo(man,mind,targets,now);
            var target=mind.target==null?null:targets.stream().filter(t->t.id().equals(mind.target)).findFirst().orElse(null);
            if(mind.mode==Mode.HOME){home(man,mind,host,now);continue;}
            if(target==null||!host.enemy(man.faction(),target.id())){goHome(man,mind,host,now);continue;}
            if(flat(man.view(),man.home())>rules.leash()){goHome(man,mind,host,now);continue;}
            fight(man,mind,target,host,now,out);
        }
        ask(men,targets,host,now);return out;
    }
    /** They defend a place: they look all around, fire at whatever is nearest and stay where they are. */
    boolean guards;
    private void turnTo(Man man,Mind mind,List<Target> targets,long now){
        if(mind.target==null)return;Target best=null,current=null;double nearest=rules.eyeRange(),old=Double.MAX_VALUE;
        for(var t:targets){double d=distance(man.view(),t.at());if(t.id().equals(mind.target)){current=t;old=d;}if(d<nearest){nearest=d;best=t;}}
        if(best==null)return;
        if(old>nearest*1.5+1){mind.target=best.id();mind.mode=Mode.FIGHT;mind.since=mind.groupSeenAt=now;mind.seen=best.at();mind.fireAt=Math.max(mind.fireAt,now+400*MS);current=best;old=nearest;}
        if(old<6){mind.seenAt=mind.groupSeenAt=now;mind.seen=current.at();if(mind.firstSight==0)mind.firstSight=now;}
    }
    private void fight(Man man,Mind mind,Target target,Host host,long now,List<Shot> out){
        var view=man.view();double distance=distance(view,target.at());boolean sees=now-mind.seenAt<600*MS&&mind.seenAt!=0;
        if(!mind.aiming){mind.aiming=true;host.aim(man.id(),true);}
        if(mind.reloadUntil!=0&&now>=mind.reloadUntil){mind.reloadUntil=0;mind.rounds=man.gun().magazine();mind.burst=0;}
        if(sees){
            mind.mode=Mode.FIGHT;boolean near=distance<=reach(man);
            if(!near&&now>=mind.nextMove){mind.nextMove=now+1500*MS;mind.running=true;host.run(man.id(),target.at());}
            else if(near&&mind.running){mind.running=false;host.walk(man.id(),place(view));}
            if(!mind.running)host.look(man.id(),target.at());
            mind.pitch=(float)-Math.toDegrees(Math.atan2(target.at().y()+target.eye()*.8-(view.y()+EYE),Math.max(.5,Math.hypot(target.at().x()-view.x(),target.at().z()-view.z()))));
            if(near)shoot(man,mind,target,distance,host,now,out);
            return;
        }
        long blind=now-Math.max(mind.seenAt,mind.since);
        if(mind.rounds<man.gun().magazine()/2&&mind.reloadUntil==0)reload(man,mind,host,now);
        if(now-Math.max(mind.groupSeenAt,mind.since)>rules.giveUp()*SECOND){cry(man,mind,Cry.CALM,host,now);goHome(man,mind,host,now);return;}
        if(blind<rules.lost()*SECOND||target.down()){if(mind.running){mind.running=false;host.walk(man.id(),place(view));}if(mind.seen!=null)host.look(man.id(),mind.seen);return;} // waits with the gun on the corner, and does not walk up to a wounded man
        if(guards)return;
        if(mind.mode!=Mode.SEARCH){mind.mode=Mode.SEARCH;pushes++;mind.nextMove=0;cry(man,mind,Cry.SEARCH,host,now);}
        if(now>=mind.nextMove&&mind.seen!=null){mind.nextMove=now+2*SECOND;
            if(flat(view,mind.seen)>1.5){mind.running=true;host.run(man.id(),mind.seen);}
            else{mind.running=false;double turn=random.nextDouble(Math.PI*2);host.look(man.id(),new World.Vec(view.x()+Math.cos(turn)*8,view.y(),view.z()+Math.sin(turn)*8));}}
    }
    private void shoot(Man man,Mind mind,Target target,double distance,Host host,long now,List<Shot> out){
        if(mind.reloadUntil!=0||now<mind.fireAt||off(man.view(),target.at())>FACING)return;
        if(mind.rounds<=0){reload(man,mind,host,now);return;}
        var gun=man.gun();
        if(mind.burst<=0){mind.burst=gun.sniper()||gun.pellets()>1?1:random.nextInt(rules.burstMin(),rules.burstMax()+1);bursts++;cry(man,mind,Cry.FIRE,host,now);}
        double[] from={man.view().x(),man.view().y()+EYE-.1,man.view().z()},body={target.at().x(),target.at().y()+target.eye()*.7,target.at().z()};
        double chance=chance(rules,gun,distance,(now-mind.firstSight)/(double)SECOND,target.running(),target.low(),mind.running);
        boolean hit=random.nextDouble()<chance*man.skill()&&host.room(target.id())>0,head=hit&&random.nextDouble()<rules.headShare()*(gun.sniper()?3:1);
        if(head)body[1]=target.at().y()+target.eye();
        shots++;if(hit)hits++;out.add(new Shot(man,target,hit,head,from,hit?body:miss(from,body,random)));
        mind.rounds--;mind.burst--;long next=Math.round(60./gun.rpm()*SECOND);
        // Pause of the game's NPC settings: 20 ticks and up to 40 more.
        if(mind.burst<=0)next+=Math.round(random.nextDouble(rules.pauseMin(),rules.pauseMax())*SECOND);
        mind.fireAt=now+next;
    }
    private void reload(Man man,Mind mind,Host host,long now){
        mind.reload=man.gun().reload();mind.reloadUntil=now+Math.round((mind.reload+random.nextDouble(2))*SECOND);mind.reloads=mind.reloads+1&255;reloads++;cry(man,mind,Cry.RELOAD,host,now);
    }
    /** Distance from which he shoots; farther away he comes closer. */
    private double reach(Man man){var g=man.gun();return g.pellets()>1?18:g.sniper()?Math.min(g.range(),rules.sniperRange()):Math.min(g.range(),rules.eyeRange()*1.3);}
    private void goHome(Man man,Mind mind,Host host,long now){
        mind.mode=Mode.HOME;mind.target=null;mind.running=false;mind.nextMove=0;mind.since=now;returns++;home(man,mind,host,now);
    }
    private void home(Man man,Mind mind,Host host,long now){
        if(mind.reloadUntil!=0&&now>=mind.reloadUntil){mind.reloadUntil=0;mind.rounds=man.gun().magazine();}
        if(mind.aiming){mind.aiming=false;host.aim(man.id(),false);}mind.pitch=0;
        if(flat(man.view(),man.home())<2||now-mind.since>120*SECOND){mind.mode=Mode.IDLE;mind.wary=false;host.look(man.id(),null);mind.firstSight=mind.seenAt=mind.groupSeenAt=0;mind.seen=null;mind.rounds=man.gun().magazine();return;}
        if(now>=mind.nextMove){mind.nextMove=now+5*SECOND;host.walk(man.id(),man.home());}
    }
    /** He knows where the enemy is, and so do his people around him. */
    private void alarm(Man first,Target target,List<Man> men,Host host,long now,boolean seen){
        var mind=minds.computeIfAbsent(first.id(),k->new Mind());boolean fresh=mind.target==null;
        if(fresh){alarms++;cry(first,mind,Cry.SPOTTED,host,now);}
        for(var man:men){
            if(man.calm()||man!=first&&(man.group()<0||man.group()!=first.group()||distance(man.view(),place(first.view()))>rules.callRange()))continue;
            var m=minds.computeIfAbsent(man.id(),k->new Mind());if(m.target!=null&&!m.target.equals(target.id()))continue; // one target until it is gone
            if(m.target==null){if(m.mode==Mode.HOME&&!m.wary&&man!=first&&flat(man.view(),man.home())>rules.leash()*.8)continue;
                m.target=target.id();m.mode=Mode.FIGHT;m.since=now;m.firstSight=0;m.running=true;m.nextMove=0;m.fireAt=now+Math.round((rules.notice()+(man==first?0:random.nextDouble(.5)))*SECOND);}
            m.seen=target.at();m.groupSeenAt=now;
        }
    }
    /** Hit by a player: the group knows him, even far away or behind him. */
    void hurt(String id,Target attacker,List<Man> men,Host host,long now){
        var man=men.stream().filter(m->m.id().equals(id)).findFirst().orElse(null);if(man==null||man.calm()||attacker==null||!host.enemy(man.faction(),attacker.id()))return;
        var mind=minds.computeIfAbsent(id,k->new Mind());mind.wary=true;if(mind.target!=null)cry(man,mind,Cry.HIT,host,now);alarm(man,attacker,men,host,now,false);
    }
    /** Others of the group already attack this player. */
    void call(int group,Target target,List<Man> men,Host host,long now){
        men.stream().filter(m->m.group()==group&&!m.calm()&&host.enemy(m.faction(),target.id())&&target(m.id())==null).findFirst().ifPresent(m->alarm(m,target,men,host,now,false));
    }
    UUID target(String id){var m=minds.get(id);return m==null?null:m.target;}
    void died(Man dead,Target killer,List<Man> men,Host host,long now){
        men.stream().filter(m->!m.id().equals(dead.id())&&m.group()==dead.group()&&dead.group()>=0&&distance(m.view(),place(dead.view()))<20).findFirst().ifPresent(m->{cry(m,minds.computeIfAbsent(m.id(),k->new Mind()),Cry.ALLY_DEAD,host,now);if(!m.calm()&&host.enemy(m.faction(),killer.id()))alarm(m,killer,men,host,now,false);});
    }
    private void cry(Man man,Mind mind,Cry cry,Host host,long now){
        if(cry==Cry.SEARCH||cry==Cry.CALM){ // one of the group says it
            if(spoke.getOrDefault(man.group(),0L)>now)return;spoke.put(man.group(),now+6*SECOND);
        }else if(now<mind.nextCry&&cry!=Cry.SPOTTED&&cry!=Cry.ALLY_DEAD)return;
        mind.nextCry=now+Math.round(random.nextDouble(5,10)*SECOND);host.cry(man,cry);
    }
    /** Results of the last question: who really sees his enemy. */
    private void hear(List<Man> men,List<Target> targets,Host host,long now){
        if(answer==null||!answer.isDone())return;List<Boolean> clear;var list=asked;
        try{clear=answer.join();}catch(RuntimeException stale){failed++;clear=List.of();}answer=null;
        for(int i=0;i<clear.size()&&i<list.size();i++){
            if(!clear.get(i))continue;var q=list.get(i);var man=men.stream().filter(m->m.id().equals(q.id())).findFirst().orElse(null);var target=targets.stream().filter(t->t.id().equals(q.target())).findFirst().orElse(null);
            if(man==null||target==null)continue;var mind=minds.computeIfAbsent(man.id(),k->new Mind());if(mind.target!=null&&!mind.target.equals(target.id()))continue;
            if(mind.seenAt==0||now-mind.seenAt>2*SECOND)mind.firstSight=now;
            alarm(man,target,men,host,now,true);mind.seenAt=now;
        }
    }
    /** Every quarter of a second: one line per man, to his enemy or to the nearest one he could notice. */
    private void ask(List<Man> men,List<Target> targets,Host host,long now){
        if(answer!=null||now<nextSight||targets.isEmpty())return;nextSight=now+250*MS;
        var rays=new ArrayList<MapObstructionAccess.Ray>();var list=new ArrayList<Question>();int count=men.size();
        for(int n=0;n<count&&rays.size()<48;n++){
            var man=men.get(Math.floorMod(turn+n,count));if(man.calm())continue;var mind=minds.computeIfAbsent(man.id(),k->new Mind());Target best=null;
            if(mind.target!=null){for(var t:targets)if(t.id().equals(mind.target))best=t;if(best!=null&&(best.down()&&distance(man.view(),best.at())>10||distance(man.view(),best.at())>150))best=null;}
            else{double nearest=Double.MAX_VALUE;for(var t:targets){double d=distance(man.view(),t.at());if(d<nearest&&!t.down()&&notices(man,t,d,mind.mode!=Mode.IDLE)&&host.enemy(man.faction(),t.id())){nearest=d;best=t;}}
                if(mind.mode==Mode.HOME&&flat(man.view(),man.home())>rules.leash()*.6)best=null;}
            if(best==null)continue;
            var v=man.view();rays.add(new MapObstructionAccess.Ray(new World.Vec(v.x(),v.y()+EYE,v.z()),new World.Vec(best.at().x(),best.at().y()+best.eye(),best.at().z())));list.add(new Question(man.id(),best.id(),best.at()));
        }
        turn+=48;if(rays.isEmpty())return;questions++;asked=List.copyOf(list);answer=host.sight(rays);
    }
    /** Before the alarm: only in front of him, or close by. */
    private boolean notices(Man man,Target target,double distance,boolean alert){
        if(distance>(man.gun().sniper()?rules.sniperRange():rules.eyeRange())*(target.low()?.7:1))return false;if(alert||guards||distance<=rules.hearing()*(target.low()?.4:1))return true;
        return off(man.view(),target.at())<=rules.field()/2;
    }
    /** Nobody fires over his shoulder. */
    private static final double FACING=25;
    /** Degrees between his look and this place. */
    private static double off(World.View view,World.Vec at){return Math.abs(Math.IEEEremainder(Math.toDegrees(Math.atan2(view.x()-at.x(),at.z()-view.z()))-view.yaw(),360));}
    /** Share of bullets that hit. The distances are our choice, the other factors are the game's defaults. */
    static double chance(Rules rules,Gun gun,double distance,double watched,boolean running,boolean low,boolean moving){
        double far=gun.sniper()?Math.max(.4,1-distance/400):gun.pellets()>1?Math.max(.1,1.4-distance/20):Math.max(.12,1.05-distance/60);
        return Math.min(1,rules.accuracy()*Math.min(1.3,far)*Math.min(1,.3+.7*watched/rules.steady())*(running?.6:1)*(low?.8:1)*(moving?rules.movingAccuracy():1));
    }
    /** A bullet that passes 0.4 to 1.5 blocks beside the body. */
    static double[] miss(double[] from,double[] body,RandomGenerator random){
        double dx=body[0]-from[0],dy=body[1]-from[1],dz=body[2]-from[2],flat=Math.max(.01,Math.hypot(dx,dz)),length=Math.max(.01,Math.hypot(flat,dy));
        double side=random.nextDouble(.4,1.5)*(random.nextBoolean()?1:-1),up=random.nextDouble(-.3,.8),on=(length+6)/length;
        return new double[]{from[0]+dx*on-dz/flat*side*on,from[1]+dy*on+up*on,from[2]+dz*on+dx/flat*side*on};
    }
    private static World.Vec place(World.View v){return new World.Vec(v.x(),v.y(),v.z());}
    private static double flat(World.View v,World.Vec p){return Math.hypot(v.x()-p.x(),v.z()-p.z());}
    private static double distance(World.View v,World.Vec p){return Math.hypot(flat(v,p),v.y()-p.y());}

    // what the players see
    float pitch(String id){var m=minds.get(id);return m==null?0:m.pitch;}
    record Reload(int count,float seconds,boolean now){}
    Reload reload(String id){var m=minds.get(id);return m==null||m.reloads==0?null:new Reload(m.reloads,(float)m.reload,m.reloadUntil!=0);}
    /** Not standing in his camp as usual. */
    boolean busy(String id){var m=minds.get(id);return m!=null&&m.mode!=Mode.IDLE;}
    boolean fighting(String id){var m=minds.get(id);return m!=null&&m.target!=null;}
    Map<String,Object> metrics(){
        var modes=new TreeMap<String,Integer>();for(var m:minds.values())modes.merge(m.mode.name().toLowerCase(Locale.ROOT),1,Integer::sum);
        return Map.ofEntries(Map.entry("men",minds.size()),Map.entry("modes",modes),Map.entry("shots",shots),Map.entry("hits",hits),Map.entry("bursts",bursts),Map.entry("reloads",reloads),Map.entry("sightQuestions",questions),
            Map.entry("sightFailed",failed),Map.entry("alarms",alarms),Map.entry("pushes",pushes),Map.entry("returns",returns));
    }
}
