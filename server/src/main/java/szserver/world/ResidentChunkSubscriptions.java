package szserver.world;

import java.util.*;
import java.util.concurrent.*;

/** Owner-side player tickets. Movement changes interest, never loads or writes terrain synchronously. */
public final class ResidentChunkSubscriptions<C,S> {
    private record Center(int x,int z) {}
    private final Thread owner=Thread.currentThread();
    private final ResidentChunks<C,S> chunks;
    private final int radius,maxDesired,maxLoading,admissionsPerTick;
    private final long retryNanos;
    private final Map<ResidentChunks.Key,ResidentChunks<C,S>.Ticket> held=new HashMap<>();
    private final Map<ResidentChunks.Key,CompletableFuture<ResidentChunks<C,S>.Ticket>> loading=new HashMap<>();
    private final Map<ResidentChunks.Key,Long> retries=new HashMap<>();
    private final Set<ResidentChunks.Key> absent=new HashSet<>();
    private Map<UUID,Center> players=Map.of();
    private Set<ResidentChunks.Key> desired=Set.of();
    private List<ResidentChunks.Key> priority=List.of();
    /** Places without a player (animals of a distant den): a small area that never takes room from players. */
    private static final long DISTANT=0x64656e5f61726561L,LAST=1L<<40,CROWDED_NANOS=TimeUnit.SECONDS.toNanos(10);
    private static final int DISTANT_RADIUS=2;
    private Set<ResidentChunks.Key> spare=Set.of();private long crowdedUntil=Long.MIN_VALUE,yielded;
    private Map<ResidentChunks.Key,Integer> rank=Map.of();
    private int blockedIndex=Integer.MAX_VALUE,observers;
    private boolean stopped;private int requested;private long failures,acquisitions,releases;

    public ResidentChunkSubscriptions(ResidentChunks<C,S> chunks,int radius,int maxDesired,int maxLoading,int admissionsPerTick,long retryNanos){
        this.chunks=Objects.requireNonNull(chunks);
        if(radius<0||radius>12||maxDesired<1||maxLoading<1||admissionsPerTick<1||retryNanos<1)throw new IllegalArgumentException("resident_subscription_limits");
        this.radius=radius;this.maxDesired=maxDesired;this.maxLoading=maxLoading;this.admissionsPerTick=admissionsPerTick;this.retryNanos=retryNanos;
    }
    public static UUID distant(String name){return new UUID(DISTANT,UUID.nameUUIDFromBytes(name.getBytes(java.nio.charset.StandardCharsets.UTF_8)).getLeastSignificantBits());}
    private static boolean distant(UUID id){return id.getMostSignificantBits()==DISTANT;}
    private int radius(UUID id){return distant(id)?Math.min(radius,DISTANT_RADIUS):radius;}
    private void owner(){if(owner!=Thread.currentThread())throw new IllegalStateException("resident_subscription_wrong_owner");}
    /** Publish only authoritative session positions; rebuild once when a player crosses a chunk boundary. */
    public void players(Map<UUID,World.Vec> positions){
        owner();if(stopped){if(!positions.isEmpty())throw new IllegalStateException("resident_subscriptions_stopping");return;}
        if(positions.size()>128)throw new IllegalArgumentException("resident_subscription_player_limit");
        Map<UUID,Center> next=new HashMap<>();
        for(var entry:positions.entrySet()){
            World.Vec p=Objects.requireNonNull(entry.getValue());
            if(!Double.isFinite(p.x())||!Double.isFinite(p.z())||Math.abs(p.x())>MapBounds.HORIZONTAL||Math.abs(p.z())>MapBounds.HORIZONTAL)throw new IllegalArgumentException("resident_subscription_position");
            next.put(Objects.requireNonNull(entry.getKey()),new Center(Math.floorDiv((int)Math.floor(p.x()),16),Math.floorDiv((int)Math.floor(p.z()),16)));
        }
        if(players.equals(next))return;
        Map<ResidentChunks.Key,Long> distances=new HashMap<>();
        for(var entry:next.entrySet()){
            Center center=entry.getValue();int r=radius(entry.getKey());long base=distant(entry.getKey())?LAST:0;
            for(int dz=-r;dz<=r;dz++)for(int dx=-r;dx<=r;dx++){
                var key=new ResidentChunks.Key(center.x()+dx,center.z()+dz);if(!inside(key))continue;distances.merge(key,base+(long)dx*dx+(long)dz*dz,Math::min);
            }
        }
        requested=distances.size();players=Map.copyOf(next);
        observers=(int)next.keySet().stream().filter(ResidentChunkSubscriptions::distant).count();
        blockedIndex=Integer.MAX_VALUE;
        priority=distances.keySet().stream().sorted(Comparator.<ResidentChunks.Key>comparingLong(distances::get).thenComparingInt(ResidentChunks.Key::x).thenComparingInt(ResidentChunks.Key::z)).limit(maxDesired).toList();desired=Set.copyOf(priority);
        var ordered=new HashMap<ResidentChunks.Key,Integer>(priority.size());
        for(int i=0;i<priority.size();i++)ordered.put(priority.get(i),i);
        rank=ordered;
        spare=priority.stream().filter(key->distances.get(key)>=LAST).collect(java.util.stream.Collectors.toUnmodifiableSet());
        // Release obsolete pins before admitting new chunks (especially teleports).
        for(var it=held.entrySet().iterator();it.hasNext();){var entry=it.next();if(!desired.contains(entry.getKey())){entry.getValue().close();it.remove();releases++;}}
        retries.keySet().retainAll(desired);
        absent.retainAll(desired);
        // Do not cancel storage work: its completion must close the ticket if interest disappeared.
    }
    public void tick(long now){
        owner();if(stopped)return;int admitted=0;
        boolean playersPending=false;
        for(int i=0;i<priority.size()&&i<=blockedIndex;i++){
            if(loading.size()>=maxLoading||admitted>=admissionsPerTick)break;
            var key=priority.get(i);
            if(held.containsKey(key)||absent.contains(key)){
                if(i==blockedIndex)blockedIndex=Integer.MAX_VALUE;
                continue;
            }
            if(spare.contains(key)){if(now<crowdedUntil||playersPending)break;}else playersPending=true;
            if(loading.containsKey(key)||now<retries.getOrDefault(key,Long.MIN_VALUE))continue;
            admitted++;var future=chunks.acquire(key);loading.put(key,future);
            future.whenComplete((ticket,error)->{
                owner();loading.remove(key,future);
                // Admission reopens on completion of the blocked load, never just on expiry of its timer.
                if(rank.getOrDefault(key,-1)==blockedIndex)blockedIndex=Integer.MAX_VALUE;
                if(error!=null){
                    if(ResidentChunks.missingBase(error)){retries.remove(key);if(!stopped&&desired.contains(key))absent.add(key);return;}
                    failures++;if(stopped||!desired.contains(key))return;
                    retries.put(key,now+retryNanos);
                    if(error instanceof RejectedExecutionException&&("resident_map_ticket_capacity".equals(error.getMessage())||"resident_map_byte_capacity".equals(error.getMessage())))makeRoom(key,now);
                    return;
                }
                if(stopped||!desired.contains(key)||spare.contains(key)&&now<crowdedUntil){
                    ticket.close();releases++;return;
                }
                retries.remove(key);held.put(key,ticket);acquisitions++;
            });
        }
    }
    /** Drop a more distant pin first, even if it is the outer edge of another player's view.
     * Reserve the freed space for the failed range until its retry, so a lower-priority load cannot steal it. */
    private void makeRoom(ResidentChunks.Key key,long now){
        crowdedUntil=now+CROWDED_NANOS;if(spare.contains(key))return;
        int index=rank.get(key);blockedIndex=Math.min(blockedIndex,index);
        for(int i=priority.size()-1;i>index;i--){
            var ticket=held.remove(priority.get(i));if(ticket==null)continue;
            ticket.close();releases++;yielded++;retries.remove(key);break;
        }
    }
    /** Entire player window ready; absence must not be interpreted as empty terrain. */
    public boolean ready(UUID player){
        owner();Center center=players.get(player);if(center==null||stopped)return false;
        int r=radius(player);for(int dz=-r;dz<=r;dz++)for(int dx=-r;dx<=r;dx++){var key=new ResidentChunks.Key(center.x()+dx,center.z()+dz);if(inside(key)&&!held.containsKey(key)&&!absent.contains(key))return false;}
        return true;
    }
    private static boolean inside(ResidentChunks.Key key){return Math.abs((long)key.x())<=MapBounds.CHUNK&&Math.abs((long)key.z())<=MapBounds.CHUNK;}
    boolean held(ResidentChunks.Key key){owner();return held.containsKey(key);}
    public Map<String,Object> metrics(){owner();return Map.ofEntries(Map.entry("players",players.size()-observers),Map.entry("distant",observers),Map.entry("requested",requested),Map.entry("desired",desired.size()),Map.entry("spare",spare.size()),Map.entry("yielded",yielded),Map.entry("held",held.size()),Map.entry("loading",loading.size()),Map.entry("retrying",retries.size()),Map.entry("acquisitions",acquisitions),Map.entry("releases",releases),Map.entry("failures",failures),Map.entry("stopping",stopped));}
    /** Release player pins first; in-flight loads close their tickets on completion while map drains. */
    public void stop(){owner();if(stopped)return;stopped=true;requested=0;players=Map.of();desired=Set.of();priority=List.of();spare=Set.of();rank=Map.of();observers=0;retries.clear();absent.clear();for(var ticket:held.values()){ticket.close();releases++;}held.clear();}
}
